// Kotlin + JPA 映射（Phase 0.5 结论，见 docs/adr/0005-kotlin-jpa-mapping.md）：
// 只应用 noarg 插件为 JPA 注解的类补无参构造，**不**应用 kotlin-jpa 预设——
// 该预设会把实体类与属性一起 open，导致 `var x: T = ...; private set` 无法编译，
// 而 open 的唯一价值是懒加载代理；我们不在实体上映射对象引用（聚合间只用 ID），
// 因此实体保持 final 反而更安全（无法被 Hibernate 悄悄代理成子类）。
plugins {
    kotlin("plugin.noarg")
}

// 三选一都不需要无参构造以外的行为：注解与实体类清单一致
noArg {
    annotation("jakarta.persistence.Entity")
    annotation("jakarta.persistence.Embeddable")
    annotation("jakarta.persistence.MappedSuperclass")
}

dependencies {
    api(project(":platform:platform-domain"))
    api("org.springframework.boot:spring-boot-starter-data-jpa")
    implementation("org.hibernate.orm:hibernate-core")
    implementation("com.alibaba:druid:1.2.23")
    implementation("org.flywaydb:flyway-core")
    runtimeOnly("org.flywaydb:flyway-mysql")
    implementation("org.springframework.boot:spring-boot-autoconfigure")
    implementation("org.aspectj:aspectjweaver")
    // JSON 列映射：Hibernate 7 自带 Jackson 3 的 FormatMapper 实现，但需要 Jackson 在类路径上。
    // 基座显式固定为 Jackson 3 + Kotlin 模块（见 JsonFormatMappingAutoConfiguration），
    // 避免类路径上的 Jackson 2 让 Kotlin data class 的 JSON 列在 persist/读取时失败。
    implementation("tools.jackson.core:jackson-databind")
    implementation("tools.jackson.module:jackson-module-kotlin")
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.springframework.boot:spring-boot-starter-data-jpa-test")
    // 开发/测试统一使用真实 MySQL：测试基座提供连接配置与模版表脚本
    testImplementation(project(":platform:platform-test-support"))
    testRuntimeOnly("com.mysql:mysql-connector-j")
}

kotlin {
    compilerOptions {
        freeCompilerArgs.addAll("-Xjsr305=strict", "-Xannotation-default-target=param-property")
    }
}
