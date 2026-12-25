package com.kmpc.platform.persistence.mapping

import com.kmpc.platform.testing.MySqlTestSupport
import com.kmpc.platform.persistence.tenant.TenantTableScope
import com.kmpc.platform.testing.TestTables
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 集合值对象的隔离验证：`@ElementCollection` 生成的表必须同样被加上租户后缀。
 *
 * 这是 Phase 0.5 查出的一个真实盲区：集合表不是 `@Entity`，
 * 早期校验器只看 `Metamodel.managedTypes`，**看不见它**；
 * 而 SQL 改写按表名前缀工作，名字一错就是静默不隔离。校验器已扩展覆盖集合表。
 */
@SpringBootTest(classes = [MappingTestApplication::class])
class ElementCollectionIsolationTest : MappingTestBase() {

    @Test
    fun `集合表的读写都落在带租户后缀的物理表上`() {
        committed {
            inTenant {
                entityManager.persist(
                    StudentEntity().apply {
                        id = 1
                        name = "小明"
                        tags = mutableSetOf("合唱团", "篮球社")
                    }
                )
                entityManager.flush()
            }
        }
        clearPersistenceContext()

        val loaded = inTenant { entityManager.find(StudentEntity::class.java, 1L) }
        assertEquals(setOf("合唱团", "篮球社"), loaded.tags)

        // 直接查物理表：集合表确实带上了租户后缀，且模版表是空的
        assertEquals(2, physicalRowCount("t_map_student_tag"))
        assertEquals(0, MySqlTestSupport.count(dataSource, "t_map_student_tag").toInt(), "模版表必须为空")
    }

    @Test
    fun `集合表写入后模版表仍为空 漏改写会被显式抓住`() {
        committed {
            inTenant {
                entityManager.persist(StudentEntity().apply { id = 2; name = "小红"; tags = mutableSetOf("围棋社") })
                entityManager.flush()
            }
        }
        assertEquals(0, MySqlTestSupport.count(dataSource, "t_map_student_tag").toInt())
        assertEquals(1, physicalRowCount("t_map_student_tag"))
    }

    @Test
    fun `集合表被启动校验器纳入范围 与宿主实体同前缀`() {
        val collections = tenantTableValidator.collectCollectionTables()

        val studentTags = collections.single { it.collectionRole.endsWith("StudentEntity.tags") }
        assertEquals("t_map_student_tag", studentTags.tableName)
        assertEquals(TenantTableScope.TENANT, studentTags.ownerScope)
        assertTrue(
            TestTables.MAPPING_TEMPLATES.contains(studentTags.tableName),
            "集合表必须登记在模版表清单里，否则 ddl-auto=validate 会因缺表启动失败",
        )
    }
}
