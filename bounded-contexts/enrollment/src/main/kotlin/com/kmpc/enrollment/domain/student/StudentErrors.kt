package com.kmpc.enrollment.domain.student

import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode

/**
 * 学籍聚合的**业务**守卫（会对外返回错误码）。
 *
 * ## 与 `requireInvariant`（平台基座）的分工
 *
 * | 守卫 | 抛出的异常 | 对外码 | 用在哪 |
 * |---|---|---|---|
 * | [requireStudentRule] | `BizException` | `90001`（参数非法） | 请求携带的数据本身不合法（姓名空白、出生日期在未来、`clearXxx` 与值同时给） |
 * | [studentNotFound] 等 | `BizException` | `50001`~`50004` | 命令要操作的对象不在期望状态 |
 *
 * 平台基座的 `requireInvariant` 抛 `InvariantViolationException`，由组合根的 advice 映射为
 * "不变量被破坏"（**技术性兜底**，不是用户能修的东西）。因此**能被用户触发**的校验一律走本文件——
 * 否则用户在页面上看到的会是"系统内部错误"，而实际只是填错了一个字段。
 *
 * 与 org-structure 的 `requireClazzRule` 同构（同一个取舍，同一条纪律）。
 */
fun requireStudentRule(condition: Boolean, message: String) {
    if (!condition) throw BizException(ErrorCode.PARAM_INVALID, message)
}

/**
 * 学生不存在 ⇒ `400 + 50001`。
 *
 * 调用点只有"按 id 取聚合却取不到"这一种。**不要把"不可见"与"不存在"分开报**：
 * 租户分表下二者等价（别人的学生在本租户的表里就是查不到），分开只会多出一个探测面。
 */
fun studentNotFound(studentId: Long): Nothing =
    throw BizException(ErrorCode.STUDENT_NOT_FOUND, "学生不存在：studentId=$studentId")

/**
 * 命令请求与路径/目标状态不自洽 ⇒ `400 + 90001`。
 *
 * 与 [requireStudentRule] 的区别只在**文案措辞**：这里用于"命令元数据"层面的矛盾
 * （例如请求里带了 v4 不接受的 `status`／学籍号字段），措辞要能指回请求体。
 */
fun rejectUnsupportedStudentField(message: String): Nothing =
    throw BizException(ErrorCode.PARAM_INVALID, message)

/**
 * 学生已离校、不能重复离校 ⇒ `400 + 50004`（**借用"班级归属已结束"码，这是刻意的**）。
 *
 * ## 为什么不是 `50001`
 *
 * `50001`（[studentNotFound]）的语义是"这个学生不在本租户可见范围里"，而入班路径把它扩用成
 * "不存在**或已离校**"（`MembershipErrors.studentNotActive`）——那是**入班**被拒的理由：
 * 已离校的学生不能新开归属。但 EC5 面对的是另一件事：学生**存在且就是 `LEFT`**，
 * 命令要做的迁移（`ACTIVE` → `LEFT`）已经发生过。P0 定稿的契约（`docs/API.md` §3.10 端点 52
 * 条款①）把它归到 `50004`「终态，不重复生效」，与 EC4 对已闭合归属同一口径。
 *
 * ## 为什么不为它新增一个码
 *
 * `ErrorCode` 的维护规则是"只追加、不复用"，码是**对外契约**，多一个只在措辞上有差别的码
 * 只会让前端多一条无差别的分支（用户看到的是同一件事："这个操作已经做过了"）。
 * 具体上下文由 `BizException` 的 message 承担——这正是 KDoc 里写明的用法。
 */
fun studentAlreadyLeft(studentId: Long): Nothing =
    throw BizException(
        ErrorCode.MEMBERSHIP_ALREADY_CLOSED,
        "学生已离校，不能重复离校：studentId=$studentId",
    )
