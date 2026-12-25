package com.kmpc.enrollment.api

import com.kmpc.enrollment.domain.membership.MembershipType
import java.time.LocalDate
import java.util.UUID

/*
 * enrollment 的班级归属入参（`docs/API.md` §3.10 端点 49 / 50 / 51 / 55）。
 *
 * ## `membershipType` 是必填的枚举，**服务端不推导**
 *
 * 契约逐字写明"必须显式传入"：主班与辅助班影响的是不变量 ② 的判定
 * （主班不得重叠、辅助班只能与主班并行），让服务端"看情况猜一个"会把
 * 一件需要人决定的事变成一条隐式规则，而猜错的后果是**拒绝一次合法操作**
 * 或者**放过一次主班冲突**，两种都只在期末才被发现。
 *
 * Jackson 把 JSON 字符串（`"PRIMARY"` / `"AUXILIARY"`）反序列化成枚举；
 * 传了别的值 ⇒ 反序列化失败 ⇒ 平台统一映射成 400 + `90001`（参数非法），
 * 与本项目其它枚举入参（如 `ClazzType`）行为一致。
 *
 * ## `gradeOverride` 只是"携带"，任何守卫都不得读它
 *
 * 契约写"仅展示、不参与派生"。它在库里落一列（`grade_override`），
 * 但**不参与**年级/展示名的派生——派生一律由读模型按学期与在读期算。
 *
 * ## 出参直接复用应用层类型
 *
 * [com.kmpc.enrollment.application.command.AssignStudentResult] 就是契约载荷，
 * 理由与 `StudentDtos.kt` 的文件头一致（两处字段列表迟早漂移）。
 */

/**
 * 学生入班请求（`docs/API.md` §3.10 端点 49）。
 *
 * `validFrom` 是**业务日期**（归属从哪一天起有效），不是"什么时候录的系统"；
 * 契约允许它早于今天（补录历史），但不允许落在目标班级在读期之外。
 */
data class AssignStudentRequest(
    val studentId: Long,
    val clazzId: Long,
    val membershipType: MembershipType,
    val validFrom: LocalDate,
    /** 年级覆盖值（可空；仅展示，不参与派生，见文件头 KDoc）。 */
    val gradeOverride: String? = null,
    /** 幂等键：同一 `commandId` 重放返回首次结果（`docs/API.md` §3.10）。 */
    val commandId: UUID,
    /** 链路追踪 id（可选，仅用于排查；不在契约必填字段表里）。 */
    val traceId: String? = null,
)

/**
 * 学生调班请求（`docs/API.md` §3.10 端点 50）。
 *
 * ## 为什么**没有** `membershipType`
 *
 * 调班不改变归属的类型：源关系是主班 ⇒ 目标关系也是主班（不变量 ② 的判定必须连续）。
 * 让客户端"顺便选一个类型"会留下一条把主班悄悄降级成辅助班的路径，而辅助班不参与
 * 主班重叠判定 ⇒ 两个班都以为自己是主班。类型一律**继承源关系**。
 *
 * ## 两个定位锚点
 *
 * 路径上的 `membershipId` 与请求体里的 `(studentId, fromClazzId)` 必须指向**同一条归属**，
 * 否则 ⇒ 400 + `50002`（不猜、不任选一个）。多带 `studentId`/`fromClazzId` 是为了让
 * 客户端在"调错关系"时立刻被拒，而不是等到期末名册对不上。
 */
data class TransferStudentRequest(
    val studentId: Long,
    val fromClazzId: Long,
    val toClazzId: Long,
    /** 调班生效的**业务日期**：源关系 `validTo = effectiveFrom − 1 天`、目标 `validFrom = effectiveFrom`。 */
    val effectiveFrom: LocalDate,
    val reason: String,
    /** 幂等键：同一 `commandId` 重放返回首次结果（`docs/API.md` §3.10）。 */
    val commandId: UUID,
    /** 链路追踪 id（可选，仅用于排查）。 */
    val traceId: String? = null,
)

/**
 * 学生移出请求（`docs/API.md` §3.10 端点 51）。
 *
 * ## 业务日与操作日是两个日期
 *
 * [validTo] 是关系的**业务结束日**（闭区间，允许补录历史：可以早于今天），
 * 而事件与回执里的 `closeDate` 是**操作日**（服务端取业务今天），两者可以不同。
 *
 * ## 已闭合关系不是幂等成功
 *
 * 端点 51 对**已闭合**关系一律返回 400 + `50004`：「幂等」在这里的含义是
 * **不重复生效**（绝不覆盖既有 `validTo`、不重复发事件），不是"重复请求返回成功"。
 * 因此 `commandId` 只保护"同一次移出被重试"，不保护"对同一关系移出两次"。
 */
data class RemoveStudentRequest(
    /** 业务结束日（闭区间；不得早于源关系的 `validFrom`，也不得晚于班级在读期末）。 */
    val validTo: LocalDate,
    val reason: String,
    /** 幂等键：同一 `commandId` 重放返回首次结果。 */
    val commandId: UUID,
    /** 链路追踪 id（可选，仅用于排查）。 */
    val traceId: String? = null,
)

/**
 * 到期收口请求（`docs/API.md` §3.10 端点 55）。
 *
 * ## 三个字段各自的作用
 *
 * - [asOfDate]：**唯一的时间上下文**。候选集 = "班级结束学期已经过去"（`endTermId` 已设定且其
 *   `toDate < asOfDate`）且 `validTo` 仍为空的归属。`endTermId` 为空的班级**不参与**——
 *   没有上界就没有"到期"。
 * - [limit]：本次最多收口多少条（缺省 `null` ⇒ 服务端取 [DEFAULT_EXPIRE_LIMIT] = 1000）。
 *   候选超过上限时**分片执行**（同一端点再调一次即可：已闭合的行不再出现在开放集里，
 *   所以每次调用都向前推进）。
 * - [dryRun]：`true` 只回候选集、不写库不发事件（拿来做"这次会动多少条"的预演）。
 *   预览同样受 [limit] 约束。
 *
 * ## `commandId` 不是幂等键
 *
 * EC6 的效果天然幂等（已经结束的归属不会再被写一次、也不会再发一次事件），
 * 因此这里**没有**幂等预留：同一 `commandId` 重放与换一个 `commandId` 重跑完全等价，
 * 重复收口只返回"没有可收口的"而不是 400。`commandId` 只作审计与追踪。
 * 这与端点 48/49/50（重放返回首次回执）和 51/52（终态一律 `50004`）都不同，
 * 是三种里最彻底的一种"重放安全"。
 */
data class ExpireMembershipsRequest(
    val asOfDate: LocalDate,
    val limit: Int? = null,
    val dryRun: Boolean? = null,
    /** 审计与追踪用（本端点**不**用它做幂等判定，见上方 KDoc）。 */
    val commandId: UUID,
    /** 链路追踪 id（可选，仅用于排查）。 */
    val traceId: String? = null,
)
