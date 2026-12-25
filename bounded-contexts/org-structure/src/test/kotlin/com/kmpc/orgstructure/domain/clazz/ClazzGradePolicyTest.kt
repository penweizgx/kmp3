package com.kmpc.orgstructure.domain.clazz

import com.kmpc.contracts.vo.ClazzType
import com.kmpc.contracts.vo.GradeLevel
import com.kmpc.contracts.vo.SchoolStage
import com.kmpc.orgstructure.domain.clazz.ClazzFixtures.AUTUMN_2026
import com.kmpc.orgstructure.domain.clazz.ClazzFixtures.AUTUMN_2027
import com.kmpc.orgstructure.domain.clazz.ClazzFixtures.AUTUMN_2028
import com.kmpc.orgstructure.domain.clazz.ClazzFixtures.SPRING_2027
import com.kmpc.orgstructure.domain.clazz.ClazzFixtures.WINTER_CAMP
import com.kmpc.orgstructure.domain.clazz.ClazzFixtures.allTerms
import com.kmpc.orgstructure.domain.clazz.ClazzFixtures.nonPromotionClazz
import com.kmpc.orgstructure.domain.clazz.ClazzFixtures.promotionClazz
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 派生策略 `ClazzGradePolicy`（README §5.1~§5.3）。
 *
 * 三条最关键的边界（本文件的重点）：
 *
 * 1. **域内派生**：同学年的春季学期不升级（`year` 相同 ⇒ 学年差 0），跨到下一学年才升一级；
 * 2. **域外 ⇒ `graduationWarning`**：算出 `null` 而不是"编一个最高年级"，也不是抛异常；
 * 3. **暑假规则**：7 月中~8 月末不在任何学期内 ⇒ 取"上一个已开始的升级型学期"
 *    （而不是下一个），因此暑假里班级**保持**原年级，秋季开学才升级。
 */
class ClazzGradePolicyTest {

    private val kindergarten = SchoolStage.KINDERGARTEN.grades

    // ── 边界 1：域内派生 ─────────────────────────────────────────────────────

    @Test
    fun `同学年的第二个学期不升级`() {
        val clazz = promotionClazz(startGradeLevel = "K2")

        // 2026 秋季（学年 2026 第 1 个）与 2027 春季（学年仍是 2026 第 2 个）：学年差 0。
        assertEquals(
            GradeLevel.K2,
            ClazzGradePolicy.gradeAt(clazz, AUTUMN_2026, AUTUMN_2026, kindergarten),
        )
        assertEquals(
            GradeLevel.K2,
            ClazzGradePolicy.gradeAt(clazz, SPRING_2027, AUTUMN_2026, kindergarten),
        )
        assertEquals("小班", ClazzGradePolicy.gradeAt(clazz, SPRING_2027, AUTUMN_2026, kindergarten)?.displayName)
    }

    @Test
    fun `跨学年升一级且只在本学段年级域内步进`() {
        val clazz = promotionClazz(startGradeLevel = "K2")

        assertEquals(GradeLevel.K3, ClazzGradePolicy.gradeAt(clazz, AUTUMN_2027, AUTUMN_2026, kindergarten))
        assertEquals(GradeLevel.K4, ClazzGradePolicy.gradeAt(clazz, AUTUMN_2028, AUTUMN_2026, kindergarten))
        // 展示名跟着走：K3 = 中班，K4 = 大班。
        assertEquals("中班", ClazzGradePolicy.gradeAt(clazz, AUTUMN_2027, AUTUMN_2026, kindergarten)?.displayName)
        assertEquals("大班", ClazzGradePolicy.gradeAt(clazz, AUTUMN_2028, AUTUMN_2026, kindergarten)?.displayName)
    }

    @Test
    fun `锚点早于起始学期时按尚未升级算不倒推年级`() {
        val clazz = promotionClazz(startGradeLevel = "K3", startTerm = AUTUMN_2027)
        // 补录/回溯：拿 2026 秋季（比起始学期早一个学年）来算，clamp 到 0 ⇒ 仍是起始年级。
        assertEquals(GradeLevel.K3, ClazzGradePolicy.gradeAt(clazz, AUTUMN_2026, AUTUMN_2027, kindergarten))
    }

    @Test
    fun `起始学期没有学年号时算不出年级`() {
        val clazz = promotionClazz(startGradeLevel = "K2")
        // 自由型学期没有 year（集训班用它当起始学期是不可能发生的，这里钉住"算不出就返回 null"）。
        assertNull(ClazzGradePolicy.gradeAt(clazz, WINTER_CAMP, WINTER_CAMP, kindergarten))
    }

    // ── 边界 2：域外 ⇒ graduationWarning ─────────────────────────────────────

    @Test
    fun `超出年级域返回 null 而不是编造最高年级`() {
        val clazz = promotionClazz(startGradeLevel = "K4") // 大班，幼儿园最高年级

        // 2027 秋季：K4 + 1 = 序号 5 ⇒ 幼儿园年级域（1~4）里没有 ⇒ 越界。
        assertNull(ClazzGradePolicy.gradeAt(clazz, AUTUMN_2027, AUTUMN_2026, kindergarten))
        assertTrue(ClazzGradePolicy.isGraduated(clazz, AUTUMN_2027, AUTUMN_2026, kindergarten))
        // 越界前不提示。
        assertFalse(ClazzGradePolicy.isGraduated(clazz, AUTUMN_2026, AUTUMN_2026, kindergarten))
        assertEquals(GradeLevel.K4, ClazzGradePolicy.gradeAt(clazz, AUTUMN_2026, AUTUMN_2026, kindergarten))
    }

    @Test
    fun `越界时展示名回退为班级名而不带年级前缀`() {
        val clazz = promotionClazz(name = "太阳班", startGradeLevel = "K4")
        val grade = ClazzGradePolicy.gradeAt(clazz, AUTUMN_2027, AUTUMN_2026, kindergarten)

        assertNull(grade)
        assertEquals("太阳班", ClazzGradePolicy.displayNameAt(clazz, grade))
        // 域内时带前缀。
        assertEquals(
            "大班·太阳班",
            ClazzGradePolicy.displayNameAt(clazz, ClazzGradePolicy.gradeAt(clazz, AUTUMN_2026, AUTUMN_2026, kindergarten)),
        )
        assertEquals("该班已超出年级域，应结班", ClazzGradePolicy.GRADUATION_WARNING_TEXT)
    }

    @Test
    fun `非升级制没有越界概念且展示名恒为班级名`() {
        val clazz = nonPromotionClazz(name = "少儿美术班", gradeLevel = "三年级数学")
        assertFalse(ClazzGradePolicy.isGraduated(clazz, AUTUMN_2028, AUTUMN_2026, kindergarten))
        assertEquals("少儿美术班", ClazzGradePolicy.displayNameAt(clazz, null))
        // 能对上 code 时给出年级对象，对不上（自由文本）就是 null。
        assertEquals(
            GradeLevel.P3,
            ClazzGradePolicy.gradeAt(nonPromotionClazz(gradeLevel = "P3"), AUTUMN_2026, AUTUMN_2026, kindergarten),
        )
        assertNull(ClazzGradePolicy.gradeAt(clazz, AUTUMN_2026, AUTUMN_2026, kindergarten))
    }

    @Test
    fun `培训机构校区没有年级域因而任何年级都越界`() {
        val clazz = promotionClazz(startGradeLevel = "K2")
        assertTrue(ClazzGradePolicy.gradeDomainOf(SchoolStage.TRAINING).isEmpty())
        assertNull(ClazzGradePolicy.gradeAt(clazz, AUTUMN_2026, AUTUMN_2026, emptyList()))
        assertTrue(ClazzGradePolicy.isGraduated(clazz, AUTUMN_2026, AUTUMN_2026, emptyList()))
    }

    // ── 边界 3：暑假规则（自由型学期作为目标学期） ────────────────────────────
    //
    // "今天落在哪个学期、暑假取哪一个"属查询层（§5.4），因此降级本身的用例在
    // `application/clazz/ClazzQueriesTest`（`resolveTargetTerm` 四级降级）；本文件只钉
    // 策略自己的边界：拿到**自由型**目标学期时怎么换算学年学期（集训期间不升级）。

    @Test
    fun `自由型目标学期先换算成它之前最近的升级型学期`() {
        val clazz = promotionClazz(startGradeLevel = "K2")

        // 寒假集训（2027-01-20~02-05）落在 2026 秋季学期**之内**：集训期间年级不变。
        val anchor = ClazzGradePolicy.resolveAcademicYearTerm(WINTER_CAMP, allTerms(), AUTUMN_2026)
        assertEquals(AUTUMN_2026.termId, anchor.termId)
        assertEquals(GradeLevel.K2, ClazzGradePolicy.gradeAt(clazz, anchor, AUTUMN_2026, kindergarten))

        // 目标学期本身是升级型时就是它自己。
        assertEquals(
            AUTUMN_2027.termId,
            ClazzGradePolicy.resolveAcademicYearTerm(AUTUMN_2027, allTerms(), AUTUMN_2026).termId,
        )
    }

    @Test
    fun `目标学期是自由型且之前没有升级型学期时回退起始学期`() {
        // 只有一个自由型学期可用：换算不出来 ⇒ 回退该班的起始学期（它本身必是升级型）。
        val anchor = ClazzGradePolicy.resolveAcademicYearTerm(WINTER_CAMP, listOf(WINTER_CAMP), AUTUMN_2026)
        assertEquals(AUTUMN_2026.termId, anchor.termId)
    }

    // ── D5：名称不得含年级名 ─────────────────────────────────────────────────

    @Test
    fun `按展示名检测名称里的年级名`() {
        assertTrue(ClazzGradePolicy.containsGradeName("中班太阳班", kindergarten))
        assertTrue(ClazzGradePolicy.containsGradeName("太阳班大班", kindergarten))
        assertTrue(ClazzGradePolicy.containsGradeName("托班", kindergarten))
        // code 不算（用户写进名字里的是展示名）。
        assertFalse(ClazzGradePolicy.containsGradeName("K3太阳班", kindergarten))
        // 小学年级名不会在幼儿园名称里命中。
        assertFalse(ClazzGradePolicy.containsGradeName("中班太阳班", SchoolStage.PRIMARY.grades))
    }

    // ── 在读期与时间状态 ─────────────────────────────────────────────────────

    @Test
    fun `在读期按学期序闭区间判定且结束学期为空视为开放`() {
        assertTrue(ClazzGradePolicy.isInReadingAt(AUTUMN_2026, AUTUMN_2026, null))
        assertTrue(ClazzGradePolicy.isInReadingAt(AUTUMN_2028, AUTUMN_2026, null))
        assertTrue(ClazzGradePolicy.isInReadingAt(AUTUMN_2027, AUTUMN_2026, AUTUMN_2027))
        assertFalse(ClazzGradePolicy.isInReadingAt(AUTUMN_2028, AUTUMN_2026, AUTUMN_2027))
        // 起始学期之前不算在读。
        assertFalse(ClazzGradePolicy.isInReadingAt(AUTUMN_2026, AUTUMN_2027, null))
        // 自由型学期可以落在区间内（寒假集训在秋季与春季之间）。
        assertTrue(ClazzGradePolicy.isInReadingAt(WINTER_CAMP, AUTUMN_2026, SPRING_2027))
    }

    @Test
    fun `时间状态由学期边界派生且结束学期为空时恒为进行中`() {
        // 起始学期开始之前 ⇒ 未开始。
        assertEquals(
            ClazzTimeStatus.PLANNED,
            ClazzGradePolicy.timeStatusOf(AUTUMN_2026, null, LocalDate.of(2026, 8, 31)),
        )
        // 起始学期内。
        assertEquals(
            ClazzTimeStatus.ACTIVE,
            ClazzGradePolicy.timeStatusOf(AUTUMN_2026, null, LocalDate.of(2026, 9, 1)),
        )
        // 结束学期为空：结班之前每个学期都在读 ⇒ 恒为进行中（长期班的常态）。
        assertEquals(
            ClazzTimeStatus.ACTIVE,
            ClazzGradePolicy.timeStatusOf(AUTUMN_2026, null, LocalDate.of(2030, 1, 1)),
        )
        // 结束学期已过 ⇒ 已结束。
        assertEquals(
            ClazzTimeStatus.ENDED,
            ClazzGradePolicy.timeStatusOf(AUTUMN_2026, SPRING_2027, LocalDate.of(2027, 7, 16)),
        )
        // 结束学期最后一天仍是进行中（闭区间）。
        assertEquals(
            ClazzTimeStatus.ACTIVE,
            ClazzGradePolicy.timeStatusOf(AUTUMN_2026, SPRING_2027, LocalDate.of(2027, 7, 15)),
        )
    }

    @Test
    fun `升级制学期的枚举映射`() {
        assertTrue(AUTUMN_2026.isPromotion)
        assertEquals(ClazzTermType.PROMOTION, ClazzTermType.of("PROMOTION"))
        assertEquals(ClazzTermType.PROMOTION, ClazzTermType.of(" promotion "))
        assertFalse(WINTER_CAMP.isPromotion)
        // 未知值返回 null：由调用方决定怎么兜（学期侧按自由型处理，保守方向——不把年级算错）。
        assertNull(ClazzTermType.of("SOMETHING_NEW"))
        assertTrue(ClazzType.PROMOTION.promotes)
        assertFalse(ClazzType.NON_PROMOTION.promotes)
    }
}
