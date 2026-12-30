package com.kmpc.platform.web

import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.platform.domain.InvariantViolationException
import java.util.Locale
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletRequest
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * 国际化消息解析与资源包完整性守卫测试。
 *
 * 任何新增的 [ErrorCode] 若漏配 `messages.properties` / `messages_en.properties` / `messages_ko.properties`，
 * 本用例会立刻报红，防止“新增错误码却忘了国际化”。
 */
class ApiMessageResolverTest {

    private val resolver = ApiMessageResolver.default()
    private val messageSource = ApiMessageResolver.createDefaultMessageSource()

    @Test
    fun `所有 ErrorCode 在中文、英文、韩文资源包中都有定义`() {
        val missingZh = mutableListOf<String>()
        val missingEn = mutableListOf<String>()
        val missingKo = mutableListOf<String>()

        for (errorCode in ErrorCode.entries) {
            val key = errorCode.messageKey
            val zh = runCatching { messageSource.getMessage(key, null, Locale.SIMPLIFIED_CHINESE) }.getOrNull()
            val en = runCatching { messageSource.getMessage(key, null, Locale.US) }.getOrNull()
            val ko = runCatching { messageSource.getMessage(key, null, Locale.KOREA) }.getOrNull()

            if (zh.isNullOrBlank()) missingZh += "$errorCode ($key)"
            if (en.isNullOrBlank() || en == zh) missingEn += "$errorCode ($key)"
            if (ko.isNullOrBlank() || ko == zh) missingKo += "$errorCode ($key)"
        }

        assertEquals(emptyList(), missingZh, "zh-CN 缺失错误码文案：$missingZh")
        assertEquals(emptyList(), missingEn, "en-US 缺失或未翻译错误码文案：$missingEn")
        assertEquals(emptyList(), missingKo, "ko-KR 缺失或未翻译错误码文案：$missingKo")
    }

    @Test
    fun `Accept-Language 解析覆盖常见语种、权重列表与非法值回退`() {
        fun localeOf(header: String?): Locale {
            val req = MockHttpServletRequest()
            if (header != null) req.addHeader("Accept-Language", header)
            return resolver.resolveLocale(req)
        }

        assertEquals(Locale.SIMPLIFIED_CHINESE, localeOf(null))
        assertEquals(Locale.SIMPLIFIED_CHINESE, localeOf(""))
        assertEquals(Locale.SIMPLIFIED_CHINESE, localeOf("zh-CN"))
        assertEquals(Locale.US, localeOf("en-US"))
        assertEquals(Locale.ENGLISH, localeOf("en-GB"))
        assertEquals(Locale.KOREA, localeOf("ko-KR,ko;q=0.9,en-US;q=0.8"))
        assertEquals(Locale.US, localeOf("fr-FR;q=0.8,en-US;q=0.9"))
        assertEquals(Locale.SIMPLIFIED_CHINESE, localeOf("fr-FR"))
        assertEquals(Locale.SIMPLIFIED_CHINESE, localeOf("invalid;;;header"))
    }

    @Test
    fun `带 Long 主键参数的业务异常在各语言下不插入千分位逗号`() {
        val ex = BizException(
            errorCode = ErrorCode.EMPLOYEE_NOT_FOUND,
            message = "员工不存在：100000199999",
            messageKey = "error.employee_not_found.detail",
            messageArgs = arrayOf(100000199999L),
        )

        assertEquals("员工不存在：100000199999", resolver.resolveBizException(ex, Locale.SIMPLIFIED_CHINESE))
        assertEquals("Employee not found: 100000199999", resolver.resolveBizException(ex, Locale.US))
        assertEquals("직원을 찾을 수 없습니다: 100000199999", resolver.resolveBizException(ex, Locale.KOREA))
    }

    @Test
    fun `未迁移定制中文文案的业务异常在非中文环境自动回退到错误码国际化文案`() {
        val ex = BizException(ErrorCode.EMPLOYEE_NOT_FOUND, "员工不存在：100000199999")

        assertEquals("员工不存在：100000199999", resolver.resolveBizException(ex, Locale.SIMPLIFIED_CHINESE))
        assertEquals("Employee not found", resolver.resolveBizException(ex, Locale.US))
        assertEquals("직원을 찾을 수 없습니다", resolver.resolveBizException(ex, Locale.KOREA))
    }

    @Test
    fun `领域不变量异常支持带参数消息键并在未迁移时非中文回退`() {
        val keyed = InvariantViolationException(
            message = "口令长度必须在 6~16 位之间",
            messageKey = "domain.password.length",
            messageArgs = arrayOf(6, 16),
        )
        assertEquals("口令长度必须在 6~16 位之间", resolver.resolveInvariantException(keyed, Locale.SIMPLIFIED_CHINESE))
        assertEquals("Password length must be between 6 and 16 characters", resolver.resolveInvariantException(keyed, Locale.US))
        assertEquals("비밀번호 길이는 6~16자여야 합니다", resolver.resolveInvariantException(keyed, Locale.KOREA))

        val unkeyed = InvariantViolationException("员工已离职，不能改档")
        assertEquals("员工已离职，不能改档", resolver.resolveInvariantException(unkeyed, Locale.SIMPLIFIED_CHINESE))
        val enFallback = resolver.resolveInvariantException(unkeyed, Locale.US)
        assertNotEquals("员工已离职，不能改档", enFallback)
        assertTrue(enFallback.contains("Business rule violated"))
    }
}
