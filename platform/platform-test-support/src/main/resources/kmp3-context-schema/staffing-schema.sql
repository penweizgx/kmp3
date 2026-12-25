-- ═══════════════════════════════════════════════════════════════════════════════
-- staffing 模版表 DDL（2026-09 交付：员工 / 员工-账号关联；2026-09-22 v3 增补档案与任教段）
-- ═══════════════════════════════════════════════════════════════════════════════
--
-- 四张**租户级**表（前缀 `t_`，不含租户后缀）+ 一张**平台级**表（前缀 `p_`）：
--   t_employee             员工（含档案、所属单位、在职状态）
--   t_employee_department  员工兼任的下属部门（@ElementCollection）
--   t_employee_teaching    员工的班级任教段（@ElementCollection，含类型与起止日期）
--   t_employee_role        员工持有的**显式**角色 code（@ElementCollection）
--   p_employee_account_link 员工-账号关联（平台表，无租户后缀）
--
-- 使用方式（ADR-0001 / ADR-0004）：
--   1. 模版表由本脚本创建，接受 `spring.jpa.hibernate.ddl-auto=validate` 的启动期校验——
--      **列类型与实体映射必须严格一致**，任何漂移都会在 EntityManagerFactory 初始化时失败；
--   2. 租户分表用 `CREATE TABLE ... LIKE t_employee` 克隆（与生产租户开通同一条路径）；
--   3. 模版表在运行时**必须始终为空**（测试基座会断言）。
--
-- 规范纪律（`TestTables` 的 KDoc 记录过一次真实事故）：
-- **规范名字留给真实业务表**，探针表必须带 `probe` 或 `_map_` 标记。本文件里的名字就是真实业务表名。
--
-- 编号规则（2026-09 口径，见 `EmployeeNumbering`）：
--   员工 id = 租户 id(7) + 员工序号(5) = 12 位；序号在租户内自增（`p_seq_counter`）。
--   部门/班级 id = 单位 id(12) + 下级序号(5) = 17 位（与 org-structure 的口径一致）。
--   **员工必须挂在单位（总部 HQ 或校区 CAMPUS）下**，部门必须挂在同一个单位下；
--   **任教段不受此约束**（跨校区任教合法，见 v3 delta Δ4）——只校验班级 id 的形状与租户归属。
-- ═══════════════════════════════════════════════════════════════════════════════

-- ── 员工 ──────────────────────────────────────────────────────────────────────
--
-- ## 手机号：为什么员工**存**它（2026-09-22 v3 口径变更，推翻了本表原先的立场）
--
-- 原口径是"手机号是账号（`p_account`）的属性，员工存一份必然漂移"，因此员工不存手机号。
-- v3 推翻它，理由是**两个手机号语义不同、本就不该同步**：
--   * 账号的手机号是**登录名**（全局唯一，改它要走换绑流程 + 验证码）；
--   * 员工的手机号是**人事联系事实**（租户内唯一，用于"按手机号找人"与"无账号则代建账号"）。
-- 真正会漂移的是"把两者当成同一个字段去同步"，而不是"各存各的"。
-- 因此绑定账号时**以员工手机号为初始值**去查/建账号，之后**互不同步**：
-- 账号换了登录名不影响员工档案，员工改了联系方式也不动登录名。
--
-- ## 为什么**不存账号 id**
--
-- 账号关联是"一对多 + 有历史"的关系（同账号可关联多租户员工、同租户可有历史已注销关联），
-- 塞进员工行里只能存"当前那一个"，于是历史与唯一性都要另外表达——那正是关联表要解决的问题。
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
  DEFAULT CHARSET = utf8mb4 COMMENT 'staffing 员工（模版表，租户分表 = 本表 + _<tenantId>）';

-- ── 员工的下属部门 ────────────────────────────────────────────────────────────
--
-- 集合表必须与宿主同前缀（`t_`）：写错前缀等于一张不受租户改写保护的集合表（ADR-0005 §8）。
-- 主键是 (employee_id, department_id)：同一员工重复挂同一个部门没有意义，
-- 用主键而不是唯一索引表达，顺带让"重复挂载"在并发下也无法写进去。
CREATE TABLE IF NOT EXISTS t_employee_department
(
    employee_id   BIGINT NOT NULL COMMENT '员工 id',
    department_id BIGINT NOT NULL COMMENT '兼任的下属部门 id（17 位，必须挂在员工所属单位下）',
    PRIMARY KEY (employee_id, department_id)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT 'staffing 员工兼任部门（模版表，租户分表 = 本表 + _<tenantId>）';

-- ── 员工的班级任教段 ──────────────────────────────────────────────────────────
--
-- 取代 v2 的 `t_employee_clazz`：那张表只有 `(employee_id, clazz_id)` 两列，
-- **装不下类型与起止日期**，是"任教关系"的退化形态（无类型、无时间段，
-- 无法回答"他什么时候在这个班当班主任"）。v3 需求明确要求这两者，因此重建。
--
-- 表形状的几处取舍：
--   * 主键含 `from_date` 而不是 `end_date`：允许"解除后重新分配"产生**多段历史**
--     （同一对员工-班级可以有多条已结束段）。
--   * `open_flag` 与 `p_employee_account_link.active_flag` 同一手法：开放段 = 1、已截断 = NULL，
--     MySQL 的唯一索引不认为两个 NULL 相等 ⇒ **「同班同类型至多一条开放段」这条不变量
--     由数据库兜底**，不只是应用层的预检查。
--   * 它是 `@ElementCollection` 的集合表（元素是值对象，不是实体），
--     因此**不带** `opt_*` 四列（联合主键集合表按口径不带）。
--   * 集合表名必须与宿主同前缀 `t_`，否则平台的启动校验会拒绝启动（ADR-0005 §8）。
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
  DEFAULT CHARSET = utf8mb4 COMMENT 'staffing 员工班级任教段（模版表，租户分表 = 本表 + _<tenantId>）';

-- ── 员工的角色 ────────────────────────────────────────────────────────────────
--
-- 存角色 **code** 而不是角色 id：角色目录（`t_role`）归 identity 所有，其 id 是租户分表内的
-- 局部主键；跨上下文引用用自然键（蓝图不变量：code 在 `(tenantId, code)` 内唯一）。
-- 不建外键：跨上下文的表之间没有外键（ADR-0001 的表级隔离下，外键还会把两个上下文的
-- 表结构绑在一起，任一方改表都要动另一方）。
--
-- ⚠️ 本表只存**显式授予**的角色。三类教师角色（`teacher-head`/`teacher`/`teacher-life`）
-- **不落库**：它们由任教段在读时派生（`Employee.derivedRoleCodes()`），
-- 因为"通过加入班级获取"意味着任教关系是唯一事实来源，落库就会出现两份会漂移的真相。
CREATE TABLE IF NOT EXISTS t_employee_role
(
    employee_id BIGINT NOT NULL COMMENT '员工 id',
    role_code   VARCHAR(64) NOT NULL COMMENT '角色 code（跨上下文用自然键引用，见 identity 的 t_role）',
    PRIMARY KEY (employee_id, role_code)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT 'staffing 员工角色（模版表，租户分表 = 本表 + _<tenantId>）';

-- ── 员工-账号关联（平台表） ────────────────────────────────────────────────────
--
-- 为什么是**平台表**：它必须回答"这个账号能进哪些租户"，而这个问题在**登录时**
-- （还没有任何租户上下文）就要回答。表级隔离下租户分表的物理名里带租户 id
-- （`t_x_<tenantId>`），"按账号跨租户查表"无法用一条 SQL 表达。
-- 关联是账号的属性，只存 id 与状态；员工的一切业务属性仍在租户分表里。
--
-- ## `active_flag` 与唯一索引（产品口径：同账号同租户**当前**只能有唯一有效关联，可有历史）
--
-- 唯一性只约束**有效**那条：有效行 `active_flag = 1`、已注销行 `active_flag = NULL`。
-- MySQL 的唯一索引**不认为两个 NULL 相等**，因此历史行不会互相冲突，而"同租户同账号的
-- 有效行"永远只有一条。这条性质是刻意依赖的——注意 `t_calendar` 的 GLOBAL 行反过来
-- 用空串避开 NULL（那里要的是"NULL 也参与唯一性"），两处口径不同、各有理由。
CREATE TABLE IF NOT EXISTS p_employee_account_link
(
    id             BIGINT  NOT NULL COMMENT '关联 id（雪花 id，应用侧生成）',
    tenant_id      BIGINT  NOT NULL COMMENT '归属租户（关联是"账号 ↔ 某租户的员工"）',
    account_id     BIGINT  NOT NULL COMMENT '账号 id（p_account 主键，平台级）',
    employee_id    BIGINT  NOT NULL COMMENT '员工 id（12 位编号）',
    status         VARCHAR(16)  NOT NULL COMMENT 'ACTIVE 生效 / REVOKED 已注销（历史，终止态）',
    active_flag    INT          NULL COMMENT '唯一性开关：有效 = 1，已注销 = NULL（NULL 不参与唯一性）',
    linked_at      DATETIME(6)  NOT NULL COMMENT '关联建立时间',
    revoked_at     DATETIME(6)  NULL COMMENT '注销时间；生效中为 NULL',
    revoked_reason VARCHAR(200) NULL COMMENT '注销原因（审计用）',
    opt_created_at  BIGINT       NOT NULL COMMENT '记录首次插入数据库的时间戳',
    opt_modified_at BIGINT       NOT NULL COMMENT '数据最新修改时间戳',
    opt_version     INT          NOT NULL DEFAULT 0 COMMENT '数据修改的版本号',
    opt_deleted     BIGINT       NOT NULL DEFAULT 0 COMMENT '逻辑删除标记：0 未删除，已删除存该行 id',
    PRIMARY KEY (id),
    UNIQUE KEY uk_p_employee_account_link_account (tenant_id, account_id, active_flag),
    UNIQUE KEY uk_p_employee_account_link_employee (tenant_id, employee_id, active_flag),
    KEY idx_p_employee_account_link_account (account_id, status)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT 'staffing 员工-账号关联（平台表，无租户后缀）';
