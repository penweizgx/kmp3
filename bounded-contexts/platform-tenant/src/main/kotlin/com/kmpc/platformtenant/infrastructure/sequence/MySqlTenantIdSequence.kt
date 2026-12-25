package com.kmpc.platformtenant.infrastructure.sequence

import com.kmpc.platformtenant.domain.port.TenantIdSequencePort
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional

/**
 * 基于 `p_seq_counter` 行锁（`SELECT ... FOR UPDATE`）的租户 id 发放实现（7 位编号，1000001 起）。
 * 事务传播 `REQUIRES_NEW` 独立提交以缩短行锁持有（允许空洞）；`p_` 平台表绕过 JPA 直接用 `JdbcTemplate` 是安全的。
 * 详见 `docs/backend/design-notes/platform-tenant.md`。
 */
@Repository
class MySqlTenantIdSequence(
    private val jdbcTemplate: JdbcTemplate,
    private val properties: TenantSequenceProperties,
) : TenantIdSequencePort {

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    override fun nextId(): Long {
        val counterName = properties.counterName

        // 幂等播种：首次入驻时建计数行；并发首次入驻靠 ON DUPLICATE KEY 收敛到一行。
        // 注意 `next_val = next_val`（而不是 = VALUES(next_val)）：重复执行不得把计数器重置回起点，
        // 否则并发/重试会重复发出同一个编号。
        jdbcTemplate.update(
            "INSERT INTO p_seq_counter (name, next_val) VALUES (?, ?) " +
                "ON DUPLICATE KEY UPDATE next_val = next_val",
            counterName,
            properties.startCode,
        )

        val current = jdbcTemplate.queryForObject(
            "SELECT next_val FROM p_seq_counter WHERE name = ? FOR UPDATE",
            Long::class.java,
            counterName,
        ) ?: error("租户编号计数器 $counterName 读取失败")

        require(current <= properties.maxCode) {
            "租户编号已用尽：当前 $current 超过上限 ${properties.maxCode}。7 位编号的容量是设计上限，" +
                "扩容需要新号段方案（例如启用字母前缀），不能靠继续自增。"
        }

        jdbcTemplate.update(
            "UPDATE p_seq_counter SET next_val = ? WHERE name = ?",
            current + 1,
            counterName,
        )

        return current
    }
}

/**
 * 租户编号发放配置。
 *
 * `startCode` / `maxCode` 可配是为了让测试能用独立号段（测试租户固定占 `9xxxxxx`，
 * 见 AGENTS.md），而不是去改生产起始值。
 */
class TenantSequenceProperties {
    /**
     * 计数器行名（同一张 `p_seq_counter` 服务多种序列）。
     *
     * 命名规范 `<上下文>:<用途>`：这张表是**跨上下文共享**的平台表，
     * 不带前缀的名字（旧值 `tenant_code`）在序列变多之后无法判断归属。
     */
    var counterName: String = "platform-tenant:tenant-id"

    /** 首个租户 id（1000001 起）。 */
    var startCode: Long = 1_000_001L

    /** 租户 id 上限（7 位）。 */
    var maxCode: Long = 9_999_999L
}
