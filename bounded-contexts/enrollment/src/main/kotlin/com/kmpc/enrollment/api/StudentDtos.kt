package com.kmpc.enrollment.api

import com.fasterxml.jackson.annotation.JsonAnySetter
import com.fasterxml.jackson.annotation.JsonIgnore
import com.kmpc.enrollment.application.command.DuplicateLeftHint
import com.kmpc.enrollment.application.command.RegisterStudentResult
import com.kmpc.enrollment.application.query.StudentListItem
import java.time.LocalDate
import java.util.UUID

/*
 * enrollment 的 REST 出入参（入站协议的一部分，与领域类型解耦）。
 *
 * ## 请求里的 `commandId` 是 `UUID` 而不是 `String`
 *
 * 契约里它是一个字符串（`"6f2c…"`），Jackson 直接把 JSON 字符串反序列化成 `UUID`；
 * 声明成 `String` 再由控制器手工 `UUID.fromString` 只会多一处"格式不对"的分支，
 * 且那条分支要么被忘掉（抛 `IllegalArgumentException` ⇒ 500），要么各控制器写法不一。
 *
 * ## 出参直接用应用层类型，不再包一层 DTO
 *
 * [RegisterStudentResult] / [StudentListItem] 就是契约里的载荷形状（字段名逐字对齐
 * `docs/API.md` §3.10）。再包一层的代价是"两处字段列表迟早漂移"，
 * 而收益（"协议与实现解耦"）在本项目里并不存在——它们本来就是同一个上下文的产物。
 * staffing 的 `EmployeeView` 同样是直接返回的。
 */

/**
 * 学生建档请求（`docs/API.md` §3.10 端点 48）。
 *
 * 字段表与契约逐字一致：`name` 必填、`gender` 按自由文本（**不校验枚举**）、
 * `birthDate` 不得晚于业务今天（守卫在聚合里）、`commandId` 是幂等键。
 *
 * `status` / 学籍号等字段**刻意不在本 DTO 上**：请求里出现它们会被 Jackson 忽略
 * （未知字段），而不是被当成"想设置状态"——契约写明建档不接受它们。
 *
 * ## `guardians` 是必填非空（2026-10-15 增量二，**破坏性变更**）
 *
 * 声明成**可空且默认 `null`**（而不是 `List<…>` 不带默认值），是为了让"请求里没带这个字段"
 * 与"带了个空数组"落到**同一条**应用层守卫上，都答 `400 + 90001` 且 msg 指向该字段；
 * 不带默认值的必填声明会让"没带"走 Jackson 的缺参异常 ⇒ `90002 REQUEST_BODY_UNREADABLE`
 * （那是"请求体根本没读懂"，与本意"读懂了但不合法"是两件事，见 `docs/API.md` §4.3）。
 *
 * 元素内部的 `phone` 则是**不带默认值**的必填：它缺了就真的是这份请求体读不出来。
 */
data class RegisterStudentRequest(
    val name: String,
    val gender: String? = null,
    val birthDate: LocalDate? = null,
    /**
     * 家长联系人（至少一位、最多 `MAX_REGISTER_GUARDIANS`（5）位、请求内电话不重复）。
     *
     * 缺省 `null` 与空列表**都**会被拒（[com.kmpc.enrollment.application.command.StudentCommandHandler]）：
     * 维护者 2026-10-15 的要求是"新生建档时必须至少录入一个联系人"。
     */
    val guardians: List<GuardianContactInput>? = null,
    val commandId: UUID,
    /**
     * 链路追踪 id（可选，仅用于排查）。
     *
     * 它不在契约的必填字段表里，缺省 `null`；`org-structure` 的命令同样携带它
     * （`ClazzCommandMeta.traceId`），落进 `t_enrollment_command.trace_id` 供运维对账。
     */
    val traceId: String? = null,
)

/**
 * 建档时一并录入的家长联系人（端点 48 请求体的 `guardians[]` 元素）。
 *
 * 字段与 `NewGuardianContact`（`application/command/Commands.kt`）逐字对齐；
 * **本 DTO 不做任何校验**：长度/格式的唯一真源是 `GuardianContact.create` 与
 * `GuardianPhone.requireValid`（与端点 58 共用），在入站适配器里再写一份就会有两处真源。
 * 这里只负责"JSON 长什么样"，不负责"什么算合法"。
 */
data class GuardianContactInput(
    /** 姓名；不传 = 未填（N2 裁决：姓名选填）。 */
    val name: String? = null,
    /** 联系电话；必填，`1[3-9]\d{9}`。 */
    val phone: String,
    /** 与孩子的关系；不传 = 未填（自由文本，如"奶奶"/"外婆"）。 */
    val relation: String? = null,
)

/**
 * 学生离校请求（`docs/API.md` §3.10 端点 52）。
 *
 * 只有三个业务字段：`leftDate` 是**业务日**（决定状态迁移与 N 条归属的 `validTo` 上界）、
 * `reason` 必填（会进 EE2 与每条 EE5），`commandId` 是链路追踪键。
 *
 * ## `commandId` 在这里**不是**幂等键（与端点 48/49/50 不同）
 *
 * 离校把学籍推到终态 `LEFT`，而终态不接受第二次写入：对已离校学生再发一次，
 * **同一 `commandId` 也是 `400 + 50004`**（Q4 派生要求）。客户端拿这个码就该停下来
 * 读当前状态，而不是无限重试。见 `StudentCommandHandler.handle(LeaveSchoolCmd)` 的 KDoc。
 */
data class LeaveSchoolRequest(
    val leftDate: LocalDate,
    val reason: String,
    val commandId: UUID,
    val traceId: String? = null,
)

/**
 * 学生档案更正请求（`docs/API.md` §3.10 端点 56）。
 *
 * ## `null` = 不修改；清空要用 `clearXxx`
 *
 * `name` / `gender` / `birthDate` 缺省 `null` 表示"本次不改这一项"；**不传**与"清空"必须能区分，
 * 所以 `gender` / `birthDate` 的清空走 [clearGender] / [clearBirthDate]（契约中的同名字段）。
 * `clearGender = true` 与 `gender` 同时给 ⇒ 自相矛盾，聚合里 `400 + 90001`。
 *
 * ## 本 DTO **显式拒绝**未声明字段（与 48/52 相反，这是契约要求的）
 *
 * 端点 48/52 对请求里多带的字段（如 `status`）是"Jackson 静默忽略"——它们不在 DTO 上声明，
 * 平台默认 `FAIL_ON_UNKNOWN_PROPERTIES=false` 让多余的键消失。
 * 端点 56 **不能**这样：契约（§3.10 的 56 节）要求"请求携带 `status` 或学籍号一律 `400 + 90001`
 * 并给出明确 `msg`"——状态迁移的唯一入口是 52/48，学籍号一经建档不可改（Q11）。
 *
 * 因此这里用 [`@JsonAnySetter`] 把**所有**未声明字段原样接住，再由控制器统一拒绝：
 * 逐个声明 `status` / `studentNo` 只能挡住我们想到的那几个名字，而"学号 / 招生号等身份字段"
 * 的措辞本身就说明它不是一个封闭列表。
 */
data class ReviseStudentRequest(
    val name: String? = null,
    val gender: String? = null,
    val birthDate: LocalDate? = null,
    val clearGender: Boolean = false,
    val clearBirthDate: Boolean = false,
    /** 更正原因（必填，进 EE7）。 */
    val reason: String,
    /** 幂等键：同一 `commandId` 重放返回首次结果。 */
    val commandId: UUID,
    val traceId: String? = null,
) {

    /** 未声明字段的原始键值（只用于拒绝；不参与任何业务判定，也不出参）。 */
    @get:JsonIgnore
    val unexpectedFields: MutableMap<String, Any?> = mutableMapOf()

    /** 见类 KDoc：把未声明字段接住，交给控制器拒绝。 */
    @JsonAnySetter
    fun captureUnexpectedField(name: String, value: Any?) {
        unexpectedFields[name] = value
    }
}
