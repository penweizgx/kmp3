#!/usr/bin/env bash
# 只创建考勤模板和缺失分表，不回填历史事实，不更改既有业务行。
# 用法：migrate-attendance.sh [--dry-run] [--tenants=9000901,9000902]
set -euo pipefail

dry_run=0
selected_tenants=""
for argument in "$@"; do
    case "$argument" in
        --dry-run) dry_run=1 ;;
        --tenants=*) selected_tenants="${argument#--tenants=}" ;;
        *) echo "未知参数：${argument}" >&2; exit 2 ;;
    esac
done

mysql_bin="${MYSQL_BIN:-$(command -v mysql || true)}"
if [[ -z "$mysql_bin" && -x /usr/local/mysql/bin/mysql ]]; then mysql_bin=/usr/local/mysql/bin/mysql; fi
[[ -n "$mysql_bin" ]] || { echo "未找到 mysql 客户端" >&2; exit 127; }
database="${DB_NAME:-kmp5}"
mysql_run() {
    MYSQL_PWD="${DB_PASSWORD:?请设置 DB_PASSWORD}" "$mysql_bin" \
        -h "${DB_HOST:-127.0.0.1}" -P "${DB_PORT:-3306}" -u "${DB_USERNAME:-kmp5}" \
        --batch --skip-column-names --default-character-set=utf8mb4 "$database" "$@"
}
schema_file="$(cd "$(dirname "$0")/.." && pwd)/platform/platform-test-support/src/main/resources/kmp3-context-schema/attendance-schema.sql"
templates=(t_attendance_day t_attendance_day_audit t_attendance_command t_attendance_student_month
           t_leave_application t_effective_leave t_effective_leave_coverage
           t_attendance_student_month_snapshot t_attendance_unlock_request
           t_attendance_class_report t_attendance_class_report_version t_attendance_report_schedule_run)

if [[ -z "$selected_tenants" ]]; then
    selected_tenants="$(mysql_run -e "SELECT DISTINCT SUBSTRING_INDEX(table_name, '_', -1) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name REGEXP '^t_.*_[1-9][0-9]{6}$';")"
    if [[ "$(mysql_run -e "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='p_tenant';")" != 0 ]]; then
        selected_tenants+=$'\n'"$(mysql_run -e 'SELECT id FROM p_tenant;')"
    fi
fi
tenants="$(tr ', ' '\n\n' <<<"$selected_tenants" | sed '/^$/d' | sort -un)"
while IFS= read -r tenant; do
    [[ -z "$tenant" || "$tenant" =~ ^[1-9][0-9]{6}$ ]] || { echo "非法租户编号：${tenant}" >&2; exit 2; }
done <<<"$tenants"

if [[ "$dry_run" == 1 ]]; then
    echo "预览：确保 12 张考勤模板及以下租户的分表（不写库）："
    echo "$tenants"
    exit 0
fi
mysql_run < "$schema_file"
while IFS= read -r tenant; do
    [[ -n "$tenant" ]] || continue
    for template in "${templates[@]}"; do
        mysql_run -e "CREATE TABLE IF NOT EXISTS ${template}_${tenant} LIKE ${template};"
    done
    has_col="$(mysql_run -e "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='t_attendance_student_month_${tenant}' AND column_name='last_archive_version';")"
    if [[ "$has_col" == "0" ]]; then
        mysql_run -e "ALTER TABLE t_attendance_student_month_${tenant} ADD COLUMN last_archive_version BIGINT NOT NULL DEFAULT 0 AFTER archive_version;"
    fi
done <<<"$tenants"
echo "考勤模板及目标租户分表已就绪，既有数据保持原样。"
