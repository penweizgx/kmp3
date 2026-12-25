package com.kmpc.enrollment.domain.membership

import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import java.time.Instant
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 归属聚合的 EC2 守卫（纯领域单测，不起 Spring）。
 *
 * ⚠️ 这里覆盖的是**聚合自身能判定**的那部分：字段归一、长度、以及"新建一律开放"。
 * 学生是否存在/是否 `ACTIVE`、班级是否存在/是否已结班、`validFrom` 是否落在班级在读期内、
 * 主班是否重叠、容量是否够——全部是**跨聚合事实**，由应用层先查端口（`ClazzMembershipCommandHandler`），
 * 因此断言它们属于 [com.kmpc.enrollment.it.MembershipIntegrationTest]，不属于本类。
 */
class ClazzMembershipTest {

    private val tenantId = 9_000_801L

    private val studentId = 9_000_801_000_001L

    private val membershipId = MembershipNumbering.membershipId(tenantId, 1)

    private val clazzId = 9_000_501L

    private val validFrom = LocalDate.of(2026, 9, 1)

    private val openedAt = Instant.parse("2026-10-10T02:00:00Z")

    private fun open(
        membershipType: MembershipType = MembershipType.PRIMARY,
        validFrom: LocalDate = this.validFrom,
        gradeOverride: String? = null,
    ): ClazzMembership = ClazzMembership.open(
        membershipId = membershipId,
        tenantId = tenantId,
        studentId = studentId,
        clazzId = clazzId,
        membershipType = membershipType,
        validFrom = validFrom,
        gradeOverride = gradeOverride,
        sourceCommandId = "0f0e6b1a-0000-4000-8000-000000000001",
        openedAt = openedAt,
    )

    @Test
    fun `入班归一化年级覆盖值 并发出归属打开事件`() {
        val membership = open(gradeOverride = "  中班  ")

        assertEquals("中班", membership.gradeOverride, "年级覆盖值必须去掉首尾空白后落库")
        assertEquals(MembershipType.PRIMARY, membership.membershipType)
        assertEquals(validFrom, membership.validFrom)
        assertNull(membership.validTo)
        assertTrue(membership.isOpen)

        val opened = membership.pendingEvents.single() as ClazzMembershipOpenedEvt
        assertEquals(membershipId, opened.membershipId)
        assertEquals(studentId, opened.studentId)
        assertEquals(tenantId, opened.tenantId)
        assertEquals(clazzId, opened.clazzId)
        assertEquals(MembershipType.PRIMARY, opened.membershipType)
        assertEquals(validFrom, opened.validFrom)
        assertEquals("中班", opened.gradeOverride)
        assertEquals(openedAt, opened.openedAt)
        assertEquals(membershipId.toString(), opened.aggregateId)
    }

    @Test
    fun `年级覆盖值空白串归一为 null 没填只有一种表示`() {
        assertNull(open(gradeOverride = null).gradeOverride)
        assertNull(open(gradeOverride = "").gradeOverride)
        assertNull(open(gradeOverride = "   ").gradeOverride)
    }

    @Test
    fun `年级覆盖值恰好等于列宽放行 超长被拒 90001 且不产生事件`() {
        val atLimit = "年".repeat(ClazzMembership.MAX_GRADE_OVERRIDE_LENGTH)
        assertEquals(ClazzMembership.MAX_GRADE_OVERRIDE_LENGTH, open(gradeOverride = atLimit).gradeOverride?.length)

        val error = assertFailsWith<BizException> {
            open(gradeOverride = "年".repeat(ClazzMembership.MAX_GRADE_OVERRIDE_LENGTH + 1))
        }
        assertEquals(ErrorCode.PARAM_INVALID, error.errorCode)
    }

    @Test
    fun `新建归属一律开放 结束日不存在`() {
        listOf(MembershipType.PRIMARY, MembershipType.AUXILIARY).forEach { type ->
            val membership = open(membershipType = type)
            assertNull(membership.validTo, "$type 的新归属必须是开放的")
            assertTrue(membership.isOpen)
            // 版本仍是 0：聚合自己不发号也不落库，落库时由仓储调 markPersisted 推进
            // （见 StudentRepositories.save 的 markPersistedIfNewer）。
            assertEquals(0L, membership.version)
        }
    }

    @Test
    fun `rehydrate 恢复已闭合归属时原样保留结束日且不跑守卫`() {
        // 结束日早于生效日：合法数据里不可能出现（不变量 ① 由 DDL 的 CHECK 与应用层保证），
        // 这里刻意构造，用来证明 rehydrate 是**纯重建**、不做任何校验。
        val closed = ClazzMembership.rehydrate(
            membershipId = membershipId,
            tenantId = tenantId,
            studentId = studentId,
            clazzId = clazzId,
            membershipType = MembershipType.AUXILIARY,
            validFrom = LocalDate.of(2026, 10, 1),
            validTo = LocalDate.of(2026, 9, 30),
            gradeOverride = "大班",
            sourceCommandId = "0f0e6b1a-0000-4000-8000-000000000002",
            version = 7L,
        )

        assertEquals(LocalDate.of(2026, 9, 30), closed.validTo)
        assertEquals(7L, closed.version)
        assertEquals("大班", closed.gradeOverride)
        assertFalse(closed.isOpen)
        assertTrue(closed.pendingEvents.isEmpty(), "rehydrate 不得产生任何待发事件")
    }

    @Test
    fun `rehydrate 放行的开放归属 isOpen 只看 validTo 是否为空`() {
        val open = ClazzMembership.rehydrate(
            membershipId = membershipId,
            tenantId = tenantId,
            studentId = studentId,
            clazzId = clazzId,
            membershipType = MembershipType.PRIMARY,
            validFrom = validFrom,
            validTo = null,
            gradeOverride = null,
            sourceCommandId = "0f0e6b1a-0000-4000-8000-000000000003",
            version = 1L,
        )

        assertNull(open.validTo)
        assertTrue(open.isOpen)
        assertTrue(open.pendingEvents.isEmpty())
    }

    @Test
    fun `主班与辅助班的判定只认 PRIMARY`() {
        assertTrue(MembershipType.PRIMARY.isPrimary)
        assertTrue(!MembershipType.AUXILIARY.isPrimary)
    }

    // ── S3：闭合（EC4）与调班（EC3）的聚合侧语义 ──────────────────────────

    /** 直接重建一条**开放**归属：不产生待发事件，便于把"闭合产生了什么"单独看清。 */
    private fun rehydrateOpen(
        membershipType: MembershipType = MembershipType.PRIMARY,
        validFrom: LocalDate = this.validFrom,
    ): ClazzMembership = ClazzMembership.rehydrate(
        membershipId = membershipId,
        tenantId = tenantId,
        studentId = studentId,
        clazzId = clazzId,
        membershipType = membershipType,
        validFrom = validFrom,
        validTo = null,
        gradeOverride = "中班",
        sourceCommandId = "0f0e6b1a-0000-4000-8000-000000000004",
        version = 3L,
    )

    @Test
    fun `闭合设置结束日并发出 EE5 业务日与操作日各自保留`() {
        val membership = rehydrateOpen()

        val closed = membership.close(
            validTo = LocalDate.of(2026, 12, 31),
            reason = "转去别的班",
            closeDate = LocalDate.of(2027, 1, 5),
            closedAt = openedAt,
        )

        assertEquals(LocalDate.of(2026, 12, 31), membership.validTo)
        assertFalse(membership.isOpen)
        assertEquals(membershipId, closed.membershipId)
        assertEquals(studentId, closed.studentId)
        assertEquals(tenantId, closed.tenantId)
        assertEquals(clazzId, closed.clazzId)
        assertEquals(LocalDate.of(2026, 12, 31), closed.validTo, "事件里的 validTo 是业务结束日")
        assertEquals(LocalDate.of(2027, 1, 5), closed.closeDate, "closeDate 是操作日，允许与业务日不同")
        assertEquals("转去别的班", closed.reason)
        assertEquals(openedAt, closed.closedAt)
        assertEquals(membershipId.toString(), closed.aggregateId)
        assertEquals(closed, membership.pendingEvents.single())
    }

    @Test
    fun `已闭合归属再次闭合被拒 50004 结束日不被覆盖`() {
        val membership = rehydrateOpen()
        membership.close(
            validTo = LocalDate.of(2026, 12, 31),
            reason = "先关掉",
            closeDate = LocalDate.of(2027, 1, 5),
            closedAt = openedAt,
        )

        val error = assertFailsWith<BizException> {
            membership.close(
                validTo = LocalDate.of(2026, 11, 30),
                reason = "再关一次",
                closeDate = LocalDate.of(2027, 1, 6),
                closedAt = openedAt,
            )
        }

        assertEquals(ErrorCode.MEMBERSHIP_ALREADY_CLOSED, error.errorCode)
        assertEquals(LocalDate.of(2026, 12, 31), membership.validTo, "终态：既不覆盖也不延长")
        assertEquals(1, membership.pullPendingEvents().size, "失败不得产生第二条事件")
    }

    @Test
    fun `闭合的结束日早于生效日被拒 90001 且状态不变`() {
        val membership = rehydrateOpen(validFrom = LocalDate.of(2026, 10, 1))

        val error = assertFailsWith<BizException> {
            membership.close(
                validTo = LocalDate.of(2026, 9, 30),
                reason = "写错了",
                closeDate = LocalDate.of(2026, 10, 10),
                closedAt = openedAt,
            )
        }

        assertEquals(ErrorCode.PARAM_INVALID, error.errorCode)
        assertNull(membership.validTo, "校验失败发生在写状态之前")
        assertTrue(membership.isOpen)
        assertTrue(membership.pendingEvents.isEmpty())
    }

    @Test
    fun `到期收口写上班级结束日 并发出 EE6 业务日与操作时刻各自保留`() {
        val membership = rehydrateOpen()
        val expiredAt = LocalDate.of(2027, 2, 5)

        val expired = membership.expire(expiredAt = expiredAt, expiredAtInstant = openedAt)

        assertEquals(expiredAt, membership.validTo)
        assertFalse(membership.isOpen)
        assertEquals(membershipId, expired.membershipId)
        assertEquals(studentId, expired.studentId)
        assertEquals(tenantId, expired.tenantId)
        assertEquals(clazzId, expired.clazzId)
        assertEquals(expiredAt, expired.expiredAt, "expiredAt 是班级生效结束日（业务日）")
        assertEquals(openedAt, expired.expiredAtInstant, "expiredAtInstant 是收口的操作时刻")
        assertEquals(membershipId.toString(), expired.aggregateId)
        assertEquals(expired, membership.pendingEvents.single())
    }

    @Test
    fun `已闭合归属再做到期收口被拒 50004 结束日不被覆盖`() {
        val membership = rehydrateOpen()
        membership.expire(expiredAt = LocalDate.of(2027, 2, 5), expiredAtInstant = openedAt)

        val error = assertFailsWith<BizException> {
            membership.expire(expiredAt = LocalDate.of(2027, 1, 31), expiredAtInstant = openedAt)
        }

        assertEquals(ErrorCode.MEMBERSHIP_ALREADY_CLOSED, error.errorCode)
        assertEquals(LocalDate.of(2027, 2, 5), membership.validTo, "收口对已闭合关系绝不覆盖")
        assertEquals(1, membership.pullPendingEvents().size, "失败不得产生第二条事件")
    }

    @Test
    fun `收口的结束日早于生效日被拒 90001 且状态不变`() {
        val membership = rehydrateOpen(validFrom = LocalDate.of(2026, 10, 1))

        val error = assertFailsWith<BizException> {
            membership.expire(expiredAt = LocalDate.of(2026, 9, 30), expiredAtInstant = openedAt)
        }

        assertEquals(ErrorCode.PARAM_INVALID, error.errorCode)
        assertNull(membership.validTo, "校验失败发生在写状态之前")
        assertTrue(membership.isOpen)
        assertTrue(membership.pendingEvents.isEmpty())
    }

    @Test
    fun `调班的源侧闭合是静默的 closeForTransfer 不发任何事件`() {
        val membership = rehydrateOpen()
        membership.pullPendingEvents()

        membership.closeForTransfer(validTo = LocalDate.of(2026, 9, 30))

        assertEquals(LocalDate.of(2026, 9, 30), membership.validTo)
        assertFalse(membership.isOpen)
        assertTrue(
            membership.pendingEvents.isEmpty(),
            "源关闭不单独发 EE5：调班只发一条 EE4（由目标关系注册）",
        )
    }

    @Test
    fun `调班新建的目标关系注册 EE4 aggregateId 指向目标关系`() {
        val targetId = MembershipNumbering.membershipId(tenantId, 2)

        val target = ClazzMembership.openByTransfer(
            membershipId = targetId,
            tenantId = tenantId,
            studentId = studentId,
            fromMembershipId = membershipId,
            fromClazzId = clazzId,
            toClazzId = 9_000_502L,
            membershipType = MembershipType.AUXILIARY,
            effectiveFrom = LocalDate.of(2026, 10, 1),
            sourceCommandId = "0f0e6b1a-0000-4000-8000-000000000005",
            reason = "家长申请调班",
            transferredAt = openedAt,
        )

        assertNull(target.validTo, "调班目标一律开放")
        assertEquals(9_000_502L, target.clazzId, "禁止原地改 clazzId：这是**新的一条**关系")
        assertEquals(MembershipType.AUXILIARY, target.membershipType, "类型继承源关系")
        assertNull(target.gradeOverride, "年级覆盖值不跨班级继承（只随入班携带）")

        val transferred = assertIs<ClazzMembershipTransferredEvt>(target.pendingEvents.single())
        assertEquals(membershipId, transferred.fromMembershipId)
        assertEquals(targetId, transferred.toMembershipId)
        assertEquals(studentId, transferred.studentId)
        assertEquals(tenantId, transferred.tenantId)
        assertEquals(clazzId, transferred.fromClazzId)
        assertEquals(9_000_502L, transferred.toClazzId)
        assertEquals(LocalDate.of(2026, 10, 1), transferred.effectiveFrom)
        assertEquals("家长申请调班", transferred.reason)
        assertEquals(openedAt, transferred.transferredAt)
        assertEquals(targetId.toString(), transferred.aggregateId)
    }
}
