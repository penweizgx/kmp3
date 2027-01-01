package com.kmpc.orgstructure.infrastructure.persistence

import com.kmpc.contracts.vo.ClazzStatus
import com.kmpc.contracts.vo.ClazzType
import com.kmpc.orgstructure.application.clazz.ClazzCommandResult
import com.kmpc.orgstructure.domain.clazz.Clazz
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
 * V4 单层班级的 JPA 映射。
 *
 * 聚合保持纯 Kotlin（ADR-0005）；实体只做快照搬运，各列与
 * `platform/platform-test-support/src/main/resources/kmp3-context-schema/org-schema.sql` 的
 * `t_clazz` **逐列一致**（模板表是 DDL 的权威，`ddl-auto=validate` 会在启动期把任何漂移打红）。
 *
 * ## 三个"刻意没有"的语义（V4 的核心简化）
 *
 * - **没有 `from_date` / `to_date`**：班级不维护在读期起止日期（C4），时间容器是学期
 *   （`start_term_id` / `end_term_id`）；`closed_date` 仅记录最近一次结班的业务日期用于展示/归档分组/排序；
 * - **没有 `head_teacher_id`**：班主任与任教是 staffing 的任教段，不是班级属性；
 * - **没有 name 唯一键**：展示名唯一是**派生规则**（升级制的展示名含年级，随学年变化），
 *   静态唯一键既拦不住"远期撞名"也会在班级升级后失效 ⇒ 查重走 `ClazzRuleQueryPort`。
 *
 * `t_clazz` 是租户级业务表：逻辑表名不带租户后缀，分表由平台的租户 SQL 改写器处理。
 */
@Entity
@Table(name = "t_clazz")
@TenantTable(TenantTableScope.TENANT)
class ClazzEntity : OptAuditedEntity() {

    /** 班级 id：`校区 id × 100000 + 下级序号(5)`，与同校区的部门共用序号空间。 */
    @Id
    @Column(name = "id", nullable = false)
    var id: Long = 0
        private set

    /** 归属校区 id（聚合间只存 ID 列，不映射关联）。 */
    @Column(name = "campus_id", nullable = false)
    var campusId: Long = 0
        private set

    /** `PROMOTION` 升级制 / `NON_PROMOTION` 非升级制；建班后不可改。 */
    @Enumerated(EnumType.STRING)
    @Column(name = "clazz_type", length = 16, nullable = false)
    var clazzType: ClazzType = ClazzType.PROMOTION
        private set

    /** 班级名（列宽 64 = 契约，C18）；升级制不得含年级名，由应用层校验。 */
    @Column(name = "name", length = Clazz.MAX_NAME_LENGTH, nullable = false)
    var name: String = ""
        private set

    /** 非升级制的静态年级；学校类校区取年级域 `code`，培训机构为自由文本。 */
    @Column(name = "grade_level", length = Clazz.MAX_GRADE_LEVEL_LENGTH)
    var gradeLevel: String? = null
        private set

    /** 升级制的起始年级（`GradeLevel.code`）；非升级制恒为 `null`。 */
    @Column(name = "start_grade_level", length = 16)
    var startGradeLevel: String? = null
        private set

    /** 起始学期 id（所有类型必填）；同时是升级制班级的年级锚点。 */
    @Column(name = "start_term_id", nullable = false)
    var startTermId: Long = 0
        private set

    /** 结束学期 id；`null` = 长期存在（升级制常态）。可为自由型学期，结束语义只用它的 `to_date`。 */
    @Column(name = "end_term_id")
    var endTermId: Long? = null
        private set

    /** `ACTIVE` 可招生 / `CLOSED` 已结班（只有两态，时间语义由读侧 `timeStatus` 派生）。 */
    @Enumerated(EnumType.STRING)
    @Column(name = "status", length = 16, nullable = false)
    var status: ClazzStatus = ClazzStatus.ACTIVE
        private set

    /** 最近一次结班的业务日期（仅用于展示/归档分组/排序，不参与在读期推导；重开时置 `null`）。 */
    @Column(name = "closed_date")
    var closedDate: LocalDate? = null
        private set

    /** 容量；`null` = 未设置。人数守卫在 enrollment 侧，班级聚合自身不做人数校验。 */
    @Column(name = "capacity")
    var capacity: Int? = null
        private set

    /**
     * 建新行的唯一入口（**工厂方法而不是公开 setter**，ADR-0005）。
     *
     * `campusId` / `clazzType` / `startGradeLevel` / `startTermId` 只在这里出现：
     * 聚合没有任何修改它们的入口，映射层若也可写，这条不变量就从"代码里做不到"
     * 降级成"没人这么做"。
     */
    fun create(
        clazzId: Long,
        campusId: Long,
        clazzType: ClazzType,
        name: String,
        gradeLevel: String?,
        startGradeLevel: String?,
        startTermId: Long,
        endTermId: Long?,
        status: ClazzStatus,
        capacity: Int?,
        closedDate: LocalDate? = null,
    ) {
        id = clazzId
        this.campusId = campusId
        this.clazzType = clazzType
        this.name = name
        this.gradeLevel = gradeLevel
        this.startGradeLevel = startGradeLevel
        this.startTermId = startTermId
        this.endTermId = endTermId
        this.status = status
        this.closedDate = closedDate
        this.capacity = capacity
    }

    /**
     * 更新**可变**字段（改名 / 容量 / 结束学期 / 非升级制年级 / 状态）。
     *
     * 参数里刻意没有不可变字段（同 [create] 的理由）；逻辑删除与乐观锁列由
     * [OptAuditedEntity] 统一维护，业务与映射代码都不碰。
     */
    fun updateClazz(
        name: String,
        gradeLevel: String?,
        endTermId: Long?,
        status: ClazzStatus,
        capacity: Int?,
        closedDate: LocalDate? = null,
    ) {
        this.name = name
        this.gradeLevel = gradeLevel
        this.endTermId = endTermId
        this.status = status
        this.closedDate = closedDate
        this.capacity = capacity
    }

    override fun toString(): String = "ClazzEntity(id=$id, campusId=$campusId, type=$clazzType, status=$status)"
}

/** JSON 列里的班级命令首次执行的事件类型。 */
data class ClazzCommandEventTypesJson(
    val eventTypes: List<String> = emptyList(),
)

/**
 * 班级命令幂等记录（`t_clazz_command`，模板表 + 租户分表 `_<tenantId>`）。
 *
 * 表名曾带版本后缀（`t_clazz_v3_command`）：C20 去版本化时**只改名、表与列原样保留**
 * （`scripts/migrate-clazz-v4.sh` 第 4 步负责，改名前后逐列一致）。索引名仍留旧字样，属已记录的例外。
 *
 * 预留行在业务事务内插入；`RESERVED` 表示命令尚未完成，`COMPLETED` 才允许复用首次结果。
 */
@Entity
@Table(name = "t_clazz_command")
@TenantTable(TenantTableScope.TENANT)
class ClazzCommandEntity : OptAuditedEntity() {

    @Id
    @Column(name = "id", nullable = false)
    var commandId: java.util.UUID = java.util.UUID(0, 0)
        private set

    @Column(name = "tenant_id", nullable = false)
    var tenantId: Long = 0
        private set

    @Column(name = "command_name", length = 80, nullable = false)
    var commandName: String = ""
        private set

    @Column(name = "command_status", length = 16, nullable = false)
    var commandStatus: String = "RESERVED"
        private set

    @Column(name = "aggregate_id", length = 64)
    var aggregateId: String? = null
        private set

    @Column(name = "aggregate_version")
    var aggregateVersion: Long? = null
        private set

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "event_types", nullable = false, columnDefinition = "json")
    var eventTypes: ClazzCommandEventTypesJson = ClazzCommandEventTypesJson()
        private set

    @Column(name = "trace_id", length = 64)
    var traceId: String? = null
        private set

    @Column(name = "requested_at", nullable = false, columnDefinition = "datetime(6)")
    var requestedAt: Instant = Instant.EPOCH
        private set

    fun create(
        commandId: java.util.UUID,
        tenantId: Long,
        commandName: String,
        traceId: String?,
        requestedAt: Instant,
    ) {
        this.commandId = commandId
        this.tenantId = tenantId
        this.commandName = commandName
        this.commandStatus = "RESERVED"
        this.traceId = traceId
        this.requestedAt = requestedAt
        this.eventTypes = ClazzCommandEventTypesJson()
    }

    fun complete(result: ClazzCommandResult) {
        require(commandStatus == "RESERVED") { "幂等命令状态不允许从 $commandStatus 完成" }
        aggregateId = result.aggregateId
        aggregateVersion = result.version
        eventTypes = ClazzCommandEventTypesJson(result.eventTypes)
        commandStatus = "COMPLETED"
    }
}
