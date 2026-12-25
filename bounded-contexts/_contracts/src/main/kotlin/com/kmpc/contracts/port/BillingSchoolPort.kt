package com.kmpc.contracts.port

import com.kmpc.contracts.security.AccountPrincipal
import com.kmpc.contracts.vo.ClazzBrief
import com.kmpc.contracts.vo.ClazzTermRef
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId

interface BillingSchoolPort {
    fun campuses(principal: AccountPrincipal, permission: String): List<BillingCampus>
    fun permits(principal: AccountPrincipal, permission: String, campusId: Long, clazzId: Long? = null): Boolean
    fun students(campusId: Long, clazzId: Long?, keyword: String?, departed: Boolean?): List<BillingStudent>
    fun student(campusId: Long, studentId: Long): BillingStudent?
    fun clazzes(campusId: Long): List<BillingClazz>
    fun terms(campusId: Long): List<BillingTerm>
    fun workingDays(campusId: Long, month: YearMonth): List<LocalDate>
    fun term(campusId: Long, clazzId: Long, termId: Long?, asOfDate: LocalDate): ClazzTermRef?
}

data class BillingCampus(val id: Long, val name: String, val timezone: ZoneId)
data class BillingClazz(val id: Long, val name: String)
data class BillingTerm(val id: Long, val name: String, val startDate: LocalDate, val endDate: LocalDate)

fun interface BillingTermQueryPort {
    fun availableTerms(campusId: Long): List<BillingTerm>
}

data class BillingStudent(
    val id: Long,
    val studentNo: String,
    val name: String,
    val clazzId: Long?,
    val clazzName: String?,
    val enrolledOn: LocalDate?,
    val departedOn: LocalDate?,
    val departed: Boolean = departedOn != null,
)

/** 收费只取得校区的主班归属史和财务办理所需的学籍字段。 */
fun interface BillingEnrollmentQueryPort {
    fun students(
        campusClazzes: List<ClazzBrief>,
        today: LocalDate,
        studentId: Long?,
        keyword: String?,
        departed: Boolean?,
    ): List<BillingStudent>
}

/** 校区当地日期仍在此任教的班主任范围。 */
fun interface BillingHeadTeacherQueryPort {
    fun clazzIds(employeeId: Long, date: LocalDate): Set<Long>
}
