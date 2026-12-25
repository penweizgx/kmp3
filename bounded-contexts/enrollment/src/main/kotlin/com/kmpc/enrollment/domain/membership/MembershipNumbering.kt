package com.kmpc.enrollment.domain.membership

import com.kmpc.platform.domain.requireInvariant

/**
 * 归属编号规则（**纯函数，无状态**）。
 *
 * ## 规则（与学生编号同构）
 *
 * ```
 * 归属 id = 租户 id(7) + 归属序号(5) = 12 位
 * ```
 *
 * 口径来源：`docs/ddd-modeling-v4/clazz/domain-aggregates.md` §十「`studentId` / `membershipId`
 * 由 enrollment 侧按同约定发号（`Long`，租户序号）」。
 *
 * ## 为什么和学生编号各写一份、各用一个计数器
 *
 * **编号函数**是同一套规则的两次复述（与学生编号 KDoc 里的理由相同：`_contracts` 不许放业务规则，
 * 跨上下文 import 会退化成直接依赖）；**序号的来源必须分开**——归属表的 `id` 与学生表的 `id`
 * 是两张分表各自的主键，`MySqlStudentNumberSequence` 靠 `max(t_student.id)` 自愈，
 * 共用一个计数器会让"学生表被清空"这类事件把归属序号也一起拨回去。
 *
 * 于是计数器名不同（`enrollment:membership:<tenantId>`），自愈的基准表也不同（`t_clazz_membership`）。
 */
object MembershipNumbering {

    /** 租户 id 上限（7 位编号，口径同 platform-tenant）。 */
    const val MAX_TENANT_ID = 9_999_999L

    /** 租户 id 最小值（编号从 1000001 起）。 */
    const val MIN_TENANT_ID = 1_000_001L

    /** 序号段长度（5 位）。 */
    const val SEQUENCE_LENGTH = 5

    /** 序号基数（5 位序号 ⇒ 乘 100000）。 */
    const val SEQUENCE_BASE = 100_000L

    /** 序号上限（5 位）。 */
    const val MAX_SEQUENCE = 99_999

    /** 归属 id 最小值（`1000001 * 100000 + 1`）。 */
    const val MIN_ID = MIN_TENANT_ID * SEQUENCE_BASE + 1

    /** 归属 id 最大值。 */
    const val MAX_ID = MAX_TENANT_ID * SEQUENCE_BASE + MAX_SEQUENCE

    /**
     * 归属 id：`租户 id(7) × 100000 + 归属序号(5)`。
     *
     * 只做拼装，**不发号**——发号走 [com.kmpc.enrollment.domain.port.MembershipNumberSequencePort]。
     */
    fun membershipId(tenantId: Long, membershipSequence: Int): Long {
        requireInvariant(
            tenantId in MIN_TENANT_ID..MAX_TENANT_ID,
            "租户 id 必须是 $MIN_TENANT_ID~$MAX_TENANT_ID 之间的编号，实际为 $tenantId",
        )
        requireInvariant(
            membershipSequence in 1..MAX_SEQUENCE,
            "归属序号必须在 1~$MAX_SEQUENCE 之间（5 位），实际为 $membershipSequence",
        )
        return tenantId * SEQUENCE_BASE + membershipSequence
    }

    /**
     * 是否是归属 id（形状检查）。
     *
     * ⚠️ 归属 id 与学生 id **形状相同**（同一套编号规则），因此单看一个数字**无法**判断
     * 它是学生还是归属——要区分只能看它出自哪张表。本函数只回答"形状对不对"，
     * 不回答"是哪种 id"（判据在调用方：`membershipId` 是命令入参）。
     */
    fun isMembershipId(value: Long): Boolean = value in MIN_ID..MAX_ID

    /** 反解归属 id 所属的租户 id（`归属 id / 100000`）。 */
    fun tenantIdOf(membershipId: Long): Long {
        requireInvariant(isMembershipId(membershipId), "不是合法的归属 id：「$membershipId」")
        return membershipId / SEQUENCE_BASE
    }

    /** 是否是某租户下的归属 id（**反解归属**后比较，用于跨租户越权检查）。 */
    fun isMembershipIdOf(tenantId: Long, value: Long): Boolean =
        isMembershipId(value) && tenantIdOf(value) == tenantId

    /**
     * 解出归属序号（`归属 id % 100000`）。
     *
     * 只用于把"这是第几条归属"回读出来做展示/校验，**不**用于发放序号。
     */
    fun membershipSequenceOf(membershipId: Long): Int {
        requireInvariant(isMembershipId(membershipId), "不是合法的归属 id：「$membershipId」")
        return (membershipId % SEQUENCE_BASE).toInt()
    }
}
