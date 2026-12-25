package com.kmpc.orgstructure.domain.port

fun interface CalendarMutationLock {
    fun lockYear(year: Int)
}
