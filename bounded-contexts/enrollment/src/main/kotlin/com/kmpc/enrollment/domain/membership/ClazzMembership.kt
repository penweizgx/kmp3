package com.kmpc.enrollment.domain.membership

import com.kmpc.platform.domain.BaseAggregateRoot
import java.time.Instant
import java.time.LocalDate

/**
 * 班级归属聚合（`t_clazz_membership`）：表达某学生在某班级的一段时间（不设 `status` 列，由 `validTo` 是否为空表达）。
 * 闭合为终态，仅可通过 [close] / [closeForTransfer] 写入 `validTo`；[gradeOverride] 仅作展示覆盖，守卫不得读取。
 * 详述见 `docs/backend/design-notes/enrollment.md` §4.5。
 */
class ClazzMembership private constructor(
    val membershipId: Long,
    val tenantId: Long,
    val studentId: Long,
    val clazzId: Long,
    val membershipType: MembershipType,
    /** 生效日（含）：这一天起这名学生属于这个班。 */
    val validFrom: LocalDate,
    validTo: LocalDate?,
    /**
     * 展示用的年级覆盖值（`null` = 没覆盖）。
     *
     * ⚠️ 本聚合只在**创建时**对它做空白归一与长度检查（避免库层截断），
     * **不做任何业务判断**：不能用它推导年级、容量、归属合法性。
     */
    val gradeOverride: String?,
    /** 产生这条归属的命令 id（幂等键的字符串形式）。 */
    val sourceCommandId: String,
) : BaseAggregateRoot(membershipId) {

    /**
     * 结束日（含）；`null` = **仍然开放**（无上界，不是"待补"）。
     *
     * 只允许由 [close] / [expire] / [closeForTransfer] 写入，且**只能写一次**（不变量 ⑥）。
     * 声明成 `var` + `private set` 而不是构造参数 `val`：闭合是同一条事实的状态迁移，
     * 换成一个新实例会让"这条关系被改过"这件事在仓储与发件箱两侧都要另立门路。
     */
    var validTo: LocalDate? = validTo
        private set

    /** 是否仍然开放（`validTo` 为空）。 */
    val isOpen: Boolean get() = validTo == null

    /**
     * EC4 移出：写入业务结束日 `validTo`，并注册 EE5。
     *
     * ## 为什么 `validTo` 与 `closeDate` 是两个参数
     *
     * [validTo] 是**业务结束日**（闭区间端点，允许补录历史：可以早于今天），
     * [closeDate] 是**操作日**。设计（EC4 校验 ④）要求二者都进事件，因为读侧与审计
     * 问的是两个不同的问题："学生在这天离开这个班" vs "这条记录是哪天被结束的"。
     *
     * ## 这里只守卫"这条归属自身是否自洽"
     *
     * 班级生效结束日对 `validTo` 的上界、容量、在读期都是**跨聚合事实**，
     * 由应用层先查端口再调本方法（顺序见 `ClazzMembershipCommandHandler`）。
     * 聚合只做两件事：未闭合（终态）与 `validFrom <= validTo`（不变量 ①）。
     */
    fun close(
        validTo: LocalDate,
        reason: String,
        closeDate: LocalDate,
        closedAt: Instant,
    ): ClazzMembershipClosedEvt {
        requireOpen()
        requireMembershipRule(
            !validTo.isBefore(validFrom),
            "归属结束日早于生效日：membershipId=$membershipId、validFrom=$validFrom、validTo=$validTo",
        )
        this.validTo = validTo
        val event = ClazzMembershipClosedEvt(
            membershipId = membershipId,
            studentId = studentId,
            tenantId = tenantId,
            clazzId = clazzId,
            validTo = validTo,
            reason = reason,
            closeDate = closeDate,
            closedAt = closedAt,
        )
        register(event)
        return event
    }

    /**
     * EC6 到期收口：把 `validTo` 写成班级的**生效结束日**，并注册 EE6。
     *
     * ## 与 [close] 的区别只在事件类型，但那个区别是本质的
     *
     * 两者都是"这条关系结束了"，但**为什么会结束**不同：`close` 是人做的决定（移出），
     * EE5 带 `reason` 与操作日；`expire` 是**读侧派生规则的事实补齐**——"归属仍然写着开放，
     * 但班级的结束学期已经过去了"。消费方要能区分"有人把学生移走了"与"到期自动收口"，
     * 所以事件类型必须分开（设计 EE6），否则读模型只能靠猜。
     *
     * ## 没有 `reason`，也没有单独的操作日
     *
     * 到期不是谁的决定，编一个 `reason` 就是在数据里写假话；[expiredAt]（班级生效结束日）
     * 本身就是业务日，系统时刻由事件的 `occurredAt` 承担（调用方传 [expiredAtInstant]）。
     *
     * 跨聚合事实（班级的 `endTermId` / 生效结束日）由应用层先查端口再调本方法；
     * 聚合只守卫"未闭合"（终态）与 `validFrom <= expiredAt`（不变量 ①）。
     */
    fun expire(expiredAt: LocalDate, expiredAtInstant: Instant): ClazzMembershipExpiredEvt {
        requireOpen()
        requireMembershipRule(
            !expiredAt.isBefore(validFrom),
            "收口日早于归属生效日：membershipId=$membershipId、validFrom=$validFrom、expiredAt=$expiredAt",
        )
        this.validTo = expiredAt
        val event = ClazzMembershipExpiredEvt(
            membershipId = membershipId,
            studentId = studentId,
            tenantId = tenantId,
            clazzId = clazzId,
            expiredAt = expiredAt,
            expiredAtInstant = expiredAtInstant,
        )
        register(event)
        return event
    }

    /**
     * EC3 调班的**源端**闭合：只把 `validTo` 写成 `effectiveFrom − 1 天`，**不发 EE5**。
     *
     * 设计 EC3 校验 ⑨：源关闭不单独发 `ClazzMembershipClosedEvt`——这一次变更由目标关系
     * 上注册的 EE4 完整承载（它同时带两端的定位），否则同一件事会有两条口径不同的记录。
     */
    fun closeForTransfer(validTo: LocalDate) {
        requireOpen()
        requireMembershipRule(
            !validTo.isBefore(validFrom),
            "调班关闭源归属时结束日早于生效日：membershipId=$membershipId、" +
                "validFrom=$validFrom、validTo=$validTo",
        )
        this.validTo = validTo
    }

    private fun requireOpen() {
        if (!isOpen) membershipAlreadyClosed(membershipId, validTo)
    }

    companion object {

        /** 年级覆盖值列宽（`t_clazz_membership.grade_override`）。 */
        const val MAX_GRADE_OVERRIDE_LENGTH = 32

        /**
         * EC2 入班：**唯一**打开归属的入口。
         *
         * ## 这里只守卫"这条归属自身是否自洽"
         *
         * 学生是否存在/是否 `ACTIVE`、班级是否存在/是否已结班、`validFrom` 是否落在班级在读期内、
         * 主班是否重叠、容量是否够——**全部是跨聚合事实**，由应用层**先查端口**再调本方法
         * （`ClazzMembershipCommandHandler` 的 KDoc 里有完整顺序）。聚合不查库，也不读时钟。
         *
         * ## 唯一的内生不变量
         *
         * 新建的归属一律**开放**（`validTo = null`）⇒ 不变量 ①（`validFrom <= validTo`）
         * 在本工厂里恒成立；`validTo` 的写入是 S3/S4 的事，届时才需要区间检查。
         */
        fun open(
            membershipId: Long,
            tenantId: Long,
            studentId: Long,
            clazzId: Long,
            membershipType: MembershipType,
            validFrom: LocalDate,
            gradeOverride: String?,
            sourceCommandId: String,
            openedAt: Instant,
        ): ClazzMembership {
            val trimmedGradeOverride = gradeOverride?.trim()?.takeIf { it.isNotEmpty() }
            requireMembershipRule(
                trimmedGradeOverride == null || trimmedGradeOverride.length <= MAX_GRADE_OVERRIDE_LENGTH,
                "年级覆盖值不能超过 $MAX_GRADE_OVERRIDE_LENGTH 个字符，实际为 ${trimmedGradeOverride?.length} 个",
            )

            val membership = ClazzMembership(
                membershipId = membershipId,
                tenantId = tenantId,
                studentId = studentId,
                clazzId = clazzId,
                membershipType = membershipType,
                validFrom = validFrom,
                validTo = null,
                gradeOverride = trimmedGradeOverride,
                sourceCommandId = sourceCommandId,
            )
            membership.register(
                ClazzMembershipOpenedEvt(
                    membershipId = membershipId,
                    studentId = studentId,
                    tenantId = tenantId,
                    clazzId = clazzId,
                    membershipType = membershipType,
                    validFrom = validFrom,
                    gradeOverride = trimmedGradeOverride,
                    sourceCommandId = sourceCommandId,
                    openedAt = openedAt,
                ),
            )
            return membership
        }

        /**
         * EC3 调班的**目标端**打开：新开一条归属并注册 EE4。
         *
         * ## 与 [open] 的差别只有事件
         *
         * 目标关系自身与普通入班**完全同构**（开放、`validTo = null`），差的是这次打开
         * "由一次调班产生"这个事实必须让读侧知道：EE4 同时带源端与目标端的定位，
         * 所以读模型能一次更新两边投影（否则两个投影之间会出现空窗）。
         *
         * ## 两个刻意的取舍
         *
         * * [membershipType] **继承源关系**（设计 EC3 校验 ⑤）：请求里不接受该字段——调班是
         *   把同一条"在班事实"挪到另一个班，不是"退掉主班再随机入一个班"。
         * * `gradeOverride` 一律为 `null`：年级覆盖值是**某条归属**的展示口径，命令未携带它，
         *   因此不继承（要保留得在后续切片里显式给命令加字段，不能靠"顺手带上"）。
         */
        fun openByTransfer(
            membershipId: Long,
            tenantId: Long,
            studentId: Long,
            fromMembershipId: Long,
            fromClazzId: Long,
            toClazzId: Long,
            membershipType: MembershipType,
            effectiveFrom: LocalDate,
            sourceCommandId: String,
            reason: String,
            transferredAt: Instant,
        ): ClazzMembership {
            val membership = ClazzMembership(
                membershipId = membershipId,
                tenantId = tenantId,
                studentId = studentId,
                clazzId = toClazzId,
                membershipType = membershipType,
                validFrom = effectiveFrom,
                validTo = null,
                gradeOverride = null,
                sourceCommandId = sourceCommandId,
            )
            membership.register(
                ClazzMembershipTransferredEvt(
                    fromMembershipId = fromMembershipId,
                    toMembershipId = membershipId,
                    studentId = studentId,
                    tenantId = tenantId,
                    fromClazzId = fromClazzId,
                    toClazzId = toClazzId,
                    effectiveFrom = effectiveFrom,
                    reason = reason,
                    sourceCommandId = sourceCommandId,
                    transferredAt = transferredAt,
                ),
            )
            return membership
        }

        /**
         * 从持久化快照重建（**只允许仓储适配器调用**）。
         *
         * 不做任何守卫：库里已有的行就是事实（例如"历史上 `validFrom` 早于班级在读期"的行
         * 仍然要能读出来做订正），重建时复述规则只会让历史数据读不出来。
         */
        fun rehydrate(
            membershipId: Long,
            tenantId: Long,
            studentId: Long,
            clazzId: Long,
            membershipType: MembershipType,
            validFrom: LocalDate,
            validTo: LocalDate?,
            gradeOverride: String?,
            sourceCommandId: String,
            version: Long,
        ): ClazzMembership = ClazzMembership(
            membershipId = membershipId,
            tenantId = tenantId,
            studentId = studentId,
            clazzId = clazzId,
            membershipType = membershipType,
            validFrom = validFrom,
            validTo = validTo,
            gradeOverride = gradeOverride,
            sourceCommandId = sourceCommandId,
        ).also { it.restorePersistedVersion(version) }
    }
}
