package com.kmpc.identityaccess.testsupport

import com.jayway.jsonpath.JsonPath
import com.kmpc.contracts.port.TenantRoleProvisioningPort
import com.kmpc.contracts.port.PlatformOperatorDirectoryPort
import com.kmpc.identityaccess.application.account.RegisterAccountCmd
import com.kmpc.identityaccess.application.account.RegisterAccountHandler
import com.kmpc.identityaccess.application.account.SetAccountStatusCmd
import com.kmpc.identityaccess.application.account.ChangeAccountStatusHandler
import com.kmpc.identityaccess.application.port.JwtCodec
import com.kmpc.identityaccess.application.port.RoleRepository
import com.kmpc.identityaccess.application.port.RoleTemplateRepository
import com.kmpc.identityaccess.application.port.TokenRevocationPort
import com.kmpc.identityaccess.application.query.RoleCatalogQueryService
import com.kmpc.identityaccess.application.query.RoleTemplateQueryService
import com.kmpc.identityaccess.application.role.AdoptRoleTemplateHandler
import com.kmpc.identityaccess.application.role.ChangeRoleResourcesHandler
import com.kmpc.identityaccess.application.role.DefineRoleCmd
import com.kmpc.identityaccess.application.role.DefineRoleHandler
import com.kmpc.identityaccess.application.role.MigrateTenantRolesToTemplatesHandler
import com.kmpc.identityaccess.application.role.RestoreTenantRoleToTemplateHandler
import com.kmpc.identityaccess.application.role.RetireRoleHandler
import com.kmpc.identityaccess.application.role.ReviveRoleHandler
import com.kmpc.identityaccess.domain.platform.PlatformRoleCodes
import com.kmpc.identityaccess.domain.role.ResourceCatalog
import com.kmpc.identityaccess.domain.role.ResourceTree
import com.kmpc.identityaccess.infrastructure.catalog.PermissionResourceRegistrar
import com.kmpc.platform.persistence.tenant.TenantContext
import com.kmpc.platform.testing.MySqlTestSupport
import com.kmpc.platform.testing.TestTables
import com.kmpc.platform.testing.TestTenants
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.MediaType
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import javax.sql.DataSource
import kotlin.test.assertEquals

/**
 * identity-access 集成测试基座：真实 MySQL + 真实 Security 过滤器链 + 真实发件箱（禁 H2，ADR-0004）。
 * 每用例后断言模版表始终为空；除员工关系使用 [TestStaffDirectoryPort] 替身外，其余均为真实实现。
 * 详见 `docs/backend/design-notes/identity-access.md`。
 */
@SpringBootTest(classes = [IdentityAccessTestApplication::class])
@AutoConfigureMockMvc
abstract class IdentityAccessTestBase {

    @Autowired
    protected lateinit var dataSource: DataSource

    @Autowired
    protected lateinit var mockMvc: MockMvc

    @Autowired
    protected lateinit var tenantView: TestTenantViewPort

    @Autowired
    protected lateinit var staffDirectory: TestStaffDirectoryPort

    @Autowired
    protected lateinit var revocation: TokenRevocationPort

    /** 令牌编解码器：用例用它断言令牌的 `iat`/`exp`（TTL 的确定性断言，见 `AuthFlowIT`）。 */
    @Autowired
    protected lateinit var codec: JwtCodec

    @Autowired
    protected lateinit var registerAccountHandler: RegisterAccountHandler

    @Autowired
    protected lateinit var defineRoleHandler: DefineRoleHandler

    @Autowired
    protected lateinit var changeRoleResourcesHandler: ChangeRoleResourcesHandler

    /** TC1 采用模板（2026-10-03，S2）。 */
    @Autowired
    protected lateinit var adoptRoleTemplateHandler: AdoptRoleTemplateHandler

    /** PC5（租户侧）恢复为模板默认。 */
    @Autowired
    protected lateinit var restoreTenantRoleToTemplateHandler: RestoreTenantRoleToTemplateHandler

    /** TC4 退役角色（守卫用真实的 `StaffDirectoryPort.countActiveGrants` 替身）。 */
    @Autowired
    protected lateinit var retireRoleHandler: RetireRoleHandler

    /** TC5 重启角色。 */
    @Autowired
    protected lateinit var reviveRoleHandler: ReviveRoleHandler

    /**
     * MC1 存量角色迁移到模板引用（2026-10-04，S3）。
     *
     * 用例读它的**报告**（判定分布）与落库结果；它自己不做任何"提前判断"，
     * 因此"哪些角色该迁、哪些不该迁"的断言是真在测被测代码。
     */
    @Autowired
    protected lateinit var migrateTenantRolesToTemplatesHandler: MigrateTenantRolesToTemplatesHandler

    /**
     * 平台身份目录（**真实 Bean**：`PlatformOperatorDirectoryAdapter`，按 `p_platform_operator` 现查）。
     *
     * 总控侧端点的 403 断言用它证明"拒绝来自身份判定"，而不是来自别的偶然原因；
     * 夹具 [grantPlatformOperator] 写授权行之后，同一个 Bean 会立刻改口（因此断言里
     * "非运营"与"是运营"都能测到，不是靠替身）。
     */
    @Autowired
    protected lateinit var platformOperatorDirectory: PlatformOperatorDirectoryPort

    /**
     * 租户内置角色的开通端口（真实实现：按模板采用出引用态角色）。
     *
     * 安全用例用它造出**真实的内置角色状态**（教师角色等），而不是手工拼 SQL——
     * 手工拼 SQL 会把"开通路径到底建了什么"这件事从用例里漏掉。
     */
    @Autowired
    protected lateinit var tenantRoleProvisioningPort: TenantRoleProvisioningPort

    /** RM3 读服务（租户可见模板）。 */
    @Autowired
    protected lateinit var roleTemplateQueryService: RoleTemplateQueryService

    /** RM4 读服务（租户角色目录与有效权限）。 */
    @Autowired
    protected lateinit var roleCatalogQueryService: RoleCatalogQueryService

    /**
     * 角色仓储（真实 JPA 实现；用于读取落库后的聚合状态做断言）。
     *
     * 读它必须在租户上下文里（`t_role` 是租户分表）。
     */
    @Autowired
    protected lateinit var roleRepository: RoleRepository

    /**
     * 角色模板仓储（平台表 `p_role_template`）。
     *
     * 用例读**真实登记进表的模板行**（而不是构造替身）：涉及"登记 → 解析"接缝的断言
     * 只有这样才有效——构造替身会把登记器写错模板这件事一起mock掉。
     */
    @Autowired
    protected lateinit var roleTemplates: RoleTemplateRepository

    /**
     * 内存资源树（启动期构造、进程内不可变）。
     *
     * 断言 `AllTenantCodes` 形态的模板"会拿到哪些码"时用它现算期望值——
     * **不要**在用例里写死一份码清单：那会让"目录新增一条码"变成一次用例维护，
     * 而本片要证明的恰恰是"新增码零改动到达存量租户"。
     */
    @Autowired
    protected lateinit var resourceTree: ResourceTree

    @Autowired
    protected lateinit var changeAccountStatusHandler: ChangeAccountStatusHandler

    /** 资源登记器：每个用例前用它把 `p_resource` 恢复成代码声明的状态（见 `prepareSchemaAndState`）。 */
    @Autowired
    protected lateinit var permissionResourceRegistrar: PermissionResourceRegistrar

    @BeforeEach
    fun prepareSchemaAndState() {
        MySqlTestSupport.ensureTenantClones(dataSource, TestTables.IDENTITY_TEMPLATES, TestTables.identityTenantIds())
        MySqlTestSupport.ensureTenantClones(
            dataSource,
            TestTables.OUTBOX_TENANT_TEMPLATES,
            TestTables.identityTenantIds(),
        )
        MySqlTestSupport.deleteAll(dataSource, TENANT_TABLES)
        // 平台授权行必须在删账号**之前**清：它的删除范围是"按保留号段查出的账号 id"，
        // 账号一删就查不到任何 id，"授权没被清"会静默发生（下一轮测试里残留一行指向
        // 不存在账号的生效授权）。见 `deleteTestPlatformOperators` 的 KDoc。
        MySqlTestSupport.deleteTestPlatformOperators(dataSource)
        // 账号是**业务数据**、且 `p_account` 是平台表（与手工演示/开发数据同表）：
        // 只清保留号段的行，别把别人的账号删掉（曾经无差别清空，害得演示账号"莫名登录不上"）。
        MySqlTestSupport.deleteTestAccounts(dataSource)
        // `p_resource` 刻意**不清空**：它是代码定义的资源树、登记是幂等的（作用在主键上），
        // 整表清空会让正在运行的实例在重启前失去目录。
        //
        // 只删**旧模型的行**（`code` 是权限码形态、含冒号的）——它们是本模块改造前的产物，
        // 留着会让"节点条数"断言在用例之间漂移。
        //
        // ⚠️ **不能**用"不在本模块目录里的都删"来清场：那会把 org / staffing 声明的节点
        // （同一个库、可能来自正在运行的实例）一起删掉——本模块的类路径上没有它们的声明，
        // 因此无法判断"多出来的行是不是别人的"。判据只能落在**形态**上：
        // 新模型的节点标识是点分路径（`staff.employee`），旧模型的键是冒号三段权限码
        // （`staff:employee:read`），两者一眼可分。
        MySqlTestSupport.execute(
            dataSource,
            "DELETE FROM p_resource WHERE code LIKE '%:%'",
        )
        // 权限资源 CRUD 测试使用固定前缀；p_resource 是平台共享表，只清理本模块造的数据。
        MySqlTestSupport.execute(
            dataSource,
            "DELETE FROM p_resource WHERE code LIKE 'identity.role.test-%'",
        )
        // 测试造的 `MANUAL` 模板（总控后台维护的模板）随用例清掉：
        // `p_role_template` 是平台表，出厂模板由 `RoleTemplateRegistrar` 登记（幂等 upsert），
        // 只有 `source = 'MANUAL'` 的行是本模块用例造的，清它们不会碰到出厂声明。
        deleteManualTemplates()

        // 把 `p_resource` 恢复成**代码声明的状态**（2026-10-03）：
        // 本模块的目录是"内存里的声明树 + 表里的投影"两处事实，而扮演"目录消费者"的用例
        // （`PermissionResourceRegistrarIT` 用自己的树调 `register()`）会把**不在自己声明里的
        // CODE 行标退役**——那包括 staffing 的节点。而 identity 的出厂声明（教师模板的最小集）
        // 正是按 staffing 的 `staff.employee` 节点取的码，于是"表里的节点被退役"会让
        // 角色定义报"权限码不在目录内：[staff:employee:list]"，且**是否复现取决于测试类的执行顺序**
        // （实测踩过）。每个用例前重跑一次登记器，把两处事实对齐：登记是幂等的，代价是 6 行的批量 upsert。
        permissionResourceRegistrar.register()

        TenantContext.clear()
        tenantView.reset()
        tenantView.activate(TestTenants.IDENTITY_A, TestTenants.IDENTITY_B)
        staffDirectory.reset()
    }

    @AfterEach
    fun assertTemplatesUntouched() {
        TenantContext.clear()
        // 模版表必须始终为空：任何一行都说明有写入漏过了租户改写（表级隔离的核心断言）
        MySqlTestSupport.assertTemplatesEmpty(dataSource, TestTables.IDENTITY_TEMPLATES)
        MySqlTestSupport.assertTemplatesEmpty(dataSource, TestTables.OUTBOX_TENANT_TEMPLATES)
    }

    // ── 模板造数（MANUAL 模板） ─────────────────────────────────────────────

    /**
     * 造一个 `source = MANUAL` 的**显式码**模板（总控后台维护的模板），返回它的模板标识。
     *
     * ## 为什么需要它
     *
     * 出厂模板（`source = BUILTIN`）采用出来的角色是**内置角色**：本体不可退役（AD-6）。
     * 而"退役 → 重启"这条路是存在的（UC-T-04/05），它只能发生在**采用 MANUAL 模板**或
     * **租户自建**的角色上。因此凡是测"采用 + 退役"组合的用例都必须有一个 MANUAL 模板，
     * 否则测的就只是"内置角色退不掉"这一条（另一种规则）。
     *
     * 插入是**直接写平台表**（`p_role_template` / `p_role_template_resource`）：
     * 总控侧的定义命令（UC-P-01）需要**平台层能力码**（`platform:role-template:manage` 等），
     * 而那一组码今天还没进资源目录（SD-3）⇒ 没有任何账号能持有它们（`BindablePermissions`
     * 只允许绑定目录里真实存在的码，租户角色更是永远绑不上平台层码），因此这里只能构造数据。
     * （"平台管理员"已落地，但它给的是**租户层全集 + 已接线的平台层码**，
     *   而模板 CRUD 的码尚未声明——那是另一件事，见 `ResourceCatalog` 的 KDoc。）
     * 清理由 [deleteManualTemplates] 在每个用例开始时兜底。
     *
     * @param codes 模板声明的显式码；必须是目录里存在的**租户层**码（T-INV-5 的现算校验会查目录）
     */
    protected fun insertManualTemplate(
        templateCode: String,
        roleCode: String,
        codes: Set<String>,
        retainedCodes: Set<String> = emptySet(),
        name: String = "总控定义的租户角色",
    ): String {
        MySqlTestSupport.execute(
            dataSource,
            """
            INSERT INTO p_role_template
                (template_code, role_code, name, description, tier, tenant_usable, tenant_customizable,
                 is_assignable, source, status, code_set_kind, registered_at, retired_at)
            VALUES
                ('$templateCode', '$roleCode', '$name', '测试用 MANUAL 模板', 'TENANT', b'1', b'1',
                 b'1', 'MANUAL', 'ACTIVE', 'EXPLICIT', NOW(6), NULL)
            """.trimIndent(),
        )
        codes.forEach { code ->
            MySqlTestSupport.execute(
                dataSource,
                "INSERT INTO p_role_template_resource (template_code, resource_code) VALUES ('$templateCode', '$code')",
            )
        }
        retainedCodes.forEach { code ->
            MySqlTestSupport.execute(
                dataSource,
                "INSERT INTO p_role_template_retained (template_code, resource_code) VALUES ('$templateCode', '$code')",
            )
        }
        return templateCode
    }

    /** 清掉用例造的 MANUAL 模板（含码行与保留码行；子表先删）。 */
    protected fun deleteManualTemplates() {
        MySqlTestSupport.execute(
            dataSource,
            "DELETE r FROM p_role_template_resource r JOIN p_role_template t ON t.template_code = r.template_code " +
                "WHERE t.source = 'MANUAL'",
        )
        MySqlTestSupport.execute(
            dataSource,
            "DELETE r FROM p_role_template_retained r JOIN p_role_template t ON t.template_code = r.template_code " +
                "WHERE t.source = 'MANUAL'",
        )
        MySqlTestSupport.execute(dataSource, "DELETE FROM p_role_template WHERE source = 'MANUAL'")
    }

    // ── HTTP 辅助 ───────────────────────────────────────────────────────────

    /**
     * POST 一个 JSON 请求。
     *
     * [tenantId] 会写成 `X-Tenant-Id` 请求头——认证模型切换后**这是唯一的租户来源**
     * （令牌不再携带租户）。带 null 表示"账号级请求"（不带工作空间）。
     */
    protected fun postJson(
        path: String,
        body: String,
        accessToken: String? = null,
        tenantId: Long? = null,
    ): MockHttpServletResponse {
        val request: MockHttpServletRequestBuilder = post(path)
            .contentType(MediaType.APPLICATION_JSON)
            .content(body)
        if (accessToken != null) request.header("Authorization", "Bearer $accessToken")
        if (tenantId != null) request.header(TENANT_HEADER, tenantId)
        return mockMvc.perform(request).andReturn().response
    }

    protected fun getJson(
        path: String,
        accessToken: String? = null,
        tenantId: Long? = null,
    ): MockHttpServletResponse {
        val request: MockHttpServletRequestBuilder = get(path)
        if (accessToken != null) request.header("Authorization", "Bearer $accessToken")
        if (tenantId != null) request.header(TENANT_HEADER, tenantId)
        return mockMvc.perform(request).andReturn().response
    }

    /**
     * 注册并返回账号 id（直接走应用层，绕开 HTTP，便于其它用例造数据）。
     *
     * 注册是**平台级**动作（认证模型切换后不再需要租户），因此这里没有 `tenantId` 参数：
     * 账号与租户的关系由后续的"员工关系"建立（[TestStaffDirectoryPort.employ]）。
     */
    protected fun register(
        phone: String,
        password: String = DEFAULT_PASSWORD,
        verificationCode: String = UNIVERSAL_CODE,
        email: String? = null,
    ): Long = registerAccountHandler.handle(
        RegisterAccountCmd(
            phone = phone,
            verificationCode = verificationCode,
            rawPassword = password,
            email = email,
        ),
    ).accountId

    /** HTTP 注册并返回账号 id。 */
    protected fun registerViaApi(
        phone: String,
        password: String = DEFAULT_PASSWORD,
        verificationCode: String = UNIVERSAL_CODE,
    ): Long {
        val response = postJson("/api/auth/register", registerBody(phone, password, verificationCode))
        assertEquals(200, response.status, "注册应成功，响应：${response.contentAsString}")
        return readLong(response, "$.data.accountId")
    }

    /** HTTP 登录并返回响应（需要断言状态码的用例用它）。 */
    protected fun login(
        phone: String,
        password: String = DEFAULT_PASSWORD,
    ): MockHttpServletResponse = postJson("/api/auth/login", loginBody(phone, password))

    /** HTTP 登录并返回访问令牌（断言失败信息更友好的快捷方式）。 */
    protected fun loginAccessToken(
        phone: String,
        password: String = DEFAULT_PASSWORD,
    ): String {
        val response = login(phone, password)
        assertEquals(200, response.status, "登录应成功，响应：${response.contentAsString}")
        return readString(response, "$.data.accessToken")
    }

    /**
     * 造一个"在租户 A 有员工关系、且持有 `identity:account:read` 角色"的账号。
     *
     * 三步都是**真实实现**（只有员工关系本身是替身）：注册账号（真实）→
     * 定义角色（真实 `t_role`/`t_role_resource`）→ 登记员工关系（替身 staffing）。
     */
    protected fun seedAccountWithReadPermission(
        tenantId: Long = TestTenants.IDENTITY_A,
        phone: String = DEFAULT_PHONE,
        roleCode: String = "READER",
        employeeId: Long = numberedId(TestTenants.IDENTITY_A, FIRST_EMPLOYEE_SEQUENCE),
    ): Long {
        val accountId = register(phone)
        TenantContext.runWith(tenantId) {
            defineRoleHandler.handle(
                DefineRoleCmd(
                    name = "只读者",
                    code = roleCode,
                    localResourceCodes = setOf(ResourceCatalog.IDENTITY_ACCOUNT.permissionCode!!),
                ),
            )
        }
        staffDirectory.employ(
            accountId = accountId,
            tenantId = tenantId,
            employeeId = employeeId,
            roleCodes = setOf(roleCode),
        )
        return accountId
    }

    /**
     * 禁用账号（走应用层，用于验证"禁用后拒绝登录"）。
     *
     * 账号是平台级对象，因此禁用**不需要租户**（认证模型切换后的口径）。
     */
    protected fun disable(accountId: Long) {
        changeAccountStatusHandler.handle(
            SetAccountStatusCmd(accountId = accountId, disabled = true, operatorId = OPERATOR_ACCOUNT_ID, reason = "测试"),
        )
    }

    // ── 数据库断言辅助 ──────────────────────────────────────────────────────

    /**
     * 平台发件箱里的事件类型（按写入顺序）。
     *
     * 账号事件（E1/E2/E5）在认证模型切换后是**平台事件**：账号是平台级对象，
     * 注册/改密/禁用都发生在"没有租户"的语境里，事件因此写 `p_outbox_event`。
     * 租户事件（角色目录的 E-role-*）仍写 `t_outbox_event_<tenantId>`。
     */
    protected fun platformOutboxEventTypes(): List<String> =
        MySqlTestSupport.queryStrings(dataSource, "SELECT event_type FROM p_outbox_event ORDER BY created_at, event_id")

    /** 平台发件箱里某类事件的条数。 */
    protected fun platformOutboxCount(eventType: String): Long =
        MySqlTestSupport.count(dataSource, "p_outbox_event", "event_type = '$eventType'")

    /** 某租户发件箱里的事件类型（按写入顺序）。 */
    protected fun outboxEventTypes(tenantId: Long): List<String> =
        MySqlTestSupport.queryStrings(dataSource, "SELECT event_type FROM t_outbox_event_$tenantId ORDER BY created_at, event_id")

    /** 某租户发件箱里某类事件的条数。 */
    protected fun outboxCount(tenantId: Long, eventType: String): Long =
        MySqlTestSupport.count(dataSource, "t_outbox_event_$tenantId", "event_type = '$eventType'")

    protected fun countRows(table: String, where: String = "1 = 1"): Long =
        MySqlTestSupport.count(dataSource, table, where)

    // ── 平台管理员夹具（2026-10-04） ─────────────────────────────────────────

    /**
     * 把账号登记为**平台管理员**（`p_platform_operator` 插入一行生效授权）。
     *
     * ## 为什么用 SQL 而不是走某个应用服务
     *
     * 生产里**没有**授予平台管理员的写入路径（只有运维 SQL，见
     * `PlatformOperatorRepository` 的 KDoc：任何"授予平台管理员"的接口本身都需要一个
     * 比平台管理员更强的身份来把关，而那个身份不存在）。用例如果走一个测试专用的应用服务，
     * 那个服务在生产里不存在，"授权怎么产生"这件事就没有被真实地建模。
     * 走 SQL 顺带把**列名与类型**钉住：DDL 与实体漂移会在这里直接报错。
     *
     * `id` 用 `accountId`：雪花 id 的人工替身，只要全局唯一即可（RUNBOOK 的手工插入
     * 用的是同一个办法，理由也相同——运维手上只有账号 id）。
     */
    protected fun grantPlatformOperator(
        accountId: Long,
        roleCode: String = PlatformRoleCodes.PLATFORM_ADMIN,
    ) {
        MySqlTestSupport.execute(
            dataSource,
            "INSERT INTO p_platform_operator " +
                "(id, account_id, role_code, enabled, granted_at, granted_by_account_id, remark, " +
                " opt_created_at, opt_modified_at, opt_version, opt_deleted) " +
                "VALUES ($accountId, $accountId, '$roleCode', b'1', UTC_TIMESTAMP(), NULL, '测试夹具', " +
                " ${System.currentTimeMillis()}, ${System.currentTimeMillis()}, 0, 0)",
        )
    }

    /**
     * 撤销平台管理员（`enabled = 0`，**保留行**做审计）。
     *
     * 刻意不是 `DELETE`：撤销与"从未授予"是两件事，而"撤销立刻生效"这条断言
     * 必须验证的是前者——删行会让"撤销"与"数据从没写对"这两种情况看起来一样。
     */
    protected fun revokePlatformOperator(accountId: Long) {
        MySqlTestSupport.execute(
            dataSource,
            "UPDATE p_platform_operator SET enabled = b'0' WHERE account_id = $accountId AND enabled = b'1'",
        )
    }

    // ── JSON 辅助（不引入 Jackson 依赖，避免与生产映射绑死） ─────────────────

    protected fun loginBody(phone: String, password: String): String =
        """{"phone":"$phone","password":"$password"}"""

    protected fun registerBody(
        phone: String,
        password: String,
        verificationCode: String = UNIVERSAL_CODE,
    ): String = """{"phone":"$phone","verificationCode":"$verificationCode","password":"$password"}"""

    /** 读取响应 JSON 里的字段（泛型由调用方决定，避免为每种类型写一个 helper）。 */
    protected fun <T> read(response: MockHttpServletResponse, path: String): T =
        JsonPath.read(response.contentAsString, path)

    protected fun readString(response: MockHttpServletResponse, path: String): String =
        read(response, path)

    protected fun readList(response: MockHttpServletResponse, path: String): List<String> =
        read(response, path)

    /**
     * 读取 JSON 里的**Long 字符串 id**。
     *
     * 平台层已把 `Long` 统一序列化成字符串；这里转回 `Long`，让断言继续使用
     * 领域测试数据的数值口径。
     */
    protected fun readLong(response: MockHttpServletResponse, path: String): Long =
        read<String>(response, path).toLong()

    /** 读取 JSON 里的 Long 字符串 id 数组（同上，逐个归一化为 Long）。 */
    protected fun readLongList(response: MockHttpServletResponse, path: String): List<Long> =
        read<List<Any>>(response, path).map { it.toString().toLong() }

    protected companion object {

        /**
         * 合法测试手机号，落在**保留号段** `1399999xxxx`（见 [MySqlTestSupport.TEST_PHONE_PREFIX]）。
         *
         * 原先用 `13800000000`：那是普通号段，而按号段清理账号时"测试号"与"别人的号"必须可区分，
         * 否则要么删掉别人的账号、要么把别人的账号算进"测试账号数"。
         */
        const val DEFAULT_PHONE = "13999990001"

        /** 合法测试口令（满足 PasswordPolicy 的 6~16 位）。 */
        const val DEFAULT_PASSWORD = "km3-test-pw"

        /**
         * 禁用账号的操作者（平台运营）账号 id。
         *
         * 账号 id 是 `bigint` 主键，原先的占位值 `"ops-1"` 不再成立；
         * 用例只关心"操作者被原样带进 E5"，与编号规则无关。
         */
        const val OPERATOR_ACCOUNT_ID = 9001L

        /** 租户里第一名员工的序号（员工 id = `租户 id(7) + 5 位序号`）。 */
        const val FIRST_EMPLOYEE_SEQUENCE = 1

        /**
         * 调试用验证码通道的通用码（测试配置里 `kmpc.identity.verification.mode=mock`）。
         *
         * 测试刻意走**调试通道**而不是替身端口：这样"注册必须过验证码"这条约束
         * 连同它的失败路径（码不对 ⇒ 400）都被真实覆盖，只有短信发送本身是假的。
         */
        const val UNIVERSAL_CODE = "000000"

        /** 工作空间请求头（与 `JwtAuthenticationFilter.TENANT_HEADER` 一致）。 */
        const val TENANT_HEADER = "X-Tenant-Id"

        /**
         * 测试间清场的表：**租户分表**（模版表 + 测试租户 9xxxxx 的分表）+ 发件箱相关表。
         *
         * 刻意不含平台表 `p_account` / `p_resource`：前者是业务数据（按保留号段清，
         * 见 [MySqlTestSupport.deleteTestAccounts]），后者是代码定义的目录（根本不需要清）。
         */
        val TENANT_TABLES: List<String> = TestTables.identityTenantTables() +
            TestTables.templatesWithClones(TestTables.OUTBOX_TENANT_TEMPLATES, TestTables.identityTenantIds()) +
            TestTables.OUTBOX_PLATFORM_TABLES
    }
}

/**
 * 测试夹具的"租户号 + 5 位序号"编号：`租户 id(7) × 100000 + 序号`。
 *
 * 组织侧的单位 id（`OrgNodeNumbering.unitId`）与 staffing 的员工 id
 * （`EmployeeNumbering.employeeId`）是**同构**的算术规则，因此一个函数覆盖本模块用到的两种夹具。
 *
 * ## 为什么在这里复述规则，而不是直接调用那两个编号函数
 *
 * 本模块的**编译期看不到** org-structure 与 staffing：组织与员工目录都是经
 * `StructureQueryPort` / `StaffDirectoryPort` 的**替身**提供的，夹具值只是喂给替身的普通数据。
 * 而 id 已是 `bigint`——原先 `"$tenantId" + "00001"` 那种字符串拼接既不再成立，
 * 也不该散落成各处字面值。规则因此收敛到这一处：用例写 `numberedId(租户, 序号)`，
 * 读起来与 `EmployeeNumbering.employeeId(租户, 序号)` 一致。
 *
 * 若将来本模块的测试能依赖到那两个上下文（或编号规则上提到共享模块），
 * 这里应当直接换成对它们的调用，本函数随之删除。
 */
internal fun numberedId(tenantId: Long, sequence: Int): Long = tenantId * 100_000L + sequence
