package com.kmpc.enrollment.application.command

import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode

/*
 * 命令幂等（EC1~EC7 共用）。本文件与 org-structure 的 `ClazzCommandIdempotency.kt`
 * **同构**（同一个取舍、同一组错误码），差异只有类型名与持久化表（`t_enrollment_command`）。
 *
 * 为什么不抽到 platform / `_contracts`：幂等的存储形状与命令表的列一一对应
 * （aggregate_id / aggregate_version / event_types），而这三个上下文的命令表
 * 各自带自己的租户分表与运维约定；上提会造出一个"改一处动三个上下文"的公共类型，
 * 与 AGENTS.md 的边界纪律冲突（Q2 裁决：新建 `t_enrollment_command`，不跨域借表）。
 */

/**
 * 幂等预留的结果。
 *
 * - [Reserved]：本命令**首次**执行（幂等记录已在**独立事务可见的状态**下落库并 flush）；
 * - [Completed]：同一 `commandId` 已经跑完，直接返回首次的回执——**不重复执行业务逻辑**；
 * - [InFlight]：同一 `commandId` 正在被另一个请求处理（记录存在但状态还是 `RESERVED`）。
 */
sealed interface EnrollmentCommandReservation {

    data object Reserved : EnrollmentCommandReservation

    data object InFlight : EnrollmentCommandReservation

    data class Completed(val result: EnrollmentCommandResult) : EnrollmentCommandReservation
}

/**
 * 命令幂等存储（端口）。
 *
 * 实现见 `infrastructure/persistence/JpaEnrollmentCommandIdempotencyStore`；
 * 未接通持久化时用 [NoopEnrollmentCommandIdempotencyStore]（回执不落库、不拦重复）。
 */
interface EnrollmentCommandIdempotencyStore {

    /** 预留 `commandId`（首次执行时把记录落库）；**必须在业务逻辑之前**调用。 */
    fun reserve(meta: EnrollmentCommandMeta, commandName: String): EnrollmentCommandReservation

    /** 回填首次执行的骨架结果（`aggregateId` / `version` / `eventTypes`）。 */
    fun complete(meta: EnrollmentCommandMeta, commandName: String, result: EnrollmentCommandResult)
}

/**
 * 空实现：**不做**幂等。
 *
 * 存在的唯一理由是"基础设施未接线时也能装配"（与 `NoopClazzCommandIdempotencyStore` 同理）。
 * 它**不会**拦截重复命令——生产接线必须提供真实实现，这一点由组合根的装配决定，
 * 不靠这里的默认值（默认值是给测试与早期切片用的）。
 */
open class NoopEnrollmentCommandIdempotencyStore : EnrollmentCommandIdempotencyStore {

    override fun reserve(meta: EnrollmentCommandMeta, commandName: String): EnrollmentCommandReservation =
        EnrollmentCommandReservation.Reserved

    override fun complete(
        meta: EnrollmentCommandMeta,
        commandName: String,
        result: EnrollmentCommandResult,
    ) = Unit
}

/**
 * 幂等命令的统一执行外壳：**预留 → 执行 → 回填**。
 *
 * ## 三种预留结果的含义（照抄班级那套）
 *
 * | 预留结果 | 行为 | 为什么 |
 * |---|---|---|
 * | `Reserved` | 执行 [execute] 并回填 | 首次执行 |
 * | `Completed` | **直接返回首次回执**，不执行 [execute] | 重复提交必须返回**首次结果**（`docs/API.md` §3.10：E2/E3 带 `commandId` 重复提交返回首次结果，不是报错） |
 * | `InFlight` | `400 + 90011` | 同一 `commandId` 并发重入：让调用方稍后重试，**不能**当成"已完成" |
 */
fun executeIdempotentCommand(
    meta: EnrollmentCommandMeta,
    commandName: String,
    store: EnrollmentCommandIdempotencyStore,
    execute: () -> EnrollmentCommandResult,
): EnrollmentCommandResult = when (val reservation = store.reserve(meta, commandName)) {
    is EnrollmentCommandReservation.Completed -> reservation.result
    is EnrollmentCommandReservation.InFlight -> throw BizException(
        ErrorCode.COMMAND_IDEMPOTENCY_CONFLICT,
        "同一 commandId 的命令正在处理，请稍后重试",
        data = mapOf("commandId" to meta.commandId.toString()),
    )
    EnrollmentCommandReservation.Reserved -> execute().also { store.complete(meta, commandName, it) }
}
