package com.kmpc.orgstructure.domain.clazz

import com.kmpc.contracts.vo.ClazzType
import com.kmpc.contracts.vo.GradeLevel
import com.kmpc.contracts.vo.SchoolStage
import java.time.LocalDate

/**
 * `ClazzGradePolicy` —— 班级**派生规则**的唯一定义处（§5.1 / §5.2 / §5.3）。
 *
 * **无状态、纯函数、不查库、不读系统时间、不发事件、不落库**：派生结果是"读侧计算值"，
 * 只被两处读取——展示（读模型）与写侧校验（名称/年级域）。因此它放在领域策略里，
 * 而不是聚合字段里：聚合状态只在命令发生时改变，而派生值随"今天是哪天、哪个学期在读"改变
 * （把后者写进聚合就必须有定时任务去改它）。
 *
 * ## 三个方法的职责边界（最容易混的地方）
 *
 * | 方法 | 回答 | 谁在调用 |
 * | --- | --- | --- |
 * | [resolveAcademicYearTerm] | "拿哪个**学年学期**去算年级"（§5.1 第一步） | 读侧装配（先做过学期降级后再调用它） |
 * | [gradeAt] | "在这个学年学期下是哪个年级"（§5.1 第二~四步） | 读侧装配、展示名冲突判定 |
 * | [displayNameAt] | "展示名怎么拼"（§5.2） | 读侧装配、建班/改名的查重 |
 *
 * **本策略不做学期降级**（"今天落在哪个学期、暑假取哪一个"属查询层，见 §5.4）：
 * 它只接受**升级型学年学期**作为 [gradeAt] 的锚点；若入参是自由型，调用方必须先经
 * [resolveAcademicYearTerm] 换算。这样"读侧按哪个学期解释"与"派生怎么算"各自只有一处。
 *
 * `stage = TRAINING` 的校区没有年级域，升级制班级在校验阶段就被拒绝（[Clazz] 的建班守卫），
 * 因此本策略不会被调用；真被调用（年级域为空）只会返回 `null`（越界），不会抛异常。
 */
object ClazzGradePolicy {

    /**
     * `graduationWarning` 的展示文案（§5.4）。
     *
     * 读模型下发的 `graduationWarningText` 就是它——**统一的"应结班"提示**，
     * 不是错误消息：越界班级照样可以查询、可以维护，只是系统提醒"该结班了"。
     */
    const val GRADUATION_WARNING_TEXT: String = "该班已超出年级域，应结班"

    /**
     * 校区学段的年级域；学段未设置（存量校区）或 `TRAINING` ⇒ 空集合。
     *
     * 空集合**不是**"随便什么年级都行"，而是"没有可校验的年级域"：
     * 升级制班级在这个前提下必然被 `20011` 拒绝（见 [Clazz.open]）。
     */
    fun gradeDomainOf(stage: SchoolStage?): List<GradeLevel> = stage?.grades ?: emptyList()

    /**
     * §5.1 第一步：把"目标学期"换成"目标**学年**学期"。
     *
     * - 目标学期是升级型 ⇒ 就是它自己（升级型才有 `year`，才有号可算）；
     * - 目标学期是**自由型**（集训、暑期班）⇒ 取它**之前最近的升级型学期**：自由型不占号，
     *   集训期间年级不变，因此必须沿用上一个学年学期；
     * - 之前一个升级型学期都没有 ⇒ 回退 [startTerm]（该班的起始学期，本身必是升级型）。
     *
     * [terms] 传**该校区可用**的学期集合（`ClazzTermQueryPort.availableTerms`）。
     */
    fun resolveAcademicYearTerm(
        targetTerm: ClazzTermSnapshot,
        terms: List<ClazzTermSnapshot>,
        startTerm: ClazzTermSnapshot,
    ): ClazzTermSnapshot {
        if (targetTerm.isPromotion) {
            return targetTerm
        }
        val anchor = terms
            .filter { it.isPromotion && compareTermOrder(it, targetTerm) < 0 }
            .maxWithOrNull(PROMOTION_ANCHOR_ORDER)
        return anchor ?: startTerm
    }

    /**
     * §5.1 第二~四步：在 [anchorTerm]（**升级型**学年学期）下算出班级的年级。
     *
     * ```text
     * 学年差 = clamp(0, 锚点.year − 起始学期.year)      // year 是人工填的学年标识，与日历年无关
     * 目标序号 = 起始年级.ordinal + 学年差
     * 当前年级 = 年级域中 ordinal == 目标序号 的 GradeLevel
     * ```
     *
     * @return 越界（目标序号不在年级域内）返回 `null` ⇒ 读侧给 `graduationWarning`
     *   （**只提示、不报错、不自动结班**）；非升级制返回静态标签解析出的年级（自由文本时为 `null`）。
     */
    fun gradeAt(
        clazz: Clazz,
        anchorTerm: ClazzTermSnapshot,
        startTerm: ClazzTermSnapshot,
        grades: List<GradeLevel>,
    ): GradeLevel? {
        if (!clazz.clazzType.promotes) {
            // 非升级制的年级只是静态标签，不参与升级（§5.2）；能对上 code 就给出年级对象。
            return clazz.gradeLevel?.let { GradeLevel.of(it) }
        }
        val startGrade = clazz.startGradeLevel?.let { code -> grades.firstOrNull { it.code == code } }
            ?: return null
        val startYear = startTerm.year ?: return null
        val anchorYear = anchorTerm.year ?: return null
        // clamp 的下界是 0：锚点早于起始学期（补录/回溯查询）时按"尚未升级"算，而不是倒退年级。
        val yearDiff = maxOf(0, anchorYear - startYear)
        return grades.firstOrNull { it.ordinal == startGrade.ordinal + yearDiff }
    }

    /**
     * 是否已越界（"应结班"）。**只对升级制成立**：非升级制的年级是静态标签，
     * 它没有"年级域越界"这个概念（培训机构的 `gradeLevel` 本来就是自由文本）。
     */
    fun isGraduated(
        clazz: Clazz,
        anchorTerm: ClazzTermSnapshot,
        startTerm: ClazzTermSnapshot,
        grades: List<GradeLevel>,
    ): Boolean = clazz.clazzType.promotes && gradeAt(clazz, anchorTerm, startTerm, grades) == null

    /**
     * §5.2 展示名：升级制 `"${年级名}·${班级名}"`（"中班·太阳班"），非升级制恒为班级名。
     *
     * [grade] 为 `null`（升级制已越界）时回退成**班级名本身**：越界意味着算不出年级，
     * 而"编一个域内最高年级"会显示成"六年级·太阳班"——那是在骗用户（它其实该结班了），
     * 因此宁可不带年级前缀，把"应结班"交给 `graduationWarning` 表达。
     */
    fun displayNameAt(clazz: Clazz, grade: GradeLevel?): String =
        displayNameOf(clazz.clazzType, clazz.name, grade)

    /**
     * 展示名的**参数化**形式：写侧在做"改名后的展示名查重"时用它——
     * 那一刻聚合里还是旧名字，而查重要比较的是**改完之后**的展示名。
     *
     * 规则与 [displayNameAt] 完全同源（同一句话），避免读侧合成与写侧查重各写一份拼接。
     */
    fun displayNameOf(clazzType: ClazzType, name: String, grade: GradeLevel?): String =
        if (!clazzType.promotes || grade == null) name else "${grade.displayName}·$name"

    /**
     * D5 硬规则：名称是否**包含**本校区年级域内的任何年级名。
     *
     * 升级制班级的展示名会把年级名拼在前面，名字里再带一个就变成"中班·中班太阳班"；
     * 更麻烦的是它会让人误以为"名字里写了年级就等于选定了年级"。因此建班与改名都在写侧直接拒绝。
     *
     * 按**展示名**（"中班"）比对，不按 code（"K3"）：用户写进名字里的是展示名，
     * 挡 code 挡不住真实输入。
     */
    fun containsGradeName(name: String, grades: List<GradeLevel>): Boolean =
        grades.any { name.contains(it.displayName) }

    /**
     * 某班在"目标学期"是否**在读**（§4.3 不变量 6 的口径）：
     * `startTerm ≤ 目标学期 ≤ endTerm?`，`endTerm` 为空视为开放（升级制长期班的常态）。
     *
     * 学期序用 [compareTermOrder]（**以 `fromDate` 为主键**，理由见该函数：自由型学期没有
     * `year`/`ordinalInYear`，按学年排序会把寒假集训算到秋季学期之前）。
     */
    fun isInReadingAt(
        targetTerm: ClazzTermSnapshot,
        startTerm: ClazzTermSnapshot,
        endTerm: ClazzTermSnapshot?,
    ): Boolean =
        compareTermOrder(startTerm, targetTerm) <= 0 &&
            (endTerm == null || compareTermOrder(targetTerm, endTerm) <= 0)

    /**
     * §4.3 读侧派生 `timeStatus`：`PLANNED` / `ACTIVE` / `ENDED`（**不落库**）。
     *
     * `ENDED` **只在结束学期已设定且其 `toDate` 已过**时出现；`endTermId` 为空的长期班
     * 在结班之前恒为 `ACTIVE`——它每个学期都在读，这是升级制班级的常态，不是缺陷。
     * 注意它与持久状态 `status` 是**两个正交的维度**：已结班的班级依然可以有时间状态
     * （结班后 `timeStatus` 照旧按学期算），读侧不要拿它替代 `status`。
     */
    fun timeStatusOf(
        startTerm: ClazzTermSnapshot,
        endTerm: ClazzTermSnapshot?,
        asOfDate: LocalDate,
    ): ClazzTimeStatus = when {
        asOfDate.isBefore(startTerm.fromDate) -> ClazzTimeStatus.PLANNED
        endTerm != null && asOfDate.isAfter(endTerm.toDate) -> ClazzTimeStatus.ENDED
        else -> ClazzTimeStatus.ACTIVE
    }

    /**
     * 升级型锚点的定序：直接复用 [TERM_SELECTION_ORDER]（`fromDate` 优先，同一天开始再按
     * 学年/序号，并**偏好校区级学期**）。与读侧"挑目标学期"共用一份定义——
     * 两处若各写一份，迟早出现"锚点算的是一个学期、展示说的是另一个学期"。
     */
    private val PROMOTION_ANCHOR_ORDER: Comparator<ClazzTermSnapshot> = TERM_SELECTION_ORDER
}
