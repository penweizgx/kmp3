package com.kmpc.identityaccess.domain.role

import com.kmpc.platform.domain.BaseAggregateRoot
import com.kmpc.platform.domain.requireInvariant
import java.time.Instant

/**
 * Role 聚合（角色目录，拥有"角色 → 权限码"这一段；三态判定收敛于 [resourceOrigin]）。
 * `builtin` 与 `customizable` 分离，不变量 R-INV-1~12 与三态/自锁守卫见设计说明。
 * 详见 `docs/backend/design-notes/identity-access.md` 与 `docs/backend/ddd-modeling-v4/identity/domain-aggregates.md`。
 */
class Role private constructor(
    id: Long,
    /** 归属租户；null 表示内置角色。 */
    val tenantId: Long?,
    /** 角色名称。 */
    initialName: String,
    /** 角色编码（租户内唯一）。 */
    initialCode: String,
    initialLocalResourceCodes: Set<String>,
    /** 内置角色不可退役、不可改 code（**不等于**"不可定制"，见类 KDoc）。 */
    val builtin: Boolean,
    /**
     * 是否允许**手工授予**（`/roles/grant` 能不能传这个 code）。
     *
     * 三类教师角色为 `false`：它们只能通过"加入班级"获得。若允许手工授予，就会出现
     * "有角色但没有任教段"的人，而权限解析取哪一边都说不清。
     */
    val isAssignable: Boolean,
    /**
     * 能否把权限码**存到租户本地**（引用态 → 定制态）；采用模板时从
     * `RoleTemplate.tenantCustomizable` 拷贝，**之后不由模板回改**（AD-4）。
     *
     * 构造期不可变是刻意的：没有"改这个开关"的命令，而它是安全属性——
     * 可变字段等于给了一条"先改成 true 再定制"的暗道。
     */
    val customizable: Boolean,
    initialTemplateCode: String?,
    initialCustomized: Boolean,
    initialStatus: RoleStatus,
    /** 创建时间。 */
    val createdAt: Instant,
) : BaseAggregateRoot(id) {

    /** 角色名称。 */
    var name: String = initialName
        private set

    /** 角色编码。 */
    var code: String = initialCode
        private set

    /**
     * **本地**权限码清单（原 `resourceCodes`，按蓝图 §3.1 改名；JPA 列名不变仍是
     * `t_role_resource.resource_code`）。
     *
     * ⚠️ **引用态下它不是事实来源**：引用态的有效权限码在解析时现取模板当前的码集合
     * （见 [RoleAuthorityResolver]）。MC1 迁移会把旧快照保留在行里**只作回滚依据**，
     * 那种行上的本字段既不参与解析、也不代表角色的能力——这正是"看库的人以为这个角色
     * 没有权限（或还有权限）"的坑，改名就是为了让读库的人第一眼看到"local"。
     */
    var localResourceCodes: Set<String> = initialLocalResourceCodes
        private set

    /**
     * 引用的角色模板标识（`tpl.*`）；null = 自建态。
     *
     * 采用那一刻落定；模板改名/退役都不回改它（退役模板仍按它继续解析，TM-5）。
     * 可变是为了 S3 的 MC1 迁移（把存量的 `builtin = true ∧ template_code IS NULL`
     * 的角色接上引用），S2 只有"采用即写上"一条写路径。
     */
    var templateCode: String? = initialTemplateCode
        private set

    /** 是否已**定制**（本地码成为有效码来源）；只有引用态可以变成 true。 */
    var customized: Boolean = initialCustomized
        private set

    /** 启停状态。 */
    var status: RoleStatus = initialStatus
        private set

    /**
     * 权限码的来源态（派生值，不是存储字段；判据只在这里写一次）。
     *
     * 顺序刻意如此：`templateCode = null`（自建态）先判，再判 `customized`——
     * 与解析分支（[RoleAuthorityResolver]）的顺序**逐条对应**，改一处必须同时改另一处
     * （两者共用同一份判据的后果见类 KDoc）。
     */
    val resourceOrigin: RoleResourceOrigin
        get() = when {
            templateCode == null -> RoleResourceOrigin.LOCAL
            customized -> RoleResourceOrigin.TEMPLATE_CUSTOMIZED
            else -> RoleResourceOrigin.TEMPLATE_REF
        }

    /** 是否处于**引用态**（模板引用且未定制）。 */
    val isTemplateReferenced: Boolean
        get() = templateCode != null && !customized

    override fun toString(): String =
        "Role(id=$id, tenantId=$tenantId, code=$code, builtin=$builtin, assignable=$isAssignable, " +
            "customizable=$customizable, origin=$resourceOrigin, status=$status)"

    /**
     * E11（TC3）：全量替换本地权限码；引用态调用时须显式传 `confirmDetachFromTemplate = true` 转定制态。
     * 守卫顺序固定：ACTIVE → customizable → TemplateGuard（缺失 fail-closed）→ 确认脱离 → 码校验 → retainedCodes → 有变化。
     * 详见 `docs/backend/design-notes/identity-access.md`。
     */
    fun changeResources(
        codes: Collection<String>,
        bindable: BindablePermissions,
        confirmDetachFromTemplate: Boolean = false,
        template: TemplateGuard = TemplateGuard.NotReferenced,
    ) {
        requireInvariant(status == RoleStatus.ACTIVE, "已退役的角色不可变更权限（先重启再改）")
        requireInvariant(
            customizable,
            "该角色不可定制（customizable = false）：它的权限来自模板声明，任何路径都不得把" +
                "权限码存到租户本地（教师角色属此类——允许定制等于每个老师都能把自己改成管理员）",
        )
        requireTemplateFactConsistency(template)

        if (isTemplateReferenced) {
            requireInvariant(
                confirmDetachFromTemplate,
                "该角色当前是「引用态」（跟随模板 ${templateCode}）：改本地码会让它转为定制态、" +
                    "不再跟随模板。请显式确认（confirmDetachFromTemplate = true）",
            )
        }

        val normalized = bindable.normalize(codes)

        // 自锁守卫（R-INV-10）：只对"内置且带模板引用"的角色生效。自建的内置角色
        // （存量未迁移的旧快照，MG-1）没有模板行，也就没有 retainedCodes 可守。
        if (builtin && templateCode != null) {
            val retained = (template as TemplateGuard.Known).retainedCodes
            val removed = retained - normalized
            requireInvariant(
                removed.isEmpty(),
                "不得移除模板声明的保留权限码：$removed。" +
                    "这些码是自锁守卫（例如 identity:role:manage）——移除后本租户没有任何角色" +
                    "能再把权限发出去，且这条路径不需要任何权限即可到达",
            )
        }

        // "有变化"（R-INV-9）：引用态转定制态**本身就是变化**（本地码从 ∅ 变为非空、
        // customized 由 false 变 true），因此只有在码集合不变**且**不涉及状态迁移时才拒绝。
        if (!isTemplateReferenced) {
            requireInvariant(normalized != localResourceCodes, "角色权限清单未发生变化")
        }

        localResourceCodes = normalized
        if (templateCode != null) customized = true

        register(
            RoleResourcesChangedEvt(
                aggregateId = id.toString(),
                tenantId = tenantId,
                code = code,
                localResourceCodes = normalized,
                customized = customized,
                resourceOrigin = resourceOrigin,
                templateCode = templateCode,
            ),
        )
    }

    /**
     * MC1：把未迁移的存量内置角色接上模板引用（与 [migrationDecision] 共用判据，保证 dry-run 一致）。
     * 保留旧本地码作回滚依据（R-INV-4 例外），不做目录过滤，TE6 事件由命令处理器发出。
     * 详见 `docs/backend/design-notes/identity-access.md`。
     */
    fun migrateToTemplate(
        template: RoleTemplate,
        tenantPermissionCodes: Set<String>,
    ): RoleMigrationDecision {
        val decision = migrationDecision(template, tenantPermissionCodes)
        if (decision is RoleMigrationDecision.Skip) return decision

        val migrate = decision as RoleMigrationDecision.Migrate
        templateCode = migrate.templateCode
        customized = migrate.resultingOrigin == RoleResourceOrigin.TEMPLATE_CUSTOMIZED
        return migrate
    }

    /**
     * MC1 的**纯**判定（不改状态、不发事件；dry-run 用它）。
     *
     * 三条前置守卫都在这里（`migrateToTemplate` 因此不必重复）：
     * 1. `builtin = true`——MC1 只迁移内置角色（它是"存量快照式出厂角色"的判据；MC1 校验规则①）；
     * 2. `templateCode = null`——已带模板引用的角色不是候选（幂等的第一道闸；
     *    调用方按这条筛选，**不要**靠异常做流程控制）；
     * 3. `template.roleCode == code`——模板与本角色必须是同一件事。
     *    `roleCode → 模板` 的映射来自 `p_role_template.role_code` 唯一索引，因此这条
     *    永远不会因数据而触发；它防的是**调用方传错模板**（把 `tpl.tenant-admin` 硬塞给
     *    教师角色）——那是一次静默的权限错配，必须响亮拒绝（UC-M-01 异常流程的"不猜测"）。
     */
    fun migrationDecision(
        template: RoleTemplate,
        tenantPermissionCodes: Set<String>,
    ): RoleMigrationDecision {
        requireInvariant(
            builtin,
            "MC1 只迁移内置角色（builtin = true）：$code 是租户自建/采用的非内置角色，跳过属正常",
        )
        requireInvariant(
            templateCode == null,
            "角色 $code 已带模板引用（template_code = $templateCode）：不是 MC1 的候选（幂等重跑不该走到这里）",
        )
        requireInvariant(
            template.roleCode == code,
            "模板 ${template.templateCode} 的 roleCode 是 ${template.roleCode}，与本角色 $code 不一致：" +
                "拒绝把不相关的模板硬塞给这个角色（那会让它突然拥有该模板的全部码）",
        )

        val templateCodes = template.currentCodes(tenantPermissionCodes)
        val covered = templateCodes.containsAll(localResourceCodes)
        return when {
            // ① 本地码 ⊆ 模板码 ⇒ 引用态：迁移后有效码＝模板码（只增不减）。
            //    存量管理员的本地快照通常正是"目录里已不存在的那几条新码"的缺口所在，
            //    迁进引用态就接上了 S2 的解析链路（目录新增码零数据作业到达它）。
            covered -> RoleMigrationDecision.Migrate(
                templateCode = template.templateCode,
                resultingOrigin = RoleResourceOrigin.TEMPLATE_REF,
                keptLocalCodes = localResourceCodes,
            )

            // ② 本地码 ⊄ 模板码且**可定制** ⇒ 定制态：有效码＝本地码，权限逐字不变。
            //    迁成引用态会静默撤掉"模板没有的那些码"（MG-2 的底线）。
            customizable -> RoleMigrationDecision.Migrate(
                templateCode = template.templateCode,
                resultingOrigin = RoleResourceOrigin.TEMPLATE_CUSTOMIZED,
                keptLocalCodes = localResourceCodes,
            )

            // ③ 本地码 ⊄ 模板码且**不可定制**（三类教师角色）⇒ 不迁移，见 reason 的 KDoc
            //    （迁定制态违反 R-INV-6；迁引用态＝静默撤权）。两条路都被堵死，只剩不动。
            else -> RoleMigrationDecision.Skip(
                reason = RoleMigrationSkipReason.NOT_CUSTOMIZABLE_EXTRA_CODES,
                detail = "本地码里有模板 ${template.templateCode} 没有的码：" +
                    "${(localResourceCodes - templateCodes).sorted()}，而该角色不可定制（customizable = false）" +
                    "⇒ 迁成定制态会违反 R-INV-6、迁成引用态会撤掉这些权限。角色保持自建态，权限不变。" +
                    "修法：先由总控把这些码补进模板（或确认它们本就该被移除），再重跑迁移",
            )
        }
    }

    /**
     * TE3（PC5）：撤销本地覆盖，**定制态 ⇒ 引用态**（本地码清空）。
     *
     * 与 MC1 迁移刻意不同：迁移保留旧码作回滚依据，而"恢复默认"是租户自己的显式动作，
     * 目标就是把覆盖**扔掉**——留着旧码会让"这个角色现在到底用哪些码"在读库时再次变成两个答案。
     *
     * @throws com.kmpc.platform.domain.InvariantViolationException 自建态（没有默认可回）、
     *   已是引用态（"未发生变化"，R-INV-9）、或角色已退役。
     */
    fun restoreToTemplate(restoredAt: Instant = Instant.now()) {
        requireInvariant(
            templateCode != null,
            "该角色不是来自总控模板（自建角色没有「默认」可回）：请直接修改它的权限码",
        )
        requireInvariant(
            customized,
            "该角色已是引用态（仍在跟随模板 $templateCode），未发生变化",
        )
        requireInvariant(status == RoleStatus.ACTIVE, "已退役的角色不可恢复为模板默认（先重启）")

        customized = false
        localResourceCodes = emptySet()

        register(
            RoleRestoredToTemplateEvt(
                aggregateId = id.toString(),
                occurredAt = restoredAt,
                tenantId = tenantId,
                code = code,
                templateCode = templateCode,
                restoredAt = restoredAt,
            ),
        )
    }

    /**
     * TE4（TC4）：退役（R-INV-8）。
     *
     * 三条守卫，缺一不可：[builtin]（内置角色从未退役过，RC-10）、`status = ACTIVE`
     * （重复退役不静默成功）、[activeGrants]（**生效授予数为 0** —— 退役一个仍被引用的角色
     * 会让"被授了角色却什么也做不了"静默发生，那是最难查的一类故障）。
     *
     * [activeGrants] 由调用方经 `StaffDirectoryPort.countActiveGrants(code)` 取得：
     * 授予事实在 staffing，聚合拿不到；传进来的**必须是真实查到的数字**，
     * 缺端口时用一个必然为 0 的假答案放行等于把守卫删掉。
     */
    fun retire(retiredAt: Instant, activeGrants: Long) {
        requireInvariant(!builtin, "内置角色不可退役（蓝图 R8：内置角色不可修改/退役）")
        requireInvariant(status == RoleStatus.ACTIVE, "该角色已退役，未发生变化")
        requireInvariant(
            activeGrants == 0L,
            "该角色仍有 $activeGrants 个生效授予，不能退役：先撤销这些授予（退役会让被授予人静默失去权限）",
        )

        status = RoleStatus.RETIRED

        register(
            RoleRetiredEvt(
                aggregateId = id.toString(),
                occurredAt = retiredAt,
                tenantId = tenantId,
                code = code,
                templateCode = templateCode,
                resourceOrigin = resourceOrigin,
                retiredAt = retiredAt,
            ),
        )
    }

    /**
     * TE5（TC5）：重启（**不恢复授予关系**）。
     *
     * 授予事实在 staffing，撤销的授予不会因为角色重启而回来——这一点必须写清：
     * 误退役的恢复路径是"重启角色 + 重新授予"，不是"重启角色就复原"。
     */
    fun revive() {
        requireInvariant(status == RoleStatus.RETIRED, "该角色未退役，未发生变化")

        status = RoleStatus.ACTIVE

        register(
            RoleRevivedEvt(
                aggregateId = id.toString(),
                tenantId = tenantId,
                code = code,
                templateCode = templateCode,
                resourceOrigin = resourceOrigin,
            ),
        )
    }

    /**
     * 模板事实与角色状态的**一致性**校验（R-INV-10 的 fail-closed 部分）。
     *
     * 两个方向都拒绝，因为它们都说明调用方传错了事实，而"传错的事实"正是守卫被绕过的形式：
     * 引用态拿到 `NotReferenced`（忘了查模板）会让自锁守卫整体失效；
     * 自建态拿到 `Known`/`Missing` 说明调用方把角色认错了。
     */
    private fun requireTemplateFactConsistency(template: TemplateGuard) {
        if (templateCode == null) {
            requireInvariant(
                template is TemplateGuard.NotReferenced,
                "角色是自建态（没有模板引用），但调用方给出了模板事实：$template",
            )
            return
        }
        requireInvariant(
            template !is TemplateGuard.NotReferenced,
            "角色引用了模板 $templateCode，但调用方未提供模板事实：拒绝定制（fail-closed）。" +
                "拿不到模板就不知道它的保留码，也就无法判定这次改动会不会把本租户锁在门外",
        )
        requireInvariant(
            template !is TemplateGuard.Missing,
            "角色引用的模板 $templateCode 不存在（模板行缺失）：拒绝定制（fail-closed）。" +
                "修法：确认 p_role_template 里该模板是否被误删，或把角色恢复为模板默认",
        )
    }

    /** TE1 的窄入口（避免与同名工厂混淆，理由同 `UserAccount`）。 */
    private fun appendDefined(event: RoleDefinedEvt) = register(event)

    companion object {

        /** 角色 code 的格式：字母开头，字母/数字/下划线/冒号/连字符，2~64 位。 */
        private val CODE_PATTERN = Regex("^[A-Za-z][A-Za-z0-9_:\\-]{1,63}$")

        /**
         * Factory（TC1）：**采用**总控模板，建一个**引用态**角色（本地码为空）。
         *
         * ## 为什么 `code`/`name`/`customizable`/`isAssignable` 从模板**拷贝**而不是入参
         *
         * 蓝图 AD-4 的口径就是"采用时拷贝为角色的字段"。把它们做成入参等于开出四个
         * "调用方可以给错值"的口子：`code` 传错 ⇒ 跨上下文引用（staffing 的员工角色集合）
         * 指向不存在的角色；`customizable` 传错 ⇒ 教师角色变得可定制（§4.4 的安全面）。
         * 因此这里只接收模板聚合本身，拷贝规则收敛到一处。
         * （蓝图 §3.4 把四个值写在签名上，是为了说明"采用时发生了什么"，
         * 不是为了要求调用方逐个传值——这是对签名的**收窄**，不改变任何语义。）
         *
         * ## `builtin` 也**派生**自模板（而不是入参）
         *
         * AD-6：租户不得自建 `builtin = true` 的角色——客户端能自造内置角色就等于自造
         * "不可退役的权限"（内置角色连管理员都删不掉）。把决定权放在模板的
         * [RoleTemplate.source] 上、由这里派生，调用方连"传错"的机会都没有：
         * `source = BUILTIN`（代码声明的出厂模板）⇒ 角色 `builtin = true`；
         * `source = MANUAL`（总控后台维护的模板）⇒ 租户采用出来的就是普通角色，可退役。
         *
         * @throws com.kmpc.platform.domain.InvariantViolationException 模板不可用
         *   （`tenantUsable = false` / 非租户层 / 已退役）：采用是**新引用**，
         *   而退役只保护既有引用（TM-5）——两者是不同的规则，因此分开拒绝。
         */
        fun adoptFromTemplate(
            roleId: Long,
            tenantId: Long,
            template: RoleTemplate,
            createdAt: Instant = Instant.now(),
        ): Role {
            requireInvariant(roleId > 0, "角色 id 不能为空")
            requireInvariant(tenantId > 0, "采用模板的角色必须属于某个租户")
            requireInvariant(
                template.tenantUsable,
                "该角色模板不面向租户（tenantUsable = false），租户不能采用：${template.templateCode}",
            )
            requireInvariant(
                template.status == RoleTemplateStatus.ACTIVE,
                "该角色模板已退役（status = RETIRED），租户不能再采用：${template.templateCode}。" +
                    "已引用它的租户不受影响（退役只关闭新的采用）",
            )

            val role = Role(
                id = roleId,
                tenantId = tenantId,
                initialName = template.name,
                initialCode = template.roleCode,
                // R-INV-4：引用态**必须**本地码为空——"引用态却带着码"会让
                // "有效码从哪来"出现两个答案（今天那个抄快照的病就是从这里长出来的）
                initialLocalResourceCodes = emptySet(),
                builtin = template.source == TemplateSource.BUILTIN,
                isAssignable = template.isAssignable,
                customizable = template.tenantCustomizable,
                // R-INV-7：采用时 code 就是模板的 roleCode（由上面一行保证），此后不校验
                initialTemplateCode = template.templateCode,
                initialCustomized = false,
                initialStatus = RoleStatus.ACTIVE,
                createdAt = createdAt,
            )
            role.appendDefined(
                RoleDefinedEvt(
                    aggregateId = roleId.toString(),
                    tenantId = tenantId,
                    name = role.name,
                    code = role.code,
                    builtin = role.builtin,
                    isAssignable = role.isAssignable,
                    customizable = role.customizable,
                    templateCode = role.templateCode,
                    resourceOrigin = role.resourceOrigin,
                    // 引用态：本地码为空集（事件里也是这样——**有效码不进事件**）
                    localResourceCodes = role.localResourceCodes,
                ),
            )
            return role
        }

        /**
         * Factory（TC2）：**自建**角色（三态里的 [RoleResourceOrigin.LOCAL]）。
         *
         * @param localResourceCodes 本地码清单（必须非空、在目录内、非平台层）
         * @param customizable 能否被定制。**默认 `true`** 是刻意的：自建角色本来就属于租户自己，
         *   它没有"模板声明"可跟随，因此"定制"这个概念对它不成立（改码就是改码）。
         *   只有内部预置路径会传 `false`（三类教师角色由模板建出，不走本工厂）。
         * @param builtin 同 [adoptFromTemplate]：只有内部预置路径传 `true`
         */
        fun define(
            roleId: Long,
            tenantId: Long?,
            name: String,
            code: String,
            localResourceCodes: Collection<String>,
            bindable: BindablePermissions,
            builtin: Boolean = false,
            isAssignable: Boolean = true,
            customizable: Boolean = true,
            createdAt: Instant = Instant.now(),
        ): Role {
            requireInvariant(roleId > 0, "角色 id 不能为空")
            requireInvariant(name.isNotBlank(), "角色名称不能为空")
            requireInvariant(CODE_PATTERN.matches(code), "角色 code 格式不正确：$code")
            val normalized = bindable.normalize(localResourceCodes)

            val role = Role(
                id = roleId,
                tenantId = tenantId,
                initialName = name.trim(),
                initialCode = code,
                initialLocalResourceCodes = normalized,
                builtin = builtin,
                isAssignable = isAssignable,
                customizable = customizable,
                // 自建：没有模板引用（三态的第三条）
                initialTemplateCode = null,
                initialCustomized = false,
                initialStatus = RoleStatus.ACTIVE,
                createdAt = createdAt,
            )
            role.appendDefined(
                RoleDefinedEvt(
                    aggregateId = roleId.toString(),
                    tenantId = tenantId,
                    name = role.name,
                    code = code,
                    builtin = role.builtin,
                    isAssignable = isAssignable,
                    customizable = customizable,
                    templateCode = null,
                    resourceOrigin = RoleResourceOrigin.LOCAL,
                    localResourceCodes = normalized,
                ),
            )
            return role
        }

        /**
         * 从持久化状态重建聚合（仓储适配器专用）；不记录事件（理由同 `UserAccount.rehydrate`）。
         *
         * **刻意不校验 R-INV-4**（引用态而本地码非空）：MC1 迁移的行正是这个形态
         * （本地码保留作回滚依据），校验它会让迁移后的角色**读不出来**——那是把
         * "迁移的可回滚性"换成一次启动期崩溃。写路径（[adoptFromTemplate]/[restoreToTemplate]）
         * 仍然保证引用态本地码为空，两者不冲突：一个是"历史行长什么样"，一个是"新行必须如何写"。
         */
        fun rehydrate(
            roleId: Long,
            tenantId: Long?,
            name: String,
            code: String,
            localResourceCodes: Set<String>,
            builtin: Boolean,
            isAssignable: Boolean,
            customizable: Boolean,
            templateCode: String?,
            customized: Boolean,
            status: RoleStatus,
            createdAt: Instant,
            version: Long = 0L,
        ): Role {
            val role = Role(
                id = roleId,
                tenantId = tenantId,
                initialName = name,
                initialCode = code,
                initialLocalResourceCodes = localResourceCodes,
                builtin = builtin,
                isAssignable = isAssignable,
                customizable = customizable,
                initialTemplateCode = templateCode,
                initialCustomized = customized,
                initialStatus = status,
                createdAt = createdAt,
            )
            if (version > 0L) role.markPersisted(version)
            return role
        }
    }
}

/**
 * 模板侧事实（[Role.changeResources] 的自锁守卫输入）。
 *
 * ## 为什么是密封类型而不是 `Set<String>`（对蓝图签名的收窄）
 *
 * 蓝图 §3.4 写的是 `changeResources(codes, bindable, confirmDetachFromTemplate, retainedCodes)`，
 * 而 R-INV-10 同时要求"**模板缺失 ⇒ 拒绝定制**（fail-closed）"。这两个要求在
 * `retainedCodes: Set<String>` 上**无法同时成立**：一个空的 `Set` 既可能是
 * "模板没有保留码"，也可能是"调用方根本没查到模板"，而后者必须拒绝、前者必须放行。
 *
 * 这与 [RoleTemplateCodeSet] 的取舍同源（空集合不能兼表两种相反语义），因此这里同样用类型把
 * "拿不到模板"与"模板没有保留码"分开——**三种情况由类型穷尽**，漏一个分支就编译失败。
 */
sealed interface TemplateGuard {

    /**
     * 模板行已加载：`retainedCodes` 是它声明的**不可移除**码（RC-9；`tpl.tenant-admin` 为
     * `{identity:role:manage}`）。
     *
     * 空集合在这里的含义是明确的："这个模板确实没有保留码"（三个教师模板就是如此）。
     */
    data class Known(val retainedCodes: Set<String>) : TemplateGuard

    /**
     * 模板行**缺失**：引用态/定制态角色拿到它 ⇒ **拒绝定制**（fail-closed）。
     *
     * 为什么不是"按空集合放行"：拿不到模板就不知道它的保留码，也就无法判定这次改动
     * 会不会把本租户锁在门外（例如把 `identity:role:manage` 从租户管理员手里拿掉）。
     * "信息不足时拒绝"与解析路径的 fail-closed（引用态模板缺失 ⇒ 空集 + WARN）同向。
     */
    data object Missing : TemplateGuard

    /** 角色没有模板引用（自建态）：没有模板侧输入可用，自锁守卫也不适用。 */
    data object NotReferenced : TemplateGuard
}
