package com.kmpc.dictionary

import com.kmpc.attendance.application.query.AttendanceDayStatus
import com.kmpc.attendance.domain.leave.EffectiveLeaveStatus
import com.kmpc.attendance.domain.leave.LeaveApplicationStatus
import com.kmpc.attendance.domain.leave.LeaveSourceType
import com.kmpc.attendance.domain.leave.LeaveType
import com.kmpc.contracts.vo.ClazzStatus
import com.kmpc.contracts.vo.ClazzType
import com.kmpc.contracts.vo.OrgNodeType
import com.kmpc.contracts.vo.SchoolStage
import com.kmpc.contracts.vo.TeachingType
import com.kmpc.contracts.vo.TenantStatus
import com.kmpc.enrollment.domain.admission.AdmissionAgeBasis
import com.kmpc.enrollment.domain.admission.AdmissionOrigin
import com.kmpc.enrollment.domain.admission.AdmissionStage
import com.kmpc.enrollment.domain.membership.MembershipType
import com.kmpc.enrollment.domain.student.StudentStatus
import com.kmpc.orgstructure.domain.calendar.v2.CalendarDateType
import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarYearState
import com.kmpc.orgstructure.domain.clazz.AcademicTermTimeStatus
import com.kmpc.orgstructure.domain.clazz.AcademicTermType
import com.kmpc.orgstructure.domain.clazz.ClazzTimeStatus
import com.kmpc.staffing.domain.employee.EmployeeStatus
import com.kmpc.staffing.domain.employee.Gender
import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertTrue

/**
 * 系统字典种子一致性守卫：
 * 校验 `db/platform/V002__dictionary.sql` 覆盖了所有已登记后端枚举的全部枚举值与 zh-CN/en-US/ja-JP 三语翻译，
 * 防止后续代码新增枚举项时漏配数据字典。
 */
class DictionarySeedConsistencyTest {

    private val registeredSystemEnums: Map<String, List<String>> = linkedMapOf(
        "gender" to Gender.entries.map { it.name },
        "employee_status" to EmployeeStatus.entries.map { it.name },
        "teaching_type" to TeachingType.entries.map { it.name },
        "student_status" to StudentStatus.entries.map { it.name },
        "membership_type" to MembershipType.entries.map { it.name },
        "admission_stage" to AdmissionStage.entries.map { it.name },
        "admission_origin" to AdmissionOrigin.entries.map { it.name },
        "admission_age_basis" to AdmissionAgeBasis.entries.map { it.name },
        "org_node_type" to OrgNodeType.entries.map { it.name },
        "school_stage" to SchoolStage.entries.map { it.name },
        "clazz_status" to ClazzStatus.entries.map { it.name },
        "clazz_type" to ClazzType.entries.map { it.name },
        "clazz_time_status" to ClazzTimeStatus.entries.map { it.name },
        "academic_term_type" to AcademicTermType.entries.map { it.name },
        "academic_term_time_status" to AcademicTermTimeStatus.entries.map { it.name },
        "calendar_date_type" to CalendarDateType.entries.map { it.name },
        "calendar_year_state" to NationalCalendarYearState.entries.map { it.name },
        "attendance_day_status" to AttendanceDayStatus.entries.map { it.name },
        "leave_type" to LeaveType.entries.map { it.name },
        "leave_application_status" to LeaveApplicationStatus.entries.map { it.name },
        "effective_leave_status" to EffectiveLeaveStatus.entries.map { it.name },
        "leave_source_type" to LeaveSourceType.entries.map { it.name },
        "tenant_status" to TenantStatus.entries.map { it.name },
    )

    @Test
    fun `platform seed SQL covers every registered backend enum value and three locales`() {
        val sqlFile = findSeedFile()
        val sql = sqlFile.readText(Charsets.UTF_8)

        val itemPattern = Regex("""INSERT IGNORE INTO p_dict_item .*?VALUES \((\d+), '([^']+)', '([^']+)'""")
        val i18nPattern = Regex("""INSERT IGNORE INTO p_dict_item_i18n .*?VALUES \(\d+, (\d+), '([^']+)'""")

        val seededItems = linkedMapOf<Pair<String, String>, Long>()
        itemPattern.findAll(sql).forEach { m ->
            val id = m.groupValues[1].toLong()
            val dictCode = m.groupValues[2]
            val itemCode = m.groupValues[3]
            seededItems[dictCode to itemCode] = id
        }

        val seededLocalesByItemId = linkedMapOf<Long, MutableSet<String>>()
        i18nPattern.findAll(sql).forEach { m ->
            val itemId = m.groupValues[1].toLong()
            val locale = m.groupValues[2]
            seededLocalesByItemId.getOrPut(itemId) { mutableSetOf() }.add(locale)
        }

        val missing = mutableListOf<String>()
        val requiredLocales = setOf("zh-CN", "en-US", "ja-JP")
        registeredSystemEnums.forEach { (dictCode, enumValues) ->
            enumValues.forEach { itemCode ->
                val itemId = seededItems[dictCode to itemCode]
                if (itemId == null) {
                    missing += "缺少种子项：$dictCode/$itemCode"
                } else {
                    val locales = seededLocalesByItemId[itemId].orEmpty()
                    val missingLocales = requiredLocales - locales
                    if (missingLocales.isNotEmpty()) {
                        missing += "$dictCode/$itemCode 缺少翻译语种：$missingLocales"
                    }
                }
            }
        }

        assertTrue(
            missing.isEmpty(),
            "V002__dictionary.sql 与后端枚举不一致：\n${missing.joinToString("\n")}",
        )
    }

    private fun findSeedFile(): File {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null) {
            val candidate = File(dir, "app/kmp3-app/src/main/resources/db/platform/V002__dictionary.sql")
            if (candidate.isFile) return candidate
            dir = dir.parentFile
        }
        error("未找到 V002__dictionary.sql（起始目录：${System.getProperty("user.dir")}）")
    }
}
