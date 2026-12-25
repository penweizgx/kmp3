package com.kmpc.enrollment.domain.guardian

import com.kmpc.platform.domain.InvariantViolationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 联系人编号规则的纯单测（与学生编号、归属编号同构，三份刻意复述）。
 */
class GuardianNumberingTest {

    private val tenantId = 9_000_801L

    @Test
    fun `联系人编号是租户号加五位序号 共十二位`() {
        val contactId = GuardianNumbering.guardianContactId(tenantId, 1)

        assertEquals(900_080_100_001L, contactId)
        assertEquals(12, contactId.toString().length)
    }

    @Test
    fun `反解租户号与序号`() {
        val contactId = GuardianNumbering.guardianContactId(tenantId, 42)

        assertEquals(tenantId, GuardianNumbering.tenantIdOf(contactId))
        assertEquals(42, GuardianNumbering.guardianContactSequenceOf(contactId))
        assertTrue(GuardianNumbering.isGuardianContactId(contactId))
        assertTrue(GuardianNumbering.isGuardianContactIdOf(tenantId, contactId))
        assertFalse(GuardianNumbering.isGuardianContactIdOf(9_000_802L, contactId))
    }

    @Test
    fun `租户号或序号越界抛不变量异常`() {
        assertFailsWith<InvariantViolationException> {
            GuardianNumbering.guardianContactId(GuardianNumbering.MIN_TENANT_ID - 1, 1)
        }
        assertFailsWith<InvariantViolationException> {
            GuardianNumbering.guardianContactId(GuardianNumbering.MAX_TENANT_ID + 1, 1)
        }
        assertFailsWith<InvariantViolationException> { GuardianNumbering.guardianContactId(tenantId, 0) }
        assertFailsWith<InvariantViolationException> {
            GuardianNumbering.guardianContactId(tenantId, GuardianNumbering.MAX_SEQUENCE + 1)
        }
    }
}
