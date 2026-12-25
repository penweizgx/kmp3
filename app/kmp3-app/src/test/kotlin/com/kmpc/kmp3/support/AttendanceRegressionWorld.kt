package com.kmpc.kmp3.support

import com.kmpc.identityaccess.application.role.DefineRoleCmd
import com.kmpc.identityaccess.application.role.DefineRoleHandler
import com.kmpc.platform.persistence.tenant.TenantContext
import com.kmpc.platform.testing.MySqlTestSupport
import java.time.LocalDate
import java.time.YearMonth
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.assertTrue
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.MockMvc

/** 回归与显式验收种子共用同一世界；token 只留内存，公开描述不包含凭据。 */
class AttendanceRegressionWorld(
    mockMvc: MockMvc,
    private val dataSource: DataSource,
    private val defineRoles: DefineRoleHandler,
) {
    data class Actor(val phone: String, val accountId: Long, val employeeId: Long, val token: String, val roleCode: String, val clazzId: Long)
    val base = AttendanceHttpWorld(mockMvc, dataSource)
    val actors = linkedMapOf<String, Actor>()
    val batchStudents = linkedMapOf<String, Long>()
    var baselinePresentId: Long = 0
        private set
    var baselineSignInId: Long = 0
        private set
    var baselineSupplementId: Long = 0
        private set
    var otherClazzId: Long = 0
        private set
    var foreignStudentId: Long = 0
        private set
    var transferStudentId: Long = 0
        private set
    lateinit var transferDate: LocalDate
        private set
    lateinit var originalDate: LocalDate
        private set
    lateinit var emptyMonth: YearMonth
        private set
    /** 主班调班守卫：该生从 missingDate 入原班，当天应考勤且无事实，生效日为次日。 */
    var guardStudentId: Long = 0
        private set
    var guardMembershipId: Long = 0
        private set
    var guardTargetClazzId: Long = 0
        private set
    lateinit var guardMissingDate: LocalDate
        private set
    lateinit var guardEffectiveFrom: LocalDate
        private set
    /** 辅助班转班：主班在原班、辅助班在 [auxiliaryClazzId]，目标为 [auxiliaryTargetClazzId]。 */
    var auxiliaryStudentId: Long = 0
        private set
    var auxiliaryMembershipId: Long = 0
        private set
    var auxiliaryClazzId: Long = 0
        private set
    var auxiliaryTargetClazzId: Long = 0
        private set
    val historyStudentId get() = base.studentIds[1]
    val permissionsStudentId get() = base.studentIds[0]
    val revocationStudentId get() = base.studentIds[3]

    fun provision(password: String = AttendanceHttpWorld.TEST_PASSWORD): AttendanceRegressionWorld {
        val operator = uniquePhone()
        val admin = uniquePhone(excluding = setOf(operator))
        val noPermission = uniquePhone(excluding = setOf(operator, admin))
        base.provision("考勤专项回归 ${UUID.randomUUID().toString().take(8)}", "专项校区", "异校区", "原班",
            listOf("权限待签学生", "多页日志学生", "转入例外学生", "撤权待签学生"), operator, admin, noPermission, password = password)
        actors["admin"] = Actor(admin, base.getJson("/api/identity/me", base.campusAdminToken, base.tenantId).expectStatus(200)
            .jsonLong("$.data.accountId"), base.campusAdminEmployeeId, base.campusAdminToken, "tenant-admin", base.clazzId)
        otherClazzId = base.createClazz(base.campusId, base.termId, "新班")
        val foreignClazz = base.createClazz(base.campusId, base.termId, "无权班")
        foreignStudentId = createStudent("无权其他学生", foreignClazz)
        // baseline 三人各自独立，避免与权限/月场景的既有事实互相污染。
        baselinePresentId = createStudent(BASELINE_PRESENT_NAME)
        baselineSignInId = createStudent(BASELINE_SIGN_IN_NAME)
        baselineSupplementId = createStudent(BASELINE_SUPPLEMENT_NAME)
        base.change(baselinePresentId, "SIGN_IN", remark = "基线已到校").expectStatus(200)
        val common = setOf("attendance:scope:read", "attendance:day:read", "attendance:student:read", "attendance:audit:read", "attendance:clazz:maintain")
        actor("restrictedTeacher", base.clazzId, common + setOf("attendance:day:manage", "attendance:day:batch-manage"), password)
        actor("singleOnly", base.clazzId, common + "attendance:day:manage", password)
        actor("batchOnly", base.clazzId, common + "attendance:day:batch-manage", password)
        actor("revocationTeaching", base.clazzId, common + "attendance:day:manage", password, base.today.minusDays(10))
        actor("revocationPermission", base.clazzId, common + "attendance:day:manage", password)
        actor("transferTeacher", otherClazzId, common + "attendance:day:manage", password)
        // 出厂教师角色模板不可定制（90008），本世界的教师一律用自建角色，不改全局模板。
        // 四个批量场景各自一名独立学生，姓名互异且不与 baseline / 日志 / 月场景重叠。
        BATCH_NAMES.forEach { (group, name) -> batchStudents[group] = createStudent(name) }
        base.change(historyStudentId, "SIGN_IN", remark = "日志起点").expectStatus(200)
        repeat(24) { index -> base.change(historyStudentId, "CORRECT", expectedVersion = index.toLong(),
            remark = "日志${index + 1}", reason = "分页专项").expectStatus(200) }
        transferStudentId = base.studentIds[2]
        val previous = YearMonth.from(base.today).minusMonths(1)
        transferDate = previous.atDay(15)
        originalDate = previous.atDay(10)
        base.ensureAttendanceDay(base.campusId, originalDate)
        completeThrough(transferStudentId, previous.atDay(1), transferDate.minusDays(1))
        transfer(transferStudentId, otherClazzId, transferDate).expectStatus(200)
        // 合法空月：取该学生真实最早主班起始日所在月的前一月（必然早于任何入班日期），并补齐该月整月校历。
        emptyMonth = YearMonth.from(earliestMembershipStart(permissionsStudentId)).minusMonths(1)
        (1..emptyMonth.lengthOfMonth()).forEach { base.ensureAttendanceDay(base.campusId, emptyMonth.atDay(it)) }
        // 主班调班守卫：该生只缺 missingDate 一天（当天应考勤、无事实），生效日为次日且不晚于夹具日期。
        guardMissingDate = base.today.minusDays(1)
        base.ensureAttendanceDay(base.campusId, guardMissingDate)
        val guardRoster = base.roster(date = guardMissingDate).expectStatus(200)
        assertTrue(guardRoster.jsonBoolean("$.data.calendarDay.attendanceDay"), "守卫缺失日必须是应考勤日：$guardMissingDate")
        guardEffectiveFrom = guardMissingDate.plusDays(1)
        guardTargetClazzId = base.createClazz(base.campusId, base.termId, "守卫新班")
        guardStudentId = createStudent(GUARD_NAME, from = guardMissingDate)
        guardMembershipId = openMembershipId(guardStudentId, base.clazzId, "PRIMARY")
        // 辅助班：主班在原班、辅助关系在独立班；主班历史欠事实，用于证明辅助调班不触发主班守卫。
        auxiliaryClazzId = base.createClazz(base.campusId, base.termId, "辅助班")
        auxiliaryTargetClazzId = base.createClazz(base.campusId, base.termId, "辅助新班")
        auxiliaryStudentId = createStudent(AUXILIARY_NAME)
        base.change(auxiliaryStudentId, "SIGN_IN", remark = "辅助班基线").expectStatus(200)
        auxiliaryMembershipId = assignMembership(auxiliaryStudentId, auxiliaryClazzId, "AUXILIARY", base.today.minusDays(30))
        return this
    }

    fun createStudent(name: String, clazz: Long = base.clazzId, from: LocalDate = base.today.minusDays(MEMBERSHIP_LEAD_DAYS)): Long {
        val student = base.createStudent(name, uniquePhone())
        base.assignPrimaryMembership(student, clazz, from)
        return student
    }

    /** 该学生真实最早主班起始日（直接取库，避免用不相干常量推导）。 */
    fun earliestMembershipStart(studentId: Long): LocalDate = MySqlTestSupport.queryStrings(dataSource,
        "select min(valid_from) from t_clazz_membership_${base.tenantId} where student_id=$studentId and membership_type='PRIMARY'")
        .firstOrNull()?.let(LocalDate::parse) ?: error("学生 $studentId 没有主班归属")

    /** 走真实入班命令新增一条归属（主/辅），返回 membershipId。 */
    fun assignMembership(student: Long, clazz: Long, type: String, from: LocalDate): Long =
        base.postJson("/api/enrollment/clazz-memberships", json(
            "studentId" to student, "clazzId" to clazz, "membershipType" to type,
            "validFrom" to from.toString(), "commandId" to UUID.randomUUID().toString(),
        ), base.operatorToken, base.tenantId).expectStatus(200).jsonLong("$.data.membershipId")

    private fun openMembershipId(student: Long, clazz: Long, type: String): Long = MySqlTestSupport.queryStrings(dataSource,
        "select id from t_clazz_membership_${base.tenantId} where student_id=$student and clazz_id=$clazz" +
            " and membership_type='$type' and valid_to is null order by id desc limit 1").single().toLong()

    /** 真实转班命令，返回原始响应（调用方断言 2xx / 60001 等）。 */
    fun transferRequest(student: Long, membershipId: Long, fromClazzId: Long, toClazzId: Long, from: LocalDate): MockHttpServletResponse =
        base.postJson("/api/enrollment/clazz-memberships/$membershipId/transfer", json(
            "studentId" to student, "fromClazzId" to fromClazzId, "toClazzId" to toClazzId,
            "effectiveFrom" to from.toString(), "reason" to "主辅班调班验证", "commandId" to UUID.randomUUID().toString(),
        ), base.operatorToken, base.tenantId)

    /** 学生全部归属（含已闭合）按 id 升序，用于核对有效区间未变。 */
    fun membershipRows(student: Long): List<Map<String, String>> = MySqlTestSupport.queryStrings(dataSource,
        "select concat_ws('|', id, clazz_id, membership_type, valid_from, ifnull(valid_to, 'NULL'))" +
            " from t_clazz_membership_${base.tenantId} where student_id=$student order by id").map { row ->
        row.split('|').let { listOf("id", "clazzId", "type", "validFrom", "validTo").zip(it).toMap() }
    }

    fun transfer(student: Long, target: Long, from: LocalDate, type: String = "PRIMARY"): MockHttpServletResponse {
        val source = MySqlTestSupport.queryStrings(dataSource,
            "select concat(id,'|',clazz_id) from t_clazz_membership_${base.tenantId}" +
                " where student_id=$student and membership_type='$type' and valid_to is null order by id limit 1").single().split('|')
        return base.postJson("/api/enrollment/clazz-memberships/${source[0]}/transfer", json(
            "studentId" to student, "fromClazzId" to source[1].toLong(), "toClazzId" to target,
            "effectiveFrom" to from.toString(), "reason" to "专项真实调班", "commandId" to UUID.randomUUID().toString(),
        ), base.operatorToken, base.tenantId)
    }

    fun completeThrough(student: Long, from: LocalDate, to: LocalDate) {
        if (from > to) return
        from.datesUntil(to.plusDays(1)).forEach { day ->
            val response = base.roster(date = day).expectStatus(200)
            if (!response.jsonBoolean("$.data.calendarDay.attendanceDay")) return@forEach
            @Suppress("UNCHECKED_CAST")
            val item = (response.jsonList("$.data.items") as List<Map<String, Any?>>).singleOrNull { it["studentId"].toString() == student.toString() } ?: return@forEach
            if (item["status"] in setOf("PRESENT", "ON_LEAVE")) return@forEach
            val recognition = item["recognition"] as? Map<*, *>
            base.change(student, if (day == base.today) "SIGN_IN" else "SUPPLEMENT",
                expectedVersion = recognition?.get("version")?.toString()?.toLong(), reason = if (day == base.today) null else "调班前补齐",
                date = day).expectStatus(200)
        }
    }

    fun revoke(name: String) = hook(name, true)
    fun restore(name: String) = hook(name, false)

    private fun hook(name: String, revoke: Boolean): MockHttpServletResponse {
        val spec = hookSpec(name, revoke)
        return base.postJson(spec["path"] as String, json(spec["body"] as Map<String, Any?>), base.operatorToken, base.tenantId)
    }

    private fun hookSpec(name: String, revoke: Boolean): Map<String, Any> {
        val actor = actors.getValue(name)
        return if (name == "revocationTeaching") mapOf(
            "path" to "/api/staffing/employees/${actor.employeeId}/teachings${if (revoke) "/release" else ""}",
            "body" to if (revoke) mapOf("clazzId" to actor.clazzId.toString(), "type" to "LIFE_TEACHER", "releasedEndDate" to base.today.toString())
                else mapOf("clazzId" to actor.clazzId.toString(), "type" to "LIFE_TEACHER", "fromDate" to base.today.toString()),
        ) else mapOf("path" to "/api/staffing/employees/${actor.employeeId}/roles/${if (revoke) "revoke" else "grant"}",
            "body" to mapOf("roleCodes" to listOf(actor.roleCode)))
    }

    fun fixtureInfo(): Map<String, Any?> {
        fun student(id: Long, name: String) = mapOf("id" to id.toString(), "name" to name)
        val pendingStudent = student(permissionsStudentId, "权限待签学生")
        val todayMonth = YearMonth.from(base.today)
        val month = base.studentMonth(historyStudentId, todayMonth).expectStatus(200)
        val monthSummary = com.jayway.jsonpath.JsonPath.read<Any>(month.contentAsString, "$.data.summary")
        return linkedMapOf(
            "tenantId" to base.tenantId.toString(), "campusId" to base.campusId.toString(),
            "clazzId" to base.clazzId.toString(), "date" to base.today.toString(),
            "actors" to actors.mapValues { (_, actor) -> mapOf("phone" to actor.phone, "passwordEnv" to "ATTENDANCE_ACCEPTANCE_PASSWORD",
                "employeeId" to actor.employeeId.toString(), "clazzIds" to listOf(actor.clazzId.toString())) },
            "scenarios" to linkedMapOf(
                "baseline" to linkedMapOf(
                    "present" to student(baselinePresentId, BASELINE_PRESENT_NAME),
                    "signIn" to student(baselineSignInId, BASELINE_SIGN_IN_NAME),
                    "supplement" to student(baselineSupplementId, BASELINE_SUPPLEMENT_NAME),
                    "pastDate" to base.pastAttendanceDay.toString(),
                    "otherCampusId" to base.otherCampusId.toString(),
                ),
                "permissions" to linkedMapOf(
                    "pending" to pendingStudent,
                    "teacherClazzIds" to listOf(base.clazzId.toString()),
                ),
                "batch" to linkedMapOf(
                    "success" to student(batchStudents.getValue("success"), BATCH_NAMES.getValue("success")),
                    "conflict" to student(batchStudents.getValue("conflict"), BATCH_NAMES.getValue("conflict")),
                    "retry503" to student(batchStudents.getValue("retry503"), BATCH_NAMES.getValue("retry503")),
                    "retryUnknown" to student(batchStudents.getValue("retryUnknown"), BATCH_NAMES.getValue("retryUnknown")),
                ),
                "history" to linkedMapOf(
                    "student" to student(historyStudentId, "多页日志学生"), "date" to base.today.toString(), "minimumCount" to 25,
                ),
                "month" to linkedMapOf(
                    "student" to student(historyStudentId, "多页日志学生"), "month" to todayMonth.toString(),
                    "expectedSummary" to monthSummary,
                    "emptyMonth" to linkedMapOf("student" to pendingStudent, "month" to emptyMonth.toString()),
                ),
                "revocation" to linkedMapOf(
                    "teaching" to revocationScenario("revocationTeaching"),
                    "permission" to revocationScenario("revocationPermission"),
                ),
                "transfer" to linkedMapOf(
                    "student" to student(transferStudentId, "转入例外学生"), "formerClazzId" to base.clazzId.toString(),
                    "targetClazzId" to otherClazzId.toString(), "originalDate" to originalDate.toString(),
                    "otherStudentId" to permissionsStudentId.toString(),
                    "guard" to linkedMapOf(
                        "student" to student(guardStudentId, GUARD_NAME),
                        "membershipId" to guardMembershipId.toString(),
                        "sourceClazzId" to base.clazzId.toString(),
                        "targetClazzId" to guardTargetClazzId.toString(),
                        "missingDate" to guardMissingDate.toString(),
                        "effectiveFrom" to guardEffectiveFrom.toString(),
                    ),
                ),
                "cold-start" to linkedMapOf("student" to student(historyStudentId, "多页日志学生"), "iterations" to 2),
            ),
        )
    }

    private fun revocationScenario(name: String) = mapOf(
        "student" to mapOf("id" to revocationStudentId.toString(), "name" to "撤权待签学生"),
        "apply" to hookSpec(name, true), "restore" to hookSpec(name, false),
    )

    fun cleanup() = base.cleanup()

    companion object {
        /** 学生入班回填天数（与 `AttendanceHttpWorld.createStudent` 默认一致）。 */
        const val MEMBERSHIP_LEAD_DAYS = 60L
        const val BASELINE_PRESENT_NAME = "林知夏"
        const val BASELINE_SIGN_IN_NAME = "何书言"
        const val BASELINE_SUPPLEMENT_NAME = "苏念安"
        val BATCH_NAMES = linkedMapOf(
            "success" to "周允", "conflict" to "吴桐", "retry503" to "郑航", "retryUnknown" to "孙越",
        )
        const val GUARD_NAME = "守卫缺勤学生"
        const val AUXILIARY_NAME = "辅助班学生"
    }

    private fun actor(name: String, clazz: Long, permissions: Set<String>, password: String, from: LocalDate = base.today.minusDays(MEMBERSHIP_LEAD_DAYS)) {
        val phone = uniquePhone()
        val account = base.register(phone, password)
        val employee = base.createEmployee(name, phone, base.campusId)
        base.linkEmployeeAccount(employee, account)
        val role = "acceptance-${name.replace(Regex("([a-z])([A-Z])"), "$1-$2").lowercase()}"
        TenantContext.runWith(base.tenantId) { defineRoles.handle(DefineRoleCmd(name, role, permissions)) }
        base.grantRole(employee, role)
        // 使用 LIFE_TEACHER（只读出厂模板）建立班级任教范围，避免 tpl.teacher 自带的考勤写权限覆盖自建角色的单/批权限拆分与撤码验证
        base.postJson("/api/staffing/employees/$employee/teachings", json("clazzId" to clazz.toString(), "type" to "LIFE_TEACHER", "fromDate" to from.toString()),
            base.operatorToken, base.tenantId).expectStatus(200)
        actors[name] = Actor(phone, account, employee, base.login(phone, password), role, clazz)
    }

    private fun uniquePhone(excluding: Set<String> = emptySet()): String {
        repeat(10_000) {
            val phone = AttendanceHttpWorld.nextPhone()
            if (phone in excluding) return@repeat
            val exists = dataSource.connection.use { connection -> connection.prepareStatement("select 1 from p_account where phone=?").use {
                it.setString(1, phone); it.executeQuery().use { result -> result.next() }
            } }
            if (!exists) return phone
        }
        error("测试手机号保留段已无可用编号")
    }
}
