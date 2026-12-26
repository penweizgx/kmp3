package com.kmpc.kmp3

import org.junit.jupiter.api.Test
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.setup.MockMvcBuilders

class TenantConfigControllerTest {

    @Test
    fun `缺少或非法 X-Tenant-Id 时返回 data 为 null`() {
        val controller = TenantConfigController {
            error("非法租户头不应触发查询")
        }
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
    fun `命中有效租户时返回租户名称、默认语言与扩展配置`() {
        val controller = TenantConfigController { tenantId ->
            if (tenantId == 1000001L) {
                TenantConfigResponse(
                    tenantId = 1000001L,
                    tenantName = "BrightStar Early Learning Group",
                    defaultLocale = "en-US",
                    welcomeTitle = "Welcome to BrightStar",
                    welcomeSubtitle = "Sign in to your campus workspace",
                    logoUrl = "https://cdn.doixiao.com/logos/1000001.png",
                    branding = mapOf("primaryColor" to "#2563eb"),
                )
            } else {
                null
            }
        }
        val mockMvc = MockMvcBuilders.standaloneSetup(controller).build()

        mockMvc.get("/api/auth/tenant-config") {
            header("X-Tenant-Id", "1000001")
        }.andExpect {
            status { isOk() }
            jsonPath("$.code") { value(0) }
            jsonPath("$.data.tenantId") { value(1000001) }
            jsonPath("$.data.tenantName") { value("BrightStar Early Learning Group") }
            jsonPath("$.data.defaultLocale") { value("en-US") }
            jsonPath("$.data.welcomeTitle") { value("Welcome to BrightStar") }
            jsonPath("$.data.welcomeSubtitle") { value("Sign in to your campus workspace") }
            jsonPath("$.data.logoUrl") { value("https://cdn.doixiao.com/logos/1000001.png") }
            jsonPath("$.data.branding.primaryColor") { value("#2563eb") }
        }

        mockMvc.get("/api/auth/tenant-config") {
            header("X-Tenant-Id", "9999999")
        }.andExpect {
            status { isOk() }
            jsonPath("$.code") { value(0) }
            jsonPath("$.data") { doesNotExist() }
        }
    }
}
