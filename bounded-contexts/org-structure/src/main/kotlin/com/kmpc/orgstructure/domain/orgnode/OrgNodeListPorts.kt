package com.kmpc.orgstructure.domain.orgnode

import com.kmpc.contracts.vo.OrgNodeType

/*
 * 组织节点**枚举**读端口（读模型 RM5 `OrgNodeBriefView`，端点 T17 `GET /api/org/nodes`）。
 *
 * 为什么单独一个文件、而不是塞进 `domain/port/OrgStructureRepositories.kt` 的 `OrgNodeReader`：
 * 后者是**按 id 取单个节点**的通用能力（命令路径与 OHS 适配器共用，见 `StructureQueryService`），
 * 本端口只服务"列表 + 按父节点筛 + 组装全路径"这一条新链路。两者演进节奏不同
 * （列表侧将来可能加分页/物化路径），共用一个端口会让改一处牵动另一处。
 * 这与 `CampusPorts.kt`、`AcademicTermPorts.kt` 的划分方式一致。
 *
 * 端口签名用 `OrgNodeType`（`_contracts/vo` 的共享枚举）而不是字符串：
 * 解析只做一次（在 `OrgNodeQueryService` 里），下游拿到的一定是合法值；
 * 与 `CampusListReader` 用 `SchoolStage` 而非字符串是同一口径。
 */

/**
 * 组织节点枚举读端口（RM5）：`parentId` 与 `type` 独立过滤，不分页、按 `nodeId` 升序。
 * 传入 [parentId] 且在本租户非删除节点中不存在时抛 [NodeNotFoundException]（与空子节点列表区分）。
 * 详见 `docs/backend/design-notes/org-structure.md#orgnodelistportskt`。
 */
interface OrgNodeListReader {

    /**
     * 组织节点列表，按 `nodeId` 升序（确定性排序的理由见 `docs/ddd-modeling-v4/org/query-readmodels.md` §4）。
     *
     * 单租户组织节点是**人工维护的小集合**（1 总部 + 个位数校区 + 每单位十数部门），
     * **不分页**（量级依据见同一文档 §3）。
     *
     * @param parentId `null` = 不限定父节点（配合 [type] 时是"整租户按类型过滤"，[type] 也为 `null` 时
     *   是"顶层单位"）；非 null = 列该节点的直接子节点。
     *   指向不存在 / 不属于本租户 / 已被软删的节点时抛 [NodeNotFoundException]（对外 `20001`）。
     * @param type 节点类型过滤；`null` = 不过滤
     */
    fun list(parentId: Long?, type: OrgNodeType?): List<OrgNodeBriefView>
}

/**
 * 组织节点枚举的一行（RM5）。
 *
 * 6 个字段**全部**是契约里写明的（`docs/ddd-modeling-v4/org/api.md` §3）——不加"顺手多给一个"的字段：
 * 前端一旦依赖上，将来去掉就是破坏性变更。特别是**刻意不含 `stage`**：学段是校区属性，
 * 由 T5 `GET /api/org/campuses`（RM2）下发，且 C19 已定案"读校区属性走 `/api/org/campuses/` 前缀"。
 */
data class OrgNodeBriefView(
    val nodeId: Long,
    val name: String,
    /** 节点类型（枚举名是落库/传输值，中文名取 [OrgNodeType.displayName]）。 */
    val nodeType: OrgNodeType,
    /** 父节点 id；顶层单位（总部、校区）为 `null`——组织树没有单一根节点。 */
    val parentId: Long?,
    /**
     * 全路径（祖先链名称用 `/` 拼接）；顶层单位就是它自己的名字。
     *
     * **正常数据下恒非空**：层级不变量（`OrgNode.validateHierarchy`）保证祖先链终止于顶层单位。
     * 只有数据损坏（人工改库造出环或断链）时为 `null`，口径同 `OrgNodeResponse.fullPath`——
     * 读接口不把一次数据损坏变成异常（同 `StructureQueryService.fullPath` 的环与超深防御）。
     *
     * "按类型整租户过滤"这条路径上**现实可达**的 `null`：节点自身的行还在、父单位已被软删
     * （`@SQLRestriction` 把它挡在读侧结果集之外）。此时它照常出现在列表里（它确实是本租户的一个节点），
     * 但祖先链断在映射外 ⇒ 路径没有诚实答案，回落为 `null`，由前端显示 `name`。
     * 不在这里编一个"只给后半段"的路径：那会让前端把部门当顶层单位显示。
     */
    val fullPath: String?,
)
