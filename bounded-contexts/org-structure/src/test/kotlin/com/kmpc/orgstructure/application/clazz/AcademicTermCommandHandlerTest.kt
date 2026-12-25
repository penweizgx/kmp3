package com.kmpc.orgstructure.application.clazz

import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.orgstructure.domain.clazz.AcademicTerm
import com.kmpc.orgstructure.domain.clazz.AcademicTermRepository
import com.kmpc.orgstructure.domain.clazz.AcademicTermRuleQueryPort
import com.kmpc.orgstructure.domain.clazz.AcademicTermSummary
import com.kmpc.orgstructure.domain.clazz.AcademicTermType
import com.kmpc.orgstructure.domain.clazz.AcademicTermIdGenerator
import com.kmpc.platform.domain.DomainEvent
import com.kmpc.platform.outbox.OutboxRecorder
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class AcademicTermCommandHandlerTest {
    private val today: LocalDate = LocalDate.of(2026, 9, 25)
    private val requestedAt: Instant = today.atStartOfDay().toInstant(java.time.ZoneOffset.UTC)

    private fun meta(tenantId: Long = 9000101) = ClazzCommandMeta(
        commandId = UUID.randomUUID(),
        tenantId = tenantId,
        actorId = 1L,
        requestedAt = requestedAt,
    )

    // ── 学期命令（V4.4：year 可填/推定 + 序号系统排定 + 升级型重叠） ──────────

    private fun termHandler(
        terms: InMemoryTermRepository = InMemoryTermRepository(),
        rules: FakeTermRules = FakeTermRules(),
    ) = AcademicTermCommandHandler(terms, rules, SequenceIds(), TermRecordingOutbox())

    private fun defineCmd(
        campusId: Long? = null,
        termType: AcademicTermType = AcademicTermType.PROMOTION,
        name: String = "2026 秋季学期",
        year: Int? = 2026,
        fromDate: LocalDate = today,
        toDate: LocalDate = today.plusMonths(4),
    ) = DefineAcademicTermCmd(
        meta = meta(),
        campusId = campusId,
        termType = termType,
        name = name,
        fromDate = fromDate,
        toDate = toDate,
        year = year,
        schemeVersion = 1,
    )

    @Test
    fun `define term 未提交 year 时用推定值`() {
        // 已有 2026 学年（9 月起始）；录 2027-03-01 的春季学期 ⇒ 推定 2026 而不是 2027。
        val rules = FakeTermRules(terms = listOf(summary(1L, 2026, LocalDate.of(2026, 9, 1), LocalDate.of(2027, 2, 24))))
        val terms = InMemoryTermRepository()
        val result = termHandler(terms, rules).handle(
            defineCmd(year = null, fromDate = LocalDate.of(2027, 3, 1), toDate = LocalDate.of(2027, 7, 15)),
        )
        val saved = terms.byId.getValue(result.aggregateId.toLong())
        assertEquals(2026, saved.year)
        // 系统按 (scope, year) 内 fromDate 排定：晚于秋季学期 ⇒ 第 2 个。
        assertEquals(2, saved.ordinalInYear)
    }

    @Test
    fun `define term 提交 year 时以提交值为准`() {
        val rules = FakeTermRules(terms = listOf(summary(1L, 2026, LocalDate.of(2026, 9, 1), LocalDate.of(2027, 2, 24))))
        val terms = InMemoryTermRepository()
        // 推定会给出 2026，但人工填 2027 就必须落 2027（系统不得偷偷改用推定值）。
        val result = termHandler(terms, rules).handle(
            defineCmd(year = 2027, fromDate = LocalDate.of(2027, 9, 1), toDate = LocalDate.of(2028, 2, 24)),
        )
        assertEquals(2027, terms.byId.getValue(result.aggregateId.toLong()).year)
    }

    @Test
    fun `define term 自由型不占号且 year 为 null`() {
        val terms = InMemoryTermRepository()
        val result = termHandler(terms).handle(
            defineCmd(termType = AcademicTermType.FREE, name = "2027 寒假集训", year = null, toDate = today.plusMonths(5)),
        )
        val saved = terms.byId.getValue(result.aggregateId.toLong())
        assertNull(saved.year)
        assertNull(saved.ordinalInYear)
    }

    @Test
    fun `define term 升级型重叠在写入前被拒并回显冲突学期`() {
        val existing = summary(1L, 2026, LocalDate.of(2026, 9, 1), LocalDate.of(2027, 2, 24), name = "2026 秋季学期")
        val terms = InMemoryTermRepository()
        val rules = FakeTermRules(terms = listOf(existing))

        val failure = assertFailsWith<BizException> {
            termHandler(terms, rules).handle(
                defineCmd(year = 2026, fromDate = LocalDate.of(2027, 1, 5), toDate = LocalDate.of(2027, 7, 15)),
            )
        }

        assertEquals(ErrorCode.PARAM_INVALID, failure.errorCode)
        assertTrue(failure.message!!.contains("2026 秋季学期"))
        assertEquals(listOf("1"), (failure.data as Map<*, *>)["conflictingTermIds"])
        assertTrue(terms.byId.isEmpty(), "拒绝必须发生在任何写入之前")
    }

    @Test
    fun `define term 校区级覆盖租户默认允许并存`() {
        // 租户级 2026 学年秋季学期是第 1 个；校区级新学期的 (year, ordinal) 也是 (2026, 1) ⇒ 覆盖对，不是冲突。
        val tenantTerm = summary(1L, 2026, LocalDate.of(2026, 9, 1), LocalDate.of(2027, 2, 24), campusId = null)
        val rules = FakeTermRules(terms = listOf(tenantTerm))
        val terms = InMemoryTermRepository()

        val result = termHandler(terms, rules).handle(
            defineCmd(campusId = 7L, year = 2026, fromDate = LocalDate.of(2026, 9, 1), toDate = LocalDate.of(2027, 2, 24)),
        )

        val saved = terms.byId.getValue(result.aggregateId.toLong())
        assertEquals(7L, saved.campusId)
        assertEquals(1, saved.ordinalInYear)
    }

    @Test
    fun `define term 自由型可与升级型重叠`() {
        val existing = summary(1L, 2026, LocalDate.of(2026, 9, 1), LocalDate.of(2027, 2, 24))
        val terms = InMemoryTermRepository()
        val result = termHandler(terms, FakeTermRules(terms = listOf(existing))).handle(
            defineCmd(termType = AcademicTermType.FREE, name = "秋季集训", year = null, fromDate = LocalDate.of(2026, 10, 1), toDate = LocalDate.of(2026, 10, 20)),
        )
        assertEquals(AcademicTermType.FREE, terms.byId.getValue(result.aggregateId.toLong()).termType)
    }

    @Test
    fun `define term 自由型提交 year 被拒`() {
        val failure = assertFailsWith<BizException> {
            termHandler().handle(defineCmd(termType = AcademicTermType.FREE, name = "寒假集训", year = 2026))
        }
        assertEquals(ErrorCode.PARAM_INVALID, failure.errorCode)
    }

    @Test
    fun `revise term 未被引用时可直接改 year 与边界`() {
        val terms = InMemoryTermRepository()
        val handler = termHandler(terms, FakeTermRules(referencedCount = 0))
        val created = handler.handle(defineCmd())
        val termId = created.aggregateId.toLong()

        handler.handle(
            ReviseAcademicTermCmd(
                meta = meta(),
                termId = termId,
                year = 2027,
                fromDate = LocalDate.of(2027, 9, 1),
                toDate = LocalDate.of(2028, 2, 24),
                reason = "学年填错，改正",
            ),
        )

        val saved = terms.byId.getValue(termId)
        assertEquals(2027, saved.year)
        assertEquals(LocalDate.of(2027, 9, 1), saved.fromDate)
    }

    @Test
    fun `revise term 已被引用时改 year 未确认被拒`() {
        val terms = InMemoryTermRepository()
        val handler = termHandler(terms, FakeTermRules(referencedCount = 4))
        val created = handler.handle(defineCmd())
        val termId = created.aggregateId.toLong()

        val failure = assertFailsWith<BizException> {
            handler.handle(
                ReviseAcademicTermCmd(meta = meta(), termId = termId, year = 2027, reason = "改学年"),
            )
        }

        assertEquals(ErrorCode.PARAM_INVALID, failure.errorCode)
        assertTrue(failure.message!!.contains("4 个班级"))
        assertEquals(2026, terms.byId.getValue(termId).year, "被拒后不得改动任何字段")
    }

    @Test
    fun `revise term 已被引用时改名不受限`() {
        val terms = InMemoryTermRepository()
        val handler = termHandler(terms, FakeTermRules(referencedCount = 4))
        val created = handler.handle(defineCmd())
        val termId = created.aggregateId.toLong()

        handler.handle(
            ReviseAcademicTermCmd(meta = meta(), termId = termId, name = "2026 秋季学期（更名）", reason = "统一命名"),
        )

        assertEquals("2026 秋季学期（更名）", terms.byId.getValue(termId).name)
    }

    @Test
    fun `revise term 已被引用时带确认可改 year`() {
        val terms = InMemoryTermRepository()
        val handler = termHandler(terms, FakeTermRules(referencedCount = 4))
        val created = handler.handle(defineCmd())
        val termId = created.aggregateId.toLong()

        // 改 year 必须连边界一起改：年份范围硬校验要求 fromDate/toDate 的年份 ∈ {year, year+1}。
        handler.handle(
            ReviseAcademicTermCmd(
                meta = meta(),
                termId = termId,
                year = 2027,
                fromDate = LocalDate.of(2027, 9, 1),
                toDate = LocalDate.of(2028, 2, 24),
                confirmReinterpretHistory = true,
                reason = "学年填错，确认重解释历史",
            ),
        )

        assertEquals(2027, terms.byId.getValue(termId).year)
        assertEquals(LocalDate.of(2027, 9, 1), terms.byId.getValue(termId).fromDate)
    }

    @Test
    fun `revise term 只改 year 不改边界时被年份范围校验拒绝`() {
        val terms = InMemoryTermRepository()
        val handler = termHandler(terms, FakeTermRules(referencedCount = 4))
        val created = handler.handle(defineCmd())
        val termId = created.aggregateId.toLong()

        val failure = assertFailsWith<BizException> {
            handler.handle(
                ReviseAcademicTermCmd(
                    meta = meta(),
                    termId = termId,
                    year = 2027,
                    confirmReinterpretHistory = true,
                    reason = "只改 year",
                ),
            )
        }

        assertEquals(ErrorCode.PARAM_INVALID, failure.errorCode)
        assertTrue(failure.message!!.contains("年份"))
    }

    @Test
    fun `revise term 学期不存在返回 20004`() {
        val failure = assertFailsWith<BizException> {
            termHandler().handle(ReviseAcademicTermCmd(meta = meta(), termId = 999L, name = "x", reason = "改"))
        }
        assertEquals(ErrorCode.ACADEMIC_TERM_NOT_FOUND, failure.errorCode)
    }

    private fun summary(
        termId: Long,
        year: Int,
        from: LocalDate,
        to: LocalDate,
        campusId: Long? = null,
        ordinalInYear: Int = 1,
        name: String = "学期 $termId",
    ) = AcademicTermSummary(
        termId = termId,
        name = name,
        campusId = campusId,
        termType = AcademicTermType.PROMOTION,
        year = year,
        ordinalInYear = ordinalInYear,
        fromDate = from,
        toDate = to,
    )
}

private class SequenceIds : AcademicTermIdGenerator {
    private var termId = 100L
    override fun nextAcademicTermId(): Long = ++termId
}

private class InMemoryTermRepository : AcademicTermRepository {
    val byId = mutableMapOf<Long, AcademicTerm>()
    val reorderedGroups = mutableListOf<Pair<Long?, Int>>()
    override fun findById(termId: Long): AcademicTerm? = byId[termId]
    override fun save(term: AcademicTerm) {
        byId[term.termId] = term
    }

    override fun reorderOrdinalsInGroup(scope: Long?, year: Int, reservedSlot: AcademicTermSummary?) {
        // 真实实现的"两阶段落位"由 `JpaAcademicTermRepository` 测试覆盖（需要真库）；
        // 这里只记录调用，验证命令层把重排交给了端口而不是自己逐行改。
        reorderedGroups += scope to year
    }
}

/**
 * 学期跨聚合规则的替身。
 *
 * 真实实现（`JpaAcademicTermRuleQueryService`）的口径是"该 scope 可用集合 = 本校区级 ∪ 租户级"，
 * 替身按同一口径过滤：**测试里喂进去的集合就是"该租户全部升级型学期"**，
 * 这样"可用集合"与"全量"两条读法都能被同一份数据驱动。
 */
private class FakeTermRules(
    var terms: List<AcademicTermSummary> = emptyList(),
    var referencedCount: Int = 0,
) : AcademicTermRuleQueryPort {
    override fun availablePromotionTerms(campusId: Long?): List<AcademicTermSummary> =
        if (campusId == null) {
            terms.filter { it.campusId == null }
        } else {
            terms.filter { it.campusId == null || it.campusId == campusId }
        }

    override fun allPromotionTerms(): List<AcademicTermSummary> = terms

    override fun referencedByClazzCount(termId: Long): Int = referencedCount
}

private class TermRecordingOutbox : OutboxRecorder {
    val events = mutableListOf<DomainEvent>()
    override fun record(events: List<DomainEvent>) {
        this.events += events
    }
}
