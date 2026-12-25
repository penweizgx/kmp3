-- 租户与入驻的模版表（platform-tenant，Phase 0.7.2）
--
-- 这三张都是**平台级**表（p_ 前缀），因此**没有租户分表、也不会被克隆**：
-- 入驻发生在"租户还不存在"的时刻，租户注册表本身不可能按租户隔离。
-- 分表清单由 JPA 元模型推导（TenantTableRegistry），这里只需保证模版表能被
-- ddl-auto=validate 校验通过——列类型必须与实体映射严格一致。

-- 租户注册表（RM1 的写侧根表）
--
-- ⚠️ **`opt_*` 四列（全仓统一的技术列标准，见 ADR-0005 §14 与 `OptAuditedEntity`）**：
-- 会被 UPDATE 的业务实体（有单列 `id` 主键）一律带这四列，列名/类型/注释逐字一致：
--   opt_created_at  BIGINT NOT NULL            记录首次插入数据库的时间戳（epoch 毫秒，UTC）
--   opt_modified_at BIGINT NOT NULL            数据最新修改时间戳（epoch 毫秒，UTC）
--   opt_version     INT    NOT NULL DEFAULT 0  数据修改的版本号（乐观锁）
--   opt_deleted     BIGINT NOT NULL DEFAULT 0  是否被逻辑删除 0 否 1已删除
-- 用 BIGINT 毫秒而不是 DATETIME：技术列没有时区解释空间，跨库比对与排障脚本最不容易出错；
-- 业务语义的时间（注册时间、入职时间、开结班日期）**另有专列**，不并入这四列。
-- 只增不改的表（幂等记录、发件箱）与联合主键的集合表**不带**这四列。

CREATE TABLE IF NOT EXISTS p_tenant
(
    id                 BIGINT  NOT NULL COMMENT '租户 id（7 位编号，1000001 起；会作为分表后缀与单位 id 前缀）',
    name               VARCHAR(128) NOT NULL COMMENT '机构名称',
    address            VARCHAR(255) NULL COMMENT '机构地址',
    instance_key       VARCHAR(64) NOT NULL DEFAULT 'default' COMMENT '租户库所在实例配置键',
    status             VARCHAR(16)  NOT NULL COMMENT 'ONBOARDING/ACTIVE/SUSPENDED/CLOSED',
    creator_account_id BIGINT  NOT NULL COMMENT '创建者（管理员）账号 id',
    registered_at      DATETIME(6)  NOT NULL COMMENT '入驻受理时间',
    activated_at       DATETIME(6)  NULL COMMENT '激活时间',
    opt_created_at     BIGINT       NOT NULL COMMENT '记录首次插入数据库的时间戳',
    opt_modified_at    BIGINT       NOT NULL COMMENT '数据最新修改时间戳',
    opt_version        INT          NOT NULL DEFAULT 0 COMMENT '数据修改的版本号',
    opt_deleted        BIGINT       NOT NULL DEFAULT 0 COMMENT '逻辑删除标记：0 未删除，已删除存该行 id',
    PRIMARY KEY (id),
    KEY idx_p_tenant_creator (creator_account_id),
    KEY idx_p_tenant_status (status)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT ='租户注册表';
-- 注意：不再有 tenant_code 短码列与其唯一索引。旧设计是"雪花 id + 6 位短码"两套编号，
-- 2026-09 口径收敛为"租户 id 本身就是 7 位可读编号"，唯一性由主键承担。

-- 入驻案（RM2 的写侧根表）
CREATE TABLE IF NOT EXISTS p_onboarding_case
(
    id             BIGINT NOT NULL COMMENT '入驻案 id（雪花 id）',
    tenant_id      BIGINT NOT NULL COMMENT '关联租户 id',
    required_steps JSON        NOT NULL COMMENT '必需步骤集合（JSON 数组）',
    reports        JSON        NOT NULL COMMENT '步骤回报时间线（RM2 steps JSON[]）',
    finalized_at   DATETIME(6) NULL COMMENT '入驻案结束时间',
    opt_created_at  BIGINT      NOT NULL COMMENT '记录首次插入数据库的时间戳',
    opt_modified_at BIGINT      NOT NULL COMMENT '数据最新修改时间戳',
    opt_version     INT         NOT NULL DEFAULT 0 COMMENT '数据修改的版本号',
    opt_deleted     BIGINT      NOT NULL DEFAULT 0 COMMENT '逻辑删除标记：0 未删除，已删除存该行 id',
    PRIMARY KEY (id),
    KEY idx_p_onboarding_case_tenant (tenant_id, finalized_at)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT ='租户入驻案';

-- 序列计数器（租户编号：1000001 起；单位/下级序号：见 org-structure）
--
-- 刻意**不建实体**：它由 MySqlTenantIdSequence（以及 org-structure 的序号发放器）
-- 用原生 SQL 访问（行锁自增，见该类 KDoc 说明为何不用 AUTO_INCREMENT）。
-- 因此 ddl-auto=validate 不会校验它，本文件的定义就是它的事实来源。
-- 序列名规范 `<上下文>:<用途>[:<租户>]`——这张表是跨上下文共享的平台表，
-- 不带前缀的名字在序列变多之后无法判断归属。
CREATE TABLE IF NOT EXISTS p_seq_counter
(
    name     VARCHAR(64) NOT NULL COMMENT '序列名（同一张表服务多种序列）',
    next_val BIGINT      NOT NULL COMMENT '下一个待发放的值',
    PRIMARY KEY (name)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT ='平台序列计数器';
