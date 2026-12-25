package com.kmpc.staffing.application.query

import com.kmpc.contracts.port.ClazzQueryPort
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.contracts.vo.ClazzBrief
import com.kmpc.contracts.vo.ClazzStatus
import com.kmpc.contracts.vo.ClazzTermDerivation
import com.kmpc.contracts.vo.ClazzTermSpan
import com.kmpc.contracts.vo.ClazzTermRef
import com.kmpc.contracts.vo.ClazzType
import com.kmpc.contracts.vo.TeachingType
import com.kmpc.staffing.application.TeachingClazzInvalidException
import com.kmpc.staffing.domain.employee.Employee
import com.kmpc.staffing.domain.employee.EmployeeListFilter
import com.kmpc.staffing.domain.employee.EmployeeSortKey
import com.kmpc.staffing.domain.port.EmployeeRepository
import com.kmpc.staffing.domain.port.OpenTeachingRow
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/*
 * ── 班级任教名单（UC-Q5 / F4-A）的装配与排序：纯逻辑护栏 ─────────────────────────
 *
 * ## 这个类要证明什么（三件事，都不需要数据库）
 *
 * 1. **顺序**：`HEAD_TEACHER` → `TEACHER` → `LIFE_TEACHER`，组内 `employeeId` **数值**升序，
 *    且**与 SQL 返回的行序无关**（把同一批行打乱，结果必须逐字相同）。
 * 2. **字段装配**：`typeName`/`derivedRoleCode` 取自 `TeachingType`（唯一映射处），
 *    出参**只有契约里的那 6 个字段**——多一个恒定字段（`endDate`/`isOpen`）或多一份别处已有的名字
 *    （班级名/校区名）都会被前端当成"这里可能不一样"，因此用反射把字段集合钉死。
 * 3. **`clazzId` 不存在 ⇒ `400 + 90001` + `fieldErrors.clazzId`**，且**班级存在但无开放段 ⇒ 空清单**。
 *
 * ## 为什么这几条是纯单元测试
 *
 * 排序与字段装配是**纯函数**（`ClazzTeachingQueryService.assemble`）——真库用例能证明
 * "数据取对了"，但证明不了"任何输入行序下顺序都正确"（真库的行序恰好是 `order by e.id` 排好的，
 * 于是"应用层根本没在排、全靠 SQL"这种回归会**照样通过**）。这里用打乱的行序把它钉住。
 *
 * 真库那两半在别处：
 * - 取数正确性（只取本班、只取开放段）→ `ClazzTeachingQueryIT`；
 * - 语句条数与**行数**（元组投影不碰三个 `EAGER` 集合表）→ `ClazzTeachingQueryCountIT`（`SqlRowRecorder`）
 *   与组合根 `ClazzTeachingE2EIT`。
 */
class ClazzTeachingQueryServiceTest {

    private val clazzId = 100L

    private val otherClazzId = 200L

    private val fromDate: LocalDate = LocalDate.of(2026, 9, 1)

    // ── ① 顺序 ─────────────────────────────────────────────────────────────

    /**
     * **类型序 + 组内 id 数值序**，且与入参行序无关。
     *
     * 行**刻意打乱**（生活老师在前、普通老师夹在班主任之间、id 乱序），
     * 并刻意用 `9` 与 `10` 这一对 id：字符串序会把 `"10"` 排到 `"9"` 前面，
     * 数值序则相反——这正是"前端拿到的 id 是字符串、但顺序必须由后端按数值定"那条口径的护栏。
     */
    @Test
    fun `顺序固定为 班主任 普通老师 生活老师，组内按 employeeId 数值升序`() {
        val harness = Harness()
        harness.clazzExists(clazzId)
        harness.rows(
            row(9, "生活老师甲", TeachingType.LIFE_TEACHER),
            row(10, "普通老师乙", TeachingType.TEACHER),
            row(30, "班主任丙", TeachingType.HEAD_TEACHER),
            row(2, "普通老师甲", TeachingType.TEACHER),
            row(3, "生活老师乙", TeachingType.LIFE_TEACHER),
            row(7, "班主任甲", TeachingType.HEAD_TEACHER),
        )

        val ordered = harness.service.teachingsOf(clazzId)

        assertEquals(
            listOf(
                "班主任甲(7)",
                "班主任丙(30)",
                "普通老师甲(2)",
                "普通老师乙(10)",
                "生活老师乙(3)",
                "生活老师甲(9)",
            ),
            ordered.map { "${it.employeeName}(${it.employeeId})" },
            "顺序必须是：类型序 班主任→普通老师→生活老师，组内 employeeId 数值升序",
        )
    }

    /**
     * 同一批行**换一个入参顺序**，结果必须逐字相同——证明"顺序由应用层算，不靠 SQL 的行序"。
     *
     * 这条防的是：实现里悄悄去掉 `sortedWith` 而只依赖 `order by e.id`（真库用例照样全绿，
     * 因为那句 SQL 恰好把行排好了；一旦将来 JPQL 的 order by 被改动或换成 `in` 批量形态，
     * 响应顺序就会无声变化）。
     */
    @Test
    fun `同一批行打乱后结果逐字相同：顺序不依赖 SQL 的行序`() {
        val rows = listOf(
            row(11, "张三", TeachingType.TEACHER),
            row(4, "李四", TeachingType.HEAD_TEACHER),
            row(8, "王五", TeachingType.LIFE_TEACHER),
            row(5, "赵六", TeachingType.HEAD_TEACHER),
        )

        val first = ClazzTeachingQueryService.assemble(rows)
        val second = ClazzTeachingQueryService.assemble(rows.reversed())
        val third = ClazzTeachingQueryService.assemble(rows.shuffled(java.util.Random(20261005)))

        assertEquals(first, second, "行序取反后结果变了：顺序里混进了 SQL 行序")
        assertEquals(first, third, "行序打乱后结果变了：顺序里混进了 SQL 行序")
        assertEquals(listOf(4L, 5L, 11L, 8L), first.map { it.employeeId }, "前置自检：预期的顺序")
    }

    /** 三类齐全时 `typeRank` 是 `0 < 1 < 2`（顺序口径的唯一事实源）。 */
    @Test
    fun `typeRank 是 班主任 0 普通老师 1 生活老师 2`() {
        assertTrue(ClazzTeachingQueryService.typeRank(TeachingType.HEAD_TEACHER) <
            ClazzTeachingQueryService.typeRank(TeachingType.TEACHER))
        assertTrue(ClazzTeachingQueryService.typeRank(TeachingType.TEACHER) <
            ClazzTeachingQueryService.typeRank(TeachingType.LIFE_TEACHER))
        assertEquals(0, ClazzTeachingQueryService.typeRank(TeachingType.HEAD_TEACHER))
        assertEquals(1, ClazzTeachingQueryService.typeRank(TeachingType.TEACHER))
        assertEquals(2, ClazzTeachingQueryService.typeRank(TeachingType.LIFE_TEACHER))
    }

    // ── ② 字段装配 ──────────────────────────────────────────────────────────

    /**
     * `type` / `typeName` / `derivedRoleCode` 全部来自 [TeachingType]（枚举上的唯一定义点）。
     *
     * 若哪天有人在应用层手抄一份"中文名/code 对照表"，它与枚举漂移时**不会有任何报错**，
     * 只会让前端显示错的名字、让权限派生对不上——这条用例把三者的对应关系钉在枚举上。
     */
    @Test
    fun `字段装配：typeName 与 derivedRoleCode 取自 TeachingType 的唯一映射`() {
        val harness = Harness()
        harness.clazzExists(clazzId)
        harness.rows(
            row(1, "班主任", TeachingType.HEAD_TEACHER, LocalDate.of(2026, 8, 20)),
            row(2, "普通老师", TeachingType.TEACHER, LocalDate.of(2026, 9, 1)),
            row(3, "生活老师", TeachingType.LIFE_TEACHER, LocalDate.of(2026, 10, 1)),
        )

        val views = harness.service.teachingsOf(clazzId)

        assertEquals(
            listOf(TeachingType.HEAD_TEACHER.displayName, TeachingType.TEACHER.displayName, TeachingType.LIFE_TEACHER.displayName),
            views.map { it.typeName },
        )
        assertEquals(
            listOf(TeachingType.HEAD_TEACHER.roleCode, TeachingType.TEACHER.roleCode, TeachingType.LIFE_TEACHER.roleCode),
            views.map { it.derivedRoleCode },
        )
        assertEquals(
            listOf("teacher-head", "teacher", "teacher-life"),
            views.map { it.derivedRoleCode },
            "派生角色码是教师权限的来源，字面量写错等于权限与名单不同源",
        )
        assertEquals(LocalDate.of(2026, 8, 20), views.first().fromDate, "fromDate 必须原样透传（读侧不做任何日期加工）")
        assertEquals(TeachingType.HEAD_TEACHER, views.first().type, "type 是枚举本身（不是字符串）")
    }

    /**
     * 出参字段集合**逐字**等于契约（`docs/API.md` §3.9）：6 个字段，一个不多一个不少。
     *
     * 用 Java 反射而不是 `kotlin-reflect`：这条断言要能在最朴素的测试环境里跑，
     * 且它要钉的是"类的形状"，不是 Kotlin 的属性模型。
     *
     * ⚠️ 这是**反向护栏**：§4.6 列的"不返回"项里，`endDate`/`isOpen` 是**恒定值**字段
     * （本读侧只取开放段，两者恒为 `null`/`true`），下发它们会让调用方写出永远不命中的分支；
     * 而 `clazzName`/`campusName`/`phone` 是**别处已有的第二份口径**。
     */
    @Test
    fun `出参字段恰好是契约里的 6 个：不得多下发恒定字段或别处的名字`() {
        val fields = ClazzTeachingResponseFields.of()

        assertEquals(
            setOf("employeeId", "employeeName", "type", "typeName", "fromDate", "derivedRoleCode"),
            fields,
            "出参字段集合与契约不符（多一个字段就是多一份口径；§4.6 逐条列了为什么不下发它们）",
        )
    }

    // ── ③ 边界：不存在 / 无开放段 ─────────────────────────────────────────────

    /** 班级存在但没有开放任教段 ⇒ **空清单**（`200 + []`），不是异常、也不是 `null`。 */
    @Test
    fun `班级存在但没有开放段：返回空清单而不是 null`() {
        val harness = Harness()
        harness.clazzExists(clazzId)

        val views = harness.service.teachingsOf(clazzId)

        assertTrue(views.isEmpty(), "没有开放任教段时必须返回空清单")
        assertEquals(listOf(listOf(clazzId)), harness.clazzBriefsArguments, "存在性校验恰好问一次")
        assertEquals(listOf(clazzId), harness.repositoryQueriedClazzIds, "取数必须用路径上的 clazzId")
    }

    /**
     * `clazzId` 不存在 ⇒ `TeachingClazzInvalidException`（`400 + 90001` + `fieldErrors.clazzId`）。
     *
     * **必须响亮拒绝**：答 `200 + []` 时，"拼错的 id"与"这个班真的还没排老师"在下游完全同形。
     * 这条用例同时钉住：① 码是 `90001`（不新增码、不用 org 段位的 `20002`、不用写侧的 `30006`）；
     * ② `data.fieldErrors.clazzId` 存在（前端要把提示挂到"班级"这一项上）；
     * ③ **校验失败时一条取数 SQL 都不发**（先校验后取数，不是"取完再判"）。
     */
    @Test
    fun `clazzId 不存在：抛出 90001 并带字段级明细，且不发取数查询`() {
        val harness = Harness()
        // 刻意不登记这个班级

        val failure = assertFailsWith<TeachingClazzInvalidException> { harness.service.teachingsOf(clazzId) }

        assertEquals(ErrorCode.PARAM_INVALID, failure.errorCode)
        assertEquals(90001, failure.errorCode.code)
        assertEquals(400, failure.errorCode.httpStatus)
        assertEquals(clazzId, failure.clazzId, "异常要带上具体 id（排查时能直接拿去查库）")

        @Suppress("UNCHECKED_CAST")
        val fieldErrors = (failure.data as Map<String, Any?>)["fieldErrors"] as Map<String, String>
        assertTrue(fieldErrors.containsKey("clazzId"), "必须给字段级明细：data.fieldErrors.clazzId")
        assertTrue(failure.message.contains("班级"), "文案要指出问题在班级上：${failure.message}")

        assertTrue(harness.repositoryQueriedClazzIds.isEmpty(), "校验不过时不得再发取数查询")
    }

    /**
     * 校验用的是**路径上的那个 id**，且只问一次——不因为"批次里有别的班"而放宽。
     *
     * 这条同时钉住一个容易写错的实现：把 `clazzBriefs(listOf(clazzId))` 的返回值
     * **当作"班级列表"**去遍历（端口契约是"取回能查到的那些"，查不到的**静默缺席**）——
     * 那样写时 `clazzId` 不存在会静默变成空列表 ⇒ 静默的错误答案。
     */
    @Test
    fun `存在性校验：按路径上的 clazzId 问一次，查不到就拒`() {
        val harness = Harness()
        harness.clazzExists(otherClazzId)

        assertFailsWith<TeachingClazzInvalidException> { harness.service.teachingsOf(clazzId) }
        assertEquals(listOf(listOf(clazzId)), harness.clazzBriefsArguments, "校验必须按路径上的 id 调一次 clazzBriefs")
    }

    // ── 夹具 ───────────────────────────────────────────────────────────────

    private fun row(
        employeeId: Long,
        name: String,
        type: TeachingType,
        from: LocalDate = fromDate,
    ) = OpenTeachingRow(employeeId = employeeId, employeeName = name, type = type, fromDate = from)

    /**
     * 最小夹具：假仓储（记录被问的 `clazzId`）+ 假班级端口（只保存"哪些班级存在"）。
     *
     * 刻意**不**用 Mockito：本仓的单测风格是手写替身（`WorkspaceAssemblyQueryCountTest` 同理），
     * 好处是替身的每一个计数都是显式的一行，读用例的人不用去猜"这个 mock 默认返回什么"。
     */
    private class Harness {

        val rows = mutableListOf<OpenTeachingRow>()

        /** 取数查询被问过的 `clazzId`（按调用顺序）。 */
        val repositoryQueriedClazzIds = mutableListOf<Long>()

        /** `clazzBriefs` 的每次入参。 */
        val clazzBriefsArguments = mutableListOf<List<Long>>()

        private val existingClazzes = mutableSetOf<Long>()

        val service = ClazzTeachingQueryService(
            employees = object : EmployeeRepository by NotImplementedEmployeeRepository() {
                override fun findOpenTeachingRows(clazzId: Long): List<OpenTeachingRow> {
                    repositoryQueriedClazzIds += clazzId
                    return rows.toList()
                }
            },
            clazzes = object : ClazzQueryPort {
                override fun exists(clazzId: Long): Boolean = existingClazzes.contains(clazzId)

                override fun clazzName(clazzId: Long): String? = null

                override fun campusOf(clazzId: Long): Long? = null

                override fun clazzType(clazzId: Long): ClazzType? = null

                override fun existsOpen(clazzId: Long): Boolean = existingClazzes.contains(clazzId)

                override fun activeClazzIds(campusId: Long): List<Long> = emptyList()

                override fun clazzBriefs(clazzIds: Collection<Long>): List<ClazzBrief> {
                    clazzBriefsArguments += clazzIds.toList()
                    return clazzIds.distinct()
                        .filter { existingClazzes.contains(it) }
                        .map {
                            ClazzBrief(
                                clazzId = it,
                                campusId = 1L,
                                name = "测试班级",
                                displayName = "测试班级",
                                clazzType = ClazzType.NON_PROMOTION,
                                status = ClazzStatus.ACTIVE,
                                startTermId = 1L,
                            )
                        }
                }

                // 学期解析是 2026-10-10 为 enrollment 名册加的端口能力；staffing 的读侧不用它。
                // 真被调到就炸出来，别让"用错了能力"表现为一个安静的空结果。
                override fun resolveClazzTerm(clazzId: Long, termId: Long?, asOfDate: LocalDate): ClazzTermRef? =
                    throw UnsupportedOperationException("staffing 不消费学期解析（clazzId=$clazzId）")

                override fun clazzTermDerivations(
                    clazzIds: Collection<Long>,
                    termId: Long?,
                    asOfDate: LocalDate,
                ): List<ClazzTermDerivation> =
                    throw UnsupportedOperationException("staffing 不消费班级派生（clazzIds=$clazzIds）")

                override fun clazzTermSpans(
                    clazzIds: Collection<Long>,
                    from: LocalDate?,
                    to: LocalDate?,
                ): List<ClazzTermSpan> =
                    throw UnsupportedOperationException("staffing 不消费逐学期展开（clazzIds=$clazzIds）")
            },
        )

        fun clazzExists(vararg ids: Long) {
            existingClazzes += ids.toList()
        }

        fun rows(vararg rows: OpenTeachingRow) {
            this.rows += rows.toList()
        }
    }
}

/** 出参类上声明的字段名（Java 反射；见用例 KDoc 里为什么不用 `kotlin-reflect`）。 */
private object ClazzTeachingResponseFields {
    fun of(): Set<String> =
        com.kmpc.staffing.api.ClazzTeachingResponse::class.java.declaredFields
            .filterNot { java.lang.reflect.Modifier.isStatic(it.modifiers) }
            .map { it.name }
            .toSet()
}

/**
 * "未用到的方法一律炸出来"的仓储替身：真正被调到的只有 `findOpenTeachingRows`。
 *
 * 抛异常而不是返回空集/0（`docs/TESTING.md` 的 `f97b875` 教训：默认值会把
 * "实现里多调了一次别的查询"悄悄放过去）。这里没有用 Mockito：本仓单测的手写替身风格
 * （同 `WorkspaceAssemblyQueryCountTest`）让每个方法的默认行为都是显式的一行。
 */
private class NotImplementedEmployeeRepository : EmployeeRepository {
    override fun findById(employeeId: Long): Employee? = unused("findById")

    override fun findByPhone(phone: String): Employee? = unused("findByPhone")

    override fun countByFilter(filter: EmployeeListFilter): Long = unused("countByFilter")

    override fun findPageByFilter(
        filter: EmployeeListFilter,
        sort: List<EmployeeSortKey>,
        offset: Int,
        limit: Int,
    ): List<Employee> = unused("findPageByFilter")

    override fun findByOpenTeaching(clazzId: Long): List<Employee> = unused("findByOpenTeaching")

    override fun findOpenTeachingRows(clazzId: Long): List<OpenTeachingRow> = unused("findOpenTeachingRows")

    override fun countActiveByRoleCodes(roleCodes: Collection<String>): Long = unused("countActiveByRoleCodes")

    override fun countActiveByRoleCode(roleCode: String): Long = unused("countActiveByRoleCode")

    override fun maxIssuedEmployeeSequence(): Int = unused("maxIssuedEmployeeSequence")

    override fun save(employee: Employee): Unit = unused("save")

    private fun <T> unused(name: String): T =
        throw UnsupportedOperationException("本用例不应调用 EmployeeRepository.$name")
}
