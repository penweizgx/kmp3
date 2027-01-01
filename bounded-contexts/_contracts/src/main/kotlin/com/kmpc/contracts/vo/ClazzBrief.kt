package com.kmpc.contracts.vo

import java.time.LocalDate

/**
 * 班级只读快照（org-structure 的 OHS 契约，V4 单层模型，供 enrollment/staffing/attendance 消费）。
 * V4 与 V3 差异、按业务今天派生的 [displayName] 及在读期投影规则见 `docs/backend/design-notes/contracts.md` §4.1。
 */
data class ClazzBrief(
    val clazzId: Long,
    /** 归属校区 id（跨校区不得复用同一班级）。 */
    val campusId: Long,
    /**
     * 校区学段；`null` = 该校区**未设学段**（存量数据），原样下发不做兜底。
     *
     * 2026-10-10 增补（Phase 3.1 S0）：enrollment 的年级域与容量判定需要它，
     * 而消费方拿不到 org 的校区读端口（那不在对外契约里）。
     */
    val campusStage: SchoolStage? = null,
    /** 班级名（**原始名**，如"太阳班"；展示名见 [displayName]）。 */
    val name: String,
    /** 读侧按"在读期"合成的展示名：升级制 `"${年级名}·${班级名}"`，非升级制即 [name]。 */
    val displayName: String,
    /** 升级制 / 非升级制。 */
    val clazzType: ClazzType,
    /** ACTIVE / CLOSED。 */
    val status: ClazzStatus,
    /** 最近一次结班的业务日期（仅用于展示/归档分组/排序，不参与在读期推导；`ACTIVE` 恒为 `null`）。 */
    val closedDate: LocalDate? = null,
    /** 起始学期 id（所有类型必填；升级制班级的年级锚点）。 */
    val startTermId: Long,
    /** 结束学期 id；`null` = 长期存在（升级制常态），**不是**"未定日期"。 */
    val endTermId: Long? = null,
    /**
     * 在读期起点 = [startTermId] 的 `fromDate`（派生只读投影）。
     *
     * 2026-10-10 增补（Phase 3.1 S0）：`null` 表示供应方**未计算**（当前实现恒会给出），
     * 消费方拿到 `null` 时应视为"无可用的在读期口径"并按保守策略处理
     * （不把它当"任意日期均可"）。
     */
    val effectiveFromDate: LocalDate? = null,
    /**
     * 在读期终点 = [endTermId] 的 `toDate`（派生只读投影）。
     *
     * **`null` = 无上界**（[endTermId] 为空 ⇒ 不自动结束），不是"未计算"。
     * 到期收口（EC6）正是靠这一条把"结束学期未定"的班级排除在候选集之外的。
     */
    val effectiveToDate: LocalDate? = null,
    /** 容量；`null` = 未设置（人数校验在 enrollment 侧比对）。 */
    val capacity: Int? = null,
    /**
     * 快照计算所用的目标学期 id（`resolvedTermId`）。
     *
     * 消费方**不要**用它做业务判断，它的唯一用途是让"为什么显示这个年级"可解释
     * （与班级读模型 T7/T8 的 `resolvedTermId` 同口径）。
     */
    val resolvedTermId: Long? = null,
    /**
     * 该班是否已超出年级域、应当结班（升级制越界）。
     *
     * 只是**提示**：不报错、不自动结班（越界班级仍可查询与维护）。
     */
    val graduationWarning: Boolean = false,
) {
    /** 是否已结班。消费方前置校验用它（R3/C4：分入班与任教分配前须班级未结班）。 */
    val isClosed: Boolean get() = status.isClosed
}
