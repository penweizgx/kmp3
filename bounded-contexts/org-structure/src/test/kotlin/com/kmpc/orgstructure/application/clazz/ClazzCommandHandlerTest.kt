package com.kmpc.orgstructure.application.clazz

import com.kmpc.contracts.event.ClazzClosedEvt
import com.kmpc.contracts.event.ClazzOpenedEvt
import com.kmpc.contracts.event.ClazzReopenedEvt
import com.kmpc.contracts.event.ClazzRevisedEvt
import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.contracts.vo.ClazzStatus
import com.kmpc.contracts.vo.ClazzType
import com.kmpc.contracts.vo.SchoolStage
import com.kmpc.orgstructure.application.clazz.ClazzCommandMeta
import com.kmpc.orgstructure.domain.clazz.Clazz
import com.kmpc.orgstructure.domain.clazz.ClazzFixtures.AUTUMN_2026
import com.kmpc.orgstructure.domain.clazz.ClazzFixtures.AUTUMN_2027
import com.kmpc.orgstructure.domain.clazz.ClazzFixtures.CAMPUS_ID
import com.kmpc.orgstructure.domain.clazz.ClazzFixtures.TENANT_ID
import com.kmpc.orgstructure.domain.clazz.ClazzFixtures.WINTER_CAMP
import com.kmpc.orgstructure.domain.clazz.ClazzFixtures.allTerms
import com.kmpc.orgstructure.domain.clazz.ClazzFixtures.openedAt
import com.kmpc.orgstructure.domain.clazz.ClazzGradeLevelOutOfDomainException
import com.kmpc.orgstructure.domain.clazz.ClazzIdGenerator
import com.kmpc.orgstructure.domain.clazz.ClazzNotFoundException
import com.kmpc.orgstructure.domain.clazz.ClazzRepository
import com.kmpc.orgstructure.domain.clazz.ClazzRuleQueryPort
import com.kmpc.orgstructure.domain.clazz.ClazzTermNotFoundException
import com.kmpc.orgstructure.domain.clazz.ClazzTermQueryPort
import com.kmpc.orgstructure.domain.clazz.ClazzTermSnapshot
import com.kmpc.orgstructure.domain.clazz.CampusQueryPort
import com.kmpc.orgstructure.domain.clazz.availableTermsOf
import com.kmpc.orgstructure.domain.orgnode.OrgNodeNumbering
import com.kmpc.platform.domain.DomainEvent
import com.kmpc.platform.domain.InvariantViolationException
import com.kmpc.platform.outbox.OutboxRecorder
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 班级命令处理器（OC5~OC8）：编排、跨聚合守卫与发件箱。
 *
 * 全部用内存替身（真库用例在 app 的 IT 里）：这里要钉的是**顺序与拒绝点**——
 * 跨上下文的事实（校区、学期、展示名、在读学生）都在**动聚合之前**查，因此被拒时
 * 仓储里不会留下任何改动。这正是"拒绝必须发生在任何状态变更之前"的可测形态。
 */
class ClazzCommandHandlerTest {

    private val terms = FakeTerms(allTerms())
    private val rules = FakeRules()
    private val campuses = FakeCampuses()
    private val clazzes = InMemoryClazzRepository()
    private val outbox = RecordingOutbox()
    private val nextSubSequence = 7

    private val handler = ClazzCommandHandler(
        clazzes = clazzes,
        terms = terms,
        rules = rules,
        campuses = campuses,
        ids = ClazzIdGenerator { _, campusId -> OrgNodeNumbering.subUnitId(campusId, nextSubSequence) },
        outbox = outbox,
    )

    private fun meta(at: Instant = openedAt()): ClazzCommandMeta = ClazzCommandMeta(
        commandId = UUID.randomUUID(),
        tenantId = TENANT_ID,
        actorId = 1L,
        requestedAt = at,
    )

    private fun openCmd(
        name: String = "太阳班",
        startGradeLevel: String? = "K2",
        startTermId: Long = AUTUMN_2026.termId,
        endTermId: Long? = null,
        capacity: Int? = 30,
        clazzType: ClazzType = ClazzType.PROMOTION,
        gradeLevel: String? = null,
        campusId: Long = CAMPUS_ID,
    ): OpenClazzCmd = OpenClazzCmd(
        meta = meta(),
        campusId = campusId,
        clazzType = clazzType,
        name = name,
        startTermId = startTermId,
        startGradeLevel = startGradeLevel,
        gradeLevel = gradeLevel,
        endTermId = endTermId,
        capacity = capacity,
    )

    // ── OC5 建班 ─────────────────────────────────────────────────────────────

    @Test
    fun `建班发号落库并发 ClazzOpenedEvt`() {
        val result = handler.handle(openCmd())

        assertEquals(OrgNodeNumbering.subUnitId(CAMPUS_ID, nextSubSequence).toString(), result.aggregateId)
        assertEquals(listOf("ClazzOpenedEvt"), result.eventTypes)
        // 插入行的 `opt_version` 就是 0 ⇒ 回执版本必须是 0，客户端下一次修改拿它当 expectedVersion 才成立。
        assertEquals(0L, result.version)

        val saved = clazzes.store.values.single()
        assertEquals("太阳班", saved.name)
        assertEquals(AUTUMN_2026.termId, saved.startTermId)
        assertEquals(ClazzStatus.ACTIVE, saved.status)

        val event = outbox.events.single() as ClazzOpenedEvt
        assertEquals(TENANT_ID, event.tenantId)
        assertEquals(CAMPUS_ID, event.campusId)
        assertEquals("K2", event.startGradeLevel)
        assertEquals(AUTUMN_2026.termId, event.startTermId)
        assertNull(event.endTermId)
        assertEquals(30, event.capacity)
    }

    @Test
    fun `校区不存在时拒绝且不落库`() {
        campuses.exists = false
        assertFailsWith<InvariantViolationException> { handler.handle(openCmd()) }
        assertTrue(clazzes.store.isEmpty())
        assertTrue(outbox.events.isEmpty())
    }

    @Test
    fun `学期不存在时 20004`() {
        val exception = assertFailsWith<ClazzTermNotFoundException> { handler.handle(openCmd(startTermId = 999_999L)) }
        assertEquals(ErrorCode.ACADEMIC_TERM_NOT_FOUND, exception.errorCode)
        assertTrue(exception.message!!.contains("999999"), exception.message)
        assertTrue(clazzes.store.isEmpty())
    }

    @Test
    fun `结束学期不存在时 20004`() {
        assertFailsWith<ClazzTermNotFoundException> {
            handler.handle(openCmd(endTermId = 888_888L))
        }
    }

    @Test
    fun `起始年级超出校区年级域时 20011`() {
        val exception = assertFailsWith<ClazzGradeLevelOutOfDomainException> {
            handler.handle(openCmd(startGradeLevel = "P1"))
        }
        assertEquals(ErrorCode.CLAZZ_GRADE_LEVEL_OUT_OF_DOMAIN, exception.errorCode)
        assertTrue(clazzes.store.isEmpty())
    }

    @Test
    fun `展示名撞名时拒绝且不落库`() {
        rules.conflict = true
        val exception = assertFailsWith<BizException> { handler.handle(openCmd()) }
        assertEquals(ErrorCode.PARAM_INVALID, exception.errorCode)
        assertTrue(exception.message!!.contains("展示名已存在"), exception.message)
        assertTrue(clazzes.store.isEmpty())
        // 查重口径：校区 + 升级制班级在**起始学期**下的展示名（K2 = 小班）。
        assertEquals(CAMPUS_ID, rules.lastConflictQuery?.campusId)
        assertEquals("小班·太阳班", rules.lastConflictQuery?.displayName)
        assertEquals(AUTUMN_2026.termId, rules.lastConflictQuery?.targetTermId)
        assertNull(rules.lastConflictQuery?.excludeClazzId)
    }

    @Test
    fun `培训机构校区建非升级制班级不需要起始年级`() {
        campuses.stage = SchoolStage.TRAINING
        val result = handler.handle(
            openCmd(clazzType = ClazzType.NON_PROMOTION, name = "少儿美术班", startGradeLevel = null, gradeLevel = "三年级数学"),
        )
        assertEquals(listOf("ClazzOpenedEvt"), result.eventTypes)
        assertEquals("三年级数学", clazzes.store.values.single().gradeLevel)
        // 非升级制的展示名就是班级名。
        assertEquals("少儿美术班", rules.lastConflictQuery?.displayName)
    }

    // ── OC6 修订 ─────────────────────────────────────────────────────────────

    @Test
    fun `改名与容量调整发 ClazzRevisedEvt`() {
        val opened = handler.handle(openCmd())
        outbox.events.clear()

        val result = handler.handle(
            ReviseClazzCmd(
                meta = meta(),
                clazzId = opened.aggregateId.toLong(),
                name = "月亮班",
                capacity = 25,
                reason = "班级重名，改名",
                expectedVersion = opened.version,
            ),
        )

        assertEquals(listOf("ClazzRevisedEvt"), result.eventTypes)
        assertEquals(1L, result.version, "建班后版本 0，首次修订落库后推进到 1")
        val event = outbox.events.single() as ClazzRevisedEvt
        assertEquals(setOf("name", "capacity"), event.changedFields)
        assertEquals("月亮班", event.name)
        assertEquals(25, event.capacity)
        assertEquals("班级重名，改名", event.reason)
    }

    @Test
    fun `改名撞名时在改动之前拒绝`() {
        val opened = handler.handle(openCmd())
        outbox.events.clear()
        rules.conflict = true

        val exception = assertFailsWith<BizException> {
            handler.handle(
                ReviseClazzCmd(
                    meta = meta(),
                    clazzId = opened.aggregateId.toLong(),
                    name = "月亮班",
                    reason = "改名",
                ),
            )
        }
        assertEquals(ErrorCode.PARAM_INVALID, exception.errorCode)
        // 未被保存 ⇒ 库里还是旧名字。
        assertEquals("太阳班", clazzes.store.getValue(opened.aggregateId.toLong()).name)
        assertTrue(outbox.events.isEmpty())
        // 改名的查重口径：目标学期 = 该班自己的起始学期，并排除自己。
        assertEquals(AUTUMN_2026.termId, rules.lastConflictQuery?.targetTermId)
        assertEquals(opened.aggregateId.toLong(), rules.lastConflictQuery?.excludeClazzId)
    }

    @Test
    fun `只改容量时不查展示名`() {
        val opened = handler.handle(openCmd())
        rules.lastConflictQuery = null
        rules.conflict = true

        handler.handle(
            ReviseClazzCmd(
                meta = meta(),
                clazzId = opened.aggregateId.toLong(),
                capacity = 20,
                reason = "扩容",
            ),
        )
        // conflict 恒 true 但没查过 ⇒ 说明只在改名时才做查重。
        assertNull(rules.lastConflictQuery)
    }

    @Test
    fun `版本不符时抛乐观锁冲突`() {
        val opened = handler.handle(openCmd())

        val exception = assertFailsWith<BizException> {
            handler.handle(
                ReviseClazzCmd(
                    meta = meta(),
                    clazzId = opened.aggregateId.toLong(),
                    name = "月亮班",
                    reason = "改名",
                    expectedVersion = 99L,
                ),
            )
        }
        assertEquals(ErrorCode.OPTIMISTIC_LOCK_CONFLICT, exception.errorCode)
        assertEquals("太阳班", clazzes.store.getValue(opened.aggregateId.toLong()).name)
    }

    @Test
    fun `班级不存在时 20002`() {
        val exception = assertFailsWith<ClazzNotFoundException> {
            handler.handle(ReviseClazzCmd(meta = meta(), clazzId = 42L, name = "月亮班", reason = "改名"))
        }
        assertEquals(ErrorCode.CLAZZ_NOT_FOUND, exception.errorCode)
    }

    @Test
    fun `结束学期早于起始学期时拒绝`() {
        val opened = handler.handle(openCmd(startTermId = AUTUMN_2027.termId))
        assertFailsWith<BizException> {
            handler.handle(
                ReviseClazzCmd(
                    meta = meta(),
                    clazzId = opened.aggregateId.toLong(),
                    endTermId = AUTUMN_2026.termId,
                    reason = "手滑",
                ),
            )
        }
    }

    @Test
    fun `结束学期可以是自由型学期`() {
        val opened = handler.handle(openCmd())
        handler.handle(
            ReviseClazzCmd(
                meta = meta(),
                clazzId = opened.aggregateId.toLong(),
                endTermId = WINTER_CAMP.termId,
                reason = "集训结束",
            ),
        )
        assertEquals(WINTER_CAMP.termId, clazzes.store.getValue(opened.aggregateId.toLong()).endTermId)
    }

    // ── OC7 结班 / OC8 重开 ──────────────────────────────────────────────────

    @Test
    fun `结班在动状态之前守卫在读学生`() {
        val opened = handler.handle(openCmd())
        outbox.events.clear()
        rules.activeMembers = true

        val exception = assertFailsWith<BizException> {
            handler.handle(
                CloseClazzCmd(
                    meta = meta(),
                    clazzId = opened.aggregateId.toLong(),
                    closeDate = LocalDate.of(2027, 7, 1),
                    reason = "结班",
                ),
            )
        }
        assertEquals(ErrorCode.PARAM_INVALID, exception.errorCode)
        assertTrue(exception.message!!.contains("有效学生归属"), exception.message)
        assertEquals(ClazzStatus.ACTIVE, clazzes.store.getValue(opened.aggregateId.toLong()).status)
        assertTrue(outbox.events.isEmpty())
    }

    @Test
    fun `结班成功变更状态并发 ClazzClosedEvt`() {
        val opened = handler.handle(openCmd())
        outbox.events.clear()

        val result = handler.handle(
            CloseClazzCmd(
                meta = meta(),
                clazzId = opened.aggregateId.toLong(),
                closeDate = LocalDate.of(2027, 7, 1),
                reason = "学段末级，应结班",
            ),
        )

        assertEquals(listOf("ClazzClosedEvt"), result.eventTypes)
        assertEquals(ClazzStatus.CLOSED, clazzes.store.getValue(opened.aggregateId.toLong()).status)
        val event = outbox.events.single() as ClazzClosedEvt
        assertEquals(LocalDate.of(2027, 7, 1), event.closedDate)
        assertEquals("学段末级，应结班", event.reason)
    }

    @Test
    fun `重开把班级改回可招生并发 ClazzReopenedEvt`() {
        val opened = handler.handle(openCmd())
        handler.handle(
            CloseClazzCmd(
                meta = meta(),
                clazzId = opened.aggregateId.toLong(),
                closeDate = LocalDate.of(2027, 7, 1),
                reason = "误结班",
            ),
        )
        outbox.events.clear()

        val result = handler.handle(
            ReopenClazzCmd(
                meta = meta(),
                clazzId = opened.aggregateId.toLong(),
                reason = "误结班，恢复",
            ),
        )

        assertEquals(listOf("ClazzReopenedEvt"), result.eventTypes)
        assertEquals(ClazzStatus.ACTIVE, clazzes.store.getValue(opened.aggregateId.toLong()).status)
        val event = outbox.events.single() as ClazzReopenedEvt
        assertEquals("误结班，恢复", event.reason)
    }

    @Test
    fun `未结班的班级不能重开`() {
        val opened = handler.handle(openCmd())
        val exception = assertFailsWith<BizException> {
            handler.handle(
                ReopenClazzCmd(meta = meta(), clazzId = opened.aggregateId.toLong(), reason = "手滑"),
            )
        }
        assertEquals(ErrorCode.PARAM_INVALID, exception.errorCode)
    }

    @Test
    fun `重开时结束学期保持不变`() {
        val opened = handler.handle(openCmd())
        handler.handle(
            ReviseClazzCmd(
                meta = meta(),
                clazzId = opened.aggregateId.toLong(),
                endTermId = WINTER_CAMP.termId,
                reason = "排到集训结束",
            ),
        )
        handler.handle(
            CloseClazzCmd(
                meta = meta(),
                clazzId = opened.aggregateId.toLong(),
                closeDate = LocalDate.of(2027, 7, 1),
                reason = "误结班",
            ),
        )
        handler.handle(ReopenClazzCmd(meta = meta(), clazzId = opened.aggregateId.toLong(), reason = "恢复"))

        // 无补偿写入：重开不改结束学期（要改它得走修订命令，有自己的原因与审计）。
        assertEquals(WINTER_CAMP.termId, clazzes.store.getValue(opened.aggregateId.toLong()).endTermId)
    }
}

// ── 替身 ────────────────────────────────────────────────────────────────────

/**
 * 内存仓储：版本推进口径与 [com.kmpc.orgstructure.infrastructure.persistence.JpaClazzRepository] 对齐——
 * **插入不动版本**（库里 `opt_version` 就是 0），UPDATE 才 +1。
 */
private class InMemoryClazzRepository : ClazzRepository {
    val store = linkedMapOf<Long, Clazz>()

    override fun findById(clazzId: Long): Clazz? = store[clazzId]

    override fun save(clazz: Clazz) {
        val existed = store.containsKey(clazz.clazzId)
        if (existed) {
            clazz.markPersisted(clazz.version + 1)
        }
        store[clazz.clazzId] = clazz
    }
}

private class FakeTerms(private val all: List<ClazzTermSnapshot>) : ClazzTermQueryPort {
    override fun findById(termId: Long): ClazzTermSnapshot? = all.firstOrNull { it.termId == termId }

    override fun availableTerms(campusId: Long?): List<ClazzTermSnapshot> = availableTermsOf(all, campusId)

    override fun allTerms(): List<ClazzTermSnapshot> = all
}

private class FakeRules : ClazzRuleQueryPort {
    data class ConflictQuery(
        val campusId: Long,
        val displayName: String,
        val targetTermId: Long,
        val excludeClazzId: Long?,
    )

    var conflict: Boolean = false
    var activeMembers: Boolean = false
    var anyClazz: Boolean = false
    var lastConflictQuery: ConflictQuery? = null

    /** 结班守卫**按哪一天**问的"还有没有归属"（S0：必须是 `closeDate`，不能是"今天"）。 */
    var lastActiveMembersAsOfDate: LocalDate? = null

    override fun hasActiveMembers(clazzId: Long, asOfDate: LocalDate): Boolean {
        lastActiveMembersAsOfDate = asOfDate
        return activeMembers
    }

    override fun existsDisplayNameConflict(
        campusId: Long,
        displayName: String,
        targetTermId: Long,
        excludeClazzId: Long?,
    ): Boolean {
        lastConflictQuery = ConflictQuery(campusId, displayName, targetTermId, excludeClazzId)
        return conflict
    }

    override fun hasAnyClazz(campusId: Long): Boolean = anyClazz
}

private class FakeCampuses : CampusQueryPort {
    var exists: Boolean = true
    var stage: SchoolStage? = SchoolStage.KINDERGARTEN
    var name: String? = "城北校区"

    override fun exists(campusId: Long): Boolean = exists

    override fun stageOf(campusId: Long): SchoolStage? = stage

    override fun nameOf(campusId: Long): String? = name
}

/** 发件箱替身：只把事件收在内存里（单测断言"发了什么"，不落库）。 */
private class RecordingOutbox : OutboxRecorder {
    val events = mutableListOf<DomainEvent>()

    override fun record(events: List<DomainEvent>) {
        this.events += events
    }
}
