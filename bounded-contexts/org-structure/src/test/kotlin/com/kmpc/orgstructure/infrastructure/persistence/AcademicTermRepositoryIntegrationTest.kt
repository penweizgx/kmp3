package com.kmpc.orgstructure.infrastructure.persistence

import com.kmpc.contracts.port.OnboardingStepReportingPort
import com.kmpc.orgstructure.domain.clazz.AcademicTerm
import com.kmpc.orgstructure.domain.clazz.AcademicTermRepository
import com.kmpc.orgstructure.domain.clazz.AcademicTermType
import com.kmpc.platform.persistence.tenant.TenantContext
import com.kmpc.platform.testing.MySqlTestSupport
import com.kmpc.platform.testing.TestTables
import com.kmpc.platform.testing.TestTenants
import jakarta.persistence.EntityManager
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.persistence.autoconfigure.EntityScan
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Bean
import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import java.time.LocalDate
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * 学期仓储的真实 MySQL 集成测试。
 *
 * 这里直接驱动仓储端口，因此能验证命令处理器之外的两件事：
 * 聚合快照可完整往返、租户分表路由不会被逻辑实体名绕过。
 */
@SpringBootTest(classes = [AcademicTermRepositoryIntegrationTest.TestApplication::class])
@Transactional
class AcademicTermRepositoryIntegrationTest {

    @SpringBootApplication
    @EntityScan("com.kmpc")
    class TestApplication {
        @Bean
        fun itOnboardingStepReportingPort(): OnboardingStepReportingPort = object : OnboardingStepReportingPort {
            override fun reportSuccess(tenantId: Long, step: com.kmpc.contracts.event.OnboardingStep, message: String?) = Unit
            override fun reportFailure(tenantId: Long, step: com.kmpc.contracts.event.OnboardingStep, reason: String?) = Unit
        }

        @Bean
        fun itIdGenerator(): com.kmpc.platform.domain.id.IdGenerator = object : com.kmpc.platform.domain.id.IdGenerator {
            private val counter = java.util.concurrent.atomic.AtomicLong(7_300_000_000L)
            override fun nextId(): Long = counter.getAndIncrement()
        }
    }

    @Autowired
    private lateinit var academicTerms: AcademicTermRepository

    @Autowired
    private lateinit var clazzQueries: com.kmpc.orgstructure.application.clazz.AcademicTermQueryPort

    @Autowired
    private lateinit var entityManager: EntityManager

    @Autowired
    private lateinit var dataSource: DataSource

    private val tenantA: Long = TestTenants.ORG_A
    private val tenantB: Long = TestTenants.ORG_B

    @BeforeEach
    fun prepareSchema() {
        MySqlTestSupport.ensureTenantClones(dataSource, TestTables.ORG_TEMPLATES, TestTables.orgTenantIds())
        MySqlTestSupport.deleteAll(dataSource, TestTables.orgAllTables())
    }

    @AfterEach
    fun assertTemplatesEmpty() {
        TenantContext.clear()
        MySqlTestSupport.assertTemplatesEmpty(dataSource, TestTables.ORG_TEMPLATES)
    }

    @Test
    fun `学期保存后完整读回并可推进乐观锁版本`() {
        val original = AcademicTerm.define(
            termId = 7300101L,
            tenantId = tenantA,
            campusId = 7300100L,
            termType = AcademicTermType.PROMOTION,
            name = "2026 春季学期",
            fromDate = LocalDate.of(2026, 3, 1),
            toDate = LocalDate.of(2026, 7, 31),
            year = 2026,
            ordinalInYear = 1,
            schemeVersion = 2,
            definedAt = Instant.parse("2026-02-01T00:00:00Z"),
        )

        TenantContext.runWith(tenantA) {
            academicTerms.save(original)
            entityManager.flush()
            entityManager.clear()

            val loaded = assertNotNull(academicTerms.findById(7300101L))
            assertEquals("2026 春季学期", loaded.name)
            assertEquals(LocalDate.of(2026, 3, 1), loaded.fromDate)
            assertEquals(LocalDate.of(2026, 7, 31), loaded.toDate)
            assertEquals(0L, loaded.version)

            // V4.4：未被班级引用 ⇒ 改 name / 边界直接可改，无需 confirmReinterpretHistory；
            // 序号由系统维护，本用例不改分组，故沿用既有位次。
            loaded.revise(
                tenantId = tenantA,
                name = "2026 春季学期（延后一周）",
                year = null,
                fromDate = LocalDate.of(2026, 3, 8),
                toDate = null,
                reinterpretConfirmed = false,
                referencedByClazzCount = 0,
                systemOrdinalInYear = null,
                reason = "校历调整",
                changedAt = Instant.parse("2026-02-10T00:00:00Z"),
            )
            academicTerms.save(loaded)
            entityManager.flush()
            entityManager.clear()

            val revised = assertNotNull(academicTerms.findById(7300101L))
            assertEquals("2026 春季学期（延后一周）", revised.name)
            assertEquals(LocalDate.of(2026, 3, 8), revised.fromDate)
            assertEquals(1L, revised.version)
        }
    }

    @Test
    fun `A 租户保存的学期在 B 租户分表不可见`() {
        val term = AcademicTerm.define(
            termId = 7300401L,
            tenantId = tenantA,
            campusId = null,
            termType = AcademicTermType.PROMOTION,
            name = "2026 秋季学期",
            fromDate = LocalDate.of(2026, 9, 1),
            toDate = LocalDate.of(2027, 1, 31),
            year = 2026,
            ordinalInYear = 1,
            schemeVersion = 1,
            definedAt = Instant.parse("2026-08-01T00:00:00Z"),
        )

        TenantContext.runWith(tenantA) {
            academicTerms.save(term)
            entityManager.flush()
            entityManager.clear()
            assertNotNull(academicTerms.findById(7300401L))
            entityManager.clear()
        }

        TenantContext.runWith(tenantB) {
            assertNull(academicTerms.findById(7300401L))
        }
    }

    @Test
    fun `不传sort时默认排序通过白名单校验并按约定字段排序`() {
        val termEarlier = AcademicTerm.define(
            termId = 7300601L,
            tenantId = tenantA,
            campusId = 7300100L,
            termType = AcademicTermType.PROMOTION,
            name = "2026 春季早期学期",
            fromDate = LocalDate.of(2026, 2, 1),
            toDate = LocalDate.of(2026, 6, 30),
            year = 2026,
            ordinalInYear = 1,
            schemeVersion = 1,
            definedAt = Instant.parse("2026-01-01T00:00:00Z"),
        )
        val termLater = AcademicTerm.define(
            termId = 7300602L,
            tenantId = tenantA,
            campusId = 7300100L,
            termType = AcademicTermType.PROMOTION,
            name = "2026 春季常规学期",
            fromDate = LocalDate.of(2026, 3, 1),
            toDate = LocalDate.of(2026, 7, 31),
            year = 2026,
            // 同 (scope, year) 组内序号按 fromDate 排定且唯一（uk_term_scope_ordinal）：
            // 起始日期晚的那个是第 2 个。
            ordinalInYear = 2,
            schemeVersion = 1,
            definedAt = Instant.parse("2026-01-01T00:00:00Z"),
        )
        TenantContext.runWith(tenantA) {
            academicTerms.save(termEarlier)
            academicTerms.save(termLater)
            entityManager.flush()
            entityManager.clear()

            // 学期默认排序 = year desc, fromDate asc, id asc（C17）：同学年时按开始日期升序
            val terms = clazzQueries.searchTerms(campusId = 7300100L)
            assertEquals(listOf(7300601L, 7300602L), terms.items.map { it.termId })
        }
    }
}
