package com.kmpc.orgstructure.domain.orgnode

import com.kmpc.contracts.vo.OrgNodeType
import com.kmpc.contracts.vo.SchoolStage
import com.kmpc.orgstructure.domain.event.CampusConfigRevisedEvt
import com.kmpc.orgstructure.domain.event.CampusOpenedEvt
import com.kmpc.orgstructure.domain.event.CampusStageRevisedEvt
import com.kmpc.orgstructure.domain.event.DepartmentCreatedEvt
import com.kmpc.orgstructure.domain.event.OrgNodeRenamedEvt
import com.kmpc.platform.domain.BaseAggregateRoot
import com.kmpc.platform.domain.InvariantViolationException
import com.kmpc.platform.domain.requireInvariant
import java.time.Instant

/**
 * 组织节点聚合（单表 `t_org_node`）：两层结构，HQ 与 CAMPUS 为顶层单位，DEPARTMENT 挂其下。
 * 聚合内守卫层级、编号一致性与校区专属学段（`stage`）；`tenantId` 由分表上下文承载不入聚合状态。
 * 详见 `docs/backend/design-notes/org-structure.md#orgnodekt`。
 */
class OrgNode private constructor(
    nodeId: Long,
    val type: OrgNodeType,
    val parentId: Long?,
    name: String,
    /** 地址（蓝图记为 `addressJSON?`）；本阶段以文本保存，Phase 4.1 与 RM1 投影一起定稿。 */
    address: String? = null,
    /** 校区学段；**只有 `CAMPUS` 有值**（构造入口见 [create] / [restore]）。 */
    stage: SchoolStage? = null,
    /** 校区扩展配置；`stage` 作为保留键不进入本映射。 */
    config: Map<String, CampusConfigValue> = emptyMap(),
) : BaseAggregateRoot(nodeId) {

    var name: String = name
        private set

    var address: String? = address
        private set

    /**
     * 校区学段；`HQ`/`DEPARTMENT` 恒为 `null`，存量校区可能为 `null`（建列前的历史行）。
     *
     * **对外原样下发 `null`，不用哨兵值填充**（README §5.4/C14 同一口径）：
     * 存量校区的学段确实"未设置"，把它伪装成某个学段会让班级表单拿到一个错的年级域。
     */
    var stage: SchoolStage? = stage
        private set

    /** 除 `stage` 外的校区扩展配置；未设置的键缺席。 */
    var config: Map<String, CampusConfigValue> = config
        private set

    /** 节点 id（聚合标识）。 */
    val nodeId: Long get() = id

    /** 是否是顶层单位（总部或校区）——只有顶层单位能当父节点（部门本阶段不可再分层）。 */
    val isTopLevelUnit: Boolean get() = type == OrgNodeType.HQ || type == OrgNodeType.CAMPUS

    /**
     * 改节点信息（名称 + 地址），对应 E3 `OrgNodeRenamedEvt`。
     *
     * 两个字段都是"目标值"（非 diff 语义）：调用方提交它想看到的结果，聚合负责守卫与记事件。
     * 地址可以清空（传 null），名称不可为空。
     * **无实际变化时不记事件**——E3 会触发下游 `fullPath` 子链重算，空变更不该产生那条成本。
     */
    fun rename(newName: String, newAddress: String?, tenantId: Long, changedAt: Instant) {
        requireInvariant(newName.isNotBlank(), "组织节点名称不能为空")
        if (newName == name && newAddress == address) return

        name = newName
        address = newAddress
        register(
            OrgNodeRenamedEvt(
                nodeId = nodeId,
                tenantId = tenantId,
                type = type,
                parentId = parentId,
                name = name,
                address = address,
                changedAt = changedAt,
            ),
        )
    }

    /** 只改名称的便捷入口（地址保持原值）；事件与 [rename] 是同一个。 */
    fun rename(newName: String, tenantId: Long, changedAt: Instant): Unit =
        rename(newName, address, tenantId, changedAt)

    /**
     * 改校区学段（OC4 `ReviseCampusStageCmd`，端点 T13），事件 `CampusStageRevisedEvt`。
     *
     * **聚合只守卫"这个节点是不是校区"**；"该校区是否已有班级"（学段冻结，README §4.1/A3）
     * 要查班级表，由命令处理器在调用本方法前判定——聚合不查库，这是本上下文一贯的分工
     * （同"父节点必须存在"）。
     *
     * 无实际变化（新学段 = 旧学段）时**不记事件**：与 [rename] 同一理由，
     * 下游按本事件重解释年级域，空变更不该产生那份成本。
     *
     * @param reason 变更原因；学段变更会重解释年级域，因此随事件留痕（可为空——是否必填是**契约**问题，
     *   端点 DTO 与 `docs/ddd-modeling-v4/clazz/api.md` §3.6.1 在此不一致，已登记在交付报告里）
     */
    fun reviseStage(newStage: SchoolStage, reason: String?, tenantId: Long, changedAt: Instant) {
        requireInvariant(
            type == OrgNodeType.CAMPUS,
            "只有校区（CAMPUS）有学段，节点「$nodeId」的类型是「$type」：学段决定该校区班级的年级域，" +
                "总部与部门没有年级域可解释",
        )
        val previousStage = stage
        if (previousStage == newStage) return

        stage = newStage
        register(
            CampusStageRevisedEvt(
                nodeId = nodeId,
                tenantId = tenantId,
                previousStage = previousStage,
                newStage = newStage,
                reason = reason,
                revisedAt = changedAt,
            ),
        )
    }

    /**
     * 偏量修改校区扩展配置（T16）。
     *
     * 出现的键被设置，值为 null 表示清空，未出现的键保持原值。所有校验先于任何状态修改完成；
     * 没有实际变化时不修改状态、不注册事件。`stage` 是保留键，必须走 [reviseStage]。
     */
    fun reviseConfig(
        values: Map<String, CampusConfigValue?>,
        reason: String?,
        tenantId: Long,
        revisedAt: Instant,
    ) {
        requireInvariant(
            type == OrgNodeType.CAMPUS,
            "只有校区（CAMPUS）有扩展配置，节点「$nodeId」的类型是「$type」",
        )

        values.forEach { (key, value) -> CampusConfigRegistry.validate(key, value) }

        val changed = values.filter { (key, value) -> config[key] != value }
        if (changed.isEmpty()) return

        var next = config
        changed.forEach { (key, value) ->
            next = if (value == null) next - key else next + (key to value)
        }
        config = next
        register(
            CampusConfigRevisedEvt(
                nodeId = nodeId,
                tenantId = tenantId,
                changed = changed,
                reason = reason,
                revisedAt = revisedAt,
            ),
        )
    }

    companion object {

        /**
         * 建节点（C1 `OpenCampusCmd` / `CreateDepartmentCmd`，以及入驻流程建总部）。
         *
         * [parentType] 是**已加载的父节点类型**（顶层单位为 null）。据此把"父必须存在"
         * 这条不变量拆成两层：**存在性**在命令处理器（要查库），**层级合法性**在聚合（纯规则，可单测）。
         *
         * @param nodeId 应用侧按 [OrgNodeNumbering] 生成的编号（不是雪花 id：编号里编码了租户与层级）
         * @param parentId 父节点 id；HQ/CAMPUS 必须为 null，DEPARTMENT 必须为上级**单位** id
         * @param parentType 父节点类型；`parentId` 非 null 时必须给出
         * @param stage 校区学段（原始提交值）；**`type = CAMPUS` 时必填且必须能解析**
         *   （缺失/非法 ⇒ [CampusStageRequiredException]），HQ/DEPARTMENT 必须传 null。
         *   取原始字符串而不是已解析的枚举，是为了让"解析"这一步也落在聚合内：
         *   否则约定会退化成"调用方记得先 `SchoolStage.of`"，任何新增写入口都能绕过它。
         */
        fun create(
            nodeId: Long,
            type: OrgNodeType,
            parentId: Long?,
            parentType: OrgNodeType?,
            name: String,
            address: String?,
            tenantId: Long,
            createdAt: Instant,
            stage: String? = null,
        ): OrgNode {
            requireInvariant(nodeId > 0, "组织节点 id 不能为空")
            requireInvariant(name.isNotBlank(), "组织节点名称不能为空")
            requireInvariant(tenantId > 0, "租户 id 不能为空")
            validateHierarchy(type, parentId, parentType)
            validateNumbering(type, nodeId, parentId, tenantId)
            validateStage(type, stage)
            val parsedStage = stage?.let { SchoolStage.of(it) }

            val node = OrgNode(nodeId, type, parentId, name, address, parsedStage, emptyMap())
            when (type) {
                OrgNodeType.CAMPUS -> node.register(
                    CampusOpenedEvt(
                        nodeId = nodeId,
                        tenantId = tenantId,
                        name = name,
                        address = address,
                        stage = parsedStage,
                        openedAt = createdAt,
                    ),
                )

                OrgNodeType.DEPARTMENT -> node.register(
                    DepartmentCreatedEvt(
                        nodeId = nodeId,
                        tenantId = tenantId,
                        parentId = requireNotNull(parentId),
                        name = name,
                        address = address,
                        createdAt = createdAt,
                    ),
                )

                // 总部：蓝图明确"无业务命令面"，且采取"直接落投影"而不是发事件变体
                // （domain-events.md 关键字段节），因此这条路径刻意不产生事件。
                OrgNodeType.HQ -> Unit

                // 班级（CLAZZ）**不是本表里的节点**：它有独立的表与聚合（`t_clazz`），
                // 由 `Clazz.open` 创建。这里显式拒绝，而不是 `else -> Unit` 静默放过：
                // 静默放过会让"用 OrgNode.create 建出一个班级行"变成可能，
                // 而那张表里的班级行不会有开结班生命周期，任何按班级收敛的查询都会拿到脏数据。
                OrgNodeType.CLAZZ -> throw InvariantViolationException(
                    "班级（CLAZZ）不是组织节点表里的节点，必须经 Clazz.open 创建：nodeId=$nodeId",
                )
            }
            return node
        }

        /**
         * 从持久化状态重建聚合（无事件、不弹守卫）。
         *
         * 重建路径必须**不做守卫弹射**：库里已有的历史行可能早于某条新守卫上线，
         * 在读路径上抛不变量异常会让"改这个节点"永远不可能（数据再也修不回来）。
         * 守卫只在写路径（[create] / [rename] / [reviseStage]）生效。
         *
         * `stage` 因此按**宽容口径**解析：解析不出来（列建成之前的历史行、人工改库写入的脏值）
         * 一律当作 `null`（= 学段未设置），读侧原样下发 `null`。解析失败的脏值**不在读路径报错**，
         * 因为那会让整个校区下拉一起炸；它由 T13 改学段来纠正。
         */
        fun restore(
            nodeId: Long,
            type: OrgNodeType,
            parentId: Long?,
            name: String,
            address: String?,
            stage: String? = null,
            config: Map<String, CampusConfigValue> = emptyMap(),
        ): OrgNode = OrgNode(
            nodeId,
            type,
            parentId,
            name,
            address,
            stage?.let { SchoolStage.of(it) },
            config,
        )

        /**
         * 层级守卫（本聚合的核心不变量之一）。
         *
         * 规则：HQ 与 CAMPUS 是**同级顶层单位**（都没有父节点），DEPARTMENT 挂 HQ 或 CAMPUS。
         * 拒绝"部门挂部门"是**有意选择**（本阶段只有一层部门，蓝图未要求多级）；
         * 若将来要支持多级部门，改动点只有这里与 [OrgNodeNumbering] 的序号作用域。
         */
        fun validateHierarchy(type: OrgNodeType, parentId: Long?, parentType: OrgNodeType?) {
            when (type) {
                // 分支用枚举常量而不是一个 `private val TOP_LEVEL_TYPES`：Kotlin 的 `when` 穷尽性
                // 只认常量表达式，用集合会让 `when` 被判为非穷尽（编译期报错）。
                OrgNodeType.HQ -> requireInvariant(
                    parentId == null,
                    "总部（HQ）是顶层单位，不能有父节点：它是与校区同级的组织容器",
                )

                OrgNodeType.CAMPUS -> requireInvariant(
                    parentId == null,
                    "校区（CAMPUS）是顶层单位，不能有父节点：它与总部同级，不再挂在租户根节点下",
                )

                OrgNodeType.DEPARTMENT -> {
                    requireInvariant(parentId != null, "部门（DEPARTMENT）必须挂在总部或校区下")
                    requireInvariant(
                        parentType == OrgNodeType.HQ || parentType == OrgNodeType.CAMPUS,
                        "部门（DEPARTMENT）只能挂在总部（HQ）或校区（CAMPUS）下，实际父节点类型：$parentType",
                    )
                }

                // 班级不在组织节点表里（见 `create` 的说明）：它由 `t_clazz` 承载，
                // 层级规则是"必须挂在校区下"，由 `Clazz.open` 守卫。
                OrgNodeType.CLAZZ -> throw InvariantViolationException(
                    "班级（CLAZZ）的层级由班级聚合守卫（必须挂在校区下），不走组织节点表：parentId=$parentId",
                )
            }
        }

        /**
         * 编号守卫：id 必须与"类型 + 父节点 + 租户"一致。
         *
         * 为什么把它放在领域里而不是只放在命令处理器：编号规则（谁的前缀是什么、序号从几起）
         * 一旦只写在编排代码里，任何新增入口（事件订阅、数据修复脚本、将来的批量导入）都能绕过它。
         * 放在聚合里，"编出来的 id 不合法"在**所有写路径**上都不可能发生。
         */
        fun validateNumbering(type: OrgNodeType, nodeId: Long, parentId: Long?, tenantId: Long) {
            when (type) {
                OrgNodeType.HQ -> requireInvariant(
                    nodeId == OrgNodeNumbering.headquartersId(tenantId),
                    "总部 id 必须是「租户 id + 00001」=「${OrgNodeNumbering.headquartersId(tenantId)}」，" +
                        "实际为「$nodeId」",
                )

                OrgNodeType.CAMPUS -> {
                    requireInvariant(
                        OrgNodeNumbering.isUnitIdOf(tenantId, nodeId),
                        "校区 id 必须是「租户 id($tenantId) + 5 位单位序号」，实际为「$nodeId」",
                    )
                    requireInvariant(
                        OrgNodeNumbering.unitSequenceOf(nodeId) >= OrgNodeNumbering.FIRST_CAMPUS_UNIT_SEQUENCE,
                        "校区不能占用总部的单位序号 00001（实际为「$nodeId」）：总部每租户唯一且固定 00001",
                    )
                }

                OrgNodeType.DEPARTMENT -> {
                    requireInvariant(
                        OrgNodeNumbering.isUnitId(parentId ?: 0L),
                        "部门必须挂在单位（总部/校区）下：父 id「$parentId」不是合法的单位 id",
                    )
                    requireInvariant(
                        OrgNodeNumbering.isSubUnitId(nodeId) &&
                            OrgNodeNumbering.unitIdOf(nodeId) == parentId,
                        "部门 id 必须是「父单位 id($parentId) + 5 位下级序号」，实际为「$nodeId」",
                    )
                }

                // 班级的编号与部门同构（单位 id + 5 位下级序号），但它在自己的表里，
                // 编号由 `OrgNodeNumbering.subUnitId` 经班级聚合发放——本守卫不适用。
                OrgNodeType.CLAZZ -> throw InvariantViolationException(
                    "班级（CLAZZ）的编号由班级聚合守卫（单位 id + 5 位下级序号），不走组织节点表：nodeId=$nodeId",
                )
            }
        }

        /**
         * 学段守卫：只有校区有学段，且建校区时必填、必须能解析。
         *
         * 两个方向都要守：
         * - `CAMPUS` **没给** `stage`（`null`/空白）⇒ [CampusStageRequiredException]（对外 `20010`）。
         *   为什么不用 `requireInvariant`（`90008`）：这条失败有**专属码**，前端要据此高亮校区表单的
         *   "学段"必填项，而 `90008` 只是一句通用的"业务规则不满足"。
         * - `CAMPUS` **给了但取值非法**（未知字符串）⇒ [InvalidCampusStageException]（对外 `90001`
         *   + `data.fieldErrors.stage`）。与"没给"分开是有意的：非法枚举值属于**参数校验**家族
         *   （全仓 `90001` 可带字段级明细），而"没给"是"这个操作需要校区语境"的业务码；两者的
         *   `msg` 也完全不同（后者会列出可选值清单）。T5 的 `stage` 查询参数、T13 的请求体
         *   共用同一个异常，保证三处 400 的形状一致。
         * - `HQ`/`DEPARTMENT` 带着 `stage` ⇒ 拒绝（`90008`）。**不静默丢弃**：
         *   "部门带了学段"说明调用方以为学段是通用属性，忽略它会让这个误解一直存在，
         *   而部门行里的学段一旦被读侧当成有效值，就会给部门下挂的班级算出一个错的年级域。
         *
         * 校验用**原始字符串**（同 [validateNumbering] 的"传值即契约"口径）：
         * 传入的必须是落库/传输值，而不是已解析的枚举——否则"解析"这一步就漏到了调用方。
         */
        fun validateStage(type: OrgNodeType, stage: String?) {
            when (type) {
                // 二分口径（`docs/API.md` §3.3）：**没给** → 20010（"缺校区学段语境"）；
                // **给了但不在枚举内** → 90001 + `data.fieldErrors.stage`（参数取值范围问题）。
                OrgNodeType.CAMPUS -> when {
                    stage.isNullOrBlank() -> throw CampusStageRequiredException()
                    SchoolStage.of(stage) == null -> throw InvalidCampusStageException(
                        stage,
                        SchoolStage.entries.joinToString(" / ") { it.name },
                    )
                }

                OrgNodeType.HQ, OrgNodeType.DEPARTMENT -> requireInvariant(
                    stage == null,
                    "学段（stage）只属于校区（CAMPUS），${type} 的行为 null，实际提交「$stage」：" +
                        "总部与部门没有年级域，带上学段只会让读侧算出一个错的年级域",
                )

                // 班级不在组织节点表里（见 `create` 的说明）：学段由它所在的校区回答。
                OrgNodeType.CLAZZ -> throw InvariantViolationException(
                    "班级（CLAZZ）不是组织节点表里的节点，无学段可设：stage=$stage",
                )
            }
        }
    }
}
