package com.kmpc.platform.persistence.mapping

import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * 值对象嵌入验证：`@Embedded` / `@AttributeOverride` / 可空嵌入的语义。
 */
@SpringBootTest(classes = [MappingTestApplication::class])
class ValueObjectEmbeddingTest : MappingTestBase() {

    @Test
    fun `值对象按 AttributeOverride 落到指定列并可读回`() {
        val id: Long = committed {
            inTenant {
                val invoice = InvoiceEntity().apply {
                    total = MoneyAmount(12_345, "CNY")
                    discount = MoneyAmount(345, "CNY")
                }
                entityManager.persist(invoice)
                entityManager.flush()
                invoice.id!!
            }
        }
        clearPersistenceContext()

        val loaded = inTenant { entityManager.find(InvoiceEntity::class.java, id) }
        assertEquals(MoneyAmount(12_345, "CNY"), loaded.total)
        assertEquals(MoneyAmount(345, "CNY"), loaded.discount)
    }

    @Test
    fun `同一值对象出现两次时列名被分别覆盖 不会互相覆盖数据`() {
        val id: Long = committed {
            inTenant {
                val invoice = InvoiceEntity().apply {
                    total = MoneyAmount(1_000, "USD")
                    discount = MoneyAmount(200, "USD")
                }
                entityManager.persist(invoice)
                entityManager.flush()
                invoice.id!!
            }
        }
        clearPersistenceContext()

        val loaded = inTenant { entityManager.find(InvoiceEntity::class.java, id) }
        assertEquals(1_000, loaded.total.cent)
        assertEquals(200, loaded.discount?.cent, "两个嵌入用到不同列，折扣不会被金额覆盖")
    }

    @Test
    fun `可空嵌入 整组列为 null 时读回 null`() {
        val id: Long = committed {
            inTenant {
                val invoice = InvoiceEntity().apply {
                    total = MoneyAmount(500, "CNY")
                    discount = null
                }
                entityManager.persist(invoice)
                entityManager.flush()
                invoice.id!!
            }
        }
        clearPersistenceContext()

        // 这正是可空嵌入的语义：所有列都为 null → 读回 null（而不是一个"零元"值对象）
        assertNull(inTenant { entityManager.find(InvoiceEntity::class.java, id) }.discount)
    }

    @Test
    fun `值对象的运算守卫不被 JPA 绕过`() {
        val cny = MoneyAmount(100, "CNY")
        val usd = MoneyAmount(100, "USD")
        val failure = runCatching { cny.plus(usd) }.exceptionOrNull()
        assertEquals(IllegalArgumentException::class, failure?.let { it::class })
    }

    @Test
    fun `嵌入值对象整体未赋值时读取非空列会明确失败而不是返回零值`() {
        // 直接写入"非空嵌入列全为 null"的行（绕过实体构造），验证 Hibernate 的行为
        val outcome = runCatching {
            committed {
                inTenant {
                    entityManager.createNativeQuery(
                        "insert into t_map_invoice (total_cent, total_currency) values (null, null)"
                    ).executeUpdate()
                }
            }
            clearPersistenceContext()
            inTenant { entityManager.createQuery("from InvoiceEntity", InvoiceEntity::class.java).resultList }
        }
        // MySQL 非空约束会先拦住这行写入；若将来列改成可空，这里会变成"读回 null 或零值"的问题点
        assertEquals(
            true,
            outcome.isFailure,
            "非空嵌入列写入 null 必须失败（实测由数据库约束拦住）：${outcome.getOrNull()}",
        )
    }
}
