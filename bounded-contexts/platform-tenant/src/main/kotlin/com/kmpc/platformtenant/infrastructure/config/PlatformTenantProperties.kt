package com.kmpc.platformtenant.infrastructure.config

import com.kmpc.contracts.event.OnboardingStep
import com.kmpc.platformtenant.domain.port.OnboardingPolicyPort
import com.kmpc.platformtenant.infrastructure.sequence.TenantSequenceProperties
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.beans.factory.InitializingBean

/**
 * platform-tenant 的配置（前缀 `kmpc.tenant`）。
 *
 * 默认值刻意选"正确的终态"而不是"本阶段能跑通的子集"，
 * 理由见 [ConfiguredOnboardingPolicy]。
 */
@ConfigurationProperties(prefix = "kmpc.tenant")
class PlatformTenantProperties : InitializingBean {

    /** 雪花 id 的节点号；多实例部署必须各不相同，否则同毫秒内可能撞号。 */
    var nodeId: Long = 1L

    /** 租户编号发放配置（7 位，1000001 起）。 */
    var sequence: TenantSequenceProperties = TenantSequenceProperties()

    /** 入驻编排配置。 */
    var onboarding: OnboardingProperties = OnboardingProperties()

    /** 入驻配置。 */
    class OnboardingProperties {
        /**
         * 入驻案要求的必需步骤（枚举名，逗号分隔）。
         *
         * ## 默认值 = 有真实生产者的全部步骤（2026-09-18 入驻闭环时收口）
         *
         * | 步骤 | 生产者 |
         * |---|---|
         * | `SCHEMA_READY` | platform-tenant 自己（受理时同步建表并回报） |
         * | `DEFAULT_DIVISION` | org-structure 的入驻订阅方（建总部 `00001`） |
         * | `ADMIN_STAFF` | staffing 的入驻订阅方（建 `admin` 员工） |
         * | `IDENTITY_LINK` | staffing 的入驻订阅方（关联创建者账号 + 开通并授予内置角色） |
         *
         * **`RESOURCE_WARMUP` 刻意不在默认集合里**：权限码目录（`p_resource`）是**平台级**的，
         * 由启动期的 `PermissionResourceRegistrar` 一次性注册，与租户无关——
         * 为一个不存在的"按租户预热"要求一个步骤，只会让租户永远卡在 ONBOARDING。
         * 需要它时（例如将来真的要做租户级资源预热）显式配进来即可。
         *
         * 为什么默认必须是"有生产者的集合"而不是"全部步骤"：默认含无生产者的步骤会让
         * **每一个新租户都卡在 ONBOARDING**，而这不是配置错误，是默认值错了。
         * 反过来，默认少要一步则是"缺生产者被静默跳过"——更坏。
         * 因此这里的口径是：默认集合里的每一步都**必须**有真实生产者，且每一步都要有测试证明它能到达。
         */
        var requiredSteps: List<String> = ConfiguredOnboardingPolicy.DEFAULT_REQUIRED_STEPS
    }

    /**
     * 启动期校验配置合法性。
     *
     * 放在启动期而不是首次使用：入驻配置写错（拼错枚举名）如果推迟到第一次入驻才发现，
     * 表现是"第一批租户建到一半失败"，而配置错误本该在部署时就暴露。
     */
    override fun afterPropertiesSet() {
        ConfiguredOnboardingPolicy.parseRequiredSteps(onboarding.requiredSteps)
    }
}

/**
 * 由配置驱动的入驻必需步骤策略。
 *
 * ## 默认集合的取舍（0.7 期间是"全部步骤"，0.7.10 起收口为"有生产者的步骤"）
 *
 * 0.7 期间的立场是：宁可让租户卡在 ONBOARDING（可见失败），也不要"看起来跑通但租户是空的"。
 * 那条立场在订阅方尚未上线时是对的。现在四个步骤都有了真实生产者（见
 * [PlatformTenantProperties.OnboardingProperties.requiredSteps]），
 * 于是默认集合改为它们——**继续要求无生产者的步骤只会让每个新租户都卡住**，
 * 而那不是"诚实的失败"，是默认值过期了。
 */
class ConfiguredOnboardingPolicy(
    private val properties: PlatformTenantProperties,
) : OnboardingPolicyPort {

    override fun requiredSteps(): Set<OnboardingStep> =
        parseRequiredSteps(properties.onboarding.requiredSteps)

    companion object {
        /**
         * 解析必需步骤名列表。
         *
         * **未知步骤名直接抛异常**，不做"忽略未知项"的宽容处理：
         * 忽略会让必需集合静默变小，于是"收齐即激活"被放宽——
         * 一个拼错的 `IDENTITY_LNK` 会让租户跳过身份初始化即可激活。
         */
        /**
         * 默认必需步骤：每一步都有真实生产者（表见 [PlatformTenantProperties.OnboardingProperties]）。
         *
         * 顺序按"发生顺序"排列，便于人工读进度；集合语义与顺序无关。
         */
        val DEFAULT_REQUIRED_STEPS: List<String> = listOf(
            OnboardingStep.SCHEMA_READY.name,
            OnboardingStep.DEFAULT_DIVISION.name,
            OnboardingStep.ADMIN_STAFF.name,
            OnboardingStep.IDENTITY_LINK.name,
        )

        fun parseRequiredSteps(names: List<String>): Set<OnboardingStep> {
            require(names.isNotEmpty()) {
                "kmpc.tenant.onboarding.required-steps 不能为空——空集合等于「收齐即激活」，会让租户无条件激活"
            }
            return names
                .map { name ->
                    val normalized = name.trim()
                    OnboardingStep.entries.firstOrNull { it.name.equals(normalized, ignoreCase = true) }
                        ?: throw IllegalStateException(
                            "未知的入驻步骤「$name」；可选值：${OnboardingStep.entries.joinToString { it.name }}"
                        )
                }
                .toSet()
        }
    }
}
