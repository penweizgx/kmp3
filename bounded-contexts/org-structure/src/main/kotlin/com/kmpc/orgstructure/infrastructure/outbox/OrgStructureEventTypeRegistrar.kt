package com.kmpc.orgstructure.infrastructure.outbox

import com.kmpc.contracts.event.CalendarDayOverriddenEvt
import com.kmpc.contracts.event.CalendarDayRestoredEvt
import com.kmpc.contracts.event.ClazzClosedEvt
import com.kmpc.contracts.event.ClazzOpenedEvt
import com.kmpc.contracts.event.ClazzReopenedEvt
import com.kmpc.contracts.event.ClazzRevisedEvt
import com.kmpc.orgstructure.domain.clazz.ClazzEventTypes
import com.kmpc.orgstructure.domain.clazz.AcademicTermDefinedEvt
import com.kmpc.orgstructure.domain.clazz.AcademicTermRevisedEvt
import com.kmpc.orgstructure.domain.event.DepartmentCreatedEvt
import com.kmpc.orgstructure.domain.event.GlobalCalendarImportedEvt
import com.kmpc.orgstructure.domain.event.OrgNodeRenamedEvt
import com.kmpc.orgstructure.domain.event.NationalCalendarYearPublishedEvt
import com.kmpc.orgstructure.domain.event.CampusConfigRevisedEvt
import com.kmpc.orgstructure.domain.event.CampusOpenedEvt
import com.kmpc.orgstructure.domain.event.CampusEffectiveCalendarChangedEvt
import com.kmpc.orgstructure.domain.event.CampusStageRevisedEvt
import com.kmpc.platform.outbox.OutboxEventTypeRegistrar
import com.kmpc.platform.outbox.codec.JacksonOutboxEventCodec

/**
 * org-structure 发件箱事件类型显式注册器（ADR-0003，按稳定 `simpleName` 注册，未登记在写侧快速失败）。
 * 覆盖跨上下文集成事件（含 V4 班级 OE5~OE8）与内部投影喂养事件。
 * 详见 `docs/backend/design-notes/org-structure.md#orgstructureeventtyperegistrarkt`。
 */
class OrgStructureEventTypeRegistrar : OutboxEventTypeRegistrar {

    override fun register(codec: JacksonOutboxEventCodec) {
        // 跨上下文集成事件（发布语言，定义在 _contracts）
        codec.register(NAME_CALENDAR_DAY_OVERRIDDEN, CalendarDayOverriddenEvt::class)
        codec.register(NAME_CALENDAR_DAY_RESTORED, CalendarDayRestoredEvt::class)

        // V4 班级事件（OE5~OE8）。它们**同时**是跨上下文集成事件与 org 的班级领域事件——
        // 刻意不留第二份同名内部事件：编解码器按 simpleName 登记，两个同名类会互相顶掉。
        // 类型名常量集中在 `domain.clazz.ClazzEventTypes`（事件清单的唯一定义处）。
        codec.register(ClazzEventTypes.CLAZZ_OPENED, ClazzOpenedEvt::class)
        codec.register(ClazzEventTypes.CLAZZ_REVISED, ClazzRevisedEvt::class)
        codec.register(ClazzEventTypes.CLAZZ_CLOSED, ClazzClosedEvt::class)
        codec.register(ClazzEventTypes.CLAZZ_REOPENED, ClazzReopenedEvt::class)

        // 学期事件（上下文内部，当前只有 org 内部投影消费）
        codec.register(NAME_ACADEMIC_TERM_DEFINED, AcademicTermDefinedEvt::class)
        codec.register(NAME_ACADEMIC_TERM_REVISED, AcademicTermRevisedEvt::class)

        // 上下文内部事件（不进契约模块）
        codec.register(NAME_CAMPUS_OPENED, CampusOpenedEvt::class)
        codec.register(NAME_CAMPUS_STAGE_REVISED, CampusStageRevisedEvt::class)
        codec.register(NAME_CAMPUS_CONFIG_REVISED, CampusConfigRevisedEvt::class)
        codec.register(NAME_DEPARTMENT_CREATED, DepartmentCreatedEvt::class)
        codec.register(NAME_ORG_NODE_RENAMED, OrgNodeRenamedEvt::class)
        codec.register(NAME_GLOBAL_CALENDAR_IMPORTED, GlobalCalendarImportedEvt::class)
        codec.register(NAME_NATIONAL_CALENDAR_YEAR_PUBLISHED, NationalCalendarYearPublishedEvt::class)
        codec.register(NAME_CAMPUS_EFFECTIVE_CALENDAR_CHANGED, CampusEffectiveCalendarChangedEvt::class)
    }

    companion object {
        const val NAME_CALENDAR_DAY_OVERRIDDEN = "CalendarDayOverriddenEvt"
        const val NAME_CALENDAR_DAY_RESTORED = "CalendarDayRestoredEvt"
        const val NAME_ACADEMIC_TERM_DEFINED = "AcademicTermDefinedEvt"
        const val NAME_ACADEMIC_TERM_REVISED = "AcademicTermRevisedEvt"
        const val NAME_CAMPUS_OPENED = "CampusOpenedEvt"
        const val NAME_CAMPUS_STAGE_REVISED = "CampusStageRevisedEvt"
        const val NAME_CAMPUS_CONFIG_REVISED = "CampusConfigRevisedEvt"
        const val NAME_DEPARTMENT_CREATED = "DepartmentCreatedEvt"
        const val NAME_ORG_NODE_RENAMED = "OrgNodeRenamedEvt"
        const val NAME_GLOBAL_CALENDAR_IMPORTED = "GlobalCalendarImportedEvt"
        const val NAME_NATIONAL_CALENDAR_YEAR_PUBLISHED = "NationalCalendarYearPublishedEvt"
        const val NAME_CAMPUS_EFFECTIVE_CALENDAR_CHANGED = "CampusEffectiveCalendarChangedEvt"

        /** 本上下文登记的全部事件类型名（启动日志与测试断言用）。 */
        val ALL_TYPE_NAMES: Set<String> = setOf(
            NAME_CALENDAR_DAY_OVERRIDDEN,
            NAME_CALENDAR_DAY_RESTORED,
            NAME_CAMPUS_OPENED,
            NAME_CAMPUS_STAGE_REVISED,
            NAME_CAMPUS_CONFIG_REVISED,
            NAME_DEPARTMENT_CREATED,
            NAME_ORG_NODE_RENAMED,
            NAME_GLOBAL_CALENDAR_IMPORTED,
            NAME_NATIONAL_CALENDAR_YEAR_PUBLISHED,
            NAME_CAMPUS_EFFECTIVE_CALENDAR_CHANGED,
            NAME_ACADEMIC_TERM_DEFINED,
            NAME_ACADEMIC_TERM_REVISED,
            ClazzEventTypes.CLAZZ_OPENED,
            ClazzEventTypes.CLAZZ_REVISED,
            ClazzEventTypes.CLAZZ_CLOSED,
            ClazzEventTypes.CLAZZ_REOPENED,
        )
    }
}
