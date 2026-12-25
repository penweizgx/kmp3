package com.kmpc.staffing.application.command

import com.kmpc.contracts.port.AccountProvisioningPort
import com.kmpc.contracts.port.NotificationPort
import com.kmpc.contracts.port.NotificationTemplate
import com.kmpc.contracts.port.TenantViewPort
import com.kmpc.platform.domain.id.IdGenerator
import com.kmpc.platform.domain.requireInvariant
import com.kmpc.platform.outbox.OutboxRecorder
import com.kmpc.staffing.application.AccountAlreadyLinkedException
import com.kmpc.staffing.application.AccountNotFoundException
import com.kmpc.staffing.application.EmployeeAlreadyLinkedException
import com.kmpc.staffing.application.EmployeeNotFoundException
import com.kmpc.staffing.application.LinkNotFoundException
import com.kmpc.staffing.domain.employee.Employee
import com.kmpc.staffing.domain.link.EmployeeAccountLink
import com.kmpc.staffing.domain.port.EmployeeAccountLinkRepository
import com.kmpc.staffing.domain.port.EmployeeRepository
import com.kmpc.staffing.domain.port.TenantIdProvider
import org.slf4j.LoggerFactory
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock

/**
 * 员工-账号关联命令处理器。
 * 通过应用层预检查与唯一索引 `(tenant_id, account_id, active_flag)` 双层保证唯一有效关联；
 * v3 按员工手机号绑定，无账号时经 [AccountProvisioningPort] 免验证码代建。详见 `docs/backend/design-notes/staffing.md`。
 */
open class EmployeeAccountLinkHandler(
    private val employees: EmployeeRepository,
    private val links: EmployeeAccountLinkRepository,
    private val accounts: AccountProvisioningPort,
    private val notifications: NotificationPort,
    private val tenantView: TenantViewPort,
    private val tenantIds: TenantIdProvider,
    private val ids: IdGenerator,
    private val clock: Clock,
    outbox: OutboxRecorder,
    private val platformTransactions: TransactionTemplate? = null,
    private val isolatedDatabase: Boolean = false,
) : OutboxAwareHandler(outbox) {

    private val log = LoggerFactory.getLogger(javaClass)

    /**
     * 建立关联（`LinkEmployeeAccountCmd`）：按员工档案的手机号查/建账号，再绑定。
     *
     * ## 编排顺序（每一步都有理由）
     *
     * ```
     * load 员工（须在职）
     *   → 账号开通/复用（平台级，不需要租户上下文）
     *   → 预检查 同账号/同员工 是否已有有效关联
     *   → EmployeeAccountLink.link(E6)
     *   → 新建账号时下发初始口令（失败只记 WARN，不回滚）
     * ```
     *
     * ## 通知为什么**不回滚**（与 `VerificationCodePort` 的 fail-closed 恰好相反）
     *
     * 账号已经建好是既成事实：回滚它只会让"重试"变成"再建一次"，而真正该做的是
     * 让管理员用别的方式把初始口令告诉员工。因此发送失败只记 WARN，
     * 并把 `notified = false` 回报给前端。通道未配置时同样如此
     * （见 `NotificationPort` 的 KDoc：通知是副作用，验证码是安全边界）。
     */
    open fun handle(cmd: LinkEmployeeAccountCmd): AccountLinkResult {
        val tenantId = tenantIds.currentTenantId()
        val employee = employees.findById(cmd.employeeId)
            ?: throw EmployeeNotFoundException(cmd.employeeId)
        requireInvariant(!employee.resigned, "员工已注销，不能建立账号关联：${employee.id}")

        val (account, link, events) = inPlatformTransaction {
            val account = accounts.provisionByPhone(employee.phone, provisionedByEmployeeId = employee.id)
            val link = establish(tenantId, employee.id, account.accountId)
            Triple(account, link, record(link, platform = isolatedDatabase))
        }

        // ④ 只有**新建**账号才下发初始口令（复用既有账号时没有口令可发，
        //    且绝不能重置——那会把用户正在用的密码改掉，而他并不知道新密码）
        val notified = account.initialPassword?.let { password ->
            notifications.sendSms(
                to = employee.phone,
                template = NotificationTemplate.EMPLOYEE_ACCOUNT_PROVISIONED,
                params = mapOf(
                    "password" to password,
                    "tenantName" to (tenantView.nameOf(tenantId) ?: tenantId.toString()),
                ),
            )
        } ?: false

        if (account.created && !notified) {
            log.warn(
                "员工 {} 的账号（{}）已开通，但初始口令未能下发（通知通道未配置或发送失败）：" +
                    "请管理员用其他方式告知初始口令，或让员工走「忘记密码」。账号本身已可正常登录。",
                employee.id,
                account.accountId,
            )
        }

        return AccountLinkResult(
            linkId = link.id,
            accountId = account.accountId,
            accountCreated = account.created,
            notified = notified,
            recordedEvents = events,
        )
    }

    /**
     * 解除关联（按员工解：有效关联本来就唯一）。
     *
     * 没有有效关联时**报错而不是静默成功**：静默成功会让"解除关联"这个动作
     * 在数据已经不对的情况下看起来是好的，掩盖上游（例如注销流程）已经注销过的事实。
     */
    @Transactional("platformTransactionManager")
    open fun handle(cmd: RevokeEmployeeAccountLinkCmd): CommandResult {
        val tenantId = tenantIds.currentTenantId()
        val link = links.findActiveByEmployee(tenantId, cmd.employeeId)
            ?: throw LinkNotFoundException(cmd.employeeId, tenantId)

        link.revoke(cmd.reason, revokedAt = clock.instant())
        links.save(link)
        return CommandResult(aggregateId = link.id.toString(), recordedEvents = record(link, platform = isolatedDatabase))
    }

    /**
     * 员工注销时一并作废其有效关联（供注销流程调用，**同一事务**内）。
     *
     * 为什么要"一并"：注销与作废关联是两件事，但只做前者的后果很严重——
     * 已注销员工的账号仍然能凭有效关联登录进这个租户（认证链只看关联是否有效），
     * 表现是"离职的人还能看到班里的数据"。因此把它做成注销流程的必经一步，
     * 而不是"记得另外调一下"的约定。
     *
     * @return 是否真的注销了一条关联（没有有效关联时返回 false，不报错：
     *   注销流程不该因为"本来就没有关联"而失败）
     */
    @Transactional("platformTransactionManager")
    open fun revokeActiveLinkOnResign(employee: Employee, reason: String?): Boolean {
        // 只允许给**已注销**的员工调用：给在职员工注销关联是调用方搞错了流程
        // （在职员工失去关联 = 他突然进不了系统，而没有任何业务理由）
        requireInvariant(
            employee.resigned,
            "只有已注销员工才走「注销自动作废关联」这条路径：${employee.id} 仍是在职",
        )
        return revokeInactiveEmployeeLink(tenantIds.currentTenantId(), employee.id, reason)
    }

    /**
     * 员工被**彻底删除**时作废其有效关联（供删除流程调用，**同一事务**内）。
     *
     * 与 [revokeActiveLinkOnResign] 的差别只有守卫：这里允许员工仍是 `ACTIVE`
     * ——"建档 1 小时内直接删除"这条路径下员工从未注销过，而关联必须一并清掉。
     *
     * 不清的后果很具体：**该账号再也绑不到新员工**（撞
     * `uk_p_employee_account_link_account`），表现为"这个人换绑不了账号"。
     */
    @Transactional("platformTransactionManager")
    open fun revokeActiveLinkOnDelete(employee: Employee, reason: String?): Boolean {
        requireInvariant(
            employee.isDeleted,
            "只有已彻底删除的员工才走「删除自动作废关联」这条路径：${employee.id} 未被删除",
        )
        return revokeInactiveEmployeeLink(tenantIds.currentTenantId(), employee.id, reason)
    }

    open fun revokeInactiveEmployeeLink(tenantId: Long, employeeId: Long, reason: String?): Boolean {
        val link = links.findActiveByEmployee(tenantId, employeeId) ?: return false
        link.revoke(reason, revokedAt = clock.instant())
        links.save(link)
        record(link, platform = isolatedDatabase)
        return true
    }

    /**
     * 显式指定账号 id 建立关联（**运维路径**，不是产品主流程）。
     *
     * 主流程走 [handle]（按员工手机号）。保留这条是为了排障场景：
     * "这个员工要绑的就是那个已知 id 的账号"。它补上了旧路径缺的那道校验——
     * 账号不存在时抛 [AccountNotFoundException]（30008），而不是静默写一条悬空关联。
     */
    open fun linkExplicitAccount(employeeId: Long, accountId: Long): CommandResult {
        val tenantId = tenantIds.currentTenantId()
        val employee = employees.findById(employeeId) ?: throw EmployeeNotFoundException(employeeId)
        requireInvariant(!employee.resigned, "员工已注销，不能建立账号关联：${employee.id}")

        return inPlatformTransaction {
            accounts.phoneOf(accountId) ?: throw AccountNotFoundException(accountId)
            val link = establish(tenantId, employee.id, accountId)
            CommandResult(aggregateId = link.id.toString(), recordedEvents = record(link, platform = isolatedDatabase))
        }
    }

    private fun establish(tenantId: Long, employeeId: Long, accountId: Long): EmployeeAccountLink {
        links.findActiveByAccountAndTenant(accountId, tenantId)?.let { existing ->
            throw AccountAlreadyLinkedException(accountId, tenantId, existing.employeeId)
        }
        links.findActiveByEmployee(tenantId, employeeId)?.let { existing ->
            throw EmployeeAlreadyLinkedException(employeeId, existing.accountId)
        }
        val link = EmployeeAccountLink.link(
            linkId = ids.nextId(),
            tenantId = tenantId,
            accountId = accountId,
            employeeId = employeeId,
            linkedAt = clock.instant(),
        )
        links.save(link)
        return link
    }

    private fun <T : Any> inPlatformTransaction(action: () -> T): T {
        val transactions = platformTransactions ?: return action()
        return checkNotNull(transactions.execute { action() })
    }
}
