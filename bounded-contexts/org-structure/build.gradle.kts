/**
 * 限界上下文 `org-structure`（包根 `com.kmpc.orgstructure`，见 ADR-0006）。
 *
 * 四层是本模块内的包：`domain` / `application` / `infrastructure` / `api`。
 * 分层方向由 ArchUnit 强制，同模块内 Gradle 无从表达（ADR-0006 已接受的代价）。
 *
 * 本阶段（Phase 0.7.3）范围：**只做被下游依赖的部分**
 * - `OrgNode`（E1~E3）、`Clazz`（E4~E6，发布 `ClazzOpened/Modified/ClosedEvt`）、`Calendar`（E7~E9）；
 * - `StructureQueryPort` / `CalendarQueryPort` 的**真实实现**——它们替换 Phase 2 attendance 的 mock；
 * - `StaffingValidationPort` / `EnrollmentPort` 在本阶段仍是 mock（供应方是 Phase 3）。
 *
 * 完整用例 UC-01~08、人数投影、R1~R8 全规则留 Phase 4.1（计划 §四 Phase 0.7「明确不做」）。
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
    implementation("org.springframework.boot:spring-boot-autoconfigure")
    // 只取 `@PreAuthorize` 注解本身（`spring-security-core`），**刻意不引 security starter**：
    // 注解的放行由组合根的 `@EnableMethodSecurity`（identity 的安全配置）生效，
    // 本模块的集成测试因此不会被过滤器链挡住。安全姿态只有组合根一处可配。
    implementation("org.springframework.security:spring-security-core")
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.springframework.boot:spring-boot-starter-webmvc-test")
    // 开发/测试统一真实 MySQL：测试基座提供连接配置与模版表脚本
    testImplementation(project(":platform:platform-test-support"))
    testRuntimeOnly("com.mysql:mysql-connector-j")
}

kotlin {
    compilerOptions {
        freeCompilerArgs.addAll("-Xjsr305=strict", "-Xannotation-default-target=param-property")
    }
}
