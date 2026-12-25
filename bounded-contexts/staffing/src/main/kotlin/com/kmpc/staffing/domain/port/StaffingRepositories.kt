package com.kmpc.staffing.domain.port

import com.kmpc.contracts.vo.TeachingType
import com.kmpc.staffing.domain.employee.Employee
import com.kmpc.staffing.domain.employee.EmployeeListFilter
import com.kmpc.staffing.domain.employee.EmployeeSortKey
import com.kmpc.staffing.domain.link.EmployeeAccountLink
import java.time.LocalDate

/**
 * 员工仓储。
 *
 * 实现是租户分表（`t_employee_<tenantId>`），因此**所有方法都必须在租户上下文内调用**：
 * 缺上下文时平台的 SQL 改写会抛 `TenantContextMissingException`——这是期望行为，
 * 静默按模版表读写会变成跨租户污染。
 */
interface EmployeeRepository {

    /** 按 id 查员工（租户分表内主键）；不存在返回 null。 */
    fun findById(employeeId: Long): Employee?

    /**
     * 按手机号查员工（租户内唯一）。
     *
     * 用途：建档/改档的**唯一性预检查**（唯一索引作并发兜底，两者必须同一语义）。
     * 返回整个聚合而不是布尔值：调用方报错时要能点出"被谁占了"
     * （`EmployeePhoneTakenException` 带上对方的员工 id，排查时能直接拿去查库）。
     */
    fun findByPhone(phone: String): Employee?

    /**
     * 满足筛选条件的员工数（软删行不可见：实体基类的 `@SQLRestriction` 已排除）。
     *
     * ## 为什么必须是独立的一条 `count`，而不是"取回列表再 `size`"
     *
     * `docs/ddd-modeling-v3/staffing/query-readmodels.md` 的账：分页的收益**在行数上**。
     * `list.size` 会把整个租户的员工取回来（连带 3 个 EAGER 集合表与装配），
     * 那就等于没分页；窗口函数则要求把分页条件塞进子查询、且在 MySQL 5.7 上不可用。
     * JPQL 的 `count(e)` **不加载任何集合** ⇒ 恒 1 条 SQL、与页大小无关。
     *
     * ## 与列表查询**共用同一段条件构造器**（结构性要求）
     *
     * 实现里 `count` 与分页列表都调同一个 `whereOf(filter)`。这不是"建议"：
     * 两套条件漂移的后果是"共 37 人但翻到第 2 页是空的"，而且**不会报错**。
     */
    fun countByFilter(filter: EmployeeListFilter): Long

    /**
     * 满足筛选条件的员工，按 [sort]（白名单键）排序，取 `[offset, offset + limit)`。
     *
     * [sort] 为空表示**用缺省排序** `id asc`（与改造前的 `order by e.id` 逐字一致）；
     * 排序键的**白名单校验**在应用层完成（`EmployeeSort.parse`），仓储只认枚举，
     * 因此调用方字符串没有任何一条路径能变成 JPQL 片段。
     *
     * 越界（`offset >= total`）时调用方**根本不调本方法**——那条路径只发一条 count
     * （与班级列表同一取舍：越界通常只是数据被删了，不该为它多打一次库）。
     *
     * ⚠️ 实现**必须**保证三个 `EAGER` 集合表只覆盖本页宿主。`setMaxResults` 本身**做不到**这件事：
     * `@Fetch(SUBSELECT)` 的集合子查询**不带上层的 `limit`**，一条带 `limit` 的聚合查询会让
     * 集合表取回**全租户**的行（语句条数却完全正常）。现实现因此分两段取（先本页 id、再按 id 取聚合），
     * 理由与实测写在 `JpaEmployeeRepository.findPageByFilter` 的 KDoc；
     * 行级护栏是 `EmployeeListPaginationIT`（在 JDBC 层数行数，不数语句）。
     */
    fun findPageByFilter(
        filter: EmployeeListFilter,
        sort: List<EmployeeSortKey>,
        offset: Int,
        limit: Int,
    ): List<Employee>

    /**
     * **当前在该班级有开放任教段**的员工（按 id 升序）。
     *
     * 用途：`StaffingValidationPort.assignTeaching` 计算差量——它拿到的是"这个班本次
     * 应当有的完整名单"，必须能回答"现在有谁在教"，才能算出要新增谁、要解除谁。
     *
     * 只返回**开放段**（`endDate IS NULL`）的员工：已结束的历史段不算"在教"。
     */
    fun findByOpenTeaching(clazzId: Long): List<Employee>

    /**
     * 某班**当前开放任教段**的元组投影（读侧专用；`UC-Q5` / F4-A 班级任教名单）。
     *
     * ## 为什么是元组投影，而不是复用 [findByOpenTeaching]
     *
     * [findByOpenTeaching] 返回**聚合**，会把三个 `EAGER + @Fetch(SUBSELECT)` 集合表
     * （部门 / 任教 / 角色）一起取回来——本读侧一个都不需要（只要"谁、以什么类型、从何时起"）。
     * 取回的行数才是要省的东西（`query-readmodels.md` 的分页/行数账同一口径）。
     *
     * 过滤条件与投影形态**承接**已退役的 `StaffingTeachingReadAdapter`（2026-10-05 删除，
     * 见 `docs/ddd-modeling-v3/staffing/clazz-teaching-read-and-f4-roster.md` §1.6/§4.8）：
     * 那句 JPQL 是 `tuple 投影 + t.clazzId in :clazzIds + t.endDate is null + order by e.id`；
     * 本方法是它的**单班形态**（`t.clazzId = :clazzId`，端点只有一个班级参数）并且多取一列员工姓名
     * （端点要下发 `employeeName`）。
     *
     * `order by e.id` 保留在 SQL 里（让裸行可复现），但**响应顺序由应用层决定**（§4.5 的
     * 类型序在 JPQL 里要写 CASE，且内存排序可被纯逻辑用例钉住）。
     */
    fun findOpenTeachingRows(clazzId: Long): List<OpenTeachingRow>

    /**
     * 持有**任一**给定角色 code 的在职员工数。
     *
     * 供 `StaffDirectoryPort.hasActiveGrants`（identity 的角色退役前置）：只要还有在职员工持有，
     * 该角色就仍"生效"，不得退役。按 code 而不是 id 计数，理由见 `StaffDirectoryPort` 的 KDoc。
     */
    fun countActiveByRoleCodes(roleCodes: Collection<String>): Long

    /** 持有某角色 code 的在职员工数（角色退役守卫的精确计数）。 */
    fun countActiveByRoleCode(roleCode: String): Long

    /**
     * 本租户**已发放过的最大员工序号**；一个员工都没有时返回 0。
     *
     * ## 为什么不能写成 `findAll().maxOf { 序号 }`
     *
     * 因为**必须包含墓碑**：`opt_deleted != 0` 的软删行在 JPA 侧看不见
     * （实体基类有 `@SQLRestriction("opt_deleted = 0")`），但它的**物理主键行还在**。
     * 漏掉墓碑的后果是确定的：新版档会发出一个已被墓碑占用的 id ⇒ INSERT 撞主键。
     * 因此实现走**原生 SQL** 数裸表 `t_employee`（含墓碑行）。
     *
     * ## 唯一的用途：给序号发放兜底（**不要**拿它做别的）
     *
     * 只有两个消费点，都在"员工编号"这一条线上：
     * 1. `MySqlEmployeeNumberSequence` 自愈（计数器行缺失或落后时不得从 1 重新发号）；
     * 2. `EmployeeCommandHandler` 建档时的"只插不改"断言（发出的号必须严格大于它）。
     *
     * 展示/审计要的"第几名员工"请用 `EmployeeNumbering.employeeSequenceOf(employeeId)`：
     * 那是纯函数、不查库，也不掺本方法"含墓碑"的口径。
     */
    fun maxIssuedEmployeeSequence(): Int

    /**
     * 保存（新增或更新）。
     *
     * 与 `UserAccountRepository.save` 同一纪律：实现内部**自己 flush**，
     * 让唯一索引/乐观锁冲突在调用点暴露，而不是拖到事务提交时越过处理器边界。
     */
    fun save(employee: Employee)
}

/**
 * 一条**开放任教段**的元组投影（[EmployeeRepository.findOpenTeachingRows] 的元素）。
 *
 * 刻意**不是**聚合、也不是聚合的片段：它只有读侧要下发的四个事实
 * （谁、以什么类型、从何时起），没有任何集合、没有 `endDate`（调用方查的就是开放段，
 * 该字段恒为 null ⇒ 下发它只会造出永远不命中的分支）。
 */
data class OpenTeachingRow(
    /** 任教员工 id。 */
    val employeeId: Long,
    /** 任教员工姓名（`t_employee.employee_name`，本上下文内的列）。 */
    val employeeName: String,
    /** 任教类型（`HEAD_TEACHER` / `TEACHER` / `LIFE_TEACHER`）。 */
    val type: TeachingType,
    /** 本段起始日。 */
    val fromDate: LocalDate,
)

/**
 * 员工-账号关联仓储（平台表 `p_employee_account_link`，**不需要**租户上下文）。
 *
 * 按账号跨租户查询是本仓储存在的理由（见 `EmployeeAccountLink` 的 KDoc）：
 * 登录时还没有租户上下文，而"这个账号能进哪些租户"必须能一次问清。
 */
interface EmployeeAccountLinkRepository {

    /** 某账号的**全部有效**关联（跨租户；登录后列工作空间用）。 */
    fun findActiveByAccount(accountId: Long): List<EmployeeAccountLink>

    /** 某账号在某租户下的有效关联；没有返回 null（逐请求校验用）。 */
    fun findActiveByAccountAndTenant(accountId: Long, tenantId: Long): EmployeeAccountLink?

    /** 某员工的有效关联；没有返回 null。 */
    fun findActiveByEmployee(tenantId: Long, employeeId: Long): EmployeeAccountLink?

    /**
     * **批量**取多个员工的有效关联（一次查询）。
     *
     * ## 为什么必须批量（2026-10-04，审计结论 #1a）
     *
     * 员工列表要为**整页**员工下发 `accountId`，而 [findActiveByEmployee] 是点查：
     * 逐员工调用就是每行一条 SQL；且查询服务没有事务、`open-in-view=false`
     * （`app/kmp3-app/src/main/resources/application.properties`），每次调用各起一个
     * `EntityManager`，一级缓存**不跨调用复用** ⇒ 每次都是真打库。
     *
     * `tenantIds` 与 `employeeIds` 都是集合：列表取数本就按租户分表，正常的列表请求只涉及一个租户，
     * 但"按租户各查一次"会让次数随租户数增长——把租户也放进 `in` 条件，查询次数才**恒为 1**
     * （`(tenant_id, employee_id, active_flag)` 正是 `uk_p_employee_account_link_employee`，
     * 这个复合条件是索引可用的形状）。
     *
     * 语义与逐员工调用**逐字一致**：只返回 `status = ACTIVE` 的行；同一 `(租户, 员工)` 至多一条
     * （唯一索引兜底，见 `EmployeeAccountLinkEntity` 的 KDoc）；查不到的员工不出现在结果里
     * （调用方按 id 取值，取不到就是 `null`）。任一集合为空 ⇒ 返回空清单，不发查询。
     */
    fun findActiveByEmployees(
        tenantIds: Collection<Long>,
        employeeIds: Collection<Long>,
    ): List<EmployeeAccountLink>

    /** 某账号在某租户下的**全部**关联（含历史注销行，审计/排障用）。 */
    fun findAllByAccountAndTenant(accountId: Long, tenantId: Long): List<EmployeeAccountLink>

    /** 保存（新增或更新）。 */
    fun save(link: EmployeeAccountLink)
}

/**
 * 员工编号发放端口（`p_seq_counter` 行锁，序号在租户内自增）。
 *
 * ## 为什么与调用方**共用事务**（对比 `TenantIdSequencePort` 的独立事务）
 *
 * 租户编号必须独立事务：它要在租户行插入**之前**拿到号，且不能随业务事务回滚
 * （回滚会留下无法回收的空洞，但那是可接受的：租户编号允许跳号）。
 *
 * 员工编号恰恰相反：序号与员工行必须**同生共死**。若序号单独提交而员工行回滚，
 * 下一次建档会拿到下一个号——库里出现"从来没有过的员工占了一个号"，
 * 而任何按序号回放/对账的工具都会把它当成数据缺失。共用事务后，回滚会把序号一起回退，
 * 于是"序号连续"这条不变量在正常路径上成立（并发下仍可能跳号，见实现 KDoc）。
 */
interface EmployeeNumberSequencePort {

    /**
     * 发放下一个员工序号（从 1 起）。
     *
     * 只发序号不发完整 id：id 的拼装规则属于领域（[com.kmpc.staffing.domain.employee.EmployeeNumbering]），
     * 端口只负责"原子地给出下一个号"。
     */
    fun nextEmployeeSequence(tenantId: Long): Int
}
