package com.kmpc.platform.persistence.mapping

import com.kmpc.platform.persistence.tenant.TenantTable
import com.kmpc.platform.persistence.tenant.TenantTableScope
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import jakarta.persistence.Version

/**
 * 推荐的实体写法（Phase 0.5 验证结论的载体）。
 *
 * 规则要点：
 * 1. 用普通 `class` + 全部属性带默认值 → Kotlin 自带无参构造，**不依赖 `plugin.jpa`**：
 *    主构造参数都有默认值时编译器会生成 `public no-arg` 构造，Hibernate 可直接实例化。
 * 2. 属性用 `var ... private set` 封装：Hibernate 走**字段访问**（`@Id` 标在字段上）直接读写私有字段，
 *    而领域代码只能通过 [rename]/[changeCapacity] 这类方法修改，不变量守在方法里。
 * 3. 不用 data class：`equals`/`hashCode` 基于全部字段会在实体进入集合后因状态变化而错乱，
 *    且 data class 生成 `final` 的 `equals` 与代理语义相冲。
 * 4. 主键用 `Long?` + `IDENTITY`：未持久化时是 `null`，避免"用 0 表示新对象"的歧义。
 */
@Entity
@Table(name = "t_map_course")
@TenantTable(TenantTableScope.TENANT)
class CourseEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "id", nullable = false)
    var id: Long? = null
        private set

    @Column(name = "code", length = 32, nullable = false)
    var code: String = ""
        private set

    @Column(name = "capacity", nullable = false)
    var capacity: Int = 0
        private set

    /** 乐观锁版本号由 Hibernate 维护，领域代码只读。 */
    @Version
    @Column(name = "version", nullable = false)
    var version: Long = 0
        private set

    fun rename(newCode: String) {
        require(newCode.isNotBlank()) { "课程编码不能为空" }
        code = newCode
    }

    fun changeCapacity(newCapacity: Int) {
        require(newCapacity >= 0) { "课程容量不能为负" }
        capacity = newCapacity
    }

    companion object {
        /** 工厂方法：构造即满足不变量，避免"半成品对象"泄漏。 */
        fun create(code: String, capacity: Int): CourseEntity =
            CourseEntity().apply {
                rename(code)
                changeCapacity(capacity)
            }
    }
}
