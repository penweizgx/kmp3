package com.kmpc.identityaccess.api

import com.kmpc.contracts.response.ApiResponse

import com.kmpc.identityaccess.application.account.RegisterAccountCmd
import com.kmpc.identityaccess.application.account.RegisterAccountHandler
import com.kmpc.identityaccess.application.auth.AuthenticatedSession
import com.kmpc.identityaccess.application.auth.AuthenticateService
import com.kmpc.identityaccess.application.auth.LoginCommand
import com.kmpc.identityaccess.application.port.VerificationCodePort
import com.kmpc.identityaccess.domain.account.PhoneNumber
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.time.Clock
import java.time.Duration
import java.time.Instant

/**
 * 认证端点（api 层：只做协议转换，不含业务规则）。
 *
 * ## 端点与安全规则的关系
 *
 * 登录/注册/刷新/发验证码在 `IdentitySecurityConfiguration` 里是 `permitAll`
 * （它们是**获取身份**的入口）；登出需要认证——它操作的是"当前会话"，
 * 用访问令牌证明会话存在，同时精确吊销请求体里的那一个刷新令牌。
 *
 * ## 为什么登出要同时带访问令牌与刷新令牌
 *
 * 访问令牌回答"你是谁"（鉴权），刷新令牌回答"要吊销哪一个令牌"（吊销以 `jti` 为单位）。
 * 若只凭刷新令牌就能登出，任何拿到令牌的人都能把它作废——那是拒绝服务面，不是登出。
 *
 * ## 认证模型（2026-09-18 切换）
 *
 * 注册与登录都是**平台级**动作，请求体里没有租户；登录响应给出工作空间清单，
 * 客户端选定后用 `X-Tenant-Id` 请求头进入租户（见 `JwtAuthenticationFilter`）。
 *
 * ## 本阶段没有的端点
 *
 * 短信验证码登录（只有注册用验证码）、微信通道、换绑手机号、邮箱验证、RSA 公钥获取。
 */
@RestController
@RequestMapping("/api/auth")
class AuthController(
    private val authenticate: AuthenticateService,
    private val registerAccount: RegisterAccountHandler,
    private val verificationCodes: VerificationCodePort,
    private val clock: Clock,
) {

    /**
     * 发送注册用验证码。
     *
     * 通道形态由配置决定（真实短信 / 本地调试通用码 / 未配置 ⇒ 503）。
     * 响应**恒为 200 + `{code:0,data:null,msg:"ok"}`**（改造前是 204），
     * 且**不透露该手机号是否已注册**：注册前的"手机号是否可用"探测
     * 与登录报错一样，都是账号枚举面。
     */
    @PostMapping("/verification-code")
    fun issueVerificationCode(@RequestBody request: IssueVerificationCodeRequest): ApiResponse<Nothing?> {
        verificationCodes.issue(PhoneNumber.of(request.phone).value)
        // 统一返回体后不再用 204：204 没有 body，"统一外壳"就会出现例外，
        // 前端拦截器得为"成功的空响应"单独写一个分支。
        return ApiResponse.ok()
    }

    /** 密码通道登录：返回访问 + 刷新令牌 + 可进入的工作空间清单。 */
    @PostMapping("/login")
    fun login(@RequestBody request: LoginRequest): ApiResponse<TokenResponse> =
        ApiResponse.ok(
            authenticate.login(
                LoginCommand(
                    phone = request.phone,
                    rawPassword = request.password,
                ),
            ).toResponse(),
        )

    /**
     * 注册账号（平台级：手机号 + 验证码 + 初始口令）。
     *
     * 公开端点：蓝图把"注册/登录"列为访客能力。
     * 注册成功后账号与租户**还没有**任何关系——进入某个租户需要该租户里的管理员
     * 把它关联到某个员工（`POST /api/staffing/employees/{id}/account-link`）。
     */
    @PostMapping("/register")
    fun register(@RequestBody request: RegisterRequest): ApiResponse<RegisterResponse> {
        val result = registerAccount.handle(
            RegisterAccountCmd(
                phone = request.phone,
                verificationCode = request.verificationCode,
                rawPassword = request.password,
                email = request.email,
            ),
        )
        return ApiResponse.ok(
            RegisterResponse(
                accountId = result.accountId,
                phone = result.phone,
                phoneVerified = true,
            ),
        )
    }

    /** 刷新（轮换）：旧刷新令牌立即作废，返回新的一对与最新工作空间清单。 */
    @PostMapping("/refresh")
    fun refresh(@RequestBody request: RefreshTokenRequest): ApiResponse<TokenResponse> =
        ApiResponse.ok(authenticate.refresh(request.refreshToken).toResponse())

    /** 登出：把刷新令牌的 `jti` 放进吊销集。幂等（重复登出不报错）。 */
    @PostMapping("/logout")
    fun logout(@RequestBody request: RefreshTokenRequest): ApiResponse<Nothing?> {
        authenticate.logout(request.refreshToken)
        return ApiResponse.ok()
    }

    private fun AuthenticatedSession.toResponse(): TokenResponse = TokenResponse(
        accessToken = tokens.accessToken,
        refreshToken = tokens.refreshToken,
        expiresIn = secondsUntil(tokens.accessExpiresAt),
        refreshExpiresIn = secondsUntil(tokens.refreshExpiresAt),
        accountId = accountId,
        platformAdmin = platformAdmin,
        workspaces = workspaces.map { WorkspaceResponse.of(it) },
    )

    /** 剩余有效秒数；用秒而不是绝对时刻，避免把客户端与服务端的时钟偏移变成 bug。 */
    private fun secondsUntil(expiresAt: Instant): Long =
        Duration.between(clock.instant(), expiresAt).seconds.coerceAtLeast(0)
}
