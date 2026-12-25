package com.kmpc.orgstructure.domain.clazz

import com.kmpc.contracts.vo.ClazzType
import com.kmpc.contracts.vo.SchoolStage
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * 班级测试的公共夹具（领域单测与处理器单测共用）。
 *
 * 学期快照按真实形态构造：升级型有 `year` / `ordinalInYear`，自由型两者都是 `null`
 * （`t_academic_term` 的两列对自由型就是 `NULL`）。日期用 2026/2027 学年这一组真实边界：
 * 秋季跨日历年（2026-09-01 ~ 2027-02-24）、春季与秋季同学年（year 都是 2026）、
 * 寒假集训落在秋季学期**之内**——这三条正是最容易算错的地方。
 */
internal object ClazzFixtures {

    const val TENANT_ID: Long = 9_000_101L

    /** 校区 id：单位 id = 租户 id × 100000 + 单位序号（校区序号从 2 起，1 留给总部）。 */
    const val CAMPUS_ID: Long = TENANT_ID * 100_000 + 2

    val OPENED_AT: Instant = Instant.parse("2026-09-01T00:00:00Z")

    fun openedAt(date: LocalDate = LocalDate.of(2026, 9, 1)): Instant =
        date.atStartOfDay(java.time.ZoneOffset.UTC).toInstant()

    fun commandId(): UUID = UUID.randomUUID()

    /** 2026 秋季（升级型，学年 2026 第 1 个）：跨日历年，2027-02-24 才结束。 */
    val AUTUMN_2026 = ClazzTermSnapshot(
        termId = 1001L,
        name = "2026 秋季学期",
        campusId = CAMPUS_ID,
        termType = ClazzTermType.PROMOTION,
        year = 2026,
        ordinalInYear = 1,
        fromDate = LocalDate.of(2026, 9, 1),
        toDate = LocalDate.of(2027, 2, 24),
    )

    /** 2027 春季（升级型，学年仍是 2026 第 2 个）：与秋季同学年 ⇒ 学年差不增加。 */
    val SPRING_2027 = ClazzTermSnapshot(
        termId = 1002L,
        name = "2027 春季学期",
        campusId = CAMPUS_ID,
        termType = ClazzTermType.PROMOTION,
        year = 2026,
        ordinalInYear = 2,
        fromDate = LocalDate.of(2027, 3, 1),
        toDate = LocalDate.of(2027, 7, 15),
    )

    /** 2027 秋季（升级型，新学年 2027）：跨到下一学年 ⇒ 学年差 1（升一级）。 */
    val AUTUMN_2027 = ClazzTermSnapshot(
        termId = 1003L,
        name = "2027 秋季学期",
        campusId = CAMPUS_ID,
        termType = ClazzTermType.PROMOTION,
        year = 2027,
        ordinalInYear = 1,
        fromDate = LocalDate.of(2027, 9, 1),
        toDate = LocalDate.of(2028, 2, 24),
    )

    /** 2028 秋季（升级型，学年 2028）：从幼儿园小班起算正好越界。 */
    val AUTUMN_2028 = ClazzTermSnapshot(
        termId = 1004L,
        name = "2028 秋季学期",
        campusId = CAMPUS_ID,
        termType = ClazzTermType.PROMOTION,
        year = 2028,
        ordinalInYear = 1,
        fromDate = LocalDate.of(2028, 9, 1),
        toDate = LocalDate.of(2029, 2, 24),
    )

    /** 寒假集训（自由型，**落在秋季学期之内**）：不占号，年级沿用秋季。 */
    val WINTER_CAMP = ClazzTermSnapshot(
        termId = 1005L,
        name = "2027 寒假集训",
        campusId = CAMPUS_ID,
        termType = ClazzTermType.FREE,
        year = null,
        ordinalInYear = null,
        fromDate = LocalDate.of(2027, 1, 20),
        toDate = LocalDate.of(2027, 2, 5),
    )

    /** 租户级学期（`campusId = null`，物理列哨兵 0）：可用集合 = 本校区级 ∪ 租户级。 */
    val TENANT_LEVEL_TERM = ClazzTermSnapshot(
        termId = 1006L,
        name = "2026 秋季学期（租户级默认）",
        campusId = null,
        termType = ClazzTermType.PROMOTION,
        year = 2026,
        ordinalInYear = 1,
        fromDate = LocalDate.of(2026, 9, 1),
        toDate = LocalDate.of(2027, 2, 24),
    )

    fun allTerms(): List<ClazzTermSnapshot> =
        listOf(AUTUMN_2026, SPRING_2027, AUTUMN_2027, AUTUMN_2028, WINTER_CAMP, TENANT_LEVEL_TERM)

    /**
     * 建一个升级制班级（幼儿园）。
     *
     * @param startGradeLevel 起始年级 code，默认 `K2`（小班）；`K4`（大班）用来构造越界
     */
    fun promotionClazz(
        clazzId: Long = CAMPUS_ID * 100_000 + 2,
        name: String = "太阳班",
        startGradeLevel: String = "K2",
        startTerm: ClazzTermSnapshot = AUTUMN_2026,
        endTerm: ClazzTermSnapshot? = null,
        capacity: Int? = 30,
        campusStage: SchoolStage? = SchoolStage.KINDERGARTEN,
    ): Clazz = Clazz.open(
        clazzId = clazzId,
        tenantId = TENANT_ID,
        campusId = CAMPUS_ID,
        clazzType = ClazzType.PROMOTION,
        name = name,
        startTerm = startTerm,
        endTerm = endTerm,
        startGradeLevel = startGradeLevel,
        gradeLevel = null,
        capacity = capacity,
        campusStage = campusStage,
        openedAt = OPENED_AT,
    )

    /** 建一个非升级制班级（培训机构/提高班），带静态年级标签。 */
    fun nonPromotionClazz(
        clazzId: Long = CAMPUS_ID * 100_000 + 3,
        name: String = "少儿美术班",
        gradeLevel: String? = null,
        startTerm: ClazzTermSnapshot = AUTUMN_2026,
        capacity: Int? = null,
        campusStage: SchoolStage? = SchoolStage.TRAINING,
    ): Clazz = Clazz.open(
        clazzId = clazzId,
        tenantId = TENANT_ID,
        campusId = CAMPUS_ID,
        clazzType = ClazzType.NON_PROMOTION,
        name = name,
        startTerm = startTerm,
        endTerm = null,
        startGradeLevel = null,
        gradeLevel = gradeLevel,
        capacity = capacity,
        campusStage = campusStage,
        openedAt = OPENED_AT,
    )
}
