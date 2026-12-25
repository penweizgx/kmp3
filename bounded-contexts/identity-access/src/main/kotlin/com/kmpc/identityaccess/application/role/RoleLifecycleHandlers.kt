package com.kmpc.identityaccess.application.role

import com.kmpc.contracts.port.StaffDirectoryPort
import com.kmpc.identityaccess.application.RoleNotFoundException
import com.kmpc.identityaccess.application.port.RoleRepository
import com.kmpc.identityaccess.application.port.TransactionRunner
import com.kmpc.platform.domain.requireInvariant
import com.kmpc.platform.outbox.OutboxRecorder
import com.kmpc.platform.persistence.tenant.TenantContext
import java.time.Instant

/*
 * ── 角色退役 / 重启（TC4 / TC5）─────────────────────────────────────────────────
 *
 * 这两个命令补齐了既有 `Role.retire()` 一直缺的落地条件：**生效授予数**。
 * 2026-09 的实现说明写着"没有 `StaffDirectoryPort` 时实现退役等于用一个必然为 0 的假答案放行"，
 * 该端口（`countActiveGrants(roleCode)`）此后已在 staffing 落地，本轮首次真正使用它。
 */

/**
 * 退役租户角色命令（蓝图 TC4 / UC-T-05）。
 *
 * 只携带 `roleId`：授予事实由**角色自己的 code** 向 staffing 查（蓝图 §七 的定位能力校验）。
 */
data class RetireRoleCmd(
    /** 目标角色 id。 */
    val roleId: Long,
)

/**
 * 命令处理器 TC4：退役角色。
 *
 * ## 三条守卫（都在聚合里，见 `Role.retire`）
 *
 * 内置角色不可退役；必须处于 `ACTIVE`（重复退役不静默成功）；**生效授予数为 0**。
 * 本处理器只负责把第三条所需的事实查出来：授予事实在 staffing，
 * 用角色 **code**（而不是 id）去问——id 是租户分表内的局部主键，跨上下文传它只会
 * 逼供应方做一次"id → code"的解析查询。
 *
 * ## 退役立刻生效（不缓存）
 *
 * 解析路径每请求现算，且退役角色在解析的第一条分支被跳过 ⇒ 退役的**下一个请求**就失去权限。
 */
class RetireRoleHandler(
    private val roles: RoleRepository,
    private val staffDirectory: StaffDirectoryPort,
    private val outbox: OutboxRecorder,
    private val transactions: TransactionRunner,
) {

    fun handle(command: RetireRoleCmd) {
        TenantContext.require()
        requireInvariant(command.roleId > 0, "角色 id 必须是正数编号")

        transactions.inTransaction {
            val role = roles.findById(command.roleId)
                ?: throw RoleNotFoundException(command.roleId.toString())

            val activeGrants = staffDirectory.countActiveGrants(role.code)

            role.retire(retiredAt = Instant.now(), activeGrants = activeGrants)
            roles.save(role)
            outbox.record(role.pullPendingEvents())
        }
    }
}

/**
 * 重启租户角色命令（蓝图 TC5 / UC-T-06）。
 *
 * **不恢复授予关系**：授予事实在 staffing，撤销的授予不会因为角色重启而回来。
 * 误退役的恢复路径是"重启角色 + 重新授予"，不是"重启就复原"——这一点写进命令 KDoc，
 * 免得界面把"重启"做成一个让人误以为能一键复原的按钮。
 */
data class ReviveRoleCmd(
    /** 目标角色 id。 */
    val roleId: Long,
)

/** 命令处理器 TC5：重启角色（前置：`status = RETIRED`）。 */
class ReviveRoleHandler(
    private val roles: RoleRepository,
    private val outbox: OutboxRecorder,
    private val transactions: TransactionRunner,
) {

    fun handle(command: ReviveRoleCmd) {
        TenantContext.require()
        requireInvariant(command.roleId > 0, "角色 id 必须是正数编号")

        transactions.inTransaction {
            val role = roles.findById(command.roleId)
                ?: throw RoleNotFoundException(command.roleId.toString())

            role.revive()
            roles.save(role)
            outbox.record(role.pullPendingEvents())
        }
    }
}
