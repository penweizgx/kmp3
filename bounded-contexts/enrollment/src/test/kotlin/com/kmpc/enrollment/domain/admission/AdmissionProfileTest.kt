package com.kmpc.enrollment.domain.admission

import com.kmpc.contracts.response.BizException
import java.time.LocalDate
import java.time.YearMonth
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class AdmissionProfileTest {
    private val registration = LocalDate.of(2026, 12, 16)
    private val phone = "021-87654321"

    @Test
    fun `跨年推算月龄，后补出生年月保留原登记年龄`() {
        val profile = AdmissionProfile(phone, 2, 8)
        val march = LocalDate.of(2027, 3, 1)
        assertEquals(AdmissionAge(2, 11, AdmissionAgeBasis.ESTIMATED_MONTH), profile.age(registration, march))
        val updated = profile.copy(birthMonth = YearMonth.of(2024, 3)).validated(registration)
        assertEquals(AdmissionAge(3, 0, AdmissionAgeBasis.BIRTH_MONTH), updated.age(registration, march))
        assertEquals(2, updated.ageYears)
        assertEquals(8, updated.ageMonths)
    }

    @Test
    fun `月数可空和明确零分别保留整岁和月份精度`() {
        val today = registration.plusMonths(1)
        assertEquals(AdmissionAge(0, null, AdmissionAgeBasis.ESTIMATED_YEAR),
            AdmissionProfile(phone, 0).age(registration, today))
        assertEquals(AdmissionAge(0, 1, AdmissionAgeBasis.ESTIMATED_MONTH),
            AdmissionProfile(phone, 0, 0).age(registration, today))
    }

    @Test
    fun `座机匹配保留前导零，错误年龄和出生月被拒绝`() {
        assertEquals("02187654321", AdmissionProfile.phoneKey("(021) 8765-4321"))
        assertNull(AdmissionProfile.phoneKey("123"))
        assertFailsWith<BizException> { AdmissionProfile(phone, 0, 12).validated(registration) }
        assertFailsWith<BizException> {
            AdmissionProfile(phone, 0, birthMonth = YearMonth.of(2027, 1)).validated(registration)
        }
    }
}
