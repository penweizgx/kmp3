package com.kmpc.orgstructure.application.command

import com.kmpc.contracts.event.CalendarDayOverriddenEvt
import com.kmpc.contracts.event.CalendarDayRestoredEvt
import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.contracts.vo.CalendarDay
import com.kmpc.contracts.vo.CalendarScope
import com.kmpc.orgstructure.domain.calendar.Calendar
import com.kmpc.orgstructure.domain.event.GlobalCalendarDay
import com.kmpc.orgstructure.domain.event.GlobalCalendarImportedEvt
import com.kmpc.orgstructure.domain.port.CalendarDayStore
import com.kmpc.orgstructure.domain.port.OrgNodeReader
import com.kmpc.orgstructure.domain.port.TenantIdProvider
import com.kmpc.platform.domain.requireInvariant
import com.kmpc.platform.outbox.OutboxRecorder
import org.springframework.transaction.annotation.Transactional
import java.time.Clock

/**
 * 日历命令处理器（C6 / C7）。
 *
 * 三个动作各自的语义（这些语义的差别就是它们分属三个事件的理由）：
 * - C6 `ImportGlobalCalendarCmd` → E7：**按年整体替换**（R6，幂等）。全局模板是"这一年官方怎么放假"，
 *   增量 upsert 会让"撤销一条旧模板"变得没有表达方式；
 * - C7 `OverrideCalendarDaysCmd` → E8：校区**逐日覆盖**，与既有覆盖冲突则整单拒绝并报日期（R5）；
 * - C7 `RestoreCalendarDayCmd` → E9：撤销某日覆盖，**幂等**（该日没有覆盖时不发事件也不报错）。
 *
 * 日历行不分表：`GLOBAL` 与 `CAMPUS` 两种 scope 的行都在 `t_calendar` 里，用 `scope` 列区分
 * （AD-7 的核心，消除 V1 的魔法值 `schId=0`）。
 *
 * 事务边界：`replaceGlobalYear` 的"删旧 + 插新"必须同事务，否则中间态是"这一年没有模板"，
 * 而那一瞬间的 `CalendarQueryPort` 调用会把全年当作无模板推断——给 attendance 一份错误的点名骨架。
 */
open class CalendarCommandHandler(
    private val store: CalendarDayStore,
    private val orgNodes: OrgNodeReader,
    private val tenantIds: TenantIdProvider,
    private val clock: Clock,
    outbox: OutboxRecorder,
    private val sourceLock: com.kmpc.orgstructure.domain.port.CalendarMutationLock,
    private val v2Enabled: Boolean = false,
) : OutboxAwareHandler(outbox) {

    /** C6 `ImportGlobalCalendarCmd`：导入全局节假日模板，E7。 */
    @Transactional("tenantTransactionManager")
    open fun handle(cmd: ImportGlobalCalendarCmd): CommandResult {
        requireLegacyWrites()
        requireInvariant(cmd.year in MIN_YEAR..MAX_YEAR, "年份超出支持范围：${cmd.year}")
        sourceLock.lockYear(cmd.year)

        val tenantId = tenantIds.currentTenantId()
        val calendar = Calendar.global(tenantId, cmd.year, store.findGlobalYear(cmd.year))

        val imported = calendar.importGlobal(
            cmd.days.map { GlobalCalendarDay(date = it.date, type = it.type, remark = it.remark) },
        )

        store.replaceGlobalYear(cmd.year, imported.days.map { CalendarDay(it.date, it.type, it.remark) })

        // 空导入也是合法的"这一年没有模板"这一事实（清空语义），因此**静默时也发事件**：
        // 下游投影要根据 E7 清掉该年的旧行。用"有没有行"来决定发不发事件会让清空无法传播。
        outbox.record(
            listOf(
                GlobalCalendarImportedEvt(
                    calendarId = imported.calendarId,
                    tenantId = tenantId,
                    year = imported.year,
                    days = imported.days,
                    importedAt = clock.instant(),
                ),
            ),
        )
        return CommandResult(aggregateId = imported.calendarId.toString(), recordedEvents = 1)
    }

    /** C7 `OverrideCalendarDaysCmd`：校区日历覆盖，E8；冲突时抛 [com.kmpc.orgstructure.domain.calendar.CalendarOverrideConflictException]。 */
    @Transactional("tenantTransactionManager")
    open fun handle(cmd: OverrideCalendarDaysCmd): CommandResult {
        requireLegacyWrites()
        sourceLock.lockYear(cmd.fromDate.year)
        requireInvariant(orgNodes.exists(cmd.campusId), "校区不存在：${cmd.campusId}")

        val tenantId = tenantIds.currentTenantId()
        val year = cmd.fromDate.year
        requireInvariant(
            cmd.toDate.year == year,
            "覆盖区间不得跨年（${cmd.fromDate} ~ ${cmd.toDate}）：日历实例按年组织，" +
                "跨年区间请拆成两次覆盖",
        )

        val calendar = Calendar.campus(
            tenantId = tenantId,
            campusId = cmd.campusId,
            year = year,
            rows = store.findCampusYear(cmd.campusId, year),
        )

        // 冲突优先由聚合判定（整单拒绝 + 报出冲突日期）。先把已覆盖日期喂给聚合，
        // 保证判定与"行集"是同一份事实；`overriddenDates` 只用于把冲突报得更早。
        val result = calendar.overrideDays(
            from = cmd.fromDate,
            to = cmd.toDate,
            type = cmd.type,
            remark = cmd.remark,
        )

        store.insertOverrides(
            scope = CalendarScope.CAMPUS,
            campusId = cmd.campusId,
            rows = result.days,
        )

        outbox.record(
            listOf(
                CalendarDayOverriddenEvt(
                    calendarId = result.calendarId,
                    tenantId = tenantId,
                    campusId = cmd.campusId,
                    days = result.days,
                ),
            ),
        )
        return CommandResult(aggregateId = result.calendarId.toString(), recordedEvents = 1)
    }

    /**
     * C7 `RestoreCalendarDayCmd`：撤销某日校区覆盖，E9。
     *
     * 幂等：该日没有覆盖时返回 `recordedEvents = 0` 且不发事件（"恢复某日"的意图已经达成）。
     */
    @Transactional("tenantTransactionManager")
    open fun handle(cmd: RestoreCalendarDayCmd): CommandResult {
        requireLegacyWrites()
        sourceLock.lockYear(cmd.date.year)
        val tenantId = tenantIds.currentTenantId()
        val year = cmd.date.year

        val calendar = Calendar.campus(
            tenantId = tenantId,
            campusId = cmd.campusId,
            year = year,
            rows = store.findCampusYear(cmd.campusId, year),
        )

        val restored = calendar.restoreDay(cmd.date)
        val calendarId = Calendar.campusCalendarId(tenantId, cmd.campusId, year)
        if (restored == null) {
            return CommandResult(aggregateId = calendarId.toString(), recordedEvents = 0)
        }

        store.deleteOverride(cmd.campusId, cmd.date)
        outbox.record(
            listOf(
                CalendarDayRestoredEvt(
                    calendarId = restored.calendarId,
                    tenantId = tenantId,
                    campusId = cmd.campusId,
                    date = restored.date,
                ),
            ),
        )
        return CommandResult(aggregateId = calendarId.toString(), recordedEvents = 1)
    }

    private fun requireLegacyWrites() {
        if (v2Enabled) {
            throw BizException(ErrorCode.INVARIANT_VIOLATED, data = mapOf("reason" to "LEGACY_CALENDAR_WRITE_DISABLED"))
        }
    }

    private companion object {
        /** 支持导入的年份范围：下界取 V1 上线年之前，上界给未来的十年规划留出余量。 */
        const val MIN_YEAR = 2000
        const val MAX_YEAR = 2100
    }
}
