package com.kmpc.kmp3

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.env.YamlPropertySourceLoader
import org.springframework.core.env.StandardEnvironment
import org.springframework.core.io.ClassPathResource
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.setup.MockMvcBuilders

class TenantConfigControllerTest {

    @Test
    fun `未开启演示模式时缺少或非法 X-Tenant-Id 返回 data 为 null`() {
        val controller = TenantConfigController(
            query = { error("非法租户头不应触发查询") },
            demoProperties = DemoProperties().apply { enabled = false },
        )
        val mockMvc = MockMvcBuilders.standaloneSetup(controller).build()

        mockMvc.get("/api/auth/tenant-config")
            .andExpect {
                status { isOk() }
                jsonPath("$.code") { value(0) }
                jsonPath("$.data") { doesNotExist() }
            }

        mockMvc.get("/api/auth/tenant-config") {
            header("X-Tenant-Id", "abc")
        }.andExpect {
            status { isOk() }
            jsonPath("$.code") { value(0) }
            jsonPath("$.data") { doesNotExist() }
        }

        mockMvc.get("/api/auth/tenant-config") {
            header("X-Tenant-Id", "0")
        }.andExpect {
            status { isOk() }
            jsonPath("$.code") { value(0) }
            jsonPath("$.data") { doesNotExist() }
        }
    }

    @Test
    fun `命中演示租户时一并携带 demo 信息，非演示租户不携带 demo`() {
        val sources = YamlPropertySourceLoader().load(
            "demo",
            ClassPathResource("application-demo.yml"),
        )
        val env = StandardEnvironment()
        sources.forEach { env.propertySources.addLast(it) }

        val properties = Binder.get(env)
            .bind("kmpc.demo", DemoProperties::class.java)
            .get()
        assertTrue(properties.enabled)
        assertEquals(3, properties.tenants.size)

        val tenants = mapOf(
            1000001L to TenantConfigResponse(
                tenantId = 1000001L,
                tenantName = "BrightStar Early Learning Group",
                defaultLocale = "en-US",
                welcomeTitle = "Welcome to BrightStar",
                welcomeSubtitle = "Sign in to your campus workspace",
                logoUrl = "https://cdn.doixiao.com/logos/1000001.png",
                branding = mapOf("primaryColor" to "#2563eb"),
            ),
            1000002L to TenantConfigResponse(
                tenantId = 1000002L,
                tenantName = "별빛유아교육그룹",
                defaultLocale = "ko-KR",
            ),
            1000099L to TenantConfigResponse(
                tenantId = 1000099L,
                tenantName = "普通正式租户",
                defaultLocale = "zh-CN",
            ),
        )
        val mockMvc = MockMvcBuilders.standaloneSetup(
            TenantConfigController(query = { tenants[it] }, demoProperties = properties),
        ).build()

        // 未带 X-Tenant-Id：返回默认演示租户 1000003 的 demo 账号，不强行带 tenantName
        mockMvc.get("/api/auth/tenant-config")
            .andExpect {
                status { isOk() }
                jsonPath("$.code") { value(0) }
                jsonPath("$.data.tenantId") { doesNotExist() }
                jsonPath("$.data.demo.enabled") { value(true) }
                jsonPath("$.data.demo.accounts.length()") { value(6) }
                jsonPath("$.data.demo.accounts[0].phone") { value("13010000000") }
            }

        // 租户 1000001（英文演示租户）：租户信息 + 6 个英文演示账号
        mockMvc.get("/api/auth/tenant-config") {
            header("X-Tenant-Id", "1000001")
        }.andExpect {
            status { isOk() }
            jsonPath("$.data.tenantId") { value(1000001) }
            jsonPath("$.data.tenantName") { value("BrightStar Early Learning Group") }
            jsonPath("$.data.defaultLocale") { value("en-US") }
            jsonPath("$.data.welcomeTitle") { value("Welcome to BrightStar") }
            jsonPath("$.data.branding.primaryColor") { value("#2563eb") }
            jsonPath("$.data.demo.enabled") { value(true) }
            jsonPath("$.data.demo.accounts.length()") { value(6) }
            jsonPath("$.data.demo.accounts[0].phone") { value("13910010001") }
            jsonPath("$.data.demo.accounts[0].password") { value("KmpDemo123!") }
        }

        // 租户 1000002（韩文演示租户）：租户信息 + 6 个韩文演示账号
        mockMvc.get("/api/auth/tenant-config") {
            header("X-Tenant-Id", "1000002")
        }.andExpect {
            status { isOk() }
            jsonPath("$.data.tenantId") { value(1000002) }
            jsonPath("$.data.tenantName") { value("별빛유아교육그룹") }
            jsonPath("$.data.defaultLocale") { value("ko-KR") }
            jsonPath("$.data.demo.enabled") { value(true) }
            jsonPath("$.data.demo.accounts.length()") { value(6) }
            jsonPath("$.data.demo.accounts[0].phone") { value("13910020001") }
        }

        // 非演示正式租户 1000099：只返回租户信息，demo 为 null
        mockMvc.get("/api/auth/tenant-config") {
            header("X-Tenant-Id", "1000099")
        }.andExpect {
            status { isOk() }
            jsonPath("$.data.tenantId") { value(1000099) }
            jsonPath("$.data.tenantName") { value("普通正式租户") }
            jsonPath("$.data.demo") { doesNotExist() }
        }

        // 不存在的租户 9999999：返回 data 为 null
        mockMvc.get("/api/auth/tenant-config") {
            header("X-Tenant-Id", "9999999")
        }.andExpect {
            status { isOk() }
            jsonPath("$.data") { doesNotExist() }
        }
    }

    @Test
    fun `单个账号自定义口令优先于默认口令且过滤不完整条目`() {
        val properties = DemoProperties().apply {
            enabled = true
            defaultPassword = "DefaultPass1!"
            accounts.add(
                DemoProperties.DemoAccountProperties().apply {
                    code = "custom"
                    roleName = "自定义角色"
                    employeeName = "测试员"
                    phone = "13090000088"
                    password = "OverridePass9!"
                },
            )
            accounts.add(
                DemoProperties.DemoAccountProperties().apply {
                    code = "missing-phone"
                    roleName = "无效"
                    phone = "  "
                },
            )
        }

        val response = TenantConfigController(query = { null }, demoProperties = properties)
            .getTenantConfig().data!!
        val demo = response.demo!!
        assertTrue(demo.enabled)
        assertEquals(1, demo.accounts.size)
        assertEquals("OverridePass9!", demo.accounts.first().password)
        assertFalse(demo.accounts.any { it.code == "missing-phone" })
    }
}
