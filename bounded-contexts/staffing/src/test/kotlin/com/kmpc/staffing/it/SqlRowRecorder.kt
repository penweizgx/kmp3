package com.kmpc.staffing.it

import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Statement
import java.util.Collections
import javax.sql.DataSource

/**
 * 一条被执行过的语句：**最终 SQL**（已过租户改写）+ **实际返回的行数**。
 *
 * @property sql 打到 MySQL 的 SQL（租户表名已带 `_<tenantId>` 后缀）。
 * @property rows 该语句读出的行数（只对 SELECT 有意义；DML 记 0）。
 */
data class RecordedStatement(val sql: String, val rows: Int) {

    /**
     * 最外层 `from` 的表名（含租户后缀）。
     *
     * 用它把"员工行查询"与三个集合子查询分开：集合子查询的**内层**也引用了员工表
     * （`where employee_id in (select … from t_employee_<tenant> …)`），
     * 因此不能用 `contains` 判定，必须看最外层的那一个。
     *
     * ⚠️ 必须大小写不敏感：Hibernate 对 JPQL 生成的 SQL 关键字是**大写**的
     * （`SELECT … FROM t_employee_9000701 ee1_0 …`），按小写 `" from "` 找会得到空串
     * ——第一次实现就踩了这个，症状是"断言看不见 count 语句"。
     */
    val outerTable: String
        get() = OUTER_FROM.find(sql)?.groupValues?.get(1) ?: ""

    /** 是否是 `select count(...)`（分页的 `total` 那条）。 */
    val isCount: Boolean get() = sql.trimStart().lowercase().startsWith("select count(")

    /** 是否是三个集合表之一的查询。 */
    fun isCollectionOf(table: String): Boolean = outerTable == table

    private companion object {
        /** 最外层的 `from <表>`（大小写不敏感，见 [outerTable] 的注释）。 */
        val OUTER_FROM = Regex("(?i)\\bfrom\\s+(\\S+)")
    }
}

/**
 * 测试专用 `DataSource` 包装：在 JDBC 驱动层记录每条查询语句的实际返回行数（`ResultSet.next()`）。
 * 用于弥补 `Statistics.prepareStatementCount` 无法发现 `SUBSELECT` 全表拉取的盲区。详见 `docs/backend/design-notes/staffing.md`。
 */
class SqlRowRecorder(private val delegate: DataSource) : DataSource by delegate {

    private val recorded = Collections.synchronizedList(mutableListOf<RecordedStatement>())

    /** 自上次 [clear] 以来执行过的全部语句（按执行顺序）。 */
    val statements: List<RecordedStatement> get() = synchronized(recorded) { recorded.toList() }

    fun clear() {
        recorded.clear()
    }

    override fun getConnection(): Connection = wrap(delegate.connection)

    override fun getConnection(username: String?, password: String?): Connection =
        wrap(delegate.getConnection(username, password))

    private fun wrap(connection: Connection): Connection =
        Proxy.newProxyInstance(
            Connection::class.java.classLoader,
            arrayOf(Connection::class.java),
        ) { _, method, args ->
            val result = invoke(connection, method, args)
            when {
                // prepareStatement / prepareCall：SQL 在第一个参数上
                result is PreparedStatement && method.name.startsWith("prepare") ->
                    wrapStatement(result, args?.firstOrNull() as? String)

                result is Statement && method.name == "createStatement" -> wrapStatement(result, null)

                else -> result
            }
        } as Connection

    private fun wrapStatement(statement: Statement, preparedSql: String?): Statement =
        Proxy.newProxyInstance(
            Statement::class.java.classLoader,
            arrayOf(PreparedStatement::class.java, Statement::class.java),
        ) { _, method, args ->
            val result = invoke(statement, method, args)
            val sql = preparedSql ?: args?.firstOrNull() as? String
            when {
                // executeQuery() 直接给出结果集
                method.name == "executeQuery" && result is ResultSet -> record(sql, result)
                // execute() 之后由调用方取结果集
                method.name == "getResultSet" && result is ResultSet -> record(sql, result)
                else -> result
            }
        } as Statement

    /**
     * 登记一条 SELECT：把结果集包一层计数代理（`next()` 返回 true 时 +1）再交还给 Hibernate。
     *
     * 行数先登记为 0，随着结果集被消费增长——调用方在方法返回后读 [statements] 才准确。
     */
    private fun record(sql: String?, resultSet: ResultSet): ResultSet {
        if (sql == null) return resultSet
        val entry = RecordedStatement(sql = sql, rows = 0)
        val counter = intArrayOf(0)
        val index = synchronized(recorded) {
            recorded += entry
            recorded.size - 1
        }
        return Proxy.newProxyInstance(
            ResultSet::class.java.classLoader,
            arrayOf(ResultSet::class.java),
        ) { _, method, args ->
            val result = invoke(resultSet, method, args)
            if (method.name == "next" && result == true) {
                counter[0]++
                synchronized(recorded) {
                    recorded[index] = entry.copy(rows = counter[0])
                }
            }
            result
        } as ResultSet
    }

    /** 反射调用并**拆开** `InvocationTargetException`（否则调用方看到的是包装异常，SQL 报错会被吞掉）。 */
    private fun invoke(target: Any, method: Method, args: Array<out Any?>?): Any? =
        try {
            method.invoke(target, *(args ?: emptyArray()))
        } catch (exception: InvocationTargetException) {
            throw exception.targetException
        }
}

/**
 * 把容器里的 DataSource 换成 [SqlRowRecorder]（测试组合根注册它，见类 KDoc）。
 *
 * 用 `BeanPostProcessor` 而不是自己 `@Bean` 建 DataSource：后者要重新解析
 * `kmp3-test-datasource.properties` 的一整套连接参数（Druid 池、UTC 时区、`ddl-auto` 的校验源），
 * 一旦与基座漂移，测出来的东西就不是生产路径了。包装则完全不碰配置。
 *
 * 判据是**类型**（基座的 bean 叫 `druidDataSource`）：见 [postProcessAfterInitialization] 的注释。
 */
class SqlRowCountPostProcessor : org.springframework.beans.factory.config.BeanPostProcessor {

    /** 包装后的 DataSource（包装发生之后才有值）。 */
    var recorder: SqlRowRecorder? = null
        private set

    override fun postProcessAfterInitialization(bean: Any, beanName: String): Any {
        // ⚠️ 判据是**类型**不是 bean 名：基座的 DataSource bean 叫 `druidDataSource`
        // （不是 Spring Boot 默认的 `dataSource`），按名字匹配会静默不生效——
        // 那时本夹具会"什么都没记"，行级断言取不到 recorder 而失败（第一次就是这么发现的）。
        if (bean is DataSource && bean !is SqlRowRecorder) {
            val wrapped = SqlRowRecorder(bean)
            recorder = wrapped
            return wrapped
        }
        return bean
    }
}
