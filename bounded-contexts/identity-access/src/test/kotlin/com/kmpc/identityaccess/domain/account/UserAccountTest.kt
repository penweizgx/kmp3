package com.kmpc.identityaccess.domain.account

import com.kmpc.platform.domain.InvariantViolationException
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * UserAccount 聚合的纯单测（**不启动 Spring、不连数据库**）。
 *
 * 覆盖的是聚合自己负责的裁决：注册校验（E1）、自助改密的旧密守卫（E2）、状态机与幂等拒绝（E5），
 * 以及"重建聚合不产生事件"这条容易被忽略但影响发件箱语义的约定。
 */
class UserAccountTest {

    private val credential = Credential(Credential.BCRYPT_V1, "\$2a\$10\$0123456789012345678901234567890123456789012345678901")

    private fun newCredential(seed: String) = Credential(Credential.BCRYPT_V1, "hash-$seed")

    @Test
    fun `注册账号产生 E1 并归一化手机号`() {
        val account = UserAccount.register(
            accountId = ACCOUNT_ID,
            phone = "138-0000-0000",
            credential = credential,
            registeredAt = Instant.parse("2026-09-16T08:00:00Z"),
        )

        assertEquals(ACCOUNT_ID, account.id)
        assertEquals("13800000000", account.phone, "手机号是登录名，仍是归一化后的字符串")
        assertFalse(account.disabled)
        assertEquals(listOf("AccountRegisteredEvt"), account.pendingEvents.map { it::class.simpleName })

        val event = account.pendingEvents.single() as AccountRegisteredEvt
        assertEquals(ACCOUNT_ID.toString(), event.aggregateId, "发件箱的 aggregateId 是通用字符串字段")
        assertEquals("13800000000", event.phone)
        assertEquals(credential, event.credential)
    }

    @Test
    fun `注册时手机号格式不合法即拒绝`() {
        val failure = assertFailsWith<InvariantViolationException> {
            UserAccount.register(accountId = ACCOUNT_ID, phone = "12345", credential = credential)
        }
        assertTrue(failure.message!!.contains("手机号"))
    }

    /**
     * 账号 id 是 `bigint` 主键，"空串"这种非法形态在类型上已不存在；
     * 等价的性质是**必须是正整数编号**（0 与负数都不是应用侧生成的 id）。
     */
    @Test
    fun `注册时账号 id 必须是正数编号`() {
        listOf(0L, -1L).forEach { invalidId ->
            assertFailsWith<InvariantViolationException>("期望拒绝 accountId=$invalidId") {
                UserAccount.register(accountId = invalidId, phone = "13800000000", credential = credential)
            }
        }
    }

    @Test
    fun `自助改密必须先比对旧密`() {
        val account = UserAccount.register(ACCOUNT_ID, "13800000000", credential)
        account.pullPendingEvents()

        val failure = assertFailsWith<InvariantViolationException> {
            account.changeCredential(
                newCredential = newCredential("new"),
                by = CredentialChangeSource.SELF_VERIFY,
                oldCredentialMatched = false,
            )
        }
        assertTrue(failure.message!!.contains("旧密"))
        assertEquals(credential, account.credential, "守卫失败时不得改动凭据")
        assertTrue(account.pendingEvents.isEmpty(), "守卫失败时不得产生事件")
    }

    @Test
    fun `自助改密比对通过后写入新凭据并产生 E2`() {
        val account = UserAccount.register(ACCOUNT_ID, "13800000000", credential)
        account.pullPendingEvents()
        val next = newCredential("new")

        account.changeCredential(next, CredentialChangeSource.SELF_VERIFY, oldCredentialMatched = true)

        assertEquals(next, account.credential)
        val event = account.pendingEvents.single() as CredentialChangedEvt
        assertEquals(CredentialChangeSource.SELF_VERIFY, event.changedBy)
        assertEquals(next, event.newCredential)
    }

    @Test
    fun `短信重置路径不要求旧密`() {
        val account = UserAccount.register(ACCOUNT_ID, "13800000000", credential)
        account.pullPendingEvents()

        account.changeCredential(newCredential("reset"), CredentialChangeSource.SMS_RESET)

        assertEquals(
            CredentialChangeSource.SMS_RESET,
            (account.pendingEvents.single() as CredentialChangedEvt).changedBy,
        )
    }

    @Test
    fun `新口令与当前口令相同时拒绝改密`() {
        val account = UserAccount.register(ACCOUNT_ID, "13800000000", credential)
        assertFailsWith<InvariantViolationException> {
            account.changeCredential(credential, CredentialChangeSource.SELF_VERIFY, oldCredentialMatched = true)
        }
    }

    @Test
    fun `禁用账号不能变更凭据`() {
        val account = UserAccount.register(ACCOUNT_ID, "13800000000", credential)
        account.changeStatus(disabled = true, operatorId = OPERATOR_ID, reason = "违规")
        account.pullPendingEvents()

        assertFailsWith<InvariantViolationException> {
            account.changeCredential(newCredential("new"), CredentialChangeSource.SMS_RESET)
        }
    }

    @Test
    fun `禁用与恢复产生 E5 且重复设置同一状态被拒绝`() {
        val account = UserAccount.register(ACCOUNT_ID, "13800000000", credential)
        account.pullPendingEvents()

        account.changeStatus(disabled = true, operatorId = OPERATOR_ID, reason = "违规")
        val disabled = account.pendingEvents.single() as AccountStatusChangedEvt
        assertEquals(true, disabled.disabled)
        assertEquals(OPERATOR_ID, disabled.operatorId, "操作者账号 id 必须原样进事件")
        assertEquals("违规", disabled.reason)

        // 幂等性刻意不做：重复禁用是调用方错误（或并发重放），静默成功会让审计流丢信号
        assertFailsWith<InvariantViolationException> { account.changeStatus(disabled = true) }
    }

    @Test
    fun `从持久化重建不产生事件`() {
        val account = UserAccount.rehydrate(
            accountId = ACCOUNT_ID,
            phone = "13800000000",
            email = "a@b.com",
            credential = credential,
            phoneVerified = true,
            disabled = true,
            registeredAt = Instant.parse("2026-09-16T08:00:00Z"),
            version = 3,
        )

        assertTrue(account.pendingEvents.isEmpty(), "重建不是业务事实，不得产生事件")
        assertEquals(3, account.version)
    }

    private companion object {

        /** 账号 id 是 `bigint` 主键（原来是字符串），用例里取一个普通的正整数编号。 */
        const val ACCOUNT_ID = 1001L

        /**
         * 操作者账号 id（平台运营）。
         *
         * 它也是 `bigint`，因此原先的占位值 `"ops-1"` 不再成立；这里用一个普通编号，
         * 断言的是"操作者被原样带进事件"这条性质，而不是某个特定的编号规则。
         */
        const val OPERATOR_ID = 9001L
    }
}
