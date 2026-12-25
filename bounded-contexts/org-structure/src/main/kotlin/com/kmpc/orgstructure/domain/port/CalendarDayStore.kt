package com.kmpc.orgstructure.domain.port

import com.kmpc.contracts.vo.CalendarDay
import com.kmpc.contracts.vo.CalendarScope
import java.time.LocalDate

/**
 * 日历行存储端口（领域层定义、infrastructure 实现）。
 *
 * 日历是"行集"而不是"单行实体"：一个实例 = `(scope, campusId?, year)` 下的全部行。
 * 端口因此按这个三元组收发行集，聚合（`Calendar`）只做判定、不关心行怎么存。
 *
 * **不做 `update` 语义的 `save(calendar)`**：日历的写入是三种明确动作
 * （按年整体替换 / 逐日 upsert / 逐日删除），把它们塞进一个泛化的 save
 * 会丢掉"R6 是按年替换"这条语义——而它恰恰是幂等性的来源。
 */
interface CalendarDayStore {

    /** 全局模板某年的全部行（`scope=GLOBAL`）。 */
    fun findGlobalYear(year: Int): List<CalendarDay>

    /** 校区某年的全部覆盖行（`scope=CAMPUS`）。 */
    fun findCampusYear(campusId: Long, year: Int): List<CalendarDay>

    /** 校区某区间的覆盖行（含端点），用于月历合成而不必加载整年。 */
    fun findCampusRange(campusId: Long, from: LocalDate, to: LocalDate): List<CalendarDay>

    /** 校区若干年内被覆盖的日期（冲突判定；比加载整年行更省）。 */
    fun overriddenDates(campusId: Long, year: Int): Set<LocalDate>

    /**
     * 按年整体替换全局模板行（R6）。
     *
     * 语义就是替换：先删该年旧行再写新行。**调用方负责事务**——
     * 删除与插入必须同事务，否则中间态是"这一年没有任何模板"。
     */
    fun replaceGlobalYear(year: Int, rows: List<CalendarDay>)

    /** 批量插入校区覆盖行（冲突已在聚合里判过）。 */
    fun insertOverrides(scope: CalendarScope, campusId: Long?, rows: List<CalendarDay>)

    /** 删除某日的校区覆盖。 */
    fun deleteOverride(campusId: Long, date: LocalDate)
}
