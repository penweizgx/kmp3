CREATE TABLE IF NOT EXISTS t_attendance_day (
    id bigint NOT NULL,
    tenant_id bigint NOT NULL,
    campus_id bigint NOT NULL,
    student_id bigint NOT NULL,
    attendance_date date NOT NULL,
    clazz_id bigint NOT NULL,
    membership_id bigint NOT NULL,
    result varchar(16) NULL,
    remark varchar(1000) NULL,
    leave_record_id bigint NULL,
    leave_application_id bigint NULL,
    event_id binary(16) NOT NULL,
    opt_created_at bigint NOT NULL,
    opt_modified_at bigint NOT NULL,
    opt_version int NOT NULL DEFAULT 0,
    opt_deleted bigint NOT NULL DEFAULT 0,
    PRIMARY KEY (id),
    UNIQUE KEY uk_attendance_day (campus_id, student_id, attendance_date),
    KEY idx_attendance_day_clazz (clazz_id, attendance_date),
    KEY idx_attendance_day_student (student_id, attendance_date)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS t_attendance_day_audit (
    id binary(16) NOT NULL,
    tenant_id bigint NOT NULL,
    attendance_id bigint NOT NULL,
    campus_id bigint NOT NULL,
    student_id bigint NOT NULL,
    attendance_date date NOT NULL,
    saved_version bigint NOT NULL,
    occurred_at datetime(6) NOT NULL,
    event_payload json NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_attendance_audit_version (attendance_id, saved_version),
    KEY idx_attendance_audit_student (campus_id, student_id, attendance_date)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS t_attendance_command (
    id binary(16) NOT NULL,
    tenant_id bigint NOT NULL,
    input_fingerprint varchar(64) NOT NULL,
    receipt json NOT NULL,
    PRIMARY KEY (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS t_attendance_student_month (
    id bigint NOT NULL,
    campus_id bigint NOT NULL,
    student_id bigint NOT NULL,
    attendance_month varchar(7) NOT NULL,
    locked bit NOT NULL DEFAULT b'0',
    archive_version bigint NULL,
    last_archive_version bigint NOT NULL DEFAULT 0,
    opt_created_at bigint NOT NULL,
    opt_modified_at bigint NOT NULL,
    opt_version int NOT NULL DEFAULT 0,
    opt_deleted bigint NOT NULL DEFAULT 0,
    PRIMARY KEY (id),
    UNIQUE KEY uk_attendance_student_month (campus_id, student_id, attendance_month)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

SET @student_month_ddl = IF(EXISTS(SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE()
    AND table_name='t_attendance_student_month' AND column_name='last_archive_version'), 'SELECT 1',
    'ALTER TABLE t_attendance_student_month ADD COLUMN last_archive_version BIGINT NOT NULL DEFAULT 0 AFTER archive_version');
PREPARE stmt FROM @student_month_ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

-- D3 请假：申请（待受理由受控测试数据构造，不开放提交端点）。
CREATE TABLE IF NOT EXISTS t_leave_application (
    id bigint NOT NULL,
    tenant_id bigint NOT NULL,
    campus_id bigint NOT NULL,
    student_id bigint NOT NULL,
    from_date date NOT NULL,
    to_date date NOT NULL,
    leave_type varchar(32) NOT NULL,
    reason varchar(1000) NOT NULL,
    source_type varchar(16) NOT NULL,
    status varchar(24) NOT NULL,
    decided_at datetime(6) NULL,
    decided_by bigint NULL,
    decision_reason varchar(1000) NULL,
    opt_created_at bigint NOT NULL,
    opt_modified_at bigint NOT NULL,
    opt_version int NOT NULL DEFAULT 0,
    opt_deleted bigint NOT NULL DEFAULT 0,
    PRIMARY KEY (id),
    KEY idx_leave_application_campus_status (campus_id, status, from_date),
    KEY idx_leave_application_student (student_id, from_date)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- D3 有效请假记录；同源拆分由 parent_record_id 串起。
CREATE TABLE IF NOT EXISTS t_effective_leave (
    id bigint NOT NULL,
    tenant_id bigint NOT NULL,
    campus_id bigint NOT NULL,
    student_id bigint NOT NULL,
    leave_type varchar(32) NOT NULL,
    source_type varchar(16) NOT NULL,
    source_application_id bigint NULL,
    parent_record_id bigint NULL,
    from_date date NOT NULL,
    to_date date NOT NULL,
    status varchar(16) NOT NULL,
    ended_on date NULL,
    opt_created_at bigint NOT NULL,
    opt_modified_at bigint NOT NULL,
    opt_version int NOT NULL DEFAULT 0,
    opt_deleted bigint NOT NULL DEFAULT 0,
    PRIMARY KEY (id),
    KEY idx_effective_leave_campus_status (campus_id, status, from_date),
    KEY idx_effective_leave_student (student_id, from_date),
    KEY idx_effective_leave_source (source_application_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- D3 覆盖日：只物化应考勤日；唯一键保证同一学生同日至多一条有效覆盖。
CREATE TABLE IF NOT EXISTS t_effective_leave_coverage (
    id bigint NOT NULL,
    tenant_id bigint NOT NULL,
    record_id bigint NOT NULL,
    campus_id bigint NOT NULL,
    student_id bigint NOT NULL,
    coverage_date date NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_effective_leave_coverage (campus_id, student_id, coverage_date),
    KEY idx_effective_leave_coverage_record (record_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- D4 学生月归档不可变快照
CREATE TABLE IF NOT EXISTS t_attendance_student_month_snapshot (
    id bigint NOT NULL,
    tenant_id bigint NOT NULL,
    campus_id bigint NOT NULL,
    student_id bigint NOT NULL,
    attendance_month varchar(7) NOT NULL,
    student_month_id bigint NOT NULL,
    archive_version bigint NOT NULL,
    archived_by bigint NOT NULL,
    archived_by_name varchar(100) NULL,
    archived_at datetime(6) NOT NULL,
    calendar_digest varchar(64) NOT NULL,
    snapshot_payload json NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_attendance_month_snapshot (student_month_id, archive_version),
    KEY idx_attendance_month_snapshot_lookup (campus_id, student_id, attendance_month, archive_version)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- D4 学生月归档撤销申请
CREATE TABLE IF NOT EXISTS t_attendance_unlock_request (
    id bigint NOT NULL,
    tenant_id bigint NOT NULL,
    campus_id bigint NOT NULL,
    student_id bigint NOT NULL,
    attendance_month varchar(7) NOT NULL,
    student_month_id bigint NOT NULL,
    target_archive_version bigint NOT NULL,
    status varchar(24) NOT NULL,
    reason varchar(1000) NOT NULL,
    requested_by bigint NOT NULL,
    requested_by_name varchar(100) NULL,
    requested_at datetime(6) NOT NULL,
    decided_by bigint NULL,
    decided_by_name varchar(100) NULL,
    decided_at datetime(6) NULL,
    decision_reason varchar(1000) NULL,
    active_pending_key varchar(128) NULL,
    opt_created_at bigint NOT NULL,
    opt_modified_at bigint NOT NULL,
    opt_version int NOT NULL DEFAULT 0,
    opt_deleted bigint NOT NULL DEFAULT 0,
    PRIMARY KEY (id),
    UNIQUE KEY uk_attendance_unlock_pending (active_pending_key),
    KEY idx_attendance_unlock_campus (campus_id, attendance_month, status),
    KEY idx_attendance_unlock_student (campus_id, student_id, attendance_month)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- D5 班级月度考勤归档报表根
CREATE TABLE IF NOT EXISTS t_attendance_class_report (
    id bigint NOT NULL,
    tenant_id bigint NOT NULL,
    campus_id bigint NOT NULL,
    clazz_id bigint NOT NULL,
    attendance_month varchar(7) NOT NULL,
    latest_version bigint NOT NULL DEFAULT 0,
    stale_flagged bit NOT NULL DEFAULT b'0',
    last_term_id bigint NULL,
    last_grade_level varchar(64) NULL,
    last_published_at datetime(6) NULL,
    last_source_digest varchar(64) NULL,
    opt_created_at bigint NOT NULL,
    opt_modified_at bigint NOT NULL,
    opt_version int NOT NULL DEFAULT 0,
    opt_deleted bigint NOT NULL DEFAULT 0,
    PRIMARY KEY (id),
    UNIQUE KEY uk_attendance_class_report (campus_id, clazz_id, attendance_month),
    KEY idx_attendance_class_report_filter (campus_id, attendance_month, last_term_id, last_grade_level)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- D5 班级月度考勤归档报表不可变版本
CREATE TABLE IF NOT EXISTS t_attendance_class_report_version (
    id bigint NOT NULL,
    tenant_id bigint NOT NULL,
    report_id bigint NOT NULL,
    campus_id bigint NOT NULL,
    clazz_id bigint NOT NULL,
    attendance_month varchar(7) NOT NULL,
    report_version bigint NOT NULL,
    trigger_type varchar(24) NOT NULL,
    generated_by bigint NOT NULL,
    generated_by_name varchar(100) NULL,
    generated_at datetime(6) NOT NULL,
    campus_name varchar(100) NOT NULL,
    clazz_display_name varchar(120) NOT NULL,
    term_id bigint NULL,
    term_name varchar(100) NULL,
    grade_level varchar(64) NULL,
    calendar_digest varchar(64) NOT NULL,
    source_digest varchar(64) NOT NULL,
    payload json NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_attendance_class_report_ver (report_id, report_version),
    KEY idx_attendance_class_report_ver_lookup (campus_id, clazz_id, attendance_month, report_version)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- D5 班级月度考勤报表定时首跑记账
CREATE TABLE IF NOT EXISTS t_attendance_report_schedule_run (
    id bigint NOT NULL,
    tenant_id bigint NOT NULL,
    campus_id bigint NOT NULL,
    clazz_id bigint NOT NULL,
    attendance_month varchar(7) NOT NULL,
    status varchar(24) NOT NULL,
    report_version bigint NULL,
    detail varchar(500) NULL,
    attempted_at datetime(6) NOT NULL,
    finished_at datetime(6) NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_attendance_report_sched (campus_id, clazz_id, attendance_month)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
