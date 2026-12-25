package com.kmpc.enrollment.application.command

import com.kmpc.enrollment.domain.guardian.GuardianPhone
import com.kmpc.enrollment.domain.guardian.requireGuardianRule

/**
 * 建档联系人应用层纯函数校验（R11/R12）：至少 1 条、最多 [MAX_REGISTER_GUARDIANS] 条、请求内归一化后不得同号。
 * 跨学生同号合法，故不查库；号码格式真源在 `GuardianPhone.requireValid`。
 * 详述见 `docs/backend/design-notes/enrollment.md` §2.4。
 */
internal fun planGuardianContacts(source: List<NewGuardianContact>): List<PlannedGuardianContact> {
    requireGuardianRule(
        source.isNotEmpty(),
        "新生建档必须至少录入一位家长联系人（联系电话必填）",
    )
    requireGuardianRule(
        source.size <= MAX_REGISTER_GUARDIANS,
        "一次建档最多录入 $MAX_REGISTER_GUARDIANS 位家长联系人，实际 ${source.size} 位",
    )
    val planned = source.map {
        PlannedGuardianContact(
            name = it.name,
            phone = GuardianPhone.requireValid(it.phone),
            relation = it.relation,
        )
    }
    val duplicatedPhone = planned.groupBy { it.phone }.entries.firstOrNull { it.value.size > 1 }?.key
    requireGuardianRule(
        duplicatedPhone == null,
        "建档请求里出现重复的家长联系电话，请合并后再提交：phone=$duplicatedPhone",
    )
    return planned
}

/**
 * 已通过上述三条规则、等待发号创建的联系人（`phone` 已归一化）。
 *
 * 刻意不复用 [NewGuardianContact]：清单里的号码**必须**是 `GuardianPhone.requireValid`
 * 的返回值，用同一个类型会让"校验过了没有"只能靠人读代码。
 */
internal data class PlannedGuardianContact(
    val name: String?,
    val phone: String,
    val relation: String?,
)
