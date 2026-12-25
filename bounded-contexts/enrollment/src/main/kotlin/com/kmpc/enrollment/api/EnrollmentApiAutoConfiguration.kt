package com.kmpc.enrollment.api

import com.kmpc.enrollment.application.command.ClazzMembershipCommandHandler
import com.kmpc.enrollment.application.command.GuardianCommandHandler
import com.kmpc.enrollment.application.command.StudentCommandHandler
import com.kmpc.enrollment.application.query.ClazzRosterQueryService
import com.kmpc.enrollment.application.query.GuardianQueryService
import com.kmpc.enrollment.application.query.StudentClazzHistoryQueryService
import com.kmpc.enrollment.application.query.StudentQueryService
import com.kmpc.enrollment.application.query.StudentStudyTimelineQueryService
import com.kmpc.enrollment.domain.port.TenantIdProvider
import com.kmpc.enrollment.application.admission.Admissions
import java.time.Clock
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication
import org.springframework.context.annotation.Bean

/**
 * enrollment 入站适配器（控制器）自动装配，独立放在 `api` 层以满足 `infrastructure ↛ api`（ADR-0006）。
 * 仅在 SERVLET Web 环境生效；刻意不注册异常映射 Bean 且不引 `spring-boot-starter-security`。
 * 详述见 `docs/backend/design-notes/enrollment.md` §1.1。
 */
@AutoConfiguration
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
class EnrollmentApiAutoConfiguration {
    @Bean
    @ConditionalOnProperty(prefix = "kmpc.persistence.database-isolation", name = ["enabled"], havingValue = "true")
    fun admissionController(admissions: Admissions) = AdmissionController(admissions)


    /**
     * 学生档案控制器（端点 47/48）。
     *
     * 依赖全部由 `EnrollmentAutoConfiguration` 提供；缺任何一个都是启动失败——
     * 这是刻意的：`@ConditionalOnMissingBean` 挡的是"部署方自己提供了一个替代实现"，
     * 而不是"装配漏了"。
     */
    @Bean
    @ConditionalOnMissingBean(StudentController::class)
    fun enrollmentStudentController(
        commands: StudentCommandHandler,
        queries: StudentQueryService,
        histories: StudentClazzHistoryQueryService,
        timelines: StudentStudyTimelineQueryService,
        tenantIds: TenantIdProvider,
        clock: Clock,
    ): StudentController = StudentController(
        commands = commands,
        queries = queries,
        histories = histories,
        timelines = timelines,
        tenantIds = tenantIds,
        clock = clock,
    )

    /**
     * 班级归属控制器（端点 49）。
     *
     * 它的命令处理器带一个**跨上下文必需依赖**（`ClazzQueryPort`）：容器里没有它，
     * `enrollmentClazzMembershipCommandHandler` 就建不出来，这条 Bean 因而也无从创建、
     * **启动失败**——这是刻意要的表现（见 `EnrollmentAutoConfiguration` 的 KDoc）。
     */
    @Bean
    @ConditionalOnMissingBean(ClazzMembershipController::class)
    fun enrollmentClazzMembershipController(
        commands: ClazzMembershipCommandHandler,
        tenantIds: TenantIdProvider,
        clock: Clock,
    ): ClazzMembershipController = ClazzMembershipController(
        commands = commands,
        tenantIds = tenantIds,
        clock = clock,
    )

    /**
     * 班级名册控制器（端点 53）。
     *
     * 只依赖查询服务（无命令、无租户/时钟参数——读端点不需要组命令元数据）。
     * 同样地，它的服务带 `ClazzQueryPort` 这个跨上下文必需依赖：容器里没它 ⇒ 启动失败。
     */
    @Bean
    @ConditionalOnMissingBean(ClazzRosterController::class)
    fun enrollmentClazzRosterController(
        queries: ClazzRosterQueryService,
    ): ClazzRosterController = ClazzRosterController(queries = queries)

    /**
     * 家长联系人控制器（端点 57~61，2026-10-15）。
     *
     * 两个应用服务都带**跨上下文必需依赖**（`GuardianQueryService` → `ClazzQueryPort`），
     * 容器里没有它 ⇒ 建不出来 ⇒ **启动失败**（刻意：见 `EnrollmentAutoConfiguration` 的 KDoc）。
     *
     * ⚠️ 这枚 Bean 漏了的表现是**功能静默缺失**（端点 404，而不是启动报错）：
     * 本模块不在 `com.kmpc.app` 的组件扫描范围内，只有这个 `@AutoConfiguration` 会装上它。
     * 因此新增控制器后必须同时更新 `docs/API.md` 的端点总表与 `GUARDIAN-PLAN.md` 的实现状态列。
     */
    @Bean
    @ConditionalOnMissingBean(GuardianController::class)
    fun enrollmentGuardianController(
        commands: GuardianCommandHandler,
        queries: GuardianQueryService,
        tenantIds: TenantIdProvider,
        clock: Clock,
    ): GuardianController = GuardianController(
        commands = commands,
        queries = queries,
        tenantIds = tenantIds,
        clock = clock,
    )
}
