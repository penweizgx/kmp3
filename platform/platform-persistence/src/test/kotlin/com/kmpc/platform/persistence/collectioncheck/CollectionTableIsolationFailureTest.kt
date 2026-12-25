package com.kmpc.platform.persistence.collectioncheck

import com.kmpc.platform.testing.TestDatabase
import org.junit.jupiter.api.Test
import org.springframework.boot.WebApplicationType
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.builder.SpringApplicationBuilder
import kotlin.test.assertTrue

/** 反例专用启动类（扫描范围包含 `badentity` 包）。 */
@SpringBootApplication
open class BadCollectionApplication

/**
 * 集合表命名错误必须在启动期拦住。
 *
 * Phase 0.5 查出的盲区：集合表不是 `@Entity`，早期校验器只扫 `Metamodel.managedTypes`，
 * 完全看不见 `@ElementCollection` 生成的表；而 SQL 改写按前缀工作，
 * 命名一错就是"静默不隔离"。校验器现已覆盖集合表，本用例把这条防线钉住。
 */
class CollectionTableIsolationFailureTest {

    @Test
    fun `集合表未以 t_ 开头时应用启动失败`() {
        val failure = runCatching {
            SpringApplicationBuilder(BadCollectionApplication::class.java)
                .web(WebApplicationType.NONE)
                .properties(
                    "spring.datasource.url=${TestDatabase.url()}",
                    "spring.datasource.username=${TestDatabase.username()}",
                    "spring.datasource.password=${TestDatabase.password()}",
                    "spring.datasource.driver-class-name=com.mysql.cj.jdbc.Driver",
                    "spring.main.banner-mode=off",
                    "logging.level.root=WARN",
                )
                // 命令行参数优先级最高：本用例只关心中间表校验，不需要表结构校验与模版表脚本
                .run(
                    "--spring.jpa.hibernate.ddl-auto=none",
                    "--spring.sql.init.mode=never",
                )
                .use { context -> fail("集合表命名违规未阻止启动：${context.id}") }
        }.exceptionOrNull()

        assertTrue(failure != null, "启动必须失败")
        val messages = generateSequence(failure) { it.cause }
            .mapNotNull { it.message }
            .joinToString("\n")
        assertTrue(
            messages.contains("cc_tag"),
            "报错必须点名违规的集合表，实际：$messages",
        )
        assertTrue(
            messages.contains("集合表"),
            "报错必须说明这是集合表问题，实际：$messages",
        )
    }

    private fun fail(message: String): Nothing = throw AssertionError(message)
}
