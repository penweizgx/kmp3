package com.kmpc.orgstructure.application.command

import com.kmpc.contracts.vo.CalendarDay
import com.kmpc.contracts.vo.DayType
import com.kmpc.orgstructure.domain.orgnode.CampusConfigValue
import java.time.LocalDate

/*
 * org-structure 的命令与结果视图（C1~C7）。
 *
 * 命令按 **用例** 组织（`OpenCampusCmd` / `RestoreCalendarDayCmd` …，与蓝图 domain-commands.md 一一对应），
 * 用 data class 表达（命令是不可变输入），字段名与蓝图数据节保持一致。
 *
 * 为什么不做"命令总线 + sealed class 命令集"：那套形态在 Phase 1 的 billing 才需要
 * （它有 C1~C17 且要按类型分派）。本阶段 7 个命令各自有明确的处理类，
 * 显式类型 + 显式方法比 `when (cmd)` 分派更好读，也不会为了"未来可能有 17 个命令"
 * 先付一层间接成本。命令集真要收敛时，改的是这一层包结构，不是聚合。
 */

// ── C1：建组织节点 ────────────────────────────────────────────────────────────

/**
 * C1 `OpenCampusCmd`：新建校区（`org:node:create-campus`，端点 T12）。
 *
 * **没有 `parentId`**（2026-09 口径）：校区是与总部同级的顶层单位，不属于任何父节点。
 * 它的 id 由服务端按 `租户 id + 单位序号(≥2)` 生成——编号不能来自客户端（要进主键、要能被引用）。
 *
 * **`stage` 必填**（V4.4 §4.1）：学段决定该校区班级可用的年级域，缺它这个校区就建不成
 * 一所可用的学校。字段特意**不给默认值**：让编译器把所有调用点过一遍，
 * 而不是让"忘了传"变成运行时才暴露的 `20010`。
 * 传的是**原始提交值**（不是解析后的枚举）：解析与守卫都在聚合里（`OrgNode.validateStage`），
 * 这样任何新增写入口都绕不过它。
 */
data class OpenCampusCmd(
    val name: String,
    val address: String? = null,
    val stage: String?,
)

/**
 * OC4 `ReviseCampusStageCmd`：修改校区学段（`org:node:update`，端点 T13）。
 *
 * 守卫（三条，见 `OrgNodeCommandHandler.handle`）：
 * 1. 节点存在且是 `CAMPUS`；
 * 2. **该校区尚无班级**（含已结班的历史班级）——改学段会重解释历史班级的派生年级；
 * 3. `stage` 合法（缺失/非法 ⇒ `20010`）。
 *
 * `reason` 可为空：学段变更会重解释年级域，事件因此留痕；
 * ⚠️ 与 `docs/ddd-modeling-v4/clazz/api.md` §3.6.1 把它写成**必填**存在差异，已登记在交付报告里。
 */
data class ReviseCampusStageCmd(
    val campusId: Long,
    val stage: String?,
    val reason: String? = null,
)

/**
 * 修改校区扩展配置（T16）。
 *
 * `values` 是偏量映射：出现的键被设置，值为 null 表示清空，未出现的键不动。
 */
data class ReviseCampusConfigCmd(
    val campusId: Long,
    val values: Map<String, CampusConfigValue?>,
    val reason: String? = null,
)

/**
 * C1 `CreateDepartmentCmd`：新建部门（`org:node:create-department`）。
 *
 * `parentId` 必须是**单位 id**（12 位：总部或校区）；部门 id = `parentId + 下级序号(5)`。
 */
data class CreateDepartmentCmd(
    val name: String,
    /** 上级单位 id（总部或校区）。 */
    val parentId: Long,
    val address: String? = null,
)

/** C2 `ModifyOrgNodeCmd`：修改节点信息（名称/地址）。 */
data class ModifyOrgNodeCmd(
    val nodeId: Long,
    val name: String,
    val address: String? = null,
)

// ── C6~C7：日历 ──────────────────────────────────────────────────────────────

/** C6 `ImportGlobalCalendarCmd`：导入全局节假日模板（按年整体替换，平台运营执行）。 */
data class ImportGlobalCalendarCmd(
    val year: Int,
    val days: List<ImportCalendarDay>,
)

/** 全局模板导入的一行（请求侧 DTO；类型白名单为 `HOLIDAY` / `ADJUSTED_WORKDAY`）。 */
data class ImportCalendarDay(
    val date: LocalDate,
    val type: DayType,
    val remark: String? = null,
)

/** C7 `OverrideCalendarDaysCmd`：校区日历覆盖一段日期（区间 ≤ 31 天，冲突整单拒绝）。 */
data class OverrideCalendarDaysCmd(
    val campusId: Long,
    val fromDate: LocalDate,
    val toDate: LocalDate,
    val type: DayType,
    val remark: String? = null,
)

/** C7 `RestoreCalendarDayCmd`：撤销某日的校区覆盖（幂等）。 */
data class RestoreCalendarDayCmd(
    val campusId: Long,
    val date: LocalDate,
)

// ── 命令结果视图 ─────────────────────────────────────────────────────────────

/**
 * 命令处理结果：新建/变更后的聚合 id + 本次记录的领域事件数。
 *
 * 刻意**不把领域事件当返回值暴露给 REST**：事件的字段会随下游需要演进，
 * 把它当接口响应会把内部契约钉死（而且 events 里含 tenantId 这类不该额外暴露的信息）。
 * 事件只在**同一事务内**写进发件箱（AD-3），调用方要看事实就去看发件箱/投影。
 */
data class CommandResult(
    /** 受影响的聚合 id（节点 / 班级 / 日历实例）。 */
    val aggregateId: String,
    /** 本次记录的领域事件数（0 表示"无实际变化"，例如重复导入同一份模板）。 */
    val recordedEvents: Int,
)

/**
 * 日历覆盖的冲突清单（R5：整单拒绝）。
 *
 * 目前**没有任何生产代码引用它**：冲突以 `CalendarOverrideConflictException` 抛出，
 * 冲突日期经 `BizException.data.conflicts` 进响应体（`{code,data,msg}`）。
 * 保留类型只为不打断可能的外部引用；确认无人使用时可随下一次清理删除。
 */
data class OverrideConflictView(
    val conflicts: List<LocalDate>,
)

/** 日类型查询结果（OHS 之外的本地查询端点用）。 */
data class DayTypeView(
    val date: LocalDate,
    val type: DayType,
    val attendanceDay: Boolean,
    val remark: String? = null,
) {
    companion object {
        /** 由契约快照派生（`attendanceDay` 由 [DayType.isAttendanceDay] 判定，不在视图里重写规则）。 */
        fun of(day: CalendarDay): DayTypeView =
            DayTypeView(day.date, day.type, day.type.isAttendanceDay(), day.remark)
    }
}
