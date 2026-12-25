package com.kmpc.orgstructure.it

import com.kmpc.contracts.event.OnboardingStep
import com.kmpc.contracts.port.OnboardingStepReportingPort
import java.util.concurrent.CopyOnWriteArrayList

/**
 * `OnboardingStepReportingPort` 的**测试替身**（真实实现见 platform-tenant 的 `OnboardingStepReporter`）。
 *
 * ## 为什么 org 的测试里必须有它（而不是让它可选）
 *
 * 本模块的集成测试**不引入** platform-tenant（理由见 `OrgStructureTenantEventListener` 与
 * 其它测试替身的说明：引入同级上下文会连带它的实体扫描、DDL 与自动装配，
 * 一处无关改动就让本模块报红）。但"建好总部之后要回报 `DEFAULT_DIVISION`"
 * **是本模块的职责**，因此这里用一个记录型替身，把这条职责**断言下来**：
 * 没有它，测试只能证明"总部建好了"，证明不了"编排方会知道总部建好了"。
 *
 * 跨上下文的真实组合（回报 → 收齐 → 自动激活）由组合根端到端 IT 证明。
 */
class InMemoryOnboardingStepReportingPort : OnboardingStepReportingPort {

    /** 成功回报记录（按发生顺序）。`tenantId` 是 `bigint`（原先是字符串编号）。 */
    val successes: MutableList<Pair<Long, OnboardingStep>> = CopyOnWriteArrayList()

    /** 失败回报记录（按发生顺序）。 */
    val failures: MutableList<Triple<Long, OnboardingStep, String?>> = CopyOnWriteArrayList()

    override fun reportSuccess(tenantId: Long, step: OnboardingStep, message: String?) {
        successes += tenantId to step
    }

    override fun reportFailure(tenantId: Long, step: OnboardingStep, reason: String?) {
        failures += Triple(tenantId, step, reason)
    }

    /** 清空（每个用例开始前调用）。 */
    fun reset() {
        successes.clear()
        failures.clear()
    }
}
