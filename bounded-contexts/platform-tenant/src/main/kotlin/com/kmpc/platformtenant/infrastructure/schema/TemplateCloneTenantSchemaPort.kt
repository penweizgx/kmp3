package com.kmpc.platformtenant.infrastructure.schema

import com.kmpc.platform.persistence.tenant.TenantContext
import com.kmpc.platform.persistence.tenant.TenantTableRegistry
import com.kmpc.platformtenant.domain.port.TenantSchemaPort
import javax.sql.DataSource
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Repository

/**
 * 按模版表克隆租户分表（历史表级隔离路径，ADR-0001；生产独立库隔离见 ADR-0009，入驻顺序见 ADR-0007）。
 * 表清单源自 [TenantTableRegistry]（JPA 元模型）；原生 JDBC 须幂等、校验 `tenantId`、在事务外执行且模版表为空。
 * 详见 `docs/backend/design-notes/platform-tenant.md`。
 */
@Repository
class TemplateCloneTenantSchemaPort(
    private val dataSource: DataSource,
    private val tenantTableRegistry: TenantTableRegistry,
) : TenantSchemaPort {

    private val log = LoggerFactory.getLogger(javaClass)

    override fun createTables(tenantId: Long): List<String> {
        val templates = tenantTableRegistry.tenantLogicalTables()
        require(templates.isNotEmpty()) {
            "租户分表模版清单为空：说明 JPA 元模型里没有任何 @TenantTable(TENANT) 实体。" +
                "入驻若在此继续，新租户将没有任何业务表。"
        }

        return TenantContext.runWithoutRouting {
            dataSource.connection.use { connection ->
                // DDL 用自动提交：本端口刻意不参与任何事务（见类 KDoc 第 3 条）。
                connection.autoCommit = true
                val created = mutableListOf<String>()
                connection.createStatement().use { statement ->
                    templates.forEach { template ->
                        val physical = physicalName(template, tenantId)
                        statement.executeUpdate(
                            "CREATE TABLE IF NOT EXISTS `$physical` LIKE `$template`"
                        )
                        created += physical
                    }
                }
                log.info("租户 {} 分表就绪：{} 张（模版 {}）", tenantId, created.size, templates)
                created
            }
        }
    }

    override fun existingTables(tenantId: Long): List<String> {
        requireValidTenantId(tenantId)

        return dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(
                    // 不用 LIKE：`_` 在 LIKE 里是通配符，`t\_%\_$tenantId` 这类转义写法在
                    // 不同驱动/模式下行为不一致。t_ 表总数很小，取回后在内存里按后缀过滤更可靠。
                    "SELECT table_name FROM information_schema.tables " +
                        "WHERE table_schema = DATABASE() AND table_name LIKE 't\\_%'"
                ).use { rs ->
                    buildList {
                        while (rs.next()) add(rs.getString(1))
                    }
                }
            }
        }.filter { it.endsWith("_$tenantId") && it in allPhysicalNames(tenantId) }.sorted()
    }

    private fun allPhysicalNames(tenantId: Long): Set<String> =
        tenantTableRegistry.tenantLogicalTables().map { physicalName(it, tenantId) }.toSet()

    private fun physicalName(template: String, tenantId: Long): String {
        requireValidTableName(template)
        requireValidTenantId(tenantId)
        return "${template}_$tenantId"
    }

    /**
     * 租户 id 格式校验：**纯十进制数字**。
     *
     * 雪花 id 天然满足；别的东西（UUID、邮箱、用户输入）不满足就拒绝。
     * 表名要拼 SQL，这里不校验就等于对外开放一条 DDL 注入路径。
     */
    private fun requireValidTenantId(tenantId: Long) {
        // 租户 id 现在是 `bigint`（2026-09-20 起）："DDL 注入"这条风险由类型本身消掉
        // （`Long` 拼进表名只可能是十进制数字）。这里只守住"是个像样的租户编号"：
        // 正数且不超过 18 位（与 MySQL 表名长度限制、可读性都在同一量级内）。
        require(tenantId > 0 && tenantId < MAX_TENANT_ID_EXCLUSIVE) {
            "非法租户 id「$tenantId」：只允许正整数（防表名注入）"
        }
    }

    /** 模版表名校验：小写字母开头，小写字母/数字/下划线，长度受 MySQL 64 字符限制约束。 */
    private fun requireValidTableName(tableName: String) {
        require(TABLE_NAME_PATTERN.matches(tableName)) {
            "非法模版表名「$tableName」：只允许小写字母开头的小写字母/数字/下划线"
        }
    }

    private companion object {
        /** 租户 id 上界（开区间）：`10^18`，远大于任何合法编号，只用来挡住畸形值。 */
        const val MAX_TENANT_ID_EXCLUSIVE = 1_000_000_000_000_000_000L
        val TABLE_NAME_PATTERN = Regex("^[a-z][a-z0-9_]{0,50}$")
    }
}
