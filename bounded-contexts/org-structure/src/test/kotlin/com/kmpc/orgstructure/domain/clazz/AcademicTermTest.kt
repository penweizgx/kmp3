package com.kmpc.orgstructure.domain.clazz

import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.platform.domain.InvariantViolationException
import java.time.Instant
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 学期聚合（V4.4）的规则测试。
 *
 * 覆盖四组语义：① 定义/修订的事件与字段；② `PROMOTION` / `FREE` 的形状不变量；
 * ③ 升级型重叠由应用层按"可用集合"判定（本类只验证聚合提供的区间相交原语与覆盖对例外）；
 * ④ C13「已被班级引用」的 `confirmReinterpretHistory` 确认守卫。
 *
 * 唯一性/重叠的**跨聚合**编排在 `AcademicTermCommandHandlerTest`；推定值与软提示在
 * `AcademicTermPolicyTest`。
 */
class AcademicTermTest {
    private val tenantId = 9000501L
    private val termId = 101L
    private val at = Instant.parse("2026-01-01T00:00:00Z")

    private val autumnFrom = LocalDate.of(2026, 9, 1)
    private val autumnTo = LocalDate.of(2027, 2, 24)

    private fun definePromotion(
        id: Long = termId,
        campusId: Long? = null,
        year: Int? = 2026,
        ordinalInYear: Int? = 1,
        from: LocalDate = autumnFrom,
        to: LocalDate = autumnTo,
        name: String = "2026 秋季学期",
    ) = AcademicTerm.define(
        termId = id,
        tenantId = tenantId,
        campusId = campusId,
        termType = AcademicTermType.PROMOTION,
        name = name,
        fromDate = from,
        toDate = to,
        year = year,
        ordinalInYear = ordinalInYear,
        schemeVersion = 1,
        definedAt = at,
    )

    private fun defineFree(
        id: Long = termId,
        campusId: Long? = null,
        year: Int? = null,
        ordinalInYear: Int? = null,
        from: LocalDate = LocalDate.of(2027, 1, 20),
        to: LocalDate = LocalDate.of(2027, 2, 5),
    ) = AcademicTerm.define(
        termId = id,
        tenantId = tenantId,
        campusId = campusId,
        termType = AcademicTermType.FREE,
        name = "2027 寒假集训",
        fromDate = from,
        toDate = to,
        year = year,
        ordinalInYear = ordinalInYear,
        schemeVersion = 1,
        definedAt = at,
    )

    private fun revise(
        term: AcademicTerm,
        name: String? = null,
        year: Int? = null,
        fromDate: LocalDate? = null,
        toDate: LocalDate? = null,
        reinterpretConfirmed: Boolean = false,
        referencedByClazzCount: Int = 0,
        systemOrdinalInYear: Int? = term.ordinalInYear,
        reason: String = "调整校历",
    ): Set<String> = term.revise(
        tenantId = tenantId,
        name = name,
        year = year,
        fromDate = fromDate,
        toDate = toDate,
        reinterpretConfirmed = reinterpretConfirmed,
        referencedByClazzCount = referencedByClazzCount,
        systemOrdinalInYear = systemOrdinalInYear,
        reason = reason,
        changedAt = at,
    )

    @Test
    fun `定义升级型学期发出事件并带最终 year 与序号`() {
        val term = definePromotion()
        val event = assertIs<AcademicTermDefinedEvt>(term.pendingEvents.single())
        assertEquals(termId, event.termId)
        assertEquals(tenantId, event.tenantId)
        assertEquals(AcademicTermType.PROMOTION, event.termType)
        assertEquals(2026, event.year)
        assertEquals(1, event.ordinalInYear)
        assertEquals(autumnFrom, event.fromDate)
    }

    @Test
    fun `自由型学期的 year 与 ordinalInYear 恒为 null`() {
        val term = defineFree()
        assertNull(term.year)
        assertNull(term.ordinalInYear)
        assertFalse(term.isPromotion)
        val event = assertIs<AcademicTermDefinedEvt>(term.pendingEvents.single())
        assertNull(event.year)
        assertNull(event.ordinalInYear)
    }

    @Test
    fun `自由型学期提交 year 被拒绝`() {
        val failure = assertFailsWith<BizException> { defineFree(year = 2026) }
        assertEquals(ErrorCode.PARAM_INVALID, failure.errorCode)
        assertTrue(failure.message!!.contains("自由型"))
    }

    @Test
    fun `自由型学期提交 ordinalInYear 被拒绝`() {
        val failure = assertFailsWith<BizException> { defineFree(ordinalInYear = 1) }
        assertEquals(ErrorCode.PARAM_INVALID, failure.errorCode)
    }

    @Test
    fun `升级型学期缺 year 或缺序号被拒绝`() {
        assertFailsWith<BizException> { definePromotion(year = null) }
        assertFailsWith<BizException> { definePromotion(ordinalInYear = null) }
    }

    @Test
    fun `升级型学期年份范围只允许 year 与 year 加一`() {
        // 边界年份 ∈ {year, year+1} 是唯一的 year 硬校验。
        definePromotion(from = LocalDate.of(2026, 9, 1), to = LocalDate.of(2027, 2, 24))
        val failure = assertFailsWith<BizException> {
            definePromotion(from = LocalDate.of(2028, 9, 1), to = LocalDate.of(2029, 2, 24))
        }
        assertTrue(failure.message!!.contains("年份"))
    }

    @Test
    fun `学期日期必须合法`() {
        val failure = assertFailsWith<InvariantViolationException> {
            definePromotion(from = LocalDate.of(2027, 1, 31), to = LocalDate.of(2027, 1, 1))
        }
        assertTrue(failure.message!!.contains("起止日期"))
    }

    @Test
    fun `学期名称长度上限为 64 且不允许空白`() {
        definePromotion(name = "学".repeat(64))
        val tooLong = assertFailsWith<BizException> { definePromotion(name = "学".repeat(65)) }
        assertTrue(tooLong.message!!.contains("64"))
        assertFailsWith<InvariantViolationException> { definePromotion(name = "  ") }
    }

    @Test
    fun `未被引用的学期可直接改 year 与边界`() {
        val term = definePromotion()
        term.pullPendingEvents()
        val changed = revise(
            term,
            year = 2027,
            fromDate = LocalDate.of(2027, 9, 1),
            toDate = LocalDate.of(2028, 2, 20),
            systemOrdinalInYear = 1,
        )
        assertEquals(setOf("year", "fromDate", "toDate"), changed)
        val event = assertIs<AcademicTermRevisedEvt>(term.pendingEvents.single())
        assertEquals(2026, event.yearBefore)
        assertEquals(2027, event.yearAfter)
        assertFalse(event.reinterpretedHistory)
        assertEquals(0, event.referencedByClazzCount)
    }

    @Test
    fun `已被班级引用时改名不受限`() {
        val term = definePromotion()
        term.pullPendingEvents()
        revise(term, name = "2026 秋季学期（更名）", referencedByClazzCount = 3)
        val event = assertIs<AcademicTermRevisedEvt>(term.pendingEvents.single())
        assertEquals(setOf("name"), event.changedFields)
        assertEquals("2026 秋季学期", event.beforeName)
        assertEquals("2026 秋季学期（更名）", event.afterName)
    }

    @Test
    fun `已被班级引用时改 year 或边界必须带 confirmReinterpretHistory`() {
        val term = definePromotion()
        term.pullPendingEvents()
        val failure = assertFailsWith<BizException> {
            revise(term, fromDate = LocalDate.of(2026, 9, 5), referencedByClazzCount = 3)
        }
        assertEquals(ErrorCode.PARAM_INVALID, failure.errorCode)
        assertTrue(failure.message!!.contains("3 个班级"))
        // 拒绝必须发生在状态变更之前。
        assertEquals(autumnFrom, term.fromDate)
        assertTrue(term.pendingEvents.isEmpty())
    }

    @Test
    fun `带确认后改 year 与边界成功并记录重解释标记`() {
        val term = definePromotion()
        term.pullPendingEvents()
        val changed = revise(
            term,
            year = 2027,
            fromDate = LocalDate.of(2027, 9, 1),
            toDate = LocalDate.of(2028, 2, 20),
            reinterpretConfirmed = true,
            referencedByClazzCount = 3,
            systemOrdinalInYear = 1,
        )
        assertEquals(setOf("year", "fromDate", "toDate"), changed)
        val event = assertIs<AcademicTermRevisedEvt>(term.pendingEvents.single())
        assertTrue(event.reinterpretedHistory)
        assertEquals(3, event.referencedByClazzCount)
    }

    @Test
    fun `无变化修订不发出事件`() {
        val term = definePromotion()
        term.pullPendingEvents()
        val changed = revise(term, name = "2026 秋季学期", referencedByClazzCount = 5)
        assertTrue(changed.isEmpty())
        assertTrue(term.pendingEvents.isEmpty())
    }

    @Test
    fun `修订按系统排定的序号落库并在事件里回显`() {
        val term = definePromotion(ordinalInYear = 1)
        term.pullPendingEvents()
        // 组内插入了一个更早的学期 ⇒ 系统把本学期的位次改排为 2。
        val changed = revise(term, systemOrdinalInYear = 2)
        assertEquals(setOf("ordinalInYear"), changed)
        assertEquals(2, term.ordinalInYear)
        val event = assertIs<AcademicTermRevisedEvt>(term.pendingEvents.single())
        assertEquals(2, event.ordinalInYear)
    }

    @Test
    fun `自由型学期修订提交 year 被拒绝`() {
        val term = defineFree()
        term.pullPendingEvents()
        val failure = assertFailsWith<BizException> { revise(term, year = 2026) }
        assertEquals(ErrorCode.PARAM_INVALID, failure.errorCode)
    }

    @Test
    fun `时间状态按日期派生`() {
        val term = definePromotion()
        assertEquals(AcademicTermTimeStatus.PLANNED, term.timeStatus(LocalDate.of(2026, 8, 31)))
        assertEquals(AcademicTermTimeStatus.ACTIVE, term.timeStatus(LocalDate.of(2026, 11, 1)))
        assertEquals(AcademicTermTimeStatus.ACTIVE, term.timeStatus(autumnTo))
        assertEquals(AcademicTermTimeStatus.ENDED, term.timeStatus(LocalDate.of(2027, 2, 25)))
        // 自由型同样按日期派生：timeStatus 与升级轴无关。
        assertEquals(AcademicTermTimeStatus.ACTIVE, defineFree().timeStatus(LocalDate.of(2027, 2, 1)))
    }

    @Test
    fun `重叠判断用于应用层冲突校验`() {
        val term = definePromotion()
        val other = definePromotion(
            id = 102L,
            year = 2026,
            from = LocalDate.of(2027, 2, 24),
            to = LocalDate.of(2027, 7, 15),
        )
        // 含端点相交：升级型不得共用边界日。
        assertTrue(term.overlaps(other))
        assertTrue(term.overlaps(other.fromDate, other.toDate))
        assertFalse(term.overlaps(LocalDate.of(2027, 3, 1), LocalDate.of(2027, 7, 15)))
    }

    @Test
    fun `覆盖对例外只在校区级与租户级同序号时成立`() {
        val tenantTerm = AcademicTermSummary(
            termId = 1L,
            name = "租户级 2026 秋季",
            campusId = null,
            termType = AcademicTermType.PROMOTION,
            year = 2026,
            ordinalInYear = 1,
            fromDate = autumnFrom,
            toDate = autumnTo,
        )
        assertTrue(
            AcademicTermScopePolicy.isCampusOverridePair(
                scope = 7L,
                year = 2026,
                ordinalInYear = 1,
                other = tenantTerm,
            ),
        )
        // 序号不同 ⇒ 不是覆盖对，必须按重叠拒绝。
        assertFalse(
            AcademicTermScopePolicy.isCampusOverridePair(
                scope = 7L,
                year = 2026,
                ordinalInYear = 2,
                other = tenantTerm,
            ),
        )
        // 租户级学期不存在"覆盖校区默认"这种关系。
        assertFalse(
            AcademicTermScopePolicy.isCampusOverridePair(
                scope = null,
                year = 2026,
                ordinalInYear = 1,
                other = tenantTerm,
            ),
        )
    }

    @Test
    fun `restore 不重放校验也不注册事件`() {
        val restored = AcademicTerm.restore(
            termId = 900L,
            campusId = 7L,
            termType = AcademicTermType.PROMOTION,
            name = "2026 秋季学期",
            fromDate = autumnFrom,
            toDate = autumnTo,
            year = 2026,
            ordinalInYear = 2,
            schemeVersion = 1,
            version = 5,
        )
        assertEquals(5L, restored.version)
        assertEquals(2, restored.ordinalInYear)
        assertTrue(restored.pendingEvents.isEmpty())
    }
}
