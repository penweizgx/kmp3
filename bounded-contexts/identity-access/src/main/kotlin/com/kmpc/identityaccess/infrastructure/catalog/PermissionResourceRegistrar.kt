package com.kmpc.identityaccess.infrastructure.catalog

import com.kmpc.contracts.vo.ResourceNode
import com.kmpc.identityaccess.domain.role.ResourceTree
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.sql.SQLException
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import javax.sql.DataSource

/**
 * 资源树登记结果。
 *
 * @param upserted 本次写入/更新的资源节点条数
 * @param retired 本次新标记为已退役的节点条数（代码声明里消失的）
 * @param skipped 是否因为表不可用而整体跳过
 * @param reason 跳过原因（写进启动日志，便于运维判断是不是"表还没建"）
 */
data class CatalogRegistrationReport(
    val upserted: Int,
    val retired: Int = 0,
    val skipped: Boolean = false,
    val reason: String? = null,
)

/**
 * `p_resource` 启动登记器：用原生 JDBC 探测并 upsert 资源树（缺表时仅 WARN 不阻断启动）。
 * 结构字段每次覆盖、展示字段仅 insert 时写入初值，消失节点标 `retired_at` 不删行。
 * 详见 `docs/backend/design-notes/identity-access.md`。
 */
class PermissionResourceRegistrar(
    private val dataSource: DataSource,
    private val tree: ResourceTree,
    private val clock: Clock = Clock.systemUTC(),
) {

    private val log = LoggerFactory.getLogger(javaClass)

    /** 登记全部资源节点；表不可用时告警并跳过（不抛异常）。 */
    fun register(): CatalogRegistrationReport {
        // 树在构造时已经过 `ResourceTreeRules` 校验（声明有缺陷则启动即失败），
        // 这里直接取用。校验放在探测表**之前**是刻意的：声明本身有问题（父子断链、
        // 按钮没权限码）时，无论表在不在都该立刻报出来——那是代码缺陷，不是环境问题。
        val nodes = tree.nodes

        val exists = try {
            tableExists()
        } catch (exception: SQLException) {
            log.warn("资源树登记跳过：无法探测 p_resource（{}）。菜单树与角色界面在表建好前为空。", exception.message)
            return CatalogRegistrationReport(upserted = 0, skipped = true, reason = exception.message)
        }

        if (!exists) {
            log.warn(
                "资源树登记跳过：表 p_resource 不存在（当前库 {}）。" +
                    "这是空库/未迁移环境的正常状态——应用继续启动，角色定义仍按代码目录校验；" +
                    "表建好后重启即自动登记。",
                databaseName(),
            )
            return CatalogRegistrationReport(upserted = 0, skipped = true, reason = "p_resource 不存在")
        }

        val registeredAt = LocalDateTime.ofInstant(Instant.now(clock), ZoneOffset.UTC)
        try {
            dataSource.connection.use { connection ->
                connection.autoCommit = false
                try {
                    upsertAll(connection, nodes, registeredAt)
                    val retired = retireMissing(connection, nodes, registeredAt)
                    connection.commit()
                    log.info(
                        "资源树已登记：{} 个节点（其中 {} 个标记为已退役），权限码 {} 条",
                        nodes.size,
                        retired,
                        nodes.mapNotNull { it.permissionCode }.toSet().size,
                    )
                    return CatalogRegistrationReport(upserted = nodes.size, retired = retired)
                } catch (exception: SQLException) {
                    connection.rollback()
                    throw exception
                }
            }
        } catch (exception: SQLException) {
            log.warn("资源树登记失败（不影响启动，下次启动会重试）：{}", exception.message)
            return CatalogRegistrationReport(upserted = 0, skipped = true, reason = exception.message)
        }
    }

    private fun upsertAll(connection: Connection, nodes: List<ResourceNode>, at: LocalDateTime) {
        connection.prepareStatement(UPSERT_SQL).use { statement ->
            for (node in nodes) {
                statement.setString(1, node.code)
                statement.setString(2, node.type.name)
                statement.setString(3, node.parentCode)
                statement.setString(4, node.name)
                statement.setString(5, node.icon)
                statement.setString(6, node.route)
                statement.setString(7, node.component)
                statement.setBoolean(8, node.visible)
                statement.setInt(9, node.sort)
                statement.setString(10, node.permissionCode)
                statement.setString(11, node.tier.name)
                // 时间列按 UTC 墙上时间写入：与 hibernate.jdbc.time_zone=UTC 的语义一致。
                // 用 LocalDateTime 而不是 Timestamp：后者会被 JDBC 驱动按 JVM 默认时区换算，
                // 与 Hibernate 写出的值相差一个时区（Phase 0.5 实测过同类问题）。
                statement.setObject(12, at)
                statement.addBatch()
            }
            statement.executeBatch()
        }
    }

    /**
     * 把"代码声明里已经没有、但库里还在、且尚未标记退役”的 CODE 行标 `retired_at`；
     * MANUAL 行归后台 CRUD 管，启动登记器不得触碰。
     *
     * 用一条 `UPDATE ... WHERE code NOT IN (...)` 而不是逐行判断：节点数在百量级，
     * 一次全表扫描远比 N 次点查便宜，而且**不会漏**（逐行判断依赖读回来的行集合与
     * 声明集合完全对齐，任何一次读偏差都会变成"某个退役节点没被标上"）。
     *
     * @return 本次新标记的行数
     */
    private fun retireMissing(connection: Connection, nodes: List<ResourceNode>, at: LocalDateTime): Int {
        val placeholders = nodes.joinToString(", ") { "?" }
        val sql = "UPDATE p_resource SET retired_at = ? " +
            "WHERE source = 'CODE' AND retired_at IS NULL AND code NOT IN ($placeholders)"
        connection.prepareStatement(sql).use { statement ->
            statement.setObject(1, at)
            nodes.forEachIndexed { index, node -> statement.setString(index + 2, node.code) }
            return statement.executeUpdate()
        }
    }

    private fun tableExists(): Boolean =
        dataSource.connection.use { connection ->
            connection.hasCatalogTable(TABLE_NAME)
        }

    private fun databaseName(): String? =
        runCatching {
            dataSource.connection.use { connection: Connection ->
                connection.catalog ?: "unknown"
            }
        }.getOrNull()

    private companion object {
        const val TABLE_NAME = "p_resource"

        /**
         * upsert。
         *
         * **`ON DUPLICATE KEY UPDATE` 只更新结构字段**（type/parent_code/route/component/
         * permission_code/tier + registered_at），不更新 name/icon/sort/visible——
         * 后四个是运营可改的展示字段，重启不该把它们冲掉（见类 KDoc 的对照表）。
         * 想恢复代码里的初值，只能删行后重启（刻意留一条明确的重置路径）。
         *
         * 用 `VALUES(col)` 而不是 MySQL 8.0.20+ 的别名语法（`AS new`）：
         * 本机与 ADR-0005 的实测环境是 **8.0.19**，旧语法在那里是唯一可用的写法
         * （新语法在 8.0.19 会直接语法错误）。代价是该写法在 8.0.20+ 被标记为 deprecated，
         * 将来随迁移脚本一起升级。
         *
         * 同时把 `retired_at` 置回 NULL：一个节点从声明里消失又被加回来（改名回滚、
         * 分支合并），应当重新可见——否则它会被永久留在退役态，表现为"菜单树里少了一整支"。
         */
        const val UPSERT_SQL =
            "INSERT INTO p_resource " +
                "(code, type, parent_code, name, icon, route, component, visible, sort, " +
                "permission_code, tier, registered_at) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) " +
                "ON DUPLICATE KEY UPDATE " +
                "type = VALUES(type), parent_code = VALUES(parent_code), " +
                "route = VALUES(route), component = VALUES(component), " +
                "permission_code = VALUES(permission_code), tier = VALUES(tier), " +
                "registered_at = VALUES(registered_at), retired_at = NULL"
    }
}
