package com.kmpc.enrollment.infrastructure.outbox

import com.kmpc.enrollment.domain.guardian.GuardianContactAddedEvt
import com.kmpc.enrollment.domain.guardian.GuardianContactRemovedEvt
import com.kmpc.enrollment.domain.guardian.GuardianContactRevisedEvt
import com.kmpc.enrollment.domain.membership.ClazzMembershipClosedEvt
import com.kmpc.enrollment.domain.membership.ClazzMembershipExpiredEvt
import com.kmpc.enrollment.domain.membership.ClazzMembershipOpenedEvt
import com.kmpc.enrollment.domain.membership.ClazzMembershipTransferredEvt
import com.kmpc.enrollment.domain.student.StudentLeftEvt
import com.kmpc.enrollment.domain.student.StudentRegisteredEvt
import com.kmpc.enrollment.domain.student.StudentRevisedEvt
import com.kmpc.platform.outbox.OutboxEventTypeRegistrar
import com.kmpc.platform.outbox.codec.JacksonOutboxEventCodec

/**
 * enrollment 的事件类型登记（ADR-0003：`JacksonOutboxEventCodec` 是**显式注册制**）。
 *
 * ## 为什么必须登记
 *
 * 事件类型名是**落库格式的一部分**。编解码器不按类名反射实例化，而是查这张显式清单；
 * 未登记的事件会在**写侧**快速失败——比"写进去了、投递时才读不出来"好得多。
 *
 * ## 类型名用 `simpleName`，一旦写下就不能随类名重构漂移
 *
 * 改名需要一条**旧名 → 新类的别名注册**，而不是直接改（历史发件箱记录会因找不到类型
 * 而无法投递）。⚠️ 编解码器按 `simpleName` 登记 ⇒ **同名类会互相顶掉**：
 * enrollment 的事件名不得与 org / staffing 的既有事件重名
 * （`docs/ddd-modeling-v4/enrollment/PLAN.md` §6.2 已列为施工纪律）。
 *
 * ## 逐片追加，不重排不改名
 *
 * S1 登记 [StudentRegisteredEvt]（EE1），S2 追加 [ClazzMembershipOpenedEvt]（EE3），
 * S3 追加 [ClazzMembershipTransferredEvt]（EE4）与 [ClazzMembershipClosedEvt]（EE5），
 * S4 追加 [StudentLeftEvt]（EE2）与 [ClazzMembershipExpiredEvt]（EE6），
 * S5 追加 [StudentRevisedEvt]（EE7），家长联系人切片追加
 * [GuardianContactAddedEvt]（EE8）/ [GuardianContactRevisedEvt]（EE9）/ [GuardianContactRemovedEvt]（EE10）
 * ——在已有行下面**顺序追加**，不重排不改名。
 */
class EnrollmentEventTypeRegistrar : OutboxEventTypeRegistrar {

    override fun register(codec: JacksonOutboxEventCodec) {
        codec.register(NAME_STUDENT_REGISTERED, StudentRegisteredEvt::class)
        codec.register(NAME_CLAZZ_MEMBERSHIP_OPENED, ClazzMembershipOpenedEvt::class)
        codec.register(NAME_CLAZZ_MEMBERSHIP_TRANSFERRED, ClazzMembershipTransferredEvt::class)
        codec.register(NAME_CLAZZ_MEMBERSHIP_CLOSED, ClazzMembershipClosedEvt::class)
        codec.register(NAME_STUDENT_LEFT, StudentLeftEvt::class)
        codec.register(NAME_CLAZZ_MEMBERSHIP_EXPIRED, ClazzMembershipExpiredEvt::class)
        codec.register(NAME_STUDENT_REVISED, StudentRevisedEvt::class)
        codec.register(NAME_GUARDIAN_CONTACT_ADDED, GuardianContactAddedEvt::class)
        codec.register(NAME_GUARDIAN_CONTACT_REVISED, GuardianContactRevisedEvt::class)
        codec.register(NAME_GUARDIAN_CONTACT_REMOVED, GuardianContactRemovedEvt::class)
    }

    companion object {

        /** EC1 学生建档（EE1）。 */
        const val NAME_STUDENT_REGISTERED = "StudentRegisteredEvt"

        /**
         * EC2 学生入班（EE3）。
         *
         * ⚠️ 与 org / staffing 的既有事件名不重名——编解码器按 `simpleName` 登记，
         * 同名会互相顶掉（`docs/ddd-modeling-v4/enrollment/PLAN.md` §6.2 已列为施工纪律）。
         */
        const val NAME_CLAZZ_MEMBERSHIP_OPENED = "ClazzMembershipOpenedEvt"

        /** EC3 调班（EE4，S3）。只发这一条：源关系的闭合不再单独发 EE5。 */
        const val NAME_CLAZZ_MEMBERSHIP_TRANSFERRED = "ClazzMembershipTransferredEvt"

        /** EC4 移出 / EC5 离校级联（EE5，S3 起）。 */
        const val NAME_CLAZZ_MEMBERSHIP_CLOSED = "ClazzMembershipClosedEvt"

        /**
         * EC5 离校（EE2，S4）。
         *
         * 与 `ClazzMembershipClosedEvt` 是两条**不同的事实**：前者是"学生不再是学生"，
         * 后者是"这条归属结束了"。离校一次发 1 条本事件 + N 条 EE5（N = 被关闭的开放关系数），
         * 消费方要能靠类型区分"人走了"与"关系关了"。
         */
        const val NAME_STUDENT_LEFT = "StudentLeftEvt"

        /**
         * EC6 到期收口（EE6，S4）。
         *
         * 与 EE5 的区别是**为什么会结束**：EE5 是人的决定（带 `reason` 与操作日），
         * 本事件是"读侧派生规则的事实补齐"（`expiredAt` 是班级生效结束日，业务日）。
         */
        const val NAME_CLAZZ_MEMBERSHIP_EXPIRED = "ClazzMembershipExpiredEvt"

        /**
         * EC7 档案更正（EE7，S5）。
         *
         * 它是 RM4（班级历史）/ RM5（名册）/ RM7（学生列表）里**姓名刷新的唯一来源**：
         * 其余六个事件都不携带档案字段的新值（`domain-events.md` EE7 的备注）。
         */
        const val NAME_STUDENT_REVISED = "StudentRevisedEvt"

        /**
         * EC8 新增家长联系人（EE8）。
         *
         * ⚠️ 与 org / staffing / 其它上下文的既有事件名不重名——编解码器按 `simpleName` 登记，
         * 同名会互相顶掉（见类 KDoc）。
         */
        const val NAME_GUARDIAN_CONTACT_ADDED = "GuardianContactAddedEvt"

        /**
         * EC9 更正家长联系人（EE9）。
         *
         * 只带 `changedFields`（改了什么），不带 `reason`：家长联系方式的更正是高频纠正性维护，
         * 强行要求理由只会得到"修正"这种填空（`GuardianDtos.ReviseGuardianContactRequest` 的 KDoc）。
         */
        const val NAME_GUARDIAN_CONTACT_REVISED = "GuardianContactRevisedEvt"

        /**
         * EC10 删除家长联系人（EE10，终态写）。
         *
         * 事件仍带 `phone`：它记的是"删除时刻这个联系人的号码是什么"，
         * 消费方要能靠它知道"这个号码少了一条关联"，而不用回查已逻辑删除的行。
         */
        const val NAME_GUARDIAN_CONTACT_REMOVED = "GuardianContactRemovedEvt"

        /** 本上下文登记的全部事件类型名（启动日志与测试断言用）。 */
        val ALL_TYPE_NAMES: Set<String> = setOf(
            NAME_STUDENT_REGISTERED,
            NAME_CLAZZ_MEMBERSHIP_OPENED,
            NAME_CLAZZ_MEMBERSHIP_TRANSFERRED,
            NAME_CLAZZ_MEMBERSHIP_CLOSED,
            NAME_STUDENT_LEFT,
            NAME_CLAZZ_MEMBERSHIP_EXPIRED,
            NAME_STUDENT_REVISED,
            NAME_GUARDIAN_CONTACT_ADDED,
            NAME_GUARDIAN_CONTACT_REVISED,
            NAME_GUARDIAN_CONTACT_REMOVED,
        )
    }
}
