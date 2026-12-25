package com.kmpc.staffing.domain.employee

import com.kmpc.contracts.vo.TeachingType
import com.kmpc.platform.domain.DomainEvent
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/*
 * staffing 的领域事件（**租户事件**：写 `t_outbox_event_<tenantId>`，需要租户上下文）。
 *
 * 事件类型名是**落库格式的一部分**，集中登记在 `StaffingAutoConfiguration` 的伴生对象里，
 * 不随类名重构漂移。
 *
 * 字段纪律（ADR-0003）：事件负载要能独立支撑读模型重建，因此带上重建所需的事实
 * （如员工姓名、手机号、单位、挂载清单），而不是只带"变了哪个 id"。
 *
 * ⚠️ **v3 破坏性变更（2026-09-22）**：E1 增档案字段、E2 从"只有姓名"扩为**档案全集**、
 * E3 **删掉班级维度**（任教改由 E8/E9 承载）。事件类型名不变，但负载形状变了；
 * 历史发件箱里的旧 JSON 仍能被反序列化（缺失字段取 data class 默认值），
 * 但**读模型不能用旧事件重建新字段**——需要重建时以聚合表为准。
 */

/** E1 `EmployeeOnboardedEvt`：员工建档（入职）。 */
data class EmployeeOnboardedEvt(
    override val eventId: UUID = UUID.randomUUID(),
    override val aggregateId: String? = null,
    override val occurredAt: Instant = Instant.now(),
    val tenantId: Long = 0,
    val name: String = "",
    /** 手机号（人事联系事实；租户内唯一）。 */
    val phone: String = "",
    /** 性别；null 表示未填写。 */
    val gender: Gender? = null,
    /** 身份证号（明文）；null 表示未填写。读模型负责展示脱敏。 */
    val idCardNo: String? = null,
    /** 居住地址。 */
    val address: String? = null,
    /** 所属单位 id（总部或校区）。 */
    val unitId: Long = 0,
    val departmentIds: Set<Long> = emptySet(),
    val roleCodes: Set<String> = emptySet(),
    val onboardedAt: Instant = Instant.now(),
) : DomainEvent {
    companion object {
        /** 从档案与挂载构造（避免每个调用点各拼一次字段列表）。 */
        fun from(
            aggregateId: String,
            tenantId: Long,
            profile: EmployeeProfile,
            unitId: Long,
            departmentIds: Set<Long>,
            roleCodes: Set<String>,
        ): EmployeeOnboardedEvt = EmployeeOnboardedEvt(
            aggregateId = aggregateId,
            tenantId = tenantId,
            name = profile.normalizedName,
            phone = profile.phone,
            gender = profile.gender,
            idCardNo = profile.idCardNo,
            address = profile.address,
            unitId = unitId,
            departmentIds = departmentIds,
            roleCodes = roleCodes,
            onboardedAt = profile.onboardedAt,
        )
    }
}

/**
 * E2 `EmployeeProfileChangedEvt`：员工改档。
 *
 * 负载是**变更后的档案全集**（不是差分）：读模型按"最后一条即现状"重建，无需回放差分。
 * v2 的 E2 只带 `name`，那是"本阶段只有姓名可改"的产物。
 */
data class EmployeeProfileChangedEvt(
    override val eventId: UUID = UUID.randomUUID(),
    override val aggregateId: String? = null,
    override val occurredAt: Instant = Instant.now(),
    val name: String = "",
    val phone: String = "",
    val gender: Gender? = null,
    val idCardNo: String? = null,
    val address: String? = null,
    val onboardedAt: Instant = Instant.now(),
    val changedAt: Instant = Instant.now(),
) : DomainEvent {
    companion object {
        fun from(aggregateId: String, profile: EmployeeProfile, changedAt: Instant): EmployeeProfileChangedEvt =
            EmployeeProfileChangedEvt(
                aggregateId = aggregateId,
                name = profile.normalizedName,
                phone = profile.phone,
                gender = profile.gender,
                idCardNo = profile.idCardNo,
                address = profile.address,
                onboardedAt = profile.onboardedAt,
                changedAt = changedAt,
            )
    }
}

/**
 * E3 `EmployeeOrgAssignedEvt`：组织挂载变更（调岗或调整部门）。
 *
 * `dropped*` 字段只在**调岗**时非空，用于如实记录"哪些挂载被清掉了"：
 * 调岗必须清空原单位下的部门（否则留下不满足"下属"不变量的行），
 * 而静默丢弃是无声的数据损失——事件里说明白，读模型与审计才有据可查。
 *
 * ⚠️ v3 删掉了 `clazzIds` / `droppedClazzIds`：班级任教不再是"挂载"，
 * 而由 [TeachingAssignedEvt] / [TeachingReleasedEvt] 承载。调岗也不再影响任教段。
 */
data class EmployeeOrgAssignedEvt(
    override val eventId: UUID = UUID.randomUUID(),
    override val aggregateId: String? = null,
    override val occurredAt: Instant = Instant.now(),
    val unitId: Long = 0,
    val departmentIds: Set<Long> = emptySet(),
    val changedAt: Instant = Instant.now(),
    val droppedDepartmentIds: Set<Long> = emptySet(),
) : DomainEvent

/**
 * E4 `EmployeeRolesChangedEvt`：员工**显式**角色集合变更（授予/撤销后都发，负载是变更后的全集）。
 *
 * 只含显式角色：任教派生的角色不在负载里（它们由 E8/E9 驱动读模型重算）。
 */
data class EmployeeRolesChangedEvt(
    override val eventId: UUID = UUID.randomUUID(),
    override val aggregateId: String? = null,
    override val occurredAt: Instant = Instant.now(),
    /** 变更后的**显式**角色 code 全集（读模型按"最后一条即现状"重建，无需回放差分）。 */
    val roleCodes: Set<String> = emptySet(),
    val changedAt: Instant = Instant.now(),
) : DomainEvent

/** E5 `EmployeeResignedEvt`：员工注销（离职）。 */
data class EmployeeResignedEvt(
    override val eventId: UUID = UUID.randomUUID(),
    override val aggregateId: String? = null,
    override val occurredAt: Instant = Instant.now(),
    val reason: String? = null,
    val resignedAt: Instant = Instant.now(),
) : DomainEvent

/**
 * E8 `TeachingAssignedEvt`：员工被分配到某班级任教（某类型）。
 *
 * 跨上下文消费方：attendance（教师可见范围）。发布走租户发件箱。
 */
data class TeachingAssignedEvt(
    override val eventId: UUID = UUID.randomUUID(),
    override val aggregateId: String? = null,
    override val occurredAt: Instant = Instant.now(),
    /** 任教班级。 */
    val clazzId: Long = 0,
    /** 任教类型（班主任 / 普通老师 / 生活老师）。 */
    val type: TeachingType = TeachingType.TEACHER,
    /** 任教起始日期。 */
    val fromDate: LocalDate = LocalDate.EPOCH,
    val assignedAt: Instant = Instant.now(),
) : DomainEvent

/**
 * E9 `TeachingReleasedEvt`：任教段被解除（截断或物理移除）。
 *
 * `physicallyRemoved = true` 表示这一段被**物理移除**（当日建立当日撤销），
 * 读模型据此删除该行；否则按 `releasedEndDate` 截断。
 */
data class TeachingReleasedEvt(
    override val eventId: UUID = UUID.randomUUID(),
    override val aggregateId: String? = null,
    override val occurredAt: Instant = Instant.now(),
    val clazzId: Long = 0,
    val type: TeachingType = TeachingType.TEACHER,
    /** 截断到哪一天；物理移除时为 null。 */
    val releasedEndDate: LocalDate? = null,
    val physicallyRemoved: Boolean = false,
    val releasedAt: Instant = Instant.now(),
) : DomainEvent

/**
 * E10 `EmployeeDeletedEvt`：员工被**彻底删除**（软删 + 级联）。
 *
 * 这是本上下文的第一个删除事件（v2 只有 `resign`，没有删除入口）。
 * `directlyDeleted = true` 表示走了"建档 1 小时内直接删除"的路径（未经过注销），
 * 审计上必须能区分——否则"这个人有没有被注销过"就答不出来。
 */
data class EmployeeDeletedEvt(
    override val eventId: UUID = UUID.randomUUID(),
    override val aggregateId: String? = null,
    override val occurredAt: Instant = Instant.now(),
    val deletedAt: Instant = Instant.now(),
    /** 是否跳过了注销（建档 1 小时内的直接删除）。 */
    val directlyDeleted: Boolean = false,
    /** 被级联截断的开放任教段数（供审计核对"删掉的人带过几个班"）。 */
    val truncatedTeachings: Int = 0,
    val reason: String? = null,
) : DomainEvent
