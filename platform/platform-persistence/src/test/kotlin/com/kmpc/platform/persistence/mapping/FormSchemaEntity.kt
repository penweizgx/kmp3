package com.kmpc.platform.persistence.mapping

import com.kmpc.platform.persistence.tenant.TenantTable
import com.kmpc.platform.persistence.tenant.TenantTableScope
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.hibernate.annotations.JdbcTypeCode
import org.hibernate.type.SqlTypes

/** JSON 列里承载的结构化值（普通 Kotlin data class，由 Jackson 3 序列化）。 */
data class FormField(
    val key: String = "",
    val label: String = "",
    val required: Boolean = false,
)

/** JSON 列的顶层结构。 */
data class FormSchema(
    val version: Int = 1,
    val fields: List<FormField> = emptyList(),
)

/**
 * JSON 列映射：`@JdbcTypeCode(SqlTypes.JSON)` + `columnDefinition = "json"`。
 *
 * 验证要点：Hibernate 7.4 自带 `Jackson3JsonFormatMapper`（与 Boot 4 的 Jackson 3 一致），
 * 无需手工注册 `FormatMapper`；MySQL 侧建议用原生 `JSON` 列类型，
 * 既能被数据库校验合法性，也支持后续按路径查询。
 */
@Entity
@Table(name = "t_map_form_schema")
@TenantTable(TenantTableScope.TENANT)
class FormSchemaEntity {

    @Id
    @Column(name = "id", nullable = false)
    var id: Long = 0

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "schema_json", nullable = false, columnDefinition = "json")
    var schema: FormSchema = FormSchema()
}