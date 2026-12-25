package com.kmpc.orgstructure.domain.clazz

import com.kmpc.contracts.vo.SchoolStage
import java.time.LocalDate

/*
 * V4 单层班级模型的**域内端口与只读快照**（领域层定义、infrastructure 实现）。
 *
 * 划分方式与学期侧（`domain/clazz/AcademicTermPorts.kt`）一致：命令路径收发聚合（[ClazzRepository]），
 * 查询路径收发只读快照（不加载聚合、不触发变更检测）；跨聚合事实（校区是否存在、学期是哪一种、
 * 是否有在读成员、展示名是否撞名）一律由端口在命令处理前查好，**聚合自己不查库**。
 */

/**
 * 学期快照（班级域只读视图，V4）。
 *
 * 为什么班级域要自己一份而不是复用学期聚合：派生（`ClazzGradePolicy`）只需要
 * **六个事实**——`termType` / `year` / `ordinalInYear` / `fromDate` / `toDate` / `name`——
 * 而命令与查询路径每次都要用它们做纯计算。传快照的另一个好处是读侧一次取全量（见
 * [ClazzTermQueryPort.allTerms]），把"每行一次查学期"的 N+1 挡在端口之外。
 *
 * `campusId` 为 `null` = **租户级**学期（物理列用哨兵 `0`，映射由实现层成对转换）。
 */
data class ClazzTermSnapshot(
    val termId: Long,
    val name: String,
    val campusId: Long?,
    val termType: ClazzTermType,
    /** 学年标识；自由型恒为 `null`（不占升级轴）。 */
    val year: Int?,
    /** 系统排定的学年内序号（1..N）；自由型恒为 `null`。 */
    val ordinalInYear: Int?,
    val fromDate: LocalDate,
    val toDate: LocalDate,
) {
    val isPromotion: Boolean get() = termType.isPromotion
}

/**
 * **学期序**：班级域比较两个学期先后的唯一口径。
 *
 * 先比 `fromDate`，再比 `year` / `ordinalInYear` / `termId` 破平手。
 *
 * ## 为什么主键是 `fromDate` 而不是 `(year, ordinalInYear)`
 *
 * 因为**自由型学期没有 `year` / `ordinalInYear`**（两者都是 `null`）。若按"学年 + 年内序号"排序，
 * 寒假集训（2027-01-20，自由型）会排到秋季 2026（year 2026, ordinal 1）**之前**——
 * 而事实上它落在秋季学期之内，于是"目标学期是否在 `[startTerm, endTerm]` 内"会算反，
 * 一个 2026 秋季开班的班会被判成"集训期间不在读"。
 *
 * `year` / `ordinalInYear` 仍参与：它们只用来给**同一天开始**的两个学期（如"校区级覆盖
 * 租户级默认"的同名同学年学期）定序。
 */
fun compareTermOrder(left: ClazzTermSnapshot, right: ClazzTermSnapshot): Int =
    compareValuesBy(
        left,
        right,
        { it.fromDate },
        { it.year ?: Int.MIN_VALUE },
        { it.ordinalInYear ?: 0 },
        { it.termId },
    )

/**
 * **"多个学期都够格时挑哪一个"** 的定序（`resolvedTermId` 的第二/三级、升级型锚点）。
 *
 * 与 [compareTermOrder] 的差别只有一处：`termId` **不作为破平手段提前介入**，而是排在
 * 「**偏好校区级学期**」之后。原因是这两种定序回答的是不同的问题：
 *
 * - [compareTermOrder] 回答"两个学期谁在前"（先后关系），`termId` 必须给出全序以保证确定性；
 * - 本定序回答"两个学期**日期完全一样**时该用哪一个"，此时"校区级覆盖租户级默认"是真正的
 *   业务偏好（校区自己排的学期更贴近该校区），而 `termId` 的大小只是发号顺序，与业务无关。
 *
 * 若把 `termId` 放在校区级偏好之前，校区级学期只要发号早于租户级（很常见：先建校区学期）
 * 就会被租户级默认顶掉——那是**静默的错**：年级照着另一条学期算出来，读侧还显示着它的名字。
 */
val TERM_SELECTION_ORDER: Comparator<ClazzTermSnapshot> =
    compareBy<ClazzTermSnapshot> { it.fromDate }
        .thenBy { it.year ?: Int.MIN_VALUE }
        .thenBy { it.ordinalInYear ?: 0 }
        .thenBy { if (it.campusId != null) 1 else 0 }
        .thenBy { it.termId }

/**
 * 从**全量**学期里取出某 scope 可用的学期（C10c 口径）：校区级看「本校区级 ∪ 租户级」，
 * 租户级（`campusId = null`）只看「租户级」。
 *
 * 读侧一页只取一次全量、再按每行校区过滤，避免逐行回查（C14/C15 反对的 N+1）。
 */
fun availableTermsOf(all: List<ClazzTermSnapshot>, campusId: Long?): List<ClazzTermSnapshot> =
    if (campusId == null) {
        all.filter { it.campusId == null }
    } else {
        all.filter { it.campusId == null || it.campusId == campusId }
    }

/**
 * 学期只读端口（班级域内的跨聚合查询）。
 *
 * [allTerms] 与 [findById] 一起服务三处：命令侧的"起始学期必须是升级型"与"结束学期存在性"、
 * 读侧的派生年级与 `resolvedTermId` 降级、以及结班/重开时的事件字段。
 */
interface ClazzTermQueryPort {

    /** 按 id 取学期快照；不存在返回 `null`（调用方据此报 `20004`）。 */
    fun findById(termId: Long): ClazzTermSnapshot?

    /**
     * 该 scope 可用的学期（本校区级 ∪ 租户级）；`campusId = null` 时只看租户级。
     *
     * 与 [allTerms] 的关系是纯过滤（[availableTermsOf]），两个方法的存在只为让调用方
     * 在"单校区命令路径"上少写一行过滤。
     */
    fun availableTerms(campusId: Long?): List<ClazzTermSnapshot>

    /**
     * **全租户**学期（不分 scope、两种类型都在内）。
     *
     * 读侧列表页会跨校区，每个班按自己的校区取可用集合 ⇒ 一次取回全量后在内存里分组，
     * 做到"一页只查一次学期"。
     */
    fun allTerms(): List<ClazzTermSnapshot>
}

/**
 * 班级跨聚合规则查询端口（OC5/OC6 展示名查重、OC7 结班守卫、T13 学段冻结）。
 *
 * ⚠️ **不要把它实现成第二套查询**：[hasActiveMembers] 在 V4 里等价于
 * `EnrollmentPort.countActiveStudents(clazzId, asOfDate) > 0`，域内门面**只做委派**
 * （org 不得直接依赖 enrollment，实现见 `infrastructure` 的规则查询服务）。
 * P3 交付 enrollment 之前，委派到的是恒返回 0 的宽松实现 ⇒ 保守地"无人"，这是**正确**的
 * 方向（结班守卫少拦一次，好过凭空拦住结班）。
 */
interface ClazzRuleQueryPort {

    /**
     * 班级在 [asOfDate] **那一天**是否还有有效学生归属；结班前必须为 false。
     *
     * 结班守卫传的是 `CloseClazzCmd.closeDate`（**不是"今天"**）：学期结束后归属关系仍是开放的
     * （`validTo = null`），若按"今天还有没有开放关系"来问，设了 `endTermId` 的班永远结不掉（D8 死锁）。
     * 问 `closeDate` 那天，越过班级生效结束日就是"无人"，门才能关上。
     *
     * P3 之前恒 false（委派给 `EnrollmentPort` 的宽松实现）。
     */
    fun hasActiveMembers(clazzId: Long, asOfDate: LocalDate): Boolean

    /**
     * 某校区在**目标学期的在读集合**里，是否已存在同一个派生展示名（§4.3 不变量 6）。
     *
     * 口径（**派生规则，不是 DB 约束**——`t_clazz` 刻意没有 name 唯一键）：
     * 取该校区在目标学期"在读"（`startTerm ≤ 目标学期 ≤ endTerm?`，`endTerm` 为空视为开放）
     * 的全部班级，比较各自**在该学期的派生展示名**。
     *
     * 这样能提前拦住"远期撞名"：2025 起始的小班「太阳班」与 2027 起始的大班「太阳班」
     * 在 2027 学期同为「大班·太阳班」，建后者时即被拒（前者 `endTermId` 为空、2027 仍在读）。
     * 非升级制下它等价于"同校区同学期不得同名"。
     *
     * @param displayName 待校验的展示名（调用方按自己的目标学期算好）
     * @param targetTermId 目标学期；建班 = `startTermId`，改名 = 该班自己的 `startTermId`
     * @param excludeClazzId 改名时排除自己
     */
    fun existsDisplayNameConflict(
        campusId: Long,
        displayName: String,
        targetTermId: Long,
        excludeClazzId: Long? = null,
    ): Boolean

    /**
     * 该校区下是否存在**任何**非删除班级（**含已结班的历史班级**）。
     *
     * T13 改学段的冻结守卫用它：学段决定历史班级派生年级的取数域，换学段会**重新解释**历史
     * （见 `CampusStageFrozenException`），因此判定条件刻意不是"有没有在读班级"。
     */
    fun hasAnyClazz(campusId: Long): Boolean
}

/**
 * 校区读端口（OC5/OC6 的存在性与年级域校验）。
 *
 * [stageOf] 允许返回 `null`：本列引入之前的**存量校区确实"学段未设置"**，读侧原样返回
 * `null`、**不用哨兵值填充**——填一个假学段会让年级校验按错的年级域放行。
 */
interface CampusQueryPort {

    /** 校区是否存在（且类型确实是 `CAMPUS`）。 */
    fun exists(campusId: Long): Boolean

    /** 校区学段；存量校区为 `null`。 */
    fun stageOf(campusId: Long): SchoolStage?

    /**
     * 校区名称，读侧 `campusName` 用；节点不存在（或已被逻辑删除）为 `null`。
     *
     * 与 [stageOf] 一样**原样返回**：读侧不因为拿不到名字就把整行藏掉——列表里少个名字
     * 比少一行班级轻，前端还有 `campusId` 可用。
     */
    fun nameOf(campusId: Long): String?
}

/**
 * 班级编号发放端口（服务端生成，**不可由客户端给**）。
 *
 * ## 编号沿用分层十进制（2026-10 口径）
 *
 * `clazzId = 校区 id × 100000 + 下级序号(5)`，序号取自
 * `OrgNumberSequencePort.nextSubSequence(tenantId, campusId)`——**与部门共用校区的下级序号空间**
 * （同一校区里部门拿 `00001`、班级拿 `00002`）。两条理由：
 *
 * 1. V4 占用 v2 的 `t_clazz` 与 `/api/org/clazzes`，v2 就是这套 17 位编号：
 *    换号会让**同一个班级在历史数据里有两个 id**；
 * 2. "编号一眼看出归属"是**用户可见性质**（`1000001 00002 00002` 直接读出"租户-校区-下级"），
 *    雪花 id 会丢掉它。
 *
 * **回归断言在 `EndToEndSmokeIT`**（`clazzId == campusId × 100000 + 2`，见 README §11.2-P2-3c）：
 * 谁改发号机制，那条会红。
 */
fun interface ClazzIdGenerator {

    /** 发放某校区下的下一个班级 id。 */
    fun next(tenantId: Long, campusId: Long): Long
}

/** 班级聚合写端口（命令路径）。实现必须保证租户隔离，并在同一事务内持久化聚合。 */
interface ClazzRepository {

    /** 按 id 加载聚合；不存在返回 `null`。 */
    fun findById(clazzId: Long): Clazz?

    /** 保存聚合（区分插入与更新），成功后由实现推进乐观锁版本。 */
    fun save(clazz: Clazz)
}
