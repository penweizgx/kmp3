package com.kmpc.kmp3

import com.kmpc.contracts.response.ApiResponse
import jakarta.validation.constraints.Positive
import org.springframework.validation.annotation.Validated
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

data class Greeting(
    val message: String,
    val count: Int,
)

/**
 * 骨架自带的示例端点（Phase 0 的 `/api/hello/{name}`）。
 *
 * 2026-09-18 起也套统一返回体：**示例端点不该是外壳的例外**——
 * 它是新接口最容易被照抄的模板，这里留一个"不包外壳"的例子，
 * 后面就会长出第二个、第三个。
 */
@Validated
@RestController
@RequestMapping("/api")
class HelloController {

    @GetMapping("/hello/{name}")
    fun hello(
        @PathVariable name: String,
        @RequestParam(defaultValue = "1") @Positive count: Int,
    ): ApiResponse<Greeting> = ApiResponse.ok(Greeting(message = "Hello, $name!", count = count))
}
