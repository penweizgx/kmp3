package com.kmpc.contracts.port

/**
 * 账号在某租户内拥有的身份类型（移动端 V1.0 统一入口与双身份切换）。
 */
enum class TenantIdentity {
    STAFF,
    PARENT,
}

/**
 * 家长目录端口（identity-access 消费，组合根基于平台索引表 + 租户库实现）。
 *
 * 默认提供 [NOOP] 实现，确保不装载组合根的单模块测试无需额外装配即可运行。
 */
interface ParentDirectoryPort {

    /** 查询该手机号在平台上关联的全部租户 ID（来自平台索引表，不遍历租户库）。 */
    fun findParentTenantIds(phone: String): Set<Long> = emptySet()

    /** 实时核验该手机号在指定租户是否存在至少一条未删除的有效家长联系人。 */
    fun hasActiveGuardianInTenant(phone: String, tenantId: Long): Boolean = false

    companion object {
        val NOOP: ParentDirectoryPort = object : ParentDirectoryPort {}
    }
}

/**
 * 平台侧「家长手机号-租户索引」同步端口（enrollment 写侧提交后调用，幂等重算）。
 */
interface GuardianTenantIndexPort {

    /**
     * 按当前租户库真实有效联系人数重算并同步指定手机号的平台索引行。
     * 必须在租户事务提交后调用（遵守 ADR-0009 独立本地事务约束）。
     */
    fun syncPhones(tenantId: Long, phones: Collection<String>) {}

    companion object {
        val NOOP: GuardianTenantIndexPort = object : GuardianTenantIndexPort {}
    }
}
