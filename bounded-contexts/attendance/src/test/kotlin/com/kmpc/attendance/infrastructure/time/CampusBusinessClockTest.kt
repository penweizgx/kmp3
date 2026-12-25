package com.kmpc.attendance.infrastructure.time

import com.kmpc.contracts.port.CampusTimeZoneQueryPort
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals

class CampusBusinessClockTest {

    @Test
    fun `同一时刻按校区时区取得不同自然日`() {
        val instant = Instant.parse("2026-11-15T16:30:00Z")
        val zones = mapOf(1L to ZoneId.of("Asia/Shanghai"), 2L to ZoneId.of("Pacific/Honolulu"))
        val businessClock = CampusBusinessClock(
            Clock.fixed(instant, ZoneOffset.UTC),
            CampusTimeZoneQueryPort(zones::getValue),
        )

        assertEquals(LocalDate.of(2026, 11, 16), businessClock.today(1))
        assertEquals(LocalDate.of(2026, 11, 15), businessClock.today(2))
    }

    @Test
    fun `时区读取前固定本次请求的时刻`() {
        val zone = ZoneId.of("Asia/Shanghai")
        var instant = Instant.parse("2026-11-15T15:59:59Z")
        val clock = object : Clock() {
            override fun instant() = instant
            override fun getZone(): ZoneId = ZoneOffset.UTC
            override fun withZone(zone: ZoneId): Clock = Clock.fixed(instant, zone)
        }
        val businessClock = CampusBusinessClock(clock) {
            instant = Instant.parse("2026-11-15T16:00:00Z")
            zone
        }

        assertEquals(LocalDate.of(2026, 11, 15), businessClock.today(1))
        assertEquals(LocalDate.of(2026, 11, 16), businessClock.today(1))
    }
}
