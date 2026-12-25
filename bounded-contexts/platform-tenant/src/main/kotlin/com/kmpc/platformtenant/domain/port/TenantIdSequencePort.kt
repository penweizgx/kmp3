package com.kmpc.platformtenant.domain.port

/**
 * 租户 id 发放端口：全平台级顺序发放 7 位数字编号（1000001~9999999），兼作分表/库标识、单位 id 前缀与人工凭据。
 * 独立成端口以显式暴露跨实例行锁分配语义；允许失败/重试产生编号空洞（避免将 DDL 拖入发放事务）。
 * 详见 `docs/backend/design-notes/platform-tenant.md`。
 */
interface TenantIdSequencePort {

    /** 原子发放下一个未使用的租户 id（返回 7 位数字字符串）。 */
    fun nextId(): Long
}
