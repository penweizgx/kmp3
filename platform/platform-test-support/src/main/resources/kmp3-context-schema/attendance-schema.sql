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
    opt_created_at bigint NOT NULL,
    opt_modified_at bigint NOT NULL,
    opt_version int NOT NULL DEFAULT 0,
    opt_deleted bigint NOT NULL DEFAULT 0,
    PRIMARY KEY (id),
    UNIQUE KEY uk_attendance_student_month (campus_id, student_id, attendance_month)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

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
