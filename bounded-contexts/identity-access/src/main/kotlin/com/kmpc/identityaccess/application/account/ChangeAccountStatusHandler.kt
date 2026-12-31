package com.kmpc.identityaccess.application.account

import com.kmpc.identityaccess.application.AccountNotFoundException
import com.kmpc.identityaccess.application.OperationNotPermittedException
import com.kmpc.identityaccess.application.port.TokenRevocationPort
import com.kmpc.identityaccess.application.port.TokenTtl
import com.kmpc.identityaccess.application.port.TransactionRunner
import com.kmpc.identityaccess.application.port.UserAccountRepository
import com.kmpc.platform.outbox.OutboxRecorder
import java.time.Clock
import java.time.Instant

/** 设置账号状态命令（C5）。 */
data class SetAccountStatusCmd(
    /** 目标账号 id。 */
    val accountId: Long,
    /** true = 禁用；false = 恢复。 */
    val disabled: Boolean,
    /** 操作者账号 id（平台运营）；自助路径为 null。 */
    val operatorId: Long? = null,
    /** 原因（审计）。 */
    val reason: String? = null,
)

/**
 * 命令处理器 C5：启用/禁用账号（E5）。
 *
 * ## 禁用即时生效（R4）由三处共同保证
 *
 * 1. 本处理器立刻把 `disabled = true` 落库（同事务，不等任何异步投影）；
 * 2. 事务提交成功后立即写入账号级刷新令牌吊销时刻（使此前签发的刷新令牌在重新启用后仍不可复用）；
 * 3. 认证路径每次登录/刷新都重新读账号并检查 `disabled`（见 `AuthenticateService`）；
 *    已签发的**访问令牌**在 ≤15 分钟内仍有效——这是 AD-6 明确接受的窗口，
 *    不靠每请求查库兜底（否则就退化成 AD-6 否决的方案）。
 *
 * 账号是**平台级**对象（`p_account`），因此启用/禁用是平台级动作、事件走平台发件箱
 * （`p_outbox_event`）：一个账号被禁用后，它在**每个**租户里的员工关系都进不去了——
 * 这正是"账号只管登录认证"的必然结果。
 *
 * "禁用自身"在此拒绝：自己把自己锁在门外是运维事故的经典来源，且极易被误点。
 * 注意**只拦禁用**（`disabled = true`）：恢复自身在语义上无害，且当账号被他人禁用后
 * 唯一能自助恢复的情形就是它。
 */
class ChangeAccountStatusHandler(
    private val accounts: UserAccountRepository,
    private val outbox: OutboxRecorder,
    private val transactions: TransactionRunner,
    private val revocation: TokenRevocationPort,
    private val tokenTtl: TokenTtl = TokenTtl(),
    private val clock: Clock = Clock.systemUTC(),
) {

    fun handle(command: SetAccountStatusCmd) {
        if (command.disabled && command.operatorId != null && command.operatorId == command.accountId) {
            throw OperationNotPermittedException("不能禁用自身账号")
        }

        // 平台级动作：账号在 `p_account`，状态变更事件走平台发件箱（`p_outbox_event`）。
        // 因此这里**没有**租户上下文——账号禁用跨越所有租户，不需要也不应该绑定某一个。
        transactions.inTransaction {
            val account = accounts.findById(command.accountId)
                ?: throw AccountNotFoundException(command.accountId)

            account.changeStatus(
                disabled = command.disabled,
                operatorId = command.operatorId,
                reason = command.reason,
            )
            accounts.save(account)
            outbox.record(account.pullPendingEvents())
        }

        // 仅在事务提交成功后且目标为禁用时吊销存量刷新令牌（启用不吊销；事务回滚不误吊销）
        if (command.disabled) {
            revocation.revokeAllForAccount(command.accountId, Instant.now(clock), tokenTtl.refresh)
        }
    }
}
