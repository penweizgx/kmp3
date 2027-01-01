package com.kmpc.orgstructure.application.clazz

import com.kmpc.contracts.vo.ClazzStatus
import com.kmpc.contracts.vo.ClazzType
import com.kmpc.contracts.vo.SchoolStage
import com.kmpc.orgstructure.domain.clazz.ClazzFixtures.AUTUMN_2026
import com.kmpc.orgstructure.domain.clazz.ClazzFixtures.AUTUMN_2027
import com.kmpc.orgstructure.domain.clazz.ClazzFixtures.AUTUMN_2028
import com.kmpc.orgstructure.domain.clazz.ClazzFixtures.SPRING_2027
import com.kmpc.orgstructure.domain.clazz.ClazzFixtures.TENANT_LEVEL_TERM
import com.kmpc.orgstructure.domain.clazz.ClazzFixtures.WINTER_CAMP
import com.kmpc.orgstructure.domain.clazz.ClazzFixtures.allTerms
import com.kmpc.orgstructure.domain.clazz.ClazzFixtures.nonPromotionClazz
import com.kmpc.orgstructure.domain.clazz.ClazzFixtures.promotionClazz
import com.kmpc.orgstructure.domain.clazz.ClazzTimeStatus
import com.kmpc.orgstructure.domain.clazz.availableTermsOf
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 读侧装配 `ClazzReadModels`（T7 列表 / T8 详情）。
 *
 * 重点两项：
 *
 * - **`resolvedTermId` 四级降级**（§5.4）：显式指定 > 覆盖今天的学期（升级型优先）>
 *   上一个已开始的升级型学期（暑假空档）> 起始学期（未来班）；
 * - **列表与详情的下发字段差异**（C14）：`effectiveFromDate` / `effectiveToDate` 只在详情下发，
 *   且结束学期为空时是 `null`（"未定"），**不得**用哨兵日期填充。
 */
class ClazzQueriesTest {

    private val terms = allTerms()

    private fun targetFor(
        clazz: com.kmpc.orgstructure.domain.clazz.Clazz,
        asOfDate: LocalDate,
        explicitTermId: Long? = null,
    ): Long = ClazzReadModels.resolveTargetTerm(
        startTerm = terms.first { it.termId == clazz.startTermId },
        terms = availableTermsOf(terms, clazz.campusId),
        asOfDate = asOfDate,
        explicitTerm = explicitTermId?.let { id -> terms.first { it.termId == id } },
    ).termId

    // ── resolvedTermId 四级降级 ──────────────────────────────────────────────

    @Test
    fun `第一级 显式指定的学期优先于任何推导`() {
        val clazz = promotionClazz(startGradeLevel = "K2")
        // 今天落在 2026 秋季内，但前端显式要看 2027 秋季 ⇒ 用它。
        assertEquals(
            AUTUMN_2027.termId,
            targetFor(clazz, LocalDate.of(2026, 10, 1), explicitTermId = AUTUMN_2027.termId),
        )
        assertEquals(
            WINTER_CAMP.termId,
            targetFor(clazz, LocalDate.of(2026, 10, 1), explicitTermId = WINTER_CAMP.termId),
        )
    }

    @Test
    fun `第二级 取覆盖今天的学期且升级型优先于自由型`() {
        val clazz = promotionClazz(startGradeLevel = "K2")

        // 2026-10-01 只落在 2026 秋季内。
        assertEquals(AUTUMN_2026.termId, targetFor(clazz, LocalDate.of(2026, 10, 1)))
        // 2027-01-25 同时落在 2026 秋季与寒假集训内 ⇒ 升级型（秋季）优先，年级不因集训而改变。
        assertEquals(AUTUMN_2026.termId, targetFor(clazz, LocalDate.of(2027, 1, 25)))
        // 2027-04-01 落在 2027 春季内 ⇒ 学年仍是 2026 ⇒ 不升级。
        assertEquals(SPRING_2027.termId, targetFor(clazz, LocalDate.of(2027, 4, 1)))
    }

    @Test
    fun `第二级 只落在自由型学期内时就用这个自由型学期`() {
        val clazz = promotionClazz(startGradeLevel = "K2")
        val target = ClazzReadModels.resolveTargetTerm(
            startTerm = AUTUMN_2026,
            terms = listOf(WINTER_CAMP),
            asOfDate = LocalDate.of(2027, 1, 25),
        )
        assertEquals(WINTER_CAMP.termId, target.termId)
    }

    @Test
    fun `第三级 暑假空档取上一个已开始的升级型学期`() {
        val clazz = promotionClazz(startGradeLevel = "K2")
        // 2027-08-01：春季 7/15 已结束、秋季 9/1 未开始 ⇒ 没有任何学期覆盖它。
        val summer = LocalDate.of(2027, 8, 1)
        assertTrue(terms.none { !summer.isBefore(it.fromDate) && !summer.isAfter(it.toDate) })

        assertEquals(SPRING_2027.termId, targetFor(clazz, summer))
        // 9 月 1 日开学当天的口径立即变成新学年学期。
        assertEquals(AUTUMN_2027.termId, targetFor(clazz, LocalDate.of(2027, 9, 1)))
    }

    @Test
    fun `第三级 还没开始过的班级不升级因此不会回退到 startTermId 以外的学期`() {
        // 起始学期是 2027 秋季（year 2027）的班，在 2027 暑假查询：年级仍等于起始年级。
        val clazz = promotionClazz(startGradeLevel = "K3", startTerm = AUTUMN_2027)
        val view = ClazzReadModels.listItem(
            clazz = clazz,
            startTerm = AUTUMN_2027,
            endTerm = null,
            campusStage = SchoolStage.KINDERGARTEN,
            terms = availableTermsOf(terms, clazz.campusId),
            asOfDate = LocalDate.of(2027, 8, 1),
            targetTerm = terms.first { it.termId == targetFor(clazz, LocalDate.of(2027, 8, 1)) },
        )
        assertEquals("K3", view.currentGradeLevel)
        assertEquals("中班", view.currentGradeName)
    }

    @Test
    fun `第四级 未来班取起始学期`() {
        val clazz = promotionClazz(startGradeLevel = "K2", startTerm = AUTUMN_2027)
        // 今天还在该班起始学期之前 ⇒ 目标学期 = startTermId。
        assertEquals(AUTUMN_2027.termId, targetFor(clazz, LocalDate.of(2026, 10, 1)))
    }

    @Test
    fun `可用学期集合包含租户级学期`() {
        val available = availableTermsOf(terms, AUTUMN_2026.campusId)
        assertTrue(available.any { it.termId == TENANT_LEVEL_TERM.termId })
        assertTrue(available.none { it.campusId != null && it.campusId != AUTUMN_2026.campusId })
    }

    // ── 列表 vs 详情的下发字段（C14） ────────────────────────────────────────

    @Test
    fun `列表不下发有效期而详情下发且结束学期为空时为 null`() {
        val clazz = promotionClazz(startGradeLevel = "K2")
        val available = availableTermsOf(terms, clazz.campusId)
        val target = terms.first { it.termId == AUTUMN_2026.termId }

        val item = ClazzReadModels.listItem(
            clazz, AUTUMN_2026, null, SchoolStage.KINDERGARTEN, available, LocalDate.of(2026, 10, 1), target,
        )
        assertNull(item.effectiveFromDate)
        assertNull(item.effectiveToDate)
        assertNull(item.closedDate)

        val detail = ClazzReadModels.detail(
            clazz, AUTUMN_2026, null, SchoolStage.KINDERGARTEN, available, LocalDate.of(2026, 10, 1), target,
        )
        assertEquals(AUTUMN_2026.fromDate, detail.effectiveFromDate)
        // endTermId 为空 ⇒ "未定"，必须原样 null（不许填 9999-12-31 之类哨兵）。
        assertNull(detail.effectiveToDate)
        assertEquals(AUTUMN_2026.termId, detail.resolvedTermId)
        assertEquals(AUTUMN_2026.name, detail.resolvedTermName)
        assertEquals(SchoolStage.KINDERGARTEN, detail.campusStage)
        assertEquals(ClazzTimeStatus.ACTIVE, detail.timeStatus)
        assertEquals(ClazzStatus.ACTIVE, detail.status)
        assertNull(detail.closedDate)
        assertEquals(ClazzType.PROMOTION, detail.clazzType)
    }

    @Test
    fun `详情在设了结束学期时下发它的结束日期`() {
        val clazz = promotionClazz(startGradeLevel = "K2", endTerm = SPRING_2027)
        val available = availableTermsOf(terms, clazz.campusId)
        val detail = ClazzReadModels.detail(
            clazz, AUTUMN_2026, SPRING_2027, SchoolStage.KINDERGARTEN, available, LocalDate.of(2026, 10, 1), AUTUMN_2026,
        )
        assertEquals(SPRING_2027.toDate, detail.effectiveToDate)
        // 结束学期未过 ⇒ 进行中（结班与否是 status 的维度，两个维度正交）。
        assertEquals(ClazzTimeStatus.ACTIVE, detail.timeStatus)
    }

    @Test
    fun `时间状态由学期边界派生`() {
        val clazz = promotionClazz(startGradeLevel = "K2")
        val available = availableTermsOf(terms, clazz.campusId)

        fun viewAt(date: LocalDate) = ClazzReadModels.listItem(
            clazz, AUTUMN_2026, null, SchoolStage.KINDERGARTEN, available, date,
            terms.first { it.termId == targetFor(clazz, date) },
        )

        assertEquals(ClazzTimeStatus.PLANNED, viewAt(LocalDate.of(2026, 8, 31)).timeStatus)
        assertEquals(ClazzTimeStatus.ACTIVE, viewAt(LocalDate.of(2026, 9, 1)).timeStatus)
    }

    // ── 派生字段（年级 / 展示名 / 应结班提示） ───────────────────────────────

    @Test
    fun `升级制读模型下发派生年级与展示名`() {
        val clazz = promotionClazz(name = "太阳班", startGradeLevel = "K2")
        val available = availableTermsOf(terms, clazz.campusId)

        val view = ClazzReadModels.detail(
            clazz, AUTUMN_2026, null, SchoolStage.KINDERGARTEN, available, LocalDate.of(2027, 9, 10),
            terms.first { it.termId == AUTUMN_2027.termId },
        )

        assertEquals("K3", view.currentGradeLevel)
        assertEquals("中班", view.currentGradeName)
        assertEquals("中班·太阳班", view.displayName)
        assertFalse(view.graduationWarning)
        assertNull(view.graduationWarningText)
        // 聚合字段照旧下发（gradeLevel 只对非升级制有意义）。
        assertEquals("K2", view.startGradeLevel)
        assertNull(view.gradeLevel)
    }

    @Test
    fun `超出年级域时读模型下发应结班提示且不报错`() {
        val clazz = promotionClazz(name = "太阳班", startGradeLevel = "K4")
        val available = availableTermsOf(terms, clazz.campusId)

        val view = ClazzReadModels.detail(
            clazz, AUTUMN_2026, null, SchoolStage.KINDERGARTEN, available, LocalDate.of(2027, 9, 10),
            terms.first { it.termId == AUTUMN_2027.termId },
        )

        assertNull(view.currentGradeLevel)
        assertNull(view.currentGradeName)
        assertEquals("太阳班", view.displayName)
        assertTrue(view.graduationWarning)
        assertEquals("该班已超出年级域，应结班", view.graduationWarningText)
        // 越界班级照样可查询、可维护（不是异常）。
        assertEquals(ClazzStatus.ACTIVE, view.status)
    }

    @Test
    fun `非升级制的年级是静态标签且展示名不带前缀`() {
        val clazz = nonPromotionClazz(name = "少儿美术班", gradeLevel = "三年级数学")
        val available = availableTermsOf(terms, clazz.campusId)

        val freeText = ClazzReadModels.detail(
            clazz, AUTUMN_2026, null, SchoolStage.TRAINING, available, LocalDate.of(2026, 10, 1), AUTUMN_2026,
        )
        assertEquals("三年级数学", freeText.currentGradeLevel)
        assertEquals("三年级数学", freeText.currentGradeName)
        assertEquals("少儿美术班", freeText.displayName)
        assertFalse(freeText.graduationWarning)

        // 学校类校区上取年级域 code 时给出展示名。
        val coded = nonPromotionClazz(name = "三班", gradeLevel = "P3", campusStage = SchoolStage.PRIMARY)
        val view = ClazzReadModels.detail(
            coded, AUTUMN_2026, null, SchoolStage.PRIMARY, available, LocalDate.of(2026, 10, 1), AUTUMN_2026,
        )
        assertEquals("P3", view.currentGradeLevel)
        assertEquals("三年级", view.currentGradeName)
    }

    @Test
    fun `存量校区没有学段时原样下发 null 不填哨兵`() {
        val clazz = nonPromotionClazz(name = "少儿美术班", gradeLevel = "三年级数学")
        val view = ClazzReadModels.detail(
            clazz, AUTUMN_2026, null, null, availableTermsOf(terms, clazz.campusId), LocalDate.of(2026, 10, 1), AUTUMN_2026,
        )
        assertNull(view.campusStage)
    }

    @Test
    fun `已结班读模型透传 closedDate 且不影响有效期`() {
        val clazz = promotionClazz(name = "太阳班", startGradeLevel = "K2")
        clazz.close(1L, AUTUMN_2026, LocalDate.of(2026, 7, 15), "毕业结班")
        val available = availableTermsOf(terms, clazz.campusId)
        val item = ClazzReadModels.listItem(
            clazz, AUTUMN_2026, null, SchoolStage.KINDERGARTEN, available, LocalDate.of(2026, 10, 1), AUTUMN_2026,
        )
        val detail = ClazzReadModels.detail(
            clazz, AUTUMN_2026, null, SchoolStage.KINDERGARTEN, available, LocalDate.of(2026, 10, 1), AUTUMN_2026,
        )
        assertEquals(LocalDate.of(2026, 7, 15), item.closedDate)
        assertEquals(LocalDate.of(2026, 7, 15), detail.closedDate)
        assertNull(detail.effectiveToDate)
    }

    @Test
    fun `升级制班级在跨学年学期下逐级升级`() {
        val clazz = promotionClazz(name = "太阳班", startGradeLevel = "K2")
        val available = availableTermsOf(terms, clazz.campusId)

        listOf(
            AUTUMN_2026 to "K2",
            SPRING_2027 to "K2",
            AUTUMN_2027 to "K3",
            AUTUMN_2028 to "K4",
        ).forEach { (anchor, expectedCode) ->
            val view = ClazzReadModels.detail(
                clazz, AUTUMN_2026, null, SchoolStage.KINDERGARTEN, available, anchor.fromDate.plusDays(1), anchor,
            )
            assertEquals(expectedCode, view.currentGradeLevel, "锚点 ${anchor.name}")
        }
    }
}
