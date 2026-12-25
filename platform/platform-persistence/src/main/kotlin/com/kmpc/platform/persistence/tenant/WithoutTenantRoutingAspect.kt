package com.kmpc.platform.persistence.tenant

import org.aspectj.lang.ProceedingJoinPoint
import org.aspectj.lang.annotation.Around
import org.aspectj.lang.annotation.Aspect

/**
 * [WithoutTenantRouting] 注解的切面实现。
 *
 * 在标注方法/类执行期间打开无路由模式（等价于 `TenantContext.runWithoutRouting { }`），
 * 使 Hibernate 拦截器跳过租户后缀改写。用于入驻建表、模板表访问、Flyway 等受控场景。
 */
@Aspect
class WithoutTenantRoutingAspect {

    @Around("@annotation(com.kmpc.platform.persistence.tenant.WithoutTenantRouting) || @within(com.kmpc.platform.persistence.tenant.WithoutTenantRouting)")
    fun around(joinPoint: ProceedingJoinPoint): Any? {
        return TenantContext.runWithoutRouting { joinPoint.proceed() }
    }
}
