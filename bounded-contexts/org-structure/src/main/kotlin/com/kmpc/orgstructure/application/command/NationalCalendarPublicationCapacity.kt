package com.kmpc.orgstructure.application.command

import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarYear
import com.kmpc.orgstructure.domain.event.NationalCalendarYearPublishedEvt
import com.kmpc.orgstructure.domain.event.toPublishedDay
import com.kmpc.platform.outbox.OutboxEventCodec
import java.time.Instant

internal fun OutboxEventCodec.checkNationalPublicationCapacity(draft: NationalCalendarYear) {
    // 为确认账号、发布修订和纳秒时间预留发布事件元数据空间。
    checkNationalPublicationCapacity(
        NationalCalendarYearPublishedEvt(
            year = draft.year,
            revisionBefore = Long.MAX_VALUE,
            revision = Long.MAX_VALUE,
            publishedAt = Instant.parse("9999-12-31T23:59:59.999999999Z"),
            actorAccountId = Long.MAX_VALUE,
            days = draft.days.map { it.toPublishedDay() },
        ),
    )
}

internal fun OutboxEventCodec.checkNationalPublicationCapacity(event: NationalCalendarYearPublishedEvt) {
    if (encode(event).payload.toByteArray(Charsets.UTF_8).size > 65_535) {
        throw BizException(
            ErrorCode.PARAM_INVALID,
            data = mapOf("fieldErrors" to mapOf("days" to "全年日期发布清单过大，请缩短节假日名称")),
        )
    }
}
