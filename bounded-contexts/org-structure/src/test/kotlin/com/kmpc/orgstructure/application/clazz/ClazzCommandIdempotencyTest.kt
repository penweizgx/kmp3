package com.kmpc.orgstructure.application.clazz

import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.orgstructure.domain.clazz.AcademicTermRepository
import com.kmpc.orgstructure.domain.clazz.AcademicTermRuleQueryPort
import com.kmpc.orgstructure.domain.clazz.AcademicTermType
import com.kmpc.orgstructure.domain.clazz.AcademicTermIdGenerator
import com.kmpc.platform.outbox.OutboxRecorder
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

/**
 * 班级 commandId 幂等应用层契约：
 * 已完成命令直接复用首次结果；不同 commandId 正常执行；并发未完成命令拒绝重入。
 */
class ClazzCommandIdempotencyTest {
    private val today = LocalDate.of(2026, 9, 28)
    private val requestedAt = Instant.parse("2026-09-28T00:00:00Z")

    private class RecordingTermRepository : AcademicTermRepository {
        val savedTerms = mutableListOf<com.kmpc.orgstructure.domain.clazz.AcademicTerm>()
        override fun findById(termId: Long) = savedTerms.singleOrNull { it.termId == termId }
        override fun save(term: com.kmpc.orgstructure.domain.clazz.AcademicTerm) {
            savedTerms += term
        }

        override fun reorderOrdinalsInGroup(
            scope: Long?,
            year: Int,
            reservedSlot: com.kmpc.orgstructure.domain.clazz.AcademicTermSummary?,
        ) = Unit
    }

    private class SequenceIds : AcademicTermIdGenerator {
        private var next = 100L
        override fun nextAcademicTermId(): Long = ++next
    }

    private class CountingOutbox : OutboxRecorder {
        val recorded = mutableListOf<List<com.kmpc.platform.domain.DomainEvent>>()
        override fun record(events: List<com.kmpc.platform.domain.DomainEvent>) {
            recorded += events
        }
    }

    private class FakeTermRules : AcademicTermRuleQueryPort {
        override fun availablePromotionTerms(
            campusId: Long?,
        ): List<com.kmpc.orgstructure.domain.clazz.AcademicTermSummary> = emptyList()

        override fun allPromotionTerms(): List<com.kmpc.orgstructure.domain.clazz.AcademicTermSummary> = emptyList()

        override fun referencedByClazzCount(termId: Long): Int = 0
    }

    private class FakeIdempotencyStore : ClazzCommandIdempotencyStore {
        val results = ConcurrentHashMap<Pair<Long, String>, ClazzCommandResult>()
        val reserved = mutableListOf<Pair<Long, String>>()
        val completed = mutableListOf<Pair<Long, String>>()
        var inFlightNext = false

        override fun reserve(meta: ClazzCommandMeta, commandName: String): ClazzCommandReservation {
            val key = meta.tenantId to meta.commandId.toString()
            reserved += key
            if (inFlightNext) return ClazzCommandReservation.InFlight
            return results[key]?.let(ClazzCommandReservation::Completed) ?: ClazzCommandReservation.Reserved
        }

        override fun complete(meta: ClazzCommandMeta, commandName: String, result: ClazzCommandResult) {
            val key = meta.tenantId to meta.commandId.toString()
            results[key] = result
            completed += key
        }
    }

    private fun meta(commandId: UUID = UUID.randomUUID()) = ClazzCommandMeta(
        commandId = commandId,
        tenantId = 9000101L,
        actorId = 1L,
        requestedAt = requestedAt,
    )

    private fun defineTerm(meta: ClazzCommandMeta) = DefineAcademicTermCmd(
        meta = meta,
        campusId = null,
        year = 2026,
        termType = AcademicTermType.PROMOTION,
        name = "2026 秋季学期",
        fromDate = today,
        toDate = today.plusMonths(4),
        schemeVersion = 1,
    )

    private fun handler(
        terms: RecordingTermRepository,
        store: FakeIdempotencyStore,
    ) = AcademicTermCommandHandler(terms, FakeTermRules(), SequenceIds(), CountingOutbox(), store)

    @Test
    fun `同一租户同一 commandId 重复提交返回首次结果且不重复执行`() {
        val terms = RecordingTermRepository()
        val store = FakeIdempotencyStore()
        val command = handler(terms, store)
        val commandMeta = meta()

        val first = command.handle(defineTerm(commandMeta))
        val repeated = command.handle(defineTerm(commandMeta))

        assertSame(first, repeated)
        assertEquals(1, terms.savedTerms.size)
        assertEquals(
            listOf(
                9000101L to commandMeta.commandId.toString(),
                9000101L to commandMeta.commandId.toString(),
            ),
            store.reserved,
        )
        assertEquals(1, store.completed.size)
    }

    @Test
    fun `不同 commandId 正常执行为新命令`() {
        val terms = RecordingTermRepository()
        val store = FakeIdempotencyStore()
        val command = handler(terms, store)

        val first = command.handle(defineTerm(meta()))
        val second = command.handle(defineTerm(meta()))

        assertEquals(2, terms.savedTerms.size)
        assertEquals(2, store.reserved.size)
        assertEquals(2, store.completed.size)
        assertEquals(setOf(first.aggregateId, second.aggregateId), terms.savedTerms.map { it.termId.toString() }.toSet())
    }

    @Test
    fun `并发未完成的 commandId 拒绝重入且不执行业务`() {
        val terms = RecordingTermRepository()
        val store = FakeIdempotencyStore().apply { inFlightNext = true }
        val command = handler(terms, store)

        val failure = assertFailsWith<BizException> { command.handle(defineTerm(meta())) }

        assertEquals(ErrorCode.COMMAND_IDEMPOTENCY_CONFLICT, failure.errorCode)
        assertEquals(0, terms.savedTerms.size)
        assertEquals(0, store.completed.size)
    }
}
