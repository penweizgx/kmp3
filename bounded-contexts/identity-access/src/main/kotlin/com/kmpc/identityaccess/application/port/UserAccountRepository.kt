package com.kmpc.identityaccess.application.port

import com.kmpc.identityaccess.domain.account.UserAccount

/**
 * 账号仓储端口（`p_account`，**平台级**表：无租户后缀，聚合 id 为雪花 id）。
 *
 * 端口定义在 application，适配器实现在 infrastructure —— 这样命令处理器
 * 可以在不启动 Spring / 不接数据库的纯单测里跑（`application` 因此不含任何框架注解）。
 */
interface UserAccountRepository {

    /** 按账号 id 查；不存在返回 null。 */
    fun findById(accountId: Long): UserAccount?

    /**
     * 按手机号查（登录名）。
     *
     * [phone] 必须是**已归一化**的手机号（[com.kmpc.identityaccess.domain.account.PhoneNumber]），
     * 否则带空格的输入会查不到已有账号，唯一索引随后抛出难懂的约束异常。
     */
    fun findByPhone(phone: String): UserAccount?

    /**
     * 保存聚合（新增或更新）并**立即 flush**。
     *
     * flush 是端口契约的一部分，不是实现细节：`p_account.phone` 的唯一索引是"手机号全局唯一"的
     * 并发兜底，只有立刻刷出，冲突才能在此刻以明确的领域异常（手机号已被占用）抛出；
     * 拖到事务提交时抛出的话，调用方拿到的是一条裸的约束异常，且事务已经不可挽回了。
     */
    fun save(account: UserAccount)
}
