package com.kmpc.orgstructure.infrastructure.autoconfigure

import com.kmpc.orgstructure.domain.port.TenantContextScope
import com.kmpc.orgstructure.infrastructure.tenant.PlatformTenantContextScope
import com.kmpc.platform.persistence.tenant.TenantContext
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.context.annotation.Bean

/**
 * 租户上下文适配器（**不限 Web**）。
 *
 * 单独一个类是为了让"非 Web 入站边界也能建立租户上下文"这件事显式可见：
 * `TenantRegisteredEvt` 的监听器就要用它（事件是平台事件，租户表需要显式上下文才能写）。
 *
 * 这里**只**装配出站/端口实现；入站适配器（REST 控制器、Servlet 过滤器）由 `api` 层自己的
 * [com.kmpc.orgstructure.api.OrgStructureApiAutoConfiguration] 装配——若放在这里，
 * 就会命中架构守卫 `infrastructure ↛ api`（"端口适配器不应反向依赖入站协议"，ADR-0006）。
 */
@AutoConfiguration
@ConditionalOnClass(TenantContext::class)
class OrgStructureTenantScopeAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean(TenantContextScope::class)
    fun orgTenantContextScope(): TenantContextScope = PlatformTenantContextScope()
}
