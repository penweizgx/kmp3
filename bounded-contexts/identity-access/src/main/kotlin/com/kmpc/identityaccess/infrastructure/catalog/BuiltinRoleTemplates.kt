package com.kmpc.identityaccess.infrastructure.catalog

import com.kmpc.contracts.vo.PermissionTier
import com.kmpc.contracts.vo.TeachingType
import com.kmpc.identityaccess.domain.role.BindablePermissions
import com.kmpc.identityaccess.domain.role.ResourceCatalog
import com.kmpc.identityaccess.domain.role.ResourceTree
import com.kmpc.identityaccess.domain.role.RoleTemplate
import com.kmpc.identityaccess.domain.role.RoleTemplateCodeSet
import com.kmpc.identityaccess.domain.role.TemplateSource

/**
 * **出厂角色模板声明**（代码事实，由 [RoleTemplateRegistrar] 在启动期幂等投影进平台表 `p_role_template`）。
 *
 * ## 七条出厂声明
 *
 * | `templateCode` | `roleCode` | `tenantCustomizable` | `isAssignable` | 定位 |
 * |---|---|---|---|---|
 * | `tpl.tenant-admin` | `tenant-admin` | `true` | `true` | 租户管理员（规则式全集，不可收缩） |
 * | `tpl.hq-operator` | `hq-operator` | `true` | `true` | 总部操作员（建校区、配校区管理员、集团基线、只读监管各校区业务） |
 * | `tpl.campus-admin` | `campus-admin` | `true` | `true` | 校区管理员（本校区配置/校历/教务/人员/招生/考勤/收费只读与留存审批） |
 * | `tpl.campus-finance` | `campus-finance` | `true` | `true` | 校区财务（校区收费/预收/退款/月度核算/流水/配置 + 必要学籍班级只读） |
 * | `tpl.teacher-head` | `teacher-head` | `false` | `false` | 班主任老师（任教派生：本班名册、学生/家长只读、日考勤、请假审批与登记） |
 * | `tpl.teacher` | `teacher` | `false` | `false` | 普通老师（任教派生：本班名册、日考勤签到、请假只读） |
 * | `tpl.teacher-life` | `teacher-life` | `false` | `false` | 生活老师（任教派生：本班名册、考勤与请假只读） |
 *
 * 显式权限集合按当前上下文已装配的 [BindablePermissions] 过滤：
 * - 在完整组合根（`kmp3-app`）中，所有业务上下文均已加载，声明的全部权限码都会绑定落库；
 * - 在 `identity-access` 独立模块测试中，只绑定当前测试上下文中已注册的子集，避免跨模块编译耦合。
 */
object BuiltinRoleTemplates {

    /** 租户管理员模板标识（规则式全集）。 */
    const val TENANT_ADMIN: String = "tpl.tenant-admin"

    /** 总部操作员模板标识。 */
    const val HQ_OPERATOR: String = "tpl.hq-operator"

    /** 校区管理员模板标识。 */
    const val CAMPUS_ADMIN: String = "tpl.campus-admin"

    /** 校区财务模板标识。 */
    const val CAMPUS_FINANCE: String = "tpl.campus-finance"

    /** 班主任模板标识（任教派生）。 */
    const val TEACHER_HEAD: String = "tpl.teacher-head"

    /** 普通老师模板标识（任教派生）。 */
    const val TEACHER: String = "tpl.teacher"

    /** 生活老师模板标识（任教派生）。 */
    const val TEACHER_LIFE: String = "tpl.teacher-life"

    private val HQ_OPERATOR_CODES: Set<String> = linkedSetOf(
        // 组织、校区与集团基础配置（可写）
        "org:node:read",
        "org:node:create-campus",
        "org:node:create-department",
        "org:node:update",
        "org:node:config-read",
        "org:node:config-update",
        "org:campus:lifecycle",
        "org:calendar:read",
        "org:calendar:import",
        "org:calendar:logs",
        "org:calendar:tenant-scope",
        "org:term:read",
        "org:term:manage",
        "tenant:dict:read",
        "tenant:dict:manage",
        // 配置校区管理员（人员建档、组织归属、账号关联、授撤角色；不含彻底删除员工与改角色权限定义）
        "identity:role:read",
        "staff:employee:list",
        "staff:employee:detail",
        "staff:employee:create",
        "staff:employee:update",
        "staff:employee:transfer",
        "staff:employee:assign-org",
        "staff:employee:grant-role",
        "staff:employee:revoke-role",
        "staff:employee:link-account",
        "staff:employee:unlink-account",
        "staff:employee:resign",
        "staff:teaching:read",
        // 监管各校区业务数据（纯只读，不直接修改校区一线业务数据）
        "org:clazz:read",
        "enroll:admission:read",
        "enroll:student:read",
        "enroll:roster:read",
        "enroll:guardian:read",
        "attendance:scope:read",
        "attendance:day:read",
        "attendance:student:read",
        "attendance:audit:read",
        "attendance:leave:read",
        "billing:campus:read",
        "billing:status:read",
        "billing:record:read",
        "billing:record:export",
    )

    private val CAMPUS_ADMIN_CODES: Set<String> = linkedSetOf(
        // 校区、校历与教务
        "org:node:read",
        "org:node:update",
        "org:node:config-read",
        "org:node:config-update",
        "org:calendar:read",
        "org:calendar:override",
        "org:calendar:restore",
        "org:calendar:logs",
        "org:term:read",
        "org:clazz:read",
        "org:clazz:open",
        "org:clazz:update",
        "org:clazz:close",
        // 校区人员与任教安排（不含彻底删除与改角色定义）
        "staff:employee:list",
        "staff:employee:detail",
        "staff:employee:create",
        "staff:employee:update",
        "staff:employee:assign-org",
        "staff:employee:assign-teaching",
        "staff:employee:release-teaching",
        "staff:employee:link-account",
        "staff:employee:unlink-account",
        "staff:employee:resign",
        "staff:teaching:read",
        // 招生与学籍
        "enroll:admission:read",
        "enroll:admission:manage",
        "enroll:student:read",
        "enroll:student:manage",
        "enroll:membership:manage",
        "enroll:roster:read",
        "enroll:guardian:read",
        "enroll:guardian:manage",
        // 校区考勤与请假
        "attendance:scope:read",
        "attendance:campus:manage",
        "attendance:clazz:maintain",
        "attendance:day:read",
        "attendance:day:manage",
        "attendance:day:batch-manage",
        "attendance:student:read",
        "attendance:audit:read",
        "attendance:leave:read",
        "attendance:leave:decide",
        "attendance:leave:manage",
        // 收费监管与预收留存审批（不含直接现金收退）
        "billing:campus:read",
        "billing:status:read",
        "billing:record:read",
        "billing:deposit:approve",
    )

    private val CAMPUS_FINANCE_CODES: Set<String> = linkedSetOf(
        // 校区收费全流程（不含预收留存审批，与校区管理员职责分离）
        "billing:campus:read",
        "billing:status:read",
        "billing:record:read",
        "billing:record:export",
        "billing:charge:write",
        "billing:charge:adjust",
        "billing:refund:write",
        "billing:plan:write",
        "billing:deposit:retain",
        "billing:fund:transfer",
        "billing:month:write",
        "billing:month:reconcile",
        "billing:clearance:write",
        "billing:settings:write",
        // 必要关联只读
        "org:node:read",
        "org:clazz:read",
        "enroll:student:read",
        "enroll:roster:read",
        "enroll:guardian:read",
    )

    private val TEACHER_HEAD_CODES: Set<String> = linkedSetOf(
        "org:clazz:read",
        "org:calendar:read",
        "enroll:roster:read",
        "enroll:student:read",
        "enroll:guardian:read",
        "attendance:scope:read",
        "attendance:clazz:maintain",
        "attendance:day:read",
        "attendance:day:manage",
        "attendance:day:batch-manage",
        "attendance:student:read",
        "attendance:audit:read",
        "attendance:leave:read",
        "attendance:leave:decide",
        "attendance:leave:manage",
    )

    private val TEACHER_CODES: Set<String> = linkedSetOf(
        "org:clazz:read",
        "org:calendar:read",
        "enroll:roster:read",
        "attendance:scope:read",
        "attendance:clazz:maintain",
        "attendance:day:read",
        "attendance:day:manage",
        "attendance:day:batch-manage",
        "attendance:student:read",
        "attendance:leave:read",
    )

    private val TEACHER_LIFE_CODES: Set<String> = linkedSetOf(
        "org:clazz:read",
        "org:calendar:read",
        "enroll:roster:read",
        "attendance:scope:read",
        "attendance:day:read",
        "attendance:student:read",
        "attendance:leave:read",
    )

    /** 全部出厂模板声明（已过不变量校验）。 */
    fun all(tree: ResourceTree, bindable: BindablePermissions = tree.bindable()): List<RoleTemplate> = listOf(
        tenantAdminTemplate(bindable),
        assignableRoleTemplate(
            templateCode = HQ_OPERATOR,
            roleCode = "hq-operator",
            name = "总部操作员",
            description = "集团总部运营：创建校区、配置校区管理员与集团基线，只读查看各校区业务数据",
            codes = resolveBindable(HQ_OPERATOR_CODES, bindable),
            bindable = bindable,
        ),
        assignableRoleTemplate(
            templateCode = CAMPUS_ADMIN,
            roleCode = "campus-admin",
            name = "校区管理员",
            description = "本校区日常管理：校区配置与校历、教务班级、员工与任教、招生学籍、考勤请假及收费监管",
            codes = resolveBindable(CAMPUS_ADMIN_CODES, bindable),
            bindable = bindable,
        ),
        assignableRoleTemplate(
            templateCode = CAMPUS_FINANCE,
            roleCode = "campus-finance",
            name = "校区财务",
            description = "本校区收费经办：收费办理、预收与退款、月度核算、流水查询导出与收费项目配置",
            codes = resolveBindable(CAMPUS_FINANCE_CODES, bindable),
            bindable = bindable,
        ),
        teacherTemplate(
            templateCode = TEACHER_HEAD,
            teachingType = TeachingType.HEAD_TEACHER,
            codes = resolveBindable(TEACHER_HEAD_CODES, bindable),
            bindable = bindable,
        ),
        teacherTemplate(
            templateCode = TEACHER,
            teachingType = TeachingType.TEACHER,
            codes = resolveBindable(TEACHER_CODES, bindable),
            bindable = bindable,
        ),
        teacherTemplate(
            templateCode = TEACHER_LIFE,
            teachingType = TeachingType.LIFE_TEACHER,
            codes = resolveBindable(TEACHER_LIFE_CODES, bindable),
            bindable = bindable,
        ),
    )

    private fun resolveBindable(desired: Set<String>, bindable: BindablePermissions): Set<String> =
        desired.filterTo(linkedSetOf()) { bindable.canBind(it) }

    private fun tenantAdminTemplate(bindable: BindablePermissions): RoleTemplate = RoleTemplate.define(
        templateCode = TENANT_ADMIN,
        roleCode = TenantAdminRoleProvisioner.TENANT_ADMIN_CODE,
        name = TenantAdminRoleProvisioner.TENANT_ADMIN_NAME,
        description = "租户内的所有者：权限码＝资源目录里当前全部 tier = TENANT 的码（规则式全集，永不收缩）",
        tier = PermissionTier.TENANT,
        tenantUsable = true,
        tenantCustomizable = true,
        isAssignable = true,
        source = TemplateSource.BUILTIN,
        codeSet = RoleTemplateCodeSet.AllTenantCodes,
        retainedCodes = setOf(roleManageCode()),
        bindable = bindable,
    )

    private fun assignableRoleTemplate(
        templateCode: String,
        roleCode: String,
        name: String,
        description: String,
        codes: Set<String>,
        bindable: BindablePermissions,
    ): RoleTemplate = RoleTemplate.define(
        templateCode = templateCode,
        roleCode = roleCode,
        name = name,
        description = description,
        tier = PermissionTier.TENANT,
        tenantUsable = true,
        tenantCustomizable = true,
        isAssignable = true,
        source = TemplateSource.BUILTIN,
        codeSet = RoleTemplateCodeSet.Explicit(codes),
        retainedCodes = emptySet(),
        bindable = bindable,
    )

    /** 三个教师模板：由任教关系派生、不可定制、不可手工授予。 */
    private fun teacherTemplate(
        templateCode: String,
        teachingType: TeachingType,
        codes: Set<String>,
        bindable: BindablePermissions,
    ): RoleTemplate = RoleTemplate.define(
        templateCode = templateCode,
        roleCode = teachingType.roleCode,
        name = teachingType.displayName,
        description = "由任教关系派生：仅包含本班教学、名册与考勤相关权限，不可定制",
        tier = PermissionTier.TENANT,
        tenantUsable = true,
        tenantCustomizable = false,
        isAssignable = false,
        source = TemplateSource.BUILTIN,
        codeSet = RoleTemplateCodeSet.Explicit(codes),
        retainedCodes = emptySet(),
        bindable = bindable,
    )

    private fun roleManageCode(): String =
        ResourceCatalog.IDENTITY_ROLE_MANAGE.permissionCode
            ?: throw IllegalStateException("节点 ${ResourceCatalog.IDENTITY_ROLE_MANAGE.code} 没有权限码")
}
