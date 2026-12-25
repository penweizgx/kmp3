package com.kmpc.orgstructure.domain.clazz

/**
 * 学期类型（V4.4，C9/D17/A8）。
 *
 * 回答的是**"是否参与升级轴"**，不再是"哪个季节 / 从哪来"：
 *
 * - [PROMOTION] **升级型**：进升级轴。必须挂人工可填的 [AcademicTerm.year] 与系统排定的
 *   [AcademicTerm.ordinalInYear]；**不得与该校区可用的其它升级型学期时段重叠**（C9/C10c）；
 *   只有升级型参与「日期 → 学期」解析（§6.2）；
 * - [FREE] **自由型**：集训、暑期班、试听、项目班等短期学期。`year` / `ordinalInYear` 恒为 `null`
 *   （不占号），可与任何学期重叠，但**必须被显式引用**（传 `termId`），不参与日期解析。
 *
 * 季节信息（春/秋）与来源（自定义）退场，改由 [AcademicTerm.name] 表达（"2026 秋季学期"）。
 * 旧值 `SPRING` / `AUTUMN` / `CUSTOM` 出现在请求里会被 Jackson 当成非法枚举拒绝 → `90001`。
 */
enum class AcademicTermType {
    PROMOTION,
    FREE,
}

/** 学期时间状态不落库，读取时按日期派生。 */
enum class AcademicTermTimeStatus {
    PLANNED,
    ACTIVE,
    ENDED,
}
