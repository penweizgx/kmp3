package com.kmpc.platformtenant.infrastructure.port

import com.kmpc.contracts.event.OnboardingStep
import com.kmpc.contracts.port.OnboardingStepReportingPort
import com.kmpc.platformtenant.application.OnboardingCommandHandler
import com.kmpc.platformtenant.application.ReportOnboardingStepCmd
import com.kmpc.platformtenant.domain.port.OnboardingCaseRepository
import org.slf4j.LoggerFactory
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional

/**
 * [OnboardingStepReportingPort] 的真实实现（`_contracts` 端口 → 入驻命令）。
 *
 * ## 两个方法的差别只有一处：事务传播
 *
 * - [reportSuccess]：不声明传播 ⇒ 加入**调用方事务**。回报与订阅方的业务写入同生共死。
 * - [reportFailure]：`REQUIRES_NEW` ⇒ **独立事务**。订阅方失败时会抛异常让发件箱重试，
 *   而重试意味着它的事务整体回滚——失败回报若也在那个事务里，就会被一起回滚，
 *   于是运维只看到"某步骤一直没回报"、看不到原因。这是本项目里"失败必须可见"的一个具体落点。
 *
 * ## 为什么按 tenantId 找案，且找不到就静默忽略
 *
 * 订阅方只拿到 `TenantRegisteredEvt.tenantId`（入驻案 id 是编排方的内部标识）。
 * 找不到"进行中的案"有两种情况，都不该让订阅方失败：
 * 1. 该租户不是经入驻案产生的（测试夹具、数据修复、将来的克隆租户）；
 * 2. 案已经结束（重放历史事件、或步骤已收齐后自动激活）。
 * 让一条无害的回报把整条初始化事务打回退避，是拿可用性换一个不存在的错误。
 */
open class OnboardingStepReporter(
    private val cases: OnboardingCaseRepository,
    private val commands: OnboardingCommandHandler,
) : OnboardingStepReportingPort {

    private val log = LoggerFactory.getLogger(javaClass)

    open override fun reportSuccess(tenantId: Long, step: OnboardingStep, message: String?) {
        val onboardingCase = activeCase(tenantId, step) ?: return
        commands.reportStep(ReportOnboardingStepCmd(caseId = onboardingCase, step = step, ok = true, message = message))
    }

    /**
     * `open` 与 `@Transactional` 是**必须成对**出现的：Spring 默认用 CGLIB 代理
     * （`proxyTargetClass=true`），而 Kotlin 的类默认是 final，代理会以
     * "Could not generate CGLIB subclass" 在**启动期**失败。本类不是 Spring 构造型注解标注的 Bean
     * （由自动装配的 `@Bean` 方法创建），因此 all-open 插件不会为它自动 open——必须显式写。
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    open override fun reportFailure(tenantId: Long, step: OnboardingStep, reason: String?) {
        val onboardingCase = activeCase(tenantId, step) ?: return
        commands.reportStep(
            ReportOnboardingStepCmd(caseId = onboardingCase, step = step, ok = false, message = reason),
        )
    }

    /** 取该租户进行中的入驻案 id；没有就记一条日志并返回 null。 */
    private fun activeCase(tenantId: Long, step: OnboardingStep): Long? {
        val onboardingCase = cases.findActiveByTenantId(tenantId)
        if (onboardingCase == null) {
            log.info(
                "租户 {} 没有进行中的入驻案，忽略步骤回报 {}（租户可以不经入驻案产生：测试夹具、数据修复、克隆租户）",
                tenantId,
                step,
            )
            return null
        }
        return onboardingCase.id
    }
}
