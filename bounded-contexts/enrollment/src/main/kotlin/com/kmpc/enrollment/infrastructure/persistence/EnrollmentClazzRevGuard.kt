package com.kmpc.enrollment.infrastructure.persistence

import com.kmpc.enrollment.application.command.EnrollmentClazzSourceRevPort
import com.kmpc.platform.persistence.tenant.TenantContext
import com.kmpc.platform.persistence.tenant.TenantTable
import com.kmpc.platform.persistence.tenant.TenantTableScope
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EntityManager
import jakarta.persistence.Id
import jakarta.persistence.LockModeType
import jakarta.persistence.Table
import org.springframework.transaction.support.TransactionSynchronizationManager

/**
 * 班级考勤来源修订锚点（D5）：防止报表发布期间并发新增主班历史行。
 *
 * 锁顺序约定：校历锁 → 本表（按 clazzId 升序）→ 学生锁（按 studentId 升序）→ 归属/月/报表锁。
 */
@Entity
@Table(name = "t_enrollment_clazz_rev")
@TenantTable(TenantTableScope.TENANT)
class EnrollmentClazzRevEntity {
    @Id
    @Column(name = "id", nullable = false)
    var id: Long = 0
        private set

    @Column(name = "clazz_id", nullable = false)
    var clazzId: Long = 0
        private set

    @Column(name = "revision", nullable = false)
    var revision: Long = 0
        private set

    fun create(clazzId: Long) {
        this.id = clazzId
        this.clazzId = clazzId
        this.revision = 0
    }

    fun bump() {
        revision += 1
    }
}

open class EnrollmentClazzRevGuard(
    private val entityManager: EntityManager,
) : EnrollmentClazzSourceRevPort {

    open fun ensureAnchor(clazzId: Long) {
        TenantContext.require()
        if (entityManager.find(EnrollmentClazzRevEntity::class.java, clazzId) == null) {
            entityManager.createNativeQuery(
                "insert into t_enrollment_clazz_rev (id, clazz_id, revision) values (:id, :clazz, 0) on duplicate key update id = id",
            ).setParameter("id", clazzId).setParameter("clazz", clazzId).executeUpdate()
        }
    }

    open fun lockShared(clazzId: Long): Long {
        TenantContext.require()
        check(TransactionSynchronizationManager.isActualTransactionActive()) { "班级来源守卫必须加入调用者事务" }
        ensureAnchor(clazzId)
        val current = entityManager.find(EnrollmentClazzRevEntity::class.java, clazzId, LockModeType.PESSIMISTIC_READ)
            ?: error("班级来源锚点创建后不可见：$clazzId")
        entityManager.refresh(current, LockModeType.PESSIMISTIC_READ)
        return current.revision
    }

    override fun bumpClazzRevisions(clazzIds: Collection<Long>) {
        if (clazzIds.isEmpty()) return
        TenantContext.require()
        if (!TransactionSynchronizationManager.isActualTransactionActive()) return
        clazzIds.distinct().sorted().forEach { clazzId ->
            ensureAnchor(clazzId)
            val current = entityManager.find(EnrollmentClazzRevEntity::class.java, clazzId, LockModeType.PESSIMISTIC_WRITE)
                ?: error("班级来源锚点创建后不可见：$clazzId")
            entityManager.refresh(current, LockModeType.PESSIMISTIC_WRITE)
            current.bump()
        }
    }

    override fun bumpOpenPrimaryClazzesOfStudent(studentId: Long) {
        TenantContext.require()
        if (!TransactionSynchronizationManager.isActualTransactionActive()) return
        val clazzIds = entityManager.createQuery(
            "select distinct m.clazzId from ClazzMembershipEntity m where m.studentId = :student and m.membershipType = :type and m.validTo is null",
            Long::class.javaObjectType,
        ).setParameter("student", studentId)
            .setParameter("type", com.kmpc.enrollment.domain.membership.MembershipType.PRIMARY)
            .resultList
        bumpClazzRevisions(clazzIds)
    }
}
