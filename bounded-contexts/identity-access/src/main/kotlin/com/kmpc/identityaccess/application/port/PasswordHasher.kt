package com.kmpc.identityaccess.application.port

import com.kmpc.identityaccess.domain.account.Credential

/**
 * 口令哈希端口（BCrypt 实现见 `infrastructure.security.BCryptPasswordHasher`）。
 *
 * 领域层只认 [Credential] 值对象；"怎么算哈希"是基础设施细节，因此单独成端口，
 * 让 `UserAccount` 的纯单测不需要任何加密库，也让将来换算法（argon2）只换一个适配器。
 */
interface PasswordHasher {

    /** 把明文口令哈希成凭据（盐由算法自行处理）。 */
    fun encode(rawPassword: String): Credential

    /**
     * 校验明文口令是否匹配凭据。
     *
     * **算法版本不认识时必须返回 false**（fail-closed）：返回 true 等于"未知算法一律放行"，
     * 那是一条认证后门。
     */
    fun matches(rawPassword: String, credential: Credential): Boolean
}
