/**
 * 测试支撑模块：**仅供测试使用**，禁止被生产代码依赖。
 *
 * 提供两件事：
 * 1. 统一测试库连接配置（`kmp3-test-datasource.properties`，各模块测试通过 `spring.config.import` 引入）；
 * 2. 真实 MySQL 的表生命周期工具与共享表结构脚本（模版表 DDL）。
 *
 * 之所以独立成模块：`platform-persistence`、`platform-outbox`、`app:kmp3-app` 三个模块的测试
 * 必须连同一个真实 MySQL 实例，共享连接参数与模版表定义，避免三份配置漂移。
 */
dependencies {
    // 清理任务（purgeTestSchema）需要驱动；生产代码不依赖本模块，因此 runtimeOnly 即可。
    runtimeOnly("com.mysql:mysql-connector-j")
}

tasks.register<JavaExec>("purgeTestSchema") {
    group = "verification"
    description = "清理真实 MySQL 测试库中的测试租户分表（模版表保留）"
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("com.kmpc.platform.testing.PurgeTestSchemaKt")
}

kotlin {
    compilerOptions {
        freeCompilerArgs.addAll("-Xjsr305=strict", "-Xannotation-default-target=param-property")
    }
}
