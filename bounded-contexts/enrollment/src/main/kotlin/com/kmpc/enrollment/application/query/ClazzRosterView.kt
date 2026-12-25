package com.kmpc.enrollment.application.query

import com.kmpc.enrollment.domain.membership.MembershipEffectiveStatus
import com.kmpc.enrollment.domain.membership.MembershipType
import java.time.LocalDate

/*
 * 班级名册（端点 53 / RM5）的读侧形状。
 *
 * 与 `StudentPage.kt` 同一取舍：视图类型住在应用层，API 层只做"协议 ↔ 查询"的翻译。
 * 契约见 `docs/API.md` §3.10 端点 53；字段口径见 `query-readmodels.md` §7。
 */

/**
 * 名册明细行。
 *
 * ## `studentName` 可空是刻意的
 *
 * 它来自学籍表。归属行存在、学籍行查不到（数据破损或被并发删除）时，这一行**仍然返回**、
 * `studentName` 为 `null`：名册的价值就在于"如实反映班级里有什么"，把证据静默丢掉会让
 * 运维看到一份比事实更少的名册——那正是这类工具最不该做的事。
 *
 * ## `effectiveEndDate` 与 `effectiveStatus` 都是派生值，不落库
 *
 * - [effectiveEndDate] = `min(validTo, 班级生效结束日)`，两者皆空 ⇒ `null`（开放且未定结束）；
 * - [effectiveStatus] 按 `asOfDate` 派生，`ENDED` **不代表已经收口**（关系行可能还开着
 *   `validTo == null`，等 EC6 收口）——契约明写这一点，前端不得把它显示成"已结束"。
 */
data class ClazzRosterItem(
    val membershipId: Long,
    val studentId: Long,
    val studentName: String?,
    val clazzId: Long,
    val membershipType: MembershipType,
    val validFrom: LocalDate,
    val validTo: LocalDate?,
    val gradeOverride: String?,
    val effectiveEndDate: LocalDate?,
    val effectiveStatus: MembershipEffectiveStatus,
)

/**
 * 名册的完整载荷。
 *
 * ## 两个计数**永不合并**
 *
 * [primaryCount] 与 [auxiliaryCount] 分别计数（§2.3 / §7.2）：一个学生可以同时是某班的
 * 主班学生与另一班的辅助班学生，合成一个"人数"会让"这个班到底几个人"无法回答。
 * 两者都**只数 `effectiveStatus == ACTIVE` 的行**：班级已到期的老关系留在明细里是为了
 * 提醒收口，不该再占人数。
 *
 * ## [asOfDate] 是**实际使用**的时点，不是请求原文
 *
 * 显式传 `termId` 时横截面固定为该学期最后一天（H5），此时回显的是那个最后一天；
 * 否则就是请求里的 `asOfDate`（未传 = 业务今天）。前端据此解释"这两个人数是哪天的"。
 */
data class ClazzRosterView(
    val clazzId: Long,
    val clazzName: String,
    val asOfDate: LocalDate,
    val resolvedTermId: Long,
    val primaryCount: Int,
    val auxiliaryCount: Int,
    val items: List<ClazzRosterItem>,
)
