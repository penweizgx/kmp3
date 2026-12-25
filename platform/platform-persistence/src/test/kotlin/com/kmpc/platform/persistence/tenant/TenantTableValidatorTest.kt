package com.kmpc.platform.persistence.tenant

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TenantTableValidatorTest {

    private fun tenant(name: String, table: String?) =
        TenantTableEntry(name, TenantTableScope.TENANT, listOfNotNull(table))

    private fun platform(name: String, table: String?) =
        TenantTableEntry(name, TenantTableScope.PLATFORM, listOfNotNull(table))

    @Test
    fun `合规实体全部通过`() {
        val violations = TenantTableValidator.validate(
            listOf(
                tenant("com.kmpc.billing.FinanceBill", "t_probe_finance_bill"),
                tenant("com.kmpc.enrollment.Student", "t_student"),
                platform("com.kmpc.tenant.Tenant", "p_tenant"),
            )
        )
        assertTrue(violations.isEmpty(), "不应有违规: $violations")
    }

    @Test
    fun `未标注 TenantTable 的实体违规`() {
        val violations = TenantTableValidator.validate(
            listOf(TenantTableEntry("com.kmpc.course.Course", null, listOf("t_course")))
        )
        assertEquals(1, violations.size)
        assertTrue(violations.single().contains("@TenantTable"))
    }

    @Test
    fun `TENANT 实体表名必须 t_ 前缀`() {
        val violations = TenantTableValidator.validate(listOf(tenant("com.kmpc.X", "student")))
        assertEquals(1, violations.size)
        assertTrue(violations.single().contains("t_"))
    }

    @Test
    fun `PLATFORM 实体表名必须 p_ 前缀`() {
        val violations = TenantTableValidator.validate(listOf(platform("com.kmpc.Y", "t_account")))
        assertEquals(1, violations.size)
        assertTrue(violations.single().contains("p_"))
    }

    @Test
    fun `无法解析表名时报违规`() {
        val violations = TenantTableValidator.validate(listOf(tenant("com.kmpc.W", null)))
        assertEquals(1, violations.size)
        assertTrue(violations.single().contains("无法解析物理表名"))
    }

    @Test
    fun `多个违规一次全部返回`() {
        val violations = TenantTableValidator.validate(
            listOf(
                TenantTableEntry("com.kmpc.A", null, listOf("t_a")),
                tenant("com.kmpc.B", "b_table"),
                platform("com.kmpc.C", "t_c"),
            )
        )
        assertEquals(3, violations.size)
    }

    @Test
    fun `含数字但不以下划线数字结尾的逻辑表名不算已路由`() {
        val violations = TenantTableValidator.validate(listOf(tenant("com.kmpc.E", "t_report_2026")))
        assertTrue(violations.isEmpty(), "t_report_2026 是合法逻辑表名: $violations")
    }

    @Test
    fun `JOINED 继承下子类的每张表都要满足前缀`() {
        val violations = TenantTableValidator.validate(
            listOf(
                TenantTableEntry(
                    "com.kmpc.course.VideoLesson",
                    TenantTableScope.TENANT,
                    listOf("t_lesson", "video_lesson"),
                )
            )
        )
        assertEquals(1, violations.size)
        assertTrue(violations.single().contains("video_lesson"), "应指出是哪张表越界: $violations")
    }

    @Test
    fun `集合表必须与宿主实体同范围`() {
        val violations = TenantTableValidator.validate(
            entries = listOf(tenant("com.kmpc.enrollment.Student", "t_student")),
            collectionTables = listOf(
                CollectionTableEntry("com.kmpc.enrollment.Student", TenantTableScope.TENANT, "Student.tags", "student_tag"),
            ),
        )
        assertEquals(1, violations.size)
        assertTrue(violations.single().contains("集合表"), "应明确指出集合表违规: $violations")
    }

    @Test
    fun `命名合规的集合表通过`() {
        val violations = TenantTableValidator.validate(
            entries = listOf(tenant("com.kmpc.enrollment.Student", "t_student")),
            collectionTables = listOf(
                CollectionTableEntry("com.kmpc.enrollment.Student", TenantTableScope.TENANT, "Student.tags", "t_student_tag"),
                CollectionTableEntry("com.kmpc.tenant.Tenant", TenantTableScope.PLATFORM, "Tenant.features", "p_tenant_feature"),
            ),
        )
        assertTrue(violations.isEmpty(), "不应有违规: $violations")
    }

    @Test
    fun `宿主未标注 TenantTable 时集合表无法判定范围`() {
        val violations = TenantTableValidator.validate(
            entries = emptyList(),
            collectionTables = listOf(
                CollectionTableEntry("com.kmpc.X", null, "X.tags", "t_x_tag"),
            ),
        )
        assertEquals(1, violations.size)
        assertTrue(violations.single().contains("无法判定隔离范围"))
    }
}
