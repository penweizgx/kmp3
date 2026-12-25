package com.kmpc.attendance.infrastructure.persistence

import jakarta.persistence.LockTimeoutException
import jakarta.persistence.OptimisticLockException
import jakarta.persistence.PessimisticLockException
import java.sql.SQLException
import org.springframework.dao.ConcurrencyFailureException

/** 只归一已知数据库竞争，不把数据格式或程序错误当成可恢复的锁冲突。 */
internal fun Throwable.isAttendanceConcurrencyFailure(): Boolean = generateSequence(this) { it.cause }.take(12).any {
    it is ConcurrencyFailureException || it is LockTimeoutException || it is PessimisticLockException || it is OptimisticLockException ||
        it is SQLException && (it.sqlState == "40001" || it.errorCode in setOf(1205, 1213))
}
