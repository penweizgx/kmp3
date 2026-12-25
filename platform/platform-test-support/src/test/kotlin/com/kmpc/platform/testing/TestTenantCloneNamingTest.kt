package com.kmpc.platform.testing

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 守住"哪些表算测试租户分表"的判据。
 *
 * 为什么这个判据值得一个单测：它被 `purgeTestSchema` 用来 **DROP TABLE**。
 * 判宽了会删掉开发库里的真实租户数据，判窄了会在库里留下永久的垃圾表——
 * 两种后果都不可接受，而这条逻辑本身只是一段字符串匹配，靠肉眼看是看不出问题的。
 */
class TestTenantCloneNamingTest {

    @Test
    fun `测试号段的分表判为真`() {
        // 9xxxxxx（7 位）是 TestTenants 登记的测试号段（AGENTS.md 的约定）
        assertTrue(TestTables.isTestTenantClone("t_org_node_9000501"))
        assertTrue(TestTables.isTestTenantClone("t_outbox_event_9000101"))
        // 入驻流程动态发放的编号也落在这个号段里（平台模块 9001001~9001999、组合根 9100001~9199999）
        assertTrue(TestTables.isTestTenantClone("t_clazz_9001001"))
        assertTrue(TestTables.isTestTenantClone("t_clazz_9100001"))
    }

    @Test
    fun `真实租户分表判为假`() {
        // 真实租户编号从 1000001 起（7 位，首位 1~8 段）：形态与测试号段不同，因此不会被误删。
        // 这条断言是"purge 不会删开发库真实数据"的全部依据，改动编号方案时必须先看这里。
        assertFalse(TestTables.isTestTenantClone("t_org_node_1000001"))
        assertFalse(TestTables.isTestTenantClone("t_clazz_1500000"))
        // 旧口径的历史遗留：19 位雪花 id 与 6 位短码都不该再被判为测试分表
        assertFalse(TestTables.isTestTenantClone("t_org_node_1580000000000000001"))
        assertFalse(TestTables.isTestTenantClone("t_clazz_100001"))
    }

    @Test
    fun `模版表与平台表判为假`() {
        assertFalse(TestTables.isTestTenantClone("t_org_node"))
        assertFalse(TestTables.isTestTenantClone("t_calendar"))
        assertFalse(TestTables.isTestTenantClone("p_tenant"))
        assertFalse(TestTables.isTestTenantClone("p_outbox_event"))
    }

    @Test
    fun `位数或前缀不符的判为假`() {
        assertFalse(TestTables.isTestTenantClone("t_org_node_900501"), "6 位是旧口径，不再是测试号段")
        assertFalse(TestTables.isTestTenantClone("t_org_node_90005011"), "8 位超出测试号段")
        assertFalse(TestTables.isTestTenantClone("t_org_node_900050a"))
        assertFalse(TestTables.isTestTenantClone("t_"))
        assertFalse(TestTables.isTestTenantClone("t_report_2026"))
    }
}
