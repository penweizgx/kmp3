package com.kmpc.platformtenant.infrastructure.persistence

import com.kmpc.contracts.event.OnboardingStep
import com.kmpc.platformtenant.domain.model.OnboardingCase
import com.kmpc.platformtenant.domain.model.StepReport
import com.kmpc.platformtenant.domain.model.Tenant
import com.kmpc.platformtenant.domain.port.OnboardingCaseRepository
import com.kmpc.platformtenant.domain.port.TenantRepository
import java.time.Instant
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Transactional

/**
 * 租户聚合 ↔ `p_tenant` 行的映射与存取。
 *
 * 显式写映射（不用 MapStruct 之类的自动映射）：聚合字段与表列**不是**一一对应——
 * 例如聚合的 `version` 由实体的 `@Version` 独立管理，`rehydrate` 必须走"不产生事件"的路径。
 * 自动映射省下的那点代码，换来的是"读一次租户就多发一次 E1"这类只有到生产才发现的错误。
 */
@Repository
class TenantRepositoryAdapter(
    private val jpa: TenantJpaRepository,
) : TenantRepository {

    @Transactional(readOnly = true)
    override fun findById(tenantId: Long): Tenant? = jpa.findById(tenantId).orElse(null)?.toDomain()

    @Transactional(readOnly = true)
    override fun findAll(): List<Tenant> = jpa.findAll().map { it.toDomain() }

    @Transactional
    override fun save(tenant: Tenant): Tenant = save(tenant, null)

    @Transactional
    override fun register(tenant: Tenant, instanceKey: String): Tenant = save(tenant, instanceKey)

    private fun save(tenant: Tenant, instanceKey: String?): Tenant {
        // 不存在则新建行（tenantId 是应用侧发放的编号，不能交给数据库）。
        val entity = jpa.findById(tenant.id).orElseGet {
            TenantEntity().also {
                it.id = tenant.id
                if (instanceKey != null) it.instanceKey = instanceKey
            }
        }
        check(instanceKey == null || entity.instanceKey == instanceKey) {
            "租户 ${tenant.id} 已登记到其他数据库实例"
        }
        entity.name = tenant.name
        entity.address = tenant.address
        entity.status = tenant.status
        entity.creatorAccountId = tenant.creatorAccountId
        entity.registeredAt = tenant.registeredAt
        entity.activatedAt = tenant.activatedAt

        // saveAndFlush：乐观锁冲突必须在此刻暴露（同事务内），否则会在提交时才炸且难以归因。
        return jpa.saveAndFlush(entity).toDomain()
    }
}

private fun TenantEntity.toDomain(): Tenant = Tenant.rehydrate(
    tenantId = id,
    name = name,
    address = address,
    creatorAccountId = creatorAccountId,
    registeredAt = registeredAt,
    status = status,
    activatedAt = activatedAt,
)

/** 入驻案聚合 ↔ `p_onboarding_case` 行的映射与存取。 */
@Repository
class OnboardingCaseRepositoryAdapter(
    private val jpa: OnboardingCaseJpaRepository,
) : OnboardingCaseRepository {

    @Transactional(readOnly = true)
    override fun findById(caseId: Long): OnboardingCase? =
        jpa.findById(caseId).orElse(null)?.toDomain()

    @Transactional(readOnly = true)
    override fun findActiveByTenantId(tenantId: Long): OnboardingCase? =
        jpa.findFirstByTenantIdAndFinalizedAtIsNullOrderByIdDesc(tenantId)?.toDomain()

    @Transactional
    override fun save(onboardingCase: OnboardingCase): OnboardingCase {
        val entity = jpa.findById(onboardingCase.id).orElseGet {
            OnboardingCaseEntity().also {
                it.id = onboardingCase.id
                it.tenantId = onboardingCase.tenantId
            }
        }
        entity.requiredSteps = RequiredStepsJson(onboardingCase.requiredSteps.map { it.name })
        entity.reports = StepReportsJson(
            onboardingCase.stepReports.map { report ->
                StepReportRecord(
                    step = report.step.name,
                    ok = report.ok,
                    message = report.message,
                    reportedAt = report.reportedAt.toString(),
                )
            }
        )
        entity.finalizedAt = onboardingCase.finalizedAt

        return jpa.saveAndFlush(entity).toDomain()
    }
}

private fun OnboardingCaseEntity.toDomain(): OnboardingCase = OnboardingCase.rehydrate(
    caseId = id,
    tenantId = tenantId,
    requiredSteps = requiredSteps.steps.map { name ->
        // 未知步骤名直接失败而不是跳过：跳过会让"必需步骤"静默少一个，
        // 于是"收齐即激活"被悄悄放宽——这正是要防的那类缺陷。
        OnboardingStep.entries.firstOrNull { it.name == name }
            ?: error("入驻案 $id 里存在未知步骤「$name」，可能是版本回滚或枚举被改名，需人工介入")
    }.toSet(),
    stepReports = reports.reports.map { record ->
        StepReport(
            step = OnboardingStep.entries.firstOrNull { it.name == record.step }
                ?: error("入驻案 $id 的回报里存在未知步骤「${record.step}」"),
            ok = record.ok,
            message = record.message,
            reportedAt = Instant.parse(record.reportedAt),
        )
    },
    finalizedAt = finalizedAt,
)
