package com.kmpc.enrollment.infrastructure.persistence

import com.kmpc.contracts.security.CampusContext
import com.kmpc.contracts.port.AttendanceClazzQueryPort
import com.kmpc.contracts.port.AttendanceRolePermissionsPort
import com.kmpc.contracts.port.CampusTimeZoneQueryPort
import com.kmpc.contracts.port.StaffDirectoryPort
import com.kmpc.contracts.port.StructureQueryPort
import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.contracts.security.AccountPrincipal
import com.kmpc.enrollment.application.admission.*
import com.kmpc.enrollment.application.command.EnrollmentCommandMeta
import com.kmpc.enrollment.application.command.RegisterStudentCmd
import com.kmpc.enrollment.application.command.StudentCommandHandler
import com.kmpc.enrollment.domain.admission.*
import com.kmpc.enrollment.domain.port.StudentRepository
import com.kmpc.platform.outbox.OutboxRecorder
import com.kmpc.platform.persistence.tenant.TenantContext
import jakarta.persistence.EntityManager
import jakarta.persistence.LockModeType
import java.security.MessageDigest
import java.sql.Timestamp
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.util.HexFormat
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.access.AccessDeniedException
import org.springframework.transaction.annotation.Transactional
import tools.jackson.databind.json.JsonMapper

@Transactional("tenantTransactionManager")
open class AdmissionService(
    private val em: EntityManager,
    private val jdbc: JdbcTemplate,
    private val json: JsonMapper,
    private val reads: AdmissionQueries,
    private val access: AdmissionAccess,
    private val students: StudentRepository,
    private val studentCommands: StudentCommandHandler,
    private val outbox: OutboxRecorder,
    private val clock: Clock,
) : Admissions {
    @Transactional("tenantTransactionManager", readOnly = true)
    override fun campuses(principal: AccountPrincipal): List<Map<String, Any?>> =
        listOfNotNull(access.resolve(principal)?.takeIf { ADMISSION_READ in it.permissions }?.let { campus ->
            mapOf("id" to campus.id.toString(), "name" to campus.name, "today" to campus.today(clock),
                "timeZone" to campus.zone.id, "permissions" to campus.permissions)
        })

    @Transactional("tenantTransactionManager", readOnly = true)
    override fun list(
        principal: AccountPrincipal, campusId: Long, filter: AdmissionListFilter, page: Int, size: Int,
    ): AdmissionPage<Map<String, Any?>> {
        val scope = scope(principal, ADMISSION_READ, campusId)
        val today = scope.today(clock)
        if (filter.ageYears != null && filter.ageYears !in 0..9999) invalidAdmission("ageYears", "请输入有效周岁")
        val result = reads.rows(campusId, AdmissionRowFilter(filter.keyword, filter.stage, filter.ageYears,
            AdmissionProfile.monthIndex(YearMonth.from(today))), page, size)
        val latest = reads.latestNotes(result.items.map(AdmissionEntity::id))
        return AdmissionPage(result.items.map { row(it, scope, today, latest[it.id]) }, page, size, result.total)
    }

    @Transactional("tenantTransactionManager", readOnly = true)
    override fun detail(principal: AccountPrincipal, id: Long): Map<String, Any?> {
        val scope = scope(principal, ADMISSION_READ)
        val item = target(id, scope)
        val profile = item.profile()
        return row(item, scope, scope.today(clock), reads.latestNotes(listOf(id))[id]) + mapOf(
            "profile" to mapOf("phone" to profile.phone, "ageYears" to profile.ageYears, "ageMonths" to profile.ageMonths,
                "nickname" to profile.nickname, "birthMonth" to profile.birthMonth?.toString(),
                "relation" to profile.relation, "area" to profile.area),
            "registeredAt" to item.registeredAt.toString(), "registeredByName" to item.registeredByName,
            "enrolledAt" to item.enrolledAt?.toString(),
        )
    }

    @Transactional("tenantTransactionManager", readOnly = true)
    override fun notes(principal: AccountPrincipal, id: Long, page: Int, size: Int): AdmissionPage<Map<String, Any?>> {
        target(id, scope(principal, ADMISSION_READ))
        val result = reads.notes(id, page, size)
        return AdmissionPage(result.items.map {
            mapOf("id" to it.id.toString(), "version" to it.optVersion.toString(), "body" to it.body,
                "createdAt" to it.createdAt.toString(), "createdByName" to it.createdByName,
                "editedAt" to it.editedAt?.toString(), "editedByName" to it.editedByName)
        }, page, size, result.total)
    }

    @Transactional("tenantTransactionManager", readOnly = true)
    override fun matches(
        principal: AccountPrincipal, purpose: AdmissionMatchPurpose, campusId: Long?, phone: List<String>, page: Int, size: Int,
    ): AdmissionPage<Map<String, Any?>> {
        val studentEntry = purpose == AdmissionMatchPurpose.STUDENT
        val scope = scope(principal, if (studentEntry) ADMISSION_MANAGE else ADMISSION_READ, campusId)
        if (studentEntry) requirePermission(scope, STUDENT_MANAGE)
        else if (campusId == null) invalidAdmission("campusId", "请选择校区")
        if (phone.size !in 1..(if (studentEntry) 5 else 1)) invalidAdmission("phone", "联系电话数量无效")
        val keys = phone.mapTo(linkedSetOf()) { value ->
            if (studentEntry) value.trim().takeIf(AdmissionProfile.MOBILE::matches)
                ?: invalidAdmission("phone", "请输入有效家长手机号")
            else AdmissionProfile.phoneKey(value) ?: invalidAdmission("phone", "请输入有效联系电话")
        }
        val result = reads.rows(scope.id, AdmissionRowFilter(phones = keys, unlinked = studentEntry), page, size)
        val today = scope.today(clock)
        return AdmissionPage(result.items.map { candidate(it, scope, today) }, page, size, result.total)
    }

    override fun register(principal: AccountPrincipal, input: RegisterAdmission): Any {
        val scope = scope(principal, ADMISSION_MANAGE, input.campusId)
        return write(scope, input.commandId, "register", null, input) { at ->
            if (input.stage !in initialStages) invalidAdmission("stage", "初次登记请选择咨询、参观或意向")
            val item = AdmissionEntity(
                nextId(scope, "admission"), scope.id, at.atZone(scope.zone).toLocalDate(), at,
                scope.actorId, scope.actorName, input.stage,
            )
            item.revise(input.profile.toProfile())
            em.persist(item)
            val event = AdmissionRegisteredEvt(meta(scope, input.commandId, item, at), item.registeredOn, item.stage, item.profile())
            stageLog(event, null, item.stage)
            val noteEvent = input.firstNote?.let { newNote(scope, item, input.commandId, it, at, ordinal = 1) }
            outbox.record(listOfNotNull(event, noteEvent))
            receipt(item, input.commandId, noteId = noteEvent?.noteId, noteVersion = noteEvent?.let { 0 })
        }
    }

    override fun revise(principal: AccountPrincipal, id: Long, input: ReviseAdmission): Any {
        val scope = scope(principal, ADMISSION_MANAGE)
        return write(scope, input.commandId, "revise", id, input) { at ->
            val item = target(id, scope, lock = true)
            checkVersion(input.expectedVersion, item.optVersion)
            val previous = item.profile()
            item.revise(input.profile.toProfile())
            if (previous != item.profile()) {
                em.flush()
                outbox.record(listOf(AdmissionRevisedEvt(meta(scope, input.commandId, item, at), item.profile())))
            }
            receipt(item, input.commandId)
        }
    }

    override fun stage(principal: AccountPrincipal, id: Long, input: ChangeAdmissionStage): Any {
        val scope = scope(principal, ADMISSION_MANAGE)
        return write(scope, input.commandId, "stage", id, input) { at ->
            val item = target(id, scope, lock = true)
            checkVersion(input.expectedVersion, item.optVersion)
            val previous = item.stage
            item.changeStage(input.stage, at)
            em.flush()
            val event = AdmissionStageChangedEvt(meta(scope, input.commandId, item, at), previous, item.stage)
            stageLog(event, previous, item.stage)
            outbox.record(listOf(event))
            receipt(item, input.commandId)
        }
    }

    override fun addNote(principal: AccountPrincipal, id: Long, input: AddAdmissionNote): Any {
        val scope = scope(principal, ADMISSION_MANAGE)
        return write(scope, input.commandId, "addNote", id, input) { at ->
            val item = target(id, scope)
            val event = newNote(scope, item, input.commandId, input.body, at)
            outbox.record(listOf(event))
            receipt(item, input.commandId, event.noteId, 0)
        }
    }

    override fun reviseNote(principal: AccountPrincipal, id: Long, noteId: Long, input: ReviseAdmissionNote): Any {
        val scope = scope(principal, ADMISSION_MANAGE)
        return write(scope, input.commandId, "reviseNote", id, listOf(noteId, input)) { at ->
            val item = target(id, scope)
            val note = em.find(AdmissionNoteEntity::class.java, noteId, LockModeType.PESSIMISTIC_WRITE)
                ?.takeIf { it.admissionId == id } ?: throw BizException(ErrorCode.ADMISSION_NOT_FOUND)
            checkVersion(input.expectedVersion, note.optVersion)
            val body = admissionNote(input.body)
            if (body != note.body) {
                note.revise(body, scope.actorId, scope.actorName, at)
                em.flush()
                val event = AdmissionNoteRevisedEvt(meta(scope, input.commandId, item, at).copy(version = note.optVersion.toLong()), noteId, body)
                outbox.record(listOf(event))
            }
            receipt(item, input.commandId, noteId, note.optVersion)
        }
    }

    override fun enroll(principal: AccountPrincipal, id: Long, input: EnrollAdmission): Any {
        val scope = scope(principal, ADMISSION_MANAGE)
        val draft = input.newStudent
        val existing = input.existingStudentId
        if ((draft == null) == (existing == null) || (existing != null && input.origin == AdmissionOrigin.STUDENT)) {
            invalidAdmission("student", "请选择已有学生或新建学生")
        }
        requirePermission(scope, if (draft != null) STUDENT_MANAGE else STUDENT_READ)
        return write(scope, input.commandId, "enroll", id, input) { at ->
            val item = target(id, scope, lock = true)
            item.checkEnrollment(input.confirmLost)
            checkVersion(input.expectedVersion, item.optVersion)
            if (input.origin == AdmissionOrigin.STUDENT &&
                draft?.guardians.orEmpty().none { it.phone.trim() == item.phoneKey && AdmissionProfile.MOBILE.matches(it.phone.trim()) }
            ) throw BizException(ErrorCode.ADMISSION_MATCH_CHANGED)

            val registered = draft?.let {
                val nestedId = UUID.randomUUID()
                studentCommands.handle(RegisterStudentCmd(
                    meta = EnrollmentCommandMeta(nestedId, scope.tenantId, scope.actorId, at),
                    name = it.name, gender = it.gender, birthDate = it.birthDate, guardians = it.guardians.orEmpty(),
                ))
            }
            val studentId = registered?.studentId ?: requireNotNull(existing)
            if (registered == null && students.lockForUpdate(studentId)?.isLeft != false) {
                throw BizException(ErrorCode.ADMISSION_STUDENT_INACTIVE)
            }
            val previous = item.stage
            item.enroll(studentId, at, input.confirmLost)
            em.flush()
            val event = AdmissionEnrolledEvt(meta(scope, input.commandId, item, at), studentId, previous, input.origin, registered != null)
            stageLog(event, previous, item.stage)
            outbox.record(listOf(event))
            val registration = registered?.let {
                mapOf("studentId" to it.studentId.toString(), "version" to it.version.toString(), "status" to it.status,
                    "eventTypes" to it.eventTypes, "guardians" to it.guardians.map { contact ->
                        mapOf("contactId" to contact.contactId.toString(), "name" to contact.name,
                            "phone" to contact.phone, "relation" to contact.relation)
                    }, "duplicateLeftHint" to it.duplicateLeftHint?.let { hint ->
                        mapOf("studentId" to hint.studentId.toString(), "name" to hint.name, "birthDate" to hint.birthDate?.toString())
                    })
            }
            receipt(item, input.commandId) + mapOf("registration" to registration)
        }
    }

    private fun target(id: Long, scope: AdmissionCampus, lock: Boolean = false): AdmissionEntity {
        val query = em.createQuery("select a from AdmissionEntity a where a.id = :id and a.campusId = :campus", AdmissionEntity::class.java)
            .setParameter("id", id).setParameter("campus", scope.id)
        if (lock) query.lockMode = LockModeType.PESSIMISTIC_WRITE
        return query.resultList.singleOrNull() ?: throw BizException(ErrorCode.ADMISSION_NOT_FOUND)
    }

    private fun stageLog(event: AdmissionEvent, from: AdmissionStage?, to: AdmissionStage) {
        jdbc.update(
            """INSERT INTO t_admission_stage_log
                (event_id, admission_id, admission_version, from_stage, to_stage, operator_id, occurred_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)""",
            event.eventId.toString(), event.meta.admissionId, event.meta.version, from?.name, to.name,
            event.meta.operatorId, Timestamp.from(event.occurredAt),
        )
    }

    private fun newNote(
        scope: AdmissionCampus, item: AdmissionEntity, commandId: UUID, text: String, at: Instant, ordinal: Int = 0,
    ): AdmissionNoteAddedEvt {
        val note = AdmissionNoteEntity(nextId(scope, "admission-note"), item.id, scope.actorId, scope.actorName, at, admissionNote(text))
        em.persist(note)
        return AdmissionNoteAddedEvt(meta(scope, commandId, item, at).copy(version = 0, ordinal = ordinal), note.id, note.body)
    }

    private fun write(
        scope: AdmissionCampus, commandId: UUID, action: String, id: Long?, input: Any, run: (Instant) -> Map<String, Any?>,
    ): Any {
        if (commandId == UUID(0, 0)) invalidAdmission("commandId", "提交编号无效")
        val key = commandId.toString()
        val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
            .digest(json.writeValueAsBytes(listOf(action, scope.id, id, input))))
        jdbc.update(
            "INSERT INTO t_admission_command(command_id,operator_id,request_digest) VALUES (?,?,?) " +
                "ON DUPLICATE KEY UPDATE command_id=command_id", key, scope.actorId, digest,
        )
        val prior = jdbc.queryForMap(
            "SELECT operator_id, request_digest, result_json FROM t_admission_command WHERE command_id=? FOR UPDATE", key,
        )
        if ((prior.getValue("operator_id") as Number).toLong() != scope.actorId || prior["request_digest"] != digest) {
            throw BizException(ErrorCode.ADMISSION_COMMAND_REUSED)
        }
        if (prior["result_json"] == null) {
            val result = json.writeValueAsString(run(clock.instant()))
            jdbc.update("UPDATE t_admission_command SET result_json=? WHERE command_id=?", result, key)
        }
        return json.readTree(checkNotNull(jdbc.queryForObject(
            "SELECT result_json FROM t_admission_command WHERE command_id=?", String::class.java, key,
        )))
    }

    private fun nextId(scope: AdmissionCampus, type: String): Long {
        val name = "enrollment:$type:${scope.tenantId}"
        jdbc.update("INSERT INTO t_seq_counter(name,next_val) VALUES (?,1) ON DUPLICATE KEY UPDATE next_val=next_val", name)
        val next = checkNotNull(jdbc.queryForObject("SELECT next_val FROM t_seq_counter WHERE name=? FOR UPDATE", Long::class.javaObjectType, name))
        check(next in 1 until 100_000_000L) { "招生编号已用尽" }
        jdbc.update("UPDATE t_seq_counter SET next_val=? WHERE name=?", next + 1, name)
        return scope.tenantId * 100_000_000 + next
    }

    private fun checkVersion(expected: Long, current: Int) {
        if (expected != current.toLong()) throw BizException(ErrorCode.ADMISSION_VERSION_CONFLICT,
            data = mapOf("version" to current.toString()))
    }

    private fun scope(principal: AccountPrincipal, permission: String, campusId: Long? = null): AdmissionCampus {
        val result = access.resolve(principal)?.takeIf { campusId == null || campusId == it.id }
            ?: throw AccessDeniedException("无此校区招生权限")
        requirePermission(result, permission)
        return result
    }

    private fun requirePermission(campus: AdmissionCampus, permission: String) {
        if (permission !in campus.permissions) throw AccessDeniedException("无此招生操作权限")
    }

    private fun meta(scope: AdmissionCampus, cmd: UUID, item: AdmissionEntity, at: Instant) =
        AdmissionEventMeta(cmd, scope.tenantId, scope.id, item.id, scope.actorId, item.optVersion.toLong(), at)

    private fun candidate(item: AdmissionEntity, campus: AdmissionCampus, today: LocalDate) = mapOf(
        "id" to item.id.toString(), "version" to item.optVersion.toString(), "campusId" to campus.id.toString(),
        "campusName" to campus.name, "registeredOn" to item.registeredOn.toString(), "nickname" to item.profile().nickname,
        "currentAge" to item.profile().age(item.registeredOn, today), "stage" to item.stage,
    )

    private fun row(item: AdmissionEntity, campus: AdmissionCampus, today: LocalDate, latestNote: Instant?) =
        candidate(item, campus, today) + mapOf(
            "phone" to item.profile().phone, "studentId" to item.studentId?.toString(),
            "lastFollowedAt" to maxOf(latestNote ?: item.registeredAt, item.stageChangedAt).toString(),
        )

    private fun receipt(item: AdmissionEntity, commandId: UUID, noteId: Long? = null, noteVersion: Int? = null) = mapOf(
        "commandId" to commandId.toString(), "admissionId" to item.id.toString(), "version" to item.optVersion.toString(),
        "stage" to item.stage, "studentId" to item.studentId?.toString(), "noteId" to noteId?.toString(),
        "noteVersion" to noteVersion?.toString(),
    )

    companion object {
        private val initialStages = setOf(AdmissionStage.PHONE, AdmissionStage.VISIT, AdmissionStage.INTENT)
        private const val STUDENT_READ = "enroll:student:read"
        private const val STUDENT_MANAGE = "enroll:student:manage"
    }
}

class AdmissionAccess(
    private val staff: StaffDirectoryPort,
    private val roles: AttendanceRolePermissionsPort,
    private val campuses: AttendanceClazzQueryPort,
    private val structure: StructureQueryPort,
    private val zones: CampusTimeZoneQueryPort,
) {
    fun resolve(principal: AccountPrincipal): AdmissionCampus? {
        val tenant = TenantContext.current() ?: return null
        val employeeId = principal.employeeId ?: return null
        if (principal.tenantId != tenant) return null
        val employee = staff.recheckEmployee(principal.accountId, tenant, employeeId) ?: return null
        val granted = principal.templatePermissions?.let { roles.permissionsOf(employee.roleCodes, it) }
            ?: roles.permissionsOf(employee.roleCodes)
        val campusId = CampusContext.currentId() ?: employee.unitId
        if (!campuses.campusExists(campusId)) return null
        val name = structure.nodeName(campusId) ?: return null
        return AdmissionCampus(tenant, campusId, name, zones.zoneIdOf(campusId),
            employeeId, employee.displayName, granted.intersect(principal.authorities))
    }
}

data class AdmissionCampus(
    val tenantId: Long,
    val id: Long,
    val name: String,
    val zone: ZoneId,
    val actorId: Long,
    val actorName: String,
    val permissions: Set<String>,
) {
    fun today(clock: Clock): LocalDate = LocalDate.now(clock.withZone(zone))
}
