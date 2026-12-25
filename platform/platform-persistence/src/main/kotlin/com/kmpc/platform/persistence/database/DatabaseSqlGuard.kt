package com.kmpc.platform.persistence.database

import com.alibaba.druid.DbType
import com.alibaba.druid.sql.SQLUtils
import com.alibaba.druid.sql.ast.expr.SQLIdentifierExpr
import com.alibaba.druid.sql.ast.expr.SQLMethodInvokeExpr
import com.alibaba.druid.sql.ast.statement.SQLDeleteStatement
import com.alibaba.druid.sql.ast.statement.SQLExprTableSource
import com.alibaba.druid.sql.ast.statement.SQLInsertStatement
import com.alibaba.druid.sql.ast.statement.SQLSelectStatement
import com.alibaba.druid.sql.ast.statement.SQLUpdateStatement
import com.alibaba.druid.sql.ast.statement.SQLWithSubqueryClause
import com.alibaba.druid.sql.visitor.SQLASTVisitorAdapter
import org.springframework.util.ConcurrentLruCache
import java.sql.SQLException
import java.util.Locale

internal class DatabaseSqlGuard(private val tablePrefix: String) {
    private val allowedSql = ConcurrentLruCache<String, Unit>(2048, ::validate)

    fun check(sql: String) {
        allowedSql.get(sql)
    }

    private fun validate(sql: String) {
        if ("/*!" in sql) throw SQLException("业务 SQL 禁止使用 MySQL 可执行注释")
        val withoutLock = if (sql.trimStart().startsWith("select", ignoreCase = true)) {
            sql.replace(TRAILING_LOCK, "")
        } else {
            sql
        }
        val statement = SQLUtils.parseStatements(withoutLock, DbType.mysql).singleOrNull()
        if (statement !is SQLSelectStatement && statement !is SQLInsertStatement &&
            statement !is SQLUpdateStatement && statement !is SQLDeleteStatement
        ) {
            throw SQLException("业务数据源只允许单条查询或 DML")
        }

        val cteNames = mutableSetOf<String>()
        val tables = mutableListOf<SQLExprTableSource>()
        val visitor = object : SQLASTVisitorAdapter() {
            override fun visit(entry: SQLWithSubqueryClause.Entry): Boolean {
                cteNames += normalize(entry.alias)
                return true
            }

            override fun visit(table: SQLExprTableSource): Boolean {
                tables += table
                return true
            }

            override fun visit(function: SQLMethodInvokeExpr): Boolean {
                if (function.owner != null) throw SQLException("业务 SQL 禁止访问限定数据库的函数")
                return true
            }
        }
        statement.accept(visitor)
        val deleteAlias = if (statement is SQLDeleteStatement && (statement.from != null || statement.using != null)) {
            statement.from?.accept(visitor)
            statement.using?.accept(visitor)
            statement.exprTableSource
        } else {
            null
        }

        val aliases = tables.filter { it !== deleteAlias }.mapNotNull { it.alias?.let(::normalize) }.toSet()
        tables.forEach { table ->
            val name = (table.expr as? SQLIdentifierExpr)?.name?.let(::normalize)
                ?: throw SQLException("业务 SQL 只能访问当前库内的表")
            val validAlias = table === deleteAlias && name in aliases
            val validCte = name in cteNames && !name.startsWith("p_") && !name.startsWith("t_")
            if (!validAlias && !validCte && name != "dual" && !name.startsWith(tablePrefix)) {
                throw SQLException("业务 SQL 访问了不属于当前持久化单元的表 $name")
            }
        }
    }

    private companion object {
        val TRAILING_LOCK = Regex("""(?i)\s+for\s+(?:update|share)(?:\s+of\s+[a-z0-9_`, ]+)?(?:\s+(?:nowait|skip\s+locked))?\s*$""")

        fun normalize(identifier: String): String = identifier.trim('`').lowercase(Locale.ROOT)
    }
}
