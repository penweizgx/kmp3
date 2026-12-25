package com.kmpc.contracts.response

/**
 * 统一接口返回外壳 `{ "code": 0, "data": {...}, "msg": "ok" }`。
 * `code == 0` 表成功，失败时保留真实 HTTP 状态码；完整约定见 `docs/backend/design-notes/contracts.md` §2.1 与 `docs/backend/API.md`。
 */
data class ApiResponse<out T>(
    val code: Int,
    val data: T?,
    val msg: String,
) {
    companion object {
        /** 成功的业务码。**0 是契约的一部分**，不要改成 200 之类。 */
        const val SUCCESS_CODE = 0

        /** 成功时的默认 `msg`。固定字符串而不是 `null`，让前端不必为它写空值分支。 */
        const val SUCCESS_MSG = "ok"

        fun <T> ok(data: T): ApiResponse<T> = ApiResponse(SUCCESS_CODE, data, SUCCESS_MSG)

        /** 无载荷的成功（登出、发验证码、步骤回报等原本返回 204 的端点）。 */
        fun ok(): ApiResponse<Nothing?> = ApiResponse(SUCCESS_CODE, null, SUCCESS_MSG)

        /**
         * 失败。
         *
         * `msg` 默认取 [ErrorCode.msg]；需要带上具体上下文时（"员工不存在：100000200002"）
         * 由抛出方传入更具体的文案——**不要**为此新增错误码。
         */
        fun fail(errorCode: ErrorCode, msg: String = errorCode.msg, data: Any? = null): ApiResponse<Any?> =
            ApiResponse(errorCode.code, data, msg)
    }
}
