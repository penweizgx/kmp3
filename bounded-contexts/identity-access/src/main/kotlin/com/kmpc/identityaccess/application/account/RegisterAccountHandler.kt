package com.kmpc.identityaccess.application.account

import com.kmpc.identityaccess.application.InvalidVerificationCodeException
import com.kmpc.identityaccess.application.PhoneAlreadyRegisteredException
import com.kmpc.identityaccess.application.port.PasswordHasher
import com.kmpc.identityaccess.application.port.TransactionRunner
import com.kmpc.identityaccess.application.port.UserAccountRepository
import com.kmpc.identityaccess.application.port.VerificationCodePort
import com.kmpc.identityaccess.domain.account.PasswordPolicy
import com.kmpc.identityaccess.domain.account.PhoneNumber
import com.kmpc.identityaccess.domain.account.UserAccount
import com.kmpc.platform.domain.id.IdGenerator
import com.kmpc.platform.outbox.OutboxRecorder

/**
 * 注册账号命令（C1）。
 *
 * ## 平台级动作（2026-09-18 认证模型切换）
 *
 * 注册**不需要租户**：账号是平台级对象（`p_account`），"他属于哪个租户"由后续的
 * 员工关系回答（同账号可关联多个租户的员工）。旧实现要求传 `tenantId` 只是为了
 * 给"账号注册事件"找个发件箱通道——那件事的正确解法是把 E1 改成**平台事件**
 * （写 `p_outbox_event`），而不是给注册加一个业务上不存在的租户参数。
 *
 * ## 验证码是注册的必填项
 *
 * 手机号是登录名、也是账号的唯一身份键，因此"注册者能收到这个手机号的短信"是
 * 账号真实性的唯一依据。验证码通道由 [VerificationCodePort] 决定形态
 * （真实通道 / 本地调试通用码 / 未配置），**未配置时注册直接失败**，
 * 而不是悄悄放过（见该端口的 KDoc）。
 *
 * 验证码通过后 `phoneVerified = true`——这是"已验证"的事实来源，而不是客户端的自述
 * （旧实现从请求体读 `phoneVerified`，等于让客户端自证清白）。
 */
data class RegisterAccountCmd(
    /** 登录名 = 手机号；允许带空格/连字符，处理器内归一化。 */
    val phone: String,
    /** 短信验证码（通道校验，见 [VerificationCodePort]）。 */
    val verificationCode: String,
    /** 明文口令（6~16 位，见 [PasswordPolicy]）。 */
    val rawPassword: String,
    /** 邮箱（可选，后续的邮箱验证流程用）。 */
    val email: String? = null,
)

/** 注册结果。 */
data class RegisterAccountResult(val accountId: Long, val phone: String)

/**
 * 命令处理器 C1：注册账号（E1）。
 *
 * ## 手机号唯一的两道防线
 *
 * 1. **预检查**（本类）：查一次 `p_account.phone`，命中即给出"手机号已被占用"的友好报错。
 *    它挡不住并发——两个请求可以同时通过预检查。
 * 2. **唯一索引**（数据库）：`p_account.phone` 上的唯一索引是真正的保证。
 *    冲突由仓储适配器在 `save`（含 flush）时转成同一个 [PhoneAlreadyRegisteredException]，
 *    因此调用方看到的语义是一致的，不会因为"恰好并发"而看到裸的数据库异常。
 *    对应用例：`AccountRegistrationConcurrencyIT`（两线程真实并发注册同一手机号）。
 */
class RegisterAccountHandler(
    private val accounts: UserAccountRepository,
    private val passwordHasher: PasswordHasher,
    private val verificationCodes: VerificationCodePort,
    private val ids: IdGenerator,
    private val outbox: OutboxRecorder,
    private val transactions: TransactionRunner,
) {

    fun handle(command: RegisterAccountCmd): RegisterAccountResult {
        val phone = PhoneNumber.of(command.phone).value
        PasswordPolicy.requireAcceptable(command.rawPassword)

        // 验证码校验放在事务外：它可能是一次外部调用（真实短信通道的校验接口），
        // 把它放进数据库事务会让事务的持有时间取决于第三方响应时间。
        // 顺序也是刻意的：先验证码、后查重——否则"手机号是否已注册"这个信息
        // 就能被未持有验证码的人探测出来。
        if (!verificationCodes.verify(phone, command.verificationCode)) {
            throw InvalidVerificationCodeException(phone)
        }

        return transactions.inTransaction {
            if (accounts.findByPhone(phone) != null) throw PhoneAlreadyRegisteredException(phone)

            val credential = passwordHasher.encode(command.rawPassword)
            val account = UserAccount.register(
                accountId = ids.nextId(),
                phone = phone,
                credential = credential,
                // 验证码已通过 ⇒ 手机号已验证。这个字段不再是客户端的自述。
                phoneVerified = true,
                email = command.email,
            )
            accounts.save(account)
            outbox.record(account.pullPendingEvents())

            RegisterAccountResult(accountId = account.id, phone = account.phone)
        }
    }
}
