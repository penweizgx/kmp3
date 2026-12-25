package com.kmpc.kmp3

import com.jayway.jsonpath.JsonPath
import com.kmpc.platform.persistence.tenant.TenantContext
import com.kmpc.platform.testing.MySqlTestSupport
import com.kmpc.platform.testing.TestTables
import java.time.LocalDate
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.http.MediaType
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post

/**
 * 组合根端到端冒烟（无测试替身）：从真实注册、入驻激活、进租户鉴权到分表隔离的完整旅程。
 * 链路步骤、反向断言与顺序约束见 `docs/backend/design-notes/platform-and-app.md` §4.5 与 ADR-0008。
 */
@SpringBootTest
@AutoConfigureMockMvc
class EndToEndSmokeIT {

    @Autowired
    lateinit var mockMvc: MockMvc

    @Autowired
    lateinit var dataSource: DataSource

    @Autowired
    lateinit var defineRoleHandler: com.kmpc.identityaccess.application.role.DefineRoleHandler

    /** 现场清理用：用例创建过的租户 id（用于删分表与平台表行）。 */
    private val createdTenantIds = mutableListOf<Long>()

    /** 现场清理用：用例创建过的入驻案 id。 */
    private val createdCaseIds = mutableListOf<Long>()

    /** 现场清理用：用例注册过的手机号。 */
    private val createdPhones = mutableListOf<String>()

    @Test
    fun `端到端冒烟：注册入驻自举管理员到分表隔离`() {
        // ── 0. 运营账号：真实注册 + 真实登录（还没有任何租户） ─────────────────
        val operatorPhone = nextPhone()
        val operatorAccountId = registerViaApi(operatorPhone)
        // 员工手机号（v3 起是**必填**项，且租户内唯一）：取保留号段内的独立号码。
        // 员工手机号是"人事联系事实"，与账号的登录名各管各——因此这里刻意**不复用**
        // operatorPhone（复用会让"按手机号代建账号"绑到运营账号上，那是另一个语义）。
        val teacherAPhone = nextPhone()
        val operatorToken = loginAccessToken(operatorPhone)

        val beforeOnboarding = getJson("/api/identity/me", operatorToken).expect(200)
        assertEquals(
            emptyList(),
            beforeOnboarding.readLongList("$.data.workspaces[*].tenantId"),
            "刚注册的账号还没有员工关系，工作空间必须是空的——'账号能进所有租户'是必须避免的错误",
        )
        assertEquals(
            false,
            beforeOnboarding.readBoolean("$.data.platformAdmin"),
            "平台身份只能在平台授权表里有生效行时成立；注册本身不产生任何平台身份",
        )

        // ── 0b. 平台权限码：入驻链路不再"任何登录用户都能开租户"（M5 的回归守卫）──
        // 本轮之前这四个端点**一个 @PreAuthorize 都没有**：任何已登录账号都能开租户，
        // 并借"创建者即该租户管理员"把自己变成那个新租户的管理员（消耗租户编号 + 克隆 11 张分表）。
        // 现在它们挂平台层码（平台管理员在**不带** X-Tenant-Id 的请求上拿到平台层全集）。
        assertEquals(
            403,
            postJson("/api/onboarding", """{"name":"越权尝试机构"}""", operatorToken).status,
            "没有平台身份的账号不得开租户——M5 那个缺口不允许再回来",
        )

        // 授权走**运维 SQL**（生产只有这一条路，见 docs/RUNBOOK.md）：没有比平台管理员更高的身份
        // 可以给"授予平台管理员"这一步把关，因此不提供 API（见 PlatformOperatorRepository 的 KDoc）。
        grantPlatformOperator(operatorAccountId)
        val afterGrant = getJson("/api/identity/me", operatorToken).expect(200)
        assertEquals(
            true,
            afterGrant.readBoolean("$.data.platformAdmin"),
            "授权后**同一张令牌**立刻有平台身份：平台身份每请求现读 p_platform_operator，不进令牌",
        )

        // ── 1. 入驻租户 A：克隆分表（创建者 = 上面那个真实账号，来自令牌） ────────
        // 请求体里**故意**塞一个自称的创建者：它必须被忽略（创建者只能来自令牌）。
        // 这条断言是"替别人开租户"这个越权面的回归守卫——把别人的账号变成新租户的管理员
        // 是一次实打实的授权，绝不能由客户端指定。
        val tenantA = onboard("端到端冒烟机构A", operatorToken, spoofedCreator = 999999999999999999L)
        assertTrue(
            MySqlTestSupport.count(
                dataSource,
                "information_schema.tables",
                "table_schema = DATABASE() AND table_name = 't_org_node_$tenantA'",
            ) == 1L,
            "入驻应克隆出该租户的组织结构分表 t_org_node_$tenantA",
        )

        // ── 2. 等发件箱投递：org 建总部、staffing 建 admin 员工并关联创建者 ────
        val headquartersA = awaitHeadquarters(tenantA)
        val adminEmployeeA = awaitAdminEmployee(tenantA)

        // ── 2b. 收齐即自动激活：不需要任何人调用激活端点 ────────────────────────
        awaitTenantActive(tenantA)
        val progressA = getJson("/api/onboarding/${caseIds.getValue(tenantA)}", operatorToken).expect(200)
        assertEquals("ACTIVE", progressA.read("$.data.tenantStatus"))
        assertEquals(
            listOf("ADMIN_STAFF", "DEFAULT_DIVISION", "IDENTITY_LINK", "SCHEMA_READY"),
            progressA.readList("$.data.reports[*].step").sorted(),
            "四个必需步骤都必须有成功回报，租户才会被激活（缺一步就停在 ONBOARDING）",
        )
        assertEquals(emptyList(), progressA.readList("$.data.pendingSteps"))
        assertEquals(emptyList(), progressA.readList("$.data.failedSteps"))
        // 管理员是**1 号员工**：员工 id = 租户 id × 100000 + 员工序号（00001 固定给管理员）。
        // 旧断言写的是字符串拼接 `"${tenantA}00001"`，类型归一后编号是算术，因此换成同一事实的算式。
        assertEquals(
            tenantA * UNIT_SEQUENCE_BASE + 1,
            adminEmployeeA,
            "租户管理员必须是**1 号员工**（id = 租户 id($tenantA) × 100000 + 00001；" +
                "入驻期间租户还不是 ACTIVE，没人能先建员工）",
        )
        assertEquals(
            "admin",
            MySqlTestSupport.queryStrings(
                dataSource,
                "SELECT employee_name FROM t_employee_$tenantA WHERE id = '$adminEmployeeA'",
            ).single(),
            "管理员默认姓名是 admin（产品口径：后续可以自己修改）",
        )
        assertEquals(
            1L,
            MySqlTestSupport.count(
                dataSource,
                "p_employee_account_link",
                "tenant_id = '$tenantA' AND employee_id = '$adminEmployeeA' " +
                    "AND account_id = '$operatorAccountId' AND active_flag = 1",
            ),
            "管理员必须与**创建者账号**建立有效关联（产品口径：手机用户与当前用户保持一致）",
        )

        // ── 3. 自举的最后一环：内置角色被开通（identity）并授予管理员（staffing） ──
        //    这条断言横跨两个上下文：角色定义在 identity 的分表，授予事实在 staffing 的分表。
        assertEquals(
            1L,
            MySqlTestSupport.count(
                dataSource,
                "t_role_$tenantA",
                "code = '${TENANT_ADMIN_ROLE_CODE}'",
            ),
            "入驻订阅方必须开通内置租户管理员角色（否则新租户里没有人能使用任何功能）",
        )
        assertEquals(
            1L,
            MySqlTestSupport.count(
                dataSource,
                "t_employee_role_$tenantA",
                "employee_id = '$adminEmployeeA' AND role_code = '${TENANT_ADMIN_ROLE_CODE}'",
            ),
            "内置角色必须授予管理员员工——权限只来自员工角色，不授予等于管理员什么也做不了",
        )
        // 内置管理员是**引用态**（2026-10-03 S2 起）：它不落任何码快照，
        // 权限在每次请求时从 `tpl.tenant-admin`（规则式全集）现算。
        // 因此这里断言的是"三态字段"，而不是行数——行数恒为 0，断言它等于断言了实现细节。
        assertEquals(
            "tpl.tenant-admin",
            MySqlTestSupport.queryStrings(
                dataSource,
                "SELECT template_code FROM t_role_$tenantA WHERE code = '$TENANT_ADMIN_ROLE_CODE'",
            ).single(),
            "内置管理员必须引用出厂模板（引用态是三态模型里唯一'跟随目录'的状态）",
        )
        assertEquals(
            listOf("0", "1", "ACTIVE"),
            MySqlTestSupport.queryStrings(
                dataSource,
                // `BIT(1)` 直接 CONCAT 会得到不可打印字节（读出来是 `?`），因此先 `+ 0` 转成整数
                "SELECT CONCAT(customized + 0, '|', customizable + 0, '|', status) FROM t_role_$tenantA " +
                    "WHERE code = '$TENANT_ADMIN_ROLE_CODE'",
            ).single().split("|"),
            "引用态 + 可定制（否则新增的租户层权限码到不了存量租户）+ 在用",
        )
        assertEquals(
            0L,
            MySqlTestSupport.count(
                dataSource,
                "t_role_resource_$tenantA",
                "role_id = (SELECT id FROM t_role_$tenantA WHERE code = '$TENANT_ADMIN_ROLE_CODE')",
            ),
            "引用态**不得**落码快照——那份快照正是 ADR-0008 里'新增权限码到不了存量租户'的病根",
        )

        // ── 4. 同一个令牌进入租户 A：工作空间来自刚建立的员工关系 ───────────────
        val meA = getJson("/api/identity/me", operatorToken, tenantId = tenantA).expect(200)
        assertEquals(operatorAccountId, meA.readLong("$.data.accountId"))
        // 运营账号**同时是平台管理员**（第 0b 步登记的），因此他的工作空间口径是
        // "平台上全部非 CLOSED 租户"，而**不是**"他的员工关系"。期望值从 `p_tenant` 现算：
        // 开发库是共享库（ADR-0004），手工演示租户也在里面，写死列表会让用例随库状态变红。
        val nonClosedTenants = MySqlTestSupport.queryStrings(
            dataSource,
            "SELECT id FROM p_tenant WHERE status <> 'CLOSED' ORDER BY id",
        ).map { it.toLong() }
        assertTrue(
            tenantA in nonClosedTenants,
            "刚开通的租户 A($tenantA) 必须在库里，否则下面这条断言证明不了什么",
        )
        assertEquals(
            nonClosedTenants,
            meA.readLongList("$.data.workspaces[*].tenantId"),
            "平台管理员的工作空间 = 平台上全部非 CLOSED 租户（按 id 升序）；" +
                "'只有员工关系'那条口径在第 6 节用**普通账号**验证",
        )
        // 平台身份**不掩盖**员工身份：他确实在 A 里有员工关系，带租户头进来就是那个员工。
        // （"有租户、没有员工"只发生在平台管理员进**别的**租户时——见第 7 节。）
        assertEquals(adminEmployeeA, meA.readLong("$.data.currentTenant.employeeId"))
        assertEquals("admin", meA.read("$.data.currentTenant.employeeName"))
        assertTrue(
            meA.readList("$.data.authorities").contains("staff:employee:list"),
            "权限码来自员工持有的内置角色（一个行为一个码，这里取员工列表那一条），" +
                "实际：${meA.readList("$.data.authorities")}",
        )

        // ── 5. 建校 / 建部门 / 建员工 / 建班：带令牌 + X-Tenant-Id ─────────────
        // 校区是与总部同级的顶层单位：请求体不带 parentId，id 由服务端按
        // 「租户 id + 单位序号(≥2)」生成。
        // **`stage` 必填**（V4.4 §4.1）：它决定该校区班级可用的**年级域**，
        // 因此建校区时就必须给出，缺了会被 20010 拒绝。
        // 命令回执里的 `aggregateId` 仍是**字符串**（发件箱的通用标识列刻意保持字符串），
        // 因此这里读出后转成数字再断言编号算式。
        val campusA = postJson(
            "/api/org/nodes/campuses",
            """{"name":"冒烟校区","stage":"KINDERGARTEN"}""",
            operatorToken,
            tenantA,
        ).expect(200).read("$.data.aggregateId").toLong()
        // 单位序号 00001 固定留给总部（入驻订阅方建的），因此校区是 00002
        assertEquals(
            tenantA * UNIT_SEQUENCE_BASE + 2,
            campusA,
            "校区 id 必须是「租户 id($tenantA) × 100000 + 单位序号 00002」，实际为 $campusA",
        )

        // 总部是顶层单位：全路径就是它自己的名字，且默认名取租户名（入驻订阅方建的）
        assertEquals(
            "端到端冒烟机构A",
            getJson("/api/org/nodes/$headquartersA/path", operatorToken, tenantA)
                .expect(200).read("$.data.fullPath"),
            "总部默认名 = 租户名，且顶层单位没有祖先",
        )

        val deptA = postJson(
            "/api/org/nodes/departments",
            """{"name":"冒烟部门","parentId":$campusA}""",
            operatorToken,
            tenantA,
        ).expect(200).read("$.data.aggregateId").toLong()
        assertEquals(
            campusA * UNIT_SEQUENCE_BASE + 1,
            deptA,
            "部门 id 必须是「单位 id($campusA) × 100000 + 下级序号 00001」，实际为 $deptA",
        )

        // 班主任与任课教师必须是**在职员工**：staffing 的真实供应方会拒绝占位 id，
        // 因此这里经 HTTP 建一名真实员工（用的是内置角色授予的 `staff:employee:create`）
        val teacherA = postJson(
            "/api/staffing/employees",
            """{"name":"冒烟班主任","phone":"$teacherAPhone","unitId":$campusA,"roleCodes":[]}""",
            operatorToken,
            tenantA,
        ).expect(200).read("$.data.aggregateId").toLong()
        assertEquals(
            tenantA * UNIT_SEQUENCE_BASE + 2,
            teacherA,
            "员工 id 必须是「租户 id($tenantA) × 100000 + 员工序号 00002」（00001 是入驻订阅方建的管理员），" +
                "实际为 $teacherA",
        )

        // ── 5b. 定义学期 → 建班级（V4 单层班级：班级**不存任何日期**，时间语义全部来自学期）──
        // 升级制班级的 `startTermId` **必须**是升级型学期（`termType = PROMOTION`）：
        // 年级锚点必须落在升级轴上（`docs/API.md` §3.3.1 写侧硬规则 6）。
        // 学期区间刻意跨过"今天"，好让后面能对**派生的** `timeStatus` 做确定性断言。
        val termFrom = LocalDate.now().minusDays(30)
        val termTo = LocalDate.now().plusDays(30)
        val smokeTermA = postJson(
            "/api/org/academic-terms",
            """{"commandId":"${UUID.randomUUID()}","campusId":null,"termType":"PROMOTION",""" +
                """"name":"冒烟学年第一学期","fromDate":"$termFrom","toDate":"$termTo",""" +
                """"year":${termFrom.year},"schemeVersion":1}""",
            operatorToken,
            tenantA,
        ).expect(200).read("$.data.aggregateId").toLong()

        val clazzA = postJson(
            "/api/org/clazzes",
            """{"commandId":"${UUID.randomUUID()}","campusId":$campusA,"clazzType":"PROMOTION",""" +
                """"name":"冒烟一班","startGradeLevel":"K2","startTermId":$smokeTermA}""",
            operatorToken,
            tenantA,
        ).expect(200).read("$.data.aggregateId").toLong()
        // 班级与部门**共用**同校区的下级序号空间：部门拿了 00001，班级就该拿 00002。
        // 若两者各自编号，这里会看到与部门相同的 id（跨表主键冲突的根源）。
        assertEquals(
            campusA * UNIT_SEQUENCE_BASE + 2,
            clazzA,
            "班级 id 应为「校区 id($campusA) × 100000 + 00002」（与部门共用序号空间），" +
                "实际为 $clazzA（部门为 $deptA）",
        )

        val fullPath = getJson("/api/org/nodes/$deptA/path", operatorToken, tenantA)
            .expect(200).read("$.data.fullPath")
        assertTrue(
            fullPath.contains("冒烟校区") && fullPath.contains("冒烟部门"),
            "部门全路径应包含校区与自身名称，实际为 $fullPath",
        )
        // V4 的持久状态**只有两态**（`ACTIVE` / `CLOSED`）：v2 的 `ON` 已随单层班级模型退役。
        // "未开始 / 进行中 / 已结束"是读侧按 `asOfDate`（缺省业务今天）从学期日期**派生**的
        // `timeStatus`（`PLANNED` / `ACTIVE` / `ENDED`），**不落库**——两者是两个维度，各判各的。
        val clazzDetailA = getJson("/api/org/clazzes/$clazzA", operatorToken, tenantA).expect(200)
        assertEquals(
            "ACTIVE",
            clazzDetailA.read("$.data.status"),
            "v4 的持久状态只有 ACTIVE / CLOSED：未结班即为 ACTIVE",
        )
        assertEquals(
            "ACTIVE",
            clazzDetailA.read("$.data.timeStatus"),
            "今天落在起始学期 [$termFrom, $termTo] 内 ⇒ 派生时间态应为 ACTIVE",
        )

        // ── 5c. 班级另外四个端点（T7 列表筛选 / T9 修订 / T10 结班 / T11 重开）也走真实 HTTP ──
        // 上面 T6/T8 已被覆盖，而这四个此前只有应用层/聚合层用例、**没有任何 HTTP 级验证**；
        // 这一段把"路由 + 参数绑定 + 读侧派生筛选"一起钉住（派生筛选是本轮最容易写歪的地方）。
        val listBody = getJson("/api/org/clazzes?campusId=$campusA", operatorToken, tenantA)
            .expect(200).contentAsString
        assertEquals(
            listOf(clazzA),
            getJson("/api/org/clazzes?campusId=$campusA", operatorToken, tenantA).readLongList("$.data.items[*].clazzId"),
            "T7 按 campusId 筛选应只返回本班",
        )
        // 列表**不下发**有效期（C14）：字段的存在本身就是契约，列表里连 `null` 都不该出现。
        assertTrue(
            !listBody.contains("effectiveFromDate") && !listBody.contains("effectiveToDate"),
            "列表不得下发有效期字段（列表用不到，要它得走 T8 详情）：$listBody",
        )
        // 关键字必须能命中**派生展示名里的年级**：本班展示名是「小班·冒烟一班」，而 `name` 里没有「小班」。
        assertEquals(
            listOf(clazzA),
            getJson("/api/org/clazzes?campusId=$campusA&keyword=小班", operatorToken, tenantA)
                .readLongList("$.data.items[*].clazzId"),
            "T7 关键字应能命中派生年级名（只匹配 name 列会让「按年级找班」整个失效）",
        )
        // `gradeLevel` 筛选的契约边界（`clazz/api.md` §3.8）：**未传 termId 时只匹配静态 gradeLevel**，
        // 升级制班级的静态年级恒为空 ⇒ 必须查不到；**传了 termId** 才按「该学期下的派生年级」匹配。
        assertEquals(
            emptyList(),
            getJson("/api/org/clazzes?campusId=$campusA&gradeLevel=K2", operatorToken, tenantA)
                .readLongList("$.data.items[*].clazzId"),
            "未传 termId 时升级制班级不参与年级筛选（它的静态 gradeLevel 恒为空）",
        )
        assertEquals(
            listOf(clazzA),
            getJson("/api/org/clazzes?campusId=$campusA&gradeLevel=K2&termId=$smokeTermA", operatorToken, tenantA)
                .readLongList("$.data.items[*].clazzId"),
            "传了 termId 才按「该学期下的派生年级」匹配",
        )

        // T9 修订：改容量（`reason` 必填；改值用 `capacity`、清空用 `clearCapacity`，不靠 null 表达两义）
        val reviseBody = postJson(
            "/api/org/clazzes/$clazzA/revise",
            """{"commandId":"${UUID.randomUUID()}","capacity":40,"reason":"冒烟：扩容"}""",
            operatorToken,
            tenantA,
        ).expect(200).contentAsString
        // 回执是「班级与学期」这一族的骨架 `{aggregateId, version, eventTypes}`，
        // **不是** org 节点族的 `{aggregateId, recordedEvents}`（见 `docs/API.md` §3.3 的注）。
        assertTrue(
            reviseBody.contains("eventTypes") && !reviseBody.contains("recordedEvents"),
            "T9 回执形态应为班级/学期族：$reviseBody",
        )
        assertEquals(
            40,
            JsonPath.read<Int>(
                getJson("/api/org/clazzes/$clazzA", operatorToken, tenantA).expect(200).contentAsString,
                "$.data.capacity",
            ),
            "T9 改完的容量要能读回来",
        )

        // T10 结班 → 持久状态变 CLOSED（`timeStatus` 照旧按学期日期派生，两者是正交的两个维度）
        postJson(
            "/api/org/clazzes/$clazzA/close",
            """{"commandId":"${UUID.randomUUID()}","reason":"冒烟：结班"}""",
            operatorToken,
            tenantA,
        ).expect(200)
        assertEquals(
            "CLOSED",
            getJson("/api/org/clazzes/$clazzA", operatorToken, tenantA).expect(200).read("$.data.status"),
            "T10 结班后持久状态应为 CLOSED",
        )
        // 顺带覆盖 `status` 筛选：结班后按 CLOSED 查得到、按 ACTIVE 查不到。
        assertEquals(
            listOf(clazzA),
            getJson("/api/org/clazzes?campusId=$campusA&status=CLOSED", operatorToken, tenantA)
                .readLongList("$.data.items[*].clazzId"),
        )
        assertEquals(
            emptyList(),
            getJson("/api/org/clazzes?campusId=$campusA&status=ACTIVE", operatorToken, tenantA)
                .readLongList("$.data.items[*].clazzId"),
            "结班后按 ACTIVE 筛选不该再返回它",
        )

        // T11 重开：误结班的唯一更正入口（只把状态改回可用，不恢复任何归属数据）
        postJson(
            "/api/org/clazzes/$clazzA/reopen",
            """{"commandId":"${UUID.randomUUID()}","reason":"冒烟：误结班，重开"}""",
            operatorToken,
            tenantA,
        ).expect(200)
        assertEquals(
            "ACTIVE",
            getJson("/api/org/clazzes/$clazzA", operatorToken, tenantA).expect(200).read("$.data.status"),
            "T11 重开后持久状态应回到 ACTIVE",
        )

        // ── 6. 权限的三个方向（全部走真实链路，没有替身） ───────────────────────
        // ① 没有员工关系：进不了租户（403），但账号级端点仍可用（否则连"我能进哪些租户"都问不到）
        val strangerPhone = nextPhone()
        val strangerAccountId = registerViaApi(strangerPhone)
        val teacherBPhone = nextPhone()
        val strangerToken = loginAccessToken(strangerPhone)
        assertEquals(
            400,
            getJson("/api/identity/me", strangerToken, tenantId = tenantA).status,
            "没有员工关系的账号带 X-Tenant-Id 必须被拒（400 + 业务码 10005，fail-closed）",
        )
        val strangerMe = getJson("/api/identity/me", strangerToken).expect(200)
        assertEquals(emptyList(), strangerMe.readLongList("$.data.workspaces[*].tenantId"))
        assertEquals(null, JsonPath.read<String?>(strangerMe.contentAsString, "$.data.currentTenant"))

        // ② 有员工关系但没有角色：进得了租户，却什么也做不了（权限只来自角色）
        val teacherB = postJson(
            "/api/staffing/employees",
            """{"name":"冒烟无角色教师","phone":"$teacherBPhone","unitId":$campusA,"roleCodes":[]}""",
            operatorToken,
            tenantA,
        ).expect(200).read("$.data.aggregateId").toLong()
        postJson(
            "/api/staffing/employees/$teacherB/account-link",
            """{"accountId":$strangerAccountId}""",
            operatorToken,
            tenantA,
        ).expect(200)

        // 关联建立后要重新登录才看得到新工作空间（工作空间是登录时给的清单）
        val linkedToken = loginAccessToken(strangerPhone)
        val linkedMe = getJson("/api/identity/me", linkedToken, tenantId = tenantA).expect(200)
        assertEquals(listOf(tenantA), linkedMe.readLongList("$.data.workspaces[*].tenantId"))
        assertEquals(teacherB, linkedMe.readLong("$.data.currentTenant.employeeId"))
        assertEquals(
            emptyList(),
            linkedMe.readList("$.data.authorities"),
            "员工没有角色 ⇒ 没有任何权限码（'能登录进来但什么也做不了'是合法状态）",
        )
        assertEquals(
            403,
            getJson("/api/staffing/employees", linkedToken, tenantId = tenantA).status,
            "没有权限码的账号访问受 @PreAuthorize 保护的端点必须 403",
        )

        // ②b. **org 的 29 个端点也已接线**（Phase 4.1-A / S4，2026-10-04；2026-10-04 S-a 新增 11a
        //      `GET /api/org/nodes` 复用既有码）：同一个"有员工关系但无角色"的
        //      账号在 org 上同样必须 403。这一段是"org 曾对任何登录用户开放"的回归守卫——
        //      接线之前，下面的读端点会返回 200 + 真实数据（校区列表），写端点会真的建出一个校区。
        //      四个代表性端点各取一个码：T5 读（`org:node:read`）、**T17 组织节点枚举（同一个 `org:node:read`，
        //      2026-10-04 新增）**、T14 配置读（`org:node:config-read`）、T12 写（`org:node:create-campus`）。
        assertEquals(
            403,
            getJson("/api/org/campuses", linkedToken, tenantId = tenantA).status,
            "org 读端点（T5 校区列表，org:node:read）对无权限码账号必须 403",
        )
        // T17 是本片（S-a）新增的端点：它复用 `org:node:read`，但"复用码"不等于"自动受保护"——
        // 漏写 `@PreAuthorize` 的端点会返回 200 + 真实组织树（含总部与部门），因此必须有一条断言钉住它。
        assertEquals(
            403,
            getJson("/api/org/nodes", linkedToken, tenantId = tenantA).status,
            "org 读端点（11a/T17 组织节点枚举，org:node:read）对无权限码账号必须 403",
        )
        assertEquals(
            403,
            getJson("/api/org/campus-config/keys", linkedToken, tenantId = tenantA).status,
            "org 配置读端点（T14，org:node:config-read）对无权限码账号必须 403",
        )
        assertEquals(
            403,
            postJson(
                "/api/org/nodes/campuses",
                """{"name":"不该被建出来的校区","stage":"KINDERGARTEN"}""",
                linkedToken,
                tenantA,
            ).status,
            "org 写端点（T12 建校区，org:node:create-campus）对无权限码账号必须 403",
        )

        // ③ 授权、撤权、离职都**立刻生效**：这是"权限不进令牌、每请求现算"的核心收益。
        //    旧模型把权限码写进令牌，撤权要等令牌过期（≤15 分钟）才生效，本段无法通过。
        //    刻意让观察者（linkedToken）与执行者（管理员令牌）是两个账号：
        //    管理员若撤掉自己的角色就再也授不回来（自我锁死），那验证的是别的东西。
        postJson(
            "/api/staffing/employees/$teacherB/roles/grant",
            """{"roleCodes":["$TENANT_ADMIN_ROLE_CODE"]}""",
            operatorToken,
            tenantA,
        ).expect(200)

        // 同一个令牌、**没有重新登录**：权限立刻出现（旧模型下要等新令牌签发）
        assertEquals(
            200,
            getJson("/api/staffing/employees", linkedToken, tenantId = tenantA).status,
            "给员工授角色后，该账号的**现有令牌**必须立刻获得权限",
        )
        assertTrue(
            getJson("/api/identity/me", linkedToken, tenantId = tenantA).expect(200)
                .readList("$.data.authorities").contains("staff:employee:list"),
            "授了内置角色后，该员工立刻获得该角色的全部权限码（这里抽查员工列表那一条）",
        )

        // ③b. **org 端点在同一张令牌上立刻放行** —— 本片（接线）要证明的核心收益：
        //      teacherB 的令牌从 ②b 到此刻**没有被重新签发**，只是它持有的角色变了
        //      （内置租户管理员是**引用态**，有效码每请求从模板现算，`t_role_resource` 一行都不写）。
        //      因此"授权 → 立刻能用"与"重新登录"无关：这正是 ADR-0008 §2 的口径。
        getJson("/api/org/campuses", linkedToken, tenantId = tenantA).expect(200)
        getJson("/api/org/campus-config/keys", linkedToken, tenantId = tenantA).expect(200)
        // 写端点也要真的能写：`.expect(200)` 只证明"没有被 403 挡住"，这里还断言副作用（新校区 id）。
        val grantedCampus = postJson(
            "/api/org/nodes/campuses",
            """{"name":"冒烟授权校区","stage":"KINDERGARTEN"}""",
            linkedToken,
            tenantA,
        ).expect(200).read("$.data.aggregateId").toLong()
        assertEquals(
            tenantA * UNIT_SEQUENCE_BASE + 3,
            grantedCampus,
            "校区 id 必须是「租户 id($tenantA) × 100000 + 单位序号 00003」" +
                "（00001 是入驻建的总部、00002 是上面的冒烟校区）",
        )
        // 11a / T17 组织节点枚举（2026-10-04 S-a 新增）：同一个令牌授权后必须能读到**顶层单位**
        // （不传 parentId = 总部 + 全部校区），且中文名由后端下发（前端不再自己写枚举映射）。
        // 与 ②b 那条 403 断言配对：403 证明"没码进不去"，这两条证明"有码拿得到真实数据"。
        val topLevelNodes = getJson("/api/org/nodes", linkedToken, tenantId = tenantA).expect(200)
        assertEquals(
            listOf("HQ", "CAMPUS", "CAMPUS"),
            topLevelNodes.readList("$.data[*].nodeType"),
            "T17 不传 parentId 必须列出全部顶层单位：1 总部（单位序号 00001）+ 2 校区（00002 / 00003），" +
                "响应：${topLevelNodes.contentAsString}",
        )
        assertEquals(
            listOf("总部", "校区", "校区"),
            topLevelNodes.readList("$.data[*].nodeTypeName"),
            "中文名由后端下发（OrgNodeType.displayName），顺序与 nodeType 一一对应",
        )
        // 配置写端点（T16，`org:node:config-update`）与配置读端点是两个码：
        // ADR-0008 §3 实测表明 **没有任何存量租户拿到过这两个码**，因此它们最值得在这里被钉一次。
        postJson(
            "/api/org/campuses/$grantedCampus/config/revise",
            """{"values":{"capacity":120},"reason":"冒烟：授权后写配置"}""",
            linkedToken,
            tenantA,
        ).expect(200)

        // 撤权：同一个令牌立刻失去权限，但**仍然进得了租户**（那是员工关系决定的）
        postJson(
            "/api/staffing/employees/$teacherB/roles/revoke",
            """{"roleCodes":["$TENANT_ADMIN_ROLE_CODE"]}""",
            operatorToken,
            tenantA,
        ).expect(200)
        assertEquals(
            403,
            getJson("/api/staffing/employees", linkedToken, tenantId = tenantA).status,
            "撤掉角色后，**同一个令牌**必须立刻失去权限（不得等令牌过期）",
        )
        assertEquals(
            403,
            getJson("/api/org/campuses", linkedToken, tenantId = tenantA).status,
            "撤掉角色后，**同一个令牌**上的 org 端点也必须立刻 403（不只是 staffing 的端点）",
        )
        assertEquals(
            200,
            getJson("/api/identity/me", linkedToken, tenantId = tenantA).status,
            "撤角色只影响权限，不影响'进得了这个租户'",
        )

        // 离职同样立刻失效（关联被注销 + 员工转离职态，两道判定都拦住）
        postJson("/api/staffing/employees/$teacherB/resign", "", operatorToken, tenantA).expect(200)
        assertEquals(
            400,
            getJson("/api/identity/me", linkedToken, tenantId = tenantA).status,
            "员工离职后必须**立刻**进不了租户（400 + 业务码 10005），同一个令牌也不例外",
        )

        // ── 7. 分表隔离：另一个租户看不到 A 的任何数据 ─────────────────────────
        // 租户 B 由**另一个账号**创建：这样"在 A 有员工关系"的运营账号在 B 没有关系，
        // 后面那条"跨租户冒充 403"的断言才有意义。
        val creatorBPhone = nextPhone()
        val creatorBAccountId = registerViaApi(creatorBPhone)
        // 开租户需要平台层码 ⇒ B 的创建者也必须是平台管理员（与 A 的创建者同一条口径）
        grantPlatformOperator(creatorBAccountId)
        val tenantB = onboard("端到端冒烟机构B", loginAccessToken(creatorBPhone))
        awaitHeadquarters(tenantB)
        awaitAdminEmployee(tenantB)
        awaitTenantActive(tenantB)

        // ── 跨租户准入的两面（2026-10-04 平台管理员落地后，这条断言必须**两面一起**看）──
        // ① 平台管理员：B 是**另一个账号**开的，他在 B 里没有任何员工关系，但平台身份允许他进
        //    ——这正是"平台管理员可以操作所有租户"的字面含义。用它断言 400 会把正确行为测成缺陷。
        assertEquals(
            200,
            getJson("/api/identity/me", operatorToken, tenantId = tenantB).status,
            "平台管理员可以进入自己没有员工关系的租户（不限创建者是谁）",
        )
        // ② 普通账号：员工关系是逐租户的，**在 A 有、在 B 没有 ⇒ 进不了 B**。
        //    这一面才是"租户必须逐请求判定"的守卫，因此用另一个**有 A 员工关系**的账号来断言。
        val crossTenantPhone = nextPhone()
        val crossTenantAccountId = registerViaApi(crossTenantPhone)
        val crossTenantEmployee = postJson(
            "/api/staffing/employees",
            """{"name":"冒烟跨租户","phone":"$crossTenantPhone","unitId":$campusA,"roleCodes":[]}""",
            operatorToken,
            tenantA,
        ).expect(200).read("$.data.aggregateId").toLong()
        postJson(
            "/api/staffing/employees/$crossTenantEmployee/account-link",
            """{"accountId":$crossTenantAccountId}""",
            operatorToken,
            tenantA,
        ).expect(200)
        val crossTenantToken = loginAccessToken(crossTenantPhone)
        assertEquals(
            200,
            getJson("/api/identity/me", crossTenantToken, tenantId = tenantA).status,
            "普通账号在 A 有员工关系 ⇒ 进得了 A",
        )
        assertEquals(
            400,
            getJson("/api/identity/me", crossTenantToken, tenantId = tenantB).status,
            "同一个账号在 B 没有员工关系 ⇒ 进不了 B（400 + 10005）。" +
                "租户准入是逐请求的：有 A 的关系不等于有 B 的关系",
        )

        // 直接查物理表：隔离是"表级"的，因此断言必须落在表上，而不是只看接口返回
        assertEquals(
            1L,
            countInTenantTable(tenantB, "t_org_node"),
            "租户 B 的组织节点表里只应有入驻订阅方建的总部，实际：${namesInTenantTable(tenantB, "t_org_node")}",
        )
        assertEquals(0L, countInTenantTable(tenantB, "t_clazz"), "租户 B 不应看到租户 A 建的班级")
        assertEquals(
            1L,
            countInTenantTable(tenantB, "t_employee"),
            "租户 B 只应有入驻订阅建的管理员，看不到租户 A 的员工",
        )

        val nodesInA = namesInTenantTable(tenantA, "t_org_node")
        assertTrue("冒烟校区" in nodesInA, "租户 A 的物理分表里应有校区，实际：$nodesInA")
        assertTrue(
            "冒烟校区" !in namesInTenantTable(tenantB, "t_org_node"),
            "租户 B 的物理分表里不应出现租户 A 的校区",
        )
        assertTrue(
            "冒烟班主任" !in namesInTenantTable(tenantB, "t_employee"),
            "租户 B 的物理分表里不应出现租户 A 的员工",
        )
        assertEquals(1L, countInTenantTable(tenantA, "t_clazz"), "租户 A 的班级分表里应有 1 个班级")
        // v2 的「开班顺带登记任教段」随单层班级模型退役：T6 的请求体里**没有**教师名单
        // （v4 的班级不持有教师关系，任教由 staffing 自己的端点建立），
        // 因此建班不再在这个上下文里产生 `t_employee_teaching` 行。
        assertEquals(
            0L,
            countInTenantTable(tenantA, "t_employee_teaching"),
            "v4 建班不写任教段（T6 无 headTeacherId / teacherIds）",
        )

        // ── 8. 撤销平台身份：同一张令牌立刻失去平台能力 ────────────────────────
        // 撤销必须是**即时**的（`enabled=0` 保留行做审计，而不是删行）：
        // 若平台身份被缓存或写进了令牌，撤销就要等令牌过期——那正是认证模型切换要消灭的性质。
        revokePlatformOperator(operatorAccountId)
        assertEquals(
            403,
            getJson("/api/tenants", operatorToken).status,
            "撤销后同一张令牌必须立刻失去平台层端点（GET /api/tenants → 403）",
        )
        assertEquals(
            false,
            getJson("/api/identity/me", operatorToken).expect(200).readBoolean("$.data.platformAdmin"),
            "撤销后 /me 必须报告不再是平台管理员",
        )
        // 但账号仍然是租户 A 的员工（员工关系与平台身份是两件事）：
        // 失去平台能力不该顺带把他在租户里的正常工作也弄坏。
        assertEquals(
            200,
            getJson("/api/identity/me", operatorToken, tenantId = tenantA).status,
            "撤销平台身份只影响平台层能力，不影响他在租户 A 的员工身份",
        )

        // ── 9. 模版表始终为空（漏过租户改写的写入会在这里暴露） ───────────────
        MySqlTestSupport.assertTemplatesEmpty(
            dataSource,
            TestTables.ORG_TEMPLATES + TestTables.IDENTITY_TEMPLATES +
                TestTables.STAFFING_TEMPLATES + TestTables.OUTBOX_TENANT_TEMPLATES,
        )
    }

    /**
     * 跨上下文真实链路：任教懒开通教师角色后同一令牌立即获权，结班经发件箱截断任教并收回权限。
     * 背景缺陷与断言骨架见 `docs/backend/design-notes/platform-and-app.md` §4.5。
     */
    @Test
    fun `端到端：任教懒开通教师角色后教师有权限，结班经发件箱截断任教并收回权限`() {
        // ── 0. 两个真实账号：运营（开租户的那个）与教师 ───────────────────────
        val operatorPhone = nextPhone()
        val operatorAccountId = registerViaApi(operatorPhone)
        // 开租户要平台层码（2026-10-04 起）：注册只产生登录身份，平台身份必须另行登记。
        grantPlatformOperator(operatorAccountId)
        val operatorToken = loginAccessToken(operatorPhone)

        val teacherPhone = nextPhone()
        val teacherAccountId = registerViaApi(teacherPhone)
        // 教师自己的令牌：**全程不重新登录**——权限是每请求现算的，与令牌无关（ADR-0008 §2）
        val teacherToken = loginAccessToken(teacherPhone)

        // ── 1. 入驻并等闭环（与主旅程同一套等待）─────────────────────────────
        val tenant = onboard("端到端结班机构", operatorToken)
        awaitHeadquarters(tenant)
        awaitAdminEmployee(tenant)
        awaitTenantActive(tenant)

        // ── 2. 校区 / 学期 / 班级 / 员工（全部真实 HTTP）──────────────────────
        val campus = postJson(
            "/api/org/nodes/campuses",
            """{"name":"结班校区","stage":"KINDERGARTEN"}""",
            operatorToken,
            tenant,
        ).expect(200).read("$.data.aggregateId").toLong()
        val termFrom = LocalDate.now().minusDays(30)
        val termTo = LocalDate.now().plusDays(30)
        val term = postJson(
            "/api/org/academic-terms",
            """{"commandId":"${UUID.randomUUID()}","campusId":null,"termType":"PROMOTION",""" +
                """"name":"结班学年第一学期","fromDate":"$termFrom","toDate":"$termTo",""" +
                """"year":${termFrom.year},"schemeVersion":1}""",
            operatorToken,
            tenant,
        ).expect(200).read("$.data.aggregateId").toLong()
        val clazz = postJson(
            "/api/org/clazzes",
            """{"commandId":"${UUID.randomUUID()}","campusId":$campus,"clazzType":"PROMOTION",""" +
                """"name":"结班一班","startGradeLevel":"K2","startTermId":$term}""",
            operatorToken,
            tenant,
        ).expect(200).read("$.data.aggregateId").toLong()

        val teacher = postJson(
            "/api/staffing/employees",
            """{"name":"结班班主任","phone":"$teacherPhone","unitId":$campus,"roleCodes":[]}""",
            operatorToken,
            tenant,
        ).expect(200).read("$.data.aggregateId").toLong()
        // 关联**教师自己注册的**账号（运维路径显式传 accountId）：这样用例知道它的口令、能登录。
        // 主流程（按员工手机号代建账号）拿不到初始口令——它只经短信通道下发，刻意不回显。
        postJson(
            "/api/staffing/employees/$teacher/account-link",
            """{"accountId":$teacherAccountId}""",
            operatorToken,
            tenant,
        ).expect(200)

        // ── 3. 对照基线：还没有任教段 ⇒ 进得了租户，但一个权限码都没有 ──────────
        assertEquals(
            listOf(tenant),
            getJson("/api/identity/me", teacherToken, tenantId = tenant).expect(200)
                .readLongList("$.data.workspaces[*].tenantId"),
            "关联建立后该账号能进这个租户（员工关系决定“进不进得来”）",
        )
        assertEquals(
            emptyList(),
            getJson("/api/identity/me", teacherToken, tenantId = tenant).expect(200)
                .readList("$.data.authorities"),
            "对照基线：没有任教段 ⇒ 没有任何角色 ⇒ 权限码为空集",
        )
        assertEquals(
            403,
            getJson("/api/staffing/employees", teacherToken, tenantId = tenant).status,
            "对照基线：没有权限码时受保护的端点必须 403（fail-closed）",
        )
        // 此刻本租户只有入驻建的内置管理员角色——**三个教师角色行还不存在**（懒开通的设计语义）
        assertEquals(
            listOf(TENANT_ADMIN_ROLE_CODE),
            roleCodesOf(tenant),
            "入驻只开通内置管理员角色；教师角色在首次分配任教时才懒开通",
        )

        // ── 4. 分配任教（HTTP ⇒ C11 命令路径）⇒ 同事务懒开通三类教师角色 ───────
        postJson(
            "/api/staffing/employees/$teacher/teachings",
            """{"clazzId":$clazz,"type":"HEAD_TEACHER","fromDate":"$termFrom"}""",
            operatorToken,
            tenant,
        ).expect(200)

        // ① 三个教师角色行**真的落库**了，且各自引用出厂模板（引用态 ⇒ 跟随目录，见 ADR-0008）
        assertEquals(
            teacherRoleCodes(),
            roleCodesOf(tenant),
            "分配任教必须懒开通三个教师角色：缺了它们，派生出的 roleCode 在角色目录里查不到 ⇒ 教师静默零权限",
        )
        assertEquals(
            listOf("tpl.teacher", "tpl.teacher-head", "tpl.teacher-life"),
            MySqlTestSupport.queryStrings(
                dataSource,
                "SELECT template_code FROM t_role_$tenant WHERE code LIKE 'teacher%' ORDER BY code",
            ),
            "三个教师角色必须是引用态（模板的最小权限集 = staff:employee:list）",
        )
        assertEquals(
            0L,
            countInTenantTable(tenant, "t_role_resource"),
            "引用态**不落码快照**：有效权限码在每次请求时从模板现算",
        )

        // ② **同一个令牌**（没有重新登录）立刻拿得到权限码，并且真的能用
        val headAuthorities = getJson("/api/identity/me", teacherToken, tenantId = tenant).expect(200)
            .readList("$.data.authorities")
        assertTrue(
            headAuthorities.containsAll(listOf("org:clazz:read", "attendance:day:manage", "attendance:leave:decide")),
            "任教派生的班主任角色码必须能解析出模板权限码，实际：$headAuthorities",
        )
        assertEquals(
            200,
            getJson("/api/org/clazzes/$clazz", teacherToken, tenantId = tenant).status,
            "有权限码之后，同一个令牌立刻能调通受保护的端点（不再是 403）",
        )

        // ③ 幂等：再分配一类任教（同一员工、同班不同类型）⇒ 角色行**不重复**（已存在即返回）
        postJson(
            "/api/staffing/employees/$teacher/teachings",
            """{"clazzId":$clazz,"type":"TEACHER","fromDate":"$termFrom"}""",
            operatorToken,
            tenant,
        ).expect(200)
        assertEquals(
            teacherRoleCodes(),
            roleCodesOf(tenant),
            "第二次分配任教不得建出重复角色行（懒开通是幂等的：已存在即返回）",
        )

        // ── 5. 结班：org 的真实命令 → 发件箱 → staffing 订阅方截断任教 ──────────
        val closedDate = LocalDate.now()
        postJson(
            "/api/org/clazzes/$clazz/close",
            """{"commandId":"${UUID.randomUUID()}","reason":"冒烟：结班","closeDate":"$closedDate"}""",
            operatorToken,
            tenant,
        ).expect(200)

        // 这条链是**异步**的（发件箱 200ms 一轮）：等 staffing 消费到为止。
        // 等下去本身就是断言的一部分——它证明"结班 → 截断"没有走同步调用，而是走了事件。
        awaitTeachingTruncated(tenant, teacher, clazz, closedDate.minusDays(1))

        assertEquals(
            2L,
            MySqlTestSupport.count(
                dataSource,
                "t_employee_teaching_$tenant",
                "employee_id = '$teacher' AND end_date = '${closedDate.minusDays(1)}'",
            ),
            "该班**全部**开放任教段（班主任 + 任课）都必须被截断到 closedDate − 1",
        )
        assertEquals(
            0L,
            MySqlTestSupport.count(
                dataSource,
                "t_employee_teaching_$tenant",
                "employee_id = '$teacher' AND end_date IS NULL",
            ),
            "结班后不得再留下开放任教段（否则班级名单里还有这个老师）",
        )
        assertEquals(
            2L,
            MySqlTestSupport.count(
                dataSource,
                "t_outbox_event_$tenant",
                "event_type = 'staffing.teaching.released'",
            ),
            "逐段发 E9：下游按事件维护班级名单，只改状态不发事件会让投影漂移",
        )

        // ── 6. 结班的业务后果：教师不再持有派生角色 ⇒ 权限收回（同一张令牌）──────
        assertEquals(
            emptyList(),
            getJson("/api/identity/me", teacherToken, tenantId = tenant).expect(200)
                .readList("$.data.authorities"),
            "开放任教段清空 ⇒ 派生角色消失 ⇒ 权限码为空集（结班后不再留着班主任权限）",
        )
        assertEquals(
            403,
            getJson("/api/org/clazzes/$clazz", teacherToken, tenantId = tenant).status,
            "同一个令牌上，结班截断后受保护的端点必须立刻回到 403",
        )
    }

    @Test
    fun `考勤范围真实接线区分校区班级资格并在同令牌撤任撤权后拒绝`() {
        val operatorPhone = nextPhone()
        grantPlatformOperator(registerViaApi(operatorPhone))
        val operatorToken = loginAccessToken(operatorPhone)
        val teacherPhone = nextPhone()
        val teacherAccountId = registerViaApi(teacherPhone)
        val teacherToken = loginAccessToken(teacherPhone)
        val tenant = onboard("考勤范围机构", operatorToken)
        awaitHeadquarters(tenant)
        awaitAdminEmployee(tenant)
        awaitTenantActive(tenant)
        fun openAttendanceCampus(name: String) = postJson(
            "/api/org/nodes/campuses", """{"name":"$name","stage":"KINDERGARTEN"}""", operatorToken, tenant,
        ).expect(200).readLong("$.data.aggregateId")
        val campus = openAttendanceCampus("考勤校区")
        val otherCampus = openAttendanceCampus("其他校区")
        val from = LocalDate.now().minusDays(30)
        val term = postJson(
            "/api/org/academic-terms",
            """{"commandId":"${UUID.randomUUID()}","campusId":null,"termType":"PROMOTION","name":"考勤学期","fromDate":"$from","toDate":"${LocalDate.now().plusDays(30)}","year":${from.year},"schemeVersion":1}""",
            operatorToken, tenant,
        ).expect(200).readLong("$.data.aggregateId")
        fun clazz(name: String) = postJson(
            "/api/org/clazzes",
            """{"commandId":"${UUID.randomUUID()}","campusId":"$campus","clazzType":"PROMOTION","name":"$name","startGradeLevel":"K2","startTermId":"$term"}""",
            operatorToken, tenant,
        ).expect(200).readLong("$.data.aggregateId")
        val ownClazz = clazz("任教班")
        val closedClazz = clazz("历史班")
        postJson(
            "/api/org/clazzes/$closedClazz/close",
            """{"commandId":"${UUID.randomUUID()}","reason":"历史选项","closeDate":"${LocalDate.now()}"}""",
            operatorToken, tenant,
        ).expect(200)
        val teacher = postJson(
            "/api/staffing/employees",
            """{"name":"范围教师","phone":"$teacherPhone","unitId":"$campus","roleCodes":[]}""",
            operatorToken, tenant,
        ).expect(200).readLong("$.data.aggregateId")
        postJson("/api/staffing/employees/$teacher/account-link", "{}", operatorToken, tenant).expect(200)
        val path = "/api/attendance/access-scope?campusId=$campus"
        getJson(path, tenantId = tenant).expect(401)
        getJson(path, operatorToken, tenant).expect(403)
        getJson(path, teacherToken, tenant).expect(403)

        // 平台全集不能替代该员工自己的考勤授权。
        grantPlatformOperator(teacherAccountId)
        getJson(path, teacherToken, tenant).expect(403)
        fun grant(code: String, vararg permissions: String) {
            TenantContext.runWith(tenant) {
                defineRoleHandler.handle(com.kmpc.identityaccess.application.role.DefineRoleCmd(
                    name = code, code = code, localResourceCodes = permissions.toSet(),
                ))
            }
            postJson(
                "/api/staffing/employees/$teacher/roles/grant", """{"roleCodes":["$code"]}""", operatorToken, tenant,
            ).expect(200)
        }
        grant("attendance-class", "attendance:scope:read", "attendance:clazz:maintain")
        getJson(path, teacherToken, tenant).expect(403)
        postJson(
            "/api/staffing/employees/$teacher/teachings",
            """{"clazzId":"$ownClazz","type":"TEACHER","fromDate":"$from"}""", operatorToken, tenant,
        ).expect(200)
        val scope = getJson(path, teacherToken, tenant).expect(200)
        assertEquals("CLAZZ", scope.read("$.data.scope"))
        assertEquals(listOf(ownClazz), scope.readLongList("$.data.clazzes[*].clazzId"))
        kotlin.test.assertIs<String>(JsonPath.read<Any>(scope.contentAsString, "$.data.campusId"))
        kotlin.test.assertIs<String>(JsonPath.read<Any>(scope.contentAsString, "$.data.clazzes[0].clazzId"))
        LocalDate.parse(scope.read("$.data.today"))
        getJson("/api/attendance/access-scope?campusId=$otherCampus", teacherToken, tenant).expect(403)
        getJson("/api/attendance/access-scope?campusId=invalid", teacherToken, tenant).expect(400)
        getJson("/api/attendance/access-scope?campusId=-1", teacherToken, tenant).expect(400)
        assertEquals(0L, countInTenantTable(tenant, "t_attendance_day"))
        assertEquals(0L, countInTenantTable(tenant, "t_attendance_command"))

        postJson(
            "/api/staffing/employees/$teacher/teachings/release",
            """{"clazzId":"$ownClazz","type":"TEACHER","releasedEndDate":"${LocalDate.now()}"}""", operatorToken, tenant,
        ).expect(200)
        getJson(path, teacherToken, tenant).expect(403)
        grant("attendance-campus", "attendance:scope:read", "attendance:campus:manage")
        val manager = getJson(path, teacherToken, tenant).expect(200)
        assertEquals("CAMPUS", manager.read("$.data.scope"))
        assertEquals(listOf(ownClazz, closedClazz).sorted(), manager.readLongList("$.data.clazzes[*].clazzId"))
        assertTrue(manager.readList("$.data.clazzes[?(@.closed == true)].clazzId").isNotEmpty())
        postJson(
            "/api/staffing/employees/$teacher/roles/revoke", """{"roleCodes":["attendance-campus"]}""", operatorToken, tenant,
        ).expect(200)
        val denied = getJson(path, teacherToken, tenant).expect(403)
        assertEquals(403, JsonPath.read<Int>(denied.contentAsString, "$.code"))
        kotlin.test.assertNull(JsonPath.read<Any?>(denied.contentAsString, "$.data"))
    }

    /**
     * 等 staffing 消费 `ClazzClosedEvt` 把某员工在某班的任教段截断到指定日期。
     *
     * 与 [awaitHeadquarters] 同一理由：事件经**发件箱定时投递**（测试态 200ms 一轮），
     * 而"事件必须真的被投递"正是本用例要验证的东西之一，因此不能绕过投递直接调监听器。
     */
    private fun awaitTeachingTruncated(tenantId: Long, employeeId: Long, clazzId: Long, expectedEndDate: LocalDate) {
        val deadline = System.nanoTime() + 20_000_000_000L
        while (System.nanoTime() < deadline) {
            val truncated = MySqlTestSupport.count(
                dataSource,
                "t_employee_teaching_$tenantId",
                "employee_id = '$employeeId' AND clazz_id = '$clazzId' " +
                    "AND end_date = '$expectedEndDate' AND open_flag IS NULL",
            )
            if (truncated > 0) return
            Thread.sleep(100)
        }
        throw AssertionError(
            "等待 20 秒仍未见到租户 $tenantId 里员工 $employeeId 在班级 $clazzId 的任教段被截断到 $expectedEndDate：" +
                "请检查 org 是否发布了 ClazzClosedEvt、发件箱投递是否开启（kmpc.outbox.dispatch.enabled）、" +
                "以及 staffing 的结班订阅方是否装配（StaffingClazzClosedListener）。",
        )
    }

    /**
     * 某租户 `t_role_<租户>` 里全部角色 code；用来断言懒开通真的建了行、且不重复建。
     *
     * **在 Kotlin 侧按自然序排序**，不在 SQL 里 `ORDER BY`：MySQL 的默认排序规则对大小写不敏感
     * （`tenant-admin` 会排到 `teacher*` 之间），把它当断言口径会让"库的排序规则变了"也弄红用例。
     * 列表相等同时替我们挡住"重复建出同名角色行"。
     */
    private fun roleCodesOf(tenantId: Long): List<String> =
        MySqlTestSupport.queryStrings(dataSource, "SELECT code FROM t_role_$tenantId").sorted()

    /** 一个租户在"入驻 + 首次分配任教"之后应有的全部角色 code（升序）。 */
    private fun teacherRoleCodes(): List<String> =
        listOf(TENANT_ADMIN_ROLE_CODE, "teacher", "teacher-head", "teacher-life").sorted()

    /**
     * 回归守卫：清场只删**本用例自己租户**的序号计数器。
     *
     * 反例（2026-10-03 实测踩到）：清场写成 `name LIKE 'org-structure:%'` / `'staffing:%'`，
     * 会把共享库里其他租户（含开发实例的演示租户）的序号一并删掉，下一次建校区即 id 冲突 500。
     * `p_seq_counter` 是平台表，清理范围只能按**测试专属标识**（这里是租户号）收窄。
     */
    @Test
    fun `清场只删本用例租户的序号计数器，不动同库其他租户`() {
        // 固定假号，落在任何保留号段之外（docs/TESTING.md）：
        // ownedTenant 扮演"本用例自己开的租户"，foreignTenant 扮演"同库另一个写入者"
        val ownedTenant = 8_888_889L
        val foreignTenant = 8_888_888L
        val ownedNames = counterNamesOf(ownedTenant)
        val foreignNames = counterNamesOf(foreignTenant)

        try {
            // 两类行都真的造出来，否则"别人的行还在"这条断言就是空转
            (ownedNames + foreignNames).forEach { (name, value) ->
                MySqlTestSupport.execute(
                    dataSource,
                    "INSERT INTO p_seq_counter (name, next_val) VALUES ('$name', $value)",
                )
            }
            assertEquals(
                ownedNames.size.toLong(),
                countCounters(ownedTenant),
                "前置自检：本用例租户的行没造出来",
            )
            assertEquals(
                foreignNames.size.toLong(),
                countCounters(foreignTenant),
                "前置自检：别人的行没造出来",
            )

            createdTenantIds += ownedTenant
            cleanUpSequences()

            assertEquals(0L, countCounters(ownedTenant), "本用例租户的计数器必须被清掉")
            assertEquals(
                foreignNames.size.toLong(),
                countCounters(foreignTenant),
                "清场删掉了同库其他租户的计数器（$foreignTenant）：平台表只能按测试租户收窄",
            )
        } finally {
            createdTenantIds -= ownedTenant
            // 扮演"别人"的行必须自己收走：库是共享的，用例不得留下残留
            (ownedNames + foreignNames).forEach { (name, _) ->
                MySqlTestSupport.execute(dataSource, "DELETE FROM p_seq_counter WHERE name = '$name'")
            }
        }
    }

    /** 一个租户的三种序号计数器名（单位序号 / 下级序号 / 员工序号）；值只用于区分行。 */
    private fun counterNamesOf(tenantId: Long): List<Pair<String, Long>> = listOf(
        "org-structure:unit:$tenantId" to 30_000L,
        "org-structure:sub:$tenantId:${tenantId}00001" to 30_001L,
        "staffing:employee:$tenantId" to 30_002L,
    )

    /** 数某个租户名下的计数器行数（`org-structure:unit:<租户>` / `…:sub:<租户>:<单位>` / `staffing:employee:<租户>`）。 */
    private fun countCounters(tenantId: Long): Long = MySqlTestSupport.count(
        dataSource,
        "p_seq_counter",
        "name LIKE '%:$tenantId' OR name LIKE '%:$tenantId:%'",
    )

    @AfterEach
    fun cleanUp() {
        TenantContext.clear()
        // 删分表：按"以该租户 id 结尾"匹配即可，无需枚举模版清单——
        // 模版清单会随上下文增加，写死清单意味着"新上下文的分表漏清"。
        val suffixes = createdTenantIds.joinToString(" OR ") { "table_name LIKE '%\\_$it'" }
        if (suffixes.isNotEmpty()) {
            val tables = MySqlTestSupport.queryStrings(
                dataSource,
                "SELECT table_name FROM information_schema.tables WHERE table_schema = DATABASE() AND ($suffixes)",
            )
            MySqlTestSupport.dropTables(dataSource, tables)
        }

        // 删平台表里的现场（只删本用例自己造的行）
        createdTenantIds.forEach { tenantId ->
            MySqlTestSupport.execute(dataSource, "DELETE FROM p_tenant WHERE id = '$tenantId'")
            MySqlTestSupport.execute(dataSource, "DELETE FROM p_outbox_event WHERE aggregate_id = '$tenantId'")
            // 员工-账号关联是平台表：租户分表随分表一起删掉了，这一行不会（且它引用的账号也要删）
            MySqlTestSupport.execute(
                dataSource,
                "DELETE FROM p_employee_account_link WHERE tenant_id = '$tenantId'",
            )
            // 投递器的"租户通道提示"也要删：它是**平台表**，分表被 DROP 之后它仍然指向该租户，
            // 于是后台调度每 200ms 去读一张不存在的 `t_outbox_event_<tenantId>`，
            // 在测试输出里刷出成片的 ERROR（看起来像投递坏了，其实只是清场漏了一行）。
            MySqlTestSupport.execute(
                dataSource,
                "DELETE FROM p_outbox_tenant_hint WHERE tenant_id = '$tenantId'",
            )
        }
        createdCaseIds.forEach { caseId ->
            MySqlTestSupport.execute(dataSource, "DELETE FROM p_onboarding_case WHERE id = '$caseId'")
            MySqlTestSupport.execute(dataSource, "DELETE FROM p_outbox_event WHERE aggregate_id = '$caseId'")
        }
        // 平台授权必须**先于**账号删：它的删除范围是"按手机号查账号 id"，
        // 账号没了就查不到 id，残留的生效授权会指向一个不存在的账号（见 deleteTestPlatformOperators）。
        createdPhones.forEach { phone ->
            MySqlTestSupport.execute(
                dataSource,
                "DELETE FROM p_platform_operator WHERE account_id IN " +
                    "(SELECT id FROM p_account WHERE phone = '$phone')",
            )
        }
        createdPhones.forEach { phone ->
            MySqlTestSupport.execute(dataSource, "DELETE FROM p_account WHERE phone = '$phone'")
        }
        cleanUpSequences()

        createdTenantIds.clear()
        createdCaseIds.clear()
        createdPhones.clear()
    }

    /**
     * 清序号计数器现场。
     *
     * **`p_seq_counter` 是平台表，库是共享的（ADR-0004）**：`org-structure:*` 与 `staffing:*`
     * 这两类计数器名里都带**租户号**，所以只能按 `createdTenantIds` 逐个收窄，**不能按前缀整体删**。
     *
     * 2026-10-03 实测踩到：这里原本写的是
     * `OR name LIKE 'org-structure:%' OR name LIKE 'staffing:%'`，于是每跑一次本用例，
     * 就把共享库里**所有租户**（含开发实例上的演示租户）的组织/员工序号删光——
     * 下一次"新建校区"从常量 `2` 重新起发序号、撞上既有校区 id ⇒
     * `IllegalStateException: 校区插入未生效（id 冲突？）` ⇒ 接口 500。
     * 复盘见 `docs/CHANGELOG.md`（2026-10-03）、修补工具 `scripts/repair-org-sequences.sh`、
     * 同类问题的既有先例见 `MySqlTestSupport.deleteOrgSequences` 的 KDoc。
     * 回归守卫：本类的 `清场只删本用例租户的序号计数器，不动同库其他租户`。
     */
    private fun cleanUpSequences() {
        // 平台短码计数器用的是测试专属名字（见 src/test/resources/application.properties），删它是安全的
        MySqlTestSupport.execute(
            dataSource,
            "DELETE FROM p_seq_counter WHERE name = 'platform-tenant:tenant-id-app-it'",
        )
        MySqlTestSupport.deleteOrgSequences(dataSource, createdTenantIds)
        MySqlTestSupport.deleteStaffingSequences(dataSource, createdTenantIds)
    }

    // ── 旅程辅助 ───────────────────────────────────────────────────────────

    /**
     * 入驻一个租户，返回租户 id（**不激活**：激活由"必需步骤收齐"自动完成）。
     *
     * [accessToken] 必须是**真实注册过的账号**的令牌：创建者由服务端从令牌取
     * （请求体里没有 `creatorAccountId` 这个字段），并据此建立该租户管理员的员工关联
     * ——这正是"谁开的租户，谁就是第一个管理员"。
     */
    private fun onboard(name: String, accessToken: String, spoofedCreator: Long? = null): Long {
        // `spoofedCreator` 只用于回归守卫：请求体里多带一个字段（Spring 默认忽略未知字段，
        // 因此不会 400），断言它**不影响**创建者。契约里已经没有这个字段了，
        // 这里刻意从"客户端硬塞"的角度再钉一次。
        // 类型归一后 id 在 JSON 里是**数字**，因此硬塞的值也写成数字字面量。
        val body = if (spoofedCreator == null) {
            """{"name":"$name"}"""
        } else {
            """{"name":"$name","creatorAccountId":$spoofedCreator}"""
        }
        val started = postJson("/api/onboarding", body, accessToken).expect(201)

        val tenantId = started.readLong("$.data.tenantId")
        val caseId = started.readLong("$.data.caseId")
        createdTenantIds += tenantId
        createdCaseIds += caseId
        caseIds[tenantId] = caseId

        // 建表清单非空是"模版表已就绪"的直接证据
        val createdTables = JsonPath.read<List<String>>(started.contentAsString, "$.data.createdTables")
        assertTrue(createdTables.isNotEmpty(), "入驻应克隆出该租户的分表，实际：$started")
        assertEquals(
            listOf("ADMIN_STAFF", "DEFAULT_DIVISION", "IDENTITY_LINK", "SCHEMA_READY"),
            JsonPath.read<List<String>>(started.contentAsString, "$.data.requiredSteps").sorted(),
            "必需步骤默认集合 = 有真实生产者的四步；缺一步会让租户永远卡在 ONBOARDING",
        )
        return tenantId
    }

    /**
     * 等租户被**自动激活**（必需步骤收齐后由 platform-tenant 推进）。
     *
     * 与 [awaitHeadquarters] 同一理由：激活的触发点是"最后一个订阅方回报步骤"，
     * 而订阅方是经发件箱异步驱动的，因此这里必须等而不是假定已经好了。
     * 断言直接落在 `p_tenant` 上：状态机是事实，接口返回是它的投影。
     */
    private fun awaitTenantActive(tenantId: Long) {
        val deadline = System.nanoTime() + 20_000_000_000L
        while (System.nanoTime() < deadline) {
            val status = MySqlTestSupport.queryStrings(
                dataSource,
                "SELECT status FROM p_tenant WHERE id = '$tenantId'",
            ).firstOrNull()
            if (status == "ACTIVE") return
            Thread.sleep(100)
        }
        throw AssertionError(
            "等待 20 秒后租户 $tenantId 仍未激活（当前状态见 p_tenant）：请检查各订阅方是否都回报了步骤" +
                "（org 的 DEFAULT_DIVISION、staffing 的 ADMIN_STAFF/IDENTITY_LINK），" +
                "以及 t_outbox_event_<租户> 里是否有投递失败的事件。",
        )
    }

    /**
     * 等 `org-structure` 消费 `TenantRegisteredEvt` 建好**总部**，返回总部 id。
     *
     * 为什么必须"等"：事件经**发件箱定时投递**（测试配置 200ms 一轮），是异步的；
     * 而"事件必须真的被投递"正是本用例要验证的东西之一，所以不能绕过投递直接调处理器。
     * 超时给 20 秒：CI 上的投递间隔 + 首次投递的调度抖动都在这个量级之内。
     *
     * 按 `org_node_type = 'HQ'` 过滤而不是"取 parent_id 为空的行"：校区也是顶层单位
     * （parent_id 为空），只按 parent_id 判会把校区误当成总部。
     */
    private fun awaitHeadquarters(tenantId: Long): Long {
        val deadline = System.nanoTime() + 20_000_000_000L
        while (System.nanoTime() < deadline) {
            val headquartersId = MySqlTestSupport.queryStrings(
                dataSource,
                "SELECT id FROM t_org_node_$tenantId WHERE org_node_type = 'HQ' LIMIT 1",
            ).firstOrNull()?.toLong()
            if (headquartersId != null) {
                assertEquals(
                    tenantId * UNIT_SEQUENCE_BASE + 1,
                    headquartersId,
                    "总部 id 必须是「租户 id($tenantId) × 100000 + 单位序号 00001」",
                )
                return headquartersId
            }
            Thread.sleep(100)
        }
        throw AssertionError(
            "等待 20 秒仍未见到租户 $tenantId 的总部：请检查发件箱投递是否开启" +
                "（kmpc.outbox.dispatch.enabled）、TenantRegisteredEvt 是否被投递给 org-structure、" +
                "以及 org 的监听器是否落库成功。",
        )
    }

    /**
     * 等 `staffing` 消费 `TenantRegisteredEvt` 建好**租户管理员员工**，返回其 id。
     *
     * 与 [awaitHeadquarters] 同一理由（事件经发件箱异步投递），且**断言的是同一条业务口径**：
     * 管理员是总部下的 1 号员工。这里只等"行出现"，姓名与关联由调用方断言——
     * 等待循环里塞业务断言会让失败信息分不清"没等到"与"等到了但不对"。
     */
    private fun awaitAdminEmployee(tenantId: Long): Long {
        val deadline = System.nanoTime() + 20_000_000_000L
        while (System.nanoTime() < deadline) {
            val employeeId = MySqlTestSupport.queryStrings(
                dataSource,
                "SELECT id FROM t_employee_$tenantId WHERE employee_name = 'admin' LIMIT 1",
            ).firstOrNull()?.toLong()
            if (employeeId != null) return employeeId
            Thread.sleep(100)
        }
        throw AssertionError(
            "等待 20 秒仍未见到租户 $tenantId 的管理员员工：请检查 TenantRegisteredEvt 是否被投递给 staffing、" +
                "以及 staffing 的监听器是否落库成功（缺总部时它会抛异常并重试）。",
        )
    }

    /**
     * 生成一个合法且**落在保留号段**的 11 位手机号：`1399999xxxx`。
     *
     * ## 两个踩过的坑
     *
     * 1. 不要用 `"%04d".format(System.nanoTime() % 10000)`：`nanoTime` 可以为负（`%` 结果也为负），
     *    拼接后会得到带 `-` 的短号，被领域层以"手机号格式不正确"拒绝——一个看起来像业务失败的假失败。
     * 2. **必须落在保留号段**：开发库就是测试库（ADR-0004），而本用例收尾会
     *    `DELETE FROM p_account WHERE phone = ?` 删掉自己注册的账号。曾经用 `139%08d`，
     *    递增到 `13900001111` 时**正好撞上别处手工注册的真实演示账号**，于是收尾把**别人的数据删了**
     *    （现象：演示账号突然登录不上，报"手机号或口令不正确"）。
     *    与测试租户 id 占 `9xxxxx`、测试短码占 `9xxxxx` 是同一个道理：**共享开发库上测试必须用保留号段**，
     *    否则清理会造成跨用例/跨人的数据丢失。
     */
    /**
     * 登记**平台管理员**（`p_platform_operator` 插一行生效授权）。
     *
     * 生产里没有写入路径（只有运维 SQL，见 `PlatformOperatorRepository` 的 KDoc）：
     * 任何"授予平台管理员"的接口本身都需要一个比平台管理员更强的身份来把关，而它不存在。
     * 用例直接走 SQL，顺带把列名与实体映射钉住。`id` 用 `accountId` 当雪花 id 的人工替身。
     */
    private fun grantPlatformOperator(
        accountId: Long,
        roleCode: String = PLATFORM_ADMIN_ROLE_CODE,
    ) {
        val now = System.currentTimeMillis()
        MySqlTestSupport.execute(
            dataSource,
            "INSERT INTO p_platform_operator " +
                "(id, account_id, role_code, enabled, granted_at, granted_by_account_id, remark, " +
                " opt_created_at, opt_modified_at, opt_version, opt_deleted) " +
                "VALUES ($accountId, $accountId, '$roleCode', b'1', UTC_TIMESTAMP(), NULL, '端到端冒烟夹具', " +
                " $now, $now, 0, 0)",
        )
    }

    /** 撤销平台身份（`enabled = 0`，**保留行**：撤销与"从没授过"是两件事）。 */
    private fun revokePlatformOperator(accountId: Long) {
        MySqlTestSupport.execute(
            dataSource,
            "UPDATE p_platform_operator SET enabled = b'0' WHERE account_id = $accountId AND enabled = b'1'",
        )
    }

    private fun nextPhone(): String = "1399999%04d".format(phoneCounter.incrementAndGet() % 10_000)

    /** HTTP 注册账号并返回账号 id。 */
    private fun registerViaApi(phone: String): Long {
        createdPhones += phone
        val response = postJson(
            "/api/auth/register",
            """{"phone":"$phone","verificationCode":"$UNIVERSAL_CODE","password":"$TEST_PASSWORD"}""",
        )
        assertEquals(200, response.status, "注册应成功，响应：${response.contentAsString}")
        return response.readLong("$.data.accountId")
    }

    /** HTTP 登录并返回访问令牌（登录是**平台级**的：请求体里没有租户）。 */
    private fun loginAccessToken(phone: String): String {
        val response = postJson(
            "/api/auth/login",
            """{"phone":"$phone","password":"$TEST_PASSWORD"}""",
        )
        assertEquals(200, response.status, "登录应成功，响应：${response.contentAsString}")
        return response.read("$.data.accessToken")
    }

    private fun postJson(
        path: String,
        body: String,
        accessToken: String? = null,
        tenantId: Long? = null,
    ): MockHttpServletResponse = perform(post(path), body, accessToken, tenantId)

    private fun getJson(
        path: String,
        accessToken: String? = null,
        tenantId: Long? = null,
    ): MockHttpServletResponse = perform(get(path), null, accessToken, tenantId)

    private fun perform(
        request: MockHttpServletRequestBuilder,
        body: String?,
        accessToken: String?,
        tenantId: Long? = null,
    ): MockHttpServletResponse {
        request.contentType(MediaType.APPLICATION_JSON)
        if (body != null) request.content(body)
        if (accessToken != null) request.header("Authorization", "Bearer $accessToken")
        if (tenantId != null) request.header("X-Tenant-Id", tenantId)
        return mockMvc.perform(request).andReturn().response
    }

    private fun countInTenantTable(tenantId: Long, template: String): Long =
        MySqlTestSupport.count(dataSource, "${template}_$tenantId", "1 = 1")

    /**
     * 读某租户分表里的名称列。
     *
     * 列名由**模版表 DDL** 决定，而不是实体的属性名：org-schema.sql 刻意避开 MySQL 关键字，
     * 用 `node_name` / `org_node_type` 而不是 `name` / `type`（写 `WHERE type = ...` 会得到
     * `Unknown column 'type'`——本用例第一版就是这么失败的）。这里把列名写成常量，
     * 将来 DDL 改名会让失败信息指向这里，而不是让读者以为是业务问题。
     */
    private fun namesInTenantTable(tenantId: Long, template: String): List<String> {
        val column = when (template) {
            "t_org_node" -> "node_name"
            "t_employee" -> "employee_name"
            else -> "name"
        }
        return MySqlTestSupport.queryStrings(dataSource, "SELECT $column FROM ${template}_$tenantId")
    }

    private fun MockHttpServletResponse.expect(expected: Int): MockHttpServletResponse {
        assertEquals(expected, status, "期望 HTTP $expected，实际 $status，响应：$contentAsString")
        return this
    }

    private fun MockHttpServletResponse.read(path: String): String =
        JsonPath.read<String>(contentAsString, path)

    /**
     * 读 JSON **布尔**（`$.data.platformAdmin` 这类）。
     *
     * 必须与 [read] 分开：`JsonPath.read` 返回的是**原生** `Boolean`，
     * 而 [read] 按 `String` 读 ⇒ 拿它读布尔会 `ClassCastException`
     * （不是在断言处失败，而是在读取处炸，报错信息完全看不出是哪个字段）。
     */
    private fun MockHttpServletResponse.readBoolean(path: String): Boolean =
        JsonPath.read(contentAsString, path)

    /**
     * 读 JSON **Long 字符串**（`$.data.tenantId` / `$.data.accountId` 这类 id）。
     *
     * 平台层已把 `Long` 统一序列化成字符串；这里转回 `Long` 是为了让断言保持
     * 领域测试数据的数值口径（"期望 9100001、实际 9100001"，而不是比较字符串）。
     */
    private fun MockHttpServletResponse.readLong(path: String): Long =
        JsonPath.read<String>(contentAsString, path).toLong()

    /** 读 JSON 数字数组（`$.data.workspaces[*].tenantId` 这类 id 列表）。 */
    private fun MockHttpServletResponse.readLongList(path: String): List<Long> =
        JsonPath.read<List<Any>>(contentAsString, path).map { it.toString().toLong() }

    /** 读 JSON 字符串数组（`$.authorities`、`$.data.reports[*].step` 这类）。 */
    private fun MockHttpServletResponse.readList(path: String): List<String> =
        JsonPath.read<List<String>>(contentAsString, path)

    /** 租户 id → 入驻案 id（进度查询用）。 */
    private val caseIds = mutableMapOf<Long, Long>()

    /** 手机号计数器（用例内唯一即可；不同租户可以复用同一个号，账号是平台级表）。 */
    private val phoneCounter = java.util.concurrent.atomic.AtomicInteger(
        (System.nanoTime() % 10_000).let { if (it < 0) -it else it }.toInt(),
    )

    private companion object {
        /**
         * 测试口令。
         *
         * 两条约束都来自真实实现，不是随手写的：
         * - 长度必须落在 `PasswordPolicy` 的 6~16 位之间（22 位的口令会被领域层拒绝，
         *   表现为一个看起来像业务失败的 400）；
         * - 必须是低熵的占位值：`secret-scan`（gitleaks 的 generic-api-key 规则）按**取值的信息熵**
         *   判断是否像凭据，形如随机串的高熵字面量会被报出来并让 CI 变红。
         */
        const val TEST_PASSWORD = "kmp3-it-pass-000"

        /**
         * 注册用验证码的**调试通用码**（`kmpc.identity.verification.mode=mock`）。
         *
         * 端到端测试刻意不绕过验证码：走真实端点 + 调试通道，
         * 这样"注册必须过验证码"这条约束连同它的失败路径都被真实覆盖，只有短信发送本身是假的。
         */
        const val UNIVERSAL_CODE = "000000"

        /** 内置租户管理员角色 code（`TenantAdminRoleProvisioner.TENANT_ADMIN_CODE`）。 */
        const val TENANT_ADMIN_ROLE_CODE = "tenant-admin"

        /**
         * 平台管理员角色 code（`PlatformRoleCodes.PLATFORM_ADMIN`）。
         *
         * 与租户角色是两回事：它**不落 `t_role`**、也不出现在任何租户的角色清单里，
         * 而是平台授权表 `p_platform_operator` 上的一行——因此"平台管理员"可以在
         * 任何租户之外成立（开租户时目标租户还不存在）。
         */
        const val PLATFORM_ADMIN_ROLE_CODE = "platform-admin"

        /**
         * 编号算式里的序号基数（5 位序号 ⇒ 每级乘 100000）。
         *
         * 与 `OrgNodeNumbering.SEQUENCE_BASE` / `EmployeeNumbering.SEQUENCE_BASE` 同值，
         * 但这里**刻意写字面量**：本用例断言的正是"id 的十进制形状"（租户号 + 5 位序号），
         * 引用生产常量会让"基数被改小/改大"这类回归在测试里跟着一起改而看不见。
         * 口径若真要变，`OrgNodeNumberingTest` / `EmployeeNumberingTest` 会先报红。
         */
        const val UNIT_SEQUENCE_BASE = 100_000L
    }
}
