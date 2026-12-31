SET @fw_col_ddl = IF(
    EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = DATABASE() AND table_name = 'fw_test_item' AND column_name = 'note'
    ),
    'SELECT 1',
    'ALTER TABLE fw_test_item ADD COLUMN note VARCHAR(128) NULL'
);
PREPARE fw_stmt FROM @fw_col_ddl;
EXECUTE fw_stmt;
DEALLOCATE PREPARE fw_stmt;
