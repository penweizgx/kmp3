-- Phase 0.5：Hibernate 7 + Kotlin 映射验证用的模版表。
--
-- 与 outbox / persistence 的模版表同样只服务于 `ddl-auto=validate` 与克隆租户分表：
-- 运行时必须是空表（测试基座会在每个用例结束断言这一点）。
-- 列类型刻意与实体声明逐字对齐——validate 会替我们检查漂移。

-- 推荐写法：私有 setter 封装的实体（含 @Version 乐观锁）
CREATE TABLE IF NOT EXISTS t_map_course
(
    id       BIGINT       NOT NULL AUTO_INCREMENT,
    code     VARCHAR(32)  NOT NULL,
    capacity INT          NOT NULL,
    version  BIGINT       NOT NULL,
    PRIMARY KEY (id)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4;

-- 值对象嵌入：@Embedded + @AttributeOverride（含可空嵌入一组）
CREATE TABLE IF NOT EXISTS t_map_invoice
(
    id                BIGINT      NOT NULL AUTO_INCREMENT,
    total_cent        BIGINT      NOT NULL,
    total_currency    VARCHAR(3)  NOT NULL,
    discount_cent     BIGINT      NULL,
    discount_currency VARCHAR(3)  NULL,
    PRIMARY KEY (id)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4;

-- 集合值对象：@ElementCollection 会生成一张独立的表，必须同样满足表级隔离
CREATE TABLE IF NOT EXISTS t_map_student
(
    id   BIGINT      NOT NULL,
    name VARCHAR(64) NOT NULL,
    PRIMARY KEY (id)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4;

CREATE TABLE IF NOT EXISTS t_map_student_tag
(
    student_id BIGINT      NOT NULL,
    tag        VARCHAR(32) NOT NULL,
    PRIMARY KEY (student_id, tag)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4;

-- JSON 列：Hibernate 7 的 @JdbcTypeCode(SqlTypes.JSON) + Jackson 3 格式映射器
CREATE TABLE IF NOT EXISTS t_map_form_schema
(
    id          BIGINT NOT NULL,
    schema_json JSON   NOT NULL,
    PRIMARY KEY (id)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4;

-- 单表继承（SINGLE_TABLE）+ 鉴别列
CREATE TABLE IF NOT EXISTS t_map_schedule
(
    id        BIGINT       NOT NULL,
    kind      VARCHAR(20)  NOT NULL,
    status    VARCHAR(20)  NOT NULL,
    classroom VARCHAR(64)  NULL,
    seat_no   INT          NULL,
    PRIMARY KEY (id)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4;

-- 连接继承（JOINED）：子类各自一张表，都必须以 t_ 开头才能被封为租户表
CREATE TABLE IF NOT EXISTS t_map_lesson
(
    id    BIGINT       NOT NULL,
    title VARCHAR(100) NOT NULL,
    PRIMARY KEY (id)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4;

CREATE TABLE IF NOT EXISTS t_map_video_lesson
(
    id               BIGINT NOT NULL,
    duration_seconds INT    NOT NULL,
    PRIMARY KEY (id)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4;

-- 时间列：Instant 与 LocalDate / LocalDateTime 在同一张表上的语义
CREATE TABLE IF NOT EXISTS t_map_timeline
(
    id           BIGINT      NOT NULL,
    mark_at      DATETIME(6) NOT NULL,
    biz_date     DATE        NOT NULL,
    local_mark   DATETIME(6) NOT NULL,
    PRIMARY KEY (id)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4;

-- 主键策略：显式赋值的字符串主键（用于与 IDENTITY 对比批量插入能力）
CREATE TABLE IF NOT EXISTS t_map_seq_counter
(
    id            BIGINT NOT NULL,
    counter_value BIGINT      NOT NULL,
    PRIMARY KEY (id)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4;

-- Kotlin 映射探针：全部字段声明为 val（final 字段）但有无参构造
CREATE TABLE IF NOT EXISTS t_map_val_probe
(
    id    BIGINT      NOT NULL,
    label VARCHAR(32) NOT NULL,
    PRIMARY KEY (id)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4;

-- Kotlin 映射探针：无默认值的主构造参数（Kotlin 不会生成无参构造，除非启用 plugin.jpa）
CREATE TABLE IF NOT EXISTS t_map_noarg_probe
(
    id    BIGINT      NOT NULL,
    label VARCHAR(32) NOT NULL,
    PRIMARY KEY (id)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4;
