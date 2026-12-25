package com.kmpc.contracts.port

import com.kmpc.contracts.vo.TeachingType
import java.time.LocalDate

/*
 * ── Phase 0.7 的「mock 前沿」端口 ─────────────────────────────────────────────
 *
 * 这两个端口的**供应方**在 Phase 3（enrollment / staffing），而消费方在 Phase 0.7
 * 就已交付——所以它们在 Phase 0.7~2 期间只能以 mock/stub 实现。
 *
 * 这正是「阶段顺序反着走」（先下游后上游）的代价，必须登记在
 * REFACTORING_PLAN §七 第 4 张「基座依赖表」里，否则 mock 会静默留到上线（风险 R11）。
 *
 * mock 的纪律：stub 必须**显式失败**（抛异常并指明供应方与所属阶段），
 * 不能返回 `false`/空集合这类"看起来像正常答案"的默认值——后者会让
 * "教师校验没做"伪装成"校验通过"，把缺功能变成静默的数据错误。
 *
 * ⚠️ `StaffingValidationPort` 的供应方**已上线**（Phase 0.7.8，见
 * `StaffingValidationAdapter`）；`EnrollmentPort` 仍待 Phase 3。
 */

/**
 * 任教校验与分配端口（org-structure 的客户方-供应方契约 C3/C4，staffing 供应）。
 *
 * 消费方 org-structure：C3 开班指定班主任与任课教师（**同事务**经本端口分配）；
 * C4 班级改名改容量时教师差量走本端口（其发 `Teaching*` 事件）。
 *
 * ## 签名变更（2026-09-22，破坏性）
 *
 * 旧签名 `assignTeaching(clazzId, headTeacherId, teacherIds, fromDate)` 把教师分成
 * "一个班主任 + 一批任课"，而 v3 的任教模型是**带类型的段**（班主任/普通老师/生活老师）。
 * 旧签名还带一个**语义缺陷**：C4 改班时若只传部分教师，实现会把它当成全量
 * （`teacherIds ?: emptyList()`），于是"改班没提到的人"会被静默解除。
 * 新签名要求调用方给出**本次要生效的完整任教清单**，差量由 staffing 侧计算。
 *
 * Phase 0.7 状态：**已由 staffing 的真实实现接管**（`StaffingValidationAdapter`）。
 */
interface StaffingValidationPort {

    /** 校验这批 id 都是**在职**员工（R4：开班必填班主任，须为在职员工）。返回不合法清单（员工 id）。 */
    fun validateTeachers(teacherIds: Collection<Long>): List<Long>

    /**
     * 分配任教（开班/改班时指定该班的教师名单）。
     *
     * 与 `ClazzFactory.open` 在**同一事务**内完成：班级已开但教师未分配，
     * 会产生"没人教却能点名"的中间状态（R4 边界）。
     *
     * ## 语义：**按类型的全量清单**（不是差量）
     *
     * [spec] 里每个**非 null** 的名单都是"该类型本次应当有的完整名单"：
     * 清单里有而库里没有的 → 新增（E8）；库里有而清单里没有的 → 解除（E9）。
     * 因此调用方**必须**在改班时给出完整名单——只传变更部分会把其他人全部解除
     * （旧签名正是这么做的：`teacherIds ?: emptyList()` 把"没传"当成"清空"）。
     *
     * `null` 表示"本次不动这一类"，空列表表示"清空这一类"——两者的区别是刻意的，
     * 合并会让"只改班主任"的请求顺手把所有任课老师解除掉。
     *
     * @param campusId 班级所属校区（供应方写读模型冗余列用；也是跨校区任教的记录依据）
     * @param spec 本次生效的任教名单（按类型，null = 不调整）
     * @param fromDate 新增任教段的起始日期
     */
    fun assignTeaching(
        clazzId: Long,
        campusId: Long,
        spec: ClazzTeachingSpec,
        fromDate: LocalDate,
    )
}

/**
 * 班级任教名单（按类型，`null` = 本次不调整该类）。
 *
 * ## 为什么不是 `Collection<TeachingAssignmentRef>`
 *
 * 一开始想用"一个扁平清单"，但 `ModifyClazzCmd` 的字段语义是**可空 = 不调整**
 * （只改班主任时不该动任课老师），而扁平清单表达不了"这一类我不动"——
 * 要么把 null 当空清单（静默解除一批人），要么逼 org 去读 staffing 的当前名单
 * （那是跨上下文直读别人的数据，比这更糟）。
 *
 * 三类名单各自可空，语义与 `ModifyClazzCmd` 一一对应，调用点不必做转换。
 */
data class ClazzTeachingSpec(
    /** 班主任 id；null = 本次不调整班主任。 */
    val headTeacherId: Long? = null,
    /** 任课教师**完整名单**；null = 本次不调整任课教师，空列表 = 清空。 */
    val teacherIds: Collection<Long>? = null,
    /** 生活老师**完整名单**；null = 本次不调整生活老师，空列表 = 清空。 */
    val lifeTeacherIds: Collection<Long>? = null,
) {
    /** 三类名单全部为 null（什么都没指定）时无需调用端口。 */
    val isEmpty: Boolean
        get() = headTeacherId == null && teacherIds == null && lifeTeacherIds == null

    /** 展平成任教清单（供应方按类型分别做差量，因此这里保留类型信息）。 */
    fun flattened(): List<TeachingAssignmentRef> = buildList {
        headTeacherId?.let { add(TeachingAssignmentRef(it, TeachingType.HEAD_TEACHER)) }
        teacherIds?.forEach { add(TeachingAssignmentRef(it, TeachingType.TEACHER)) }
        lifeTeacherIds?.forEach { add(TeachingAssignmentRef(it, TeachingType.LIFE_TEACHER)) }
    }.distinct()
}

/**
 * 任教清单的一项（员工 + 类型）。
 *
 * 单独成类型而不是 `Pair<Long, TeachingType>`：调用点读起来是
 * `TeachingAssignmentRef(employeeId, HEAD_TEACHER)`，而 `Pair` 要靠位置猜。
 */
data class TeachingAssignmentRef(
    /** 员工 id。 */
    val employeeId: Long,
    /** 任教类型（班主任 / 普通老师 / 生活老师）。 */
    val type: TeachingType,
)

/**
 * 在读学生计数端口（org-structure 消费，enrollment 供应），用于结班前置校验与容量校验。
 * 必须显式传入 [asOfDate] 的原因、计数口径及 mock 状态见 `docs/backend/design-notes/contracts.md` §1.4。
 */
interface EnrollmentPort {

    /**
     * 某班在 [asOfDate] **那一天**的有效在读学生数；结班前置必须为 0。
     *
     * @param clazzId 班级 id（消费方须先确认该班存在）。
     * @param asOfDate 计数口径日（业务日，不是"今天"）——结班传 `closeDate`，容量校验传归属生效日。
     */
    fun countActiveStudents(clazzId: Long, asOfDate: LocalDate): Long
}

