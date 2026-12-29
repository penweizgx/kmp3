package com.kmpc.identityaccess.application.auth

import com.kmpc.contracts.port.WorkspaceBrief
import com.kmpc.identityaccess.application.AccountDisabledException
import com.kmpc.identityaccess.application.AuthenticationFailedException
import com.kmpc.identityaccess.application.platform.PlatformAccessService
import com.kmpc.identityaccess.application.port.IssuedTokens
import com.kmpc.identityaccess.application.port.PasswordHasher
import com.kmpc.identityaccess.application.port.TransactionRunner
import com.kmpc.identityaccess.application.port.UserAccountRepository
import com.kmpc.identityaccess.application.token.TokenService
import com.kmpc.identityaccess.domain.account.PhoneNumber

/**
 * 密码通道登录命令（UC-F1 的密码分支；短信/微信通道留后续阶段）。
 *
 * **没有租户参数**（2026-09-18 认证模型切换）：登录只回答"你是不是这个账号"，
 * "你能进哪个租户"由登录响应里的工作空间清单回答，由客户端选定后**每个请求**用
 * `X-Tenant-Id` 指定（见 [TenantAccessService]）。
 * 旧实现把"登录"和"选租户"绑在一起，导致换租户必须重新登录、且租户一旦写进令牌就冻结 15 分钟。
 */
data class LoginCommand(
    /** 登录名 = 手机号；允许带空格/连字符，服务内归一化。 */
    val phone: String,
    /** 明文口令。 */
    val rawPassword: String,
)

/**
 * 认证成功后的会话视图。
 *
 * [workspaces] 是"这个账号能进哪些租户"的**唯一来源**：单个时客户端直接进入，
 * 多个时由用户选择（产品口径：按账号与租户的关系决定进哪个租户）。
 * 令牌本身**不绑定**任何租户，因此"选择租户"只是后续请求带哪个请求头的事。
 *
 * [platformAdmin] 让客户端知道"这个账号是平台管理员"，从而：
 * 1. 工作空间清单是**全部**租户（可能是 0 个）——0 个也不该被当成"没有工作空间、请登出"；
 * 2. 可以显示平台管理入口（真正的边界仍在后端：平台端点由平台层权限码把关）。
 */
data class AuthenticatedSession(
    val accountId: Long,
    val phone: String,
    val workspaces: List<WorkspaceBrief>,
    val tokens: IssuedTokens,
    /** 本次认证的账号是否是**生效的**平台管理员（每请求/每次登录现算，不进令牌）。 */
    val platformAdmin: Boolean = false,
)

/**
 * 密码通道认证服务（登录/刷新应用流程：读账号 → 校验口令 → 列工作空间 → 签发令牌）。
 * 每次登录/刷新重读账号并检查 `disabled`（R4），全程不建立租户上下文。
 * 详见 `docs/backend/design-notes/identity-access.md` 与 `docs/backend/api/auth.md`。
 */
class AuthenticateService(
    private val accounts: UserAccountRepository,
    private val passwordHasher: PasswordHasher,
    private val workspaces: WorkspaceQueryService,
    private val platformAccess: PlatformAccessService,
    private val tokens: TokenService,
    private val transactions: TransactionRunner,
) {

    /**
     * 密码通道登录。
     *
     * @throws AuthenticationFailedException 账号不存在或口令不匹配（**合并报错，防手机号枚举**）
     * @throws AccountDisabledException 账号已禁用（R4：新认证拒绝）
     */
    fun login(command: LoginCommand): AuthenticatedSession {
        val phone = PhoneNumber.of(command.phone).value

        val (account, platformAdmin) = transactions.inTransaction {
            val account = accounts.findByPhone(phone)
                ?: throw AuthenticationFailedException()

            if (!passwordHasher.matches(command.rawPassword, account.credential)) {
                throw AuthenticationFailedException()
            }
            if (account.disabled) throw AccountDisabledException(account.id)

            account to platformAccess.isOperator(account.id)
        }
        val workspaces = workspaces.workspacesOf(account.id, account.phone, platformAdmin)
        return AuthenticatedSession(account.id, account.phone, workspaces, tokens.issuePair(account.id), platformAdmin)
    }

    /**
     * 刷新（轮换）：旧刷新令牌作废，返回新的一对。
     *
     * 复查账号态的理由：刷新令牌最长活 14 天，期间"账号被禁用"必须立刻生效
     * （`TenantViewPort` 的 KDoc 也写明同步查询就是为消灭这个窗口）。
     * 工作空间也**重新列一次**：刷新期间员工关系可能已经变了（入职/离职/换租户），
     * 客户端拿到的清单必须是最新的。**平台管理员身份同样重新判定**——
     * 一次刷新最长能续 14 天，把身份绑在首次登录上等于给撤销开了一个 14 天的窗口。
     */
    fun refresh(refreshToken: String): AuthenticatedSession {
        val claims = tokens.verifyRefreshToken(refreshToken)
        val (account, platformAdmin) = transactions.inTransaction {
            // 令牌主体是账号 id（十进制）。解析不出来说明这枚刷新令牌不是按我们的口径签的
            // ⇒ 与"账号不存在"同样处理：认证失败（不要把它变成 500）。
            val account = accounts.findById(claims.subject.toLongOrNull() ?: throw AuthenticationFailedException())
                ?: throw AuthenticationFailedException()
            if (account.disabled) throw AccountDisabledException(account.id)

            account to platformAccess.isOperator(account.id)
        }
        val workspaces = workspaces.workspacesOf(account.id, account.phone, platformAdmin)
        return AuthenticatedSession(account.id, account.phone, workspaces, tokens.rotate(claims, account.id), platformAdmin)
    }

    /** 登出：把刷新令牌的 `jti` 放进吊销集（幂等）。 */
    fun logout(refreshToken: String) {
        tokens.revokeRefreshToken(refreshToken)
    }
}
