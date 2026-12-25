package com.kmpc.enrollment.application.query

import com.kmpc.contracts.port.ClazzQueryPort
import com.kmpc.enrollment.domain.port.BusinessClock
import com.kmpc.enrollment.domain.port.ClazzMembershipRepository
import com.kmpc.enrollment.domain.port.GuardianContactRepository
import com.kmpc.enrollment.domain.port.StudentRepository
import com.kmpc.enrollment.domain.student.studentNotFound
import org.slf4j.LoggerFactory

/**
 * 家长联系人查询服务（Phase 3.1 增量，计划 §6.2/§6.3，契约 `docs/API.md` §3.10 端点 57/61）。
 *
 * ## 两个读都是"查询期组装"，不落投影表
 *
 * 沿用 3.1 的 RM4~RM7 口径（`REFACTORING_PLAN.md:301` 的 3.4 行"读模型"仍未开工）：
 * 直接读仓储、现算派生列，**不新增投影表、不新增发件箱消费者**。§6.1 的自检结论是
 * 两个读模型的每个字段都能由 EE1/EE2/EE3~EE6/EE8~EE10 完整推出，因此将来真要落投影时
 * 不会缺字段。
 *
 * ## 主班投影**不是**在这里重算的
 *
 * 它来自 [PrimaryClazzProjection]——与端点 47 共用同一实现，避免"同一学生在两个页面
 * 显示不同主班"这种没人会写测试去覆盖的分叉。
 */
open class GuardianQueryService(
    private val guardians: GuardianContactRepository,
    private val students: StudentRepository,
    memberships: ClazzMembershipRepository,
    clazzes: ClazzQueryPort,
    private val businessClock: BusinessClock,
) {

    private val primaries = PrimaryClazzProjection(memberships, clazzes)

    /**
     * RM8：某学生的联系人清单（端点 57）。
     *
     * ## 学生不存在 ⇒ `400 + 50001`（`docs/API.md` §9.2）
     *
     * 先确认学生存在，再取联系人。若省掉这一步，**拼错 studentId** 与
     * **这个学生确实没有登记家长**都会返回 `items: []`——前端只能把"家长一个都没填"
     * 显示成正确状态，而家长会（合理）以为数据丢了。
     *
     * 返回 `items` 的顺序由仓储固定（`contactId` 升序 = 创建顺序，稳定可复现）。
     */
    open fun listByStudent(studentId: Long): GuardianContactListView {
        val student = students.findById(studentId) ?: studentNotFound(studentId)
        val items = guardians.findActiveByStudent(student.studentId).map { contact ->
            GuardianContactItem(
                contactId = contact.contactId,
                name = contact.name,
                phone = contact.phone,
                relation = contact.relation,
            )
        }
        return GuardianContactListView(studentId = student.studentId, items = items)
    }

    /**
     * RM9：按联系电话反查（端点 61）。
     *
     * ## 三步的顺序与端点 47 同纪律
     *
     * 1. 校验/归一化 `phone`（在 [GuardianSearchRequest] 的 `init` 里，非法 ⇒ `400 + 90001`）；
     * 2. `count` 拿 `total`；
     * 3. `total == 0` ⇒ **不查** items，直接空页（越界页因此返回 `items=[]`、`total` 照实）。
     *
     * 分页外壳复用 [StudentPage]（契约 §3.10 的 `{items,page,size,total,totalPages}` 逐字段一致），
     * 并**带上 `asOfDate`**：这一页的"当前主班"是时点事实，不回显用的是哪一天，前端就无法
     * 解释"昨天看到的班今天没了"（与端点 47 同一理由）。这是对 §9.1 字段表的**追加**
     * （不改既有字段），前端按未知字段忽略即可。
     *
     * ## 学生快照缺失 ⇒ 跳过该行并告警
     *
     * `student_id` 是软引用：学生行**没有**删除路径（学籍只有 `ACTIVE`/`LEFT`），
     * 所以正常情况下查得到。查不到只可能来自直接改库/恢复事故——此时 `null` 之外的任何
     * 答案都是编的，跳过并告警比编一行"姓名为空的学生"诚实。代价是这一页的
     * `items` 会比 `total` 少几条，这是数据破损下必须接受的形状（不变量被破坏时，
     * 分页外壳的两个数字本来就无法同时成立）。
     */
    open fun searchByPhone(request: GuardianSearchRequest): StudentPage<GuardianSearchItem> {
        val phone = request.normalizedPhone
        val total = guardians.countByPhone(phone)
        val asOfDate = businessClock.today()
        val items = if (total == 0L) {
            emptyList()
        } else {
            val rows = guardians.findPageByPhone(phone, offset = request.page.offset, size = request.page.size)
            val studentIds = rows.map { it.studentId }
            val studentsById = students.findByIds(studentIds).associateBy { it.studentId }
            val primariesByStudent = primaries.of(studentIds, asOfDate)
            rows.mapNotNull { contact ->
                val student = studentsById[contact.studentId]
                if (student == null) {
                    log.warn(
                        "家长反查的学生快照缺失，已跳过该行（软引用破损/恢复事故）：contactId={}、studentId={}、phone={}",
                        contact.contactId,
                        contact.studentId,
                        phone,
                    )
                    return@mapNotNull null
                }
                val primary = primariesByStudent[student.studentId]
                GuardianSearchItem(
                    studentId = student.studentId,
                    studentName = student.name,
                    studentStatus = student.status,
                    primaryClazzId = primary?.clazzId,
                    primaryClazzDisplayName = primary?.displayName,
                    contactId = contact.contactId,
                    contactName = contact.name,
                    phone = contact.phone,
                    relation = contact.relation,
                )
            }
        }
        return StudentPage(
            items = items,
            page = request.page.page,
            size = request.page.size,
            total = total,
            asOfDate = asOfDate,
        )
    }

    private companion object {
        private val log = LoggerFactory.getLogger(GuardianQueryService::class.java)
    }
}
