package com.kmpc.platformtenant.api

import com.kmpc.platformtenant.application.OnboardingCommandHandler
import com.kmpc.platformtenant.application.PlatformMigrationService
import com.kmpc.platformtenant.application.TenantQueryService
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication
import org.springframework.context.annotation.Bean

/**
 * `platform-tenant` 入站 REST 适配器自动装配；放在 `api` 层以避免触发 `infrastructure ↛ api` 守卫（ADR-0006）。
 * 使用 `afterName` 字符串声明顺序，且不注册本地 `@RestControllerAdvice`（统一由组合根 `GlobalExceptionHandler` 处理）。
 * 详见 `docs/backend/design-notes/platform-tenant.md`。
 */
@AutoConfiguration(
    afterName = ["com.kmpc.platformtenant.infrastructure.autoconfigure.PlatformTenantAutoConfiguration"],
)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
class PlatformTenantApiAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    fun onboardingController(
        commandHandler: OnboardingCommandHandler,
        queryService: TenantQueryService,
    ): OnboardingController = OnboardingController(commandHandler, queryService)

    @Bean
    @ConditionalOnMissingBean
    fun tenantQueryController(queryService: TenantQueryService): TenantQueryController =
        TenantQueryController(queryService)

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnBean(PlatformMigrationService::class)
    fun platformMigrationController(
        migrationService: PlatformMigrationService,
    ): PlatformMigrationController = PlatformMigrationController(migrationService)
}
