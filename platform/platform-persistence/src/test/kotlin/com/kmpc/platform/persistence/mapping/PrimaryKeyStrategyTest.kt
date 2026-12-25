package com.kmpc.platform.persistence.mapping

import org.hibernate.engine.spi.SessionFactoryImplementor
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 主键策略验证：`IDENTITY` 自增与"显式赋值主键"的批量插入能力差异。
 *
 * 结论：大批量写入的表（发件箱、流水、明细）应避免 `IDENTITY`——
 * Hibernate 必须为每条插入单独发一条语句才能取回自增值，`batch_size` 对它们无效；
 * 显式赋值主键（应用侧生成 UUID/雪花/序列号端口）才能享受 JDBC 批处理。
 */
@SpringBootTest(classes = [MappingTestApplication::class])
class PrimaryKeyStrategyTest : MappingTestBase() {

    private val statistics
        get() = entityManagerFactory.unwrap(SessionFactoryImplementor::class.java).statistics

    @Test
    fun `IDENTITY 自增主键写入后由数据库回填`() {
        val ids = committed {
            inTenant {
                val courses = (1..3).map { CourseEntity.create("PK-$it", it) }
                courses.forEach { entityManager.persist(it) }
                entityManager.flush()
                courses.map { it.id!! }
            }
        }

        assertEquals(3, ids.toSet().size, "自增主键必须互不相同")
        assertTrue(ids.all { it > 0 })
        assertEquals(3, physicalRowCount("t_map_course"))
    }

    @Test
    fun `IDENTITY 主键无法批处理 每条插入都要单独发语句`() {
        statistics.clear()
        committed {
            inTenant {
                repeat(10) { entityManager.persist(CourseEntity.create("BATCH-I-$it", 1)) }
                entityManager.flush()
            }
        }

        assertEquals(10, statistics.entityInsertCount)
        assertTrue(
            statistics.prepareStatementCount >= 10,
            "IDENTITY 插入无法合并，语句数不少于插入数，实际：${statistics.prepareStatementCount}",
        )
    }

    @Test
    fun `显式赋值主键可被批处理 语句数明显少于插入数`() {
        statistics.clear()
        committed {
            inTenant {
                repeat(10) {
                    // 应用侧生成的显式主键（`bigint`）：与生产一致，不依赖数据库自增
                    entityManager.persist(SeqCounterEntity().apply { id = BATCH_ID_BASE + it; value = it.toLong() })
                }
                entityManager.flush()
            }
        }

        assertEquals(10, statistics.entityInsertCount)
        assertTrue(
            statistics.prepareStatementCount < 10,
            "显式赋值主键应被 JDBC 批处理，语句数应少于 10，实际：${statistics.prepareStatementCount}",
        )
    }

    @Test
    fun `显式赋值主键不依赖数据库自增 克隆分表同样可用`() {
        committed {
            inTenant {
                entityManager.persist(SeqCounterEntity().apply { id = SINGLE_ID; value = 7 })
                entityManager.flush()
            }
        }
        clearPersistenceContext()

        assertEquals(7L, committed { inTenant { entityManager.find(SeqCounterEntity::class.java, SINGLE_ID) } }.value)
    }

    private companion object {
        /** 批处理用例的显式主键基值（探针分表每次用例前清空，不会与别的用例撞号）。 */
        const val BATCH_ID_BASE = 900_000L

        /** 单行用例的显式主键（验证"不依赖自增也能按主键读回"）。 */
        const val SINGLE_ID = 910_001L
    }
}
