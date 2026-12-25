package com.kmpc.identityaccess.domain.role

/**
 * 角色模板的**码集合**：两种形态，互斥且由类型保证（TM-7；`domain-aggregates.md` §2.1.1）。
 *
 * ## 为什么是密封类型，而不是"形态枚举 + 码集合"两个字段
 *
 * "枚举 + 集合"的组合能表达**非法状态**（形态写着"全集"，却又带着一份码），只能靠额外的
 * 运行期校验兜住；而"两份互相矛盾的事实同时存在"正是本模型反复排除的东西
 * （同一个判据见 `domain-aggregates.md` §8.2「有效权限码集合不进聚合」）。
 * 密封类型让 `when` **穷尽**：将来新增第三种形态时，漏掉分支＝编译失败，而不是运行期悄悄走错。
 *
 * 另外，**空集合不能表达"全集"**：[Explicit] 形态允许空集（TM-3：还没配权限的出厂定义），
 * 而它与"规则式全集"的语义**正好相反**（一个全无、一个全有）——用空集合兼表两者会让
 * "这个模板为什么零权限"变成只能靠猜。
 *
 * ## 形态不可变（T-INV-6 的同口径）
 *
 * 形态在 [RoleTemplate.define] 之后不可修改（没有"改形态"的方法）：改形态等于换一个模板，
 * 应当"退役旧的 + 定义新的"，与 `tier` 不可变的处理完全一致（TM-6）。
 */
sealed interface RoleTemplateCodeSet {

    /** 形态标记：持久化列 `p_role_template.code_set_kind` 的取值由它映射。 */
    val kind: RoleTemplateCodeSetKind

    /**
     * **声明里写下的**码集合。
     *
     * [AllTenantCodes] 恒为空集——注意它不是"空集语义"，而是"**无码可声明**"：
     * 它的码要到解析期才从内存目录现取（RC-1）。两者绝不能混为一谈，见类 KDoc。
     */
    val declaredCodes: Set<String>
        get() = when (this) {
            is Explicit -> codes
            AllTenantCodes -> emptySet()
        }

    /**
     * 显式声明的一批码（三个教师模板；将来总控创建的 `MANUAL` 模板）。
     *
     * 允许空集（TM-3）：空码集合的模板就是"还没配权限的出厂定义"，采用后角色零权限，
     * 是一个可表达的中间态（与角色聚合的"至少一个码"守卫不同，那条只作用于**本地码**）。
     */
    data class Explicit(val codes: Set<String>) : RoleTemplateCodeSet {
        override val kind: RoleTemplateCodeSetKind get() = RoleTemplateCodeSetKind.EXPLICIT
    }

    /**
     * 规则：**当次解析时**资源目录里全部 `tier = TENANT` 的权限码（`tpl.tenant-admin` 用它）。
     *
     * ## 为什么不存任何码（这条是本次建模的根因修复）
     *
     * 存了就是一份**会过期的快照**：今天写下的"目录全集"，明天新增一条码之后就不对了——
     * 那正是 `TenantAdminRoleProvisioner` 抄快照导致"目录新增的码到不了存量租户"（实测：
     * 2026-10-02 新增的 `org:node:config-read` 一个租户都没拿到）的同一个病。
     * 不存码，就**没有第二份事实**，也就没有"模板行里的码 vs 目录里的码谁对"的问题。
     *
     * ## 代价（明确接受，不许美化）
     *
     * 该形态的模板**永远无法收缩**：不能"有意不给管理员某个码"。某个码一旦进入目录
     * （`tier = TENANT`），**所有未定制租户的管理员立刻拥有它**，平台侧无法"只给指定角色"。
     * 将来若真有"要把某个码从管理员手里拿掉"的需求，只能**改机制**（给模板加例外清单、
     * 或退回显式清单），不是一个字段开关能解决的（TM-8）。
     */
    data object AllTenantCodes : RoleTemplateCodeSet {
        override val kind: RoleTemplateCodeSetKind get() = RoleTemplateCodeSetKind.ALL_TENANT_CODES
    }
}

/** 码集合的形态（持久化列的取值；`ALL_TENANT_CODES` 形态在码集合表里**没有任何行**）。 */
enum class RoleTemplateCodeSetKind {
    /** 显式码集合（码落 `p_role_template_resource`）。 */
    EXPLICIT,

    /** 规则式全集（不落任何码，解析期从内存目录现取）。 */
    ALL_TENANT_CODES,
}
