package com.kmpc.orgstructure.application.clazz

import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode

/** 班级写命令幂等预约结果。 */
sealed interface ClazzCommandReservation {
    data object Reserved : ClazzCommandReservation
    data object InFlight : ClazzCommandReservation
    data class Completed(val result: ClazzCommandResult) : ClazzCommandReservation
}

/** commandId 幂等端口；预留与完成必须和业务命令在同一事务内执行。 */
interface ClazzCommandIdempotencyStore {
    fun reserve(meta: ClazzCommandMeta, commandName: String): ClazzCommandReservation

    fun complete(
        meta: ClazzCommandMeta,
        commandName: String,
        result: ClazzCommandResult,
    )
}

/** 未显式装配持久化幂等实现时的兼容实现；生产组合根必须注入数据库实现。 */
open class NoopClazzCommandIdempotencyStore : ClazzCommandIdempotencyStore {
    override fun reserve(meta: ClazzCommandMeta, commandName: String) =
        ClazzCommandReservation.Reserved

    override fun complete(
        meta: ClazzCommandMeta,
        commandName: String,
        result: ClazzCommandResult,
    ) = Unit
}

/** 预留成功后执行业务，业务成功才落幂等结果；未完成命令并发重入直接拒绝。 */
fun executeIdempotentCommand(
    meta: ClazzCommandMeta,
    commandName: String,
    store: ClazzCommandIdempotencyStore,
    execute: () -> ClazzCommandResult,
): ClazzCommandResult = when (val reservation = store.reserve(meta, commandName)) {
    is ClazzCommandReservation.Completed -> reservation.result
    ClazzCommandReservation.InFlight -> throw BizException(
        ErrorCode.COMMAND_IDEMPOTENCY_CONFLICT,
        "同一 commandId 的命令正在处理，请稍后重试",
        data = mapOf("commandId" to meta.commandId.toString()),
    )
    ClazzCommandReservation.Reserved -> execute().also { result ->
        store.complete(meta, commandName, result)
    }
}
