package com.kmpc.platform.persistence.jpa

import org.hibernate.annotations.SQLRestriction

import jakarta.persistence.Column
import jakarta.persistence.MappedSuperclass
import jakarta.persistence.PrePersist
import jakarta.persistence.PreUpdate
import jakarta.persistence.Version
import java.time.Instant

/**
 * "有效行"的判据。
 *
 * 写成**文件顶层**常量而不是类内 companion：`@SQLRestriction` 就标在类上，Kotlin 解析
 * 类自身的注解时还看不到该类 companion 里的声明（实测报 `Unresolved reference`）。
 * 顶层声明没有这个顺序问题，同时仍然保证过滤条件只有一个来源。
 */
const val OPT_DELETED_FILTER = "opt_deleted = 0"

/**
 * 可变业务实体的统一技术列基类（`opt_created_at`/`opt_modified_at` epoch 毫秒、`opt_version` 乐观锁、
 * `opt_deleted` 逻辑删除存行 `id` 并由 `@SQLRestriction` 过滤）。
 * 适用范围与取舍说明见 [ADR-0005](../../../../../../../../docs/backend/adr/0005-kotlin-jpa-mapping.md) §14
 * 及 `docs/backend/design-notes/platform-and-app.md` §2.1。
 */
@MappedSuperclass
@SQLRestriction(OPT_DELETED_FILTER)
abstract class OptAuditedEntity {

    /** 记录首次插入数据库的时间戳（epoch 毫秒，UTC）。插入时由 [stampOnInsert] 打上。 */
    @Column(name = "opt_created_at", nullable = false)
    var optCreatedAt: Long = 0L
        private set

    /** 数据最新修改时间戳（epoch 毫秒，UTC）。插入与每次更新由回调打上。 */
    @Column(name = "opt_modified_at", nullable = false)
    var optModifiedAt: Long = 0L
        private set

    /**
     * 数据修改的版本号（乐观锁）。
     *
     * Hibernate 每次 flush 推进；冲突抛 JPA 标准 `OptimisticLockException`。
     * 领域聚合上的 `version: Long` 由映射层从这里换算（`optVersion.toLong()`），
     * 领域层不需要知道列类型是 `int`。
     */
    @Version
    @Column(name = "opt_version", nullable = false)
    var optVersion: Int = 0
        private set

    /**
     * 逻辑删除标记：**`0` = 未删除；已删除则存该行自己的 `id`**（见类 KDoc）。
     *
     * 与 `id` 同类型（`bigint`）是维护者口径：它既要能当"有效行"的判据（`= 0`），
     * 又要能当唯一键的一部分（历史行彼此不同）。`bit(1)` 两个都做不到。
     */
    @Column(name = "opt_deleted", nullable = false)
    var optDeleted: Long = 0L
        private set

    /** 是否已被逻辑删除。 */
    val isLogicallyDeleted: Boolean get() = optDeleted != 0L

    /**
     * 插入前打时间戳。
     *
     * `optCreatedAt` 直接覆盖为当前时刻：列的含义就是"这行**落库**的时间"，
     * 而不是"业务对象被构造的时间"（后者是聚合自己的业务时间列）。
     * 该列 `private set`，业务代码改不到，因此这里不必判空。
     */
    @PrePersist
    fun stampOnInsert() {
        val now = System.currentTimeMillis()
        optCreatedAt = now
        optModifiedAt = now
    }

    /** 更新前刷新修改时间戳（`opt_created_at` 与 `opt_version` 不动）。 */
    @PreUpdate
    fun stampOnUpdate() {
        optModifiedAt = System.currentTimeMillis()
    }

    /**
     * 置为逻辑删除，[rowId] 必须是**该行自己的 `id`**。
     *
     * `protected` 而不是公开：只有实体自己的删除方法能改这一列（与 `private set` 的意图一致——
     * 状态迁移必须写成实体上的一个方法，而不是外部随手赋值）。
     *
     * 刻意**不**在基类里自动取 id：基类不认识子类的主键属性，而"随便取一个非零值"
     * （时间戳、常量 1）会破坏唯一键要表达的那条不变量——同手机号第二次注销就会撞键。
     */
    protected fun markLogicallyDeleted(rowId: Long) {
        require(rowId != 0L) { "逻辑删除标记必须是该行自己的 id（不能是 0）" }
        optDeleted = rowId
    }

    /** 把技术时间戳还原成 `Instant`，供映射层换算成领域聚合的时间字段。 */
    fun optCreatedInstant(): Instant = Instant.ofEpochMilli(optCreatedAt)

    /** 把技术时间戳还原成 `Instant`，供映射层换算成领域聚合的时间字段。 */
    fun optModifiedInstant(): Instant = Instant.ofEpochMilli(optModifiedAt)
}
