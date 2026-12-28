package com.kmpc.architecture

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue
import jakarta.persistence.Entity

/**
 * "规则不空跑"的守护用例。
 *
 * ArchUnit 的规则若匹配不到任何类，会**通过**而不是失败。于是最危险的失败模式是：
 * 某个模块忘了加进本模块的依赖 → 它的代码根本不在扫描范围内 → 架构安检形同虚设却显示全绿。
 * 这个用例盯住这一点：类路径里必须能找到各平台模块、组合根与每个限界上下文的关键类。
 *
 * Phase 0.7（ADR-0006）修掉了本用例的两个真实缺陷：
 * 1. **`_` 前缀目录误判**：`bounded-contexts/_contracts/` 会被 `listFiles` 当成一个限界上下文，
 *    而它的包名是 `com.kmpc.contracts.*`，永远匹配不上 `contains("._contracts.")` → CI 必红。
 * 2. **kebab-case 目录名 ≠ 包名片段**：`org-structure` / `platform-tenant` / `identity-access` /
 *    `course-content` 不能直接做 Kotlin 包名，原判据 `contains(".$context.")` 对这些名字必然失败。
 *    改为显式映射表（ADR-0006 是这张表的依据），同时要求**未登记的目录名直接判失败**——
 *    保住"新增上下文必须接线"这条防线，又消除假失败。
 */
class ImportSanityTest {

    private val importedNames: Set<String> = ArchitectureScope.imported.map { it.fullName }.toSet()

    /** 仓库根目录。Gradle 测试的工作目录是模块目录，因此根在两级之上。 */
    private val repositoryRoot: File = File("../..")

    private val boundedContextsDir: File = File(repositoryRoot, "bounded-contexts")

    /**
     * 限界上下文目录名 → Kotlin 包根（唯一事实来源，依据 [docs/adr/0006]）。
     *
     * 目录名保持 kebab-case 与 `ddd-modeling-v2/` 同构（计划 P1 铁律），包名去掉连字符。
     */
    private val contextPackages: Map<String, String> = mapOf(
        "billing" to "com.kmpc.billing",
        "attendance" to "com.kmpc.attendance",
        "dictionary" to "com.kmpc.dictionary",
        "enrollment" to "com.kmpc.enrollment",
        "staffing" to "com.kmpc.staffing",
        "org-structure" to "com.kmpc.orgstructure",
        "identity-access" to "com.kmpc.identityaccess",
        "course-content" to "com.kmpc.coursecontent",
        "platform-tenant" to "com.kmpc.platformtenant",
        "access-log" to "com.kmpc.accesslog",
    )

    /** 契约模块：不是限界上下文（没有四层），但同样必须接入扫描范围。 */
    private val contractsDirName = "_contracts"

    private val contractsPackage = "com.kmpc.contracts"

    @Test
    fun `扫描范围必须覆盖所有平台模块与组合根`() {
        val expected = listOf(
            "com.kmpc.platform.domain.AggregateRoot",           // platform-domain
            "com.kmpc.platform.persistence.tenant.TenantContext", // platform-persistence
            "com.kmpc.platform.persistence.tenant.TenantTableValidator",
            "com.kmpc.platform.outbox.OutboxRecorder",          // platform-outbox
            "com.kmpc.kmp3.DemoApplication",                    // app 组合根
        )
        val missing = expected.filterNot { it in importedNames }
        assertTrue(
            missing.isEmpty(),
            "以下类不在 ArchUnit 扫描范围内，说明 platform-architecture-test 的依赖漏了对应模块：" +
                "$missing（见该模块 build.gradle.kts 的 testImplementation）",
        )
    }

    @Test
    fun `每个已存在的限界上下文都必须接入扫描范围`() {
        if (!boundedContextsDir.isDirectory) {
            return // 还没有业务模块（Phase 1 起）：分层规则此时靠 allowEmptyShould 放行
        }
        val contextDirs = boundedContextsDir.listFiles { file -> file.isDirectory }
            // 只认「真模块」：目录下必须有 build.gradle.kts。
            // 仅仅存在一个目录不算限界上下文——Gradle 会为纯目录聚合项目建 `build/` 产物目录，
            // 把产物目录当成"忘了接线的上下文"会让这条守卫变成假警报（Phase 0.7 实际踩到过）。
            ?.filter { File(it, "build.gradle.kts").isFile }
            ?.map { it.name }
            // `_` 前缀是契约/共享目录，不是限界上下文（ADR-0006「代价与必须同步的改动」）
            ?.filterNot { it.startsWith("_") }
            .orEmpty()

        val unregistered = contextDirs.filterNot { it in contextPackages }
        assertTrue(
            unregistered.isEmpty(),
            "以下目录没有在 ImportSanityTest 的 contextPackages 里登记包名：$unregistered —— " +
                "kebab-case 目录名不能直接做 Kotlin 包名，请显式登记（依据 docs/adr/0006）",
        )

        val unwired = contextDirs.filter { context ->
            val packageRoot = contextPackages.getValue(context)
            hasKotlinSources(context) && importedNames.none { it.startsWith("$packageRoot.") }
        }
        assertTrue(
            unwired.isEmpty(),
            "以下限界上下文有源码但不在 ArchUnit 扫描范围内，它的分层/隔离规则不会生效：" +
                "$unwired —— 请在 platform-architecture-test/build.gradle.kts 里补 " +
                "testImplementation(project(\":bounded-contexts:<上下文>\"))",
        )
    }

    @Test
    fun `契约模块必须接入扫描范围且不含实体`() {
        val contractsDir = File(boundedContextsDir, contractsDirName)
        if (!contractsDir.isDirectory) return

        assertTrue(
            importedNames.any { it.startsWith("$contractsPackage.") },
            "契约模块 $contractsDirName 不在 ArchUnit 扫描范围内：" +
                "它是跨上下文唯一出口，漏接线比漏接线一个业务上下文更危险",
        )

        // 契约模块只放「事件负载 + 端口接口 + 值对象快照」（计划 §2.2 补充）。
        // 一旦出现 JPA 实体，说明有人把读模型或聚合搬了进来，跨上下文随即变成共享数据库。
        val entities = ArchitectureScope.imported
            .filter { it.isAnnotatedWith(Entity::class.java) }
            .filter { it.packageName.startsWith(contractsPackage) }
            .map { it.fullName }
        assertTrue(
            entities.isEmpty(),
            "契约模块不得包含 JPA 实体（ADR-0006）：$entities —— " +
                "契约只承载事件负载、端口接口与值对象快照",
        )
    }

    @Test
    fun `每个已接入的上下文必须四层齐全`() {
        if (!boundedContextsDir.isDirectory) return
        val layers = listOf("domain", "application", "infrastructure", "api")

        val incomplete = mutableListOf<String>()
        for ((context, packageRoot) in contextPackages) {
            if (!hasKotlinSources(context)) continue // 尚未开工的上下文不参与
            for (layer in layers) {
                if (importedNames.none { it.startsWith("$packageRoot.$layer.") }) {
                    incomplete += "$context 缺 $layer 层（应有包 $packageRoot.$layer）"
                }
            }
        }
        assertTrue(
            incomplete.isEmpty(),
            "以下上下文四层不全：$incomplete。\n" +
                "这条断言是 LayeringRulesTest 里 allowEmptyShould(true) 的**安全前提**：" +
                "只有『每个已接入上下文的每一层都真有类』，那四条分层规则才不可能空跑通过" +
                "（ADR-0006 已接受的代价，用这条用例补偿）。",
        )
    }

    @Test
    fun `领域与实体规则必须匹配到实际存在的类`() {
        val domainClasses = importedNames.filter { it.contains(".domain.") }
        assertTrue(domainClasses.isNotEmpty(), "领域包下没有任何类，『领域层不得依赖框架』规则会空跑通过")

        val entityClasses = ArchitectureScope.imported.filter { it.isAnnotatedWith(Entity::class.java) }
        assertTrue(
            entityClasses.size >= 3,
            "扫描到的实体只有 ${entityClasses.size} 个，少于预期——实体规则可能空跑：" +
                entityClasses.map { it.fullName },
        )
    }

    /** 该上下文模块是否已有 main 源码（用于区分"尚未开工"与"忘了接线"）。 */
    private fun hasKotlinSources(context: String): Boolean {
        val sources = File(boundedContextsDir, "$context/src/main/kotlin")
        return sources.walkTopDown().any { it.isFile && it.extension == "kt" }
    }
}
