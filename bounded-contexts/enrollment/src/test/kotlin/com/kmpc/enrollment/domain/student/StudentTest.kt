package com.kmpc.enrollment.domain.student

import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import java.time.Instant
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 学籍聚合的 EC1 建档守卫（纯领域单测，不起 Spring）。
 *
 * 这些断言就是 `docs/API.md` §3.10 端点 48 的"守卫"一节：四条都是用户能修的错误，
 * 对外一律 `400 + 90001`（[ErrorCode.PARAM_INVALID]），**不是**不变量违规。
 */
class StudentTest {

    private val tenantId = 9_000_801L

    private val studentId = StudentNumbering.studentId(tenantId, 1)

    private val businessToday = LocalDate.of(2026, 10, 10)

    private val registeredAt = Instant.parse("2026-10-10T02:00:00Z")

    /** EC7 的操作时刻（晚于建档，用来验证事件带的是"这次更正"的时刻）。 */
    private val revisedAt = Instant.parse("2026-10-11T02:00:00Z")

    private fun register(
        name: String = "小明",
        gender: String? = null,
        birthDate: LocalDate? = LocalDate.of(2020, 3, 1),
    ): Student = Student.register(
        studentId = studentId,
        tenantId = tenantId,
        name = name,
        gender = gender,
        birthDate = birthDate,
        today = businessToday,
        registeredAt = registeredAt,
    )

    @Test
    fun `建档归一化姓名与性别 并发出学生建档事件`() {
        val student = register(name = "  小明  ", gender = "  男  ")

        assertEquals("小明", student.name, "姓名必须去掉首尾空白后落库")
        assertEquals("男", student.gender)
        assertEquals(StudentStatus.ACTIVE, student.status)
        assertFalse(student.isLeft)

        val event = student.pendingEvents.single()
        val registered = event as StudentRegisteredEvt
        assertEquals(studentId, registered.studentId)
        assertEquals(tenantId, registered.tenantId)
        assertEquals("小明", registered.name)
        assertEquals("男", registered.gender)
        assertEquals(LocalDate.of(2020, 3, 1), registered.birthDate)
        assertEquals(registeredAt, registered.registeredAt)
    }

    @Test
    fun `性别空白串归一为 null 没填只有一种表示`() {
        assertNull(register(gender = "   ").gender)
        assertNull(register(gender = null).gender)
        assertNull(register(gender = "").gender)
    }

    @Test
    fun `出生日期可以缺省 也可以正好是业务今天`() {
        assertNull(register(birthDate = null).birthDate)
        assertEquals(businessToday, register(birthDate = businessToday).birthDate)
    }

    @Test
    fun `姓名空白或超长被拒 且不产生任何事件`() {
        listOf("", "   ", "\t\n").forEach { blank ->
            val error = assertFailsWith<BizException>("姓名 '$blank' 应被拒绝") { register(name = blank) }
            assertEquals(ErrorCode.PARAM_INVALID, error.errorCode)
        }

        val tooLong = "名".repeat(Student.MAX_NAME_LENGTH + 1)
        val error = assertFailsWith<BizException> { register(name = tooLong) }
        assertEquals(ErrorCode.PARAM_INVALID, error.errorCode)

        // 恰好等于列宽必须放行（DDL 是 VARCHAR(50)）
        assertEquals(
            Student.MAX_NAME_LENGTH,
            register(name = "名".repeat(Student.MAX_NAME_LENGTH)).name.length,
        )
    }

    @Test
    fun `性别超长被拒`() {
        val error = assertFailsWith<BizException> { register(gender = "性".repeat(Student.MAX_GENDER_LENGTH + 1)) }
        assertEquals(ErrorCode.PARAM_INVALID, error.errorCode)
    }

    @Test
    fun `出生日期晚于业务今天被拒`() {
        val error = assertFailsWith<BizException> { register(birthDate = businessToday.plusDays(1)) }
        assertEquals(ErrorCode.PARAM_INVALID, error.errorCode)
    }

    @Test
    fun `不以姓名判重 同名同生日是合法情形`() {
        // 同一个姓名 + 同一个出生日期、两个不同的学生 id：两次建档都必须成功。
        // 这条用例钉住"EC1 不做去重"——它在幼儿园里是常见情形，拒绝会让真实的孩子建不上档。
        val first = Student.register(
            studentId = StudentNumbering.studentId(tenantId, 1),
            tenantId = tenantId,
            name = "小明",
            gender = null,
            birthDate = LocalDate.of(2020, 3, 1),
            today = businessToday,
            registeredAt = registeredAt,
        )
        val second = Student.register(
            studentId = StudentNumbering.studentId(tenantId, 2),
            tenantId = tenantId,
            name = "小明",
            gender = null,
            birthDate = LocalDate.of(2020, 3, 1),
            today = businessToday,
            registeredAt = registeredAt,
        )

        assertTrue(first.studentId != second.studentId)
        assertEquals(first.name, second.name)
    }

    @Test
    fun `重建不跑守卫 历史行必须读得出来`() {
        // 库里的行就是事实：`birthDate` 在今天的规则下不合法（未来日期）也要能重建，
        // 否则将来收紧规则会让老数据读不出来
        val rehydrated = Student.rehydrate(
            studentId = studentId,
            tenantId = tenantId,
            name = "  原样保留  ",
            gender = "男",
            birthDate = businessToday.plusYears(5),
            status = StudentStatus.LEFT,
            version = 7,
        )

        assertEquals("  原样保留  ", rehydrated.name, "重建不做归一化")
        assertTrue(rehydrated.isLeft)
        assertEquals(StudentStatus.LEFT, rehydrated.status)
        assertEquals(7L, rehydrated.version, "乐观锁版本必须从持久化快照恢复")
        assertTrue(rehydrated.pendingEvents.isEmpty(), "重建不产生事件")
    }

    @Test
    fun `状态只有两态 LEFT 是终止态`() {
        assertEquals(listOf(StudentStatus.ACTIVE, StudentStatus.LEFT), StudentStatus.entries.toList())
        assertTrue(StudentStatus.LEFT.isLeft)
        assertFalse(StudentStatus.ACTIVE.isLeft)
    }

    // ── EC7 更正（端点 56，S5） ──────────────────────────────────────────────

    @Test
    fun `更正三项各自生效 事件带全量值与改动清单`() {
        val student = register(gender = "男", birthDate = LocalDate.of(2020, 3, 1))
        student.pullPendingEvents()

        val event = student.revise(
            name = "  小红  ",
            gender = "女",
            birthDate = LocalDate.of(2021, 5, 6),
            clearGender = false,
            clearBirthDate = false,
            reason = "登记时写错了",
            today = businessToday,
            revisedAt = revisedAt,
        )

        assertEquals("小红", student.name, "姓名必须去掉首尾空白后落库")
        assertEquals("女", student.gender)
        assertEquals(LocalDate.of(2021, 5, 6), student.birthDate)
        assertEquals(
            listOf(Student.FIELD_NAME, Student.FIELD_GENDER, Student.FIELD_BIRTH_DATE),
            event.changedFields,
            "changedFields 顺序固定为 name / gender / birthDate",
        )
        assertEquals("小红", event.name, "事件带的是更正后的全量值，不是差量")
        assertEquals("女", event.gender)
        assertEquals(LocalDate.of(2021, 5, 6), event.birthDate)
        assertEquals("登记时写错了", event.reason)
        assertEquals(studentId, event.studentId)
        assertEquals(tenantId, event.tenantId)
        assertEquals(studentId.toString(), event.aggregateId)
        assertEquals(revisedAt, event.revisedAt)
        assertIs<StudentRevisedEvt>(student.pendingEvents.single(), "一次成功更正只产生一条事件")
    }

    @Test
    fun `changedFields 只列真正变化的字段 与当前值相同即不算改动`() {
        val student = register(name = "小明", gender = "男")
        student.pullPendingEvents()

        val event = student.revise(
            name = "小明", // 与当前值相同 ⇒ 不进 changedFields
            gender = "女",
            birthDate = null,
            clearGender = false,
            clearBirthDate = false,
            reason = "更正性别",
            today = businessToday,
            revisedAt = revisedAt,
        )

        assertEquals(listOf(Student.FIELD_GENDER), event.changedFields)

        val unchanged = assertFailsWith<BizException> {
            student.revise(
                name = "小明",
                gender = "女",
                birthDate = null,
                clearGender = false,
                clearBirthDate = false,
                reason = "重复提交",
                today = businessToday,
                revisedAt = revisedAt,
            )
        }
        assertEquals(ErrorCode.PARAM_INVALID, unchanged.errorCode, "三项都没带来变化 ⇒ 400 + 90001")
    }

    @Test
    fun `未提供不等于清空 clearGender 与 clearBirthDate 才置空`() {
        val student = register(gender = "男", birthDate = LocalDate.of(2020, 3, 1))
        student.pullPendingEvents()

        val genderCleared = student.revise(
            name = null, // 未提供 ⇒ 不动姓名
            gender = null, // 未提供 ⇒ 不动性别（要清空必须给 clearGender）
            birthDate = null,
            clearGender = true,
            clearBirthDate = false,
            reason = "家长要求不填性别",
            today = businessToday,
            revisedAt = revisedAt,
        )

        assertEquals("小明", student.name, "未提供的字段必须原样保留")
        assertNull(student.gender, "clearGender=true 才把性别置为 null")
        assertEquals(LocalDate.of(2020, 3, 1), student.birthDate, "clearBirthDate=false ⇒ 出生日期不动")
        assertEquals(listOf(Student.FIELD_GENDER), genderCleared.changedFields)

        val birthDateCleared = student.revise(
            null, null, null,
            clearGender = false,
            clearBirthDate = true,
            reason = "出生日期填错了，先清空",
            today = businessToday,
            revisedAt = revisedAt,
        )

        assertNull(student.birthDate, "clearBirthDate=true 才把出生日期置为 null")
        assertEquals(listOf(Student.FIELD_BIRTH_DATE), birthDateCleared.changedFields)
        assertNull(birthDateCleared.birthDate, "事件里的出生日期是全量值 ⇒ null")

        val alreadyCleared = assertFailsWith<BizException> {
            student.revise(
                null, null, null,
                clearGender = true,
                clearBirthDate = false,
                reason = "再清一次",
                today = businessToday,
                revisedAt = revisedAt,
            )
        }
        assertEquals(ErrorCode.PARAM_INVALID, alreadyCleared.errorCode, "已经是 null 再清空 ⇒ 无实际变化 ⇒ 90001")
    }

    @Test
    fun `清空标记与对应取值同给被拒 三项全空也被拒 且不改动任何字段`() {
        val student = register(gender = "男")
        student.pullPendingEvents()

        val contradictGender = assertFailsWith<BizException> {
            student.revise(
                null, "女", null,
                clearGender = true, clearBirthDate = false,
                reason = "矛盾入参", today = businessToday, revisedAt = revisedAt,
            )
        }
        assertEquals(ErrorCode.PARAM_INVALID, contradictGender.errorCode)
        assertEquals("男", student.gender, "守卫失败不得改动任何字段")

        val contradictBirthDate = assertFailsWith<BizException> {
            student.revise(
                null, null, LocalDate.of(2020, 1, 1),
                clearGender = false, clearBirthDate = true,
                reason = "矛盾入参", today = businessToday, revisedAt = revisedAt,
            )
        }
        assertEquals(ErrorCode.PARAM_INVALID, contradictBirthDate.errorCode)

        val nothingGiven = assertFailsWith<BizException> {
            student.revise(
                null, null, null,
                clearGender = false, clearBirthDate = false,
                reason = "什么都没给", today = businessToday, revisedAt = revisedAt,
            )
        }
        assertEquals(ErrorCode.PARAM_INVALID, nothingGiven.errorCode)

        assertTrue(student.pendingEvents.isEmpty(), "被拒绝的更正不产生事件")
    }

    @Test
    fun `更正姓名为空白或超长 出生日期晚于今天 一律 90001`() {
        val student = register()
        student.pullPendingEvents()

        val blankName = assertFailsWith<BizException> {
            student.revise("   ", null, null, false, false, "更正", businessToday, revisedAt)
        }
        assertEquals(ErrorCode.PARAM_INVALID, blankName.errorCode)
        assertEquals("小明", student.name, "守卫失败不得改动姓名")

        val tooLongName = assertFailsWith<BizException> {
            student.revise(
                "名".repeat(Student.MAX_NAME_LENGTH + 1), null, null, false, false,
                "更正", businessToday, revisedAt,
            )
        }
        assertEquals(ErrorCode.PARAM_INVALID, tooLongName.errorCode)

        val futureBirthDate = assertFailsWith<BizException> {
            student.revise(null, null, businessToday.plusDays(1), false, false, "更正", businessToday, revisedAt)
        }
        assertEquals(ErrorCode.PARAM_INVALID, futureBirthDate.errorCode)
        assertEquals(LocalDate.of(2020, 3, 1), student.birthDate, "守卫失败不得改动出生日期")

        assertTrue(student.pendingEvents.isEmpty(), "被拒绝的更正不产生事件")
    }

    @Test
    fun `更正时空白性别串归一为 null 与建档同口径`() {
        val student = register(gender = "男")
        student.pullPendingEvents()

        val event = student.revise(null, "   ", null, false, false, "性别填错了", businessToday, revisedAt)

        assertNull(student.gender, "空白串必须归一为 null（'没填'只有一种表示）")
        assertEquals(listOf(Student.FIELD_GENDER), event.changedFields)
        assertNull(event.gender, "事件里的性别是全量值 ⇒ null")
    }

    @Test
    fun `已离校学生同样可以更正档案 且不改变学籍状态`() {
        val student = Student.rehydrate(
            studentId = studentId,
            tenantId = tenantId,
            name = "小明",
            gender = "男",
            birthDate = LocalDate.of(2020, 3, 1),
            status = StudentStatus.LEFT,
            version = 3,
        )

        val event = student.revise("小红", null, null, false, false, "离校后更正姓名", businessToday, revisedAt)

        assertEquals(StudentStatus.LEFT, student.status, "更正不得把 LEFT 改回 ACTIVE —— 状态迁移只能经 EC5 离校")
        assertEquals("小红", student.name)
        assertEquals(studentId, student.studentId, "学籍号一经建档不可改")
        assertEquals(listOf(Student.FIELD_NAME), event.changedFields)
        assertEquals(3L, student.version, "更正本身不改乐观锁版本：版本由持久化层负责")
    }

    @Test
    fun `更正只接受档案三项 状态与学籍号不在聚合写入口`() {
        // 这里钉的是"聚合层根本没有别的写入口"：`status` 只有 `leave` 一个迁移点，
        // 学籍号是构造参数（`val`）。端点 56 对 `status`／学籍号字段的拒绝在 API 层，
        // 见 `StudentApiTest` 的"未声明字段一律 90001"。
        val student = register()
        student.pullPendingEvents()

        val revisedAgain = student.revise(null, "女", null, false, false, "更正", businessToday, revisedAt)
        assertEquals(StudentStatus.ACTIVE, student.status, "EC7 不碰学籍状态")
        assertEquals(listOf(Student.FIELD_GENDER), revisedAgain.changedFields)
    }
}
