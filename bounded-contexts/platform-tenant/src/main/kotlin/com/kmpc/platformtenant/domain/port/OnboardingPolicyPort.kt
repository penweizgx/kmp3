package com.kmpc.platformtenant.domain.port

import com.kmpc.contracts.event.OnboardingStep

/**
 * 入驻必需步骤策略端口。
 *
 * 蓝图里 `requiredSteps[]` 是**入驻案自己的数据**，不是全局常量：不同期上线的订阅方不同，
 * 必需步骤集合就不同。因此这里把它做成端口（由配置实现），而不是在聚合里写死枚举全集。
 *
 * **本阶段的语义必须诚实**：默认集合里的每一步都必须有**真实生产者**，且每一步都要有测试
 * 证明它能到达（0.7.10 起：`SCHEMA_READY` 由 platform-tenant 本地同步回报，
 * `DEFAULT_DIVISION` 由 org 的订阅方回报，`ADMIN_STAFF`/`IDENTITY_LINK` 由 staffing 的订阅方回报）。
 *
 * 两头都是错的，这里刻意选中间：
 * - 默认含**无生产者**的步骤 ⇒ 每个新租户都卡在 ONBOARDING（默认值过期，不是"诚实的失败"）；
 * - 默认**少要**几步 ⇒ "缺生产者被静默跳过"，租户激活了但里面缺总部/缺管理员，且没有任何报错。
 *
 * 运维要临时放宽必须**显式**改 `kmpc.tenant.onboarding.required-steps`（留下痕迹）；
 * 排查"卡在哪一步"看 `GET /api/onboarding/{caseId}` 的 `pendingSteps`/`failedSteps`。
 */
interface OnboardingPolicyPort {

    /** 新入驻案的必需步骤集合（实现方保证非空）。 */
    fun requiredSteps(): Set<OnboardingStep>
}
