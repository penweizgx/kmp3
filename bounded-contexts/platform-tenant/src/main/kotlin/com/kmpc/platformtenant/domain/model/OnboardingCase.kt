package com.kmpc.platformtenant.domain.model

import com.kmpc.contracts.event.OnboardingStep
import com.kmpc.contracts.event.OnboardingStepReportedEvt
import com.kmpc.platform.domain.BaseAggregateRoot
import com.kmpc.platform.domain.requireInvariant
import java.time.Instant

/**
 * 单个入驻步骤的回报记录（E2 的载荷，也是 RM2 `steps JSON[]` 的元素）。
 *
 * @param step 步骤标识
 * @param ok 该订阅方自初始化是否成功
 * @param message 失败原因或备注；成功时为 null
 * @param reportedAt 回报时间
 */
data class StepReport(
    val step: OnboardingStep,
    val ok: Boolean,
    val message: String?,
    val reportedAt: Instant,
)

/**
 * 入驻案聚合（platform-tenant E1/E2/E3，见 platform-tenant/domain-aggregates.md）。
 *
 * 一次入驻 = 一个案；它是"租户是否具备激活条件"的**唯一判据**（[isReady]）。
 *
 * ## 为什么案例级状态不叫 FAILED
 *
 * 蓝图流程里写「任一步失败 → 进入 FAILED 待人工处理」，但 `OnboardingCase` 的状态里
 * 并没有 FAILED 字段，`TenantStatus` 也没有。本实现按"失败是可计算的"来处理：
 * 某个必需步骤被回报成 `ok=false` 时 [isReady] 自然为 false，[failedSteps] 列出它们，
 * 人工修复后**重报同一步骤**即可（[report] 是覆盖语义，天然支持重试）。
 *
 * 这样做的理由：把"失败"显式存成一个状态，就必须再定义"什么时候离开失败状态"，
 * 而那正是"重报成功"——即同一件事的两种表示，迟早不一致。
 *
 * ## 步骤集合可配
 *
 * [requiredSteps] 是案自己的数据（蓝图亦然），不是全局常量：不同期上线的订阅方
 * 不同，必需的步骤集合就不同。Phase 0.7 里只有 `SCHEMA_READY` 一个步骤有生产者
 * （identity/org 的自初始化订阅方属 Phase 4.1/5.1），因此本阶段的默认必需集合
 * 仍是"全部步骤"，但**配置成子集**才可能把租户推到 ACTIVE——这是诚实的表达：
 * 缺生产者的步骤会让租户卡在 ONBOARDING，而不是被静默跳过。
 */
class OnboardingCase private constructor(
    caseId: Long,
    /** 关联的租户 id（索引列；一个租户同时只有一个进行中的入驻案）。 */
    val tenantId: Long,
    /** 本入驻案要求收齐的步骤集合。 */
    requiredSteps: Set<OnboardingStep>,
) : BaseAggregateRoot(caseId) {

    /** 必需步骤集合；构造后不变（改集合等于换一个案）。 */
    val requiredSteps: Set<OnboardingStep> = requiredSteps.toSortedSet()

    private val reports = linkedMapOf<OnboardingStep, StepReport>()

    /** 入驻案结束（租户激活）时间；null 表示仍在进行中。 */
    var finalizedAt: Instant? = null
        private set

    /** 已回报的步骤记录，按**回报顺序**排列（RM2 就是要这条时间线）。 */
    val stepReports: List<StepReport>
        get() = reports.values.toList()

    companion object {
        fun open(
            caseId: Long,
            tenantId: Long,
            requiredSteps: Set<OnboardingStep>,
        ): OnboardingCase {
            requireInvariant(caseId > 0, "入驻案 id 不能为空")
            requireInvariant(tenantId > 0, "入驻案必须关联租户 id")
            requireInvariant(
                requiredSteps.isNotEmpty(),
                "入驻案的必需步骤集合不能为空——空集合会让「收齐即激活」变成无条件激活",
            )
            return OnboardingCase(caseId, tenantId, requiredSteps)
        }

        /** 从持久化状态重建（**不产生事件**）；`stepReports` 按传入顺序恢复时间线。 */
        fun rehydrate(
            caseId: Long,
            tenantId: Long,
            requiredSteps: Set<OnboardingStep>,
            stepReports: List<StepReport>,
            finalizedAt: Instant? = null,
        ): OnboardingCase = OnboardingCase(caseId, tenantId, requiredSteps).apply {
            stepReports.forEach { this.reports[it.step] = it }
            this.finalizedAt = finalizedAt
        }
    }

    /**
     * 回报一个步骤的结果（E2）。
     *
     * **覆盖语义**：同一步骤重复回报（含失败后重试）会替换旧记录，因此本方法天然幂等，
     * 也不会有"重复投递把步骤记了两遍"的问题。幂等消费仍由 Outbox 基座的去重表兜底
     * （同一 `eventId` 只消费一次），这里是第二道防线。
     *
     * 回报**允许包含非必需步骤**：本地步（如 `SCHEMA_READY`）与将来加入的观测步骤
     * 都该留痕，但它们不参与 [isReady] 判定。
     */
    fun report(step: OnboardingStep, ok: Boolean, at: Instant, message: String? = null) {
        requireInvariant(
            finalizedAt == null,
            "入驻案 $id 已结束（租户已激活），不再接受步骤回报：$step",
        )

        val previous = reports[step]
        reports[step] = StepReport(step = step, ok = ok, message = message, reportedAt = at)

        // 事件只在"事实变化"时发：同一结果的重复回报不产生新事件，避免下游收到无信息量的重复消息。
        // 判定必须在写入之前取值（写入后再读 `reports[step]` 只会读到自己刚写的新值，条件永远为假）。
        if (previous == null || previous.ok != ok) {
            register(
                OnboardingStepReportedEvt(
                    caseId = id,
                    tenantId = tenantId,
                    step = step,
                    ok = ok,
                    message = message,
                )
            )
        }
    }

    /** 全部必需步骤都已成功回报——激活的唯一前提。 */
    fun isReady(): Boolean = requiredSteps.all { reports[it]?.ok == true }

    /** 尚未回报的必需步骤（人工排查"卡在哪一步"用）。 */
    fun pendingSteps(): List<OnboardingStep> = requiredSteps.filter { reports[it] == null }

    /** 已回报为失败的必需步骤（R5：转人工处理的对象）。 */
    fun failedSteps(): List<OnboardingStep> = requiredSteps.filter { reports[it]?.ok == false }

    /** 标记入驻案结束；由激活流程调用（与租户激活同事务）。 */
    fun finalize(at: Instant) {
        requireInvariant(finalizedAt == null, "入驻案 $id 已经结束，不能重复结束")
        requireInvariant(isReady(), "入驻案 $id 尚未收齐必需步骤，不能结束：待回报 ${pendingSteps()}，失败 ${failedSteps()}")
        finalizedAt = at
    }
}
