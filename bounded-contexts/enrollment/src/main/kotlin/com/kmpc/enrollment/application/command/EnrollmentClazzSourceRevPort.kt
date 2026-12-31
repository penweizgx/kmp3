package com.kmpc.enrollment.application.command

/** 班级考勤来源修订写端口（实现位于 `infrastructure.persistence.EnrollmentClazzRevGuard`）。 */
interface EnrollmentClazzSourceRevPort {
    fun bumpClazzRevisions(clazzIds: Collection<Long>)
    fun bumpOpenPrimaryClazzesOfStudent(studentId: Long) = Unit

    companion object {
        val NOOP = object : EnrollmentClazzSourceRevPort {
            override fun bumpClazzRevisions(clazzIds: Collection<Long>) = Unit
        }
    }
}
