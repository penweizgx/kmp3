package com.kmpc.orgstructure.infrastructure.sequence

import com.kmpc.orgstructure.domain.orgnode.OrgNodeNumbering
import com.kmpc.orgstructure.domain.port.OrgNumberSequencePort
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository

/**
 * 基于 `p_seq_counter` 行锁的序号发放（单位序号 / 下级序号）。
 *
 * ## 计数器命名
 *
 * `org-structure:unit:<tenantId>` 与 `org-structure:sub:<tenantId>:<unitId>`。
 * 名字里带租户与单位，是为了让运维能直接 `SELECT * FROM p_seq_counter WHERE name LIKE 'org-structure:%'`
 * 看出"某个租户/某个单位发到几号了"——序列是排查"编号跳号/重复"的第一现场。
 *
 * ## 事务传播：加入调用方事务（默认 REQUIRED），**刻意不用 REQUIRES_NEW**
 *
 * 与租户编号（platform-tenant）的选择相反，理由是失败语义不同：
 * - 租户编号**先于**建表 DDL 发放（DDL 隐式提交，无法与业务同事务），只能独立提交；
 * - 组织序号**与节点插入同事务**，回滚时序号也回滚——不留空洞，且行锁只持有到调用方提交。
 *
 * 代价是同一租户内并发建节点会被行锁串行化（微秒级）。这对"建校区/建部门"这种低频管理动作
 * 完全可以接受，而换来的是"编号连续且不重号"这个更容易被验证的性质。
 *
 * ## 原生 SQL 说明
 *
 * `p_seq_counter` 是平台表（`p_` 前缀永不加租户后缀），因此这里绕过 JPA 直接用
 * `JdbcTemplate` 是安全的；换成 `t_` 前缀的表就会绕过租户改写（AGENTS.md 要求逐条审查）。
 */
@Repository
class MySqlOrgNumberSequence(
    private val jdbcTemplate: JdbcTemplate,
    databaseIsolation: Boolean = false,
) : OrgNumberSequencePort {
    private val counterTable = if (databaseIsolation) "t_seq_counter" else "p_seq_counter"


    override fun nextUnitSequence(tenantId: Long): Int = next(
        counterName = "$UNIT_PREFIX$tenantId",
        startValue = OrgNodeNumbering.FIRST_CAMPUS_UNIT_SEQUENCE.toLong(),
    ).toInt()

    override fun nextSubSequence(tenantId: Long, unitId: Long): Int = next(
        counterName = "$SUB_PREFIX$tenantId:$unitId",
        startValue = FIRST_SUB_SEQUENCE,
    ).toInt()

    /**
     * 行锁自增。
     *
     * 幂等播种用 `ON DUPLICATE KEY UPDATE next_val = next_val`（而不是 `= VALUES(next_val)`）：
     * 重复执行不得把计数器重置回起点，否则并发/重试会重复发出同一个序号。
     */
    private fun next(counterName: String, startValue: Long): Long {
        jdbcTemplate.update(
            "INSERT INTO $counterTable (name, next_val) VALUES (?, ?) " +
                "ON DUPLICATE KEY UPDATE next_val = next_val",
            counterName,
            startValue,
        )

        val current = jdbcTemplate.queryForObject(
            "SELECT next_val FROM $counterTable WHERE name = ? FOR UPDATE",
            Long::class.java,
            counterName,
        ) ?: error("组织序号计数器 $counterName 读取失败")

        require(current <= OrgNodeNumbering.MAX_SEQUENCE.toLong()) {
            "组织序号已用尽：$counterName 当前 $current 超过 5 位上限 ${OrgNodeNumbering.MAX_SEQUENCE}。" +
                "该单位的组织单元数量需要重新设计编号方案。"
        }

        jdbcTemplate.update(
            "UPDATE $counterTable SET next_val = ? WHERE name = ?",
            current + 1,
            counterName,
        )
        return current
    }

    private companion object {
        const val UNIT_PREFIX = "org-structure:unit:"
        const val SUB_PREFIX = "org-structure:sub:"

        /** 下级序号从 1 起（总部/校区的单位序号与它无关，作用域不同）。 */
        const val FIRST_SUB_SEQUENCE = 1L
    }
}
