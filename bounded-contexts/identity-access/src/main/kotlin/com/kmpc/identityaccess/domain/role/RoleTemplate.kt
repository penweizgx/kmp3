package com.kmpc.identityaccess.domain.role

import com.kmpc.contracts.vo.PermissionTier
import com.kmpc.platform.domain.InvariantViolationException
import com.kmpc.platform.domain.requireInvariant
import java.time.Instant

/**
 * 角色模板聚合（自然主键 `templateCode: String`，不继承 `BaseAggregateRoot`）。
 * 租户角色默认引用模板而不落码快照；不变量 T-INV-1~12 由调用方传入 `BindablePermissions` 校验。
 * 详见 `docs/backend/design-notes/identity-access.md` 与 `docs/backend/ddd-modeling-v4/identity/domain-aggregates.md`。
 */
class RoleTemplate private constructor(
    /** 模板标识（点分小写路径，根段 `tpl`）；**聚合的身份**，不可变。 */
    val templateCode: String,
    initialRoleCode: String,
    initialName: String,
    initialDescription: String?,
    /** 归属层（`TENANT` / `PLATFORM`）；**不可变**（TM-6：改层级等于换一个模板）。 */
    val tier: PermissionTier,
    initialCodeSet: RoleTemplateCodeSet,
    /** 来源：出厂声明（`BUILTIN`）或总控后台维护（`MANUAL`）；`BUILTIN` 的码集合不可改。 */
    val source: TemplateSource,
    initialTenantUsable: Boolean,
    initialTenantCustomizable: Boolean,
    initialIsAssignable: Boolean,
    initialRetainedCodes: Set<String>,
    initialStatus: RoleTemplateStatus,
) {

    /** 采用时写进租户角色的 `code`（AD-4）；可改，但不回改已采用的租户角色（TM-6）。 */
    var roleCode: String = initialRoleCode
        private set

    /** 模板名；采用时**拷贝**为租户角色名（AD-4），因此是真业务读取，不只是展示。 */
    var name: String = initialName
        private set

    /** 适用说明（展示字段；§8.3 的显式例外：本该移出，但移出要多一张纯展示表且零增量）。 */
    var description: String? = initialDescription
        private set

    /** 是否对租户可见/可采用（只控制**新引用**，不回溯既有引用，RC-7）。 */
    var tenantUsable: Boolean = initialTenantUsable
        private set

    /** 采用时写入角色 `customizable`（AD-4）：决定该角色能否被租户定制。 */
    var tenantCustomizable: Boolean = initialTenantCustomizable
        private set

    /** 采用时写入角色 `isAssignable`（AD-4）：决定它能否被手工授予。 */
    var isAssignable: Boolean = initialIsAssignable
        private set

    /**
     * 采用时**必须保留**的权限码（RC-9 自锁守卫：定制该模板建的角色时不得把这些码去掉）。
     *
     * 今天只有 `tpl.tenant-admin` 声明一条 `identity:role:manage`——去掉它就等于给每个租户
     * 管理员一个"一键把自己锁在门外"的按钮，而定制是自己就能做的动作。
     */
    var retainedCodes: Set<String> = initialRetainedCodes
        private set

    /** 生命周期状态（`ACTIVE` ⇄ `RETIRED`）；`RETIRED` 不影响既有引用继续解析（TM-5）。 */
    var status: RoleTemplateStatus = initialStatus
        private set

    /**
     * 码集合；**形态不可变**，只有 [changeResourceCodes] 能在 `Explicit` 形态内全量替换内容。
     *
     * 用 `var` 而"形态不可变"由唯一写入点守住：方法里显式要求新旧形态一致（T-INV-6）。
     */
    var codeSet: RoleTemplateCodeSet = initialCodeSet
        private set

    /** 码集合的形态（读侧与持久化用；形态本身不可改）。 */
    val codeSetKind: RoleTemplateCodeSetKind get() = codeSet.kind

    /**
     * 模板**当前**的码集合（2026-10-04 新增，S3）。
     *
     * 两种形态各一条分支，且**与解析路径同源**：
     * - [RoleTemplateCodeSet.Explicit] ⇒ 显式声明的码（`p_role_template_resource`）；
     * - [RoleTemplateCodeSet.AllTenantCodes] ⇒ 传入的"当次目录里全部 `tier = TENANT` 的码"
     *   （由应用层从内存 `ResourceTree` 现取，0 次 DB；本聚合**不读运行时目录**，见类 KDoc）。
     *
     * ## 为什么它必须是一个方法（而不是两处各写一遍 `when`）
     *
     * 有两个消费方，而它们**必须给出同一个答案**：
     * 1. [RoleAuthorityResolver] 的引用态分支（"这个角色现在有哪些权限"）；
     * 2. `Role.migrateToTemplate`（"本地码 ⊆ 模板码吗？"——判引用态还是定制态）。
     *
     * 两处若各自 `when` 一遍，分歧的表现是**迁移报告说"权限没变"而实际变了**
     * （或反过来把该判定制态的角色判成引用态 ⇒ 静默撤权），这是最难排查的一类。
     * 因此码集合的取值收敛到这一处；解析器只额外标注**来源**
     * （[RoleAuthoritySource.TEMPLATE_DECLARED] / [RoleAuthoritySource.TEMPLATE_ALL_TENANT_CODES]）。
     */
    fun currentCodes(tenantPermissionCodes: Set<String>): Set<String> = when (val set = codeSet) {
        is RoleTemplateCodeSet.Explicit -> set.codes
        RoleTemplateCodeSet.AllTenantCodes -> tenantPermissionCodes
    }

    override fun toString(): String =
        "RoleTemplate(templateCode=$templateCode, roleCode=$roleCode, tier=$tier, " +
            "codeSet=${codeSetKind}, source=$source, status=$status)"

    /**
     * PC2 的一部分：改展示字段与交付面开关（名称/说明/`tenantUsable`/`tenantCustomizable`/`isAssignable`）。
     *
     * @return **实际变化的字段名**（`changedFields`）。S2 的 `RoleTemplateRevisedEvt` 用它区分
     *   "只改了名字"与"权限集合变了"；这里返回而不是收参数，因为"什么变了"只有聚合自己知道。
     *
     * ## 为什么要求"至少一处有变化"（T-INV-7）
     *
     * 一个什么都不改的修订请求，如果静默成功，读模型与审计会记下一次"修订"而实际上什么都没发生；
     * 与既有 `Role.changeResources` 的"角色权限清单未发生变化"同一口径。
     *
     * ⚠️ **组合调用时的顺序**：一次 PC2 若同时改开关与码集合，调用方应在**确有开关变化时**
     * 才调用本方法，否则它会因为"没有变化"而拒绝整条命令（这是刻意的：守卫宁可响亮）。
     */
    fun revise(
        name: String,
        description: String?,
        tenantUsable: Boolean,
        tenantCustomizable: Boolean,
        isAssignable: Boolean,
    ): Set<String> {
        requireInvariant(status == RoleTemplateStatus.ACTIVE, "模板已退役，不可修订（T-INV-9 的状态前置）")
        val trimmedName = name.trim()
        requireInvariant(trimmedName.isNotBlank(), "模板名称不能为空")
        val trimmedDescription = description?.trim()?.takeIf { it.isNotEmpty() }
        validateTierCombination(tier, tenantUsable)

        val changed = buildSet {
            if (trimmedName != this@RoleTemplate.name) add(FIELD_NAME)
            if (trimmedDescription != this@RoleTemplate.description) add(FIELD_DESCRIPTION)
            if (tenantUsable != this@RoleTemplate.tenantUsable) add(FIELD_TENANT_USABLE)
            if (tenantCustomizable != this@RoleTemplate.tenantCustomizable) add(FIELD_TENANT_CUSTOMIZABLE)
            if (isAssignable != this@RoleTemplate.isAssignable) add(FIELD_IS_ASSIGNABLE)
        }
        requireInvariant(changed.isNotEmpty(), "模板未发生任何变化（T-INV-7）")

        this.name = trimmedName
        this.description = trimmedDescription
        this.tenantUsable = tenantUsable
        this.tenantCustomizable = tenantCustomizable
        this.isAssignable = isAssignable
        return changed
    }

    /**
     * PC2 的一部分：**全量替换**显式码集合（不是增量——增量语义下"并发两次变更"会静默合并，
     * 最终码集合无人能预测，与既有 `Role.changeResources` 同口径）。
     *
     * 三条守卫叠在一起，缺一条就是一种提权或静默事故：
     * - `AllTenantCodes` 形态 ⇒ 拒绝（它**没有可改的码**，T-INV-11）；
     * - `source = BUILTIN` ⇒ 拒绝（出厂定义由代码声明维护，T-INV-8）；
     * - 新集合必须仍在目录内、层级与 `tier` 一致（T-INV-4），且**不得挤掉 `retainedCodes`**（T-INV-12）。
     *
     * @param bindable 本次允许绑定的权限码（由 application 层从运行时目录构造）
     * @return `changedFields`：本次变化涉及 `resourceCodes`
     */
    fun changeResourceCodes(codes: Collection<String>, bindable: BindablePermissions): Set<String> {
        requireInvariant(status == RoleTemplateStatus.ACTIVE, "模板已退役，不可修订（T-INV-9 的状态前置）")
        val explicit = codeSet as? RoleTemplateCodeSet.Explicit
            ?: throw InvariantViolationException(
                "模板 $templateCode 的码集合是规则式全集（ALL_TENANT_CODES）形态：没有任何可改的码（T-INV-11）",
            )
        requireInvariant(
            source == TemplateSource.MANUAL,
            "出厂模板（source=BUILTIN）的码集合由代码声明维护，后台不得修改（T-INV-8）",
        )
        val normalized = normalizeExplicitCodes(codes, bindable, tier)
        requireInvariant(normalized != explicit.codes, "模板的权限码集合未发生变化（T-INV-7）")
        val missingRetained = retainedCodes - normalized
        requireInvariant(
            missingRetained.isEmpty(),
            "这些码是本模板的保留码（retainedCodes），不得从显式码集合里移除：$missingRetained（T-INV-12）",
        )

        codeSet = RoleTemplateCodeSet.Explicit(normalized)
        return setOf(FIELD_RESOURCE_CODES)
    }

    /**
     * PC2 的一部分：全量替换保留码清单（RC-9 的自锁守卫清单）。
     *
     * `retainedCodes` 的合法性与模板形态无关：它必须**全部是目录里存在的 `tier = TENANT` 的码**
     * （T-INV-5）。`AllTenantCodes` 形态下"⊆ 模板码集合"不再字面成立（该形态根本没有码集合），
     * 因此这条底线是两种形态通用的；`Explicit` 形态另加 T-INV-12（必须是模板自己有的码）。
     *
     * @param bindable 本次允许绑定的权限码（判定"目录里存在且是租户层"）
     * @return `changedFields`：本次变化涉及 `retainedCodes`
     */
    fun changeRetainedCodes(codes: Collection<String>, bindable: BindablePermissions): Set<String> {
        requireInvariant(status == RoleTemplateStatus.ACTIVE, "模板已退役，不可修订（T-INV-9 的状态前置）")
        requireInvariant(
            source == TemplateSource.MANUAL,
            "出厂模板（source=BUILTIN）的保留码由代码声明维护，后台不得修改（T-INV-8）",
        )
        val normalized = normalizeRetainedCodes(codes, bindable)
        requireInvariant(normalized != retainedCodes, "模板的保留码清单未发生变化（T-INV-7）")

        retainedCodes = normalized
        return setOf(FIELD_RETAINED_CODES)
    }

    /**
     * PC3：退役（行保留，不物理删除，T-INV-10）。
     *
     * @param retiredAt 退役时刻。**本阶段（S1）不产出领域事件**，因此它暂时只有一个去处：
     *   持久化侧按"状态迁移到 `RETIRED`"给 `p_role_template.retired_at` 打点
     *   （蓝图 §2.2 把 `retiredAt` 移出聚合：状态由 `status` 表达，时刻不被任何业务判断读取）。
     *   S2 落地 `PE3` 时由它承载同一个值（签名因此保持文档口径 `retire(at)`）。
     */
    @Suppress("UNUSED_PARAMETER")
    fun retire(retiredAt: Instant) {
        requireInvariant(
            status == RoleTemplateStatus.ACTIVE,
            "模板已是退役态，重复退役不静默成功（T-INV-9）",
        )
        status = RoleTemplateStatus.RETIRED
    }

    /** PC4：重启（`RETIRED` → `ACTIVE`）；已有引用一直在按它解析，重启只是重新允许新采用。 */
    fun revive() {
        requireInvariant(
            status == RoleTemplateStatus.RETIRED,
            "模板未处于退役态，重复重启不静默成功（T-INV-9）",
        )
        status = RoleTemplateStatus.ACTIVE
    }

    companion object {

        /** `templateCode`：点分小写路径，根段固定 `tpl`（TM-1；与资源节点标识同形、一眼可分）。 */
        private val TEMPLATE_CODE_PATTERN = Regex("^tpl(\\.[a-z][a-z0-9-]*)+$")

        /** `roleCode` 的格式：与既有角色 code 完全一致（TM-1，沿用 `Role` 的正则）。 */
        private val ROLE_CODE_PATTERN = Regex("^[A-Za-z][A-Za-z0-9_:\\-]{1,63}$")

        /** `changedFields` 的取值：与 `domain-events.md` PE2 的字段名逐字一致。 */
        const val FIELD_NAME = "name"
        const val FIELD_DESCRIPTION = "description"
        const val FIELD_TENANT_USABLE = "tenantUsable"
        const val FIELD_TENANT_CUSTOMIZABLE = "tenantCustomizable"
        const val FIELD_IS_ASSIGNABLE = "isAssignable"
        const val FIELD_RESOURCE_CODES = "resourceCodes"
        const val FIELD_RETAINED_CODES = "retainedCodes"

        /**
         * 工厂：定义一个出厂（`BuiltinRoleTemplates` 登记）或运营（PC1）模板。
         *
         * 不接收 `templateId`/`createdAt`：前者被自然键取代（见类 KDoc），后者是纯审计字段、
         * 由持久化侧维护（`registered_at`）。
         *
         * @param bindable 本次允许绑定的权限码（目录事实由调用方给，聚合不读运行时目录）
         */
        fun define(
            templateCode: String,
            roleCode: String,
            name: String,
            description: String? = null,
            tier: PermissionTier,
            tenantUsable: Boolean,
            tenantCustomizable: Boolean,
            isAssignable: Boolean,
            source: TemplateSource,
            codeSet: RoleTemplateCodeSet,
            retainedCodes: Collection<String> = emptySet(),
            bindable: BindablePermissions,
        ): RoleTemplate {
            requireInvariant(
                TEMPLATE_CODE_PATTERN.matches(templateCode),
                "模板标识必须是点分小写路径且根段为 tpl（如 tpl.tenant-admin）：$templateCode",
            )
            requireInvariant(
                ROLE_CODE_PATTERN.matches(roleCode),
                "模板的 roleCode 格式不正确（沿用角色 code 规则）：$roleCode",
            )
            val trimmedName = name.trim()
            requireInvariant(trimmedName.isNotBlank(), "模板名称不能为空")
            validateTierCombination(tier, tenantUsable)

            val normalizedCodeSet = normalizeCodeSet(codeSet, bindable, tier)
            if (normalizedCodeSet is RoleTemplateCodeSet.AllTenantCodes) {
                // T-INV-11：规则式全集只允许出厂声明，且必须面向租户
                requireInvariant(
                    tier == PermissionTier.TENANT && tenantUsable,
                    "规则式全集（ALL_TENANT_CODES）只适用于面向租户的模板：要求 tier = TENANT 且 tenantUsable = true",
                )
                requireInvariant(
                    source == TemplateSource.BUILTIN,
                    "规则式全集（ALL_TENANT_CODES）只允许出现在出厂声明（source=BUILTIN）里（T-INV-11）",
                )
            }
            val normalizedRetained = normalizeRetainedCodes(retainedCodes, bindable)
            if (normalizedCodeSet is RoleTemplateCodeSet.Explicit) {
                val outside = normalizedRetained - normalizedCodeSet.codes
                requireInvariant(
                    outside.isEmpty(),
                    "保留码必须是模板自己显式声明的码：$outside（T-INV-12）",
                )
            }

            return RoleTemplate(
                templateCode = templateCode,
                initialRoleCode = roleCode,
                initialName = trimmedName,
                initialDescription = description?.trim()?.takeIf { it.isNotEmpty() },
                tier = tier,
                initialCodeSet = normalizedCodeSet,
                source = source,
                initialTenantUsable = tenantUsable,
                initialTenantCustomizable = tenantCustomizable,
                initialIsAssignable = isAssignable,
                initialRetainedCodes = normalizedRetained,
                initialStatus = RoleTemplateStatus.ACTIVE,
            )
        }

        /**
         * 从持久化状态重建聚合（仓储适配器专用；不发事件，理由同 `Role.rehydrate`）。
         *
         * `AllTenantCodes` 形态**带码**是非法数据（`code_set_kind = ALL_TENANT_CODES` 却存在
         * `p_role_template_resource` 行）：类型上已经不可能（[RoleTemplateCodeSet.AllTenantCodes]
         * 没有码字段），因此这条由适配器在装配时 fail-fast 拒绝——见 `RoleTemplateEntity.toDomain`。
         */
        fun rehydrate(
            templateCode: String,
            roleCode: String,
            name: String,
            description: String?,
            tier: PermissionTier,
            codeSet: RoleTemplateCodeSet,
            source: TemplateSource,
            tenantUsable: Boolean,
            tenantCustomizable: Boolean,
            isAssignable: Boolean,
            retainedCodes: Set<String>,
            status: RoleTemplateStatus,
        ): RoleTemplate {
            requireInvariant(
                TEMPLATE_CODE_PATTERN.matches(templateCode),
                "库里的模板标识格式不合法：$templateCode",
            )
            requireInvariant(
                ROLE_CODE_PATTERN.matches(roleCode),
                "库里的 roleCode 格式不合法：$roleCode",
            )
            requireInvariant(name.isNotBlank(), "库里的模板名称为空：$templateCode")
            validateTierCombination(tier, tenantUsable)
            return RoleTemplate(
                templateCode = templateCode,
                initialRoleCode = roleCode,
                initialName = name,
                initialDescription = description,
                tier = tier,
                initialCodeSet = codeSet,
                source = source,
                initialTenantUsable = tenantUsable,
                initialTenantCustomizable = tenantCustomizable,
                initialIsAssignable = isAssignable,
                initialRetainedCodes = retainedCodes,
                initialStatus = status,
            )
        }

        /** T-INV-3：`tenantUsable` 与 `tier` 的组合（两种方向都守，改开关与定义走同一条规则）。 */
        private fun validateTierCombination(tier: PermissionTier, tenantUsable: Boolean) {
            if (tenantUsable) {
                requireInvariant(
                    tier == PermissionTier.TENANT,
                    "tenantUsable = true 的模板必须 tier = TENANT（TM-2：让租户可见的模板携带平台层码等于一条提权暗道）",
                )
            }
            if (tier == PermissionTier.PLATFORM) {
                requireInvariant(
                    !tenantUsable,
                    "tier = PLATFORM 的模板必须 tenantUsable = false（TM-2）",
                )
            }
        }

        /** 归一化显式码集合：去空白、去重、排序；**允许空集**（TM-3），因此没有"非空"守卫。 */
        private fun normalizeExplicitCodes(
            codes: Collection<String>,
            bindable: BindablePermissions,
            tier: PermissionTier,
        ): Set<String> {
            val normalized = codes.map { it.trim() }.filter { it.isNotEmpty() }.toSortedSet()
            val outside = normalized.filterNot { bindable.canBind(it, tier) }
            requireInvariant(
                outside.isEmpty(),
                "这些权限码不在资源目录内，或层级与模板的 tier（$tier）不一致：$outside（T-INV-4）",
            )
            return normalized
        }

        /** 归一化保留码：必须都是目录里存在的 `tier = TENANT` 的码（T-INV-5，两种形态通用）。 */
        private fun normalizeRetainedCodes(
            codes: Collection<String>,
            bindable: BindablePermissions,
        ): Set<String> {
            val normalized = codes.map { it.trim() }.filter { it.isNotEmpty() }.toSortedSet()
            val outside = normalized.filterNot { bindable.canBind(it) }
            requireInvariant(
                outside.isEmpty(),
                "保留码必须是资源目录里存在的租户层（tier = TENANT）权限码：$outside（T-INV-5）",
            )
            return normalized
        }

        /**
         * 归一化码集合本身：`Explicit` 走目录校验（T-INV-4）；`AllTenantCodes` **不做任何校验**。
         *
         * 它对目录"免疫"是刻意的（T-INV-4 的补充）：目录随发布变化永远不会让它失效，
         * 因此它也不产生任何启动期校验负担。
         */
        private fun normalizeCodeSet(
            codeSet: RoleTemplateCodeSet,
            bindable: BindablePermissions,
            tier: PermissionTier,
        ): RoleTemplateCodeSet = when (codeSet) {
            is RoleTemplateCodeSet.Explicit ->
                RoleTemplateCodeSet.Explicit(normalizeExplicitCodes(codeSet.codes, bindable, tier))

            RoleTemplateCodeSet.AllTenantCodes -> RoleTemplateCodeSet.AllTenantCodes
        }
    }
}

/** 模板来源：出厂声明（代码）或总控后台维护（运营）。 */
enum class TemplateSource {
    /** 代码声明（`BuiltinRoleTemplates`），启动登记器 upsert；**码集合不可后台修改**（T-INV-8）。 */
    BUILTIN,

    /** 总控后台创建/维护（PC1；本轮不提供入口）。 */
    MANUAL,
}

/** 模板生命周期状态（`ACTIVE` ⇄ `RETIRED`；`RETIRED` 不改变既有引用的解析结果，TM-5）。 */
enum class RoleTemplateStatus {
    /** 在架：可被修订、可被新采用（`tenantUsable = true` 时）。 */
    ACTIVE,

    /** 退役：不再允许**新的采用**，行保留，既有引用继续按它解析（不静默撤权）。 */
    RETIRED,
}
