-- 数据字典平台库表结构与首批种子数据（幂等可重复执行）

CREATE TABLE IF NOT EXISTS p_dict_type (
    id            BIGINT       NOT NULL PRIMARY KEY,
    dict_code     VARCHAR(64)  NOT NULL,
    kind          VARCHAR(16)  NOT NULL COMMENT 'SYSTEM / BUSINESS',
    default_name  VARCHAR(128) NOT NULL,
    description   VARCHAR(255) NULL,
    enabled       TINYINT(1)   NOT NULL DEFAULT 1,
    version       BIGINT       NOT NULL DEFAULT 0,
    created_at    DATETIME(3)  NOT NULL,
    updated_at    DATETIME(3)  NOT NULL,
    UNIQUE KEY uk_p_dict_type_code (dict_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS p_dict_type_i18n (
    id            BIGINT       NOT NULL PRIMARY KEY,
    dict_type_id  BIGINT       NOT NULL,
    locale        VARCHAR(16)  NOT NULL COMMENT 'BCP 47, e.g. zh-CN / en-US / ja-JP',
    name          VARCHAR(128) NOT NULL,
    description   VARCHAR(255) NULL,
    UNIQUE KEY uk_p_dict_type_i18n (dict_type_id, locale),
    KEY idx_p_dict_type_i18n_locale (locale)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS p_dict_item (
    id            BIGINT       NOT NULL PRIMARY KEY,
    dict_code     VARCHAR(64)  NOT NULL,
    item_code     VARCHAR(64)  NOT NULL,
    default_label VARCHAR(128) NOT NULL,
    sort_order    INT          NOT NULL DEFAULT 0,
    tag_color     VARCHAR(32)  NULL,
    extra_json    JSON         NULL,
    enabled       TINYINT(1)   NOT NULL DEFAULT 1,
    version       BIGINT       NOT NULL DEFAULT 0,
    created_at    DATETIME(3)  NOT NULL,
    updated_at    DATETIME(3)  NOT NULL,
    UNIQUE KEY uk_p_dict_item_code (dict_code, item_code),
    KEY idx_p_dict_item_dict_sort (dict_code, sort_order)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS p_dict_item_i18n (
    id            BIGINT       NOT NULL PRIMARY KEY,
    dict_item_id  BIGINT       NOT NULL,
    locale        VARCHAR(16)  NOT NULL,
    label         VARCHAR(128) NOT NULL,
    UNIQUE KEY uk_p_dict_item_i18n (dict_item_id, locale),
    KEY idx_p_dict_item_i18n_locale (locale)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- ── 首批种子数据（INSERT IGNORE 保证重启幂等、不覆盖后台修改）──

INSERT IGNORE INTO p_dict_type (id, dict_code, kind, default_name, description, enabled, version, created_at, updated_at) VALUES (800001001, 'gender', 'SYSTEM', '性别', '人员性别', 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010001, 800001001, 'zh-CN', '性别', '人员性别');
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010002, 800001001, 'en-US', 'Gender', NULL);
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010003, 800001001, 'ja-JP', '性別', NULL);
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100001, 'gender', 'MALE', '男', 10, NULL, NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000001, 800100001, 'zh-CN', '男');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000002, 800100001, 'en-US', 'Male');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000003, 800100001, 'ja-JP', '男性');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100002, 'gender', 'FEMALE', '女', 20, NULL, NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000004, 800100002, 'zh-CN', '女');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000005, 800100002, 'en-US', 'Female');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000006, 800100002, 'ja-JP', '女性');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100003, 'gender', 'UNKNOWN', '未知', 30, NULL, NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000007, 800100003, 'zh-CN', '未知');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000008, 800100003, 'en-US', 'Unknown');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000009, 800100003, 'ja-JP', '不明');

INSERT IGNORE INTO p_dict_type (id, dict_code, kind, default_name, description, enabled, version, created_at, updated_at) VALUES (800001002, 'employee_status', 'SYSTEM', '员工状态', '员工在职状态', 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010004, 800001002, 'zh-CN', '员工状态', '员工在职状态');
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010005, 800001002, 'en-US', 'Employee Status', NULL);
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010006, 800001002, 'ja-JP', '従業員ステータス', NULL);
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100004, 'employee_status', 'ACTIVE', '在职', 10, 'success', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000010, 800100004, 'zh-CN', '在职');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000011, 800100004, 'en-US', 'Active');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000012, 800100004, 'ja-JP', '在籍');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100005, 'employee_status', 'RESIGNED', '已注销', 20, 'default', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000013, 800100005, 'zh-CN', '已注销');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000014, 800100005, 'en-US', 'Resigned');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000015, 800100005, 'ja-JP', '退職');

INSERT IGNORE INTO p_dict_type (id, dict_code, kind, default_name, description, enabled, version, created_at, updated_at) VALUES (800001003, 'teaching_type', 'SYSTEM', '任教类型', '班级任教角色类型', 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010007, 800001003, 'zh-CN', '任教类型', '班级任教角色类型');
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010008, 800001003, 'en-US', 'Teaching Type', NULL);
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010009, 800001003, 'ja-JP', '担当種別', NULL);
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100006, 'teaching_type', 'HEAD_TEACHER', '班主任老师', 10, 'processing', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000016, 800100006, 'zh-CN', '班主任老师');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000017, 800100006, 'en-US', 'Head Teacher');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000018, 800100006, 'ja-JP', '担任');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100007, 'teaching_type', 'TEACHER', '普通老师', 20, 'default', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000019, 800100007, 'zh-CN', '普通老师');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000020, 800100007, 'en-US', 'Teacher');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000021, 800100007, 'ja-JP', '一般教員');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100008, 'teaching_type', 'LIFE_TEACHER', '生活老师', 30, 'cyan', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000022, 800100008, 'zh-CN', '生活老师');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000023, 800100008, 'en-US', 'Life Teacher');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000024, 800100008, 'ja-JP', '生活指導員');

INSERT IGNORE INTO p_dict_type (id, dict_code, kind, default_name, description, enabled, version, created_at, updated_at) VALUES (800001004, 'student_status', 'SYSTEM', '学籍状态', '学生学籍状态', 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010010, 800001004, 'zh-CN', '学籍状态', '学生学籍状态');
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010011, 800001004, 'en-US', 'Student Status', NULL);
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010012, 800001004, 'ja-JP', '学籍ステータス', NULL);
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100009, 'student_status', 'ACTIVE', '在读', 10, 'success', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000025, 800100009, 'zh-CN', '在读');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000026, 800100009, 'en-US', 'Active');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000027, 800100009, 'ja-JP', '在籍');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100010, 'student_status', 'LEFT', '已离校', 20, 'default', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000028, 800100010, 'zh-CN', '已离校');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000029, 800100010, 'en-US', 'Left');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000030, 800100010, 'ja-JP', '退校');

INSERT IGNORE INTO p_dict_type (id, dict_code, kind, default_name, description, enabled, version, created_at, updated_at) VALUES (800001005, 'membership_type', 'SYSTEM', '班级归属类型', '学生班级归属类型', 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010013, 800001005, 'zh-CN', '班级归属类型', '学生班级归属类型');
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010014, 800001005, 'en-US', 'Membership Type', NULL);
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010015, 800001005, 'ja-JP', '所属種別', NULL);
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100011, 'membership_type', 'PRIMARY', '主班', 10, 'processing', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000031, 800100011, 'zh-CN', '主班');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000032, 800100011, 'en-US', 'Primary');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000033, 800100011, 'ja-JP', '主クラス');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100012, 'membership_type', 'AUXILIARY', '辅助班', 20, 'default', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000034, 800100012, 'zh-CN', '辅助班');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000035, 800100012, 'en-US', 'Auxiliary');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000036, 800100012, 'ja-JP', '補助クラス');

INSERT IGNORE INTO p_dict_type (id, dict_code, kind, default_name, description, enabled, version, created_at, updated_at) VALUES (800001006, 'admission_stage', 'SYSTEM', '招生阶段', '招生跟进阶段', 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010016, 800001006, 'zh-CN', '招生阶段', '招生跟进阶段');
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010017, 800001006, 'en-US', 'Admission Stage', NULL);
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010018, 800001006, 'ja-JP', '募集ステージ', NULL);
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100013, 'admission_stage', 'PHONE', '电话咨询', 10, 'default', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000037, 800100013, 'zh-CN', '电话咨询');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000038, 800100013, 'en-US', 'Phone Inquiry');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000039, 800100013, 'ja-JP', '電話相談');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100014, 'admission_stage', 'VISIT', '到访', 20, 'processing', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000040, 800100014, 'zh-CN', '到访');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000041, 800100014, 'en-US', 'Campus Visit');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000042, 800100014, 'ja-JP', '来校見学');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100015, 'admission_stage', 'INTENT', '意向', 30, 'warning', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000043, 800100015, 'zh-CN', '意向');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000044, 800100015, 'en-US', 'Interested');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000045, 800100015, 'ja-JP', '入学意向');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100016, 'admission_stage', 'LOST', '已放弃', 40, 'error', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000046, 800100016, 'zh-CN', '已放弃');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000047, 800100016, 'en-US', 'Lost');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000048, 800100016, 'ja-JP', '辞退・失注');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100017, 'admission_stage', 'ENROLLED', '已报名', 50, 'success', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000049, 800100017, 'zh-CN', '已报名');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000050, 800100017, 'en-US', 'Enrolled');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000051, 800100017, 'ja-JP', '入学済');

INSERT IGNORE INTO p_dict_type (id, dict_code, kind, default_name, description, enabled, version, created_at, updated_at) VALUES (800001007, 'admission_origin', 'SYSTEM', '招生来源入口', '学籍建档入口来源', 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010019, 800001007, 'zh-CN', '招生来源入口', '学籍建档入口来源');
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010020, 800001007, 'en-US', 'Admission Origin', NULL);
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010021, 800001007, 'ja-JP', '登録経路', NULL);
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100018, 'admission_origin', 'ADMISSION', '招生登记', 10, 'default', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000052, 800100018, 'zh-CN', '招生登记');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000053, 800100018, 'en-US', 'Admission');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000054, 800100018, 'ja-JP', '募集登録');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100019, 'admission_origin', 'STUDENT', '学籍建档', 20, 'default', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000055, 800100019, 'zh-CN', '学籍建档');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000056, 800100019, 'en-US', 'Direct Enrollment');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000057, 800100019, 'ja-JP', '学籍直接登録');

INSERT IGNORE INTO p_dict_type (id, dict_code, kind, default_name, description, enabled, version, created_at, updated_at) VALUES (800001008, 'admission_age_basis', 'SYSTEM', '年龄估算依据', '新生年龄计算依据', 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010022, 800001008, 'zh-CN', '年龄估算依据', '新生年龄计算依据');
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010023, 800001008, 'en-US', 'Age Basis', NULL);
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010024, 800001008, 'ja-JP', '年齢算出基準', NULL);
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100020, 'admission_age_basis', 'BIRTH_MONTH', '出生年月', 10, NULL, NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000058, 800100020, 'zh-CN', '出生年月');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000059, 800100020, 'en-US', 'Birth Month');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000060, 800100020, 'ja-JP', '生年月');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100021, 'admission_age_basis', 'ESTIMATED_MONTH', '估算月龄', 20, NULL, NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000061, 800100021, 'zh-CN', '估算月龄');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000062, 800100021, 'en-US', 'Estimated Months');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000063, 800100021, 'ja-JP', '推定月齢');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100022, 'admission_age_basis', 'ESTIMATED_YEAR', '估算年龄', 30, NULL, NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000064, 800100022, 'zh-CN', '估算年龄');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000065, 800100022, 'en-US', 'Estimated Years');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000066, 800100022, 'ja-JP', '推定年齢');

INSERT IGNORE INTO p_dict_type (id, dict_code, kind, default_name, description, enabled, version, created_at, updated_at) VALUES (800001009, 'org_node_type', 'SYSTEM', '组织节点类型', '组织架构节点类型', 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010025, 800001009, 'zh-CN', '组织节点类型', '组织架构节点类型');
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010026, 800001009, 'en-US', 'Organization Node Type', NULL);
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010027, 800001009, 'ja-JP', '組織ノード種別', NULL);
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100023, 'org_node_type', 'HQ', '总部', 10, 'processing', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000067, 800100023, 'zh-CN', '总部');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000068, 800100023, 'en-US', 'Headquarters');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000069, 800100023, 'ja-JP', '本部');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100024, 'org_node_type', 'CAMPUS', '校区', 20, 'success', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000070, 800100024, 'zh-CN', '校区');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000071, 800100024, 'en-US', 'Campus');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000072, 800100024, 'ja-JP', '校舎');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100025, 'org_node_type', 'DEPARTMENT', '部门', 30, 'default', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000073, 800100025, 'zh-CN', '部门');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000074, 800100025, 'en-US', 'Department');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000075, 800100025, 'ja-JP', '部署');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100026, 'org_node_type', 'CLAZZ', '班级', 40, 'default', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000076, 800100026, 'zh-CN', '班级');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000077, 800100026, 'en-US', 'Class');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000078, 800100026, 'ja-JP', 'クラス');

INSERT IGNORE INTO p_dict_type (id, dict_code, kind, default_name, description, enabled, version, created_at, updated_at) VALUES (800001010, 'school_stage', 'SYSTEM', '校区学段', '校区办学学段', 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010028, 800001010, 'zh-CN', '校区学段', '校区办学学段');
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010029, 800001010, 'en-US', 'School Stage', NULL);
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010030, 800001010, 'ja-JP', '学校段階', NULL);
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100027, 'school_stage', 'KINDERGARTEN', '幼儿园', 10, NULL, NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000079, 800100027, 'zh-CN', '幼儿园');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000080, 800100027, 'en-US', 'Kindergarten');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000081, 800100027, 'ja-JP', '幼稚園');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100028, 'school_stage', 'PRIMARY', '小学', 20, NULL, NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000082, 800100028, 'zh-CN', '小学');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000083, 800100028, 'en-US', 'Primary School');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000084, 800100028, 'ja-JP', '小学校');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100029, 'school_stage', 'JUNIOR', '初中', 30, NULL, NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000085, 800100029, 'zh-CN', '初中');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000086, 800100029, 'en-US', 'Junior High');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000087, 800100029, 'ja-JP', '中学校');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100030, 'school_stage', 'SENIOR', '高中', 40, NULL, NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000088, 800100030, 'zh-CN', '高中');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000089, 800100030, 'en-US', 'Senior High');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000090, 800100030, 'ja-JP', '高等学校');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100031, 'school_stage', 'TRAINING', '培训机构', 50, NULL, NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000091, 800100031, 'zh-CN', '培训机构');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000092, 800100031, 'en-US', 'Training Center');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000093, 800100031, 'ja-JP', '学習塾・研修');

INSERT IGNORE INTO p_dict_type (id, dict_code, kind, default_name, description, enabled, version, created_at, updated_at) VALUES (800001011, 'clazz_status', 'SYSTEM', '班级状态', '班级生命周期状态', 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010031, 800001011, 'zh-CN', '班级状态', '班级生命周期状态');
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010032, 800001011, 'en-US', 'Class Status', NULL);
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010033, 800001011, 'ja-JP', 'クラスステータス', NULL);
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100032, 'clazz_status', 'ACTIVE', '正常', 10, 'success', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000094, 800100032, 'zh-CN', '正常');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000095, 800100032, 'en-US', 'Active');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000096, 800100032, 'ja-JP', '開講中');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100033, 'clazz_status', 'CLOSED', '已结班', 20, 'default', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000097, 800100033, 'zh-CN', '已结班');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000098, 800100033, 'en-US', 'Closed');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000099, 800100033, 'ja-JP', '終了');

INSERT IGNORE INTO p_dict_type (id, dict_code, kind, default_name, description, enabled, version, created_at, updated_at) VALUES (800001012, 'clazz_type', 'SYSTEM', '班级类型', '班级升级制度类型', 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010034, 800001012, 'zh-CN', '班级类型', '班级升级制度类型');
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010035, 800001012, 'en-US', 'Class Type', NULL);
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010036, 800001012, 'ja-JP', 'クラス種別', NULL);
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100034, 'clazz_type', 'PROMOTION', '升级制', 10, 'processing', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000100, 800100034, 'zh-CN', '升级制');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000101, 800100034, 'en-US', 'Promotion');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000102, 800100034, 'ja-JP', '進級制');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100035, 'clazz_type', 'NON_PROMOTION', '非升级制', 20, 'default', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000103, 800100035, 'zh-CN', '非升级制');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000104, 800100035, 'en-US', 'Non-Promotion');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000105, 800100035, 'ja-JP', '非進級制');

INSERT IGNORE INTO p_dict_type (id, dict_code, kind, default_name, description, enabled, version, created_at, updated_at) VALUES (800001013, 'clazz_time_status', 'SYSTEM', '班级时间状态', '班级按学期派生的当前状态', 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010037, 800001013, 'zh-CN', '班级时间状态', '班级按学期派生的当前状态');
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010038, 800001013, 'en-US', 'Class Time Status', NULL);
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010039, 800001013, 'ja-JP', 'クラス期間状態', NULL);
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100036, 'clazz_time_status', 'PLANNED', '未开始', 10, 'default', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000106, 800100036, 'zh-CN', '未开始');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000107, 800100036, 'en-US', 'Planned');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000108, 800100036, 'ja-JP', '開始前');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100037, 'clazz_time_status', 'ACTIVE', '在读', 20, 'success', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000109, 800100037, 'zh-CN', '在读');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000110, 800100037, 'en-US', 'Active');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000111, 800100037, 'ja-JP', '実施中');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100038, 'clazz_time_status', 'ENDED', '已结束', 30, 'warning', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000112, 800100038, 'zh-CN', '已结束');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000113, 800100038, 'en-US', 'Ended');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000114, 800100038, 'ja-JP', '終了済');

INSERT IGNORE INTO p_dict_type (id, dict_code, kind, default_name, description, enabled, version, created_at, updated_at) VALUES (800001014, 'academic_term_type', 'SYSTEM', '学期类型', '学期是否参与升级轴', 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010040, 800001014, 'zh-CN', '学期类型', '学期是否参与升级轴');
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010041, 800001014, 'en-US', 'Academic Term Type', NULL);
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010042, 800001014, 'ja-JP', '学期種別', NULL);
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100039, 'academic_term_type', 'PROMOTION', '升级型', 10, 'processing', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000115, 800100039, 'zh-CN', '升级型');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000116, 800100039, 'en-US', 'Promotion');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000117, 800100039, 'ja-JP', '進級型');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100040, 'academic_term_type', 'FREE', '自由型', 20, 'default', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000118, 800100040, 'zh-CN', '自由型');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000119, 800100040, 'en-US', 'Free');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000120, 800100040, 'ja-JP', '自由型');

INSERT IGNORE INTO p_dict_type (id, dict_code, kind, default_name, description, enabled, version, created_at, updated_at) VALUES (800001015, 'academic_term_time_status', 'SYSTEM', '学期时间状态', '学期当前所处时间阶段', 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010043, 800001015, 'zh-CN', '学期时间状态', '学期当前所处时间阶段');
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010044, 800001015, 'en-US', 'Term Time Status', NULL);
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010045, 800001015, 'ja-JP', '学期期間状態', NULL);
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100041, 'academic_term_time_status', 'PLANNED', '未开始', 10, 'default', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000121, 800100041, 'zh-CN', '未开始');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000122, 800100041, 'en-US', 'Planned');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000123, 800100041, 'ja-JP', '開始前');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100042, 'academic_term_time_status', 'ACTIVE', '进行中', 20, 'success', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000124, 800100042, 'zh-CN', '进行中');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000125, 800100042, 'en-US', 'Active');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000126, 800100042, 'ja-JP', '進行中');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100043, 'academic_term_time_status', 'ENDED', '已结束', 30, 'warning', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000127, 800100043, 'zh-CN', '已结束');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000128, 800100043, 'en-US', 'Ended');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000129, 800100043, 'ja-JP', '終了済');

INSERT IGNORE INTO p_dict_type (id, dict_code, kind, default_name, description, enabled, version, created_at, updated_at) VALUES (800001016, 'calendar_date_type', 'SYSTEM', '校历日型', '国家及校区日历日型', 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010046, 800001016, 'zh-CN', '校历日型', '国家及校区日历日型');
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010047, 800001016, 'en-US', 'Calendar Date Type', NULL);
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010048, 800001016, 'ja-JP', 'カレンダー日種別', NULL);
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100044, 'calendar_date_type', 'WEEKDAY', '工作日', 10, 'default', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000130, 800100044, 'zh-CN', '工作日');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000131, 800100044, 'en-US', 'Weekday');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000132, 800100044, 'ja-JP', '平日');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100045, 'calendar_date_type', 'WEEKEND', '周末', 20, 'default', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000133, 800100045, 'zh-CN', '周末');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000134, 800100045, 'en-US', 'Weekend');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000135, 800100045, 'ja-JP', '週末');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100046, 'calendar_date_type', 'NATIONAL_HOLIDAY', '法定节假日', 30, 'error', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000136, 800100046, 'zh-CN', '法定节假日');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000137, 800100046, 'en-US', 'National Holiday');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000138, 800100046, 'ja-JP', '祝日');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100047, 'calendar_date_type', 'NATIONAL_MAKEUP_WORKDAY', '调休工作日', 40, 'processing', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000139, 800100047, 'zh-CN', '调休工作日');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000140, 800100047, 'en-US', 'Makeup Workday');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000141, 800100047, 'ja-JP', '振替出勤日');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100048, 'calendar_date_type', 'WINTER_BREAK', '寒假', 50, 'cyan', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000142, 800100048, 'zh-CN', '寒假');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000143, 800100048, 'en-US', 'Winter Break');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000144, 800100048, 'ja-JP', '冬休み');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100049, 'calendar_date_type', 'SUMMER_BREAK', '暑假', 60, 'cyan', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000145, 800100049, 'zh-CN', '暑假');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000146, 800100049, 'en-US', 'Summer Break');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000147, 800100049, 'ja-JP', '夏休み');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100050, 'calendar_date_type', 'SPRING_BREAK', '春假', 70, 'cyan', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000148, 800100050, 'zh-CN', '春假');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000149, 800100050, 'en-US', 'Spring Break');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000150, 800100050, 'ja-JP', '春休み');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100051, 'calendar_date_type', 'AUTUMN_BREAK', '秋假', 80, 'cyan', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000151, 800100051, 'zh-CN', '秋假');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000152, 800100051, 'en-US', 'Autumn Break');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000153, 800100051, 'ja-JP', '秋休み');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100052, 'calendar_date_type', 'DESIGNATED_NORMAL_DAY', '指定正常日', 90, 'success', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000154, 800100052, 'zh-CN', '指定正常日');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000155, 800100052, 'en-US', 'Designated Normal Day');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000156, 800100052, 'ja-JP', '指定授業日');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100053, 'calendar_date_type', 'DESIGNATED_REST_DAY', '指定休息日', 100, 'warning', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000157, 800100053, 'zh-CN', '指定休息日');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000158, 800100053, 'en-US', 'Designated Rest Day');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000159, 800100053, 'ja-JP', '指定休校日');

INSERT IGNORE INTO p_dict_type (id, dict_code, kind, default_name, description, enabled, version, created_at, updated_at) VALUES (800001017, 'calendar_year_state', 'SYSTEM', '国家日历年度状态', '国家日历导入与发布状态', 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010049, 800001017, 'zh-CN', '国家日历年度状态', '国家日历导入与发布状态');
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010050, 800001017, 'en-US', 'Calendar Year State', NULL);
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010051, 800001017, 'ja-JP', '年間カレンダー状態', NULL);
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100054, 'calendar_year_state', 'UNIMPORTED', '未导入', 10, 'default', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000160, 800100054, 'zh-CN', '未导入');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000161, 800100054, 'en-US', 'Unimported');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000162, 800100054, 'ja-JP', '未取込');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100055, 'calendar_year_state', 'DRAFT', '草稿', 20, 'warning', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000163, 800100055, 'zh-CN', '草稿');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000164, 800100055, 'en-US', 'Draft');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000165, 800100055, 'ja-JP', '下書き');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100056, 'calendar_year_state', 'PUBLISHED', '已发布', 30, 'success', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000166, 800100056, 'zh-CN', '已发布');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000167, 800100056, 'en-US', 'Published');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000168, 800100056, 'ja-JP', '公開済');

INSERT IGNORE INTO p_dict_type (id, dict_code, kind, default_name, description, enabled, version, created_at, updated_at) VALUES (800001018, 'attendance_day_status', 'SYSTEM', '日考勤状态', '学生单日考勤状态', 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010052, 800001018, 'zh-CN', '日考勤状态', '学生单日考勤状态');
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010053, 800001018, 'en-US', 'Daily Attendance Status', NULL);
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010054, 800001018, 'ja-JP', '日次出欠ステータス', NULL);
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100057, 'attendance_day_status', 'PRESENT', '出勤', 10, 'success', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000169, 800100057, 'zh-CN', '出勤');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000170, 800100057, 'en-US', 'Present');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000171, 800100057, 'ja-JP', '出席');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100058, 'attendance_day_status', 'ON_LEAVE', '请假', 20, 'processing', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000172, 800100058, 'zh-CN', '请假');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000173, 800100058, 'en-US', 'On Leave');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000174, 800100058, 'ja-JP', '休暇');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100059, 'attendance_day_status', 'PENDING_SIGN_IN', '待签到', 30, 'warning', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000175, 800100059, 'zh-CN', '待签到');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000176, 800100059, 'en-US', 'Pending Sign-In');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000177, 800100059, 'ja-JP', '未打刻');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100060, 'attendance_day_status', 'UNHANDLED_ABSENCE', '未处理缺勤', 40, 'error', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000178, 800100060, 'zh-CN', '未处理缺勤');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000179, 800100060, 'en-US', 'Unhandled Absence');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000180, 800100060, 'ja-JP', '未処理欠席');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100061, 'attendance_day_status', 'NOT_STARTED', '未开始', 50, 'default', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000181, 800100061, 'zh-CN', '未开始');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000182, 800100061, 'en-US', 'Not Started');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000183, 800100061, 'ja-JP', '未開始');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100062, 'attendance_day_status', 'NON_ATTENDANCE_DAY', '非考勤日', 60, 'default', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000184, 800100062, 'zh-CN', '非考勤日');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000185, 800100062, 'en-US', 'Non-Attendance Day');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000186, 800100062, 'ja-JP', '出欠対象外');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100063, 'attendance_day_status', 'OUTSIDE_MEMBERSHIP', '不在班期', 70, 'default', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000187, 800100063, 'zh-CN', '不在班期');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000188, 800100063, 'en-US', 'Outside Membership');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000189, 800100063, 'ja-JP', '在籍期間外');

INSERT IGNORE INTO p_dict_type (id, dict_code, kind, default_name, description, enabled, version, created_at, updated_at) VALUES (800001019, 'leave_type', 'SYSTEM', '请假类型', '学生请假与休学类型', 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010055, 800001019, 'zh-CN', '请假类型', '学生请假与休学类型');
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010056, 800001019, 'en-US', 'Leave Type', NULL);
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010057, 800001019, 'ja-JP', '休暇種別', NULL);
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100064, 'leave_type', 'SICK_LEAVE', '病假', 10, 'warning', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000190, 800100064, 'zh-CN', '病假');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000191, 800100064, 'en-US', 'Sick Leave');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000192, 800100064, 'ja-JP', '病欠');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100065, 'leave_type', 'PERSONAL_LEAVE', '事假', 20, 'processing', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000193, 800100065, 'zh-CN', '事假');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000194, 800100065, 'en-US', 'Personal Leave');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000195, 800100065, 'ja-JP', '私用欠席');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100066, 'leave_type', 'SUSPENSION', '休学', 30, 'error', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000196, 800100066, 'zh-CN', '休学');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000197, 800100066, 'en-US', 'Suspension');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000198, 800100066, 'ja-JP', '休学');

INSERT IGNORE INTO p_dict_type (id, dict_code, kind, default_name, description, enabled, version, created_at, updated_at) VALUES (800001020, 'leave_application_status', 'SYSTEM', '请假申请状态', '请假单审批流状态', 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010058, 800001020, 'zh-CN', '请假申请状态', '请假单审批流状态');
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010059, 800001020, 'en-US', 'Leave Application Status', NULL);
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010060, 800001020, 'ja-JP', '休暇申請ステータス', NULL);
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100067, 'leave_application_status', 'PENDING_REVIEW', '待审批', 10, 'warning', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000199, 800100067, 'zh-CN', '待审批');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000200, 800100067, 'en-US', 'Pending Review');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000201, 800100067, 'ja-JP', '承認待ち');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100068, 'leave_application_status', 'APPROVED', '已通过', 20, 'success', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000202, 800100068, 'zh-CN', '已通过');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000203, 800100068, 'en-US', 'Approved');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000204, 800100068, 'ja-JP', '承認済');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100069, 'leave_application_status', 'REJECTED', '已驳回', 30, 'error', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000205, 800100069, 'zh-CN', '已驳回');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000206, 800100069, 'en-US', 'Rejected');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000207, 800100069, 'ja-JP', '却下');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100070, 'leave_application_status', 'WITHDRAWN', '已撤回', 40, 'default', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000208, 800100070, 'zh-CN', '已撤回');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000209, 800100070, 'en-US', 'Withdrawn');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000210, 800100070, 'ja-JP', '取下げ');

INSERT IGNORE INTO p_dict_type (id, dict_code, kind, default_name, description, enabled, version, created_at, updated_at) VALUES (800001021, 'effective_leave_status', 'SYSTEM', '生效请假状态', '已生效请假段状态', 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010061, 800001021, 'zh-CN', '生效请假状态', '已生效请假段状态');
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010062, 800001021, 'en-US', 'Effective Leave Status', NULL);
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010063, 800001021, 'ja-JP', '有効休暇ステータス', NULL);
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100071, 'effective_leave_status', 'ACTIVE', '生效中', 10, 'success', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000211, 800100071, 'zh-CN', '生效中');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000212, 800100071, 'en-US', 'Active');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000213, 800100071, 'ja-JP', '有効');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100072, 'effective_leave_status', 'ENDED', '已结束', 20, 'default', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000214, 800100072, 'zh-CN', '已结束');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000215, 800100072, 'en-US', 'Ended');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000216, 800100072, 'ja-JP', '終了');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100073, 'effective_leave_status', 'SPLIT', '已拆分', 30, 'processing', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000217, 800100073, 'zh-CN', '已拆分');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000218, 800100073, 'en-US', 'Split');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000219, 800100073, 'ja-JP', '分割済');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100074, 'effective_leave_status', 'VOIDED', '已作废', 40, 'error', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000220, 800100074, 'zh-CN', '已作废');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000221, 800100074, 'en-US', 'Voided');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000222, 800100074, 'ja-JP', '無効化');

INSERT IGNORE INTO p_dict_type (id, dict_code, kind, default_name, description, enabled, version, created_at, updated_at) VALUES (800001022, 'leave_source_type', 'SYSTEM', '请假来源类型', '请假生效来源方式', 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010064, 800001022, 'zh-CN', '请假来源类型', '请假生效来源方式');
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010065, 800001022, 'en-US', 'Leave Source Type', NULL);
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010066, 800001022, 'ja-JP', '休暇登録元', NULL);
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100075, 'leave_source_type', 'APPLICATION', '申请审批', 10, NULL, NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000223, 800100075, 'zh-CN', '申请审批');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000224, 800100075, 'en-US', 'Application');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000225, 800100075, 'ja-JP', '申請承認');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100076, 'leave_source_type', 'DIRECT', '直接登记', 20, NULL, NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000226, 800100076, 'zh-CN', '直接登记');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000227, 800100076, 'en-US', 'Direct Registration');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000228, 800100076, 'ja-JP', '直接登録');

INSERT IGNORE INTO p_dict_type (id, dict_code, kind, default_name, description, enabled, version, created_at, updated_at) VALUES (800001023, 'billing_student_status', 'SYSTEM', '学生缴费状态', '学生月度缴费状态', 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010067, 800001023, 'zh-CN', '学生缴费状态', '学生月度缴费状态');
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010068, 800001023, 'en-US', 'Student Billing Status', NULL);
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010069, 800001023, 'ja-JP', '請求ステータス', NULL);
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100077, 'billing_student_status', 'DUE', '待缴', 10, 'warning', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000229, 800100077, 'zh-CN', '待缴');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000230, 800100077, 'en-US', 'Due');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000231, 800100077, 'ja-JP', '支払待ち');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100078, 'billing_student_status', 'NOT_REQUIRED', '无需缴费', 20, 'default', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000232, 800100078, 'zh-CN', '无需缴费');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000233, 800100078, 'en-US', 'Not Required');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000234, 800100078, 'ja-JP', '不要');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100079, 'billing_student_status', 'PAID', '已缴', 30, 'success', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000235, 800100079, 'zh-CN', '已缴');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000236, 800100079, 'en-US', 'Paid');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000237, 800100079, 'ja-JP', '支払済');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100080, 'billing_student_status', 'UNASSIGNED', '未分班', 40, 'default', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000238, 800100080, 'zh-CN', '未分班');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000239, 800100080, 'en-US', 'Unassigned');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000240, 800100080, 'ja-JP', '未配属');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100081, 'billing_student_status', 'UNPAID', '欠费', 50, 'error', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000241, 800100081, 'zh-CN', '欠费');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000242, 800100081, 'en-US', 'Unpaid');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000243, 800100081, 'ja-JP', '未払い');

INSERT IGNORE INTO p_dict_type (id, dict_code, kind, default_name, description, enabled, version, created_at, updated_at) VALUES (800001024, 'billing_rate_unit', 'SYSTEM', '计费单位', '收费标准计费周期或单位', 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010070, 800001024, 'zh-CN', '计费单位', '收费标准计费周期或单位');
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010071, 800001024, 'en-US', 'Billing Rate Unit', NULL);
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010072, 800001024, 'ja-JP', '課金単位', NULL);
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100082, 'billing_rate_unit', 'DAY', '天', 10, NULL, NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000244, 800100082, 'zh-CN', '天');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000245, 800100082, 'en-US', 'Day');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000246, 800100082, 'ja-JP', '日');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100083, 'billing_rate_unit', 'MONTH', '月', 20, NULL, NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000247, 800100083, 'zh-CN', '月');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000248, 800100083, 'en-US', 'Month');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000249, 800100083, 'ja-JP', '月');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100084, 'billing_rate_unit', 'PIECE', '件', 30, NULL, NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000250, 800100084, 'zh-CN', '件');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000251, 800100084, 'en-US', 'Piece');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000252, 800100084, 'ja-JP', '個');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100085, 'billing_rate_unit', 'QUARTER', '季', 40, NULL, NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000253, 800100085, 'zh-CN', '季');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000254, 800100085, 'en-US', 'Quarter');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000255, 800100085, 'ja-JP', '四半期');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100086, 'billing_rate_unit', 'SET', '套', 50, NULL, NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000256, 800100086, 'zh-CN', '套');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000257, 800100086, 'en-US', 'Set');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000258, 800100086, 'ja-JP', 'セット');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100087, 'billing_rate_unit', 'TERM', '学期', 60, NULL, NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000259, 800100087, 'zh-CN', '学期');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000260, 800100087, 'en-US', 'Term');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000261, 800100087, 'ja-JP', '学期');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100088, 'billing_rate_unit', 'TIME', '次', 70, NULL, NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000262, 800100088, 'zh-CN', '次');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000263, 800100088, 'en-US', 'Session');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000264, 800100088, 'ja-JP', '回');

INSERT IGNORE INTO p_dict_type (id, dict_code, kind, default_name, description, enabled, version, created_at, updated_at) VALUES (800001025, 'billing_subject_kind', 'SYSTEM', '收费科目类型', '收费科目计费维度', 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010073, 800001025, 'zh-CN', '收费科目类型', '收费科目计费维度');
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010074, 800001025, 'en-US', 'Billing Subject Kind', NULL);
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010075, 800001025, 'ja-JP', '請求科目種別', NULL);
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100089, 'billing_subject_kind', 'QUANTITY', '按量', 10, NULL, NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000265, 800100089, 'zh-CN', '按量');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000266, 800100089, 'en-US', 'By Quantity');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000267, 800100089, 'ja-JP', '数量制');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100090, 'billing_subject_kind', 'TIME', '按期', 20, NULL, NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000268, 800100090, 'zh-CN', '按期');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000269, 800100090, 'en-US', 'By Period');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000270, 800100090, 'ja-JP', '期間制');

INSERT IGNORE INTO p_dict_type (id, dict_code, kind, default_name, description, enabled, version, created_at, updated_at) VALUES (800001026, 'billing_collection_timing', 'SYSTEM', '收费时机', '按期科目的预收/后收方式', 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010076, 800001026, 'zh-CN', '收费时机', '按期科目的预收/后收方式');
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010077, 800001026, 'en-US', 'Collection Timing', NULL);
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010078, 800001026, 'ja-JP', '請求タイミング', NULL);
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100091, 'billing_collection_timing', 'ADVANCE', '预收', 10, NULL, NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000271, 800100091, 'zh-CN', '预收');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000272, 800100091, 'en-US', 'In Advance');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000273, 800100091, 'ja-JP', '前払い');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100092, 'billing_collection_timing', 'AFTER', '后收', 20, NULL, NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000274, 800100092, 'zh-CN', '后收');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000275, 800100092, 'en-US', 'In Arrears');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000276, 800100092, 'ja-JP', '後払い');

INSERT IGNORE INTO p_dict_type (id, dict_code, kind, default_name, description, enabled, version, created_at, updated_at) VALUES (800001027, 'billing_leave_policy', 'SYSTEM', '请假退费策略', '考勤联动请假退费规则', 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010079, 800001027, 'zh-CN', '请假退费策略', '考勤联动请假退费规则');
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010080, 800001027, 'en-US', 'Leave Refund Policy', NULL);
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010081, 800001027, 'ja-JP', '休暇返金ポリシー', NULL);
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100093, 'billing_leave_policy', 'ANY', '任意请假', 10, NULL, NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000277, 800100093, 'zh-CN', '任意请假');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000278, 800100093, 'en-US', 'Any Leave');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000279, 800100093, 'ja-JP', 'すべての休暇');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100094, 'billing_leave_policy', 'CONSECUTIVE', '连续请假', 20, NULL, NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000280, 800100094, 'zh-CN', '连续请假');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000281, 800100094, 'en-US', 'Consecutive Leave');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000282, 800100094, 'ja-JP', '連続休暇');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100095, 'billing_leave_policy', 'MANUAL', '人工核定', 30, NULL, NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000283, 800100095, 'zh-CN', '人工核定');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000284, 800100095, 'en-US', 'Manual Review');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000285, 800100095, 'ja-JP', '手動判定');

INSERT IGNORE INTO p_dict_type (id, dict_code, kind, default_name, description, enabled, version, created_at, updated_at) VALUES (800001028, 'billing_refund_mode', 'SYSTEM', '退费计算方式', '请假或离校退费折算方式', 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010082, 800001028, 'zh-CN', '退费计算方式', '请假或离校退费折算方式');
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010083, 800001028, 'en-US', 'Refund Mode', NULL);
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010084, 800001028, 'ja-JP', '返金計算方式', NULL);
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100096, 'billing_refund_mode', 'FIXED', '固定金额', 10, NULL, NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000286, 800100096, 'zh-CN', '固定金额');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000287, 800100096, 'en-US', 'Fixed Amount');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000288, 800100096, 'ja-JP', '定額');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100097, 'billing_refund_mode', 'MANUAL', '人工核定', 20, NULL, NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000289, 800100097, 'zh-CN', '人工核定');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000290, 800100097, 'en-US', 'Manual');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000291, 800100097, 'ja-JP', '手動');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100098, 'billing_refund_mode', 'PRORATED', '按日折算', 30, NULL, NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000292, 800100098, 'zh-CN', '按日折算');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000293, 800100098, 'en-US', 'Prorated');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000294, 800100098, 'ja-JP', '日割り');

INSERT IGNORE INTO p_dict_type (id, dict_code, kind, default_name, description, enabled, version, created_at, updated_at) VALUES (800001029, 'billing_partial_month_mode', 'SYSTEM', '不足月收费方式', '月中入离校收费策略', 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010085, 800001029, 'zh-CN', '不足月收费方式', '月中入离校收费策略');
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010086, 800001029, 'en-US', 'Partial Month Mode', NULL);
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010087, 800001029, 'ja-JP', '途中入退校課金方式', NULL);
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100099, 'billing_partial_month_mode', 'ATTENDANCE_DAYS', '按考勤日', 10, NULL, NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000295, 800100099, 'zh-CN', '按考勤日');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000296, 800100099, 'en-US', 'By Attendance Days');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000297, 800100099, 'ja-JP', '出席日数按分');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100100, 'billing_partial_month_mode', 'FULL', '整月', 20, NULL, NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000298, 800100100, 'zh-CN', '整月');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000299, 800100100, 'en-US', 'Full Month');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000300, 800100100, 'ja-JP', '満額');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100101, 'billing_partial_month_mode', 'HALF', '半月', 30, NULL, NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000301, 800100101, 'zh-CN', '半月');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000302, 800100101, 'en-US', 'Half Month');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000303, 800100101, 'ja-JP', '半額');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100102, 'billing_partial_month_mode', 'MANUAL', '人工核定', 40, NULL, NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000304, 800100102, 'zh-CN', '人工核定');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000305, 800100102, 'en-US', 'Manual');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000306, 800100102, 'ja-JP', '手動');

INSERT IGNORE INTO p_dict_type (id, dict_code, kind, default_name, description, enabled, version, created_at, updated_at) VALUES (800001030, 'tenant_status', 'SYSTEM', '租户状态', '机构/租户生命周期状态', 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010088, 800001030, 'zh-CN', '租户状态', '机构/租户生命周期状态');
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010089, 800001030, 'en-US', 'Tenant Status', NULL);
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010090, 800001030, 'ja-JP', 'テナントステータス', NULL);
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100103, 'tenant_status', 'ONBOARDING', '入驻中', 10, 'processing', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000307, 800100103, 'zh-CN', '入驻中');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000308, 800100103, 'en-US', 'Onboarding');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000309, 800100103, 'ja-JP', '導入中');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100104, 'tenant_status', 'ACTIVE', '已激活', 20, 'success', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000310, 800100104, 'zh-CN', '已激活');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000311, 800100104, 'en-US', 'Active');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000312, 800100104, 'ja-JP', '有効');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100105, 'tenant_status', 'SUSPENDED', '已停用', 30, 'warning', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000313, 800100105, 'zh-CN', '已停用');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000314, 800100105, 'en-US', 'Suspended');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000315, 800100105, 'ja-JP', '停止中');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100106, 'tenant_status', 'CLOSED', '已注销', 40, 'default', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000316, 800100106, 'zh-CN', '已注销');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000317, 800100106, 'en-US', 'Closed');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000318, 800100106, 'ja-JP', '解約済');

INSERT IGNORE INTO p_dict_type (id, dict_code, kind, default_name, description, enabled, version, created_at, updated_at) VALUES (800001031, 'admission_channel', 'BUSINESS', '招生渠道', '新生来源推广渠道（可由租户自定义扩展）', 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010091, 800001031, 'zh-CN', '招生渠道', '新生来源推广渠道（可由租户自定义扩展）');
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010092, 800001031, 'en-US', 'Admission Channel', NULL);
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010093, 800001031, 'ja-JP', '募集チャネル', NULL);
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100107, 'admission_channel', 'REFERRAL', '老生转介绍', 10, 'success', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000319, 800100107, 'zh-CN', '老生转介绍');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000320, 800100107, 'en-US', 'Referral');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000321, 800100107, 'ja-JP', '紹介');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100108, 'admission_channel', 'WECHAT', '微信推广', 20, 'processing', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000322, 800100108, 'zh-CN', '微信推广');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000323, 800100108, 'en-US', 'WeChat');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000324, 800100108, 'ja-JP', 'WeChat広告');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100109, 'admission_channel', 'WALK_IN', '自然到访', 30, 'default', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000325, 800100109, 'zh-CN', '自然到访');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000326, 800100109, 'en-US', 'Walk-In');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000327, 800100109, 'ja-JP', '直接来校');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100110, 'admission_channel', 'OFFLINE_EVENT', '线下宣讲', 40, 'warning', NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000328, 800100110, 'zh-CN', '线下宣讲');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000329, 800100110, 'en-US', 'Offline Event');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000330, 800100110, 'ja-JP', 'オフライン説明会');

INSERT IGNORE INTO p_dict_type (id, dict_code, kind, default_name, description, enabled, version, created_at, updated_at) VALUES (800001032, 'guardian_relation', 'BUSINESS', '家长关系', '学生监护人与学生关系（可由租户自定义扩展）', 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010094, 800001032, 'zh-CN', '家长关系', '学生监护人与学生关系（可由租户自定义扩展）');
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010095, 800001032, 'en-US', 'Guardian Relation', NULL);
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010096, 800001032, 'ja-JP', '保護者続柄', NULL);
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100111, 'guardian_relation', 'FATHER', '父亲', 10, NULL, NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000331, 800100111, 'zh-CN', '父亲');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000332, 800100111, 'en-US', 'Father');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000333, 800100111, 'ja-JP', '父');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100112, 'guardian_relation', 'MOTHER', '母亲', 20, NULL, NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000334, 800100112, 'zh-CN', '母亲');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000335, 800100112, 'en-US', 'Mother');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000336, 800100112, 'ja-JP', '母');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100113, 'guardian_relation', 'GRANDFATHER', '爷爷', 30, NULL, NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000337, 800100113, 'zh-CN', '爷爷');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000338, 800100113, 'en-US', 'Grandfather');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000339, 800100113, 'ja-JP', '祖父');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100114, 'guardian_relation', 'GRANDMOTHER', '奶奶', 40, NULL, NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000340, 800100114, 'zh-CN', '奶奶');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000341, 800100114, 'en-US', 'Grandmother');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000342, 800100114, 'ja-JP', '祖母');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100115, 'guardian_relation', 'OTHER', '其他监护人', 50, NULL, NULL, 1, 0, '2026-12-19 00:00:00.000', '2026-12-19 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000343, 800100115, 'zh-CN', '其他监护人');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000344, 800100115, 'en-US', 'Other Guardian');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000345, 800100115, 'ja-JP', 'その他保護者');

INSERT IGNORE INTO p_dict_type (id, dict_code, kind, default_name, description, enabled, version, created_at, updated_at) VALUES (800001033, 'dict_kind', 'SYSTEM', '字典分类', '数据字典分类（系统内置 / 业务扩展）', 1, 0, '2026-12-21 00:00:00.000', '2026-12-21 00:00:00.000');
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010097, 800001033, 'zh-CN', '字典分类', '数据字典分类（系统内置 / 业务扩展）');
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010098, 800001033, 'en-US', 'Dictionary Kind', NULL);
INSERT IGNORE INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (800010099, 800001033, 'ja-JP', '辞書種別', NULL);
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100116, 'dict_kind', 'SYSTEM', '系统内置', 10, 'processing', NULL, 1, 0, '2026-12-21 00:00:00.000', '2026-12-21 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000346, 800100116, 'zh-CN', '系统内置');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000347, 800100116, 'en-US', 'System Built-in');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000348, 800100116, 'ja-JP', 'システム内蔵');
INSERT IGNORE INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) VALUES (800100117, 'dict_kind', 'BUSINESS', '业务扩展', 20, 'success', NULL, 1, 0, '2026-12-21 00:00:00.000', '2026-12-21 00:00:00.000');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000349, 800100117, 'zh-CN', '业务扩展');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000350, 800100117, 'en-US', 'Business Extensible');
INSERT IGNORE INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (801000351, 800100117, 'ja-JP', '業務拡張');
