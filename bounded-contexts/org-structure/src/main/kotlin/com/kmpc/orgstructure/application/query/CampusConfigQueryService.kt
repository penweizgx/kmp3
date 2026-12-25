package com.kmpc.orgstructure.application.query

import com.kmpc.orgstructure.domain.orgnode.CampusConfigKey
import com.kmpc.orgstructure.domain.orgnode.CampusConfigReader
import com.kmpc.orgstructure.domain.orgnode.CampusConfigRegistry
import com.kmpc.orgstructure.domain.orgnode.CampusConfigView
import com.kmpc.orgstructure.domain.orgnode.NodeNotFoundException

/** 校区配置查询服务（T14 注册表描述符 + T15 配置回读）。 */
open class CampusConfigQueryService(
    private val configs: CampusConfigReader,
) {

    /** T14：注册表全量描述符，不读库。 */
    fun keys(): List<CampusConfigKey> = CampusConfigRegistry.KEYS

    /** T15：读取校区配置；不存在抛 `20001`，不是校区由读端口抛 `20010`。 */
    fun get(campusId: Long): CampusConfigView =
        configs.find(campusId) ?: throw NodeNotFoundException(campusId)
}
