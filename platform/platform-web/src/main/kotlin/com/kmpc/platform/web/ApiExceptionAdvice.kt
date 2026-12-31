package com.kmpc.platform.web

import com.kmpc.contracts.response.ApiResponse
import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.contracts.security.AccessLogAttributes
import com.kmpc.platform.domain.InvariantViolationException
import com.kmpc.platform.persistence.tenant.TenantContextMissingException
import jakarta.servlet.http.HttpServletRequest
import jakarta.validation.ConstraintViolationException
import org.slf4j.LoggerFactory
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.dao.OptimisticLockingFailureException
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.security.access.AccessDeniedException
import org.springframework.beans.TypeMismatchException
import org.springframework.security.core.AuthenticationException
import org.springframework.web.bind.ServletRequestBindingException
import org.springframework.web.HttpMediaTypeNotSupportedException
import org.springframework.web.HttpRequestMethodNotSupportedException
import org.springframework.web.bind.MethodArgumentNotValidException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes
import org.springframework.web.method.annotation.HandlerMethodValidationException
import org.springframework.web.servlet.resource.NoResourceFoundException

/**
 * 全项目唯一的异常 → `ApiResponse` 映射（保留真实 HTTP 状态码，500 对外仅返单句通用文案）。
 * 业务异常由 [BizException] 自带错误码，基座/框架异常在此翻译，安全层 401/403 由过滤器链处理；
 * 完整分工与收敛背景见 `docs/backend/design-notes/platform-and-app.md` §1.1。
 */
@RestControllerAdvice
class ApiExceptionAdvice(
    private val messageResolver: ApiMessageResolver = ApiMessageResolver.default(),
) {

    /**
     * 业务异常：错误码、状态码、文案全部由异常自带，并按请求语言解析国际化文案。
     *
     * 不打堆栈：业务异常是**预期内**的控制流（"员工不存在"不是故障），
     * 打 ERROR 会让日志里真正的故障被淹没。用 INFO 记一行，够排查"谁拒的、拒了什么"。
     */
    @ExceptionHandler(BizException::class)
    fun handleBiz(exception: BizException, request: HttpServletRequest): ResponseEntity<ApiResponse<Any?>> {
        log.info(
            "业务异常 {} {} → {}：{}",
            request.method,
            request.requestURI,
            exception.errorCode,
            exception.message,
        )
        val locale = messageResolver.resolveLocale(request)
        return respond(
            exception.errorCode,
            messageResolver.resolveBizException(exception, locale),
            exception.data,
            request,
        )
    }

    /**
     * 聚合/值对象的通用不变量被破坏（`AggregateRoot.requireInvariant`）→ 400。
     *
     * 统一到 **400** 的理由见 [ErrorCode.INVARIANT_VIOLATED]：这类异常绝大多数是内容/格式校验
     * （"手机号格式不正确"），答成 409 是错的。真正需要 409 的**具体冲突**由带 409 码的
     * `BizException` 表达（日历覆盖冲突 20003、账号/员工已关联 30003/30004）。
     */
    @ExceptionHandler(InvariantViolationException::class)
    fun handleInvariantViolation(
        exception: InvariantViolationException,
        request: HttpServletRequest,
    ): ResponseEntity<ApiResponse<Any?>> {
        log.info("不变量被拒绝 {} {}：{}", request.method, request.requestURI, exception.message)
        val locale = messageResolver.resolveLocale(request)
        return respond(
            ErrorCode.INVARIANT_VIOLATED,
            messageResolver.resolveInvariantException(exception, locale),
            request = request,
        )
    }

    /**
     * 租户上下文缺失 → 400。
     *
     * 客户端动作明确（补 `X-Tenant-Id` 请求头），因此 400 而不是 500——
     * 它**不是**服务端故障，而是调用方式问题。
     */
    @ExceptionHandler(TenantContextMissingException::class)
    fun handleTenantContextMissing(
        exception: TenantContextMissingException,
        request: HttpServletRequest,
    ): ResponseEntity<ApiResponse<Any?>> {
        val locale = messageResolver.resolveLocale(request)
        return respond(
            ErrorCode.TENANT_CONTEXT_MISSING,
            messageResolver.resolveTenantContextMissing(exception.message, locale),
            request = request,
        )
    }

    /**
     * `@Valid` 校验失败 → 400，字段级原因进 `data.fieldErrors`。
     *
     * 字段明细**必须**带上：只回一句"参数校验失败"会让调用方逐个字段试。
     * 放 `data` 而不是拼进 `msg`——`msg` 是给人读的一句话，不该被客户端解析。
     */
    @ExceptionHandler(MethodArgumentNotValidException::class)
    fun handleValidation(
        exception: MethodArgumentNotValidException,
        request: HttpServletRequest,
    ): ResponseEntity<ApiResponse<Any?>> {
        val locale = messageResolver.resolveLocale(request)
        val fieldErrors = exception.bindingResult.fieldErrors
            .associate { it.field to messageResolver.resolve(it, locale) }
        val msg = messageResolver.resolveValidationSummary(fieldErrors, locale)
        return respond(ErrorCode.PARAM_INVALID, msg, mapOf("fieldErrors" to fieldErrors), request)
    }

    /**
     * 查询参数/路径变量的约束校验失败（`@Validated` + `@Positive` 这类）→ 400。
     *
     * **这一条是实测补上的**：它抛的是 `jakarta.validation.ConstraintViolationException`，
     * 与请求体校验的 `MethodArgumentNotValidException` **不是同一个异常**。
     * 没有这条时它会落进兜底 handler 变成 **500**（改造前由 Boot 的默认处理器给 400）——
     * 实测现象：`GET /api/hello/x?count=0` 返回 500 `SYSTEM_ERROR`。
     * 教训：**兜底 handler 会把"框架本来能处理好的异常"降级成 500**，所以每引入一个兜底，
     * 都要把框架会抛的异常逐类点名。
     */
    @ExceptionHandler(ConstraintViolationException::class)
    fun handleConstraintViolation(
        exception: ConstraintViolationException,
        request: HttpServletRequest,
    ): ResponseEntity<ApiResponse<Any?>> {
        val locale = messageResolver.resolveLocale(request)
        val fieldErrors = exception.constraintViolations.associate {
            it.propertyPath.toString() to it.message
        }
        return respond(
            ErrorCode.PARAM_INVALID,
            messageResolver.resolve(ErrorCode.PARAM_INVALID, locale),
            mapOf("fieldErrors" to fieldErrors),
            request,
        )
    }

    /**
     * 控制器方法参数校验失败（Spring 6.1+ 内建的方法级校验，无需 `@Validated`）→ 400。
     *
     * 与上一条同源、不同异常类型：Spring 会按"有没有 `@Validated`（AOP 代理路径）"抛不同的异常，
     * 两条都要接，否则总有一条路径会掉进兜底 500。
     */
    @ExceptionHandler(HandlerMethodValidationException::class)
    fun handleMethodValidation(
        exception: HandlerMethodValidationException,
        request: HttpServletRequest,
    ): ResponseEntity<ApiResponse<Any?>> {
        val locale = messageResolver.resolveLocale(request)
        val defaultName = messageResolver.defaultParamName(locale)
        val fieldErrors = exception.parameterValidationResults.flatMap { result ->
            val name = result.methodParameter.parameterName ?: defaultName
            result.resolvableErrors.map { name to messageResolver.resolve(it, locale) }
        }.toMap()
        return respond(
            ErrorCode.PARAM_INVALID,
            messageResolver.resolve(ErrorCode.PARAM_INVALID, locale),
            mapOf("fieldErrors" to fieldErrors),
            request,
        )
    }

    /**
     * 请求参数绑定失败（缺必需查询参数、缺请求头、类型转换失败）→ 400。
     *
     * `MissingServletRequestParameterException` / `MissingRequestHeaderException` /
     * `MethodArgumentTypeMismatchException` 都会走到这里（后者的父类不同，另有一条分支）。
     * **不接它们就会被兜底 handler 降级成 500**——与 `ConstraintViolationException` 是同一类问题：
     * Boot 的默认处理器本来会给 400，加了兜底反而变 500。
     */
    @ExceptionHandler(ServletRequestBindingException::class, TypeMismatchException::class)
    fun handleBindingFailure(
        exception: Exception,
        request: HttpServletRequest,
    ): ResponseEntity<ApiResponse<Any?>> {
        val locale = messageResolver.resolveLocale(request)
        return respond(
            ErrorCode.PARAM_INVALID,
            messageResolver.resolveBindingFailure(exception, locale),
            request = request,
        )
    }

    /** 请求体不可解析（JSON 语法错、类型不匹配）→ 400。 */
    @ExceptionHandler(HttpMessageNotReadableException::class)
    fun handleUnreadableBody(
        exception: HttpMessageNotReadableException,
        request: HttpServletRequest,
    ): ResponseEntity<ApiResponse<Any?>> =
        respondLocalized(ErrorCode.REQUEST_BODY_UNREADABLE, request)

    /** 参数本身不合法（`IllegalArgumentException`）→ 400，中文环境沿用异常自带文案，非中文环境返回国际化文案。 */
    @ExceptionHandler(IllegalArgumentException::class)
    fun handleIllegalArgument(
        exception: IllegalArgumentException,
        request: HttpServletRequest,
    ): ResponseEntity<ApiResponse<Any?>> {
        val locale = messageResolver.resolveLocale(request)
        return respond(
            ErrorCode.ILLEGAL_ARGUMENT,
            messageResolver.resolveIllegalArgument(exception.message, locale),
            request = request,
        )
    }

    /**
     * `@PreAuthorize` 拒绝 → 403。
     *
     * **这一条不能省**：方法级鉴权是在方法拦截器里抛 `AccessDeniedException` 的，
     * 它发生在 DispatcherServlet 内部，因此**先**落到本 advice，而不是安全链的
     * `AccessDeniedHandler`（那个只管过滤器链自己抛出的拒绝）。没有这条时，
     * 兜底的 `Exception::class` 会把它当未预期异常吞成 **500**——
     * 实测现象就是"没有权限码的账号访问受保护端点得到 500 而不是 403"。
     *
     * 覆盖 `AuthorizationDeniedException`（Spring Security 6.3+ 的 `AccessDeniedException` 子类）。
     */
    @ExceptionHandler(AccessDeniedException::class)
    fun handleAccessDenied(exception: AccessDeniedException, request: HttpServletRequest):
        ResponseEntity<ApiResponse<Any?>> {
        log.warn("拒绝越权访问 {} {}：{}", request.method, request.requestURI, exception.message)
        return respondLocalized(ErrorCode.ACCESS_DENIED, request)
    }

    /**
     * 认证异常 → 401（兜底：正常路径由安全链的入口点直接写响应，走不到这里）。
     */
    @ExceptionHandler(AuthenticationException::class)
    fun handleAuthentication(
        exception: AuthenticationException,
        request: HttpServletRequest,
    ): ResponseEntity<ApiResponse<Any?>> {
        log.warn("认证失败：{}", exception.message)
        return respondLocalized(ErrorCode.UNAUTHENTICATED, request)
    }

    /** 路径没有对应端点 → 404（**不是 401**："路径写错"与"没资格看"必须能区分）。 */
    @ExceptionHandler(NoResourceFoundException::class)
    fun handleNoEndpoint(request: HttpServletRequest): ResponseEntity<ApiResponse<Any?>> =
        respondLocalized(ErrorCode.ENDPOINT_NOT_FOUND, request)

    @ExceptionHandler(HttpRequestMethodNotSupportedException::class)
    fun handleMethodNotAllowed(request: HttpServletRequest): ResponseEntity<ApiResponse<Any?>> =
        respondLocalized(ErrorCode.METHOD_NOT_ALLOWED, request)

    @ExceptionHandler(HttpMediaTypeNotSupportedException::class)
    fun handleMediaType(request: HttpServletRequest): ResponseEntity<ApiResponse<Any?>> =
        respondLocalized(ErrorCode.MEDIA_TYPE_NOT_SUPPORTED, request)

    /** 乐观锁冲突 → 400（可重试）。 */
    @ExceptionHandler(OptimisticLockingFailureException::class)
    fun handleOptimisticLock(
        exception: OptimisticLockingFailureException,
        request: HttpServletRequest,
    ): ResponseEntity<ApiResponse<Any?>> {
        log.warn("并发写冲突：{}", exception.message)
        return respondLocalized(ErrorCode.OPTIMISTIC_LOCK_CONFLICT, request)
    }

    /**
     * 数据完整性冲突（唯一键、外键）→ 400。
     *
     * 这类异常是**数据库**发现的，因此文案只能是通用的一句；具体是哪条约束看服务端日志。
     * 刻意不把 SQL 错误原文回给调用方（含表名与列名）。
     */
    @ExceptionHandler(DataIntegrityViolationException::class)
    fun handleDataIntegrity(
        exception: DataIntegrityViolationException,
        request: HttpServletRequest,
    ): ResponseEntity<ApiResponse<Any?>> {
        log.warn("数据完整性冲突：{}", exception.mostSpecificCause.message)
        return respondLocalized(ErrorCode.OPTIMISTIC_LOCK_CONFLICT, request)
    }

    /**
     * 兜底 → 500，**对外只给一句话**。
     *
     * 这是唯一打 ERROR + 堆栈的地方：能走到这里说明是没预料到的故障，必须留下完整现场。
     * 同时它是"漏登记异常"的信号——如果日志里频繁出现某类异常走到这里，说明该给它一个业务码。
     *
     * ## 兜底 handler 的两条纪律（都是实测换来的）
     *
     * 1. **框架会抛的异常必须逐类点名**，否则会被降级成 500：`ConstraintViolationException`
     *    （`@Validated` + 参数约束）就是这么漏掉的——改造前 Boot 的默认处理器给 400，
     *    加了兜底之后反而变成 500（实测 `GET /api/hello/x?count=0`）。所以本类对
     *    校验、路由、反序列化、乐观锁、数据完整性都写了显式分支。
     *    本类显式点名的是"这个 JSON API 真会遇到"的那些（校验、绑定、路由、反序列化、
     *    乐观锁、数据完整性、越权、认证）。**没有**枚举的是本 API 结构上不会出现的：
     *    文件上传（`MaxUploadSizeExceededException`）、异步请求超时、内容协商失败
     *    （`HttpMediaTypeNotAcceptableException`）——一旦引入上传/异步/多格式，
     *    必须在这里补分支，否则它们会以 500 的形式出现。
     * 2. **`ResponseStatusException` 刻意不保真**（除了上面已点名的框架子类）。
     *    它是一条"绕过业务码目录、直接用状态码表达失败"的旁路；若在这里按它自带的状态码原样返回，
     *    就会重新长出一套**没有错误码**的对外契约（正是本次改造要消灭的东西）。
     *    正确做法是把失败表达成 `BizException(ErrorCode.…)`——落到这里会**响亮地报 500**
     *    并在日志里留下堆栈，等于强制走回目录。
     */
    @ExceptionHandler(Exception::class)
    fun handleUnexpected(exception: Exception, request: HttpServletRequest): ResponseEntity<ApiResponse<Any?>> {
        log.error("未预期异常 {} {}", request.method, request.requestURI, exception)
        request.setAttribute(AccessLogAttributes.EXCEPTION_CLASS, exception.javaClass.name)
        exception.message?.trim()?.takeIf { it.isNotEmpty() }?.let {
            request.setAttribute(AccessLogAttributes.EXCEPTION_MESSAGE, it.take(512))
        }
        request.setAttribute(AccessLogAttributes.EXCEPTION_STACK, formatCompactStackTrace(exception))
        return respondLocalized(ErrorCode.SYSTEM_ERROR, request)
    }

    private fun formatCompactStackTrace(throwable: Throwable): String {
        val sb = StringBuilder()
        var current: Throwable? = throwable
        var depth = 0
        while (current != null && depth < 3) {
            if (depth > 0) sb.append("Caused by: ")
            sb.append(current.javaClass.name)
            current.message?.trim()?.takeIf { it.isNotEmpty() }?.let {
                sb.append(": ").append(it.take(200))
            }
            sb.append('\n')
            val frames = current.stackTrace
            val selected = frames.filter { it.className.startsWith("com.kmpc.") }.take(15)
            val toEmit = if (selected.isNotEmpty()) selected else frames.take(15)
            toEmit.forEach { frame ->
                sb.append("\tat ").append(frame.toString()).append('\n')
            }
            if (frames.size > toEmit.size) {
                sb.append("\t... ").append(frames.size - toEmit.size).append(" more\n")
            }
            if (sb.length >= 3800) break
            current = current.cause
            depth++
        }
        return sb.toString().trim().take(4000)
    }

    private fun respondLocalized(
        errorCode: ErrorCode,
        request: HttpServletRequest,
        data: Any? = null,
    ): ResponseEntity<ApiResponse<Any?>> {
        val locale = messageResolver.resolveLocale(request)
        return respond(errorCode, messageResolver.resolve(errorCode, locale), data, request)
    }

    private fun respond(
        errorCode: ErrorCode,
        msg: String = errorCode.msg,
        data: Any? = null,
        request: HttpServletRequest? = null,
    ): ResponseEntity<ApiResponse<Any?>> {
        val targetRequest = request
            ?: (RequestContextHolder.getRequestAttributes() as? ServletRequestAttributes)?.request
        targetRequest?.setAttribute(AccessLogAttributes.ERROR_CODE, errorCode.code.toString())
        return ResponseEntity.status(HttpStatus.valueOf(errorCode.httpStatus))
            .body(ApiResponse.fail(errorCode, msg, data))
    }

    private companion object {
        val log = LoggerFactory.getLogger(ApiExceptionAdvice::class.java)
    }
}
