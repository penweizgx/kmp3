package com.kmpc.kmp3

import com.kmpc.kmp3.support.AttendanceHttpWorld
import com.kmpc.kmp3.support.expectStatus
import com.kmpc.kmp3.support.json
import com.kmpc.kmp3.support.jsonList
import com.kmpc.kmp3.support.jsonLong
import com.kmpc.kmp3.support.jsonText
import com.kmpc.platform.outbox.OutboxDispatcher
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.sql.DataSource
import kotlin.test.assertEquals
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.web.servlet.MockMvc

@SpringBootTest(properties = [
    "spring.sql.init.mode=never",
    "kmpc.outbox.dispatch.enabled=false",
    "kmpc.persistence.database-isolation.enabled=true",
    "kmpc.persistence.database-isolation.platform-database=kmp_platform_test_admissions_9299396",
    "kmpc.persistence.database-isolation.platform-schema=classpath:db/platform/V001__platform.sql",
    "kmpc.tenant.sequence.start-code=9299396",
    "kmpc.tenant.sequence.max-code=9299396",
])
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AdmissionHttpIT {
    @Autowired private lateinit var mockMvc: MockMvc
    @Autowired @Qualifier("platformDataSource") private lateinit var platformDataSource: DataSource
    @Autowired @Qualifier("tenantDataSource") private lateinit var tenantDataSource: DataSource
    @Value("\${spring.datasource.url}") private lateinit var mysqlUrl: String
    @Value("\${spring.datasource.username}") private lateinit var mysqlUser: String
    @Value("\${spring.datasource.password}") private lateinit var mysqlPassword: String

    @Autowired
    private lateinit var outboxDispatcher: OutboxDispatcher

    private lateinit var world: AttendanceHttpWorld
    private val base = "/api/enrollment/admissions"

    @BeforeAll
    fun provision() {
        world = AttendanceHttpWorld(mockMvc, platformDataSource, tenantDataSource) {
            outboxDispatcher.dispatchPending()
        }
        world.provision("招生集成测试", "招生校区", "隔离校区", "一班",
            studentNames = listOf("已建档学生"), prepareAttendanceDay = false)
    }

    @AfterAll
    fun cleanup() {
        if (!::world.isInitialized) return
        val authority = mysqlUrl.removePrefix("jdbc:mysql://").substringBefore('?').substringBefore('/')
        val settings = mysqlUrl.substringAfter('?', "")
        DriverManager.getConnection("jdbc:mysql://$authority/information_schema?$settings", mysqlUser, mysqlPassword).use { connection ->
            connection.createStatement().use { statement ->
                if (world.tenantId != 0L) {
                    check(world.tenantId == 9299396L)
                    statement.executeUpdate("DROP DATABASE IF EXISTS kmp_tenant_9299396")
                }
                statement.executeUpdate("DROP DATABASE IF EXISTS kmp_platform_test_admissions_9299396")
            }
        }
    }

    @Test
    fun `缺少年龄被拒绝，正确登记座机和月龄后可修改原备注`() {
        post("", """{"commandId":"${command()}","campusId":"${world.campusId}","profile":{"phone":"021-87654321"}}""")
            .expectStatus(400).also { assertEquals(51001L, it.jsonLong("$.code")) }
        val appointment = register("021-87654321", """ ,"firstNote":"第一次联系" """)
        val id = appointment.jsonText("$.data.admissionId")
        val note = appointment.jsonText("$.data.noteId")
        get("/$id").expectStatus(200).also {
            assertEquals(0L, it.jsonLong("$.data.currentAge.years"))
            assertEquals(8L, it.jsonLong("$.data.currentAge.months"))
        }
        post("/$id/notes", json("commandId" to command(), "body" to "第二次联系")).expectStatus(200)
        post("/$id/notes/$note/revise", json("commandId" to command(), "expectedVersion" to "0", "body" to "更正首次记录"))
            .expectStatus(200)
        assertEquals(listOf("第二次联系", "更正首次记录"), get("/$id/notes").expectStatus(200).jsonList("$.data.items[*].body"))
        get("", mapOf("campusId" to world.otherCampusId.toString())).expectStatus(403)
        world.getJson("$base/$id", world.noPermissionToken, world.tenantId).expectStatus(403)
    }

    @Test
    fun `同号多孩匹配后两个入口分别关联，重复提交由回执重放`() {
        val phone = "13999998161"
        val first = register(phone).jsonText("$.data.admissionId")
        val second = register(phone).jsonText("$.data.admissionId")
        val matches = get("/matches", mapOf("purpose" to "STUDENT", "phone" to phone)).expectStatus(200)
        assertEquals(setOf(first, second), matches.jsonList("$.data.items[*].id").toSet())
        val existing = json("commandId" to command(), "expectedVersion" to "0", "origin" to "ADMISSION",
            "existingStudentId" to world.studentIds.single().toString())
        val firstReceipt = post("/$first/enroll", existing).expectStatus(200)
        assertEquals(firstReceipt.contentAsString, post("/$first/enroll", existing).expectStatus(200).contentAsString)
        assertEquals("ENROLLED", get("/$first").expectStatus(200).jsonText("$.data.stage"))
        assertEquals("PHONE", get("/$second").expectStatus(200).jsonText("$.data.stage"))

        post("/$second/enroll", newStudent("号码变更学生", "13999998162")).expectStatus(400).also {
            assertEquals(51005L, it.jsonLong("$.code"))
        }
        val creation = newStudent("新报名学生", phone)
        val secondReceipt = post("/$second/enroll", creation).expectStatus(200)
        assertEquals(secondReceipt.jsonText("$.data.studentId"), secondReceipt.jsonText("$.data.registration.studentId"))
        assertEquals(secondReceipt.contentAsString, post("/$second/enroll", creation).expectStatus(200).contentAsString)
    }

    @Test
    fun `并发办理只新建一名正式学生`() {
        val phone = "13999998163"
        val id = register(phone).jsonText("$.data.admissionId")
        val ready = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val results = (1..2).map { index ->
                pool.submit<Int> {
                    check(ready.await(10, TimeUnit.SECONDS))
                    post("/$id/enroll", newStudent("招生并发$index", phone)).status
                }
            }
            ready.countDown()
            assertEquals(listOf(200, 400), results.map { it.get(30, TimeUnit.SECONDS) }.sorted())
            assertEquals("ENROLLED", get("/$id").expectStatus(200).jsonText("$.data.stage"))
            val students = world.getJson("/api/enrollment/students", world.campusAdminToken, world.tenantId,
                mapOf("keyword" to "招生并发")).expectStatus(200)
            assertEquals(1L, students.jsonLong("$.data.total"))
        } finally {
            pool.shutdownNow()
        }
    }

    private fun get(path: String, params: Map<String, String> = emptyMap()) =
        world.getJson(base + path, world.campusAdminToken, world.tenantId, params)

    private fun post(path: String, body: String) = world.postJson(base + path, body, world.campusAdminToken, world.tenantId)

    private fun register(phone: String, extra: String = "") = post("",
        """{"commandId":"${command()}","campusId":"${world.campusId}","profile":{"phone":"$phone","ageYears":0,"ageMonths":8}$extra}""")
        .expectStatus(200)

    private fun newStudent(name: String, phone: String) =
        """{"commandId":"${command()}","expectedVersion":"0","origin":"STUDENT","newStudent":{"name":"$name","guardians":[{"phone":"$phone"}]}}"""

    private fun command(): String = UUID.randomUUID().toString()
}
