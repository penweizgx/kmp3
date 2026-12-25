package com.kmpc.attendance.infrastructure.outbox

import com.kmpc.attendance.domain.leave.EffectiveLeaveChangedEvt
import com.kmpc.attendance.domain.leave.LeaveApplicationDecidedEvt
import com.kmpc.attendance.domain.recognition.DayAttendanceChangedEvt
import com.kmpc.platform.outbox.OutboxEventTypeRegistrar
import com.kmpc.platform.outbox.codec.JacksonOutboxEventCodec

class AttendanceEventTypeRegistrar : OutboxEventTypeRegistrar {
    override fun register(codec: JacksonOutboxEventCodec) {
        codec.register("DayAttendanceChangedEvt", DayAttendanceChangedEvt::class)
        codec.register("LeaveApplicationDecidedEvt", LeaveApplicationDecidedEvt::class)
        codec.register("EffectiveLeaveChangedEvt", EffectiveLeaveChangedEvt::class)
    }
}
