package com.kmpc.identityaccess.infrastructure.catalog

import com.kmpc.contracts.port.AttendanceRolePermissionsPort
import com.kmpc.contracts.vo.PermissionTier
import com.kmpc.identityaccess.application.port.RoleRepository
import com.kmpc.identityaccess.application.port.RoleTemplateRepository
import com.kmpc.identityaccess.domain.role.ResourceTree
import com.kmpc.identityaccess.domain.role.RoleAuthorityResolver
import com.kmpc.identityaccess.domain.role.RoleStatus
import com.kmpc.platform.persistence.tenant.TenantContext

open class AttendanceRolePermissionsAdapter(
    private val roles: RoleRepository,
    private val templates: RoleTemplateRepository,
    private val resources: ResourceTree,
) : AttendanceRolePermissionsPort {
    override fun permissionsOf(roleCodes: Set<String>): Set<String> {
        TenantContext.require()
        if (roleCodes.isEmpty()) return emptySet()
        val held = roles.findAllByCodes(roleCodes)
        val referenced = RoleAuthorityResolver.referencedTemplateCodes(held)
        val source = if (referenced.isEmpty()) emptyMap() else templates.findByCodes(referenced).associateBy { it.templateCode }
        return RoleAuthorityResolver.resolve(held, source, resources.bindable().codesOf(PermissionTier.TENANT))
    }

    override fun permissionsOf(roleCodes: Set<String>, templatePermissions: Map<String, Set<String>>): Set<String> {
        TenantContext.require()
        if (roleCodes.isEmpty()) return emptySet()
        return roles.findAllByCodes(roleCodes).asSequence()
            .filter { it.status == RoleStatus.ACTIVE }
            .flatMap { role ->
                if (role.isTemplateReferenced) templatePermissions[role.templateCode].orEmpty()
                else role.localResourceCodes
            }.toSet()
    }
}
