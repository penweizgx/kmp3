package com.kmpc.identityaccess.domain.account

import com.kmpc.platform.domain.PlatformEvent
import java.time.Instant
import java.util.UUID

/**
 * 凭据变更来源（蓝图 E2 的 `changedBy`）。
 *
 * 两者的区别**不是**审计标记，而是"凭据变更前必须证明什么"：
 * - [SELF_VERIFY]：用户自助改密，必须比对旧密；
 * - [SMS_RESET]：短信验证码找回，证明责任在验证码通道（Phase 4.2 落地），本阶段只留枚举值。
 */
enum class CredentialChangeSource {
    /** 自助改密：已比对旧密。 */
    SELF_VERIFY,

    /** 短信码重置（Phase 4.2 交付通道，本阶段不实现）。 */
    SMS_RESET,
}

/**
 * E1 [`AccountRegisteredEvt`]：账号注册成功。
 *
 * **平台事件**（2026-09-18 认证模型切换后）：账号是平台级对象，注册不再需要租户，
 * 因此事件写入 `p_outbox_event`（平台通道）。旧实现把它当租户事件，
 * 逼得注册必须指定一个租户——那是"为了给事件找通道"而加的业务参数。
 *
 * ## 安全说明（刻意偏离蓝图的候选点，见交付报告）
 *
 * 蓝图把 `credential{algoVersion,salt,hash}` 列进 E1 的字段（为 RM1 账号凭证视图喂数）。
 * 本实现**照蓝图保留**该字段以维持读模型契约，但必须显式承认代价：发件箱负载会被投递到
 * Spring 事件总线（将来可能跨进程）、且被任何能读发件箱表的人读到，等于把口令哈希的暴露面
 * 从 `p_account` 扩大到"全部发件箱历史"。
 * 因此：**只要 RM1 改为直接读 `p_account`（JPA 投影），就应当把该字段从事件里删掉。**
 */
data class AccountRegisteredEvt(
    override val eventId: UUID = UUID.randomUUID(),
    override val aggregateId: String? = null,
    override val occurredAt: Instant = Instant.now(),
    /** 手机号（登录名）。 */
    val phone: String = "",
    /** 初始凭据。 */
    val credential: Credential = Credential(Credential.BCRYPT_V1, ""),
    /** 手机号是否已验证（注册时通常为 false，由后续验证流程推进）。 */
    val phoneVerified: Boolean = false,
    /** 注册时间。 */
    val registeredAt: Instant = Instant.now(),
) : PlatformEvent

/**
 * E2 [`CredentialChangedEvt`]：凭据变更。
 *
 * **平台事件**：凭据属于账号（平台级对象），与租户无关。
 *
 * 订阅方动作（蓝图）：吊销该账号的刷新令牌集。本阶段吊销由**禁用/改密后的账号态检查**兜住
 * （见 `AuthenticateService`），账号级刷新令牌吊销留后续阶段的读模型订阅者。
 */
data class CredentialChangedEvt(
    override val eventId: UUID = UUID.randomUUID(),
    override val aggregateId: String? = null,
    override val occurredAt: Instant = Instant.now(),
    /** 新凭据。 */
    val newCredential: Credential = Credential(Credential.BCRYPT_V1, ""),
    /** 变更来源。 */
    val changedBy: CredentialChangeSource = CredentialChangeSource.SELF_VERIFY,
    /** 变更时间。 */
    val changedAt: Instant = Instant.now(),
) : PlatformEvent

/**
 * E5 [`AccountStatusChangedEvt`]：账号启用/禁用。
 *
 * **平台事件**：账号是平台级对象，启用/禁用跨越所有租户（一个账号被禁用后，
 * 它在每个租户里的员工关系都进不去了——这正是"账号只管认证"的必然结果）。
 */
data class AccountStatusChangedEvt(
    override val eventId: UUID = UUID.randomUUID(),
    override val aggregateId: String? = null,
    override val occurredAt: Instant = Instant.now(),
    /** true = 已禁用；false = 已恢复正常。 */
    val disabled: Boolean = false,
    /** 操作者账号 id（平台运营）；自助路径为 null。 */
    val operatorId: Long? = null,
    /** 原因（审计用）。 */
    val reason: String? = null,
) : PlatformEvent

/**
 * E-新 [`AccountProvisionedEvt`]：账号被**代建**（管理员为员工开通，2026-09-22 新增）。
 *
 * **平台事件**：账号是平台级对象。
 *
 * ## 为什么与 [AccountRegisteredEvt] 分开
 *
 * 两者都是"账号诞生"，但**证据不同**，而审计必须能区分：
 *
 * | | 自助注册 | 代建 |
 * |---|---|---|
 * | 谁发起 | 手机号本人 | 租户管理员 |
 * | 验证码 | 已校验（`phoneVerified = true`） | **未校验**（`phoneVerified = false`） |
 *
 * 合并成一个事件就只能靠 `phoneVerified` 反推发起者，而"手机号已验证但由管理员代建"
 * 这种组合一旦出现（未来允许管理员先验号再代建），就再也分不清了。
 *
 * ## 不携带口令
 *
 * 与 [AccountRegisteredEvt] 携带 `credential` 不同，本事件**不带任何凭据字段**：
 * 初始口令只在 `ProvisionAccountHandler` 的返回值里出现一次（经通知通道下发），
 * 而口令哈希写进发件箱只会扩大暴露面（该事件没有任何读模型消费者需要它）。
 */
data class AccountProvisionedEvt(
    override val eventId: UUID = UUID.randomUUID(),
    override val aggregateId: String? = null,
    override val occurredAt: Instant = Instant.now(),
    /** 手机号（登录名）。 */
    val phone: String = "",
    /** 发起代建的管理员员工 id（审计用；跨上下文引用用 id，不带姓名等快照）。 */
    val provisionedByEmployeeId: Long? = null,
    /** 代建时间。 */
    val provisionedAt: Instant = Instant.now(),
) : PlatformEvent
