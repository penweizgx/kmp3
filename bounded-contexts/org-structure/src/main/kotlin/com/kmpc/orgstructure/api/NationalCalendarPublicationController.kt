package com.kmpc.orgstructure.api

import com.kmpc.contracts.response.ApiResponse
import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.contracts.security.AccountPrincipal
import com.kmpc.orgstructure.application.command.NationalCalendarPublicationService
import com.kmpc.orgstructure.domain.calendar.v2.CalendarDateFact
import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarPublicationActorMismatchException
import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarPublicationConfirmationChangedException
import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarPublicationConfirmationRequiredException
import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarPublicationPreviewExpiredException
import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarPublicationPreviewResult
import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarPublicationReceipt
import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarRevisionConflictException
import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarYearInPastException
import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarYearNotDraftException
import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarYearState
import org.springframework.security.access.AccessDeniedException
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.JsonNode
import java.time.Instant

@RestController
@RequestMapping("/api/platform/calendar/national/years/{year}/publication")
open class NationalCalendarPublicationController(private val publications: NationalCalendarPublicationService) {

    @PostMapping("/preview")
    @PreAuthorize("hasAuthority('platform:calendar:read')")
    open fun preview(
        @PathVariable year: String,
        @RequestBody body: JsonNode,
        @AuthenticationPrincipal principal: AccountPrincipal,
    ): ApiResponse<NationalCalendarPublicationPreviewResponse> {
        val annual = parseYear(year)
        val expectedRevision = parseExpectedRevision(body)
        val preview = try {
            publications.preview(annual, expectedRevision, principal.accountId)
        } catch (exception: NationalCalendarRevisionConflictException) {
            throw revisionConflict(exception)
        } catch (exception: NationalCalendarYearInPastException) {
            throw exception.toBusinessException()
        } catch (exception: NationalCalendarYearNotDraftException) {
            throw yearNotDraft()
        }
        return ApiResponse.ok(preview.toResponse())
    }

    @PostMapping("/confirm")
    @PreAuthorize("hasAuthority('platform:calendar:publish')")
    open fun confirm(
        @PathVariable year: String,
        @RequestBody body: JsonNode,
        @AuthenticationPrincipal principal: AccountPrincipal,
    ): ApiResponse<NationalCalendarPublicationReceiptResponse> {
        val annual = parseYear(year)
        val confirmation = parseConfirmation(body)
        val receipt = try {
            publications.confirm(annual, confirmation.previewToken, confirmation.publishConfirmed, principal.accountId)
        } catch (exception: NationalCalendarRevisionConflictException) {
            throw revisionConflict(exception)
        } catch (exception: NationalCalendarYearInPastException) {
            throw exception.toBusinessException()
        } catch (exception: NationalCalendarYearNotDraftException) {
            throw yearNotDraft()
        } catch (exception: NationalCalendarPublicationPreviewExpiredException) {
            throw BizException(
                ErrorCode.OPTIMISTIC_LOCK_CONFLICT,
                data = mapOf("reason" to "PREVIEW_EXPIRED"),
            )
        } catch (exception: NationalCalendarPublicationConfirmationRequiredException) {
            throw BizException(
                ErrorCode.INVARIANT_VIOLATED,
                data = mapOf("reason" to "PUBLISH_CONFIRMATION_REQUIRED"),
            )
        } catch (exception: NationalCalendarPublicationConfirmationChangedException) {
            throw BizException(
                ErrorCode.OPTIMISTIC_LOCK_CONFLICT,
                data = mapOf("reason" to "CONFIRMATION_INPUT_CHANGED"),
            )
        } catch (exception: NationalCalendarPublicationActorMismatchException) {
            throw AccessDeniedException("无权确认此国家日历发布预览")
        }
        return ApiResponse.ok(receipt.toResponse())
    }

    private fun parseYear(raw: String): Int =
        raw.takeIf(YEAR_PATTERN::matches)?.toInt()
            ?: throw invalidFields(mapOf("year" to "请输入 1000–9999 的四位年份"))

    private fun parseExpectedRevision(body: JsonNode): Long {
        if (!body.isObject) throw invalidFields(mapOf("body" to "请求体必须是对象"))
        val value = body.get("expectedRevision")?.text()
            ?.takeIf(REVISION_PATTERN::matches)
            ?.toLongOrNull()
            ?: throw invalidFields(mapOf("expectedRevision" to "修订必须是正整数字符串"))
        return value
    }

    private fun parseConfirmation(body: JsonNode): ConfirmationInput {
        if (!body.isObject) throw invalidFields(mapOf("body" to "请求体必须是对象"))
        val previewToken = body.get("previewToken")?.text()?.takeIf { it.isNotBlank() }
            ?: throw invalidFields(mapOf("previewToken" to "发布预览凭证不能为空"))
        val publishConfirmed = body.get("publishConfirmed")
            ?.takeIf { it.isBoolean }
            ?.booleanValue()
            ?: throw invalidFields(mapOf("publishConfirmed" to "必须显式提供布尔确认值"))
        return ConfirmationInput(previewToken, publishConfirmed)
    }

    private fun invalidFields(errors: Map<String, String>): BizException =
        BizException(ErrorCode.PARAM_INVALID, data = mapOf("fieldErrors" to errors))

    private fun revisionConflict(exception: NationalCalendarRevisionConflictException) = BizException(
        ErrorCode.OPTIMISTIC_LOCK_CONFLICT,
        data = mapOf(
            "reason" to "DRAFT_REVISION_CHANGED",
            "currentRevision" to exception.currentRevision?.toString(),
        ),
    )

    private fun yearNotDraft() = BizException(
        ErrorCode.INVARIANT_VIOLATED,
        data = mapOf("reason" to "NATIONAL_YEAR_NOT_DRAFT"),
    )

    private data class ConfirmationInput(val previewToken: String, val publishConfirmed: Boolean)

    private fun JsonNode.text(): String? = if (isTextual) stringValue() else null

    private companion object {
        val YEAR_PATTERN = Regex("[1-9][0-9]{3}")
        val REVISION_PATTERN = Regex("[1-9][0-9]*")
    }
}

data class NationalCalendarPublicationPreviewResponse(
    val year: Int,
    val state: NationalCalendarYearState,
    val revision: String,
    val calendar: List<CalendarDateFact>,
    val specialDateCount: Int,
    val previewToken: String,
    val expiresAt: Instant,
)

data class NationalCalendarPublicationReceiptResponse(
    val year: Int,
    val state: NationalCalendarYearState,
    val revision: String,
    val publishedAt: Instant,
)

private fun NationalCalendarPublicationPreviewResult.toResponse() = NationalCalendarPublicationPreviewResponse(
    year,
    NationalCalendarYearState.DRAFT,
    draftRevision.toString(),
    calendar,
    specialDateCount,
    previewToken,
    expiresAt,
)

private fun NationalCalendarPublicationReceipt.toResponse() = NationalCalendarPublicationReceiptResponse(
    year,
    NationalCalendarYearState.PUBLISHED,
    revision.toString(),
    publishedAt,
)
