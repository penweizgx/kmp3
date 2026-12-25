package com.kmpc.staffing.domain.employee

import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/**
 * 关键字条件的**纯函数**边界（`trim` / 空转未传 / 超长拒绝 / 归一化 / 转义顺序）。
 *
 * ## 这个类只钉"模式串长什么样"，不替代真库用例
 *
 * `LIKE` 的转义在小单测里断言字符串是**不够的**——`%` 到底变成了通配符还是字面量取决于
 * MySQL 怎么解析 `escape` 与模式串（JPQL/MySQL 的反斜杠处理是这类缺陷的高发区）。
 * **行为**证据在 `EmployeeListKeywordIT`（真库五形态：`%` / `_` / `\` / `%_` / `!`）。
 * 这里钉的是另一半：转义的**顺序**与边界取值——它们错了，真库用例不一定能区分
 * （例如"先转 `%` 再转转义符"只有 `!` 与 `%` 同时出现时才会露出来）。
 */
class EmployeeListKeywordTest {

    @Test
    fun `空白与 null 一律视为未传（不过滤）`() {
        assertNull(EmployeeListKeyword.parse(null))
        assertNull(EmployeeListKeyword.parse(""))
        assertNull(EmployeeListKeyword.parse("   "))
        assertNull(EmployeeListKeyword.parse("\t\n "))
    }

    @Test
    fun `trim 之后参与匹配（前后空白不进入模式）`() {
        val keyword = EmployeeListKeyword.parse("  张三  ")
        assertEquals("张三", keyword?.text)
        assertEquals("%张三%", keyword?.likePattern)
    }

    @Test
    fun `通配符转义：百分号与下划线分别变成字面量，转义符自身翻倍`() {
        assertEquals("%!%%", EmployeeListKeyword.parse("%")?.likePattern)
        assertEquals("%!_%", EmployeeListKeyword.parse("_")?.likePattern)
        assertEquals("%!!%", EmployeeListKeyword.parse("!")?.likePattern)
        // 反斜杠在 `escape '!'` 下是**普通字符**，不需要（也不该）被转义
        assertEquals("%\\%", EmployeeListKeyword.parse("\\")?.likePattern)
        assertEquals("%!%!_%", EmployeeListKeyword.parse("%_")?.likePattern)
    }

    @Test
    fun `转义顺序不可颠倒：先转义符自身，再转通配符`() {
        // 反过来的话 `%` → `!%` → `!!%`：模式里那个 `%` 又变回通配符（静默匹配一切）
        val keyword = EmployeeListKeyword.parse("!%")
        assertEquals("%!!!%%", keyword?.likePattern, "`!` 先翻倍成 `!!`，`%` 再变成 `!%` ⇒ `!!!%`")
    }

    @Test
    fun `手机号按建档的同一套归一化处理（去空格与连字符）`() {
        val keyword = EmployeeListKeyword.parse("139-0000-2020")
        assertEquals("%139-0000-2020%", keyword?.likePattern, "姓名那一支按原样匹配（连字符是普通字符）")
        assertEquals("%13900002020%", keyword?.phoneLikePattern, "手机号那一支必须先归一化，否则搜不到库里的原值")

        assertEquals(
            "%13900002020%",
            EmployeeListKeyword.parse(" 139 0000 2020 ")?.phoneLikePattern,
            "空格同样要归一化（用户从通讯录粘贴时常带空格）",
        )
    }

    @Test
    fun `归一化后为空时不发手机号条件（否则 like 空模式会匹配一切）`() {
        val keyword = EmployeeListKeyword.parse("---")
        assertEquals("%---%", keyword?.likePattern, "姓名/工号那一支照常匹配连字符字面量")
        assertNull(keyword?.phoneLikePattern, "手机号归一化后是空串 ⇒ 这条条件整个不发")
    }

    @Test
    fun `长度上限 50：50 字放行、51 字拒绝且带 fieldErrors_keyword`() {
        assertEquals(50, EmployeeListKeyword.parse("a".repeat(50))?.text?.length, "50 字正好在列宽之内，放行")

        val tooLong = assertFailsWith<BizException> { EmployeeListKeyword.parse("a".repeat(51)) }
        assertEquals(ErrorCode.PARAM_INVALID, tooLong.errorCode, "沿用既有 90001，不新增错误码")
        assertEquals(
            mapOf("fieldErrors" to mapOf("keyword" to "不得超过 50 个字符")),
            tooLong.data,
            "字段级原因放 data.fieldErrors.keyword（与 @Valid 校验失败的形状一致）",
        )
    }

    @Test
    fun `超长判定在 trim 之后、且不截断`() {
        // 前后空白不算长度
        assertEquals(50, EmployeeListKeyword.parse("  ${"a".repeat(50)}  ")?.text?.length)
        assertFailsWith<BizException> { EmployeeListKeyword.parse("  ${"a".repeat(51)}  ") }
        // 没有"截断成 50 字再搜"这条路径：要么原样搜，要么 400
        val keyword = EmployeeListKeyword.parse("a".repeat(50))
        assertEquals("%${"a".repeat(50)}%", keyword?.likePattern)
    }
}
