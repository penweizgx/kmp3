package com.kmpc.kmp3

import com.kmpc.identityaccess.application.role.DefineRoleHandler
import com.kmpc.kmp3.support.AttendanceRegressionWorld
import com.kmpc.kmp3.support.expectStatus
import com.kmpc.kmp3.support.jsonBoolean
import com.kmpc.kmp3.support.jsonInt
import com.kmpc.kmp3.support.jsonList
import com.kmpc.kmp3.support.jsonText
import com.kmpc.platform.testing.MySqlTestSupport
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.TestMethodOrder
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.test.web.servlet.MockMvc

/** 主班调班守卫与辅助班例外的真实组合根验证；只用生产接线，不替身 guard 或锁。 */
@SpringBootTest
@AutoConfigureMockMvc
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class AttendanceTransferGuardIT {

    @Autowired private lateinit var mockMvc: MockMvc
    @Autowired private lateinit var dataSource: DataSource
    @Autowired private lateinit var defineRoles: DefineRoleHandler

    private lateinit var world: AttendanceRegressionWorld

    @BeforeAll
    fun provisionWorld() {
        world = AttendanceRegressionWorld(mockMvc, dataSource, defineRoles)
        world.provision()
    }

    @AfterAll
    fun cleanWorld() {
        if (::world.isInitialized) world.cleanup()
    }

    @Test
    @Order(1)
    fun `主班缺失一天时调班被60001拒绝且归属不变`() {
        val before = world.membershipRows(world.guardStudentId)
        val denied = world.transferRequest(
            world.guardStudentId, world.guardMembershipId, world.base.clazzId, world.guardTargetClazzId, world.guardEffectiveFrom,
        )
        assertEquals(400, denied.status, "主班欠事实必须拒绝，实际：${denied.contentAsString}")
        assertEquals(60001, denied.jsonInt("$.code"))
        assertEquals(world.guardMissingDate.toString(), denied.jsonText("$.data.dates[0].date"), "阻塞日期必须是缺失当天")
        assertEquals("ATTENDANCE_INCOMPLETE", denied.jsonText("$.data.dates[0].reasonCode"))
        assertEquals(world.guardStudentId.toString(), denied.jsonText("$.data.studentId"))
        assertEquals(before, world.membershipRows(world.guardStudentId), "拒绝后主班与目标班归属都不得变化")
    }

    @Test
    @Order(2)
    fun `补录缺失日之后同一调班成功且新旧主班区间正确`() {
        val missingDate = world.guardMissingDate
        val roster = world.base.roster(date = missingDate).expectStatus(200)
        assertTrue(roster.jsonBoolean("$.data.calendarDay.attendanceDay"), "缺失日必须是应考勤日")
        world.base.change(world.guardStudentId, "SUPPLEMENT", reason = "补齐调班前考勤", date = missingDate).expectStatus(200)

        val accepted = world.transferRequest(
            world.guardStudentId, world.guardMembershipId, world.base.clazzId, world.guardTargetClazzId, world.guardEffectiveFrom,
        ).expectStatus(200)
        assertEquals(world.guardMembershipId.toString(), accepted.jsonText("$.data.sourceMembershipId"))
        assertEquals(world.guardEffectiveFrom.minusDays(1).toString(), accepted.jsonText("$.data.sourceValidTo"))
        assertEquals(world.guardEffectiveFrom.toString(), accepted.jsonText("$.data.targetValidFrom"))
        assertNotEquals(accepted.jsonText("$.data.sourceMembershipId"), accepted.jsonText("$.data.targetMembershipId"))

        val rows = world.membershipRows(world.guardStudentId).associateBy { it.getValue("id") }
        val source = rows.getValue(world.guardMembershipId.toString())
        assertEquals(world.base.clazzId.toString(), source.getValue("clazzId"))
        assertEquals(world.guardEffectiveFrom.minusDays(1).toString(), source.getValue("validTo"), "原主班应在生效日前一天闭合")
        val target = rows.getValue(accepted.jsonText("$.data.targetMembershipId"))
        assertEquals(world.guardTargetClazzId.toString(), target.getValue("clazzId"))
        assertEquals(world.guardEffectiveFrom.toString(), target.getValue("validFrom"))
        assertEquals("NULL", target.getValue("validTo"), "新主班应保持开放")
    }

    @Test
    @Order(3)
    fun `辅助班转班不受主班守卫阻塞且主班与日事实不变`() {
        val before = world.membershipRows(world.auxiliaryStudentId)
        val primaryBefore = before.filter { it.getValue("type") == "PRIMARY" }
        val facts = MySqlTestSupport.count(dataSource, "t_attendance_day_${world.base.tenantId}",
            "student_id = ${world.auxiliaryStudentId}")
        val accepted = world.transferRequest(
            world.auxiliaryStudentId, world.auxiliaryMembershipId, world.auxiliaryClazzId, world.auxiliaryTargetClazzId,
            world.base.today,
        ).expectStatus(200)
        assertEquals("AUXILIARY", accepted.jsonText("$.data.membershipType"), "辅助关系类型必须继承源关系")

        val after = world.membershipRows(world.auxiliaryStudentId)
        assertEquals(primaryBefore, after.filter { it.getValue("type") == "PRIMARY" }, "主班归属不得被辅助调班改动")
        val closedAuxiliary = after.single { it.getValue("id") == world.auxiliaryMembershipId.toString() }
        assertEquals(world.base.today.minusDays(1).toString(), closedAuxiliary.getValue("validTo"))
        val openedAuxiliary = after.single { it.getValue("id") == accepted.jsonText("$.data.targetMembershipId") }
        assertEquals(world.auxiliaryTargetClazzId.toString(), openedAuxiliary.getValue("clazzId"))
        assertEquals(world.base.today.toString(), openedAuxiliary.getValue("validFrom"))
        assertEquals(
            facts,
            MySqlTestSupport.count(dataSource, "t_attendance_day_${world.base.tenantId}", "student_id = ${world.auxiliaryStudentId}"),
            "辅助调班不得产生日事实变化",
        )
    }
}
