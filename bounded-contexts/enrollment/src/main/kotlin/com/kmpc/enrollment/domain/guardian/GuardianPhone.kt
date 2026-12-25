package com.kmpc.enrollment.domain.guardian

/**
 * 家长联系电话唯一真源：严格 11 位手机号 `^1[3-9]\d{9}$`，仅做首尾去空白，不做其他归一化也不支持固话。
 * 详述见 `docs/backend/design-notes/enrollment.md` §4.8。
 */
object GuardianPhone {

    /** 手机号长度（`1` + 10 位）。 */
    const val LENGTH = 11

    /** 严格手机号：`1` 开头、第二位 `3`~`9`、其余 9 位数字。 */
    private val MOBILE_PATTERN = Regex("^1[3-9]\\d{9}$")

    /** 只去首尾空白；**不做其它归一化**（见文件头 KDoc）。 */
    fun normalize(raw: String): String = raw.trim()

    /** 形状检查（传入的应当是 [normalize] 之后的值）。 */
    fun isValid(phone: String): Boolean = MOBILE_PATTERN.matches(phone)

    /**
     * 校验并归一化（**聚合的唯一入口**）：返回去空白后的号码，格式不合法 ⇒ `400 + 90001`。
     *
     * 返回归一化后的值而不是 `Unit`，是为了让调用点没有机会"校验一个值、落库另一个值"。
     */
    fun requireValid(raw: String): String {
        val phone = normalize(raw)
        requireGuardianRule(
            isValid(phone),
            "联系电话必须是 11 位手机号（1 开头、第二位 3~9），不支持座机与 +86 前缀：" +
                "实际为「$raw」",
        )
        return phone
    }
}
