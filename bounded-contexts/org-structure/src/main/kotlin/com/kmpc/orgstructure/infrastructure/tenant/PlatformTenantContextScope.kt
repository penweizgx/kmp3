package com.kmpc.orgstructure.infrastructure.tenant

import com.kmpc.orgstructure.domain.port.TenantContextScope
import com.kmpc.platform.persistence.tenant.TenantContext

/**
 * 租户上下文适配器：把领域端口 [TenantContextScope] 接到平台 `TenantContext`（ThreadLocal）。
 *
 * 这个类只有三行，但它是"领域/应用/api 层都不知道 ThreadLocal 存在"的全部代价。
 * 收益是可验证的：
 * - 领域聚合可以脱离 Spring/持久化单测（ArchUnit 守着）；
 * - `api` 层可以建上下文而不 import `infrastructure`（`api ↛ infrastructure` 是硬规则）；
 * - 将来把上下文换成 Reactor Context 或显式跨线程传播（虚拟线程 + `@Async` 场景），
 *   改动点只有这一个适配器。
 */
open class PlatformTenantContextScope : TenantContextScope {

    override fun <T> runWith(tenantId: Long, block: () -> T): T =
        TenantContext.runWith(tenantId, block)
}
