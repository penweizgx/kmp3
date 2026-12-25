package com.kmpc.orgstructure.api

import com.kmpc.contracts.vo.CalendarDay
import com.kmpc.contracts.vo.DayType
import com.kmpc.orgstructure.application.command.CommandResult
import com.kmpc.orgstructure.domain.orgnode.CampusBriefView
import com.kmpc.orgstructure.domain.orgnode.CampusConfigKey
import com.kmpc.orgstructure.domain.orgnode.OrgNodeBriefView
import java.time.LocalDate
import java.time.YearMonth

/*
 * api 层的请求/响应 DTO。
 *
 * 为什么单独定义 DTO 而不直接收发命令与应用层视图：
 * REST 是**对外协议**，命令是**对内契约**。两者演进节奏不同——命令为了领域表达力会拆字段
 * （例如 `ReviseCampusStageRequest` 用 null 表示"不调整"），而协议要为调用方的好用性做取舍
 * （PATCH 语义、字段名、可选性）。共用类型会把"改协议"变成"改领域契约"，
 * 而这类重构在 V1 里是事故来源之一。
 *
 * DTO 与命令的转换写在各 Controller 里（薄薄一层 `toCmd()`），不做自动映射框架：
 * 7 个转换点，显式写出来比引一个映射库更容易审阅。
 */

// ── 组织节点 ─────────────────────────────────────────────────────────────────

/**
 * 建校区请求（C1，端点 T12）。
 *
 * **没有 parentId**：校区是与总部同级的顶层单位（2026-09 口径），
 * 它不属于任何父节点；id 由服务端按 `租户 id + 单位序号(≥2)` 生成。
 *
 * **`stage` 必填**（V4.4 §4.1）：取值 `KINDERGARTEN` / `PRIMARY` / `JUNIOR` / `SENIOR` / `TRAINING`。
 *
 * 字段类型是 `String?` 而不是 `SchoolStage?`，这是**有意**的：若声明成枚举，
 * 非法取值会在 Jackson 反序列化阶段失败（`90002` / `HttpMessageNotReadableException`），
 * 拿不到我们要的 `20010`——"学段没填对"必须是一个**能被前端定位到表单字段**的业务错误。
 * 解析与合法性判定落在领域守卫（`OrgNode.validateStage`），本层只做协议搬运。
 */
data class OpenCampusRequest(
    val name: String,
    val address: String? = null,
    val stage: String? = null,
)

/** 建部门请求（C1）。`parentId` 是 12 位单位 id（总部或校区）。 */
data class CreateDepartmentRequest(
    val name: String,
    val parentId: Long,
    val address: String? = null,
)

/** 修改节点信息请求（C2）。 */
data class OrgNodeModifyRequest(
    val name: String,
    val address: String? = null,
)

/** 组织节点响应。 */
data class OrgNodeResponse(
    val nodeId: Long,
    /** 节点类型名（HQ / CAMPUS / DEPARTMENT）。 */
    val type: String,
    val parentId: Long?,
    val name: String,
    /** 全路径（R1：祖先链名称拼接）。顶层单位（总部/校区）的全路径就是它自己的名字。 */
    val fullPath: String?,
    /**
     * 学段（仅 `CAMPUS` 有值，HQ/部门回 `null`）——`docs/API.md` §3.3 的详情示例就带这个字段。
     *
     * 与 T5 列表里的 `stage` **同源同口径**（都取自 `t_org_node.config_json` 的保留键 `stage`，
     * 都可能是 `null`：配置列引入之前的存量校区）。补它的理由是前端拿"单个校区的学段"
     * 不必再拉 T5 全表自己过滤。
     */
    val stage: String? = null,
)

/**
 * 组织节点枚举的一行（RM5，端点 T17 `GET /api/org/nodes`，用例 UC-Q2）。
 *
 * 形状按 `docs/ddd-modeling-v4/org/api.md` §3 定：`nodeId` / `name` / `nodeType` / `nodeTypeName` /
 * `parentId` / `fullPath`。**契约里没有其它字段，因此这里不加**（同 [CampusBriefResponse] 的理由：
 * "顺手多给一个"会让前端依赖上它，将来去掉就是破坏性变更）。
 * 特别是**刻意不含 `stage`**：学段是校区属性，仍由 T5 [CampusBriefResponse] 下发（C19 定案）。
 *
 * **`nodeType` 与 `nodeTypeName` 成对下发**，口径同 `EmployeeResponse.gender`/`genderName`
 * 与 `TeachingAssignmentResponse.type`/`typeName`：枚举名供程序判断，中文名供展示。
 * 前端各写一份"枚举 → 中文"的映射必然漂移，而后端已经有这份映射
 * （`OrgNodeType.displayName`，唯一定义点）。中文名**不参与任何判定、也不是落库值**。
 *
 * 与既有 `OrgNodeResponse`（UC-Q1 单节点详情）的差异是有意的：详情用 `type` 且带 `stage`
 * （它是"某一个校区"的页面），列表用 `nodeType` 且不带 `stage`（它要覆盖总部与部门）。
 * 两个 DTO 各自服务一个端点，不共用一个类型去"省一个类"。
 */
data class OrgNodeBriefResponse(
    val nodeId: Long,
    val name: String,
    /** 节点类型枚举名（`HQ` / `CAMPUS` / `DEPARTMENT`）——与 `type` 查询参数的取值域相同。 */
    val nodeType: String,
    /** 节点类型中文名（"总部" / "校区" / "部门"），供展示；取自 `OrgNodeType.displayName`。 */
    val nodeTypeName: String,
    /** 父节点 id；顶层单位（总部、校区）为 `null`。 */
    val parentId: Long?,
    /**
     * 全路径（祖先链名称用 `/` 拼接）；顶层单位就是它自己的名字。
     *
     * 正常数据下恒非空；只有数据损坏（环/断链）才为 `null`，此时前端回落到 `name`
     * （口径同 `OrgNodeResponse.fullPath`）。
     */
    val fullPath: String?,
) {
    companion object {
        /** 由端口快照派生；枚举名与中文名都取自 `OrgNodeType`（落库值 = 传输值）。 */
        fun of(view: OrgNodeBriefView): OrgNodeBriefResponse =
            OrgNodeBriefResponse(
                nodeId = view.nodeId,
                name = view.name,
                nodeType = view.nodeType.name,
                nodeTypeName = view.nodeType.displayName,
                parentId = view.parentId,
                fullPath = view.fullPath,
            )
    }
}

// ── 校区（T5 / T13） ─────────────────────────────────────────────────────────

/**
 * 校区下拉的一行（RM2，端点 T5）。
 *
 * 形状按 `docs/API.md` §3.3 / `docs/ddd-modeling-v4/clazz/api.md` §3.5 定：
 * `campusId` / `name` / `fullPath` / `stage`。**契约里没有其它字段**，
 * 因此这里不加（"顺手多给一个"会让前端依赖上它，将来再去掉就是破坏性变更）。
 *
 * `stage` 对**存量校区**（`config_json` 引入之前建的行）是 `null`，原样下发、
 * **不用哨兵值填充**：前端要能区分"这个校区还没设学段"（禁用年级选择并提示去 T13 设置）
 * 与"这个校区是培训机构"（`TRAINING`，年级自由填）。
 */
data class CampusBriefResponse(
    val campusId: Long,
    val name: String,
    val fullPath: String,
    val stage: String?,
) {
    companion object {
        /** 由端口快照派生；`stage` 取枚举名（落库值 = 传输值，见 `SchoolStage` 的 KDoc）。 */
        fun of(view: CampusBriefView): CampusBriefResponse =
            CampusBriefResponse(
                campusId = view.campusId,
                name = view.name,
                fullPath = view.fullPath,
                stage = view.stage?.name,
            )
    }
}

/**
 * 改校区学段请求（OC4，端点 T13）。
 *
 * `stage` 与 [OpenCampusRequest.stage] 同口径：原始字符串，非法取值走 `20010`（业务码）
 * 而不是反序列化失败。
 *
 * `reason` 可空（`api.md` §3.6.1 写成必填，差异已登记在交付报告）：
 * 学段变更会重解释历史班级的年级域，因此随事件留痕；本轮不强制填写。
 *
 * 请求体里若带 `commandId` 会被**忽略**（Jackson 不拒绝未知字段，见 `platform-web` 的映射配置）：
 * `api.md` §3.6.1 明确"`docs/API.md` 未固定该形状，不把它当作契约硬点"，
 * 而 org 侧本轮**没有**命令幂等表（那是班级 v3 的机制，随 v3 作废）。
 */
data class ReviseCampusStageRequest(
    val stage: String? = null,
    val reason: String? = null,
)

// ── 校区扩展配置（T14 / T15 / T16） ─────────────────────────────────────────

/** T14：一个校区配置项的描述符。 */
data class CampusConfigKeyResponse(
    val key: String,
    val type: String,
    val required: Boolean,
    val label: String,
    val options: List<CampusConfigOptionResponse> = emptyList(),
    val min: Int? = null,
    val max: Int? = null,
    val maxLength: Int? = null,
    val reserved: Boolean = false,
) {
    companion object {
        fun of(descriptor: CampusConfigKey): CampusConfigKeyResponse =
            CampusConfigKeyResponse(
                key = descriptor.key,
                type = descriptor.type.name,
                required = descriptor.required,
                label = descriptor.label,
                options = descriptor.options.map(CampusConfigOptionResponse::of),
                min = descriptor.min,
                max = descriptor.max,
                maxLength = descriptor.maxLength,
                reserved = descriptor.reserved,
            )
    }
}

/** T14：SELECT 配置项的一个候选项。 */
data class CampusConfigOptionResponse(
    val value: String,
    val label: String,
) {
    companion object {
        fun of(option: com.kmpc.orgstructure.domain.orgnode.CampusConfigOption): CampusConfigOptionResponse =
            CampusConfigOptionResponse(option.value, option.label)
    }
}

/** T15：校区配置回读；`values` 为稀疏 JSON 原生值映射，含保留键 `stage`。 */
data class CampusConfigResponse(
    val campusId: Long,
    val values: Map<String, Any?>,
)

/** T16：偏量修改校区配置；出现即设置，值为 null 即清空，未出现的键不动。 */
data class ReviseCampusConfigRequest(
    val values: Map<String, Any?> = emptyMap(),
    val reason: String? = null,
)

// ── 日历 ─────────────────────────────────────────────────────────────────────

/** 全局模板导入请求（C6，按年整体替换）。 */
data class ImportGlobalCalendarRequest(
    val days: List<ImportCalendarDayRequest>,
)

/** 模板/覆盖的一行。 */
data class ImportCalendarDayRequest(
    val date: LocalDate,
    val type: DayType,
    val remark: String? = null,
)

/** 校区覆盖请求（C7）。 */
data class OverrideCalendarRequest(
    val fromDate: LocalDate,
    val toDate: LocalDate,
    val type: DayType,
    val remark: String? = null,
)

/** 日历行响应。 */
data class CalendarDayResponse(
    val date: LocalDate,
    val type: DayType,
    /** 是否为需考勤日（`DayType.isAttendanceDay()` 的结果，不在本层重写规则）。 */
    val attendanceDay: Boolean,
    val remark: String?,
) {
    companion object {
        fun of(day: CalendarDay): CalendarDayResponse =
            CalendarDayResponse(day.date, day.type, day.type.isAttendanceDay(), day.remark)
    }
}

/** 需考勤日清单响应。 */
data class AttendanceDaysResponse(
    val campusId: Long,
    val month: String,
    val days: List<LocalDate>,
    val maxWorkingDate: LocalDate?,
)

// ── 通用 ─────────────────────────────────────────────────────────────────────

/** 命令受理响应。 */
data class CommandAcceptedResponse(
    val aggregateId: String,
    /** 本次记录的领域事件数（0 = 无实际变化，例如重复撤销同一日的覆盖）。 */
    val recordedEvents: Int,
) {
    companion object {
        fun of(result: CommandResult): CommandAcceptedResponse =
            CommandAcceptedResponse(result.aggregateId, result.recordedEvents)
    }
}

/*
 * 这里原先还有 `ErrorResponse`（`{error,message}`）与 `CalendarConflictResponse`
 * （`{message,conflicts}`）两个"错误体"DTO：它们只服务于本模块已删除的 advice，
 * 形状又与其它上下文/Spring 默认错误体不一致。统一返回体改造后错误体只有一种
 * ——`ApiResponse`（`{code,data,msg}`），冲突日期进 `data.conflicts`——
 * 因此这两个 DTO 一并删除，而不是留着当"没人用的兼容层"。
 */

/** 月份解析辅助（`YYYY-MM`）。 */
internal fun parseMonth(value: String): YearMonth = YearMonth.parse(value)
