package com.kmpc.staffing.application.command

import com.kmpc.contracts.vo.TeachingType
import com.kmpc.staffing.domain.employee.EmployeeProfile
import java.time.LocalDate

/*
 * staffing 的命令（应用层入站契约）。
 *
 * 命令里**不含 tenantId**：租户上下文来自 `TenantIdProvider`（当前实现读 `TenantContext`），
 * 由调用链的上游（REST 过滤器 / 事件监听器 / 入驻 saga）建立。命令里再放一个 tenantId
 * 会立刻产生"两个租户 id 谁说了算"的问题，而正确答案永远是上下文那个
 * （表路由按它决定，参数里的那个只会在两者不一致时制造跨租户写入）。
 *
 * 2026-09-22（v3）：命令集相对 v2 有三处结构变化——
 *   ① 建档/改档携带**完整档案**（[EmployeeProfile]）而不是散字段；
 *   ② 任教从"挂载班级"变成**带类型的任教段**（C11/C12/C13）；
 *   ③ 新增**彻底删除**（C10）与**账号代建**（C8 改造）。
 */

/** 员工建档（入职）。 */
data class OnboardEmployeeCmd(
    /** 档案（姓名与手机号必填）。 */
    val profile: EmployeeProfile,
    /** 所属单位 id（总部或校区）。 */
    val unitId: Long,
    /** 兼任的下属部门 id（可空集）。 */
    val departmentIds: Set<Long> = emptySet(),
    /** 初始**显式**角色 code（可空集；教师角色不能这样给，见 `GrantEmployeeRolesCmd`）。 */
    val roleCodes: Set<String> = emptySet(),
)

/** 员工改档（**整体替换**档案）。 */
data class ModifyEmployeeProfileCmd(
    val employeeId: Long,
    /** 变更后的完整档案。 */
    val profile: EmployeeProfile,
)

/** 员工调岗：改挂到另一个单位（原单位下的部门挂载会被清空；**任教段不受影响**）。 */
data class TransferEmployeeCmd(val employeeId: Long, val unitId: Long)

/** 设置员工的下属部门挂载（整体替换）。 */
data class AssignEmployeeOrgCmd(
    val employeeId: Long,
    val departmentIds: Set<Long>,
)

/** 授予角色（幂等：已持有的忽略；内置派生角色会被拒）。 */
data class GrantEmployeeRolesCmd(val employeeId: Long, val roleCodes: Set<String>)

/** 撤销角色（幂等：未持有的忽略；只作用于显式角色）。 */
data class RevokeEmployeeRolesCmd(val employeeId: Long, val roleCodes: Set<String>)

/** 员工注销（离职）：终止态；其有效账号关联同时作废、开放任教段一并截断。 */
data class ResignEmployeeCmd(val employeeId: Long, val reason: String? = null)

/**
 * 彻底删除员工（软删 + 级联）。
 *
 * 规则（需求 2）：建档 1 小时内可直接删；超过 1 小时须**已注销**。
 * 基准是建档落库时刻，由聚合从 `recordedAt` 读取——调用方不传时间基准
 * （传进来的时间可以造假，领域不变量不能外包）。
 */
data class DeleteEmployeeCmd(val employeeId: Long, val reason: String? = null)

/**
 * 分配任教（把员工以某类型加入某班级）。
 *
 * 这是本上下文**自己的**任教入口（管理员工时用）；
 * org-structure 开班/改班走的是 `StaffingValidationPort.assignTeaching`（按班差量）。
 */
data class AssignTeachingCmd(
    val employeeId: Long,
    val clazzId: Long,
    val type: TeachingType,
    val fromDate: LocalDate,
)

/** 解除任教（截断开放段）。 */
data class ReleaseTeachingCmd(
    val employeeId: Long,
    val clazzId: Long,
    val type: TeachingType,
    /** 截断到哪一天；null = 昨天（"今天仍算在教"）。 */
    val releasedEndDate: LocalDate? = null,
)

/**
 * 建立员工-账号关联（**按员工档案的手机号**查/建账号）。
 *
 * ## 与 v2 的差别：不再由调用方指定 `accountId`
 *
 * v2 的命令是 `LinkEmployeeAccountCmd(employeeId, accountId)`，调用方要自己知道账号 id——
 * 而管理员通常只知道员工的手机号。那条路径还留下一个已登记的缺陷（`docs/API.md` §3.9）：
 * 传一个不存在的账号 id 会**静默成功**，误填成另一个真实账号就等于把租户开放给了它。
 *
 * v3 改为按手机号：无账号则**代建**（免验证码，管理员代开），有账号则直接绑定。
 * 手机号取自员工档案，因此调用方连手机号都不必传（档案是唯一事实来源）。
 */
data class LinkEmployeeAccountCmd(val employeeId: Long)

/**
 * 解除员工-账号关联（注销成历史行）。
 *
 * 可以按关联 id 或按员工解——按员工解是运维更自然的说法（"这个人换账号了"），
 * 两者都给会形成"哪个优先"的歧义，因此只保留 [employeeId] 一种入口：
 * 有效关联本来就只有一条，按员工解是确定的。
 */
data class RevokeEmployeeAccountLinkCmd(val employeeId: Long, val reason: String? = null)

/**
 * 命令受理回执（与 org-structure 的 `CommandResult` 同形）。
 *
 * 回执里给 `aggregateId` 与"本次记录的事件数"，而不是返回资源表示：
 * 端点的语义是"命令已被受理"，调用方要详情就再查一次（CQRS 的读侧）。
 * `recordedEvents = 0` 是有意义的答案（幂等重试、无实际变化），不是错误。
 */
data class CommandResult(
    val aggregateId: String,
    val recordedEvents: Int,
)

/**
 * 账号关联的结果（比 [CommandResult] 多几个字段）。
 *
 * 调用方（REST 层）需要知道"这次是新建了账号还是复用了既有账号"以及
 * "初始口令有没有发出去"——前者决定前端提示文案（"已开通并发送初始密码" vs
 * "已绑定既有账号"），后者决定要不要提示管理员用别的方式告知口令。
 *
 * ⚠️ `initialPassword` **只在新建账号时非空，且只出现这一次**：identity 只存口令哈希，
 * 之后取不回明文。REST 层**不得**把它回显给调用方（那会让口令出现在响应体与日志里），
 * 它只用于经通知通道下发给员工。
 */
data class AccountLinkResult(
    /** 关联行 id。 */
    val linkId: Long,
    /** 账号 id。 */
    val accountId: Long,
    /** 本次是否新建了账号。 */
    val accountCreated: Boolean,
    /** 初始口令是否已成功经通知通道下发（未配置通道或发送失败时为 false）。 */
    val notified: Boolean,
    /** 本次记录的事件数。 */
    val recordedEvents: Int,
)
