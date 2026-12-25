package com.kmpc.orgstructure.domain.port

import java.time.LocalDate

/**
 * 业务"今天"的来源。
 *
 * 结班守卫读的是 **业务本地日期**（`LocalDate`），而 `Clock` 只提供带时区语义的时刻；
 * 把"哪个时区算今天"收敛到一个端口，命令处理器与领域策略就不必各自推导，
 * 测试也能注入固定日期而不必 mock 时钟（`FixedBusinessClock` 写在测试里）。
 *
 * 实现方（infrastructure）注入 Spring 的 `Clock` 并按固定的业务时区（Asia/Shanghai）
 * 换算——刻意**不**跟随 JVM 默认时区，否则同一份数据在开发机与容器里会得到不同的"今天"。
 */
fun interface BusinessClock {

    /** 业务"今天"。 */
    fun today(): LocalDate
}
