package com.kmpc.orgstructure.domain.orgnode

import com.kmpc.platform.domain.requireInvariant

/**
 * 组织节点编号规则（纯函数）：单位 id = 7 位租户 id + 5 位单位序号（总部固定 `00001`），
 * 部门/班级 id = 12 位单位 id + 5 位下级序号（部门与班级共用同一单位下的下级序号空间）。
 * 详见 `docs/backend/design-notes/org-structure.md#orgnodenumberingkt`。
 */
object OrgNodeNumbering {

    /**
     * 租户 id 上限（7 位）。
     *
     * 它同时是**溢出护栏**：下级 id = 单位 id × 100000 + 序号 ≈ 租户 id × 10^10，
     * 7 位租户（≤ 9_999_999）算出来 ≈ 10^17，离 `bigint` 上限（9.2×10^18）还有两个数量级；
     * 若租户编号哪天真扩到 9 位以上，这里会先报红，而不是静默算出溢出的负数 id。
     */
    const val MAX_TENANT_ID = 9_999_999L

    /** 租户 id 最小值（编号从 1000001 起，口径同 platform-tenant）。 */
    const val MIN_TENANT_ID = 1_000_001L

    /** 序号段长度（单位序号与下级序号都是 5 位）。 */
    const val SEQUENCE_LENGTH = 5

    /** 序号基数（5 位序号 ⇒ 每级乘 100000）。 */
    const val SEQUENCE_BASE = 100_000L

    /** 序号上限（5 位）。 */
    const val MAX_SEQUENCE = 99_999

    /** 单位 id 最小值（`1000001 * 100000 + 1`）。 */
    const val MIN_UNIT_ID = MIN_TENANT_ID * SEQUENCE_BASE + 1

    /** 单位 id 最大值。 */
    const val MAX_UNIT_ID = MAX_TENANT_ID * SEQUENCE_BASE + MAX_SEQUENCE

    /** 部门/班级 id 最大值（下级 id 的溢出边界，见 [MAX_TENANT_ID]）。 */
    const val MAX_SUB_UNIT_ID = MAX_UNIT_ID * SEQUENCE_BASE + MAX_SEQUENCE

    /** 总部固定的单位序号（每租户唯一）。 */
    const val HEADQUARTERS_UNIT_SEQUENCE = 1

    /** 校区可用的最小单位序号（`00001` 已被总部占用）。 */
    const val FIRST_CAMPUS_UNIT_SEQUENCE = 2

    /**
     * 总部 id：`租户 id + 00001`。
     *
     * 2026-09-20 起 id 是 `bigint`（原来是定长字符串拼接）。数值仍然是
     * "租户号 + 5 位序号"的十进制拼接，因此"一眼看出归属"这条性质不变：
     * `1000001 00001` 还是 100000100001，只是现在能直接进 `bigint` 主键。
     */
    fun headquartersId(tenantId: Long): Long = unitId(tenantId, HEADQUARTERS_UNIT_SEQUENCE)

    /** 单位 id：`租户 id(7) × 100000 + 单位序号(5)`。 */
    fun unitId(tenantId: Long, unitSequence: Int): Long {
        requireInvariant(
            tenantId in MIN_TENANT_ID..MAX_TENANT_ID,
            "租户 id 必须是 $MIN_TENANT_ID~$MAX_TENANT_ID 之间的编号，实际为 $tenantId",
        )
        requireInvariant(
            unitSequence in 1..MAX_SEQUENCE,
            "单位序号必须在 1~$MAX_SEQUENCE 之间（5 位），实际为 $unitSequence",
        )
        return tenantId * SEQUENCE_BASE + unitSequence
    }

    /** 部门/班级 id：`单位 id × 100000 + 下级序号(5)`。 */
    fun subUnitId(unitId: Long, subSequence: Int): Long {
        requireInvariant(
            isUnitId(unitId),
            "上级单位 id 必须是合法的单位 id（$MIN_UNIT_ID~$MAX_UNIT_ID），实际为 $unitId",
        )
        requireInvariant(
            subSequence in 1..MAX_SEQUENCE,
            "下级序号必须在 1~$MAX_SEQUENCE 之间（5 位），实际为 $subSequence",
        )
        return unitId * SEQUENCE_BASE + subSequence
    }

    /** 是否是"单位 id"——组织树里唯一能当父节点的形状。 */
    fun isUnitId(value: Long): Boolean = value in MIN_UNIT_ID..MAX_UNIT_ID

    /** 是否是"下级 id"（部门/班级）。 */
    fun isSubUnitId(value: Long): Boolean = value in (MIN_UNIT_ID * SEQUENCE_BASE + 1)..MAX_SUB_UNIT_ID

    /** 反解下级 id（部门/班级）所属的单位 id（`下级 id / 100000`）。 */
    fun unitIdOf(subUnitId: Long): Long {
        requireInvariant(isSubUnitId(subUnitId), "不是合法的下级 id：「$subUnitId」")
        return subUnitId / SEQUENCE_BASE
    }

    /** 反解单位 id 所属的租户 id（`单位 id / 100000`）。 */
    fun tenantIdOf(unitId: Long): Long {
        requireInvariant(isUnitId(unitId), "不是合法的单位 id：「$unitId」")
        return unitId / SEQUENCE_BASE
    }

    /**
     * 解出单位序号（`单位 id % 100000`）。
     *
     * 用途是把"这个单位是第几个"回读出来做校验（例如校区不得占用总部的 `00001`），
     * **不**用于发放序号——发放走 [com.kmpc.orgstructure.domain.port.OrgNumberSequencePort]。
     */
    fun unitSequenceOf(unitId: Long): Int {
        requireInvariant(isUnitId(unitId), "不是合法的单位 id：「$unitId」")
        return (unitId % SEQUENCE_BASE).toInt()
    }

    /** 是否是某租户下的单位 id（**反解归属**后比较，用于跨租户越权检查）。 */
    fun isUnitIdOf(tenantId: Long, value: Long): Boolean =
        isUnitId(value) && tenantIdOf(value) == tenantId
}
