-- V007: 访问日志异常堆栈扩展列 & GitHub Issue 关联与独立反馈台账表（归属平台库 p_*，支持 Flyway 幂等重入）
SET @exception_message_ddl = IF(
    EXISTS(
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = DATABASE()
          AND table_name = 'p_access_log'
          AND column_name = 'exception_message'
    ),
    'SELECT 1',
    'ALTER TABLE p_access_log ADD COLUMN exception_message VARCHAR(512) NULL COMMENT ''异常摘要消息（仅运营平台可见）'' AFTER exception_class'
);
PREPARE stmt FROM @exception_message_ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @exception_stack_ddl = IF(
    EXISTS(
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = DATABASE()
          AND table_name = 'p_access_log'
          AND column_name = 'exception_stack'
    ),
    'SELECT 1',
    'ALTER TABLE p_access_log ADD COLUMN exception_stack VARCHAR(4000) NULL COMMENT ''精简脱敏异常堆栈（仅 500 异常采集，仅运营平台可见）'' AFTER exception_message'
);
PREPARE stmt FROM @exception_stack_ddl;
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
