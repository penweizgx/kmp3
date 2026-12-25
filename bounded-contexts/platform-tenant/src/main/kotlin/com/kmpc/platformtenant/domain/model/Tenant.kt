package com.kmpc.platformtenant.domain.model

import com.kmpc.contracts.event.TenantActivatedEvt
import com.kmpc.contracts.event.TenantRegisteredEvt
import com.kmpc.contracts.vo.TenantStatus
import com.kmpc.platform.domain.BaseAggregateRoot
import com.kmpc.platform.domain.requireInvariant
import java.time.Instant

/**
 * 租户聚合（E1/E3）：`tenantId` 为 7 位顺序编号；状态机 `ONBOARDING → ACTIVE`（仅 [activate] 在步骤收齐后放行，R5）。
 * `SUSPENDED` / `CLOSED` 尚未在本阶段实现；状态字段仅经本类方法配合 [requireInvariant] 修改。
 * 详见 `docs/backend/design-notes/platform-tenant.md`。
 */
class Tenant private constructor(
    tenantId: Long,
    /** 机构名称。 */
    val name: String,
    val address: String?,
    /** 创建者（管理员）账号 id；手机号唯一性（R1）由 identity 侧保证。 */
    val creatorAccountId: Long,
    val registeredAt: Instant,
) : BaseAggregateRoot(tenantId) {

    /** 租户生命周期状态。初始恒为 `ONBOARDING`（E1 的事实）。 */
    var status: TenantStatus = TenantStatus.ONBOARDING
        private set

    /** 激活时间；未激活为 null。 */
    var activatedAt: Instant? = null
        private set

    /**
     * 创建租户（UC-01 第 3 步）：落 `ONBOARDING` 状态并记录 E1。
     *
     * **调用方的前置责任**：租户分表必须已经存在。各上下文订阅 E1 后会立刻往自己的
     * 租户分表写初始化数据（org-structure 建总部 `00001`、staffing 建管理员员工），
     * 表不存在则全部失败。
     * 因此入驻流程**先建表、后发布 E1**（`StartOnboardingCmd` 保证）；
     * 顺序反了不会在这里报错，只会在订阅方处失败，所以这条约束写在这里留给后来人。
     */
    companion object {
        /** 租户 id 格式：7 位数字编号（1000001 起）。 */
        /** 租户编号下界（7 位编号从 1000001 起）。 */
        const val MIN_TENANT_ID = 1_000_001L

        /** 租户编号上界（7 位）。 */
        const val MAX_TENANT_ID = 9_999_999L

        fun register(
            tenantId: Long,
            name: String,
            creatorAccountId: Long,
            registeredAt: Instant,
            address: String? = null,
        ): Tenant {
            requireInvariant(
                tenantId in MIN_TENANT_ID..MAX_TENANT_ID,
                "租户 id 必须是 $MIN_TENANT_ID~$MAX_TENANT_ID 之间的编号，实际为「$tenantId」",
            )
            requireInvariant(name.isNotBlank(), "机构名称不能为空")
            requireInvariant(creatorAccountId > 0, "创建者账号 id 不能为空")

            val tenant = Tenant(
                tenantId = tenantId,
                name = name,
                address = address,
                creatorAccountId = creatorAccountId,
                registeredAt = registeredAt,
            )
            tenant.register(
                TenantRegisteredEvt(
                    tenantId = tenantId,
                    name = name,
                    address = address,
                    creatorAccountId = creatorAccountId,
                    registeredAt = registeredAt,
                )
            )
            return tenant
        }

        /**
         * 从持久化状态重建聚合（**不产生事件**）。
         *
         * 重建与创建走不同路径是刻意的：如果重建也复用 [register]，
         * 每次读租户都会"重新发布一次 E1"，Outbox 里会堆出重复的注册事件。
         *
         * 重建路径**不做 id 格式守卫**：库里已有的历史行可能早于某条新守卫上线，
         * 在读路径上抛不变量异常会让"改这个租户"永远不可能（数据再也修不回来）。
         */
        fun rehydrate(
            tenantId: Long,
            name: String,
            address: String?,
            creatorAccountId: Long,
            registeredAt: Instant,
            status: TenantStatus,
            activatedAt: Instant?,
        ): Tenant = Tenant(tenantId, name, address, creatorAccountId, registeredAt).apply {
            this.status = status
            this.activatedAt = activatedAt
        }
    }

    /**
     * 激活租户（UC-01 末步，E3）。
     *
     * @param onboardingReady 入驻案是否已收齐全部必需步骤（`OnboardingCase.isReady()`）。
     *   由应用层取入驻案后传入，而不是由本聚合去查——跨聚合的读写只能由应用层编排，
     *   但**判定必须留在这里**：把"未就绪也能激活"的开关交给调用方是最容易被绕过的不变量。
     */
    fun activate(onboardingReady: Boolean, at: Instant) {
        requireInvariant(
            status == TenantStatus.ONBOARDING,
            "只有 ONBOARDING 状态的租户可以激活，当前状态为 $status（租户 $id）",
        )
        requireInvariant(
            onboardingReady,
            "入驻步骤未收齐，不得激活租户 $id（R5：失败或缺失的步骤需人工修复后重报）",
        )

        status = TenantStatus.ACTIVE
        activatedAt = at
        register(TenantActivatedEvt(tenantId = id, activatedAt = at))
    }

    /** 对外视图用：是否处于可登录状态（登录拦截判定，见 `TenantViewPort.statusOf`）。 */
    fun isActive(): Boolean = status == TenantStatus.ACTIVE
}
