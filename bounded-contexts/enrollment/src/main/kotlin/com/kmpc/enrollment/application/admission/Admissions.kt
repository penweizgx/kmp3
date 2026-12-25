package com.kmpc.enrollment.application.admission

import com.kmpc.contracts.security.AccountPrincipal
import com.kmpc.enrollment.application.command.NewGuardianContact
import com.kmpc.enrollment.domain.admission.AdmissionOrigin
import com.kmpc.enrollment.domain.admission.AdmissionProfile
import com.kmpc.enrollment.domain.admission.AdmissionStage
import com.kmpc.enrollment.domain.admission.invalidAdmission
import java.time.LocalDate
import java.time.YearMonth
import java.util.UUID

const val ADMISSION_READ = "enroll:admission:read"
const val ADMISSION_MANAGE = "enroll:admission:manage"

data class AdmissionPage<T>(val items: List<T>, val page: Int, val size: Int, val total: Long) {
    val totalPages: Long get() = (total + size - 1) / size
}

data class AdmissionListFilter(val keyword: String?, val stage: AdmissionStage?, val ageYears: Int?)
enum class AdmissionMatchPurpose { REGISTER, STUDENT }

data class AdmissionProfileInput(
    val phone: String? = null,
    val ageYears: Int? = null,
    val ageMonths: Int? = null,
    val nickname: String? = null,
    val birthMonth: YearMonth? = null,
    val relation: String? = null,
    val area: String? = null,
) {
    fun toProfile() = AdmissionProfile(
        phone ?: invalidAdmission("phone", "请输入联系电话"),
        ageYears ?: invalidAdmission("ageYears", "请输入登记年龄"),
        ageMonths, nickname, birthMonth, relation, area,
    )
}

data class RegisterAdmission(
    val commandId: UUID,
    val campusId: Long,
    val profile: AdmissionProfileInput,
    val stage: AdmissionStage = AdmissionStage.PHONE,
    val firstNote: String? = null,
)
data class ReviseAdmission(val commandId: UUID, val expectedVersion: Long, val profile: AdmissionProfileInput)
data class ChangeAdmissionStage(val commandId: UUID, val expectedVersion: Long, val stage: AdmissionStage)
data class AddAdmissionNote(val commandId: UUID, val body: String)
data class ReviseAdmissionNote(val commandId: UUID, val expectedVersion: Long, val body: String)
data class EnrollAdmission(
    val commandId: UUID,
    val expectedVersion: Long,
    val origin: AdmissionOrigin,
    val confirmLost: Boolean = false,
    val existingStudentId: Long? = null,
    val newStudent: AdmissionStudentDraft? = null,
)
data class AdmissionStudentDraft(
    val name: String,
    val gender: String? = null,
    val birthDate: LocalDate? = null,
    val guardians: List<NewGuardianContact>? = null,
)

interface Admissions {
    fun campuses(principal: AccountPrincipal): List<Map<String, Any?>>
    fun list(principal: AccountPrincipal, campusId: Long, filter: AdmissionListFilter, page: Int, size: Int): AdmissionPage<Map<String, Any?>>
    fun detail(principal: AccountPrincipal, id: Long): Map<String, Any?>
    fun notes(principal: AccountPrincipal, id: Long, page: Int, size: Int): AdmissionPage<Map<String, Any?>>
    fun matches(principal: AccountPrincipal, purpose: AdmissionMatchPurpose, campusId: Long?, phone: List<String>, page: Int, size: Int): AdmissionPage<Map<String, Any?>>
    fun register(principal: AccountPrincipal, input: RegisterAdmission): Any
    fun revise(principal: AccountPrincipal, id: Long, input: ReviseAdmission): Any
    fun stage(principal: AccountPrincipal, id: Long, input: ChangeAdmissionStage): Any
    fun addNote(principal: AccountPrincipal, id: Long, input: AddAdmissionNote): Any
    fun reviseNote(principal: AccountPrincipal, id: Long, noteId: Long, input: ReviseAdmissionNote): Any
    fun enroll(principal: AccountPrincipal, id: Long, input: EnrollAdmission): Any
}
