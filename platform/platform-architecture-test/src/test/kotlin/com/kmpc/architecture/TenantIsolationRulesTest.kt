package com.kmpc.architecture

import org.junit.jupiter.api.Test

/**
 * 租户隔离的结构性守卫。
 *
 * 运行期的 `TenantTableMetamodelValidator` 只在应用启动时校验，而且只覆盖"启动过的那部分"
 * 实体；架构用例把同一约束提前到编译产物的静态检查，任何模块都不会漏。
 */
class TenantIsolationRulesTest {

    @Test
    fun `每个实体都必须声明租户范围`() {
        ArchitectureRules.entitiesMustDeclareTenantTable.check(ArchitectureScope.imported)
    }
}
