package com.kmpc.enrollment.infrastructure.autoconfigure

import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.beans.factory.annotation.Value
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import com.kmpc.contracts.port.AttendanceEnrollmentQueryPort
import com.kmpc.contracts.port.ClazzQueryPort
import com.kmpc.contracts.port.GuardianTenantIndexPort
import com.kmpc.contracts.port.EnrollmentPort
import com.kmpc.contracts.port.ResourceCatalogPort
import com.kmpc.enrollment.application.command.ClazzMembershipCommandHandler
import com.kmpc.enrollment.application.command.EnrollmentCommandIdempotencyStore
import com.kmpc.enrollment.application.command.GuardianCommandHandler
import com.kmpc.enrollment.application.command.StudentCommandHandler
import com.kmpc.enrollment.application.query.ClazzRosterQueryService
import com.kmpc.enrollment.application.query.GuardianQueryService
import com.kmpc.enrollment.application.query.StudentClazzHistoryQueryService
import com.kmpc.enrollment.application.query.StudentQueryService
import com.kmpc.enrollment.application.query.StudentStudyTimelineQueryService
import com.kmpc.enrollment.domain.port.BusinessClock
import com.kmpc.enrollment.domain.port.ClazzMembershipRepository
import com.kmpc.enrollment.domain.port.GuardianContactNumberSequencePort
import com.kmpc.enrollment.domain.port.GuardianContactRepository
import com.kmpc.enrollment.domain.port.MembershipNumberSequencePort
import com.kmpc.enrollment.domain.port.StudentNumberSequencePort
import com.kmpc.enrollment.domain.port.StudentRepository
import com.kmpc.enrollment.domain.port.TenantIdProvider
import com.kmpc.enrollment.infrastructure.outbox.EnrollmentEventTypeRegistrar
import com.kmpc.enrollment.infrastructure.persistence.JpaClazzMembershipRepository
import com.kmpc.enrollment.infrastructure.persistence.JpaEnrollmentCommandIdempotencyStore
import com.kmpc.enrollment.infrastructure.persistence.JpaGuardianContactRepository
import com.kmpc.enrollment.infrastructure.persistence.JpaStudentRepository
import com.kmpc.enrollment.infrastructure.resource.EnrollmentResourceCatalog
import com.kmpc.enrollment.infrastructure.sequence.MySqlGuardianNumberSequence
import com.kmpc.enrollment.infrastructure.sequence.MySqlMembershipNumberSequence
import com.kmpc.enrollment.infrastructure.sequence.MySqlStudentNumberSequence
import com.kmpc.enrollment.infrastructure.supplier.AttendanceEnrollmentQueryAdapter
import com.kmpc.enrollment.infrastructure.supplier.EnrollmentSupplierAdapter
import com.kmpc.platform.outbox.OutboxEventTypeRegistrar
import com.kmpc.platform.outbox.OutboxRecorder
import com.kmpc.platform.outbox.autoconfigure.OutboxAutoConfiguration
import com.kmpc.platform.persistence.tenant.TenantContext
import jakarta.persistence.EntityManager
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneId
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.context.annotation.Bean
import org.springframework.jdbc.core.JdbcTemplate

/**
 * enrollment 基础设施与应用服务自动装配（组合根包扫不到本模块，需经 `AutoConfiguration.imports` 显式声明）。
 * 依赖方向遵守 `infrastructure ↛ api`；`ClazzQueryPort` 为必需外部依赖，缺失时启动失败而非静默降级。
 * 详述见 `docs/backend/design-notes/enrollment.md` §5.1。
 */
@AutoConfiguration(after = [OutboxAutoConfiguration::class])
@ConditionalOnClass(EntityManager::class, TenantContext::class)
class EnrollmentAutoConfiguration {

    @Bean
    fun attendanceTransferQueryPort(@Qualifier("tenantEntityManager") entityManager: EntityManager, clazzes: ClazzQueryPort): com.kmpc.contracts.port.AttendanceTransferQueryPort =
        com.kmpc.enrollment.infrastructure.supplier.AttendanceTransferQueryAdapter(entityManager, clazzes)

    // ── 平台基座 ────────────────────────────────────────────────────────────

    /**
     * 时钟（应用层用它取"现在"；测试可替换成固定时钟）。
     *
     * 条件用**类型**而不是名字：组合根（或测试）提供一个 `Clock` 时本 Bean 必须让位，
     * 否则同一类型两个 Bean，注入点报 `NoUniqueBeanDefinitionException`——而那句话说不出
     * 真正的原因（条件写错了）。与 staffing / org-structure 一致。
     */
    @Bean
    @ConditionalOnMissingBean(Clock::class)
    fun enrollmentClock(): Clock = Clock.systemUTC()

    /**
     * 业务"今天"：**固定业务时区**（Asia/Shanghai），不跟随 JVM 默认时区。
     *
     * 跟随 JVM 时区会让"今天"在开发机（CST）与容器（UTC）上差 8 小时，
     * 表现为"夜里建的档被判成出生日期在未来"这种只在特定时段出现的缺陷。
     */
    @Bean
    @ConditionalOnMissingBean(BusinessClock::class)
    fun enrollmentBusinessClock(clock: Clock): BusinessClock =
        BusinessClock { LocalDate.now(clock.withZone(BUSINESS_ZONE)) }

    /** 当前租户（读）。**只读**：本上下文不改租户上下文。 */
    @Bean
    @ConditionalOnMissingBean(TenantIdProvider::class)
    fun enrollmentTenantIdProvider(): TenantIdProvider = TenantIdProvider { TenantContext.require() }

    // ── 端口适配器 ──────────────────────────────────────────────────────────

    @Bean
    @ConditionalOnMissingBean(StudentRepository::class)
    fun enrollmentStudentRepository(@Qualifier("tenantEntityManager") entityManager: EntityManager): StudentRepository =
        JpaStudentRepository(entityManager)

    /**
     * 班级归属仓储（`t_clazz_membership`）。
     *
     * 漏了它的表现：`ClazzMembershipCommandHandler` 无从注入、**启动即失败**；
     * 危险的是有人"临时"直接 `new JpaClazzMembershipRepository(...)`——那会绕过
     * 这里的 `@ConditionalOnMissingBean`，让测试替身再也替换不掉真实实现。
     */
    @Bean
    @ConditionalOnMissingBean(ClazzMembershipRepository::class)
    fun enrollmentClazzMembershipRepository(@Qualifier("tenantEntityManager") entityManager: EntityManager): ClazzMembershipRepository =
        JpaClazzMembershipRepository(entityManager)

    @Bean
    fun billingEnrollmentQueryPort(
        @Qualifier("tenantEntityManager") entityManager: EntityManager,
    ): com.kmpc.contracts.port.BillingEnrollmentQueryPort =
        com.kmpc.enrollment.infrastructure.supplier.BillingEnrollmentQueryAdapter(entityManager)

    @Bean
    @ConditionalOnMissingBean(com.kmpc.enrollment.infrastructure.persistence.EnrollmentClazzRevGuard::class)
    fun enrollmentClazzRevGuard(
        @Qualifier("tenantEntityManager") entityManager: EntityManager,
    ): com.kmpc.enrollment.infrastructure.persistence.EnrollmentClazzRevGuard =
        com.kmpc.enrollment.infrastructure.persistence.EnrollmentClazzRevGuard(entityManager)

    @Bean
    @ConditionalOnMissingBean(AttendanceEnrollmentQueryPort::class)
    fun attendanceEnrollmentQueryPort(
        @Qualifier("tenantEntityManager") entityManager: EntityManager,
        students: StudentRepository,
        clazzes: ClazzQueryPort,
        revGuard: com.kmpc.enrollment.infrastructure.persistence.EnrollmentClazzRevGuard,
    ): AttendanceEnrollmentQueryAdapter = AttendanceEnrollmentQueryAdapter(entityManager, students, clazzes, revGuard)

    /**
     * 命令幂等存储（`t_enrollment_command`）。
     *
     * 与业务数据**必须同一个事务**（见 `JpaEnrollmentCommandIdempotencyStore` 的 KDoc）：
     * 这里不设 `REQUIRES_NEW` 之类的传播覆盖，让它默认加入调用方事务。
     *
     * 家长联系人命令（EC8~EC10）**沿用同一张表、同一个存储**，不新增一套幂等：
     * 幂等键的作用域是"整份请求"，与聚合类型无关；多一套存储只会让排查幂等问题时
     * 需要先猜"这条命令落在哪张表"。
     */
    @Bean
    @ConditionalOnMissingBean(EnrollmentCommandIdempotencyStore::class)
    fun enrollmentCommandIdempotencyStore(@Qualifier("tenantEntityManager") entityManager: EntityManager): EnrollmentCommandIdempotencyStore =
        JpaEnrollmentCommandIdempotencyStore(entityManager)

    /**
     * 家长联系人仓储（`t_guardian_contact`，2026-10-15）。
     *
     * 漏了它的表现：`GuardianCommandHandler` / `GuardianQueryService` 无从注入、
     * **启动即失败**。危险的是有人"临时"直接 `new JpaGuardianContactRepository(...)`——
     * 那会绕过这里的 `@ConditionalOnMissingBean`，让测试替身再也替换不掉真实实现。
     *
     * 表名 `t_guardian_contact` 是**模版表**（写租户 id、表名不带租户后缀，由平台 SQL
     * 改写器加后缀），因此实体上必须有 `@TenantTable(TenantTableScope.TENANT)`；
     * 模版脚本与实体列必须逐列一致（`SchemaTemplateConsistencyTest` 钉住）。
     */
    @Bean
    @ConditionalOnMissingBean(GuardianContactRepository::class)
    fun enrollmentGuardianContactRepository(@Qualifier("tenantEntityManager") entityManager: EntityManager): GuardianContactRepository =
        JpaGuardianContactRepository(entityManager)

    /**
     * 学生序号发号器。
     *
     * **要注入 `StudentRepository`**：发号前必须先问"本租户已发到几号了"，
     * 否则计数器行缺失/落后时会从 1 重发、撞上既有学生并**静默覆盖**
     * （见 `MySqlStudentNumberSequence` 的 KDoc）。依赖方向是"适配器 → 领域端口"，无循环。
     */
    @Bean
    @ConditionalOnMissingBean(StudentNumberSequencePort::class)
    fun enrollmentStudentNumberSequence(
        @Qualifier("tenantJdbcTemplate") jdbcTemplate: JdbcTemplate,
        @Value("\${kmpc.persistence.database-isolation.enabled:false}") databaseIsolation: Boolean,
        students: StudentRepository,
    ): StudentNumberSequencePort = MySqlStudentNumberSequence(jdbcTemplate, students, databaseIsolation)

    /**
     * 归属序号发号器。
     *
     * 与学生序号发号器**同一条理由**（见上）：发号前先问"本租户已发到几号了"，
     * 否则计数器行缺失/落后时会从 1 重发、撞上既有归属并静默覆盖。
     * 计数器与学生那一支**刻意分开**（`enrollment:membership:`）：
     * 兜底水位来自不同的表，共用会让"清空某一支"把另一支的序号拨回去。
     */
    @Bean
    @ConditionalOnMissingBean(MembershipNumberSequencePort::class)
    fun enrollmentMembershipNumberSequence(
        @Qualifier("tenantJdbcTemplate") jdbcTemplate: JdbcTemplate,
        @Value("\${kmpc.persistence.database-isolation.enabled:false}") databaseIsolation: Boolean,
        memberships: ClazzMembershipRepository,
    ): MembershipNumberSequencePort = MySqlMembershipNumberSequence(jdbcTemplate, memberships, databaseIsolation)

    /**
     * 家长联系人序号发号器（2026-10-15）。
     *
     * 与学生/归属发号器**同一条理由**（见上）：发号前先问"本租户已发到几号了"，
     * 否则计数器行缺失/落后时会从 1 重发、撞上既有联系人并静默覆盖。
     * 计数器名 `enrollment:guardian:` 与另两支**刻意分开**：兜底水位来自不同的表
     * （`max(id)` 含墓碑行），共用会让"清空某一支"把另一支的序号拨回去，
     * 而序号回拨的表现是**新联系人覆盖旧联系人**。
     */
    @Bean
    @ConditionalOnMissingBean(GuardianContactNumberSequencePort::class)
    fun enrollmentGuardianNumberSequence(
        @Qualifier("tenantJdbcTemplate") jdbcTemplate: JdbcTemplate,
        @Value("\${kmpc.persistence.database-isolation.enabled:false}") databaseIsolation: Boolean,
        guardians: GuardianContactRepository,
    ): GuardianContactNumberSequencePort = MySqlGuardianNumberSequence(jdbcTemplate, guardians, databaseIsolation)

    // ── 应用服务 ────────────────────────────────────────────────────────────

    /**
     * 学籍命令处理器（EC1 建档、EC5 离校）。
     *
     * EC5 要枚举该学生的全部开放归属并逐条关闭，因此从 S4 起还需要 `memberships`
     * （写归属）与 `clazzes`（取班级生效结束日）——见
     * `StudentCommandHandler.handle(LeaveSchoolCmd)` 的 KDoc。
     *
     * 从增量二（2026-10-15）起还需要 `guardians` 与 `guardianSequences`：建档时**至少一位**
     * 家长联系人与学籍在同一个事务里创建（`GUARDIAN-PLAN.md` §16.2 D16）。这两支与
     * [enrollmentGuardianCommandHandler] 注入的是**同一个** Bean 实例，不存在"两套仓储/两套发号"；
     * 漏了它们的表现同样是**启动即失败**（缺 Bean 建不出来）。
     *
     * 漏了它的表现：`StudentController` 无从注入、**启动即失败**（这条还算好的）；
     * 危险的是有人"临时"在控制器里直接 `new` 一个——那会让 `@Transactional` 与
     * 发件箱记录一起消失（事务边界与事件记录都属于应用层，不属于入站适配器）。
     */
    @Bean
    @ConditionalOnMissingBean(StudentCommandHandler::class)
    fun enrollmentStudentCommandHandler(
        students: StudentRepository,
        memberships: ClazzMembershipRepository,
        sequences: StudentNumberSequencePort,
        clazzes: ClazzQueryPort,
        businessClock: BusinessClock,
        guardians: GuardianContactRepository,
        guardianSequences: GuardianContactNumberSequencePort,
        outbox: OutboxRecorder,
        idempotency: EnrollmentCommandIdempotencyStore,
        guardianTenantIndex: org.springframework.beans.factory.ObjectProvider<GuardianTenantIndexPort>,
        sourceRev: com.kmpc.enrollment.infrastructure.persistence.EnrollmentClazzRevGuard,
    ): StudentCommandHandler = StudentCommandHandler(
        students = students,
        memberships = memberships,
        sequences = sequences,
        clazzes = clazzes,
        businessClock = businessClock,
        guardians = guardians,
        guardianSequences = guardianSequences,
        outbox = outbox,
        idempotency = idempotency,
        guardianTenantIndex = guardianTenantIndex.getIfAvailable { GuardianTenantIndexPort.NOOP },
        sourceRev = sourceRev,
    )

    /**
     * 学生列表查询服务（端点 47）。
     *
     * 两个跨边界依赖都是"读侧派生"的必需项，与名册/历史同一口径：
     * `memberships` 取这批学生当天有效的 `PRIMARY` 归属，`clazzes`（[ClazzQueryPort]）
     * 补班级生效结束日与展示名。**不**给 `clazzes` 写 `@ConditionalOnMissingBean`、
     * 也不提供降级实现：缺它 ⇒ 启动失败（一个"查不到就当作未分班"的兜底会让列表上的
     * 主班列静默恒空——那正是本投影修掉的缺陷形态）。
     */
    @Bean
    @ConditionalOnMissingBean(StudentQueryService::class)
    fun enrollmentStudentQueryService(
        students: StudentRepository,
        memberships: ClazzMembershipRepository,
        clazzes: ClazzQueryPort,
        businessClock: BusinessClock,
    ): StudentQueryService = StudentQueryService(
        students = students,
        memberships = memberships,
        clazzes = clazzes,
        businessClock = businessClock,
    )

    /**
     * 班级归属命令处理器（EC2 入班）。
     *
     * ## 唯一的**跨上下文必需依赖**就在这条 Bean 的参数表里
     *
     * `clazzes: ClazzQueryPort` 没有 `@ConditionalOnMissingBean`、也没有默认实现：
     * 容器里缺它 ⇒ 本 Bean 建不出来 ⇒ **启动失败**。这是刻意的——入班守卫
     * （班级存在/未结班/在读期/容量）全部依赖它，一个"查不到就算通过"的兜底实现
     * 会让【班级已结班仍可入班】【容量不限】这类缺陷静默上线。
     *
     * 漏了这一条 Bean 的表现：`ClazzMembershipController` 无从注入、启动即失败。
     * 危险的是有人"临时"在控制器里直接 `new` 一个——那会让 `@Transactional` 与
     * 发件箱记录一起消失（事务边界与事件记录属于应用层，不属于入站适配器）。
     */
    @Bean
    @ConditionalOnMissingBean(ClazzMembershipCommandHandler::class)
    fun enrollmentClazzMembershipCommandHandler(
        students: StudentRepository,
        memberships: ClazzMembershipRepository,
        sequences: MembershipNumberSequencePort,
        clazzes: ClazzQueryPort,
        businessClock: BusinessClock,
        outbox: OutboxRecorder,
        idempotency: EnrollmentCommandIdempotencyStore,
        attendance: com.kmpc.contracts.port.TransferAttendanceGuardPort,
        @Qualifier("tenantTransactionManager") manager: PlatformTransactionManager,
        sourceRev: com.kmpc.enrollment.infrastructure.persistence.EnrollmentClazzRevGuard,
    ): ClazzMembershipCommandHandler = ClazzMembershipCommandHandler(
        students = students,
        memberships = memberships,
        sequences = sequences,
        clazzes = clazzes,
        businessClock = businessClock,
        outbox = outbox,
        idempotency = idempotency,
        attendance = attendance,
        transfers = TransactionTemplate(manager),
        sourceRev = sourceRev,
    )

    /**
     * 班级名册查询服务（端点 53 / RM5）。
     *
     * ## 它也需要 `ClazzQueryPort`（且同样刻意不兜底）
     *
     * 名册要回显 `resolvedTermId`、要按 `termId` 把横截面钉在学期最后一天、还要拿班级
     * 生效结束日算 `effectiveEndDate`——这三件事的唯一权威都在 org-structure，经
     * [ClazzQueryPort] 取（本上下文不直读 `t_clazz*`，架构守卫 `EnrollmentIsolationRulesTest` 钉住）。
     *
     * 与 [enrollmentClazzMembershipCommandHandler] 同一口径：`clazzes` 参数**不写**
     * `@ConditionalOnMissingBean`、也**不提供**降级实现，缺它 ⇒ 启动失败。
     *
     * 漏了这一条 Bean 的表现：`ClazzRosterController` 无从注入、启动即失败。
     * 危险的是有人"临时"在控制器里自己拼时间口径——那会绕过
     * `MembershipEffectiveness`（本上下文唯一的"在读"派生实现），
     * 让名册与守卫对同一条关系给出不同答案。
     */
    @Bean
    @ConditionalOnMissingBean(ClazzRosterQueryService::class)
    fun enrollmentClazzRosterQueryService(
        memberships: ClazzMembershipRepository,
        students: StudentRepository,
        clazzes: ClazzQueryPort,
        businessClock: BusinessClock,
    ): ClazzRosterQueryService = ClazzRosterQueryService(
        memberships = memberships,
        students = students,
        clazzes = clazzes,
        businessClock = businessClock,
    )

    /**
     * 学生班级历史查询服务（端点 54 / RM4）。
     *
     * 与 [enrollmentClazzRosterQueryService] 同一口径：`clazzes`（[ClazzQueryPort]）不写
     * `@ConditionalOnMissingBean`、不提供降级实现，缺它 ⇒ 启动失败。
     *
     * 它与名册共用同一批跨边界能力，但用的是另一个方法
     * （[ClazzQueryPort.clazzTermDerivations]）：名册要的是"某天这个班坐着谁"，
     * 历史要的是"每个班级各自解析出来的解释学期 + 派生年级"，后者**逐班**解析
     * （未来班行会解析到它自己的 `startTermId`）。
     */
    @Bean
    @ConditionalOnMissingBean(StudentClazzHistoryQueryService::class)
    fun enrollmentStudentClazzHistoryQueryService(
        memberships: ClazzMembershipRepository,
        students: StudentRepository,
        clazzes: ClazzQueryPort,
        businessClock: BusinessClock,
    ): StudentClazzHistoryQueryService = StudentClazzHistoryQueryService(
        memberships = memberships,
        students = students,
        clazzes = clazzes,
        businessClock = businessClock,
    )

    /**
     * 学生就读轨迹查询服务（端点 62 / RM10，2026-10-22）。
     *
     * 与 [enrollmentStudentClazzHistoryQueryService] 同一口径：`clazzes`（[ClazzQueryPort]）
     * 不写 `@ConditionalOnMissingBean`、不提供降级实现，缺它 ⇒ 启动失败。
     *
     * 它用的是第三个端口方法（[ClazzQueryPort.clazzTermSpans]）：54 只要"某个解释学期下的派生"，
     * 轨迹要"整条升级型学期轴上的逐学期派生"。年级派生的唯一实现仍在 org 里，
     * 本服务只做日期相交与排序（见 `STUDY-TIMELINE-PLAN.md` §3）。
     */
    @Bean
    @ConditionalOnMissingBean(StudentStudyTimelineQueryService::class)
    fun enrollmentStudentStudyTimelineQueryService(
        memberships: ClazzMembershipRepository,
        students: StudentRepository,
        clazzes: ClazzQueryPort,
        businessClock: BusinessClock,
    ): StudentStudyTimelineQueryService = StudentStudyTimelineQueryService(
        memberships = memberships,
        students = students,
        clazzes = clazzes,
        businessClock = businessClock,
    )

    /**
     * 家长联系人命令处理器（EC8 新增 / EC9 更正 / EC10 删除，2026-10-15）。
     *
     * ## 它**没有** `businessClock`
     *
     * 三个命令的时点全部来自命令元数据（`meta.requestedAt`，HTTP 侧取 `Clock.instant()`）：
     * 事件里的 `addedAt`/`revisedAt`/`removedAt` 是**瞬时**（`Instant`），不是业务日，
     * 因此不需要 `BusinessClock`。这一点与 EC1/EC5 不同——那两个要算"出生日期/离校日"
     * 这类**业务日**，必须走固定业务时区。少一个依赖就少一处"测试里忘了固定时钟"的隐患。
     *
     * ## `students` 是**互斥点**，不是数据来源
     *
     * EC8/EC9/EC10 都要先 `students.lockForUpdate(studentId)`：同一学生名下联系人的
     * 唯一性（同号码只能挂一条）必须有一个串行点，而"学籍行"是天然存在且唯一的行。
     * 直接锁联系人表锁不住"首条"（没有行可锁）。
     *
     * ## 漏了它的表现
     *
     * `GuardianController` 无从注入、**启动即失败**。危险的是有人"临时"在控制器里直接 `new`——
     * 那会让 `@Transactional`（三个命令各自的原子边界）与发件箱记录一起消失。
     */
    @Bean
    @ConditionalOnMissingBean(GuardianCommandHandler::class)
    fun enrollmentGuardianCommandHandler(
        guardians: GuardianContactRepository,
        students: StudentRepository,
        sequences: GuardianContactNumberSequencePort,
        outbox: OutboxRecorder,
        idempotency: EnrollmentCommandIdempotencyStore,
        guardianTenantIndex: org.springframework.beans.factory.ObjectProvider<GuardianTenantIndexPort>,
    ): GuardianCommandHandler = GuardianCommandHandler(
        guardians = guardians,
        students = students,
        sequences = sequences,
        outbox = outbox,
        idempotency = idempotency,
        guardianTenantIndex = guardianTenantIndex.getIfAvailable { GuardianTenantIndexPort.NOOP },
    )

    /**
     * 家长联系人查询服务（端点 57 学生联系人清单 / 端点 61 按电话反查，2026-10-15）。
     *
     * ## `memberships` + `clazzes` 是为了**主班投影**，且与端点 47 共用实现
     *
     * RM9（反查）要回显"这个孩子的主班展示名"。这段派生被提到
     * `PrimaryClazzProjection`（`application/query`）里，由本服务与 `StudentQueryService`
     * **共用同一份实现**——否则"同一学生在两个页面显示不同主班"这种分叉不会有测试发现。
     *
     * 与既有读服务同一口径：`clazzes`（[ClazzQueryPort]）**不写** `@ConditionalOnMissingBean`、
     * 也**不提供**降级实现，缺它 ⇒ 启动失败（"查不到就当作未分班"的兜底会让主班列静默恒空）。
     */
    @Bean
    @ConditionalOnMissingBean(GuardianQueryService::class)
    fun enrollmentGuardianQueryService(
        guardians: GuardianContactRepository,
        students: StudentRepository,
        memberships: ClazzMembershipRepository,
        clazzes: ClazzQueryPort,
        businessClock: BusinessClock,
    ): GuardianQueryService = GuardianQueryService(
        guardians = guardians,
        students = students,
        memberships = memberships,
        clazzes = clazzes,
        businessClock = businessClock,
    )

    // ── 对外的端口（本上下文作为供应方） ────────────────────────────────────

    /**
     * `EnrollmentPort`（**org ← enrollment**）：结班前置的"班里还有没有人"（S6 接线收口）。
     *
     * 漏了它的表现是**启动直接失败**（org 的 `orgSupplierAvailabilityGuard` 找不到供应方，
     * 报"结班前置校验缺失"）——这是刻意设计：`EnrollmentPort` 的默认实现曾经是一个恒 0 的
     * 宽松桩，让"守卫没做"长得像"守卫通过"。
     *
     * 用 `@ConditionalOnMissingBean`：与 staffing 的真实供应方同一写法——组合根/测试提供了替身时
     * 以替身为准，org 侧那个由 `kmpc.org.suppliers.permissive-enrollment` 开关控制的宽松桩
     * 反过来说也只在"没有真实供应方"时才需要（S6 起组合根默认不开这个开关）。
     */
    @Bean
    @ConditionalOnMissingBean(EnrollmentPort::class)
    fun enrollmentEnrollmentPort(
        memberships: ClazzMembershipRepository,
        clazzes: ClazzQueryPort,
    ): EnrollmentPort = EnrollmentSupplierAdapter(memberships = memberships, clazzes = clazzes)

    // ── 发件箱事件类型注册 ──────────────────────────────────────────────────

    /**
     * 注册本上下文全部事件类型（类型名是**落库格式**，不可随类名重构漂移）。
     *
     * 漏了它的表现是**静默的**：写入 `t_outbox_event` 的行里 `event_type` 是注册表里
     * 查不到的名字，随后分派/回放时反序列化才失败——错误发生点与原因相隔很远。
     * 条件**按名字**判定（不是按类型）：每个上下文各有一个注册器，
     * 按类型的 `@ConditionalOnMissingBean` 会让先被处理的那个赢、其余全部静默跳过。
     */
    @Bean
    @ConditionalOnMissingBean(name = ["enrollmentOutboxEventTypeRegistrar"])
    fun enrollmentOutboxEventTypeRegistrar(): OutboxEventTypeRegistrar = EnrollmentEventTypeRegistrar()

    // ── UI 资源声明 ─────────────────────────────────────────────────────────

    /**
     * 本上下文的 UI 资源声明（`ResourceCatalogPort`，消费方 = identity 的资源登记器）。
     *
     * identity 注入 `List<ResourceCatalogPort>` 收集全部上下文的资源树，因此这一条 Bean
     * 是"学籍的菜单与权限码出现在 `p_resource` 里"的唯一接线点——漏了它的表现是
     * **菜单树里整支 enrollment 都不见了，且没有任何报错**。架构守卫
     * `ResourceWiringRulesTest` 用真实实现校验这条链（声明 ↔ `@PreAuthorize`）。
     */
    // ⚠️ 条件必须**按名字**判定，不能按类型。
    //
    // 每个上下文各声明一个 `ResourceCatalogPort`，按类型的 `@ConditionalOnMissingBean`
    // 意味着**先被处理的那个自动装配赢，其余的全部被静默跳过**（staffing 实测踩过：
    // org-structure 排在前面，于是 staffing 那一支根本没进容器）。按名字判定只挡
    // "有人显式提供了同名 Bean"这一种情况。
    @Bean(name = ["enrollmentResourceCatalog"])
    @ConditionalOnMissingBean(name = ["enrollmentResourceCatalog"])
    fun enrollmentResourceCatalog(): ResourceCatalogPort = EnrollmentResourceCatalog()

    companion object {

        /** 业务时区：固定 Asia/Shanghai（与 org-structure 的 `BUSINESS_ZONE` 同一口径）。 */
        private val BUSINESS_ZONE: ZoneId = ZoneId.of("Asia/Shanghai")
    }
}
