package com.kmpc.orgstructure.application.clazz

import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.contracts.vo.GradeLevel
import com.kmpc.orgstructure.application.command.OutboxAwareHandler
import com.kmpc.orgstructure.domain.clazz.CampusQueryPort
import com.kmpc.orgstructure.domain.clazz.Clazz
import com.kmpc.orgstructure.domain.clazz.ClazzGradePolicy
import com.kmpc.orgstructure.domain.clazz.ClazzIdGenerator
import com.kmpc.orgstructure.domain.clazz.ClazzNotFoundException
import com.kmpc.orgstructure.domain.clazz.ClazzRepository
import com.kmpc.orgstructure.domain.clazz.ClazzRuleQueryPort
import com.kmpc.orgstructure.domain.clazz.ClazzTermNotFoundException
import com.kmpc.orgstructure.domain.clazz.ClazzTermQueryPort
import com.kmpc.orgstructure.domain.clazz.ClazzTermSnapshot
import com.kmpc.orgstructure.domain.clazz.requireClazzRule
import com.kmpc.platform.domain.requireInvariant
import com.kmpc.platform.outbox.OutboxRecorder
import org.springframework.transaction.annotation.Transactional

/**
 * 班级命令处理器（OC5~OC8）。
 *
 * ## 编排分工（拒绝必须发生在任何状态变更之前）
 *
 * 跨聚合 / 跨上下文的事实一律**先查端口、再动聚合**：
 * 校区是否存在与学段（[CampusQueryPort]）、学期快照（[ClazzTermQueryPort]）、
 * 是否还有在读学生与展示名是否撞名（[ClazzRuleQueryPort]）。
 * 聚合自己只守卫自身不变量与状态机（它不查库，也就不会"查了一半改了状态"）。
 *
 * ## 展示名查重是**派生规则**，不是 DB 约束
 *
 * `t_clazz` 刻意没有 name 唯一键（升级制的展示名含年级，年级随学年变化，
 * 一个静态唯一键既拦不住"远期撞名"也会在升级后失效）。查重口径见
 * [ClazzRuleQueryPort.existsDisplayNameConflict]：
 * **建班以 `startTermId` 为目标学期、改名以该班自己的 `startTermId` 为目标学期**（§4.3 不变量 6）。
 */
open class ClazzCommandHandler(
    private val clazzes: ClazzRepository,
    private val terms: ClazzTermQueryPort,
    private val rules: ClazzRuleQueryPort,
    private val campuses: CampusQueryPort,
    private val ids: ClazzIdGenerator,
    outbox: OutboxRecorder,
    private val idempotency: ClazzCommandIdempotencyStore = NoopClazzCommandIdempotencyStore(),
) : OutboxAwareHandler(outbox) {

    /**
     * OC5 建班。
     *
     * 顺序：校区存在 → 取学段与学期快照 → `Clazz.open`（自身不变量 + 年级域）→
     * **展示名查重** → 落库。编号由 [ClazzIdGenerator] 发放（校区 id × 100000 + 下级序号，
     * 与部门共用序号空间）。
     */
    @Transactional("tenantTransactionManager")
    open fun handle(cmd: OpenClazzCmd): ClazzCommandResult = executeIdempotentCommand(
        cmd.meta,
        "OC5_OPEN_CLAZZ",
        idempotency,
    ) {
        requireInvariant(campuses.exists(cmd.campusId), "校区不存在：${cmd.campusId}")
        val campusStage = campuses.stageOf(cmd.campusId)
        val startTerm = terms.findById(cmd.startTermId) ?: throw ClazzTermNotFoundException(cmd.startTermId)
        val endTerm = cmd.endTermId?.let { terms.findById(it) ?: throw ClazzTermNotFoundException(it) }

        val clazz = Clazz.open(
            clazzId = ids.next(cmd.meta.tenantId, cmd.campusId),
            tenantId = cmd.meta.tenantId,
            campusId = cmd.campusId,
            clazzType = cmd.clazzType,
            name = cmd.name,
            startTerm = startTerm,
            endTerm = endTerm,
            startGradeLevel = cmd.startGradeLevel,
            gradeLevel = cmd.gradeLevel,
            capacity = cmd.capacity,
            campusStage = campusStage,
            openedAt = cmd.meta.requestedAt,
        )
        val displayName = clazz.displayNameWith(
            name = clazz.name,
            startTerm = startTerm,
            grades = ClazzGradePolicy.gradeDomainOf(campusStage),
        )
        requireClazzRule(
            !rules.existsDisplayNameConflict(
                campusId = clazz.campusId,
                displayName = displayName,
                targetTermId = startTerm.termId,
            ),
            "同一校区、同一目标学期下班级展示名已存在：$displayName",
        )

        clazzes.save(clazz)
        clazz.toResult()
    }

    /**
     * OC6 修订（改名 / 容量 / 结束学期 / 非升级制年级）。
     *
     * 改名时**先**按改完之后的展示名查重（目标学期 = 该班自己的 `startTermId`），
     * 只在真的改了名字时才查——容量/结束学期的调整不影响展示名。
     */
    @Transactional("tenantTransactionManager")
    open fun handle(cmd: ReviseClazzCmd): ClazzCommandResult = executeIdempotentCommand(
        cmd.meta,
        "OC6_REVISE_CLAZZ",
        idempotency,
    ) {
        val clazz = clazzes.findById(cmd.clazzId) ?: throw ClazzNotFoundException(cmd.clazzId)
        requireVersion(cmd.clazzId, clazz.version, cmd.expectedVersion)

        val campusStage = campuses.stageOf(clazz.campusId)
        val startTerm = terms.findById(clazz.startTermId) ?: throw ClazzTermNotFoundException(clazz.startTermId)
        val endTerm = cmd.endTermId?.let { terms.findById(it) ?: throw ClazzTermNotFoundException(it) }

        val nextName = cmd.name ?: clazz.name
        if (nextName != clazz.name) {
            val displayName = clazz.displayNameWith(
                name = nextName,
                startTerm = startTerm,
                grades = ClazzGradePolicy.gradeDomainOf(campusStage),
            )
            requireClazzRule(
                !rules.existsDisplayNameConflict(
                    campusId = clazz.campusId,
                    displayName = displayName,
                    targetTermId = clazz.startTermId,
                    excludeClazzId = clazz.clazzId,
                ),
                "同一校区、同一目标学期下班级展示名已存在：$displayName",
            )
        }

        clazz.revise(
            tenantId = cmd.meta.tenantId,
            startTerm = startTerm,
            campusStage = campusStage,
            reason = cmd.reason,
            changedAt = cmd.meta.requestedAt,
            name = cmd.name,
            capacity = cmd.capacity,
            clearCapacity = cmd.clearCapacity,
            endTerm = endTerm,
            clearEndTermId = cmd.clearEndTermId,
            gradeLevel = cmd.gradeLevel,
            clearGradeLevel = cmd.clearGradeLevel,
        )
        clazzes.save(clazz)
        clazz.toResult()
    }

    /**
     * OC7 结班。
     *
     * 结班守卫"仍有有效归属"由 [ClazzRuleQueryPort.hasActiveMembers] 回答
     * （V4：委派给 enrollment 的人数查询；P3 之前是保守的"无人"）。
     * `closeDate` **只进事件**，不写回聚合字段。
     *
     * **守卫必须按 `closeDate` 提问**（2026-10-10, S0）：结班常发生在学期结束之后，
     * 而归属关系在学期结束后仍是开放的（`validTo = null`）。问"今天"会把设了
     * `endTermId` 的班永久锁死（D8 死锁）；问 `closeDate` 那天，越过班级生效结束日即"无人"。
     */
    @Transactional("tenantTransactionManager")
    open fun handle(cmd: CloseClazzCmd): ClazzCommandResult = executeIdempotentCommand(
        cmd.meta,
        "OC7_CLOSE_CLAZZ",
        idempotency,
    ) {
        val clazz = clazzes.findById(cmd.clazzId) ?: throw ClazzNotFoundException(cmd.clazzId)
        requireVersion(cmd.clazzId, clazz.version, cmd.expectedVersion)
        requireClazzRule(
            !rules.hasActiveMembers(clazz.clazzId, cmd.closeDate),
            "班级仍有有效学生归属，不能直接结班：clazzId=${clazz.clazzId}、closeDate=${cmd.closeDate}",
        )
        val startTerm = terms.findById(clazz.startTermId) ?: throw ClazzTermNotFoundException(clazz.startTermId)
        val endTerm = cmd.endTermId?.let { terms.findById(it) ?: throw ClazzTermNotFoundException(it) }

        clazz.close(
            tenantId = cmd.meta.tenantId,
            startTerm = startTerm,
            closeDate = cmd.closeDate,
            reason = cmd.reason,
            endTerm = endTerm,
        )
        clazzes.save(clazz)
        clazz.toResult()
    }

    /**
     * OC8 重开（误结班的唯一更正入口）。
     *
     * **无补偿写入**：不改 `endTermId`、不恢复归属（见 `Clazz.reopen` 的 KDoc）。
     */
    @Transactional("tenantTransactionManager")
    open fun handle(cmd: ReopenClazzCmd): ClazzCommandResult = executeIdempotentCommand(
        cmd.meta,
        "OC8_REOPEN_CLAZZ",
        idempotency,
    ) {
        val clazz = clazzes.findById(cmd.clazzId) ?: throw ClazzNotFoundException(cmd.clazzId)
        requireVersion(cmd.clazzId, clazz.version, cmd.expectedVersion)

        clazz.reopen(
            tenantId = cmd.meta.tenantId,
            reason = cmd.reason,
            reopenedAt = cmd.meta.requestedAt,
        )
        clazzes.save(clazz)
        clazz.toResult()
    }

    /**
     * 该班在"某个名字下"的展示名（写侧查重用）。
     *
     * 目标学期固定取**该班自己的起始学期**（§4.3 不变量 6）：此时学年差为 0 ⇒
     * 升级制的派生年级就是起始年级，这正是查重要比较的那个年级。
     */
    private fun Clazz.displayNameWith(
        name: String,
        startTerm: ClazzTermSnapshot,
        grades: List<GradeLevel>,
    ): String {
        val grade = ClazzGradePolicy.gradeAt(this, startTerm, startTerm, grades)
        return ClazzGradePolicy.displayNameOf(clazzType, name, grade)
    }

    private fun Clazz.toResult(): ClazzCommandResult {
        val eventTypes = pendingEvents.map { it::class.simpleName.orEmpty() }
        record(this)
        return ClazzCommandResult(
            aggregateId = clazzId.toString(),
            version = version,
            eventTypes = eventTypes,
        )
    }
}

/**
 * 乐观锁前置校验（与学期侧 `requireVersion` 同一句话、同一个码）。
 *
 * 它挡的是"两个人在同一张表单上改同一个班"：后提交的人拿着过期版本号写下去，
 * 会把前一个人的修改静默覆盖掉。**不传 `expectedVersion` = 不做校验**（兼容脚本与内部调用）。
 */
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
