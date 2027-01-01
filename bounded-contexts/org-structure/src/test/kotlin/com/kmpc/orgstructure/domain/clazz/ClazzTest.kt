package com.kmpc.orgstructure.domain.clazz

import com.kmpc.contracts.event.ClazzClosedEvt
import com.kmpc.contracts.event.ClazzOpenedEvt
import com.kmpc.contracts.event.ClazzReopenedEvt
import com.kmpc.contracts.event.ClazzRevisedEvt
import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.contracts.vo.ClazzStatus
import com.kmpc.contracts.vo.ClazzType
import com.kmpc.contracts.vo.SchoolStage
import com.kmpc.orgstructure.domain.clazz.ClazzFixtures.AUTUMN_2026
import com.kmpc.orgstructure.domain.clazz.ClazzFixtures.AUTUMN_2027
import com.kmpc.orgstructure.domain.clazz.ClazzFixtures.CAMPUS_ID
import com.kmpc.orgstructure.domain.clazz.ClazzFixtures.TENANT_ID
import com.kmpc.orgstructure.domain.clazz.ClazzFixtures.WINTER_CAMP
import com.kmpc.orgstructure.domain.clazz.ClazzFixtures.nonPromotionClazz
import com.kmpc.orgstructure.domain.clazz.ClazzFixtures.openedAt
import com.kmpc.orgstructure.domain.clazz.ClazzFixtures.promotionClazz
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 班级聚合的不变量与状态机（README §4.3）。
 *
 * 覆盖：建班的类型形状与年级域（含 `TRAINING` 与存量校区无学段）、不可改字段的"编译期不可达"、
 * 名称长度与 D5、容量取值域、学期序、显式清空标志、`ACTIVE ⇄ CLOSED` 两态迁移、
 * 以及"**班级不存日期**"这条 V4 的根本性质（`closeDate` 只进事件）。
 */
class ClazzTest {

    private val openReason = "建班"

    // ── 建班：类型形状与年级域 ────────────────────────────────────────────────

    @Test
    fun `升级制建班带起始年级并落在年级域内`() {
        val clazz = promotionClazz(startGradeLevel = "K3")

        assertEquals(ClazzType.PROMOTION, clazz.clazzType)
        assertEquals("K3", clazz.startGradeLevel)
        assertNull(clazz.gradeLevel)
        assertEquals(ClazzStatus.ACTIVE, clazz.status)
        assertEquals(AUTUMN_2026.termId, clazz.startTermId)
        assertNull(clazz.endTermId)

        val event = clazz.pendingEvents.single() as ClazzOpenedEvt
        assertEquals(ClazzType.PROMOTION, event.clazzType)
        assertEquals("K3", event.startGradeLevel)
        assertEquals(AUTUMN_2026.termId, event.startTermId)
        assertEquals(ClazzStatus.ACTIVE, event.status)
    }

    @Test
    fun `升级制缺起始年级被拒 20011`() {
        val exception = assertFailsWith<ClazzGradeLevelOutOfDomainException> {
            ClazzFixtures.promotionClazz(startGradeLevel = "")
        }
        assertEquals(20011, exception.errorCode.code)
    }

    @Test
    fun `升级制起始年级不在本校区年级域内被拒 20011`() {
        // 幼儿园校区给"J1"（初中一年级）：年级域外。
        val exception = assertFailsWith<ClazzGradeLevelOutOfDomainException> {
            promotionClazz(startGradeLevel = "J1")
        }
        assertEquals(ErrorCode.CLAZZ_GRADE_LEVEL_OUT_OF_DOMAIN, exception.errorCode)
        assertTrue(exception.message!!.contains("KINDERGARTEN"), exception.message)
    }

    @Test
    fun `存量校区未设学段时升级制建班被拒 20011`() {
        // 学段为 null ⇒ 没有年级域 ⇒ 升级制无从派生（不静默放行）。
        val exception = assertFailsWith<ClazzGradeLevelOutOfDomainException> {
            promotionClazz(campusStage = null)
        }
        assertEquals(20011, exception.errorCode.code)
        assertTrue(exception.message!!.contains("尚未设置学段"), exception.message)
    }

    @Test
    fun `培训机构校区不得建升级制班级 90001`() {
        val exception = assertFailsWith<BizException> {
            promotionClazz(campusStage = SchoolStage.TRAINING)
        }
        assertEquals(ErrorCode.PARAM_INVALID, exception.errorCode)
    }

    @Test
    fun `升级制起始学期必须是升级型学期 90001`() {
        val exception = assertFailsWith<BizException> {
            promotionClazz(startTerm = WINTER_CAMP)
        }
        assertEquals(ErrorCode.PARAM_INVALID, exception.errorCode)
        assertTrue(exception.message!!.contains("升级型学期"), exception.message)
    }

    @Test
    fun `非升级制不得有起始年级且静态年级在学校类校区上必须在年级域内`() {
        // 培训机构的自由文本标签可以随便写。
        val training = nonPromotionClazz(gradeLevel = "三年级数学提高班")
        assertEquals("三年级数学提高班", training.gradeLevel)
        assertNull(training.startGradeLevel)

        // 学校类校区（小学）上必须是年级域里的 code。
        nonPromotionClazz(gradeLevel = "P3", campusStage = SchoolStage.PRIMARY)
        val exception = assertFailsWith<ClazzGradeLevelOutOfDomainException> {
            nonPromotionClazz(gradeLevel = "K3", campusStage = SchoolStage.PRIMARY)
        }
        assertEquals(20011, exception.errorCode.code)

        // 非升级制给 startGradeLevel 是自相矛盾的请求。
        assertFailsWith<BizException> {
            Clazz.open(
                clazzId = 1L,
                tenantId = TENANT_ID,
                campusId = CAMPUS_ID,
                clazzType = ClazzType.NON_PROMOTION,
                name = "美术班",
                startTerm = AUTUMN_2026,
                startGradeLevel = "P3",
                campusStage = SchoolStage.PRIMARY,
                openedAt = openedAt(),
            )
        }
    }

    // ── 名称与容量（C18 / D5） ────────────────────────────────────────────────

    @Test
    fun `班级名长度上限 64 且不得为空`() {
        promotionClazz(name = "太".repeat(64))

        val tooLong = assertFailsWith<BizException> { promotionClazz(name = "太".repeat(65)) }
        assertEquals(ErrorCode.PARAM_INVALID, tooLong.errorCode)

        assertFailsWith<BizException> { promotionClazz(name = "   ") }
    }

    @Test
    fun `升级制班级名不得含年级名`() {
        listOf("中班太阳班", "太阳班大班", "小班").forEach { bad ->
            val exception = assertFailsWith<BizException> { promotionClazz(name = bad) }
            assertEquals(ErrorCode.PARAM_INVALID, exception.errorCode)
            assertTrue(exception.message!!.contains("不得包含年级名"), exception.message)
        }
        // 非升级制不受 D5 约束（培训机构的名字里本来就爱写年级）。
        nonPromotionClazz(name = "三年级数学提高班")
    }

    @Test
    fun `容量取值域 1 到 999`() {
        promotionClazz(capacity = 1)
        promotionClazz(capacity = 999)
        promotionClazz(capacity = null)

        listOf(0, -1, 1000).forEach { bad ->
            val exception = assertFailsWith<BizException> { promotionClazz(capacity = bad) }
            assertEquals(ErrorCode.PARAM_INVALID, exception.errorCode, "capacity=$bad 应被拒")
        }
    }

    @Test
    fun `结束学期不得早于起始学期`() {
        assertFailsWith<BizException> {
            promotionClazz(startTerm = AUTUMN_2027, endTerm = AUTUMN_2026)
        }
        // 自由型学期可以当结束学期（结束语义只用它的 toDate）。
        val clazz = promotionClazz(startTerm = AUTUMN_2026, endTerm = WINTER_CAMP)
        assertEquals(WINTER_CAMP.termId, clazz.endTermId)
    }

    // ── 修订（OC6） ──────────────────────────────────────────────────────────

    @Test
    fun `修订改名与容量并记录变化字段`() {
        val clazz = promotionClazz()
        clazz.pullPendingEvents()

        val changed = clazz.revise(
            tenantId = TENANT_ID,
            startTerm = AUTUMN_2026,
            campusStage = SchoolStage.KINDERGARTEN,
            reason = "改名",
            changedAt = openedAt(),
            name = "月亮班",
            capacity = 25,
        )

        assertEquals(setOf("name", "capacity"), changed)
        assertEquals("月亮班", clazz.name)
        assertEquals(25, clazz.capacity)
        val event = clazz.pendingEvents.single() as ClazzRevisedEvt
        assertEquals(setOf("name", "capacity"), event.changedFields)
        assertEquals("月亮班", event.name)
        assertEquals(25, event.capacity)
        assertEquals(ClazzStatus.ACTIVE, event.status)
    }

    @Test
    fun `修订无实际变化时不发事件`() {
        val clazz = promotionClazz(name = "太阳班", capacity = 30)
        clazz.pullPendingEvents()

        val changed = clazz.revise(
            tenantId = TENANT_ID,
            startTerm = AUTUMN_2026,
            campusStage = SchoolStage.KINDERGARTEN,
            reason = "什么都没改",
            changedAt = openedAt(),
            name = "太阳班",
            capacity = 30,
        )

        assertTrue(changed.isEmpty())
        assertTrue(clazz.pendingEvents.isEmpty())
    }

    @Test
    fun `可空字段用显式清空标志而不是 null`() {
        val clazz = promotionClazz(capacity = 30)
        clazz.revise(
            tenantId = TENANT_ID,
            startTerm = AUTUMN_2026,
            campusStage = SchoolStage.KINDERGARTEN,
            reason = "排课未定",
            changedAt = openedAt(),
            endTerm = AUTUMN_2027,
        )
        clazz.pullPendingEvents()

        // 传 null 不等于清空：仍然保留原值。
        val unchanged = clazz.revise(
            tenantId = TENANT_ID,
            startTerm = AUTUMN_2026,
            campusStage = SchoolStage.KINDERGARTEN,
            reason = "不动",
            changedAt = openedAt(),
            capacity = null,
        )
        assertTrue(unchanged.isEmpty(), "capacity=null 表示「不调整」，不该被当成清空")
        assertEquals(30, clazz.capacity)
        assertEquals(AUTUMN_2027.termId, clazz.endTermId)

        // 显式清空才真的清空。
        val cleared = clazz.revise(
            tenantId = TENANT_ID,
            startTerm = AUTUMN_2026,
            campusStage = SchoolStage.KINDERGARTEN,
            reason = "清空容量与结束学期",
            changedAt = openedAt(),
            clearCapacity = true,
            clearEndTermId = true,
        )
        assertEquals(setOf("capacity", "endTermId"), cleared)
        assertNull(clazz.capacity)
        assertNull(clazz.endTermId)
    }

    @Test
    fun `清空开关与值同时提交被拒`() {
        val clazz = promotionClazz()
        assertFailsWith<BizException> {
            clazz.revise(
                tenantId = TENANT_ID,
                startTerm = AUTUMN_2026,
                campusStage = SchoolStage.KINDERGARTEN,
                reason = "自相矛盾",
                changedAt = openedAt(),
                capacity = 10,
                clearCapacity = true,
            )
        }
    }

    @Test
    fun `升级制不得设置或清空静态年级`() {
        val clazz = promotionClazz()
        assertFailsWith<BizException> {
            clazz.revise(
                tenantId = TENANT_ID,
                startTerm = AUTUMN_2026,
                campusStage = SchoolStage.KINDERGARTEN,
                reason = "想直接改年级",
                changedAt = openedAt(),
                gradeLevel = "K4",
            )
        }
        assertFailsWith<BizException> {
            clazz.revise(
                tenantId = TENANT_ID,
                startTerm = AUTUMN_2026,
                campusStage = SchoolStage.KINDERGARTEN,
                reason = "清空不存在的静态年级",
                changedAt = openedAt(),
                clearGradeLevel = true,
            )
        }
    }

    @Test
    fun `非升级制可以改与清空静态年级`() {
        val clazz = nonPromotionClazz(name = "提高班", gradeLevel = "三年级数学")
        clazz.pullPendingEvents()

        assertEquals(
            setOf("gradeLevel"),
            clazz.revise(
                tenantId = TENANT_ID,
                startTerm = AUTUMN_2026,
                campusStage = SchoolStage.TRAINING,
                reason = "改标签",
                changedAt = openedAt(),
                gradeLevel = "四年级数学",
            ),
        )
        assertEquals("四年级数学", clazz.gradeLevel)

        assertEquals(
            setOf("gradeLevel"),
            clazz.revise(
                tenantId = TENANT_ID,
                startTerm = AUTUMN_2026,
                campusStage = SchoolStage.TRAINING,
                reason = "去掉标签",
                changedAt = openedAt(),
                clearGradeLevel = true,
            ),
        )
        assertNull(clazz.gradeLevel)
    }

    @Test
    fun `修订原因不能为空`() {
        val clazz = promotionClazz()
        assertFailsWith<com.kmpc.platform.domain.InvariantViolationException> {
            clazz.revise(
                tenantId = TENANT_ID,
                startTerm = AUTUMN_2026,
                campusStage = SchoolStage.KINDERGARTEN,
                reason = " ",
                changedAt = openedAt(),
                name = "新名字",
            )
        }
    }

    // ── 结班与重开（OC7 / OC8） ──────────────────────────────────────────────

    @Test
    fun `结班更新状态并记录 closedDate 且进事件`() {
        val clazz = promotionClazz()
        assertNull(clazz.closedDate)
        clazz.pullPendingEvents()

        clazz.close(
            tenantId = TENANT_ID,
            startTerm = AUTUMN_2026,
            closeDate = LocalDate.of(2027, 7, 1),
            reason = "学段末级应结班",
        )

        assertEquals(ClazzStatus.CLOSED, clazz.status)
        assertEquals(LocalDate.of(2027, 7, 1), clazz.closedDate)
        assertTrue(clazz.isClosed)
        val event = clazz.pendingEvents.single() as ClazzClosedEvt
        assertEquals(LocalDate.of(2027, 7, 1), event.closedDate)
        assertEquals("学段末级应结班", event.reason)
        assertNull(event.endTermId)
    }

    @Test
    fun `结班时可顺带落结束学期`() {
        val clazz = promotionClazz()
        clazz.pullPendingEvents()

        clazz.close(
            tenantId = TENANT_ID,
            startTerm = AUTUMN_2026,
            closeDate = LocalDate.of(2027, 7, 1),
            reason = "集训结束",
            endTerm = WINTER_CAMP,
        )

        assertEquals(WINTER_CAMP.termId, clazz.endTermId)
        assertEquals(WINTER_CAMP.termId, (clazz.pendingEvents.single() as ClazzClosedEvt).endTermId)
    }

    @Test
    fun `已结班不得重复结班`() {
        val clazz = promotionClazz()
        clazz.close(TENANT_ID, AUTUMN_2026, LocalDate.of(2027, 7, 1), "结班")

        val exception = assertFailsWith<BizException> {
            clazz.close(TENANT_ID, AUTUMN_2026, LocalDate.of(2027, 7, 2), "再结一次")
        }
        assertEquals(ErrorCode.PARAM_INVALID, exception.errorCode)
        assertTrue(exception.message!!.contains("重开"), exception.message)
    }

    @Test
    fun `重开把状态改回可招生且无补偿写入`() {
        val clazz = promotionClazz()
        clazz.revise(
            tenantId = TENANT_ID,
            startTerm = AUTUMN_2026,
            campusStage = SchoolStage.KINDERGARTEN,
            reason = "排到 2027 结束",
            changedAt = openedAt(),
            endTerm = AUTUMN_2027,
        )
        clazz.close(TENANT_ID, AUTUMN_2026, LocalDate.of(2027, 7, 1), "误结班")
        clazz.pullPendingEvents()

        clazz.reopen(TENANT_ID, "误结班，恢复", openedAt())

        assertEquals(ClazzStatus.ACTIVE, clazz.status)
        assertNull(clazz.closedDate)
        assertFalse(clazz.isClosed)
        // 无补偿写入：结束学期保持原样（改它要走修订命令，有自己的原因与审计）。
        assertEquals(AUTUMN_2027.termId, clazz.endTermId)
        val event = clazz.pendingEvents.single() as ClazzReopenedEvt
        assertEquals("误结班，恢复", event.reason)
    }

    @Test
    fun `未结班的班级不能重开`() {
        val clazz = promotionClazz()
        val exception = assertFailsWith<BizException> { clazz.reopen(TENANT_ID, "手滑", openedAt()) }
        assertEquals(ErrorCode.PARAM_INVALID, exception.errorCode)
    }

    // ── 不可改字段与恢复 ─────────────────────────────────────────────────────

    @Test
    fun `不可改字段不在修订参数里因而无法被改`() {
        val clazz = promotionClazz(startGradeLevel = "K2", startTerm = AUTUMN_2026)
        clazz.revise(
            tenantId = TENANT_ID,
            startTerm = AUTUMN_2026,
            campusStage = SchoolStage.KINDERGARTEN,
            reason = "只改名",
            changedAt = openedAt(),
            name = "月亮班",
        )

        // 编译期就没有改它们的入口；运行期也不变。
        assertEquals(CAMPUS_ID, clazz.campusId)
        assertEquals(ClazzType.PROMOTION, clazz.clazzType)
        assertEquals("K2", clazz.startGradeLevel)
        assertEquals(AUTUMN_2026.termId, clazz.startTermId)
    }

    @Test
    fun `restore 重建聚合且不重放校验不发事件`() {
        val clazz = Clazz.restore(
            clazzId = 17L,
            campusId = CAMPUS_ID,
            clazzType = ClazzType.PROMOTION,
            name = "太阳班",
            gradeLevel = null,
            startGradeLevel = "K2",
            startTermId = AUTUMN_2026.termId,
            endTermId = null,
            status = ClazzStatus.CLOSED,
            capacity = 30,
            version = 7L,
        )

        assertEquals(7L, clazz.version)
        assertEquals(ClazzStatus.CLOSED, clazz.status)
        assertTrue(clazz.pendingEvents.isEmpty())
    }
}
