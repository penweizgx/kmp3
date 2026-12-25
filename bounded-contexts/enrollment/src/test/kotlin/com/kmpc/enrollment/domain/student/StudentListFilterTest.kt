package com.kmpc.enrollment.domain.student

import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 学生列表（`docs/API.md` §3.10 端点 47）的过滤条件解析。
 *
 * 两条容易出错、代价又高的行为在这里钉住：
 * 1. `status` 的缺省要看是否按学籍号精确查询：列表检索缺省 `ACTIVE`（默认视图是"现在有哪些孩子"），
 *    传了 `studentId` 时缺省"不限"（详情页/深链不可能预知该学生是否已离校）；
 * 2. `keyword` 的长度上限与 `LIKE` 转义（含转义符自身）：转义顺序颠倒会让 `%` 重新变成通配符。
 */
class StudentListFilterTest {

    @Test
    fun `status 缺省是在读 显式请求才看离校`() {
        assertEquals(StudentStatus.ACTIVE, StudentListFilter.of(null, null).status)
        assertEquals(StudentStatus.ACTIVE, StudentListFilter.of(null, "  ").status)
        assertEquals(StudentStatus.LEFT, StudentListFilter.of(null, "LEFT").status)
        // URL 里的大小写是手滑重灾区，取值集合极小且无歧义 ⇒ 大小写不敏感
        assertEquals(StudentStatus.LEFT, StudentListFilter.of(null, "left").status)
        assertEquals(StudentStatus.ACTIVE, StudentListFilter.of(null, " Active ").status)
    }

    @Test
    fun `status 非法取值被拒 且带字段级明细`() {
        val error = assertFailsWith<BizException> { StudentListFilter.of(null, "GRADUATED") }

        assertEquals(ErrorCode.PARAM_INVALID, error.errorCode)
        // 与 `@Valid` 校验失败的形状一致：data.fieldErrors.<字段>，前端只写一套读法
        val fieldErrors = (error.data as Map<*, *>)["fieldErrors"] as Map<*, *>
        assertTrue(fieldErrors.containsKey("status"))
    }

    @Test
    fun `关键字缺省为空 与空串同义`() {
        assertNull(StudentListFilter.of(null, null).keyword)
        assertNull(StudentListFilter.of("", null).keyword)
        assertNull(StudentListFilter.of("   ", null).keyword)
    }

    @Test
    fun `关键字归一化并转成模糊模式`() {
        val keyword = StudentListFilter.of("  小明  ", null).keyword

        assertEquals("小明", keyword?.text, "text 只用于报错/日志")
        assertEquals("%小明%", keyword?.likePattern)
    }

    @Test
    fun `关键字超长被拒 没有截断这条路`() {
        val tooLong = "名".repeat(StudentListKeyword.MAX_LENGTH + 1)
        val error = assertFailsWith<BizException> { StudentListFilter.of(tooLong, null) }

        assertEquals(ErrorCode.PARAM_INVALID, error.errorCode)
        val fieldErrors = (error.data as Map<*, *>)["fieldErrors"] as Map<*, *>
        assertTrue(fieldErrors.containsKey("keyword"))

        // 恰好等于列宽必须放行（t_student.name 是 VARCHAR(50)）
        assertEquals(
            StudentListKeyword.MAX_LENGTH,
            StudentListFilter.of("名".repeat(StudentListKeyword.MAX_LENGTH), null).keyword?.text?.length,
        )
    }

    @Test
    fun `LIKE 通配符与转义符自身都被转义 顺序不能颠倒`() {
        fun patternOf(raw: String): String? = StudentListFilter.of(raw, null).keyword?.likePattern

        // `%` 与 `_` 必须失去通配符含义；转义符 `!` 自身先翻倍，才能保证第二步加进去的 `!` 不被再转一次
        assertEquals("%!%%", patternOf("%"))
        assertEquals("%!_%", patternOf("_"))
        assertEquals("%!!%", patternOf("!"))
        assertEquals("%a!%b!_c!!d%", patternOf("a%b_c!d"))
    }

    @Test
    fun `关键字只匹配姓名 不额外匹配学生 id`() {
        // 契约（端点 47）写的是"keyword 按姓名模糊"。学生 id 是 12 位内部编号，
        // 不是给人输入的检索词——把数字塞进 LIKE 会让"输入 9000801 匹配到一串 id"悄悄出现。
        // 这里能钉住的是"解析结果里没有 id 语义的第二个模式"。
        val filter = StudentListFilter.of("9000801", null)

        assertEquals("9000801", filter.keyword?.text)
        assertEquals("%9000801%", filter.keyword?.likePattern)
    }

    @Test
    fun `缺省状态是常量 供读侧与契约文档对齐`() {
        assertEquals(StudentStatus.ACTIVE, StudentListFilter.DEFAULT_STATUS)
    }

    @Test
    fun `不传学籍号时 status 缺省是在读 列表行为不变`() {
        assertEquals(StudentStatus.ACTIVE, StudentListFilter.of(null, null, studentId = null).status)
        assertEquals(StudentStatus.ACTIVE, StudentListFilter.of(null, "   ", studentId = null).status)
    }

    @Test
    fun `传了学籍号时 status 缺省不限 已离校学生不会查不出来`() {
        // 过滤器只把它当不透明的 Long，不解析形态（真实学籍号由建档命令发放，见真库 IT）
        val filter = StudentListFilter.of(null, null, studentId = 42L)

        // null = 不过滤（ACTIVE / LEFT 两态都返回）：详情页/深链取数前无从预知该学生是否已离校
        assertNull(filter.status)
        assertEquals(42L, filter.studentId)
        assertNull(StudentListFilter.of(null, "  ", studentId = 42L).status)
    }

    @Test
    fun `显式 status 与学籍号正交 两种情形都按显式值过滤`() {
        assertEquals(StudentStatus.LEFT, StudentListFilter.of(null, "LEFT", studentId = 42L).status)
        assertEquals(StudentStatus.ACTIVE, StudentListFilter.of(null, "ACTIVE", studentId = 42L).status)
    }

    @Test
    fun `clazzId 缺省为空 传正整数时保留且不改变 status 缺省在读`() {
        assertNull(StudentListFilter.of(null, null).clazzId)

        val filter = StudentListFilter.of(null, null, clazzId = 1001L)
        assertEquals(1001L, filter.clazzId)
        assertEquals(StudentStatus.ACTIVE, filter.status)

        val withLeft = StudentListFilter.of(null, "LEFT", clazzId = 1001L)
        assertEquals(1001L, withLeft.clazzId)
        assertEquals(StudentStatus.LEFT, withLeft.status)
    }

    @Test
    fun `clazzId 非正整数被拒 且带字段级明细`() {
        for (invalid in listOf(0L, -1L, -999L)) {
            val error = assertFailsWith<BizException> {
                StudentListFilter.of(null, null, clazzId = invalid)
            }
            assertEquals(ErrorCode.PARAM_INVALID, error.errorCode)
            val fieldErrors = (error.data as Map<*, *>)["fieldErrors"] as Map<*, *>
            assertTrue(fieldErrors.containsKey("clazzId"))
        }
    }
}
