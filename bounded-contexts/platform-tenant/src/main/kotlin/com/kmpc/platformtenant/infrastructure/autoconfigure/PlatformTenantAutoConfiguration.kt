package com.kmpc.platformtenant.infrastructure.autoconfigure

import com.kmpc.contracts.port.OnboardingStepReportingPort
import com.kmpc.contracts.port.TenantCampusCountPort
import com.kmpc.contracts.port.TenantViewPort
import com.kmpc.platform.domain.id.IdGenerator
import com.kmpc.platform.domain.id.SnowflakeIdGenerator
import com.kmpc.platform.outbox.OutboxEventTypeRegistrar
import com.kmpc.platform.outbox.OutboxRecorder
import com.kmpc.platform.persistence.database.DatabaseInstanceRegistry
import com.kmpc.platform.persistence.database.DatabaseIsolationProperties
import com.kmpc.platform.persistence.database.DatabaseMigrationService
import com.kmpc.platform.persistence.tenant.TenantTableRegistry
import org.slf4j.LoggerFactory
import org.springframework.boot.ApplicationRunner
import com.kmpc.platformtenant.application.OnboardingCommandHandler
import com.kmpc.platformtenant.application.PlatformMigrationService
import com.kmpc.platformtenant.application.TenantDatabaseDirectoryPort
import com.kmpc.platformtenant.application.TenantQueryService
import com.kmpc.platformtenant.domain.port.OnboardingCaseRepository
import com.kmpc.platformtenant.domain.port.OnboardingPolicyPort
import com.kmpc.platformtenant.domain.port.TenantIdSequencePort
import com.kmpc.platformtenant.domain.port.TenantRepository
import com.kmpc.platformtenant.domain.port.TenantSchemaPort
import com.kmpc.platformtenant.infrastructure.config.ConfiguredOnboardingPolicy
import com.kmpc.platformtenant.infrastructure.config.PlatformTenantProperties
import com.kmpc.platformtenant.infrastructure.persistence.OnboardingCaseJpaRepository
import com.kmpc.platformtenant.infrastructure.persistence.OnboardingCaseRepositoryAdapter
import com.kmpc.platformtenant.infrastructure.persistence.TenantJpaRepository
import com.kmpc.platformtenant.infrastructure.persistence.TenantRepositoryAdapter
import com.kmpc.platformtenant.infrastructure.port.OnboardingStepReporter
import com.kmpc.platformtenant.infrastructure.port.TenantViewPortAdapter
import com.kmpc.platformtenant.infrastructure.outbox.PlatformTenantEventTypeRegistrar
import com.kmpc.platformtenant.infrastructure.schema.DatabaseTenantRegistry
import com.kmpc.platformtenant.infrastructure.schema.DatabaseTenantSchemaPort
import com.kmpc.platformtenant.infrastructure.schema.TemplateCloneTenantSchemaPort
import com.kmpc.platformtenant.infrastructure.sequence.MySqlTenantIdSequence
import java.time.Clock
import javax.sql.DataSource
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.data.jpa.repository.config.EnableJpaRepositories
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.support.TransactionTemplate

/**
 * platform-tenant 的自动装配（Phase 0.7.2）。
 *
 * ## 为什么用自动装配而不是组件扫描
 *
 * 组合根（`app/kmp3-app`）的扫描路径是 `com.kmpc.kmp3`，**看不到** `com.kmpc.platformtenant.*`。
 * 若靠改扫描路径来接入，每加一个上下文都要改组合根，且"忘了加"的后果是
 * 运行期缺 Bean（而不是编译失败）。用 `AutoConfiguration.imports` 表达"这个模块提供什么"，
 * 依赖即生效，与 platform-persistence / platform-outbox 的既有做法一致。
 *
 * 所有 `@Bean` 都带 `@ConditionalOnMissingBean`：使用方（测试、组合根）可以按类型覆盖，
 * 例如把 `IdGenerator` 换成固定序列，或在端到端测试里换掉 `Clock`。
 */
@AutoConfiguration
@ConditionalOnClass(DataSource::class, JdbcTemplate::class)
@EnableConfigurationProperties(PlatformTenantProperties::class)
// Spring Data 的仓储接口默认只在**组合根的包**下扫描（本上下文在 com.kmpc.platformtenant 下，
// 而 app 的启动类在 com.kmpc.kmp3）。在这里显式声明扫描范围，让本模块"依赖即生效"，
// 不要求使用方改自己的扫描配置——忘了改的后果是运行期缺 Bean。
@EnableJpaRepositories(basePackages = ["com.kmpc.platformtenant.infrastructure.persistence"])
class PlatformTenantAutoConfiguration {

    /**
     * 聚合 id 生成器（雪花）。
     *
     * 租户 id 会被拼进分表名（`t_org_node_<tenantId>`），因此"是否已存在同名生成器"
     * 在这里按类型兜底：别的上下文若已声明 `IdGenerator`，本模块跟随使用而不是各生成各的
     * ——同一进程里两套 id 体系会让"id 属于谁"变得无法判断。
     */
    @Bean
    @ConditionalOnMissingBean
    fun tenantIdGenerator(properties: PlatformTenantProperties): IdGenerator =
        SnowflakeIdGenerator(nodeId = properties.nodeId)

    @Bean
    @ConditionalOnMissingBean
    fun platformTenantClock(): Clock = Clock.systemUTC()

    @Bean
    @ConditionalOnMissingBean
    fun tenantOnboardingPolicy(properties: PlatformTenantProperties): OnboardingPolicyPort =
        ConfiguredOnboardingPolicy(properties)

    @Bean
    @ConditionalOnMissingBean
    fun tenantIdSequence(
        jdbcTemplate: JdbcTemplate,
        properties: PlatformTenantProperties,
    ): TenantIdSequencePort = MySqlTenantIdSequence(jdbcTemplate, properties.sequence)

    /**
     * 分表创建端口。
     *
     * 依赖 `TenantTableRegistry`（platform-persistence 的自动装配提供）——
     * 表清单**必须**来自元模型，不允许在这里注入一份手工维护的表名列表：
     * 那正是 V1 P0-5 的成因（漏一张表 = 某租户的某张表永远不存在）。
     */
    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnProperty(prefix = "kmpc.persistence.database-isolation", name = ["enabled"], havingValue = "false", matchIfMissing = true)
    fun tenantSchemaPort(
        @Qualifier("platformDataSource") dataSource: DataSource,
        tenantTableRegistry: TenantTableRegistry,
    ): TenantSchemaPort = TemplateCloneTenantSchemaPort(dataSource, tenantTableRegistry)

    @Bean
    @ConditionalOnProperty(prefix = "kmpc.persistence.database-isolation", name = ["enabled"], havingValue = "true")
    fun databaseTenantRegistry(
        @Qualifier("platformDataSource") dataSource: DataSource,
        instances: DatabaseInstanceRegistry,
    ): DatabaseTenantRegistry = DatabaseTenantRegistry(JdbcTemplate(dataSource), instances)

    @Bean
    @ConditionalOnMissingBean(TenantSchemaPort::class)
    @ConditionalOnProperty(prefix = "kmpc.persistence.database-isolation", name = ["enabled"], havingValue = "true")
    fun databaseTenantSchemaPort(
        @Qualifier("tenantDataSource") tenantDataSource: DataSource,
        instances: DatabaseInstanceRegistry,
        tables: TenantTableRegistry,
        migrations: DatabaseMigrationService,
    ): TenantSchemaPort = DatabaseTenantSchemaPort(instances, tenantDataSource, tables, migrations)

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnProperty(prefix = "kmpc.persistence.database-isolation", name = ["enabled"], havingValue = "true")
    fun platformMigrationService(
        migrations: DatabaseMigrationService,
        directory: TenantDatabaseDirectoryPort,
    ): PlatformMigrationService = PlatformMigrationService(migrations, directory)

    /**
     * 启动时按需自动迁移全部存量租户库；单库失败仅记录告警日志，不阻塞应用启动与其他租户服务。
     * 当 `platform-schema` 覆盖启用（定向 IT 夹具）时自动跳过。
     */
    @Bean
    @ConditionalOnProperty(
        prefix = "kmpc.persistence.database-isolation",
        name = ["enabled", "auto-migrate-tenants-on-startup"],
        havingValue = "true",
    )
    fun tenantStartupMigrationRunner(
        properties: DatabaseIsolationProperties,
        registry: DatabaseTenantRegistry,
        migrations: DatabaseMigrationService,
    ): ApplicationRunner = ApplicationRunner {
        if (!properties.platformSchema.isNullOrBlank()) return@ApplicationRunner
        val log = LoggerFactory.getLogger(PlatformTenantAutoConfiguration::class.java)
        val targets = registry.findAllActiveLocations()
        if (targets.isEmpty()) {
            log.info("存量租户库启动自动迁移：无待处理租户")
            return@ApplicationRunner
        }
        val summary = migrations.migrateTenants(targets)
        log.info(
            "存量租户库启动自动迁移完成：total={} succeeded={} failed={}",
            summary.total,
            summary.succeeded,
            summary.failed,
        )
        summary.results.filterNot { it.success }.forEach { failed ->
            log.warn(
                "租户库迁移失败：tenantId={} instance={} db={} error={}",
                failed.tenantId,
                failed.instanceKey,
                failed.databaseName,
                failed.error,
            )
        }
    }

    @Bean
    @ConditionalOnMissingBean
    fun tenantRepository(tenantJpaRepository: TenantJpaRepository): TenantRepository =
        TenantRepositoryAdapter(tenantJpaRepository)

    @Bean
    @ConditionalOnMissingBean
    fun onboardingCaseRepository(
        onboardingCaseJpaRepository: OnboardingCaseJpaRepository,
    ): OnboardingCaseRepository = OnboardingCaseRepositoryAdapter(onboardingCaseJpaRepository)

    /** 对外契约端口：identity 的登录/进入工作空间据此判定租户是否可用。 */
    @Bean
    @ConditionalOnMissingBean
    fun tenantViewPort(tenantJpaRepository: TenantJpaRepository): TenantViewPort =
        TenantViewPortAdapter(tenantJpaRepository)

    /**
     * 发件箱事件类型登记（E1/E2/E3）。
     *
     * 缺了它的后果是**写侧快速失败**（不是静默丢事件）：`OutboxRecorder` 找不到类型名就抛异常，
     * 于是第一次入驻就会暴露，而不是等某个订阅方发现"从来没收到过 TenantRegisteredEvt"。
     */
    /**
     * 入驻步骤回报端口（供应方 = 本上下文；消费方 = org / staffing 的自初始化订阅方）。
     *
     * 它是"收齐即激活"的入口：订阅方做完初始化就回报，收齐必需步骤后租户自动激活。
     * 两个方法的事务传播不同（失败回报必须独立事务），理由见 `OnboardingStepReporter` 的 KDoc。
     */
    @Bean
    @ConditionalOnMissingBean
    fun onboardingStepReportingPort(
        cases: OnboardingCaseRepository,
        commands: OnboardingCommandHandler,
    ): OnboardingStepReportingPort = OnboardingStepReporter(cases = cases, commands = commands)

    @Bean
    fun platformTenantEventTypeRegistrar(): OutboxEventTypeRegistrar =
        PlatformTenantEventTypeRegistrar()

    // ── application 层 ────────────────────────────────────────────────────────
    //
    // 应用服务也由自动装配显式声明，而不是靠组件扫描：组合根的扫描路径是 `com.kmpc.kmp3`，
    // 与本上下文无关，靠扫描接入等于"用了哪个上下文取决于组合根的包名"。
    // 代价是这个类会长（每个 Bean 一行），换来的是"本上下文对外提供什么"在一处可审计。
    // 全部 Bean 带 @ConditionalOnMissingBean：使用方（测试、组合根）可以按类型覆盖。

    @Bean
    @ConditionalOnMissingBean
    fun onboardingCommandHandler(
        tenantRepository: TenantRepository,
        onboardingCaseRepository: OnboardingCaseRepository,
        tenantIdSequence: TenantIdSequencePort,
        tenantSchemaPort: TenantSchemaPort,
        onboardingPolicy: OnboardingPolicyPort,
        outboxRecorder: OutboxRecorder,
        tenantIdGenerator: IdGenerator,
        clock: Clock,
        transactionTemplate: TransactionTemplate,
    ): OnboardingCommandHandler = OnboardingCommandHandler(
        tenants = tenantRepository,
        cases = onboardingCaseRepository,
        tenantIdSequence = tenantIdSequence,
        tenantSchema = tenantSchemaPort,
        onboardingPolicy = onboardingPolicy,
        outboxRecorder = outboxRecorder,
        idGenerator = tenantIdGenerator,
        clock = clock,
        transactionTemplate = transactionTemplate,
    )

    /**
     * 租户清单/详情查询服务。
     *
     * `TenantCampusCountPort` 由 **org-structure** 供应（租户分表不在本上下文里）：
     * 缺它时这里会直接启动失败，而不是让"分校区数"静默变成 0——平台清单上
     * "所有租户都 0 个校区"看起来像个正常数据，比启动失败更难被发现。
     */
    @Bean
    @ConditionalOnMissingBean
    fun tenantQueryService(
        tenantRepository: TenantRepository,
        onboardingCaseRepository: OnboardingCaseRepository,
        tenantCampusCountPort: TenantCampusCountPort,
    ): TenantQueryService = TenantQueryService(
        tenantRepository,
        onboardingCaseRepository,
        tenantCampusCountPort,
    )
}
