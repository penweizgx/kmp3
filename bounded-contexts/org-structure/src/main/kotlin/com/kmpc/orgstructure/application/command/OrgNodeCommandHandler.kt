package com.kmpc.orgstructure.application.command

import com.kmpc.contracts.vo.OrgNodeType
import com.kmpc.contracts.vo.SchoolStage
import com.kmpc.orgstructure.domain.orgnode.CampusClazzExistencePort
import com.kmpc.orgstructure.domain.orgnode.CampusStageFrozenException
import com.kmpc.orgstructure.domain.orgnode.CampusStageRequiredException
import com.kmpc.orgstructure.domain.orgnode.InvalidCampusStageException
import com.kmpc.orgstructure.domain.orgnode.NodeNotFoundException
import com.kmpc.orgstructure.domain.orgnode.NotACampusException
import com.kmpc.orgstructure.domain.orgnode.OrgNode
import com.kmpc.orgstructure.domain.orgnode.OrgNodeNumbering
import com.kmpc.orgstructure.domain.port.OrgNodeRepository
import com.kmpc.orgstructure.domain.port.OrgNumberSequencePort
import com.kmpc.orgstructure.domain.port.TenantIdProvider
import com.kmpc.platform.domain.requireInvariant
import com.kmpc.platform.outbox.OutboxRecorder
import org.springframework.transaction.annotation.Transactional
import java.time.Clock

/**
 * 组织节点命令处理器（C1 建校区/部门、C2 改名改址、OC4/T13 改校区学段）。
 * 编号由 [OrgNodeNumbering] + [OrgNumberSequencePort] 原子发放；总部/父节点存在性与校区无班级守卫在此校验。
 * 详见 `docs/backend/design-notes/org-structure.md#orgnodecommandhandlerkt`。
 */
open class OrgNodeCommandHandler(
    private val repository: OrgNodeRepository,
    private val tenantIds: TenantIdProvider,
    private val sequences: OrgNumberSequencePort,
    private val clock: Clock,
    private val campusClazzes: CampusClazzExistencePort,
    outbox: OutboxRecorder,
) : OutboxAwareHandler(outbox) {

    /**
     * C1 `OpenCampusCmd`：新建校区（顶层单位，与总部同级，`stage` 必填）。
     *
     * 单位序号从 `00002` 起发放（`00001` 固定留给总部），因此校区 id 永远不会与总部撞号。
     *
     * `stage` 只做**转发**（原样交给聚合）：解析与"必填"守卫都在 `OrgNode.validateStage`，
     * 编排层再解析一遍会让"合法学段"有两个出处（迟早分叉）。
     */
    @Transactional("tenantTransactionManager")
    open fun handle(cmd: OpenCampusCmd): CommandResult {
        val tenantId = tenantIds.currentTenantId()
        requireInvariant(
            repository.findHeadquarters() != null,
            "本租户尚未初始化组织树（总部不存在）：请先完成租户入驻再建校区",
        )

        val nodeId = OrgNodeNumbering.unitId(tenantId, sequences.nextUnitSequence(tenantId))
        val node = OrgNode.create(
            nodeId = nodeId,
            type = OrgNodeType.CAMPUS,
            parentId = null,
            parentType = null,
            name = cmd.name,
            address = cmd.address,
            tenantId = tenantId,
            createdAt = clock.instant(),
            stage = cmd.stage,
        )
        check(repository.insertIfAbsent(node)) { "校区插入未生效（id 冲突？）：$nodeId" }
        return CommandResult(aggregateId = nodeId.toString(), recordedEvents = record(node))
    }

    /** C1 `CreateDepartmentCmd`：新建部门（挂总部或校区）。 */
    @Transactional("tenantTransactionManager")
    open fun handle(cmd: CreateDepartmentCmd): CommandResult {
        val tenantId = tenantIds.currentTenantId()
        val parent = repository.findById(cmd.parentId)
            ?: error("上级单位不存在：${cmd.parentId}（部门必须挂在已存在的总部或校区下）")

        val nodeId = OrgNodeNumbering.subUnitId(
            unitId = cmd.parentId,
            subSequence = sequences.nextSubSequence(tenantId, cmd.parentId),
        )
        val node = OrgNode.create(
            nodeId = nodeId,
            type = OrgNodeType.DEPARTMENT,
            parentId = cmd.parentId,
            parentType = parent.type,
            name = cmd.name,
            address = cmd.address,
            tenantId = tenantId,
            createdAt = clock.instant(),
        )
        check(repository.insertIfAbsent(node)) { "部门插入未生效（id 冲突？）：$nodeId" }
        return CommandResult(aggregateId = nodeId.toString(), recordedEvents = record(node))
    }

    /**
     * C2 `ModifyOrgNodeCmd`：修改节点信息（名称/地址），E3。
     *
     * 名称与地址都提交"目标值"；`address` 传 null 表示清空地址（R1 的对外展示用全路径，
     * 不依赖地址字段）。
     */
    @Transactional("tenantTransactionManager")
    open fun handle(cmd: ModifyOrgNodeCmd): CommandResult {
        val node = repository.findById(cmd.nodeId)
            ?: throw NodeNotFoundException(cmd.nodeId)
        node.rename(cmd.name, cmd.address, tenantIds.currentTenantId(), clock.instant())
        check(repository.update(node)) { "组织节点更新未命中任何行：${cmd.nodeId}" }
        return CommandResult(aggregateId = cmd.nodeId.toString(), recordedEvents = record(node))
    }

    /**
     * OC4 `ReviseCampusStageCmd`：修改校区学段（端点 T13），事件 `CampusStageRevisedEvt`。
     *
     * 三条守卫，顺序即"用户先要知道哪件事"：
     *
     * 1. 节点必须存在（`20001`）且**是校区**（`90001`）——学段只对校区有意义；
     * 2. 该校区**尚无任何班级**（含已结班的历史班级，`90001`）——学段决定这些班级派生年级的
     *    取数域，换学段等于**重解释历史**（README §4.1 / D12）；
     * 3. `stage` 必须能解析（`20010`）——解析本身在聚合守卫里（[SchoolStage.of] 的调用点只有
     *    `OrgNode.validateStage` 一处），这里显式解析只为在**改库前**失败。
     *
     * 为什么第 3 条的解析不放进聚合：`reviseStage` 的入参是已解析的 `SchoolStage`
     * （聚合状态里存的就是枚举），"从字符串解析"这一步必须发生在进入聚合之前；
     * 建校区那条路径则是聚合直接收原始字符串（`create(stage = ...)`）。
     * 两处的合法性判据是**同一个** `SchoolStage.of`，只是调用点不同。
     *
     * 无实际变化（学段不变）时 `record` 返回 0，回执的 `recordedEvents` 也是 0：
     * 与改名同一口径（空变更不记事件），调用方不需要为此区分成功与失败。
     */
    @Transactional("tenantTransactionManager")
    open fun handle(cmd: ReviseCampusStageCmd): CommandResult {
        val node = repository.findById(cmd.campusId) ?: throw NodeNotFoundException(cmd.campusId)
        if (node.type != OrgNodeType.CAMPUS) {
            throw NotACampusException(cmd.campusId, node.type.name)
        }
        if (campusClazzes.existsAnyClazz(cmd.campusId)) {
            throw CampusStageFrozenException(cmd.campusId)
        }
        // 与建校区同一套二分：**没给** → `20010`；**给了但非法** → `90001` + `data.fieldErrors.stage`。
        val submittedStage = cmd.stage?.trim()
        val stage = if (submittedStage.isNullOrEmpty()) {
            throw CampusStageRequiredException()
        } else {
            SchoolStage.of(submittedStage) ?: throw InvalidCampusStageException(
                submittedStage,
                SchoolStage.entries.joinToString(" / ") { it.name },
            )
        }

        node.reviseStage(stage, cmd.reason, tenantIds.currentTenantId(), clock.instant())
        if (node.pendingEvents.isEmpty()) {
            // 空变更：不更新、不记事件（回执 recordedEvents = 0），但仍返回成功——
            // 前端"改成同一个学段"不该看到一次失败的写入。
            return CommandResult(aggregateId = cmd.campusId.toString(), recordedEvents = 0)
        }
        check(repository.update(node)) { "组织节点更新未命中任何行：${cmd.campusId}" }
        return CommandResult(aggregateId = cmd.campusId.toString(), recordedEvents = record(node))
    }

    /** T16：偏量修改校区扩展配置；无变化时不更新、不记录事件。 */
    @Transactional("tenantTransactionManager")
    open fun handle(cmd: ReviseCampusConfigCmd): CommandResult {
        val node = repository.findById(cmd.campusId) ?: throw NodeNotFoundException(cmd.campusId)
        if (node.type != OrgNodeType.CAMPUS) {
            throw NotACampusException(cmd.campusId, node.type.name)
        }

        node.reviseConfig(
            values = cmd.values,
            reason = cmd.reason,
            tenantId = tenantIds.currentTenantId(),
            revisedAt = clock.instant(),
        )
        if (node.pendingEvents.isEmpty()) {
            return CommandResult(aggregateId = cmd.campusId.toString(), recordedEvents = 0)
        }
        check(repository.update(node)) { "组织节点更新未命中任何行：${cmd.campusId}" }
        return CommandResult(aggregateId = cmd.campusId.toString(), recordedEvents = record(node))
    }
}
