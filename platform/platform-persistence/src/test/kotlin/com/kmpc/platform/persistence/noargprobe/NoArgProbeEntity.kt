package com.kmpc.platform.persistence.noargprobe

import com.kmpc.platform.persistence.tenant.TenantTable
import com.kmpc.platform.persistence.tenant.TenantTableScope
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.springframework.boot.autoconfigure.SpringBootApplication

/**
 * 反例探针：**主构造参数没有默认值**，因此 Kotlin 不会生成无参构造。
 *
 * 单独放一个包，避免它的问题污染映射探针共用的 Spring 上下文。
 * 期望行为见 `NoArgConstructorProbeTest`：要么被 `plugin.jpa` 补上无参构造而正常工作，
 * 要么明确失败——**绝不能**静默读到默认值。
 */
@Entity
@Table(name = "t_map_noarg_probe")
@TenantTable(TenantTableScope.TENANT)
class NoArgProbeEntity(
    @Id
    @Column(name = "id", nullable = false)
    val id: Long,
    @Column(name = "label", length = 32, nullable = false)
    val label: String,
)

/** 探针专用启动类（组件扫描只覆盖本包）。 */
@SpringBootApplication
open class NoArgProbeApplication
