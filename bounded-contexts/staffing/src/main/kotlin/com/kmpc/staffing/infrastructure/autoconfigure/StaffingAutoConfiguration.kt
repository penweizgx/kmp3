package com.kmpc.staffing.infrastructure.autoconfigure

import com.kmpc.contracts.port.ClazzQueryPort
import com.kmpc.contracts.port.ResourceCatalogPort
import com.kmpc.contracts.port.AccountProvisioningPort
import com.kmpc.contracts.port.NotificationPort
import com.kmpc.contracts.port.RoleCatalogPort
import com.kmpc.contracts.port.StaffDirectoryPort
import com.kmpc.contracts.port.StaffingValidationPort
import com.kmpc.contracts.port.StructureQueryPort
import com.kmpc.contracts.port.OnboardingStepReportingPort
import com.kmpc.contracts.port.TenantRoleProvisioningPort
import com.kmpc.contracts.port.TenantViewPort
import com.kmpc.platform.domain.id.IdGenerator
import com.kmpc.platform.domain.id.SnowflakeIdGenerator
import com.kmpc.platform.outbox.IdempotentConsumerFactory
import com.kmpc.platform.outbox.OutboxEventTypeRegistrar
import com.kmpc.platform.outbox.OutboxRecorder
import com.kmpc.platform.outbox.autoconfigure.OutboxAutoConfiguration
import com.kmpc.platform.outbox.codec.JacksonOutboxEventCodec
import com.kmpc.platform.persistence.tenant.TenantContext
import com.kmpc.staffing.application.command.ClazzClosedTeachingTruncator
import com.kmpc.staffing.application.command.EmployeeAccountLinkHandler
import com.kmpc.staffing.application.command.EmployeeCommandHandler
import com.kmpc.staffing.application.onboarding.AdminEmployeeProvisioner
import com.kmpc.staffing.application.query.ClazzTeachingQueryService
import com.kmpc.staffing.application.query.EmployeeQueryService
import com.kmpc.staffing.application.query.StaffDirectoryQueryService
import com.kmpc.staffing.domain.employee.EmployeeDeletedEvt
import com.kmpc.staffing.domain.employee.EmployeeOnboardedEvt
import com.kmpc.staffing.domain.employee.EmployeeOrgAssignedEvt
import com.kmpc.staffing.domain.employee.EmployeeProfileChangedEvt
import com.kmpc.staffing.domain.employee.EmployeeResignedEvt
import com.kmpc.staffing.domain.employee.EmployeeRolesChangedEvt
import com.kmpc.staffing.domain.employee.TeachingAssignedEvt
import com.kmpc.staffing.domain.employee.TeachingReleasedEvt
import com.kmpc.staffing.domain.link.EmployeeAccountLinkedEvt
import com.kmpc.staffing.domain.link.EmployeeAccountLinkRevokedEvt
import com.kmpc.staffing.domain.port.EmployeeAccountLinkRepository
import com.kmpc.staffing.domain.port.EmployeeNumberSequencePort
import com.kmpc.staffing.domain.port.EmployeeRepository
import com.kmpc.staffing.domain.port.TenantContextScope
import com.kmpc.staffing.domain.port.TenantIdProvider
import com.kmpc.staffing.infrastructure.event.StaffingClazzClosedListener
import com.kmpc.staffing.infrastructure.event.StaffingTenantEventListener
import com.kmpc.staffing.infrastructure.event.EmployeeLinkRevocationListener
import com.kmpc.staffing.infrastructure.persistence.JpaEmployeeAccountLinkRepository
import com.kmpc.staffing.infrastructure.persistence.JpaEmployeeRepository
import com.kmpc.staffing.infrastructure.sequence.MySqlEmployeeNumberSequence
import com.kmpc.staffing.infrastructure.resource.StaffingResourceCatalog
import com.kmpc.staffing.infrastructure.supplier.StaffingValidationAdapter
import jakarta.persistence.EntityManager
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.beans.factory.annotation.Value
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import javax.sql.DataSource
import java.time.Clock

/**
 * staffing 自动装配（经 `AutoConfiguration.imports` 暴露，ADR-0006）。
 * 对外供应 [StaffDirectoryPort] 与 [StaffingValidationPort]；对内必需 [StructureQueryPort]、[ClazzQueryPort] 与 [RoleCatalogPort]。
 * 详见 `docs/backend/design-notes/staffing.md`。
 */
@AutoConfiguration(after = [OutboxAutoConfiguration::class])
@ConditionalOnClass(EntityManager::class, TenantContext::class)
@EnableConfigurationProperties(StaffingProperties::class)
class StaffingAutoConfiguration {

    @Bean
    fun billingHeadTeacherQueryPort(
        @Qualifier("tenantEntityManager") entityManager: EntityManager,
    ): com.kmpc.contracts.port.BillingHeadTeacherQueryPort =
        com.kmpc.staffing.infrastructure.supplier.BillingHeadTeacherQueryAdapter(entityManager)

    @Bean
    fun attendanceStaffingQueryPort(@Qualifier("tenantEntityManager") entityManager: EntityManager): com.kmpc.contracts.port.AttendanceStaffingQueryPort =
        com.kmpc.staffing.infrastructure.supplier.AttendanceStaffingQueryAdapter(entityManager)

    // ── 平台基座 ────────────────────────────────────────────────────────────

    /**
     * 聚合 id 生成器（雪花 id）。
     *
     * 员工 id **不是**雪花值（它是 12 位编号，见 `EmployeeNumbering`）；这里生成的是
     * 关联行等"不需要可读编号"的主键。
     */
    @Bean
    @ConditionalOnMissingBean
    fun staffingIdGenerator(properties: StaffingProperties): IdGenerator =
        SnowflakeIdGenerator(nodeId = properties.nodeId)

    /**
     * 时钟（应用层用它取"现在"，可注入替身以便测试固定时间）。
     *
     * 条件用**类型**而不是名字：组合根（或测试）提供一个 `Clock` 时，本 Bean 必须让位，
     * 否则同一个类型出现两个 Bean，注入点报 `NoUniqueBeanDefinitionException`——
     * 而报错信息只会说"找到两个 Clock"，与真正的原因（条件写成了按名字判断）看不出关系。
     */
    @Bean
    @ConditionalOnMissingBean(Clock::class)
    fun staffingClock(): Clock = Clock.systemUTC()

    /** 当前租户（读）。 */
    @Bean
    @ConditionalOnMissingBean
    fun staffingTenantIdProvider(): TenantIdProvider = TenantIdProvider { TenantContext.require() }

    /** 租户上下文（建立与恢复）。只暴露给入站边界（事件监听器）使用。 */
    @Bean
    @ConditionalOnMissingBean
    fun staffingTenantContextScope(): TenantContextScope = object : TenantContextScope {
        override fun <T> runWith(tenantId: Long, block: () -> T): T = TenantContext.runWith(tenantId, block)
    }

    // ── 端口适配器 ──────────────────────────────────────────────────────────

    @Bean
    @ConditionalOnMissingBean
    fun staffingEmployeeRepository(@Qualifier("tenantEntityManager") entityManager: EntityManager): EmployeeRepository =
        JpaEmployeeRepository(entityManager)

    @Bean
    @ConditionalOnMissingBean
    fun staffingEmployeeAccountLinkRepository(@Qualifier("platformEntityManager") entityManager: EntityManager): EmployeeAccountLinkRepository =
        JpaEmployeeAccountLinkRepository(entityManager)

    /**
     * 员工序号发号器。
     *
     * **要注入 `EmployeeRepository`**：发号前必须先问"本租户已发到几号了"
     * （含墓碑行），否则计数器行缺失/落后时会从 1 重发、撞上既有员工并静默覆盖
     * （见 `MySqlEmployeeNumberSequence` 的 KDoc）。依赖方向是"适配器 → 领域端口"，
     * 且仓储不认识本端口，无循环。
     */
    @Bean
    @ConditionalOnMissingBean
    fun staffingEmployeeNumberSequence(
        @Qualifier("tenantDataSource") tenantDataSource: DataSource,
        employees: EmployeeRepository,
        @Value("\${kmpc.persistence.database-isolation.enabled:false}") split: Boolean,
    ): EmployeeNumberSequencePort = MySqlEmployeeNumberSequence(JdbcTemplate(tenantDataSource), employees, split)

    // ── 应用服务与命令处理器 ────────────────────────────────────────────────

    @Bean
    @ConditionalOnMissingBean
    fun staffingEmployeeAccountLinkHandler(
        employees: EmployeeRepository,
        links: EmployeeAccountLinkRepository,
        accounts: AccountProvisioningPort,
        notifications: NotificationPort,
        tenantView: TenantViewPort,
        tenantIds: TenantIdProvider,
        ids: IdGenerator,
        clock: Clock,
        outbox: OutboxRecorder,
        @Qualifier("platformTransactionManager") platformTransactionManager: PlatformTransactionManager,
        @Value("\${kmpc.persistence.database-isolation.enabled:false}") split: Boolean,
    ): EmployeeAccountLinkHandler = EmployeeAccountLinkHandler(
        employees = employees,
        links = links,
        accounts = accounts,
        notifications = notifications,
        tenantView = tenantView,
        tenantIds = tenantIds,
        ids = ids,
        clock = clock,
        outbox = outbox,
        platformTransactions = TransactionTemplate(platformTransactionManager),
        isolatedDatabase = split,
    )

    @Bean
    @ConditionalOnMissingBean
    fun staffingEmployeeCommandHandler(
        employees: EmployeeRepository,
        tenantIds: TenantIdProvider,
        sequences: EmployeeNumberSequencePort,
        structure: StructureQueryPort,
        clazzes: ClazzQueryPort,
        roles: RoleCatalogPort,
        roleProvisioning: TenantRoleProvisioningPort,
        links: EmployeeAccountLinkHandler,
        clock: Clock,
        outbox: OutboxRecorder,
        @Qualifier("tenantTransactionManager") tenantTransactionManager: PlatformTransactionManager,
        @Value("\${kmpc.persistence.database-isolation.enabled:false}") split: Boolean,
    ): EmployeeCommandHandler = EmployeeCommandHandler(
        repository = employees,
        tenantIds = tenantIds,
        sequences = sequences,
        structure = structure,
        clazzes = clazzes,
        roles = roles,
        roleProvisioning = roleProvisioning,
        links = links,
        clock = clock,
        outbox = outbox,
        isolatedDatabase = split,
        tenantTransactions = TransactionTemplate(tenantTransactionManager),
    )

    @Bean
    @ConditionalOnMissingBean
    fun staffingEmployeeQueryService(
        employees: EmployeeRepository,
        links: EmployeeAccountLinkRepository,
        structure: StructureQueryPort,
        clazzes: ClazzQueryPort,
        clock: Clock,
    ): EmployeeQueryService = EmployeeQueryService(
        employees = employees,
        links = links,
        structure = structure,
        clazzes = clazzes,
        clock = clock,
    )

    /**
     * 班级任教名单读侧（`UC-Q5` / F4-A，2026-10-05）。
     *
     * 依赖只有两个：本上下文仓储（元组投影取数）与 [ClazzQueryPort]（班级存在性校验）。
     * **不要**给它加 `StructureQueryPort`/`Clock`：本读侧不下发校区名、也不按日期派生
     * （"当前"由 `endDate is null` 定义，见 `docs/API.md` §3.9）——多出来的依赖会让下一个
     * 读的人以为它需要这些上下文。
     */
    @Bean
    @ConditionalOnMissingBean
    fun staffingClazzTeachingQueryService(
        employees: EmployeeRepository,
        clazzes: ClazzQueryPort,
    ): ClazzTeachingQueryService = ClazzTeachingQueryService(
        employees = employees,
        clazzes = clazzes,
    )

    // ── 对外供应方端口 ──────────────────────────────────────────────────────

    /** `StaffDirectoryPort`（identity ← staffing）：工作空间清单与主体解析。 */
    @Bean
    @ConditionalOnMissingBean
    fun staffingStaffDirectoryPort(
        links: EmployeeAccountLinkRepository,
        employees: EmployeeRepository,
        structure: StructureQueryPort,
        tenantView: TenantViewPort,
        tenantScope: TenantContextScope,
    ): StaffDirectoryPort = StaffDirectoryQueryService(
        links = links,
        employees = employees,
        structure = structure,
        tenantView = tenantView,
        tenantScope = tenantScope,
    )

    /*
     * 2026-10-05 退役：这里原先还有一个 `staffingClazzTeachingReadPort` Bean
     * （装配 `StaffingTeachingReadAdapter`）。那个端口 `ClazzTeachingReadPort` 是**孤儿**——
     * `findOpenAssignments` 全仓 0 个调用点，且它的形状不可能被今天的写模型满足
     * （`headTeacherId: Long?` 单值 vs 库允许同班多个班主任，适配器用 `firstOrNull` 静默丢弃其余；
     * `LIFE_TEACHER` 被整类丢弃）。它唯一有价值的那句 JPQL（tuple 投影 + `endDate is null` +
     * `order by e.id` 的形态）已由 F4-A 的新读侧承接：见
     * `JpaEmployeeRepository.findOpenTeachingRows` 与 `ClazzTeachingQueryService`。
     */

    /** `StaffingValidationPort`（org ← staffing）：教师在职校验与任教分配。 */
    @Bean
    @ConditionalOnMissingBean
    fun staffingStaffingValidationPort(
        employees: EmployeeRepository,
        clazzes: ClazzQueryPort,
        tenantIds: TenantIdProvider,
        roleProvisioning: TenantRoleProvisioningPort,
        clock: Clock,
        outbox: OutboxRecorder,
        @Qualifier("tenantTransactionManager") tenantTransactionManager: PlatformTransactionManager,
    ): StaffingValidationPort = StaffingValidationAdapter(
        employees = employees,
        clazzes = clazzes,
        tenantIds = tenantIds,
        roleProvisioning = roleProvisioning,
        clock = clock,
        outbox = outbox,
        tenantTransactions = TransactionTemplate(tenantTransactionManager),
    )

    // ── 事件订阅 ────────────────────────────────────────────────────────────

    /**
     * 结班截断任教的**应用层编排**（`ClazzClosedEvt` 订阅方的下游，2026-10-04 接线）。
     *
     * 单独成 Bean 而不是写进监听器：监听器是基础设施层的入站边界（只管租户上下文、去重与事务），
     * 编排属于应用层——与入驻订阅方 `AdminEmployeeProvisioner` 的分工完全一致。
     */
    @Bean
    @ConditionalOnMissingBean
    fun staffingClazzClosedTeachingTruncator(
        employees: EmployeeRepository,
        clock: Clock,
        outbox: OutboxRecorder,
    ): ClazzClosedTeachingTruncator = ClazzClosedTeachingTruncator(
        employees = employees,
        clock = clock,
        outbox = outbox,
    )

    /**
     * `ClazzClosedEvt` 订阅方（org ← 事件 → staffing）：班级结班后截断该班全部开放任教段。
     *
     * 缺了这条装配的表现是**静默的**：结班照旧成功、教师照旧挂着任教段与派生角色，
     * 没有任何地方报错。因此它必须在这里显式接线（本上下文的 Bean 不靠组件扫描，见类 KDoc）。
     */
    @Bean
    @ConditionalOnMissingBean
    fun staffingClazzClosedListener(
        truncator: ClazzClosedTeachingTruncator,
        idempotentConsumers: IdempotentConsumerFactory,
    ): StaffingClazzClosedListener = StaffingClazzClosedListener(
        truncator = truncator,
        idempotentConsumers = idempotentConsumers,
    )

    @Bean
    @ConditionalOnMissingBean
    fun staffingAdminEmployeeProvisioner(
        employees: EmployeeRepository,
        links: EmployeeAccountLinkRepository,
        sequences: EmployeeNumberSequencePort,
        structure: StructureQueryPort,
        ids: IdGenerator,
        roleProvisioning: TenantRoleProvisioningPort,
        accounts: AccountProvisioningPort,
        clock: Clock,
        outbox: OutboxRecorder,
    ): AdminEmployeeProvisioner = AdminEmployeeProvisioner(
        employees = employees,
        links = links,
        sequences = sequences,
        structure = structure,
        ids = ids,
        roleProvisioning = roleProvisioning,
        accounts = accounts,
        clock = clock,
        outbox = outbox,
    )

    @Bean
    @ConditionalOnMissingBean
    fun staffingTenantEventListener(
        provisioner: AdminEmployeeProvisioner,
        stepReporting: OnboardingStepReportingPort,
        idempotentConsumers: com.kmpc.platform.outbox.IdempotentConsumerFactory,
        transactions: com.kmpc.platform.outbox.TransactionBoundary,
        @Value("\${kmpc.persistence.database-isolation.enabled:false}") split: Boolean,
    ): StaffingTenantEventListener = StaffingTenantEventListener(
        provisioner = provisioner,
        stepReporting = stepReporting,
        idempotentConsumers = idempotentConsumers,
        transactions = transactions,
        isolatedDatabase = split,
    )

    @Bean
    @ConditionalOnProperty(prefix = "kmpc.persistence.database-isolation", name = ["enabled"], havingValue = "true")
    fun employeeLinkRevocationListener(
        employees: EmployeeRepository,
        links: EmployeeAccountLinkHandler,
        consumers: IdempotentConsumerFactory,
    ): EmployeeLinkRevocationListener = EmployeeLinkRevocationListener(employees, links, consumers)

    // ── 发件箱事件类型注册 ──────────────────────────────────────────────────

    /** 注册本上下文全部事件类型（类型名是落库格式，不可随类名重构漂移）。 */
    @Bean
    @ConditionalOnMissingBean(name = ["staffingOutboxEventTypeRegistrar"])
    fun staffingOutboxEventTypeRegistrar(): OutboxEventTypeRegistrar = OutboxEventTypeRegistrar { codec ->
        registerStaffingEventTypes(codec)
    }

    companion object {

        /** E1 员工建档。 */
        const val EMPLOYEE_ONBOARDED_TYPE = "staffing.employee.onboarded"

        /** E2 员工改档。 */
        const val EMPLOYEE_PROFILE_CHANGED_TYPE = "staffing.employee.profile-changed"

        /** E3 组织挂载变更（含调岗）。 */
        const val EMPLOYEE_ORG_ASSIGNED_TYPE = "staffing.employee.org-assigned"

        /** E4 员工角色变更。 */
        const val EMPLOYEE_ROLES_CHANGED_TYPE = "staffing.employee.roles-changed"

        /** E5 员工离职。 */
        const val EMPLOYEE_RESIGNED_TYPE = "staffing.employee.resigned"

        /** E6 员工-账号关联建立。 */
        const val EMPLOYEE_ACCOUNT_LINKED_TYPE = "staffing.employee-account.linked"

        /** E7 员工-账号关联注销。 */
        const val EMPLOYEE_ACCOUNT_LINK_REVOKED_TYPE = "staffing.employee-account.link-revoked"

        /** E8 任教分配（2026-09-22 新增）。 */
        const val TEACHING_ASSIGNED_TYPE = "staffing.teaching.assigned"

        /** E9 任教解除（2026-09-22 新增）。 */
        const val TEACHING_RELEASED_TYPE = "staffing.teaching.released"

        /** E10 员工彻底删除（2026-09-22 新增）。 */
        const val EMPLOYEE_DELETED_TYPE = "staffing.employee.deleted"

        /** 把本上下文全部事件类型注册进编解码器。 */
        fun registerStaffingEventTypes(codec: JacksonOutboxEventCodec): JacksonOutboxEventCodec = codec
            .register(EMPLOYEE_ONBOARDED_TYPE, EmployeeOnboardedEvt::class)
            .register(EMPLOYEE_PROFILE_CHANGED_TYPE, EmployeeProfileChangedEvt::class)
            .register(EMPLOYEE_ORG_ASSIGNED_TYPE, EmployeeOrgAssignedEvt::class)
            .register(EMPLOYEE_ROLES_CHANGED_TYPE, EmployeeRolesChangedEvt::class)
            .register(EMPLOYEE_RESIGNED_TYPE, EmployeeResignedEvt::class)
            .register(EMPLOYEE_ACCOUNT_LINKED_TYPE, EmployeeAccountLinkedEvt::class)
            .register(EMPLOYEE_ACCOUNT_LINK_REVOKED_TYPE, EmployeeAccountLinkRevokedEvt::class)
            .register(TEACHING_ASSIGNED_TYPE, TeachingAssignedEvt::class)
            .register(TEACHING_RELEASED_TYPE, TeachingReleasedEvt::class)
            .register(EMPLOYEE_DELETED_TYPE, EmployeeDeletedEvt::class)
    }

    // ── 资源声明 ────────────────────────────────────────────────────────────

    /**
     * 本上下文的 UI 资源声明（`ResourceCatalogPort`，消费方 = identity 的资源登记器）。
     *
     * identity 注入 `List<ResourceCatalogPort>` 收集全部上下文声明的资源树，
     * 因此这一条 Bean 是"staffing 的菜单与权限码出现在 `p_resource` 里"的唯一接线点——
     * 漏了它的表现是**菜单树里整支 staff 都不见了，且没有任何报错**。
     * 架构守卫 `ResourceWiringRulesTest` 用真实实现校验这条链（声明 ↔ `@PreAuthorize`）。
     */
    // ⚠️ 条件必须**按名字**判定，不能按类型。
    //
    // 每个上下文各声明一个 `ResourceCatalogPort`，而按类型的 `@ConditionalOnMissingBean`
    // 意味着**先被处理的那个自动装配赢，其余的全部被静默跳过**（实测：org-structure 排在
    // staffing 前面，于是 staffing 那一支根本没进容器，表现为"内置租户管理员的权限集里
    // 一条 staff 码都没有"，而启动日志里没有任何异常）。
    // 按名字判定只挡"有人显式提供了同名 Bean"这一种情况。
    @Bean(name = ["staffingResourceCatalog"])
    @ConditionalOnMissingBean(name = ["staffingResourceCatalog"])
    fun staffingResourceCatalog(): ResourceCatalogPort = StaffingResourceCatalog()
}
