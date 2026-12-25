package com.kmpc.identityaccess.infrastructure.jpa

import com.kmpc.identityaccess.domain.platform.PlatformOperator
import com.kmpc.platform.persistence.jpa.OptAuditedEntity
import com.kmpc.platform.persistence.tenant.TenantTable
import com.kmpc.platform.persistence.tenant.TenantTableScope
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.time.Instant

/**
 * `p_platform_operator` 平台授权表实体（只读；授予/撤销走运维 SQL）。
 * 独立于 `p_account` 以支持审计与无损撤销；代理主键 `id` + 唯一键 `(account_id, role_code, opt_deleted)`。
 * 详见 `docs/backend/design-notes/identity-access.md`。
 */
@Entity
@Table(name = "p_platform_operator")
@TenantTable(TenantTableScope.PLATFORM)
class PlatformOperatorEntity : OptAuditedEntity() {

    /** 行 id（雪花 id，应用侧生成；RUNBOOK 手工插入时可用账号 id 代替，只要全局唯一）。 */
    @Id
    @Column(name = "id", nullable = false)
    var id: Long = 0
        private set

    /** 被授权的账号 id（`p_account.id`）。 */
    @Column(name = "account_id", nullable = false)
    var accountId: Long = 0
        private set

    /** 平台角色 code（见 `PlatformRoleCodes`）。 */
    @Column(name = "role_code", length = 64, nullable = false)
    var roleCode: String = ""
        private set

    /** 是否生效；`false` = 已撤销（保留行做审计）。 */
    @Column(name = "enabled", nullable = false)
    var enabled: Boolean = false
        private set

    /** 授权生效时间。 */
    @Column(name = "granted_at", nullable = false)
    var grantedAt: Instant = Instant.EPOCH
        private set

    /** 授权人账号 id；手工插入时为 null。 */
    @Column(name = "granted_by_account_id", nullable = true)
    var grantedByAccountId: Long? = null
        private set

    /** 备注。 */
    @Column(name = "remark", length = 255, nullable = true)
    var remark: String? = null
        private set

    /** 转领域值对象。 */
    fun toDomain(): PlatformOperator = PlatformOperator(
        accountId = accountId,
        roleCode = roleCode,
        enabled = enabled,
        grantedAt = grantedAt,
        grantedByAccountId = grantedByAccountId,
        remark = remark,
    )
}
