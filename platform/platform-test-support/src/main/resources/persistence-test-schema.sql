-- ── platform-persistence 测试用模版表 DDL（真实 MySQL） ─────────────────────
-- 只服务于 `TenantRoutingIntegrationTest` 的实体（TestBill / TestAccount）。
-- 列类型与实体映射严格一致：测试开启 `ddl-auto=validate`，漂移会在启动期暴露。
-- 租户分表（`t_probe_finance_bill_<testTenant>`）由测试用例 `CREATE TABLE ... LIKE` 克隆。

CREATE TABLE IF NOT EXISTS t_probe_finance_bill (
    id      BIGINT       NOT NULL,
    bill_no VARCHAR(255) NOT NULL,
    PRIMARY KEY (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4;

-- `opt_*` 四列标准的探针表（ADR-0005 §14）：列名/类型与 OptAuditedEntity 严格一致，
-- 否则 ddl-auto=validate 会在启动期就报出来（这正是要它做的事）。
CREATE TABLE IF NOT EXISTS t_map_opt_audit (
    id              BIGINT NOT NULL,
    probe_name      VARCHAR(64) NOT NULL,
    opt_created_at  BIGINT      NOT NULL COMMENT '记录首次插入数据库的时间戳',
    opt_modified_at BIGINT      NOT NULL COMMENT '数据最新修改时间戳',
    opt_version     INT         NOT NULL DEFAULT 0 COMMENT '数据修改的版本号',
    opt_deleted     BIGINT      NOT NULL DEFAULT 0 COMMENT '逻辑删除标记：0 未删除，已删除存该行 id',
    PRIMARY KEY (id),
    -- 与 p_account 的 uk_p_account_phone 同形状：唯一键里带上 opt_deleted，
    -- 于是"一条有效 + 任意多条已删除"可以共存（已删除行存的是各自的 id，彼此不同）。
    UNIQUE KEY uk_map_opt_audit_name (probe_name, opt_deleted)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4;

CREATE TABLE IF NOT EXISTS p_probe_account (
    id   BIGINT       NOT NULL,
    name VARCHAR(255) NOT NULL,
    PRIMARY KEY (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4;
