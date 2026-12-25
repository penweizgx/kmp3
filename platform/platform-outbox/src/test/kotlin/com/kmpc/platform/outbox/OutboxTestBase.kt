package com.kmpc.platform.outbox

import com.kmpc.platform.domain.DomainEvent
import com.kmpc.platform.outbox.codec.JacksonOutboxEventCodec
import com.kmpc.platform.outbox.jpa.DefaultOutboxDispatcher
import com.kmpc.platform.outbox.jpa.JpaOutboxRecorder
import com.kmpc.platform.outbox.jpa.OutboxTenantHintIndex
import com.kmpc.platform.outbox.jpa.PlatformOutboxEventStore
import com.kmpc.platform.outbox.jpa.TenantOutboxEventStore
import com.kmpc.platform.persistence.tenant.TenantContext
import com.kmpc.platform.testing.MySqlTestSupport
import jakarta.persistence.EntityManager
import jakarta.persistence.Query
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.assertTrue

/**
 * 可推进的时钟。
 *
 * 退避重试与僵尸抢占回收都依赖"现在"，用固定时钟让这些时间语义可确定性断言，
 * 不靠 `Thread.sleep`（既慢又不稳）。
 */
class MutableClock(
    private var current: Instant,
) : Clock() {

    override fun instant(): Instant = current
    override fun getZone(): ZoneId = ZoneOffset.UTC
    override fun withZone(zone: ZoneId): Clock = this

    /** 推进时间。 */
    fun advance(duration: Duration) {
        current = current.plus(duration)
    }

    companion object {
        fun at(instant: Instant): MutableClock = MutableClock(instant)

        /**
         * 本模块测试时钟相对**真实时钟**的领先量。
         *
         * 为什么必须领先（不是随手挑的偏移）：本模块测试写入的不是私有数据，而是 `kmp5` 库里
         * **别的进程也会扫的共享表**——全局表 `p_outbox_event` / `p_outbox_tenant_hint`
         * 与测试租户分表 `t_outbox_event_9000101/9000102`。按 [docs/RUNBOOK.md] 启动的开发实例
         * （`kmpc.outbox.dispatch.enabled=true`）每 5s 用**真实时钟**扫同一批表：
         *   * 记录的 `next_retry_at` 若 <= 真实现在，外部实例就会抢占它；
         *   * 它认不出测试事件类型（`test.order.placed`），于是走失败退避分支，
         *     把 `next_retry_at` 改写成"真实现在 + 5s"，并把 `retry_count` 加一；
         *   * 这个时刻**测试时钟永远到不了**（曾经的固定基准 2026-09-16T08:00Z 比真实时间早一天），
         *     于是受害者用例随机见到"少捞到一条"：`report.sent` 少一、
         *     `findClaimable` 为空、`reportB!!` 抛 NPE、`[SENT]` 变 `[PENDING]`。
         * 领先一个安全裕度后，测试记录的 `next_retry_at` / `locked_at` 在真实时钟看来都在未来，
         * 外部实例既不能抢占、也不会认为 `SENDING` 已僵尸化；测试自身仍只用同一个时钟推进，
         * 断言语义（含"`next_retry_at` 恰好等于现在即可投递"的边界）完全不变。
         *
         * 该性质的守卫见 `OutboxSharedTableIsolationTest`：真实时钟的外部投递器不得认领本模块记录。
         */
        val TEST_CLOCK_LEAD: Duration = Duration.ofHours(1)

        /**
         * 建立本模块的测试时钟：真实现在（截到微秒，与 `datetime(6)` 精度一致）+ [TEST_CLOCK_LEAD]。
         *
         * 基准取自真实现在而不是写死的常量：常量会随真实时间流逝在过去"过期"
         * （原基准 2026-09-16T08:00Z 就是这样失效的），相对偏移则一直有效。
         */
        fun leadingRealClock(lead: Duration = TEST_CLOCK_LEAD): MutableClock =
            at(Instant.now().truncatedTo(ChronoUnit.MICROS).plus(lead))
    }
}

/**
 * 可编程的事件发布端口：记录投递内容、按需注入失败、支持在"投递进行中"插入回调
 * （用于模拟两个投递器实例交错的场景）。
 */
class RecordingEventPublisher : EventPublisher {

    /** 已成功投递的事件（按投递顺序）。 */
    val published = mutableListOf<DomainEvent>()

    /** 每次投递尝试（含失败的）都会被记录，用于断言重试次数。 */
    val attempts = mutableListOf<String>()

    /** 非空时所有投递都失败。 */
    var failWith: Exception? = null

    /** 投递过程中的钩子（在失败判定之前执行）。 */
    var onPublish: ((DomainEvent) -> Unit)? = null

    override fun publish(event: DomainEvent) {
        attempts += event.eventId.toString()
        onPublish?.invoke(event)
        failWith?.let { throw it }
        published += event
    }

    /** 已投递事件类型名顺序。 */
    fun publishedTypes(): List<String> = published.map { it::class.simpleName ?: "?" }
}

/**
 * Outbox 测试基类：装配真实 MySQL + Hibernate + Druid 租户改写全链路，
 * 并提供"自建投递器/写入端"的工厂方法（测试需要控制时钟、批次参数与锁令牌）。
 */
@SpringBootTest(classes = [OutboxTestApplication::class])
@ExtendWith(OutboxFailureDiagnostics::class)
abstract class OutboxTestBase {

    @Autowired
    protected lateinit var dataSource: DataSource

    @Autowired
    protected lateinit var transactionManager: PlatformTransactionManager

    @Autowired
    protected lateinit var tenantStore: TenantOutboxEventStore

    @Autowired
    protected lateinit var platformStore: PlatformOutboxEventStore

    @Autowired
    protected lateinit var hints: OutboxTenantHintIndex

    @Autowired
    protected lateinit var codec: JacksonOutboxEventCodec

    @Autowired
    protected lateinit var deduplication: EventDeduplicationStore

    /** 共享 `EntityManager`（由 Outbox 自动装配注册），供测试经 JPQL 改状态。 */
    @Autowired
    protected lateinit var entityManager: EntityManager

    protected lateinit var transactions: TransactionBoundary

    protected lateinit var clock: MutableClock

    @BeforeEach
    fun prepareOutboxTest() {
        OutboxTestSchema.prepare(dataSource)
        TenantContext.clear()
        transactions = SpringTransactionBoundary(TransactionTemplate(transactionManager))
        // 测试时钟刻意领先真实时钟：同库可能同时跑着开发实例的定时投递器（见 MutableClock.TEST_CLOCK_LEAD）
        clock = MutableClock.leadingRealClock()
    }

    @AfterEach
    fun clearOutboxTestContext() {
        TenantContext.clear()
        // 模版表只用于 validate 与克隆分表：一旦有数据，说明某条 SQL 漏过了租户改写
        OutboxTestSchema.assertTemplatesEmpty(dataSource)
    }

    /** 默认参数：较小批次 + 便于断言的退避与僵尸阈值。 */
    protected fun dispatchProperties(): OutboxDispatchProperties = OutboxDispatchProperties().apply {
        batchSize = 100
        maxRetries = 3
        baseBackoff = Duration.ofSeconds(10)
        maxBackoff = Duration.ofMinutes(5)
        staleClaimTimeout = Duration.ofMinutes(2)
    }

    /** 写入端：使用测试时钟。 */
    protected fun recorder(
        eventCodec: OutboxEventCodec = codec,
    ): OutboxRecorder = JpaOutboxRecorder(tenantStore, platformStore, hints, eventCodec, clock)

    /** 投递器：可指定发布端口、参数与锁令牌（模拟不同实例）。 */
    protected fun dispatcher(
        publisher: EventPublisher,
        properties: OutboxDispatchProperties = dispatchProperties(),
        lockToken: String = "test-" + UUID.randomUUID(),
        clock: Clock = this.clock,
    ): OutboxDispatcher = DefaultOutboxDispatcher(
        platformStore = platformStore,
        tenantStore = tenantStore,
        hints = hints,
        codec = codec,
        publisher = publisher,
        transactions = transactions,
        properties = properties,
        clock = clock,
        lockToken = lockToken,
    )

    /**
     * 反复投递直到"没有待投递事件"（带上限），并断言在上限内收敛。
     *
     * 为什么不写 `repeat(n) { dispatchPending() }`：同聚合保序投递下"每轮只推进最早一条"，
     * 需要几轮取决于事件条数；写死轮次的用例一旦某轮少捞到一条就随机报红，
     * 而报出来的现象（"顺序不对""状态不是 SENT"）离原因很远。这里改为"投递到无事可做"，
     * 并把上限显式断言出来——既不依赖轮次魔法，也不会掩盖"永远投不完"的真实缺陷。
     */
    protected fun dispatchUntilSettled(
        dispatcher: OutboxDispatcher,
        maxRounds: Int = 10,
    ): DispatchReport {
        var total = DispatchReport.EMPTY
        var round = 0
        while (true) {
            val report = dispatcher.dispatchPending()
            total += report
            round++
            if (report.claimed == 0 && report.skippedForOrdering == 0) return total
            assertTrue(
                round < maxRounds,
                "投递在 $maxRounds 轮内没有收敛（最后一轮：$report）；" +
                    "要么下游始终失败，要么存在永远无法结算的记录",
            )
        }
    }

    /** 在一个独立事务中执行并提交。 */
    protected fun <T> inTransaction(block: () -> T): T {
        val template = TransactionTemplate(transactionManager)
        return template.execute { block() }!!
    }

    /** 在一个独立事务中执行并回滚。 */
    protected fun rollbackTransaction(block: () -> Unit) {
        val template = TransactionTemplate(transactionManager)
        template.execute { status ->
            block()
            status.setRollbackOnly()
        }
    }

    /** 断言物理表中的行数。返回 [Int]，避免与断言的整型字面量发生 Long/Int 静默不等。 */
    protected fun rowCount(table: String, where: String = "1 = 1"): Int =
        OutboxTestSchema.count(dataSource, table, where).toInt()

    /**
     * 平台发件箱表里**属于本模块测试**的行数（按事件类型认领）。
     *
     * 平台表是同库其他写入者共用的（开发实例写的是生产类型名），所以本模块的用例
     * 不能对平台表做整表计数——那会把"别人此刻有没有写"变成自己的红。
     */
    protected fun modulePlatformOutboxCount(where: String = "1 = 1"): Int =
        rowCount(OutboxTestSchema.PLATFORM_OUTBOX, "(${OutboxTestSchema.EVENT_TYPE_PREDICATE}) AND ($where)")

    /** 平台去重表里属于本模块测试的行数（按消费方名字认领）。 */
    protected fun modulePlatformConsumedCount(where: String = "1 = 1"): Int =
        rowCount(OutboxTestSchema.PLATFORM_CONSUMED, "(${OutboxTestSchema.CONSUMER_PREDICATE}) AND ($where)")

    /** 全局提示表里属于本模块测试租户的行数。 */
    protected fun moduleHintCount(where: String = "1 = 1"): Int =
        rowCount(OutboxTestSchema.TENANT_HINT, "(${OutboxTestSchema.TENANT_PREDICATE}) AND ($where)")

    /**
     * 同库**其他写入者**此刻登记的租户通道数（提示表里不属于本模块测试租户的租户数）。
     *
     * 投递器按提示表枚举通道（`findActiveTenants` 取 `distinct tenant_id`），无法按写入者过滤，
     * 因此断言 `DispatchReport.tenantLanes` 的**精确值**时必须把别人的通道显式计入：
     * 只算本模块的通道数会让断言随"开发实例此刻有没有登记租户"漂移。
     * 这也是清场收窄之后才需要显式处理的事——原先清场把整张提示表删空，等于把别人的通道也一起抹掉。
     *
     * 残余竞态（已知、窗口极小）：本方法读数与投递器枚举之间若恰好有别人写入提示行，
     * 精确断言仍可能红。那种情况是"测试运行期间有人在用实例"，属于共享库的既定前提（见 RUNBOOK）。
     */
    protected fun foreignTenantLanes(): Int = OutboxTestSchema.queryStrings(
        dataSource,
        "SELECT DISTINCT tenant_id FROM ${OutboxTestSchema.TENANT_HINT} " +
            // 租户编号列是 bigint：数字字面量不加引号（与 OutboxTestSchema 的判据同口径）
            "WHERE tenant_id NOT IN (${OutboxTestSchema.TENANTS.joinToString(", ")})",
    ).size

    /**
     * 在指定租户上下文里用 JPQL 批量改状态（构造僵尸抢占、死信、重复投递等场景）。
     *
     * 时间参数刻意走 Hibernate 绑定而不是原生 JDBC：两者对 `Instant` 的时区处理不同
     * （生产用 `hibernate.jdbc.time_zone=UTC`），只有同一套绑定才能保证断言反映真实语义。
     */
    protected fun jpqlUpdate(tenantId: Long?, jpql: String, bind: (Query) -> Unit = {}) {
        inTransaction {
            val run: () -> Unit = {
                val query = entityManager.createQuery(jpql)
                bind(query)
                query.executeUpdate()
            }
            if (tenantId == null) run() else TenantContext.runWith(tenantId) { run() }
        }
    }

    companion object {
        /**
         * 套件结束后清空测试数据。
         *
         * 测试库就是开发库（同一个 `kmp5`）：`@BeforeEach` 只保证"每次运行前干净"，
         * 若不在结束时收拾，最后一次用例的数据会留在库里——开发环境若开启定时投递，
         * 平台表里的测试残留会被真实投递器捡走。因此类结束后再清一遍。
         *
         * 清场**只删本模块自己的行**（[OutboxTestSchema.deleteModuleRows]）：同库其他写入者
         * （开发实例、其他模块的并发测试）在平台表里的行必须原样保留，否则提示行被删会让
         * 实例对该租户静默漏投、死信被删则再也无法 `requeue`（AGENTS.md：平台表里的业务数据
         * 不得被测试整表清空）。
         */
        @JvmStatic
        @AfterAll
        fun cleanUpAfterSuite() {
            MySqlTestSupport.openConnection().use { connection ->
                OutboxTestSchema.cleanUpAfterSuite(connection)
            }
        }
    }
}
