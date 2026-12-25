package com.kmpc.enrollment.domain.membership

/**
 * 归属类型（`ClazzMembership` 的第二个维度）。
 *
 * ## 只有两个值，且**必须由调用方显式传入**
 *
 * | 取值 | 含义 | 重叠规则 |
 * |---|---|---|
 * | [PRIMARY] | 主班 / 学籍班（一个学生在同一时段只能有一个） | 同一学生同一 `PRIMARY` 时段**不得重叠** |
 * | [AUXILIARY] | 辅助班（兴趣班、辅导班） | 可与 `PRIMARY` 及别的 `AUXILIARY` 重叠，但**同一班级不得重复重叠** |
 *
 * 刻意**不推导**：v4 裁决"`membershipType` 显式传入"
 * （`docs/ddd-modeling-v4/enrollment/PLAN.md` §4.3 EC2）。
 * "只有一条归属时它就是主班"这类推导看着方便，实际会在第二次入班时静默改语义——
 * 于是同一份请求在不同数据状态下产生不同的业务含义，事后无法从请求体复原。
 *
 * 枚举名是**落库与契约的一部分**（`t_clazz_membership.membership_type`、REST 请求体的
 * `membershipType`）；改名等于破坏既有数据与前端，需要迁移而不是重构。
 */
enum class MembershipType {

    /** 主班 / 学籍班：一个学生在同一时段只能有一个（不变量 ②）。 */
    PRIMARY,

    /** 辅助班（兴趣班、辅导班）：可与主班重叠，但同一班级不得重复重叠。 */
    AUXILIARY,
    ;

    /** 是否主班。判"主班重叠"只认 [PRIMARY]。 */
    val isPrimary: Boolean get() = this == PRIMARY
}
