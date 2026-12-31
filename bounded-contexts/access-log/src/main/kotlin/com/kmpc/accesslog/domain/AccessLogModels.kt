package com.kmpc.accesslog.domain

import java.time.Instant

/** 访问日志上下文层级。 */
enum class AccessScope {
    PLATFORM,
    TENANT,
    CAMPUS,
    ANONYMOUS,
}

/** 客户端类型识别结果。 */
enum class ClientType {
    WEB,
    MOBILE_H5,
    WECHAT_MINI,
    BOT,
    OTHER,
}

/** ip2region 离线解析结果。 */
data class IpRegion(
    val country: String? = null,
    val province: String? = null,
    val city: String? = null,
    val isp: String? = null,
) {
    companion object {
        val UNKNOWN = IpRegion()
        val INTERNAL = IpRegion(country = "内网IP", province = "内网IP", city = "内网IP", isp = "内网IP")

        /**
         * 兼容解析新旧两版 ip2region 五段格式：
         * - 新版 `ip2region_v4.xdb`：`国家|省份|城市|ISP|ISO国家码`（如 `中国|四川省|成都市|电信|CN`）
         * - 旧版 `ip2region.xdb`：`国家|区域(0)|省份|城市|ISP`（如 `中国|0|江苏省|南京市|电信`）
         */
        fun parseRaw(raw: String?): IpRegion {
            if (raw.isNullOrBlank()) return UNKNOWN
            val parts = raw.split('|')
            if (parts.size < 4) return UNKNOWN
            fun clean(index: Int): String? =
                parts.getOrNull(index)?.trim()?.takeIf { it.isNotEmpty() && it != "0" }

            val fifth = parts.getOrNull(4)?.trim().orEmpty()
            val second = parts.getOrNull(1)?.trim().orEmpty()
            val isV4Schema = ISO_COUNTRY_CODE.matches(fifth) || (second.isNotEmpty() && second != "0")

            return if (isV4Schema) {
                IpRegion(
                    country = clean(0),
                    province = clean(1),
                    city = clean(2),
                    isp = clean(3),
                )
            } else {
                IpRegion(
                    country = clean(0),
                    province = clean(2),
                    city = clean(3),
                    isp = clean(4),
                )
            }
        }

        private val ISO_COUNTRY_CODE = Regex("^[A-Z]{2}$")
    }
}

/** 访问日志权限码常量（三段小写，与 `AccessLogResourceCatalog` 保持唯一事实源）。 */
object AccessLogPermissions {
    /** 运营平台查看全量访问日志与全局分析。 */
    const val PLATFORM_READ: String = "platform:access-log:read"

    /** 运营平台将异常日志转为 GitHub Issue 或独立提交问题反馈。 */
    const val PLATFORM_ISSUE_CREATE: String = "platform:access-log:issue-create"

    /** 租户侧访问日志入口权（端点 `@PreAuthorize` 消费点）。 */
    const val TENANT_RECORD_READ: String = "access-log:record:read"

    /** 租户总部查看全租户（含所有校区及租户级）范围资格。 */
    const val SCOPE_TENANT: String = "access-log:scope:tenant"

    /** 校区管理员查看本校区范围资格。 */
    const val SCOPE_CAMPUS: String = "access-log:scope:campus"
}

/** 待落库或已持久化的访问日志记录。 */
data class AccessLogEntry(
    val id: Long? = null,
    val requestId: String,
    val occurredAt: Instant,
    val clientIp: String,
    val region: IpRegion,
    val accessScope: AccessScope,
    val accountId: Long? = null,
    val employeeId: Long? = null,
    val employeeName: String? = null,
    val platformAdmin: Boolean = false,
    val requestedTenantId: String? = null,
    val resolvedTenantId: Long? = null,
    val campusId: Long? = null,
    val httpMethod: String,
    val host: String? = null,
    val requestUri: String,
    val routePattern: String? = null,
    val queryParams: String? = null,
    val requestBody: String? = null,
    val requestBytes: Long = 0,
    val userAgent: String? = null,
    val clientType: ClientType = ClientType.OTHER,
    val referer: String? = null,
    val httpStatus: Int,
    val errorCode: String? = null,
    val exceptionClass: String? = null,
    val exceptionMessage: String? = null,
    val exceptionStack: String? = null,
    val durationMs: Int,
    val responseBytes: Long = 0,
    val isSlow: Boolean = false,
)
