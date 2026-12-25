package com.kmpc.enrollment.api

import com.fasterxml.jackson.annotation.JsonAnySetter
import com.fasterxml.jackson.annotation.JsonIgnore
import java.util.UUID

/*
 * 家长联系人的 REST 出入参（计划 §9.1，契约 `docs/API.md` §3.10 端点 57~61）。
 *
 * 与 `StudentDtos.kt` 同一套协议纪律：`commandId` 声明为 `UUID`（让 Jackson 直接反序列化，
 * 不手工 `UUID.fromString`；格式不对的表现由平台统一成 `400 + 90002`）；
 * **出参直接用应用层类型，不再包一层 DTO**（`AddGuardianContactResult` / `GuardianContactListView` /
 * `GuardianSearchItem` 就是契约里的载荷形状，多包一层只会让两处字段列表漂移）。
 */

/**
 * 新增家长联系人请求（`docs/API.md` §3.10 端点 58）。
 *
 * 字段表与契约逐字一致：`name` 选填（需求 N1）、`phone` **必填**、`relation` 选填；
 * 电话格式/姓名与关系长度/同学生重复电话的守卫**都在领域里**，这里只承载数据。
 *
 * `studentId` 走**路径**（与本类其它端点同理由）：这个端点的主语是"某个学生名下的联系人"，
 * 路径里出现它能让"请求体指错学生"的误操作在路由层就暴露。
 * `studentNo` / `id` 这类身份字段刻意不在 DTO 上：请求里出现它们会被 Jackson 忽略。
 */
data class AddGuardianContactRequest(
    /** 家长姓名（选填，`null` = 未填；trim 后 ≤ 50 字）。 */
    val name: String? = null,
    /** 联系电话（**必填**，trim 后必须是 11 位手机号 `1[3-9]\d{9}`）。 */
    val phone: String,
    /** 与学生的关系（选填，自由文本，trim 后 ≤ 16 字）。 */
    val relation: String? = null,
    /** 幂等键：同一 `commandId` 重放返回首次结果。 */
    val commandId: UUID,
    val traceId: String? = null,
)

/**
 * 更正家长联系人请求（端点 59）：`null` 表示不修改，清空须用 [clearName]/[clearRelation]（无 `clearPhone`）。
 * 显式拒绝未声明字段（通过 `@JsonAnySetter` 收集），且不引入 `reason`（D11/D12 裁决）。
 * 详述见 `docs/backend/design-notes/enrollment.md` §1.5。
 */
data class ReviseGuardianContactRequest(
    val name: String? = null,
    val phone: String? = null,
    val relation: String? = null,
    val clearName: Boolean = false,
    val clearRelation: Boolean = false,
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

/**
 * 删除家长联系人请求（`docs/API.md` §3.10 端点 60）。
 *
 * ## `commandId` 在这里**不是**"重放返回首次结果"的幂等键（与 58/59 不同）
 *
 * 删除把联系人推到终态（逻辑删除）：对已删除的联系人再发一次，
 * **同一 `commandId` 也是 `400 + 50005`**（计划 §9.2）。客户端拿这个码就该停下来
 * 重新拉清单，而不是无限重试。见 `GuardianCommandHandler.handle(RemoveGuardianContactCmd)` 的 KDoc。
 */
data class RemoveGuardianContactRequest(
    val commandId: UUID,
    val traceId: String? = null,
)
