package com.kmpc.identityaccess.domain.account

import com.kmpc.platform.domain.requireInvariant

/**
 * 口令凭据值对象（`UserAccount.credential`，蓝图 `credential{algoVersion,salt,hash}`）。
 *
 * 领域层只知道"凭据由算法版本 + 哈希 + 可选盐组成"，**不知道也不允许知道**哈希怎么算——
 * BCrypt 之类属于基础设施（见 `infrastructure.security.BCryptPasswordHasher`），
 * 领域层因此保持纯 Kotlin（架构守卫 `domainMustNotDependOnFrameworks`）。
 *
 * `algoVersion` 是**随存**的：将来换算法（argon2、加盐策略变化）时，老凭据仍能被识别并按老算法校验，
 * 用户下次改密时自然迁移。没有它就只能"全量重置口令"。
 *
 * `salt` 可空：BCrypt 把盐写进哈希串本身（`$2a$10$<22位盐><31位摘要>`），因此当前算法下为 null。
 * 保留该列是为将来"算法不自带盐"的实现（蓝图字段表里 salt 是独立字段）。
 */
data class Credential(
    /** 算法版本，形如 `bcrypt-v1`。 */
    val algoVersion: String,
    /** 口令哈希（算法自带盐时，盐已包含在内）。 */
    val hash: String,
    /** 独立盐；为 null 表示算法把盐编进了 [hash]。 */
    val salt: String? = null,
) {
    init {
        requireInvariant(algoVersion.isNotBlank(), "凭据算法版本不能为空")
        requireInvariant(hash.isNotBlank(), "凭据哈希不能为空")
    }

    companion object {
        /**
         * 当前口令算法版本标识。
         *
         * 用带版本号的字符串而不是裸 `"bcrypt"`：算法强度（BCrypt 的 cost）升级后
         * 需要能区分"用 cost=10 存的"与"用 cost=12 存的"，否则无从判断历史凭据是否该重算。
         */
        const val BCRYPT_V1 = "bcrypt-v1"
    }
}
