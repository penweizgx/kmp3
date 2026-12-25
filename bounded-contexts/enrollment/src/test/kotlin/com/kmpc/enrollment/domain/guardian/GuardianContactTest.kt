package com.kmpc.enrollment.domain.guardian

import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.platform.domain.InvariantViolationException
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 家长联系人聚合的守卫与事件（纯领域单测，不起 Spring）。
 *
 * 这些断言就是 `docs/API.md` §3.10 端点 58/59/60 的"守卫"一节：所有用户能修的错误
 * 一律 `400 + 90001`（[ErrorCode.PARAM_INVALID]，[ErrorCode.STUDENT_NOT_FOUND] 与
 * [ErrorCode.GUARDIAN_CONTACT_NOT_FOUND] 例外），**不是**不变量违规。
 */
class GuardianContactTest {

    private val tenantId = 9_000_801L

    private val studentId = 900_080_100_001L

    private val contactId = GuardianNumbering.guardianContactId(tenantId, 1)

    private val addedAt = Instant.parse("2026-10-15T02:00:00Z")

    private val revisedAt = Instant.parse("2026-10-16T02:00:00Z")

    private val removedAt = Instant.parse("2026-10-17T02:00:00Z")

    private fun add(
        name: String? = "张三",
        phone: String = "13800138000",
        relation: String? = "爸爸",
    ): GuardianContact = GuardianContact.create(
        contactId = contactId,
        tenantId = tenantId,
        studentId = studentId,
        name = name,
        phone = phone,
        relation = relation,
        addedAt = addedAt,
    )

    @Test
    fun `新增归一化姓名关系与电话 并发出联系人新增事件`() {
        val contact = add(name = "  张三  ", phone = "  13800138000  ", relation = "  爸爸  ")

        assertEquals("张三", contact.name)
        assertEquals("13800138000", contact.phone)
        assertEquals("爸爸", contact.relation)
        assertFalse(contact.removed)

        val added = contact.pendingEvents.single() as GuardianContactAddedEvt
        assertEquals(contactId, added.contactId)
        assertEquals(studentId, added.studentId)
        assertEquals(tenantId, added.tenantId)
        assertEquals("张三", added.name)
        assertEquals("13800138000", added.phone)
        assertEquals("爸爸", added.relation)
        assertEquals(addedAt, added.addedAt)
        assertEquals(contactId.toString(), added.aggregateId)
    }

    @Test
    fun `姓名与关系空白串归一为 null 未填只有一种表示`() {
        assertNull(add(name = "   ").name)
        assertNull(add(name = "").name)
        assertNull(add(name = null).name)
        assertNull(add(relation = "  ").relation)
        assertNull(add(relation = null).relation)
    }

    @Test
    fun `电话非法时拒绝新增`() {
        val error = assertFailsWith<BizException> { add(phone = "12800138000") }
        assertEquals(ErrorCode.PARAM_INVALID, error.errorCode)
    }

    @Test
    fun `姓名与关系超长被拒绝 恰好等于列宽放行`() {
        val tooLongName = "名".repeat(GuardianContact.MAX_NAME_LENGTH + 1)
        assertEquals(
            ErrorCode.PARAM_INVALID,
            assertFailsWith<BizException> { add(name = tooLongName) }.errorCode,
        )
        assertEquals(GuardianContact.MAX_NAME_LENGTH, add(name = "名".repeat(GuardianContact.MAX_NAME_LENGTH)).name?.length)

        val tooLongRelation = "关".repeat(GuardianContact.MAX_RELATION_LENGTH + 1)
        assertEquals(
            ErrorCode.PARAM_INVALID,
            assertFailsWith<BizException> { add(relation = tooLongRelation) }.errorCode,
        )
        assertEquals(
            GuardianContact.MAX_RELATION_LENGTH,
            add(relation = "关".repeat(GuardianContact.MAX_RELATION_LENGTH)).relation?.length,
        )
    }

    @Test
    fun `更正只改传入项 未传入项保持原值`() {
        val contact = add()

        val revised = contact.revise(
            name = null,
            phone = "13900139000",
            relation = null,
            clearName = false,
            clearRelation = false,
            revisedAt = revisedAt,
        )

        assertEquals("张三", contact.name)
        assertEquals("13900139000", contact.phone)
        assertEquals("爸爸", contact.relation)
        assertEquals(listOf(GuardianContact.FIELD_PHONE), revised.changedFields)
        assertEquals("张三", revised.name)
        assertEquals("13900139000", revised.phone)
        assertEquals("爸爸", revised.relation)
        assertEquals(revisedAt, revised.revisedAt)
        assertEquals(contactId.toString(), revised.aggregateId)
    }

    @Test
    fun `更正可以同时改多项 字段顺序固定`() {
        val contact = add(name = "张三", phone = "13800138000", relation = "爸爸")

        val revised = contact.revise(
            name = "李四",
            phone = "13900139000",
            relation = "妈妈",
            clearName = false,
            clearRelation = false,
            revisedAt = revisedAt,
        )

        assertEquals(
            listOf(GuardianContact.FIELD_NAME, GuardianContact.FIELD_PHONE, GuardianContact.FIELD_RELATION),
            revised.changedFields,
        )
    }

    @Test
    fun `更正没有任何真变化时拒绝`() {
        val contact = add(name = "张三", phone = "13800138000", relation = "爸爸")
        // 先取走新增事件，断言才只针对"被拒绝的更正有没有留下事件"（而不是新增那条）。
        assertEquals(1, contact.pullPendingEvents().size)

        val error = assertFailsWith<BizException> {
            contact.revise(
                name = " 张三 ",
                phone = "13800138000",
                relation = "爸爸",
                clearName = false,
                clearRelation = false,
                revisedAt = revisedAt,
            )
        }
        assertEquals(ErrorCode.PARAM_INVALID, error.errorCode)
        assertTrue(contact.pendingEvents.isEmpty(), "被拒绝的更正不得留下事件")
    }

    @Test
    fun `清空与同时给出新值互相矛盾`() {
        val contact = add()

        assertEquals(
            ErrorCode.PARAM_INVALID,
            assertFailsWith<BizException> {
                contact.revise(
                    name = "李四",
                    phone = null,
                    relation = null,
                    clearName = true,
                    clearRelation = false,
                    revisedAt = revisedAt,
                )
            }.errorCode,
        )
        assertEquals(
            ErrorCode.PARAM_INVALID,
            assertFailsWith<BizException> {
                contact.revise(
                    name = null,
                    phone = null,
                    relation = "妈妈",
                    clearName = false,
                    clearRelation = true,
                    revisedAt = revisedAt,
                )
            }.errorCode,
        )
    }

    @Test
    fun `清空时给出的空白值不算矛盾`() {
        val contact = add(name = "张三", relation = "爸爸")

        val revised = contact.revise(
            name = "   ",
            phone = null,
            relation = null,
            clearName = true,
            clearRelation = true,
            revisedAt = revisedAt,
        )

        assertNull(contact.name)
        assertNull(contact.relation)
        assertEquals(listOf(GuardianContact.FIELD_NAME, GuardianContact.FIELD_RELATION), revised.changedFields)
        assertNull(revised.name)
        assertNull(revised.relation)
    }

    @Test
    fun `电话是必填字段 不能通过更正清空`() {
        val contact = add()

        // 空白电话 = 未提供 ⇒ 不修改（没有 clearPhone 这条路）。
        // 必须同时带一项真变化：只传一个空白电话等于"什么都没改"，会被 R9 拒绝（见上一条用例）。
        val revised = contact.revise(
            name = "李四",
            phone = "   ",
            relation = null,
            clearName = false,
            clearRelation = false,
            revisedAt = revisedAt,
        )
        assertEquals("13800138000", contact.phone)
        assertEquals("李四", contact.name)
        assertEquals(listOf(GuardianContact.FIELD_NAME), revised.changedFields)

        // 灰度期间也不接受"改成非法号"。
        assertEquals(
            ErrorCode.PARAM_INVALID,
            assertFailsWith<BizException> {
                contact.revise(
                    name = null,
                    phone = "0571-88886666",
                    relation = null,
                    clearName = false,
                    clearRelation = false,
                    revisedAt = revisedAt,
                )
            }.errorCode,
        )
    }

    @Test
    fun `删除置位并发出删除事件`() {
        val contact = add(phone = "13800138000")

        val removed = contact.remove(removedAt)

        assertTrue(contact.removed)
        assertEquals(contactId, removed.contactId)
        assertEquals(studentId, removed.studentId)
        assertEquals(tenantId, removed.tenantId)
        assertEquals("13800138000", removed.phone)
        assertEquals(removedAt, removed.removedAt)
        assertEquals(contactId.toString(), removed.aggregateId)
    }

    @Test
    fun `删除后不能再删除 也不能再更正`() {
        val contact = add()
        contact.remove(removedAt)
        contact.pullPendingEvents()

        assertFailsWith<InvariantViolationException> { contact.remove(removedAt) }
        assertFailsWith<InvariantViolationException> {
            contact.revise(
                name = "李四",
                phone = null,
                relation = null,
                clearName = false,
                clearRelation = false,
                revisedAt = revisedAt,
            )
        }
    }

    @Test
    fun `重建快照不做守卫 也不认为已删除`() {
        val contact = GuardianContact.rehydrate(
            contactId = contactId,
            tenantId = tenantId,
            studentId = studentId,
            name = null,
            phone = "12345",
            relation = "继母",
            version = 7L,
        )

        assertEquals("12345", contact.phone)
        assertNull(contact.name)
        assertEquals("继母", contact.relation)
        assertFalse(contact.removed)
        assertEquals(7L, contact.version)
        assertTrue(contact.pendingEvents.isEmpty(), "重建不得产生事件")
    }
}
