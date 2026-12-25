package com.kmpc.platform.persistence.tenant

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DruidTenantSqlRewriterTest {

    private fun rewriter(tenantId: Long?) = DruidTenantSqlRewriter(tenantIdProvider = { tenantId })

    // ── SELECT ────────────────────────────────────────────────────────────────

    @Test
    fun `SELECT 单表 加租户后缀`() {
        val sql = "SELECT id, bill_no FROM t_probe_finance_bill WHERE id = 1"
        val result = rewriter(101L).rewrite(sql)
        assertTrue(result.contains("t_probe_finance_bill_101"), "实际输出: $result")
        assertFalse(result.contains(" t_probe_finance_bill "), "逻辑表名不应残留: $result")
    }

    @Test
    fun `SELECT JOIN 加租户后缀`() {
        val sql = """
            SELECT b.id, s.name
            FROM t_probe_finance_bill b
            JOIN t_student s ON b.student_id = s.id
            WHERE b.id = 1
        """.trimIndent()
        val result = rewriter(101L).rewrite(sql)
        assertTrue(result.contains("t_probe_finance_bill_101"), "实际输出: $result")
        assertTrue(result.contains("t_student_101"), "实际输出: $result")
    }

    @Test
    fun `SELECT 子查询 加租户后缀`() {
        val sql = """
            SELECT id FROM t_student
            WHERE id IN (SELECT student_id FROM t_probe_finance_bill WHERE amount > 100)
        """.trimIndent()
        val result = rewriter(101L).rewrite(sql)
        assertTrue(result.contains("t_student_101"), "实际输出: $result")
        assertTrue(result.contains("t_probe_finance_bill_101"), "实际输出: $result")
    }

    @Test
    fun `SELECT 平台全局表 p_ 前缀不改写`() {
        val sql = "SELECT id, account FROM p_probe_account WHERE id = 1"
        val result = rewriter(101L).rewrite(sql)
        assertFalse(result.contains("p_probe_account_101"), "实际输出: $result")
        assertTrue(result.contains("p_probe_account"), "实际输出: $result")
    }

    // ── 悲观锁子句（Hibernate 7 的 MySQL 方言会生成 `FOR UPDATE OF <别名>`）──────────
    //
    // Phase 3.1 S2 实测：Druid 1.2.23 的 MySQL 解析器只认到 `FOR UPDATE`，
    // 紧随其后的 `OF` 被当成新语句开头 ⇒ `not supported.… token IDENTIFIER of`。
    // 因此改写器必须把锁子句摘下来解析、再原样接回。

    @Test
    fun `SELECT FOR UPDATE OF 别名 既改写表名又原样保留锁子句`() {
        val sql =
            "select s1_0.id, s1_0.name from t_student s1_0 " +
                "where s1_0.id=? and (s1_0.opt_deleted = 0) for update of s1_0"
        val result = rewriter(9000801L).rewrite(sql)
        assertTrue(result.contains("t_student_9000801"), "实际输出: $result")
        assertFalse(result.contains(" t_student "), "逻辑表名不应残留: $result")
        assertTrue(result.endsWith(" for update of s1_0"), "锁子句必须原样保留: $result")
    }

    @Test
    fun `SELECT FOR UPDATE 不带 OF 也保留锁子句`() {
        val sql = "select id from t_student where id = 1 for update"
        val result = rewriter(101L).rewrite(sql)
        assertTrue(result.contains("t_student_101"), "实际输出: $result")
        assertTrue(result.endsWith("for update"), "锁子句必须原样保留: $result")
    }

    @Test
    fun `SELECT 锁子句形态出现在字面量里时不被误摘`() {
        val sql = "select id from t_student where note = 'x for update of y'"
        val result = rewriter(101L).rewrite(sql)
        assertTrue(result.contains("t_student_101"), "实际输出: $result")
        assertTrue(result.contains("'x for update of y'"), "字面量不得被改写或截断: $result")
    }

    @Test
    fun `SELECT 非租户表带 FOR UPDATE OF 时返回原 SQL`() {
        val sql = "select id from p_probe_account where id = 1 for update of p1_0"
        assertEquals(sql, rewriter(101L).rewrite(sql))
    }

    // ── INSERT ────────────────────────────────────────────────────────────────

    @Test
    fun `INSERT 加租户后缀`() {
        val sql = "INSERT INTO t_probe_finance_bill (id, bill_no, amount) VALUES (1, 'B001', 100.00)"
        val result = rewriter(101L).rewrite(sql)
        assertTrue(result.contains("INSERT INTO t_probe_finance_bill_101"), "实际输出: $result")
    }

    // ── UPDATE ────────────────────────────────────────────────────────────────

    @Test
    fun `UPDATE 加租户后缀`() {
        val sql = "UPDATE t_probe_finance_bill SET amount = 200.00 WHERE id = 1"
        val result = rewriter(101L).rewrite(sql)
        assertTrue(result.contains("UPDATE t_probe_finance_bill_101"), "实际输出: $result")
    }

    // ── DELETE ────────────────────────────────────────────────────────────────

    @Test
    fun `DELETE 加租户后缀`() {
        val sql = "DELETE FROM t_probe_finance_bill WHERE id = 1"
        val result = rewriter(101L).rewrite(sql)
        assertTrue(result.contains("DELETE FROM t_probe_finance_bill_101"), "实际输出: $result")
    }

    // ── 多租户 ID ────────────────────────────────────────────────────────────

    @Test
    fun `不同租户 ID 生成不同后缀`() {
        val sql = "SELECT id FROM t_student WHERE id = 1"
        val r101 = rewriter(101L).rewrite(sql)
        val r102 = rewriter(102L).rewrite(sql)
        assertTrue(r101.contains("t_student_101"), "实际输出: $r101")
        assertTrue(r102.contains("t_student_102"), "实际输出: $r102")
    }

    // ── 缺少租户上下文 → 快速失败 ─────────────────────────────────────────────

    @Test
    fun `缺少租户上下文 命中 t_ 表 抛异常`() {
        val sql = "SELECT id FROM t_student WHERE id = 1"
        assertThrows(TenantContextMissingException::class.java) {
            rewriter(null).rewrite(sql)
        }
    }

    @Test
    fun `缺少租户上下文 但仅查 p_ 表 不抛异常`() {
        val sql = "SELECT id FROM p_probe_account WHERE id = 1"
        val result = rewriter(null).rewrite(sql)
        assertTrue(result.contains("p_probe_account"), "实际输出: $result")
    }

    // ── DDL 不改写 ───────────────────────────────────────────────────────────

    @Test
    fun `DDL CREATE TABLE 不改写`() {
        val sql = "CREATE TABLE t_probe_finance_bill (id BIGINT PRIMARY KEY, amount DECIMAL(10,2))"
        val result = rewriter(101L).rewrite(sql)
        // DDL 语句 Druid parser 能解析但不做租户改写，应保持原样或至少不含后缀
        assertFalse(result.contains("t_probe_finance_bill_101"), "实际输出: $result")
    }

    // ── 无 t_ 表的 SQL 原样返回 ──────────────────────────────────────────────

    @Test
    fun `SQL 不含 t_ 前缀时原样返回`() {
        val sql = "SELECT 1"
        val result = rewriter(101L).rewrite(sql)
        assertEquals("SELECT 1", result)
    }

    // ── Hibernate 的别名批量删除（Phase 0.7.3 实测发现的静默漏改） ────────────
    //
    // Hibernate 为带别名的 JPQL 批量删除生成 MySQL 的**多表删除**形态
    // `delete a from t_x a where ...`：真实表源在 `from` 上，而 Druid 的
    // `MySqlDeleteStatement.accept0` 只访问 `tableSource`（= 别名 `a`），
    // 于是语句被原样返回、删除打在**模版表**上（0 行），租户数据原封不动，
    // 日志一片安静，直到下一次插入撞唯一键才暴露。

    @Test
    fun `DELETE 别名多表形态 真实表源也必须改写`() {
        val sql = "delete cre1_0 from t_calendar cre1_0 where cre1_0.calendar_scope=? and cre1_0.calendar_year=?"
        val result = rewriter(9000501L).rewrite(sql)
        assertTrue(result.contains("t_calendar_9000501"), "from 上的真实表源必须被改写，实际输出: $result")
        assertFalse(
            result.contains("t_calendar "),
            "不应残留未改写的模版表名（那会静默打到模版表上），实际输出: $result",
        )
    }

    @Test
    fun `DELETE 别名多表形态带 JOIN 时两张表都改写`() {
        val sql = "delete a from t_calendar a join t_clazz b on a.node_id = b.campus_id where b.name = ?"
        val result = rewriter(9000501L).rewrite(sql)
        assertTrue(result.contains("t_calendar_9000501"), "实际输出: $result")
        assertTrue(result.contains("t_clazz_9000501"), "实际输出: $result")
    }

    @Test
    fun `DELETE 重复改写不会叠加后缀`() {
        // 同一表源可能被两条访问路径碰到（accept 与显式补访问），幂等守卫防止 t_x_1_1
        val sql = "delete from t_calendar where calendar_scope=?"
        val result = rewriter(9000501L).rewrite(sql)
        assertEquals(1, Regex("t_calendar_9000501").findAll(result).count(), "实际输出: $result")
        assertFalse(result.contains("t_calendar_9000501_9000501"), "后缀不应叠加: $result")
    }

    // ── 漏改兜底：宁可拒绝执行，也不要静默打到模版表 ────────────────────────

    @Test
    fun `漏改判据 能识别未改写与已改写`() {
        val rewriter = rewriter(9000501L)
        assertEquals(listOf("t_clazz"), rewriter.findUnroutedTenantTables("DELETE FROM t_clazz WHERE id = 1", 9000501L))
        assertEquals(
            emptyList<String>(),
            rewriter.findUnroutedTenantTables("DELETE FROM t_clazz_9000501 WHERE id = 1", 9000501L),
        )
        // 另一个租户的后缀不算"已改写"：用了别人的分表等于跨租户读写
        assertEquals(
            listOf("t_clazz_9000502"),
            rewriter.findUnroutedTenantTables("DELETE FROM t_clazz_9000502", 9000501L),
        )
    }

    @Test
    fun `漏改判据 不把字面量与注释里的表名当成真实表`() {
        val rewriter = rewriter(9000501L)
        // 查 information_schema 时常见：表名出现在字面量里
        assertEquals(
            emptyList<String>(),
            rewriter.findUnroutedTenantTables("SELECT table_name FROM information_schema.tables WHERE table_name = 't_clazz'", 9000501L),
        )
        assertEquals(
            emptyList<String>(),
            rewriter.findUnroutedTenantTables("SELECT 1 -- t_clazz\n", 9000501L),
        )
        assertEquals(
            emptyList<String>(),
            rewriter.findUnroutedTenantTables("SELECT /* t_clazz */ 1", 9000501L),
        )
    }

    @Test
    fun `查询系统表且表名在字面量里时不抛异常`() {
        val sql = "SELECT table_name FROM information_schema.tables WHERE table_name = 't_clazz'"
        assertEquals(sql, rewriter(9000501L).rewrite(sql))
    }

    @Test
    fun `漏改判据 免路由的系统 schema 限定表不算漏改`() {
        val rewriter = rewriter(9000501L)
        assertEquals(
            emptyList<String>(),
            rewriter.findUnroutedTenantTables("SELECT table_name FROM information_schema.t_tables", 9000501L),
        )
        assertEquals(
            emptyList<String>(),
            rewriter.findUnroutedTenantTables("SELECT * FROM \u0060information_schema\u0060 . \u0060t_tables\u0060", 9000501L),
        )
    }
}
