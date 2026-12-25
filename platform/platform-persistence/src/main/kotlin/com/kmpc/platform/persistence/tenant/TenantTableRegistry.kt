package com.kmpc.platform.persistence.tenant

/**
 * 租户分表注册表：**由 JPA 元模型推导**的"租户开通时要克隆哪些表"的事实来源。
 *
 * ## 它修的是 V1 的 P0-5
 *
 * V1 用一份**手工维护的分表清单**配置分片（ShardingSphere），新加表忘了加清单
 * 就得到"这张表永远是全局表/永远不存在"的静默错误。V2 的修法不是"更仔细地维护清单"，
 * 而是**取消清单**：租户范围的表由 `@TenantTable(TenantTableScope.TENANT)` 声明，
 * 开通时遍历元模型即可得到全集。
 *
 * 新增一张租户表却忘了克隆，在结构上不再可能——只要实体标了注解，它就会进集合。
 *
 * ## 与校验器的关系
 *
 * [TenantTableMetamodelValidator] 保证"该标的都标了"（漏标即启动失败），
 * 本类保证"标了的都会建"。两者共用同一份元模型采集（[TenantTableCatalog]）。
 *
 * ## 关于"逻辑表名"的语义
 *
 * 返回值是**逻辑表名**（`t_org_node`），也就是模版表的表名。
 * 租户分表是 `t_org_node_<tenantId>`（ADR-0004：`CREATE TABLE ... LIKE 模版表` 克隆，
 * 与生产开通、测试克隆是同一条路径）。
 */
class TenantTableRegistry(
    private val catalog: TenantTableCatalog,
) {

    /**
     * 全部**租户范围**的逻辑表名（模版表）。
     *
     * 含实体表与集合表（`@ElementCollection` / `@ManyToMany` 生成的表）——
     * 集合表不是实体、不在 `Metamodel.managedTypes` 里，只维护实体表会漏掉它们，
     * 症状是"租户建好了，但往集合里写就报表不存在"。
     */
    fun tenantLogicalTables(): Set<String> {
        val entityTables = catalog.entries()
            .filter { it.scope == TenantTableScope.TENANT }
            .flatMap { it.tableNames }

        val collectionTables = catalog.collectionTables()
            .filter { it.ownerScope == TenantTableScope.TENANT }
            .map { it.tableName }

        return (entityTables + collectionTables).toSortedSet()
    }

    /**
     * 全部**平台范围**的逻辑表名（`p_` 前缀，永不克隆）。
     *
     * 暴露出来是给自检用的：平台表被误标成 TENANT（或反之）会导致"p_xxx 被加上租户后缀"
     * 这类荒唐结果，而两边的集合放在一起才看得出错在哪。
     */
    fun platformLogicalTables(): Set<String> {
        val entityTables = catalog.entries()
            .filter { it.scope == TenantTableScope.PLATFORM }
            .flatMap { it.tableNames }

        val collectionTables = catalog.collectionTables()
            .filter { it.ownerScope == TenantTableScope.PLATFORM }
            .map { it.tableName }

        return (entityTables + collectionTables).toSortedSet()
    }
}
