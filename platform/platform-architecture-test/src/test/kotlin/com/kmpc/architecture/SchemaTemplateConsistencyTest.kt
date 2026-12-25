package com.kmpc.architecture

import jakarta.persistence.Entity
import jakarta.persistence.Table
import java.io.File
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test

/**
 * 模版表一致性守卫（Q13 裁决，2026-10-10）：**实体建的表必须在测试基座的模版脚本里登记**。
 *
 * ## 它拦的是什么事故
 *
 * 真库 IT 用 `platform-test-support` 的 `kmp3-context-schema/` 下的模版脚本当模版，克隆出各租户分表
 * （`t_student_<tenantId>`）。新加一个 `@Entity` 却忘了在模版脚本里建表时，**编译期什么都不会发生**，
 * 用例在运行期才炸：`SQLSyntaxErrorException: Table 'kmp5.t_student_9000801' doesn't exist`。
 *
 * 2026-10-10 的 S0 就踩过一次同类事故：`ClazzIntegrationTest` 没有克隆 `t_outbox_event`
 * 分表，而班级命令会同事务写发件箱 ⇒ **12 个用例一起红**，报的却是"表不存在"，
 * 定位要一路查回"哪个模版清单漏了那张表"。一条静态断言比那种红便宜得多。
 *
 * ## 为什么只查一个方向（实体 → 模版）
 *
 * 反向（模版里有表、但没有实体）**今天就有合法缺口**：`t_role_resource`、`p_role_template_retained`
 * 这类表可能由其它模块建、或由运维脚本建，未必有对应实体。把它做成双向就得维护一张不断变长的
 * 豁免表——那才是真正的欠账噪声（而且豁免表的维护者迟早会开始"顺手加一行"）。
 * 这里只守"新建实体必须同时登记模版"这条**必然会踩**的方向。
 *
 * 模版脚本不在本模块的类路径上（`platform-architecture-test` 不依赖 `platform-test-support`），
 * 因此直接从工作区按相对路径读取——`user.dir` 是模块目录，向上找到 `settings.gradle.kts` 即仓库根。
 */
class SchemaTemplateConsistencyTest {

    /** 上下文包名前缀 → 模版脚本文件名。新增上下文时必须在此登记（否则本守卫不覆盖它）。 */
    private val contextSchemas: Map<String, String> = linkedMapOf(
        "identityaccess" to "identity-schema.sql",
        "orgstructure" to "org-schema.sql",
        "staffing" to "staffing-schema.sql",
        "enrollment" to "enrollment-schema.sql",
        "attendance" to "attendance-schema.sql",
        "billing" to "billing-schema.sql",
        "platformtenant" to "tenant-schema.sql",
    )

    @Test
    fun `每个实体建的表都必须在对应上下文的模版脚本里登记`() {
        val violations = mutableListOf<String>()
        var scannedEntities = 0
        contextSchemas.forEach { (packageRoot, schemaFile) ->
            val templates = templateTables(schemaFile)
            assertTrue(
                templates.isNotEmpty(),
                "模版脚本 $schemaFile 里一张表都没解析出来：路径不对或脚本写法变了（守卫会静默空跑）",
            )
            val tables = entityTableNames(packageRoot)
            scannedEntities += tables.size
            tables.forEach { table ->
                if (table !in templates) {
                    violations += "$schemaFile 缺少表 $table（实体在 com.kmpc.$packageRoot 下）"
                }
            }
        }
        // 与 ImportSanityTest 同一个思路：规则本身也可能"什么也没扫到"而显示通过。
        assertTrue(
            scannedEntities >= 12,
            "只扫到 $scannedEntities 张实体表，明显偏少——守卫很可能空跑了" +
                "（ArchUnit 导入范围、`@Entity` 注解名或本类的包名前缀映射写错了）。" +
                "本守卫只有在真的扫到实体表时才有意义。",
        )
        assertTrue(
            violations.isEmpty(),
            "实体建了表、但测试基座的模版脚本里没有登记这些表：\n${violations.joinToString("\n")}\n" +
                "后果：真库 IT 会在运行期抛 `Table 'kmp5.<表>_<tenantId>' doesn't exist`，" +
                "而报错信息指向的是一次无关的查询。\n" +
                "修法：在 platform/platform-test-support/src/main/resources/kmp3-context-schema/" +
                "对应的 *-schema.sql 里补 `CREATE TABLE IF NOT EXISTS <表>`（模版表，租户分表由测试基座克隆）。",
        )
    }

    /** 某个上下文包里全部 `@Entity` 类映射的表名。 */
    private fun entityTableNames(packageRoot: String): List<String> {
        val prefix = "com.kmpc.$packageRoot"
        return ArchitectureScope.imported
            .filter { it.packageName == prefix || it.packageName.startsWith("$prefix.") }
            .filter { it.isAnnotatedWith(Entity::class.java) }
            .mapNotNull { entity ->
                val table = entity.tryGetAnnotationOfType(Table::class.java)
                    .map { it.name }
                    .orElse(null)
                assertTrue(
                    !table.isNullOrBlank(),
                    "${entity.fullName} 是 @Entity 但没有显式 @Table(name = ...)：" +
                        "表名会退化成类名，测试基座的模版脚本与真库都会对不上。",
                )
                table
            }
            .distinct()
    }

    /** 模版脚本里 `CREATE TABLE IF NOT EXISTS` 的表名。 */
    private fun templateTables(schemaFile: String): Set<String> {
        val file = File(repoRoot(), "platform/platform-test-support/src/main/resources/kmp3-context-schema/$schemaFile")
        assertTrue(file.isFile, "模版脚本不存在：${file.absolutePath}")
        return CREATE_TABLE
            .findAll(file.readText())
            .map { it.groupValues[1] }
            .toSet()
    }

    private fun repoRoot(): File {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").isFile) return dir
            dir = dir.parentFile
        }
        error("找不到仓库根（settings.gradle.kts）：从 ${System.getProperty("user.dir")} 向上没有找到")
    }

    private companion object {

        /** 大小写不敏感，容忍脚本里的多空格与换行。 */
        val CREATE_TABLE = Regex(
            pattern = """CREATE\s+TABLE\s+IF\s+NOT\s+EXISTS\s+`?([A-Za-z0-9_]+)`?""",
            option = RegexOption.IGNORE_CASE,
        )
    }
}
