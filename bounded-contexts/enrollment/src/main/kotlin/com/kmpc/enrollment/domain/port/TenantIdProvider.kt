package com.kmpc.enrollment.domain.port

/**
 * 当前租户上下文（领域层端口）。
 *
 * 与 org-structure / staffing 的同名端口同构：领域包不得依赖 Spring 与平台实现
 * （ArchUnit 的 `domainMustNotDependOnFrameworks`），因此这里只声明能力，
 * 由 `infrastructure` 用平台的 `TenantContext` 适配。
 *
 * ## 为什么学生 id 的**发号**也要它
 *
 * 学生 id 是 `租户 id(7) + 学生序号(5)` 拼出来的 12 位编号（[com.kmpc.enrollment.domain.student.StudentNumbering]），
 * 而命令体里**不带** `tenantId`——租户来自请求头 `X-Tenant-Id`（已由平台的入站边界校验过
 * 员工关系），命令体里再带一份只会给出两个可以互相矛盾的来源。
 *
 * 刻意**不**声明"建立/切换租户上下文"的能力：那是入站边界（HTTP 过滤器 / 事件监听器）的动作，
 * 领域代码拿到它就等于拿到跨租户写入的入口（与 org-structure 的取舍一致）。
 */
fun interface TenantIdProvider {

    /** 当前租户 id。 */
    fun currentTenantId(): Long
}
