package com.kmpc.attendance.it

import com.kmpc.attendance.api.AttendanceQueryAutoConfiguration
import com.kmpc.attendance.application.command.*
import com.kmpc.attendance.domain.recognition.*
import com.kmpc.attendance.infrastructure.persistence.*
import com.kmpc.contracts.port.CampusTimeZoneQueryPort
import com.kmpc.platform.outbox.OutboxRecorder
import com.kmpc.platform.outbox.codec.JacksonOutboxEventCodec
import com.kmpc.platform.persistence.tenant.TenantContext
import com.kmpc.platform.persistence.tenant.TenantTableRegistry
import com.kmpc.platform.testing.MySqlTestSupport
import com.kmpc.platform.testing.TestTables
import com.kmpc.platform.testing.TestTenants
import jakarta.persistence.EntityManager
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import java.io.File
import java.net.URI
import java.util.concurrent.TimeUnit
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import javax.sql.DataSource
import kotlin.test.*
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.persistence.autoconfigure.EntityScan
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate

@SpringBootTest(classes = [DayAttendancePersistenceIT.TestApplication::class])
class DayAttendancePersistenceIT {
    @SpringBootApplication(exclude = [AttendanceQueryAutoConfiguration::class])
    @EntityScan("com.kmpc")
    class TestApplication {
        @Bean fun ids(): com.kmpc.platform.domain.id.IdGenerator = com.kmpc.platform.domain.id.SnowflakeIdGenerator(23)
        @Bean fun clock(): Clock = Clock.systemUTC()
        @Bean fun timeZones(): CampusTimeZoneQueryPort = CampusTimeZoneQueryPort { ZoneId.of("Asia/Shanghai") }
    }

    @Autowired private lateinit var source: DataSource
    @Autowired private lateinit var manager: EntityManager
    @Autowired private lateinit var transactions: PlatformTransactionManager
    @Autowired private lateinit var outbox: OutboxRecorder
    @Autowired private lateinit var codec: JacksonOutboxEventCodec
    @Autowired private lateinit var registry: TenantTableRegistry
    @Autowired private lateinit var context: ApplicationContext
    @Value("\${spring.datasource.url}") private lateinit var databaseUrl: String
    @Value("\${spring.datasource.username}") private lateinit var databaseUser: String
    @Value("\${spring.datasource.password}") private lateinit var databasePassword: String

    private val tenant = TestTenants.ATTENDANCE_A
    private val tenants = TestTables.attendanceTenantIds()
    private val templates = TestTables.ATTENDANCE_TEMPLATES + TestTables.OUTBOX_TENANT_TEMPLATES
    private val shards get() = templates.flatMap { table -> tenants.map { "${table}_$it" } }
    private val key = DayAttendanceKey(201, 301, LocalDate.of(2026, 11, 25))
    private val attribution = DayAttendanceAttribution(401, 501)
    private val time = Instant.parse("2026-11-25T02:03:04Z")
    private val writer get() = JpaDayAttendanceUnitOfWork(manager, outbox, transactions)

    @BeforeEach
    fun prepare() {
        MySqlTestSupport.ensureTenantClones(source, templates, tenants)
        MySqlTestSupport.deleteAll(source, shards)
        cleanHints()
    }

    @AfterEach
    fun clean() {
        TenantContext.clear()
        MySqlTestSupport.assertTemplatesEmpty(source, templates)
        MySqlTestSupport.deleteAll(source, shards)
        cleanHints()
    }

    @Test
    fun `新租户发现考勤模板且写提交器没有自动装配`() {
        assertTrue(registry.tenantLogicalTables().containsAll(TestTables.ATTENDANCE_TEMPLATES))
        assertTrue(context.getBeanNamesForType(com.kmpc.attendance.application.command.DayAttendanceCommandService::class.java).isEmpty())
        MySqlTestSupport.ensureTenantClones(source, registry.tenantLogicalTables().filter { it in templates }, tenants)
    }

    @Test
    fun `存量迁移补缺失分表且重复执行保留业务数据`() {
        val sign = input()
        TenantContext.runWith(tenant) { writer.commit(sign) { changed(sign) } }
        val other = TestTenants.ATTENDANCE_B
        source.connection.use { connection -> connection.createStatement().use { statement ->
            TestTables.ATTENDANCE_TEMPLATES.forEach { statement.execute("DROP TABLE ${it}_$other") }
        } }
        runMigration(other, true)
        assertEquals(0L, source.connection.use { connection -> connection.createStatement().use { statement ->
            statement.executeQuery("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='t_attendance_day_$other'")
                .use { result -> result.next(); result.getLong(1) }
        } })
        runMigration(other, false)
        runMigration(other, false)
        assertEquals(0L, count("t_attendance_day_$other"))
        assertCounts(1, 1, 1, 1)
    }

    @Test
    fun `日事实审计回执及发件箱一起保存并能真实解码`() = TenantContext.runWith(tenant) {
        val input = input().copy(remark = "正常到校")
        val receipt = writer.commit(input) { changed(input) }
        assertEquals(0L, receipt.version)
        assertCounts(1, 1, 1, 1)
        TransactionTemplate(transactions).execute {
            val audit = assertNotNull(manager.find(DayAttendanceAuditEntity::class.java, receipt.eventId))
            assertEquals(receipt.version, audit.savedVersion)
            val payload = assertNotNull(audit.eventPayload)
            assertEquals(input.remark, payload.after?.remark)
            assertNull(payload.before)
            val encoded = codec.encode(payload)
            assertEquals(payload, codec.decode(encoded.eventType, encoded.payload))
            val row = source.connection.use { connection -> connection.createStatement().use { statement ->
                statement.executeQuery("SELECT event_type, payload FROM t_outbox_event_$tenant").use { result ->
                    assertTrue(result.next()); result.getString(1) to result.getString(2)
                }
            } }
            assertEquals(payload, codec.decode(row.first, row.second))
        }
    }

    @Test
    fun `取消保留日身份并推进版本且过期聚合无法覆盖`() = TenantContext.runWith(tenant) {
        val sign = input()
        val first = writer.commit(sign) { changed(sign) }
        val stale = load()
        val cancel = input().copy(action = DayAttendanceAction.CANCEL, expectedVersion = first.version, reason = "登记错误")
        val second = writer.commit(cancel) { changed(cancel, load()) }
        assertEquals(first.attendanceId, second.attendanceId)
        assertEquals(1L, second.version)
        assertNull(load().current)
        val correct = input().copy(action = DayAttendanceAction.CORRECT, expectedVersion = first.version, reason = "修正")
        assertFailsWith<AttendancePersistenceConflict> { writer.commit(correct) { changed(correct, stale) } }
        assertCounts(1, 2, 2, 2)
    }

    @Test
    fun `同命令重放返回首次回执而异参拒绝且不再次调用变化`() = TenantContext.runWith(tenant) {
        val sign = input()
        val first = writer.commit(sign) { changed(sign) }
        assertEquals(first, writer.commit(sign) { error("重放不可执行业务") })
        assertFailsWith<AttendanceCommandInputConflict> { writer.commit(sign.copy(reason = "新原因")) { error("异参不可执行业务") } }
        assertCounts(1, 1, 1, 1)
    }

    @Test
    fun `首次重复写被业务唯一键和版本检查挡住`() = TenantContext.runWith(tenant) {
        val sign = input()
        writer.commit(sign) { changed(sign) }
        val other = input()
        assertFailsWith<AttendancePersistenceConflict> { writer.commit(other) { changed(other, attendanceId = 1002) } }
        assertCounts(1, 1, 1, 1)
    }

    @Test
    fun `并发首次提交只产生一次事实且失败者重试得到首次回执`() {
        val sign = input()
        val ready = CountDownLatch(2)
        val release = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val futures = (1..2).map {
                pool.submit<Result<DayAttendanceWriteReceipt>> {
                    TenantContext.runWith(tenant) {
                        runCatching {
                            writer.commit(sign) {
                                ready.countDown()
                                check(release.await(10, TimeUnit.SECONDS))
                                changed(sign)
                            }
                        }
                    }
                }
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS))
            release.countDown()
            val results = futures.map { it.get(20, TimeUnit.SECONDS) }
            assertEquals(1, results.count { it.isSuccess })
            assertIs<AttendancePersistenceConflict>(results.single { it.isFailure }.exceptionOrNull())
            val first = results.single { it.isSuccess }.getOrThrow()
            TenantContext.runWith(tenant) {
                assertEquals(first, writer.commit(sign) { error("重试不可再次生成事实") })
            }
            assertCounts(1, 1, 1, 1)
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    fun `发件箱写后失败回滚全部事实并允许原命令重试`() = TenantContext.runWith(tenant) {
        val sign = input()
        val failing = JpaDayAttendanceUnitOfWork(manager, object : OutboxRecorder {
            override fun record(events: List<com.kmpc.platform.domain.DomainEvent>) {
                outbox.record(events)
                manager.flush()
                error("模拟发件箱后续失败")
            }
        }, transactions)
        assertFailsWith<IllegalStateException> { failing.commit(sign) { changed(sign) } }
        assertCounts(0, 0, 0, 0)
        writer.commit(sign) { changed(sign) }
        assertCounts(1, 1, 1, 1)
    }

    @Test
    fun `租户隔离同命令同业务键可各自保存且上下文错配不落库`() {
        val sign = input()
        TenantContext.runWith(tenant) { writer.commit(sign) { changed(sign) } }
        TenantContext.runWith(TestTenants.ATTENDANCE_B) {
            assertNull(context.getBean(JpaDayAttendanceRepository::class.java).find(key))
            assertFailsWith<IllegalArgumentException> { writer.commit(sign) { error("错租户不可执行业务") } }
            val own = sign.copy(tenantId = TestTenants.ATTENDANCE_B)
            writer.commit(own) { changed(own) }
        }
        assertEquals(1L, count("t_attendance_day_${TestTenants.ATTENDANCE_B}"))
        assertCounts(1, 1, 1, 1)
    }

    @Test
    fun `事件目标与命令目标不一致时整单拒绝`() = TenantContext.runWith(tenant) {
        val sign = input()
        assertFailsWith<IllegalArgumentException> {
            writer.commit(sign) { changed(sign, actualAttribution = attribution.copy(clazzId = 402)) }
        }
        assertFailsWith<IllegalArgumentException> {
            writer.commit(sign) { changed(sign, eventTenant = TestTenants.ATTENDANCE_B) }
        }
        assertCounts(0, 0, 0, 0)
    }

    private fun input() = DayAttendanceWriteInput(UUID.randomUUID(), tenant, 101, key, attribution.clazzId, DayAttendanceAction.SIGN_IN)

    private fun changed(
        input: DayAttendanceWriteInput, existing: DayAttendance? = null, attendanceId: Long = 1001,
        actualAttribution: DayAttendanceAttribution = attribution, eventTenant: Long = input.tenantId,
    ): DayAttendance {
        val day = existing ?: DayAttendance.start(attendanceId, eventTenant, key, actualAttribution)
        val change = DayAttendanceChangeContext(actualAttribution, input.actorId, input.commandId, time, input.relatedLeaveApplicationId)
        when (input.action) {
            DayAttendanceAction.SIGN_IN -> day.signIn(change, input.remark)
            DayAttendanceAction.SUPPLEMENT -> day.supplement(change, input.remark, input.reason)
            DayAttendanceAction.CANCEL -> day.cancel(change, input.reason)
            DayAttendanceAction.CORRECT -> day.correct(change, input.remark, requireNotNull(input.reason))
            else -> error("本切片不接请假写入")
        }
        return day
    }

    private fun load(): DayAttendance = requireNotNull(TransactionTemplate(transactions).execute {
        context.getBean(JpaDayAttendanceRepository::class.java).find(key)
    })

    private fun assertCounts(day: Long, audit: Long, commands: Long, events: Long) {
        listOf("t_attendance_day" to day, "t_attendance_day_audit" to audit, "t_attendance_command" to commands, "t_outbox_event" to events)
            .forEach { (table, expected) -> assertEquals(expected, count("${table}_$tenant"), table) }
    }

    private fun count(table: String): Long = source.connection.use { connection -> connection.createStatement().use { statement ->
        statement.executeQuery("SELECT COUNT(*) FROM $table").use { result -> result.next(); result.getLong(1) }
    } }

    private fun cleanHints() = source.connection.use { connection -> connection.createStatement().use { statement ->
        statement.executeUpdate("DELETE FROM p_outbox_tenant_hint WHERE tenant_id IN (${tenants.joinToString(",")})")
    } }

    private fun runMigration(target: Long, dryRun: Boolean) {
        var root = File(System.getProperty("user.dir")).absoluteFile
        while (!File(root, "settings.gradle.kts").isFile) root = requireNotNull(root.parentFile)
        val arguments = mutableListOf("bash", File(root, "scripts/migrate-attendance.sh").absolutePath, "--tenants=$target")
        if (dryRun) arguments += "--dry-run"
        val uri = URI(databaseUrl.removePrefix("jdbc:"))
        val process = ProcessBuilder(arguments).redirectErrorStream(true).apply {
            environment().putAll(mapOf(
                "DB_HOST" to uri.host, "DB_PORT" to (if (uri.port < 0) 3306 else uri.port).toString(),
                "DB_NAME" to uri.path.removePrefix("/"), "DB_USERNAME" to databaseUser, "DB_PASSWORD" to databasePassword,
            ))
        }.start()
        assertTrue(process.waitFor(30, TimeUnit.SECONDS), "迁移脚本超时")
        assertEquals(0, process.exitValue(), process.inputStream.bufferedReader().readText())
    }
}
