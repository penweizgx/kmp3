package com.kmpc.staffing.domain.employee

import com.kmpc.contracts.vo.TeachingType
import com.kmpc.platform.domain.requireInvariant
import java.time.LocalDate

/**
 * 班级任教段（值对象，Employee 聚合内实体）。
 *
 * ## 为什么是"段"而不是"关系"
 *
 * 需求要的是"反映员工什么时间段在该班级"——问的是**历史**，不是当前状态。
 * 因此任教记录带 `[fromDate, endDate]`，`endDate == null` 表示**开放段**（仍在任），
 * 解除任教是"把开放段截断到某一天"，而不是删掉这行（删了就答不出"他曾经带过这个班"）。
 *
 * ## 与 v2 的 `clazzIds` 的关系
 *
 * v2 的 `Employee.clazzIds: Set<Long>` 是这个值对象的**退化形态**：只有班级 id，
 * 没有类型、没有时间段。它答不出"什么时候"与"以什么身份"，
 * 而这两件事恰好是本次需求的核心，因此整体取代。
 *
 * ## 不变量（由 [Employee] 的方法守卫，不在本类）
 *
 * - 同一 `(clazzId, type)` **至多一条开放段**（数据库侧还有唯一索引兜底，见 `t_employee_teaching`）；
 * - `fromDate <= endDate`（若有 endDate）。
 *
 * 这两条都需要看到**同聚合内的其他段**，因此放在聚合方法里而不是本类的 `init`。
 */
data class TeachingAssignment(
    /** 班级 id（17 位：单位 id + 下级序号）。**可以跨校区**，不受员工所属单位约束。 */
    val clazzId: Long,
    /** 任教类型（班主任 / 普通老师 / 生活老师）。 */
    val type: TeachingType,
    /** 任教起始日期。 */
    val fromDate: LocalDate,
    /** 任教结束日期；`null` = 开放段（仍在任）。 */
    val endDate: LocalDate? = null,
) {

    /** 是否是开放段（仍在任）。 */
    val isOpen: Boolean get() = endDate == null

    init {
        requireInvariant(clazzId > 0, "任教段必须指向一个班级，实际 clazzId=$clazzId")
        endDate?.let {
            requireInvariant(
                !it.isBefore(fromDate),
                "任教结束日期不得早于起始日期（from=$fromDate，end=$it）",
            )
        }
    }

    /**
     * 截断到指定日期（解除任教）。
     *
     * `endDate` 传 null 是**调用方的错误**（那等于"解除到无限期"，与解除矛盾），
     * 因此不接受可空参数——让编译期挡住这类误用。
     */
    fun truncatedTo(date: LocalDate): TeachingAssignment {
        requireInvariant(isOpen, "只有开放段才能截断（clazzId=$clazzId，type=$type，end=$endDate）")
        requireInvariant(
            !date.isBefore(fromDate),
            "截断日期不得早于任教起始日期（from=$fromDate，截断到 $date）",
        )
        return copy(endDate = date)
    }
}
