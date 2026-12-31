-- 迁移旧表 t_calendar 中未删除的校区覆盖至新版 t_campus_calendar_day，清理废弃权限绑定，并清空旧表 t_calendar
-- （不执行 DROP TABLE，避免运行期低权限 DB 账号缺 DROP 权限失败；高权限账号可按需离线 DROP TABLE IF EXISTS t_calendar）
INSERT IGNORE INTO t_campus_calendar_day (
    id, campus_id, calendar_date, day_type, remark, revision,
    opt_created_at, opt_modified_at, opt_version, opt_deleted
)
SELECT
    id,
    campus_id,
    calendar_date,
    CASE day_type
        WHEN 'CAMPUS_WORKDAY' THEN 'DESIGNATED_NORMAL_DAY'
        WHEN 'CAMPUS_HOLIDAY' THEN 'DESIGNATED_REST_DAY'
    END,
    NULLIF(TRIM(remark), ''),
    1,
    opt_created_at,
    opt_modified_at,
    0,
    0
FROM t_calendar
WHERE calendar_scope = 'CAMPUS'
  AND opt_deleted = 0
  AND day_type IN ('CAMPUS_WORKDAY', 'CAMPUS_HOLIDAY');

DELETE FROM t_role_resource
WHERE resource_code IN ('org:calendar:import', 'org.calendar.import');

DELETE FROM t_calendar;
