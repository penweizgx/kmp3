package com.kmpc.identityaccess.application.role

import com.kmpc.identityaccess.domain.role.RoleTemplate

import com.kmpc.contracts.vo.PermissionTier
import com.kmpc.identityaccess.application.port.RoleRepository
import com.kmpc.identityaccess.application.port.RoleTemplateRepository
import com.kmpc.identityaccess.application.port.TransactionRunner
import com.kmpc.identityaccess.domain.role.ResourceTree
import com.kmpc.identityaccess.domain.role.RoleMigratedToTemplateEvt
import com.kmpc.identityaccess.domain.role.RoleMigrationDecision
import com.kmpc.identityaccess.domain.role.RoleMigrationSkipReason
import com.kmpc.identityaccess.domain.role.RoleResourceOrigin
import com.kmpc.identityaccess.domain.role.RoleTemplateStatus
import com.kmpc.platform.domain.DomainEvent
import com.kmpc.platform.domain.requireInvariant
import com.kmpc.platform.outbox.OutboxRecorder
import com.kmpc.platform.persistence.tenant.TenantContext
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Instant

/*
 * ── MC1 存量角色迁移到模板引用（S3，2026-10-04）──────────────────────────────────
 *
 * 这一片把 ADR-0008 的病根**收尾**：S2 让"新开通/新采用"的角色走进引用态，
 * 但**存量**角色（`builtin = true ∧ template_code IS NULL` 的快照式内置角色）
 * 仍然按本地码解析——目录里新增的权限码到不了它们。MC1 就是那条"接上线"的动作。
 *
 * 三条纪律（都是本片的验收核心）：
 * 1. **不减少任何权限**：本地码 ⊆ 模板码 ⇒ 引用态（权限只增不减）；⊄ ⇒ 定制态（权限逐字不变）。
 *    双次解析的断言见 `RoleTemplateMigrationMC1IT`；
 * 2. **幂等**：候选筛选的第一条就是 `template_code IS NULL` ⇒ 第二次跑"已迁移 0 / 无需改动 N"，
 *    且不会产生第二条 TE6；
 * 3. **可回滚**：本地码**从未被删**（引用态下只是不参与解析）⇒ 回滚＝把 `template_code`
 *    置回 NULL、`customized` 置回 0（`docs/RUNBOOK.md` 有 SQL）。
 */

/**
 * 存量角色迁移命令（MC1 / UC-M-01）。
 *
 * ## 为什么它带 `tenantId`（与租户侧命令的口径不同）
 *
 * 租户侧命令（TC1~TC5）一律**不接收** `tenantId`，而是要求调用方已建立租户上下文——
 * 把"写进哪个租户"变成上下文的事实，而不是一个可以传错的参数（理由见 `DefineRoleHandler`）。
 * MC1 是**运维/总控命令**：它的调用者（启动期 runner、总控端点）手里没有租户上下文
 * （它要跨租户逐个执行），因此必须显式传 `tenantId`，并由处理器用
 * [TenantContext.runWith] **自己建立**那个上下文。
 *
 * 这与 PC5（总控兜底"恢复为模板默认"）的口径一致：**总控侧必须显式带 `tenantId`**，
 * 不允许"没有上下文就当平台表读"。单租户单次（不提供"全库一把梭"的入参）是刻意的：
 * 一个租户一次事务，避免长事务跨多张分表（MC1 性能约束）。
 */
data class MigrateTenantRolesToTemplatesCmd(
    /** 目标租户（**逐租户执行**；处理器据此建立租户上下文）。 */
    val tenantId: Long,
    /**
     * 只报告将要发生的判定（引用态 X / 定制态 Y / 跳过 Z + 每个角色的理由），
     * **不写库、不发事件**。
     *
     * 默认 `false` 是刻意的：它是**命令**而不是查询，默认值必须表达"这是一次真正的迁移"；
     * "先看看"是调用方显式选择的安全动作（配置驱动的 runner 默认 `dry-run=true`，
     * 那里是相反的默认值，理由见 `IdentityProperties.RoleTemplateMigration`）。
     */
    val dryRun: Boolean = false,
)

/**
 * 一条**已迁移**（`dryRun` 时＝"将迁移"）的角色记录。
 *
 * @param keptLocalCodes 保留在行里的本地码（＝迁移前的那一份，逐字不变）
 */
data class RoleMigrationRecord(
    val roleId: Long,
    val code: String,
    val name: String,
    val templateCode: String,
    val resultingOrigin: RoleResourceOrigin,
    val keptLocalCodes: Set<String>,
)

/** 一条**未迁移**的角色记录（[reason] 是分类，[detail] 是给人看的一句理由）。 */
data class SkippedRoleRecord(
    val roleId: Long,
    val code: String,
    val reason: RoleMigrationSkipReason,
    val detail: String,
)

/**
 * 单个租户的迁移报告（`./gradlew`/runner/端点三种调用方共用同一份事实）。
 *
 * 三个列表刻意分开，因为它们回答三个不同的问题：
 * - [migrated]：本次改了什么（幂等重跑时为空 ⇒ "已迁移 0"）；
 * - [unchanged]：**已经是带模板引用的状态**的角色数（幂等重跑的证据 ⇒ "无需改动 N"）；
 * - [skipped]：按规则不该动的角色（含非内置、找不到模板、不可定制且本地码超出模板）。
 */
data class TenantRoleMigrationReport(
    val tenantId: Long,
    val dryRun: Boolean,
    val migrated: List<RoleMigrationRecord>,
    val unchanged: List<SkippedRoleRecord>,
    val skipped: List<SkippedRoleRecord>,
) {

    /** 本次迁成**引用态**的角色数（这部分角色的权限会**跟上目录**）。 */
    val referencedCount: Int get() = migrated.count { it.resultingOrigin == RoleResourceOrigin.TEMPLATE_REF }

    /** 本次迁成**定制态**的角色数（这部分角色的权限**逐字不变**）。 */
    val customizedCount: Int get() = migrated.count { it.resultingOrigin == RoleResourceOrigin.TEMPLATE_CUSTOMIZED }

    /** 本次实际改动（或将要改动）的角色数。 */
    val changedCount: Int get() = migrated.size

    /** 按理由分组的跳过数（日志与报告的行内摘要用）。 */
    fun skippedCountOf(reason: RoleMigrationSkipReason): Int = skipped.count { it.reason == reason }
}

/**
 * 命令处理器 MC1：把租户存量内置角色迁移到模板引用（整租户单事务，dry-run 走只读路径）。
 * 判定复用 `Role.migrateToTemplate` 与 `RoleTemplate.currentCodes`，TE6 事件由本处理器记录。
 * 详见 `docs/backend/design-notes/identity-access.md`。
 */
class MigrateTenantRolesToTemplatesHandler(
    private val roles: RoleRepository,
    private val templates: RoleTemplateRepository,
    private val outbox: OutboxRecorder,
    private val transactions: TransactionRunner,
    private val resourceTree: ResourceTree,
    private val clock: Clock = Clock.systemUTC(),
) {

    private val log = LoggerFactory.getLogger(javaClass)

    fun handle(command: MigrateTenantRolesToTemplatesCmd): TenantRoleMigrationReport {
        requireInvariant(command.tenantId > 0, "租户 id 必须是正数编号")

        // 运维命令：显式建立租户上下文（`t_role` 是租户分表，缺上下文会快速失败）。
        // runWith 的语义是"在块内以该租户为当前租户"，因此这里**不会**污染调用方已有的上下文。
        val templatesByRole = templates.findAll().associateBy { it.roleCode }
        return TenantContext.runWith(command.tenantId) {
            if (command.dryRun) {
                plan(command.tenantId, templatesByRole)
            } else {
                transactions.inTransaction { migrate(command.tenantId, templatesByRole) }
            }
        }
    }

    /** dry-run：只判定、只报告（不写库、不发事件、不开事务）。 */
    private fun plan(tenantId: Long, templatesByRole: Map<String, RoleTemplate>): TenantRoleMigrationReport {
        val report = decide(tenantId, templatesByRole)
        logReport(report)
        return report
    }

    /** 真跑：判定 → 落定 → 保存 → 发 TE6。 */
    private fun migrate(tenantId: Long, templatesByRole: Map<String, RoleTemplate>): TenantRoleMigrationReport {
        val tenantPermissionCodes = tenantPermissionCodes()
        val report = decide(tenantId, templatesByRole, tenantPermissionCodes, apply = true)
        logReport(report)
        return report
    }

    /**
     * 判定（并可落定）一个租户的全部角色。
     *
     * [apply] 为 `false` 时**绝不触碰聚合状态**（dry-run 的"不写库"就落在这一处）。
     */
    private fun decide(
        tenantId: Long,
        templatesByRole: Map<String, RoleTemplate>,
        tenantPermissionCodes: Set<String> = tenantPermissionCodes(),
        apply: Boolean = false,
    ): TenantRoleMigrationReport {
        val migrated = mutableListOf<RoleMigrationRecord>()
        val unchanged = mutableListOf<SkippedRoleRecord>()
        val skipped = mutableListOf<SkippedRoleRecord>()
        val events = mutableListOf<DomainEvent>()
        val migratedAt = Instant.now(clock)

        roles.findAll().forEach { role ->
            // ① 已经是带模板引用的状态 ⇒ 不是候选（幂等的第一道闸：第二次跑全落这里）
            val existingTemplateCode = role.templateCode
            if (existingTemplateCode != null) {
                unchanged += SkippedRoleRecord(
                    roleId = role.id,
                    code = role.code,
                    reason = RoleMigrationSkipReason.ALREADY_MIGRATED,
                    detail = "已带模板引用 template_code=$existingTemplateCode（customized=${role.customized}）",
                )
                return@forEach
            }

            // ② 非内置 ⇒ 跳过，不猜测（租户自建角色没有出厂定义可对）
            if (!role.builtin) {
                skipped += SkippedRoleRecord(
                    roleId = role.id,
                    code = role.code,
                    reason = RoleMigrationSkipReason.NOT_BUILTIN,
                    detail = "非内置角色（builtin = false）：MC1 只迁移存量内置角色",
                )
                return@forEach
            }

            // ③ roleCode → 模板（`p_role_template.role_code` 唯一索引）；找不到就跳过并告警
            val template = templatesByRole[role.code]
            if (template == null) {
                val detail = "按 roleCode=${role.code} 找不到对应模板：跳过（刻意不拿别的模板顶替——" +
                    "那会让这个角色突然拥有另一个模板的全部权限）"
                log.warn("租户 {} 的角色 {} 没有对应的角色模板：跳过（UC-M-01 异常流程）", tenantId, role.code)
                skipped += SkippedRoleRecord(role.id, role.code, RoleMigrationSkipReason.NO_MATCHING_TEMPLATE, detail)
                return@forEach
            }

            // ④ 判定（纯计算；dry-run 到此为止，**绝不触碰聚合状态**）→ 需要落定时才落定
            val decision = if (apply) {
                role.migrateToTemplate(template, tenantPermissionCodes)
            } else {
                role.migrationDecision(template, tenantPermissionCodes)
            }
            when (decision) {
                is RoleMigrationDecision.Migrate -> {
                    migrated += RoleMigrationRecord(
                        roleId = role.id,
                        code = role.code,
                        name = role.name,
                        templateCode = decision.templateCode,
                        resultingOrigin = decision.resultingOrigin,
                        keptLocalCodes = decision.keptLocalCodes,
                    )
                    if (apply) {
                        roles.save(role)
                        events += RoleMigratedToTemplateEvt(
                            aggregateId = role.id.toString(),
                            occurredAt = migratedAt,
                            tenantId = tenantId,
                            code = role.code,
                            templateCode = decision.templateCode,
                            resultingOrigin = decision.resultingOrigin,
                            // 证据字段：保留在行里的本地码（**不是**有效权限码集合，见事件 KDoc）
                            keptLocalCodes = decision.keptLocalCodes,
                            migratedAt = migratedAt,
                        )
                    }
                    if (template.status == RoleTemplateStatus.RETIRED) {
                        log.warn(
                            "租户 {} 的角色 {} 迁移到**已退役**的模板 {}：退役只关闭新的采用，" +
                                "既有引用继续按它解析（TM-5），因此迁移是安全的；若要换模板请用总控的恢复路径。",
                            tenantId,
                            role.code,
                            template.templateCode,
                        )
                    }
                }

                is RoleMigrationDecision.Skip -> {
                    log.warn(
                        "租户 {} 的角色 {} 不迁移（{}）：{}",
                        tenantId,
                        role.code,
                        decision.reason,
                        decision.detail,
                    )
                    skipped += SkippedRoleRecord(role.id, role.code, decision.reason, decision.detail)
                }
            }
        }

        // 事件与状态**同事务**提交（发件箱纪律：绝不允许"事务提交后才写事件"）
        if (events.isNotEmpty()) outbox.record(events)

        return TenantRoleMigrationReport(
            tenantId = tenantId,
            dryRun = !apply,
            migrated = migrated,
            unchanged = unchanged,
            skipped = skipped,
        )
    }

    /**
     * 当次目录里全部 `tier = TENANT` 的权限码（**内存目录，0 次 DB**）。
     *
     * 这是 `tpl.tenant-admin`（规则式全集形态）的"模板码"来源，与解析路径、读模型
     * 取的是**同一份内存 `ResourceTree`**。刻意不读 `p_resource`：那会（一）把一次内存读取
     * 变成一次数据库往返，（二）让迁移的判定建在可能与代码声明漂移的投影上。
     */
    private fun tenantPermissionCodes(): Set<String> =
        resourceTree.bindable().codesOf(PermissionTier.TENANT)

    /**
     * 每个租户一行结构化日志（可观测性要求：租户、引用态数、定制态数、跳过数）。
     *
     * 键值形式（`key=value`）而不是散文，便于按 `identity.role-migration` 抓取与告警。
     */
    private fun logReport(report: TenantRoleMigrationReport) {
        val prefix = if (report.dryRun) "[dry-run] " else ""
        log.info(
            "{}identity.role-migration tenantId={} dryRun={} templateRef={} customized={} unchanged={} " +
                "skipped={} (notBuiltin={} noTemplate={} notCustomizableExtraCodes={}) keptLocalCodesRoles={}",
            prefix,
            report.tenantId,
            report.dryRun,
            report.referencedCount,
            report.customizedCount,
            report.unchanged.size,
            report.skipped.size,
            report.skippedCountOf(RoleMigrationSkipReason.NOT_BUILTIN),
            report.skippedCountOf(RoleMigrationSkipReason.NO_MATCHING_TEMPLATE),
            report.skippedCountOf(RoleMigrationSkipReason.NOT_CUSTOMIZABLE_EXTRA_CODES),
            report.migrated.count { it.keptLocalCodes.isNotEmpty() },
        )
        if (report.changedCount == 0 && report.skipped.isEmpty()) {
            log.info(
                "{}租户 {} 无需迁移：{} 个角色全部已在模板引用态（幂等重跑的正常结果）",
                prefix,
                report.tenantId,
                report.unchanged.size,
            )
        }
    }
}
