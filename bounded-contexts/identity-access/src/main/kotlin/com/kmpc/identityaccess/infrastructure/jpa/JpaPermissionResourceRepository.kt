package com.kmpc.identityaccess.infrastructure.jpa

import com.kmpc.contracts.vo.ResourceNode
import com.kmpc.identityaccess.application.PermissionResourceNotFoundException
import com.kmpc.identityaccess.application.port.PermissionResourceRepository
import com.kmpc.identityaccess.domain.role.PermissionResource
import com.kmpc.identityaccess.domain.role.ResourceSource
import jakarta.persistence.EntityManager
import java.time.Instant

/** `p_resource` CRUD 适配器（平台表，不需要租户上下文）。 */
class JpaPermissionResourceRepository(
    private val entityManager: EntityManager,
) : PermissionResourceRepository {

    override fun findAll(): List<PermissionResource> =
        entityManager
            .createQuery(
                "select r from PermissionResourceEntity r where r.retiredAt is null",
                PermissionResourceEntity::class.java,
            )
            .resultList
            .map { it.toDomain() }

    override fun findByCode(code: String): PermissionResource? =
        entityManager
            .createQuery(
                "select r from PermissionResourceEntity r where r.code = :code and r.retiredAt is null",
                PermissionResourceEntity::class.java,
            )
            .setParameter("code", code)
            .setMaxResults(1)
            .resultList
            .firstOrNull()
            ?.toDomain()

    override fun existsByCode(code: String): Boolean =
        entityManager
            .createQuery(
                "select count(r) > 0 from PermissionResourceEntity r where r.code = :code",
                Boolean::class.java,
            )
            .setParameter("code", code)
            .singleResult

    override fun save(node: ResourceNode, source: ResourceSource, at: Instant): PermissionResource {
        val managed = entityManager.find(PermissionResourceEntity::class.java, node.code)
        val entity = managed ?: PermissionResourceEntity()
        if (managed == null) {
            entity.bindNew(node, source, at)
            entityManager.persist(entity)
        } else {
            entity.applyNode(node, source, at)
        }
        entityManager.flush()
        return entity.toDomain()
    }

    override fun deleteByCode(code: String, at: Instant): PermissionResource {
        val entity = entityManager.find(PermissionResourceEntity::class.java, code)
            ?: throw PermissionResourceNotFoundException(code)
        entity.markRetired(at)
        entityManager.flush()
        return entity.toDomain()
    }
}
