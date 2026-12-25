CREATE TABLE IF NOT EXISTS t_employee_campus_grant (
    tenant_id BIGINT NOT NULL,
    employee_id BIGINT NOT NULL,
    campus_id BIGINT NOT NULL,
    PRIMARY KEY (tenant_id, employee_id, campus_id)
) COMMENT='员工额外授权的业务校区';
