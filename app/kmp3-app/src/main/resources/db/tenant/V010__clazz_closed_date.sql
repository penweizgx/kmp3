-- 为 t_clazz 增加 closed_date 列（仅用于结班事实展示、归档分组与列表排序，不参与在读期/有效期推导；重开时置 NULL）
ALTER TABLE t_clazz
    ADD COLUMN closed_date DATE NULL COMMENT '最近一次结班的业务日期（仅用于展示/归档分组/排序，不参与在读期推导；重开时置 NULL）' AFTER status;

CREATE INDEX idx_clazz_campus_status_closed_date
    ON t_clazz (campus_id, status, closed_date);

-- 回填存量已结班班级：优先取结束学期的 to_date，无结束学期时取最近修改时间戳（UTC 毫秒转 Asia/Shanghai 日期）
UPDATE t_clazz c
    LEFT JOIN t_academic_term t
        ON t.id = c.end_term_id AND t.opt_deleted = 0
SET c.closed_date = COALESCE(
    t.to_date,
    DATE(CONVERT_TZ(FROM_UNIXTIME(c.opt_modified_at / 1000), '+00:00', '+08:00'))
)
WHERE c.status = 'CLOSED'
  AND c.closed_date IS NULL;
