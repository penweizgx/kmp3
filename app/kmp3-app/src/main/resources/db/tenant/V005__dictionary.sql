CREATE TABLE IF NOT EXISTS t_dict_item_override (
    id            BIGINT       NOT NULL PRIMARY KEY,
    tenant_id     BIGINT       NOT NULL,
    dict_code     VARCHAR(64)  NOT NULL,
    item_code     VARCHAR(64)  NOT NULL,
    source        VARCHAR(16)  NOT NULL COMMENT 'OVERRIDE / CUSTOM',
    default_label VARCHAR(128) NULL COMMENT 'NULL 表示继承平台基线',
    sort_order    INT          NULL,
    tag_color     VARCHAR(32)  NULL,
    extra_json    JSON         NULL,
    enabled       TINYINT(1)   NULL,
    version       BIGINT       NOT NULL DEFAULT 0,
    created_at    DATETIME(3)  NOT NULL,
    updated_at    DATETIME(3)  NOT NULL,
    UNIQUE KEY uk_t_dict_override (tenant_id, dict_code, item_code),
    KEY idx_t_dict_override_dict (tenant_id, dict_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS t_dict_item_override_i18n (
    id            BIGINT       NOT NULL PRIMARY KEY,
    tenant_id     BIGINT       NOT NULL,
    override_id   BIGINT       NOT NULL,
    locale        VARCHAR(16)  NOT NULL,
    label         VARCHAR(128) NOT NULL,
    UNIQUE KEY uk_t_dict_override_i18n (tenant_id, override_id, locale)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
