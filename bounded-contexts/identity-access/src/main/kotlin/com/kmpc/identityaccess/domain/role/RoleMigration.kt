package com.kmpc.identityaccess.domain.role

/**
 * MC1 存量角色迁移的域内判定与报告词汇（状态落定在 [Role.migrateToTemplate]）。
 * 规则：本地码 ⊆ 模板码 → `TEMPLATE_REF`（只增不减），否则 → `TEMPLATE_CUSTOMIZED`（逐字不变）。
 * 详见 `docs/backend/design-notes/identity-access.md`。
 */

/**
 * 单个存量角色的迁移判定（**纯计算**，不改状态、不发事件）。
 *
 * dry-run 拿到的是"将要发生什么"，真跑拿到的是"已经发生了什么"——两者的取值域完全相同，
 * 因此 dry-run 的报告与真跑的报告可以逐字对比（这是"先看会怎么迁，再真迁"的前提）。
 */
sealed interface RoleMigrationDecision {

    /**
     * 判定为可迁移（真跑时已落定）。
     *
     * @param templateCode 接上的模板标识
     * @param resultingOrigin 迁移后的来源态：`TEMPLATE_REF`（本地码 `⊆` 模板码）或
     *   `TEMPLATE_CUSTOMIZED`（本地码 `⊄` 模板码）。**不可能是 `LOCAL`**
     *   （迁移的结果一定是带模板引用的）
     * @param keptLocalCodes **保留在行里的本地码**（＝迁移前的本地码，逐字不变）。
     *   引用态下它不参与解析，只作回滚依据；它同时是 TE6 的证据字段
     *   （"迁移是否丢过权限"可事后核对）
     */
    data class Migrate(
        val templateCode: String,
        val resultingOrigin: RoleResourceOrigin,
        val keptLocalCodes: Set<String>,
    ) : RoleMigrationDecision

    /** 判定为不迁移；[reason] 是报告与日志里的分类，[detail] 是给人看的一句理由。 */
    data class Skip(val reason: RoleMigrationSkipReason, val detail: String) : RoleMigrationDecision
}

/**
 * "不迁移"的原因分类（报告与日志的词汇；**每种原因都对应一个具体的处置动作**）。
 *
 * 前三个由命令处理器判定（它们需要"本租户全部角色"或模板表的视野），
 * [NOT_CUSTOMIZABLE_EXTRA_CODES] 由聚合判定（只有聚合知道 `customizable` 与本地码）。
 */
enum class RoleMigrationSkipReason {

    /**
     * 已经是带模板引用的状态（引用态或定制态）：不是本命令的候选（幂等重跑的常态）。
     *
     * 这个分类同时是**幂等的证据**：第二次执行时全部候选都落在这里 ⇒ 报告"已迁移 0 / 无需改动 N"。
     */
    ALREADY_MIGRATED,

    /**
     * 非内置角色（`builtin = false`）：**跳过，不猜测**（MC1 校验规则①）。
     *
     * 租户自建的角色与"采用总控模板"建出的角色都不该被运维命令改来源态——
     * 前者本来就没有出厂定义可对，后者早就是引用态（落 [ALREADY_MIGRATED]）。
     */
    NOT_BUILTIN,

    /**
     * 按 `roleCode` 找不到对应模板：**跳过并告警**（UC-M-01 异常流程）。
     *
     * 刻意**不**拿 `tpl.tenant-admin` 去顶：把管理员模板硬塞给一个不相关的角色
     * 是一次静默的权限错配（角色会突然拥有全部租户层码），比"没迁移"危险得多。
     */
    NO_MATCHING_TEMPLATE,

    /**
     * **不可定制**（`customizable = false`，即三类教师角色）**且本地码超出模板码**。
     *
     * ## 为什么这一条必须是"跳过"而不是"迁成定制态"（对文档 MC1 分支的收窄，刻意）
     *
     * MC1 的分支规则是"本地码 `⊄` 模板码 ⇒ 定制态"，它没有区分 `customizable`。
     * 但 S2 已定的不变量 R-INV-6 是硬的：**`customizable = false` ⇒ 任何路径都不得把
     * `customized` 置为 `true`**（它是构造期不可变字段，唯一写入口 `changeResources`
     * 先要求 `customizable`）。迁移若在这里置 `true`，就等于给该不变量开一条后门，
     * 而"教师角色永不可定制"是需求 §4.4 的安全面（允许定制等于每个老师都能把自己改成管理员）。
     *
     * 另一条路（迁成**引用态**）更不可接受：本地码 ⊄ 模板码时，引用态的有效码＝模板码
     * ⇒ **静默撤权**，直接违反本片的底线（MG-2 / 需求 A5）。
     *
     * 因此只剩"不动"：角色留在自建态，**权限逐字不变**，报告与日志点名它并给出修法
     * （先由总控把缺的码补进模板，或人工确认后单独处理）。这条收窄不减少任何权限，
     * 也不会让谁"看起来迁移了其实没有"——它出现在报告的"跳过"里，理由是具体的。
     */
    NOT_CUSTOMIZABLE_EXTRA_CODES,
}
