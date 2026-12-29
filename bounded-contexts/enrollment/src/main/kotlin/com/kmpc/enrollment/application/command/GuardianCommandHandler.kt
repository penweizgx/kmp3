package com.kmpc.enrollment.application.command

import com.kmpc.contracts.port.GuardianTenantIndexPort
import com.kmpc.enrollment.domain.guardian.GuardianContact
import com.kmpc.enrollment.domain.guardian.GuardianNumbering
import com.kmpc.enrollment.domain.guardian.GuardianPhone
import com.kmpc.enrollment.domain.guardian.duplicateGuardianPhone
import com.kmpc.enrollment.domain.guardian.guardianNotFound
import com.kmpc.enrollment.domain.port.GuardianContactNumberSequencePort
import com.kmpc.enrollment.domain.port.GuardianContactRepository
import com.kmpc.enrollment.domain.port.StudentRepository
import com.kmpc.enrollment.domain.student.studentNotFound
import com.kmpc.platform.outbox.OutboxRecorder
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager

/**
 * 家长联系人命令处理器（EC8~EC10，端点 58~60）：先查端口再动聚合，统一先锁学籍行再加锁重读联系人行。
 * 手机号经 `GuardianPhone.requireValid` 归一化后用于唯一性预检与聚合。
 * 详述见 `docs/backend/design-notes/enrollment.md` §2.3。
 */
open class GuardianCommandHandler(
    private val guardians: GuardianContactRepository,
    private val students: StudentRepository,
    private val sequences: GuardianContactNumberSequencePort,
    outbox: OutboxRecorder,
    private val idempotency: EnrollmentCommandIdempotencyStore = NoopEnrollmentCommandIdempotencyStore(),
    private val guardianTenantIndex: GuardianTenantIndexPort = GuardianTenantIndexPort.NOOP,
) : OutboxAwareHandler(outbox) {

    /**
     * EC8 新增家长联系人（`docs/API.md` §3.10 端点 58）。
     *
     * ## 顺序
     *
     * 幂等预留 → **锁学籍行**（学生不存在 ⇒ `400 + 50001`）→ 发号 → 归一化电话 →
     * **唯一性预检**（命中 ⇒ `400 + 90001`）→ `GuardianContact.create`（格式/长度守卫）
     * → 落库 → 事件入发件箱 → 回执。
     *
     * 发号在守卫之前，与 EC1 同一取舍：序号走调用方事务（`REQUIRED`），守卫抛错时
     * `p_seq_counter` 的推进与 `t_enrollment_command` 的预留一起回滚，序号不会留空号。
     *
     * ## 学生状态不参与判断（R8）
     *
     * `LEFT`（已离校）的学生**允许**维护联系人：离校不等于资料不能修（补录家长电话正是
     * 离校后最常见的事）。因此这里只判"学生是否存在"，**刻意不看** `student.status`。
     */
    @Transactional("tenantTransactionManager")
    open fun handle(cmd: AddGuardianContactCmd): AddGuardianContactResult {
        val receipt = executeIdempotentCommand(
            cmd.meta,
            EnrollmentCommandNames.ADD_GUARDIAN_CONTACT,
            idempotency,
        ) {
            val student = students.lockForUpdate(cmd.studentId) ?: studentNotFound(cmd.studentId)
            val sequence = sequences.nextGuardianContactSequence(cmd.meta.tenantId)
            val contactId = GuardianNumbering.guardianContactId(cmd.meta.tenantId, sequence)
            val phone = GuardianPhone.requireValid(cmd.phone)

            guardians.findActiveByStudentAndPhone(student.studentId, phone)?.let {
                duplicateGuardianPhone(student.studentId, phone)
            }

            val contact = GuardianContact.create(
                contactId = contactId,
                tenantId = cmd.meta.tenantId,
                studentId = student.studentId,
                name = cmd.name,
                phone = phone,
                relation = cmd.relation,
                addedAt = cmd.meta.requestedAt,
            )
            // 先取事件类型再 record：`record` 会把待发事件清空（pull 语义）。
            val eventTypes = contact.pendingEvents.map { it::class.simpleName.orEmpty() }
            guardians.save(contact)
            record(contact)
            scheduleIndexSync(cmd.meta.tenantId, listOf(contact.phone))
            EnrollmentCommandResult(
                aggregateId = contactId.toString(),
                version = contact.version,
                eventTypes = eventTypes,
            )
        }

        return AddGuardianContactResult(
            contactId = receipt.aggregateId.toLong(),
            // `studentId` 来自命令而不是回执：它是**路径参数**，重放时必须与首次一致。
            studentId = cmd.studentId,
            version = receipt.version,
            eventTypes = receipt.eventTypes,
        )
    }

    /**
     * EC9 更正家长联系人（`docs/API.md` §3.10 端点 59）。
     *
     * ## 顺序
     *
     * 普通读定位（拿 `studentId`，联系人不存在/已删除 ⇒ `400 + 50005`）→ 幂等预留
     * → 锁学籍行 → `findByIdForUpdate` **加锁重读**（期间被删 ⇒ 同样 `50005`）
     * → 改电话时做唯一性预检（排除自身）→ `revise`（聚合守卫：格式/长度/矛盾/无变化）
     * → 落库 → 发件箱 → 回执。
     *
     * ## 为什么"定位读"在幂等块**外**
     *
     * 两个理由：① 它同时是回执里 `studentId` 的来源（回执只存 `contactId`，
     * 拿不到学生），放在块外就不必在重放路径上再查一次；② 它让"联系人不存在"的拒绝
     * 与 EC10 的终态检查落在同一位置，语义一致（旧 `contactId` 深链 ⇒ `50005`）。
     *
     * ## 改电话的唯一性预检要**排除自身**
     *
     * 否则"把电话改成跟当前一模一样"（无变化，本该由聚合的 R9 拒）会先被判成重复号码，
     * 报出与事实不符的理由。排除自身后，同号码改同号码由 R9 拒绝、真正撞别人号码由
     * `90001` 拒绝，两条路各自说自己的话。
     */
    @Transactional("tenantTransactionManager")
    open fun handle(cmd: ReviseGuardianContactCmd): ReviseGuardianContactResult {
        val located = guardians.findById(cmd.contactId) ?: guardianNotFound(cmd.contactId)

        val receipt = executeIdempotentCommand(
            cmd.meta,
            EnrollmentCommandNames.REVISE_GUARDIAN_CONTACT,
            idempotency,
        ) {
            students.lockForUpdate(located.studentId) ?: studentNotFound(located.studentId)
            val contact = guardians.findByIdForUpdate(cmd.contactId) ?: guardianNotFound(cmd.contactId)

            // 空白/缺失 = 不修改电话；给了非空值就必须是合法手机号（没有"清空电话"这条路）。
            val newPhone = cmd.phone?.takeIf { it.isNotBlank() }?.let { GuardianPhone.requireValid(it) }
            if (newPhone != null && newPhone != contact.phone) {
                guardians.findActiveByStudentAndPhone(contact.studentId, newPhone)
                    ?.takeIf { it.contactId != contact.contactId }
                    ?.let { duplicateGuardianPhone(contact.studentId, newPhone) }
            }

            val oldPhone = contact.phone
            val event = contact.revise(
                name = cmd.name,
                phone = newPhone,
                relation = cmd.relation,
                clearName = cmd.clearName,
                clearRelation = cmd.clearRelation,
                revisedAt = cmd.meta.requestedAt,
            )
            val eventTypes = contact.pendingEvents.map { it::class.simpleName.orEmpty() }
            guardians.save(contact)
            record(contact)
            scheduleIndexSync(cmd.meta.tenantId, listOfNotNull(oldPhone, contact.phone))
            EnrollmentCommandResult(
                aggregateId = contact.contactId.toString(),
                version = contact.version,
                eventTypes = eventTypes,
                changedFields = event.changedFields,
            )
        }

        return ReviseGuardianContactResult(
            contactId = receipt.aggregateId.toLong(),
            studentId = located.studentId,
            changedFields = receipt.changedFields,
            version = receipt.version,
            eventTypes = receipt.eventTypes,
        )
    }

    /**
     * EC10 删除家长联系人（`docs/API.md` §3.10 端点 60）。
     *
     * ## 为什么终态检查在幂等块**外**（与 EC4/EC5 同口径）
     *
     * 删除是终态：对一条**已删除**的联系人再发一次删除（**同一 `commandId` 也是**）
     * ⇒ `400 + 50005`，不返回首次回执。放进块内的话，同一份代码会因为"是不是同一个
     * `commandId`"而对同一个非法请求给出两种结果，客户端无法据此判断该怎么办。
     * 这里的"幂等"含义是**不重复生效**（不会删第二次、不会多发事件），
     * 而不是"重复请求返回成功"——`docs/API.md` §3.10 的共享幂等行据此把 60 从
     * "重复提交返回首次结果"的清单里剔除（58/59 保留）。
     *
     * JPA 路径看不到已删除行（`@SQLRestriction("opt_deleted = 0")`），
     * 因此"不存在"与"已删除"在这里天然合并成同一个 `50005`——这是刻意的口径
     * （`GuardianErrors.guardianNotFound` 的 KDoc）。
     *
     * ## 删除是**逻辑删除**
     *
     * `contact.remove` 只置聚合的 `removed`；映射层据此写 `opt_deleted = id`（R7：
     * 历史留痕、同号码允许重录，唯一键 `(student_id, phone, opt_deleted)` 使新旧行不冲突）。
     */
    @Transactional("tenantTransactionManager")
    open fun handle(cmd: RemoveGuardianContactCmd): RemoveGuardianContactResult {
        // ⚠️ 终态检查在幂等块外：已删除一律 50005（同一 commandId 也是），见上方 KDoc。
        val located = guardians.findById(cmd.contactId) ?: guardianNotFound(cmd.contactId)

        val receipt = executeIdempotentCommand(
            cmd.meta,
            EnrollmentCommandNames.REMOVE_GUARDIAN_CONTACT,
            idempotency,
        ) {
            students.lockForUpdate(located.studentId) ?: studentNotFound(located.studentId)
            val contact = guardians.findByIdForUpdate(cmd.contactId) ?: guardianNotFound(cmd.contactId)

            val removedPhone = contact.phone
            val event = contact.remove(cmd.meta.requestedAt)
            val eventTypes = mutableListOf(event::class.simpleName.orEmpty())
            guardians.save(contact)
            record(contact)
            scheduleIndexSync(cmd.meta.tenantId, listOf(removedPhone))
            EnrollmentCommandResult(
                aggregateId = contact.contactId.toString(),
                version = contact.version,
                eventTypes = eventTypes,
            )
        }

        return RemoveGuardianContactResult(
            contactId = receipt.aggregateId.toLong(),
            studentId = located.studentId,
            version = receipt.version,
            eventTypes = receipt.eventTypes,
        )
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
