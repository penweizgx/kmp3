plugins {
    kotlin("jvm") version "2.3.21"
    kotlin("plugin.spring") version "2.3.21" apply false
    kotlin("plugin.noarg") version "2.3.21" apply false
    id("org.springframework.boot") version "4.1.1" apply false
    id("io.spring.dependency-management") version "1.1.7" apply false
}

allprojects {
    group = "com.kmpc"
    version = "0.0.1-SNAPSHOT"
    repositories {
        mavenCentral()
    }
}

subprojects {
    // 只给「真模块」应用 Kotlin/JVM 插件：`platform/`、`bounded-contexts/`、`app/` 是**纯目录聚合**
    // 项目（自身没有 build 脚本），它们不该被当成 JVM 模块——否则每个聚合目录都会产出一个
    // 空 jar（`platform-0.0.1-SNAPSHOT.jar`、`bounded-contexts-0.0.1-SNAPSHOT.jar`），
    // 既污染产物又让"目录下出现了什么"的判定失真（Phase 0.7 的 ImportSanityTest 曾被它误报）。
    // 约定：**叶子模块必须有 build.gradle.kts**，这在本仓库全部模块上都成立。
    if (!buildFile.exists()) return@subprojects

    apply(plugin = "org.jetbrains.kotlin.jvm")

    java {
        toolchain {
            languageVersion = JavaLanguageVersion.of(21)
        }
    }

    dependencies {
        "implementation"(platform("org.springframework.boot:spring-boot-dependencies:4.1.1"))
        "testImplementation"(platform("org.springframework.boot:spring-boot-dependencies:4.1.1"))
        "testImplementation"("org.jetbrains.kotlin:kotlin-test-junit5")
        "testRuntimeOnly"("org.junit.platform:junit-platform-launcher")
    }

    tasks.withType<Test> {
        useJUnitPlatform()
    }

    // 构建级禁令（Phase 0.6）：每个模块的 check 都会触发一次，本地 ./gradlew build 同样生效
    tasks.named("check") {
        dependsOn(rootProject.tasks.named("verifyDependencyRules"))
    }
}

// ── 依赖禁令（Phase 0.6）────────────────────────────────────────────────────
// 白名单外的一律失败。三条禁令都来自已接受的 ADR 或明确的架构决定，违反它们不会在编译或运行时立刻暴露：
// 1. 禁用 H2（ADR-0004）：开发与测试统一真实 MySQL，内存库会让"测试通过、生产失败"重新回来；
// 2. 禁用把 platform-test-support 放进 main 依赖（ADR-0004）：它是测试专用模块，
//    一旦泄漏到 main，生产制品会带上测试语义的连接配置；
// 3. API 文档工具（springdoc / swagger 注解 / knife4j）只允许出现在组合根：它是**跨全部上下文**的
//    横切设施，一旦某个上下文依赖它，那个上下文就把"HTTP 契约怎么描述"变成了自己的编译期依赖
//    （注解会顺着 DTO 扩散到领域边界），而且模块测试的上下文会连带启动文档扫描。
//    需要给某个上下文的字段补文档注解时，先在这里登记模块与理由，而不是默默加依赖。
// 配置期就把声明收集成纯数据，执行期不再访问 Project（兼容 Gradle 的严格模式与配置缓存）。
val mainConfigurations = setOf("api", "implementation", "compileOnly", "runtimeOnly", "annotationProcessor")

data class DeclaredDependency(val module: String, val configuration: String, val notation: String, val group: String?, val name: String)

val declaredMainDependencies: List<DeclaredDependency> = subprojects.flatMap { module ->
    module.configurations
        .filter { it.name in mainConfigurations }
        .flatMap { configuration ->
            configuration.dependencies.map { dependency ->
                DeclaredDependency(
                    module = module.path,
                    configuration = configuration.name,
                    notation = dependency.group?.let { "${it}:${dependency.name}" } ?: dependency.name,
                    group = dependency.group,
                    name = dependency.name,
                )
            }
        }
}

val forbiddenDependencies = mapOf(
    "com.h2database" to "禁止使用 H2 内存库：开发与测试统一真实 MySQL（docs/adr/0004-test-dev-unified-real-mysql.md）",
)

// API 文档工具：组 → 允许出现的模块白名单。空集合代表"任何模块都不许直接依赖"。
val apiDocsDependencyGroups = mapOf(
    "org.springdoc" to setOf(":app:kmp3-app"),
    "io.swagger" to setOf(":app:kmp3-app"),
    "com.github.xiaoymin" to setOf(":app:kmp3-app"),
)

tasks.register("verifyDependencyRules") {
    group = "verification"
    description = "校验依赖禁令：不得引入 H2、不得把 platform-test-support 放进 main 依赖、API 文档工具只能出现在组合根"

    // 输入参与最新检查：声明变化才重跑
    inputs.property("declared", declaredMainDependencies.map { "${it.module}:${it.configuration}:${it.notation}" })

    doLast {
        val violations = mutableListOf<String>()
        for (dependency in declaredMainDependencies) {
            forbiddenDependencies[dependency.group]?.let { reason ->
                violations += "${dependency.module} 的 ${dependency.configuration} 依赖了 ${dependency.notation} —— $reason"
            }
            if (dependency.name.contains("platform-test-support")) {
                violations += "${dependency.module} 的 ${dependency.configuration} 依赖了 ${dependency.notation} —— " +
                    "platform-test-support 是测试专用模块（连接配置与模版表脚本），只能出现在 test* 配置里"
            }
            apiDocsDependencyGroups[dependency.group]?.let { allowedModules ->
                if (dependency.module !in allowedModules) {
                    violations += "${dependency.module} 的 ${dependency.configuration} 依赖了 ${dependency.notation} —— " +
                        "API 文档工具只允许出现在 ${allowedModules.joinToString()}（组合根）：它是跨全部上下文的横切设施，" +
                        "上下文一旦依赖它，注解会顺着 DTO 扩散、模块测试也会连带启动文档扫描。" +
                        "确有需要时先在根构建的 apiDocsDependencyGroups 里登记模块与理由"
                }
            }
        }

        if (violations.isNotEmpty()) {
            throw GradleException("依赖禁令校验失败（${violations.size} 项）：\n" + violations.joinToString("\n") { " - $it" })
        }
        logger.lifecycle("依赖禁令校验通过：${declaredMainDependencies.size} 条 main 依赖声明均合规")
    }
}
