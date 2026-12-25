package com.kmpc.identityaccess.infrastructure.jpa

import com.kmpc.contracts.vo.PermissionTier
import com.kmpc.contracts.vo.ResourceNode
import com.kmpc.contracts.vo.ResourceType
import com.kmpc.identityaccess.domain.role.PermissionResource
import com.kmpc.identityaccess.domain.role.ResourceSource
import com.kmpc.identityaccess.domain.role.Role
import com.kmpc.identityaccess.domain.role.RoleStatus
import com.kmpc.platform.persistence.jpa.OptAuditedEntity
import com.kmpc.platform.persistence.tenant.TenantTable
import com.kmpc.platform.persistence.tenant.TenantTableScope
import jakarta.persistence.CollectionTable
import jakarta.persistence.Column
import jakarta.persistence.ElementCollection
import jakarta.persistence.Entity
import jakarta.persistence.FetchType
import jakarta.persistence.Id
import jakarta.persistence.JoinColumn
import jakarta.persistence.Table
import jakarta.persistence.UniqueConstraint
import java.time.Instant

/**
 * `t_role`：角色目录（**租户级**表，物理名 `t_role_<tenantId>`）。
 *
 * `(tenant_id, code)` 唯一索引对应蓝图不变量"code 在 (tenantId, code) 内唯一"：
 * 表级隔离下每个租户本来就是独立物理表，因此物理上等价于"本租户分表内 code 唯一"，
 * 保留 `tenant_id` 列与联合唯一键是为了让**不变量在表结构里可读**（也给跨租户审计留一列事实）。
 *
 * 权限码用 `@ElementCollection`（`t_role_resource`）：集合表**必须与宿主同前缀** `t_`，
 * 否则平台的启动校验会拒绝启动（ADR-0005 §8 实测结论）——写错前缀等于一张不受租户改写保护的集合表。
 */
@Entity
@Table(
    name = "t_role",
    uniqueConstraints = [
        UniqueConstraint(name = "uk_t_role_tenant_code", columnNames = ["tenant_id", "code"]),
    ],
)
@TenantTable(TenantTableScope.TENANT)
class RoleEntity : OptAuditedEntity() {

    /**
     * 角色 id（雪花 id，应用侧生成；租户分表内唯一即可，无需全局唯一）。
     *
     * 列名与属性名都是 `id`（单列代理主键规则，见 ADR-0005 §14）。
     */
    @Id
    @Column(name = "id", length = 64, nullable = false)
    var id: Long = 0
        private set

    /** 归属租户；null 表示内置角色（本阶段不写入内置角色）。 */
    @Column(name = "tenant_id", length = 64, nullable = true)
    var tenantId: Long? = null
        private set

    /** 角色名称。 */
    @Column(name = "name", length = 64, nullable = false)
    var name: String = ""
        private set

    /** 角色 code（租户内唯一）。 */
    @Column(name = "code", length = 64, nullable = false)
    var code: String = ""
        private set

    /** 是否内置（内置不可修改/退役）。 */
    @Column(name = "builtin", nullable = false)
    var builtin: Boolean = false
        private set

    /**
     * 是否允许**手工授予**（2026-09-22 新增）。
     *
     * 三类教师角色为 `false`：它们通过"加入班级"获得，`/roles/grant` 传它们会被拒
     * （错误码 30013）。与 [builtin] 是两个属性——前者保护角色本身不被改，
     * 后者约束它能不能作为授予动作的输入。
     */
    @Column(name = "is_assignable", nullable = false)
    var isAssignable: Boolean = true
        private set

    /**
     * 引用的角色模板标识（`tpl.*`）；NULL = 自建态（2026-10-03 新增）。
     *
     * 跨层引用键：它指向 `p_role_template.template_code`（平台表）。**刻意不做外键**——
     * 跨层（平台表 vs 租户分表）的外键在表级隔离下无法表达，而且模板行缺失时的语义是
     * "解析 fail-closed + WARN"（见 `RoleAuthorityResolver`），不是"拒绝写入"。
     */
    @Column(name = "template_code", length = 100, nullable = true)
    var templateCode: String? = null
        private set

    /**
     * 是否已把权限码存到租户本地（引用态 `false` → 定制态 `true`）。
     *
     * 默认 `false` 是**升级语义的一部分**：存量行加上本列后一律是自建态
     * （`template_code` 为 NULL、本地码原样保留），继续按本地码解析，与升级前行为一致。
     */
    @Column(name = "customized", nullable = false)
    var customized: Boolean = false
        private set

    /**
     * 能否被定制（采用模板时从 `tenant_customizable` 拷贝）。
     *
     * 与 [builtin] 是**两个属性**：`builtin` 保护角色本体不被退役/改 code，
     * `customizable` 决定权限码能不能存到租户本地。三类教师角色是 `builtin + customizable = false`——
     * "凡 builtin 即可定制"的判定会让每个老师把自己改成管理员。
     */
    @Column(name = "customizable", nullable = false)
    var customizable: Boolean = true
        private set

    /** 启停状态（`ACTIVE` / `RETIRED`）；退役角色不参与权限解析。 */
    @Column(name = "status", length = 16, nullable = false)
    var status: String = RoleStatus.ACTIVE.name
        private set

    // 审计时间、乐观锁版本与逻辑删除标记来自 [OptAuditedEntity]（`opt_*` 四列）：
    // 原先这里自己声明 `created_at`，现在由基类的 `opt_created_at` 承担（同一个语义）。
    /**
     * 绑定的权限码清单（**本地**码；引用态下它不是事实来源）。
     *
     * 列名仍是 `t_role_resource.resource_code`（聚合侧字段已按蓝图改名为 `localResourceCodes`）：
     * 改列名要动全部分表的 DDL 与索引，而收益只是"名字更准"，代价却是又一次全库迁移。
     * 语义的名实一致由这个属性的注释与聚合侧 KDoc 承担。
     *
     * ## 为什么必须是可变集合
     *
     * Hibernate 会把该字段包成 `PersistentSet` 并原地维护；若用不可变 `Set` 并在更新时整体替换，
     * 替换掉的集合不再是受管集合（改动静默丢失）。
     * 取 `EAGER`：角色只在登录解析权限码与角色目录界面读取，数据量极小，换掉一类
     * `LazyInitializationException` 风险（权限解析发生在认证流程里，最不该在这里炸）。
     */
    @ElementCollection(fetch = FetchType.EAGER)
    @CollectionTable(
        name = "t_role_resource",
        joinColumns = [JoinColumn(name = "role_id", nullable = false)],
    )
    @Column(name = "resource_code", length = 100, nullable = false)
    var resourceCodes: MutableSet<String> = mutableSetOf()
        private set

    /** 用聚合状态覆盖本实体（新增与更新共用一条路径）。 */
    fun bind(role: Role) {
        id = role.id
        tenantId = role.tenantId
        name = role.name
        code = role.code
        builtin = role.builtin
        isAssignable = role.isAssignable
        customizable = role.customizable
        templateCode = role.templateCode
        customized = role.customized
        status = role.status.name
        replaceResources(role.localResourceCodes)
    }

    /**
     * 原地替换权限码集合。
     *
     * **必须原地 `clear()` + `addAll()`**（见 [resourceCodes] 的说明）：整体替换字段会让
     * Hibernate 丢掉对受管集合的跟踪，表现为"改了权限，库里没变"。
     */
    private fun replaceResources(codes: Set<String>) {
        if (resourceCodes.toSet() == codes) return
        resourceCodes.clear()
        resourceCodes.addAll(codes)
    }

    /** 转领域聚合（不产生事件）。 */
    fun toDomain(): Role = Role.rehydrate(
        roleId = id,
        tenantId = tenantId,
        name = name,
        code = code,
        localResourceCodes = resourceCodes.toSet(),
        builtin = builtin,
        isAssignable = isAssignable,
        customizable = customizable,
        templateCode = templateCode,
        customized = customized,
        status = RoleStatus.valueOf(status),
        createdAt = optCreatedInstant(),
        version = optVersion.toLong(),
    )
}

/**
 * `p_resource`：合并前端菜单树与权限码目录的平台级表（代码声明结构，运营维护展示）。
 * CODE 来源由登记器用原生 JDBC 写入，MANUAL 来源由 CRUD 写入；实体主要用于 JPQL 查询树。
 * 详见 `docs/backend/design-notes/identity-access.md`。
 */
@Entity
@Table(name = "p_resource")
@TenantTable(TenantTableScope.PLATFORM)
class PermissionResourceEntity {

    /** 树节点标识（点分路径，如 `staff.employee.create`；**不是**权限码）。 */
    @Id
    @Column(name = "code", length = 100, nullable = false)
    var code: String = ""
        private set

    /** 节点类型（DIRECTORY / MENU / BUTTON）。 */
    @Column(name = "type", length = 16, nullable = false)
    var type: String = ""
        private set

    /** 父节点标识；根为 null。 */
    @Column(name = "parent_code", length = 100, nullable = true)
    var parentCode: String? = null
        private set

    /** 展示名。 */
    @Column(name = "name", length = 100, nullable = false)
    var name: String = ""
        private set

    /** 图标名（仅目录/菜单）。 */
    @Column(name = "icon", length = 64, nullable = true)
    var icon: String? = null
        private set

    /** 页面路由（仅菜单）。 */
    @Column(name = "route", length = 200, nullable = true)
    var route: String? = null
        private set

    /** 页面组件标识（仅菜单）。 */
    @Column(name = "component", length = 200, nullable = true)
    var component: String? = null
        private set

    /** 是否在菜单中展示（仅菜单）。 */
    @Column(name = "visible", nullable = false)
    var visible: Boolean = true
        private set

    /** 同级排序。 */
    @Column(name = "sort", nullable = false)
    var sort: Int = 0
        private set

    /** 权限码（菜单可空、按钮必填）。 */
    @Column(name = "permission_code", length = 100, nullable = true)
    var permissionCode: String? = null
        private set

    /** 归属层（PLATFORM / TENANT）。 */
    @Column(name = "tier", length = 16, nullable = false)
    var tier: String = ""
        private set

    /**
     * 资源来源（CODE / MANUAL）。
     *
     * 启动登记器只负责 CODE；MANUAL 只由权限资源 CRUD 维护。没有这一列时，
     * “代码里删掉的节点标退役”会把后台维护资源一并误伤。
     */
    @Column(name = "source", length = 16, nullable = false)
    var source: String = ResourceSource.CODE.name
        private set

    /** 从代码声明中移除的时间；null = 仍然生效。 */
    @Column(name = "retired_at", nullable = true)
    var retiredAt: Instant? = null
        private set

    /** 最近一次登记时间。 */
    @Column(name = "registered_at", nullable = false)
    var registeredAt: Instant = Instant.EPOCH
        private set

    /** 新建行：由持久化适配器在主键尚未存在时调用。 */
    fun bindNew(node: ResourceNode, source: ResourceSource, registeredAt: Instant) {
        code = node.code
        applyNode(node, source, registeredAt)
    }

    /** 全量更新结构、展示与权限码字段；同键活动行复用。 */
    fun applyNode(node: ResourceNode, source: ResourceSource, registeredAt: Instant) {
        type = node.type.name
        parentCode = node.parentCode
        name = node.name
        icon = node.icon
        route = node.route
        component = node.component
        visible = node.visible
        sort = node.sort
        permissionCode = node.permissionCode
        tier = node.tier.name
        this.source = source.name
        this.registeredAt = registeredAt
        retiredAt = null
    }

    /** 标退役；不物理删除，保留历史角色绑定解释力。 */
    fun markRetired(retiredAt: Instant) {
        this.retiredAt = retiredAt
    }

    /** 读取快照。 */
    fun toDomain(): PermissionResource = PermissionResource(
        node = toResourceNode(),
        source = ResourceSource.valueOf(source),
        registeredAt = registeredAt,
    )

    /** 供既有资源树查询复用。 */
    fun toResourceNodeSnapshot(): ResourceNode = ResourceNode(
        code = code,
        type = ResourceType.valueOf(type),
        parentCode = parentCode,
        name = name,
        icon = icon,
        route = route,
        component = component,
        visible = visible,
        sort = sort,
        permissionCode = permissionCode,
        tier = PermissionTier.valueOf(tier),
    )
}
