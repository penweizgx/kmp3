package com.kmpc.orgstructure.infrastructure.autoconfigure

import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import com.kmpc.orgstructure.infrastructure.event.TenantNationalCalendarListener
import com.kmpc.orgstructure.infrastructure.persistence.TenantNationalCalendarProjection
import com.kmpc.platform.outbox.OutboxTenantRegistry
import com.kmpc.orgstructure.application.onboarding.HeadquartersProvisioner
import com.kmpc.contracts.port.OnboardingStepReportingPort
import com.kmpc.orgstructure.infrastructure.event.OrgStructureTenantEventListener
import com.kmpc.orgstructure.infrastructure.outbox.OrgStructureEventTypeRegistrar
import com.kmpc.platform.outbox.IdempotentConsumerFactory
import com.kmpc.platform.outbox.OutboxEventTypeRegistrar
import com.kmpc.platform.outbox.TransactionBoundary
import com.kmpc.platform.persistence.tenant.TenantContext
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.context.annotation.Bean

/**
 * 事件相关装配：发件箱类型登记 + `TenantRegisteredEvt` 订阅。
 *
 * 分成独立自动装配类的理由：它**依赖** `platform-outbox` 的 Bean
 * （[OutboxEventTypeRegistrar] 由 `OutboxAutoConfiguration` 收集、[IdempotentConsumerFactory] 由它提供）。
 * 独立成类后，只依赖本模块读侧能力的场景（例如某个仅用 `CalendarQueryPort` 的组合根）
 * 可以用 `@ConditionalOnClass` / 去掉模块依赖的方式回避，而命令面照常可用。
 */
@AutoConfiguration
@ConditionalOnClass(TenantContext::class)
class OrgStructureEventAutoConfiguration {

    /**
     * 登记本上下文写进发件箱的全部事件类型。
     *
     * `OutboxAutoConfiguration` 装配编解码器时会依次调用全部 [OutboxEventTypeRegistrar]，
     * **未登记的事件在写侧快速失败**——这正是我们要的：宁可写不进去，
     * 也不要写进去之后读不出来（后者要等投递时才炸，而数据已经在库里了）。
     */
    @Bean
    @ConditionalOnMissingBean(OrgStructureEventTypeRegistrar::class)
    fun orgStructureEventTypeRegistrar(): OutboxEventTypeRegistrar = OrgStructureEventTypeRegistrar()

    /**
     * 租户注册订阅方（本阶段唯一的事件消费路径）。
     *
     * `TenantRegisteredEvt` 是**平台事件**（走 `p_outbox_event`），由投递器经
     * `ApplicationEventPublisher` 发布；本监听器用 `@EventListener` 同步接收，
     * 内部自己切到 `TenantContext.runWith(event.tenantId)` 再写租户分表。
     */
    @Bean
    @ConditionalOnMissingBean
    fun orgStructureTenantEventListener(
        provisioner: HeadquartersProvisioner,
        stepReporting: OnboardingStepReportingPort,
        idempotentConsumers: IdempotentConsumerFactory,
        transactions: TransactionBoundary,
        projection: ObjectProvider<TenantNationalCalendarProjection>,
        @Value("\${kmpc.persistence.database-isolation.enabled:false}") databaseIsolation: Boolean,
    ): OrgStructureTenantEventListener =
        OrgStructureTenantEventListener(provisioner, stepReporting, idempotentConsumers, transactions, databaseIsolation) {
            projection.ifAvailable?.prepareAll()
        }

    @Bean
    @ConditionalOnProperty(prefix = "kmpc.persistence.database-isolation", name = ["enabled"], havingValue = "true")
    fun tenantNationalCalendarListener(
        registry: OutboxTenantRegistry,
        projection: TenantNationalCalendarProjection,
    ): TenantNationalCalendarListener = TenantNationalCalendarListener(registry, projection)
}
