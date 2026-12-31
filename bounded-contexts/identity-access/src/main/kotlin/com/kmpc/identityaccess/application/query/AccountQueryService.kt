package com.kmpc.identityaccess.application.query

import com.kmpc.identityaccess.application.port.UserAccountRepository
import com.kmpc.identityaccess.domain.account.UserAccount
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

/** 账号分页查询读模型（不含凭据）。 */
data class AccountPageView(
    val items: List<AccountProfileView>,
    val page: Int,
    val size: Int,
    val total: Long,
    val totalPages: Int,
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
        accounts.findById(accountId)?.toProfileView()

    /**
     * 分页查询账号列表（安全钳制 `page >= 1`、`size in 1..100`）。
     */
    fun page(
        keyword: String? = null,
        disabled: Boolean? = null,
        page: Int = DEFAULT_PAGE,
        size: Int = DEFAULT_SIZE,
    ): AccountPageView {
        val safePage = page.coerceAtLeast(1)
        val safeSize = size.coerceIn(1, MAX_SIZE)
        val offset = ((safePage - 1L) * safeSize).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val normalizedKeyword = keyword?.trim()?.takeIf { it.isNotEmpty() }
        val (items, total) = accounts.findPage(
            keyword = normalizedKeyword,
            disabled = disabled,
            offset = offset,
            limit = safeSize,
        )
        val totalPages = if (total == 0L) 0 else ((total + safeSize - 1) / safeSize).toInt()
        return AccountPageView(
            items = items.map { it.toProfileView() },
            page = safePage,
            size = safeSize,
            total = total,
            totalPages = totalPages,
        )
    }

    private fun UserAccount.toProfileView(): AccountProfileView = AccountProfileView(
        accountId = id,
        phone = phone,
        email = email,
        phoneVerified = phoneVerified,
        disabled = disabled,
        registeredAt = registeredAt,
    )

    companion object {
        const val DEFAULT_PAGE = 1
        const val DEFAULT_SIZE = 20
        const val MAX_SIZE = 100
    }
}
