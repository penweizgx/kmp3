package com.kmpc.enrollment.infrastructure.persistence

import com.kmpc.enrollment.domain.guardian.GuardianContact
import com.kmpc.enrollment.domain.guardian.GuardianPhone
import com.kmpc.platform.persistence.jpa.OptAuditedEntity
import com.kmpc.platform.persistence.tenant.TenantTable
import com.kmpc.platform.persistence.tenant.TenantTableScope
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table

/*
 * 家长联系人的 JPA 映射（第四张 enrollment 业务表）。
 *
 * 与 `StudentEntities.kt` 同一套纪律：聚合保持纯 Kotlin（ADR-0005）；实体只做快照搬运，
 * 列与 `platform/platform-test-support/src/main/resources/kmp3-context-schema/enrollment-schema.sql`
 * **逐列一致**（模板表是 DDL 的权威，`ddl-auto=validate` 会在启动期把任何漂移打红）。
 *
 * `t_guardian_contact` 是租户级业务表：逻辑表名不带租户后缀，分表由平台的租户 SQL
 * 改写器处理；`tenant_id` 是**物理冗余**（`contactId` 已含租户号、表名已含租户号），
 * 保留它是为了让"分片串了租户"这种事故在 `select` 结果里肉眼可见，也让审计不必反解 id。
 */

/**
 * 家长联系人快照实体（`t_guardian_contact`，租户分表 `_<tenantId>`）；`student_id` 软引用无外键。
 * 继承 `OptAuditedEntity` 以 `opt_deleted` 逻辑删除，兼顾删除后同号重录（R7）与历史留痕。
 * 详述见 `docs/backend/design-notes/enrollment.md` §5.2。
 */
@Entity
@Table(name = "t_guardian_contact")
@TenantTable(TenantTableScope.TENANT)
class GuardianContactEntity : OptAuditedEntity() {

    /** 联系人 id（12 位，见 `GuardianNumbering`）。 */
    @Id
    @Column(name = "id", nullable = false)
    var id: Long = 0
        private set

    /** 归属租户（物理冗余，见文件头 KDoc）。 */
    @Column(name = "tenant_id", nullable = false)
    var tenantId: Long = 0
        private set

    /** 被联系人所属的学生（软引用）。 */
    @Column(name = "student_id", nullable = false)
    var studentId: Long = 0
        private set

    @Column(name = "name", length = GuardianContact.MAX_NAME_LENGTH)
    var name: String? = null
        private set

    @Column(name = "phone", length = GuardianPhone.LENGTH, nullable = false)
    var phone: String = ""
        private set

    @Column(name = "relation", length = GuardianContact.MAX_RELATION_LENGTH)
    var relation: String? = null
        private set

    /**
     * 建新行的唯一入口（**工厂方法而不是公开 setter**，ADR-0005）。
     *
     * `id` / `tenantId` / `studentId` 只在这里出现：聚合没有改这三项的入口，
     * 映射层若也可写，"归属哪个学生不可变"就从"代码里做不到"降级成"没人这么做"。
     */
    fun create(contact: GuardianContact) {
        id = contact.contactId
        tenantId = contact.tenantId
        studentId = contact.studentId
        refresh(contact)
    }

    /**
     * 把聚合的**可变列**刷进实体（EC9 更正 / EC10 删除走这条路）。
     *
     * 不改 `id` / `tenant_id` / `student_id`：它们标识"这是谁的行、挂在谁名下"，
     * 任何命令都不该动（更正请求里也没有这些字段）。
     *
     * 删除时调基类的 `markLogicallyDeleted(id)`：标记值是**该行自己的 id**
     * （不是布尔 1），唯一键 `(student_id, phone, opt_deleted)` 因此只约束
     * "未删除的那一条"，同一号码第二次录入也就插得进来（需求 R7）。
     */
    fun refresh(contact: GuardianContact) {
        name = contact.name
        phone = contact.phone
        relation = contact.relation
        if (contact.removed) {
            markLogicallyDeleted(id)
        }
    }

    /** 快照 → 聚合（`rehydrate` 不做守卫、不取 `removed`：JPA 路径看不到已删除行）。 */
    fun toContact(): GuardianContact = GuardianContact.rehydrate(
        contactId = id,
        tenantId = tenantId,
        studentId = studentId,
        name = name,
        phone = phone,
        relation = relation,
        version = optVersion.toLong(),
    )
}
