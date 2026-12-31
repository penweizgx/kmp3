package com.kmpc.platform.testing

import java.sql.Connection
import java.sql.DriverManager
import javax.sql.DataSource

/**
 * 真实 MySQL 测试库的表生命周期工具（**测试专用**）。
 *
 * 统一承担三件事，避免各模块各写一套 DDL/清理逻辑：
 * - 克隆租户分表：`CREATE TABLE ... LIKE <模版表>`。这与生产"租户开通时按模版建分表"是同一条路径，
 *   因此模版表 DDL（`outbox-schema.sql` 等）是唯一的表结构事实来源。
 * - 清空数据（`DELETE` 而不是 `TRUNCATE`：后者是 DDL、会隐式提交，与 `@Transactional` 测试冲突）。
 * - 断言**模版表必须始终为空**：表级隔离下，模版表只用于 `ddl-auto=validate` 与克隆，
 *   任何漏改写的写入都会落进模版表——这条断言把"漏改写"重新变成显式失败，
 *   补上"模版表存在"带来的安全网损失（见 ADR-0004）。
 */
object MySqlTestSupport {

    /** 按模板克隆租户分表（幂等）。 */
    fun ensureTenantClones(dataSource: DataSource, template: String, tenantIds: List<Long>) {
        ensureTenantClones(dataSource, listOf(template), tenantIds)
    }

    /**
     * 按模版表批量克隆租户分表（`CREATE TABLE IF NOT EXISTS <模版>_<租户> LIKE <模版>`）。
     *
     * 与生产"租户开通时按模版建分表"是同一条路径；`IF NOT EXISTS` 保证可重复执行。
     */
    fun ensureTenantClones(dataSource: DataSource, templates: List<String>, tenantIds: List<Long>) {
        dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                for (template in templates) {
                    for (tenantId in tenantIds) {
                        statement.execute("CREATE TABLE IF NOT EXISTS ${template}_$tenantId LIKE $template")
                    }
                }
            }
        }
    }

    /**
     * 清空若干表（测试间隔离）。
     *
     * 用 `DELETE` 而不是 `TRUNCATE`：MySQL 的 `TRUNCATE` 是 DDL，会**隐式提交**当前事务，
     * 与被 `@Transactional` 管理、靠回滚收尾的测试类冲突（表现为事务边界错乱、残留数据）。
     * 测试数据量极小，`DELETE` 的代价可以忽略。
     */
    fun deleteAll(dataSource: DataSource, tables: List<String>) {
        if (tables.isEmpty()) return
        dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                for (table in tables) statement.execute("DELETE FROM $table")
            }
        }
    }

    /**
     * 测试账号手机号的**保留号段**前缀（见 AGENTS.md 的"测试数据一律使用保留号段"）。
     *
     * 与测试租户 id / 短码占 `9xxxxx` 是同一个道理：开发库就是测试库（ADR-0004），
     * 测试的取号必须落在别人不会用的号段上。
     */
    const val TEST_PHONE_PREFIX = 1399999L

    /**
     * 只清空**测试账号**（保留号段 `1399999xxxx` 的行），而不是整张 `p_account`。
     *
     * `p_account` 是**平台表**（手机号全局唯一），而开发库与测试库是同一个库：
     * 无差别 `DELETE FROM p_account` 会把手工注册的演示/开发账号一起删掉——真实发生过两次，
     * 现象是演示账号"莫名登录不上"，报"手机号或口令不正确"，排查半天才想到是测试清场干的。
     * 账号是**业务数据**（不像测试分表那样天然属于测试），所以按保留号段收窄删除范围。
     *
     * 需要彻底清场的场合（例如目录被旧版本写脏）用 `purgeTestSchema`，那是显式的破坏性操作。
     */
    fun deleteTestAccounts(dataSource: DataSource) {
        execute(dataSource, "DELETE FROM p_account WHERE phone LIKE '$TEST_PHONE_PREFIX%'")
    }

    /**
     * 清空**测试账号**的平台授权行（`p_platform_operator`，2026-10-04 平台管理员）。
     *
     * ## 为什么必须收窄，而且必须在删账号**之前**调用
     *
     * 与 [deleteTestAccounts] 同一个道理：`p_platform_operator` 是**平台表**、库是共享的，
     * 无差别 `DELETE FROM p_platform_operator` 会把开发库里手工登记的平台管理员授权一起删掉
     * ——现象是"运维账号突然没有任何平台能力"，而且从代码里完全看不出是谁删的
     * （`p_employee_account_link` 被整表删过一回，教训已记录在本类的 KDoc 里）。
     *
     * 收窄方式：**先按保留号段查出测试账号 id，再按 account_id 删授权**。
     * 必须在删账号之前调用，理由有两条：
     * 1. 账号被删后这个子查询就查不到任何 id，"授权没有被清"这件事会静默发生
     *    （下一轮测试里那条残留授权仍然生效，而它指向一个不存在的账号——查询时"看起来没问题"）；
     * 2. 授权行**没有**外键级联（平台表刻意不建 FK：跨上下文删除会互相卡住）。
     */
    fun deleteTestPlatformOperators(dataSource: DataSource) {
        execute(
            dataSource,
            "DELETE FROM p_platform_operator WHERE account_id IN " +
                "(SELECT id FROM p_account WHERE phone LIKE '$TEST_PHONE_PREFIX%')",
        )
    }

    /**
     * 清空**测试租户**的组织编号计数器（`p_seq_counter` 里 `org-structure:*` 的行）。
     *
     * 为什么要清：组织编号（单位序号 / 下级序号）是"从 1 开始、按租户/单位自增"的，
     * 计数器一旦留在库里，下一次测试运行的校区 id 就从 `00003` 起——
     * id 不再可复现会让"两个上下文写同一批测试租户分表"时的残留行更难看懂
     * （`OrgStructureApiTest` 的 KDoc 记录过同类踩坑）。
     *
     * 删除范围按**测试租户 id** 收窄（不是 `LIKE 'org-structure:%'`）：
     * `p_seq_counter` 是平台表、开发库就是测试库，无差别删除会动到手工演示租户的计数器。
     */
    fun deleteOrgSequences(dataSource: DataSource, tenantIds: Collection<Long>) {
        if (tenantIds.isEmpty()) return
        tenantIds.forEach { tenantId ->
            execute(
                dataSource,
                "DELETE FROM p_seq_counter WHERE name = 'org-structure:unit:$tenantId' " +
                    "OR name LIKE 'org-structure:sub:$tenantId:%'",
            )
        }
    }

    /**
     * 删除 staffing 的员工序号计数器（测试间清场用）。
     *
     * 与 [deleteOrgSequences] 同一理由：计数器不清，下一次运行的员工 id 会从上次的号继续涨，
     * 断言里出现的 `租户 id + 00001` 就不可复现（而"管理员是 1 号员工"正是端到端要断言的事实）。
     */
    fun deleteStaffingSequences(dataSource: DataSource, tenantIds: Collection<Long>) {
        if (tenantIds.isEmpty()) return
        tenantIds.forEach { tenantId ->
            execute(
                dataSource,
                "DELETE FROM p_seq_counter WHERE name = 'staffing:employee:$tenantId'",
            )
        }
    }

    /**
     * 删除 enrollment 的序号计数器（学生、班级归属、家长联系人三支；测试间清场用）。
     *
     * 与 [deleteStaffingSequences] 同一理由：计数器不清，下一次运行的学生 id 会从上次的号
     * 继续涨，断言里出现的 `租户 id + 00001` 就不可复现。删除范围按**测试租户 id** 收窄
     * （`p_seq_counter` 是平台表，库是共享的）。
     *
     * 三支都要清：S2 起归属有自己的计数器（`enrollment:membership:<tenantId>`），
     * S2 家长联系人切片起又多一支（`enrollment:guardian:<tenantId>`）；只清其中一支会让
     * 另两支的 id 在两次运行之间漂移（同一张表却断言出不同的 id）。
     */
    fun deleteEnrollmentSequences(dataSource: DataSource, tenantIds: Collection<Long>) {
        if (tenantIds.isEmpty()) return
        tenantIds.forEach { tenantId ->
            execute(
                dataSource,
                "DELETE FROM p_seq_counter WHERE name IN " +
                    "('enrollment:student:$tenantId', 'enrollment:membership:$tenantId', " +
                    "'enrollment:guardian:$tenantId')",
            )
        }
    }

    /**
     * 清空**测试租户**的员工-账号关联行（`p_employee_account_link` 是平台表，库是共享的）。
     *
     * 与 [deleteStaffingSequences] / [deleteTestAccounts] 同一个道理：清理范围必须按
     * **测试专属标识**（这里是 `tenant_id` 落在 staffing 的测试租户号段内）收窄，
     * 而不是按表收窄——平台表是共享的，按表收窄等于删别人的数据。
     *
     * 2026-09-20 实测踩到：staffing 的两个集成用例曾直接整表 `DELETE`，跑一轮就把开发库里
     * 另一个租户的关联行删光了（现象："演示账号能登录、却进不了任何租户"，且不可恢复）。
     * 回归守卫见 `StaffingIntegrationTest.清场只删测试租户的关联行，不动同库其他租户的关联`。
     */
    fun deleteStaffingLinks(dataSource: DataSource, tenantIds: Collection<Long>) {
        if (tenantIds.isEmpty()) return
        execute(
            dataSource,
            "DELETE FROM p_employee_account_link WHERE tenant_id IN (${quoted(tenantIds)})",
        )
    }

    /** 某批租户的关联行数（断言用：整表计数会被同库其他租户的行污染）。 */
    fun countStaffingLinks(dataSource: DataSource, tenantIds: Collection<Long>): Long =
        count(dataSource, "p_employee_account_link", "tenant_id IN (${quoted(tenantIds)})")

    /**
     * 把 id 列表拼成 SQL 的 `IN` 字面量（只用于测试专属常量，不来自外部输入）。
     *
     * 数字 id **不加引号**：主键现在是 `bigint`，写成 `'9000101'` 会让 MySQL 在列上做隐式转换
     * （用不上索引，且与"类型一致"的库规约相悖）。字符串值仍加引号。
     */
    private fun quoted(values: Collection<*>): String =
        values.joinToString(", ") { value -> if (value is Number) "$value" else "'$value'" }

    /** 删除若干表（清理任务与套件收尾用）。 */
    fun dropTables(dataSource: DataSource, tables: List<String>) {
        if (tables.isEmpty()) return
        dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                for (table in tables) statement.execute("DROP TABLE IF EXISTS $table")
            }
        }
    }

    /**
     * 断言模版表为空。
     *
     * 模版表在测试中**只读**：一旦有行，说明某条 SQL 绕过了租户改写（或改写出错），
     * 直接失败并指出是哪张表，比后续断言"分表行数不符"更容易定位。
     */
    fun assertTemplatesEmpty(dataSource: DataSource, templates: List<String>) {
        val leaked = templates.filter { count(dataSource, it) > 0 }
        if (leaked.isNotEmpty()) {
            throw AssertionError(
                "模版表必须始终为空，但以下表有数据：$leaked。" +
                    "通常意味着某条 SQL 漏过了租户改写（或改写未生效），请检查 DruidTenantStatementInspector 是否生效。",
            )
        }
    }

    /** 按表统计行数。 */
    fun count(dataSource: DataSource, table: String, where: String = "1 = 1"): Long =
        dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT COUNT(*) FROM $table WHERE $where").use { rs ->
                    rs.next()
                    rs.getLong(1)
                }
            }
        }

    /** 查询单列字符串。 */
    fun queryStrings(dataSource: DataSource, sql: String): List<String> =
        dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(sql).use { rs ->
                    buildList {
                        while (rs.next()) add(rs.getString(1))
                    }
                }
            }
        }

    /** 直接执行 SQL（无参数）。 */
    fun execute(dataSource: DataSource, sql: String) {
        dataSource.connection.use { connection ->
            connection.createStatement().use { statement -> statement.execute(sql) }
        }
    }

    /**
     * 带参数执行更新语句。
     *
     * 只用于**非时间列**（状态、重试次数等）。时间列请走 Hibernate/JPQL：
     * `Instant` 的绑定时区语义由 `hibernate.jdbc.time_zone` 决定，
     * 裸驱动的 `setObject(Instant)` 与之可能相差一个时区偏移，断言会失真。
     */
    fun execute(dataSource: DataSource, sql: String, vararg params: Any?) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(sql).use { statement ->
                params.forEachIndexed { index, param -> statement.setObject(index + 1, param) }
                statement.executeUpdate()
            }
        }
    }

    /** 按环境变量/默认值打开连接（清理任务等 Spring 上下文之外的场景使用）。 */
    fun openConnection(): Connection = DriverManager.getConnection(
        TestDatabase.url(),
        TestDatabase.username(),
        TestDatabase.password(),
    )
}

/**
 * 测试库连接参数。
 *
 * 默认值与 `app/kmp3-app/src/main/resources/application.properties` 的**开发配置完全一致**：
 * 开发与测试连同一个真实 MySQL（决策：不再使用 H2），环境变量也复用同一组
 * （`DB_URL` / `DB_USERNAME` / `DB_PASSWORD`），切换目标库时开发与测试一起切换。
 */
object TestDatabase {

    fun url(): String = System.getenv("DB_URL")
        ?: "jdbc:mysql://127.0.0.1:3306/kmp5?useUnicode=true&characterEncoding=utf8" +
        "&serverTimezone=Asia/Shanghai&useSSL=false&allowPublicKeyRetrieval=true"

    fun username(): String = System.getenv("DB_USERNAME") ?: "kmp5"

    fun password(): String = System.getenv("DB_PASSWORD") ?: "123456"
}

/**
 * 测试租户编号与涉及的表名（单一事实来源）。
 *
 * **刻意占用 9xxxxxx 号段（7 位）**：测试库就是开发库（同一个 `kmp5`），
 * 只有把测试租户与真实/开发租户编号隔开，测试的分表才不会与开发数据撞名或被误清。
 *
 * ## 号段地图（2026-09 口径：租户 id = 7 位数字编号，1000001 起）
 *
 * | 用途 | 号段 | 说明 |
 * | --- | --- | --- |
 * | 静态测试租户（本对象） | `9000101`~`9000602` | 预先克隆分表、验证路由与隔离 |
 * | platform-tenant 模块的入驻编号 | `9001001`~`90001999` | `p_seq_counter` 行 `platform-tenant:tenant-id-test` |
 * | app 端到端 IT 的入驻编号 | `9100001`~`9199999` | `p_seq_counter` 行 `platform-tenant:tenant-id-app-it` |
 *
 * 三者**必须互不相交**：入驻会为租户编号自动克隆一整套分表，
 * 与静态租户号段复用会让两种用例互相 DROP 掉对方的表（随机红灯，原因极难定位）。
 * 旧约定（6 位 `9xxxxx`）随"租户 id 改为 7 位编号、废弃 6 位短码"一起废弃。
 */
object TestTenants {

    /** platform-outbox 测试租户 A。 */
    const val OUTBOX_A = 9000101L

    /** platform-outbox 测试租户 B。 */
    const val OUTBOX_B = 9000102L

    /** platform-persistence 测试租户 A。 */
    const val PERSISTENCE_A = 9000201L

    /** platform-persistence 测试租户 B。 */
    const val PERSISTENCE_B = 9000202L

    /** JPA/Kotlin 映射探针测试租户（Phase 0.5）。 */
    const val MAPPING_A = 9000301L

    // ── 限界上下文的测试租户（Phase 0.7 起，每上下文两个）────────────────────
    // 每上下文两个而不是一个：跨租户隔离（"A 租户看不到 B 租户的数据"）必须能用
    // 一条用例直接断言，否则表级隔离的核心保证没有测试守着。

    /** platform-tenant（平台级表 `p_`，但仍需要租户上下文来建分表与验证路由）。 */
    const val PLATFORM_TENANT_A = 9000401L
    const val PLATFORM_TENANT_B = 9000402L

    /** org-structure。 */
    const val ORG_A = 9000501L
    const val ORG_B = 9000502L

    /** identity-access。 */
    const val IDENTITY_A = 9000601L
    const val IDENTITY_B = 9000602L

    /** staffing（员工与员工-账号关联）。 */
    const val STAFFING_A = 9000701L
    const val STAFFING_B = 9000702L

    /** enrollment（学籍与班级归属，Phase 3.1）。 */
    const val ENROLLMENT_A = 9000801L
    const val ENROLLMENT_B = 9000802L

    /** attendance（日认定持久化）。 */
    const val ATTENDANCE_A = 9000901L
    const val ATTENDANCE_B = 9000902L
}

/** 测试涉及的表名：模版表、平台表与测试租户分表。 */
object TestTables {

    const val TENANT_OUTBOX_TEMPLATE = "t_outbox_event"
    const val TENANT_CONSUMED_TEMPLATE = "t_consumed_event"
    const val PLATFORM_OUTBOX = "p_outbox_event"
    const val PLATFORM_CONSUMED = "p_consumed_event"
    const val TENANT_HINT = "p_outbox_tenant_hint"
    const val PROBE_FINANCE_BILL_TEMPLATE = "t_probe_finance_bill"
    const val PROBE_PLATFORM_ACCOUNT = "p_probe_account"

    /** JPA/Kotlin 映射探针模版表（Phase 0.5）。 */
    val MAPPING_TEMPLATES = listOf(
        "t_map_course",
        "t_map_invoice",
        "t_map_student",
        "t_map_student_tag",
        "t_map_form_schema",
        "t_map_schedule",
        "t_map_lesson",
        "t_map_video_lesson",
        "t_map_timeline",
        "t_map_seq_counter",
        "t_map_val_probe",
        "t_map_noarg_probe",
        "t_map_opt_audit",
    )

    /** 需要被克隆成租户分表的模版表（`t_` 范围；`p_` 平台表永不克隆）。 */
    val OUTBOX_TENANT_TEMPLATES = listOf(TENANT_OUTBOX_TEMPLATE, TENANT_CONSUMED_TEMPLATE)

    /** platform-outbox 的平台表。 */
    val OUTBOX_PLATFORM_TABLES = listOf(PLATFORM_OUTBOX, PLATFORM_CONSUMED, TENANT_HINT)

    /** platform-persistence 的模版表（`t_probe_finance_bill` 属租户范围，`p_probe_account` 属平台范围）。 */
    val PERSISTENCE_TEMPLATES = listOf(PROBE_FINANCE_BILL_TEMPLATE, PROBE_PLATFORM_ACCOUNT)

    /**
     * 探针表（Probe）：只为验证映射/路由行为而存在，**不是业务表**。
     *
     * 命名纪律（Phase 0.7 立）：探针表必须带 `probe` 或 `_map_` 标记。
     * 这条纪律来自一次真实事故——persistence 的探针表原本叫 `p_account`，
     * 而 identity-access 的真实账号表也叫 `p_account`：两个脚本在同一个库里
     * `CREATE TABLE IF NOT EXISTS` 互相覆盖，另一侧随后在 `ddl-auto=validate`
     * 阶段因缺列而启动失败（现象是"某个模块莫名变红，改无关代码也一样"）。
     * **规范名字留给真实业务表**，探针表退到 `p_probe_account` / `t_probe_finance_bill`。
     * 由 `SchemaTableNameUniquenessTest` 守着。
     */
    val PROBE_TABLES = listOf(PROBE_FINANCE_BILL_TEMPLATE, PROBE_PLATFORM_ACCOUNT) + MAPPING_TEMPLATES

    // ── 限界上下文的模版表（Phase 0.7 起）───────────────────────────────────

    /**
     * platform-tenant 的表：**全部是平台级** `p_` 表。
     *
     * 入驻发生在"这个租户还不存在"的时刻，因此记录租户本身的表不可能有租户后缀——
     * 给它们加后缀语义上自相矛盾，也就永远不会有 `p_tenant_<id>` 这种表。
     * 它们是被 `TenantContext.runWithoutRouting` / 平台通道访问的例外通道（ADR-0001）。
     */
    val PLATFORM_TENANT_TABLES = listOf("p_tenant", "p_onboarding_case", "p_seq_counter")

    /**
     * org-structure 的模版表（租户级 `t_` 表，按租户克隆分表）。
     *
     * V4 班级模型切换（2026-09）后的清单：`t_clazz_group` / `t_clazz_period` **已退役**
     * （班级周期那套"班级自带时间轴"的模型被否定，时间容器改为学期），幂等命令表由
     * `t_clazz_v3_command` **改名为 `t_clazz_command`**（表与列原样保留，改名由
     * `scripts/migrate-clazz-v4.sh` 负责）。这张清单必须与 `org-schema.sql` 逐字一致：
     * 克隆分表时用的是 `CREATE TABLE ... LIKE t_xxx`，清单里留一张已删的表会让
     * `ensureTenantClones` 直接失败。
     */
    val ORG_TEMPLATES = listOf(
        "t_calendar_guard",
        "t_campus_calendar_day",
        "t_campus_calendar_preview",
        "t_campus_calendar_audit",
        "t_org_node",
        "t_clazz",
        "t_calendar",
        "t_academic_term",
        "t_clazz_command",
    )

    /** org-structure 的平台级国家日历表，不随租户克隆。 */
    val ORG_PLATFORM_TABLES = listOf(
        "p_national_calendar_publication_preview",
        "p_national_calendar_publication_audit",
        "p_national_calendar_draft_audit",
        "p_national_calendar_day",
        "p_national_calendar_year",
        "p_national_calendar_guard",
    )

    /**
     * identity-access 的表。
     *
     * - `p_account` 是**平台级**：手机号全局唯一，一个账号可进入多个租户的工作空间；
     *   放进租户分表会让同一个人在每个租户各有一份账号，跨租户身份无法收敛；
     * - `p_resource` 是平台级的**权限码目录**（代码定义、启动时登记），供角色引用校验与后台展示；
     * - `p_role_template` + `p_role_template_resource` + `p_role_template_retained` 是平台级的
     *   **角色模板注册表**（2026-10-03）：模板是"出厂定义"，一张表服务全部租户，
     *   因此**永不克隆**成租户分表（这也是它必须是 `p_` 前缀的原因：改写器只给 `t_` 加后缀）；
     * - `p_platform_operator` 是平台级的**平台授权表**（2026-10-04 平台管理员）：
     *   "他是不是平台管理员"必须能在任何租户之外回答（登录、平台级请求），因此不能进租户分表。
     *   ⚠️ 它在**常规**清场里不整表删（与 `p_account` 同理：库里可能有手工登记的运维账号），
     *   请用 [deleteTestPlatformOperators]，它按测试账号号段收窄；
     * - `t_role` / `t_role_resource` 是租户级：角色 `code` 在 `(tenantId, code)` 内唯一，
     *   平台内置角色按租户各复制一份，租户可自建角色（蓝图 Role 不变量）。
     *   `t_role_resource` 是 `t_role` 的 `@ElementCollection` 集合表，必须与宿主同前缀（ADR-0005）。
     */
    val IDENTITY_PLATFORM_TABLES = listOf(
        "p_account",
        "p_resource",
        "p_role_template",
        "p_role_template_resource",
        "p_role_template_retained",
        "p_platform_operator",
    )

    val IDENTITY_TEMPLATES = listOf("t_role", "t_role_resource")

    /**
     * staffing 的表。
     *
     * - `t_employee` + 三个集合表（`t_employee_department` / `t_employee_teaching` / `t_employee_role`）
     *   是**租户级**：员工是租户的业务数据，按租户分表；
     * - `p_employee_account_link` 是**平台级**：它必须回答"这个账号能进哪些租户"，
     *   而这个问题在登录时（还没有租户上下文）就要回答，跨租户查分表在表级隔离下无法表达。
     *
     * ⚠️ 2026-09-22：集合表 `t_employee_clazz` 已被 `t_employee_teaching` 取代
     * （任教段要带类型与起止日期，两列装不下）。旧名不再出现在任何清单里——
     * 它只存在于旧库，由 `scripts/migrate-entity-keys.sh` 的 `RENAME` 迁移掉。
     */
    val STAFFING_PLATFORM_TABLES = listOf("p_employee_account_link")

    val STAFFING_TEMPLATES = listOf(
        "t_employee",
        "t_employee_department",
        "t_employee_teaching",
        "t_employee_role",
    )

    /**
     * enrollment 的模版表（Phase 3.1 三张 + 2026-10-15 家长联系人一张）。
     *
     * 四张都是**租户级** `t_` 表：学籍、班级归属、家长联系人与命令幂等记录都属于
     * "某个学校的业务数据"，没有一张需要跨租户回答的问题（对照 `p_employee_account_link`：
     * 那类问题必须在还没有租户上下文时就能回答，因此是平台表）。
     *
     * ⚠️ 本清单必须与 `enrollment-schema.sql` 逐字一致：`ensureTenantClones` 用
     * `CREATE TABLE ... LIKE t_xxx` 克隆分表，清单里留一张不存在的表会直接失败。
     * 3.1 的三张表至此定型（S3~S5 不新增表）；第四张 `t_guardian_contact` 由
     * `docs/ddd-modeling-v4/enrollment/GUARDIAN-PLAN.md` §8 交付。将来加表时这里与
     * `enrollment-schema.sql` 必须同片更新（`SchemaTemplateConsistencyTest` 只守
     * "实体 → 模版"一个方向）。
     */
    val ENROLLMENT_TEMPLATES = listOf(
        "t_student",
        "t_clazz_membership",
        "t_guardian_contact",
        "t_enrollment_command",
        "t_enrollment_clazz_rev",
    )

    val ATTENDANCE_TEMPLATES = listOf(
        "t_attendance_day", "t_attendance_day_audit", "t_attendance_command", "t_attendance_student_month",
        "t_leave_application", "t_effective_leave", "t_effective_leave_coverage",
        "t_attendance_student_month_snapshot", "t_attendance_unlock_request",
        "t_attendance_class_report", "t_attendance_class_report_version", "t_attendance_report_schedule_run",
    )

    /** platform-outbox 测试租户编号。 */
    fun outboxTenantIds(): List<Long> = listOf(TestTenants.OUTBOX_A, TestTenants.OUTBOX_B)

    /** platform-persistence 测试租户编号。 */
    fun persistenceTenantIds(): List<Long> = listOf(TestTenants.PERSISTENCE_A, TestTenants.PERSISTENCE_B)

    /** JPA/Kotlin 映射探针测试租户编号。 */
    fun mappingTenantIds(): List<Long> = listOf(TestTenants.MAPPING_A)

    /** platform-tenant 测试租户编号。 */
    fun platformTenantTenantIds(): List<Long> =
        listOf(TestTenants.PLATFORM_TENANT_A, TestTenants.PLATFORM_TENANT_B)

    /** org-structure 测试租户编号。 */
    fun orgTenantIds(): List<Long> = listOf(TestTenants.ORG_A, TestTenants.ORG_B)

    /** identity-access 测试租户编号。 */
    fun identityTenantIds(): List<Long> = listOf(TestTenants.IDENTITY_A, TestTenants.IDENTITY_B)

    /** staffing 测试租户编号。 */
    fun staffingTenantIds(): List<Long> = listOf(TestTenants.STAFFING_A, TestTenants.STAFFING_B)

    /** enrollment 测试租户编号。 */
    fun enrollmentTenantIds(): List<Long> = listOf(TestTenants.ENROLLMENT_A, TestTenants.ENROLLMENT_B)

    fun attendanceTenantIds(): List<Long> = listOf(TestTenants.ATTENDANCE_A, TestTenants.ATTENDANCE_B)

    /** platform-tenant 测试用到的全部表（全是平台表，没有租户分表）。 */
    fun platformTenantAllTables(): List<String> = PLATFORM_TENANT_TABLES

    /** org-structure 测试用到的全部表（模版表 + 两个租户的分表）。 */
    fun orgAllTables(): List<String> = templatesWithClones(ORG_TEMPLATES, orgTenantIds())

    /**
     * identity-access 测试用到的全部表（含**平台表** `p_account` / `p_resource`）。
     *
     * 只适合"彻底清场"这类显式的破坏性操作：`p_account` 里是**业务数据**（手工演示/开发账号也在同一张表里），
     * 测试间的清场必须用 [deleteTestAccounts] 按保留号段收窄，见它的 KDoc。
     */
    fun identityAllTables(): List<String> =
        templatesWithClones(IDENTITY_TEMPLATES, identityTenantIds()) + IDENTITY_PLATFORM_TABLES

    /** identity-access 的**租户分表**（测试间清场用：分表天然属于测试租户 9xxxxx 号段）。 */
    fun identityTenantTables(): List<String> =
        templatesWithClones(IDENTITY_TEMPLATES, identityTenantIds())

    /**
     * staffing 的**租户分表**（测试间清场用）。
     *
     * ⚠️ 这里刻意**不含** `p_employee_account_link`：它是平台表、与手工演示/开发数据同表，
     * 整表 `DELETE` 会把**别人的关联行**删掉——现象是"演示账号能登录、却进不了任何租户"，
     * 而且不可恢复（关联是业务行，不像发件箱那样可重放）。清平台表请用
     * [deleteStaffingLinks]，它按**测试租户 id** 收窄。
     *
     * 2026-09-20 实测踩到：本仓库的 staffing 集成用例跑一轮，就把当时开发库里另一个租户的
     * 关联行删光了（`staffingAllTables()` 当时把平台表也列在里面，两个用例直接整表清）。
     */
    fun staffingTenantTables(): List<String> =
        templatesWithClones(STAFFING_TEMPLATES, staffingTenantIds())

    /**
     * enrollment 的模版表 + 两个测试租户的分表（测试间清场用）。
     *
     * 本上下文没有平台表：两张表都在租户分表里，清场不会碰到同库其他租户的数据。
     */
    fun enrollmentAllTables(): List<String> =
        templatesWithClones(ENROLLMENT_TEMPLATES, enrollmentTenantIds())


    /**
     * JPA/Kotlin 映射探针测试用到的全部表。
     *
     * 映射探针关心的不是多租户隔离（那是既有用例的职责），因此只开一个测试租户，
     * 避免往开发库里塞进成倍的克隆表。
     */
    fun mappingAllTables(): List<String> =
        MAPPING_TEMPLATES.flatMap { withClones(it, mappingTenantIds()) }

    /** platform-outbox 测试用到的全部表（模版表 + 租户分表 + 平台表），用于清理与断言。 */
    fun outboxAllTables(): List<String> =
        OUTBOX_TENANT_TEMPLATES.flatMap { withClones(it, outboxTenantIds()) } + OUTBOX_PLATFORM_TABLES

    /**
     * platform-persistence 测试用到的全部表。
     *
     * 只有 `t_` 模版表有租户分表；`p_probe_account` 是平台全局表，绝不能加租户后缀
     * （否则就是"平台表被误按租户分开"，正是表级隔离要避免的事）。
     */
    fun persistenceAllTables(): List<String> =
        withClones(PROBE_FINANCE_BILL_TEMPLATE, persistenceTenantIds()) + PROBE_PLATFORM_ACCOUNT

    /** 由清理任务删除的租户分表（模版表保留，供 validate 与后续克隆使用）。 */
    fun allTenantClones(): List<String> =
        OUTBOX_TENANT_TEMPLATES.flatMap { template -> outboxTenantIds().map { "${template}_$it" } } +
            persistenceTenantIds().map { "${PROBE_FINANCE_BILL_TEMPLATE}_$it" } +
            MAPPING_TEMPLATES.flatMap { template -> mappingTenantIds().map { "${template}_$it" } } +
            ORG_TEMPLATES.flatMap { template -> orgTenantIds().map { "${template}_$it" } } +
            IDENTITY_TEMPLATES.flatMap { template -> identityTenantIds().map { "${template}_$it" } } +
            STAFFING_TEMPLATES.flatMap { template -> staffingTenantIds().map { "${template}_$it" } } +
            ENROLLMENT_TEMPLATES.flatMap { template -> enrollmentTenantIds().map { "${template}_$it" } } +
            ATTENDANCE_TEMPLATES.flatMap { template -> attendanceTenantIds().map { "${template}_$it" } }

    /** 模版表 + 其租户分表。 */
    private fun withClones(template: String, tenantIds: List<Long>): List<String> =
        templatesWithClones(listOf(template), tenantIds)

    /**
     * 模版表 + 其在给定测试租户下的分表（通用组合）。
     *
     * Phase 0.7 起三个限界上下文并行开发，各自的表集合在此集中登记（ADR-0004 的
     * 「模版表与表名单一事实来源」），避免每个上下文的测试各写一份表名导致漂移：
     * `purgeTestSchema` 需要知道**全部**租户分表，散落在各模块里就会漏清。
     */
    fun templatesWithClones(templates: List<String>, tenantIds: List<Long>): List<String> =
        templates.flatMap { template -> listOf(template) + tenantIds.map { "${template}_$it" } }

    /**
     * 判断表名是否是**测试租户的分表**（`t_<任意>_<9xxxxxx>`）。
     *
     * 供 `purgeTestSchema` 找出"动态分配 id"留下的分表——入驻流程会自己生成租户编号
     * （测试里从 `9001001`/`9100001` 起递增），这些编号无法预先登记；漏了它们，
     * 测试中途失败就会在库里留下永久的垃圾表。
     *
     * **判据为什么是"7 位且以 9 开头"**（2026-09 口径修订）：
     * - 测试租户按 [TestTenants] 的约定固定占 `9xxxxxx`；
     * - 真实租户编号是 7 位且从 `1000001` 起（[com.kmpc.platformtenant.domain.port.TenantIdSequencePort]），
     *   首位是 `1`~`9`——**`9xxxxxx` 这段被刻意留给测试**，生产号段要走到 900 万租户才可能碰到它，
     *   而那时应当先换号段方案（见该端口的 KDoc）。
     *
     * 旧判据是"6 位且以 9 开头"（对应已废弃的 6 位短码 + 雪花 id 方案），
     * 随"租户 id 改为 7 位编号、废弃短码"一起更新——**这条判据会 DROP TABLE**，
     * 所以它有独立单测（`TestTenantCloneNamingTest`），改口径时必须先改那里的断言。
     */
    fun isTestTenantClone(tableName: String): Boolean {
        if (!tableName.startsWith(DruidTenantPrefix)) return false
        val suffix = tableName.substringAfterLast('_', missingDelimiterValue = "")
        return suffix.length == TEST_TENANT_ID_LENGTH && suffix.all { it.isDigit() } &&
            suffix.startsWith(TEST_TENANT_ID_PREFIX)
    }

    /** 租户逻辑表前缀（与 `platform-persistence` 的改写器保持一致）。 */
    private const val DruidTenantPrefix = "t_"

    /** 测试租户编号的长度（`9xxxxxx`）。 */
    private const val TEST_TENANT_ID_LENGTH = 7

    /** 测试租户编号的首位数字（与生产编号的起始段 `1xxxxxx` 区分开）。 */
    private const val TEST_TENANT_ID_PREFIX = "9"
}
