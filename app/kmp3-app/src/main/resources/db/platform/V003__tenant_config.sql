-- 租户公开配置表（平台库，可重复执行）。
-- 用于支持按域名识别租户后的展示信息、默认语言切换及后续租户级界面风格扩展。

CREATE TABLE IF NOT EXISTS p_tenant_config
(
    tenant_id        BIGINT       NOT NULL COMMENT '租户 id（对应 p_tenant.id）',
    default_locale   VARCHAR(16)  NULL COMMENT '租户默认语言（BCP-47，如 zh-CN / en-US / ko-KR）',
    display_name     VARCHAR(128) NULL COMMENT '对外展示名称（留空时回退 p_tenant.name）',
    welcome_title    VARCHAR(128) NULL COMMENT '自定义登录欢迎标题（留空时使用前端默认文案）',
    welcome_subtitle VARCHAR(255) NULL COMMENT '自定义登录副标题（留空时使用前端默认文案）',
    logo_url         VARCHAR(512) NULL COMMENT '租户 Logo 地址（预留）',
    branding_json    JSON         NULL COMMENT '扩展风格与配置（主题色、背景图、页脚等，预留）',
    opt_created_at   BIGINT       NOT NULL COMMENT '记录首次插入数据库的时间戳',
    opt_modified_at  BIGINT       NOT NULL COMMENT '数据最新修改时间戳',
    opt_version      INT          NOT NULL DEFAULT 0 COMMENT '数据修改的版本号',
    opt_deleted      BIGINT       NOT NULL DEFAULT 0 COMMENT '逻辑删除标记：0 未删除，已删除存该行 id',
    PRIMARY KEY (tenant_id)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT = '租户公开配置';
