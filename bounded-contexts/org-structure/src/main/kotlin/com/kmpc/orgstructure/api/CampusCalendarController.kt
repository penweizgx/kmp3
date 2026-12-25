package com.kmpc.orgstructure.api

import com.kmpc.contracts.response.ApiResponse
import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.contracts.security.AccountPrincipal
import com.kmpc.orgstructure.application.command.CampusCalendarChangeService
import com.kmpc.orgstructure.application.command.CampusCalendarConfirmation
import com.kmpc.orgstructure.application.command.CampusCalendarPreviewCommand
import com.kmpc.orgstructure.application.query.CampusCalendarQueryService
import com.kmpc.orgstructure.domain.calendar.v2.CalendarDateSource
import com.kmpc.orgstructure.domain.calendar.v2.CalendarDateState
import com.kmpc.orgstructure.domain.calendar.v2.CalendarDateType
import com.kmpc.orgstructure.domain.calendar.v2.CampusCalendarAccessException
import com.kmpc.orgstructure.domain.calendar.v2.CampusCalendarAction
import com.kmpc.orgstructure.domain.calendar.v2.CampusCalendarAuditAction
import com.kmpc.orgstructure.domain.calendar.v2.CampusCalendarAuditFilter
import com.kmpc.orgstructure.domain.calendar.v2.CampusCalendarDefinition
import com.kmpc.orgstructure.domain.calendar.v2.CampusCalendarConflictException
import com.kmpc.orgstructure.domain.calendar.v2.CampusCalendarRuleException
import com.kmpc.orgstructure.domain.calendar.v2.CampusCalendarSelection
import com.kmpc.orgstructure.domain.calendar.v2.InvalidCampusCalendarException
import com.kmpc.orgstructure.domain.calendar.v2.invalidCalendarField
import org.springframework.security.access.AccessDeniedException
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.JsonNode
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.format.DateTimeParseException

@RestController
@RequestMapping("/api/org/calendar/v2")
open class CampusCalendarController(
    private val queries: CampusCalendarQueryService,
    private val commands: CampusCalendarChangeService,
) {
    @GetMapping("/national/years/{year}")
    @PreAuthorize("hasAuthority('org:calendar:read')")
    open fun national(
        @PathVariable year: String,
        @AuthenticationPrincipal principal: AccountPrincipal,
    ) = calendarResponse {
        val parsed = year.toIntOrNull()?.takeIf { it in 1000..9999 && year.length == 4 }
            ?: invalidCalendarField("year", "请输入 1000–9999 的四位年份")
        queries.national(principal, parsed)
    }

    @GetMapping("/campuses")
    @PreAuthorize(
        "hasAuthority('org:calendar:read') or hasAuthority('org:calendar:logs') or " +
            "hasAuthority('org:calendar:override') or hasAuthority('org:calendar:restore')",
    )
    open fun campuses(
        @RequestParam(defaultValue = "false") includeAuditOnly: Boolean,
        @AuthenticationPrincipal principal: AccountPrincipal,
    ) = calendarResponse { queries.list(principal, includeAuditOnly) }

    @GetMapping("/campuses/{campusId}/days/{date}")
    @PreAuthorize("hasAuthority('org:calendar:read')")
    open fun detail(
        @PathVariable campusId: Long,
        @PathVariable date: String,
        @AuthenticationPrincipal principal: AccountPrincipal,
    ) = calendarResponse { queries.detail(principal, campusId, date.calendarDate("date")) }

    @GetMapping("/campuses/{campusId}/days")
    @PreAuthorize("hasAuthority('org:calendar:read')")
    open fun range(
        @PathVariable campusId: Long,
        @RequestParam from: String,
        @RequestParam to: String,
        @RequestParam(required = false) state: String?,
        @RequestParam(required = false) type: String?,
        @RequestParam(required = false) source: String?,
        @AuthenticationPrincipal principal: AccountPrincipal,
    ) = calendarResponse {
        queries.range(
            principal, campusId, from.calendarDate("from"), to.calendarDate("to"),
            state?.calendarEnum<CalendarDateState>("state"),
            type?.calendarEnum<CalendarDateType>("type"),
            source?.calendarEnum<CalendarDateSource>("source"),
        )
    }

    @PostMapping("/campuses/{campusId}/changes/preview")
    @PreAuthorize("hasAuthority('org:calendar:override') or hasAuthority('org:calendar:restore')")
    open fun preview(
        @PathVariable campusId: Long,
        @RequestBody body: JsonNode,
        @AuthenticationPrincipal principal: AccountPrincipal,
    ) = calendarResponse {
        body.requireObject("body")
        val action = body.get("action").requireText("action").calendarEnum<CampusCalendarAction>("action")
        val selection = body.get("selection").requireObject("selection")
        val rawDefinition = body.get("definition")
        val definition = rawDefinition?.takeUnless(JsonNode::isNull)?.let {
            it.requireObject("definition")
            CampusCalendarDefinition(
                it.get("type").requireText("definition.type").calendarEnum<CalendarDateType>("definition.type"),
                it.get("remark").optionalText("definition.remark"),
            )
        }
        val expected = body.get("expectedDefinitionRevision")
        commands.preview(
            principal, campusId,
            CampusCalendarPreviewCommand(
                action,
                CampusCalendarSelection(
                    from = selection.get("from").optionalText("selection.from")?.calendarDate("selection.from"),
                    to = selection.get("to").optionalText("selection.to")?.calendarDate("selection.to"),
                    dates = selection.get("dates").strings("selection.dates")?.map { it.calendarDate("selection.dates") },
                    weekdays = selection.get("weekdays").strings("selection.weekdays")
                        ?.map { it.calendarEnum<DayOfWeek>("selection.weekdays") }?.toSet(),
                    effectiveStates = selection.get("effectiveStates").strings("selection.effectiveStates")
                        ?.map { it.calendarEnum<CalendarDateState>("selection.effectiveStates") }?.toSet(),
                ),
                definition,
                expected != null,
                expected.optionalText("expectedDefinitionRevision")?.positiveId("expectedDefinitionRevision"),
            ),
        )
    }

    @PostMapping("/campuses/{campusId}/changes/confirm")
    @PreAuthorize("hasAuthority('org:calendar:override') or hasAuthority('org:calendar:restore')")
    open fun confirm(
        @PathVariable campusId: Long,
        @RequestBody body: JsonNode,
        @AuthenticationPrincipal principal: AccountPrincipal,
    ) = calendarResponse {
        body.requireObject("body")
        val token = body.get("previewToken").requireText("previewToken")
        if (!PREVIEW_TOKEN.matches(token)) invalidCalendarField("previewToken", "校区变更预览凭证格式无效")
        commands.confirm(
            principal, campusId,
            CampusCalendarConfirmation(
                token,
                body.get("overwriteConfirmed").optionalBoolean("overwriteConfirmed") ?: false,
                body.get("historyConfirmed").optionalBoolean("historyConfirmed") ?: false,
                body.get("operationReason").optionalText("operationReason"),
            ),
        )
    }

    @GetMapping("/campuses/{campusId}/logs")
    @PreAuthorize("hasAuthority('org:calendar:logs')")
    open fun logs(
        @PathVariable campusId: Long,
        @RequestParam(required = false) date: String?,
        @RequestParam(required = false) batchId: String?,
        @RequestParam(required = false) actorId: String?,
        @RequestParam(required = false) occurredFrom: String?,
        @RequestParam(required = false) occurredTo: String?,
        @RequestParam(required = false) action: String?,
        @RequestParam(defaultValue = "1") page: Int,
        @RequestParam(defaultValue = "20") size: Int,
        @AuthenticationPrincipal principal: AccountPrincipal,
    ) = calendarResponse {
        if (page !in 1..(Int.MAX_VALUE / 100)) invalidCalendarField("page", "请输入有效页码")
        if (size !in 1..100) invalidCalendarField("size", "每页支持 1–100 条")
        val from = occurredFrom?.calendarInstant("occurredFrom")
        val to = occurredTo?.calendarInstant("occurredTo")
        if (from != null && to != null && from > to) invalidCalendarField("occurredTo", "结束时间不能早于开始时间")
        queries.logs(
            principal, campusId,
            CampusCalendarAuditFilter(
                date?.calendarDate("date"), batchId?.positiveId("batchId"), actorId?.positiveId("actorId"),
                from, to, action?.calendarEnum<CampusCalendarAuditAction>("action"), page, size,
            ),
        )
    }

    private companion object {
        val PREVIEW_TOKEN = Regex("[A-Za-z0-9_-]{43}")
    }
}

@RestController
@RequestMapping("/api/org/campuses")
open class CampusCalendarLifecycleController(private val commands: CampusCalendarChangeService) {
    @PostMapping("/{campusId}/lifecycle")
    @PreAuthorize("hasAuthority('org:campus:lifecycle')")
    open fun revise(
        @PathVariable campusId: Long,
        @RequestBody body: JsonNode,
        @AuthenticationPrincipal principal: AccountPrincipal,
    ) = calendarResponse {
        body.requireObject("body")
        val active = body.get("active").optionalBoolean("active") ?: invalidCalendarField("active", "请指定校区启用状态")
        commands.setActive(principal, campusId, active)
    }
}

private fun <T> calendarResponse(action: () -> T): ApiResponse<T> = try {
    ApiResponse.ok(action())
} catch (exception: InvalidCampusCalendarException) {
    val data = mutableMapOf<String, Any>("fieldErrors" to mapOf(exception.field to exception.message))
    exception.reason?.let { data["reason"] = it }
    throw BizException(ErrorCode.PARAM_INVALID, data = data)
} catch (exception: CampusCalendarConflictException) {
    throw BizException(
        ErrorCode.OPTIMISTIC_LOCK_CONFLICT,
        data = mapOf("reason" to exception.reason, "currentRevision" to exception.currentRevision?.toString()),
    )
} catch (exception: CampusCalendarRuleException) {
    throw BizException(ErrorCode.INVARIANT_VIOLATED, data = mapOf("reason" to exception.reason))
} catch (_: CampusCalendarAccessException) {
    throw AccessDeniedException("无权访问此校区日历")
}

private val DATE = Regex("[1-9][0-9]{3}-[0-9]{2}-[0-9]{2}")
private val POSITIVE_ID = Regex("[1-9][0-9]{0,18}")
private fun String.calendarDate(field: String): LocalDate {
    if (!DATE.matches(this)) invalidCalendarField(field, "请输入有效的 YYYY-MM-DD 日期")
    return try {
        LocalDate.parse(this)
    } catch (_: DateTimeParseException) {
        invalidCalendarField(field, "请输入有效的 YYYY-MM-DD 日期")
    }
}

private fun String.calendarInstant(field: String): Instant = try {
    Instant.parse(this)
} catch (_: DateTimeParseException) {
    invalidCalendarField(field, "请输入含时区偏移的 ISO 8601 时间")
}

private inline fun <reified T : Enum<T>> String.calendarEnum(field: String): T =
    enumValues<T>().firstOrNull { it.name == this } ?: invalidCalendarField(field, "选项无效")

private fun String.positiveId(field: String): Long =
    takeIf(POSITIVE_ID::matches)?.toLongOrNull() ?: invalidCalendarField(field, "请输入正整数字符串")

private fun JsonNode?.requireObject(field: String): JsonNode =
    this?.takeIf(JsonNode::isObject) ?: invalidCalendarField(field, "必须是对象")

private fun JsonNode?.requireText(field: String): String =
    optionalText(field) ?: invalidCalendarField(field, "必须是字符串")

private fun JsonNode?.optionalText(field: String): String? = when {
    this == null || isNull -> null
    isTextual -> stringValue()
    else -> invalidCalendarField(field, "必须是字符串")
}

private fun JsonNode?.optionalBoolean(field: String): Boolean? = when {
    this == null || isNull -> null
    isBoolean -> booleanValue()
    else -> invalidCalendarField(field, "必须是布尔值")
}

private fun JsonNode?.strings(field: String): List<String>? = when {
    this == null || isNull -> null
    isArray -> mapIndexed { index, node -> node.requireText("$field[$index]") }
    else -> invalidCalendarField(field, "必须是数组")
}
