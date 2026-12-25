package com.kmpc.enrollment.domain.admission

import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import java.time.LocalDate
import java.time.YearMonth

enum class AdmissionStage { PHONE, VISIT, INTENT, LOST, ENROLLED }

enum class AdmissionOrigin { ADMISSION, STUDENT }

enum class AdmissionAgeBasis { BIRTH_MONTH, ESTIMATED_MONTH, ESTIMATED_YEAR }

data class AdmissionAge(val years: Int, val months: Int?, val basis: AdmissionAgeBasis)

data class AdmissionProfile(
    val phone: String,
    val ageYears: Int,
    val ageMonths: Int? = null,
    val nickname: String? = null,
    val birthMonth: YearMonth? = null,
    val relation: String? = null,
    val area: String? = null,
) {
    fun validated(registeredOn: LocalDate): AdmissionProfile {
        if (phone.trim().length > 32 || phoneKey(phone) == null) invalidAdmission("phone", "请输入有效联系电话")
        if (ageYears !in 0..MAX_YEARS) invalidAdmission("ageYears", "周岁须在 0 至 120 之间")
        if (ageMonths != null && ageMonths !in 0..11) invalidAdmission("ageMonths", "月数须在 0 至 11 之间")
        if (birthMonth != null && (birthMonth.year !in 1..9999 || birthMonth > YearMonth.from(registeredOn))) {
            invalidAdmission("birthMonth", "出生年月不能晚于登记月")
        }
        return copy(
            phone = phone.trim(),
            nickname = optionalText("nickname", nickname, 50),
            relation = optionalText("relation", relation, 30),
            area = optionalText("area", area, 100),
        )
    }

    fun ageBase(registeredOn: LocalDate): Int = birthMonth?.let(::monthIndex)
        ?: (monthIndex(YearMonth.from(registeredOn)) - ageYears * 12 - (ageMonths ?: 0))

    fun age(registeredOn: LocalDate, today: LocalDate): AdmissionAge {
        val elapsed = (monthIndex(YearMonth.from(today)) - ageBase(registeredOn)).coerceAtLeast(0)
        val basis = when {
            birthMonth != null -> AdmissionAgeBasis.BIRTH_MONTH
            ageMonths != null -> AdmissionAgeBasis.ESTIMATED_MONTH
            else -> AdmissionAgeBasis.ESTIMATED_YEAR
        }
        return AdmissionAge(elapsed / 12, (elapsed % 12).takeUnless { basis == AdmissionAgeBasis.ESTIMATED_YEAR }, basis)
    }

    companion object {
        const val MAX_YEARS = 120
        private val PHONE = Regex("\\+?[0-9]{7,15}")
        private val SEPARATORS = Regex("[\\s()（）-]")
        val MOBILE = Regex("1[3-9][0-9]{9}")

        fun phoneKey(phone: String): String? = phone.replace(SEPARATORS, "").takeIf(PHONE::matches)

        fun monthIndex(month: YearMonth): Int = month.year * 12 + month.monthValue - 1
    }
}

internal fun invalidAdmission(field: String, message: String): Nothing =
    throw BizException(ErrorCode.ADMISSION_INVALID_INPUT, message, mapOf("fieldErrors" to mapOf(field to message)))

internal fun admissionNote(body: String): String =
    body.trim().takeIf { it.length in 1..1000 } ?: invalidAdmission("body", "备注须为 1 至 1000 字")

private fun optionalText(field: String, value: String?, max: Int): String? =
    value?.trim()?.takeIf(String::isNotEmpty)?.also {
        if (it.length > max) invalidAdmission(field, "最多可输入 ${max} 字")
    }
