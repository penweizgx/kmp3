package com.kmpc.platform.web

import org.junit.jupiter.api.Test
import tools.jackson.core.type.TypeReference
import tools.jackson.databind.json.JsonMapper
import kotlin.test.assertEquals

/**
 * **Long JSON 契约测试**：这是前端联调的精度底线，必须钉死在共享框架层。
 *
 * 只测装配注入的定制器本身；MVC 消息转换器如何拿这份 mapper 由 Boot 自动装配保障，
 * 各上下文的 API IT 会继续覆盖真实响应路径。
 */
class JsonLongSerializationTest {

    private val customizer = ApiWebAutoConfiguration()
        .longToStringJsonMapperBuilderCustomizer()

    private val mapper = JsonMapper.builder()
        .apply(customizer::customize)
        .build()

    @Test
    fun `Long 输出为字符串以避免 JS 精度丢失`() {
        val payload = mapOf(
            "id" to 10000010000200001L,
            "safeCount" to 3L,
            "nullableId" to null,
        )

        assertEquals(
            """{"id":"10000010000200001","safeCount":"3","nullableId":null}""",
            mapper.writeValueAsString(payload),
        )
    }

    @Test
    fun `前端提交的字符串 id 仍能绑定到 Long`() {
        val json = """{"id":"10000010000200001","safeCount":"3"}"""

        val payload = mapper.readValue(json, object : TypeReference<Map<String, Long>>() {})

        assertEquals(10000010000200001L, payload["id"])
        assertEquals(3L, payload["safeCount"])
    }
}
