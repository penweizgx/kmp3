package com.kmpc.enrollment.domain.port

import com.kmpc.enrollment.domain.membership.ClazzMembership
import com.kmpc.enrollment.domain.membership.MembershipType
import java.time.LocalDate

/**
 * 归属仓储（领域端口，适配器在 `infrastructure/persistence`）。
 *
 * ## 查询方法的名字里都带"为了什么"
 *
 * [findOverlappingForUpdate] 与 [countActiveInClazz] 不是通用查询，而是两个守卫的**取数口**：
 * 前者服务不变量 ②（同一学生同一 `PRIMARY` 时段不重叠），后者服务容量校验（G15）。
 * 因此它们返回的是"守卫需要的最小字段"，且**语义写在方法名里**——把加锁/不加锁、
 * 含/不含已闭合这些差别藏在参数里（例如 `find(..., forUpdate = true)`）会让调用点看不出代价。
 *
 * ## 为什么"求最大序号"在仓储上
 *
 * 与 [StudentRepository.maxIssuedStudentSequence] 同一理由：发号器要的是
 * "绝不会撞的下界"，基准是**本表**已发放的最大 id（含逻辑删除行），见
 * [com.kmpc.enrollment.infrastructure.sequence.MySqlMembershipNumberSequence]。
 */
interface ClazzMembershipRepository {

    /** 落库（插入或更新，由适配器按 id 是否存在区分）。 */
    fun save(membership: ClazzMembership)

    /**
     * **普通读**：按 id 取一条归属，**不区分开放与已闭合**，不存在返回 `null`。
     *
     * ## 为什么"含已闭合"是必须的，而不是图省事
     *
     * 闭合是**终态但不是删除**（不变量 ⑥）：行永远在库里。EC4 移出的契约把
     * "关系不存在"（`50002`）与"关系已闭合"（`50004`）分成两个码，因此这一层必须先
     * 能把已闭合的行读出来，调用点才分得清该报哪个码。
     *
     * ## 两个调用点各自的理由
     *
     * * EC4：先看清这条归属**属于哪个学生**，才知道该锁哪一行学籍（锁顺序纪律：
     *   学籍行 → 归属行，见 `ClazzMembershipCommandHandler`）。用普通读即可——它只用来
     *   定位，随后的 [findByIdForUpdate] 才是判定依据。
     * * EC3：组装**重放**路径的响应（`membershipType` 继承自源关系）。重放时源关系已经被
     *   那次调班闭合了，[findOpenForUpdate] 会返回空，只有这一层还能拿到它的类型。
     *
     * ⚠️ 不加锁 ⇒ 结果可能是**陈旧快照**（本命令第一次 `find` 就已建立 `REPEATABLE READ` 快照）：
     * 判定当前状态必须用 [findByIdForUpdate]。
     */
    fun findById(membershipId: Long): ClazzMembership?

    /**
     * **加锁读**（`SELECT … FOR UPDATE`）：按 id 取一条归属，不存在返回 `null`。
     *
     * EC4 用它做"加锁后重读"：普通读与加锁读之间可能夹着另一个请求的提交，
     * 只有在锁内重读一次，"关系当前是否开放"这个判定才与后续写入属于同一时刻。
     * 加锁理由（当前读 + 互斥）同 [findOverlappingForUpdate]。
     */
    fun findByIdForUpdate(membershipId: Long): ClazzMembership?

    /**
     * **加锁读**：某学生在某个班级的**开放**归属（`validTo == null`）。
     *
     * 设计 EC3 校验 ②的取数口：调班的源关系按 `(studentId, fromClazzId)` 定位，
     * 因不变量 ② 该组合**至多一条**开放关系。
     *
     * 返回 `List` 而不是单条，是刻意的：契约要求"查出多条 ⇒ 拒绝并要求先修正事实"
     * （数据异常，不是取第一条），单条返回值会把这种破损状态静默抹平。
     */
    fun findOpenForUpdate(studentId: Long, clazzId: Long): List<ClazzMembership>

    /**
     * **加锁读**：某学生在 `[validFrom, validTo]` 区间内重叠的**全部**归属（含已闭合）。
     *
     * ## 为什么必须加锁
     *
     * 这是不变量 ② 的取数口，而 MySQL 没有区间排他约束（Q3 裁决：不引入生成列唯一键），
     * 唯一可行的机制是**写侧串行化**。加锁读（`SELECT … FOR UPDATE`）同时起两个作用：
     *
     * 1. **当前读**：在 `REPEATABLE READ` 下，普通读用的是事务早期建立的快照。
     *    命令处理的第一步（幂等预留的 `find`）就已经建立了快照，因此这里若用普通读，
     *    会**看不到**并发事务刚刚提交的归属行——两个并发入班请求会双双通过校验。
     *    加锁读绕过快照读最新已提交数据，是这条不变量成立的前提。
     * 2. **互斥**：把同一学生已有的归属行锁住，缩短并发窗口。
     *
     * 真正的互斥点仍是学籍行本身（[StudentRepository.lockForUpdate]）——"一行都没有"
     * 的学生没有归属行可锁，靠空结果集的间隙锁串行化语义太脆弱。
     *
     * @param validTo 待写入区间的结束日；`null` 表示待写入的是**开放**归属（无上界）⇒ 只要
     *   既有归属的 `validFrom` 不晚于 `validFrom + ∞`，就算重叠。
     */
    fun findOverlappingForUpdate(studentId: Long, validFrom: LocalDate, validTo: LocalDate?): List<ClazzMembership>

    /**
     * **加锁读**：某学生**全部**开放归属（`validTo == null`），按 `id` 升序。
     *
     * EC5 离校的取数口：离校要枚举该学生**所有**开放关系（`PRIMARY` / `AUXILIARY` 不区分），
     * 逐条写 `validTo = min(leftDate, 班级生效结束日)`。
     *
     * 加锁的理由同 [findOverlappingForUpdate]：**当前读**（EC5 的第一步同样是幂等预留的普通读，
     * 会先建立 `REPEATABLE READ` 快照）+ 与并发入班/调班互斥。
     *
     * 按 `id` 升序是**给事件顺序一个确定的答案**：一次离校会产生 N 条 EE5，
     * 乱序会让同一个请求在不同次执行里产出不同的事件序列（对账时无法逐字比对）。
     */
    fun findOpenByStudentForUpdate(studentId: Long): List<ClazzMembership>

    /**
     * **普通读**：按 `id` 升序取 `id > membershipIdExclusive` 的前 [limit] 条**开放**归属（EC6 扫描候选）。
     *
     * ## 为什么这里可以不加锁
     *
     * EC6 是**数据收敛**而不是业务动作：它按游标扫一批候选，对每一条再走 [findByIdForUpdate]
     * 单独确认（那一步才是判定依据，也是写入依据）。整批加锁会长时间持有大量行锁，
     * 而"重复收口"的正确性由"锁内重读 + 仍未闭合才写"保证——重复执行只会命中已闭合分支被跳过。
     *
     * ## 为什么用游标而不是 `offset`
     *
     * 收口过程中候选行的 `validTo` 会被写掉，集合在两次执行之间**会变**；
     * `limit/offset` 会在变化过的集合上错位跳过尚未处理的候选。游标（`id >`）只要求"扫过的行不再变回开放"。
     */
    fun findOpenAfter(membershipIdExclusive: Long, limit: Int): List<ClazzMembership>

    /**
     * 某个班级在 [asOfDate] 这一天**有效**的归属条数所覆盖的**不同学生数**（容量校验 G15）。
     *
     * 口径：`validFrom <= asOfDate && (validTo == null || asOfDate <= validTo)`，
     * 且**按 `studentId` 去重**（同一学生在同一班级有"主班 + 辅助班"两条归属时只算一个人头，
     * 否则容量会被自己人吃掉两位）。
     *
     * 刻意**不**在这里叠加"班级生效结束日"这一项：调用方传进来的 [asOfDate] 是**归属的生效日**，
     * 它已经通过了"落在班级在读期内"的校验（EC2 守卫③），叠加是同一件事的第二次表达。
     *
     * ⚠️ 这条查询是**普通读**（不加锁）：同一班级两个并发入班可能双双看到"还差一个名额"
     * 而一起挤进去（超容）。这是 3.1 的**已知限制**——不变量 ② 必须精确，容量则允许在
     * 极端并发下多进一个人（代价远小于锁住整个班级的归属行）。要收紧得在班级侧做计数锁。
     */
    fun countActiveInClazz(clazzId: Long, asOfDate: LocalDate): Long

    /**
     * **普通读**：某班级在 [asOfDate] 这一天**区间覆盖**的全部归属（含已闭合行），按 `id` 升序。
     *
     * 名册（端点 53）的取数口。口径与 [countActiveInClazz] 的**有效性**不同，刻意如此：
     * * 覆盖判定只问"这一天落在 `[validFrom, validTo]` 里吗"（闭区间）；
     * * 而"这一天算不算**在读**"还要叠加"班级生效结束日"（`effectiveEndDate` / `effectiveStatus`
     *   由读侧派生，见 `domain.membership.MembershipEffectiveness`）。
     *
     * 把班级结束日塞进 SQL 会让"这一天已经结课但关系还没收口"的行**从名册里消失**——
     * 而那正是期末名册最需要看到的行（`effectiveStatus = ENDED`，提醒运维去收口）。
     *
     * ## 为什么可以不加锁
     *
     * 这是**只读**查询，不参与任何守卫；它允许读到"正在被并发命令改动"的中间态。
     * 名册不是判定依据，只是一张和 `asOfDate` 对齐的照片。
     *
     * ## 不加时间戳过滤 `opt_deleted`
     *
     * 归属行**从不物理删除、也不逻辑删除**（不变量 ⑥：闭合是终态而不是删除），
     * 因此这里不需要额外的可见性条件；真出现 `opt_deleted` 行，属于数据破损，
     * 应该露在名册上而不是被静默过滤掉。
     */
    fun findRoster(clazzId: Long, asOfDate: LocalDate): List<ClazzMembership>

    /**
     * **普通读**：批量查询学生在 [asOfDate] 区间有效的 `PRIMARY` 归属（端点 47 当前主班投影，空集合返回空列表）。
     * 调用方需叠加 [com.kmpc.enrollment.domain.membership.MembershipEffectiveness] 判定班级结束日；多条时按 `id` 升序全量返回供上层告警。
     * 详述见 `docs/backend/design-notes/enrollment.md` §4.6。
     */
    fun findEffectivePrimaryByStudentIds(studentIds: Collection<Long>, asOfDate: LocalDate): List<PrimaryMembershipCandidate>

    /**
     * **普通读**：一名学生的**全部**归属行（含已闭合、含未生效），按 `validFrom` 升序。
     *
     * 这是端点 54（学生班级历史，RM4）的数据源——注意它与 [findRoster] 的口径差别：
     * - [findRoster] 回答"某一天这个班里坐着谁"（横截面，闭区间覆盖）；
     * - 本方法回答"这个学生读过哪些班"（**单一有效时间轴**，区间本身就是答案），
     *   因此**不做**任何时间过滤，也不叠加班级生效结束日。
     *
     * [from] / [to] 过滤的是 `validFrom` 的闭区间；[membershipType] 过滤归属类型。
     * 都不传 ⇒ 该学生的全部历史。
     */
    fun findHistory(
        studentId: Long,
        from: LocalDate?,
        to: LocalDate?,
        membershipType: MembershipType?,
    ): List<ClazzMembership>

    /** 本租户**已发放过的最大归属序号**（含逻辑删除行）；一个都没有时返回 `0`。 */
    fun maxIssuedMembershipSequence(): Int
}

/** 主班投影所需的归属字段。 */
data class PrimaryMembershipCandidate(
    val membershipId: Long,
    val studentId: Long,
    val clazzId: Long,
    val validFrom: LocalDate,
    val validTo: LocalDate?,
)

/**
 * 归属序号发放（领域端口）。
 *
 * 与学生序号同一取舍（见 [StudentNumberSequencePort]）：加入**调用方事务**，
 * 命令回滚时序号一起回滚；但**计数器独立**（`enrollment:membership:<tenantId>`），
 * 理由见 [com.kmpc.enrollment.domain.membership.MembershipNumbering]。
 */
fun interface MembershipNumberSequencePort {

    /** 发放某租户的下一个归属序号（1~99999）。 */
    fun nextMembershipSequence(tenantId: Long): Int
}
