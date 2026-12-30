package com.kmpc.identityaccess.infrastructure.security

import com.kmpc.contracts.response.ErrorCode
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ApiErrorWriterTest {

    private val writer = ApiErrorWriter()

    @Test
    fun `安全过滤器错误响应按 Accept-Language 返回对应语言文案`() {
        val enReq = MockHttpServletRequest().apply { addHeader("Accept-Language", "en-US") }
        val enRes = MockHttpServletResponse()
        writer.write(enReq, enRes, ErrorCode.UNAUTHENTICATED)

        assertEquals(401, enRes.status)
        assertTrue(enRes.contentAsString.contains("Unauthenticated: missing or invalid access token"))

        val koReq = MockHttpServletRequest().apply { addHeader("Accept-Language", "ko-KR") }
        val koRes = MockHttpServletResponse()
        writer.write(koReq, koRes, ErrorCode.TENANT_ACCESS_DENIED)

        assertEquals(400, koRes.status)
        assertTrue(koRes.contentAsString.contains("해당 테넌트에 접근할 수 없습니다"))
    }
}
