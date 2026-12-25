package com.kmpc.enrollment.application.query

import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.enrollment.domain.student.StudentSortField
import com.kmpc.enrollment.domain.student.StudentSortKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * `sort` 参数解析（端点 47）。
 *
 * 这一层值得单测的原因是它把三种东西一次钉死：
 * 1. Spring 的 CSV 展开形状（`sort=name,asc` 收到的是 `["name","asc"]`）；
 * 2. 白名单外的字段**响亮失败**（`400 + 90001`），不静默忽略；
 * 3. 解析结果的字段是枚举、不是字符串 ⇒ 没有任何一条路径能把调用方字符串送进 JPQL。
 */
class StudentSortsTest {

    private fun key(field: StudentSortField, descending: Boolean = false) =
        StudentSortKey(field = field, descending = descending)

    @Test
    fun `未传排序时缺省按建档顺序 id 升序`() {
        assertEquals(listOf(key(StudentSortField.ID)), StudentSorts.parse(emptyList()))
    }

    @Test
    fun `空串 sort 不是未传 而是非法字段`() {
        // `?sort=`（给了参数但值为空）Spring 收到的是 [""]，不是 emptyList()。
        // 本类与 staffing 的 `EmployeeSort` 逐字同形 ⇒ 这里同为 400，不做"空串即缺省"的特殊分支：
        // 一旦哪天要改成宽容，两个上下文必须一起改。前端不要发空 sort。
        val error = assertFailsWith<BizException> { StudentSorts.parse(listOf("")) }
        assertEquals(ErrorCode.PARAM_INVALID, error.errorCode)
    }

    @Test
    fun `Spring 把 sort 按 CSV 展开后的两种形状都能还原`() {
        // sort=name,asc ⇒ ["name","asc"]
        assertEquals(listOf(key(StudentSortField.NAME)), StudentSorts.parse(listOf("name", "asc")))
        // sort=name,asc&sort=id,desc ⇒ ["name","asc","id","desc"]
        assertEquals(
            listOf(key(StudentSortField.NAME), key(StudentSortField.ID, descending = true)),
            StudentSorts.parse(listOf("name", "asc", "id", "desc")),
        )
        // 已经带逗号的整串（单测/内部调用会直接给这种形状）
        assertEquals(listOf(key(StudentSortField.NAME)), StudentSorts.parse(listOf("name,asc")))
    }

    @Test
    fun `方向缺省是升序 且大小写不敏感`() {
        assertEquals(listOf(key(StudentSortField.NAME)), StudentSorts.parse(listOf("name")))
        assertEquals(listOf(key(StudentSortField.NAME, descending = true)), StudentSorts.parse(listOf("name", "DESC")))
        assertEquals(
            listOf(key(StudentSortField.BIRTH_DATE, descending = true)),
            StudentSorts.parse(listOf("birthDate", "Desc")),
        )
    }

    @Test
    fun `白名单覆盖四个对外字段名`() {
        assertEquals(listOf(key(StudentSortField.ID)), StudentSorts.parse(listOf("id")))
        assertEquals(listOf(key(StudentSortField.NAME)), StudentSorts.parse(listOf("name")))
        assertEquals(listOf(key(StudentSortField.STATUS)), StudentSorts.parse(listOf("status")))
        assertEquals(listOf(key(StudentSortField.BIRTH_DATE)), StudentSorts.parse(listOf("birthDate")))

        // 对外 token 就是契约里的字段名，不是列名——列名只在仓储适配器里出现
        assertEquals(
            listOf("id", "name", "status", "birthDate"),
            StudentSortField.entries.map { it.token },
        )
    }

    @Test
    fun `白名单外的排序字段被拒 不静默忽略`() {
        val error = assertFailsWith<BizException> { StudentSorts.parse(listOf("phone")) }

        assertEquals(ErrorCode.PARAM_INVALID, error.errorCode)
        // 报错文案要能自解释"有哪些可选"，否则前端只能猜
        assertEquals(true, error.message.contains("排序字段不合法"))
        StudentSortField.entries.forEach { error.message.contains(it.token) }
    }

    @Test
    fun `非法方向被拒`() {
        val error = assertFailsWith<BizException> { StudentSorts.parse(listOf("name,up")) }

        assertEquals(ErrorCode.PARAM_INVALID, error.errorCode)
        assertEquals(true, error.message.contains("asc"))
    }

    @Test
    fun `多发一个方向词会被当成下一个字段并因此失败`() {
        // `sort=name,asc,id` ⇒ ["name","asc","id"] ⇒ 还原成 ["name,asc","id"]：合法
        assertEquals(
            listOf(key(StudentSortField.NAME), key(StudentSortField.ID)),
            StudentSorts.parse(listOf("name", "asc", "id")),
        )
        // 而 `sort=name&sort=desc` 的 `desc` 按既有行为会被当成 name 的方向（不在这里改）
        assertEquals(
            listOf(key(StudentSortField.NAME, descending = true)),
            StudentSorts.parse(listOf("name", "desc")),
        )
        // `sort=name,asc,up` ⇒ 第二项 `up` 不是合法字段 ⇒ 400
        assertFailsWith<BizException> { StudentSorts.parse(listOf("name", "asc", "up")) }
    }
}
