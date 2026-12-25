package com.kmpc.platform.domain

import java.util.concurrent.ConcurrentHashMap
import kotlin.reflect.KClass

/**
 * 命令表示调用方对系统发出的业务意图，且尚未改变系统状态。
 *
 * 命令必须指向单个聚合；如果一个请求需要修改多个聚合，应拆成多个命令，
 * 并通过领域事件和流程管理器串联。
 */
interface Command {
    /** 命令类型，用于命令总线路由和诊断日志。 */
    val type: String
        get() = this::class.simpleName ?: this::class.toString()
}

/**
 * 命令处理结果。
 *
 * [aggregateId] 用于返回目标聚合标识；[events] 表示同事务内产生的领域事件，
 * 应用服务可将其交给 Outbox 持久化。
 */
data class CommandResult(
    val aggregateId: String?,
    val events: List<DomainEvent> = emptyList(),
)

/**
 * 命令处理器契约。
 *
 * 每个命令类型只能有一个处理器，避免应用层出现隐式分支。
 */
fun interface CommandHandler<C : Command> {
    fun handle(command: C): CommandResult
}

/**
 * 进程内命令总线契约。
 *
 * 平台层只定义契约，不绑定 Spring；组合根可以选择同步实现，
 * 后续接入事务、审计、鉴权和重试策略时不需要改动领域代码。
 */
interface CommandBus {
    /** 注册命令处理器；重复注册同一命令类型表示组合根装配错误。 */
    fun <C : Command> register(type: KClass<C>, handler: CommandHandler<C>)

    /** 分发命令并返回处理结果。 */
    fun dispatch(command: Command): CommandResult
}

/**
 * 线程安全、同步执行的命令总线默认实现。
 *
 * 该实现刻意保持无框架依赖，用于领域服务单元测试与早期模块开发；
 * Spring 组合根可以在后续替换为支持事务边界的适配器。
 */
class SynchronousCommandBus : CommandBus {
    private val handlers = ConcurrentHashMap<KClass<out Command>, CommandHandler<out Command>>()

    override fun <C : Command> register(type: KClass<C>, handler: CommandHandler<C>) {
        val previous = handlers.putIfAbsent(type, handler)
        require(previous == null) { "命令处理器重复注册: ${type.simpleName}" }
    }

    @Suppress("UNCHECKED_CAST")
    override fun dispatch(command: Command): CommandResult {
        val handler = handlers[command::class]
            ?: throw CommandHandlerNotFoundException(command::class)
        return (handler as CommandHandler<Command>).handle(command)
    }
}

/** 找不到命令处理器时抛出的异常。 */
class CommandHandlerNotFoundException(type: KClass<out Command>) :
    RuntimeException("未注册命令处理器: ${type.simpleName}")
