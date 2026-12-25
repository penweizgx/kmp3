package com.kmpc.platform.persistence.tenant

import jakarta.persistence.EntityManagerFactory
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.InitializingBean

/**
 * 启动期 JPA 元模型校验器（修 V1 P0-5：分表清单遗漏表）。
 *
 * 从 Hibernate `MappingMetamodel` 收集两类"会出现在 SQL 里的表"，交给纯函数
 * [TenantTableValidator] 校验，存在违规即抛 [TenantTableValidationException]，阻止应用带着跨租户风险启动：
 *
 * 1. 全部 `@Entity` 的物理表名（**JOINED 继承下子类的每张表都会收进来**）；
 * 2. 全部集合表（`@ElementCollection` / `@ManyToMany` 生成的独立表）——它们不是实体，
 *    `Metamodel.managedTypes` 里看不到，只能从集合描述符里取，是 Phase 0.5 补上的盲区。
 *
 * 采集逻辑本身在 [TenantTableCatalog]（Phase 0.7 抽出），因为 [TenantTableRegistry]
 * 也要用同一份事实回答"租户开通该克隆哪些表"。本类只负责**校验与报错**。
 */
class TenantTableMetamodelValidator(
    entityManagerFactory: EntityManagerFactory,
) : InitializingBean {

    private val log = LoggerFactory.getLogger(javaClass)

    private val catalog = TenantTableCatalog(entityManagerFactory)

    override fun afterPropertiesSet() {
        validate()
    }

    /** 执行全量元模型校验，返回校验通过的实体数量。 */
    fun validate(): Int {
        val entries = collectEntries()
        val collectionTables = collectCollectionTables()
        val violations = TenantTableValidator.validate(entries, collectionTables)

        if (violations.isNotEmpty()) {
            throw TenantTableValidationException(
                "租户表元模型校验失败（${violations.size} 项）：\n" +
                    violations.joinToString("\n") { " - $it" }
            )
        }

        log.info(
            "租户表元模型校验通过：{} 个 @Entity、{} 张集合表",
            entries.size,
            collectionTables.size,
        )
        return entries.size
    }

    /** 收集全部 `@Entity` 的表名与租户范围声明。 */
    fun collectEntries(): List<TenantTableEntry> = catalog.entries()

    /** 收集全部集合表。 */
    fun collectCollectionTables(): List<CollectionTableEntry> = catalog.collectionTables()
}

/** 租户表元模型校验失败时抛出。 */
class TenantTableValidationException(message: String) : IllegalStateException(message)
