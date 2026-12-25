package com.kmpc.orgstructure.application.command

import com.kmpc.contracts.response.ErrorCode
import com.kmpc.contracts.vo.OrgNodeType
import com.kmpc.contracts.vo.SchoolStage
import com.kmpc.orgstructure.domain.event.CampusOpenedEvt
import com.kmpc.orgstructure.domain.event.CampusStageRevisedEvt
import com.kmpc.orgstructure.domain.orgnode.CampusClazzExistencePort
import com.kmpc.orgstructure.domain.orgnode.CampusStageFrozenException
import com.kmpc.orgstructure.domain.orgnode.CampusStageRequiredException
import com.kmpc.orgstructure.domain.orgnode.InvalidCampusStageException
import com.kmpc.orgstructure.domain.orgnode.NodeNotFoundException
import com.kmpc.orgstructure.domain.orgnode.NotACampusException
import com.kmpc.orgstructure.domain.orgnode.OrgNode
import com.kmpc.orgstructure.domain.orgnode.OrgNodeNumbering
import com.kmpc.orgstructure.domain.port.OrgNodeRepository
import com.kmpc.orgstructure.domain.port.OrgNumberSequencePort
import com.kmpc.platform.domain.DomainEvent
import com.kmpc.platform.outbox.OutboxRecorder
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * `OrgNodeCommandHandler` 的应用层单测（**纯 Kotlin，不启动 Spring、不连库**）。
 *
 * 覆盖 T12（建校区带 `stage`）与 **T13 的三条守卫**：
 * ① 目标必须存在且是校区；② 该校区必须尚无任何班级（含已结班的历史班级）；③ `stage` 必须合法。
 * 这三条里有两条要查库（节点、班级存在性），因此**不能在聚合单测里覆盖**——
 * 它们是本类（编排层）的职责，用假端口把"库里的状态"直接摆出来测。
 *
 * 与 IT 的分工：本类证明"守卫的顺序与错误码"（不需要真库，跑得飞快、可穷举），
 * `OrgStructureApiTest` 证明"这条链真的接上了真库与租户改写"。
 */
class OrgNodeCommandHandlerTest {

    private val tenantId = 9000501L
    private val campusId = OrgNodeNumbering.unitId(tenantId, 2)

    /** 总部 id：单位序号 00001（`OrgNodeNumbering` 保留给总部）。 */
    private val headquartersId = OrgNodeNumbering.unitId(tenantId, 1)
    private val at: Instant = Instant.parse("2026-03-01T08:00:00Z")

    private fun handler(
        nodes: MutableMap<Long, OrgNode> = mutableMapOf(),
        hasClazz: Boolean = false,
        outbox: RecordingOutbox = RecordingOutbox(),
    ): Triple<OrgNodeCommandHandler, FakeOrgNodeRepository, RecordingOutbox> {
        // 每个用例都先摆一个总部：建校区要求组织树已初始化（`handle(OpenCampusCmd)` 的第一条守卫），
        // 而 T13 的用例与总部无关——统一摆上，避免每个用例各写一遍这段前置。
        nodes.putIfAbsent(headquartersId, headquarters())
        val repository = FakeOrgNodeRepository(nodes)
        val handler = OrgNodeCommandHandler(
            repository = repository,
            tenantIds = { tenantId },
            sequences = FixedSequences(),
            clock = Clock.fixed(at, ZoneOffset.UTC),
            campusClazzes = CampusClazzExistencePort { hasClazz },
            outbox = outbox,
        )
        return Triple(handler, repository, outbox)
    }

    /** 建校区时入队的 E1 是"建校区"这件事的事件；T13 用例只关心改学段产生的事件，先清空。 */
    private fun campus(stage: String?): OrgNode = OrgNode.create(
        nodeId = campusId,
        type = OrgNodeType.CAMPUS,
        parentId = null,
        parentType = null,
        name = "城北校区",
        address = null,
        tenantId = tenantId,
        createdAt = at,
        stage = stage,
    ).also {
        it.pullPendingEvents()
        it.markPersisted()
    }

    /** 已存在的总部（顶层单位之一；建校区要求它已经存在）。 */
    private fun headquarters(): OrgNode = OrgNode.create(
        nodeId = headquartersId,
        type = OrgNodeType.HQ,
        parentId = null,
        parentType = null,
        name = "示范学校",
        address = null,
        tenantId = tenantId,
        createdAt = at,
    ).also {
        it.pullPendingEvents()
        it.markPersisted()
    }

    // ── T12 ──────────────────────────────────────────────────────────────────

    @Test
    fun `建校区把学段透传给聚合（解析结果落进事件）`() {
        val (commands, _, outbox) = handler()

        val result = commands.handle(OpenCampusCmd(name = "城北校区", stage = "junior"))

        val campus = outbox.events.single() as CampusOpenedEvt
        assertEquals(campusId.toString(), result.aggregateId)
        assertEquals(1, result.recordedEvents)
        assertEquals(SchoolStage.JUNIOR, campus.stage, "大小写与空白由聚合的 SchoolStage.of 宽容解析")
    }

    @Test
    fun `建校区缺学段在聚合守卫处失败（20010）`() {
        val (commands, repository, _) = handler()

        val failure = assertFailsWith<CampusStageRequiredException> {
            commands.handle(OpenCampusCmd(name = "城北校区", stage = null))
        }

        assertEquals(ErrorCode.CAMPUS_STAGE_REQUIRED, failure.errorCode)
        assertTrue(repository.inserted.isEmpty(), "被拒绝的建校区不得留下任何写入")
    }

    // ── T13：三条守卫 ─────────────────────────────────────────────────────────

    @Test
    fun `T13 成功：改学段写回聚合并发事件`() {
        val nodes = mutableMapOf(campusId to campus("JUNIOR"))
        val outbox = RecordingOutbox()
        val (commands, repository, _) = handler(nodes = nodes, outbox = outbox)

        val result = commands.handle(ReviseCampusStageCmd(campusId, "SENIOR", "学段建错"))

        assertEquals(1, result.recordedEvents)
        assertEquals(SchoolStage.SENIOR, nodes.getValue(campusId).stage)
        assertEquals(listOf(campusId), repository.updated, "学段必须真的写回（否则事件与状态不一致）")
        val event = outbox.events.single() as CampusStageRevisedEvt
        assertEquals(SchoolStage.JUNIOR, event.previousStage)
        assertEquals(SchoolStage.SENIOR, event.newStage)
        assertEquals("学段建错", event.reason)
    }

    @Test
    fun `T13 守卫①：节点不存在报 20001，不是校区报 20010`() {
        val (commands, _, _) = handler()
        val missing = assertFailsWith<NodeNotFoundException> {
            commands.handle(ReviseCampusStageCmd(999_999L, "PRIMARY", null))
        }
        assertEquals(ErrorCode.ORG_NODE_NOT_FOUND, missing.errorCode)

        // 部门：节点存在、类型不对 —— 用 **20010**（"这个操作需要校区语境"），
        // 而不是 20001（"不存在"）。契约口径见 docs/API.md 端点表 7a 行 + §3.3：
        // "非校区 / 缺 stage → 20010"，"stage 取值非法 → 90001"（见守卫③-b）。
        val department = OrgNode.create(
            nodeId = OrgNodeNumbering.subUnitId(campusId, 1),
            type = OrgNodeType.DEPARTMENT,
            parentId = campusId,
            parentType = OrgNodeType.CAMPUS,
            name = "教务部",
            address = null,
            tenantId = tenantId,
            createdAt = at,
        ).also { it.markPersisted() }
        val nodes = mutableMapOf(department.nodeId to department)
        val (commandsWithDepartment, _, _) = handler(nodes = nodes)

        val failure = assertFailsWith<NotACampusException> {
            commandsWithDepartment.handle(ReviseCampusStageCmd(department.nodeId, "PRIMARY", null))
        }
        assertEquals(ErrorCode.CAMPUS_STAGE_REQUIRED, failure.errorCode)
        assertEquals(20010, failure.errorCode.code)
    }

    @Test
    fun `T13 守卫②：该校区已有班级则冻结（90001），且不写入、不发事件`() {
        val nodes = mutableMapOf(campusId to campus("JUNIOR"))
        val outbox = RecordingOutbox()
        // 假端口返回"有班级"：**含已结班的历史班级**（这正是不能复用 activeClazzIds 的原因，
        // 见 JdbcCampusClazzExistencePort 的 KDoc）
        val (commands, repository, _) = handler(nodes = nodes, hasClazz = true, outbox = outbox)

        val failure = assertFailsWith<CampusStageFrozenException> {
            commands.handle(ReviseCampusStageCmd(campusId, "PRIMARY", "想改成小学"))
        }

        assertEquals(ErrorCode.PARAM_INVALID, failure.errorCode)
        assertTrue(failure.message!!.contains("学段已冻结"), "报错必须说清为什么不能改：${failure.message}")
        assertEquals(SchoolStage.JUNIOR, nodes.getValue(campusId).stage, "被拒绝的变更不得改状态")
        assertTrue(repository.updated.isEmpty(), "被拒绝的变更不得写库")
        assertTrue(outbox.events.isEmpty(), "被拒绝的变更不得发事件")
    }

    @Test
    fun `T13 守卫③-a：没给 stage（null、空白）报 20010，且不写入、不发事件`() {
        listOf(null, "", "   ").forEach { submitted ->
            val nodes = mutableMapOf(campusId to campus("JUNIOR"))
            val (commands, repository, outbox) = handler(nodes = nodes)

            val failure = assertFailsWith<CampusStageRequiredException>("stage=「$submitted」不该被接受") {
                commands.handle(ReviseCampusStageCmd(campusId, submitted, null))
            }

            assertEquals(ErrorCode.CAMPUS_STAGE_REQUIRED, failure.errorCode)
            assertEquals(20010, failure.errorCode.code)
            assertEquals(SchoolStage.JUNIOR, nodes.getValue(campusId).stage)
            assertTrue(repository.updated.isEmpty())
            assertTrue(outbox.events.isEmpty())
        }
    }

    @Test
    fun `T13 守卫③-b：给了但取值非法报 90001 并带字段级明细`() {
        // ⚠️ 列表里**只能放真正不存在的取值**：`SchoolStage.of` 按枚举名做"大小写不敏感 + 去首尾空白"
        // 的宽容解析，所以 `"primary"`、`" PRIMARY "` 都是**合法**的（正向断言见守卫③-c）；
        // 也没有中文别名（`"小学"`/`"高中"` 不认）；`"K1"` 是**年级**而不是学段。
        listOf("UNIVERSITY", "小学", "K1").forEach { submitted ->
            val nodes = mutableMapOf(campusId to campus("JUNIOR"))
            val (commands, repository, outbox) = handler(nodes = nodes)

            val failure = assertFailsWith<InvalidCampusStageException>("stage=「$submitted」不该被接受") {
                commands.handle(ReviseCampusStageCmd(campusId, submitted, null))
            }

            // 非法枚举值属于**参数校验**家族（90001 可带字段级明细），与"没给"（20010）分开：
            // 前者的 msg 会列出可选值、后者不会，前端据此决定是"高亮必填项"还是"提示取值不合法"。
            assertEquals(ErrorCode.PARAM_INVALID, failure.errorCode)
            assertEquals(90001, failure.errorCode.code)
            val data = failure.data as Map<*, *>
            val fieldErrors = data["fieldErrors"] as Map<*, *>
            assertTrue(fieldErrors.containsKey("stage"), "必须给出字段级明细：$data")
            assertEquals(SchoolStage.JUNIOR, nodes.getValue(campusId).stage)
            assertTrue(repository.updated.isEmpty())
            assertTrue(outbox.events.isEmpty())
        }
    }

    @Test
    fun `T13 守卫③-c：大小写与首尾空白被宽容解析（合法，不报错）`() {
        // 这条是 ③-b 的**边界对照**：把"格式差异"与"取值非法"分开钉住。
        // 入参来自 HTTP 表单，多打一个空格或大小写不一致不该让用户重填（`SchoolStage.of` 的宽容口径）。
        listOf("primary", " PRIMARY ", "Primary").forEach { submitted ->
            val nodes = mutableMapOf(campusId to campus("JUNIOR"))
            val (commands, _, _) = handler(nodes = nodes)

            commands.handle(ReviseCampusStageCmd(campusId, submitted, null))

            assertEquals(
                SchoolStage.PRIMARY,
                nodes.getValue(campusId).stage,
                "「$submitted」应被宽容解析为 PRIMARY，而不是当成非法取值拒绝",
            )
        }
    }

    @Test
    fun `T13 改成同一学段：成功但 recordedEvents 为 0（空变更不记事件、不写库）`() {
        val nodes = mutableMapOf(campusId to campus("JUNIOR"))
        val outbox = RecordingOutbox()
        val (commands, repository, _) = handler(nodes = nodes, outbox = outbox)

        val result = commands.handle(ReviseCampusStageCmd(campusId, "JUNIOR", "重复提交"))

        assertEquals(0, result.recordedEvents)
        assertEquals(campusId.toString(), result.aggregateId)
        assertTrue(repository.updated.isEmpty(), "空变更不该产生一次多余的 UPDATE")
        assertTrue(outbox.events.isEmpty())
    }

    // ── 假实现 ───────────────────────────────────────────────────────────────

    /** 内存仓储：把 `update`/`insertIfAbsent` 记录下来，用来断言"被拒绝的命令没有写库"。 */
    private class FakeOrgNodeRepository(
        private val nodes: MutableMap<Long, OrgNode>,
    ) : OrgNodeRepository {
        val inserted = mutableListOf<Long>()
        val updated = mutableListOf<Long>()

        override fun findById(nodeId: Long): OrgNode? = nodes[nodeId]

        override fun findHeadquarters(): OrgNode? =
            nodes.values.firstOrNull { it.type == OrgNodeType.HQ }

        override fun insertIfAbsent(node: OrgNode): Boolean {
            if (nodes.containsKey(node.nodeId)) return false
            nodes[node.nodeId] = node
            inserted += node.nodeId
            return true
        }

        override fun update(node: OrgNode): Boolean {
            if (!nodes.containsKey(node.nodeId)) return false
            updated += node.nodeId
            return true
        }
    }

    /** 固定序号发放（总部已占 00001，校区从 00002 起）。 */
    private class FixedSequences : OrgNumberSequencePort {
        private var unit = 1
        private var sub = 0
        override fun nextUnitSequence(tenantId: Long): Int = ++unit
        override fun nextSubSequence(tenantId: Long, unitId: Long): Int = ++sub
    }
}

/** 发件箱替身：只把事件收在内存里（单测断言"发了什么"，不落库）。 */
private class RecordingOutbox : OutboxRecorder {
    val events = mutableListOf<DomainEvent>()
    override fun record(events: List<DomainEvent>) {
        this.events += events
    }
}
