package com.kmpc.enrollment.it

import com.kmpc.contracts.port.ClazzQueryPort
import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.contracts.vo.ClazzBrief
import com.kmpc.contracts.vo.ClazzStatus
import com.kmpc.contracts.vo.ClazzTermDerivation
import com.kmpc.contracts.vo.ClazzTermSpan
import com.kmpc.contracts.vo.ClazzTermRef
import com.kmpc.contracts.vo.ClazzType
import com.kmpc.contracts.vo.SchoolStage
import java.time.LocalDate
import java.util.concurrent.ConcurrentHashMap

/**
 * enrollment 集成测试用到的**外部上下文替身**。
 *
 * ## 纪律：替身只回答事实，不含业务规则
 *
 * [InMemoryClazzQueryPort] 回答"这个班级存不存在、结没结班、在读期是哪两天、容量多少"，
 * 这些是**事实**。至于"已结班的班级能不能入班"、"入班日期落在在读期之外怎么办"，
 * 那是被测代码（`ClazzMembershipCommandHandler`）的判断——替身里写一遍就变成了
 * "用实现验证实现"，测试会在两处同时错。
 *
 * ## 为什么本模块的 IT 不引别的上下文模块
 *
 * 真实组合（org 的 `OhsPortAdapters` 供给 `ClazzQueryPort`、真库里的 `t_academic_term`）
 * 由组合根的端到端 IT 证明。这里引真实实现会让本模块的单测依赖另一个上下文的迁移脚本
 * 与测试基座，失败时也分不清是"enrollment 的守卫错了"还是"org 的适配器接错了"。
 *
 * 范式与 staffing 的 `it/TestSuppliers.kt` 一致（同一套取舍，两个上下文各写一份）。
 */
class InMemoryClazzQueryPort : ClazzQueryPort {

    private val clazzes = ConcurrentHashMap<Long, ClazzFixture>()

    /**
     * 已登记的学期（`resolveClazzTerm` 的数据源）。
     *
     * 只登记 id 与起止日——**学期类型（升级型/自由型）刻意不进替身**：四级降级里
     * "同一天落进多个学期时优先升级型"是 org 侧的解析规则，替身复刻一遍就等于
     * "用实现验证实现"。本模块的名册用例只需要"某个日期落在哪个学期"这一个事实，
     * 复杂降级由 org 自己的用例与组合根端到端 IT 证明（见类 KDoc）。
     */
    private val terms = ConcurrentHashMap<Long, ClazzTermRef>()

    /** 显式登记的派生值（见 [putDerivation]）。 */
    private val derivations = ConcurrentHashMap<Long, ClazzTermDerivation>()

    /**
     * 显式登记的**逐学期展开段**（`clazzTermSpans` 的数据源，见 [putTermSpan]）。
     *
     * 与 [terms] 同一取舍：替身只回答"这个班在这个学期被登记成了什么"，
     * **不**实现年级策略、**不**按学期类型（升级型/自由型）与在读期筛选——
     * 那三条都是 org 侧的展开规则（`ClazzGradePolicy` + `isInReadingAt`），
     * 由 org 自己的 IT 与组合根端到端 IT 证明。替身里复刻一遍 = 用实现验证实现。
     */
    private val termSpans = ConcurrentHashMap<Long, MutableList<ClazzTermSpan>>()

    /**
     * `clazzBriefs` 被调用的次数（[clear] 归零）。
     *
     * 存在的唯一理由：端点 62 的性能硬口径（设计文档 §3.3）要求"一次请求内班级快照与学期段
     * **各只批量取一次**"，而替身里逐行调用与批量调用**看起来结果一样**——只有计数能抓出回归
     * （与 staffing 的 `CountingClazzQueryPort` 同一动机，这里并入替身本身）。
     */
    var briefsCalls: Int = 0
        private set

    /** `clazzTermSpans` 被调用的次数（[clear] 归零）。 */
    var termSpanCalls: Int = 0
        private set

    /**
     * 登记一个班级。
     *
     * [effectiveFromDate] / [effectiveToDate] 是**在读期投影**（S0 给 `ClazzBrief` 补的三个字段之二），
     * 由供应方从学期起止日派生：`endTermId` 为空 ⇒ [effectiveToDate] 恒为空（无上界）。
     * 默认给一个固定在读期，是为了让"忘记设在读期"不悄悄变成"入班被 fail-closed 拒绝"
     * 从而把用例的失败原因指错方向——要测在读期，显式传值。
     */
    fun putClazz(
        clazzId: Long,
        campusId: Long,
        name: String,
        displayName: String = name,
        status: ClazzStatus = ClazzStatus.ACTIVE,
        clazzType: ClazzType = ClazzType.NON_PROMOTION,
        startTermId: Long = PLACEHOLDER_START_TERM_ID,
        endTermId: Long? = null,
        capacity: Int? = null,
        campusStage: SchoolStage? = SchoolStage.KINDERGARTEN,
        effectiveFromDate: LocalDate? = PLACEHOLDER_EFFECTIVE_FROM,
        effectiveToDate: LocalDate? = null,
    ) {
        clazzes[clazzId] = ClazzFixture(
            campusId = campusId,
            name = name,
            displayName = displayName,
            status = status,
            clazzType = clazzType,
            startTermId = startTermId,
            endTermId = endTermId,
            capacity = capacity,
            campusStage = campusStage,
            effectiveFromDate = effectiveFromDate,
            effectiveToDate = effectiveToDate,
        )
    }

    /** 登记一个学期（供 [resolveClazzTerm] 解析；名册的横截面要用它的 `toDate`）。 */
    fun putTerm(termId: Long, fromDate: LocalDate, toDate: LocalDate) {
        terms[termId] = ClazzTermRef(termId = termId, fromDate = fromDate, toDate = toDate)
    }

    /** 结班（改事实，不删记录）：让"已结班不得再入班"这条守卫可测。 */
    fun closeClazz(clazzId: Long) {
        clazzes.computeIfPresent(clazzId) { _, it -> it.copy(status = ClazzStatus.CLOSED) }
    }

    /** 修在读期（模拟 org 侧改 `endTermId` 后重新派生）。 */
    fun reviseSession(clazzId: Long, effectiveFromDate: LocalDate?, effectiveToDate: LocalDate?) {
        clazzes.computeIfPresent(clazzId) {
            _, it -> it.copy(effectiveFromDate = effectiveFromDate, effectiveToDate = effectiveToDate)
        }
    }

    /** 逻辑删除班级：让"班级不存在"这条守卫可测。 */
    fun removeClazz(clazzId: Long) {
        clazzes.remove(clazzId)
    }

    /**
     * 清空替身。
     *
     * `@SpringBootTest` 的上下文在**同一测试类内跨用例复用**，而本替身是单例 Bean：
     * 不显式清空，前一个用例登记的班级会漏进下一个用例（与真库分表靠 `@BeforeEach`
     * 清场是同一件事）。
     */
    fun clear() {
        briefsCalls = 0
        termSpanCalls = 0
        clazzes.clear()
        terms.clear()
        derivations.clear()
        termSpans.clear()
    }

    override fun exists(clazzId: Long): Boolean = clazzes.containsKey(clazzId)

    override fun clazzName(clazzId: Long): String? = clazzes[clazzId]?.name

    override fun campusOf(clazzId: Long): Long? = clazzes[clazzId]?.campusId

    override fun clazzType(clazzId: Long): ClazzType? = clazzes[clazzId]?.clazzType

    override fun existsOpen(clazzId: Long): Boolean = clazzes[clazzId]?.status?.isClosed == false

    override fun activeClazzIds(campusId: Long): List<Long> =
        clazzes.filterValues { it.campusId == campusId && !it.status.isClosed }.keys.sorted()

    override fun clazzBriefs(clazzIds: Collection<Long>): List<ClazzBrief> {
        briefsCalls++
        return clazzIds.distinct().mapNotNull { clazzId ->
            clazzes[clazzId]?.let { fixture ->
                ClazzBrief(
                    clazzId = clazzId,
                    campusId = fixture.campusId,
                    name = fixture.name,
                    displayName = fixture.displayName,
                    clazzType = fixture.clazzType,
                    status = fixture.status,
                    startTermId = fixture.startTermId,
                    endTermId = fixture.endTermId,
                    capacity = fixture.capacity,
                    campusStage = fixture.campusStage,
                    effectiveFromDate = fixture.effectiveFromDate,
                    effectiveToDate = fixture.effectiveToDate,
                )
            }
        }
    }

    /**
     * 学期解析（替身版）：显式 [termId] ⇒ 取它（未登记 ⇒ `null`，等价于"学期不存在"）；
     * 否则取覆盖 [asOfDate] 的学期（多个重叠时取起点最晚的那个）；都不覆盖时回退到
     * 该班的起始学期（未登记 ⇒ `null`）。
     *
     * 这里**不**实现"优先升级型"——替身拿不到学期类型（见 [terms] 的 KDoc）。
     * 用例要测的就是"显式学期定横截面 / 按日期解析"两条路径，复杂降级不属于本模块的职责。
     */
    override fun resolveClazzTerm(clazzId: Long, termId: Long?, asOfDate: LocalDate): ClazzTermRef? {
        val fixture = clazzes[clazzId] ?: return null
        if (termId != null) return terms[termId]
        val covering = terms.values.filter { !asOfDate.isBefore(it.fromDate) && !asOfDate.isAfter(it.toDate) }
        if (covering.isNotEmpty()) return covering.maxBy { it.fromDate }
        return terms[fixture.startTermId]
    }

    /**
     * 年级/展示名派生（替身版）：**不实现** `ClazzGradePolicy` 的规则。
     *
     * 升级制年级要"学年差 + 锚点学期 + 校区年级域"三样输入，替身里复刻一遍就是
     * "用实现验证实现"（同 [terms] 的取舍）。因此：
     * - 有显式登记的派生值（[putDerivation]）⇒ 用它；
     * - 否则只回答"班级名 = 展示名、年级未知（`null`）、不告警"，够用例测"逐行组装 + 排序 + 过滤"。
     *
     * 唯一**刻意复刻**的是错误契约：显式 [termId] 未登记 ⇒ 抛 `400 + 20004`
     * （真实供应方由 `ClazzTermNotFoundException` 完成同一件事）。不抛的话，"指定学期不存在"
     * 这条契约在 enrollment 模块里完全失去覆盖——用例会看到一份"按今天解析"的安静降级，
     * 而那正是供应方坚决不做的事。
     */
    override fun clazzTermDerivations(
        clazzIds: Collection<Long>,
        termId: Long?,
        asOfDate: LocalDate,
    ): List<ClazzTermDerivation> {
        if (termId != null && terms[termId] == null) {
            throw BizException(ErrorCode.ACADEMIC_TERM_NOT_FOUND, "学期不存在：termId=$termId")
        }
        return clazzIds.distinct().mapNotNull { clazzId ->
            val fixture = clazzes[clazzId] ?: return@mapNotNull null
            val resolved = resolveClazzTerm(clazzId, termId, asOfDate) ?: return@mapNotNull null
            derivations[clazzId] ?: ClazzTermDerivation(
                clazzId = clazzId,
                resolvedTermId = resolved.termId,
                derivedGrade = null,
                derivedDisplayName = fixture.displayName,
                graduationWarning = false,
                graduationWarningText = null,
            )
        }
    }

    /** 显式登记某个班级的派生值（升级制年级/越界告警等替身算不出来的东西）。 */
    fun putDerivation(derivation: ClazzTermDerivation) {
        derivations[derivation.clazzId] = derivation
    }

    /**
     * 登记某个班级的**一个学期段**（[clazzTermSpans] 的数据源）。
     *
     * 班级侧事实（`campusId`/`clazzName`/`clazzType`/在读期）取自 [putClazz] 已登记的 fixture——
     * 所以必须先 `putClazz` 再 `putTermSpan`，否则这里直接抛，避免"段挂在没登记的班上"
     * 悄悄被供应方丢掉、用例却看到一份"空轨迹"的假通过。
     *
     * [derivedGrade]（年级展示名，如"三年级"）与 [derivedDisplayName]（如"三年级·星光班"）
     * 由用例逐段给定：替身算不出、也不该算（见 [termSpans] 的 KDoc）。
     */
    fun putTermSpan(
        clazzId: Long,
        termId: Long,
        termName: String,
        year: Int?,
        ordinalInYear: Int?,
        termFromDate: LocalDate,
        termToDate: LocalDate,
        derivedGradeLevel: String? = null,
        derivedGrade: String? = null,
        derivedDisplayName: String? = null,
        campusName: String? = null,
        graduationWarning: Boolean = false,
        graduationWarningText: String? = null,
    ) {
        val fixture = checkNotNull(clazzes[clazzId]) { "putTermSpan 之前必须先 putClazz：clazzId=$clazzId" }
        termSpans.computeIfAbsent(clazzId) { mutableListOf() }.add(
            ClazzTermSpan(
                clazzId = clazzId,
                campusId = fixture.campusId,
                campusName = campusName,
                clazzName = fixture.name,
                clazzType = fixture.clazzType,
                effectiveFromDate = fixture.effectiveFromDate,
                effectiveToDate = fixture.effectiveToDate,
                termId = termId,
                termName = termName,
                year = year,
                ordinalInYear = ordinalInYear,
                termFromDate = termFromDate,
                termToDate = termToDate,
                derivedGradeLevel = derivedGradeLevel,
                derivedGrade = derivedGrade,
                derivedDisplayName = derivedDisplayName ?: fixture.displayName,
                graduationWarning = graduationWarning,
                graduationWarningText = graduationWarningText,
            ),
        )
    }

    /**
     * 逐学期展开（替身版）：**只**回答已登记的段，外加契约里的窗口相交与排序。
     *
     * 契约的另外两条出行口径（只展开升级型学期、段必须落在班级在读期内）**刻意不在替身里判定**
     * ——它们是 org 的展开规则，本用例只需要"给定一串段，enrollment 能不能正确相交/截断/排序"。
     * 这两条由 org 侧 IT 与组合根端到端 IT 覆盖。
     */
    override fun clazzTermSpans(
        clazzIds: Collection<Long>,
        from: LocalDate?,
        to: LocalDate?,
    ): List<ClazzTermSpan> {
        termSpanCalls++
        return clazzIds.distinct().flatMap { clazzId ->
            termSpans[clazzId].orEmpty()
                .filter { span -> from == null || !span.termToDate.isBefore(from) }
                .filter { span -> to == null || !span.termFromDate.isAfter(to) }
        }.sortedWith(
            compareBy<ClazzTermSpan> { it.year ?: Int.MAX_VALUE }
                .thenBy { it.ordinalInYear ?: Int.MAX_VALUE }
                .thenBy { it.termId },
        )
    }

    private data class ClazzFixture(
        val campusId: Long,
        val name: String,
        val displayName: String,
        val status: ClazzStatus,
        val clazzType: ClazzType,
        val startTermId: Long,
        val endTermId: Long?,
        val capacity: Int?,
        val campusStage: SchoolStage?,
        val effectiveFromDate: LocalDate?,
        val effectiveToDate: LocalDate?,
    )

    companion object {

        /** 占位学期 id：本替身不查学期表，`startTermId` 只作为回执字段被透传。 */
        const val PLACEHOLDER_START_TERM_ID = 9_000_000_100L

        /** 与 staffing 替身同一天：固定可见的在读期起点。 */
        val PLACEHOLDER_EFFECTIVE_FROM: LocalDate = LocalDate.of(2026, 9, 1)

        /** 常用：学期结束日（`endTermId` 非空时的投影）。 */
        val PLACEHOLDER_EFFECTIVE_TO: LocalDate = LocalDate.of(2027, 2, 5)
    }
}
