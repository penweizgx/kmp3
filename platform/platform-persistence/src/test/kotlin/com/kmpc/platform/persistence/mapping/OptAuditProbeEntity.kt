package com.kmpc.platform.persistence.mapping

import com.kmpc.platform.persistence.jpa.OptAuditedEntity
import com.kmpc.platform.persistence.tenant.TenantTable
import com.kmpc.platform.persistence.tenant.TenantTableScope
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table

/**
 * `opt_*` 四列标准的探针实体（表 `t_map_opt_audit`，ADR-0005 §14）。
 *
 * 它存在的唯一目的：把"继承 [OptAuditedEntity] 就自动获得四列与打戳行为"这句话
 * 变成真实 MySQL 上的可执行断言——`@PrePersist`/`@PreUpdate` 写在 `@MappedSuperclass`
 * 上到底会不会被调用、`opt_version` 是否按 flush 推进、`opt_deleted` 的 `bit(1)` 默认值
 * 是否被正确读回，这三件事都只有真库能回答（MockMvc/内存库都测不到）。
 *
 * 主键刻意用**应用侧生成的字符串**（与业务实体一致）：探针若用 `IDENTITY` 自增，
 * 就顺带验证不了"主键列名是 `id`"这条同时生效的规则。
 */
@Entity
@Table(name = "t_map_opt_audit")
@TenantTable(TenantTableScope.TENANT)
class OptAuditProbeEntity : OptAuditedEntity() {

    @Id
    @Column(name = "id", nullable = false)
    var id: Long = 0L
        private set

    @Column(name = "probe_name", length = 64, nullable = false)
    var name: String = ""
        private set

    /** 建新行（唯一入口：`private set` 挡住了外部赋值，见 ADR-0005）。 */
    fun create(id: Long, name: String) {
        this.id = id
        this.name = name
    }

    /** 改一个可变字段（用于触发 `@PreUpdate`）。 */
    fun rename(newName: String) {
        require(newName.isNotBlank()) { "探针名不能为空" }
        name = newName
    }

    /**
     * 逻辑删除：把该行自己的 id 写进 `opt_deleted`（见 [OptAuditedEntity.optDeleted]）。
     *
     * 探针同时用于验证两件事：读取过滤（JPA 查询看不到它）与唯一键
     * `(probe_name, opt_deleted)`（同名行可以有多条历史）。
     */
    fun markDeleted() = markLogicallyDeleted(id)
}
