package com.kmpc.staffing.domain.employee

import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode

/**
 * 员工列表关键字检索值对象。
 * 在 [parse] 入口一次性完成 `trim`/空转未传、超长拒绝（`400 + 90001`）、手机号归一化及 `LIKE` 转义（转义符取 `!`）。
 * 详细取舍与属性说明见 `docs/backend/design-notes/staffing.md`。
 */
data class EmployeeListKeyword private constructor(
    val text: String,
    val likePattern: String,
    val phoneLikePattern: String?,
) {

    companion object {

        /** 关键字长度上限 = `t_employee.employee_name` 的列宽（50）；`trim` 之后计。 */
        const val MAX_LENGTH = 50

        /** `LIKE` 的转义符（见类 KDoc：不用反斜杠的理由）。 */
        const val LIKE_ESCAPE = '!'

        /**
         * 解析用户输入的关键字；`null` / 全空白 ⇒ 返回 `null`（= **不过滤**）。
         *
         * 三道判定按顺序：`trim` → 空转 `null` → 超长拒绝。**没有截断这条路**。
         *
         * ## 手机号那一段为什么可能"不发"
         *
         * 手机号条件用的是**归一化后**的关键字（去空格 / `-` / 制表符）。用户输入 `---` 或 `- -`
         * 时，归一化结果是**空串**，而 `phone like '%%'` 会**匹配一切** ⇒ "搜了个连字符"会静默变成
         * "列出全部人"。此时把 [phoneLikePattern] 置 `null`（该条件整条不发），
         * 姓名与工号两段照常参与匹配。
         */
        fun parse(raw: String?): EmployeeListKeyword? {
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
            val normalizedPhone = EmployeeProfile.normalizePhone(trimmed)
            return EmployeeListKeyword(
                text = trimmed,
                likePattern = containsPattern(trimmed),
                phoneLikePattern = normalizedPhone.takeIf { it.isNotEmpty() }?.let { containsPattern(it) },
            )
        }

        /** 子串匹配模式：`%<已转义>%`。 */
        private fun containsPattern(value: String): String = "%${escapeLike(value)}%"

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
