package com.kmpc.enrollment.domain.membership

import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode

/**
 * 归属聚合的**业务**守卫（会对外返回错误码）。
 *
 * 分工与 `com.kmpc.enrollment.domain.student.requireStudentRule` 完全同构：
 * 能被用户触发的校验走 `BizException`（`90001` / `50xxx`），平台基座的 `requireInvariant`
 * 只留给"不变量被破坏"的技术兜底（`docs/API.md` §4.3 的错误码目录照此维护）。
 */
fun requireMembershipRule(condition: Boolean, message: String) {
    if (!condition) throw BizException(ErrorCode.PARAM_INVALID, message)
}

/**
 * 学生不存在**或**已离校 ⇒ `400 + 50001`。
 *
 * ⚠️ 已离校复用 `50001` 而不是新码：`docs/API.md` §3.10 端点 49 的契约把
 * "学生必须 `ACTIVE`"与"学生存在"合并成一个对外码（`LEFT` 学籍不得新入班），
 * 已发布契约就是口径；而且与 [com.kmpc.enrollment.domain.student.studentNotFound] 同一理由——
 * 把"不可见"与"状态不对"分开会多出探测面。
 *
 * 仍然把真实状态写进 message（给运维看，不给前端解析）。
 */
fun studentNotActive(studentId: Long): Nothing =
    throw BizException(
        ErrorCode.STUDENT_NOT_FOUND,
        "学生不存在或已离校，不能入班：studentId=$studentId",
    )

/**
 * 班级不存在 ⇒ `400 + 20002`。
 *
 * 复用 org-structure 的 `CLAZZ_NOT_FOUND` 而不是在 `50xxx` 里再造一个"班级不存在"：
 * 同一个事实（这个班级 id 在本租户下查不到）在两个上下文里必须对前端是同一个码，
 * 否则前端要按调用方分支处理同一件事。`docs/API.md` §3.10 端点 49 的守卫①就是按 `20002` 发布的。
 */
fun clazzNotAssignable(clazzId: Long): Nothing =
    throw BizException(ErrorCode.CLAZZ_NOT_FOUND, "班级不存在：clazzId=$clazzId")

/**
 * 主班时段冲突 ⇒ `400 + 50003`。
 *
 * 3.1 的**唯一**应用层不变量（不变量 ②）：同一学生同一 `PRIMARY` 时段不得重叠。
 * 报错必须带上冲突的那条归属，否则运维只能靠猜；`conflictingMembershipId` 为空表示
 * "冲突来自并发写入后的重查"（理论上不该发生，出现即说明加锁失效）。
 */
fun primaryMembershipConflict(
    studentId: Long,
    validFrom: java.time.LocalDate,
    conflictingMembershipId: Long?,
): Nothing = throw BizException(
    ErrorCode.PRIMARY_MEMBERSHIP_CONFLICT,
    "该学生在 $validFrom 已有未结束的主班归属，不能重复入主班：" +
        "studentId=$studentId、冲突归属=${conflictingMembershipId ?: "未知"}",
)

/**
 * 归属不存在 ⇒ `400 + 50002`。
 *
 * ⚠️ 与"这条归属不属于该学生/该班级"复用同一个码（见 [membershipPathMismatch]）：
 * 把两者分开等于给调用方一个"这个 id 在本租户下存在吗"的探测面；
 * `docs/API.md` §3.10 端点 50 的契约就把两者合并成 `50002`。
 *
 * 真实原因写进 message（给运维看，不给前端解析）。
 */
fun membershipNotFound(membershipId: Long): Nothing =
    throw BizException(
        ErrorCode.CLAZZ_MEMBERSHIP_NOT_FOUND,
        "班级归属不存在：membershipId=$membershipId",
    )

/**
 * 路径上的 `membershipId` 与命令的 `(studentId, fromClazzId)` 指向的不是同一条开放归属 ⇒ `400 + 50002`。
 *
 * 设计 EC3 校验 ⑩：端点的锚点是 `membershipId`，命令的锚点是 `(studentId, fromClazzId)`，
 * 两者**必须指向同一条**开放关系；不一致时**拒绝**，不猜测调用方想调哪一条
 * （猜错就是把 A 学生调出了他并不在的班）。
 */
fun membershipPathMismatch(
    membershipId: Long,
    studentId: Long,
    fromClazzId: Long,
): Nothing = throw BizException(
    ErrorCode.CLAZZ_MEMBERSHIP_NOT_FOUND,
    "路径 membershipId 与命令的 (studentId, fromClazzId) 不指向同一条开放归属：" +
        "membershipId=$membershipId、studentId=$studentId、fromClazzId=$fromClazzId",
)

/**
 * 关系已闭合 ⇒ `400 + 50004`（不变量 ⑥：闭合是**终态**）。
 *
 * 这里的"幂等"＝**不重复生效**（绝不覆盖既有 `validTo`、不重复发事件），
 * **不是**"重复请求返回成功"：`2026-10-10` 裁决保留「归属已关闭」码，
 * 因此 EC4 对已闭合关系的重复调用返回本码（`PLAN.md` §5 S3 验收 ⑦、`docs/API.md` §3.10 端点 51）。
 */
fun membershipAlreadyClosed(membershipId: Long, validTo: java.time.LocalDate?): Nothing =
    throw BizException(
        ErrorCode.MEMBERSHIP_ALREADY_CLOSED,
        "班级归属已结束，不能再操作：membershipId=$membershipId、validTo=$validTo",
    )

/**
 * 班级不存在（**读侧**口径，端点 53 名册）。
 *
 * 与写侧的 [clazzNotAssignable] 走**同一个码、同一句文案**：同一个事实（这个班级 id
 * 在本租户下查不到）不该因为"是读还是写"而对前端表现成两件事。单独起个名字，
 * 只是为了让读侧调用点不必读成"名册需要班级可入班"。
 */
fun clazzNotFound(clazzId: Long): Nothing = clazzNotAssignable(clazzId)

/**
 * 显式 `termId` 在本租户下不存在 ⇒ `400 + 20004`。
 *
 * 复用 org-structure 的 `ACADEMIC_TERM_NOT_FOUND`，理由同 [clazzNotAssignable]：
 * 班级列表（`clazz/api.md` §3.8）已经用这个码表达"学期不存在"，名册不能再造一个。
 *
 * ⚠️ 只有**显式传入**的 `termId` 才会走到这里：未传时由供应方按四级降级解析，
 * 解析结果一定落在某个真实学期上（最差回退该班起始学期），不存在"解析不出来"的情形。
 */
fun academicTermNotFound(termId: Long): Nothing =
    throw BizException(ErrorCode.ACADEMIC_TERM_NOT_FOUND, "学期不存在：termId=$termId")
