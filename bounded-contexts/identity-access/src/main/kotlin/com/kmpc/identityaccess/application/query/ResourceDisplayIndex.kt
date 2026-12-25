package com.kmpc.identityaccess.application.query

import com.kmpc.contracts.vo.ResourceNode
import com.kmpc.identityaccess.domain.role.PermissionResource

/**
 * 权限码 → 展示信息 的内存索引（读模型 RM3/RM4 共用）。
 *
 * ## 它做什么
 *
 * 把"权限码"翻译成人看的东西：节点名、所在路径、顶层分组。
 * 数据来自 `p_resource`（既有权限资源目录）——**角色读模型不新增权限资源读模型**：
 * "租户能看到哪些权限资源"由既有的 `GET /api/identity/resources` 回答，
 * 这里只负责"这些角色各自用了哪些码、每个码叫什么"。
 *
 * ## 为什么必须建索引而不是每个码查一次
 *
 * RM3 一份清单可能就是几十个码，逐个 `findByCode` 就是几十次查询。这里一次全量读
 * （`p_resource` 是几十到几百行的小表）+ 内存建索引，与 `ResourceQueryService`
 * "每次现算、不缓存"的口径一致。
 */
internal class ResourceDisplayIndex(resources: List<PermissionResource>) {

    private val byNodeCode: Map<String, ResourceNode> = resources.associate { it.node.code to it.node }

    private val byPermissionCode: Map<String, ResourceNode> =
        resources.mapNotNull { resource -> resource.node.permissionCode?.let { it to resource.node } }.toMap()

    /**
     * 某个权限码的展示信息。
     *
     * 码不在目录里（已退役 / 还没登记 / MANUAL 节点被删）时**不隐藏它**：
     * 它在角色的有效权限里是真实存在的（解析不做目录过滤），
     * 因此 `missingInCatalog = true` 并回退成码本身作为名字——把不认识的码悄悄丢掉，
     * 会让界面显示"这个角色只有 3 个权限"，而实际鉴权放行了 4 个。
     */
    fun of(permissionCode: String): ResourceDisplay {
        val node = byPermissionCode[permissionCode]
            ?: return ResourceDisplay(
                permissionCode = permissionCode,
                nodePath = null,
                nodeName = permissionCode,
                groupName = null,
                missingInCatalog = true,
            )
        return ResourceDisplay(
            permissionCode = permissionCode,
            nodePath = pathOf(node),
            nodeName = node.name,
            groupName = rootNameOf(node),
            missingInCatalog = false,
        )
    }

    /** 节点路径（"身份与权限 / 角色管理 / 新建角色"）；用于界面上的分组显示。 */
    private fun pathOf(node: ResourceNode): String {
        val names = ArrayDeque<String>()
        var current: ResourceNode? = node
        // 上界 16 层：声明的树最深 3~4 层，上界只是防止"人工建出的环"把查询拖死
        var guard = 0
        while (current != null && guard < MAX_DEPTH) {
            names.addFirst(current.name)
            current = current.parentCode?.let { byNodeCode[it] }
            guard++
        }
        return names.joinToString(" / ")
    }

    /** 顶层节点名（分组用的粗粒度标签）。 */
    private fun rootNameOf(node: ResourceNode): String {
        var current: ResourceNode = node
        var guard = 0
        while (guard < MAX_DEPTH) {
            val parent = current.parentCode?.let { byNodeCode[it] } ?: return current.name
            current = parent
            guard++
        }
        return current.name
    }

    private companion object {
        /** 路径回溯的层数上界（防环，见 [pathOf]）。 */
        const val MAX_DEPTH = 16
    }
}

/** 一个权限码的人话展示（读模型 RM3/RM4 的 `permissions` 元素）。 */
data class ResourceDisplay(
    /** 权限码（`ctx:resource:action`）。 */
    val permissionCode: String,
    /** 从顶层到本节点的路径（`p_resource` 里查不到时为 null）。 */
    val nodePath: String?,
    /** 节点名；查不到时回退为权限码本身。 */
    val nodeName: String,
    /** 顶层节点名（分组显示用）。 */
    val groupName: String?,
    /** 该码在 `p_resource` 里**查不到**（已退役 / 未登记）。 */
    val missingInCatalog: Boolean,
)
