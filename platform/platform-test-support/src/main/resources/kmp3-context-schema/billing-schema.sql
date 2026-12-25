CREATE TABLE IF NOT EXISTS t_billing_campus_config (
    id BIGINT PRIMARY KEY,
    version BIGINT NOT NULL,
    campus_id BIGINT NOT NULL,
    payload JSON NOT NULL,
    UNIQUE KEY uk_billing_config_campus (campus_id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS t_billing_subject (
    id BIGINT PRIMARY KEY,
    version BIGINT NOT NULL,
    campus_id BIGINT NOT NULL,
    payload JSON NOT NULL,
    KEY ix_billing_subject_campus (campus_id, id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS t_billing_rate (
    id BIGINT PRIMARY KEY,
    version BIGINT NOT NULL,
    campus_id BIGINT NOT NULL,
    subject_id BIGINT NOT NULL,
    payload JSON NOT NULL,
    KEY ix_billing_rate_subject (campus_id, subject_id, id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS t_billing_account (
    id BIGINT PRIMARY KEY,
    version BIGINT NOT NULL,
    campus_id BIGINT NOT NULL,
    student_id BIGINT NULL,
    admission_id BIGINT NULL,
    payload JSON NOT NULL,
    UNIQUE KEY uk_billing_account_student (campus_id, student_id),
    UNIQUE KEY uk_billing_account_admission (campus_id, admission_id),
    CONSTRAINT ck_billing_account_owner CHECK ((student_id IS NULL) <> (admission_id IS NULL))
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS t_billing_plan_segment (
    id BIGINT PRIMARY KEY,
    version BIGINT NOT NULL,
    account_id BIGINT NOT NULL,
    subject_id BIGINT NOT NULL,
    rate_id BIGINT NOT NULL,
    start_on DATE NOT NULL,
    end_on DATE NULL,
    payload JSON NOT NULL,
    KEY ix_billing_plan_account_subject (account_id, subject_id, start_on, end_on),
    KEY ix_billing_plan_rate (rate_id, start_on, account_id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS t_billing_document (
    id BIGINT PRIMARY KEY,
    version BIGINT NOT NULL,
    account_id BIGINT NOT NULL,
    student_id BIGINT NULL,
    admission_id BIGINT NULL,
    campus_id BIGINT NOT NULL,
    clazz_id BIGINT NULL,
    kind VARCHAR(24) NOT NULL,
    business_date DATE NOT NULL,
    operator_id BIGINT NOT NULL,
    original_doc_id BIGINT NULL,
    payload JSON NOT NULL,
    KEY ix_billing_document_campus_date (campus_id, business_date, id),
    KEY ix_billing_document_student (campus_id, student_id, business_date, id),
    KEY ix_billing_document_original (original_doc_id),
    KEY ix_billing_document_admission (campus_id, admission_id, business_date, id),
    CONSTRAINT ck_billing_document_owner CHECK ((student_id IS NULL) <> (admission_id IS NULL))
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS t_billing_line (
    id BIGINT PRIMARY KEY,
    version BIGINT NOT NULL,
    account_id BIGINT NOT NULL,
    document_id BIGINT NOT NULL,
    subject_id BIGINT NULL,
    source_line_id BIGINT NULL,
    kind VARCHAR(24) NOT NULL,
    start_on DATE NULL,
    end_on DATE NULL,
    period_month CHAR(7) NULL,
    amount_cents BIGINT NOT NULL,
    payload JSON NOT NULL,
    KEY ix_billing_line_document (document_id, id),
    KEY ix_billing_line_period (account_id, subject_id, start_on, end_on),
    KEY ix_billing_line_source (source_line_id, period_month, id),
    KEY ix_billing_line_subject (subject_id, document_id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS t_billing_movement (
    id BIGINT PRIMARY KEY,
    version BIGINT NOT NULL,
    account_id BIGINT NOT NULL,
    document_id BIGINT NOT NULL,
    line_id BIGINT NULL,
    from_kind VARCHAR(20) NOT NULL,
    from_id BIGINT NULL,
    to_kind VARCHAR(20) NOT NULL,
    to_id BIGINT NULL,
    channel_id VARCHAR(40) NULL,
    source_movement_id BIGINT NULL,
    deposit_account_id BIGINT NULL,
    amount_cents BIGINT NOT NULL,
    payload JSON NOT NULL,
    KEY ix_billing_movement_out (account_id, from_kind, from_id, id),
    KEY ix_billing_movement_in (account_id, to_kind, to_id, id),
    KEY ix_billing_movement_document (document_id, id),
    KEY ix_billing_movement_channel (channel_id, document_id),
    KEY ix_billing_movement_deposit_out (deposit_account_id, from_kind, from_id, id),
    KEY ix_billing_movement_deposit_in (deposit_account_id, to_kind, to_id, id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS t_billing_operation (
    id BIGINT PRIMARY KEY,
    version BIGINT NOT NULL,
    campus_id BIGINT NOT NULL,
    command_id CHAR(36) NOT NULL,
    entity_id BIGINT NOT NULL,
    actor_id BIGINT NOT NULL,
    payload JSON NOT NULL,
    UNIQUE KEY uk_billing_operation_command (campus_id, command_id),
    KEY ix_billing_operation_entity (campus_id, entity_id, id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS t_billing_month_review (
    id BIGINT PRIMARY KEY,
    version BIGINT NOT NULL,
    account_id BIGINT NOT NULL,
    subject_id BIGINT NOT NULL,
    period_month CHAR(7) NOT NULL,
    payload JSON NOT NULL,
    UNIQUE KEY uk_billing_month_review (account_id, subject_id, period_month)
) ENGINE=InnoDB;
