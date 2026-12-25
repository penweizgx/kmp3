package com.kmpc.orgstructure.domain.clazz

/** 聚合 id 发放端口；id 一律 `Long`，由基础设施按租户序号或发号器实现。 */
interface AcademicTermIdGenerator {
    fun nextAcademicTermId(): Long
}

/** 学期聚合写端口。实现必须保证租户隔离，并在同一事务内持久化聚合。 */
interface AcademicTermRepository {
    fun findById(termId: Long): AcademicTerm?
    fun save(term: AcademicTerm)

    /**
     * 系统维护 `ordinalInYear` 的**落位**（README §6.1「重排序号 vs 唯一索引的陷阱」）。
     *
     * 把 `(scope, year)` 分组内全部升级型学期按 `(fromDate, toDate, termId)` 升序重排为 `1..N`。
     * 实现**必须**用两阶段（先整组挪到临时高位、再写终值）或等价的倒序更新，
     * **不能**"算好新序号后逐行 update"：组内已是 1,2,3 时把新学期排进第 2 位，
     * 中间态必然与 `uk_term_scope_ordinal` 相撞。具体落地见实现类 KDoc。
     *
     * [reservedSlot] 是**尚未落库、但要参与排序**的学期（定义学期；或改 `year` 把学期挪进新分组时）：
     * 它的位次会被**跳过**，留给紧随其后的 [save] 落位——这样"插到中间"和"换组"都不会撞唯一键。
     *
     * 纯序号（C11）：它不决定任何学年边界，**任何其它学期的 `year` 都不改**。
     */
    fun reorderOrdinalsInGroup(
        scope: Long?,
        year: Int,
        reservedSlot: AcademicTermSummary? = null,
    )
}

/**
 * 学期跨聚合规则查询端口；不返回聚合，只回答命令处理前的存在性/引用问题。
 *
 * 与学期相关的三条跨聚合事实（可用集合、重叠、被引用）都在这里：
 * **重叠判定**用 [availablePromotionTerms] 的结果在应用层按纯函数完成（口径只有一处），
 * 端口只负责把"该 scope 能看到的学期"取回来。
 */
interface AcademicTermRuleQueryPort {
    /**
     * 该 scope **可用**的升级型学期集合（C10c）：
     * 校区级学期看「本校区级 ∪ 租户级」；租户级学期（`campusId = null`）只看「租户级」。
     *
     * 同一个端口同时服务三件事：升级型重叠校验、学年推定值 `suggestedYear`、
     * 软提示 `yearWarning` 的起始月比较——三者的判定范围**必须同口径**。
     */
    fun availablePromotionTerms(campusId: Long?): List<AcademicTermSummary>

    /**
     * **全部**升级型学期（不做 scope 过滤）。
     *
     * 读侧需要它的原因：T1 列表页在**不传 `campusId`** 时会把不同校区的学期混在一页里，
     * 而 `suggestedYear` / `yearWarning` 的口径是"**每条学期自己的** scope 可用集合"（C10c）。
     * 一次取回全量后在内存里按 `AcademicTermScopePolicy.availableSet` 分组，
     * 就能做到"一页只查一次"，而不是每行一次（C15 反对的 N+1）。
     */
    fun allPromotionTerms(): List<AcademicTermSummary>

    /**
     * 引用该学期（`startTermId` / `endTermId`）的班级数量。
     *
     * 同时服务两处：① `revise` 的 C13 确认守卫（`> 0` 时改 `year`/边界必须带
     * `confirmReinterpretHistory`，文案要给出这个 N）；② 读侧 T2 的 `referencedByClazzCount`。
     */
    fun referencedByClazzCount(termId: Long): Int

    /** 是否被任一班级引用；等价于 `referencedByClazzCount(termId) > 0`。 */
    fun referencedByClazz(termId: Long): Boolean = referencedByClazzCount(termId) > 0
}
