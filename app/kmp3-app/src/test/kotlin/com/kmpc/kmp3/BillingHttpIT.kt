package com.kmpc.kmp3

import com.kmpc.kmp3.support.AttendanceHttpWorld
import com.kmpc.kmp3.support.expectStatus
import com.kmpc.kmp3.support.json
import com.kmpc.kmp3.support.jsonList
import com.kmpc.kmp3.support.jsonLong
import com.kmpc.kmp3.support.jsonText
import com.kmpc.platform.outbox.OutboxDispatcher
import java.sql.DriverManager
import java.time.YearMonth
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.web.servlet.MockMvc

@SpringBootTest(properties = [
    "spring.sql.init.mode=never",
    "kmpc.outbox.dispatch.enabled=false",
    "kmpc.persistence.database-isolation.enabled=true",
    "kmpc.persistence.database-isolation.platform-database=kmp_platform_test_billing_9299399",
    "kmpc.persistence.database-isolation.platform-schema=classpath:db/platform/V001__platform.sql",
    "kmpc.tenant.sequence.start-code=9299399",
    "kmpc.tenant.sequence.max-code=9299399",
])
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BillingHttpIT {
    @Autowired
    private lateinit var mockMvc: MockMvc

    @Autowired
    @Qualifier("platformDataSource")
    private lateinit var platformDataSource: DataSource

    @Autowired
    @Qualifier("tenantDataSource")
    private lateinit var tenantDataSource: DataSource

    @Value("\${spring.datasource.url}")
    private lateinit var mysqlUrl: String

    @Value("\${spring.datasource.username}")
    private lateinit var mysqlUser: String

    @Value("\${spring.datasource.password}")
    private lateinit var mysqlPassword: String

    @Autowired
    private lateinit var outboxDispatcher: OutboxDispatcher

    private lateinit var world: AttendanceHttpWorld

    @BeforeAll
    fun provision() {
        world = AttendanceHttpWorld(mockMvc, platformDataSource, tenantDataSource) {
            outboxDispatcher.dispatchPending()
        }
        world.provision(
            tenantName = "学生收费集成测试",
            campusName = "收费校区",
            otherCampusName = "另一校区",
            clazzDisplayName = "海棠班",
            studentNames = listOf(
                "李思远", "王晨曦", "张安然", "陈星河", "刘子宁", "林晓月",
                "徐芷晴", "赵一诺", "孙宇航", "郑诗涵",
            ),
            prepareAttendanceDay = false,
        )
    }

    @AfterAll
    fun cleanup() {
        if (!::world.isInitialized) return
        val authority = mysqlUrl.removePrefix("jdbc:mysql://").substringBefore('?').substringBefore('/')
        val settings = mysqlUrl.substringAfter('?', "")
        DriverManager.getConnection("jdbc:mysql://$authority/information_schema?$settings", mysqlUser, mysqlPassword).use { connection ->
            connection.createStatement().use { statement ->
                if (world.tenantId != 0L) {
                    check(world.tenantId == 9299399L)
                    statement.executeUpdate("DROP DATABASE IF EXISTS kmp_tenant_9299399")
                }
                statement.executeUpdate("DROP DATABASE IF EXISTS kmp_platform_test_billing_9299399")
            }
        }
    }

    @Test
    fun `校区人员配置方案确认收费后可查流水，预收和收费重试只入账一次`() {
        val student = world.studentIds[0].toString()
        assertEquals(listOf(world.campusId.toString()), listCampuses().expectStatus(200).jsonList("$.data[*].id"))
        val term = get("/terms").expectStatus(200).jsonList("$.data").filterIsInstance<Map<*, *>>()
            .single { it["id"].toString() == world.termId.toString() }
        assertEquals(setOf("id", "name", "startDate", "endDate"), term.keys)
        assertTrue(term["name"].toString().contains("学年演示学期"))
        assertEquals(world.termStart.toString(), term["startDate"])
        assertEquals(world.today.plusDays(70).toString(), term["endDate"])
        assertEquals(listOf(student), get("/students", mapOf("keyword" to "李思远")).expectStatus(200).jsonList("$.data.items[*].id"))
        get("/students", campus = world.otherCampusId).expectStatus(403)
        get("/students", token = world.noPermissionToken).expectStatus(403)
        get("/students", token = world.operatorToken).expectStatus(403)

        val subject = post(
            "/subjects",
            mapOf("name" to "保教费", "kind" to "TIME", "collectionTiming" to "ADVANCE",
                "confirmed" to true, "commandId" to commandId()),
        ).expectStatus(200).jsonText("$.data.entityId")
        val rate = post(
            "/rates",
            mapOf("subjectId" to subject, "name" to "月度标准", "unit" to "MONTH",
                "amountCents" to "120000", "confirmed" to true, "commandId" to commandId()),
        ).expectStatus(200).jsonText("$.data.entityId")

        val month = YearMonth.from(world.today)
        val plan = mapOf(
            "studentIds" to listOf(student), "subjectId" to subject, "rateId" to rate,
            "startDate" to month.atDay(1).toString(),
        )
        val planPreview = post("/plans/preview", plan).expectStatus(200).jsonText("$.data.previewToken")
        post("/plans", plan + mapOf("previewToken" to planPreview, "commandId" to commandId())).expectStatus(200)
        assertEquals(listOf(rate), get("/students/$student").expectStatus(200).jsonList("$.data.plans[*].rateId"))

        val charge = mapOf(
            "studentId" to student,
            "lines" to listOf(mapOf(
                "rateId" to rate, "startDate" to month.atDay(1).toString(), "endDate" to month.atEndOfMonth().toString(),
            )),
            "channels" to cash("120000"),
        )
        val preview = post("/charges/preview", charge).expectStatus(200)
        assertEquals(120000L, preview.jsonLong("$.data.externalCents"))
        val confirmation = charge + mapOf(
            "previewToken" to preview.jsonText("$.data.previewToken"), "commandId" to commandId(), "confirmed" to true,
        )
        val record = post("/charges", confirmation).expectStatus(200).jsonText("$.data.entityId")
        assertEquals(record, post("/charges", confirmation).expectStatus(200).jsonText("$.data.entityId"))
        assertEquals(120000L, get("/records/$record").expectStatus(200).jsonLong("$.data.receivedCents"))

        val deposit = mapOf(
            "studentId" to student, "amountCents" to "10000", "channels" to cash("10000"),
            "reason" to "待确定服务", "confirmed" to true, "commandId" to commandId(),
        )
        val depositId = post("/deposits", deposit).expectStatus(200).jsonText("$.data.entityId")
        assertEquals(depositId, post("/deposits", deposit).expectStatus(200).jsonText("$.data.entityId"))
        assertEquals(10000L, get("/deposits/$depositId").expectStatus(200).jsonLong("$.data.remainingCents"))

        val records = get("/records", mapOf("studentId" to student)).expectStatus(200)
        assertEquals(setOf("CHARGE", "DEPOSIT"), records.jsonList("$.data.items[*].kind").toSet())
        assertEquals(2, records.jsonList("$.data.items[*].id").size)
        assertEquals(130000L, records.jsonLong("$.data.totals.receivedCents"))
    }

    @Test
    fun `离校后仍可在历史归属校区查档并完成无未决款清算`() {
        val student = world.studentIds[1].toString()
        world.postJson(
            "/api/enrollment/students/$student/leave",
            json("leftDate" to world.today.toString(), "reason" to "转校", "commandId" to commandId()),
            world.operatorToken,
            world.tenantId,
        ).expectStatus(200)
        val departed = get("/students", mapOf("departed" to "true")).expectStatus(200)
        assertEquals(listOf(student), departed.jsonList("$.data.items[*].id"))
        val profile = get("/students/$student").expectStatus(200)
        post("/students/$student/clearance", mapOf(
            "commandId" to commandId(), "confirmed" to true, "expectedVersion" to profile.jsonText("$.data.version"),
        )).expectStatus(200)
        assertEquals("CLEARED", get("/students/$student").expectStatus(200).jsonText("$.data.clearance.status"))
    }

    @Test
    fun `原抵扣优先恢复，部分实退和重复确认可对账`() {
        val student = world.studentIds[2].toString()
        val line = lineWithBalance(student, "退款校服")
        val first = refund(line, "30000")
        assertRefundSplit(first, 30000, 0)
        commitRefund(line, "30000", first).expectStatus(200)

        val second = refund(line, "45000")
        assertRefundSplit(second, 20000, 25000)
        val secondCommand = commandId()
        val secondRecord = commitRefund(line, "45000", second, secondCommand).expectStatus(200).jsonText("$.data.entityId")
        assertEquals(secondRecord, commitRefund(line, "45000", second, secondCommand).expectStatus(200).jsonText("$.data.entityId"))

        val third = refund(line, "125000")
        assertRefundSplit(third, 0, 125000)
        commitRefund(line, "125000", third).expectStatus(200)
        val records = get("/records", mapOf("studentId" to student)).expectStatus(200)
        assertEquals(150000L, records.jsonLong("$.data.totals.refundedCents"))
        assertEquals(50000L, get("/students/$student").expectStatus(200).jsonLong("$.data.balanceCents"))
        assertTrue(post("/dispositions/preview", refundInput("LINE", line, "1")).status in 400..409)
    }

    @Test
    fun `两位经办人同一余额份额预览，后确认者不能擅自改为实退`() {
        val student = world.studentIds[3].toString()
        val line = lineWithBalance(student, "并发校服")
        commitRefund(line, "30000", refund(line, "30000")).expectStatus(200)
        val secondPhone = AttendanceHttpWorld.nextPhone()
        val secondAccount = world.register(secondPhone)
        val employee = world.createEmployee("收费复核员", secondPhone, world.campusId)
        world.linkEmployeeAccount(employee, secondAccount)
        world.grantRole(employee, "tenant-admin")
        val actors = listOf(world.campusAdminToken, world.login(secondPhone))
        val previews = actors.map { refund(line, "20000", it).also { preview -> assertRefundSplit(preview, 20000, 0) } }
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val submissions = actors.zip(previews).map { (token, preview) ->
                pool.submit<MockHttpServletResponse> {
                    check(start.await(10, TimeUnit.SECONDS))
                    commitRefund(line, "20000", preview, token = token)
                }
            }
            start.countDown()
            val statuses = submissions.map { it.get(20, TimeUnit.SECONDS).status }
            assertEquals(1, statuses.count { it == 200 }, statuses.toString())
            assertEquals(1, statuses.count { it == 400 || it == 409 }, statuses.toString())
        } finally {
            pool.shutdownNow()
        }
        assertEquals(50000L, get("/students/$student").expectStatus(200).jsonLong("$.data.balanceCents"))
        assertEquals(0L, get("/records", mapOf("studentId" to student)).expectStatus(200).jsonLong("$.data.totals.refundedCents"))
    }

    @Test
    fun `待审批留存占用预收余款并拒绝退款，等额渠道独立计数`() {
        val student = world.studentIds[4].toString()
        val depositId = post("/deposits", mapOf(
            "studentId" to student, "amountCents" to "20000", "channels" to cash("20000"),
            "reason" to "预收待核", "confirmed" to true, "commandId" to commandId(),
        )).expectStatus(200).jsonText("$.data.entityId")
        val deposit = get("/deposits/$depositId").expectStatus(200)
        post("/deposits/$depositId/retentions", mapOf(
            "expectedVersion" to deposit.jsonText("$.data.version"), "amountCents" to "20000",
            "reason" to "申请留存", "confirmed" to true, "commandId" to commandId(),
        )).expectStatus(200)
        val pending = get("/deposits/$depositId").expectStatus(200)
        assertEquals(20000L, pending.jsonLong("$.data.pendingCents"))
        assertEquals(0L, pending.jsonLong("$.data.availableCents"))
        assertTrue(post("/dispositions/preview", refundInput("DEPOSIT", depositId, "1")).status in 400..409)

        val rates = listOf("保教" to "600000", "伙食" to "44000", "校车" to "120000", "物料" to "15000")
            .map { (name, amount) -> quantityRate("合单$name", amount) }
        val channels = cash("389500") + mapOf("channelId" to "WECHAT", "amountCents" to "389500")
        val record = charge(student, rates.map { (_, rate) -> mapOf("rateId" to rate, "quantity" to 1) }, channels)
        val result = get("/records", mapOf("studentId" to student, "subjectId" to rates.first().first, "channelId" to "CASH"))
            .expectStatus(200)
        assertEquals(listOf(record), result.jsonList("$.data.items[*].id"))
        assertEquals(779000L, result.jsonLong("$.data.totals.receivedCents"))
        assertEquals(389500L, result.jsonLong("$.data.totals.channelReceivedCents"))
        assertEquals(listOf("389500", "389500"), get("/records/$record").expectStatus(200).jsonList("$.data.channels[*].amountCents"))
    }

    @Test
    fun `班主任获状态权限后只能看任教班级的脱敏状态`() {
        val phone = AttendanceHttpWorld.nextPhone()
        val account = world.register(phone)
        val employee = world.createEmployee("班主任", phone, world.campusId)
        world.linkEmployeeAccount(employee, account)
        world.postJson(
            "/api/staffing/employees/$employee/teachings",
            json("clazzId" to world.clazzId.toString(), "type" to "HEAD_TEACHER", "fromDate" to world.today.toString()),
            world.operatorToken,
            world.tenantId,
        ).expectStatus(200)
        val teacher = world.login(phone)
        get("/payment-statuses", token = teacher).expectStatus(403)

        val role = "billing-test-status"
        val template = "tpl.$role"
        world.postJson(
            "/api/identity/platform/role-templates/define",
            json("templateCode" to template, "roleCode" to role, "name" to "班主任收费状态",
                "tier" to "TENANT", "tenantUsable" to true, "tenantCustomizable" to false, "isAssignable" to true,
                "resourceCodes" to listOf("billing:status:read")),
            world.operatorToken,
        ).expectStatus(200)
        world.postJson("/api/identity/roles/adopt-template", json("templateCode" to template), world.operatorToken, world.tenantId)
            .expectStatus(200)
        world.grantRole(employee, role)

        val student = world.studentIds[5].toString()
        val projectName = "班级保教项目"
        val (subject, rate) = timeRate(projectName, "48000")
        val plan = mapOf(
            "studentIds" to listOf(student), "subjectId" to subject, "rateId" to rate,
            "startDate" to world.today.toString(), "agreementMode" to "SET",
            "agreementCents" to "0", "agreementReason" to "家庭减免审批备注",
        )
        val planToken = post("/plans/preview", plan).expectStatus(200).jsonText("$.data.previewToken")
        post("/plans", plan + mapOf("previewToken" to planToken, "commandId" to commandId())).expectStatus(200)

        assertEquals(listOf(world.clazzId.toString()), get("/clazzes", token = teacher).expectStatus(200).jsonList("$.data[*].id"))
        val statuses = get("/payment-statuses", mapOf("keyword" to "林晓月"), token = teacher).expectStatus(200)
        val row = statuses.jsonList("$.data.items").single() as Map<*, *>
        assertEquals(student, row["id"].toString())
        assertEquals(subject, row["subjectId"].toString())
        assertEquals(projectName, row["subjectName"])
        assertEquals("NOT_REQUIRED", row["status"])
        assertEquals(setOf("id", "studentNo", "name", "clazzId", "clazzName", "subjectId", "subjectName", "status"), row.keys)
        val anotherClass = world.createClazz(world.campusId, world.termId, "隔壁班")
        get("/payment-statuses", mapOf("clazzId" to anotherClass.toString()), token = teacher).expectStatus(403)
        get("/students", token = teacher).expectStatus(403)
        get("/records", token = teacher).expectStatus(403)
        get("/records/export", token = teacher).expectStatus(403)
        get("/terms", token = teacher).expectStatus(403)
    }

    @Test
    fun `过去月份人工录入待收依据后可按月收费核销`() {
        val student = world.studentIds[6].toString()
        val (subject, rate) = timeRate("事后人工伙食费", "99000", "AFTER")
        val month = YearMonth.from(world.today).minusMonths(1)
        val monthPath = "/months/$month"
        val filters = mapOf("subjectId" to subject, "keyword" to student)
        assertEquals("UNARCHIVED", get(monthPath, filters).expectStatus(200).jsonText("$.data.items[0].status"))

        val review = mapOf(
            "studentId" to student, "subjectId" to subject, "amountCents" to "26000",
            "attendanceDays" to 20, "attendedDays" to 18, "leaveDays" to 2,
            "reason" to "逐日核对后的实际费用", "evidence" to "已核对该月线下签字记录",
        )
        val preview = post("$monthPath/preview", review).expectStatus(200)
        assertEquals("PENDING", preview.jsonText("$.data.row.status"))
        assertEquals("MANUAL", preview.jsonText("$.data.row.source"))
        post(monthPath, review + mapOf(
            "previewToken" to preview.jsonText("$.data.previewToken"), "commandId" to commandId(), "confirmed" to true,
        )).expectStatus(200)

        val pending = get(monthPath, filters + ("status" to "PENDING")).expectStatus(200)
        assertEquals(26000L, pending.jsonLong("$.data.items[0].suggestedCents"))
        assertEquals(0L, pending.jsonLong("$.data.items[0].processedCents"))
        assertTrue(get("/records", mapOf("studentId" to student)).expectStatus(200).jsonList("$.data.items").isEmpty())
        val line = monthLine(rate, month) + ("reviewMonth" to month.toString())
        val chargeId = charge(student, listOf(line), cash("26000"))
        val record = get("/records/$chargeId").expectStatus(200)
        assertEquals(26000L, record.jsonLong("$.data.receivedCents"))
        val processed = get(monthPath, filters + ("status" to "PROCESSED")).expectStatus(200)
        assertEquals("PROCESSED", processed.jsonText("$.data.items[0].status"))
        assertEquals("MANUAL", processed.jsonText("$.data.items[0].source"))
        assertEquals(26000L, processed.jsonLong("$.data.items[0].processedCents"))
        assertEquals(0L, processed.jsonLong("$.data.items[0].remainingDeltaCents"))
        assertEquals(record.jsonText("$.data.lines[0].id"), processed.jsonText("$.data.items[0].lineId"))
    }

    @Test
    fun `批量收费有逐行结果，重试保留成功回执且未提交的预览行不入账`() {
        val students = world.studentIds.subList(7, 10).map(Long::toString)
        val (subject, rate) = timeRate("批量保教费", "46000")
        val line = monthLine(rate, YearMonth.from(world.today))
        val inputs = students.map { student ->
            mapOf("studentId" to student, "lines" to listOf(line), "channels" to cash("46000"))
        }
        val previews = post("/charges/batch/preview", mapOf("items" to inputs)).expectStatus(200)
        assertEquals(students, previews.jsonList("$.data.items[*].studentId"))
        val overlapping = charge(students[1], listOf(line), cash("46000"))
        val confirmed = inputs.take(2).mapIndexed { index, input ->
            input + mapOf(
                "previewToken" to previews.jsonText("$.data.items[$index].preview.previewToken"),
                "commandId" to commandId(), "confirmed" to true,
            )
        }
        val payload = mapOf("items" to confirmed)
        val result = post("/charges/batch", payload).expectStatus(200)
        assertEquals(students.take(2), result.jsonList("$.data.items[*].studentId"))
        val accepted = result.jsonText("$.data.items[0].receipt.entityId")
        assertEquals("PERIOD_OVERLAP", result.jsonText("$.data.items[1].error.reason"))
        val replay = post("/charges/batch", payload).expectStatus(200)
        assertEquals(accepted, replay.jsonText("$.data.items[0].receipt.entityId"))
        assertEquals("PERIOD_OVERLAP", replay.jsonText("$.data.items[1].error.reason"))

        val records = get("/records", mapOf("subjectId" to subject)).expectStatus(200)
        assertEquals(setOf(accepted, overlapping), records.jsonList("$.data.items[*].id").toSet())
        assertEquals(2, records.jsonList("$.data.items[*].id").size)
        assertEquals(92000L, records.jsonLong("$.data.totals.receivedCents"))
        assertTrue(get("/records", mapOf("studentId" to students[2])).expectStatus(200).jsonList("$.data.items").isEmpty())
    }

    private fun timeRate(name: String, amount: String, timing: String = "ADVANCE"): Pair<String, String> {
        val subject = post("/subjects", mapOf(
            "name" to name, "kind" to "TIME", "collectionTiming" to timing,
            "confirmed" to true, "commandId" to commandId(),
        )).expectStatus(200).jsonText("$.data.entityId")
        val rate = post("/rates", mapOf(
            "subjectId" to subject, "name" to "月度标准", "unit" to "MONTH", "amountCents" to amount,
            "confirmed" to true, "commandId" to commandId(),
        )).expectStatus(200).jsonText("$.data.entityId")
        return subject to rate
    }

    private fun monthLine(rate: String, month: YearMonth) = mapOf(
        "rateId" to rate, "startDate" to month.atDay(1).toString(), "endDate" to month.atEndOfMonth().toString(),
    )

    private fun lineWithBalance(student: String, name: String): String {
        val (_, rate) = quantityRate(name, "200000")
        charge(student, listOf(mapOf("rateId" to rate, "quantity" to 1)), cash("250000"),
            mapOf("confirmOverpayment" to true))
        val record = charge(student, listOf(mapOf("rateId" to rate, "quantity" to 1, "balanceCents" to "50000")),
            cash("150000"), mapOf("confirmSimilar" to true))
        return get("/records/$record").expectStatus(200).jsonText("$.data.lines[0].id")
    }

    private fun quantityRate(name: String, amount: String): Pair<String, String> {
        val subject = post("/subjects", mapOf("name" to name, "kind" to "QUANTITY",
            "confirmed" to true, "commandId" to commandId())).expectStatus(200).jsonText("$.data.entityId")
        val rate = post("/rates", mapOf("subjectId" to subject, "name" to "标准", "unit" to "PIECE",
            "amountCents" to amount, "confirmed" to true, "commandId" to commandId())).expectStatus(200).jsonText("$.data.entityId")
        return subject to rate
    }

    private fun charge(
        student: String,
        lines: List<Map<String, Any?>>,
        channels: List<Map<String, String>>,
        choices: Map<String, Any?> = emptyMap(),
    ): String {
        val input = mapOf("studentId" to student, "lines" to lines, "channels" to channels) + choices
        val preview = post("/charges/preview", input).expectStatus(200).jsonText("$.data.previewToken")
        return post("/charges", input + mapOf("previewToken" to preview, "confirmed" to true, "commandId" to commandId()))
            .expectStatus(200).jsonText("$.data.entityId")
    }

    private fun refundInput(source: String, id: String, amount: String) = mapOf(
        "source" to source, "sourceId" to id, "kind" to "REFUND", "amountCents" to amount,
        "channelId" to "CASH", "refundDate" to world.today.toString(), "reason" to "核实退回原款",
    )

    private fun refund(line: String, amount: String, token: String = world.campusAdminToken): MockHttpServletResponse =
        post("/dispositions/preview", refundInput("LINE", line, amount), token).expectStatus(200)

    @Test
    fun `新生诚意金报名后从原笔抵扣，恢复及实退保持原单归属`() {
        val admissions = "/api/enrollment/admissions"
        val nickname = "诚意金林小满"
        val phone = "13800009537"
        fun admission(name: String): String = world.postJson(admissions, json(
            "commandId" to commandId(), "campusId" to world.campusId.toString(), "stage" to "INTENT",
            "profile" to mapOf("ageYears" to 2, "ageMonths" to 8, "phone" to phone, "nickname" to name),
        ), world.campusAdminToken, world.tenantId).expectStatus(200).jsonText("$.data.admissionId")
        val admissionId = admission(nickname)
        val twinId = admission("诚意金林小禾")
        val candidates = get("/deposit-admissions", mapOf("keyword" to phone)).expectStatus(200)
        assertEquals(setOf(admissionId, twinId), candidates.jsonList("$.data.items[*].id").toSet())
        get("/deposit-admissions", mapOf("keyword" to phone), campus = world.otherCampusId).expectStatus(403)
        val version = world.getJson("$admissions/$admissionId", world.campusAdminToken, world.tenantId)
            .expectStatus(200).jsonText("$.data.version")
        val receipt = mapOf("commandId" to commandId(), "admissionId" to admissionId, "admissionVersion" to version,
            "amountCents" to "200000", "channels" to cash("200000"), "reason" to "新生诚意金", "confirmed" to true)
        val depositId = post("/deposits", receipt).expectStatus(200).jsonText("$.data.entityId")
        assertEquals(depositId, post("/deposits", receipt).expectStatus(200).jsonText("$.data.entityId"))
        assertEquals("UNLINKED", get("/deposits/$depositId").expectStatus(200).jsonText("$.data.applyBlock"))
        val studentId = world.createStudent(nickname, phone)
        val student = studentId.toString()
        world.postJson("$admissions/$admissionId/enroll", json(
            "commandId" to commandId(), "expectedVersion" to version, "origin" to "ADMISSION",
            "existingStudentId" to student,
        ), world.campusAdminToken, world.tenantId).expectStatus(200)
        assertEquals("STUDENT_INELIGIBLE", get("/deposits/$depositId").expectStatus(200).jsonText("$.data.applyBlock"))
        world.assignPrimaryMembership(studentId, world.clazzId, world.today)
        assertEquals(listOf(depositId), get("/students/$student").expectStatus(200).jsonList("$.data.deposits[*].id"))
        assertEquals(depositId, post("/deposits", receipt).expectStatus(200).jsonText("$.data.entityId"))
        val subject = post("/subjects", mapOf(
            "name" to "诚意金抵扣测试", "kind" to "QUANTITY", "collectionTiming" to "ADVANCE",
            "confirmed" to true, "commandId" to commandId(),
        )).expectStatus(200).jsonText("$.data.entityId")
        val rate = post("/rates", mapOf(
            "subjectId" to subject, "name" to "测试标准", "unit" to "PIECE", "amountCents" to "150000",
            "confirmed" to true, "commandId" to commandId(),
        )).expectStatus(200).jsonText("$.data.entityId")
        val charge = mapOf("studentId" to student, "lines" to listOf(mapOf(
            "rateId" to rate, "quantity" to 1, "deposits" to listOf(mapOf("depositId" to depositId, "amountCents" to "150000")),
        )), "channels" to emptyList<Any>())
        val twinStudentId = world.createStudent("诚意金林小禾", phone)
        world.assignPrimaryMembership(twinStudentId, world.clazzId, world.today)
        post("/charges/preview", charge + ("studentId" to twinStudentId.toString())).expectStatus(400)
        val preview = post("/charges/preview", charge).expectStatus(200).jsonText("$.data.previewToken")
        val chargeId = post("/charges", charge + mapOf("previewToken" to preview,
            "commandId" to commandId(), "confirmed" to true)).expectStatus(200).jsonText("$.data.entityId")
        val line = get("/records/$chargeId").expectStatus(200).jsonText("$.data.lines[0].id")
        assertEquals(50000L, get("/deposits/$depositId").expectStatus(200).jsonLong("$.data.remainingCents"))

        fun dispose(input: Map<String, Any?>): String {
            val quote = post("/dispositions/preview", input).expectStatus(200).jsonText("$.data.previewToken")
            return post("/dispositions", input + mapOf("commandId" to commandId(), "previewToken" to quote,
                "confirmed" to true)).expectStatus(200).jsonText("$.data.entityId")
        }
        val restoreId = dispose(mapOf("source" to "LINE", "sourceId" to line, "kind" to "REFUND", "amountCents" to "30000",
            "reason" to "部分恢复", "depositRestores" to listOf(mapOf("depositId" to depositId, "amountCents" to "30000"))))
        assertEquals(80000L, get("/deposits/$depositId").expectStatus(200).jsonLong("$.data.remainingCents"))
        val refundId = dispose(mapOf("source" to "DEPOSIT", "sourceId" to depositId, "kind" to "REFUND", "amountCents" to "80000",
            "reason" to "退原笔余款", "channelId" to "CASH", "refundDate" to world.today.toString()))
        val closed = get("/deposits/$depositId").expectStatus(200)
        assertEquals("ADMISSION", closed.jsonText("$.data.sourceType"))
        assertEquals(admissionId, closed.jsonText("$.data.admission.id"))
        assertEquals(student, closed.jsonText("$.data.admission.linkedStudentId"))
        assertEquals(120000L, closed.jsonLong("$.data.appliedCents"))
        assertEquals(0L, closed.jsonLong("$.data.remainingCents"))
        val depositRecordId = closed.jsonText("$.data.recordId")
        val records = get("/records", mapOf("studentId" to student)).expectStatus(200)
        assertEquals(listOf(depositRecordId, chargeId, restoreId, refundId).sorted(),
            records.jsonList("$.data.items[*].id").map { it.toString() }.sorted())
        assertEquals(200000L, records.jsonLong("$.data.totals.receivedCents"))
        assertEquals(80000L, records.jsonLong("$.data.totals.refundedCents"))
        val originalRecords = get("/records", mapOf("admissionId" to admissionId)).expectStatus(200)
        assertEquals(listOf(depositRecordId, refundId).sorted(),
            originalRecords.jsonList("$.data.items[*].id").map { it.toString() }.sorted())
        assertEquals(200000L, originalRecords.jsonLong("$.data.totals.receivedCents"))
        assertEquals(80000L, originalRecords.jsonLong("$.data.totals.refundedCents"))
        assertEquals(0L, get("/deposits", mapOf("admissionId" to twinId)).expectStatus(200).jsonLong("$.data.remainingTotalCents"))
    }

    private fun assertRefundSplit(response: MockHttpServletResponse, restore: Long, external: Long) {
        assertEquals(restore, response.jsonLong("$.data.restoreBalanceCents"))
        assertEquals(external, response.jsonLong("$.data.externalRefundCents"))
    }

    private fun commitRefund(
        line: String, amount: String, preview: MockHttpServletResponse, command: String = commandId(),
        token: String = world.campusAdminToken,
    ): MockHttpServletResponse = post(
        "/dispositions",
        refundInput("LINE", line, amount) + mapOf(
            "previewToken" to preview.jsonText("$.data.previewToken"), "confirmed" to true, "commandId" to command,
        ),
        token,
    )

    private fun listCampuses(): MockHttpServletResponse =
        world.getJson("/api/billing/campuses", world.campusAdminToken, world.tenantId)

    private fun get(
        path: String,
        params: Map<String, String> = emptyMap(),
        token: String = world.campusAdminToken,
        campus: Long = world.campusId,
    ): MockHttpServletResponse =
        world.getJson("/api/billing/campuses/$campus$path", token, world.tenantId, params)

    private fun post(
        path: String, body: Map<String, Any?>, token: String = world.campusAdminToken,
    ): MockHttpServletResponse =
        world.postJson("/api/billing/campuses/${world.campusId}$path", json(body), token, world.tenantId)

    private fun cash(amount: String) = listOf(mapOf("channelId" to "CASH", "amountCents" to amount))

    private fun commandId() = UUID.randomUUID().toString()
}
