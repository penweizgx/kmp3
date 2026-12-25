package com.kmpc.platform.outbox

import com.kmpc.platform.testing.MySqlTestSupport
import com.kmpc.platform.testing.TestTables
import com.kmpc.platform.testing.TestTenants
import java.sql.Connection
import javax.sql.DataSource
import kotlin.test.assertEquals

/**
 * platform-outbox 测试库的表生命周期与断言工具。
 *
 * 表结构（模版表）由 `classpath:outbox-schema.sql` 在 Spring 启动时创建——测试开启
 * `ddl-auto=validate`，模版表必须与实体映射严格一致。这里的职责是：
 * - 按模版克隆测试租户分表（`CREATE TABLE ... LIKE`，与生产"租户开通克隆模版"同一路径）；
 * - **按"本模块自己的行"清场**（测试间隔离），不动同库其他写入者的数据；
 * - 断言**模版表始终为空**：表级隔离下模版表只用于校验与克隆，
 *   漏改写的写入会落进模版表，这条断言把它变成显式失败（见 ADR-0004）。
 *
 * 测试租户编号取 `9xxxxx` 号段：测试库与开发库是同一个 `kmp5`，必须与真实租户编号隔开。
 *
 * **为什么清场要收窄**（一次真实事故的教训，AGENTS.md 已立为约定："平台表里的业务数据
 * 不得被测试整表清空"）：平台表 `p_outbox_event` / `p_consumed_event` / `p_outbox_tenant_hint`
 * 是**同库其他进程也在读写**的业务表——开发实例（`kmpc.outbox.dispatch.enabled=true`）
 * 和别的模块的并发测试都会往里写。原先清场是整表 `DELETE`，会把实例的死信、以及某租户的
 * **待投递提示行**一起删掉；而提示行是投递器"发现某个租户有待投递事件"的**唯一依据**
 * （见 [com.kmpc.platform.outbox.jpa.OutboxTenantHintIndex] 的核心不变量），
 * 删掉之后该租户的未投递事件会**静默漏投**，直到该租户再写一条新事件。
 * 因此清场按"本模块自己的行"收窄：平台发件箱按事件类型、平台去重按消费方、
 * 提示表按测试租户；租户分表（`t_..._9000101`）本来就只属于测试租户，整表清理。
 * 收窄的兜底是 [assertModuleRowsClean]：清完立刻断言"本模块自己的行为 0 行"，
 * 否则收窄会退化成"清理不干净导致用例间串状态"的新 flaky 源。
 */
object OutboxTestSchema {

    /** 测试租户 A。 */
    const val TENANT_A = TestTenants.OUTBOX_A

    /** 测试租户 B。 */
    const val TENANT_B = TestTenants.OUTBOX_B

    /** 全部测试租户（用于逐租户建表/清理）。 */
    val TENANTS = listOf(TENANT_A, TENANT_B)

    /** 租户发件箱逻辑模版表。 */
    const val OUTBOX_TEMPLATE = TestTables.TENANT_OUTBOX_TEMPLATE

    /** 租户去重逻辑模版表。 */
    const val CONSUMED_TEMPLATE = TestTables.TENANT_CONSUMED_TEMPLATE

    /** 平台发件箱表。 */
    const val PLATFORM_OUTBOX = TestTables.PLATFORM_OUTBOX

    /** 平台去重表。 */
    const val PLATFORM_CONSUMED = TestTables.PLATFORM_CONSUMED

    /** 租户待投递提示表。 */
    const val TENANT_HINT = TestTables.TENANT_HINT

    /** 租户 A 的发件箱物理分表。 */
    val OUTBOX_A = "${OUTBOX_TEMPLATE}_$TENANT_A"

    /** 租户 B 的发件箱物理分表。 */
    val OUTBOX_B = "${OUTBOX_TEMPLATE}_$TENANT_B"

    /** 租户 A 的去重物理分表。 */
    val CONSUMED_A = "${CONSUMED_TEMPLATE}_$TENANT_A"

    /** 租户 B 的去重物理分表。 */
    val CONSUMED_B = "${CONSUMED_TEMPLATE}_$TENANT_B"

    /** 必须始终为空的模版表。 */
    val TEMPLATES = TestTables.OUTBOX_TENANT_TEMPLATES

    /**
     * 本模块测试写入平台发件箱表的事件类型（注册名见 `OutboxTestApplication`）。
     *
     * 平台表里也可能有别人的行（开发实例写的是生产类型名，如 `TenantRegisteredEvt`），
     * 所以"本模块自己的行"必须按类型名认领，不能整表认领。
     */
    val MODULE_EVENT_TYPES: List<String> = listOf(ORDER_PLACED_TYPE, TENANT_REGISTERED_TYPE)

    /**
     * 本模块测试登记在**平台去重表**的消费方名字。
     *
     * 为什么按消费方认领：去重表没有事件类型列，平台行只能靠 `consumer` 区分归属；
     * 生产消费方名字都带上下文前缀（如 `org-structure:tenant-root`），不会与本模块的测试名撞车。
     * **新增平台消费方名字时必须登记到这里**，否则清场会漏行（[assertModuleRowsClean] 会报红）。
     */
    val MODULE_PLATFORM_CONSUMERS: List<String> = listOf(
        "测试消费方",
        "消费方一",
        "消费方二",
        "平台消费方",
        "集成测试消费方",
    )

    /** 本模块事件的 SQL 判据（清场与断言共用，避免两处各写一份而漂移）。 */
    val EVENT_TYPE_PREDICATE: String = inPredicate("event_type", MODULE_EVENT_TYPES)

    /** 本模块测试租户的 SQL 判据。 */
    val TENANT_PREDICATE: String = inPredicate("tenant_id", TENANTS)

    /** 本模块平台去重行的 SQL 判据。 */
    val CONSUMER_PREDICATE: String = inPredicate("consumer", MODULE_PLATFORM_CONSUMERS)

    /** 本模块测试租户的分表（分表天然只属于测试租户 `9xxxxx`，可以整表清理）。 */
    val MODULE_TENANT_TABLES: List<String> = TestTables.OUTBOX_TENANT_TEMPLATES.flatMap { template ->
        TENANTS.map { tenantId -> "${template}_$tenantId" }
    }

    /** 准备测试库：克隆租户分表 → 按"本模块自己的行"清场 → 断言初始状态成立。 */
    fun prepare(dataSource: DataSource) {
        for (template in TEMPLATES) {
            MySqlTestSupport.ensureTenantClones(dataSource, template, TENANTS)
        }
        deleteModuleRows(dataSource)
        assertModuleRowsClean(dataSource)
    }

    /**
     * 清场：**只删本模块自己的行**，同库其他写入者（开发实例、其他模块的并发测试）的数据原样保留。
     *
     * 语句顺序有语义：去重行必须在发件箱行**之前**删——先删发件箱行的话，
     * 就再也认不出"哪些去重行是这些事件的"了（去重表没有事件类型列）。
     */
    fun deleteModuleRows(dataSource: DataSource) {
        for (sql in deleteModuleRowsSql()) {
            MySqlTestSupport.execute(dataSource, sql)
        }
    }

    /** 套件结束时的清场（`@AfterAll` 是静态上下文，拿不到注入的 `DataSource`，只给连接）。 */
    fun cleanUpAfterSuite(connection: Connection) {
        connection.createStatement().use { statement ->
            for (sql in deleteModuleRowsSql()) {
                statement.execute(sql)
            }
        }
    }

    /**
     * 清场后的硬断言：本模块测试依赖的初始状态（"自己的行为 0 行"）确实成立。
     *
     * 断言刻意**只覆盖本模块自己的行**：别人的行保留正是收窄的目的，不能一起断言为 0。
     * 一旦收窄的谓词写漏（例如新增了事件类型或消费方名字却没登记），这里会立刻报红并指出是哪一类，
     * 而不是让残留行在若干用例之后以"串状态"的形式随机报出来。
     */
    fun assertModuleRowsClean(dataSource: DataSource) {
        val leftovers = buildMap {
            put("$PLATFORM_OUTBOX 的本模块事件类型", count(dataSource, PLATFORM_OUTBOX, EVENT_TYPE_PREDICATE))
            put("$PLATFORM_CONSUMED 的本模块消费方", count(dataSource, PLATFORM_CONSUMED, CONSUMER_PREDICATE))
            put("$TENANT_HINT 的本模块租户", count(dataSource, TENANT_HINT, TENANT_PREDICATE))
            for (table in MODULE_TENANT_TABLES) {
                put(table, count(dataSource, table))
            }
        }.filterValues { it != 0L }

        assertEquals(
            emptyMap(),
            leftovers,
            "清场没有清干净：本模块自己的行还在（收窄谓词写漏了？新增事件类型/消费方名字要登记到 OutboxTestSchema）",
        )
    }

    /** 清场语句（清场与"套件结束清场"共用同一份，避免两处漂移）。 */
    private fun deleteModuleRowsSql(): List<String> = listOf(
        // 平台去重：先按"本模块平台事件的 id"删（此时发件箱行还在，认得出归属）
        "DELETE FROM $PLATFORM_CONSUMED WHERE event_id IN " +
            "(SELECT event_id FROM $PLATFORM_OUTBOX WHERE $EVENT_TYPE_PREDICATE)",
        // 再按消费方名字兜一遍：覆盖"上一次运行留下的、发件箱行已不在"的孤儿去重行
        "DELETE FROM $PLATFORM_CONSUMED WHERE $CONSUMER_PREDICATE",
        // 平台发件箱：只删本模块登记过的事件类型
        "DELETE FROM $PLATFORM_OUTBOX WHERE $EVENT_TYPE_PREDICATE",
        // 提示表：只删本模块测试租户（别人的提示行删掉会让实例静默漏投）
        "DELETE FROM $TENANT_HINT WHERE $TENANT_PREDICATE",
        // 模版表必须始终为空（漏改写的写入会落进来）；分表只属于测试租户，整表清理
    ) + (TEMPLATES + MODULE_TENANT_TABLES).map { table -> "DELETE FROM $table" }

    /**
     * 生成 `列 IN (a, b)` 形式的判据（值全部来自本文件的常量，不接外部输入）。
     *
     * 数字值**不加引号**：租户编号列是 `bigint`，写成 `'9000101'` 会让 MySQL 在列上做隐式转换
     * （用不上索引，也与"类型一致"的库规约相悖）；字符串值（事件类型名、消费方名字）仍加引号。
     */
    private fun inPredicate(column: String, values: List<*>): String =
        "$column IN (" + values.joinToString(", ") { value -> if (value is Number) "$value" else "'$value'" } + ")"

    /** 断言模版表为空（漏改写的兜底）。 */
    fun assertTemplatesEmpty(dataSource: DataSource) {
        MySqlTestSupport.assertTemplatesEmpty(dataSource, TEMPLATES)
    }

    /** 按物理表统计行数。 */
    fun count(dataSource: DataSource, table: String, where: String = "1 = 1"): Long =
        MySqlTestSupport.count(dataSource, table, where)

    /** 按物理表查询单列字符串（升序由 SQL 指定）。 */
    fun queryStrings(dataSource: DataSource, sql: String): List<String> =
        MySqlTestSupport.queryStrings(dataSource, sql)

    /** 直接执行 SQL（用于构造"僵尸抢占""死信"等场景，绕过领域 API）。 */
    fun updateTable(dataSource: DataSource, sql: String) = MySqlTestSupport.execute(dataSource, sql)

    /** 带参数执行更新语句（仅限非时间列，时间列请用 `OutboxTestBase.jpqlUpdate`）。 */
    fun execute(dataSource: DataSource, sql: String, vararg params: Any?) =
        MySqlTestSupport.execute(dataSource, sql, *params)
}
