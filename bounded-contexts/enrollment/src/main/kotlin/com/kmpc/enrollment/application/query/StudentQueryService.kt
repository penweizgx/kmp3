package com.kmpc.enrollment.application.query

import com.kmpc.contracts.port.ClazzQueryPort
import com.kmpc.enrollment.domain.port.BusinessClock
import com.kmpc.enrollment.domain.port.ClazzMembershipRepository
import com.kmpc.enrollment.domain.port.StudentRepository
import com.kmpc.enrollment.domain.student.Student
import com.kmpc.enrollment.domain.student.StudentListFilter
import org.springframework.transaction.annotation.Transactional

/**
 * 学生列表查询服务（端点 47）：先校验排序白名单，再 `count`，`total == 0` 直接返回空页。
 * 主班投影复用 [PrimaryClazzProjection] 批量派生（多于一条有效主班返回 `null` 并告警）。
 * 详述见 `docs/backend/design-notes/enrollment.md` §3.1。
 */
open class StudentQueryService(
    private val students: StudentRepository,
    memberships: ClazzMembershipRepository,
    clazzes: ClazzQueryPort,
    private val businessClock: BusinessClock,
) {

    private val primaries = PrimaryClazzProjection(memberships, clazzes)

    /** 按过滤条件分页查询。 */
    open fun list(filter: StudentListFilter, request: StudentPageRequest): StudentPageView {
        val sorts = StudentSorts.parse(request.sort)
        val asOfDate = businessClock.today()
        val total = students.countByFilter(filter, asOfDate)
        val items = if (total == 0L) {
            emptyList()
        } else {
            val rows = students.findPageByFilter(
                filter = filter,
                sorts = sorts,
                offset = request.offset,
                size = request.size,
                asOfDate = asOfDate,
            )
            val byStudent = primaries.of(rows.map { it.studentId }, asOfDate)
            rows.map { it.toListItem(byStudent[it.studentId]) }
        }
        return StudentPageView(
            items = items,
            page = request.page,
            size = request.size,
            total = total,
            asOfDate = asOfDate,
        )
    }

    @Transactional("tenantTransactionManager", readOnly = true)
    open fun unassigned(keyword: String?, request: StudentPageRequest): StudentPageView {
        val filter = StudentListFilter.of(keyword = keyword, status = "ACTIVE")
        val asOfDate = businessClock.today()
        val offset = (request.page.toLong() - 1) * request.size
        val pageIds = mutableListOf<Long>()
        var total = 0L
        var lastId = 0L
        val batchSize = 200

        // 班级有效终点由组织端口提供，逐批判定后再累计符合条件的学生。
        do {
            val ids = students.findIdsAfter(filter, lastId, batchSize)
            val assignedOrUnknown = primaries.assignedOrUnknown(ids, asOfDate)
            for (id in ids) {
                if (id in assignedOrUnknown) continue
                if (total >= offset && pageIds.size < request.size) pageIds += id
                total++
            }
            lastId = ids.lastOrNull() ?: lastId
        } while (ids.size == batchSize)
        val byId = students.findByIds(pageIds).associateBy { it.studentId }
        val items = pageIds.map { byId.getValue(it).toListItem(null) }
        return StudentPageView(items, request.page, request.size, total, asOfDate)
    }

    private fun Student.toListItem(primary: PrimaryClazz?): StudentListItem = StudentListItem(
        studentId = studentId,
        name = name,
        gender = gender,
        birthDate = birthDate,
        status = status,
        primaryClazzId = primary?.clazzId,
        primaryClazzDisplayName = primary?.displayName,
    )
}
