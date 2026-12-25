package com.kmpc.orgstructure.infrastructure.autoconfigure

import com.kmpc.orgstructure.infrastructure.persistence.TenantNationalCalendarProjection
import com.kmpc.platform.persistence.database.TenantDatabaseLocationResolver
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.ObjectMapper
import org.springframework.beans.factory.annotation.Qualifier
import com.kmpc.contracts.port.BillingTerm
import com.kmpc.contracts.port.BillingTermQueryPort
import com.kmpc.contracts.port.StaffDirectoryPort
import com.kmpc.orgstructure.application.command.CampusCalendarChangeService
import com.kmpc.orgstructure.application.query.CampusCalendarAccess
import com.kmpc.orgstructure.application.query.CampusCalendarFacts
import com.kmpc.orgstructure.application.query.CampusCalendarQueryService
import com.kmpc.orgstructure.domain.calendar.v2.CampusCalendarOrganization
import com.kmpc.orgstructure.domain.calendar.v2.CampusCalendarStore
import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarPublicReader
import com.kmpc.orgstructure.domain.port.CalendarMutationLock
import com.kmpc.orgstructure.infrastructure.persistence.CalendarSourceGuard
import com.kmpc.orgstructure.infrastructure.persistence.JpaCampusCalendarOrganization
import com.kmpc.orgstructure.infrastructure.persistence.JpaCampusCalendars
import com.kmpc.orgstructure.infrastructure.persistence.JpaNationalCalendarPublicReader
import org.springframework.beans.factory.ObjectProvider
import com.kmpc.contracts.port.CampusTimeZoneQueryPort
import com.kmpc.contracts.port.ClazzQueryPort
import com.kmpc.contracts.port.ResourceCatalogPort
import com.kmpc.contracts.port.CalendarQueryPort
import com.kmpc.contracts.port.EnrollmentPort
import com.kmpc.contracts.port.StaffingValidationPort
import com.kmpc.contracts.port.StructureQueryPort
import com.kmpc.contracts.port.TenantCampusCountPort
import com.kmpc.orgstructure.application.clazz.ClazzCommandHandler
import com.kmpc.orgstructure.application.clazz.ClazzReadPort
import com.kmpc.orgstructure.application.command.CalendarCommandHandler
import com.kmpc.orgstructure.application.command.NationalCalendarPublicationService
import com.kmpc.orgstructure.application.command.NationalCalendarYearService
import com.kmpc.orgstructure.application.command.OrgNodeCommandHandler
import com.kmpc.orgstructure.application.onboarding.HeadquartersProvisioner
import com.kmpc.orgstructure.application.query.CalendarQueryService
import com.kmpc.orgstructure.application.query.NationalCalendarAuditService
import com.kmpc.orgstructure.application.query.CampusConfigQueryService
import com.kmpc.orgstructure.application.query.CampusQueryService
import com.kmpc.orgstructure.application.query.OrgNodeQueryService
import com.kmpc.orgstructure.application.query.StructureQueryService
import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarYearPort
import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarPublicationPort
import com.kmpc.orgstructure.domain.clazz.CampusQueryPort
import com.kmpc.orgstructure.domain.clazz.ClazzIdGenerator
import com.kmpc.orgstructure.domain.clazz.ClazzRepository
import com.kmpc.orgstructure.domain.clazz.ClazzRuleQueryPort
import com.kmpc.orgstructure.domain.clazz.ClazzTermQueryPort
import com.kmpc.orgstructure.domain.clazz.AcademicTermRepository
import com.kmpc.orgstructure.domain.clazz.AcademicTermRuleQueryPort
import com.kmpc.orgstructure.domain.clazz.AcademicTermIdGenerator
import com.kmpc.orgstructure.application.clazz.AcademicTermCommandHandler
import com.kmpc.orgstructure.application.clazz.ClazzCommandIdempotencyStore
import com.kmpc.orgstructure.application.clazz.AcademicTermQueryPort
import com.kmpc.orgstructure.infrastructure.persistence.JpaAcademicTermQueryService
import com.kmpc.orgstructure.domain.port.BusinessClock
import com.kmpc.orgstructure.domain.port.CalendarDayStore
import com.kmpc.orgstructure.domain.orgnode.CampusClazzExistencePort
import com.kmpc.orgstructure.domain.orgnode.CampusConfigReader
import com.kmpc.orgstructure.domain.orgnode.CampusListReader
import com.kmpc.orgstructure.domain.orgnode.OrgNodeListReader
import com.kmpc.orgstructure.domain.orgnode.OrgNodeNumbering
import com.kmpc.orgstructure.domain.port.OrgNodeReader
import com.kmpc.orgstructure.domain.port.OrgNodeRepository
import com.kmpc.orgstructure.domain.port.OrgNumberSequencePort
import com.kmpc.orgstructure.domain.port.TenantIdProvider
import com.kmpc.orgstructure.infrastructure.ohs.ConfiguredCampusTimeZoneQueryAdapter
import com.kmpc.orgstructure.infrastructure.ohs.JdbcTenantCampusCountAdapter
import com.kmpc.orgstructure.infrastructure.ohs.OhsCalendarQueryAdapter
import com.kmpc.orgstructure.infrastructure.ohs.OhsClazzQueryAdapter
import com.kmpc.orgstructure.infrastructure.ohs.OhsStructureQueryAdapter
import com.kmpc.orgstructure.infrastructure.resource.OrgResourceCatalog
import com.kmpc.orgstructure.infrastructure.persistence.JpaCalendarDayStore
import com.kmpc.orgstructure.infrastructure.persistence.JdbcCampusClazzExistencePort
import com.kmpc.orgstructure.infrastructure.persistence.JpaCampusConfigReader
import com.kmpc.orgstructure.infrastructure.persistence.JpaCampusListReader
import com.kmpc.orgstructure.infrastructure.persistence.JpaCampusQueryService
import com.kmpc.orgstructure.infrastructure.persistence.JpaClazzQueryService
import com.kmpc.orgstructure.infrastructure.persistence.JpaClazzRepository
import com.kmpc.orgstructure.infrastructure.persistence.JpaClazzRuleQueryService
import com.kmpc.orgstructure.infrastructure.persistence.JpaClazzTermQueryService
import com.kmpc.orgstructure.infrastructure.persistence.JpaNationalCalendarYears
import com.kmpc.orgstructure.infrastructure.persistence.JpaNationalCalendarPublications
import com.kmpc.orgstructure.infrastructure.persistence.JpaNationalCalendarAuditQuery
import com.kmpc.orgstructure.infrastructure.persistence.JpaOrgNodeListReader
import com.kmpc.orgstructure.infrastructure.persistence.JpaOrgNodeReader
import com.kmpc.orgstructure.infrastructure.persistence.JpaOrgNodeRepository
import com.kmpc.orgstructure.infrastructure.persistence.JpaAcademicTermRepository
import com.kmpc.orgstructure.infrastructure.persistence.JpaAcademicTermRuleQueryService
import com.kmpc.orgstructure.infrastructure.persistence.JpaClazzCommandIdempotencyStore
import com.kmpc.orgstructure.infrastructure.supplier.OrgStructureSupplierSwitch
import com.kmpc.orgstructure.infrastructure.supplier.PermissiveEnrollmentPort
import com.kmpc.orgstructure.infrastructure.supplier.PermissiveStaffingValidationPort
import com.kmpc.orgstructure.infrastructure.sequence.MySqlOrgNumberSequence
import com.kmpc.platform.domain.id.IdGenerator
import com.kmpc.platform.domain.id.SnowflakeIdGenerator
import com.kmpc.platform.outbox.OutboxEventCodec
import com.kmpc.platform.outbox.OutboxRecorder
import com.kmpc.platform.persistence.tenant.TenantContext
import jakarta.persistence.EntityManager
import org.springframework.beans.factory.config.BeanFactoryPostProcessor
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Lazy
import org.springframework.jdbc.core.JdbcTemplate
import java.time.Clock
import java.time.Duration
import java.time.LocalDate
import java.time.ZoneId

/*
 * org-structure 的 Spring Boot 自动装配。
 *
 * 为什么用自动装配而不是 `@ComponentScan`：业务上下文与组合根只要依赖本模块即可获得全部能力，
 * 不需要在自己包扫描路径下声明任何实现类，也不需要记住"必须扫到 com.kmpc.orgstructure"——
 * 漏扫的失效模式是"应用起来了但功能是空的"，属于最难查的一类。
 * 这与 `platform-persistence` / `platform-outbox` 的既有写法一致。
 *
 * **装配的写法约束**：全部用 `@Bean` 显式声明，不给业务类加 `@Service`/`@Component`。
 * 理由是可见性守卫需要在**实例化之前**知道"有哪些 Bean 定义"，显式声明让这份清单可枚举、可审阅；
 * 顺带也避免"某个类被自动扫到两次"这类只有特定组合根才会出现的问题。
 */

/** org-structure 的配置项（前缀 `kmpc.org`）。 */
@ConfigurationProperties("kmpc.org")
class OrgStructureProperties {

    /**
     * 雪花 id 的节点号（多实例部署必须各不相同，否则同一毫秒内可能撞号）。
     *
     * 用 `kmpc.org.*` 前缀而不是复用别的上下文的配置：各上下文各自提供
     * `IdGenerator` Bean（`@ConditionalOnMissingBean` 兜底，重复定义不冲突），
     * 但用独立前缀才能在部署时按上下文分别设置节点号。
     */
    var nodeId: Long = DEFAULT_NODE_ID

    /** 校区编号到业务时区名的部署配置，缺省沿用现有业务时区。 */
    var campusTimeZones: Map<Long, String> = emptyMap()

    private companion object {
        /** 单实例开发的默认节点号；与 `SnowflakeIdGenerator` 的默认值保持一致。 */
        const val DEFAULT_NODE_ID = 1L
    }
}

/** 基座 Bean：租户/时钟适配器、仓储适配器、应用服务、命令处理器、两个 OHS 实现。 */
@AutoConfiguration
@ConditionalOnClass(TenantContext::class)
@EnableConfigurationProperties(OrgStructureProperties::class)
class OrgStructureAutoConfiguration {

    @Bean
    fun nationalCalendarYearPort(@Qualifier("platformEntityManager") entityManager: EntityManager, ids: IdGenerator): NationalCalendarYearPort =
        JpaNationalCalendarYears(entityManager, ids)

    @Bean
    fun nationalCalendarYearService(
        years: NationalCalendarYearPort,
        clock: Clock,
        codec: OutboxEventCodec,
    ): NationalCalendarYearService = NationalCalendarYearService(years, clock, codec)

    @Bean
    fun nationalCalendarPublicationPort(@Qualifier("platformEntityManager") entityManager: EntityManager, ids: IdGenerator): NationalCalendarPublicationPort =
        JpaNationalCalendarPublications(entityManager, ids)

    @Bean
    fun nationalCalendarAuditService(@Qualifier("platformEntityManager") entityManager: EntityManager): NationalCalendarAuditService =
        NationalCalendarAuditService(JpaNationalCalendarAuditQuery(entityManager))

    @Bean
    fun nationalCalendarPublicationService(
        years: NationalCalendarYearPort,
        @Qualifier("nationalCalendarPublicReader") publicReader: NationalCalendarPublicReader,
        publications: NationalCalendarPublicationPort,
        outbox: OutboxRecorder,
        clock: Clock,
        codec: OutboxEventCodec,
        @Value("\${kmp.calendar.national-publication.preview-ttl:PT5M}") previewLifetime: Duration,
    ): NationalCalendarPublicationService =
        NationalCalendarPublicationService(years, publicReader, publications, outbox, clock, codec, previewLifetime)

    @Bean
    fun nationalCalendarPublicReader(@Qualifier("platformEntityManager") entityManager: EntityManager): JpaNationalCalendarPublicReader =
        JpaNationalCalendarPublicReader(entityManager)

    @Bean
    @ConditionalOnProperty(prefix = "kmpc.persistence.database-isolation", name = ["enabled"], havingValue = "true")
    fun tenantNationalCalendarProjection(
        national: JpaNationalCalendarPublicReader,
        @Qualifier("tenantJdbcTemplate") jdbc: JdbcTemplate,
        @Qualifier("tenantTransactionManager") transactions: PlatformTransactionManager,
        guard: ObjectProvider<CalendarMutationLock>,
        json: ObjectMapper,
    ): TenantNationalCalendarProjection =
        TenantNationalCalendarProjection(national, jdbc, TransactionTemplate(transactions), guard::getObject, json)

    @Bean
    fun campusCalendarStore(@Qualifier("tenantEntityManager") entityManager: EntityManager, ids: IdGenerator): CampusCalendarStore =
        JpaCampusCalendars(entityManager, ids)

    @Bean
    fun campusCalendarOrganization(@Qualifier("tenantEntityManager") entityManager: EntityManager): CampusCalendarOrganization =
        JpaCampusCalendarOrganization(entityManager)

    @Bean
    fun campusCalendarFacts(
        store: CampusCalendarStore,
        @Qualifier("nationalCalendarPublicReader") national: NationalCalendarPublicReader,
        projection: ObjectProvider<TenantNationalCalendarProjection>,
    ): CampusCalendarFacts = CampusCalendarFacts(store, projection.ifAvailable ?: national)

    @Bean
    fun campusCalendarAccess(
        directory: ObjectProvider<StaffDirectoryPort>,
        tenants: TenantIdProvider,
        organization: CampusCalendarOrganization,
    ): CampusCalendarAccess = CampusCalendarAccess(directory.ifAvailable, tenants, organization)

    @Bean
    fun campusCalendarQueries(
        access: CampusCalendarAccess,
        organization: CampusCalendarOrganization,
        store: CampusCalendarStore,
        facts: CampusCalendarFacts,
        @Qualifier("nationalCalendarPublicReader") national: NationalCalendarPublicReader,
        @Qualifier("tenantTransactionManager") transactionManager: PlatformTransactionManager,
    ): CampusCalendarQueryService {
        val transactions = TransactionTemplate(transactionManager).apply { isReadOnly = true }
        return CampusCalendarQueryService(access, organization, store, facts, national, transactions)
    }

    @Bean
    fun campusCalendarChanges(
        access: CampusCalendarAccess,
        organization: CampusCalendarOrganization,
        store: CampusCalendarStore,
        facts: CampusCalendarFacts,
        @Qualifier("nationalCalendarPublicReader") national: NationalCalendarPublicReader,
        calendarLock: CalendarMutationLock,
        projection: ObjectProvider<TenantNationalCalendarProjection>,
        @Qualifier("tenantTransactionManager") transactionManager: PlatformTransactionManager,
        outbox: OutboxRecorder,
        codec: OutboxEventCodec,
        ids: IdGenerator,
        clock: Clock,
        @Value("\${kmp.calendar.v2.preview-ttl:PT10M}") previewTtl: Duration,
    ): CampusCalendarChangeService {
        val localProjection = projection.ifAvailable
        val transactions = TransactionTemplate(transactionManager).apply {
            isolationLevel = TransactionDefinition.ISOLATION_READ_COMMITTED
        }
        return CampusCalendarChangeService(
            access, organization, store, facts, localProjection ?: national, calendarLock, outbox, codec, ids, clock,
            previewTtl, transactions, { localProjection?.prepareYears(it) },
        )
    }

    @Bean
    fun calendarSourceGuard(
        @Qualifier("tenantEntityManager") entityManager: EntityManager,
        facts: CampusCalendarFacts,
        @Qualifier("nationalCalendarPublicReader") national: NationalCalendarPublicReader,
        projection: ObjectProvider<TenantNationalCalendarProjection>,
        @Value("\${kmp.calendar.v2.enabled:false}") v2Enabled: Boolean,
    ): CalendarSourceGuard {
        val localProjection = projection.ifAvailable
        return CalendarSourceGuard(entityManager, facts.takeIf { v2Enabled }, localProjection ?: national, localProjection)
    }

    @Bean
    fun attendanceClazzQueryPort(
        @Qualifier("tenantEntityManager") entityManager: EntityManager,
        campuses: com.kmpc.orgstructure.domain.clazz.CampusQueryPort,
        clazzes: ClazzQueryPort,
    ): com.kmpc.contracts.port.AttendanceClazzQueryPort =
        com.kmpc.orgstructure.infrastructure.ohs.AttendanceClazzQueryAdapter(entityManager, campuses, clazzes)

    // ── 领域端口适配器 ────────────────────────────────────────────────────────

    /**
     * 聚合 id 生成器（雪花 id）。
     *
     * 蓝图 R8 与 ADR-0005 第 11 条都要求"主键一律显式赋值、不用 IDENTITY"，
     * 且雪花 id 是纯十进制、能安全进表名（租户 id 会变成 `t_org_node_<tenantId>` 的后缀）。
     */
    /**
     * 系统时钟（UTC）。
     *
     * **本模块自己提供一个 `Clock`，不依赖 `spring-boot-starter-actuator`**：
     * actuator 里有 `ClockAutoConfiguration`，但它是运维依赖，业务模块不该把它当成
     * "能拿到时间"的前提（依赖一旦被移除，应用会在启动期报 `No qualifying bean of type
     * java.time.Clock`——一个完全看不出因果的失败）。`@ConditionalOnMissingBean` 保证
     * 组合根若已提供（含 actuator 的场景）就用它的，不会出现两个时钟。
     *
     * 为什么注入 `Clock` 而不是到处 `Instant.now()`：事件时间与乐观锁时间的可测性，
     * 以及"时区从哪来"这件事只有一个出处（业务日在 `orgBusinessClock` 里按 Asia/Shanghai 算）。
     */
    @Bean
    @ConditionalOnMissingBean(Clock::class)
    fun orgClock(): Clock = Clock.systemUTC()

    @Bean
    @ConditionalOnMissingBean(IdGenerator::class)
    fun orgIdGenerator(properties: OrgStructureProperties): IdGenerator =
        SnowflakeIdGenerator(nodeId = properties.nodeId)

    /**
     * 当前租户适配器。
     *
     * 领域层的 `TenantIdProvider` 端口由平台 `TenantContext`（ThreadLocal）实现。
     * 这 1 行就是"领域包不认识 Spring/persistence"的代价，收益是领域层能脱离框架单测（ArchUnit 守着）。
     */
    @Bean
    @ConditionalOnMissingBean(TenantIdProvider::class)
    fun orgTenantIdProvider(): TenantIdProvider = TenantIdProvider { TenantContext.require() }

    /**
     * 业务时钟：**固定业务时区**（Asia/Shanghai），不跟随 JVM 默认时区。
     *
     * 跟随 JVM 时区会让"今天"在开发机（CST）与容器（UTC）上差 8 小时，
     * 表现是"结班日期差一天"这种只在特定时段出现的诡异缺陷。
     */
    @Bean
    @ConditionalOnMissingBean(BusinessClock::class)
    fun orgBusinessClock(clock: Clock): BusinessClock =
        BusinessClock { LocalDate.now(clock.withZone(BUSINESS_ZONE)) }

    /**
     * 组织编号发放（单位序号 / 下级序号）。
     *
     * 依赖 `p_seq_counter`（平台表，由 platform-tenant 的模版脚本建）：
     * 序号必须原子发放，否则并发建校区/部门会重号，而重号的表现是主键冲突或
     * （更糟）两个组织单元拿到同一个 id 后被当成同一个东西。
     */
    @Bean
    @ConditionalOnMissingBean(OrgNumberSequencePort::class)
    fun orgNumberSequence(
        @Qualifier("tenantJdbcTemplate") jdbcTemplate: JdbcTemplate,
        @Value("\${kmpc.persistence.database-isolation.enabled:false}") databaseIsolation: Boolean,
    ): OrgNumberSequencePort = MySqlOrgNumberSequence(jdbcTemplate, databaseIsolation)

    @Bean
    @ConditionalOnMissingBean(OrgNodeRepository::class)
    fun orgNodeRepository(@Qualifier("tenantEntityManager") entityManager: EntityManager, clock: Clock): OrgNodeRepository =
        JpaOrgNodeRepository(entityManager, clock)

    @Bean
    @ConditionalOnMissingBean(OrgNodeReader::class)
    fun orgNodeReader(@Qualifier("tenantEntityManager") entityManager: EntityManager): OrgNodeReader = JpaOrgNodeReader(entityManager)

    /**
     * 校区列表读端口（RM2 / T5）。
     *
     * 条件按**类型**判定：本上下文只有这一个实现，与相邻端口（`OrgNodeReader`）一致。
     */
    @Bean
    @ConditionalOnMissingBean(CampusListReader::class)
    fun campusListReader(@Qualifier("tenantEntityManager") entityManager: EntityManager): CampusListReader = JpaCampusListReader(entityManager)

    /**
     * 组织节点枚举读端口（RM5 / T17 `GET /api/org/nodes`）。
     *
     * 条件按**类型**判定：本上下文只有这一个实现，与相邻端口（`CampusListReader`）一致。
     */
    @Bean
    @ConditionalOnMissingBean(OrgNodeListReader::class)
    fun orgNodeListReader(@Qualifier("tenantEntityManager") entityManager: EntityManager): OrgNodeListReader =
        JpaOrgNodeListReader(entityManager)

    /** T15 校区配置读端口；实体 JSON 到稀疏原生值映射的转换在适配器内完成。 */
    @Bean
    @ConditionalOnMissingBean(CampusConfigReader::class)
    fun campusConfigReader(@Qualifier("tenantEntityManager") entityManager: EntityManager): CampusConfigReader =
        JpaCampusConfigReader(entityManager)

    /**
     * "该校区是否已有班级"端口（T13 学段冻结守卫）。
     *
     * 这是**唯一**回答这个问题的实现，且刻意不依赖班级模型（一条打在 `t_clazz` 上的原生 count，
     * 理由见 `JdbcCampusClazzExistencePort` 的 KDoc）：班级侧 v2 → v4 重构不动它。
     */
    @Bean
    @ConditionalOnMissingBean(CampusClazzExistencePort::class)
    fun campusClazzExistencePort(@Qualifier("tenantEntityManager") entityManager: EntityManager): CampusClazzExistencePort =
        JdbcCampusClazzExistencePort(entityManager)

    @Bean
    @ConditionalOnMissingBean(CalendarDayStore::class)
    fun calendarDayStore(
        @Qualifier("tenantEntityManager") entityManager: EntityManager,
        idGenerator: IdGenerator,
        clock: Clock,
    ): CalendarDayStore = JpaCalendarDayStore(entityManager, clock, idGenerator)

    @Bean
    @ConditionalOnMissingBean(AcademicTermRepository::class)
    fun academicTermRepository(@Qualifier("tenantEntityManager") entityManager: EntityManager): AcademicTermRepository =
        JpaAcademicTermRepository(entityManager)

    @Bean
    @ConditionalOnMissingBean(AcademicTermIdGenerator::class)
    fun academicTermIdGenerator(idGenerator: IdGenerator): AcademicTermIdGenerator =
        object : AcademicTermIdGenerator {
            override fun nextAcademicTermId(): Long = idGenerator.nextId()
        }

    @Bean
    @ConditionalOnMissingBean(AcademicTermRuleQueryPort::class)
    fun academicTermRuleQueryPort(@Qualifier("tenantEntityManager") entityManager: EntityManager): AcademicTermRuleQueryPort =
        JpaAcademicTermRuleQueryService(entityManager)

    /**
     * 学期查询端口（T1/T2 直读）。
     *
     * P2-3d 去掉了这里的 `ObjectProvider<ClazzTeachingReadPort>` 兜底匿名实现：它只服务于
     * `JpaAcademicTermQueryService` 的 `teachingReadPort` 参数，而该参数在 group/period 读侧
     * 删除后已成**死注入**（V4 的班主任/任教由 staffing 的任教段表达，学期读侧不取任教数据）。
     * ⚠️ **2026-10-05 收尾**：`ClazzTeachingReadPort` 本身随后也被删除（它是孤儿：全仓 0 个调用点，
     * 且形状不可能被今天的写模型满足），因此这里不再有"由 staffing 实现的另一个端口"这回事；
     * 班级维度的任教读侧改由 staffing 自己的端点承载（`GET /api/staffing/clazzes/{clazzId}/teachings`）。
     */
    @Bean
    @ConditionalOnMissingBean(AcademicTermQueryPort::class)
    fun academicTermQueryPort(
        @Qualifier("tenantEntityManager") entityManager: EntityManager,
        businessClock: BusinessClock,
    ): AcademicTermQueryPort = JpaAcademicTermQueryService(entityManager, businessClock)

    // ── 应用服务 ──────────────────────────────────────────────────────────────

    @Bean
    @ConditionalOnMissingBean
    fun structureQueryService(orgNodes: OrgNodeReader): StructureQueryService =
        StructureQueryService(orgNodes)

    @Bean
    @ConditionalOnMissingBean
    fun calendarQueryService(
        store: CalendarDayStore,
        facts: CampusCalendarFacts,
        @Value("\${kmp.calendar.v2.enabled:false}") v2Enabled: Boolean,
    ): CalendarQueryService = CalendarQueryService(store, facts.takeIf { v2Enabled })

    /** 校区查询服务（T5）：前端校区下拉与年级域的唯一数据源。 */
    @Bean
    @ConditionalOnMissingBean
    fun campusQueryService(campuses: CampusListReader): CampusQueryService =
        CampusQueryService(campuses)

    /** 组织节点枚举查询服务（T17 / UC-Q2）：前端组织选择器（单位下拉 + 部门多选）的唯一数据源。 */
    @Bean
    @ConditionalOnMissingBean
    fun orgNodeQueryService(nodes: OrgNodeListReader): OrgNodeQueryService =
        OrgNodeQueryService(nodes)

    /** 校区扩展配置查询服务（T14 注册表 + T15 回读）。 */
    @Bean
    @ConditionalOnMissingBean
    fun campusConfigQueryService(configs: CampusConfigReader): CampusConfigQueryService =
        CampusConfigQueryService(configs)

    // ── 班级 v4（单层班级模型）：端口实现与读写服务 ────────────────────────────

    /**
     * 班级编号发放（OC5）。
     *
     * **编号沿用分层十进制**：`clazzId = 校区 id × 100000 + 下级序号(5)`，序号取自
     * `OrgNumberSequencePort.nextSubSequence(tenantId, campusId)`——与部门**共用**同一校区的
     * 下级序号空间（同一校区里部门拿 `00001`、班级拿 `00002`）。两条理由见 `ClazzIdGenerator`
     * 的 KDoc：① V4 占用 v2 的 `t_clazz` 与 `/api/org/clazzes`，v2 就是这套 17 位编号，
     * 换号会让同一个班级在历史数据里有两个 id；② "编号一眼看出归属"是**用户可见性质**。
     *
     * 回归断言在 `EndToEndSmokeIT`（`clazzId == campusId × 100000 + 2`）：谁改发号机制，那条会红。
     */
    @Bean
    @ConditionalOnMissingBean(ClazzIdGenerator::class)
    fun clazzIdGenerator(sequences: OrgNumberSequencePort): ClazzIdGenerator =
        ClazzIdGenerator { tenantId, campusId ->
            OrgNodeNumbering.subUnitId(campusId, sequences.nextSubSequence(tenantId, campusId))
        }

    @Bean
    @ConditionalOnMissingBean(ClazzRepository::class)
    fun clazzRepository(@Qualifier("tenantEntityManager") entityManager: EntityManager): ClazzRepository = JpaClazzRepository(entityManager)

    /** 班级域内的学期读端口（派生与 `resolvedTermId` 降级的数据源）。 */
    @Bean
    @ConditionalOnMissingBean(ClazzTermQueryPort::class)
    fun clazzTermQueryPort(@Qualifier("tenantEntityManager") entityManager: EntityManager): ClazzTermQueryPort =
        JpaClazzTermQueryService(entityManager)

    /** 校区读端口：存在性 + 学段（存量校区未设学段时 `null` 原样返回，不用哨兵填充）。 */
    @Bean
    @ConditionalOnMissingBean(CampusQueryPort::class)
    fun campusQueryPort(@Qualifier("tenantEntityManager") entityManager: EntityManager): CampusQueryPort = JpaCampusQueryService(entityManager)

    /** 启动时解析配置，避免错误的时区在查询或定时任务内延迟暴露。 */
    @Bean
    @Lazy(false)
    @ConditionalOnMissingBean(CampusTimeZoneQueryPort::class)
    fun campusTimeZoneQueryPort(campuses: CampusQueryPort, properties: OrgStructureProperties): CampusTimeZoneQueryPort =
        ConfiguredCampusTimeZoneQueryAdapter(campuses, properties.campusTimeZones, BUSINESS_ZONE)

    /**
     * 班级跨聚合规则查询（展示名查重 / 结班守卫 / 学段冻结）。
     *
     * `hasActiveMembers` 委派给 `EnrollmentPort`（README §8.3：域内门面只做委派，
     * org 不得直接依赖 enrollment）——P3 之前注入的是恒返回 0 的宽松实现 ⇒ 保守地"无人"。
     */
    @Bean
    @ConditionalOnMissingBean(ClazzRuleQueryPort::class)
    fun clazzRuleQueryPort(
        @Qualifier("tenantEntityManager") entityManager: EntityManager,
        terms: ClazzTermQueryPort,
        campuses: CampusQueryPort,
        enrollment: EnrollmentPort,
    ): ClazzRuleQueryPort = JpaClazzRuleQueryService(entityManager, terms, campuses, enrollment)

    /** 班级读模型（RM3）查询服务：派生字段就地在读路径拼装，不落库、不查第二次。 */
    @Bean
    @ConditionalOnMissingBean(ClazzReadPort::class)
    fun clazzReadPort(
        @Qualifier("tenantEntityManager") entityManager: EntityManager,
        terms: ClazzTermQueryPort,
        campuses: CampusQueryPort,
        businessClock: BusinessClock,
    ): ClazzReadPort = JpaClazzQueryService(entityManager, terms, campuses, businessClock)

    // ── 命令处理器（统一事务模板 + 同事务写发件箱）────────────────────────────

    @Bean
    @ConditionalOnMissingBean
    fun orgNodeCommandHandler(
        repository: OrgNodeRepository,
        tenantIds: TenantIdProvider,
        sequences: OrgNumberSequencePort,
        clock: Clock,
        campusClazzes: CampusClazzExistencePort,
        outbox: OutboxRecorder,
    ): OrgNodeCommandHandler =
        OrgNodeCommandHandler(repository, tenantIds, sequences, clock, campusClazzes, outbox)

    @Bean
    @ConditionalOnMissingBean
    fun clazzCommandIdempotencyStore(
        @Qualifier("tenantEntityManager") entityManager: EntityManager,
    ): ClazzCommandIdempotencyStore = JpaClazzCommandIdempotencyStore(entityManager)

    @Bean
    @ConditionalOnMissingBean
    fun academicTermCommandHandler(
        terms: AcademicTermRepository,
        rules: AcademicTermRuleQueryPort,
        ids: AcademicTermIdGenerator,
        outbox: OutboxRecorder,
        idempotency: ClazzCommandIdempotencyStore,
    ): AcademicTermCommandHandler = AcademicTermCommandHandler(terms, rules, ids, outbox, idempotency)

    /**
     * 班级命令处理器（OC5~OC8，V4 单层班级模型）。
     *
     * 幂等复用同一张表（`t_clazz_command`）与同一套 store：全班次只有一个 commandId 语义，
     * 两族（学期 / 班级）共用同一个 `ClazzCommandIdempotencyStore` 实例
     * （P2-3d 去版本化只做了机械重命名：名字里的 `V3` 已随 C20 去掉，行为一字未改）。
     */
    @Bean
    @ConditionalOnMissingBean
    fun clazzCommandHandler(
        clazzes: ClazzRepository,
        terms: ClazzTermQueryPort,
        rules: ClazzRuleQueryPort,
        campuses: CampusQueryPort,
        ids: ClazzIdGenerator,
        outbox: OutboxRecorder,
        idempotency: ClazzCommandIdempotencyStore,
    ): ClazzCommandHandler = ClazzCommandHandler(clazzes, terms, rules, campuses, ids, outbox, idempotency)

    @Bean
    @ConditionalOnMissingBean
    fun calendarCommandHandler(
        store: CalendarDayStore,
        orgNodes: OrgNodeReader,
        tenantIds: TenantIdProvider,
        clock: Clock,
        outbox: OutboxRecorder,
        sourceLock: CalendarMutationLock,
        @Value("\${kmp.calendar.v2.enabled:false}") v2Enabled: Boolean,
    ): CalendarCommandHandler = CalendarCommandHandler(store, orgNodes, tenantIds, clock, outbox, sourceLock, v2Enabled)

    /**
     * 总部初始化（订阅路径的应用服务）。
     *
     * 它**不发事件**（蓝图：总部无业务命令面，采用直接落投影），但装配签名与其他处理器一致。
     */
    @Bean
    @ConditionalOnMissingBean
    fun headquartersProvisioner(
        repository: OrgNodeRepository,
        clock: Clock,
        outbox: OutboxRecorder,
    ): HeadquartersProvisioner = HeadquartersProvisioner(repository, clock, outbox)

    // ── 对外 OHS：本阶段交付的**真实实现**（替换 Phase 2 attendance 的 mock）─────

    @Bean
    @ConditionalOnMissingBean(StructureQueryPort::class)
    fun structureQueryPort(queries: StructureQueryService): StructureQueryPort =
        OhsStructureQueryAdapter(queries)

    @Bean
    @ConditionalOnMissingBean(CalendarQueryPort::class)
    fun calendarQueryPort(queries: CalendarQueryService): CalendarQueryPort =
        OhsCalendarQueryAdapter(queries)

    /**
     * `ClazzQueryPort` 的真实实现（V4 单层班级；staffing/enrollment/attendance 消费）。
     *
     * 它替换的是 `StructureQueryPort` 的**班级分支**（那三个方法已 `@Deprecated`）：
     * V4 起班级不在组织树里，"这是不是一个班级"必须由班级端口回答，而不是让消费方按 id 位数猜。
     */
    @Bean
    @ConditionalOnMissingBean(ClazzQueryPort::class)
    fun clazzQueryPort(queries: ClazzReadPort, terms: ClazzTermQueryPort): ClazzQueryPort =
        OhsClazzQueryAdapter(queries, terms)

    /**
     * `TenantCampusCountPort` 的真实实现（消费方 = platform-tenant 的租户清单）。
     *
     * 它是**跨租户只读**的唯一入口：平台侧没有租户上下文，本实现自己按租户进上下文，
     * 逐个读各自的 `t_org_node` 分表（表级隔离下不能也不该拼跨租户 SQL）。
     * 口径与代价见 `TenantCampusCountPort` 的 KDoc。
     */
    @Bean
    fun billingTermQueryPort(terms: ClazzTermQueryPort): BillingTermQueryPort = BillingTermQueryPort { campusId ->
        terms.availableTerms(campusId).map { BillingTerm(it.termId, it.name, it.fromDate, it.toDate) }
    }

    @Bean
    @ConditionalOnMissingBean(TenantCampusCountPort::class)
    fun tenantCampusCountPort(
        @Qualifier("tenantEntityManager") entityManager: EntityManager,
        locations: ObjectProvider<TenantDatabaseLocationResolver>,
    ): TenantCampusCountPort = JdbcTenantCampusCountAdapter(entityManager, locations.ifAvailable)

    private companion object {
        /** 业务时区：与 `kmp3-test-datasource.properties` 的 `serverTimezone` 及部署约定一致。 */
        val BUSINESS_ZONE: ZoneId = ZoneId.of("Asia/Shanghai")
    }
}

/**
 * 供应方 stub 的装配 + 「未启用即启动失败」守卫。
 *
 * 两条硬约束（Phase 0.7.3）：
 * 1. **绝不允许静默返回空/0 伪装成"校验通过"**；
 * 2. 默认**不提供**实现 Bean；未显式启用时**启动失败**，并提示
 *    "供应方未装配，如需在无供应方时运行请显式设置 `kmpc.org.suppliers.permissive-*`"。
 *
 * 做法是"显式 Bean 声明 + 启动期检查"，而不是"注入点加 `@Autowired(required=false)`"
 * 或"默认给一个空实现"：前者把缺失变成 `NoSuchBeanDefinitionException`
 * （消息里看不出原因，也不知道该开关），后者正是要禁止的静默放行。
 * 这里让失败**在启动期、带着原因、带着修复指引**发生。
 */
@AutoConfiguration
@ConditionalOnClass(TenantContext::class)
class OrgStructureSupplierAutoConfiguration {

    /**
     * permissive 供应方 stub：**只有显式打开对应开关才存在**。
     *
     * 见 `Phase3SupplierStubs.kt` 的 KDoc：这是开发与测试专用能力，**生产禁止**。
     * 两个端口各有独立开关（`permissive-staffing` / `permissive-enrollment`）：
     * staffing 已交付真实实现，共用一个开关会让两者同时存在、形成同端口的两个 Bean。
     */
    @Bean
    @ConditionalOnProperty(
        prefix = "kmpc.org.suppliers",
        name = ["permissive-staffing"],
        havingValue = "true",
    )
    fun permissiveStaffingValidationPort(): StaffingValidationPort = PermissiveStaffingValidationPort()

    @Bean
    @ConditionalOnProperty(
        prefix = "kmpc.org.suppliers",
        name = ["permissive-enrollment"],
        havingValue = "true",
    )
    fun permissiveEnrollmentPort(): EnrollmentPort = PermissiveEnrollmentPort()

    /**
     * 启动期守卫（在 Bean 实例化之前运行）。
     *
     * 用 [BeanFactoryPostProcessor] 而不是"造一个检查用的 Bean"：前者在所有单例实例化之前执行，
     * 因此失败信息不会被"另一个无关 Bean 先崩了"掩盖，也不依赖 Bean 的初始化顺序。
     */
    @Bean
    @ConditionalOnMissingBean(name = ["orgSupplierAvailabilityGuard"])
    fun orgSupplierAvailabilityGuard(): BeanFactoryPostProcessor = BeanFactoryPostProcessor { beanFactory ->
        val missing = REQUIRED_SUPPLIER_PORTS.filterNot { beanFactory.getBeanNamesForType(it).isNotEmpty() }
        check(missing.isEmpty()) {
            OrgStructureSupplierSwitch.FAILURE_MESSAGE +
                " 缺失端口：" + missing.joinToString(", ") { it.simpleName }
        }
    }

    private companion object {
        val REQUIRED_SUPPLIER_PORTS = listOf(
            StaffingValidationPort::class.java,
            EnrollmentPort::class.java,
        )
    }
}

/**
 * 对外 OHS 端口的**唯一实现**守卫。
 *
 * `StructureQueryPort` / `CalendarQueryPort` 是 Phase 0.7.3 的交付物本身。
 * 若它们被装配出第二个实现（常见于"组合根里还留着一个 mock"），Spring 的按类型注入
 * 只有在**有人注入时**才报 `NoUniqueBeanDefinitionException`；没有消费方时
 * 两个实现会安静地只生效一个，于是 Phase 2 的 attendance 可能一直在用 mock。
 * 这条守卫让它在启动期就可见。
 */
@AutoConfiguration
@ConditionalOnClass(TenantContext::class)
class OrgStructureOhsImplementationGuard {

    @Bean
    @ConditionalOnMissingBean(name = ["orgOhsSingleImplementationGuard"])
    fun orgOhsSingleImplementationGuard(): BeanFactoryPostProcessor = BeanFactoryPostProcessor { beanFactory ->
        OHS_PORT_TYPES.forEach { port ->
            val names = beanFactory.getBeanNamesForType(port).toList()
            check(names.size <= 1) {
                "对外 OHS 端口 ${port.simpleName} 装配了 ${names.size} 个实现：$names。" +
                    "org-structure 在 Phase 0.7.3 已交付真实实现，" +
                    "额外实现（通常是残留的 mock）会让下游静默用到假答案——请删掉它。"
            }
        }
    }

    private companion object {
        val OHS_PORT_TYPES = listOf(
            StructureQueryPort::class.java,
            CalendarQueryPort::class.java,
            // 平台租户清单的"分校区数"：消费方 platform-tenant 只会在组合根里拿到**唯一**一条。
            // 多一条（例如残留的固定返回 0 的测试替身）会让平台清单静默显示成 0 校区。
            TenantCampusCountPort::class.java,
        )
    }

    // ── 资源声明 ────────────────────────────────────────────────────────────

    /**
     * 本上下文的 UI 资源声明（`ResourceCatalogPort`，消费方 = identity 的资源登记器）。
     *
     * identity 注入 `List<ResourceCatalogPort>` 收集全部上下文声明的资源树，
     * 因此这一条 Bean 是"org 的菜单与权限码出现在 `p_resource` 里"的唯一接线点——
     * 漏了它的表现是**菜单树里整支 org 都不见了，且没有任何报错**。
     * 架构守卫 `ResourceWiringRulesTest` 用真实实现校验这条链（声明 ↔ `@PreAuthorize`）。
     */
    // ⚠️ 条件必须**按名字**判定，不能按类型。
    //
    // 每个上下文各声明一个 `ResourceCatalogPort`，而按类型的 `@ConditionalOnMissingBean`
    // 意味着**先被处理的那个自动装配赢，其余的全部被静默跳过**（实测：org-structure 排在
    // staffing 前面，于是 staffing 那一支根本没进容器，表现为"内置租户管理员的权限集里
    // 一条 staff 码都没有"，而启动日志里没有任何异常）。
    // 按名字判定只挡"有人显式提供了同名 Bean"这一种情况。
    @Bean(name = ["orgResourceCatalog"])
    @ConditionalOnMissingBean(name = ["orgResourceCatalog"])
    fun orgResourceCatalog(): ResourceCatalogPort = OrgResourceCatalog()

}
