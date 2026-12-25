package com.kmpc.orgstructure.domain.event

import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarDraftRow
import com.kmpc.platform.domain.PlatformEvent
import java.time.Instant
import java.util.UUID

data class NationalCalendarPublishedDay(
    val date: String,
    val type: String,
    val holidayName: String,
)

data class NationalCalendarYearPublishedEvt(
    val year: Int,
    val revisionBefore: Long,
    val revision: Long,
    val publishedAt: Instant,
    val actorAccountId: Long,
    val days: List<NationalCalendarPublishedDay>,
    override val eventId: UUID = UUID.randomUUID(),
    override val aggregateId: String = year.toString(),
    override val occurredAt: Instant = publishedAt,
) : PlatformEvent

fun NationalCalendarDraftRow.toPublishedDay(): NationalCalendarPublishedDay =
    NationalCalendarPublishedDay(date.toString(), type.name, checkNotNull(holidayName))
