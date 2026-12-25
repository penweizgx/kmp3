package com.kmpc.staffing.application.query

import com.kmpc.contracts.port.StructureQueryPort
import com.kmpc.contracts.port.TenantBrief
import com.kmpc.contracts.port.TenantViewPort
import com.kmpc.contracts.port.WorkspaceBrief
import com.kmpc.contracts.vo.ClazzBrief
import com.kmpc.contracts.vo.OrgNodeBrief
import com.kmpc.contracts.vo.OrgNodeType
import com.kmpc.contracts.vo.TenantStatus
import com.kmpc.staffing.domain.employee.Employee
import com.kmpc.staffing.domain.employee.EmployeeListFilter
import com.kmpc.staffing.domain.employee.EmployeeNumbering
import com.kmpc.staffing.domain.employee.EmployeeProfile
import com.kmpc.staffing.domain.employee.EmployeeSortKey
import com.kmpc.staffing.domain.employee.EmployeeStatus
import com.kmpc.staffing.domain.link.EmployeeAccountLink
import com.kmpc.staffing.domain.link.LinkStatus
import com.kmpc.staffing.domain.port.EmployeeAccountLinkRepository
import com.kmpc.staffing.domain.port.EmployeeRepository
import com.kmpc.staffing.domain.port.OpenTeachingRow
import com.kmpc.staffing.domain.port.TenantContextScope
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 工作空间清单装配的跨上下文端口调用次数护栏（纯单测，无库无 Spring）。
 * 同时覆盖真实形状 A（N 关联落 N 租户）与合成形状 B（N 关联落 1 租户，用于区分按租户批量与逐关联点查）。
 * 详见 `docs/backend/design-notes/staffing.md`。
 */
class WorkspaceAssemblyQueryCountTest {

    // ── 形状 B：同租户多条关联——把"按租户批量"与"按关联点查"区分开 ──────────────

    /**
     * **本批的护栏用例**：一个租户下的关联数从 1 增到 5 时，
     * ① 租户端口次数、② 组织端口**批量**次数、③ 组织端口**点查**次数，三组数字必须分别相等，
     * 并给出绝对预算。
     *
     * 改造前这里的三组数字是 `2 / 0 / 5`（每条关联各一次 `statusOf`、一次 `nameOf`、
     * 一次 `nodeName`），随关联数线性增长；改造后是 `1 / 1 / 0`，**与关联数无关**。
     */
    @Test
    fun `同一租户下的关联数从 1 增到 5 时，租户端口与组织端口调用次数都不变`() {
        val harness = Harness()
        harness.tenant(TENANT_A, "机构 A")
        harness.structure.put(UNIT_A, "总校")
        val first = harness.employee(TENANT_A, 1, "张三", unitId = UNIT_A)
        harness.link(TENANT_A, first)

        harness.resetCounters()
        val one = harness.service.findWorkspaces(ACCOUNT)
        val countsOfOne = harness.counts()

        repeat(4) { index ->
            val employeeId = harness.employee(TENANT_A, index + 2, "员工$index", unitId = UNIT_A)
            harness.link(TENANT_A, employeeId)
        }

        harness.resetCounters()
        val five = harness.service.findWorkspaces(ACCOUNT)
        val countsOfFive = harness.counts()

        println(
            "[端口计数] 同租户 1 条关联：租户端口=${countsOfOne.tenantCalls} " +
                "组织批量=${countsOfOne.structureBatchCalls} 组织点查=${countsOfOne.structurePointCalls}",
        )
        println(
            "[端口计数] 同租户 5 条关联：租户端口=${countsOfFive.tenantCalls} " +
                "组织批量=${countsOfFive.structureBatchCalls} 组织点查=${countsOfFive.structurePointCalls}",
        )

        assertEquals(1, one.size, "前置自检：1 条关联装配出 1 条工作空间")
        assertEquals(5, five.size, "前置自检：5 条关联装配出 5 条工作空间（同一个租户）")
        assertEquals(listOf(TENANT_A), five.map { it.tenantId }.distinct(), "都落在同一个租户上")

        // ① 与规模无关：三组数字逐项相等
        assertEquals(
            countsOfOne.tenantCalls,
            countsOfFive.tenantCalls,
            "租户端口的调用次数随关联数增长（${countsOfOne.tenantCalls} → ${countsOfFive.tenantCalls}）：" +
                "逐关联的 statusOf/nameOf 点查回来了",
        )
        assertEquals(
            countsOfOne.structureBatchCalls,
            countsOfFive.structureBatchCalls,
            "组织端口的批量调用次数随关联数增长（${countsOfOne.structureBatchCalls} → " +
                "${countsOfFive.structureBatchCalls}）：`nodeBriefs` 必须按**租户**调用一次，" +
                "而不是每条关联一次",
        )
        assertEquals(
            countsOfOne.structurePointCalls,
            countsOfFive.structurePointCalls,
            "组织端口的点查次数随关联数增长（${countsOfOne.structurePointCalls} → " +
                "${countsOfFive.structurePointCalls}）",
        )

        // ② 绝对预算：只依赖"租户数"，与关联数无关
        assertEquals(TENANT_CALL_BUDGET, countsOfFive.tenantCalls, "租户快照应整批调用一次")
        assertEquals(STRUCTURE_BATCH_BUDGET, countsOfFive.structureBatchCalls, "组织端口应每租户批量一次")
        assertEquals(0, countsOfFive.structurePointCalls, "组织端口不得再出现任何点查")
        assertEquals(1, countsOfFive.tenantScopeEntries, "同一租户的关联必须只进一次租户上下文")
        assertEquals(
            5,
            countsOfFive.employeeCalls,
            "员工点查仍是每关联一次（残留项，见 StaffDirectoryQueryService 的 KDoc）",
        )
    }

    // ── 形状 A：真实形状（一账号一租户一条关联） ─────────────────────────────────

    /**
     * 生产真实形状：关联数随租户数同步增长时，
     * ① 租户端口**恒 1 次**（与关联数无关）、② 组织端口点查**恒 0 次**、
     * ③ 组织端口批量恰好**每租户 1 次**（不是每条关联 1 次、更不是每个节点 1 次）。
     *
     * ⚠️ 这条用例**不**断言"总次数不变"：本路径做不到，理由见类 KDoc 的形状 A 说明。
     * 它钉住的是"不该随关联数增长的那两个数字确实没随关联数增长"。
     */
    @Test
    fun `关联跨 N 个租户时，租户端口恒 1 次、组织端口点查恒 0 次、批量恰好每租户一次`() {
        val harness = Harness()
        val tenants = listOf(TENANT_A, TENANT_B, TENANT_C)
        tenants.forEachIndexed { index, tenantId ->
            harness.tenant(tenantId, "机构$index")
            harness.structure.put(UNIT_A + index, "总校$index")
            val employeeId = harness.employee(tenantId, 1, "员工$index", unitId = UNIT_A + index)
            harness.link(tenantId, employeeId)
        }

        harness.resetCounters()
        val workspaces = harness.service.findWorkspaces(ACCOUNT)
        val counts = harness.counts()

        println(
            "[端口计数] 3 个租户 3 条关联：租户端口=${counts.tenantCalls} " +
                "组织批量=${counts.structureBatchCalls} 组织点查=${counts.structurePointCalls} " +
                "租户上下文=${counts.tenantScopeEntries}",
        )

        assertEquals(tenants, workspaces.map { it.tenantId }, "顺序仍按租户 id 升序")
        assertEquals(TENANT_CALL_BUDGET, counts.tenantCalls, "租户快照与关联数无关，恒 1 次")
        assertEquals(0, counts.structurePointCalls, "组织端口不得再出现任何点查")
        assertEquals(
            tenants.size,
            counts.structureBatchCalls,
            "组织端口应恰好每租户一次批量（租户分表下每租户至少一条语句，这个下界无法再降）",
        )
        assertEquals(tenants.size, counts.employeeCalls, "员工点查每关联一次（本形状下即每租户一次）")
        assertEquals(tenants.size, counts.tenantScopeEntries, "每租户进一次租户上下文")
    }

    // ── 内容一致：批量装配与"逐条点查"逐字一致 ──────────────────────────────────

    /**
     * 纯性能改造的**内容护栏**：批量装配出来的清单与"逐条点查"口径
     * （`statusOf` / `nameOf` / `nodeName` 逐关联现算 = **改造前**的实现）**逐字一致**。
     *
     * 覆盖三条最容易在改造中漂移的口径：
     * 1. 非 ACTIVE 的租户被筛掉（`SUSPENDED`）——且**不进入它的租户上下文**；
     * 2. 关联指向的租户在 `p_tenant` 里不存在，同一条拒绝路径；
     * 3. 组织树里查不到的节点：`unitName` 给 `null`（不是空串、不是异常），
     *    而 `employeeName` 在员工缺失时给**空串**——两条缺失语义本来就不同，必须各自保持。
     */
    @Test
    fun `批量装配的结果与逐条点查逐字一致，含非 ACTIVE 租户与缺失节点`() {
        val harness = Harness()
        harness.tenant(TENANT_A, "机构 A")
        harness.tenant(TENANT_B, "机构 B")
        harness.tenant(TENANT_C, "已停用机构", status = TenantStatus.SUSPENDED)
        harness.structure.put(UNIT_A, "总校")
        // UNIT_B_MISSING 刻意不登记：节点从组织树里消失（被删或 id 不属于本租户）

        val employeeA = harness.employee(TENANT_A, 1, "张三", unitId = UNIT_A)
        val employeeB = harness.employee(TENANT_B, 1, "李四", unitId = UNIT_B_MISSING)
        val employeeC = harness.employee(TENANT_C, 1, "王五", unitId = UNIT_A)
        val employeeMissingTenant = harness.employee(TENANT_MISSING, 1, "赵六", unitId = UNIT_A)

        harness.link(TENANT_A, employeeA)
        harness.link(TENANT_B, employeeB)
        harness.link(TENANT_C, employeeC)
        harness.link(TENANT_MISSING, employeeMissingTenant)

        harness.resetCounters()
        val actual = harness.service.findWorkspaces(ACCOUNT)
        val expected = pointQueryReference(
            harness,
            listOf(TENANT_A, TENANT_B, TENANT_C, TENANT_MISSING),
        )

        assertEquals(expected, actual, "批量装配必须与逐条点查逐字一致（字段、顺序、缺失语义）")

        // 再逐字段点一遍，避免"两边同样地错"掩盖回归
        assertEquals(listOf(TENANT_A, TENANT_B), actual.map { it.tenantId }, "只列存在的 ACTIVE 租户，按 id 升序")
        assertEquals(listOf("机构 A", "机构 B"), actual.map { it.tenantName })
        assertEquals(listOf(employeeA, employeeB), actual.map { it.employeeId })
        assertEquals(listOf("张三", "李四"), actual.map { it.employeeName })
        assertEquals("总校", actual[0].unitName)
        assertNull(actual[1].unitName, "组织树里没有这个节点 ⇒ unitName 为 null（不是空串）")
        assertTrue(actual.all { !it.platformAdmin }, "员工关系路径的工作空间都不是平台管理员")
        assertTrue(
            actual.all { it.tenantStatus == TenantStatus.ACTIVE },
            "这条路径的 tenantStatus 恒为 ACTIVE（非 ACTIVE 的租户根本不会被列出）",
        )
        assertEquals(
            listOf(TENANT_A, TENANT_B),
            harness.scope.entered,
            "非 ACTIVE 与不存在的租户都必须在**进入租户上下文之前**被筛掉",
        )
    }

    /**
     * "逐条点查"口径的**参照实现**（= 改造前的实现）。
     *
     * 刻意写在测试里而不是"回旧实现再跑一遍"：旧实现会被后续改动带走，
     * 而这条用例要在**任何**时候都能回答"批量结果与逐条点查是否仍一致"。
     *
     * 它会把本类的计数替身推高，因此只允许在**已经取完计数**之后调用。
     */
    private fun pointQueryReference(harness: Harness, tenantIds: List<Long>): List<WorkspaceBrief> =
        tenantIds
            .sorted()
            .mapNotNull { tenantId ->
                val status = harness.tenantView.statusOf(tenantId) ?: return@mapNotNull null
                if (status != TenantStatus.ACTIVE) return@mapNotNull null
                val link = harness.links.findActiveByAccount(ACCOUNT).single { it.tenantId == tenantId }
                val employee = harness.employees.findById(link.employeeId)
                WorkspaceBrief(
                    tenantId = tenantId,
                    tenantName = harness.tenantView.nameOf(tenantId) ?: tenantId.toString(),
                    employeeId = employee?.id ?: link.employeeId,
                    employeeName = employee?.name ?: "",
                    unitName = employee?.let { harness.structure.nodeName(it.unitId) },
                    platformAdmin = false,
                    tenantStatus = status,
                )
            }

    /** 一次装配的五个计数（见类 KDoc 的"两种形状"）。 */
    private data class Counts(
        val tenantCalls: Int,
        val structureBatchCalls: Int,
        val structurePointCalls: Int,
        val employeeCalls: Int,
        val tenantScopeEntries: Int,
    )

    private companion object {
        const val ACCOUNT = 7_000_000_000_001L

        /** 与 staffing 的保留号段一致（`docs/TESTING.md`）；本类不连库，仅用于生成形状合法的 id。 */
        const val TENANT_A = 9_000_701L
        const val TENANT_B = 9_000_702L
        const val TENANT_C = 9_000_703L

        /** 关联指向但 `p_tenant` 里不存在的租户（走"查无此租户"的拒绝路径）。 */
        const val TENANT_MISSING = 9_000_799L

        const val UNIT_A = 9_007_010_000_002L
        const val UNIT_B_MISSING = 9_007_010_000_003L

        /** 租户端口的预算：整批一次，**与关联数、租户数都无关**。 */
        const val TENANT_CALL_BUDGET = 1

        /** 组织端口的批量预算（形状 B 只有一个租户）：一次。 */
        const val STRUCTURE_BATCH_BUDGET = 1
    }

    /** 被测服务 + 一批计数替身。 */
    private class Harness {
        val tenantView = CountingTenantViewPort()
        val structure = CountingStructureQueryPort()
        val links = FakeEmployeeAccountLinkRepository()
        val employees = FakeEmployeeRepository()
        val scope = RecordingTenantScope()

        val service = StaffDirectoryQueryService(
            links = links,
            employees = employees,
            structure = structure,
            tenantView = tenantView,
            tenantScope = scope,
        )

        fun tenant(id: Long, name: String, status: TenantStatus = TenantStatus.ACTIVE) {
            tenantView.put(TenantBrief(tenantId = id, name = name, status = status))
        }

        /** 登记一名在职员工，返回它的员工 id（`租户 id(7) + 序号(5)`）。 */
        fun employee(tenantId: Long, sequence: Int, name: String, unitId: Long): Long {
            val employeeId = EmployeeNumbering.employeeId(tenantId, sequence)
            employees.put(
                Employee.rehydrate(
                    employeeId = employeeId,
                    tenantId = tenantId,
                    profile = EmployeeProfile(name = name, phone = phoneOf(tenantId, sequence), onboardedAt = Instant.EPOCH),
                    unitId = unitId,
                    departmentIds = emptySet(),
                    teachings = emptyList(),
                    roleCodes = emptySet(),
                    status = EmployeeStatus.ACTIVE,
                    resignedAt = null,
                    recordedAt = Instant.EPOCH,
                    version = 1,
                ),
            )
            return employeeId
        }

        fun link(tenantId: Long, employeeId: Long) {
            links.add(
                EmployeeAccountLink.rehydrate(
                    linkId = tenantId * 1_000 + (employeeId % 1_000),
                    tenantId = tenantId,
                    accountId = ACCOUNT,
                    employeeId = employeeId,
                    status = LinkStatus.ACTIVE,
                    linkedAt = Instant.EPOCH,
                    revokedAt = null,
                    revokedReason = null,
                    version = 1,
                ),
            )
        }

        fun resetCounters() {
            tenantView.reset()
            structure.reset()
            employees.calls = 0
            scope.entered.clear()
        }

        fun counts() = Counts(
            tenantCalls = tenantView.calls,
            structureBatchCalls = structure.batchCalls,
            structurePointCalls = structure.pointCalls,
            employeeCalls = employees.calls,
            tenantScopeEntries = scope.entered.size,
        )

        /** 保留号段 `1399999xxxx`（`docs/TESTING.md`）：用租户与序号派生，保证唯一且可复现。 */
        private fun phoneOf(tenantId: Long, sequence: Int): String =
            "1399999${(tenantId % 100).toString().padStart(2, '0')}${sequence.toString().padStart(2, '0')}"
    }

    /**
     * `TenantViewPort` 的计数替身：**点查与批量合并计数**（[calls]）——这正是护栏对象，
     * 分开数就看不出"逐关联点查又回来了"。
     */
    private class CountingTenantViewPort : TenantViewPort {
        private val briefs = mutableMapOf<Long, TenantBrief>()

        var calls: Int = 0
            private set

        fun reset() {
            calls = 0
        }

        fun put(brief: TenantBrief) {
            briefs[brief.tenantId] = brief
        }

        override fun statusOf(tenantId: Long): TenantStatus? {
            calls++
            return briefs[tenantId]?.status
        }

        override fun nameOf(tenantId: Long): String? {
            calls++
            return briefs[tenantId]?.name
        }

        override fun briefsOf(tenantIds: Collection<Long>): Map<Long, TenantBrief> {
            calls++
            return tenantIds.distinct().mapNotNull { briefs[it] }.associateBy { it.tenantId }
        }

        override fun allTenants(): List<TenantBrief> {
            calls++
            return briefs.values.sortedBy { it.tenantId }
        }
    }

    /**
     * `StructureQueryPort` 的计数替身：点查（[pointCalls]）与批量（[batchCalls]）**分开计数**——
     * 合起来数会让"批量 1 次"与"点查 1 次"看起来一样，而本类的护栏正是这两者的差别。
     */
    private class CountingStructureQueryPort : StructureQueryPort {
        private val names = mutableMapOf<Long, String>()

        var pointCalls: Int = 0
            private set

        var batchCalls: Int = 0
            private set

        fun reset() {
            pointCalls = 0
            batchCalls = 0
        }

        fun put(nodeId: Long, name: String) {
            names[nodeId] = name
        }

        override fun existsNode(nodeId: Long): Boolean {
            pointCalls++
            return names.containsKey(nodeId)
        }

        override fun nodeName(nodeId: Long): String? {
            pointCalls++
            return names[nodeId]
        }

        override fun nodeType(nodeId: Long): OrgNodeType? {
            pointCalls++
            return if (names.containsKey(nodeId)) OrgNodeType.CAMPUS else null
        }

        override fun unitOf(nodeId: Long): Long? {
            pointCalls++
            return if (names.containsKey(nodeId)) nodeId else null
        }

        override fun fullPath(nodeId: Long): String? {
            pointCalls++
            return names[nodeId]
        }

        override fun nodeBriefs(nodeIds: Collection<Long>): Map<Long, OrgNodeBrief> {
            batchCalls++
            return nodeIds.distinct()
                .mapNotNull { nodeId -> names[nodeId]?.let { nodeId to it } }
                .associate { (nodeId, name) -> nodeId to OrgNodeBrief(nodeId = nodeId, name = name, fullPath = name) }
        }

        @Deprecated("V4 起班级不在组织树内（见 ClazzQueryPort）；本端口只据点与部门。")
        override fun existsOpenClazz(clazzId: Long): Boolean = false

        @Deprecated("V4 起班级不在组织树内（见 ClazzQueryPort）；本端口只据点与部门。")
        override fun activeClazzIds(campusId: Long): List<Long> = emptyList()

        @Deprecated("V4 起班级不在组织树内（见 ClazzQueryPort）；本端口只据点与部门。")
        override fun clazzBrief(clazzIds: Collection<Long>): List<ClazzBrief> = emptyList()
    }

    /** 关联仓储替身：关联表是平台表，本路径只用 `findActiveByAccount` 一个入口。 */
    private class FakeEmployeeAccountLinkRepository : EmployeeAccountLinkRepository {
        private val all = mutableListOf<EmployeeAccountLink>()

        fun add(link: EmployeeAccountLink) {
            all += link
        }

        override fun findActiveByAccount(accountId: Long): List<EmployeeAccountLink> =
            all.filter { it.accountId == accountId && it.isActive }.sortedBy { it.tenantId }

        override fun findActiveByAccountAndTenant(accountId: Long, tenantId: Long): EmployeeAccountLink? =
            findActiveByAccount(accountId).firstOrNull { it.tenantId == tenantId }

        override fun findActiveByEmployee(tenantId: Long, employeeId: Long): EmployeeAccountLink? =
            all.firstOrNull { it.tenantId == tenantId && it.employeeId == employeeId && it.isActive }

        override fun findActiveByEmployees(
            tenantIds: Collection<Long>,
            employeeIds: Collection<Long>,
        ): List<EmployeeAccountLink> =
            all.filter { it.tenantId in tenantIds && it.employeeId in employeeIds && it.isActive }

        override fun findAllByAccountAndTenant(accountId: Long, tenantId: Long): List<EmployeeAccountLink> =
            all.filter { it.accountId == accountId && it.tenantId == tenantId }

        override fun save(link: EmployeeAccountLink) {
            all += link
        }
    }

    /** 员工仓储替身：本路径只走 `findById`，其余方法返回"什么也没有"。 */
    private class FakeEmployeeRepository : EmployeeRepository {
        private val all = mutableMapOf<Long, Employee>()

        /** 自上次 [Harness.resetCounters] 以来 `findById` 被调了几次。 */
        var calls: Int = 0

        fun put(employee: Employee) {
            all[employee.id] = employee
        }

        override fun findById(employeeId: Long): Employee? {
            calls++
            return all[employeeId]
        }

        override fun findByPhone(phone: String): Employee? = all.values.firstOrNull { it.phone == phone }

        /**
         * 分页读侧的两个方法：本类走的是**工作空间清单**路径（只用 `findById`），与它们无关。
         *
         * 2026-10-05 的分页改造把 `findAll()` / `findByUnit()` 换成了这两个，替身必须补齐新契约；
         * 抛异常而不是返回空集——真被调到要立刻炸出来（`docs/TESTING.md` 的 `f97b875` 教训）。
         */
        override fun countByFilter(filter: EmployeeListFilter): Long =
            throw UnsupportedOperationException("本用例不走员工列表读侧")

        override fun findPageByFilter(
            filter: EmployeeListFilter,
            sort: List<EmployeeSortKey>,
            offset: Int,
            limit: Int,
        ): List<Employee> = throw UnsupportedOperationException("本用例不走员工列表读侧")

        override fun findByOpenTeaching(clazzId: Long): List<Employee> = emptyList()

        /**
         * 班级任教名单读侧（`UC-Q5` / F4-A，2026-10-05 新增的端口方法）：本类走的是
         * **工作空间清单**路径，与它无关；抛异常而不是返回空集——真被调到要立刻炸出来。
         */
        override fun findOpenTeachingRows(clazzId: Long): List<OpenTeachingRow> =
            throw UnsupportedOperationException("本用例不走班级任教名单读侧")

        override fun countActiveByRoleCodes(roleCodes: Collection<String>): Long = 0

        override fun countActiveByRoleCode(roleCode: String): Long = 0

        override fun maxIssuedEmployeeSequence(): Int =
            all.keys.maxOfOrNull { EmployeeNumbering.employeeSequenceOf(it) } ?: 0

        override fun save(employee: Employee) {
            all[employee.id] = employee
        }
    }

    /**
     * 租户上下文替身：记录进入过哪些租户。
     *
     * 记录本身就是一条断言：非 ACTIVE 与不存在的租户必须**在进入上下文之前**被筛掉——
     * 否则"看一眼清单"就会在进不去的租户上建立上下文（后续任何一次误用都读到了那个租户的表）。
     */
    private class RecordingTenantScope : TenantContextScope {
        val entered = mutableListOf<Long>()

        override fun <T> runWith(tenantId: Long, block: () -> T): T {
            entered += tenantId
            return block()
        }
    }
}
