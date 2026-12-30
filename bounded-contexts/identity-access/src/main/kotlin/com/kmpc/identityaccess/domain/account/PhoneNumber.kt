package com.kmpc.identityaccess.domain.account

import com.kmpc.platform.domain.requireInvariant

/**
 * 手机号值对象（R1：手机号全局唯一 = 登录名；格式校验）。
 *
 * 存在的意义是**把格式规则收敛到一处**：注册、登录、将来的换绑手机号（C3）都要用同一个判据，
 * 否则"注册时校验了、登录时没校验"这类漂移会让非法手机号以不同路径进入系统。
 *
 * 只做**中国大陆手机号**的宽松校验（`1` 开头、第二位 3~9、共 11 位）：
 * 收紧到号段白名单会把虚拟运营商号段挡在外面，而放宽到"任意数字"就失去了校验的意义。
 */
class PhoneNumber private constructor(val value: String) {

    /** 按值比较：手机号是值对象（两个相等的手机号必须相等，否则集合/去重逻辑会出错）。 */
    override fun equals(other: Any?): Boolean = other is PhoneNumber && other.value == value

    override fun hashCode(): Int = value.hashCode()

    override fun toString(): String = value

    companion object {

        /** 中国大陆手机号：11 位，1 开头，第二位 3~9。 */
        private val PATTERN = Regex("^1[3-9]\\d{9}$")

        /**
         * 归一化并校验。
         *
         * 允许输入里带空格与连字符（`138-0000-0000`），归一化后必须是纯 11 位数字：
         * 用户输入的格式差异不应产生"两个看起来一样的手机号"。
         */
        fun of(raw: String): PhoneNumber {
            val normalized = raw.filterNot { it == ' ' || it == '-' || it == '\t' }
            requireInvariant(normalized.isNotEmpty(), "手机号不能为空", "domain.phone.blank")
            requireInvariant(
                PATTERN.matches(normalized),
                "手机号格式不正确（应为 11 位中国大陆号码）",
                "domain.phone.invalid",
            )
            return PhoneNumber(normalized)
        }

        /** 是否为合法手机号（用于查询条件归一化前的判定）。 */
        fun isValid(raw: String): Boolean = runCatching { of(raw) }.isSuccess
    }
}
