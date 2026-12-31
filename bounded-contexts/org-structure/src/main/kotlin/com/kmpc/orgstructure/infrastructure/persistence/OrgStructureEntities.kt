package com.kmpc.orgstructure.infrastructure.persistence

import com.kmpc.contracts.vo.OrgNodeType
import com.kmpc.platform.persistence.jpa.OptAuditedEntity
import com.kmpc.platform.persistence.tenant.TenantTable
import com.kmpc.platform.persistence.tenant.TenantTableScope
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.hibernate.annotations.JdbcTypeCode
import org.hibernate.type.SqlTypes

/*
 * org-structure 的 JPA 映射（ADR-0005）。
 *
 * 三条硬约束（每条都有对应架构守卫用例）：
 * 1. 普通 `class` + `var x: T = 默认值` + `private set`——不用 data class（equals/hashCode 基于全字段），
 *    不用 `val`（final 字段写入依赖反射，被跳过就是静默读回默认值）；
 * 2. **不声明任何关联注解**（聚合之间只存 ID 列）：`parent_id` / `campus_id` 都是普通字符串列；
 * 3. 每个 `@Entity` 标 `@TenantTable(TenantTableScope.TENANT)`，逻辑表名不带租户后缀——
 *    后缀由 Druid 拦截器在最终 SQL 上追加（ADR-0001）。
 *
 * 主键全部**应用侧显式赋值**（ADR-0005 第 11 条：`IDENTITY` 无法批处理），
 * 因此没有 `@GeneratedValue`。
 */

/** 组织节点（`t_org_node`）：TENANT 根 / CAMPUS / DEPARTMENT 单表 + 类型列。 */
@Entity
@Table(name = "t_org_node")
@TenantTable(TenantTableScope.TENANT)
class OrgNodeEntity : OptAuditedEntity() {

    @Id
    @Column(name = "id", length = 64, nullable = false)
    var id: Long = 0
        private set

    /** 节点类型；列名避开 MySQL 关键字 `type`（逻辑名仍是"type 列"，见蓝图）。 */
    @Enumerated(EnumType.STRING)
    @Column(name = "org_node_type", length = 16, nullable = false)
    var type: OrgNodeType = OrgNodeType.DEPARTMENT
        private set

    @Column(name = "campus_active", nullable = false)
    var campusActive: Boolean = true
        private set

    fun setCalendarLifecycleActive(active: Boolean) {
        check(type == OrgNodeType.CAMPUS && !isLogicallyDeleted)
        campusActive = active
    }

    @Column(name = "parent_id", length = 64)
    var parentId: Long? = null
        private set

    /** 扁平校区配置 JSON；`stage` 是保留键，HQ/DEPARTMENT 恒为 null。 */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "config_json", columnDefinition = "json")
    var configJson: CampusConfigJson? = null
        private set

    @Column(name = "node_name", length = 100, nullable = false)
    var name: String = ""
        private set

    @Column(name = "address_json", length = 500)
    var addressJson: String? = null
        private set

    // 审计时间、乐观锁版本与逻辑删除标记来自 [OptAuditedEntity]（`opt_*` 四列）：
    // Phase 0.5 曾把"审计字段用 `@MappedSuperclass` 还是 Spring Data auditing"留到 Phase 1，
    // 并让三个实体各自声明 `created_at`/`updated_at`/`version`；维护者现已定下 `opt_*` 标准，
    // 于是统一继承基类——各表自己声明列名正是这套标准要消灭的偏差。

    /**
     * 建新行的唯一入口（**工厂方法而不是公开 setter**）。
     *
     * ADR-0005 要求"状态只能通过实体方法修改"：`private set` 挡住了外部赋值，
     * 而同一个模块内的适配器若用 `entity.apply { name = ... }` 就会撞上这个可见性——
     * 那不是麻烦，而是规则在起作用（它逼着我们把"哪些字段可改"写成方法）。
     */
    fun create(
        nodeId: Long,
        nodeType: OrgNodeType,
        parentNodeId: Long?,
        nodeName: String,
        address: String?,
        configJson: CampusConfigJson? = null,
    ) {
        id = nodeId
        type = nodeType
        parentId = parentNodeId
        name = nodeName
        addressJson = address
        this.configJson = configJson
    }

    /**
     * 更新可变字段（名称与地址）。
     *
     * `type` 与 `parentId` **刻意不在参数里**：聚合没有任何修改它们的入口
     * （"改名不改层级"），映射层若也可写，就把这条不变量从"代码里做不到"
     * 降级成"没人这么做"——前者能靠编译器守住，后者只能靠人。
     */
    fun updateInformation(nodeName: String, address: String?) {
        name = nodeName
        addressJson = address
    }

    /** 将聚合当前的 `stage + config` 完整同步到扁平 JSON。 */
    fun updateConfig(configJson: CampusConfigJson?) {
        this.configJson = configJson
    }

    override fun toString(): String = "OrgNodeEntity(id=$id, type=$type, name=$name)"
}

/** JSON 列的显式类型别名：扁平对象，值必须是 JSON 支持的原生类型。 */
typealias CampusConfigJson = Map<String, Any?>
