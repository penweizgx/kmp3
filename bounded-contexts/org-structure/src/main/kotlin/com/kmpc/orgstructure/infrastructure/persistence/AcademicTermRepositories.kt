package com.kmpc.orgstructure.infrastructure.persistence

import com.kmpc.orgstructure.domain.clazz.AcademicTerm
import com.kmpc.orgstructure.domain.clazz.AcademicTermSummary
import com.kmpc.orgstructure.domain.clazz.AcademicTermType
import com.kmpc.orgstructure.domain.clazz.AcademicTermRepository
import jakarta.persistence.EntityManager
import java.time.LocalDate

/*
 * 学期仓储适配器。
 *
 * SQL 只使用逻辑实体名；物理租户分表后缀由 platform-persistence 的租户 SQL 改写器处理。
 * `save` 区分插入与更新，避免把已有聚合再次 persist；乐观锁由实体 `opt_version` 推进。
 */

/** 序号重排用的排序键（文件私有）：只要定序需要的三个字段。 */
private data class AcademicTermSlot(
    val termId: Long,
    val fromDate: LocalDate,
    val toDate: LocalDate,
)

/**
 * 学期仓储适配器。
 *
 * 除常规读写外，它还承担 V4.4 唯一的"系统维护字段落位"：`ordinal_in_year` 的**两阶段重排**
 * （见 [reorderOrdinalsInGroup]）。
 */
open class JpaAcademicTermRepository(
    private val entityManager: EntityManager,
) : AcademicTermRepository {

    override fun findById(termId: Long): AcademicTerm? =
        entityManager.find(AcademicTermEntity::class.java, termId)?.let { entity ->
            entity.toDomain(entity.optVersion.toLong())
        }

    override fun save(term: AcademicTerm) {
        val entity = entityManager.find(AcademicTermEntity::class.java, term.termId)
        if (entity == null) {
            val newEntity = AcademicTermEntity()
            newEntity.create(
                termId = term.termId,
                campusId = term.campusId,
                year = term.year,
                ordinalInYear = term.ordinalInYear,
                termType = term.termType,
                name = term.name,
                fromDate = term.fromDate,
                toDate = term.toDate,
                schemeVersion = term.schemeVersion,
            )
            entityManager.persist(newEntity)
        } else {
            entity.updateTerm(
                name = term.name,
                year = term.year,
                ordinalInYear = term.ordinalInYear,
                fromDate = term.fromDate,
                toDate = term.toDate,
            )
        }
        // 插入行的 Hibernate 版本仍是 0；只有 UPDATE flush 后版本才推进。
        entity?.let { term.markPersisted(it.optVersion + 1L) }
    }

    /**
     * 三步重排分组内升级型学期的 `ordinal_in_year`（先 `+1000` 避开 `uk_term_scope_ordinal` 冲突，再定序写终值，跳过 [reservedSlot]）。
     * 使用 JPQL 批量更新不推进 `opt_version`，且不修改 `year`。
     * 详见 `docs/backend/design-notes/org-structure.md#academictermrepositoriesktreorderordinalsingroup`。
     */
    override fun reorderOrdinalsInGroup(
        scope: Long?,
        year: Int,
        reservedSlot: AcademicTermSummary?,
    ) {
        val physicalCampusId = scope ?: AcademicTermEntity.TENANT_LEVEL_CAMPUS_ID
        // ① 整组移位，先把 1..N 让出来（NULL 序号加完仍是 NULL，天然不受影响）。
        entityManager.createQuery(
            """
            update AcademicTermEntity e
               set e.ordinalInYear = e.ordinalInYear + :offset
             where e.campusId = :campusId
               and e.year = :year
               and e.termType = :promotion
            """.trimIndent(),
        )
            .setParameter("offset", ORDINAL_SHIFT_OFFSET)
            .setParameter("campusId", physicalCampusId)
            .setParameter("year", year)
            .setParameter("promotion", AcademicTermType.PROMOTION)
            .executeUpdate()

        // ② 取排序键定序；reservedSlot 用**新状态**顶替同 id 的既有行（改日期/换组时两者是同一学期）。
        //    标量投影而非实体：不把兄弟学期读进持久化上下文，避免"批量更新后又把旧值刷回去"。
        @Suppress("UNCHECKED_CAST")
        val rows = entityManager.createQuery(
            """
            select e.id, e.fromDate, e.toDate
              from AcademicTermEntity e
             where e.campusId = :campusId
               and e.year = :year
               and e.termType = :promotion
            """.trimIndent(),
        )
            .setParameter("campusId", physicalCampusId)
            .setParameter("year", year)
            .setParameter("promotion", AcademicTermType.PROMOTION)
            .resultList as List<Array<Any?>>

        val ordered = (
            rows.map { row ->
                AcademicTermSlot(
                    termId = row[0] as Long,
                    fromDate = row[1] as LocalDate,
                    toDate = row[2] as LocalDate,
                )
            }.filter { it.termId != reservedSlot?.termId } +
                listOfNotNull(
                    reservedSlot?.let {
                        AcademicTermSlot(it.termId, it.fromDate, it.toDate)
                    },
                )
            ).sortedWith(compareBy({ it.fromDate }, { it.toDate }, { it.termId }))

        // ③ 逐行写终值；**跳过预留位次**——它由紧随其后的 save 填空（插入 / 换组都不撞唯一键）。
        ordered.forEachIndexed { index, slot ->
            if (slot.termId == reservedSlot?.termId) {
                return@forEachIndexed
            }
            entityManager.createQuery(
                """
                update AcademicTermEntity e
                   set e.ordinalInYear = :ordinal
                 where e.id = :termId
                """.trimIndent(),
            )
                .setParameter("ordinal", index + 1)
                .setParameter("termId", slot.termId)
                .executeUpdate()
        }
    }

    private fun AcademicTermEntity.toDomain(version: Long): AcademicTerm = AcademicTerm.restore(
        termId = id,
        campusId = toDomainCampusId(),
        year = year,
        ordinalInYear = ordinalInYear,
        termType = termType,
        name = name,
        fromDate = fromDate,
        toDate = toDate,
        schemeVersion = schemeVersion,
        version = version,
    )

    companion object {
        /**
         * 两阶段落位的移位量：必须大于"一个学年内升级型学期数量"的量级，
         * 又远小于 `INT` 上限。它只在一句话之内存在（写完终值就没有高位值了）。
         */
        const val ORDINAL_SHIFT_OFFSET = 1000
    }
}
