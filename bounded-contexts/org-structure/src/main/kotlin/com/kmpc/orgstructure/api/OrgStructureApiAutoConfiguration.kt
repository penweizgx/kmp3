package com.kmpc.orgstructure.api

import com.kmpc.orgstructure.application.command.CalendarCommandHandler
import com.kmpc.orgstructure.application.command.CampusCalendarChangeService
import com.kmpc.orgstructure.application.query.CampusCalendarQueryService
import org.springframework.beans.factory.annotation.Value
import com.kmpc.orgstructure.application.clazz.ClazzCommandHandler
import com.kmpc.orgstructure.application.clazz.ClazzReadPort
import com.kmpc.orgstructure.application.clazz.AcademicTermCommandHandler
import com.kmpc.orgstructure.application.clazz.AcademicTermQueryPort
import com.kmpc.orgstructure.application.command.NationalCalendarYearService
import com.kmpc.orgstructure.application.command.NationalCalendarPublicationService
import com.kmpc.orgstructure.application.command.OrgNodeCommandHandler
import com.kmpc.orgstructure.application.query.CalendarQueryService
import com.kmpc.orgstructure.application.query.NationalCalendarAuditService
import com.kmpc.orgstructure.application.query.CampusConfigQueryService
import com.kmpc.orgstructure.application.query.CampusQueryService
import com.kmpc.orgstructure.application.query.OrgNodeQueryService
import com.kmpc.orgstructure.application.query.StructureQueryService
import com.kmpc.orgstructure.domain.clazz.AcademicTermRuleQueryPort
import com.kmpc.orgstructure.domain.port.BusinessClock
import com.kmpc.orgstructure.domain.port.OrgNodeReader
import com.kmpc.orgstructure.domain.port.TenantContextScope
import com.kmpc.orgstructure.domain.port.TenantIdProvider
import java.time.Clock
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication
import org.springframework.context.annotation.Bean

/**
 * org-structure 入站适配器（REST）自动装配，置于 `api` 层以遵守 `infrastructure ↛ api`（ADR-0006）。
 * 异常统一交由 `platform-web` 的 `ApiExceptionAdvice` 处理，本模块不再注册本地 `@RestControllerAdvice`。
 * 详见 `docs/backend/design-notes/org-structure.md#orgstructureapiautoconfigurationkt`。
 */
@AutoConfiguration
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
class OrgStructureApiAutoConfiguration {

    private val logger: Logger = LoggerFactory.getLogger(OrgStructureApiAutoConfiguration::class.java)

    /**
     * `X-Tenant-Id` 请求头过滤器：**默认关闭，必须显式开启**。
     *
     * 为什么默认关闭（一条具体的越权路径，详见 [TenantContextFilter] 的 KDoc）：
     * 它与 Phase 0.7.4 的令牌过滤器叠加时，**令牌不带 `tid`** 的场景下本过滤器建立的上下文
     * 仍然生效——客户端可用任意 `X-Tenant-Id` 冒充租户，在表级隔离下等于跨租户读写。
     * 开关必须显式打开（`kmpc.org.tenant-context-header.enabled=true`），开启时打 WARN。
     *
     * **闭环时点**：Phase 0.7.5 组合根接入认证后，生产配置里本开关必须保持关闭
     * （或直接删除本 Bean 与过滤器）。租户一律来自已认证令牌。
     */
    @Bean
    @ConditionalOnProperty(
        prefix = "kmpc.org.tenant-context-header",
        name = ["enabled"],
        havingValue = "true",
    )
    @ConditionalOnMissingBean
    fun orgTenantContextFilter(tenantContext: TenantContextScope): TenantContextFilter {
        // 开启即告警：这条日志是"生产里被误开"的最后一道可见性防线
        // （架构上已经默认关掉，但默认值被改总是可能的）。
        logger.warn(
            "已启用 X-Tenant-Id 请求头租户上下文过滤器（kmpc.org.tenant-context-header.enabled=true）：" +
                "租户取自**请求头**而非已认证令牌，客户端可自称任意租户。" +
                "仅限本模块集成测试与本地调试；生产环境必须保持关闭，租户一律来自令牌（Phase 0.7.5 组合根只认令牌）。",
        )
        return TenantContextFilter(tenantContext)
    }

    @Bean
    @ConditionalOnMissingBean
    fun orgNodeController(
        commands: OrgNodeCommandHandler,
        queries: StructureQueryService,
        orgNodes: OrgNodeReader,
        nodeQueries: OrgNodeQueryService,
    ): OrgNodeController = OrgNodeController(commands, queries, orgNodes, nodeQueries)

    /**
     * 校区入站适配器（T5 列表 / T13 改学段，前缀 `/api/org/campuses/`）。
     *
     * 依赖只有 application 层两件（命令处理器 + 校区查询服务）——本类**不引用任何
     * infrastructure 类型**，这正是"api 装配放在 api 层"的原因（见本类 KDoc：
     * infrastructure ↛ api 是架构守卫里的一条硬规则，端口实现由 infrastructure 侧的
     * `OrgStructureAutoConfiguration` 装配）。
     */
    @Bean
    @ConditionalOnMissingBean
    fun campusController(
        commands: OrgNodeCommandHandler,
        campusQueries: CampusQueryService,
    ): CampusController = CampusController(commands, campusQueries)

    /** 校区扩展配置入站适配器（T14/T15/T16）。 */
    @Bean
    @ConditionalOnMissingBean
    fun campusConfigController(
        commands: OrgNodeCommandHandler,
        queries: CampusConfigQueryService,
    ): CampusConfigController = CampusConfigController(commands, queries)

    @Bean
    @ConditionalOnMissingBean
    fun calendarController(
        commands: CalendarCommandHandler,
        queries: CalendarQueryService,
        scopedQueries: CampusCalendarQueryService,
        @Value("\${kmp.calendar.v2.enabled:false}") v2Enabled: Boolean,
    ): CalendarController = CalendarController(commands, queries, scopedQueries.takeIf { v2Enabled })

    @Bean
    @ConditionalOnProperty(prefix = "kmp.calendar.v2", name = ["enabled"], havingValue = "true")
    fun campusCalendarController(
        queries: CampusCalendarQueryService,
        commands: CampusCalendarChangeService,
    ): CampusCalendarController = CampusCalendarController(queries, commands)

    @Bean
    @ConditionalOnProperty(prefix = "kmp.calendar.v2", name = ["enabled"], havingValue = "true")
    fun campusCalendarLifecycleController(commands: CampusCalendarChangeService): CampusCalendarLifecycleController =
        CampusCalendarLifecycleController(commands)

    @Bean
    @ConditionalOnMissingBean
    fun nationalCalendarDraftController(years: NationalCalendarYearService): NationalCalendarDraftController =
        NationalCalendarDraftController(years)

    @Bean
    @ConditionalOnMissingBean
    fun nationalCalendarAuditController(audit: NationalCalendarAuditService): NationalCalendarAuditController =
        NationalCalendarAuditController(audit)

    @Bean
    @ConditionalOnProperty(
        prefix = "kmp.calendar.national-publication",
        name = ["enabled"],
        havingValue = "true",
    )
    @ConditionalOnMissingBean
    fun nationalCalendarPublicationController(
        publications: NationalCalendarPublicationService,
    ): NationalCalendarPublicationController = NationalCalendarPublicationController(publications)

    @Bean
    @ConditionalOnMissingBean
    fun academicTermController(
        commands: AcademicTermCommandHandler,
        queries: AcademicTermQueryPort,
        rules: AcademicTermRuleQueryPort,
        tenantIds: TenantIdProvider,
        clock: Clock,
    ): AcademicTermController = AcademicTermController(commands, queries, rules, tenantIds, clock)

    /**
     * 班级入站适配器（T6~T11，前缀 `/api/org/clazzes/`）——V4 单层班级模型。
     *
     * 依赖四件**已在本模块装配好**的东西（本类仍然不引用任何 infrastructure 类型，见本类 KDoc）：
     * `ClazzCommandHandler`（OC5~OC8，端口实现由 infrastructure 侧的 `OrgStructureAutoConfiguration` 装配）、
     * `ClazzReadPort`（RM3 直读）、`TenantIdProvider`、`Clock` 与 `BusinessClock`
     * （后者供 `closeDate` 缺省 = **业务今天**；"时区从哪来"只应该有一个出处，见 `orgBusinessClock`）。
     */
    @Bean
    @ConditionalOnMissingBean
    fun clazzController(
        commands: ClazzCommandHandler,
        queries: ClazzReadPort,
        tenantIds: TenantIdProvider,
        clock: Clock,
        businessClock: BusinessClock,
    ): ClazzController = ClazzController(commands, queries, tenantIds, clock, businessClock)
}
