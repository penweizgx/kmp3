package com.kmpc.architecture

import org.junit.jupiter.api.Test

/**
 * 分层与依赖方向（六边形架构）。
 *
 * 这些约束在今天"看起来"是自动成立的（领域基座确实没引 Spring），
 * 但没有任何机制阻止三个月后有人为了省事在领域类里塞一个 `@Service`——
 * 有了这组用例，那一刻 CI 会红。
 */
class LayeringRulesTest {

    @Test
    fun `领域层不得依赖任何框架`() {
        ArchitectureRules.domainMustNotDependOnFrameworks.check(ArchitectureScope.imported)
    }

    @Test
    fun `平台领域基座不得依赖持久化与发件箱实现`() {
        ArchitectureRules.platformDomainMustNotDependOnPlatformImplementation.check(ArchitectureScope.imported)
    }

    @Test
    fun `六边形分层依赖方向必须单向`() {
        ArchitectureRules.layeredArchitecture.forEach { rule ->
            rule.check(ArchitectureScope.imported)
        }
    }

    /**
     * 共享契约模块的包名不得占用四个分层名。
     *
     * 它守的是**命名**而不是依赖：分层规则按包名模式匹配（`com.kmpc..api..`），
     * 而 `_contracts` 是每一层都该能用的共享契约——它的包名一旦叫 `api`，
     * 四条分层规则会把所有依赖它的地方（domain/application/infrastructure）
     * 全部误判成"反向依赖外层"（2026-09-18 实际误判了 60+ 处）。
     */
    @Test
    fun `共享契约模块的包名不得占用分层名`() {
        ArchitectureRules.contractsMustNotUseLayerPackageNames.check(ArchitectureScope.imported)
    }

    /**
     * 聚合清单里的规则也必须全部通过。
     *
     * 存在的理由只有一个：**让"加进 `ArchitectureRules.all`"等于"接上了 CI"**。
     * 此前 `all` 没有任何用例执行，往里面加规则是个静默的空操作
     * （2026-09-18 的变异验证就是这么被骗过去的）。
     */
    @Test
    fun `聚合清单里的规则也必须全部通过`() {
        ArchitectureRules.all.forEach { rule ->
            rule.check(ArchitectureScope.imported)
        }
    }
}
