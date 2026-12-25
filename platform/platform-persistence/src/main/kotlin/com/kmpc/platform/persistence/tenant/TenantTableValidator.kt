package com.kmpc.platform.persistence.tenant

/**
 * 待校验的一个 JPA 实体描述项。
 *
 * @param entityName 实体全限定类名（仅用于报错）
 * @param scope 实体声明的租户隔离范围；未标注 [TenantTable] 时为 null
 * @param tableNames Hibernate 推导出的**全部**物理表名（JOINED 继承下子类有多张表）；无法解析时为空
 */
data class TenantTableEntry(
    val entityName: String,
    val scope: TenantTableScope?,
    val tableNames: List<String>,
)

/**
 * 待校验的一张集合表（`@ElementCollection` / `@ManyToMany` 生成的独立表）。
 *
 * 集合表不是 `@Entity`，`Metamodel` 里没有它，**只会出现在 Hibernate 的集合描述符里**。
 * 而 SQL 改写是按表名前缀做的：命名一错（少了 `t_`）就不会被加租户后缀，
 * 结果是"这张表的读写跨租户但没有任何报错"——必须由启动校验拦住。
 *
 * @param ownerEntityName 宿主实体全限定类名（仅用于报错）
 * @param ownerScope 宿主实体的隔离范围；宿主未标注 [TenantTable] 时为 null
 * @param collectionRole 集合属性角色（`<实体>.<属性>`）
 * @param tableName Hibernate 推导出的集合表名
 */
data class CollectionTableEntry(
    val ownerEntityName: String,
    val ownerScope: TenantTableScope?,
    val collectionRole: String,
    val tableName: String,
)

/**
 * 租户表声明规则校验器（纯函数，便于单测）。
 *
 * 规则（重构计划 Phase 0.3 验收项 + Phase 0.5 补充）：
 * 1. 实体必须显式标注 [TenantTable]，未标注即视为违规。
 * 2. [TenantTableScope.TENANT] 实体**所有**物理表名必须以 `t_` 开头（JOINED 继承下子类的表也在其中）。
 * 3. [TenantTableScope.PLATFORM] 实体所有物理表名必须以 `p_` 开头。
 * 4. 集合表必须与宿主实体同范围：TENANT 宿主 → `t_` 前缀；PLATFORM 宿主 → `p_` 前缀。
 *
 * **本阶段不校验**"实体是否误映射物理表名（t_xxx_101）"：纯数字后缀无法与
 * `t_report_2026` 这类合法逻辑表名可靠区分。该规则需依赖租户注册表
 * （`p_tenant`）做精确比对，安排在 Phase 5 租户入驻实现时补齐。
 * 在此期间，误映射物理表名不会造成串租户读取——拦截器仍会追加当前租户后缀，
 * 得到不存在的表名并**快速失败**，属于 fail-safe 行为。
 */
object TenantTableValidator {

    /**
     * 校验全部实体与集合表描述项。
     *
     * @return 违规说明列表；为空表示全部通过
     */
    fun validate(
        entries: List<TenantTableEntry>,
        collectionTables: List<CollectionTableEntry> = emptyList(),
    ): List<String> {
        val violations = mutableListOf<String>()

        for (entry in entries) {
            val scope = entry.scope
            if (scope == null) {
                violations += "${entry.entityName} 缺少 @TenantTable 标注，实体必须显式声明租户隔离范围"
                continue
            }

            if (entry.tableNames.isEmpty()) {
                violations += "${entry.entityName} 无法解析物理表名，请检查 @Table 声明"
                continue
            }

            for (tableName in entry.tableNames) {
                checkPrefix(scope, tableName, "实体 ${entry.entityName}")?.let { violations += it }
            }
        }

        for (collection in collectionTables) {
            val scope = collection.ownerScope
            if (scope == null) {
                violations += "集合表 ${collection.tableName}（${collection.collectionRole}）的宿主实体 " +
                    "${collection.ownerEntityName} 缺少 @TenantTable 标注，无法判定隔离范围"
                continue
            }
            checkPrefix(scope, collection.tableName, "集合表 ${collection.collectionRole}")?.let { violations += it }
        }

        return violations
    }

    private fun checkPrefix(scope: TenantTableScope, tableName: String, subject: String): String? {
        val expected = when (scope) {
            TenantTableScope.TENANT -> DruidTenantSqlRewriter.TENANT_TABLE_PREFIX
            TenantTableScope.PLATFORM -> DruidTenantSqlRewriter.PLATFORM_TABLE_PREFIX
        }
        return if (tableName.startsWith(expected)) {
            null
        } else {
            "$subject 声明为 $scope，但表名 $tableName 未以 $expected 开头"
        }
    }
}
