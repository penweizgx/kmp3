package com.kmpc.identityaccess.application.account

import com.kmpc.identityaccess.application.PhoneAlreadyRegisteredException
import com.kmpc.identityaccess.testsupport.IdentityAccessTestBase
import com.kmpc.identityaccess.testsupport.IdentityEventTypes
import com.kmpc.platform.testing.TestTenants
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals

/**
 * 并发注册同一手机号：唯一索引是唯一真正的并发保证。
 *
 * 处理器的"手机号已存在"预检查只能挡住串行重复；两个请求同时通过预检查时，
 * 只有数据库的唯一索引（`uk_p_account_phone`）能裁决。本用例用真实并发线程验证：
 * - 恰好一个成功；
 * - 其余全部得到**语义化**的 [PhoneAlreadyRegisteredException]（而不是裸的
 *   `DataIntegrityViolationException`）——这要求仓储在写入后立即 flush，
 *   把冲突暴露在调用点而不是提交点；
 * - 库里只留下一行账号、一条 E1 事件（失败的事务不得留下半成品）。
 *
 * E1 在认证模型切换后是**平台事件**（账号是平台级对象、注册没有租户语境），
 * 因此断言的是 `p_outbox_event`，且租户发件箱必须一条都没有。
 */
class AccountRegistrationConcurrencyIT : IdentityAccessTestBase() {

    @Test
    fun `并发注册同一手机号只有一个成功且失败方得到语义化错误`() {
        val threads = 4
        val start = CountDownLatch(1)
        val successes = AtomicInteger()
        val semanticFailures = AtomicInteger()
        val unexpected = java.util.Collections.synchronizedList(mutableListOf<Throwable>())
        val pool = Executors.newFixedThreadPool(threads)

        try {
            val futures = (1..threads).map {
                pool.submit {
                    start.await()
                    try {
                        register(DEFAULT_PHONE)
                        successes.incrementAndGet()
                    } catch (exception: PhoneAlreadyRegisteredException) {
                        semanticFailures.incrementAndGet()
                    } catch (exception: Throwable) {
                        unexpected.add(exception)
                    }
                }
            }
            start.countDown()
            futures.forEach { it.get(60, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }

        assertEquals(emptyList(), unexpected.map { "${it::class.simpleName}: ${it.message}" })
        assertEquals(1, successes.get(), "唯一索引必须只放行一个注册")
        assertEquals(threads - 1, semanticFailures.get(), "并发冲突必须翻译成手机号已占用的语义")
        assertEquals(1, countRows("p_account", "phone = '$DEFAULT_PHONE'"))
        assertEquals(1, platformOutboxCount(IdentityEventTypes.ACCOUNT_REGISTERED))
        assertEquals(
            0,
            outboxCount(TestTenants.IDENTITY_A, IdentityEventTypes.ACCOUNT_REGISTERED),
            "账号事件不得写进租户发件箱（写错通道会让事件只被某一个租户看到）",
        )
    }
}
