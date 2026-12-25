package com.kmpc.kmp3

import com.kmpc.identityaccess.application.role.DefineRoleHandler
import com.kmpc.kmp3.support.AttendanceRegressionWorld
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import javax.sql.DataSource
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.MockMvc
import tools.jackson.databind.ObjectMapper

// 显式创建独立浏览器验收现场；每次新增租户，不按名称清理既有数据。
@SpringBootTest
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named = "ATTENDANCE_REGRESSION_SEED", matches = "true")
class AttendanceRegressionSeed {
    @Autowired private lateinit var mockMvc: MockMvc
    @Autowired private lateinit var dataSource: DataSource
    @Autowired private lateinit var defineRoleHandler: DefineRoleHandler
    @Autowired private lateinit var mapper: ObjectMapper

    @Test
    fun `创建浏览器专项验收夹具`() {
        val password = requireNotNull(System.getenv("ATTENDANCE_ACCEPTANCE_PASSWORD")) {
            "必须通过 ATTENDANCE_ACCEPTANCE_PASSWORD 提供本次验收口令"
        }
        require(password.length >= 12) { "验收口令至少 12 位" }
        val output = Path.of("build", "attendance-acceptance-fixture.local.json").toAbsolutePath()
        require(!Files.exists(output)) { "夹具文件已存在，请先移走旧文件以保留现场记录" }
        val world = AttendanceRegressionWorld(mockMvc, dataSource, defineRoleHandler).provision(password)
        Files.createDirectories(output.parent)
        Files.createFile(output, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
        Files.writeString(output, mapper.writeValueAsString(world.fixtureInfo()))
        println("[ATTENDANCE-ACCEPTANCE] 夹具已写入 $output（不含口令和令牌）")
    }

    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun acceptanceSequence(registry: DynamicPropertyRegistry) {
            registry.add("kmpc.tenant.sequence.counter-name") { "platform-tenant:tenant-id-attendance-acceptance" }
            registry.add("kmpc.tenant.sequence.start-code") { 9_090_001L }
            registry.add("kmpc.tenant.sequence.max-code") { 9_099_999L }
        }
    }
}
