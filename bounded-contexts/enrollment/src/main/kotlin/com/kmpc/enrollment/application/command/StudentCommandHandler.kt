package com.kmpc.enrollment.application.command

import com.kmpc.contracts.security.CampusContext
import com.kmpc.contracts.port.ClazzQueryPort
import com.kmpc.contracts.port.GuardianTenantIndexPort
import com.kmpc.enrollment.domain.guardian.GuardianContact
import com.kmpc.enrollment.domain.guardian.GuardianNumbering
import com.kmpc.enrollment.domain.membership.clazzNotAssignable
import com.kmpc.enrollment.domain.port.BusinessClock
import com.kmpc.enrollment.domain.port.ClazzMembershipRepository
import com.kmpc.enrollment.domain.port.GuardianContactNumberSequencePort
import com.kmpc.enrollment.domain.port.GuardianContactRepository
import com.kmpc.enrollment.domain.port.StudentNumberSequencePort
import com.kmpc.enrollment.domain.port.StudentRepository
import com.kmpc.enrollment.domain.student.Student
import com.kmpc.enrollment.domain.student.StudentNumbering
import com.kmpc.enrollment.domain.student.StudentStatus
import com.kmpc.enrollment.domain.student.requireStudentRule
import com.kmpc.enrollment.domain.student.studentAlreadyLeft
import com.kmpc.enrollment.domain.student.studentNotFound
import com.kmpc.platform.outbox.OutboxRecorder
import java.time.LocalDate
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager

/**
 * 学籍命令处理器（Phase 3.1 的 EC1~EC7；S1 交付 EC1，S4 交付 EC5，S5 交付 EC7）。
 *
 * ## 编排分工
 *
 * 聚合只守卫自身不变量与状态机（它不查库）；跨聚合的事实（班级在读期、
 * 容量、主班重叠、离校时的班级生效结束日）一律**先查端口、再动聚合**，
 * 拒绝必须发生在任何状态变更之前——这是 `ClazzCommandHandler` 的同一纪律。
 *
 * ## 业务今天取 `BusinessClock`，不取 `LocalDate.now()`
 *
 * "未来出生日期"这类判断用的是**业务今天**（Asia/Shanghai 的自然日），
 * 组合根的 `Clock` 经 `BusinessClock` 换算后是唯一来源（测试可注入固定日期）；
 * 直接 `LocalDate.now()` 会让同一份代码在服务器时区（常见是 UTC）下早/晚一天。
 */
open class StudentCommandHandler(
    private val students: StudentRepository,
    private val memberships: ClazzMembershipRepository,
    private val sequences: StudentNumberSequencePort,
    private val clazzes: ClazzQueryPort,
    private val businessClock: BusinessClock,
    /** 建档时一并创建家长联系人（增量二，R11）：同一事务、同一互斥点。 */
    private val guardians: GuardianContactRepository,
    private val guardianSequences: GuardianContactNumberSequencePort,
    outbox: OutboxRecorder,
    private val idempotency: EnrollmentCommandIdempotencyStore = NoopEnrollmentCommandIdempotencyStore(),
    private val guardianTenantIndex: GuardianTenantIndexPort = GuardianTenantIndexPort.NOOP,
    private val sourceRev: EnrollmentClazzSourceRevPort = EnrollmentClazzSourceRevPort.NOOP,
) : OutboxAwareHandler(outbox) {

    /**
     * EC1 建档（端点 48）：同事务完成学籍建档与至少一条家长联系人创建（发 EE1 + EE8×N）。
     * 联系人数量/去重由 [planGuardianContacts] 前置校验；`duplicateLeftHint` 仅提示不拒绝。
     * 详述见 `docs/backend/design-notes/enrollment.md` §2.1。
     */
    @Transactional("tenantTransactionManager")
    open fun handle(cmd: RegisterStudentCmd): RegisterStudentResult {
        val receipt = executeIdempotentCommand(
            cmd.meta,
            EnrollmentCommandNames.REGISTER_STUDENT,
            idempotency,
        ) {
            // 三条只属于本层的规则（不属于聚合）先在这里落定，再开始任何写操作。
            val contactsToCreate = planGuardianContacts(cmd.guardians)
            val sequence = sequences.nextStudentSequence(cmd.meta.tenantId)
            val studentId = StudentNumbering.studentId(cmd.meta.tenantId, sequence)
            val student = Student.register(
                studentId = studentId,
                tenantId = cmd.meta.tenantId,
                name = cmd.name,
                gender = cmd.gender,
                birthDate = cmd.birthDate,
                today = businessClock.today(),
                registeredAt = cmd.meta.requestedAt,
            )
            val contacts = contactsToCreate.map { contact ->
                GuardianContact.create(
                    contactId = GuardianNumbering.guardianContactId(
                        cmd.meta.tenantId,
                        guardianSequences.nextGuardianContactSequence(cmd.meta.tenantId),
                    ),
                    tenantId = cmd.meta.tenantId,
                    studentId = studentId,
                    name = contact.name,
                    phone = contact.phone,
                    relation = contact.relation,
                    // 建档的那一刻就是"录入这位家长"的时刻，两者共用命令受理时间。
                    addedAt = cmd.meta.requestedAt,
                )
            }
            // 先取事件类型再 record：`record` 会把待发事件清空（pull 语义）。
            val eventTypes = (student.pendingEvents + contacts.flatMap { it.pendingEvents })
                .map { it::class.simpleName.orEmpty() }
            students.save(student)
            contacts.forEach { guardians.save(it) }
            record(student)
            contacts.forEach { record(it) }
            scheduleIndexSync(cmd.meta.tenantId, contacts.map { it.phone })
            EnrollmentCommandResult(
                aggregateId = studentId.toString(),
                version = student.version,
                eventTypes = eventTypes,
                relatedContacts = contacts.map {
                    RegisteredGuardianContact(
                        contactId = it.contactId,
                        name = it.name,
                        phone = it.phone,
                        relation = it.relation,
                    )
                },
            )
        }

        val studentId = receipt.aggregateId.toLong()
        return RegisterStudentResult(
            studentId = studentId,
            // 建档那一刻的状态恒为 ACTIVE（回执描述的是**这次命令的结果**，不是"学生现在怎么样"；
            // 要知道当前状态请用端点 47，同一次重放也因此与首次一致）。
            status = StudentStatus.ACTIVE,
            version = receipt.version,
            eventTypes = receipt.eventTypes,
            // 重放时由 `t_enrollment_command.relatedContacts` 重建 ⇒ 与首次逐字一致（R13）。
            guardians = receipt.relatedContacts,
            duplicateLeftHint = duplicateLeftHint(
                name = cmd.name.trim(),
                birthDate = cmd.birthDate,
                selfStudentId = studentId,
            ),
        )
    }

    /**
     * EC5 离校（端点 52）：锁学籍行后先做终态检查（幂等块外，已 `LEFT` 一律 `400 + 50004`），
     * 批量校验无未来生效冲突关系后同事务关闭全部开放归属并置 `LEFT`（发 EE2 + EE5×N）。
     * 详述见 `docs/backend/design-notes/enrollment.md` §2.1。
     */
    @Transactional("tenantTransactionManager")
    open fun handle(cmd: LeaveSchoolCmd): LeaveSchoolResult {
        // 先按班级升序推进潜在受影响主班的来源修订锁，严格遵守「班级来源锁 → 学生锁」全局顺序。
        sourceRev.bumpOpenPrimaryClazzesOfStudent(cmd.studentId)
        // ⚠️ 终态检查在幂等块外：已 LEFT 一律 50004（同一 commandId 也是），见上方 KDoc。
        val student = students.lockForUpdate(cmd.studentId) ?: studentNotFound(cmd.studentId)
        if (student.isLeft) studentAlreadyLeft(cmd.studentId)

        // 回执里的明细在块内填充；若重放走了 Completed 短路，这里保持空表（理论上不可达：
        // 首次成功必然已把学籍置成 LEFT，第二次会在上面被拒）。
        val closed = mutableListOf<ClosedMembership>()
        val receipt = executeIdempotentCommand(
            cmd.meta,
            EnrollmentCommandNames.LEAVE_SCHOOL,
            idempotency,
        ) {
            val open = memberships.findOpenByStudentForUpdate(cmd.studentId)
            val byClazz = clazzes.clazzBriefs(open.map { it.clazzId }.distinct()).associateBy { it.clazzId }
            val conflicts = open.filter { it.validFrom.isAfter(cmd.leftDate) }
            requireStudentRule(
                conflicts.isEmpty(),
                "以下归属的生效日晚于离校日，不能随离校关闭：" +
                    conflicts.joinToString("、") { conflict ->
                        "membershipId=${conflict.membershipId}（clazzId=${conflict.clazzId}、" +
                            "validFrom=${conflict.validFrom}）"
                    },
            )
            val upperBounds = open.associateWith { membership ->
                val clazz = byClazz[membership.clazzId] ?: clazzNotAssignable(membership.clazzId)
                CampusContext.checkTarget(clazz.campusId)
                minOf(cmd.leftDate, clazz.effectiveToDate ?: cmd.leftDate)
            }

            // 1) 学籍走唯一迁移（终态），事件 EE2 排在 eventTypes 第一位。
            val leftEvent = student.leave(
                leftDate = cmd.leftDate,
                reason = cmd.reason,
                leftAt = cmd.meta.requestedAt,
            )
            val eventTypes = mutableListOf(leftEvent::class.simpleName.orEmpty())
            val closeDate = businessClock.today()
            // 2) 逐条关闭开放关系；EE5 的 validTo 是业务日、closeDate 是操作日。
            for (membership in open) {
                val validTo = upperBounds.getValue(membership)
                val event = membership.close(
                    validTo = validTo,
                    reason = "离校关闭（原因为学生离校）：${cmd.reason}",
                    closeDate = closeDate,
                    closedAt = cmd.meta.requestedAt,
                )
                eventTypes += event::class.simpleName.orEmpty()
                closed += ClosedMembership(
                    membershipId = membership.membershipId,
                    clazzId = membership.clazzId,
                    validTo = validTo,
                )
            }
            // 3) 落库 + 发件箱：1 条 EE2（学籍）+ N 条 EE5（关系）。
            students.save(student)
            record(student)
            for (membership in open) {
                memberships.save(membership)
                record(membership)
            }
            EnrollmentCommandResult(
                aggregateId = cmd.studentId.toString(),
                version = student.version,
                eventTypes = eventTypes,
            )
        }

        return LeaveSchoolResult(
            studentId = cmd.studentId,
            // 回执描述的是这次命令的结果：离校成功后状态恒为 LEFT。
            status = StudentStatus.LEFT,
            leftDate = cmd.leftDate,
            version = receipt.version,
            eventTypes = receipt.eventTypes,
            closedMemberships = closed.toList(),
        )
    }

    /**
     * EC7 更正档案（`docs/API.md` §3.10 端点 56）。
     *
     * ## 顺序：锁学籍行 → 聚合内守卫 + 迁移 → 落库 + 发件箱
     *
     * 与 EC1/EC5 同一纪律：所有拒绝都发生在**任何状态变更之前**（聚合的三个守卫与
     * "无实际变化"检查都在写 `name`/`gender`/`birthDate` 之前算完）。这里没有跨聚合事实要查，
     * 因此是 3.1 里**唯一**不需要 `ClazzQueryPort` 的写命令。
     *
     * ## 为什么走"重放返回首次结果"（与 EC4/EC5 不同）
     *
     * 更正是**幂等的更新**：把 `name` 从"A"改成"B"再做一次（值已经是"B"）会被聚合的
     * "无实际变化"守卫拒绝——如果把它放在幂等块**外**，同一 `commandId` 的重放会从
     * "成功"翻成"400 + 90001"，客户端重试拿到的东西与首次完全不同。
     * 放进块内则是标准语义：`Completed` 直接返回首次回执（`docs/API.md` §3.10：
     * 48/49/50/51/52/56 里只有 51/52 是终态例外）。
     *
     * ## 幂等记录要能重建 `changedFields`
     *
     * 回执里的 `changedFields` 无法从"当前值"重算（第一次执行后值就变了），因此它随首次回执
     * 一起落进 `t_enrollment_command` 的 `event_types` JSON 列（见 [EnrollmentCommandResult]）。
     */
    @Transactional("tenantTransactionManager")
    open fun handle(cmd: ReviseStudentCmd): ReviseStudentResult {
        val receipt = executeIdempotentCommand(
            cmd.meta,
            EnrollmentCommandNames.REVISE_STUDENT,
            idempotency,
        ) {
            // 锁学籍行：并发更正同一个学生时串行化（也让"不存在"在这里 fail-fast）。
            val student = students.lockForUpdate(cmd.studentId) ?: studentNotFound(cmd.studentId)
            val event = student.revise(
                name = cmd.name,
                gender = cmd.gender,
                birthDate = cmd.birthDate,
                clearGender = cmd.clearGender,
                clearBirthDate = cmd.clearBirthDate,
                reason = cmd.reason,
                today = businessClock.today(),
                revisedAt = cmd.meta.requestedAt,
            )
            val eventTypes = listOf(event::class.simpleName.orEmpty())
            students.save(student)
            record(student)
            EnrollmentCommandResult(
                aggregateId = cmd.studentId.toString(),
                version = student.version,
                eventTypes = eventTypes,
                changedFields = event.changedFields,
            )
        }

        return ReviseStudentResult(
            studentId = receipt.aggregateId.toLong(),
            changedFields = receipt.changedFields,
            version = receipt.version,
            eventTypes = receipt.eventTypes,
        )
    }

    /**
     * 现算"同名同生日的既有已离校学籍"提示。
     *
     * 出生日期缺失时**不查**：`(姓名, 无出生日期)` 不是一个能判定"同一个人"的条件，
     * 退化成按姓名匹配会把同名的所有离校生都翻出来。
     */
    private fun duplicateLeftHint(name: String, birthDate: LocalDate?, selfStudentId: Long): DuplicateLeftHint? {
        if (birthDate == null) return null
        return students.findLeftCopies(name, birthDate, limit = 1)
            .firstOrNull { it.studentId != selfStudentId }
            ?.let { DuplicateLeftHint(studentId = it.studentId, name = it.name, birthDate = it.birthDate) }
    }

    private fun scheduleIndexSync(tenantId: Long, phones: Collection<String>) {
        if (guardianTenantIndex === GuardianTenantIndexPort.NOOP || phones.isEmpty()) return
        val distinct = phones.distinct()
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(object : TransactionSynchronization {
                override fun afterCommit() {
                    guardianTenantIndex.syncPhones(tenantId, distinct)
                }
            })
        } else {
            guardianTenantIndex.syncPhones(tenantId, distinct)
        }
    }
}
