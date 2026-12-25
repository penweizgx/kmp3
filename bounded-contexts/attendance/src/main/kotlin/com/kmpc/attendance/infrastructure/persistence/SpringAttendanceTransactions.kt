package com.kmpc.attendance.infrastructure.persistence

import com.kmpc.attendance.application.port.AttendanceTransactions
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate

class SpringAttendanceTransactions(manager: PlatformTransactionManager) : AttendanceTransactions {
    private val transactions = TransactionTemplate(manager).apply { propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW }
    override fun <T> independent(block: () -> T): T = try {
        requireNotNull(transactions.execute { block() })
    } catch (failure: RuntimeException) {
        if (failure.isAttendanceConcurrencyFailure()) throw com.kmpc.attendance.application.command.AttendancePersistenceConflict(failure)
        throw failure
    }
}
