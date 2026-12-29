package com.kmpc.identityaccess.api

import com.kmpc.contracts.port.TenantIdentity
import com.kmpc.contracts.port.WorkspaceBrief
import com.kmpc.contracts.vo.TenantStatus
import java.time.Instant

/**
 * 认证与身份端点的请求/响应 DTO（协议层）。
 *
 * ## 为什么单独一套 DTO，不直接收发应用层的命令/结果
 *
 * - 命令对象带的是**业务语义**，协议对象带的是**可被外部设置的内容**；两者混用等于让客户端
 *   决定业务字段（"手机号已验证"这种自述绝不能让客户端写——验证码通过才是事实来源）。
 * - 响应只暴露必要字段：**响应里永远不出现 `credential`（口令哈希）**。
 *
 * 校验规则不放在这里（不用 `@Valid`）：手机号格式、口令策略都在领域层（`PhoneNumber`/`PasswordPolicy`）
 * 有唯一实现与单测，协议层再抄一遍必然漂移。缺字段/类型不符由 Jackson 绑定失败 → 400 兜住。
 */

/**
 * 登录请求（密码通道）。
 *
 * **没有 `tenantId`**（2026-09-18 认证模型切换）：登录只回答"你是不是这个账号"，
 * 能进哪个租户由响应里的 [TokenResponse.workspaces] 给出，客户端选定后
 * **每个请求**用 `X-Tenant-Id` 请求头指定。
 */
data class LoginRequest(
    /** 登录名 = 手机号。 */
    val phone: String,
    /** 明文口令。 */
    val password: String,
)

/**
 * 注册请求。
 *
 * 平台级动作：**没有 `tenantId`**。账号注册后与租户的关系由"员工-账号关联"建立
 * （先注册账号，再由租户里的管理员把他关联到某个员工）。
 */
data class RegisterRequest(
    val phone: String,
    /** 短信验证码（必填：它是"注册者能收到这个手机号短信"的唯一依据）。 */
    val verificationCode: String,
    val password: String,
    val email: String? = null,
)

/** 发送验证码请求。 */
data class IssueVerificationCodeRequest(
    val phone: String,
)

/** 刷新 / 登出请求：都只需要刷新令牌本身。 */
data class RefreshTokenRequest(
    val refreshToken: String,
)

/** 注册响应。 */
data class RegisterResponse(
    val accountId: Long,
    val phone: String,
    /** 验证码通过 ⇒ 手机号已验证（事实来源是验证码校验，不是客户端自述）。 */
    val phoneVerified: Boolean,
)

/**
 * 令牌响应。
 *
 * `expiresIn` / `refreshExpiresIn` 用**秒**（而不是时间戳）：客户端只需要相对时长，
 * 绝对时刻会让客户端与服务端的时钟偏移直接变成 bug。
 *
 * [workspaces] 是"这个账号能进哪些租户"的唯一来源：**单个时客户端直接进入、多个时由用户选择**。
 * 令牌不绑定租户，因此"换租户"只是后续请求改带哪个 `X-Tenant-Id`，不需要重新登录。
 *
 * ## [platformAdmin]（2026-10-04 平台管理员）
 *
 * 平台管理员的 [workspaces] 是**平台上全部非 CLOSED 租户**（可能是 0 个——全新环境里
 * 平台管理员先于任何租户存在）。客户端据此知道两件事：
 * 1. **0 个工作空间不等于"没有账号权限"**，不该清会话（否则全新环境是个死局）；
 * 2. 可以显示平台管理入口（真正的边界仍在后端：平台端点由平台层权限码把关）。
 *
 * 它**不在令牌里**：每次登录/刷新与每个请求都重新判定，撤销授权立刻生效。
 */
data class TokenResponse(
    val accessToken: String,
    val refreshToken: String,
    /** 固定 `Bearer`，方便客户端直接拼 `Authorization` 头。 */
    val tokenType: String = "Bearer",
    val expiresIn: Long,
    val refreshExpiresIn: Long,
    val accountId: Long,
    /** 本次认证的账号是否是平台管理员。 */
    val platformAdmin: Boolean,
    val workspaces: List<WorkspaceResponse>,
)

/**
 * 工作空间。
 *
 * 两种形态共用这一个响应形状（见 `WorkspaceBrief` 的 KDoc）：
 * - **员工关系**（普通账号）：[employeeId] / [employeeName] 必有值，[platformAdmin] 为 false；
 * - **平台管理员的租户范围**：[employeeId] / [employeeName] 为 null（他在这个租户里可能
 *   根本没有员工档案），[platformAdmin] 为 true。
 *
 * 刻意不用一个额外字段去区分（例如 `kind`）：`platformAdmin` 本身就是那个区分，
 * 再加一层会让客户端要判两处、并且两处可能不一致。
 */
data class WorkspaceResponse(
    val tenantId: Long,
    val tenantName: String,
    /** 在本租户里"我是谁"——员工 id 与姓名；平台管理员且无员工档案时为 null。 */
    val employeeId: Long?,
    val employeeName: String?,
    /** 所属单位名（总部或校区；展示用，随组织改名而变）。 */
    val unitName: String? = null,
    /** 这条工作空间是否来自平台管理员身份（而不是员工关系）。 */
    val platformAdmin: Boolean = false,
    /**
     * 租户当前状态（准入事实）。
     *
     * 员工关系路径恒为 `ACTIVE`（非 ACTIVE 的租户不会被列出来）；
     * 平台管理员会带出 `ONBOARDING`/`SUSPENDED`（可进入，但客户端应当显示出来）。
     * `CLOSED` 不会出现：进不去。
     */
    val tenantStatus: TenantStatus? = null,
    val identities: List<TenantIdentity> = listOf(TenantIdentity.STAFF),
) {
    companion object {
        /** 由 `_contracts` 的快照转换（协议层转换集中在此，便于一眼看出对外暴露了哪些字段）。 */
        fun of(brief: WorkspaceBrief): WorkspaceResponse = WorkspaceResponse(
            tenantId = brief.tenantId,
            tenantName = brief.tenantName,
            employeeId = brief.employeeId,
            employeeName = brief.employeeName,
            unitName = brief.unitName,
            platformAdmin = brief.platformAdmin,
            tenantStatus = brief.tenantStatus,
            identities = brief.identities,
        )
    }
}

/**
 * 当前用户信息响应（UC-Q1 最小版）。
 *
 * ## 为什么它不需要权限码（与其他受保护端点的区别）
 *
 * 这是**账号级自助端点**：返回的是"你自己的账号信息"，授权依据是"令牌主体就是你自己"
 * （`accountId` 来自令牌，不接受任何请求参数指定别人的账号）。
 * 权限码是**租户内的功能权限**，用它来把守"看自己"会造成一个死循环：
 * 新注册的账号还没有员工关系、没有角色，于是拿不到任何权限码，
 * 连"我有哪些工作空间"都查不到——而这恰恰是他决定进入哪个租户所必需的信息。
 *
 * [currentTenant] 只在请求带了 `X-Tenant-Id` 时出现：它回答"本次请求我以什么身份在哪个租户里"，
 * 与 [workspaces]（我能进哪些租户）是两件事。
 */
data class MeResponse(
    val accountId: Long,
    val phone: String,
    val email: String?,
    val phoneVerified: Boolean,
    val disabled: Boolean,
    val registeredAt: Instant,
    /** 这个账号是否是平台管理员（每次请求重新判定）。 */
    val platformAdmin: Boolean,
    /** 这个账号能进入的工作空间（登录后选择用；平台管理员为全部非 CLOSED 租户）。 */
    val workspaces: List<WorkspaceResponse>,
    /** 本次请求的租户身份；未指定 `X-Tenant-Id` 时为 null。 */
    val currentTenant: CurrentTenantResponse?,
    /**
     * 本次请求的权限码（每请求现算）。
     *
     * 三种形态：**带租户头** ⇒ 员工角色展开的码（平台管理员 ⇒ 租户层全集）；
     * **不带租户头**的普通账号 ⇒ 空集；**不带租户头**的平台管理员 ⇒ 平台层全集
     * （否则他过不了平台端点上的 `@PreAuthorize`）。
     */
    val authorities: Set<String>,
)

/**
 * 本次请求的租户身份（`X-Tenant-Id` 通过准入判定后的结论）。
 *
 * [employeeId] / [employeeName] **可空且只在一种情况下为空**：平台管理员进入了一个
 * 他没有员工档案的租户（见 `TenantAccess` 的 KDoc 表格）。客户端此时应显示"平台管理员"
 * 而不是空白姓名。
 */
data class CurrentTenantResponse(
    val tenantId: Long,
    val employeeId: Long?,
    val employeeName: String?,
    /** 本次请求是否以平台管理员身份进入该租户。 */
    val platformAdmin: Boolean = false,
    /** 本次请求在当前租户下拥有的有效身份集合（STAFF / PARENT）。 */
    val identities: List<TenantIdentity> = listOf(TenantIdentity.STAFF),
)

/** 错误响应：`code` 是稳定的机器可读标识，`message` 是给人看的中文说明。 */
data class ApiErrorResponse(
    val code: String,
    val message: String,
)
