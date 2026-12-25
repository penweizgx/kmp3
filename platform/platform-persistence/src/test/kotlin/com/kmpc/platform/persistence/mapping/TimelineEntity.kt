package com.kmpc.platform.persistence.mapping

import com.kmpc.platform.persistence.tenant.TenantTable
import com.kmpc.platform.persistence.tenant.TenantTableScope
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime

/**
 * 时间列：`Instant` / `LocalDate` / `LocalDateTime` 三种时间类型在同一张表上的语义。
 *
 * 约定（ADR-0004 已定，这里是映射层的落地验证）：
 * - 一律用 `datetime(6)` / `date`，**不用** `timestamp`；
 * - `Instant` 由 Hibernate 按 `hibernate.jdbc.time_zone=UTC` 绑定，跨时区部署读回同一个瞬间；
 * - `LocalDate`/`LocalDateTime` 是"业务本地时间"（如排课日期），不带时区语义，原样存取。
 */
@Entity
@Table(name = "t_map_timeline")
@TenantTable(TenantTableScope.TENANT)
class TimelineEntity {

    @Id
    @Column(name = "id", nullable = false)
    var id: Long = 0

    @Column(name = "mark_at", nullable = false)
    var markAt: Instant = Instant.EPOCH

    @Column(name = "biz_date", nullable = false)
    var bizDate: LocalDate = LocalDate.of(1970, 1, 1)

    @Column(name = "local_mark", nullable = false)
    var localMark: LocalDateTime = LocalDateTime.of(1970, 1, 1, 0, 0)
}

/**
 * 主键策略探针：**显式赋值**的字符串主键（无 `@GeneratedValue`）。
 *
 * 与 [CourseEntity] 的 `IDENTITY` 自增主键对照，用于验证批量插入能力：
 * Hibernate 无法为 `IDENTITY` 做 JDBC 批处理（插入后必须立刻取回自增值），
 * 显式赋值主键则可以被批处理。
 */
@Entity
@Table(name = "t_map_seq_counter")
@TenantTable(TenantTableScope.TENANT)
class SeqCounterEntity {

    @Id
    @Column(name = "id", nullable = false)
    var id: Long = 0L

    @Column(name = "counter_value", nullable = false)
    var value: Long = 0
}

/**
 * 反例探针：所有属性都是 `val`（Kotlin 编译成 **final 字段**）但类本身有无参构造。
 *
 * 用来固化"实体属性不要用 val"这条规则：Hibernate 走字段访问时无法写 final 字段，
 * 期望**尽早抛错**而不是静默把默认值当数据。见 `KotlinMappingRulesTest`。
 */
@Entity
@Table(name = "t_map_val_probe")
@TenantTable(TenantTableScope.TENANT)
class ValFieldsEntity {

    @Id
    @Column(name = "id", nullable = false)
    val id: Long = 0

    @Column(name = "label", length = 32, nullable = false)
    val label: String = ""
}