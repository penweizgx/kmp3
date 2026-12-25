package com.kmpc.identityaccess.domain.role

/**
 * 租户角色的**启停状态**（`t_role.status`；蓝图 `domain-aggregates.md` §3.1/§3.3）。
 *
 * ## 为什么与 [RoleTemplateStatus] 是两个类型
 *
 * 两者字面一样、语义不同：「角色的启停」是租户管理员对自己目录里那一份角色的动作（TC4/TC5），
 * 「模板的在架」是总控对出厂定义的动（PC3/PC4）。合成一个枚举的后果是**两个状态机被允许互相赋值**
 * （`template.status = role.status` 编译通过），而它们的前置条件与守卫完全不同
 * （模板退役不校验引用面，角色退役必须校验生效授予数为 0）。
 *
 * ## 取值
 *
 * - [ACTIVE]：参与解析（引用态/定制态/自建态都可能在 ACTIVE 下）；
 * - [RETIRED]：**不参与解析**（解析分支的第一条），因此退役是真正生效的动作而不是标记；
 *   重启（[Role.revive]）把 origin 原样带回——退役不改变"这个角色从哪来"。
 */
enum class RoleStatus {
    /** 在用：可被解析、可被授予、可进入角色目录与可授予清单。 */
    ACTIVE,

    /** 已退役：解析时跳过；行保留（不可物理删除，R-INV-11），`revive()` 可回到 [ACTIVE]。 */
    RETIRED,
}

/**
 * 租户角色权限码的**来源态**（蓝图 §3.1 的 `resourceOrigin`）。
 *
 * ## 它是派生值，不是聚合状态字段
 *
 * 它由 `(templateCode, customized)` **派生**（三个取值与三种状态一一对应），仅供事件（TE1~TE6）
 * 与读模型（RM3/RM4）使用。聚合里**只存两个原始字段**：存一份枚举就会出现
 * "`customized = true` 但 origin 写着引用态"这种自相矛盾的行——与本设计反复排除的东西同类
 * （同一个判据见 [RoleTemplateCodeSet] 与 `domain-aggregates.md` §8.2）。
 *
 * ## 与事件的关系
 *
 * 它是**跨进程序列化事实**（发件箱里读得到），而"引用态解析出来的有效权限码集合"**绝不进事件**
 * （那等于在读侧把快照请回来）。两者的区别是：本枚举只描述"码从哪来"，
 * 不携带任何一个码。
 */
enum class RoleResourceOrigin {
    /** 引用态（`templateCode ≠ null` ∧ `customized = false`）：有效码现取模板当前码集合。 */
    TEMPLATE_REF,

    /** 定制态（`templateCode ≠ null` ∧ `customized = true`）：有效码取本地码。 */
    TEMPLATE_CUSTOMIZED,

    /** 自建态（`templateCode = null`）：有效码取本地码；也包括未迁移的旧内置角色（MG-1）。 */
    LOCAL,
}
