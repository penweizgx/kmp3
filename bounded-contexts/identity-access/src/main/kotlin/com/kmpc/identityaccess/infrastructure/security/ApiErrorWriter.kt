package com.kmpc.identityaccess.infrastructure.security

import com.kmpc.contracts.response.ApiResponse
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.platform.web.ApiMessageResolver
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.http.MediaType
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.json.JsonMapper

/**
 * 安全层的错误响应写出器：**与全局 advice 同一形状**（`{code,data,msg}`）。
 *
 * ## 为什么安全层不能复用 `GlobalExceptionHandler`
 *
 * 过滤器链在 `DispatcherServlet` **之前**执行，`@RestControllerAdvice` 只能拦到进入控制器之后的异常。
 * 因此 401（未认证）与 403（无权限码）这两类**必然发生在 advice 够不着的地方**——
 * 改造前它们由 Spring 默认机制写出：`HttpStatusEntryPoint` → `sendError(401)` →
 * 容器 ERROR 派发到 `/error` → Boot 默认体 `{timestamp,status,error,path}`。
 * 那就是"第五种错误形状"的来源，前端要为它单独写一套兜底。
 *
 * 这里改成**直接写响应体**（`setStatus` + JSON，不 `sendError`）：
 * 既统一了形状，也顺带取消了那次 ERROR 派发——少一次派发就少一类"状态码被掩盖"的隐患。
 *
 * ## 为什么自带默认 `ObjectMapper`
 *
 * 与 `JwtAuthenticationFilter` 同一理由：拒绝路径只序列化一个固定的 [ApiResponse]，
 * 不需要任何自定义模块，而"安全路径依赖容器里的某个 Bean"会让可用性取决于装配顺序。
 */
class ApiErrorWriter(
    private val mapper: ObjectMapper = JsonMapper.builder().build(),
    private val messageResolver: ApiMessageResolver = ApiMessageResolver.default(),
) {

    fun write(request: HttpServletRequest, response: HttpServletResponse, errorCode: ErrorCode) {
        val locale = messageResolver.resolveLocale(request)
        write(response, errorCode, messageResolver.resolve(errorCode, locale))
    }

    fun write(response: HttpServletResponse, errorCode: ErrorCode, msg: String = errorCode.msg) {
        response.status = errorCode.httpStatus
        response.contentType = MediaType.APPLICATION_JSON_VALUE
        response.characterEncoding = Charsets.UTF_8.name()
        mapper.writeValue(response.outputStream, ApiResponse.fail(errorCode, msg))
    }
}
