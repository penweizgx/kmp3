package com.kmpc.platform.persistence.mapping

import com.kmpc.platform.testing.MySqlTestSupport
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * JSON 列映射验证：`@JdbcTypeCode(SqlTypes.JSON)` + 原生 `JSON` 列类型。
 */
@SpringBootTest(classes = [MappingTestApplication::class])
class JsonColumnMappingTest : MappingTestBase() {

    private val expectedSchema = FormSchema(
        version = 2,
        fields = listOf(
            FormField("name", "姓名", required = true),
            FormField("phone", "手机号", required = false),
        ),
    )

    @Test
    fun `结构化对象按 JSON 写入并原样读回`() {
        committed {
            inTenant {
                entityManager.persist(FormSchemaEntity().apply { id = 1; schema = expectedSchema })
                entityManager.flush()
            }
        }
        clearPersistenceContext()

        assertEquals(expectedSchema, inTenant { entityManager.find(FormSchemaEntity::class.java, 1L) }.schema)
    }

    @Test
    fun `数据库列类型是原生 json 可被 MySQL 校验`() {
        committed {
            inTenant {
                entityManager.persist(FormSchemaEntity().apply { id = 2; schema = expectedSchema })
                entityManager.flush()
            }
        }

        val dataType = MySqlTestSupport.queryStrings(
            dataSource,
            "select data_type from information_schema.columns " +
                "where table_schema = database() and table_name = '${physical("t_map_form_schema")}' " +
                "and column_name = 'schema_json'",
        ).single()

        assertEquals("json", dataType, "用原生 json 列才能让数据库帮忙挡住非法结构")
    }

    @Test
    fun `数据库侧能按 JSON 路径查询`() {
        committed {
            inTenant {
                entityManager.persist(FormSchemaEntity().apply { id = 3; schema = expectedSchema })
                entityManager.flush()
            }
        }

        val version = MySqlTestSupport.queryStrings(
            dataSource,
            "select json_unquote(json_extract(schema_json, '$.version')) from ${physical("t_map_form_schema")}",
        ).single()

        assertEquals("2", version)
    }

    @Test
    fun `写入非法 JSON 会被数据库拒绝`() {
        val failure = runCatching {
            MySqlTestSupport.execute(
                dataSource,
                "insert into ${physical("t_map_form_schema")} (id, schema_json) values (4, '{ not json')",
            )
        }.exceptionOrNull()

        assertTrue(failure != null, "原生 json 列必须拒绝非法 JSON")
    }

    @Test
    fun `JSON 列里的 null 与空对象是两回事`() {
        committed {
            inTenant {
                entityManager.persist(FormSchemaEntity().apply { id = 5; this.schema = FormSchema() })
                entityManager.flush()
            }
        }
        clearPersistenceContext()

        val loaded = inTenant { entityManager.find(FormSchemaEntity::class.java, 5L) }
        assertEquals(FormSchema(), loaded.schema, "空结构写进去读回来仍是空结构，而不是 null")
    }
}
