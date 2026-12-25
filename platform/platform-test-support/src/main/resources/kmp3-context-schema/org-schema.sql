-- ═══════════════════════════════════════════════════════════════════════════════
-- org-structure 模版表 DDL（Phase 0.7.3；班级模型 2026-09-29 切到 v4 单层模型）
-- ═══════════════════════════════════════════════════════════════════════════════
--
-- 五张**租户级**表（前缀 `t_`，不含租户后缀）：
--   t_org_node      组织节点（HQ 总部 / CAMPUS 校区 / DEPARTMENT 部门，单表 + 类型列；校区学段保留列 + 扩展配置 JSON）
--   t_clazz         班级（v4 单层模型：长期唯一身份 + 类型 + 学期引用，**不存任何日期**）
--   t_calendar      工作日历行（GLOBAL 全局模板 与 CAMPUS 校区覆盖**同一张表**，用 scope 列区分）
--   t_academic_term 学期（唯一时间容器：升级型 / 自由型；班级只引用它，不自带日期）
--   t_clazz_command 班级命令幂等记录（原 `t_clazz_v3_command` 改名保留）
--
-- 使用方式（ADR-0001 / ADR-0004）：
--   1. 模版表由本脚本创建，接受 `spring.jpa.hibernate.ddl-auto=validate` 的启动期校验——
--      **列类型与实体映射必须严格一致**，任何漂移都会在 EntityManagerFactory 初始化时失败；
--   2. 租户分表用 `CREATE TABLE ... LIKE t_org_node` 克隆（与生产租户开通同一条路径）；
--   3. 模版表在运行时**必须始终为空**（测试基座会断言），任何写入都说明某条 SQL 漏过了租户改写。
--
-- 规范纪律（`TestTables` 的 KDoc 记录过一次真实事故）：
-- **规范名字留给真实业务表**，探针表必须带 `probe` 或 `_map_` 标记。
-- 本文件里的五个名字就是真实业务表名，其他模块不得再用。
--
-- 为什么"单表 org_node + 类型列"（与 V1 的 JOINED 三表 `t_org`/`t_org_campus`/`t_org_department` 相比）：
-- 类型是聚合内部状态而不是表结构，于是"层级合法性"（总部与校区是同级顶层单位、部门挂总部或校区）
-- 可以写成一段可单测的代码，而不是靠三张表之间的人工约定。
--
-- 层级与编号（2026-09 口径，见 `OrgNodeType` / `OrgNodeNumbering`）：
--   总部(HQ，每租户唯一)  校区(CAMPUS，多个)    ← 同级顶层单位，parent_id 为 NULL
--          └───────────────┴──→ 部门(DEPARTMENT)
--   单位 id = 租户 id(7) + 单位序号(5)；部门 id = 单位 id + 下级序号(5)（与班级共用序号空间）。
--
-- ⚠️ **班级模型 v4（2026-09-29，权威口径见 `docs/ddd-modeling-v4/clazz/README.md`）**：
--   单层班级（`t_clazz`）+ 学期（`t_academic_term`）**取代** v2 班级与 v3 的「班级组 + 班级周期」；
--   `t_clazz_group` / `t_clazz_period`（含 JSON 列）已整段删除，`t_clazz_v3_command` 改名为
--   `t_clazz_command`。**沿用旧结构的开发库必须跑 `scripts/migrate-clazz-v4.sh`**（幂等；
--   它会 DROP 班级表，属破坏性且无数据迁移 ⇒ 需要 `--yes`；见 `docs/RUNBOOK.md` §二）。
--   ⚠️ **`t_calendar` 与班级模型无关**：它是"哪些日子是工作日"的日历（AD-7：`GLOBAL` 全局模板 +
--   `CAMPUS` 校区覆盖），`staffing` 也在用 ⇒ 切班级模型时**不要动它**。
--
-- 列名说明：部分列刻意避开 MySQL 关键字（`type`、`scope`），改为 `org_node_type` / `calendar_scope`
-- 这类带前缀的名字；实体侧用 `@Column(name = ...)` 显式映射，Kotlin 属性名保持领域词汇不变。
-- 同理，学期的显示名逻辑字段是 `name`（README §4.2），物理列沿用 v3 的 `term_name`。
-- ═══════════════════════════════════════════════════════════════════════════════

-- ── 组织节点 ──────────────────────────────────────────────────────────────────
--
-- ⚠️ **`opt_*` 四列（全仓统一的技术列标准，见 ADR-0005 §14 与 `OptAuditedEntity`）**：
-- 会被 UPDATE 的业务实体（有单列 `id` 主键）一律带这四列，列名/类型/注释逐字一致：
--   opt_created_at  BIGINT NOT NULL            记录首次插入数据库的时间戳（epoch 毫秒，UTC）
--   opt_modified_at BIGINT NOT NULL            数据最新修改时间戳（epoch 毫秒，UTC）
--   opt_version     INT    NOT NULL DEFAULT 0  数据修改的版本号（乐观锁）
--   opt_deleted     BIGINT NOT NULL DEFAULT 0  是否被逻辑删除 0 否 1已删除
-- 用 BIGINT 毫秒而不是 DATETIME：技术列没有时区解释空间，跨库比对与排障脚本最不容易出错；
-- 业务语义的时间（注册时间、入职时间、开结班日期）**另有专列**，不并入这四列。
-- 只增不改的表（幂等记录、发件箱）与联合主键的集合表**不带**这四列。

CREATE TABLE IF NOT EXISTS t_org_node
(
    id              BIGINT  NOT NULL COMMENT '节点 id（编号：单位=租户id+单位序号(12 位)；部门=单位id+下级序号(17 位)）',
    org_node_type   VARCHAR(16)  NOT NULL COMMENT 'HQ / CAMPUS / DEPARTMENT',
    campus_active   BOOLEAN      NOT NULL DEFAULT TRUE COMMENT '校区启用状态',
    school_stage    VARCHAR(16)  NULL COMMENT '校区学段：KINDERGARTEN/PRIMARY/JUNIOR/SENIOR/TRAINING；仅 CAMPUS 有值，HQ/DEPARTMENT 为 NULL',
    config_json     JSON NULL COMMENT '校区扩展配置（扁平 JSON 对象）；stage 为保留键；HQ/DEPARTMENT 为 NULL',
    parent_id       BIGINT  NULL COMMENT '父节点 id；顶层单位（HQ/CAMPUS）为 NULL（聚合间只存 ID 列，不映射关联）',
    node_name       VARCHAR(100) NOT NULL COMMENT '节点名称（R1：同父同类型下可重名，展示用全路径）',
    address_json    VARCHAR(500) NULL COMMENT '地址；本阶段为文本，Phase 4.1 与 RM1 投影一起定稿',
    opt_created_at  BIGINT       NOT NULL COMMENT '记录首次插入数据库的时间戳',
    opt_modified_at BIGINT       NOT NULL COMMENT '数据最新修改时间戳',
    opt_version     INT          NOT NULL DEFAULT 0 COMMENT '数据修改的版本号',
    opt_deleted     BIGINT       NOT NULL DEFAULT 0 COMMENT '逻辑删除标记：0 未删除，已删除存该行 id',
    PRIMARY KEY (id),
    KEY idx_org_node_parent (parent_id),
    KEY idx_org_node_type (org_node_type)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT 'org-structure 组织节点（模版表，租户分表 = 本表 + _<tenantId>）';

-- ── 班级（v4 单层模型，2026-09-29 取代 v2/v3）─────────────────────────────────
--
-- v3 的「班级组（长期身份）+ 班级周期（某段真实开班）」两层模型**作废**：升级不再建新实例，
-- 年级与展示名由「起始年级 + 起始学期」**读侧派生**，因此不再需要两个聚合互相对账。
-- 代价是同一个班级编号跨多年 ⇒ 考勤、费用等下游**必须显式带日期或学期**才能解释
-- "哪一年的哪个年级"（README §10.2-④）。
--
-- **班级不存任何日期**（C4）：在读期 = `startTerm.fromDate ~ (endTerm.toDate ?: 未定)`，
-- 由被引用的学期表达。v2 的 `from_date`/`end_date`/`closed_date` 与 `head_teacher_id`
-- （班主任改由 staffing 的任教段表达）随旧模型一起消失。
--
-- `status` **只有两态**：`ACTIVE`（可招生/在读）/ `CLOSED`（已结班）。
-- 「未开始 / 进行中 / 已结束」由读侧 `timeStatus` 按 `asOfDate` 与学期日期派生，**不落库**——
-- v3 的 `PLANNED` 就是"枚举里有个值、却没有任何代码路径会赋它"的死值，不再重演。
--
-- ⚠️ **刻意不给 `name` 建唯一键**：查重口径是「**目标学期在读班级集合上**的派生展示名」
-- （README §4.3 不变量 6），派生展示名由 `start_grade_level` + 学年差算出，**数据库算不出来**；
-- 一条 `(campus_id, name)` 唯一键既拦不住真正的"远期撞名"（2025 起始的小班「太阳班」与
-- 2027 起始的大班「太阳班」在 2027 学期同为「大班·太阳班」），又会误拒合法的同名，
-- 因此它就是错的。查重只能由应用层在目标学期集合上计算。
CREATE TABLE IF NOT EXISTS t_clazz
(
    id                BIGINT       NOT NULL COMMENT '班级 id（编号：校区 id(12) + 下级序号(5) = 17 位；与同校区的部门共用序号空间）',
    campus_id         BIGINT       NOT NULL COMMENT '归属校区 id（聚合间只存 ID 列）；跨校区不得复用同一班级',
    clazz_type        VARCHAR(16)  NOT NULL COMMENT 'PROMOTION 升级制 / NON_PROMOTION 非升级制',
    name              VARCHAR(64)  NOT NULL COMMENT '班级名（升级制的名字不得含本校区年级域内的年级名，由应用层校验）',
    grade_level       VARCHAR(32)  NULL COMMENT '非升级制的静态年级；学校类校区取年级域 code，培训机构为自由文本',
    start_grade_level VARCHAR(16)  NULL COMMENT '升级制的起始年级，落 GradeLevel.code；升级制必填且必须在该校区年级域内',
    start_term_id     BIGINT       NOT NULL COMMENT '起始学期 id（所有类型必填）；同时是升级制班级的年级锚点',
    end_term_id       BIGINT       NULL COMMENT '结束学期 id；NULL = 长期存在（升级制常态）。可为自由型学期，结束语义只用它的 to_date',
    status            VARCHAR(16)  NOT NULL COMMENT 'ACTIVE 可招生/在读 / CLOSED 已结班（只有两态，时间语义由读侧 timeStatus 派生）',
    capacity          INT          NULL COMMENT '容量；NULL = 未设置。P3 的入班/调班容量校验在 enrollment 侧用它（按 EnrollmentPort.countActiveStudents(clazzId, asOfDate) 比对），班级聚合自身不做人数守卫',
    opt_created_at    BIGINT       NOT NULL COMMENT '记录首次插入数据库的时间戳',
    opt_modified_at   BIGINT       NOT NULL COMMENT '数据最新修改时间戳',
    opt_version       INT          NOT NULL DEFAULT 0 COMMENT '数据修改的版本号',
    opt_deleted       BIGINT       NOT NULL DEFAULT 0 COMMENT '逻辑删除标记：0 未删除，已删除存该行 id',
    PRIMARY KEY (id),
    KEY idx_clazz_campus_status (campus_id, status),
    KEY idx_clazz_start_term (start_term_id),
    KEY idx_clazz_end_term (end_term_id)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT 'org-structure 班级 v4 单层模型（模版表，租户分表 = 本表 + _<tenantId>）';

-- ── 工作日历 ──────────────────────────────────────────────────────────────────
--
-- AD-7 的核心：全局模板与校区覆盖是**同一个聚合**，用 scope 列区分。
-- V1 用魔法值 schId=0 表示全局并为此写了特判端口，这里不存在那套东西。
--
-- campus_id 对 GLOBAL 行取**空串而不是 NULL**：MySQL 的唯一键不认为两个 NULL 相等，
-- 用可空列做唯一键会让"同一天插入两行全局模板"不被拦住——而那正是 R6
-- （按年整体替换）要防的重复。UK 里同时带 calendar_year 是冗余的（date 已含年份），
-- 但保留它能让"按年查行"的索引前缀命中更直接。
--
-- ⚠️ **本表与班级模型无关**（它是工作日历，`staffing` 也在用）⇒ 班级 v4 切换**不动它**。
CREATE TABLE IF NOT EXISTS t_calendar
(
    id              BIGINT NOT NULL COMMENT '行 id（雪花 id，应用侧生成）',
    calendar_scope  VARCHAR(16) NOT NULL COMMENT 'GLOBAL 全局模板 / CAMPUS 校区覆盖（AD-7）',
    campus_id       BIGINT NOT NULL COMMENT '校区 id；GLOBAL 行为空串（UK 需要）',
    calendar_year   INT         NOT NULL COMMENT '年份（R6 全局模板按年整体替换）',
    calendar_date   DATE        NOT NULL COMMENT '日期',
    day_type        VARCHAR(24) NOT NULL COMMENT 'HOLIDAY / ADJUSTED_WORKDAY / CAMPUS_WORKDAY / CAMPUS_HOLIDAY',
    remark          VARCHAR(200) NULL COMMENT '备注（随事件与行落库）',
    opt_created_at  BIGINT      NOT NULL COMMENT '记录首次插入数据库的时间戳',
    opt_modified_at BIGINT      NOT NULL COMMENT '数据最新修改时间戳',
    opt_version     INT         NOT NULL DEFAULT 0 COMMENT '数据修改的版本号',
    opt_deleted     BIGINT      NOT NULL DEFAULT 0 COMMENT '逻辑删除标记：0 未删除，已删除存该行 id',
    PRIMARY KEY (id),
    UNIQUE KEY uk_calendar_scope_campus_date (calendar_scope, campus_id, calendar_date),
    KEY idx_calendar_scope_year (calendar_scope, calendar_year),
    KEY idx_calendar_campus_range (calendar_scope, campus_id, calendar_date)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT 'org-structure 工作日历行（模版表，租户分表 = 本表 + _<tenantId>）';

-- ── 学期（班级 v4 的唯一时间容器）─────────────────────────────────────────────
--
-- 沿用 v3 的 `AcademicTerm` 聚合，v4 改语义两处、补两列、收窄一列（README §4.2 / C18）：
--   term_type  SPRING/AUTUMN/CUSTOM → **PROMOTION 升级型 / FREE 自由型**（是否参与升级轴；
--              季节信息回落到 `name`，例如"2026 秋季学期"，不再进枚举）；
--   term_year  改成**可空**（自由型为 NULL）；`ordinal_in_year` 是新增的"本学年第几个升级型学期"；
--   term_name  `VARCHAR(100)` → **`VARCHAR(64)`**（C18：`academic_term.name ≤ 64`，与 `t_clazz.name`
--              同一口径——**DB 列宽即契约**，不是"顺手的长度"）。
-- ⚠️ 收窄是**破坏性**的（超过 64 字符的存量行会被截断/报错），因此迁移脚本
-- `scripts/migrate-clazz-v4.sh` 先探测超长行、逐行打印后**跳过该表的收窄**，不截断、不中断。
--
-- **scope 用哨兵 `0` 而不是 NULL**：`campus_id = 0` 表示租户级学期（全校区通用），
-- `> 0` 表示校区级。⚠️ **不要改回可空**——MySQL 的唯一索引不认为两个 NULL 相等，
-- 租户级学期会因此**失去唯一性保证**（同 `(NULL, 2026, 1)` 可以插进去任意多条）。
--
-- 唯一性按类型分流（README §4.2「约束变更」）：
--   升级型 = `(campus_id, term_year, ordinal_in_year)` 唯一；
--   自由型 = `(campus_id, term_type, term_name)` 唯一。
CREATE TABLE IF NOT EXISTS t_academic_term
(
    id              BIGINT       NOT NULL COMMENT '学期 id（应用侧生成）',
    campus_id       BIGINT       NOT NULL DEFAULT 0 COMMENT '适用校区 id；0 = 租户级学期（哨兵），>0 = 校区级',
    term_year       INT          NULL COMMENT '学年起始年；自由型为 NULL',
    ordinal_in_year INT          NULL COMMENT '本学年第几个升级型学期（1..N）；由系统按该 (campus_id, term_year) 内 from_date 排定，不接受人工提交；自由型为 NULL',
    term_type       VARCHAR(16)  NOT NULL COMMENT 'PROMOTION 升级型 / FREE 自由型（旧值 SPRING/AUTUMN/CUSTOM 已退役）',
    term_name       VARCHAR(64)  NOT NULL COMMENT '学期显示名（逻辑名 name；列宽 64 即契约）：季节/期次由名称表达，如"2026 秋季学期"、"寒假集训第一期"',
    from_date       DATE         NOT NULL COMMENT '学期开始日',
    to_date         DATE         NOT NULL COMMENT '学期结束日',
    scheme_version  INT          NOT NULL COMMENT '学期制度版本',
    opt_created_at  BIGINT       NOT NULL COMMENT '记录首次插入数据库的时间戳',
    opt_modified_at BIGINT       NOT NULL COMMENT '数据最新修改时间戳',
    opt_version     INT          NOT NULL DEFAULT 0 COMMENT '数据修改的版本号',
    opt_deleted     BIGINT       NOT NULL DEFAULT 0 COMMENT '逻辑删除标记：0 未删除，已删除存该行 id',
    PRIMARY KEY (id),
    -- 升级型的 `(scope, 学年, 年内序号)` 唯一；自由型这两列都是 NULL，
    -- MySQL 不把 NULL 当相等 ⇒ 天然不参与这个唯一键（也正是哨兵 0 的必要性所在）。
    UNIQUE KEY uk_term_scope_ordinal (campus_id, term_year, ordinal_in_year),
    -- 落实 README §4.2「自由型 `(scope, name)` 唯一」（`name` 的逻辑字段落在 `term_name` 列）。
    -- ⚠️ 副作用是**升级型同名同学段也会被拒**：同名同学段的学期在下拉里本来就无法区分
    -- （用户看到的都是"2026 秋季学期"），属**有意收紧**，不是漏配。
    UNIQUE KEY uk_term_scope_name (campus_id, term_type, term_name),
    -- 升级型重叠校验与"按日期找学期"（只认升级型）。
    KEY idx_term_promotion_range (campus_id, from_date, to_date),
    -- 列表按 `year` 分组 / 候选学年 / 各学年起始月聚合（V4.4 新增需求）。
    -- ⚠️ 刻意**不建** `idx_term_range`：它与 `idx_term_promotion_range` 列完全相同、纯冗余。
    KEY idx_term_year_order (campus_id, term_year, ordinal_in_year, term_type, from_date)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT 'org-structure 学期（班级 v4 的唯一时间容器；模版表，租户分表 = 本表 + _<tenantId>）';

-- ── 班级命令幂等 ──────────────────────────────────────────────────────────────
--
-- 每个租户分表独立保存 commandId；预留在业务事务内插入，完成时才写入可复用结果。
-- v4 切换时由 `t_clazz_v3_command` **改名**而来（表与列都是原样保留，`scripts/migrate-clazz-v4.sh` 负责改名）。
-- 索引名与表注释同样已去版本号（C20）：**不要**把它们写回 `…_v3_command_…`，
-- 否则新租户用 `CREATE TABLE … LIKE` 克隆出来的分表又会带 v3（脚本第 4c 步会再报一次需要改）。
--
-- ⚠️ `tenant_id` 是**冗余的来源记录列**，不是分表维度：物理分表**没有**租户维度列
-- （设计文档里索引写成 `(tenant_id, …)` 是逻辑写法）。本表是这条规则的**已记录例外**，
-- 属刻意保留 ⇒ 清理班级模型时**不要删这一列**。
CREATE TABLE IF NOT EXISTS t_clazz_command
(
    id                  BINARY(16) NOT NULL COMMENT '命令 commandId',
    tenant_id           BIGINT NOT NULL COMMENT '租户 id（租户分表下冗余记录来源）',
    command_name        VARCHAR(80) NOT NULL COMMENT '命令名称/业务编号',
    command_status      VARCHAR(16) NOT NULL COMMENT 'RESERVED 预留中 / COMPLETED 已完成',
    aggregate_id        VARCHAR(64) NULL COMMENT '首次执行结果的聚合 id',
    aggregate_version   BIGINT NULL COMMENT '首次执行结果的聚合版本',
    event_types         JSON NOT NULL COMMENT '首次执行结果的事件类型列表',
    trace_id            VARCHAR(64) NULL COMMENT '调用方追踪 id',
    requested_at        DATETIME(6) NOT NULL COMMENT '命令请求时间',
    opt_created_at      BIGINT NOT NULL COMMENT '记录首次插入数据库的时间戳',
    opt_modified_at     BIGINT NOT NULL COMMENT '数据最新修改时间戳',
    opt_version         INT NOT NULL DEFAULT 0 COMMENT '数据修改的版本号',
    opt_deleted         BIGINT NOT NULL DEFAULT 0 COMMENT '逻辑删除标记：0 未删除，已删除存该行 id',
    PRIMARY KEY (id),
    UNIQUE KEY uk_clazz_command_tenant_id (tenant_id, id),
    KEY idx_clazz_command_status_requested (command_status, requested_at)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT 'org-structure 班级命令幂等记录（模版表，租户分表 = 本表 + _<tenantId>）';
CREATE TABLE IF NOT EXISTS t_calendar_guard (
    id bigint NOT NULL,
    PRIMARY KEY (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS p_national_calendar_guard (
    id BIGINT NOT NULL COMMENT '自然年度',
    PRIMARY KEY (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT '平台国家日历年度锁';

CREATE TABLE IF NOT EXISTS p_national_calendar_year (
    id BIGINT NOT NULL COMMENT '自然年度',
    year_state VARCHAR(16) NOT NULL,
    revision BIGINT NOT NULL,
    published_revision BIGINT NULL,
    published_at DATETIME(6) NULL,
    opt_created_at BIGINT NOT NULL,
    opt_modified_at BIGINT NOT NULL,
    opt_version INT NOT NULL DEFAULT 0,
    opt_deleted BIGINT NOT NULL DEFAULT 0,
    PRIMARY KEY (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT '平台国家日历年度';

CREATE TABLE IF NOT EXISTS p_national_calendar_day (
    id BIGINT NOT NULL,
    calendar_year_id BIGINT NOT NULL,
    definition_layer VARCHAR(16) NOT NULL,
    calendar_date DATE NOT NULL,
    day_type VARCHAR(32) NOT NULL,
    holiday_name TEXT NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_national_calendar_date (calendar_year_id, definition_layer, calendar_date),
    CONSTRAINT fk_national_calendar_year FOREIGN KEY (calendar_year_id) REFERENCES p_national_calendar_year (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT '平台国家日历特殊日期';

CREATE TABLE IF NOT EXISTS p_national_calendar_draft_audit (
    id BIGINT NOT NULL,
    calendar_year_id BIGINT NOT NULL,
    actor_account_id BIGINT NOT NULL,
    imported_at DATETIME(6) NOT NULL,
    revision_before BIGINT NULL,
    revision_after BIGINT NOT NULL,
    days_before JSON NULL,
    days_after JSON NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_national_calendar_draft_audit_revision (calendar_year_id, revision_after),
    CONSTRAINT fk_national_calendar_draft_audit_year FOREIGN KEY (calendar_year_id) REFERENCES p_national_calendar_year (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT '平台国家日历草稿导入审计';

CREATE TABLE IF NOT EXISTS p_national_calendar_publication_preview (
    id BIGINT NOT NULL,
    preview_token_hash VARCHAR(64) NOT NULL,
    calendar_year_id BIGINT NOT NULL,
    actor_account_id BIGINT NOT NULL,
    draft_revision BIGINT NOT NULL,
    created_at DATETIME(6) NOT NULL,
    expires_at DATETIME(6) NOT NULL,
    completed_at DATETIME(6) NULL,
    publish_confirmed BOOLEAN NULL,
    receipt_revision BIGINT NULL,
    receipt_published_at DATETIME(6) NULL,
    opt_created_at BIGINT NOT NULL,
    opt_modified_at BIGINT NOT NULL,
    opt_version INT NOT NULL DEFAULT 0,
    opt_deleted BIGINT NOT NULL DEFAULT 0,
    PRIMARY KEY (id),
    UNIQUE KEY uk_national_calendar_preview_token (preview_token_hash),
    KEY idx_national_calendar_preview_expiry (expires_at),
    CONSTRAINT fk_national_calendar_preview_year FOREIGN KEY (calendar_year_id) REFERENCES p_national_calendar_year (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT '平台国家日历发布预览凭证与回执';

CREATE TABLE IF NOT EXISTS p_national_calendar_publication_audit (
    id BIGINT NOT NULL,
    calendar_year_id BIGINT NOT NULL,
    actor_account_id BIGINT NOT NULL,
    published_at DATETIME(6) NOT NULL,
    revision_before BIGINT NOT NULL,
    revision_after BIGINT NOT NULL,
    days_before JSON NULL,
    days_snapshot JSON NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_national_calendar_publication_revision (calendar_year_id, revision_after),
    CONSTRAINT fk_national_calendar_publication_year FOREIGN KEY (calendar_year_id) REFERENCES p_national_calendar_year (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT '平台国家日历正式发布审计';

CREATE TABLE IF NOT EXISTS t_campus_calendar_day (
    id BIGINT NOT NULL,
    campus_id BIGINT NOT NULL,
    calendar_date DATE NOT NULL,
    day_type VARCHAR(32) NULL,
    remark TEXT NULL,
    revision BIGINT NOT NULL,
    opt_created_at BIGINT NOT NULL,
    opt_modified_at BIGINT NOT NULL,
    opt_version INT NOT NULL DEFAULT 0,
    opt_deleted BIGINT NOT NULL DEFAULT 0,
    PRIMARY KEY (id),
    UNIQUE KEY uk_campus_calendar_date (campus_id, calendar_date)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4;

CREATE TABLE IF NOT EXISTS t_campus_calendar_preview (
    id BIGINT NOT NULL,
    token_hash VARCHAR(64) NOT NULL,
    campus_id BIGINT NOT NULL,
    actor_id BIGINT NOT NULL,
    expires_at DATETIME(6) NOT NULL,
    preview_data JSON NOT NULL,
    receipt_data JSON NULL,
    opt_created_at BIGINT NOT NULL,
    opt_modified_at BIGINT NOT NULL,
    opt_version INT NOT NULL DEFAULT 0,
    opt_deleted BIGINT NOT NULL DEFAULT 0,
    PRIMARY KEY (id),
    UNIQUE KEY uk_campus_calendar_token (token_hash),
    KEY idx_campus_calendar_expiry (campus_id, expires_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4;

CREATE TABLE IF NOT EXISTS t_campus_calendar_audit (
    id BIGINT NOT NULL,
    campus_id BIGINT NOT NULL,
    campus_name VARCHAR(100) NOT NULL,
    calendar_date DATE NOT NULL,
    batch_id BIGINT NOT NULL,
    actor_id BIGINT NOT NULL,
    occurred_at DATETIME(6) NOT NULL,
    action VARCHAR(16) NOT NULL,
    definition_before JSON NULL,
    definition_after JSON NULL,
    operation_reason TEXT NULL,
    PRIMARY KEY (id),
    KEY idx_campus_calendar_audit_time (campus_id, occurred_at, id),
    KEY idx_campus_calendar_audit_date (campus_id, calendar_date, occurred_at),
    KEY idx_campus_calendar_audit_batch (campus_id, batch_id, occurred_at),
    KEY idx_campus_calendar_audit_actor (campus_id, actor_id, occurred_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4;
