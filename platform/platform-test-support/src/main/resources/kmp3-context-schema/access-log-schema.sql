-- 平台全量用户访问日志表（供测试基座初始化平台库）
CREATE TABLE IF NOT EXISTS p_access_log (
    id                   BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '主键',
    request_id           VARCHAR(64)     NOT NULL COMMENT '全链路追踪 ID',
    occurred_at          DATETIME(3)     NOT NULL COMMENT '请求进入时间（UTC）',
    client_ip            VARCHAR(45)     NOT NULL COMMENT '真实客户端 IP',
    ip_country           VARCHAR(64)     NULL     COMMENT '国家/地区',
    ip_province          VARCHAR(64)     NULL     COMMENT '省/州',
    ip_city              VARCHAR(64)     NULL     COMMENT '城市',
    ip_isp               VARCHAR(64)     NULL     COMMENT '运营商',
    access_scope         VARCHAR(16)     NOT NULL COMMENT 'PLATFORM/TENANT/CAMPUS/ANONYMOUS',
    account_id           BIGINT          NULL     COMMENT '账号 ID',
    employee_id          BIGINT          NULL     COMMENT '员工 ID',
    employee_name        VARCHAR(64)     NULL     COMMENT '员工姓名快照',
    platform_admin       TINYINT(1)      NOT NULL DEFAULT 0 COMMENT '是否平台管理员操作',
    requested_tenant_id  VARCHAR(64)     NULL     COMMENT '请求头原始 X-Tenant-Id（保留非法值用于安全审计）',
    resolved_tenant_id   BIGINT          NULL     COMMENT '鉴权通过的真实租户 ID',
    campus_id            BIGINT          NULL     COMMENT '核验通过的校区 ID',
    http_method          VARCHAR(10)     NOT NULL COMMENT 'HTTP 方法',
    host                 VARCHAR(128)    NULL     COMMENT '请求域名',
    request_uri          VARCHAR(512)    NOT NULL COMMENT '原始请求路径',
    route_pattern        VARCHAR(255)    NULL     COMMENT 'Spring MVC 路由模板',
    query_params         VARCHAR(1024)   NULL     COMMENT '脱敏截断后的 Query 参数',
    request_body         VARCHAR(2048)   NULL     COMMENT '脱敏截断后的文本请求体',
    request_bytes        BIGINT          NOT NULL DEFAULT 0 COMMENT '原始请求体字节数',
    user_agent           VARCHAR(512)    NULL     COMMENT 'User-Agent',
    client_type          VARCHAR(16)     NOT NULL DEFAULT 'OTHER' COMMENT 'WEB/MOBILE_H5/WECHAT_MINI/BOT/OTHER',
    referer              VARCHAR(512)    NULL     COMMENT 'Referer',
    http_status          SMALLINT        NOT NULL COMMENT 'HTTP 状态码',
    error_code           VARCHAR(64)     NULL     COMMENT '业务错误码',
    exception_class      VARCHAR(128)    NULL     COMMENT '异常类名（仅运营平台可见）',
    exception_message    VARCHAR(512)    NULL     COMMENT '异常摘要消息（仅运营平台可见）',
    exception_stack      VARCHAR(4000)   NULL     COMMENT '精简脱敏异常堆栈（仅 500 异常采集，仅运营平台可见）',
    duration_ms          INT             NOT NULL COMMENT '耗时（毫秒）',
    response_bytes       BIGINT          NOT NULL DEFAULT 0 COMMENT '响应体字节数',
    is_slow              TINYINT(1)      NOT NULL DEFAULT 0 COMMENT '是否慢请求',
    PRIMARY KEY (id),
    KEY idx_occurred_at (occurred_at),
    KEY idx_tenant_campus_time (resolved_tenant_id, campus_id, occurred_at),
    KEY idx_account_time (account_id, occurred_at),
    KEY idx_ip_time (client_ip, occurred_at),
    KEY idx_route_time (route_pattern(128), occurred_at),
    KEY idx_status_time (http_status, occurred_at),
    KEY idx_slow_time (is_slow, occurred_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='平台全量用户访问日志';

SET @access_log_exc_msg_ddl = IF(
    EXISTS(
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = DATABASE()
          AND table_name = 'p_access_log'
          AND column_name = 'exception_message'
    ),
    'SELECT 1',
    'ALTER TABLE p_access_log ADD COLUMN exception_message VARCHAR(512) NULL COMMENT ''异常摘要消息（仅运营平台可见）'' AFTER exception_class'
);
PREPARE stmt FROM @access_log_exc_msg_ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @access_log_exc_stack_ddl = IF(
    EXISTS(
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = DATABASE()
          AND table_name = 'p_access_log'
          AND column_name = 'exception_stack'
    ),
    'SELECT 1',
    'ALTER TABLE p_access_log ADD COLUMN exception_stack VARCHAR(4000) NULL COMMENT ''精简脱敏异常堆栈（仅 500 异常采集，仅运营平台可见）'' AFTER exception_message'
);
PREPARE stmt FROM @access_log_exc_stack_ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

CREATE TABLE IF NOT EXISTS p_access_log_issue (
    id                    BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '主键',
    source_type           VARCHAR(16)     NOT NULL COMMENT '来源：ACCESS_LOG/MANUAL',
    fingerprint           VARCHAR(64)     NULL     COMMENT '异常指纹（SHA-256，仅 ACCESS_LOG 非空，用于查重聚合）',
    access_log_id         BIGINT UNSIGNED NULL     COMMENT '首次关联的访问日志 ID',
    request_id            VARCHAR(64)     NULL     COMMENT '关联的请求追踪 ID',
    repo_full_name        VARCHAR(128)    NOT NULL COMMENT '目标 GitHub 仓库（owner/repo）',
    issue_number          INT             NOT NULL COMMENT 'GitHub Issue 编号',
    issue_url             VARCHAR(512)    NOT NULL COMMENT 'GitHub Issue HTML 链接',
    issue_title           VARCHAR(255)    NOT NULL COMMENT 'Issue 标题',
    issue_state           VARCHAR(16)     NOT NULL DEFAULT 'OPEN' COMMENT '状态：OPEN/CLOSED',
    issue_type            VARCHAR(32)     NOT NULL DEFAULT 'bug' COMMENT '类型：bug/enhancement/question',
    priority              VARCHAR(16)     NULL     COMMENT '优先级：P0/P1/P2',
    labels                VARCHAR(255)    NULL     COMMENT '逗号分隔的 GitHub 标签',
    occurrence_count      INT             NOT NULL DEFAULT 1 COMMENT '关联或追加评论次数',
    created_by_account_id BIGINT          NULL     COMMENT '创建人平台账号 ID',
    created_at            DATETIME(3)     NOT NULL COMMENT '创建时间（UTC）',
    updated_at            DATETIME(3)     NOT NULL COMMENT '更新时间（UTC）',
    last_synced_at        DATETIME(3)     NULL     COMMENT '最近一次与 GitHub 同步状态时间（UTC）',
    PRIMARY KEY (id),
    UNIQUE KEY uk_issue_repo_number (repo_full_name, issue_number),
    KEY idx_issue_fingerprint_state (fingerprint, issue_state),
    KEY idx_issue_access_log_id (access_log_id),
    KEY idx_issue_created_at (created_at),
    KEY idx_issue_state_created (issue_state, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='平台异常日志转 GitHub Issue 与人工反馈台账';

-- 访问日志小时级预聚合统计表（与 V006__access_log_hourly_stat.sql 保持一致）
CREATE TABLE IF NOT EXISTS p_access_log_hourly_stat (
    id                   BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '主键',
    bucket_hour          DATETIME        NOT NULL COMMENT '统计小时起始时间（UTC，精确到整点）',
    access_scope         VARCHAR(16)     NOT NULL COMMENT 'PLATFORM/TENANT/CAMPUS/ANONYMOUS',
    tenant_key           BIGINT          NOT NULL DEFAULT 0 COMMENT '归一化租户键（空值置 0，用于幂等唯一索引）',
    campus_key           BIGINT          NOT NULL DEFAULT 0 COMMENT '归一化校区键（空值置 0，用于幂等唯一索引）',
    route_pattern        VARCHAR(255)    NOT NULL DEFAULT '' COMMENT '归一化路由模板（未命中回退 URI，空值置空串）',
    ip_country           VARCHAR(64)     NOT NULL DEFAULT '' COMMENT '归一化国家/地区（空值置空串）',
    ip_province          VARCHAR(64)     NOT NULL DEFAULT '' COMMENT '归一化省/州（空值置空串）',
    resolved_tenant_id   BIGINT          NULL     COMMENT '真实租户 ID（用于展示与筛选）',
    campus_id            BIGINT          NULL     COMMENT '真实校区 ID（用于展示与筛选）',
    total_requests       BIGINT          NOT NULL DEFAULT 0 COMMENT '总请求数',
    error_4xx_count      BIGINT          NOT NULL DEFAULT 0 COMMENT '4xx 请求数',
    error_5xx_count      BIGINT          NOT NULL DEFAULT 0 COMMENT '5xx 请求数',
    slow_count           BIGINT          NOT NULL DEFAULT 0 COMMENT '慢请求数',
    total_duration_ms    BIGINT          NOT NULL DEFAULT 0 COMMENT '累计耗时（毫秒）',
    avg_duration_ms      INT             NOT NULL DEFAULT 0 COMMENT '平均耗时（毫秒）',
    p95_duration_ms      INT             NOT NULL DEFAULT 0 COMMENT 'P95 耗时（毫秒）',
    p99_duration_ms      INT             NOT NULL DEFAULT 0 COMMENT 'P99 耗时（毫秒）',
    max_duration_ms      INT             NOT NULL DEFAULT 0 COMMENT '最大耗时（毫秒）',
    unique_ip_count      INT             NOT NULL DEFAULT 0 COMMENT '独立 IP 数',
    unique_account_count INT             NOT NULL DEFAULT 0 COMMENT '独立账号数',
    risk_auth_fail_count BIGINT          NOT NULL DEFAULT 0 COMMENT '401 鉴权失败计数',
    risk_scan_404_count  BIGINT          NOT NULL DEFAULT 0 COMMENT '404 探测计数',
    risk_forbidden_count BIGINT          NOT NULL DEFAULT 0 COMMENT '403 或跨租户越权探测计数',
    updated_at           DATETIME(3)     NOT NULL COMMENT '聚合更新时间（UTC）',
    PRIMARY KEY (id),
    UNIQUE KEY uk_hourly_stat_bucket_dim (bucket_hour, access_scope, tenant_key, campus_key, route_pattern, ip_country, ip_province),
    KEY idx_hourly_stat_time (bucket_hour),
    KEY idx_hourly_stat_tenant_campus_time (tenant_key, campus_key, bucket_hour),
    KEY idx_hourly_stat_route_time (route_pattern(128), bucket_hour)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='访问日志小时级预聚合统计';
