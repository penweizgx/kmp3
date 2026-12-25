package com.kmpc.staffing.application.onboarding

import com.kmpc.contracts.port.AccountProvisioningPort
import com.kmpc.contracts.port.StructureQueryPort
import com.kmpc.contracts.port.TenantRoleProvisioningPort
import com.kmpc.contracts.vo.OrgNodeType
import com.kmpc.platform.domain.id.IdGenerator
import com.kmpc.platform.domain.requireInvariant
import com.kmpc.platform.outbox.OutboxRecorder
import com.kmpc.staffing.application.command.OutboxAwareHandler
import com.kmpc.staffing.domain.employee.Employee
import com.kmpc.staffing.domain.employee.EmployeeProfile
import com.kmpc.staffing.domain.employee.EmployeeNumbering
import com.kmpc.staffing.domain.link.EmployeeAccountLink
import com.kmpc.staffing.domain.port.EmployeeAccountLinkRepository
import com.kmpc.staffing.domain.port.EmployeeNumberSequencePort
import com.kmpc.staffing.domain.port.EmployeeRepository
import java.time.Clock
import java.time.Instant

/** 租户管理员预置的结果（订阅方回报与测试断言用）。 */
data class AdminEmployeeOutcome(
    /** 管理员员工 id。 */
    val employeeId: Long,
    /** 关联 id。 */
    val linkId: Long,
    /** 本次是否真的新建（false = 重复投递，幂等命中）。 */
    val created: Boolean,
)

/**
 * 入驻订阅方：为新建租户在总部下幂等预置管理员员工（`admin`）、开通内置租户管理员角色并关联创建者账号。
 * 幂等依据为“创建者账号在本租户是否已有有效关联”，照常发布 E1/E6。详见 `docs/backend/design-notes/staffing.md`。
 */
open class AdminEmployeeProvisioner(
    private val employees: EmployeeRepository,
    private val links: EmployeeAccountLinkRepository,
    private val sequences: EmployeeNumberSequencePort,
    private val structure: StructureQueryPort,
    private val ids: IdGenerator,
    private val roleProvisioning: TenantRoleProvisioningPort,
    private val accounts: AccountProvisioningPort,
    private val clock: Clock,
    outbox: OutboxRecorder,
) : OutboxAwareHandler(outbox) {

    companion object {
        /** 管理员默认姓名（产品口径：名字用 `admin`，后续可以自己修改）。 */
        const val ADMIN_NAME = "admin"

        /**
         * 总部的单位序号（固定 `00001`）。
         *
         * 这里用 [EmployeeNumbering] 拼出总部 id（而不是 import org 的编号工具）：
         * 两个上下文各自持有同一套 id 形状的口径，跨上下文只经端口通信
         * （理由见 `EmployeeNumbering` 的 KDoc）。总部 id 的形状是
         * "租户 id + 5 位序号"，与员工 id 完全同构，因此拼接规则可以复用。
         */
        const val HEADQUARTERS_SEQUENCE = 1
    }

    /**
     * 预置管理员员工并关联创建者账号。
     *
     * 前置：调用方必须已经在**该租户的上下文**里（写的是租户分表），且 org 的订阅方
     * 已经建好总部——事件订阅的**顺序不保证**，因此这里显式校验总部存在：
     * 缺总部时**抛异常**让发件箱重试（而不是把员工挂在一个不存在的单位上）。
     * 这正是"总部缺失必须响亮失败"的落点（与 org 侧"没有总部不得建校区"同一立场）。
     */
    open fun provisionAdminEmployee(
        tenantId: Long,
        creatorAccountId: Long,
        registeredAt: Instant,
    ): AdminEmployeeOutcome {
        // ① 幂等快路径：创建者账号在本租户已有有效关联 ⇒ 上一次已经做完
        links.findActiveByAccountAndTenant(creatorAccountId, tenantId)?.let { existing ->
            return AdminEmployeeOutcome(employeeId = existing.employeeId, linkId = existing.id, created = false)
        }

        val employeeId = createAdmin(tenantId, registeredAt, prepareAdmin(tenantId, creatorAccountId))
        return establishAdminLink(tenantId, creatorAccountId, employeeId, platform = false)
    }

    fun prepareAdmin(tenantId: Long, creatorAccountId: Long): AdminEmployeeInputs {
        val phone = accounts.phoneOf(creatorAccountId)
            ?: error("创建者账号 $creatorAccountId 不存在，无法读取管理员手机号")
        return AdminEmployeeInputs(phone, roleProvisioning.ensureTenantAdminRole(tenantId))
    }

    fun createAdmin(tenantId: Long, registeredAt: Instant, inputs: AdminEmployeeInputs): Long {
        val headquartersId = EmployeeNumbering.employeeId(tenantId, HEADQUARTERS_SEQUENCE)
        requireInvariant(
            structure.nodeType(headquartersId) == OrgNodeType.HQ,
            "租户 $tenantId 的总部（$headquartersId）尚未建立",
        )

        val employeeId = EmployeeNumbering.employeeId(tenantId, sequences.nextEmployeeSequence(tenantId))
        val admin = Employee.onboard(
            employeeId = employeeId,
            tenantId = tenantId,
            profile = EmployeeProfile(
                name = ADMIN_NAME,
                phone = inputs.phone,
                onboardedAt = registeredAt,
            ),
            unitId = headquartersId,
            roleCodes = setOf(inputs.roleCode),
        )
        employees.save(admin)
        record(admin)
        return employeeId
    }

    fun establishAdminLink(tenantId: Long, creatorAccountId: Long, employeeId: Long, platform: Boolean): AdminEmployeeOutcome {
        links.findActiveByAccountAndTenant(creatorAccountId, tenantId)?.let { existing ->
            check(existing.employeeId == employeeId) { "入驻账号已关联其他员工" }
            return AdminEmployeeOutcome(existing.employeeId, existing.id, created = false)
        }
        val link = EmployeeAccountLink.link(
            linkId = ids.nextId(),
            tenantId = tenantId,
            accountId = creatorAccountId,
            employeeId = employeeId,
            linkedAt = clock.instant(),
        )
        links.save(link)
        record(link, platform)
        return AdminEmployeeOutcome(employeeId, link.id, created = true)
    }
}

data class AdminEmployeeInputs(val phone: String, val roleCode: String)
