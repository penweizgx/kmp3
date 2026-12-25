package com.kmpc.contracts.port

/*
 * ── 通知端口（跨上下文） ────────────────────────────────────────────────────
 *
 * 平台能力（AD-12）：短信/邮件/推送的发送通道属基础设施，业务域以端口声明。
 * 端口定义在**消费方**，本阶段消费方是 identity-access（代建账号时下发初始口令）。
 *
 * ## 与 `VerificationCodePort` 的关系（为什么不合并）
 *
 * 两者都"发短信"，但语义与失败纪律**恰好相反**：
 *
 * | | 验证码（`VerificationCodePort`） | 通知（本端口） |
 * |---|---|---|
 * | 形态 | `issue` + `verify`（有状态、有 TTL） | 单向 `send`（无状态） |
 * | 通道未配置 | **fail-closed**：注册直接失败 | **可降级**：只记 WARN，业务继续 |
 * | 为什么 | 验证码是**安全边界**，静默放过等于认证后门 | 通知是**副作用**，账号已经建好了 |
 *
 * 合并成一个"短信端口"会让上表的两条纪律搅在一起——要么验证码被降级（安全事故），
 * 要么通知失败把已完成的业务回滚（用户看到失败，但账号其实建好了）。
 */

/**
 * 通知发送端口（本阶段消费方：identity-access 的账号代建）。
 *
 * ## 失败纪律：**不回滚业务**
 *
 * [sendSms] 返回 `false` 表示"没发出去"，**不是异常**：调用方应当记 WARN 并把
 * `notified = false` 回报给前端，而**不要**回滚已经完成的事务。
 * 理由：账号已经建好是既成事实，回滚它只会让"重试"变成"再建一次"，
 * 而真正该做的是让管理员用其他方式把初始口令告诉员工（或走"忘记密码"）。
 *
 * 通道**未配置**时同样返回 `false`（而不是抛异常）：这是与验证码端口最关键的差别，
 * 见文件头的对照表。
 */
interface NotificationPort {

    /**
     * 发送短信通知。
     *
     * @return 是否已交给通道；`false` 表示未配置通道或发送失败（调用方只记 WARN，不回滚）
     */
    fun sendSms(to: String, template: NotificationTemplate, params: Map<String, String>): Boolean
}

/**
 * 通知模板。
 *
 * 枚举而不是自由字符串：模板名会进日志与运维排查路径，自由字符串必然出现拼写漂移，
 * 而"模板名写错"的表现是"短信发出去了但内容是空的"——最难发现的一类故障。
 */
enum class NotificationTemplate(
    /** 模板编码（日志与运维用）。 */
    val code: String,
    /** 模板参数清单（调用方必须全部提供，缺参数时实现侧记 WARN）。 */
    val requiredParams: Set<String>,
) {
    /**
     * 员工账号已开通，附初始口令。
     *
     * 参数：`password`（初始口令）、`tenantName`（租户名，让员工知道这是哪个机构开的）。
     */
    EMPLOYEE_ACCOUNT_PROVISIONED(
        code = "employee-account-provisioned",
        requiredParams = setOf("password", "tenantName"),
    ),
    ;

    companion object {
        /** 按模板编码查找；未知编码返回 null。 */
        fun byCode(code: String): NotificationTemplate? = entries.firstOrNull { it.code == code }
    }
}
