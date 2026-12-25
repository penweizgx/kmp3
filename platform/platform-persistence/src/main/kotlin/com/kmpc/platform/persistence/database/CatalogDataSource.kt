package com.kmpc.platform.persistence.database

import com.alibaba.druid.pool.DruidDataSource
import com.alibaba.druid.pool.DruidPooledConnection
import com.kmpc.platform.persistence.tenant.TenantContext
import org.springframework.jdbc.datasource.AbstractDataSource
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.sql.CallableStatement
import java.sql.Connection
import java.sql.DatabaseMetaData
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.Statement

internal class CatalogDataSource(
    private val registry: DatabaseInstanceRegistry,
    tablePrefix: String,
    private val select: () -> Selection,
) : AbstractDataSource() {
    private val sql = DatabaseSqlGuard(tablePrefix)

    data class Selection(val location: TenantDatabaseLocation, val tenantId: Long? = null)

    override fun getConnection(): Connection {
        val (location, tenantId) = select()
        val pool = registry.poolAt(location)
        val connection = pool.connection
        try {
            val previous = checkNotNull(connection.catalog) { "实例池缺少基准数据库" }
            connection.catalog = location.databaseName
            tenantId?.let(TenantContext::pinConnection)
            return CatalogConnection(pool, connection, previous, tenantId, sql).view
        } catch (failure: Exception) {
            runCatching { pool.discardConnection(connection.connectionHolder) }.onFailure(failure::addSuppressed)
            throw failure
        }
    }

    override fun getConnection(username: String?, password: String?): Connection =
        throw SQLException("业务连接由实例配置提供账号")
}

private class CatalogConnection(
    private val pool: DruidDataSource,
    private val delegate: DruidPooledConnection,
    private val originalCatalog: String,
    private val tenantId: Long?,
    private val sql: DatabaseSqlGuard,
) {
    private var closed = false

    val view: Connection = proxy(Connection::class.java, delegate) { method, args ->
        when (method.name) {
            "close" -> close()
            "isClosed" -> closed || delegate.isClosed
            "abort" -> throw SQLException("业务连接禁止调用 abort")
            "setCatalog", "setSchema" -> throw SQLException("业务连接的数据库在借用时已经确定")
            "prepareStatement", "prepareCall", "createStatement" -> {
                requireOpen()
                (args.firstOrNull() as? String)?.let(sql::check)
                statement(invoke(delegate, method, args) as Statement)
            }
            "getMetaData" -> databaseMetaData()
            else -> invoke(delegate, method, args)
        }
    }

    private fun requireOpen() {
        if (closed) throw SQLException("数据库连接已归还")
    }

    private fun close() {
        if (closed) return
        closed = true
        try {
            if (!delegate.isClosed) {
                if (!delegate.autoCommit) delegate.rollback()
                delegate.catalog = originalCatalog
                delegate.close()
            }
        } catch (failure: Exception) {
            delegate.connectionHolder?.let { holder ->
                runCatching { pool.discardConnection(holder) }.onFailure(failure::addSuppressed)
            }
            throw failure
        } finally {
            tenantId?.let(TenantContext::unpinConnection)
        }
    }

    private fun databaseMetaData(): DatabaseMetaData {
        val delegateMetaData = delegate.metaData
        return proxy(DatabaseMetaData::class.java, delegateMetaData) { method, args ->
            if (method.name == "getConnection") view else {
                val result = invoke(delegateMetaData, method, args)
                if (result is ResultSet) resultSet(result, null) else result
            }
        }
    }

    private fun statement(statement: Statement): Statement {
        val type = when (statement) {
            is CallableStatement -> CallableStatement::class.java
            is PreparedStatement -> PreparedStatement::class.java
            else -> Statement::class.java
        }
        lateinit var statementView: Statement
        statementView = proxy(type, statement) { method, args ->
            when (method.name) {
                "getConnection" -> view
                else -> {
                    if (method.name.startsWith("execute") || method.name == "addBatch") {
                        requireOpen()
                        (args.firstOrNull() as? String)?.let(sql::check)
                    }
                    val result = invoke(statement, method, args)
                    if (result is ResultSet) resultSet(result, statementView) else result
                }
            }
        }
        return statementView
    }

    private fun resultSet(resultSet: ResultSet, statement: Statement?): ResultSet =
        proxy(ResultSet::class.java, resultSet) { method, args ->
            if (method.name == "getStatement") statement else invoke(resultSet, method, args)
        }
}

private fun invoke(target: Any, method: Method, args: Array<out Any?>): Any? = try {
    method.invoke(target, *args)
} catch (failure: InvocationTargetException) {
    throw failure.targetException
}

private fun <T> proxy(
    type: Class<T>,
    delegate: Any,
    handler: (Method, Array<out Any?>) -> Any?,
): T = type.cast(Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { view, method, passed ->
    val args = passed ?: emptyArray()
    when (method.name) {
        "unwrap" -> {
            val target = args[0] as Class<*>
            if (!target.isInstance(view)) throw SQLException("业务连接禁止获取 JDBC 底层对象")
            target.cast(view)
        }
        "isWrapperFor" -> (args[0] as Class<*>).isInstance(view)
        "equals" -> view === args[0]
        "hashCode" -> System.identityHashCode(view)
        "toString" -> "Catalog ${type.simpleName}@${Integer.toHexString(System.identityHashCode(delegate))}"
        else -> handler(method, args)
    }
})
