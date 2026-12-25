package com.kmpc.billing.application.port

internal enum class Table(val suffix: String) {
    CONFIG("campus_config"), SUBJECT("subject"), RATE("rate"), PLAN("plan_segment"), ACCOUNT("account"),
    DOCUMENT("document"), LINE("line"), MOVEMENT("movement"), OPERATION("operation"), MONTH("month_review");
    val sql get() = "t_billing_$suffix"
}

internal data class Row(val id: Long, val version: Long, val payload: String)
internal data class MonthReference(val accountId: Long, val month: String, val payload: String)
internal data class MovementReference(val recordId: Long, val lineId: Long?, val amountCents: Long)

internal interface BillingStore {
    fun nextId(): Long
    fun encode(value: Any): String
    fun <T> decode(payload: String, type: Class<T>): T
    fun rows(table: Table, clause: String, vararg args: Any?): List<Row>
    fun one(table: Table, clause: String, vararg args: Any?): Row? = rows(table, clause, *args).singleOrNull()
    fun insert(table: Table, payload: Any, id: Long = nextId(), columns: Map<String, Any?>): Row
    fun monthReferences(subjectId: Long): List<MonthReference>
    fun movementReferences(kind: String, id: Long): List<MovementReference>
    fun ensure(table: Table, payload: Any, columns: Map<String, Any?>)
    fun update(table: Table, row: Row, payload: Any, columns: Map<String, Any?> = emptyMap()): Row
}

internal inline fun <reified T> BillingStore.read(row: Row): T = decode(row.payload, T::class.java)
