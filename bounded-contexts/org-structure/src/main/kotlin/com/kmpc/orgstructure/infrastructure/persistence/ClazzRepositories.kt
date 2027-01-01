package com.kmpc.orgstructure.infrastructure.persistence

import com.kmpc.orgstructure.application.clazz.ClazzCommandIdempotencyStore
import com.kmpc.orgstructure.application.clazz.ClazzCommandMeta
import com.kmpc.orgstructure.application.clazz.ClazzCommandReservation
import com.kmpc.orgstructure.application.clazz.ClazzCommandResult
import com.kmpc.orgstructure.domain.clazz.Clazz
import com.kmpc.orgstructure.domain.clazz.ClazzRepository
import jakarta.persistence.EntityManager

/*
 * 班级 v4 仓储适配器。
 *
 * SQL 只使用**逻辑实体名**；物理租户分表后缀由 platform-persistence 的租户 SQL 改写器处理。
 * `save` 区分插入与更新（避免把已有聚合再次 persist）；乐观锁由 `opt_version` 推进。
 */

/**
 * [ClazzRepository] 的 JPA 实现。
 *
 * `save` 里"插入后版本仍是 0、只有 UPDATE flush 后才推进"这一点与学期侧一致：
 * 命令处理器拿到的 [Clazz.version] 是**回执里对外承诺的版本号**——客户端会把它当作
 * 下一次修改的 `expectedVersion`，因此必须与**库里那一行的 `opt_version`** 完全一致
 * （插入 ⇒ 0；每次 UPDATE ⇒ 上一版 + 1）。
 */
open class JpaClazzRepository(
    private val entityManager: EntityManager,
) : ClazzRepository {

    override fun findById(clazzId: Long): Clazz? =
        entityManager.find(ClazzEntity::class.java, clazzId)?.toClazzDomain()

    override fun save(clazz: Clazz) {
        val entity = entityManager.find(ClazzEntity::class.java, clazz.clazzId)
        if (entity == null) {
            val newEntity = ClazzEntity()
            newEntity.create(
                clazzId = clazz.clazzId,
                campusId = clazz.campusId,
                clazzType = clazz.clazzType,
                name = clazz.name,
                gradeLevel = clazz.gradeLevel,
                startGradeLevel = clazz.startGradeLevel,
                startTermId = clazz.startTermId,
                endTermId = clazz.endTermId,
                status = clazz.status,
                capacity = clazz.capacity,
                closedDate = clazz.closedDate,
            )
            entityManager.persist(newEntity)
            // 插入行落库后 `opt_version = 0`（`@Version` 只在 UPDATE 时推进），
            // 而聚合此刻的 `version` 本来就是 0 ⇒ **不动它**，回执与库里的版本才一致。
            //
            // 为什么这里不能"顺手 +1"：命令回执里的 `version` 是给客户端**下一次修改**
            // 当 `expectedVersion` 用的（`ClazzDtos` 的写命令回执注释即是此意）。
            // 若插入后把内存版本标成 1 而库里是 0，客户端拿回执去改这个班就会撞乐观锁冲突
            // ——现象是"刚建完就改不动"，而库里其实没有并发。
            return
        }
        entity.updateClazz(
            name = clazz.name,
            gradeLevel = clazz.gradeLevel,
            endTermId = clazz.endTermId,
            status = clazz.status,
            capacity = clazz.capacity,
            closedDate = clazz.closedDate,
        )
        // UPDATE 时 Hibernate 会在 flush 把 `opt_version` 推到 `optVersion + 1`，
        // 因此先把聚合标成"库里的下一版"，回执给出的版本与落库结果一致。
        clazz.markPersisted(entity.optVersion + 1L)
    }
}

/**
 * 实体 → 聚合（读路径共用）。
 *
 * 读侧（查询服务、规则查询）也把行恢复成**聚合**而不是另造一个只读类：派生策略
 * （`ClazzGradePolicy`）的入参就是聚合，一份表示让"写侧校验的年级"与"读侧展示的年级"
 * 不可能各说各话；恢复不重放校验、不发事件，成本只是字段赋值。
 */
internal fun ClazzEntity.toClazzDomain(): Clazz = Clazz.restore(
    clazzId = id,
    campusId = campusId,
    clazzType = clazzType,
    name = name,
    gradeLevel = gradeLevel,
    startGradeLevel = startGradeLevel,
    startTermId = startTermId,
    endTermId = endTermId,
    status = status,
    capacity = capacity,
    version = optVersion.toLong(),
    closedDate = closedDate,
)

/**
 * 数据库实现的班级命令幂等存储。
 *
 * 预留时立刻 flush，能让并发重入在同一业务事务前撞上唯一约束，而不是等提交才暴露冲突。
 */
open class JpaClazzCommandIdempotencyStore(
    private val entityManager: EntityManager,
) : ClazzCommandIdempotencyStore {

    override fun reserve(meta: ClazzCommandMeta, commandName: String): ClazzCommandReservation {
        val existing = entityManager.find(ClazzCommandEntity::class.java, meta.commandId)
        if (existing != null) {
            return if (existing.commandStatus == "COMPLETED") {
                ClazzCommandReservation.Completed(existing.toResult())
            } else {
                ClazzCommandReservation.InFlight
            }
        }
        return try {
            val entity = ClazzCommandEntity()
            entity.create(
                commandId = meta.commandId,
                tenantId = meta.tenantId,
                commandName = commandName,
                traceId = meta.traceId,
                requestedAt = meta.requestedAt,
            )
            entityManager.persist(entity)
            entityManager.flush()
            ClazzCommandReservation.Reserved
        } catch (exception: org.springframework.dao.DataIntegrityViolationException) {
            throw com.kmpc.contracts.response.BizException(
                com.kmpc.contracts.response.ErrorCode.COMMAND_IDEMPOTENCY_CONFLICT,
                "同一 commandId 的命令正在处理，请稍后重试",
                data = mapOf("commandId" to meta.commandId.toString()),
            )
        }
    }

    override fun complete(
        meta: ClazzCommandMeta,
        commandName: String,
        result: ClazzCommandResult,
    ) {
        val entity = entityManager.find(ClazzCommandEntity::class.java, meta.commandId)
            ?: error("commandId 幂等记录不存在：${meta.commandId}")
        entity.complete(result)
    }

    private fun ClazzCommandEntity.toResult() = ClazzCommandResult(
        aggregateId = aggregateId.orEmpty(),
        version = aggregateVersion ?: 0L,
        eventTypes = eventTypes.eventTypes,
    )
}
