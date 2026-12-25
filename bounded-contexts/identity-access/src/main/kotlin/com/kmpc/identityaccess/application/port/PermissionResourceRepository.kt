package com.kmpc.identityaccess.application.port

import com.kmpc.contracts.vo.ResourceNode
import com.kmpc.identityaccess.domain.role.PermissionResource
import com.kmpc.identityaccess.domain.role.ResourceSource
import java.time.Instant

/**
 * 权限资源 CRUD 仓储端口（`p_resource`，平台表：不需要租户上下文）。
 *
 * 读写口径：`findAll`/`findByCode` 只返回 `retired_at IS NULL` 的活动资源；
 * 删除只标退役，保留历史角色绑定的解释力。
 */
interface PermissionResourceRepository {

    /** 全部活动资源（不建树；排序由领域规则与应用服务决定）。 */
    fun findAll(): List<PermissionResource>

    /** 按树节点标识查活动资源；不存在返回 null。 */
    fun findByCode(code: String): PermissionResource?

    /** 树节点标识是否已存在（含已退役行，避免同键语义冲突）。 */
    fun existsByCode(code: String): Boolean

    /** 新建或全量更新资源；来源由应用服务声明。 */
    fun save(node: ResourceNode, source: ResourceSource, at: Instant): PermissionResource

    /** 将活动资源标退役；调用方必须已确认资源存在且可删除。 */
    fun deleteByCode(code: String, at: Instant): PermissionResource
}
