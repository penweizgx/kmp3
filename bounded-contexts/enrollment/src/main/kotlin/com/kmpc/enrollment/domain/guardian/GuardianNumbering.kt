package com.kmpc.enrollment.domain.guardian

import com.kmpc.platform.domain.requireInvariant

/**
 * 家长联系人编号规则（**纯函数，无状态**）。
 *
 * ## 规则（与学生编号、归属编号同构）
 *
 * ```
 * 联系人 id = 租户 id(7) + 联系人序号(5) = 12 位
 * ```
 *
 * ## 为什么再写一份、再开一个计数器
 *
 * **编号函数**是同一套规则的第三次复述（理由与 `StudentNumbering` / `MembershipNumbering`
 * 的 KDoc 相同：`_contracts` 不许放业务规则，跨上下文 import 会退化成直接依赖）；
 * **序号的来源必须分开**——三张表的 `id` 是三张分表各自的主键，自愈基准表不同，
 * 共用一个计数器会让"某张表被清空/恢复"把别的表的序号一起拨回去。
 *
 * 于是计数器名不同（`enrollment:guardian:<tenantId>`），自愈基准表也不同（`t_guardian_contact`）。
 */
object GuardianNumbering {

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

    /** 联系人 id 最小值（`1000001 * 100000 + 1`）。 */
    const val MIN_ID = MIN_TENANT_ID * SEQUENCE_BASE + 1

    /** 联系人 id 最大值。 */
    const val MAX_ID = MAX_TENANT_ID * SEQUENCE_BASE + MAX_SEQUENCE

    /**
     * 联系人 id：`租户 id(7) × 100000 + 联系人序号(5)`。
     *
     * 只做拼装，**不发号**——发号走
     * [com.kmpc.enrollment.domain.port.GuardianContactNumberSequencePort]。
     */
    fun guardianContactId(tenantId: Long, contactSequence: Int): Long {
        requireInvariant(
            tenantId in MIN_TENANT_ID..MAX_TENANT_ID,
            "租户 id 必须是 $MIN_TENANT_ID~$MAX_TENANT_ID 之间的编号，实际为 $tenantId",
        )
        requireInvariant(
            contactSequence in 1..MAX_SEQUENCE,
            "联系人序号必须在 1~$MAX_SEQUENCE 之间（5 位），实际为 $contactSequence",
        )
        return tenantId * SEQUENCE_BASE + contactSequence
    }

    /**
     * 是否是联系人 id（形状检查）。
     *
     * ⚠️ 三种 id（学生/归属/联系人）**形状完全相同**，单看一个数字**无法**判断它是哪一种——
     * 要区分只能看它出自哪张表。本函数只回答"形状对不对"。
     */
    fun isGuardianContactId(value: Long): Boolean = value in MIN_ID..MAX_ID

    /** 反解联系人 id 所属的租户 id（`联系人 id / 100000`）。 */
    fun tenantIdOf(contactId: Long): Long {
        requireInvariant(isGuardianContactId(contactId), "不是合法的联系人 id：「$contactId」")
        return contactId / SEQUENCE_BASE
    }

    /** 是否是某租户下的联系人 id（**反解归属**后比较，用于跨租户越权检查）。 */
    fun isGuardianContactIdOf(tenantId: Long, value: Long): Boolean =
        isGuardianContactId(value) && tenantIdOf(value) == tenantId

    /**
     * 解出联系人序号（`联系人 id % 100000`）。
     *
     * 只用于把"这是第几条联系人"回读出来做展示/校验，**不**用于发放序号。
     */
    fun guardianContactSequenceOf(contactId: Long): Int {
        requireInvariant(isGuardianContactId(contactId), "不是合法的联系人 id：「$contactId」")
        return (contactId % SEQUENCE_BASE).toInt()
    }
}
