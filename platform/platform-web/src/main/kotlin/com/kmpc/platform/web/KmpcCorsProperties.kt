package com.kmpc.platform.web

import org.springframework.boot.context.properties.ConfigurationProperties
import java.time.Duration

/**
 * CORS（跨域）配置：`kmpc.cors.*`（与 [com.kmpc.contracts.response.ApiResponse] 同属对外契约层）。
 * 默认允许任意来源模式（Bearer 令牌不依赖 Cookie）且 `allow-credentials=false`，二者不可同时放开；
 * 安全边界与生产配置建议见 `docs/backend/design-notes/platform-and-app.md` §1.3 与 `docs/backend/API.md` §五。
 */
@ConfigurationProperties("kmpc.cors")
class KmpcCorsProperties {

    /** 是否启用 CORS。关掉后浏览器直连会被拦，只能走同源部署或前端 dev server 代理。 */
    var enabled: Boolean = true

    /**
     * 允许的来源模式（`*` = 任意来源）。生产建议显式列出前端域名。
     *
     * 支持子域通配（`https://` + `*.example.com`），也可写完整来源（`http://localhost:5173`）。
     */
    var allowedOriginPatterns: MutableList<String> = mutableListOf("*")

    /**
     * 允许的方法。**显式列出**而不是留空：留空时 Spring 会回显请求里声明的方法，
     * 等于"任何方法都放行"，写错方法名（比如 `DELETE` 打错）也不会有人告诉你。
     */
    var allowedMethods: MutableList<String> =
        mutableListOf("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS")

    /**
     * 允许的请求头。
     *
     * **`*` 的语义是"回显客户端声明的那几个头"**（Spring 的 `CorsConfiguration.checkHeaders`），
     * 因此它比"逐个列出"更不容易踩坑：本 API 实际用到的是 `Authorization`（令牌）与
     * `X-Tenant-Id`（租户），但前端加一个自定义头（比如链路追踪 `X-Request-Id`）时，
     * 逐个列出的写法会让**预检直接 403**，而回显不会。
     *
     * ⚠️ **不要留空**：留空在 Spring 里不是"全部允许"，而是"预检带任何请求头就拒绝"。
     */
    var allowedHeaders: MutableList<String> = mutableListOf("*")

    /** 允许前端读取的响应头（响应头默认对 JS 不可见，需要读取时在这里登记）。 */
    var exposedHeaders: MutableList<String> = mutableListOf()

    /**
     * 是否允许携带凭据（Cookie、TLS 客户端证书、`Authorization` 自动附加）。
     *
     * **默认 `false`**：本 API 的令牌由前端显式放进请求头，不需要凭据模式；
     * 开启后浏览器才会带上 Cookie，而"凭据 + 通配符来源"是明确的越权风险，
     * 因此二者不能同时配置（启动即失败）。
     */
    var allowCredentials: Boolean = false

    /** 预检结果缓存时长（减少 `OPTIONS` 往返）。 */
    var maxAge: Duration = Duration.ofHours(1)
}
