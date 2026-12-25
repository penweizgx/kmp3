package com.kmpc.enrollment.domain.port

import java.time.LocalDate

/**
 * 业务"今天"的来源。
 *
 * ## 为什么不用 `Clock` 直接取
 *
 * `Clock` 提供的是**时刻**（`Instant`），而学籍守卫与读模型用的都是**业务本地日期**
 * （`LocalDate`）：EC1 的"出生日期不得晚于今天"、端点 47 的 `asOfDate` 回显、
 * S2 起的"归属日期是否落在班级在读期"——全部是自然日比较。
 *
 * 把"用哪个时区换算今天"收敛到一个端口，应用层就不必各自推导；测试注入固定日期即可，
 * 不用 mock 时钟。实现方（infrastructure）按**固定业务时区** Asia/Shanghai 换算，
 * **刻意不跟随 JVM 默认时区**：跟随的话同一份数据在开发机（CST）与容器（UTC）上
 * "今天"差 8 小时，表现为"夜间提交的建档被判成未来出生日期""学期最后一天的归属
 * 忽然有效/无效"这类只在特定时段出现的缺陷（`org-structure` 的 `BusinessClock`
 * 是同一约定，2026-09-22 起）。
 */
fun interface BusinessClock {

    /** 业务"今天"（Asia/Shanghai 的自然日）。 */
    fun today(): LocalDate
}
