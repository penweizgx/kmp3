package com.kmpc.enrollment.application.command

import com.kmpc.enrollment.domain.student.StudentStatus
import com.kmpc.platform.domain.requireInvariant
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/*
 * enrollment 的写命令（Phase 3.1：EC1~EC7，本切片先交付 EC1）。
 *
 * ## 为什么命令元数据与幂等复用"班级那套"的形状
 *
 * `ClazzCommandMeta` / `ClazzCommandResult` 的形状（commandId + tenantId + actorId +
 * requestedAt + traceId；回执 = aggregateId + version + eventTypes）是**跨上下文一致**的调用约定：
 * `t_enrollment_command` 与 `t_clazz_command` 逐列同构，回执给客户端的 `version` 语义也一致
 * （插入 = 0，每次 UPDATE + 1，客户端拿它当下一次修改的 `expectedVersion`）。
 * 三个上下文各写一份**形状相同**的实现是刻意的：编解码器与幂等存储按上下文各自注册，
 * 抽公共基类的收益抵不过"改一处影响三个上下文的写路径"的风险（AGENTS.md 的边界纪律）。
 */

/**
 * 命令元数据：enrollment 全部命令（EC1~EC7）共用的调用上下文。
 *
 * `commandId` 是幂等键——**它是本上下文唯一的去重依据**（EC1 刻意不以姓名判重）。
 */
data class EnrollmentCommandMeta(
    val commandId: UUID,
    val tenantId: Long,
    val actorId: Long,
    val requestedAt: Instant,
    val traceId: String? = null,
) {
    init {
        requireInvariant(commandId != UUID(0, 0), "命令 commandId 不能为空")
        requireInvariant(tenantId > 0, "命令必须带租户 id")
        requireInvariant(actorId >= 0, "操作者 id 不能为负")
    }
}

/**
 * 命令处理成功后的回执；事件由基础设施在同一事务内送入 Outbox。
 *
 * [changedFields] 只有 EC7 更正（端点 56）会填：`studentId` / `version` / `eventTypes`
 * 都能从 `t_enrollment_command` 那三列重建，而"本次真正改了哪几项"是一份**命令级**的补充信息，
 * 重放时若给不出来（比如返回空表），同一 `commandId` 的第二次提交就会拿到与首次不同的回执——
 * 那正好违反"重复提交返回首次结果"（`docs/API.md` §3.10 共享口径）。
 * 因此它随首次回执一起落进 `t_enrollment_command.event_types` 那个 JSON 列（不新增列、不新增表）。
 */
data class EnrollmentCommandResult(
    val aggregateId: String,
    val version: Long,
    val eventTypes: List<String>,
    val changedFields: List<String> = emptyList(),
    /**
     * 本次命令**顺带创建**的家长联系人摘要；只有 EC1 建档（端点 48）会填。
     *
     * 与 [changedFields] 同理由：这一份是**命令级**补充信息，无法从当前库状态重算
     * （建档之后再来一条端点 58 的新增，读侧就分不出"哪几条是建档时一起录的"）。
     * 要守住"同一 `commandId` 重复提交返回首次结果"，它必须随首次回执一起落进
     * `t_enrollment_command.event_types` 那个 JSON 列（不新增列、不新增表）。
     */
    val relatedContacts: List<RegisteredGuardianContact> = emptyList(),
)

/**
 * 一次建档中被创建的家长联系人摘要（端点 48 回执的 `guardians[]`，也是重放时的原样返回）。
 *
 * 四项都是**该命令首次执行时**的值：`name`/`relation` 可空（未填），`phone` 已去首尾空白。
 */
data class RegisteredGuardianContact(
    val contactId: Long,
    val name: String? = null,
    val phone: String,
    val relation: String? = null,
)

/**
 * 建档请求里的一条家长联系人（R11/R12：至少一条、最多 5 条、请求内不得同号）。
 *
 * `name`/`relation` 的"空串 = 未填"归一口径与端点 58 完全一致
 * （`GuardianContact.create` 里的 `optionalGuardianText`），本文不再复述规则。
 */
data class NewGuardianContact(
    /** 姓名；`null` 或空白 = 未填。长度 ≤ `GuardianContact.MAX_NAME_LENGTH`。 */
    val name: String? = null,
    /** 联系电话（**必填**，严格 11 位手机号）。 */
    val phone: String,
    /** 与孩子的关系；`null` 或空白 = 未填。长度 ≤ `GuardianContact.MAX_RELATION_LENGTH`。 */
    val relation: String? = null,
)

/**
 * EC1 建档（`docs/API.md` §3.10 端点 48）。
 *
 * 请求体**只有**三项业务字段：v4 不接受 `status` 与学籍号（Q11 裁决：不引入学籍号）。
 * 它们**不在** API 层的请求 DTO 上声明，因此请求里多带的同名字段会被 Jackson 忽略
 * （Spring Boot 默认 `FAIL_ON_UNKNOWN_PROPERTIES=false`，与"未声明的查询参数被静默忽略"
 * 是同一套平台口径）——**不是**报 `90001`。缺字段与多字段的语义差别见
 * `docs/API.md` §3.10 的 48 节（S1 文档收尾时同步订正措辞）。
 */
data class RegisterStudentCmd(
    val meta: EnrollmentCommandMeta,
    /** 姓名（必填，非空白；长度 ≤ [com.kmpc.enrollment.domain.student.Student.MAX_NAME_LENGTH]）。 */
    val name: String,
    /** 性别；`null` = 未填。自由文本，不做性别枚举（v4 不引入性别字典）。 */
    val gender: String? = null,
    /** 出生日期；`null` = 未填。**未来日期拒绝**（业务今天由应用层从 `Clock` 取）。 */
    val birthDate: LocalDate? = null,
    /**
     * 建档时一并录入的家长联系人（**至少一条、最多 5 条**，请求内不得同号）。
     *
     * 2026-10-15 增量二（`GUARDIAN-PLAN.md` §16）：维护者要求"新生建档时必须至少录入一个联系人"。
     * 它与学籍**同一事务**创建（EE1 + EE8×N），任一条非法 ⇒ 整个建档回滚。
     * 这里**不给默认值**：默认空表等于给"忘记带联系人"的调用方留一条静默绕过 R11 的路，
     * 让编译器把每个构造点都逼到台面上正是这条规则的意图。
     */
    val guardians: List<NewGuardianContact>,
)

/**
 * 一次建档最多录入的家长联系人条数（R12）。
 *
 * 建档场景的现实值是 1~2 位；定上限是为了不让请求体变成一个无界输入。
 * 它**只约束建档这一条路径**：建档之后仍可用端点 58 追加任意条（所以要放宽只改这个常量）。
 */
const val MAX_REGISTER_GUARDIANS = 5

/**
 * "同名同生日的既有**已离校**学籍"提示（非错误）。
 *
 * ## 它为什么是提示而不是拒绝
 *
 * 同名同生日是**合法情形**：幼儿园里两个"张伟 2020-03-01"完全可能同时存在，
 * 拒绝会让第二个孩子建不上档。而复学/转学回来的孩子恰好命中自己的旧档案时，
 * 系统也不该替他决定"复用旧档"——那是教务的判断（`PLAN.md` §4.1）。
 *
 * 因此这里只把**事实**回给操作人：`studentId` 让他能去核实，是否复用由人决定
 * （3.1 不做"复用/合并"命令，见 Q8/Q10 的范围切割）。
 */
data class DuplicateLeftHint(
    val studentId: Long,
    val name: String,
    val birthDate: LocalDate?,
)

/**
 * EC1 的成功回执。
 *
 * ## `duplicateLeftHint` 为什么不在幂等记录里
 *
 * 同一 `commandId` 重放时，前三个字段由 `t_enrollment_command` 存下的骨架重建
 * （`aggregateId` / `version` / `eventTypes`），而提示是**由读侧现算**的：
 * 它查的是"该租户下 `(姓名, 出生日期)` 相同且状态为 `LEFT` 的学籍"，
 * 而本命令刚刚创建的那一条是 `ACTIVE`，**不在这批结果里** ⇒ 重放两次得到同一个提示。
 *
 * 反过来若把它塞进幂等记录，就得在 `t_enrollment_command` 上多加一个只为提示存在的列，
 * 而"重放必须给出与首次相同的回执"这条纪律真正要守的是 `studentId`/`version`
 * （客户端拿 `version` 去改这个学生，拿 `studentId` 去后续入班）——提示缺一次只是少一条建议。
 * 这个取舍在 S1 的真库用例里被钉住（重放断言含提示）。
 */
data class RegisterStudentResult(
    val studentId: Long,
    val status: StudentStatus,
    /** 回执版本 = 库里那一行的 `opt_version`（插入 ⇒ 0）。 */
    val version: Long,
    /** 长度 = `1 + guardians.size`（1 条 EE1 + N 条 EE8）；前端不要把它当常量。 */
    val eventTypes: List<String>,
    /**
     * 建档时一并创建的联系人摘要（R13）；与 `studentId`/`version` 同级——
     * 它由 `t_enrollment_command` 落库的 `relatedContacts` 重建，**重放逐字一致**。
     */
    val guardians: List<RegisteredGuardianContact> = emptyList(),
    val duplicateLeftHint: DuplicateLeftHint? = null,
)

/** 命令名（写进 `t_enrollment_command.command_name`，**是运维排查的第一现场，改名要当契约变更**）。 */
/**
 * EC5 离校（`docs/API.md` §3.10 端点 52）。
 *
 * ## 一个命令、两类事实、一个事务
 *
 * 学籍迁移（`ACTIVE` → `LEFT`，1 条 EE2）与 N 条归属的级联关闭（N 条 EE5）必须**同一事务**完成：
 * 只关一半就会留下"学生已离校但仍有一条开放归属"（结班守卫、名册分别只看其中一半而各自成立）。
 *
 * ## [leftDate] 是业务日，不是"今天"
 *
 * 它同时是被关闭关系的 `validTo` **上界**（应用层取 `min(leftDate, 班级生效结束日)`）。
 * 必填——"默认今天"会让补录历史离校变得不可能，且同一份请求在不同日期跑出不同结果。
 */
data class LeaveSchoolCmd(
    val meta: EnrollmentCommandMeta,
    val studentId: Long,
    val leftDate: LocalDate,
    val reason: String,
)

/**
 * EC5 回执（端点 52 的 `data`）。
 *
 * [closedMemberships] 是**多条**：一次离校关掉该学生在本租户下的全部开放关系。
 * [eventTypes] 的长度 = `1 + closedMemberships.size`（1 条 EE2 + N 条 EE5）——
 * 这是 3.1 里唯一"事件条数随数据变化"的回执，前端不要把它当常量。
 *
 * [version] 是**学籍那一行**的 `opt_version`（离校是更新既有行，不是新建 ⇒ 不会恒为 0）。
 */
data class LeaveSchoolResult(
    val studentId: Long,
    val status: StudentStatus,
    val leftDate: LocalDate,
    val version: Long,
    val eventTypes: List<String>,
    val closedMemberships: List<ClosedMembership>,
)

/** 一次离校中被关闭的归属（端点 52 回执的 `closedMemberships[]`）。 */
data class ClosedMembership(
    val membershipId: Long,
    val clazzId: Long,
    /** **实际**写入的结束日 = `min(leftDate, 班级生效结束日)`，未必等于请求里的 [LeaveSchoolCmd.leftDate]。 */
    val validTo: LocalDate,
)

/**
 * EC7 更正档案（`docs/API.md` §3.10 端点 56）。
 *
 * ## 三个可空字段 + 两个清空标志
 *
 * `name` / `gender` / `birthDate` 为 `null` = **本次不修改**；要清空 `gender` / `birthDate`
 * 必须用 [clearGender] / [clearBirthDate]（"未提供"与"清空"必须能区分，见 `PLAN.md` §4.3-EC7）。
 * `clearXxx = true` 与对应值同时给 ⇒ 自相矛盾，聚合里拒绝。
 *
 * ## 这里没有 `status` / 学籍号
 *
 * 状态迁移的唯一入口是 EC5（离校）与 EC1（建档即在校）；学籍号一经建档不可改（Q11）。
 * 请求里出现它们的处理在 API 层：端点 56 **显式拒绝**（`400 + 90001`），
 * 与端点 48/52"未知字段被 Jackson 静默忽略"不同——契约（§3.10 的 56 节）对这两个端点
 * 的要求本来就不同，见 `ReviseStudentRequest` 的 KDoc。
 */
data class ReviseStudentCmd(
    val meta: EnrollmentCommandMeta,
    val studentId: Long,
    val name: String? = null,
    val gender: String? = null,
    val birthDate: LocalDate? = null,
    val clearGender: Boolean = false,
    val clearBirthDate: Boolean = false,
    /** 更正原因（必填，进 EE7，供追溯与审计）。 */
    val reason: String,
)

/**
 * EC7 回执（端点 56 的 `data`）。
 *
 * [changedFields] 取值是 `name` / `gender` / `birthDate` 的非空子集（见
 * [com.kmpc.enrollment.domain.student.Student.FIELD_NAME] 等常量），必定非空——
 * 没有实际变化的更正会被拒（不会产生"改了但什么都没变"的回执）。
 *
 * [version] 是**学籍那一行**的 `opt_version`（更正是更新既有行 ⇒ 不会恒为 0）。
 */
data class ReviseStudentResult(
    val studentId: Long,
    val changedFields: List<String>,
    val version: Long,
    val eventTypes: List<String>,
)

object EnrollmentCommandNames {

    /** EC1 建档。 */
    const val REGISTER_STUDENT = "EC1_REGISTER_STUDENT"

    /** EC2 入班（S2）。 */
    const val ASSIGN_STUDENT = "EC2_ASSIGN_STUDENT"

    /** EC3 调班（S3）。 */
    const val TRANSFER_STUDENT = "EC3_TRANSFER_STUDENT"

    /** EC4 移出（S3）。 */
    const val REMOVE_STUDENT = "EC4_REMOVE_STUDENT"

    /** EC5 离校（S4）。EC6 到期收口**不用**幂等预留（天然幂等），因此没有命令名。 */
    const val LEAVE_SCHOOL = "EC5_LEAVE_SCHOOL"

    /** EC7 更正档案（S5）。 */
    const val REVISE_STUDENT = "EC7_REVISE_STUDENT"

    /** EC8 新增家长联系人（Phase 3.1 增量，`enroll:guardian:manage`）。 */
    const val ADD_GUARDIAN_CONTACT = "EC8_ADD_GUARDIAN_CONTACT"

    /** EC9 更正家长联系人。 */
    const val REVISE_GUARDIAN_CONTACT = "EC9_REVISE_GUARDIAN_CONTACT"

    /** EC10 删除家长联系人（**终态写**：重复提交含同 `commandId` ⇒ 50005）。 */
    const val REMOVE_GUARDIAN_CONTACT = "EC10_REMOVE_GUARDIAN_CONTACT"
}
