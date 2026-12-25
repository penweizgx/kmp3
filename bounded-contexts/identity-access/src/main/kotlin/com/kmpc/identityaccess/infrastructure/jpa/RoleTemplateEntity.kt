package com.kmpc.identityaccess.infrastructure.jpa

import com.kmpc.contracts.vo.PermissionTier
import com.kmpc.identityaccess.domain.role.RoleTemplate
import com.kmpc.identityaccess.domain.role.RoleTemplateCodeSet
import com.kmpc.identityaccess.domain.role.RoleTemplateCodeSetKind
import com.kmpc.identityaccess.domain.role.RoleTemplateStatus
import com.kmpc.identityaccess.domain.role.TemplateSource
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
 * `p_role_template`：角色模板注册表（自然主键 `template_code`，不继承 `OptAuditedEntity`）。
 * 含两张 `EAGER` 同前缀集合表：`p_role_template_resource` 与 `p_role_template_retained`。
 * 详见 `docs/backend/design-notes/identity-access.md`。
 */
@Entity
@Table(
    name = "p_role_template",
    uniqueConstraints = [
        UniqueConstraint(name = "uk_p_role_template_role_code", columnNames = ["role_code"]),
    ],
)
@TenantTable(TenantTableScope.PLATFORM)
class RoleTemplateEntity {

    /** 模板标识（点分小写路径，根段 `tpl`）；**业务自然键**。 */
    @Id
    @Column(name = "template_code", length = 100, nullable = false)
    var templateCode: String = ""
        private set

    /** 采用时写入租户角色的 `code`（全局唯一，含退役行）。 */
    @Column(name = "role_code", length = 64, nullable = false)
    var roleCode: String = ""
        private set

    /** 模板名（采用时拷贝为角色名，AD-4）；**运营可改的展示字段**，登记器只在 insert 时写。 */
    @Column(name = "name", length = 100, nullable = false)
    var name: String = ""
        private set

    /** 适用说明（展示字段，登记器只在 insert 时写）。 */
    @Column(name = "description", length = 500, nullable = true)
    var description: String? = null
        private set

    /** 归属层（`PLATFORM` / `TENANT`）；不可变（TM-6）。 */
    @Column(name = "tier", length = 16, nullable = false)
    var tier: String = PermissionTier.TENANT.name
        private set

    /** 是否可被租户采用（只控制新引用，RC-7）。 */
    @Column(name = "tenant_usable", nullable = false)
    var tenantUsable: Boolean = false
        private set

    /** 采用时写入角色的 `customizable`（AD-4）。 */
    @Column(name = "tenant_customizable", nullable = false)
    var tenantCustomizable: Boolean = false
        private set

    /** 采用时写入角色的 `is_assignable`（AD-4）。 */
    @Column(name = "is_assignable", nullable = false)
    var isAssignable: Boolean = true
        private set

    /** 来源（`BUILTIN` / `MANUAL`）；`BUILTIN` 的码集合不可后台修改（T-INV-8）。 */
    @Column(name = "source", length = 16, nullable = false)
    var source: String = TemplateSource.BUILTIN.name
        private set

    /** 生命周期状态（`ACTIVE` / `RETIRED`）；**登记器不覆盖它**（退役是运营的显式动作）。 */
    @Column(name = "status", length = 16, nullable = false)
    var status: String = RoleTemplateStatus.ACTIVE.name
        private set

    /** 码集合形态（`EXPLICIT` / `ALL_TENANT_CODES`）。 */
    @Column(name = "code_set_kind", length = 24, nullable = false)
    var codeSetKind: String = RoleTemplateCodeSetKind.EXPLICIT.name
        private set

    /** 最近一次登记（写入）时间。 */
    @Column(name = "registered_at", nullable = false)
    var registeredAt: Instant = Instant.EPOCH
        private set

    /** 最近一次退役时间；`status = ACTIVE` 时为 null。 */
    @Column(name = "retired_at", nullable = true)
    var retiredAt: Instant? = null
        private set

    /**
     * 模板的**显式**码集合。
     *
     * 必须是可变集合（Hibernate 把字段包成 `PersistentSet` 并原地维护）：整体替换字段会让
     * 脏检查丢掉对受管集合的跟踪，表现为"改了码，库里没变"（`RoleEntity` 记过同一条教训）。
     */
    @ElementCollection(fetch = FetchType.EAGER)
    @CollectionTable(
        name = "p_role_template_resource",
        joinColumns = [JoinColumn(name = "template_code", nullable = false)],
    )
    @Column(name = "resource_code", length = 100, nullable = false)
    var resourceCodes: MutableSet<String> = mutableSetOf()
        private set

    /** 保留码（RC-9 的自锁守卫清单）；与 [resourceCodes] **不是**子集关系，故单独一张表。 */
    @ElementCollection(fetch = FetchType.EAGER)
    @CollectionTable(
        name = "p_role_template_retained",
        joinColumns = [JoinColumn(name = "template_code", nullable = false)],
    )
    @Column(name = "resource_code", length = 100, nullable = false)
    var retainedCodes: MutableSet<String> = mutableSetOf()
        private set

    /** 新建行：由持久化适配器在主键尚未存在时调用（`registered_at` 只在首次写入时打点）。 */
    fun bindNew(template: RoleTemplate, at: Instant) {
        templateCode = template.templateCode
        registeredAt = at
        apply(template, at)
    }

    /**
     * 用聚合状态覆盖本实体（更新路径）。
     *
     * `retired_at` 由**状态迁移**打点（§2.2：聚合不持有退役时刻，它不被任何业务判断读取）：
     * 迁到 `RETIRED` 且原值为空 ⇒ 记本次时刻；回到 `ACTIVE` ⇒ 清空。
     */
    fun bind(template: RoleTemplate, at: Instant) {
        apply(template, at)
    }

    private fun apply(template: RoleTemplate, at: Instant) {
        roleCode = template.roleCode
        name = template.name
        description = template.description
        tier = template.tier.name
        tenantUsable = template.tenantUsable
        tenantCustomizable = template.tenantCustomizable
        isAssignable = template.isAssignable
        source = template.source.name
        status = template.status.name
        codeSetKind = template.codeSet.kind.name
        retiredAt = if (template.status == RoleTemplateStatus.RETIRED) (retiredAt ?: at) else null
        replaceInPlace(resourceCodes, template.codeSet.declaredCodes)
        replaceInPlace(retainedCodes, template.retainedCodes)
    }

    /**
     * 原地替换集合内容（`clear()` + `addAll()`，理由见 [resourceCodes]）。
     */
    private fun replaceInPlace(target: MutableSet<String>, codes: Set<String>) {
        if (target.toSet() == codes) return
        target.clear()
        target.addAll(codes)
    }

    /**
     * 转领域聚合（不发事件）。
     *
     * **非法数据在这里 fail-fast**：`code_set_kind = ALL_TENANT_CODES` 却存在码行，
     * 说明库里有"两份互相矛盾的事实"。此时**不能**挑一份"看起来对"的（挑哪份都会让
     * "这个模板到底给什么权限"变成不可预测），装配不出聚合就直接炸。
     */
    fun toDomain(): RoleTemplate {
        val kind = RoleTemplateCodeSetKind.valueOf(codeSetKind)
        val codeSet = when (kind) {
            RoleTemplateCodeSetKind.EXPLICIT -> RoleTemplateCodeSet.Explicit(resourceCodes.toSortedSet())

            RoleTemplateCodeSetKind.ALL_TENANT_CODES -> {
                check(resourceCodes.isEmpty()) {
                    "模板 $templateCode 的形态是 ALL_TENANT_CODES（规则式全集），却存在 ${resourceCodes.size} 条码行：" +
                        "${resourceCodes.toSortedSet()}。这是非法数据（两份互相矛盾的事实），" +
                        "修法：删掉这些行（登记器每次启动会清理），或把形态改回 EXPLICIT。"
                }
                RoleTemplateCodeSet.AllTenantCodes
            }
        }
        return RoleTemplate.rehydrate(
            templateCode = templateCode,
            roleCode = roleCode,
            name = name,
            description = description,
            tier = PermissionTier.valueOf(tier),
            codeSet = codeSet,
            source = TemplateSource.valueOf(source),
            tenantUsable = tenantUsable,
            tenantCustomizable = tenantCustomizable,
            isAssignable = isAssignable,
            retainedCodes = retainedCodes.toSortedSet(),
            status = RoleTemplateStatus.valueOf(status),
        )
    }
}
