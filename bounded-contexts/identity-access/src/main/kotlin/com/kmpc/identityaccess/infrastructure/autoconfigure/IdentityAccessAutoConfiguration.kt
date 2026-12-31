package com.kmpc.identityaccess.infrastructure.autoconfigure

import com.kmpc.contracts.port.ParentDirectoryPort
import com.kmpc.contracts.port.ResourceCatalogPort
import com.kmpc.contracts.port.PlatformOperatorDirectoryPort
import com.kmpc.contracts.port.RoleCatalogPort
import com.kmpc.contracts.port.StaffDirectoryPort
import com.kmpc.contracts.port.TenantRoleProvisioningPort
import com.kmpc.contracts.port.TenantViewPort
import com.kmpc.contracts.vo.TenantStatus
import com.kmpc.identityaccess.application.account.ChangeAccountStatusHandler
import com.kmpc.identityaccess.application.account.ChangePasswordHandler
import com.kmpc.identityaccess.application.account.RegisterAccountHandler
import com.kmpc.identityaccess.application.auth.AuthenticateService
import com.kmpc.identityaccess.application.auth.TenantAccessService
import com.kmpc.identityaccess.application.auth.WorkspaceQueryService
import com.kmpc.identityaccess.application.port.JwtCodec
import com.kmpc.identityaccess.application.port.PasswordHasher
import com.kmpc.identityaccess.application.port.PlatformOperatorRepository
import com.kmpc.identityaccess.application.port.RoleRepository
import com.kmpc.identityaccess.application.port.TokenRevocationPort
import com.kmpc.identityaccess.application.port.TokenTtl
import com.kmpc.identityaccess.application.port.TransactionRunner
import com.kmpc.identityaccess.application.port.UserAccountRepository
import com.kmpc.contracts.port.AccountProvisioningPort
import com.kmpc.contracts.port.NotificationPort
import com.kmpc.identityaccess.application.account.ProvisionAccountHandler
import com.kmpc.identityaccess.application.port.VerificationCodePort
import com.kmpc.identityaccess.infrastructure.account.AccountProvisioningAdapter
import com.kmpc.identityaccess.application.port.PermissionResourceRepository
import com.kmpc.identityaccess.application.port.ResourceRepository
import com.kmpc.identityaccess.application.port.RoleTemplateRepository
import com.kmpc.identityaccess.application.query.AccountQueryService
import com.kmpc.identityaccess.application.permissionresource.PermissionResourceHandlers
import com.kmpc.identityaccess.application.platform.PlatformAccessService
import com.kmpc.identityaccess.application.query.ResourceQueryService
import com.kmpc.identityaccess.infrastructure.jpa.JpaPermissionResourceRepository
import com.kmpc.identityaccess.infrastructure.jpa.JpaPlatformOperatorRepository
import com.kmpc.identityaccess.infrastructure.jpa.JpaResourceRepository
import com.kmpc.identityaccess.infrastructure.port.PlatformOperatorDirectoryAdapter
import com.kmpc.identityaccess.application.query.RoleCatalogQueryService
import com.kmpc.identityaccess.application.query.RoleTemplateAdminQueryService
import com.kmpc.identityaccess.application.query.RoleTemplateQueryService
import com.kmpc.identityaccess.application.role.AdoptRoleTemplateHandler
import com.kmpc.identityaccess.application.role.ChangeRoleResourcesHandler
import com.kmpc.identityaccess.application.role.DefineRoleHandler
import com.kmpc.identityaccess.application.role.DefineRoleTemplateHandler
import com.kmpc.identityaccess.application.role.MigrateTenantRolesToTemplatesHandler
import com.kmpc.identityaccess.application.role.RestoreTenantRoleToTemplateHandler
import com.kmpc.identityaccess.application.role.RetireRoleHandler
import com.kmpc.identityaccess.application.role.RetireRoleTemplateHandler
import com.kmpc.identityaccess.application.role.ReviseRoleTemplateHandler
import com.kmpc.identityaccess.application.role.ReviveRoleHandler
import com.kmpc.identityaccess.application.role.ReviveRoleTemplateHandler
import com.kmpc.identityaccess.application.token.TokenService
import com.kmpc.identityaccess.infrastructure.catalog.IdentityCatalogRegistrationRunner
import com.kmpc.identityaccess.infrastructure.catalog.IdentityStartupOrder
import com.kmpc.identityaccess.infrastructure.catalog.JpaRoleCatalogAdapter
import com.kmpc.identityaccess.infrastructure.catalog.PermissionResourceRegistrar
import com.kmpc.identityaccess.infrastructure.catalog.RoleTemplateRegistrar
import com.kmpc.identityaccess.infrastructure.catalog.RoleTemplateMigrationRunner
import com.kmpc.identityaccess.infrastructure.catalog.TenantAdminRoleProvisioner
import com.kmpc.identityaccess.infrastructure.jpa.JpaRoleRepository
import com.kmpc.identityaccess.infrastructure.jpa.JpaRoleTemplateRepository
import com.kmpc.identityaccess.infrastructure.jpa.JpaUserAccountRepository
import com.kmpc.identityaccess.infrastructure.security.BCryptPasswordHasher
import com.kmpc.identityaccess.infrastructure.security.Hs256JwtCodec
import com.kmpc.identityaccess.infrastructure.security.IdentitySecurityConfiguration
import com.kmpc.identityaccess.infrastructure.security.InMemoryTokenRevocationStore
import com.kmpc.identityaccess.infrastructure.security.UnavailablePlatformOperatorDirectory
import com.kmpc.identityaccess.infrastructure.notification.MockNotificationPort
import com.kmpc.identityaccess.infrastructure.notification.UnavailableNotificationPort
import com.kmpc.identityaccess.infrastructure.security.MockVerificationCodePort
import com.kmpc.identityaccess.infrastructure.security.RedisTokenRevocationStore
import com.kmpc.identityaccess.infrastructure.security.UnavailableVerificationCodePort
import com.kmpc.identityaccess.infrastructure.tx.SpringTransactionRunner
import com.kmpc.identityaccess.domain.account.AccountProvisionedEvt
import com.kmpc.identityaccess.domain.account.AccountRegisteredEvt
import com.kmpc.identityaccess.domain.account.AccountStatusChangedEvt
import com.kmpc.identityaccess.domain.account.CredentialChangedEvt
import com.kmpc.identityaccess.domain.role.ResourceCatalog
import com.kmpc.identityaccess.domain.role.ResourceTree
import com.kmpc.identityaccess.domain.role.RoleDefinedEvt
import com.kmpc.identityaccess.domain.role.RoleMigratedToTemplateEvt
import com.kmpc.identityaccess.domain.role.RoleResourcesChangedEvt
import com.kmpc.identityaccess.domain.role.RoleRestoredToTemplateEvt
import com.kmpc.identityaccess.domain.role.RoleRetiredEvt
import com.kmpc.identityaccess.domain.role.RoleRevivedEvt
import com.kmpc.identityaccess.domain.role.RoleTemplateDefinedEvt
import com.kmpc.identityaccess.domain.role.RoleTemplateRetiredEvt
import com.kmpc.identityaccess.domain.role.RoleTemplateRevivedEvt
import com.kmpc.identityaccess.domain.role.RoleTemplateRevisedEvt
import com.kmpc.platform.domain.id.IdGenerator
import com.kmpc.platform.domain.id.SnowflakeIdGenerator
import com.kmpc.platform.outbox.OutboxRecorder
import com.kmpc.platform.persistence.database.DatabaseInstanceRegistry
import com.kmpc.platform.outbox.OutboxEventTypeRegistrar
import com.kmpc.platform.outbox.autoconfigure.OutboxAutoConfiguration
import com.kmpc.platform.outbox.codec.JacksonOutboxEventCodec
import jakarta.persistence.EntityManager
import java.time.Clock
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.ApplicationRunner
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.springframework.context.annotation.Import
import org.springframework.security.web.SecurityFilterChain
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import javax.sql.DataSource

/**
 * identity-access 的自动装配（照 `platform-persistence` / `platform-outbox` 的写法）。
 *
 * ## 为什么所有 Bean 都在这里声明，而不是靠组件扫描
 *
 * 组合根 `DemoApplication` 的包是 `com.kmpc.kmp3`，默认组件扫描**覆盖不到** `com.kmpc.identityaccess.*`；
 * 而"能不能被扫到"不该由部署方的包名决定。因此本上下文把自己需要的一切（聚合的端口适配器、
 * 应用服务、安全链、事件类型注册）都通过 `AutoConfiguration.imports` 暴露——
 * 组合根只依赖模块即完成接线（ADR-0006：模块粒度 + 组合根唯一装配点）。
 *
 * ## 与 `_contracts` 的集成点（本阶段唯一的跨上下文真实调用）
 *
 * [AuthenticateService] 与 [RegisterAccountHandler] 依赖 [TenantViewPort]（供应方 platform-tenant 读 `p_tenant`）。
 * 这里是**必需依赖**而不是可选依赖：若容器里没有实现，启动即失败并指出缺什么——
 * 让"租户状态没人校验"这种事不可能悄悄发生。Phase 0.7.5 的端到端 IT 会用真实实现替换测试替身。
 *
 * ## 事件类型注册
 *
 * 本上下文的事件都是**租户事件**（写 `t_outbox_event_<tenantId>`，需要租户上下文），
 * 因此这里只注册事件类型名，不做任何通道判定——通道由事件的 `PlatformEvent` 标记决定（ADR-0003）。
 * 类型名是**落库格式的一部分**，一旦写入就不能随类名重构漂移，故集中在此处声明。
 */
@AutoConfiguration(after = [OutboxAutoConfiguration::class])
@ConditionalOnClass(EntityManager::class, SecurityFilterChain::class)
@EnableConfigurationProperties(IdentityProperties::class)
@Import(IdentitySecurityConfiguration::class)
class IdentityAccessAutoConfiguration {

    @Bean
    fun attendanceRolePermissions(
        roles: RoleRepository,
        templates: com.kmpc.identityaccess.application.port.RoleTemplateRepository,
        resources: com.kmpc.identityaccess.domain.role.ResourceTree,
    ): com.kmpc.contracts.port.AttendanceRolePermissionsPort =
        com.kmpc.identityaccess.infrastructure.catalog.AttendanceRolePermissionsAdapter(roles, templates, resources)

    // ── 平台基座 ────────────────────────────────────────────────────────────

    /**
     * 聚合 id 生成器（雪花 id）。
     *
     * `@ConditionalOnMissingBean`：组合根或其他上下文若已提供（例如统一节点号的实现），以它为准。
     */
    @Bean
    @ConditionalOnMissingBean
    fun identityIdGenerator(properties: IdentityProperties): IdGenerator =
        SnowflakeIdGenerator(nodeId = properties.nodeId)

    /** 值返回版事务边界（见 `TransactionRunner` 的 KDoc）。 */
    @Bean
    @Primary
    @ConditionalOnMissingBean(name = ["identityTransactionRunner"])
    fun identityTransactionRunner(
        @Qualifier("platformTransactionManager") transactionManager: PlatformTransactionManager,
    ): TransactionRunner = SpringTransactionRunner(TransactionTemplate(transactionManager))

    @Bean
    @ConditionalOnMissingBean(name = ["identityTenantTransactionRunner"])
    fun identityTenantTransactionRunner(
        @Qualifier("tenantTransactionManager") transactionManager: PlatformTransactionManager,
    ): TransactionRunner = SpringTransactionRunner(TransactionTemplate(transactionManager))

    // ── 令牌（AD-6） ────────────────────────────────────────────────────────

    /** JWT 编解码器（HS256）；密钥为空或过短时构造失败 = 启动失败（刻意如此）。 */
    @Bean
    @ConditionalOnMissingBean
    fun identityJwtCodec(properties: IdentityProperties): JwtCodec =
        Hs256JwtCodec(secret = properties.jwt.secret)

    /** 令牌有效期（访问 15 分钟 + 刷新 14 天，见 `IdentityProperties.Jwt`）。 */
    @Bean
    @ConditionalOnMissingBean
    fun identityTokenTtl(properties: IdentityProperties): TokenTtl =
        TokenTtl(access = properties.jwt.accessTtl, refresh = properties.jwt.refreshTtl)

    /**
     * 吊销集实现（`kmpc.identity.revocation.store`）。
     *
     * `store=redis` 时**启动即探活**（`verifyConnection`）：配置成 Redis 却连不上，
     * 应该在启动期炸掉，而不是等到用户点登出。
     */
    @Bean
    @ConditionalOnMissingBean
    fun identityTokenRevocationPort(properties: IdentityProperties): TokenRevocationPort =
        when (properties.revocation.store) {
            IdentityProperties.RevocationStore.REDIS -> RedisTokenRevocationStore(
                redisUri = properties.revocation.redis.uri,
                keyPrefix = properties.revocation.redis.keyPrefix,
            ).also { it.verifyConnection() }

            IdentityProperties.RevocationStore.IN_MEMORY -> InMemoryTokenRevocationStore()
        }

    @Bean
    @ConditionalOnMissingBean
    fun identityTokenService(
        codec: JwtCodec,
        revocation: TokenRevocationPort,
        ttl: TokenTtl,
    ): TokenService = TokenService(codec = codec, revocation = revocation, ttl = ttl)

    // ── 端口适配器 ──────────────────────────────────────────────────────────

    @Bean
    @ConditionalOnMissingBean
    fun identityUserAccountRepository(@Qualifier("platformEntityManager") entityManager: EntityManager): UserAccountRepository =
        JpaUserAccountRepository(entityManager)

    @Bean
    @ConditionalOnMissingBean
    fun identityRoleRepository(@Qualifier("tenantEntityManager") entityManager: EntityManager): RoleRepository =
        JpaRoleRepository(entityManager)

    @Bean
    @ConditionalOnMissingBean
    fun identityPasswordHasher(): PasswordHasher = BCryptPasswordHasher()

    /**
     * 平台授权仓储（`p_platform_operator`，平台表）。
     *
     * **只有读**（`findEnabledByAccountId`）：授予与撤销走运维 SQL，
     * 见 `PlatformOperatorRepository` 的 KDoc——不提供写路径是因为"授予平台管理员"
     * 这件事本身需要一个比平台管理员更强的身份来把关，而那个身份不存在。
     */
    @Bean
    @ConditionalOnMissingBean
    fun identityPlatformOperatorRepository(@Qualifier("platformEntityManager") entityManager: EntityManager): PlatformOperatorRepository =
        JpaPlatformOperatorRepository(entityManager)

    /**
     * 平台管理员身份与权限的解析入口（`p_platform_operator`；2026-10-04 平台管理员落地）。
     *
     * 它是 `_contracts` 的 `PlatformOperatorDirectoryPort` 真实实现的数据源，
     * 同时被登录/刷新（列工作空间）与每请求鉴权（解析平台身份与权限码）消费。
     */
    @Bean
    @ConditionalOnMissingBean
    fun identityPlatformAccessService(
        operators: PlatformOperatorRepository,
        resourceTree: ResourceTree,
    ): PlatformAccessService = PlatformAccessService(operators, resourceTree)

    /**
     * 平台运营身份目录（`_contracts`，2026-10-04 / S3 接线；实现于 Phase 4.4 落地）。
     *
     * **真实实现**读 `p_platform_operator` 的生效授权：非运营 ⇒ [PlatformOperatorDirectoryAdapter.operatorIdOf]
     * 返回 null ⇒ 总控侧端点 403；平台管理员（被授予 `platform-admin`）⇒ 放行。
     *
     * ## 与下面那个 fail-closed 兜底的关系（顺序有意义）
     *
     * 两个 Bean 都标 `@ConditionalOnMissingBean`，因此**先声明的这个胜出**：
     * - 组合根（或测试切片）自己提供实现时（例如 `PlatformRoleMigrationOperatorIT` 的替身），
     *   这里与下面的兜底都让位——否则同类型多 Bean 会让注入点直接报 `NoUniqueBeanDefinitionException`；
     * - 都没有提供时才轮到兜底（恒答"不是运营"）。
     *
     * 这样"平台运营"这件事只有一个可被替换的注入点，且替换它**不会**顺带放行别的东西。
     */
    @Bean
    @ConditionalOnMissingBean
    fun identityPlatformOperatorDirectory(
        platformAccess: PlatformAccessService,
    ): PlatformOperatorDirectoryPort = PlatformOperatorDirectoryAdapter(platformAccess)

    /**
     * 平台运营身份目录的 **fail-closed 兜底**（真实实现缺位时才生效）。
     *
     * 恒答"不是运营"⇒ 全部总控侧端点对任何账号一律 403，且**不阻断启动**。
     * **刻意不提供"总是 true"的实现**：那等于把"开租户/改角色模板"这类平台级能力
     * 对全部已登录用户开放，正是计划 §七 M5 记录的失败模式。
     *
     * 真实实现已于 2026-10-04（Phase 4.4）落地，因此本兜底在生产装配里**不会被构造**
     * （`@ConditionalOnMissingBean` + 声明顺序）；它保留给"只加载部分切片的上下文"，
     * 语义仍然是拒绝而不是放行。
     */
    @Bean
    @ConditionalOnMissingBean
    fun unavailablePlatformOperatorDirectory(): PlatformOperatorDirectoryPort = UnavailablePlatformOperatorDirectory()


    /**
     * 短信验证码通道（`kmpc.identity.verification.mode`）。
     *
     * 默认 `disabled`：注册返回 503 并说明缺什么配置。**刻意没有"任意验证码都通过"的实现**——
     * 那等于让任何人在生产上用任意手机号注册账号（见 `UnavailableVerificationCodePort` 的 KDoc）。
     */
    @Bean
    @ConditionalOnMissingBean
    fun identityVerificationCodePort(properties: IdentityProperties): VerificationCodePort =
        when (properties.verification.mode) {
            IdentityProperties.VerificationMode.MOCK ->
                MockVerificationCodePort(universalCode = properties.verification.universalCode)

            IdentityProperties.VerificationMode.DISABLED -> UnavailableVerificationCodePort()
        }

    /**
     * 通知（短信）通道（`kmpc.identity.notification.mode`，2026-09-22 新增）。
     *
     * 默认 `disabled`：只记 WARN 并返回 `false`（**不抛异常**，业务继续）——
     * 与验证码端口恰好相反的失败纪律，理由见 `NotificationPort` 的 KDoc：
     * 通知是副作用，账号已经建好了，发不出去不该让整个业务失败。
     */
    @Bean
    @ConditionalOnMissingBean
    fun identityNotificationPort(properties: IdentityProperties): NotificationPort =
        when (properties.notification.mode) {
            IdentityProperties.NotificationMode.MOCK -> MockNotificationPort()
            IdentityProperties.NotificationMode.DISABLED -> UnavailableNotificationPort()
        }

    /**
     * 账号开通端口（`_contracts`，消费方 = staffing）。
     *
     * 它让 staffing 能"按员工手机号查/建账号"（需求：无账号则自动创建 + 初始密码短信下发）。
     * 与 `RegisterAccountHandler`（自助注册、必填验证码）是两条语义不同的链路，
     * 理由见 `ProvisionAccountHandler` 的 KDoc。
     */
    @Bean
    @ConditionalOnMissingBean
    fun identityAccountProvisioningPort(
        provisionAccount: ProvisionAccountHandler,
        accounts: UserAccountRepository,
    ): AccountProvisioningPort = AccountProvisioningAdapter(
        provisionAccount = provisionAccount,
        accounts = accounts,
    )

    /** 代建账号命令处理器（C-新；`AccountProvisioningPort` 的落点）。 */
    @Bean
    @ConditionalOnMissingBean
    fun identityProvisionAccountHandler(
        accounts: UserAccountRepository,
        passwordHasher: PasswordHasher,
        ids: IdGenerator,
        outbox: OutboxRecorder,
        transactions: TransactionRunner,
    ): ProvisionAccountHandler = ProvisionAccountHandler(
        accounts = accounts,
        passwordHasher = passwordHasher,
        ids = ids,
        outbox = outbox,
        transactions = transactions,
    )

    /**
     * 租户内置角色的开通端口（`_contracts`，消费方 = staffing 的入驻订阅方）。
     *
     * 它是"新租户的自举"：认证模型切换后权限只来自员工角色，而租户里第一个员工
     * （入驻时建的管理员）需要权限才能使用任何功能——本端口提供那个不需要现有权限
     * 就能获得的角色（见 `TenantAdminRoleProvisioner` 的 KDoc）。
     *
     * 2026-09-22 起同一个类还提供 `ensureTeacherRoles`（三类教师角色，懒开通）：
     * 两者都是"内置角色怎么开通"这一件事，共用一次幂等查询的实现更省。
     *
     * **2026-10-03（S2）起实现换成 TC1 采用模板**：开通的不再是"抄一份目录全集的快照角色"，
     * 而是**引用态角色**（`template_code` 指向出厂模板、本地码为空）。那一份快照正是
     * "目录新增的权限码到不了存量租户"的病根（ADR-0008）。
     */
    @Bean
    @ConditionalOnMissingBean
    fun identityTenantRoleProvisioningPort(
        roles: RoleRepository,
        adoptRoleTemplate: AdoptRoleTemplateHandler,
        templates: RoleTemplateRepository,
    ): TenantRoleProvisioningPort = TenantAdminRoleProvisioner(
        roles = roles,
        adoptRoleTemplate = adoptRoleTemplate,
        templates = templates,
    )

    /**
     * 角色目录端口（`_contracts`，消费方 = staffing）。
     *
     * 与上面的授予端口方向相反：那个是 identity 问 staffing"这个账号有哪些角色"，
     * 这个是 staffing 问 identity"这个角色 code 存在吗"。两者刻意分开，
     * 合并会形成双向依赖的接口。
     */
    @Bean
    @ConditionalOnMissingBean
    fun identityRoleCatalogPort(roles: RoleRepository): RoleCatalogPort = JpaRoleCatalogAdapter(roles)

    // ── 应用服务与命令处理器 ────────────────────────────────────────────────

    /**
     * 工作空间清单（"这个账号能进哪些租户"）的唯一实现。
     *
     * 三个消费点：登录响应、刷新响应、`GET /api/identity/me`。见 `WorkspaceQueryService` 的 KDoc
     * （为什么必须只有一个实现、以及平台管理员路径为什么不做逐租户的员工解析）。
     */
    @Bean
    @ConditionalOnMissingBean
    fun identityWorkspaceQueryService(
        staffDirectory: StaffDirectoryPort,
        tenantView: TenantViewPort,
        parentDirectory: org.springframework.beans.factory.ObjectProvider<ParentDirectoryPort>,
    ): WorkspaceQueryService = WorkspaceQueryService(
        staffDirectory = staffDirectory,
        tenantView = tenantView,
        parentDirectory = parentDirectory.getIfAvailable { ParentDirectoryPort.NOOP },
    )

    /**
     * 登录/刷新服务。
     *
     * 依赖 [StaffDirectoryPort]（供应方 staffing）是**硬依赖**：没有它就回答不了
     * "这个账号能进哪些租户"，而那是登录响应的必要内容。缺实现时启动即失败并指出缺什么，
     * 而不是退化成"任何账号都进不去"（那种失败看起来像权限问题，排查成本极高）。
     *
     * **2026-10-04 起改为依赖 [WorkspaceQueryService] + [PlatformAccessService]**：
     * 前者是工作空间清单的唯一实现（含平台管理员分支），后者判定"这个账号是不是平台管理员"。
     * 两者都是平台级读取，**不需要租户上下文**——登录路径的这条边界没有被破坏。
     */
    @Bean
    @ConditionalOnMissingBean
    fun identityAuthenticateService(
        accounts: UserAccountRepository,
        passwordHasher: PasswordHasher,
        workspaces: WorkspaceQueryService,
        platformAccess: PlatformAccessService,
        tokens: TokenService,
        transactions: TransactionRunner,
    ): AuthenticateService = AuthenticateService(
        accounts = accounts,
        passwordHasher = passwordHasher,
        workspaces = workspaces,
        platformAccess = platformAccess,
        tokens = tokens,
        transactions = transactions,
    )

    /**
     * 每请求的租户准入与权限解析（认证模型切换的核心）。
     *
     * 被 `JwtAuthenticationFilter` 调用：租户来自 `X-Tenant-Id` 请求头，
     * 准入依据是"该账号在本租户有有效员工关系"（**平台管理员除外**），
     * 权限来自员工持有的角色（平台管理员取平台层全量租户码）。
     *
     * **2026-10-03（S2）起多两个依赖**：模板仓储（引用态角色的有效码来源，
     * 一次 `IN` 批查覆盖全部引用态角色）与内存资源树（`AllTenantCodes` 形态的码，
     * 0 次 DB）。两者都不引入缓存——每请求现算的口径不变。
     *
     * **2026-10-04（平台管理员）起多一个**：`PlatformAccessService`。平台身份由过滤器
     * 每请求判一次并以参数传入（见 `TenantAccessService.authorize`），本服务不自己再查。
     */
    @Bean
    @ConditionalOnMissingBean
    fun identityTenantAccessService(
        staffDirectory: StaffDirectoryPort,
        tenantView: TenantViewPort,
        roles: RoleRepository,
        templates: RoleTemplateRepository,
        resourceTree: ResourceTree,
        platformAccess: PlatformAccessService,
        accounts: UserAccountRepository,
        parentDirectory: org.springframework.beans.factory.ObjectProvider<ParentDirectoryPort>,
    ): TenantAccessService = TenantAccessService(
        staffDirectory = staffDirectory,
        tenantView = tenantView,
        roles = roles,
        templates = templates,
        resourceTree = resourceTree,
        platformAccess = platformAccess,
        accounts = accounts,
        parentDirectory = parentDirectory.getIfAvailable { ParentDirectoryPort.NOOP },
    )

    @Bean
    @ConditionalOnMissingBean
    fun identityAccountQueryService(accounts: UserAccountRepository): AccountQueryService =
        AccountQueryService(accounts)

    @Bean
    @ConditionalOnMissingBean
    fun identityRegisterAccountHandler(
        accounts: UserAccountRepository,
        passwordHasher: PasswordHasher,
        verificationCodes: VerificationCodePort,
        ids: IdGenerator,
        outbox: OutboxRecorder,
        transactions: TransactionRunner,
    ): RegisterAccountHandler = RegisterAccountHandler(
        accounts = accounts,
        passwordHasher = passwordHasher,
        verificationCodes = verificationCodes,
        ids = ids,
        outbox = outbox,
        transactions = transactions,
    )

    @Bean
    @ConditionalOnMissingBean
    fun identityChangePasswordHandler(
        accounts: UserAccountRepository,
        passwordHasher: PasswordHasher,
        outbox: OutboxRecorder,
        transactions: TransactionRunner,
        revocation: TokenRevocationPort,
        ttl: TokenTtl,
        clock: ObjectProvider<Clock>,
    ): ChangePasswordHandler = ChangePasswordHandler(
        accounts = accounts,
        passwordHasher = passwordHasher,
        outbox = outbox,
        transactions = transactions,
        revocation = revocation,
        tokenTtl = ttl,
        clock = clock.ifAvailable ?: Clock.systemUTC(),
    )

    @Bean
    @ConditionalOnMissingBean
    fun identityChangeAccountStatusHandler(
        accounts: UserAccountRepository,
        outbox: OutboxRecorder,
        transactions: TransactionRunner,
        revocation: TokenRevocationPort,
        ttl: TokenTtl,
        clock: ObjectProvider<Clock>,
    ): ChangeAccountStatusHandler = ChangeAccountStatusHandler(
        accounts = accounts,
        outbox = outbox,
        transactions = transactions,
        revocation = revocation,
        tokenTtl = ttl,
        clock = clock.ifAvailable ?: Clock.systemUTC(),
    )

    @Bean
    @ConditionalOnMissingBean
    fun identityDefineRoleHandler(
        roles: RoleRepository,
        ids: IdGenerator,
        outbox: OutboxRecorder,
        @Qualifier("identityTenantTransactionRunner") transactions: TransactionRunner,
        permissionResources: PermissionResourceRepository,
    ): DefineRoleHandler = DefineRoleHandler(
        roles = roles,
        ids = ids,
        outbox = outbox,
        transactions = transactions,
        permissionResources = permissionResources,
    )

    @Bean
    @ConditionalOnMissingBean
    fun identityChangeRoleResourcesHandler(
        roles: RoleRepository,
        templates: RoleTemplateRepository,
        outbox: OutboxRecorder,
        @Qualifier("identityTenantTransactionRunner") transactions: TransactionRunner,
        permissionResources: PermissionResourceRepository,
    ): ChangeRoleResourcesHandler = ChangeRoleResourcesHandler(
        roles = roles,
        templates = templates,
        outbox = outbox,
        transactions = transactions,
        permissionResources = permissionResources,
    )

    /**
     * TC1 采用角色模板（2026-10-03，S2）。
     *
     * 它同时是**租户开通**的底层路径（`TenantAdminRoleProvisioner` 复用它）：
     * "入驻时建内置管理员角色"与"租户管理员从界面采用模板"是同一个动作——
     * 都是"按模板建一个引用态角色"，差别只在 `builtin` 参数。
     */
    @Bean
    @ConditionalOnMissingBean
    fun identityAdoptRoleTemplateHandler(
        roles: RoleRepository,
        templates: RoleTemplateRepository,
        ids: IdGenerator,
        outbox: OutboxRecorder,
        @Qualifier("identityTenantTransactionRunner") transactions: TransactionRunner,
    ): AdoptRoleTemplateHandler = AdoptRoleTemplateHandler(
        roles = roles,
        templates = templates,
        ids = ids,
        outbox = outbox,
        transactions = transactions,
    )

    /** PC5（租户侧）恢复为模板默认。 */
    @Bean
    @ConditionalOnMissingBean
    fun identityRestoreTenantRoleToTemplateHandler(
        roles: RoleRepository,
        templates: RoleTemplateRepository,
        outbox: OutboxRecorder,
        @Qualifier("identityTenantTransactionRunner") transactions: TransactionRunner,
    ): RestoreTenantRoleToTemplateHandler = RestoreTenantRoleToTemplateHandler(
        roles = roles,
        templates = templates,
        outbox = outbox,
        transactions = transactions,
    )

    /** TC4 退役角色（守卫用 `StaffDirectoryPort.countActiveGrants`）。 */
    @Bean
    @ConditionalOnMissingBean
    fun identityRetireRoleHandler(
        roles: RoleRepository,
        staffDirectory: StaffDirectoryPort,
        outbox: OutboxRecorder,
        @Qualifier("identityTenantTransactionRunner") transactions: TransactionRunner,
    ): RetireRoleHandler = RetireRoleHandler(
        roles = roles,
        staffDirectory = staffDirectory,
        outbox = outbox,
        transactions = transactions,
    )

    /** TC5 重启角色。 */
    @Bean
    @ConditionalOnMissingBean
    fun identityReviveRoleHandler(
        roles: RoleRepository,
        outbox: OutboxRecorder,
        @Qualifier("identityTenantTransactionRunner") transactions: TransactionRunner,
    ): ReviveRoleHandler = ReviveRoleHandler(
        roles = roles,
        outbox = outbox,
        transactions = transactions,
    )

    /**
     * PC1 定义角色模板（2026-11-04，总控侧）。
     *
     * 事件（PE1）由本处理器在保存后发出：`RoleTemplate` 是普通领域类，不记录事件。
     * 唯一性（标识/roleCode 含退役）与"码集合形态固定 EXPLICIT"都在处理器里，
     * 聚合只守格式与不变量——两者的分工见 `RoleTemplateAdminHandlers.kt` 的文件头。
     */
    @Bean
    @ConditionalOnMissingBean
    fun identityDefineRoleTemplateHandler(
        templates: RoleTemplateRepository,
        outbox: OutboxRecorder,
        transactions: TransactionRunner,
        permissionResources: PermissionResourceRepository,
    ): DefineRoleTemplateHandler = DefineRoleTemplateHandler(
        templates = templates,
        outbox = outbox,
        transactions = transactions,
        permissionResources = permissionResources,
    )

    /** PC2 修订角色模板（一次命令只发一条 PE2：changedFields 取并集）。 */
    @Bean
    @ConditionalOnMissingBean
    fun identityReviseRoleTemplateHandler(
        templates: RoleTemplateRepository,
        outbox: OutboxRecorder,
        transactions: TransactionRunner,
        permissionResources: PermissionResourceRepository,
    ): ReviseRoleTemplateHandler = ReviseRoleTemplateHandler(
        templates = templates,
        outbox = outbox,
        transactions = transactions,
        permissionResources = permissionResources,
    )

    /**
     * PC3 退役角色模板（`ACTIVE → RETIRED`）。
     *
     * `retiredAt` 用注入的时钟：与 `identityMigrateTenantRolesToTemplatesHandler` 同口径，
     * 组合根/测试给受控时钟，没有时退回 UTC 系统时钟。
     */
    @Bean
    @ConditionalOnMissingBean
    fun identityRetireRoleTemplateHandler(
        templates: RoleTemplateRepository,
        outbox: OutboxRecorder,
        transactions: TransactionRunner,
        clock: ObjectProvider<Clock>,
    ): RetireRoleTemplateHandler = RetireRoleTemplateHandler(
        templates = templates,
        outbox = outbox,
        transactions = transactions,
        clock = clock.ifAvailable ?: Clock.systemUTC(),
    )

    /** PC4 重启角色模板（`RETIRED → ACTIVE`）。 */
    @Bean
    @ConditionalOnMissingBean
    fun identityReviveRoleTemplateHandler(
        templates: RoleTemplateRepository,
        outbox: OutboxRecorder,
        transactions: TransactionRunner,
    ): ReviveRoleTemplateHandler = ReviveRoleTemplateHandler(
        templates = templates,
        outbox = outbox,
        transactions = transactions,
    )

    /**
     * MC1 存量角色迁移到模板引用（2026-10-04，S3）。
     *
     * 它把 ADR-0008 的病根**收尾**：S2 让"新开通/新采用"的角色进入引用态，而存量内置角色
     * （`builtin = true ∧ template_code IS NULL`）仍是快照式，目录新增的权限码到不了它们。
     * 本处理器按租户把它们接上模板（本地码 ⊆ 模板码 ⇒ 引用态；⊄ ⇒ 定制态），
     * 判据与解析路径**共用** `RoleTemplate.currentCodes` ⇒ 迁移不改变权限本身
     * （引用态只增不减、定制态逐字不变）。
     *
     * 它注入内存 [ResourceTree] 而不是 `PermissionResourceRepository`：规则式全集形态
     * （`tpl.tenant-admin`）的"模板码"就是目录里全部租户层码，与解析路径取同一份内存目录（0 次 DB）。
     */
    @Bean
    @ConditionalOnMissingBean
    fun identityMigrateTenantRolesToTemplatesHandler(
        roles: RoleRepository,
        templates: RoleTemplateRepository,
        outbox: OutboxRecorder,
        @Qualifier("identityTenantTransactionRunner") transactions: TransactionRunner,
        resourceTree: ResourceTree,
        clock: ObjectProvider<Clock>,
    ): MigrateTenantRolesToTemplatesHandler = MigrateTenantRolesToTemplatesHandler(
        roles = roles,
        templates = templates,
        outbox = outbox,
        transactions = transactions,
        resourceTree = resourceTree,
        clock = clock.ifAvailable ?: Clock.systemUTC(),
    )

    // ── 资源树登记 ──────────────────────────────────────────────────────────

    /**
     * 资源树声明收集器（生产装配唯一入口）：合并所有 `ResourceCatalogPort` 实现与 `ResourceCatalog.ALL`。
     * 不将 identity 自身声明单独注册为 Bean，以避免同类型歧义及 `@ConditionalOnMissingBean` 误跳过聚合器。
     * 详见 `docs/backend/design-notes/identity-access.md`。
     */
    @Bean
    @ConditionalOnMissingBean
    fun identityResourceTree(contributors: List<ResourceCatalogPort>): ResourceTree =
        ResourceTree(contributors.flatMap { it.allResources() } + ResourceCatalog.ALL)

    @Bean
    @ConditionalOnMissingBean
    fun identityPermissionResourceRegistrar(
        @Qualifier("platformDataSource") dataSource: DataSource,
        resourceTree: ResourceTree,
    ): PermissionResourceRegistrar = PermissionResourceRegistrar(dataSource, resourceTree)

    // ── 资源树查询 ──────────────────────────────────────────────────────────

    @Bean
    @ConditionalOnMissingBean
    fun identityPermissionResourceRepository(@Qualifier("platformEntityManager") entityManager: EntityManager): PermissionResourceRepository =
        JpaPermissionResourceRepository(entityManager)

    @Bean
    @ConditionalOnMissingBean
    fun identityPermissionResourceHandlers(
        permissionResources: PermissionResourceRepository,
        transactions: TransactionRunner,
        clock: ObjectProvider<Clock>,
    ): PermissionResourceHandlers = PermissionResourceHandlers(
        permissionResources = permissionResources,
        transactions = transactions,
        clock = clock.ifAvailable ?: Clock.systemUTC(),
    )

    @Bean
    @ConditionalOnMissingBean
    fun identityResourceRepository(@Qualifier("platformEntityManager") entityManager: EntityManager): ResourceRepository =
        JpaResourceRepository(entityManager)

    @Bean
    @ConditionalOnMissingBean
    fun identityResourceQueryService(resources: ResourceRepository): ResourceQueryService =
        ResourceQueryService(resources)

    /**
     * RM3：租户可见的角色模板与权限资源（UC-Q-01，需求 N3 的落点）。
     *
     * 没有任何投影表：模板清单与采用情况直读两张权威表，全集形态的码清单现算自内存目录。
     */
    @Bean
    @ConditionalOnMissingBean
    fun identityRoleTemplateQueryService(
        templates: RoleTemplateRepository,
        roles: RoleRepository,
        permissionResources: PermissionResourceRepository,
        resourceTree: ResourceTree,
    ): RoleTemplateQueryService = RoleTemplateQueryService(
        templates = templates,
        roles = roles,
        permissionResources = permissionResources,
        resourceTree = resourceTree,
    )

    /**
     * RM2：总控角色模板管理视图（2026-11-04，PC1~PC4 的读模型）。
     *
     * 与 RM3 同样**没有任何投影表**：字段直读 `p_role_template` 一行 + 码集合
     * （`EXPLICIT` 读 `p_role_template_resource`，`ALL_TENANT_CODES` 从内存目录现算）。
     * 与 RM3 的唯一区别是**不过滤**：总控视角要看全部模板，含退役与 `PLATFORM` 层。
     */
    @Bean
    @ConditionalOnMissingBean
    fun identityRoleTemplateAdminQueryService(
        templates: RoleTemplateRepository,
        permissionResources: PermissionResourceRepository,
        resourceTree: ResourceTree,
    ): RoleTemplateAdminQueryService = RoleTemplateAdminQueryService(
        templates = templates,
        permissionResources = permissionResources,
        resourceTree = resourceTree,
    )

    /** RM4：租户角色目录与有效权限（UC-Q-02）。有效码与差异都是查询期现算，不落库。 */
    @Bean
    @ConditionalOnMissingBean
    fun identityRoleCatalogQueryService(
        roles: RoleRepository,
        templates: RoleTemplateRepository,
        permissionResources: PermissionResourceRepository,
        resourceTree: ResourceTree,
    ): RoleCatalogQueryService = RoleCatalogQueryService(
        roles = roles,
        templates = templates,
        permissionResources = permissionResources,
        resourceTree = resourceTree,
    )

    /**
     * 启动时登记权限码目录。
     *
     * 用 `ApplicationRunner` 而不是 `@PostConstruct`：它保证在**上下文刷新完成之后**执行，
     * 因此"表不存在"的告警不会与 JPA/数据源初始化混在一起，也不会因为提前访问 DataSource
     * 触发循环依赖。失败时只跳过（见 `PermissionResourceRegistrar` 的取舍说明）。
     */
    @Bean
    @ConditionalOnMissingBean(name = ["identityPermissionCatalogRegistrationRunner"])
    fun identityPermissionCatalogRegistrationRunner(
        registrar: PermissionResourceRegistrar,
    ): ApplicationRunner = IdentityCatalogRegistrationRunner(IdentityStartupOrder.RESOURCE_CATALOG) {
        registrar.register()
    }

    // ── 角色模板：出厂声明登记 + 仓储（2026-10-03，S1）──────────────────────

    /**
     * 角色模板仓储（平台表 `p_role_template`，不需要租户上下文）。
     *
     * 它读的是 `p_` 前缀的注册表：**不会被租户 SQL 改写器加后缀**，因此"在租户请求里
     * 每请求批查模板"是安全的一次查询（见 `RoleTemplateRepository` 的 KDoc）。
     */
    @Bean
    @ConditionalOnMissingBean
    fun identityRoleTemplateRepository(
        @Qualifier("platformEntityManager") entityManager: EntityManager,
        clock: ObjectProvider<Clock>,
    ): RoleTemplateRepository = JpaRoleTemplateRepository(
        entityManager = entityManager,
        clock = clock.ifAvailable ?: Clock.systemUTC(),
    )

    /**
     * 出厂角色模板的登记器。
     *
     * 与 [identityPermissionResourceRegistrar] 的差别只有一处，且是刻意的：模板登记的
     * **声明校验失败即启动失败**（`BuiltinRoleTemplates.all` 抛异常时不降级为 WARN）——
     * 声明有缺陷是**代码缺陷**，不是环境问题；而"表不存在"仍然只 WARN（见 `RoleTemplateRegistrar`
     * 的 KDoc 与 `ResourceTreeRules` 的同一条口径）。
     */
    @Bean
    @ConditionalOnMissingBean
    fun identityRoleTemplateRegistrar(
        @Qualifier("platformDataSource") dataSource: DataSource,
        resourceTree: ResourceTree,
    ): RoleTemplateRegistrar = RoleTemplateRegistrar(dataSource, resourceTree)

    /**
     * 启动时登记出厂角色模板。
     *
     * 用 `ApplicationRunner` 而不是 `@PostConstruct`（理由同上面的权限码目录登记器）：
     * 它保证在**上下文刷新完成之后**执行，因此"表不存在"的告警不会与数据源初始化混在一起。
     *
     * **与资源登记的执行顺序无关**：模板的码集合要么是显式声明的字面量、要么是规则式全集
     * （不落码），登记器校验用的是**内存里那棵资源树**，不读 `p_resource`。
     */
    @Bean
    @ConditionalOnMissingBean(name = ["identityRoleTemplateRegistrationRunner"])
    fun identityRoleTemplateRegistrationRunner(
        registrar: RoleTemplateRegistrar,
    ): ApplicationRunner = IdentityCatalogRegistrationRunner(IdentityStartupOrder.ROLE_TEMPLATES) {
        registrar.register()
    }

    // ── 存量角色迁移（MC1）：运维通道（2026-10-04，S3）───────────────────────

    /**
     * **存量角色迁移（MC1）的今日可用路径**：配置驱动的一次性 runner。
     *
     * ## 为什么不是"用总控端点迁移"
     *
     * 总控侧端点靠平台身份判定授权（模板 CRUD 的码还没进目录，SD-3），因此要用它迁移就得先给人
     * 登记平台管理员——把一次有判断的数据动作绑在一个更强的授权上。但 `org` 的端点接线（S4）
     * 之后存量租户的管理员必须已经接上线，否则目录新增的权限码依旧到不了他们。
     * 因此本 bean 给出与既有登记器**同形**的运维通道：显式配置、跑完打印逐租户报告。
     *
     * ## 三个刻意的约束
     *
     * 1. **未配置 `tenants` ⇒ 本 bean 根本不注册**（`@ConditionalOnProperty`）：不配置的应用
     *    与迁移前行为完全一致，不会"默认对所有租户跑一遍"（MG-4：必须有人点名租户）；
     * 2. **`dry-run` 默认 `true`**（见 `IdentityProperties.RoleTemplateMigration`）：配置里少写
     *    一个键的后果是"什么都没发生"，而不是"生产库被改了"；
     * 3. 通过 `Ordered` 在资源及模板登记之后执行；模板行缺失时处理器跳过并告警。
     */
    @Bean
    @ConditionalOnProperty(prefix = "kmpc.identity.role-template-migration", name = ["tenants"])
    @ConditionalOnMissingBean(name = ["identityRoleTemplateMigrationRunner"])
    fun identityRoleTemplateMigrationRunner(
        migrate: MigrateTenantRolesToTemplatesHandler,
        @Qualifier("platformDataSource") dataSource: DataSource,
        properties: IdentityProperties,
        databases: ObjectProvider<DatabaseInstanceRegistry>,
        tenants: TenantViewPort,
    ): ApplicationRunner = RoleTemplateMigrationRunner(
        migrate = migrate,
        dataSource = dataSource,
        tenantSpec = properties.roleTemplateMigration.tenants,
        dryRun = properties.roleTemplateMigration.dryRun,
        registeredTenantIds = databases.ifAvailable?.let {
            { tenants.allTenants().filter { it.status != TenantStatus.CLOSED }.map { it.tenantId }.sorted() }
        },
    )

    // ── 发件箱事件类型注册 ──────────────────────────────────────────────────

    /** 注册本上下文全部事件类型（类型名是落库格式，不可随类名重构漂移）。 */
    @Bean
    @ConditionalOnMissingBean(name = ["identityOutboxEventTypeRegistrar"])
    fun identityOutboxEventTypeRegistrar(): OutboxEventTypeRegistrar = OutboxEventTypeRegistrar { codec ->
        registerIdentityEventTypes(codec)
    }

    /** 供其他模块（如 Phase 1 的集成测试自建编解码器）复用同一份事件类型清单。 */
    companion object {

        /** E1 账号注册。 */
        const val ACCOUNT_REGISTERED_TYPE = "identity.account.registered"

        /** E2 凭据变更。 */
        const val CREDENTIAL_CHANGED_TYPE = "identity.credential.changed"

        /** E5 账号状态变更。 */
        const val ACCOUNT_STATUS_CHANGED_TYPE = "identity.account.status-changed"

        /** E10 角色定义。 */
        const val ROLE_DEFINED_TYPE = "identity.role.defined"

        /** E11 角色权限变更。 */
        const val ROLE_RESOURCES_CHANGED_TYPE = "identity.role.resources-changed"

        /** TE3 角色恢复为模板默认（2026-10-03，S2）。 */
        const val ROLE_RESTORED_TO_TEMPLATE_TYPE = "identity.role.restored-to-template"

        /** TE4 角色退役（2026-10-03，S2）。 */
        const val ROLE_RETIRED_TYPE = "identity.role.retired"

        /** TE5 角色重启（2026-10-03，S2）。 */
        const val ROLE_REVIVED_TYPE = "identity.role.revived"

        /**
         * TE6 存量角色已迁移到模板引用（2026-10-04，S3）。
         *
         * 发出者是 MC1 的命令处理器（不是聚合，见 `domain-commands.md` §1.3）：
         * 一次迁移会改多个角色，处理器按角色各记一条。
         */
        const val ROLE_MIGRATED_TO_TEMPLATE_TYPE = "identity.role.migrated-to-template"

        /*
         * ── 模板侧事件 PE1~PE4（2026-10-03 登记类型；2026-11-04 发出者落地）─────────
         *
         * 发出者是 PC1~PC4 的四个命令处理器（`RoleTemplateAdminHandlers.kt`），
         * 与下方的 `identityDefineRoleTemplateHandler` 等 Bean 一起接线。
         *
         * 授权口径与 MC1 相同：**不声明** `platform:role-template:*` 权限码（SD-3，它仍不在
         * 资源目录里），而是 api 层的 `PlatformOperatorGuard` 用 `PlatformOperatorDirectoryPort`
         * 做平台身份判定。因此"谁有资格发这些事件"的答案是"登记在 p_platform_operator 上的
         * 平台管理员"，与具体权限码无关——口径见 `domain-commands.md` §1.4。
         *
         * 类型名仍是**落库格式**：一旦上线就不能再改名（S2 早登记的意义就在这里）。
         */
        const val ROLE_TEMPLATE_DEFINED_TYPE = "identity.role-template.defined"
        const val ROLE_TEMPLATE_REVISED_TYPE = "identity.role-template.revised"
        const val ROLE_TEMPLATE_RETIRED_TYPE = "identity.role-template.retired"
        const val ROLE_TEMPLATE_REVIVED_TYPE = "identity.role-template.revived"

        /**
         * E-新 账号代建（2026-09-22）。
         *
         * 与 `ACCOUNT_REGISTERED_TYPE` **刻意分开**：两者都是"账号诞生"，但证据不同
         * （自助注册已验验证码 / 代建未验），审计必须能区分（见 `AccountProvisionedEvt` 的 KDoc）。
         */
        const val ACCOUNT_PROVISIONED_TYPE = "identity.account.provisioned"

        /** 把本上下文全部事件类型注册进编解码器。 */
        fun registerIdentityEventTypes(codec: JacksonOutboxEventCodec): JacksonOutboxEventCodec = codec
            .register(ACCOUNT_REGISTERED_TYPE, AccountRegisteredEvt::class)
            .register(CREDENTIAL_CHANGED_TYPE, CredentialChangedEvt::class)
            .register(ACCOUNT_STATUS_CHANGED_TYPE, AccountStatusChangedEvt::class)
            .register(ACCOUNT_PROVISIONED_TYPE, AccountProvisionedEvt::class)
            .register(ROLE_DEFINED_TYPE, RoleDefinedEvt::class)
            .register(ROLE_RESOURCES_CHANGED_TYPE, RoleResourcesChangedEvt::class)
            .register(ROLE_RESTORED_TO_TEMPLATE_TYPE, RoleRestoredToTemplateEvt::class)
            .register(ROLE_RETIRED_TYPE, RoleRetiredEvt::class)
            .register(ROLE_REVIVED_TYPE, RoleRevivedEvt::class)
            .register(ROLE_MIGRATED_TO_TEMPLATE_TYPE, RoleMigratedToTemplateEvt::class)
            .register(ROLE_TEMPLATE_DEFINED_TYPE, RoleTemplateDefinedEvt::class)
            .register(ROLE_TEMPLATE_REVISED_TYPE, RoleTemplateRevisedEvt::class)
            .register(ROLE_TEMPLATE_RETIRED_TYPE, RoleTemplateRetiredEvt::class)
            .register(ROLE_TEMPLATE_REVIVED_TYPE, RoleTemplateRevivedEvt::class)
    }
}
