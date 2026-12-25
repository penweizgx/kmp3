package com.kmpc.identityaccess.application.account

import com.kmpc.identityaccess.application.port.PasswordHasher
import com.kmpc.identityaccess.application.port.TransactionRunner
import com.kmpc.identityaccess.application.port.UserAccountRepository
import com.kmpc.identityaccess.domain.account.PasswordPolicy
import com.kmpc.identityaccess.domain.account.PhoneNumber
import com.kmpc.identityaccess.domain.account.UserAccount
import com.kmpc.platform.domain.id.IdGenerator
import com.kmpc.platform.outbox.OutboxRecorder
import java.security.SecureRandom

/** 代建账号的结果（`initialPassword` 只在新建时非空，且**只返回一次**）。 */
data class ProvisionAccountResult(
    val accountId: Long,
    val phone: String,
    /** 本次是否真的新建了账号（false = 复用既有账号，此时不改口令）。 */
    val created: Boolean,
    /** 新建时的初始口令；复用既有账号时为 null。 */
    val initialPassword: String? = null,
)

/**
 * 代建账号命令处理器（`AccountProvisioningPort` 落点；免短信验证码，`phoneVerified = false`）。
 * 幂等：已有账号直接复用且不重置口令；新建时用 [SecureRandom] 生成一次性初始口令并发 `AccountProvisionedEvt`。
 * 详见 `docs/backend/design-notes/identity-access.md`。
 */
class ProvisionAccountHandler(
    private val accounts: UserAccountRepository,
    private val passwordHasher: PasswordHasher,
    private val ids: IdGenerator,
    private val outbox: OutboxRecorder,
    private val transactions: TransactionRunner,
    /** 口令生成器（可注入替身以便测试断言固定口令）。 */
    private val passwordGenerator: () -> String = { generateInitialPassword() },
) {

    fun handle(rawPhone: String, provisionedByEmployeeId: Long? = null): ProvisionAccountResult {
        val phone = PhoneNumber.of(rawPhone).value

        return transactions.inTransaction {
            accounts.findByPhone(phone)?.let { existing ->
                // 幂等路径：复用既有账号，**不碰口令**（见类 KDoc）
                return@inTransaction ProvisionAccountResult(
                    accountId = existing.id,
                    phone = existing.phone,
                    created = false,
                )
            }

            val rawPassword = passwordGenerator()
            PasswordPolicy.requireAcceptable(rawPassword)
            val account = UserAccount.provision(
                accountId = ids.nextId(),
                phone = phone,
                credential = passwordHasher.encode(rawPassword),
                provisionedByEmployeeId = provisionedByEmployeeId,
            )
            accounts.save(account)
            outbox.record(account.pullPendingEvents())

            ProvisionAccountResult(
                accountId = account.id,
                phone = account.phone,
                created = true,
                initialPassword = rawPassword,
            )
        }
    }

    companion object {

        /** 初始口令长度（取策略上限，口令是随机的、不依赖用户记忆）。 */
        private const val INITIAL_PASSWORD_LENGTH = PasswordPolicy.MAX_LENGTH

        /**
         * 初始口令的字符集：去掉了易混淆的 `0/O/1/l/I`。
         *
         * 初始口令要**照着短信手输**（或从短信里复制），易混淆字符会制造
         * "明明输入对了却登不上"的支持工单。
         */
        private const val ALPHABET = "abcdefghijkmnpqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789"

        /**
         * 生成初始口令（[SecureRandom]，长度取策略上限）。
         *
         * 不用 `Random`：初始口令是账号的第一道凭据，可预测的随机数等于没有随机。
         */
        fun generateInitialPassword(): String {
            val random = SecureRandom()
            return (1..INITIAL_PASSWORD_LENGTH)
                .map { ALPHABET[random.nextInt(ALPHABET.length)] }
                .joinToString("")
        }
    }
}
