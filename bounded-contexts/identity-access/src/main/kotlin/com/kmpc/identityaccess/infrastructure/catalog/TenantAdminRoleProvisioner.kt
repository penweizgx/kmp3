package com.kmpc.identityaccess.infrastructure.catalog

import com.kmpc.contracts.port.TeacherRoleCodes
import com.kmpc.contracts.port.TenantRoleProvisioningPort
import com.kmpc.contracts.vo.TeachingType
import com.kmpc.identityaccess.application.RoleTemplateNotFoundException
import com.kmpc.identityaccess.application.port.RoleRepository
import com.kmpc.identityaccess.application.port.RoleTemplateRepository
import com.kmpc.identityaccess.application.role.AdoptRoleTemplateCmd
import com.kmpc.identityaccess.application.role.AdoptRoleTemplateHandler
import com.kmpc.identityaccess.domain.role.Role
import com.kmpc.identityaccess.domain.role.RoleTemplate
import org.slf4j.LoggerFactory

/**
 * `TenantRoleProvisioningPort` 实现：经 TC1 采用 `tpl.tenant-admin` 开通引用态租户管理员（ADR-0008）。
 * 幂等且发 `RoleDefinedEvt`；`builtin = true` 防退役，不静默迁移既有快照式角色。
 * 详见 `docs/backend/design-notes/identity-access.md`。
 */
class TenantAdminRoleProvisioner(
    private val roles: RoleRepository,
    private val adoptRoleTemplate: AdoptRoleTemplateHandler,
    private val templates: RoleTemplateRepository,
) : TenantRoleProvisioningPort {

    private val log = LoggerFactory.getLogger(javaClass)

    override fun ensureTenantAdminRole(tenantId: Long): String {
        val existing = roles.findAllByCodes(setOf(TENANT_ADMIN_CODE))
        if (existing.isNotEmpty()) {
            warnIfUnprotected(tenantId, existing, TEMPLATE_OF[TENANT_ADMIN_CODE]!!)
            return TENANT_ADMIN_CODE
        }

        val adopted = adoptRoleTemplate.handle(
            AdoptRoleTemplateCmd(templateCode = BuiltinRoleTemplates.TENANT_ADMIN),
        )
        requireTemplateRoleCode(TEMPLATE_OF[TENANT_ADMIN_CODE]!!, adopted.code, TENANT_ADMIN_CODE)
        return TENANT_ADMIN_CODE
    }

    /**
     * 懒开通三类内置教师角色（`builtin = true`、`customizable = false`、`isAssignable = false`）。
     * code 取自 [TeachingType] 并在采用后校验防漂移；幂等跳过已存在角色且不改属性。
     * 详见 `docs/backend/design-notes/identity-access.md`。
     */
    override fun ensureTeacherRoles(tenantId: Long): TeacherRoleCodes = prepareTeacherRoles(tenantId)()

    override fun prepareTeacherRoles(tenantId: Long): () -> TeacherRoleCodes {
        val codes = TeacherRoleCodes(
            headTeacher = TeachingType.HEAD_TEACHER.roleCode,
            teacher = TeachingType.TEACHER.roleCode,
            lifeTeacher = TeachingType.LIFE_TEACHER.roleCode,
        )
        val existing = roles.findAllByCodes(codes.all).mapTo(hashSetOf()) { it.code }
        val missing = TEACHER_ROLE_TEMPLATES.filter { (_, code) -> code !in existing }.map { (template) -> template }
        val source = if (missing.isEmpty()) emptyMap() else templates.findByCodes(missing).associateBy { it.templateCode }
        return { openTeacherRoles(tenantId, codes, source) }
    }

    private fun openTeacherRoles(
        tenantId: Long,
        codes: TeacherRoleCodes,
        source: Map<String, RoleTemplate>,
    ): TeacherRoleCodes {
        val existing = roles.findAllByCodes(codes.all).associateBy { it.code }
        TEACHER_ROLE_TEMPLATES.forEach { (templateCode, code) ->
            val alreadyThere = existing[code]
            if (alreadyThere != null) {
                warnIfUnprotected(tenantId, listOf(alreadyThere), templateCode)
                return@forEach
            }
            val template = source[templateCode] ?: throw RoleTemplateNotFoundException(templateCode)
            val adopted = adoptRoleTemplate.adopt(template)
            requireTemplateRoleCode(templateCode, adopted.code, code)
        }
        return codes
    }

    /**
     * 既有角色是否还带着"内置保护"与"模板引用"（不符只告警，**不改库**）。
     *
     * 三种历史形态都会在这里现形：
     * ① `builtin = false`（2026-09-18 之前建的）⇒ 角色可被退役，自举入口可被删掉；
     * ② `template_code IS NULL`（S2 之前的快照式角色）⇒ 目录新增的权限码到不了它；
     * ③ `customized = true` 且本地码里没有模板的保留码 ⇒ 定制时绕过了自锁守卫。
     *
     * **刻意不在这里偷偷改库**：静默修改一个已存在的权限对象比报出来更危险；
     * 这里给出可执行的修法（迁移脚本），让运维自己决定时点。
     */
    private fun warnIfUnprotected(tenantId: Long, existing: List<Role>, expectedTemplateCode: String) {
        if (existing.none { it.builtin }) {
            log.warn(
                "租户 {} 的内置角色 {} 存在但未标记为 builtin：它可被退役（内置角色的保护失效）。" +
                    "修法：UPDATE t_role_{} SET builtin = b'1' WHERE code = '{}'（并确认没有同名角色）。",
                tenantId,
                expectedTemplateCode,
                tenantId,
                existing.first().code,
            )
        }
        existing.filter { it.templateCode != expectedTemplateCode }.forEach { role ->
            log.warn(
                "租户 {} 的角色 {} 不是引用态（template_code={}，期望 {}，customized={}）：" +
                    "它的权限码是本地的**快照**，目录新增的权限码不会自动到达它。" +
                    "修法：迁移前行为不变（继续按本地码解析），要跟随模板就执行 " +
                    "scripts/migrate-role-template-refs.sh（只对本租户）或 S3 的 MC1 迁移命令。",
                tenantId,
                role.code,
                role.templateCode ?: "NULL",
                expectedTemplateCode,
                role.customized,
            )
        }
    }

    /** 模板的 `roleCode` 必须与开通方期望的 code 一致（不一致＝声明漂移，必须立刻炸出来）。 */
    private fun requireTemplateRoleCode(templateCode: String, adoptedCode: String, expectedCode: String) {
        check(adoptedCode == expectedCode) {
            "角色模板 $templateCode 的 roleCode 是 $adoptedCode，而开通路径期望 $expectedCode：" +
                "两者不一致说明模板声明与 TeachingType/TENANT_ADMIN_CODE 漂移了。" +
                "后果：派生的角色在员工授予事实里查不到 ⇒ 该角色的人静默零权限。"
        }
    }

    companion object {

        /**
         * 内置租户管理员角色的 code。
         *
         * **落库格式的一部分**（写进 `t_role.code` 与员工的角色集合），改名等于一次跨上下文破坏。
         */
        const val TENANT_ADMIN_CODE: String = "tenant-admin"

        /** 展示名（可改：判定幂等性只看 code；采用时由模板的 `name` 拷进角色）。 */
        const val TENANT_ADMIN_NAME: String = "租户管理员"

        /** code → 出厂模板标识（开通路径与告警文案共用一份映射）。 */
        private val TEMPLATE_OF: Map<String, String> = mapOf(
            TENANT_ADMIN_CODE to BuiltinRoleTemplates.TENANT_ADMIN,
            TeachingType.HEAD_TEACHER.roleCode to BuiltinRoleTemplates.TEACHER_HEAD,
            TeachingType.TEACHER.roleCode to BuiltinRoleTemplates.TEACHER,
            TeachingType.LIFE_TEACHER.roleCode to BuiltinRoleTemplates.TEACHER_LIFE,
        )

        /**
         * 三类教师角色：模板标识 → 期望的 code。
         *
         * code 取自 `TeachingType.*.roleCode`（**唯一定义点**），模板标识取自
         * `BuiltinRoleTemplates`（同样是唯一定义点）——本类只做它们之间的**对应**，
         * 不重复任何字面量。对应写错的后果由 [requireTemplateRoleCode] 立刻炸出来。
         */
        private val TEACHER_ROLE_TEMPLATES: List<Pair<String, String>> = listOf(
            BuiltinRoleTemplates.TEACHER_HEAD to TeachingType.HEAD_TEACHER.roleCode,
            BuiltinRoleTemplates.TEACHER to TeachingType.TEACHER.roleCode,
            BuiltinRoleTemplates.TEACHER_LIFE to TeachingType.LIFE_TEACHER.roleCode,
        )
    }
}
