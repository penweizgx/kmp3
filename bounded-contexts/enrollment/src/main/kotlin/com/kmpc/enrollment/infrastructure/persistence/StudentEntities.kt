package com.kmpc.enrollment.infrastructure.persistence

import com.kmpc.contracts.security.CampusContext
import com.kmpc.enrollment.application.command.EnrollmentCommandResult
import com.kmpc.enrollment.domain.student.Student
import com.kmpc.enrollment.domain.student.StudentStatus
import com.kmpc.platform.persistence.jpa.OptAuditedEntity
import com.kmpc.platform.persistence.tenant.TenantTable
import com.kmpc.platform.persistence.tenant.TenantTableScope
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.time.Instant
import java.time.LocalDate
import org.hibernate.annotations.JdbcTypeCode
import org.hibernate.type.SqlTypes

/*
 * enrollment 的 JPA 映射。
 *
 * 聚合保持纯 Kotlin（ADR-0005）；实体只做快照搬运，列与
 * `platform/platform-test-support/src/main/resources/kmp3-context-schema/enrollment-schema.sql`
 * **逐列一致**（模板表是 DDL 的权威，`ddl-auto=validate` 会在启动期把任何漂移打红 ——
 * 少一列、名字拼错、类型不兼容都会让应用起不来，而不是等到某次查询才炸）。
 *
 * 两张表都是租户级业务表：逻辑表名不带租户后缀，分表由平台的租户 SQL 改写器处理；
 * `tenant_id` 是**物理冗余**（`studentId` 已含租户号、表名已含租户号），保留它是为了让
 * "分片串了租户"这种事故在 `select` 结果里肉眼可见，也让审计不必反解 id。
 */

/**
 * 学籍快照（`t_student`，模板表 + 租户分表 `_<tenantId>`）。
 *
 * ## 列与设计的一一对应
 *
 * | 列 | 聚合字段 | 说明 |
 * |---|---|---|
 * | `id` | `studentId` | PK，`租户号(7) × 100000 + 学生序号(5)` |
 * | `tenant_id` | `tenantId` | 物理冗余，审计与"分片串租户"自查 |
 * | `name` | `name` | 已 trim，非空 |
 * | `gender` | `gender` | 自由文本，`null` = 未填 |
 * | `birth_date` | `birthDate` | `null` = 未填 |
 * | `status` | `status` | `ACTIVE` / `LEFT` |
 *
 * **没有班级列**：归属是另一个聚合（`t_clazz_membership`，S2）；本表的任何查询都不与班级表关联。
 */
@Entity
@Table(name = "t_student")
@TenantTable(TenantTableScope.TENANT)
class StudentEntity : OptAuditedEntity() {

    @Column(name = "campus_id", updatable = false)
    var campusId: Long? = null
        private set

    /** 学生 id（12 位，见 `StudentNumbering`）。 */
    @Id
    @Column(name = "id", nullable = false)
    var id: Long = 0
        private set

    /** 归属租户（物理冗余，见文件头 KDoc）。 */
    @Column(name = "tenant_id", nullable = false)
    var tenantId: Long = 0
        private set

    @Column(name = "name", length = Student.MAX_NAME_LENGTH, nullable = false)
    var name: String = ""
        private set

    @Column(name = "gender", length = Student.MAX_GENDER_LENGTH)
    var gender: String? = null
        private set

    @Column(name = "birth_date")
    var birthDate: LocalDate? = null
        private set

    @Enumerated(EnumType.STRING)
    @Column(name = "status", length = 16, nullable = false)
    var status: StudentStatus = StudentStatus.ACTIVE
        private set

    /**
     * 建新行的唯一入口（**工厂方法而不是公开 setter**，ADR-0005）。
     *
     * `id` / `tenantId` 只在这里出现：聚合没有改 id 的入口，映射层若也可写，
     * "id 不可变"就从"代码里做不到"降级成"没人这么做"。
     */
    fun create(student: Student) {
        campusId = CampusContext.currentId()
        id = student.studentId
        tenantId = student.tenantId
        refresh(student)
    }

    /**
     * 把聚合的**可变列**刷进实体（离校 EC5 / 更正 EC7 走这条路）。
     *
     * 不改 `id` / `tenant_id`：它们标识"这是谁的行"，任何命令都不该动。
     */
    fun refresh(student: Student) {
        name = student.name
        gender = student.gender
        birthDate = student.birthDate
        status = student.status
    }
}

/**
 * 命令幂等记录（`t_enrollment_command`，模板表 + 租户分表 `_<tenantId>`）。
 *
 * 形状与 `org` 的 `t_clazz_command` 一致（Q2 裁决：新建本表，不跨域借 org 的表）：
 * 预留行在业务事务内插入，`RESERVED` 表示命令尚未完成，`COMPLETED` 才允许复用首次结果。
 *
 * ## 为什么 `event_types` 存 JSON 而不是关联表
 *
 * 回执是**一次命令的结果快照**，只按 `commandId` 整取，从不按事件类型反查；
 * 拆成子表只会换来一次 join 和一份不会有人用的索引。用 JSON 列（Hibernate 的
 * `@JdbcTypeCode(SqlTypes.JSON)`）是既有作法，也便于将来加"回执补充字段"而不改表结构。
 */
@Entity
@Table(name = "t_enrollment_command")
@TenantTable(TenantTableScope.TENANT)
class EnrollmentCommandEntity : OptAuditedEntity() {

    @Column(name = "campus_id", updatable = false)
    var campusId: Long? = null
        private set

    @Id
    @Column(name = "id", nullable = false)
    var commandId: java.util.UUID = java.util.UUID(0, 0)
        private set

    @Column(name = "tenant_id", nullable = false)
    var tenantId: Long = 0
        private set

    /** 命令名（`EnrollmentCommandNames`，如 `EC1_REGISTER_STUDENT`）。 */
    @Column(name = "command_name", length = 80, nullable = false)
    var commandName: String = ""
        private set

    /** `RESERVED` / `COMPLETED`。 */
    @Column(name = "command_status", length = 16, nullable = false)
    var commandStatus: String = STATUS_RESERVED
        private set

    /** 首次执行的聚合 id（`studentId` 的字符串形态）；`RESERVED` 时为 `null`。 */
    @Column(name = "aggregate_id", length = 64)
    var aggregateId: String? = null
        private set

    /** 首次执行的聚合版本；`RESERVED` 时为 `null`。 */
    @Column(name = "aggregate_version")
    var aggregateVersion: Long? = null
        private set

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "event_types", nullable = false, columnDefinition = "json")
    var eventTypes: EnrollmentCommandEventTypesJson = EnrollmentCommandEventTypesJson()
        private set

    /** 调用方链路号（可空）；只为排障，不参与任何判定。 */
    @Column(name = "trace_id", length = 64)
    var traceId: String? = null
        private set

    /** 命令的受理时间（由调用方给出，不是"写库时刻"）。 */
    @Column(name = "requested_at", nullable = false, columnDefinition = "datetime(6)")
    var requestedAt: Instant = Instant.EPOCH
        private set

    /** 预留（`RESERVED`）。同一事务内 `flush` 后，并发重入会撞 `id` 唯一键。 */
    fun create(commandId: java.util.UUID, tenantId: Long, commandName: String, traceId: String?, requestedAt: Instant) {
        campusId = CampusContext.currentId()
        this.commandId = commandId
        this.tenantId = tenantId
        this.commandName = commandName
        this.commandStatus = STATUS_RESERVED
        this.traceId = traceId
        this.requestedAt = requestedAt
    }

    /** 完成（`COMPLETED`）+ 记下首次结果。重复完成是编程错误。 */
    fun complete(result: EnrollmentCommandResult) {
        require(commandStatus == STATUS_RESERVED) {
            "命令幂等记录不是 RESERVED 状态，不能重复完成：commandId=$commandId、status=$commandStatus"
        }
        aggregateId = result.aggregateId
        aggregateVersion = result.version
        eventTypes = EnrollmentCommandEventTypesJson(
            eventTypes = result.eventTypes,
            changedFields = result.changedFields,
            relatedContacts = result.relatedContacts.map { contact ->
                RelatedGuardianContactJson(
                    contactId = contact.contactId,
                    name = contact.name,
                    phone = contact.phone,
                    relation = contact.relation,
                )
            },
        )
        commandStatus = STATUS_COMPLETED
    }

    companion object {

        /** 已预留、未完成。 */
        const val STATUS_RESERVED = "RESERVED"

        /** 已完成，可复用首次结果。 */
        const val STATUS_COMPLETED = "COMPLETED"
    }
}

/**
 * `t_enrollment_command.event_types` 的 JSON 形状（与 org 的 `ClazzCommandEventTypesJson` 同形）。
 *
 * ## 为什么 `changedFields` 也住在这里
 *
 * EC7 更正的回执带 `changedFields`，而"本次真正改了哪几项"无法从当前值重算（第一次执行后
 * 值就变了）；给"重放要返回首次结果"留活路只有两条：加一列，或把它塞进已有的 JSON 列。
 * 3.1 的纪律是"不新增表、不为一个回执字段加列"（`PLAN.md` §4.4），因此选择后者：
 * 该列本来就是"这条命令首次回执的可重建部分"，只是名字沿用 S1 已定的 `event_types`。
 * 缺省为空表 ⇒ 老的（EC1~EC6 的）记录反序列化后 `changedFields` 为 `[]`，不受影响。
 */
data class EnrollmentCommandEventTypesJson(
    val eventTypes: List<String> = emptyList(),
    val changedFields: List<String> = emptyList(),
    /**
     * EC1 建档（端点 48）**首次执行**时一并创建的联系人摘要（2026-10-15 增量二）。
     *
     * 为什么也住在这里：[relatedContacts] 与 [changedFields] 是同一类东西——
     * "本次命令的补充事实"，无法由当前库状态重算（建档后再用端点 58 加一条，
     * 就分不出哪几条是建档时录的）。缺省空表 ⇒ 增量一及更早的记录反序列化后为空表，不受影响
     * （**不做数据迁移**，`GUARDIAN-PLAN.md` §16.3 K8）。
     */
    val relatedContacts: List<RelatedGuardianContactJson> = emptyList(),
)

/** [EnrollmentCommandEventTypesJson.relatedContacts] 的元素形状（端点 48 回执的 `guardians[]`）。 */
data class RelatedGuardianContactJson(
    val contactId: Long = 0L,
    val name: String? = null,
    val phone: String = "",
    val relation: String? = null,
)
