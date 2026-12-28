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

        /** 解析标准 ip2region 五段格式 `国家|区域|省份|城市|ISP`。 */
        fun parseRaw(raw: String?): IpRegion {
            if (raw.isNullOrBlank()) return UNKNOWN
            val parts = raw.split('|')
            if (parts.size < 5) return UNKNOWN
            fun clean(index: Int): String? = parts[index].trim().takeIf { it.isNotEmpty() && it != "0" }
            return IpRegion(
                country = clean(0),
                province = clean(2),
                city = clean(3),
                isp = clean(4),
            )
        }
    }
}

/** 访问日志权限码常量（三段小写，与 `AccessLogResourceCatalog` 保持唯一事实源）。 */
object AccessLogPermissions {
    /** 运营平台查看全量访问日志与全局分析。 */
    const val PLATFORM_READ: String = "platform:access-log:read"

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
    val durationMs: Int,
    val responseBytes: Long = 0,
    val isSlow: Boolean = false,
)
