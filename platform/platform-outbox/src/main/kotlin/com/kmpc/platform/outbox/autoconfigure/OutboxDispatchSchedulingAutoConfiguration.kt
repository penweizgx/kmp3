package com.kmpc.platform.outbox.autoconfigure

import com.kmpc.platform.outbox.OutboxDispatcher
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.scheduling.annotation.EnableScheduling
import org.springframework.scheduling.annotation.Scheduled

/**
 * 定时投递装配（默认**关闭**）。
 *
 * 只有显式设置 `kmpc.outbox.dispatch.enabled=true` 才注册调度器：
 * 默认关闭可避免"引入依赖即开始后台投递"这类隐式副作用（测试、只读实例、
 * 需要手动控制投递节奏的迁移窗口都受益）。手动触发 / 运维重放走
 * [OutboxDispatcher.dispatchPending]。
 */
@AutoConfiguration
@ConditionalOnProperty(prefix = "kmpc.outbox.dispatch", name = ["enabled"], havingValue = "true")
@EnableScheduling
class OutboxDispatchSchedulingAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    fun outboxDispatchScheduler(dispatcher: OutboxDispatcher): OutboxDispatchScheduler =
        OutboxDispatchScheduler(dispatcher)
}

/**
 * 定时投递壳：只负责按固定间隔调用投递器并把异常挡在调度线程内。
 *
 * 单条投递失败由投递器内部退避重试处理，不会把异常抛到这里；
 * 这里捕获的是存储层异常（如数据库瞬时不可用），下一轮自然会重试。
 */
class OutboxDispatchScheduler(
    private val dispatcher: OutboxDispatcher,
) {

    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(fixedDelayString = "\${kmpc.outbox.dispatch.interval:5s}")
    fun dispatch() {
        try {
            val report = dispatcher.dispatchPending()
            if (report.failed > 0) {
                log.warn("Outbox 本轮新增 {} 条死信（FAILED），需人工检查下游后重放", report.failed)
            }
        } catch (exception: Exception) {
            log.error("Outbox 定时投递异常，将在下一轮重试", exception)
        }
    }
}
