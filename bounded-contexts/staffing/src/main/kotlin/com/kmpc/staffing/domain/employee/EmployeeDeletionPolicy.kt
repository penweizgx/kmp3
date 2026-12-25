package com.kmpc.staffing.domain.employee

import com.kmpc.platform.domain.requireInvariant
import java.time.Duration
import java.time.Instant

/**
 * 员工删除策略（需求 2 的"1 小时窗口"规则）。
 *
 * ## 规则
 *
 * ```
 * 建档 1 小时内        → 可以直接彻底删除（跳过注销）
 * 建档超过 1 小时      → 必须先注销（RESIGNED，状态可查询），再彻底删除
 * ```
 *
 * ## 为什么基准是"建档落库时刻"而不是入职时间
 *
 * 入职时间（`onboardedAt`）是**可填的过去日期**——补录历史员工时会填几个月前的日期。
 * 若拿它当基准，"补录的员工永远删不掉"，而这条规则的本意是"刚录错的那一条可以马上撤销"。
 * 因此基准必须是**这行数据落库的时刻**（`opt_created_at` 的领域投影
 * [Employee.recordedAt]），与业务语义的入职时间完全分开。
 *
 * ## 为什么是"一个策略对象"而不是聚合里的两个 if
 *
 * 窗口判定的三个输入（落库时刻、当前时刻、宽限期）与它的结论是**纯函数**关系，
 * 抽出来才能被穷举测试（59:59 / 1:00:00 / 1:00:01 三点）——
 * 把这段逻辑埋在聚合方法里，边界就只能靠"造一个恰好 1 小时前的聚合"来测，既慢又脆。
 */
object EmployeeDeletionPolicy {

    /**
     * 可直接彻底删除的宽限期（建档后）。
     *
     * 1 小时是**产品口径**（需求 2），不是技术常数；改它等于改产品规则，
     * 因此这里用命名常量而不是散落的字面量。
     */
    val HARD_DELETE_GRACE: Duration = Duration.ofHours(1)

    /**
     * 是否已超出"可直接彻底删除"的窗口。
     *
     * [recordedAt] 为 null 表示这行**尚未落库**（新建但未 save 的聚合）：
     * 此时返回 `true`（视为超窗），因为"还没落库就想删除"没有任何合法路径——
     * 调用方应当直接丢弃这个对象，而不是走删除流程。
     */
    fun isBeyondGrace(recordedAt: Instant?, now: Instant): Boolean {
        if (recordedAt == null) return true
        return now.isAfter(recordedAt.plus(HARD_DELETE_GRACE))
    }

    /**
     * 校验本次彻底删除是否被允许。
     *
     * 抛出的不变量消息是**给调用方看的**（会被映射成 30010），因此写成完整句子而不是断言式短语。
     */
    fun requirePurgeAllowed(recordedAt: Instant?, now: Instant, resigned: Boolean) {
        requireInvariant(
            recordedAt != null,
            "员工尚未落库，不能删除（新建的聚合应直接丢弃，而不是走删除流程）",
        )
        if (isBeyondGrace(recordedAt, now)) {
            requireInvariant(
                resigned,
                "建档已超过 ${HARD_DELETE_GRACE.toMinutes()} 分钟，须先注销才能彻底删除" +
                    "（注销后员工状态可查询，彻底删除后不再展示）",
            )
        }
    }
}
