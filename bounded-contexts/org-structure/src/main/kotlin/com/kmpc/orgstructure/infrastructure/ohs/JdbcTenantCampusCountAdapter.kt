package com.kmpc.orgstructure.infrastructure.ohs

import com.kmpc.contracts.port.TenantCampusCountPort
import com.kmpc.platform.persistence.tenant.TenantContext
import jakarta.persistence.EntityManager
import com.kmpc.platform.persistence.database.TenantDatabaseLocationResolver
import org.slf4j.LoggerFactory

/**
 * [TenantCampusCountPort] 的真实实现：按租户逐个进租户上下文，直读各自的 `t_org_node` 分表。
 *
 * ## 为什么用原生 `count(*)` 而不是仓储
 *
 * 与 [com.kmpc.orgstructure.infrastructure.persistence.JdbcCampusClazzExistencePort] 同一理由：
 * 这里只关心"有多少行"，不需要聚合；用原生 SQL 不会被任何一版实体/映射牵制。
 * SQL 里写的是**逻辑表名** `t_org_node`——物理后缀由 `platform-persistence` 的
 * `DruidTenantStatementInspector` 在最终 SQL 上追加，本类**不拼物理表名**（AGENTS.md 要求）。
 *
 * ## 为什么要先查 information_schema
 *
 * 租户可能已经登记、但还没走入驻建表（没有 `t_org_node_<tenantId>`）。直接 `count(*)`
 * 会报 `Table doesn't exist`，而"还没开通"是清单里的合法状态。因此先一次性把
 * **已存在的组织分表**捞出来（`information_schema` 属于免路由的系统 schema，
 * 见 [com.kmpc.platform.persistence.tenant.DruidTenantSqlRewriter] 的 `EXCLUDED_SCHEMAS`），
 * 缺分表的租户直接记 `0`。
 *
 * 每批统计的语句数 = 1（information_schema）+ 已建分表的租户数（各 1 条 count）。
 * 这是表级隔离下"不绕过平台 SQL 路由"的必然代价，见端口 KDoc 的取舍说明。
 */
class JdbcTenantCampusCountAdapter(
    private val entityManager: EntityManager,
    private val locations: TenantDatabaseLocationResolver? = null,
) : TenantCampusCountPort {

    override fun campusCountOf(tenantId: Long): Int =
        campusCountsOf(listOf(tenantId))[tenantId] ?: 0

    override fun campusCountsOf(tenantIds: Collection<Long>): Map<Long, Int> {
        val requested = tenantIds.filter { it > 0 }.distinct()
        if (requested.isEmpty()) return emptyMap()

        val counted = if (locations != null) {
            requested.filter { locations.resolve(it) != null }.toSet()
        } else {
            val shards = existingOrgShards()
            requested.filter { shardName(it) in shards }.toSet()
        }

        // 跨租户只读属于"管理员后台"的受控通道，按计划要求留审计痕迹（不打印租户明细，避免日志膨胀）
        log.info(
            "跨租户只读：统计租户清单的分校区数，请求 {} 个租户，其中 {} 个已建组织分表（缺分表按 0 计）",
            requested.size,
            counted.size,
        )

        return requested.associateWith { tenantId ->
            if (tenantId in counted) countCampuses(tenantId) else 0
        }
    }

    /** 在**该租户**的上下文里数 CAMPUS 节点；逻辑删除的行不计。 */
    private fun countCampuses(tenantId: Long): Int = TenantContext.runWith(tenantId) {
        (entityManager.createNativeQuery(CAMPUS_COUNT_SQL).singleResult as Number).toInt()
    }

    /**
     * 当前库中已存在的组织分表物理名。
     *
     * 物理名只在 `information_schema` 里出现，且该查询不涉及 `t_` 逻辑表 ⇒ 不会被租户改写。
     */
    private fun existingOrgShards(): Set<String> =
        entityManager.createNativeQuery(EXISTING_ORG_SHARDS_SQL).resultList
            .mapNotNull { it as? String }
            .toSet()

    private companion object {
        /** CAMPUS 的计数口径：只数未逻辑删除的校区（总部/部门不计）。 */
        const val CAMPUS_COUNT_SQL =
            "select count(*) from t_org_node where org_node_type = 'CAMPUS' and opt_deleted = 0"

        /** `t\_` 转义下划线：`_` 在 LIKE 里是单字符通配符，不转义会匹配到别的表。 */
        const val EXISTING_ORG_SHARDS_SQL =
            "select table_name from information_schema.tables " +
                "where table_schema = database() and table_name like 't\\_org\\_node\\_%'"

        val log = LoggerFactory.getLogger(JdbcTenantCampusCountAdapter::class.java)

        /** 物理分表名（仅用于与 `information_schema` 的结果比对，不参与 SQL 拼接）。 */
        fun shardName(tenantId: Long): String = "t_org_node_$tenantId"
    }
}
