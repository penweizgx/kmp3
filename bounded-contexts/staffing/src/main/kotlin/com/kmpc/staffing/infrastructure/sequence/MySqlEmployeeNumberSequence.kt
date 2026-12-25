package com.kmpc.staffing.infrastructure.sequence

import com.kmpc.staffing.domain.employee.EmployeeNumbering
import com.kmpc.staffing.domain.port.EmployeeNumberSequencePort
import com.kmpc.staffing.domain.port.EmployeeRepository
import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository

/**
 * 基于平台表 `p_seq_counter` 行锁的员工序号发放（计数器名 `staffing:employee:<tenantId>`，加入调用方事务）。
 * 发号前先查库自愈计数器下界（`maxIssued + 1`），防止计数表滞后触发 JPA merge 覆盖旧员工。
 * 详见 `docs/backend/design-notes/staffing.md`。
 */
@Repository
class MySqlEmployeeNumberSequence(
    private val jdbcTemplate: JdbcTemplate,
    /**
     * 只用来回答一个问题：**本租户已经发到几号了**（含墓碑行）。
     *
     * 依赖方向是"基础设施适配器 → 领域端口"（允许方向，与其它适配器一致）；
     * 反向不成立——[com.kmpc.staffing.infrastructure.persistence.JpaEmployeeRepository]
     * 不认识本端口，因此没有循环装配。
     */
    private val employees: EmployeeRepository,
    private val isolatedDatabase: Boolean = false,
) : EmployeeNumberSequencePort {

    private val log = LoggerFactory.getLogger(javaClass)

    override fun nextEmployeeSequence(tenantId: Long): Int {
        val counterName = "$COUNTER_PREFIX$tenantId"
        val table = if (isolatedDatabase) "t_seq_counter" else "p_seq_counter"

        // ① 兜底水位：本租户已发放过的最大序号 + 1。它**不是**计数器，只是"绝不会撞的下界"。
        //
        // 读它不加锁是**刻意**的：即使读到的是并发事务尚未提交前的旧值（偏小），
        // 也不会发出重复号——真正的号仍然取自下面被 `FOR UPDATE` 锁住的计数器行，
        // 且那里会再做一次 `max(current, floor)`。换言之这个读只影响日志里的数字，不影响正确性。
        val maxIssued = employees.maxIssuedEmployeeSequence()
        val floor = maxOf(maxIssued.toLong() + 1, FIRST_EMPLOYEE_SEQUENCE)

        // ② 幂等播种：`ON DUPLICATE KEY UPDATE next_val = next_val`（不是 = VALUES(next_val)）——
        // 重复执行不得把计数器重置回起点，否则重试会重复发出同一个序号。
        // 起点用 floor（**不是**常量 1）：这正是"计数器行缺失"时不再从 1 重发的那一步。
        jdbcTemplate.update(
            "INSERT INTO $table (name, next_val) VALUES (?, ?) " +
                "ON DUPLICATE KEY UPDATE next_val = next_val",
            counterName,
            floor,
        )

        val current = jdbcTemplate.queryForObject(
            "SELECT next_val FROM $table WHERE name = ? FOR UPDATE",
            Long::class.java,
            counterName,
        ) ?: error("员工序号计数器 $counterName 读取失败")

        // ③ 自愈：计数器**存在但落后于现实**（比缺失更隐蔽，因为行在、看起来一切正常）时抬升到 floor。
        // 不抬升就会发出已被占用的号 ⇒ 又回到上面那条"静默覆盖"的路径。
        val next = maxOf(current, floor)
        if (next != current) {
            // WARN 而不是 INFO/DEBUG：这是**运维必须知道**的自愈事件——
            // 它意味着"计数器与实际数据已经漂移过一次"，背后通常还有一次恢复/手工改库。
            log.warn(
                "员工序号计数器自愈：{} 的 next_val={} 落后于本租户已发放的最大序号（{}），" +
                    "本次抬升到 {} 后发放。请复核该租户是否发生过备份恢复/手工造数/计数器被清。",
                counterName,
                current,
                maxIssued,
                next,
            )
        }

        // ④ 上限校验对象是**将要发出的号** next（不是读到的 current）：
        // 自愈抬升后仍可能越界（例如库里已经有 99999 号员工），那同样是"序号已用尽"。
        require(next <= EmployeeNumbering.MAX_SEQUENCE.toLong()) {
            "员工序号已用尽：$counterName 将要发出的序号 $next 超过 5 位上限 ${EmployeeNumbering.MAX_SEQUENCE}" +
                (if (maxIssued > 0) "（本租户已发放过的最大序号 $maxIssued）" else "") +
                "。该租户的员工数量需要重新设计编号方案。"
        }

        jdbcTemplate.update(
            "UPDATE $table SET next_val = ? WHERE name = ?",
            next + 1,
            counterName,
        )
        return next.toInt()
    }

    private companion object {
        const val COUNTER_PREFIX = "staffing:employee:"

        /** 员工序号从 1 起（`00001` 就是租户的第一名员工，入驻时是管理员）。 */
        const val FIRST_EMPLOYEE_SEQUENCE = 1L
    }
}
