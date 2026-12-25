package com.kmpc.platform.persistence.tenant

import jakarta.persistence.Entity
import jakarta.persistence.EntityManagerFactory
import jakarta.persistence.Table
import org.hibernate.engine.spi.SessionFactoryImplementor
import org.hibernate.metamodel.mapping.EntityMappingType

/**
 * 从 Hibernate 元模型收集「会出现在 SQL 里的表」的采集器（Phase 0.7 从 [TenantTableMetamodelValidator] 抽出）。
 *
 * 抽出来的原因：**同一份事实现在有两个消费者**——
 * 1. [TenantTableMetamodelValidator] 用它做启动期校验；
 * 2. [TenantTableRegistry] 用它回答"租户开通时该给新租户克隆哪些表"。
 *
 * 如果后者另写一份清单（V1 的做法：手工维护分表清单），就会重新引入 V1 的 P0-5 缺陷——
 * 新加一张 `@TenantTable` 实体却忘了加进清单，表现为"某个租户的某张表永远不存在"。
 * 采集逻辑只有一份，清单由元模型推导，这类缺陷**结构上不可能发生**。
 *
 * 这里仍是"取 Hibernate 私有 API"的地方，因此保留了原实现的两个实测要点：
 * - 注入的 `EntityManagerFactory` 可能是 JDK 动态代理，**必须用 `unwrap`**（强转会静默得到 null）；
 * - 表名要用 `forEachTableDetails`（JOINED 继承下子类映射多张表，只取主表会漏）。
 */
class TenantTableCatalog(
    private val entityManagerFactory: EntityManagerFactory,
) {

    /** 收集全部 `@Entity` 的表名与租户范围声明。 */
    fun entries(): List<TenantTableEntry> {
        val sessionFactory = resolveSessionFactory()
        val metamodel = entityManagerFactory.metamodel

        return metamodel.managedTypes
            .map { it.javaType }
            .filter { it.isAnnotationPresent(Entity::class.java) }
            .distinct()
            .map { javaType ->
                TenantTableEntry(
                    entityName = javaType.name,
                    scope = javaType.getAnnotation(TenantTable::class.java)?.scope,
                    tableNames = resolveTableNames(sessionFactory, javaType),
                )
            }
            .sortedBy { it.entityName }
    }

    /**
     * 收集全部集合表。
     *
     * 宿主实体的隔离范围决定集合表应有的前缀：TENANT 宿主 → `t_`，PLATFORM 宿主 → `p_`。
     */
    fun collectionTables(): List<CollectionTableEntry> {
        val sessionFactory = resolveSessionFactory() ?: return emptyList()

        val persisters = sessionFactory.mappingMetamodel
            .streamCollectionDescriptors()
            .toList()

        return persisters
            .map { persister ->
                val ownerClass = persister.ownerEntityPersister.mappedClass
                CollectionTableEntry(
                    ownerEntityName = ownerClass.name,
                    ownerScope = ownerClass.getAnnotation(TenantTable::class.java)?.scope,
                    collectionRole = persister.role,
                    tableName = persister.tableName,
                )
            }
            .sortedBy { it.collectionRole }
    }

    /**
     * 取 Hibernate 的 `SessionFactoryImplementor`。
     *
     * 不能用 `as? SessionFactoryImplementor` 强转：Spring 容器注入的
     * `EntityManagerFactory` 可能是 JDK 动态代理（**实测就是**），强转会静默得到 null，
     * 于是所有"需要 Hibernate 私有 API"的解析都退回注解兜底，
     * JOINED/SINGLE_TABLE 子类（没有 `@Table`）就会解析不出表名——
     * 校验器看起来在工作，实际漏掉了整棵继承树。`unwrap` 会穿透代理拿到真身。
     */
    private fun resolveSessionFactory(): SessionFactoryImplementor? =
        runCatching { entityManagerFactory.unwrap(SessionFactoryImplementor::class.java) }.getOrNull()

    /**
     * 解析实体的全部物理表名。
     *
     * 用 `forEachTableDetails` 而不是 `tableName`：JOINED 继承下子类映射多张表
     * （子类表 + 父类表），只取主表会漏掉其中一张，而漏掉的那张同样需要满足隔离前缀。
     */
    private fun resolveTableNames(
        sessionFactory: SessionFactoryImplementor?,
        javaType: Class<*>,
    ): List<String> {
        val descriptor: EntityMappingType? = sessionFactory
            ?.getMappingMetamodel()
            ?.getEntityDescriptor(javaType)

        if (descriptor != null) {
            val names = LinkedHashSet<String>()
            descriptor.forEachTableDetails { details ->
                details.tableName?.takeIf { it.isNotBlank() }?.let { names += it }
            }
            if (names.isNotEmpty()) return names.toList()
        }

        return listOfNotNull(
            javaType.getAnnotation(Table::class.java)?.name?.takeIf { it.isNotBlank() },
        )
    }
}
