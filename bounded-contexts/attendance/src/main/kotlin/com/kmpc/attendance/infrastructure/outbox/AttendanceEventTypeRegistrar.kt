package com.kmpc.attendance.infrastructure.outbox

import com.kmpc.attendance.domain.archive.StudentMonthArchivedEvt
import com.kmpc.attendance.domain.archive.StudentMonthUnlockApprovedEvt
import com.kmpc.attendance.domain.archive.StudentMonthUnlockRejectedEvt
import com.kmpc.attendance.domain.archive.StudentMonthUnlockRequestedEvt
import com.kmpc.attendance.domain.leave.EffectiveLeaveChangedEvt
import com.kmpc.attendance.domain.leave.LeaveApplicationDecidedEvt
import com.kmpc.attendance.domain.recognition.DayAttendanceChangedEvt
import com.kmpc.attendance.domain.report.ClassAttendanceReportPublishedEvt
import com.kmpc.attendance.domain.report.ClassAttendanceReportStaleEvt
import com.kmpc.platform.outbox.OutboxEventTypeRegistrar
import com.kmpc.platform.outbox.codec.JacksonOutboxEventCodec

class AttendanceEventTypeRegistrar : OutboxEventTypeRegistrar {
    override fun register(codec: JacksonOutboxEventCodec) {
        codec.register("DayAttendanceChangedEvt", DayAttendanceChangedEvt::class)
        codec.register("LeaveApplicationDecidedEvt", LeaveApplicationDecidedEvt::class)
        codec.register("EffectiveLeaveChangedEvt", EffectiveLeaveChangedEvt::class)
        codec.register("StudentMonthArchivedEvt", StudentMonthArchivedEvt::class)
        codec.register("StudentMonthUnlockRequestedEvt", StudentMonthUnlockRequestedEvt::class)
        codec.register("StudentMonthUnlockApprovedEvt", StudentMonthUnlockApprovedEvt::class)
        codec.register("StudentMonthUnlockRejectedEvt", StudentMonthUnlockRejectedEvt::class)
        codec.register("ClassAttendanceReportPublishedEvt", ClassAttendanceReportPublishedEvt::class)
        codec.register("ClassAttendanceReportStaleEvt", ClassAttendanceReportStaleEvt::class)
    }
}
