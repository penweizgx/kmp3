package com.kmpc.staffing.application.query

import com.kmpc.contracts.port.ClazzQueryPort
import com.kmpc.contracts.port.StructureQueryPort
import com.kmpc.contracts.vo.ClazzBrief
import com.kmpc.contracts.vo.OrgNodeBrief
import com.kmpc.contracts.vo.TeachingType
import com.kmpc.staffing.application.EmployeeNotFoundException
import com.kmpc.staffing.domain.employee.Employee
import com.kmpc.staffing.domain.employee.EmployeeDeletionPolicy
import com.kmpc.staffing.domain.employee.EmployeeListFilter
import com.kmpc.staffing.domain.employee.EmployeeStatus
import com.kmpc.staffing.domain.employee.Gender
import com.kmpc.staffing.domain.employee.TeachingAssignment
import com.kmpc.staffing.domain.port.EmployeeAccountLinkRepository
import com.kmpc.staffing.domain.port.EmployeeRepository
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * 员工查询服务（REST 读侧）。
 *
 * 与 `StaffDirectoryQueryService` 的分工：那个实现**跨上下文端口**（回答 identity 的问题），
 * 这个服务于**本上下文自己的 REST 端点**（员工列表/详情）。
 * 两者共用同一批仓储，因此不会出现"接口看到的和端口看到的不是同一份数据"。
 *
 * ## 装配是**整页批量**的（2026-10-04，审计结论 #1a）
 *
 * 列表与详情共用 [assemble]：先把整页要用的名称/关联**各一次**取回来，再在内存里逐行装配。
 * 改造前是逐员工逐字段点查，量级
 * `(4 + 部门数 + 去重校区数 [+1 若该员工有任教]) × 员工数` 次往返 + 1 次 `findAll`，
 * 列表页耗时随人数线性增长。
 *
 * ⚠️ **不要退回逐行点查**，也**不要指望"多次调用共享一级缓存"**：本服务没有事务，
 * `spring.jpa.open-in-view=false`（`app/kmp3-app/src/main/resources/application.properties`），
 * 每次端口/仓储调用各自开一个 `EntityManager`，一级缓存**不跨调用复用** ⇒ 每次点查都是真打库。
 * 唯一的着力点是"少发调用"：批量端口、批量仓储方法、`@Fetch(SUBSELECT)`（见 `EmployeeEntity`）。
 *
 * 查询次数由 `EmployeeListQueryCountIT` 把守（1 名与 5 名员工的三组数字必须相等）。
 */
open class EmployeeQueryService(
    private val employees: EmployeeRepository,
    private val links: EmployeeAccountLinkRepository,
    private val structure: StructureQueryPort,
    private val clazzes: ClazzQueryPort,
    private val clock: Clock,
) {

    /**
     * 本租户员工列表的一页（筛选、分页与白名单排序均下推 SQL）。
     * 先校验排序再执行 count（与列表查询共用条件构造器），越界页直接返回空页。详见 `docs/backend/design-notes/staffing.md`。
     */
    fun page(
        filter: EmployeeListFilter = EmployeeListFilter(),
        request: EmployeePageRequest = EmployeePageRequest(),
    ): EmployeePage<EmployeeView> {
        val sortKeys = EmployeeSort.parse(request.sort)
        val total = employees.countByFilter(filter)
        if (total == 0L || request.offset >= total) {
            return EmployeePage(emptyList(), request.page, request.size, total)
        }
        return EmployeePage(
            items = assemble(employees.findPageByFilter(filter, sortKeys, request.offset, request.size)),
            page = request.page,
            size = request.size,
            total = total,
        )
    }

    /** 员工详情。 */
    fun get(employeeId: Long): EmployeeView =
        assemble(listOf(employees.findById(employeeId) ?: throw EmployeeNotFoundException(employeeId))).single()

    /**
     * 整页装配：**先批量取数，再逐行组装**。
     *
     * 取数顺序只有一条依赖：[StructureQueryPort.nodeBriefs] 的入参需要
     * "任教校区 id"，而它来自上一步的班级快照（`ClazzBrief.campusId`）。
     * 因此是"班级 → 组织节点 → 有效关联 → 拼视图"四步，每步**一次**调用：
     *
     * | 步骤 | 调用 | 次数 |
     * | --- | --- | --- |
     * | 匹配条数 | `countByFilter`（[page] 专用；JPQL `count` 不加载集合） | 1 |
     * | 本页 id | `findPageByFilter` 的第一段（标量投影，`limit`/`offset` 在这里生效） | 1 |
     * | 员工 | `findPageByFilter` 的第二段（`where e.id in (:ids)`）+ 三个集合表由 `@Fetch(SUBSELECT)` 批量取 | 1 + 3 |
     * | 班级快照 | `clazzBriefs(整页去重后的班级 id)` | 1 |
     * | 组织节点 | `nodeBriefs(单位 ∪ 部门 ∪ 任教校区)` | 1 |
     * | 有效关联 | `findActiveByEmployees(租户集合, 员工集合)` | 1 |
     *
     * 这些步骤都不随员工数（也不随部门数、校区数）增长——这是本次改造的全部内容，
     * 响应字段与装配口径**一字未改**。分页（2026-10-05）在此基础上多两条（`count` 与"本页 id"），
     * 但把**行数**从"全租户"切到 ≤ `size`；"本页 id"那一段的必要性见
     * `JpaEmployeeRepository.findPageByFilter` 的 KDoc（集合子查询不带上层的 `limit`），
     * 完整账目见 `query-readmodels.md`。
     */
    private fun assemble(employeesInPage: List<Employee>): List<EmployeeView> {
        if (employeesInPage.isEmpty()) return emptyList()

        // ① 班级快照：整页一次。不存在的 id 不出现在结果里（按 id 建映射，不按下标对齐）。
        //    没有任教段时**不发这次跨上下文查询**：空清单的批量查询没有意义，
        //    还会白白走一次别的上下文的端口（`clazzBriefs` 是跨上下文调用，不是本地查询）。
        val clazzIds = employeesInPage.flatMap { employee -> employee.teachings.map { it.clazzId } }.distinct()
        val clazzBriefs = if (clazzIds.isEmpty()) {
            emptyMap()
        } else {
            clazzes.clazzBriefs(clazzIds).associateBy { it.clazzId }
        }

        // ② 组织节点（单位 + 部门 + 任教的校区）：整页一次取回"名字 + 全路径"。
        //    任教校区 id 来自班级快照——这正是本步骤必须排在 ① 之后的原因。
        val nodeIds = (
            employeesInPage.map { it.unitId } +
                employeesInPage.flatMap { it.departmentIds } +
                clazzBriefs.values.map { it.campusId }
            ).distinct()
        val nodes = structure.nodeBriefs(nodeIds)

        // ③ 有效账号关联：整页一次。
        //    按 `(租户, 员工)` 建映射：列表可能跨租户取数（表级隔离下同一个请求只涉及一个租户，
        //    但把租户并进查询条件里，查询次数才不会随租户数增长）。
        val activeLinks = links
            .findActiveByEmployees(
                tenantIds = employeesInPage.map { it.tenantId }.distinct(),
                employeeIds = employeesInPage.map { it.id },
            )
            .associateBy { it.tenantId to it.employeeId }

        return employeesInPage.map { employee ->
            employee.toView(clazzBriefs, nodes, activeLinks[employee.tenantId to employee.id]?.accountId)
        }
    }

    /**
     * 员工 → 视图（装配展示用的名称，并做敏感字段脱敏）。
     *
     * 装配放在读侧而不是写侧：名称会随组织改名而变，把名字存进员工表就必然漂移
     * （与"手机号只在员工档案里"同一条理由——那里存的是人事事实，不是展示快照）。
     *
     * ## 名称从哪来（V4 端口分工）
     *
     * - **单位 / 部门**：组织节点，走 [StructureQueryPort]；
     * - **班级**：走 [ClazzQueryPort]，且用**展示名**（`displayName`，升级制为
     *   `"年级·班级名"`）而不是原始名——展示名由供应方按**业务今天**解析目标学期后合成，
     *   消费方**不得**自己拼（拼不出来，也没有学期上下文）；它随日历变化，
     *   因此每次读都现取、不落库。
     * - ⚠️ V4 起班级不在组织树里：`nodeName(clazzId)` 对班级恒为 `null`
     *   （V3 混用两个概念留下的缺陷，见 `ClazzQueryPort` 的 KDoc）。
     *
     * 本方法**只做内存装配**（入参是整页预取好的快照）：任何"再查一次名字/关联"的写法都会把
     * N+1 带回来（量级公式与 `open-in-view=false` 的理由见类 KDoc）。
     */
    private fun Employee.toView(
        clazzBriefs: Map<Long, ClazzBrief>,
        nodes: Map<Long, OrgNodeBrief>,
        accountId: Long?,
    ): EmployeeView {
        val now = clock.instant()
        // 节点缺失（不存在 / 已删除 / 不属于本租户）⇒ 名字与路径都是 null，
        // 与逐次调用 `nodeName` / `fullPath` 的行为逐字一致。
        fun nodeName(nodeId: Long): String? = nodes[nodeId]?.name
        fun fullPath(nodeId: Long): String? = nodes[nodeId]?.fullPath

        val campusIds = clazzBriefs.values.map { it.campusId }
        val campusNames = campusIds.distinct().associateWith { nodeName(it) }
        return EmployeeView(
            employeeId = id,
            tenantId = tenantId,
            name = name,
            phone = maskPhone(phone),
            gender = profile.gender,
            genderName = profile.gender?.displayName,
            idCardNo = maskIdCardNo(profile.idCardNo),
            address = profile.address,
            unitId = unitId,
            unitName = nodeName(unitId),
            unitPath = fullPath(unitId),
            departments = departmentIds.sorted().map { NodeRef(it, nodeName(it)) },
            teachings = teachings
                .sortedWith(compareByDescending<TeachingAssignment> { it.isOpen }.thenBy { it.fromDate })
                .map { it.toView(clazzBriefs[it.clazzId], campusNames) },
            explicitRoleCodes = roleCodes.sorted(),
            derivedRoleCodes = derivedRoleCodes().sorted(),
            status = status,
            accountId = accountId,
            resigned = resigned,
            resignedAt = resignedAt,
            onboardedAt = onboardedAt,
            // 1 小时窗口内的员工可被直接删除（前端据此决定是否显示"直接删除"按钮）
            canPurgeDirectly = !EmployeeDeletionPolicy.isBeyondGrace(recordedAt, now) || resigned,
            recordedAt = recordedAt,
        )
    }

    /**
     * 任教段视图。
     *
     * [ClazzBrief] 为 null 表示班级查不到（已删除，或供应方没返回该 id）：
     * 此时 [TeachingAssignmentView.clazzId] 仍照常给出——任教段是**本上下文的事实**，
     * 班级档案缺失不该让整条记录消失（前端要能看见"这个班还在任教关系里"）。
     */
    private fun TeachingAssignment.toView(
        clazzBrief: ClazzBrief?,
        campusNames: Map<Long, String?>,
    ): TeachingAssignmentView = TeachingAssignmentView(
        clazzId = clazzId,
        clazzName = clazzBrief?.displayName,
        campusId = clazzBrief?.campusId,
        campusName = clazzBrief?.campusId?.let { campusNames[it] },
        type = type,
        typeName = type.displayName,
        fromDate = fromDate,
        endDate = endDate,
        isOpen = isOpen,
        derivedRoleCode = type.roleCode,
    )

    companion object {

        /**
         * 手机号脱敏（保留前 3 后 4）。
         *
         * 与身份证号同一取舍：列表与详情都是**给人看的**，而手机号是个人信息；
         * 需要完整号码的场景（发短信）在服务端内部完成，不需要经过 REST 响应。
         */
        fun maskPhone(phone: String): String =
            if (phone.length < 7) phone else "${phone.take(3)}****${phone.takeLast(4)}"

        /**
         * 身份证号脱敏（保留前 3 后 4）。
         *
         * 需求把身份证号列为档案字段，而仓库没有字段级加密基座（P6 口径：明文存 +
         * 展示脱敏）。脱敏只保留"能核对是不是同一个号"所需的最小信息：
         * 前 3 位（地区）+ 后 4 位（校验位与顺序），中间一律星号。
         */
        fun maskIdCardNo(idCardNo: String?): String? = idCardNo?.let {
            if (it.length < 7) "****" else "${it.take(3)}${"*".repeat(it.length - 7)}${it.takeLast(4)}"
        }

        /** 把 `Instant` 转成业务日期（UTC 口径，与 `EmployeeDeletionPolicy` 一致）。 */
        fun toLocalDate(instant: Instant): LocalDate = LocalDate.ofInstant(instant, ZoneOffset.UTC)
    }
}

/** 员工视图（REST 出参；名称字段由读侧装配，敏感字段已脱敏）。 */
data class EmployeeView(
    val employeeId: Long,
    val tenantId: Long,
    val name: String,
    /** 手机号（**已脱敏**，如 `138****0000`）。 */
    val phone: String,
    val gender: Gender?,
    /** 性别中文名（展示用；与枚举分开返回，免得前端各写一份映射）。 */
    val genderName: String?,
    /** 身份证号（**已脱敏**）；未填写为 null。 */
    val idCardNo: String?,
    val address: String?,
    /** 所属单位 id（总部或校区）。 */
    val unitId: Long,
    val unitName: String?,
    /** 单位全路径（顶层单位就是它自己的名字）。 */
    val unitPath: String?,
    /** 兼任的下属部门。 */
    val departments: List<NodeRef>,
    /** 班级任教段（开放段在前，同组内按起始日期升序）。 */
    val teachings: List<TeachingAssignmentView>,
    /** **显式授予**的角色 code。 */
    val explicitRoleCodes: List<String>,
    /** 由任教段**派生**的角色 code（只算开放段）。 */
    val derivedRoleCodes: List<String>,
    val status: EmployeeStatus,
    /** 当前有效关联的账号 id；未关联为 null。 */
    val accountId: Long?,
    val resigned: Boolean,
    val resignedAt: Instant?,
    val onboardedAt: Instant,
    /** 现在能否**直接**彻底删除（建档 1 小时内，或已注销）。 */
    val canPurgeDirectly: Boolean,
    /** 建档**落库**时刻（`opt_created_at` 的投影）；1 小时窗口的基准。 */
    val recordedAt: Instant?,
)

/**
 * 任教段视图。
 *
 * 同时给出 [type]（枚举名，供程序判断）与 [typeName]（中文名，供展示）：
 * 前端各写一份枚举→中文的映射必然漂移，而后端已经有这份映射（`TeachingType.displayName`）。
 */
data class TeachingAssignmentView(
    val clazzId: Long,
    /**
     * 班级**展示名**（`ClazzBrief.displayName`：升级制为 `"年级·班级名"`，非升级制即班级名）。
     *
     * 由供应方按业务今天解析目标学期后合成，本上下文不拼、不落库；班级查不到时为 null。
     */
    val clazzName: String?,
    /** 班级所属校区 id（跨校区任教时它与员工的单位不同）。 */
    val campusId: Long?,
    /** 校区名（校区是组织节点，仍由 `StructureQueryPort` 回答）。 */
    val campusName: String?,
    val type: TeachingType,
    val typeName: String,
    val fromDate: LocalDate,
    val endDate: LocalDate?,
    val isOpen: Boolean,
    /** 该任教类型派生的角色 code（前端展示"角色信息"用）。 */
    val derivedRoleCode: String,
)

/** 组织节点引用（id + 展示名）。 */
data class NodeRef(val nodeId: Long, val name: String?)
