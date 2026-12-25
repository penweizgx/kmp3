package com.kmpc.platform.persistence.mapping

import com.kmpc.platform.persistence.tenant.TenantTable
import com.kmpc.platform.persistence.tenant.TenantTableScope
import jakarta.persistence.CollectionTable
import jakarta.persistence.Column
import jakarta.persistence.ElementCollection
import jakarta.persistence.Entity
import jakarta.persistence.FetchType
import jakarta.persistence.Id
import jakarta.persistence.JoinColumn
import jakarta.persistence.Table

/**
 * 集合值对象：`@ElementCollection` 会在**当前库**里额外生成一张表（这里是 `t_map_student_tag`）。
 *
 * 关键点（Phase 0.5 的验证结论之一）：集合表不是实体，`Metamodel` 里没有它的 `@Entity`，
 * 因此基于实体扫描的租户校验器**看不到它**；而 SQL 改写是按表名前缀做的，
 * 只要名字以 `t_` 开头就会被加上租户后缀——**命名一错就是静默不隔离**。
 * 为此校验器已扩展为同时校验集合表（见 [com.kmpc.platform.persistence.tenant.TenantTableValidator]）。
 */
@Entity
@Table(name = "t_map_student")
@TenantTable(TenantTableScope.TENANT)
class StudentEntity {

    @Id
    @Column(name = "id", nullable = false)
    var id: Long = 0

    @Column(name = "name", length = 64, nullable = false)
    var name: String = ""

    /**
     * 用 `Set` 而不是 `List`：集合表用 `(student_id, tag)` 作主键，
     * `List` 在无 `@OrderColumn` 时语义是"无序多重集"，与主键约束冲突。
     */
    @ElementCollection(fetch = FetchType.EAGER)
    @CollectionTable(
        name = "t_map_student_tag",
        joinColumns = [JoinColumn(name = "student_id", nullable = false)],
    )
    @Column(name = "tag", length = 32, nullable = false)
    var tags: MutableSet<String> = mutableSetOf()
}