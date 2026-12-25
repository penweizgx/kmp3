package com.kmpc.orgstructure.domain.orgnode

import com.kmpc.contracts.response.ErrorCode
import com.kmpc.contracts.vo.OrgNodeType
import com.kmpc.contracts.vo.SchoolStage
import com.kmpc.orgstructure.domain.event.CampusOpenedEvt
import com.kmpc.orgstructure.domain.event.CampusStageRevisedEvt
import com.kmpc.orgstructure.domain.event.DepartmentCreatedEvt
import com.kmpc.orgstructure.domain.event.OrgNodeRenamedEvt
import com.kmpc.orgstructure.domain.orgnode.InvalidCampusStageException
import com.kmpc.platform.domain.InvariantViolationException
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * `OrgNode` 聚合的不变量单测（**纯 Kotlin，不启动 Spring**，AGENTS 对领域层的硬要求）。
 *
 * 覆盖的是"代码必须挡住的五件事"，而不是方法能被调用：
 * 1. **层级合法性**：总部与校区都是顶层（无父节点），部门只能挂总部或校区；
 * 2. **编号合法性**：总部 id 恒为 `租户 id+00001`、校区 id 是 `租户 id+单位序号(≥2)`、
 *    部门 id 是 `父单位 id+下级序号`；
 * 3. **父节点必须存在**：聚合收到 null `parentType` 时必须拒绝（调用方没加载到父节点）；
 * 4. **改名不改层级**：改名前后 `type`/`parentId` 不变，且事件里带的层级信息不变；
 * 5. **事件只在真的有变化时产生**（空变更不产生 E3，避免下游重算 fullPath 子链）。
 */
class OrgNodeTest {

    private val tenantId = 9000501L

    /** 总部 id（由编号规则推导，不写字面量：规则变了这里跟着变）。 */
    private val hqId = OrgNodeNumbering.headquartersId(tenantId)

    /** 校区 id：租户 id + 单位序号 00002。 */
    private val campusId = OrgNodeNumbering.unitId(tenantId, 2)

    private val at: Instant = Instant.parse("2026-03-01T08:00:00Z")

    @Test
    fun `建校区是顶层单位并入队 E1`() {
        val campus = OrgNode.create(
            nodeId = campusId,
            type = OrgNodeType.CAMPUS,
            parentId = null,
            parentType = null,
            name = "城北校区",
            address = """{"city":"杭州"}""",
            tenantId = tenantId,
            createdAt = at,
            stage = "KINDERGARTEN",
        )

        assertEquals(campusId, campus.nodeId)
        assertEquals(OrgNodeType.CAMPUS, campus.type)
        assertEquals(null, campus.parentId, "校区与总部同级：它是顶层单位，没有父节点")
        assertTrue(campus.isTopLevelUnit)

        val event = assertIs<CampusOpenedEvt>(campus.pullPendingEvents().single())
        assertEquals(campusId, event.nodeId)
        assertEquals(tenantId, event.tenantId)
        assertEquals("城北校区", event.name)
        assertEquals(at, event.openedAt)
        assertEquals(SchoolStage.KINDERGARTEN, event.stage, "E1 必须带上建校区时的学段（V4.4 §8.1-OC3）")
        assertEquals(SchoolStage.KINDERGARTEN, campus.stage)
    }

    @Test
    fun `建总部不发事件（蓝图：总部无业务命令面，直接落投影）`() {
        val hq = OrgNode.create(
            nodeId = hqId,
            type = OrgNodeType.HQ,
            parentId = null,
            parentType = null,
            name = "示范学校",
            address = null,
            tenantId = tenantId,
            createdAt = at,
        )

        assertEquals(OrgNodeType.HQ, hq.type)
        assertEquals(null, hq.parentId)
        assertTrue(hq.isTopLevelUnit)
        assertTrue(hq.pendingEvents.isEmpty(), "总部无业务命令面：不应产生任何事件")
    }

    @Test
    fun `建部门可以挂总部也可以挂校区并入队 E2`() {
        val underHq = OrgNode.create(
            nodeId = OrgNodeNumbering.subUnitId(hqId, 1),
            type = OrgNodeType.DEPARTMENT,
            parentId = hqId,
            parentType = OrgNodeType.HQ,
            name = "行政部",
            address = null,
            tenantId = tenantId,
            createdAt = at,
        )
        val underCampus = OrgNode.create(
            nodeId = OrgNodeNumbering.subUnitId(campusId, 1),
            type = OrgNodeType.DEPARTMENT,
            parentId = campusId,
            parentType = OrgNodeType.CAMPUS,
            name = "教务部",
            address = null,
            tenantId = tenantId,
            createdAt = at,
        )

        assertIs<DepartmentCreatedEvt>(underHq.pullPendingEvents().single())
        assertIs<DepartmentCreatedEvt>(underCampus.pullPendingEvents().single())
    }

    @Test
    fun `部门与班级共用同一单位的下级序号空间——同一序号在不同单位下不冲突`() {
        // 这条断言钉住的是"序号作用域是单位"：A 校区的 00001 与 B 校区的 00001 是两个不同的 id。
        // 若序号作用域写成租户，第二个校区的第一个部门会拿到重复 id（跨表引用会串数据）。
        val otherCampus = OrgNodeNumbering.unitId(tenantId, 3)
        val first = OrgNodeNumbering.subUnitId(campusId, 1)
        val second = OrgNodeNumbering.subUnitId(otherCampus, 1)

        assertTrue(first != second, "不同单位下的同序号必须得到不同 id：$first / $second")
        // 原断言是「id 是 17 位」（`SUB_UNIT_ID_LENGTH`）：id 变 `bigint` 后位数不再是可断言的性质，
        // 改成断言**等价的新性质**——它是下级 id 形状，且反解出来的所属单位正是本校区。
        assertTrue(OrgNodeNumbering.isSubUnitId(first), "部门 id 必须是下级 id 形状：$first")
        assertEquals(campusId, OrgNodeNumbering.unitIdOf(first), "反解出来的所属单位必须是本校区")
    }

    @Test
    fun `部门不能挂在部门下（本阶段只允许一层部门）`() {
        val parentDept = OrgNodeNumbering.subUnitId(campusId, 1)
        val failure = assertFailsWith<InvariantViolationException> {
            OrgNode.create(
                // id 故意给一个**形状不合法**的值（1 既不是单位 id 也不是下级 id）：
                // **层级守卫先于编号守卫**执行（见 create 的调用顺序），
                // 这里断言的是"部门不能挂部门"，不该被编号规则抢先报错
                nodeId = 1L,
                type = OrgNodeType.DEPARTMENT,
                parentId = parentDept,
                parentType = OrgNodeType.DEPARTMENT,
                name = "子部门",
                address = null,
                tenantId = tenantId,
                createdAt = at,
            )
        }
        assertTrue(
            failure.message!!.contains("只能挂在总部（HQ）或校区（CAMPUS）下"),
            "报错必须点明层级规则：${failure.message}",
        )
    }

    @Test
    fun `校区与总部都不能有父节点`() {
        // 校区挂在校区/部门下 —— 两种都拒（2026-09 口径：校区是顶层单位）
        assertFailsWith<InvariantViolationException> {
            OrgNode.create(
                nodeId = OrgNodeNumbering.unitId(tenantId, 4),
                type = OrgNodeType.CAMPUS,
                parentId = campusId,
                parentType = OrgNodeType.CAMPUS,
                name = "分校",
                address = null,
                tenantId = tenantId,
                createdAt = at,
            )
        }
        assertFailsWith<InvariantViolationException> {
            OrgNode.create(
                nodeId = hqId,
                type = OrgNodeType.HQ,
                parentId = campusId,
                parentType = OrgNodeType.CAMPUS,
                name = "总部",
                address = null,
                tenantId = tenantId,
                createdAt = at,
            )
        }
    }

    @Test
    fun `建部门必须有上级单位（父存在性由应用层保证，缺失即拒绝）`() {
        // parentId=null + TYPE=DEPARTMENT：父节点没找到时调用方拿不到 parentType，
        // 聚合必须拒绝，而不是"当作顶层单位挂上去"——那会把一次笔误变成一棵挂错的树。
        assertFailsWith<InvariantViolationException> {
            OrgNode.create(
                nodeId = OrgNodeNumbering.subUnitId(campusId, 1),
                type = OrgNodeType.DEPARTMENT,
                parentId = null,
                parentType = null,
                name = "孤儿部门",
                address = null,
                tenantId = tenantId,
                createdAt = at,
            )
        }
    }

    @Test
    fun `编号不合法时必须拒绝建节点`() {
        // 总部 id 不是 租户id+00001
        assertFailsWith<InvariantViolationException> {
            OrgNode.create(
                nodeId = OrgNodeNumbering.unitId(tenantId, 2),
                type = OrgNodeType.HQ,
                parentId = null,
                parentType = null,
                name = "总部",
                address = null,
                tenantId = tenantId,
                createdAt = at,
            )
        }

        // 校区占用了总部的单位序号 00001
        assertFailsWith<InvariantViolationException> {
            OrgNode.create(
                nodeId = hqId,
                type = OrgNodeType.CAMPUS,
                parentId = null,
                parentType = null,
                name = "校区",
                address = null,
                tenantId = tenantId,
                createdAt = at,
            )
        }

        // 校区 id 属于别的租户
        assertFailsWith<InvariantViolationException> {
            OrgNode.create(
                nodeId = OrgNodeNumbering.unitId(9000502L, 2),
                type = OrgNodeType.CAMPUS,
                parentId = null,
                parentType = null,
                name = "别家的校区",
                address = null,
                tenantId = tenantId,
                createdAt = at,
            )
        }

        // 部门 id 的前缀不是它的父单位
        assertFailsWith<InvariantViolationException> {
            OrgNode.create(
                nodeId = OrgNodeNumbering.subUnitId(OrgNodeNumbering.unitId(tenantId, 3), 1),
                type = OrgNodeType.DEPARTMENT,
                parentId = campusId,
                parentType = OrgNodeType.CAMPUS,
                name = "挂错的部门",
                address = null,
                tenantId = tenantId,
                createdAt = at,
            )
        }
    }

    @Test
    fun `改名不改层级且事件带最新名称与层级`() {
        val campus = OrgNode.create(
            nodeId = campusId,
            type = OrgNodeType.CAMPUS,
            parentId = null,
            parentType = null,
            name = "旧名",
            address = null,
            tenantId = tenantId,
            createdAt = at,
            stage = "PRIMARY",
        )
        campus.pullPendingEvents()

        campus.rename("新名", """{"city":"宁波"}""", tenantId, at.plusSeconds(60))

        assertEquals("新名", campus.name)
        assertEquals(OrgNodeType.CAMPUS, campus.type, "改名绝不允许改动层级")
        assertEquals(null, campus.parentId, "改名绝不允许改动父节点")

        val event = assertIs<OrgNodeRenamedEvt>(campus.pullPendingEvents().single())
        assertEquals("新名", event.name)
        assertEquals(OrgNodeType.CAMPUS, event.type)
        assertEquals(null, event.parentId)
        assertEquals("""{"city":"宁波"}""", event.address)
    }

    @Test
    fun `名称与地址都没变时不产生事件`() {
        val campus = OrgNode.create(
            nodeId = campusId,
            type = OrgNodeType.CAMPUS,
            parentId = null,
            parentType = null,
            name = "城北校区",
            address = """{"city":"杭州"}""",
            tenantId = tenantId,
            createdAt = at,
            stage = "PRIMARY",
        )
        campus.pullPendingEvents()

        campus.rename("城北校区", """{"city":"杭州"}""", tenantId, at.plusSeconds(60))

        assertTrue(
            campus.pendingEvents.isEmpty(),
            "空变更不记事件：E3 会触发下游 fullPath 子链重算，不该为一次空操作付那份成本",
        )
    }

    @Test
    fun `名校验不可为空`() {
        assertFailsWith<InvariantViolationException> {
            OrgNode.create(
                nodeId = campusId,
                type = OrgNodeType.CAMPUS,
                parentId = null,
                parentType = null,
                name = "   ",
                address = null,
                tenantId = tenantId,
                createdAt = at,
            )
        }
    }

    @Test
    fun `restore 不弹守卫（历史数据必须能读出来）`() {
        // 故意构造一条"按今天的规则不合法"的历史行（旧雪花 id + 部门挂在部门下）：
        // 读路径若也弹守卫，这条数据就永远改不回来（连读取都失败）。
        // 旧雪花 id 在 `bigint` 口径下仍是合法的 Long，只是形状不是"单位 id + 5 位下级序号"，
        // 因此这里保留雪花量级的字面量，正是"历史行"的样子。
        val historical = OrgNode.restore(
            nodeId = 7_000_000_000_001L,
            type = OrgNodeType.DEPARTMENT,
            parentId = 7_000_000_000_002L,
            name = "历史部门",
            address = null,
        )
        assertEquals(7_000_000_000_002L, historical.parentId)
        assertTrue(historical.pendingEvents.isEmpty())
    }

    // ── 校区学段（V4.4 §4.1 / T12 / T13）─────────────────────────────────────
    //
    // 这一组测的是"学段只属于校区"这条不变量的**三个方向**：
    // ① 建校区缺/带非法学段要拒绝（专属码 20010）；② 总部与部门的学段恒为空（不接受、也不产生）；
    // ③ 改学段只在校区上，且事件必须带前后值（含空变更不记事件）。

    @Test
    fun `建校区没给学段被拒（20010）：null、空串、空白`() {
        // "没有可用学段"的输入必须走**专属码** `CAMPUS_STAGE_REQUIRED`(20010)：前端据此把错误
        // 定位到表单的"学段"项，而泛化的 90008 只能弹一句"业务规则不满足"。
        listOf(null, "", "   ").forEach { submitted ->
            val failure = assertFailsWith<CampusStageRequiredException>("学段「$submitted」不该被接受") {
                OrgNode.create(
                    nodeId = campusId,
                    type = OrgNodeType.CAMPUS,
                    parentId = null,
                    parentType = null,
                    name = "城北校区",
                    address = null,
                    tenantId = tenantId,
                    createdAt = at,
                    stage = submitted,
                )
            }
            assertEquals(ErrorCode.CAMPUS_STAGE_REQUIRED, failure.errorCode)
            assertEquals(20010, failure.errorCode.code)
        }
    }

    @Test
    fun `建校区给了非法学段被拒（90001 并带字段级明细）：未知取值、中文`() {
        // 与"没给"分开（契约：`docs/API.md` 端点表 7a 行 + §3.3）：**取值非法属于参数校验家族**，
        // 走泛化的 90001 并带 `data.fieldErrors.stage`，形状与 `platform-web` 的字段级校验一致。
        listOf("UNIVERSITY", "高中").forEach { submitted ->
            val failure = assertFailsWith<InvalidCampusStageException>("学段「$submitted」不该被接受") {
                OrgNode.create(
                    nodeId = campusId,
                    type = OrgNodeType.CAMPUS,
                    parentId = null,
                    parentType = null,
                    name = "城北校区",
                    address = null,
                    tenantId = tenantId,
                    createdAt = at,
                    stage = submitted,
                )
            }
            assertEquals(ErrorCode.PARAM_INVALID, failure.errorCode)
            assertEquals(90001, failure.errorCode.code)
            val fieldErrors = (failure.data as Map<*, *>)["fieldErrors"] as Map<*, *>
            assertTrue(fieldErrors.containsKey("stage"), "必须给出字段级明细：${failure.data}")
        }
    }

    @Test
    fun `建校区带合法学段：宽容解析大小写与空白并入队 E1`() {
        val campus = OrgNode.create(
            nodeId = campusId,
            type = OrgNodeType.CAMPUS,
            parentId = null,
            parentType = null,
            name = "城北初中校区",
            address = null,
            tenantId = tenantId,
            createdAt = at,
            // 入参来自 HTTP：大小写与首尾空白不该让用户重填（`SchoolStage.of` 的宽容口径）
            stage = " junior ",
        )

        assertEquals(SchoolStage.JUNIOR, campus.stage, "解析结果必须落成枚举，不能存原始字符串")
        assertEquals(SchoolStage.JUNIOR, assertIs<CampusOpenedEvt>(campus.pullPendingEvents().single()).stage)
    }

    @Test
    fun `总部与部门的学段恒为空，带学段提交即拒绝`() {
        // 正向：不带学段建出来的总部/部门，`stage` 就是 null（不是空串、不是默认学段）
        val hq = OrgNode.create(
            nodeId = hqId,
            type = OrgNodeType.HQ,
            parentId = null,
            parentType = null,
            name = "示范学校",
            address = null,
            tenantId = tenantId,
            createdAt = at,
        )
        val department = OrgNode.create(
            nodeId = OrgNodeNumbering.subUnitId(campusId, 1),
            type = OrgNodeType.DEPARTMENT,
            parentId = campusId,
            parentType = OrgNodeType.CAMPUS,
            name = "教务部",
            address = null,
            tenantId = tenantId,
            createdAt = at,
        )
        assertNull(hq.stage, "学段只属于校区")
        assertNull(department.stage, "学段只属于校区")

        // 反向：带学段提交必须**显式拒绝**，不能静默丢弃——
        // 静默丢弃会把"调用方以为学段是通用属性"这个误解一直留着，
        // 而一旦部门行里真的存了学段，读侧就会给部门下的班级算出一个错的年级域。
        assertFailsWith<InvariantViolationException> {
            OrgNode.create(
                nodeId = OrgNodeNumbering.subUnitId(campusId, 2),
                type = OrgNodeType.DEPARTMENT,
                parentId = campusId,
                parentType = OrgNodeType.CAMPUS,
                name = "带学段的部门",
                address = null,
                tenantId = tenantId,
                createdAt = at,
                stage = "PRIMARY",
            )
        }
        assertFailsWith<InvariantViolationException> {
            OrgNode.create(
                nodeId = hqId,
                type = OrgNodeType.HQ,
                parentId = null,
                parentType = null,
                name = "带学段的总部",
                address = null,
                tenantId = tenantId,
                createdAt = at,
                stage = "PRIMARY",
            )
        }
    }

    @Test
    fun `改学段入队 CampusStageRevisedEvt 并带前后值`() {
        val campus = OrgNode.create(
            nodeId = campusId,
            type = OrgNodeType.CAMPUS,
            parentId = null,
            parentType = null,
            name = "城北校区",
            address = null,
            tenantId = tenantId,
            createdAt = at,
            stage = "JUNIOR",
        )
        campus.pullPendingEvents()

        campus.reviseStage(SchoolStage.SENIOR, "学段建错", tenantId, at.plusSeconds(60))

        assertEquals(SchoolStage.SENIOR, campus.stage)
        val event = assertIs<CampusStageRevisedEvt>(campus.pullPendingEvents().single())
        assertEquals(SchoolStage.JUNIOR, event.previousStage, "事件必须能回答「从什么改成了什么」")
        assertEquals(SchoolStage.SENIOR, event.newStage)
        assertEquals("学段建错", event.reason)
        assertEquals(at.plusSeconds(60), event.revisedAt)
    }

    @Test
    fun `改学段为同一值时状态不变且不记事件`() {
        val campus = OrgNode.create(
            nodeId = campusId,
            type = OrgNodeType.CAMPUS,
            parentId = null,
            parentType = null,
            name = "城北校区",
            address = null,
            tenantId = tenantId,
            createdAt = at,
            stage = "JUNIOR",
        )
        campus.pullPendingEvents()

        campus.reviseStage(SchoolStage.JUNIOR, null, tenantId, at.plusSeconds(60))

        assertEquals(SchoolStage.JUNIOR, campus.stage)
        assertTrue(campus.pendingEvents.isEmpty(), "空变更不记事件（与 rename 同口径）")
    }

    @Test
    fun `总部与部门不得改学段（聚合层守卫）`() {
        val hq = OrgNode.create(
            nodeId = hqId,
            type = OrgNodeType.HQ,
            parentId = null,
            parentType = null,
            name = "示范学校",
            address = null,
            tenantId = tenantId,
            createdAt = at,
        )
        val failure = assertFailsWith<InvariantViolationException> {
            hq.reviseStage(SchoolStage.PRIMARY, "手滑", tenantId, at.plusSeconds(60))
        }
        assertTrue(
            failure.message!!.contains("只有校区（CAMPUS）有学段"),
            "报错必须点明「为什么总部不能有学段」：${failure.message}",
        )
        assertNull(hq.stage)
        assertTrue(hq.pendingEvents.isEmpty(), "被拒绝的变更不得留下任何事件")
    }

    @Test
    fun `restore 对学段宽容：未知值与非校区行都读成 null`() {
        // 存量校区：本列引入之前建的行没有学段 ⇒ 原样 null（不用哨兵值填充）
        val legacyCampus = OrgNode.restore(
            nodeId = campusId,
            type = OrgNodeType.CAMPUS,
            parentId = null,
            name = "老校区",
            address = null,
            stage = null,
        )
        assertNull(legacyCampus.stage)

        // 脏值（人工改库写进未知字符串）：读路径**不抛异常**——
        // 抛了会让整个校区下拉一起炸；正确处置是让 T13 去把它改对。
        val dirty = OrgNode.restore(
            nodeId = OrgNodeNumbering.unitId(tenantId, 3),
            type = OrgNodeType.CAMPUS,
            parentId = null,
            name = "脏学段校区",
            address = null,
            stage = "UNKNOWN_STAGE",
        )
        assertNull(dirty.stage)

        // 合法值照常读出来（读路径不做校验，但也不该把合法值读丢）
        val normal = OrgNode.restore(
            nodeId = OrgNodeNumbering.unitId(tenantId, 4),
            type = OrgNodeType.CAMPUS,
            parentId = null,
            name = "正常校区",
            address = null,
            stage = "SENIOR",
        )
        assertEquals(SchoolStage.SENIOR, normal.stage)
    }
}
