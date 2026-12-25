-- 平台库初始结构，在 kmp_platform 中执行。

CREATE TABLE IF NOT EXISTS p_tenant
(
    id                 BIGINT  NOT NULL COMMENT '租户 id（7 位编号，1000001 起）',
    name               VARCHAR(128) NOT NULL COMMENT '机构名称',
    instance_key       VARCHAR(64) NOT NULL DEFAULT 'default' COMMENT 'MySQL 实例配置键',
    address            VARCHAR(255) NULL COMMENT '机构地址',
    status             VARCHAR(16)  NOT NULL COMMENT 'ONBOARDING/ACTIVE/SUSPENDED/CLOSED',
    creator_account_id BIGINT  NOT NULL COMMENT '创建者（管理员）账号 id',
    registered_at      DATETIME(6)  NOT NULL COMMENT '入驻受理时间',
    activated_at       DATETIME(6)  NULL COMMENT '激活时间',
    opt_created_at     BIGINT       NOT NULL COMMENT '记录首次插入数据库的时间戳',
    opt_modified_at    BIGINT       NOT NULL COMMENT '数据最新修改时间戳',
    opt_version        INT          NOT NULL DEFAULT 0 COMMENT '数据修改的版本号',
    opt_deleted        BIGINT       NOT NULL DEFAULT 0 COMMENT '逻辑删除标记：0 未删除，已删除存该行 id',
    PRIMARY KEY (id),
    KEY idx_p_tenant_creator (creator_account_id),
    KEY idx_p_tenant_status (status)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT ='租户注册表';

CREATE TABLE IF NOT EXISTS p_onboarding_case
(
    id             BIGINT NOT NULL COMMENT '入驻案 id（雪花 id）',
    tenant_id      BIGINT NOT NULL COMMENT '关联租户 id',
    required_steps JSON        NOT NULL COMMENT '必需步骤集合（JSON 数组）',
    reports        JSON        NOT NULL COMMENT '步骤回报时间线（RM2 steps JSON[]）',
    finalized_at   DATETIME(6) NULL COMMENT '入驻案结束时间',
    opt_created_at  BIGINT      NOT NULL COMMENT '记录首次插入数据库的时间戳',
    opt_modified_at BIGINT      NOT NULL COMMENT '数据最新修改时间戳',
    opt_version     INT         NOT NULL DEFAULT 0 COMMENT '数据修改的版本号',
    opt_deleted     BIGINT      NOT NULL DEFAULT 0 COMMENT '逻辑删除标记：0 未删除，已删除存该行 id',
    PRIMARY KEY (id),
    KEY idx_p_onboarding_case_tenant (tenant_id, finalized_at)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT ='租户入驻案';

CREATE TABLE IF NOT EXISTS p_seq_counter
(
    name     VARCHAR(64) NOT NULL COMMENT '序列名（同一张表服务多种序列）',
    next_val BIGINT      NOT NULL COMMENT '下一个待发放的值',
    PRIMARY KEY (name)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT ='平台序列计数器';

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

CREATE TABLE IF NOT EXISTS p_role_template_resource
(
    template_code VARCHAR(100) NOT NULL,
    resource_code VARCHAR(100) NOT NULL,
    PRIMARY KEY (template_code, resource_code)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4;

CREATE TABLE IF NOT EXISTS p_role_template_retained
(
    template_code VARCHAR(100) NOT NULL,
    resource_code VARCHAR(100) NOT NULL,
    PRIMARY KEY (template_code, resource_code)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4;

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
  DEFAULT CHARSET = utf8mb4 COMMENT 'staffing 员工-账号关联';

CREATE TABLE IF NOT EXISTS p_outbox_event (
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

CREATE TABLE IF NOT EXISTS p_consumed_event (
    id          BIGINT       NOT NULL AUTO_INCREMENT,
    event_id    VARCHAR(36)  NOT NULL,
    consumer    VARCHAR(100) NOT NULL,
    consumed_at DATETIME(6)  NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_p_consumed_event (event_id, consumer)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4;

CREATE TABLE IF NOT EXISTS p_outbox_tenant_hint (
    event_id   VARCHAR(36) NOT NULL,
    tenant_id  BIGINT NOT NULL,
    created_at DATETIME(6) NOT NULL,
    PRIMARY KEY (event_id),
    KEY idx_p_outbox_tenant_hint_tenant (tenant_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4;
