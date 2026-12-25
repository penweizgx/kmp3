package com.kmpc.platform.outbox.jpa

import com.kmpc.platform.domain.DomainEvent
import com.kmpc.platform.outbox.OutboxChannel
import com.kmpc.platform.outbox.OutboxEventCodec
import com.kmpc.platform.outbox.OutboxRecorder
import com.kmpc.platform.outbox.OutboxRouting
import com.kmpc.platform.persistence.tenant.TenantContext
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.time.Clock
import java.time.Instant

/**
 * 发件箱写入端（JPA 实现）。AD-3「领域事件与状态变更同事务落库」的落地点。
 *
 * 写入前显式检查"当前是否有活动事务"，而不是依赖 `@Transactional(MANDATORY)` 注解：
 * Kotlin 类与方法默认 final，CGLIB 代理无法拦截（同 `WithoutTenantRoutingAspectTest` 的约束），
 * 显式检查在任何调用路径上都成立，也让失败信息直接指向"事件会丢发"这一后果。
 *
 * 平台与租户事件分别写入各自事务内的发件箱。
 */
class JpaOutboxRecorder(
    private val tenantStore: TenantOutboxEventStore,
    private val platformStore: PlatformOutboxEventStore,
    private val hints: OutboxTenantHintIndex?,
    private val codec: OutboxEventCodec,
    private val clock: Clock = Clock.systemUTC(),
) : OutboxRecorder {

    override fun record(events: List<DomainEvent>) = record(events, null)

    override fun recordPlatform(events: List<DomainEvent>) = record(events, OutboxChannel.PLATFORM)

    private fun record(events: List<DomainEvent>, channel: OutboxChannel?) {
        if (events.isEmpty()) return

        check(TransactionSynchronizationManager.isActualTransactionActive()) {
            "OutboxRecorder.record 必须在业务事务内调用：事件必须与聚合状态同事务提交，" +
                "否则事务回滚后事件仍会流出（V1 afterCommit 缺陷的根因）"
        }

        val now = Instant.now(clock)
        var wroteTenant = false
        var wrotePlatform = false

        for (event in events) {
            val encoded = codec.encode(event)
            when (channel ?: OutboxRouting.channelOf(event)) {
                OutboxChannel.PLATFORM -> {
                    check(platformStore.isJoinedToTransaction()) { "平台事件需要平台库事务" }
                    platformStore.insert(event, encoded, now)
                    wrotePlatform = true
                }

                OutboxChannel.TENANT -> {
                    // 租户事件缺上下文时快速失败，绝不允许落到平台表
                    val tenantId = TenantContext.require()
                    check(tenantStore.isJoinedToTransaction()) { "租户事件需要租户库事务" }
                    tenantStore.insert(event, encoded, now)
                    hints?.recordPending(event.eventId.toString(), tenantId, now)
                    wroteTenant = true
                }
            }
        }

        // 必须在此刻刷出：租户上下文由调用方（runWith 块）持有，等到事务提交时上下文已恢复，
        // 改写将拿不到租户后缀并以 TenantContextMissingException 在提交阶段失败。
        if (wroteTenant) tenantStore.flush()
        if (wrotePlatform) platformStore.flush()
    }
}
