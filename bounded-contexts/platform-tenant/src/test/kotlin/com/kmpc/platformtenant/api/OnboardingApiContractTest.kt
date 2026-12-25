package com.kmpc.platformtenant.api

import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.contracts.event.OnboardingStep
import com.kmpc.contracts.security.AccountPrincipal
import com.kmpc.contracts.vo.TenantStatus
import com.kmpc.platformtenant.application.ActivateTenantCmd
import com.kmpc.platformtenant.application.OnboardingCommandHandler
import com.kmpc.platformtenant.application.OnboardingProgressView
import com.kmpc.platformtenant.application.StartOnboardingCmd
import com.kmpc.platformtenant.application.StartOnboardingResult
import com.kmpc.platformtenant.application.TenantActivationResult
import com.kmpc.platformtenant.application.TenantQueryService
import com.kmpc.platformtenant.application.TenantView
import com.kmpc.platformtenant.domain.model.StepReport
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.springframework.core.MethodParameter
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.bind.support.WebDataBinderFactory
import org.springframework.web.context.request.NativeWebRequest
import org.springframework.web.method.support.HandlerMethodArgumentResolver
import org.springframework.web.method.support.ModelAndViewContainer

/**
 * `platform-tenant` api 层响应契约测试：以 standalone MockMvc 断言 `{code,data,msg}` 外壳与根上无旧业务字段。
 * 本模块不引 security starter 且无本地 advice，错误体与 401/404 分支由组合根 `GlobalExceptionHandler` 与端到端 IT 覆盖。
 * 详见 `docs/backend/design-notes/platform-tenant.md`。
 */
class OnboardingApiContractTest {

    private val commandHandler: OnboardingCommandHandler = mock(OnboardingCommandHandler::class.java)
    private val queryService: TenantQueryService = mock(TenantQueryService::class.java)

    /**
     * 只装配被测的两个控制器。
     *
     * 没有注册全局 advice：本模块**不该**有 advice（本地 advice 会被 Spring 优先命中，
     * 从而让本上下文悄悄退回旧形状）。异常 → 响应的映射因此不在这里测。
     */
    private val mockMvc: MockMvc = MockMvcBuilders
        .standaloneSetup(
            OnboardingController(commandHandler, queryService),
            TenantQueryController(queryService),
        )
        .setCustomArgumentResolvers(StubAccountPrincipalResolver())
        .build()

    @Test
    fun `受理入驻返回 201，载荷在 data 里（201 是刻意的，不要改成 200）`() {
        // 用**具体的命令对象**（而不是 `any()`）打桩：data class 的相等性顺带钉住
        // "创建者取自令牌主体（常量 `ACCOUNT_ID`），而不是请求体"——请求体里没有这个字段，
        // 若控制器改成从别处取，下面的打桩不会命中，用例当场变红。
        val expectedCommand = StartOnboardingCmd(
            name = "契约测试机构",
            creatorAccountId = ACCOUNT_ID,
            address = null,
        )
        `when`(commandHandler.start(expectedCommand)).thenReturn(
            StartOnboardingResult(
                tenantId = 9001001L,
                caseId = CASE_ID,
                requiredSteps = setOf(OnboardingStep.SCHEMA_READY),
                createdTables = listOf("t_org_node_9001001"),
            )
        )

        mockMvc.perform(
            post("/api/onboarding")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"name":"契约测试机构"}""")
        )
            // 201 是**创建资源**的语义，是全项目唯一保留的非 200 成功码
            .andExpect(status().isCreated)
            .andExpect(jsonPath("$.code").value(0))
            .andExpect(jsonPath("$.msg").value("ok"))
            .andExpect(jsonPath("$.data.tenantId").value("9001001"))
            .andExpect(jsonPath("$.data.caseId").value(CASE_ID))
            .andExpect(jsonPath("$.data.requiredSteps[0]").value("SCHEMA_READY"))
            .andExpect(jsonPath("$.data.createdTables[0]").value("t_org_node_9001001"))
            // 旧的裸 DTO 路径必须不再存在（半吊子改法会同时留着两份）
            .andExpect(jsonPath("$.tenantId").doesNotExist())

        verify(commandHandler).start(expectedCommand)
    }

    @Test
    fun `开户请求可以选择目标实例`() {
        val command = StartOnboardingCmd("测试机构", ACCOUNT_ID, instanceKey = "mysql-secondary")
        `when`(commandHandler.start(command)).thenReturn(
            StartOnboardingResult(9001001L, CASE_ID, setOf(OnboardingStep.SCHEMA_READY), listOf("t_org_node")),
        )

        mockMvc.perform(
            post("/api/onboarding")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"name":"测试机构","instanceKey":"mysql-secondary"}"""),
        ).andExpect(status().isCreated)

        verify(commandHandler).start(command)
    }

    @Test
    fun `步骤回报返回 200 与空载荷（不再用 204）`() {
        mockMvc.perform(
            post("/api/onboarding/$CASE_ID/steps")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"step":"IDENTITY_LINK","ok":true,"message":"管理员链接已建立"}""")
        )
            // 204 按定义不能带 body，与"统一外壳"互斥 ⇒ 统一后不再用 204
            .andExpect(status().isOk)
            .andExpect(content().json("""{"code":0,"data":null,"msg":"ok"}"""))
    }

    @Test
    fun `激活租户返回 200，结果在 data 里`() {
        val activatedAt = Instant.parse("2026-09-18T08:00:00Z")
        `when`(commandHandler.activate(ActivateTenantCmd(caseId = CASE_ID))).thenReturn(
            TenantActivationResult(tenantId = 9001001L, activatedAt = activatedAt)
        )

        mockMvc.perform(post("/api/onboarding/$CASE_ID/activate"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.code").value(0))
            .andExpect(jsonPath("$.data.tenantId").value("9001001"))
            .andExpect(jsonPath("$.data.activatedAt").exists())
            .andExpect(jsonPath("$.tenantId").doesNotExist())
    }

    @Test
    fun `入驻进度返回 200，进度在 data 里`() {
        `when`(queryService.onboardingProgress(CASE_ID)).thenReturn(
            OnboardingProgressView(
                caseId = CASE_ID,
                tenantId = 9001001L,
                tenantStatus = TenantStatus.ONBOARDING,
                requiredSteps = setOf(OnboardingStep.SCHEMA_READY, OnboardingStep.IDENTITY_LINK),
                reports = listOf(
                    StepReport(
                        step = OnboardingStep.SCHEMA_READY,
                        ok = true,
                        message = "已克隆 3 张分表",
                        reportedAt = Instant.parse("2026-09-18T08:00:00Z"),
                    )
                ),
                ready = false,
                pendingSteps = listOf(OnboardingStep.IDENTITY_LINK),
                failedSteps = emptyList(),
                finalizedAt = null,
            )
        )

        mockMvc.perform(get("/api/onboarding/$CASE_ID"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.code").value(0))
            .andExpect(jsonPath("$.data.caseId").value(CASE_ID))
            .andExpect(jsonPath("$.data.tenantStatus").value("ONBOARDING"))
            .andExpect(jsonPath("$.data.pendingSteps[0]").value("IDENTITY_LINK"))
            .andExpect(jsonPath("$.data.reports[0].step").value("SCHEMA_READY"))
            // 必需步骤排序后再回（客户端按此显示"还差什么"，顺序必须稳定）
            .andExpect(jsonPath("$.data.requiredSteps[0]").value("IDENTITY_LINK"))
            .andExpect(jsonPath("$.caseId").doesNotExist())
    }

    @Test
    fun `租户清单返回 200，清单在 data 里`() {
        `when`(queryService.tenantList()).thenReturn(listOf(tenantView()))

        mockMvc.perform(get("/api/tenants"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.code").value(0))
            .andExpect(jsonPath("$.data[0].tenantId").value("9001001"))
            .andExpect(jsonPath("$.data[0].status").value("ACTIVE"))
            // 分校区数是计数，必须是 JSON **数字**（tenantId 这类 id 才是字符串）
            .andExpect(jsonPath("$.data[0].campusCount").value(3))
    }

    @Test
    fun `单个租户返回 200，租户在 data 里`() {
        `when`(queryService.tenantView(9001001L)).thenReturn(tenantView())

        mockMvc.perform(get("/api/tenants/9001001"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.code").value(0))
            .andExpect(jsonPath("$.data.tenantId").value("9001001"))
            .andExpect(jsonPath("$.data.name").value("契约测试机构"))
            .andExpect(jsonPath("$.data.campusCount").value(3))
            .andExpect(jsonPath("$.tenantId").doesNotExist())
    }

    /**
     * 取不到已认证主体 → `BizException(UNAUTHENTICATED)`，**语义仍是 401**。
     *
     * 这里直接调控制器方法而不是发 HTTP 请求：本模块的测试上下文没有安全链
     * （`@AuthenticationPrincipal` 的解析器来自 `spring-security-config`，本模块刻意不引），
     * 因此"未认证"这条路径在本模块只能断言到"抛的是哪个异常、带哪个码"。
     * 异常 → 401 + `{code:10001,…}` 的响应形状由组合根的 `GlobalExceptionHandler` 负责。
     *
     * 为什么这条必须存在：改造前这里抛的是 `ResponseStatusException`（**绕过** advice，
     * 响应体由 Spring 默认体给出，是第五种形状）；改成业务异常后它才回到统一形状。
     */
    @Test
    fun `取不到已认证主体时抛 UNAUTHENTICATED 业务异常（语义仍是 401）`() {
        val controller = OnboardingController(commandHandler, queryService)

        val failure = assertFailsWith<BizException> {
            controller.start(
                principal = null,
                request = StartOnboardingRequest(name = "契约测试机构"),
            )
        }

        assertEquals(ErrorCode.UNAUTHENTICATED, failure.errorCode)
        assertEquals(401, failure.errorCode.httpStatus)
        assertEquals("创建租户需要已登录的账号", failure.message)
    }

    private fun tenantView(): TenantView = TenantView(
        tenantId = 9001001L,
        name = "契约测试机构",
        address = null,
        status = TenantStatus.ACTIVE,
        creatorAccountId = ACCOUNT_ID,
        registeredAt = Instant.parse("2026-09-18T07:00:00Z"),
        activatedAt = Instant.parse("2026-09-18T08:00:00Z"),
        // 契约测试只关心"字段被原样带出、且是数字"：3 是任意非 0 值，
        // 真实统计口径由 org-structure 的集成测试覆盖。
        campusCount = 3,
    )

    /**
     * 把已认证主体喂进 `@AuthenticationPrincipal` 参数的最小替身。
     *
     * 生产里这一步由 `spring-security-config` 的 `AuthenticationPrincipalArgumentResolver` 做
     * （它从 `SecurityContextHolder` 取），而本模块**只引 `spring-security-core`**：
     * 端点安全姿态（是否要求认证、放行清单）只有组合根一处可配，见 `build.gradle.kts` 的说明。
     * 因此这里自带一个等价物，**只为**让控制器拿得到主体；
     * 它不替代安全链本身（"没令牌进不来"由组合根的端到端 IT 覆盖）。
     */
    private class StubAccountPrincipalResolver : HandlerMethodArgumentResolver {

        override fun supportsParameter(parameter: MethodParameter): Boolean =
            AccountPrincipal::class.java.isAssignableFrom(parameter.parameterType)

        override fun resolveArgument(
            parameter: MethodParameter,
            mavContainer: ModelAndViewContainer?,
            webRequest: NativeWebRequest,
            binderFactory: WebDataBinderFactory?,
        ): Any = AccountPrincipal(
            accountId = ACCOUNT_ID,
            tenantId = null,
            employeeId = null,
            employeeName = null,
            authorities = emptySet(),
            tokenId = "token-contract-1",
        )
    }

    private companion object {
        /**
         * 入驻案 id。
         *
         * 它同时出现在**响应载荷**与**请求路径**里：`@PathVariable caseId: Long` 会按
         * `Long` 做类型转换，因此路径里必须写数字（旧的 `case-contract-1` 现在会得到 400，
         * 而不是把契约测出来）。取值落在本模块的保留号段内，与租户 id 刻意不同，
         * 这样"把案 id 当租户 id 回"这类串号会当场变红。
         */
        const val CASE_ID = 9001002L

        /**
         * 已认证主体（令牌）里的账号 id。
         *
         * 控制器应当把它当作创建者传给命令（请求体里没有这个字段），
         * 因此打桩用的是**含该值的具体命令对象**——账号 id 若改成从别处取，打桩不会命中。
         */
        const val ACCOUNT_ID = 9002001L
    }
}
