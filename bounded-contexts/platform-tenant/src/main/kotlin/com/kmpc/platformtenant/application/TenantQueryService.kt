package com.kmpc.platformtenant.application

import com.kmpc.contracts.event.OnboardingStep
import com.kmpc.contracts.port.TenantCampusCountPort
import com.kmpc.contracts.vo.TenantStatus
import com.kmpc.platformtenant.domain.model.StepReport
import com.kmpc.platformtenant.domain.port.OnboardingCaseRepository
import com.kmpc.platformtenant.domain.port.TenantRepository
import java.time.Instant
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

/**
 * 租户清单视图（UC-Q2，对应蓝图 RM1 租户视图的字段子集）。
 *
 * 本阶段**直读 `p_tenant`**：不引入事件喂养的投影。理由是此刻还没有第二个数据源
 * 需要对账——投影的价值在于"读侧与写侧解耦 + 跨聚合拼装"，而 Phase 0.7 只有一张根表；
 * 提前引入投影只会多出一份可能落后的数据，且没有消费者需要它。
 * Phase 5.1 实现停用/注销与运营后台时，RM1 按蓝图改为 E1/E3~E6 喂养（届时登录拦截
 * 仍需同步查询，见 `TenantViewPortAdapter`）。
 *
 * `campusCount` 是**装配字段**（RM1 没有这一列）：`t_org_node` 是租户分表，平台侧不冗余
 * 校区的数量，清单展示时经 `TenantCampusCountPort` 跨租户只读统计；口径与代价见该端口 KDoc。
 */
data class TenantView(
    val tenantId: Long,
    val name: String,
    val address: String?,
    val status: TenantStatus,
    val creatorAccountId: Long,
    val registeredAt: Instant,
    val activatedAt: Instant?,
    /**
     * 该租户的分校区数（CAMPUS 节点、未逻辑删除；未建组织分表时为 `0`）。
     *
     * 是 `Int` 而不是 `Long`：这是计数而不是 id，JSON 里保持数字（`Long` 会被全局
     * `ToStringSerializer` 序列化成字符串，见 `ApiWebAutoConfiguration`）。
     */
    val campusCount: Int,
)

/**
 * 入驻进度视图（UC-Q1，对应蓝图 RM2 的 `steps JSON[]` 时间线）。
 *
 * 除时间线外还回 `pendingSteps`/`failedSteps`：运营排查"这个入驻卡在哪一步"时，
 * 需要的是"还差什么"，而不是让他在时间线里自己比对必需集合。
 */
data class OnboardingProgressView(
    val caseId: Long,
    val tenantId: Long,
    val tenantStatus: TenantStatus,
    val requiredSteps: Set<OnboardingStep>,
    val reports: List<StepReport>,
    val ready: Boolean,
    val pendingSteps: List<OnboardingStep>,
    val failedSteps: List<OnboardingStep>,
    val finalizedAt: Instant?,
)

/**
 * 租户与入驻的查询服务（CQRS 读侧）。
 *
 * 平台仓储查询结束后再访问租户库，避免同时占用池连接。
 */
@Service
class TenantQueryService(
    private val tenants: TenantRepository,
    private val cases: OnboardingCaseRepository,
    private val campusCounts: TenantCampusCountPort,
) {

    fun tenantView(tenantId: Long): TenantView {
        val tenant = tenants.findById(tenantId) ?: throw TenantNotFoundException(tenantId)
        return tenant.toView(campusCounts.campusCountOf(tenantId))
    }

    /**
     * 租户清单。
     *
     * 分校区数是**跨上下文派生字段**：`p_tenant` 里没有它，租户分表里才有。因此这里
     * 先取租户行、再**一次批量**问端口（而不是每行调一次点查）：清单装配的往返次数
     * 已与租户数同阶，再退化成 2N 次没有意义（同类取舍见 `TenantViewPort.briefsOf`
     * 与 `StructureQueryPort.nodeBriefs` 的 KDoc）。
     */
    fun tenantList(): List<TenantView> {
        val rows = tenants.findAll()
        val counts = campusCounts.campusCountsOf(rows.map { it.id })
        return rows.map { it.toView(counts[it.id] ?: 0) }
    }

    @Transactional(transactionManager = "platformTransactionManager", readOnly = true)
    fun onboardingProgress(caseId: Long): OnboardingProgressView {
        val onboardingCase = cases.findById(caseId)
            ?: throw OnboardingCaseNotFoundException(caseId)
        val tenant = tenants.findById(onboardingCase.tenantId)
            ?: throw TenantNotFoundException(onboardingCase.tenantId)

        return OnboardingProgressView(
            caseId = onboardingCase.id,
            tenantId = onboardingCase.tenantId,
            tenantStatus = tenant.status,
            requiredSteps = onboardingCase.requiredSteps,
            reports = onboardingCase.stepReports,
            ready = onboardingCase.isReady(),
            pendingSteps = onboardingCase.pendingSteps(),
            failedSteps = onboardingCase.failedSteps(),
            finalizedAt = onboardingCase.finalizedAt,
        )
    }
}

private fun com.kmpc.platformtenant.domain.model.Tenant.toView(campusCount: Int): TenantView = TenantView(
    tenantId = id,
    name = name,
    address = address,
    status = status,
    creatorAccountId = creatorAccountId,
    registeredAt = registeredAt,
    activatedAt = activatedAt,
    campusCount = campusCount,
)
