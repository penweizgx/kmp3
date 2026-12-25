package com.kmpc.kmp3

import org.junit.jupiter.api.Test
import org.springframework.core.io.support.PathMatchingResourcePatternResolver
import kotlin.test.assertTrue
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status

/**
 * API 文档调试台的**默认关闭**（`kmpc.api-docs.enabled` 未设置 ⇒ 取 application.properties 的 `false`）。
 *
 * 为什么默认关要有守卫：这是"信息暴露"型的缺陷，**功能上一切正常**——打开调试台的人只会觉得好用，
 * 而暴露面（全部端点、参数、错误体形状，且无需令牌）不会自己报出来。把默认值改成 `true`、
 * 或把 `/v3/api-docs` 直接塞进 identity 的 `PERMITTED_PATTERNS`，本类立刻报红。
 *
 * 断言的是 **401 而不是 404**：路径存在但没资格看。404 会让人以为"文档功能没接线"，
 * 从而去翻依赖而不是翻安全配置——这条区分是刻意断言的。
 */
@SpringBootTest
@AutoConfigureMockMvc
class ApiDocsDisabledIT {

    @Autowired
    lateinit var mockMvc: MockMvc

    private companion object {
        const val SWITCH = "kmpc.api-docs.enabled"

        /** `${ENV_VAR:默认值}` → 取默认值那一半。 */
        val PLACEHOLDER = Regex("""^\$\{[A-Za-z0-9_.]+:([^}]*)}${'$'}""")
    }

    @Test
    fun `默认关闭时匿名访问规范与 UI 都是 401（路径存在但没资格看，不是 404）`() {
        mockMvc.perform(get("/v3/api-docs"))
            .andExpect(status().isUnauthorized)

        mockMvc.perform(get("/swagger-ui/index.html"))
            .andExpect(status().isUnauthorized)
    }

    @Test
    fun `随应用发布的配置里默认关闭（本模块的测试配置会遮蔽主配置，因此必须直接读文件）`() {
        // 这条守卫补的是"测试环境看不见生产默认值"这个结构性盲区：
        // 测试运行时 `classpath:/application.properties` 命中的是 test 那份（见测试配置顶部的说明），
        // 因此上面两条 401 断言只能证明"代码里的默认值是 false"，
        // 证明不了"发布出去的那份配置是 false"——把主配置的默认值改成 true，它们照样全绿。
        val declarations = PathMatchingResourcePatternResolver()
            .getResources("classpath*:application.properties")
            .flatMap { resource -> resource.inputStream.bufferedReader().readLines().map { it.trim() to resource } }
            .filter { (line, _) -> line.startsWith("$SWITCH=") }
            .map { (line, resource) -> line.substringAfter("=") to resource.filename.orEmpty() }

        assertTrue(
            declarations.isNotEmpty(),
            "发布配置里没有 $SWITCH —— 该开关必须留在随应用发布的 application.properties 里，" +
                "否则生产无法用配置控制调试台（关闭态是安全默认值的一部分）",
        )
        declarations.forEach { (value, _) ->
            // 取值可能是字面量 `false`，也可能是 `${ENV:false}` 这种占位符——两种都要看**默认值**那一半，
            // 否则守卫会被"把默认值塞进占位符"绕过（第一版就是这么漏的：只比了 `!= "true"`，
            // 而 `\${KMPC_API_DOCS_ENABLED:true}` 整串并不等于 "true"）。
            val declaredDefault = PLACEHOLDER.find(value)?.groupValues?.get(1) ?: value
            assertTrue(
                !declaredDefault.contains("true"),
                "调试台的默认值必须是 false（实际声明为 $value，默认值取到 $declaredDefault）：" +
                    "它是「匿名可读全部端点」的开关，默认打开等于把接口地图连同错误体形状一起发布出去",
            )
        }
    }

    @Test
    fun `默认关闭时已认证也不返回规范（关闭是关闭，不是"换个身份就能看"）`() {
        // 关闭状态下 springdoc 根本不注册端点，因此即使带令牌也拿不到规范。
        // 这条断言防止"只在安全层关"的假关闭：那种做法在有人补了令牌之后又会暴露。
        mockMvc.perform(get("/v3/api-docs").header("Authorization", "Bearer not-a-real-token"))
            .andExpect(status().isUnauthorized)
    }
}

/**
 * 打开调试台（`kmpc.api-docs.enabled=true`）后的行为：规范可匿名读取，且**必须带上调试真正需要的两项声明**。
 *
 * 只断言"能拿到 JSON"是不够的——2026-09-18 的认证模型切换后，租户由 `X-Tenant-Id` 逐请求判定，
 * 规范里若没有这个请求头与 Bearer 方案，调试台打开也调不通任何租户级端点
 * （会以 `400 tenantContextMissing` / `403 TENANT_ACCESS_DENIED` 收场，而文档里看不出原因）。
 */
@SpringBootTest(properties = ["kmpc.api-docs.enabled=true"])
@AutoConfigureMockMvc
class ApiDocsEnabledIT {

    @Autowired
    lateinit var mockMvc: MockMvc

    @Test
    fun `打开后规范可匿名读取，且覆盖各上下文的真实路径`() {
        mockMvc.perform(get("/v3/api-docs"))
            .andExpect(status().isOk)
            .andExpect(content().contentTypeCompatibleWith("application/json"))
            // 逐个上下文各取一条：证明规范覆盖的是**组合根装进来的全部控制器**，
            // 而不是只有 app 模块自己那几个（模块化单体最容易在这里只扫到一半）
            .andExpect(jsonPath("$.paths['/api/auth/login']").exists())
            .andExpect(jsonPath("$.paths['/api/identity/me']").exists())
            .andExpect(jsonPath("$.paths['/api/onboarding']").exists())
            .andExpect(jsonPath("$.paths['/api/org/nodes/campuses']").exists())
            .andExpect(jsonPath("$.paths['/api/staffing/employees']").exists())
            .andExpect(jsonPath("$.paths['/api/staffing/employees/{employeeId}/roles/grant']").exists())
    }

    @Test
    fun `规范里声明了 Bearer 方案与 X-Tenant-Id 请求头（否则调试台调不通租户级端点）`() {
        mockMvc.perform(get("/v3/api-docs"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.components.securitySchemes.bearerAuth.scheme").value("bearer"))
            .andExpect(jsonPath("$.components.parameters['X-Tenant-Id'].in").value("header"))
            // 每个操作都引用它（引用同一份定义，避免 42 份重复描述）
            .andExpect(
                jsonPath("$.paths['/api/staffing/employees'].get.parameters[?(@['\$ref'] == '#/components/parameters/X-Tenant-Id')]")
                    .exists(),
            )
            .andExpect(
                jsonPath("$.paths['/api/auth/login'].post.parameters[?(@['\$ref'] == '#/components/parameters/X-Tenant-Id')]")
                    .exists(),
            )
    }

    @Test
    fun `打开后 Swagger UI 可匿名加载`() {
        mockMvc.perform(get("/swagger-ui/index.html"))
            .andExpect(status().isOk)
    }
}
