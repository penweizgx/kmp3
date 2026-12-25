package com.kmpc.contracts.port

import com.kmpc.contracts.event.OnboardingStep

/**
 * 入驻步骤回报端口（各初始化订阅方消费，platform-tenant 供应）：按 `tenantId` 幂等覆盖回报步骤状态。
 * 事务语义（[reportSuccess] 加入调用方事务、[reportFailure] 独立事务）见 `docs/backend/design-notes/contracts.md` §1.3 与 ADR-0007。
 */
interface OnboardingStepReportingPort {

    /**
     * 回报某步骤**成功**（加入调用方事务：与调用方的业务写入同生共死）。
     *
     * 实现方在收齐必需步骤后会推进租户激活（"收齐即激活"），因此本方法可能改变租户状态。
     */
    fun reportSuccess(tenantId: Long, step: OnboardingStep, message: String? = null)

    /**
     * 回报某步骤**失败**（独立事务：调用方回滚后这条记录仍然存在）。
     *
     * @param reason 失败原因（会写进入驻案的步骤时间线，是运维唯一能看到的原因）
     */
    fun reportFailure(tenantId: Long, step: OnboardingStep, reason: String?)
}
