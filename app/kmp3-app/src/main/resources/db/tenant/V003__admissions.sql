CREATE TABLE IF NOT EXISTS t_admission (
    id BIGINT PRIMARY KEY,
    campus_id BIGINT NOT NULL,
    registered_on DATE NOT NULL,
    registered_at DATETIME(6) NOT NULL,
    registered_by BIGINT NOT NULL,
    registered_by_name VARCHAR(150) NOT NULL,
    stage VARCHAR(16) NOT NULL,
    stage_changed_at DATETIME(6) NOT NULL,
    phone VARCHAR(32) NOT NULL,
    phone_key VARCHAR(16) NOT NULL,
    age_years INT NOT NULL,
    age_months INT NULL,
    age_base_month INT NOT NULL,
    birth_month VARCHAR(7) NULL,
    nickname VARCHAR(50) NULL,
    relation VARCHAR(30) NULL,
    area VARCHAR(100) NULL,
    student_id BIGINT NULL,
    enrolled_at DATETIME(6) NULL,
    opt_created_at BIGINT NOT NULL,
    opt_modified_at BIGINT NOT NULL,
    opt_version INT NOT NULL DEFAULT 0,
    opt_deleted BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT ck_admission_stage CHECK (stage IN ('PHONE','VISIT','INTENT','LOST','ENROLLED')),
    CONSTRAINT ck_admission_link CHECK ((stage = 'ENROLLED') = (student_id IS NOT NULL)),
    CONSTRAINT ck_admission_age CHECK (age_years BETWEEN 0 AND 120 AND (age_months IS NULL OR age_months BETWEEN 0 AND 11)),
    KEY ix_admission_registration (campus_id, registered_at, id),
    KEY ix_admission_stage (campus_id, stage, registered_at, id),
    KEY ix_admission_phone (phone_key, campus_id, id),
    KEY ix_admission_age (campus_id, age_base_month, id),
    KEY ix_admission_student (campus_id, student_id, id)
) ENGINE = InnoDB;

CREATE TABLE IF NOT EXISTS t_admission_note (
    id BIGINT PRIMARY KEY,
    admission_id BIGINT NOT NULL,
    created_by BIGINT NOT NULL,
    created_by_name VARCHAR(150) NOT NULL,
    created_at DATETIME(6) NOT NULL,
    body VARCHAR(1000) NOT NULL,
    edited_by BIGINT NULL,
    edited_by_name VARCHAR(150) NULL,
    edited_at DATETIME(6) NULL,
    opt_created_at BIGINT NOT NULL,
    opt_modified_at BIGINT NOT NULL,
    opt_version INT NOT NULL DEFAULT 0,
    opt_deleted BIGINT NOT NULL DEFAULT 0,
    KEY ix_admission_note_created (admission_id, created_at, id)
) ENGINE = InnoDB;

CREATE TABLE IF NOT EXISTS t_admission_stage_log (
    event_id CHAR(36) PRIMARY KEY,
    admission_id BIGINT NOT NULL,
    admission_version INT NOT NULL,
    from_stage VARCHAR(16) NULL,
    to_stage VARCHAR(16) NOT NULL,
    operator_id BIGINT NOT NULL,
    occurred_at DATETIME(6) NOT NULL,
    UNIQUE KEY uk_admission_stage_version (admission_id, admission_version)
) ENGINE = InnoDB;

CREATE TABLE IF NOT EXISTS t_admission_command (
    command_id CHAR(36) PRIMARY KEY,
    operator_id BIGINT NOT NULL,
    request_digest CHAR(64) NOT NULL,
    result_json JSON NULL
) ENGINE = InnoDB;
