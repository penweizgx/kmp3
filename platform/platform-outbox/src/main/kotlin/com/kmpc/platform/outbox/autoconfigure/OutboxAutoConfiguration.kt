package com.kmpc.platform.outbox.autoconfigure

import com.kmpc.platform.domain.DomainEvent
import com.kmpc.platform.outbox.EventDeduplicationStore
import com.kmpc.platform.outbox.EventPublisher
import com.kmpc.platform.outbox.IdempotentConsumerFactory
import com.kmpc.platform.outbox.OutboxDispatchProperties
import com.kmpc.platform.outbox.OutboxDispatcher
import com.kmpc.platform.outbox.OutboxEventTypeRegistrar
import com.kmpc.platform.outbox.OutboxRecorder
import com.kmpc.platform.outbox.OutboxTenantRegistry
import com.kmpc.platform.outbox.SpringTransactionBoundary
import com.kmpc.platform.outbox.TransactionBoundary
import com.kmpc.platform.outbox.codec.JacksonOutboxEventCodec
import com.kmpc.platform.outbox.jpa.DefaultOutboxDispatcher
import com.kmpc.platform.outbox.jpa.JpaOutboxRecorder
import com.kmpc.platform.outbox.jpa.OutboxEventDeduplicationStore
import com.kmpc.platform.outbox.jpa.OutboxTenantHintIndex
import com.kmpc.platform.outbox.jpa.PlatformConsumedEventStore
import com.kmpc.platform.outbox.jpa.PlatformOutboxEventStore
import com.kmpc.platform.outbox.jpa.TenantConsumedEventStore
import com.kmpc.platform.outbox.jpa.TenantOutboxEventStore
import jakarta.persistence.EntityManager
import java.time.Instant
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.ApplicationEventPublisher
import org.springframework.context.annotation.Bean
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate

/** 装配平台与租户各自的存储、事务及消费去重。 */
@AutoConfiguration
@ConditionalOnClass(EntityManager::class, DomainEvent::class)
@EnableConfigurationProperties(OutboxDispatchProperties::class)
class OutboxAutoConfiguration {

    /**
     * 事件编解码器：装配后立即应用全部 [OutboxEventTypeRegistrar] 贡献者。
     *
     * 未注册任何事件类型时编解码器仍可用，但写入会快速失败（这是刻意的：
     * 未注册的事件无法保证落库后可读）。
     */
    @Bean
    @ConditionalOnMissingBean
    fun outboxEventCodec(registrars: ObjectProvider<OutboxEventTypeRegistrar>): JacksonOutboxEventCodec {
        val codec = JacksonOutboxEventCodec()
        registrars.orderedStream().forEach { it.register(codec) }
        return codec
    }

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnProperty(prefix = "kmpc.persistence.database-isolation", name = ["enabled"], havingValue = "false", matchIfMissing = true)
    fun outboxTenantHintIndex(@Qualifier("platformEntityManager") entityManager: EntityManager): OutboxTenantHintIndex =
        OutboxTenantHintIndex(entityManager)

    @Bean
    @ConditionalOnMissingBean
    fun tenantOutboxEventStore(
        @Qualifier("tenantEntityManager") entityManager: EntityManager,
        hints: ObjectProvider<OutboxTenantHintIndex>,
    ): TenantOutboxEventStore = TenantOutboxEventStore(entityManager, hints.ifAvailable)

    @Bean
    @ConditionalOnMissingBean
    fun platformOutboxEventStore(@Qualifier("platformEntityManager") entityManager: EntityManager): PlatformOutboxEventStore =
        PlatformOutboxEventStore(entityManager)

    @Bean
    @ConditionalOnMissingBean
    fun tenantConsumedEventStore(@Qualifier("tenantEntityManager") entityManager: EntityManager): TenantConsumedEventStore =
        TenantConsumedEventStore(entityManager)

    @Bean
    @ConditionalOnMissingBean
    fun platformConsumedEventStore(@Qualifier("platformEntityManager") entityManager: EntityManager): PlatformConsumedEventStore =
        PlatformConsumedEventStore(entityManager)

    @Bean
    @ConditionalOnMissingBean
    fun outboxEventDeduplicationStore(
        tenantStore: TenantConsumedEventStore,
        platformStore: PlatformConsumedEventStore,
    ): EventDeduplicationStore = OutboxEventDeduplicationStore(tenantStore, platformStore)

    @Bean
    @ConditionalOnMissingBean
    fun outboxTransactionBoundary(@Qualifier("platformTransactionManager") transactionManager: PlatformTransactionManager): TransactionBoundary =
        SpringTransactionBoundary(TransactionTemplate(transactionManager))

    /** 写入端：必须与业务写在同一事务内调用。 */
    @Bean
    @ConditionalOnMissingBean
    fun outboxRecorder(
        tenantStore: TenantOutboxEventStore,
        platformStore: PlatformOutboxEventStore,
        hints: ObjectProvider<OutboxTenantHintIndex>,
        codec: JacksonOutboxEventCodec,
    ): OutboxRecorder = JpaOutboxRecorder(tenantStore, platformStore, hints.ifAvailable, codec)

    /** 进程内发布端口：单体部署下就是 Spring 事件总线（AD-1 立场，跨进程投递预留）。 */
    @Bean
    @ConditionalOnMissingBean
    fun inProcessEventPublisher(applicationEventPublisher: ApplicationEventPublisher): EventPublisher =
        EventPublisher { event -> applicationEventPublisher.publishEvent(event) }

    @Bean
    @ConditionalOnMissingBean
    fun outboxDispatcher(
        platformStore: PlatformOutboxEventStore,
        tenantStore: TenantOutboxEventStore,
        hints: ObjectProvider<OutboxTenantHintIndex>,
        codec: JacksonOutboxEventCodec,
        publisher: EventPublisher,
        transactions: TransactionBoundary,
        @Qualifier("tenantTransactionManager") tenantTransactionManager: PlatformTransactionManager,
        tenantRegistry: ObjectProvider<OutboxTenantRegistry>,
        @Value("\${kmpc.persistence.database-isolation.enabled:false}") split: Boolean,
        properties: OutboxDispatchProperties,
    ): OutboxDispatcher = DefaultOutboxDispatcher(
        platformStore = platformStore,
        tenantStore = tenantStore,
        hints = hints.ifAvailable,
        codec = codec,
        publisher = publisher,
        transactions = transactions,
        properties = properties,
        tenantTransactions = SpringTransactionBoundary(TransactionTemplate(tenantTransactionManager)),
        tenantRegistry = if (split) tenantRegistry.getObject() else null,
    )

    @Bean
    @ConditionalOnMissingBean
    fun idempotentConsumerFactory(
        deduplication: EventDeduplicationStore,
        transactions: TransactionBoundary,
        @Qualifier("tenantTransactionManager") tenantTransactionManager: PlatformTransactionManager,
        tenantStore: TenantConsumedEventStore,
        platformStore: PlatformConsumedEventStore,
        @Value("\${kmpc.persistence.database-isolation.enabled:false}") split: Boolean,
    ): IdempotentConsumerFactory = IdempotentConsumerFactory(
        deduplication = deduplication,
        transactions = transactions,
        tenantDeduplication = EventDeduplicationStore { event, consumer ->
            tenantStore.markConsumed(event.eventId.toString(), consumer, Instant.now())
        },
        platformDeduplication = EventDeduplicationStore { event, consumer ->
            platformStore.markConsumed(event.eventId.toString(), consumer, Instant.now())
        },
        tenantTransactions = SpringTransactionBoundary(TransactionTemplate(tenantTransactionManager)),
        explicitScopeRequired = split,
    )
}
