package com.kmpc.staffing.application.command

import com.kmpc.contracts.security.CampusContext
import com.kmpc.contracts.port.ClazzQueryPort
import com.kmpc.contracts.port.RoleCatalogPort
import com.kmpc.contracts.port.StructureQueryPort
import com.kmpc.contracts.port.TenantRoleProvisioningPort
import com.kmpc.contracts.vo.OrgNodeType
import com.kmpc.contracts.vo.TeachingType
import com.kmpc.platform.domain.requireInvariant
import com.kmpc.platform.outbox.OutboxRecorder
import com.kmpc.staffing.application.EmployeeDeleteWindowExpiredException
import com.kmpc.staffing.application.EmployeeNotFoundException
import com.kmpc.staffing.application.EmployeePhoneTakenException
import com.kmpc.staffing.application.EmployeeSubNodeInvalidException
import com.kmpc.staffing.application.EmployeeUnitInvalidException
import com.kmpc.staffing.application.RoleCodeNotFoundException
import com.kmpc.staffing.application.RoleNotAssignableException
import com.kmpc.staffing.application.TeachingAssignmentConflictException
import com.kmpc.staffing.application.TeachingAssignmentNotFoundException
import com.kmpc.staffing.domain.employee.Employee
import com.kmpc.staffing.domain.employee.EmployeeDeletionPolicy
import com.kmpc.staffing.domain.employee.EmployeeNumbering
import com.kmpc.staffing.domain.port.EmployeeNumberSequencePort
import com.kmpc.staffing.domain.port.EmployeeRepository
import com.kmpc.staffing.domain.port.TenantIdProvider
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import com.kmpc.contracts.port.TeacherRoleCodes
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * 员工命令处理器（staffing 写侧入口）。
 * 负责跨上下文存在性校验、调用纯领域聚合方法并同事务写发件箱（V4 起班级校验走 [ClazzQueryPort]）。
 * 编排细节与校验分工见 `docs/backend/design-notes/staffing.md`。
 */
open class EmployeeCommandHandler(
    private val repository: EmployeeRepository,
    private val tenantIds: TenantIdProvider,
    private val sequences: EmployeeNumberSequencePort,
    private val structure: StructureQueryPort,
    private val clazzes: ClazzQueryPort,
    private val roles: RoleCatalogPort,
    /**
     * 租户内置角色的开通端口（identity 供应）。
     *
     * 本处理器只用到它的 `ensureTeacherRoles`：**首次分配任教时懒开通三类教师角色**
     * （与 C13 的 `StaffingValidationAdapter` 同一口径，理由见 `assignTeaching` 的注释）。
     */
    private val roleProvisioning: TenantRoleProvisioningPort,
    /**
     * 关联处理器（注销/删除时用它一并注销有效关联）。
     *
     * 依赖同层的另一个处理器而不是"自己再写一遍注销逻辑"：注销关联要满足
     * `EmployeeAccountLink` 的不变量（终止态、时间单调），写两遍必然漂移；
     * 而"注销必须同时注销关联"是本上下文的一条业务流程，把它写在一处才守得住。
     */
    private val links: EmployeeAccountLinkHandler,
    private val clock: Clock,
    outbox: OutboxRecorder,
    private val isolatedDatabase: Boolean = false,
    private val tenantTransactions: TransactionTemplate? = null,
) : OutboxAwareHandler(outbox) {

    /** 员工建档（入职）。 */
    @Transactional("tenantTransactionManager")
    open fun handle(cmd: OnboardEmployeeCmd): CommandResult {
        val tenantId = tenantIds.currentTenantId()
        CampusContext.checkTarget(cmd.unitId)
        validateUnit(cmd.unitId)
        validateDepartments(cmd.departmentIds, cmd.unitId)
        validateRoleCodes(cmd.roleCodes)
        requirePhoneAvailable(cmd.profile.phone, excludeEmployeeId = null)

        val employeeId = EmployeeNumbering.employeeId(tenantId, allocateOnboardSequence(tenantId))
        val employee = Employee.onboard(
            employeeId = employeeId,
            tenantId = tenantId,
            profile = cmd.profile,
            unitId = cmd.unitId,
            departmentIds = cmd.departmentIds,
            roleCodes = cmd.roleCodes,
        )
        repository.save(employee)
        return CommandResult(aggregateId = employeeId.toString(), recordedEvents = record(employee))
    }

    /**
     * 员工改档（整体替换档案）。
     *
     * 手机号变了才查重：**没变就不查**——那既是一次多余的查询，也会在并发下
     * 把"自己占着自己的手机号"误判成冲突（预检查要排除自己）。
     */
    @Transactional("tenantTransactionManager")
    open fun handle(cmd: ModifyEmployeeProfileCmd): CommandResult {
        val employee = load(cmd.employeeId)
        if (cmd.profile.phone != employee.phone) {
            requirePhoneAvailable(cmd.profile.phone, excludeEmployeeId = employee.id)
        }
        employee.modifyProfile(cmd.profile, changedAt = clock.instant())
        repository.save(employee)
        return CommandResult(aggregateId = employee.id.toString(), recordedEvents = record(employee))
    }

    /** 员工调岗（原单位下的部门挂载会被清空；任教段不受影响）。 */
    @Transactional("tenantTransactionManager")
    open fun handle(cmd: TransferEmployeeCmd): CommandResult {
        val employee = load(cmd.employeeId)
        CampusContext.checkTarget(cmd.unitId)
        validateUnit(cmd.unitId)
        employee.transferTo(cmd.unitId, changedAt = clock.instant())
        repository.save(employee)
        return CommandResult(aggregateId = employee.id.toString(), recordedEvents = record(employee))
    }

    /** 设置下属部门挂载（整体替换）。 */
    @Transactional("tenantTransactionManager")
    open fun handle(cmd: AssignEmployeeOrgCmd): CommandResult {
        val employee = load(cmd.employeeId)
        validateDepartments(cmd.departmentIds, employee.unitId)
        employee.assignDepartments(cmd.departmentIds, changedAt = clock.instant())
        repository.save(employee)
        return CommandResult(aggregateId = employee.id.toString(), recordedEvents = record(employee))
    }

    /** 授予角色（幂等；内置派生角色会被拒）。 */
    @Transactional("tenantTransactionManager")
    open fun handle(cmd: GrantEmployeeRolesCmd): CommandResult {
        val employee = load(cmd.employeeId)
        validateRoleCodes(cmd.roleCodes)
        employee.grantRoles(cmd.roleCodes, changedAt = clock.instant())
        repository.save(employee)
        return CommandResult(aggregateId = employee.id.toString(), recordedEvents = record(employee))
    }

    /** 撤销角色（幂等）。 */
    @Transactional("tenantTransactionManager")
    open fun handle(cmd: RevokeEmployeeRolesCmd): CommandResult {
        val employee = load(cmd.employeeId)
        employee.revokeRoles(cmd.roleCodes, changedAt = clock.instant())
        repository.save(employee)
        return CommandResult(aggregateId = employee.id.toString(), recordedEvents = record(employee))
    }

    /**
     * 分配任教（允许跨校区）；在班级与冲突守卫后同事务懒开通三类教师角色，防止派生角色静默零权限。
     * 详见 `docs/backend/design-notes/staffing.md`。
     */
    open fun handle(cmd: AssignTeachingCmd): CommandResult {
        val roles = roleProvisioning.prepareTeacherRoles(tenantIds.currentTenantId())
        val transactions = tenantTransactions ?: return assignTeaching(cmd, roles)
        return checkNotNull(transactions.execute { assignTeaching(cmd, roles) })
    }

    private fun assignTeaching(cmd: AssignTeachingCmd, ensureRoles: () -> TeacherRoleCodes): CommandResult {
        val employee = load(cmd.employeeId)
        validateClazz(cmd.clazzId)
        // 冲突先在这里翻成带错误码的领域异常（聚合自己的守卫仍然生效，见 `Employee.assignTeaching`）：
        // 领域层抛的是 `InvariantViolationException`（无错误码），
        // 而"同班同类型已有开放段"对前端是一个**可操作**的提示（换个类型或先解除），
        // 需要自己的错误码。这里读聚合的只读状态做判定，不复制业务规则。
        val conflict = employee.teachings.any {
            it.clazzId == cmd.clazzId && it.type == cmd.type && it.isOpen
        }
        if (conflict) throw TeachingAssignmentConflictException(employee.id, cmd.clazzId, cmd.type)

        verifyTeacherRoles(ensureRoles())

        employee.assignTeaching(
            clazzId = cmd.clazzId,
            type = cmd.type,
            fromDate = cmd.fromDate,
            changedAt = clock.instant(),
        )
        repository.save(employee)
        return CommandResult(aggregateId = employee.id.toString(), recordedEvents = record(employee))
    }

    /** 解除任教（截断开放段；当日建立当日解除时物理移除）。 */
    @Transactional("tenantTransactionManager")
    open fun handle(cmd: ReleaseTeachingCmd): CommandResult {
        val employee = load(cmd.employeeId)
        val open = employee.teachings.firstOrNull {
            it.clazzId == cmd.clazzId && it.type == cmd.type && it.isOpen
        } ?: throw TeachingAssignmentNotFoundException(employee.id, cmd.clazzId, cmd.type)

        // 截止日默认昨天：今天仍算在教（"从明天起不再任教"）
        val lastDay = cmd.releasedEndDate
            ?: LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC).minusDays(1)
        // 当日建立当日解除 ⇒ 物理移除（留一段 from == end 的记录没有信息量）
        val physicallyRemove = !lastDay.isAfter(open.fromDate)

        employee.releaseTeaching(
            clazzId = cmd.clazzId,
            type = cmd.type,
            releasedEndDate = if (physicallyRemove) open.fromDate else lastDay,
            physicallyRemoved = physicallyRemove,
            changedAt = clock.instant(),
        )
        repository.save(employee)
        return CommandResult(aggregateId = employee.id.toString(), recordedEvents = record(employee))
    }

    /**
     * 员工注销（离职）。
     *
     * 员工状态和离职事件在租户库一起提交。鉴权即时检查员工状态，平台关联由事件消费作废。
     *
     * 开放任教段的截断在**聚合内**完成（`Employee.resign` 的最后一步）：
     * "注销"与"不再任教"必须是同一个原子事实，否则点名/结算会把已注销的人算进去。
     */
    @Transactional("tenantTransactionManager")
    open fun handle(cmd: ResignEmployeeCmd): CommandResult {
        val employee = load(cmd.employeeId)
        employee.resign(cmd.reason, resignedAt = clock.instant())
        repository.save(employee)
        val events = record(employee)

        if (!isolatedDatabase) links.revokeActiveLinkOnResign(employee, RESIGN_LINK_REASON)
        return CommandResult(aggregateId = employee.id.toString(), recordedEvents = events)
    }

    /**
     * 彻底删除员工（软删 + 级联）。
     *
     * ## 三条级联，缺一不可
     *
     * 1. **软删员工行**：聚合标记 `isDeleted`，落库时写成 `opt_deleted = 该行 id`，
     *    此后 JPA 读不到（原生 SQL 仍可审计）；
     * 2. **截断开放任教段**：在聚合 `delete()` 内完成（同事务、同聚合，原子）；
     * 3. **注销有效账号关联**：在应用层做（要读另一个聚合 `EmployeeAccountLink`）。
     *    不做的后果很具体——**该账号再也绑不到新员工**（撞
     *    `uk_p_employee_account_link_account`），表现为"这个人换绑不了"。
     *
     * ## 1 小时窗口
     *
     * 判定在聚合里（`EmployeeDeletionPolicy`），基准是**建档落库时刻**（`recordedAt`）。
     * 超窗且未注销时聚合抛不变量异常，这里翻译成带错误码的领域异常。
     */
    @Transactional("tenantTransactionManager")
    open fun handle(cmd: DeleteEmployeeCmd): CommandResult {
        val employee = load(cmd.employeeId)
        // 窗口判定在这里先做一次**只为给出错误码**：领域策略仍是唯一的事实来源
        // （`Employee.delete` 内部还会再校验一次），这里不复制规则，只提前把结论翻成 30010。
        if (EmployeeDeletionPolicy.isBeyondGrace(employee.recordedAt, clock.instant()) && !employee.resigned) {
            throw EmployeeDeleteWindowExpiredException(employee.id)
        }

        employee.delete(now = clock.instant(), reason = cmd.reason, changedAt = clock.instant())
        repository.save(employee)
        val events = record(employee)

        // 已注销的员工没有有效关联（注销时已一并作废），因此这一步通常是无操作；
        // 但"1 小时内直接删除"这条路径下员工仍是 ACTIVE，关联还活着——那正是要清掉的那条。
        if (!isolatedDatabase) links.revokeActiveLinkOnDelete(employee, DELETE_LINK_REASON)
        return CommandResult(aggregateId = employee.id.toString(), recordedEvents = events)
    }

    /**
     * 懒开通三类内置教师角色，并核对供应方返回的 code 与本上下文派生出的 code 一致。
     *
     * 与 `StaffingValidationAdapter.assignTeaching` 里的那段是**同一件事、同一份守卫口径**，
     * 刻意各写一份（而不是抽到一个共用处）：两处分属两条独立的任教写路径
     * （C11 单员工入口 / C13 按班差量入口），共享一个"任教写路径的横切步骤"会引出一个
     * 只服务这两个类的抽象；而这段逻辑只有 5 行，且**任何一处漏掉都会静默零权限**——
     * 各自显式写一遍，反倒让"这条路径有没有懒开通"在代码里一眼可见。
     *
     * 一致性断言不是多余的：供应方（identity）的模板 `roleCode` 与本上下文
     * `TeachingType.roleCode` 是**两份声明**，漂移时故障形态同样是"教师静默零权限"。
     */
    private fun verifyTeacherRoles(codes: TeacherRoleCodes) {
        requireInvariant(
            codes.all == TeachingType.ROLE_CODES,
            "内置教师角色 code 与任教类型派生出的 code 不一致：供应方返回 ${codes.all}，" +
                "本上下文派生 ${TeachingType.ROLE_CODES}（两者必须一致，否则教师会静默零权限）",
        )
    }

    private fun load(employeeId: Long): Employee =
        repository.findById(employeeId)?.also { CampusContext.checkTarget(it.unitId) } ?: throw EmployeeNotFoundException(employeeId)

    /**
     * 发放建档序号并在落库前断言严格大于已发放最大序号（含墓碑行），
     * 防止 id 已赋值时 JPA merge 静默覆盖既有员工并级联删子行。失败抛 `90008`，详见 `docs/backend/design-notes/staffing.md`。
     */
    private fun allocateOnboardSequence(tenantId: Long): Int {
        val sequence = sequences.nextEmployeeSequence(tenantId)
        val maxIssued = repository.maxIssuedEmployeeSequence()
        requireInvariant(
            sequence > maxIssued,
            "员工序号发放撞号：本次发出的序号 $sequence 不大于本租户已发放过的最大序号 $maxIssued。" +
                "建档是 INSERT、不得覆盖既有员工（JPA 在 id 已赋值时走 merge，会改写对方并级联删除其子行），" +
                "因此这里拒绝写库。请检查该租户的 `p_seq_counter` 行（staffing:employee:$tenantId）" +
                "是否与 t_employee_$tenantId 的实际数据一致（常见成因：备份恢复漏了平台表、手工造数、" +
                "清理脚本删过计数器行）。",
        )
        return sequence
    }

    /**
     * 单位守卫：必须存在，且类型是总部或校区。
     *
     * 只按 id 形状判断是不够的（形状对但组织树里没有这个节点，员工就会挂在一个
     * 不存在的单位上——任何按单位收敛的查询都会静默漏掉他）。
     */
    private fun validateUnit(unitId: Long) {
        val type = structure.nodeType(unitId)
            ?: throw EmployeeUnitInvalidException(unitId, "组织树里不存在该节点")
        if (type != OrgNodeType.HQ && type != OrgNodeType.CAMPUS) {
            throw EmployeeUnitInvalidException(
                unitId,
                "员工必须挂总部（HQ）或校区（CAMPUS），实际类型为 $type",
            )
        }
    }

    /**
     * 部门守卫：存在、类型是 DEPARTMENT、且**挂在员工所属单位之下**。
     *
     * 三条都要查：
     * - 存在性：不存在就是笔误或数据被删；
     * - 类型：部门与班级的 **id 形状完全相同**（都是"单位 id + 5 位下级序号"），
     *   只看 id 会把班级当部门存下来。⚠️ **V4 起班级不在组织树里** ⇒ 传班级 id 进来时
     *   `nodeType` 返回的是 `null`（不是 `CLAZZ`），因此"查不到"这一步要再用
     *   [ClazzQueryPort.exists] 区分"它其实是班级"与"这个 id 根本不存在"——
     *   否则用户拿到的是误导性的"组织树里不存在该节点"；
     * - 归属：跨单位的挂载会让"按单位收敛数据范围"这条规则失去传递性
     *   （A 校区的员工挂在 B 校区的部门上，任何按单位收敛的查询都会漏掉它）。
     *
     * ⚠️ **任教段不走这条守卫**（v3）：班级不再受员工所属单位约束，跨校区任教合法。
     */
    private fun validateDepartments(departmentIds: Set<Long>, unitId: Long) {
        departmentIds.forEach { nodeId ->
            val type = structure.nodeType(nodeId)
            if (type == null) {
                throw EmployeeSubNodeInvalidException(
                    nodeId,
                    "部门",
                    if (clazzes.exists(nodeId)) {
                        "它是班级，不是部门（V4 起班级不在组织树里，班级只用于任教分配）"
                    } else {
                        "组织树里不存在该节点"
                    },
                )
            }
            if (type != OrgNodeType.DEPARTMENT) {
                throw EmployeeSubNodeInvalidException(nodeId, "部门", "期望类型 DEPARTMENT，实际为 $type")
            }
            val owner = structure.unitOf(nodeId)
            if (owner != unitId) {
                throw EmployeeSubNodeInvalidException(
                    nodeId,
                    "部门",
                    "它属于单位 ${owner ?: "（未知）"}，而员工挂在 $unitId 下",
                )
            }
        }
    }

    /**
     * 任教班级守卫：必须存在且**未结班**（**不校验所属单位**——跨校区任教合法）。
     *
     * ⚠️ **V4 起班级不在组织树里**：判"这个 id 是不是班级"用 [ClazzQueryPort.exists]，
     * 判"还能不能再绑人"用 `ClazzBrief.isClosed`（R3/C4：已结班班级不得再绑学生与任教）。
     * **不要**用 `nodeType(clazzId) == OrgNodeType.CLAZZ`（对班级恒为 `null`），
     * 也**不要**用日期推断"是否已结束"（V4 班级没有日期，时间容器是学期）。
     *
     * 存在性与是否结班用**一次** `clazzBriefs` 拿齐（它的契约就是批量快照），
     * 不必先 `exists` 再 `existsOpen` 查两遍。
     */
    private fun validateClazz(clazzId: Long) {
        val brief = clazzes.clazzBriefs(listOf(clazzId)).firstOrNull { it.clazzId == clazzId }
            ?: throw EmployeeSubNodeInvalidException(clazzId, "任教班级", "班级不存在（或已被删除）")
        if (brief.isClosed) {
            throw EmployeeSubNodeInvalidException(clazzId, "任教班级", "班级已结班，不得再分配任教")
        }
    }

    /**
     * 角色 code 守卫：必须存在于本租户的角色目录，且**可手工授予**。
     *
     * 两步都要查且顺序固定：先查存在性（"这个 code 根本不存在"比"它不可授予"是更基础的错误），
     * 再查可授予性。缺了第二步，管理员就能用 `/roles/grant` 直接授出班主任角色，
     * 从而绕过任教关系（需求 6：三类教师角色只能通过加入班级获得）。
     */
    private fun validateRoleCodes(roleCodes: Set<String>) {
        if (roleCodes.isEmpty()) return
        val existing = roles.existingRoleCodes(roleCodes)
        val missing = roleCodes - existing
        if (missing.isNotEmpty()) throw RoleCodeNotFoundException(missing.sorted().first())

        val notAssignable = roles.nonAssignableRoleCodes(roleCodes)
        if (notAssignable.isNotEmpty()) throw RoleNotAssignableException(notAssignable.sorted().first())
    }

    /**
     * 手机号租户内唯一预检查（唯一索引作并发兜底，两者必须同一语义）。
     *
     * [excludeEmployeeId] 排除自己：改档时"手机号没变"是最常见的情况，
     * 不排除自己会把每次改档都判成冲突。
     */
    private fun requirePhoneAvailable(phone: String, excludeEmployeeId: Long?) {
        val holder = repository.findByPhone(phone)
        if (holder != null && holder.id != excludeEmployeeId) {
            throw EmployeePhoneTakenException(phone, holder.id)
        }
    }

    private companion object {
        /** 注销时自动注销关联的原因（写进关联的 `revoked_reason`，审计可读）。 */
        const val RESIGN_LINK_REASON = "员工注销，关联自动作废"

        /** 彻底删除时注销关联的原因。 */
        const val DELETE_LINK_REASON = "员工被彻底删除，关联自动作废"
    }
}
