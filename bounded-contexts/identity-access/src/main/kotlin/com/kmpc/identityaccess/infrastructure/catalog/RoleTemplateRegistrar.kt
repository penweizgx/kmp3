package com.kmpc.identityaccess.infrastructure.catalog

import com.kmpc.identityaccess.domain.role.ResourceTree
import com.kmpc.identityaccess.domain.role.RoleTemplate
import com.kmpc.identityaccess.domain.role.RoleTemplateCodeSet
import com.kmpc.platform.domain.InvariantViolationException
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.sql.SQLException
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import javax.sql.DataSource

/**
 * 模板登记结果。
 *
 * @param upserted 本次写入/更新的模板条数
 * @param skipped 是否因为表不可用而整体跳过
 * @param reason 跳过原因（写进启动日志，便于运维判断是不是"表还没建"）
 */
data class RoleTemplateRegistrationReport(
    val upserted: Int,
    val skipped: Boolean = false,
    val reason: String? = null,
)

/**
 * `p_role_template` 启动登记器（投影 upsert，不发 PE1 事件；缺表仅 WARN 不阻断启动）。
 * 启动期先校验声明再探测表；结构与码集合每次覆盖，`name`/`description` 仅 insert，`status` 一律不动。
 * 详见 `docs/backend/design-notes/identity-access.md`。
 */
class RoleTemplateRegistrar(
    private val dataSource: DataSource,
    private val tree: ResourceTree,
    private val clock: Clock = Clock.systemUTC(),
) {

    private val log = LoggerFactory.getLogger(javaClass)

    /** 登记全部出厂模板；表不可用时告警并跳过（不抛异常）。 */
    fun register(): RoleTemplateRegistrationReport {
        // ① 声明与不变量校验：失败即启动失败（这是代码缺陷，不是环境问题）
        val declarations = try {
            BuiltinRoleTemplates.all(tree)
        } catch (exception: InvariantViolationException) {
            throw IllegalStateException(
                "出厂角色模板声明有缺陷（阻断启动）：${exception.message}。" +
                    "修法：改 BuiltinRoleTemplates 的声明，或补上资源目录里缺的节点声明。" +
                    "（刻意不降级为 WARN：一个悄悄少了几条码的出厂模板，表现是租户管理员在某个功能上莫名 403）",
                exception,
            )
        }

        // ② 表探测（必须在 JPA 之前，理由见类 KDoc）
        val exists = try {
            tableExists()
        } catch (exception: SQLException) {
            log.warn("角色模板登记跳过：无法探测 p_role_template（{}）。租户模板清单在表建好前为空。", exception.message)
            return RoleTemplateRegistrationReport(upserted = 0, skipped = true, reason = exception.message)
        }

        if (!exists) {
            log.warn(
                "角色模板登记跳过：表 p_role_template 不存在（当前库 {}）。" +
                    "这是空库/未迁移环境的正常状态——应用继续启动，权限解析仍按代码目录与角色行进行；" +
                    "表建好后重启即自动登记。",
                databaseName(),
            )
            return RoleTemplateRegistrationReport(upserted = 0, skipped = true, reason = "p_role_template 不存在")
        }

        val registeredAt = LocalDateTime.ofInstant(Instant.now(clock), ZoneOffset.UTC)
        try {
            dataSource.connection.use { connection ->
                connection.autoCommit = false
                try {
                    upsertAll(connection, declarations, registeredAt)
                    replaceAllCodes(connection, declarations)
                    assertRuleTemplatesCarryNoCodes(connection, declarations)
                    connection.commit()
                    log.info(
                        "角色模板已登记：{} 条（{} 条显式码、{} 条规则式全集），保留码 {} 条",
                        declarations.size,
                        declarations.count { it.codeSet is RoleTemplateCodeSet.Explicit },
                        declarations.count { it.codeSet is RoleTemplateCodeSet.AllTenantCodes },
                        declarations.sumOf { it.retainedCodes.size },
                    )
                    return RoleTemplateRegistrationReport(upserted = declarations.size)
                } catch (exception: SQLException) {
                    connection.rollback()
                    throw exception
                }
            }
        } catch (exception: SQLException) {
            log.warn("角色模板登记失败（不影响启动，下次启动会重试）：{}", exception.message)
            return RoleTemplateRegistrationReport(upserted = 0, skipped = true, reason = exception.message)
        }
    }

    private fun upsertAll(connection: Connection, templates: List<RoleTemplate>, at: LocalDateTime) {
        connection.prepareStatement(UPSERT_SQL).use { statement ->
            for (template in templates) {
                statement.setString(1, template.templateCode)
                statement.setString(2, template.roleCode)
                statement.setString(3, template.name)
                statement.setString(4, template.description)
                statement.setString(5, template.tier.name)
                statement.setBoolean(6, template.tenantUsable)
                statement.setBoolean(7, template.tenantCustomizable)
                statement.setBoolean(8, template.isAssignable)
                statement.setString(9, template.source.name)
                statement.setString(10, template.status.name)
                statement.setString(11, template.codeSet.kind.name)
                // 时间列按 UTC 墙上时间写入：与 hibernate.jdbc.time_zone=UTC 的语义一致。
                // 用 LocalDateTime 而不是 Timestamp（后者会被驱动按 JVM 默认时区换算）。
                statement.setObject(12, at)
                statement.setObject(13, null)
                statement.addBatch()
            }
            statement.executeBatch()
        }
    }

    /**
     * 全量重建两条码集合（`DELETE` 后整批 `INSERT`）。
     *
     * 用"先删后插"而不是"比对增量"：码集合是**代码声明的全量**，
     * 增量比对要处理"库里多出来的历史码"，而那正是要清理的东西（例如某模板的声明从
     * `Explicit` 改成 `AllTenantCodes` 之后，旧的码行必须消失——否则就是
     * "形态是全集却带码"的非法数据）。集合极小（`≤ 目录码数`），代价可忽略。
     */
    private fun replaceAllCodes(connection: Connection, templates: List<RoleTemplate>) {
        for (template in templates) {
            replaceCodes(connection, EXPLICIT_CODES_TABLE, template.templateCode, template.codeSet.declaredCodes)
            replaceCodes(connection, RETAINED_CODES_TABLE, template.templateCode, template.retainedCodes)
        }
    }

    private fun replaceCodes(connection: Connection, table: String, templateCode: String, codes: Set<String>) {
        connection.prepareStatement("DELETE FROM $table WHERE template_code = ?").use { statement ->
            statement.setString(1, templateCode)
            statement.executeUpdate()
        }
        if (codes.isEmpty()) return
        connection.prepareStatement("INSERT INTO $table (template_code, resource_code) VALUES (?, ?)").use { statement ->
            for (code in codes) {
                statement.setString(1, templateCode)
                statement.setString(2, code)
                statement.addBatch()
            }
            statement.executeBatch()
        }
    }

    /**
     * 后置断言：规则式全集形态的模板**不得存在任何码行**（T-INV-11①）。
     *
     * 声明侧由类型保证（`AllTenantCodes` 没有码字段），这里查一遍库是为了守住
     * "**落库结果**与形态一致"——它是本次建模的核心承诺："全集形态不落码，
     * 因此不存在一份会过期的快照"。断言失败即启动失败：一行悄悄留下的旧码，
     * 会让"新增码是否自动生效"变成取决于这行旧数据，而不是取决于规则。
     */
    private fun assertRuleTemplatesCarryNoCodes(connection: Connection, templates: List<RoleTemplate>) {
        val ruleTemplates = templates.filter { it.codeSet is RoleTemplateCodeSet.AllTenantCodes }
        if (ruleTemplates.isEmpty()) return
        connection.prepareStatement(
            "SELECT COUNT(*) FROM $EXPLICIT_CODES_TABLE WHERE template_code = ?",
        ).use { statement ->
            for (template in ruleTemplates) {
                statement.setString(1, template.templateCode)
                statement.executeQuery().use { rs ->
                    rs.next()
                    val rows = rs.getInt(1)
                    check(rows == 0) {
                        "模板 ${template.templateCode} 是规则式全集（ALL_TENANT_CODES）形态，却落下了 $rows 条码行：" +
                            "该形态不允许存任何码（存了就是一份会过期的快照，会让新增权限码失效）"
                    }
                }
            }
        }
    }

    private fun tableExists(): Boolean =
        dataSource.connection.use { connection ->
            connection.hasCatalogTable(TABLE_NAME)
        }

    private fun databaseName(): String? =
        runCatching {
            dataSource.connection.use { connection -> connection.catalog ?: "unknown" }
        }.getOrNull()

    private companion object {
        const val TABLE_NAME = "p_role_template"

        /** 显式码集合表（**不是** SQL 参数，只作内部常量，避免拼串注入面）。 */
        const val EXPLICIT_CODES_TABLE = "p_role_template_resource"

        /** 保留码集合表。 */
        const val RETAINED_CODES_TABLE = "p_role_template_retained"

        /**
         * upsert：**只覆盖代码说了算的字段**（见类 KDoc 的字段归属表）。
         *
         * `name`/`description` 不更新（运营可改的展示字段，重启不该冲掉；想恢复代码初值
         * 只能删行后重启——刻意留一条明确的重置路径）。
         * `status`/`retired_at` 不更新：退役是运营的显式动作，登记器覆盖它＝悄悄复活模板。
         *
         * 用 `VALUES(col)` 而不是 MySQL 8.0.20+ 的别名语法（`AS new`）：与
         * `PermissionResourceRegistrar` 同一理由——目标环境包含 8.0.19，旧语法在那里才可用。
         */
        const val UPSERT_SQL =
            "INSERT INTO p_role_template " +
                "(template_code, role_code, name, description, tier, tenant_usable, tenant_customizable, " +
                "is_assignable, source, status, code_set_kind, registered_at, retired_at) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) " +
                "ON DUPLICATE KEY UPDATE " +
                "role_code = VALUES(role_code), tier = VALUES(tier), " +
                "tenant_usable = VALUES(tenant_usable), tenant_customizable = VALUES(tenant_customizable), " +
                "is_assignable = VALUES(is_assignable), source = VALUES(source), " +
                "code_set_kind = VALUES(code_set_kind), registered_at = VALUES(registered_at)"
    }
}
