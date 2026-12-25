package com.kmpc.platform.persistence.tenant

import com.alibaba.druid.pool.DruidDataSource
import com.kmpc.platform.testing.MySqlTestSupport
import com.kmpc.platform.testing.TestTables
import com.kmpc.platform.testing.TestTenants
import jakarta.persistence.EntityManager
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.transaction.annotation.Transactional
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * 真实 MySQL 全链路集成测试：JPA/JPQL → `StatementInspector` → Druid AST 改写 → 真实 SQL 执行。
 *
 * 表结构模型（ADR-0004）：
 * - **模版表** `t_probe_finance_bill` / `p_probe_account` 由 `classpath:persistence-test-schema.sql` 创建，
 *   供 `ddl-auto=validate` 校验实体映射；
 * - **租户分表** `t_probe_finance_bill_<tenant>` 由本测试用 `CREATE TABLE ... LIKE 模版表` 克隆，
 *   与生产"租户开通克隆模版"同一路径。
 *
 * 模版表在测试中只读：`@AfterEach` 断言它始终为空，一旦有数据就说明某条 SQL 漏过了改写
 * （这正是"模版表存在"之后必须补回的安全网，见 ADR-0004）。
 *
 * 测试租户取 `9xxxxx` 号段——测试库与开发库是同一个 `kmp5`，必须与真实租户编号隔开。
 */
@SpringBootTest(classes = [TenantRoutingIntegrationTest.TestApplication::class])
@Transactional
class TenantRoutingIntegrationTest {

    @SpringBootApplication
    class TestApplication

    @Autowired
    private lateinit var entityManager: EntityManager

    @Autowired
    private lateinit var dataSource: DataSource

    @BeforeEach
    fun prepareTables() {
        MySqlTestSupport.ensureTenantClones(dataSource, TestTables.PROBE_FINANCE_BILL_TEMPLATE, TENANTS)
        MySqlTestSupport.deleteAll(dataSource, TestTables.persistenceAllTables())
        TenantContext.clear()
        entityManager.clear()
    }

    @AfterEach
    fun assertTemplatesStayEmpty() {
        TenantContext.clear()
        MySqlTestSupport.assertTemplatesEmpty(dataSource, TestTables.PERSISTENCE_TEMPLATES)
    }

    @Test
    fun `JPQL 写入按租户落到各自物理分表`() {
        TenantContext.runWith(TENANT_A) { persistBill(TestBill(1, "B-A")) }
        TenantContext.runWith(TENANT_B) { persistBill(TestBill(2, "B-B")) }

        // 各自租户只读到自己那一行，说明写入落进了各自的分表（跨租户不可见）
        assertEquals(listOf("B-A"), TenantContext.runWith(TENANT_A) { selectBillNos() })
        assertEquals(listOf("B-B"), TenantContext.runWith(TENANT_B) { selectBillNos() })
    }

    @Test
    fun `原生 SQL 同样经过租户改写`() {
        TenantContext.runWith(TENANT_A) { persistBill(TestBill(1, "B-A")) }

        val rows = TenantContext.runWith(TENANT_A) {
            @Suppress("UNCHECKED_CAST")
            entityManager.createNativeQuery("SELECT bill_no FROM ${TestTables.PROBE_FINANCE_BILL_TEMPLATE}").resultList as List<String>
        }

        assertEquals(listOf("B-A"), rows)
    }

    @Test
    fun `缺少租户上下文时命中租户表快速失败`() {
        val exception = assertFailsWith<TenantContextMissingException> {
            entityManager.createQuery("SELECT b.billNo FROM TestBill b", String::class.java).resultList
        }
        assertTrue(exception.message!!.contains("缺少租户上下文"), "实际消息: ${exception.message}")
    }

    @Test
    fun `平台全局表 p_ 前缀不加租户后缀且跨租户可见`() {
        TenantContext.runWith(TENANT_A) {
            entityManager.persist(TestAccount(1, "平台账号"))
            entityManager.flush()
        }

        val rows = TenantContext.runWith(TENANT_B) {
            @Suppress("UNCHECKED_CAST")
            entityManager.createQuery("SELECT a.name FROM TestAccount a").resultList as List<String>
        }

        assertEquals(listOf("平台账号"), rows)
    }

    @Test
    fun `嵌套 runWith 内层租户生效且退出后恢复外层`() {
        TenantContext.runWith(TENANT_A) {
            persistBill(TestBill(1, "B-A"))
            TenantContext.runWith(TENANT_B) {
                persistBill(TestBill(2, "B-B"))
                assertEquals(listOf("B-B"), selectBillNos())
            }
            assertEquals(listOf("B-A"), selectBillNos())
        }
        assertEquals(null, TenantContext.current())
    }

    /**
     * 免路由模式（`runWithoutRouting`）必须读到**空的模版表**：
     * 这是"改写确实被跳过"的直接证据，同时也再次确认模版表没有被任何写入污染。
     * （旧版依赖"逻辑表不存在所以报错"；引入模版表后改为用数据可见性断言，语义更直接。）
     */
    @Test
    fun `runWithoutRouting 跳过改写只读到空的模版表`() {
        TenantContext.runWith(TENANT_A) { persistBill(TestBill(1, "B-A")) }

        val routed = TenantContext.runWith(TENANT_A) { selectBillNos() }
        assertEquals(listOf("B-A"), routed, "带租户上下文必须命中分表")

        val unrouted = TenantContext.runWithoutRouting {
            @Suppress("UNCHECKED_CAST")
            entityManager.createNativeQuery(
                "SELECT bill_no FROM ${TestTables.PROBE_FINANCE_BILL_TEMPLATE}",
            ).resultList as List<String>
        }
        assertEquals(emptyList(), unrouted, "免路由查询命中模版表（必须始终为空），证明改写被跳过")
    }

    /**
     * 连接池统一（ADR-0004）：开发、测试、生产都必须走 `platform-persistence` 自动装配的 Druid，
     * 而不是各模块测试默认的 Hikari——池层行为（连接校验、prepared statement 缓存）不一致时，
     * "测试通过、生产异常"的漂移极难排查。
     */
    @Test
    fun `连接池是平台装配的 Druid 而非默认 Hikari`() {
        assertTrue(
            dataSource is DruidDataSource,
            "DataSource 实际类型：${dataSource::class.qualifiedName}（应为 com.alibaba.druid.pool.DruidDataSource）",
        )
    }

    private fun persistBill(bill: TestBill) {
        entityManager.persist(bill)
        entityManager.flush()
        entityManager.clear()
    }

    @Suppress("UNCHECKED_CAST")
    private fun selectBillNos(): List<String> =
        entityManager.createQuery("SELECT b.billNo FROM TestBill b ORDER BY b.id").resultList as List<String>

    private companion object {
        /** 测试租户 A。 */
        const val TENANT_A = TestTenants.PERSISTENCE_A

        /** 测试租户 B。 */
        const val TENANT_B = TestTenants.PERSISTENCE_B

        /** 全部测试租户。 */
        val TENANTS = listOf(TENANT_A, TENANT_B)
    }
}
