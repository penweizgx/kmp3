package com.kmpc.identityaccess.api

import com.kmpc.contracts.vo.TenantStatus
import com.kmpc.identityaccess.application.port.TokenType
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.identityaccess.testsupport.IdentityAccessTestBase
import com.kmpc.identityaccess.testsupport.IdentityEventTypes
import com.kmpc.identityaccess.testsupport.numberedId
import com.kmpc.platform.testing.MySqlTestSupport
import com.kmpc.platform.testing.TestTenants
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletResponse
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * 认证全链路集成测试（真实 MySQL + 真实 Spring Security 过滤器链）。
 *
 * ## 2026-09-18 认证模型切换后的旅程（用例就是按这条旅程组织的）
 *
 * ```
 * 注册（手机号 + 验证码 + 口令，平台级）
 *   → 登录（拿到令牌 + **可进入的工作空间清单**）
 *   → 客户端选定租户，后续请求带 X-Tenant-Id
 *   → 过滤器校验"该账号在本租户有有效员工关系" + 现算权限码
 *   → 受 @PreAuthorize 保护的端点放行/拒绝
 * ```
 *
 * 与切换前的关键差别（也是本文件重点覆盖的）：
 * - 令牌**不带**租户与权限码，因此"换租户"不用重新登录；
 * - 权限**每请求现算**，因此撤角色/离职**立刻生效**（旧模型要等令牌过期）；
 * - 没有员工关系的账号**进不了**租户（403），哪怕它持有合法令牌。
 */
class AuthFlowIT : IdentityAccessTestBase() {

    @Test
    fun `注册写入账号并同事务记录平台事件 E1`() {
        val accountId = registerViaApi(DEFAULT_PHONE)

        assertTrue(accountId > 0, "账号 id 应由雪花生成器给出（bigint 主键，正数编号）")
        assertEquals(1, countRows("p_account", "phone = '$DEFAULT_PHONE'"))
        // AD-3：事件与业务状态同事务写入**平台**发件箱（账号是平台级对象，注册没有租户语境）
        assertEquals(listOf(IdentityEventTypes.ACCOUNT_REGISTERED), platformOutboxEventTypes())
        assertEquals(1, platformOutboxCount(IdentityEventTypes.ACCOUNT_REGISTERED))
        // 租户发件箱不得出现账号事件（写错通道 = 事件只被某一个租户看到）
        assertEquals(0, outboxEventTypes(TestTenants.IDENTITY_A).size)
    }

    @Test
    fun `注册必须过验证码——码不对返回 400 且不落账号`() {
        val response = postJson("/api/auth/register", registerBody(DEFAULT_PHONE, DEFAULT_PASSWORD, "999999"))

        assertEquals(400, response.status, response.contentAsString)
        assertEquals(0, countTestAccounts(), "验证码不通过时不得创建账号")
    }

    @Test
    fun `登录返回可进入的工作空间清单，且令牌不携带租户与权限码`() {
        val accountId = seedAccountWithReadPermission(TestTenants.IDENTITY_A, DEFAULT_PHONE)

        val response = login(DEFAULT_PHONE)
        assertEquals(200, response.status, response.contentAsString)
        assertTrue(readString(response, "$.data.accessToken").isNotBlank())
        assertTrue(readString(response, "$.data.refreshToken").isNotBlank())
        assertEquals("Bearer", readString(response, "$.data.tokenType"))
        assertTtlExactly(response, expectedAccessTtlSeconds = 900, expectedRefreshTtlSeconds = 1209600)
        assertEquals(accountId, readLong(response, "$.data.accountId"))

        // 工作空间 = 该账号的**有效员工关系**（产品口径：单个直接进、多个由用户选择）
        assertEquals(1, readLongList(response, "$.data.workspaces[*].tenantId").size)
        assertEquals(TestTenants.IDENTITY_A, readLong(response, "$.data.workspaces[0].tenantId"))
        assertEquals(
            numberedId(TestTenants.IDENTITY_A, FIRST_EMPLOYEE_SEQUENCE),
            readLong(response, "$.data.workspaces[0].employeeId"),
            "工作空间里回显的是员工目录给出的员工 id（租户 id + 5 位员工序号）",
        )
        assertEquals("测试员工", readString(response, "$.data.workspaces[0].employeeName"))

        // 令牌里没有租户、也没有权限码（这是"每请求现算"的前提）
        val claims = codec.verify(readString(response, "$.data.accessToken"), TokenType.ACCESS)
        assertEquals(accountId.toString(), claims.subject, "令牌主体是账号 id 的十进制（jti 之外没有别的身份声明）")
        assertEquals(900, Duration.between(claims.issuedAt, claims.expiresAt).seconds)
    }

    @Test
    fun `带 X-Tenant-Id 访问时权限码来自员工角色`() {
        val accountId = seedAccountWithReadPermission(TestTenants.IDENTITY_A, DEFAULT_PHONE)
        val token = loginAccessToken(DEFAULT_PHONE)

        // 不带请求头：账号级端点可用，但没有租户身份、没有权限码
        val withoutTenant = getJson("/api/identity/me", token)
        assertEquals(200, withoutTenant.status, withoutTenant.contentAsString)
        assertEquals(null, read<String?>(withoutTenant, "$.data.currentTenant"))
        assertEquals(emptyList<String>(), readList(withoutTenant, "$.data.authorities"))

        // 带请求头：员工关系通过 ⇒ 拿到该租户身份与角色展开出的权限码
        val withTenant = getJson("/api/identity/me", token, tenantId = TestTenants.IDENTITY_A)
        assertEquals(200, withTenant.status, withTenant.contentAsString)
        assertEquals(accountId, readLong(withTenant, "$.data.accountId"))
        assertEquals(TestTenants.IDENTITY_A, readLong(withTenant, "$.data.currentTenant.tenantId"))
        assertEquals(
            numberedId(TestTenants.IDENTITY_A, FIRST_EMPLOYEE_SEQUENCE),
            readLong(withTenant, "$.data.currentTenant.employeeId"),
        )
        assertEquals(listOf("identity:account:read"), readList(withTenant, "$.data.authorities"))
        // 响应永远不得出现口令哈希
        assertTrue(!withTenant.contentAsString.contains("\$2a\$"), "响应泄露了口令哈希：${withTenant.contentAsString}")
    }

    @Test
    fun `没有员工关系的账号进不了租户——403 且不建立租户上下文`() {
        registerViaApi(DEFAULT_PHONE)
        val token = loginAccessToken(DEFAULT_PHONE)

        val response = getJson("/api/identity/me", token, tenantId = TestTenants.IDENTITY_A)
        assertEquals(400, response.status, response.contentAsString)
        assertEquals(ErrorCode.TENANT_ACCESS_DENIED.code, read<Int>(response, "$.code"), response.contentAsString)
    }

    @Test
    fun `租户非 ACTIVE 时拒绝进入（哪怕员工关系存在）`() {
        seedAccountWithReadPermission(TestTenants.IDENTITY_A, DEFAULT_PHONE)
        val token = loginAccessToken(DEFAULT_PHONE)

        tenantView.put(TestTenants.IDENTITY_A, TenantStatus.SUSPENDED)
        assertEquals(400, getJson("/api/identity/me", token, tenantId = TestTenants.IDENTITY_A).status)

        tenantView.put(TestTenants.IDENTITY_A, null)
        assertEquals(400, getJson("/api/identity/me", token, tenantId = TestTenants.IDENTITY_A).status)
    }

    /**
     * **撤权与离职立刻生效**（认证模型切换的核心收益）。
     *
     * 旧模型把权限码写进令牌，撤权要等令牌过期（≤15 分钟）才生效——本用例用**同一个令牌**
     * 断言"撤掉角色后立刻 403、解除员工关系后立刻 403"，这条在旧模型下必然失败。
     */
    @Test
    fun `撤角色与解除员工关系都立刻生效——同一个令牌无需重签`() {
        val accountId = seedAccountWithReadPermission(TestTenants.IDENTITY_A, DEFAULT_PHONE)
        val token = loginAccessToken(DEFAULT_PHONE)

        assertEquals(200, getJson("/api/identity/me", token, tenantId = TestTenants.IDENTITY_A).status)

        // ① 撤掉角色：仍然进得了租户，但权限码为空 ⇒ 受权限保护的端点拒绝
        staffDirectory.replaceRoles(accountId, TestTenants.IDENTITY_A, emptySet())
        val afterRevoke = getJson("/api/identity/me", token, tenantId = TestTenants.IDENTITY_A)
        assertEquals(200, afterRevoke.status, "进租户看的是员工关系，不是角色")
        assertEquals(emptyList<String>(), readList(afterRevoke, "$.data.authorities"))

        // ② 解除员工关系（等价于离职）：连租户都进不去了
        staffDirectory.remove(accountId, TestTenants.IDENTITY_A)
        assertEquals(400, getJson("/api/identity/me", token, tenantId = TestTenants.IDENTITY_A).status)
    }

    @Test
    fun `一个账号可进多个租户——换租户不需要重新登录`() {
        val accountId = register(DEFAULT_PHONE)
        staffDirectory.employ(accountId, TestTenants.IDENTITY_A, numberedId(TestTenants.IDENTITY_A, 1))
        staffDirectory.employ(accountId, TestTenants.IDENTITY_B, numberedId(TestTenants.IDENTITY_B, 2))

        val session = login(DEFAULT_PHONE)
        assertEquals(200, session.status, session.contentAsString)
        assertEquals(
            listOf(TestTenants.IDENTITY_A, TestTenants.IDENTITY_B),
            readLongList(session, "$.data.workspaces[*].tenantId"),
            "工作空间清单必须覆盖该账号的全部有效员工关系",
        )

        // 同一个令牌在两个租户下都可用：租户由请求头决定，不在令牌里
        val token = readString(session, "$.data.accessToken")
        assertEquals(200, getJson("/api/identity/me", token, tenantId = TestTenants.IDENTITY_A).status)
        assertEquals(200, getJson("/api/identity/me", token, tenantId = TestTenants.IDENTITY_B).status)
    }

    @Test
    fun `无令牌访问受保护端点返回 401`() {
        val response = getJson("/api/identity/me")
        assertEquals(401, response.status, "未认证应是 401（而不是 403）")
    }

    @Test
    fun `刷新令牌不能当访问令牌使用`() {
        seedAccountWithReadPermission(TestTenants.IDENTITY_A, DEFAULT_PHONE)
        val refreshToken = readString(login(DEFAULT_PHONE), "$.data.refreshToken")

        val response = getJson("/api/identity/me", refreshToken)
        assertEquals(401, response.status, "令牌类型的校验必须在过滤器里生效（401 = 没有可用凭据）")
    }

    @Test
    fun `刷新即轮换，旧刷新令牌立即失效`() {
        seedAccountWithReadPermission(TestTenants.IDENTITY_A, DEFAULT_PHONE)
        val first = login(DEFAULT_PHONE)
        val oldRefresh = readString(first, "$.data.refreshToken")

        val refreshed = postJson("/api/auth/refresh", """{"refreshToken":"$oldRefresh"}""")
        assertEquals(200, refreshed.status, refreshed.contentAsString)
        val newRefresh = readString(refreshed, "$.data.refreshToken")
        assertNotEquals(oldRefresh, newRefresh, "刷新必须轮换，不得复用旧令牌")

        // 旧刷新令牌立即不可用（否则泄漏的令牌可以一直续期）
        val replay = postJson("/api/auth/refresh", """{"refreshToken":"$oldRefresh"}""")
        assertEquals(400, replay.status, replay.contentAsString)
        assertEquals(ErrorCode.INVALID_REFRESH_TOKEN.code, read(replay, "$.code"))

        // 新刷新令牌仍然可用
        assertEquals(200, postJson("/api/auth/refresh", """{"refreshToken":"$newRefresh"}""").status)
    }

    @Test
    fun `刷新会带上最新的工作空间清单`() {
        val accountId = seedAccountWithReadPermission(TestTenants.IDENTITY_A, DEFAULT_PHONE)
        val session = login(DEFAULT_PHONE)
        val refreshToken = readString(session, "$.data.refreshToken")

        // 刷新期间新增了一个租户的员工关系：刷新后的清单必须包含它
        staffDirectory.employ(accountId, TestTenants.IDENTITY_B, numberedId(TestTenants.IDENTITY_B, 1))
        val refreshed = postJson("/api/auth/refresh", """{"refreshToken":"$refreshToken"}""")

        assertEquals(200, refreshed.status, refreshed.contentAsString)
        assertEquals(
            listOf(TestTenants.IDENTITY_A, TestTenants.IDENTITY_B),
            readLongList(refreshed, "$.data.workspaces[*].tenantId"),
        )
    }

    @Test
    fun `登出后刷新令牌被吊销`() {
        seedAccountWithReadPermission(TestTenants.IDENTITY_A, DEFAULT_PHONE)
        val session = login(DEFAULT_PHONE)
        val accessToken = readString(session, "$.data.accessToken")
        val refreshToken = readString(session, "$.data.refreshToken")

        val logout = postJson("/api/auth/logout", """{"refreshToken":"$refreshToken"}""", accessToken)
        assertEquals(200, logout.status, logout.contentAsString)

        // 吊销集生效：该刷新令牌再也换不到新令牌
        val replay = postJson("/api/auth/refresh", """{"refreshToken":"$refreshToken"}""")
        assertEquals(400, replay.status, replay.contentAsString)
        assertEquals(ErrorCode.INVALID_REFRESH_TOKEN.code, read(replay, "$.code"))

        // 登出幂等：重复登出不报错（避免客户端重试反而失败）
        // 统一返回体后登出不再是 204（204 没有 body，外壳会出现例外）：200 + {code:0,data:null,msg:"ok"}
        assertEquals(200, postJson("/api/auth/logout", """{"refreshToken":"$refreshToken"}""", accessToken).status)
    }

    @Test
    fun `禁用账号后无法登录也无法刷新`() {
        val accountId = seedAccountWithReadPermission(TestTenants.IDENTITY_A, DEFAULT_PHONE)
        val session = login(DEFAULT_PHONE)
        val refreshToken = readString(session, "$.data.refreshToken")

        disable(accountId)

        // 400 + AUTHENTICATION_FAILED：状态码归类收口后 401 只表示"没有可用凭据"，
        // 认证的**具体**原因（口令错 / 账号不存在 / 账号被禁用）是 400 业务码，
        // 而且三者共用同一个码与文案——防手机号枚举。
        val login = login(DEFAULT_PHONE)
        assertEquals(400, login.status, login.contentAsString)
        assertEquals(ErrorCode.AUTHENTICATION_FAILED.code, read(login, "$.code"))

        // Phase 4.5 起，禁用账号会在事务提交后立即写入账号级刷新令牌吊销时刻，
        // 因此刷新请求在 Verify 阶段即以 INVALID_REFRESH_TOKEN（10007）拒绝，重新启用后旧令牌仍不可用。
        val refresh = postJson("/api/auth/refresh", """{"refreshToken":"$refreshToken"}""")
        assertEquals(400, refresh.status, refresh.contentAsString)
        assertEquals(ErrorCode.INVALID_REFRESH_TOKEN.code, read(refresh, "$.code"))
    }

    @Test
    fun `口令错误与账号不存在都返回 400 加同一个业务码且文案一致`() {
        registerViaApi(DEFAULT_PHONE)

        val wrongPassword = login(DEFAULT_PHONE, password = "wrong-password")
        assertEquals(400, wrongPassword.status, wrongPassword.contentAsString)

        // 手机号取值仍在**保留号段** `1399999xxxx` 内：开发库=测试库，取一个"看起来普通"的号码
        // 有可能恰好是别处注册过的真实账号，这条用例就会因为"账号其实存在"而失败（假失败）。
        val unknownAccount = login("13999990000")
        assertEquals(400, unknownAccount.status, unknownAccount.contentAsString)

        // 两条路径的响应体不得可区分，否则可以枚举出"哪些手机号已注册"
        assertEquals(wrongPassword.contentAsString, unknownAccount.contentAsString)
    }

    @Test
    fun `注册时手机号已存在返回 400`() {
        registerViaApi(DEFAULT_PHONE)

        val duplicate = postJson("/api/auth/register", registerBody(DEFAULT_PHONE, DEFAULT_PASSWORD))
        assertEquals(400, duplicate.status, duplicate.contentAsString)
        assertEquals(1, countTestAccounts(), "只数保留号段里的测试账号：开发库里别人的账号不算")
    }

    @Test
    fun `注册时手机号格式不合法返回 400`() {
        val response = postJson("/api/auth/register", registerBody("12345", DEFAULT_PASSWORD))
        assertEquals(400, response.status, response.contentAsString)
        assertEquals(0, countTestAccounts(), "只数保留号段里的测试账号：开发库里别人的账号不算")
    }

    /** 保留号段里的测试账号数（见 `MySqlTestSupport.deleteTestAccounts` 的 KDoc）。 */
    private fun countTestAccounts(): Long =
        countRows("p_account", "phone LIKE '${MySqlTestSupport.TEST_PHONE_PREFIX}%'")

    @Test
    fun `放行清单里的路径不会被安全链拦成 401`() {
        // /actuator/health 在放行清单内：编排系统（CI 打包冒烟、K8s 探针）在"还没有任何账号"时就要调用它。
        // 本模块测试不含 actuator 依赖，因此这里只断言"没被安全链拦下"（200 或 404 都说明放行生效）。
        val response = getJson("/actuator/health")
        assertNotEquals(401, response.status, "放行清单失效：${response.status}")
        assertNotEquals(403, response.status, "放行清单失效：${response.status}")
    }

    /**
     * 令牌 TTL 的断言分两层，这是刻意的：
     *
     * 1. **精确层**：直接解令牌的 `iat`/`exp`（同一次签发里算出来的两个时刻），
     *    `exp - iat` 必须**正好**等于配置的 TTL。这层是确定性的，不受测试耗时影响，
     *    因此能真正钉住"配置被误改成 10 分钟/14 天"这类回归。
     * 2. **容差层**：响应体里的 `expiresIn` 是"**剩余**秒数"（签发到断言之间已经流逝了时间，
     *    且按 `Duration.seconds` 向下取整），所以**不能**断言严格相等——
     *    `expiresIn == 900` 在本地多数时候通过、在 CI 上跨过 1 秒就变 899，是一条典型的不稳定用例，
     *    而且失败信息看起来像"业务规则错了"，排查成本极高。
     *    容差取 10 秒：足够吸收调度抖动，同时 15 分钟（900）与被误配置成的 14 分钟（840）仍能区分开。
     */
    private fun assertTtlExactly(
        response: MockHttpServletResponse,
        expectedAccessTtlSeconds: Long,
        expectedRefreshTtlSeconds: Long,
    ) {
        val accessClaims = codec.verify(readString(response, "$.data.accessToken"), TokenType.ACCESS)
        assertEquals(
            expectedAccessTtlSeconds,
            Duration.between(accessClaims.issuedAt, accessClaims.expiresAt).seconds,
            "访问令牌 TTL 必须正好 15 分钟（配置项 kmpc.identity.jwt.access-ttl）",
        )
        val refreshClaims = codec.verify(readString(response, "$.data.refreshToken"), TokenType.REFRESH)
        assertEquals(
            expectedRefreshTtlSeconds,
            Duration.between(refreshClaims.issuedAt, refreshClaims.expiresAt).seconds,
            "刷新令牌 TTL 必须正好 14 天（配置项 kmpc.identity.jwt.refresh-ttl）",
        )

        val expiresIn = read<String>(response, "$.data.expiresIn").toLong()
        assertTrue(
            expiresIn in (expectedAccessTtlSeconds - TTL_TOLERANCE_SECONDS)..expectedAccessTtlSeconds,
            "访问令牌剩余有效期应约为 15 分钟（容差 $TTL_TOLERANCE_SECONDS 秒：签发与断言之间会流逝时间，" +
                "严格相等在 CI 上会随机失败），实际 $expiresIn 秒",
        )
        val refreshExpiresIn = read<String>(response, "$.data.refreshExpiresIn").toLong()
        assertTrue(
            refreshExpiresIn in (expectedRefreshTtlSeconds - TTL_TOLERANCE_SECONDS)..expectedRefreshTtlSeconds,
            "刷新令牌剩余有效期应约为 14 天，实际 $refreshExpiresIn 秒",
        )
    }

    private companion object {
        /** TTL 断言的容差（秒）：见 [assertTtlExactly] 的说明。 */
        const val TTL_TOLERANCE_SECONDS = 10L

        /** 租户里第一名员工的序号（员工 id = `租户 id(7) + 5 位序号`，见 [numberedId]）。 */
        const val FIRST_EMPLOYEE_SEQUENCE = 1
    }
}
