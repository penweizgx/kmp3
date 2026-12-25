package com.kmpc.staffing.infrastructure.supplier

import com.kmpc.contracts.port.ClazzQueryPort
import com.kmpc.contracts.port.ClazzTeachingSpec
import com.kmpc.contracts.port.StaffingValidationPort
import com.kmpc.contracts.port.TenantRoleProvisioningPort
import com.kmpc.contracts.vo.TeachingType
import com.kmpc.platform.domain.requireInvariant
import com.kmpc.platform.outbox.OutboxRecorder
import com.kmpc.staffing.application.EmployeeNotFoundException
import com.kmpc.staffing.application.command.OutboxAwareHandler
import com.kmpc.staffing.domain.employee.Employee
import com.kmpc.staffing.domain.port.EmployeeRepository
import com.kmpc.staffing.domain.port.TenantIdProvider
import org.springframework.transaction.support.TransactionTemplate
import com.kmpc.contracts.port.TeacherRoleCodes
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * `StaffingValidationPort` 真实实现（替换 org 侧 permissive 桩）：校验在职员工并按类型差量维护任教段（允许跨校区）。
 * 首次分配任教时幂等懒开通三类内置教师角色。详见 `docs/backend/design-notes/staffing.md`。
 */
open class StaffingValidationAdapter(
    private val employees: EmployeeRepository,
    /**
     * 班级查询端口（org 供应）。
     *
     * ⚠️ **V4 起班级不再走 `StructureQueryPort`**：班级不在组织树里（不进 `t_org_node`），
     * `nodeType(clazzId) == OrgNodeType.CLAZZ` 对班级恒为 `false`（`nodeType` 返回 `null`），
     * 于是每一次任教分配都会被判成"班级不存在"。判"这个 id 是不是班级"只有一个正确来源：
     * [ClazzQueryPort.exists]。
     */
    private val clazzes: ClazzQueryPort,
    private val tenantIds: TenantIdProvider,
    private val roleProvisioning: TenantRoleProvisioningPort,
    private val clock: Clock,
    outbox: OutboxRecorder,
    private val tenantTransactions: TransactionTemplate? = null,
) : OutboxAwareHandler(outbox), StaffingValidationPort {

    /**
     * 校验这批 id 都是**在职**员工，返回不合法清单。
     *
     * 返回清单而不是抛异常：org 侧要一次性把"哪几个 id 不合法"报给调用方
     * （逐个抛异常会让用户改一个试一次）。空清单 = 全部合法。
     */
    override fun validateTeachers(teacherIds: Collection<Long>): List<Long> {
        if (teacherIds.isEmpty()) return emptyList()
        return teacherIds.filter { employeeId ->
            val employee = employees.findById(employeeId)
            employee == null || employee.resigned
        }
    }

    /**
     * 分配任教（开班/改班的教师名单）：按类型做差量，维护任教段（同一事务）。
     *
     * 差量算法（对每个**非 null** 的类型名单）：
     * ```
     * 目标集合 = spec 里该类型的员工集合
     * 现状集合 = 库中该班该类型的开放任教段对应的员工集合
     * 新增 = 目标 - 现状  → employee.assignTeaching(...)  发 E8
     * 解除 = 现状 - 目标  → employee.releaseTeaching(...) 发 E9
     * ```
     * 班主任是**单值**（`headTeacherId: Long?`）：传了就表示"班主任换成他"，
     * 原来那位（若不同）被解除——换班主任是同一个动作的两半，不该拆成两次调用。
     */
    override fun assignTeaching(
        clazzId: Long,
        campusId: Long,
        spec: ClazzTeachingSpec,
        fromDate: LocalDate,
    ) {
        val tenantId = tenantIds.currentTenantId()
        val roles = roleProvisioning.prepareTeacherRoles(tenantId)
        val transactions = tenantTransactions
        if (transactions == null) {
            assignTeachingInTenant(tenantId, clazzId, spec, fromDate, roles)
        } else {
            transactions.executeWithoutResult { assignTeachingInTenant(tenantId, clazzId, spec, fromDate, roles) }
        }
    }

    private fun assignTeachingInTenant(
        tenantId: Long,
        clazzId: Long,
        spec: ClazzTeachingSpec,
        fromDate: LocalDate,
        ensureRoles: () -> TeacherRoleCodes,
    ) {
        // 班级必须存在：不存在说明调用方给了错 id，静默继续会写出一批指向不存在班级的任教段
        // （班级名单里会凭空多出一个人）。
        //
        // 用 `exists` 而不是 `existsOpen`：本方法由 org 在**开班/改班**流程内调用（C3/C4），
        // 调用方已经在自己那一侧判过结班（结班是 org 的终态命令），此处只回答"这个 id 是班级吗"。
        requireInvariant(
            clazzes.exists(clazzId),
            "任教分配失败：班级 $clazzId 不存在（租户 $tenantId）",
        )

        // 三类教师角色懒开通：派生的 roleCode 必须在角色目录里真实存在，否则权限解析为空。
        //
        // 这里顺便断言"供应方返回的 code"与"本上下文派生的 code"一致：两者若漂移，
        // 表现是"任教段建好了，但派生的角色在目录里查不到"⇒ 教师静默零权限。
        // 放在**首次分配任教**这个低频写路径上校验，比每次权限解析都查一遍便宜得多。
        val teacherRoleCodes = ensureRoles()
        requireInvariant(
            teacherRoleCodes.all == TeachingType.ROLE_CODES,
            "内置教师角色 code 与任教类型派生出的 code 不一致：供应方返回 ${teacherRoleCodes.all}，" +
                "本上下文派生 ${TeachingType.ROLE_CODES}（两者必须一致，否则教师会静默零权限）",
        )

        // 现状：该班每个类型当前有谁在教（只算开放段）
        val current = currentTeaching(clazzId)

        // 逐类型做差量。班主任是单值，其余是名单；`null` = 本次不动这一类。
        applyType(clazzId, TeachingType.HEAD_TEACHER, headTeacherTarget(spec), current, fromDate)
        spec.teacherIds?.let { applyType(clazzId, TeachingType.TEACHER, it.toSet(), current, fromDate) }
        spec.lifeTeacherIds?.let { applyType(clazzId, TeachingType.LIFE_TEACHER, it.toSet(), current, fromDate) }
    }

    /** 班主任的目标集合：传了就是单元素集，没传就是 null（不动）。 */
    private fun headTeacherTarget(spec: ClazzTeachingSpec): Set<Long>? =
        spec.headTeacherId?.let { setOf(it) }

    /**
     * 某班当前每个类型的任教员工集合（只算开放段）。
     *
     * 用仓储的一次查询而不是逐个员工加载：差量计算要看到**整个班**的现状，
     * 而"哪些员工在教这个班"只有仓储能回答（聚合只看得到自己）。
     */
    private fun currentTeaching(clazzId: Long): Map<TeachingType, Set<Long>> =
        employees.findByOpenTeaching(clazzId)
            .flatMap { employee ->
                employee.teachings
                    .filter { it.clazzId == clazzId && it.isOpen }
                    .map { it.type to employee.id }
            }
            .groupBy({ it.first }, { it.second })
            .mapValues { (_, ids) -> ids.toSet() }

    /**
     * 对单个类型做差量：新增缺失的、解除多出来的。
     *
     * [target] 为 null 表示"本次不动这一类"（`ClazzTeachingSpec` 的 null 语义）——
     * **直接返回而不是当成空集**：当成空集会静默解除该类别的所有人，
     * 而那正是旧签名踩过的坑（`teacherIds ?: emptyList()`）。
     */
    private fun applyType(
        clazzId: Long,
        type: TeachingType,
        target: Set<Long>?,
        current: Map<TeachingType, Set<Long>>,
        fromDate: LocalDate,
    ) {
        if (target == null) return
        val existing = current[type].orEmpty()
        val toAssign = target - existing
        val toRelease = existing - target

        toAssign.sorted().forEach { employeeId -> assign(clazzId, type, employeeId, fromDate) }
        toRelease.sorted().forEach { employeeId -> release(clazzId, type, employeeId) }
    }

    private fun assign(clazzId: Long, type: TeachingType, employeeId: Long, fromDate: LocalDate) {
        val employee = employees.findById(employeeId) ?: throw EmployeeNotFoundException(employeeId)
        requireInvariant(
            !employee.resigned,
            "已注销员工不能分配任教：$employeeId（班级 $clazzId，${type.displayName}）",
        )
        // 班级可以跨校区（v3 放开），因此这里**不校验** employee.unitId 与班级所属校区的关系
        employee.assignTeaching(clazzId = clazzId, type = type, fromDate = fromDate, changedAt = clock.instant())
        employees.save(employee)
        record(employee)
    }

    private fun release(clazzId: Long, type: TeachingType, employeeId: Long) {
        val employee = employees.findById(employeeId) ?: return
        // 解除的截止日 = 昨天：今天仍算在教，与"改班从明天起生效"的口径一致
        val lastDay = LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC).minusDays(1)
        val open = employee.teachings.firstOrNull { it.clazzId == clazzId && it.type == type && it.isOpen }
            ?: return
        // 当日建立当日解除 ⇒ 物理移除：留一段 from == end 的记录没有信息量
        val physicallyRemove = !lastDay.isAfter(open.fromDate)
        employee.releaseTeaching(
            clazzId = clazzId,
            type = type,
            releasedEndDate = if (physicallyRemove) open.fromDate else lastDay,
            physicallyRemoved = physicallyRemove,
            changedAt = clock.instant(),
        )
        employees.save(employee)
        record(employee)
    }
}
