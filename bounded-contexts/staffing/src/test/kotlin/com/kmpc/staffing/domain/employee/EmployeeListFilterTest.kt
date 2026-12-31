package com.kmpc.staffing.domain.employee

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EmployeeListFilterTest {

    @Test
    fun `缺省筛选条件不启用任何过滤（含 activeTeacherOnly）`() {
        val filter = EmployeeListFilter()
        assertNull(filter.unitId)
        assertNull(filter.status)
        assertNull(filter.keyword)
        assertFalse(filter.activeTeacherOnly)
    }

    @Test
    fun `activeTeacherOnly 可与 unitId-status-keyword 自由组合`() {
        val keyword = EmployeeListKeyword.parse("张老师")
        val filter = EmployeeListFilter(
            unitId = 100000100002L,
            status = EmployeeStatus.ACTIVE,
            keyword = keyword,
            activeTeacherOnly = true,
        )
        assertEquals(100000100002L, filter.unitId)
        assertEquals(EmployeeStatus.ACTIVE, filter.status)
        assertEquals(keyword, filter.keyword)
        assertTrue(filter.activeTeacherOnly)
    }
}
