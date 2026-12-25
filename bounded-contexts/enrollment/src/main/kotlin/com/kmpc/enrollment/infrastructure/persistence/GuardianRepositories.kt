package com.kmpc.enrollment.infrastructure.persistence

import com.kmpc.contracts.security.CampusContext
import com.kmpc.enrollment.domain.guardian.GuardianContact
import com.kmpc.enrollment.domain.guardian.GuardianNumbering
import com.kmpc.enrollment.domain.guardian.duplicateGuardianPhone
import com.kmpc.enrollment.domain.port.GuardianContactRepository
import jakarta.persistence.EntityManager
import jakarta.persistence.LockModeType
import org.springframework.stereotype.Repository

/*
 * 家长联系人仓储的 JPA 适配器（ADR-0006：适配器在 infrastructure，端口在 domain）。
 *
 * 与 `JpaStudentRepository` 同一套实现纪律，逐条照抄而不是重新发明：
 *
 * - `@Repository` 不只是标记：异常翻译由 `PersistenceExceptionTranslationPostProcessor`
 *   在这道代理边界上发生（`isIntegrityViolation` 的 KDoc 解释了为什么这决定了
 *   "方法体内抓到的是 Hibernate 的 ConstraintViolationException"）；
 * - 查询全部走 JPQL（实体上的 `@SQLRestriction("opt_deleted = 0")` 自动生效），
 *   只有"已发放过的最大序号"用原生 SQL——因为要**含逻辑删除行**，而 JPQL 路径看不到它们；
 * - `save` 按 id 是否存在区分插入/更新，并按 Hibernate 的乐观锁版本回填聚合版本。
 */

/**
 * `t_guardian_contact` 的 JPA 仓储。
 *
 * ## 为什么这里有三个"读"的变体
 *
 * [findById] 是普通读（EC9/EC10 用来拿 `studentId`）、[findByIdForUpdate] 是当前读
 * （加锁重读，消除旧读视图）、[findActiveByStudentAndPhone] 是唯一性预检——三者的
 * **隔离级别语义不同**，合并成一个方法就会让"什么时候需要当前读"变得不可见。
 *
 * ## 唯一性预检**不代替**数据库唯一键
 *
 * `UNIQUE KEY uk_guardian_contact_student_phone (student_id, phone, opt_deleted)` 是最后一道
 * 防线：调用方锁学生行只在"所有写路径都遵守同锁"时成立，而直接改库/新写路径不受此约束。
 * 预检命中的表现是业务错误（`400 + 90001`），唯一键命中的表现是同一句话的竞态版本——
 * 见 `GuardianCommandHandler` 对完整性违例的处理。
 */
@Repository
class JpaGuardianContactRepository(
    private val entityManager: EntityManager,
) : GuardianContactRepository {

    override fun findById(contactId: Long): GuardianContact? =
        entityManager.find(GuardianContactEntity::class.java, contactId)?.toContact()

    override fun findByIdForUpdate(contactId: Long): GuardianContact? =
        entityManager
            .find(GuardianContactEntity::class.java, contactId, LockModeType.PESSIMISTIC_WRITE)
            ?.toContact()

    override fun findActiveByStudentAndPhone(studentId: Long, phone: String): GuardianContact? =
        entityManager
            .createQuery(
                "select g from GuardianContactEntity g " +
                    "where g.studentId = :studentId and g.phone = :phone",
                GuardianContactEntity::class.java,
            )
            .setParameter("studentId", studentId)
            .setParameter("phone", phone)
            .resultList
            .firstOrNull()
            ?.toContact()

    override fun findActiveByStudent(studentId: Long): List<GuardianContact> =
        entityManager
            .createQuery(
                "select g from GuardianContactEntity g " +
                    "where g.studentId = :studentId order by g.id asc",
                GuardianContactEntity::class.java,
            )
            .setParameter("studentId", studentId)
            .resultList
            .map { it.toContact() }

    private fun byPhoneClause(): String =
        "where g.phone = :phone and (:campus is null or g.studentId in " +
            "(select s.id from StudentEntity s where s.campusId = :campus))"

    override fun findPageByPhone(phone: String, offset: Int, size: Int): List<GuardianContact> =
        entityManager
            .createQuery(
                // 按 `studentId` 升序（计划 §6.3）：同一号码在每个学生下**至多一条**
                // （唯一键 `(student_id, phone, opt_deleted)`），所以这个顺序天然唯一、
                // 翻页不会重复/漏行；用 `contactId` 排则与"响应里按学生排列"的读法不一致。
                "select g from GuardianContactEntity g " +
                    byPhoneClause() + " order by g.studentId asc",
                GuardianContactEntity::class.java,
            )
            .setParameter("phone", phone)
            .setParameter("campus", CampusContext.currentId())
            .setFirstResult(offset)
            .setMaxResults(size)
            .resultList
            .map { it.toContact() }

    override fun countByPhone(phone: String): Long {
        val count = entityManager
            .createQuery(
                "select count(g) from GuardianContactEntity g " + byPhoneClause(),
            )
            .setParameter("phone", phone)
            .setParameter("campus", CampusContext.currentId())
            .singleResult
        return (count as Number).toLong()
    }

    /**
     * 本租户已发放过的最大序号（含逻辑删除行）。
     *
     * 走原生 SQL 是**刻意的**：`@SQLRestriction` 会把已删除行藏起来，而"序号发到几号"
     * 必须把历史行算进去——漏算就会让下一个新联系人撞上一个已删除行占过的 `contactId`
     * （`save` 的"已存在 ⇒ 刷新"分支会**静默覆盖**那条历史行）。
     *
     * `t_guardian_contact` 是租户表，原生 SQL 由平台的租户改写器补分表后缀（与
     * `JpaStudentRepository.maxIssuedStudentSequence` 同一处机制，架构守卫已覆盖）。
     */
    override fun maxIssuedGuardianSequence(): Int {
        val maxId = entityManager
            .createNativeQuery("select coalesce(max(id), 0) from t_guardian_contact")
            .singleResult as Number
        val value = maxId.toLong()
        return if (value == 0L) 0 else GuardianNumbering.guardianContactSequenceOf(value)
    }

    override fun save(contact: GuardianContact) {
        val managed = entityManager.find(GuardianContactEntity::class.java, contact.contactId)
        if (managed == null) {
            val created = GuardianContactEntity()
            created.create(contact)
            try {
                entityManager.persist(created)
                entityManager.flush()
            } catch (exception: RuntimeException) {
                // ⚠️ 唯一键 `(student_id, phone, opt_deleted)` 的**竞态**版本：
                // 命令处理器已锁学生行并做过预检，但预检是普通读（`REPEATABLE READ` 读视图
                // 由幂等预留建立），并发下可能看不到另一事务刚插入的行 ⇒ 落到唯一键上。
                // 这里把它翻译成与预检**同一句业务错误**（`400 + 90001`），而不是让
                // 数据完整性违例以 500 的形状漏给前端（客户端要能按 code 分支，见 API.md §一）。
                // 拿到的是 Hibernate 的 `ConstraintViolationException`，异常翻译在本方法**退出**时才发生，
                // 所以按原因链判断（与 StudentRepositories 的幂等预留同一套逻辑，复用同一个实现）。
                if (!exception.isIntegrityViolation()) throw exception
                duplicateGuardianPhone(contact.studentId, contact.phone)
            }
            contact.markPersistedIfNewer(created.optVersion.toLong())
        } else {
            managed.refresh(contact)
            entityManager.flush()
            contact.markPersistedIfNewer(managed.optVersion.toLong())
        }
    }
}
