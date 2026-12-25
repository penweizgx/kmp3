package com.kmpc.orgstructure.infrastructure.persistence

import com.kmpc.orgstructure.domain.clazz.AcademicTerm
import com.kmpc.orgstructure.domain.clazz.AcademicTermType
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

/*
 * 学期聚合（`t_academic_term`）的 JPA 映射。
 *
 * 聚合仍保持纯 Kotlin；实体只做快照搬运。逻辑表名不带租户后缀。
 */

/**
 * 学期（`t_academic_term`）：学校时间的权威解释。
 *
 * ## 三个"与领域层不一样"的映射约定（V4.4）
 *
 * 1. **`campusId` 双形态**：领域层用 `null` 表示**租户级**学期，物理列 `campus_id` 是
 *    `BIGINT NOT NULL DEFAULT 0` —— 落**哨兵 `0`**。原因见 DDL 注释：MySQL 唯一索引对 `NULL`
 *    不去重，若租户级学期存 `NULL`，`uk_term_scope_ordinal` / `uk_term_scope_name` 对它们**全部失效**。
 *    因此这里进出的边界必须成对转换（[toDomain]/写法见 [create] / [updateTerm] / 查询服务），
 *    并**兼容历史遗留的 `NULL`**（读时 `null` 与 `0` 都当租户级，写时统一写 `0`）。
 * 2. **`term_year` / `ordinal_in_year` 可空**：自由型学期两者都是 `NULL`（不占升级轴号）。
 * 3. **逻辑名 `name` ⇄ 物理列 `term_name`**：该列从 v3 起就叫 `term_name`，P2 不改列名
 *    （改名只带来无收益的迁移风险）；列宽按 C18 收窄为 `VARCHAR(64)`，**DB 列宽即契约**。
 */
@Entity
@Table(name = "t_academic_term")
@TenantTable(TenantTableScope.TENANT)
class AcademicTermEntity : OptAuditedEntity() {

    @Id
    @Column(name = "id", nullable = false)
    var id: Long = 0
        private set

    /** 物理列非空：租户级学期落哨兵 `0`，领域层看到的是 `null`。 */
    @Column(name = "campus_id", nullable = false)
    var campusId: Long = TENANT_LEVEL_CAMPUS_ID
        private set

    /** 学年标识；自由型为 `null`。 */
    @Column(name = "term_year")
    var year: Int? = null
        private set

    /** 系统排定的学年内序号（1..N）；自由型为 `null`。**不来自客户端**。 */
    @Column(name = "ordinal_in_year")
    var ordinalInYear: Int? = null
        private set

    @Enumerated(EnumType.STRING)
    @Column(name = "term_type", length = 16, nullable = false)
    var termType: AcademicTermType = AcademicTermType.PROMOTION
        private set

    @Column(name = "term_name", length = AcademicTerm.MAX_NAME_LENGTH, nullable = false)
    var name: String = ""
        private set

    @Column(name = "from_date", nullable = false)
    var fromDate: LocalDate = LocalDate.MIN
        private set

    @Column(name = "to_date", nullable = false)
    var toDate: LocalDate = LocalDate.MIN
        private set

    @Column(name = "scheme_version", nullable = false)
    var schemeVersion: Int = 0
        private set

    /** 领域层 `campusId == null`（租户级）在物理列上的表示。 */
    fun toDomainCampusId(): Long? = if (campusId == TENANT_LEVEL_CAMPUS_ID) null else campusId

    fun create(
        termId: Long,
        campusId: Long?,
        year: Int?,
        ordinalInYear: Int?,
        termType: AcademicTermType,
        name: String,
        fromDate: LocalDate,
        toDate: LocalDate,
        schemeVersion: Int,
    ) {
        id = termId
        this.campusId = campusId ?: TENANT_LEVEL_CAMPUS_ID
        this.year = year
        this.ordinalInYear = ordinalInYear
        this.termType = termType
        this.name = name
        this.fromDate = fromDate
        this.toDate = toDate
        this.schemeVersion = schemeVersion
    }

    /**
     * 修订：`name` / `year` / 边界 / 序号都可变。
     *
     * `termType`、`campusId`、`schemeVersion` 仍是**建设期事实**（不可改）；
     * `ordinalInYear` 由系统在重排后写入（见 `JpaAcademicTermRepository` 的两阶段落位）。
     */
    fun updateTerm(
        name: String,
        year: Int?,
        ordinalInYear: Int?,
        fromDate: LocalDate,
        toDate: LocalDate,
    ) {
        this.name = name
        this.year = year
        this.ordinalInYear = ordinalInYear
        this.fromDate = fromDate
        this.toDate = toDate
    }

    companion object {
        /** 租户级学期在物理列上的哨兵值（DDL：`campus_id BIGINT NOT NULL DEFAULT 0`）。 */
        const val TENANT_LEVEL_CAMPUS_ID = 0L
    }
}
