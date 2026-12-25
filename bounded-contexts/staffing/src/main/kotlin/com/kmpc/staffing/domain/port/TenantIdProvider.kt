package com.kmpc.staffing.domain.port

/**
 * 当前租户上下文（领域层端口）。
 *
 * 为什么领域层要这个端口：员工与角色都是租户数据，事件里也要带 `tenantId`，
 * 而"当前是谁"是运行环境事实、不是业务规则。领域包禁止依赖 Spring 与平台持久化实现
 * （ArchUnit 的 `domainMustNotDependOnFrameworks` /
 * `platformDomainMustNotDependOnPlatformImplementation`），因此这里只声明能力，
 * 由 `infrastructure` 用平台的 `TenantContext` 适配。
 *
 * 与 [TenantContextScope] 分开的理由同 org-structure：读当前租户是日常需要，
 * 而"建立上下文"是**入站边界**的动作（HTTP 过滤器 / 事件监听器 / 入驻 saga），
 * 合成一个接口会让领域代码也拿到改上下文的能力——那是跨租户泄露的直接入口。
 */
fun interface TenantIdProvider {

    /** 当前租户 id。 */
    fun currentTenantId(): Long
}

/**
 * 租户上下文的**建立与恢复**（领域层端口）。
 *
 * 实现由 `infrastructure` 提供（平台 `TenantContext` 的 ThreadLocal 是当前形态）。
 */
interface TenantContextScope {

    /** 在指定租户上下文中执行 [block]，结束后**恢复**原上下文（可嵌套）。 */
    fun <T> runWith(tenantId: Long, block: () -> T): T
}
