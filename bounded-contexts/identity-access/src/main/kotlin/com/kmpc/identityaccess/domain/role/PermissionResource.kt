package com.kmpc.identityaccess.domain.role

import com.kmpc.contracts.vo.ResourceNode

/**
 * 权限资源记录（`p_resource` 的领域快照）。
 *
 * [ResourceNode] 描述资源树的对外结构；本类型补上“这条节点是谁维护的”与
 * “最近一次写入时间”，供 CRUD 判断 [ResourceSource.CODE] 是否受保护。
 */
data class PermissionResource(
    /** 资源树节点（结构、展示与权限码字段一起提交）。 */
    val node: ResourceNode,
    /** 来源：代码目录或后台手工维护。 */
    val source: ResourceSource,
    /** 最近一次登记/维护时间。 */
    val registeredAt: java.time.Instant,
)

/** 权限资源来源。 */
enum class ResourceSource {
    /** 由各上下文代码声明，启动登记器维护；后台不得修改或删除。 */
    CODE,

    /** 由权限资源 CRUD 创建和维护。 */
    MANUAL,
}
