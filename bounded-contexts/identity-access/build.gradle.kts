/**
 * 限界上下文 `identity-access`（包根 `com.kmpc.identityaccess`，见 ADR-0006）。
 *
 * 四层是本模块内的包：`domain` / `application` / `infrastructure` / `api`。
 * 分层方向由 ArchUnit 强制，同模块内 Gradle 无从表达（ADR-0006 已接受的代价）。
 *
 * 本阶段（Phase 0.7.4）范围：**认证骨架**
 * - `UserAccount` 最小（注册/凭据/禁用）+ `Role` 目录最小 + 权限码目录（`p_resource`）；
 * - 密码通道登录 + **双令牌**（访问 15m + 刷新轮换 + 吊销集，AD-6）；
 * - Spring Security 过滤器链 + `TenantContext` 传播；
 * - `StaffDirectoryPort` 在本阶段仍是 mock（供应方 staffing 是 Phase 3）。
 *
 * WechatLink、WorkspaceMembership、短信/微信通道、角色 CRUD 全量、数据收敛留 Phase 4.2~4.5。
 */
plugins {
    kotlin("plugin.noarg")
    // Kotlin 类默认 final，Spring 的 CGLIB 代理无法子类化它——不应用本插件时
    // `@Transactional`/`@Async`/`@Cacheable` 会在**运行期**报 "Cannot proxy class ... is final"，
    // 编译期毫无提示。kotlin-spring 预设只对带 Spring 注解的类开放类与成员，
    // 因此不会碰实体（实体仍是 final，`private set` 照常编译，见 ADR-0005）。
    kotlin("plugin.spring")
}

// Kotlin + JPA 映射写法见 ADR-0005：只应用 noarg 补无参构造，不用 kotlin-jpa 预设
noArg {
    annotation("jakarta.persistence.Entity")
    annotation("jakarta.persistence.Embeddable")
    annotation("jakarta.persistence.MappedSuperclass")
}

dependencies {
    api(project(":platform:platform-domain"))
    api(project(":bounded-contexts:_contracts"))
    implementation(project(":platform:platform-persistence"))
    // 统一返回体的异常映射层（全局 advice）：模块自己装配，模块级 IT 才能覆盖失败响应
    implementation(project(":platform:platform-web"))
    implementation(project(":platform:platform-outbox"))
    implementation("org.springframework.boot:spring-boot-starter-data-jpa")
    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    implementation("org.springframework.boot:spring-boot-starter-validation")
    implementation("org.springframework.boot:spring-boot-starter-security")
    // 吊销集（AD-12）：只用 lettuce-core，**不用** spring-boot-starter-data-redis。
    // 原因有二：
    // 1. starter 会带来 Redis 自动装配与 actuator 的 Redis 健康指示器——本机与 CI 都没有
    //    Redis 服务时 `/actuator/health` 直接变 DOWN，而 CI 的打包冒烟正是断言它 UP；
    // 2. 吊销集只是一个 SET 操作，不需要 RedisTemplate/连接池自动装配那套抽象。
    // 客户端按需创建：仅在 `kmpc.identity.revocation.store=redis` 时才连 Redis。
    implementation("io.lettuce:lettuce-core")
    implementation("org.springframework.boot:spring-boot-autoconfigure")
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.springframework.boot:spring-boot-starter-webmvc-test")
    testImplementation("org.springframework.security:spring-security-test")
    // 开发/测试统一真实 MySQL：测试基座提供连接配置与模版表脚本
    testImplementation(project(":platform:platform-test-support"))
    testRuntimeOnly("com.mysql:mysql-connector-j")
}

kotlin {
    compilerOptions {
        freeCompilerArgs.addAll("-Xjsr305=strict", "-Xannotation-default-target=param-property")
    }
}

// Redis 吊销集的集成测试需要连接串（`-Dkmpc.redis.uri=redis://:<密码>@127.0.0.1:6379`）。
//
// 必须显式转发：Gradle **不会**把命令行的 `-D` 传给测试 JVM；而只用环境变量又会被
// "守护进程复用了启动时的旧环境"坑到（同一个 daemon 里 `KMPC_REDIS_URI=... ./gradlew test`
// 可能读不到刚设的值）。命令行 `-D` 在构建脚本里一定可见，因此从它转发最可靠。
// 没有这个属性时测试类整类跳过（CI 无 Redis），不会失败。
tasks.withType<Test> {
    System.getProperty("kmpc.redis.uri")?.let { systemProperty("kmpc.redis.uri", it) }
}
