-- 家长手机号-租户索引表（平台库，可重复执行）。
-- 用于登录与工作空间查询时按手机号快速发现家长可进入的租户，避免遍历租户分库（ADR-0009）。

CREATE TABLE IF NOT EXISTS p_guardian_tenant_index
(
    phone                VARCHAR(32) NOT NULL COMMENT '家长手机号（11 位）',
    tenant_id            BIGINT      NOT NULL COMMENT '租户 id（对应 p_tenant.id）',
    active_contact_count INT         NOT NULL DEFAULT 1 COMMENT '该手机号在该租户下有效家长联系人数',
    updated_at           BIGINT      NOT NULL COMMENT '最近更新时间戳（毫秒）',
    PRIMARY KEY (phone, tenant_id),
    KEY idx_guardian_tenant_index_tenant (tenant_id)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT = '家长手机号-租户索引';
