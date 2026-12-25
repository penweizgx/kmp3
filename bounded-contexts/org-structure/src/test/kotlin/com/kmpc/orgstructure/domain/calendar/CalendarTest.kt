package com.kmpc.orgstructure.domain.calendar

import com.kmpc.contracts.response.ErrorCode
import com.kmpc.contracts.vo.CalendarDay
import com.kmpc.contracts.vo.CalendarScope
import com.kmpc.contracts.vo.DayType
import com.kmpc.orgstructure.domain.event.GlobalCalendarDay
import com.kmpc.orgstructure.domain.orgnode.OrgNodeNumbering
import com.kmpc.platform.domain.InvariantViolationException
import java.time.LocalDate
import java.time.YearMonth
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * `Calendar` 聚合的不变量单测（**纯 Kotlin，不启动 Spring**）。
 *
 * 覆盖 R5（类型白名单、同 scope 同日唯一、区间 ≤31 天、冲突整单拒绝）
 * 与 R6（全局模板按年整体替换的幂等语义）。
 *
 * ## 2026-09-20：日历实例 id 从字符串改成 `bigint`
 *
 * 原来断言的是 `"9000501-global-2026"` / `"9000501-campus-campus-1-2026"` 这类**字符串形状**，
 * 现在是确定性整数（`Calendar.globalCalendarId` / `Calendar.campusCalendarId`）。
 * 字符串形状不再存在，因此那些断言改成断言**等价的新性质**：
 * 同一 (租户, 年) 恒等、全局与校区实例不撞号、校区实例 id 可反解出校区与年份。
 */
class CalendarTest {

    private val tenantId = 9000501L
    private val year = 2026

    /** 校区 id：租户 id + 单位序号 00002（与总部同级的顶层单位）。 */
    private val campusId = OrgNodeNumbering.unitId(tenantId, 2)

    private fun global(rows: List<CalendarDay> = emptyList()) = Calendar.global(tenantId, year, rows)

    private fun campus(rows: List<CalendarDay> = emptyList()) = Calendar.campus(tenantId, campusId, year, rows)

    // ── R6：全局模板按年整体替换 ────────────────────────────────────────────────

    @Test
    fun `全局导入按年整体替换且幂等`() {
        val calendar = global()
        val days = listOf(
            GlobalCalendarDay(LocalDate.of(2026, 1, 1), DayType.HOLIDAY, "元旦"),
            GlobalCalendarDay(LocalDate.of(2026, 2, 15), DayType.ADJUSTED_WORKDAY, "调休"),
        )

        val first = calendar.importGlobal(days)
        assertEquals(2, first.days.size)
        assertEquals(0, first.replacedRowCount, "首次导入没有旧行可替换")

        // 幂等：同一份数据再导一次，结果完全一样（不叠加、不报冲突）
        val second = calendar.importGlobal(days)
        assertEquals(2, second.days.size)
        assertEquals(2, second.replacedRowCount, "第二次导入替换掉的正是第一次写下的两行")
        assertEquals(days.map { it.date to it.type }, calendar.days.map { it.date to it.type })

        // 按年整体替换：新导入里没有的旧行必须消失（这就是"替换"与"upsert"的区别）
        val third = calendar.importGlobal(listOf(days.first()))
        assertEquals(listOf(LocalDate.of(2026, 1, 1)), calendar.days.map { it.date })
        assertEquals(2, third.replacedRowCount)
    }

    @Test
    fun `全局导入清空也是合法语义（这一年没有模板）`() {
        val calendar = global(listOf(CalendarDay(LocalDate.of(2026, 5, 1), DayType.HOLIDAY)))
        val result = calendar.importGlobal(emptyList())
        assertTrue(calendar.days.isEmpty())
        assertEquals(1, result.replacedRowCount)
    }

    @Test
    fun `全局导入只接受 HOLIDAY 与 ADJUSTED_WORKDAY`() {
        val failure = assertFailsWith<InvariantViolationException> {
            global().importGlobal(listOf(GlobalCalendarDay(LocalDate.of(2026, 3, 1), DayType.CAMPUS_WORKDAY)))
        }
        assertTrue(failure.message!!.contains("HOLIDAY"), failure.message)
    }

    @Test
    fun `全局导入的日期必须属于目标年份`() {
        val failure = assertFailsWith<InvariantViolationException> {
            global().importGlobal(listOf(GlobalCalendarDay(LocalDate.of(2027, 1, 1), DayType.HOLIDAY)))
        }
        assertTrue(failure.message!!.contains("2026"), "报错要点明年份：${failure.message}")
    }

    @Test
    fun `全局导入同日重复时以最后一次为准`() {
        val date = LocalDate.of(2026, 5, 1)
        val result = global().importGlobal(
            listOf(
                GlobalCalendarDay(date, DayType.HOLIDAY, "先写"),
                GlobalCalendarDay(date, DayType.ADJUSTED_WORKDAY, "后写"),
            ),
        )
        assertEquals(1, result.days.size)
        assertEquals(DayType.ADJUSTED_WORKDAY, result.days.single().type)
        assertEquals("后写", result.days.single().remark)
    }

    @Test
    fun `按年替换不能用在校区日历上`() {
        val failure = assertFailsWith<InvariantViolationException> {
            campus().importGlobal(emptyList())
        }
        assertTrue(failure.message!!.contains("GLOBAL"), failure.message)
    }

    // ── R5：校区覆盖 ──────────────────────────────────────────────────────────

    @Test
    fun `校区覆盖一段日期并入队 E8`() {
        val calendar = campus()
        val result = calendar.overrideDays(
            from = LocalDate.of(2026, 5, 1),
            to = LocalDate.of(2026, 5, 3),
            type = DayType.CAMPUS_HOLIDAY,
            remark = "劳动节",
        )

        assertEquals(3, result.days.size)
        assertEquals(campusId, result.campusId)
        assertEquals(Calendar.campusCalendarId(tenantId, campusId, year), result.calendarId)
        assertEquals(3, calendar.days.size)
        assertEquals(setOf(LocalDate.of(2026, 5, 1), LocalDate.of(2026, 5, 2), LocalDate.of(2026, 5, 3)), calendar.overriddenDates())
    }

    @Test
    fun `校区覆盖只接受 CAMPUS_WORKDAY 与 CAMPUS_HOLIDAY`() {
        listOf(DayType.WORKING, DayType.HOLIDAY, DayType.ADJUSTED_WORKDAY).forEach { type ->
            val failure = assertFailsWith<InvariantViolationException>("类型 $type 必须被拒（R5 是白名单，不是黑名单）") {
                campus().overrideDays(LocalDate.of(2026, 5, 1), LocalDate.of(2026, 5, 1), type, null)
            }
            assertTrue(failure.message!!.contains("CAMPUS_WORKDAY"), failure.message)
        }
    }

    @Test
    fun `单次覆盖区间不得超过 31 天（31 合法、32 拒绝）`() {
        val day1 = LocalDate.of(2026, 5, 1)
        assertEquals(
            31,
            campus().overrideDays(day1, day1.plusDays(30), DayType.CAMPUS_HOLIDAY, null).days.size,
        )

        val failure = assertFailsWith<InvariantViolationException> {
            campus().overrideDays(day1, day1.plusDays(31), DayType.CAMPUS_HOLIDAY, null)
        }
        assertTrue(failure.message!!.contains("31"), failure.message)
    }

    @Test
    fun `区间非法时拒绝（from 晚于 to）`() {
        assertFailsWith<InvariantViolationException> {
            campus().overrideDays(LocalDate.of(2026, 5, 3), LocalDate.of(2026, 5, 1), DayType.CAMPUS_HOLIDAY, null)
        }
    }

    @Test
    fun `与既有覆盖冲突时整单拒绝并报出冲突日期`() {
        val calendar = campus(
            listOf(CalendarDay(LocalDate.of(2026, 5, 2), DayType.CAMPUS_WORKDAY, "已设")),
        )

        val failure = assertFailsWith<CalendarOverrideConflictException> {
            calendar.overrideDays(
                from = LocalDate.of(2026, 5, 1),
                to = LocalDate.of(2026, 5, 3),
                type = DayType.CAMPUS_HOLIDAY,
                remark = "整单应被拒",
            )
        }

        assertEquals(listOf(LocalDate.of(2026, 5, 2)), failure.conflicts)
        // 统一返回体改造后，冲突日期是**结构化明细**：它经 BizException.data 出现在响应体的
        // `data.conflicts`（`{"code":20003,"data":{"conflicts":["2026-05-02"]},"msg":"…"}`）。
        // 领域层因此必须把它放进 data，而不是只拼进 message——客户端不该去解析人读的文案。
        assertEquals(ErrorCode.CALENDAR_OVERRIDE_CONFLICT, failure.errorCode)
        assertEquals(mapOf("conflicts" to listOf(LocalDate.of(2026, 5, 2))), failure.data)
        // "整单拒绝"的含义：没有任何一天被写进去
        assertEquals(1, calendar.days.size)
        assertFalse(calendar.hasExplicitRow(LocalDate.of(2026, 5, 1)), "冲突时不得部分成功")
        assertFalse(calendar.hasExplicitRow(LocalDate.of(2026, 5, 3)))
    }

    @Test
    fun `撤销某日覆盖返回结果且幂等`() {
        val date = LocalDate.of(2026, 5, 1)
        val calendar = campus(listOf(CalendarDay(date, DayType.CAMPUS_HOLIDAY, "五一")))

        val restored = requireNotNull(calendar.restoreDay(date))
        assertEquals(date, restored.date)
        assertEquals(campusId, restored.campusId)
        assertTrue(calendar.days.isEmpty())

        // 幂等：再撤销一次不报错、也不产生事件（返回 null = 没有变化）
        assertNull(calendar.restoreDay(date))
    }

    @Test
    fun `逐日覆盖与撤销不能用在全局模板上`() {
        assertFailsWith<InvariantViolationException> {
            global().overrideDays(LocalDate.of(2026, 5, 1), LocalDate.of(2026, 5, 1), DayType.CAMPUS_HOLIDAY, null)
        }
        assertFailsWith<InvariantViolationException> { global().restoreDay(LocalDate.of(2026, 5, 1)) }
    }

    @Test
    fun `日历实例标识是确定性的（同聚合保序依赖它）`() {
        // 原来断言的是字符串形状（`"9000501-global-2026"` / `"9000501-campus-campus-1-2026"`）。
        // 实例 id 变 `bigint` 后，等价的新性质是"确定性 + 不撞号 + 可反解"：
        // ① 同一 (租户, 年) 无论何时算都是同一个值（否则发件箱的 aggregateId 会漂移）
        assertEquals(Calendar.globalCalendarId(tenantId, year), Calendar.globalCalendarId(tenantId, year))
        // ② 同一 (租户, 校区, 年) 同理
        assertEquals(
            Calendar.campusCalendarId(tenantId, campusId, year),
            Calendar.campusCalendarId(tenantId, campusId, year),
        )
        // ③ 全局与校区实例**不撞号**：校区实例至少带 2 号单位序号（总部占 1），
        //    因此它比同年的全局实例大出至少一个数量级
        assertNotEquals(
            Calendar.globalCalendarId(tenantId, year),
            Calendar.campusCalendarId(tenantId, campusId, year),
            "全局模板与校区覆盖必须落在不同的实例 id 上（同一个 id 会让两者的发件箱事件串在一起）",
        )
        assertTrue(Calendar.campusCalendarId(tenantId, campusId, year) > Calendar.globalCalendarId(tenantId, year))

        // ④ 校区实例 id 可**反解**：用实现提供的反解函数（不在测试里复制编码基数——
        //    基数一旦改动，复制的那份会与实现一起漂移而没人发现）
        val campusCalendarId = Calendar.campusCalendarId(tenantId, campusId, year)
        assertEquals(campusId, Calendar.campusIdOf(campusCalendarId), "校区实例 id 必须能反解出校区 id")
        assertEquals(year, Calendar.yearOf(campusCalendarId), "校区实例 id 必须能反解出年份")
        // 全局实例的年份同样可反解（两类 id 的低 5 位都是年份）
        assertEquals(year, Calendar.yearOf(Calendar.globalCalendarId(tenantId, year)))

        // ⑤ 两个维度都真的进了 id：换校区、换年份都得到不同的实例
        assertNotEquals(
            Calendar.campusCalendarId(tenantId, campusId, year),
            Calendar.campusCalendarId(tenantId, OrgNodeNumbering.unitId(tenantId, 3), year),
        )
        assertNotEquals(
            Calendar.campusCalendarId(tenantId, campusId, year),
            Calendar.campusCalendarId(tenantId, campusId, year + 1),
        )

        // 两次构造同一个实例必须得到同一个 id，否则发件箱的 aggregateId 会漂移（ADR-0003 保序失效）
        assertEquals(global().calendarId, global().calendarId)
        assertEquals(campus().calendarId, campus().calendarId)
    }

    @Test
    fun `校区日历加载会剔除不属于该年的行`() {
        val calendar = Calendar.campus(
            tenantId = tenantId,
            campusId = campusId,
            year = year,
            rows = listOf(
                CalendarDay(LocalDate.of(2026, 5, 1), DayType.CAMPUS_HOLIDAY),
                CalendarDay(LocalDate.of(2025, 5, 1), DayType.CAMPUS_HOLIDAY),
            ),
        )
        assertEquals(listOf(LocalDate.of(2026, 5, 1)), calendar.days.map { it.date })
    }

    @Test
    fun `scope 与 campusId 组合正确`() {
        assertEquals(CalendarScope.GLOBAL, global().scope)
        assertNull(global().campusId)
        assertEquals(CalendarScope.CAMPUS, campus().scope)
        assertEquals(campusId, campus().campusId)
        assertEquals(YearMonth.of(2026, 1), Calendar.monthsOf(2026).first())
        assertEquals(12, Calendar.monthsOf(2026).size)
    }
}
