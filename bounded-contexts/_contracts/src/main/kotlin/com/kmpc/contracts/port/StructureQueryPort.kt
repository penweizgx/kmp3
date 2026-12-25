package com.kmpc.contracts.port

import com.kmpc.contracts.vo.ClazzBrief
import com.kmpc.contracts.vo.OrgNodeBrief
import com.kmpc.contracts.vo.OrgNodeType

/**
 * 组织结构查询端口（org-structure 的开放主机服务 OHS，context-map C2）。
 *
 * **端口所有权**（V2 文档约定 1）：接口由**消费方**定义，供应方（org-structure）在
 * `infrastructure` 包写适配器实现。物理上集中在 `_contracts` 模块，是为了让消费方无需
 * 依赖供应方模块即可编译（§2.2 补充）——依赖方向仍是「消费方 → `_contracts` ← 供应方」。
 *
 * 消费方与所需方法（依据各上下文 domain-aggregates.md 端口表）：
 * - staffing：`existsNode`、`nodeName`、`nodeType`、`unitOf`；
 *
 * ⚠️ **V4 起本端口只据点与部门，不再回答班级**：班级已不在组织树里（不进 `t_org_node`、
 * 不参与单位编号层级），继续用 `nodeType(clazzId)` / `nodeName(clazzId)` 去问班级会得到
 * `null` 或误导性结果。班级的四个方法已弃用，请改用 [ClazzQueryPort]。
 *
 * **Phase 0.7.3 交付真实实现**（原计划此处曾是 attendance 的 mock，见计划 §四 Phase 2.1）。
 */
interface StructureQueryPort {

    /** 节点是否存在（staffing C1 雇人前校验所属机构）。 */
    fun existsNode(nodeId: Long): Boolean

    /** 节点名称；不存在返回 null。 */
    fun nodeName(nodeId: Long): String?

    /**
     * 节点类型；不存在返回 null。
     *
     * 为什么消费方需要它：**部门与班级的 id 形状完全相同**（都是「单位 id + 5 位下级序号」），
     * 光看 id 分不出两者。staffing 挂载员工时必须区分（"指定下属部门"与"指定班级"是两组字段），
     * 因此类型必须由供应方回答，而不是让消费方去猜 id 的位数。
     */
    fun nodeType(nodeId: Long): OrgNodeType?

    /**
     * 节点所属的**单位** id（总部或校区）；顶层单位返回它自己，不存在返回 null。
     *
     * 消费方 staffing 用它表达"员工的部门/班级必须挂在员工所属单位之下"：
     * `unitOf(deptId) == employee.unitId` 一句话即可判定，无需消费方自己拼 id 前缀
     * （拼接会把"编号规则"泄漏给每个消费方，改口径时必然漏改）。
     */
    fun unitOf(nodeId: Long): Long?

    /** 节点全路径（祖先链名称拼接，R1）。 */
    fun fullPath(nodeId: Long): String?

    /**
     * 批量取节点快照（`id -> (名字 + 全路径)`），恒定 1 次 SQL，不存在的 id 不出现在结果里。
     * 设计背景（`open-in-view=false` 下避免 N+1）见 `docs/backend/design-notes/contracts.md` §1.6。
     */
    fun nodeBriefs(nodeIds: Collection<Long>): Map<Long, OrgNodeBrief>

    @Deprecated(
        "V4 起班级不在组织树内（见 ClazzQueryPort）；本端口只据点与部门。",
        ReplaceWith("clazzQueryPort.XXX(...)")
    )
    /**
     * 班级是否存在且**未结班**。
     *
     * 分入班（enrollment C?）与任教分配（staffing）的前置校验：已结班班级不得再绑人（R3/C4）。
     */
    fun existsOpenClazz(clazzId: Long): Boolean

    @Deprecated(
        "V4 起班级不在组织树内（见 ClazzQueryPort）；本端口只据点与部门。",
        ReplaceWith("clazzQueryPort.XXX(...)")
    )
    /** 某校区下全部未结班班级 id（教师可见范围、点名范围、人数投影口径）。 */
    fun activeClazzIds(campusId: Long): List<Long>

    @Deprecated(
        "V4 起班级不在组织树内（见 ClazzQueryPort）；本端口只据点与部门。",
        ReplaceWith("clazzQueryPort.XXX(...)")
    )
    /** 批量取班级快照（跨边界传值，不传读模型实体）。 */
    fun clazzBrief(clazzIds: Collection<Long>): List<ClazzBrief>
}
