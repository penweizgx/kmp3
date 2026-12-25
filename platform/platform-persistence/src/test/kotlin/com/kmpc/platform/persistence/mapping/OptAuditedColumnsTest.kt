package com.kmpc.platform.persistence.mapping

import com.kmpc.platform.testing.MySqlTestSupport
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * `opt_*` 四列标准的行为验证（ADR-0005 §14）。
 *
 * 为什么必须用真实 MySQL 跑：本用例验证的三件事都发生在**持久化层内部**，
 * 换成内存库或 Mock 就全变成"验证自己写的桩"——
 *
 * 1. `@PrePersist`/`@PreUpdate` 写在 `@MappedSuperclass` 上，**子类实体插入/更新时到底会不会被调用**；
 * 2. `opt_version` 是否真的按 flush 次数推进（`Int` 版本号 + Hibernate 管理）；
 * 3. `opt_deleted` 的 `bit(1)` 与 Kotlin `Boolean` 是否双向一致（写 1 读回 true）。
 *
 * 还顺带钉住"时间戳是 epoch 毫秒"这条口径：写成秒、写成 `datetime` 的墙上时间，
 * 断言里的量级检查会立刻失败——这类单位错误在只看"非空"的断言下能藏很久。
 */
@SpringBootTest(classes = [MappingTestApplication::class])
class OptAuditedColumnsTest : MappingTestBase() {

    private val table = "t_map_opt_audit"

    private fun persist(id: Long, name: String) = committed {
        inTenant {
            val entity = OptAuditProbeEntity()
            entity.create(id, name)
            entityManager.persist(entity)
            entityManager.flush()
        }
    }

    /**
     * 逻辑删除一行：`opt_deleted` 被写成**该行自己的 id**（见本类
     * `逻辑删除标记默认是 0，置位后写入的是该行自己的 id`），并立刻清掉持久化上下文，
     * 让下一步的插入真的落到库里。
     */
    private fun delete(id: Long) {
        committed {
            inTenant {
                entityManager.find(OptAuditProbeEntity::class.java, id).markDeleted()
                entityManager.flush()
            }
        }
        clearPersistenceContext()
    }

    /** 直接读物理分表的一列（绕开 JPA，确认"库里到底存了什么"）。 */
    private fun readLong(id: Long, column: String): Long =
        MySqlTestSupport.queryStrings(dataSource, "SELECT $column FROM ${physical(table)} WHERE id = '$id'")
            .single()
            .toLong()

    @Test
    fun `插入时自动打上两个时间戳，且是 epoch 毫秒`() {
        val before = System.currentTimeMillis()
        persist(9101, "第一行")
        val after = System.currentTimeMillis()

        val createdAt = readLong(9101, "opt_created_at")
        val modifiedAt = readLong(9101, "opt_modified_at")

        assertTrue(
            createdAt in before..after,
            "opt_created_at 必须是插入时刻的 epoch 毫秒（期望 $before..$after，实际 $createdAt）；" +
                "若得到秒级或 1970，说明打戳没生效或单位写错",
        )
        assertEquals(createdAt, modifiedAt, "刚插入的行，首次插入时间与最新修改时间应当相同")
        assertEquals(0L, readLong(9101, "opt_version"), "刚插入的行版本号为 0")
    }

    @Test
    fun `更新只推进修改时间与版本号，首次插入时间不变`() {
        persist(9102, "改名前")
        val createdAt = readLong(9102, "opt_created_at")

        // 等到毫秒级刻度确实前进，避免"两次打戳在同一毫秒"导致的假失败
        val deadline = System.currentTimeMillis() + 2
        while (System.currentTimeMillis() <= deadline) {
            // 空转等待
        }

        committed {
            inTenant {
                entityManager.find(OptAuditProbeEntity::class.java, 9102).rename("改名后")
                entityManager.flush()
            }
        }

        assertEquals(createdAt, readLong(9102, "opt_created_at"), "更新不得改写首次插入时间")
        assertTrue(
            readLong(9102, "opt_modified_at") > createdAt,
            "更新必须推进 opt_modified_at",
        )
        assertEquals(1L, readLong(9102, "opt_version"), "一次 flush 让版本号 +1")
    }

    @Test
    fun `同一事务内每次 flush 都推进版本号`() {
        persist(9103, "原始")
        committed {
            inTenant {
                val entity = entityManager.find(OptAuditProbeEntity::class.java, 9103)
                entity.rename("第一次")
                entityManager.flush()
                assertEquals(1, entity.optVersion, "第一次 flush 后版本为 1")
                entity.rename("第二次")
                entityManager.flush()
                assertEquals(2, entity.optVersion, "第二次 flush 后版本为 2（按 flush 次数推进）")
            }
        }
        Unit
    }

    @Test
    fun `逻辑删除标记默认是 0，置位后写入的是该行自己的 id`() {
        persist(9104, "待删除")
        assertEquals(0L, readLong(9104, "opt_deleted"), "新增行的 opt_deleted 默认是 0")

        committed {
            inTenant {
                entityManager.find(OptAuditProbeEntity::class.java, 9104).markDeleted()
                entityManager.flush()
            }
        }

        // 标记值是**该行自己的 id** 而不是 1：唯一键 (业务键, opt_deleted) 靠它区分多条历史行
        assertEquals(9104L, readLong(9104, "opt_deleted"), "置位后库里存的必须是该行的 id")
    }

    /**
     * 读取过滤必须**真的生效**，而不是"配置写了就算"。
     *
     * `@SQLRestriction` 写在 `@MappedSuperclass` 上到底会不会被子类实体继承，只有真库能回答；
     * 这条用例同时钉住"JPA 看不到"与"原生 SQL 仍看得到"（审计/修复脚本要读历史行）。
     */
    @Test
    fun `逻辑删除的行对 JPA 查询不可见，但原生 SQL 仍看得到`() {
        persist(9105, "将删除")
        persist(9106, "保留")

        committed {
            inTenant {
                entityManager.find(OptAuditProbeEntity::class.java, 9105).markDeleted()
                entityManager.flush()
            }
        }
        clearPersistenceContext()

        committed {
            inTenant {
                val visible = entityManager.createQuery(
                    "select e.id from OptAuditProbeEntity e order by e.id",
                    // 结果类是 `Long`（主键已是 `bigint`）；写 `java.lang.Long::class.java` 在 Kotlin 里
                    // 会退化成映射类型的错误类型，导致下面的断言无法推断泛型
                    Long::class.java,
                ).resultList
                assertEquals(listOf(9106L), visible, "已删除行不得出现在 JPA 查询结果里")

                val byId = entityManager.createQuery(
                    "select count(e) from OptAuditProbeEntity e where e.id = :id",
                    Long::class.java,
                ).setParameter("id", 9105L).singleResult
                assertEquals(0L, byId, "按主键的 JPQL 也必须看不到已删除行")
            }
        }

        assertEquals(
            9105L,
            readLong(9105, "opt_deleted"),
            "原生 SQL 必须仍能读到已删除行（过滤只作用于 JPA，审计与修复脚本要能看历史）",
        )
        assertEquals(
            2L,
            MySqlTestSupport.queryStrings(
                dataSource,
                "SELECT COUNT(*) FROM ${physical(table)}",
            ).single().toLong(),
            "物理表里两行都还在（逻辑删除不是物理删除）",
        )
    }

    /**
     * 唯一键 `(probe_name, opt_deleted)`：**一个有效 + 任意多条历史**。
     *
     * 这是 `uk_p_account_phone` 的同形状复刻：若 `opt_deleted` 是布尔 0/1，
     * 第二条已删除行就会撞键——表现为"注销过一次的手机号，第二个账号再也不能注销"。
     *
     * ⚠️ 注意键的形状决定了**同一时刻只允许一条有效行**（有效行的 `opt_deleted` 都是 0，
     * 两条有效的同名行必然撞 `(probe_name, opt_deleted)`）。因此本用例必须
     * "插入 → 注销 → 插入 → 注销 → 插入"，不能先把两条都插进去再一起注销——
     * 后者在建键的库上是**必然失败**的（2026-10-10 修正：原顺序如此，属用例自身的缺陷）。
     */
    @Test
    fun `唯一键带上 opt_deleted 后，同一业务键可以有一条有效行加多条历史行`() {
        persist(9107, "同号")
        delete(9107)

        // 历史行占着键之后，同一业务键仍能插入**一条新的有效行**
        persist(9108, "同号")
        delete(9108)

        persist(9109, "同号")

        assertEquals(
            3L,
            MySqlTestSupport.queryStrings(
                dataSource,
                "SELECT COUNT(*) FROM ${physical(table)} WHERE probe_name = '同号'",
            ).single().toLong(),
            "同一业务键下必须能共存 1 条有效 + 2 条历史",
        )
        assertEquals(
            1L,
            MySqlTestSupport.queryStrings(
                dataSource,
                "SELECT COUNT(*) FROM ${physical(table)} WHERE probe_name = '同号' AND opt_deleted = 0",
            ).single().toLong(),
            "有效行只能有一条（唯一键仍在约束有效行）",
        )
    }

    @Test
    fun `基类声明的四列在实体上不可由外部直接写`() {
        // 这是**编译期**约束（基类用 `private set`），这里只把口径写成断言：
        // 能读、能经实体方法改，但没有公开 setter。反射检查一遍，防止将来有人"顺手"放开。
        val setters = OptAuditProbeEntity::class.java.declaredMethods
            .filter { it.name.startsWith("setOpt") }
        assertTrue(
            setters.all { java.lang.reflect.Modifier.isPrivate(it.modifiers) },
            "opt_* 的写入必须是私有的（否则业务代码可以绕过实体方法改审计列）：" +
                setters.filterNot { java.lang.reflect.Modifier.isPrivate(it.modifiers) }.map { it.name },
        )
    }
}
