package com.kmpc.attendance.infrastructure.time

import com.kmpc.attendance.application.query.AttendanceBusinessDate
import com.kmpc.contracts.port.CampusTimeZoneQueryPort
import java.time.Clock
import java.time.LocalDate

class CampusBusinessClock(
    private val clock: Clock,
    private val timeZones: CampusTimeZoneQueryPort,
) : AttendanceBusinessDate {

    override fun today(campusId: Long): LocalDate {
        val requestedAt = clock.instant()
        return LocalDate.ofInstant(requestedAt, timeZones.zoneIdOf(campusId))
    }
}
