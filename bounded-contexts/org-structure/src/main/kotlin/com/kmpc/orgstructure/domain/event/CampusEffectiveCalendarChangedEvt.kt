package com.kmpc.orgstructure.domain.event

import com.kmpc.orgstructure.domain.calendar.v2.CalendarDateDefinition
import com.kmpc.orgstructure.domain.calendar.v2.CalendarDateSource
import com.kmpc.orgstructure.domain.calendar.v2.CalendarDateState
import com.kmpc.orgstructure.domain.calendar.v2.CalendarDateType
import com.kmpc.platform.domain.DomainEvent
import java.time.Instant
import java.util.UUID

data class CampusCalendarEffectiveInfo(val state: CalendarDateState, val type: CalendarDateType, val source: CalendarDateSource)

data class CampusCalendarEffectiveChange(
    val date: String,
    val before: CampusCalendarEffectiveInfo,
    val after: CampusCalendarEffectiveInfo,
)

data class CampusEffectiveCalendarChangedEvt(
    val tenantId: Long,
    val campusId: Long,
    val batchId: Long,
    val days: List<CampusCalendarEffectiveChange>,
    override val occurredAt: Instant,
    override val eventId: UUID = UUID.randomUUID(),
    override val aggregateId: String = campusId.toString(),
) : DomainEvent

fun CalendarDateDefinition.toEffectiveInfo() = CampusCalendarEffectiveInfo(state, type, source)
