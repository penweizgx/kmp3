-- 新租户开通、老租户升级都可重复执行。
SET @student_ddl = IF(EXISTS(SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE()
    AND table_name='t_student' AND column_name='campus_id'), 'SELECT 1',
    'ALTER TABLE t_student ADD campus_id BIGINT NULL, ADD INDEX idx_student_campus_status (campus_id,status,id)');
PREPARE stmt FROM @student_ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @command_ddl = IF(EXISTS(SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE()
    AND table_name='t_enrollment_command' AND column_name='campus_id'), 'SELECT 1',
    'ALTER TABLE t_enrollment_command ADD campus_id BIGINT NULL');
PREPARE stmt FROM @command_ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;
