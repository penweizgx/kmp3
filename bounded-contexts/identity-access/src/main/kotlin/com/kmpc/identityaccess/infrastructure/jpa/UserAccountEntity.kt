package com.kmpc.identityaccess.infrastructure.jpa

import com.kmpc.identityaccess.domain.account.Credential
import com.kmpc.identityaccess.domain.account.UserAccount
import com.kmpc.platform.persistence.jpa.OptAuditedEntity
import com.kmpc.platform.persistence.tenant.TenantTable
import com.kmpc.platform.persistence.tenant.TenantTableScope
import jakarta.persistence.Column
import jakarta.persistence.Embeddable
import jakarta.persistence.Embedded
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.time.Instant

/**
 * 凭据值对象的 JPA 形态（ADR-0005 §6：值对象用 `@Embeddable` data class）。
 *
 * 单独一个类而不是直接映射领域 [Credential]：领域值对象必须保持零框架依赖
 * （不能给它挂 `@Column`），代价是这个 10 行的映射类——换来领域层能被纯单测覆盖。
 *
 * `salt` 列可空（BCrypt 把盐编进哈希串）。**注意 ADR-0005 §6 的坑**：非空嵌入
 * （本类三列里 `algo`/`hash` 非空）不存在"整组为 null 读回 null"的歧义，因此这里可以安全地用非空属性。
 */
@Embeddable
data class CredentialEmbeddable(
    @Column(name = "credential_algo", length = 32, nullable = false)
    val algoVersion: String = "",
    @Column(name = "credential_hash", length = 100, nullable = false)
    val hash: String = "",
    @Column(name = "credential_salt", length = 64, nullable = true)
    val salt: String? = null,
) {
    /** 转领域值对象。 */
    fun toDomain(): Credential = Credential(algoVersion = algoVersion, hash = hash, salt = salt)

    companion object {
        /** 由领域值对象构造。 */
        fun from(credential: Credential): CredentialEmbeddable = CredentialEmbeddable(
            algoVersion = credential.algoVersion,
            hash = credential.hash,
            salt = credential.salt,
        )
    }
}

/**
 * `p_account`：账号表（**平台级**，无租户后缀）。
 *
 * 平台级的原因（见 `TestTables.IDENTITY_PLATFORM_TABLES` 的注释）：手机号**全局唯一**、
 * 一个账号可进入多个租户；放进租户分表会让同一个人在每个租户各有一份账号，跨租户身份无法收敛。
 *
 * 写法遵循 ADR-0005：普通 `class`（非 data class）、`var` + `private set`、无关联注解
 * （聚合间只存 id 列）、`Instant` → `datetime(6)`；乐观锁与审计时间来自
 * [OptAuditedEntity]（`opt_*` 四列），因此本类只声明业务列。
 */
@Entity
@Table(name = "p_account")
@TenantTable(TenantTableScope.PLATFORM)
class UserAccountEntity : OptAuditedEntity() {

    /**
     * 账号 id（雪花 id，应用侧生成）。
     *
     * 列名与属性名都是 `id`：单列代理主键的命名规则（见 ADR-0005 §14）——
     * 表名 `p_account` 已经表达了"这是账号"，主键再叫 `account_id` 只是把表名重复一遍，
     * 而且领域聚合 `UserAccount.id` 本来就叫 `id`，两边对齐后映射代码不再需要"换名"。
     */
    @Id
    @Column(name = "id", nullable = false)
    var id: Long = 0
        private set

    /**
     * 手机号（登录名）：唯一索引 `uk_p_account_phone (phone, opt_deleted)` 是"全局唯一"的并发兜底。
     *
     * 唯一键里带 `opt_deleted` 是刻意的（见 [com.kmpc.platform.persistence.jpa.OptAuditedEntity]）：
     * 已注销账号的 `opt_deleted` 存的是它自己的 id，于是"同一手机号只能有一条**有效**账号"
     * 这条不变量成立，同时注销历史不被挤掉。
     */
    @Column(name = "phone", length = 32, nullable = false)
    var phone: String = ""
        private set

    /** 凭据（算法版本 + 哈希 + 可选盐）。 */
    @Embedded
    var credential: CredentialEmbeddable = CredentialEmbeddable()
        private set

    /** 邮箱（Phase 4.4 邮箱验证）。 */
    @Column(name = "email", length = 128, nullable = true)
    var email: String? = null
        private set

    /** 手机号是否已验证。 */
    @Column(name = "phone_verified", nullable = false)
    var phoneVerified: Boolean = false
        private set

    /** 是否禁用（R4：禁用即时生效）。 */
    @Column(name = "disabled", nullable = false)
    var disabled: Boolean = false
        private set

    /** 注册时间。 */
    @Column(name = "registered_at", nullable = false)
    var registeredAt: Instant = Instant.EPOCH
        private set

    /** 最近一次凭据变更时间。 */
    @Column(name = "credential_changed_at", nullable = true)
    var credentialChangedAt: Instant? = null
        private set

    /** 用聚合状态覆盖本实体（新增与更新共用一条路径）。 */
    fun bind(account: UserAccount) {
        id = account.id
        phone = account.phone
        credential = CredentialEmbeddable.from(account.credential)
        email = account.email
        phoneVerified = account.phoneVerified
        disabled = account.disabled
        registeredAt = account.registeredAt
        credentialChangedAt = account.credentialChangedAt
    }

    /** 转领域聚合（不产生事件，见 `UserAccount.rehydrate` 的说明）。 */
    fun toDomain(): UserAccount = UserAccount.rehydrate(
        accountId = id,
        phone = phone,
        email = email,
        credential = credential.toDomain(),
        phoneVerified = phoneVerified,
        disabled = disabled,
        registeredAt = registeredAt,
        credentialChangedAt = credentialChangedAt,
        version = optVersion.toLong(),
    )
}
