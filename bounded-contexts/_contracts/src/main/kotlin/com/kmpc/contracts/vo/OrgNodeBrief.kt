package com.kmpc.contracts.vo

/**
 * 组织节点的**批量快照**（名字 + 全路径；`StructureQueryPort.nodeBriefs` 的返回值）。
 *
 * ## 为什么要有它（而不是让消费方自己拼路径）
 *
 * 展示一个员工列表需要两类组织数据：每个节点的**名字**（单位名、部门名、任教校区名）与
 * 单位的**全路径**（R1：祖先链名称拼接）。逐 id 调用 `nodeName` / `fullPath` 会让
 * "一次列表 = 与行数成正比的往返次数"（每个员工 3~4 次点查）——这是审计结论 #1a 的根因。
 *
 * 路径的**拼接口径仍然只属于供应方**：`fullPath` 的语义（顶层单位就是它自己的名字、
 * 环与超深返回 `null`）在 org-structure 一处定义，这里只是把一次批量调用的结果传过边界
 * （跨边界传值，不传读模型实体）。
 *
 * ## 缺失语义
 *
 * [fullPath] 可空：节点在，但祖先链断了（父节点已删除）或出现环/超深时，
 * 与单节点 `fullPath` 一样返回 `null`——**不是空串**。名字不可空：
 * 本类型只存在于"节点确实存在"的映射条目里，不存在的 id **不出现在**返回的映射中
 * （消费方按 id 取值，取不到就是 `null`，与逐次调用 `nodeName` 的行为一致）。
 */
data class OrgNodeBrief(
    val nodeId: Long,
    /** 节点名（`t_org_node.node_name`）；节点存在即有值。 */
    val name: String,
    /** 全路径（祖先链名称 `/` 拼接）；顶层单位是自己的名字，祖先缺失时为 `null`。 */
    val fullPath: String?,
)
