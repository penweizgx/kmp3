package com.kmpc.staffing.domain.link

import com.kmpc.platform.domain.BaseAggregateRoot
import com.kmpc.platform.domain.requireInvariant
import com.kmpc.staffing.domain.employee.EmployeeNumbering
import java.time.Instant

/** 员工-账号关联状态。 */
enum class LinkStatus {
    /** 生效：账号可凭这条关联进入该租户。 */
    ACTIVE,

    /**
     * 已注销（历史）：保留成行供审计与"曾经是谁"的追溯，但认证链不再认它。
     *
     * 终止态：注销后不得复活（要重新关联就建**新的一条**），
     * 否则"关联历史"会退化成"一条会被反复改写的行"，追溯不了任何事。
     */
    REVOKED,
}

/**
 * EmployeeAccountLink 聚合：**账号**与**员工**之间的桥。
 *
 * ## 为什么它是平台级聚合（表 `p_employee_account_link`，无租户后缀）
 *
 * 它必须回答一个**在不知道租户的前提下**提出的问题：「这个账号能进哪些租户？」
 * （登录成功后列出工作空间——此刻还没有任何租户上下文）。
 *
 * 表级隔离下，租户分表的物理名里带租户 id（`t_x_<tenantId>`），
 * "按账号跨租户查表"无法用一条 SQL 表达：要么扫 `p_tenant` 逐个租户查（N 次查询 + N 个事务），
 * 要么把这张关系表放在平台层。后者是正确的选择——**关联本身是账号的属性**，
 * 它只存 id 与状态；员工的一切业务属性（姓名、单位、部门、班级、角色）仍在租户分表里。
 *
 * ## 不变量
 *
 * 1. **同一账号在同一租户下最多一条有效关联**（数据库唯一索引 + 处理器预检查双重保证）。
 *    它对应产品口径："同账号同租户当前只能有唯一有效员工关系"。
 *    注意"唯一"限定的是**有效**那条：注销过的历史行可以有很多条（见 [LinkStatus.REVOKED]）。
 * 2. **同一员工在同一租户下最多一条有效关联**：一个员工被两个账号同时关联，
 *    等于两个人都能凭它进入租户、并且都拿到同一份角色，没有任何一处能回答"到底是谁"。
 * 3. 关联只增不改：`revoke` 之后不可复活，重新关联是**新行**（历史因此天然完整）。
 */
class EmployeeAccountLink private constructor(
    id: Long,
    /** 归属租户（与员工的租户一致）。 */
    val tenantId: Long,
    /** 账号 id（`p_account` 主键，平台级）。 */
    val accountId: Long,
    /** 员工 id（12 位编号）。 */
    val employeeId: Long,
    initialStatus: LinkStatus,
    /** 建立时间。 */
    val linkedAt: Instant,
    initialRevokedAt: Instant?,
    initialRevokedReason: String?,
) : BaseAggregateRoot(id) {

    /** 关联状态；只能经 [revoke] 变更。 */
    var status: LinkStatus = initialStatus
        private set

    /** 注销时间；生效中为 null。 */
    var revokedAt: Instant? = initialRevokedAt
        private set

    /** 注销原因（审计用）。 */
    var revokedReason: String? = initialRevokedReason
        private set

    /** 是否生效中。 */
    val isActive: Boolean get() = status == LinkStatus.ACTIVE

    override fun toString(): String =
        "EmployeeAccountLink(id=$id, tenantId=$tenantId, accountId=$accountId, employeeId=$employeeId, status=$status)"

    /**
     * 注销关联。
     *
     * 幂等性取舍：**重复注销要报错**（而不是静默通过）——注销是终止态迁移，
     * 重复调用说明调用方状态过期（例如拿着旧视图又点了一次"解除关联"），
     * 静默通过会让"到底是谁注销的、什么时候"变得不可考。
     */
    fun revoke(reason: String?, revokedAt: Instant) {
        requireInvariant(isActive, "关联已注销，不能重复注销（注销是终止态）")
        requireInvariant(
            !revokedAt.isBefore(linkedAt),
            "注销时间不得早于关联建立时间（linkedAt=$linkedAt，revokedAt=$revokedAt）",
        )

        status = LinkStatus.REVOKED
        this.revokedAt = revokedAt
        revokedReason = reason
        register(
            EmployeeAccountLinkRevokedEvt(
                aggregateId = id.toString(),
                tenantId = tenantId,
                accountId = accountId,
                employeeId = employeeId,
                reason = reason,
                revokedAt = revokedAt,
            ),
        )
    }

    companion object {

        /**
         * 建立关联。
         *
         * "同租户同账号/同员工是否已有有效关联"由**应用层预检查 + 数据库唯一索引**共同保证：
         * 聚合看不到别的行，无法自己回答（与 `UserAccount` 的手机号唯一性同一分工）。
         *
         * @param linkId 应用侧生成的聚合 id
         */
        fun link(
            linkId: Long,
            tenantId: Long,
            accountId: Long,
            employeeId: Long,
            linkedAt: Instant,
        ): EmployeeAccountLink {
            requireInvariant(tenantId > 0, "关联必须属于某个租户")
            requireInvariant(accountId > 0, "账号 id 不能为空")
            requireInvariant(
                EmployeeNumbering.tenantIdOf(employeeId) == tenantId,
                "员工 id（$employeeId）必须属于租户 $tenantId：员工 id = 租户 id × 100000 + 5 位员工序号",
            )

            val link = EmployeeAccountLink(
                id = linkId,
                tenantId = tenantId,
                accountId = accountId,
                employeeId = employeeId,
                initialStatus = LinkStatus.ACTIVE,
                linkedAt = linkedAt,
                initialRevokedAt = null,
                initialRevokedReason = null,
            )
            link.register(
                EmployeeAccountLinkedEvt(
                    aggregateId = linkId.toString(),
                    tenantId = tenantId,
                    accountId = accountId,
                    employeeId = employeeId,
                    linkedAt = linkedAt,
                ),
            )
            return link
        }

        /**
         * 从持久化状态重建（不产生事件、不做格式校验——读路径不抛，理由同 `Employee.rehydrate`）。
         */
        fun rehydrate(
            linkId: Long,
            tenantId: Long,
            accountId: Long,
            employeeId: Long,
            status: LinkStatus,
            linkedAt: Instant,
            revokedAt: Instant?,
            revokedReason: String?,
            version: Long,
        ): EmployeeAccountLink = EmployeeAccountLink(
            id = linkId,
            tenantId = tenantId,
            accountId = accountId,
            employeeId = employeeId,
            initialStatus = status,
            linkedAt = linkedAt,
            initialRevokedAt = revokedAt,
            initialRevokedReason = revokedReason,
        ).also { link ->
            // 同 `Employee.rehydrate`：版本 0 表示"尚未落库"，此时不能推进版本（markPersisted 要求严格递增）
            if (version > 0L) link.markPersisted(version)
        }
    }
}
