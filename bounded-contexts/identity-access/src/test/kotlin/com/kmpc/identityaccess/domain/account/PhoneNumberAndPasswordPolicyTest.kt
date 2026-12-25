package com.kmpc.identityaccess.domain.account

import com.kmpc.platform.domain.InvariantViolationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 手机号与口令策略（R1/R2）的纯单测：规则只有一处实现，就必须有一处用例钉住它。 */
class PhoneNumberAndPasswordPolicyTest {

    @Test
    fun `手机号归一化去掉空格与连字符`() {
        assertEquals("13800000000", PhoneNumber.of("138 0000 0000").value)
        assertEquals("13800000000", PhoneNumber.of("138-0000-0000").value)
        assertEquals("13800000000", PhoneNumber.of("13800000000").value)
    }

    @Test
    fun `手机号按值比较`() {
        assertEquals(PhoneNumber.of("13800000000"), PhoneNumber.of("138 0000 0000"))
        assertEquals(PhoneNumber.of("13800000000").hashCode(), PhoneNumber.of("13800000000").hashCode())
    }

    @Test
    fun `非法手机号被拒绝`() {
        listOf("", "12345", "12800000000", "138000000000", "abcdefghijk").forEach { raw ->
            assertFailsWith<InvariantViolationException>("期望拒绝：$raw") { PhoneNumber.of(raw) }
            assertFalse(PhoneNumber.isValid(raw))
        }
    }

    @Test
    fun `口令长度边界`() {
        PasswordPolicy.requireAcceptable("123456")     // 下界
        PasswordPolicy.requireAcceptable("a".repeat(16)) // 上界

        assertFailsWith<InvariantViolationException> { PasswordPolicy.requireAcceptable("12345") }
        assertFailsWith<InvariantViolationException> { PasswordPolicy.requireAcceptable("a".repeat(17)) }
        assertFailsWith<InvariantViolationException> { PasswordPolicy.requireAcceptable("") }
        assertFailsWith<InvariantViolationException> { PasswordPolicy.requireAcceptable("123 456") }
    }

    @Test
    fun `凭据值对象拒绝空字段`() {
        assertFailsWith<InvariantViolationException> { Credential("", "hash") }
        assertFailsWith<InvariantViolationException> { Credential(Credential.BCRYPT_V1, " ") }
        assertTrue(Credential(Credential.BCRYPT_V1, "hash").salt == null)
    }
}
