package com.kmpc.staffing.it

import com.kmpc.contracts.port.AccountProvisioningPort
import com.kmpc.contracts.port.ClazzQueryPort
import com.kmpc.contracts.port.NotificationPort
import com.kmpc.contracts.port.NotificationTemplate
import com.kmpc.contracts.port.ProvisionedAccount
import com.kmpc.contracts.port.RoleCatalogPort
import com.kmpc.contracts.port.StructureQueryPort
import com.kmpc.contracts.port.TeacherRoleCodes
import com.kmpc.contracts.port.TenantRoleProvisioningPort
import com.kmpc.contracts.vo.ClazzBrief
import com.kmpc.contracts.vo.ClazzStatus
import com.kmpc.contracts.vo.ClazzTermDerivation
import com.kmpc.contracts.vo.ClazzTermSpan
import com.kmpc.contracts.vo.ClazzTermRef
import com.kmpc.contracts.vo.ClazzType
import com.kmpc.contracts.vo.OrgNodeBrief
import com.kmpc.contracts.vo.OrgNodeType
import com.kmpc.contracts.vo.TeachingType
import java.time.LocalDate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/*
 * 测试作用域的供应方替身（**只存在于 test**，生产装配里没有它们）。
 *
 * ## 为什么本模块的集成测试不引入 org-structure / identity-access 模块
 *
 * 本模块要证明的是"staffing 自己的接线正确"：租户分表路由、发件箱落库、唯一索引、
 * 两个对外端口返回真库数据。org-structure 与 identity-access 是**另一个上下文的实现**，
 * 引进来会让本模块的测试同时依赖两个模块的实体扫描、DDL、事件装配与安全配置——
 * 一处无关改动就会让这里报红，而报红的原因与被测对象无关。
 *
 * 跨上下文的**真实组合**由组合根的端到端测试证明（`app/kmp3-app` 的 E2E），
 * 那里三个上下文都在类路径上，端口由真实供应方接管。
 *
 * ## 替身的行为边界
 *
 * 替身只回答"存在吗、什么类型、属于哪个单位、班级是否已结班"这类**事实查询**，
 * 不含任何业务规则——若替身里出现业务规则，测试就可能"因为替身的行为"而通过，那正是要避免的。
 *
 * ## 组织节点替身与班级替身是**两个**（V4）
 *
 * [InMemoryStructureQueryPort] 只据点与部门，[InMemoryClazzQueryPort] 只管班级；
 * 生产里的 `ClazzQueryPort` 由 org-structure 的另一个适配器实现（班级已不在 `t_org_node` 里）。
 */

/**
 * `StructureQueryPort` 的内存替身。
 *
 * 用法：测试先把节点塞进去（[put]），再驱动 staffing 的命令；
 * 查不到的 id 返回 null——**这正是生产里"组织树里没有这个节点"的行为**，
 * 因此"节点不存在时命令被拒绝"这条用例靠它就能测。
 *
 * ## V4：本替身只据点与部门，不再登记班级
 *
 * 班级已不在组织树里（不进 `t_org_node`，见 C21），因此这里**没有** `putClazz`：
 * 班级走 [InMemoryClazzQueryPort]。接口上那三个班级方法（已 `@Deprecated`）仍要实现——
 * 它们返回"没有班级"正是 V4 供应方的真实行为（`nodeType(clazzId)` 返回 `null`）。
 */
class InMemoryStructureQueryPort : StructureQueryPort {

    private val types = ConcurrentHashMap<Long, OrgNodeType>()
    private val names = ConcurrentHashMap<Long, String>()
    private val units = ConcurrentHashMap<Long, Long>()

    /** 登记一个节点：类型、名称、所属单位（顶层单位传它自己）。 */
    fun put(nodeId: Long, type: OrgNodeType, name: String, unitId: Long = nodeId) {
        types[nodeId] = type
        names[nodeId] = name
        units[nodeId] = unitId
    }

    override fun existsNode(nodeId: Long): Boolean = types.containsKey(nodeId)

    override fun nodeName(nodeId: Long): String? = names[nodeId]

    override fun nodeType(nodeId: Long): OrgNodeType? = types[nodeId]

    override fun unitOf(nodeId: Long): Long? = units[nodeId]

    override fun fullPath(nodeId: Long): String? = names[nodeId]

    /**
     * 批量取节点快照（名字 + 全路径）。
     *
     * 替身与生产实现**同契约**：不存在的 id 不出现在结果里；
     * 全路径在替身里就是节点名（替身不建层级——层级语义由 org-structure 的真实实现保证，
     * 那里的集成测试用真库断言了祖先链拼接）。
     */
    override fun nodeBriefs(nodeIds: Collection<Long>): Map<Long, OrgNodeBrief> =
        nodeIds.distinct()
            .mapNotNull { nodeId -> names[nodeId]?.let { nodeId to it } }
            .associate { (nodeId, name) -> nodeId to OrgNodeBrief(nodeId = nodeId, name = name, fullPath = name) }

    // ── V4 起本端口不再回答班级（以下三个方法已 @Deprecated，保留实现只为满足接口）──────
    //
    // 返回"没有这个班级"是**供应方的真实行为**：班级不在 `t_org_node` 里，组织树根本不知道它。
    // 替身刻意**不**在这里也登记一份班级——那样会让"staffing 又用回旧端口"这种回归在测试里
    // 静默通过（本该报红的用例变成绿灯），而班级的替身是 `InMemoryClazzQueryPort`。

    @Deprecated("V4 起班级不在组织树内（见 ClazzQueryPort）；本端口只据点与部门。")
    override fun existsOpenClazz(clazzId: Long): Boolean = false

    @Deprecated("V4 起班级不在组织树内（见 ClazzQueryPort）；本端口只据点与部门。")
    override fun activeClazzIds(campusId: Long): List<Long> = emptyList()

    @Deprecated("V4 起班级不在组织树内（见 ClazzQueryPort）；本端口只据点与部门。")
    override fun clazzBrief(clazzIds: Collection<Long>): List<ClazzBrief> = emptyList()
}

/**
 * `ClazzQueryPort` 的内存替身（V4 的班级侧事实，生产里由 org-structure 供应）。
 *
 * 用法：[putClazz] 登记班级 → 驱动 staffing 的命令/查询；查不到的 id ⇒ `null` / `false` /
 * 不出现在结果里（**这是生产行为**：班级不存在或已逻辑删除）。
 *
 * ## 它为什么独立于 `InMemoryStructureQueryPort`
 *
 * V4 起"班级"与"组织节点"是两个端口回答的两件事：班级不在组织树里。两者混在一个替身里，
 * 就等于默许被测代码继续把班级当节点用——那正是 C21 要修掉的缺陷。
 *
 * 与其它替身同一纪律：**只回答事实，不含业务规则**。"班级在不在、是否已结班"是 fact；
 * "已结班能不能绑人"是被测代码（应用层）的判断，不在这里。
 */
class InMemoryClazzQueryPort : ClazzQueryPort {

    private val clazzes = ConcurrentHashMap<Long, ClazzFixture>()

    /**
     * 登记一个班级。
     *
     * @param displayName 展示名；默认与 [name] 相同（= 非升级制的口径）。升级制班级由供应方按
     *        **业务今天**解析目标学期后合成 `"年级·班级名"`——测试要断言"读侧取的是展示名而非
     *        原始名"时显式传它。
     * @param status 生命周期状态；[ClazzStatus.CLOSED] 用来测"已结班不得再绑人"（或用 [closeClazz]）。
     * @param startTermId 起始学期 id；staffing **不消费学期**（任教段自带起止日期），
     *        这里只填一个满足契约形状的占位值。
     */
    fun putClazz(
        clazzId: Long,
        campusId: Long,
        name: String,
        displayName: String = name,
        status: ClazzStatus = ClazzStatus.ACTIVE,
        clazzType: ClazzType = ClazzType.NON_PROMOTION,
        startTermId: Long = PLACEHOLDER_START_TERM_ID,
    ) {
        clazzes[clazzId] = ClazzFixture(
            campusId = campusId,
            name = name,
            displayName = displayName,
            status = status,
            clazzType = clazzType,
            startTermId = startTermId,
        )
    }

    /** 结班（R3/C4：此后不得再绑学生与任教）。未登记过的 id 无操作。 */
    fun closeClazz(clazzId: Long) {
        clazzes.computeIfPresent(clazzId) { _, it -> it.copy(status = ClazzStatus.CLOSED) }
    }

    override fun exists(clazzId: Long): Boolean = clazzes.containsKey(clazzId)

    override fun clazzName(clazzId: Long): String? = clazzes[clazzId]?.name

    override fun campusOf(clazzId: Long): Long? = clazzes[clazzId]?.campusId

    override fun clazzType(clazzId: Long): ClazzType? = clazzes[clazzId]?.clazzType

    override fun existsOpen(clazzId: Long): Boolean = clazzes[clazzId]?.status?.isClosed == false

    override fun activeClazzIds(campusId: Long): List<Long> =
        clazzes.filterValues { it.campusId == campusId && !it.status.isClosed }.keys.sorted()

    override fun clazzBriefs(clazzIds: Collection<Long>): List<ClazzBrief> =
        clazzIds.distinct().mapNotNull { clazzId ->
            val fixture = clazzes[clazzId] ?: return@mapNotNull null
            ClazzBrief(
                clazzId = clazzId,
                campusId = fixture.campusId,
                name = fixture.name,
                displayName = fixture.displayName,
                clazzType = fixture.clazzType,
                status = fixture.status,
                startTermId = fixture.startTermId,
            )
        }

    private data class ClazzFixture(
        val campusId: Long,
        val name: String,
        val displayName: String,
        val status: ClazzStatus,
        val clazzType: ClazzType,
        val startTermId: Long,
    )

    /**
     * staffing **不消费学期解析**（任教段自带起止日期，`_contracts` 的这条能力是 2026-10-10
     * 为 enrollment 名册加的）。因此这里刻意**抛异常而不是返回 `null`**：返回 `null` 会让
     * "staffing 里误用了学期解析"表现为一个看起来正常的空结果，而这里要的是一个立刻失败的信号
     * （与生产的宽松桩纪律同一条：桩要么显式失败，要么留下痕迹）。
     */
    override fun resolveClazzTerm(clazzId: Long, termId: Long?, asOfDate: LocalDate): ClazzTermRef? =
        throw UnsupportedOperationException(
            "staffing 不消费学期解析：InMemoryClazzQueryPort.resolveClazzTerm 是端口契约的占位实现，" +
                "被调用说明有人在 staffing 里用了不属于它的能力（clazzId=$clazzId）",
        )

    /** 同上：年级/展示名派生是 enrollment 端点 53/54 的能力，staffing 不该碰。 */
    override fun clazzTermDerivations(
        clazzIds: Collection<Long>,
        termId: Long?,
        asOfDate: LocalDate,
    ): List<ClazzTermDerivation> = throw UnsupportedOperationException(
        "staffing 不消费班级派生：clazzTermDerivations 是端口契约的占位实现，" +
            "被调用说明有人在 staffing 里用了不属于它的能力（clazzIds=$clazzIds）",
    )

    override fun clazzTermSpans(
        clazzIds: Collection<Long>,
        from: LocalDate?,
        to: LocalDate?,
    ): List<ClazzTermSpan> = throw UnsupportedOperationException(
        "staffing 不消费逐学期展开：clazzTermSpans 是端口契约的占位实现，" +
            "被调用说明有人在 staffing 里用了不属于它的能力（clazzIds=$clazzIds）",
    )

    companion object {
        /** 起始学期 id 的占位值（staffing 不消费学期，契约要求该字段非空）。 */
        const val PLACEHOLDER_START_TERM_ID = 9_000_000_100L
    }
}

/**
 * `RoleCatalogPort` 的内存替身：一个可配置的角色 code 集合 + 一组"不可手工授予"的 code。
 *
 * "这个角色存在吗、能不能授予"是 identity 的事实，替身只回答集合成员关系；
 * 命令处理器负责把"不存在"变成 30007、把"不可授予"变成 30013（那些逻辑是被测对象，不在这里）。
 *
 * 默认把三类教师角色登记为**不可授予**：那是生产里 `is_assignable = false` 的行为，
 * 因此"手工授予班主任角色被拒"这条用例靠默认值就能测。
 */
class InMemoryRoleCatalogPort(
    // "coach" 是一个**非派生**的可授予角色：测试里要授显式角色时用它——
    // "teacher" 是任教派生的 code（TeachingType.TEACHER），授予它会被可授予性守卫拒绝
    initial: Set<String> = setOf("tenant-admin", "coach") + TeachingType.ROLE_CODES,
    private val nonAssignable: Set<String> = TeachingType.ROLE_CODES,
) : RoleCatalogPort {

    private val codes = initial.toMutableSet()

    /** 登记角色（测试中途新增角色用）。 */
    fun register(code: String) {
        codes += code
    }

    override fun existingRoleCodes(roleCodes: Collection<String>): Set<String> =
        roleCodes.filter { it in codes }.toSet()

    override fun nonAssignableRoleCodes(roleCodes: Collection<String>): Set<String> =
        roleCodes.filter { it in nonAssignable && it in codes }.toSet()
}

/**
 * `TenantRoleProvisioningPort` 的内存替身（真实实现见 identity 的 `TenantAdminRoleProvisioner`）。
 *
 * 它模拟供应方最关键的三条契约：
 * 1. **返回角色 code**（调用方不得硬编码 `"tenant-admin"` 这类字面量）；
 * 2. **幂等**（发件箱是 at-least-once，入驻订阅方会被重复投递）；
 * 3. **教师角色懒开通**（存量租户不会重新入驻，因此首次分配任教时才建）。
 *
 * [calls] / [teacherRoleCalls] 记录被开通的租户，用来断言"确实走了这条路径"。
 */
class InMemoryTenantRoleProvisioningPort(
    private val code: String = "tenant-admin",
) : TenantRoleProvisioningPort {

    /** 每次调用的租户 id（含重复调用，便于断言幂等路径也被走到）。 */
    val calls: MutableList<Long> = mutableListOf()

    /** 已开通管理员角色的租户（模拟"角色已存在"）。 */
    val provisioned: MutableSet<Long> = mutableSetOf()

    /** 每次教师角色开通调用的租户 id。 */
    val teacherRoleCalls: MutableList<Long> = mutableListOf()

    override fun ensureTenantAdminRole(tenantId: Long): String {
        calls += tenantId
        provisioned += tenantId
        return code
    }

    override fun ensureTeacherRoles(tenantId: Long): TeacherRoleCodes {
        teacherRoleCalls += tenantId
        return TeacherRoleCodes(
            headTeacher = TeachingType.HEAD_TEACHER.roleCode,
            teacher = TeachingType.TEACHER.roleCode,
            lifeTeacher = TeachingType.LIFE_TEACHER.roleCode,
        )
    }
}

/**
 * `AccountProvisioningPort` 的内存替身（真实实现见 identity 的 `AccountProvisioningAdapter`）。
 *
 * ## 它模拟的关键契约
 *
 * 1. **幂等**：同一手机号第二次调用返回既有账号、`created = false`、`initialPassword = null`
 *    （不重置口令——那会静默破坏用户正在用的密码）；
 * 2. **手机号 → 账号的映射**是稳定的（同一手机号永远拿到同一个 accountId）。
 *
 * [phones] 可按测试需要预置（模拟"该手机号已有账号"）。
 */
class InMemoryAccountProvisioningPort(
    preexisting: Map<String, Long> = emptyMap(),
) : AccountProvisioningPort {

    private val accounts: MutableMap<String, Long> = ConcurrentHashMap(preexisting)
    private val ids = AtomicLong(900_000L)

    /** 每次调用的手机号（含重复调用）。 */
    val provisionCalls: MutableList<String> = mutableListOf()

    /**
     * 清空全部状态（替身是单例 Bean，跨用例共享）：替身记录着"该手机号已有账号"的事实，
     * 不清的话上一个用例建过的账号会泄漏到下一个用例，"必须代建"这条断言就会随机报红
     * （与 `InMemoryOnboardingStepReportingPort.reset` 同一纪律）。
     */
    fun reset() {
        accounts.clear()
        provisionCalls.clear()
    }

    /**
     * 预置一个"已有账号"（模拟该手机号此前已注册）。
     *
     * 用途：**入驻订阅**要取创建者账号的手机号作为管理员员工的联系方式，
     * 而真实链路里创建者账号是注册时建的——本替身没有注册入口，因此测试用这个方法预置。
     */
    fun registerAccount(accountId: Long, phone: String) {
        accounts[phone] = accountId
    }

    override fun provisionByPhone(phone: String, provisionedByEmployeeId: Long?): ProvisionedAccount {
        provisionCalls += phone
        accounts[phone]?.let { existing ->
            // 幂等路径：复用既有账号，不重置口令
            return ProvisionedAccount(accountId = existing, phone = phone, created = false)
        }
        val accountId = ids.incrementAndGet()
        accounts[phone] = accountId
        return ProvisionedAccount(
            accountId = accountId,
            phone = phone,
            created = true,
            initialPassword = "InitPassw0rd1234",
        )
    }

    override fun phoneOf(accountId: Long): String? =
        accounts.entries.firstOrNull { it.value == accountId }?.key
}

/**
 * `NotificationPort` 的内存替身：记录"发过哪些短信"，供断言。
 *
 * 默认**发送成功**（返回 true）。把 [failAll] 置为 true 可模拟"通道不可用"，
 * 用来验证"通知失败不回滚业务、只回报 notified = false"这条纪律。
 */
class RecordingNotificationPort(
    private val failAll: Boolean = false,
) : NotificationPort {

    /** 已发送的短信（手机号 + 模板 + 参数）。 */
    val sent: MutableList<SentSms> = mutableListOf()

    override fun sendSms(to: String, template: NotificationTemplate, params: Map<String, String>): Boolean {
        sent += SentSms(to, template, params)
        return !failAll
    }

    data class SentSms(
        val phone: String,
        val template: NotificationTemplate,
        val params: Map<String, String>,
    )
}
