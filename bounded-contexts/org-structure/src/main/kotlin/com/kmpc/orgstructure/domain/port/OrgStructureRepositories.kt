package com.kmpc.orgstructure.domain.port

import com.kmpc.orgstructure.domain.orgnode.OrgNode

/*
 * org-structure 的持久化端口（领域层定义、infrastructure 实现）。
 *
 * 为什么领域层定义端口、而不是应用层直接用 Spring Data Repository：
 * 聚合是**纯 Kotlin**（ADR-0005 / ArchUnit `domainMustNotDependOnFrameworks`），
 * 它不能被 JPA 实体承接。于是"聚合 ↔ 实体 ↔ 表"的搬运被显式放在两个端口之间：
 * 写端口收发聚合（命令路径），读端口收发只读快照（查询路径）。
 *
 * 读端口刻意**不返回聚合**：查询不该为了读一个名字而加载整个聚合并触发变更检测。
 * 本阶段的读端口直接命中聚合表（同一事务、强一致），Phase 4.1 换成事件喂养的 RM 投影后
 * 端口签名不变，只换实现——这正是"先直读、后投影"能平滑演进的原因。
 */

/** 组织节点写端口（命令路径）。 */
interface OrgNodeRepository {

    /** 按 id 加载聚合；不存在返回 null。 */
    fun findById(nodeId: Long): OrgNode?

    /**
     * 加载本租户的总部（`type=HQ`）；不存在返回 null。
     *
     * 总部每租户恰好一个（它由 `TenantRegisteredEvt` 订阅创建，且无业务命令面），
     * 因此"总部是否已存在"是本上下文表达"这个租户已经初始化过组织树"的方式。
     * 精确按 `type=HQ` 过滤而不是"取 parent_id 为空的行"：
     * 后者会把**任何一个校区**当成总部（校区也是顶层单位），从而把"漏建总部"掩盖成"已初始化"。
     */
    fun findHeadquarters(): OrgNode?

    /**
     * 幂等插入。
     *
     * 幂等语义是**给总部订阅用的**：`TenantRegisteredEvt` 可能被重复投递
     * （发件箱是 at-least-once），第二次插入必须是无副作用的空操作而不是主键冲突。
     *
     * @return true 表示本次真的插入了新行
     */
    fun insertIfAbsent(node: OrgNode): Boolean

    /**
     * 更新已存在的聚合。
     *
     * @return true 表示确实更新了一行；false 表示行不存在（调用方据此报"节点不存在"）
     */
    fun update(node: OrgNode): Boolean
}

/** 组织节点读端口（查询路径，返回只读快照）。 */
interface OrgNodeReader {

    /** 节点快照；不存在返回 null。 */
    fun find(nodeId: Long): OrgNodeSnapshot?

    /**
     * **一次取回本租户全部未删除节点**（批量装配的原料）。
     *
     * ## 为什么读端口要暴露"全量"
     *
     * `StructureQueryPort.nodeBriefs` 要回答"这批 id 各自的名字与祖先链"，而
     * 逐 id 点查正是审计结论 #1a 的 N+1 根因。组织树是**人工维护的小集合**
     * （1 总部 + 个位数校区 + 每单位十数部门，量级依据见
     * `docs/ddd-modeling-v4/org/query-readmodels.md` §3），因此"全量取回 + 内存装配"
     * 比"每行一次祖先点查"便宜得多，且查询次数**恒为 1**。
     *
     * 这与 `JpaOrgNodeListReader`（T17 枚举端点）的实现取舍是同一条
     * （那里的 KDoc 写了完整依据）：不这么做的话，每个消费方都会各自踩一次 N+1。
     *
     * 软删由 `OptAuditedEntity` 的 `@SQLRestriction("opt_deleted = 0")` 统一过滤，
     * 本方法不手写该条件（过滤条件只有一处来源）。
     */
    fun findAll(): List<OrgNodeSnapshot>

    /** 同类判定用的轻量存在性检查（不装配快照）。 */
    fun exists(nodeId: Long): Boolean = find(nodeId) != null
}

/** 组织节点只读快照（跨端口传值，不是聚合）。 */
data class OrgNodeSnapshot(
    val nodeId: Long,
    /** 节点类型名（快照不引领域枚举，避免读路径把领域类型扩散到适配器之外）。 */
    val type: String,
    val parentId: Long?,
    val name: String,
    /**
     * 学段名（`KINDERGARTEN` / `PRIMARY` / `JUNIOR` / `SENIOR` / `TRAINING`）。
     *
     * **只有 `CAMPUS` 有值，其余类型一定是 `null`**——与建校区时"总部/部门带学段要显式拒绝"
     * 是同一条不变量，只在读侧表现为"空"而不是报错（历史脏行不该让详情接口 500）。
     * 默认 `null` 也让既有构造点（测试替身、其它适配器）不必跟着改。
     */
    val stage: String? = null,
)
