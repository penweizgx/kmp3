package com.kmpc.platformtenant.infrastructure.outbox

import com.kmpc.contracts.event.OnboardingStepReportedEvt
import com.kmpc.contracts.event.TenantActivatedEvt
import com.kmpc.contracts.event.TenantRegisteredEvt
import com.kmpc.platform.outbox.OutboxEventTypeRegistrar
import com.kmpc.platform.outbox.codec.JacksonOutboxEventCodec

/**
 * 登记 platform-tenant 会写进发件箱的事件类型。
 *
 * 本上下文只发三个跨上下文集成事件（E1/E2/E3，全部定义在 `_contracts`），
 * 没有上下文内部事件——入驻编排对外可见的事实恰好就是这三条。
 *
 * **为什么必须显式登记**：发件箱的类型名是**落库格式**的一部分。注册制让"哪些事件能进
 * 发件箱、类型名是什么"成为启动期可审计的清单，未登记的事件在**写侧**就失败，
 * 而不是产生一条将来读不出来的历史记录。类型名用 `simpleName`，写下即冻结：
 * 将来若必须改名，需要注册"旧名 → 新类"的别名，而不是直接改——
 * 否则历史发件箱记录会因为找不到类型而永远无法投递。
 */
class PlatformTenantEventTypeRegistrar : OutboxEventTypeRegistrar {

    override fun register(codec: JacksonOutboxEventCodec) {
        codec.register(NAME_TENANT_REGISTERED, TenantRegisteredEvt::class)
        codec.register(NAME_ONBOARDING_STEP_REPORTED, OnboardingStepReportedEvt::class)
        codec.register(NAME_TENANT_ACTIVATED, TenantActivatedEvt::class)
    }

    companion object {
        const val NAME_TENANT_REGISTERED = "TenantRegisteredEvt"
        const val NAME_ONBOARDING_STEP_REPORTED = "OnboardingStepReportedEvt"
        const val NAME_TENANT_ACTIVATED = "TenantActivatedEvt"

        /** 本上下文登记的全部事件类型名（启动日志与测试断言用）。 */
        val TYPE_NAMES = listOf(
            NAME_TENANT_REGISTERED,
            NAME_ONBOARDING_STEP_REPORTED,
            NAME_TENANT_ACTIVATED,
        )
    }
}
