package com.kmpc.contracts.port

import java.time.LocalDate

interface BillingAdmissionPort {
    fun candidates(campusId: Long, today: LocalDate, keyword: String?, page: Int, size: Int): BillingAdmissionPage
    fun find(campusId: Long, admissionId: Long, today: LocalDate, lock: Boolean = false): BillingAdmission?
    fun linkedAdmissionIds(campusId: Long, studentId: Long): List<Long>
}

data class BillingAdmissionPage(val items: List<BillingAdmission>, val total: Long)

data class BillingAdmission(
    val id: Long,
    val version: Long,
    val campusId: Long,
    val registeredOn: LocalDate,
    val nickname: String?,
    val phone: String,
    val ageYears: Int,
    val ageMonths: Int?,
    val ageBasis: String,
    val stage: String,
    val studentId: Long?,
)
