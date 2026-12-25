package com.kmpc.orgstructure.api

import com.kmpc.contracts.response.ApiResponse
import com.kmpc.contracts.security.AccountPrincipal
import com.kmpc.orgstructure.application.query.CampusCalendarQueryService
import com.kmpc.orgstructure.domain.calendar.v2.CampusCalendarAccessException
import org.springframework.security.access.AccessDeniedException
import org.springframework.security.core.context.SecurityContextHolder
import com.kmpc.orgstructure.application.command.CalendarCommandHandler
import com.kmpc.orgstructure.application.command.ImportCalendarDay
import com.kmpc.orgstructure.application.command.ImportGlobalCalendarCmd
import com.kmpc.orgstructure.application.command.OverrideCalendarDaysCmd
import com.kmpc.orgstructure.application.command.RestoreCalendarDayCmd
import com.kmpc.orgstructure.application.query.CalendarQueryService
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.time.LocalDate

/**
 * 日历入站适配器：UC-07 导入全局模板 / UC-08 校区覆盖与撤销 / UC-Q3 日历查询。
 *
 * 权限码（一个行为一个码，2026-10-04 Phase 4.1-A / S4 接线）：读日历 `org:calendar:read`、
 * 导入全局节假日 `org:calendar:import`、校区覆盖 `org:calendar:override`、撤销覆盖 `org:calendar:restore`。
 *
 * **两个没有专属码的读端点复用 `org:calendar:read`**（ADR-0008 §待裁决 1 的裁决）：
 * `GET /api/org/calendar/global/{year}` 与 `GET .../months/{month}/attendance-days`
 * 在目录里没有对应按钮——它们就是"读日历"，因此不留无码的空隙（那会让这两个端点对任何登录用户开放）。
 *
 * 每个方法都返回 [ApiResponse] 外壳（`{code,data,msg}`）：**为什么成功也要包一层**、
 * 以及 `code` 与 HTTP 状态码各自回答什么问题，见 [ApiResponse] 的 KDoc。
 * 失败路径不在这里处理——业务异常自带错误码，由 `platform-web` 的全局 advice（`ApiExceptionAdvice`）统一翻译
 * （覆盖冲突的冲突日期因此走 `data.conflicts`，见 `CalendarOverrideConflictException`）。
 */
@RestController
@RequestMapping("/api/org/calendar")
open class CalendarController(
    private val commands: CalendarCommandHandler,
    private val queries: CalendarQueryService,
    private val scopedQueries: CampusCalendarQueryService? = null,
) {

    /** UC-07：导入全局节假日模板（按年整体替换，幂等）。权限码 `org:calendar:import`。 */
    @PostMapping("/global/{year}")
    @PreAuthorize("hasAuthority('org:calendar:import')")
    open fun importGlobal(
        @PathVariable year: Int,
        @RequestBody request: ImportGlobalCalendarRequest,
    ): ApiResponse<CommandAcceptedResponse> =
        ApiResponse.ok(
            CommandAcceptedResponse.of(
                commands.handle(
                    ImportGlobalCalendarCmd(
                        year = year,
                        days = request.days.map { ImportCalendarDay(it.date, it.type, it.remark) },
                    ),
                ),
            ),
        )

    /** UC-Q3：查看某年的全局模板行。权限码 `org:calendar:read`（无专属码 ⇒ 复用读码，见类注释）。 */
    @GetMapping("/global/{year}")
    @PreAuthorize("hasAuthority('org:calendar:read')")
    open fun globalYear(@PathVariable year: Int): ApiResponse<List<CalendarDayResponse>> =
        ApiResponse.ok(queries.globalYear(year).map(CalendarDayResponse::of))

    /** UC-08：校区日历覆盖（区间 ≤31 天；与既有覆盖冲突则 409 并报冲突日期）。权限码 `org:calendar:override`。 */
    @PostMapping("/campuses/{campusId}/overrides")
    @PreAuthorize("hasAuthority('org:calendar:override')")
    open fun override(
        @PathVariable campusId: Long,
        @RequestBody request: OverrideCalendarRequest,
    ): ApiResponse<CommandAcceptedResponse> =
        ApiResponse.ok(
            CommandAcceptedResponse.of(
                commands.handle(
                    OverrideCalendarDaysCmd(
                        campusId = campusId,
                        fromDate = request.fromDate,
                        toDate = request.toDate,
                        type = request.type,
                        remark = request.remark,
                    ),
                ),
            ),
        )

    /** UC-08：撤销某日的校区覆盖（幂等）。权限码 `org:calendar:restore`（与 override 分开：撤销是更正路径）。 */
    @PostMapping("/campuses/{campusId}/overrides/restore")
    @PreAuthorize("hasAuthority('org:calendar:restore')")
    open fun restore(
        @PathVariable campusId: Long,
        @RequestParam date: LocalDate,
    ): ApiResponse<CommandAcceptedResponse> =
        ApiResponse.ok(CommandAcceptedResponse.of(commands.handle(RestoreCalendarDayCmd(campusId, date))))

    /** UC-Q3：某校区某年的覆盖行（不含全局模板行）。权限码 `org:calendar:read`。 */
    @GetMapping("/campuses/{campusId}/overrides")
    @PreAuthorize("hasAuthority('org:calendar:read')")
    open fun yearOverrides(
        @PathVariable campusId: Long,
        @RequestParam year: Int,
    ): ApiResponse<List<CalendarDayResponse>> {
        requireCampusRead(campusId)
        return ApiResponse.ok(queries.yearOverrides(campusId, year).map(CalendarDayResponse::of))
    }

    /** UC-Q3：月历视图（含非考勤日与日型）。权限码 `org:calendar:read`。 */
    @GetMapping("/campuses/{campusId}/months/{month}")
    @PreAuthorize("hasAuthority('org:calendar:read')")
    open fun monthView(
        @PathVariable campusId: Long,
        @PathVariable month: String,
    ): ApiResponse<List<CalendarDayResponse>> {
        requireCampusRead(campusId)
        return ApiResponse.ok(queries.monthView(campusId, parseMonth(month)).map(CalendarDayResponse::of))
    }

    /** UC-Q3：某月需考勤日 + 最后一个需考勤日（attendance 月结算判定用）。权限码 `org:calendar:read`（无专属码 ⇒ 复用读码）。 */
    @GetMapping("/campuses/{campusId}/months/{month}/attendance-days")
    @PreAuthorize("hasAuthority('org:calendar:read')")
    open fun attendanceDays(
        @PathVariable campusId: Long,
        @PathVariable month: String,
    ): ApiResponse<AttendanceDaysResponse> {
        requireCampusRead(campusId)
        val yearMonth = parseMonth(month)
        val days = queries.workingDays(campusId, yearMonth)
        return ApiResponse.ok(
            AttendanceDaysResponse(
                campusId = campusId,
                month = yearMonth.toString(),
                days = days,
                maxWorkingDate = days.lastOrNull(),
            ),
        )
    }

    /** UC-Q3：某日是否需考勤日（attendance 的逐日判定入口）。权限码 `org:calendar:read`。 */
    @GetMapping("/campuses/{campusId}/days/{date}")
    @PreAuthorize("hasAuthority('org:calendar:read')")
    open fun day(
        @PathVariable campusId: Long,
        @PathVariable date: LocalDate,
    ): ApiResponse<CalendarDayResponse> {
        requireCampusRead(campusId)
        return ApiResponse.ok(CalendarDayResponse.of(queries.dayOf(campusId, date)))
    }

    private fun requireCampusRead(campusId: Long) {
        val scoped = scopedQueries ?: return
        val principal = SecurityContextHolder.getContext().authentication?.principal as? AccountPrincipal
        try {
            scoped.requireReadable(principal ?: throw CampusCalendarAccessException(), campusId)
        } catch (_: CampusCalendarAccessException) {
            throw AccessDeniedException("无权访问此校区日历")
        }
    }
}
