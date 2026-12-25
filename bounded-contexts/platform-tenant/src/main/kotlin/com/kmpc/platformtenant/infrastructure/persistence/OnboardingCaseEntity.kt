package com.kmpc.platformtenant.infrastructure.persistence

import com.kmpc.platform.persistence.jpa.OptAuditedEntity
import com.kmpc.platform.persistence.tenant.TenantTable
import com.kmpc.platform.persistence.tenant.TenantTableScope
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.hibernate.annotations.JdbcTypeCode
import org.hibernate.type.SqlTypes
import java.time.Instant

/**
 * JSON 列里承载的必需步骤集合。
 *
 * 用**包装类**而不是直接映射 `List<String>`：JSON 列的顶层类型要能被 Jackson 明确还原，
 * 顶层是裸数组时泛型信息丢失得更彻底（本项目已实测的 JSON 映射形态是"顶层 data class + 内层集合"，
 * 见 `platform-persistence` 的 `JsonColumnMappingTest`）。照已验证的形态写，不赌未验证的用法。
 */
data class RequiredStepsJson(
    val steps: List<String> = emptyList(),
)

/**
 * JSON 列里的单条步骤回报记录。
 *
 * `reportedAt` 存 **ISO-8601 字符串**而不是 `Instant`：Hibernate 自带的 JSON 映射器
 * 是否注册了 JavaTimeModule 本项目**未经实测**（已验证的探针只用了 String/Int/Boolean/集合），
 * 而不注册时 `Instant` 会在首次读写才炸。改成字符串既避开这个不确定性，
 * 又让直接看库的人能读懂时间。转换只在适配器一处发生。
 */
data class StepReportRecord(
    val step: String = "",
    val ok: Boolean = false,
    val message: String? = null,
    val reportedAt: String = "",
)

/** JSON 列里的步骤回报时间线（RM2 `steps JSON[]`）。 */
data class StepReportsJson(
    val reports: List<StepReportRecord> = emptyList(),
)

/**
 * `p_onboarding_case` 行 —— 入驻案（platform-tenant 的第二个聚合）。
 *
 * **平台级表**：入驻案先于租户可用状态存在，且运营要跨租户排查入驻卡点（UC-Q1/Q2）。
 *
 * `required_steps` 与 `reports` 用原生 `json` 列（蓝图 RM2 就是 `steps JSON[]`）：
 * 步骤集合是"这一个个案自己的形状"，做成关系表会为每一次加步骤改表结构，
 * 而我们希望加步骤只是加一个枚举值。
 */
@Entity
@Table(name = "p_onboarding_case")
@TenantTable(TenantTableScope.PLATFORM)
class OnboardingCaseEntity : OptAuditedEntity() {

    @Id
    @Column(name = "id", nullable = false, length = 32)
    var id: Long = 0

    @Column(name = "tenant_id", nullable = false, length = 32)
    var tenantId: Long = 0

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "required_steps", nullable = false, columnDefinition = "json")
    var requiredSteps: RequiredStepsJson = RequiredStepsJson()

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "reports", nullable = false, columnDefinition = "json")
    var reports: StepReportsJson = StepReportsJson()

    @Column(name = "finalized_at")
    var finalizedAt: Instant? = null

}
