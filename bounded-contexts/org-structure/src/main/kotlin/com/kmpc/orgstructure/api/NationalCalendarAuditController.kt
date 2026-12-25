package com.kmpc.orgstructure.api

import com.kmpc.contracts.response.ApiResponse
import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.orgstructure.application.query.NationalCalendarAuditAction
import com.kmpc.orgstructure.application.query.NationalCalendarAuditFilter
import com.kmpc.orgstructure.application.query.NationalCalendarAuditPage
import com.kmpc.orgstructure.application.query.NationalCalendarAuditService
import org.springframework.format.annotation.DateTimeFormat
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.time.LocalDate
import java.time.OffsetDateTime

@RestController
@RequestMapping("/api/platform/calendar/national/logs")
open class NationalCalendarAuditController(private val audit: NationalCalendarAuditService) {
    @GetMapping
    @PreAuthorize("hasAuthority('platform:calendar:read')")
    open fun list(
        @RequestParam(required = false) year: Int?,
        @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) date: LocalDate?,
        @RequestParam(required = false) actorId: Long?,
        @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) occurredFrom: OffsetDateTime?,
        @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) occurredTo: OffsetDateTime?,
        @RequestParam(required = false) action: NationalCalendarAuditAction?,
        @RequestParam(defaultValue = "1") page: Int,
        @RequestParam(defaultValue = "20") size: Int,
    ): ApiResponse<NationalCalendarAuditPage> {
        val errors = buildMap {
            if (year != null && year !in 1000..9999) put("year", "请输入四位年份")
            if (date != null && date.year !in 1000..9999) put("date", "请输入有效的 YYYY-MM-DD 日期")
            if (actorId != null && actorId < 1) put("actorId", "账号 ID 必须为正整数")
            if (occurredFrom != null && occurredTo != null && occurredFrom.isAfter(occurredTo)) {
                put("occurredTo", "操作结束时间不得早于操作开始时间")
            }
            if (size !in 1..100) put("size", "每页支持 1–100 条日志")
            if (page < 1 || (page.toLong() - 1) * size > Int.MAX_VALUE) put("page", "页码超出范围")
        }
        if (errors.isNotEmpty()) throw BizException(ErrorCode.PARAM_INVALID, data = mapOf("fieldErrors" to errors))
        return ApiResponse.ok(
            audit.find(
                NationalCalendarAuditFilter(year, date, actorId, occurredFrom?.toInstant(), occurredTo?.toInstant(), action, page, size),
            ),
        )
    }
}
