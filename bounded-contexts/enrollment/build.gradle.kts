// enrollment 限界上下文（Phase 3.1：学生档案 + 班级归属）。
//
// 包根 `com.kmpc.enrollment`：Student（学籍）与 ClazzMembership（班级归属）是**两个独立聚合根**，
// 归属不是 Student 的子集合、也不是 Clazz 的实体（见 docs/ddd-modeling-v4/enrollment/PLAN.md §2）。
//
// 四层（`docs/adr/0006`）用**包**分，模块内不再拆 Gradle 子模块：
//   api            REST 控制器与出入参 DTO（@RestController 装配也放这里，避免触发 `infrastructure ↛ api`）
//   application    命令处理器与查询服务；命令里的租户来自 TenantIdProvider，不由 HTTP 参数决定
//   domain         Student 聚合与领域事件、仓储/发号端口（**禁 Spring**，由架构守卫强制）
//   infrastructure 持久化、发号器、资源声明、自动装配
//
// 表（模版表在 platform-test-support 的 `enrollment-schema.sql`，租户分表 = 模版 + `_<tenantId>`）：
//   t_student             学籍（ACTIVE/LEFT 显式状态机）
//   t_clazz_membership    班级归属（单一有效时间轴 validFrom/validTo?；无状态列）
//   t_enrollment_command  命令幂等记录
//
// 本模块**不直接读** `t_clazz*`：班级的在读期与学段一律经 `_contracts` 的 ClazzQueryPort 取得，
// 这条纪律由架构守卫 `EnrollmentIsolationRulesTest` 钉住（Q13 裁决）。
plugins {
    kotlin("plugin.noarg")
    // Kotlin 类默认 final，Spring 的 CGLIB 代理无法子类化它——不应用本插件时
    // `@Transactional` 会在**运行期**报 "Cannot proxy class ... is final"。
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
    // 只取 `@PreAuthorize` 注解本身（`spring-security-core`），**刻意不引 security starter**
    implementation("org.springframework.security:spring-security-core")
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.springframework.boot:spring-boot-starter-webmvc-test")
    testImplementation(project(":platform:platform-test-support"))
    testRuntimeOnly("com.mysql:mysql-connector-j")
}

kotlin {
    compilerOptions {
        freeCompilerArgs.addAll("-Xjsr305=strict", "-Xannotation-default-target=param-property")
    }
}
