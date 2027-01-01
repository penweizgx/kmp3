package com.kmpc.orgstructure.domain.clazz

import com.kmpc.contracts.event.ClazzClosedEvt
import com.kmpc.contracts.event.ClazzOpenedEvt
import com.kmpc.contracts.event.ClazzReopenedEvt
import com.kmpc.contracts.event.ClazzRevisedEvt
import com.kmpc.contracts.vo.ClazzStatus
import com.kmpc.contracts.vo.ClazzType
import com.kmpc.contracts.vo.GradeLevel
import com.kmpc.contracts.vo.SchoolStage
import com.kmpc.platform.domain.BaseAggregateRoot
import com.kmpc.platform.domain.requireInvariant
import java.time.Instant
import java.time.LocalDate

/**
 * 班级聚合（V4 单层模型，OC5~OC8 / OE5~OE8）：不存日期，以学期为时间容器，状态机 `ACTIVE ⇄ CLOSED`。
 * `PROMOTION` 年级由读侧按 `ClazzGradePolicy` 派生，`NON_PROMOTION` 仅存静态标签；领域层保持纯 Kotlin。
 * 完整不变量清单见 `docs/backend/design-notes/org-structure.md#clazzkt`。
 */
class Clazz private constructor(
    clazzId: Long,
    /** 归属校区：建班时校验过存在，之后不可改。 */
    val campusId: Long,
    /** 升级制 / 非升级制：决定年级是否派生，建班后不可改。 */
    val clazzType: ClazzType,
    name: String,
    gradeLevel: String?,
    /** 升级制的起始年级（`GradeLevel.code`）；非升级制恒为 `null`。不可改。 */
    val startGradeLevel: String?,
    /** 起始学期：所有类型必填，同时是升级制的年级锚点。不可改。 */
    val startTermId: Long,
    endTermId: Long?,
    status: ClazzStatus,
    closedDate: LocalDate? = null,
    capacity: Int?,
) : BaseAggregateRoot(clazzId) {

    /** 班级名（**自由命名，但升级制不得含年级名**，见 [reasonIfNameRejected]）。 */
    var name: String = name
        private set

    /** 非升级制的静态年级；升级制恒为 `null`（它的年级由派生决定）。 */
    var gradeLevel: String? = gradeLevel
        private set

    /** 结束学期；`null` = 长期存在（升级制常态），**不是**"未定日期"。 */
    var endTermId: Long? = endTermId
        private set

    /** 持久状态：只有 `ACTIVE` / `CLOSED` 两态；时间语义不在这里（见 `ClazzTimeStatus`）。 */
    var status: ClazzStatus = status
        private set

    /** 最近一次结班的业务日期（仅用于展示/归档分组/排序，不参与在读期推导；`ACTIVE` 时恒为 `null`）。 */
    var closedDate: LocalDate? = closedDate
        private set

    /** 容量；`null` = 未设置（人数校验在 enrollment 侧）。 */
    var capacity: Int? = capacity
        private set

    /** 班级 id（聚合标识）。 */
    val clazzId: Long get() = id

    /** 是否已结班。下游前置校验一律用它，**不要**用日期推断"是否已结束"。 */
    val isClosed: Boolean get() = status.isClosed

    companion object {
        /**
         * 班级名长度上限（C18）。**DB 列宽即契约**：`t_clazz.name` 是 `VARCHAR(64)`，
         * 领域层在这里挡住超长值，而不是等 MySQL 抛数据截断（那样既晚又难读）。
         */
        const val MAX_NAME_LENGTH = 64

        /** 非升级制静态年级的长度上限（C18）：`t_clazz.grade_level` 是 `VARCHAR(32)`。 */
        const val MAX_GRADE_LEVEL_LENGTH = 32

        /** 容量下界：`0` 是"0 人班"，没有业务含义 ⇒ 拒绝（C18）。 */
        const val MIN_CAPACITY = 1

        /** 容量上界（C18）。 */
        const val MAX_CAPACITY = 999

        /**
         * OC5 建班。
         *
         * 跨聚合事实由应用层查好后传入（聚合不查库）：[campusStage] 是校区学段（存量校区可能为
         * `null`），[startTerm] / [endTerm] 是学期快照。**年级域直接由 [campusStage] 决定**
         * （`SchoolStage.grades`），于是"年级对不对"与"校区学段是什么"不可能各说各话。
         *
         * @param endTerm 结束学期；`null` = 长期存在。非空时按学期序必须 ≥ [startTerm]
         * @param startGradeLevel 升级制必填且必须落在年级域内（否则 `20011`）
         * @param gradeLevel 非升级制的静态标签；学校类校区上必须落在年级域内（否则 `20011`）
         */
        fun open(
            clazzId: Long,
            tenantId: Long,
            campusId: Long,
            clazzType: ClazzType,
            name: String,
            startTerm: ClazzTermSnapshot,
            endTerm: ClazzTermSnapshot? = null,
            startGradeLevel: String? = null,
            gradeLevel: String? = null,
            capacity: Int? = null,
            campusStage: SchoolStage?,
            openedAt: Instant,
        ): Clazz {
            requireInvariant(tenantId > 0, "班级事件必须带租户 id")
            requireInvariant(clazzId > 0, "班级 id 必须为正")
            requireInvariant(campusId > 0, "班级必须归属一个校区")
            requireClazzRule(startTerm.termId > 0, "班级必须带起始学期")

            val grades = ClazzGradePolicy.gradeDomainOf(campusStage)
            requireNameShape(name = name, clazzType = clazzType, grades = grades)
            requireCapacityInRange(capacity)
            requireGradeLevelShape(
                gradeLevel = gradeLevel,
                clazzType = clazzType,
                campusStage = campusStage,
                grades = grades,
            )
            requireTypeShape(
                clazzType = clazzType,
                startGradeLevel = startGradeLevel,
                startTerm = startTerm,
                campusStage = campusStage,
                grades = grades,
            )
            requireTermOrder(startTerm, endTerm)

            val clazz = Clazz(
                clazzId = clazzId,
                campusId = campusId,
                clazzType = clazzType,
                name = name,
                gradeLevel = gradeLevel,
                startGradeLevel = startGradeLevel,
                startTermId = startTerm.termId,
                endTermId = endTerm?.termId,
                status = ClazzStatus.ACTIVE,
                closedDate = null,
                capacity = capacity,
            )
            clazz.register(
                ClazzOpenedEvt(
                    clazzId = clazzId,
                    tenantId = tenantId,
                    campusId = campusId,
                    clazzType = clazzType,
                    name = name,
                    startTermId = startTerm.termId,
                    startGradeLevel = startGradeLevel,
                    gradeLevel = gradeLevel,
                    endTermId = endTerm?.termId,
                    capacity = capacity,
                    status = ClazzStatus.ACTIVE,
                    openedAt = openedAt,
                ),
            )
            return clazz
        }

        /**
         * 从持久化快照重建聚合。
         *
         * 恢复路径不重放业务校验、不注册领域事件：仓储适配器用它把实体搬回领域层
         * （读侧也因此能复用同一套派生策略，而不必再造一份"只读班级"的表示）。
         */
        fun restore(
            clazzId: Long,
            campusId: Long,
            clazzType: ClazzType,
            name: String,
            gradeLevel: String?,
            startGradeLevel: String?,
            startTermId: Long,
            endTermId: Long?,
            status: ClazzStatus,
            capacity: Int?,
            version: Long = 0,
            closedDate: LocalDate? = null,
        ): Clazz = Clazz(
            clazzId = clazzId,
            campusId = campusId,
            clazzType = clazzType,
            name = name,
            gradeLevel = gradeLevel,
            startGradeLevel = startGradeLevel,
            startTermId = startTermId,
            endTermId = endTermId,
            status = status,
            closedDate = closedDate,
            capacity = capacity,
        ).also { it.restorePersistedVersion(version) }

        private const val FIELD_NAME = "name"
        private const val FIELD_CAPACITY = "capacity"
        private const val FIELD_END_TERM_ID = "endTermId"
        private const val FIELD_GRADE_LEVEL = "gradeLevel"

        /** 名称形状（长度、非空）与 D5（升级制不得含年级名）。 */
        private fun requireNameShape(name: String, clazzType: ClazzType, grades: List<GradeLevel>) {
            requireClazzRule(name.isNotBlank(), "班级名称不能为空")
            requireClazzRule(
                name.length <= MAX_NAME_LENGTH,
                "班级名称长度不能超过 $MAX_NAME_LENGTH 个字符（C18：DB 列宽即契约）",
            )
            if (clazzType.promotes) {
                requireClazzRule(
                    !ClazzGradePolicy.containsGradeName(name, grades),
                    "升级制班级名不得包含年级名（展示名会自动带上年级，如「中班·太阳班」）：$name",
                )
            }
        }

        /** 容量取值域：`null` = 未设置；`0` / 负数 / 超过 999 都无业务含义（C18）。 */
        private fun requireCapacityInRange(capacity: Int?) {
            if (capacity == null) return
            requireClazzRule(
                capacity in MIN_CAPACITY..MAX_CAPACITY,
                "班级容量必须是 $MIN_CAPACITY~$MAX_CAPACITY 之间的整数（null 表示未设置）：$capacity",
            )
        }

        /**
         * 静态年级形状（不变量 3/4）：升级制不得有静态年级；非升级制在学校类校区上必须落在年级域内。
         *
         * 学段未设置（存量校区）时**按自由文本处理**：没有年级域就无从校验，
         * 拒绝会让存量校区连非升级制班级都建不了。升级制没有这个豁免——它必须有域可派生。
         */
        private fun requireGradeLevelShape(
            gradeLevel: String?,
            clazzType: ClazzType,
            campusStage: SchoolStage?,
            grades: List<GradeLevel>,
        ) {
            if (gradeLevel == null) return
            requireClazzRule(
                !clazzType.promotes,
                "升级制班级的年级由「起始年级 + 学年差」派生，不得直接设置 gradeLevel：$gradeLevel",
            )
            requireClazzRule(
                gradeLevel.length <= MAX_GRADE_LEVEL_LENGTH,
                "静态年级长度不能超过 $MAX_GRADE_LEVEL_LENGTH 个字符（C18：培训机构的自由文本）",
            )
            if (campusStage != null && campusStage.hasGradeDomain) {
                requireGradeInDomain(gradeLevel, campusStage, grades, "静态年级")
            }
        }

        /**
         * 类型形状（不变量 2/3/9）：升级制必须有起始年级、必须落在年级域内、
         * 起始学期必须是升级型，且**培训机构校区不得建升级制班级**。
         */
        private fun requireTypeShape(
            clazzType: ClazzType,
            startGradeLevel: String?,
            startTerm: ClazzTermSnapshot,
            campusStage: SchoolStage?,
            grades: List<GradeLevel>,
        ) {
            when (clazzType) {
                ClazzType.PROMOTION -> {
                    requireClazzRule(
                        campusStage != SchoolStage.TRAINING,
                        "培训机构（TRAINING）校区没有年级域，不得创建升级制班级",
                    )
                    requireClazzRule(
                        startTerm.isPromotion,
                        "升级制班级的起始学期必须是升级型学期（它同时是年级锚点）：termId=${startTerm.termId}",
                    )
                    if (startGradeLevel == null) {
                        throw ClazzGradeLevelOutOfDomainException(null, "升级制班级必须给起始年级 startGradeLevel")
                    }
                    if (campusStage == null) {
                        throw ClazzGradeLevelOutOfDomainException(
                            startGradeLevel,
                            "该校区尚未设置学段，无法确定年级域（请先为校区设置学段）",
                        )
                    }
                    requireGradeInDomain(startGradeLevel, campusStage, grades, "起始年级")
                }

                ClazzType.NON_PROMOTION -> requireClazzRule(
                    startGradeLevel == null,
                    "非升级制班级没有起始年级（年级是静态标签 gradeLevel）：$startGradeLevel",
                )
            }
        }

        /** 年级域校验（不变量 4）：不属于该学段 ⇒ `20011`，消息带上可选值供前端定位。 */
        private fun requireGradeInDomain(
            gradeCode: String,
            campusStage: SchoolStage,
            grades: List<GradeLevel>,
            field: String,
        ) {
            val level = GradeLevel.of(gradeCode)
            if (level != null && grades.any { it.code == level.code }) {
                return
            }
            throw ClazzGradeLevelOutOfDomainException(
                gradeCode,
                "$field 必须落在该校区学段的年级域内（学段 ${campusStage.name}，" +
                    "可选 ${grades.joinToString("/") { it.code }}）",
            )
        }

        /** 不变量 1：两个学期都非空时按**学期序** `startTerm ≤ endTerm`。 */
        private fun requireTermOrder(startTerm: ClazzTermSnapshot, endTerm: ClazzTermSnapshot?) {
            if (endTerm == null) return
            requireClazzRule(
                compareTermOrder(startTerm, endTerm) <= 0,
                "结束学期不得早于起始学期：startTermId=${startTerm.termId}，endTermId=${endTerm.termId}",
            )
        }
    }

    /**
     * OC6 修订：改名 / 容量 / 结束学期 / **非升级制的**静态年级。
     *
     * ## 可空字段用**显式清空标志**（§8.1-OC6）
     *
     * Kotlin DTO 里"没传"与"显式传 `null`"无法区分（HTTP 层也一样），因此清空必须另给开关：
     * `null` 一律表示"本次不调整"，要清空就传 `clearEndTermId` / `clearCapacity` / `clearGradeLevel`。
     * 开关与值同时给（`clearX = true` 且 `x != null`）是自相矛盾的请求 ⇒ `90001`。
     *
     * ## 改了不存在的字段会怎样
     *
     * `campusId` / `clazzType` / `startGradeLevel` / `startTermId` **不在参数里**（不变量 8）：
     * 要换校区或换类型，正确做法是**结班 + 新建**，而不是改历史——改历史会让已经发生的归属与任教
     * 指向一个不同的班级。
     *
     * @param startTerm 该班自己的起始学期快照（不可改，只是传进来做"学期序"校验）
     * @return 本次真正变化的字段名集合；空集合 = 无变化（**不发事件**）
     */
    fun revise(
        tenantId: Long,
        startTerm: ClazzTermSnapshot,
        campusStage: SchoolStage?,
        reason: String,
        changedAt: Instant,
        name: String? = null,
        capacity: Int? = null,
        clearCapacity: Boolean = false,
        endTerm: ClazzTermSnapshot? = null,
        clearEndTermId: Boolean = false,
        gradeLevel: String? = null,
        clearGradeLevel: Boolean = false,
    ): Set<String> {
        requireInvariant(tenantId > 0, "班级事件必须带租户 id")
        requireInvariant(reason.isNotBlank(), "班级修订原因不能为空")
        requireClazzRule(!(clearCapacity && capacity != null), "clearCapacity=true 时不能同时提交 capacity")
        requireClazzRule(!(clearEndTermId && endTerm != null), "clearEndTermId=true 时不能同时提交 endTermId")
        requireClazzRule(!(clearGradeLevel && gradeLevel != null), "clearGradeLevel=true 时不能同时提交 gradeLevel")

        val grades = ClazzGradePolicy.gradeDomainOf(campusStage)
        val nextName = name ?: this.name
        requireNameShape(name = nextName, clazzType = clazzType, grades = grades)
        requireCapacityInRange(if (clearCapacity) null else capacity ?: this.capacity)
        requireClazzRule(
            !(clearGradeLevel && clazzType.promotes),
            "升级制班级没有静态年级（年级由起始年级 + 学年差派生），clearGradeLevel 无意义",
        )
        requireGradeLevelShape(
            gradeLevel = if (clearGradeLevel) null else gradeLevel ?: this.gradeLevel,
            clazzType = clazzType,
            campusStage = campusStage,
            grades = grades,
        )
        endTerm?.let { requireTermOrder(startTerm, it) }

        val nextCapacity = if (clearCapacity) null else capacity ?: this.capacity
        val nextEndTermId = if (clearEndTermId) null else endTerm?.termId ?: this.endTermId
        val nextGradeLevel = if (clearGradeLevel) null else gradeLevel ?: this.gradeLevel

        val changedFields = buildSet {
            if (nextName != this@Clazz.name) add(FIELD_NAME)
            if (nextCapacity != this@Clazz.capacity) add(FIELD_CAPACITY)
            if (nextEndTermId != this@Clazz.endTermId) add(FIELD_END_TERM_ID)
            if (nextGradeLevel != this@Clazz.gradeLevel) add(FIELD_GRADE_LEVEL)
        }
        if (changedFields.isEmpty()) {
            return emptySet()
        }

        this.name = nextName
        this.capacity = nextCapacity
        this.endTermId = nextEndTermId
        this.gradeLevel = nextGradeLevel

        register(
            ClazzRevisedEvt(
                clazzId = clazzId,
                tenantId = tenantId,
                campusId = campusId,
                changedFields = changedFields,
                name = nextName,
                gradeLevel = nextGradeLevel,
                endTermId = nextEndTermId,
                capacity = nextCapacity,
                status = status,
                reason = reason,
                changedAt = changedAt,
            ),
        )
        return changedFields
    }

    /**
     * OC7 结班：`ACTIVE` → `CLOSED`。
     *
     * [closeDate] 是**业务日期，只进事件**——V4 的班级表没有任何日期列（C4），
     * 它不会成为聚合字段。可选地同时落一个 [endTerm]（如"集训结束"）。
     *
     * "已有有效归属时不得关闭"不在聚合里：那要问 enrollment（`ClazzRuleQueryPort.hasActiveMembers`），
     * 由应用层在调用本方法**之前**守卫——拒绝必须发生在任何状态变更之前。
     */
    fun close(
        tenantId: Long,
        startTerm: ClazzTermSnapshot,
        closeDate: LocalDate,
        reason: String,
        endTerm: ClazzTermSnapshot? = null,
    ) {
        requireInvariant(tenantId > 0, "班级事件必须带租户 id")
        requireInvariant(reason.isNotBlank(), "结班原因不能为空")
        requireClazzRule(
            status == ClazzStatus.ACTIVE,
            "班级已结班，不得重复结班；若是误结班请使用重开命令更正",
        )
        endTerm?.let { requireTermOrder(startTerm, it) }

        status = ClazzStatus.CLOSED
        this.closedDate = closeDate
        endTerm?.let { this.endTermId = it.termId }

        register(
            ClazzClosedEvt(
                clazzId = clazzId,
                tenantId = tenantId,
                campusId = campusId,
                closedDate = closeDate,
                endTermId = endTermId,
                reason = reason,
            ),
        )
    }

    /**
     * OC8 重开：`CLOSED` → `ACTIVE`，**误结班的唯一更正入口**。
     *
     * ## 无补偿写入（刻意）
     *
     * 重开**不改 [endTermId]、不恢复任何学生归属、不发"修订"事件**：
     *
     * - 改 `endTermId` 属于"修订班级信息"，它有独立命令与独立原因——把两件事塞进一个命令，
     *   事后就没有办法回答"这个结束学期是结班时定的，还是重开时改的"；
     * - 归属的更正（谁被误移出、误毕业）归 enrollment 的域，其命令与审计都在那边。
     *
     * 因此重开只做一件事：把"可招生"这个入口重新打开（同样的守卫会重新跑一遍），
     * 并把这次更正作为事实广播出去（下游据此撤销"整班毕业提案"之类的反应）。
     */
    fun reopen(
        tenantId: Long,
        reason: String,
        reopenedAt: Instant,
    ) {
        requireInvariant(tenantId > 0, "班级事件必须带租户 id")
        requireInvariant(reason.isNotBlank(), "重开原因不能为空")
        requireClazzRule(status == ClazzStatus.CLOSED, "班级未结班，无需重开")

        status = ClazzStatus.ACTIVE
        this.closedDate = null
        register(
            ClazzReopenedEvt(
                clazzId = clazzId,
                tenantId = tenantId,
                campusId = campusId,
                reason = reason,
                reopenedAt = reopenedAt,
            ),
        )
    }

}
