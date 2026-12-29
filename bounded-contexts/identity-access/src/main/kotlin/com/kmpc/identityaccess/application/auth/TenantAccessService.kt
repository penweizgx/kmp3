package com.kmpc.identityaccess.application.auth

import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode

import com.kmpc.contracts.port.ParentDirectoryPort
import com.kmpc.contracts.port.StaffDirectoryPort
import com.kmpc.contracts.port.TenantIdentity
import com.kmpc.contracts.port.TenantViewPort
import com.kmpc.contracts.vo.PermissionTier
import com.kmpc.contracts.vo.TenantStatus
import com.kmpc.identityaccess.application.platform.PlatformAccessService
import com.kmpc.identityaccess.application.port.RoleRepository
import com.kmpc.identityaccess.application.port.RoleTemplateRepository
import com.kmpc.identityaccess.application.port.UserAccountRepository
import com.kmpc.identityaccess.domain.role.ResourceTree
import com.kmpc.identityaccess.domain.role.RoleAuthorityResolver
import com.kmpc.platform.persistence.tenant.TenantContext

/**
 * 某账号在某租户下的**访问结论**（每请求鉴权的产物）。
 *
 * 它同时回答了三件事，且三件事**必须来自同一次判定**（分成三次查询就会出现
 * "关系还在、角色已经撤了"这类自相矛盾的结果）：
 * 1. 能不能进这个租户（[employeeId] 非空，**或** [platformAdmin] 为真）；
 * 2. 在这个租户里是谁（[employeeId] / [employeeName]）；
 * 3. 能用哪些功能（[authorities]，由员工角色展开，或平台管理员的平台全量）。
 *
 * ## [employeeId] 为什么可空（2026-10-04 平台管理员）
 *
 * 平台管理员**不需要**在本租户有员工关系就能进（这正是"平台管理员"的含义），
 * 因此他在一个自己从未入职的租户里没有员工身份。[employeeId] 为 null 表达的就是这件事，
 * 而 [platformAdmin] 用来把两种情况分开：
 *
 * | tenantId | employeeId | platformAdmin | 含义 |
 * |---|---|---|---|
 * | null | null | false | 没有指定租户（平台级请求） |
 * | 非空 | null | false | **不可能**：普通账号没有员工关系就被拒了 |
 * | 非空 | null | true | 平台管理员进了一个他没有员工档案的租户 |
 * | 非空 | 非空 | true | 平台管理员恰好也是该租户的在职员工 |
 *
 * 不写 0、不写假 id：那会让"这个员工是谁"顺着审计字段流出错误事实。
 */
data class TenantAccess(
    val tenantId: Long,
    val employeeId: Long?,
    val employeeName: String?,
    /** 员工持有的角色 code（审计与排障用；权限判定只看 [authorities]）。 */
    val roleCodes: Set<String>,
    /** 由角色展开出的权限码集合（可能为空：刚入职尚未授权是正常状态）。 */
    val authorities: Set<String>,
    /** 本次访问是否以**平台管理员**身份成立（权限来自平台层，而不是员工角色）。 */
    val platformAdmin: Boolean = false,
    val templatePermissions: Map<String, Set<String>>? = null,
    val phone: String? = null,
    val identities: Set<TenantIdentity> = setOf(TenantIdentity.STAFF),
)

/**
 * 租户范围请求的准入拒绝。
 *
 * 各种原因（租户不存在、非 ACTIVE、租户已关闭、账号在本租户无有效员工关系、员工已离职）
 * **共用一种结果**：对客户端一律 403。刻意不细分到响应体里：把"租户存在但你没关系"
 * 与"租户不存在"区分开，等于给了一个枚举租户 id 的接口（本项目其他地方的登录报错也遵循同一口径）。
 * 原因写进服务端日志，排查靠日志而不是靠响应体。
 */
class TenantAccessDeniedException(message: String) :
    BizException(ErrorCode.TENANT_ACCESS_DENIED, message)

/**
 * 每请求的租户准入与权限解析（刻意不缓存，离职/撤权与新增权限码下次请求即生效）。
 * 普通账号须租户 `ACTIVE` 且有在职员工关系；平台管理员可进非 `CLOSED` 租户且取租户层全集。
 * 详见 `docs/backend/design-notes/identity-access.md` 与 `docs/backend/adr/0008-tenant-admin-authority-source.md`。
 */
class TenantAccessService(
    private val staffDirectory: StaffDirectoryPort,
    private val tenantView: TenantViewPort,
    private val roles: RoleRepository,
    private val templates: RoleTemplateRepository,
    /**
     * 合并后的资源树（启动期构造、**进程内不可变**）。
     *
     * 它只提供"目录里有哪些码"，不提供任何租户数据；`AllTenantCodes` 形态的模板解析它
     * （0 次 DB，且**不读** `p_resource`——那会把一次内存读取变成一次数据库往返，
     * 并把鉴权建在可能落后的投影上）。
     */
    private val resourceTree: ResourceTree,
    /** 平台管理员身份的解析入口（无租户头时也要有平台身份，见本类 KDoc）。 */
    private val platformAccess: PlatformAccessService,
    private val accounts: UserAccountRepository? = null,
    private val parentDirectory: ParentDirectoryPort = ParentDirectoryPort.NOOP,
) {

    /**
     * 判定账号能否进入租户，并解析其权限。
     *
     * @param platformAdmin 该账号是否是平台管理员（由 `JwtAuthenticationFilter` 每请求现算后传入，
     *   本服务**不**自己去查：一个请求只查一次，且无租户头的平台级请求也需要这个结论）
     * @throws TenantAccessDeniedException 租户不存在/对普通账号非 ACTIVE，或账号在本租户无有效员工关系
     */
    fun authorize(accountId: Long, tenantId: Long, platformAdmin: Boolean = false): TenantAccess {
        // 租户 id 是 `bigint` 主键（2026-09-20 起），"空白"这种非法形态已在过滤器解析请求头时
        // 被挡掉（非数字 → 403）；这里只需守住"不是合法编号"（0/负数）。
        if (tenantId <= 0) {
            throw TenantAccessDeniedException("租户 id 不是合法编号：$tenantId")
        }

        // ① 租户状态。普通账号必须 ACTIVE（蓝图 C8 的前置条件，与登录路径同一口径——
        //    "能进哪些租户"在登录响应里就只列 ACTIVE 的，这里再判一次是因为登录与请求之间
        //    租户状态可能已经变了）；平台管理员除 CLOSED 外都可进（见类 KDoc）。
        val status = tenantView.statusOf(tenantId)
        val statusAllowed = if (platformAdmin) {
            status != null && status != TenantStatus.CLOSED
        } else {
            status == TenantStatus.ACTIVE
        }
        if (!statusAllowed) {
            throw TenantAccessDeniedException(
                "租户不可用：tenantId=$tenantId status=${status?.name ?: "不存在"} platformAdmin=$platformAdmin",
            )
        }

        // ② 员工关系：**有效关联 + 在职员工**由供应方保证（离职会注销关联，双重保险）。
        //    平台管理员**允许没有**：他在一个自己从未入职的租户里的身份就是"平台管理员"。
        //    仍然查一次是为了"他恰好也是这里的员工"时能显示出真实的员工身份（审计更准），
        //    代价是一次点查，且只在平台管理员请求上发生。
        val employee = staffDirectory.employeeOf(accountId, tenantId)
        val phone = if (parentDirectory !== ParentDirectoryPort.NOOP) {
            accounts?.findById(accountId)?.phone
        } else {
            null
        }
        val hasParent = phone != null &&
            status == TenantStatus.ACTIVE &&
            parentDirectory.hasActiveGuardianInTenant(phone, tenantId)

        if (employee == null && !platformAdmin && !hasParent) {
            throw TenantAccessDeniedException(
                "账号在本租户没有有效员工或家长关系：accountId=$accountId tenantId=$tenantId",
            )
        }

        val roleCodes = employee?.roleCodes.orEmpty()
        val held = if (roleCodes.isEmpty()) emptyList() else TenantContext.runWith(tenantId) {
            roles.findAllByCodes(roleCodes)
        }
        val referenced = RoleAuthorityResolver.referencedTemplateCodes(held)
        val templatesByCode = if (referenced.isEmpty()) emptyMap() else {
            templates.findByCodes(referenced).associateBy { it.templateCode }
        }
        val tenantCodes = resourceTree.bindable().codesOf(PermissionTier.TENANT)
        val authorities = when {
            platformAdmin -> platformAccess.tenantScopeAuthorities()
            employee != null -> RoleAuthorityResolver.resolve(held, templatesByCode, tenantCodes)
            else -> emptySet()
        }
        val identities = buildSet {
            if (employee != null || platformAdmin) add(TenantIdentity.STAFF)
            if (hasParent) add(TenantIdentity.PARENT)
        }

        return TenantAccess(
            tenantId = tenantId,
            employeeId = employee?.employeeId,
            employeeName = employee?.displayName,
            roleCodes = roleCodes,
            authorities = authorities,
            platformAdmin = platformAdmin,
            templatePermissions = templatesByCode.mapValues { (_, template) -> template.currentCodes(tenantCodes) },
            phone = phone,
            identities = identities,
        )
    }
}
