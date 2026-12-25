package com.kmpc.identityaccess.testsupport

import com.kmpc.contracts.port.EmployeeRef
import com.kmpc.contracts.port.ResourceCatalogPort
import com.kmpc.contracts.port.StaffDirectoryPort
import com.kmpc.contracts.port.TenantBrief
import com.kmpc.contracts.port.TenantViewPort
import com.kmpc.contracts.port.WorkspaceBrief
import com.kmpc.contracts.vo.TenantStatus
import com.kmpc.identityaccess.infrastructure.autoconfigure.IdentityAccessAutoConfiguration
import com.kmpc.platform.domain.id.IdGenerator
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.persistence.autoconfigure.EntityScan
import org.springframework.context.annotation.Bean
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * identity-access 集成测试的应用入口。
 *
 * ## 为什么要一个测试专用 `@SpringBootApplication`
 *
 * `platform-test-support` **禁止被生产代码依赖**（`verifyDependencyRules` 守着），
 * 因此测试不能借用 `DemoApplication`；而"把被测模块的自动装配跑起来"恰恰是本阶段
 * 最需要验证的东西（组合根看不见 `com.kmpc.identityaccess.*`）。
 * 所以测试入口只做三件事：`@SpringBootApplication`（拿到完整 Boot 自动装配、
 * 含 JPA/Web/Security 与数据源）、`@EntityScan`（扫描范围必须覆盖本上下文与
 * platform-outbox 的实体，`ddl-auto=validate` 才会校验它们）、
 * 以及提供两个**测试替身**端口。
 *
 * ## `@EntityScan("com.kmpc")` 而不是 `com.kmpc.identityaccess`
 *
 * 发件箱的实体在 `com.kmpc.platform.outbox.*`，收窄扫描范围会让 `OutboxRecorder`
 * 写入时找不到实体（"Not an entity"）。生产组合根同样扫描 `com.kmpc`，
 * 于是测试与生产在"哪些实体被映射、哪些表被 validate"上保持一致——
 * 收窄反而会让测试通过而生产启动失败（少校验了表）。
 */
@SpringBootApplication
@EntityScan("com.kmpc")
open class IdentityAccessTestApplication {

    /** 租户状态替身：platform-tenant 的真实实现由 Phase 0.7.5 的端到端测试接入。 */
    @Bean
    open fun testTenantViewPort(): TestTenantViewPort = TestTenantViewPort()

    /**
     * staffing 资源声明的替身（见 [StaffingResourceStandIn]）。
     *
     * identity 出厂声明里有三条教师模板，它们的最小权限集**按节点标识**取 staffing 声明的
     * `staff.employee` 的权限码；本模块的测试类路径上没有 staffing，缺这支声明时
     * 启动登记器会（正确地）判定"声明漂移"并让上下文起不来。
     */
    @Bean
    open fun testStaffingResourceCatalog(): ResourceCatalogPort = StaffingResourceStandIn()

    /**
     * 员工目录替身：真实的员工关系来自 staffing（`StaffDirectoryQueryService`）。
     *
     * 认证模型切换后它是**每请求鉴权**的关键一环（"这个账号在本租户是谁、持有哪些角色"），
     * 因此本模块的集成测试用它驱动"能进 / 不能进 / 有什么权限"三条判定。
     */
    @Bean
    open fun testStaffDirectoryPort(): TestStaffDirectoryPort = TestStaffDirectoryPort()

    /**
     * 固定起始号的 id 替身：本模块的并发用例**必须**它与时钟无关。
     *
     * 与 `org-structure` 的测试上下文同理，但这里的失效方式更刺眼：本模块有两条并发用例
     * （`RoleCommandsIT`「并发定义同一 code」、`AccountRegistrationConcurrencyIT`「并发注册同一手机号」）
     * 用 4 个线程同时写同一张表，断言"除唯一索引裁决出的语义化异常外**不得有别的异常**"
     * （`unexpected` 必须为空）。原先吃自动装配的生产 `SnowflakeIdGenerator` 时，线程调度让两个线程
     * 间隔约 1 ms，而该生成器把节点号放进了时间戳低位，相邻毫秒的 id 可能相同——于是**数据库主键**
     * 先把第二个写入拒掉，用例收到的是 `Duplicate entry '867463852781568' for key 't_role_9000601.PRIMARY'`，
     * 一条与"并发定义角色"要验证的唯一索引（`uk_t_role_tenant_code`）毫无关系的报错
     * （实测：整仓 `./gradlew build --rerun-tasks` 时复现；模块单独连跑 4 次未复现——机器负载越高、
     * 线程之间越容易跨毫秒，越容易红）。
     *
     * 起始号 `9_000_000_000` 与其它测试上下文（org-structure 从 7/8_000_000_000 起）错开：
     * 各上下文的替身共用同一个库，号段重叠会让"另一个上下文漏清场的残留行"与本次生成的 id
     * 撞在同一个主键上。
     *
     * ## 上面那条"相邻毫秒撞号"的缺陷已修，替身仍然要留着
     *
     * 位布局缺陷已于 2026-09-17 在 `SnowflakeIdGenerator` 修好（`NODE_SHIFT` 12 → 22）。
     * 本替身继续保留的理由与缺陷无关：并发用例断言"除唯一索引裁决出的语义化异常外**不得有别的异常**"，
     * 这要求 id 的生成**完全确定**（生产实现的 id 由系统时钟推导，会让断言依赖机器负载与线程调度）。
     */
    @Bean
    open fun testIdGenerator(): IdGenerator = object : IdGenerator {
        private val counter = AtomicLong(9_000_000_000L)

        override fun nextId(): Long = counter.getAndIncrement()
    }
}

/**
 * 可控的 [TenantViewPort] 替身。
 *
 * 只登记测试里显式激活的租户：未登记的租户返回 null（= "无此租户"），
 * 于是"租户不存在"与"租户非 ACTIVE"两条拒绝路径都能用一条用例钉住。
 */
class TestTenantViewPort : TenantViewPort {

    private val statuses = ConcurrentHashMap<Long, TenantStatus>()

    private val names = ConcurrentHashMap<Long, String>()

    override fun statusOf(tenantId: Long): TenantStatus? = statuses[tenantId]

    /**
     * 租户名称：未登记时回退成租户 id。
     *
     * 刻意**不**返回 null：本替身的消费方（登录后列工作空间）把名称当展示字段，
     * 而"租户存在但没有名字"在生产里不可能出现（`p_tenant.name` 非空）。
     * 回退成 id 让用例不必为每个租户登记名字，同时仍然看得出"这是哪个租户"。
     */
    override fun nameOf(tenantId: Long): String? =
        if (statuses.containsKey(tenantId)) names[tenantId] ?: tenantId.toString() else null

    /**
     * 批量点（staffing 的工作空间清单装配用）：只回**已登记**的 id，
     * 名称口径与 [nameOf] 一致（未登记名称时用租户 id 兜底）。
     *
     * 与 [allTenants] 的分工："指定的这几个租户" vs "平台上的全部租户"。
     */
    override fun briefsOf(tenantIds: Collection<Long>): Map<Long, TenantBrief> =
        tenantIds.distinct()
            .mapNotNull { id ->
                statuses[id]?.let { TenantBrief(tenantId = id, name = names[id] ?: id.toString(), status = it) }
            }
            .associateBy { it.tenantId }

    /** 登记租户名称（不登记时用租户 id 兜底）。 */
    fun putName(tenantId: Long, name: String) {
        names[tenantId] = name
    }

    /** 把若干租户置为 ACTIVE（最常用）。 */
    fun activate(vararg tenantIds: Long) {
        tenantIds.forEach { statuses[it] = TenantStatus.ACTIVE }
    }

    /** 指定租户状态；传 null 表示"该租户不存在"。 */
    fun put(tenantId: Long, status: TenantStatus?) {
        if (status == null) statuses.remove(tenantId) else statuses[tenantId] = status
    }

    /**
     * 全部租户（`TenantViewPort.allTenants`，消费方是平台管理员的工作空间清单）。
     *
     * 刻意由**已登记的状态表**派生，而不是另存一份清单：`statuses` 已经是本替身里
     * "平台上有哪些租户、各自什么状态"的**唯一事实**，另存一份就会出现
     * "`statusOf` 说 ACTIVE、`allTenants` 里没有它"这类只在测试里存在的矛盾。
     * 顺序按租户 id 升序（与真实实现 `TenantViewPortAdapter.allTenants` 同一口径）：
     * 用例断言清单时不必关心 Hash 顺序。
     */
    override fun allTenants(): List<TenantBrief> =
        statuses.entries
            .sortedBy { it.key }
            .map { TenantBrief(tenantId = it.key, name = names[it.key] ?: it.key.toString(), status = it.value) }

    /** 清空登记（每个用例开始前调用，避免用例之间互相影响）。 */
    fun reset() = statuses.clear()
}

/**
 * 可控的 [StaffDirectoryPort] 替身（真实实现见 staffing 的 `StaffDirectoryQueryService`）。
 *
 * ## 它建模的是"员工关系"，不是"角色授予"
 *
 * 认证模型切换后，"账号能进哪个租户"与"在里面是谁、持有哪些角色"是同一件事的三个方面，
 * 都由**员工关系**回答（产品口径：同一账号在同一租户下最多一条有效员工关系）。
 * 因此替身按 `(accountId, tenantId)` 存一条员工记录（含角色 code），
 * 而不是分别存"工作空间"和"角色授予"——那样会让测试里的模型与生产不一致，
 * 于是"换了租户权限没变"这类缺陷在测试里根本构造不出来。
 *
 * ## 为什么它能构造出"离职立刻失效"
 *
 * [remove] 模拟员工离职（生产里离职会注销关联且员工转为离职态），
 * 于是"撤权/离职立刻生效"这条核心诉求可以在**同一个令牌**上被验证——
 * 这正是认证模型切换要达到的效果（旧模型要等令牌过期）。
 */
class TestStaffDirectoryPort : StaffDirectoryPort {

    private val employees = ConcurrentHashMap<String, EmployeeRef>()

    override fun findWorkspaces(accountId: Long): List<WorkspaceBrief> =
        employees.entries
            .filter { it.key.startsWith("$accountId@") }
            .map { (key, employee) ->
                val tenantId = key.substringAfter('@').toLong()
                WorkspaceBrief(
                    tenantId = tenantId,
                    tenantName = tenantNames[tenantId] ?: tenantId.toString(),
                    employeeId = employee.employeeId,
                    employeeName = employee.displayName,
                    unitName = null,
                )
            }
            .sortedBy { it.tenantId }

    override fun employeeOf(accountId: Long, tenantId: Long): EmployeeRef? = employees[key(accountId, tenantId)]

    override fun hasActiveGrants(roleCodes: Collection<String>): Boolean =
        employees.values.any { it.roleCodes.any(roleCodes::contains) }

    override fun countActiveGrants(roleCode: String): Long =
        employees.values.count { roleCode in it.roleCodes }.toLong()

    /** 登记一条员工关系（"这个账号在这个租户里是这名员工，持有这些角色"）。 */
    fun employ(
        accountId: Long,
        tenantId: Long,
        employeeId: Long,
        displayName: String = "测试员工",
        /** 员工所属单位：默认挂在该租户的总部下（总部单位序号固定 `00001`）。 */
        unitId: Long = numberedId(tenantId, HEADQUARTERS_UNIT_SEQUENCE),
        roleCodes: Set<String> = emptySet(),
    ) {
        employees[key(accountId, tenantId)] = EmployeeRef(
            employeeId = employeeId,
            displayName = displayName,
            unitId = unitId,
            roleCodes = roleCodes,
        )
    }

    /** 改角色的快捷方式（保留员工关系，只换角色）。 */
    fun grant(accountId: Long, tenantId: Long, vararg roleCodes: String) {
        val existing = employees[key(accountId, tenantId)] ?: return
        employees[key(accountId, tenantId)] = existing.copy(roleCodes = existing.roleCodes + roleCodes)
    }

    /** 换角色集合（撤权用）。 */
    fun replaceRoles(accountId: Long, tenantId: Long, roleCodes: Set<String>) {
        val existing = employees[key(accountId, tenantId)] ?: return
        employees[key(accountId, tenantId)] = existing.copy(roleCodes = roleCodes)
    }

    /** 移除员工关系（模拟离职/解除关联）：该账号立刻进不了这个租户。 */
    fun remove(accountId: Long, tenantId: Long) {
        employees.remove(key(accountId, tenantId))
    }

    /** 登记租户展示名（不登记时用租户 id 兜底）。 */
    fun putTenantName(tenantId: Long, name: String) {
        tenantNames[tenantId] = name
    }

    /** 清空（每个用例开始前调用）。 */
    fun reset() {
        employees.clear()
        tenantNames.clear()
    }

    private fun key(accountId: Long, tenantId: Long) = "$accountId@$tenantId"

    private val tenantNames = ConcurrentHashMap<Long, String>()

    private companion object {

        /** 总部固定的单位序号（口径同 `OrgNodeNumbering.HEADQUARTERS_UNIT_SEQUENCE`）。 */
        const val HEADQUARTERS_UNIT_SEQUENCE = 1
    }
}

/** 事件类型名（断言发件箱内容用；与 `IdentityAccessAutoConfiguration` 的注册保持一致）。 */
object IdentityEventTypes {

    val ACCOUNT_REGISTERED = IdentityAccessAutoConfiguration.ACCOUNT_REGISTERED_TYPE
    val CREDENTIAL_CHANGED = IdentityAccessAutoConfiguration.CREDENTIAL_CHANGED_TYPE
    val ACCOUNT_STATUS_CHANGED = IdentityAccessAutoConfiguration.ACCOUNT_STATUS_CHANGED_TYPE
    val ROLE_DEFINED = IdentityAccessAutoConfiguration.ROLE_DEFINED_TYPE
    val ROLE_RESOURCES_CHANGED = IdentityAccessAutoConfiguration.ROLE_RESOURCES_CHANGED_TYPE

    /** TE3 角色恢复为模板默认（2026-10-03，S2）。 */
    val ROLE_RESTORED_TO_TEMPLATE = IdentityAccessAutoConfiguration.ROLE_RESTORED_TO_TEMPLATE_TYPE

    /** TE4 角色退役（2026-10-03，S2）。 */
    val ROLE_RETIRED = IdentityAccessAutoConfiguration.ROLE_RETIRED_TYPE

    /** TE5 角色重启（2026-10-03，S2）。 */
    val ROLE_REVIVED = IdentityAccessAutoConfiguration.ROLE_REVIVED_TYPE

    /** TE6 存量角色已迁移到模板引用（2026-10-04，S3）。 */
    val ROLE_MIGRATED_TO_TEMPLATE = IdentityAccessAutoConfiguration.ROLE_MIGRATED_TO_TEMPLATE_TYPE
}
