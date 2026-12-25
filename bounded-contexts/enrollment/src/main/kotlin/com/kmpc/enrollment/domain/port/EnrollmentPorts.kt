package com.kmpc.enrollment.domain.port

import com.kmpc.enrollment.domain.student.Student
import com.kmpc.enrollment.domain.student.StudentListFilter
import com.kmpc.enrollment.domain.student.StudentSortKey
import java.time.LocalDate

/**
 * 学籍仓储（领域端口，适配器在 `infrastructure/persistence`）。
 *
 * ## 只有"学籍自己"的读写，没有任何归属方法
 *
 * 归属（`ClazzMembership`）是**另一个聚合**（S2 交付），它的仓储是**另一个端口**。
 * 把两者合成一个 `findStudentWithMemberships` 会因为"一次查询里混了两份聚合的生命周期"
 * 而让不变量（同一学生同一 PRIMARY 时段不重叠）失去一个明确的守卫点。
 *
 * ## 为什么有 `maxIssuedStudentSequence` 而不是 `count`
 *
 * 发号器（[StudentNumberSequencePort]）要回答的是"**绝不会撞**的下界"，而不是"有几个学生"：
 * 学生行会被逻辑删除、编号会有空洞、库可能从备份恢复回来（计数器是平台表、更容易丢）。
 * 因此这里的口径是 `MAX(学生 id) 反解出的序号`（含墓碑行），见
 * [com.kmpc.enrollment.infrastructure.sequence.MySqlStudentNumberSequence] 的 KDoc。
 */
interface StudentRepository {

    /** 按 id 取学籍；不存在或不可见（别的租户）都返回 `null`（本仓不区分二者，见 [studentNotFound]）。 */
    fun findById(studentId: Long): Student?

    /**
     * **加锁读**学籍行（`SELECT … FOR UPDATE`），用作"同一学生的归属写入"的**互斥点**。
     *
     * ## 为什么借学籍行当锁，而不是锁归属行
     *
     * 不变量 ②（同一学生同一 `PRIMARY` 时段不得重叠）落在归属表上，但**第一条**归属还没有时
     * 归属表里没有任何行可锁——`SELECT … FOR UPDATE` 命中空集只能靠间隙锁串行化，
     * 语义脆且依赖索引形态。学籍行则**恒在且恒唯一**（一个学生一行），是天然的互斥点：
     * `EC2` 入班、`EC3` 调班、`EC4` 移出、`EC5` 离校、`EC6` 收口都先锁它，
     * 同一学生的归属写入于是被串行化。
     *
     * ## 为什么必须是**当前读**
     *
     * 命令处理的第一步（幂等预留）已经用普通读建立了 `REPEATABLE READ` 的读视图；
     * 后面的归属重叠检查必须能看到并发事务刚刚提交的行，否则两个并发请求会双双通过。
     * 本方法是当前读，它自身不会建立快照，且其后的
     * [ClazzMembershipRepository.findOverlappingForUpdate] 也是当前读。
     *
     * 返回 `null` = 这个 id 在本租户下不存在（调用方按 [studentNotFound] 处理）。
     */
    fun lockForUpdate(studentId: Long): Student?

    /**
     * 按 `(姓名, 出生日期)` 找**同名的已离校学籍**，用于 EC1 的 [duplicateLeftHint]。
     *
     * 只查 `LEFT`：同名同生日的**在读**学生是合法情形（幼儿园重名很常见），
     * 对他们发提示会让每学期开学时的建档请求里塞满噪音。
     *
     * 参数 `birthDate` 非空：调用方在出生日期缺失时不发这个查询（`(name, null)` 不是一个
     * 可以判定的"同一个人"）——把它做成可空参数会让"缺日期 ⇒ 退化成按姓名匹配"悄悄发生。
     *
     * `limit` 由调用方给（提示只需要第一条）；顺序按 id 升序，保证同一请求的结果可复现。
     */
    fun findLeftCopies(name: String, birthDate: LocalDate, limit: Int = 1): List<Student>

    /** 过滤条件下的学生总数（分页外壳的 `total`）。 */
    fun countByFilter(filter: StudentListFilter, asOfDate: LocalDate? = null): Long

    /**
     * 过滤条件 + 排序 + 分页地取学生。
     *
     * `sorts` 已经由 [com.kmpc.enrollment.application.query.StudentSorts] 解析成白名单枚举
     * （调用方字符串进不来）；适配器只需把它翻译成 `order by`，并在**不含 `id`** 时
     * 追加 `id asc` 兜底（否则并列行在翻页时会重复/漏出）。
     */
    fun findPageByFilter(
        filter: StudentListFilter,
        sorts: List<StudentSortKey>,
        offset: Int,
        size: Int,
        asOfDate: LocalDate? = null,
    ): List<Student>

    /** 按学号升序读取候选 ID，避免大范围统计加载学生实体。 */
    fun findIdsAfter(filter: StudentListFilter, afterId: Long, size: Int): List<Long>

    /** 本租户**已发放过的最大学生序号**（含逻辑删除行）；一个都没有时返回 `0`。 */
    fun maxIssuedStudentSequence(): Int

    /**
     * 批量取学籍（名册要靠它补齐 `studentName`）。
     *
     * 不存在的 id **不出现在结果里**（调用方按 id 做映射）；返回顺序不保证，
     * 因为消费方只需要"id → 姓名"的字典。批量取而不是逐行取，是为了让名册的
     * 学生姓名查询是**一次**往返，而不是每个明细行一次（N+1）。
     */
    fun findByIds(studentIds: Collection<Long>): List<Student>

    /** 落库（插入或更新，由适配器按 id 是否存在区分）。 */
    fun save(student: Student)
}

/**
 * 学生序号发放（领域端口）。
 *
 * ## 序号与学籍行必须同生共死
 *
 * 实现加入调用方事务（`REQUIRED`，**不是** `REQUIRES_NEW`）：命令回滚时序号一起回滚，
 * 否则会留下"一个从来没有过的学生占了一个号"。这与员工序号（staffing）同取舍，
 * 与租户编号（platform-tenant，独立事务）相反。
 */
fun interface StudentNumberSequencePort {

    /** 发放某租户的下一个学生序号（1~99999）。 */
    fun nextStudentSequence(tenantId: Long): Int
}
