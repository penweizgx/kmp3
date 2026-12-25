package com.kmpc.enrollment.application.command

import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * 建档联系人的三条应用层规则的纯单测（2026-10-15 增量二，`GUARDIAN-PLAN.md` §16.1 R11/R12）。
 *
 * ## 为什么这些用例不碰仓储/事务
 *
 * 被测的 [planGuardianContacts] 是**请求的函数**：不查库（跨学生同号是预期数据，见 N3）、
 * 不取时钟、不写任何东西。规则本身与"拒绝发生在写操作之前"是两件事，后者由真库 IT
 * （`it/GuardianContactIntegrationTest`）用原生 SQL 断言"学生行不存在、发号器未推进"来钉。
 * 用内存替身在这里复刻一遍仓储，只会让"用实现验证实现"混进来。
 *
 * 名字里带"非法项"的用例断言的是**整批拒绝**：不返回"合法的那几条"，
 * 因为返回部分清单就等于把"部分建档"这种半成品状态引进来。
 */
class GuardianContactPlanningTest {

    private fun contact(name: String? = null, phone: String, relation: String? = null) =
        NewGuardianContact(name = name, phone = phone, relation = relation)

    @Test
    fun `空清单被拒 带 90001 且措辞指向字段`() {
        val failure = assertFailsWith<BizException> { planGuardianContacts(emptyList()) }

        assertEquals(ErrorCode.PARAM_INVALID, failure.errorCode)
        assertEquals(400, failure.errorCode.httpStatus)
        assertTrue(failure.message.contains("至少录入一位家长联系人"), failure.message)
    }

    @Test
    fun `恰好五条通过 六条被拒`() {
        val five = (1..5).map { contact(phone = "1390000900$it") }
        assertEquals(5, planGuardianContacts(five).size)

        val six = (1..6).map { contact(phone = "1390000900$it") }
        val failure = assertFailsWith<BizException> { planGuardianContacts(six) }
        assertEquals(ErrorCode.PARAM_INVALID, failure.errorCode)
        assertTrue(failure.message.contains("最多录入 5 位"), failure.message)
    }

    @Test
    fun `请求内同号被拒 且按归一化后的号码判同`() {
        // 第一条带首尾空白：不去空白就会判成两个号，正是本用例要钉住的点。
        val failure = assertFailsWith<BizException> {
            planGuardianContacts(
                listOf(
                    contact(name = "妈妈", phone = " 13900009001 "),
                    contact(name = "奶奶", phone = "13900009001"),
                ),
            )
        }

        assertEquals(ErrorCode.PARAM_INVALID, failure.errorCode)
        assertTrue(failure.message.contains("13900009001"), failure.message)
    }

    @Test
    fun `合法清单按请求顺序返回 号码已去空白`() {
        val planned = planGuardianContacts(
            listOf(
                contact(name = "张伟", phone = "13900009001", relation = "爸爸"),
                contact(phone = " 13900009002 "),
            ),
        )

        assertEquals(2, planned.size)
        assertEquals(PlannedGuardianContact(name = "张伟", phone = "13900009001", relation = "爸爸"), planned[0])
        assertEquals("13900009002", planned[1].phone)
        assertEquals(null, planned[1].name)
        assertEquals(null, planned[1].relation)
    }

    @Test
    fun `任一条非法即整批拒绝 不返回合法的那部分`() {
        // 第二条是座机号（本期不支持）：整批拒绝，不能只挑出第一条建掉。
        val failure = assertFailsWith<BizException> {
            planGuardianContacts(
                listOf(
                    contact(phone = "13900009001"),
                    contact(phone = "01012345678"),
                ),
            )
        }
        assertEquals(ErrorCode.PARAM_INVALID, failure.errorCode)

        // 空白号码同样落在同一个 90001 上（前端"没填电话"与"填错"对后端是同一件事）。
        assertFailsWith<BizException> { planGuardianContacts(listOf(contact(phone = "   "))) }
    }

    @Test
    fun `姓名与关系不在本函数校验 原样透传`() {
        // 长度/空白的裁剪是聚合（GuardianContact.create）的职责，这里刻意只透传：
        // 在应用层复述一遍就会有两处真源，改了一处漏一处。
        val planned = planGuardianContacts(
            listOf(contact(name = "  外婆  ", phone = "13900009001", relation = "  外婆的表妹  ")),
        )

        assertEquals("  外婆  ", planned.single().name)
        assertEquals("  外婆的表妹  ", planned.single().relation)
    }
}
