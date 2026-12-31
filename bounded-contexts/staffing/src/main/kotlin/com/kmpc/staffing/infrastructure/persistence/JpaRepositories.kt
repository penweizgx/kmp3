package com.kmpc.staffing.infrastructure.persistence

import com.kmpc.contracts.vo.TeachingType
import com.kmpc.staffing.application.AccountAlreadyLinkedException
import com.kmpc.staffing.application.EmployeeAlreadyLinkedException
import com.kmpc.staffing.application.EmployeePhoneTakenException
import com.kmpc.staffing.domain.employee.Employee
import com.kmpc.staffing.domain.employee.EmployeeListFilter
import com.kmpc.staffing.domain.employee.EmployeeListKeyword
import com.kmpc.staffing.domain.employee.EmployeeNumbering
import com.kmpc.staffing.domain.employee.EmployeeSortField
import com.kmpc.staffing.domain.employee.EmployeeSortKey
import com.kmpc.staffing.domain.link.EmployeeAccountLink
import com.kmpc.staffing.domain.link.LinkStatus
import com.kmpc.staffing.domain.port.EmployeeAccountLinkRepository
import com.kmpc.staffing.domain.port.EmployeeRepository
import com.kmpc.staffing.domain.port.OpenTeachingRow
import jakarta.persistence.EntityManager
import jakarta.persistence.PersistenceException
import jakarta.persistence.Query
import jakarta.persistence.Tuple
import java.sql.SQLException
import java.time.LocalDate

/** `p_employee_account_link` 的两个唯一索引名（DDL 与断言都引用它，避免字面量漂移）。 */
internal const val UK_P_EMPLOYEE_ACCOUNT_LINK_ACCOUNT = "uk_p_employee_account_link_account"
internal const val UK_P_EMPLOYEE_ACCOUNT_LINK_EMPLOYEE = "uk_p_employee_account_link_employee"

/** `t_employee` 的租户内手机号唯一索引名（DDL 与断言都引用它，避免字面量漂移）。 */
internal const val UK_T_EMPLOYEE_PHONE = "uk_t_employee_phone"

/**
 * `LIKE` 的转义符：**唯一**定义在 [EmployeeListKeyword.LIKE_ESCAPE]。
 *
 * 这里只是给 `where` 里的 `escape '<c>'` 取个别名，**不复制字面量**——
 * 转义符与"模式串怎么转义"必须是同一个约定，否则会出现"按 `!` 转义、却按别的字符 ESCAPE"
 * 这种**只会静默多/少匹配**的错误。
 */
internal const val LIKE_ESCAPE_CHAR: Char = EmployeeListKeyword.LIKE_ESCAPE

/**
 * 员工仓储的 JPA 适配器（`t_employee`，租户表：**必须**在租户上下文内调用）。
 *
 * ## `save` 为什么自己 `flush`
 *
 * 见 `EmployeeRepository.save` 的端口契约：冲突必须在调用点暴露，才能转成领域异常；
 * 拖到事务提交时抛出的话，异常会越过处理器边界，调用方只能看到裸的约束异常。
 *
 * ## 手机号唯一冲突也要翻译
 *
 * `uk_t_employee_phone` 是"租户内手机号唯一"的**并发兜底**：两个请求可以同时通过
 * 应用层预检查。与 `p_employee_account_link` 的两个唯一索引同一手法——
 * 不翻译的话调用方会看到 500 + 裸的约束异常，而它与预检查本该是**同一语义**。
 */
class JpaEmployeeRepository(
    private val entityManager: EntityManager,
) : EmployeeRepository {

    override fun findById(employeeId: Long): Employee? =
        entityManager.find(EmployeeEntity::class.java, employeeId)?.toDomain()

    /**
     * 按手机号查员工（租户内唯一）。
     *
     * `setMaxResults(1)` 是防御性的：唯一索引保证至多一条**有效**行，
     * 但索引被绕过（人工改库）时这里返回多条会让 `singleResult` 抛异常，
     * 而调用方要的是"有没有被占"，取第一条即可。
     */
    override fun findByPhone(phone: String): Employee? =
        entityManager
            .createQuery("select e from EmployeeEntity e where e.phone = :phone", EmployeeEntity::class.java)
            .setParameter("phone", phone)
            .setMaxResults(1)
            .resultList
            .firstOrNull()
            ?.toDomain()

    /**
     * 满足筛选条件的员工数（分页的 `total`；恒 1 条 SQL、不触发任何 EAGER 集合）。
     *
     * 与 [findPageByFilter] **共用** [whereOf] 生成的 where 与参数绑定——
     * 两条查询的条件漂移在结构上不可能发生（端口 KDoc 里写了"为什么这是硬要求"）。
     */
    override fun countByFilter(filter: EmployeeListFilter): Long {
        val where = whereOf(filter)
        return entityManager
            .createQuery("select count(e) from EmployeeEntity e${where.jpql}", Long::class.java)
            .apply(where.bind)
            .singleResult
    }

    /**
     * 按筛选条件与白名单排序两段式分页：先标量投影取本页 id，再 `where e.id in (:ids)` 批量取聚合，
     * 避免 Hibernate `@Fetch(SUBSELECT)` 忽略外层 `limit` 拉取全租户集合行。详见 `docs/backend/design-notes/staffing.md`。
     */
    override fun findPageByFilter(
        filter: EmployeeListFilter,
        sort: List<EmployeeSortKey>,
        offset: Int,
        limit: Int,
    ): List<Employee> {
        val where = whereOf(filter)
        // ① 分页只取 id：标量投影不加载聚合，因此**不触发**三个 EAGER 集合表
        val pageIds = entityManager
            .createQuery(
                "select e.id from EmployeeEntity e${where.jpql} order by ${orderClause(sort)}",
                Long::class.java,
            )
            .apply(where.bind)
            .setMaxResults(limit)
            .setFirstResult(offset)
            .resultList
        if (pageIds.isEmpty()) return emptyList()

        // ② 按 id 批量取聚合：集合子查询的宿主范围被这一步限制在本页（见方法 KDoc）
        val rows = entityManager
            .createQuery("select e from EmployeeEntity e where e.id in :ids", EmployeeEntity::class.java)
            .setParameter("ids", pageIds)
            .resultList
            .associateBy { it.id }

        // `in` 查询**不保证顺序** ⇒ 必须按第 ① 步的顺序重建（分页的顺序就是契约的一部分）
        return pageIds.mapNotNull { rows[it]?.toDomain() }
    }

    /**
     * 筛选条件 → where 子句 + 参数绑定（**唯一**一处生成它们的地方）。
     *
     * 条件与参数在同一段代码里成对产生，因此"加了条件忘了绑参数"（跑起来是
     * `Named parameter not bound`）与"绑了参数忘了加条件"（静默多返回行）都不可能发生。
     *
     * ## 关键字那一段的两个要点
     *
     * 1. **整体加括号**：三个字段之间是 `OR`，而外层条件是 `AND` 连接的。不加括号时
     *    `a = ? and (name like ? or phone like ?)` 会被写成
     *    `a = ? and name like ? or phone like ?` ⇒ **筛选被 `or` 旁路**（"只要手机号像就返回，
     *    哪怕单位不对"）——这类错误不会报错，只会多返回行。
     * 2. **转义符写在 `escape` 子句里**，模式串由 [EmployeeListKeyword] 预先转义好：
     *    转义只可能有一份实现（`escape '!'` 的真库实测见 `EmployeeListKeyword` 的类 KDoc）。
     *    手机号那一段在关键字"归一化后为空"时**整条不发**（`like '%%'` 会匹配一切）。
     */
    private fun whereOf(filter: EmployeeListFilter): Where {
        val conditions = mutableListOf<String>()
        val parameters = mutableMapOf<String, Any>()
        filter.unitId?.let {
            conditions += "e.unitId = :unitId"
            parameters["unitId"] = it
        }
        filter.status?.let {
            conditions += "e.status = :status"
            parameters["status"] = it.name
        }
        filter.keyword?.let { keyword ->
            val matched = mutableListOf<String>()
            // 姓名与工号共用同一个模式：两者都是"关键字子串出现即可"（工号按 12 位编号的字符串形态匹配）
            matched += "e.name like :keywordLike escape '$LIKE_ESCAPE_CHAR'"
            parameters["keywordLike"] = keyword.likePattern
            keyword.phoneLikePattern?.let { phonePattern ->
                matched += "e.phone like :keywordPhoneLike escape '$LIKE_ESCAPE_CHAR'"
                parameters["keywordPhoneLike"] = phonePattern
            }
            // 工号：id 是 BIGINT，`cast(… as string)` 之后按子串匹配（保住前端旧实现"工号子串"的能力）
            matched += "cast(e.id as string) like :keywordLike escape '$LIKE_ESCAPE_CHAR'"
            conditions += "(${matched.joinToString(" or ")})"
        }
        if (filter.activeTeacherOnly) {
            // 与 findByOpenTeaching / findOpenTeachingRows 同一口径：存在开放任教段（end_date IS NULL）；
            // 用 exists 子查询避免多段任教产生重复行，软删宿主由实体基类 @SQLRestriction("opt_deleted = 0") 自动过滤，
            // 注销时已级联截断/移除全部开放段。
            conditions += "exists (select 1 from EmployeeEntity e2 join e2.teachings t " +
                "where e2 = e and t.endDate is null)"
        }
        return Where(
            jpql = if (conditions.isEmpty()) "" else " where ${conditions.joinToString(" and ")}",
            bind = { parameters.forEach { (name, value) -> setParameter(name, value) } },
        )
    }

    /**
     * 排序键（枚举）→ `order by` 子句。
     *
     * 列名用 `when` **穷举**给出：白名单字段新增时编译器会在这里报漏分支，
     * 而调用方字符串在整个链路上没有任何入口能变成 JPQL。
     *
     * ## 并列兜底：追加 `e.id asc`
     *
     * `status` 只有两个取值、`name`/`unitId` 都可能重复——排序键并列时 MySQL 的返回顺序
     * **不保证稳定**，而分页是按"第几行到第几行"切的 ⇒ 同一份数据翻两页可能重复或漏行
     * （典型的静默错误）。因此只要显式排序键里没有 `id`，就在末尾追加 `e.id asc` 把顺序**定死**。
     * 缺省排序（`id asc`）天然不需要兜底。
     */
    private fun orderClause(sort: List<EmployeeSortKey>): String {
        val keys = sort.ifEmpty { listOf(EmployeeSortKey(EmployeeSortField.ID)) }
        val clause = keys.joinToString(", ") { "${columnOf(it.field)} ${if (it.descending) "DESC" else "ASC"}" }
        return if (keys.any { it.field == EmployeeSortField.ID }) clause else "$clause, ${columnOf(EmployeeSortField.ID)} ASC"
    }

    /** 白名单字段 → JPQL 列（穷举；**不要**改成按名字查表，那会把字符串拼回 SQL）。 */
    private fun columnOf(field: EmployeeSortField): String = when (field) {
        EmployeeSortField.ID -> "e.id"
        EmployeeSortField.NAME -> "e.name"
        EmployeeSortField.UNIT_ID -> "e.unitId"
        EmployeeSortField.STATUS -> "e.status"
        EmployeeSortField.ONBOARDED_AT -> "e.onboardedAt"
        EmployeeSortField.RESIGNED_AT -> "e.resignedAt"
    }

    /** 一段 where 子句与它的参数绑定（[whereOf] 的产物；只在本类内使用）。 */
    private class Where(val jpql: String, val bind: Query.() -> Unit)

    /**
     * 当前在该班有**开放任教段**的员工。
     *
     * 用 `exists` 子查询而不是 join 集合：join 会产生重复行（一个员工在该班可能有
     * 多个类型的开放段），`distinct` 又要额外排序；`exists` 的语义就是"这个班有没有他"，
     * 与调用方（差量计算）问的问题一致。
     */
    override fun findByOpenTeaching(clazzId: Long): List<Employee> =
        entityManager
            .createQuery(
                "select e from EmployeeEntity e where exists (" +
                    "select 1 from EmployeeEntity e2 join e2.teachings t " +
                    "where e2 = e and t.clazzId = :clazzId and t.endDate is null) " +
                    "order by e.id",
                EmployeeEntity::class.java,
            )
            .setParameter("clazzId", clazzId)
            .resultList
            .map { it.toDomain() }

    /**
     * 某班当前**开放任教段**的元组投影（`UC-Q5` / F4-A 班级任教名单）。
     *
     * ## 为什么必须走元组投影而不是 `findByOpenTeaching`
     *
     * 那个方法返回**聚合**：`t_employee` 的三个集合（部门 / 任教 / 角色）都是
     * `EAGER + @Fetch(SUBSELECT)`，取 1 个员工的聚合就会连带 3 条集合子查询，
     * 而本读侧要的只有四个标量列（谁、什么类型、从何时起、叫什么）。
     * 元组投影**不触发任何集合加载**，一次调用恒 1 条 SQL。
     *
     * ## 形态承接已退役的 `StaffingTeachingReadAdapter`
     *
     * 2026-10-05 删除那个孤儿端口时，保住的就是这句查询：
     * `tuple 投影 + t.clazzId in :clazzIds + t.endDate is null + order by e.id`。
     * 本方法是它的**单班形态**（`t.clazzId = :clazzId`——端点只有一个班级参数，
     * 等值条件与 `in` 单元素对本索引等价）并且多取一列 `e.name`（端点下发 `employeeName`）。
     * **过滤条件逐条相同**：同一个 join（`e.teachings t`）、同一个 `endDate is null`、同一个 `order by e.id`。
     *
     * `order by e.id` 只保证**裸行可复现**；响应顺序由应用层按 §4.5 的类型序决定
     * （在 JPQL 里写类型序要 CASE，且那样无法被纯逻辑用例钉住）。
     *
     * `@ElementCollection` 的宿主行会先被 `opt_deleted = 0` 过滤（实体基类 `@SQLRestriction`），
     * 因此**软删员工的开放段不会出现在名单里**（他连人都查不到了）。
     */
    override fun findOpenTeachingRows(clazzId: Long): List<OpenTeachingRow> =
        entityManager
            .createQuery(
                "select t.teachingType, t.fromDate, e.id, e.name " +
                    "from EmployeeEntity e join e.teachings t " +
                    "where t.clazzId = :clazzId and t.endDate is null " +
                    "order by e.id",
                Tuple::class.java,
            )
            .setParameter("clazzId", clazzId)
            .resultList
            .map { tuple ->
                OpenTeachingRow(
                    employeeId = tuple.get(2) as Long,
                    employeeName = tuple.get(3) as String,
                    type = TeachingType.valueOf(tuple.get(0) as String),
                    fromDate = tuple.get(1) as LocalDate,
                )
            }

    /**
     * 按角色 code 统计在职员工。
     *
     * 用 `member of` 而不是 join 集合表：角色集合取 `EAGER` 且是个位数，
     * `member of` 生成的 SQL 语义最直白（`where ? in (select role_code ...)`）。
     * 计数排除 `RESIGNED`：离职员工的角色只是历史事实，不该继续"生效"
     * （否则角色永远退役不了，因为总有一个离职的人还持有它）。
     */
    override fun countActiveByRoleCodes(roleCodes: Collection<String>): Long {
        if (roleCodes.isEmpty()) return 0
        return entityManager
            .createQuery(
                "select count(distinct e) from EmployeeEntity e join e.roleCodes r " +
                    "where e.status = :status and r in :codes",
                Long::class.java,
            )
            .setParameter("status", EmployeeEntity.ACTIVE)
            .setParameter("codes", roleCodes.toList())
            .singleResult
    }

    override fun countActiveByRoleCode(roleCode: String): Long =
        entityManager
            .createQuery(
                "select count(e) from EmployeeEntity e where e.status = :status and :code member of e.roleCodes",
                Long::class.java,
            )
            .setParameter("status", EmployeeEntity.ACTIVE)
            .setParameter("code", roleCode)
            .singleResult

    /**
     * 本租户已发放过的最大员工序号（**含墓碑**，无员工时 0）。
     *
     * ## 为什么用原生 SQL（这是本方法存在的全部理由）
     *
     * 实体基类带 `@SQLRestriction("opt_deleted = 0")`，**JPQL 看不到软删行**——
     * 而墓碑的物理主键行还在 `t_employee` 里，复用它的 id 会让新版档的 INSERT 撞主键。
     * 因此这里数裸表 `t_employee`（含 `opt_deleted != 0` 的行）。
     *
     * 裸表名**不是**绕过租户隔离：`DruidTenantStatementInspector` 拦截的是 Hibernate 最终执行的 SQL，
     * 原生 SQL 同样被改写成 `t_employee_<tenantId>`（既有先例见 org-structure 的
     * `ClazzRuleQueryServices.referencedByClazzCount`，那里的 KDoc 记了同一条依据）。
     * 漏改写会被测试基座的"模版表必须始终为空"断言当场抓住（ADR-0004）。
     *
     * ## 为什么是 `max(id)` 而不是 `max(序号列)`
     *
     * 员工 id = `租户 id(7) + 序号(5)`，同一个租户分表里前缀相同 ⇒ **按 id 排序等价于按序号排序**
     * （没有序号列可查，编号就是主键）。转成序号用领域里的 [EmployeeNumbering.employeeSequenceOf]，
     * 于是"什么形状算员工 id"这条口径只有一处定义。
     *
     * 手工往表里塞进一个**形状不合法**的主键（例如雪花 id）时 `employeeSequenceOf` 会抛异常：
     * 这是**刻意**的响亮失败——那种行意味着库已经被绕过应用写入，此时继续发号只会雪上加霜。
     */
    override fun maxIssuedEmployeeSequence(): Int {
        val maxId = entityManager
            .createNativeQuery("select coalesce(max(id), 0) from t_employee")
            .singleResult as Number
        val value = maxId.toLong()
        return if (value == 0L) 0 else EmployeeNumbering.employeeSequenceOf(value)
    }

    override fun save(employee: Employee) {
        try {
            val managed = entityManager.find(EmployeeEntity::class.java, employee.id)
            if (managed == null) {
                val created = EmployeeEntity()
                created.bind(employee)
                entityManager.persist(created)
                entityManager.flush()
                markPersisted(employee, created.optVersion.toLong())
            } else {
                managed.bind(employee)
                entityManager.flush()
                markPersisted(employee, managed.optVersion.toLong())
            }
        } catch (exception: PersistenceException) {
            throw translateUniqueViolation(employee, exception)
        }
    }

    /**
     * 把唯一索引冲突翻译成领域异常。
     *
     * 与 `JpaEmployeeAccountLinkRepository` 同一手法（按**错误码 + 索引名**双重判定）：
     * 只按错误码会把"别的完整性异常"也当成手机号重复，排查时会被带偏。
     */
    private fun translateUniqueViolation(employee: Employee, exception: PersistenceException): Throwable =
        when {
            UniqueIndexViolations.matches(exception, UK_T_EMPLOYEE_PHONE) ->
                EmployeePhoneTakenException(employee.phone, employee.id)

            else -> exception
        }

    private fun markPersisted(employee: Employee, version: Long) {
        if (version > employee.version) employee.markPersisted(version)
    }
}

/**
 * 关联仓储的 JPA 适配器（`p_employee_account_link`，平台表：**不需要**租户上下文）。
 *
 * ## 唯一索引冲突必须翻译成领域异常
 *
 * 唯一索引是"同租户同账号/同员工只有一条有效关联"的**并发兜底**：两个请求可能同时
 * 通过应用层预检查。若不翻译，调用方会看到 500 + 裸的约束异常；
 * 翻译之后它与预检查**同一语义**（409 + 可读原因），调用方不必区分"是预检查拦的还是索引拦的"。
 */
class JpaEmployeeAccountLinkRepository(
    private val entityManager: EntityManager,
) : EmployeeAccountLinkRepository {

    override fun findActiveByAccount(accountId: Long): List<EmployeeAccountLink> =
        entityManager
            .createQuery(
                "select l from EmployeeAccountLinkEntity l " +
                    "where l.accountId = :accountId and l.status = :status order by l.tenantId",
                EmployeeAccountLinkEntity::class.java,
            )
            .setParameter("accountId", accountId)
            .setParameter("status", LinkStatus.ACTIVE.name)
            .resultList
            .map { it.toDomain() }

    override fun findActiveByAccountAndTenant(accountId: Long, tenantId: Long): EmployeeAccountLink? =
        entityManager
            .createQuery(
                "select l from EmployeeAccountLinkEntity l " +
                    "where l.accountId = :accountId and l.tenantId = :tenantId and l.status = :status",
                EmployeeAccountLinkEntity::class.java,
            )
            .setParameter("accountId", accountId)
            .setParameter("tenantId", tenantId)
            .setParameter("status", LinkStatus.ACTIVE.name)
            .setMaxResults(1)
            .resultList
            .firstOrNull()
            ?.toDomain()

    override fun findActiveByEmployee(tenantId: Long, employeeId: Long): EmployeeAccountLink? =
        entityManager
            .createQuery(
                "select l from EmployeeAccountLinkEntity l " +
                    "where l.employeeId = :employeeId and l.tenantId = :tenantId and l.status = :status",
                EmployeeAccountLinkEntity::class.java,
            )
            .setParameter("employeeId", employeeId)
            .setParameter("tenantId", tenantId)
            .setParameter("status", LinkStatus.ACTIVE.name)
            .setMaxResults(1)
            .resultList
            .firstOrNull()
            ?.toDomain()

    /**
     * 批量取多个员工的有效关联（**一条 SQL**，员工列表装配用）。
     *
     * `in` 两个集合而不是"逐员工一次点查"：查询次数必须与列表行数无关
     * （审计结论 #1a；依据与量级写在端口 `findActiveByEmployees` 的 KDoc 里）。
     *
     * 空集合**直接返回空清单**：`in ()` 在 JPQL/MySQL 上不是合法谓词，
     * 而且"没有任何 id 要查"本来就该是 0 次数据库往返（与 `ClazzQueryPort.clazzBriefs`
     * 的"空清单不发查询"同一纪律）。
     */
    override fun findActiveByEmployees(
        tenantIds: Collection<Long>,
        employeeIds: Collection<Long>,
    ): List<EmployeeAccountLink> {
        if (tenantIds.isEmpty() || employeeIds.isEmpty()) return emptyList()
        return entityManager
            .createQuery(
                "select l from EmployeeAccountLinkEntity l " +
                    "where l.employeeId in :employeeIds and l.tenantId in :tenantIds and l.status = :status",
                EmployeeAccountLinkEntity::class.java,
            )
            .setParameter("employeeIds", employeeIds.toList())
            .setParameter("tenantIds", tenantIds.toList())
            .setParameter("status", LinkStatus.ACTIVE.name)
            .resultList
            .map { it.toDomain() }
    }

    override fun findAllByAccountAndTenant(accountId: Long, tenantId: Long): List<EmployeeAccountLink> =
        entityManager
            .createQuery(
                "select l from EmployeeAccountLinkEntity l " +
                    "where l.accountId = :accountId and l.tenantId = :tenantId order by l.linkedAt",
                EmployeeAccountLinkEntity::class.java,
            )
            .setParameter("accountId", accountId)
            .setParameter("tenantId", tenantId)
            .resultList
            .map { it.toDomain() }

    override fun save(link: EmployeeAccountLink) {
        try {
            val managed = entityManager.find(EmployeeAccountLinkEntity::class.java, link.id)
            if (managed == null) {
                val created = EmployeeAccountLinkEntity()
                created.bind(link)
                entityManager.persist(created)
                entityManager.flush()
                markPersisted(link, created.optVersion.toLong())
            } else {
                managed.bind(link)
                entityManager.flush()
                markPersisted(link, managed.optVersion.toLong())
            }
        } catch (exception: PersistenceException) {
            throw translateUniqueViolation(link, exception)
        }
    }

    private fun translateUniqueViolation(link: EmployeeAccountLink, exception: PersistenceException): Throwable =
        when {
            UniqueIndexViolations.matches(exception, UK_P_EMPLOYEE_ACCOUNT_LINK_ACCOUNT) ->
                AccountAlreadyLinkedException(
                    accountId = link.accountId,
                    tenantId = link.tenantId,
                    existingEmployeeId = null,
                )

            UniqueIndexViolations.matches(exception, UK_P_EMPLOYEE_ACCOUNT_LINK_EMPLOYEE) ->
                EmployeeAlreadyLinkedException(employeeId = link.employeeId, existingAccountId = null)

            else -> exception
        }

    private fun markPersisted(link: EmployeeAccountLink, version: Long) {
        if (version > link.version) link.markPersisted(version)
    }
}

/**
 * 唯一索引冲突识别（与 identity-access 的同类工具同一判据）。
 *
 * 按**错误码 + 索引名**双重判定：只按错误码会把"别的完整性异常"也当成重复关联，
 * 排查时会被带偏。异常链要逐层下钻——Hibernate 会把
 * `SQLIntegrityConstraintViolationException` 包在 `ConstraintViolationException` /
 * `PersistenceException` 里，表层异常看不出原因。
 */
internal object UniqueIndexViolations {

    private const val MYSQL_DUPLICATE_ENTRY = 1062
    private const val SQLSTATE_INTEGRITY_VIOLATION = "23000"

    fun matches(throwable: Throwable, indexName: String): Boolean {
        var cause: Throwable? = throwable
        while (cause != null) {
            if (cause is SQLException) {
                val duplicate = cause.errorCode == MYSQL_DUPLICATE_ENTRY ||
                    cause.sqlState == SQLSTATE_INTEGRITY_VIOLATION
                if (duplicate && cause.message?.contains(indexName) == true) return true
            }
            cause = cause.cause
        }
        return false
    }
}
