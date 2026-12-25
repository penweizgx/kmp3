package com.kmpc.platformtenant.application

import com.kmpc.contracts.event.OnboardingStep
import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.contracts.vo.TenantStatus
import com.kmpc.platform.domain.id.IdGenerator
import com.kmpc.platform.outbox.OutboxRecorder
import com.kmpc.platformtenant.domain.model.OnboardingCase
import com.kmpc.platformtenant.domain.model.Tenant
import com.kmpc.platformtenant.domain.port.OnboardingCaseRepository
import com.kmpc.platformtenant.domain.port.OnboardingPolicyPort
import com.kmpc.platformtenant.domain.port.TenantIdSequencePort
import com.kmpc.platformtenant.domain.port.TenantRepository
import com.kmpc.platformtenant.domain.port.TenantSchemaPort
import java.time.Clock
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate

/**
 * 入驻命令处理器（UC-01：C1 受理 → C2 回报 → C3 激活）。
 *
 * ## 三个命令各自的边界
 *
 * - [start]：**三段动作，顺序不可交换**（见方法 KDoc）。
 * - [reportStep]：单事务，纯状态推进。
 * - [activate]：单事务，跨两个聚合（Tenant + OnboardingCase）。两个聚合同时改是刻意的——
 *   蓝图的激活是"租户转 ACTIVE **且**入驻案结束"，只改一个会留下"已激活但案还开着"
 *   或"案关了但租户没激活"的不一致状态。
 *
 * ## 事件记录
 *
 * 事件在同一事务内交给 [OutboxRecorder]（AD-3：不得事务提交后再发）。
 * E1/E2/E3 都实现 `PlatformEvent`，走平台发件箱 `p_outbox_event`——
 * 这一点在入驻场景里是**必须**的，而不是风格选择：入驻发生在"租户还不存在"的时刻，
 * 此刻既没有租户上下文、租户分表也可能刚建出来，事件若按"当前租户上下文"选通道，
 * 只会写错地方或直接失败。
 */
@Service
class OnboardingCommandHandler(
    private val tenants: TenantRepository,
    private val cases: OnboardingCaseRepository,
    private val tenantIdSequence: TenantIdSequencePort,
    private val tenantSchema: TenantSchemaPort,
    private val onboardingPolicy: OnboardingPolicyPort,
    private val outboxRecorder: OutboxRecorder,
    private val idGenerator: IdGenerator,
    private val clock: Clock,
    private val transactionTemplate: TransactionTemplate,
) {

    /** 开库成功后，才在平台事务里登记租户、入驻案和注册事件。 */
    fun start(command: StartOnboardingCmd): StartOnboardingResult {
        val now = clock.instant()
        // 租户 id 由**编号序列**发放（7 位、1000001 起），不再用雪花 id：
        // 它同时是库名后缀、单位 id 前缀与人工沟通凭据（见 TenantIdSequencePort）。
        val tenantId = tenantIdSequence.nextId()
        val caseId = idGenerator.nextId()
        val requiredSteps = onboardingPolicy.requiredSteps()

        val schema = try {
            tenantSchema.prepare(tenantId, command.instanceKey)
        } catch (invalid: IllegalArgumentException) {
            throw BizException(
                ErrorCode.PARAM_INVALID,
                invalid.message ?: "数据库实例配置键无效",
            )
        }

        return transactionTemplate.execute { _ ->
            val tenant = Tenant.register(
                tenantId = tenantId,
                name = command.name,
                creatorAccountId = command.creatorAccountId,
                registeredAt = now,
                address = command.address,
            )

            val onboardingCase = OnboardingCase.open(caseId, tenantId, requiredSteps)
            // 本地步：建表由本上下文同步完成，因此立刻回报（远端订阅方那几步由 C2 进来）。
            onboardingCase.report(
                step = OnboardingStep.SCHEMA_READY,
                ok = true,
                at = now,
                message = "已准备 ${schema.tables.size} 张租户表",
            )

            tenants.register(tenant, schema.instanceKey)
            cases.save(onboardingCase)
            outboxRecorder.record(tenant.pullPendingEvents() + onboardingCase.pullPendingEvents())

            StartOnboardingResult(
                tenantId = tenantId,
                caseId = caseId,
                requiredSteps = requiredSteps,
                createdTables = schema.tables,
            )
        }
    }

    /**
     * 回报一个入驻步骤的结果（订阅方调用，重复回报为覆盖语义）。
     *
     * ## 收齐即激活（2026-09-18 入驻闭环）
     *
     * 回报之后如果必需步骤**已经收齐**，本方法在**同一事务**里把租户推到 ACTIVE 并结束入驻案。
     * 这样"最后一个初始化动作完成"与"租户可用"是同一件事，中间不存在"步骤齐了但还没激活"的窗口，
     * 也不需要编排方轮询或人工点一下激活。
     *
     * 为什么激活放在这里而不是"另起一个订阅 `OnboardingStepReportedEvt` 的监听器"：
     * 那会引入"回报事务已提交、激活还没跑"的中间态，而激活失败的补偿又要另想办法
     * （发件箱重试的是**回报事件**，不是激活动作）。放在同一事务里，失败就整体回滚，
     * 订阅方重试时会再走一遍，语义最简单。
     *
     * 手动激活端点（[activate]）保留：它是运维的重试入口，且在"必需步骤配置被改小"的
     * 部署里仍是显式路径。
     */
    @Transactional
    fun reportStep(command: ReportOnboardingStepCmd) {
        val onboardingCase = cases.findById(command.caseId)
            ?: throw OnboardingCaseNotFoundException(command.caseId)

        onboardingCase.report(
            step = command.step,
            ok = command.ok,
            at = clock.instant(),
            message = command.message,
        )

        cases.save(onboardingCase)
        outboxRecorder.record(onboardingCase.pullPendingEvents())

        if (onboardingCase.isReady() && onboardingCase.finalizedAt == null) {
            activateWithin(onboardingCase)
        }
    }

    /**
     * 激活租户（E3）：入驻案收齐后，把租户从 ONBOARDING 推到 ACTIVE 并结束入驻案。
     *
     * 收齐判定由聚合自己再做一次（[Tenant.activate] 收 `onboardingReady` 参数），
     * 而不是只信调用方——不变量留在聚合内，任何调用路径都绕不过去。
     *
     * ## 幂等（自动激活之后的必要让步）
     *
     * 步骤收齐时租户会被**自动激活**（见 [reportStep]），因此"再调一次激活端点"是常态
     * 而不是异常：编排脚本、运维手册、客户端重试都会这么做。已经激活的租户直接返回
     * 原来的激活时间，**不报错**——报错会让调用方以为入驻失败，从而去"修"一个没坏的东西。
     * 注意这条幂等只在"租户已 ACTIVE **且** 案已结束"时成立；"案已结束但租户不是 ACTIVE"
     * 是不可能的组合（两者同事务提交），真出现就说明数据被手工改过，此时照常报错。
     */
    @Transactional
    fun activate(command: ActivateTenantCmd): TenantActivationResult {
        val onboardingCase = cases.findById(command.caseId)
            ?: throw OnboardingCaseNotFoundException(command.caseId)
        val tenant = tenants.findById(onboardingCase.tenantId)
            ?: throw TenantNotFoundException(onboardingCase.tenantId)

        val finalizedAt = onboardingCase.finalizedAt
        val activatedAt = tenant.activatedAt
        if (tenant.status == TenantStatus.ACTIVE && finalizedAt != null && activatedAt != null) {
            return TenantActivationResult(tenantId = tenant.id, activatedAt = activatedAt)
        }

        return activateWithin(onboardingCase)
    }

    /**
     * 激活租户并结束入驻案（**调用方必须已在事务里**）。
     *
     * 抽出来是因为自动激活（[reportStep]）与显式激活（[activate]）必须走**同一段代码**：
     * 两处各写一遍，迟早有一处漏掉"两个聚合一起改"或"事件一起记录"。
     */
    private fun activateWithin(onboardingCase: OnboardingCase): TenantActivationResult {
        val tenant = tenants.findById(onboardingCase.tenantId)
            ?: throw TenantNotFoundException(onboardingCase.tenantId)

        val now = clock.instant()
        tenant.activate(onboardingReady = onboardingCase.isReady(), at = now)
        onboardingCase.finalize(now)

        tenants.save(tenant)
        cases.save(onboardingCase)
        outboxRecorder.record(tenant.pullPendingEvents() + onboardingCase.pullPendingEvents())

        return TenantActivationResult(tenantId = tenant.id, activatedAt = now)
    }
}
