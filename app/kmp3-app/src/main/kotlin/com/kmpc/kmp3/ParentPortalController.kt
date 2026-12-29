package com.kmpc.kmp3

import com.kmpc.attendance.application.port.AttendanceStorage
import com.kmpc.attendance.domain.recognition.DayAttendanceResult
import com.kmpc.contracts.port.CalendarQueryPort
import com.kmpc.contracts.port.CampusTimeZoneQueryPort
import com.kmpc.contracts.port.ClazzQueryPort
import com.kmpc.contracts.port.ParentBillingSummaryPort
import com.kmpc.contracts.port.ParentBillingSummaryView
import com.kmpc.contracts.response.ApiResponse
import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.contracts.security.AccountPrincipal
import com.kmpc.enrollment.application.query.StudentStudyTimelineQueryService
import com.kmpc.enrollment.domain.membership.MembershipType
import com.kmpc.enrollment.domain.port.BusinessClock
import com.kmpc.enrollment.domain.port.ClazzMembershipRepository
import com.kmpc.enrollment.domain.port.GuardianContactRepository
import com.kmpc.enrollment.domain.port.StudentRepository
import com.kmpc.enrollment.domain.student.StudentStatus
import com.kmpc.orgstructure.application.query.CampusConfigQueryService
import com.kmpc.orgstructure.domain.orgnode.CampusConfigRegistry
import com.kmpc.orgstructure.domain.orgnode.CampusListReader
import com.kmpc.platform.persistence.tenant.TenantContext
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.DateTimeParseException

data class ParentFeatureToggles(
    val studentProfile: Boolean,
    val attendance: Boolean,
    val billing: Boolean,
)

data class ParentChildItem(
    val studentId: Long,
    val studentName: String,
    val studentStatus: StudentStatus,
    val campusId: Long?,
    val campusName: String?,
    val primaryClazzId: Long?,
    val primaryClazzDisplayName: String?,
    val relation: String?,
    val features: ParentFeatureToggles,
)

data class ParentChildrenResponse(
    val asOfDate: LocalDate,
    val items: List<ParentChildItem>,
)

data class ParentClazzRef(
    val clazzId: Long,
    val displayName: String,
)

data class ParentCurrentClazzes(
    val primary: ParentClazzRef?,
    val auxiliaries: List<ParentClazzRef>,
)

data class ParentTimelineItem(
    val termId: Long?,
    val termName: String?,
    val clazzId: Long,
    val clazzDisplayName: String,
    val membershipType: MembershipType,
)

data class ParentGuardianView(
    val contactId: Long,
    val name: String?,
    val relation: String?,
    val maskedPhone: String,
    val isSelf: Boolean,
)

data class ParentStudentProfileResponse(
    val studentId: Long,
    val name: String,
    val gender: String?,
    val birthDate: LocalDate?,
    val status: StudentStatus,
    val campusId: Long?,
    val campusName: String?,
    val currentClazzes: ParentCurrentClazzes,
    val studyTimeline: List<ParentTimelineItem>,
    val guardians: List<ParentGuardianView>,
)

data class ParentAttendanceDayItem(
    val date: LocalDate,
    val calendarDayType: String,
    val status: String,
    val recognizedAt: Instant?,
)

data class ParentAttendanceSummary(
    val attendanceDays: Int,
    val presentDays: Int,
    val leaveDays: Int,
    val unmarkedDays: Int,
)

data class ParentAttendanceMonthResponse(
    val studentId: Long,
    val campusId: Long,
    val month: String,
    val today: LocalDate,
    val todayDetail: ParentAttendanceDayItem?,
    val summary: ParentAttendanceSummary,
    val days: List<ParentAttendanceDayItem>,
)

/**
 * 家长端只读门户服务（M3~M6）：严格隔离为当前登录手机号关联的学生，并实时校验所属校区功能开关。
 */
@Service
@Transactional("tenantTransactionManager", readOnly = true)
open class ParentPortalService(
    @Qualifier("tenantJdbcTemplate") private val tenantJdbc: JdbcTemplate,
    private val students: StudentRepository,
    private val memberships: ClazzMembershipRepository,
    private val guardians: GuardianContactRepository,
    private val clazzes: ClazzQueryPort,
    private val studyTimelines: StudentStudyTimelineQueryService,
    private val campusConfigs: CampusConfigQueryService,
    private val campusList: CampusListReader,
    private val calendars: CalendarQueryPort,
    private val campusTimeZones: CampusTimeZoneQueryPort,
    private val attendanceStorage: AttendanceStorage,
    private val billingSummaryProvider: ObjectProvider<ParentBillingSummaryPort>,
    private val businessClock: BusinessClock,
    private val clock: Clock,
) {

    open fun children(principal: AccountPrincipal): ParentChildrenResponse {
        val (tenantId, phone) = requireParentContext(principal)
        val today = businessClock.today()

        val contactRows = tenantJdbc.query(
            """
            SELECT student_id, relation
            FROM t_guardian_contact
            WHERE tenant_id = ? AND phone = ? AND opt_deleted = 0
            ORDER BY student_id ASC, id ASC
            """.trimIndent(),
            { rs, _ -> rs.getLong("student_id") to rs.getString("relation") },
            tenantId,
            phone,
        )
        if (contactRows.isEmpty()) {
            return ParentChildrenResponse(asOfDate = today, items = emptyList())
        }

        val relationByStudent = LinkedHashMap<Long, String?>()
        contactRows.forEach { (sid, rel) -> relationByStudent.putIfAbsent(sid, rel) }
        val studentIds = relationByStudent.keys.toList()
        val studentMap = students.findByIds(studentIds).associateBy { it.studentId }
        val campusNames = campusList.list(null, null).associate { it.campusId to it.name }
        val featureCache = mutableMapOf<Long, ParentFeatureToggles>()

        val items = studentIds.mapNotNull { sid ->
            val student = studentMap[sid] ?: return@mapNotNull null
            val currentClazzes = resolveCurrentClazzes(sid, today)
            val campusId = resolveStudentCampusId(tenantId, sid, currentClazzes.primary?.clazzId)
            val features = campusId?.let { cid -> featureCache.getOrPut(cid) { loadFeatures(cid) } }
                ?: ParentFeatureToggles(false, false, false)
            ParentChildItem(
                studentId = student.studentId,
                studentName = student.name,
                studentStatus = student.status,
                campusId = campusId,
                campusName = campusId?.let { campusNames[it] },
                primaryClazzId = currentClazzes.primary?.clazzId,
                primaryClazzDisplayName = currentClazzes.primary?.displayName,
                relation = relationByStudent[sid],
                features = features,
            )
        }.sortedWith(compareBy<ParentChildItem> { if (it.studentStatus == StudentStatus.ACTIVE) 0 else 1 }.thenBy { it.studentId })

        return ParentChildrenResponse(asOfDate = today, items = items)
    }

    open fun profile(principal: AccountPrincipal, studentId: Long): ParentStudentProfileResponse {
        val (tenantId, phone) = requireParentContext(principal)
        requireOwnStudent(tenantId, phone, studentId)
        val student = students.findById(studentId) ?: throw BizException(ErrorCode.ACCESS_DENIED)
        val today = businessClock.today()
        val currentClazzes = resolveCurrentClazzes(studentId, today)
        val campusId = resolveStudentCampusId(tenantId, studentId, currentClazzes.primary?.clazzId)
            ?: throw BizException(ErrorCode.CAPABILITY_NOT_OPEN, "本校区暂未开放该功能")
        requireFeatureEnabled(campusId, CampusConfigRegistry.PARENT_STUDENT_PROFILE_ENABLED_KEY)

        val campusName = campusList.list(null, null).firstOrNull { it.campusId == campusId }?.name
        val timeline = studyTimelines.timeline(
            studentId = studentId,
            from = null,
            to = null,
            membershipType = null,
            asOfDate = today,
        ).items.map { item ->
            ParentTimelineItem(
                termId = item.termId,
                termName = item.termName,
                clazzId = item.clazzId,
                clazzDisplayName = item.derivedDisplayName,
                membershipType = item.membershipType,
            )
        }
        val contacts = guardians.findActiveByStudent(studentId).map { c ->
            ParentGuardianView(
                contactId = c.contactId,
                name = c.name,
                relation = c.relation,
                maskedPhone = maskPhone(c.phone),
                isSelf = c.phone == phone,
            )
        }

        return ParentStudentProfileResponse(
            studentId = student.studentId,
            name = student.name,
            gender = student.gender,
            birthDate = student.birthDate,
            status = student.status,
            campusId = campusId,
            campusName = campusName,
            currentClazzes = currentClazzes,
            studyTimeline = timeline,
            guardians = contacts,
        )
    }

    open fun attendanceMonth(
        principal: AccountPrincipal,
        studentId: Long,
        monthRaw: String,
    ): ParentAttendanceMonthResponse {
        val month = try {
            YearMonth.parse(monthRaw)
        } catch (_: DateTimeParseException) {
            throw BizException(ErrorCode.PARAM_INVALID, "月份格式必须为 YYYY-MM")
        }
        val (tenantId, phone) = requireParentContext(principal)
        requireOwnStudent(tenantId, phone, studentId)
        val todayBiz = businessClock.today()
        val currentClazzes = resolveCurrentClazzes(studentId, todayBiz)
        val campusId = resolveStudentCampusId(tenantId, studentId, currentClazzes.primary?.clazzId)
            ?: throw BizException(ErrorCode.CAPABILITY_NOT_OPEN, "本校区暂未开放该功能")
        requireFeatureEnabled(campusId, CampusConfigRegistry.PARENT_ATTENDANCE_ENABLED_KEY)

        val campusToday = LocalDate.now(clock.withZone(campusTimeZones.zoneIdOf(campusId)))
        val calDays = calendars.monthView(campusId, month)
        if (calDays.size != month.lengthOfMonth()) {
            throw BizException(ErrorCode.ATTENDANCE_SOURCE_UNAVAILABLE)
        }
        val factsByDate = attendanceStorage.days(campusId, listOf(studentId), month.atDay(1), month.atEndOfMonth())
            .associateBy { it.attendance.key.date }

        val days = calDays.sortedBy { it.date }.map { cal ->
            val stored = factsByDate[cal.date]
            val isAttendanceDay = cal.type.isAttendanceDay()
            val dayType = if (isAttendanceDay) "ATTENDANCE_DAY" else "NON_ATTENDANCE_DAY"
            val status = when {
                !isAttendanceDay -> "NOT_REQUIRED"
                cal.date.isAfter(campusToday) -> "FUTURE"
                stored?.attendance?.current?.result == DayAttendanceResult.PRESENT -> "PRESENT"
                stored?.attendance?.current?.result == DayAttendanceResult.ON_LEAVE -> "ON_LEAVE"
                else -> "UNMARKED"
            }
            ParentAttendanceDayItem(
                date = cal.date,
                calendarDayType = dayType,
                status = status,
                recognizedAt = if (status == "PRESENT") stored?.occurredAt else null,
            )
        }

        val expected = days.count { it.calendarDayType == "ATTENDANCE_DAY" && !it.date.isAfter(campusToday) }
        val present = days.count { it.status == "PRESENT" }
        val leave = days.count { it.status == "ON_LEAVE" }
        val unmarked = days.count { it.status == "UNMARKED" }

        return ParentAttendanceMonthResponse(
            studentId = studentId,
            campusId = campusId,
            month = month.toString(),
            today = campusToday,
            todayDetail = days.firstOrNull { it.date == campusToday },
            summary = ParentAttendanceSummary(
                attendanceDays = expected,
                presentDays = present,
                leaveDays = leave,
                unmarkedDays = unmarked,
            ),
            days = days,
        )
    }

    open fun billingSummary(principal: AccountPrincipal, studentId: Long): ParentBillingSummaryView {
        val (tenantId, phone) = requireParentContext(principal)
        requireOwnStudent(tenantId, phone, studentId)
        val todayBiz = businessClock.today()
        val currentClazzes = resolveCurrentClazzes(studentId, todayBiz)
        val campusId = resolveStudentCampusId(tenantId, studentId, currentClazzes.primary?.clazzId)
            ?: throw BizException(ErrorCode.CAPABILITY_NOT_OPEN, "本校区暂未开放该功能")
        requireFeatureEnabled(campusId, CampusConfigRegistry.PARENT_BILLING_ENABLED_KEY)

        val campusToday = LocalDate.now(clock.withZone(campusTimeZones.zoneIdOf(campusId)))
        val port = billingSummaryProvider.ifAvailable
            ?: throw BizException(ErrorCode.CAPABILITY_NOT_OPEN, "当前环境暂未启用收费模块")
        return port.summaryOf(campusId, studentId, campusToday)
    }

    private fun requireParentContext(principal: AccountPrincipal): Pair<Long, String> {
        val tenantId = TenantContext.current() ?: throw BizException(ErrorCode.TENANT_CONTEXT_MISSING)
        if (principal.tenantId != tenantId || !principal.hasParentIdentity()) {
            throw BizException(ErrorCode.ACCESS_DENIED)
        }
        val phone = principal.phone?.takeIf { it.isNotBlank() } ?: throw BizException(ErrorCode.ACCESS_DENIED)
        return tenantId to phone
    }

    private fun requireOwnStudent(tenantId: Long, phone: String, studentId: Long) {
        val count = tenantJdbc.queryForObject(
            "SELECT COUNT(*) FROM t_guardian_contact WHERE tenant_id = ? AND student_id = ? AND phone = ? AND opt_deleted = 0",
            Long::class.javaObjectType,
            tenantId,
            studentId,
            phone,
        ) ?: 0L
        if (count <= 0L) throw BizException(ErrorCode.ACCESS_DENIED)
    }

    private fun loadFeatures(campusId: Long): ParentFeatureToggles {
        val values = runCatching { campusConfigs.get(campusId).values }.getOrDefault(emptyMap())
        return ParentFeatureToggles(
            studentProfile = values[CampusConfigRegistry.PARENT_STUDENT_PROFILE_ENABLED_KEY] == true,
            attendance = values[CampusConfigRegistry.PARENT_ATTENDANCE_ENABLED_KEY] == true,
            billing = values[CampusConfigRegistry.PARENT_BILLING_ENABLED_KEY] == true,
        )
    }

    private fun requireFeatureEnabled(campusId: Long, key: String) {
        val values = runCatching { campusConfigs.get(campusId).values }.getOrDefault(emptyMap())
        if (values[key] != true) {
            throw BizException(ErrorCode.CAPABILITY_NOT_OPEN, "本校区暂未开放该功能")
        }
    }

    private fun resolveStudentCampusId(tenantId: Long, studentId: Long, primaryClazzId: Long?): Long? {
        val fromStudent = tenantJdbc.query(
            "SELECT campus_id FROM t_student WHERE tenant_id = ? AND id = ? AND opt_deleted = 0",
            { rs, _ -> rs.getObject("campus_id")?.let { (it as Number).toLong() } },
            tenantId,
            studentId,
        ).firstOrNull()
        if (fromStudent != null) return fromStudent
        return primaryClazzId?.let { clazzes.campusOf(it) }
    }

    private fun resolveCurrentClazzes(studentId: Long, asOfDate: LocalDate): ParentCurrentClazzes {
        val activeRows = memberships.findHistory(studentId, null, null, null).filter { row ->
            !row.validFrom.isAfter(asOfDate) && (row.validTo == null || !row.validTo!!.isBefore(asOfDate))
        }
        if (activeRows.isEmpty()) return ParentCurrentClazzes(primary = null, auxiliaries = emptyList())
        val briefById = clazzes.clazzBriefs(activeRows.map { it.clazzId }.distinct()).associateBy { it.clazzId }
        val primaries = activeRows.filter { it.membershipType == MembershipType.PRIMARY }
        val primary = if (primaries.size == 1) {
            val cid = primaries.single().clazzId
            briefById[cid]?.let { ParentClazzRef(cid, it.displayName) }
        } else {
            null
        }
        val aux = activeRows.filter { it.membershipType == MembershipType.AUXILIARY }
            .mapNotNull { row -> briefById[row.clazzId]?.let { ParentClazzRef(row.clazzId, it.displayName) } }
        return ParentCurrentClazzes(primary = primary, auxiliaries = aux)
    }

    private fun maskPhone(phone: String): String =
        if (phone.length >= 7) phone.take(3) + "****" + phone.takeLast(4) else "****"
}

@RestController
@RequestMapping("/api/parent")
open class ParentPortalController(
    private val portal: ParentPortalService,
) {

    @GetMapping("/children")
    open fun children(@AuthenticationPrincipal principal: AccountPrincipal): ApiResponse<ParentChildrenResponse> =
        ApiResponse.ok(portal.children(principal))

    @GetMapping("/children/{studentId}/profile")
    open fun profile(
        @AuthenticationPrincipal principal: AccountPrincipal,
        @PathVariable studentId: Long,
    ): ApiResponse<ParentStudentProfileResponse> =
        ApiResponse.ok(portal.profile(principal, studentId))

    @GetMapping("/children/{studentId}/attendance/months/{month}")
    open fun attendanceMonth(
        @AuthenticationPrincipal principal: AccountPrincipal,
        @PathVariable studentId: Long,
        @PathVariable month: String,
    ): ApiResponse<ParentAttendanceMonthResponse> =
        ApiResponse.ok(portal.attendanceMonth(principal, studentId, month))

    @GetMapping("/children/{studentId}/billing-summary")
    open fun billingSummary(
        @AuthenticationPrincipal principal: AccountPrincipal,
        @PathVariable studentId: Long,
    ): ApiResponse<ParentBillingSummaryView> =
        ApiResponse.ok(portal.billingSummary(principal, studentId))
}
