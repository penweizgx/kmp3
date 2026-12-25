package com.kmpc.identityaccess.infrastructure.jpa

import com.kmpc.identityaccess.application.port.RoleTemplateRepository
import com.kmpc.identityaccess.domain.role.RoleTemplate
import jakarta.persistence.EntityManager
import java.time.Clock
import java.time.Instant

/**
 * `p_role_template` 的 JPA 适配器（平台表：**不需要**租户上下文）。
 *
 * 写法与 `JpaPermissionResourceRepository` 一致：`EntityManager` + JPQL + `toDomain()` +
 * 显式 `flush()`（冲突要在调用点暴露，而不是拖到事务提交时越过处理器边界）。
 *
 * ## 为什么要一个 `Clock`
 *
 * `registered_at` 是业务列（本实体不带 `opt_*`，见 `RoleTemplateEntity` 的说明），
 * 且 `retired_at` 由"状态迁移"打点——两处都需要"现在"。注入 `Clock` 而不是在实体里调
 * `Instant.now()`：用例要能钉住写入的时刻，而实体自己取时间就等于把时钟藏进领域对象。
 */
class JpaRoleTemplateRepository(
    private val entityManager: EntityManager,
    private val clock: Clock = Clock.systemUTC(),
) : RoleTemplateRepository {

    override fun findByCode(templateCode: String): RoleTemplate? =
        entityManager.find(RoleTemplateEntity::class.java, templateCode)?.toDomain()

    override fun findByCodes(templateCodes: Collection<String>): List<RoleTemplate> {
        if (templateCodes.isEmpty()) return emptyList()
        return entityManager
            .createQuery(
                "select t from RoleTemplateEntity t where t.templateCode in :codes order by t.templateCode",
                RoleTemplateEntity::class.java,
            )
            .setParameter("codes", templateCodes.toList())
            .resultList
            .map { it.toDomain() }
    }

    override fun findByRoleCode(roleCode: String): RoleTemplate? =
        entityManager
            .createQuery(
                "select t from RoleTemplateEntity t where t.roleCode = :roleCode",
                RoleTemplateEntity::class.java,
            )
            .setParameter("roleCode", roleCode)
            .setMaxResults(1)
            .resultList
            .firstOrNull()
            ?.toDomain()

    override fun findAll(): List<RoleTemplate> =
        entityManager
            .createQuery(
                "select t from RoleTemplateEntity t order by t.templateCode",
                RoleTemplateEntity::class.java,
            )
            .resultList
            .map { it.toDomain() }

    override fun save(template: RoleTemplate): RoleTemplate {
        val at = Instant.now(clock)
        val managed = entityManager.find(RoleTemplateEntity::class.java, template.templateCode)
        val entity = if (managed == null) {
            RoleTemplateEntity().also {
                it.bindNew(template, at)
                entityManager.persist(it)
            }
        } else {
            managed.also { it.bind(template, at) }
        }
        entityManager.flush()
        return entity.toDomain()
    }
}
