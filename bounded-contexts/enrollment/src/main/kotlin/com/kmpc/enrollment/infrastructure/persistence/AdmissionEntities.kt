package com.kmpc.enrollment.infrastructure.persistence

import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.enrollment.domain.admission.AdmissionProfile
import com.kmpc.enrollment.domain.admission.AdmissionStage
import com.kmpc.enrollment.domain.admission.invalidAdmission
import com.kmpc.platform.persistence.jpa.OptAuditedEntity
import com.kmpc.platform.persistence.tenant.TenantTable
import com.kmpc.platform.persistence.tenant.TenantTableScope
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth

@Entity
@Table(name = "t_admission")
@TenantTable(TenantTableScope.TENANT)
class AdmissionEntity(
    id: Long,
    campusId: Long,
    registeredOn: LocalDate,
    registeredAt: Instant,
    registeredBy: Long,
    registeredByName: String,
    stage: AdmissionStage,
) : OptAuditedEntity() {
    @Id var id: Long = id
        private set
    @Column(name = "campus_id") var campusId: Long = campusId
        private set
    @Column(name = "registered_on") var registeredOn: LocalDate = registeredOn
        private set
    @Column(name = "registered_at") var registeredAt: Instant = registeredAt
        private set
    @Column(name = "registered_by") var registeredBy: Long = registeredBy
        private set
    @Column(name = "registered_by_name") var registeredByName: String = registeredByName
        private set
    @Enumerated(EnumType.STRING) @Column(name = "stage") var stage: AdmissionStage = stage
        private set

    @Column(name = "phone") private var phone: String = ""
    @Column(name = "phone_key") var phoneKey: String = ""
        private set
    @Column(name = "age_years") private var ageYears: Int = 0
    @Column(name = "age_months") private var ageMonths: Int? = null
    @Column(name = "age_base_month") private var ageBaseMonth: Int = 0
    @Column(name = "birth_month") private var birthMonth: String? = null
    @Column(name = "nickname") private var nickname: String? = null
    @Column(name = "relation") private var relation: String? = null
    @Column(name = "area") private var area: String? = null
    @Column(name = "student_id") var studentId: Long? = null
        private set
    @Column(name = "enrolled_at") var enrolledAt: Instant? = null
        private set
    @Column(name = "stage_changed_at") var stageChangedAt: Instant = registeredAt
        private set

    fun profile() = AdmissionProfile(phone, ageYears, ageMonths, nickname, birthMonth?.let(YearMonth::parse), relation, area)

    fun revise(profile: AdmissionProfile) {
        val valid = profile.validated(registeredOn)
        phone = valid.phone
        phoneKey = checkNotNull(AdmissionProfile.phoneKey(phone))
        ageYears = valid.ageYears
        ageMonths = valid.ageMonths
        ageBaseMonth = valid.ageBase(registeredOn)
        birthMonth = valid.birthMonth?.toString()
        nickname = valid.nickname
        relation = valid.relation
        area = valid.area
    }

    fun changeStage(target: AdmissionStage, at: Instant) {
        if (stage == AdmissionStage.ENROLLED || target == AdmissionStage.ENROLLED || target == stage) {
            invalidAdmission("stage", "此阶段不能直接切换")
        }
        stage = target
        stageChangedAt = at
    }

    fun checkEnrollment(confirmLost: Boolean) {
        if (studentId != null) throw BizException(ErrorCode.ADMISSION_ALREADY_LINKED)
        if (stage == AdmissionStage.LOST && !confirmLost) throw BizException(ErrorCode.ADMISSION_LOST_CONFIRM_REQUIRED)
    }

    fun enroll(student: Long, at: Instant, confirmLost: Boolean) {
        checkEnrollment(confirmLost)
        studentId = student
        stage = AdmissionStage.ENROLLED
        enrolledAt = at
        stageChangedAt = at
    }
}

@Entity
@Table(name = "t_admission_note")
@TenantTable(TenantTableScope.TENANT)
class AdmissionNoteEntity(
    id: Long,
    admissionId: Long,
    createdBy: Long,
    createdByName: String,
    createdAt: Instant,
    body: String,
) : OptAuditedEntity() {
    @Id var id: Long = id
        private set
    @Column(name = "admission_id") var admissionId: Long = admissionId
        private set
    @Column(name = "created_by") var createdBy: Long = createdBy
        private set
    @Column(name = "created_by_name") var createdByName: String = createdByName
        private set
    @Column(name = "created_at") var createdAt: Instant = createdAt
        private set
    @Column(name = "body") var body: String = body
        private set

    @Column(name = "edited_by") var editedBy: Long? = null
        private set
    @Column(name = "edited_by_name") var editedByName: String? = null
        private set
    @Column(name = "edited_at") var editedAt: Instant? = null
        private set

    fun revise(text: String, editorId: Long, editorName: String, at: Instant) {
        body = text
        editedBy = editorId
        editedByName = editorName
        editedAt = at
    }
}
