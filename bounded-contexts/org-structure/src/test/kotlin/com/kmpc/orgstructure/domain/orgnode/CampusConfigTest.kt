package com.kmpc.orgstructure.domain.orgnode

import com.kmpc.contracts.response.ErrorCode
import com.kmpc.contracts.vo.OrgNodeType
import com.kmpc.orgstructure.domain.event.CampusConfigRevisedEvt
import com.kmpc.platform.domain.InvariantViolationException
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * `CampusConfigRegistry` 与 `OrgNode.reviseConfig` 的纯 Kotlin 单测（不启动 Spring、不连库）。
 *
 * 这层覆盖的是"注册表是唯一校验入口"这条承诺：
 * 1. **保留键 `stage` 不能走通用配置**（否则会绕过 T13 的"有班级即冻结"守卫）；
 * 2. **未登记的键被拒**（新增配置项必须先改注册表，不能靠客户端自造键落库）；
 * 3. **类型 / 范围 / 候选**校验生效（INT 的 min/max、TEXT 的 maxLength、SELECT 的候选）；
 * 4. **偏量语义**：出现即设置、`null` 即清空、未出现的键不动；空变更不记事件。
 *
 * 真库上的 JSON 落库/回读、以及 T14/T15/T16 的 HTTP 形状由 `OrgStructureApiTest` 覆盖
 * （这一层刻意不碰数据库，保证校验规则能被穷举且秒级反馈）。
 */
class CampusConfigTest {

    private val tenantId = 9000501L
    private val campusId = OrgNodeNumbering.unitId(tenantId, 2)
    private val at: Instant = Instant.parse("2026-03-01T08:00:00Z")

    // ── 注册表 ────────────────────────────────────────────────────────────────

    @Test
    fun `stage 是唯一必填且被标记为保留键`() {
        val stage = CampusConfigRegistry.require(CampusConfigRegistry.STAGE_KEY)
        assertTrue(stage.required, "stage 是校区唯一必填的配置项")
        assertTrue(stage.reserved, "stage 必须走 T13，通用配置接口不得改它")
        assertEquals(CampusConfigType.SELECT, stage.type)
        assertEquals(
            com.kmpc.contracts.vo.SchoolStage.entries.map { it.name },
            stage.options.map { it.value },
            "候选值必须与领域枚举同源，不能各写一份",
        )

        val requiredKeys = CampusConfigRegistry.KEYS.filter { it.required }
        assertEquals(listOf(CampusConfigRegistry.STAGE_KEY), requiredKeys.map { it.key })
    }

    @Test
    fun `未登记的键被拒并带字段级明细`() {
        val ex = assertFailsWith<UnknownCampusConfigKeyException> {
            CampusConfigRegistry.parseRaw("notRegistered", "x")
        }
        assertEquals(ErrorCode.PARAM_INVALID, ex.errorCode)
        assertEquals(mapOf("fieldErrors" to mapOf("notRegistered" to "未登记的校区配置键")), ex.data)
    }

    @Test
    fun `保留键 stage 不能经通用配置写入`() {
        val ex = assertFailsWith<ReservedCampusConfigKeyException> {
            CampusConfigRegistry.parseRaw(CampusConfigRegistry.STAGE_KEY, "PRIMARY")
        }
        assertEquals(ErrorCode.PARAM_INVALID, ex.errorCode)
        assertEquals(mapOf("fieldErrors" to mapOf("stage" to "保留键必须走专用接口修改")), ex.data)
    }

    @Test
    fun `TEXT 接受字符串并按最大长度拒绝超长`() {
        assertEquals(CampusConfigValue.Text("城北"), CampusConfigRegistry.parseRaw("contactName", "城北"))

        val tooLong = "联".repeat(65)
        val ex = assertFailsWith<InvalidCampusConfigValueException> {
            CampusConfigRegistry.parseRaw("contactName", tooLong)
        }
        assertEquals(ErrorCode.PARAM_INVALID, ex.errorCode)
    }

    @Test
    fun `INT 只接受可精确表示的整数并守住范围`() {
        assertEquals(CampusConfigValue.IntValue(120), CampusConfigRegistry.parseRaw("capacity", 120))
        // JSON 里的 3.0 是可精确表示的整数
        assertEquals(CampusConfigValue.IntValue(3), CampusConfigRegistry.parseRaw("capacity", 3.0))

        // 3.5 不得被静默截断
        assertFailsWith<InvalidCampusConfigValueException> {
            CampusConfigRegistry.parseRaw("capacity", 3.5)
        }
        // 越界
        assertFailsWith<InvalidCampusConfigValueException> {
            CampusConfigRegistry.parseRaw("capacity", -1)
        }
        assertFailsWith<InvalidCampusConfigValueException> {
            CampusConfigRegistry.parseRaw("capacity", 100_001)
        }
        // 类型不匹配（字符串不是数字）
        assertFailsWith<InvalidCampusConfigValueException> {
            CampusConfigRegistry.parseRaw("capacity", "120")
        }
    }

    @Test
    fun `非必填键的 null 语义是清空`() {
        assertNull(CampusConfigRegistry.parseRaw("capacity", null), "非必填键传 null = 清空，返回 null")
    }

    @Test
    fun `家长端三大模块开关为 BOOL 非必填键并拒绝非布尔值`() {
        val parentKeys = listOf(
            CampusConfigRegistry.PARENT_STUDENT_PROFILE_ENABLED_KEY,
            CampusConfigRegistry.PARENT_ATTENDANCE_ENABLED_KEY,
            CampusConfigRegistry.PARENT_BILLING_ENABLED_KEY,
        )
        parentKeys.forEach { key ->
            val def = CampusConfigRegistry.require(key)
            assertEquals(CampusConfigType.BOOL, def.type)
            assertEquals(false, def.required)
            assertEquals(false, def.reserved)
            assertEquals(CampusConfigValue.BooleanValue(true), CampusConfigRegistry.parseRaw(key, true))
            assertEquals(CampusConfigValue.BooleanValue(false), CampusConfigRegistry.parseRaw(key, false))
            assertNull(CampusConfigRegistry.parseRaw(key, null))
            assertFailsWith<InvalidCampusConfigValueException> {
                CampusConfigRegistry.parseRaw(key, "true")
            }
        }
    }

    // ── 聚合：reviseConfig ────────────────────────────────────────────────────

    @Test
    fun `reviseConfig 记录变化量并只改出现的键`() {
        val campus = campus()

        campus.reviseConfig(
            values = mapOf("capacity" to CampusConfigValue.IntValue(120)),
            reason = "扩容",
            tenantId = tenantId,
            revisedAt = at,
        )
        val event = assertIs<CampusConfigRevisedEvt>(campus.pullPendingEvents().single())
        assertEquals(mapOf("capacity" to CampusConfigValue.IntValue(120)), event.changed)
        assertEquals("扩容", event.reason)
        assertEquals(CampusConfigValue.IntValue(120), campus.config["capacity"])

        // 只提 contactName：capacity 不受影响（偏量语义）
        campus.reviseConfig(
            values = mapOf("contactName" to CampusConfigValue.Text("王老师")),
            reason = null,
            tenantId = tenantId,
            revisedAt = at,
        )
        campus.pullPendingEvents()
        assertEquals(CampusConfigValue.IntValue(120), campus.config["capacity"], "未出现的键必须保持原值")
        assertEquals(CampusConfigValue.Text("王老师"), campus.config["contactName"])
    }

    @Test
    fun `reviseConfig 传 null 清空可选键并记事件`() {
        val campus = campus()
        campus.reviseConfig(
            values = mapOf("capacity" to CampusConfigValue.IntValue(120)),
            reason = null,
            tenantId = tenantId,
            revisedAt = at,
        )
        campus.pullPendingEvents()

        campus.reviseConfig(
            values = mapOf("capacity" to null),
            reason = null,
            tenantId = tenantId,
            revisedAt = at,
        )
        val event = assertIs<CampusConfigRevisedEvt>(campus.pullPendingEvents().single())
        assertEquals(mapOf<String, CampusConfigValue?>("capacity" to null), event.changed)
        assertNull(campus.config["capacity"])
    }

    @Test
    fun `reviseConfig 无实际变化时不记事件`() {
        val campus = campus()
        campus.reviseConfig(
            values = mapOf("capacity" to CampusConfigValue.IntValue(120)),
            reason = null,
            tenantId = tenantId,
            revisedAt = at,
        )
        campus.pullPendingEvents()

        // 提交同一个值：合法但没有变化
        campus.reviseConfig(
            values = mapOf("capacity" to CampusConfigValue.IntValue(120)),
            reason = null,
            tenantId = tenantId,
            revisedAt = at,
        )
        assertTrue(campus.pendingEvents.isEmpty(), "空变更不该产生 CampusConfigRevisedEvt")
    }

    @Test
    fun `reviseConfig 在任何状态修改之前完成全部校验`() {
        val campus = campus()
        val ex = assertFailsWith<UnknownCampusConfigKeyException> {
            campus.reviseConfig(
                values = mapOf(
                    "capacity" to CampusConfigValue.IntValue(120),
                    "ghost" to CampusConfigValue.Text("x"),
                ),
                reason = null,
                tenantId = tenantId,
                revisedAt = at,
            )
        }
        assertEquals(ErrorCode.PARAM_INVALID, ex.errorCode)
        assertTrue(campus.config.isEmpty(), "校验失败时不得留下部分写入")
        assertTrue(campus.pendingEvents.isEmpty())
    }

    @Test
    fun `非校区节点不承载扩展配置`() {
        val department = OrgNode.create(
            nodeId = OrgNodeNumbering.subUnitId(OrgNodeNumbering.headquartersId(tenantId), 1),
            type = OrgNodeType.DEPARTMENT,
            parentId = OrgNodeNumbering.headquartersId(tenantId),
            parentType = OrgNodeType.HQ,
            name = "教务处",
            address = null,
            tenantId = tenantId,
            createdAt = at,
        )
        department.pullPendingEvents()

        assertFailsWith<InvariantViolationException> {
            department.reviseConfig(
                values = mapOf("capacity" to CampusConfigValue.IntValue(1)),
                reason = null,
                tenantId = tenantId,
                revisedAt = at,
            )
        }
    }

    /** 建一个干净的校区（清空建校区时入队的 `CampusOpenedEvt`）。 */
    private fun campus(): OrgNode =
        OrgNode.create(
            nodeId = campusId,
            type = OrgNodeType.CAMPUS,
            parentId = null,
            parentType = null,
            name = "城北校区",
            address = null,
            tenantId = tenantId,
            createdAt = at,
            stage = "PRIMARY",
        ).also { it.pullPendingEvents() }
}
