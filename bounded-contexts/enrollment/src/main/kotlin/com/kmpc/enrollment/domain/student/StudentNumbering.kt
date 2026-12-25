package com.kmpc.enrollment.domain.student

import com.kmpc.platform.domain.requireInvariant

/**
 * 学生编号规则（纯函数）：`学生 id = 租户 id(7) + 学生序号(5) = 12 位`，与 org-structure / staffing 同构。
 * 按 `_contracts` 边界纪律刻意复述（由 `StudentNumberingTest` 守卫），租户分表内唯一且自带租户前缀。
 * 详述见 `docs/backend/design-notes/enrollment.md` §4.4。
 */
object StudentNumbering {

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

    /** 学生 id 最小值（`1000001 * 100000 + 1`）。 */
    const val MIN_ID = MIN_TENANT_ID * SEQUENCE_BASE + 1

    /** 学生 id 最大值。 */
    const val MAX_ID = MAX_TENANT_ID * SEQUENCE_BASE + MAX_SEQUENCE

    /**
     * 学生 id：`租户 id(7) × 100000 + 学生序号(5)`。
     *
     * 只做拼装，**不发号**——发号走 [com.kmpc.enrollment.domain.port.StudentNumberSequencePort]
     * （`p_seq_counter` 行锁，事务与学籍行同生共死）。
     */
    fun studentId(tenantId: Long, studentSequence: Int): Long {
        requireInvariant(
            tenantId in MIN_TENANT_ID..MAX_TENANT_ID,
            "租户 id 必须是 $MIN_TENANT_ID~$MAX_TENANT_ID 之间的编号，实际为 $tenantId",
        )
        requireInvariant(
            studentSequence in 1..MAX_SEQUENCE,
            "学生序号必须在 1~$MAX_SEQUENCE 之间（5 位），实际为 $studentSequence",
        )
        return tenantId * SEQUENCE_BASE + studentSequence
    }

    /** 是否是学生 id（形状检查）。 */
    fun isStudentId(value: Long): Boolean = value in MIN_ID..MAX_ID

    /** 反解学生 id 所属的租户 id（`学生 id / 100000`）。 */
    fun tenantIdOf(studentId: Long): Long {
        requireInvariant(isStudentId(studentId), "不是合法的学生 id：「$studentId」")
        return studentId / SEQUENCE_BASE
    }

    /** 是否是某租户下的学生 id（**反解归属**后比较，用于跨租户越权检查）。 */
    fun isStudentIdOf(tenantId: Long, value: Long): Boolean =
        isStudentId(value) && tenantIdOf(value) == tenantId

    /**
     * 解出学生序号（`学生 id % 100000`）。
     *
     * 只用于把"这是第几名学生"回读出来做展示/校验，**不**用于发放序号。
     */
    fun studentSequenceOf(studentId: Long): Int {
        requireInvariant(isStudentId(studentId), "不是合法的学生 id：「$studentId」")
        return (studentId % SEQUENCE_BASE).toInt()
    }
}
