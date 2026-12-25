package com.kmpc.enrollment.application.command

import com.kmpc.enrollment.domain.membership.MembershipType
import java.time.LocalDate

/*
 * 归属侧命令（EC2~EC6）。本文件按切片顺序追加，**不重排、不改名**已有 DTO：
 * 它们与 `docs/API.md` §3.10 的已发布契约逐字段对应，改一个字段名就是改对外契约。
 *
 * 落点：S2＝EC2（入班）、S3＝EC3（调班）/EC4（移出）、S4＝EC6（到期收口）。
 * EC5（离校）是**学籍侧**命令（它改的是 `Student` 的状态），因此它的 DTO 在 `Commands.kt`。
 *
 * 元数据与回执形状刻意沿用 [EnrollmentCommandMeta] / [EnrollmentCommandResult]，
 * 不因为"多了一个聚合"就发明第二套信封。
 */

/**
 * EC2 入班（`docs/API.md` §3.10 端点 49）。
 *
 * ## 字段就是契约，不推导
 *
 * | 字段 | 说明 |
 * |---|---|
 * | [membershipType] | **必填且由调用方显式传入**：主班/辅助班不是服务端能猜的事（见 [MembershipType]） |
 * | [validFrom] | 生效日（含）。**必填**——"默认今天"会让同一份请求在不同日期跑出不同结果 |
 * | [gradeOverride] | 展示用覆盖值，可空；**不参与任何守卫** |
 */
data class AssignStudentCmd(
    val meta: EnrollmentCommandMeta,
    val studentId: Long,
    val clazzId: Long,
    val membershipType: MembershipType,
    val validFrom: LocalDate,
    val gradeOverride: String? = null,
)

/**
 * EC2 回执（端点 49 的 `data`）。
 *
 * [clazzName] / [campusId] 是**读侧派生**的班级快照（来自 `ClazzBrief`），不是归属自己存的列；
 * [validTo] 在 S2 恒为 `null`（新建一律开放），字段仍然下发——前端的"仍在班/已结束"
 * 判据必须统一是"`validTo` 是否为空"，而不是"这个字段在不在"。
 */
data class AssignStudentResult(
    val membershipId: Long,
    val studentId: Long,
    val clazzId: Long,
    /** 班级展示名（组织上下文派生，见 `ClazzBrief.displayName`）。 */
    val clazzName: String,
    val campusId: Long,
    val membershipType: MembershipType,
    val validFrom: LocalDate,
    /** `null` = 仍然开放。 */
    val validTo: LocalDate?,
    val version: Long,
    val eventTypes: List<String>,
)

/**
 * EC3 调班（`docs/API.md` §3.10 端点 50）。
 *
 * ## 两个锚点都必须给
 *
 * [membershipId] 是**端点的锚点**（路径参数），`(studentId, fromClazzId)` 是**设计的锚点**
 * （命令骨架就是这么定的）。两者必须指向**同一条开放归属**，不一致 ⇒ 拒绝（`50002`）：
 * 只凭 `membershipId` 定位、或只凭 `(studentId, fromClazzId)` 定位，都会在客户端传错时
 * 悄悄调走"另一个学生/另一个班"的关系。
 *
 * ## 为什么没有 `membershipType`
 *
 * 目标关系**继承源关系**的类型（设计 EC3 校验 ⑤）：请求里不接受这个字段，
 * 免得多出一个"把主班调成辅助班"的入口（那是另一件事，不在 3.1）。
 */
data class TransferStudentCmd(
    val meta: EnrollmentCommandMeta,
    val membershipId: Long,
    val studentId: Long,
    val fromClazzId: Long,
    val toClazzId: Long,
    val effectiveFrom: LocalDate,
    val reason: String,
)

/**
 * EC3 回执（端点 50 的 `data`）：**一端一条**，同时回显源与目标。
 *
 * [sourceValidTo] 与 [targetValidFrom] 保证"无空档、无重叠"这件事在回执里自证：
 * `targetValidFrom == sourceValidTo + 1 天`（闭区间相邻）。
 * [membershipType] 是**两条关系共同的**类型（继承，见 [TransferStudentCmd]）。
 */
data class TransferStudentResult(
    val sourceMembershipId: Long,
    /** 源关系被写成的结束日 = `effectiveFrom − 1 天`。 */
    val sourceValidTo: LocalDate,
    val targetMembershipId: Long,
    /** 目标关系的生效日 = 命令的 `effectiveFrom`。 */
    val targetValidFrom: LocalDate,
    val membershipType: MembershipType,
    /** 目标关系的版本（新行 ⇒ `0`）。 */
    val version: Long,
    val eventTypes: List<String>,
)

/**
 * EC4 移出（`docs/API.md` §3.10 端点 51）。
 *
 * [validTo] 是**业务结束日**（闭区间，允许补录历史：可以早于今天）。
 * 操作日不进命令——它由服务端按 `BusinessClock` 取当天，客户端无权决定"哪天做的这件事"。
 */
data class RemoveStudentCmd(
    val meta: EnrollmentCommandMeta,
    val membershipId: Long,
    val validTo: LocalDate,
    val reason: String,
)

/**
 * EC4 回执（端点 51 的 `data`）：**业务日与操作日都回显**。
 *
 * [validTo] = 命令给的业务结束日；[closeDate] = 服务端取的操作日。二者可以不同
 * （补录历史结束日时 `validTo` 早于 [closeDate]），前端不能把它们当成同一个日期用。
 */
data class RemoveStudentResult(
    val membershipId: Long,
    val validTo: LocalDate,
    /** 操作日（服务端业务时钟的今天）。 */
    val closeDate: LocalDate,
    val version: Long,
    val eventTypes: List<String>,
)

/** EC6 单次收口的契约缺省上限（`docs/API.md` §3.10 端点 55）。 */
const val DEFAULT_EXPIRE_LIMIT: Int = 1000

/**
 * EC6 到期收口（`docs/API.md` §3.10 端点 55）。
 *
 * ## 是一条**显式命令**，不是事件监听器
 *
 * 触发者是定时任务或运维轮询（调度器默认关闭，DEV-PLAN Q12）；领域侧没有对应事件——
 * "班级的结束学期到了"不是谁的动作。所以收口只能被**显式请求**驱动。
 *
 * ## 候选集由班级派生，不由归属自己决定
 *
 * 归属表里只有 `validTo`；"这个班什么时候结束"在班级侧（`endTermId` → 学期 `toDate`）。
 * 因此候选 = `validTo` 为空 **且** 班级 `endTermId` 已设定 **且** `endTermId.toDate < asOfDate`；
 * `endTermId` 为空的班级**不参与**（"未定结束"就是没有上界）。
 *
 * ## [limit] 与分片
 *
 * 单次 ≤ [limit]（缺省 [DEFAULT_EXPIRE_LIMIT]）；候选更多时调用方用同一个 [asOfDate] 多跑几次
 * （游标分批，见 `ClazzMembershipRepository.findOpenAfter`），直到 `expiredCount == 0`。
 *
 * ## [dryRun]
 *
 * 只回候选集、**不写库**：上线前先看"这一批会动哪些关系"，与 `scripts/` 下那些带
 * `--dry-run` 的迁移脚本同一习惯。
 */
data class ExpireMembershipsCmd(
    val meta: EnrollmentCommandMeta,
    val asOfDate: LocalDate,
    val limit: Int = DEFAULT_EXPIRE_LIMIT,
    val dryRun: Boolean = false,
)

/**
 * EC6 回执（端点 55 的 `data`）。
 *
 * [expired] / [skipped] 是**明细**而不只是计数：收口是运维动作，出问题时必须能逐条回答
 * "这一批到底动了谁"。`dryRun` 时 [expired] 就是候选集本身（此时没有任何写入）。
 */
data class ExpireMembershipsResult(
    val asOfDate: LocalDate,
    val dryRun: Boolean,
    val expiredCount: Int,
    val skippedCount: Int,
    val expired: List<ExpiredMembership>,
    val skipped: List<SkippedMembership>,
)

/** 一次收口中被补齐事实的归属（端点 55 回执的 `expired[]`）。 */
data class ExpiredMembership(
    val membershipId: Long,
    val studentId: Long,
    val clazzId: Long,
    /** 写入的结束日 = 班级的生效结束日（业务日）。 */
    val validTo: LocalDate,
)

/**
 * 候选集中被**跳过**的归属（端点 55 回执的 `skipped[]`）。
 *
 * 跳过而不是报错：收口是批量动作，一条不自洽的历史数据不该让整批失败；
 * 但也不能静默改写成合法区间（那是在数据里写假话），所以原样留在回执里等人处理。
 */
data class SkippedMembership(
    val membershipId: Long,
    /** 面向操作人的原因文案（不是给机器判定的码）。 */
    val reason: String,
)
