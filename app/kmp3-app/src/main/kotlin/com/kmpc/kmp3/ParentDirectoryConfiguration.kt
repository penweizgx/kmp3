package com.kmpc.kmp3

import com.kmpc.contracts.port.GuardianTenantIndexPort
import com.kmpc.contracts.port.ParentDirectoryPort
import com.kmpc.platform.persistence.tenant.TenantContext
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.context.annotation.Configuration
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service

/**
 * 家长手机号-租户索引与家长身份核验适配器（组合根实现，遵守 ADR-0009 独立事务边界）。
 *
 * - 发现可进入租户（[findParentTenantIds]）：仅查平台库 `p_guardian_tenant_index`，不遍历租户库；
 * - 单租户准入核验（[hasActiveGuardianInTenant]）：实时查目标租户库 `t_guardian_contact`，
 *   保证删除最后一条联系人后撤权即时生效；
 * - 索引同步（[syncPhones]）：在租户事务提交后按目标租户真实计数幂等重算平台索引行。
 */
@Service
class JdbcParentDirectoryAdapter(
    @Qualifier("platformJdbcTemplate") private val platformJdbc: JdbcTemplate,
    @Qualifier("tenantJdbcTemplate") private val tenantJdbc: JdbcTemplate,
) : ParentDirectoryPort, GuardianTenantIndexPort {

    override fun findParentTenantIds(phone: String): Set<Long> {
        if (phone.isBlank()) return emptySet()
        return platformJdbc.queryForList(
            "SELECT tenant_id FROM p_guardian_tenant_index WHERE phone = ? AND active_contact_count > 0 ORDER BY tenant_id ASC",
            Long::class.javaObjectType,
            phone,
        ).filterNotNull().toCollection(LinkedHashSet())
    }

    override fun hasActiveGuardianInTenant(phone: String, tenantId: Long): Boolean {
        if (phone.isBlank() || tenantId <= 0) return false
        return TenantContext.runWith(tenantId) {
            val count = tenantJdbc.queryForObject(
                "SELECT COUNT(*) FROM t_guardian_contact WHERE tenant_id = ? AND phone = ? AND opt_deleted = 0",
                Long::class.javaObjectType,
                tenantId,
                phone,
            ) ?: 0L
            count > 0L
        }
    }

    override fun syncPhones(tenantId: Long, phones: Collection<String>) {
        if (tenantId <= 0 || phones.isEmpty()) return
        val now = System.currentTimeMillis()
        phones.asSequence().map { it.trim() }.filter { it.isNotEmpty() }.distinct().forEach { phone ->
            val count = TenantContext.runWith(tenantId) {
                tenantJdbc.queryForObject(
                    "SELECT COUNT(*) FROM t_guardian_contact WHERE tenant_id = ? AND phone = ? AND opt_deleted = 0",
                    Int::class.javaObjectType,
                    tenantId,
                    phone,
                ) ?: 0
            }
            if (count > 0) {
                platformJdbc.update(
                    """
                    INSERT INTO p_guardian_tenant_index (phone, tenant_id, active_contact_count, updated_at)
                    VALUES (?, ?, ?, ?)
                    ON DUPLICATE KEY UPDATE active_contact_count = VALUES(active_contact_count),
                                            updated_at = VALUES(updated_at)
                    """.trimIndent(),
                    phone,
                    tenantId,
                    count,
                    now,
                )
            } else {
                platformJdbc.update(
                    "DELETE FROM p_guardian_tenant_index WHERE phone = ? AND tenant_id = ?",
                    phone,
                    tenantId,
                )
            }
        }
    }
}

@Configuration
class ParentDirectoryConfiguration
