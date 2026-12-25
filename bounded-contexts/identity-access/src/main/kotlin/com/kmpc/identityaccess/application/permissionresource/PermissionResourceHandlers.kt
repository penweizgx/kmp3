package com.kmpc.identityaccess.application.permissionresource

import com.kmpc.contracts.vo.ResourceNode
import com.kmpc.identityaccess.application.PermissionResourceCodeAlreadyExistsException
import com.kmpc.identityaccess.application.PermissionResourceHasChildrenException
import com.kmpc.identityaccess.application.PermissionResourceNotFoundException
import com.kmpc.identityaccess.application.ProtectedPermissionResourceException
import com.kmpc.identityaccess.application.port.PermissionResourceRepository
import com.kmpc.identityaccess.application.port.TransactionRunner
import com.kmpc.identityaccess.domain.role.PermissionResource
import com.kmpc.identityaccess.domain.role.ResourceSource
import com.kmpc.identityaccess.domain.role.ResourceTree
import java.time.Clock

/**
 * 权限资源 CRUD 命令。
 *
 * 资源字段整体作为 [ResourceNode] 提交，复用 `ResourceTreeRules` 的结构校验；
 * 更新时 [ResourceNode.code] 必须等于路径上的目标标识，避免“换 key”伪装成更新。
 */
data class PermissionResourceUpsertCmd(
    val node: ResourceNode,
    val source: ResourceSource = ResourceSource.MANUAL,
)

/**
 * 权限资源 CRUD 应用服务。
 *
 * 每次写操作都把“其他活动资源 + 候选资源”交给 [ResourceTree] 做整树校验。
 * 这不是多余开销：资源合法性包含父子存在、层级、tier 一致与权限码全局唯一，
 * 只校验单个节点会漏掉与现有树之间的冲突。
 */
class PermissionResourceHandlers(
    private val permissionResources: PermissionResourceRepository,
    private val transactions: TransactionRunner,
    private val clock: Clock = Clock.systemUTC(),
) {

    /** 活动资源清单（扁平返回；前端可自行渲染树，也可与资源树查询接口配合）。 */
    fun list(): List<PermissionResource> =
        permissionResources.findAll().sortedWith(compareBy({ it.node.sort }, { it.node.code }))

    /** 查询单个活动资源。 */
    fun findBy(code: String): PermissionResource =
        permissionResources.findByCode(code) ?: throw PermissionResourceNotFoundException(code)

    /** 创建后台维护资源。 */
    fun create(command: PermissionResourceUpsertCmd): PermissionResource = transactions.inTransaction {
        val candidate = command.node
        if (permissionResources.existsByCode(candidate.code)) {
            throw PermissionResourceCodeAlreadyExistsException(candidate.code)
        }
        val others = permissionResources.findAll().map { it.node }
        ResourceTree(others + candidate)
        return@inTransaction permissionResources.save(candidate, command.source, clock.instant())
    }

    /** 全量更新后台维护资源。 */
    fun update(code: String, command: PermissionResourceUpsertCmd): PermissionResource =
        transactions.inTransaction {
            val current = permissionResources.findByCode(code)
                ?: throw PermissionResourceNotFoundException(code)
            requireManual(current)
            require(command.node.code == code) { "更新请求的节点标识必须与目标资源一致" }

            val others = permissionResources.findAll()
                .filter { it.node.code != code }
                .map { it.node }
            ResourceTree(others + command.node)
            return@inTransaction permissionResources.save(command.node, ResourceSource.MANUAL, clock.instant())
        }

    /** 删除后台维护资源；实现是标 `retired_at`，不物理删除。 */
    fun delete(code: String): PermissionResource = transactions.inTransaction {
        val current = permissionResources.findByCode(code)
            ?: throw PermissionResourceNotFoundException(code)
        requireManual(current)
        if (permissionResources.findAll().any { it.node.parentCode == code }) {
            throw PermissionResourceHasChildrenException(code)
        }
        return@inTransaction permissionResources.deleteByCode(code, clock.instant())
    }

    private fun requireManual(resource: PermissionResource) {
        if (resource.source != ResourceSource.MANUAL) {
            throw ProtectedPermissionResourceException(resource.source)
        }
    }
}
