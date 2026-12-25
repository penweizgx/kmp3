package com.kmpc.platform.persistence.mapping

import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.ActiveProfiles
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Kotlin + Hibernate 映射的基本规则验证（Phase 0.5）。
 *
 * 覆盖三条最容易踩的规则：推荐写法可用、`val` 属性不可写、实体不能靠 data class 的相等性。
 */
@SpringBootTest(classes = [MappingTestApplication::class])
@ActiveProfiles("test")
class KotlinMappingRulesTest : MappingTestBase() {

    @Test
    fun `推荐写法 私有 setter 封装 的实体可正常写入与读回`() {
        val id: Long = committed {
            inTenant {
                val course = CourseEntity.create("MATH-101", 30)
                entityManager.persist(course)
                entityManager.flush()
                course.id!!
            }
        }

        clearPersistenceContext()

        val loaded = inTenant { entityManager.find(CourseEntity::class.java, id) }
        assertEquals("MATH-101", loaded.code)
        assertEquals(30, loaded.capacity)
        assertEquals(1, physicalRowCount("t_map_course"))
    }

    @Test
    fun `不变量守卫在实体方法里 非法值被拒绝且不落库`() {
        val failure = runCatching {
            committed {
                inTenant {
                    entityManager.persist(CourseEntity.create("MATH-102", 10).apply { changeCapacity(-1) })
                    entityManager.flush()
                }
            }
        }.exceptionOrNull()

        assertTrue(failure is IllegalArgumentException, "应被实体自身的不变量守卫拒绝，实际：$failure")
        assertEquals(0, physicalRowCount("t_map_course"))
    }

    @Test
    fun `乐观锁版本号由 Hibernate 维护 每次更新自增`() {
        val id: Long = committed {
            inTenant {
                val course = CourseEntity.create("PHY-101", 20)
                entityManager.persist(course)
                entityManager.flush()
                course.id!!
            }
        }
        assertEquals(0, inTenant { entityManager.find(CourseEntity::class.java, id) }.version)

        committed {
            inTenant {
                val course = entityManager.find(CourseEntity::class.java, id)
                course.rename("PHY-102")
                entityManager.flush()
                assertNotEquals(0, course.version, "更新后版本号必须变化")
            }
        }
        Unit
    }

    @Test
    fun `val 属性 即 final 字段 实测能被 Hibernate 写入 但仍不建议依赖`() {
        // 先用原生 SQL 造一行数据（此时 Hibernate 还没参与），再让它来读
        committed {
            inTenant {
                entityManager.createNativeQuery(
                    "insert into t_map_val_probe (id, label) values (1, 'from-db')"
                ).executeUpdate()
            }
        }
        clearPersistenceContext()

        // 实测（Hibernate 7.4.5 + JDK 21）：val 会被正确写入，读回 id=1 / label=from-db。
        // 之所以仍禁止在实体上用 val：这条路依赖"反射写 final 实例字段"，
        // 属于 JDK 与 ORM 都可能收紧的灰色地带，而且一旦被跳过就是**静默读到默认值**。
        // 本用例的作用是把这个行为钉住：任何版本变化导致值不再是库里的值，这里立刻失败。
        val entity = inTenant { entityManager.find(ValFieldsEntity::class.java, 1L) }
        assertEquals("from-db", entity.label, "final 字段若被跳过写入会静默保留默认值")
        assertEquals(1L, entity.id)
    }

    @Test
    fun `实体不能用 data class 的相等性代替身份 同一行两次加载不相等`() {
        val id: Long = committed {
            inTenant {
                val course = CourseEntity.create("CHE-101", 15)
                entityManager.persist(course)
                entityManager.flush()
                course.id!!
            }
        }
        committed {
            inTenant {
                val first = entityManager.find(CourseEntity::class.java, id)
                entityManager.clear()
                val second = entityManager.find(CourseEntity::class.java, id)
                assertNotEquals(first, second, "普通类用身份比较：两次加载不是同一个对象（这正是我们要的语义）")
                assertEquals(first.id, second.id)
            }
        }
        Unit
    }

    @Test
    fun `final 实体无法被懒代理 因此不能用 getReference 当"占位引用"`() {
        val id: Long = committed {
            inTenant {
                val course = CourseEntity.create("REF-1", 5)
                entityManager.persist(course)
                entityManager.flush()
                course.id!!
            }
        }
        clearPersistenceContext()

        // 实测：实体是 final（noarg 插件只补构造，不 open 类）时 Hibernate 无法生成代理子类，
        // getReference 会失败。这正是我们想要的约束——"拿一个 ID 占位、真用时才查库"
        // 在实体上不可用，聚合之间请直接存 ID 列并在需要时显式查询。
        val outcome = runCatching { committed { inTenant { entityManager.getReference(CourseEntity::class.java, id) } } }
        val proxyOrFailure = outcome.getOrNull()
        if (proxyOrFailure != null) {
            // 若某版本改成"支持 final 实体直接返回本体"，这里会提醒结论变化
            assertTrue(
                proxyOrFailure.javaClass == CourseEntity::class.java,
                "final 实体不应被代理成子类，实际类型：${proxyOrFailure.javaClass}",
            )
        } else {
            assertTrue(outcome.exceptionOrNull() != null, "getReference 必须明确失败而不是返回未初始化对象")
        }
    }

    @Test
    fun `未持久化的实体主键为 null 用 null 而不是 0 表示新对象`() {
        val course = CourseEntity.create("BIO-101", 12)
        assertNull(course.id)
        assertEquals(0, physicalRowCount("t_map_course"), "只构造不持久化不应产生任何行")
    }
}
