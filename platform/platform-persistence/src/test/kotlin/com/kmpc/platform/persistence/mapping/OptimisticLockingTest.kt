package com.kmpc.platform.persistence.mapping

import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import jakarta.persistence.OptimisticLockException
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 乐观锁验证：`@Version` 的冲突语义与异常形态。
 *
 * 结论要点：
 * - 冲突时抛 JPA 标准的 `OptimisticLockException`（实测；Spring 的
 *   `ObjectOptimisticLockingFailureException` 仅在经过 `@Transactional` 代理边界时出现），
 *   业务层的重试边界应当捕获**这一个**标准异常，而不是各层的私有异常；
 * - 冲突意味着"这次事务白做"，因此**写实体 + 写发件箱事件必须在同一事务里**，
 *   否则会出现"事件已发、状态没改"（ADR-0003 的同事务要求）。
 */
@SpringBootTest(classes = [MappingTestApplication::class])
class OptimisticLockingTest : MappingTestBase() {

    private fun persistCourse(code: String): Long = committed {
        inTenant {
            val course = CourseEntity.create(code, 10)
            entityManager.persist(course)
            entityManager.flush()
            course.id!!
        }
    }

    @Test
    fun `并发修改同一行时后提交者失败`() {
        val id = persistCourse("LOCK-1")

        // 事务 A 读到版本 0 的副本（随后脱离持久化上下文）
        val stale: CourseEntity = committed { inTenant { entityManager.find(CourseEntity::class.java, id) } }

        // 事务 B 先提交，版本推进到 1
        committed {
            inTenant {
                entityManager.find(CourseEntity::class.java, id).rename("LOCK-1-B")
                entityManager.flush()
            }
        }

        // 事务 C 拿着过期副本提交 → 必须失败，而不是静默覆盖
        val failure = runCatching {
            committed {
                inTenant {
                    val merged = entityManager.merge(stale)
                    merged.rename("LOCK-1-C")
                    entityManager.flush()
                }
            }
        }.exceptionOrNull()

        // 实测：TransactionTemplate 边界上抛出的是 JPA 标准的 OptimisticLockException，
        // 而不是 Spring 的 ObjectOptimisticLockingFailureException（后者只在经过 @Transactional
        // 代理边界时由 Spring 翻译出来）。业务层的重试边界应按 JPA 标准异常判定。
        assertTrue(
            failure is OptimisticLockException,
            "过期副本必须被乐观锁拦住，实际：$failure",
        )
        // 先提交者赢：库里仍是 B 的改动
        committed {
            inTenant { assertEquals("LOCK-1-B", entityManager.find(CourseEntity::class.java, id).code) }
        }
    }

    @Test
    fun `同一事务内每次 flush 都会推进版本`() {
        val id = persistCourse("LOCK-2")
        committed {
            inTenant {
                val course = entityManager.find(CourseEntity::class.java, id)
                course.rename("LOCK-2-A")
                entityManager.flush()
                assertEquals(1L, course.version, "第一次 flush 落一条 UPDATE，版本 +1")
                course.rename("LOCK-2-B")
                entityManager.flush()
                // 实测：版本按 **flush 次数** 推进，不是"每个事务 +1"。
                // 含义：并发冲突检测的粒度是 flush 出来的每次 UPDATE；
                // 也意味着事务中途 flush 会让版本号提前对外可见。
                assertEquals(2L, course.version, "第二次 flush 再落一条 UPDATE，版本再 +1")
            }
        }
        Unit
    }

    @Test
    fun `冲突时整个事务回滚 业务数据不留半成品`() {
        val id = persistCourse("LOCK-3")
        val stale: CourseEntity = committed { inTenant { entityManager.find(CourseEntity::class.java, id) } }

        committed {
            inTenant {
                entityManager.find(CourseEntity::class.java, id).rename("LOCK-3-B")
                entityManager.flush()
            }
        }

        runCatching {
            committed {
                inTenant {
                    entityManager.merge(stale).changeCapacity(999)
                    entityManager.flush()
                }
            }
        }

        committed {
            inTenant {
                assertEquals(10, entityManager.find(CourseEntity::class.java, id).capacity, "失败事务的改动必须整体回滚")
            }
        }
        Unit
    }

    @Test
    fun `版本号从 0 开始并在每次成功更新后自增`() {
        val id = persistCourse("LOCK-4")
        assertEquals(0L, committed { inTenant { entityManager.find(CourseEntity::class.java, id) }.version })

        committed {
            inTenant {
                entityManager.find(CourseEntity::class.java, id).rename("LOCK-4-B")
                entityManager.flush()
            }
        }
        assertEquals(1L, committed { inTenant { entityManager.find(CourseEntity::class.java, id) }.version })
    }
}
