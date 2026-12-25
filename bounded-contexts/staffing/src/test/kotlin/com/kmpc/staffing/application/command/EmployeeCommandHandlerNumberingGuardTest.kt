package com.kmpc.staffing.application.command

import com.kmpc.contracts.port.TenantBrief
import com.kmpc.contracts.port.TenantViewPort
import com.kmpc.contracts.vo.OrgNodeType
import com.kmpc.contracts.vo.TenantStatus
import com.kmpc.platform.domain.DomainEvent
import com.kmpc.platform.domain.InvariantViolationException
import com.kmpc.platform.domain.id.IdGenerator
import com.kmpc.platform.outbox.OutboxRecorder
import com.kmpc.staffing.domain.employee.Employee
import com.kmpc.staffing.domain.employee.EmployeeListFilter
import com.kmpc.staffing.domain.employee.EmployeeNumbering
import com.kmpc.staffing.domain.employee.EmployeeProfile
import com.kmpc.staffing.domain.employee.EmployeeSortKey
import com.kmpc.staffing.domain.link.EmployeeAccountLink
import com.kmpc.staffing.domain.port.EmployeeAccountLinkRepository
import com.kmpc.staffing.domain.port.EmployeeNumberSequencePort
import com.kmpc.staffing.domain.port.EmployeeRepository
import com.kmpc.staffing.domain.port.OpenTeachingRow
import com.kmpc.staffing.domain.port.TenantIdProvider
import com.kmpc.staffing.it.InMemoryAccountProvisioningPort
import com.kmpc.staffing.it.InMemoryClazzQueryPort
import com.kmpc.staffing.it.InMemoryRoleCatalogPort
import com.kmpc.staffing.it.InMemoryStructureQueryPort
import com.kmpc.staffing.it.InMemoryTenantRoleProvisioningPort
import com.kmpc.staffing.it.RecordingNotificationPort
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * 建档的"只插不改"断言（`EmployeeCommandHandler.allocateOnboardSequence`）的单测。
 *
 * ## 为什么这条守卫要单独测，而且**不用**真库
 *
 * 守卫正常路径上**不会触发**：发号器（`MySqlEmployeeNumberSequence`）已经自愈，
 * 它保证发出的号严格大于"本租户已发放过的最大序号"。要证明"守卫真的拦住了撞号"，
 * 就必须让发号器**说谎**——即注入一个返回已占用序号的替身。
 *
 * 真库 IT 里做不到这件事（那里的发号器是真实实现），因此本用例是纯单测：
 * 一个返回固定序号的发号替身 + 一个记录 `save` 次数的仓储替身，
 * 断言"**抛异常** ∧ **一次 `save` 都没发生**"。
 *
 * 后者才是这个缺陷的要害：`repository.save(employee)` 在 id 已赋值时走 JPA **merge**，
 * 撞号不会报错，而是 UPDATE 覆盖既有员工行、并因 `orphanRemoval` 级联删掉其子行
 * （真实演示租户里实测到管理员行被改写、`tenant-admin` 角色行被删除）。
 * 所以"没有发生 merge"必须被显式钉住，而不是只断言"抛了异常"。
 *
 * 替身复用 `it` 包的既有供应方替身（[InMemoryStructureQueryPort] 等）：
 * 它们是"只回答事实、不含业务规则"的内存实现，本用例只需要"单位存在"这一个事实。
 */
class EmployeeCommandHandlerNumberingGuardTest {

    private val tenantId = 9000701L

    /** 单位 id（总部）：形状与员工 id 同构（租户 id + 5 位序号），沿用 IT 的约定。 */
    private val headquartersId = EmployeeNumbering.employeeId(tenantId, 1)

    private val structure = InMemoryStructureQueryPort().apply {
        put(headquartersId, OrgNodeType.HQ, "测试机构")
    }

    private val employees = RecordingEmployeeRepository()

    private val outbox = RecordingOutboxRecorder()

    private val clock = Clock.fixed(Instant.parse("2026-09-01T00:00:00Z"), ZoneOffset.UTC)

    private fun handler(nextSequence: Int): EmployeeCommandHandler = EmployeeCommandHandler(
        repository = employees,
        tenantIds = TenantIdProvider { tenantId },
        sequences = FixedEmployeeNumberSequence(nextSequence),
        structure = structure,
        clazzes = InMemoryClazzQueryPort(),
        roles = InMemoryRoleCatalogPort(),
        roleProvisioning = InMemoryTenantRoleProvisioningPort(),
        // 建档路径不会碰关联处理器（本用例也不会调用它的方法），
        // 但基座要求它是一个真实实例 ⇒ 用同一批替身装配一个"不会被动到"的处理器。
        links = EmployeeAccountLinkHandler(
            employees = employees,
            links = EmptyEmployeeAccountLinkRepository(),
            accounts = InMemoryAccountProvisioningPort(),
            notifications = RecordingNotificationPort(),
            tenantView = NoTenantView(),
            tenantIds = TenantIdProvider { tenantId },
            ids = IdGenerator { 8_000_000_000_000L },
            clock = clock,
            outbox = outbox,
        ),
        clock = clock,
        outbox = outbox,
    )

    /**
     * 发号器给出一个**已被占用**的号（本租户已有 00001 号员工，它却说"下一个还是 1"）：
     * 建档必须**响亮失败**，且绝不能走到 `save`（那里会 merge 覆盖既有员工）。
     */
    @Test
    fun `发号撞上既有员工时拒绝建档且不发生任何写入`() {
        employees.maxIssued = 1 // 库里已有 `…00001`（例如管理员员工）

        val refused = assertFailsWith<InvariantViolationException> {
            handler(nextSequence = 1).handle(onboardCmd())
        }

        // ① 失败原因必须可读且指向"计数器与数据不一致"这件运维事实，而不是一句泛泛的"业务规则不满足"
        assertTrue(refused.message!!.contains("撞号"), "报错必须点明是撞号：${refused.message}")
        assertTrue(
            refused.message!!.contains("staffing:employee:$tenantId"),
            "报错必须给出具体的计数器行名（运维靠它定位）：${refused.message}",
        )
        assertTrue(
            refused.message!!.contains("最大序号 1"),
            "报错必须给出比较的两个数：${refused.message}",
        )

        // ② **关键**：一次 save 都没发生 ⇒ 没有 merge、没有覆盖、没有级联删除
        assertEquals(0, employees.saveCalls, "撞号时绝不能落库（save 会 merge 覆盖既有员工）")
        assertEquals(0, employees.saved.size, "不得留下任何员工行")
        assertTrue(outbox.recorded.isEmpty(), "拒绝发生在聚合写入之前，不得发出 E1")
    }

    /** 序号正好是"已发放过的最大序号 + 1"时正常建档（守卫不得误伤合法发号）。 */
    @Test
    fun `序号大于已发放的最大序号时正常建档`() {
        employees.maxIssued = 2

        val result = handler(nextSequence = 3).handle(onboardCmd())

        assertEquals(EmployeeNumbering.employeeId(tenantId, 3).toString(), result.aggregateId)
        assertEquals(1, employees.saveCalls, "合法发号必须落库一次")
        assertEquals(1, employees.saved.size)
        assertEquals(1, result.recordedEvents, "建档必须发 E1")
    }

    private fun onboardCmd(): OnboardEmployeeCmd = OnboardEmployeeCmd(
        profile = EmployeeProfile(
            name = "张三",
            phone = "13999990101",
            onboardedAt = Instant.parse("2026-09-01T00:00:00Z"),
        ),
        unitId = headquartersId,
    )
}

/**
 * 发号器替身：返回**测试指定**的序号，用来复现"发出已占用的号"这一故障形态。
 *
 * 真实实现（`MySqlEmployeeNumberSequence`）不允许这么做——那正是本用例要注入替身的原因。
 */
private class FixedEmployeeNumberSequence(private val sequence: Int) : EmployeeNumberSequencePort {
    override fun nextEmployeeSequence(tenantId: Long): Int = sequence
}

/**
 * 员工仓储替身：只回答"已发放过的最大序号"，并**记录**每一次 `save`。
 *
 * `maxIssued` 是可变属性（不是构造参数）：它模拟的是"库里已有的数据"，
 * 而用例要先把它设成"已有 1 号员工"，再驱动建档。
 */
private class RecordingEmployeeRepository : EmployeeRepository {

    var maxIssued: Int = 0

    /** `save` 被调用的次数（**不**去重：重复调用同样要计数）。 */
    var saveCalls: Int = 0

    val saved: MutableList<Employee> = mutableListOf()

    override fun findById(employeeId: Long): Employee? = saved.firstOrNull { it.id == employeeId }

    override fun findByPhone(phone: String): Employee? = saved.firstOrNull { it.phone == phone }

    /**
     * 分页读侧的两个方法：本用例走的是**建档命令**路径，与它们无关。
     *
     * 2026-10-05 的分页改造把 `findAll()` / `findByUnit()` 换成了这两个
     * （`docs/ddd-modeling-v3/staffing/query-readmodels.md`），替身因此必须补齐新契约。
     * 抛异常而不是返回空集：本类**不该**调到它们，真被调到要立刻炸出来
     * （`docs/TESTING.md` 记着"接口加成员必须补齐所有实现方"的 `f97b875` 教训）。
     */
    override fun countByFilter(filter: EmployeeListFilter): Long =
        throw UnsupportedOperationException("本用例不走列表读侧")

    override fun findPageByFilter(
        filter: EmployeeListFilter,
        sort: List<EmployeeSortKey>,
        offset: Int,
        limit: Int,
    ): List<Employee> = throw UnsupportedOperationException("本用例不走列表读侧")

    override fun findByOpenTeaching(clazzId: Long): List<Employee> = emptyList()

    /** 班级任教名单读侧（`UC-Q5` / F4-A，2026-10-05 新增的端口方法）：本用例走建档路径，与它无关。 */
    override fun findOpenTeachingRows(clazzId: Long): List<OpenTeachingRow> =
        throw UnsupportedOperationException("本用例不走班级任教名单读侧")

    override fun countActiveByRoleCodes(roleCodes: Collection<String>): Long = 0

    override fun countActiveByRoleCode(roleCode: String): Long = 0

    override fun maxIssuedEmployeeSequence(): Int = maxIssued

    override fun save(employee: Employee) {
        saveCalls++
        saved += employee
    }
}

/** 关联仓储替身：建档路径不涉及关联，全部返回"没有"。 */
private class EmptyEmployeeAccountLinkRepository : EmployeeAccountLinkRepository {

    override fun findActiveByAccount(accountId: Long): List<EmployeeAccountLink> = emptyList()

    override fun findActiveByAccountAndTenant(accountId: Long, tenantId: Long): EmployeeAccountLink? = null

    override fun findActiveByEmployee(tenantId: Long, employeeId: Long): EmployeeAccountLink? = null

    /** 批量版本（员工列表装配用）：建档路径不涉及关联，同样返回"没有"。 */
    override fun findActiveByEmployees(
        tenantIds: Collection<Long>,
        employeeIds: Collection<Long>,
    ): List<EmployeeAccountLink> = emptyList()

    override fun findAllByAccountAndTenant(accountId: Long, tenantId: Long): List<EmployeeAccountLink> =
        emptyList()

    override fun save(link: EmployeeAccountLink) = Unit
}

/** 租户视图替身：建档路径不查租户，因此所有查询都返回"什么也没有"。 */
private class NoTenantView : TenantViewPort {
    override fun statusOf(tenantId: Long): TenantStatus? = null

    override fun nameOf(tenantId: Long): String? = null

    /** 一个租户也没有 ⇒ 批量查询同样是空映射（本用例的建档路径不会走到这里）。 */
    override fun briefsOf(tenantIds: Collection<Long>): Map<Long, TenantBrief> = emptyMap()

    /** "平台上一个租户也没有"——本用例的建档路径根本不会走到这里（消费方是平台管理员）。 */
    override fun allTenants(): List<TenantBrief> = emptyList()
}

/**
 * 发件箱替身：只记录事件。
 *
 * 真实现要求"必须在业务事务内调用"（本用例没有 Spring 事务），因此这里不引入它——
 * 本用例要证明的是"拒绝发生在记录事件之前"，用一个只记账的替身即可。
 */
private class RecordingOutboxRecorder : OutboxRecorder {

    val recorded: MutableList<DomainEvent> = mutableListOf()

    override fun record(events: List<DomainEvent>) {
        recorded += events
    }
}
