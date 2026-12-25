package com.kmpc.enrollment.domain.student

import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode

/**
 * 学生列表关键字值对象（仅匹配姓名）：构造期完成 `trim`（空视为未传）、超长拒绝（[MAX_LENGTH]）与 `!` 转义的 `LIKE` 模式。
 * 放在领域层以作为 [com.kmpc.enrollment.domain.port.StudentRepository] 端口契约一部分。
 * 详述见 `docs/backend/design-notes/enrollment.md` §4.3。
 */
data class StudentListKeyword private constructor(
    val text: String,
    val likePattern: String,
) {

    companion object {

        /** 关键字长度上限 = `t_student.name` 的列宽（[Student.MAX_NAME_LENGTH] = 50）；`trim` 之后计。 */
        const val MAX_LENGTH = Student.MAX_NAME_LENGTH

        /** `LIKE` 的转义符（见类 KDoc：不用反斜杠的理由）。 */
        const val LIKE_ESCAPE = '!'

        /**
         * 解析用户输入的关键字；`null` / 全空白 ⇒ 返回 `null`（= **不过滤**）。
         *
         * 三道判定按顺序：`trim` → 空转 `null` → 超长拒绝。**没有截断这条路**。
         */
        fun parse(raw: String?): StudentListKeyword? {
            val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            if (trimmed.length > MAX_LENGTH) {
                throw BizException(
                    ErrorCode.PARAM_INVALID,
                    "keyword 不得超过 $MAX_LENGTH 个字符（当前 ${trimmed.length} 个）",
                    // 与 `@Valid` 校验失败的形状保持一致（`data.fieldErrors.<字段>`），
                    // 前端因此只写一套"字段级错误"的读法。
                    mapOf("fieldErrors" to mapOf("keyword" to "不得超过 $MAX_LENGTH 个字符")),
                )
            }
            return StudentListKeyword(
                text = trimmed,
                likePattern = "%${escapeLike(trimmed)}%",
            )
        }

        /**
         * 转义 `LIKE` 的通配符（`%` / `_` / **转义符自身**）。
         *
         * **顺序不能颠倒**：先转义符自身，再转义通配符。反过来的话，第二步加进去的转义符
         * 会被第一步再转一遍（`%` → `!%` → `!!%`，模式里那个 `%` 又变回通配符）。
         */
        private fun escapeLike(value: String): String = value
            .replace(LIKE_ESCAPE.toString(), "$LIKE_ESCAPE$LIKE_ESCAPE")
            .replace("%", "$LIKE_ESCAPE%")
            .replace("_", "${LIKE_ESCAPE}_")
    }
}
