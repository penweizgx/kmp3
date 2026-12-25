package com.kmpc.orgstructure.infrastructure.ohs

import com.kmpc.contracts.vo.SchoolStage
import com.kmpc.orgstructure.domain.clazz.CampusQueryPort
import com.kmpc.orgstructure.domain.orgnode.NodeNotFoundException
import com.kmpc.orgstructure.infrastructure.autoconfigure.OrgStructureAutoConfiguration
import com.kmpc.orgstructure.infrastructure.autoconfigure.OrgStructureProperties
import org.springframework.boot.context.properties.bind.Bindable
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ConfiguredCampusTimeZoneQueryAdapterTest {

    private val defaultCampus = 1_000_001_00002L
    private val pacificCampus = 1_000_001_00003L
    private val otherTenantCampus = 1_000_002_00002L
    private val campuses = object : CampusQueryPort {
        override fun exists(campusId: Long): Boolean = campusId in setOf(defaultCampus, pacificCampus)
        override fun stageOf(campusId: Long): SchoolStage? = null
        override fun nameOf(campusId: Long): String? = null
    }

    @Test
    fun `部署配置绑定校区编号并使同一时刻落在不同自然日`() {
        val properties = bindZones(pacificCampus to "America/Los_Angeles")
        val port = OrgStructureAutoConfiguration().campusTimeZoneQueryPort(campuses, properties)
        val instant = Instant.parse("2026-11-16T00:00:00Z")

        assertEquals(ZoneId.of("Asia/Shanghai"), port.zoneIdOf(defaultCampus))
        assertEquals(LocalDate.parse("2026-11-16"), instant.atZone(port.zoneIdOf(defaultCampus)).toLocalDate())
        assertEquals(LocalDate.parse("2026-11-15"), instant.atZone(port.zoneIdOf(pacificCampus)).toLocalDate())
    }

    @Test
    fun `存在时区映射的其他租户校区仍不可用`() {
        val properties = bindZones(otherTenantCampus to "UTC")
        val port = OrgStructureAutoConfiguration().campusTimeZoneQueryPort(campuses, properties)

        assertFailsWith<NodeNotFoundException> { port.zoneIdOf(otherTenantCampus) }
        assertFailsWith<NodeNotFoundException> { port.zoneIdOf(1_000_001_00001L) }
    }

    @Test
    fun `组织装配拒绝无效时区或固定偏移`() {
        for (name in listOf("Asia/NotACity", "+08:00", "PST")) {
            val properties = bindZones(pacificCampus to name)
            val error = assertFailsWith<IllegalArgumentException> {
                OrgStructureAutoConfiguration().campusTimeZoneQueryPort(campuses, properties)
            }
            assertContains(error.message.orEmpty(), "kmpc.org.campus-time-zones[$pacificCampus]")
        }
    }

    private fun bindZones(vararg entries: Pair<Long, String>): OrgStructureProperties {
        val source = MapConfigurationPropertySource(entries.associate { (campusId, zone) ->
            "kmpc.org.campus-time-zones[$campusId]" to zone
        })
        return Binder(source).bind("kmpc.org", Bindable.of(OrgStructureProperties::class.java)).get()
    }
}
