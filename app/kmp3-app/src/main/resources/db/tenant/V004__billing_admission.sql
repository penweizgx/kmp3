SET @billing_admission_ddl = IF(
    EXISTS (SELECT 1 FROM information_schema.columns
        WHERE table_schema=DATABASE() AND table_name='t_billing_account' AND column_name='admission_id'),
    'SELECT 1',
    'ALTER TABLE t_billing_account
    MODIFY student_id BIGINT NULL,
    ADD COLUMN admission_id BIGINT NULL,
    ADD UNIQUE KEY uk_billing_account_admission (campus_id, admission_id),
    ADD CONSTRAINT ck_billing_account_owner CHECK ((student_id IS NULL) <> (admission_id IS NULL))'
);
PREPARE billing_admission_stmt FROM @billing_admission_ddl;
EXECUTE billing_admission_stmt;
DEALLOCATE PREPARE billing_admission_stmt;

SET @billing_admission_ddl = IF(
    EXISTS (SELECT 1 FROM information_schema.columns
        WHERE table_schema=DATABASE() AND table_name='t_billing_document' AND column_name='admission_id'),
    'SELECT 1',
    'ALTER TABLE t_billing_document
    MODIFY student_id BIGINT NULL,
    ADD COLUMN admission_id BIGINT NULL,
    ADD KEY ix_billing_document_admission (campus_id, admission_id, business_date, id),
    ADD CONSTRAINT ck_billing_document_owner CHECK ((student_id IS NULL) <> (admission_id IS NULL))'
);
PREPARE billing_admission_stmt FROM @billing_admission_ddl;
EXECUTE billing_admission_stmt;
DEALLOCATE PREPARE billing_admission_stmt;

SET @billing_admission_ddl = IF(
    EXISTS (SELECT 1 FROM information_schema.columns
        WHERE table_schema=DATABASE() AND table_name='t_billing_movement' AND column_name='deposit_account_id'),
    'SELECT 1',
    'ALTER TABLE t_billing_movement
    ADD COLUMN deposit_account_id BIGINT NULL,
    ADD KEY ix_billing_movement_deposit_out (deposit_account_id, from_kind, from_id, id),
    ADD KEY ix_billing_movement_deposit_in (deposit_account_id, to_kind, to_id, id)'
);
PREPARE billing_admission_stmt FROM @billing_admission_ddl;
EXECUTE billing_admission_stmt;
DEALLOCATE PREPARE billing_admission_stmt;
