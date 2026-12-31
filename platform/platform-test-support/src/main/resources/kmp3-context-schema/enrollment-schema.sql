-- ═══════════════════════════════════════════════════════════════════════════════
-- enrollment 模版表 DDL（Phase 3.1：2026-10-10 学生档案与班级归属；2026-10-15 家长联系人）
-- ═══════════════════════════════════════════════════════════════════════════════
--
-- 四张**租户级**表（前缀 `t_`，不含租户后缀）：
--   t_student              学籍（学生在这所学校的存在：姓名 / 性别 / 出生日期 / ACTIVE|LEFT）
--   t_clazz_membership     班级归属（单一有效时间轴：validFrom 必填 / validTo 可空 = 开放）
--   t_guardian_contact     家长联系人（方案 A：一行 = 一个学生的联系人事实；家长身份 = 联系电话）
--   t_enrollment_command   enrollment 的命令幂等记录（Q2 裁决：自有表，不跨域借 org 的表）
--
-- 使用方式（ADR-0001 / ADR-0004）：
--   1. 模版表由本脚本创建，接受 `spring.jpa.hibernate.ddl-auto=validate` 的启动期校验——
--      **列类型与实体映射必须严格一致**，任何漂移都会在 EntityManagerFactory 初始化时失败；
--   2. 租户分表用 `CREATE TABLE ... LIKE t_student` 克隆（与生产租户开通同一条路径）；
--   3. 模版表在运行时**必须始终为空**（测试基座会断言）。
--
-- 编号规则（见 `StudentNumbering` / `MembershipNumbering` / `GuardianNumbering`）：
--   学生 id = 租户 id(7) + 学生序号(5) = 12 位，计数器 `enrollment:student:<tenantId>`；
--   归属 id = **同形状**（12 位），计数器 `enrollment:membership:<tenantId>`；
--   联系人 id = **同形状**（12 位），计数器 `enrollment:guardian:<tenantId>`——三支刻意分开，
--   因为兜底水位来自不同的表（见 `MySqlMembershipNumberSequence` / `MySqlGuardianNumberSequence` 的 KDoc）。
--   **刻意不引入"学籍号"**（Q11 裁决）：那是面向家长的对外编号，与内部主键是两件事。
--
-- `status` 只有两态（`ACTIVE` / `LEFT`）：v4 刻意没有 `PLANNED` / `GRADUATED` / 复学，
-- 也没有"登记态 / 未分班"（Q10 裁决）。LEFT 是**终止态**，但**不冻结档案更正**（Q7 裁决：
-- `LEFT` 冻结归属与状态迁移，不含姓名/性别/出生日期的更正，EC7 在 S5 交付）。
-- ═══════════════════════════════════════════════════════════════════════════════

-- ── 学籍 ──────────────────────────────────────────────────────────────────────
--
-- ## `tenant_id` 为什么物理冗余
--
-- 表级隔离下"哪个租户"已经由**表名后缀**（`t_student_9000801`）表达，`studentId` 里也含租户号。
-- 仍然保留这一列：分片串了租户是表级隔离最严重的事故，而它在这一列上**肉眼可见**
-- （`select tenant_id, id from t_student_9000801 where id < 10000000` 一眼就能看出），
-- 也让审计不必反解 id。同 staffing 的 `t_employee`。
--
-- ## 索引
--
-- - `idx_student_status`：列表默认只查 `status = 'ACTIVE'`（E1 的缺省视图）；
-- - `idx_student_name_birth`：EC1 的"命中既有 LEFT 学籍"提示按 `(name, birth_date)` 等值查。
--   ⚠️ 它**不服务** `keyword` 模糊搜索（`LIKE '%x%'` 用不上索引）：那是接受的代价，
--   学生数是单个学校的规模（千级），关键字搜索走全表扫描在这个量级是可解释的；
--   真到了要优化的规模，正确的做法是加全文索引或搜索服务，而不是给 `LIKE` 硬凑索引。
CREATE TABLE IF NOT EXISTS t_student
(
    campus_id         BIGINT       NULL,
    id             BIGINT       NOT NULL COMMENT '学生 id（编号：租户 id(7) + 学生序号(5) = 12 位）',
    tenant_id      BIGINT       NOT NULL COMMENT '归属租户（表级隔离下物理冗余，用于不变量可读与审计）',
    name           VARCHAR(50)  NOT NULL COMMENT '姓名（已去除首尾空白，非空；同名同生日合法，不做唯一键）',
    gender         VARCHAR(32)  NULL COMMENT '性别：自由文本，NULL = 未填（不是"未知"这个取值）',
    birth_date     DATE         NULL COMMENT '出生日期；NULL = 未填（不可晚于建档时的业务今天）',
    status         VARCHAR(16)  NOT NULL COMMENT 'ACTIVE 在读 / LEFT 已离校（终止态，不冻结档案更正）',
    opt_created_at  BIGINT       NOT NULL COMMENT '记录首次插入数据库的时间戳',
    opt_modified_at BIGINT       NOT NULL COMMENT '数据最新修改时间戳',
    opt_version     INT          NOT NULL DEFAULT 0 COMMENT '数据修改的版本号',
    opt_deleted     BIGINT       NOT NULL DEFAULT 0 COMMENT '逻辑删除标记：0 未删除，已删除存该行 id',
    PRIMARY KEY (id),
    KEY idx_student_status (status),
    KEY idx_student_campus_status (campus_id, status, id),
    KEY idx_student_name_birth (name, birth_date)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT 'enrollment 学籍（模版表，租户分表 = 本表 + _<tenantId>）';

-- ── 班级归属 ──────────────────────────────────────────────────────────────────
--
-- ## 为什么是"单一有效时间轴"而不是状态列
--
-- 归属**没有 `status` 列**：开放还是结束，由 `valid_to` 是不是 `NULL` 表达。
-- 加一个 `ACTIVE`/`ENDED` 列会立刻产生"两个真相"（`status='ACTIVE'` 而 `valid_to` 已填），
-- 而它们迟早会不一致；读侧的正确性来源是**派生**，不是存储：
--
--     有效(归属, d) = valid_from <= d AND (valid_to IS NULL OR d <= valid_to)
--                     AND d <= 班级生效结束日
--
-- "班级生效结束日"来自 org-structure 的学期（`endTermId` 对应的 `to_date`），
-- **本表不存**、也不许本上下文直读 `t_clazz*`（架构守卫 `EnrollmentIsolationRulesTest`）。
-- 这条派生公式是 S0 端口补强的依据：结班守卫必须问"closeDate 当天还有没有有效归属"。
--
-- ## 列与守卫的对应
--
-- - `membership_type`：`PRIMARY` 时段不得重叠；`AUXILIARY` 可与主班并行，但同班不得重复重叠；
-- - `grade_override`：**只是携带**（契约写"仅展示、不参与派生"）。任何守卫都不得读它——
--   年级/展示名一律由读模型按学期与在读期派生；
-- - `source_command_id`：命令幂等键的字符串形式。幂等**本身**由 `t_enrollment_command` 保证，
--   这一列用于"某条归属是哪次命令写的"这类排查（所以**不建唯一键**：同一命令重放不会写第二行，
--   而补录/迁移场景允许一行由运维脚本写入、`sourceCommandId` 为空串）。
--
-- ## 为什么没有唯一键、也没有外键
--
-- 见 `ClazzMembershipEntity` 的 KDoc：MySQL 没有区间排他约束，"不重叠"落不到唯一键上；
-- `student_id`/`clazz_id` 是跨聚合、跨上下文的软引用（引用有效性由端口查询保证）。
--
-- ## CHECK 约束是**行内**不变量（不变量 ①）
--
-- `valid_to IS NULL OR valid_from <= valid_to` 只约束单行，MySQL 8.0.16+ 支持，且已实测
-- `CREATE TABLE ... LIKE` **会连 CHECK 一起克隆**（分表与模版语义一致，不会一边有一边没有）。
-- 区间重叠（不变量 ②）则**刻意不做**：那是跨行约束，唯一键与生成列都表达不了（Q3 裁决），
-- 只能靠应用层校验 + 同一学生归属行的加锁串行化 + 真库并发用例（见 `MembershipIntegrationTest`）。
CREATE TABLE IF NOT EXISTS t_clazz_membership
(
    id                BIGINT       NOT NULL COMMENT '归属 id（编号：租户 id(7) + 归属序号(5) = 12 位）',
    tenant_id         BIGINT       NOT NULL COMMENT '归属租户（表级隔离下物理冗余，用于不变量可读与审计）',
    student_id        BIGINT       NOT NULL COMMENT '学生 id（软引用，无外键）',
    clazz_id          BIGINT       NOT NULL COMMENT '班级 id（跨上下文软引用，无外键；班级事实一律经 ClazzQueryPort 取）',
    membership_type   VARCHAR(16)  NOT NULL COMMENT 'PRIMARY 主班 / AUXILIARY 辅助班（显式传入，不推导）',
    valid_from        DATE         NOT NULL COMMENT '生效日（含）',
    valid_to          DATE         NULL COMMENT '结束日（含）；NULL = 仍然开放（开放/闭合不另设状态列）',
    grade_override    VARCHAR(32)  NULL COMMENT '展示用年级覆盖值；仅携带，任何守卫不得读',
    source_command_id VARCHAR(36)  NOT NULL COMMENT '写入本行的命令 commandId（排查用，不建唯一键）',
    transferred_from_membership_id BIGINT NULL COMMENT '真实调班的来源归属，旧行不推断回填',
    opt_created_at  BIGINT       NOT NULL COMMENT '记录首次插入数据库的时间戳',
    opt_modified_at BIGINT       NOT NULL COMMENT '数据最新修改时间戳',
    opt_version     INT          NOT NULL DEFAULT 0 COMMENT '数据修改的版本号',
    opt_deleted     BIGINT       NOT NULL DEFAULT 0 COMMENT '逻辑删除标记：0 未删除，已删除存该行 id',
    PRIMARY KEY (id),
    KEY idx_membership_student_from (student_id, valid_from),
    KEY idx_membership_clazz_to (clazz_id, valid_to),
    KEY idx_membership_source_command (source_command_id),
    CONSTRAINT ck_clazz_membership_range CHECK (valid_to IS NULL OR valid_from <= valid_to)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT 'enrollment 班级归属（模版表，租户分表 = 本表 + _<tenantId>）';

-- ── 家长联系人（方案 A，2026-10-15）────────────────────────────────────────────
--
-- ## 一行 = 一个学生的联系人事实（没有"家长"实体）
--
-- 2026-10-14 裁决（`GUARDIAN-PLAN.md` §4.1）：**家长身份 = 联系电话**。同一个号码挂到
-- 多胞胎/兄弟姐妹上，"这个家长有几个孩子"于是由读侧按 `phone` 聚合得出——本表**不存**
-- 家长 id、也不做跨学生的唯一性。代价是同一家长的信息按学生各存一份（改号要逐条改），
-- 换来的是"维护一个学生的联系人"永远只落在一张表上、不需要跨聚合事务。
--
-- ## 唯一性与索引
--
-- - `uk_guardian_contact_student_phone (student_id, phone, opt_deleted)`：唯一性范围是
--   **同一学生 + 同一联系电话**（R4），不是电话号码全局唯一（N3 的多胞胎/兄弟姐妹就是
--   同号码挂多个学生）。第三列 `opt_deleted` 是逻辑删除的既有口径（见 `OptAuditedEntity`）：
--   未删除行该列为 `0`，已删除行存自己的 id，于是"一条有效 + 任意多条同号码的历史墓碑"
--   表达得出来——删除后**允许重录同号码**（D8 裁决），否则唯一键会把重录挡在门外。
-- - `idx_guardian_contact_phone (phone)`：端点 61 的反查（**精确**匹配，R10）与
--   "这个号码一共关联了几个学生"。⚠️ 与学生的 `idx_student_name_birth` 不同，这里**必须**
--   走索引：反查是全库范围的检索，而学生的姓名模糊搜索只有一个学校的规模（见 `t_student`）。
--
-- ## CHECK 约束是**行内**不变量（电话格式）
--
-- `phone REGEXP '^1[3-9][0-9]{9}$'`（MySQL 8.0.16+）：2026-10-15 在 MySQL 8.0.19 上实测——
-- 可建、写入非法值报 `ERROR 3819 Check constraint ... is violated`，且 `CREATE TABLE ... LIKE`
-- **会连 CHECK 一起克隆**（租户分表与模版语义一致）。它是应用层 `GuardianPhone` 的**技术兜底**：
-- 正常路径由聚合拒绝（`400 + 90001`），走到这里说明有人绕过命令处理器直接写库。
--
-- ## 为什么没有外键
--
-- `student_id` 是跨聚合的软引用（引用有效性由 `StudentRepository` 查询保证），
-- 与 `t_clazz_membership.student_id` / `clazz_id` 同一取舍（见该表的说明）。
CREATE TABLE IF NOT EXISTS t_guardian_contact
(
    id             BIGINT       NOT NULL COMMENT '联系人 id（编号：租户 id(7) + 联系人序号(5) = 12 位）',
    tenant_id      BIGINT       NOT NULL COMMENT '归属租户（表级隔离下物理冗余，用于不变量可读与审计）',
    student_id     BIGINT       NOT NULL COMMENT '学生 id（软引用，无外键）',
    name           VARCHAR(50)  NULL COMMENT '姓名（已去首尾空白；NULL = 未填，不是"未知"这个取值）',
    phone          VARCHAR(11)  NOT NULL COMMENT '联系电话（严格 11 位手机号，已去首尾空白；家长身份就是它）',
    relation       VARCHAR(16)  NULL COMMENT '与孩子的关系（自由文本：爸爸/妈妈/爷爷/外婆/继母…；NULL = 未填）',
    opt_created_at  BIGINT       NOT NULL COMMENT '记录首次插入数据库的时间戳',
    opt_modified_at BIGINT       NOT NULL COMMENT '数据最新修改时间戳',
    opt_version     INT          NOT NULL DEFAULT 0 COMMENT '数据修改的版本号',
    opt_deleted     BIGINT       NOT NULL DEFAULT 0 COMMENT '逻辑删除标记：0 未删除，已删除存该行 id',
    PRIMARY KEY (id),
    UNIQUE KEY uk_guardian_contact_student_phone (student_id, phone, opt_deleted),
    KEY idx_guardian_contact_phone (phone),
    CONSTRAINT ck_guardian_contact_phone CHECK (phone REGEXP '^1[3-9][0-9]{9}$')
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT 'enrollment 家长联系人（模版表，租户分表 = 本表 + _<tenantId>）';

-- ── 命令幂等记录 ──────────────────────────────────────────────────────────────
--
-- 形状与 `org-schema.sql` 的 `t_clazz_command` **逐列一致**（Q2 裁决），差异只在表名与
-- 命令名语义空间（`EC*_*`）。为什么要独立一张表而不是复用 org 的：
-- 幂等记录是"某条命令执行过一次"的凭据，命令名是**域内**语义（`EC1_REGISTER_STUDENT`）；
-- 共表会让两个上下文的行混在一起、谁来清理谁的记录也说不清。
--
-- `RESERVED` 行在业务事务内插入并 `flush`（让并发重入撞 `id` 唯一键 ⇒ `90011`），
-- `COMPLETED` 才允许复用首次结果。`event_types` 用 JSON 而不是关联表：回执只按
-- `commandId` 整取，从不按事件类型反查。
CREATE TABLE IF NOT EXISTS t_enrollment_command
(
    campus_id         BIGINT       NULL,
    id                BINARY(16)   NOT NULL COMMENT 'commandId（UUID 主键，由调用方提供）',
    tenant_id         BIGINT       NOT NULL COMMENT '归属租户',
    command_name      VARCHAR(80)  NOT NULL COMMENT '命令名（EC1_REGISTER_STUDENT …）',
    command_status    VARCHAR(16)  NOT NULL COMMENT 'RESERVED 处理中 / COMPLETED 已完成',
    aggregate_id      VARCHAR(64)  NULL COMMENT '首次执行的聚合 id（RESERVED 时为 NULL）',
    aggregate_version BIGINT       NULL COMMENT '首次执行的聚合版本（RESERVED 时为 NULL）',
    event_types       JSON         NOT NULL COMMENT '首次执行产出的事件类型名清单',
    trace_id          VARCHAR(64)  NULL COMMENT '调用方链路号（排障用，不参与判定）',
    requested_at      DATETIME(6)  NOT NULL COMMENT '命令受理时间（由调用方给出）',
    opt_created_at  BIGINT       NOT NULL COMMENT '记录首次插入数据库的时间戳',
    opt_modified_at BIGINT       NOT NULL COMMENT '数据最新修改时间戳',
    opt_version     INT          NOT NULL DEFAULT 0 COMMENT '数据修改的版本号',
    opt_deleted     BIGINT       NOT NULL DEFAULT 0 COMMENT '逻辑删除标记：0 未删除，已删除存该行 id',
    PRIMARY KEY (id),
    UNIQUE KEY uk_enrollment_command_tenant_id (tenant_id, id),
    KEY idx_enrollment_command_status_requested (command_status, requested_at)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT 'enrollment 命令幂等记录（模版表，租户分表 = 本表 + _<tenantId>）';
CREATE TABLE IF NOT EXISTS t_admission (
    id BIGINT PRIMARY KEY,
    campus_id BIGINT NOT NULL,
    registered_on DATE NOT NULL,
    registered_at DATETIME(6) NOT NULL,
    registered_by BIGINT NOT NULL,
    registered_by_name VARCHAR(150) NOT NULL,
    stage VARCHAR(16) NOT NULL,
    stage_changed_at DATETIME(6) NOT NULL,
    phone VARCHAR(32) NOT NULL,
    phone_key VARCHAR(16) NOT NULL,
    age_years INT NOT NULL,
    age_months INT NULL,
    age_base_month INT NOT NULL,
    birth_month VARCHAR(7) NULL,
    nickname VARCHAR(50) NULL,
    relation VARCHAR(30) NULL,
    area VARCHAR(100) NULL,
    student_id BIGINT NULL,
    enrolled_at DATETIME(6) NULL,
    opt_created_at BIGINT NOT NULL,
    opt_modified_at BIGINT NOT NULL,
    opt_version INT NOT NULL DEFAULT 0,
    opt_deleted BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT ck_admission_stage CHECK (stage IN ('PHONE','VISIT','INTENT','LOST','ENROLLED')),
    CONSTRAINT ck_admission_link CHECK ((stage = 'ENROLLED') = (student_id IS NOT NULL)),
    CONSTRAINT ck_admission_age CHECK (age_years BETWEEN 0 AND 120 AND (age_months IS NULL OR age_months BETWEEN 0 AND 11)),
    KEY ix_admission_registration (campus_id, registered_at, id),
    KEY ix_admission_stage (campus_id, stage, registered_at, id),
    KEY ix_admission_phone (phone_key, campus_id, id),
    KEY ix_admission_age (campus_id, age_base_month, id),
    KEY ix_admission_student (campus_id, student_id, id)
) ENGINE = InnoDB;

CREATE TABLE IF NOT EXISTS t_admission_note (
    id BIGINT PRIMARY KEY,
    admission_id BIGINT NOT NULL,
    created_by BIGINT NOT NULL,
    created_by_name VARCHAR(150) NOT NULL,
    created_at DATETIME(6) NOT NULL,
    body VARCHAR(1000) NOT NULL,
    edited_by BIGINT NULL,
    edited_by_name VARCHAR(150) NULL,
    edited_at DATETIME(6) NULL,
    opt_created_at BIGINT NOT NULL,
    opt_modified_at BIGINT NOT NULL,
    opt_version INT NOT NULL DEFAULT 0,
    opt_deleted BIGINT NOT NULL DEFAULT 0,
    KEY ix_admission_note_created (admission_id, created_at, id)
) ENGINE = InnoDB;

CREATE TABLE IF NOT EXISTS t_admission_stage_log (
    event_id CHAR(36) PRIMARY KEY,
    admission_id BIGINT NOT NULL,
    admission_version INT NOT NULL,
    from_stage VARCHAR(16) NULL,
    to_stage VARCHAR(16) NOT NULL,
    operator_id BIGINT NOT NULL,
    occurred_at DATETIME(6) NOT NULL,
    UNIQUE KEY uk_admission_stage_version (admission_id, admission_version)
) ENGINE = InnoDB;

CREATE TABLE IF NOT EXISTS t_admission_command (
    command_id CHAR(36) PRIMARY KEY,
    operator_id BIGINT NOT NULL,
    request_digest CHAR(64) NOT NULL,
    result_json JSON NULL
) ENGINE = InnoDB;

CREATE TABLE IF NOT EXISTS t_enrollment_clazz_rev (
    id BIGINT NOT NULL,
    clazz_id BIGINT NOT NULL,
    revision BIGINT NOT NULL DEFAULT 0,
    PRIMARY KEY (id),
    UNIQUE KEY uk_enrollment_clazz_rev (clazz_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = 'enrollment 班级考勤来源修订锚点';

-- 存量测试库兼容（同 V006__student_campus.sql，可重复执行）。
SET @student_ddl = IF(EXISTS(SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE()
    AND table_name='t_student' AND column_name='campus_id'), 'SELECT 1',
    'ALTER TABLE t_student ADD campus_id BIGINT NULL, ADD INDEX idx_student_campus_status (campus_id,status,id)');
PREPARE stmt FROM @student_ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @command_ddl = IF(EXISTS(SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE()
    AND table_name='t_enrollment_command' AND column_name='campus_id'), 'SELECT 1',
    'ALTER TABLE t_enrollment_command ADD campus_id BIGINT NULL');
PREPARE stmt FROM @command_ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;
