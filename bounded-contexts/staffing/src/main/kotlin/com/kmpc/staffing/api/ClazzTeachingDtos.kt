package com.kmpc.staffing.api

import com.kmpc.contracts.vo.TeachingType
import com.kmpc.staffing.application.query.ClazzTeachingView
import java.time.LocalDate

/*
 * 班级任教名单（`UC-Q5` / F4-A）的出参。
 *
 * 形状**刻意最小**（`docs/API.md` §3.9）：只有"谁 / 什么类型 / 从何时起 / 派生什么角色码"。
 * 不下发的东西各有理由，且都写在同一处文档里——
 * 班级名与校区（属 org 的 T8 详情，本上下文重复下发＝第二份口径）、
 * `endDate`/`isOpen`（本读侧只取开放段，两者恒为 `null`/`true` ⇒ 恒定字段只会造出永远不命中的分支）、
 * 手机号/身份证号（任课名单不需要联系方式）、角色集合（属员工详情）。
 *
 * `employeeId` 是 `Long`：出参的 `Long` 由组合根注册的 `ToStringSerializer` 统一序列化成**字符串**，
 * 本层不做转换（各端点各转一次必然漂移）。
 */

/** 班级任教名单的一行。 */
data class ClazzTeachingResponse(
    val employeeId: Long,
    val employeeName: String,
    /** 任教类型枚举名（程序判断用）。 */
    val type: TeachingType,
    /** 类型中文名（展示用；前端不再自己维护枚举→中文映射）。 */
    val typeName: String,
    val fromDate: LocalDate,
    /** 该任教类型派生的角色 code（与教师权限同源）。 */
    val derivedRoleCode: String,
) {
    companion object {
        /** 由应用层视图转换（api 层不碰领域类型）。 */
        fun from(view: ClazzTeachingView): ClazzTeachingResponse = ClazzTeachingResponse(
            employeeId = view.employeeId,
            employeeName = view.employeeName,
            type = view.type,
            typeName = view.typeName,
            fromDate = view.fromDate,
            derivedRoleCode = view.derivedRoleCode,
        )
    }
}
