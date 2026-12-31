-- D4/D5：学生月归档快照、撤销审批、班月报表及冻结打印矩阵、定时首跑记账与学籍班级来源修订锚点（可重复执行）。

SET @student_month_ddl = IF(EXISTS(SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE()
    AND table_name='t_attendance_student_month' AND column_name='last_archive_version'), 'SELECT 1',
    'ALTER TABLE t_attendance_student_month ADD COLUMN last_archive_version BIGINT NOT NULL DEFAULT 0 AFTER archive_version');
PREPARE stmt FROM @student_month_ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

CREATE TABLE IF NOT EXISTS t_enrollment_clazz_rev (
    id BIGINT NOT NULL,
    clazz_id BIGINT NOT NULL,
    revision BIGINT NOT NULL DEFAULT 0,
    PRIMARY KEY (id),
    UNIQUE KEY uk_enrollment_clazz_rev (clazz_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='enrollment 班级考勤来源修订锚点';

CREATE TABLE IF NOT EXISTS t_attendance_student_month_snapshot (
    id BIGINT NOT NULL,
    tenant_id BIGINT NOT NULL,
    campus_id BIGINT NOT NULL,
    student_id BIGINT NOT NULL,
    attendance_month VARCHAR(7) NOT NULL,
    student_month_id BIGINT NOT NULL,
    archive_version BIGINT NOT NULL,
    archived_by BIGINT NOT NULL,
    archived_by_name VARCHAR(100) NULL,
    archived_at DATETIME(6) NOT NULL,
    calendar_digest VARCHAR(64) NOT NULL,
    snapshot_payload JSON NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_attendance_month_snapshot (student_month_id, archive_version),
    KEY idx_attendance_month_snapshot_lookup (campus_id, student_id, attendance_month, archive_version)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='学生月归档不可变快照';

CREATE TABLE IF NOT EXISTS t_attendance_unlock_request (
    id BIGINT NOT NULL,
    tenant_id BIGINT NOT NULL,
    campus_id BIGINT NOT NULL,
    student_id BIGINT NOT NULL,
    attendance_month VARCHAR(7) NOT NULL,
    student_month_id BIGINT NOT NULL,
    target_archive_version BIGINT NOT NULL,
    status VARCHAR(24) NOT NULL,
    reason VARCHAR(1000) NOT NULL,
    requested_by BIGINT NOT NULL,
    requested_by_name VARCHAR(100) NULL,
    requested_at DATETIME(6) NOT NULL,
    decided_by BIGINT NULL,
    decided_by_name VARCHAR(100) NULL,
    decided_at DATETIME(6) NULL,
    decision_reason VARCHAR(1000) NULL,
    active_pending_key VARCHAR(128) NULL,
    opt_created_at BIGINT NOT NULL,
    opt_modified_at BIGINT NOT NULL,
    opt_version INT NOT NULL DEFAULT 0,
    opt_deleted BIGINT NOT NULL DEFAULT 0,
    PRIMARY KEY (id),
    UNIQUE KEY uk_attendance_unlock_pending (active_pending_key),
    KEY idx_attendance_unlock_campus (campus_id, attendance_month, status),
    KEY idx_attendance_unlock_student (campus_id, student_id, attendance_month)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='学生月归档撤销申请';

CREATE TABLE IF NOT EXISTS t_attendance_class_report (
    id BIGINT NOT NULL,
    tenant_id BIGINT NOT NULL,
    campus_id BIGINT NOT NULL,
    clazz_id BIGINT NOT NULL,
    attendance_month VARCHAR(7) NOT NULL,
    latest_version BIGINT NOT NULL DEFAULT 0,
    stale_flagged BIT NOT NULL DEFAULT b'0',
    last_term_id BIGINT NULL,
    last_grade_level VARCHAR(64) NULL,
    last_published_at DATETIME(6) NULL,
    last_source_digest VARCHAR(64) NULL,
    opt_created_at BIGINT NOT NULL,
    opt_modified_at BIGINT NOT NULL,
    opt_version INT NOT NULL DEFAULT 0,
    opt_deleted BIGINT NOT NULL DEFAULT 0,
    PRIMARY KEY (id),
    UNIQUE KEY uk_attendance_class_report (campus_id, clazz_id, attendance_month),
    KEY idx_attendance_class_report_filter (campus_id, attendance_month, last_term_id, last_grade_level)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='班级月度考勤归档报表根';

CREATE TABLE IF NOT EXISTS t_attendance_class_report_version (
    id BIGINT NOT NULL,
    tenant_id BIGINT NOT NULL,
    report_id BIGINT NOT NULL,
    campus_id BIGINT NOT NULL,
    clazz_id BIGINT NOT NULL,
    attendance_month VARCHAR(7) NOT NULL,
    report_version BIGINT NOT NULL,
    trigger_type VARCHAR(24) NOT NULL,
    generated_by BIGINT NOT NULL,
    generated_by_name VARCHAR(100) NULL,
    generated_at DATETIME(6) NOT NULL,
    campus_name VARCHAR(100) NOT NULL,
    clazz_display_name VARCHAR(120) NOT NULL,
    term_id BIGINT NULL,
    term_name VARCHAR(100) NULL,
    grade_level VARCHAR(64) NULL,
    calendar_digest VARCHAR(64) NOT NULL,
    source_digest VARCHAR(64) NOT NULL,
    payload JSON NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_attendance_class_report_ver (report_id, report_version),
    KEY idx_attendance_class_report_ver_lookup (campus_id, clazz_id, attendance_month, report_version)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='班级月度考勤归档报表不可变版本';

CREATE TABLE IF NOT EXISTS t_attendance_report_schedule_run (
    id BIGINT NOT NULL,
    tenant_id BIGINT NOT NULL,
    campus_id BIGINT NOT NULL,
    clazz_id BIGINT NOT NULL,
    attendance_month VARCHAR(7) NOT NULL,
    status VARCHAR(24) NOT NULL,
    report_version BIGINT NULL,
    detail VARCHAR(500) NULL,
    attempted_at DATETIME(6) NOT NULL,
    finished_at DATETIME(6) NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_attendance_report_sched (campus_id, clazz_id, attendance_month)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='班级月度考勤报表定时首跑记账';
