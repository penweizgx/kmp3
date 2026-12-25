package com.kmpc.contracts.event

import com.kmpc.platform.domain.PlatformEvent
import java.time.Instant
import java.util.UUID

/**
 * 入驻步骤标识（platform-tenant E2，见 platform-tenant/domain-events.md）。
 *
 * 订阅方（identity / org / staffing）完成各自初始化后按本枚举回报，
 * `OnboardingCase.isReady()` 据此判定能否激活租户——未收齐成功回报不得激活（聚合不变量）。
 *
 * **本项目的第 5 个步骤（[SCHEMA_READY]）是 V2 蓝图里没有的**：蓝图基于 AD-2「行级隔离」，
 * 租户不需要物理表；本项目用 ADR-0001「表级隔离」覆盖了 AD-2，于是"给新租户克隆一套分表"
 * 成了入驻的必要一步。它由 platform-tenant **本地同步完成**（不是远端订阅方回报），
 * 且必须**早于** `TenantRegisteredEvt` 发布——因为各订阅方收到该事件后立刻就要往
 * 自己的租户分表里写初始化数据。顺序错了的表现是"订阅方全部写失败"。
 */
enum class OnboardingStep {
    /**
     * 分表已按模版克隆完毕（本地步，ADR-0001 的表级隔离要求）。
     *
     * 由 `StartOnboardingCmd` 在创建租户记录时同步回报；因为它是本地同步动作，
     * 它一旦失败就不会有后续步骤，因此它的 ok=false 只用于留痕。
     */
    SCHEMA_READY,

    /**
     * org-structure：**总部已建立**（`tenantId + "00001"`）。
     *
     * 枚举名沿用蓝图（`DEFAULT_DIVISION`），但语义已按 2026-09 口径修订为"建总部"——
     * 组织树不再有租户根节点，总部才是顶层单位，且是员工挂载与租户管理员落位的容器。
     * 改名会破坏已落库的事件 JSON（步骤名是落库格式的一部分），因此只改语义不改名。
     */
    DEFAULT_DIVISION,

    /**
     * staffing：**租户管理员员工已建立**（姓名 `admin`，挂总部，可改）。
     *
     * 管理员是"员工"，不是账号：账号只解决登录认证，租户内的身份/角色/可用功能都由员工承载。
     */
    ADMIN_STAFF,

    /** identity：员工与登录账号的关联已建立（同租户同账号唯一有效）+ 内置角色就位。 */
    IDENTITY_LINK,

    /** 资源预热（权限码目录等）。 */
    RESOURCE_WARMUP,
}

/**
 * E1 `TenantRegisteredEvt` —— 租户记录已创建（UC-01）。
 *
 * 实现 [PlatformEvent]：入驻 saga 在**无租户上下文**下运行（此刻租户分表还不存在），
 * 事件必须走平台发件箱 `p_outbox_event`。若靠"当前有没有租户上下文"来判定通道，
 * 这个事件会被误写进租户表，而那时租户表根本不存在。
 *
 * `aggregateId` 取 `tenantId`（同聚合保序键，ADR-0003）。
 */
data class TenantRegisteredEvt(
    /**
     * 租户 id：**7 位数字编号**（`TenantIdSequencePort` 原子发放，1000001 起）。
     *
     * 它同时是分表后缀（`t_x_<tenantId>`）与单位 id 的前缀（单位 id = 租户 id + 5 位序号），
     * 因此订阅方**不需要额外查询**就能推出本租户的总部 id（`tenantId + "00001"`）。
     */
    val tenantId: Long,
    val name: String,
    val address: String? = null,
    val creatorAccountId: Long,
    val registeredAt: Instant,
    override val eventId: UUID = UUID.randomUUID(),
    override val aggregateId: String = tenantId.toString(),
    override val occurredAt: Instant = Instant.now(),
) : PlatformEvent

/**
 * E2 `OnboardingStepReportedEvt` —— 某订阅方回报初始化完成/失败。
 *
 * 语义：V1 的 `TenantCreatedEvent` 只有一个消费者且链路半成品；V2 以
 * 「注册 → 回报 → 激活」三段式让开通进度成为一等可观测事实，失败不静默。
 * `aggregateId` 取 `caseId`（OnboardingCase 是聚合边界）。
 */
data class OnboardingStepReportedEvt(
    val caseId: Long,
    val tenantId: Long,
    val step: OnboardingStep,
    val ok: Boolean,
    val message: String? = null,
    override val eventId: UUID = UUID.randomUUID(),
    override val aggregateId: String = caseId.toString(),
    override val occurredAt: Instant = Instant.now(),
) : PlatformEvent

/**
 * E3 `TenantActivatedEvt` —— 初始化齐备，租户进入 ACTIVE（对外正式"开通"事实）。
 *
 * 消费方（identity / org / staffing）据此建立各自租户内的初始资源。
 * 与 [TenantRegisteredEvt] 的区别：E1 是"可以有租户了"，E3 是"租户真的能用了"。
 */
data class TenantActivatedEvt(
    val tenantId: Long,
    val activatedAt: Instant,
    override val eventId: UUID = UUID.randomUUID(),
    override val aggregateId: String = tenantId.toString(),
    override val occurredAt: Instant = Instant.now(),
) : PlatformEvent
