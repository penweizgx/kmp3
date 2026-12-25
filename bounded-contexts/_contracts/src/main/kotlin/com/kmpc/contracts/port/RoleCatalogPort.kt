package com.kmpc.contracts.port

/*
 * ── 角色目录端口（staffing → identity-access） ──────────────────────────────
 *
 * 端口定义在**消费方**（staffing），供应方 identity-access 在 `infrastructure` 写适配器
 * （与 `StructureQueryPort` 同一约定）。角色的**目录与权限码**归 identity 所有
 * （`t_role` + `t_role_resource`），staffing 只持有"员工有哪些角色 code"这一事实。
 *
 * 为什么不放在 `StaffDirectoryPort` 里：那个端口的方向相反（identity → staffing），
 * 两者合并会形成双向依赖的接口，任何一侧的改动都要动到另一侧。
 */

/**
 * 角色目录查询端口（staffing 的客户方-供应方契约，identity-access 供应）。
 *
 * 消费方 staffing 的用法：**授角色前校验 code 真实存在**。
 * 不做这个校验的后果很隐蔽：库里会存下"员工持有角色 X"，而 X 在角色目录里根本不存在，
 * 表现为"这个人被授了角色却什么也做不了"——排查时会先怀疑权限解析，而不是数据本身。
 *
 * 角色以 **code** 跨上下文引用（不是 id）：角色 id 是租户分表内的局部主键（雪花 id），
 * 而 code 是蓝图不变量 `(tenantId, code)` 内唯一的自然键。
 *
 * 调用约束：需要在**租户上下文**内调用（`t_role` 是租户分表）。
 */
interface RoleCatalogPort {

    /**
     * 这些 code 里**真实存在**的那些。
     *
     * 返回存在的集合（而不是"不存在的清单"）：调用方做差集即可得到缺失项，
     * 且空入参天然返回空集，不需要为"没传角色"写特例。
     */
    fun existingRoleCodes(roleCodes: Collection<String>): Set<String>

    /**
     * 这些 code 里**不可手工授予**的那些（2026-09-22 新增）。
     *
     * ## 它保护的是什么
     *
     * 三类教师角色（`teacher-head` / `teacher` / `teacher-life`）**只能通过加入班级获得**
     * （需求 6）：它们是任教事实的派生结果，若允许 `modifyRole` 手工授予，
     * 就会出现"有角色但没有任教段"的人，而权限解析取哪一边都说不清。
     *
     * 返回**不可授予**的清单而不是"可授予"的：调用方（staffing 的授权命令）拿到非空结果
     * 就直接报错并点名是哪几个 code（`ROLE_NOT_ASSIGNABLE`），不需要再做差集运算。
     *
     * ## 与 [existingRoleCodes] 的分工
     *
     * 两者**都要查**，且顺序固定：先查存在性（"这个 code 根本不存在"比"它不可授予"
     * 是更基础的错误），再查可授予性。合成一个方法会让调用方拿不到"到底错在哪"。
     *
     * 调用约束：需要在**租户上下文**内调用（`t_role` 是租户分表）。
     */
    fun nonAssignableRoleCodes(roleCodes: Collection<String>): Set<String>
}
