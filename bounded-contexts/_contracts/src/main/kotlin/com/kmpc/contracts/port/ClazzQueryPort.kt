package com.kmpc.contracts.port

import com.kmpc.contracts.vo.ClazzBrief
import com.kmpc.contracts.vo.ClazzTermDerivation
import com.kmpc.contracts.vo.ClazzTermRef
import com.kmpc.contracts.vo.ClazzTermSpan
import com.kmpc.contracts.vo.ClazzType
import java.time.LocalDate

/**
 * 班级查询端口（org-structure 的 OHS 只读契约，V4 班级模型；独立于 [StructureQueryPort]）。
 * 不存在或已逻辑删除时返回 `null`/空集合/`false`；拆分背景、时间口径与消费方清单见 `docs/backend/design-notes/contracts.md` §1.2。
 */
interface ClazzQueryPort {

    /** 班级是否存在（未逻辑删除）。消费方用它判定"传进来的是班级还是部门"（替代 `nodeType(clazzId)`）。 */
    fun exists(clazzId: Long): Boolean

    /** 班级名（**原始名**，如"太阳班"）；不存在返回 `null`。展示请用 [clazzBriefs] 的 `displayName`。 */
    fun clazzName(clazzId: Long): String?

    /** 班级归属校区 id；不存在返回 `null`。 */
    fun campusOf(clazzId: Long): Long?

    /** 升级制 / 非升级制；不存在返回 `null`。 */
    fun clazzType(clazzId: Long): ClazzType?

    /**
     * 班级是否存在且**未结班**。
     *
     * 分入班（enrollment）与任教分配（staffing）的前置校验：已结班班级不得再绑人（R3/C4）。
     */
    fun existsOpen(clazzId: Long): Boolean

    /** 某校区下全部未结班班级 id（教师可见范围、点名范围、人数投影口径）。 */
    fun activeClazzIds(campusId: Long): List<Long>

    /**
     * 批量取班级快照（跨边界传值，不传读模型实体）。
     *
     * 不存在的 id 直接**不出现在结果里**（调用方按 id 做映射，不要假设"长度相等且顺序一致"）。
     */
    fun clazzBriefs(clazzIds: Collection<Long>): List<ClazzBrief>

    /**
     * 解析"这个班级在某个时间上下文下算哪个学期"，返回该学期的号与起止日。
     *
     * 降级规则（`query-readmodels.md` §2.4）由**供应方**实现，与 [ClazzBrief.displayName]
     * 用的是同一套解析，因而两边不会各说各话：
     * 1. 给了 [termId] ⇒ 用它；**该学期不存在时返回 `null`**（消费方映射为 `20004`）；
     * 2. 没给 [termId] ⇒ 取覆盖 [asOfDate] 的学期（同一天落进多个学期时优先**升级型**）；
     * 3. 没有任何学期覆盖 [asOfDate]、但该班已有学期开始过 ⇒ 取其中最晚的升级型学期
     *    （暑假空档里仍能解释"刚读完哪个学期"）；
     * 4. 该班所有学期都还没开始（未来班）⇒ 用它的 `startTermId`。
     *
     * @param clazzId 目标班级；**班级不存在时返回 `null`**（同样不抛异常）。调用方若要区分
     *   "班级不存在"（`20002`）与"学期不存在"（`20004`），先判 [exists] / [clazzBriefs]，再调用本方法。
     * @param termId 显式指定的学期 id；`null` = 按 [asOfDate] 解析
     * @param asOfDate 解析"是哪一天"的业务日；供应方**不读系统时间**，这个日期就是唯一入口
     *
     * 返回的 [ClazzTermRef.toDate] 就是"按 `termId` 查"时该用的横截面（H5：学期最后一天）。
     */
    fun resolveClazzTerm(clazzId: Long, termId: Long?, asOfDate: LocalDate): ClazzTermRef?

    /**
     * 批量取"这些班级在某时间上下文下的年级与展示名派生"。
     *
     * 与 [resolveClazzTerm] 的关系：那个回答"算哪个学期"，这个回答"在那个学期下这个班叫什么、
     * 是哪个年级、是否该结班了"。**逐班解析**（`resolvedTermId` 是行级的，见
     * [ClazzTermDerivation] 的说明），因此消费方拿到的是可直接下发给前端的派生值，
     * 自己**不要**再拿班级名和年级拼一遍。
     *
     * 降级规则与 [ClazzBrief.displayName]、[resolveClazzTerm] 同源（供应方同一份实现）。
     *
     * @param clazzIds 目标班级；**不存在的 id 直接不出现在结果里**（与 [clazzBriefs] 同口径），
     *   调用方按 `clazzId` 做映射，不要假设长度与顺序一致
     * @param termId 显式指定的解释学期；`null` = 按 [asOfDate] 解析。
     *   **该学期不存在时由供应方抛业务异常**（`400 + 20004`）——它已确认存在才走到这里，
     *   静默退回"按今天解析"会让前端以为在看指定学期
     * @param asOfDate 解析"是哪一天"的业务日；供应方**不读系统时间**
     */
    fun clazzTermDerivations(
        clazzIds: Collection<Long>,
        termId: Long?,
        asOfDate: LocalDate,
    ): List<ClazzTermDerivation>

    /**
     * 批量取班级在窗口 `[from, to]` 内各升级型学期下的年级派生（[to] 为 `null` 时收敛到业务今天）。
     * 仅包含 `PROMOTION` 学期且与在读期重合；详细出行与缺席口径见 `docs/backend/design-notes/contracts.md` §1.2。
     */
    fun clazzTermSpans(
        clazzIds: Collection<Long>,
        from: LocalDate?,
        to: LocalDate?,
    ): List<ClazzTermSpan>
}
