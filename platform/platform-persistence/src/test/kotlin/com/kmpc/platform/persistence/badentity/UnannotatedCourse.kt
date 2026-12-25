package com.kmpc.platform.persistence.badentity

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table

/**
 * 故意漏标 `@TenantTable` 的实体（修 V1 P0-5 回归用例）。
 *
 * 该类**仅供启动校验失败场景的测试**使用，不得被生产代码引用。
 */
@Entity
@Table(name = "t_course")
class UnannotatedCourse {
    @Id
    @Column(name = "id")
    var id: Long = 0

    @Column(name = "name")
    var name: String = ""
}
