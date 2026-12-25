package com.kmpc.orgstructure.domain.port

/**
 * 组织编号发放端口（单位序号 / 下级序号）。
 *
 * ## 为什么序号必须由数据库原子发放
 *
 * 序号是**同一作用域内的唯一编号**：单位序号的作用域是租户，下级序号的作用域是单位。
 * 用"查最大号 + 1"来发放会并发重号，而重号的表现是主键冲突或（更糟）两个组织单元
 * 拿到同一个 id 后被当成同一个东西。因此序号走 `p_seq_counter` 的行锁自增
 * （与租户编号同一套机制，见 platform-tenant 的 `MySqlTenantIdSequence`）。
 *
 * ## 与租户编号的差异
 *
 * 1. **总部不占序号发放**：总部固定 `00001`，由入驻流程直接写死，
 *    因此单位序号计数器从 [com.kmpc.orgstructure.domain.orgnode.OrgNodeNumbering.FIRST_CAMPUS_UNIT_SEQUENCE] 起。
 *    这样即使计数器丢失/被清空，"总部 = 00001"这条规则也不会被一个重新从 1 开始的计数器破坏。
 * 2. **下级序号的作用域是单位而不是租户**：计数器名里带单位 id，
 *    于是不同单位的序号互不影响（A 校区的 00001 与 B 校区的 00001 是合法的不同 id）。
 *
 * ## 序号空洞是可接受的
 *
 * 发放与业务写入同事务（默认传播），因此业务回滚时序号也回滚；但进程崩溃、
 * 事务超时等场景仍会留下空洞。序号不承载业务含义（不是会计凭证号），空洞可接受。
 */
interface OrgNumberSequencePort {

    /**
     * 发放下一个单位序号（校区用；从 2 起，`00001` 保留给总部）。
     *
     * @param tenantId 租户 id（7 位编号）——序号作用域
     */
    fun nextUnitSequence(tenantId: Long): Int

    /**
     * 发放某单位下的下一个下级序号（部门与班级**共用**这一空间）。
     *
     * @param tenantId 租户 id（仅用于计数器命名可读，作用域由 [unitId] 决定）
     * @param unitId 上级单位 id（12 位）——序号作用域
     */
    fun nextSubSequence(tenantId: Long, unitId: Long): Int
}
