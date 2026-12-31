package com.kmpc.identityaccess.domain.role

import com.kmpc.contracts.vo.PermissionTier
import com.kmpc.contracts.vo.ResourceNode
import com.kmpc.contracts.vo.ResourceType
import com.kmpc.platform.domain.InvariantViolationException
import com.kmpc.platform.domain.requireInvariant

/**
 * 资源树的**结构规则**（纯函数，不依赖任何框架）。
 *
 * 规则本身与"谁声明了哪一支"无关：它校验的是一棵**合并后**的树，
 * 因此既用于登记前的全量校验，也能被各上下文拿来校验自己那一支。
 *
 * ## 为什么规则要单独成一个对象，而不是散在 catalog 的构造里
 *
 * 规则要能被**单独测试**（喂一棵构造出来的坏树，断言它报错），也要能被**两处复用**。
 * 写在 `init {}` 里只能在校验整树时生效，且坏树没法构造出来测——那等于规则没有用例。
 */
object ResourceTreeRules {

    /**
     * 节点标识的格式：点分小写路径，如 `staff.employee.assign-org`。
     *
     * **不含冒号**：冒号留给权限码（`staff:employee:assign-org`）。两类标识一眼可分，
     * 排查时不会把"树节点"当成"权限码"去查 `t_role_resource`。
     * 段内允许连字符，让节点标识能与权限码的动作段**逐字对应**（`assign-org` ↔ `assign-org`），
     * 改一处时另一处一眼能找到。
     */
    private val CODE_PATTERN = Regex("^[a-z][a-z0-9-]*(\\.[a-z][a-z0-9-]*)*$")

    /** 权限码的格式：冒号三段（与 `@PreAuthorize` 里的字面量同形）。 */
    private val PERMISSION_PATTERN = Regex("^[a-z][a-z0-9-]*(:[a-z][a-z0-9-]*){2}$")

    /**
     * 校验整棵树，返回**按 code 排序**的清单（排序让"同一份声明产生同样的写入顺序"）。
     *
     * @throws InvariantViolationException 任一规则不满足
     */
    fun validate(nodes: List<ResourceNode>): List<ResourceNode> {
        requireInvariant(nodes.isNotEmpty(), "资源目录不得为空")

        // ① 标识唯一且格式正确
        val byCode = nodes.associateBy { it.code }
        requireInvariant(
            byCode.size == nodes.size,
            "资源节点标识重复：${nodes.groupingBy { it.code }.eachCount().filterValues { it > 1 }.keys}",
        )
        nodes.forEach { node ->
            requireInvariant(
                CODE_PATTERN.matches(node.code),
                "资源节点标识必须是点分小写路径（不含冒号，冒号留给权限码）：${node.code}",
            )
            node.permissionCode?.let { code ->
                requireInvariant(
                    PERMISSION_PATTERN.matches(code),
                    "权限码必须是「上下文:资源:动作」三段小写：$code（节点 ${node.code}）",
                )
            }
        }

        // ② 各类型自身的字段约束、父子类型合法、无环
        nodes.forEach { node ->
            validateOwnFields(node)
            node.parentCode?.let { parentCode ->
                val parent = byCode[parentCode]
                    ?: throw InvariantViolationException("资源节点 ${node.code} 的父节点不存在：$parentCode")
                val allowed = allowedParentsOf(node.type)
                requireInvariant(
                    parent.type in allowed,
                    "资源节点 ${node.code}（${node.type}）不能挂在 ${parent.type} 下" +
                        "（${node.type} 的父节点只能是 ${allowed.joinToString("/")}）",
                )
            }
            validateNoCycle(node, byCode)
        }

        // ③ 同一子树内 tier 一致：否则剪枝时会出现"租户树里冒出一个平台目录"
        nodes.forEach { node ->
            node.parentCode?.let { parentCode ->
                val parent = byCode.getValue(parentCode)
                requireInvariant(
                    parent.tier == node.tier,
                    "资源节点 ${node.code} 的 tier（${node.tier}）与父节点 ${parent.code}（${parent.tier}）不一致",
                )
            }
        }

        return nodes.sortedBy { it.code }
    }

    /** 某类型的节点允许挂在哪些类型下（层次约束的唯一事实源）。 */
    fun allowedParentsOf(type: ResourceType): Set<ResourceType> = when (type) {
        // 目录可嵌套；根目录没有父
        ResourceType.DIRECTORY -> setOf(ResourceType.DIRECTORY)
        // 根菜单没有父；菜单既可作为目录的直接子节点，也可继续嵌套多级菜单
        ResourceType.MENU -> setOf(ResourceType.DIRECTORY, ResourceType.MENU)
        // 按钮是页面内的授权点，必须挂在菜单下
        ResourceType.BUTTON -> setOf(ResourceType.MENU)
    }

    /** 各类型自身的字段约束（见 [ResourceNode] 的表格）。 */
    private fun validateOwnFields(node: ResourceNode) {
        requireInvariant(node.name.isNotBlank(), "资源节点 ${node.code} 缺少展示名")

        when (node.type) {
            ResourceType.DIRECTORY -> {
                requireInvariant(
                    node.permissionCode == null,
                    "目录不携带权限码（目录只是分组，不是一个能力）：${node.code}",
                )
                requireInvariant(
                    node.route == null && node.component == null,
                    "目录不打开页面（不得有 route/component）：${node.code}",
                )
            }

            ResourceType.MENU -> {
                requireInvariant(
                    node.route != null && node.component != null,
                    "菜单必须同时有 route 与 component（菜单的定义就是打开一个页面）：${node.code}",
                )
            }

            ResourceType.BUTTON -> {
                requireInvariant(
                    node.permissionCode != null,
                    "按钮必须携带权限码（没有权限码的按钮是纯装饰，会让人以为关掉它就安全了）：${node.code}",
                )
                requireInvariant(
                    node.route == null && node.component == null,
                    "按钮不打开页面（不得有 route/component）：${node.code}",
                )
                requireInvariant(node.icon == null, "按钮不设图标：${node.code}")
            }
        }
    }

    /** 沿父链上溯，若跳数超过节点总数说明有环。 */
    private fun validateNoCycle(node: ResourceNode, byCode: Map<String, ResourceNode>) {
        var cursor: ResourceNode? = node
        var hops = 0
        while (cursor?.parentCode != null) {
            hops++
            requireInvariant(hops <= byCode.size, "资源节点 ${node.code} 的父链存在环")
            cursor = byCode[cursor.parentCode]
        }
    }
}

/**
 * identity-access 自己声明的那一支资源树。
 *
 * ## 与旧 `PermissionCatalog` 的关系（2026-09-23 重写）
 *
 * 旧版是一份**扁平清单**（8 条 `code/name/group`），且把 org/staff/attend 的码也写在里面——
 * 那让"各上下文登记自己的码"变成"各上下文都去改 identity 的源文件"。
 * 新版是**树**，且本文件只声明 identity 自己的那一支；其余上下文各有一个
 * `ResourceCatalogPort` 实现，由登记器收集合并。
 *
 * ## 两支的接线状况（2026-10-04）
 *
 * - **租户层那一支**（`identity.*`）：`identity:role:read` / `identity:role:manage` 已于
 *   S2 接线（`RoleController` 的读写端点）；`identity:account:read` / `identity:account:manage`
 *   已于 Phase 4.5 接线（`AccountController` 的查询与启禁用端点），因此 [PENDING_WIRING] 已清空。
 * - **平台层那一支**（`platform.*`，见 [PLATFORM_ALL]）：本轮随平台管理员一起交付，
 *   六个码全部接线（platform-tenant 的两个 Controller），因此**不在** [PENDING_WIRING] 里。
 *
 * 为什么保留还没接线的码而不是删掉：它们已经落库、可能已被历史角色的 `t_role_resource` 引用；
 * 从目录里删掉只会让那些引用变成"指向一个不存在的码"，比留着更糟。
 * 由登记器的 `retired_at` 机制处理真正消失的节点。
 */
object ResourceCatalog {

    private const val IDENTITY_ROOT_CODE = "identity"

    /** 根目录：identity 那一支的起点。 */
    val IDENTITY_ROOT = ResourceNode(
        code = IDENTITY_ROOT_CODE,
        type = ResourceType.DIRECTORY,
        name = "身份与访问",
        icon = "key",
        sort = 10,
        tier = PermissionTier.TENANT,
    )

    /** 账号管理（禁用/启用/重置口令）。 */
    val IDENTITY_ACCOUNT = ResourceNode(
        code = "identity.account",
        type = ResourceType.MENU,
        parentCode = IDENTITY_ROOT_CODE,
        name = "账号管理",
        icon = "user-cog",
        route = "/identity/accounts",
        component = "identity/AccountList",
        visible = false,
        sort = 10,
        permissionCode = "identity:account:read",
    )

    /** 维护账号（禁用/启用等写操作）。 */
    val IDENTITY_ACCOUNT_MANAGE = ResourceNode(
        code = "identity.account.manage",
        type = ResourceType.BUTTON,
        parentCode = "identity.account",
        name = "维护账号",
        sort = 10,
        permissionCode = "identity:account:manage",
    )

    /** 角色管理。 */
    val IDENTITY_ROLE = ResourceNode(
        code = "identity.role",
        type = ResourceType.MENU,
        parentCode = IDENTITY_ROOT_CODE,
        name = "角色管理",
        icon = "shield",
        route = "/identity/roles",
        component = "identity/RoleList",
        visible = false,
        sort = 20,
        permissionCode = "identity:role:read",
    )

    /** 维护角色（定义角色、变更角色权限）。 */
    val IDENTITY_ROLE_MANAGE = ResourceNode(
        code = "identity.role.manage",
        type = ResourceType.BUTTON,
        parentCode = "identity.role",
        name = "维护角色",
        sort = 10,
        permissionCode = "identity:role:manage",
    )

    // ── 平台层（tier = PLATFORM；2026-10-04 平台管理员落地）────────────────────
    //
    // 这一支是**平台管理员**的权限码来源，与上面那支（tier = TENANT，由员工角色解析）
    // 是**两个层**：租户角色永远绑不上这一支的码（`BindablePermissions` 会以 10015 拒收），
    // 因此"租户管理员给自己勾上开租户的能力"这条路在模型上就是堵死的。
    //
    // 消费方是 platform-tenant 的两个 Controller（`OnboardingController` / `TenantQueryController`），
    // 它们的 `@PreAuthorize` 字面量与本清单是**同一批字符串**，由架构守卫
    // `ResourceWiringRulesTest` 双向校验（改一处而漏另一处会在构建期报红）。
    //
    // 为什么菜单只有一条：平台管理今天只做一件事——看租户、开租户。菜单下的按钮
    // 对应"平台管理员对某个租户能做的每一个动作"（一个动作一个码，不做 manage ⊇ read 的蕴含）。

    /** 平台管理（平台层根目录）。 */
    val PLATFORM_ROOT = ResourceNode(
        code = "platform",
        type = ResourceType.DIRECTORY,
        name = "平台管理",
        icon = "settings",
        sort = 90,
        tier = PermissionTier.PLATFORM,
    )

    /**
     * 租户管理（平台管理员的落地页）。
     *
     * `visible = true`：与 identity 那支（`visible = false`，能力尚未交付）不同，
     * 这个页面**本轮就交付**，平台管理员登录后应当看得到它。
     */
    val PLATFORM_TENANTS = ResourceNode(
        code = "platform.tenants",
        type = ResourceType.MENU,
        parentCode = "platform",
        name = "租户管理",
        icon = "building",
        route = "/platform/tenants",
        component = "platform/TenantList",
        sort = 10,
        permissionCode = "platform:tenant:list",
        tier = PermissionTier.PLATFORM,
    )

    /** 租户详情（`GET /api/tenants/{tenantId}`）。 */
    val PLATFORM_TENANT_DETAIL = ResourceNode(
        code = "platform.tenants.detail",
        type = ResourceType.BUTTON,
        parentCode = "platform.tenants",
        name = "查看租户详情",
        sort = 10,
        permissionCode = "platform:tenant:detail",
        tier = PermissionTier.PLATFORM,
    )

    /** 开通租户（`POST /api/onboarding`）——M5 那个"任何登录用户都能开租户"的缺口就堵在这里。 */
    val PLATFORM_ONBOARDING_CREATE = ResourceNode(
        code = "platform.tenants.create",
        type = ResourceType.BUTTON,
        parentCode = "platform.tenants",
        name = "开通租户",
        sort = 20,
        permissionCode = "platform:onboarding:create",
        tier = PermissionTier.PLATFORM,
    )

    /** 查看入驻进度（`GET /api/onboarding/{caseId}`）。 */
    val PLATFORM_ONBOARDING_READ = ResourceNode(
        code = "platform.tenants.progress",
        type = ResourceType.BUTTON,
        parentCode = "platform.tenants",
        name = "查看入驻进度",
        sort = 30,
        permissionCode = "platform:onboarding:read",
        tier = PermissionTier.PLATFORM,
    )

    /** 回报入驻步骤（`POST /api/onboarding/{caseId}/steps`，内部编排端点）。 */
    val PLATFORM_ONBOARDING_REPORT = ResourceNode(
        code = "platform.tenants.report",
        type = ResourceType.BUTTON,
        parentCode = "platform.tenants",
        name = "回报入驻步骤",
        sort = 40,
        permissionCode = "platform:onboarding:report",
        tier = PermissionTier.PLATFORM,
    )

    /** 激活租户（`POST /api/onboarding/{caseId}/activate`，内部编排端点）。 */
    val PLATFORM_ONBOARDING_ACTIVATE = ResourceNode(
        code = "platform.tenants.activate",
        type = ResourceType.BUTTON,
        parentCode = "platform.tenants",
        name = "激活租户",
        sort = 50,
        permissionCode = "platform:onboarding:activate",
        tier = PermissionTier.PLATFORM,
    )

    /** 平台层那一支（顺序即登记顺序；建树与展示顺序由 `sort` 决定）。 */
    val PLATFORM_ALL: List<ResourceNode> = listOf(
        PLATFORM_ROOT,
        PLATFORM_TENANTS,
        PLATFORM_TENANT_DETAIL,
        PLATFORM_ONBOARDING_CREATE,
        PLATFORM_ONBOARDING_READ,
        PLATFORM_ONBOARDING_REPORT,
        PLATFORM_ONBOARDING_ACTIVATE,
    )

    /**
     * 本上下文声明的全量节点（**不含**其他上下文的那几支）。
     *
     * 登记器会把各上下文的本清单合并成一棵整树后再校验——
     * 因此这里不调用 [ResourceTreeRules.validate]（单支校验会把"父节点在别的上下文"
     * 误判成"父节点不存在"）。
     */
    val ALL: List<ResourceNode> = listOf(
        IDENTITY_ROOT,
        IDENTITY_ACCOUNT,
        IDENTITY_ACCOUNT_MANAGE,
        IDENTITY_ROLE,
        IDENTITY_ROLE_MANAGE,
    ) + PLATFORM_ALL

    /** 本上下文声明的权限码。 */
    val PERMISSION_CODES: Set<String> = ALL.mapNotNull { it.permissionCode }.toSet()

    /**
     * **已声明、但后端还没有消费点**的权限码（2026-09-23；2026-10-03 更新）。
     *
     * 它是一份**显式登记**，不是静默容忍：接线守卫（`ResourceWiringGuard`）会把
     * "声明了码却没有 `@PreAuthorize` 消费它"报成失败，而这份清单是唯一允许的例外，
     * 且必须逐条写明理由。这样"某个能力还没做"这件事在代码里可读，
     * 而不是等到有人给角色勾上它、发现勾了没用才暴露。
     *
     * ## 2026-10-03（S2）移除了 `identity:role:manage`
     *
     * 它现在有真实消费点了：`/api/identity/roles` 下的五个写端点
     * （采用模板 / 改权限 / 恢复默认 / 退役 / 重启，见 `RoleController`）。
     * 按守卫自己的口径（"已经接线的码不得留在本清单里"），接线即删除——
     * 留着会让"哪些码还不能用"这个问题的答案变成错的。
     *
     * ## 2026-12-30（Phase 4.5）移除了 `identity:account:read` / `identity:account:manage`
     *
     * 两个码现已由 `AccountController`（`/api/identity/accounts` 下的查询与启用/禁用端点）消费，
     * 按守卫口径接线即移出——本上下文已无待接线权限码。
     * `identity:role:read` 被 `GET /api/identity/resources` 与角色读端点消费。
     */
    val PENDING_WIRING: Set<String> = emptySet()
}
