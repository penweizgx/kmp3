package com.kmpc.platform.domain

import java.time.Instant
import java.util.UUID

/**
 * 领域事件的通用契约。
 *
 * 领域事件表示聚合内已经发生的业务事实，命名必须使用过去式（例如 `ClazzClosedEvt`）。
 * 事件只携带消费方必要的业务数据，不携带聚合引用或框架类型。
 */
interface DomainEvent {
    /** 事件全局唯一标识，用于跨进程幂等消费。 */
    val eventId: UUID

    /** 事件所属聚合标识；平台级事件可返回 null。 */
    val aggregateId: String?

    /** 事件发生时间。 */
    val occurredAt: Instant
}

/**
 * 聚合根统一契约。
 *
 * 聚合根负责维护本聚合的不变量，并且是事务一致性的边界。
 * 实现类应当把状态修改收敛到业务方法内，禁止暴露可变集合或直接赋值状态字段。
 */
interface AggregateRoot {
    /** 聚合根标识；不同聚合可使用不同的稳定业务键。 */
    val id: Long

    /** 乐观锁版本；由持久化层负责递增与并发冲突处理。 */
    val version: Long

    /**
     * 聚合内尚未发布的事件。
     *
     * 事件在业务方法中记录，事务提交前由应用服务或 Outbox 基座读取并持久化。
     */
    val pendingEvents: List<DomainEvent>
}

/**
 * 聚合基类，提供版本管理与事件记录的通用实现。
 *
 * 子类必须通过父类构造函数提供稳定 id；初始版本固定为 `0L`。
 * 事件记录方法 `register` 为 `protected`，保证只有聚合自身能产生领域事件。
 */
abstract class BaseAggregateRoot(
    override val id: Long,
) : AggregateRoot {
    override var version: Long = 0L
        protected set

    private val _pendingEvents = mutableListOf<DomainEvent>()

    override val pendingEvents: List<DomainEvent>
        get() = _pendingEvents.toList()

    /** 记录一个已发生的领域事件。 */
    protected fun register(event: DomainEvent) {
        _pendingEvents += event
    }

    /** 读取并清空待发布事件；只有应用服务/Outbox 基座可以调用。 */
    fun pullPendingEvents(): List<DomainEvent> {
        val events = _pendingEvents.toList()
        _pendingEvents.clear()
        return events
    }

    /** 持久化层成功保存聚合后调用，推进乐观锁版本。 */
    fun markPersisted(nextVersion: Long = version + 1) {
        require(nextVersion > version) { "聚合版本必须单调递增" }
        version = nextVersion
    }

    /**
     * 从持久化快照恢复版本；只允许仓储适配器在 [restore] 路径上调用。
     *
     * 与 [markPersisted] 不同，它不要求单调递增：读取路径重建的是任意历史版本的聚合。
     */
    protected fun restorePersistedVersion(persistedVersion: Long) {
        require(persistedVersion >= 0) { "持久化版本不能为负" }
        version = persistedVersion
    }
}

/**
 * 检查聚合不变量的通用函数。
 *
 * 失败时抛出 [InvariantViolationException]，避免各领域定义重复的 check 语义。
 * 可选传入 [messageKey] 与 [messageArgs] 供边界层按请求语言解析国际化文案；
 * 未提供时默认语言沿用 [message]，其他语言回退到 `INVARIANT_VIOLATED` 通用国际化文案。
 */
fun requireInvariant(
    condition: Boolean,
    message: String,
    messageKey: String? = null,
    vararg messageArgs: Any,
) {
    if (!condition) throw InvariantViolationException(message, messageKey, messageArgs)
}

/** 聚合不变量被破坏时抛出的领域异常。 */
class InvariantViolationException(
    message: String,
    /** 可选国际化消息键（纯字符串，领域层不依赖 Spring）。 */
    val messageKey: String? = null,
    /** 与 [messageKey] 配套的占位符参数。 */
    val messageArgs: Array<out Any> = emptyArray(),
) : RuntimeException(message)
