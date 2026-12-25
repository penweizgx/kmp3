-- 租户库初始结构，在开户创建的租户数据库中执行。

CREATE TABLE IF NOT EXISTS t_role
(
    id              BIGINT NOT NULL,
    tenant_id       BIGINT NULL,
    name            VARCHAR(64) NOT NULL,
    code            VARCHAR(64) NOT NULL,
    builtin         BIT(1)      NOT NULL,
    -- 是否允许**手工授予**（2026-09-22 新增）。
    -- 三类教师角色（teacher-head / teacher / teacher-life）是 `builtin = 1` 且
    -- `is_assignable = 0`：它们只能通过"加入班级"获得，`/roles/grant` 传它们会被拒
    -- （错误码 30013）。与 `builtin` 是两个不同的属性：
    --   builtin      保护"角色本身不可被修改/退役"；
    --   is_assignable 约束"这个角色能不能作为授予动作的输入"。
    is_assignable   BIT(1)      NOT NULL,
    -- ── 三态（2026-10-03，S2：引用态 / 定制态 / 自建态）────────────────────────
    -- 租户角色默认**不落权限码快照**，而是持有一条对 `p_role_template` 的引用；有效权限码
    -- 在解析时现取模板当前的码集合（见 RoleAuthorityResolver）。三态的判据：
    --   引用态：template_code IS NOT NULL AND customized = 0  → 有效码 = 模板当前码（本地码不参与）
    --   定制态：template_code IS NOT NULL AND customized = 1  → 有效码 = 本地码
    --   自建态：template_code IS NULL                         → 有效码 = 本地码
    -- 三个默认值合起来是**升级语义**：存量行加上这几列后一律落进"自建态"，
    -- 继续按本地码解析，与升级前行为完全一致（迁移前不改变任何人的权限）。
    template_code   VARCHAR(100) NULL COMMENT '引用的角色模板标识（tpl.*）；NULL = 自建态',
    customized      BIT(1)      NOT NULL DEFAULT b'0' COMMENT '是否已定制（权限码存到租户本地）',
    -- 能否被定制（采用模板时从 p_role_template.tenant_customizable 拷贝）。
    -- 与 builtin 是**两个属性**：builtin 保护角色本体不被退役/改 code；customizable 决定
    -- 权限码能不能存到租户本地。三类教师角色是 builtin=1 且 customizable=0——
    -- "凡 builtin 即可定制"的判定会让每个老师把自己改成管理员（需求 §4.4 的安全面）。
    customizable    BIT(1)      NOT NULL DEFAULT b'1' COMMENT '能否被定制（false ⇒ 任何路径都不得转定制态）',
    -- 启停：RETIRED 的角色**不参与权限解析**（退役是真正生效的动作，不是标记）。
    status          VARCHAR(16) NOT NULL DEFAULT 'ACTIVE' COMMENT 'ACTIVE 在用 / RETIRED 已退役（解析时跳过）',
    opt_created_at  BIGINT      NOT NULL COMMENT '记录首次插入数据库的时间戳',
    opt_modified_at BIGINT      NOT NULL COMMENT '数据最新修改时间戳',
    opt_version     INT         NOT NULL DEFAULT 0 COMMENT '数据修改的版本号',
    opt_deleted     BIGINT      NOT NULL DEFAULT 0 COMMENT '逻辑删除标记：0 未删除，已删除存该行 id',
    PRIMARY KEY (id),
    -- 蓝图不变量"code 在 (tenantId, code) 内唯一"：表级隔离下每个租户一张分表，
    -- 保留 tenant_id 列与联合唯一键是为了让这条不变量在表结构里可读，
    -- 也给跨租户审计留一列事实。
    UNIQUE KEY uk_t_role_tenant_code (tenant_id, code),
    -- 按模板反查本租户的角色（读模型 RM3 的"采用情况"；`findAllByTemplateCodes` 用它）。
    -- 不建外键：跨层（平台表 vs 租户分表）的外键在表级隔离下无法表达，
    -- 且模板行缺失的语义是"解析 fail-closed + WARN"，不是"拒绝写入"。
    KEY idx_t_role_template_code (template_code)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4;

CREATE TABLE IF NOT EXISTS t_role_resource
(
    role_id       BIGINT  NOT NULL,
    resource_code VARCHAR(100) NOT NULL,
    PRIMARY KEY (role_id, resource_code)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4;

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
  DEFAULT CHARSET = utf8mb4 COMMENT 'org-structure 组织节点';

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
  DEFAULT CHARSET = utf8mb4 COMMENT 'org-structure 班级 v4 单层模型';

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
  DEFAULT CHARSET = utf8mb4 COMMENT 'org-structure 工作日历行';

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
  DEFAULT CHARSET = utf8mb4 COMMENT 'org-structure 班级命令幂等记录';

CREATE TABLE IF NOT EXISTS t_calendar_guard (
    id bigint NOT NULL,
    PRIMARY KEY (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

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

CREATE TABLE IF NOT EXISTS t_employee
(
    id            BIGINT  NOT NULL COMMENT '员工 id（编号：租户 id(7) + 员工序号(5) = 12 位）',
    tenant_id     BIGINT  NOT NULL COMMENT '归属租户（表级隔离下物理冗余，用于不变量可读与审计）',
    employee_name VARCHAR(50)  NOT NULL COMMENT '姓名（租户管理员默认 admin，可改）',
    phone         VARCHAR(32)  NOT NULL COMMENT '手机号（人事联系事实；租户内唯一，与账号的登录名各管各）',
    gender        VARCHAR(16)  NULL COMMENT '性别：MALE / FEMALE / UNKNOWN（可不填）',
    id_card_no    VARCHAR(32)  NULL COMMENT '身份证号（明文存，展示时脱敏——仓库无字段级加密基座）',
    address       VARCHAR(200) NULL COMMENT '居住地址',
    unit_id       BIGINT  NOT NULL COMMENT '所属单位 id（总部 HQ 或校区 CAMPUS，12 位）',
    employee_status VARCHAR(16) NOT NULL COMMENT 'ACTIVE 在职 / RESIGNED 已注销（终止态）',
    onboarded_at  DATETIME(6)  NOT NULL COMMENT '入职时间（业务语义，可填过去日期，与 opt_created_at 无关）',
    resigned_at   DATETIME(6)  NULL COMMENT '注销时间；在职为 NULL',
    opt_created_at  BIGINT       NOT NULL COMMENT '记录首次插入数据库的时间戳',
    opt_modified_at BIGINT       NOT NULL COMMENT '数据最新修改时间戳',
    opt_version     INT          NOT NULL DEFAULT 0 COMMENT '数据修改的版本号',
    opt_deleted     BIGINT       NOT NULL DEFAULT 0 COMMENT '逻辑删除标记：0 未删除，已删除存该行 id',
    PRIMARY KEY (id),
    -- 租户内手机号唯一。形状是 `(phone, opt_deleted)`（同 `uk_p_account_phone`）：
    -- `opt_deleted` 存该行自己的 id，因此历史行彼此不同，唯一键只约束"未删除的那一条"——
    -- 于是"员工被彻底删除后手机号可以被新员工复用"与"一条有效 + 任意多条历史"同时成立。
    UNIQUE KEY uk_t_employee_phone (phone, opt_deleted),
    KEY idx_employee_unit (unit_id),
    KEY idx_employee_status (employee_status)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT 'staffing 员工';

CREATE TABLE IF NOT EXISTS t_employee_department
(
    employee_id   BIGINT NOT NULL COMMENT '员工 id',
    department_id BIGINT NOT NULL COMMENT '兼任的下属部门 id（17 位，必须挂在员工所属单位下）',
    PRIMARY KEY (employee_id, department_id)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT 'staffing 员工兼任部门';

CREATE TABLE IF NOT EXISTS t_employee_teaching
(
    employee_id   BIGINT      NOT NULL COMMENT '员工 id',
    clazz_id      BIGINT      NOT NULL COMMENT '任教班级 id（17 位；**可以跨校区**，不受员工所属单位约束）',
    teaching_type VARCHAR(16) NOT NULL COMMENT '任教类型：HEAD_TEACHER 班主任 / TEACHER 普通老师 / LIFE_TEACHER 生活老师',
    from_date     DATE        NOT NULL COMMENT '任教起始日期',
    end_date      DATE        NULL COMMENT '任教结束日期；NULL = 开放段（仍在任）',
    open_flag     INT         NULL COMMENT '唯一性开关：开放段 = 1、已截断 = NULL（NULL 不参与唯一性）',
    PRIMARY KEY (employee_id, clazz_id, teaching_type, from_date),
    UNIQUE KEY uk_t_employee_teaching_open (employee_id, clazz_id, teaching_type, open_flag),
    KEY idx_employee_teaching_clazz (clazz_id, teaching_type, end_date)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT 'staffing 员工班级任教段';

CREATE TABLE IF NOT EXISTS t_employee_role
(
    employee_id BIGINT NOT NULL COMMENT '员工 id',
    role_code   VARCHAR(64) NOT NULL COMMENT '角色 code（跨上下文用自然键引用，见 identity 的 t_role）',
    PRIMARY KEY (employee_id, role_code)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT 'staffing 员工角色';

CREATE TABLE IF NOT EXISTS t_student
(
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
    KEY idx_student_name_birth (name, birth_date)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT 'enrollment 学籍';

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
  DEFAULT CHARSET = utf8mb4 COMMENT 'enrollment 班级归属';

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
  DEFAULT CHARSET = utf8mb4 COMMENT 'enrollment 家长联系人';

CREATE TABLE IF NOT EXISTS t_enrollment_command
(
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
  DEFAULT CHARSET = utf8mb4 COMMENT 'enrollment 命令幂等记录';

CREATE TABLE IF NOT EXISTS t_attendance_day (
    id bigint NOT NULL,
    tenant_id bigint NOT NULL,
    campus_id bigint NOT NULL,
    student_id bigint NOT NULL,
    attendance_date date NOT NULL,
    clazz_id bigint NOT NULL,
    membership_id bigint NOT NULL,
    result varchar(16) NULL,
    remark varchar(1000) NULL,
    leave_record_id bigint NULL,
    leave_application_id bigint NULL,
    event_id binary(16) NOT NULL,
    opt_created_at bigint NOT NULL,
    opt_modified_at bigint NOT NULL,
    opt_version int NOT NULL DEFAULT 0,
    opt_deleted bigint NOT NULL DEFAULT 0,
    PRIMARY KEY (id),
    UNIQUE KEY uk_attendance_day (campus_id, student_id, attendance_date),
    KEY idx_attendance_day_clazz (clazz_id, attendance_date),
    KEY idx_attendance_day_student (student_id, attendance_date)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS t_attendance_day_audit (
    id binary(16) NOT NULL,
    tenant_id bigint NOT NULL,
    attendance_id bigint NOT NULL,
    campus_id bigint NOT NULL,
    student_id bigint NOT NULL,
    attendance_date date NOT NULL,
    saved_version bigint NOT NULL,
    occurred_at datetime(6) NOT NULL,
    event_payload json NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_attendance_audit_version (attendance_id, saved_version),
    KEY idx_attendance_audit_student (campus_id, student_id, attendance_date)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS t_attendance_command (
    id binary(16) NOT NULL,
    tenant_id bigint NOT NULL,
    input_fingerprint varchar(64) NOT NULL,
    receipt json NOT NULL,
    PRIMARY KEY (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS t_attendance_student_month (
    id bigint NOT NULL,
    campus_id bigint NOT NULL,
    student_id bigint NOT NULL,
    attendance_month varchar(7) NOT NULL,
    locked bit NOT NULL DEFAULT b'0',
    archive_version bigint NULL,
    opt_created_at bigint NOT NULL,
    opt_modified_at bigint NOT NULL,
    opt_version int NOT NULL DEFAULT 0,
    opt_deleted bigint NOT NULL DEFAULT 0,
    PRIMARY KEY (id),
    UNIQUE KEY uk_attendance_student_month (campus_id, student_id, attendance_month)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS t_leave_application (
    id bigint NOT NULL,
    tenant_id bigint NOT NULL,
    campus_id bigint NOT NULL,
    student_id bigint NOT NULL,
    from_date date NOT NULL,
    to_date date NOT NULL,
    leave_type varchar(32) NOT NULL,
    reason varchar(1000) NOT NULL,
    source_type varchar(16) NOT NULL,
    status varchar(24) NOT NULL,
    decided_at datetime(6) NULL,
    decided_by bigint NULL,
    decision_reason varchar(1000) NULL,
    opt_created_at bigint NOT NULL,
    opt_modified_at bigint NOT NULL,
    opt_version int NOT NULL DEFAULT 0,
    opt_deleted bigint NOT NULL DEFAULT 0,
    PRIMARY KEY (id),
    KEY idx_leave_application_campus_status (campus_id, status, from_date),
    KEY idx_leave_application_student (student_id, from_date)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS t_effective_leave (
    id bigint NOT NULL,
    tenant_id bigint NOT NULL,
    campus_id bigint NOT NULL,
    student_id bigint NOT NULL,
    leave_type varchar(32) NOT NULL,
    source_type varchar(16) NOT NULL,
    source_application_id bigint NULL,
    parent_record_id bigint NULL,
    from_date date NOT NULL,
    to_date date NOT NULL,
    status varchar(16) NOT NULL,
    ended_on date NULL,
    opt_created_at bigint NOT NULL,
    opt_modified_at bigint NOT NULL,
    opt_version int NOT NULL DEFAULT 0,
    opt_deleted bigint NOT NULL DEFAULT 0,
    PRIMARY KEY (id),
    KEY idx_effective_leave_campus_status (campus_id, status, from_date),
    KEY idx_effective_leave_student (student_id, from_date),
    KEY idx_effective_leave_source (source_application_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS t_effective_leave_coverage (
    id bigint NOT NULL,
    tenant_id bigint NOT NULL,
    record_id bigint NOT NULL,
    campus_id bigint NOT NULL,
    student_id bigint NOT NULL,
    coverage_date date NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_effective_leave_coverage (campus_id, student_id, coverage_date),
    KEY idx_effective_leave_coverage_record (record_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS t_outbox_event (
    event_id      VARCHAR(36)  NOT NULL,
    event_type    VARCHAR(200) NOT NULL,
    aggregate_id  VARCHAR(64)  NULL,
    payload       TEXT         NOT NULL,
    occurred_at   DATETIME(6)  NOT NULL,
    status        VARCHAR(16)  NOT NULL,
    retry_count   INT          NOT NULL,
    next_retry_at DATETIME(6)  NOT NULL,
    last_error    VARCHAR(500) NULL,
    locked_by     VARCHAR(100) NULL,
    locked_at     DATETIME(6)  NULL,
    created_at    DATETIME(6)  NOT NULL,
    sent_at       DATETIME(6)  NULL,
    PRIMARY KEY (event_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4;

CREATE TABLE IF NOT EXISTS t_consumed_event (
    id          BIGINT       NOT NULL AUTO_INCREMENT,
    event_id    VARCHAR(36)  NOT NULL,
    consumer    VARCHAR(100) NOT NULL,
    consumed_at DATETIME(6)  NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_t_consumed_event (event_id, consumer)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4;

CREATE TABLE IF NOT EXISTS t_seq_counter (
    name VARCHAR(64) NOT NULL COMMENT '租户业务序列名',
    next_val BIGINT NOT NULL COMMENT '下一个待发放的值',
    PRIMARY KEY (name)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT '租户业务序列计数器';

CREATE TABLE IF NOT EXISTS t_national_calendar_snapshot (
    year_id INT NOT NULL,
    published_revision BIGINT NOT NULL,
    published_at DATETIME(6) NOT NULL,
    days JSON NOT NULL,
    PRIMARY KEY (year_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT '已发布国家日历的租户年度快照';
