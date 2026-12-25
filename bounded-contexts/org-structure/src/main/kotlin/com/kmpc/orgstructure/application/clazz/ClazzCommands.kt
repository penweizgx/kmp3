package com.kmpc.orgstructure.application.clazz

import com.kmpc.contracts.vo.ClazzType
import com.kmpc.platform.domain.requireInvariant
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/*
 * V4 单层班级模型的写命令（OC5~OC8）。
 *
 * ## 命令元数据与幂等为什么复用学期侧那一套
 *
 * `meta` 用 [ClazzCommandMeta]、回执用 `ClazzCommandResult`、幂等走
 * `ClazzCommandIdempotencyStore`（表 `t_clazz_command`）：全班次只有一个
 * commandId 语义与一张幂等表，两族共用同一套类型；再另建一套同义类型只会变成"合并两个类"。
 * （这三个名字原先带 `V3` 后缀，P2-3d 按 README §1.6-C20 去版本化后就是现在这样；
 * 学期族的命令见 `AcademicTermCommands.kt`。）
 *
 * ## 不可改的字段为什么"不在命令里"
 *
 * `campusId` / `clazzType` / `startGradeLevel` / `startTermId` 一经创建不可修改
 * （§4.3 不变量 8）。它们**不出现**在任何修订命令的参数里，于是这条不变量是编译器守着的，
 * 而不是靠处理器记得拒绝——要换校区或换类型，正确做法是结班 + 新建（改历史会让已发生的
 * 归属与任教指向一个不同的班级）。
 */

/**
 * OC5 建班。
 *
 * [startGradeLevel] 与 [gradeLevel] 互斥：升级制给前者（必填，且须落在校区年级域内），
 * 非升级制给后者（静态标签，可空）。两者都给（或不给）由聚合按类型拒绝。
 *
 * [endTermId] 可空 = 长期存在（升级制常态）；给了就必须不早于 [startTermId]。
 */
data class OpenClazzCmd(
    val meta: ClazzCommandMeta,
    val campusId: Long,
    val clazzType: ClazzType,
    val name: String,
    /** 起始学期（所有类型必填）；升级制班级要求它是**升级型**学期。 */
    val startTermId: Long,
    /** 升级制的起始年级（`GradeLevel.code`）。 */
    val startGradeLevel: String? = null,
    /** 非升级制的静态年级标签（学校类校区上取年级域 `code`，培训机构为自由文本）。 */
    val gradeLevel: String? = null,
    val endTermId: Long? = null,
    /** 容量；`null` = 未设置。取值 `1..999`（C18）。 */
    val capacity: Int? = null,
)

/**
 * OC6 修订（改名 / 容量 / 结束学期 / 非升级制的静态年级）。
 *
 * **可空字段用显式清空标志**（§8.1-OC6）：Kotlin DTO 里"没传"与"显式传 `null`"无法区分
 * （HTTP 层同样如此），因此 `null` 一律表示"本次不调整"，要清空必须给 `clearXxx = true`。
 * 既有值又给 `clear` 开关 = 自相矛盾的请求 ⇒ `90001`。
 */
data class ReviseClazzCmd(
    val meta: ClazzCommandMeta,
    val clazzId: Long,
    val name: String? = null,
    /** 非升级制的静态年级；升级制提交即 `90001`（它的年级由派生决定）。 */
    val gradeLevel: String? = null,
    val clearGradeLevel: Boolean = false,
    val capacity: Int? = null,
    val clearCapacity: Boolean = false,
    /** 结束学期；给了就必须不早于该班的起始学期。 */
    val endTermId: Long? = null,
    val clearEndTermId: Boolean = false,
    val reason: String,
    val expectedVersion: Long? = null,
)

/**
 * OC7 结班。
 *
 * [closeDate] 是**业务日期，只进事件**（V4 的班级表没有日期列，C4）：
 * 它不会被写进聚合字段，读侧要"有效期"用学期边界（`effectiveFromDate` / `effectiveToDate`）。
 */
data class CloseClazzCmd(
    val meta: ClazzCommandMeta,
    val clazzId: Long,
    val closeDate: LocalDate,
    /** 顺带落一个结束学期（如"集训结束"）；`null` = 不动既有值。 */
    val endTermId: Long? = null,
    val reason: String,
    val expectedVersion: Long? = null,
)

/**
 * OC8 重开（`CLOSED` → `ACTIVE`）：**误结班的唯一更正入口**。
 *
 * 无补偿写入：不改 `endTermId`、不恢复归属（见 `Clazz.reopen`）。
 */
data class ReopenClazzCmd(
    val meta: ClazzCommandMeta,
    val clazzId: Long,
    val reason: String,
    val expectedVersion: Long? = null,
)

/**
 * 命令元数据：所有命令（学期族 / 班级族）共用的调用上下文。
 *
 * `commandId` 是幂等键；持久化接通后由应用层命令表保证同一 commandId 不重复执行。
 * `tenantId` 先随命令显式传入，后续接 API 层时由租户上下文填充，避免 HTTP 参数再决定租户。
 */
data class ClazzCommandMeta(
    val commandId: UUID,
    val tenantId: Long,
    val actorId: Long,
    val requestedAt: Instant,
    val traceId: String? = null,
) {
    init {
        requireInvariant(commandId != UUID(0, 0), "命令 commandId 不能为空")
        requireInvariant(tenantId > 0, "命令必须带租户 id")
        requireInvariant(actorId >= 0, "操作者 id 不能为负")
    }
}


/** 命令处理成功后的回执；事件由基础设施在同一事务内送入 Outbox。 */
data class ClazzCommandResult(
    val aggregateId: String,
    val version: Long,
    val eventTypes: List<String>,
)