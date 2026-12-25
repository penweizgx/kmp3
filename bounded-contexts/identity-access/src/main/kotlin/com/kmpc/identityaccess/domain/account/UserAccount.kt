package com.kmpc.identityaccess.domain.account

import com.kmpc.platform.domain.BaseAggregateRoot
import com.kmpc.platform.domain.requireInvariant
import java.time.Instant

/**
 * UserAccount 聚合（蓝图 identity-access/domain-aggregates.md §二）。
 *
 * ## 状态与不变量
 *
 * - `phone` 是**全局唯一**的身份键（平台级表 `p_account`，一个账号可进入多个租户）——
 *   唯一性由两部分共同保证：处理器预检查（给出友好报错）+ `p_account.phone` 唯一索引（并发兜底）。
 *   聚合内只能校验**格式**（[PhoneNumber]），无法校验唯一性（那需要看全库，属于应用层职责）。
 * - `credential` 自带算法版本，改密必须证明旧密（SELF 路径）。
 * - `disabled` 是显式的布尔状态，而不是"能不能登录"的推导结果（AD-6 否决了靠每请求查库兜底推断）。
 *
 * ## 与持久化的关系
 *
 * 本类是**纯 Kotlin 聚合**，不是 JPA 实体：实体在 `infrastructure.jpa`（ADR-0005 的写法规范
 * 要求实体 `var` + `private set`、可被 Hibernate 反射写字段）。两者由仓储适配器互相映射；
 * 聚合因此可以带着 `Instant`、`Set` 等纯 Kotlin 类型出现在单测里，不启动任何框架。
 *
 * ## 本阶段范围（Phase 0.7.4）
 *
 * 只实现 `register`(E1) / `changeCredential`(E2) / `changeStatus`(E5)。
 * `changePhone`(E3)、`verifyEmail`(E4)、WechatLink(E6)、WorkspaceMembership(E7) 留 Phase 4.2~4.5。
 */
class UserAccount private constructor(
    id: Long,
    /** 手机号（登录名），全局唯一。 */
    val phone: String,
    /** 邮箱；Phase 4.4 的邮箱验证会用到，当前可为 null。 */
    val email: String?,
    initialCredential: Credential,
    /** 手机号是否已验证。 */
    val phoneVerified: Boolean,
    initiallyDisabled: Boolean,
    /** 注册时间。 */
    val registeredAt: Instant,
) : BaseAggregateRoot(id) {

    /** 当前凭据；只能经 [changeCredential] 变更。 */
    var credential: Credential = initialCredential
        private set

    /** 是否禁用；只能经 [changeStatus] 变更。 */
    var disabled: Boolean = initiallyDisabled
        private set

    /** 最近一次凭据变更时间；从未变更过为 null。 */
    var credentialChangedAt: Instant? = null
        private set

    override fun toString(): String = "UserAccount(id=$id, phone=$phone, disabled=$disabled)"

    /**
     * E2：变更凭据。
     *
     * @param newCredential 新凭据（哈希由应用层的口令端口算好，领域层不见明文）
     * @param by 变更来源
     * @param oldCredentialMatched **SELF 路径的旧密比对结论**。比对要用 BCrypt（框架能力），
     *   只能由应用层执行并把结论传进来；聚合负责拒绝"没比对就改密"这条违例。
     *   这样写而不是在聚合里比对哈希，是为了在**不引框架**的前提下把不变量的裁决权留在聚合里：
     *   `SELF_VERIFY` + `false` 必然抛，调用方绕不过去。
     */
    fun changeCredential(
        newCredential: Credential,
        by: CredentialChangeSource,
        oldCredentialMatched: Boolean = false,
    ) {
        if (by == CredentialChangeSource.SELF_VERIFY) {
            requireInvariant(oldCredentialMatched, "自助改密必须先比对旧密（SELF 路径守卫）")
        }
        requireInvariant(
            newCredential.hash != credential.hash,
            "新口令与当前口令相同，无需变更",
        )
        requireInvariant(!disabled, "账号已禁用，不能变更凭据")

        credential = newCredential
        val changedAt = Instant.now()
        credentialChangedAt = changedAt
        register(
            CredentialChangedEvt(
                aggregateId = id.toString(),
                newCredential = newCredential,
                changedBy = by,
                changedAt = changedAt,
            ),
        )
    }

    /**
     * E5：启用/禁用账号。
     *
     * "禁用自身"的拦截放在处理器（需要知道操作者是谁，属编排规则，见蓝图方法表的守卫列）。
     * 重复设置同一状态刻意**不静默成功**：那是调用方错误或并发重放，静默通过会让审计流失去信号。
     */
    fun changeStatus(disabled: Boolean, operatorId: Long? = null, reason: String? = null) {
        requireInvariant(this.disabled != disabled, "账号已处于目标状态（disabled=$disabled）")
        this.disabled = disabled
        register(
            AccountStatusChangedEvt(
                aggregateId = id.toString(),
                disabled = disabled,
                operatorId = operatorId,
                reason = reason,
            ),
        )
    }

    companion object {

        /**
         * 工厂：E1 注册账号。
         *
         * @param accountId 应用侧生成的聚合 id（雪花 id，见 ADR-0005「高频写入表不用 IDENTITY」）
         * @param phone 原始手机号；此处归一化并做格式守卫
         * @param credential 初始凭据（明文口令由应用层的口令哈希端口算好）
         */
        fun register(
            accountId: Long,
            phone: String,
            credential: Credential,
            phoneVerified: Boolean = false,
            email: String? = null,
            registeredAt: Instant = Instant.now(),
        ): UserAccount {
            requireInvariant(accountId > 0, "账号 id 必须是正数编号")
            val normalizedPhone = PhoneNumber.of(phone).value
            requireInvariant(email == null || email.contains('@'), "邮箱格式不正确")

            val account = UserAccount(
                id = accountId,
                phone = normalizedPhone,
                email = email,
                initialCredential = credential,
                phoneVerified = phoneVerified,
                initiallyDisabled = false,
                registeredAt = registeredAt,
            )
            account.appendRegistered(
                AccountRegisteredEvt(
                    aggregateId = accountId.toString(),
                    phone = normalizedPhone,
                    credential = credential,
                    phoneVerified = phoneVerified,
                    registeredAt = registeredAt,
                ),
            )
            return account
        }

        /**
         * 工厂：E-新 代建账号（管理员为员工开通，2026-09-22 新增）。
         *
         * ## 与 [register] 的差别只有两条，但都是刻意的
         *
         * 1. **`phoneVerified` 恒为 false**：代建时没有任何证据表明"手机号属于本人"
         *    （码发给员工的手机，管理员拿不到），记成已验证等于伪造审计事实；
         * 2. **记的是 [AccountProvisionedEvt]** 而不是 `AccountRegisteredEvt`：
         *    审计要能区分"本人自助注册"与"管理员代开"（见该事件的 KDoc）。
         *
         * 口令策略与凭据构造与注册完全一致（都由应用层的口令哈希端口算好）——
         * 代建账号不是"低配账号"，它同样要满足 [PasswordPolicy]。
         */
        fun provision(
            accountId: Long,
            phone: String,
            credential: Credential,
            provisionedByEmployeeId: Long?,
            provisionedAt: Instant = Instant.now(),
        ): UserAccount {
            requireInvariant(accountId > 0, "账号 id 必须是正数编号")
            val normalizedPhone = PhoneNumber.of(phone).value

            val account = UserAccount(
                id = accountId,
                phone = normalizedPhone,
                email = null,
                initialCredential = credential,
                // 见上：代建不构成"手机号已验证"的证据
                phoneVerified = false,
                initiallyDisabled = false,
                registeredAt = provisionedAt,
            )
            account.register(
                AccountProvisionedEvt(
                    aggregateId = accountId.toString(),
                    phone = normalizedPhone,
                    provisionedByEmployeeId = provisionedByEmployeeId,
                    provisionedAt = provisionedAt,
                ),
            )
            return account
        }

        /**
         * 从持久化状态重建聚合（仓储适配器专用）。
         *
         * 刻意**不记录任何事件**：重建不是业务事实，把历史事件当新事件重放会让发件箱里
         * 出现重复的业务事实——消费方的事件 ID 幂等挡不住这种"语义重复"。
         */
        fun rehydrate(
            accountId: Long,
            phone: String,
            email: String?,
            credential: Credential,
            phoneVerified: Boolean,
            disabled: Boolean,
            registeredAt: Instant,
            credentialChangedAt: Instant? = null,
            version: Long = 0L,
        ): UserAccount {
            val account = UserAccount(
                id = accountId,
                phone = phone,
                email = email,
                initialCredential = credential,
                phoneVerified = phoneVerified,
                initiallyDisabled = disabled,
                registeredAt = registeredAt,
            )
            account.credentialChangedAt = credentialChangedAt
            if (version > 0L) account.markPersisted(version)
            return account
        }
    }

    /** 记事件的窄入口：`register` 是 BaseAggregateRoot 的 `protected` 成员，同名的工厂函数会让阅读困惑。 */
    private fun appendRegistered(event: AccountRegisteredEvt) = register(event)
}
