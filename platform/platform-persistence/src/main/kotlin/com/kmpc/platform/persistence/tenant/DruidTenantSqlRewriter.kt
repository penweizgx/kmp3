package com.kmpc.platform.persistence.tenant

import com.alibaba.druid.DbType
import com.alibaba.druid.sql.SQLUtils
import com.alibaba.druid.sql.ast.SQLStatement
import com.alibaba.druid.sql.ast.expr.SQLIdentifierExpr
import com.alibaba.druid.sql.ast.expr.SQLPropertyExpr
import com.alibaba.druid.sql.ast.statement.SQLDeleteStatement
import com.alibaba.druid.sql.ast.statement.SQLExprTableSource
import com.alibaba.druid.sql.ast.statement.SQLInsertStatement
import com.alibaba.druid.sql.ast.statement.SQLSelectStatement
import com.alibaba.druid.sql.ast.statement.SQLUpdateStatement
import com.alibaba.druid.sql.visitor.SQLASTVisitorAdapter
import java.util.concurrent.ConcurrentHashMap

/**
 * 基于 Druid SQL Parser 的租户表名改写器。
 *
 * 使用 Druid 的 SQL 解析机制（[SQLUtils.parseStatements] + AST visitor）将 SQL 中的
 * `t_` 前缀逻辑表名改写为 `t_<table>_<tenantId>` 物理表名；`p_` 前缀全局表不改写。
 *
 * 覆盖场景：SELECT / INSERT / UPDATE / DELETE，含 JOIN、子查询、UNION、CTE。
 * 不改写：DDL（CREATE/ALTER/DROP）、系统表（information_schema 等），
 * 以及 [TenantContext.isRoutingSuppressed] 置位的受控例外通道。
 * 缺少租户上下文时命中 `t_` 表 → 快速失败 [TenantContextMissingException]。
 *
 * 注意：只有真正发生改写时才重新序列化 SQL；未改写的语句原样返回，
 * 避免解析器的格式化行为改变原始 SQL（影响 Hibernate 批处理/执行计划缓存）。
 */
class DruidTenantSqlRewriter(
    private val tenantIdProvider: () -> Long?,
    private val routingSuppressed: () -> Boolean = { false },
) {

    companion object {
        /** 租户隔离表逻辑前缀。 */
        const val TENANT_TABLE_PREFIX = "t_"

        /** 平台全局表前缀。 */
        const val PLATFORM_TABLE_PREFIX = "p_"

        /** 不参与路由的系统 schema。 */
        private val EXCLUDED_SCHEMAS = setOf(
            "information_schema", "performance_schema", "mysql", "sys"
        )

        /**
         * 已改写过的 SQL 缓存：同一逻辑 SQL 在租户固定时结果稳定。
         * key 为 `tenantId + '\u0000' + 原始 SQL`，避免不同租户串用。
         */
        private const val CACHE_MAX_SIZE = 4096

        private val rewriteCache = ConcurrentHashMap<String, String>()

        /**
         * Hibernate 给悲观锁查询追加的**锁子句**（`FOR UPDATE` / `FOR SHARE`，可带 `OF <别名>`）。
         *
         * 摘下来的原因：Hibernate 7 的 MySQL 方言会生成 `FOR UPDATE OF <别名>`（MySQL 8 支持该形态），
         * 而 Druid 1.2.23 的 MySQL 解析器只认到 `FOR UPDATE`，紧随其后的 `OF` 会被当成**新语句的开头**
         * ⇒ `ParserException: not supported.pos …, token IDENTIFIER of`。也就是说：**只要业务用
         * `LockModeType.PESSIMISTIC_WRITE`，租户改写这一步就先炸**（Phase 3.1 S2 实测到）。
         *
         * 处理方式：整段锁子句先摘掉，解析/改写完再**原样接回**——既绕开解析器缺口，
         * 又不改变锁的语义（`OF <别名>` 与 `NOWAIT`/`SKIP LOCKED` 都原样保留）。
         * 只对 `SELECT` 生效，且匹配段内不允许出现引号或分号，避免把字面量里的
         * `'… for update …'` 误当成锁子句。
         */
        private val TRAILING_LOCK_CLAUSE = Regex("""(?is)\s+for\s+(?:update|share)\b[^'";]*$""")
    }

    /**
     * 改写 SQL 中的租户表名。
     *
     * @param sql Hibernate 或 JDBC 生成的最终 SQL
     * @return 改写后的 SQL；不需要改写时返回**原 SQL 实例**
     */
    fun rewrite(sql: String): String {
        if (routingSuppressed()) return sql
        if (!mayContainTenantTable(sql)) return sql

        val tenantId = tenantIdProvider()
        val cacheKey = if (tenantId != null) "$tenantId\u0000$sql" else null
        if (cacheKey != null) {
            rewriteCache[cacheKey]?.let { return it }
        }

        // 悲观锁的 `FOR UPDATE OF <别名>` 先摘下来（见 [TRAILING_LOCK_CLAUSE]），解析完再原样接回。
        val lockClause = if (sql.trimStart().startsWith("select", ignoreCase = true)) {
            TRAILING_LOCK_CLAUSE.find(sql)
        } else {
            null
        }
        val parseTarget = if (lockClause == null) sql else sql.removeRange(lockClause.range)

        val statements: List<SQLStatement> = SQLUtils.parseStatements(parseTarget, DbType.mysql)
        val visitor = TenantTableVisitor(tenantId)

        var modified = false
        for (statement in statements) {
            if (isDml(statement)) {
                statement.accept(visitor)
                // `accept` 覆盖不到的表源要显式访问：MySQL 的**多表删除**形态
                // `DELETE a FROM t_calendar a WHERE ...` 把真实表源放在 `from` 上，
                // 而 `MySqlDeleteStatement.accept0` 只访问 `tableSource`（= 别名 `a`）。
                // 不补这一步的后果是**静默写错表**：语句原样打在模版表 t_calendar 上（0 行），
                // 租户的行原封不动，下一步插入还会撞唯一键。Phase 0.7.3 用探针实测到过。
                rewriteDeleteSources(statement, visitor)
                modified = modified || visitor.modified

                // 兜底：**漏改必须响亮失败**。形态清单不可能穷尽 Hibernate 的生成方式，
                // 而漏改的表现是"安静地打在模版表上"——比抛异常危险得多。
                // 逐条 DML 检查（而不是检查整批 SQL）：DDL 按设计不改写，
                // 把 DDL 一起检查会让 `CREATE TABLE t_x (...)` 变成误报。
                assertNoUnroutedTenantTable(SQLUtils.toSQLString(statement, DbType.mysql), tenantId)
            }
        }

        val result = if (modified) {
            val rewritten = statements.joinToString(";") { SQLUtils.toSQLString(it, DbType.mysql) }
            // 锁子句必须原样接回：改写后的 SQL 少了它就等于**悄悄降级成不加锁的读**。
            if (lockClause == null) rewritten else rewritten + lockClause.value
        } else {
            sql
        }

        if (cacheKey != null && result !== sql) {
            if (rewriteCache.size >= CACHE_MAX_SIZE) rewriteCache.clear()
            rewriteCache[cacheKey] = result
        }
        return result
    }

    /**
     * 显式改写 `SQLDeleteStatement` 上 `accept` 覆盖不到的表源。
     *
     * 只对 DELETE 补：其它语句类型的真实表源都在 `tableSource` 上（`accept` 会访问到），
     * 没有证据表明它们会被跳过，凭空给它们加路径只会增加"同一个节点被访问两次"的风险。
     * 重复访问由 [TenantTableVisitor] 的幂等守卫兜住（已带租户后缀的表名不再改写）。
     */
    private fun rewriteDeleteSources(statement: SQLStatement, visitor: TenantTableVisitor) {
        if (statement !is SQLDeleteStatement) return
        statement.from?.accept(visitor)
        statement.exprTableSource?.accept(visitor)
    }

    /**
     * 断言最终 SQL 里不再有**未改写**的租户表。
     *
     * 判据：先剥掉字符串字面量与注释（避免把 `WHERE table_name = 't_clazz'` 这类
     * 对系统表的查询误判成漏改），再找出所有 `t_` 开头的标识符；任何一个**没有**以
     * `_<tenantId>` 结尾就说明这条 DML 会被打到模版表上，立即抛出。
     *
     * 为什么用字符扫描而不是再走一遍 AST：漏改的原因正是"AST 访问没覆盖到那个节点"，
     * 用同一套遍历去检查等于用同一双眼睛看第二遍。字符串层面没有这个问题。
     */
    private fun assertNoUnroutedTenantTable(sql: String, tenantId: Long?) {
        if (tenantId == null) return // 缺上下文时已在访问器里快速失败
        val missed = findUnroutedTenantTables(sql, tenantId)
        if (missed.isNotEmpty()) {
            throw TenantRoutingMissedException(
                "以下租户表未被改写：$missed（应改写为 <表名>_$tenantId）。" +
                    "未改写的语句会原样打在**模版表**上——通常是 0 行，租户数据不受影响但也" +
                    "不会被改动，且日志里没有任何错误。请为该 SQL 形态补上改写，而不是忽略本异常。" +
                    " SQL：$sql",
            )
        }
    }

    /**
     * 找出 SQL 里**未改写**的租户表名。
     *
     * `internal` 是为了能直接单测：这是"会不会打到模版表"的判据，
     * 它判错的方向（漏判）意味着一次静默的数据错写，因此值得单独验证边界
     * （字面量、注释、反引号、已改写表名）。
     */
    internal fun findUnroutedTenantTables(sql: String, tenantId: Long): List<String> {
        val suffix = "_$tenantId"
        val stripped = stripLiteralsAndComments(sql)
        val missed = mutableListOf<String>()

        var index = stripped.indexOf(TENANT_TABLE_PREFIX)
        while (index >= 0) {
            val before = if (index == 0) ' ' else stripped[index - 1]
            if (!isIdentifierPart(before) && !isExcludedSchemaQualified(stripped, index)) {
                var cursor = index + TENANT_TABLE_PREFIX.length
                while (cursor < stripped.length && isIdentifierPart(stripped[cursor])) cursor++
                val identifier = stripped.substring(index, cursor)
                if (!identifier.endsWith(suffix)) missed += identifier
            }
            index = stripped.indexOf(TENANT_TABLE_PREFIX, index + 1)
        }
        return missed
    }

    /**
     * 判断该标识符是否被**免路由的系统 schema** 限定（`information_schema.t_tables`）。
     *
     * 这类表本来就不该改写（`isExcluded` 在 AST 侧已做同样判断），因此兜底判据必须
     * 用同一套语义，否则"查系统表"会被误判成漏改并让应用直接失败。
     * 支持反引号与点号两侧的空格：`` `information_schema` . `t_x` ``。
     */
    private fun isExcludedSchemaQualified(sql: String, identifierStart: Int): Boolean {
        var i = identifierStart - 1
        while (i >= 0 && sql[i].isWhitespace()) i--
        if (i < 0 || sql[i] != '.') return false
        i--
        while (i >= 0 && sql[i].isWhitespace()) i--
        if (i < 0) return false

        val end = i + 1
        if (sql[i] == '`' || sql[i] == '"') {
            val quote = sql[i]
            i--
            while (i >= 0 && sql[i] != quote) i--
            if (i < 0) return false
        } else {
            while (i >= 0 && isIdentifierPart(sql[i])) i--
        }
        val schema = sql.substring(i + 1, end).trim('`', '"')
        return schema.lowercase() in EXCLUDED_SCHEMAS
    }

    /**
     * 把字符串字面量与注释替换成空格，保留长度与其它字符。
     *
     * 目的只有一个：让标识符扫描**不要**把字面量里的表名当成真实表引用。
     * 支持 `'...'`（含 `''` 转义与反斜杠转义）、`"..."`、`` `...` ``、`-- ...`、`# ...`、`/* ... */`。
     */
    private fun stripLiteralsAndComments(sql: String): String {
        val out = StringBuilder(sql.length)
        var i = 0
        while (i < sql.length) {
            val c = sql[i]
            when {
                c == '\'' || c == '"' || c == '`' -> {
                    val quote = c
                    out.append(' ')
                    i++
                    while (i < sql.length) {
                        val ch = sql[i]
                        if (ch == '\\' && i + 1 < sql.length) {
                            out.append("  ")
                            i += 2
                            continue
                        }
                        if (ch == quote) {
                            if (i + 1 < sql.length && sql[i + 1] == quote) {
                                out.append("  ")
                                i += 2
                                continue
                            }
                            out.append(' ')
                            i++
                            break
                        }
                        out.append(' ')
                        i++
                    }
                }
                c == '-' && i + 1 < sql.length && sql[i + 1] == '-' -> {
                    while (i < sql.length && sql[i] != '\n') {
                        out.append(' ')
                        i++
                    }
                }
                c == '#' -> {
                    while (i < sql.length && sql[i] != '\n') {
                        out.append(' ')
                        i++
                    }
                }
                c == '/' && i + 1 < sql.length && sql[i + 1] == '*' -> {
                    out.append("  ")
                    i += 2
                    while (i < sql.length && !(sql[i] == '*' && i + 1 < sql.length && sql[i + 1] == '/')) {
                        out.append(' ')
                        i++
                    }
                    if (i < sql.length) {
                        out.append("  ")
                        i += 2
                    }
                }
                else -> {
                    out.append(c)
                    i++
                }
            }
        }
        return out.toString()
    }

    /** 根据逻辑表名和租户 ID 生成物理表名。 */
    fun physicalTableName(logicalName: String, tenantId: Long): String = "${logicalName}_$tenantId"

    /**
     * 快速预筛：SQL 中必须出现独立的 `t_` 标识符才可能涉及租户表。
     * 使用字符扫描而非正则，避免在 SQL 文本/注释中误判（预筛保守，最终以 AST 为准）。
     */
    private fun mayContainTenantTable(sql: String): Boolean {
        var index = sql.indexOf(TENANT_TABLE_PREFIX)
        while (index >= 0) {
            val before = if (index == 0) ' ' else sql[index - 1]
            val after = sql.getOrNull(index + TENANT_TABLE_PREFIX.length)
            val boundaryBefore = !isIdentifierPart(before)
            val boundaryAfter = after != null && isIdentifierPart(after)
            if (boundaryBefore && boundaryAfter) return true
            index = sql.indexOf(TENANT_TABLE_PREFIX, index + 1)
        }
        return false
    }

    private fun isIdentifierPart(c: Char): Boolean = c.isLetterOrDigit() || c == '_'

    /** 判断是否为需要租户路由的 DML 语句（SELECT / INSERT / UPDATE / DELETE）。 */
    private fun isDml(statement: SQLStatement): Boolean = statement is SQLSelectStatement
            || statement is SQLInsertStatement
            || statement is SQLUpdateStatement
            || statement is SQLDeleteStatement

    /** 递归访问 AST 中所有 [SQLExprTableSource] 节点，改写租户表名。 */
    private inner class TenantTableVisitor(private val tenantId: Long?) : SQLASTVisitorAdapter() {

        /** 本次访问是否真正发生过改写。 */
        var modified: Boolean = false
            private set

        override fun visit(x: SQLExprTableSource): Boolean {
            val expr = x.expr
            val tableName: String? = when (expr) {
                is SQLIdentifierExpr -> expr.name
                is SQLPropertyExpr -> expr.name
                else -> null
            }

            if (tableName != null && tableName.startsWith(TENANT_TABLE_PREFIX) && !isExcluded(x)) {
                if (tenantId == null) {
                    throw TenantContextMissingException(
                        "缺少租户上下文，无法路由租户表 $tableName"
                    )
                }
                // 幂等守卫：已经带本租户后缀的表名不再改写。
                // 需要它是因为同一个表源可能被访问两次（`accept` 与显式补访问的路径重叠），
                // 而重复改写的后果是 `t_calendar_9000501_9000501` 这种不存在的表——失败会很难定位。
                if (tableName.endsWith("_$tenantId")) return true
                val physicalName = physicalTableName(tableName, tenantId)
                x.expr = when (expr) {
                    is SQLPropertyExpr -> SQLPropertyExpr(expr.owner, physicalName)
                    else -> SQLIdentifierExpr(physicalName)
                }
                modified = true
            }
            // 返回 true 继续递归访问子节点（覆盖子查询、JOIN、UNION 等）
            return true
        }
    }

    /** 判断表源是否属于免路由的系统 schema（如 `information_schema.tables`）。 */
    private fun isExcluded(tableSource: SQLExprTableSource): Boolean {
        val expr = tableSource.expr
        if (expr !is SQLPropertyExpr) return false
        val owner = expr.owner
        val schemaName = when (owner) {
            is SQLIdentifierExpr -> owner.name
            is SQLPropertyExpr -> owner.name
            else -> null
        } ?: return false
        return schemaName.lowercase() in EXCLUDED_SCHEMAS
    }
}
