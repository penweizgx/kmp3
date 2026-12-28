package com.kmpc.architecture

import com.kmpc.accesslog.infrastructure.resource.AccessLogResourceCatalog
import com.kmpc.contracts.port.ResourceCatalogPort
import com.kmpc.billing.infrastructure.resource.BillingResourceCatalog
import com.kmpc.attendance.infrastructure.resource.AttendanceResourceCatalog
import com.kmpc.contracts.vo.ResourceNode
import com.kmpc.dictionary.infrastructure.resource.DictionaryResourceCatalog
import com.kmpc.enrollment.infrastructure.resource.EnrollmentResourceCatalog
import com.kmpc.identityaccess.domain.role.ResourceCatalog
import com.kmpc.orgstructure.infrastructure.resource.OrgResourceCatalog
import com.kmpc.staffing.infrastructure.resource.StaffingResourceCatalog
import com.tngtech.archunit.core.domain.JavaClasses
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 跨上下文资源目录声明与 `@PreAuthorize` 权限码双向一致性守卫（2026-09-23）。
 * 例外须显式登记于各上下文 `PENDING_WIRING`；设计背景见
 * `docs/backend/design-notes/platform-and-app.md` §3.2。
 */
class ResourceWiringRulesTest {

    private val classes: JavaClasses = ArchitectureScope.imported

    /**
     * 生产环境里真实装配的资源目录（各上下文各一支，与组合根注入 `List<ResourceCatalogPort>` 等价）。
     *
     * 用**真实实现**而不是替身：替身会让这条守卫验证一份不存在的目录，
     * 而它要拦的恰恰是"真实声明与真实注解对不上"。
     */
    private val catalogs: List<ResourceCatalogPort> =
        listOf(
            ResourceCatalogImpl,
            OrgResourceCatalog(),
            StaffingResourceCatalog(),
            EnrollmentResourceCatalog(),
            AttendanceResourceCatalog(),
            BillingResourceCatalog(),
            DictionaryResourceCatalog(),
            AccessLogResourceCatalog(),
        )

    private val catalog: List<ResourceNode> = catalogs.flatMap { it.allResources() }

    /** 目录里声明的全部权限码。 */
    private val declaredCodes: Set<String> = catalog.mapNotNull { it.permissionCode }.toSet()

    /**
     * **已声明、但后端还没有消费点**的权限码（唯一允许的例外）。
     *
     * 逐条来自各上下文的 `PENDING_WIRING`，且每一条都写明了"为什么现在没有消费点"。
     * 这份清单是**欠账登记处**：它应该随各上下文接线而缩短，而不是被当成常态。
     */
    private val pendingWiring: Set<String> =
        ResourceCatalog.PENDING_WIRING +
            OrgResourceCatalog.PENDING_WIRING +
            StaffingResourceCatalog.PENDING_WIRING +
            EnrollmentResourceCatalog.PENDING_WIRING

    /** 全部 `@PreAuthorize` 里出现的 `hasAuthority('...')` 字面量。 */
    private val wiredCodes: Set<String> = collectWiredCodes()

    @Test
    fun `每个 PreAuthorize 里的权限码都必须在资源目录里声明`() {
        val undeclared = wiredCodes - declaredCodes
        assertTrue(
            undeclared.isEmpty(),
            "这些权限码出现在 @PreAuthorize 里，但资源目录没有声明它们：$undeclared。" +
                "后果：角色永远绑不上这个码 ⇒ 该接口对所有人 403。" +
                "修法：在对应上下文的 ResourceCatalog 里补上节点声明。",
        )
    }

    @Test
    fun `目录里声明的每个权限码都必须有 PreAuthorize 消费点，例外须显式登记`() {
        // 对象范围资格不是端点动作，不把它伪装成额外的 PreAuthorize 动作码。
        val unwired = declaredCodes - wiredCodes - pendingWiring -
            AttendanceResourceCatalog.SCOPE_QUALIFICATIONS -
            OrgResourceCatalog.SCOPE_QUALIFICATIONS -
            AccessLogResourceCatalog.SCOPE_QUALIFICATIONS
        assertTrue(
            unwired.isEmpty(),
            "这些权限码在资源目录里声明了，但没有任何 @PreAuthorize 消费它：$unwired。" +
                "后果：角色配置界面出现一个勾了也没用的开关（比缺编码更危险——它会让人以为能力已经存在）。" +
                "修法：接线，或登记进对应上下文的 PENDING_WIRING 并写明理由。",
        )
    }

    @Test
    fun `PENDING_WIRING 里不得残留已经有消费点的码`() {
        val stale = pendingWiring intersect wiredCodes
        assertTrue(
            stale.isEmpty(),
            "这些码已经接线了，但仍留在 PENDING_WIRING 里：$stale。" +
                "后果：欠账清单失真——下一个人会以为它们还没做，从而重复实现或漏掉验证。" +
                "修法：从对应上下文的 PENDING_WIRING 里删掉。",
        )
    }

    @Test
    fun `每个上下文都接入了资源声明`() {
        // 与 ImportSanityTest 同一个思路：漏接一个上下文的声明，上面两条守卫就少覆盖一大片，
        // 而它们会**全绿**（`declaredCodes` 里根本没有那些码，自然不冲突）。
        assertEquals(
            8,
            catalogs.size,
            "已接线的上下文数量变了：新增上下文时必须在 ResourceWiringRulesTest 里追加它的目录实现，否则守卫不覆盖它",
        )
        assertTrue(declaredCodes.size >= 20, "目录里的权限码数量异常偏少（${declaredCodes.size}），检查是否漏接了某个上下文的声明")
    }

    /**
     * 扫出全部 `@PreAuthorize("hasAuthority('x')")` 里的 `x`。
     *
     * 用 ArchUnit 的注解读取（而不是反射 + 类路径扫描）：它读的是已导入的字节码，
     * 与其余架构规则同源，且不会因为类加载顺序漏掉某个模块。
     *
     * ## 按**类型名**读注解，不引 `spring-security-core`
     *
     * 各上下文把 `spring-security-core` 声明为 `implementation`（刻意不传递），
     * 因此本模块的类路径上没有 `@PreAuthorize` 这个类。ArchUnit 的 `getAnnotationOfType`
     * 要求类可加载，`annotation.properties` 则只读字节码里的键值对——用后者，
     * 守卫就**不需要**为了检查而引入被测方的依赖（那会是一种隐性的耦合）。
     *
     * 只认 `hasAuthority('单个码')` 这一种形态——其他 SpEL（`hasAnyAuthority`、`hasRole`）
     * 会被**显式报错**而不是静默忽略：忽略等于给了一条绕过守卫的暗道。
     */
    private fun collectWiredCodes(): Set<String> {
        val literals = mutableListOf<String>()
        val unsupported = mutableListOf<String>()

        // 直接遍历已导入的类与它们的方法：`methods().forEach(classes)` 是 ArchUnit 的
        // 规则式 API，在这里只需要"读出注解值"，直接遍历更直白。
        classes.forEach { javaClass ->
            javaClass.methods.forEach { method ->
                method.annotations
                    .filter { it.rawType.fullName == PRE_AUTHORIZE }
                    .forEach { annotation ->
                        val expression = annotation.properties["value"]?.toString().orEmpty()
                        HAS_AUTHORITY.findAll(expression).forEach { match -> literals += match.groupValues[1] }

                        val stripped = HAS_AUTHORITY.replace(expression, "")
                        if (stripped.contains("hasAuthority") || stripped.contains("hasRole") ||
                            stripped.contains("hasAnyAuthority")
                        ) {
                            unsupported += "${method.fullName} → $expression"
                        }
                    }
            }
        }

        assertTrue(
            unsupported.isEmpty(),
            "这些 @PreAuthorize 的写法本守卫读不懂（可能是 hasAnyAuthority / hasRole / 多个码）：$unsupported。" +
                "后果：它们引用的权限码不会被一致性检查覆盖，等于给了一条绕过守卫的暗道。" +
                "修法：改成每端点一个 hasAuthority('单码')（这也是「一个行为一个码」的口径），或扩展本守卫。",
        )
        return literals.toSet()
    }

    private companion object {

        /**
         * identity 的资源声明（`object`，不是类）——包一层以统一成 [ResourceCatalogPort]。
         *
         * 其余上下文的声明是 `class`（它们要被 Spring 装配成 Bean）；identity 的是 `object`
         * （登记器与角色开通器都在同一个模块里，直接引用即可）。
         */
        val ResourceCatalogImpl: ResourceCatalogPort = ResourceCatalogPort { ResourceCatalog.ALL }

        /** `@PreAuthorize` 的全限定名（不引它的类，见 [collectWiredCodes]）。 */
        const val PRE_AUTHORIZE = "org.springframework.security.access.prepost.PreAuthorize"

        /** `hasAuthority('x')` 里的单引号字面量。 */
        val HAS_AUTHORITY = Regex("""hasAuthority\('([^']+)'\)""")
    }
}
