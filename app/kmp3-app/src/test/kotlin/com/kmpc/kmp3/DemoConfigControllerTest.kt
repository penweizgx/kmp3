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

class DemoConfigControllerTest {

    @Test
    fun `默认关闭演示模式时不暴露任何演示信息与账号`() {
        val properties = DemoProperties().apply {
            enabled = false
            defaultPassword = "SecretPassword!"
            accounts.add(
                DemoProperties.DemoAccountProperties().apply {
                    code = "tenant-admin"
                    roleName = "租户管理员"
                    employeeName = "系统管理员"
                    phone = "13010000000"
                },
            )
        }

        val mockMvc = MockMvcBuilders.standaloneSetup(DemoConfigController(properties)).build()
        mockMvc.get("/api/auth/demo-config")
            .andExpect {
                status { isOk() }
                jsonPath("$.code") { value(0) }
                jsonPath("$.data.enabled") { value(false) }
                jsonPath("$.data.accounts.length()") { value(0) }
                jsonPath("$.data.notice") { doesNotExist() }
            }
    }

    @Test
    fun `加载 application-demo yml 后返回演示警告与 6 个快捷账号`() {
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
        assertEquals(6, properties.accounts.size)

        val mockMvc = MockMvcBuilders.standaloneSetup(DemoConfigController(properties)).build()
        mockMvc.get("/api/auth/demo-config")
            .andExpect {
                status { isOk() }
                jsonPath("$.code") { value(0) }
                jsonPath("$.data.enabled") { value(true) }
                jsonPath("$.data.badge") { value("演示环境") }
                jsonPath("$.data.title") { value("当前为在线演示环境") }
                jsonPath("$.data.tenantName") { value("星辰教育集团") }
                jsonPath("$.data.accounts.length()") { value(6) }
                jsonPath("$.data.accounts[0].code") { value("tenant-admin") }
                jsonPath("$.data.accounts[0].phone") { value("13010000000") }
                jsonPath("$.data.accounts[0].password") { value("KmpDemo123!") }
                jsonPath("$.data.accounts[5].code") { value("campus-finance") }
                jsonPath("$.data.accounts[5].phone") { value("13090000015") }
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

        val response = DemoConfigController(properties).getDemoConfig().data!!
        assertTrue(response.enabled)
        assertEquals(1, response.accounts.size)
        assertEquals("OverridePass9!", response.accounts.first().password)
        assertFalse(response.accounts.any { it.code == "missing-phone" })
    }
}
