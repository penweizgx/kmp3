package com.kmpc.orgstructure.application.command

import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarDraftRow
import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarYear
import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarYearPort
import com.kmpc.platform.outbox.OutboxEventCodec
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.time.Clock

/** 国家年度草稿导入和查询入口。发布只能经带账号凭证的发布编排执行。 */
open class NationalCalendarYearService(
    private val years: NationalCalendarYearPort,
    private val clock: Clock,
    private val codec: OutboxEventCodec,
) {

    @Transactional("platformTransactionManager", readOnly = true)
    open fun findYear(year: Int): NationalCalendarYear {
        val unimported = NationalCalendarYear.unimported(year)
        return years.findYear(year) ?: unimported
    }

    open fun canMaintain(year: NationalCalendarYear): Boolean = year.canMaintain(clock.instant())

    @Transactional("platformTransactionManager", isolation = Isolation.READ_COMMITTED)
    open fun replaceDraft(
        year: Int,
        expectedRevision: Long?,
        rows: List<NationalCalendarDraftRow>,
        actorAccountId: Long,
    ): NationalCalendarYear {
        require(actorAccountId > 0) { "操作者账号必须有效" }
        val unimported = NationalCalendarYear.unimported(year)
        val previous = years.lockYear(year) ?: unimported
        val importedAt = clock.instant()
        previous.requireMaintainable(importedAt)
        val replacement = previous.replaceDraft(expectedRevision, rows)
        codec.checkNationalPublicationCapacity(replacement)
        if (replacement !== previous) years.replaceDraft(previous, replacement, actorAccountId, importedAt)
        return replacement
    }
}
