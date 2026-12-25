package com.kmpc.platform.persistence.mapping

import com.kmpc.platform.testing.MySqlTestSupport
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 继承映射验证：`SINGLE_TABLE`（sealed class + 鉴别列）与 `JOINED`（父子各一张表）。
 *
 * 关键隔离结论：**JOINED 继承的子类表也是租户表**，必须同样以 `t_` 开头；
 * 校验器用 `forEachTableDetails` 把两张表都收进来检查（Phase 0.5 修正）。
 */
@SpringBootTest(classes = [MappingTestApplication::class])
class InheritanceMappingTest : MappingTestBase() {

    @Test
    fun `单表继承 子类按鉴别列落库并可多态查询`() {
        committed {
            inTenant {
                entityManager.persist(
                    ClassScheduleEntity().apply {
                        id = 1
                        classroom = "A101"
                        status = ScheduleStatus.PLANNED
                    }
                )
                entityManager.persist(
                    ExamScheduleEntity().apply {
                        id = 2
                        seatNo = 30
                        status = ScheduleStatus.FINISHED
                    }
                )
                entityManager.flush()
            }
        }
        clearPersistenceContext()

        val all = committed {
            inTenant { entityManager.createQuery("from ScheduleEntity order by id", ScheduleEntity::class.java).resultList }
        }
        assertEquals(2, all.size)
        assertTrue(all[0] is ClassScheduleEntity, "第一个是课程日程，实际：${all[0]::class.simpleName}")
        assertTrue(all[1] is ExamScheduleEntity, "第二个是考试日程，实际：${all[1]::class.simpleName}")
        assertEquals("A101", (all[0] as ClassScheduleEntity).classroom)
        assertEquals(30, (all[1] as ExamScheduleEntity).seatNo)
    }

    @Test
    fun `单表继承只落一行 鉴别列与枚举都以字符串存储`() {
        committed {
            inTenant {
                entityManager.persist(
                    ClassScheduleEntity().apply {
                        id = 10
                        classroom = "B202"
                        status = ScheduleStatus.ONGOING
                    }
                )
                entityManager.flush()
            }
        }

        assertEquals(1, physicalRowCount("t_map_schedule"), "单表继承写一行，不是父子各一行")
        val kind = MySqlTestSupport.queryStrings(
            dataSource,
            "select kind from ${physical("t_map_schedule")} where id = 10",
        ).single()
        val status = MySqlTestSupport.queryStrings(
            dataSource,
            "select status from ${physical("t_map_schedule")} where id = 10",
        ).single()
        assertEquals("CLASS", kind, "鉴别列写的是 @DiscriminatorValue")
        assertEquals("ONGOING", status, "枚举以字符串落库，不是序号")
    }

    @Test
    fun `JOINED 继承 父子两张表都带租户后缀`() {
        committed {
            inTenant {
                entityManager.persist(
                    VideoLessonEntity().apply {
                        id = 100
                        title = "第一课"
                        durationSeconds = 600
                    }
                )
                entityManager.flush()
            }
        }
        clearPersistenceContext()

        val loaded = committed { inTenant { entityManager.find(VideoLessonEntity::class.java, 100L) } }
        assertEquals(600, loaded.durationSeconds)
        assertEquals("第一课", loaded.title)

        // 父子表都写进了各自的租户分表，模版表保持为空
        assertEquals(1, physicalRowCount("t_map_lesson"))
        assertEquals(1, physicalRowCount("t_map_video_lesson"))
        assertEquals(0, MySqlTestSupport.count(dataSource, "t_map_video_lesson").toInt())
    }

    @Test
    fun `JOINED 继承的子类表被校验器覆盖 不靠人工逐个标注`() {
        val entries = tenantTableValidator.collectEntries()
        val videoLesson = entries.single { it.entityName.endsWith("VideoLessonEntity") }

        assertTrue(
            videoLesson.tableNames.containsAll(listOf("t_map_lesson", "t_map_video_lesson")),
            "子类的物理表必须全部被收集，实际：${videoLesson.tableNames}",
        )
        assertEquals(
            com.kmpc.platform.persistence.tenant.TenantTableScope.TENANT,
            videoLesson.scope,
            "子类不重复标注 @TenantTable，靠注解可继承获得根类的范围",
        )
    }

    @Test
    fun `单表继承的子类解析到根类的物理表`() {
        val entries = tenantTableValidator.collectEntries()
        val classSchedule = entries.single { it.entityName.endsWith("ClassScheduleEntity") }
        assertEquals(listOf("t_map_schedule"), classSchedule.tableNames)
    }
}
