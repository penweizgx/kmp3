package com.kmpc.staffing.domain.employee

import com.kmpc.contracts.vo.TeachingType
import com.kmpc.platform.domain.BaseAggregateRoot
import com.kmpc.platform.domain.requireInvariant
import java.time.Instant
import java.time.LocalDate
import java.util.Collections

/** 员工在职状态。 */
enum class EmployeeStatus {
    /** 在职。 */
    ACTIVE,

    /**
     * 已注销（离职）。
     *
     * 终止态：注销后不得再改档/调岗/授角色/分配任教；其**账号关联同时作废**
     * （见 [com.kmpc.staffing.domain.link.EmployeeAccountLink.revoke]），
     * 否则会出现"已注销但还能登录进这个租户"。
     *
     * ⚠️ **"已彻底删除"不是本枚举的取值**：彻底删除是行级软删
     * （`opt_deleted = 该行自己的 id`），经 `@SQLRestriction` 之后这行**永远读不出来**。
     * 若在这里加一个 `PURGED`，就会出现"能表示但永远读不到"的状态——
     * 那是自欺欺人的状态机。第三段由 [EmployeeDeletedEvt] 与 `opt_deleted` 共同表达。
     */
    RESIGNED,
}

/**
 * Employee 纯 Kotlin 聚合（非 JPA 实体，ADR-0005）：租户内身份与角色的唯一持有者。
 * 必须挂单位（部门须属该单位），任教段允许跨校区且教师角色纯派生。
 * v3 改动与校验分工见 `docs/backend/design-notes/staffing.md` 及 `docs/backend/ddd-modeling-v3/staffing/domain-aggregates.md`。
 */
class Employee private constructor(
    id: Long,
    /** 归属租户（员工 id 的前缀也是它，两者必须一致）。 */
    val tenantId: Long,
    /** 档案（姓名/手机号/性别/身份证/地址/入职时间）。 */
    initialProfile: EmployeeProfile,
    /** 所属单位 id（总部或校区）。 */
    initialUnitId: Long,
    /** 兼任的下属部门 id（可空集）。 */
    initialDepartmentIds: Set<Long>,
    /** 班级任教段（可空集）。 */
    initialTeachings: List<TeachingAssignment>,
    /** 持有的**显式**角色 code（可空集；派生角色不在这里）。 */
    initialRoleCodes: Set<String>,
    initialStatus: EmployeeStatus,
    /** 注销时间；在职为 null。 */
    initialResignedAt: Instant?,
    /** 建档**落库**时刻（`opt_created_at` 的领域投影）；未落库为 null。 */
    val recordedAt: Instant?,
) : BaseAggregateRoot(id) {

    /** 档案；只能经 [modifyProfile] 变更。 */
    var profile: EmployeeProfile = initialProfile
        private set

    /** 姓名（档案字段的便捷访问；写路径一律走 [modifyProfile]）。 */
    val name: String get() = profile.normalizedName

    /** 手机号（人事联系事实；租户内唯一由应用层预检查 + 唯一索引兜底）。 */
    val phone: String get() = profile.phone

    /** 入职时间。 */
    val onboardedAt: Instant get() = profile.onboardedAt

    /** 所属单位 id；只能经 [transferTo] 变更。 */
    var unitId: Long = initialUnitId
        private set

    /** 兼任的下属部门 id。 */
    var departmentIds: Set<Long> = initialDepartmentIds.immutableSnapshot()
        private set(value) {
            field = value.immutableSnapshot()
        }

    /**
     * 班级任教段（含已结束的历史段）。
     *
     * 保留历史段而不是只留开放段：需求要展示"什么时间段在该班级"，
     * 而"他曾经带过这个班"是**人事档案的一部分**（评优、结算、纠纷追溯都要用）。
     */
    var teachings: List<TeachingAssignment> = initialTeachings.immutableSnapshot()
        private set(value) {
            field = value.immutableSnapshot()
        }

    /**
     * 持有的**显式**角色 code。
     *
     * 存 **code 而不是角色 id**：角色目录（`t_role`）由 identity 拥有，其 id 是租户分表内的
     * 局部主键；跨上下文引用用自然键（code，蓝图不变量：`(tenantId, code)` 内唯一），
     * 否则每次解析权限都要多做一次"id → code"的查询。
     *
     * ⚠️ 三类教师角色（`teacher-head`/`teacher`/`teacher-life`）**不在**这里：
     * 它们由任教段派生（[derivedRoleCodes]），落库就会出现两份会漂移的真相。
     */
    var roleCodes: Set<String> = initialRoleCodes.immutableSnapshot()
        private set(value) {
            field = value.immutableSnapshot()
        }

    /** 在职状态。 */
    var status: EmployeeStatus = initialStatus
        private set

    /** 是否已注销（终止态）。 */
    val resigned: Boolean get() = status == EmployeeStatus.RESIGNED

    /** 注销时间；在职为 null。 */
    var resignedAt: Instant? = initialResignedAt
        private set

    /**
     * 是否已被**彻底删除**（本次事务内标记，落库后表现为 `opt_deleted = id`）。
     *
     * 只在本聚合被 `delete()` 之后、落库之前为 true；落库后这行经 JPA 再也读不出来，
     * 因此不会出现"读出来的聚合 isDeleted = true"这种状态。
     */
    var isDeleted: Boolean = false
        private set

    override fun toString(): String =
        "Employee(id=$id, tenantId=$tenantId, unitId=$unitId, status=$status, " +
            "teachings=${teachings.size}, roles=${roleCodes.size})"

    // ── 档案 ────────────────────────────────────────────────────────────────

    /**
     * 改档（**整体替换**语义）。
     *
     * 与旧值完全相同**不静默成功**（返回 false 且不发事件）：那是调用方错误或并发重放，
     * 静默通过会让审计流失去信号（与 `rename` 的旧取舍一致）。
     *
     * 与"授权幂等"的取舍不同：授权是**集合的并集**语义，重复授予是正常重试；
     * 改档是"我提交了一份新档案"，若与旧值一字不差，说明前端拿的是过期视图。
     *
     * @return 是否真的发生了变化
     */
    fun modifyProfile(newProfile: EmployeeProfile, changedAt: Instant): Boolean {
        requireActive("改档")
        if (newProfile == profile) return false

        profile = newProfile
        register(EmployeeProfileChangedEvt.from(aggregateId = id.toString(), profile = newProfile, changedAt = changedAt))
        return true
    }

    // ── 组织挂载 ────────────────────────────────────────────────────────────

    /**
     * 调岗：改挂到另一个单位，并**清空**原来的部门挂载。
     *
     * 为什么必须清空部门而不是"尽量保留"：部门挂在**原单位**之下，
     * 换了单位之后它们必然不再满足"下属"这条不变量。保留任何一条都是把不合法状态写进库，
     * 因此这里选择"清空 + 在事件里说明"，让调用方显式重新指定
     * （静默丢弃也不可接受——那是无声的数据损失）。
     *
     * ⚠️ **任教段不受影响**（v3 改动）：班级不挂在员工所属单位下（跨校区任教合法），
     * 因此调岗不该把老师的课带没了。v2 会连任教一起清空，那是"班级即挂载"的连带后果。
     */
    fun transferTo(newUnitId: Long, changedAt: Instant) {
        requireActive("调岗")
        requireInvariant(newUnitId != unitId, "新单位与当前单位相同，无需调岗")
        validateUnitId(newUnitId, tenantId)

        val droppedDepartments = departmentIds
        unitId = newUnitId
        departmentIds = emptySet()
        register(
            EmployeeOrgAssignedEvt(
                aggregateId = id.toString(),
                unitId = newUnitId,
                departmentIds = emptySet(),
                changedAt = changedAt,
                droppedDepartmentIds = droppedDepartments,
            ),
        )
    }

    /**
     * 设置下属部门挂载（**整体替换**语义）。
     *
     * 调用方（应用层）负责：① 这些 id 在 org-structure 里真实存在；
     * ② id 的类型是 DEPARTMENT；③ 它们都挂在 [unitId] 之下
     * （后者也会被本方法再校验一次——领域不变量不外包）。
     *
     * 整体替换而不是增删两个方法：挂载是"一组"事实，分两次调用会产生中间态
     * （先清后加之间，员工处于"没有挂载"的状态，事件流里会多出一对无意义的中间事件）。
     */
    fun assignDepartments(newDepartmentIds: Set<Long>, changedAt: Instant) {
        requireActive("调整部门挂载")
        validateSubNodes(newDepartmentIds, tenantId, unitId, "部门")
        requireInvariant(newDepartmentIds != departmentIds, "部门挂载没有变化，无需调整")

        departmentIds = newDepartmentIds
        register(
            EmployeeOrgAssignedEvt(
                aggregateId = id.toString(),
                unitId = unitId,
                departmentIds = departmentIds,
                changedAt = changedAt,
            ),
        )
    }

    // ── 任教 ────────────────────────────────────────────────────────────────

    /**
     * 分配任教（把该员工以某类型加入某班级）。
     *
     * 守卫"同一 `(clazzId, type)` 至多一条开放段"：重复分配是**报错**而不是幂等通过——
     * 它说明调用方拿的是过期视图（"我看到的名单里没有他"），静默通过会让"到底谁加的"不可考。
     * 这条不变量在数据库侧还有唯一索引兜底（`uk_t_employee_teaching_open`）。
     *
     * **不校验班级与员工所属单位的关系**（v3 放开跨校区任教），班级的**存在性**与**是否已结班**
     * 由应用层经 `ClazzQueryPort` 校验——聚合不该为了这件事依赖别的上下文。
     * （V4 起班级不在组织树里，`StructureQueryPort` 不再回答班级，见 C21。）
     */
    fun assignTeaching(clazzId: Long, type: TeachingType, fromDate: LocalDate, changedAt: Instant) {
        requireActive("分配任教")
        requireInvariant(clazzId > 0, "任教班级不能为空")

        val conflict = teachings.firstOrNull { it.clazzId == clazzId && it.type == type && it.isOpen }
        requireInvariant(
            conflict == null,
            "该员工在此班级已有未结束的同类任教段（clazzId=$clazzId，type=${type.displayName}，" +
                "from=${conflict?.fromDate}）：如需调整请先解除，或指定其他类型",
        )

        val assignment = TeachingAssignment(clazzId = clazzId, type = type, fromDate = fromDate)
        teachings = teachings + assignment
        register(
            TeachingAssignedEvt(
                aggregateId = id.toString(),
                clazzId = clazzId,
                type = type,
                fromDate = fromDate,
                assignedAt = changedAt,
            ),
        )
    }

    /**
     * 解除任教（截断开放段）。
     *
     * [physicallyRemoved] 为 true 时**物理移除**该段而不是截断：用于"当日建立、当日发现建错"
     * 这一种场景（留下一段 `from == end` 的记录没有任何信息量，反而让名单查询多一堆噪声）。
     * 判定由应用层做（它知道"今天"是什么时候），聚合只按传入的布尔值执行。
     *
     * @return 是否真的解除了一段（没有开放段时返回 false，不抛异常）
     */
    fun releaseTeaching(
        clazzId: Long,
        type: TeachingType,
        releasedEndDate: LocalDate,
        physicallyRemoved: Boolean,
        changedAt: Instant,
    ): Boolean {
        requireActive("解除任教")
        val open = teachings.firstOrNull { it.clazzId == clazzId && it.type == type && it.isOpen }
            ?: return false

        teachings = if (physicallyRemoved) {
            teachings - open
        } else {
            teachings.map { if (it === open) open.truncatedTo(releasedEndDate) else it }
        }
        register(
            TeachingReleasedEvt(
                aggregateId = id.toString(),
                clazzId = clazzId,
                type = type,
                releasedEndDate = if (physicallyRemoved) null else releasedEndDate,
                physicallyRemoved = physicallyRemoved,
                releasedAt = changedAt,
            ),
        )
        return true
    }

    /**
     * 截断该班级的**全部**开放任教段（班级结班时由监听命令调用）。
     *
     * 与 [releaseTeaching] 的区别：那个是"某员工某类型"的单点解除，这个是"这个班没了，
     * 所有人所有类型一起结束"的批量动作——用一次调用表达，避免调用方循环时漏掉某个类型。
     *
     * @return 被截断的任教段数
     */
    fun truncateTeachingsOnClazzClosed(clazzId: Long, closedDate: LocalDate, changedAt: Instant): Int {
        val open = teachings.filter { it.clazzId == clazzId && it.isOpen }
        if (open.isEmpty()) return 0

        // 结班当天仍在任教 ⇒ 截断到结班前一天（与班级的 endDate 口径一致）
        val lastDay = closedDate.minusDays(1)
        open.forEach { assignment ->
            requireInvariant(
                !lastDay.isBefore(assignment.fromDate),
                "班级结班日期（$closedDate）早于任教起始日期（${assignment.fromDate}）：" +
                    "clazzId=$clazzId，type=${assignment.type.displayName}",
            )
        }
        val openIds = open.toSet()
        teachings = teachings.map { if (it in openIds) it.truncatedTo(lastDay) else it }
        open.forEach { assignment ->
            register(
                TeachingReleasedEvt(
                    aggregateId = id.toString(),
                    clazzId = clazzId,
                    type = assignment.type,
                    releasedEndDate = lastDay,
                    physicallyRemoved = false,
                    releasedAt = changedAt,
                ),
            )
        }
        return open.size
    }

    /**
     * 从**开放**任教段派生出的角色 code（需求 6：教师角色通过加入班级获取）。
     *
     * 为什么是"派生"而不是落库：任教关系是唯一事实来源。若同时写 `t_employee_role`，
     * 就会出现"有角色但没有任教段"或反过来的行，而权限解析取哪一边都说不清。
     *
     * 只算**开放段**：已结束的任教段是历史，不该继续授予权限
     * （否则一个老师带完班就永远持有班主任权限）。
     */
    fun derivedRoleCodes(): Set<String> =
        teachings.filter { it.isOpen }.map { it.type.roleCode }.toSet()

    /**
     * 该员工当前**实际持有**的全部角色 code（显式授予 ∪ 任教派生）。
     *
     * 这是权限解析的输入（`StaffDirectoryPort.EmployeeRef.roleCodes`），
     * 也是 `/employee/detail` 展示"角色"的来源。
     */
    fun effectiveRoleCodes(): Set<String> = roleCodes + derivedRoleCodes()

    // ── 显式角色 ────────────────────────────────────────────────────────────

    /**
     * 授予角色（幂等：已持有的 code 直接忽略，不产生事件）。
     *
     * 与"改档不得同值"的取舍不同：授权是**集合的并集**语义，
     * "再授一次已有的角色"是正常的幂等重试（前端重复提交、发件箱重放），
     * 报错反而会把正常重试变成故障。
     *
     * ⚠️ **教师角色不可经此授予**：那是应用层的守卫（它要问 identity 的角色目录），
     * 聚合层只知道 code 的形状——这条分工与"角色 code 存在性"一致。
     */
    fun grantRoles(codes: Set<String>, changedAt: Instant) {
        requireActive("授予角色")
        requireInvariant(codes.isNotEmpty(), "授予角色清单不能为空")
        codes.forEach { validateRoleCode(it) }

        val added = codes - roleCodes
        if (added.isEmpty()) return

        roleCodes = roleCodes + added
        register(EmployeeRolesChangedEvt(aggregateId = id.toString(), roleCodes = roleCodes, changedAt = changedAt))
    }

    /**
     * 撤销角色（幂等：未持有的 code 直接忽略）。
     *
     * 撤销到空集是允许的：员工可以没有任何角色（"能登录进来但什么也做不了"），
     * 这不是非法状态——非法的是**账号**没有任何角色却仍被当成有权限（那由认证链的 fail-closed 兜住）。
     *
     * 只作用于**显式**角色：教师角色由任教段派生，要撤它得解除任教
     * （撤销 `teacher-head` 的 code 而不动任教段是无效的，因为派生会在下次读取时把它加回来）。
     */
    fun revokeRoles(codes: Set<String>, changedAt: Instant) {
        requireActive("撤销角色")
        requireInvariant(codes.isNotEmpty(), "撤销角色清单不能为空")

        val remaining = roleCodes - codes
        if (remaining == roleCodes) return

        roleCodes = remaining
        register(EmployeeRolesChangedEvt(aggregateId = id.toString(), roleCodes = roleCodes, changedAt = changedAt))
    }

    // ── 注销与删除 ──────────────────────────────────────────────────────────

    /**
     * 注销（离职）。
     *
     * 注销后角色**保留在记录里**（历史事实），但认证链不再把它当有效员工
     * （`resigned = true` 即拒绝进入）——把角色清空会让"这个人曾经是什么角色"变成不可考。
     *
     * 同时**截断全部开放任教段**：注销的人还在班级名单里是数据错误
     * （点名、结算都会把已离职的人算进去）。这一步在聚合内完成，保证"注销"与
     * "不再任教"是同一个原子事实。
     */
    fun resign(reason: String?, resignedAt: Instant) {
        requireInvariant(!resigned, "员工已注销，不能重复注销")
        requireInvariant(!resignedAt.isBefore(onboardedAt), "注销时间不得早于入职时间")

        status = EmployeeStatus.RESIGNED
        this.resignedAt = resignedAt
        register(EmployeeResignedEvt(aggregateId = id.toString(), reason = reason, resignedAt = resignedAt))
        truncateOpenTeachingsOnResign(resignedAt)
    }

    /**
     * 彻底删除（软删 + 级联）。
     *
     * 三段规则见 [EmployeeDeletionPolicy]：建档 1 小时内可跳过注销直接删；
     * 超过则必须已注销。**基准是 [recordedAt]（建档落库时刻）**，不是可填的入职时间。
     *
     * 级联在本方法内完成的部分：截断全部开放任教段（已结束的历史段保留——它们随行一起被软删）。
     * 级联在应用层的部分：注销有效账号关联（那要读另一个聚合 `EmployeeAccountLink`）。
     *
     * @return 被截断的任教段数（调用方写进事件与审计）
     */
    fun delete(now: Instant, reason: String?, changedAt: Instant): Int {
        requireInvariant(!isDeleted, "员工已被删除，不能重复删除")

        EmployeeDeletionPolicy.requirePurgeAllowed(recordedAt = recordedAt, now = now, resigned = resigned)

        val truncated = truncateOpenTeachingsOnResign(now)
        isDeleted = true
        register(
            EmployeeDeletedEvt(
                aggregateId = id.toString(),
                deletedAt = changedAt,
                directlyDeleted = !resigned,
                truncatedTeachings = truncated,
                reason = reason,
            ),
        )
        return truncated
    }

    /**
     * 截断全部开放任教段（注销/彻底删除的级联）。
     *
     * 截断到"前一天"而不是删除：这些段是历史事实，保留下来才能回答
     * "他带这个班带到什么时候"。只有"当日建立、当日撤销"那一类由 [releaseTeaching] 物理移除。
     *
     * 注意这里**不校验** `lastDay >= fromDate`：注销日期可能早于某段的起始日期
     * （补录的历史段），此时该段本就"还没开始"——直接截断到注销日前一天即可，
     * 强行报错会让注销流程失败在一个无关紧要的历史段上。
     */
    private fun truncateOpenTeachingsOnResign(at: Instant): Int {
        val lastDay = LocalDate.ofInstant(at, java.time.ZoneOffset.UTC).minusDays(1)
        val open = teachings.filter { it.isOpen }
        if (open.isEmpty()) return 0

        // 起始日期晚于截断日的段：它实际上从未生效（补录的未来段遇到注销），
        // 直接**物理移除**——留一段 `from > end` 的记录会违反值对象的不变量。
        val neverEffective = open.filter { lastDay.isBefore(it.fromDate) }.toSet()
        val toTruncate = open.filterNot { it in neverEffective }.toSet()

        teachings = teachings
            .filterNot { it in neverEffective }
            .map { if (it in toTruncate) it.truncatedTo(lastDay) else it }

        // 级联也要发 E9：下游按事件维护"班级名单"这类投影，只改状态不发事件
        // 会让投影与库状态漂移（"注销成功但班级名单里还挂着这个人"）。
        // 物理移除的段与 `releaseTeaching` 的当日解除同形（releasedEndDate = null）。
        toTruncate.forEach { assignment ->
            register(
                TeachingReleasedEvt(
                    aggregateId = id.toString(),
                    clazzId = assignment.clazzId,
                    type = assignment.type,
                    releasedEndDate = lastDay,
                    physicallyRemoved = false,
                    releasedAt = at,
                ),
            )
        }
        neverEffective.forEach { assignment ->
            register(
                TeachingReleasedEvt(
                    aggregateId = id.toString(),
                    clazzId = assignment.clazzId,
                    type = assignment.type,
                    releasedEndDate = null,
                    physicallyRemoved = true,
                    releasedAt = at,
                ),
            )
        }
        return open.size
    }

    private fun requireActive(operation: String) {
        requireInvariant(!resigned, "员工已注销，不能$operation（注销是终止态）")
    }

    companion object {

        /** 姓名长度上限（与 `EmployeeProfile.MAX_NAME_LENGTH` 一致，保留别名供既有调用方使用）。 */
        const val MAX_NAME_LENGTH = EmployeeProfile.MAX_NAME_LENGTH

        /** 角色 code 长度上限（与 `t_role.code` 的列宽一致）。 */
        const val MAX_ROLE_CODE_LENGTH = 64

        /**
         * 建档（入职）。
         *
         * @param employeeId 应用侧按 [EmployeeNumbering] 生成的 12 位编号
         * @param unitId 所属单位（总部或校区）；存在性与类型由应用层经 org 端口校验
         * @param departmentIds 兼任的下属部门；存在性、类型与"是否下属"由应用层校验
         * @param roleCodes 初始**显式**角色 code（可空集）
         */
        fun onboard(
            employeeId: Long,
            tenantId: Long,
            profile: EmployeeProfile,
            unitId: Long,
            departmentIds: Set<Long> = emptySet(),
            roleCodes: Set<String> = emptySet(),
        ): Employee {
            requireInvariant(
                EmployeeNumbering.isEmployeeIdOf(tenantId, employeeId),
                "员工 id 必须是「租户 id(${tenantId}) + 5 位员工序号」，实际为「$employeeId」",
            )
            validateUnitId(unitId, tenantId)
            validateSubNodes(departmentIds, tenantId, unitId, "部门")
            roleCodes.forEach { validateRoleCode(it) }

            val employee = Employee(
                id = employeeId,
                tenantId = tenantId,
                initialProfile = profile,
                initialUnitId = unitId,
                initialDepartmentIds = departmentIds,
                initialTeachings = emptyList(),
                initialRoleCodes = roleCodes,
                initialStatus = EmployeeStatus.ACTIVE,
                initialResignedAt = null,
                // 尚未落库：建档时刻由持久化层的 opt_created_at 决定，读回来时才注入
                recordedAt = null,
            )
            employee.register(
                EmployeeOnboardedEvt.from(
                    aggregateId = employeeId.toString(),
                    tenantId = tenantId,
                    profile = profile,
                    unitId = unitId,
                    departmentIds = employee.departmentIds,
                    roleCodes = employee.roleCodes,
                ),
            )
            return employee
        }

        /**
         * 从持久化状态重建（**不产生事件、不校验格式**）。
         *
         * 读路径不抛：库里若有历史遗留的异常 id/名称（人工改库、旧版本写入），
         * 应当能被读出来交给调用方判断，而不是让整个列表页炸掉
         * （与 `Tenant.rehydrate`、`StructureQueryService.nodeType` 同一取舍）。
         *
         * [recordedAt] 是 `opt_created_at` 的**领域投影**（建档落库时刻），
         * 由映射层从实体上取：领域层不认识 `opt_*` 这组技术列，但"1 小时删除窗口"
         * 需要它（见 [EmployeeDeletionPolicy]）。
         */
        fun rehydrate(
            employeeId: Long,
            tenantId: Long,
            profile: EmployeeProfile,
            unitId: Long,
            departmentIds: Set<Long>,
            teachings: List<TeachingAssignment>,
            roleCodes: Set<String>,
            status: EmployeeStatus,
            resignedAt: Instant?,
            recordedAt: Instant?,
            version: Long,
        ): Employee = Employee(
            id = employeeId,
            tenantId = tenantId,
            initialProfile = profile,
            initialUnitId = unitId,
            initialDepartmentIds = departmentIds,
            initialTeachings = teachings,
            initialRoleCodes = roleCodes,
            initialStatus = status,
            initialResignedAt = resignedAt,
            recordedAt = recordedAt,
        ).also { employee ->
            // 只有**已落库**的行才有版本（新建实体的 @Version 初值是 0，而 markPersisted 要求严格递增）。
            // 用 0 当"尚未持久化"的哨兵与 identity 的 `UserAccount.rehydrate` 一致。
            if (version > 0L) employee.markPersisted(version)
        }

        /**
         * 单位 id 的形状守卫：必须是**本租户**的 12 位单位 id。
         *
         * 这里刻意**不**依赖 org-structure 的 `OrgNodeNumbering`：那是另一个上下文的内部类型。
         * 形状判定用本上下文已有的 [EmployeeNumbering] 常量（员工 id 与单位 id 同为
         * "租户 id + 5 位序号"），并在注释里点明这条口径的来源。
         */
        private fun validateUnitId(unitId: Long, tenantId: Long) {
            requireInvariant(
                EmployeeNumbering.isEmployeeIdOf(tenantId, unitId),
                "员工必须挂在「本租户的单位 id」下：单位 id = 租户 id(${tenantId}) + 5 位序号" +
                    "（总部 00001、校区从 00002 起），实际为「$unitId」",
            )
        }

        /**
         * 下属节点守卫：必须是**该单位下**的 17 位下级 id。
         *
         * 前缀校验足以表达"下属"这条关系：部门 id = 单位 id + 5 位序号
         * （口径同 org-structure 的编号规则）。**类型**（是部门还是班级）与**存在性**
         * 由应用层经 org 端口校验——聚合不该为了这两件事依赖别的上下文。
         *
         * ⚠️ v3 起**只用于部门**：班级任教段不再要求挂在员工所属单位下（跨校区任教合法）。
         */
        private fun validateSubNodes(
            nodeIds: Set<Long>,
            tenantId: Long,
            unitId: Long,
            label: String,
        ) {
            nodeIds.forEach { nodeId ->
                requireInvariant(
                    EmployeeNumbering.isSubNodeIdOf(unitId, nodeId),
                    "$label 必须挂在员工所属单位（$unitId）之下：" +
                        "$label id = 单位 id × 100000 + 5 位序号，实际为「$nodeId」",
                )
                requireInvariant(
                    // 归属要**从下级 id 自己反解**（旧口径是 `nodeId.startsWith(tenantId)`）：
                    // 除两次 100000 得到租户 id。刻意不用 `tenantIdOf`——它按"员工 id"的形状守卫，
                    // 对 17 位的下级 id 会抛异常（口径归一后踩过这个坑）。
                    EmployeeNumbering.subNodeTenantIdOf(nodeId) == tenantId,
                    "$label 必须属于本租户（$tenantId），实际为「$nodeId」",
                )
            }
        }

        /** 角色 code 形状守卫（存在性与"是否可授予"由应用层经 identity 的角色目录校验）。 */
        private fun validateRoleCode(code: String) {
            requireInvariant(code.isNotBlank(), "角色 code 不能为空")
            requireInvariant(
                code.length <= MAX_ROLE_CODE_LENGTH,
                "角色 code 不得超过 $MAX_ROLE_CODE_LENGTH 个字符",
            )
        }
    }
}

// 复制切断输入别名，再禁止外部通过集合引用修改聚合或已产生的事件。
private fun <T> Set<T>.immutableSnapshot(): Set<T> = Collections.unmodifiableSet(LinkedHashSet(this))

private fun <T> List<T>.immutableSnapshot(): List<T> = Collections.unmodifiableList(ArrayList(this))
