package com.kmpc.platformtenant.domain.port

/**
 * 租户分表创建端口（ADR-0001 表级隔离的入驻落点）。
 *
 * ## 为什么入驻必须建表
 *
 * V2 蓝图基于 AD-2「行级隔离」，因此蓝图里**没有**这一步；本项目用 ADR-0001
 * 「表级隔离」覆盖了 AD-2，"给新租户克隆一套分表"遂成为入驻的必要步骤。
 *
 * ## 实现约束（实现方必须遵守）
 *
 * 1. **表清单来自 JPA 元模型**（`TenantTableRegistry`），不是手工清单——
 *    手工清单必然漏（V1 的 P0-5），漏的表现是"某张表该租户永远不存在"。
 * 2. **必须幂等**：同一 `tenantId` 重复调用不得报错（入驻可重试、崩溃可重跑）。
 * 3. **必须校验 `tenantId`**：它会被拼进表名。虽然 id 由本服务生成，
 *    但端口是公开契约，不得信任调用方（否则就是一条 DDL 注入路径）。
 * 4. **不得在业务事务内执行**：MySQL 的 DDL 会**隐式提交**当前事务，
 *    把建表夹在写租户记录与写发件箱之间，会让"租户记录 + E1 事件"的原子性静默失效。
 */
interface TenantSchemaPort {

    fun prepare(tenantId: Long, instanceKey: String?): PreparedTenantSchema {
        require(instanceKey == null) { "当前环境未配置数据库实例选址" }
        return PreparedTenantSchema("default", createTables(tenantId))
    }


    /**
     * 为该租户克隆全部租户分表（`CREATE TABLE IF NOT EXISTS <逻辑表>_<tenantId> LIKE <逻辑表>`）。
     *
     * @return 创建（或确认已存在）的物理表名，按逻辑表名排序，便于日志与断言
     */
    fun createTables(tenantId: Long): List<String>

    /** 该租户已存在的分表清单（运维排查"某租户少了哪张表"用）。 */
    fun existingTables(tenantId: Long): List<String>
}

data class PreparedTenantSchema(val instanceKey: String, val tables: List<String>)
