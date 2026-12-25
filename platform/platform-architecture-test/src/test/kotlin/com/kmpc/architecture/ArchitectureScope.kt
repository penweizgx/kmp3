package com.kmpc.architecture

import com.tngtech.archunit.core.domain.JavaClass
import com.tngtech.archunit.core.domain.JavaClasses
import com.tngtech.archunit.core.importer.ClassFileImporter
import com.tngtech.archunit.core.importer.ImportOption

/**
 * 架构守卫的共享配置与导入结果。
 *
 * 规则全部来自已接受的 ADR 与 `AGENTS.md`，每条都用 `because(...)` 写明依据——
 * 失败信息要能直接告诉后来者"为什么不能这么写、该去看哪份文档"。
 */
object ArchitectureScope {

    /** 扫描范围：整个 `com.kmpc`。 */
    const val BASE_PACKAGE = "com.kmpc"

    /**
     * 六边形分层包名（限界上下文内部四层）。
     *
     * **必须带 `com.kmpc..` 前缀**：只写 `..api..` 这样的模式会把**第三方**包里同样叫 `api`
     * 的包也算进来。Phase 0.7.4 就踩到了：identity-access 的 Redis 吊销集用
     * `io.lettuce.core.api.sync.RedisCommands`，于是"infrastructure 不得依赖 api"这条规则
     * 报了 26 条违规——依赖的是第三方库，不是我们自己的 api 层。
     * 规则要判定的是**我们自己的四层**，因此模式一律以本仓库的包根限定。
     */
    const val DOMAIN_PACKAGE = "com.kmpc..domain.."
    const val APPLICATION_PACKAGE = "com.kmpc..application.."
    const val INFRASTRUCTURE_PACKAGE = "com.kmpc..infrastructure.."
    const val API_PACKAGE = "com.kmpc..api.."

    /**
     * 跨上下文共享契约模块的包根。
     *
     * 它**不是**六边形里的一层：四层（domain/application/infrastructure/api）是**限界上下文内部**的划分，
     * 而 `_contracts` 是所有上下文共用的词汇（事件负载、端口、值对象、对外响应契约），
     * 每一层都可以依赖它。因此它下面的包名不得占用四个层名——见
     * [ArchitectureRules.contractsMustNotUseLayerPackageNames]。
     */
    const val CONTRACTS_PACKAGE = "com.kmpc.contracts.."

    /** 四个分层包名（用于判定"包名是否占用了层名"，见 [CONTRACTS_PACKAGE]）。 */
    val LAYER_PACKAGE_SEGMENTS = setOf("domain", "application", "infrastructure", "api")

    /** 领域层禁止出现的框架依赖（AGENTS：领域层禁止 Spring 依赖；ADR-0001/0002/0005）。 */
    val FRAMEWORK_PACKAGES = arrayOf(
        "org.springframework..",
        "jakarta.persistence..",
        "jakarta.transaction..",
        "org.hibernate..",
        "com.alibaba.druid..",
        "tools.jackson..",
        "com.fasterxml.jackson..",
    )

    /** 实体映射里的关联注解：ADR-0005 规定聚合之间只用 ID 列，不映射对象引用。 */
    val ASSOCIATION_ANNOTATIONS = arrayOf(
        "jakarta.persistence.OneToMany",
        "jakarta.persistence.ManyToOne",
        "jakarta.persistence.OneToOne",
        "jakarta.persistence.ManyToMany",
        "jakarta.persistence.JoinColumn",
    )

    /**
     * HTTP 方法注解里**禁用**的那些（2026-09-23 维护者口径，见 AGENTS.md）。
     *
     * 全部端点只用 `@GetMapping` 与 `@PostMapping`：GET 只读、POST 承担全部写操作，
     * 动作语义由路径表达。理由见 AGENTS.md「HTTP 方法只用 GET / POST」——
     * 前端只有"读"与"写"两条路径，多一种方法就多一条要测、要在网关放行的分支。
     *
     * 判据是**注解的全限定名**（不引 Spring 的类）：本模块的类路径上只有各上下文的
     * `implementation` 依赖，注解类不一定可加载；读字节码里的注解类型名不需要它可加载。
     */
    val FORBIDDEN_MAPPING_ANNOTATIONS = arrayOf(
        "org.springframework.web.bind.annotation.PutMapping",
        "org.springframework.web.bind.annotation.DeleteMapping",
        "org.springframework.web.bind.annotation.PatchMapping",
    )

    /** 字段注入注解（构造器注入优先）。 */
    val FIELD_INJECTION_ANNOTATIONS = arrayOf(
        "org.springframework.beans.factory.annotation.Autowired",
        "org.springframework.beans.factory.annotation.Value",
        "jakarta.inject.Inject",
        "jakarta.persistence.PersistenceContext",
        "jakarta.persistence.PersistenceUnit",
    )

    /**
     * Kotlin data class 的判别依据。
     *
     * ArchUnit 只认字节码，看不到 Kotlin 的 `data` 修饰符；但 data class 必然生成
     * `copy(...)` 方法，用 `copy` 作为判据足够可靠（普通类不会凭空有 `copy`）。
     */
    fun looksLikeKotlinDataClass(javaClass: JavaClass): Boolean =
        javaClass.methods.any { it.name == "copy" && it.rawParameterTypes.isNotEmpty() }

    /**
     * 导入全部 main 字节码（排除 test 源集）。
     *
     * 被测模块的字节码来自 `platform-architecture-test` 的依赖声明：
     * **新增模块后必须在 `build.gradle.kts` 里追加依赖**，否则它的代码不会被任何规则扫描。
     * `ImportSanityTest` 会用一组关键类断言"类路径确实配好了"，防止规则集体空跑却显示通过。
     */
    val imported: JavaClasses by lazy {
        ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages(BASE_PACKAGE)
    }
}
