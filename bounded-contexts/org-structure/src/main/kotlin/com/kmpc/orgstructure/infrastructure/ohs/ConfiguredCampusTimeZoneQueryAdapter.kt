package com.kmpc.orgstructure.infrastructure.ohs

import com.kmpc.contracts.port.CampusTimeZoneQueryPort
import com.kmpc.orgstructure.domain.clazz.CampusQueryPort
import com.kmpc.orgstructure.domain.orgnode.NodeNotFoundException
import java.time.ZoneId

internal class ConfiguredCampusTimeZoneQueryAdapter(
    private val campuses: CampusQueryPort,
    configuredZones: Map<Long, String>,
    private val defaultZone: ZoneId,
) : CampusTimeZoneQueryPort {

    private val zonesByCampus = configuredZones.mapValues { (campusId, name) ->
        require(name == "UTC" || name in ZoneId.getAvailableZoneIds()) {
            "kmpc.org.campus-time-zones[$campusId] 必须为有效的区域时区名称，实际为 '$name'"
        }
        ZoneId.of(name)
    }

    override fun zoneIdOf(campusId: Long): ZoneId {
        if (!campuses.exists(campusId)) throw NodeNotFoundException(campusId)
        return zonesByCampus[campusId] ?: defaultZone
    }
}
