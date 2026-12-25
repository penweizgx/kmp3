package com.kmpc.orgstructure.domain.calendar

import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.contracts.event.CalendarDayOverriddenEvt
import com.kmpc.contracts.event.CalendarDayRestoredEvt
import com.kmpc.contracts.vo.CalendarDay
import com.kmpc.contracts.vo.CalendarScope
import com.kmpc.contracts.vo.DayType
import com.kmpc.orgstructure.domain.event.GlobalCalendarDay
import com.kmpc.orgstructure.domain.event.GlobalCalendarImportedEvt
import com.kmpc.orgstructure.domain.orgnode.OrgNodeNumbering
import com.kmpc.platform.domain.requireInvariant
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth

/**
 * 工作日历聚合（E7~E9）。
 *
 * **AD-7 的核心**：全局模板与校区覆盖是**同一个聚合**，只用 `scope` 区分。
 * V1 用魔法值 `schId=0` 表示全局并为它写了一个特判端口；那套做法在这里不存在——
 * 于是"全局行按年替换"与"校区行同期同日唯一"这两条不变量可以写成同一段代码。
 *
 * 一个 `Calendar` 实例 = **一个 (scope, campusId?, year) 三元组下的全部行**。
 * 实现上它由 `infrastructure` 从 `t_calendar` 按该三元组加载成 `Set<CalendarDay>`，
 * 再交给本类做判定——聚合因此不需要知道"行是怎么来的"（仓储/表结构都不进领域层）。
 *
 * 不变量：
 * - **同 scope 同日唯一**：行集用 [Map] 保证（键即日期），任何写入路径都无法造出重复日；
 * - **校区覆盖只接受 `CAMPUS_WORKDAY` / `CAMPUS_HOLIDAY`**（R5 类型白名单）；
 * - **单次覆盖区间 ≤ 31 天**（R5）；
 * - **全局行按年整体替换**（R6）：[importGlobal] 是幂等的替换语义，不是 upsert。
 *
 * 领域层**纯 Kotlin**：不 import Spring/JPA/Hibernate/Jackson（ArchUnit 会 fail 构建）。
 */
class Calendar private constructor(
    /** 日历实例标识：`scope=GLOBAL` 时 `<tenantId>-<year>`；`scope=CAMPUS` 时为 `<tenantId>-<campusId>-<year>`。 */
    val calendarId: Long,
    val scope: CalendarScope,
    /** 校区覆盖下的校区 id；`scope=GLOBAL` 时为 null。 */
    val campusId: Long?,
    val year: Int,
    rows: Collection<CalendarDay>,
) {

    private val byDate: MutableMap<LocalDate, CalendarDay> = rows.associateByTo(LinkedHashMap()) { it.date }

    /** 当前行（升序日期）。只读视图，外部改不了内部状态。 */
    val days: List<CalendarDay> get() = byDate.values.sortedBy { it.date }

    /** 已覆盖的日期集合（R5 冲突判定用；[Calendar] 命令处理器在写库前先查它）。 */
    fun overriddenDates(): Set<LocalDate> = byDate.keys.toSet()

    /** 某日的行；没有行返回 null（null 表示"该日无显式事实"，交给三级合成推断）。 */
    fun dayOf(date: LocalDate): CalendarDay? = byDate[date]

    /**
     * 导入全局节假日模板（C6，E7 `GlobalCalendarImportedEvt`）：**按年整体替换**（R6）。
     *
     * 幂等性来自替换语义：同一份 [days] 重复导入的结果与导入一次完全相同
     * （不会叠加、不会因为二次导入而报冲突）。这正是 R6 要求的"按年整体替换（幂等）"。
     *
     * @param days 该年的全部模板行；同日重复出现时**以最后一次为准**（导入语义为"这一年的结论"）
     * @return 纯领域事件 DTO（应用层负责包装成 [GlobalCalendarImportedEvt] 并写发件箱）
     */
    fun importGlobal(days: Collection<GlobalCalendarDay>): GlobalCalendarImport {
        requireInvariant(
            scope == CalendarScope.GLOBAL,
            "只有全局模板（scope=GLOBAL）支持按年整体替换；校区日历是逐日覆盖（R5/R6）",
        )

        val normalized = LinkedHashMap<LocalDate, GlobalCalendarDay>()
        for (day in days) {
            requireInvariant(
                day.date.year == year,
                "全局模板导入的日期 ${day.date} 不属于目标年份 $year：按年替换语义下跨年行会被静默丢弃",
            )
            requireInvariant(
                day.type == DayType.HOLIDAY || day.type == DayType.ADJUSTED_WORKDAY,
                "全局模板只接受 HOLIDAY / ADJUSTED_WORKDAY 两类，实际：${day.type}（R6）",
            )
            normalized[day.date] = day
        }

        val replaced = byDate.size
        byDate.clear()
        normalized.values.forEach { byDate[it.date] = CalendarDay(it.date, it.type, it.remark) }

        return GlobalCalendarImport(
            calendarId = calendarId,
            year = year,
            days = normalized.values.toList(),
            replacedRowCount = replaced,
        )
    }

    /**
     * 校区日历覆盖一段日期（C7，E8 `CalendarDayOverriddenEvt`）。
     *
     * 与既有覆盖的冲突**整单拒绝**（R5：「逐日与既有覆盖求交非空则整单拒绝报冲突日期」），
     * 冲突日期随异常携带（[CalendarOverrideConflictException] 的 `conflicts`，
     * 最终出现在响应体的 `data.conflicts`）。
     *
     * @param from 区间起（含）
     * @param to 区间止（含）
     * @param type 只接受 `CAMPUS_WORKDAY` / `CAMPUS_HOLIDAY`
     * @param remark 备注（随事件与行落库）
     * @throws CalendarOverrideConflictException 存在既有覆盖
     */
    fun overrideDays(
        from: LocalDate,
        to: LocalDate,
        type: DayType,
        remark: String?,
    ): CalendarOverrideResult {
        requireCampusScope()
        requireInvariant(!to.isBefore(from), "覆盖区间非法：from=$from 晚于 to=$to")
        requireInvariant(
            type == DayType.CAMPUS_WORKDAY || type == DayType.CAMPUS_HOLIDAY,
            "校区覆盖只接受 CAMPUS_WORKDAY / CAMPUS_HOLIDAY 两类，实际：$type（R5）",
        )

        val span = from.datesUntil(to.plusDays(1)).toList()
        requireInvariant(
            span.size <= MAX_OVERRIDE_SPAN_DAYS,
            "单次覆盖区间不得超过 $MAX_OVERRIDE_SPAN_DAYS 天，实际 ${span.size} 天（R5）",
        )

        val conflicts = span.filter { byDate.containsKey(it) }
        if (conflicts.isNotEmpty()) {
            throw CalendarOverrideConflictException(conflicts)
        }

        val newDays = span.map { date ->
            CalendarDay(date = date, type = type, remark = remark).also { byDate[date] = it }
        }

        return CalendarOverrideResult(
            calendarId = calendarId,
            campusId = requireNotNull(campusId),
            days = newDays,
        )
    }

    /**
     * 撤销某日的校区覆盖（C7 的另一半，E9 `CalendarDayRestoredEvt`）。
     *
     * 返回领域事件 DTO；该日没有覆盖时返回 null（**幂等**：重复撤销不报错、不发事件，
     * 与"恢复某日"这个意图一致——调用方要的是"这天回到未覆盖"这个结果）。
     */
    fun restoreDay(date: LocalDate): CalendarDayRestore? {
        requireCampusScope()
        if (byDate.remove(date) == null) return null
        return CalendarDayRestore(
            calendarId = calendarId,
            campusId = requireNotNull(campusId),
            date = date,
        )
    }

    /** 判断某日是否有显式行（三级合成的第一、二级输入）。 */
    fun hasExplicitRow(date: LocalDate): Boolean = byDate.containsKey(date)

    private fun requireCampusScope() {
        requireInvariant(
            scope == CalendarScope.CAMPUS,
            "逐日覆盖与撤销只对校区日历（scope=CAMPUS）有效（R5）",
        )
    }

    companion object {

        /** R5：单次覆盖区间上限（天）。 */
        const val MAX_OVERRIDE_SPAN_DAYS: Int = 31

        /**
         * 全局模板实例标识：`租户 id × 10^10 + 年`（7 位租户 ⇒ 14 位整数）。
         *
         * 事件（E7）与持久化行共用它，因此它必须是**确定性**的：同一租户同一年
         * 无论何时导入，`calendarId` 都一样（否则发件箱的 `aggregateId` 会漂移，
         * 同聚合保序（ADR-0003）也就失效了）。刻意不用随机 id。
         *
         * 2026-09-20 起 id 是 `bigint`（原来是 `<tenantId>-global-<year>` 这样的字符串）。
         * 数值化以后仍然"看得懂"：前缀是租户号，后缀是年份；两类实例不会撞号——
         * 校区实例的 `校区 id × 100000` 至少带 2 号单位序号（总部占 1），
         * 因此它比"同年全局实例"大出至少 200000。
         */
        fun globalCalendarId(tenantId: Long, year: Int): Long {
            requireInvariant(year in MIN_YEAR..MAX_YEAR, "年份必须是 $MIN_YEAR~$MAX_YEAR，实际为 $year")
            requireInvariant(
                tenantId in OrgNodeNumbering.MIN_TENANT_ID..OrgNodeNumbering.MAX_TENANT_ID,
                "租户 id 必须是 ${OrgNodeNumbering.MIN_TENANT_ID}~${OrgNodeNumbering.MAX_TENANT_ID} 的编号，实际为「$tenantId」",
            )
            return tenantId * GLOBAL_YEAR_BASE + year
        }

        /**
         * 从**校区**日历实例 id 反解出校区 id（`id / 100000`）。
         *
         * 反解与拼装必须成对存在：只有拼装函数时，"可反解"这条性质就只能靠测试里
         * 复制一份基数来断言（曾经如此），一旦基数改动，测试与实现会一起漂移。
         */
        fun campusIdOf(calendarId: Long): Long = calendarId / CAMPUS_YEAR_BASE

        /**
         * 从日历实例 id 反解出年份（`id % 100000`）。
         *
         * 全局与校区两类实例都适用：两类 id 的**低 5 位十进制**都是年份
         * （全局是 `租户 × 10^10 + 年`，校区是 `校区 × 10^5 + 年`）。
         */
        fun yearOf(calendarId: Long): Int = (calendarId % CAMPUS_YEAR_BASE).toInt()

        /** 校区日历实例标识：`校区 id × 100000 + 年`。 */
        fun campusCalendarId(tenantId: Long, campusId: Long, year: Int): Long {
            requireInvariant(year in MIN_YEAR..MAX_YEAR, "年份必须是 $MIN_YEAR~$MAX_YEAR，实际为 $year")
            requireInvariant(
                OrgNodeNumbering.isUnitIdOf(tenantId, campusId),
                "校区 id 必须是本租户（$tenantId）下的单位 id，实际为「$campusId」",
            )
            return campusId * CAMPUS_YEAR_BASE + year
        }

        /** 年份下界（4 位；同时也是"年份能安全拼进实例 id"的护栏）。 */
        const val MIN_YEAR = 1000

        /** 年份上界（4 位）。 */
        const val MAX_YEAR = 9999

        /** 全局实例 id 的年份基数（`10^10`：租户 id 左移 10 位十进制）。 */
        private const val GLOBAL_YEAR_BASE = 10_000_000_000L

        /** 校区实例 id 的年份基数（`10^5`：单位 id 左移 5 位十进制，与下级序号同位宽）。 */
        private const val CAMPUS_YEAR_BASE = 100_000L

        /**
         * 全局模板行的 `campus_id` 哨兵值。
         *
         * 列是 `NOT NULL`（UK 需要它参与唯一性：`(scope, campus_id, calendar_date)`），
         * 因此不能用 NULL 表达"没有校区"。`0` 不是任何合法单位 id（单位 id 至少 12 位），
         * 不会与真实校区混淆——与"空串"是同一个角色，只是换成了整数。
         */
        const val GLOBAL_CAMPUS_ID = 0L

        /** 某年的月份序列（1~12），供月历查询与测试构造。 */
        fun monthsOf(year: Int): List<YearMonth> = (1..12).map { YearMonth.of(year, it) }

        /**
         * 建全局模板聚合（加载/导入路径）。
         *
         * 不做年份范围守卫：`year` 的合法范围是"业务上会查的年份"，由调用方（命令/REST）
         * 用参数校验表达；聚合只关心"行属于这一年"。
         */
        fun global(tenantId: Long, year: Int, rows: Collection<CalendarDay>): Calendar =
            Calendar(
                calendarId = globalCalendarId(tenantId, year),
                scope = CalendarScope.GLOBAL,
                campusId = null,
                year = year,
                rows = rows,
            )

        /**
         * 建校区覆盖聚合（加载/导入路径）。
         *
         * 加载时会把不属于 [CalendarScope.CAMPUS] 的行剔除（防御性）：
         * 数据行里若混入了 `WORKING` 这类"非覆盖行"取值，它本来就不该以行的形式存在
         * （无行才是推断的输入），静默保留会让冲突判定把"推断值"当成"显式覆盖"。
         */
        fun campus(tenantId: Long, campusId: Long, year: Int, rows: Collection<CalendarDay>): Calendar =
            Calendar(
                calendarId = campusCalendarId(tenantId, campusId, year),
                scope = CalendarScope.CAMPUS,
                campusId = campusId,
                year = year,
                rows = rows.filter { it.date.year == year },
            )
    }
}

/** [Calendar.importGlobal] 的纯领域结果（应用层据此写 E7）。 */
data class GlobalCalendarImport(
    val calendarId: Long,
    val year: Int,
    val days: List<GlobalCalendarDay>,
    /** 被本次导入替换掉的旧行数（诊断/测试用；幂等性不依赖它）。 */
    val replacedRowCount: Int,
)

/** [Calendar.overrideDays] 的纯领域结果（应用层据此写 E8）。 */
data class CalendarOverrideResult(
    val calendarId: Long,
    val campusId: Long,
    val days: List<CalendarDay>,
)

/** [Calendar.restoreDay] 的纯领域结果（应用层据此写 E9）。 */
data class CalendarDayRestore(
    val calendarId: Long,
    val campusId: Long,
    val date: LocalDate,
)

/**
 * 覆盖与既有行冲突（R5：整单拒绝并报冲突日期）。
 *
 * 用异常而不是"返回冲突清单让调用方判断"：冲突**必然**导致整单拒绝，
 * 没有"部分成功"的语义；返回值会让调用方有写错的机会。
 *
 * 冲突日期带在异常里，但**不再由本模块拼响应体**：它进 [BizException.data] 的 `conflicts`
 * （`{"code":20003,"data":{"conflicts":["2026-05-02"]},"msg":"…"}`），
 * 由 `platform-web` 的全局 advice（`ApiExceptionAdvice`）统一渲染。改造前本上下文有一个专用响应体
 * （`{message, conflicts}`），形状与其它错误体不同，前端要写第二套解析。
 */
class CalendarOverrideConflictException(
    /** 与既有覆盖相交的日期（升序）。 */
    val conflicts: List<LocalDate>,
) : BizException(
    errorCode = ErrorCode.CALENDAR_OVERRIDE_CONFLICT,
    message = "以下日期已存在校区覆盖，整单拒绝（R5：同校区同日唯一覆盖）：" +
        conflicts.sorted().joinToString(", "),
    data = mapOf("conflicts" to conflicts.sorted()),
)
