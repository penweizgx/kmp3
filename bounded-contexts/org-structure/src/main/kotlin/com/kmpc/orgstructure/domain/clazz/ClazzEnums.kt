package com.kmpc.orgstructure.domain.clazz

/**
 * 学期类型（**班级域视角**的取值，V4 单层班级模型）。
 *
 * 与学期聚合（`domain.clazz.AcademicTermType`）是**同一枚事实的两种呈现**：这里只回答
 * 班级派生真正关心的一个问题——"这个学期占不占升级轴"，因此刻意不复用学期侧的类型：
 * 班级域不该因为学期侧将来多出一个值（如"假期型"）就跟着改。
 *
 * - [PROMOTION] 升级型：有 `year` / `ordinalInYear`，占升级轴。升级制班级的 `startTermId`
 *   必须是它（§4.3 不变量 9）；派生年级只认这种学期当锚点。
 * - [FREE] 自由型：集训、暑期班。**不占号**，因此"插入它"不会让年级跳级（§5.1）；
 *   它可以当 `endTermId`（结束语义只用它的 `toDate`）。
 */
enum class ClazzTermType {
    /** 升级型学期：占升级轴号，可作升级制班级的起始学期与年级锚点。 */
    PROMOTION,

    /** 自由型学期：不占号，插入不改变任何班级的派生年级。 */
    FREE,
    ;

    /** 是否占升级轴（只有升级型有 `year` / `ordinalInYear`）。 */
    val isPromotion: Boolean get() = this == PROMOTION

    companion object {
        /** 按落库/传输值解析；未知值返回 `null`（读侧容错，不抛异常）。 */
        fun of(value: String?): ClazzTermType? =
            entries.firstOrNull { it.name.equals(value?.trim(), ignoreCase = true) }
    }
}

/**
 * 班级的**时间状态**：`PLANNED` / `ACTIVE` / `ENDED`（读侧派生，**不落库**）。
 *
 * ## 为什么它不是聚合状态
 *
 * 它随"今天是哪天"变化，而聚合状态只在命令发生时改变。把随日历变化的东西写进聚合，
 * 就必须有定时任务去改它，于是"谁来改、跨租户怎么改、漏跑一次怎么办"全成了问题——
 * v3 的 `ClazzPeriodStatus.ACTIVE` 正是这样一个"枚举里有值、没有代码路径会赋它"的死值。
 * 因此 V4 的持久状态只有 `ACTIVE` / `CLOSED` 两态（[com.kmpc.contracts.vo.ClazzStatus]），
 * 时间语义一律由本枚举在读侧表达。
 *
 * ## 边界口径（§4.3）
 *
 * - [PLANNED]：今天早于起始学期 `fromDate`（"还没开学"，如提前建好的下学期班级）；
 * - [ENDED]：**只在 `endTermId` 已设定且已过期**时出现（`toDate < 今天`）。
 *   `endTermId` 为空的长期班在结班之前**恒为 [ACTIVE]**——它每个学期都在读，
 *   这是升级制班级的常态，不是缺陷；
 * - 其余为 [ACTIVE]。
 */
enum class ClazzTimeStatus {
    /** 未开始：今天早于起始学期开始日。 */
    PLANNED,

    /** 在读：已开始且（未设结束学期 或 结束学期未过期）。 */
    ACTIVE,

    /** 已结束：结束学期已设定且其 `toDate` 已过。 */
    ENDED,
    ;

    companion object {
        /** 按传输值解析（T7 的 `timeStatus` 筛选项）；未知值返回 `null`。 */
        fun of(value: String?): ClazzTimeStatus? =
            entries.firstOrNull { it.name.equals(value?.trim(), ignoreCase = true) }
    }
}
