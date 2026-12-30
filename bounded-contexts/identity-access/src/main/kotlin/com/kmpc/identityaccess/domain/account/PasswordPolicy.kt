package com.kmpc.identityaccess.domain.account

import com.kmpc.platform.domain.requireInvariant

/**
 * 口令策略（R2：口令 6~16 位；盐化慢哈希存储）。
 *
 * 校验的是**明文**，因此只能在应用层校验后立刻交给哈希端口，
 * 绝不允许把明文带进聚合或事件（聚合只见 [Credential]）。
 */
object PasswordPolicy {

    /** 最小长度。 */
    const val MIN_LENGTH = 6

    /**
     * 最大长度。
     *
     * 上限不是为了强度，而是防"超长口令"变成资源消耗攻击面（BCrypt 会把长口令截断到 72 字节，
     * 但更长的输入仍要参与哈希计算与传输）。V1 规则即 6~16。
     */
    const val MAX_LENGTH = 16

    /** 校验明文口令；不合法即抛 [com.kmpc.platform.domain.InvariantViolationException]。 */
    fun requireAcceptable(rawPassword: String) {
        requireInvariant(rawPassword.isNotEmpty(), "口令不能为空", "domain.password.blank")
        requireInvariant(
            rawPassword.length in MIN_LENGTH..MAX_LENGTH,
            "口令长度必须在 $MIN_LENGTH~$MAX_LENGTH 位之间",
            "domain.password.length",
            MIN_LENGTH,
            MAX_LENGTH,
        )
        requireInvariant(
            rawPassword.none { it.isWhitespace() },
            "口令不能包含空白字符",
            "domain.password.whitespace",
        )
    }
}
