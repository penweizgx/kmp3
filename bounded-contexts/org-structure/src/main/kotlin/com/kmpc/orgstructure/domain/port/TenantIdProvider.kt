package com.kmpc.orgstructure.domain.port

/**
 * 当前租户上下文（领域层端口）。
 *
 * 为什么领域层要这个端口：E1~E3、E7 这些事件都带 `tenantId` 字段，而"当前是谁"是运行环境事实，
 * 不是业务规则。领域包禁止依赖 Spring（ArchUnit `domainMustNotDependOnFrameworks`），
 * 也不能直接 `import com.kmpc.platform.persistence.tenant.TenantContext`——
 * 那会把**持久化实现**拖进领域层（与 `platformDomainMustNotDependOnPlatformImplementation` 同一条理由）。
 *
 * 适配器由 `infrastructure` 用平台的 `TenantContext` 实现（Phase 0.7.3 的形态就是 ThreadLocal）。
 */
fun interface TenantIdProvider {

    /** 当前租户 id。 */
    fun currentTenantId(): Long
}

/**
 * 租户上下文的**建立与恢复**（领域层端口）。
 *
 * 与 [TenantIdProvider] 分开的理由：读当前租户是领域与应用的日常需要，而"建立"上下文是
 * **入站边界**的动作，只有 `api` 层（HTTP 过滤器）与 `infrastructure` 层（事件监听器）需要。
 * 两者合成一个接口会让领域代码也拿到"改上下文"的能力——那是跨租户泄露的直接入口。
 *
 * 实现由 `infrastructure` 提供（平台 `TenantContext` 的 ThreadLocal 是当前形态，
 * 将来换 Reactor Context / 跨线程传播时只改适配器）。
 */
interface TenantContextScope {

    /**
     * 在指定租户上下文中执行 [block]，结束后**恢复**原上下文（可嵌套）。
     */
    fun <T> runWith(tenantId: Long, block: () -> T): T
}
