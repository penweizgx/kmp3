package com.kmpc.orgstructure.application.clazz

import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.orgstructure.domain.clazz.AcademicTerm
import com.kmpc.orgstructure.domain.clazz.AcademicTermOrdinalPolicy
import com.kmpc.orgstructure.domain.clazz.AcademicTermRepository
import com.kmpc.orgstructure.domain.clazz.AcademicTermRuleQueryPort
import com.kmpc.orgstructure.domain.clazz.AcademicTermScopePolicy
import com.kmpc.orgstructure.domain.clazz.AcademicTermSummary
import com.kmpc.orgstructure.domain.clazz.AcademicTermType
import com.kmpc.orgstructure.domain.clazz.AcademicTermYearSuggestion
import com.kmpc.orgstructure.domain.clazz.requireReinterpretHistoryConfirmed
import com.kmpc.orgstructure.domain.clazz.requireTermRule
import com.kmpc.orgstructure.domain.clazz.rangesOverlap
import com.kmpc.orgstructure.domain.clazz.AcademicTermIdGenerator
import com.kmpc.orgstructure.application.command.OutboxAwareHandler
import com.kmpc.platform.outbox.OutboxRecorder
import org.springframework.transaction.annotation.Transactional
import com.kmpc.orgstructure.domain.clazz.AcademicTermNotFoundException

private fun requireVersion(aggregateId: Long, currentVersion: Long, expectedVersion: Long?) {
    if (expectedVersion == null || expectedVersion == currentVersion) {
        return
    }
    throw BizException(
        ErrorCode.OPTIMISTIC_LOCK_CONFLICT,
        "数据已被其他请求修改：当前版本 $currentVersion，请求版本 $expectedVersion",
        data = mapOf(
            "aggregateId" to aggregateId.toString(),
            "currentVersion" to currentVersion.toString(),
        ),
    )
}

/**
 * 学期命令处理器（V4.4）。
 *
 * 学期重叠、可用集合、是否已被班级引用都是跨聚合事实，聚合只负责自身规则守卫；
 * 这里显式查读端口后再调用聚合方法，**保证拒绝发生在任何状态变更之前**。
 *
 * ## 三段"系统维护"的落地要点（都在本类里）
 *
 * 1. **`year` 推定**（C11）：人工填了就以填的为准；没填才用
 *    [AcademicTermYearSuggestion.suggest]（date-aware 四步，范围 = 该 scope 可用集合）；
 * 2. **`ordinalInYear` 排定**（纯序号，C11）：在目标 `(scope, year)` 分组内按
 *    `(fromDate, toDate, termId)` 升序编号。它**不是入参**，只在读侧回显；
 * 3. **重排 vs 唯一键**（README §6.1）：改 `year` 或改日期都要重排，而
 *    `uk_term_scope_ordinal` 让"逐行 update"必然撞中间态 ⇒ 统一交给
 *    [AcademicTermRepository.reorderOrdinalsInGroup] 的**两阶段落位**：
 *    先把整组挪到临时高位，再写终值；新学期/换组的学期通过 `reservedSlot`
 *    **先腾出位次、再插入**，全程不与唯一键相撞。
 *
 * 改 `year` 时**旧、新两个分组各重排一次**，但**绝不改写任何其它学期的 `year`**
 * （C10b 已撤销：人工填 `year` 时插入不动别的学期，模式异常只走软提示）。
 */
open class AcademicTermCommandHandler(
    private val terms: AcademicTermRepository,
    private val rules: AcademicTermRuleQueryPort,
    private val ids: AcademicTermIdGenerator,
    outbox: OutboxRecorder,
    private val idempotency: ClazzCommandIdempotencyStore = NoopClazzCommandIdempotencyStore(),
) : OutboxAwareHandler(outbox)
{
    @Transactional("tenantTransactionManager")
    open fun handle(cmd: DefineAcademicTermCmd): ClazzCommandResult = executeIdempotentCommand(
        cmd.meta,
        "OC1_DEFINE_TERM",
        idempotency,
    ) {
        val termId = ids.nextAcademicTermId()
        val available = rules.availablePromotionTerms(cmd.campusId)
        val year = resolveYearFor(cmd, available)
        val slot = AcademicTermSummary(
            termId = termId,
            name = cmd.name,
            campusId = cmd.campusId,
            termType = cmd.termType,
            year = year,
            ordinalInYear = null,
            fromDate = cmd.fromDate,
            toDate = cmd.toDate,
        )
        val ordinalInYear = systemOrdinalOf(slot, available)
        // 序号算出来之后**必须回填**再交给重叠校验：C10c 的「校区覆盖租户默认」例外是按
        // `(year, ordinalInYear)` 相等判定的，序号还是 `null` 时那个例外永远不成立，
        // 校区级覆盖会被误判成重叠拒绝。
        val resolvedSlot = slot.copy(ordinalInYear = ordinalInYear)

        if (cmd.termType == AcademicTermType.PROMOTION) {
            requireNoPromotionOverlap(scope = cmd.campusId, slot = resolvedSlot, available = available)
        }
        val term = AcademicTerm.define(
            termId = termId,
            tenantId = cmd.meta.tenantId,
            campusId = cmd.campusId,
            termType = cmd.termType,
            name = cmd.name,
            fromDate = cmd.fromDate,
            toDate = cmd.toDate,
            year = year,
            ordinalInYear = ordinalInYear,
            schemeVersion = cmd.schemeVersion,
            definedAt = cmd.meta.requestedAt,
        )
        // 先腾出位次（两阶段落位的第一半），再插入：这样"插到分组中间"也不会撞唯一键。
        if (year != null) {
            terms.reorderOrdinalsInGroup(cmd.campusId, year, reservedSlot = resolvedSlot)
        }
        terms.save(term)
        term.toResult()
    }

    @Transactional("tenantTransactionManager")
    open fun handle(cmd: ReviseAcademicTermCmd): ClazzCommandResult = executeIdempotentCommand(
        cmd.meta,
        "OC2_REVISE_TERM",
        idempotency,
    ) {
        val term = terms.findById(cmd.termId)
            ?: throw AcademicTermNotFoundException(cmd.termId)
        requireVersion(cmd.termId, term.version, cmd.expectedVersion)

        val previousYear = term.year
        val referencedByClazzCount = rules.referencedByClazzCount(cmd.termId)
        val available = rules.availablePromotionTerms(term.campusId)
        val nextYear = if (term.isPromotion) (cmd.year ?: term.year) else null
        val nextFromDate = cmd.fromDate ?: term.fromDate
        val nextToDate = cmd.toDate ?: term.toDate
        val yearChanged = term.isPromotion && nextYear != previousYear
        val boundaryChanged = nextFromDate != term.fromDate || nextToDate != term.toDate

        // C13 前置守卫：先于任何写库拒绝（聚合里还有一道同样的兜底）。
        requireReinterpretHistoryConfirmed(
            referencedByClazzCount = referencedByClazzCount,
            changesHistory = yearChanged || boundaryChanged,
            confirmed = cmd.confirmReinterpretHistory,
        )

        val slot = AcademicTermSummary(
            termId = term.termId,
            name = cmd.name ?: term.name,
            campusId = term.campusId,
            termType = term.termType,
            year = nextYear,
            ordinalInYear = null,
            fromDate = nextFromDate,
            toDate = nextToDate,
        )
        val ordinalInYear = systemOrdinalOf(slot, available)
        // 同 define：序号回填后才做重叠校验，否则「校区覆盖租户默认」例外（C10c）不成立。
        val resolvedSlot = slot.copy(ordinalInYear = ordinalInYear)
        if (term.isPromotion) {
            requireNoPromotionOverlap(scope = term.campusId, slot = resolvedSlot, available = available)
        }

        // 换组或改日期 ⇒ 目标分组先腾出位次（reservedSlot 覆盖该学期的既有行）。
        if (nextYear != null && (yearChanged || boundaryChanged)) {
            terms.reorderOrdinalsInGroup(term.campusId, nextYear, reservedSlot = resolvedSlot)
        }
        term.revise(
            tenantId = cmd.meta.tenantId,
            name = cmd.name,
            year = cmd.year,
            fromDate = cmd.fromDate,
            toDate = cmd.toDate,
            reinterpretConfirmed = cmd.confirmReinterpretHistory,
            referencedByClazzCount = referencedByClazzCount,
            systemOrdinalInYear = ordinalInYear,
            reason = cmd.reason,
            changedAt = cmd.meta.requestedAt,
        )
        terms.save(term)
        // 学期已离开旧分组 ⇒ 旧分组再重排一次（旧、新两组各一次；任何其它学期的 year 都不动）。
        if (yearChanged && previousYear != null) {
            terms.reorderOrdinalsInGroup(term.campusId, previousYear)
        }
        term.toResult()
    }

    /**
     * `year` 的三种来源（C11）：人工提交值优先；未提交 ⇒ 推定值；自由型恒为 `null`。
     */
    private fun resolveYearFor(
        cmd: DefineAcademicTermCmd,
        available: List<AcademicTermSummary>,
    ): Int? = when (cmd.termType) {
        AcademicTermType.PROMOTION ->
            cmd.year ?: AcademicTermYearSuggestion.suggest(cmd.fromDate, available)

        AcademicTermType.FREE -> {
            requireTermRule(cmd.year == null, "自由型学期没有学年标识，不得提交 year")
            null
        }
    }

    /**
     * 系统排定的学年内序号：把待定学期放进目标 `(scope, year)` 分组一起排序后的位次。
     *
     * 目标分组 = **该 scope 自己的**升级型学期（不是整个可用集合：租户级与校区级各自成组，
     * 这正是不变量 10「同 `(year, ordinalInYear)` 可并存」的前提）。
     */
    private fun systemOrdinalOf(
        slot: AcademicTermSummary,
        available: List<AcademicTermSummary>,
    ): Int? {
        if (slot.termType != AcademicTermType.PROMOTION || slot.year == null) {
            return null
        }
        val groupSlots = available.filter {
            it.campusId == slot.campusId && it.year == slot.year && it.termId != slot.termId
        }
        return AcademicTermOrdinalPolicy.ordinalOf(groupSlots + slot, slot.termId)
    }

    /**
     * 升级型不得与该校区**可用**的任何升级型学期时段重叠（C9/C10c）。
     *
     * 可用集 = 本校区级 ∪ 租户级；**例外**：同 `(year, ordinalInYear)` 的
     * 「校区级覆盖租户默认」允许并存（[AcademicTermScopePolicy.isCampusOverridePair]）。
     * 自由型不设限制——它不占号，也可能与升级型学期重叠（例如寒假集训落在秋季学期内）。
     */
    private fun requireNoPromotionOverlap(
        scope: Long?,
        slot: AcademicTermSummary,
        available: List<AcademicTermSummary>,
    ) {
        val conflicts = available.filter { other ->
            other.termId != slot.termId &&
                other.termType == AcademicTermType.PROMOTION &&
                rangesOverlap(slot.fromDate, slot.toDate, other.fromDate, other.toDate) &&
                !AcademicTermScopePolicy.isCampusOverridePair(
                    scope = scope,
                    year = slot.year,
                    ordinalInYear = slot.ordinalInYear,
                    other = other,
                )
        }
        if (conflicts.isEmpty()) {
            return
        }
        // 冲突回显要求"名称 + termId + 日期区间"（api.md §3.3 T3 规则 4）。
        val detail = conflicts.joinToString("；") {
            "「${it.name}」(termId=${it.termId}, ${it.fromDate}~${it.toDate})"
        }
        throw BizException(
            ErrorCode.PARAM_INVALID,
            "升级型学期不得与该校区可用学期时段重叠：$detail",
            data = mapOf("conflictingTermIds" to conflicts.map { it.termId.toString() }),
        )
    }

    private fun AcademicTerm.toResult(): ClazzCommandResult {
        val eventTypes = pendingEvents.map { it::class.simpleName.orEmpty() }
        record(this)
        return ClazzCommandResult(
        aggregateId = termId.toString(),
        version = version,
        eventTypes = eventTypes,
        )
    }
}
