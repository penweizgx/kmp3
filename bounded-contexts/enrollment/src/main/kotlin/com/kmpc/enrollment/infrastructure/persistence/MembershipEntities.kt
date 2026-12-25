package com.kmpc.enrollment.infrastructure.persistence

import com.kmpc.enrollment.domain.membership.ClazzMembership
import com.kmpc.enrollment.domain.membership.MembershipType
import com.kmpc.platform.persistence.jpa.OptAuditedEntity
import com.kmpc.platform.persistence.tenant.TenantTable
import com.kmpc.platform.persistence.tenant.TenantTableScope
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.time.LocalDate

/**
 * 归属快照实体（`t_clazz_membership`，租户分表 `_<tenantId>`）：`student_id`/`clazz_id` 软引用无外键。
 * 刻意无唯一键（MySQL 无区间排他约束，Q3 裁决），主班不重叠由应用层锁学籍行保障。
 * 详述见 `docs/backend/design-notes/enrollment.md` §5.3。
 */
@Entity
@Table(name = "t_clazz_membership")
@TenantTable(TenantTableScope.TENANT)
class ClazzMembershipEntity : OptAuditedEntity() {

    /** 归属 id（12 位，见 `MembershipNumbering`）。 */
    @Id
    @Column(name = "id", nullable = false)
    var id: Long = 0
        private set

    /** 归属租户（物理冗余）。 */
    @Column(name = "tenant_id", nullable = false)
    var tenantId: Long = 0
        private set

    @Column(name = "student_id", nullable = false)
    var studentId: Long = 0
        private set

    @Column(name = "clazz_id", nullable = false)
    var clazzId: Long = 0
        private set

    @Enumerated(EnumType.STRING)
    @Column(name = "membership_type", length = 16, nullable = false)
    var membershipType: MembershipType = MembershipType.AUXILIARY
        private set

    @Column(name = "valid_from", nullable = false)
    var validFrom: LocalDate = LocalDate.EPOCH
        private set

    /** 结束日（含）；`null` = 仍然开放。 */
    @Column(name = "valid_to")
    var validTo: LocalDate? = null
        private set

    /**
     * 展示用的年级覆盖值。
     *
     * ⚠️ 映射层只搬运、不做业务判断；**任何守卫都不得读这一列**
     * （`docs/ddd-modeling-v4/enrollment/PLAN.md` §4.2：快照类字段可以物理留列，
     * 但"这个学生几年级"必须由读模型从班级与学期派生）。
     */
    @Column(name = "grade_override", length = ClazzMembership.MAX_GRADE_OVERRIDE_LENGTH)
    var gradeOverride: String? = null
        private set

    @Column(name = "source_command_id", length = 36, nullable = false)
    var sourceCommandId: String = ""
        private set

    @Column(name = "transferred_from_membership_id")
    var transferredFromMembershipId: Long? = null
        private set

    /**
     * 建新行的唯一入口（工厂方法而不是公开 setter，ADR-0005）。
     *
     * `id` / `tenant_id` 只在这里出现：归属没有改 id 的入口。
     */
    fun create(membership: ClazzMembership) {
        id = membership.membershipId
        tenantId = membership.tenantId
        transferredFromMembershipId = membership.pendingEvents
            .filterIsInstance<com.kmpc.enrollment.domain.membership.ClazzMembershipTransferredEvt>()
            .singleOrNull()?.fromMembershipId
        refresh(membership)
    }

    /**
     * 把聚合的**可变列**刷进实体。
     *
     * `valid_to` 的写入**只允许从 `null` 写到某个日期**（闭合是终态，不变量 ⑥）：
     * 领域层由 `ClazzMembership.close/closeForTransfer` 先行保证（已闭合 ⇒ `50004`），
     * 这里再挡一次，是为了让"闭合被覆盖"这件事在**映射层**也不可能悄悄发生
     * （例如将来的某个新调用点绕过聚合直接改这一列）。已闭合的行再次刷新成同一个日期是允许的
     * （幂等重放路径会走到这里）。
     */
    fun refresh(membership: ClazzMembership) {
        val nextValidTo = membership.validTo
        require(validTo == null || nextValidTo == null || validTo == nextValidTo) {
            "归属已闭合，valid_to 不得覆盖：membershipId=$id、既有 validTo=$validTo、待写入=$nextValidTo"
        }
        studentId = membership.studentId
        clazzId = membership.clazzId
        membershipType = membership.membershipType
        validFrom = membership.validFrom
        validTo = nextValidTo
        gradeOverride = membership.gradeOverride
        sourceCommandId = membership.sourceCommandId
    }
}
