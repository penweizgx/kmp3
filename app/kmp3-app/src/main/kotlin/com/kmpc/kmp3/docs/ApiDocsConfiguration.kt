package com.kmpc.kmp3.docs

import io.swagger.v3.oas.models.Components
import io.swagger.v3.oas.models.OpenAPI
import io.swagger.v3.oas.models.info.Info
import io.swagger.v3.oas.models.media.StringSchema
import io.swagger.v3.oas.models.parameters.Parameter
import io.swagger.v3.oas.models.security.SecurityRequirement
import io.swagger.v3.oas.models.security.SecurityScheme
import org.slf4j.LoggerFactory
import org.springdoc.core.customizers.OperationCustomizer
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.ApplicationRunner
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/**
 * OpenAPI 规范的**中心化**描述（组合根，仅本模块依赖 springdoc，见根构建的依赖禁令）。
 *
 * ## 为什么只在这里描述，而不给 42 个端点逐个加注解
 *
 * 端点分散在五个上下文模块里，`@Operation`/`@Schema` 这类注解一旦进上下文，就把
 * "HTTP 契约怎么描述"变成上下文的编译期依赖（注解会顺着 DTO 往领域边界扩散），
 * 而 DTO 本身已经能生成出可用的 schema（字段名、类型、必填性来自 `@field:NotBlank` 等校验注解）。
 * 真正缺的是**每个请求都要带、但任何 DTO 都不会体现**的东西——也就是下面这两项。
 *
 * ## 这份配置补的是"文档里最容易漏、漏了调试必踩"的两件事
 *
 * 1. **`Authorization: Bearer <accessToken>`**：没有它，Swagger UI 的 "Try it out" 全是 401；
 * 2. **`X-Tenant-Id` 请求头**：2026-09-18 的认证模型切换后，租户**不在令牌里**，
 *    而是逐请求由该请求头 + 服务端校验"该账号在本租户有有效员工关系"决定。
 *    不声明它，租户级端点在调试台上会以 `400 tenantContextMissing` 或 `403 TENANT_ACCESS_DENIED` 收场，
 *    而调用方从文档里看不出为什么——这是实测中真实卡住过的一步。
 *
 * 声明为**可选**参数并在此说明规则，而不是按路径判断"哪些端点该带"：
 * 平台级端点（`/api/auth` 的全部子路径、`/api/onboarding`、`/api/tenants`）**必须不带**租户头，
 * 而按路径推断这件事要么复制一份路由表（迟早漂移），要么依赖 controller 的包名（`/api/auth` 下的
 * 登录注册与 `/api/identity/me` 同包但规则不同）——两种都比一句准确的说明更脆。
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = ["kmpc.api-docs.enabled"], havingValue = "true")
class ApiDocsConfiguration {

    @Bean
    fun kmp3OpenApi(
        @Value("\${spring.application.name:kmp3}") applicationName: String,
    ): OpenAPI = OpenAPI()
        .info(
            Info()
                .title("$applicationName 平台 API")
                .version("dev")
                .description(
                    """
                    模块化单体（AD-1）的对外契约。**所有端点都需要先登录**（`/api/auth/**` 除外）。

                    ## 两步才能调通一个租户级端点
                    1. `POST /api/auth/login`（手机号 + 口令）→ 拿 `accessToken`；
                    2. 每个租户级请求带上 `Authorization: Bearer <token>` **和** `X-Tenant-Id: <7 位租户 id>`。

                    租户**不在令牌里**（2026-09-18 起）：令牌载荷只有 `sub`/`jti`/`typ`/`iat`/`exp`，
                    服务端按请求头逐请求校验"该账号在本租户有有效员工关系"，通过才建立租户上下文。
                    因此**换租户不用重新登录**，而**撤角色、员工离职立刻生效**。

                    平台级端点（`POST /api/onboarding`、`/api/tenants*`）**不要**带 `X-Tenant-Id`。

                    ## 权限
                    权限码来自**员工持有的角色**（账号本身没有任何权限），逐请求现算。
                    因此"403 而不是 401"意味着已认证但该租户里没有对应权限码。
                    """.trimIndent(),
                ),
        )
        .components(
            Components()
                .addSecuritySchemes(
                    BEARER_SCHEME,
                    SecurityScheme()
                        .type(SecurityScheme.Type.HTTP)
                        .scheme("bearer")
                        .bearerFormat("JWT")
                        .description("`POST /api/auth/login` 返回的 accessToken（15 分钟有效，过期用 /api/auth/refresh 换新）"),
                )
                .addParameters(TENANT_HEADER, tenantHeaderParameter()),
        )
        .addSecurityItem(SecurityRequirement().addList(BEARER_SCHEME))

    /**
     * 给**每个**操作补上 `X-Tenant-Id` 参数（引用 components 里的定义，避免 42 份重复描述）。
     *
     * 它声明为可选：平台级端点带上它会被拒（"创建租户不该在某个租户上下文里发生"）。
     * 是否该带由上面的说明回答，不由文档工具猜。
     */
    @Bean
    fun tenantHeaderOperationCustomizer(): OperationCustomizer = OperationCustomizer { operation, _ ->
        val alreadyDeclared = operation.parameters?.any { it.name == TENANT_HEADER || it.`$ref` == TENANT_HEADER_REF }
        if (alreadyDeclared != true) {
            operation.addParametersItem(Parameter().`$ref`(TENANT_HEADER_REF))
        }
        operation
    }

    /**
     * 打开调试台时**打一条 WARN**（与 `verification.mode=mock`、`permissive-enrollment` 同一处置方式）。
     *
     * 理由：这是"启动后行为不同、但日志里毫无痕迹"的那类开关——出错时（例如生产被误开）
     * 只能靠猜。WARN 里写清暴露面与关闭方式，让日志自己回答"为什么 /v3/api-docs 能匿名访问"。
     */
    @Bean
    fun apiDocsExposureWarning(
        @Value("\${kmpc.api-docs.enabled:false}") enabled: Boolean,
    ): ApplicationRunner = ApplicationRunner {
        if (enabled) {
            log.warn(
                "API 文档调试台已开启：/swagger-ui/index.html 与 /v3/api-docs 现在**匿名可访问**，" +
                    "它们会列出全部端点、参数与错误体形状。仅限开发/联调；生产请去掉 --kmpc.api-docs.enabled=true。",
            )
        }
    }

    private fun tenantHeaderParameter(): Parameter = Parameter()
        .name(TENANT_HEADER)
        .`in`("header")
        .required(false)
        .schema(StringSchema().example(1000001L))
        .description(
            "租户 id（7 位，如 1000001）。**租户级端点必填**；" +
                "平台级端点（/api/auth/**、/api/onboarding*、/api/tenants*）不要带。" +
                "不带而访问租户级端点 → 400 tenantContextMissing；" +
                "带了但该账号在本租户没有有效员工关系 → 403 TENANT_ACCESS_DENIED。",
        )

    private companion object {
        const val BEARER_SCHEME = "bearerAuth"
        const val TENANT_HEADER = "X-Tenant-Id"
        const val TENANT_HEADER_REF = "#/components/parameters/$TENANT_HEADER"
    }

    private val log = LoggerFactory.getLogger(javaClass)
}
