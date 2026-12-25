package com.kmpc.platform.persistence.tenant

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 覆盖 [DruidTenantSqlRewriter] 的免路由通道与改写幂等性。 */
class WithoutTenantRoutingRewriterTest {

    @Test
    fun `抑制路由时不改写租户表`() {
        val rewriter = DruidTenantSqlRewriter(
            tenantIdProvider = { 101L },
            routingSuppressed = { true },
        )
        val sql = "SELECT id FROM t_student WHERE id = 1"

        assertEquals(sql, rewriter.rewrite(sql))
    }

    @Test
    fun `抑制路由且无租户上下文也不抛异常`() {
        val rewriter = DruidTenantSqlRewriter(
            tenantIdProvider = { null },
            routingSuppressed = { true },
        )
        val sql = "SELECT id FROM t_student"

        assertEquals(sql, rewriter.rewrite(sql))
    }

    @Test
    fun `真实改写时才重新序列化 SQL`() {
        val rewriter = DruidTenantSqlRewriter({ 101L })
        val sql = "SELECT id FROM t_student WHERE id = 1"

        val result = rewriter.rewrite(sql)

        assertTrue(result.contains("t_student_101"), "实际输出: $result")
        assertFalse(result.contains("FROM t_student "), "逻辑表名不应残留: $result")
    }

    @Test
    fun `p_ 表 SQL 原样返回等同实例`() {
        val rewriter = DruidTenantSqlRewriter({ 101L })
        val sql = "SELECT id FROM p_probe_account WHERE id = 1"

        assertEquals(sql, rewriter.rewrite(sql))
    }

    @Test
    fun `含 t_ 但无租户表标识符时不做 AST 解析`() {
        val rewriter = DruidTenantSqlRewriter({ null })
        val sql = "SELECT 't_foo' AS label FROM p_dict"

        assertEquals(sql, rewriter.rewrite(sql))
    }

    @Test
    fun `UNION 两侧的租户表都加后缀`() {
        val rewriter = DruidTenantSqlRewriter({ 101L })
        val sql = "SELECT id FROM t_student UNION SELECT id FROM t_staff"

        val result = rewriter.rewrite(sql)

        assertTrue(result.contains("t_student_101"), "实际输出: $result")
        assertTrue(result.contains("t_staff_101"), "实际输出: $result")
    }

    @Test
    fun `system schema 限定表不改写`() {
        val rewriter = DruidTenantSqlRewriter({ 101L })
        val sql = "SELECT table_name FROM information_schema.t_tables"

        val result = rewriter.rewrite(sql)

        assertEquals(sql, result)
    }

    @Test
    fun `相同租户与 SQL 命中改写缓存且结果一致`() {
        val rewriter = DruidTenantSqlRewriter({ 101L })
        val sql = "SELECT id FROM t_probe_finance_bill WHERE amount > 100"

        val first = rewriter.rewrite(sql)
        val second = rewriter.rewrite(sql)

        assertEquals(first, second)
        assertTrue(first.contains("t_probe_finance_bill_101"))
    }
}
