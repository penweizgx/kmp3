package com.kmpc.kmp3

import com.kmpc.identityaccess.application.role.DefineRoleHandler
import com.kmpc.kmp3.support.AttendanceRegressionWorld
import com.kmpc.kmp3.support.expectStatus
import com.kmpc.kmp3.support.jsonInt
import com.kmpc.kmp3.support.jsonList
import com.kmpc.kmp3.support.jsonText
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDate
import java.time.YearMonth
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.test.web.servlet.MockMvc
import tools.jackson.databind.ObjectMapper

/** 夹具合同的最小真库验证：结构对齐前端 `fixture.mjs`，并钉住“合法空月”返回空日期段。世界建完即清理，不落持久种子。 */
@SpringBootTest
@AutoConfigureMockMvc
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AttendanceFixtureContractIT {

    @Autowired
    private lateinit var mockMvc: MockMvc

    @Autowired
    private lateinit var dataSource: DataSource

    @Autowired
    private lateinit var defineRoles: DefineRoleHandler

    @Autowired
    private lateinit var mapper: ObjectMapper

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
    fun `夹具按场景输出八个套件且 ID 全为字符串`() {
        val fixture = world.fixtureInfo()
        @Suppress("UNCHECKED_CAST")
        val scenarios = fixture.getValue("scenarios") as Map<String, Any?>
        assertEquals(
            listOf("baseline", "permissions", "batch", "history", "month", "revocation", "transfer", "cold-start").sorted(),
            scenarios.keys.sorted(),
        )
        listOf("tenantId", "campusId", "clazzId", "date", "actors", "scenarios")
            .forEach { assertTrue(fixture.containsKey(it), "缺少顶层键 $it") }
        @Suppress("UNCHECKED_CAST")
        val actor = (fixture.getValue("actors") as Map<String, Any?>).values.first() as Map<String, Any?>
        assertEquals("ATTENDANCE_ACCEPTANCE_PASSWORD", actor.getValue("passwordEnv"))
        assertTrue(fixture.getValue("tenantId") is String && fixture.getValue("campusId") is String)
        @Suppress("UNCHECKED_CAST")
        val batch = scenarios.getValue("batch") as Map<String, Any?>
        assertEquals(listOf("conflict", "retry503", "retryUnknown", "success"), batch.keys.sorted())
        batch.values.forEach { entry ->
            val student = entry as Map<String, Any?>
            assertTrue(student.getValue("id") is String && (student.getValue("name") as String).isNotBlank())
        }
        @Suppress("UNCHECKED_CAST")
        val permissions = scenarios.getValue("permissions") as Map<String, Any?>
        @Suppress("UNCHECKED_CAST")
        val transfer = scenarios.getValue("transfer") as Map<String, Any?>
        assertEquals(listOf(world.base.clazzId.toString()), permissions.getValue("teacherClazzIds"))
        assertEquals(world.otherClazzId.toString(), transfer.getValue("targetClazzId"))
        assertTrue(transfer.getValue("formerClazzId") != transfer.getValue("targetClazzId"))
        // 守卫夹具：缺失日次日生效、不晚于夹具当天、目标班不同。
        @Suppress("UNCHECKED_CAST")
        val guard = transfer.getValue("guard") as Map<String, Any?>
        val missingDate = LocalDate.parse(guard.getValue("missingDate") as String)
        assertEquals(missingDate.plusDays(1), LocalDate.parse(guard.getValue("effectiveFrom") as String))
        assertTrue(!missingDate.isAfter(LocalDate.parse(fixture.getValue("date") as String)))
        assertTrue(guard.getValue("sourceClazzId") != guard.getValue("targetClazzId"))
        assertTrue((guard.getValue("student") as Map<*, *>)["id"] != (transfer.getValue("student") as Map<*, *>)["id"])
        // 供前端 validateFixture 交叉验证的合同样例（与持久种子文件分开）。
        val output = Path.of("build", "attendance-acceptance-fixture.contract.json").toAbsolutePath()
        Files.createDirectories(output.parent)
        Files.writeString(output, mapper.writeValueAsString(fixture))
    }

    @Test
    fun `空月早于首次入班且返回空日期段与空授权区间`() {
        val fixture = world.fixtureInfo()
        @Suppress("UNCHECKED_CAST")
        val monthScenario = (fixture.getValue("scenarios") as Map<String, Any?>).getValue("month") as Map<String, Any?>
        @Suppress("UNCHECKED_CAST")
        val emptyMonth = monthScenario.getValue("emptyMonth") as Map<String, Any?>
        val month = YearMonth.parse(emptyMonth.getValue("month") as String)
        assertTrue(month < YearMonth.from(world.earliestMembershipStart(world.permissionsStudentId)), "空月必须早于首次入班月")
        val response = world.base.studentMonth(world.permissionsStudentId, month).expectStatus(200)
        assertEquals("LIVE", response.jsonText("$.data.mode"))
        assertTrue(response.jsonList("$.data.days").isEmpty(), "空月不应返回日期行")
        assertTrue(response.jsonList("$.data.authorizedRanges").isEmpty(), "空月不应返回授权区间")
        assertEquals(0, response.jsonInt("$.data.summary.expectedDays"))
    }
}
