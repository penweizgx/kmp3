package com.kmpc.billing.infrastructure.persistence

import com.kmpc.billing.application.port.BillingStore
import com.kmpc.billing.application.port.MonthReference
import com.kmpc.billing.application.port.MovementReference
import com.kmpc.billing.application.port.Row
import com.kmpc.billing.application.port.Table
import com.kmpc.platform.domain.id.IdGenerator
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper
import tools.jackson.databind.json.JsonMapper

internal class JdbcBillingStore(
    private val jdbc: JdbcTemplate,
    private val ids: IdGenerator,
    private val json: JsonMapper,
) : BillingStore {
    private val mapper = RowMapper { row, _ -> Row(row.getLong("id"), row.getLong("version"), row.getString("payload")) }

    override fun nextId(): Long = ids.nextId()
    override fun encode(value: Any): String = json.writeValueAsString(value)
    override fun <T> decode(payload: String, type: Class<T>): T = json.readValue(payload, type)

    override fun rows(table: Table, clause: String, vararg args: Any?): List<Row> =
        jdbc.query("SELECT id, version, payload FROM ${table.sql} WHERE $clause", mapper, *args)


    override fun insert(table: Table, payload: Any, id: Long, columns: Map<String, Any?>): Row {
        val names = columns.keys.joinToString(", ")
        val values = columns.keys.joinToString(", ") { "?" }
        val encoded = encode(payload)
        jdbc.update("INSERT INTO ${table.sql} (id, version, payload, $names) VALUES (?, 0, ?, $values)",
            id, encoded, *columns.values.toTypedArray())
        return Row(id, 0, encoded)
    }

    override fun monthReferences(subjectId: Long): List<MonthReference> = jdbc.query(
        "SELECT account_id, period_month, payload FROM t_billing_month_review WHERE subject_id=?",
        RowMapper { row, _ -> MonthReference(row.getLong("account_id"), row.getString("period_month"), row.getString("payload")) },
        subjectId,
    )

    override fun movementReferences(kind: String, id: Long): List<MovementReference> = jdbc.query(
        """SELECT document_id, line_id, amount_cents FROM t_billing_movement
            WHERE (from_kind=? AND from_id=?) OR (to_kind=? AND to_id=?)""",
        RowMapper { row, _ ->
            MovementReference(row.getLong("document_id"), row.getLong("line_id").let { if (row.wasNull()) null else it },
                row.getLong("amount_cents"))
        }, kind, id, kind, id,
    )

    override fun ensure(table: Table, payload: Any, columns: Map<String, Any?>) {
        val names = columns.keys.joinToString(", ")
        val values = columns.keys.joinToString(", ") { "?" }
        jdbc.update("INSERT INTO ${table.sql} (id, version, payload, $names) VALUES (?, 0, ?, $values) ON DUPLICATE KEY UPDATE id=id",
            nextId(), encode(payload), *columns.values.toTypedArray())
    }

    override fun update(table: Table, row: Row, payload: Any, columns: Map<String, Any?>): Row {
        val updates = columns.keys.joinToString("") { ", $it=?" }
        val encoded = encode(payload)
        check(jdbc.update("UPDATE ${table.sql} SET version=version+1, payload=?$updates WHERE id=? AND version=?",
            encoded, *columns.values.toTypedArray(), row.id, row.version) == 1) { "收费记录并发版本不一致" }
        return row.copy(version = row.version + 1, payload = encoded)
    }
}
