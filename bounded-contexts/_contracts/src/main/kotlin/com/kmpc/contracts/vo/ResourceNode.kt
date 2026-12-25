package com.kmpc.contracts.vo

/**
 * UI 资源类型（资源树的节点类型）。
 *
 * ## 树形结构（2026-09-23 维护者口径）
 *
 * ```
 * 目录/根菜单  ──►  菜单  ──►  按钮
 *              （可嵌套）      （页面内的功能点）
 * ```
 *
 * 层次约束：根节点可为目录或菜单；菜单可挂在目录或菜单下；按钮只能挂在菜单下。
 * 守卫见 `ResourceTreeRules`。
 * 这样约束的理由不是"三层好看"，而是每一层回答一个不同的问题：
 * 目录回答"这组功能叫什么"、菜单回答"打开哪个页面"、按钮回答"页面上哪个动作需要授权"。
 * 允许跨层（比如按钮直接挂目录）会让"权限的粒度"与"页面的结构"失去对应关系，
 * 前端渲染时也就无法判断该把它画成菜单项还是按钮。
 *
 * ## 为什么类型在 `_contracts`
 *
 * 资源树的声明方分散在各限界上下文（每个上下文声明自己那一支），而收集与登记发生在
 * identity-access。类型若各写一份，"org 声明成 MENU、identity 读成 DIRECTORY"这类不一致
 * 只会在运行期表现为"菜单渲染不出来"，因此类型必须只有一处定义（与 [TeachingType] 同理）。
 */
enum class ResourceType {
    /** 目录：只用于分组，不打开页面、不携带权限码。 */
    DIRECTORY,

    /** 菜单：打开一个具体页面（有路由与组件），可携带权限码。 */
    MENU,

    /** 按钮：页面内的功能点，**必须**携带权限码。 */
    BUTTON,
}

/**
 * 权限码的**归属层**：这条码由谁解析、谁有资格持有它。
 *
 * ## 它解决的问题（M5 的根因）
 *
 * 权限码只来自"员工持有的角色"，而**入驻发生在租户还不存在的时刻**——
 * 于是"谁能开租户"这个问题在现有模型里无处安放（`docs/API.md` §六 与计划 §七 M5 都记着这笔）。
 * 根因是目录里没有"这条码属于哪一层"的概念：所有码看起来都一样，
 * 于是无法表达"这条码只应由平台运营持有，租户角色不许绑"。
 *
 * ## 两条不变量（由守卫强制）
 *
 * 1. **租户角色不得绑定 [PLATFORM] 的码**：否则租户管理员可以给自己绑上
 *    `tenant:onboarding:manage`——一条纯凭角色配置就能完成的跨层提权；
 * 2. **同一子树内 tier 一致**：否则剪枝时会出现"租户树里冒出一个平台目录"。
 */
enum class PermissionTier {
    /**
     * 租户层：由**员工角色**解析（`TenantAccessService` 的既有路径）。
     *
     * 注意它描述的是"**由谁解析**"，不是"数据存在哪"：全部资源节点都存在同一张平台表
     * `p_resource` 里（资源树是平台级事实），tier 只决定它出现在哪一棵返回的树里。
     */
    TENANT,

    /**
     * 平台层：由**平台管理员**解析（2026-10-04 落地：平台授权表 `p_platform_operator`
     * + `PlatformAccessService`，消费方是入驻与租户清单端点）。
     *
     * 这条取值先于它的消费者存在了很久（Phase 4.4 之前"没有任何码是这个取值"），
     * 而那段等待正是它存在的理由：它让"入驻端点该挂什么码"有一个**可以表达的位置**，
     * 于是平台管理员落地时不需要回头改模型，只需要声明码 + 接线。
     *
     * 平台层码**租户角色永远绑不上**（`10015`）：它是"只有平台身份才有的能力"的类型级表达，
     * 而不是靠配置纪律维持的约定。
     */
    PLATFORM,
}

/**
 * UI 资源节点快照（[code] 为点分树标识，[permissionCode] 为冒号三段权限码；扁平声明、[children] 仅建树返回时填充）。
 * 一行为一权限码口径及各类型字段约束表见 `docs/backend/design-notes/contracts.md` §4.7。
 */
data class ResourceNode(
    val code: String,
    val type: ResourceType,
    val parentCode: String? = null,
    val name: String,
    val icon: String? = null,
    val route: String? = null,
    val component: String? = null,
    val visible: Boolean = true,
    val sort: Int = 0,
    val permissionCode: String? = null,
    val tier: PermissionTier = PermissionTier.TENANT,
    val children: List<ResourceNode> = emptyList(),
) {

    /** 是否是根节点（没有父）。 */
    val isRoot: Boolean get() = parentCode == null
}

/**
 * **跨上下文引用**的资源节点标识（唯一一处字面量）。
 *
 * ## 为什么需要它
 *
 * 资源节点归各自上下文声明，但有一处例外：identity 在开通**内置教师角色**时，
 * 需要给这些角色绑一个"最小集"权限码（`Role.define` 要求清单非空），
 * 而它要用的是 **staffing 声明的节点**。
 *
 * 两条路可选：
 * ① identity 里直接写 `"staff:employee:list"` —— 那是把别的上下文的权限码硬编码进来，
 *    改码时 identity 这边不会有任何编译期提示；
 * ② 双方都引用 `_contracts` 里的**节点标识常量**，由 identity 在运行时从资源目录查出
 *    对应的权限码 —— 改码只改一处，引用方自动跟随。
 *
 * 选 ②。这不是"多一层间接"，而是把"跨上下文引用"这件事从字符串字面量变成编译期符号——
 * 与 `TeachingType.roleCode` 的处理同理（"任教事实 → 角色"的唯一定义点）。
 *
 * ## 只登记**真的被跨上下文引用**的节点
 *
 * 本对象不是资源清单的副本（那会变成第二份事实源）。只有出现"甲上下文需要引用
 * 乙上下文的节点"时才在这里加一条，且必须写明谁在引用、为什么。
 */
object WellKnownResources {

    /**
     * 员工列表页节点（staffing 声明）。
     *
     * 引用方：identity 的 `TenantAdminRoleProvisioner`——内置教师角色的最小权限集取它的权限码
     * （教师看得到员工与班级名单是点名、任教名单的前提）。
     *
     * ⚠️ **待重定**：教师真正需要的是"看得到自己班的学生"（enrollment 的码，尚未存在），
     * 而本节点会让他们看到全校员工。enrollment 落地时改掉，方向是"最小集 + 数据收敛"。
     */
    const val STAFF_EMPLOYEE_LIST: String = "staff.employee"
}
