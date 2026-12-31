package com.kmpc.identityaccess.application.account

import com.kmpc.contracts.response.ErrorCode
import com.kmpc.contracts.security.AccountPrincipal
import com.kmpc.contracts.vo.ResourceNode
import com.kmpc.contracts.vo.ResourceType
import com.kmpc.identityaccess.api.AccountController
import com.kmpc.identityaccess.api.ChangeAccountStatusRequest
import com.kmpc.identityaccess.api.DefineRoleRequest
import com.kmpc.identityaccess.api.RoleController
import com.kmpc.identityaccess.application.AccountNotFoundException
import com.kmpc.identityaccess.application.OperationNotPermittedException
import com.kmpc.identityaccess.application.RoleCodeAlreadyExistsException
import com.kmpc.identityaccess.application.port.InvalidTokenException
import com.kmpc.identityaccess.application.port.PasswordHasher
import com.kmpc.identityaccess.application.port.PermissionResourceRepository
import com.kmpc.identityaccess.application.port.RoleRepository
import com.kmpc.identityaccess.application.port.RoleTemplateRepository
import com.kmpc.identityaccess.application.port.TokenTtl
import com.kmpc.identityaccess.application.port.TransactionRunner
import com.kmpc.identityaccess.application.port.UserAccountRepository
import com.kmpc.identityaccess.application.query.AccountQueryService
import com.kmpc.identityaccess.application.query.RoleCatalogQueryService
import com.kmpc.identityaccess.application.query.RoleTemplateQueryService
import com.kmpc.identityaccess.application.role.AdoptRoleTemplateHandler
import com.kmpc.identityaccess.application.role.ChangeRoleResourcesHandler
import com.kmpc.identityaccess.application.role.DefineRoleHandler
import com.kmpc.identityaccess.application.role.RestoreTenantRoleToTemplateHandler
import com.kmpc.identityaccess.application.role.RetireRoleHandler
import com.kmpc.identityaccess.application.role.ReviveRoleHandler
import com.kmpc.identityaccess.application.token.TokenService
import com.kmpc.identityaccess.domain.account.Credential
import com.kmpc.identityaccess.domain.account.UserAccount
import com.kmpc.identityaccess.domain.role.PermissionResource
import com.kmpc.identityaccess.domain.role.ResourceCatalog
import com.kmpc.identityaccess.domain.role.ResourceSource
import com.kmpc.identityaccess.domain.role.ResourceTree
import com.kmpc.identityaccess.domain.role.Role
import com.kmpc.identityaccess.domain.role.RoleTemplate
import com.kmpc.identityaccess.infrastructure.security.Hs256JwtCodec
import com.kmpc.identityaccess.infrastructure.security.InMemoryTokenRevocationStore
import com.kmpc.platform.domain.DomainEvent
import com.kmpc.platform.domain.id.IdGenerator
import com.kmpc.platform.outbox.OutboxRecorder
import com.kmpc.platform.persistence.tenant.TenantContext
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Phase 4.5 纯单测（无 MySQL / 无 Spring 容器）：
 * 覆盖自建角色写端点、账号查询/启禁用端点、防自禁守卫、账号级刷新令牌吊销与 `ResourceCatalog.PENDING_WIRING`。
 */
class AccountAndRoleManagementTest {

    private val tenantId = 1000001L
    private val baseTime = Instant.parse("2026-12-30T10:00:00.200Z")
    private val currentTime = AtomicReference(baseTime)
    private val mutableClock = object : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId?): Clock = this
        override fun instant(): Instant = currentTime.get()
    }

    private val tx = object : TransactionRunner {
        override fun <T> inTransaction(block: () -> T): T = block()
    }
    private val recordedEvents = mutableListOf<DomainEvent>()
    private val outbox = object : OutboxRecorder {
        override fun record(events: List<DomainEvent>) {
            recordedEvents += events
        }
    }
    private val nextId = AtomicLong(1000L)
    private val idGen = IdGenerator { nextId.incrementAndGet() }

    private val accountStore = linkedMapOf<Long, UserAccount>()
    private val accounts = object : UserAccountRepository {
        override fun findById(accountId: Long): UserAccount? = accountStore[accountId]
        override fun findByPhone(phone: String): UserAccount? = accountStore.values.firstOrNull { it.phone == phone }
        override fun findPage(
            keyword: String?,
            disabled: Boolean?,
            offset: Int,
            limit: Int,
        ): Pair<List<UserAccount>, Long> {
            val filtered = accountStore.values.filter { acc ->
                val matchKeyword = keyword == null ||
                    acc.phone.contains(keyword, ignoreCase = true) ||
                    (acc.email?.contains(keyword, ignoreCase = true) == true)
                val matchDisabled = disabled == null || acc.disabled == disabled
                matchKeyword && matchDisabled
            }.sortedByDescending { it.id }
            return filtered.drop(offset).take(limit) to filtered.size.toLong()
        }

        override fun save(account: UserAccount) {
            accountStore[account.id] = account
        }
    }

    private val hasher = object : PasswordHasher {
        override fun encode(rawPassword: String): Credential = Credential(Credential.BCRYPT_V1, "hash:$rawPassword")
        override fun matches(rawPassword: String, credential: Credential): Boolean = credential.hash == "hash:$rawPassword"
    }

    private val roleStore = linkedMapOf<Long, Role>()
    private val roles = object : RoleRepository {
        override fun findById(roleId: Long): Role? = roleStore[roleId]
        override fun findByCode(code: String): Role? = roleStore.values.firstOrNull { it.code == code }
        override fun findAllByCodes(codes: Collection<String>): List<Role> = roleStore.values.filter { it.code in codes }
        override fun findAllByTemplateCodes(templateCodes: Collection<String>): List<Role> =
            roleStore.values.filter { it.templateCode in templateCodes }

        override fun findAll(): List<Role> = roleStore.values.sortedBy { it.code }
        override fun save(role: Role) {
            roleStore[role.id] = role
        }
    }

    private val emptyTemplates = object : RoleTemplateRepository {
        override fun findByCode(templateCode: String): RoleTemplate? = null
        override fun findByCodes(templateCodes: Collection<String>): List<RoleTemplate> = emptyList()
        override fun findByRoleCode(roleCode: String): RoleTemplate? = null
        override fun findAll(): List<RoleTemplate> = emptyList()
        override fun save(template: RoleTemplate): RoleTemplate = template
    }

    private val permissionResources = object : PermissionResourceRepository {
        private val items = ResourceCatalog.ALL.map { node ->
            PermissionResource(
                node = node,
                source = ResourceSource.CODE,
                registeredAt = baseTime,
            )
        }

        override fun findAll(): List<PermissionResource> = items
        override fun findByCode(code: String): PermissionResource? = items.firstOrNull { it.node.code == code }
        override fun existsByCode(code: String): Boolean = items.any { it.node.code == code }
        override fun save(node: ResourceNode, source: ResourceSource, at: Instant): PermissionResource =
            PermissionResource(node = node, source = source, registeredAt = at)

        override fun deleteByCode(code: String, at: Instant): PermissionResource =
            findByCode(code) ?: error("Resource not found: $code")
    }

    private val revocation = InMemoryTokenRevocationStore(mutableClock)
    private val tokenTtl = TokenTtl(access = Duration.ofMinutes(15), refresh = Duration.ofDays(14))
    private val codec = Hs256JwtCodec(
        secret = "unit-test-secret-key-at-least-32-bytes-long!",
        clock = mutableClock,
    )
    private val tokenService = TokenService(codec, revocation, tokenTtl, mutableClock)

    @AfterEach
    fun tearDown() {
        SecurityContextHolder.clearContext()
        TenantContext.clear()
    }

    private fun seedAccount(id: Long, phone: String, email: String? = null, password: String = "Pass1234!"): UserAccount {
        val account = UserAccount.rehydrate(
            accountId = id,
            phone = phone,
            email = email,
            credential = hasher.encode(password),
            phoneVerified = true,
            disabled = false,
            registeredAt = baseTime,
        )
        accountStore[id] = account
        return account
    }

    private fun setOperatorPrincipal(accountId: Long, authorities: Set<String> = emptySet()) {
        val principal = AccountPrincipal(
            accountId = accountId,
            tenantId = tenantId,
            employeeId = 100000100001L,
            employeeName = "操作员",
            authorities = authorities,
            tokenId = "tok-$accountId",
        )
        SecurityContextHolder.getContext().authentication =
            UsernamePasswordAuthenticationToken(principal, null, emptyList())
    }

    private fun roleController(): RoleController {
        val defineRole = DefineRoleHandler(roles, idGen, outbox, tx, permissionResources)
        val adoptRole = AdoptRoleTemplateHandler(roles, emptyTemplates, idGen, outbox, tx)
        val changeResources = ChangeRoleResourcesHandler(roles, emptyTemplates, outbox, tx, permissionResources)
        val restore = RestoreTenantRoleToTemplateHandler(roles, emptyTemplates, outbox, tx)
        val retire = RetireRoleHandler(roles, NoopStaffDirectory, outbox, tx)
        val revive = ReviveRoleHandler(roles, outbox, tx)
        val tree = ResourceTree(ResourceCatalog.ALL)
        return RoleController(
            templates = RoleTemplateQueryService(emptyTemplates, roles, permissionResources, tree),
            roles = RoleCatalogQueryService(roles, emptyTemplates, permissionResources, tree),
            adoptRoleTemplate = adoptRole,
            defineRole = defineRole,
            changeRoleResources = changeResources,
            restoreToTemplate = restore,
            retireRole = retire,
            reviveRole = revive,
        )
    }

    private fun accountController(): AccountController {
        val statusHandler = ChangeAccountStatusHandler(accounts, outbox, tx, revocation, tokenTtl, mutableClock)
        return AccountController(
            accounts = AccountQueryService(accounts),
            changeAccountStatus = statusHandler,
        )
    }

    @Test
    fun `POST roles 自建角色固定非内置且可定制，重复 code 抛 10012`() {
        val controller = roleController()
        TenantContext.runWith(tenantId) {
            val response = controller.defineRole(
                DefineRoleRequest(
                    name = "财务复核",
                    code = "finance-reviewer",
                    localResourceCodes = listOf("identity:role:read", "identity:account:read"),
                    isAssignable = true,
                ),
            )
            assertEquals(0, response.code)
            val created = assertNotNull(response.data)
            assertEquals("finance-reviewer", created.roleCode)

            val saved = assertNotNull(roles.findById(created.roleId))
            assertFalse(saved.builtin, "自建角色绝不允许为 builtin")
            assertTrue(saved.customizable, "自建角色固定 customizable = true")
            assertEquals(setOf("identity:role:read", "identity:account:read"), saved.localResourceCodes)

            val duplicate = assertFailsWith<RoleCodeAlreadyExistsException> {
                controller.defineRole(
                    DefineRoleRequest(
                        name = "重复角色",
                        code = "finance-reviewer",
                        localResourceCodes = listOf("identity:role:read"),
                    ),
                )
            }
            assertEquals(ErrorCode.ROLE_CODE_ALREADY_EXISTS, duplicate.errorCode)
        }
    }

    @Test
    fun `AccountController 列表与详情绝不暴露凭据且安全钳制分页参数`() {
        seedAccount(1L, "13900000001", "alice@example.com")
        seedAccount(2L, "13900000002", "bob@example.com")
        val controller = accountController()

        val page = controller.list(keyword = "alice", disabled = false, page = 0, size = 500)
        assertEquals(0, page.code)
        val data = assertNotNull(page.data)
        assertEquals(1, data.page, "page < 1 必须钳制到 1")
        assertEquals(AccountQueryService.MAX_SIZE, data.size, "size > 100 必须钳制到 100")
        assertEquals(1L, data.total)
        assertEquals(1, data.totalPages)
        assertEquals("13900000001", data.items.single().phone)

        val detail = controller.detail(1L)
        assertEquals("alice@example.com", assertNotNull(detail.data).email)
        assertFalse(detail.data.toString().contains("hash:"), "响应 DTO 不得包含口令哈希")

        val missing = assertFailsWith<AccountNotFoundException> {
            controller.detail(999L)
        }
        assertEquals(ErrorCode.ACCOUNT_NOT_FOUND, missing.errorCode)
    }

    @Test
    fun `AccountController 拒绝禁用自身且不触发令牌吊销`() {
        seedAccount(10L, "13900000010")
        setOperatorPrincipal(10L)
        val tokens = tokenService.issuePair(10L)

        val ex = assertFailsWith<OperationNotPermittedException> {
            accountController().disable(10L, ChangeAccountStatusRequest(reason = "误操作"))
        }
        assertEquals(ErrorCode.OPERATION_NOT_PERMITTED, ex.errorCode)
        assertFalse(accounts.findById(10L)!!.disabled)
        assertNull(revocation.revokedBefore(10L))
        assertEquals("10", tokenService.verifyRefreshToken(tokens.refreshToken).subject)
    }

    @Test
    fun `禁用账号吊销此前刷新令牌，重新启用不吊销且下一秒重新登录令牌可用`() {
        seedAccount(10L, "13900000010")
        seedAccount(20L, "13900000020")
        setOperatorPrincipal(10L)
        val controller = accountController()

        // 10:00:00.200 签发（JWT iat 截断为 10:00:00）
        val oldTokens = tokenService.issuePair(20L)

        // 10:00:00.500 禁用：revokedBefore = 10:00:00.500
        currentTime.set(Instant.parse("2026-12-30T10:00:00.500Z"))
        controller.disable(20L, ChangeAccountStatusRequest(reason = "离职停用"))
        assertTrue(accounts.findById(20L)!!.disabled)

        val rejected = assertFailsWith<InvalidTokenException> {
            tokenService.verifyRefreshToken(oldTokens.refreshToken)
        }
        assertEquals(ErrorCode.INVALID_REFRESH_TOKEN, rejected.errorCode)

        // 10:00:00.700 启用：不清空/覆盖之前的吊销时刻，旧令牌仍然不可用
        currentTime.set(Instant.parse("2026-12-30T10:00:00.700Z"))
        controller.enable(20L, ChangeAccountStatusRequest(reason = "恢复启用"))
        assertFalse(accounts.findById(20L)!!.disabled)
        assertFailsWith<InvalidTokenException> {
            tokenService.verifyRefreshToken(oldTokens.refreshToken)
        }

        // 10:00:01.000 重新登录（JWT iat = 10:00:01 > revokedBefore 10:00:00.500）：新令牌可用
        currentTime.set(Instant.parse("2026-12-30T10:00:01.000Z"))
        val freshTokens = tokenService.issuePair(20L)
        assertEquals("20", tokenService.verifyRefreshToken(freshTokens.refreshToken).subject)
    }

    @Test
    fun `改密成功后吊销旧刷新令牌，旧密错误时不吊销`() {
        seedAccount(30L, "13900000030", password = "OldPassword1!")
        val handler = ChangePasswordHandler(accounts, hasher, outbox, tx, revocation, tokenTtl, mutableClock)
        val oldTokens = tokenService.issuePair(30L)

        // 旧密错误：不吊销
        assertFailsWith<OperationNotPermittedException> {
            handler.handle(ChangePasswordCmd(30L, "WrongPassword!", "NewPassword1!"))
        }
        assertNull(revocation.revokedBefore(30L))
        assertEquals("30", tokenService.verifyRefreshToken(oldTokens.refreshToken).subject)

        // 改密成功：吊销旧令牌；下一秒新签发令牌可用
        currentTime.set(Instant.parse("2026-12-30T10:00:00.800Z"))
        handler.handle(ChangePasswordCmd(30L, "OldPassword1!", "NewPassword1!"))
        assertFailsWith<InvalidTokenException> {
            tokenService.verifyRefreshToken(oldTokens.refreshToken)
        }

        currentTime.set(Instant.parse("2026-12-30T10:00:01.100Z"))
        val newTokens = tokenService.issuePair(30L)
        assertEquals("30", tokenService.verifyRefreshToken(newTokens.refreshToken).subject)
    }

    @Test
    fun `ResourceCatalog PENDING_WIRING 已清空且新端点均挂单码 PreAuthorize`() {
        assertTrue(ResourceCatalog.PENDING_WIRING.isEmpty(), "identity:account:read/manage 必须移出 PENDING_WIRING")

        fun preAuthorizeOf(clazz: Class<*>, methodName: String): String =
            clazz.declaredMethods
                .first { it.name == methodName }
                .getAnnotation(PreAuthorize::class.java)
                .value

        assertEquals("hasAuthority('identity:role:manage')", preAuthorizeOf(RoleController::class.java, "defineRole"))
        assertEquals("hasAuthority('identity:account:read')", preAuthorizeOf(AccountController::class.java, "list"))
        assertEquals("hasAuthority('identity:account:read')", preAuthorizeOf(AccountController::class.java, "detail"))
        assertEquals("hasAuthority('identity:account:manage')", preAuthorizeOf(AccountController::class.java, "disable"))
        assertEquals("hasAuthority('identity:account:manage')", preAuthorizeOf(AccountController::class.java, "enable"))
    }

    private object NoopStaffDirectory : com.kmpc.contracts.port.StaffDirectoryPort {
        override fun findWorkspaces(accountId: Long): List<com.kmpc.contracts.port.WorkspaceBrief> = emptyList()
        override fun employeeOf(accountId: Long, tenantId: Long): com.kmpc.contracts.port.EmployeeRef? = null
        override fun hasActiveGrants(roleCodes: Collection<String>): Boolean = false
        override fun countActiveGrants(roleCode: String): Long = 0L
    }
}
