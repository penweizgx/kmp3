package com.kmpc.identityaccess.testsupport

import com.kmpc.identityaccess.application.port.RoleRepository
import com.kmpc.platform.persistence.tenant.TenantContext
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

/**
 * **测试专用**探针端点：把"请求线程上的租户上下文"与"当前上下文能看到的租户数据"暴露给测试。
 *
 * ## 为什么需要它（而不是断言某个业务端点）
 *
 * `JwtAuthenticationFilter` 的契约有两条无法用平台表端点验证：
 * 1. 令牌的 `tid` 声明**真的**变成了请求线程的 `TenantContext`；
 * 2. 令牌**没有** `tid` 时，请求不得继承外层（如请求头过滤器）建立的租户上下文。
 *
 * 用探针端点可以把这两条断成一句话（"上下文里是哪个租户"），
 * 否则只能靠"某个端点返回的数据恰好不同"来间接推断，一旦失败很难定位。
 * 第二个端点进一步端到端验证"上下文 → Druid 改写 → 目标分表"：
 * 它按 code 查角色，因此从租户 A 的令牌看不到租户 B 的角色。
 *
 * ## 为什么它不会进生产
 *
 * 本类位于 `src/test`（测试源集），不会进入模块 jar；ArchUnit 只扫描 main 的字节码。
 * 它也没有 `@PreAuthorize`：认证与否由过滤器链的 `anyRequest().authenticated()` 决定
 * （这本身就是被测行为之一）。
 */
@RestController
@RequestMapping("/api/test")
class TenantIsolationProbeController(
    private val roles: RoleRepository,
) {

    /** 当前请求上下文的租户 id（没有则是 null——不会抛异常，便于断言"确实为空"）。 */
    @GetMapping("/tenant-context")
    fun tenantContext(): Map<String, Any?> = mapOf("tenantId" to TenantContext.current())

    /**
     * 按 code 查角色 id（走真实仓储 → 真实分表路由）。
     *
     * 缺租户上下文时仓储会抛 `TenantContextMissingException`（被 API 层的异常映射转成 400），
     * 这正是"缺上下文拒绝"在 HTTP 上的可观察形态。
     */
    @GetMapping("/visible-roles")
    fun visibleRoles(@RequestParam codes: List<String>): Map<String, Any?> = mapOf(
        "tenantId" to TenantContext.current(),
        "roles" to roles.findAllByCodes(codes).associate { it.code to it.id },
    )
}
