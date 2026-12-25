package com.kmpc.platform.persistence.tenant

import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.test.context.SpringBootTest
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 校验启动期元模型校验器能读到 Hibernate 物理表名，并对合规实体放行。
 *
 * 失败场景见 [TenantTableMetamodelValidatorFailureTest]。
 */
@SpringBootTest(classes = [TenantTableMetamodelValidatorTest.TestApplication::class])
class TenantTableMetamodelValidatorTest {

    @SpringBootApplication
    class TestApplication

    @Autowired
    private lateinit var validator: TenantTableMetamodelValidator

    @Test
    fun `元模型校验通过并解析出真实物理表名`() {
        val entries = validator.collectEntries()

        val bill = entries.single { it.entityName.endsWith("TestBill") }
        assertEquals(TenantTableScope.TENANT, bill.scope)
        assertEquals(listOf("t_probe_finance_bill"), bill.tableNames)

        val account = entries.single { it.entityName.endsWith("TestAccount") }
        assertEquals(TenantTableScope.PLATFORM, account.scope)
        assertEquals(listOf("p_probe_account"), account.tableNames)

        assertTrue(TenantTableValidator.validate(entries).isEmpty())
    }

    @Test
    fun `validate 返回校验通过的实体数量`() {
        assertEquals(entriesCount(), validator.validate())
    }

    private fun entriesCount() = validator.collectEntries().size
}
