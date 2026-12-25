package com.kmpc.billing.application

import com.kmpc.billing.application.port.Row
import com.kmpc.billing.application.port.Table
import com.kmpc.billing.application.port.read

internal fun BillingContext.depositAdmissions(keyword: String?, index: Int, size: Int): Map<String, Any> {
    requirePermission("charge:write")
    if (index < 0 || size !in 1..100) invalid("PAGE_INVALID", "分页参数无效")
    val campus = school.campuses(actor, "billing:charge:write").singleOrNull { it.id == campusId } ?: missing()
    val result = service.admissions?.candidates(campusId, today, keyword?.trim(), index, size)
    val items = result?.items.orEmpty().map {
        mapOf("id" to it.id, "version" to it.version, "campusId" to campus.id, "campusName" to campus.name,
            "registeredOn" to it.registeredOn, "nickname" to it.nickname, "phone" to it.phone, "stage" to it.stage,
            "currentAge" to mapOf("years" to it.ageYears, "months" to it.ageMonths, "basis" to it.ageBasis))
    }
    val total = result?.total ?: 0L
    return mapOf("items" to items, "page" to index, "size" to size, "total" to Math.toIntExact(total),
        "totalPages" to Math.toIntExact((total + size - 1) / size))
}

internal fun BillingContext.linkedAdmissions(studentId: Long): Set<Long> =
    service.admissions?.linkedAdmissionIds(campusId, studentId).orEmpty().toSet()

internal fun BillingContext.admissionAccount(admissionId: Long): Row {
    store.ensure(Table.ACCOUNT, Account(), mapOf("campus_id" to campusId, "admission_id" to admissionId))
    return store.one(Table.ACCOUNT, "campus_id=? AND admission_id=? FOR UPDATE", campusId, admissionId) ?: missing()
}

internal fun BillingContext.lockDepositAccount(doc: Document, accountId: Long, permission: String): Row {
    doc.student?.let { return lockAccount(student(it.id, permission).id) }
    return lockAccountId(accountId)
}

internal fun BillingContext.lockAccountId(id: Long): Row =
    store.one(Table.ACCOUNT, "campus_id=? AND id=? FOR UPDATE", campusId, id) ?: missing()

internal fun BillingContext.lockExtraDepositAccounts(accountId: Long, deposits: Collection<Long>): List<Row> =
    deposits.distinct().map { store.read<Line>(line(it)) }.filter { it.kind == "DEPOSIT" }
        .map { it.accountId }.filter { it != accountId }.distinct().sorted().map { lockAccountId(it) }

internal fun BillingContext.sourceView(doc: Document, knownStudentId: Long? = null): Map<String, Any?> {
    val admission = doc.admission
    val linked = admission?.let { knownStudentId ?: service.admissions?.find(campusId, it.id, today)?.studentId }
    return mapOf("sourceType" to if (admission == null) "STUDENT" else "ADMISSION", "student" to doc.student,
        "admission" to admission?.let {
            mapOf("id" to it.id, "nicknameAtReceipt" to it.nicknameAtReceipt, "linkedStudentId" to linked)
        })
}
