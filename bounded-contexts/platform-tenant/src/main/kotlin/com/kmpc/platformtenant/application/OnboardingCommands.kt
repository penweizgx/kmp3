package com.kmpc.platformtenant.application

import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.contracts.event.OnboardingStep

/**
 * C1 `StartOnboardingCmd` —— 受理入驻申请（UC-01 前段）。
 *
 * 调用方只需给"机构是什么、创建者是谁"，租户 id 由服务端原子发放：
 * 它要进分表名、又是单位 id 的前缀，绝不能来自客户端。
 */
data class StartOnboardingCmd(
    val name: String,
    val creatorAccountId: Long,
    val address: String? = null,
    val instanceKey: String? = null,
)

/**
 * 入驻受理结果。
 *
 * 把 `createdTables` 回给调用方（而不是只写日志）是刻意的：
 * 这是"该租户的分表确实建好了"的**同期证据**，端到端冒烟测试与运维排查都要用它。
 */
data class StartOnboardingResult(
    val tenantId: Long,
    val caseId: Long,
    val requiredSteps: Set<OnboardingStep>,
    val createdTables: List<String>,
)

/** C2 `ReportOnboardingStepCmd` —— 订阅方回报某步骤的初始化结果。 */
data class ReportOnboardingStepCmd(
    val caseId: Long,
    val step: OnboardingStep,
    val ok: Boolean,
    val message: String? = null,
)

/** C3 `ActivateTenantCmd` —— 步骤收齐后激活租户。 */
data class ActivateTenantCmd(
    val caseId: Long,
)

/** 激活结果。 */
data class TenantActivationResult(
    val tenantId: Long,
    val activatedAt: java.time.Instant,
)

/**
 * 入驻案不存在。
 *
 * 继承 [BizException] 而不是 `RuntimeException`：错误码是**编译期强制**的
 * （构造器要求一个 [ErrorCode]），因此不存在"新加的业务异常忘了登记错误码、
 * 最后被兜底成 500"的可能——这正是统一异常基座要买的东西。
 *
 * 文案带上具体的 `caseId`：错误码目录里的 `msg` 是通用默认值，
 * 排查"是哪一个案"必须看具体值（**不为此新增错误码**）。
 */
class OnboardingCaseNotFoundException(caseId: Long) :
    BizException(ErrorCode.ONBOARDING_CASE_NOT_FOUND, "入驻案不存在：$caseId")

/** 租户不存在（同上：带具体 `tenantId`，码沿用目录里的 [ErrorCode.TENANT_NOT_FOUND]）。 */
class TenantNotFoundException(tenantId: Long) :
    BizException(ErrorCode.TENANT_NOT_FOUND, "租户不存在：$tenantId")
