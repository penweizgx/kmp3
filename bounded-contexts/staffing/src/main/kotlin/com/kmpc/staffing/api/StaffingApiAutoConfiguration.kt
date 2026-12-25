package com.kmpc.staffing.api

import com.kmpc.staffing.application.command.EmployeeAccountLinkHandler
import com.kmpc.staffing.application.command.EmployeeCommandHandler
import com.kmpc.staffing.application.query.ClazzTeachingQueryService
import com.kmpc.staffing.application.query.EmployeeQueryService
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication
import org.springframework.context.annotation.Bean
import java.time.Clock

/**
 * **入站适配器（REST）的装配**。
 *
 * ## 为什么这个自动装配类放在 `api` 层，而不是像其他上下文那样放在 `infrastructure`
 *
 * 因为它要 `new` 出 `api` 层的类。放在 `infrastructure` 会触发架构守卫
 * `infrastructure ↛ api`（ADR-0006）：入站适配器本来就该由入站层自己装配，
 * `@RestController` 的依赖方向只有 api → application 一条边。
 *
 * ## 权限码的放行
 *
 * 控制器上的 `@PreAuthorize` 由组合根的 `@EnableMethodSecurity`（identity 的安全配置）
 * 生效；本模块**不引入** security starter，因此本模块的集成测试不会被过滤器链挡住。
 * 这样划分的好处是：安全姿态只有组合根一处可配，模块测试也不必各自伪造认证。
 */
@AutoConfiguration
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
class StaffingApiAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    fun staffingEmployeeController(
        commands: EmployeeCommandHandler,
        links: EmployeeAccountLinkHandler,
        queries: EmployeeQueryService,
        clock: Clock,
    ): EmployeeController = EmployeeController(
        commands = commands,
        links = links,
        queries = queries,
        clock = clock,
    )

    /**
     * 班级任教名单的控制器（`UC-Q5` / F4-A，2026-10-05）。
     *
     * 与 [staffingEmployeeController] **分开装配**：它们服务于两组不同资源
     * （`/api/staffing/employees` 与 `/api/staffing/clazzes/{clazzId}/teachings`），
     * 合成一个控制器只会让两处基路径挤在同一个类上。
     */
    @Bean
    @ConditionalOnMissingBean
    fun staffingClazzTeachingController(
        queries: ClazzTeachingQueryService,
    ): ClazzTeachingController = ClazzTeachingController(queries = queries)

    // 这里**刻意不再注册异常映射 Bean**（2026-09-18 统一返回体改造）：
    // 业务异常自带错误码，映射由组合根的 `GlobalExceptionHandler` 一处完成。
    // 每个上下文各留一个 advice，就会出现"同一件事两种状态码/两种错误体"——
    // 那正是本次改造要消掉的债。
}
