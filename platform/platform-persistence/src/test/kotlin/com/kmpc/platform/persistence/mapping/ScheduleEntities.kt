package com.kmpc.platform.persistence.mapping

import com.kmpc.platform.persistence.tenant.TenantTable
import com.kmpc.platform.persistence.tenant.TenantTableScope
import jakarta.persistence.Column
import jakarta.persistence.DiscriminatorColumn
import jakarta.persistence.DiscriminatorType
import jakarta.persistence.DiscriminatorValue
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.Id
import jakarta.persistence.Inheritance
import jakarta.persistence.InheritanceType
import jakarta.persistence.Table

/**
 * 单表继承：`sealed class` 层次 + 鉴别列。
 *
 * 用 sealed class 表达"有限多态"（点名 / 考试两类日程）在领域层很自然，
 * 映射上用 `SINGLE_TABLE` + `@DiscriminatorValue` 落地：一次查询拿到全部子类型，
 * 没有 join 成本。代价是子类专有列必须可空。
 *
 * [TenantTable] 只标在根上：子类是 `@Entity`，若注解不可继承，启动校验会把它们当成"漏标注"而拒绝启动。
 * 因此 [TenantTable] 已声明为 `@Inherited`（Java 侧）——见 `TenantTable.kt`。
 */
@Entity
@Table(name = "t_map_schedule")
@TenantTable(TenantTableScope.TENANT)
@Inheritance(strategy = InheritanceType.SINGLE_TABLE)
@DiscriminatorColumn(name = "kind", discriminatorType = DiscriminatorType.STRING, length = 20)
sealed class ScheduleEntity {

    @Id
    @Column(name = "id", nullable = false)
    var id: Long = 0

    /**
     * 枚举一律用 `@Enumerated(EnumType.STRING)` 落库。
     *
     * `ORDINAL` 把枚举写成序号：以后在枚举中间插入一个常量，历史数据的含义就整体错位，
     * 而且数据库里看到的是无意义的数字。字符串落库让数据自解释、可安全增删常量。
     */
    @Enumerated(EnumType.STRING)
    @Column(name = "status", length = 20, nullable = false)
    var status: ScheduleStatus = ScheduleStatus.PLANNED
}

/** 日程状态。 */
enum class ScheduleStatus {
    PLANNED,
    ONGOING,
    FINISHED,
}

/** 课程日程。 */
@Entity
@DiscriminatorValue("CLASS")
class ClassScheduleEntity : ScheduleEntity() {

    @Column(name = "classroom", length = 64)
    var classroom: String = ""
}

/** 考试日程。 */
@Entity
@DiscriminatorValue("EXAM")
class ExamScheduleEntity : ScheduleEntity() {

    @Column(name = "seat_no")
    var seatNo: Int = 0
}

/**
 * 连接继承：`JOINED` 下**子类各自一张物理表**（`t_map_lesson` / `t_map_video_lesson`）。
 *
 * 两张表都必须以 `t_` 开头，否则子类表不会被改写、也不会被校验拦住。
 * 这也是 [TenantTable] 必须可继承的原因：只标注根类即可覆盖整棵继承树。
 */
@Entity
@Table(name = "t_map_lesson")
@TenantTable(TenantTableScope.TENANT)
@Inheritance(strategy = InheritanceType.JOINED)
sealed class LessonEntity {

    @Id
    @Column(name = "id", nullable = false)
    var id: Long = 0

    @Column(name = "title", length = 100, nullable = false)
    var title: String = ""
}

/** 视频课时：附加时长列，落在自己的物理表上。 */
@Entity
@Table(name = "t_map_video_lesson")
class VideoLessonEntity : LessonEntity() {

    @Column(name = "duration_seconds", nullable = false)
    var durationSeconds: Int = 0
}