package com.kmpc.kmp3.support

import com.jayway.jsonpath.JsonPath
import com.kmpc.platform.persistence.tenant.TenantContext
import com.kmpc.platform.testing.MySqlTestSupport
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.springframework.http.MediaType
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post

/**
 * 考勤 D2 的「真实世界」夹具：用**纯 HTTP** 把一条完整的租户链路搭出来，供 HTTP 级 IT 与浏览器
 * 联调种子共用。
 *
 * ## 为什么不用 SQL 造数据（除了两处刻意例外）
 *
 * 这条命中链路的价值就在于**端到端真的跑一遍**：入驻 → 校区 → 学期 → 班级 → 学生 → 学籍 →
 * 员工 → 账号关联 → 角色授予。任何一步用 SQL 直插，都会跳过"该步的写模型到底接没接线"，
 * 而这恰恰是 D2 之前最可能漏的东西（`X-Tenant-Id` 校验、`@PreAuthorize`、租户分表、序号发号）。
 *
 * 只有两处落到 SQL，且都**不是**被测的考勤写模型：
 * 1. `p_platform_operator`：生产里没有授予接口（只有运维 SQL），冒烟用例已确立该范式；
 * 2. 等待入驻订阅方（总部/管理员/租户激活）：必须等**发件箱异步投递**真的完成，不能用 SQL 伪造。
 *
 * ## 与 `EndToEndSmokeIT` 的关系
 *
 * 冒烟用例验证的是"整条旅程能走通"，本夹具复用它的每一处口径（编号算式、等待超时、清理顺序），
 * 但把它抽成可复用的对象，让两个用例类（IT + 种子）不必各自再写 400 行。
 * **口径变更时请同时改 `EndToEndSmokeIT`**，否则两处会对同一接口给出不同断言。
 */
class AttendanceHttpWorld(
    private val mockMvc: MockMvc,
    private val dataSource: DataSource,
    private val physicalTenantDataSource: DataSource? = null,
    private val dispatchBeforeOnboardingProbe: () -> Unit = {},
) {

    /** 租户 id（入驻时由测试专属计数器发放，落在 9100001~9199999）。 */
    var tenantId: Long = 0
        private set

    /** 请求里的 `campusId`：校区管理员员工所属单位，也是考勤对象授权的锚点。 */
    var campusId: Long = 0
        private set

    /** 第二个校区：用来验证"跨校区必须被拒"（没有员工挂在这里）。 */
    var otherCampusId: Long = 0
        private set

    var campusName: String = ""
        private set
    var clazzId: Long = 0
        private set
    var termId: Long = 0
        private set

    /** 校区管理员员工 id（考勤写操作的 actor）。 */
    var campusAdminEmployeeId: Long = 0
        private set

    /** 有员工关系、但没有任何角色的账号令牌：用来验证"进得来租户但没有权限码 ⇒ 403"。 */
    lateinit var noPermissionToken: String
        private set

    /** 入驻创建者（平台管理员 + 该租户 tenant-admin）令牌：用来建组织/员工/学籍等前置数据。 */
    lateinit var operatorToken: String
        private set

    /** 校区管理员令牌：`employee.unitId == campusId`，满足考勤对象授权，权限来自 tenant-admin。 */
    lateinit var campusAdminToken: String
        private set

    val studentIds = mutableListOf<Long>()

    /** 业务时钟口径的"校区当地今天"（与 `CampusBusinessClock` 一样取 Asia/Shanghai）。 */
    lateinit var today: LocalDate
        private set

    lateinit var termStart: LocalDate
        private set

    /** 最近一个**过去的工作日**（应考勤日）：用于补录（SUPPLEMENT）。 */
    lateinit var pastAttendanceDay: LocalDate
        private set

    private val createdTenantIds = mutableListOf<Long>()
    private val createdCaseIds = mutableListOf<Long>()
    private val createdPhones = mutableListOf<String>()

    // ── 世界构造 ───────────────────────────────────────────────────────────

    /**
     * 搭出完整世界。步骤与生产上线顺序一致，任何一步失败都直接抛断言错误（附带响应体）。
     *
     * 参数允许种子复用同一套代码但仍使用固定名称/手机号（见 `AttendanceDemoSeed`）。
     */
    fun provision(
        tenantName: String,
        campusName: String,
        otherCampusName: String,
        clazzDisplayName: String,
        studentNames: List<String> = listOf("王小明", "李思远", "张可欣", "陈子墨"),
        operatorPhone: String = nextPhone(),
        campusAdminPhone: String = nextPhone(),
        noPermissionPhone: String = nextPhone(),
        termFrom: LocalDate? = null,
        termTo: LocalDate? = null,
        password: String = TEST_PASSWORD,
        prepareAttendanceDay: Boolean = true,
    ): AttendanceHttpWorld {
        // 默认参数在函数体之前求值，而 today 依赖运行期业务时钟 ⇒ 学期区间必须在体内算
        this.today = LocalDate.now(ZoneId.of("Asia/Shanghai"))
        this.pastAttendanceDay = previousWeekday(today)
        this.campusName = campusName
        this.termStart = termFrom ?: today.minusDays(70)
        val termEnd = termTo ?: today.plusDays(70)

        // ① 一个真实注册的账号 → SQL 授平台管理员 → 由它开租户（"谁开的租户谁就是第一个管理员"）
        val operatorAccountId = register(operatorPhone, password)
        grantPlatformOperator(operatorAccountId)
        operatorToken = login(operatorPhone, password)

        // ② 入驻：返回分表克隆清单；总部/管理员/激活状态由发件箱异步补完，必须等
        val onboarded = onboard(tenantName, operatorToken)
        tenantId = onboarded.tenantId
        awaitHeadquarters(tenantId)
        awaitAdminEmployee(tenantId)
        awaitTenantActive(tenantId)

        // ③ 校区（stage 必填：它决定班级可用年级域）；第二个校区没有员工挂在上面
        campusId = createCampus(campusName)
        otherCampusId = createCampus(otherCampusName)

        // ④ 学期 + 班级：学期区间刻意跨过今天，保证"过去补录 / 今天签到 / 本月逐日"都落在学籍区间内
        termId = createTerm(termStart, termEnd, "${termStart.year} 学年演示学期")
        clazzId = createClazz(campusId, termId, clazzDisplayName, startGradeLevel = "K2")

        // ⑤ 学生 + 主班学籍（有效起始日早于今天，覆盖过去补录日）
        studentNames.forEach { name ->
            val studentId = createStudent(name, guardianPhone = nextPhone())
            assignPrimaryMembership(studentId, clazzId, validFrom = termStart.plusDays(1))
            studentIds += studentId
        }
        assertEquals(studentNames.size, studentIds.size)

        // ⑥ 校区管理员：真实员工（unitId=campusId）+ 关联一个我们掌握口令的账号 + 授 tenant-admin
        val campusAdminAccountId = register(campusAdminPhone, password)
        campusAdminEmployeeId = createEmployee("校区管理员", campusAdminPhone, campusId)
        linkEmployeeAccount(campusAdminEmployeeId, campusAdminAccountId)
        grantRole(campusAdminEmployeeId, TENANT_ADMIN_ROLE_CODE)
        // 工作空间清单是登录时给的 ⇒ 关联后重新登录（权限码本身每请求现算，不依赖令牌）
        campusAdminToken = login(campusAdminPhone, password)

        // ⑦ 无角色对照账号：有员工关系 ⇒ 进得来租户；没有角色 ⇒ 一个权限码都没有
        val noPermissionAccountId = register(noPermissionPhone, password)
        val noPermissionEmployeeId = createEmployee("无角色教师", noPermissionPhone, campusId)
        linkEmployeeAccount(noPermissionEmployeeId, noPermissionAccountId)
        noPermissionToken = login(noPermissionPhone, password)

        // ⑧ 校历：周末默认非应考勤日；浏览器验收要求"当地今天能签到"，因此把今天覆盖成工作日
        if (prepareAttendanceDay) ensureAttendanceDay(campusId, today)

        return this
    }

    // ── 考勤 D2 端点（返回原始响应，断言留给用例）────────────────────────────

    /** `GET /api/attendance/clazzes/{clazzId}/daily-roster`。 */
    fun roster(
        date: LocalDate = today,
        token: String? = campusAdminToken,
        campus: Long = campusId,
        clazz: Long = clazzId,
    ): MockHttpServletResponse = getJson(
        "/api/attendance/clazzes/$clazz/daily-roster",
        token,
        tenantId,
        params = mapOf("campusId" to campus.toString(), "date" to date.toString()),
    )

    /** 单条变更请求体（不含 `campusId`：批量用例里它是外层字段）。 */
    fun changeBody(
        studentId: Long,
        action: String,
        expectedVersion: Long? = null,
        remark: String? = null,
        reason: String? = null,
        commandId: UUID = UUID.randomUUID(),
    ): MutableMap<String, Any?> = mutableMapOf(
        "studentId" to studentId,
        "action" to action,
        "expectedVersion" to expectedVersion,
        "remark" to remark,
        "reason" to reason,
        "commandId" to commandId.toString(),
    )

    /** `POST /api/attendance/clazzes/{clazzId}/days/{date}/recognitions/change`。 */
    fun change(
        studentId: Long,
        action: String,
        expectedVersion: Long? = null,
        remark: String? = null,
        reason: String? = null,
        commandId: UUID = UUID.randomUUID(),
        date: LocalDate = today,
        token: String? = campusAdminToken,
        campus: Long = campusId,
    ): MockHttpServletResponse {
        val body = linkedMapOf<String, Any?>("campusId" to campus)
        body.putAll(changeBody(studentId, action, expectedVersion, remark, reason, commandId))
        return postJson(
            "/api/attendance/clazzes/$clazzId/days/$date/recognitions/change",
            json(body),
            token,
            tenantId,
        )
    }

    /** `POST .../recognitions/batch-change`。 */
    fun batchChange(
        items: List<Map<String, Any?>>,
        token: String? = campusAdminToken,
        campus: Long = campusId,
        date: LocalDate = today,
    ): MockHttpServletResponse = postJson(
        "/api/attendance/clazzes/$clazzId/days/$date/recognitions/batch-change",
        json(mapOf("campusId" to campus, "items" to items)),
        token,
        tenantId,
    )

    /** `GET /api/attendance/students/{studentId}/months/{month}`。 */
    fun studentMonth(
        studentId: Long,
        month: java.time.YearMonth,
        archiveVersion: Long? = null,
        clazz: Long? = null,
        token: String? = campusAdminToken,
        campus: Long = campusId,
    ): MockHttpServletResponse {
        val params = linkedMapOf("campusId" to campus.toString())
        if (clazz != null) params["clazzId"] = clazz.toString()
        if (archiveVersion != null) params["archiveVersion"] = archiveVersion.toString()
        return getJson(
            "/api/attendance/students/$studentId/months/$month",
            token,
            tenantId,
            params = params,
        )
    }

    /** `GET /api/attendance/students/{studentId}/attendance-history`。 */
    fun history(
        studentId: Long,
        from: LocalDate,
        to: LocalDate,
        page: Int = 1,
        size: Int = 20,
        clazz: Long? = null,
        token: String? = campusAdminToken,
        campus: Long = campusId,
    ): MockHttpServletResponse {
        val params = linkedMapOf(
            "campusId" to campus.toString(),
            "fromDate" to from.toString(),
            "toDate" to to.toString(),
            "page" to page.toString(),
            "size" to size.toString(),
        )
        if (clazz != null) params["clazzId"] = clazz.toString()
        return getJson("/api/attendance/students/$studentId/attendance-history", token, tenantId, params = params)
    }

    // ── 组织 / 学籍 / 员工（前置数据的真实写入）────────────────────────────────

    fun createCampus(name: String): Long =
        postJson(
            "/api/org/nodes/campuses",
            json("name" to name, "stage" to "KINDERGARTEN"),
            operatorToken,
            tenantId,
        ).expectStatus(200).jsonText("$.data.aggregateId").toLong()

    fun createTerm(from: LocalDate, to: LocalDate, name: String): Long =
        postJson(
            "/api/org/academic-terms",
            json(
                "commandId" to UUID.randomUUID().toString(),
                "campusId" to null,
                "termType" to "PROMOTION",
                "name" to name,
                "fromDate" to from.toString(),
                "toDate" to to.toString(),
                "year" to from.year,
                "schemeVersion" to 1,
            ),
            operatorToken,
            tenantId,
        ).expectStatus(200).jsonText("$.data.aggregateId").toLong()

    fun createClazz(campus: Long, startTermId: Long, name: String, startGradeLevel: String = "K2"): Long =
        postJson(
            "/api/org/clazzes",
            json(
                "commandId" to UUID.randomUUID().toString(),
                "campusId" to campus,
                "clazzType" to "PROMOTION",
                "name" to name,
                "startGradeLevel" to startGradeLevel,
                "startTermId" to startTermId,
            ),
            operatorToken,
            tenantId,
        ).expectStatus(200).jsonText("$.data.aggregateId").toLong()

    /** 建学生（家长联系电话走保留号段 1399999xxxx）。 */
    fun createStudent(name: String, guardianPhone: String, gender: String = "MALE"): Long =
        postJson(
            "/api/enrollment/students",
            json(
                "name" to name,
                "gender" to gender,
                "guardians" to listOf(mapOf("name" to "$name 家长", "phone" to guardianPhone, "relation" to "父亲")),
                "commandId" to UUID.randomUUID().toString(),
            ),
            operatorToken,
            tenantId,
        ).expectStatus(200).jsonText("$.data.studentId").toLong()

    fun assignPrimaryMembership(studentId: Long, clazzId: Long, validFrom: LocalDate): Long =
        postJson(
            "/api/enrollment/clazz-memberships",
            json(
                "studentId" to studentId,
                "clazzId" to clazzId,
                "membershipType" to "PRIMARY",
                "validFrom" to validFrom.toString(),
                "commandId" to UUID.randomUUID().toString(),
            ),
            operatorToken,
            tenantId,
        ).expectStatus(200).jsonText("$.data.membershipId").toLong()

    fun createEmployee(name: String, phone: String, unitId: Long, roleCodes: List<String> = emptyList()): Long =
        postJson(
            "/api/staffing/employees",
            json("name" to name, "phone" to phone, "unitId" to unitId, "roleCodes" to roleCodes),
            operatorToken,
            tenantId,
        ).expectStatus(200).jsonText("$.data.aggregateId").toLong()

    fun linkEmployeeAccount(employeeId: Long, accountId: Long) {
        postJson(
            "/api/staffing/employees/$employeeId/account-link",
            json("accountId" to accountId),
            operatorToken,
            tenantId,
        ).expectStatus(200)
    }

    fun grantRole(employeeId: Long, roleCode: String) {
        postJson(
            "/api/staffing/employees/$employeeId/roles/grant",
            json("roleCodes" to listOf(roleCode)),
            operatorToken,
            tenantId,
        ).expectStatus(200)
    }

    /** 通过新版校区日历预览与确认接口批量设置指定日期类型（使用员工令牌，自动处理历史日期确认）。 */
    fun setCampusCalendarDays(
        campus: Long,
        dates: List<LocalDate>,
        type: String,
        remark: String,
        reason: String = "测试校历准备",
    ) {
        if (dates.isEmpty()) return
        val preview = postJson(
            "/api/org/calendar/campuses/$campus/changes/preview",
            json(
                "action" to "SET",
                "selection" to mapOf("dates" to dates.map(LocalDate::toString)),
                "definition" to mapOf("type" to type, "remark" to remark),
            ),
            campusAdminToken,
            tenantId,
        ).expectStatus(200)
        val previewToken = preview.jsonText("$.data.previewToken")
        val historyRequired = preview.jsonBoolean("$.data.historyConfirmationRequired")
        postJson(
            "/api/org/calendar/campuses/$campus/changes/confirm",
            json(
                "previewToken" to previewToken,
                "overwriteConfirmed" to true,
                "historyConfirmed" to historyRequired,
                "operationReason" to if (historyRequired) reason else null,
            ),
            campusAdminToken,
            tenantId,
        ).expectStatus(200)
    }

    /**
     * 让 [date] 成为**应考勤日**。
     *
     * 校历的合成口径是「校区定义 > 国家已发布 > 自然日」：工作日默认需考勤，
     * 而周六/周日默认休息日。因此只有落在周末的日期才需要设置 `DESIGNATED_NORMAL_DAY`。
     */
    fun ensureAttendanceDay(campus: Long, date: LocalDate) {
        val weekday = date.dayOfWeek != DayOfWeek.SATURDAY && date.dayOfWeek != DayOfWeek.SUNDAY
        if (weekday) return
        setCampusCalendarDays(
            campus = campus,
            dates = listOf(date),
            type = "DESIGNATED_NORMAL_DAY",
            remark = "考勤演示：周末设为工作日",
        )
    }

    // ── 账号 / 入驻 ────────────────────────────────────────────────────────

    fun register(phone: String, password: String = TEST_PASSWORD): Long {
        val response = postJson(
            "/api/auth/register",
            json("phone" to phone, "verificationCode" to UNIVERSAL_CODE, "password" to password),
        )
        assertEquals(200, response.status, "注册 $phone 应成功，响应：${response.contentAsString}")
        val accountId = response.jsonText("$.data.accountId").toLong()
        createdPhones += phone
        return accountId
    }

    fun login(phone: String, password: String = TEST_PASSWORD): String {
        val response = postJson("/api/auth/login", json("phone" to phone, "password" to password))
        assertEquals(200, response.status, "登录 $phone 应成功，响应：${response.contentAsString}")
        return response.jsonText("$.data.accessToken")
    }

    /**
     * 授予平台管理员（`p_platform_operator` 插一行）。
     *
     * 生产没有这条写入路径（只有运维 SQL）：能授平台管理员的身份本身比平台管理员更强，且不存在。
     * 这是冒烟用例已确立的口径，本夹具沿用；只对 1399999 保留号段的测试账号使用。
     */
    fun grantPlatformOperator(accountId: Long, roleCode: String = PLATFORM_ADMIN_ROLE_CODE) {
        val now = System.currentTimeMillis()
        MySqlTestSupport.execute(
            dataSource,
            "INSERT INTO p_platform_operator " +
                "(id, account_id, role_code, enabled, granted_at, granted_by_account_id, remark, " +
                " opt_created_at, opt_modified_at, opt_version, opt_deleted) " +
                "VALUES ($accountId, $accountId, '$roleCode', b'1', UTC_TIMESTAMP(), NULL, '考勤 D2 HTTP 夹具', " +
                " $now, $now, 0, 0)",
        )
    }

    data class Onboarded(val tenantId: Long, val caseId: Long)

    /** 入驻一个租户（201），断言分表确实克隆出来了。 */
    fun onboard(name: String, accessToken: String): Onboarded {
        val started = postJson("/api/onboarding", json("name" to name), accessToken).expectStatus(201)
        val tenantId = started.jsonText("$.data.tenantId").toLong()
        val caseId = started.jsonText("$.data.caseId").toLong()
        createdTenantIds += tenantId
        createdCaseIds += caseId
        val createdTables = started.jsonList("$.data.createdTables").map { it.toString() }
        assertTrue(createdTables.isNotEmpty(), "入驻应克隆出该租户的分表，实际：$createdTables")
        assertEquals(
            listOf("ADMIN_STAFF", "DEFAULT_DIVISION", "IDENTITY_LINK", "SCHEMA_READY"),
            started.jsonList("$.data.requiredSteps").map { it.toString() }.sorted(),
            "必需步骤默认集合 = 有真实生产者的四步",
        )
        return Onboarded(tenantId, caseId)
    }

    // ── 等待发件箱闭环 ─────────────────────────────────────────────────────

    /** 等租户被自动激活（必需步骤收齐后由 platform-tenant 推进）。 */
    fun awaitTenantActive(tenantId: Long) = await("租户 $tenantId 激活") {
        MySqlTestSupport.queryStrings(dataSource, "SELECT status FROM p_tenant WHERE id = '$tenantId'")
            .firstOrNull()
            ?.takeIf { it == "ACTIVE" }
    }

    /** 等 `org-structure` 消费 `TenantRegisteredEvt` 建好总部，并钉住"总部是 1 号单位"的编号算式。 */
    fun awaitHeadquarters(tenantId: Long): Long = assertNotNull(
        await("租户 $tenantId 的总部") {
            readTenantRows(tenantId, "t_org_node", "org_node_type = 'HQ'").firstOrNull()
        },
    ).let { headquartersId ->
        assertEquals(
            tenantId * UNIT_SEQUENCE_BASE + 1,
            headquartersId.toLong(),
            "总部 id 必须是「租户 id($tenantId) × 100000 + 单位序号 00001」",
        )
        headquartersId.toLong()
    }

    /** 等 `staffing` 消费 `TenantRegisteredEvt` 建好租户管理员员工。 */
    fun awaitAdminEmployee(tenantId: Long): Long = assertNotNull(
        await("租户 $tenantId 的管理员员工") {
            readTenantRows(tenantId, "t_employee", "employee_name = 'admin'").firstOrNull()
        },
    ).toLong()

    private fun readTenantRows(tenantId: Long, table: String, predicate: String): List<String> {
        val physical = physicalTenantDataSource
            ?: return MySqlTestSupport.queryStrings(dataSource, "SELECT id FROM ${table}_$tenantId WHERE $predicate LIMIT 1")
        return TenantContext.runWith(tenantId) {
            MySqlTestSupport.queryStrings(physical, "SELECT id FROM $table WHERE $predicate LIMIT 1")
        }
    }

    private fun await(what: String, probe: () -> String?): String? {
        val deadline = System.nanoTime() + 20_000_000_000L
        while (System.nanoTime() < deadline) {
            dispatchBeforeOnboardingProbe()
            probe()?.let { return it }
            Thread.sleep(100)
        }
        throw AssertionError(
            "等待 20 秒仍未见到$what：请检查 kmpc.outbox.dispatch.enabled、TenantRegisteredEvt 的订阅方是否落库成功。",
        )
    }

    // ── HTTP 原语 ─────────────────────────────────────────────────────────

    fun postJson(
        path: String,
        body: String,
        accessToken: String? = null,
        asTenant: Long? = null,
        params: Map<String, String> = emptyMap(),
    ): MockHttpServletResponse = perform(post(path), body, accessToken, asTenant, params)

    fun getJson(
        path: String,
        accessToken: String? = null,
        asTenant: Long? = null,
        params: Map<String, String> = emptyMap(),
    ): MockHttpServletResponse = perform(get(path), null, accessToken, asTenant, params)

    private fun perform(
        request: MockHttpServletRequestBuilder,
        body: String?,
        accessToken: String?,
        asTenant: Long?,
        params: Map<String, String>,
    ): MockHttpServletResponse {
        request.contentType(MediaType.APPLICATION_JSON)
        params.forEach { (name, value) -> request.param(name, value) }
        if (body != null) request.content(body)
        if (accessToken != null) request.header("Authorization", "Bearer $accessToken")
        if (asTenant != null) request.header("X-Tenant-Id", asTenant)
        return mockMvc.perform(request).andReturn().response
    }

    // ── 清理 ───────────────────────────────────────────────────────────────

    /**
     * 清掉本夹具造出的全部现场。
     *
     * 顺序不能变：**先删分表**（否则发件箱投递器每 200ms 去读不存在的分表会刷 ERROR）→
     * 平台行 → 账号 → 序号计数器（只能按租户收窄，**绝不能按前缀整体删**，见 `deleteOrgSequences` 的 KDoc）。
     */
    fun cleanup() {
        TenantContext.clear()
        cleanupTenants(createdTenantIds)
        cleanupCases(createdCaseIds)
        cleanupAccounts(createdPhones)
        cleanupSequences(createdTenantIds)
        createdTenantIds.clear()
        createdCaseIds.clear()
        createdPhones.clear()
    }

    fun cleanupTenants(tenantIds: Collection<Long>) {
        if (tenantIds.isEmpty()) return
        val suffixes = tenantIds.joinToString(" OR ") { "table_name LIKE '%\\_$it'" }
        val tables = MySqlTestSupport.queryStrings(
            dataSource,
            "SELECT table_name FROM information_schema.tables WHERE table_schema = DATABASE() AND ($suffixes)",
        )
        MySqlTestSupport.dropTables(dataSource, tables)
        tenantIds.forEach { tenantId ->
            MySqlTestSupport.execute(dataSource, "DELETE FROM p_tenant WHERE id = '$tenantId'")
            MySqlTestSupport.execute(dataSource, "DELETE FROM p_outbox_event WHERE aggregate_id = '$tenantId'")
            MySqlTestSupport.execute(dataSource, "DELETE FROM p_employee_account_link WHERE tenant_id = '$tenantId'")
            MySqlTestSupport.execute(dataSource, "DELETE FROM p_outbox_tenant_hint WHERE tenant_id = '$tenantId'")
        }
    }

    fun cleanupCases(caseIds: Collection<Long>) {
        caseIds.forEach { caseId ->
            MySqlTestSupport.execute(dataSource, "DELETE FROM p_onboarding_case WHERE id = '$caseId'")
            MySqlTestSupport.execute(dataSource, "DELETE FROM p_outbox_event WHERE aggregate_id = '$caseId'")
        }
    }

    fun cleanupAccounts(phones: Collection<String>) {
        // 平台授权必须先于账号删：它的删除范围是"按手机号查账号 id"，账号没了就查不到。
        phones.forEach { phone ->
            MySqlTestSupport.execute(
                dataSource,
                "DELETE FROM p_platform_operator WHERE account_id IN " +
                    "(SELECT id FROM p_account WHERE phone = '$phone')",
            )
        }
        phones.forEach { phone ->
            MySqlTestSupport.execute(dataSource, "DELETE FROM p_account WHERE phone = '$phone'")
        }
    }

    fun cleanupSequences(tenantIds: Collection<Long>) {
        MySqlTestSupport.deleteOrgSequences(dataSource, tenantIds)
        MySqlTestSupport.deleteStaffingSequences(dataSource, tenantIds)
        MySqlTestSupport.deleteEnrollmentSequences(dataSource, tenantIds)
    }

    // ── 小工具 ─────────────────────────────────────────────────────────────

    private fun previousWeekday(date: LocalDate): LocalDate {
        var candidate = date.minusDays(1)
        while (candidate.dayOfWeek == DayOfWeek.SATURDAY || candidate.dayOfWeek == DayOfWeek.SUNDAY) {
            candidate = candidate.minusDays(1)
        }
        return candidate
    }

    companion object {
        const val TEST_PASSWORD = "kmp3-it-pass-000"
        const val UNIVERSAL_CODE = "000000"
        const val TENANT_ADMIN_ROLE_CODE = "tenant-admin"
        const val PLATFORM_ADMIN_ROLE_CODE = "platform-admin"
        const val UNIT_SEQUENCE_BASE = 100_000L

        /** 保留号段内的手机号：1399999 + 4 位序号。起点取纳秒余数，避免与其他用例撞号。 */
        private val phoneCounter = AtomicInteger(
            (System.nanoTime() % 4_000).toInt().let { if (it < 0) it + 4_000 else it },
        )

        fun nextPhone(): String = "1399999%04d".format(phoneCounter.incrementAndGet() % 10_000)
    }
}

// ── JSON 构造与读取小工具（不做序列化框架，避免测试夹具依赖 ObjectMapper 配置）────────

internal fun json(fields: Map<String, Any?>): String =
    fields.entries.joinToString(prefix = "{", postfix = "}") { (key, value) ->
        "\"$key\":${jsonValue(value)}"
    }

internal fun json(vararg fields: Pair<String, Any?>): String = json(linkedMapOf(*fields))

private fun jsonValue(value: Any?): String = when (value) {
    null -> "null"
    is String -> "\"${value.replace("\\", "\\\\").replace("\"", "\\\"")}\""
    is Boolean -> value.toString()
    is Int, is Long, is Short, is Byte -> value.toString()
    is Double, is Float -> value.toString()
    is java.math.BigDecimal -> value.toString()
    is Enum<*> -> "\"${value.name}\""
    is Map<*, *> -> json(value.entries.associate { it.key.toString() to it.value })
    is Collection<*> -> value.joinToString(prefix = "[", postfix = "]") { jsonValue(it) }
    is Array<*> -> value.joinToString(prefix = "[", postfix = "]") { jsonValue(it) }
    else -> "\"$value\""
}

/** 断言 HTTP 状态并返回自身，便于链式读取。 */
fun MockHttpServletResponse.expectStatus(expected: Int): MockHttpServletResponse {
    assertEquals(expected, status, "期望 HTTP $expected，实际 $status，响应：$contentAsString")
    return this
}

/** 读 JSON 标量的字符串形式（平台把 Long/version 序列化成字符串，这里统一转文本）。 */
fun MockHttpServletResponse.jsonText(path: String): String {
    val value = JsonPath.read<Any?>(contentAsString, path)
        ?: throw AssertionError("JSON 路径 $path 为空，响应：$contentAsString")
    return value.toString()
}

fun MockHttpServletResponse.jsonInt(path: String): Int = when (val value = JsonPath.read<Any?>(contentAsString, path)) {
    is Number -> value.toInt()
    is String -> value.toInt()
    else -> throw AssertionError("JSON 路径 $path 不是整数，实际：$value，响应：$contentAsString")
}

fun MockHttpServletResponse.jsonLong(path: String): Long = when (val value = JsonPath.read<Any?>(contentAsString, path)) {
    is Number -> value.toLong()
    is String -> value.toLong()
    else -> throw AssertionError("JSON 路径 $path 不是整数，实际：$value，响应：$contentAsString")
}

fun MockHttpServletResponse.jsonBoolean(path: String): Boolean = when (val value = JsonPath.read<Any?>(contentAsString, path)) {
    is Boolean -> value
    is String -> value.toBoolean()
    is Number -> value.toInt() != 0
    else -> throw AssertionError("JSON 路径 $path 不是布尔，实际：$value，响应：$contentAsString")
}

fun MockHttpServletResponse.jsonList(path: String): List<Any?> = JsonPath.read(contentAsString, path)
