package com.kmpc.platform.persistence.collectioncheck.badentity

import com.kmpc.platform.persistence.tenant.TenantTable
import com.kmpc.platform.persistence.tenant.TenantTableScope
import jakarta.persistence.CollectionTable
import jakarta.persistence.Column
import jakarta.persistence.ElementCollection
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.JoinColumn
import jakarta.persistence.Table

/**
 * 反例：宿主实体没问题，但**集合表名少了 `t_` 前缀**（`cc_tag` 而不是 `t_cc_tag`）。
 *
 * SQL 改写按表名前缀工作，因此这张集合表不会被加租户后缀 —— 读写跨租户且没有任何报错。
 * 它必须是**启动失败**，而不是等到线上串数据。用例见 `CollectionTableIsolationFailureTest`。
 */
@Entity
@Table(name = "t_cc_course")
@TenantTable(TenantTableScope.TENANT)
class BadCollectionOwnerEntity {

    @Id
    @Column(name = "id", nullable = false)
    var id: Long = 0

    @ElementCollection
    @CollectionTable(
        name = "cc_tag",
        joinColumns = [JoinColumn(name = "course_id", nullable = false)],
    )
    @Column(name = "tag", length = 32, nullable = false)
    var tags: MutableSet<String> = mutableSetOf()
}
