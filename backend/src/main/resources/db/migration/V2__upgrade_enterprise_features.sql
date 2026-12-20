-- ============================================================================
-- 通用异构数据库迁移平台 - 管控库演进脚本 (V2)
-- 新增：1. 免登录内网 IP 操作审计日志表 (mig_audit_log)
--       2. 增量同步水位线状态表 (mig_job_watermark)
--       3. 结构迁移 (DDL / 索引后置重建) 执行历史表 (mig_ddl_history)
-- ============================================================================

CREATE TABLE IF NOT EXISTS mig_audit_log (
    id             BIGINT        PRIMARY KEY,
    client_ip      VARCHAR(64)   NOT NULL,
    module         VARCHAR(32)   NOT NULL, -- DATASOURCE / PROJECT / DICT / JOB / BATCH / DIRTY / DDL
    action         VARCHAR(32)   NOT NULL, -- CREATE / UPDATE / DELETE / BATCH_GENERATE / START / PAUSE / RESUME / CANCEL / FIX / IGNORE / EXECUTE_DDL
    resource_name  VARCHAR(256),
    project_id     BIGINT,
    detail_text    TEXT,
    status         VARCHAR(16)   NOT NULL DEFAULT 'SUCCESS',
    error_msg      TEXT,
    created_at     TIMESTAMP     NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX IF NOT EXISTS idx_mig_audit_time ON mig_audit_log (created_at);
CREATE INDEX IF NOT EXISTS idx_mig_audit_ip ON mig_audit_log (client_ip, module);

CREATE TABLE IF NOT EXISTS mig_job_watermark (
    id              BIGINT        PRIMARY KEY,
    project_id      BIGINT        NOT NULL,
    job_id          BIGINT        NOT NULL,
    job_code        VARCHAR(64)   NOT NULL,
    watermark_col   VARCHAR(128)  NOT NULL,
    watermark_type  VARCHAR(24)   NOT NULL DEFAULT 'STRING', -- STRING / NUMBER / TIMESTAMP
    watermark_val   VARCHAR(256),
    last_batch_id   BIGINT,
    updated_at      TIMESTAMP     NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_mig_job_wm ON mig_job_watermark (project_id, job_id);

CREATE TABLE IF NOT EXISTS mig_ddl_history (
    id             BIGINT        PRIMARY KEY,
    project_id     BIGINT        NOT NULL,
    source_table   VARCHAR(128)  NOT NULL,
    target_table   VARCHAR(128)  NOT NULL,
    ddl_type       VARCHAR(24)   NOT NULL, -- CREATE_TABLE / CREATE_INDEX
    ddl_sql        TEXT          NOT NULL,
    status         VARCHAR(16)   NOT NULL, -- SUCCESS / FAILED
    error_msg      TEXT,
    client_ip      VARCHAR(64),
    executed_at    TIMESTAMP     NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX IF NOT EXISTS idx_mig_ddl_prj ON mig_ddl_history (project_id, executed_at);
