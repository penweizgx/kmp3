package com.kmpc.identityaccess.application.role

import com.kmpc.contracts.vo.PermissionTier
import com.kmpc.contracts.vo.ResourceNode
import com.kmpc.contracts.vo.ResourceType
import com.kmpc.contracts.vo.TeachingType
import com.kmpc.identityaccess.application.platform.PlatformAccessService
import com.kmpc.identityaccess.application.auth.TenantAccessService
import com.kmpc.identityaccess.domain.role.ResourceTree
import com.kmpc.identityaccess.domain.role.RoleAuthorityResolver
import com.kmpc.identityaccess.domain.role.RoleAuthoritySource
import com.kmpc.identityaccess.domain.role.RoleMigrationSkipReason
import com.kmpc.identityaccess.domain.role.RoleResourceOrigin
import com.kmpc.identityaccess.domain.role.RoleTemplateCodeSet
import com.kmpc.identityaccess.infrastructure.catalog.BuiltinRoleTemplates
import com.kmpc.identityaccess.testsupport.IdentityAccessTestBase
import com.kmpc.identityaccess.testsupport.IdentityEventTypes
import com.kmpc.identityaccess.testsupport.numberedId
import com.kmpc.platform.persistence.tenant.TenantContext
import com.kmpc.platform.testing.MySqlTestSupport
import com.kmpc.platform.testing.TestTenants
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * **MC1 存量角色迁移到模板引用**（S3 的验收核心；`requirements.md` MG-1~MG-5、A5，UC-M-01）。
 *
 * ## 本用例要证明的四件事（按重要性排序）
 *
 * 1. **任何角色的权限都不减少**（MG-2 的底线）：迁移前 / 迁移后各用**同一个**
 *    `RoleAuthorityResolver` 解析一次，断言"迁移后 ⊇ 迁移前"；判成定制态的角色
 *    还必须**逐字相同**（它是"迁移只改来源、不改权限"的字面表达）。
 * 2. **判定四类**（本地码 ⊆ 模板码 ⇒ 引用态；⊄ 且可定制 ⇒ 定制态；教师角色 ⊆ ⇒ 引用态
 *    且 `customizable` 保持 0；找不到模板 / 非内置 ⇒ 跳过不动）+ 一条安全收窄
 *    （⊄ 且**不可定制** ⇒ 跳过，见 `RoleMigrationSkipReason.NOT_CUSTOMIZABLE_EXTRA_CODES`）。
 * 3. **幂等**：第二次执行"已迁移 0 / 无需改动 N"，无第二条 TE6，角色行指纹逐字不变。
 * 4. **迁移把快照式角色接进了 S2 的解析链路**（最有价值的一条）：迁移后的存量管理员
 *    **立刻**拿到"目录里新发布的租户层码"，且整条链路**零数据作业**
 *    （角色行指纹不变、`t_role_resource` 不增行）。与 `RoleTemplateAdoptionA1IT` 的分工：
 *    那条证明"**新建**的引用态角色"享受 A1，这条证明**存量迁移之后**同样成立。
 *
 * ## 为什么造数走 `DefineRoleCmd`（真实命令）而不是拼 SQL
 *
 * 迁移前的存量角色形态是 **`builtin = true` ∧ `template_code IS NULL` ∧ 本地码是一份快照**——
 * 这正是 `DefineRoleCmd(builtin = true)` 建出来的行。走真实命令意味着"存量形态"由被测系统
 * 自己产生，而不是由用例的 SQL 假定；将来"存量形态"的定义变了（例如多一列），
 * 本用例会跟着失败，而不是继续用一份过期的手工 SQL 假装通过。
 */
class RoleTemplateMigrationMC1IT : IdentityAccessTestBase() {

    /** 走**真实**的 [TenantAccessService]（仅替换资源树入参），证明"迁移后接上了解析链路"。 */
    @Autowired
    private lateinit var realTenantAccessService: TenantAccessService

    /**
     * 平台身份服务（**真实 Bean**，2026-10-04 起 `TenantAccessService` 的第七个依赖）。
     *
     * 这里刻意注入真实实现而不是造替身：本用例构造一个 `TenantAccessService` 只为断言
     * "它和容器里那个是同一个类"，因此依赖必须与真实 Bean **逐个对齐**——
     * 换成替身会让"两边依赖不同"这件事被掩盖，而那正是这条断言要防的（有人给 bean 换了实现）。
     * 平台上没有该账号的平台授权行时它恒答"不是平台管理员"，因此不影响本用例的员工关系路径。
     */
    @Autowired
    private lateinit var platformAccess: PlatformAccessService

    /**
     * 判定四类 + 安全收窄：一次迁移同时覆盖"引用态 / 定制态 / 跳过"三种结局，
     * 并对**每一个**角色断言"权限不减少"。
     */
    @Test
    fun `存量内置角色按判定分别迁为引用态与定制态且任何角色都不丢权限`() {
        val tenantId = TestTenants.IDENTITY_A
        val tenantCodes = tenantCodes()
        // "目录里在建角色之后新增的一条码"：存量管理员的快照里没有它
        val releasedLater = tenantCodes.sorted().last()
        val adminSnapshot = tenantCodes - releasedLater
        val teacherCodes = templateCodesOf(BuiltinRoleTemplates.TEACHER)

        // ── 造数：六种存量角色（全部 template_code IS NULL）──
        val adminId = seedLegacyRole(tenantId, "tenant-admin", adminSnapshot, builtin = true)
        val headTeacherId = seedLegacyRole(
            tenantId,
            TeachingType.HEAD_TEACHER.roleCode,
            teacherCodes,
            builtin = true,
            isAssignable = false,
            customizable = false,
        )
        // ⊄ 但可定制：模板里没有 `identity:account:read`（手工补过码的租户就是这个形态）
        val customizedTeacherId = seedLegacyRole(
            tenantId,
            TeachingType.TEACHER.roleCode,
            teacherCodes + EXTRA_CODE,
            builtin = true,
            isAssignable = false,
            customizable = true,
        )
        // ⊄ 且不可定制：迁定制态违反 R-INV-6、迁引用态撤权 ⇒ 只能不动（安全收窄）
        val lockedTeacherId = seedLegacyRole(
            tenantId,
            TeachingType.LIFE_TEACHER.roleCode,
            teacherCodes + EXTRA_CODE,
            builtin = true,
            isAssignable = false,
            customizable = false,
        )
        // 找不到对应模板（builtin 但 roleCode 不在出厂模板清单里）；以及非内置角色
        val noTemplateId = seedLegacyRole(tenantId, "legacy-auditor", setOf(EXTRA_CODE), builtin = true)
        val selfMadeId = seedLegacyRole(tenantId, "custom-role", setOf(EXTRA_CODE), builtin = false)

        val roleIds = listOf(adminId, headTeacherId, customizedTeacherId, lockedTeacherId, noTemplateId, selfMadeId)
        val definedEventsFromSeeding = outboxCount(tenantId, IdentityEventTypes.ROLE_DEFINED)
        assertEquals(6, definedEventsFromSeeding, "前提自检：造数（6 个角色）本身发 6 条 E10")
        val before = roleIds.associateWith { effectiveCodes(tenantId, it) }
        assertTrue(
            fingerprintsOf(tenantId, headTeacherId).startsWith("NULL|"),
            "前提自检：迁移前班主任确实是自建态（template_code IS NULL）",
        )

        // ── 迁移 ──
        val report = migrateTenantRolesToTemplatesHandler.handle(
            MigrateTenantRolesToTemplatesCmd(tenantId = tenantId),
        )

        assertEquals(false, report.dryRun)
        assertEquals(3, report.changedCount, "三个角色应当被迁移：管理员 + 班主任 + 含多余码的老师")
        assertEquals(2, report.referencedCount, "本地码 ⊆ 模板码的两个（管理员、班主任）判为引用态")
        assertEquals(1, report.customizedCount, "本地码 ⊄ 模板码的那个判为定制态")
        assertEquals(0, report.unchanged.size, "首次迁移没有已是引用态的角色")
        assertEquals(3, report.skipped.size, "三个跳过：不可定制且超集 / 无模板 / 非内置")

        val migrationOf = report.migrated.associateBy { it.roleId }
        assertEquals(RoleResourceOrigin.TEMPLATE_REF, migrationOf.getValue(adminId).resultingOrigin)
        assertEquals(BuiltinRoleTemplates.TENANT_ADMIN, migrationOf.getValue(adminId).templateCode)
        assertEquals(RoleResourceOrigin.TEMPLATE_REF, migrationOf.getValue(headTeacherId).resultingOrigin)
        assertEquals(RoleResourceOrigin.TEMPLATE_CUSTOMIZED, migrationOf.getValue(customizedTeacherId).resultingOrigin)
        assertEquals(
            adminSnapshot,
            migrationOf.getValue(adminId).keptLocalCodes,
            "本地码原样保留在行里（回滚依据，MG-3）",
        )

        val skipReasons = report.skipped.associate { it.roleId to it.reason }
        assertEquals(RoleMigrationSkipReason.NOT_CUSTOMIZABLE_EXTRA_CODES, skipReasons[lockedTeacherId])
        assertEquals(RoleMigrationSkipReason.NO_MATCHING_TEMPLATE, skipReasons[noTemplateId])
        assertEquals(RoleMigrationSkipReason.NOT_BUILTIN, skipReasons[selfMadeId])

        // ── 落库形态（逐列断言，而不是只看报告）──
        assertEquals(
            1,
            countRows(
                "t_role_$tenantId",
                "id = $adminId AND template_code = '${BuiltinRoleTemplates.TENANT_ADMIN}' AND customized = b'0'",
            ),
            "管理员：引用态（template_code 写上、customized = 0）",
        )
        assertEquals(
            1,
            countRows(
                "t_role_$tenantId",
                "id = $customizedTeacherId AND template_code = '${BuiltinRoleTemplates.TEACHER}' AND customized = b'1'",
            ),
            "含多余码的老师：定制态（本地码继续生效）",
        )
        assertEquals(
            1,
            countRows(
                "t_role_$tenantId",
                "id = $headTeacherId AND customizable = b'0' " +
                    "AND template_code = '${BuiltinRoleTemplates.TEACHER_HEAD}'",
            ),
            "教师角色迁移后 customizable 必须保持 0（§4.4 不允许教师自定权限）",
        )
        assertEquals(
            3,
            countRows(
                "t_role_$tenantId",
                "id IN ($lockedTeacherId, $noTemplateId, $selfMadeId) AND template_code IS NULL",
            ),
            "跳过的角色必须保持自建态（MG-1：不迁移也不会坏）",
        )

        // ── **本片的底线：权限不减少** ──
        roleIds.forEach { roleId ->
            val after = effectiveCodes(tenantId, roleId)
            val codesBefore = before.getValue(roleId)
            assertTrue(
                after.containsAll(codesBefore),
                "角色 $roleId 迁移后丢了权限：迁移前 $codesBefore，迁移后 $after —— 本片绝不允许出现（MG-2）",
            )
        }

        // 引用态：有效码＝模板当前码（规则式全集 ⇒ 只增不减，且增量恰好是那条新码）
        assertEquals(tenantCodes, effectiveCodes(tenantId, adminId), "管理员此后跟随模板（＝目录全部租户层码）")
        assertEquals(
            before.getValue(adminId) + releasedLater,
            effectiveCodes(tenantId, adminId),
            "增量必须是模板相对快照多出来的那些码（不多不少）",
        )
        assertEquals(
            before.getValue(headTeacherId),
            effectiveCodes(tenantId, headTeacherId),
            "班主任：本地码恰好被模板码覆盖 ⇒ 引用态下权限**逐字相同**",
        )

        // 定制态 / 跳过：权限逐字相同
        listOf(customizedTeacherId, lockedTeacherId, noTemplateId, selfMadeId).forEach { roleId ->
            assertEquals(
                before.getValue(roleId),
                effectiveCodes(tenantId, roleId),
                "角色 $roleId 的权限必须逐字不变（定制态＝本地码；跳过＝今天的行为）",
            )
        }

        // ── TE6：每个被迁移的角色一条，且**不补发** RoleDefinedEvt（MG-5）──
        //    注意：造数本身走 `DefineRoleCmd`，六个角色各发一条 E10；要断言的是
        //    "迁移**没有新增** E10"（迁移不是"角色被重新定义"，重复定义会误导下游重建快照）。
        assertEquals(3, outboxCount(tenantId, IdentityEventTypes.ROLE_MIGRATED_TO_TEMPLATE))
        assertEquals(
            definedEventsFromSeeding,
            outboxCount(tenantId, IdentityEventTypes.ROLE_DEFINED),
            "迁移不得补发 E10（MG-5）：造数发了 6 条，迁移后仍是 6 条",
        )
        assertEquals(
            "$tenantId|tenant-admin|${BuiltinRoleTemplates.TENANT_ADMIN}|TEMPLATE_REF|1",
            singleRow(
                "SELECT CONCAT_WS('|', " +
                    "JSON_UNQUOTE(JSON_EXTRACT(payload, '$.tenantId')), " +
                    "JSON_UNQUOTE(JSON_EXTRACT(payload, '$.code')), " +
                    "JSON_UNQUOTE(JSON_EXTRACT(payload, '$.templateCode')), " +
                    "JSON_UNQUOTE(JSON_EXTRACT(payload, '$.resultingOrigin')), " +
                    "JSON_EXTRACT(payload, '$.migratedAt') IS NOT NULL) " +
                    "FROM t_outbox_event_$tenantId " +
                    "WHERE event_type = '${IdentityEventTypes.ROLE_MIGRATED_TO_TEMPLATE}' " +
                    "AND JSON_UNQUOTE(JSON_EXTRACT(payload, '$.code')) = 'tenant-admin'",
            ),
            "TE6 的字段口径（domain-events.md §2.7）：租户、code、模板、结果态、迁移时刻",
        )
        assertEquals(
            0,
            countRows(
                "t_outbox_event_$tenantId",
                "event_type = '${IdentityEventTypes.ROLE_MIGRATED_TO_TEMPLATE}' " +
                    "AND JSON_EXTRACT(payload, '$.keptLocalCodes') IS NULL",
            ),
            "keptLocalCodes 必须在事件里（它是事后核对「迁移有没有丢权限」的证据）",
        )

        // ── 可观测：迁移后 `TenantAdminRoleProvisioner.warnIfUnprotected` 的告警条件不再成立 ──
        // （那三条条件是：builtin = false / template_code IS NULL / 定制态却没有保留码）
        assertEquals(
            1,
            countRows(
                "t_role_$tenantId",
                "builtin = b'1' AND code IN ('tenant-admin', '${TeachingType.HEAD_TEACHER.roleCode}', " +
                    "'${TeachingType.TEACHER.roleCode}', '${TeachingType.LIFE_TEACHER.roleCode}') " +
                    "AND (template_code IS NULL OR template_code NOT IN " +
                    "('${BuiltinRoleTemplates.TENANT_ADMIN}', '${BuiltinRoleTemplates.TEACHER_HEAD}', " +
                    "'${BuiltinRoleTemplates.TEACHER}', '${BuiltinRoleTemplates.TEACHER_LIFE}'))",
            ),
            "只有那个「不可定制且超集」的角色还留在未受保护集合里（报告已点名理由），其余三个已接上模板",
        )
        assertEquals(
            0,
            countRows(
                "t_role_$tenantId",
                "id IN ($adminId, $headTeacherId, $customizedTeacherId, $lockedTeacherId, $noTemplateId) " +
                    "AND builtin = b'0'",
            ),
            "迁移不得改动 builtin（它是内置保护，不是迁移的判据结果）",
        )
        assertTrue(
            countRows("t_role_resource_$tenantId", "role_id = $adminId") > 0,
            "本地码必须留在行里——那是回滚依据（MG-3）",
        )
    }

    /**
     * **幂等**：第二次执行"已迁移 0 / 无需改动 N"，无第二条 TE6，角色行指纹逐字不变。
     *
     * 幂等的判据落在**报告**（而不是"没抛异常"）上：运维要能从输出一眼看出
     * "这次什么都没做"，而不是"跑完了但不知道是不是又改了一遍"。
     */
    @Test
    fun `重复执行是 no-op 且不产生第二条迁移事件`() {
        val tenantId = TestTenants.IDENTITY_B
        val tenantCodes = tenantCodes()
        val adminId = seedLegacyRole(tenantId, "tenant-admin", tenantCodes)
        val selfMadeId = seedLegacyRole(tenantId, "custom-role", setOf(EXTRA_CODE), builtin = false)

        val first = migrateTenantRolesToTemplatesHandler.handle(MigrateTenantRolesToTemplatesCmd(tenantId))
        assertEquals(1, first.changedCount)
        val fingerprintAfterFirst = roleRowFingerprint(tenantId, adminId)
        val localCodesAfterFirst = roleLocalCodes(tenantId, adminId)
        assertEquals(1, outboxCount(tenantId, IdentityEventTypes.ROLE_MIGRATED_TO_TEMPLATE))

        val second = migrateTenantRolesToTemplatesHandler.handle(MigrateTenantRolesToTemplatesCmd(tenantId))

        assertEquals(0, second.changedCount, "第二次执行不得再迁移任何角色")
        assertEquals(0, second.referencedCount + second.customizedCount)
        assertEquals(1, second.unchanged.size, "已迁移的管理员落进「无需改动」")
        assertEquals(RoleMigrationSkipReason.ALREADY_MIGRATED, second.unchanged.single().reason)
        assertEquals(1, second.skipped.size, "非内置角色仍然跳过（它永远不是候选）")
        assertEquals(selfMadeId, second.skipped.single().roleId)

        assertEquals(1, outboxCount(tenantId, IdentityEventTypes.ROLE_MIGRATED_TO_TEMPLATE), "不得有第二条 TE6")
        assertEquals(fingerprintAfterFirst, roleRowFingerprint(tenantId, adminId), "角色行（含乐观锁列）逐字不变")
        assertEquals(localCodesAfterFirst, roleLocalCodes(tenantId, adminId), "本地码也不得被重写")
        assertEquals(tenantCodes, effectiveCodes(tenantId, adminId), "权限仍等于模板当前码")
    }

    /**
     * **dry-run**：只报告将要发生的判定，**不写库、不发事件**。
     *
     * "不写库"用三条字面断言证明：`template_code` 全为 NULL、行指纹（含 `opt_version` /
     * `opt_modified_at`）逐字不变、TE6 一条都没有。
     */
    @Test
    fun `dry-run 只报告判定分布且完全不写库不发事件`() {
        val tenantId = TestTenants.IDENTITY_A
        val tenantCodes = tenantCodes()
        val releasedLater = tenantCodes.sorted().last()
        val adminSnapshot = tenantCodes - releasedLater
        val adminId = seedLegacyRole(tenantId, "tenant-admin", adminSnapshot)
        val headTeacherId = seedLegacyRole(
            tenantId,
            TeachingType.HEAD_TEACHER.roleCode,
            templateCodesOf(BuiltinRoleTemplates.TEACHER_HEAD),
            builtin = true,
            isAssignable = false,
            customizable = false,
        )
        val selfMadeId = seedLegacyRole(tenantId, "custom-role", setOf(EXTRA_CODE), builtin = false)
        val roleIds = listOf(adminId, headTeacherId, selfMadeId)
        val fingerprintsBefore = roleIds.associateWith { roleRowFingerprint(tenantId, it) }

        val report = migrateTenantRolesToTemplatesHandler.handle(
            MigrateTenantRolesToTemplatesCmd(tenantId = tenantId, dryRun = true),
        )

        assertEquals(true, report.dryRun)
        assertEquals(2, report.changedCount, "dry-run 报告的是**将要**迁移的两个角色")
        assertEquals(2, report.referencedCount, "两个都判为引用态（本地码 ⊆ 模板码）")
        assertEquals(0, report.customizedCount)
        assertEquals(1, report.skipped.size)
        assertEquals(RoleMigrationSkipReason.NOT_BUILTIN, report.skipped.single().reason)
        assertEquals(BuiltinRoleTemplates.TENANT_ADMIN, report.migrated.single { it.roleId == adminId }.templateCode)
        assertEquals(
            adminSnapshot,
            report.migrated.single { it.roleId == adminId }.keptLocalCodes,
            "报告要给出「保留的本地码」（运维据此判断回滚会回到什么状态）",
        )

        // 不写库
        assertEquals(0, countRows("t_role_$tenantId", "template_code IS NOT NULL"))
        roleIds.forEach { roleId ->
            assertEquals(
                fingerprintsBefore.getValue(roleId),
                roleRowFingerprint(tenantId, roleId),
                "dry-run 不得改动角色行（含 opt_version / opt_modified_at）",
            )
        }
        // 不发事件
        assertEquals(0, outboxCount(tenantId, IdentityEventTypes.ROLE_MIGRATED_TO_TEMPLATE))
        // 权限自然也没变（仍是本地快照）
        assertEquals(adminSnapshot, effectiveCodes(tenantId, adminId))
    }

    /**
     * **可回滚**（MG-3）：按 `docs/RUNBOOK.md` 的 SQL 回滚后，角色回到迁移前的形态与权限。
     *
     * 回滚是**数据动作、不需要发版**：`template_code` 置回 NULL、`customized` 置回 0，
     * 本地码一直在行里（迁移从未删过它）。
     */
    @Test
    fun `按 runbook 的 SQL 回滚后角色回到迁移前形态且权限不变`() {
        val tenantId = TestTenants.IDENTITY_A
        val tenantCodes = tenantCodes()
        val adminSnapshot = tenantCodes - tenantCodes.sorted().last()
        val adminId = seedLegacyRole(tenantId, "tenant-admin", adminSnapshot)
        val customizedId = seedLegacyRole(
            tenantId,
            TeachingType.TEACHER.roleCode,
            templateCodesOf(BuiltinRoleTemplates.TEACHER) + EXTRA_CODE,
            builtin = true,
            isAssignable = false,
            customizable = true,
        )
        val codesBefore = effectiveCodes(tenantId, adminId)
        val shapeBefore = roleShape(tenantId, adminId)

        migrateTenantRolesToTemplatesHandler.handle(MigrateTenantRolesToTemplatesCmd(tenantId))
        assertEquals(tenantCodes, effectiveCodes(tenantId, adminId), "前提：迁移后管理员跟随模板")

        // ── 回滚（runbook 的 SQL；逐角色一条，此处回滚管理员）──
        MySqlTestSupport.execute(
            dataSource,
            "UPDATE t_role_$tenantId SET template_code = NULL, customized = b'0' WHERE id = $adminId",
        )

        assertEquals(shapeBefore, roleShape(tenantId, adminId), "回滚后回到迁移前形态（四列 + 本地码逐字相同）")
        assertEquals(codesBefore, effectiveCodes(tenantId, adminId), "回滚后权限回到迁移前那一份（逐字相同）")
        assertEquals(
            null,
            TenantContext.runWith(tenantId) { roleRepository.findById(adminId)!!.templateCode },
            "聚合读回来也必须是自建态",
        )
        assertEquals(
            RoleResourceOrigin.LOCAL,
            TenantContext.runWith(tenantId) { roleRepository.findById(adminId)!!.resourceOrigin },
        )
        // 另一个角色不受影响（回滚是逐角色的数据动作）
        assertEquals(RoleResourceOrigin.TEMPLATE_CUSTOMIZED, roleOrigin(tenantId, customizedId))
    }

    /**
     * **最有价值的一条**：迁移**之后**，存量管理员立刻能拿到"目录里新发布的租户层码"，
     * 且整条链路**零数据作业**。
     *
     * 这条正是 ADR-0008 病根的收尾验收：迁移之前，无论目录怎么涨，这个管理员永远是那几条快照。
     */
    @Test
    fun `迁移后的存量管理员立刻拿到目录新发布的租户层码且零数据作业`() {
        val tenantId = TestTenants.IDENTITY_A
        val tenantCodes = tenantCodes()
        val adminSnapshot = tenantCodes - tenantCodes.sorted().last()
        val adminId = seedLegacyRole(tenantId, "tenant-admin", adminSnapshot)

        // ── 迁移（一次数据动作，此后不再需要任何作业）──
        migrateTenantRolesToTemplatesHandler.handle(MigrateTenantRolesToTemplatesCmd(tenantId))
        val fingerprintAfterMigration = roleRowFingerprint(tenantId, adminId)
        val resourceRowsAfterMigration = countRows("t_role_resource_$tenantId")

        // ── 发布：目录里多一条 tier = TENANT 的权限码（只存在于本次解析用的树里）──
        val released = ResourceTree(resourceTree.nodes + releasedNode)
        val expected = released.bindable().codesOf(PermissionTier.TENANT)
        assertTrue(NEW_CODE in expected, "前提：这次发布的码确实进了目录")

        // ── 下一次"请求"：真实 TenantAccessService + 当次目录 ──
        val codes = resolveThroughRealService(tenantId, ADMIN_CODE, released)

        assertEquals(
            expected,
            codes,
            "迁移后的管理员必须＝当次目录的全部租户层码（含刚发布的 $NEW_CODE）：$codes",
        )
        assertTrue(adminSnapshot.all { it in codes }, "快照里的每一条都还在（引用态只增不减，MG-2）")
        assertTrue(
            NEW_CODE in codes && NEW_CODE !in adminSnapshot,
            "这条新码在迁移前是**到不了**这个管理员的（快照里没有它）——迁移之后它到了",
        )

        // ── 零数据作业（字面断言）──
        assertEquals(
            fingerprintAfterMigration,
            roleRowFingerprint(tenantId, adminId),
            "发布新码不得改动角色行（含 opt_version / opt_modified_at）",
        )
        assertEquals(
            resourceRowsAfterMigration,
            countRows("t_role_resource_$tenantId"),
            "发布新码不得往 t_role_resource 写任何一行（权限在解析期现算）",
        )

        // ── 来源标注：读侧看得到"随目录变化"（UC-Q-02 / RM4）──
        val authority = TenantContext.runWith(tenantId) {
            RoleAuthorityResolver.resolveOne(
                roleRepository.findById(adminId)!!,
                roleTemplates.findByCode(BuiltinRoleTemplates.TENANT_ADMIN),
                expected,
            )
        }
        assertEquals(RoleAuthoritySource.TEMPLATE_ALL_TENANT_CODES, authority.source)
        assertEquals(codes, authority.codes, "读模型与鉴权解析必须给出同一套码")

        // ── 链路的出口：真实 HTTP `GET /api/identity/me`（账号沿用上面那一个）──
        val response = getJson("/api/identity/me", accessToken = loginAccessToken(DEFAULT_PHONE), tenantId = tenantId)
        assertEquals(200, response.status, "带租户头的请求应当通过准入：${response.contentAsString}")
        assertEquals(
            tenantCodes,
            readList(response, "$.data.authorities").toSet(),
            "迁移后的存量管理员经真实 HTTP 出口拿到的 authorities＝当次目录的租户层码",
        )
    }

    /**
     * 空租户：正常返回空报告（不抛异常）。
     *
     * 这条守的是运维体验：runner 会对一批租户逐个跑，"这个租户没有任何内置角色"是**常态**，
     * 不该表现为失败。
     */
    @Test
    fun `没有角色的租户返回空报告`() {
        val tenantId = TestTenants.IDENTITY_B

        val report = migrateTenantRolesToTemplatesHandler.handle(MigrateTenantRolesToTemplatesCmd(tenantId))

        assertEquals(0, report.changedCount)
        assertTrue(report.migrated.isEmpty() && report.unchanged.isEmpty() && report.skipped.isEmpty())
        assertEquals(0, outboxCount(tenantId, IdentityEventTypes.ROLE_MIGRATED_TO_TEMPLATE))
    }

    // ── 辅助 ────────────────────────────────────────────────────────────────

    /** 当次目录里全部 `tier = TENANT` 的权限码（与解析路径、迁移判定取同一份内存目录）。 */
    private fun tenantCodes(): Set<String> = resourceTree.bindable().codesOf(PermissionTier.TENANT)

    /** 模板在库里登记的显式码（从**真实模板行**取，而不是重算一份声明）。 */
    private fun templateCodesOf(templateCode: String): Set<String> {
        val template = assertNotNull(roleTemplates.findByCode(templateCode), "模板 $templateCode 必须已登记")
        val codeSet = assertIs<RoleTemplateCodeSet.Explicit>(template.codeSet, "教师模板是显式码集合形态")
        return codeSet.codes
    }

    /**
     * 造一个"存量快照式内置角色"：`builtin = true` ∧ `template_code IS NULL`（迁移前形态）。
     *
     * 走真实命令（见类 KDoc 的理由），返回角色 id。
     */
    private fun seedLegacyRole(
        tenantId: Long,
        code: String,
        localResourceCodes: Set<String>,
        builtin: Boolean = true,
        isAssignable: Boolean = true,
        customizable: Boolean = true,
    ): Long = TenantContext.runWith(tenantId) {
        defineRoleHandler.handle(
            DefineRoleCmd(
                name = "存量角色 $code",
                code = code,
                localResourceCodes = localResourceCodes,
                builtin = builtin,
                isAssignable = isAssignable,
                customizable = customizable,
            ),
        ).roleId
    }

    /**
     * 该角色**当前的有效权限码**——迁移前后各调一次，且用的是**同一个解析器**
     * （`RoleAuthorityResolver` 是生产鉴权链路上的那一个，不是用例里另写的判据）。
     */
    private fun effectiveCodes(tenantId: Long, roleId: Long, codes: Set<String> = tenantCodes()): Set<String> =
        TenantContext.runWith(tenantId) {
            val role = assertNotNull(roleRepository.findById(roleId), "角色 $roleId 必须存在")
            val template = role.templateCode?.let { roleTemplates.findByCode(it) }
            RoleAuthorityResolver.resolveOne(role, template, codes).codes
        }

    private fun roleOrigin(tenantId: Long, roleId: Long): RoleResourceOrigin =
        TenantContext.runWith(tenantId) { roleRepository.findById(roleId)!!.resourceOrigin }

    /** 角色行的"指纹"（含乐观锁列）：用来证明"零数据作业"。 */
    private fun roleRowFingerprint(tenantId: Long, roleId: Long): String =
        fingerprintsOf(tenantId, roleId)

    private fun fingerprintsOf(tenantId: Long, roleId: Long): String = singleRow(
        "SELECT CONCAT_WS('|', IFNULL(template_code, 'NULL'), customized + 0, customizable + 0, " +
            "status, opt_version, opt_modified_at) FROM t_role_$tenantId WHERE id = $roleId",
    )

    /** 角色的"语义形态"（五列 + 本地码，**不含**乐观锁列）：回滚前后的逐字比较用它。 */
    private fun roleShape(tenantId: Long, roleId: Long): String {
        val columns = singleRow(
            "SELECT CONCAT_WS('|', IFNULL(template_code, 'NULL'), customized + 0, customizable + 0, " +
                "status, builtin + 0) FROM t_role_$tenantId WHERE id = $roleId",
        )
        return "$columns|${roleLocalCodes(tenantId, roleId)}"
    }

    private fun roleLocalCodes(tenantId: Long, roleId: Long): List<String> = MySqlTestSupport.queryStrings(
        dataSource,
        "SELECT resource_code FROM t_role_resource_$tenantId WHERE role_id = $roleId ORDER BY resource_code",
    )

    private fun singleRow(sql: String): String = MySqlTestSupport.queryStrings(dataSource, sql).single()

    /**
     * 走**真实的** [TenantAccessService]（仅替换资源树入参），与 `RoleTemplateAdoptionA1IT` 同一手法：
     * 直接调解析器测不到"接线"，而接线正是本片要证明的东西。
     */
    private fun resolveThroughRealService(tenantId: Long, roleCode: String, tree: ResourceTree): Set<String> {
        val accountId = accountWith(tenantId, roleCode)
        val service = TenantAccessService(
            staffDirectory = staffDirectory,
            tenantView = tenantView,
            roles = roleRepository,
            templates = roleTemplates,
            resourceTree = tree,
            platformAccess = platformAccess,
        )
        assertEquals(
            realTenantAccessService.javaClass,
            service.javaClass,
            "两者必须是同一个实现（防止将来有人给 bean 换实现而用例还在测旧的）",
        )
        return service.authorize(accountId, tenantId).authorities
    }

    private val accountCache = mutableMapOf<String, Long>()

    /** 造一个"在本租户持有该角色"的账号（员工关系是替身，其余全真实）；同一测试内复用。 */
    private fun accountWith(tenantId: Long, roleCode: String): Long = accountCache.getOrPut("$tenantId/$roleCode") {
        val accountId = register(DEFAULT_PHONE)
        staffDirectory.employ(
            accountId = accountId,
            tenantId = tenantId,
            employeeId = numberedId(tenantId, EMPLOYEE_SEQUENCE),
            roleCodes = setOf(roleCode),
        )
        accountId
    }

    private companion object {

        /** "发布新增"的那条权限码（与 ADR-0008 记录的真实事故同形）。 */
        const val NEW_CODE = "org:node:config-read"

        /** 教师模板里**没有**的一条租户层码：用来构造"本地码超出模板"的形态。 */
        const val EXTRA_CODE = "identity:account:read"

        /** 内置租户管理员的 code（与 `TenantAdminRoleProvisioner.TENANT_ADMIN_CODE` 同值）。 */
        const val ADMIN_CODE = "tenant-admin"

        /**
         * "发布的一条带权限码的菜单"：节点形态完全合法，只是**只存在于这一次解析用的树里**
         * （目录是启动期构造、进程内不可变的，用例无法往真实 bean 里塞一条新码）。
         */
        val releasedNode = ResourceNode(
            code = "identity.org-config",
            type = ResourceType.MENU,
            parentCode = "identity",
            name = "组织配置",
            route = "/identity/org-config",
            component = "identity/OrgConfig",
            sort = 90,
            permissionCode = NEW_CODE,
            tier = PermissionTier.TENANT,
        )

        /** 员工序号（租户内换一个序号，避免与其它用例的编号互相干扰）。 */
        const val EMPLOYEE_SEQUENCE = 9
    }
}
