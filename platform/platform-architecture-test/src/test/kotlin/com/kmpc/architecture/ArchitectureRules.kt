package com.kmpc.architecture

import com.kmpc.architecture.ArchitectureScope.API_PACKAGE
import com.kmpc.architecture.ArchitectureScope.APPLICATION_PACKAGE
import com.kmpc.architecture.ArchitectureScope.ASSOCIATION_ANNOTATIONS
import com.kmpc.architecture.ArchitectureScope.CONTRACTS_PACKAGE
import com.kmpc.architecture.ArchitectureScope.DOMAIN_PACKAGE
import com.kmpc.architecture.ArchitectureScope.FIELD_INJECTION_ANNOTATIONS
import com.kmpc.architecture.ArchitectureScope.FORBIDDEN_MAPPING_ANNOTATIONS
import com.kmpc.architecture.ArchitectureScope.FRAMEWORK_PACKAGES
import com.kmpc.architecture.ArchitectureScope.INFRASTRUCTURE_PACKAGE
import com.kmpc.architecture.ArchitectureScope.LAYER_PACKAGE_SEGMENTS
import com.kmpc.architecture.ArchitectureScope.looksLikeKotlinDataClass
import com.tngtech.archunit.core.domain.JavaClasses
import com.tngtech.archunit.core.domain.JavaField
import com.tngtech.archunit.core.domain.JavaModifier
import jakarta.persistence.MappedSuperclass
import java.util.Optional
import com.tngtech.archunit.base.HasDescription
import com.tngtech.archunit.lang.ArchCondition
import com.tngtech.archunit.lang.ArchRule
import com.tngtech.archunit.lang.ConditionEvents
import com.tngtech.archunit.lang.SimpleConditionEvent
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition.fields
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition.methods
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses
import jakarta.persistence.Entity

/**
 * 架构守卫规则集（Phase 0.6）。
 *
 * 这些规则把已接受 ADR 里的硬约束从"文档里的规范"变成"CI 里的失败条件"。
 * 每条规则的 `because(...)` 与失败信息都写清依据与后果，报错本身就是说明文档。
 */
object ArchitectureRules {

    /** 领域层不得依赖任何框架（AGENTS：领域层禁止 Spring 依赖；ADR-0001/0002/0005）。 */
    val domainMustNotDependOnFrameworks: ArchRule =
        noClasses()
            .that().resideInAPackage(DOMAIN_PACKAGE)
            .should().dependOnClassesThat().resideInAnyPackage(*FRAMEWORK_PACKAGES)
            .because(
                "领域层必须能脱离框架单独测试与推理；引入 Spring/JPA/Druid/Jackson 会让业务规则" +
                    "与运行环境耦合（AGENTS.md「领域层禁止 Spring 依赖」）"
            )

    /** 平台领域模块不得依赖持久化/发件箱实现（模块依赖必须单向）。 */
    val platformDomainMustNotDependOnPlatformImplementation: ArchRule =
        noClasses()
            .that().resideInAPackage("com.kmpc.platform.domain..")
            .should().dependOnClassesThat()
            .resideInAnyPackage("com.kmpc.platform.persistence..", "com.kmpc.platform.outbox..")
            .because("依赖方向必须是 domain ← persistence ← outbox；反过来会让领域基座被技术实现绑死")

    /**
     * 六边形分层（对限界上下文内部四层生效；业务模块尚未存在，规则先就位）。
     *
     * domain ← application ← infrastructure；api 只依赖 application/domain。
     *
     * `allowEmptyShould(true)` 的说明：ArchUnit 1.5 起，规则**匹配不到任何类就判失败**
     * （这是好事——它防的正是"规则空跑却显示通过"）。但 application/infrastructure/api
     * 三层今天还不存在（Phase 1 起才有业务模块），所以这里显式放行空匹配；
     * 代价是"新增模块忘接线"不会被这四条规则发现，改由 `ImportSanityTest` 兜住：
     * 只要 `bounded-contexts/` 下出现了模块目录，它就必须出现在扫描范围里。
     */
    val layeredArchitecture: List<ArchRule> = listOf(
        noClasses().that().resideInAPackage(DOMAIN_PACKAGE)
            .should().dependOnClassesThat()
            .resideInAnyPackage(APPLICATION_PACKAGE, INFRASTRUCTURE_PACKAGE, API_PACKAGE)
            .because("domain 是最内层，不得反向依赖外层（六边形架构，REFACTORING_PLAN §2.1）")
            .allowEmptyShould(true),
        noClasses().that().resideInAPackage(APPLICATION_PACKAGE)
            .should().dependOnClassesThat().resideInAnyPackage(INFRASTRUCTURE_PACKAGE, API_PACKAGE)
            .because("application 通过端口调用外部，不得直接依赖 infrastructure/api 实现")
            .allowEmptyShould(true),
        noClasses().that().resideInAPackage(API_PACKAGE)
            .should().dependOnClassesThat().resideInAPackage(INFRASTRUCTURE_PACKAGE)
            .because("api 层只做协议转换，不得绕过 application 直接触达基础设施")
            .allowEmptyShould(true),
        noClasses().that().resideInAPackage(INFRASTRUCTURE_PACKAGE)
            .should().dependOnClassesThat().resideInAPackage(API_PACKAGE)
            .because("infrastructure 不得依赖 api（端口适配器不应反向依赖入站协议）")
            .allowEmptyShould(true),
    )

    /**
     * 共享契约模块的包名不得占用四个分层名（2026-09-18 统一返回体改造时新增）。
     *
     * ## 为什么需要这条
     *
     * 分层规则用的是**包名模式** `com.kmpc..api..`（见 [API_PACKAGE]）。统一返回体的基础类型
     * （`ApiResponse` / `ErrorCode` / `BizException`）一开始放在 `com.kmpc.contracts.api`，
     * 于是**四条分层规则同时误判**：domain、application、infrastructure 依赖这些类型
     * 全被判成"反向依赖外层"（共 60+ 处）——而它们本就是每一层都该能用的共享契约。
     * 这与 `io.lettuce.core.api` 被误判是同一类问题：**模式匹配到了"名字里恰好有 api"的包**。
     *
     * 判据是"包名"，不是"内容"：共享契约放哪一层都可以，但不该让守卫以为它是某一层。
     * 改名（`api` → `response`）之外，这条规则让同类事故不会再出现——**命名问题用命名规则守**。
     */
    val contractsMustNotUseLayerPackageNames: ArchRule =
        classes()
            .that().resideInAPackage(CONTRACTS_PACKAGE)
            .should(
                notSatisfying("包名不得使用四个分层名（domain/application/infrastructure/api）") { javaClass ->
                    javaClass.packageName.split('.').none { it in LAYER_PACKAGE_SEGMENTS }
                },
            )
            .because(
                "共享契约模块不是六边形的一层，包名占用层名会让分层规则（按包名匹配）误判整个模块：" +
                    "每一层依赖它都会被当成反向依赖外层（2026-09-18 实际发生了 60+ 处误判）"
            )

    /** 每个 `@Entity` 必须标注 `@TenantTable`（ADR-0001）。 */
    val entitiesMustDeclareTenantTable: ArchRule =
        classes()
            .that().areAnnotatedWith(Entity::class.java)
            .should().beAnnotatedWith(com.kmpc.platform.persistence.tenant.TenantTable::class.java)
            .because("未声明租户范围的实体在表级隔离下等于没有隔离保护（ADR-0001；启动校验器也会拒绝启动）")

    /**
     * 实体不得声明关联注解（ADR-0005）。
     *
     * 聚合之间只存 ID 列：既避免懒加载/N+1 与跨聚合级联，也让实体可以保持 `final`（不依赖代理）。
     */
    val entitiesMustNotMapAssociations: ArchRule =
        fields()
            .that().areDeclaredInClassesThat().areAnnotatedWith(Entity::class.java)
            .should(
                notSatisfying("不得声明 JPA 关联注解") { field ->
                    field.annotations.none { it.rawType.fullName in ASSOCIATION_ANNOTATIONS }
                },
            )
            .because("聚合之间只存 ID 列，不映射对象引用（ADR-0005：避免懒加载/N+1 与跨聚合级联）")

    /** 实体不得使用 Kotlin data class（ADR-0005）。 */
    val entitiesMustNotBeDataClasses: ArchRule =
        classes()
            .that().areAnnotatedWith(Entity::class.java)
            .should(notSatisfying("不得是 Kotlin data class") { javaClass -> !looksLikeKotlinDataClass(javaClass) })
            .because("data class 的 equals/hashCode 基于全部字段，实体进入集合后状态变化即错乱（ADR-0005）")

    /** 实体字段不得是 final（Kotlin `val`）（ADR-0005）。 */
    val entityFieldsMustNotBeFinal: ArchRule =
        fields()
            .that().areDeclaredInClassesThat().areAnnotatedWith(Entity::class.java)
            .and().areNotStatic()
            .should().notBeFinal()
            .because("Kotlin `val` 编译成 final 字段，写入依赖反射；一旦被跳过就是静默读回默认值（ADR-0005）")

    /**
     * 单列代理主键的列名必须是 `id`（ADR-0005 §14）。
     *
     * 表名已经表达了"这是什么"，主键再叫 `account_id` 只是把表名重复一遍；统一成 `id` 之后
     * 实体属性与领域聚合的 `id` 对齐，映射代码不再需要"换名"。**联合主键**（集合表：
     * `t_role_resource` 等）没有独立主键，按各自 `*_id` 保留；**自然键**（`p_resource.code`
     * 权限码、`p_seq_counter.name`）与**跨表共享键**（发件箱三张表的 `event_id`）在
     * [SINGLE_COLUMN_ID_EXCEPTIONS] 里显式登记——例外必须写进这张表并给出理由，
     * 否则规则会拦住它（"例外在代码里可读"比"例外在某个人的记忆里"可靠）。
     */
    val singleColumnIdMustBeNamedId: ArchRule =
        classes()
            .that().areAnnotatedWith(Entity::class.java)
            .or().areAnnotatedWith(MappedSuperclass::class.java)
            .should(
                notSatisfying("单列代理主键的列名必须是 id（例外见 SINGLE_COLUMN_ID_EXCEPTIONS）") { javaClass ->
                    val idFields = javaClass.fields.filter(::isIdField)
                    // 联合主键（@EmbeddedId / @IdClass）不走这条规则：`@Id` 字段不止一个或压根没有
                    idFields.size != 1 ||
                        columnNameOf(idFields.single()) == "id" ||
                        "${javaClass.simpleName}.${idFields.single().name}" in SINGLE_COLUMN_ID_EXCEPTIONS
                },
            )
            .because(
                "单列代理主键统一叫 `id`，与领域聚合的 `id` 对齐；例外（自然键、共享键）" +
                    "必须在 SINGLE_COLUMN_ID_EXCEPTIONS 里登记并写明理由（ADR-0005 §14）"
            )

    /**
     * id 列的**类型**必须是 `bigint`（Kotlin `Long`）（2026-09-20 维护者口径）。
     *
     * 与 [singleColumnIdMustBeNamedId] 成对：那条管"叫什么名字"，这条管"是什么类型"。
     * 归一之前全仓的 id 是 `varchar` 字符串（雪花 id + 拼接收敛编号混用），代价是每个 id 都要问
     * "这是字符串还是数字"、编号要靠字符串拼接、跨表比较要先判长度。归一之后
     * **不存在"字符串 id"形态**，例外只有两类字符串语义的列，登记在 [STRING_ID_COLUMNS]：
     * `event_id`（UUID）与 `aggregate_id`（发件箱通用字段）；另有一类"列名只能叫 `id`"的例外
     * 按实体登记在 [ENTITY_SCOPED_STRING_ID_COLUMNS]。
     *
     * 判据是**列名**（`@Column(name=…)`，缺省用属性名）而不是注解：id 列有一半不带 `@Id`
     * （外键列、集合表的列），只查主键会让这条规则漏掉真正会漂移的那些。
     */
    val idColumnsMustBeLong: ArchRule =
        classes()
            .that().areAnnotatedWith(Entity::class.java)
            .or().areAnnotatedWith(MappedSuperclass::class.java)
            .should(
                notSatisfying("id 列的类型必须是 bigint（Kotlin Long，例外见 STRING_ID_COLUMNS）") { javaClass ->
                    javaClass.fields
                        .filter { !it.modifiers.contains(JavaModifier.STATIC) }
                        // 集合型字段（`@ElementCollection Set<Long> departmentIds` 映射成 `department_id` 列）
                        // 不是"一个 id 列"：它的元素类型由泛型自己保证，这里按类型名放行
                        .filter { !it.rawType.fullName.startsWith("java.util.") }
                        .filter(::isIdColumn)
                        .all { field ->
                            // 比的是**类型名**：ArchUnit 的 `rawType` 也是 `JavaClass`（不是 `Class`），
                            // 拿它与 `Long::class.java` 比较永远不相等——实测让规则对 11 个实体全部误报
                            val type = field.rawType.fullName
                            type == "long" ||
                                type == "java.lang.Long" ||
                                columnNameOf(field) in STRING_ID_COLUMNS
                        }
                },
            )
            .because(
                "所有 id 列一律 `bigint` / `Long`（ADR-0005 §14）；字符串语义的例外只有 " +
                    "`event_id`（UUID）与 `aggregate_id`（发件箱通用字段），" +
                    "以及 ENTITY_SCOPED_STRING_ID_COLUMNS 里逐条登记、写明理由的实体级例外"
            )

    /**
     * 乐观锁必须来自 [com.kmpc.platform.persistence.jpa.OptAuditedEntity]（ADR-0005 §14）。
     *
     * 维护者定的 `opt_*` 四列标准（`opt_created_at`/`opt_modified_at`/`opt_version`/`opt_deleted`）
     * 由基类统一声明与维护：时间戳由 `@PrePersist`/`@PreUpdate` 打、`opt_version` 由 Hibernate 推进。
     * 规则因此判定两件事：**实体不得自己声明 `@Version`**（列名与类型会各写各的），
     * 且**只要乐观锁出现在继承链上，就必须来自基类**。
     */
    val optimisticLockingMustComeFromOptAuditedEntity: ArchRule =
        classes()
            .that().areAnnotatedWith(Entity::class.java)
            .should(
                notSatisfying("乐观锁只能来自 OptAuditedEntity（不得自行声明 @Version）") { javaClass ->
                    val declaresVersion = javaClass.fields.any(::isVersionField)
                    val versionAnywhere = javaClass.allFields.any(::isVersionField)
                    val extendsBase = javaClass.allRawSuperclasses.any { it.name == OPT_AUDITED_ENTITY }
                    !declaresVersion && (!versionAnywhere || extendsBase)
                },
            )
            .because(
                "`opt_*` 四列由 OptAuditedEntity 统一声明（时间戳走 @PrePersist/@PreUpdate）；" +
                    "实体自己声明 @Version 会让列名与类型各写各的（ADR-0005 §14）"
            )

    /** 不得使用字段注入（构造器注入优先）。 */
    val noFieldInjection: ArchRule =
        fields()
            .that().areDeclaredInClassesThat().resideInAPackage("com.kmpc..")
            .and().areDeclaredInClassesThat().resideOutsideOfPackage("com.kmpc.architecture..")
            .should(
                notSatisfying("不得使用字段注入") { field ->
                    field.annotations.none { it.rawType.fullName in FIELD_INJECTION_ANNOTATIONS }
                },
            )
            .because("字段注入隐藏依赖、阻碍不变式校验，统一用构造器注入")

    /**
     * **HTTP 方法只用 `GET` / `POST`**（2026-09-23 维护者口径，见 AGENTS.md）。
     *
     * 不得出现 `@PutMapping` / `@DeleteMapping` / `@PatchMapping`：GET 只读、POST 承担全部
     * 写操作，动作语义由路径表达（`/roles/grant`、`/account-link/remove`）。
     *
     * ## 为什么值得一条架构守卫
     *
     * 这条规范靠人记不住：`PUT /{id}` 是几乎所有 REST 习惯里的默认写法，写新端点时手会比脑子快。
     * 而它一旦漏进来，代价是前端多一条要测的路径、网关多一条要放行的分支——
     * 且**没有任何报错**，只有下次有人看接口清单时才会发现"这里混着两种风格"。
     *
     * 与 [noFieldInjection] 同一类：把"约定"变成"CI 的失败条件"，报错信息本身就是说明文档。
     */
    val httpMethodsMustBeGetOrPost: ArchRule =
        methods()
            .should(
                notSatisfying("不得使用 PUT / DELETE / PATCH 映射注解（只用 GET / POST）") { method ->
                    method.annotations.none { it.rawType.fullName in FORBIDDEN_MAPPING_ANNOTATIONS }
                },
            )
            .because(
                "全部端点只用 @GetMapping 与 @PostMapping：前端只有「读」与「写」两条路径，" +
                    "多一种方法就多一条要测、要在网关放行的分支（AGENTS.md「HTTP 方法只用 GET / POST」）"
            )

    /**
     * 全部规则：供 `LayeringRulesTest` 的**聚合用例**执行。
     *
     * ⚠️ 2026-09-18 踩到的坑：这个清单与 [checkAll] 自 Phase 0.6 起就**没有任何用例执行**
     * （每个规则都由自己的 `@Test` 单独 `check(...)`），于是"把规则加进 `all` 就算接线了"
     * 是个假象——新增的 `contractsMustNotUseLayerPackageNames` 加进来后**变异验证照样全绿**。
     * 现在 `LayeringRulesTest` 有一条用例遍历本清单：**加进 `all` 即生效**；
     * 单条规则自己的用例继续保留，用于把失败定位到具体规则。
     */
    val all: List<ArchRule> =
        listOf(
            domainMustNotDependOnFrameworks,
            platformDomainMustNotDependOnPlatformImplementation,
            contractsMustNotUseLayerPackageNames,
            entitiesMustDeclareTenantTable,
            entitiesMustNotMapAssociations,
            entitiesMustNotBeDataClasses,
            entityFieldsMustNotBeFinal,
            singleColumnIdMustBeNamedId,
            idColumnsMustBeLong,
            optimisticLockingMustComeFromOptAuditedEntity,
            noFieldInjection,
            httpMethodsMustBeGetOrPost,
        ) + layeredArchitecture

    /** 在给定类集合上执行全部规则（失败时 ArchUnit 会列出全部违规项）。 */
    fun checkAll(classes: JavaClasses) {
        for (rule in all) {
            rule.check(classes)
        }
    }

    /** `OptAuditedEntity` 的全限定名：`opt_*` 四列标准的唯一实现处（ADR-0005 §14）。 */
    const val OPT_AUDITED_ENTITY: String = "com.kmpc.platform.persistence.jpa.OptAuditedEntity"

    /**
     * **字符串语义**的 id 列（列名 → 理由）：[idColumnsMustBeLong] 的例外。
     *
     * 与 [SINGLE_COLUMN_ID_EXCEPTIONS] 同样的思路——例外必须写进代码并给出理由，
     * 否则规则会拦住它。登记在这里的每一列都满足同一个判据：**它不是某个聚合的代理键**，
     * 只是"名字里有 `id` 的字符串"。真正的代理键（`id`）一律 `bigint`。
     */
    val STRING_ID_COLUMNS: Map<String, String> =
        mapOf(
            "event_id" to
                "UUID：跨表共享的事件标识（同一个值出现在发件箱、幂等记录、租户提示三张表），不是代理键",
            "aggregate_id" to
                "发件箱通用字段：聚合 id 统一按字符串存（领域事件里一律 `id.toString()`），列是 varchar(64)",
            "trace_id" to
                "链路追踪的关联字符串（varchar(64)）：列名以 `_id` 结尾只是命名习惯，它不是任何聚合的代理键。" +
                    "2026-10-01 补登记——`ClazzCommandEntity.traceId` 自 2026-09-28 起一直让本规则报红" +
                    "（`./gradlew build` 因此不绿）；同时删掉了同处的 `\"command_id\"` 死条目：" +
                    "全仓没有任何实体映射该列名（命令幂等表的列名是 `id`），它从来没命中过任何字段",
            "source_command_id" to
                "命令幂等键（UUID，varchar(36)）：`t_clazz_membership.source_command_id` 记的是" +
                    "**产生这条归属的那条命令**的 `commandId`，与 `aggregate_id` / `event_id` 同类——" +
                    "它是跨表共享的字符串标识（同一个值还出现在 `t_enrollment_command.id`），" +
                    "不是归属自己的代理键（归属的代理键是 `id`，`bigint`）。" +
                    "2026-10-10 补登记——S2 引入 `ClazzMembershipEntity.sourceCommandId` 后本规则报红",
        )

    /**
     * 单列主键**不叫** `id` 的例外：`"<实体简单名>.<主键属性名>"` → 理由。
     *
     * 例外集中登记在这里而不是散在实体上，是为了让"为什么这张表的主键不是 id"在代码里可读：
     * 前两条是**跨表共享的事件标识**（同一个值出现在 `t_outbox_event`、`p_consumed_event`、
     * `p_outbox_tenant_hint`，改名会让同一个值有两个名字），第三条是**业务自然键**
     * （权限码是 `@PreAuthorize` 里的字面量，不是从表名派生的代理主键）。
     * 联合主键的集合表（`t_role_resource`、`t_employee_department` …）不需要登记——
     * 规则只看单列 `@Id`。
     */
    val SINGLE_COLUMN_ID_EXCEPTIONS: Map<String, String> =
        mapOf(
            "OutboxEventEntity.eventId" to
                "跨表共享的事件标识（t_outbox_event / p_consumed_event / p_outbox_tenant_hint 是同一个值）",
            "OutboxTenantHintEntity.eventId" to
                "与发件箱事件共享主键的 1:1 表（同上：值就是被引用事件的 id，不是自己生成的代理键）",
            "PermissionResourceEntity.code" to
                "业务自然键：**资源树节点标识**（点分路径，如 `staff.employee.create`）。它是代码里的" +
                    "字面量（树的父子引用、前端按钮渲染开关），改成代理 id 会凭空引入一个没人用的主键，" +
                    "而父子引用还得再存一份 code。注意它**不是**权限码——权限码在 `permission_code` 列，" +
                    "因为同一棵树要在两个形态间保持独立生命周期（改菜单名不该动权限码）",
            "RoleTemplateEntity.templateCode" to
                "业务自然键：**角色模板标识**（点分小写路径，根段 `tpl`，如 `tpl.tenant-admin`）。" +
                    "与 `p_resource.code` 同类——内容由代码声明、启动登记器按业务键幂等 upsert，" +
                    "而租户角色引用它就是 `template_code` 字符串（跨层引用键）：再存一个代理 id " +
                    "会让『同一份关系有两个键』，还得回答谁对；用自然键也省掉了平台表的发号器与序号计数器",
        )

    /** 字段是否标了 `@Id`。 */
    private fun isIdField(field: JavaField): Boolean =
        field.annotations.any { it.rawType.fullName == "jakarta.persistence.Id" }

    /** 字段是否标了 `@Version`。 */
    private fun isVersionField(field: JavaField): Boolean =
        field.annotations.any { it.rawType.fullName == "jakarta.persistence.Version" }

    /**
     * 取字段的列名：优先 `@Column(name = ...)`，缺省回落到属性名（JPA 的默认规则）。
     *
     * ⚠️ ArchUnit 的 `JavaAnnotation.get(...)` 返回的是 **`Optional`**，不是注解值本身。
     * 这里踩过一次：`as? String` 对 `Optional` 静默失败 → 列名永远回落到属性名 →
     * "主键列名必须是 id" 这条规则**看起来通过、实际什么都没查**（变异验证才发现：
     * 把 `@Column(name = "id")` 改回 `account_id`，规则照样绿）。因此这里显式拆包。
     */
    private fun columnNameOf(field: JavaField): String {
        val column = field.annotations.firstOrNull { it.rawType.fullName == "jakarta.persistence.Column" }
        val raw = column?.get("name")
        val name = (if (raw is Optional<*>) raw.orElse(null) else raw) as? String
        return name?.takeIf { it.isNotBlank() } ?: field.name
    }

    /**
     * 列名是否是 id 列（`id` / `*_id` / `*Id`）。
     *
     * 两种形态都要认：带 `@Column(name = "tenant_id")` 的用下划线名，没写 `@Column` 的
     * 拿到的是属性名（`tenantId`）。只认一种就会漏掉另一半。
     */
    private fun isIdColumn(field: JavaField): Boolean {
        val column = columnNameOf(field)
        return column == "id" || column.endsWith("_id") ||
            (column.length > 2 && column.endsWith("Id"))
    }

    /**
     * 构造"必须满足某条件"的 ArchCondition。
     *
     * 手写而不是用聚合谓词的快捷方法：失败信息里要带上**具体对象**（哪个字段、哪个类），
     * 否则 CI 只告诉你"有类违反了规则"，还得自己去翻。
     */
    private fun <T : HasDescription> notSatisfying(
        description: String,
        predicate: (T) -> Boolean,
    ): ArchCondition<T> = object : ArchCondition<T>(description) {
        override fun check(item: T, events: ConditionEvents) {
            if (!predicate(item)) {
                events.add(SimpleConditionEvent.violated(item, "${item.description} $description"))
            }
        }
    }
}
