package com.kmpc.platform.web

import java.time.LocalDate
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper
import kotlin.test.assertEquals

/**
 * **日期边界 JSON 契约测试**：占位日期不能泄漏到前端，正常业务日期保持 ISO 格式。
 */
class JsonDateBoundarySerializationTest {

    private val mapper = JsonMapper.builder()
        .apply(ApiWebAutoConfiguration().longToStringJsonMapperBuilderCustomizer()::customize)
        .apply(ApiWebAutoConfiguration().dateBoundaryJsonMapperBuilderCustomizer()::customize)
        .build()

    @Test
    fun `系统边界日期输出为 null`() {
        val payload = mapOf(
            "min" to LocalDate.MIN,
            "earliest" to LocalDate.of(1970, 1, 1),
            "max" to LocalDate.MAX,
            "latest" to LocalDate.of(9999, 1, 1),
        )

        assertEquals("""{"min":null,"earliest":null,"max":null,"latest":null}""", mapper.writeValueAsString(payload))
    }

    @Test
    fun `普通业务日期保持 ISO 格式`() {
        val payload = mapOf("fromDate" to LocalDate.of(2026, 9, 1))

        assertEquals("""{"fromDate":"2026-09-01"}""", mapper.writeValueAsString(payload))
    }

    @Test
    fun `Long 字符串契约不受日期定制影响`() {
        val payload = mapOf("id" to 10000010000200001L, "fromDate" to LocalDate.of(2026, 9, 1))

        assertEquals("""{"id":"10000010000200001","fromDate":"2026-09-01"}""", mapper.writeValueAsString(payload))
    }
}
