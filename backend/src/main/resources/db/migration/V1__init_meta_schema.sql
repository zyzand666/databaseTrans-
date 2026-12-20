-- ============================================================================
-- 通用异构数据库迁移平台 - 管控库初始化脚本 (V1)
-- 兼容目标：默认内嵌 H2 (MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE)
--          同时兼容外部 PostgreSQL / openGauss 管控库
-- ============================================================================

-- 1. 动态数据源配置表（源库/中转库/目标库全部前端配置）
CREATE TABLE mig_datasource (
    id                BIGINT        PRIMARY KEY,
    name              VARCHAR(128)  NOT NULL,
    role              VARCHAR(16)   NOT NULL, -- SOURCE / TARGET / BOTH
    db_type           VARCHAR(32)   NOT NULL, -- ORACLE / OPENGAUSS / MYSQL / POSTGRESQL / DM / KINGBASE / GENERIC
    host              VARCHAR(128),
    port              INT,
    database_name     VARCHAR(128),           -- DB名 / Oracle ServiceName 或 SID
    default_schema    VARCHAR(128),
    jdbc_url          VARCHAR(512)  NOT NULL,
    driver_class      VARCHAR(256),
    driver_jar        VARCHAR(256),           -- 外置 ./drivers/ 目录下的 jar 文件名，内置驱动为空
    username          VARCHAR(128)  NOT NULL,
    password_enc      VARCHAR(512)  NOT NULL, -- AES-256-GCM 密文
    ext_params_json   TEXT,                   -- 连接扩展参数、SSH 配置(用于远程 impdp)等
    last_test_status  VARCHAR(16),            -- SUCCESS / FAILED
    last_test_time    TIMESTAMP,
    remark            VARCHAR(512),
    created_by        VARCHAR(64)   DEFAULT 'admin',
    created_at        TIMESTAMP     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at        TIMESTAMP     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    deleted           SMALLINT      NOT NULL DEFAULT 0
);
CREATE INDEX idx_mig_ds_type_role ON mig_datasource (db_type, role);

-- 2. 迁移项目主表
CREATE TABLE mig_project (
    id                BIGINT        PRIMARY KEY,
    project_code      VARCHAR(64)   NOT NULL,
    name              VARCHAR(128)  NOT NULL,
    source_ds_id      BIGINT        NOT NULL,
    source_schema     VARCHAR(128)  NOT NULL,
    target_ds_id      BIGINT        NOT NULL,
    target_schema     VARCHAR(128)  NOT NULL,
    global_config_json TEXT,                  -- 默认并发数、脏数据熔断阈值、全局 STRIP_NUL 开关等
    status            VARCHAR(16)   NOT NULL DEFAULT 'DRAFT', -- DRAFT / READY / RUNNING / COMPLETED / ARCHIVED
    remark            VARCHAR(512),
    created_by        VARCHAR(64)   DEFAULT 'admin',
    created_at        TIMESTAMP     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at        TIMESTAMP     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    deleted           SMALLINT      NOT NULL DEFAULT 0
);
CREATE UNIQUE INDEX uk_mig_project_code ON mig_project (project_code, deleted);

-- 3. 前置导入任务表（如 Oracle DMP 导入中转库，支持本地/SSH/旁路）
CREATE TABLE mig_preimport_job (
    id                BIGINT        PRIMARY KEY,
    project_id        BIGINT        NOT NULL,
    datasource_id     BIGINT        NOT NULL,
    import_type       VARCHAR(32)   NOT NULL, -- ORACLE_IMPDP_LOCAL / ORACLE_IMPDP_SSH / BYPASS
    file_path         VARCHAR(512),           -- DMP 文件路径或目录对象文件名
    target_schema     VARCHAR(128)  NOT NULL, -- 用户在前端选择的已有中转 Schema
    params_json       TEXT,                   -- REMAP_SCHEMA / REMAP_TABLESPACE / PARALLEL 等
    rendered_cmd      TEXT,                   -- 脱敏后的实际执行命令
    status            VARCHAR(16)   NOT NULL DEFAULT 'PENDING', -- PENDING / RUNNING / SUCCESS / FAILED / CANCELLED
    log_file_path     VARCHAR(512),
    error_msg         TEXT,
    start_time        TIMESTAMP,
    end_time          TIMESTAMP,
    created_at        TIMESTAMP     NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX idx_mig_preimport_prj ON mig_preimport_job (project_id);

-- 4. 业务字典分组表（值转换 Lookup）
CREATE TABLE mig_dict_group (
    id                BIGINT        PRIMARY KEY,
    project_id        BIGINT,                 -- NULL 表示全局共享字典，非 NULL 表示项目私有字典
    dict_code         VARCHAR(64)   NOT NULL,
    dict_name         VARCHAR(128)  NOT NULL,
    remark            VARCHAR(512),
    created_at        TIMESTAMP     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at        TIMESTAMP     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    deleted           SMALLINT      NOT NULL DEFAULT 0
);
CREATE INDEX idx_mig_dict_grp_prj ON mig_dict_group (project_id, dict_code);

-- 5. 业务字典明细表
CREATE TABLE mig_dict_item (
    id                BIGINT        PRIMARY KEY,
    group_id          BIGINT        NOT NULL,
    source_val        VARCHAR(256)  NOT NULL,
    target_val        VARCHAR(256),
    sort_order        INT           DEFAULT 0,
    remark            VARCHAR(256)
);
CREATE INDEX idx_mig_dict_item_grp ON mig_dict_item (group_id);

-- 6. M:N 映射任务单元表（核心配置，含 JSON DSL 与 DAG 依赖）
CREATE TABLE mig_mapping_job (
    id                BIGINT        PRIMARY KEY,
    project_id        BIGINT        NOT NULL,
    job_code          VARCHAR(64)   NOT NULL,
    job_name          VARCHAR(128)  NOT NULL,
    mapping_type      VARCHAR(16)   NOT NULL, -- ONE_TO_ONE / N_TO_ONE / ONE_TO_N / M_TO_N
    enabled           SMALLINT      NOT NULL DEFAULT 1,
    dsl_json          TEXT          NOT NULL, -- 完整 MappingJobDsl JSON
    depends_on_json   TEXT,                   -- 依赖的上游 job_code 数组 JSON
    ui_layout_json    TEXT,                   -- React Flow DAG 节点坐标 {x, y}
    version           INT           NOT NULL DEFAULT 1,
    created_at        TIMESTAMP     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at        TIMESTAMP     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    deleted           SMALLINT      NOT NULL DEFAULT 0
);
CREATE UNIQUE INDEX uk_mig_job_code ON mig_mapping_job (project_id, job_code, deleted);

-- 7. 映射配置历史快照表（支持版本对比与一键回滚）
CREATE TABLE mig_mapping_snapshot (
    id                BIGINT        PRIMARY KEY,
    job_id            BIGINT        NOT NULL,
    version           INT           NOT NULL,
    dsl_json          TEXT          NOT NULL,
    change_note       VARCHAR(256),
    created_by        VARCHAR(64)   DEFAULT 'admin',
    created_at        TIMESTAMP     NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX idx_mig_snap_job ON mig_mapping_snapshot (job_id, version);

-- 8. 迁移执行批次主表
CREATE TABLE mig_exec_batch (
    id                BIGINT        PRIMARY KEY,
    project_id        BIGINT        NOT NULL,
    batch_no          VARCHAR(64)   NOT NULL,
    trigger_type      VARCHAR(24)   NOT NULL, -- FULL / SELECTED / RESUME / DIRTY_RETRY
    parent_batch_id   BIGINT,                 -- 断点续传或脏数据重跑时指向原批次
    selected_jobs_json TEXT,                  -- 本批次包含的 job_id 列表
    status            VARCHAR(16)   NOT NULL DEFAULT 'PENDING', -- PENDING / RUNNING / PAUSED / SUCCESS / PARTIAL_FAIL / FAILED / CANCELLED
    total_jobs        INT           NOT NULL DEFAULT 0,
    finished_jobs     INT           NOT NULL DEFAULT 0,
    total_read        BIGINT        NOT NULL DEFAULT 0,
    total_write       BIGINT        NOT NULL DEFAULT 0,
    total_dirty       BIGINT        NOT NULL DEFAULT 0,
    idmap_dir         VARCHAR(512),           -- 本地 MapDB/RocksDB 目录 ./data/idmap/{batchNo}
    start_time        TIMESTAMP,
    end_time          TIMESTAMP,
    created_by        VARCHAR(64)   DEFAULT 'admin',
    created_at        TIMESTAMP     NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE UNIQUE INDEX uk_mig_batch_no ON mig_exec_batch (batch_no);
CREATE INDEX idx_mig_batch_prj ON mig_exec_batch (project_id, created_at);

-- 9. 批次内单 Job 运行态表
CREATE TABLE mig_exec_job_run (
    id                BIGINT        PRIMARY KEY,
    batch_id          BIGINT        NOT NULL,
    job_id            BIGINT        NOT NULL,
    job_code          VARCHAR(64)   NOT NULL,
    dsl_snapshot_json TEXT          NOT NULL, -- 固化执行瞬间的 DSL，防止执行中途被改配置污染
    status            VARCHAR(16)   NOT NULL DEFAULT 'PENDING', -- PENDING / WAITING_DEP / RUNNING / PAUSED / SUCCESS / FAILED / FUSED / CANCELLED
    total_shards      INT           NOT NULL DEFAULT 0,
    finished_shards   INT           NOT NULL DEFAULT 0,
    read_rows         BIGINT        NOT NULL DEFAULT 0,
    write_rows        BIGINT        NOT NULL DEFAULT 0,
    dirty_rows        BIGINT        NOT NULL DEFAULT 0,
    avg_tps           DOUBLE        DEFAULT 0,
    seq_sync_status   VARCHAR(16),            -- SKIPPED / SUCCESS / FAILED
    error_msg         TEXT,
    start_time        TIMESTAMP,
    end_time          TIMESTAMP
);
CREATE INDEX idx_mig_jobrun_batch ON mig_exec_job_run (batch_id, status);

-- 10. 分片断点续传状态表（断点续传最小粒度）
CREATE TABLE mig_exec_shard (
    id                BIGINT        PRIMARY KEY,
    batch_id          BIGINT        NOT NULL,
    job_run_id        BIGINT        NOT NULL,
    shard_index       INT           NOT NULL,
    split_strategy    VARCHAR(32)   NOT NULL, -- ORACLE_ROWID / PK_RANGE / SINGLE_STREAM
    split_range_json  TEXT          NOT NULL, -- 分片区间参数 {"startRowId":"...", "endRowId":"..."}
    id_block_json     TEXT,                   -- 若启用新自增号段，记录分配给该分片的号段 {"t_account":[10001,20000]}
    status            VARCHAR(16)   NOT NULL DEFAULT 'PENDING', -- PENDING / RUNNING / SUCCESS / FAILED / CANCELLED
    read_rows         BIGINT        NOT NULL DEFAULT 0,
    write_rows        BIGINT        NOT NULL DEFAULT 0,
    dirty_rows        BIGINT        NOT NULL DEFAULT 0,
    retry_count       INT           NOT NULL DEFAULT 0,
    error_msg         TEXT,
    start_time        TIMESTAMP,
    end_time          TIMESTAMP
);
CREATE INDEX idx_mig_shard_jobrun ON mig_exec_shard (job_run_id, status);

-- 11. 脏数据死信隔离表（单 Job 熔断阈值内落表，超阈值溢出本地 JSONL）
CREATE TABLE mig_dirty_record (
    id                    BIGINT        PRIMARY KEY,
    batch_id              BIGINT        NOT NULL,
    job_run_id            BIGINT        NOT NULL,
    shard_id              BIGINT        NOT NULL,
    target_table          VARCHAR(128)  NOT NULL,
    source_pk             VARCHAR(256),
    source_row_json       TEXT          NOT NULL,
    transformed_row_json  TEXT,
    stage                 VARCHAR(16)   NOT NULL, -- TRANSFORM / WRITE
    error_type            VARCHAR(64),            -- LENGTH_EXCEED / UNIQUE_CONFLICT / TYPE_CAST / NOT_NULL / EXPR_ERR
    error_msg             TEXT          NOT NULL,
    fix_status            VARCHAR(16)   NOT NULL DEFAULT 'UNFIXED', -- UNFIXED / FIXED_RETRY_OK / IGNORED
    fixed_row_json        TEXT,
    created_at            TIMESTAMP     NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX idx_mig_dirty_jobrun ON mig_dirty_record (job_run_id, fix_status);
CREATE INDEX idx_mig_dirty_batch ON mig_dirty_record (batch_id, target_table);

-- 12. 数据对账报告表
CREATE TABLE mig_verify_report (
    id                BIGINT        PRIMARY KEY,
    batch_id          BIGINT        NOT NULL,
    job_run_id        BIGINT        NOT NULL,
    target_table      VARCHAR(128)  NOT NULL,
    verify_type       VARCHAR(16)   NOT NULL, -- COUNT / SUM / MIN_MAX / SAMPLE
    column_name       VARCHAR(128),
    source_val        VARCHAR(256),
    target_val        VARCHAR(256),
    diff_val          VARCHAR(256),
    passed            SMALLINT      NOT NULL, -- 1=通过 0=不一致
    detail_json       TEXT,                   -- 抽样差异明细
    verified_at       TIMESTAMP     NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX idx_mig_verify_batch ON mig_verify_report (batch_id, passed);
