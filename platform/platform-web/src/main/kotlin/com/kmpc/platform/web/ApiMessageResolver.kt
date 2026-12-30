package com.kmpc.platform.web

import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.platform.domain.InvariantViolationException
import jakarta.servlet.http.HttpServletRequest
import java.util.Locale
import org.springframework.beans.TypeMismatchException
import org.springframework.context.MessageSource
import org.springframework.context.MessageSourceResolvable
import org.springframework.context.support.ResourceBundleMessageSource
import org.springframework.http.HttpHeaders
import org.springframework.web.bind.MissingRequestHeaderException
import org.springframework.web.bind.MissingServletRequestParameterException
import org.springframework.web.bind.ServletRequestBindingException
import org.springframework.web.servlet.i18n.AcceptHeaderLocaleResolver

/**
 * 后端统一国际化消息解析器（基于 Spring [MessageSource] + `Accept-Language`）。
 *
 * 覆盖三类后端对外消息：
 * 1. [ErrorCode] 与自定义 [BizException]（支持显式 `messageKey` + `messageArgs`，或自动按 `errorCode.messageKey` 解析）；
 * 2. 领域不变量 [InvariantViolationException]（支持显式 `messageKey` + `messageArgs`，未迁移文案在非中文环境下自动回退到通用国际化文案，避免泄漏中文）；
 * 3. 参数校验（`@Valid` / `@Validated` / 请求绑定）与安全层过滤器错误（401 / 403 / 10005）。
 */
class ApiMessageResolver(
    private val messageSource: MessageSource,
) {

    /**
     * 按 HTTP `Accept-Language` 解析本次请求语言。
     * 缺省或不支持的语种一律回退到 [DEFAULT_LOCALE]（`zh-CN`），避免受服务器 JVM 默认 Locale 影响。
     */
    fun resolveLocale(request: HttpServletRequest?): Locale {
        val header = request?.getHeader(HttpHeaders.ACCEPT_LANGUAGE)?.trim()
        if (header.isNullOrEmpty()) return DEFAULT_LOCALE

        val ranges = runCatching { Locale.LanguageRange.parse(header) }.getOrNull()
            ?: return DEFAULT_LOCALE
        return Locale.lookup(ranges, SUPPORTED_LOCALES) ?: DEFAULT_LOCALE
    }

    /** 按错误码解析国际化默认文案。 */
    fun resolve(errorCode: ErrorCode, locale: Locale = DEFAULT_LOCALE): String =
        messageSource.getMessage(errorCode.messageKey, null, errorCode.msg, locale) ?: errorCode.msg

    /** 按消息键与参数解析国际化文案；未命中时回退到 [defaultMessage]。 */
    fun resolve(
        key: String,
        args: Array<out Any> = emptyArray(),
        defaultMessage: String,
        locale: Locale = DEFAULT_LOCALE,
    ): String {
        val messageArgs: Array<Any>? = if (args.isEmpty()) {
            null
        } else {
            Array(args.size) { index ->
                when (val arg = args[index]) {
                    // 雪花 ID 等 Long 主键不按千分位分组格式化（避免输出 100,000,199,999）
                    is Long -> arg.toString()
                    else -> arg
                }
            }
        }
        return messageSource.getMessage(key, messageArgs, defaultMessage, locale) ?: defaultMessage
    }

    /** 解析 Spring 校验错误（`FieldError` / `MessageSourceResolvable`）。 */
    fun resolve(resolvable: MessageSourceResolvable, locale: Locale = DEFAULT_LOCALE): String =
        runCatching { messageSource.getMessage(resolvable, locale) }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: resolvable.defaultMessage?.takeIf { it.isNotBlank() }
            ?: resolve(KEY_VALIDATION_INVALID_VALUE, defaultMessage = "不合法", locale = locale)

    /**
     * 解析业务异常对外文案：
     * 1. 显式声明了 `messageKey` 时，按 `messageKey` + `messageArgs` 翻译；
     * 2. 使用错误码默认文案（未传定制字符串）时，按 `errorCode.messageKey` 翻译；
     * 3. 传入了未迁移的定制字符串时：中文环境保留原文（含业务 id 等排查上下文），
     *    非中文环境回退到 `errorCode.messageKey`，防止返回裸中文。
     */
    fun resolveBizException(exception: BizException, locale: Locale = DEFAULT_LOCALE): String {
        val key = exception.messageKey
        if (!key.isNullOrBlank()) {
            return resolve(key, exception.messageArgs, exception.message, locale)
        }
        if (exception.message == exception.errorCode.msg) {
            return resolve(exception.errorCode, locale)
        }
        return if (isDefaultLanguage(locale)) {
            exception.message
        } else {
            resolve(exception.errorCode, locale)
        }
    }

    /**
     * 解析领域不变量异常对外文案：
     * 显式声明 `messageKey` 时按当前语言翻译；未声明时中文环境保留原文，非中文环境回退到 `INVARIANT_VIOLATED`。
     */
    fun resolveInvariantException(exception: InvariantViolationException, locale: Locale = DEFAULT_LOCALE): String {
        val key = exception.messageKey
        if (!key.isNullOrBlank()) {
            return resolve(key, exception.messageArgs, exception.message ?: resolve(ErrorCode.INVARIANT_VIOLATED, locale), locale)
        }
        return if (isDefaultLanguage(locale)) {
            exception.message ?: resolve(ErrorCode.INVARIANT_VIOLATED, locale)
        } else {
            resolve(ErrorCode.INVARIANT_VIOLATED, locale)
        }
    }

    /** 解析缺少租户上下文异常文案。 */
    fun resolveTenantContextMissing(rawMessage: String?, locale: Locale = DEFAULT_LOCALE): String =
        if (isDefaultLanguage(locale) && !rawMessage.isNullOrBlank()) {
            rawMessage
        } else {
            resolve(ErrorCode.TENANT_CONTEXT_MISSING, locale)
        }

    /** 解析非法参数异常文案。 */
    fun resolveIllegalArgument(rawMessage: String?, locale: Locale = DEFAULT_LOCALE): String =
        if (isDefaultLanguage(locale) && !rawMessage.isNullOrBlank()) {
            rawMessage
        } else {
            resolve(ErrorCode.ILLEGAL_ARGUMENT, locale)
        }

    /** 解析请求参数绑定/类型转换失败文案。 */
    fun resolveBindingFailure(exception: Exception, locale: Locale = DEFAULT_LOCALE): String = when (exception) {
        is MissingServletRequestParameterException -> resolve(
            KEY_VALIDATION_MISSING_PARAM,
            arrayOf(exception.parameterName),
            exception.message,
            locale,
        )
        is MissingRequestHeaderException -> resolve(
            KEY_VALIDATION_MISSING_HEADER,
            arrayOf(exception.headerName),
            exception.message,
            locale,
        )
        is TypeMismatchException -> {
            val name = exception.propertyName?.takeIf { it.isNotBlank() }
                ?: resolve(KEY_VALIDATION_DEFAULT_PARAM_NAME, defaultMessage = "参数", locale = locale)
            resolve(
                KEY_VALIDATION_TYPE_MISMATCH,
                arrayOf(name),
                exception.message ?: resolve(ErrorCode.PARAM_INVALID, locale),
                locale,
            )
        }
        is ServletRequestBindingException -> if (isDefaultLanguage(locale) && !exception.message.isNullOrBlank()) {
            exception.message!!
        } else {
            resolve(ErrorCode.PARAM_INVALID, locale)
        }
        else -> resolve(ErrorCode.PARAM_INVALID, locale)
    }

    /** 组装 `@Valid` 字段校验汇总文案。 */
    fun resolveValidationSummary(fieldErrors: Map<String, String>, locale: Locale = DEFAULT_LOCALE): String {
        val prefix = resolve(ErrorCode.PARAM_INVALID, locale)
        if (fieldErrors.isEmpty()) return prefix
        val separator = resolve(KEY_VALIDATION_SEPARATOR, defaultMessage = "；", locale = locale)
        val details = fieldErrors.entries.joinToString(separator) { "${it.key} ${it.value}" }
        return resolve(KEY_VALIDATION_SUMMARY, arrayOf(prefix, details), "$prefix：$details", locale)
    }

    fun defaultParamName(locale: Locale = DEFAULT_LOCALE): String =
        resolve(KEY_VALIDATION_DEFAULT_PARAM_NAME, defaultMessage = "参数", locale = locale)

    fun invalidValueText(locale: Locale = DEFAULT_LOCALE): String =
        resolve(KEY_VALIDATION_INVALID_VALUE, defaultMessage = "不合法", locale = locale)

    private fun isDefaultLanguage(locale: Locale): Boolean =
        locale.language.equals(DEFAULT_LOCALE.language, ignoreCase = true)

    companion object {
        val DEFAULT_LOCALE: Locale = Locale.SIMPLIFIED_CHINESE

        val SUPPORTED_LOCALES: List<Locale> = listOf(
            Locale.SIMPLIFIED_CHINESE,
            Locale.CHINESE,
            Locale.US,
            Locale.ENGLISH,
            Locale.KOREA,
            Locale.KOREAN,
        )

        const val KEY_VALIDATION_INVALID_VALUE = "validation.invalid_value"
        const val KEY_VALIDATION_DEFAULT_PARAM_NAME = "validation.default_param_name"
        const val KEY_VALIDATION_SEPARATOR = "validation.separator"
        const val KEY_VALIDATION_SUMMARY = "validation.summary"
        const val KEY_VALIDATION_MISSING_PARAM = "validation.missing_param"
        const val KEY_VALIDATION_MISSING_HEADER = "validation.missing_header"
        const val KEY_VALIDATION_TYPE_MISMATCH = "validation.type_mismatch"

        /** 创建默认 `MessageSource`：先加载应用层覆写 `messages`，再回落到平台基线 `i18n/messages`。 */
        fun createDefaultMessageSource(): ResourceBundleMessageSource =
            ResourceBundleMessageSource().apply {
                setBasenames("messages", "i18n/messages")
                setDefaultEncoding(Charsets.UTF_8.name())
                setFallbackToSystemLocale(false)
                setDefaultLocale(DEFAULT_LOCALE)
                setUseCodeAsDefaultMessage(false)
            }

        /** 创建与 [resolveLocale] 同口径的 Spring MVC `AcceptHeaderLocaleResolver`。 */
        fun createDefaultLocaleResolver(): AcceptHeaderLocaleResolver =
            AcceptHeaderLocaleResolver().apply {
                setDefaultLocale(DEFAULT_LOCALE)
                supportedLocales = SUPPORTED_LOCALES
            }

        private val DEFAULT_INSTANCE: ApiMessageResolver by lazy {
            ApiMessageResolver(createDefaultMessageSource())
        }

        /** 无 Spring 容器场景（如 standalone MockMvc 或默认构造）使用的共享实例。 */
        fun default(): ApiMessageResolver = DEFAULT_INSTANCE
    }
}
