package com.company.migrator.config;

import com.company.migrator.common.BizException;
import com.company.migrator.common.ErrorCode;
import java.sql.Clob;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 多方言管控库表结构初始化器（统一 MIGZYZ_ 前缀，共 15 张表）：
 * - 兼容 H2 / DM8 / openGauss / PostgreSQL / MySQL / Oracle
 * - 幂等建表与建索引（通过 DatabaseMetaData 精准探测，不依赖 Flyway 方言限制）
 * - 自动将旧版 H2 的 mig_* 存量表数据平滑拷贝到 migzyz_*（仅在首次升级且新表为空时执行）
 */
public final class MetaStoreSchemaInitializer {
    private static final Logger log = LoggerFactory.getLogger(MetaStoreSchemaInitializer.class);

    public static final String TABLE_PREFIX = "MIGZYZ_";
    public static final Pattern SAFE_SCHEMA_PATTERN = Pattern.compile("^[A-Za-z_][A-Za-z0-9_$]{0,63}$");

    /**
     * 强制校验 Schema 标识符白名单，防止 SQL 注入与响应头注入。
     */
    public static String sanitizeSchema(String schema) {
        if (schema == null) {
            return null;
        }
        String trimmed = schema.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        if (!SAFE_SCHEMA_PATTERN.matcher(trimmed).matches()) {
            throw new BizException(ErrorCode.INVALID_PARAM, "非法的 Schema 标识符");
        }
        return trimmed;
    }

    public static class TableDef {
        public final String legacyName;
        public final String tableName;
        public final String label;
        public final String createBodyTemplate;
        public final List<String> indexTemplates;

        TableDef(String legacyName, String tableName, String label,
                 String createBodyTemplate, String... indexTemplates) {
            this.legacyName = legacyName;
            this.tableName = tableName;
            this.label = label;
            this.createBodyTemplate = createBodyTemplate;
            this.indexTemplates = Arrays.asList(indexTemplates);
        }
    }

    public static final List<TableDef> TABLES = Collections.unmodifiableList(Arrays.asList(
            new TableDef("mig_datasource", "migzyz_datasource", "数据源配置",
                    "id {BIGINT} PRIMARY KEY,"
                            + " name {VC128} NOT NULL,"
                            + " role {VC16} NOT NULL,"
                            + " db_type {VC32} NOT NULL,"
                            + " host {VC128},"
                            + " port {INT},"
                            + " database_name {VC128},"
                            + " default_schema {VC128},"
                            + " jdbc_url {VC512} NOT NULL,"
                            + " driver_class {VC256},"
                            + " driver_jar {VC256},"
                            + " username {VC128} NOT NULL,"
                            + " password_enc {VC512} NOT NULL,"
                            + " ext_params_json {TEXT},"
                            + " last_test_status {VC16},"
                            + " last_test_time {TS},"
                            + " remark {VC512},"
                            + " created_by {VC64} DEFAULT 'admin',"
                            + " created_at {TS} DEFAULT CURRENT_TIMESTAMP NOT NULL,"
                            + " updated_at {TS} DEFAULT CURRENT_TIMESTAMP NOT NULL,"
                            + " deleted {SMALLINT} DEFAULT 0 NOT NULL",
                    "CREATE INDEX idx_migzyz_ds_type_role ON {TBL} (db_type, role)"),

            new TableDef("mig_project", "migzyz_project", "迁移项目",
                    "id {BIGINT} PRIMARY KEY,"
                            + " project_code {VC64} NOT NULL,"
                            + " name {VC128} NOT NULL,"
                            + " source_ds_id {BIGINT} NOT NULL,"
                            + " source_schema {VC128} NOT NULL,"
                            + " target_ds_id {BIGINT} NOT NULL,"
                            + " target_schema {VC128} NOT NULL,"
                            + " global_config_json {TEXT},"
                            + " status {VC16} DEFAULT 'DRAFT' NOT NULL,"
                            + " remark {VC512},"
                            + " created_by {VC64} DEFAULT 'admin',"
                            + " created_at {TS} DEFAULT CURRENT_TIMESTAMP NOT NULL,"
                            + " updated_at {TS} DEFAULT CURRENT_TIMESTAMP NOT NULL,"
                            + " deleted {SMALLINT} DEFAULT 0 NOT NULL",
                    "CREATE UNIQUE INDEX uk_migzyz_project_code ON {TBL} (project_code, deleted)"),

            new TableDef("mig_preimport_job", "migzyz_preimport_job", "前置导入任务",
                    "id {BIGINT} PRIMARY KEY,"
                            + " project_id {BIGINT} NOT NULL,"
                            + " datasource_id {BIGINT} NOT NULL,"
                            + " import_type {VC32} NOT NULL,"
                            + " file_path {VC512},"
                            + " target_schema {VC128} NOT NULL,"
                            + " params_json {TEXT},"
                            + " rendered_cmd {TEXT},"
                            + " status {VC16} DEFAULT 'PENDING' NOT NULL,"
                            + " log_file_path {VC512},"
                            + " error_msg {TEXT},"
                            + " start_time {TS},"
                            + " end_time {TS},"
                            + " created_at {TS} DEFAULT CURRENT_TIMESTAMP NOT NULL",
                    "CREATE INDEX idx_migzyz_preimport_prj ON {TBL} (project_id)"),

            new TableDef("mig_dict_group", "migzyz_dict_group", "业务字典分组",
                    "id {BIGINT} PRIMARY KEY,"
                            + " project_id {BIGINT},"
                            + " dict_code {VC64} NOT NULL,"
                            + " dict_name {VC128} NOT NULL,"
                            + " remark {VC512},"
                            + " created_at {TS} DEFAULT CURRENT_TIMESTAMP NOT NULL,"
                            + " updated_at {TS} DEFAULT CURRENT_TIMESTAMP NOT NULL,"
                            + " deleted {SMALLINT} DEFAULT 0 NOT NULL",
                    "CREATE INDEX idx_migzyz_dict_grp_prj ON {TBL} (project_id, dict_code)"),

            new TableDef("mig_dict_item", "migzyz_dict_item", "业务字典明细",
                    "id {BIGINT} PRIMARY KEY,"
                            + " group_id {BIGINT} NOT NULL,"
                            + " source_val {VC256} NOT NULL,"
                            + " target_val {VC256},"
                            + " sort_order {INT} DEFAULT 0,"
                            + " remark {VC256}",
                    "CREATE INDEX idx_migzyz_dict_item_grp ON {TBL} (group_id)"),

            new TableDef("mig_mapping_job", "migzyz_mapping_job", "映射任务定义",
                    "id {BIGINT} PRIMARY KEY,"
                            + " project_id {BIGINT} NOT NULL,"
                            + " job_code {VC64} NOT NULL,"
                            + " job_name {VC128} NOT NULL,"
                            + " mapping_type {VC16} NOT NULL,"
                            + " enabled {SMALLINT} DEFAULT 1 NOT NULL,"
                            + " dsl_json {TEXT} NOT NULL,"
                            + " depends_on_json {TEXT},"
                            + " ui_layout_json {TEXT},"
                            + " version {INT} DEFAULT 1 NOT NULL,"
                            + " created_at {TS} DEFAULT CURRENT_TIMESTAMP NOT NULL,"
                            + " updated_at {TS} DEFAULT CURRENT_TIMESTAMP NOT NULL,"
                            + " deleted {SMALLINT} DEFAULT 0 NOT NULL",
                    "CREATE UNIQUE INDEX uk_migzyz_job_code ON {TBL} (project_id, job_code, deleted)",
                    "CREATE INDEX idx_migzyz_job_proj_en ON {TBL} (project_id, deleted, enabled)"),

            new TableDef("mig_mapping_snapshot", "migzyz_mapping_snapshot", "映射版本快照",
                    "id {BIGINT} PRIMARY KEY,"
                            + " job_id {BIGINT} NOT NULL,"
                            + " version {INT} NOT NULL,"
                            + " dsl_json {TEXT} NOT NULL,"
                            + " change_note {VC256},"
                            + " created_by {VC64} DEFAULT 'admin',"
                            + " created_at {TS} DEFAULT CURRENT_TIMESTAMP NOT NULL",
                    "CREATE INDEX idx_migzyz_snap_job ON {TBL} (job_id, version)"),

            new TableDef("mig_exec_batch", "migzyz_exec_batch", "执行批次主表",
                    "id {BIGINT} PRIMARY KEY,"
                            + " project_id {BIGINT} NOT NULL,"
                            + " batch_no {VC64} NOT NULL,"
                            + " trigger_type {VC24} NOT NULL,"
                            + " parent_batch_id {BIGINT},"
                            + " selected_jobs_json {TEXT},"
                            + " status {VC16} DEFAULT 'PENDING' NOT NULL,"
                            + " total_jobs {INT} DEFAULT 0 NOT NULL,"
                            + " finished_jobs {INT} DEFAULT 0 NOT NULL,"
                            + " total_read {BIGINT} DEFAULT 0 NOT NULL,"
                            + " total_write {BIGINT} DEFAULT 0 NOT NULL,"
                            + " total_dirty {BIGINT} DEFAULT 0 NOT NULL,"
                            + " idmap_dir {VC512},"
                            + " start_time {TS},"
                            + " end_time {TS},"
                            + " created_by {VC64} DEFAULT 'admin',"
                            + " created_at {TS} DEFAULT CURRENT_TIMESTAMP NOT NULL",
                    "CREATE UNIQUE INDEX uk_migzyz_batch_no ON {TBL} (batch_no)",
                    "CREATE INDEX idx_migzyz_batch_prj ON {TBL} (project_id, created_at)"),

            new TableDef("mig_exec_job_run", "migzyz_exec_job_run", "批次任务运行态",
                    "id {BIGINT} PRIMARY KEY,"
                            + " batch_id {BIGINT} NOT NULL,"
                            + " job_id {BIGINT} NOT NULL,"
                            + " job_code {VC64} NOT NULL,"
                            + " dsl_snapshot_json {TEXT} NOT NULL,"
                            + " status {VC16} DEFAULT 'PENDING' NOT NULL,"
                            + " total_shards {INT} DEFAULT 0 NOT NULL,"
                            + " finished_shards {INT} DEFAULT 0 NOT NULL,"
                            + " read_rows {BIGINT} DEFAULT 0 NOT NULL,"
                            + " write_rows {BIGINT} DEFAULT 0 NOT NULL,"
                            + " dirty_rows {BIGINT} DEFAULT 0 NOT NULL,"
                            + " avg_tps {DOUBLE} DEFAULT 0,"
                            + " seq_sync_status {VC16},"
                            + " error_msg {TEXT},"
                            + " start_time {TS},"
                            + " end_time {TS}",
                    "CREATE INDEX idx_migzyz_jobrun_batch ON {TBL} (batch_id, status)"),

            new TableDef("mig_exec_shard", "migzyz_exec_shard", "分片断点续传表",
                    "id {BIGINT} PRIMARY KEY,"
                            + " batch_id {BIGINT} NOT NULL,"
                            + " job_run_id {BIGINT} NOT NULL,"
                            + " shard_index {INT} NOT NULL,"
                            + " split_strategy {VC32} NOT NULL,"
                            + " split_range_json {TEXT} NOT NULL,"
                            + " id_block_json {TEXT},"
                            + " status {VC16} DEFAULT 'PENDING' NOT NULL,"
                            + " read_rows {BIGINT} DEFAULT 0 NOT NULL,"
                            + " write_rows {BIGINT} DEFAULT 0 NOT NULL,"
                            + " dirty_rows {BIGINT} DEFAULT 0 NOT NULL,"
                            + " retry_count {INT} DEFAULT 0 NOT NULL,"
                            + " error_msg {TEXT},"
                            + " start_time {TS},"
                            + " end_time {TS}",
                    "CREATE INDEX idx_migzyz_shard_jobrun ON {TBL} (job_run_id, status)",
                    "CREATE INDEX idx_migzyz_shard_batch ON {TBL} (batch_id, job_run_id, shard_index)"),

            new TableDef("mig_dirty_record", "migzyz_dirty_record", "脏数据死信表",
                    "id {BIGINT} PRIMARY KEY,"
                            + " batch_id {BIGINT} NOT NULL,"
                            + " job_run_id {BIGINT} NOT NULL,"
                            + " shard_id {BIGINT} NOT NULL,"
                            + " target_table {VC128} NOT NULL,"
                            + " source_pk {VC256},"
                            + " source_row_json {TEXT} NOT NULL,"
                            + " transformed_row_json {TEXT},"
                            + " stage {VC16} NOT NULL,"
                            + " error_type {VC64},"
                            + " error_msg {TEXT} NOT NULL,"
                            + " fix_status {VC16} DEFAULT 'UNFIXED' NOT NULL,"
                            + " fixed_row_json {TEXT},"
                            + " created_at {TS} DEFAULT CURRENT_TIMESTAMP NOT NULL",
                    "CREATE INDEX idx_migzyz_dirty_jobrun ON {TBL} (job_run_id, fix_status)",
                    "CREATE INDEX idx_migzyz_dirty_batch ON {TBL} (batch_id, target_table)",
                    "CREATE INDEX idx_migzyz_dirty_batch_status ON {TBL} (batch_id, fix_status, id)"),

            new TableDef("mig_verify_report", "migzyz_verify_report", "深度核验报告表",
                    "id {BIGINT} PRIMARY KEY,"
                            + " batch_id {BIGINT} NOT NULL,"
                            + " job_run_id {BIGINT} NOT NULL,"
                            + " target_table {VC128} NOT NULL,"
                            + " verify_type {VC16} NOT NULL,"
                            + " column_name {VC128},"
                            + " source_val {VC256},"
                            + " target_val {VC256},"
                            + " diff_val {VC256},"
                            + " passed {SMALLINT} NOT NULL,"
                            + " detail_json {TEXT},"
                            + " verified_at {TS} DEFAULT CURRENT_TIMESTAMP NOT NULL",
                    "CREATE INDEX idx_migzyz_verify_batch ON {TBL} (batch_id, passed)"),

            new TableDef("mig_audit_log", "migzyz_audit_log", "内网 IP 操作审计日志",
                    "id {BIGINT} PRIMARY KEY,"
                            + " client_ip {VC64} NOT NULL,"
                            + " module {VC32} NOT NULL,"
                            + " action {VC32} NOT NULL,"
                            + " resource_name {VC256},"
                            + " project_id {BIGINT},"
                            + " detail_text {TEXT},"
                            + " status {VC16} DEFAULT 'SUCCESS' NOT NULL,"
                            + " error_msg {TEXT},"
                            + " created_at {TS} DEFAULT CURRENT_TIMESTAMP NOT NULL",
                    "CREATE INDEX idx_migzyz_audit_time ON {TBL} (created_at)",
                    "CREATE INDEX idx_migzyz_audit_ip ON {TBL} (client_ip, module)"),

            new TableDef("mig_job_watermark", "migzyz_job_watermark", "增量同步水位线",
                    "id {BIGINT} PRIMARY KEY,"
                            + " project_id {BIGINT} NOT NULL,"
                            + " job_id {BIGINT} NOT NULL,"
                            + " job_code {VC64} NOT NULL,"
                            + " watermark_col {VC128} NOT NULL,"
                            + " watermark_type {VC24} DEFAULT 'STRING' NOT NULL,"
                            + " watermark_val {VC256},"
                            + " last_batch_id {BIGINT},"
                            + " updated_at {TS} DEFAULT CURRENT_TIMESTAMP NOT NULL",
                    "CREATE UNIQUE INDEX uk_migzyz_job_wm ON {TBL} (project_id, job_id)",
                    "CREATE INDEX idx_migzyz_wm_job ON {TBL} (job_id)"),

            new TableDef("mig_ddl_history", "migzyz_ddl_history", "结构迁移 DDL 历史",
                    "id {BIGINT} PRIMARY KEY,"
                            + " project_id {BIGINT} NOT NULL,"
                            + " source_table {VC128} NOT NULL,"
                            + " target_table {VC128} NOT NULL,"
                            + " ddl_type {VC24} NOT NULL,"
                            + " ddl_sql {TEXT} NOT NULL,"
                            + " status {VC16} NOT NULL,"
                            + " error_msg {TEXT},"
                            + " client_ip {VC64},"
                            + " executed_at {TS} DEFAULT CURRENT_TIMESTAMP NOT NULL",
                    "CREATE INDEX idx_migzyz_ddl_prj ON {TBL} (project_id, executed_at)")
    ));

    public enum MigrationKind {
        CREATE_TABLE,
        ADD_COLUMN,
        MODIFY_COLUMN,
        DROP_COLUMN,
        ADD_INDEX,
        ADD_UNIQUE_INDEX,
        DROP_INDEX,
        RAW_SQL
    }

    /**
     * 管控库增量演进变更定义（严禁直接修改上方 V1 基线 CREATE TABLE，后续字段/索引增删改一律追加至此列表）。
     */
    public static class IncrementalChange {
        public final String version;
        public final String date;
        public final String description;
        public final MigrationKind kind;
        public final String tableName;
        /** ADD/MODIFY/DROP_COLUMN 时为列名；ADD/DROP_INDEX 时为索引名；RAW_SQL 时可为空 */
        public final String objectName;
        /** ADD/MODIFY_COLUMN 时为类型与约束模板（含 {VC128} 等占位符）；ADD_INDEX 时为列清单如 "(job_id, id)"；RAW_SQL 时为 SQL 模板 */
        public final String definitionTemplate;

        public IncrementalChange(String version, String date, String description,
                                 MigrationKind kind, String tableName,
                                 String objectName, String definitionTemplate) {
            this.version = version;
            this.date = date;
            this.description = description;
            this.kind = kind;
            this.tableName = tableName;
            this.objectName = objectName;
            this.definitionTemplate = definitionTemplate;
        }
    }

    /**
     * 有序增量结构演进清单（V2+）：
     * - 启动时由 ensureSchema() 自动幂等补齐（绝不删表、100% 保留存量数据）；
     * - 导出全量建表 SQL 时完整追加在 PART 2 增量变更区，老环境 DBA 只需执行增量区即可原地升级。
     */
    public static final List<IncrementalChange> INCREMENTAL_MIGRATIONS = Collections.unmodifiableList(Arrays.asList(
            new IncrementalChange(
                    "V2", "2026-12-16", "性能优化：为批次运行态表补充 (job_id, id) 索引，消除覆盖度盘点全表扫描",
                    MigrationKind.ADD_INDEX, "migzyz_exec_job_run", "idx_migzyz_jobrun_job", "(job_id, id)"),
            new IncrementalChange(
                    "V2", "2026-12-16", "性能优化：为脏数据表补充 (batch_id, error_type) 索引，加速按错误类型筛选",
                    MigrationKind.ADD_INDEX, "migzyz_dirty_record", "idx_migzyz_dirty_batch_err", "(batch_id, error_type)"),
            new IncrementalChange(
                    "V2", "2026-12-16", "性能优化：为审计日志表补充 (module, created_at) 索引，加速按模块时间排序查询",
                    MigrationKind.ADD_INDEX, "migzyz_audit_log", "idx_migzyz_audit_mod_time", "(module, created_at)"),
            new IncrementalChange(
                    "V3", "2026-12-18", "性能优化：为映射任务表补充 (project_id, deleted, created_at, id) 复合索引，消除默认分页排序 filesort",
                    MigrationKind.ADD_INDEX, "migzyz_mapping_job", "idx_migzyz_job_prj_del_ct", "(project_id, deleted, created_at, id)"),
            new IncrementalChange(
                    "V3", "2026-12-18", "性能优化：为作业运行态表补充 (batch_id, id) 索引，加速批次详情与核验按主键顺序读取",
                    MigrationKind.ADD_INDEX, "migzyz_exec_job_run", "idx_migzyz_jobrun_batch_id", "(batch_id, id)"),
            new IncrementalChange(
                    "V3", "2026-12-18", "性能优化：为脏数据表补充 (job_run_id, id) 索引，加速编辑器读取近期脏数据样本",
                    MigrationKind.ADD_INDEX, "migzyz_dirty_record", "idx_migzyz_dirty_jobrun_id", "(job_run_id, id)"),
            new IncrementalChange(
                    "V3", "2026-12-18", "性能优化：为核验报告表补充 (batch_id, id) 索引，加速核验报告有序读取",
                    MigrationKind.ADD_INDEX, "migzyz_verify_report", "idx_migzyz_verify_batch_id", "(batch_id, id)"),
            new IncrementalChange(
                    "V3", "2026-12-18", "性能优化：为项目表补充 (deleted, updated_at, id) 索引，加速项目列表、总览与回收站排序",
                    MigrationKind.ADD_INDEX, "migzyz_project", "idx_migzyz_prj_del_upd", "(deleted, updated_at, id)"),
            new IncrementalChange(
                    "V3", "2026-12-18", "性能优化：为字典项表补充 (group_id, sort_order, id) 索引，加速字典明细分组有序加载",
                    MigrationKind.ADD_INDEX, "migzyz_dict_item", "idx_migzyz_dict_item_grp_ord", "(group_id, sort_order, id)"),
            new IncrementalChange(
                    "V3", "2026-12-18", "性能优化：为执行批次表补充 (project_id, id) 索引，加速总览页按项目聚合最新批次",
                    MigrationKind.ADD_INDEX, "migzyz_exec_batch", "idx_migzyz_batch_prj_id", "(project_id, id)"),
            new IncrementalChange(
                    "V3", "2026-12-18", "性能优化：为执行批次表补充 (status, project_id) 索引，加速总览页快速检索运行中批次",
                    MigrationKind.ADD_INDEX, "migzyz_exec_batch", "idx_migzyz_batch_st_prj", "(status, project_id)"),
            new IncrementalChange(
                    "V3", "2026-12-18", "性能优化：为水位线表补充 (project_id, updated_at) 索引，加速项目水位线按更新时间排序",
                    MigrationKind.ADD_INDEX, "migzyz_job_watermark", "idx_migzyz_wm_prj_upd", "(project_id, updated_at)"),
            new IncrementalChange(
                    "V3", "2026-12-18", "性能优化：为预导入任务表补充 (project_id, created_at) 索引，加速预导入历史按创建时间倒序查询",
                    MigrationKind.ADD_INDEX, "migzyz_preimport_job", "idx_migzyz_preimp_prj_ct", "(project_id, created_at)"),
            new IncrementalChange(
                    "V4", "2026-12-20", "性能优化：为脏数据表补充 (batch_id, source_pk, created_at, id) 复合索引，加速按主键追溯脏数据",
                    MigrationKind.ADD_INDEX, "migzyz_dirty_record", "idx_migzyz_dirty_batch_pk", "(batch_id, source_pk, created_at, id)"),
            new IncrementalChange(
                    "V4", "2026-12-20", "性能优化：为脏数据表补充 (batch_id, id) 索引，加速批次脏数据默认分页读取",
                    MigrationKind.ADD_INDEX, "migzyz_dirty_record", "idx_migzyz_dirty_batch_id", "(batch_id, id)"),
            new IncrementalChange(
                    "V4", "2026-12-20", "性能优化：为脏数据表补充 (batch_id, target_table, error_type, fix_status) 复合索引，加速错误分组聚合统计",
                    MigrationKind.ADD_INDEX, "migzyz_dirty_record", "idx_migzyz_dirty_batch_agg", "(batch_id, target_table, error_type, fix_status)"),
            new IncrementalChange(
                    "V4", "2026-12-20", "性能优化：为审计日志表补充 (created_at, id) 复合索引，加速审计日志按时间稳定分页",
                    MigrationKind.ADD_INDEX, "migzyz_audit_log", "idx_migzyz_audit_time_id", "(created_at, id)"),
            new IncrementalChange(
                    "V4", "2026-12-20", "性能优化：为审计日志表补充 (status, created_at, id) 复合索引，加速按状态筛选审计日志",
                    MigrationKind.ADD_INDEX, "migzyz_audit_log", "idx_migzyz_audit_st_time", "(status, created_at, id)"),
            new IncrementalChange(
                    "V4", "2026-12-20", "性能优化：为审计日志表补充 (module, action, created_at) 复合索引，加速按模块与动作过滤检索",
                    MigrationKind.ADD_INDEX, "migzyz_audit_log", "idx_migzyz_audit_mod_act", "(module, action, created_at)"),
            new IncrementalChange(
                    "V4", "2026-12-20", "性能优化：为映射任务表补充 (deleted, project_id, enabled) 复合索引，加速全局任务统计与启用筛选",
                    MigrationKind.ADD_INDEX, "migzyz_mapping_job", "idx_migzyz_job_del_prj_en", "(deleted, project_id, enabled)"),
            new IncrementalChange(
                    "V5", "2026-12-23", "功能增强：为批次任务运行态表新增迁后清洗 SQL 执行状态列 post_sql_status",
                    MigrationKind.ADD_COLUMN, "migzyz_exec_job_run", "post_sql_status", "{VC16}"),
            new IncrementalChange(
                    "V5", "2026-12-23", "功能增强：为批次任务运行态表新增迁后清洗 SQL 执行明细报告列 post_sql_report_json",
                    MigrationKind.ADD_COLUMN, "migzyz_exec_job_run", "post_sql_report_json", "{TEXT}"),
            new IncrementalChange(
                    "V6", "2026-12-29", "全量精校：新增全量逐行精校运行主表 migzyz_full_verify_run",
                    MigrationKind.CREATE_TABLE, "migzyz_full_verify_run", "全量逐行精校运行主表",
                    "id {BIGINT} PRIMARY KEY,"
                            + " project_id {BIGINT} NOT NULL,"
                            + " batch_id {BIGINT} NOT NULL,"
                            + " batch_no {VC64},"
                            + " scope_mode {VC16} DEFAULT 'ALL' NOT NULL,"
                            + " status {VC32} DEFAULT 'RUNNING' NOT NULL,"
                            + " yield_on_migration {VC16} DEFAULT 'PAUSE' NOT NULL,"
                            + " pause_reason {VC512},"
                            + " pause_count {INT} DEFAULT 0 NOT NULL,"
                            + " paused_duration_ms {BIGINT} DEFAULT 0 NOT NULL,"
                            + " client_ip {VC64},"
                            + " table_total {INT} DEFAULT 0 NOT NULL,"
                            + " table_done {INT} DEFAULT 0 NOT NULL,"
                            + " table_passed {INT} DEFAULT 0 NOT NULL,"
                            + " table_diff {INT} DEFAULT 0 NOT NULL,"
                            + " table_failed {INT} DEFAULT 0 NOT NULL,"
                            + " total_source_rows {BIGINT} DEFAULT 0 NOT NULL,"
                            + " total_target_rows {BIGINT} DEFAULT 0 NOT NULL,"
                            + " checked_rows {BIGINT} DEFAULT 0 NOT NULL,"
                            + " diff_rows {BIGINT} DEFAULT 0 NOT NULL,"
                            + " config_json {TEXT},"
                            + " error_msg {TEXT},"
                            + " start_time {TS},"
                            + " end_time {TS},"
                            + " created_at {TS} DEFAULT CURRENT_TIMESTAMP NOT NULL"),
            new IncrementalChange(
                    "V6", "2026-12-29", "全量精校：新增全量逐行精校表级状态表 migzyz_full_verify_table",
                    MigrationKind.CREATE_TABLE, "migzyz_full_verify_table", "全量逐行精校表级状态表",
                    "id {BIGINT} PRIMARY KEY,"
                            + " run_id {BIGINT} NOT NULL,"
                            + " batch_id {BIGINT} NOT NULL,"
                            + " job_run_id {BIGINT},"
                            + " job_code {VC64},"
                            + " target_table {VC128} NOT NULL,"
                            + " strategy {VC32} NOT NULL,"
                            + " status {VC32} DEFAULT 'PENDING' NOT NULL,"
                            + " shard_total {INT} DEFAULT 0 NOT NULL,"
                            + " shard_done {INT} DEFAULT 0 NOT NULL,"
                            + " source_rows {BIGINT} DEFAULT 0 NOT NULL,"
                            + " target_rows {BIGINT} DEFAULT 0 NOT NULL,"
                            + " checked_rows {BIGINT} DEFAULT 0 NOT NULL,"
                            + " missing_rows {BIGINT} DEFAULT 0 NOT NULL,"
                            + " extra_rows {BIGINT} DEFAULT 0 NOT NULL,"
                            + " mismatch_rows {BIGINT} DEFAULT 0 NOT NULL,"
                            + " stored_diff_count {INT} DEFAULT 0 NOT NULL,"
                            + " skipped_cols_json {TEXT},"
                            + " elapsed_ms {BIGINT} DEFAULT 0 NOT NULL,"
                            + " error_msg {TEXT},"
                            + " start_time {TS},"
                            + " end_time {TS}"),
            new IncrementalChange(
                    "V6", "2026-12-29", "全量精校：新增全量逐行精校差异明细表 migzyz_full_verify_diff",
                    MigrationKind.CREATE_TABLE, "migzyz_full_verify_diff", "全量逐行精校差异明细表",
                    "id {BIGINT} PRIMARY KEY,"
                            + " run_id {BIGINT} NOT NULL,"
                            + " table_run_id {BIGINT} NOT NULL,"
                            + " batch_id {BIGINT} NOT NULL,"
                            + " target_table {VC128} NOT NULL,"
                            + " pk_value {VC256},"
                            + " diff_type {VC32} NOT NULL,"
                            + " diff_cols_count {INT} DEFAULT 0 NOT NULL,"
                            + " diff_fields_json {TEXT},"
                            + " fix_status {VC16} DEFAULT 'UNFIXED' NOT NULL,"
                            + " created_at {TS} DEFAULT CURRENT_TIMESTAMP NOT NULL"),
            new IncrementalChange(
                    "V6", "2026-12-29", "全量精校：为精校运行主表补充 (batch_id, id) 索引",
                    MigrationKind.ADD_INDEX, "migzyz_full_verify_run", "idx_migzyz_fv_run_batch", "(batch_id, id)"),
            new IncrementalChange(
                    "V6", "2026-12-29", "全量精校：为精校表级状态表补充 (run_id, id) 索引",
                    MigrationKind.ADD_INDEX, "migzyz_full_verify_table", "idx_migzyz_fv_tbl_run", "(run_id, id)"),
            new IncrementalChange(
                    "V6", "2026-12-29", "全量精校：为精校差异明细表补充 (run_id, table_run_id, id) 索引",
                    MigrationKind.ADD_INDEX, "migzyz_full_verify_diff", "idx_migzyz_fv_diff_run_tbl", "(run_id, table_run_id, id)"),
            new IncrementalChange(
                    "V6", "2026-12-29", "全量精校：为精校差异明细表补充 (table_run_id, diff_type, id) 索引",
                    MigrationKind.ADD_INDEX, "migzyz_full_verify_diff", "idx_migzyz_fv_diff_tbl_type", "(table_run_id, diff_type, id)"),
            new IncrementalChange(
                    "V7", "2026-12-31", "业务模块三层架构：新增业务模块分组表 migzyz_business_module",
                    MigrationKind.CREATE_TABLE, "migzyz_business_module", "业务模块分组表",
                    "id {BIGINT} PRIMARY KEY,"
                            + " module_code {VC64} NOT NULL,"
                            + " name {VC128} NOT NULL,"
                            + " owner {VC128},"
                            + " color_tone {VC24} DEFAULT 'indigo' NOT NULL,"
                            + " sort_order {INT} DEFAULT 0 NOT NULL,"
                            + " default_source_ds_id {BIGINT},"
                            + " default_source_schema {VC128},"
                            + " default_target_ds_id {BIGINT},"
                            + " default_target_schema {VC128},"
                            + " remark {VC512},"
                            + " created_by {VC64} DEFAULT 'admin',"
                            + " created_at {TS} DEFAULT CURRENT_TIMESTAMP NOT NULL,"
                            + " updated_at {TS} DEFAULT CURRENT_TIMESTAMP NOT NULL,"
                            + " deleted {SMALLINT} DEFAULT 0 NOT NULL"),
            new IncrementalChange(
                    "V7", "2026-12-31", "业务模块三层架构：为业务模块表补充 (module_code, deleted) 唯一索引",
                    MigrationKind.ADD_UNIQUE_INDEX, "migzyz_business_module", "uk_migzyz_module_code", "(module_code, deleted)"),
            new IncrementalChange(
                    "V7", "2026-12-31", "业务模块三层架构：为业务模块表补充 (deleted, sort_order, id) 排序索引",
                    MigrationKind.ADD_INDEX, "migzyz_business_module", "idx_migzyz_module_del_sort", "(deleted, sort_order, id)"),
            new IncrementalChange(
                    "V7", "2026-12-31", "业务模块三层架构：为迁移项目表新增所属业务模块列 module_id",
                    MigrationKind.ADD_COLUMN, "migzyz_project", "module_id", "{BIGINT}"),
            new IncrementalChange(
                    "V7", "2026-12-31", "业务模块三层架构：为迁移项目表新增模块内批次序号列 sort_order",
                    MigrationKind.ADD_COLUMN, "migzyz_project", "sort_order", "{INT} DEFAULT 0"),
            new IncrementalChange(
                    "V7", "2026-12-31", "业务模块三层架构：为迁移项目表补充 (deleted, module_id, sort_order, id) 复合索引",
                    MigrationKind.ADD_INDEX, "migzyz_project", "idx_migzyz_prj_mod_sort", "(deleted, module_id, sort_order, id)"),
            new IncrementalChange(
                    "V8", "2027-01-01", "流水线 X 光剖析：为批次任务运行态表新增 5 段耗时剖析结果列 profile_json",
                    MigrationKind.ADD_COLUMN, "migzyz_exec_job_run", "profile_json", "{TEXT}"),
            new IncrementalChange(
                    "V8", "2027-01-01", "流水线 X 光剖析：为分片断点续传表新增单分片 5 段耗时剖析结果列 profile_json",
                    MigrationKind.ADD_COLUMN, "migzyz_exec_shard", "profile_json", "{TEXT}"),
            new IncrementalChange(
                    "V9", "2027-01-02", "性能优化：为映射任务表新增轻量物化摘要列 summary_json，避免列表查询读取大 CLOB dsl_json",
                    MigrationKind.ADD_COLUMN, "migzyz_mapping_job", "summary_json", "{TEXT}"),
            new IncrementalChange(
                    "V9", "2027-01-02", "性能优化：为迁移项目表补充状态分组筛选排序复合索引",
                    MigrationKind.ADD_INDEX, "migzyz_project", "idx_migzyz_prj_del_st_upd", "(deleted, status, updated_at, id)")
    ));

    private static final List<TableDef> ALL_MANAGED_TABLES = buildAllManagedTables();
    private static final List<String> ALL_MANAGED_TABLE_NAMES = buildAllManagedTableNames(ALL_MANAGED_TABLES);

    private static List<TableDef> buildAllManagedTables() {
        List<TableDef> all = new ArrayList<TableDef>(TABLES.size() + 4);
        Set<String> seen = new LinkedHashSet<String>();
        for (TableDef td : TABLES) {
            if (td != null && td.tableName != null) {
                String key = td.tableName.trim().toLowerCase();
                if (seen.add(key)) {
                    all.add(td);
                }
            }
        }
        for (IncrementalChange ch : INCREMENTAL_MIGRATIONS) {
            if (ch != null && ch.kind == MigrationKind.CREATE_TABLE && ch.tableName != null) {
                String normalized = ch.tableName.trim().toLowerCase();
                if (!normalized.isEmpty() && seen.add(normalized)) {
                    String label = (ch.objectName != null && !ch.objectName.trim().isEmpty())
                            ? ch.objectName.trim() : normalized;
                    all.add(new TableDef(null, normalized, label, ch.definitionTemplate));
                }
            }
        }
        return Collections.unmodifiableList(all);
    }

    private static List<String> buildAllManagedTableNames(List<TableDef> managedTables) {
        List<String> names = new ArrayList<String>(managedTables.size());
        for (TableDef td : managedTables) {
            names.add(td.tableName);
        }
        return Collections.unmodifiableList(names);
    }

    /**
     * 返回系统全部受管管控表定义（V1 冻结基线表 + INCREMENTAL_MIGRATIONS 中所有 CREATE_TABLE 增量新表）。
     */
    public static List<TableDef> allManagedTables() {
        return ALL_MANAGED_TABLES;
    }

    /**
     * 返回系统全部受管管控表名清单（小写，含 V1 基线表及 V2+ 增量建表）。
     */
    public static List<String> allManagedTableNames() {
        return ALL_MANAGED_TABLE_NAMES;
    }

    private MetaStoreSchemaInitializer() {
    }

    /**
     * 在目标连接上幂等初始化全部 15 张 V1 基线 MIGZYZ_* 管控库表与索引，并按顺序幂等应用 V2+ 增量 ALTER/INDEX 演进。
     */
    public static int ensureSchema(Connection conn, String dbType, String schema) throws SQLException {
        String dt = normalizeDbType(dbType, conn);
        String cleanSchema = sanitizeSchema(schema);
        applySchemaContext(conn, dt, cleanSchema);
        int createdCount = 0;

        for (TableDef td : TABLES) {
            String qualified = qualifyTable(dt, cleanSchema, td.tableName);
            if (!tableExists(conn, dt, cleanSchema, td.tableName)) {
                String body = renderColumnTypes(td.createBodyTemplate, dt);
                String createSql = "CREATE TABLE " + qualified + " (" + body + ")";
                try (Statement st = conn.createStatement()) {
                    st.execute(createSql);
                    createdCount++;
                    log.info("Created control-plane table [{}] on {}", qualified, dt);
                } catch (SQLException createEx) {
                    throw new SQLException("自动建表 [" + qualified + "] 失败（若内网账号无建表权限，请在「系统存储库配置」页导出全量建表 SQL 交由 DBA 预先执行）：" + createEx.getMessage(), createEx);
                }
            }
            // Idempotently ensure all baseline indexes exist even on already-created tables (ignores already-exists errors)
            for (String idxTpl : td.indexTemplates) {
                String idxSql = idxTpl.replace("{TBL}", qualified);
                if ("DM8".equals(dt) && cleanSchema != null) {
                    idxSql = idxSql.replaceFirst("(?i)(CREATE\\s+(?:UNIQUE\\s+)?INDEX\\s+)([A-Za-z0-9_]+)",
                            "$1" + cleanSchema.toUpperCase() + ".$2");
                }
                try (Statement st = conn.createStatement()) {
                    st.execute(idxSql);
                } catch (SQLException idxEx) {
                    log.debug("Index creation note on {}: {}", td.tableName, idxEx.getMessage());
                }
            }
        }

        // Apply ordered V2+ incremental migrations idempotently (preserves all existing data)
        createdCount += applyIncrementalMigrations(conn, dt, cleanSchema);
        return createdCount;
    }

    private static int applyIncrementalMigrations(Connection conn, String dt, String schema) {
        String cleanSchema = sanitizeSchema(schema);
        int incrementalCreatedTables = 0;
        for (IncrementalChange ch : INCREMENTAL_MIGRATIONS) {
            try {
                if (ch.kind == MigrationKind.CREATE_TABLE) {
                    if (tableExists(conn, dt, cleanSchema, ch.tableName)) {
                        continue;
                    }
                } else if (ch.kind == MigrationKind.ADD_COLUMN) {
                    if (columnExists(conn, dt, cleanSchema, ch.tableName, ch.objectName)) {
                        continue;
                    }
                } else if (ch.kind == MigrationKind.DROP_COLUMN) {
                    if (!columnExists(conn, dt, cleanSchema, ch.tableName, ch.objectName)) {
                        continue;
                    }
                }
                String sql = renderIncrementalSql(ch, dt, cleanSchema, false);
                if (sql == null || sql.trim().isEmpty()) {
                    continue;
                }
                try (Statement st = conn.createStatement()) {
                    st.execute(sql);
                    if (ch.kind == MigrationKind.CREATE_TABLE) {
                        incrementalCreatedTables++;
                    }
                    log.info("Applied incremental control-plane migration [{}] {} on {}", ch.version, ch.description, dt);
                } catch (SQLException ex) {
                    if (ch.kind == MigrationKind.CREATE_TABLE) {
                        log.warn("增量自动建表 [{}] {} ({}) 失败（若内网账号无建表权限，请在「系统存储库配置」页导出全量建表 SQL PART 2 交由 DBA 执行）: {}",
                                ch.version, ch.tableName, dt, ex.getMessage());
                    } else {
                        // Already-applied index/column/modify notes are ignored idempotently; DBA scripts cover restricted accounts
                        log.debug("Incremental migration [{}] note on {}: {}", ch.version, ch.tableName, ex.getMessage());
                    }
                }
            } catch (Exception ex) {
                if (ch.kind == MigrationKind.CREATE_TABLE) {
                    log.warn("增量建表检查 [{}] {} ({}) 异常: {}", ch.version, ch.tableName, dt, ex.getMessage());
                } else {
                    log.debug("Incremental migration [{}] check skipped on {}: {}", ch.version, ch.tableName, ex.getMessage());
                }
            }
        }
        return incrementalCreatedTables;
    }

    /**
     * 安全探测管控表指定列是否存在（复用内部 columnExists 探测逻辑，供服务层运行时兼容性降级使用）。
     */
    public static boolean hasColumn(Connection conn, String dbType, String schema, String tableName, String colName) {
        if (conn == null || tableName == null || tableName.trim().isEmpty()
                || colName == null || colName.trim().isEmpty()) {
            return false;
        }
        String dt = normalizeDbType(dbType, conn);
        String cleanSchema = sanitizeSchema(schema);
        return columnExists(conn, dt, cleanSchema, tableName.trim(), colName.trim());
    }

    private static boolean columnExists(Connection conn, String dbType, String schema, String tableName, String colName) {
        if (colName == null || colName.trim().isEmpty()) {
            return false;
        }
        String ref = qualifyTable(dbType, schema, tableName);
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT " + colName.trim() + " FROM " + ref + " WHERE 1=0")) {
            return true;
        } catch (SQLException ignored) {
            return false;
        }
    }

    private static String renderIncrementalSql(IncrementalChange ch, String dt, String cleanSchema, boolean forExportScript) {
        String safeSchema = sanitizeSchema(cleanSchema);
        boolean isDm = "DM8".equals(dt);
        boolean isOg = "OPENGAUSS".equals(dt);
        boolean isPg = "POSTGRESQL".equals(dt);
        boolean isMysql = "MYSQL".equals(dt);
        boolean isOracle = "ORACLE".equals(dt);
        boolean isH2 = "H2".equals(dt);

        String tblDisplay = (isDm || isOracle) ? ch.tableName.toUpperCase() : ch.tableName.toLowerCase();
        String qualifiedTbl = forExportScript
                ? formatDdlTableRef(dt, safeSchema, tblDisplay)
                : qualifyTable(dt, safeSchema, ch.tableName);
        String col = ch.objectName != null ? ch.objectName.trim() : "";
        String def = ch.definitionTemplate != null ? renderColumnTypes(ch.definitionTemplate, dt) : "";

        switch (ch.kind) {
            case CREATE_TABLE: {
                if (forExportScript) {
                    String formattedBody = renderFormattedColumns(ch.definitionTemplate, dt);
                    StringBuilder createSb = new StringBuilder();
                    if (isOg || isPg || isMysql || isH2) {
                        createSb.append("CREATE TABLE IF NOT EXISTS ").append(qualifiedTbl).append(" (\n");
                    } else {
                        createSb.append("CREATE TABLE ").append(qualifiedTbl).append(" (\n");
                    }
                    createSb.append(formattedBody).append("\n)");
                    if (isMysql) {
                        String label = (ch.objectName != null && !ch.objectName.trim().isEmpty())
                                ? ch.objectName.trim() : ch.tableName;
                        createSb.append(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='DB Migrator - ")
                                .append(label).append("'");
                    }
                    return createSb.toString();
                }
                return "CREATE TABLE " + qualifiedTbl + " (" + def + ")";
            }
            case ADD_COLUMN:
                if (isPg || isH2) {
                    return "ALTER TABLE " + qualifiedTbl + " ADD COLUMN IF NOT EXISTS " + col + " " + def;
                }
                if (isOg || isMysql) {
                    return "ALTER TABLE " + qualifiedTbl + " ADD COLUMN " + col + " " + def;
                }
                return "ALTER TABLE " + qualifiedTbl + " ADD " + col + " " + def;
            case MODIFY_COLUMN:
                if (isDm || isOracle) {
                    return "ALTER TABLE " + qualifiedTbl + " MODIFY (" + col + " " + def + ")";
                }
                if (isMysql) {
                    return "ALTER TABLE " + qualifiedTbl + " MODIFY COLUMN " + col + " " + def;
                }
                if (isOg || isPg) {
                    return "ALTER TABLE " + qualifiedTbl + " ALTER COLUMN " + col + " TYPE " + def;
                }
                return "ALTER TABLE " + qualifiedTbl + " ALTER COLUMN " + col + " " + def;
            case DROP_COLUMN:
                if (isOg || isPg || isH2) {
                    return "ALTER TABLE " + qualifiedTbl + " DROP COLUMN IF EXISTS " + col;
                }
                return "ALTER TABLE " + qualifiedTbl + " DROP COLUMN " + col;
            case ADD_INDEX:
            case ADD_UNIQUE_INDEX: {
                boolean unique = (ch.kind == MigrationKind.ADD_UNIQUE_INDEX);
                String idxBase = ch.objectName != null ? ch.objectName.trim() : "idx_migzyz";
                String idxRef;
                if (isDm || isOracle) {
                    if (forExportScript) {
                        idxRef = safeSchema != null
                                ? ("\"" + safeSchema.toUpperCase() + "\".\"" + idxBase.toUpperCase() + "\"")
                                : ("\"" + idxBase.toUpperCase() + "\"");
                    } else {
                        idxRef = safeSchema != null
                                ? (safeSchema.toUpperCase() + "." + idxBase.toUpperCase())
                                : idxBase.toUpperCase();
                    }
                    return (unique ? "CREATE UNIQUE INDEX " : "CREATE INDEX ") + idxRef + " ON " + qualifiedTbl + " " + def;
                }
                if (isOg || isPg) {
                    return (unique ? "CREATE UNIQUE INDEX IF NOT EXISTS " : "CREATE INDEX IF NOT EXISTS ")
                            + idxBase.toLowerCase() + " ON " + qualifiedTbl + " " + def;
                }
                return (unique ? "CREATE UNIQUE INDEX " : "CREATE INDEX ")
                        + idxBase.toLowerCase() + " ON " + qualifiedTbl + " " + def;
            }
            case DROP_INDEX: {
                String idxBase = ch.objectName != null ? ch.objectName.trim() : "";
                if (isMysql) {
                    return "DROP INDEX " + idxBase.toLowerCase() + " ON " + qualifiedTbl;
                }
                if (isOg || isPg || isH2) {
                    String idxRef = (safeSchema != null && forExportScript)
                            ? ("\"" + safeSchema + "\".\"" + idxBase.toLowerCase() + "\"")
                            : idxBase.toLowerCase();
                    return "DROP INDEX IF EXISTS " + idxRef;
                }
                String idxRef = safeSchema != null
                        ? (forExportScript
                                ? ("\"" + safeSchema.toUpperCase() + "\".\"" + idxBase.toUpperCase() + "\"")
                                : (safeSchema.toUpperCase() + "." + idxBase.toUpperCase()))
                        : (forExportScript ? ("\"" + idxBase.toUpperCase() + "\"") : idxBase.toUpperCase());
                return "DROP INDEX " + idxRef;
            }
            case RAW_SQL:
            default:
                return def.replace("{TBL}", qualifiedTbl);
        }
    }

    /**
     * H2 升级兜底：如果内嵌 H2 中存在旧版 mig_* 表，且对应新版 migzyz_* 表为空，则自动无损拷贝。
     */
    public static void autoMigrateLegacyH2PrefixIfNeeded(Connection conn) {
        try {
            String url = conn.getMetaData().getURL();
            if (url == null || !url.toLowerCase().startsWith("jdbc:h2:")) {
                return;
            }
            int totalCopied = 0;
            for (TableDef td : TABLES) {
                if (tableExists(conn, "H2", null, td.legacyName) && tableExists(conn, "H2", null, td.tableName)) {
                    long newCount = countRows(conn, td.tableName);
                    if (newCount == 0L) {
                        long oldCount = countRows(conn, td.legacyName);
                        if (oldCount > 0L) {
                            long copied = copyTableData(conn, td.legacyName, conn, td.tableName, "H2", false);
                            totalCopied += copied;
                            log.info("Auto-upgraded H2 legacy table {} -> {} ({} rows)", td.legacyName, td.tableName, copied);
                        }
                    }
                }
            }
            if (totalCopied > 0) {
                log.info("Completed automatic H2 legacy mig_* -> migzyz_* prefix upgrade: {} total rows", totalCopied);
            }
        } catch (Exception e) {
            log.warn("H2 legacy prefix check warning: {}", e.getMessage());
        }
    }

    /**
     * 将源控制面库的单张表数据全量复制到目标控制面库（支持异构库如 H2 -> DM8 / DM8 -> openGauss）。
     */
    public static long copyTableData(Connection srcConn, String srcTableRef,
                                     Connection tgtConn, String tgtTableRef,
                                     String tgtDbType, boolean clearTargetFirst) throws SQLException {
        boolean prevTgtAutoCommit = tgtConn.getAutoCommit();
        boolean prevSrcAutoCommit = true;
        boolean sameConn = (srcConn == tgtConn);
        if (!sameConn) {
            try {
                prevSrcAutoCommit = srcConn.getAutoCommit();
                srcConn.setAutoCommit(false); // Enable cursor streaming on PostgreSQL / openGauss (prevents full-table OOM)
            } catch (SQLException ignored) {
            }
        }
        tgtConn.setAutoCommit(false);
        try {
            if (clearTargetFirst) {
                try (Statement st = tgtConn.createStatement()) {
                    try {
                        st.execute("TRUNCATE TABLE " + tgtTableRef);
                    } catch (SQLException truncEx) {
                        // Fallback if TRUNCATE is disallowed by privileges or transaction state
                        try {
                            tgtConn.rollback();
                        } catch (SQLException ignored) {
                        }
                        st.execute("DELETE FROM " + tgtTableRef);
                    }
                }
                tgtConn.commit();
            }

            long copied = 0L;
            try (Statement srcSt = srcConn.createStatement()) {
                try {
                    srcSt.setFetchSize(500);
                } catch (SQLException ignored) {
                }
                try (ResultSet rs = srcSt.executeQuery("SELECT * FROM " + srcTableRef)) {
                    ResultSetMetaData rsmd = rs.getMetaData();
                    int colCount = rsmd.getColumnCount();
                    StringBuilder colsSql = new StringBuilder();
                    StringBuilder phSql = new StringBuilder();
                    for (int i = 1; i <= colCount; i++) {
                        String col = rsmd.getColumnLabel(i);
                        if (col == null || col.trim().isEmpty()) {
                            col = rsmd.getColumnName(i);
                        }
                        if (i > 1) {
                            colsSql.append(", ");
                            phSql.append(", ");
                        }
                        colsSql.append(col.toLowerCase());
                        phSql.append("?");
                    }
                    String insertSql = "INSERT INTO " + tgtTableRef + " (" + colsSql + ") VALUES (" + phSql + ")";

                    try (PreparedStatement ps = tgtConn.prepareStatement(insertSql)) {
                        int batch = 0;
                        int uncommitted = 0;
                        while (rs.next()) {
                            for (int i = 1; i <= colCount; i++) {
                                int jdbcType = rsmd.getColumnType(i);
                                Object val = readColumnSafely(rs, i, jdbcType);
                                if (val == null) {
                                    int bindType = mapNullJdbcType(jdbcType, tgtDbType);
                                    ps.setNull(i, bindType);
                                } else if (val instanceof Timestamp) {
                                    ps.setTimestamp(i, (Timestamp) val);
                                } else if (val instanceof String) {
                                    ps.setString(i, (String) val);
                                } else {
                                    ps.setObject(i, val);
                                }
                            }
                            ps.addBatch();
                            batch++;
                            uncommitted++;
                            copied++;
                            if (batch >= 500) {
                                ps.executeBatch();
                                batch = 0;
                                if (uncommitted >= 2000) {
                                    tgtConn.commit();
                                    uncommitted = 0;
                                }
                            }
                        }
                        if (batch > 0) {
                            ps.executeBatch();
                        }
                    }
                }
            }
            tgtConn.commit();
            return copied;
        } catch (SQLException ex) {
            try {
                tgtConn.rollback();
            } catch (SQLException ignored) {
            }
            throw ex;
        } finally {
            try {
                tgtConn.setAutoCommit(prevTgtAutoCommit);
            } catch (SQLException ignored) {
            }
            if (!sameConn) {
                try {
                    srcConn.setAutoCommit(prevSrcAutoCommit);
                } catch (SQLException ignored) {
                }
            }
        }
    }

    public static Map<String, Long> inspectTableCounts(Connection conn, String dbType, String schema) {
        Map<String, Long> counts = new LinkedHashMap<String, Long>();
        String dt = normalizeDbType(dbType, conn);
        String cleanSchema = sanitizeSchema(schema);
        List<TableDef> managedTables = allManagedTables();
        // Fast path: 1 single UNION ALL query for all managed tables (V1 baseline + V2+ incremental CREATE_TABLE)
        StringBuilder unionSql = new StringBuilder();
        for (int i = 0; i < managedTables.size(); i++) {
            TableDef td = managedTables.get(i);
            String ref = qualifyTable(dt, cleanSchema, td.tableName);
            if (i > 0) {
                unionSql.append(" UNION ALL ");
            }
            unionSql.append("SELECT '").append(td.tableName).append("' AS tbl, COUNT(*) AS cnt FROM ").append(ref);
        }
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(unionSql.toString())) {
            while (rs.next()) {
                counts.put(rs.getString(1).toLowerCase(), rs.getLong(2));
            }
            if (counts.size() == managedTables.size()) {
                return counts;
            }
        } catch (SQLException ignored) {
            counts.clear();
        }
        // Fallback when one or more tables do not exist yet
        for (TableDef td : managedTables) {
            String ref = qualifyTable(dt, cleanSchema, td.tableName);
            try {
                counts.put(td.tableName, countRows(conn, ref));
            } catch (Exception e) {
                counts.put(td.tableName, -1L);
            }
        }
        return counts;
    }

    public static long countRows(Connection conn, String tableRef) throws SQLException {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + tableRef)) {
            return rs.next() ? rs.getLong(1) : 0L;
        }
    }

    public static String qualifyTable(String dbType, String schema, String tableName) {
        String s = sanitizeSchema(schema);
        if (s == null) {
            return tableName;
        }
        if ("DM8".equals(dbType) || "ORACLE".equals(dbType)) {
            return s.toUpperCase() + "." + tableName.toUpperCase();
        }
        return s + "." + tableName;
    }

    public static void applySchemaContext(Connection conn, String dbType, String schema) {
        String s = sanitizeSchema(schema);
        if (s == null) {
            return;
        }
        try (Statement st = conn.createStatement()) {
            if ("DM8".equals(dbType)) {
                st.execute("SET SCHEMA \"" + s.toUpperCase() + "\"");
            } else if ("OPENGAUSS".equals(dbType) || "POSTGRESQL".equals(dbType)) {
                st.execute("SET search_path TO \"" + s + "\", public");
            } else if ("ORACLE".equals(dbType)) {
                st.execute("ALTER SESSION SET CURRENT_SCHEMA = \"" + s.toUpperCase() + "\"");
            }
        } catch (SQLException e) {
            log.debug("Set schema context skipped for {} ({}): {}", dbType, s, e.getMessage());
        }
    }

    public static boolean tableExists(Connection conn, String dbType, String schema, String tableName) {
        // 1. Fast direct probe via SELECT 1 ... WHERE 1=0 (reliable across schemas and case conventions)
        String s = sanitizeSchema(schema);
        String ref = qualifyTable(dbType, s, tableName);
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT 1 FROM " + ref + " WHERE 1=0")) {
            return true;
        } catch (SQLException ignored) {
            // fallback to metadata check
        }
        try {
            DatabaseMetaData md = conn.getMetaData();
            String t1 = ("DM8".equals(dbType) || "ORACLE".equals(dbType)) ? tableName.toUpperCase() : tableName.toLowerCase();
            String s1 = (s != null && ("DM8".equals(dbType) || "ORACLE".equals(dbType))) ? s.toUpperCase() : s;
            try (ResultSet rs = md.getTables(null, s1, t1, new String[]{"TABLE"})) {
                if (rs.next()) return true;
            }
        } catch (SQLException ignored) {
        }
        return false;
    }

    public static String normalizeDbType(String dbType, Connection conn) {
        if (dbType != null && !dbType.trim().isEmpty()) {
            String u = dbType.trim().toUpperCase();
            if ("DM".equals(u) || "DAMENG".equals(u)) return "DM8";
            if ("GAUSSDB".equals(u)) return "OPENGAUSS";
            return u;
        }
        try {
            String url = conn.getMetaData().getURL();
            if (url != null) {
                String l = url.toLowerCase();
                if (l.startsWith("jdbc:dm:")) return "DM8";
                if (l.startsWith("jdbc:opengauss:")) return "OPENGAUSS";
                if (l.startsWith("jdbc:postgresql:")) return "POSTGRESQL";
                if (l.startsWith("jdbc:oracle:")) return "ORACLE";
                if (l.startsWith("jdbc:mysql:")) return "MYSQL";
                if (l.startsWith("jdbc:h2:")) return "H2";
            }
        } catch (Exception ignored) {
        }
        return "H2";
    }

    private static Object readColumnSafely(ResultSet rs, int idx, int jdbcType) throws SQLException {
        if (jdbcType == Types.CLOB || jdbcType == Types.NCLOB || jdbcType == Types.LONGVARCHAR) {
            Clob clob = rs.getClob(idx);
            if (clob == null) return null;
            long len = clob.length();
            return len == 0 ? "" : clob.getSubString(1, (int) Math.min(len, Integer.MAX_VALUE));
        }
        if (jdbcType == Types.TIMESTAMP || jdbcType == Types.TIMESTAMP_WITH_TIMEZONE) {
            return rs.getTimestamp(idx);
        }
        Object obj = rs.getObject(idx);
        if (obj instanceof Clob) {
            Clob c = (Clob) obj;
            long len = c.length();
            return len == 0 ? "" : c.getSubString(1, (int) Math.min(len, Integer.MAX_VALUE));
        }
        return obj;
    }

    private static int mapNullJdbcType(int srcType, String tgtDbType) {
        if (srcType == Types.CLOB || srcType == Types.LONGVARCHAR || srcType == Types.NCLOB) {
            return ("DM8".equals(tgtDbType) || "ORACLE".equals(tgtDbType)) ? Types.CLOB : Types.VARCHAR;
        }
        if (srcType == Types.OTHER || srcType == 0) {
            return Types.VARCHAR;
        }
        return srcType;
    }

    /**
     * 生成可交付内网 DBA 离线执行的完整 15 张 MIGZYZ_* 管控库建表脚本（支持 DM8 / OPENGAUSS / POSTGRESQL / MYSQL / ORACLE / H2）。
     */
    public static String generateFullDdlScript(String dbType, String schema) {
        String dt = normalizeDbType(dbType, null);
        String cleanSchema = sanitizeSchema(schema);
        boolean isDm = "DM8".equals(dt);
        boolean isOg = "OPENGAUSS".equals(dt);
        boolean isPg = "POSTGRESQL".equals(dt);
        boolean isMysql = "MYSQL".equals(dt);
        boolean isOracle = "ORACLE".equals(dt);

        String dbLabel = isDm ? "达梦数据库 DM8"
                : isOg ? "openGauss / GaussDB (A兼容模式)"
                : isPg ? "PostgreSQL"
                : isMysql ? "MySQL 8.0"
                : isOracle ? "Oracle 11g/19c"
                : "H2";

        StringBuilder sb = new StringBuilder();
        sb.append("-- ============================================================================\n");
        sb.append("-- DB Migrator 异构数据库可视化迁移平台 - 系统管控库全量 + 增量演进脚本\n");
        sb.append("-- 目标数据库方言: ").append(dbLabel).append(" (").append(dt).append(")\n");
        sb.append("-- 目标 Schema   : ").append(cleanSchema != null ? cleanSchema : "<当前登录默认 Schema>").append("\n");
        sb.append("-- 系统表前缀    : ").append(TABLE_PREFIX).append(" (V1 基线共 ").append(TABLES.size())
                .append(" 张表，含 ").append(INCREMENTAL_MIGRATIONS.size()).append(" 条 V2+ 增量演进语句)\n");
        sb.append("-- 使用说明      :\n");
        sb.append("--   [全新空库部署] 请顺序执行整份脚本（PART 1 基线建表 + PART 2 增量变更）；\n");
        sb.append("--   [已有老库升级] 请跳过 PART 1，仅复制文末 PART 2 中尚未执行的增量 ALTER/INDEX 语句执行，100% 保留原有数据！\n");
        sb.append("-- ============================================================================\n\n");

        if (cleanSchema != null) {
            if (isDm) {
                sb.append("-- 如需指定默认模式，可取消下一行注释:\n");
                sb.append("-- SET SCHEMA \"").append(cleanSchema.toUpperCase()).append("\";\n\n");
            } else if (isOg || isPg) {
                sb.append("-- 若目标 Schema 尚未创建，可先执行:\n");
                sb.append("CREATE SCHEMA IF NOT EXISTS \"").append(cleanSchema).append("\";\n");
                sb.append("SET search_path TO \"").append(cleanSchema).append("\", public;\n\n");
            }
        }

        sb.append("-- ----------------------------------------------------------------------------\n");
        sb.append("-- PART 1: V1 基线全量建表脚本（冻结基线，仅全新空库首次初始化执行）\n");
        sb.append("-- ----------------------------------------------------------------------------\n\n");

        int seq = 1;
        for (TableDef td : TABLES) {
            String tblDisplay = (isDm || isOracle) ? td.tableName.toUpperCase() : td.tableName.toLowerCase();
            String qualified = formatDdlTableRef(dt, cleanSchema, tblDisplay);
            String formattedBody = renderFormattedColumns(td.createBodyTemplate, dt);

            sb.append("-- ").append(seq++).append(". ").append(td.label).append(" (").append(td.tableName.toUpperCase()).append(")\n");
            if (isOg || isPg || isMysql || "H2".equals(dt)) {
                sb.append("CREATE TABLE IF NOT EXISTS ").append(qualified).append(" (\n");
            } else {
                sb.append("CREATE TABLE ").append(qualified).append(" (\n");
            }
            sb.append(formattedBody).append("\n)");
            if (isMysql) {
                sb.append(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='DB Migrator - ").append(td.label).append("'");
            }
            sb.append(";\n");

            if (isDm || isOg || isPg || isOracle) {
                sb.append("COMMENT ON TABLE ").append(qualified)
                        .append(" IS 'DB Migrator 管控库 - ").append(td.label).append("';\n");
            }

            for (String idxTpl : td.indexTemplates) {
                String idxSql = idxTpl.replace("{TBL}", qualified);
                if (isDm || isOracle) {
                    idxSql = idxSql.replaceFirst("(?i)(CREATE\\s+(?:UNIQUE\\s+)?INDEX\\s+)([A-Za-z0-9_]+)",
                            cleanSchema != null
                                    ? ("$1\"" + cleanSchema.toUpperCase() + "\".\"" + extractIdxName(idxTpl).toUpperCase() + "\"")
                                    : ("$1\"" + extractIdxName(idxTpl).toUpperCase() + "\""));
                } else if (isOg || isPg) {
                    idxSql = idxSql.replaceFirst("(?i)^CREATE\\s+UNIQUE\\s+INDEX\\s+", "CREATE UNIQUE INDEX IF NOT EXISTS ")
                            .replaceFirst("(?i)^CREATE\\s+INDEX\\s+", "CREATE INDEX IF NOT EXISTS ");
                }
                sb.append(idxSql).append(";\n");
            }
            sb.append("\n");
        }

        if (!INCREMENTAL_MIGRATIONS.isEmpty()) {
            sb.append("-- ----------------------------------------------------------------------------\n");
            sb.append("-- PART 2: V2+ 增量结构演进脚本（已有老库升级只需执行本段，严禁删表，100% 保留原有数据）\n");
            sb.append("-- ----------------------------------------------------------------------------\n\n");
            String lastVer = null;
            for (IncrementalChange ch : INCREMENTAL_MIGRATIONS) {
                if (!ch.version.equals(lastVer)) {
                    if (lastVer != null) {
                        sb.append("\n");
                    }
                    sb.append("-- >>> 增量版本 ").append(ch.version).append(" (").append(ch.date).append(") <<<\n");
                    lastVer = ch.version;
                }
                sb.append("-- [").append(ch.version).append("] ").append(ch.description).append("\n");
                sb.append(renderIncrementalSql(ch, dt, cleanSchema, true)).append(";\n");
                if (ch.kind == MigrationKind.CREATE_TABLE
                        && (isDm || isOg || isPg || isOracle)
                        && ch.objectName != null && !ch.objectName.trim().isEmpty()) {
                    String tblDisplay = (isDm || isOracle) ? ch.tableName.toUpperCase() : ch.tableName.toLowerCase();
                    String qualified = formatDdlTableRef(dt, cleanSchema, tblDisplay);
                    sb.append("COMMENT ON TABLE ").append(qualified)
                            .append(" IS 'DB Migrator 管控库 - ").append(ch.objectName.trim()).append("';\n");
                }
            }
            sb.append("\n");
        }
        return sb.toString();
    }

    private static String extractIdxName(String idxTpl) {
        String[] parts = idxTpl.trim().split("\\s+");
        for (int i = 0; i < parts.length - 1; i++) {
            if ("INDEX".equalsIgnoreCase(parts[i])) {
                return parts[i + 1];
            }
        }
        return "IDX_MIGZYZ";
    }

    private static String formatDdlTableRef(String dt, String cleanSchema, String tblName) {
        String safeSchema = sanitizeSchema(cleanSchema);
        if ("MYSQL".equals(dt)) {
            return safeSchema != null ? ("`" + safeSchema + "`.`" + tblName + "`") : ("`" + tblName + "`");
        }
        if (safeSchema == null) {
            return "\"" + tblName + "\"";
        }
        String s = ("DM8".equals(dt) || "ORACLE".equals(dt)) ? safeSchema.toUpperCase() : safeSchema;
        return "\"" + s + "\".\"" + tblName + "\"";
    }

    private static String renderFormattedColumns(String tpl, String dbType) {
        String rendered = renderColumnTypes(tpl, dbType);
        String[] parts = rendered.split(",\\s+");
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            out.append("    ").append(parts[i].trim());
            if (i < parts.length - 1) {
                out.append(",\n");
            }
        }
        return out.toString();
    }

    private static String renderColumnTypes(String tpl, String dbType) {
        boolean isOracle = "ORACLE".equals(dbType);
        boolean isDm = "DM8".equals(dbType);
        boolean isMysql = "MYSQL".equals(dbType);

        String out = tpl;
        out = out.replace("{BIGINT}", isOracle ? "NUMBER(19)" : "BIGINT");
        out = out.replace("{INT}", isOracle ? "NUMBER(10)" : "INT");
        out = out.replace("{SMALLINT}", isOracle ? "NUMBER(5)" : "SMALLINT");
        out = out.replace("{DOUBLE}", isOracle ? "BINARY_DOUBLE" : "DOUBLE PRECISION");
        out = out.replace("{TS}", isMysql ? "DATETIME" : "TIMESTAMP");
        out = out.replace("{TEXT}", (isDm || isOracle) ? "CLOB" : (isMysql ? "LONGTEXT" : "TEXT"));
        // Generous VARCHAR sizing on DM8 (in case LENGTH_IN_CHAR=0) and Oracle (CHAR semantics)
        out = out.replace("{VC16}", isOracle ? "VARCHAR2(16 CHAR)" : (isDm ? "VARCHAR(64)" : "VARCHAR(16)"));
        out = out.replace("{VC24}", isOracle ? "VARCHAR2(24 CHAR)" : (isDm ? "VARCHAR(64)" : "VARCHAR(24)"));
        out = out.replace("{VC32}", isOracle ? "VARCHAR2(32 CHAR)" : (isDm ? "VARCHAR(96)" : "VARCHAR(32)"));
        out = out.replace("{VC64}", isOracle ? "VARCHAR2(64 CHAR)" : (isDm ? "VARCHAR(192)" : "VARCHAR(64)"));
        out = out.replace("{VC128}", isOracle ? "VARCHAR2(128 CHAR)" : (isDm ? "VARCHAR(384)" : "VARCHAR(128)"));
        out = out.replace("{VC256}", isOracle ? "VARCHAR2(256 CHAR)" : (isDm ? "VARCHAR(768)" : "VARCHAR(256)"));
        out = out.replace("{VC512}", isOracle ? "VARCHAR2(512 CHAR)" : (isDm ? "VARCHAR(1536)" : "VARCHAR(512)"));
        return out;
    }
}
