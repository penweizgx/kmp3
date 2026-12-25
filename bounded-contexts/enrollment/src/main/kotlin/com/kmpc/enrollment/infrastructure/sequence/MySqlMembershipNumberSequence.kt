package com.kmpc.enrollment.infrastructure.sequence

import com.kmpc.enrollment.domain.membership.MembershipNumbering
import com.kmpc.enrollment.domain.port.ClazzMembershipRepository
import com.kmpc.enrollment.domain.port.MembershipNumberSequencePort
import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository

/**
 * 基于 `p_seq_counter` 行锁的归属序号发放。
 *
 * ## 与学生序号发放**逐条同构**，只有三处不同
 *
 * | | 学生 | 归属 |
 * |---|---|---|
 * | 计数器名 | `enrollment:student:<tenantId>` | `enrollment:membership:<tenantId>` |
 * | 兜底水位来源 | `t_student` 的 `max(id)` | `t_clazz_membership` 的 `max(id)` |
 * | 上限文案 | "该租户的学生数量…" | "该租户的归属数量…" |
 *
 * 其余（`ON DUPLICATE KEY UPDATE next_val = next_val` 的幂等播种、`FOR UPDATE` 行锁、
 * 自愈 WARN、上限校验对象是"将要发出的号"、加入调用方事务而不 `REQUIRES_NEW`）
 * 的理由与 [MySqlStudentNumberSequence] 的 KDoc 完全一致，此处不复述——
 * 那一份是**先例**，改口径时两处要一起改（各自都有真库用例钉住）。
 *
 * ## 为什么归属与学生**不能**共用一个计数器
 *
 * 两者的兜底水位来自**不同的表**：共用计数器时，`max(t_student.id)` 与
 * `max(t_clazz_membership.id)` 谁大就听谁的，而两张表会各自被清空/恢复；
 * 于是"学生表被清空"会把归属序号一起拨回去。见 [MembershipNumbering] 的 KDoc。
 */
@Repository
class MySqlMembershipNumberSequence(
    private val jdbcTemplate: JdbcTemplate,
    /**
     * 只用来回答一个问题：**本租户的归属已经发到几号了**。
     *
     * 依赖方向是"基础设施适配器 → 领域端口"（允许方向），没有循环装配。
     */
    private val memberships: ClazzMembershipRepository,
    databaseIsolation: Boolean = false,
) : MembershipNumberSequencePort {
    private val counterTable = if (databaseIsolation) "t_seq_counter" else "p_seq_counter"


    private val log = LoggerFactory.getLogger(javaClass)

    override fun nextMembershipSequence(tenantId: Long): Int {
        val counterName = "$COUNTER_PREFIX$tenantId"

        // ① 兜底水位：本租户已发放过的最大序号 + 1（"绝不会撞的下界"，不是计数器）。
        val maxIssued = memberships.maxIssuedMembershipSequence()
        val floor = maxOf(maxIssued.toLong() + 1, FIRST_MEMBERSHIP_SEQUENCE)

        // ② 幂等播种：重复执行不得把计数器重置回起点（`next_val = next_val`，不是 `VALUES(next_val)`）。
        jdbcTemplate.update(
            "INSERT INTO $counterTable (name, next_val) VALUES (?, ?) " +
                "ON DUPLICATE KEY UPDATE next_val = next_val",
            counterName,
            floor,
        )

        val current = jdbcTemplate.queryForObject(
            "SELECT next_val FROM $counterTable WHERE name = ? FOR UPDATE",
            Long::class.java,
            counterName,
        ) ?: error("归属序号计数器 $counterName 读取失败")

        // ③ 自愈：计数器存在但落后于现实时抬升到 floor（否则发出已被占用的号 ⇒ 静默覆盖）。
        val next = maxOf(current, floor)
        if (next != current) {
            log.warn(
                "归属序号计数器自愈：{} 的 next_val={} 落后于本租户已发放的最大序号（{}），" +
                    "本次抬升到 {} 后发放。请复核该租户是否发生过备份恢复/手工造数/计数器被清。",
                counterName,
                current,
                maxIssued,
                next,
            )
        }

        // ④ 上限校验对象是**将要发出的号** next（自愈抬升后仍可能越界）。
        require(next <= MembershipNumbering.MAX_SEQUENCE.toLong()) {
            "归属序号已用尽：$counterName 将要发出的序号 $next 超过 5 位上限 ${MembershipNumbering.MAX_SEQUENCE}" +
                (if (maxIssued > 0) "（本租户已发放过的最大序号 $maxIssued）" else "") +
                "。该租户的归属数量需要重新设计编号方案。"
        }

        jdbcTemplate.update(
            "UPDATE $counterTable SET next_val = ? WHERE name = ?",
            next + 1,
            counterName,
        )
        return next.toInt()
    }

    private companion object {
        const val COUNTER_PREFIX = "enrollment:membership:"

        /** 归属序号从 1 起（`00001` 是租户的第一条归属）。 */
        const val FIRST_MEMBERSHIP_SEQUENCE = 1L
    }
}
