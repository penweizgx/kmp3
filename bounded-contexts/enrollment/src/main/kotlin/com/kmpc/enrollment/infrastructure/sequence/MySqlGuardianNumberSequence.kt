package com.kmpc.enrollment.infrastructure.sequence

import com.kmpc.enrollment.domain.guardian.GuardianNumbering
import com.kmpc.enrollment.domain.port.GuardianContactNumberSequencePort
import com.kmpc.enrollment.domain.port.GuardianContactRepository
import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository

/**
 * 基于 `p_seq_counter` 行锁的联系人序号发放（`enrollment:guardian:<tenantId>`，加入调用方 `REQUIRED` 事务）。
 * 发号前先查库取兜底水位防计数器脱节导致静默覆盖；详述见 `docs/backend/design-notes/enrollment.md` §5.6。
 */
@Repository
class MySqlGuardianNumberSequence(
    private val jdbcTemplate: JdbcTemplate,
    /**
     * 只用来回答一个问题：**本租户已经发到几号了**。
     *
     * 依赖方向是"基础设施适配器 → 领域端口"（允许方向）；反向不成立，因此没有循环装配。
     */
    private val guardians: GuardianContactRepository,
    databaseIsolation: Boolean = false,
) : GuardianContactNumberSequencePort {
    private val counterTable = if (databaseIsolation) "t_seq_counter" else "p_seq_counter"


    private val log = LoggerFactory.getLogger(javaClass)

    override fun nextGuardianContactSequence(tenantId: Long): Int {
        val counterName = "$COUNTER_PREFIX$tenantId"

        // ① 兜底水位：本租户已发放过的最大序号 + 1。它**不是**计数器，只是"绝不会撞的下界"。
        //    这里不加锁是刻意的：读到并发事务尚未提交前的旧值（偏小）也不会发重号——
        //    真正的号取自下面被 `FOR UPDATE` 锁住的计数器行，那里会再做一次 `max(current, floor)`。
        val maxIssued = guardians.maxIssuedGuardianSequence()
        val floor = maxOf(maxIssued.toLong() + 1, FIRST_GUARDIAN_SEQUENCE)

        // ② 幂等播种：`ON DUPLICATE KEY UPDATE next_val = next_val`（不是 = VALUES(next_val)）——
        //    重复执行不得把计数器重置回起点。起点用 floor（**不是**常量 1）：这正是
        //    "计数器行缺失"时不再从 1 重发的那一步。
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
        ) ?: error("联系人序号计数器 $counterName 读取失败")

        // ③ 自愈：计数器**存在但落后于现实**（比缺失更隐蔽）时抬升到 floor。
        //    不抬升就会发出已被占用的号 ⇒ 又回到上面那条"静默覆盖"的路径。
        val next = maxOf(current, floor)
        if (next != current) {
            // WARN 而不是 INFO/DEBUG：这是**运维必须知道**的自愈事件——
            // 它意味着"计数器与实际数据已经漂移过一次"，背后通常还有一次恢复/手工改库。
            log.warn(
                "联系人序号计数器自愈：{} 的 next_val={} 落后于本租户已发放的最大序号（{}），" +
                    "本次抬升到 {} 后发放。请复核该租户是否发生过备份恢复/手工造数/计数器被清。",
                counterName,
                current,
                maxIssued,
                next,
            )
        }

        // ④ 上限校验对象是**将要发出的号** next（不是读到的 current）：自愈抬升后仍可能越界。
        require(next <= GuardianNumbering.MAX_SEQUENCE.toLong()) {
            "联系人序号已用尽：$counterName 将要发出的序号 $next 超过 5 位上限 " +
                "${GuardianNumbering.MAX_SEQUENCE}" +
                (if (maxIssued > 0) "（本租户已发放过的最大序号 $maxIssued）" else "") +
                "。该租户的家长联系人数量需要重新设计编号方案。"
        }

        jdbcTemplate.update(
            "UPDATE $counterTable SET next_val = ? WHERE name = ?",
            next + 1,
            counterName,
        )
        return next.toInt()
    }

    private companion object {
        const val COUNTER_PREFIX = "enrollment:guardian:"

        /** 联系人序号从 1 起（`00001` 是租户的第一个联系人）。 */
        const val FIRST_GUARDIAN_SEQUENCE = 1L
    }
}
