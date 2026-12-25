package com.kmpc.staffing.domain.employee

import com.kmpc.platform.domain.InvariantViolationException
import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 删除策略的边界单测（需求 2：建档 1 小时内可直接删除，超过须先注销）。
 *
 * ## 为什么把边界单列成三个点
 *
 * 窗口判定的三个输入（落库时刻、当前时刻、宽限期）与结论是纯函数关系，
 * 而"恰好 1 小时"这一刻是最容易写错的地方（`isAfter` 与 `isBefore` 差一个等号，
 * 表现是"刚好 1 小时时删得掉/删不掉"与产品口径不符）。因此：
 *
 * ```
 * 59:59     → 窗口内，可直删
 * 1:00:00   → **仍在窗口内**（恰好等于宽限期不算超窗）
 * 1:00:01   → 超窗，未注销则拒绝
 * ```
 *
 * 基准是**建档落库时刻**（`opt_created_at` 的领域投影），不是可填的入职时间——
 * 后者是过去日期，用它当基准会让"补录的员工永远删不掉"。
 */
class EmployeeDeletionPolicyTest {

    private val recordedAt = Instant.parse("2026-09-01T00:00:00Z")

    @Test
    fun `窗口内的三个边界点`() {
        val grace = EmployeeDeletionPolicy.HARD_DELETE_GRACE
        assertEquals(Duration.ofHours(1), grace, "宽限期是产品口径的 1 小时，改动等于改产品规则")

        assertFalse(EmployeeDeletionPolicy.isBeyondGrace(recordedAt, recordedAt.plusSeconds(3599)))
        assertFalse(EmployeeDeletionPolicy.isBeyondGrace(recordedAt, recordedAt.plus(grace)), "恰好 1 小时仍算窗口内")
        assertTrue(EmployeeDeletionPolicy.isBeyondGrace(recordedAt, recordedAt.plus(grace).plusSeconds(1)))
    }

    @Test
    fun `未落库的聚合视为超窗：没有合法路径可以删除它`() {
        assertTrue(EmployeeDeletionPolicy.isBeyondGrace(recordedAt = null, now = recordedAt))
        val exception = assertFailsWith<InvariantViolationException> {
            EmployeeDeletionPolicy.requirePurgeAllowed(recordedAt = null, now = recordedAt, resigned = false)
        }
        assertTrue(exception.message!!.contains("尚未落库"), exception.message!!)
    }

    @Test
    fun `窗口内未注销也能删（需求 2 的前半句）`() {
        EmployeeDeletionPolicy.requirePurgeAllowed(
            recordedAt = recordedAt,
            now = recordedAt.plusSeconds(60),
            resigned = false,
        )
    }

    @Test
    fun `超窗未注销被拒，且报错点明要先注销`() {
        val exception = assertFailsWith<InvariantViolationException> {
            EmployeeDeletionPolicy.requirePurgeAllowed(
                recordedAt = recordedAt,
                now = recordedAt.plus(Duration.ofHours(2)),
                resigned = false,
            )
        }
        assertTrue(exception.message!!.contains("须先注销"), exception.message!!)
    }

    @Test
    fun `超窗但已注销则可以删`() {
        EmployeeDeletionPolicy.requirePurgeAllowed(
            recordedAt = recordedAt,
            now = recordedAt.plus(Duration.ofHours(2)),
            resigned = true,
        )
    }
}
