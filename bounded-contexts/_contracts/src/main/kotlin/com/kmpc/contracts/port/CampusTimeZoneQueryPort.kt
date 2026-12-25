package com.kmpc.contracts.port

import java.time.ZoneId

/** 按当前租户读取校区业务时区，由组织模块提供。 */
fun interface CampusTimeZoneQueryPort {

    /** 有效校区未配置时使用默认时区，校区不可用时查询必须失败。 */
    fun zoneIdOf(campusId: Long): ZoneId
}
