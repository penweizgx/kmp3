package com.kmpc.identityaccess.api

import com.kmpc.contracts.port.PlatformOperatorDirectoryPort
import com.kmpc.identityaccess.application.account.ChangeAccountStatusHandler
import com.kmpc.identityaccess.application.account.RegisterAccountHandler
import com.kmpc.identityaccess.application.auth.AuthenticateService
import com.kmpc.identityaccess.application.auth.WorkspaceQueryService
import com.kmpc.identityaccess.application.permissionresource.PermissionResourceHandlers
import com.kmpc.identityaccess.application.port.VerificationCodePort
import com.kmpc.identityaccess.application.query.AccountQueryService
import com.kmpc.identityaccess.application.query.ResourceQueryService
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
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication
import org.springframework.context.annotation.Bean
import java.time.Clock

/**
 * api 层的自动装配：把控制器与异常映射注册成 Bean。
 *
 * ## 为什么 api 层单独有一个 `@AutoConfiguration`（而不是让 infrastructure 装配控制器）
 *
 * 六边形分层的方向约束是 **infrastructure 不得依赖 api**（端口适配器不该反向依赖入站协议，
 * 由 ArchUnit 的 `layeredArchitecture` 守着）。而组合根的组件扫描覆盖不到 `com.kmpc.identityaccess.api`
 * （扫描根是 `com.kmpc.kmp3`），控制器必须由某种自动装配声明。
 * 两个约束的交集只有一种合法解法：**在 api 包内声明这个自动装配类**，并在
 * `META-INF/spring/...AutoConfiguration.imports` 里与 infrastructure 的自动装配并列登记——
 * 于是"装配控制器"这件事由 api 自己负责，infrastructure 完全不感知 api 的存在。
 * （用 `@ComponentScan` 从 infrastructure 扫 api 包也能跑通，但那会让扫描范围变成运行时行为，
 * 且架构规则看不出依赖，属于"绕过约束"而不是"满足约束"。）
 *
 * ## 排序为什么用**字符串**而不是类引用
 *
 * 本类只依赖 application 层的 Bean，因此装配顺序本无实质影响；但显式排在 infrastructure 之后
 * 能让"控制器在端口适配器之后注册"这件事在代码里可读。这里刻意用 `afterName` 的**字符串**：
 * 写成 `after = [IdentityAccessAutoConfiguration::class]` 会在字节码里产生
 * `api → infrastructure` 的类依赖，被 ArchUnit 的六边形分层规则判为违规
 * （规则只看依赖方向，不看"只是个排序声明"——这正是它该有的严格性）。
 * 字符串形式既保留意图，又不伪造依赖。
 */
@AutoConfiguration(
    // 目标类名用字符串：避免在字节码里制造 api → infrastructure 依赖（见类 KDoc）
    afterName = ["com.kmpc.identityaccess.infrastructure.autoconfigure.IdentityAccessAutoConfiguration"],
)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnClass(name = ["org.springframework.web.servlet.DispatcherServlet"])
class IdentityAccessApiAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    fun identityAuthController(
        authenticate: AuthenticateService,
        registerAccount: RegisterAccountHandler,
        verificationCodes: VerificationCodePort,
        clock: ObjectProvider<Clock>,
    ): AuthController = AuthController(
        authenticate = authenticate,
        registerAccount = registerAccount,
        verificationCodes = verificationCodes,
        // 允许组合根/测试提供受控时钟（用于断言 expiresIn）；
        // 没有时用 UTC 系统时钟——绝不用默认时区的 `Clock.systemDefaultZone()`，
        // 否则"剩余秒数"会随部署机器的时区变化。
        clock = clock.ifAvailable ?: Clock.systemUTC(),
    )

    @Bean
    @ConditionalOnMissingBean
    fun identityPermissionResourceController(
        handlers: PermissionResourceHandlers,
    ): PermissionResourceController = PermissionResourceController(handlers)

    @Bean
    @ConditionalOnMissingBean
    fun identityIdentityController(
        accounts: AccountQueryService,
        workspaces: WorkspaceQueryService,
        resources: ResourceQueryService,
    ): IdentityController = IdentityController(
        accounts = accounts,
        workspaces = workspaces,
        resources = resources,
    )

    @Bean
    @ConditionalOnMissingBean
    fun identityAccountController(
        accounts: AccountQueryService,
        changeAccountStatus: ChangeAccountStatusHandler,
    ): AccountController = AccountController(
        accounts = accounts,
        changeAccountStatus = changeAccountStatus,
    )

    /**
     * 角色模板与租户角色端点（2026-10-03，S2；2026-12-30 Phase 4.5 补自建角色写端点）。
     *
     * 8 个依赖全部来自 application 层（两个读服务 + 六个命令处理器）：
     * **api 层不认识任何基础设施类**，这让"控制器里有没有偷偷绕过应用层"这类问题
     * 在类型系统与 ArchUnit 两层都无处藏身。
     */
    @Bean
    @ConditionalOnMissingBean
    fun identityRoleController(
        templates: RoleTemplateQueryService,
        roles: RoleCatalogQueryService,
        adoptRoleTemplate: AdoptRoleTemplateHandler,
        defineRole: DefineRoleHandler,
        changeRoleResources: ChangeRoleResourcesHandler,
        restoreToTemplate: RestoreTenantRoleToTemplateHandler,
        retireRole: RetireRoleHandler,
        reviveRole: ReviveRoleHandler,
    ): RoleController = RoleController(
        templates = templates,
        roles = roles,
        adoptRoleTemplate = adoptRoleTemplate,
        defineRole = defineRole,
        changeRoleResources = changeRoleResources,
        restoreToTemplate = restoreToTemplate,
        retireRole = retireRole,
        reviveRole = reviveRole,
    )

    /**
     * 总控侧的存量角色迁移端点（MC1，2026-10-04 / S3）。
     *
     * 它**对没有平台授权行的账号一律 403**（`PlatformOperatorDirectoryPort` 的身份判定）：
     * 模板 CRUD 那一组平台层码还没进资源目录（SD-3），因此这条路径表达不出"有码即放行"，
     * 只能按平台身份判定；而今天 `role_code` 只有 `platform-admin`，它与模板 CRUD 不是同一件事
     * （所以运维登记了平台管理员之后，这里仍然 403——这是刻意的，见用例的注释）。
     * 要迁存量角色，走配置驱动的一次性 runner（见 `RoleTemplateMigrationRunner` 与 `docs/RUNBOOK.md`）。
     * 存在的意义：把"总控入口该长什么样"与"该由谁授权"先钉在契约上，等那组码进目录时直接接线。
     */
    @Bean
    @ConditionalOnMissingBean
    fun identityPlatformRoleMigrationController(
        migrate: MigrateTenantRolesToTemplatesHandler,
        operators: PlatformOperatorDirectoryPort,
    ): PlatformRoleMigrationController = PlatformRoleMigrationController(
        migrate = migrate,
        operators = operators,
    )

    /**
     * 总控侧角色模板管理端点（PC1~PC4 命令 + RM2 只读清单，2026-11-04）。
     *
     * 授权与 MC1 同口径：`PlatformOperatorDirectoryPort` 的平台身份判定（见 `PlatformOperatorGuard`），
     * 不写 `@PreAuthorize`（SD-3：`platform:role-template:manage` 还没进资源目录）。
     * 六个依赖全部来自 application 层与 `_contracts` 的身份端口——api 层不认识任何基础设施类。
     */
    @Bean
    @ConditionalOnMissingBean
    fun identityPlatformRoleTemplateController(
        roleTemplates: RoleTemplateAdminQueryService,
        defineTemplate: DefineRoleTemplateHandler,
        reviseTemplate: ReviseRoleTemplateHandler,
        retireTemplate: RetireRoleTemplateHandler,
        reviveTemplate: ReviveRoleTemplateHandler,
        operators: PlatformOperatorDirectoryPort,
    ): PlatformRoleTemplateController = PlatformRoleTemplateController(
        roleTemplates = roleTemplates,
        defineTemplate = defineTemplate,
        reviseTemplate = reviseTemplate,
        retireTemplate = retireTemplate,
        reviveTemplate = reviveTemplate,
        operators = operators,
    )
}
