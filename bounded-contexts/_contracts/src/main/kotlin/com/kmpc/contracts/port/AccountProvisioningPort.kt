package com.kmpc.contracts.port

/*
 * ── 账号开通端口（staffing → identity-access） ──────────────────────────────
 *
 * 端口定义在**消费方**（staffing），供应方 identity-access 在 `infrastructure` 写适配器
 * （与 `StructureQueryPort` / `RoleCatalogPort` 同一约定）。账号是 identity 的聚合
 * （`p_account`），staffing 只持有"员工要绑哪个手机号"这一事实。
 *
 * 为什么不放在 `StaffDirectoryPort` 里：那个端口的方向相反（identity → staffing），
 * 两者合并会形成双向依赖的接口，任何一侧的改动都要动到另一侧。
 */

/**
 * 账号开通端口（staffing 消费，identity-access 供应）：代员工按手机号幂等建号或返回既有账号。
 * 语义差异（`phoneVerified = false`、不校验短信码、不重置口令）见 `docs/backend/design-notes/contracts.md` §1.1。
 */
interface AccountProvisioningPort {

    /**
     * 按手机号开通账号：**已有则直接返回，无则创建**（幂等）。
     *
     * ## 幂等语义（三条，都是刻意的）
     *
     * 1. 手机号已存在账号 ⇒ 返回既有账号，`created = false`，**不重置口令**
     *    （重置会把用户正在用的密码改掉，且他并不知道新密码——那是静默的账号破坏）。
     * 2. 手机号不存在 ⇒ 创建账号，`created = true`，并返回服务端生成的**初始口令**，
     *    由调用方经通知通道下发给员工。口令只在这一次返回里出现，之后无法再取回。
     * 3. 并发下两个请求同时通过"查无此号"的预检查 ⇒ 唯一索引（`uk_p_account_phone`）兜底，
     *    供应方**重查并返回既有账号**而不是抛错：对调用方而言"我要求这个手机号有账号"
     *    这个目标已经达成，把并发冲突暴露成失败只会让管理员重试。
     *
     * ## 调用约束
     *
     * **不需要租户上下文**：账号是平台级对象（`p_account`），这与
     * `StaffDirectoryPort.employeeOf` 恰好相反（那个要读租户分表）。
     *
     * @param provisionedByEmployeeId 发起代建的管理员员工 id（**审计用**，可为 null）。
     *   它只进事件负载与日志，不参与任何业务判定——供应方不得用它做权限校验
     *   （调用方已经在自己的上下文里做过鉴权了）。
     */
    fun provisionByPhone(phone: String, provisionedByEmployeeId: Long? = null): ProvisionedAccount

    /**
     * 账号的手机号；账号不存在返回 null。
     *
     * 消费方用途：**入驻时预置管理员员工**需要"创建者的手机号"填进员工档案
     * （员工手机号是必填项，见 `t_employee.phone`）。账号的手机号是登录名，
     * 注册时必填，因此只要账号存在就一定有值。
     *
     * 为什么不返回整个账号对象：staffing 只需要这一个字段，
     * 传回更多字段等于把 identity 的模型泄露进另一个上下文。
     */
    fun phoneOf(accountId: Long): String?
}

/**
 * 账号开通结果。
 *
 * [initialPassword] 只在 `created = true` 时非空，且**只返回一次**：
 * 它是"这次新建了账号"这个事实的副产物，不是可以随时查询的属性
 * （identity 只存口令哈希，取不回明文——这是密码存储的基本纪律）。
 */
data class ProvisionedAccount(
    /** 账号 id（`p_account` 主键）。 */
    val accountId: Long,
    /** 归一化后的手机号（= 登录名）。 */
    val phone: String,
    /** 本次是否真的新建了账号（false = 复用既有账号）。 */
    val created: Boolean,
    /** 新建时的初始口令；复用既有账号时为 null。 */
    val initialPassword: String? = null,
)
