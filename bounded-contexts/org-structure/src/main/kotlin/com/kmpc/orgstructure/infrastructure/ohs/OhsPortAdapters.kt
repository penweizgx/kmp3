package com.kmpc.orgstructure.infrastructure.ohs

import com.kmpc.contracts.port.CalendarQueryPort
import com.kmpc.contracts.port.ClazzQueryPort
import com.kmpc.contracts.port.StructureQueryPort
import com.kmpc.contracts.vo.CalendarDay
import com.kmpc.contracts.vo.ClazzBrief
import com.kmpc.contracts.vo.ClazzTermDerivation
import com.kmpc.contracts.vo.ClazzTermRef
import com.kmpc.contracts.vo.ClazzTermSpan
import com.kmpc.contracts.vo.ClazzType
import com.kmpc.contracts.vo.OrgNodeBrief
import com.kmpc.contracts.vo.OrgNodeType
import com.kmpc.orgstructure.application.clazz.ClazzReadModels
import com.kmpc.orgstructure.application.clazz.ClazzReadPort
import com.kmpc.orgstructure.application.clazz.ClazzView
import com.kmpc.orgstructure.application.query.CalendarQueryService
import com.kmpc.orgstructure.application.query.StructureQueryService
import com.kmpc.orgstructure.domain.clazz.ClazzTermQueryPort
import java.time.LocalDate
import java.time.YearMonth

/*
 * ── 两个对外 OHS 端口的**真实实现**（context-map C2） ─────────────────────────
 *
 * 本阶段存在的**主要理由**就是这两个类：它们替换掉原计划里 Phase 2 attendance 的 mock。
 * `platform-org` 的读侧一旦可用，attendance 的点名范围/名册与 enrollment/staffing 的
 * 前置校验就不必再依赖"假答案"。
 *
 * **本阶段的实现形态：同一事务内直读聚合表（强一致）**，不是事件喂养的读模型投影。
 * 理由与取舍：
 * - 投影（RM1/RM2/RM3）要等事件喂养链路（Phase 4.1）才成立；在那之前做"半个投影"
 *   （只有写入没有回放/重建）比直读更危险——它会引入投影延迟，而 attendance 的
 *   `maxWorkingDate(month) ≤ today` 这类判定对"日历行的可见性延迟"极其敏感
 *   （表现是月结算偶发地被判定为"还不能结算"）。
 * - 直读聚合表是**同一事务、强一致**的：调用方事务里刚写完的日历覆盖，端口立刻读得到。
 *   代价是跨上下文耦合到表结构（消费方看不到，但供应方重构表时要知道端口有读者）。
 * - **Phase 4.1** 把这两个实现换成投影查询（`OH-1` 的迁移点），端口签名不变，
 *   消费方零改动——这正是"端口定义在消费方、实现由供应方提供"的收益。
 *
 * 两者都是**薄适配器**：把 `_contracts` 的快照类型 ↔ 应用层查询服务对齐，
 * 不含任何业务判定（三级合成在 `domain.calendar` 的纯函数里，全路径装配在 `StructureQueryService`）。
 */

/** `StructureQueryPort` 的真实实现（供应方 = org-structure）。 */
class OhsStructureQueryAdapter(
    private val queries: StructureQueryService,
) : StructureQueryPort {

    override fun existsNode(nodeId: Long): Boolean = queries.existsNode(nodeId)

    override fun nodeName(nodeId: Long): String? = queries.nodeName(nodeId)

    override fun nodeType(nodeId: Long): OrgNodeType? = queries.nodeType(nodeId)

    override fun unitOf(nodeId: Long): Long? = queries.unitOf(nodeId)

    override fun fullPath(nodeId: Long): String? = queries.fullPath(nodeId)

    /**
     * 批量取节点快照（名字 + 全路径）：**恒定 1 次 SQL**，与入参个数、层级深度无关。
     *
     * staffing 的员工列表靠它消除 N+1：改造前每个员工各问 3~4 次组织名称/路径
     * （`nodeName(unitId)`、`fullPath(unitId)`、每个部门一次 `nodeName`、任教校区一次 `nodeName`），
     * 而查询服务没有事务、`open-in-view=false` ⇒ 每次调用都各自真打库，没有一级缓存可用。
     * 实现取舍见 `StructureQueryService.nodeBriefs` 的 KDoc。
     */
    override fun nodeBriefs(nodeIds: Collection<Long>): Map<Long, OrgNodeBrief> =
        queries.nodeBriefs(nodeIds).mapValues { (_, brief) ->
            OrgNodeBrief(nodeId = brief.nodeId, name = brief.name, fullPath = brief.fullPath)
        }

    /*
     * ── 三个**已弃用**的班级方法：v4 班级读侧落地前一律"恒无班级" ──────────────
     *
     * 2026-10-01（P2-3a）删除 v2 班级模型后，org-structure 里**没有任何班级数据源**
     * （v4 单层班级的读侧尚未落地，那是 P2-3b/P2-3c）。因此这三个方法直返
     * `false` / 空集合 / 空清单——这是**真实行为**，不是占位假答案：
     * V4 里"班级不在组织树内"，问组织端口要班级本来就没有答案（见 `StructureQueryPort`
     * 的 KDoc：班级方法全弃用，改用 `ClazzQueryPort`）。
     *
     * ⚠️ 刻意**不抛异常**：消费方（staffing）的可见范围/前置校验在这套口径下会得到
     * "没有任何可绑人的班"，这是**保守且正确**的（拒绝绑定而不是放行）；抛异常会让
     * 尚未切换到 `ClazzQueryPort` 的调用方整体不可用。
     *
     * 接口方法本身保留（`_contracts` 的删除属后续收口步骤），实现随 v4 班级读侧一起重做。
     */

    @Suppress("DEPRECATION")
    override fun existsOpenClazz(clazzId: Long): Boolean = false

    @Suppress("DEPRECATION")
    override fun activeClazzIds(campusId: Long): List<Long> = emptyList()

    @Suppress("DEPRECATION")
    override fun clazzBrief(clazzIds: Collection<Long>): List<ClazzBrief> = emptyList()
}

/**
 * `ClazzQueryPort` 适配器（V4 单层班级，独立于 `t_org_node`）；仅做端口到应用层查询的映射。
 * 快照展示名按 `BusinessClock`（`Asia/Shanghai`）合成；[resolveClazzTerm] 复用 [ClazzReadModels.resolveTargetTerm]。
 * 详见 `docs/backend/design-notes/org-structure.md#ohsportadaptersktohsclazzqueryadapter`。
 */
class OhsClazzQueryAdapter(
    private val queries: ClazzReadPort,
    private val terms: ClazzTermQueryPort,
) : ClazzQueryPort {

    override fun exists(clazzId: Long): Boolean = queries.findClazzSnapshot(clazzId) != null

    override fun clazzName(clazzId: Long): String? = queries.findClazzSnapshot(clazzId)?.name

    override fun campusOf(clazzId: Long): Long? = queries.findClazzSnapshot(clazzId)?.campusId

    override fun clazzType(clazzId: Long): ClazzType? = queries.findClazzSnapshot(clazzId)?.clazzType

    override fun existsOpen(clazzId: Long): Boolean =
        queries.findClazzSnapshot(clazzId)?.status?.isClosed == false

    override fun activeClazzIds(campusId: Long): List<Long> = queries.activeClazzIds(campusId)

    /**
     * 快照契约要带**在读期投影**与**校区学段**（`ClazzBrief` 2026-10-10 增补），
     * 因此这里显式要求 `withEffectiveDates = true`：不做这一步的话
     * `ClazzView` 走的是列表档，`effectiveFromDate` / `effectiveToDate` 恒为 `null`，
     * 消费方会拿到"没有期限口径"的快照——那正是 S0 要修掉的东西。
     */
    override fun clazzBriefs(clazzIds: Collection<Long>): List<ClazzBrief> =
        queries.findClazzViews(clazzIds, withEffectiveDates = true).map { it.toBrief() }

    /**
     * 学期解析：**班级不存在**或**显式 `termId` 不存在**都返回 `null`，
     * 调用方先判 [exists] / [clazzBriefs] 再据此区分 `20002` 与 `20004`。
     *
     * 显式 `termId` 只校验"学期存在"，不校验"属于该校区"——与班级列表
     * （`searchClazzes` 的 `termId`）同一口径；跨校区串用学期是数据问题，
     * 由建班/学期侧的校验负责，读侧不另造一套规则。
     */
    override fun resolveClazzTerm(clazzId: Long, termId: Long?, asOfDate: LocalDate): ClazzTermRef? {
        val clazz = queries.findClazzSnapshot(clazzId) ?: return null
        val explicit = termId?.let { terms.findById(it) ?: return null }
        // 该校区可用学期；起始学期理论上必在其中，取不到时回退单条查询（防御性，不抛异常）。
        val available = terms.availableTerms(clazz.campusId)
        val startTerm = available.firstOrNull { it.termId == clazz.startTermId }
            ?: terms.findById(clazz.startTermId)
            ?: return null
        val resolved = ClazzReadModels.resolveTargetTerm(startTerm, available, asOfDate, explicit)
        return ClazzTermRef(termId = resolved.termId, fromDate = resolved.fromDate, toDate = resolved.toDate)
    }

    /**
     * 年级/展示名派生（enrollment 端点 54 学生班级历史用）。
     *
     * **直接复用 T7 列表档**（`withEffectiveDates = false`）：`ClazzView` 的
     * `currentGradeName` / `displayName` / `graduationWarning*` / `resolvedTermId` 正是要下发的派生值，
     * 而 `ReadContext.assemble` 已经**逐班**调过 [ClazzReadModels.resolveTargetTerm] 与
     * `ClazzGradePolicy`——在这里再算一遍就是第二套口径。
     *
     * 边界行为：不存在的 `clazzId` 不会出现在结果里（`findClazzViews` 的既有语义）；
     * 显式 `termId` 不存在时由 `ReadContext` 抛 `ClazzTermNotFoundException`（`400 + 20004`），
     * 本方法**不吞**它——吞掉会让"指定学期"变成"按今天解析"，前端看到的学期就成了猜的。
     */
    override fun clazzTermDerivations(
        clazzIds: Collection<Long>,
        termId: Long?,
        asOfDate: LocalDate,
    ): List<ClazzTermDerivation> = queries
        .findClazzViews(clazzIds, termId = termId, asOfDate = asOfDate, withEffectiveDates = false)
        .map {
            ClazzTermDerivation(
                clazzId = it.clazzId,
                resolvedTermId = it.resolvedTermId,
                derivedGrade = it.currentGradeName,
                derivedDisplayName = it.displayName,
                graduationWarning = it.graduationWarning,
                graduationWarningText = it.graduationWarningText,
            )
        }

    /**
     * 逐学期展开（enrollment 端点 62 就读轨迹 / RM10 用，2026-10-22 增补）。
     *
     * **直接复用 [ClazzReadPort.findClazzTermSpans]**：学期集合、班级、校区都在供应侧的同一个
     * 读上下文里各加载一次，本方法只做字段搬运——不在消费边界留第二条派生口径
     * （与 [clazzTermDerivations] 同源，两者对同一个 (班, 学期) 必然给出同样的年级与展示名）。
     */
    override fun clazzTermSpans(
        clazzIds: Collection<Long>,
        from: LocalDate?,
        to: LocalDate?,
    ): List<ClazzTermSpan> = queries
        .findClazzTermSpans(clazzIds, from = from, to = to)
        .map {
            ClazzTermSpan(
                clazzId = it.clazzId,
                campusId = it.campusId,
                campusName = it.campusName,
                clazzName = it.clazzName,
                clazzType = it.clazzType,
                effectiveFromDate = it.effectiveFromDate,
                effectiveToDate = it.effectiveToDate,
                termId = it.termId,
                termName = it.termName,
                year = it.year,
                ordinalInYear = it.ordinalInYear,
                termFromDate = it.termFromDate,
                termToDate = it.termToDate,
                derivedGradeLevel = it.derivedGradeLevel,
                derivedGrade = it.derivedGrade,
                derivedDisplayName = it.derivedDisplayName,
                graduationWarning = it.graduationWarning,
                graduationWarningText = it.graduationWarningText,
            )
        }

    private fun ClazzView.toBrief(): ClazzBrief = ClazzBrief(
        clazzId = clazzId,
        campusId = campusId,
        campusStage = campusStage,
        name = name,
        displayName = displayName,
        clazzType = clazzType,
        status = status,
        closedDate = closedDate,
        startTermId = startTermId,
        endTermId = endTermId,
        effectiveFromDate = effectiveFromDate,
        effectiveToDate = effectiveToDate,
        capacity = capacity,
        resolvedTermId = resolvedTermId,
        graduationWarning = graduationWarning,
    )
}

/**
 * `CalendarQueryPort` 的真实实现（供应方 = org-structure，AD-7）。
 *
 * 三级合成（校区覆盖 > 全局模板 > 自然周末推断）与"需考勤日 = WORKING ∪ CAMPUS_WORKDAY
 * ∪ ADJUSTED_WORKDAY"的判定**全部**委托给 `domain.calendar` 的纯函数
 * （`composeDay` / `composeMonthView` / `composeAttendanceDays`），
 * 本类只做端口方法 → 语义方法的映射。
 */
class OhsCalendarQueryAdapter(
    private val queries: CalendarQueryService,
) : CalendarQueryPort {

    override fun isWorkingDay(campusId: Long, date: LocalDate): Boolean =
        queries.isWorkingDay(campusId, date)

    override fun workingDays(campusId: Long, month: YearMonth): List<LocalDate> =
        queries.workingDays(campusId, month)

    override fun maxWorkingDate(campusId: Long, month: YearMonth): LocalDate? =
        queries.maxWorkingDate(campusId, month)

    override fun monthView(campusId: Long, month: YearMonth): List<CalendarDay> =
        queries.monthView(campusId, month)

    override fun yearOverrides(campusId: Long, year: Int): List<CalendarDay> =
        queries.yearOverrides(campusId, year)
}
