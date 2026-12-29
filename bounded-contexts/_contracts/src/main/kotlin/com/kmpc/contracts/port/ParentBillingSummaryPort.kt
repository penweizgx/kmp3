package com.kmpc.contracts.port

import java.time.LocalDate

/**
 * 家长端财务状态摘要端口（M6：严格限定仅返回当前缴费状态、在效方案到期日与待缴/续费提醒）。
 * 由 `billing` 上下文实现，复用既有方案与缺口计算口径，不暴露历史流水、预收或余额账本。
 */
fun interface ParentBillingSummaryPort {

    fun summaryOf(campusId: Long, studentId: Long, today: LocalDate): ParentBillingSummaryView
}

data class ParentBillingSummaryView(
    val studentId: Long,
    val campusId: Long,
    val asOfDate: LocalDate,
    val overallStatus: String,
    val plans: List<ParentBillingPlanItem>,
    val reminders: List<ParentBillingReminderItem>,
)

data class ParentBillingPlanItem(
    val subjectId: Long,
    val subjectName: String,
    val rateName: String,
    val unit: String,
    val startDate: LocalDate,
    val endDate: LocalDate?,
    val paidThrough: LocalDate?,
    val active: Boolean,
)

data class ParentBillingReminderItem(
    val subjectId: Long,
    val subjectName: String,
    val startDate: LocalDate,
    val endDate: LocalDate,
    val status: String,
    val suggestedCents: Long,
)
