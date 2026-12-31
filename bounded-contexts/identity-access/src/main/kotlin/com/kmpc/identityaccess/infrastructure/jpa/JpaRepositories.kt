package com.kmpc.identityaccess.infrastructure.jpa

import com.kmpc.identityaccess.application.PhoneAlreadyRegisteredException
import com.kmpc.identityaccess.application.RoleCodeAlreadyExistsException
import com.kmpc.identityaccess.application.port.RoleRepository
import com.kmpc.identityaccess.application.port.UserAccountRepository
import com.kmpc.identityaccess.domain.account.UserAccount
import com.kmpc.identityaccess.domain.role.Role
import jakarta.persistence.EntityManager
import jakarta.persistence.PersistenceException
import java.sql.SQLException

/** `p_account.phone` 唯一索引名（DDL 与断言都引用它，避免字面量漂移）。 */
internal const val UK_P_ACCOUNT_PHONE = "uk_p_account_phone"

/** `t_role (tenant_id, code)` 唯一索引名。 */
internal const val UK_T_ROLE_TENANT_CODE = "uk_t_role_tenant_code"

/**
 * 账号仓储的 JPA 适配器（`p_account`，平台表：**不需要**租户上下文）。
 *
 * ## `save` 为什么自己 `flush`
 *
 * 见 [UserAccountRepository.save] 的端口契约：唯一索引冲突必须在此刻暴露，
 * 才能转成 [PhoneAlreadyRegisteredException]；拖到事务提交时抛出的话，
 * 异常会越过处理器边界，调用方只能看到裸的约束异常。
 */
class JpaUserAccountRepository(
    private val entityManager: EntityManager,
) : UserAccountRepository {

    override fun findById(accountId: Long): UserAccount? =
        entityManager.find(UserAccountEntity::class.java, accountId)?.toDomain()

    override fun findByPhone(phone: String): UserAccount? =
        entityManager
            .createQuery(
                "select a from UserAccountEntity a where a.phone = :phone",
                UserAccountEntity::class.java,
            )
            .setParameter("phone", phone)
            .setMaxResults(1)
            .resultList
            .firstOrNull()
            ?.toDomain()

    override fun findPage(
        keyword: String?,
        disabled: Boolean?,
        offset: Int,
        limit: Int,
    ): Pair<List<UserAccount>, Long> {
        val predicates = mutableListOf<String>()
        val params = mutableMapOf<String, Any>()
        if (!keyword.isNullOrBlank()) {
            val escaped = keyword.trim().lowercase()
                .replace("\\", "\\\\")
                .replace("%", "\\%")
                .replace("_", "\\_")
            predicates += "(lower(a.phone) like :kw escape '\\' or lower(coalesce(a.email, '')) like :kw escape '\\')"
            params["kw"] = "%$escaped%"
        }
        if (disabled != null) {
            predicates += "a.disabled = :disabled"
            params["disabled"] = disabled
        }
        val whereClause = if (predicates.isEmpty()) "" else " where ${predicates.joinToString(" and ")}"

        val countQuery = entityManager.createQuery(
            "select count(a) from UserAccountEntity a$whereClause",
            Long::class.javaObjectType,
        )
        val dataQuery = entityManager.createQuery(
            "select a from UserAccountEntity a$whereClause order by a.registeredAt desc, a.id desc",
            UserAccountEntity::class.java,
        )
        params.forEach { (key, value) ->
            countQuery.setParameter(key, value)
            dataQuery.setParameter(key, value)
        }
        val total = countQuery.singleResult?.toLong() ?: 0L
        val items = dataQuery
            .setFirstResult(offset.coerceAtLeast(0))
            .setMaxResults(limit.coerceAtLeast(1))
            .resultList
            .map { it.toDomain() }
        return items to total
    }

    override fun save(account: UserAccount) {
        try {
            val managed = entityManager.find(UserAccountEntity::class.java, account.id)
            if (managed == null) {
                val created = UserAccountEntity()
                created.bind(account)
                entityManager.persist(created)
                entityManager.flush()
                markPersisted(account, created.optVersion.toLong())
            } else {
                managed.bind(account)
                entityManager.flush()
                markPersisted(account, managed.optVersion.toLong())
            }
        } catch (exception: PersistenceException) {
            // 唯一索引是"手机号全局唯一"的并发兜底：冲突必须与预检查同一语义
            if (UniqueIndexViolations.matches(exception, UK_P_ACCOUNT_PHONE)) {
                throw PhoneAlreadyRegisteredException(account.phone, exception)
            }
            throw exception
        }
    }

    private fun markPersisted(account: UserAccount, version: Long) {
        if (version > account.version) account.markPersisted(version)
    }
}

/**
 * 角色仓储的 JPA 适配器（`t_role` + `t_role_resource`，租户表：**必须**在租户上下文内调用）。
 *
 * 缺上下文时平台的 SQL 改写会抛 `TenantContextMissingException`——这是期望的行为：
 * 静默按平台表读取会变成跨租户读。
 */
class JpaRoleRepository(
    private val entityManager: EntityManager,
) : RoleRepository {

    override fun findById(roleId: Long): Role? =
        entityManager.find(RoleEntity::class.java, roleId)?.toDomain()

    override fun findByCode(code: String): Role? =
        entityManager
            .createQuery("select r from RoleEntity r where r.code = :code", RoleEntity::class.java)
            .setParameter("code", code)
            .setMaxResults(1)
            .resultList
            .firstOrNull()
            ?.toDomain()

    override fun findAllByCodes(codes: Collection<String>): List<Role> {
        if (codes.isEmpty()) return emptyList()
        return entityManager
            .createQuery("select r from RoleEntity r where r.code in :codes", RoleEntity::class.java)
            .setParameter("codes", codes.toList())
            .resultList
            .map { it.toDomain() }
    }

    override fun findAll(): List<Role> =
        entityManager
            .createQuery("select r from RoleEntity r order by r.code", RoleEntity::class.java)
            .resultList
            .map { it.toDomain() }

    override fun findAllByTemplateCodes(templateCodes: Collection<String>): List<Role> {
        if (templateCodes.isEmpty()) return emptyList()
        return entityManager
            .createQuery(
                "select r from RoleEntity r where r.templateCode in :codes order by r.code",
                RoleEntity::class.java,
            )
            .setParameter("codes", templateCodes.toList())
            .resultList
            .map { it.toDomain() }
    }

    override fun save(role: Role) {
        try {
            val managed = entityManager.find(RoleEntity::class.java, role.id)
            if (managed == null) {
                val created = RoleEntity()
                created.bind(role)
                entityManager.persist(created)
                entityManager.flush()
                markPersisted(role, created.optVersion.toLong())
            } else {
                managed.bind(role)
                entityManager.flush()
                markPersisted(role, managed.optVersion.toLong())
            }
        } catch (exception: PersistenceException) {
            if (UniqueIndexViolations.matches(exception, UK_T_ROLE_TENANT_CODE)) {
                throw RoleCodeAlreadyExistsException(role.code)
            }
            throw exception
        }
    }

    private fun markPersisted(role: Role, version: Long) {
        if (version > role.version) role.markPersisted(version)
    }
}

/**
 * 唯一索引冲突识别。
 *
 * ## 为什么按错误码 + 索引名双重判定
 *
 * - 错误码：MySQL 的 `ER_DUP_ENTRY` = 1062、SQLState `23000`（ADR-0004：开发/测试/生产统一真实
 *   MySQL，因此直接按 MySQL 语义判定是成立的；将来若换库，只需改这一处）；
 * - 索引名：**只**把"我们预期的那个唯一键"翻译成领域异常。若把任意完整性异常都当成
 *   "手机号已占用"，会把"email 过长"之类的问题伪装成重复注册，排查时会被带偏。
 *
 * 异常链要逐层下钻：Hibernate 会把 `SQLIntegrityConstraintViolationException` 包在
 * `ConstraintViolationException` / `PersistenceException` 里，表层异常看不出原因。
 */
internal object UniqueIndexViolations {

    private const val MYSQL_DUPLICATE_ENTRY = 1062
    private const val SQLSTATE_INTEGRITY_VIOLATION = "23000"

    fun matches(throwable: Throwable, indexName: String): Boolean {
        var cause: Throwable? = throwable
        while (cause != null) {
            if (cause is SQLException) {
                val duplicate = cause.errorCode == MYSQL_DUPLICATE_ENTRY ||
                    cause.sqlState == SQLSTATE_INTEGRITY_VIOLATION
                if (duplicate && cause.message?.contains(indexName) == true) return true
            }
            cause = cause.cause
        }
        return false
    }
}
