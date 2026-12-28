package com.kmpc.accesslog.api

import com.kmpc.accesslog.application.port.AccessLogPageResult
import com.kmpc.accesslog.domain.AccessLogEntry
import java.time.Instant

data class AccessLogItemDto(
    val id: String?,
    val requestId: String,
    val occurredAt: Instant,
    val clientIp: String,
    val country: String?,
    val province: String?,
    val city: String?,
    val isp: String?,
    val accessScope: String,
    val accountId: String?,
    val employeeId: String?,
    val employeeName: String?,
    val platformAdmin: Boolean,
    val requestedTenantId: String?,
    val resolvedTenantId: String?,
    val campusId: String?,
    val httpMethod: String,
    val host: String?,
    val requestUri: String,
    val routePattern: String?,
    val queryParams: String?,
    val requestBody: String?,
    val requestBytes: Long,
    val userAgent: String?,
    val clientType: String,
    val referer: String?,
    val httpStatus: Int,
    val errorCode: String?,
    val exceptionClass: String?,
    val durationMs: Int,
    val responseBytes: Long,
    val isSlow: Boolean,
) {
    companion object {
        fun from(entry: AccessLogEntry): AccessLogItemDto = AccessLogItemDto(
            id = entry.id?.toString(),
            requestId = entry.requestId,
            occurredAt = entry.occurredAt,
            clientIp = entry.clientIp,
            country = entry.region.country,
            province = entry.region.province,
            city = entry.region.city,
            isp = entry.region.isp,
            accessScope = entry.accessScope.name,
            accountId = entry.accountId?.toString(),
            employeeId = entry.employeeId?.toString(),
            employeeName = entry.employeeName,
            platformAdmin = entry.platformAdmin,
            requestedTenantId = entry.requestedTenantId,
            resolvedTenantId = entry.resolvedTenantId?.toString(),
            campusId = entry.campusId?.toString(),
            httpMethod = entry.httpMethod,
            host = entry.host,
            requestUri = entry.requestUri,
            routePattern = entry.routePattern,
            queryParams = entry.queryParams,
            requestBody = entry.requestBody,
            requestBytes = entry.requestBytes,
            userAgent = entry.userAgent,
            clientType = entry.clientType.name,
            referer = entry.referer,
            httpStatus = entry.httpStatus,
            errorCode = entry.errorCode,
            exceptionClass = entry.exceptionClass,
            durationMs = entry.durationMs,
            responseBytes = entry.responseBytes,
            isSlow = entry.isSlow,
        )
    }
}

data class AccessLogPageDto(
    val items: List<AccessLogItemDto>,
    val total: Long,
    val page: Int,
    val size: Int,
) {
    companion object {
        fun from(result: AccessLogPageResult): AccessLogPageDto = AccessLogPageDto(
            items = result.items.map(AccessLogItemDto::from),
            total = result.total,
            page = result.page,
            size = result.size,
        )
    }
}
