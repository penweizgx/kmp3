package com.kmpc.orgstructure.application.query

import com.kmpc.contracts.vo.OrgNodeType
import com.kmpc.orgstructure.domain.port.OrgNodeReader
import com.kmpc.orgstructure.domain.port.OrgNodeSnapshot

/**
 * 组织节点快照（**批量装配**的返回值：名字 + 全路径）。
 *
 * 放在应用层而不是直接返回 `_contracts` 的类型：应用层不认识跨上下文协议，
 * 翻译由 `infrastructure/ohs` 的适配器做（与 `CalendarQueryService` 的输出同一层次）。
 */
data class OrgNodeBriefView(
    val nodeId: Long,
    val name: String,
    val fullPath: String?,
)

/**
 * 结构查询服务：组织节点（总部/校区/部门）的只读装配。
 *
 * 这一层**只做装配**，不做跨上下文协议转换（那是 `infrastructure` 的 OHS 适配器职责）：
 * 应用层给"结构是什么"，适配器把答案翻译成 `_contracts` 的快照类型。
 * 这样同一条查询既服务于本上下文的 REST 端点，也服务于 `StructureQueryPort`，
 * 不必写两遍（V1 的典型缺陷是同一口径在多处各写一份 SQL，久了就漂移）。
 *
 * **2026-10-01（P2-3a）**：v2 班级模型删除后，本服务不再持有班级读端口——
 * 班级不在组织节点表里（见 `OrgNodeType.CLAZZ` 的 KDoc），因此 v4 班级落地前，
 * 这里对班级 id 一律回答"不存在"（`StructureQueryPort` 的三个班级方法已弃用，
 * 其实现改由 OHS 适配器直接给出"恒无班级"的答案）。
 */
open class StructureQueryService(
    private val orgNodes: OrgNodeReader,
) {

    fun existsNode(nodeId: Long): Boolean = orgNodes.exists(nodeId)

    /**
     * 节点名称；不存在返回 null。
     *
     * **班级不在组织节点表里**（见 `OrgNodeType.CLAZZ` 的 KDoc），因此对班级 id 这里回答 null。
     * 这是 **v4 班级读侧落地前的真实行为**，不是缺陷：v2 的"顺带查 `t_clazz` 兜底"随 v2 删除，
     * 消费方要班级名称应改用 `_contracts` 的 `ClazzQueryPort`（专为班级设的端口），
     * 而不是让本服务对两种 id 形状给出两套答案。
     */
    fun nodeName(nodeId: Long): String? = orgNodes.find(nodeId)?.name

    /**
     * 节点类型；不存在返回 null。
     *
     * 实现只查组织节点表：本服务从此**只据点与部门**（v2 的班级分支已随 P2-3a 删除）。
     * `OrgNodeType.CLAZZ` 这个枚举值保留（`_contracts` 的删除属后续收口步骤），
     * 但当前没有任何写路径会产出它——班级不再被当成组织树里的节点，
     * 它的类型由 `ClazzQueryPort.clazzType` 回答。
     */
    fun nodeType(nodeId: Long): OrgNodeType? =
        orgNodes.find(nodeId)?.let { node ->
            // 读路径不抛：库里出现未知类型（人工改库/降级回滚留下的行）时返回 null，
            // 由调用方按"不是合法节点"处理——查询接口把数据损坏变成异常会让整个列表页一起炸。
            OrgNodeType.entries.firstOrNull { it.name == node.type }
        }

    /**
     * 节点所属的单位 id（总部或校区）；顶层单位返回它自己，不存在返回 null。
     *
     * 实现为"沿 `parent_id` 上溯到第一个没有父节点的节点"——即**顶层单位**。
     * 这样定义而不是"取 id 的前 12 位"：后者会把编号规则复制到每个消费方，
     * 而且一旦将来允许部门分层（部门挂部门），前缀法会静默给出错误的答案。
     *
     * 环与超深防御同 [fullPath]：数据损坏时返回 null，不做无限上溯。
     *
     * 班级不在组织节点表里 ⇒ 这里对班级 id 返回 null（v2 直查 `t_clazz.campus_id` 的那一档
     * 随 v2 删除；v4 班级的所属校区由 `ClazzQueryPort.campusOf` 回答）。
     */
    fun unitOf(nodeId: Long): Long? {
        val visited = LinkedHashSet<Long>()
        var current = orgNodes.find(nodeId) ?: return null

        while (true) {
            if (!visited.add(current.nodeId)) return null
            if (visited.size > MAX_HIERARCHY_DEPTH) return null
            val parentId = current.parentId ?: return current.nodeId
            current = orgNodes.find(parentId) ?: return null
        }
    }

    /**
     * 节点全路径（R1：祖先链名称拼接）。
     *
     * **刻意在内存里沿 `parent_id` 递归，不做物化列**（本阶段范围明确）：
     * 组织树很小（租户 1 总部 + 校区/部门数十个），一次全路径最多 3 次点查；
     * 而物化 `full_path` 要付"改名重算子链"的一致性成本（RM1 的 U 动作）。
     * Phase 4.1 建 RM1 投影时，这条路径换实现即可，签名不变。
     *
     * 顶层单位（总部/校区）的 `parentId` 为 null，因此它们的全路径就是自己的名字。
     *
     * 环与超深防御：数据里若出现环（人工改库）或异常深链，返回 null 而不是无限循环——
     * 查询接口不该把一次数据损坏变成线程挂死。
     *
     * ⚠️ 这是**单节点详情**用的点查（每次 1~3 次点查）。列表装配请用 [nodeBriefs]：
     * 逐个 id 调用本方法就是 N+1（见 [nodeBriefs] 的 KDoc）。
     */
    fun fullPath(nodeId: Long): String? = pathOf(nodeId) { orgNodes.find(it) }

    /**
     * **批量**取节点快照（名字 + 全路径）：`id → OrgNodeBriefView`；不存在的 id 不在结果里。
     *
     * ## 为什么必须批量，而不是让调用方循环调 [nodeName] / [fullPath]
     *
     * 消费方（staffing 的员工列表）要对**整页**员工装配单位名、单位全路径、每个部门名、
     * 任教校区名。逐 id 点查的量级是 `(4 + 部门数 + 去重校区数) × 员工数` 次往返，
     * 而且**没有缓存能救**：查询服务没有事务、`spring.jpa.open-in-view=false`，
     * 每次端口调用各起一个 `EntityManager`，一级缓存不跨调用复用 ⇒ 每次都是真打库。
     *
     * ## 实现：一次全量取回 + 内存拼祖先链（**恒定 1 次 SQL**）
     *
     * 与 T17 枚举端点（`JpaOrgNodeListReader`）同一条依据：组织树是人工维护的小集合
     * （1 总部 + 个位数校区 + 每单位十数部门），数十行的全量读远小于"每个 id 一次祖先点查"。
     * 代价是"多读了不返回的行"，换来的是查询次数与入参个数、层级深度都无关。
     *
     * 全路径的语义（顶层单位是自己、环与超深返回 null）由 [pathOf] **一处**定义，
     * 单节点点查与批量取用的是同一段代码——不会出现"列表与详情的路径口径不同"。
     */
    fun nodeBriefs(nodeIds: Collection<Long>): Map<Long, OrgNodeBriefView> {
        if (nodeIds.isEmpty()) return emptyMap()
        val all = orgNodes.findAll().associateBy { it.nodeId }
        return nodeIds.distinct()
            .mapNotNull { nodeId -> all[nodeId]?.let { nodeId to it } }
            .associate { (nodeId, node) ->
                nodeId to OrgNodeBriefView(
                    nodeId = nodeId,
                    name = node.name,
                    fullPath = pathOf(nodeId) { all[it] },
                )
            }
    }

    /**
     * 祖先链名称拼接（单节点点查与批量装配共用的**唯一**口径）。
     *
     * [lookup] 是"按 id 取节点"的抽象：点查走 `orgNodes.find`（走库），
     * 批量装配走内存映射（一次全量取回的结果）。越界语义两边一致：
     * 节点不存在、祖先链断裂、出现环、超过 [MAX_HIERARCHY_DEPTH] ⇒ `null`。
     */
    private fun pathOf(nodeId: Long, lookup: (Long) -> OrgNodeSnapshot?): String? {
        val visited = LinkedHashSet<Long>()
        val names = ArrayDeque<String>()
        var current: Long? = nodeId

        while (current != null) {
            if (!visited.add(current)) return null
            if (visited.size > MAX_HIERARCHY_DEPTH) return null

            val node = lookup(current) ?: return null
            names.addFirst(node.name)
            current = node.parentId
        }
        return names.joinToString("/")
    }

    private companion object {
        /**
         * 组织树最大深度。
         *
         * 本阶段层级是 `总部/校区 → 部门`（两层），取 32 是给未来的多级部门留余量，
         * 同时足以把"环"挡在超时之前。
         */
        const val MAX_HIERARCHY_DEPTH = 32
    }
}
