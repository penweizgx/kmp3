package com.kmpc.platform.persistence.mapping

import com.kmpc.platform.persistence.tenant.TenantContext
import com.kmpc.platform.persistence.tenant.TenantTableMetamodelValidator
import com.kmpc.platform.testing.MySqlTestSupport
import com.kmpc.platform.testing.TestTables
import com.kmpc.platform.testing.TestTenants
import jakarta.persistence.EntityManager
import jakarta.persistence.EntityManagerFactory
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionCallback
import org.springframework.transaction.support.TransactionTemplate
import javax.sql.DataSource

/**
 * JPA/Kotlin 映射探针的测试基座。
 *
 * 与表级隔离的既有用例共用同一套纪律：真实 MySQL、模版表 + 克隆分表、
 * 用例前后清空、用例结束断言模版表为空（漏过改写的写入会落进模版表，被显式抓住）。
 */
abstract class MappingTestBase {

    @Autowired
    protected lateinit var dataSource: DataSource

    @Autowired
    protected lateinit var entityManager: EntityManager

    @Autowired
    protected lateinit var entityManagerFactory: EntityManagerFactory

    /** 启动期租户表校验器（同一次启动里已经跑过，这里用来断言它看到的东西）。 */
    @Autowired
    protected lateinit var tenantTableValidator: TenantTableMetamodelValidator

    @Autowired
    protected lateinit var transactionManager: PlatformTransactionManager

    /** 探针只有一个测试租户：多租户隔离本身由 `TenantRoutingIntegrationTest` 覆盖。 */
    protected val tenantId: Long = TestTenants.MAPPING_A

    @BeforeEach
    fun prepareMappingTables() {
        MySqlTestSupport.ensureTenantClones(dataSource, TestTables.MAPPING_TEMPLATES, TestTables.mappingTenantIds())
        MySqlTestSupport.deleteAll(dataSource, TestTables.mappingAllTables())
    }

    @AfterEach
    fun assertMappingTemplatesEmpty() {
        TenantContext.clear()
        MySqlTestSupport.assertTemplatesEmpty(dataSource, TestTables.MAPPING_TEMPLATES)
    }

    /** 在测试租户上下文里执行（触发 Druid 改写）。 */
    protected fun <T> inTenant(block: () -> T): T = TenantContext.runWith(tenantId) { block() }

    /** 在独立事务里执行并提交，模拟真实的请求边界。 */
    protected fun <T> committed(block: () -> T): T {
        val template = TransactionTemplate(transactionManager)
        return requireNotNull(template.execute(TransactionCallback<T> { block() }))
    }

    /** 物理分表名（模版表 + `_<tenantId>`）。 */
    protected fun physical(table: String): String = "${table}_$tenantId"

    /** 直接读物理表的行数（绕开 JPA，验证"数据到底落在哪张表"）。 */
    protected fun physicalRowCount(table: String, where: String = "1 = 1"): Int =
        MySqlTestSupport.count(dataSource, physical(table), where).toInt()

    /**
     * 清空持久化上下文，确保后续读取真的走数据库。
     *
     * 容器托管的 `EntityManager` 在事务外不允许 flush/clear，因此放进一个事务里做。
     */
    protected fun clearPersistenceContext() {
        committed { entityManager.clear() }
    }
}
