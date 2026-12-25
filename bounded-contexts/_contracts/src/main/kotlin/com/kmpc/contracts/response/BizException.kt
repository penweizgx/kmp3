package com.kmpc.contracts.response

/**
 * 所有业务异常基类，携带 [ErrorCode] 并由全局 `GlobalExceptionHandler` 统一映射。
 * 抛出示例与不覆盖的底层/框架异常清单见 `docs/backend/design-notes/contracts.md` §2.2。
 */
open class BizException(
    val errorCode: ErrorCode,
    override val message: String = errorCode.msg,
    /** 需要结构化明细时放这里（进响应体的 `data`）；一般异常为 null。 */
    val data: Any? = null,
    cause: Throwable? = null,
) : RuntimeException(message, cause)
