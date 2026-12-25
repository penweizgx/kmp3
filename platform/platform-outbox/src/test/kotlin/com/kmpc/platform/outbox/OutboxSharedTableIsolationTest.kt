package com.kmpc.platform.outbox

import com.kmpc.platform.persistence.tenant.TenantContext
import com.kmpc.platform.testing.MySqlTestSupport
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * 与"同库运行的外部写入者"的**双向**隔离守卫。
 *
 * 背景（一次真实随机红灯的根因）：本模块测试与开发实例共用同一个 `kmp5` 库的共享表——
 * 全局表 `p_outbox_event` / `p_outbox_tenant_hint` 与测试租户分表 `t_outbox_event_9000101/9000102`。
 * 按 [docs/RUNBOOK.md] 启动的开发实例（`kmpc.outbox.dispatch.enabled=true`）每 5s 用**真实时钟**
 * 扫同一批表，会把本模块刚写入的记录抢走；它认不出测试事件类型，于是走失败退避分支，
 * 把 `next_retry_at` 改写成"真实现在 + 5s"（测试时钟永远到不了）、`retry_count` 加一。
 * 受害者用例随机见到"少捞到一条"：`report.sent` 少一、`reportB!!` 抛 NPE、`[SENT]` 变 `[PENDING]`。
 *
 * 本类守两条方向：
 * 1. **外部写入者 → 测试**（`真实时钟的外部投递实例无法认领本模块测试写入的记录`）：
 *    测试时钟领先真实时钟（[MutableClock.TEST_CLOCK_LEAD]），因此外部实例在真实时钟下
 *    既不认为记录到期、也不认为 `SENDING` 已僵尸化，一条都抢不走；同时本模块自己的投递器
 *    仍照常投递（隔离不是靠"把记录冻住"）。用真实时钟的投递器**在进程内**扮演那个外部实例，
 *    不依赖本机是否真的跑着实例，也不 sleep。
 * 2. **测试 → 外部写入者**（`清场只删本模块自己的行`）：清场按"本模块自己的行"收窄
 *    （见 [OutboxTestSchema] 的说明），不得删掉实例的死信或某租户的提示行——提示行被删会让
 *    实例对该租户**静默漏投**。这条方向没有"时钟"可用，只能靠"造出别人的行 → 清场 → 断言还在"
 *    来做确定性判据（对照：把清场改回整表清理即确定性报红）。
 */
class OutboxSharedTableIsolationTest : OutboxTestBase() {

    @Test
    fun `真实时钟的外部投递实例无法认领本模块测试写入的记录`() {
        assertTrue(
            clock.instant().isAfter(Instant.now()),
            "隔离前提被破坏：测试时钟必须领先真实时钟（外部实例用真实时钟投递）。" +
                "当前测试时钟=${clock.instant()}，真实时钟=${Instant.now()}",
        )
        // 同库别人的租户通道：提示表是全局表，外部实例（与本模块投递器）都会枚举到，断言里必须显式计入
        val foreignLanes = foreignTenantLanes()

        val tenantEvent = OrderPlacedEvt(aggregateId = "order-1")
        val platformEvent = TenantRegisteredEvt()
        inTransaction {
            recorder().record(listOf(platformEvent))
            TenantContext.runWith(OutboxTestSchema.TENANT_A) { recorder().record(listOf(tenantEvent)) }
        }

        // 扮演外部实例：真实时钟 + 生产同款锁令牌前缀（DefaultOutboxDispatcher 的 dispatcher-<uuid>）。
        // 探两个时刻：①"就是现在"；②"这份用例跑完之后的某一跳"——外部实例是每 5s 一跳的常驻调度器，
        // 只探①会漏掉"领先量太小、几秒后就被抢走"的退化（探针越远，判据越严）。
        val nowReport = externalDispatch(Clock.systemUTC())
        assertEquals(
            1 + foreignLanes,
            nowReport.tenantLanes,
            "外部实例确实扫到了本模块测试的租户通道（守卫不能是空转）：$nowReport",
        )
        assertEquals(0, nowReport.claimed, "外部实例必须一条都抢不到：$nowReport")

        // 探测时刻取"真实现在 + 3 分钟"：超过它仍抢不到，才算领先量足以覆盖
        // 外部实例的后续跳数与其 2 分钟僵尸抢占阈值
        val laterReport = externalDispatch(Clock.fixed(Instant.now().plus(PROBE_AHEAD), ZoneOffset.UTC))
        assertEquals(
            0,
            laterReport.claimed,
            "领先量不足以隔离：外部实例在 ${PROBE_AHEAD.toMinutes()} 分钟后仍能抢到本模块测试的记录。" +
                "测试时钟必须显著领先真实时钟（见 MutableClock.TEST_CLOCK_LEAD）：$laterReport",
        )
        assertEquals(0, laterReport.retried, "连『改写重试计数』都不允许发生")

        assertEquals(
            listOf("PENDING"),
            OutboxTestSchema.queryStrings(dataSource, "SELECT status FROM ${OutboxTestSchema.OUTBOX_A}"),
            "租户记录必须原封不动留在 PENDING",
        )
        assertEquals(
            listOf("PENDING"),
            OutboxTestSchema.queryStrings(
                dataSource,
                "SELECT status FROM p_outbox_event WHERE ${OutboxTestSchema.EVENT_TYPE_PREDICATE}",
            ),
            "平台记录必须原封不动留在 PENDING",
        )
        assertEquals(1, rowCount("${OutboxTestSchema.OUTBOX_A}", "locked_by IS NULL"))
        assertEquals(0, rowCount("${OutboxTestSchema.OUTBOX_A}", "retry_count <> 0"), "重试计数不得被外部改动")
        assertEquals(0, rowCount("${OutboxTestSchema.OUTBOX_A}", "last_error IS NOT NULL"))
        assertEquals(1, moduleHintCount(), "提示行必须保留：本模块投递器还要靠它枚举租户")

        // 隔离没有把记录冻住：本模块自己的投递器（测试时钟）仍须在同一轮内两条通道各投一条
        val mine = dispatcher(RecordingEventPublisher()).dispatchPending()
        assertEquals(2, mine.sent, "本模块自己的投递器必须照常投递：$mine")
        assertEquals(
            1 + foreignLanes,
            mine.tenantLanes,
            "本用例只有租户 A 有待投递事件，应扫到一条租户通道（同库其他写入者另有 $foreignLanes 条）：$mine",
        )
        assertEquals(0, rowCount("${OutboxTestSchema.OUTBOX_A}", "status <> 'SENT'"))
        assertEquals(0, modulePlatformOutboxCount("status <> 'SENT'"))
    }

    /**
     * 清场**只删本模块自己的行**：同库其他写入者的死信、去重行、租户提示行必须原样保留。
     *
     * 这条是"收窄清场"的确定性判据——没有它，"不误删别人的数据"就只是注释里的承诺。
     * 用例自己造"别人的行"（不依赖本机是否真的跑着开发实例），结束后按需清理。
     */
    @Test
    fun `清场只删本模块自己的行不动同库其他写入者的数据`() {
        try {
            // 先删一遍：本用例上一次失败时也会留下自己造的外来行（固定 id），不先清就会撞主键
            deleteForeignRows()
            seedForeignRows()
            seedModuleRows()

            // 前置自检：四类行都真的造出来了，否则后面的"还在"断言就是空转
            assertEquals(1, foreignPlatformOutboxRows(), "前置数据没造出来：别人的平台发件箱行")
            assertEquals(1, foreignPlatformConsumedRows(), "前置数据没造出来：别人的平台去重行")
            assertEquals(1, foreignHintRows(), "前置数据没造出来：别人的租户提示行")
            assertEquals(1, modulePlatformOutboxCount(), "前置数据没造出来：本模块平台发件箱行")
            assertEquals(1, modulePlatformConsumedCount(), "前置数据没造出来：本模块平台去重行")
            assertEquals(1, moduleHintCount(), "前置数据没造出来：本模块租户提示行")
            assertEquals(1, rowCount(OutboxTestSchema.OUTBOX_A), "前置数据没造出来：本模块租户分表行")

            // 跑一遍与 @BeforeEach 完全相同的清场（相当于"下一个用例前的准备"）
            OutboxTestSchema.prepare(dataSource)

            assertEquals(
                1,
                foreignPlatformOutboxRows(),
                "清场删掉了别人的平台发件箱行：实例的死信被删就再也无法 requeue（AGENTS.md：平台表业务数据不得整表清空）",
            )
            assertEquals(1, foreignPlatformConsumedRows(), "清场删掉了别人的平台去重行")
            assertEquals(
                1,
                foreignHintRows(),
                "清场删掉了别人的租户提示行：提示行是投递器发现该租户的唯一依据，删掉会让它的未投递事件静默漏投",
            )

            assertEquals(0, modulePlatformOutboxCount(), "本模块自己的平台发件箱行没清掉（用例间会串状态）")
            assertEquals(0, modulePlatformConsumedCount(), "本模块自己的平台去重行没清掉")
            assertEquals(0, moduleHintCount(), "本模块自己租户的提示行没清掉")
            assertEquals(0, rowCount(OutboxTestSchema.OUTBOX_A), "本模块租户分表没清掉")
        } finally {
            deleteForeignRows()
        }
    }

    /** 清场的兜底断言必须有牙齿：本模块自己的行还在时必须立刻报红（并且说清是哪一类）。 */
    @Test
    fun `清场后的兜底断言在本模块的行没清干净时立刻报红`() {
        val event = OrderPlacedEvt(aggregateId = "order-1")
        inTransaction { TenantContext.runWith(OutboxTestSchema.TENANT_A) { recorder().record(listOf(event)) } }

        val failure = assertFailsWith<AssertionError> { OutboxTestSchema.assertModuleRowsClean(dataSource) }

        assertTrue(
            failure.message!!.contains("清场没有清干净"),
            "兜底断言必须指出残留的是哪一类行：${failure.message}",
        )

        // 正常清场之后必须通过——否则这条兜底会变成新的随机红源
        OutboxTestSchema.prepare(dataSource)
        OutboxTestSchema.assertModuleRowsClean(dataSource)
    }

    /** 用给定时刻扮演外部投递实例跑一轮。 */
    private fun externalDispatch(at: Clock): DispatchReport = dispatcher(
        publisher = RecordingEventPublisher(),
        lockToken = "dispatcher-" + UUID.randomUUID(),
        clock = at,
    ).dispatchPending()

    /**
     * 造"别人的行"：模拟运行中的开发实例 / 其他模块的并发测试在共享表里留下的数据。
     *
     * - 平台发件箱：**生产**事件类型名 + 死信状态（实例入驻失败留下的就是这种行）；
     * - 平台去重：**生产**消费方名字；
     * - 提示表：保留号段（`9xxxxx`）内、不属于本模块的租户——不用真实租户编号（AGENTS.md 的号段约定），
     *   同时按该租户克隆出空分表，免得实例扫到这条通道时因缺表报错。
     */
    private fun seedForeignRows() {
        MySqlTestSupport.ensureTenantClones(dataSource, OutboxTestSchema.TEMPLATES, listOf(FOREIGN_TENANT))
        executeSql(
            "INSERT INTO ${OutboxTestSchema.PLATFORM_OUTBOX} " +
                "(event_id, event_type, aggregate_id, payload, occurred_at, status, retry_count, " +
                "next_retry_at, last_error, created_at) " +
                "VALUES ('$FOREIGN_EVENT_ID', '$PRODUCTION_EVENT_TYPE', 'tenant-foreign', '{}', " +
                "NOW(6), 'FAILED', 3, NOW(6), '初始化步骤失败', NOW(6))",
        )
        executeSql(
            "INSERT INTO ${OutboxTestSchema.PLATFORM_CONSUMED} (event_id, consumer, consumed_at) " +
                "VALUES ('$FOREIGN_EVENT_ID', '$PRODUCTION_CONSUMER', NOW(6))",
        )
        executeSql(
            "INSERT INTO ${OutboxTestSchema.TENANT_HINT} (event_id, tenant_id, created_at) " +
                "VALUES ('$FOREIGN_HINT_EVENT_ID', $FOREIGN_TENANT, NOW(6))",
        )
    }

    /** 造本模块自己的行：走真实的写入端（租户事件 + 平台事件 + 平台去重行）。 */
    private fun seedModuleRows() {
        val platformEvent = TenantRegisteredEvt()
        val tenantEvent = OrderPlacedEvt(aggregateId = "order-isolation")
        inTransaction {
            recorder().record(listOf(platformEvent))
            TenantContext.runWith(OutboxTestSchema.TENANT_A) { recorder().record(listOf(tenantEvent)) }
        }
        // 平台去重行：消费方名字必须是 OutboxTestSchema.MODULE_PLATFORM_CONSUMERS 里登记过的
        IdempotentConsumerFactory(deduplication, transactions)
            .wrap(MODULE_CONSUMER, EventConsumer { })
            .consume(platformEvent)
    }

    /** 清掉本用例自己造的外来行（分表是空表，留着无害，由 `purgeTestSchema` 统一收拾）。 */
    private fun deleteForeignRows() {
        executeSql("DELETE FROM ${OutboxTestSchema.PLATFORM_OUTBOX} WHERE event_id = '$FOREIGN_EVENT_ID'")
        executeSql("DELETE FROM ${OutboxTestSchema.PLATFORM_CONSUMED} WHERE event_id = '$FOREIGN_EVENT_ID'")
        executeSql("DELETE FROM ${OutboxTestSchema.TENANT_HINT} WHERE event_id = '$FOREIGN_HINT_EVENT_ID'")
    }

    private fun foreignPlatformOutboxRows(): Int =
        rowCount(OutboxTestSchema.PLATFORM_OUTBOX, "event_id = '$FOREIGN_EVENT_ID'")

    private fun foreignPlatformConsumedRows(): Int =
        rowCount(OutboxTestSchema.PLATFORM_CONSUMED, "event_id = '$FOREIGN_EVENT_ID'")

    private fun foreignHintRows(): Int =
        rowCount(OutboxTestSchema.TENANT_HINT, "event_id = '$FOREIGN_HINT_EVENT_ID'")

    private fun executeSql(sql: String) = OutboxTestSchema.execute(dataSource, sql)

    private companion object {
        /** 外部实例探测的领先时刻：覆盖"用例后续若干跳 + 2 分钟僵尸阈值"。 */
        val PROBE_AHEAD: Duration = Duration.ofMinutes(3)

        /** 保留号段（`9xxxxxx`）内、本模块未使用的"外来"租户（本模块只用 9000101/9000102）。 */
        const val FOREIGN_TENANT: Long = 9000199L

        /** 生产平台事件类型名：platform-tenant 的 `TenantRegisteredEvt`（见 `PlatformTenantEventTypeRegistrar`）。 */
        const val PRODUCTION_EVENT_TYPE: String = "TenantRegisteredEvt"

        /** 生产消费方名字（见 `OrgStructureTenantEventListener.CONSUMER_NAME`）。 */
        const val PRODUCTION_CONSUMER: String = "org-structure:tenant-root"

        /** 本模块测试自己用的平台消费方名字（登记在 [OutboxTestSchema.MODULE_PLATFORM_CONSUMERS] 里）。 */
        const val MODULE_CONSUMER: String = "平台消费方"

        const val FOREIGN_EVENT_ID: String = "00000000-0000-4000-8000-0000000f0e11"
        const val FOREIGN_HINT_EVENT_ID: String = "00000000-0000-4000-8000-0000000f0e12"
    }
}

