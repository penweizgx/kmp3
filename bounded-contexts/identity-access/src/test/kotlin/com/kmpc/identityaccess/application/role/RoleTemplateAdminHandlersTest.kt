package com.kmpc.identityaccess.application.role

import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.contracts.vo.PermissionTier
import com.kmpc.contracts.vo.ResourceNode
import com.kmpc.identityaccess.application.RoleCodeAlreadyExistsException
import com.kmpc.identityaccess.application.RoleTemplateCodeAlreadyExistsException
import com.kmpc.identityaccess.application.RoleTemplateNotFoundException
import com.kmpc.identityaccess.application.port.PermissionResourceRepository
import com.kmpc.identityaccess.application.port.RoleTemplateRepository
import com.kmpc.identityaccess.application.port.TransactionRunner
import com.kmpc.identityaccess.domain.role.PermissionResource
import com.kmpc.identityaccess.domain.role.ResourceCatalog
import com.kmpc.identityaccess.domain.role.ResourceSource
import com.kmpc.identityaccess.domain.role.RoleTemplate
import com.kmpc.identityaccess.domain.role.RoleTemplateChangeField
import com.kmpc.identityaccess.domain.role.RoleTemplateCodeSet
import com.kmpc.identityaccess.domain.role.RoleTemplateDefinedEvt
import com.kmpc.identityaccess.domain.role.RoleTemplateRetiredEvt
import com.kmpc.identityaccess.domain.role.RoleTemplateRevivedEvt
import com.kmpc.identityaccess.domain.role.RoleTemplateRevisedEvt
import com.kmpc.identityaccess.domain.role.RoleTemplateStatus
import com.kmpc.identityaccess.domain.role.ResourceTree
import com.kmpc.identityaccess.domain.role.TemplateSource
import com.kmpc.platform.domain.DomainEvent
import com.kmpc.platform.domain.InvariantViolationException
import com.kmpc.platform.outbox.OutboxRecorder
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * PC1~PC4 命令处理器的纯单测（**不启动 Spring、不连数据库**）。
 *
 * ## 这些用例补的是哪一类缺口
 *
 * `PlatformRoleTemplateEndpointIT` 已经覆盖"HTTP 契约 + 真实落库 + 事件真的进了发件箱"，
 * 但它跑一次要起容器与 MySQL，且**很难精确断言拒绝的语义边界**（它只看到 400/90008）。
 * 这里用内存假仓储把四类最容易退化的规则钉死：
 *
 * 1. **组合命令只发一条事件**：`revise` 一次命令最多改三段（展示字段/码集合/保留码），
 *    若各段各发一条事件，消费方会看到"半条命令"，`changedFields` 也不再是全集；
 * 2. **"没有变化"要响亮拒绝**：聚合对每段都抛 T-INV-7，处理器必须先做变化预判再调用，
 *    否则"只改码集合"的组合命令会因为展示字段没变而被整体拒绝；
 * 3. **`source` 是码集合可改性的开关**：`BUILTIN` 只许改展示字段与开关（T-INV-8），
 *    `ALL_TENANT_CODES` 形态根本没有可改的码（T-INV-11）；
 * 4. **唯一性含退役模板**：退役不是删除（T-INV-10），标识与 `roleCode` 都不能被复用。
 */
class RoleTemplateAdminHandlersTest {

    private val templates = InMemoryRoleTemplateRepository()
    private val outbox = RecordingOutboxRecorder()
    private val permissionResources = InMemoryPermissionResourceRepository()
    private val transactions = object : TransactionRunner {
        override fun <T> inTransaction(block: () -> T): T = block()
    }
    private val bindable = ResourceTree(ResourceCatalog.ALL).bindable()

    @Test
    fun `定义模板会保存 EXPLICIT READY 状态并发出 PE1`() {
        val handler = DefineRoleTemplateHandler(templates, outbox, transactions, permissionResources)

        handler.handle(
            DefineRoleTemplateCmd(
                templateCode = "tpl.ops.reader",
                roleCode = "ops-reader",
                name = "运营只读",
                description = "总控定义的只读模板",
                tier = PermissionTier.TENANT,
                tenantUsable = true,
                tenantCustomizable = false,
                isAssignable = true,
                resourceCodes = listOf("identity:role:read"),
            ),
        )

        val saved = templates.findByCode("tpl.ops.reader")
        assertEquals("ops-reader", saved!!.roleCode)
        assertEquals(TemplateSource.MANUAL, saved.source)
        assertIs<RoleTemplateCodeSet.Explicit>(saved.codeSet)
        assertEquals(setOf("identity:role:read"), saved.codeSet.declaredCodes)

        val event = outbox.events.single()
        assertIs<RoleTemplateDefinedEvt>(event)
        assertEquals("tpl.ops.reader", event.templateCode)
        assertEquals("ops-reader", event.roleCode)
        assertEquals(setOf("identity:role:read"), event.resourceCodes)
        assertNull(event.tenantId)
    }

    @Test
    fun `定义模板允许空码集合（先建模板后配权限）`() {
        val handler = DefineRoleTemplateHandler(templates, outbox, transactions, permissionResources)

        handler.handle(minimalDefineCmd(resourceCodes = emptyList()))

        assertEquals(emptySet(), templates.findByCode("tpl.ops.reader")!!.codeSet.declaredCodes)
        assertEquals(1, outbox.events.size)
    }

    @Test
    fun `定义模板时模板标识已存在（含退役）会被拒`() {
        templates.save(manualTemplate("tpl.ops.reader", "ops-reader"))
        templates.save(manualTemplate("tpl.ops.reader.retired", "ops-reader-retired").also { it.retire(Instant.EPOCH) })
        val handler = DefineRoleTemplateHandler(templates, outbox, transactions, permissionResources)

        assertFailsWith<RoleTemplateCodeAlreadyExistsException> {
            handler.handle(minimalDefineCmd(templateCode = "tpl.ops.reader"))
        }
        assertFailsWith<RoleTemplateCodeAlreadyExistsException> {
            handler.handle(minimalDefineCmd(templateCode = "tpl.ops.reader.retired", roleCode = "another-code"))
        }
        assertTrue(outbox.events.isEmpty())
    }

    @Test
    fun `定义模板时 roleCode 被别的模板占用会被拒（含退役模板）`() {
        templates.save(manualTemplate("tpl.ops.reader", "ops-reader").also { it.retire(Instant.EPOCH) })
        val handler = DefineRoleTemplateHandler(templates, outbox, transactions, permissionResources)

        assertFailsWith<RoleCodeAlreadyExistsException> {
            handler.handle(minimalDefineCmd(templateCode = "tpl.ops.other", roleCode = "ops-reader"))
        }
    }

    @Test
    fun `定义模板的名称超过一百字返回 PARAM_INVALID 而不是 90008`() {
        val handler = DefineRoleTemplateHandler(templates, outbox, transactions, permissionResources)

        val error = assertFailsWith<BizException> {
            handler.handle(minimalDefineCmd(name = "名".repeat(101)))
        }
        assertEquals(ErrorCode.PARAM_INVALID, error.errorCode)
        assertTrue(outbox.events.isEmpty())
    }

    @Test
    fun `修订只改展示字段时发一条 PE2 且 changedFields 只含该字段`() {
        templates.save(manualTemplate("tpl.ops.reader", "ops-reader"))
        val handler = ReviseRoleTemplateHandler(templates, outbox, transactions, permissionResources)

        handler.handle(
            ReviseRoleTemplateCmd(
                templateCode = "tpl.ops.reader",
                name = "运营只读（新）",
                description = null,
                tenantUsable = true,
                tenantCustomizable = false,
                isAssignable = true,
            ),
        )

        val event = outbox.events.single()
        assertIs<RoleTemplateRevisedEvt>(event)
        assertEquals(setOf(RoleTemplateChangeField.NAME), event.changedFields)
        assertEquals("运营只读（新）", templates.findByCode("tpl.ops.reader")!!.name)
    }

    @Test
    fun `修订组合改码集合时整条命令只发一条 PE2 且 changedFields 取并集`() {
        templates.save(manualTemplate("tpl.ops.reader", "ops-reader"))
        val handler = ReviseRoleTemplateHandler(templates, outbox, transactions, permissionResources)

        handler.handle(
            ReviseRoleTemplateCmd(
                templateCode = "tpl.ops.reader",
                name = "运营只读（新）",
                description = null,
                tenantUsable = true,
                tenantCustomizable = false,
                isAssignable = true,
                resourceCodes = listOf("identity:role:read", "identity:role:manage"),
            ),
        )

        val event = outbox.events.single()
        assertIs<RoleTemplateRevisedEvt>(event)
        assertEquals(
            setOf(RoleTemplateChangeField.NAME, RoleTemplateChangeField.RESOURCE_CODES),
            event.changedFields,
        )
        assertEquals(
            setOf("identity:role:read", "identity:role:manage"),
            templates.findByCode("tpl.ops.reader")!!.codeSet.declaredCodes,
        )
        assertEquals(
            setOf("identity:role:read", "identity:role:manage"),
            event.resourceCodes,
            "事件携带的是修订后的声明码集合（消费方靠它投影，不必回查）",
        )
    }

    @Test
    fun `修订没有任何变化时整体拒绝且不发事件`() {
        templates.save(manualTemplate("tpl.ops.reader", "ops-reader"))
        val handler = ReviseRoleTemplateHandler(templates, outbox, transactions, permissionResources)

        assertFailsWith<InvariantViolationException> {
            handler.handle(
                ReviseRoleTemplateCmd(
                    templateCode = "tpl.ops.reader",
                    name = "tpl.ops.reader 模板",
                    description = null,
                    tenantUsable = true,
                    tenantCustomizable = false,
                    isAssignable = true,
                ),
            )
        }
        assertTrue(outbox.events.isEmpty())
    }

    @Test
    fun `修订不存在的模板抛模板不存在`() {
        val handler = ReviseRoleTemplateHandler(templates, outbox, transactions, permissionResources)

        assertFailsWith<RoleTemplateNotFoundException> {
            handler.handle(
                ReviseRoleTemplateCmd(
                    templateCode = "tpl.missing",
                    name = "随便",
                    description = null,
                    tenantUsable = true,
                    tenantCustomizable = false,
                    isAssignable = true,
                ),
            )
        }
    }

    @Test
    fun `修订出厂模板（BUILTIN）的码集合被拒（T-INV-8）`() {
        templates.save(builtinExplicitTemplate("tpl.teacher", "teacher"))
        val handler = ReviseRoleTemplateHandler(templates, outbox, transactions, permissionResources)

        val error = assertFailsWith<InvariantViolationException> {
            handler.handle(
                ReviseRoleTemplateCmd(
                    templateCode = "tpl.teacher",
                    name = "教师",
                    description = null,
                    tenantUsable = true,
                    tenantCustomizable = false,
                    isAssignable = false,
                    // 必须与夹具里声明的码**不同**才会走到 changeResourceCodes；相同会被"无变化预判"跳过
                    resourceCodes = listOf("identity:role:manage"),
                ),
            )
        }
        assertTrue(error.message!!.contains("出厂模板"), "报错应点名 source=BUILTIN：${error.message}")
        // 假仓储没有事务回滚，这里只断言"没有落事件"（真实回滚由 IT 覆盖）
        assertTrue(outbox.events.isEmpty())
    }

    @Test
    fun `修订规则式全集模板（ALL_TENANT_CODES）的码集合被拒（T-INV-11）`() {
        templates.save(allTenantCodesTemplate("tpl.tenant-admin", "tenant-admin"))
        val handler = ReviseRoleTemplateHandler(templates, outbox, transactions, permissionResources)

        val error = assertFailsWith<InvariantViolationException> {
            handler.handle(
                ReviseRoleTemplateCmd(
                    templateCode = "tpl.tenant-admin",
                    name = "租户管理员",
                    description = null,
                    tenantUsable = true,
                    tenantCustomizable = true,
                    isAssignable = true,
                    resourceCodes = listOf("identity:role:read"),
                ),
            )
        }
        assertTrue(error.message!!.contains("ALL_TENANT_CODES"), "报错应点名形态：${error.message}")
        assertTrue(outbox.events.isEmpty())
    }

    @Test
    fun `退役使用注入时钟并发出 PE3`() {
        templates.save(manualTemplate("tpl.ops.reader", "ops-reader"))
        val retiredAt = Instant.parse("2026-11-04T08:30:00Z")
        val handler = RetireRoleTemplateHandler(
            templates,
            outbox,
            transactions,
            Clock.fixed(retiredAt, ZoneOffset.UTC),
        )

        handler.handle(RetireRoleTemplateCmd("tpl.ops.reader"))

        val event = outbox.events.single()
        assertIs<RoleTemplateRetiredEvt>(event)
        assertEquals(retiredAt, event.retiredAt, "retiredAt 必须来自注入的时钟，便于测试与回放")
        assertEquals("tpl.ops.reader", event.templateCode)
    }

    @Test
    fun `重复退役被拒且不发事件`() {
        templates.save(manualTemplate("tpl.ops.reader", "ops-reader").also { it.retire(Instant.EPOCH) })
        val handler = RetireRoleTemplateHandler(templates, outbox, transactions, Clock.systemUTC())

        assertFailsWith<InvariantViolationException> {
            handler.handle(RetireRoleTemplateCmd("tpl.ops.reader"))
        }
        assertTrue(outbox.events.isEmpty())
    }

    @Test
    fun `重启退役模板会恢复为 ACTIVE 并发出 PE4`() {
        templates.save(manualTemplate("tpl.ops.reader", "ops-reader").also { it.retire(Instant.EPOCH) })
        val handler = ReviveRoleTemplateHandler(templates, outbox, transactions)

        handler.handle(ReviveRoleTemplateCmd("tpl.ops.reader"))

        assertEquals(RoleTemplateStatus.ACTIVE, templates.findByCode("tpl.ops.reader")!!.status)
        val event = outbox.events.single()
        assertIs<RoleTemplateRevivedEvt>(event)
        assertEquals("tpl.ops.reader", event.templateCode)
        assertEquals("ops-reader", event.roleCode)
    }

    // ── 夹具 ────────────────────────────────────────────────────────────────

    private fun minimalDefineCmd(
        templateCode: String = "tpl.ops.reader",
        roleCode: String = "ops-reader",
        name: String = "运营只读",
        resourceCodes: List<String> = listOf("identity:role:read"),
    ) = DefineRoleTemplateCmd(
        templateCode = templateCode,
        roleCode = roleCode,
        name = name,
        description = null,
        tier = PermissionTier.TENANT,
        tenantUsable = true,
        tenantCustomizable = false,
        isAssignable = true,
        resourceCodes = resourceCodes,
    )

    private fun manualTemplate(templateCode: String, roleCode: String): RoleTemplate = RoleTemplate.define(
        templateCode = templateCode,
        roleCode = roleCode,
        name = "$templateCode 模板",
        tier = PermissionTier.TENANT,
        tenantUsable = true,
        tenantCustomizable = false,
        isAssignable = true,
        source = TemplateSource.MANUAL,
        codeSet = RoleTemplateCodeSet.Explicit(setOf("identity:role:read")),
        bindable = bindable,
    )

    private fun builtinExplicitTemplate(templateCode: String, roleCode: String): RoleTemplate = RoleTemplate.define(
        templateCode = templateCode,
        roleCode = roleCode,
        name = "$templateCode 模板",
        tier = PermissionTier.TENANT,
        tenantUsable = true,
        tenantCustomizable = false,
        isAssignable = false,
        source = TemplateSource.BUILTIN,
        codeSet = RoleTemplateCodeSet.Explicit(setOf("identity:role:read")),
        bindable = bindable,
    )

    private fun allTenantCodesTemplate(templateCode: String, roleCode: String): RoleTemplate = RoleTemplate.define(
        templateCode = templateCode,
        roleCode = roleCode,
        name = "$templateCode 模板",
        tier = PermissionTier.TENANT,
        tenantUsable = true,
        tenantCustomizable = true,
        isAssignable = true,
        source = TemplateSource.BUILTIN,
        codeSet = RoleTemplateCodeSet.AllTenantCodes,
        retainedCodes = setOf("identity:role:manage"),
        bindable = bindable,
    )

    private class InMemoryRoleTemplateRepository : RoleTemplateRepository {
        private val byCode = linkedMapOf<String, RoleTemplate>()

        override fun findByCode(templateCode: String): RoleTemplate? = byCode[templateCode]

        override fun findByCodes(templateCodes: Collection<String>): List<RoleTemplate> =
            templateCodes.mapNotNull { byCode[it] }

        override fun findByRoleCode(roleCode: String): RoleTemplate? = byCode.values.firstOrNull { it.roleCode == roleCode }

        override fun findAll(): List<RoleTemplate> = byCode.values.sortedBy { it.templateCode }

        override fun save(template: RoleTemplate): RoleTemplate {
            byCode[template.templateCode] = template
            return template
        }
    }

    private class RecordingOutboxRecorder : OutboxRecorder {
        val events = mutableListOf<DomainEvent>()

        override fun record(events: List<DomainEvent>) {
            this.events += events
        }
    }

    private class InMemoryPermissionResourceRepository : PermissionResourceRepository {
        private val resources = ResourceCatalog.ALL.map {
            PermissionResource(node = it, source = ResourceSource.CODE, registeredAt = Instant.EPOCH)
        }

        override fun findAll(): List<PermissionResource> = resources

        override fun findByCode(code: String): PermissionResource? = resources.firstOrNull { it.node.code == code }

        override fun existsByCode(code: String): Boolean = resources.any { it.node.code == code }

        override fun save(node: ResourceNode, source: ResourceSource, at: Instant): PermissionResource =
            error("单测不覆盖权限资源写入")

        override fun deleteByCode(code: String, at: Instant): PermissionResource =
            error("单测不覆盖权限资源写入")
    }
}
