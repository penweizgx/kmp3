package com.kmpc.architecture

import com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses
import java.io.File
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test

/**
 * enrollment 跨上下文隔离守卫（Q13 裁决，2026-10-10）：同时通过 ArchUnit 依赖规则与
 * 原生 SQL 源码扫描禁止直连 `org-structure` 实现或直读 `t_clazz*` 表（仅允许走 `_contracts` 端口）。
 * 动机与风险说明见 `docs/backend/design-notes/platform-and-app.md` §3.1。
 */
class EnrollmentIsolationRulesTest {

    @Test
    fun `enrollment 不得依赖其它限界上下文的实现`() {
        noClasses()
            .that().resideInAPackage("com.kmpc.enrollment..")
            .should().dependOnClassesThat()
            .resideInAnyPackage(
                "com.kmpc.orgstructure..",
                "com.kmpc.staffing..",
                "com.kmpc.identityaccess..",
                "com.kmpc.platformtenant..",
            )
            .because(
                "enrollment 与其它上下文之间只能通过 bounded-contexts/_contracts 的端口/事件往返" +
                    "（AGENTS.md 的边界纪律）。直接依赖对方的实现类会把两个上下文的表结构与发布节奏耦死：" +
                    "对方改一次实体/仓储，enrollment 会在自己的用例里以莫名其妙的空值炸掉。" +
                    "需要的班级能力请走 com.kmpc.contracts.port.ClazzQueryPort。",
            )
            .check(ArchitectureScope.imported)
    }

    @Test
    fun `enrollment 不得用原生 SQL 直读 org-structure 的表`() {
        val offenders = enrollmentSourceFiles()
            .mapNotNull { file ->
                val hit = FORBIDDEN_NATIVE_SQL.find(file.readText())
                hit?.let { "${file.relativeTo(moduleRoot())}: ${it.value}" }
            }
        assertTrue(
            offenders.isEmpty(),
            "enrollment 里出现了对 org-structure 租户表的原生 SQL 访问：\n${offenders.joinToString("\n")}\n" +
                "后果：① 表结构被耦死（org 改一次列，这里以奇怪的空值报错）；" +
                "② 手写表名极容易漏掉 `_<tenantId>` 分表后缀，读到模版表或别的租户；" +
                "③ 在读期/结束日上出现第二套口径。\n" +
                "修法：改用 com.kmpc.contracts.port.ClazzQueryPort 取班级快照（S2 起使用）。",
        )
    }

    /** enrollment 模块下的全部 Kotlin 源文件（main + test，跳过 build 产物）。 */
    private fun enrollmentSourceFiles(): List<File> {
        val root = File(moduleRoot(), "src")
        assertTrue(root.isDirectory, "enrollment 模块源码目录不存在：${root.absolutePath}")
        return root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
    }

    private fun moduleRoot(): File {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").isFile) {
                return File(dir, "bounded-contexts/enrollment")
            }
            dir = dir.parentFile
        }
        error("找不到仓库根（settings.gradle.kts）：从 ${System.getProperty("user.dir")} 向上没有找到")
    }

    private companion object {

        /**
         * 只匹配 **SQL 语境**里的表名（`from t_clazz` / `join t_clazz`…），**不是**整篇文本里的
         * `t_clazz` 字样：enrollment 的 KDoc 会写"本模块不直接读 `t_clazz*`"来解释这条纪律，
         * 把注释也算违规会让守卫逼着人别写文档。
         */
        val FORBIDDEN_NATIVE_SQL = Regex(
            pattern = """\b(from|join|into|update|delete\s+from)\s+`?t_""" +
                """(clazz|org_node|academic_term|calendar)\b""",
            option = RegexOption.IGNORE_CASE,
        )
    }
}
