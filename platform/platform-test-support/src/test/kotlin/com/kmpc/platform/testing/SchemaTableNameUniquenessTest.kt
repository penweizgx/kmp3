package com.kmpc.platform.testing

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * 表结构脚本的结构性守卫（Phase 0.7 新增）。
 *
 * ## 这条用例防的是一次真实事故
 *
 * Phase 0.7 引入 identity-access 时，`p_account` 出现两个互不相容的定义：
 * - `persistence-test-schema.sql` 的**探针玩具表** `p_account (id, name)`；
 * - identity-access 的**真实账号表** `p_account (account_id, phone, credential...)`。
 *
 * 二者都在 `spring.sql.init` 里创建，且 CI 各模块测试共用同一个 MySQL 实例：
 * `CREATE TABLE IF NOT EXISTS` 让**先执行的赢**，另一侧随后在 `ddl-auto=validate` 阶段
 * 因为缺列而启动失败——现象是"某个模块莫名其妙红了，改了无关代码也一样"，
 * 排查成本极高。改名之后必须有机制保证它不再复发，否则同类撞车只是时间问题
 * （billing 的 `t_finance_bill` 正是下一个候选，同样已改名）。
 *
 * ## 检查内容
 *
 * 1. **表名全局唯一**：所有 `*-schema.sql` 里 `CREATE TABLE` 的目标表名不得重复；
 * 2. **命名前缀合法**：只能是 `t_`（租户范围，按租户克隆分表）或 `p_`（平台全局表），
 *    依据 ADR-0001；前缀写错在 `TenantTableValidator` 里也会失败，但那条报错发生在
 *    Spring 启动期、需要真实数据库，这里在**纯文件层面**提前抓住。
 */
class SchemaTableNameUniquenessTest {

    /** test-support 模块的 main 资源目录（Gradle 测试工作目录即模块目录）。 */
    private val resourcesDir = File("src/main/resources")

    /** 块注释：`/* ... */`（跨行）。 */
    private val BLOCK_COMMENT = Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL)

    private val createTablePattern =
        Regex("""CREATE\s+TABLE\s+(?:IF\s+NOT\s+EXISTS\s+)?`?([A-Za-z0-9_]+)`?""", RegexOption.IGNORE_CASE)

    /** 表名 → 定义它的脚本文件（含重复项，重复即为失败信号）。 */
    private fun tableDefinitions(): Map<String, List<String>> =
        resourcesDir.walkTopDown()
            .filter { it.isFile && it.extension == "sql" }
            .flatMap { file ->
                createTablePattern.findAll(stripComments(file.readText())).map { match ->
                    match.groupValues[1] to file.name
                }
            }
            .toList()
            .groupBy({ it.first }, { it.second })

    /**
     * 去掉 SQL 注释后再匹配表名。
     *
     * 必须剥注释：注释里出现"示例写法"是常态，而正则遇到它会**安静地匹配错东西**。
     * Phase 0.7.6 实际踩到：`identity-schema.sql` 的注释写了
     * 「（\`CREATE TABLE IF NOT EXISTS\` 不会替换已存在的表）」，反引号紧跟在 `EXISTS` 后面，
     * 于是正则里可选的 `IF NOT EXISTS` 段匹配失败并回退，把 `IF` 当成了表名，
     * 报出"表名前缀不合法：[IF]"——一条与真正问题毫无关系的红灯。
     *
     * 反过来，**不**在匹配到关键字时静默跳过：那会把"注释被当成 DDL"变成"看不见的忽略"，
     * 而这条用例的价值恰恰是"没有解析到任何 CREATE TABLE 就判失败"（见空跑断言）。
     */
    private fun stripComments(sql: String): String {
        val withoutBlockComments = BLOCK_COMMENT.replace(sql, " ")
        return withoutBlockComments.lines().joinToString("\n") { it.substringBefore("--") }
    }

    @Test
    fun `表名在所有表结构脚本里必须唯一`() {
        val definitions = tableDefinitions()
        assertTrue(
            definitions.isNotEmpty(),
            "没有在 $resourcesDir 下找到任何 CREATE TABLE 语句：路径或匹配规则已失效，本用例会空跑通过",
        )

        val duplicated = definitions.filterValues { it.size > 1 }
        assertTrue(
            duplicated.isEmpty(),
            "以下表名在多个脚本里被定义（CREATE TABLE IF NOT EXISTS 会让先执行的赢，" +
                "另一侧随后在 ddl-auto=validate 阶段因缺列而启动失败）：\n" +
                duplicated.entries.joinToString("\n") { " - ${it.key}：${it.value}" } +
                "\n探针/玩具表必须带 probe 标记（如 `p_probe_account`、`t_probe_finance_bill`），" +
                "把规范名字留给真实业务表。",
        )
    }

    @Test
    fun `表名前缀必须是 t_ 或 p_`() {
        val illegal = tableDefinitions().keys.filterNot { it.startsWith("t_") || it.startsWith("p_") }
        assertTrue(
            illegal.isEmpty(),
            "以下表名前缀不合法：$illegal —— 依据 ADR-0001，租户范围表用 `t_`（运行时被改写为 " +
                "`t_<table>_<tenantId>`），平台全局表用 `p_`（不加后缀）。" +
                "前缀写错等于跨租户读写且无任何报错。",
        )
    }

    @Test
    fun `探针表必须带 probe 或 map 标记`() {
        // 探针表 = 由测试基座克隆、只为验证映射/路由行为而存在的表。
        // 它们的列定义是"最小可用"，与真实业务表同名时必然列不匹配。
        val knownProbeMarkers = listOf("probe", "_map_")
        val knownProbes = TestTables.PROBE_TABLES
        val misnamed = knownProbes.filterNot { name -> knownProbeMarkers.any { name.contains(it) } }
        assertTrue(
            misnamed.isEmpty(),
            "以下探针表没有 probe/map 标记，容易被误当成真实业务表并与之撞名：$misnamed",
        )
    }
}
