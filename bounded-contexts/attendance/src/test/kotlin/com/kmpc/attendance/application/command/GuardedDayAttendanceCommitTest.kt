package com.kmpc.attendance.application.command

import com.kmpc.attendance.domain.recognition.DayAttendanceAction
import com.kmpc.attendance.domain.recognition.DayAttendanceKey
import com.kmpc.attendance.support.AttendanceAccessFixture
import com.kmpc.contracts.response.BizException
import java.util.UUID
import kotlin.test.*

class GuardedDayAttendanceCommitTest {
    @Test
    fun `回执重放先重验当前任教权限和操作者身份`() {
        val fixture = AttendanceAccessFixture()
        var commits = 0
        val receipt = DayAttendanceWriteReceipt(1001, 0, UUID.randomUUID())
        val writer = GuardedDayAttendanceCommit(fixture.guard, object : DayAttendanceTransactionPort {
            override fun replay(input: DayAttendanceWriteInput): DayAttendanceWriteReceipt? { commits++; return receipt }
            override fun commit(input: DayAttendanceWriteInput, change: () -> com.kmpc.attendance.domain.recognition.DayAttendance): DayAttendanceWriteReceipt {
                error("成功回执不应重新提交")
            }
        })
        val input = DayAttendanceWriteInput(
            UUID.randomUUID(), fixture.tenant, fixture.principal.accountId,
            DayAttendanceKey(fixture.campus, fixture.student, fixture.today), 403, DayAttendanceAction.SIGN_IN,
        )
        val oldPrincipal = fixture.principal
        assertEquals(receipt, writer.commit(oldPrincipal, input) { error("成功回执无需再次变化") })
        fixture.teachingRows = emptyList()
        assertFailsWith<BizException> { writer.commit(oldPrincipal, input) { error("撤任不得提交") } }
        fixture.teachingRows = listOf(com.kmpc.contracts.port.AttendanceTeaching(403, fixture.today))
        fixture.permissions = emptySet()
        assertFailsWith<BizException> { writer.commit(oldPrincipal, input) { error("撤权不得提交") } }
        assertFailsWith<BizException> { writer.commit(oldPrincipal, input.copy(actorId = 102)) { error("不可冒用操作者") } }
        assertEquals(1, commits)
    }
}
