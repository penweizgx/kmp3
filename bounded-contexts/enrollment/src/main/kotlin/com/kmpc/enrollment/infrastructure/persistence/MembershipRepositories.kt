package com.kmpc.enrollment.infrastructure.persistence

import com.kmpc.enrollment.domain.membership.ClazzMembership
import com.kmpc.enrollment.domain.membership.MembershipNumbering
import com.kmpc.enrollment.domain.membership.MembershipType
import com.kmpc.enrollment.domain.port.ClazzMembershipRepository
import com.kmpc.enrollment.domain.port.PrimaryMembershipCandidate
import jakarta.persistence.EntityManager
import jakarta.persistence.LockModeType
import java.time.LocalDate

/**
 * 归属仓储的 JPA 适配器（`t_clazz_membership`，租户表：**必须**在租户上下文内调用）。
 *
 * ## `save` 里 `flush` 的理由与学籍相同
 *
 * 回执里的 `version` 必须是"这次命令写出来的版本"，重放（同 `commandId`）才与首次一致
 * （见 [JpaStudentRepository] 的 KDoc）。
 *
 * ## 这个类里**没有**任何"查班级"的能力
 *
 * 班级事实一律经 `ClazzQueryPort`（OHS 端口）取；本上下文**不得**直读 `t_clazz*`
 * （架构守卫 `EnrollmentIsolationRulesTest` 钉住）。归属表里只有 `clazz_id`。
 */
open class JpaClazzMembershipRepository(
    private val entityManager: EntityManager,
) : ClazzMembershipRepository {

    override fun save(membership: ClazzMembership) {
        val managed = entityManager.find(ClazzMembershipEntity::class.java, membership.membershipId)
        if (managed == null) {
            val created = ClazzMembershipEntity()
            created.create(membership)
            entityManager.persist(created)
            entityManager.flush()
            membership.markPersistedIfNewer(created.optVersion.toLong())
        } else {
            managed.refresh(membership)
            entityManager.flush()
            membership.markPersistedIfNewer(managed.optVersion.toLong())
        }
    }

    /**
     * **普通读**：按 id 取一条归属（**不区分开放/已闭合**），不存在返回 `null`。
     *
     * 契约要求把"不存在"（`50002`）与"已闭合"（`50004`）分成两个码，所以这里必须
     * 能把已闭合的行也读出来；`find` 走持久化上下文一级缓存，同一事务里连着调两次不会多打一次库。
     */
    override fun findById(membershipId: Long): ClazzMembership? =
        entityManager.find(ClazzMembershipEntity::class.java, membershipId)?.toMembership()

    /**
     * **加锁读**：按 id 取一条归属，不存在返回 `null`。
     *
     * 用 `find` + `LockModeType.PESSIMISTIC_WRITE`（与 [findOpenForUpdate] 的 JPQL 加锁等价），
     * 但**多一层必要动作**：如果这一行已经在本事务的一级缓存里（EC4 先做过一次普通读），
     * 光设锁模式不会重新读库，Hibernate 只会给缓存里的实例上锁——因此这里用带锁模式的
     * `refresh`（它会发一条 `SELECT … FOR UPDATE` 并把库里的当前值刷进这个实例），
     * 保证"加锁重读"真的重读。
     */
    override fun findByIdForUpdate(membershipId: Long): ClazzMembership? {
        val managed = entityManager.find(ClazzMembershipEntity::class.java, membershipId) ?: return null
        entityManager.refresh(managed, LockModeType.PESSIMISTIC_WRITE)
        return managed.toMembership()
    }

    /**
     * **加锁读**：某学生在某个班级的**开放**归属（`validTo is null`），按 id 升序。
     *
     * 设计 EC3 校验 ②的取数口。返回列表是刻意的——契约要求"查出多条 ⇒ 数据异常拒绝"，
     * 调用点必须能看见"竟然有多条"，不能靠 `singleResult` 把它变成异常堆栈。
     * 加锁理由同 [findOverlappingForUpdate]：只有当前读才看得到并发事务刚提交的行。
     */
    override fun findOpenForUpdate(studentId: Long, clazzId: Long): List<ClazzMembership> =
        entityManager
            .createQuery(
                "select m from ClazzMembershipEntity m" +
                    " where m.studentId = :studentId" +
                    " and m.clazzId = :clazzId" +
                    " and m.validTo is null" +
                    " order by m.id asc",
                ClazzMembershipEntity::class.java,
            )
            .setParameter("studentId", studentId)
            .setParameter("clazzId", clazzId)
            .apply { lockMode = LockModeType.PESSIMISTIC_WRITE }
            .resultList
            .map { it.toMembership() }

    /**
     * **加锁读**：该学生**全部**开放归属（`validTo is null`），按 `id` 升序。
     *
     * EC5 离校的取数口：离校要关闭该学生所有开放关系，`PRIMARY` / `AUXILIARY` 一视同仁。
     * 加锁理由同 [findOverlappingForUpdate]（当前读 + 与并发入班/调班互斥）；
     * 按 `id` 升序是为了让 N 条 EE5 的顺序可复现（见 ports 层 KDoc）。
     */
    override fun findOpenByStudentForUpdate(studentId: Long): List<ClazzMembership> =
        entityManager
            .createQuery(
                "select m from ClazzMembershipEntity m" +
                    " where m.studentId = :studentId" +
                    " and m.validTo is null" +
                    " order by m.id asc",
                ClazzMembershipEntity::class.java,
            )
            .setParameter("studentId", studentId)
            .apply { lockMode = LockModeType.PESSIMISTIC_WRITE }
            .resultList
            .map { it.toMembership() }

    /**
     * **普通读**：按 `id` 游标扫一批开放归属（EC6 的候选扫描）。
     *
     * 刻意不加锁：候选扫描只是"待确认名单"，每条归属的判定与写入都发生在调用点随后的
     * [findByIdForUpdate] 里（那里才持有行锁）。理由见 ports 层 KDoc。
     */
    override fun findOpenAfter(membershipIdExclusive: Long, limit: Int): List<ClazzMembership> =
        entityManager
            .createQuery(
                "select m from ClazzMembershipEntity m" +
                    " where m.id > :cursor" +
                    " and m.validTo is null" +
                    " order by m.id asc",
                ClazzMembershipEntity::class.java,
            )
            .setParameter("cursor", membershipIdExclusive)
            .setMaxResults(limit)
            .resultList
            .map { it.toMembership() }

    /**
     * **加锁读**（当前读，绕开 `REPEATABLE READ` 快照）：返回该学生与 `[validFrom, validTo]` 闭区间重叠的全部归属。
     * 按 `validFrom` 升序，取行后由上层在 Kotlin 区分冲突错误码（`50003` vs `90001`）。
     * 详述见 `docs/backend/design-notes/enrollment.md` §5.4。
     */
    override fun findOverlappingForUpdate(
        studentId: Long,
        validFrom: LocalDate,
        validTo: LocalDate?,
    ): List<ClazzMembership> {
        val base = "select m from ClazzMembershipEntity m" +
            " where m.studentId = :studentId" +
            " and (m.validTo is null or m.validTo >= :validFrom)"
        // 待写入区间开放时（validTo == null）不比较右端；否则比较。刻意不写
        // `(:validTo is null or ...)`：可空命名参数在 JPQL 里靠类型推断，
        // 把"参数是不是空"交给 Hibernate 猜，是可预见的运行期错误。
        val jpql = if (validTo == null) {
            "$base order by m.validFrom asc, m.id asc"
        } else {
            "$base and m.validFrom <= :validTo order by m.validFrom asc, m.id asc"
        }
        val query = entityManager
            .createQuery(jpql, ClazzMembershipEntity::class.java)
            .setParameter("studentId", studentId)
            .setParameter("validFrom", validFrom)
        if (validTo != null) query.setParameter("validTo", validTo)
        return query
            .apply { lockMode = LockModeType.PESSIMISTIC_WRITE }
            .resultList
            .map { it.toMembership() }
    }

    /**
     * 某班级在 [asOfDate] 当天的**不同学生数**（容量校验，G15）。
     *
     * 用 `count(distinct m.studentId)` 而不是 `count(*)`：同一学生在同一班级可能同时有
     * 主班与辅助班两条归属，按行数算会把他自己算成两个人，容量提前被吃满。
     *
     * 普通读（不加锁）——同一班级的并发入班可以一起挤进最后一个名额，这是本切片
     * 明确记录的弱一致（见 ports 层 KDoc），不要在这里顺手加锁：
     * 锁住一个班级的全部归属行会让"开学第一天批量入某班"退化成串行。
     */
    override fun countActiveInClazz(clazzId: Long, asOfDate: LocalDate): Long =
        entityManager
            .createQuery(
                "select count(distinct m.studentId) from ClazzMembershipEntity m" +
                    " where m.clazzId = :clazzId" +
                    " and m.validFrom <= :asOfDate" +
                    " and (m.validTo is null or m.validTo >= :asOfDate)",
                Long::class.java,
            )
            .setParameter("clazzId", clazzId)
            .setParameter("asOfDate", asOfDate)
            .singleResult

    /**
     * 名册取数（端点 53）：某班级在 [asOfDate] 当天**区间覆盖**的全部归属，按 `id` 升序。
     *
     * 条件只有闭区间覆盖，**不叠加**班级生效结束日——理由见 ports 层 KDoc：
     * 叠上去会让"班级已结课但关系还没收口"的行从名册里消失，而那正是期末最该被看见的一行。
     * 班级结束日由读侧（`MembershipEffectiveness`）参与 `effectiveEndDate` / `effectiveStatus`。
     *
     * 顺序按 `id`（= 归属号）升序：同一份数据每次打开名册的顺序必须一致，
     * 否则前端做"上一次看到的第 3 个人"这类交互会漂移。
     */
    override fun findRoster(clazzId: Long, asOfDate: LocalDate): List<ClazzMembership> =
        entityManager
            .createQuery(
                "select m from ClazzMembershipEntity m" +
                    " where m.clazzId = :clazzId" +
                    " and m.validFrom <= :asOfDate" +
                    " and (m.validTo is null or m.validTo >= :asOfDate)" +
                    " order by m.id asc",
                ClazzMembershipEntity::class.java,
            )
            .setParameter("clazzId", clazzId)
            .setParameter("asOfDate", asOfDate)
            .resultList
            .map { it.toMembership() }

    /**
     * 列表主班投影取数（端点 47）：一批学生当天**区间有效**的 `PRIMARY` 归属，按 `id` 升序。
     *
     * 空集合直接返回空列表：`in ()` 不是合法 JPQL，交给 Hibernate 会抛语法错。
     * 只做"关系自身区间 + 类型"的取数，**不叠加**班级生效结束日（`endTermId` 在跨上下文的
     * 班级快照里，enrollment 不直读 `t_clazz*`）——那一步由读侧
     * `MembershipEffectiveness.isActive` 用 `ClazzBrief.effectiveToDate` 完成。
     */
    override fun findEffectivePrimaryByStudentIds(
        studentIds: Collection<Long>,
        asOfDate: LocalDate,
    ): List<PrimaryMembershipCandidate> {
        if (studentIds.isEmpty()) return emptyList()
        return entityManager
            .createQuery(
                "select m.id, m.studentId, m.clazzId, m.validFrom, m.validTo from ClazzMembershipEntity m" +
                    " where m.studentId in :studentIds" +
                    " and m.membershipType = :membershipType" +
                    " and m.validFrom <= :asOfDate" +
                    " and (m.validTo is null or m.validTo >= :asOfDate)" +
                    " order by m.id asc",
                Array<Any>::class.java,
            )
            .setParameter("studentIds", studentIds)
            .setParameter("membershipType", MembershipType.PRIMARY)
            .setParameter("asOfDate", asOfDate)
            .resultList
            .map { row ->
                PrimaryMembershipCandidate(row[0] as Long, row[1] as Long, row[2] as Long, row[3] as LocalDate, row[4] as LocalDate?)
            }
    }

    /**
     * 学生班级历史取数（端点 54）：一名学生的**全部**归属行，按 `validFrom` 升序。
     *
     * 与 [findRoster] 的口径差别（见 ports 层 KDoc）：这里回答"读过哪些班"，
     * 区间本身就是答案 ⇒ **不做时间过滤**、不叠加班级生效结束日。
     *
     * 可选条件逐条用 `if` 追加，而不是把手写 `(:from is null or ...)` 交给
     * Hibernate 猜可空参数类型（与 [findOverlappingForUpdate] 同一纪律）。
     * `order by validFrom asc, id asc`：调班是同一天关闭源、打开目标，
     * 加 `id` 才能让"同一天的两行"顺序稳定。
     */
    override fun findHistory(
        studentId: Long,
        from: LocalDate?,
        to: LocalDate?,
        membershipType: MembershipType?,
    ): List<ClazzMembership> {
        var jpql = "select m from ClazzMembershipEntity m where m.studentId = :studentId"
        if (from != null) jpql += " and m.validFrom >= :from"
        if (to != null) jpql += " and m.validFrom <= :to"
        if (membershipType != null) jpql += " and m.membershipType = :membershipType"
        jpql += " order by m.validFrom asc, m.id asc"
        val query = entityManager
            .createQuery(jpql, ClazzMembershipEntity::class.java)
            .setParameter("studentId", studentId)
        if (from != null) query.setParameter("from", from)
        if (to != null) query.setParameter("to", to)
        if (membershipType != null) query.setParameter("membershipType", membershipType)
        return query.resultList.map { it.toMembership() }
    }

    /**
     * 本租户已发放过的最大归属序号（`0` = 一条都没有）。
     *
     * 与学籍同口径（原生 SQL 取标量，表名由平台改写器加租户后缀）：计数器行可能被清掉或
     * 从备份恢复，此时必须从库里的最大 id 接着发，否则会重复发号并静默覆盖既有归属。
     */
    override fun maxIssuedMembershipSequence(): Int {
        val maxId = entityManager
            .createNativeQuery("select coalesce(max(id), 0) from t_clazz_membership")
            .singleResult as Number
        val value = maxId.toLong()
        return if (value == 0L) 0 else MembershipNumbering.membershipSequenceOf(value)
    }
}

/** 实体 → 聚合（重建**不做守卫**：库里已有的行就是事实，见 `ClazzMembership.rehydrate`）。 */
internal fun ClazzMembershipEntity.toMembership(): ClazzMembership = ClazzMembership.rehydrate(
    membershipId = id,
    tenantId = tenantId,
    studentId = studentId,
    clazzId = clazzId,
    membershipType = membershipType,
    validFrom = validFrom,
    validTo = validTo,
    gradeOverride = gradeOverride,
    sourceCommandId = sourceCommandId,
    version = optVersion.toLong(),
)
