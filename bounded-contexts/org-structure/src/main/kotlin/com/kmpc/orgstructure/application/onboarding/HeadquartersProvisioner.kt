package com.kmpc.orgstructure.application.onboarding

import com.kmpc.contracts.vo.OrgNodeType
import com.kmpc.orgstructure.domain.orgnode.OrgNode
import com.kmpc.orgstructure.domain.orgnode.OrgNodeNumbering
import com.kmpc.orgstructure.domain.port.OrgNodeRepository
import com.kmpc.platform.outbox.OutboxRecorder
import java.time.Clock
import java.time.Instant

/**
 * 总部初始化（订阅 `TenantRegisteredEvt`，无业务命令面、不发事件）。
 * 在 `TenantContext.runWith(event.tenantId)` 内幂等写入 `type=HQ`、id 为 `租户 id + 00001` 的总部行。
 * 详见 `docs/backend/design-notes/org-structure.md#headquartersprovisionerkt`。
 */
open class HeadquartersProvisioner(
    private val repository: OrgNodeRepository,
    private val clock: Clock,
    outbox: OutboxRecorder,
) {

    /**
     * 幂等创建总部。
     *
     * 注意 [outbox] 只作为构造参数存在：本路径不发事件（见类 KDoc）。
     * 保留它是为了让这个类与其它命令处理器共享同一个装配形状，
     * 避免将来有人"顺手"在这里加事件时以为发件箱不可用。
     */
    @Suppress("UNUSED_PARAMETER")
    open fun provisionHeadquarters(
        tenantId: Long,
        tenantName: String,
        registeredAt: Instant,
    ): HeadquartersOutcome {
        require(tenantId > 0) { "租户 id 必须是正整数：$tenantId" }
        require(tenantName.isNotBlank()) { "租户名称不能为空" }

        val existing = repository.findHeadquarters()
        if (existing != null) {
            return HeadquartersOutcome(tenantId = tenantId, nodeId = existing.nodeId, created = false)
        }

        val node = OrgNode.create(
            nodeId = OrgNodeNumbering.headquartersId(tenantId),
            type = OrgNodeType.HQ,
            parentId = null,
            parentType = null,
            name = tenantName,
            address = null,
            tenantId = tenantId,
            createdAt = registeredAt.takeIf { it != Instant.EPOCH } ?: clock.instant(),
        )

        val inserted = repository.insertIfAbsent(node)
        return HeadquartersOutcome(tenantId = tenantId, nodeId = node.nodeId, created = inserted)
    }
}

/**
 * 总部初始化结果。
 *
 * `created=false` 是**正常路径**而不是错误：重复投递的第二次就是它。
 * 把它作为可见结果返回（而不是静默 return），是为了让调用方能在日志里区分
 * "首次建立"与"重复投递被幂等吞掉"——运维排查入驻卡住时这两者的含义完全不同。
 */
data class HeadquartersOutcome(
    val tenantId: Long,
    val nodeId: Long,
    val created: Boolean,
)
