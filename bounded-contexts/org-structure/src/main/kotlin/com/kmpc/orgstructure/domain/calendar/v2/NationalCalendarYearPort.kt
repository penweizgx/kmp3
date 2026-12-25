package com.kmpc.orgstructure.domain.calendar.v2

import java.time.Instant

interface NationalCalendarYearPort {
    fun findYear(year: Int): NationalCalendarYear?

    /** 在调用者事务内锁定年度，包括尚未导入的年度。 */
    fun lockYear(year: Int): NationalCalendarYear?

    fun replaceDraft(
        previous: NationalCalendarYear,
        replacement: NationalCalendarYear,
        actorAccountId: Long,
        importedAt: Instant,
    )

    fun savePublishedYear(publication: NationalCalendarYear)
}
