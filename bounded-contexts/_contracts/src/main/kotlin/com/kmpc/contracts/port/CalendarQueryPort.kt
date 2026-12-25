package com.kmpc.contracts.port

import com.kmpc.contracts.vo.CalendarDay
import java.time.LocalDate
import java.time.YearMonth

/**
 * 工作日历查询端口（org-structure 的 OHS，AD-7；消费方 attendance）。
 *
 * 有效日类型按优先级合成：**校区覆盖(CAMPUS) > 全局模板(GLOBAL) > 自然周末推断**。
 * 合成规则**由供应方承担**——attendance 只消费结果，不自建 Calendar 聚合
 * （原计划 Phase 2.1 曾误把 Calendar 聚合放进 attendance，与其 Phase 4.1 重复，已修正）。
 *
 * Phase 2 的点名规则依赖本端口：R3「仅需考勤日可物化点名与办理，服务端强制」，
 * 需考勤日 = `WORKING ∪ CAMPUS_WORKDAY ∪ ADJUSTED_WORKDAY`。
 */
interface CalendarQueryPort {

    /** 某校区的某日是否为需考勤日（合成后的最终判定）。 */
    fun isWorkingDay(campusId: Long, date: LocalDate): Boolean

    /** 某月全部需考勤日（升序）。 */
    fun workingDays(campusId: Long, month: YearMonth): List<LocalDate>

    /**
     * 某月**最后一个**需考勤日。
     *
     * attendance C7 月结算用它做"能否结算"的判定（`maxWorkingDate(month) ≤ today`）。
     * 该月无任何需考勤日时返回 null。
     */
    fun maxWorkingDate(campusId: Long, month: YearMonth): LocalDate?

    /** 某月完整日历视图（含非考勤日与其日型）。 */
    fun monthView(campusId: Long, month: YearMonth): List<CalendarDay>

    /** 某校区某年的覆盖行（`scope=CAMPUS`，不含全局模板行）。 */
    fun yearOverrides(campusId: Long, year: Int): List<CalendarDay>
}
