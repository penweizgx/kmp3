package com.kmpc.identityaccess.infrastructure.account

import com.kmpc.contracts.port.AccountProvisioningPort
import com.kmpc.contracts.port.ProvisionedAccount
import com.kmpc.identityaccess.application.account.ProvisionAccountHandler
import com.kmpc.identityaccess.application.port.UserAccountRepository

/**
 * `AccountProvisioningPort` 的真实实现（供应方 = identity-access）。
 *
 * 薄适配器：把端口方法翻译成应用层处理器 + 一次点查，不含业务判定。
 * 账号（`p_account`）与手机号归一化规则都归本上下文所有，因此这个能力只能由本上下文提供。
 *
 * ## 不需要租户上下文
 *
 * 账号是**平台级**对象（`p_account` 无租户后缀），与 `StaffDirectoryPort.employeeOf`
 * 恰好相反（那个要读租户分表）。因此本适配器在 staffing 的关联命令里被调用时，
 * 租户上下文虽然存在，但本适配器**不依赖**它——调用方不必为此做任何特殊处理。
 *
 * ## 组合根缺实现时启动即失败
 *
 * staffing 对它的依赖是**硬依赖**（没有它就回答不了"员工要绑哪个账号"），
 * 因此不提供"默认放行"的降级实现——那会把"账号没开成"伪装成"绑定成功"。
 */
class AccountProvisioningAdapter(
    private val provisionAccount: ProvisionAccountHandler,
    private val accounts: UserAccountRepository,
) : AccountProvisioningPort {

    override fun provisionByPhone(phone: String, provisionedByEmployeeId: Long?): ProvisionedAccount {
        val result = provisionAccount.handle(phone, provisionedByEmployeeId)
        return ProvisionedAccount(
            accountId = result.accountId,
            phone = result.phone,
            created = result.created,
            initialPassword = result.initialPassword,
        )
    }

    /**
     * 账号的手机号；不存在返回 null。
     *
     * 直接按主键点查，不做手机号归一化——本方法**传进来的是账号 id**，
     * 与手机号格式无关（`phoneOf` 这个名字里的 phone 指的是"账号的手机号"这个属性，
     * 不是查询条件）。这条注释是为了避免后来者照着名字去加归一化。
     */
    override fun phoneOf(accountId: Long): String? = accounts.findById(accountId)?.phone
}
