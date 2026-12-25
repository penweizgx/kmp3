package com.kmpc.billing.domain

import com.kmpc.platform.domain.DomainEvent
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.util.UUID

data class Period(val startDate: LocalDate, val endDate: LocalDate) {
    init {
        require(endDate >= startDate) { "截止日不能早于起日" }
    }

    fun overlaps(other: Period) = startDate <= other.endDate && other.startDate <= endDate

    fun intersect(other: Period): Period? =
        if (overlaps(other)) Period(maxOf(startDate, other.startDate), minOf(endDate, other.endDate)) else null

    fun subtract(other: Period): List<Period> {
        val intersection = intersect(other) ?: return listOf(this)
        return buildList {
            if (startDate < intersection.startDate) add(Period(startDate, intersection.startDate.minusDays(1)))
            if (endDate > intersection.endDate) add(Period(intersection.endDate.plusDays(1), endDate))
        }
    }

    fun months(): List<YearMonth> = generateSequence(YearMonth.from(startDate)) { it.plusMonths(1) }
        .takeWhile { it <= YearMonth.from(endDate) }.toList()
}

object BillingMoney {
    const val LIMIT = 999_999_999_999L

    fun allocate(amount: Long, periods: Int): List<Long> {
        require(amount >= 0 && periods > 0)
        val base = amount / periods
        return List(periods) { if (it == periods - 1) amount - base * it else base }
    }

    data class Refund(val restoreBalance: Long, val restoreDeposit: Long, val external: Long)

    fun refund(amount: Long, balanceRemaining: Long, restoreDeposit: Long, externalRemaining: Long): Refund {
        require(amount > 0 && balanceRemaining >= 0 && restoreDeposit >= 0 && externalRemaining >= 0)
        val balance = minOf(amount, balanceRemaining)
        val external = amount - balance - restoreDeposit
        require(external in 0..externalRemaining) { "退款来源金额不匹配" }
        return Refund(balance, restoreDeposit, external)
    }
}

data class BillingOperationRecordedEvt(
    override val aggregateId: String,
    override val occurredAt: Instant,
    val campusId: Long,
    val commandId: String,
    val action: String,
    val entityId: Long,
    val version: Long,
    val actorId: Long,
    val beforeJson: String?,
    val afterJson: String?,
    override val eventId: UUID = UUID.randomUUID(),
) : DomainEvent
