package com.kmpc.contracts.port

/**
 * 租户分校区数量只读端口（platform-tenant 消费，org-structure 供应）。
 * 统计口径、跨租户只读选型与供应方约束见 `docs/backend/design-notes/contracts.md` §1.7 与 ADR-0001。
 */
interface TenantCampusCountPort {

    /**
     * 单个租户的分校区数。
     *
     * 租户不存在、尚未建分表或没有校区，一律返回 `0`。
     *
     * 单租户详情（`GET /api/tenants/{tenantId}`）用；清单装配请用 [campusCountsOf]：
     * 查询服务没有事务、`spring.jpa.open-in-view=false`，逐个点查会变成每租户一次真打库。
     */
    fun campusCountOf(tenantId: Long): Int

    /**
     * **批量**统计分校区数：`tenantId → 分校区数`。
     *
     * @return 入参里每个合法租户 id 都有一条记录（**不缺键**）；未建分表或没有校区为 `0`。
     *   空入参返回空映射，且**不发查询**。
     */
    fun campusCountsOf(tenantIds: Collection<Long>): Map<Long, Int>
}
