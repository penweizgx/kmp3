package com.kmpc.contracts.security

/**
 * 访问日志跨过滤器/拦截器/异常处理器的 `HttpServletRequest` 属性键常量。
 *
 * `JwtAuthenticationFilter` 与 `CampusConfiguration` 会在请求结束前清空 `SecurityContextHolder`、
 * `TenantContext` 与 `CampusContext`，且部分安全拒绝（401/403）会提前中断过滤器链。
 * 通过请求属性将上下文快照传递给最外层访问日志过滤器，保证零耦合且不丢失任何拒绝事件。
 */
object AccessLogAttributes {
    const val REQUEST_ID: String = "kmpc.accessLog.requestId"
    const val ACCOUNT_ID: String = "kmpc.accessLog.accountId"
    const val EMPLOYEE_ID: String = "kmpc.accessLog.employeeId"
    const val EMPLOYEE_NAME: String = "kmpc.accessLog.employeeName"
    const val PLATFORM_ADMIN: String = "kmpc.accessLog.platformAdmin"
    const val RESOLVED_TENANT_ID: String = "kmpc.accessLog.resolvedTenantId"
    const val CAMPUS_ID: String = "kmpc.accessLog.campusId"
    const val ERROR_CODE: String = "kmpc.accessLog.errorCode"
    const val EXCEPTION_CLASS: String = "kmpc.accessLog.exceptionClass"
    const val EXCEPTION_MESSAGE: String = "kmpc.accessLog.exceptionMessage"
    const val EXCEPTION_STACK: String = "kmpc.accessLog.exceptionStack"
}
