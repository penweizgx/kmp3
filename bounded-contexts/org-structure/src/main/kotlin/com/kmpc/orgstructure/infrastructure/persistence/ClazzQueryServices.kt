package com.kmpc.orgstructure.infrastructure.persistence

import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.contracts.vo.ClazzStatus
import com.kmpc.contracts.vo.ClazzType
import com.kmpc.contracts.vo.SchoolStage
import com.kmpc.orgstructure.application.clazz.ClazzReadModels
import com.kmpc.orgstructure.application.clazz.ClazzReadPort
import com.kmpc.orgstructure.application.clazz.ClazzSnapshot
import com.kmpc.orgstructure.application.clazz.ClazzTermSpanView
import com.kmpc.orgstructure.application.clazz.ClazzView
import com.kmpc.orgstructure.application.clazz.ClazzPage
import com.kmpc.orgstructure.application.clazz.ClazzPageRequest
import com.kmpc.orgstructure.domain.clazz.ClazzGradePolicy
import com.kmpc.orgstructure.domain.clazz.ClazzTermNotFoundException
import com.kmpc.orgstructure.domain.clazz.ClazzTermQueryPort
import com.kmpc.orgstructure.domain.clazz.ClazzTermSnapshot
import com.kmpc.orgstructure.domain.clazz.ClazzTimeStatus
import com.kmpc.orgstructure.domain.clazz.CampusQueryPort
import com.kmpc.orgstructure.domain.clazz.availableTermsOf
import com.kmpc.orgstructure.domain.port.BusinessClock
import jakarta.persistence.EntityManager
import jakarta.persistence.Query
import java.time.LocalDate

/*
 * 班级 v4 读模型（RM3）查询服务。
 *
 * ## 派生在这里"就地算"，不落库（C14 的"不增加查询次数"）
 *
 * 每个班需要三样东西：**自己的学期**（起始/结束）、**该校区的可用学期集合**（派生年级与
 * `resolvedTermId` 降级）、**校区学段**（决定年级域）。做法是：
 *
 * 1. 学期**一次取全量**（`ClazzTermQueryPort.allTerms()`），在内存里按校区过滤 ——
 *    一页只查一次，而不是每行一次（C14/C15 反对的 N+1）；
 * 2. 校区学段按 `campusId` **缓存**（同一页里同校区的行只查一次）。
 *
 * ## 排序与分页
 *
 * 排序白名单 = `id` / `name` / `campusId` / `clazzType` / `status` / `startTermId`，
 * 默认 `id asc`（C17）；白名单外的字段**一律 `90001`**，不静默忽略。
 * `timeStatus` 是读侧派生值，按它筛选时无法交给 SQL ⇒ 先取候选集、派生后在内存里筛与分页。
 */

/**
 * [ClazzReadPort] 的 JPA 直读实现（同一事务、强一致）。
 *
 * Phase 4.1 把它换成事件喂养的投影查询时，端口签名不变、消费方零改动——
 * 这正是"先直读、后投影"能平滑演进的原因。
 */
open class JpaClazzQueryService(
    private val entityManager: EntityManager,
    private val terms: ClazzTermQueryPort,
    private val campuses: CampusQueryPort,
    private val businessClock: BusinessClock,
) : ClazzReadPort {

    override fun searchClazzes(
        campusId: Long?,
        clazzType: ClazzType?,
        status: ClazzStatus?,
        timeStatus: ClazzTimeStatus?,
        gradeLevel: String?,
        keyword: String?,
        termId: Long?,
        asOfDate: LocalDate?,
        page: ClazzPageRequest,
    ): ClazzPage<ClazzView> {
        val readContext = readContext(termId, asOfDate)
        val gradeFilter = gradeLevel?.trim()?.takeIf { it.isNotEmpty() }
        val keywordFilter = keyword?.trim()?.takeIf { it.isNotEmpty() }

        val conditions = mutableListOf<String>()
        campusId?.let { conditions.add("e.campusId = :campusId") }
        clazzType?.let { conditions.add("e.clazzType = :clazzType") }
        status?.let { conditions.add("e.status = :status") }
        val params: Query.() -> Unit = {
            campusId?.let { setParameter("campusId", it) }
            clazzType?.let { setParameter("clazzType", it) }
            status?.let { setParameter("status", it) }
        }

        val orderBy = orderClause(page.sort)

        // 四个筛选只能在内存里做，因为它们全部依赖**派生结果**，SQL 里没有对应的列：
        // - `timeStatus` 是按学期日期派生的读侧值；
        // - `gradeLevel` 在传了 `termId` 时匹配的是**派生当前年级**（`clazz/api.md` §3.8）；
        // - `keyword` 要同时匹配**派生的展示名**（升级制的展示名含年级，如「中班·太阳班」，
        //   搜「中班」必须命中——只搜 `name` 列会让"按年级找班"整个失效）；
        // - `termId` 按"目标学期在读"筛选（见下）。
        // 口径与取舍：先取候选集（`campusId` / `clazzType` / `status` 仍走 SQL），派生后在内存里
        // 筛与分页。班级是**每校区几十行**量级，代价可接受；将来规模上来应把它做成投影表字段，
        // 那时端口签名不变。
        if (termId != null || timeStatus != null || gradeFilter != null || keywordFilter != null) {
            val views = selectClazzes(conditions, orderBy, params, limit = null, firstResult = null)
                .asSequence()
                // `termId` 是**筛选**项：只返回在该学期"在读"的班级。`docs/API.md` §3.8
                // 的参数表就是这么写的（`clazz/api.md` §3.8 只写了"解释学期"，两处口径不一致，
                // 已按 API.md 实现并在交付报告登记）。
                .filter { readContext.isInReadingAtExplicitTerm(it) }
                .map { readContext.toListItem(it) }
                .filter { timeStatus == null || it.timeStatus == timeStatus }
                .filter { gradeFilter == null || readContext.matchesGradeLevel(it, gradeFilter) }
                .filter { keywordFilter == null || readContext.matchesKeyword(it, keywordFilter) }
                .toList()
            return pageInMemory(views, page)
        }

        val total = entityManager
            .createQuery(buildJpql("select count(e) from ClazzEntity e", conditions, orderBy = ""))
            .apply(params)
            .singleResult as Long
        if (total == 0L || page.offset >= total) {
            return ClazzPage(emptyList(), page.page, page.size, total)
        }
        val rows = selectClazzes(conditions, orderBy, params, limit = page.size, firstResult = page.offset)
        return ClazzPage(rows.map { readContext.toListItem(it) }, page.page, page.size, total)
    }

    override fun findClazz(clazzId: Long, termId: Long?, asOfDate: LocalDate?): ClazzView? {
        val readContext = readContext(termId, asOfDate)
        val entity = entityManager.find(ClazzEntity::class.java, clazzId) ?: return null
        return readContext.toDetail(entity)
    }

    override fun findClazzViews(
        clazzIds: Collection<Long>,
        termId: Long?,
        asOfDate: LocalDate?,
        withEffectiveDates: Boolean,
    ): List<ClazzView> {
        if (clazzIds.isEmpty()) {
            return emptyList()
        }
        val readContext = readContext(termId, asOfDate)
        val rows = entityManager
            .createQuery("select e from ClazzEntity e where e.id in :ids", ClazzEntity::class.java)
            .setParameter("ids", clazzIds.distinct())
            .resultList
        // 不存在的 id 直接不出现在结果里（调用方按 id 做映射，不要假设长度与顺序一致）。
        return rows.map { if (withEffectiveDates) readContext.toDetail(it) else readContext.toListItem(it) }
    }

    /**
     * RM10 供应侧的逐学期展开（2026-10-22）：**学期 / 班级 / 校区各只加载一次**（一个
     * [ReadContext]），逐 (班 × 升级型学期) 只是换 [ReadContext.assemble] 的 `fixedTargetTerm`
     * 参数，年级派生仍走同一份 `ClazzGradePolicy`。
     *
     * 右界：`to == null` ⇒ 收敛到**业务今天**（"截至现在读过哪些学期"，不铺未来学期）；
     * 显式传了 `to` 就照它。完整契约见 `ClazzQueryPort.clazzTermSpans`。
     */
    override fun findClazzTermSpans(
        clazzIds: Collection<Long>,
        from: LocalDate?,
        to: LocalDate?,
    ): List<ClazzTermSpanView> {
        if (clazzIds.isEmpty()) {
            return emptyList()
        }
        val today = businessClock.today()
        // `to == null` ⇒ 右界 = 业务今天（不铺未来学期）；显式传了 `to` 就照它，哪怕在未来
        // ——供应方不替调用方决定"未来的学期算不算"。
        val upperInclusive = to ?: today
        val readContext = readContext(termId = null, asOfDate = null)
        val rows = entityManager
            .createQuery("select e from ClazzEntity e where e.id in :ids", ClazzEntity::class.java)
            .setParameter("ids", clazzIds.distinct())
            .resultList
        return rows.flatMap { readContext.toTermSpans(it, from, upperInclusive) }
    }

    override fun findClazzSnapshot(clazzId: Long): ClazzSnapshot? =
        entityManager.find(ClazzEntity::class.java, clazzId)?.let {
            ClazzSnapshot(
                clazzId = it.id,
                campusId = it.campusId,
                clazzType = it.clazzType,
                name = it.name,
                gradeLevel = it.gradeLevel,
                startGradeLevel = it.startGradeLevel,
                startTermId = it.startTermId,
                endTermId = it.endTermId,
                status = it.status,
                closedDate = it.closedDate,
                capacity = it.capacity,
                version = it.optVersion.toLong(),
            )
        }

    override fun activeClazzIds(campusId: Long): List<Long> =
        entityManager
            .createQuery(
                """
                select e.id from ClazzEntity e
                 where e.campusId = :campusId and e.status = :status
                 order by e.id asc
                """.trimIndent(),
                Long::class.java,
            )
            .setParameter("campusId", campusId)
            .setParameter("status", ClazzStatus.ACTIVE)
            .resultList

    /**
     * 一次查询的**共享读上下文**：全量学期索引、按校区缓存的学段、以及"哪一天"。
     *
     * `asOfDate` 缺省 = **业务今天**（[BusinessClock]，固定 Asia/Shanghai 口径）：
     * 目标学期解析与 `timeStatus` 都以它为基准，因此同一页里所有行看到的是同一天。
     */
    private inner class ReadContext(
        private val explicitTerm: ClazzTermSnapshot?,
        private val asOfDate: LocalDate,
    ) {
        private val allTerms: List<ClazzTermSnapshot> = terms.allTerms()
        private val termIndex: Map<Long, ClazzTermSnapshot> = allTerms.associateBy { it.termId }
        private val stageCache = mutableMapOf<Long, SchoolStage?>()
        private val campusNameCache = mutableMapOf<Long, String?>()
        private val availableCache = mutableMapOf<Long, List<ClazzTermSnapshot>>()

        fun toListItem(entity: ClazzEntity): ClazzView = assemble(entity, withEffectiveDates = false)

        fun toDetail(entity: ClazzEntity): ClazzView = assemble(entity, withEffectiveDates = true)

        /**
         * RM10（端点 62）供应侧：把这个班在 `[from, upperInclusive]` 窗口内、且落在它**在读期**里的
         * 每一个**升级型**学期各出一行段。
         *
         * 只升级型（自由型不占号、不进升级轴）、只在读期（`ClazzGradePolicy.isInReadingAt`，
         * 与 `termId` 筛选同一份判定）、只与窗口相交（部分重叠算相交——截断由消费侧按归属做）。
         * 逐学期只是换 [assemble] 的 `fixedTargetTerm` 参数，学期/班级/校区仍是这套缓存，
         * **不会**多一次查询。
         */
        fun toTermSpans(entity: ClazzEntity, from: LocalDate?, upperInclusive: LocalDate): List<ClazzTermSpanView> {
            val clazz = entity.toClazzDomain()
            val startTerm = termIndex[clazz.startTermId]
                ?: throw ClazzTermNotFoundException(clazz.startTermId)
            val endTerm = clazz.endTermId?.let { termIndex[it] ?: throw ClazzTermNotFoundException(it) }
            val available = availableCache.getOrPut(clazz.campusId) { availableTermsOf(allTerms, clazz.campusId) }
            val axis = available
                .filter { it.isPromotion }
                .filter { ClazzGradePolicy.isInReadingAt(it, startTerm, endTerm) }
                .filter { term -> (from == null || !term.toDate.isBefore(from)) && !term.fromDate.isAfter(upperInclusive) }
                .sortedWith(SPAN_AXIS_ORDER)
            return axis.map { term ->
                val view = assemble(entity, withEffectiveDates = true, fixedTargetTerm = term)
                ClazzTermSpanView(
                    clazzId = view.clazzId,
                    campusId = view.campusId,
                    campusName = view.campusName,
                    clazzName = view.name,
                    clazzType = view.clazzType,
                    effectiveFromDate = view.effectiveFromDate,
                    effectiveToDate = view.effectiveToDate,
                    termId = term.termId,
                    termName = term.name,
                    year = term.year,
                    ordinalInYear = term.ordinalInYear,
                    termFromDate = term.fromDate,
                    termToDate = term.toDate,
                    derivedGradeLevel = view.currentGradeLevel,
                    derivedGrade = view.currentGradeName,
                    derivedDisplayName = view.displayName,
                    graduationWarning = view.graduationWarning,
                    graduationWarningText = view.graduationWarningText,
                )
            }
        }

        /**
         * `termId` 筛选的判定：**该班在"显式指定的学期"是否在读**（`startTerm ≤ 该学期 ≤ endTerm?`）。
         *
         * 没有显式 `termId` 时恒 `true`：这个判定在"只给了 `keyword`"时也会被执行，
         * 它必须表示"这条筛选没开"，而不是"没有指定学期 ⇒ 全部排除"。
         *
         * 学期序用 [ClazzGradePolicy.isInReadingAt]（内部是 `compareTermOrder`，**以 `fromDate` 为主键**）：
         * 自由型学期（寒假集训）没有 `year`/`ordinalInYear`，按学年排会把它错排到秋季学期之前。
         */
        fun isInReadingAtExplicitTerm(entity: ClazzEntity): Boolean {
            val target = explicitTerm ?: return true
            val clazz = entity.toClazzDomain()
            // 起始学期不在索引里属于数据异常：这里放行，让后续 `assemble` 统一抛 `20004`，
            // 避免同一个异常在两个地方各判一次、给出两套行为。
            val startTerm = termIndex[clazz.startTermId] ?: return true
            val endTerm = clazz.endTermId?.let { termIndex[it] }
            return ClazzGradePolicy.isInReadingAt(target, startTerm, endTerm)
        }

        /**
         * `gradeLevel` 筛选：**是否传了 `termId` 决定匹配哪个年级**（`clazz/api.md` §3.8 的三条语义，逐条实现）：
         *
         * 1. **传了 `termId`** ⇒ 匹配"该解释学期下的年级"：升级制按**派生当前年级 code**
         *    （`currentGradeLevel`），非升级制按**静态 `gradeLevel`**（培训机构的自由文本年级走精确匹配）；
         * 2. **未传 `termId`** ⇒ **只匹配静态 `gradeLevel`，升级制班级不参与**
         *    （它的 `gradeLevel` 恒为 `null`，所以"按当前年级找班"必须先传 `termId`）。
         *    ⚠️ 这一条是**有意的**：不传学期时"派生的当前年级"依赖"今天是哪天"，
         *    让它参与会让同一个筛选条件在不同日期返回不同结果，而用户并没有指定解释学期。
         *    实现上必须**显式分支**，不能图省事写成"派生或静态任一命中"——那正好违反第 2 条。
         * 3. 与 `keyword` 是 AND（由调用方链式 `filter` 保证）。
         */
        fun matchesGradeLevel(view: ClazzView, filter: String): Boolean =
            if (explicitTerm != null) {
                view.currentGradeLevel.equals(filter, ignoreCase = true) ||
                    view.gradeLevel.equals(filter, ignoreCase = true)
            } else {
                view.gradeLevel.equals(filter, ignoreCase = true)
            }

        /**
         * `keyword` 匹配：**`name` 或派生 `displayName` 命中**（大小写不敏感）。
         *
         * 必须带上 `displayName`：升级制班级的展示名是 `${年级}·${name}`（如「中班·向日葵」），
         * 只匹配 `name` 列会让"按年级找班"整个失效——用户搜「中班」却只看得到名字里带"中班"的班。
         */
        fun matchesKeyword(view: ClazzView, keyword: String): Boolean =
            view.name.contains(keyword, ignoreCase = true) ||
                view.displayName.contains(keyword, ignoreCase = true)

        /**
         * 装配一个班。[fixedTargetTerm] 非空时**跳过** §5.4 的四级降级解析，直接用给定学期解释
         * ——逐学期展开（[toTermSpans]）要的正是"在这个学期下它是几年级"，解析在这里是多余且
         * 有害的（会把每一行都解释成同一个"今天所在的学期"）。
         */
        private fun assemble(
            entity: ClazzEntity,
            withEffectiveDates: Boolean,
            fixedTargetTerm: ClazzTermSnapshot? = null,
        ): ClazzView {
            val clazz = entity.toClazzDomain()
            val startTerm = termIndex[clazz.startTermId]
                ?: throw ClazzTermNotFoundException(clazz.startTermId)
            val endTerm = clazz.endTermId?.let { termIndex[it] ?: throw ClazzTermNotFoundException(it) }
            val available = availableCache.getOrPut(clazz.campusId) { availableTermsOf(allTerms, clazz.campusId) }
            val targetTerm = fixedTargetTerm ?: ClazzReadModels.resolveTargetTerm(
                startTerm = startTerm,
                terms = available,
                asOfDate = asOfDate,
                explicitTerm = explicitTerm,
            )
            val stage = stageCache.getOrPut(clazz.campusId) { campuses.stageOf(clazz.campusId) }
            val campusName = campusNameCache.getOrPut(clazz.campusId) { campuses.nameOf(clazz.campusId) }
            val assemble = if (withEffectiveDates) ClazzReadModels::detail else ClazzReadModels::listItem
            // ⚠️ 函数引用**不吃默认参数**：[ClazzReadModels.listItem]/[ClazzReadModels.detail] 的
            // `campusName` 虽然是默认 `null`，但通过引用调用时必须把 8 个参数给全——否则编译器报
            // "No value passed for parameter 'campusName'"。这里显式传，顺带让校区名真正生效。
            return assemble(clazz, startTerm, endTerm, stage, available, asOfDate, targetTerm, campusName)
        }
    }

    private fun readContext(termId: Long?, asOfDate: LocalDate?): ReadContext {
        // 显式 termId 不存在 ⇒ 20004（不静默退回"按今天解析"：那会让前端以为在看指定学期）。
        val explicitTerm = termId?.let { terms.findById(it) ?: throw ClazzTermNotFoundException(it) }
        return ReadContext(explicitTerm = explicitTerm, asOfDate = asOfDate ?: businessClock.today())
    }

    private fun selectClazzes(
        conditions: List<String>,
        orderBy: String,
        params: Query.() -> Unit,
        limit: Int?,
        firstResult: Int?,
    ): List<ClazzEntity> = entityManager
        .createQuery(buildJpql("select e from ClazzEntity e", conditions, orderBy), ClazzEntity::class.java)
        .apply(params)
        .apply {
            limit?.let { maxResults = it }
            firstResult?.let { this.firstResult = it }
        }
        .resultList

    private fun buildJpql(select: String, conditions: List<String>, orderBy: String): String {
        val where = if (conditions.isEmpty()) "" else " where ${conditions.joinToString(" and ")}"
        val order = if (orderBy.isBlank()) "" else " order by $orderBy"
        return "$select$where$order"
    }

    private fun <T> pageInMemory(rows: List<T>, page: ClazzPageRequest): ClazzPage<T> =
        ClazzPage(
            items = rows.drop(page.offset).take(page.size),
            page = page.page,
            size = page.size,
            total = rows.size.toLong(),
        )

    /**
     * 排序白名单（C17）：`id` / `name` / `campusId` / `clazzType` / `status` / `startTermId`，
     * 默认 `id asc`；白名单外的字段**一律 `90001`**，不静默忽略（静默忽略会让用户以为排序生效了）。
     */
    private fun orderClause(requested: List<String>): String {
        val tokens = normalizeSortTokens(requested).ifEmpty { listOf(DEFAULT_SORT) }
        return tokens.joinToString(", ") { token ->
            val parts = token.split(',', limit = 2)
            val field = parts[0].trim()
            val direction = parts.getOrNull(1)?.trim()?.lowercase() ?: "asc"
            val column = SORT_WHITELIST[field]
                ?: throw BizException(
                    ErrorCode.PARAM_INVALID,
                    "排序字段不合法：$field（可选 ${SORT_WHITELIST.keys.joinToString("/")}）",
                )
            if (direction != "asc" && direction != "desc") {
                throw BizException(ErrorCode.PARAM_INVALID, "排序方向只支持 asc / desc：$token")
            }
            "$column ${direction.uppercase()}"
        }
    }

    /**
     * Spring 会把 `sort=name,asc` 按 CSV 展开成 `["name", "asc"]`，同时兼容
     * `sort=name,asc&sort=id,desc`：这里先还原成 `field,direction` 再交给白名单校验。
     */
    private fun normalizeSortTokens(requested: List<String>): List<String> {
        val directions = setOf("asc", "desc")
        val result = mutableListOf<String>()
        var index = 0
        while (index < requested.size) {
            val token = requested[index]
            if (token.contains(',')) {
                result += token
                index += 1
            } else if (index + 1 < requested.size && requested[index + 1].trim().lowercase() in directions) {
                result += "${token},${requested[index + 1]}"
                index += 2
            } else {
                result += token
                index += 1
            }
        }
        return result
    }

    private companion object {
        const val DEFAULT_SORT = "id,asc"

        /**
         * RM10 展开轴的顺序：**学年升序 → 学年内序号升序 → 起始日 → 学期号**。
         * `year` / `ordinalInYear` 理论上升级型必填，但读侧不假设数据完美 ⇒ 缺失的排最后
         * （宁可让它在轨迹里靠后出现，也不要和真实学年混在一起）。
         */
        val SPAN_AXIS_ORDER: Comparator<ClazzTermSnapshot> =
            compareBy<ClazzTermSnapshot> { it.year ?: Int.MAX_VALUE }
                .thenBy { it.ordinalInYear ?: Int.MAX_VALUE }
                .thenBy { it.fromDate }
                .thenBy { it.termId }

        val SORT_WHITELIST: Map<String, String> = mapOf(
            "id" to "e.id",
            "name" to "e.name",
            "campusId" to "e.campusId",
            "clazzType" to "e.clazzType",
            "status" to "e.status",
            "startTermId" to "e.startTermId",
            "closedDate" to "e.closedDate",
        )
    }
}
