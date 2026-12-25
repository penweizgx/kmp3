package com.kmpc.platform.outbox

import com.kmpc.platform.testing.MySqlTestSupport
import com.kmpc.platform.testing.TestTables
import org.junit.jupiter.api.extension.ExtensionContext
import org.junit.jupiter.api.extension.TestWatcher
import java.sql.Connection

/**
 * 用例失败时的"抓现行"诊断：把共享发件箱表的现场打印到测试输出（`system-out`）。
 *
 * 为什么值得常驻：本模块测试写的表不是私有数据，而是 `kmp5` 里**别的进程也会扫**的共享表
 * （`p_outbox_event` / `p_outbox_tenant_hint` / `t_outbox_event_9000101` 等）。一旦有外部投递实例
 * （按 RUNBOOK 启动的开发实例，`kmpc.outbox.dispatch.enabled=true`）在跑，失败现象会是
 * "某一轮少捞到一条"——从断言信息里完全看不出是谁改了记录。把 `status` / `retry_count` /
 * `next_retry_at` / `locked_by` / `last_error` 摊开，`locked_by` 不是本用例令牌、
 * `last_error` 写着"未知事件类型"这类痕迹会立刻暴露外部改动者。
 *
 * 只在失败时执行，且不 sleep、不改变任何状态：绿色用例零开销、零干扰。
 */
class OutboxFailureDiagnostics : TestWatcher {

    override fun testFailed(context: ExtensionContext, cause: Throwable?) {
        try {
            println("[outbox 现场] 用例失败：${context.displayName}（${cause?.let { "${it::class.simpleName}: ${it.message}" }}）")
            println(snapshot())
        } catch (exception: Exception) {
            // 诊断自己绝不能再制造失败
            println("[outbox 现场] 诊断转储本身失败：${exception.message}")
        }
    }

    companion object {

        /** 事件表的诊断列（顺序即输出顺序）。 */
        private const val EVENT_COLUMNS =
            "event_id, event_type, status, retry_count, next_retry_at, locked_by, locked_at, last_error"

        /** 投递器实例的锁令牌前缀（见 `DefaultOutboxDispatcher`：`dispatcher-<uuid>`）。 */
        private const val PRODUCTION_LOCK_PREFIX = "dispatcher-"

        /** 采集全部 outbox 表的现场；采集失败时返回错误说明而不是抛出。 */
        fun snapshot(): String {
            val builder = StringBuilder()
            MySqlTestSupport.openConnection().use { connection ->
                for (table in TestTables.outboxAllTables()) {
                    val columns = columnsOf(table)
                    builder.append("  $table:").append(lineBreak())
                    val rows = rows(connection, "SELECT $columns FROM $table", columns.split(", ").size)
                    if (rows.isEmpty()) {
                        builder.append("    （空）").append(lineBreak())
                    } else {
                        for (row in rows) builder.append("    ").append(row).append(lineBreak())
                    }
                    // 只有事件表带 locked_by：出现生产投递器令牌即说明有外部实例动过这些记录
                    if (columns == EVENT_COLUMNS && rows.any { it.contains(PRODUCTION_LOCK_PREFIX) }) {
                        builder.append("    ⚠ 出现生产投递器令牌 `$PRODUCTION_LOCK_PREFIX`：").append(lineBreak())
                        builder.append("      本用例不应产生它，说明有外部投递实例（如按 RUNBOOK 启动的开发实例）").append(lineBreak())
                        builder.append("      并发改写了共享表。见 MutableClock.TEST_CLOCK_LEAD 的说明。").append(lineBreak())
                    }
                }
            }
            return builder.toString()
        }

        /** 每张表的诊断列（事件表 / 去重表 / 提示表结构不同）。 */
        private fun columnsOf(table: String): String = when {
            table == TestTables.TENANT_HINT -> "event_id, tenant_id, created_at"
            table.contains("consumed") -> "id, event_id, consumer, consumed_at"
            else -> EVENT_COLUMNS
        }

        private fun rows(connection: Connection, sql: String, columnCount: Int): List<String> =
            connection.createStatement().use { statement ->
                statement.executeQuery(sql).use { resultSet ->
                    buildList {
                        while (resultSet.next()) {
                            add((1..columnCount).joinToString(" | ") { resultSet.getString(it) ?: "-" })
                        }
                    }
                }
            }

        private fun lineBreak(): String = System.lineSeparator()
    }
}
