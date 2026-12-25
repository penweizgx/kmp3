package com.kmpc.enrollment.domain.guardian

import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 联系电话值规则的纯单测（**本文件与前端 `isMobilePhone` 是同一口径的两份复述**）。
 *
 * 这些断言就是 `docs/API.md` §3.10 端点 58/59 的"电话"守卫：非法一律 `400 + 90001`。
 */
class GuardianPhoneTest {

    @Test
    fun `合法手机号 去空白后通过`() {
        assertEquals("13800138000", GuardianPhone.requireValid("13800138000"))
        assertEquals("13800138000", GuardianPhone.requireValid("  13800138000  "))
        assertEquals("19912345678", GuardianPhone.requireValid("19912345678"))
        assertEquals("15012345678", GuardianPhone.requireValid("15012345678"))
        assertEquals(11, GuardianPhone.LENGTH)
    }

    @Test
    fun `非法号码一律拒绝且是参数错误`() {
        val invalid = listOf(
            "12800138000", // 第二位 2（不是 3~9）
            "10800138000", // 第二位 0
            "23800138000", // 不是 1 开头
            "1380013800", // 10 位
            "138001380000", // 12 位
            "+8613800138000", // 不支持 +86 前缀
            "8613800138000",
            "138 0013 8000", // 不支持分隔符
            "138-0013-8000",
            "(138)00138000",
            "0571-88886666", // 座机
            "1380013800a",
            "",
            "   ",
        )
        for (raw in invalid) {
            val error = assertFailsWith<BizException>("「$raw」应被拒绝") { GuardianPhone.requireValid(raw) }
            assertEquals(ErrorCode.PARAM_INVALID, error.errorCode)
        }
    }

    @Test
    fun `形状检查不做归一化`() {
        assertTrue(GuardianPhone.isValid("13800138000"))
        assertFalse(GuardianPhone.isValid(" 13800138000"))
        assertEquals("13800138000", GuardianPhone.normalize(" 13800138000 "))
    }
}
