package com.kmpc.billing.domain

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.LocalDate

class BillingRulesTest {
    @Test
    fun `首批退款先恢复抵扣直到其剩余额度用尽`() {
        val first = BillingMoney.refund(30_000, 50_000, 0, 150_000)
        val second = BillingMoney.refund(45_000, 50_000 - first.restoreBalance, 0, 150_000 - first.external)
        assertEquals(BillingMoney.Refund(30_000, 0, 0), first)
        assertEquals(BillingMoney.Refund(20_000, 0, 25_000), second)
    }

    @Test
    fun `预收恢复与实退不得重复占用同一款项`() {
        assertEquals(BillingMoney.Refund(100, 300, 200), BillingMoney.refund(600, 100, 300, 200))
        assertThrows<IllegalArgumentException> { BillingMoney.refund(600, 100, 301, 0) }
    }

    @Test
    fun `多月退费额度均分并将尾差置于最后一期`() {
        assertEquals(listOf(33_333L, 33_333L, 33_334L), BillingMoney.allocate(100_000, 3))
    }

    @Test
    fun `已有四月后覆盖时仍能查出三月整月空档`() {
        val range = period("2026-01-01", "2026-06-30")
        val gaps = listOf(period("2026-01-01", "2026-02-28"), period("2026-04-01", "2026-06-30"))
            .fold(listOf(range)) { current, paid -> current.flatMap { it.subtract(paid) } }
        assertEquals(listOf(period("2026-03-01", "2026-03-31")), gaps)
    }

    private fun period(from: String, to: String) = Period(LocalDate.parse(from), LocalDate.parse(to))
}
