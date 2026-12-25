package com.kmpc.identityaccess.application.query

import com.kmpc.identityaccess.application.port.UserAccountRepository
import java.time.Instant

/**
 * 账号资料读模型（UC-Q1「当前用户信息」的最小版本）。
 *
 * 刻意是**独立的值对象**而不是直接返回聚合：聚合带 `pendingEvents` 与可变状态，
 * 把它交给 api 层等于让协议层有机会持有可写聚合；读模型则只能被序列化。
 *
 * 不含 `credential`（口令哈希）——读模型一旦带上它，任何一个日志/序列化疏忽都会泄漏口令哈希。
 */
data class AccountProfileView(
    val accountId: Long,
    val phone: String,
    val email: String?,
    val phoneVerified: Boolean,
    val disabled: Boolean,
    val registeredAt: Instant,
)

/**
 * 账号查询服务（读侧）。
 *
 * 只读路径不声明事务边界：`p_account` 是平台表，单条主键查询天然一致；
 * 加事务只会多一次连接开销（写侧的原子性要求见各命令处理器）。
 */
class AccountQueryService(
    private val accounts: UserAccountRepository,
) {

    /** 按账号 id 读资料；不存在返回 null（由 api 层决定映射成 404 还是 401）。 */
    fun profileOf(accountId: Long): AccountProfileView? =
        accounts.findById(accountId)?.let { account ->
            AccountProfileView(
                accountId = account.id,
                phone = account.phone,
                email = account.email,
                phoneVerified = account.phoneVerified,
                disabled = account.disabled,
                registeredAt = account.registeredAt,
            )
        }
}
