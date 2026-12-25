package com.kmpc.identityaccess.infrastructure.security

import com.kmpc.identityaccess.application.port.PasswordHasher
import com.kmpc.identityaccess.domain.account.Credential
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder

/**
 * BCrypt 口令哈希适配器（R2：盐化慢哈希存储，哈希算法版本随存）。
 *
 * ## 为什么用 BCrypt
 *
 * 慢哈希 + 自带盐（每个口令的盐写进哈希串），因此：
 * - 不需要单独维护盐列（[Credential.salt] 在本算法下为 null，留给"算法不自带盐"的将来）；
 * - 相同口令在不同账号下哈希不同，彩虹表失效。
 *
 * ## 强度参数
 *
 * `cost = 10`（约 50~100ms/次，2026 年硬件下仍属合理范围）。调大是**不可逆**的运营决策：
 * 已存凭据要等用户下次改密才会升级，因此 `cost` 一旦提高，[Credential.BCRYPT_V1] 这个版本号
 * 也随之需要新值——这正是"算法版本随存"的意义。
 *
 * ## 已知缺口（刻意留到后续阶段）
 *
 * 蓝图 R9 要求"口令 RSA 公钥加密传输"。本阶段（认证骨架）**不做**：它需要一个
 * RSA 密钥对、公钥分发端点与前端配合，属传输层加固，与令牌体系无关。
 * 因此口令明文经 TLS（生产必备）传输，见交付报告的"明确不做"清单。
 */
class BCryptPasswordHasher(
    private val strength: Int = DEFAULT_STRENGTH,
) : PasswordHasher {

    private val encoder = BCryptPasswordEncoder(strength)

    override fun encode(rawPassword: String): Credential {
        // Spring Security 的 `PasswordEncoder.encode` 标注为 @Nullable（明文为 null 时返回 null），
        // 而我们这一侧的口令永远非空：为 null 说明调用方违反了契约，直接失败而不是写出空哈希。
        val hash = encoder.encode(rawPassword)
            ?: error("BCrypt 哈希为 null：口令为空或编码器契约被破坏")
        check(hash.length <= MAX_HASH_LENGTH) {
            "BCrypt 哈希长度 ${hash.length} 超出列定义 $MAX_HASH_LENGTH，请同步调整 DDL 与 CredentialEmbeddable"
        }
        return Credential(algoVersion = Credential.BCRYPT_V1, hash = hash, salt = null)
    }

    /**
     * 校验口令。
     *
     * 算法版本不认识 → **返回 false**（fail-closed）。反过来（无法识别就放行）等于
     * "把 algoVersion 改成一个没见过的值即可绕过认证"，是一条认证后门。
     */
    override fun matches(rawPassword: String, credential: Credential): Boolean {
        if (credential.algoVersion != Credential.BCRYPT_V1) return false
        return encoder.matches(rawPassword, credential.hash)
    }

    companion object {
        /** BCrypt cost。 */
        const val DEFAULT_STRENGTH = 10

        /** BCrypt 哈希串长度（`$2a$10$` + 22 位盐 + 31 位摘要 = 60）。 */
        const val MAX_HASH_LENGTH = 100
    }
}
