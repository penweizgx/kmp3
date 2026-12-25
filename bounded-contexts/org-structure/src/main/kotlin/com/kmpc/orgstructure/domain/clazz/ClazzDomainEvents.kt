package com.kmpc.orgstructure.domain.clazz

/**
 * V4 班级事件类型名登记常量（OE5~OE8），直接复用 `_contracts` 中的四个集成事件类（避免 `simpleName` 冲突）。
 * 派生字段不入事件也不落库。事件与命令映射见 `docs/backend/design-notes/org-structure.md#clazzdomaineventskt`。
 */
object ClazzEventTypes {

    /** OE5：班级开班。 */
    const val CLAZZ_OPENED = "ClazzOpenedEvt"

    /** OE6：班级信息变更（`name` / `capacity` / `endTermId` / 非升级制 `gradeLevel`）。 */
    const val CLAZZ_REVISED = "ClazzRevisedEvt"

    /** OE7：班级结班（`closeDate` 只进事件）。 */
    const val CLAZZ_CLOSED = "ClazzClosedEvt"

    /** OE8：误结班重开（`CLOSED` → `ACTIVE` 的唯一入口）。 */
    const val CLAZZ_REOPENED = "ClazzReopenedEvt"

    /** 本清单的全部类型名（发件箱登记与测试断言用）。 */
    val ALL: Set<String> = setOf(CLAZZ_OPENED, CLAZZ_REVISED, CLAZZ_CLOSED, CLAZZ_REOPENED)
}
