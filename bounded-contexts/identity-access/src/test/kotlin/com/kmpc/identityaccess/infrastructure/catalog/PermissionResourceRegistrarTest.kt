package com.kmpc.identityaccess.infrastructure.catalog

import com.kmpc.identityaccess.domain.role.ResourceCatalog
import com.kmpc.identityaccess.domain.role.ResourceTree
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import java.sql.Connection
import java.sql.DatabaseMetaData
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 资源树登记在**表不可用**时的行为（纯单测，不连数据库）。
 *
 * 这是整个登记逻辑里最关键的取舍：CI 的打包冒烟在**空库**上启动 jar 并断言
 * `/actuator/health` 为 UP，因此"表还没建"绝不能让应用启动失败。
 * 用 mock 的 [DataSource] 模拟连接失败、元数据缺表和批量写入失败，
 * 比在真实库上删表更精确（也不破坏其他模块共用的测试库）。
 */
class PermissionResourceRegistrarTest {

    @Test
    fun `探测失败时跳过登记但绝不抛异常`() {
        val dataSource = mock(DataSource::class.java)
        `when`(dataSource.connection).thenThrow(SQLException("连接被拒绝"))

        val report = PermissionResourceRegistrar(dataSource, ResourceTree(ResourceCatalog.ALL)).register()

        assertTrue(report.skipped)
        assertEquals(0, report.upserted)
        assertTrue(report.reason!!.contains("连接被拒绝"))
    }

    @Test
    fun `表不存在时跳过登记且说明原因`() {
        val dataSource = mockDataSource(tableExists = false)

        val report = PermissionResourceRegistrar(dataSource, ResourceTree(ResourceCatalog.ALL)).register()

        assertTrue(report.skipped)
        assertEquals("p_resource 不存在", report.reason)
    }

    @Test
    fun `批量写入失败时跳过登记而不是中断启动`() {
        val dataSource = mockDataSource(tableExists = true)
        val connection = dataSource.connection
        val statement = mock(PreparedStatement::class.java)

        `when`(connection.prepareStatement(anyString())).thenReturn(statement)
        `when`(statement.executeBatch()).thenThrow(SQLException("Unknown column 'parent_code'"))

        val report = PermissionResourceRegistrar(dataSource, ResourceTree(ResourceCatalog.ALL)).register()

        assertTrue(report.skipped)
        assertFalse(report.reason.isNullOrBlank())
        assertTrue(report.reason.orEmpty().contains("parent_code"))
    }

    /** 造一个"能连上、但探测表是否存在时返回给定答案"的 DataSource。 */
    private fun mockDataSource(tableExists: Boolean): DataSource {
        val dataSource = mock(DataSource::class.java)
        val connection = mock(Connection::class.java)
        val metadata = mock(DatabaseMetaData::class.java)
        val resultSet = mock(ResultSet::class.java)

        `when`(dataSource.connection).thenReturn(connection)
        `when`(connection.catalog).thenReturn("kmp_platform")
        `when`(connection.metaData).thenReturn(metadata)
        `when`(metadata.getTables("kmp_platform", null, "p_resource", arrayOf("TABLE"))).thenReturn(resultSet)
        `when`(resultSet.next()).thenReturn(tableExists)
        `when`(resultSet.getString("TABLE_NAME")).thenReturn("p_resource")
        return dataSource
    }
}
