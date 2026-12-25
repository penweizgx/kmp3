package com.kmpc.identityaccess.infrastructure.catalog

import com.kmpc.contracts.vo.WellKnownResources
import com.kmpc.identityaccess.domain.role.ResourceTree
import com.kmpc.identityaccess.domain.role.RoleTemplate
import com.kmpc.identityaccess.domain.role.RoleTemplateCodeSetKind
import com.kmpc.identityaccess.domain.role.TemplateSource
import com.kmpc.identityaccess.testsupport.IdentityAccessTestBase
import com.kmpc.platform.testing.MySqlTestSupport
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.springframework.beans.factory.annotation.Autowired
import java.sql.Connection
import java.sql.DatabaseMetaData
import java.sql.ResultSet
import java.sql.SQLException
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 出厂角色模板登记的集成测试（真实 MySQL）。
 *
 * `p_role_template` 及其两张集合表是**平台表**（不加租户后缀）：模板是"出厂定义"，
 * 一张表服务全部租户，因此**永远不会**被克隆成租户分表。
 *
 * 用例覆盖五条契约：① 四条声明全量落库；② 重复登记幂等，且展示字段/退役状态不被覆盖；
 * ③ **规则式全集形态不落任何码**（本次建模的核心承诺）；④ 教师模板的码等于目录里对应节点的码、
 * 保留码落库正确；⑤ 表不可用时只 WARN 不阻断启动。
 *
 * ## 断言一律**限定在本用例声明的模板上**
 *
 * `p_role_template` 是共享平台表（开发库就是测试库），用 `countRows("p_role_template")`
 * 这种全表断言会让用例在"库里有别人的行/将来有 MANUAL 模板"时无端变红。
 */
class RoleTemplateRegistrarIT : IdentityAccessTestBase() {

    @Autowired
    private lateinit var registrar: RoleTemplateRegistrar

    /** 本用例关心的七条出厂模板的标识。 */
    private val declaredCodes = listOf(
        BuiltinRoleTemplates.TENANT_ADMIN,
        BuiltinRoleTemplates.HQ_OPERATOR,
        BuiltinRoleTemplates.CAMPUS_ADMIN,
        BuiltinRoleTemplates.CAMPUS_FINANCE,
        BuiltinRoleTemplates.TEACHER_HEAD,
        BuiltinRoleTemplates.TEACHER,
        BuiltinRoleTemplates.TEACHER_LIFE,
    )

    /**
     * 用例对**共享平台表**的写入必须收尾（登记器刻意不在重启时重置展示字段与状态，
     * 因此"改坏的行"会一直留在库里，让下一次运行无端变红）。
     *
     * 恢复成**代码声明的初值**：展示字段取 `BuiltinRoleTemplates` 的声明，
     * 状态回 `ACTIVE` 并清空 `retired_at`——用例既不依赖残留状态，也不留下状态。
     */
    @AfterEach
    fun restoreDeclaredTemplates() {
        BuiltinRoleTemplates.all(resourceTree).forEach { template ->
            MySqlTestSupport.execute(
                dataSource,
                "UPDATE p_role_template SET name = ?, description = ?, status = 'ACTIVE', retired_at = NULL " +
                    "WHERE template_code = ?",
                template.name,
                template.description,
                template.templateCode,
            )
        }
    }

    private fun rows(where: String = "1 = 1"): Long =
        countRows("p_role_template", "template_code IN (${declaredCodes.joinToString(", ") { "'$it'" }}) AND $where")

    @Test
    fun `启动登记把四条出厂模板写进 p_role_template`() {
        val report = registrar.register()

        assertFalse(report.skipped)
        assertEquals(declaredCodes.size, report.upserted)
        assertEquals(declaredCodes.size.toLong(), rows(), "四条声明必须全部落库")

        // 代码说了算的结构字段：一行一个 `|` 分隔串
        assertEquals(
            "tenant-admin|TENANT|1|1|1|BUILTIN|ALL_TENANT_CODES|ACTIVE",
            MySqlTestSupport.queryStrings(
                dataSource,
                "SELECT CONCAT_WS('|', role_code, tier, tenant_usable + 0, tenant_customizable + 0, is_assignable + 0, " +
                    "source, code_set_kind, status) FROM p_role_template " +
                    "WHERE template_code = '${BuiltinRoleTemplates.TENANT_ADMIN}'",
            ).single(),
        )
        // 教师模板：可被采用，但不可定制、不可手工授予
        assertEquals(
            "teacher-head|TENANT|1|0|0|BUILTIN|EXPLICIT|ACTIVE",
            MySqlTestSupport.queryStrings(
                dataSource,
                "SELECT CONCAT_WS('|', role_code, tier, tenant_usable + 0, tenant_customizable + 0, is_assignable + 0, " +
                    "source, code_set_kind, status) FROM p_role_template " +
                    "WHERE template_code = '${BuiltinRoleTemplates.TEACHER_HEAD}'",
            ).single(),
        )
        // 登记时间必须真的写进去（不是 1970 的哨兵值）
        assertTrue(
            MySqlTestSupport.queryStrings(
                dataSource,
                "SELECT registered_at FROM p_role_template WHERE template_code = '${BuiltinRoleTemplates.TENANT_ADMIN}'",
            ).single().startsWith("20"),
            "registered_at 必须是本次登记时刻",
        )
    }

    @Test
    fun `重复登记是幂等的，展示字段与退役状态不被覆盖`() {
        registrar.register()
        // 模拟运营改了展示字段、并把模板退役（退役是运营的显式动作，PC3）
        MySqlTestSupport.execute(
            dataSource,
            "UPDATE p_role_template SET name = '运营改过的名字', description = '运营改过的说明' " +
                "WHERE template_code = ?",
            BuiltinRoleTemplates.TENANT_ADMIN,
        )
        MySqlTestSupport.execute(
            dataSource,
            "UPDATE p_role_template SET status = 'RETIRED' WHERE template_code = ?",
            BuiltinRoleTemplates.TENANT_ADMIN,
        )

        val report = registrar.register()

        assertFalse(report.skipped)
        assertEquals(declaredCodes.size.toLong(), rows(), "重复登记不得产生重复行")
        assertEquals(
            "运营改过的名字|运营改过的说明|RETIRED",
            MySqlTestSupport.queryStrings(
                dataSource,
                "SELECT CONCAT_WS('|', name, IFNULL(description, ''), status) FROM p_role_template " +
                    "WHERE template_code = '${BuiltinRoleTemplates.TENANT_ADMIN}'",
            ).single(),
            "展示字段只在 insert 时写；status 由运营的退役动作说了算——登记器覆盖它＝悄悄复活模板",
        )

    }

    @Test
    fun `规则式全集的模板在码集合表里没有任何行`() {
        registrar.register()

        assertEquals(
            0L,
            countRows("p_role_template_resource", "template_code = '${BuiltinRoleTemplates.TENANT_ADMIN}'"),
            "ALL_TENANT_CODES 形态不落任何码：存了就是一份会过期的快照（新增权限码就再也到不了这个模板）",
        )
        assertEquals(
            RoleTemplateCodeSetKind.ALL_TENANT_CODES.name,
            MySqlTestSupport.queryStrings(
                dataSource,
                "SELECT code_set_kind FROM p_role_template WHERE template_code = '${BuiltinRoleTemplates.TENANT_ADMIN}'",
            ).single(),
        )
    }

    @Test
    fun `三个教师模板的码等于声明结果且不包含员工列表权限`() {
        registrar.register()

        val declaredByCode = BuiltinRoleTemplates.all(resourceTree).associateBy { it.templateCode }
        val staffListCode = resourceTree.nodes
            .first { it.code == WellKnownResources.STAFF_EMPLOYEE_LIST }
            .permissionCode
        listOf(
            BuiltinRoleTemplates.TEACHER_HEAD,
            BuiltinRoleTemplates.TEACHER,
            BuiltinRoleTemplates.TEACHER_LIFE,
        ).forEach { templateCode ->
            val persisted = MySqlTestSupport.queryStrings(
                dataSource,
                "SELECT resource_code FROM p_role_template_resource WHERE template_code = '$templateCode' ORDER BY resource_code",
            )
            assertEquals(
                declaredByCode.getValue(templateCode).codeSet.declaredCodes.sorted(),
                persisted,
                "$templateCode 落库的权限码必须与出厂声明一致",
            )
            assertFalse(
                staffListCode in persisted,
                "$templateCode 不应包含不符合教师职责的 $staffListCode",
            )
        }
    }

    @Test
    fun `保留码落库正确`() {
        registrar.register()

        assertEquals(
            listOf("identity:role:manage"),
            MySqlTestSupport.queryStrings(
                dataSource,
                "SELECT resource_code FROM p_role_template_retained " +
                    "WHERE template_code = '${BuiltinRoleTemplates.TENANT_ADMIN}'",
            ),
            "RC-9 的自锁守卫清单必须落库：定制这个模板建出的角色时，这条码不得被移除",
        )
        listOf(
            BuiltinRoleTemplates.TEACHER_HEAD,
            BuiltinRoleTemplates.TEACHER,
            BuiltinRoleTemplates.TEACHER_LIFE,
        ).forEach { templateCode ->
            assertEquals(
                0L,
                countRows("p_role_template_retained", "template_code = '$templateCode'"),
                "教师模板没有保留码（它们的码是显式最小集，没有『必须保留』这一说）",
            )
        }
    }

    @Test
    fun `role_code 唯一索引是全局唯一的并发兜底`() {
        registrar.register()

        // 直接插一行与 tenant-admin 抢同一个 role_code：唯一索引必须拒绝（含退役行，TM-1）
        val failure = assertFailsWith<SQLException> {
            MySqlTestSupport.execute(
                dataSource,
                "INSERT INTO p_role_template " +
                    "(template_code, role_code, name, tier, tenant_usable, tenant_customizable, is_assignable, " +
                    "source, status, code_set_kind, registered_at) " +
                    "VALUES ('tpl.test-duplicate', 'tenant-admin', '抢码测试', 'TENANT', b'1', b'0', b'0', " +
                    "'MANUAL', 'ACTIVE', 'EXPLICIT', NOW(6))",
            )
        }
        assertTrue(
            failure.message!!.contains("uk_p_role_template_role_code"),
            "报错必须点名唯一索引（否则排查时会先怀疑业务逻辑）：${failure.message}",
        )
    }

    @Test
    fun `表不存在时只 WARN 不抛异常`() {
        // 用 mock 的 DataSource 模拟"库还没迁移"（真实库里删表会影响其它模块共用的测试库）
        val missing = RoleTemplateRegistrar(dataSourceWithoutTemplateTable(), resourceTree).register()

        assertTrue(missing.skipped)
        assertEquals(0, missing.upserted)
        assertEquals("p_role_template 不存在", missing.reason)
    }

    @Test
    fun `探测失败时同样跳过登记而不是中断启动`() {
        val dataSource = mock(DataSource::class.java)
        `when`(dataSource.connection).thenThrow(SQLException("连接被拒绝"))

        val report = RoleTemplateRegistrar(dataSource, resourceTree).register()

        assertTrue(report.skipped)
        assertTrue(report.reason!!.contains("连接被拒绝"))
    }

    @Test
    fun `声明的码集合可以在目录里查到对应的权限码`() {
        // 这条断言守的是"登记进表的码确实是目录里的码"：凡是不在目录里的码，
        // 租户角色根本绑不上（BindablePermissions 会拒收），静默后果是"配了权限却没有权限"。
        registrar.register()

        val declared = BuiltinRoleTemplates.all(resourceTree)
        val catalogCodes = resourceTree.permissionCodes
        declared.forEach { template: RoleTemplate ->
            val unknown = template.codeSet.declaredCodes.filterNot { it in catalogCodes }
            assertTrue(unknown.isEmpty(), "${template.templateCode} 声明的码不在目录里：$unknown")
            assertEquals(TemplateSource.BUILTIN, template.source, "出厂声明一律 BUILTIN")
        }
    }

    private fun dataSourceWithoutTemplateTable(): DataSource {
        val dataSource = mock(DataSource::class.java)
        val connection = mock(Connection::class.java)
        val metadata = mock(DatabaseMetaData::class.java)
        val resultSet = mock(ResultSet::class.java)

        `when`(dataSource.connection).thenReturn(connection)
        `when`(connection.catalog).thenReturn("kmp_platform")
        `when`(connection.metaData).thenReturn(metadata)
        `when`(metadata.getTables("kmp_platform", null, "p_role_template", arrayOf("TABLE"))).thenReturn(resultSet)
        return dataSource
    }
}
