package com.kmpc.platform.persistence

import com.kmpc.platform.testing.TestDatabase
import org.junit.jupiter.api.Test
import org.springframework.boot.WebApplicationType
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.builder.SpringApplicationBuilder
import kotlin.test.assertContains
import kotlin.test.fail

/**
 * 启动期元模型校验的失败路径：漏标 `@TenantTable` 的实体必须让应用**启动失败**。
 *
 * Hibernate 扫描到 `com.kmpc.platform.persistence.badentity.UnannotatedCourse`（表名 `t_course`）
 * 时，`TenantTableMetamodelValidator` 抛出 `TenantTableValidationException`，
 * 由 Spring 包装为 `BeanCreationException` 中断启动——这是修 V1 P0-5 的结构性保证。
 */
class TenantTableStartupValidationFailureTest {

    @SpringBootApplication
    class BadApplication

    @Test
    fun `漏标 TenantTable 的实体导致应用启动失败`() {
        val actual = try {
            SpringApplicationBuilder(BadApplication::class.java)
                .web(WebApplicationType.NONE)
                .properties(
                    // 真实 MySQL（开发/测试统一）：本用例只关心元模型校验，不关心表结构。
                    "spring.datasource.url=${TestDatabase.url()}",
                    "spring.datasource.username=${TestDatabase.username()}",
                    "spring.datasource.password=${TestDatabase.password()}",
                    "spring.datasource.driver-class-name=com.mysql.cj.jdbc.Driver",
                    "spring.main.banner-mode=off",
                    "logging.level.root=WARN",
                )
                // 走命令行参数（最高优先级）：测试类路径上的 application.properties 会引入
                // ddl-auto=validate，若不禁用，Hibernate 会先因"缺少 t_course"而失败，
                // 掩盖本用例真正要验证的元模型校验。这里显式关掉表结构校验与模版表脚本。
                .run(
                    "--spring.jpa.hibernate.ddl-auto=none",
                    "--spring.sql.init.mode=never",
                )
                .use { context -> fail("漏标 @TenantTable 的实体未阻止应用启动：${context.id}") }
        } catch (exception: Throwable) {
            exception
        }

        val messages = generateSequence<Throwable>(actual) { it.cause }
            .mapNotNull { it.message }
            .joinToString("\n")

        assertContains(messages, "UnannotatedCourse")
        assertContains(messages, "@TenantTable")
    }
}
