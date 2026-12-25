package com.kmpc.enrollment.infrastructure.persistence

import com.kmpc.contracts.security.CampusContext
import org.springframework.security.access.AccessDeniedException
import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.enrollment.application.command.EnrollmentCommandMeta
import com.kmpc.enrollment.application.command.EnrollmentCommandReservation
import com.kmpc.enrollment.application.command.EnrollmentCommandResult
import com.kmpc.enrollment.application.command.EnrollmentCommandIdempotencyStore
import com.kmpc.enrollment.application.command.RegisteredGuardianContact
import com.kmpc.enrollment.domain.port.StudentRepository
import com.kmpc.enrollment.domain.student.Student
import com.kmpc.enrollment.domain.student.StudentListFilter
import com.kmpc.enrollment.domain.student.StudentListKeyword
import com.kmpc.enrollment.domain.student.StudentNumbering
import com.kmpc.enrollment.domain.student.StudentSortField
import com.kmpc.enrollment.domain.student.StudentSortKey
import com.kmpc.enrollment.domain.student.StudentStatus
import com.kmpc.platform.domain.BaseAggregateRoot
import jakarta.persistence.EntityManager
import jakarta.persistence.LockModeType
import jakarta.persistence.Query
import java.sql.SQLIntegrityConstraintViolationException
import java.time.LocalDate
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.stereotype.Repository

/**
 * `LIKE` 的转义符：**唯一**定义在 [StudentListKeyword.LIKE_ESCAPE]。
 *
 * 这里只是给 `where` 里的 `escape '<c>'` 取个别名，**不复制字面量**——"按 `!` 转义、
 * 却按别的字符 ESCAPE"是一类**只静默多/少匹配**的错误（`org` 与 `staffing` 同一约定）。
 */
internal const val LIKE_ESCAPE_CHAR: Char = StudentListKeyword.LIKE_ESCAPE

/**
 * 学籍仓储的 JPA 适配器（`t_student`，租户表：**必须**在租户上下文内调用）。
 *
 * ## 为什么 `save` 里要 `flush`
 *
 * `flush` 把"这次命令写了什么"立即交给数据库，于是乐观锁版本（`opt_version`）与
 * `Student` 聚合的版本能在**同一个事务内**对齐——回执里的 `version` 是这次命令的结果，
 * 不是"下次读出来再说"。版本对不齐的后果是**重放（同 `commandId`）与首次回执不同**，
 * 而回执正是幂等语义要复用的东西。
 *
 * ## 为什么**不**翻译约束异常（与 staffing 的 `save` 不同）
 *
 * `t_student` 上没有任何唯一键：Q3 裁决明确"不引入生成列唯一键"来挡主班时段重叠
 * （MySQL 无区间排他约束，生成列抓不到真实重叠），因此这里没有"预检查通过、并发下
 * 仍撞唯一键"的场景需要翻译。"同一学生同一 PRIMARY 不重叠"由写侧校验 + 归属行加锁
 * 串行化保证（S2 交付），并由真库并发用例钉住。
 */
open class JpaStudentRepository(
    private val entityManager: EntityManager,
) : StudentRepository {

    private fun StudentEntity.inCurrentCampus() = CampusContext.currentId()?.let { it == campusId } ?: true

    override fun findById(studentId: Long): Student? =
        entityManager.find(StudentEntity::class.java, studentId)?.takeIf { it.inCurrentCampus() }?.toStudent()

    /**
     * 加锁读学籍行（`select … for update`）。
     *
     * ## 这是"同一学生的归属写入"的互斥点
     *
     * 不变量 ②（同一学生同一 `PRIMARY` 时段不得重叠）没有数据库约束可用（MySQL 无区间
     * 排他约束，Q3 裁决不引入生成列唯一键），只能靠写侧串行化。锁归属行不行——
     * 第一条归属时归属表里没有行可锁，空结果集的 `for update` 依赖间隙锁，语义脆。
     * 学籍行恒在且恒唯一，于是选它。
     *
     * ## 为什么必须是当前读
     *
     * 命令的第一步（幂等预留）已经用普通读建立了 `REPEATABLE READ` 的读视图；
     * 本方法是当前读，且其后的
     * [com.kmpc.enrollment.domain.port.ClazzMembershipRepository.findOverlappingForUpdate]
     * 也是当前读 ⇒ 后到的请求能看到先到者刚提交的归属行。若这里改成普通读，
     * 两个并发入班请求会双双看不到对方而一起写进主班。
     *
     * 行不存在（`null`）时**不加锁**（也没有东西可锁），由调用方按"学生不存在"处理。
     */
    override fun lockForUpdate(studentId: Long): Student? {
        val row = entityManager.find(StudentEntity::class.java, studentId, LockModeType.PESSIMISTIC_WRITE) ?: return null
        entityManager.refresh(row, LockModeType.PESSIMISTIC_WRITE)
        if (!row.inCurrentCampus()) throw AccessDeniedException("学生不属于当前校区")
        return row.toStudent()
    }

    /**
     * "可能是在同一个孩子"的候选：`(姓名, 出生日期)` 相同且**已离校**的既有学籍。
     *
     * 只看 `LEFT`：正在读的学生之间同名同生日完全正常，把他们翻出来只会制造噪音；
     * 已离校同名同生日才是"新建档会不会是在给同一个孩子重复建档"的真实疑点。
     * `limit` 由调用方给（当前恒 1）：提示只需要一个例子，多取无益。
     */
    override fun findLeftCopies(name: String, birthDate: LocalDate, limit: Int): List<Student> =
        entityManager
            .createQuery(
                "select s from StudentEntity s" +
                    " where s.name = :name and s.birthDate = :birthDate and s.status = :status" +
                    " and (:campus is null or s.campusId = :campus) order by s.id asc",
                StudentEntity::class.java,
            )
            .setParameter("campus", CampusContext.currentId())
            .setParameter("name", name)
            .setParameter("birthDate", birthDate)
            .setParameter("status", StudentStatus.LEFT)
            .setMaxResults(limit)
            .resultList
            .map { it.toStudent() }

    /**
     * 满足筛选条件的学生数（分页的 `total`）。
     *
     * 与 [findPageByFilter] **共用** [whereOf] 生成的 where 与参数绑定 ⇒
     * "count 与列表用了不同条件"（分页器与内容对不上）在结构上不可能发生。
     */
    override fun countByFilter(filter: StudentListFilter, asOfDate: LocalDate?): Long {
        val where = whereOf(filter, asOfDate = asOfDate)
        return entityManager
            .createQuery("select count(s) from StudentEntity s${where.jpql}", Long::class.java)
            .apply(where.bind)
            .singleResult
    }

    /**
     * 满足筛选条件的学生，按白名单排序取一页。
     *
     * 一条查询直接取聚合即可（本上下文没有 `@ElementCollection`，不存在 staffing 那种
     * "集合子查询不带 limit"的行数问题）：`select s … order by … limit ? offset ?`。
     */
    override fun findPageByFilter(
        filter: StudentListFilter,
        sorts: List<StudentSortKey>,
        offset: Int,
        size: Int,
        asOfDate: LocalDate?,
    ): List<Student> {
        val where = whereOf(filter, asOfDate = asOfDate)
        return entityManager
            .createQuery(
                "select s from StudentEntity s${where.jpql} order by ${orderClause(sorts)}",
                StudentEntity::class.java,
            )
            .apply(where.bind)
            .setMaxResults(size)
            .setFirstResult(offset)
            .resultList
            .map { it.toStudent() }
    }

    override fun findIdsAfter(filter: StudentListFilter, afterId: Long, size: Int): List<Long> {
        val where = whereOf(filter, afterId)
        return entityManager
            .createQuery("select s.id from StudentEntity s${where.jpql} order by s.id asc", Long::class.javaObjectType)
            .apply(where.bind)
            .setMaxResults(size)
            .resultList
    }

    /**
     * 本租户已发出的最大学生序号（`0` = 一条都没有）。
     *
     * 发号器用它算"兜底水位"：备份恢复、手工造数或计数器行被清掉之后，
     * 计数器可能落后于实际数据，此时必须从**库里的最大 id** 接着发，
     * 否则会重复发号并**静默覆盖**已有学生（见 `MySqlStudentNumberSequence`）。
     *
     * 原生 SQL 是必要的：这里只要一个标量（走实体查询会把整行读出来）；表名是逻辑名，
     * 由平台的租户 SQL 改写器加上分表后缀。
     */
    override fun maxIssuedStudentSequence(): Int {
        val maxId = entityManager
            .createNativeQuery("select coalesce(max(id), 0) from t_student")
            .singleResult as Number
        val value = maxId.toLong()
        return if (value == 0L) 0 else StudentNumbering.studentSequenceOf(value)
    }

    /**
     * 批量取学籍（名册补齐 `studentName` 用）。
     *
     * 一次 `in` 查询而不是逐行 `find`：名册的明细行数受班级容量约束，但仍可能几十行，
     * 逐行取会让"打开一个班的名册"变成几十次往返。不存在的 id 自然不出现。
     *
     * 传入空集合时直接返回空列表：`in ()` 不是合法 JPQL，而调用方（空名册）本来也不需要查询。
     */
    override fun findByIds(studentIds: Collection<Long>): List<Student> {
        val ids = studentIds.toSet()
        if (ids.isEmpty()) return emptyList()
        return entityManager
            .createQuery("select s from StudentEntity s where s.id in :ids", StudentEntity::class.java)
            .setParameter("ids", ids)
            .resultList
            .filter { it.inCurrentCampus() }
            .map { it.toStudent() }
    }

    override fun save(student: Student) {
        val managed = entityManager.find(StudentEntity::class.java, student.studentId)
        if (managed == null) {
            val created = StudentEntity()
            created.create(student)
            entityManager.persist(created)
            entityManager.flush()
            student.markPersistedIfNewer(created.optVersion.toLong())
        } else {
            if (!managed.inCurrentCampus()) throw AccessDeniedException("学生不属于当前校区")
            managed.refresh(student)
            entityManager.flush()
            student.markPersistedIfNewer(managed.optVersion.toLong())
        }
    }

    /**
     * 筛选条件 → where 子句 + 参数绑定（**唯一**一处生成它们的地方）。
     *
     * 条件与参数在同一段代码里成对产生，"加了条件忘绑参数"（跑起来是 `Named parameter
     * not bound`）与"绑了参数忘加条件"（静默多返回行）都不可能发生。
     *
     * 关键字那一段：模式串已由 [StudentListKeyword] 预先转义好，`escape` 子句里的转义符
     * 取自同一常量 ⇒ 转义只可能有一份实现。
     *
     * `status` 与 `studentId` 都是"有就加、没有就不加"：`status` 为 `null` 表示不限
     * （按学籍号精确查询且未显式传 `status` 时才会出现），此时不加状态条件。
     */
    private fun whereOf(
        filter: StudentListFilter,
        afterId: Long? = null,
        asOfDate: LocalDate? = null,
    ): Where {
        val conditions = mutableListOf<String>()
        val parameters = mutableMapOf<String, Any>()
        CampusContext.currentId()?.let {
            conditions += "s.campusId = :campus"
            parameters["campus"] = it
        }
        afterId?.let {
            conditions += "s.id > :afterId"
            parameters["afterId"] = it
        }
        filter.status?.let { status ->
            conditions += "s.status = :status"
            parameters["status"] = status
        }
        filter.studentId?.let { studentId ->
            conditions += "s.id = :studentId"
            parameters["studentId"] = studentId
        }
        filter.keyword?.let { keyword ->
            conditions += "s.name like :keywordLike escape '$LIKE_ESCAPE_CHAR'"
            parameters["keywordLike"] = keyword.likePattern
        }
        filter.clazzId?.let { clazzId ->
            val effectiveDate = requireNotNull(asOfDate) { "按班级过滤（clazzId=$clazzId）时必须提供 asOfDate" }
            conditions += "exists (select 1 from ClazzMembershipEntity m" +
                " where m.studentId = s.id and m.clazzId = :clazzId and m.optDeleted = 0" +
                " and m.validFrom <= :asOfDate and (m.validTo is null or m.validTo >= :asOfDate))"
            parameters["clazzId"] = clazzId
            parameters["asOfDate"] = effectiveDate
        }
        return Where(
            // `of(...)` 保证 conditions 不会为空（不传 studentId 时 status 缺省 ACTIVE）；
            // 直接构造出"什么都不筛"的过滤器时给空子句，而不是拼出一个非法的 ` where `。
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
     * ## 并列兜底：追加 `s.id asc`
     *
     * `status` 只有两个取值、`name` / `birth_date` 都可能重复——排序键并列时 MySQL 的
     * 返回顺序**不保证稳定**，而分页是按"第几行到第几行"切的 ⇒ 同一份数据翻两页可能
     * 重复或漏行（典型静默错误）。因此只要显式排序键里没有 `id`，就在末尾追加 `s.id asc`。
     */
    private fun orderClause(sorts: List<StudentSortKey>): String {
        val keys = sorts.ifEmpty { listOf(StudentSortKey(StudentSortField.ID)) }
        val clause = keys.joinToString(", ") { "${columnOf(it.field)} ${if (it.descending) "DESC" else "ASC"}" }
        return if (keys.any { it.field == StudentSortField.ID }) clause else "$clause, ${columnOf(StudentSortField.ID)} ASC"
    }

    /** 白名单字段 → JPQL 列（穷举；**不要**改成按名字查表，那会把字符串拼回 SQL）。 */
    private fun columnOf(field: StudentSortField): String = when (field) {
        StudentSortField.ID -> "s.id"
        StudentSortField.NAME -> "s.name"
        StudentSortField.STATUS -> "s.status"
        StudentSortField.BIRTH_DATE -> "s.birthDate"
    }

    /** 一段 where 子句与它的参数绑定（[whereOf] 的产物；只在本类内使用）。 */
    private class Where(val jpql: String, val bind: Query.() -> Unit)
}

/** 实体 → 聚合（重建**不做守卫**：库里已有的行就是事实，见 `Student.rehydrate`）。 */
internal fun StudentEntity.toStudent(): Student = Student.rehydrate(
    studentId = id,
    tenantId = tenantId,
    name = name,
    gender = gender,
    birthDate = birthDate,
    status = status,
    version = optVersion.toLong(),
)

/**
 * 把库里的 `opt_version` 同步回聚合，**只在它更大时**推进（enrollment 各仓储共用）。
 *
 * 新建行的 `opt_version` 是 0（Hibernate 的 `@Version` 初值），而 `markPersisted`
 * 要求严格递增、版本 0 的语义是"尚未落库"——直接 `markPersisted(0)` 会抛
 * `IllegalArgumentException: 聚合版本必须单调递增`。这条纪律与 staffing 的
 * `JpaEmployeeRepository.markPersisted`、identity-access 的
 * `JpaRepositories.markPersisted` **逐字一致**（先例先于发明）。
 *
 * 提成本上下文内唯一的实现，而不是每个仓储各抄一份：`save` 的两条分支
 * （插入 / 更新）都要用它，抄两份就意味着一处改了另一处没改。
 */
internal fun BaseAggregateRoot.markPersistedIfNewer(version: Long) {
    if (version > this.version) markPersisted(version)
}

/**
 * 命令幂等存储的 JPA 适配器（`t_enrollment_command`）。
 *
 * 与 `org` 的 `JpaClazzCommandIdempotencyStore` 同一套三步：
 *
 * 1. `reserve`：按 `commandId` 查。`COMPLETED` ⇒ 直接复用首次结果；`RESERVED` ⇒
 *    说明**有另一个请求正在处理同一条命令** ⇒ `90011`；不存在 ⇒ 插入 `RESERVED` 行。
 * 2. 插入后**立即 `flush`**：并发重入因此会撞 `PRIMARY KEY (id)`，而不是两个事务都
 *    以为自己是第一次、各自建一个学生（这是幂等最危险的失效形态：两次都"成功"）。
 * 3. `complete`：把首次结果写回 `RESERVED` 行。
 *
 * ⚠️ 三步都要求**同一个业务事务**（`reserve` 行与业务数据同生共死）：把预留行放到
 * `REQUIRES_NEW` 里会让"业务回滚了、幂等记录却留着 `RESERVED`"，此后同一条命令
 * 永远 `90011`——比不做幂等更难查。
 *
 * ⚠️ `@Repository` **不是装饰**：`entityManager.flush()` 抛的是 Hibernate 的
 * `org.hibernate.exception.ConstraintViolationException`，只有被 Spring 的
 * `PersistenceExceptionTranslationPostProcessor` 代理过的类才会把它翻成
 * `DataIntegrityViolationException`——没有这个注解，下面那个 catch 根本接不到，
 * 并发重入会以 500 收场而不是契约要求的 `90011`（真库并发用例钉住这一点）。
 */
@Repository
open class JpaEnrollmentCommandIdempotencyStore(
    private val entityManager: EntityManager,
) : EnrollmentCommandIdempotencyStore {

    override fun reserve(meta: EnrollmentCommandMeta, commandName: String): EnrollmentCommandReservation {
        val existing = entityManager.find(EnrollmentCommandEntity::class.java, meta.commandId)
        if (existing != null) {
            CampusContext.currentId()?.let {
                if (existing.campusId != it) throw AccessDeniedException("原命令不属于当前校区")
            }
            return if (existing.commandStatus == EnrollmentCommandEntity.STATUS_COMPLETED) {
                EnrollmentCommandReservation.Completed(existing.toResult())
            } else {
                EnrollmentCommandReservation.InFlight
            }
        }
        val created = EnrollmentCommandEntity()
        created.create(
            commandId = meta.commandId,
            tenantId = meta.tenantId,
            commandName = commandName,
            traceId = meta.traceId,
            requestedAt = meta.requestedAt,
        )
        entityManager.persist(created)
        try {
            // flush 让"同一 commandId 的并发重入"在这里就撞主键，而不是等到事务提交——
            // 提交时抛出的异常已经在处理器边界之外，调用方只能看到裸的约束异常。
            entityManager.flush()
        } catch (exception: RuntimeException) {
            // ⚠️ 这里拿到的是 Hibernate 的 `ConstraintViolationException`，**不是** Spring 的
            // `DataIntegrityViolationException`：异常翻译发生在方法**退出**时（本类带
            // `@Repository`，由 `PersistenceExceptionTranslationPostProcessor` 代理），方法体内
            // 的 flush 还没经过那道边界。所以按**原因链**判断（MySQL 的重复键最终都是
            // `SQLIntegrityConstraintViolationException`），而不是按单一异常类型。
            if (!exception.isIntegrityViolation()) throw exception
            throw BizException(
                ErrorCode.COMMAND_IDEMPOTENCY_CONFLICT,
                "同一 commandId 的命令正在处理，请稍后重试",
                data = mapOf("commandId" to meta.commandId.toString()),
                cause = exception,
            )
        }
        return EnrollmentCommandReservation.Reserved
    }

    override fun complete(meta: EnrollmentCommandMeta, commandName: String, result: EnrollmentCommandResult) {
        val entity = entityManager.find(EnrollmentCommandEntity::class.java, meta.commandId)
            ?: error("commandId 幂等记录不存在：${meta.commandId}（commandName=$commandName）")
        entity.complete(result)
    }
}

/**
 * 原因链里是否出现了完整性约束违例（重复键）。
 *
 * 两种形态都要认：Spring 翻译过的 [DataIntegrityViolationException]，与 MySQL 驱动
 * 最底层的 `SQLIntegrityConstraintViolationException`（Hibernate 包一层也可能在中间）。
 * `take` 限深是防御性的：原因链理论上可能出现自引用，兜底判断不能变成死循环。
 */
internal fun Throwable.isIntegrityViolation(): Boolean =
    generateSequence(this) { it.cause }
        .take(8)
        .any { it is DataIntegrityViolationException || it is SQLIntegrityConstraintViolationException }

/** 幂等记录 → 首次结果的骨架（`RESERVED` 行不会走到这里）。 */
private fun EnrollmentCommandEntity.toResult(): EnrollmentCommandResult = EnrollmentCommandResult(
    aggregateId = aggregateId.orEmpty(),
    version = aggregateVersion ?: 0L,
    eventTypes = eventTypes.eventTypes,
    changedFields = eventTypes.changedFields,
    relatedContacts = eventTypes.relatedContacts.map { contact ->
        RegisteredGuardianContact(
            contactId = contact.contactId,
            name = contact.name,
            phone = contact.phone,
            relation = contact.relation,
        )
    },
)
