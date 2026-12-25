package com.kmpc.enrollment.infrastructure.supplier

import com.kmpc.contracts.port.ClazzQueryPort
import com.kmpc.contracts.port.EnrollmentPort
import com.kmpc.enrollment.domain.port.ClazzMembershipRepository
import java.time.LocalDate
import org.slf4j.LoggerFactory

/**
 * `EnrollmentPort`（org ← enrollment）真实实现：支撑 org 结班守卫（S6 接线）。
 * 复用 `countActiveInClazz` 并叠加班级生效结束日判定（避免未收口归属造成 D8 结班死锁）。
 * 详述见 `docs/backend/design-notes/enrollment.md` §5.7。
 */
open class EnrollmentSupplierAdapter(
    private val memberships: ClazzMembershipRepository,
    private val clazzes: ClazzQueryPort,
) : EnrollmentPort {

    override fun countActiveStudents(clazzId: Long, asOfDate: LocalDate): Long {
        val clazz = clazzes.clazzBriefs(listOf(clazzId)).firstOrNull()
        if (clazz == null) {
            // 调用方（org 的结班守卫）此时手里一定拿着这个班级，走到这里只可能是"跨了租户"或
            // "班级在两次读之间被删"这类数据异常。返回 0 与旧宽松桩同向：**不新增一种失败模式**，
            // 但留下一条 WARN，避免它像正常答案一样安静。
            log.warn(
                "PERMISSIVE 之外的数据异常：班级查不到，按“无人在读”回答结班守卫。" +
                    "clazzId={}、asOfDate={}（若频繁出现，检查租户上下文与班级生命周期）",
                clazzId,
                asOfDate,
            )
            return 0L
        }
        val classEnd = clazz.effectiveToDate
        if (classEnd != null && asOfDate.isAfter(classEnd)) {
            // 班级的时间容器已经结束（见上面 D8 的说明）：关系是否收口是事实补齐问题，不影响"这天有没有人"。
            return 0L
        }
        return memberships.countActiveInClazz(clazzId, asOfDate)
    }

    private companion object {
        private val log = LoggerFactory.getLogger(EnrollmentSupplierAdapter::class.java)
    }
}
