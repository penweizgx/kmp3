package com.kmpc.architecture

import org.junit.jupiter.api.Test

/**
 * 实体映射写法的结构性守卫（依据 [ADR-0005](../../../../../../../../docs/adr/0005-kotlin-jpa-mapping.md)）。
 *
 * Phase 0.5 的探针用例验证的是"怎么写是对的"；这里拦的是"有人写回了错的写法"。
 */
class EntityMappingRulesTest {

    @Test
    fun `实体不得映射对象引用`() {
        ArchitectureRules.entitiesMustNotMapAssociations.check(ArchitectureScope.imported)
    }

    @Test
    fun `实体不得使用 data class`() {
        ArchitectureRules.entitiesMustNotBeDataClasses.check(ArchitectureScope.imported)
    }

    @Test
    fun `实体字段不得是 final 也就是不得用 val`() {
        ArchitectureRules.entityFieldsMustNotBeFinal.check(ArchitectureScope.imported)
    }

    @Test
    fun `单列代理主键的列名必须是 id（例外在规则里显式登记）`() {
        ArchitectureRules.singleColumnIdMustBeNamedId.check(ArchitectureScope.imported)
    }

    @Test
    fun `id 列的类型必须是 bigint（字符串语义的例外在规则里显式登记）`() {
        ArchitectureRules.idColumnsMustBeLong.check(ArchitectureScope.imported)
    }

    @Test
    fun `乐观锁只能来自 OptAuditedEntity`() {
        ArchitectureRules.optimisticLockingMustComeFromOptAuditedEntity.check(ArchitectureScope.imported)
    }

    @Test
    fun `不得使用字段注入`() {
        ArchitectureRules.noFieldInjection.check(ArchitectureScope.imported)
    }
}
