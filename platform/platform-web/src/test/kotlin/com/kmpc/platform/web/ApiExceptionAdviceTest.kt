package com.kmpc.platform.web

import com.kmpc.contracts.response.ApiResponse
import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.platform.domain.InvariantViolationException
import com.kmpc.platform.persistence.tenant.TenantContextMissingException
import jakarta.validation.ConstraintViolationException
import jakarta.validation.Valid
import jakarta.validation.constraints.Positive
import org.junit.jupiter.api.Test
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.dao.OptimisticLockingFailureException
import org.springframework.http.MediaType
import org.springframework.security.access.AccessDeniedException
import org.springframework.security.core.AuthenticationException
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.validation.annotation.Validated
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import kotlin.test.assertEquals

/**
 * **异常 → 响应映射的契约测试**（唯一那份映射表的直接覆盖）。
 *
 * ## 为什么单独测这一层
 *
 * 改造前"错误体是什么形状"由 4 个 advice 分别决定，谁也没有一份完整用例；
 * 结果是同一件事在四个模块有四种形状、两套状态码口径（`docs/API.md` §四 记着这笔债）。
 * 现在映射只有一处，因此它值得一份**逐行**的用例：每加一个 handler 就加一行断言。
 *
 * ## 为什么用 standalone MockMvc（不起 Spring 容器、不连 MySQL）
 *
 * 这里要验的是**映射本身**（异常 → 状态码 + 外壳），不是装配（装配由各模块的 IT 覆盖：
 * 模块测试上下文通过自动装配拿到本 advice）。standalone 模式毫秒级、无外部依赖，
 * 因此可以放心把"框架会抛的每一种异常"都点一遍——那正是最容易漏的部分。
 */
class ApiExceptionAdviceTest {

    private val mockMvc: MockMvc = MockMvcBuilders
        .standaloneSetup(AdviceProbeController())
        .setControllerAdvice(ApiExceptionAdvice())
        .build()

    @Test
    fun `业务异常用自带的错误码、状态码与文案`() {
        mockMvc.get("/probe/biz") {}.andExpect {
            // 业务"不存在"是 400（不是 404）：404 在本目录里只表示"路径没有对应端点"
            status { isBadRequest() }
            jsonPath("$.code") { value(ErrorCode.EMPLOYEE_NOT_FOUND.code) }
            jsonPath("$.data") { value(null) }
            jsonPath("$.msg") { value("员工不存在：100000199999") }
        }
    }

    @Test
    fun `业务异常可以携带结构化明细（进 data）`() {
        mockMvc.get("/probe/biz-with-data") {}.andExpect {
            // 业务"冲突"同样是 400：要提示什么由 code/data 决定，不靠状态码区分
            status { isBadRequest() }
            jsonPath("$.code") { value(ErrorCode.CALENDAR_OVERRIDE_CONFLICT.code) }
            jsonPath("$.data.conflicts[0]") { value("2026-10-01") }
        }
    }

    @Test
    fun `通用不变量违例是 400 加 90008（不是 409）`() {
        mockMvc.get("/probe/invariant") {}.andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value(ErrorCode.INVARIANT_VIOLATED.code) }
            jsonPath("$.msg") { value("员工已离职，不能改档（离职是终止态）") }
        }
    }

    @Test
    fun `缺租户上下文是 400 加 90007`() {
        mockMvc.get("/probe/tenant-missing") {}.andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value(ErrorCode.TENANT_CONTEXT_MISSING.code) }
        }
    }

    @Test
    fun `请求体校验失败带字段级明细`() {
        mockMvc.post("/probe/body") {
            contentType = MediaType.APPLICATION_JSON
            content = """{"name":""}"""
        }.andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value(ErrorCode.PARAM_INVALID.code) }
            jsonPath("$.data.fieldErrors.name") { exists() }
        }
    }

    /**
     * 参数级约束（`@Validated` + `@Positive`）抛的是 `ConstraintViolationException`，
     * **不是**请求体那个异常。漏掉它就会被兜底 handler 吞成 500——实测踩过。
     */
    @Test
    fun `参数级约束失败也是 400 而不是 500`() {
        mockMvc.get("/probe/constraint") {}.andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value(ErrorCode.PARAM_INVALID.code) }
        }
    }

    /** 缺必需查询参数走的是 `MissingServletRequestParameterException`，也必须 400。 */
    @Test
    fun `缺必需查询参数是 400 而不是 500`() {
        mockMvc.get("/probe/missing-param") {}.andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value(ErrorCode.PARAM_INVALID.code) }
        }
    }

    @Test
    fun `请求体不可解析是 400 加 90002`() {
        mockMvc.post("/probe/body") {
            contentType = MediaType.APPLICATION_JSON
            content = """{"name":"""
        }.andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value(ErrorCode.REQUEST_BODY_UNREADABLE.code) }
        }
    }

    @Test
    fun `非法参数是 400 加 90003 并保留异常文案`() {
        mockMvc.get("/probe/illegal") {}.andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value(ErrorCode.ILLEGAL_ARGUMENT.code) }
            jsonPath("$.msg") { value("日期区间不合法") }
        }
    }

    /**
     * 越权是 403，**不是 500**。
     *
     * `@PreAuthorize` 的拒绝在方法拦截器里抛出，先落到本 advice；
     * 没有显式分支时它会被兜底 handler 当成未预期异常（实测：无权限账号访问受保护端点得到 500）。
     */
    @Test
    fun `越权访问是 403 加 10002 而不是 500`() {
        mockMvc.get("/probe/denied") {}.andExpect {
            status { isForbidden() }
            jsonPath("$.code") { value(ErrorCode.ACCESS_DENIED.code) }
        }
    }

    @Test
    fun `认证异常是 401 加 10001`() {
        mockMvc.get("/probe/unauthenticated") {}.andExpect {
            status { isUnauthorized() }
            jsonPath("$.code") { value(ErrorCode.UNAUTHENTICATED.code) }
        }
    }

    @Test
    fun `并发写冲突与数据完整性冲突都是 400 加 90009`() {
        mockMvc.get("/probe/optimistic") {}.andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value(ErrorCode.OPTIMISTIC_LOCK_CONFLICT.code) }
        }
        mockMvc.get("/probe/integrity") {}.andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value(ErrorCode.OPTIMISTIC_LOCK_CONFLICT.code) }
        }
    }

    /**
     * 兜底：**对外只有一句话**，不泄露内部细节（异常原文里有表名、类名、路径）。
     * 同时它必须是 500 —— 走到这里说明是没预料到的故障。
     */
    @Test
    fun `未预期异常是 500 且不泄露内部细节`() {
        val body = mockMvc.get("/probe/unexpected") {}.andExpect {
            status { isInternalServerError() }
            jsonPath("$.code") { value(ErrorCode.SYSTEM_ERROR.code) }
            jsonPath("$.data") { value(null) }
        }.andReturn().response.contentAsString

        assertEquals(
            false,
            body.contains("t_secret_table") || body.contains("NullPointerException"),
            "500 的响应体不得包含内部细节（SQL/类名/堆栈），实际：$body",
        )
    }

    /**
     * 外壳的键名与顺序是**契约**：`code` / `data` / `msg` 三个键一个不多一个不少。
     *
     * 这条用例的价值在于挡住"顺手加个字段"或"改键名"的改动——
     * 前端与 SDK 是按这三个键解析的，多一个 `timestamp` 就意味着多一份解析分支。
     */
    @Test
    fun `外壳只有 code data msg 三个键`() {
        val body = mockMvc.get("/probe/biz") {}.andReturn().response.contentAsString
        val keys = Regex("\"([a-zA-Z]+)\"\\s*:").findAll(body).map { it.groupValues[1] }.toSet()
        assertEquals(setOf("code", "data", "msg"), keys, "实际响应体：$body")
    }

    /**
     * **状态码归类规则的守卫**：六个"协议码"各自唯一、`code` 就等于状态码；
     * 其余业务码只有两类——一律 400，以及显式登记的可重试例外（当前唯一：`60011`/503）。
     *
     * 这条用例把规则本身钉住——否则下次有人"顺手"加一个 404/409 的业务码、
     * 或再加一个 401/503，前端那条唯一的判定路径就又裂开了，而且不会有任何用例报红。
     *
     * **为什么 `60011` 是例外**：`ATTENDANCE_SOURCE_UNAVAILABLE` 表示上游依据（校历／学籍来源）
     * 暂时不可读、调用方应重试；`400/403` 表达不了 retry 语义。该码在 D2 冻结合同
     * （`docs/api/attendance-d2-draft.md`）与前端重试分支中已按 `503` 消费，故保留。
     * 白名单在这里**精确断言为 `{60011}`**：新增任何非 400 业务码都必须同时改合同、
     * 前端重试语义和本用例，不允许靠"放宽断言"扩散。
     */
    @Test
    fun `六个协议码各自唯一且 code 等于状态码其余业务码一律 400`() {
        val protocolCodes = ErrorCode.entries.filter { it.isProtocolCode }
        // ① 恰好六个：401 / 403 / 404 / 405 / 415 / 500
        assertEquals(listOf(401, 403, 404, 405, 415, 500), protocolCodes.map { it.code }.sorted())
        // ② 每个状态码只出现一次（不再有"四个 401"这种）
        assertEquals(
            protocolCodes.size,
            protocolCodes.map { it.httpStatus }.toSet().size,
            "同一个状态码下有多个协议码：${protocolCodes.map { "${it.name}=${it.code}" }}",
        )
        // ③ 除协议码外，非 400 业务码只允许显式登记的可重试例外（当前仅 60011/503）
        val retryableExceptions = ErrorCode.entries.filterNot { it.isProtocolCode }.filter { it.httpStatus != 400 }
        assertEquals(
            setOf(60011),
            retryableExceptions.map { it.code }.toSet(),
            "非 400 业务码只允许显式登记的可重试例外；当前白名单精确为 {60011}，实际：${retryableExceptions.map { "${it.name}=${it.code}/${it.httpStatus}" }}",
        )
        assertEquals(
            emptyList(),
            retryableExceptions.filter { it.httpStatus != 503 }.map { "${it.name}=${it.httpStatus}" },
            "60011 的语义是上游依据不可用且可重试，状态码必须是 503",
        )
        // ④ 其余全部是 400 业务码，且不与协议码撞号
        val business = ErrorCode.entries.filterNot { it.isProtocolCode }
        assertEquals(
            emptyList(),
            business.filter { it.httpStatus != 400 && it.code != 60011 }.map { "${it.name}=${it.httpStatus}" },
            "除 60011 外的业务码必须一律 400",
        )
        assertEquals(emptyList(), business.filter { it.code in setOf(400, 401, 403, 404, 405, 415, 500) }.map { it.name })
    }

    /** 成功外壳（控制器直接返回 `ApiResponse.ok(...)`，不经过 advice）也要满足同一契约。 */
    @Test
    fun `成功响应是 code 0 且载荷在 data 里`() {
        mockMvc.get("/probe/ok") {}.andExpect {
            status { isOk() }
            jsonPath("$.code") { value(ApiResponse.SUCCESS_CODE) }
            jsonPath("$.msg") { value(ApiResponse.SUCCESS_MSG) }
            jsonPath("$.data.name") { value("张三") }
        }
    }

    @Test
    fun `登录失败异常按 Accept-Language 返回对应语言文案`() {
        mockMvc.get("/probe/auth-failed") {
            header("Accept-Language", "zh-CN")
        }.andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value(ErrorCode.AUTHENTICATION_FAILED.code) }
            jsonPath("$.msg") { value("手机号或口令不正确，或账号已被禁用") }
        }

        mockMvc.get("/probe/auth-failed") {
            header("Accept-Language", "en-US")
        }.andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value(ErrorCode.AUTHENTICATION_FAILED.code) }
            jsonPath("$.msg") { value("Invalid phone number or password, or the account is disabled") }
        }

        mockMvc.get("/probe/auth-failed") {
            header("Accept-Language", "ko-KR,ko;q=0.9,en-US;q=0.8")
        }.andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value(ErrorCode.AUTHENTICATION_FAILED.code) }
            jsonPath("$.msg") { value("휴대폰 번호 또는 비밀번호가 올바르지 않거나 계정이 비활성화되었습니다") }
        }
    }

    @Test
    fun `英文环境下带参数业务异常、不变量异常、参数校验和协议异常均返回英文`() {
        mockMvc.get("/probe/biz-keyed") {
            header("Accept-Language", "en-US")
        }.andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value(ErrorCode.EMPLOYEE_NOT_FOUND.code) }
            jsonPath("$.msg") { value("Employee not found: 100000199999") }
        }

        mockMvc.get("/probe/biz") {
            header("Accept-Language", "en-US")
        }.andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value(ErrorCode.EMPLOYEE_NOT_FOUND.code) }
            jsonPath("$.msg") { value("Employee not found") }
        }

        mockMvc.get("/probe/invariant-keyed") {
            header("Accept-Language", "en-US")
        }.andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value(ErrorCode.INVARIANT_VIOLATED.code) }
            jsonPath("$.msg") { value("Phone number cannot be blank") }
        }

        mockMvc.get("/probe/missing-param") {
            header("Accept-Language", "en-US")
        }.andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value(ErrorCode.PARAM_INVALID.code) }
            jsonPath("$.msg") { value("Missing required parameter: count") }
        }

        mockMvc.post("/probe/body") {
            header("Accept-Language", "en-US")
            contentType = MediaType.APPLICATION_JSON
            content = """{"name":""}"""
        }.andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value(ErrorCode.PARAM_INVALID.code) }
            jsonPath("$.msg") { value(org.hamcrest.Matchers.startsWith("Parameter validation failed: ")) }
        }

        mockMvc.get("/probe/denied") {
            header("Accept-Language", "ko-KR")
        }.andExpect {
            status { isForbidden() }
            jsonPath("$.code") { value(ErrorCode.ACCESS_DENIED.code) }
            jsonPath("$.msg") { value("권한이 없습니다: 이 작업을 수행할 권한 코드가 없습니다") }
        }

        mockMvc.get("/probe/unexpected") {
            header("Accept-Language", "en-US")
        }.andExpect {
            status { isInternalServerError() }
            jsonPath("$.code") { value(ErrorCode.SYSTEM_ERROR.code) }
            jsonPath("$.msg") { value("Internal server error: please try again later or contact the administrator") }
        }
    }
}

/**
 * 探针控制器：**每个端点只做一件事——抛出目标异常**。
 *
 * 刻意不写业务逻辑：这里验的是映射表，业务语义由各模块自己的 IT 覆盖。
 */
@Validated
@RestController
@RequestMapping("/probe")
class AdviceProbeController {

    /**
     * 请求体探针：**刻意用带默认值的普通类**而不是 data class。
     *
     * standalone MockMvc 的 Jackson 转换器没有 Kotlin 模块，data class（无默认构造）会在
     * 反序列化阶段就失败 ⇒ 得到 `90002`（请求体不可解析）而不是 `90001`（校验失败），
     * 那样这条用例就测不到它想测的东西了。
     */
    class ProbeBody {
        @jakarta.validation.constraints.NotBlank
        var name: String = ""
    }

    @GetMapping("/ok")
    fun ok(): ApiResponse<Map<String, String>> = ApiResponse.ok(mapOf("name" to "张三"))

    @GetMapping("/biz")
    fun biz(): Nothing = throw BizException(ErrorCode.EMPLOYEE_NOT_FOUND, "员工不存在：100000199999")

    @GetMapping("/biz-keyed")
    fun bizKeyed(): Nothing = throw BizException(
        errorCode = ErrorCode.EMPLOYEE_NOT_FOUND,
        message = "员工不存在：100000199999",
        messageKey = "error.employee_not_found.detail",
        messageArgs = arrayOf(100000199999L),
    )

    @GetMapping("/auth-failed")
    fun authFailed(): Nothing = throw BizException(ErrorCode.AUTHENTICATION_FAILED)

    @GetMapping("/invariant-keyed")
    fun invariantKeyed(): Nothing = throw InvariantViolationException("手机号不能为空", "domain.phone.blank")

    @GetMapping("/biz-with-data")
    fun bizWithData(): Nothing = throw BizException(
        ErrorCode.CALENDAR_OVERRIDE_CONFLICT,
        data = mapOf("conflicts" to listOf("2026-10-01")),
    )

    @GetMapping("/invariant")
    fun invariant(): Nothing = throw InvariantViolationException("员工已离职，不能改档（离职是终止态）")

    @GetMapping("/tenant-missing")
    fun tenantMissing(): Nothing = throw TenantContextMissingException("缺少租户上下文，无法路由租户表 t_org_node")

    @PostMapping("/body")
    fun body(@Valid @RequestBody body: ProbeBody): Nothing = throw IllegalStateException("不应到达")

    /**
     * 参数级约束：**直接抛** `ConstraintViolationException`。
     *
     * 不靠 `@Validated` 的 AOP 代理：standalone MockMvc 不起代理，`@Positive` 根本不会被触发。
     * 这里验的是"这个异常类型映射成什么"，那才是本用例的目的。
     */
    @GetMapping("/constraint")
    fun constraint(): Nothing = throw ConstraintViolationException(
        "hello.count: 必须是正数",
        emptySet(),
    )

    /**
     * 缺必需查询参数（绑定失败）⇒ 400，不是 500。
     *
     * 参数名**显式写在注解里**：standalone MockMvc 的类路径上没有 `kotlin-reflect`，
     * 靠反射拿不到 Kotlin 参数名（生产装配里有，所以上下文里的控制器不必这么写）。
     */
    @GetMapping("/missing-param")
    fun missingParam(@RequestParam("count") count: Int): Nothing = throw IllegalStateException("不应到达")

    @GetMapping("/illegal")
    fun illegal(): Nothing = throw IllegalArgumentException("日期区间不合法")

    @GetMapping("/denied")
    fun denied(): Nothing = throw AccessDeniedException("没有 staff:employee:manage")

    @GetMapping("/unauthenticated")
    fun unauthenticated(): Nothing = throw object : AuthenticationException("凭据无效") {}

    @GetMapping("/optimistic")
    fun optimistic(): Nothing = throw OptimisticLockingFailureException("版本冲突")

    @GetMapping("/integrity")
    fun integrity(): Nothing = throw DataIntegrityViolationException("Duplicate entry for key 'uk_phone' on t_secret_table'")

    @GetMapping("/unexpected")
    fun unexpected(): Nothing = throw NullPointerException("cannot read field of t_secret_table row")
}
