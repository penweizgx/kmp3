package com.kmpc.accesslog.infrastructure.web

import com.kmpc.accesslog.application.port.IpRegionLookupPort
import com.kmpc.accesslog.domain.AccessLogEntry
import com.kmpc.accesslog.domain.AccessScope
import com.kmpc.accesslog.domain.ClientIpResolver
import com.kmpc.accesslog.domain.ClientTypeDetector
import com.kmpc.accesslog.domain.RequestParamSanitizer
import com.kmpc.accesslog.infrastructure.async.AsyncAccessLogDispatcher
import com.kmpc.contracts.security.AccessLogAttributes
import jakarta.servlet.FilterChain
import jakarta.servlet.ServletOutputStream
import jakarta.servlet.WriteListener
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import jakarta.servlet.http.HttpServletResponseWrapper
import org.slf4j.LoggerFactory
import org.springframework.http.HttpHeaders
import org.springframework.util.AntPathMatcher
import org.springframework.web.filter.OncePerRequestFilter
import org.springframework.web.servlet.HandlerMapping
import org.springframework.web.util.ContentCachingRequestWrapper
import java.io.OutputStreamWriter
import java.io.PrintWriter
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.time.Clock
import java.util.UUID

/**
 * 最外层用户访问日志过滤器（优先级高于 Spring Security 与 JwtAuthenticationFilter）。
 *
 * 捕获 200/400/401/403/404/500 全状态请求，非阻塞投递至 [AsyncAccessLogDispatcher]。
 */
class AccessLogFilter(
    private val dispatcher: AsyncAccessLogDispatcher,
    private val ipResolver: ClientIpResolver,
    private val ipRegionLookup: IpRegionLookupPort,
    private val paramSanitizer: RequestParamSanitizer,
    private val bodyCacheLimitBytes: Int = 4096,
    private val slowThresholdMs: Int = 1000,
    private val excludePaths: List<String> = DEFAULT_EXCLUDE_PATHS,
    private val skipBodyPaths: List<String> = emptyList(),
    private val clock: Clock = Clock.systemUTC(),
) : OncePerRequestFilter() {

    private val pathMatcher = AntPathMatcher()

    override fun shouldNotFilter(request: HttpServletRequest): Boolean {
        if (request.method.equals("OPTIONS", ignoreCase = true)) return true
        val uri = request.requestURI ?: return true
        return excludePaths.any { pattern -> pathMatcher.match(pattern, uri) }
    }

    override fun doFilterInternal(
        request: HttpServletRequest,
        response: HttpServletResponse,
        filterChain: FilterChain,
    ) {
        val requestId = request.getHeader(REQUEST_ID_HEADER)?.trim()?.takeIf { it.isNotEmpty() && it.length <= 64 }
            ?: UUID.randomUUID().toString().replace("-", "")
        request.setAttribute(AccessLogAttributes.REQUEST_ID, requestId)
        response.setHeader(REQUEST_ID_HEADER, requestId)

        val uri = request.requestURI.orEmpty()
        val shouldCacheBody = shouldCacheBody(request, uri)
        val wrappedRequest = if (shouldCacheBody && request !is ContentCachingRequestWrapper) {
            ContentCachingRequestWrapper(request, bodyCacheLimitBytes)
        } else {
            request
        }
        val countingResponse = CountingHttpServletResponseWrapper(response)

        val startedAt = clock.instant()
        val startNanos = System.nanoTime()
        var thrown: Throwable? = null

        try {
            filterChain.doFilter(wrappedRequest, countingResponse)
        } catch (ex: Throwable) {
            thrown = ex
            throw ex
        } finally {
            runCatching {
                val durationMs = ((System.nanoTime() - startNanos) / 1_000_000L)
                    .coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
                val entry = buildEntry(
                    request = wrappedRequest,
                    response = countingResponse,
                    requestId = requestId,
                    startedAt = startedAt,
                    durationMs = durationMs,
                    thrown = thrown,
                    bodySkippedByPath = !shouldCacheBody && isBodyMethod(request.method),
                )
                dispatcher.enqueue(entry)
            }.onFailure { ex ->
                log.warn("组装访问日志失败（已忽略，不影响业务请求）：{}", ex.message)
            }
        }
    }

    private fun buildEntry(
        request: HttpServletRequest,
        response: CountingHttpServletResponseWrapper,
        requestId: String,
        startedAt: java.time.Instant,
        durationMs: Int,
        thrown: Throwable?,
        bodySkippedByPath: Boolean,
    ): AccessLogEntry {
        val clientIp = ipResolver.resolve(
            xForwardedFor = request.getHeader("X-Forwarded-For"),
            remoteAddr = request.remoteAddr,
        )
        val region = ipRegionLookup.lookup(clientIp)

        val accountId = request.getAttribute(AccessLogAttributes.ACCOUNT_ID) as? Long
        val employeeId = request.getAttribute(AccessLogAttributes.EMPLOYEE_ID) as? Long
        val employeeName = request.getAttribute(AccessLogAttributes.EMPLOYEE_NAME) as? String
        val platformAdmin = (request.getAttribute(AccessLogAttributes.PLATFORM_ADMIN) as? Boolean) ?: false
        val resolvedTenantId = request.getAttribute(AccessLogAttributes.RESOLVED_TENANT_ID) as? Long
        val campusId = request.getAttribute(AccessLogAttributes.CAMPUS_ID) as? Long
        val requestedTenantId = request.getHeader("X-Tenant-Id")?.trim()?.takeIf { it.isNotEmpty() }

        val accessScope = resolveAccessScope(accountId, resolvedTenantId, campusId)
        val routePattern = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE)?.toString()
        val userAgent = request.getHeader(HttpHeaders.USER_AGENT)
        val referer = request.getHeader(HttpHeaders.REFERER)

        val queryParams = paramSanitizer.sanitizeQuery(request.queryString)
        val (requestBody, requestBytes) = extractBody(request, bodySkippedByPath)

        val status = if (thrown != null && response.status < 400) 500 else response.status
        val errorCode = request.getAttribute(AccessLogAttributes.ERROR_CODE) as? String
        val exceptionClass = (request.getAttribute(AccessLogAttributes.EXCEPTION_CLASS) as? String)
            ?: thrown?.javaClass?.name
        val exceptionMessage = (request.getAttribute(AccessLogAttributes.EXCEPTION_MESSAGE) as? String)
            ?: thrown?.message?.trim()?.takeIf { it.isNotEmpty() }?.take(512)
        val exceptionStack = (request.getAttribute(AccessLogAttributes.EXCEPTION_STACK) as? String)
            ?: thrown?.let { formatCompactStack(it) }

        return AccessLogEntry(
            requestId = requestId,
            occurredAt = startedAt,
            clientIp = clientIp,
            region = region,
            accessScope = accessScope,
            accountId = accountId,
            employeeId = employeeId,
            employeeName = employeeName,
            platformAdmin = platformAdmin,
            requestedTenantId = requestedTenantId,
            resolvedTenantId = resolvedTenantId,
            campusId = campusId,
            httpMethod = request.method.orEmpty().uppercase(),
            host = request.getHeader(HttpHeaders.HOST)?.trim()?.takeIf { it.isNotEmpty() } ?: request.serverName,
            requestUri = request.requestURI.orEmpty(),
            routePattern = routePattern,
            queryParams = queryParams,
            requestBody = requestBody,
            requestBytes = requestBytes,
            userAgent = userAgent,
            clientType = ClientTypeDetector.detect(userAgent),
            referer = referer,
            httpStatus = status,
            errorCode = errorCode,
            exceptionClass = exceptionClass,
            exceptionMessage = exceptionMessage,
            exceptionStack = exceptionStack,
            durationMs = durationMs,
            responseBytes = response.bytesWritten,
            isSlow = durationMs >= slowThresholdMs,
        )
    }

    private fun extractBody(request: HttpServletRequest, skippedByPath: Boolean): Pair<String?, Long> {
        val declaredLength = request.contentLengthLong.coerceAtLeast(0L)
        if (!isBodyMethod(request.method)) {
            return null to declaredLength
        }
        val contentType = request.contentType
        if (skippedByPath) {
            val lower = contentType?.lowercase().orEmpty()
            val placeholder = when {
                lower.contains("multipart/form-data") -> "[multipart skipped]"
                lower.contains("octet-stream") -> "[binary skipped]"
                else -> "[body skipped]"
            }
            return placeholder to declaredLength
        }
        val cachedBytes = (request as? ContentCachingRequestWrapper)?.contentAsByteArray ?: ByteArray(0)
        val actualBytes = maxOf(declaredLength, cachedBytes.size.toLong())
        if (cachedBytes.isEmpty()) {
            val sanitized = paramSanitizer.sanitizeBody(null, contentType)
            return sanitized to actualBytes
        }
        val charset = runCatching {
            request.characterEncoding?.let { Charset.forName(it) } ?: StandardCharsets.UTF_8
        }.getOrDefault(StandardCharsets.UTF_8)
        val rawBody = String(cachedBytes, charset)
        val truncatedAtRead = declaredLength > bodyCacheLimitBytes || cachedBytes.size >= bodyCacheLimitBytes
        return paramSanitizer.sanitizeBody(rawBody, contentType, truncatedAtRead = truncatedAtRead) to actualBytes
    }

    private fun shouldCacheBody(request: HttpServletRequest, uri: String): Boolean {
        if (!isBodyMethod(request.method)) return false
        if (skipBodyPaths.any { pattern -> pathMatcher.match(pattern, uri) }) return false
        val ct = request.contentType?.lowercase().orEmpty()
        if (ct.contains("multipart/form-data") || ct.contains("octet-stream") ||
            ct.startsWith("image/") || ct.startsWith("video/") || ct.startsWith("audio/")
        ) {
            return false
        }
        return true
    }

    private fun isBodyMethod(method: String?): Boolean =
        method.equals("POST", ignoreCase = true) ||
            method.equals("PUT", ignoreCase = true) ||
            method.equals("PATCH", ignoreCase = true)

    private fun resolveAccessScope(accountId: Long?, resolvedTenantId: Long?, campusId: Long?): AccessScope =
        when {
            accountId == null -> AccessScope.ANONYMOUS
            resolvedTenantId == null -> AccessScope.PLATFORM
            campusId != null -> AccessScope.CAMPUS
            else -> AccessScope.TENANT
        }

    private fun formatCompactStack(throwable: Throwable): String {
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
            toEmit.forEach { sb.append("\tat ").append(it.toString()).append('\n') }
            if (frames.size > toEmit.size) {
                sb.append("\t... ").append(frames.size - toEmit.size).append(" more\n")
            }
            if (sb.length >= 3800) break
            current = current.cause
            depth++
        }
        return sb.toString().trim().take(4000)
    }

    /** 轻量响应字节计数器（不缓存响应体内容，零额外内存占用）。 */
    private class CountingHttpServletResponseWrapper(
        response: HttpServletResponse,
    ) : HttpServletResponseWrapper(response) {
        var bytesWritten: Long = 0L
            private set

        private var countingStream: ServletOutputStream? = null
        private var countingWriter: PrintWriter? = null

        override fun getOutputStream(): ServletOutputStream {
            countingStream?.let { return it }
            val delegate = super.getOutputStream()
            val wrapped = object : ServletOutputStream() {
                override fun isReady(): Boolean = delegate.isReady
                override fun setWriteListener(writeListener: WriteListener?) = delegate.setWriteListener(writeListener)
                override fun write(b: Int) {
                    delegate.write(b)
                    bytesWritten += 1
                }

                override fun write(b: ByteArray, off: Int, len: Int) {
                    delegate.write(b, off, len)
                    bytesWritten += len
                }
            }
            countingStream = wrapped
            return wrapped
        }

        override fun getWriter(): PrintWriter {
            countingWriter?.let { return it }
            val charset = runCatching { Charset.forName(characterEncoding) }.getOrDefault(StandardCharsets.UTF_8)
            val writer = PrintWriter(OutputStreamWriter(outputStream, charset))
            countingWriter = writer
            return writer
        }
    }

    companion object {
        const val REQUEST_ID_HEADER = "X-Request-Id"
        val DEFAULT_EXCLUDE_PATHS: List<String> = listOf(
            "/healthz",
            "/actuator/**",
        )
        private val log = LoggerFactory.getLogger(AccessLogFilter::class.java)
    }
}
