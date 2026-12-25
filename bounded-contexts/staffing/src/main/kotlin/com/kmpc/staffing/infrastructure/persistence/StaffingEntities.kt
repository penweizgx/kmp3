package com.kmpc.staffing.infrastructure.persistence

import com.kmpc.contracts.vo.TeachingType
import com.kmpc.platform.persistence.jpa.OptAuditedEntity
import com.kmpc.platform.persistence.tenant.TenantTable
import com.kmpc.platform.persistence.tenant.TenantTableScope
import com.kmpc.staffing.domain.employee.Employee
import com.kmpc.staffing.domain.employee.EmployeeProfile
import com.kmpc.staffing.domain.employee.EmployeeStatus
import com.kmpc.staffing.domain.employee.Gender
import com.kmpc.staffing.domain.employee.TeachingAssignment
import com.kmpc.staffing.domain.link.EmployeeAccountLink
import com.kmpc.staffing.domain.link.LinkStatus
import jakarta.persistence.CollectionTable
import jakarta.persistence.Column
import jakarta.persistence.ElementCollection
import jakarta.persistence.Embeddable
import jakarta.persistence.Entity
import jakarta.persistence.FetchType
import jakarta.persistence.Id
import jakarta.persistence.JoinColumn
import jakarta.persistence.Table
import jakarta.persistence.UniqueConstraint
import org.hibernate.annotations.Fetch
import org.hibernate.annotations.FetchMode
import java.time.Instant
import java.time.LocalDate

/**
 * `t_employee`：员工（**租户级**表，物理名 `t_employee_<tenantId>`）。
 *
 * ## 集合表为什么是三个而不是一个
 *
 * 部门、任教段、角色是三类**语义不同**的事实（挂载 vs 任教 vs 授权），混在一张
 * "属性表"里会带来一个经典麻烦：查"谁在这个部门"要为每个查询带上类型条件，
 * 漏一次就会把角色 code 当成部门 id。三张小表各自带唯一键，语义在表结构里就是清楚的。
 *
 * 集合表名**必须与宿主同前缀**（`t_`）：写错前缀会被平台的启动校验拦住——
 * 那等于一张不受租户改写保护的集合表（ADR-0005 §8 实测结论）。
 *
 * ## 列名说明
 *
 * `employee_name` 而不是 `name`：与 `t_org_node.node_name` 同一理由——避开歧义，
 * 让"这是员工的名字"在裸 SQL 里也读得出来。`status` 用 `employee_status`（MySQL 关键字避让）。
 *
 * ## 软删（`opt_deleted`）
 *
 * 员工是本仓库第一个有**真实删除入口**的聚合（v3 的"彻底删除"）。
 * 删除落在 [bind] 里：聚合标记 `isDeleted` 时调基类的 `markLogicallyDeleted(id)`，
 * 此后经 JPA 的查询（含 `findById`）都看不到这行（基类 `@SQLRestriction("opt_deleted = 0")`），
 * 而原生 SQL 仍看得到——审计与修复脚本需要读历史行。
 */
@Entity
@Table(name = "t_employee")
@TenantTable(TenantTableScope.TENANT)
class EmployeeEntity : OptAuditedEntity() {

    /**
     * 员工 id（12 位编号：租户 id + 员工序号，应用侧生成）。
     *
     * 列名与属性名都是 `id`（单列代理主键规则，见 ADR-0005 §14）；
     * 本表另有一列 `tenant_id`，那是**归属**而不是主键。
     */
    @Id
    @Column(name = "id", length = 64, nullable = false)
    var id: Long = 0
        private set

    /**
     * 归属租户。
     *
     * 表级隔离下每个租户本来就是独立物理表，这一列在物理上是冗余的；保留它有两个理由：
     * ① 不变量在表结构里可读（"员工属于某个租户"）；② 跨租户审计/排障时不必先看表名。
     */
    @Column(name = "tenant_id", length = 64, nullable = false)
    var tenantId: Long = 0
        private set

    @Column(name = "employee_name", length = 50, nullable = false)
    var name: String = ""
        private set

    /**
     * 手机号（人事联系事实；**租户内唯一**）。
     *
     * ## 为什么员工**存**手机号（2026-09-22 v3 口径变更）
     *
     * 本表原先的立场是"手机号是账号的属性，员工存一份必然漂移"。v3 推翻它，
     * 因为两个手机号的**语义不同**：账号的是**登录名**（全局唯一，换绑要走验证码流程），
     * 员工的是**人事联系事实**（租户内唯一，用于按手机号找人、以及"无账号则代建账号"）。
     * 真正会漂移的是"把两者当成同一个字段去同步"，而不是"各存各的"——
     * 因此绑定账号时以员工手机号为初始值去查/建账号，之后**互不同步**。
     *
     * 唯一性由 `uk_t_employee_phone (phone, opt_deleted)` 保证：`opt_deleted` 存该行自己的 id，
     * 因此"一条有效 + 任意多条历史"，员工被彻底删除后手机号可被新员工复用。
     */
    @Column(name = "phone", length = 32, nullable = false)
    var phone: String = ""
        private set

    /** 性别：`MALE` / `FEMALE` / `UNKNOWN`；null 表示未填写。 */
    @Column(name = "gender", length = 16, nullable = true)
    var gender: String? = null
        private set

    /** 身份证号（明文存；展示脱敏在查询服务层做——仓库无字段级加密基座）。 */
    @Column(name = "id_card_no", length = 32, nullable = true)
    var idCardNo: String? = null
        private set

    /** 居住地址。 */
    @Column(name = "address", length = 200, nullable = true)
    var address: String? = null
        private set

    /** 所属单位 id（总部或校区）。 */
    @Column(name = "unit_id", length = 64, nullable = false)
    var unitId: Long = 0
        private set

    @Column(name = "employee_status", length = 16, nullable = false)
    var status: String = ""
        private set

    /**
     * 入职时间（**业务语义**的时间，可填过去日期）。
     *
     * 与 `opt_created_at` 是两个不同的东西：那个是"这行何时落的库"，
     * 删除 1 小时窗口用的是它（见 `EmployeeDeletionPolicy`），不是本列。
     */
    @Column(name = "onboarded_at", nullable = false)
    var onboardedAt: Instant = Instant.EPOCH
        private set

    @Column(name = "resigned_at", nullable = true)
    var resignedAt: Instant? = null
        private set

    // 审计时间、乐观锁版本与逻辑删除标记来自 [OptAuditedEntity]（`opt_*` 四列）：
    // 原先这里自己声明 `created_at`/`updated_at`，且 bind() 里要用
    // `if (createdAt == Instant.EPOCH)` 判"是不是新行"——基类的回调消掉了这个判断。
    /**
     * 兼任的下属部门。
     *
     * `@Fetch(SUBSELECT)`：见下方 `teachings` 的 KDoc（三个集合表同一处置）。
     */
    @ElementCollection(fetch = FetchType.EAGER)
    @Fetch(FetchMode.SUBSELECT)
    @CollectionTable(
        name = "t_employee_department",
        joinColumns = [JoinColumn(name = "employee_id", nullable = false)],
    )
    @Column(name = "department_id", length = 64, nullable = false)
    var departmentIds: MutableSet<Long> = mutableSetOf()
        private set

    /**
     * 班级任教段值对象集合（`EAGER` + `@Fetch(SUBSELECT)`，将列表集合查询收敛为恒 3 条；更新为 delete-all + reinsert）。
     * 详见 `docs/backend/design-notes/staffing.md`。
     */
    @ElementCollection(fetch = FetchType.EAGER)
    @Fetch(FetchMode.SUBSELECT)
    @CollectionTable(
        name = "t_employee_teaching",
        joinColumns = [JoinColumn(name = "employee_id", nullable = false)],
    )
    var teachings: MutableSet<TeachingAssignmentEmbeddable> = mutableSetOf()
        private set

    /**
     * 持有的**显式**角色 code。
     *
     * 取 `EAGER`：逐请求解析权限时要读它（认证链上最不该在这里遇到
     * `LazyInitializationException`），而一个员工的角色数是个位数。
     * 批量取数方式（`@Fetch(SUBSELECT)`）与理由见 [teachings] 的 KDoc。
     *
     * ⚠️ 三类教师角色**不在这里**：它们由任教段派生（`Employee.derivedRoleCodes()`）。
     */
    @ElementCollection(fetch = FetchType.EAGER)
    @Fetch(FetchMode.SUBSELECT)
    @CollectionTable(
        name = "t_employee_role",
        joinColumns = [JoinColumn(name = "employee_id", nullable = false)],
    )
    @Column(name = "role_code", length = 64, nullable = false)
    var roleCodes: MutableSet<String> = mutableSetOf()
        private set

    /** 用聚合状态覆盖本实体（新增与更新共用一条路径）。 */
    fun bind(employee: Employee) {
        id = employee.id
        tenantId = employee.tenantId
        name = employee.name
        phone = employee.phone
        gender = employee.profile.gender?.name
        idCardNo = employee.profile.idCardNo
        address = employee.profile.address
        unitId = employee.unitId
        status = if (employee.resigned) RESIGNED else ACTIVE
        onboardedAt = employee.onboardedAt
        resignedAt = employee.resignedAt
        replace(departmentIds, employee.departmentIds)
        replace(teachings, employee.teachings.map { TeachingAssignmentEmbeddable.of(it) }.toSet())
        replace(roleCodes, employee.roleCodes)

        // 彻底删除：软删标记由**实体**落到基类的受保护方法上（领域层不认识 opt_deleted）。
        // 标记值是**该行自己的 id**（不是 1）：唯一键要靠它表达"一条有效 + 任意多条历史"，
        // 写成 1 会让同手机号第二次删除撞 `uk_t_employee_phone`。
        if (employee.isDeleted) markLogicallyDeleted(employee.id)
    }

    /**
     * 原地替换集合。
     *
     * **必须原地 `clear()` + `addAll()`**：整体替换字段会让 Hibernate 丢掉对受管集合的跟踪，
     * 表现为"改了挂载/角色，库里没变"（identity 的 `RoleEntity` 记录过同一坑）。
     */
    private fun <T> replace(target: MutableSet<T>, source: Set<T>) {
        if (target.toSet() == source) return
        target.clear()
        target.addAll(source)
    }

    /** 转领域聚合（不产生事件）。 */
    fun toDomain(): Employee = Employee.rehydrate(
        employeeId = id,
        tenantId = tenantId,
        profile = EmployeeProfile(
            name = name,
            phone = phone,
            gender = gender?.let { Gender.valueOf(it) },
            idCardNo = idCardNo,
            address = address,
            onboardedAt = onboardedAt,
        ),
        unitId = unitId,
        departmentIds = departmentIds.toSet(),
        teachings = teachings.map { it.toDomain() },
        roleCodes = roleCodes.toSet(),
        status = if (status == RESIGNED) EmployeeStatus.RESIGNED else EmployeeStatus.ACTIVE,
        resignedAt = resignedAt,
        // `opt_created_at` 的**领域投影**：1 小时删除窗口的基准（见 `EmployeeDeletionPolicy`）。
        // 领域层不认识 `opt_*`，因此由映射层在这里换算成业务字段。
        recordedAt = optCreatedInstant(),
        version = optVersion.toLong(),
    )

    companion object {
        const val ACTIVE = "ACTIVE"
        const val RESIGNED = "RESIGNED"
    }
}

/**
 * `t_employee_teaching`：任教段的 `@Embeddable` 映射（值对象 ↔ 表行的桥）。
 *
 * ## 为什么单独一个类而不是直接映射 [TeachingAssignment]
 *
 * 领域值对象**不认识 JPA 注解**（领域层零框架依赖是架构守卫强制的规则），
 * 因此需要一层纯映射用的 `@Embeddable`。它只做字段搬运 + 一个派生列的计算。
 *
 * ## `open_flag`：唯一性开关（派生列）
 *
 * 「同一 `(员工, 班级, 类型)` 至多一条开放段」这条不变量在**数据库侧**由
 * `uk_t_employee_teaching_open (employee_id, clazz_id, teaching_type, open_flag)` 兜底：
 * 开放段 `open_flag = 1`、已截断段为 `NULL`，而 MySQL 的唯一索引不认为两个 NULL 相等，
 * 因此历史段可以有很多条、开放段永远只有一条（与 `p_employee_account_link.active_flag`
 * 同一手法）。这一列**不出现在领域对象上**，只在这里按 `endDate` 计算。
 *
 * ## 主键为什么含 `from_date`
 *
 * `(employee_id, clazz_id, teaching_type, from_date)`：允许"解除后重新分配"产生
 * **多段历史**（同一对员工-班级-类型可以有多条已结束段，起始日期各不相同）。
 * 若主键只有前三列，第二次分配就会撞键——而"他带过两次这个班"是真实存在的情况。
 */
@Embeddable
class TeachingAssignmentEmbeddable {

    @Column(name = "clazz_id", nullable = false)
    var clazzId: Long = 0

    @Column(name = "teaching_type", length = 16, nullable = false)
    var teachingType: String = TeachingType.TEACHER.name

    @Column(name = "from_date", nullable = false)
    var fromDate: LocalDate = LocalDate.EPOCH

    /** 任教结束日期；`NULL` = 开放段。 */
    @Column(name = "end_date", nullable = true)
    var endDate: LocalDate? = null

    /** 唯一性开关：开放段 = 1、已截断 = `NULL`（见类 KDoc）。 */
    @Column(name = "open_flag", nullable = true)
    var openFlag: Int? = null

    /** 按值比较：它是 `@ElementCollection` 的元素，Hibernate 的集合语义依赖它。 */
    override fun equals(other: Any?): Boolean =
        other is TeachingAssignmentEmbeddable &&
            other.clazzId == clazzId &&
            other.teachingType == teachingType &&
            other.fromDate == fromDate &&
            other.endDate == endDate

    override fun hashCode(): Int {
        var result = clazzId.hashCode()
        result = 31 * result + teachingType.hashCode()
        result = 31 * result + fromDate.hashCode()
        result = 31 * result + (endDate?.hashCode() ?: 0)
        return result
    }

    override fun toString(): String =
        "TeachingAssignmentEmbeddable(clazzId=$clazzId, type=$teachingType, from=$fromDate, end=$endDate)"

    /** 值对象 → 表行（`openFlag` 由 `endDate` 派生）。 */
    fun bind(assignment: TeachingAssignment) {
        clazzId = assignment.clazzId
        teachingType = assignment.type.name
        fromDate = assignment.fromDate
        endDate = assignment.endDate
        openFlag = if (assignment.isOpen) OPEN_FLAG else null
    }

    /** 表行 → 值对象。 */
    fun toDomain(): TeachingAssignment = TeachingAssignment(
        clazzId = clazzId,
        type = TeachingType.valueOf(teachingType),
        fromDate = fromDate,
        endDate = endDate,
    )

    companion object {
        /** 开放段的唯一性开关值（见类 KDoc）。 */
        const val OPEN_FLAG = 1

        /** 从值对象构造（`bind` 的伴生入口，便于 `map { ... }.toSet()`）。 */
        fun of(assignment: TeachingAssignment): TeachingAssignmentEmbeddable =
            TeachingAssignmentEmbeddable().also { it.bind(assignment) }
    }
}

/**
 * `p_employee_account_link`：员工-账号关联（平台级表，支持登录前跨租户查工作空间）。
 * `active_flag` 有效为 `1`、注销为 `NULL`，利用 MySQL 唯一索引不视 NULL 相等保留历史行。详见 `docs/backend/design-notes/staffing.md`。
 */
@Entity
@Table(
    name = "p_employee_account_link",
    uniqueConstraints = [
        // 同租户同账号最多一条**有效**关联（产品口径的核心不变量）
        UniqueConstraint(
            name = "uk_p_employee_account_link_account",
            columnNames = ["tenant_id", "account_id", "active_flag"],
        ),
        // 同租户同员工最多一条有效关联（否则一个员工能被两个账号"代表"）
        UniqueConstraint(
            name = "uk_p_employee_account_link_employee",
            columnNames = ["tenant_id", "employee_id", "active_flag"],
        ),
    ],
)
@TenantTable(TenantTableScope.PLATFORM)
class EmployeeAccountLinkEntity : OptAuditedEntity() {

    @Id
    @Column(name = "id", length = 64, nullable = false)
    var id: Long = 0
        private set

    @Column(name = "tenant_id", length = 64, nullable = false)
    var tenantId: Long = 0
        private set

    @Column(name = "account_id", length = 64, nullable = false)
    var accountId: Long = 0
        private set

    @Column(name = "employee_id", length = 64, nullable = false)
    var employeeId: Long = 0
        private set

    @Column(name = "status", length = 16, nullable = false)
    var status: String = ""
        private set

    /** 唯一性开关：有效 = 1，已注销 = NULL（见类 KDoc 的 NULL 语义说明）。 */
    @Column(name = "active_flag", nullable = true)
    var activeFlag: Int? = null
        private set

    @Column(name = "linked_at", nullable = false)
    var linkedAt: Instant = Instant.EPOCH
        private set

    @Column(name = "revoked_at", nullable = true)
    var revokedAt: Instant? = null
        private set

    @Column(name = "revoked_reason", length = 200, nullable = true)
    var revokedReason: String? = null
        private set

    fun bind(link: EmployeeAccountLink) {
        id = link.id
        tenantId = link.tenantId
        accountId = link.accountId
        employeeId = link.employeeId
        status = link.status.name
        activeFlag = if (link.isActive) ACTIVE_FLAG else null
        linkedAt = link.linkedAt
        revokedAt = link.revokedAt
        revokedReason = link.revokedReason
    }

    fun toDomain(): EmployeeAccountLink = EmployeeAccountLink.rehydrate(
        linkId = id,
        tenantId = tenantId,
        accountId = accountId,
        employeeId = employeeId,
        status = LinkStatus.valueOf(status),
        linkedAt = linkedAt,
        revokedAt = revokedAt,
        revokedReason = revokedReason,
        version = optVersion.toLong(),
    )

    companion object {
        /** 有效行的 `active_flag` 取值。 */
        const val ACTIVE_FLAG = 1
    }
}
