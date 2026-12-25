package com.kmpc.orgstructure.infrastructure.persistence

import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.orgstructure.application.clazz.AcademicTermView
import com.kmpc.orgstructure.application.clazz.ClazzPage
import com.kmpc.orgstructure.application.clazz.ClazzPageRequest
import com.kmpc.orgstructure.application.clazz.AcademicTermQueryPort
import com.kmpc.orgstructure.domain.clazz.AcademicTermType
import com.kmpc.orgstructure.infrastructure.persistence.AcademicTermEntity
import com.kmpc.orgstructure.domain.port.BusinessClock
import jakarta.persistence.EntityManager
import jakarta.persistence.Query
import java.time.LocalDate

/*
 * 学期直读查询适配器（T1 列表 / T2 详情）。
 *
 * 当前没有独立 RM 投影表，先直读聚合表；这属于设计文档里的“先直读、后投影”。
 * 所有 JPQL 都写逻辑表名，租户后缀由平台 SQL 改写器追加。
 *
 * ⚠️ 本类曾经多收一个 `ClazzTeachingReadPort`（已退役的 group/period 读侧要用任教数据）。
 * P2-3d 去版本化时**连同参数一起删除**：删除后它已成死注入参数（全类无引用），
 * 且 V4 的班主任/任教一律由 staffing 的任教段表达，学期读侧不取任教数据。
 * **2026-10-05 收尾**：那个端口本身也已删除（全仓 0 个调用点 ⇒ 孤儿），
 * 因此本段注释里提到的符号在仓库里已不存在——保留这段历史是为了说明
 * "参数为什么先没的、端口为什么后没的"，不是待办。
 */
class JpaAcademicTermQueryService(
    private val entityManager: EntityManager,
    private val businessClock: BusinessClock,
) : AcademicTermQueryPort {

    override fun searchTerms(
        campusId: Long?,
        year: Int?,
        ordinalInYear: Int?,
        fromDate: LocalDate?,
        toDate: LocalDate?,
        includeCampusOverride: Boolean,
        termType: String?,
        timeStatus: String?,
        asOfDate: LocalDate?,
        schemeVersion: Int?,
        keyword: String?,
        page: ClazzPageRequest,
    ): ClazzPage<AcademicTermView> {
        val conditions = mutableListOf<String>()
        if (campusId != null) {
            if (includeCampusOverride) {
                // 「该校区可用集合」= 本校区级 ∪ 租户级（C10c）。物理列用哨兵 0 表示租户级
                // （唯一索引对 NULL 不去重），所以这里必须比 0 而不是判 NULL。
                conditions.add("(e.campusId = :tenantScope or e.campusId = :campusId)")
            } else {
                conditions.add("e.campusId = :campusId")
            }
        }
        if (year != null) conditions.add("e.year = :year")
        if (ordinalInYear != null) conditions.add("e.ordinalInYear = :ordinalInYear")
        if (fromDate != null) conditions.add("e.toDate >= :fromDate")
        if (toDate != null) conditions.add("e.fromDate <= :toDate")
        if (termType != null) conditions.add("e.termType = :termType")
        if (schemeVersion != null) conditions.add("e.schemeVersion = :schemeVersion")
        if (!keyword.isNullOrBlank()) conditions.add("lower(e.name) like :keyword")
        val timeStatusDate = asOfDate ?: businessClock.today()
        when (timeStatus) {
            "PLANNED" -> conditions.add("e.fromDate > :timeStatusAsOfDate")
            "ACTIVE" -> conditions.add("e.fromDate <= :timeStatusAsOfDate and e.toDate >= :timeStatusAsOfDate")
            "ENDED" -> conditions.add("e.toDate < :timeStatusAsOfDate")
            null -> Unit
            else -> throw BizException(ErrorCode.PARAM_INVALID, "timeStatus 只支持 PLANNED / ACTIVE / ENDED")
        }

        // 默认排序按 C17：`year desc, fromDate asc`；补 `id asc` 只为分页定序稳定
        // （同学年同学期的两组用同一 `fromDate`，没有末位键时翻页可能重复/漏行）。
        val orderBy = orderClause(
            requested = page.sort,
            whitelist = mapOf(
                "id" to "e.id", "year" to "e.year", "ordinalInYear" to "e.ordinalInYear",
                "termType" to "e.termType", "name" to "e.name",
                "fromDate" to "e.fromDate", "toDate" to "e.toDate", "schemeVersion" to "e.schemeVersion",
            ),
            default = listOf("year,desc", "fromDate,asc", "id,asc"),
        )
        val params: (Query) -> Unit = {
            campusId?.let { value ->
                it.setParameter("campusId", value)
                it.setParameter("tenantScope", AcademicTermEntity.TENANT_LEVEL_CAMPUS_ID)
            }
            year?.let { value -> it.setParameter("year", value) }
            ordinalInYear?.let { value -> it.setParameter("ordinalInYear", value) }
            fromDate?.let { value -> it.setParameter("fromDate", value) }
            toDate?.let { value -> it.setParameter("toDate", value) }
            termType?.let { value -> it.setParameter("termType", enumParam<AcademicTermType>(value, "termType")) }
            schemeVersion?.let { value -> it.setParameter("schemeVersion", value) }
            if (!keyword.isNullOrBlank()) it.setParameter("keyword", "%${keyword.lowercase()}%")
            if (timeStatus != null) it.setParameter("timeStatusAsOfDate", timeStatusDate)
        }
        return queryPaged<AcademicTermEntity, AcademicTermView>(
            entity = "AcademicTermEntity",
            conditions = conditions,
            orderBy = orderBy,
            page = page,
            params = params,
        ) { it.toView(timeStatusDate) }
    }

    override fun findTerm(termId: Long): AcademicTermView? =
        entityManager.find(AcademicTermEntity::class.java, termId)?.toView(businessClock.today())

    private fun buildQuery(
        select: String,
        conditions: List<String>,
        orderBy: String,
    ): String {
        val orderPart = if (orderBy.isBlank()) "" else " order by $orderBy"
        return if (conditions.isEmpty()) "$select$orderPart" else "$select where ${conditions.joinToString(" and ")}$orderPart"
    }

    private fun <T : Any, R> queryPaged(
        entity: String,
        conditions: List<String>,
        orderBy: String,
        page: ClazzPageRequest,
        params: (Query) -> Unit,
        map: (T) -> R,
    ): ClazzPage<R> {
        val countJpql = buildQuery("select count(e) from $entity e", conditions, "")
        val total = entityManager.createQuery(countJpql).apply(params).resultList.first() as Long
        if (total == 0L || page.offset >= total) {
            return ClazzPage(emptyList(), page.page, page.size, total)
        }

        @Suppress("UNCHECKED_CAST")
        val entityType = Class.forName("com.kmpc.orgstructure.infrastructure.persistence.$entity") as Class<T>
        val jpql = buildQuery("select e from $entity e", conditions, orderBy)
        val rows = entityManager.createQuery(jpql, entityType).apply {
            params(this)
            firstResult = page.offset
            maxResults = page.size
        }.resultList
        return ClazzPage(rows.map(map), page.page, page.size, total)
    }
    private inline fun <reified T : Enum<T>> enumParam(value: String?, field: String): T? =
        value?.let { raw ->
            runCatching { enumValueOf<T>(raw) }.getOrElse {
                throw BizException(
                    ErrorCode.PARAM_INVALID,
                    "$field 只支持 ${enumValues<T>().joinToString("/")}: $raw",
                )
            }
        }

    private fun orderClause(
        requested: List<String>,
        whitelist: Map<String, String>,
        default: List<String>,
    ): String {
        val tokens = normalizeSortTokens(requested).ifEmpty { default }
        return tokens.joinToString(", ") { token ->
            val parts = token.split(',', limit = 2)
            val field = parts[0].trim()
            val direction = parts.getOrNull(1)?.trim()?.lowercase() ?: "asc"
            require(field in whitelist) { throw BizException(ErrorCode.PARAM_INVALID, "排序字段不合法：$field") }
            require(direction == "asc" || direction == "desc") { throw BizException(ErrorCode.PARAM_INVALID, "排序方向只支持 asc / desc：$token") }
            "${whitelist.getValue(field)} ${direction.uppercase()}"
        }
    }

    /**
     * Spring 会把 `sort=year,asc` 按 CSV 展开成 `["year", "asc"]`，同时兼容
     * `sort=year,asc&sort=id,desc`。这里先还原成 `field,direction`，再交给白名单校验。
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

    private fun AcademicTermEntity.toView(today: LocalDate) = AcademicTermView(
        termId = id,
        // 物理列用哨兵 0 表示租户级，读侧必须还原成领域层的 null（否则前端会把它当校区 id）。
        campusId = toDomainCampusId(),
        scope = if (toDomainCampusId() == null) "TENANT" else "CAMPUS",
        year = year,
        ordinalInYear = ordinalInYear,
        termType = termType.name,
        name = name,
        fromDate = fromDate,
        toDate = toDate,
        schemeVersion = schemeVersion,
        timeStatus = deriveTimeStatus(today),
        version = optVersion.toLong(),
    )

    private fun AcademicTermEntity.deriveTimeStatus(today: LocalDate): String =
        deriveTimeStatus(today, fromDate, toDate)

    private fun deriveTimeStatus(today: LocalDate, fromDate: LocalDate, toDate: LocalDate?): String = when {
        today.isBefore(fromDate) -> "PLANNED"
        toDate != null && today.isAfter(toDate) -> "ENDED"
        else -> "ACTIVE"
    }
}
