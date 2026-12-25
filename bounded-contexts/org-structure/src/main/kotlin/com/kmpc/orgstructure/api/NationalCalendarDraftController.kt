package com.kmpc.orgstructure.api

import com.kmpc.contracts.response.ApiResponse
import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.contracts.security.AccountPrincipal
import com.kmpc.orgstructure.application.command.NationalCalendarYearService
import com.kmpc.orgstructure.domain.calendar.v2.CalendarDateType
import com.kmpc.orgstructure.domain.calendar.v2.InvalidNationalCalendarDraftException
import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarDraftIssue
import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarDraftRow
import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarRevisionConflictException
import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarYear
import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarYearInPastException
import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarYearState
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.JsonNode
import java.time.Instant
import java.time.LocalDate
import java.time.format.DateTimeParseException

@RestController
@RequestMapping("/api/platform/calendar/national/years")
open class NationalCalendarDraftController(private val years: NationalCalendarYearService) {
    @GetMapping("/{year}")
    @PreAuthorize("hasAuthority('platform:calendar:read')")
    open fun findYear(@PathVariable year: String): ApiResponse<NationalCalendarYearResponse> =
        ApiResponse.ok(years.findYear(parseYear(year)).let { it.toResponse(years.canMaintain(it)) })

    @PostMapping("/{year}/draft")
    @PreAuthorize("hasAuthority('platform:calendar:import')")
    open fun replaceDraft(
        @PathVariable year: String,
        @RequestBody body: JsonNode,
        @AuthenticationPrincipal principal: AccountPrincipal,
    ): ApiResponse<NationalCalendarYearResponse> {
        val annual = parseYear(year)
        val draft = parseDraft(body)
        val updated = try {
            years.replaceDraft(annual, draft.revision, draft.days, principal.accountId)
        } catch (exception: InvalidNationalCalendarDraftException) {
            throw invalidFields(exception.errors.associate { error ->
                val (field, message) = when (error.issue) {
                    NationalCalendarDraftIssue.WRONG_YEAR -> "date" to "必须属于目标年度"
                    NationalCalendarDraftIssue.DUPLICATE_DATE -> "date" to "日期重复"
                    NationalCalendarDraftIssue.INVALID_TYPE -> "type" to "必须是国家放假或国家调休补班"
                    NationalCalendarDraftIssue.MISSING_HOLIDAY_NAME -> "holidayName" to "请填写节假日名称"
                }
                "days[${error.rowNumber - 1}].$field" to message
            })
        } catch (exception: NationalCalendarRevisionConflictException) {
            throw BizException(
                ErrorCode.OPTIMISTIC_LOCK_CONFLICT,
                data = mapOf("reason" to "DRAFT_REVISION_CHANGED", "currentRevision" to exception.currentRevision?.toString()),
            )
        } catch (exception: NationalCalendarYearInPastException) {
            throw exception.toBusinessException()
        }
        return ApiResponse.ok(updated.toResponse(years.canMaintain(updated)))
    }

    private fun parseYear(raw: String): Int =
        raw.takeIf(YEAR_PATTERN::matches)?.toInt()
            ?: throw invalidFields(mapOf("year" to "请输入 1000–9999 的四位年份"))

    private fun parseDraft(body: JsonNode): DraftInput {
        if (!body.isObject) throw invalidFields(mapOf("body" to "请求体必须是对象"))
        val errors = linkedMapOf<String, String>()
        val expected = body.get("expectedRevision")
        val revision = expected?.text()?.takeIf(REVISION_PATTERN::matches)?.toLongOrNull()
        when {
            expected == null -> errors["expectedRevision"] = "必须显式提供修订，首次导入使用 null"
            !expected.isNull && revision == null -> errors["expectedRevision"] = "修订必须是正整数字符串或 null"
        }
        val daysNode = body.get("days")
        val days = if (daysNode?.isArray == true) {
            daysNode.mapIndexedNotNull { index, node -> parseDay(index, node, errors) }
        } else {
            errors["days"] = "必须是数组"
            emptyList()
        }
        if (errors.isNotEmpty()) throw invalidFields(errors)
        return DraftInput(revision, days)
    }

    private fun parseDay(index: Int, row: JsonNode, errors: MutableMap<String, String>): NationalCalendarDraftRow? {
        val path = "days[$index]"
        if (!row.isObject) {
            errors[path] = "日期条目必须是对象"
            return null
        }
        val date = row.get("date")?.text()?.takeIf(DATE_PATTERN::matches)?.let(::parseDate)
        val type = row.get("type")?.text()?.let { raw -> CalendarDateType.entries.find { it.name == raw } }
        val name = row.get("holidayName")?.text()?.trim()?.takeIf { it.isNotEmpty() }
        if (date == null) errors["$path.date"] = "请输入有效的 YYYY-MM-DD 日期"
        if (type == null) errors["$path.type"] = "必须是国家放假或国家调休补班"
        if (name == null) {
            errors["$path.holidayName"] = "请填写节假日名称"
        } else if (name.toByteArray(Charsets.UTF_8).size > HOLIDAY_NAME_MAX_BYTES) {
            errors["$path.holidayName"] = "节假日名称不能超过 65,535 个 UTF-8 字节"
        }
        return if (date != null && type != null && name != null) NationalCalendarDraftRow(date, type, name) else null
    }

    private fun parseDate(raw: String): LocalDate? = try {
        LocalDate.parse(raw)
    } catch (_: DateTimeParseException) {
        null
    }

    private fun JsonNode.text(): String? = if (isTextual) stringValue() else null

    private fun invalidFields(errors: Map<String, String>): BizException =
        BizException(ErrorCode.PARAM_INVALID, data = mapOf("fieldErrors" to errors))

    private data class DraftInput(val revision: Long?, val days: List<NationalCalendarDraftRow>)

    private companion object {
        val YEAR_PATTERN = Regex("[1-9][0-9]{3}")
        val DATE_PATTERN = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")
        val REVISION_PATTERN = Regex("[1-9][0-9]*")
        const val HOLIDAY_NAME_MAX_BYTES = 65_535
    }
}

data class NationalCalendarYearResponse(
    val year: Int,
    val state: NationalCalendarYearState,
    val revision: String?,
    val days: List<NationalCalendarDayResponse>,
    val publishedRevision: String?,
    val publishedAt: Instant?,
    val canMaintain: Boolean,
)

data class NationalCalendarDayResponse(val date: String, val type: CalendarDateType, val holidayName: String)

private fun NationalCalendarYear.toResponse(canMaintain: Boolean): NationalCalendarYearResponse = NationalCalendarYearResponse(
    year,
    state,
    revision?.toString(),
    days.map { NationalCalendarDayResponse(it.date.toString(), it.type, checkNotNull(it.holidayName)) },
    publishedRevision?.toString(),
    publishedAt,
    canMaintain,
)

internal fun NationalCalendarYearInPastException.toBusinessException(): BizException = BizException(
    ErrorCode.INVARIANT_VIOLATED,
    message ?: ErrorCode.INVARIANT_VIOLATED.msg,
    data = mapOf("reason" to "NATIONAL_YEAR_IN_PAST"),
)
