plugins {
    kotlin("plugin.spring")
    id("org.springframework.boot")
    id("io.spring.dependency-management")
}

dependencies {
    implementation(project(":platform:platform-domain"))
    implementation(project(":platform:platform-persistence"))
    implementation(project(":platform:platform-outbox"))
    implementation(project(":platform:platform-web"))
    // 限界上下文（组合根是唯一把它们装到同一个进程里的地方，ADR-0006）
    implementation(project(":bounded-contexts:_contracts"))
    implementation(project(":bounded-contexts:platform-tenant"))
    implementation(project(":bounded-contexts:org-structure"))
    // identity-access 引入 spring-boot-starter-security：默认过滤器链会让**全部**端点要求认证，
    // 因此它的依赖与 app 侧的安全姿态（测试里对自身端点的期望、CI 冒烟的配置）必须在同一次改动里落地，
    // 不能先加依赖后加配置——中间状态是"应用被锁死且没人能用令牌进来"，
    // 表现为既有测试静默从 200 变 401（第一次接进来时已经踩过一次）。
    implementation(project(":bounded-contexts:identity-access"))
    // staffing 供应 org 的 StaffingValidationPort 与 identity 的 StaffDirectoryPort：
    // 它一旦进入组合根，org 的 permissive 桩与 identity 的 fail-closed 空实现都会被真实实现取代
    // （两者的 `@ConditionalOnMissingBean` 让"装配了真实供应方"自动生效，不需要改它们的代码）。
    implementation(project(":bounded-contexts:staffing"))
    // enrollment（学籍）：S1 只交付学生档案（列表 47/建档 48），**尚未**实现 org 的 EnrollmentPort。
    // ⇒ 组合根现在仍需 `kmpc.org.suppliers.permissive-enrollment=true` 才能启动（org 的供应商缺失守卫
    //   要求该端口有 Bean）；等 S6 装上真实实现，这个开关自然失效——届时不需要改 org 的代码
    //   （`@ConditionalOnMissingBean` 让"装配了真实供应方"自动生效）。
    // 学生档案与班级归属是 Phase 3.1 的两个聚合，见 docs/ddd-modeling-v4/enrollment/DEV-PLAN.md。
    implementation(project(":bounded-contexts:enrollment"))
    implementation(project(":bounded-contexts:attendance"))
    implementation(project(":bounded-contexts:billing"))
    implementation(project(":bounded-contexts:dictionary"))
    implementation(project(":bounded-contexts:access-log"))
    // OpenAPI 规范生成（**只允许出现在组合根**，由根构建的依赖禁令强制）。
    // 选 springdoc 3.x 而不是 knife4j 官方 starter：后者编译期依赖 springdoc **2.3.0**（Boot 3 线）
    // 与 spring-boot 3.0.4，与本项目的 Spring Boot 4.1.1 + Jackson 3 不同线，装上去只会在运行期炸；
    // 而 springdoc 3.1.1 的父 POM 正是 `spring-boot-starter-parent:4.1.0`。
    // 规范与调试台**默认关闭**（kmpc.api-docs.enabled=false），见 application.properties 与 RUNBOOK §二。
    implementation("org.springdoc:springdoc-openapi-starter-webmvc-ui:3.1.1")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("org.springframework.boot:spring-boot-starter-validation")
    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    implementation("org.springframework.security:spring-security-core")
    implementation("org.springframework.boot:spring-boot-starter-data-jpa")
    implementation("org.jetbrains.kotlin:kotlin-reflect")
    implementation("tools.jackson.module:jackson-module-kotlin")
    implementation("com.alibaba:druid:1.2.23")
    runtimeOnly("com.mysql:mysql-connector-j")
    developmentOnly("org.springframework.boot:spring-boot-devtools")
    testImplementation("org.springframework.boot:spring-boot-starter-actuator-test")
    testImplementation("org.springframework.boot:spring-boot-starter-validation-test")
    testImplementation("org.springframework.boot:spring-boot-starter-webmvc-test")
    // 开发/测试统一使用真实 MySQL：测试基座提供连接配置与模版表脚本
    testImplementation(project(":platform:platform-test-support"))
}

kotlin {
    compilerOptions {
        freeCompilerArgs.addAll("-Xjsr305=strict", "-Xannotation-default-target=param-property")
    }
}
