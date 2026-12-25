package com.kmpc.platform.testing

/**
 * 清理测试库里的全部测试用表（**含模版表**）。
 *
 * 用法：`./gradlew :platform:platform-test-support:purgeTestSchema`
 *
 * 为什么连模版表一起删：模版表 DDL 是测试 schema 的事实来源（`*-schema.sql`），
 * 改了模版定义（加列、改类型）后，`CREATE TABLE IF NOT EXISTS` 不会更新既存表，
 * 旧结构会一直留在库里并让 `ddl-auto=validate` 报出难以理解的差异。
 * 本任务把表清干净，下一次跑测试会用脚本重建模版表、再克隆出新的租户分表。
 *
 * 模版表在运行期是空表、也不被应用直接访问，因此删除它是安全的；
 * 但**开发库与测试库是同一个库**，执行前请确认没有其它人要立刻用这些表。
 */
fun main() {
    val templates = TestTables.MAPPING_TEMPLATES +
        TestTables.OUTBOX_TENANT_TEMPLATES +
        TestTables.PERSISTENCE_TEMPLATES +
        TestTables.ORG_TEMPLATES +
        TestTables.IDENTITY_TEMPLATES +
        TestTables.STAFFING_TEMPLATES

    val platformTables = TestTables.OUTBOX_PLATFORM_TABLES +
        TestTables.PLATFORM_TENANT_TABLES +
        TestTables.ORG_PLATFORM_TABLES +
        TestTables.IDENTITY_PLATFORM_TABLES +
        TestTables.STAFFING_PLATFORM_TABLES

    // 租户分表分两路收集（Phase 0.7.2 起）：
    // ① 登记的静态测试租户（`allTenantClones()`，见 TestTables 的号段登记）；
    // ② 库里**实际存在**的、后缀符合测试号段的分表。
    // 需要 ② 的原因：入驻流程会**动态分配**租户 id（雪花 id，测试里从 900411 起递增），
    // 这些 id 无法预先登记——漏了它们，测试中途失败就会在库里留下永久的垃圾表。
    val dynamicClones = findTablesMatchingTestTenantSuffix()

    val tables = (templates + platformTables + TestTables.allTenantClones() + dynamicClones).distinct()

    MySqlTestSupport.openConnection().use { connection ->
        println("清理测试 schema（${TestDatabase.url()}）：")
        connection.createStatement().use { statement ->
            for (table in tables) {
                statement.execute("DROP TABLE IF EXISTS $table")
                println("  dropped $table")
            }
        }
    }
    println("完成：测试表已全部删除（含模版表），下次跑测试会按 schema 脚本重建。")
}

/**
 * 找出库里所有"后缀是测试租户号段（`9xxxxx`）"的租户分表。
 *
 * 判据本身在 [TestTables.isTestTenantClone]（有独立单测——这里会真的 DROP TABLE，
 * 判据必须被验证过，而不是靠"看起来对"）。为什么不复用 [TestTables.allTenantClones]：
 * 那是**静态登记**的测试租户；入驻流程会动态分配租户 id，静态清单必然漏。
 */
private fun findTablesMatchingTestTenantSuffix(): List<String> {
    val all = MySqlTestSupport.openConnection().use { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery(
                "SELECT table_name FROM information_schema.tables " +
                    "WHERE table_schema = DATABASE() AND table_name LIKE 't\\_%'"
            ).use { resultSet ->
                buildList { while (resultSet.next()) add(resultSet.getString(1)) }
            }
        }
    }

    return all.filter { TestTables.isTestTenantClone(it) }
}
