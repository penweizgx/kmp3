package com.kmpc.platform.persistence.tenant

/**
 * 标注 JPA 实体对应的租户隔离范围。
 *
 * - [scope] = [TenantTableScope.TENANT]：实体映射 `t_` 前缀逻辑表，Druid 拦截器改写为 `t_<table>_<tenantId>`。
 * - [scope] = [TenantTableScope.PLATFORM]：实体映射 `p_` 前缀平台全局表，不改写。
 *
 * 启动时由 [TenantTableMetamodelValidator] 扫描 `Metamodel`：
 * 注解缺失或表名前缀与 scope 不一致 → 应用启动失败（防止漏标注导致跨租户）。
 *
 * **可继承**（`@Inherited`）：JPA 继承树里子类也是 `@Entity`，但语义上共用根类的隔离范围——
 * 只标注根类即可。JOINED 继承下子类各有物理表，靠人工在每个子类重复标注必然漏标，
 * 而漏标的后果正是"该表不被视为租户表"，属于必须结构性消除的风险（Phase 0.5 实测确认）。
 */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
@java.lang.annotation.Inherited
annotation class TenantTable(val scope: TenantTableScope = TenantTableScope.TENANT)

/** 租户表隔离范围。 */
enum class TenantTableScope {
    /** 租户隔离表：逻辑名 `t_xxx` → 物理名 `t_xxx_<tenantId>`。 */
    TENANT,

    /** 平台全局表：逻辑名 `p_xxx`，无后缀。 */
    PLATFORM
}
