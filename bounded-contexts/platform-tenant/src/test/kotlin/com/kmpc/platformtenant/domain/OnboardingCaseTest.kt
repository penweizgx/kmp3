package com.kmpc.platformtenant.domain.model

import com.kmpc.contracts.event.OnboardingStep
import com.kmpc.contracts.event.OnboardingStepReportedEvt
import com.kmpc.platform.domain.InvariantViolationException
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 入驻案聚合的不变量单测（纯领域，不启动 Spring）。
 *
 * 入驻案是"租户能否激活"的唯一判据，因此这里的每条用例都直接对应一个业务后果：
 * 收齐判定、失败留痕（R5）、覆盖式重试、结束后拒绝回报。
 */
class OnboardingCaseTest {

    private val now: Instant = Instant.parse("2026-09-16T08:00:00Z")

    /**
     * 入驻案 id（占位值）。
     *
     * 主键归一为 `Long` 之前这里用 `"case-1"` / `"case-2"` 这类占位串；类型归一后
     * 非数字 id **在类型上就不可表达**，因此占位串换成任意正整数——本类是纯领域单测，
     * 案 id 的唯一要求是 `> 0`（`OnboardingCase.open` 的守卫），它既不进表名也不参与编号推导。
     */
    private val caseId: Long = 1L

    /** 第二个入驻案 id（"非必需步骤"用例需要一个不同的案）。 */
    private val otherCaseId: Long = 2L

    @Test
    fun `新建的入驻案未收齐且待回报为全部必需步骤`() {
        val onboardingCase = newCase()

        assertFalse(onboardingCase.isReady())
        assertEquals(listOf(OnboardingStep.SCHEMA_READY, OnboardingStep.IDENTITY_LINK), onboardingCase.pendingSteps())
        assertEquals(emptyList(), onboardingCase.failedSteps())
        assertNull(onboardingCase.finalizedAt)
    }

    @Test
    fun `必需步骤集合不能为空`() {
        // 空集合会让"收齐即激活"退化成无条件激活——这是最容易被忽略的放宽方式
        val failure = assertFailsWith<InvariantViolationException> {
            OnboardingCase.open(caseId, 9000401L, emptySet())
        }
        assertTrue(failure.message!!.contains("不能为空"))
    }

    @Test
    fun `收齐全部必需步骤后才就绪`() {
        val onboardingCase = newCase()

        onboardingCase.report(OnboardingStep.SCHEMA_READY, ok = true, at = now)
        assertFalse(onboardingCase.isReady(), "只回报一步不应就绪")

        onboardingCase.report(OnboardingStep.IDENTITY_LINK, ok = true, at = now)
        assertTrue(onboardingCase.isReady())
        assertEquals(emptyList(), onboardingCase.pendingSteps())
    }

    @Test
    fun `失败步骤计入 failedSteps 且不阻断重试`() {
        val onboardingCase = newCase()
        onboardingCase.report(OnboardingStep.SCHEMA_READY, ok = true, at = now)
        onboardingCase.report(OnboardingStep.IDENTITY_LINK, ok = false, at = now, message = "identity 建号失败")

        assertFalse(onboardingCase.isReady())
        assertEquals(listOf(OnboardingStep.IDENTITY_LINK), onboardingCase.failedSteps())
        assertEquals(emptyList(), onboardingCase.pendingSteps(), "失败也是回报过，不该同时算作待回报")

        // R5：不自动补偿删除，人工修复后重报同一步骤即可（覆盖语义）
        onboardingCase.report(OnboardingStep.IDENTITY_LINK, ok = true, at = now.plusSeconds(600))
        assertTrue(onboardingCase.isReady())
        assertEquals(emptyList(), onboardingCase.failedSteps())
    }

    @Test
    fun `回报是覆盖语义且重复回报同样结果不重复发事件`() {
        val onboardingCase = newCase()
        onboardingCase.report(OnboardingStep.SCHEMA_READY, ok = true, at = now)
        val afterFirst = onboardingCase.pendingEvents.size

        onboardingCase.report(OnboardingStep.SCHEMA_READY, ok = true, at = now.plusSeconds(1))

        assertEquals(afterFirst, onboardingCase.pendingEvents.size, "结果未变化不应产生新事件")
        assertEquals(1, onboardingCase.stepReports.count { it.step == OnboardingStep.SCHEMA_READY })

        // 结果变化（失败 → 成功）必须发事件：下游就是靠它知道"这一步真的好了"
        onboardingCase.report(OnboardingStep.SCHEMA_READY, ok = false, at = now.plusSeconds(2))
        assertEquals(afterFirst + 1, onboardingCase.pendingEvents.size)
    }

    @Test
    fun `回报事件携带案与租户标识`() {
        val onboardingCase = newCase()
        onboardingCase.report(OnboardingStep.SCHEMA_READY, ok = true, at = now, message = "已克隆 2 张分表")

        val event = onboardingCase.pendingEvents.single() as OnboardingStepReportedEvt
        assertEquals(caseId, event.caseId)
        assertEquals(9000401L, event.tenantId)
        assertEquals(OnboardingStep.SCHEMA_READY, event.step)
        assertTrue(event.ok)
        assertEquals("已克隆 2 张分表", event.message)
    }

    @Test
    fun `未收齐不得结束入驻案`() {
        val onboardingCase = newCase()
        onboardingCase.report(OnboardingStep.SCHEMA_READY, ok = true, at = now)

        val failure = assertFailsWith<InvariantViolationException> { onboardingCase.finalize(now) }
        assertTrue(failure.message!!.contains("尚未收齐"))
        assertNull(onboardingCase.finalizedAt)
    }

    @Test
    fun `结束后不再接受步骤回报`() {
        val onboardingCase = newCase()
        onboardingCase.report(OnboardingStep.SCHEMA_READY, ok = true, at = now)
        onboardingCase.report(OnboardingStep.IDENTITY_LINK, ok = true, at = now)
        onboardingCase.finalize(now)

        assertFailsWith<InvariantViolationException> {
            onboardingCase.report(OnboardingStep.RESOURCE_WARMUP, ok = true, at = now)
        }
        assertFailsWith<InvariantViolationException> { onboardingCase.finalize(now) }
    }

    @Test
    fun `非必需步骤的回报只留痕不参与就绪判定`() {
        // 本地步（SCHEMA_READY）在其它配置下可能不是必需步骤；
        // 允许回报非必需步骤是为了让"做过什么"始终有记录
        val onboardingCase = OnboardingCase.open(
            caseId = otherCaseId,
            tenantId = 9000401L,
            requiredSteps = setOf(OnboardingStep.IDENTITY_LINK),
        )

        onboardingCase.report(OnboardingStep.SCHEMA_READY, ok = true, at = now)
        assertFalse(onboardingCase.isReady(), "非必需步骤不该让案就绪")

        onboardingCase.report(OnboardingStep.IDENTITY_LINK, ok = true, at = now)
        assertTrue(onboardingCase.isReady())
        assertEquals(2, onboardingCase.stepReports.size)
    }

    @Test
    fun `重建入驻案恢复时间线且不产生事件`() {
        val reports = listOf(
            StepReport(OnboardingStep.SCHEMA_READY, ok = true, message = null, reportedAt = now),
            StepReport(OnboardingStep.IDENTITY_LINK, ok = true, message = null, reportedAt = now),
        )

        val restored = OnboardingCase.rehydrate(
            caseId = caseId,
            tenantId = 9000401L,
            requiredSteps = setOf(OnboardingStep.SCHEMA_READY, OnboardingStep.IDENTITY_LINK),
            stepReports = reports,
            finalizedAt = now,
        )

        assertTrue(restored.pendingEvents.isEmpty())
        assertTrue(restored.isReady())
        assertEquals(reports, restored.stepReports)
        assertEquals(now, restored.finalizedAt)
    }

    private fun newCase(): OnboardingCase = OnboardingCase.open(
        caseId = caseId,
        tenantId = 9000401L,
        requiredSteps = setOf(OnboardingStep.SCHEMA_READY, OnboardingStep.IDENTITY_LINK),
    )
}
