package com.kmpc.kmp3

import com.kmpc.kmp3.support.AttendanceHttpWorld
import com.kmpc.kmp3.support.expectStatus
import com.kmpc.kmp3.support.jsonList
import javax.sql.DataSource
import kotlin.test.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.test.web.servlet.MockMvc

@EnabledIfEnvironmentVariable(named = "KMPC_BILLING_DEMO_SEED", matches = "true")
@SpringBootTest(properties = [
    "spring.sql.init.mode=never",
    "kmpc.persistence.database-isolation.enabled=true",
    "kmpc.persistence.database-isolation.platform-database=kmp_platform_test_billing_demo_9299398",
    "kmpc.persistence.database-isolation.platform-schema=classpath:db/platform/V001__platform.sql",
    "kmpc.tenant.sequence.start-code=9299398",
    "kmpc.tenant.sequence.max-code=9299398",
])
@AutoConfigureMockMvc
class BillingDemoSeed {
    @Autowired
    private lateinit var mockMvc: MockMvc

    @Autowired
    @Qualifier("platformDataSource")
    private lateinit var platformDataSource: DataSource

    @Autowired
    @Qualifier("tenantDataSource")
    private lateinit var tenantDataSource: DataSource

    @Test
    fun `生成可登录的独立库收费联调夹具`() {
        val password = checkNotNull(System.getenv("KMPC_BILLING_DEMO_PASSWORD")) { "请设置 KMPC_BILLING_DEMO_PASSWORD" }
        val phone = AttendanceHttpWorld.nextPhone()
        val world = AttendanceHttpWorld(mockMvc, platformDataSource, tenantDataSource).provision(
            tenantName = "收费联调机构",
            campusName = "收费联调校区",
            otherCampusName = "范围外校区",
            clazzDisplayName = "联调海棠班",
            campusAdminPhone = phone,
            password = password,
            prepareAttendanceDay = false,
        )
        val campuses = world.getJson("/api/billing/campuses", world.campusAdminToken, world.tenantId).expectStatus(200)
        assertEquals(listOf(world.campusId.toString()), campuses.jsonList("$.data[*].id"))
        println("手机号 $phone，租户 ${world.tenantId}，校区 ${world.campusId}，平台库 kmp_platform_test_billing_demo_9299398")
    }
}
