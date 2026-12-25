package com.kmpc.enrollment.application.query

import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.enrollment.domain.guardian.GuardianPhone
import com.kmpc.enrollment.domain.student.StudentStatus

/*
 * 家长联系人读侧形状（计划 §6.2 / §6.3，契约 `docs/API.md` §3.10 端点 57 / 61）。
 *
 * 与 `StudentPage.kt` 同一纪律：请求对象在 `init` 里校验并抛 `400 + 90001`；
 * `Long` 在 JSON 里一律序列化成字符串；`null` 原样下发（不造哨兵值）。
 */

/**
 * RM8 的清单项（端点 57 的 `items[]`）。
 *
 * **刻意不带 `studentId`**：清单是"某个学生名下的联系人"，学生由响应外层的
 * `studentId` 给出。每项都重复一遍父级身份，只会让"哪一个是权威"变得可争。
 */
data class GuardianContactItem(
    val contactId: Long,
    val name: String?,
    val phone: String,
    val relation: String?,
)

/**
 * RM8 响应载荷（端点 57，**不分页**）。
 *
 * 不分页的理由：行数受"一个学生的家长数量"约束（通常 1~3 条），与端点 53（名册）/54
 * （历史）同理；分页会把"详情页要看全"变成一个多页交互，而这里从来不会有第二页。
 */
data class GuardianContactListView(
    val studentId: Long,
    val items: List<GuardianContactItem>,
)

/**
 * RM9 的反查项（端点 61 的 `items[]`）。
 *
 * ## 一行 = 一个（学生, 联系方式）对
 *
 * 同一号码挂在多个学生下时会有多行（多胞胎、兄弟姐妹、校车司机这类"一个号码一群孩子"
 * 正是本端点存在的理由）。`studentId` 在每个学生的行上**至多出现一次**
 * （唯一键 `(student_id, phone, opt_deleted)`），这也是"按 `studentId` 升序翻页"稳定的依据。
 *
 * ## `primaryClazzId` / `primaryClazzDisplayName` 是读侧派生
 *
 * 与端点 47 逐字同口径：复用 [PrimaryClazzProjection]（0 条 = 未分班、1 条 = 取之、
 * >1 条 = `null` + warn），响应回显的 `asOfDate` 就是算它的那一天。
 */
data class GuardianSearchItem(
    val studentId: Long,
    val studentName: String,
    val studentStatus: StudentStatus,
    val primaryClazzId: Long? = null,
    val primaryClazzDisplayName: String? = null,
    val contactId: Long,
    val contactName: String?,
    val phone: String,
    val relation: String?,
)

/**
 * RM9 的请求（端点 61：`phone` **必填**、`page`/`size` 复用 [StudentPageRequest]）。
 *
 * ## `phone` 非法 ⇒ `400 + 90001`，**不是**"返回空列表"
 *
 * 这个端点唯一的检索维度就是电话：
 *
 * * **缺失**（`phone=` 或整个参数不传）静默返回空，会把"我忘了传参数"伪装成
 *   "这个号码没有关联学生"；
 * * **格式非法**（位数不对、带 `+86`/分隔符）同理——库里存的电话受
 *   `ck_guardian_contact_phone` 约束，**必然**是 `1[3-9]\d{9}`，
 *   所以非法输入**按构造**查不到任何行，报"没有关联"是把输入错误说成事实。
 *
 * 校验/归一化都复用领域里的 [GuardianPhone]（与服务端写入侧**同一份**规则，
 * D14：严格 11 位、不做 `+86`/分隔符归一化）。
 */
data class GuardianSearchRequest(
    val phone: String,
    val page: StudentPageRequest = StudentPageRequest(),
) {
    init {
        if (phone.isBlank()) {
            throw BizException(
                ErrorCode.PARAM_INVALID,
                "phone 必填：按联系电话反查家长必须给出联系电话",
            )
        }
        GuardianPhone.requireValid(phone)
    }

    /** trim 后的电话（`init` 已保证它合法）。 */
    val normalizedPhone: String get() = GuardianPhone.normalize(phone)
}
