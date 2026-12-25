/**
 * 限界上下文 `staffing`（包根 `com.kmpc.staffing`，见 ADR-0006）。
 * 负责「谁在这个租户里、能做什么」，维护员工、员工-账号关联与角色授予，向 identity 与 org 供应数据。
 * 边界、表隔离与演进说明见 `docs/backend/design-notes/staffing.md`。
 */
plugins {
    kotlin("plugin.noarg")
    // Kotlin 类默认 final，Spring 的 CGLIB 代理无法子类化它——不应用本插件时
    // `@Transactional`/`@Async` 会在**运行期**报 "Cannot proxy class ... is final"。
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
