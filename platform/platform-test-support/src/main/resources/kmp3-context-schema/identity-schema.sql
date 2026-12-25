-- ── identity-access 模版表 DDL（真实 MySQL，Phase 0.7.4） ────────────────────
--
-- 表级隔离（ADR-0001）：
--   * `p_account` / `p_resource` / `p_platform_operator` 是**平台级**表（`p_` 前缀，永不加租户后缀）——
--     手机号全局唯一、一个账号可进入多个租户，放进租户分表会让跨租户身份无法收敛；
--     权限码目录同理（代码定义的全局契约，不是租户数据）；
--     平台授权同理（'他是不是平台管理员'必须能在任何租户之外回答）。
--   * `t_role` / `t_role_resource` 是**租户级**模版表：运行时由 Druid AST 改写把
--     `t_role` 指向 `t_role_<tenantId>`；租户分表由测试用 `CREATE TABLE ... LIKE`
--     克隆（与生产"租户开通克隆模版表"同一路径，见 ADR-0004）。
--     `t_role_resource` 是 `t_role` 的 `@ElementCollection` 集合表，
--     **必须与宿主同前缀**，否则平台的启动校验会拒绝启动（ADR-0005 §8 实测结论）。
--
-- 列类型与实体映射严格一致：测试开启 `ddl-auto=validate`，任何漂移都会在启动期失败。
-- 时间列统一 `DATETIME(6)`（无时区语义，配合 `hibernate.jdbc.time_zone=UTC`）。
-- 布尔列用 `BIT(1)`（Hibernate 的 MySQL 方言把 `Boolean` 映射为 `bit`，而不是 `tinyint(1)`）。
--
-- 与生产迁移脚本的关系：Phase 5 引入正式迁移工具后，本文件的内容应与之保持一致并作为唯一事实来源。
--
-- ⚠️ 从 Phase 0.5 时代沿用下来的开发库需要**一次性**清理（`CREATE TABLE IF NOT EXISTS` 不会替换已存在的表）：
-- Phase 0.7 之前 platform-persistence 的探针玩具表也叫 `p_account (id, name)`，改名成
-- `p_probe_account` 之后，旧库里那张残留表仍在，会让本文件的 CREATE 静默跳过，
-- 随后 `ddl-auto=validate` 报 "missing column [id] in table [p_account]"。
-- 修复：`DROP TABLE IF EXISTS p_account;` 后重跑测试（CI 用全新库，不受影响）。
--
-- ⚠️ 2026-09 起主键列统一为 `id`（原 `account_id`）、审计列统一为 `opt_*` 四列；
-- 沿用旧开发库的实例需执行 `scripts/migrate-entity-keys.sh`（幂等，保数据）。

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

CREATE TABLE IF NOT EXISTS p_account
(
    id                    BIGINT  NOT NULL COMMENT '账号 id（雪花 id，应用侧生成）',
    phone                 VARCHAR(32)  NOT NULL,
    credential_algo       VARCHAR(32)  NOT NULL,
    credential_hash       VARCHAR(100) NOT NULL,
    credential_salt       VARCHAR(64)  NULL,
    email                 VARCHAR(128) NULL,
    phone_verified        BIT(1)       NOT NULL,
    disabled              BIT(1)       NOT NULL,
    registered_at         DATETIME(6)  NOT NULL,
    credential_changed_at DATETIME(6)  NULL,
    opt_created_at        BIGINT       NOT NULL COMMENT '记录首次插入数据库的时间戳',
    opt_modified_at       BIGINT       NOT NULL COMMENT '数据最新修改时间戳',
    opt_version           INT          NOT NULL DEFAULT 0 COMMENT '数据修改的版本号',
    opt_deleted           BIGINT       NOT NULL DEFAULT 0 COMMENT '逻辑删除标记：0 未删除，已删除存该行 id',
    PRIMARY KEY (id),
    -- "手机号全局唯一"的**并发兜底**：处理器预检查挡不住并发，
    -- 这条唯一索引才是真正的保证（处理器会把冲突翻译成"手机号已被占用"）。
    --
    -- 带上 `opt_deleted` 是为了"**一个有效 + 任意多条历史**"：已删除行的 `opt_deleted`
    -- 存的是它自己的 id（彼此不同），因此注销过的手机号可以重新注册，历史行也留得住。
    -- 若写成布尔 0/1，同一手机号第二次注销就会撞这条键。
    UNIQUE KEY uk_p_account_phone (phone, opt_deleted)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4;

-- ── UI 资源树 / 权限码目录（2026-09-23 由扁平清单升级为树） ──────────────────
--
-- 这张表同时承担两件事，这是刻意的：
--   ① **权限码目录**：`permission_code` 列是角色绑定的对象（`t_role_resource.resource_code`
--      指向它），也是 `@PreAuthorize` 里的字面量；
--   ② **前端菜单树**：`type`/`parent_code`/`route`/`component`/`icon` 描述页面结构。
-- 合成一张表的理由：菜单与权限码**本来就一一对应**（一个按钮一个码），
-- 拆成两张就是两张永远要同步的表，而"菜单有码、目录没码"这类不一致只在运行期暴露。
--
-- ## 两个标识（见 `ResourceNode` 的 KDoc）
--   code            树节点标识（点分路径 `staff.employee.create`，不含冒号）
--   permission_code 权限码（冒号三段 `staff:employee:create`），**可空**
-- 目录节点不携带权限码；菜单可空（空 = 登录即可见）；按钮必填。由 `ResourceTreeRules` 守卫。
--
-- ## 为什么主键仍是 `code`（自然键，AGENTS.md 登记的例外之一）
-- 它是代码里的字面量（树的父子引用、前端按钮渲染开关），改成代理 id 会凭空引入一个
-- 没人用的主键，而父子引用还得再存一份 code。
--
-- ## 为什么这张表**不带** `opt_*` 四列
-- 它是**代码定义的目录表**（自然主键），AGENTS.md 明确"自然主键目录表与联合主键集合表不带"。
-- 版本控制由代码（Git）承担，不由乐观锁承担：表里的内容是投影，任何人工改动都会被下次启动覆盖。
CREATE TABLE IF NOT EXISTS p_resource
(
    code            VARCHAR(100) NOT NULL COMMENT '树节点标识（点分路径，不含冒号）',
    type            VARCHAR(16)  NOT NULL COMMENT 'DIRECTORY 目录 / MENU 菜单 / BUTTON 按钮',
    parent_code     VARCHAR(100) NULL     COMMENT '父节点标识；根为 NULL',
    name            VARCHAR(100) NOT NULL COMMENT '展示名',
    icon            VARCHAR(64)  NULL     COMMENT '图标名（仅目录/菜单）。存名字而非 URL',
    route           VARCHAR(200) NULL     COMMENT '页面路由（仅菜单）',
    component       VARCHAR(200) NULL     COMMENT '页面组件标识（仅菜单）',
    visible         BIT(1)       NOT NULL COMMENT '是否在菜单中展示（仅菜单）；平台级开关',
    sort            INT          NOT NULL DEFAULT 0 COMMENT '同级排序',
    permission_code VARCHAR(100) NULL     COMMENT '权限码（菜单可空、按钮必填）；角色绑定的是它',
    tier            VARCHAR(16)  NOT NULL COMMENT 'PLATFORM 平台层 / TENANT 租户层',
    source          VARCHAR(16)  NOT NULL DEFAULT 'CODE' COMMENT 'CODE 代码目录 / MANUAL 后台维护',
    registered_at   DATETIME(6)  NOT NULL COMMENT '最近一次登记时间',
    retired_at      DATETIME(6)  NULL     COMMENT '从代码声明中移除的时间；保留历史解释力',
    PRIMARY KEY (code),
    KEY idx_p_resource_parent (parent_code),
    KEY idx_p_resource_permission (permission_code)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4;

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

-- ── 角色模板注册表（2026-10-03，S1：出厂声明 + 平台表 + 启动登记）────────────────
--
-- 它解决什么：租户角色**默认不落权限码快照**，只持有一条对模板的引用；解析时现取模板
-- 当前的码集合。于是"目录新增一条权限码"对未定制租户下一次请求即生效——不再需要
-- 任何跨租户数据动作（实测过的病：2026-10-02 新增的 org:node:config-read 一个租户都没拿到）。
--
-- 三张表都是**平台级**（`p_` 前缀，无租户后缀，因此**永远不会**被克隆成租户分表）：
--   * `p_role_template`           模板本体（主键是业务自然键 `template_code`）
--   * `p_role_template_resource`  模板的**显式**码集合（`@ElementCollection`）；集合表必须与宿主同前缀
--   * `p_role_template_retained`  模板的保留码（RC-9 自锁守卫清单；同样是集合表）
--
-- ## 为什么这三张表**不带** `opt_*` 四列
-- 与 `p_resource` 完全同类：**自然主键的代码声明注册表**——主键就是业务标识
-- （`template_code` 写进租户角色行，是跨层引用键），内容由代码清单与启动登记器 upsert 维护。
-- AGENTS.md / ADR-0005 §14(2) 的适用范围写明：「会被 UPDATE 的**业务实体**（有单列 id 主键）
-- 带这四列」，而**自然主键目录表与联合主键集合表不带**；版本控制由代码（Git）承担，
-- 不由乐观锁承担。登记时间落在业务列 `registered_at` 上（与 `p_resource.registered_at` 同名同义）。
--
-- ## 为什么保留码要单独一张集合表
-- 保留码**不一定**是模板显式码集合的子集：`tpl.tenant-admin` 是规则式全集，
-- 它在 `p_role_template_resource` 里**没有任何行**，却声明了保留码 `identity:role:manage`。
-- 因此不能靠"码行上的一个标志位"表达，只能单独落一张表。
CREATE TABLE IF NOT EXISTS p_role_template
(
    template_code       VARCHAR(100) NOT NULL COMMENT '模板标识（点分小写路径，根段 tpl，如 tpl.tenant-admin）',
    role_code           VARCHAR(64)  NOT NULL COMMENT '采用时写入租户角色的 code；全局唯一（含退役行，TM-1）',
    name                VARCHAR(100) NOT NULL COMMENT '模板名（采用时拷贝为角色 name，AD-4）；运营可改的展示字段',
    description         VARCHAR(500) NULL     COMMENT '适用说明（展示字段）',
    tier                VARCHAR(16)  NOT NULL COMMENT 'PLATFORM 平台层 / TENANT 租户层；不可变（TM-6）',
    tenant_usable       BIT(1)       NOT NULL COMMENT '是否可被租户采用；true ⇒ tier 必须 TENANT（TM-2）',
    tenant_customizable BIT(1)       NOT NULL COMMENT '采用时写入角色的 customizable（AD-4）',
    is_assignable       BIT(1)       NOT NULL COMMENT '采用时写入角色的 is_assignable（AD-4）',
    source              VARCHAR(16)  NOT NULL COMMENT 'BUILTIN 代码声明 / MANUAL 总控后台维护；BUILTIN 的码集合不可后台改（T-INV-8）',
    status              VARCHAR(16)  NOT NULL COMMENT 'ACTIVE 在架 / RETIRED 退役（退役行保留，T-INV-10）',
    code_set_kind       VARCHAR(24)  NOT NULL DEFAULT 'EXPLICIT' COMMENT 'EXPLICIT 显式码 / ALL_TENANT_CODES 规则式全集（不落任何码行，T-INV-11）',
    registered_at       DATETIME(6)  NOT NULL COMMENT '最近一次登记（写入）时间',
    retired_at          DATETIME(6)  NULL     COMMENT '最近一次退役时间；退役行保留，不物理删除',
    PRIMARY KEY (template_code),
    -- `roleCode` 全局唯一（含退役行）：退役的模板仍占着 roleCode，
    -- 否则新模板采用时会与历史租户角色撞 code（角色 code 在租户内唯一）。
    UNIQUE KEY uk_p_role_template_role_code (role_code),
    -- 租户模板清单（RM3/RM2）的过滤条件；`ACTIVE + tenantUsable + TENANT` 三列同序。
    KEY idx_p_role_template_usable (status, tenant_usable, tier)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4;

-- 模板的**显式**码集合。`code_set_kind = ALL_TENANT_CODES` 的模板在这里**没有任何行**
-- （它的码在解析期从内存目录现取）："形态是全集却存在码行"是非法数据，仓储装配时必须 fail-fast。
CREATE TABLE IF NOT EXISTS p_role_template_resource
(
    template_code VARCHAR(100) NOT NULL,
    resource_code VARCHAR(100) NOT NULL,
    PRIMARY KEY (template_code, resource_code)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4;

-- 模板的保留码（RC-9：定制该模板建出的角色时不得移除的码）。与模板显式码集合**无关**：
-- 规则式全集的模板没有码行，却可以有保留码。
CREATE TABLE IF NOT EXISTS p_role_template_retained
(
    template_code VARCHAR(100) NOT NULL,
    resource_code VARCHAR(100) NOT NULL,
    PRIMARY KEY (template_code, resource_code)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4;

-- ── 平台授权（2026-10-04 平台管理员 / Phase 4.4） ────────────────────────────
--
-- 一行 = "把某个**内置平台角色**授予某个账号"。平台角色与租户角色是两回事：
--   * 租户角色（`t_role`）解析的是 `tier = TENANT` 的码，前提是"账号在本租户有员工关系"；
--     而平台管理员恰恰**没有**员工关系，且平台级请求（开租户、列租户）连租户都还不存在；
--   * 平台角色落在这张**平台表**上，因此"他是不是平台管理员"在没有租户上下文时也能回答
--     （登录、每个请求各一次点查）。
--
-- ## 为什么是与 `p_account` 分开的一张表，而不是账号上的一个布尔列
--   ① 撤销不动账号：账号还能继续以普通员工身份使用，只是失去平台身份；
--   ② 可审计：谁在什么时候授予、为什么（`granted_by_account_id` / `remark`）——
--      "某账号被改成平台管理员"这件事在事故复盘时是第一个要被回答的问题，布尔列答不了。
--   ③ 将来可以有多个平台角色（今天只有 `platform-admin`），列结构不必再改。
--
-- ## 唯一键为什么带 `opt_deleted`
-- 与 `uk_p_account_phone` 同一口径："**一个有效 + 任意多条历史**"。
-- 撤销后再授权会新增一行（`opt_deleted` 各存自己的 id ⇒ 彼此不同），
-- 于是"他曾经是平台管理员、在某时刻不是了、后来又重开"这段历史留得住。
-- 若写成布尔 0/1，第二次授权就会撞键。
--
-- ## 授权怎么产生
-- **只有运维 SQL**（`docs/RUNBOOK.md` 的"登记/撤销平台管理员"）：不提供 API，
-- 因为"授予平台管理员"这个动作本身需要一个比平台管理员更强的身份来把关，而那个身份不存在。
--
-- ⚠️ 时间列语义与其它表一致：`granted_at` 是**业务语义**时间（授权生效时刻），
-- 与 `opt_created_at`（技术时间戳）刻意分开。
CREATE TABLE IF NOT EXISTS p_platform_operator
(
    id                    BIGINT      NOT NULL COMMENT '行 id（手工插入时可用 account_id，只要全局唯一）',
    account_id            BIGINT      NOT NULL COMMENT '被授权的账号 id（p_account.id）',
    role_code             VARCHAR(64) NOT NULL COMMENT '平台角色 code；今天只有 platform-admin（未知 code 一律视为非管理员）',
    enabled               BIT(1)      NOT NULL COMMENT '是否生效；撤销置 0 并保留行做审计',
    granted_at            DATETIME(6) NOT NULL COMMENT '授权生效时间',
    granted_by_account_id BIGINT      NULL     COMMENT '授权人账号 id；运维手工插入时为 NULL',
    remark                VARCHAR(255) NULL    COMMENT '备注（写清为什么给他开）',
    opt_created_at        BIGINT      NOT NULL COMMENT '记录首次插入数据库的时间戳',
    opt_modified_at       BIGINT      NOT NULL COMMENT '数据最新修改时间戳',
    opt_version           INT         NOT NULL DEFAULT 0 COMMENT '数据修改的版本号',
    opt_deleted           BIGINT      NOT NULL DEFAULT 0 COMMENT '逻辑删除标记：0 未删除，已删除存该行 id',
    PRIMARY KEY (id),
    UNIQUE KEY uk_p_platform_operator (account_id, role_code, opt_deleted)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4;
