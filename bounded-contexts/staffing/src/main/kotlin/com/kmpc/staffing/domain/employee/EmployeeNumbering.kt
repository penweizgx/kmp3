package com.kmpc.staffing.domain.employee

import com.kmpc.platform.domain.requireInvariant

/**
 * 员工编号规则（纯函数）：`员工 id = 租户 id(7) + 员工序号(5) = 12 位`。
 * 为避免跨上下文直接依赖，本地复述租户 id 范围并由单测钉住。详见 `docs/backend/design-notes/staffing.md`。
 */
object EmployeeNumbering {

    /** 租户 id 上限（7 位编号，口径同 platform-tenant 的租户编号）。 */
    const val MAX_TENANT_ID = 9_999_999L

    /** 租户 id 最小值（编号从 1000001 起）。 */
    const val MIN_TENANT_ID = 1_000_001L

    /** 序号段长度（5 位）。 */
    const val SEQUENCE_LENGTH = 5

    /** 序号基数（5 位序号 ⇒ 乘 100000）。 */
    const val SEQUENCE_BASE = 100_000L

    /** 序号上限（5 位）。 */
    const val MAX_SEQUENCE = 99_999

    /** 员工 id 最小值（`1000001 * 100000 + 1`）。 */
    const val MIN_ID = MIN_TENANT_ID * SEQUENCE_BASE + 1

    /** 员工 id 最大值。 */
    const val MAX_ID = MAX_TENANT_ID * SEQUENCE_BASE + MAX_SEQUENCE

    /**
     * 员工 id：`租户 id(7) × 100000 + 员工序号(5)`。
     *
     * 2026-09-20 起 id 是 `bigint`（原来是定长字符串拼接）：数值仍是"租户号 + 5 位序号"的
     * 十进制拼接（`1000001 00003` = 100000100003），可读性与"自带归属"两条性质都不变。
     */
    fun employeeId(tenantId: Long, employeeSequence: Int): Long {
        requireInvariant(
            tenantId in MIN_TENANT_ID..MAX_TENANT_ID,
            "租户 id 必须是 $MIN_TENANT_ID~$MAX_TENANT_ID 之间的编号，实际为 $tenantId",
        )
        requireInvariant(
            employeeSequence in 1..MAX_SEQUENCE,
            "员工序号必须在 1~$MAX_SEQUENCE 之间（5 位），实际为 $employeeSequence",
        )
        return tenantId * SEQUENCE_BASE + employeeSequence
    }

    /**
     * 是否是"挂在某单位下的下级 id"（部门/班级）。
     *
     * org-structure 的下级编号与员工编号同构（下级 id = 单位 id × 100000 + 5 位序号），
     * 但 staffing **不**依赖它的内部类型（跨上下文只经端口）。因此这里按同一算术规则复述一次：
     * 与 [employeeId] 一样，这是**刻意的、被单测钉住的复述**，口径变了要一起改。
     */
    fun isSubNodeIdOf(unitId: Long, value: Long): Boolean =
        value / SEQUENCE_BASE == unitId && (value % SEQUENCE_BASE) in 1..MAX_SEQUENCE

    /**
     * 从**下级节点**（部门/班级）id 反解出所属租户 id。
     *
     * 下级 id = 单位 id × 100000 + 下级序号，单位 id = 租户 id × 100000 + 单位序号，
     * 因此除两次 [SEQUENCE_BASE] 就是租户 id。**不能用 [tenantIdOf]**：它按"员工/单位 id"的形状守卫，
     * 对 17 位的下级 id 会直接抛异常，而且只除一次得到的是单位 id（实测踩过这个坑）。
     */
    fun subNodeTenantIdOf(subNodeId: Long): Long = subNodeId / SEQUENCE_BASE / SEQUENCE_BASE

    /** 是否是员工 id（形状检查）。 */
    fun isEmployeeId(value: Long): Boolean = value in MIN_ID..MAX_ID

    /** 反解员工 id 所属的租户 id（`员工 id / 100000`）。 */
    fun tenantIdOf(employeeId: Long): Long {
        requireInvariant(isEmployeeId(employeeId), "不是合法的员工 id：「$employeeId」")
        return employeeId / SEQUENCE_BASE
    }

    /** 是否是某租户下的员工 id（**反解归属**后比较，用于跨租户越权检查）。 */
    fun isEmployeeIdOf(tenantId: Long, value: Long): Boolean =
        isEmployeeId(value) && tenantIdOf(value) == tenantId

    /**
     * 解出员工序号（`员工 id % 100000`）。
     *
     * 只用于把"这是第几名员工"回读出来做展示/校验，**不**用于发放序号——
     * 发放走 [com.kmpc.staffing.domain.port.EmployeeNumberSequencePort]。
     */
    fun employeeSequenceOf(employeeId: Long): Int {
        requireInvariant(isEmployeeId(employeeId), "不是合法的员工 id：「$employeeId」")
        return (employeeId % SEQUENCE_BASE).toInt()
    }
}
