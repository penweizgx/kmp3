-- ── platform-outbox 模版表 DDL（真实 MySQL） ───────────────────────────────
-- 表级隔离（ADR-0001）：这里建的是**逻辑模版表**，运行时由 Druid AST 改写把 `t_outbox_event`
-- 指向 `t_outbox_event_<tenantId>`；租户分表由测试用例用 `CREATE TABLE ... LIKE` 克隆
-- （与生产"租户开通时克隆模版表"是同一条路径，见 ADR-0004）。
--
-- 列类型必须与 Hibernate 映射严格一致：测试开启 `ddl-auto=validate`，任何漂移都会在启动期失败。
-- 时间列统一 `DATETIME(6)`（无时区语义，配合 hibernate.jdbc.time_zone=UTC）。
--
-- 与生产迁移脚本的关系：Phase 5 引入正式迁移工具后，本文件的内容应与之保持一致并作为唯一事实来源。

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
