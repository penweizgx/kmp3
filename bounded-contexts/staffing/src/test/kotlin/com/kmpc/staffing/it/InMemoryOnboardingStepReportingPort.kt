package com.kmpc.staffing.it

import com.kmpc.contracts.event.OnboardingStep
import com.kmpc.contracts.port.OnboardingStepReportingPort
import java.util.concurrent.CopyOnWriteArrayList

/**
 * `OnboardingStepReportingPort` 的**测试替身**（真实实现见 platform-tenant 的 `OnboardingStepReporter`）。
 *
 * ## 为什么 staffing 的测试里必须有它（而不是让它可选）
 *
 * 本模块的集成测试**不引入** platform-tenant（引入同级上下文会连带它的实体扫描、DDL
 * 与自动装配，一处无关改动就让本模块报红，理由见 `TestSuppliers.kt`）。
 * 但"入驻订阅完成之后要回报 `ADMIN_STAFF` 与 `IDENTITY_LINK`"**是本模块的职责**，
 * 因此用一个记录型替身把这条职责断言下来——没有它，本模块只能证明
 * "员工与关联建好了"，证明不了"编排方会知道它们建好了"，于是租户会永远卡在 ONBOARDING
 * 而本模块的测试全绿。
 *
 * 跨上下文的真实组合（回报 → 收齐 → 自动激活）由组合根端到端 IT 证明。
 */
class InMemoryOnboardingStepReportingPort : OnboardingStepReportingPort {

    /** 成功回报记录（按发生顺序）。 */
    val successes: MutableList<Pair<Long, OnboardingStep>> = CopyOnWriteArrayList()

    /** 失败回报记录（按发生顺序）。 */
    val failures: MutableList<Triple<Long, OnboardingStep, String?>> = CopyOnWriteArrayList()

    override fun reportSuccess(tenantId: Long, step: OnboardingStep, message: String?) {
        successes += tenantId to step
    }

    override fun reportFailure(tenantId: Long, step: OnboardingStep, reason: String?) {
        failures += Triple(tenantId, step, reason)
    }

    /** 清空（每个用例开始前调用：替身是进程内可变状态，用例之间必须隔离）。 */
    fun reset() {
        successes.clear()
        failures.clear()
    }
}
