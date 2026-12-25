package com.kmpc.kmp3.support

data class AttendanceSeedTenant(val id: Long, val name: String, val creatorAccountId: Long)

/** 所有号段和账号归属检查通过后，才允许调用破坏性清理。 */
object AttendanceSeedCleanupPolicy {
    const val FIRST_TENANT = 9_080_001L
    const val LAST_TENANT = 9_089_999L

    fun clean(
        tenants: List<AttendanceSeedTenant>,
        expectedName: String,
        operatorAccountId: Long?,
        reservedAccountIds: Set<Long>,
        linkedTenantIds: Set<Long>,
        createdTenantIds: Set<Long>,
        cleanup: (List<Long>) -> Unit,
    ) {
        if (tenants.isEmpty()) return
        val ids = tenants.map { it.id }.toSet()
        require(ids.size == tenants.size && tenants.all {
            it.id in FIRST_TENANT..LAST_TENANT && it.name == expectedName
        }) { "拒绝清理：同名租户不全部属于考勤种子保留号段" }
        require(operatorAccountId != null && operatorAccountId in reservedAccountIds && tenants.all {
            it.creatorAccountId == operatorAccountId
        }) { "拒绝清理：种子租户的创建者与保留运营账号不一致" }
        require(linkedTenantIds.all { it in ids } && createdTenantIds.all { it in ids }) {
            "拒绝清理：种子账号仍关联或拥有目标之外的租户"
        }
        cleanup(ids.sorted())
    }
}
