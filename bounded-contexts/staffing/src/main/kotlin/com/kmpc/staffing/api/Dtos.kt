package com.kmpc.staffing.api

import com.kmpc.contracts.vo.TeachingType
import com.kmpc.staffing.application.command.AccountLinkResult
import com.kmpc.staffing.application.query.EmployeeView
import com.kmpc.staffing.application.query.NodeRef
import com.kmpc.staffing.application.query.TeachingAssignmentView
import com.kmpc.staffing.domain.employee.EmployeeStatus
import com.kmpc.staffing.domain.employee.Gender
import java.time.Instant
import java.time.LocalDate

/*
 * staffing 的 REST 出入参（入站协议的一部分，与领域类型解耦）。
 *
 * 出参带 `unitName` / `unitPath` 这类**装配后的名称**：它们由读侧在查询时拼出来，
 * 不落库（名称会随组织改名而变，存进员工表必然漂移）。
 *
 * 敏感字段（手机号、身份证号）在**应用层**已脱敏，本层原样透传——
 * 脱敏规则属于业务展示口径，不该由协议层各写一份。
 */

/**
 * 员工建档请求。
 *
 * 姓名与手机号必填（需求 1）；其余档案字段可选。
 * 任教关系**不在这里**（建档时员工还没带班，任教走 `/teachings` 或班级侧的开班流程）。
 */
data class OnboardEmployeeRequest(
    val name: String,
    /** 手机号（必填，租户内唯一；允许带空格/连字符，服务端归一化）。 */
    val phone: String,
    val gender: String? = null,
    val idCardNo: String? = null,
    val address: String? = null,
    /** 入职时间（业务语义；缺省为当前时刻）。 */
    val onboardedAt: Instant? = null,
    /** 所属单位 id（总部或校区）。 */
    val unitId: Long,
    val departmentIds: Set<Long> = emptySet(),
    /** 初始**显式**角色 code（教师角色不能这样给，见 `/roles/grant`）。 */
    val roleCodes: Set<String> = emptySet(),
)

/**
 * 员工改档请求（**整体替换**档案）。
 *
 * 全部字段必填（除可选项本身）：改档的语义是"提交一份完整档案"，
 * 而不是"改哪几个字段就传哪几个"——后者会让"把手机号清空"与"不改手机号"
 * 变得无法区分。
 */
data class ModifyEmployeeProfileRequest(
    val name: String,
    val phone: String,
    val gender: String? = null,
    val idCardNo: String? = null,
    val address: String? = null,
    val onboardedAt: Instant,
)

/** 员工调岗请求。 */
data class TransferEmployeeRequest(val unitId: Long)

/** 部门挂载请求（整体替换语义；任教关系不在这里）。 */
data class AssignEmployeeOrgRequest(
    val departmentIds: Set<Long> = emptySet(),
)

/** 授/撤角色请求。 */
data class EmployeeRolesRequest(val roleCodes: Set<String>)

/** 注销请求。 */
data class ResignEmployeeRequest(val reason: String? = null)

/** 彻底删除请求。 */
data class DeleteEmployeeRequest(val reason: String? = null)

/** 分配任教请求。 */
data class AssignTeachingRequest(
    val clazzId: Long,
    /** 任教类型：`HEAD_TEACHER` / `TEACHER` / `LIFE_TEACHER`。 */
    val type: TeachingType,
    val fromDate: LocalDate,
)

/** 解除任教请求。 */
data class ReleaseTeachingRequest(
    val clazzId: Long,
    val type: TeachingType,
    /** 截断到哪一天；缺省 = 昨天（"今天仍算在教"）。 */
    val releasedEndDate: LocalDate? = null,
)

/**
 * 建立账号关联请求。
 *
 * **请求体是空的**（可以不传）：手机号取自员工档案，无账号则自动创建。
 * 保留一个可选的 `accountId` 是给**运维路径**用的（"这个员工要绑的就是那个已知 id 的账号"），
 * 它会走存在性校验（账号不存在 → `30008`），不再像旧实现那样静默写一条悬空关联。
 */
data class LinkEmployeeAccountRequest(
    /** 显式指定账号 id（运维路径）；缺省则按员工手机号查/建账号。 */
    val accountId: Long? = null,
)

/** 解除账号关联请求。 */
data class RevokeEmployeeAccountLinkRequest(val reason: String? = null)

/** 员工视图（出参）。 */
data class EmployeeResponse(
    val employeeId: Long,
    val tenantId: Long,
    val name: String,
    /** 手机号（**已脱敏**）。 */
    val phone: String,
    val gender: Gender?,
    val genderName: String?,
    /** 身份证号（**已脱敏**）；未填写为 null。 */
    val idCardNo: String?,
    val address: String?,
    val unitId: Long,
    val unitName: String?,
    val unitPath: String?,
    val departments: List<NodeRefResponse>,
    /** 班级任教段（开放段在前）。 */
    val teachings: List<TeachingAssignmentResponse>,
    /** **显式授予**的角色 code。 */
    val explicitRoleCodes: List<String>,
    /** 由任教段**派生**的角色 code。 */
    val derivedRoleCodes: List<String>,
    val status: EmployeeStatus,
    /** 当前有效关联的账号 id；未关联为 null。 */
    val accountId: Long?,
    val resigned: Boolean,
    val resignedAt: Instant?,
    val onboardedAt: Instant,
    /** 现在能否**直接**彻底删除（建档 1 小时内，或已注销）。 */
    val canPurgeDirectly: Boolean,
) {
    companion object {
        /** 由应用层视图转换（api 层不碰领域类型）。 */
        fun from(view: EmployeeView): EmployeeResponse = EmployeeResponse(
            employeeId = view.employeeId,
            tenantId = view.tenantId,
            name = view.name,
            phone = view.phone,
            gender = view.gender,
            genderName = view.genderName,
            idCardNo = view.idCardNo,
            address = view.address,
            unitId = view.unitId,
            unitName = view.unitName,
            unitPath = view.unitPath,
            departments = view.departments.map { NodeRefResponse.from(it) },
            teachings = view.teachings.map { TeachingAssignmentResponse.from(it) },
            explicitRoleCodes = view.explicitRoleCodes,
            derivedRoleCodes = view.derivedRoleCodes,
            status = view.status,
            accountId = view.accountId,
            resigned = view.resigned,
            resignedAt = view.resignedAt,
            onboardedAt = view.onboardedAt,
            canPurgeDirectly = view.canPurgeDirectly,
        )
    }
}

/**
 * 任教段视图。
 *
 * 同时给 `type`（枚举名，程序判断用）与 `typeName`（中文，展示用）：
 * 前端各写一份枚举→中文的映射必然漂移，而后端已经有这份映射。
 */
data class TeachingAssignmentResponse(
    val clazzId: Long,
    val clazzName: String?,
    /** 班级所属校区 id（跨校区任教时它与员工的单位不同）。 */
    val campusId: Long?,
    val campusName: String?,
    val type: TeachingType,
    val typeName: String,
    val fromDate: LocalDate,
    val endDate: LocalDate?,
    val isOpen: Boolean,
    val derivedRoleCode: String,
) {
    companion object {
        fun from(view: TeachingAssignmentView): TeachingAssignmentResponse = TeachingAssignmentResponse(
            clazzId = view.clazzId,
            clazzName = view.clazzName,
            campusId = view.campusId,
            campusName = view.campusName,
            type = view.type,
            typeName = view.typeName,
            fromDate = view.fromDate,
            endDate = view.endDate,
            isOpen = view.isOpen,
            derivedRoleCode = view.derivedRoleCode,
        )
    }
}

/** 组织节点引用（id + 展示名）。 */
data class NodeRefResponse(val nodeId: Long, val name: String?) {
    companion object {
        fun from(ref: NodeRef): NodeRefResponse = NodeRefResponse(ref.nodeId, ref.name)
    }
}

/** 命令受理回执（与 org-structure 同形：`aggregateId` + 已记录事件数）。 */
data class CommandReceipt(val aggregateId: String, val recordedEvents: Int)

/**
 * 账号关联回执。
 *
 * ⚠️ **不含初始口令**：口令只经通知通道下发给员工，绝不回显到 REST 响应里
 * （那会让它出现在响应体、前端日志与网关日志里）。
 * 前端据 `accountCreated` / `notified` 决定提示文案。
 */
data class AccountLinkReceipt(
    val linkId: Long,
    val accountId: Long,
    /** 本次是否新建了账号（false = 复用了既有账号，未改口令）。 */
    val accountCreated: Boolean,
    /** 初始口令是否已成功下发（通道未配置或发送失败时为 false）。 */
    val notified: Boolean,
    val recordedEvents: Int,
) {
    companion object {
        fun from(result: AccountLinkResult): AccountLinkReceipt = AccountLinkReceipt(
            linkId = result.linkId,
            accountId = result.accountId,
            accountCreated = result.accountCreated,
            notified = result.notified,
            recordedEvents = result.recordedEvents,
        )
    }
}
