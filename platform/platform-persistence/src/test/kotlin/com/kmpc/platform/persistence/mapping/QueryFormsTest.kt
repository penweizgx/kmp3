package com.kmpc.platform.persistence.mapping

import com.kmpc.platform.persistence.tenant.TenantContext
import com.kmpc.platform.persistence.tenant.TenantContextMissingException
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** JPQL 构造函数表达式投影的载体（不映射为实体）。 */
data class CourseSummary(
    val code: String,
    val capacity: Int,
)

/**
 * 查询形态验证：分页、投影、原生 SQL、以及"缺租户上下文必须快速失败"。
 *
 * 分页这条尤其重要：上一阶段用 H2 时，H2 方言生成的 `fetch first ? rows only`
 * 直接被 Druid 的 MySQL 解析器拒绝——真实 MySQL 下不存在这个问题（ADR-0004 的直接触发点之一）。
 */
@SpringBootTest(classes = [MappingTestApplication::class])
class QueryFormsTest : MappingTestBase() {

    private fun seedCourses() = committed {
        inTenant {
            listOf("C-1" to 10, "C-2" to 20, "C-3" to 30, "C-4" to 40, "C-5" to 50).forEach { (code, capacity) ->
                entityManager.persist(CourseEntity.create(code, capacity))
            }
            entityManager.flush()
        }
    }

    @Test
    fun `JPQL 分页在真实 MySQL 上可被改写器处理`() {
        seedCourses()
        clearPersistenceContext()

        val page = committed {
            inTenant {
                entityManager.createQuery("from CourseEntity order by code", CourseEntity::class.java)
                    .setFirstResult(1)
                    .setMaxResults(2)
                    .resultList
            }
        }

        assertEquals(listOf("C-2", "C-3"), page.map { it.code })
    }

    @Test
    fun `构造函数表达式投影只取需要的列`() {
        seedCourses()
        clearPersistenceContext()

        val summaries = committed {
            inTenant {
                entityManager.createQuery(
                    "select new com.kmpc.platform.persistence.mapping.CourseSummary(c.code, c.capacity) " +
                        "from CourseEntity c order by c.capacity desc",
                    CourseSummary::class.java,
                ).setMaxResults(2).resultList
            }
        }

        assertEquals(listOf(CourseSummary("C-5", 50), CourseSummary("C-4", 40)), summaries)
    }

    @Test
    fun `聚合查询与条件过滤都经过租户改写`() {
        seedCourses()

        val count = committed {
            inTenant {
                entityManager.createQuery("select count(c) from CourseEntity c where c.capacity >= :min", Long::class.java)
                    .setParameter("min", 30)
                    .singleResult
            }
        }

        assertEquals(3L, count)
    }

    @Test
    fun `原生 SQL 同样被改写 落在租户分表上`() {
        seedCourses()

        val codes = committed {
            inTenant {
                entityManager.createNativeQuery("select code from t_map_course order by code", String::class.java).resultList
            }
        }

        assertEquals(listOf("C-1", "C-2", "C-3", "C-4", "C-5"), codes)
        assertEquals(5, physicalRowCount("t_map_course"))
    }

    @Test
    fun `缺少租户上下文时租户表查询快速失败`() {
        seedCourses()

        assertFailsWith<TenantContextMissingException> {
            TenantContext.clear()
            committed {
                entityManager.createQuery("from CourseEntity", CourseEntity::class.java).resultList
            }
        }
    }

    @Test
    fun `批量读取不会因为懒加载产生额外查询`() {
        seedCourses()
        clearPersistenceContext()

        val statistics = entityManagerFactory.unwrap(org.hibernate.engine.spi.SessionFactoryImplementor::class.java).statistics
        statistics.clear()

        committed { inTenant { entityManager.createQuery("from CourseEntity", CourseEntity::class.java).resultList } }
        assertEquals(5, statistics.entityLoadCount)
        assertTrue(
            statistics.prepareStatementCount <= 2,
            "实体只存 ID 关联、无对象引用，一次查询即可读完，实际语句数：${statistics.prepareStatementCount}",
        )
    }
}
