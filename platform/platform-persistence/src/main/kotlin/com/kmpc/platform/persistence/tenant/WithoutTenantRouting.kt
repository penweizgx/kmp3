package com.kmpc.platform.persistence.tenant

/**
 * 声明被标注的方法/类在**无租户路由**模式下执行。
 *
 * 用于入驻建表、模板表访问、Flyway 迁移、跨租户运维等必须绕过租户后缀改写的场景：
 * 拦截器会跳过改写，SQL 中的 `t_xxx` 保持字面表名不变。
 *
 * 使用方式（方法或类级别）：
 * ```kotlin
 * @WithoutTenantRouting
 * fun createTenantTables(tenantId: Long) { ... }
 * ```
 *
 * 等价于编程式写法 `TenantContext.runWithoutRouting { ... }`。
 * 该通道属于**受控例外**：调用点必须逐条确认目标表，禁止在业务读写路径上使用。
 */
@Target(AnnotationTarget.FUNCTION, AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
annotation class WithoutTenantRouting
