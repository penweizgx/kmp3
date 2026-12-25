package com.kmpc.platformtenant.infrastructure.persistence

import com.kmpc.contracts.vo.TenantStatus
import com.kmpc.platform.persistence.jpa.OptAuditedEntity
import com.kmpc.platform.persistence.tenant.TenantTable
import com.kmpc.platform.persistence.tenant.TenantTableScope
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.time.Instant

/**
 * `p_tenant` 行 —— 租户注册表（platform-tenant RM1 的写侧根表）。
 *
 * **平台级表**（`@TenantTable(PLATFORM)`）：入驻发生在"租户还不存在"的时刻，
 * 此时没有租户上下文、更没有租户分表，租户注册表本身不可能按租户隔离。
 *
 * 三条关键设计：
 * - `tenant_id` 是**应用侧生成的 7 位编号**（`TenantIdSequencePort` 发放），不是自增：
 *   它要进分表名（`t_x_<tenantId>`）与单位 id 前缀，自增主键会把"当前部署的插入顺序"
 *   泄漏成租户编号，且无法在写之前知道它。
 * - **不再有 `tenant_code` 短码列**：编号本身就是可读的 7 位数字，唯一性由主键承担
 *   （旧设计用"雪花 id + 6 位短码"两套编号，迟早对不上）。
 * - `@Version` 乐观锁：激活与将来的停用/注销都会改状态，并发改状态必须能被发现而不是互相覆盖。
 */
@Entity
@Table(name = "p_tenant")
@TenantTable(TenantTableScope.PLATFORM)
class TenantEntity : OptAuditedEntity() {

    /**
     * 租户 id：7 位数字编号（1000001 起）。
     *
     * 列名与属性名都是 `id`（单列代理主键规则，见 ADR-0005 §14）。
     */
    @Id
    @Column(name = "id", nullable = false, length = 32)
    var id: Long = 0

    @Column(name = "name", nullable = false, length = 128)
    var name: String = ""

    @Column(name = "instance_key", nullable = false, length = 64, updatable = false)
    var instanceKey: String = "default"

    @Column(name = "address", length = 255)
    var address: String? = null

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 16)
    var status: TenantStatus = TenantStatus.ONBOARDING

    /** 创建者账号 id（identity 侧账号，手机号唯一性由 identity 保证，见 R1）。 */
    @Column(name = "creator_account_id", nullable = false, length = 32)
    var creatorAccountId: Long = 0

    @Column(name = "registered_at", nullable = false)
    var registeredAt: Instant = Instant.EPOCH

    @Column(name = "activated_at")
    var activatedAt: Instant? = null

}
