package com.kmpc.orgstructure.infrastructure.persistence

import com.kmpc.contracts.vo.CalendarDay
import com.kmpc.contracts.vo.CalendarScope
import com.kmpc.contracts.vo.OrgNodeType
import com.kmpc.contracts.vo.SchoolStage
import com.kmpc.orgstructure.domain.orgnode.CampusBriefView
import com.kmpc.orgstructure.domain.orgnode.CampusClazzExistencePort
import com.kmpc.orgstructure.domain.orgnode.CampusConfigReader
import com.kmpc.orgstructure.domain.orgnode.CampusConfigRegistry
import com.kmpc.orgstructure.domain.orgnode.CampusConfigValue
import com.kmpc.orgstructure.domain.orgnode.CampusConfigView
import com.kmpc.orgstructure.domain.orgnode.CampusListReader
import com.kmpc.orgstructure.domain.orgnode.NodeNotFoundException
import com.kmpc.orgstructure.domain.orgnode.NotACampusException
import com.kmpc.orgstructure.domain.orgnode.OrgNode
import com.kmpc.orgstructure.domain.orgnode.OrgNodeBriefView
import com.kmpc.orgstructure.domain.orgnode.OrgNodeListReader
import com.kmpc.orgstructure.domain.calendar.Calendar
import com.kmpc.orgstructure.domain.port.CalendarDayStore
import com.kmpc.orgstructure.domain.port.OrgNodeReader
import com.kmpc.orgstructure.domain.port.OrgNodeRepository
import com.kmpc.orgstructure.domain.port.OrgNodeSnapshot
import com.kmpc.platform.domain.id.IdGenerator
import jakarta.persistence.EntityManager
import java.time.Clock
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneOffset

/*
 * 仓储 / 读端口适配器（JPA 实现）。
 *
 * 这里承担"聚合 ↔ 实体"的搬运。为什么不把聚合本身做成 JPA 实体：
 * 聚合是纯 Kotlin（ArchUnit `domainMustNotDependOnFrameworks` 会 fail 掉带 `@Entity` 的领域类），
 * 而实体必须是普通 class + `var` + `private set` 的守规写法（ADR-0005）。
 * 两者的约束确实不同（聚合用 `val` 暴露只读状态并靠方法改写；实体需要可写字段），
 * 因此用一个显式映射层承接，代价是两个小函数，收益是两层各自都能守住自己的规则。
 *
 * SQL 一律写**逻辑表名**（`t_org_node` 等）：租户后缀由 `platform-persistence` 的
 * StatementInspector 在最终 SQL 上追加；本模块不做任何表名拼接。
 */

/** 组织节点仓储（写端口）。 */
open class JpaOrgNodeRepository(
    private val entityManager: EntityManager,
    private val clock: Clock,
) : OrgNodeRepository {

    override fun findById(nodeId: Long): OrgNode? =
        entityManager.find(OrgNodeEntity::class.java, nodeId)?.toDomain()

    override fun findHeadquarters(): OrgNode? =
        entityManager.createQuery(
            "select e from OrgNodeEntity e where e.type = :type",
            OrgNodeEntity::class.java,
        )
            .setParameter("type", OrgNodeType.HQ)
            .setMaxResults(1)
            .resultList
            .firstOrNull()
            ?.toDomain()

    /**
     * 幂等插入：先 `find`，命中即视为"已存在"。
     *
     * 不用"捕获主键冲突再返回 false"的做法：MySQL 的唯一键冲突会让当前事务进入
     * 不可继续的状态（Spring 侧还会被标记 rollback-only），而这条路径恰恰是
     * **重复投递**场景，不该因为"第二次投递"就把整个消费事务炸掉。
     * 真正的并发穿透（两个线程同时插同一个 id）由主键约束兜底：表现为一次投递失败重试，
     * 而重试时 `find` 必然命中——不会重复建节点，也不会永久卡住。
     */
    override fun insertIfAbsent(node: OrgNode): Boolean {
        if (entityManager.find(OrgNodeEntity::class.java, node.nodeId) != null) return false

        val entity = OrgNodeEntity()
        entity.create(
            nodeId = node.nodeId,
            nodeType = node.type,
            parentNodeId = node.parentId,
            nodeName = node.name,
            address = node.address,
            configJson = node.toConfigJson(),
        )
        entityManager.persist(entity)
        node.markPersisted()
        return true
    }

    override fun update(node: OrgNode): Boolean {
        val entity = entityManager.find(OrgNodeEntity::class.java, node.nodeId) ?: return false
        entity.updateInformation(
            nodeName = node.name,
            address = node.address,
        )
        entity.updateConfig(node.toConfigJson())
        node.markPersisted(entity.optVersion + 1L)
        return true
    }

    private fun OrgNodeEntity.toDomain(): OrgNode =
        OrgNode.restore(
            nodeId = id,
            type = type,
            parentId = parentId,
            name = name,
            address = addressJson,
            stage = configJson.stageValue()?.name,
            config = configJson.toDomainConfig(),
        )
}

/** 组织节点读端口。 */
open class JpaOrgNodeReader(
    private val entityManager: EntityManager,
) : OrgNodeReader {

    override fun find(nodeId: Long): OrgNodeSnapshot? =
        entityManager.find(OrgNodeEntity::class.java, nodeId)?.let { entity ->
            OrgNodeSnapshot(
                nodeId = entity.id,
                type = entity.type.name,
                parentId = entity.parentId,
                name = entity.name,
                // 只在 CAMPUS 上透出学段；HQ/DEPARTMENT 的 JSON 配置始终按 null 处理。
                stage = entity.configJson.stageValue()?.name
                    .takeIf { _ -> entity.type == OrgNodeType.CAMPUS },
            )
        }

    /**
     * 本租户全部未删除节点（**一条 JPQL，恒 1 次 SQL**）。
     *
     * 供 `StructureQueryService.nodeBriefs` 做"批量取名字 + 内存拼祖先链"用：
     * 列表装配若逐 id 点查，查询次数就与行数成正比（审计结论 #1a）。
     *
     * `order by e.id` 是刻意的：结果顺序稳定（排序在数据库侧，内存装配不必再排），
     * 也让"两个节点 id 相同"这类脏数据下的行为可复现。
     */
    override fun findAll(): List<OrgNodeSnapshot> =
        entityManager
            .createQuery("select e from OrgNodeEntity e order by e.id", OrgNodeEntity::class.java)
            .resultList
            .map { entity ->
                OrgNodeSnapshot(
                    nodeId = entity.id,
                    type = entity.type.name,
                    parentId = entity.parentId,
                    name = entity.name,
                    stage = entity.configJson.stageValue()?.name
                        .takeIf { _ -> entity.type == OrgNodeType.CAMPUS },
                )
            }
}

/**
 * 校区列表读端口（RM2 / 端点 T5）。
 *
 * 为什么用 JPQL 打实体而不是原生 SQL：这条查询**只读 `t_org_node`**、只需要按类型与两三个
 * 可选条件过滤，交给 Hibernate 生成 SQL 才能保证"逻辑表名 + 租户后缀"这条唯一路由规则
 * 不被绕过（原生 SQL 在这里没有任何收益，只多一处要审查改写目标的地方）。
 *
 * **`fullPath` 取 `node_name` 本身**：校区是顶层单位（`parent_id` 为 null，由聚合不变量
 * `validateHierarchy` 守住），它的全路径就是自己的名字——`docs/API.md` §3.3
 * （"校区的路径只有自己：它是顶层单位"）与 `api.md` §3.5 的字段说明都写了这条。
 * 不在这里递归上溯祖先链，是因为这条链**恒为一层**，为它引入递归只会多一处能出错的地方；
 * 将来若允许校区嵌套展示，改动点是本方法（契约里 `fullPath` 这个字段因此保留）。
 */
open class JpaCampusListReader(
    private val entityManager: EntityManager,
) : CampusListReader {

    override fun list(keyword: String?, stage: SchoolStage?): List<CampusBriefView> {
        val jpql = buildString {
            append("select e from OrgNodeEntity e where e.type = :type")
            if (keyword != null) append(" and lower(e.name) like :keyword escape '$LIKE_ESCAPE'")
            append(" order by e.id asc")
        }
        val query = entityManager.createQuery(jpql, OrgNodeEntity::class.java)
            .setParameter("type", OrgNodeType.CAMPUS)
        keyword?.let { query.setParameter("keyword", "%${escapeLike(it.lowercase())}%") }

        return query.resultList
            .asSequence()
            .map { entity -> entity to entity.configJson.stageValue() }
            .filter { (_, entityStage) -> stage == null || entityStage == stage }
            .map { (entity, entityStage) ->
                CampusBriefView(
                    campusId = entity.id,
                    name = entity.name,
                    fullPath = entity.name,
                    stage = entityStage,
                )
            }
            .toList()
    }

    /**
     * 转义 LIKE 的通配符（`%` / `_` / 转义符本身）。
     *
     * 不转义时，用户输入 `%` 会匹配全部校区、输入 `_` 会匹配任意单字符——
     * 前者只是"过滤失效"，后者会让"搜 `_` 找不到东西"变成无法解释的现象。
     *
     * **转义符取 `!` 而不是反斜杠**：反斜杠要穿过三层（Kotlin 字符串字面量 → JPQL →
     * MySQL 字符串字面量），任何一层少写一个反斜杠都变成运行期错误——真库上实测踩到过
     * `SemanticException: Escape character literals must have exactly a single character`。
     * `!` 在三层里都不需要转义，一眼能数清它是**一个**字符。
     */
    private fun escapeLike(value: String): String = value
        .replace(LIKE_ESCAPE.toString(), "$LIKE_ESCAPE$LIKE_ESCAPE")
        .replace("%", "${LIKE_ESCAPE}%")
        .replace("_", "${LIKE_ESCAPE}_")

    private companion object {
        /** LIKE 的转义符（见 [escapeLike]：不用反斜杠的理由）。 */
        const val LIKE_ESCAPE = '!'
    }
}

/**
 * 组织节点枚举读适配器（RM5 / T17）：单条 JPQL 取回本租户非删除节点，在内存完成过滤、父节点校验与 `fullPath` 拼接（无 N+1）。
 * 依赖既有分表路由（ADR-0001）与 `@SQLRestriction` 软删过滤（ADR-0005）；`parentId` 与 `type` 独立过滤。
 * 详见 `docs/backend/design-notes/org-structure.md#jparepositoriesktjpaorgnodelistreader`。
 */
open class JpaOrgNodeListReader(
    private val entityManager: EntityManager,
) : OrgNodeListReader {

    override fun list(parentId: Long?, type: OrgNodeType?): List<OrgNodeBriefView> {
        // ① 单次查询：本租户全部非删除节点（排序在这里定，见 KDoc 的"排序"说明）。
        val nodes = entityManager.createQuery(
            "select e from OrgNodeEntity e order by e.id asc",
            OrgNodeEntity::class.java,
        ).resultList

        // ② 两张映射，供后面"存在性判定"与"全路径上溯"共用（不再有任何回查）。
        val nameById = nodes.associate { it.id to it.name }
        val parentById = nodes.associate { it.id to it.parentId }

        // ③ 父节点存在性：不在本租户可见集合里就是"不存在"（不存在 / 属于别的租户 / 已被软删
        //    三种情形同一答案——区分它们会把本端点变成"探测别的租户有哪些 id"的接口）。
        if (parentId != null && parentId !in nameById) throw NodeNotFoundException(parentId)

        // ④ 过滤。**父节点维度不是无条件的 `node.parentId == parentId`**（2026-10-04 修正）：
        //    那个写法把"缺省 parentId"与"只要顶层单位"绑死，于是再按 type 过滤时，
        //    `?type=DEPARTMENT` 恒为空（部门都不是顶层单位）——静默错误的答案，不是报错。
        //    现在的口径是：缺省 parentId 时**父节点维度不设限**，只在 type 也缺省时才落到"顶层单位"。
        return nodes
            .asSequence()
            .filter { node ->
                when {
                    // ① 给了 parentId ⇒ 它的直接子节点（行为不变）
                    parentId != null -> node.parentId == parentId
                    // ② 没给 parentId、给了 type ⇒ 整租户（父节点维度不设限，由下一行按 type 过滤）
                    type != null -> true
                    // ③ 两个都不给 ⇒ 顶层单位（`parent_id IS NULL`，行为不变）
                    else -> node.parentId == null
                }
            }
            .filter { node -> type == null || node.type == type }
            .map { node ->
                OrgNodeBriefView(
                    nodeId = node.id,
                    name = node.name,
                    nodeType = node.type,
                    parentId = node.parentId,
                    fullPath = renderFullPath(node.id, nameById, parentById),
                )
            }
            .toList()
    }

    /**
     * 全路径：沿 `parentId` 上溯，把祖先的名字用 `/` 拼起来（同 `StructureQueryService.fullPath` 的口径）。
     *
     * 顶层单位的 `parentId` 为 `null`，循环即终止 ⇒ 它的全路径就是自己的名字
     * （`docs/API.md` §3.3："校区的路径只有自己：它是顶层单位"）。
     *
     * **环与超深防御同 `StructureQueryService.fullPath`**：数据里若出现环（人工改库）或异常深链，
     * 返回 `null` 而不是无限循环——查询接口不该把一次数据损坏变成线程挂死。
     * 断链（祖先链中间某个节点被软删 ⇒ 不在映射里）同样返回 `null`：此时"路径"没有诚实答案，
     * 编一个（比如只给后半段）会让前端把部门显示成顶层单位。
     *
     * **按类型整租户过滤这条路径复用的就是本方法**：两张映射建在**本租户全部非删除节点**上，
     * 与本次返回哪几行无关 ⇒ "不给 `parentId` 直接查 `type=DEPARTMENT`"时，
     * 部门的 `fullPath` 照样拼出 `父单位名/部门名`，**没有第二套上溯**（环保护与深度上限也只有这一份）。
     * 唯一的例外是父单位本身已被软删：那时祖先链断在映射外，按上面的约定回落为 `null`。
     */
    private fun renderFullPath(
        nodeId: Long,
        nameById: Map<Long, String>,
        parentById: Map<Long, Long?>,
    ): String? {
        val visited = LinkedHashSet<Long>()
        val names = ArrayDeque<String>()
        var current: Long? = nodeId

        while (current != null) {
            if (!visited.add(current)) return null
            if (visited.size > MAX_HIERARCHY_DEPTH) return null

            names.addFirst(nameById[current] ?: return null)
            current = parentById[current]
        }
        return names.joinToString(PATH_SEPARATOR)
    }

    private companion object {

        /**
         * 路径分隔符（`/`）：与 `GET /api/org/nodes/{nodeId}/path`、员工视图的 `unitPath` 同一口径
         * （`"城北幼儿园/教务部"`）。三处必须是同一个字符，否则前端要按来源分别解析。
         */
        const val PATH_SEPARATOR = "/"

        /**
         * 组织树最大深度。
         *
         * 本阶段层级恒为两层（`OrgNode.validateHierarchy`：HQ/CAMPUS → DEPARTMENT），
         * 取 32 是给未来的多级部门留余量，同时足以把"环"挡在超时之前
         * （与 `StructureQueryService.MAX_HIERARCHY_DEPTH` 取值相同，两处都只是防御性上限）。
         */
        const val MAX_HIERARCHY_DEPTH = 32
    }
}

/** T15 的校区配置读端口。 */
open class JpaCampusConfigReader(
    private val entityManager: EntityManager,
) : CampusConfigReader {

    override fun find(campusId: Long): CampusConfigView? {
        val entity = entityManager.find(OrgNodeEntity::class.java, campusId) ?: return null
        if (entity.type != OrgNodeType.CAMPUS) {
            throw NotACampusException(campusId, entity.type.name)
        }
        return CampusConfigView(
            campusId = campusId,
            values = entity.configJson ?: emptyMap(),
        )
    }
}

/** 把聚合状态展开为 `config_json` 的扁平对象；非校区恒为 null。 */
private fun OrgNode.toConfigJson(): CampusConfigJson? {
    if (type != OrgNodeType.CAMPUS) return null
    return buildMap {
        stage?.let { put(CampusConfigRegistry.STAGE_KEY, it.name) }
        config.forEach { (key, value) -> put(key, value.toRaw()) }
    }.takeIf { it.isNotEmpty() }
}

/** 宽容读取 `config_json.stage`：缺失、类型不对或枚举值非法均按未设置处理。 */
private fun CampusConfigJson?.stageValue(): SchoolStage? =
    (this?.get(CampusConfigRegistry.STAGE_KEY) as? String)?.let(SchoolStage::of)

/** 只恢复注册表中非保留键；历史脏值或未登记键被忽略，不阻止整个节点读取。 */
private fun CampusConfigJson?.toDomainConfig(): Map<String, CampusConfigValue> =
    this.orEmpty()
        .asSequence()
        .filter { (key, _) -> key != CampusConfigRegistry.STAGE_KEY }
        .mapNotNull { (key, raw) ->
            runCatching { CampusConfigRegistry.parseRaw(key, raw) }.getOrNull()?.let { key to it }
        }
        .toMap()

/**
 * "该校区是否已有班级"端口（T13 学段冻结守卫）的 **JDBC 原生 count 实现**。
 *
 * ## 为什么是原生 SQL，而且是**故意**的
 *
 * 要回答的问题只有一个事实："`t_clazz` 里有没有属于该校区的非删除行"。
 *
 * - **不用班级实体/聚合**：v2 班级实体已在 P2-3a 删除，v4 单层班级实体随后落地；
 *   而本守卫与"班级长什么样"无关，只要"有行"这一个事实——因此刻意不绑任何一版实体。
 * - **不用班级读端口**（如 `activeClazzIds`）：那个口径是**未结班**，会漏掉已结班的历史班级，
 *   而学段冻结必须把历史班级一起算（改学段会重解释它们的派生年级，见
 *   [com.kmpc.orgstructure.domain.orgnode.CampusStageFrozenException]）。
 * - **表名/列名跨 v2 与 v4 完全一致**：`t_clazz`、`campus_id`、`opt_deleted` 三处在两版模型里
 *   定义相同，因此班级模型切换后**本实现依然正确**，不需要跟着改（这是选原生 SQL 而不是
 *   绑实体的核心理由）。
 *
 * SQL 写**逻辑表名**：租户后缀由 `platform-persistence` 的 StatementInspector 在最终 SQL 上追加，
 * 因此本类不拼任何表名（与其它仓储同一纪律）。`existsAnyClazz` 不在租户上下文里调用时
 * 由平台快速失败（表现为缺租户上下文的异常），不会静默查模版表。
 */
open class JdbcCampusClazzExistencePort(
    private val entityManager: EntityManager,
) : CampusClazzExistencePort {

    override fun existsAnyClazz(campusId: Long): Boolean =
        (entityManager.createNativeQuery(COUNT_ANY_CLAZZ_SQL)
            .setParameter(1, campusId)
            .singleResult as Number).toLong() > 0

    private companion object {
        /**
         * `opt_deleted = 0` 是逻辑删除口径（ADR-0005 的 `opt_*` 四列）：
         * 已删除的行不算"这个校区建过班级"。
         */
        const val COUNT_ANY_CLAZZ_SQL =
            "select count(*) from t_clazz where campus_id = ? and opt_deleted = 0"
    }
}

/** 日历行存储（读 + 三种明确写入）。 */
open class JpaCalendarDayStore(
    private val entityManager: EntityManager,
    private val clock: Clock,
    private val idGenerator: IdGenerator,
) : CalendarDayStore {

    override fun findGlobalYear(year: Int): List<CalendarDay> =
        entityManager.createQuery(
            "select e from CalendarRowEntity e " +
                "where e.scope = :scope and e.year = :year order by e.date asc",
            CalendarRowEntity::class.java,
        )
            .setParameter("scope", CalendarScope.GLOBAL)
            .setParameter("year", year)
            .resultList
            .map { it.toContract() }

    override fun findCampusYear(campusId: Long, year: Int): List<CalendarDay> =
        entityManager.createQuery(
            "select e from CalendarRowEntity e " +
                "where e.scope = :scope and e.campusId = :campusId and e.year = :year order by e.date asc",
            CalendarRowEntity::class.java,
        )
            .setParameter("scope", CalendarScope.CAMPUS)
            .setParameter("campusId", campusId)
            .setParameter("year", year)
            .resultList
            .map { it.toContract() }

    override fun findCampusRange(campusId: Long, from: LocalDate, to: LocalDate): List<CalendarDay> =
        entityManager.createQuery(
            "select e from CalendarRowEntity e " +
                "where e.scope = :scope and e.campusId = :campusId " +
                "  and e.date between :from and :to order by e.date asc",
            CalendarRowEntity::class.java,
        )
            .setParameter("scope", CalendarScope.CAMPUS)
            .setParameter("campusId", campusId)
            .setParameter("from", from)
            .setParameter("to", to)
            .resultList
            .map { it.toContract() }

    override fun overriddenDates(campusId: Long, year: Int): Set<LocalDate> =
        findCampusYear(campusId, year).map { it.date }.toSet()

    /**
     * 按年整体替换全局模板行（R6）。
     *
     * ## 为什么这里**不能**用 JPQL 批量删除（Phase 0.7.3 实测踩到的平台缺口）
     *
     * 直觉写法是 `createQuery("delete from CalendarRowEntity e where ...").executeUpdate()`，
     * 但 Hibernate 为**带别名的 JPQL 批量删除**生成的 SQL 是 MySQL 的多表删除形式：
     * `delete cre1_0 from t_calendar cre1_0 where ...`，而 `DruidTenantSqlRewriter` 对这种形态
     * **不改写表名**（AST 里前导的 `cre1_0` 与 `from t_calendar` 分属不同节点，visitor 只看 `t_` 前缀的
     * `SQLExprTableSource`，实测该 SQL 原样返回）。后果不是报错，而是：
     * **删除打在模版表 `t_calendar` 上（0 行），租户行原封不动** —— 于是紧接着的插入撞 UK，
     * 报 `Duplicate entry 'GLOBAL--<date>'`；更安静的变体是"该删的没删、该没的还在"。
     *
     * 因此本方法改用**逐行 `remove()`**：它生成 `delete from t_calendar where calendar_row_id=?`
     * （单表、无别名），这种形态的改写在同一次实测里是正确的。
     * 代价是大批量删除多几条语句——全局模板一年最多 366 行，可忽略。
     *
     * 该缺口已登记进报告，需要平台侧修 `DruidTenantSqlRewriter`（补多表删除形态 +
     * "SQL 里还有未改写的 `t_` 表名就快速失败"的兜底），否则任何上下文踩到都会是静默不生效。
     */
    override fun replaceGlobalYear(year: Int, rows: List<CalendarDay>) {
        // 删除与插入必须同事务（调用方 `@Transactional`）：中间态"这一年没有模板"会被
        // 并发的一次 `CalendarQueryPort` 调用读成"全年按自然周末推断"，给 attendance 错误的点名骨架。
        val existing = entityManager.createQuery(
            "select e from CalendarRowEntity e where e.scope = :scope and e.year = :year",
            CalendarRowEntity::class.java,
        )
            .setParameter("scope", CalendarScope.GLOBAL)
            .setParameter("year", year)
            .resultList
        existing.forEach { entityManager.remove(it) }

        // 必须**立即**把删除刷下去，再插入新行。
        //
        // 原因：Hibernate 的 ActionQueue 执行顺序是"先插入、后删除"，因此新行会撞上尚未被
        // 删掉的旧行（UK `(scope, campus_id, calendar_date)`），报
        // `Duplicate entry 'GLOBAL--2026-05-01' for key uk_calendar_scope_campus_date`
        // ——一条看起来像"数据重复"、实际是"两条语句顺序错了"的报错。先 flush 把删除落下去即可。
        entityManager.flush()

        val now = LocalDateTime.now(clock.withZone(ZoneOffset.UTC))
        rows.forEach { persistRow(CalendarScope.GLOBAL, Calendar.GLOBAL_CAMPUS_ID, year, it, now) }
    }

    override fun insertOverrides(scope: CalendarScope, campusId: Long?, rows: List<CalendarDay>) {
        require(scope == CalendarScope.CAMPUS) {
            "逐日覆盖只对校区日历有效：全局模板走 replaceGlobalYear（R6 按年替换）"
        }
        val owner = requireNotNull(campusId) { "校区覆盖必须给出 campusId" }
        val now = LocalDateTime.now(clock.withZone(ZoneOffset.UTC))
        rows.forEach { persistRow(scope, owner, it.date.year, it, now) }
    }

    override fun deleteOverride(campusId: Long, date: LocalDate) {
        val loaded = entityManager.createQuery(
            "select e from CalendarRowEntity e " +
                "where e.scope = :scope and e.campusId = :campusId and e.date = :date",
            CalendarRowEntity::class.java,
        )
            .setParameter("scope", CalendarScope.CAMPUS)
            .setParameter("campusId", campusId)
            .setParameter("date", date)
            .resultList
        loaded.forEach { entityManager.remove(it) }
    }

    private fun persistRow(
        scope: CalendarScope,
        campusId: Long,
        year: Int,
        day: CalendarDay,
        now: LocalDateTime,
    ) {
        val entity = CalendarRowEntity()
        entity.create(
            rowId = idGenerator.nextId(),
            scope = scope,
            campusId = campusId,
            year = year,
            date = day.date,
            dayType = day.type,
            remark = day.remark,
        )
        entityManager.persist(entity)
    }

    private fun CalendarRowEntity.toContract(): CalendarDay =
        CalendarDay(date = date, type = dayType, remark = remark)
}
