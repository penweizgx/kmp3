package com.kmpc.identityaccess.application.account

import com.kmpc.identityaccess.application.AccountNotFoundException
import com.kmpc.identityaccess.application.OperationNotPermittedException
import com.kmpc.identityaccess.application.port.PasswordHasher
import com.kmpc.identityaccess.application.port.TransactionRunner
import com.kmpc.identityaccess.application.port.UserAccountRepository
import com.kmpc.identityaccess.domain.account.CredentialChangeSource
import com.kmpc.identityaccess.domain.account.PasswordPolicy
import com.kmpc.platform.outbox.OutboxRecorder

/** 修改口令命令（C2 的 SELF 分支：验旧密）。 */
data class ChangePasswordCmd(
    /** 目标账号 id。 */
    val accountId: Long,
    /** 旧明文口令（必填：SELF 路径必须比对）。 */
    val oldRawPassword: String,
    /** 新明文口令。 */
    val newRawPassword: String,
)

/**
 * 命令处理器 C2：自助改密（E2，SELF 路径）。
 *
 * 旧密比对在**应用层**执行（BCrypt 属基础设施能力），但"没比对就改密"这条违例由聚合拒绝
 * （[com.kmpc.identityaccess.domain.account.UserAccount.changeCredential] 的 SELF 守卫），
 * 所以处理器必须把比对结论显式传进去——想绕过就得先改聚合，而不是"忘了传一个参数"。
 *
 * 本阶段不做短信码找回（`SMS_RESET` 通道属 Phase 4.2）；改密后的"账号级刷新令牌批量吊销"
 * 留 Phase 4 的读模型订阅者，本阶段由刷新时的账号态复查承担（见 `AuthenticateService`）。
 */
class ChangePasswordHandler(
    private val accounts: UserAccountRepository,
    private val passwordHasher: PasswordHasher,
    private val outbox: OutboxRecorder,
    private val transactions: TransactionRunner,
) {

    fun handle(command: ChangePasswordCmd) {
        // 平台级动作：凭据属于账号（`p_account`），事件走平台发件箱（`p_outbox_event`）。
        // 改自己的口令与"当前在哪个租户"无关——用户在没选工作空间时也应该能改口令。
        transactions.inTransaction {
            val account = accounts.findById(command.accountId)
                ?: throw AccountNotFoundException(command.accountId)

            val oldMatched = passwordHasher.matches(command.oldRawPassword, account.credential)
            if (!oldMatched) throw OperationNotPermittedException("旧口令不正确")

            PasswordPolicy.requireAcceptable(command.newRawPassword)
            account.changeCredential(
                newCredential = passwordHasher.encode(command.newRawPassword),
                by = CredentialChangeSource.SELF_VERIFY,
                oldCredentialMatched = oldMatched,
            )
            accounts.save(account)
            outbox.record(account.pullPendingEvents())
        }
    }
}
