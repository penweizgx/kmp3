package com.kmpc.enrollment.application.command

import com.kmpc.contracts.security.CampusContext
import com.kmpc.contracts.port.ClazzQueryPort
import com.kmpc.contracts.vo.ClazzBrief
import com.kmpc.enrollment.domain.membership.ClazzMembership
import com.kmpc.enrollment.domain.membership.MembershipNumbering
import com.kmpc.enrollment.domain.membership.clazzNotAssignable
import com.kmpc.enrollment.domain.membership.membershipAlreadyClosed
import com.kmpc.enrollment.domain.membership.membershipNotFound
import com.kmpc.enrollment.domain.membership.membershipPathMismatch
import com.kmpc.enrollment.domain.membership.primaryMembershipConflict
import com.kmpc.enrollment.domain.membership.requireMembershipRule
import com.kmpc.enrollment.domain.membership.studentNotActive
import com.kmpc.enrollment.domain.port.BusinessClock
import com.kmpc.enrollment.domain.port.ClazzMembershipRepository
import com.kmpc.enrollment.domain.port.MembershipNumberSequencePort
import com.kmpc.enrollment.domain.port.StudentRepository
import com.kmpc.platform.outbox.OutboxRecorder
import java.time.LocalDate
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionOperations

/**
 * 归属命令处理器（EC2~EC6）：先查端口再动聚合，守卫置于幂等块内（EC4 终态检查除外）。
 * 统一按「学籍行 → 归属行」加锁串行化同一学生的归属写入，以保证主班不重叠不变量（容量弱一致）。
 * 详述见 `docs/backend/design-notes/enrollment.md` §2.2。
 */
open class ClazzMembershipCommandHandler(
    private val students: StudentRepository,
    private val memberships: ClazzMembershipRepository,
    private val sequences: MembershipNumberSequencePort,
    private val clazzes: ClazzQueryPort,
    private val businessClock: BusinessClock,
    outbox: OutboxRecorder,
    private val attendance: com.kmpc.contracts.port.TransferAttendanceGuardPort,
    private val idempotency: EnrollmentCommandIdempotencyStore = NoopEnrollmentCommandIdempotencyStore(),
    private val transfers: TransactionOperations = TransactionOperations.withoutTransaction(),
    private val sourceRev: EnrollmentClazzSourceRevPort = EnrollmentClazzSourceRevPort.NOOP,
) : OutboxAwareHandler(outbox) {

    /**
     * EC2 入班（`docs/API.md` §3.10 端点 49）。
     *
     * ## 守卫顺序（失败一律 400，`code` 见括号）
     *
     * 1. 班级存在（`20002`）——快照取不到就没有后续可谈；
     * 2. 班级未结班（`90001`）：已 `CLOSED` 的班级不得再绑人（G14）；
     * 3. `validFrom` 落在班级在读期内（`90001`）：早于起始学期、或晚于结束学期都拒（G13）。
     *    `endTermId` 为空 ⇒ **无上界**（不是"没有结束日就不能入班"）；
     *    `effectiveFromDate` 为空 ⇒ **fail-closed**：读不出在读期就等于无法证明合法；
     * 4. 学生存在且未离校（`50001`）：先**锁学籍行**（同一学生的互斥点），再判状态；
     * 5. 主班不重叠（`50003`）：新归属是 `PRIMARY` 时，该学生在 `validFrom` 时点不得已有
     *    别的 `PRIMARY`（不变量 ②）；辅助班可以与主班重叠，故只在 `PRIMARY` 时判；
     * 6. 同班不重复（`90001`）：无论主辅，同一班级同时段不得有第二条归属；
     * 7. 容量（`90001`）：`capacity` 非空时入班后人数不得超容（G15，不自动扩容）。
     *
     * 第 5、6 条共用一次加锁读的结果——两次查询会得到两个可能不一致的时点。
     *
     * ## 幂等
     *
     * 序号发放也在块内：命令回滚（守卫拒绝或并发冲突）时序号一起回滚，
     * 不会留下"一个从来没有过的归属占了一个号"。
     */
    @Transactional("tenantTransactionManager")
    open fun handle(cmd: AssignStudentCmd): AssignStudentResult {
        val clazz = clazzes.clazzBriefs(listOf(cmd.clazzId)).firstOrNull()
            ?: clazzNotAssignable(cmd.clazzId)

        CampusContext.currentId()?.let { if (clazz.campusId != it) clazzNotAssignable(cmd.clazzId) }
        val receipt = executeIdempotentCommand(
            cmd.meta,
            EnrollmentCommandNames.ASSIGN_STUDENT,
            idempotency,
        ) {
            requireMembershipRule(
                !clazz.isClosed,
                "班级已结班，不能再入班：clazzId=${cmd.clazzId}、status=${clazz.status}",
            )
            requireClazzSession(clazz, cmd.validFrom)

            if (cmd.membershipType.isPrimary) sourceRev.bumpClazzRevisions(listOf(cmd.clazzId))
            val student = students.lockForUpdate(cmd.studentId) ?: studentNotActive(cmd.studentId)
            // 已离校复用同一个 `50001`（契约见 `domain/membership/MembershipErrors.kt` 的
            // [studentNotActive] 与 `docs/API.md` §3.10 端点 49 守卫①）：
            // 用 `requireMembershipRule` 会漏成 `90001`，与已发布契约不符。
            if (student.isLeft) studentNotActive(cmd.studentId)

            val overlaps = memberships.findOverlappingForUpdate(
                studentId = cmd.studentId,
                validFrom = cmd.validFrom,
                validTo = null,
            )
            if (cmd.membershipType.isPrimary) {
                overlaps.firstOrNull { it.membershipType.isPrimary }?.let { conflicting ->
                    primaryMembershipConflict(cmd.studentId, cmd.validFrom, conflicting.membershipId)
                }
            }
            requireMembershipRule(
                overlaps.none { it.clazzId == cmd.clazzId },
                "该学生在 ${cmd.validFrom} 已经有本班的归属，不能重复入班：" +
                    "studentId=${cmd.studentId}、clazzId=${cmd.clazzId}",
            )

            clazz.capacity?.let { capacity ->
                val active = memberships.countActiveInClazz(cmd.clazzId, cmd.validFrom)
                requireMembershipRule(
                    active + 1 <= capacity,
                    "班级容量已满，不能入班：clazzId=${cmd.clazzId}、capacity=$capacity、在班人数=$active",
                )
            }

            val sequence = sequences.nextMembershipSequence(cmd.meta.tenantId)
            val membershipId = MembershipNumbering.membershipId(cmd.meta.tenantId, sequence)
            val membership = ClazzMembership.open(
                membershipId = membershipId,
                tenantId = cmd.meta.tenantId,
                studentId = cmd.studentId,
                clazzId = cmd.clazzId,
                membershipType = cmd.membershipType,
                validFrom = cmd.validFrom,
                gradeOverride = cmd.gradeOverride,
                sourceCommandId = cmd.meta.commandId.toString(),
                openedAt = cmd.meta.requestedAt,
            )
            // 先取事件类型再 record：`record` 会把待发事件清空（pull 语义）。
            val eventTypes = membership.pendingEvents.map { it::class.simpleName.orEmpty() }
            memberships.save(membership)
            record(membership)
            EnrollmentCommandResult(
                aggregateId = membershipId.toString(),
                version = membership.version,
                eventTypes = eventTypes,
            )
        }

        return AssignStudentResult(
            membershipId = receipt.aggregateId.toLong(),
            studentId = cmd.studentId,
            clazzId = cmd.clazzId,
            clazzName = clazz.displayName,
            campusId = clazz.campusId,
            membershipType = cmd.membershipType,
            validFrom = cmd.validFrom,
            // S2 只交付"打开"：重放路径同样返回首次回执里的事实，因此这里恒为 null。
            validTo = null,
            version = receipt.version,
            eventTypes = receipt.eventTypes,
        )
    }

    /**
     * EC3 调班（端点 50）：按序校验源/目标班、在读期、重叠与容量后，同事务关闭源归属并新开目标归属（仅发一条 EE4）。
     * 块外以普通读快照供重放取 `membershipType`。详述见 `docs/backend/design-notes/enrollment.md` §2.2。
     */
    open fun handle(cmd: TransferStudentCmd): TransferStudentResult {
        val sourceSnapshot = memberships.findById(cmd.membershipId)
            ?: membershipNotFound(cmd.membershipId)
        if (sourceSnapshot.studentId != cmd.studentId || sourceSnapshot.clazzId != cmd.fromClazzId) {
            membershipPathMismatch(cmd.membershipId, cmd.studentId, cmd.fromClazzId)
        }
        CampusContext.currentId()?.let {
            if (clazzes.campusOf(cmd.fromClazzId) != it) clazzNotAssignable(cmd.fromClazzId)
        }
        if (sourceSnapshot.membershipType.isPrimary) attendance.prepareCalendar(cmd.effectiveFrom.year)
        return checkNotNull(transfers.execute { transfer(cmd, sourceSnapshot) })
    }

    private fun transfer(cmd: TransferStudentCmd, sourceSnapshot: ClazzMembership): TransferStudentResult {
        if (sourceSnapshot.membershipType.isPrimary) attendance.lockCalendar(cmd.effectiveFrom.year)
        val targetClazz = clazzes.clazzBriefs(listOf(cmd.toClazzId)).firstOrNull()
            ?: clazzNotAssignable(cmd.toClazzId)
        CampusContext.currentId()?.let { if (targetClazz.campusId != it) clazzNotAssignable(cmd.toClazzId) }
        val sourceValidTo = cmd.effectiveFrom.minusDays(1)

        val receipt = executeIdempotentCommand(
            cmd.meta,
            EnrollmentCommandNames.TRANSFER_STUDENT,
            idempotency,
        ) {
            requireMembershipRule(
                cmd.fromClazzId != cmd.toClazzId,
                "调班的源班级与目标班级相同，调班不是续期：clazzId=${cmd.fromClazzId}",
            )
            requireMembershipRule(
                !targetClazz.isClosed,
                "班级已结班，不能调入：clazzId=${cmd.toClazzId}、status=${targetClazz.status}",
            )
            requireClazzSession(targetClazz, cmd.effectiveFrom)

            if (sourceSnapshot.membershipType.isPrimary) {
                sourceRev.bumpClazzRevisions(listOf(cmd.fromClazzId, cmd.toClazzId))
            }
            students.lockForUpdate(cmd.studentId)
            val openSources = memberships.findOpenForUpdate(cmd.studentId, cmd.fromClazzId)
            requireMembershipRule(
                openSources.size <= 1,
                "同一学生在同一班级存在多条开放归属，数据异常，请先修正事实：" +
                    "studentId=${cmd.studentId}、clazzId=${cmd.fromClazzId}、条数=${openSources.size}",
            )
            val source = openSources.firstOrNull()
            if (source == null) {
                // 路径上那条归属已闭合 ⇒ 50004（终态）；连行都不存在 ⇒ 50002。
                if (!sourceSnapshot.isOpen) membershipAlreadyClosed(cmd.membershipId, sourceSnapshot.validTo)
                membershipNotFound(cmd.membershipId)
            }
            if (source.membershipId != cmd.membershipId) {
                // 该组合下确实有一条开放归属，但不是路径指向的那条 ⇒ 数据异常，不猜（契约同用 50002）。
                membershipPathMismatch(cmd.membershipId, cmd.studentId, cmd.fromClazzId)
            }
            requireMembershipRule(
                !source.validFrom.isAfter(cmd.effectiveFrom),
                "调班生效日早于源归属的生效日（不得倒签）：effectiveFrom=${cmd.effectiveFrom}、" +
                    "源归属 validFrom=${source.validFrom}、membershipId=${source.membershipId}",
            )

            // 锁学籍行：同一学生归属写入的互斥点（与 EC2 同一个点）。
            // 本命令刻意**不**判学籍状态（设计 EC3 校验 1~10 没有这一条）：能有一条开放归属
            // 本身就已经与"已离校学生的开放关系被全部关闭"（EC5）互斥。
            val overlaps = memberships
                .findOverlappingForUpdate(cmd.studentId, cmd.effectiveFrom, validTo = null)
                .filterNot { it.membershipId == source.membershipId }
            if (source.membershipType.isPrimary) {
                overlaps.firstOrNull { it.membershipType.isPrimary }?.let { conflicting ->
                    primaryMembershipConflict(cmd.studentId, cmd.effectiveFrom, conflicting.membershipId)
                }
            }
            requireMembershipRule(
                overlaps.none { it.clazzId == cmd.toClazzId },
                "该学生在 ${cmd.effectiveFrom} 已经有目标班的归属，不能调入：" +
                    "studentId=${cmd.studentId}、clazzId=${cmd.toClazzId}",
            )

            targetClazz.capacity?.let { capacity ->
                val active = memberships.countActiveInClazz(cmd.toClazzId, cmd.effectiveFrom)
                requireMembershipRule(
                    active + 1 <= capacity,
                    "班级容量已满，不能调入：clazzId=${cmd.toClazzId}、capacity=$capacity、在班人数=$active",
                )
            }

            // 同一事务写两条事实：源闭合（静默、不发 EE5）+ 目标打开（注册 EE4）。
            if (source.membershipType.isPrimary) {
                val campusId = clazzes.campusOf(source.clazzId) ?: clazzNotAssignable(source.clazzId)
                attendance.requireComplete(cmd.studentId, campusId, source.clazzId, cmd.effectiveFrom)
            }
            source.closeForTransfer(sourceValidTo)
            memberships.save(source)

            val sequence = sequences.nextMembershipSequence(cmd.meta.tenantId)
            val targetMembershipId = MembershipNumbering.membershipId(cmd.meta.tenantId, sequence)
            val target = ClazzMembership.openByTransfer(
                membershipId = targetMembershipId,
                tenantId = cmd.meta.tenantId,
                studentId = cmd.studentId,
                fromMembershipId = source.membershipId,
                fromClazzId = cmd.fromClazzId,
                toClazzId = cmd.toClazzId,
                membershipType = source.membershipType,
                effectiveFrom = cmd.effectiveFrom,
                sourceCommandId = cmd.meta.commandId.toString(),
                reason = cmd.reason,
                transferredAt = cmd.meta.requestedAt,
            )
            // 先取事件类型再 record（`record` 会 pull 清空待发事件）。
            val eventTypes = target.pendingEvents.map { it::class.simpleName.orEmpty() }
            memberships.save(target)
            record(target)
            EnrollmentCommandResult(
                aggregateId = targetMembershipId.toString(),
                version = target.version,
                eventTypes = eventTypes,
            )
        }

        return TransferStudentResult(
            sourceMembershipId = cmd.membershipId,
            sourceValidTo = sourceValidTo,
            targetMembershipId = receipt.aggregateId.toLong(),
            targetValidFrom = cmd.effectiveFrom,
            membershipType = sourceSnapshot.membershipType,
            version = receipt.version,
            eventTypes = receipt.eventTypes,
        )
    }

    /**
     * EC4 移出（`docs/API.md` §3.10 端点 51）。
     *
     * ## 守卫顺序（失败一律 400，`code` 见括号）
     *
     * 1. 关系存在（`50002`，块外普通读）；
     * 2. **关系当前开放**（`50004`）——这一条在幂等块**之外**，是本片唯一的刻意例外，
     *    理由见类 KDoc「EC4 的唯一刻意例外」；
     * 3. 锁学籍行（互斥点，顺序纪律：学籍行 → 归属行）；
     * 4. 班级存在（`20002`，块外取快照）；
     * 5. `validTo >= validFrom`（`90001`，不变量 ①，由聚合 [ClazzMembership.close] 判）；
     * 6. `validTo` 不超班级生效结束日（`90001`，G13）；班级 `endTermId` 为空 ⇒ 无上界；
     * 7. 加锁重读后再判一次"是否开放"（`50004`）——普通读到拿锁之间可能已有别的请求闭合它。
     *
     * ## 业务日与操作日
     *
     * [RemoveStudentCmd.validTo] 是业务结束日（允许补录历史），操作日由
     * [BusinessClock.today] 取，两者都进 EE5 与回执。
     *
     * ## 不改学籍状态
     *
     * 移出只关掉这一条关系，学生仍是 `ACTIVE`，其它班级关系不受影响（设计 EC4 校验 ⑤）。
     */
    @Transactional("tenantTransactionManager")
    open fun handle(cmd: RemoveStudentCmd): RemoveStudentResult {
        val snapshot = memberships.findById(cmd.membershipId) ?: membershipNotFound(cmd.membershipId)
        // ⚠️ 终态检查在幂等块**外**：已闭合关系重复提交一律 400+50004，不返回首次回执
        // （`PLAN.md` §5 S3 验收 ⑦、`docs/API.md` §3.10 端点 51）。详见类 KDoc。
        CampusContext.currentId()?.let { if (clazzes.campusOf(snapshot.clazzId) != it) membershipNotFound(cmd.membershipId) }
        if (!snapshot.isOpen) membershipAlreadyClosed(cmd.membershipId, snapshot.validTo)

        if (snapshot.membershipType.isPrimary) sourceRev.bumpClazzRevisions(listOf(snapshot.clazzId))
        students.lockForUpdate(snapshot.studentId)
        val clazz = clazzes.clazzBriefs(listOf(snapshot.clazzId)).firstOrNull()
            ?: clazzNotAssignable(snapshot.clazzId)
        val closeDate = businessClock.today()

        val receipt = executeIdempotentCommand(
            cmd.meta,
            EnrollmentCommandNames.REMOVE_STUDENT,
            idempotency,
        ) {
            val membership = memberships.findByIdForUpdate(cmd.membershipId)
                ?: membershipNotFound(cmd.membershipId)
            // 加锁重读之后再判一次：普通读之后、拿到锁之前，可能已经有并发请求把它闭合了。
            if (!membership.isOpen) membershipAlreadyClosed(cmd.membershipId, membership.validTo)

            clazz.effectiveToDate?.let { classEnd ->
                requireMembershipRule(
                    !cmd.validTo.isAfter(classEnd),
                    "归属结束日晚于班级在读期：validTo=${cmd.validTo}、班级结束日=$classEnd、" +
                        "clazzId=${snapshot.clazzId}",
                )
            }

            membership.close(
                validTo = cmd.validTo,
                reason = cmd.reason,
                closeDate = closeDate,
                closedAt = cmd.meta.requestedAt,
            )
            val eventTypes = membership.pendingEvents.map { it::class.simpleName.orEmpty() }
            memberships.save(membership)
            record(membership)
            EnrollmentCommandResult(
                aggregateId = cmd.membershipId.toString(),
                version = membership.version,
                eventTypes = eventTypes,
            )
        }

        return RemoveStudentResult(
            membershipId = cmd.membershipId,
            validTo = cmd.validTo,
            closeDate = closeDate,
            version = receipt.version,
            eventTypes = receipt.eventTypes,
        )
    }

    /**
     * EC6 到期收口（端点 55）：将 `validTo IS NULL` 且班级 `endTermId` 已过期（`effectiveToDate < asOfDate`）的归属补写为已结束。
     * 天然幂等（锁内重读，不套幂等表）；支持 `limit`（收口条数上限）与 `dryRun`，不结班。
     * 详述见 `docs/backend/design-notes/enrollment.md` §2.2。
     */
    @Transactional("tenantTransactionManager")
    open fun handle(cmd: ExpireMembershipsCmd): ExpireMembershipsResult {
        requireMembershipRule(CampusContext.currentId() == null, "租户级收口操作不支持校区范围")
        requireMembershipRule(cmd.limit >= 1, "单次收口条数必须为正数：limit=${cmd.limit}")

        val expired = mutableListOf<ExpiredMembership>()
        val skipped = mutableListOf<SkippedMembership>()
        var cursor = 0L
        while (expired.size < cmd.limit) {
            // 普通读翻页（不加锁）：加锁只发生在"确实要写"的那一行，见下方 findByIdForUpdate。
            val page = memberships.findOpenAfter(cursor, cmd.limit)
            if (page.isEmpty()) break
            cursor = page.last().membershipId
            val byClazz = clazzes.clazzBriefs(page.map { it.clazzId }.distinct()).associateBy { it.clazzId }
            for (membership in page) {
                if (expired.size >= cmd.limit) break
                val clazz = byClazz[membership.clazzId]
                val endTermId = clazz?.endTermId
                val expiredAt = clazz?.effectiveToDate
                when {
                    clazz == null ->
                        skipped += SkippedMembership(membership.membershipId, "班级快照缺失，无法判定到期")
                    // 长期班（endTermId 为空）：没有上界，刻意不参与——不是"跳过异常"，是设计上的不候选。
                    endTermId == null -> Unit
                    expiredAt == null ->
                        skipped += SkippedMembership(membership.membershipId, "班级结束学期不可判定（缺少结束日期）")
                    // 学期还没结束（结束日当天仍算在读），不属于本次候选。
                    !expiredAt.isBefore(cmd.asOfDate) -> Unit
                    expiredAt.isBefore(membership.validFrom) ->
                        skipped += SkippedMembership(membership.membershipId, "validFrom 晚于收口日")
                    cmd.dryRun ->
                        expired += ExpiredMembership(
                            membershipId = membership.membershipId,
                            studentId = membership.studentId,
                            clazzId = membership.clazzId,
                            validTo = expiredAt,
                        )
                    else -> {
                        if (membership.membershipType.isPrimary) sourceRev.bumpClazzRevisions(listOf(membership.clazzId))
                        val locked = memberships.findByIdForUpdate(membership.membershipId)
                        if (locked == null || !locked.isOpen) {
                            skipped += SkippedMembership(membership.membershipId, "已被并发闭合，本次未写")
                        } else {
                            locked.expire(expiredAt = expiredAt, expiredAtInstant = cmd.meta.requestedAt)
                            memberships.save(locked)
                            record(locked)
                            expired += ExpiredMembership(
                                membershipId = locked.membershipId,
                                studentId = locked.studentId,
                                clazzId = locked.clazzId,
                                validTo = expiredAt,
                            )
                        }
                    }
                }
            }
        }

        return ExpireMembershipsResult(
            asOfDate = cmd.asOfDate,
            dryRun = cmd.dryRun,
            expiredCount = expired.size,
            skippedCount = skipped.size,
            expired = expired.toList(),
            skipped = skipped.toList(),
        )
    }

    /**
     * `validFrom` 必须落在班级的在读期内（G13，不变量 ⑤）。
     *
     * ## 在读期是**派生**的，不是班级的列
     *
     * `ClazzBrief.effectiveFromDate` / `effectiveToDate` 由供应方从起止学期（`startTermId` /
     * `endTermId`）的起止日派生（v4 的班级不再有日期列，见 `ClazzBrief` 的 KDoc）。
     *
     * ## 三处刻意的取舍
     *
     * - `endTermId` 为空 ⇒ `effectiveToDate` 为空 ⇒ **无上界**：学期还没定的班仍然可以入班，
     *   到期收口（EC6）也只作用于"结束日已定且已过"的关系（不变量 ⑦）。
     * - `effectiveFromDate` 为空 ⇒ **拒绝**：读不出起始日就无法证明 `validFrom` 合法，
     *   而放行的代价是"归属落在班级存在之前"这种脏数据（fail-closed）。
     * - 只校验 `validFrom`（含端点），**不**校验未来：`validFrom` 可以晚于业务今天
     *   （预排下一学期），业务上不禁止，也不需要在这里表达。
     */
    private fun requireClazzSession(clazz: ClazzBrief, validFrom: LocalDate) {
        val from = clazz.effectiveFromDate
        requireMembershipRule(
            from != null,
            "班级在读期不可判定（缺少起始学期），不能入班：clazzId=${clazz.clazzId}、startTermId=${clazz.startTermId}",
        )
        requireMembershipRule(
            !validFrom.isBefore(from),
            "入班日期早于班级在读期：validFrom=$validFrom、班级起始日=$from、clazzId=${clazz.clazzId}",
        )
        clazz.effectiveToDate?.let { to ->
            requireMembershipRule(
                !validFrom.isAfter(to),
                "入班日期晚于班级在读期：validFrom=$validFrom、班级结束日=$to、clazzId=${clazz.clazzId}",
            )
        }
    }
}
