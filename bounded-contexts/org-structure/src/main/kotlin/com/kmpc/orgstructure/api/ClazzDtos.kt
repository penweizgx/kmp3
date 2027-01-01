package com.kmpc.orgstructure.api

import com.kmpc.orgstructure.domain.clazz.AcademicTermType
import java.time.LocalDate
import java.util.UUID

/*
 * V4 单层班级的 HTTP 请求/回执 DTO（T6~T11）。
 *
 * 与学期族（[AcademicTermCreateRequest] 等）同构：Controller 只做"协议 ↔ 命令/查询"的翻译，
 * 领域枚举在边界按字符串序列化，让前端看到的契约与 `docs/API.md` §3.3.1 保持一致。
 *
 * ## 为什么写回执复用 `ClazzCommandAcceptedResponse`
 *
 * 契约（`docs/API.md` §3.3.1「请求回执与幂等」）规定**班级与学期两族写端点共用同一个骨架**
 * `{aggregateId, version, eventTypes}`。它与 org 其余端点的 `CommandAcceptedResponse`
 * （`{aggregateId, recordedEvents}`）**形态不同**，两族各自完整，不是"同一个东西的两种写法"。
 *
 * ## 枚举字段为什么在 DTO 里是 `String?`
 *
 * 与 `OpenCampusRequest.stage` 同一理由：声明成枚举时非法取值会在 Jackson 反序列化阶段失败
 * （`REQUEST_BODY_UNREADABLE`），而契约要求"取值非法"是一个 `90001` + `data.fieldErrors`
 * 的**业务错误**（`clazz/api.md` §4.3），前端据此把提示挂到表单的那一项上。
 */

/**
 * T6 建班（OC5）。
 *
 * - `clazzType`：`PROMOTION` 升级制 / `NON_PROMOTION` 非升级制；**创建后不可改**；
 * - `startGradeLevel` 与 `gradeLevel` 互斥：升级制给前者（必填），非升级制给后者（可空）；
 * - `startTermId` **所有类型都必填**，且升级制要求它是**升级型**学期（`90001`）；
 * - **没有 `fromDate` / `toDate`**：班级全部时间语义来自学期（C4）；
 * - `capacity` ∈ `1..999`，`null` = 未设置（`0` / 负数 ⇒ `90001`）。
 */
data class ClazzOpenRequest(
    val commandId: UUID,
    val campusId: Long,
    val clazzType: String? = null,
    val name: String,
    val startTermId: Long,
    val startGradeLevel: String? = null,
    val gradeLevel: String? = null,
    val endTermId: Long? = null,
    val capacity: Int? = null,
    val traceId: String? = null,
)

/**
 * T9 修订班级（OC6）：未传入的字段保持不变。
 *
 * **可空字段必须用显式清空标志**：Kotlin DTO 里"没传"与"显式传 `null`"都是 `null`，
 * 无法区分"不改"与"清空"，因此 `null` 一律表示"本次不调整"，要清空必须给 `clearXxx = true`；
 * 两者同时给 = 自相矛盾的请求 ⇒ `90001`。这与学期族 `ordinalInYear` 的处理同源：
 * **不静默忽略**——本项目未开 `FAIL_ON_UNKNOWN_PROPERTIES`，未声明的字段会被静默丢弃，
 * "看上去改成功了、其实没生效"比直接报错更糟。
 */
data class ClazzReviseRequest(
    val commandId: UUID,
    val name: String? = null,
    /** 非升级制的静态年级；升级制提交即 `90001`（它的年级由派生决定）。 */
    val gradeLevel: String? = null,
    val clearGradeLevel: Boolean = false,
    val capacity: Int? = null,
    val clearCapacity: Boolean = false,
    /** 结束学期；给了就必须不早于该班的起始学期。 */
    val endTermId: Long? = null,
    val clearEndTermId: Boolean = false,
    /** 不可改字段（不变量 8），出现即 `90001`：要换校区或换类型，正确做法是结班 + 新建。 */
    val clazzType: String? = null,
    /** 不可改字段，出现即 `90001`。 */
    val startGradeLevel: String? = null,
    /** 不可改字段，出现即 `90001`。 */
    val startTermId: Long? = null,
    /** 不可改字段，出现即 `90001`。 */
    val campusId: Long? = null,
    /**
     * 班级**没有日期字段**：请求里出现日期一律 `90001`（严格绑定）。
     *
     * 这里显式声明出来并由 Controller 拒绝，而不是靠 Jackson 静默丢弃——v2 的
     * `/revise` 是有 `fromDate` / `toDate` 的，静默忽略会让按旧契约提交的调用方
     * 以为"日期改成功了"，而 V4 里班级的时间容器是学期。
     */
    val fromDate: LocalDate? = null,
    val toDate: LocalDate? = null,
    val reason: String,
    val expectedVersion: Long? = null,
    val traceId: String? = null,
)

/**
 * T10 结班（OC7）。
 *
 * `closeDate` **只作为操作时间进事件**与 `opt_*` 时间戳，**不写入班级任何字段**
 * （V4 的 `t_clazz` 没有日期列）；缺省 = 服务端受理时刻（业务时区）。
 * `endTermId` 可同时落定，但它表达的是"班级生效结束日 = 该学期 `toDate`"。
 */
data class ClazzCloseRequest(
    val commandId: UUID,
    val closeDate: LocalDate? = null,
    val endTermId: Long? = null,
    val reason: String,
    val expectedVersion: Long? = null,
    val traceId: String? = null,
)

/**
 * T11 重开（OC8）：`CLOSED` → `ACTIVE`，误结班的**唯一更正入口**。
 *
 * 没有 `closeDate`：重开不是"撤销某次时间操作"，而是把状态改回可用；
 * 也不恢复任何归属数据（归属是独立事实，未因结班被修改）。
 */
data class ClazzReopenRequest(
    val commandId: UUID,
    val reason: String,
    val expectedVersion: Long? = null,
    val traceId: String? = null,
)

/**
 * T7 班级列表的一行 / T8 班级详情的公共部分。
 *
 * ## 列表与详情为什么是两个类型（C14）
 *
 * `effectiveFromDate` / `effectiveToDate` **只在详情**下发，列表用不到、取它们要额外加载学期。
 * 用一个类型加两个可空字段会让列表响应里出现 `"effectiveFromDate": null`——那仍然是"下发了"，
 * 前端迟早会依赖上它。因此这里照学期族的做法拆成两个类型：字段的存在本身就是契约。
 *
 * 其余字段**列表与详情一致**（含 `resolvedTermId` / `resolvedTermName` / `campusStage`）：
 * 列表每行要显示"当前学期"，也要据此渲染年级域提示，不给就得为每行回查 T2 / T5。
 *
 * `currentGradeLevel` / `currentGradeName` / `displayName` / `graduationWarning` 是**派生字段**，
 * 随 `termId` 或 `asOfDate` 变化；非升级制的 `displayName` 恒等于 `name`。
 */
data class ClazzListItemResponse(
    /** 班级编号，**长期唯一身份，跨学年不变**（`校区 id × 100000 + 下级序号`）。 */
    val clazzId: Long,
    val campusId: Long,
    /** 校区名（读侧补齐，前端不必再查 T5）；存量数据的校区名恒存在。 */
    val campusName: String?,
    val clazzType: String,
    val name: String,
    /** 非升级制的静态年级；学校类为年级域 `code`，培训机构为自由文本。升级制恒为 `null`。 */
    val gradeLevel: String?,
    /** 升级制的起始年级 `code`（年级锚点）；非升级制恒为 `null`。 */
    val startGradeLevel: String?,
    val startTermId: Long,
    val startTermName: String,
    val endTermId: Long?,
    /** 结束学期名；`null` = 未定（不是空字符串、更不是哨兵值）。 */
    val endTermName: String?,
    /** **持久状态，只有两态**：`ACTIVE` / `CLOSED`（`CLOSED` 后不得新增归属）。 */
    val status: String,
    /** 最近一次结班的业务日期（仅用于展示/归档分组/排序，不参与在读期推导；`ACTIVE` 恒为 `null`）。 */
    val closedDate: LocalDate?,
    /** **读侧时间态**：`PLANNED` / `ACTIVE` / `ENDED`，由学期日期对 `asOfDate` 派生。 */
    val timeStatus: String,
    val capacity: Int?,
    /** 派生当前年级 code；仅升级制且未越界时有值。 */
    val currentGradeLevel: String?,
    /** 派生当前年级展示名（"中班"）。 */
    val currentGradeName: String?,
    /** 升级制 = `年级名·班级名`；非升级制 = `name`；派生越界时 = `name`。 */
    val displayName: String,
    /** 本次派生实际使用的解释学期（§5.4 四级降级的结果）。 */
    val resolvedTermId: Long,
    /** 上者的显示名（C14：列表与详情都下发，前端据此解释"为什么显示这个年级"）。 */
    val resolvedTermName: String,
    /** 校区学段 code（C14：列表与详情都下发）；存量校区未设学段时为 `null`，不用哨兵值填充。 */
    val campusStage: String?,
    /** `true` = 派生越界，"该班级应结班"；**服务端不自动结班、不报错**。 */
    val graduationWarning: Boolean,
    val graduationWarningText: String?,
    val version: Long,
)

/**
 * T8 班级详情：列表行 + 两个**只在详情下发**的展示派生值（C14）。
 *
 * - `effectiveFromDate` = 起始学期 `fromDate`；
 * - `effectiveToDate` = 结束学期 `toDate`，**`endTermId` 为空 ⇒ `null` 表示"未定"**。
 *
 * 两者都是**推导值、不是班级字段**（V4 的班级表没有日期列）。`null` **必须原样下发**，
 * 不得用 `1970-01-01` / `9999-01-01` 之类哨兵值填充：`null` 的含义是"结束学期未定"，
 * 填一个假日期会把它变成"已经结束了"。
 */
data class ClazzDetailResponse(
    val clazzId: Long,
    val campusId: Long,
    val campusName: String?,
    val clazzType: String,
    val name: String,
    val gradeLevel: String?,
    val startGradeLevel: String?,
    val startTermId: Long,
    val startTermName: String,
    val endTermId: Long?,
    val endTermName: String?,
    val status: String,
    val closedDate: LocalDate?,
    val timeStatus: String,
    val capacity: Int?,
    val currentGradeLevel: String?,
    val currentGradeName: String?,
    val displayName: String,
    val resolvedTermId: Long,
    val resolvedTermName: String,
    val campusStage: String?,
    val graduationWarning: Boolean,
    val graduationWarningText: String?,
    /** 起始学期 `fromDate`；**只在详情下发**。 */
    val effectiveFromDate: LocalDate?,
    /** 结束学期 `toDate`；**只在详情下发**；`null` = 结束学期未定（禁哨兵值）。 */
    val effectiveToDate: LocalDate?,
    val version: Long,
)
/*
 * 学期的 HTTP 请求/回执 DTO。
 *
 * Controller 只做“协议 ↔ 命令/查询”的翻译；领域枚举在边界按字符串序列化，
 * 让前端看到的契约与 `docs/ddd-modeling-v3/clazz/api.md` 保持一致。
 */

/**
 * T3 定义学期。
 *
 * - `termType` 只接受 `PROMOTION` / `FREE`（旧值 `SPRING`/`AUTUMN`/`CUSTOM` 反序列化即
 *   `90001`，由 `ApiExceptionAdvice` 统一成 `PARAM_INVALID`）；
 * - `year` **人工可填**（C11）：不填 ⇒ 用系统推定值 `suggestedYear`；填了就以填的为准；
 *   `termType = FREE` 时提交即 `90001`（自由型恒为 `null`）；
 * - `ordinalInYear` **不是入参**：它由系统按 `(scope, year)` 内日期排定。这里仍然把它声明出来，
 *   目的是"请求体里出现它 → `90001`"，**不静默忽略**（收了也必然被覆盖，静默丢弃会造成假契约）。
 */
data class AcademicTermCreateRequest(
    val commandId: UUID,
    val campusId: Long? = null,
    val termType: AcademicTermType,
    val name: String,
    val fromDate: LocalDate,
    val toDate: LocalDate,
    val year: Int? = null,
    val ordinalInYear: Int? = null,
    val schemeVersion: Int,
    val traceId: String? = null,
)

/**
 * T4 修订学期：未传入的字段保持不变。
 *
 * `termType` / `campusId` / `schemeVersion` 是**建设期事实**，不可改；`ordinalInYear` 由系统维护。
 * 四者都**不是入参**，但这里显式声明出来并由 Controller 拒绝，**不静默忽略**——
 * 本项目未开 `FAIL_ON_UNKNOWN_PROPERTIES`，未声明的字段会被 Jackson 静默丢弃，
 * "看上去改成功了、其实没生效"比直接报错更糟。
 */
data class AcademicTermReviseRequest(
    val commandId: UUID,
    val name: String? = null,
    val year: Int? = null,
    val fromDate: LocalDate? = null,
    val toDate: LocalDate? = null,
    /** 同 T3：不是入参，出现即 `90001`。 */
    val ordinalInYear: Int? = null,
    /** 建设期事实，出现即 `90001`。 */
    val termType: AcademicTermType? = null,
    /** 建设期事实，出现即 `90001`（学期换校区会牵动唯一性与可用集合口径）。 */
    val campusId: Long? = null,
    /** 建设期事实，出现即 `90001`（学制变更不得重解释历史）。 */
    val schemeVersion: Int? = null,
    /**
     * C13：该学期**已被班级引用**时，改 `year` / 边界必须显式确认"重解释历史"。
     * `name` 不受此限。
     */
    val confirmReinterpretHistory: Boolean = false,
    val reason: String,
    val expectedVersion: Long? = null,
    val traceId: String? = null,
)

/**
 * 写命令回执：保留领域版本，便于下一次修改带 `expectedVersion`。
 *
 * **所有写端点共用这个骨架，学期（16e/16f）也在内**——回执里**不含任何实体字段**：
 * 最终 `year`（可能是系统推定值）、系统排定的 `ordinalInYear`、`yearWarning` 都要在写入后
 * `GET` 详情回读（`docs/API.md` §3.3.1「写回执不含实体」，那里是契约权威）。
 *
 * 两条理由：① 回执是**幂等重放的产物**——它由 `t_clazz_command` 存下的骨架（`aggregate_id` /
 * `aggregate_version` / `event_types`）重建，若掺入"实体当前状态"，同一 `commandId` 重放两次会给出
 * 不同结果；② 系统算出来的字段（推定 `year`、排定序号）在回执里回显会造成"两个真相来源"，
 * 而详情端点本来就要能给出它们。
 */
data class ClazzCommandAcceptedResponse(
    val aggregateId: String,
    val version: Long,
    val eventTypes: List<String>,
)

/**
 * T1 学期列表项（`docs/API.md` §3.3.1 的 16c）。
 *
 * **没有** `referencedByClazz` / `referencedByClazzCount`（C15）：列表若带上它们，
 * 就会把"每行一次 count"变成 N+1 查询；列表按 `year` 分组已足够暴露「错挂学年」。
 * 判断引用请取 T2 详情。
 *
 * `year` / `ordinalInYear` 都是**只读回显**（本 GET 不写库）：升级型才有值，
 * 自由型恒为 `null`（不占升级轴号）。`ordinalInYear` 没有任何写入口。
 */
data class AcademicTermListItemResponse(
    val termId: Long,
    val campusId: Long?,
    /** `TENANT` = 租户级（全校区通用）/ `CAMPUS` = 校区级。与 `campusId` 冗余，保留以兼容既有消费方。 */
    val scope: String,
    val termType: String,
    val year: Int?,
    val ordinalInYear: Int?,
    val name: String,
    val fromDate: LocalDate,
    val toDate: LocalDate,
    val schemeVersion: Int,
    val timeStatus: String,
    /** C12 学年一致性软提示：**只提示**，前端不得因此隐藏或禁用任何字段。 */
    val yearWarning: Boolean,
    /** 只在 `yearWarning = true` 时给文案。 */
    val yearWarningText: String?,
    /** C11 推定值：新建/修订表单的默认值。前端**不本地复算**（C19b）。 */
    val suggestedYear: Int?,
    val version: Long,
)

/**
 * T2 学期详情（16d）：列表字段 + 引用信息（C15）。
 *
 * `referencedByClazz = true` 时前端**不要置灰** `year` / `fromDate` / `toDate`，
 * 而是保存前弹确认框（文案用 `referencedByClazzCount` 写"会影响 N 个班级的派生年级"），
 * 确认后带 `confirmReinterpretHistory = true` 重发；`name` 不受此限。
 */
data class AcademicTermDetailResponse(
    val termId: Long,
    val campusId: Long?,
    /** `TENANT` = 租户级（全校区通用）/ `CAMPUS` = 校区级。与 `campusId` 冗余，保留以兼容既有消费方。 */
    val scope: String,
    val termType: String,
    val year: Int?,
    val ordinalInYear: Int?,
    val name: String,
    val fromDate: LocalDate,
    val toDate: LocalDate,
    val schemeVersion: Int,
    val timeStatus: String,
    val yearWarning: Boolean,
    val yearWarningText: String?,
    val suggestedYear: Int?,
    val referencedByClazz: Boolean,
    val referencedByClazzCount: Int,
    val version: Long,
)
