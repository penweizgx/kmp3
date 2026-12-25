package com.kmpc.platform.persistence.mapping

import com.kmpc.platform.testing.MySqlTestSupport
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import kotlin.test.assertEquals

/**
 * 时间列验证：`Instant` 绑定 `datetime(6)` 且固定按 UTC 写入，`LocalDate`/`LocalDateTime` 是业务本地时间。
 *
 * 这是 ADR-0004 的选择在映射层的验证：连接串保留 `serverTimezone=Asia/Shanghai`，
 * 但 `datetime` 不带时区语义，真正决定"写进去的是什么"的是 `hibernate.jdbc.time_zone=UTC`。
 */
@SpringBootTest(classes = [MappingTestApplication::class])
class TemporalMappingTest : MappingTestBase() {

    // 命名刻意与实体属性不同：`apply { this.bizDate = bizDate }` 会解析成自赋值（实体属性遮蔽了测试字段），
    // 这类"看起来赋了值其实是空操作"的坑在本阶段实测踩到过一次。
    private val expectedInstant = Instant.parse("2026-09-16T08:30:00Z")
    private val expectedDate = LocalDate.of(2026, 9, 16)
    private val expectedLocal = LocalDateTime.of(2026, 9, 16, 8, 30)

    private fun persist() = committed {
        inTenant {
            entityManager.persist(
                TimelineEntity().apply {
                    id = 1
                    markAt = expectedInstant
                    bizDate = expectedDate
                    localMark = expectedLocal
                }
            )
            entityManager.flush()
        }
    }

    @Test
    fun `Instant 跨时区读回同一个瞬间`() {
        persist()
        clearPersistenceContext()

        assertEquals(expectedInstant, committed { inTenant { entityManager.find(TimelineEntity::class.java, 1L) } }.markAt)
    }

    @Test
    fun `Instant 在库中是 UTC 墙上时间 而不是本地时间`() {
        persist()

        val stored = MySqlTestSupport.queryStrings(
            dataSource,
            "select date_format(mark_at, '%Y-%m-%d %H:%i:%s') from ${physical("t_map_timeline")} where id = 1",
        ).single()

        // 08:30Z 落库就是 08:30；若时区绑定被改成 JVM 默认（+08），这里会变成 16:30
        assertEquals("2026-09-16 08:30:00", stored)
    }

    @Test
    fun `日期与本地时间原样存取 不参与时区换算`() {
        persist()
        clearPersistenceContext()

        val loaded = committed { inTenant { entityManager.find(TimelineEntity::class.java, 1L) } }
        assertEquals(expectedDate, loaded.bizDate)
        assertEquals(expectedLocal, loaded.localMark)

        val storedDate = MySqlTestSupport.queryStrings(
            dataSource,
            "select date_format(biz_date, '%Y-%m-%d') from ${physical("t_map_timeline")} where id = 1",
        ).single()
        assertEquals("2026-09-16", storedDate)
    }

    @Test
    fun `微秒精度被保留 datetime 六位`() {
        val precise = Instant.parse("2026-09-16T08:30:00.123456Z")
        committed {
            inTenant {
                entityManager.persist(
                    TimelineEntity().apply {
                        id = 2
                        markAt = precise
                        bizDate = expectedDate
                        localMark = expectedLocal
                    }
                )
                entityManager.flush()
            }
        }
        clearPersistenceContext()

        assertEquals(precise, committed { inTenant { entityManager.find(TimelineEntity::class.java, 2L) } }.markAt)
    }
}
