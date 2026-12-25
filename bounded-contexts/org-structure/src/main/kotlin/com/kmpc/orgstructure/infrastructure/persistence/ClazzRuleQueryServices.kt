package com.kmpc.orgstructure.infrastructure.persistence

import com.kmpc.contracts.port.EnrollmentPort
import com.kmpc.contracts.vo.ClazzStatus
import com.kmpc.contracts.vo.OrgNodeType
import com.kmpc.contracts.vo.SchoolStage
import com.kmpc.orgstructure.domain.clazz.AcademicTermRuleQueryPort
import com.kmpc.orgstructure.domain.clazz.AcademicTermSummary
import com.kmpc.orgstructure.domain.clazz.AcademicTermType
import com.kmpc.orgstructure.domain.clazz.CampusQueryPort
import com.kmpc.orgstructure.domain.clazz.ClazzGradePolicy
import com.kmpc.orgstructure.domain.clazz.ClazzRuleQueryPort
import com.kmpc.orgstructure.domain.clazz.ClazzTermQueryPort
import com.kmpc.orgstructure.domain.clazz.ClazzTermSnapshot
import com.kmpc.orgstructure.domain.clazz.ClazzTermType
import com.kmpc.orgstructure.domain.clazz.availableTermsOf
import com.kmpc.orgstructure.domain.orgnode.CampusConfigRegistry
import jakarta.persistence.EntityManager
import java.time.LocalDate

/*
 * 班级 v4 的**跨聚合规则查询**（端口实现）。
 *
 * 设计文档要求"先直读聚合表、后建专用投影"：这些查询都发生在低频命令路径上，
 * 当前规模下直读是可接受的；将来若学期/班级规模或并发明显增长，应把不变量检查拆到投影表，
 * 而端口语义保持不变。所有查询都走 JPQL/`find`（**逻辑表名 + 租户后缀**由平台改写器处理），
 * 只有个别计数用到原生 SQL，且都被 `@SQLRestriction` 之外的显式 `opt_deleted` 条件覆盖。
 */

/**
 * `ClazzTermQueryPort` 的 JPA 实现。
 *
 * ## 为什么一次取**全量**再在内存里过滤
 *
 * 一个租户的学期数量级是几十条（每学年 2~3 条 × 若干年），而读侧一页班级要按每行自己的校区
 * 取"可用集合"（本校区级 ∪ 租户级）。逐行查学期就是 C15 反对的 N+1；一次取回后在内存里
 * 用 `availableTermsOf` 分组，成本可以忽略。
 *
 * ## `termType` 的映射
 *
 * 物理列存的是学期侧枚举名（`PROMOTION`/`FREE`），这里按 `name` 映射到班级域自己的
 * [ClazzTermType] ——**只依赖字符串值**，不依赖学期侧的枚举类型（P2-3d 已把它改名为 `AcademicTermType`，
 * 本文件因此不受那次改名影响）。
 * 未知值按 [ClazzTermType.FREE] 处理（保守：自由型不参与升级派生，不会把班级的年级算错）。
 */
open class JpaClazzTermQueryService(
    private val entityManager: EntityManager,
) : ClazzTermQueryPort {

    override fun findById(termId: Long): ClazzTermSnapshot? =
        entityManager.find(AcademicTermEntity::class.java, termId)?.toSnapshot()

    override fun availableTerms(campusId: Long?): List<ClazzTermSnapshot> =
        availableTermsOf(allTerms(), campusId)

    override fun allTerms(): List<ClazzTermSnapshot> {
        val rows = entityManager
            .createQuery(
                """
                select t.id, t.name, t.campusId, t.termType, t.year, t.ordinalInYear, t.fromDate, t.toDate
                  from AcademicTermEntity t
                 order by t.fromDate asc, t.id asc
                """.trimIndent(),
            )
            .resultList
        return rows.map { row ->
            @Suppress("UNCHECKED_CAST")
            val values = row as Array<Any?>
            ClazzTermSnapshot(
                termId = values[0] as Long,
                name = values[1] as String,
                // 物理列用哨兵 0 表示租户级（唯一索引对 NULL 不去重，见 DDL 注释）。
                campusId = (values[2] as? Long)?.takeIf { it != AcademicTermEntity.TENANT_LEVEL_CAMPUS_ID },
                termType = ClazzTermType.of((values[3] as Enum<*>).name) ?: ClazzTermType.FREE,
                year = values[4] as? Int,
                ordinalInYear = values[5] as? Int,
                fromDate = values[6] as LocalDate,
                toDate = values[7] as LocalDate,
            )
        }
    }

    private fun AcademicTermEntity.toSnapshot(): ClazzTermSnapshot = ClazzTermSnapshot(
        termId = id,
        name = name,
        campusId = toDomainCampusId(),
        termType = ClazzTermType.of(termType.name) ?: ClazzTermType.FREE,
        year = year,
        ordinalInYear = ordinalInYear,
        fromDate = fromDate,
        toDate = toDate,
    )
}

/**
 * `CampusQueryPort` 的实现：直接读 `t_org_node` 的 `org_node_type` 与 `config_json.stage`。
 *
 * `stageOf` **原样返回 `null`**（存量校区确实可能未设学段）：不用哨兵值填充，
 * 也**不**在这里替业务决定"没学段怎么办"——那个判断在 `Clazz.open` 里（升级制拒绝、
 * 非升级制按自由文本处理）。已逻辑删除的行由 `OptAuditedEntity` 的 `@SQLRestriction` 过滤。
 */
open class JpaCampusQueryService(
    private val entityManager: EntityManager,
) : CampusQueryPort {

    override fun exists(campusId: Long): Boolean =
        entityManager.find(OrgNodeEntity::class.java, campusId)?.type == OrgNodeType.CAMPUS

    override fun stageOf(campusId: Long): SchoolStage? =
        entityManager.find(OrgNodeEntity::class.java, campusId)
            ?.configJson
            ?.get(CampusConfigRegistry.STAGE_KEY)
            ?.let { it as? String }
            ?.let(SchoolStage::of)

    /**
     * 校区名称：**只在确实是 `CAMPUS` 时返回**（与 [exists] 同一口径）。
     *
     * 读侧把它当"展示用补充信息"：不查类型校验也能拿到名字，但那样会把部门/本部的名字
     * 当成校区名显示出来——一旦班级行的 `campus_id` 数据有脏值，宁可显示空也不要显示错。
     */
    override fun nameOf(campusId: Long): String? =
        entityManager.find(OrgNodeEntity::class.java, campusId)
            ?.takeIf { it.type == OrgNodeType.CAMPUS }
            ?.name
}

/**
 * `ClazzRuleQueryPort` 的实现。
 *
 * ## `hasActiveMembers` 是**委派**，不是第二套查询
 *
 * 它等价于 `EnrollmentPort.countActiveStudents(clazzId, asOfDate) > 0`（README §8.3 明写：
 * 域内门面只做委派）。org **不得**直接依赖 enrollment 的表——那会让两个上下文的模型耦合死。
 * P3 交付真实 enrollment 之前，装配进来的实现恒返回 0 ⇒ 结班守卫保守地"无人"：
 * 这是**正确**的方向（少拦一次，好过凭空拦住结班）。
 *
 * [asOfDate] 由调用方按业务语义给出（结班守卫给 `closeDate`），本方法**只转发、不解释**
 * ——任何"用今天替代"的兜底都会把 D8 死锁重新引回来。
 *
 * ## `existsDisplayNameConflict` 是派生规则
 *
 * 它必须用 `ClazzGradePolicy` 现算展示名（不能用 `name` 直接比）：
 * 升级制的展示名 = 年级名 + 班级名，而年级随"目标学期"变化。
 */
open class JpaClazzRuleQueryService(
    private val entityManager: EntityManager,
    private val terms: ClazzTermQueryPort,
    private val campuses: CampusQueryPort,
    private val enrollment: EnrollmentPort,
) : ClazzRuleQueryPort {

    override fun hasActiveMembers(clazzId: Long, asOfDate: LocalDate): Boolean =
        enrollment.countActiveStudents(clazzId, asOfDate) > 0

    override fun existsDisplayNameConflict(
        campusId: Long,
        displayName: String,
        targetTermId: Long,
        excludeClazzId: Long?,
    ): Boolean {
        val allTerms = terms.allTerms()
        val termIndex = allTerms.associateBy { it.termId }
        val targetTerm = termIndex[targetTermId] ?: return false
        val available = availableTermsOf(allTerms, campusId)
        val grades = ClazzGradePolicy.gradeDomainOf(campuses.stageOf(campusId))
        val normalized = displayName.trim().lowercase()

        val conditions = mutableListOf("e.campusId = :campusId")
        excludeClazzId?.let { conditions.add("e.id <> :excludeClazzId") }
        val candidates = entityManager
            .createQuery(
                "select e from ClazzEntity e where ${conditions.joinToString(" and ")}",
                ClazzEntity::class.java,
            )
            .setParameter("campusId", campusId)
            .apply { excludeClazzId?.let { setParameter("excludeClazzId", it) } }
            .resultList

        return candidates.any { entity ->
            val clazz = entity.toClazzDomain()
            val startTerm = termIndex[clazz.startTermId] ?: return@any false
            val endTerm = clazz.endTermId?.let { termIndex[it] }
            // 只比"目标学期在读"的班级：endTerm 为空视为开放（升级制长期班的常态）。
            if (!ClazzGradePolicy.isInReadingAt(targetTerm, startTerm, endTerm)) {
                return@any false
            }
            val anchor = ClazzGradePolicy.resolveAcademicYearTerm(targetTerm, available, startTerm)
            val grade = ClazzGradePolicy.gradeAt(clazz, anchor, startTerm, grades)
            val candidate = ClazzGradePolicy.displayNameOf(clazz.clazzType, clazz.name, grade)
            candidate.trim().lowercase() == normalized
        }
    }

    override fun hasAnyClazz(campusId: Long): Boolean {
        val count = entityManager
            .createQuery(
                "select count(e) from ClazzEntity e where e.campusId = :campusId",
                Long::class.java,
            )
            .setParameter("campusId", campusId)
            .singleResult
        return count > 0
    }
}
/*
 * 学期的跨聚合规则查询。
 *
 * 设计文档要求"先直读聚合表、后建专用投影"：这些查询都发生在低频命令路径上，
 * 当前规模下直读是可接受的。将来若学期规模或并发明显增长，应把不变量检查
 * 拆到投影表并保持这里的端口语义不变。
 */

/**
 * `AcademicTermRuleQueryPort` 的 JPA 直读实现。
 *
 * ## 可用集合口径（C10c）只有一处
 *
 * 校区级学期看「本校区级 ∪ 租户级」，租户级学期看「租户级」。**物理列 `campus_id` 用哨兵 `0`
 * 表示租户级**（唯一索引对 `NULL` 不去重，见 `t_academic_term` 的 DDL 注释），因此
 * 判定"租户级"必须同时接受 `0` 与历史遗留的 `NULL`——否则老数据会在升级后被判成"某个校区"。
 *
 * ## 为什么只取升级型
 *
 * 重叠校验、`suggestedYear` 推定、`yearWarning` 起始月比较三者都只看升级型：
 * 自由型不占号、不参与"日期 → 学期"解析，落进任何一个都会污染结果。
 */
open class JpaAcademicTermRuleQueryService(
    private val entityManager: EntityManager,
) : AcademicTermRuleQueryPort {

    override fun availablePromotionTerms(campusId: Long?): List<AcademicTermSummary> {
        val conditions = mutableListOf(
            "t.termType = :promotion",
            "t.fromDate is not null",
        )
        if (campusId == null) {
            // 租户级学期：只看租户级（含哨兵 0 与遗留 NULL）。
            conditions.add("(t.campusId is null or t.campusId = 0)")
        } else {
            // 校区级学期：本校区级 ∪ 租户级。
            conditions.add("(t.campusId is null or t.campusId = 0 or t.campusId = :campusId)")
        }
        return queryPromotionTerms(conditions, campusId)
    }

    /** 全部升级型学期：读侧按每条学期自己的 scope 分组算 `suggestedYear` / `yearWarning`（T1 混合校区页）。 */
    override fun allPromotionTerms(): List<AcademicTermSummary> =
        queryPromotionTerms(mutableListOf("t.termType = :promotion", "t.fromDate is not null"), null)

    private fun queryPromotionTerms(
        conditions: List<String>,
        campusId: Long?,
    ): List<AcademicTermSummary> {
        @Suppress("UNCHECKED_CAST")
        val rows = entityManager.createQuery(
            """
            select t.id, t.name, t.campusId, t.year, t.ordinalInYear, t.fromDate, t.toDate
              from AcademicTermEntity t
             where ${conditions.joinToString(" and ")}
             order by t.year asc, t.fromDate asc
            """.trimIndent(),
        )
            .setParameter("promotion", AcademicTermType.PROMOTION)
            .apply { campusId?.let { setParameter("campusId", it) } }
            .resultList as List<Array<Any?>>

        return rows.map { row ->
            val physicalCampusId = row[2] as? Long
            AcademicTermSummary(
                termId = row[0] as Long,
                name = row[1] as String,
                // 哨兵 0 与历史 NULL 都还原成领域层的"租户级"。
                campusId = physicalCampusId?.takeIf { it != AcademicTermEntity.TENANT_LEVEL_CAMPUS_ID },
                termType = AcademicTermType.PROMOTION,
                year = row[3] as? Int,
                ordinalInYear = row[4] as? Int,
                fromDate = row[5] as LocalDate,
                toDate = row[6] as LocalDate,
            )
        }
    }

    /**
     * 引用该学期的班级数量。
     *
     * v4 的班级**不存日期**，只用 `start_term_id` / `end_term_id` 引用学期（C4/D9），
     * 所以"被引用"就是这两个外键命中。
     *
     * **为什么用原生 SQL**：本轮的 `ClazzEntity` 还是 v2 映射（`t_clazz` 的 v2 列集），
     * 属性名里还没有 `startTermId` / `endTermId`，JPQL 此刻写不出来；等 P2-3 按 v4 重写实体后，
     * 这里应改回 JPQL 属性查询。原生 SQL 同样经过平台的租户表名改写器
     * （`DruidTenantStatementInspector` 拦截的是 Hibernate 最终 SQL），因此租户隔离不受影响。
     */
    override fun referencedByClazzCount(termId: Long): Int {
        val count = entityManager.createNativeQuery(
            """
            select count(*) from t_clazz where start_term_id = ?1 or end_term_id = ?1
            """.trimIndent(),
        )
            .setParameter(1, termId)
            .singleResult
        return (count as Number).toInt()
    }
}
