package com.kmpc.platform.persistence.tenant

import org.hibernate.resource.jdbc.spi.StatementInspector

/**
 * Hibernate StatementInspector 入口。
 *
 * 拦截 Hibernate 生成的最终 SQL（JPQL/HQL 与原生 SQL 都会经过此处），
 * 交给 [DruidTenantSqlRewriter] 做 Druid AST 级租户表名改写，再返回给 JDBC 执行。
 *
 * 在 `application.properties` / `application.yml` 中启用：
 * ```
 * spring.jpa.properties.hibernate.session_factory.statement_inspector=com.kmpc.platform.persistence.tenant.DruidTenantStatementInspector
 * ```
 */
class DruidTenantStatementInspector : StatementInspector {

    override fun inspect(sql: String): String {
        return rewriter.rewrite(sql)
    }

    companion object {
        private val rewriter = DruidTenantSqlRewriter(
            tenantIdProvider = { TenantContext.current() },
            routingSuppressed = { TenantContext.isRoutingSuppressed() },
        )
    }
}
