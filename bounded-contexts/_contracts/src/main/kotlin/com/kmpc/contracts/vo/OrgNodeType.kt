package com.kmpc.contracts.vo

/**
 * 组织节点类型枚举（落库 `t_org_node.org_node_type` 存枚举名，[displayName] 仅用于展示）。
 * 层级口径（总部/校区同为顶层、部门挂其下、班级独立）与编号规则见 `docs/backend/design-notes/contracts.md` §4.6。
 */
enum class OrgNodeType(
    /** 中文展示名（后台界面与提示文案用，如"总部"）。**不是落库值、不参与任何判定**。 */
    val displayName: String,
) {
    /**
     * 总部：每租户**唯一**，单位序号固定 `00001`。
     *
     * 由入驻流程（订阅 `TenantRegisteredEvt`）在本上下文内创建，**无业务命令面**——
     * 因此没有任何命令能再建第二个总部。
     */
    HQ("总部"),

    /** 校区（分校区）：顶层单位，与总部同级；单位序号从 `00002` 起顺序发放。 */
    CAMPUS("校区"),

    /** 部门：挂在总部或校区下（本阶段只有一层，蓝图未要求多级部门）。 */
    DEPARTMENT("部门"),

    /**
     * 班级：挂在**校区**下的叶子节点。
     *
     * ## 为什么它在这个枚举里，尽管班级不在 `t_org_node` 表里
     *
     * 班级有独立的表与聚合（`t_clazz`）：它有开/结班生命周期、启用期、人数核对，
     * 塞进通用的组织节点表会让那张表长出一堆"只有班级才有的列"。
     *
     * 但对**消费方**（staffing）来说，它必须能回答同一个问题：
     * "这个 id 是部门还是班级？"——两者的 id 形状**完全相同**（都是「单位 id + 5 位下级序号」），
     * 仅凭 id 无法分辨。因此类型查询的答案里必须有班级这一档，
     * 由供应方（org-structure）负责把两张表的口径合成一个答案。
     *
     * 若没有这一档，消费方就只剩两条路：要么用 id 形状猜（猜错就把班级当部门存下来），
     * 要么自己查 `t_clazz`（跨上下文直接读表，违反表级隔离下的访问边界）。
     */
    CLAZZ("班级"),
    ;

    companion object {

        /**
         * 按落库/传输值解析类型；**大小写不敏感、忽略首尾空白**（口径同 [SchoolStage.of]）。
         *
         * 未知值返回 `null`，由调用方决定报什么错（组织节点枚举端点据此抛参数校验失败 `90001`）。
         * **不在这里判定"哪些类型可枚举"**：`CLAZZ` 是合法枚举值但不是 `t_org_node` 里的节点，
         * 这个取舍属调用方的业务口径，不该塞进共享枚举。
         */
        fun of(value: String): OrgNodeType? {
            val normalized = value.trim()
            return entries.firstOrNull { it.name.equals(normalized, ignoreCase = true) }
        }
    }
}
