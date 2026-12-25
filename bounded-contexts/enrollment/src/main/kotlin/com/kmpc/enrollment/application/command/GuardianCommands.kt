package com.kmpc.enrollment.application.command

/*
 * 家长联系人侧命令（EC8~EC10，`docs/ddd-modeling-v4/enrollment/GUARDIAN-PLAN.md` §5.2，
 * `docs/API.md` §3.10 端点 58~60）。
 *
 * 与 `MembershipCommands.kt` 同构：命令只携带"这次请求要做什么"的数据，
 * 校验规则与发出的事件由**聚合**守（见 `domain/guardian/GuardianContact.kt`），
 * 应用层不把领域规则复述一遍。
 *
 * 三个命令都带 [EnrollmentCommandMeta]（`commandId` 幂等键 + `tenantId` + `requestedAt`）：
 * 幂等落库沿用 `t_enrollment_command`（**不新增表**），与 EC1~EC7 共用同一套预留/完成三步。
 */

/**
 * EC8 新增家长联系人（`docs/API.md` §3.10 端点 58）。
 *
 * ## 为什么没有 `contactId`
 *
 * `contactId` 由应用层发号（`GuardianNumbering` + `GuardianContactNumberSequencePort`），
 * 与 `studentId`/`membershipId` 同构——**不由客户端给**，因此请求体里也没有它。
 *
 * ## `name` / `relation` 可空，`phone` 必填
 *
 * 与需求 N1 一致：姓名选填、联系电话必填、关系非必填。三者都可空这件事在
 * **命令与请求 DTO 上都保持可空**，由聚合的 `create` 做 trim / 长度 / 手机号格式守卫。
 */
data class AddGuardianContactCmd(
    val meta: EnrollmentCommandMeta,
    val studentId: Long,
    val name: String? = null,
    val phone: String,
    val relation: String? = null,
)

/**
 * EC8 回执。
 *
 * 出参直接用本类型（`StudentDtos` 的既有口径：**不包第二层 DTO**），
 * `Long` 由 `platform-web` 的全局 Jackson 序列化成字符串。
 */
data class AddGuardianContactResult(
    val contactId: Long,
    val studentId: Long,
    val version: Long,
    val eventTypes: List<String>,
)

/**
 * EC9 更正家长联系人（`docs/API.md` §3.10 端点 59）。
 *
 * ## 三条语义（与 EC7 `ReviseStudentCmd` 逐字同构）
 *
 * 1. `null` = **不修改**该字段；
 * 2. `clearName` / `clearRelation` = 显式清空（分别对应 `name` / `relation` 两个可空字段）；
 * 3. 三项都没有真变化 ⇒ 拒绝（`400 + 90001`，聚合的 R9）。
 *
 * **没有 `clearPhone`**：`phone` 是必填事实且是反查的唯一维度，清空它不是"更正"而是
 * "删掉重录"——那条路走 EC10（终态写，语义清楚）。
 */
data class ReviseGuardianContactCmd(
    val meta: EnrollmentCommandMeta,
    val contactId: Long,
    val name: String? = null,
    val phone: String? = null,
    val relation: String? = null,
    val clearName: Boolean = false,
    val clearRelation: Boolean = false,
)

/**
 * EC9 回执。
 *
 * `changedFields` 复用既有的 `EnrollmentCommandEventTypesJson.changedFields` 落库，
 * 与 EC7 的 `ReviseStudentResult` 同一形状。
 */
data class ReviseGuardianContactResult(
    val contactId: Long,
    val studentId: Long,
    val changedFields: List<String>,
    val version: Long,
    val eventTypes: List<String>,
)

/**
 * EC10 删除家长联系人（`docs/API.md` §3.10 端点 60）。
 *
 * ## 终态写（与 EC4/EC5 同一口径）
 *
 * 删除是**终态**：对一条已经删除的联系人再发一次删除（**同一 `commandId` 也是**）
 * ⇒ `400 + 50005`，不返回首次回执。这里的"幂等"含义是**不重复生效**
 * （不会删第二次、不会多发事件），而不是"重复请求返回成功"。
 *
 * 幂等块内仍然照常记录回执（`commandId` 落库）：终态检查在块**外**，
 * 见 `GuardianCommandHandler.remove` 的 KDoc。
 */
data class RemoveGuardianContactCmd(
    val meta: EnrollmentCommandMeta,
    val contactId: Long,
)

/** EC10 回执。 */
data class RemoveGuardianContactResult(
    val contactId: Long,
    val studentId: Long,
    val version: Long,
    val eventTypes: List<String>,
)
