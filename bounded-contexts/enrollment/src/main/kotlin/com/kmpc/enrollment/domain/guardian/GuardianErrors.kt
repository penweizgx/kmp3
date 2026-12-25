package com.kmpc.enrollment.domain.guardian

import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode

/**
 * 家长联系人聚合的**业务**守卫（会对外返回错误码）。
 *
 * 分工与 [com.kmpc.enrollment.domain.student.requireStudentRule]、
 * [com.kmpc.enrollment.domain.membership.requireMembershipRule] 完全同构：
 * 能被用户触发的校验走 `BizException`（`90001` / `50005`），平台基座的 `requireInvariant`
 * 只留给"不变量被破坏"的技术兜底（`docs/API.md` §4.3 的错误码目录照此维护）。
 *
 * ⚠️ 本文件**刻意自持**一个"学生不存在"的函数，而不去 import `domain.student.studentNotFound`：
 * 三个领域子包（student / membership / guardian）各自独立，跨子包复用会引入一条与业务无关的
 * 编译期依赖（`MembershipErrors` 与 `StudentErrors` 也是各自写一份）。
 */
fun requireGuardianRule(condition: Boolean, message: String) {
    if (!condition) throw BizException(ErrorCode.PARAM_INVALID, message)
}

/**
 * 学生不存在 ⇒ `400 + 50001`。
 *
 * **只判"存在"、不判状态**：已离校（`LEFT`）的学生**允许**维护家长联系人
 * （`GUARDIAN-PLAN.md` §2.2 R8，与 Q7 裁决"`LEFT` 冻结归属与状态迁移，不冻结档案更正"同口径）。
 * 真实状态写进 message（给运维看，不给前端解析）。
 */
fun guardianStudentNotFound(studentId: Long): Nothing =
    throw BizException(ErrorCode.STUDENT_NOT_FOUND, "学生不存在：studentId=$studentId")

/**
 * 家长联系人不存在 ⇒ `400 + 50005`。
 *
 * "不存在"与"已删除"**刻意合并**：删除是逻辑删除（`opt_deleted`），删除后该行在 JPA 路径上
 * 就是**不存在**（基类 `@SQLRestriction("opt_deleted = 0")`），把它报成"已删除"需要额外的
 * 原生 SQL 探测；而"不存在与不可见不分开报"是本仓的既有口径
 * （见 `com.kmpc.enrollment.domain.student.studentNotFound` 的 KDoc）。
 */
fun guardianNotFound(contactId: Long): Nothing =
    throw BizException(ErrorCode.GUARDIAN_CONTACT_NOT_FOUND, "家长联系人不存在：contactId=$contactId")

/**
 * 已删除的联系人不能再操作（删除是**终态**）⇒ `400 + 50005`（与 [guardianNotFound] 同一个码）。
 *
 * 单独起个名字只为了两件事：① 调用点读起来是"终态"而不是"没查到"；
 * ② message 能指出真实原因（运维排查时"它其实存在过"与"这个 id 根本没写过"是两条线索）。
 * 对外**不**因此多一个码——前端对这两件事的唯一动作都是"刷新列表"。
 */
fun guardianAlreadyRemoved(contactId: Long): Nothing =
    throw BizException(
        ErrorCode.GUARDIAN_CONTACT_NOT_FOUND,
        "家长联系人已删除，不能再操作：contactId=$contactId",
    )

/**
 * 同一学生下已存在同一联系电话的联系人 ⇒ `400 + 90001`。
 *
 * 唯一性（R4）由**应用层预检 + DB 唯一键**双保险：预检负责给出可读的 message，
 * 唯一键负责在并发下兜住（两个请求同时通过预检时，后提交的那个撞唯一键）。
 * 两者对外都答 `90001`——这是"请求内容不合法"，不是"这条记录不在期望状态"。
 *
 * ⚠️ **跨学生**的同号码是**预期数据**（N3：多胞胎/兄弟姐妹），因此唯一性的范围是
 * `(studentId, phone)`，不是 `phone`。
 */
fun duplicateGuardianPhone(studentId: Long, phone: String): Nothing =
    throw BizException(
        ErrorCode.PARAM_INVALID,
        "该学生已存在同一联系电话的家长联系人：studentId=$studentId、phone=$phone",
    )

/**
 * 命令请求与路径/目标状态不自洽 ⇒ `400 + 90001`。
 *
 * 与 [requireGuardianRule] 的区别只在**文案措辞**：这里用于"命令元数据"层面的矛盾
 * （例如请求里带了 v4 不接受的 `contactId` / `studentId` 字段），措辞要能指回请求体。
 */
fun rejectUnsupportedGuardianField(message: String): Nothing =
    throw BizException(ErrorCode.PARAM_INVALID, message)
