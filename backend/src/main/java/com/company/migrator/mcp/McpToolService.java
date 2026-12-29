package com.company.migrator.mcp;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.company.migrator.common.BizException;
import com.company.migrator.common.ErrorCode;
import com.company.migrator.common.SnowflakeIdGenerator;
import com.company.migrator.config.HotSwappableControlDataSource;
import com.company.migrator.config.MetaStoreConfig;
import com.company.migrator.config.WorkDirManager;
import com.company.migrator.datasource.DynamicDataSourceManager;
import com.company.migrator.datasource.DynamicDriverLoader;
import com.company.migrator.dto.TableSequenceConfig;
import com.company.migrator.dto.dsl.MappingJobDsl;
import com.company.migrator.engine.BatchOrchestrator;
import com.company.migrator.engine.DryRunExecutor;
import com.company.migrator.engine.PostSqlExecutor;
import com.company.migrator.engine.SourceSqlBuilder;
import com.company.migrator.engine.TransformEngine;
import com.company.migrator.engine.UnionColumnAligner;
import com.company.migrator.entity.MigDatasource;
import com.company.migrator.entity.MigDdlHistory;
import com.company.migrator.entity.MigDictItem;
import com.company.migrator.entity.MigDirtyRecord;
import com.company.migrator.entity.MigExecBatch;
import com.company.migrator.entity.MigExecJobRun;
import com.company.migrator.entity.MigExecShard;
import com.company.migrator.entity.MigJobWatermark;
import com.company.migrator.entity.MigMappingJob;
import com.company.migrator.entity.MigMappingSnapshot;
import com.company.migrator.entity.MigProject;
import com.company.migrator.entity.MigVerifyReport;
import com.company.migrator.mapper.MigExecBatchMapper;
import com.company.migrator.mapper.MigExecJobRunMapper;
import com.company.migrator.mapper.MigExecShardMapper;
import com.company.migrator.mapper.MigJobWatermarkMapper;
import com.company.migrator.service.AuditLogService;
import com.company.migrator.service.BucketFingerprintVerifyService;
import com.company.migrator.service.CoverageAuditService;
import com.company.migrator.service.DatasourceService;
import com.company.migrator.service.DdlMigrationService;
import com.company.migrator.service.DictService;
import com.company.migrator.service.DirtyRecordService;
import com.company.migrator.service.EngineTuningService;
import com.company.migrator.service.ImplicitFkDiscoveryService;
import com.company.migrator.service.LineageService;
import com.company.migrator.service.MappingJobService;
import com.company.migrator.service.MetaBackupService;
import com.company.migrator.service.MetaStoreService;
import com.company.migrator.service.MetadataService;
import com.company.migrator.service.PreflightChaosService;
import com.company.migrator.service.ProjectService;
import com.company.migrator.service.RowXRayService;
import com.company.migrator.service.TableSequenceService;
import com.company.migrator.service.VerifyService;
import com.company.migrator.spi.DbDialect;
import com.company.migrator.spi.DialectRegistry;
import com.company.migrator.spi.SqlQuoter;
import com.company.migrator.spi.model.ColumnMeta;
import com.company.migrator.spi.model.TableMeta;
import com.company.migrator.spi.model.TableSummary;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.annotation.PreDestroy;
import org.springframework.stereotype.Service;

/**
 * 高内聚 12 工具 MCP 执行与注册中心（7 纯只读 + 5 受控配置写），专为内网 128k 上下文大模型优化：
 * <ul>
 *   <li>严格安全边界：不提供任何删除接口（数据源/项目/任务/字典/快照），不提供任何执行/DDL落库/清洗SQL执行/分桶回写修复/迁前导入/重跑接口；</li>
 *   <li>数据源绝对只读且脱敏（绝不回传密码与 SSH 密钥）；</li>
 *   <li>默认精简投影（compact=true）+ 界面操作指南检索 + 全库批量体检/极值雷区体检/隐式外键嗅探/单行X光追踪/分桶核验定位 + 宽表局部 Patch + 快照一键回滚，极大降低 Token 消耗；</li>
 *   <li>所有写操作自动受 readonly 硬拦截、走严格校验（或显式 forceSave 草稿）、生成历史版本快照并写入审计日志。</li>
 * </ul>
 */
@Service
public class McpToolService {
    private static final Pattern FUZZY_SEP_PATTERN = Pattern.compile("[\\s_\\-./\\\\:,;()\\[\\]{}<>→|]+");
    private static final Pattern LINT_ID_LOOKUP_DOMAIN_PATTERN = Pattern.compile("idLookup\\s*\\(\\s*['\"]([^'\"]+)['\"]");
    private static final int MAX_DRY_RUN_SAMPLES = 30;
    private static final int MAX_PREVIEW_ROWS = 30;
    private static final int MAX_CELL_STR_LEN = 300;
    private static final int MAX_INSPECT_TABLES_PER_CALL = 25;
    private static final int MAX_DDL_PREVIEW_TABLES = 15;
    private static final int MAX_BATCH_GENERATE_ITEMS = 500;
    private static final int MAX_TABLE_SEQ_PREVIEW_ENTRIES = 50;
    private static final int MAX_RECENT_BACKUPS = 20;

    private final DatasourceService datasourceService;
    private final MetadataService metadataService;
    private final ProjectService projectService;
    private final MappingJobService mappingJobService;
    private final DictService dictService;
    private final CoverageAuditService coverageAuditService;
    private final DdlMigrationService ddlMigrationService;
    private final DirtyRecordService dirtyRecordService;
    private final VerifyService verifyService;
    private final AuditLogService auditLogService;
    private final MetaStoreService metaStoreService;
    private final EngineTuningService engineTuningService;
    private final DynamicDriverLoader driverLoader;
    private final DynamicDataSourceManager dsManager;
    private final HotSwappableControlDataSource controlDs;
    private final DialectRegistry dialectRegistry;
    private final DryRunExecutor dryRunExecutor;
    private final PostSqlExecutor postSqlExecutor;
    private final WorkDirManager workDirManager;
    private final MigExecBatchMapper batchMapper;
    private final MigExecJobRunMapper jobRunMapper;
    private final MigExecShardMapper shardMapper;
    private final MigJobWatermarkMapper watermarkMapper;
    private final McpKnowledgeProvider knowledgeProvider;
    private final McpUiPlaybookProvider uiPlaybookProvider;
    private final McpSemanticAnalyzer semanticAnalyzer;
    private final BatchOrchestrator batchOrchestrator;
    private final LineageService lineageService;
    private final TableSequenceService tableSequenceService;
    private final PreflightChaosService preflightChaosService;
    private final ImplicitFkDiscoveryService implicitFkDiscoveryService;
    private final RowXRayService rowXRayService;
    private final BucketFingerprintVerifyService bucketFingerprintVerifyService;
    private final MetaBackupService metaBackupService;
    private final ObjectMapper objectMapper;
    private final TransformEngine exprValidator = new TransformEngine(new SnowflakeIdGenerator(3L));
    private final ExecutorService parallelMetaPool = Executors.newFixedThreadPool(4, new ThreadFactory() {
        private final AtomicInteger seq = new AtomicInteger(1);
        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "mcp-meta-par-" + seq.getAndIncrement());
            t.setDaemon(true);
            return t;
        }
    });

    @PreDestroy
    public void shutdownParallelPool() {
        parallelMetaPool.shutdownNow();
    }

    private final Map<String, McpToolDefinition> definitions = new LinkedHashMap<String, McpToolDefinition>();
    private final Map<String, ToolHandler> handlers = new LinkedHashMap<String, ToolHandler>();

    @FunctionalInterface
    private interface ToolHandler {
        Object invoke(Map<String, Object> args, String clientIp) throws Exception;
    }

    public McpToolService(
            DatasourceService datasourceService,
            MetadataService metadataService,
            ProjectService projectService,
            MappingJobService mappingJobService,
            DictService dictService,
            CoverageAuditService coverageAuditService,
            DdlMigrationService ddlMigrationService,
            DirtyRecordService dirtyRecordService,
            VerifyService verifyService,
            AuditLogService auditLogService,
            MetaStoreService metaStoreService,
            EngineTuningService engineTuningService,
            DynamicDriverLoader driverLoader,
            DynamicDataSourceManager dsManager,
            HotSwappableControlDataSource controlDs,
            DialectRegistry dialectRegistry,
            DryRunExecutor dryRunExecutor,
            PostSqlExecutor postSqlExecutor,
            WorkDirManager workDirManager,
            MigExecBatchMapper batchMapper,
            MigExecJobRunMapper jobRunMapper,
            MigExecShardMapper shardMapper,
            MigJobWatermarkMapper watermarkMapper,
            McpKnowledgeProvider knowledgeProvider,
            McpUiPlaybookProvider uiPlaybookProvider,
            McpSemanticAnalyzer semanticAnalyzer,
            BatchOrchestrator batchOrchestrator,
            LineageService lineageService,
            TableSequenceService tableSequenceService,
            PreflightChaosService preflightChaosService,
            ImplicitFkDiscoveryService implicitFkDiscoveryService,
            RowXRayService rowXRayService,
            BucketFingerprintVerifyService bucketFingerprintVerifyService,
            MetaBackupService metaBackupService,
            ObjectMapper objectMapper
    ) {
        this.datasourceService = datasourceService;
        this.metadataService = metadataService;
        this.projectService = projectService;
        this.mappingJobService = mappingJobService;
        this.dictService = dictService;
        this.coverageAuditService = coverageAuditService;
        this.ddlMigrationService = ddlMigrationService;
        this.dirtyRecordService = dirtyRecordService;
        this.verifyService = verifyService;
        this.auditLogService = auditLogService;
        this.metaStoreService = metaStoreService;
        this.engineTuningService = engineTuningService;
        this.driverLoader = driverLoader;
        this.dsManager = dsManager;
        this.controlDs = controlDs;
        this.dialectRegistry = dialectRegistry;
        this.dryRunExecutor = dryRunExecutor;
        this.postSqlExecutor = postSqlExecutor;
        this.workDirManager = workDirManager;
        this.batchMapper = batchMapper;
        this.jobRunMapper = jobRunMapper;
        this.shardMapper = shardMapper;
        this.watermarkMapper = watermarkMapper;
        this.knowledgeProvider = knowledgeProvider;
        this.uiPlaybookProvider = uiPlaybookProvider;
        this.semanticAnalyzer = semanticAnalyzer;
        this.batchOrchestrator = batchOrchestrator;
        this.lineageService = lineageService;
        this.tableSequenceService = tableSequenceService;
        this.preflightChaosService = preflightChaosService;
        this.implicitFkDiscoveryService = implicitFkDiscoveryService;
        this.rowXRayService = rowXRayService;
        this.bucketFingerprintVerifyService = bucketFingerprintVerifyService;
        this.metaBackupService = metaBackupService;
        this.objectMapper = objectMapper;
        registerAllTools();
    }

    public List<McpToolDefinition> listDefinitions(String profile) {
        boolean readOnly = "readonly".equalsIgnoreCase(profile);
        List<McpToolDefinition> out = new ArrayList<McpToolDefinition>();
        for (McpToolDefinition def : definitions.values()) {
            if (readOnly && !def.isReadOnly()) {
                continue;
            }
            out.add(def);
        }
        return out;
    }

    public McpToolDefinition findDefinition(String name) {
        return name == null ? null : definitions.get(name.trim());
    }

    public Map<String, Object> executeTool(String toolName, Map<String, Object> arguments,
                                           String channel, String clientIp, String profile) {
        long start = System.currentTimeMillis();
        Map<String, Object> safeArgs = arguments == null
                ? Collections.<String, Object>emptyMap()
                : arguments;
        McpToolDefinition def = findDefinition(toolName);
        if (def == null) {
            String msg = "未知 MCP 工具: " + toolName + "。可用工具: " + new ArrayList<String>(definitions.keySet());
            return buildErrorEnvelope(toolName, "MCP_TOOL_NOT_FOUND", msg, start,
                    McpSchemaBuilder.example("availableTools", new ArrayList<String>(definitions.keySet())));
        }
        if ("readonly".equalsIgnoreCase(profile) && !def.isReadOnly()) {
            String msg = "当前 MCP 会话处于 readonly 只读安全视图，禁止调用受控写工具: " + def.getName();
            auditLogService.record(clientIp, "MCP", "DENIED", def.getName(), tryExtractLong(safeArgs, "projectId"),
                    "[" + channel + "] " + msg, "FAILED", msg);
            return buildErrorEnvelope(def.getName(), "MCP_READONLY_DENIED", msg, start, null);
        }

        boolean validateOnly = getBool(safeArgs, "validateOnly", false);
        try {
            Object data = handlers.get(def.getName()).invoke(safeArgs, clientIp);
            long elapsed = System.currentTimeMillis() - start;
            if (!def.isReadOnly() && !validateOnly) {
                auditLogService.record(clientIp, "MCP", def.getName().toUpperCase(Locale.ROOT),
                        buildAuditResource(def.getName(), safeArgs), tryExtractLong(safeArgs, "projectId"),
                        "[" + channel + "] 成功 (" + elapsed + "ms)", "SUCCESS", null);
            }
            Map<String, Object> res = new LinkedHashMap<String, Object>();
            res.put("ok", Boolean.TRUE);
            res.put("tool", def.getName());
            res.put("elapsedMs", Long.valueOf(elapsed));
            res.put("data", data);
            return res;
        } catch (McpToolRecoveryException rex) {
            long elapsed = System.currentTimeMillis() - start;
            auditLogService.record(clientIp, "MCP", def.getName().toUpperCase(Locale.ROOT),
                    buildAuditResource(def.getName(), safeArgs), tryExtractLong(safeArgs, "projectId"),
                    "[" + channel + "] 参数/业务校验未通过", "FAILED", rex.getMessage());
            return buildErrorEnvelope(def.getName(), rex.getErrorCode(), rex.getMessage(), start, rex.getRecoveryHint());
        } catch (BizException be) {
            auditLogService.record(clientIp, "MCP", def.getName().toUpperCase(Locale.ROOT),
                    buildAuditResource(def.getName(), safeArgs), tryExtractLong(safeArgs, "projectId"),
                    "[" + channel + "] 业务异常", "FAILED", be.getMessage());
            return buildErrorEnvelope(def.getName(), "BIZ_" + be.getCode(), be.getMessage(), start,
                    buildAutoRecoveryHint(def.getName(), safeArgs, be.getMessage()));
        } catch (Exception ex) {
            String msg = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
            auditLogService.record(clientIp, "MCP", def.getName().toUpperCase(Locale.ROOT),
                    buildAuditResource(def.getName(), safeArgs), tryExtractLong(safeArgs, "projectId"),
                    "[" + channel + "] 执行异常", "FAILED", msg);
            return buildErrorEnvelope(def.getName(), "MCP_EXEC_ERROR", msg, start, null);
        }
    }

    /** 供 MCP Resource {@code mig://live/overview} 复用。 */
    public Map<String, Object> buildLiveOverviewSnapshot() {
        return handleQueryPlatform(McpSchemaBuilder.example("sections", Arrays.asList("overview", "datasources")));
    }

    /** 供动态 Resource Template {@code mig://projects/{projectId}/summary} 复用。 */
    public Map<String, Object> buildProjectSummaryResource(String projectId) {
        return handleQueryProjectsAndDicts(McpSchemaBuilder.example("scope", "projectDetail", "projectId", projectId));
    }

    /** 供动态 Resource Template {@code mig://projects/{projectId}/precheck} 复用。 */
    public Map<String, Object> buildProjectPrecheckResource(String projectId) {
        return handleQueryProjectsAndDicts(McpSchemaBuilder.example("scope", "precheck", "projectId", projectId, "pageSize", Integer.valueOf(50)));
    }

    /** 供动态 Resource Template {@code mig://jobs/{jobId}/dsl} 复用。 */
    public Map<String, Object> buildJobDslResource(String jobId) throws Exception {
        return handleQueryJobs(McpSchemaBuilder.example("action", "detail", "jobId", jobId, "compactFields", Boolean.TRUE));
    }

    // ==================== 注册全部 12 个高内聚聚合工具 ====================

    private void registerAllTools() {
        // 1. READ: 平台概览 / 脱敏数据源 / 驱动 / 存储库 / 调优 / 连接池 / 备份 / DSL 规范与界面操作手册
        register(
                new McpToolDefinition(
                        "mig_query_platform",
                        "平台概览、脱敏数据源、连接池、备份策略、调优预设与手册",
                        "PLATFORM",
                        "平台与知识库",
                        McpToolDefinition.ACCESS_READ,
                        "聚合查询系统概览、脱敏数据源清单（不含密码）、方言驱动、管控库状态、实时连接池监控（pools）、核心配置自动备份策略与近期快照（backups）、引擎调优参数与宿主机/预设档位（tuning，含 DEDICATED_8C32G_TURBO），以及 MappingJobDsl 规范手册（dslGuide）与 Web 界面操作指南（uiGuide）。默认返回 overview + datasources。",
                        "纯只读，数据源严格脱敏，不暴露密码与敏感目录",
                        McpSchemaBuilder.object()
                                .stringArrayProp("sections", "按需分片：overview / datasources / drivers / metastore / tuning / pools / backups / dslGuide / uiGuide（默认 [\"overview\",\"datasources\"]）", false)
                                .enumProp("guideTopic", "sections 含 dslGuide 时按需精简主题：all / dslSchema / transforms / functions / patterns", McpSchemaBuilder.list("all", "dslSchema", "transforms", "functions", "patterns"), false)
                                .enumProp("uiTopic", "sections 含 uiGuide 时的界面操作指南主题（默认 all）", McpSchemaBuilder.list("all", "navigation", "datasources", "dicts", "prepare_and_ddl", "mapping_editor", "smart_picker", "post_sql", "table_seq", "dag_and_batch", "monitor", "dirty_and_verify", "excel_and_review", "tuning_and_ops", "troubleshooting"), false)
                                .stringProp("keyword", "datasources / pools / uiGuide 时的关键字模糊过滤", false)
                                .intProp("limit", "uiGuide 返回最大条数（默认 6，最大 15）", false)
                                .build(),
                        McpSchemaBuilder.example("sections", Arrays.asList("overview", "datasources"))
                ),
                (args, ip) -> handleQueryPlatform(args)
        );

        // 2. READ: 数据库元数据探查（Schema / 表清单 / 批量列结构，支持按 projectId 一键双端查询）
        register(
                new McpToolDefinition(
                        "mig_inspect_metadata",
                        "数据库 Schema、表清单与批量列结构探查",
                        "METADATA",
                        "元数据探查",
                        McpToolDefinition.ACCESS_READ,
                        "查询数据源的 Schema 列表、表清单（支持忽略大小写与下划线模糊搜索，如 tebillinfo 命中 te_bill_info），或批量获取源/目标表列详情（列名、类型、PK、NOT NULL、注释）。强烈推荐传 projectId + side=\"both\" + sourceTables/targetTables 一次拿齐两端结构，默认 compact=true 极省 128k 上下文 Token。",
                        "纯只读元数据查询",
                        McpSchemaBuilder.object()
                                .enumProp("action", "schemas / tables / columns（可省略：传了 tables/sourceTables/targetTables 自动推断 columns；传了 schema 或 projectId+side 自动推断 tables）", McpSchemaBuilder.list("schemas", "tables", "columns"), false)
                                .stringProp("projectId", "推荐：迁移项目 ID，自动带入来源/目标数据源与 Schema", false)
                                .enumProp("side", "配合 projectId 使用：source（老库） / target（新库） / both（同时查老库和新库）", McpSchemaBuilder.list("source", "target", "both"), false)
                                .stringProp("datasourceId", "直接指定数据源 ID（未传 projectId 时使用）", false)
                                .stringProp("schema", "可选 Schema 名（未传时自动取项目或数据源默认 Schema）", false)
                                .stringProp("keyword", "tables 模式下的模糊搜索关键词（忽略大小写与下划线）", false)
                                .stringArrayProp("tables", "columns 模式下要探查的表名列表（单次最多 25 张）", false)
                                .stringArrayProp("sourceTables", "side=\"both\" 时要探查的老库表名列表", false)
                                .stringArrayProp("targetTables", "side=\"both\" 时要探查的新库表名列表", false)
                                .intProp("limit", "tables 模式最大返回条数（默认 50，最大 200）", false)
                                .boolProp("compact", "是否启用精简格式节省 Token（默认 true）", false)
                                .boolProp("refresh", "是否强制跳过缓存重新读取数据库（默认 false）", false)
                                .build(),
                        McpSchemaBuilder.example("projectId", "", "side", "source", "action", "tables", "limit", 20)
                ),
                (args, ip) -> handleInspectMetadata(args)
        );

        // 3. READ: 项目 / 字典 / 业务序列表 / 审阅标旗 / 主表对照提供者 / 覆盖度盘点 / 血缘透视 / 历史映射记忆 / 跨任务 ID 映射域 / 迁前风险预检
        register(
                new McpToolDefinition(
                        "mig_query_projects_and_dicts",
                        "查询迁移项目、业务序列表、代码字典、审阅标旗、主表对照、覆盖度、血缘、映射记忆与预检",
                        "PROJECT_DICT",
                        "项目与字典",
                        McpToolDefinition.ACCESS_READ,
                        "聚合查询迁移项目清单/详情（含业务序列表摘要）、项目级业务序列表配置及编码只读预览（tableSequence）、全局与项目代码字典、项目跨表字段审阅标旗汇总（fieldReviews）、可作为主表主键对照提供者的任务清单（idMapProviders）、老库表级/字段级防漏迁覆盖度盘点、全项目表/列级血缘依赖图（lineage）、历史字段规则记忆（mappingMemory）、跨任务 idMappingOutput 映射域，以及全库迁前风险预检（precheck）。",
                        "纯只读查询",
                        McpSchemaBuilder.object()
                                .enumProp("scope", "projects / projectDetail / tableSequence / dicts / fieldReviews / idMapProviders / coverage / columnCoverage / lineage / mappingMemory / idDomains / precheck（默认 projects；仅传 projectId 时默认 projectDetail）", McpSchemaBuilder.list("projects", "projectDetail", "tableSequence", "dicts", "fieldReviews", "idMapProviders", "coverage", "columnCoverage", "lineage", "mappingMemory", "idDomains", "precheck"), false)
                                .stringProp("projectId", "项目 ID（除 projects/dicts 外均必填）", false)
                                .stringProp("jobId", "fieldReviews 可选按单个任务 ID 过滤", false)
                                .enumProp("reviewStatus", "scope=\"fieldReviews\" 按审阅状态过滤：all / PENDING / AI_DRAFT / REMARKED / CONFIRMED", McpSchemaBuilder.list("all", "PENDING", "AI_DRAFT", "REMARKED", "CONFIRMED"), false)
                                .boolProp("onlyWithRemark", "scope=\"fieldReviews\" 是否仅返回带有字段备注的项（默认 false）", false)
                                .stringProp("sourceTable", "老库表名（columnCoverage 必填；lineage 可选按老表过滤）", false)
                                .stringProp("targetTable", "lineage 可选按新表过滤", false)
                                .stringProp("excludeJobId", "mappingMemory 可选排除当前正在编辑的任务 ID", false)
                                .boolProp("includeColumnEdges", "lineage 是否返回字段级血缘边（传了 sourceTable/targetTable/keyword 时默认 true，否则默认 false 省 Token）", false)
                                .enumProp("level", "scope=\"precheck\" 时按风险级别过滤：WARN / INFO", McpSchemaBuilder.list("WARN", "INFO"), false)
                                .stringProp("keyword", "模糊过滤关键字（项目名/编码/字典名/审阅字段/主表对照/覆盖表名/血缘表列/记忆列名/预检表名）", false)
                                .boolProp("unmappedOnly", "scope=\"coverage\" 时是否仅返回未映射表（默认 false）", false)
                                .boolProp("includeItems", "scope=\"dicts\" 时是否返回字典明细项（默认 true）", false)
                                .boolProp("refresh", "scope=\"precheck\" / \"lineage\" 时是否跳过缓存强刷（默认 false）", false)
                                .intProp("page", "分页页码（默认 1）", false)
                                .intProp("pageSize", "每页条数（默认 30，最大 100）", false)
                                .build(),
                        McpSchemaBuilder.example("scope", "projects")
                ),
                (args, ip) -> handleQueryProjectsAndDicts(args)
        );

        // 4. READ: 映射任务检索、完整配置详情、历史版本快照与语义 Diff
        register(
                new McpToolDefinition(
                        "mig_query_jobs",
                        "查询映射任务清单、精简/按列过滤 DSL、历史快照与版本语义 Diff",
                        "MAPPING_JOB",
                        "映射任务查询",
                        McpToolDefinition.ACCESS_READ,
                        "检索项目映射任务（支持按任务名/编码/源表名/目标表名模糊反查）；获取单任务配置与语义体检（宽表支持 includeFields=false / nonDirectOnly=true / fieldKeyword 极省 Token）；无 CLOB 快速查看快照列表、指定快照 DSL 以及两版本语义 Diff（snapshotDiff，仅返回变更字段与策略，极省 Token）。",
                        "纯只读查询",
                        McpSchemaBuilder.object()
                                .enumProp("action", "list / detail / snapshots / snapshotDetail / snapshotDiff（可省略自动推断）", McpSchemaBuilder.list("list", "detail", "snapshots", "snapshotDetail", "snapshotDiff"), false)
                                .stringProp("projectId", "项目 ID（list 或按 jobCode 查找时必填）", false)
                                .stringProp("jobId", "任务 ID", false)
                                .stringProp("jobCode", "任务编码（可替代 jobId）", false)
                                .stringProp("snapshotId", "snapshotDetail 时的历史快照 ID", false)
                                .intProp("version", "snapshotDetail 时的历史版本号（可替代 snapshotId）", false)
                                .intProp("fromVersion", "snapshotDiff 基线版本号（省略时默认 toVersion-1）", false)
                                .stringProp("fromSnapshotId", "snapshotDiff 基线快照 ID（可替代 fromVersion）", false)
                                .intProp("toVersion", "snapshotDiff 目标版本号（省略时默认当前最新版本）", false)
                                .stringProp("toSnapshotId", "snapshotDiff 目标快照 ID（可替代 toVersion）", false)
                                .stringProp("keyword", "list 模式模糊搜索（任务名/编码/源表名/目标表名，忽略大小写与下划线）", false)
                                .enumProp("mappingType", "按模式筛选：ONE_TO_ONE / N_TO_ONE / ONE_TO_N / M_TO_N", McpSchemaBuilder.list("ONE_TO_ONE", "N_TO_ONE", "ONE_TO_N", "M_TO_N"), false)
                                .intProp("enabled", "按状态筛选：1=已启用，0=已停用", false)
                                .boolProp("compactFields", "detail/snapshotDetail 是否精简输出 fieldMappings（默认 true）", false)
                                .boolProp("includeFields", "detail/snapshotDetail 是否输出 fieldMappings（默认 true；设 false 仅看骨架极省宽表 Token）", false)
                                .boolProp("nonDirectOnly", "detail/snapshotDetail 是否仅返回非默认字段映射或含清洗规则的特殊字段（默认 false）", false)
                                .stringProp("fieldKeyword", "detail/snapshotDetail 按列名/公式/字典关键字过滤字段（支持逗号分隔多词）", false)
                                .intProp("page", "list 分页页码（默认 1）", false)
                                .intProp("pageSize", "list 每页条数（默认 30，最大 100）", false)
                                .build(),
                        McpSchemaBuilder.example("action", "list", "projectId", "", "pageSize", 20)
                ),
                (args, ip) -> handleQueryJobs(args)
        );

        // 5. READ: 历史批次 / 分片 / 脏数据 / 单行 X 光追踪 / 分桶指纹核验与二分定位 / 核对报告 / 水位线 / DDL 历史 / 审计日志
        register(
                new McpToolDefinition(
                        "mig_query_runtime_and_audit",
                        "只读查询批次、分片、脏数据、单行 X 光追踪、分桶指纹核验/二分定位、核对报告与审计日志",
                        "RUNTIME_AUDIT",
                        "运行态与审计",
                        McpToolDefinition.ACCESS_READ,
                        "只读观测历史批次与实时进度指标（liveMetrics）、单个失败分片详情（shardDetail）、脏数据按表/错误类型聚合分布与单条完整源行（dirty/dirtyDetail）、单任务最近一次运行的脏数据抽样（jobRecentDirty）、单行数据 X 光追踪（rowXRay：未传 pkValue 列出可追踪目标表，传入 pkValue 追踪源行→转换→目标行逐列链路）、千万级只读分桶指纹核验与二分差异定位（bucketVerify：支持 verify/bisect，严格禁止 repair 回写）、核对报告、水位线、DDL 历史与审计日志。",
                        "纯只读诊断，绝不触发执行、重跑、重置或分桶回写修复",
                        McpSchemaBuilder.object()
                                .enumProp("scope", "batches / batchDetail / shardDetail / dirty / dirtyDetail / jobRecentDirty / verify / rowXRay / bucketVerify / watermarks / ddlHistory / auditLogs", McpSchemaBuilder.list("batches", "batchDetail", "shardDetail", "dirty", "dirtyDetail", "jobRecentDirty", "verify", "rowXRay", "bucketVerify", "watermarks", "ddlHistory", "auditLogs"), true)
                                .stringProp("projectId", "项目 ID（batches / rowXRay / watermarks / ddlHistory 必填，jobRecentDirty 按 jobCode 查找时必填）", false)
                                .stringProp("batchId", "批次 ID（batchDetail / dirty / verify / bucketVerify 必填）", false)
                                .stringProp("jobId", "任务 ID（jobRecentDirty 必填或与 projectId+jobCode 二选一；rowXRay 可选指定任务）", false)
                                .stringProp("jobCode", "任务编码（jobRecentDirty / bucketVerify 可选过滤）", false)
                                .stringProp("dirtyId", "单条脏数据 ID（dirtyDetail 必填，返回完整 sourceRowJson/transformedRowJson/errorMsg）", false)
                                .stringProp("shardId", "单个分片 ID（shardDetail 必填，返回完整 splitRangeJson 与错误堆栈）", false)
                                .stringProp("targetTable", "dirty / rowXRay / bucketVerify 目标表名", false)
                                .stringProp("pkValue", "rowXRay 待追踪主键值（留空则返回可追踪目标表清单）", false)
                                .stringProp("sourcePkValue", "rowXRay 源主键值别名（等价于 lookupBy=SOURCE_PK 时的 pkValue）", false)
                                .enumProp("lookupBy", "rowXRay 主键查询方向：SOURCE_PK（默认）/ TARGET_PK", McpSchemaBuilder.list("SOURCE_PK", "TARGET_PK"), false)
                                .stringProp("pkColumn", "rowXRay 可选显式指定主键列名", false)
                                .boolProp("onlyMismatches", "rowXRay 是否仅返回差异/异常字段以节省宽表 Token（默认 false）", false)
                                .enumProp("mode", "bucketVerify 模式：verify（分桶指纹汇总，默认）/ bisect（指定差异桶范围二分定位具体差异行；严禁 repair）", McpSchemaBuilder.list("verify", "bisect"), false)
                                .intProp("bucketCount", "bucketVerify(verify) 分桶数（默认 16，范围 4~64）", false)
                                .stringArrayProp("compareColumns", "bucketVerify(verify) 可选限定比对列名列表", false)
                                .stringProp("minPk", "bucketVerify(bisect) 待二分定位桶的最小主键值", false)
                                .stringProp("maxPk", "bucketVerify(bisect) 待二分定位桶的最大主键值", false)
                                .boolProp("pkIsNumeric", "bucketVerify(bisect) 主键是否为数值类型（可选）", false)
                                .boolProp("minInclusive", "bucketVerify(bisect) 下界是否闭区间（默认 true）", false)
                                .boolProp("maxInclusive", "bucketVerify(bisect) 上界是否闭区间（默认 true）", false)
                                .intProp("maxDiffRows", "bucketVerify(bisect) 最大返回差异行数（默认 30，最大 100）", false)
                                .stringProp("fixStatus", "dirty 过滤：UNFIXED（待修复，兼容传 PENDING）/ FIXED_SUCCESS / IGNORED", false)
                                .stringProp("errorType", "dirty 过滤：错误类型（如 DATA_TOO_LONG / NOT_NULL / TRANSFORM_ERR）", false)
                                .stringProp("module", "auditLogs 过滤：MCP / JOB / PROJECT / BATCH / DICT 等", false)
                                .stringProp("auditAction", "auditLogs 过滤：具体动作名", false)
                                .stringProp("clientIp", "auditLogs 过滤：客户端 IP", false)
                                .stringProp("keyword", "模糊搜索关键字", false)
                                .intProp("limit", "jobRecentDirty 最大抽样条数（默认 10，最大 20）", false)
                                .intProp("page", "分页页码（默认 1）", false)
                                .intProp("pageSize", "每页条数（默认 20，最大 50）", false)
                                .build(),
                        McpSchemaBuilder.example("scope", "auditLogs", "page", 1, "pageSize", 10)
                ),
                (args, ip) -> handleQueryRuntimeAndAudit(args)
        );

        // 6. READ: 智能匹配 / 整库预览 / DDL & 序列预览 / 扩列 DDL 建议 / 批量体检 / 极值雷区体检 / 隐式外键嗅探 / 清洗 SQL 预检 / 公式沙盒 / 列值画像 / UNION 对齐 / 语义校验 / 源预览 / 试跑
        register(
                new McpToolDefinition(
                        "mig_design_and_dryrun",
                        "智能匹配、整库预览、DDL/序列预览、批量/极值体检、隐式外键、清洗 SQL 预检、公式沙盒与试跑",
                        "DESIGN_VERIFY",
                        "智能辅助与试跑",
                        McpToolDefinition.ACCESS_READ,
                        "聚合 15 项零副作用设计期只读工具：autoMatch（两表字段匹配）、batchPreview（整库推荐预览）、previewDdl（目标建表与索引 SQL 预览，单次≤15表）、previewSequences（列出源库序列并预览目标方言建序列 DDL）、suggestWidenDdl（按实测长度生成目标方言无损扩列 ALTER SQL）、evalExpr（Aviator 公式沙盒试算，支持 $ctx 与 targetRows/$tgt.<COL>）、profileColumn（列值分布画像）、unionAlign（多表 UNION 对齐）、validateDsl（深度语法+字典+目标表结构+语义体检，区分 errorCount/warnCount）、batchLint（全项目一键批量体检）、chaosScan（只读长尾极值雷区体检+可选扩列 DDL 预览）、discoverImplicitFk（只读隐式主外键嗅探+可选孤儿扫描）、validatePostSql（迁前/迁后清洗 SQL 静态安全校验+可选 EXPLAIN 预检）、previewSource（只读 LIMIT 预览）、dryRun（内存试跑，零写库）。",
                        "纯只读与内存模拟，绝不执行 DDL/DML、不应用修复、不改写依赖、不写入目标库",
                        McpSchemaBuilder.object()
                                .enumProp("action", "autoMatch / batchPreview / previewDdl / previewSequences / suggestWidenDdl / evalExpr / profileColumn / unionAlign / validateDsl / batchLint / chaosScan / discoverImplicitFk / validatePostSql / previewSource / dryRun", McpSchemaBuilder.list("autoMatch", "batchPreview", "previewDdl", "previewSequences", "suggestWidenDdl", "evalExpr", "profileColumn", "unionAlign", "validateDsl", "batchLint", "chaosScan", "discoverImplicitFk", "validatePostSql", "previewSource", "dryRun"), true)
                                .stringProp("projectId", "项目 ID", false)
                                .stringProp("jobId", "已有任务 ID（validateDsl / validatePostSql / previewSource / dryRun）", false)
                                .stringArrayProp("jobIds", "batchLint / chaosScan 可选限定任务 ID 列表", false)
                                .boolProp("issuesOnly", "batchLint 是否仅返回存在错误或警告的任务明细（默认 true）", false)
                                .enumProp("scanMode", "chaosScan 扫描模式：FAST_SAMPLE（默认快速采样）/ FULL_SCAN（全表聚合下推）", McpSchemaBuilder.list("FAST_SAMPLE", "FULL_SCAN"), false)
                                .boolProp("includeWidenDdl", "chaosScan 是否附带只读生成扩列 ALTER DDL 预览（默认 false，绝不执行）", false)
                                .numberProp("minConfidence", "discoverImplicitFk 最低置信度阈值（默认 0.55，范围 0.1~1.0）", false)
                                .boolProp("onlyMappedTables", "discoverImplicitFk 是否仅扫描已配置映射任务的源表（默认 true）", false)
                                .boolProp("checkOrphans", "discoverImplicitFk 是否顺带对高风险关系执行只读孤儿数据扫描（默认 false，最多扫描前 5 组）", false)
                                .boolProp("refresh", "discoverImplicitFk / previewSequences 是否跳过缓存强刷（默认 false）", false)
                                .stringProp("sql", "validatePostSql 单条待预检的迁前/迁后清洗 SQL", false)
                                .enumProp("phase", "validatePostSql SQL 执行阶段：PRE（迁前）/ POST（迁后，默认）", McpSchemaBuilder.list("PRE", "POST"), false)
                                .stringProp("targetSchema", "validatePostSql 可选目标 Schema（默认项目目标 Schema）", false)
                                .objectArrayProp("postSqls", "validatePostSql 批量预检清洗 SQL 列表 [{name?, phase?, targetTable?, targetSchema?, sql}]（单次≤20条）", false)
                                .boolProp("explainCheck", "validatePostSql 是否连接目标库执行只读 EXPLAIN 语法预检（默认 false，绝不执行 DML）", false)
                                .stringArrayProp("sourceSequences", "previewSequences 指定要预览的源库序列名列表（留空自动列出并预览前 30 个）", false)
                                .intProp("startOffset", "previewSequences 序列起始值额外安全偏移量（默认 0）", false)
                                .enumProp("side", "profileColumn 时探查端：source（默认）/ target", McpSchemaBuilder.list("source", "target"), false)
                                .objectProp("dsl", "validateDsl / dryRun 的 MappingJobDsl 草稿", false)
                                .objectProp("source", "previewSource 的 MappingJobDsl.source", false)
                                .stringProp("sourceTable", "表名（autoMatch / profileColumn / 单表 previewDdl，也兼容 table）", false)
                                .stringProp("targetTable", "目标表名（autoMatch / unionAlign / validatePostSql / 单列 suggestWidenDdl）", false)
                                .stringProp("targetCol", "单列 suggestWidenDdl 的目标列名", false)
                                .intProp("measuredLen", "单列 suggestWidenDdl 的源端实测最大长度", false)
                                .intProp("currentCap", "单列 suggestWidenDdl 可选当前列容量", false)
                                .objectArrayProp("items", "批量 suggestWidenDdl 列表 [{targetTable, targetCol, measuredLen, currentCap?, targetSchema?}]（单次≤50列）", false)
                                .stringProp("expr", "evalExpr 待试算的 Aviator 公式或路由条件", false)
                                .enumProp("exprMode", "evalExpr 模式：expr（默认）/ route / context", McpSchemaBuilder.list("expr", "route", "context"), false)
                                .objectArrayProp("rows", "evalExpr 样例输入行数组（最多 20 行，省略则用单行空对象试算无参函数）", false)
                                .objectArrayProp("targetRows", "evalExpr 与 rows 对齐的本表已算出目标列样例值数组（最多 20 行，用于试算含 $tgt.<COL> 的公式）", false)
                                .objectArrayProp("contextVars", "evalExpr 可选前置公共变量 [{name, expr}]", false)
                                .stringProp("sourceAlias", "autoMatch 源列前缀别名（如 t0）", false)
                                .stringArrayProp("sourceTables", "previewDdl / chaosScan 源表列表（previewDdl 单次≤15张，也兼容 tables）", false)
                                .stringArrayProp("columns", "profileColumn 要画像的列名列表（≤12列，留空自动抽前12个非大对象列）", false)
                                .stringProp("targetTablePrefix", "previewDdl / previewSequences 目标对象前缀", false)
                                .numberProp("varcharScale", "previewDdl VARCHAR 放宽倍数（默认 1.5）", false)
                                .enumProp("casePolicy", "previewDdl / previewSequences 大小写策略：UPPER / LOWER / KEEP", McpSchemaBuilder.list("UPPER", "LOWER", "KEEP"), false)
                                .boolProp("includeComments", "previewDdl 是否含注释 SQL（默认 true）", false)
                                .boolProp("includeIndexes", "previewDdl 是否含二级索引 SQL（默认 true）", false)
                                .stringArrayProp("unionTables", "unionAlign 源表列表（≥2张）", false)
                                .boolProp("unmappedOnly", "batchPreview 仅看未映射且未忽略表（默认 true）", false)
                                .boolProp("matchedOnly", "batchPreview 仅看已推荐匹配项（默认 false）", false)
                                .stringProp("keyword", "batchPreview / discoverImplicitFk / previewSequences 模糊过滤", false)
                                .intProp("limit", "previewSequences 最大预览条数（默认 30，最大 100）", false)
                                .intProp("page", "batchPreview / batchLint / chaosScan / discoverImplicitFk 页码（默认 1）", false)
                                .intProp("pageSize", "分页每页条数（默认 30，最大 100）", false)
                                .intProp("sampleSize", "抽样行数（dryRun/previewSource 默认5上限30；profileColumn 默认5000上限20000；chaosScan 默认5000上限50000；discoverImplicitFk 默认300上限1000）", false)
                                .build(),
                        McpSchemaBuilder.example("action", "validateDsl", "dsl", Collections.emptyMap())
                ),
                (args, ip) -> handleDesignAndDryRun(args)
        );

        // 7. READ: Web 界面操作指南与业务场景权威手册检索（第 12 个工具，纯只读）
        register(
                new McpToolDefinition(
                        "mig_query_ui_guide",
                        "Web 界面操作指南与业务场景手册检索",
                        "GUIDE",
                        "界面操作指南",
                        McpToolDefinition.ACCESS_READ,
                        "专门用于回答同事“系统怎么用、某个业务场景点哪个按钮、打开什么弹窗/Tab、每个输入框填什么、遇到报错在哪排查”的权威 Web 界面操作手册检索工具。覆盖全站导航、数据源配置、代码字典、DDL 预备、可视化映射编辑器、智能选源器、迁前/迁后清洗 SQL、业务序列表、DAG 与批次执行、实时监控、脏数据与核验、Excel/审阅标旗、性能调优运维及常见排障。",
                        "纯只读界面操作指南检索",
                        McpSchemaBuilder.object()
                                .enumProp("topic", "按功能模块主题筛选（默认 all）", McpSchemaBuilder.list(
                                        "all", "navigation", "datasources", "dicts", "prepare_and_ddl",
                                        "mapping_editor", "smart_picker", "post_sql", "table_seq",
                                        "dag_and_batch", "monitor", "dirty_and_verify", "excel_and_review",
                                        "tuning_and_ops", "troubleshooting"
                                ), false)
                                .stringProp("keyword", "业务场景或控件关键词（如“1拆多表”、“联动本表”、“业务序列表”、“迁前清洗”、“分桶核验”、“X光”、“审阅标旗”等）", false)
                                .intProp("limit", "最多返回指南条数（默认 6，最大 15）", false)
                                .build(),
                        McpSchemaBuilder.example("topic", "mapping_editor", "keyword", "1拆多表", "limit", Integer.valueOf(6))
                ),
                (args, ip) -> handleQueryUiGuide(args)
        );

        // 8. CONTROLLED_WRITE: 新增或修改迁移项目（支持业务序列表配置及标记/取消忽略无需迁移的老表，禁止删除）
        register(
                new McpToolDefinition(
                        "mig_upsert_project",
                        "新增或修改迁移项目、业务序列表配置及忽略表清单（不含删除）",
                        "WRITE_CONFIG",
                        "安全配置写",
                        McpToolDefinition.ACCESS_CONTROLLED_WRITE,
                        "创建新迁移项目，或修改已有项目的名称/数据源/Schema/备注、配置项目级「业务序列表（tableSequence，用于 tableSeq() 发号）」，以及批量标记或取消标记老库「无需迁移（忽略）」表清单（ignoredTables / unignoreTables，可随时恢复，自动拒绝忽略已存在启用任务的表）。数据源用途约束：sourceDsId 须为 SOURCE 或 BOTH 用途，targetDsId 须为 TARGET 或 BOTH 用途。传 projectId 为修改，不传为新建。严禁删除项目。",
                        "仅允许新增与修改项目、业务序列表配置及忽略标记，严禁删除",
                        McpSchemaBuilder.object()
                                .stringProp("projectId", "可选；传入则更新已有项目（或仅维护业务序列表/忽略表清单），省略则新建项目", false)
                                .stringProp("name", "项目名称（新建必填，项目名全局唯一）", false)
                                .stringProp("projectCode", "项目编码（可选，新建留空自动生成）", false)
                                .stringProp("sourceDsId", "来源数据源 ID（新建必填，须为 SOURCE 或 BOTH 用途，可先用 mig_query_platform 查询）", false)
                                .stringProp("sourceSchema", "来源 Schema（新建必填）", false)
                                .stringProp("targetDsId", "目标数据源 ID（新建必填，须为 TARGET 或 BOTH 用途，可先用 mig_query_platform 查询）", false)
                                .stringProp("targetSchema", "目标 Schema（新建必填）", false)
                                .stringProp("remark", "项目备注说明（可选）", false)
                                .objectProp("tableSequence", "可选：项目级业务序列表配置 {enabled, schema?, tableName, codeColumn, valueColumn, prefixColumn?, lengthColumn?, valueMode?(LAST_USED|NEXT_VALUE), autoSync?, padWidth?}", false)
                                .stringArrayProp("ignoredTables", "标记为「无需迁移（忽略）」的老库表名列表（须传 projectId，可单次批量标记）", false)
                                .stringArrayProp("unignoreTables", "恢复为「待迁移」的老库表名列表（须传 projectId）", false)
                                .stringProp("ignoreReason", "标记忽略的原因说明（如：临时备份表/历史归档表）", false)
                                .build(),
                        McpSchemaBuilder.example("name", "示例账单迁移项目", "sourceDsId", "", "sourceSchema", "", "targetDsId", "", "targetSchema", "")
                ),
                (args, ip) -> handleUpsertProject(args)
        );

        // 8. CONTROLLED_WRITE: 新增或修改代码字典（禁止删除）
        register(
                new McpToolDefinition(
                        "mig_upsert_dict",
                        "新增或修改代码字典码表（不含删除）",
                        "WRITE_CONFIG",
                        "安全配置写",
                        McpToolDefinition.ACCESS_CONTROLLED_WRITE,
                        "创建或更新全局/项目级代码字典码表及对照项（用于字段 DICT 字典翻译）。支持通过 dictId 或已有 dictCode 幂等更新，items 支持对象数组 [{sourceVal,targetVal,remark}] 或简写 Map {\"0\":\"N\",\"1\":\"Y\"}。",
                        "仅允许新增与修改字典，严禁删除",
                        McpSchemaBuilder.object()
                                .stringProp("dictId", "已有字典 ID（可选，传入则更新）", false)
                                .stringProp("projectId", "可选；留空表示全局字典，传入表示项目私有字典", false)
                                .stringProp("dictCode", "字典编码（如 BILL_STATUS；若匹配到已有编码则自动更新）", false)
                                .stringProp("dictName", "字典中文名称（新建必填）", false)
                                .stringProp("remark", "字典说明（可选）", false)
                                .objectArrayProp("items", "字典对照数组 [{sourceVal, targetVal, remark}]", false)
                                .objectProp("mapping", "简写键值 Map，如 {\"0\":\"N\",\"1\":\"Y\"}（与 items 二选一）", false)
                                .build(),
                        McpSchemaBuilder.example("dictCode", "BILL_STATUS", "dictName", "票据状态字典", "mapping", McpSchemaBuilder.example("0", "INIT", "1", "ACTIVE"))
                ),
                (args, ip) -> handleUpsertDict(args)
        );

        // 10. CONTROLLED_WRITE: 新建映射任务（支持完整复杂 DSL + 智能自动补全常规字段 + 草稿强存，默认已启用）
        register(
                new McpToolDefinition(
                        "mig_create_mapping_job",
                        "新建表映射任务（支持联表/合表/拆表/$ctx/$tgt/postSqls/智能补全）",
                        "WRITE_CONFIG",
                        "安全配置写",
                        McpToolDefinition.ACCESS_CONTROLLED_WRITE,
                        "在指定项目下创建映射任务（默认 enabled=1 已启用，自动严格校验并生成快照 v1；若配置未就绪可显式传 forceSave=true 保存草稿版本）。完整支持 SINGLE/JOIN/UNION/CUSTOM_SQL、1:1/N:1/1:N/M:N、contextVars($ctx)、$tgt.<COL>、idMappingOutput、routeCondition、rowExplode、postSqls（迁前/迁后清洗 SQL）、dependsOn。强烈建议复杂宽表只显式填写特殊逻辑字段并设 autoFillRemainingFields=true，由服务端自动补全其余同名/相似列并挂非空兜底，极大节省 Token。",
                        "仅创建配置与快照，不执行真实迁移，严禁删除",
                        McpSchemaBuilder.object()
                                .stringProp("projectId", "所属迁移项目 ID（必填）", true)
                                .stringProp("jobName", "任务名称（必填，项目内不可重名）", true)
                                .stringProp("jobCode", "任务编码（选填，留空自动生成）", false)
                                .intProp("enabled", "启用状态：1=已启用（默认），0=停用", false)
                                .objectProp("dsl", "完整 MappingJobDsl 对象（至少含 source 与 targets；schema 留空自动补齐项目默认 Schema）", true)
                                .boolProp("autoFillRemainingFields", "自动智能补全未显式配置的目标表常规列（宽表推荐 true）", false)
                                .boolProp("defaultNullFallback", "配合 autoFillRemainingFields 自动给非空非主键列加 NULL_TO_DEFAULT（默认 true）", false)
                                .boolProp("confirmTruncate", "高危确认：若 DSL 中任意目标表配了 preCleanMode=\"TRUNCATE\"，必须显式传 true 才允许保存", false)
                                .boolProp("forceSave", "强制保存草稿版本（默认 false；设为 true 时允许在部分字段或公式尚未就绪时保存草稿）", false)
                                .boolProp("validateOnly", "仅校验并执行语义体检，不落库（默认 false）", false)
                                .stringProp("changeNote", "版本快照变更说明（选填）", false)
                                .build(),
                        McpSchemaBuilder.example("projectId", "", "jobName", "票据主子表拆分迁移", "autoFillRemainingFields", Boolean.TRUE, "dsl", Collections.emptyMap())
                ),
                (args, ip) -> handleCreateMappingJob(args)
        );

        // 11. CONTROLLED_WRITE: 修改已有映射任务（支持宽表局部 Patch、整包更新、批量启停、批量改配置、字段审阅消标、一键主表对照与历史快照回滚）
        register(
                new McpToolDefinition(
                        "mig_update_mapping_job",
                        "修改映射任务（局部 Patch / 整包 / 批量启停 / 批量改配置 / 审阅消标 / 开启主表对照 / 快照回滚）",
                        "WRITE_CONFIG",
                        "安全配置写",
                        McpToolDefinition.ACCESS_CONTROLLED_WRITE,
                        "修改已有映射任务配置或执行受控批量运维操作（均生成审计与版本快照）：1) 局部 patch（含 postSqls 增删改）；2) 整包 dsl 替换（支持 forceSave=true 强存草稿）；3) 批量启停（projectId + jobIds/jobCodes + enabled）；4) 批量改配置（projectId + jobIds/jobCodes + batchConfig，TRUNCATE 须 confirmTruncate=true）；5) 字段审阅消标/批注（resolveFieldReviews）；6) 一键开启主表对照（enableIdMapping）；7) 回滚历史快照（rollbackSnapshotId / rollbackToVersion）。上述模式彼此互斥。",
                        "仅修改配置、批量启停、审阅标旗、开启主表对照或回滚，不执行真实迁移，严禁删除",
                        McpSchemaBuilder.object()
                                .stringProp("jobId", "目标任务 ID（单任务操作时与 projectId+jobCode 二选一）", false)
                                .stringProp("projectId", "项目 ID（按 jobCode 查找、批量启停或批量改配置时必填）", false)
                                .stringProp("jobCode", "任务编码（单任务操作可替代 jobId）", false)
                                .stringArrayProp("jobIds", "批量启停或 batchConfig 时的任务 ID 列表（配合 projectId 使用）", false)
                                .stringArrayProp("jobCodes", "批量启停或 batchConfig 时的任务编码列表（配合 projectId 使用，可替代 jobIds）", false)
                                .intProp("enabled", "批量启停目标状态：1=批量启用，0=批量停用（与 jobIds/jobCodes 配合使用）", false)
                                .objectProp("batchConfig", "批量改配置对象（配合 projectId + jobIds/jobCodes 使用）：{writeMode?, preCleanMode?, batchSize?, fetchSize?, parallelShards?, maxDirtyRows?, maxDirtyRatio?, whereClause?, clearWhereClause?, onExceedLen?}", false)
                                .objectProp("resolveFieldReviews", "单任务字段审阅消标/批注对象：{targetTable?, targetCols:[...], reviewStatus?(CONFIRMED|PENDING|AI_DRAFT), remark?, keepExistingRemark?} 或 {items:[{targetTable?, targetIdx?, targetCol?, rowIdx?, reviewStatus?, remark?, keepExistingRemark?}]}", false)
                                .objectProp("enableIdMapping", "一键为当前主表任务开启跨任务主键对照：{domain?, oldKeyExpr?, newKeyExpr?, targetTable?, trimOldKey?, triggeredByJobName?}", false)
                                .objectProp("patch", "局部增量补丁：可含 jobName / enabled / dependsOn / addDependsOn / removeDependsOn / source / runtimePolicy / upsertContextVars / removeContextVars / idMappingOutput / upsertTargets（含 postSqls）/ removeTargets / upsertFieldMappings / removeFieldMappings / upsertPostSqls / removePostSqls", false)
                                .objectProp("dsl", "可选：直接整包替换的完整 MappingJobDsl（与 patch / rollback / batchConfig / resolveFieldReviews / enableIdMapping 互斥）", false)
                                .stringProp("rollbackSnapshotId", "一键回滚至指定历史快照 ID（与其他修改模式互斥）", false)
                                .intProp("rollbackToVersion", "一键回滚至指定历史版本号（可替代 rollbackSnapshotId）", false)
                                .intProp("expectedVersion", "可选乐观锁版本号：若当前任务版本不等于此值则拒绝覆盖（防并发冲突）", false)
                                .boolProp("confirmTruncate", "高危确认：若修改后或 batchConfig 含 preCleanMode=\"TRUNCATE\"，必须显式传 true 才允许保存", false)
                                .boolProp("forceSave", "强制保存草稿版本（默认 false；设为 true 时允许在部分字段或公式尚未就绪时保存草稿）", false)
                                .boolProp("autoFillRemainingFields", "更新后自动补全未映射常规列（默认 false）", false)
                                .boolProp("defaultNullFallback", "配合 autoFillRemainingFields（默认 true）", false)
                                .boolProp("validateOnly", "仅校验预览，不落库（默认 false）", false)
                                .stringProp("changeNote", "版本快照变更说明（选填）", false)
                                .build(),
                        McpSchemaBuilder.example("jobId", "", "patch", McpSchemaBuilder.example("upsertContextVars", Collections.singletonList(McpSchemaBuilder.example("name", "newId", "expr", "snowflake()"))), "changeNote", "补充共享雪花主键变量")
                ),
                (args, ip) -> handleUpdateMappingJob(args)
        );

        // 12. CONTROLLED_WRITE: 整库批量生成 1:1 映射任务（单事务批插 + 智能字段匹配 + 支持未匹配表停用骨架）
        register(
                new McpToolDefinition(
                        "mig_batch_generate_jobs",
                        "整库批量生成 1:1 映射任务（支持高置信度筛选与停用骨架任务）",
                        "WRITE_CONFIG",
                        "安全配置写",
                        McpToolDefinition.ACCESS_CONTROLLED_WRITE,
                        "单事务批量创建多张表的 1:1 映射任务并生成初始快照 v1（自动智能字段匹配与非空列 NULL_TO_DEFAULT 兜底，默认 enabled=1 且 preCleanMode=NONE）。支持传 items 显式指定表对 [{sourceTable, targetTable?, jobName?}]（targetTable 留空时自动创建停用骨架任务），或设 autoSelectMatched=true 按 minMatchScore 自动筛选高置信度匹配表（可同步设 createSkeletonForUnmatched=true 为未匹配表自动生成停用骨架任务）。返回 emptyFieldCount 与 noTargetCount。",
                        "仅批量创建 1:1 映射配置与骨架快照，不执行真实迁移，严禁删除",
                        McpSchemaBuilder.object()
                                .stringProp("projectId", "所属迁移项目 ID（必填）", true)
                                .objectArrayProp("items", "显式指定待生成的表对 [{sourceTable, targetTable?, jobName?}]（targetTable 留空创建停用骨架，单次最多 500 张）", false)
                                .boolProp("autoSelectMatched", "未传 items 时，是否自动从 batchPreview 选取未映射且未忽略的高置信度匹配表（默认 false）", false)
                                .boolProp("createSkeletonForUnmatched", "配合 autoSelectMatched=true 时，是否将未匹配到目标表的老库表自动生成停用骨架任务（默认 false）", false)
                                .intProp("minMatchScore", "配合 autoSelectMatched=true 的最低置信度分（默认 90，范围 50~100）", false)
                                .stringProp("keyword", "配合 autoSelectMatched=true 的源表模糊过滤关键字", false)
                                .stringArrayProp("excludeTables", "配合 autoSelectMatched=true 时排除的源表名列表", false)
                                .intProp("limit", "配合 autoSelectMatched=true 时单次最多生成任务数（默认 100，最大 500）", false)
                                .enumProp("writeMode", "写入模式（默认 AUTO）", McpSchemaBuilder.list("AUTO", "COPY", "JDBC_BATCH", "UPSERT", "SKIP_DUPLICATE"), false)
                                .enumProp("preCleanMode", "迁前清理模式（默认 NONE；设为 TRUNCATE 须同步传 confirmTruncate=true）", McpSchemaBuilder.list("NONE", "TRUNCATE"), false)
                                .boolProp("confirmTruncate", "高危确认：当 preCleanMode=\"TRUNCATE\" 时必须显式传 true 才允许落库", false)
                                .intProp("batchSize", "单批写入行数（默认 5000，范围 100~50000）", false)
                                .boolProp("defaultNullFallback", "是否为非空非主键目标列自动加 NULL_TO_DEFAULT（默认 true）", false)
                                .boolProp("validateOnly", "仅预览即将批量生成的表清单，不落库（默认 false）", false)
                                .build(),
                        McpSchemaBuilder.example("projectId", "", "autoSelectMatched", Boolean.TRUE, "minMatchScore", Integer.valueOf(90), "validateOnly", Boolean.TRUE)
                ),
                (args, ip) -> handleBatchGenerateJobs(args)
        );
    }

    private void register(McpToolDefinition def, ToolHandler handler) {
        definitions.put(def.getName(), def);
        handlers.put(def.getName(), handler);
    }

    // ==================== 1. mig_query_platform ====================

    private Map<String, Object> handleQueryPlatform(Map<String, Object> args) {
        List<String> sections = getStringList(args, "sections");
        if (sections.isEmpty()) {
            sections = Arrays.asList("overview", "datasources");
        }
        String keyword = getString(args, "keyword");
        String guideTopic = getString(args, "guideTopic");
        Map<String, Object> out = new LinkedHashMap<String, Object>();

        for (String sec : sections) {
            String key = sec.trim().toLowerCase(Locale.ROOT);
            if ("overview".equals(key)) {
                Map<String, Object> ov = new LinkedHashMap<String, Object>();
                ov.put("appName", "DB Migrator 异构数据库可视化迁移平台");
                ov.put("javaVersion", System.getProperty("java.version"));
                ov.put("workDir", workDirManager.getWorkDir().toAbsolutePath().toString());
                ov.put("datasourceCount", Integer.valueOf(datasourceService.listAll().size()));
                ov.put("projectCount", Integer.valueOf(projectService.listAll().size()));
                ov.put("dialectCount", Integer.valueOf(dialectRegistry.listDescriptors().size()));
                ov.put("safetyPolicy", "MCP 开放全域查询、只读预览/内存试跑与配置新增修改；严格禁止删除与触发真实迁移执行");
                out.put("overview", ov);
            } else if ("datasources".equals(key)) {
                List<MigDatasource> dsList = datasourceService.listAll();
                List<Map<String, Object>> items = new ArrayList<Map<String, Object>>();
                for (MigDatasource ds : dsList) {
                    if (!matchesFuzzy(keyword, ds.getName(), ds.getDbType(), ds.getDefaultSchema(), ds.getRole())) {
                        continue;
                    }
                    Map<String, Object> m = new LinkedHashMap<String, Object>();
                    m.put("id", String.valueOf(ds.getId()));
                    m.put("name", ds.getName());
                    m.put("dbType", ds.getDbType());
                    m.put("role", ds.getRole());
                    m.put("defaultSchema", ds.getDefaultSchema());
                    m.put("jdbcUrl", maskJdbcUrlCredentials(ds.getJdbcUrl()));
                    m.put("username", ds.getUsername());
                    m.put("lastTestStatus", ds.getLastTestStatus());
                    items.add(m);
                }
                out.put("datasources", items);
            } else if ("drivers".equals(key)) {
                Map<String, Object> drv = new LinkedHashMap<String, Object>();
                drv.put("dialects", dialectRegistry.listDescriptors());
                drv.put("externalDrivers", driverLoader.listExternalDrivers());
                out.put("drivers", drv);
            } else if ("metastore".equals(key)) {
                out.put("metastore", sanitizeSensitiveKeys(objectMapper.convertValue(metaStoreService.getStatus(), Object.class)));
            } else if ("tuning".equals(key)) {
                out.put("tuning", buildTuningViewSnapshot());
            } else if ("pools".equals(key)) {
                out.put("pools", buildConnectionPoolsSnapshot(keyword));
            } else if ("backups".equals(key)) {
                out.put("backups", buildBackupsSnapshot());
            } else if ("dslguide".equals(key) || "guide".equals(key)) {
                out.put("dslGuide", knowledgeProvider.getDslGuide(guideTopic));
            } else if ("uiguide".equals(key)) {
                String uiTopic = getString(args, "uiTopic");
                if (uiTopic.isEmpty()) uiTopic = !guideTopic.isEmpty() ? guideTopic : "all";
                int limit = clamp(getInt(args, "limit", 6), 1, 15);
                out.put("uiGuide", uiPlaybookProvider.queryPlaybook(uiTopic, keyword, limit));
            }
        }
        return out;
    }

    private Map<String, Object> handleQueryUiGuide(Map<String, Object> args) {
        String topic = getString(args, "topic");
        if (topic.isEmpty()) {
            topic = "all";
        }
        String keyword = getString(args, "keyword");
        int limit = clamp(getInt(args, "limit", 6), 1, 15);
        return uiPlaybookProvider.queryPlaybook(topic, keyword, limit);
    }

    private Map<String, Object> buildTuningViewSnapshot() {
        EngineTuningService.EngineTuningView tv = engineTuningService.getTuningView();
        Map<String, Object> tuning = new LinkedHashMap<String, Object>();
        tuning.put("current", tv.getCurrent());
        tuning.put("customized", Boolean.valueOf(tv.isCustomized()));
        tuning.put("activeBatchRunning", Boolean.valueOf(tv.isActiveBatchRunning()));

        Map<String, Object> hostInfo = new LinkedHashMap<String, Object>();
        hostInfo.put("detectedCpuCores", Integer.valueOf(tv.getDetectedCpuCores()));
        hostInfo.put("detectedJvmMaxHeapMb", Long.valueOf(tv.getDetectedJvmMaxHeapMb()));
        hostInfo.put("detectedOsName", tv.getDetectedOsName());
        hostInfo.put("recommended8c32gJvmArgs", tv.getRecommended8c32gJvmArgs());
        hostInfo.put("recommendedWindowsJvmArgs", tv.getRecommendedWindowsJvmArgs());
        tuning.put("hostInfo", hostInfo);

        List<Map<String, Object>> presets = new ArrayList<Map<String, Object>>();
        if (tv.getPresets() != null) {
            for (EngineTuningService.EngineTuningPreset p : tv.getPresets()) {
                if (p == null) continue;
                Map<String, Object> pm = new LinkedHashMap<String, Object>();
                pm.put("code", p.getCode());
                pm.put("name", p.getName());
                pm.put("tag", p.getTag());
                pm.put("description", p.getDescription());
                pm.put("config", p.getConfig());
                presets.add(pm);
            }
        }
        tuning.put("presets", presets);
        return tuning;
    }

    private Map<String, Object> buildConnectionPoolsSnapshot(String keyword) {
        MetaStoreConfig ms = controlDs.getCurrentConfig();
        HikariDataSource ctrlHikari = controlDs.getActivePool();
        DynamicDataSourceManager.PoolRuntimeStats ctrlStats =
                DynamicDataSourceManager.extractPoolStats(null, ctrlHikari, false, false);

        Map<String, Object> ctrlItem = toPoolStatsMap(ctrlStats);
        ctrlItem.put("kind", "CONTROL_PLANE");
        ctrlItem.put("name", "系统管控库");
        ctrlItem.put("role", "CONTROL_PLANE");
        ctrlItem.put("dbType", ms != null && ms.getDbType() != null ? ms.getDbType() : "H2");
        ctrlItem.put("schema", ms != null ? safeStr(ms.getSchema()) : "");
        ctrlItem.put("storageType", ms != null ? safeStr(ms.getStorageType()) : "EMBEDDED_H2");

        Map<Long, DynamicDataSourceManager.PoolRuntimeStats> dynMap = dsManager.snapshotPools();
        List<MigDatasource> allDs = datasourceService.listAll();
        int defaultDynMax = dsManager.getConfiguredDynamicMaxPoolSize();

        List<Map<String, Object>> dsItems = new ArrayList<Map<String, Object>>();
        int active = ctrlStats.getActiveConnections();
        int idle = ctrlStats.getIdleConnections();
        int total = ctrlStats.getTotalConnections();
        int max = ctrlStats.getMaxPoolSize();
        int awaiting = ctrlStats.getThreadsAwaitingConnection();
        int activeDynamicCount = 0;

        if (allDs != null) {
            for (MigDatasource ds : allDs) {
                if (ds == null || ds.getId() == null) continue;
                DynamicDataSourceManager.PoolRuntimeStats s = dynMap.get(ds.getId());
                Map<String, Object> item;
                if (s != null && s.isInitialized()) {
                    activeDynamicCount++;
                    active += s.getActiveConnections();
                    idle += s.getIdleConnections();
                    total += s.getTotalConnections();
                    max += s.getMaxPoolSize();
                    awaiting += s.getThreadsAwaitingConnection();
                    item = toPoolStatsMap(s);
                } else {
                    DynamicDataSourceManager.PoolRuntimeStats idleStub = new DynamicDataSourceManager.PoolRuntimeStats();
                    idleStub.setDatasourceId(ds.getId());
                    idleStub.setInitialized(false);
                    idleStub.setMaxPoolSize(defaultDynMax);
                    idleStub.setSshEnabled(dsManager.isSshTunnelEnabled(ds));
                    idleStub.setSshAlive(false);
                    item = toPoolStatsMap(idleStub);
                }
                if (!matchesFuzzy(keyword, ds.getName(), ds.getDbType(), ds.getDefaultSchema(), ds.getRole(), ds.getHost())) {
                    continue;
                }
                item.put("kind", "DATASOURCE");
                item.put("datasourceId", String.valueOf(ds.getId()));
                item.put("name", ds.getName());
                item.put("role", ds.getRole());
                item.put("dbType", ds.getDbType());
                item.put("host", ds.getHost());
                item.put("port", ds.getPort());
                item.put("schema", ds.getDefaultSchema());
                dsItems.add(item);
            }
        }

        Collections.sort(dsItems, new Comparator<Map<String, Object>>() {
            @Override
            public int compare(Map<String, Object> a, Map<String, Object> b) {
                boolean initA = Boolean.TRUE.equals(a.get("initialized"));
                boolean initB = Boolean.TRUE.equals(b.get("initialized"));
                if (initA != initB) return initA ? -1 : 1;
                int waitCmp = Integer.compare(mapIntVal(b.get("threadsAwaitingConnection")), mapIntVal(a.get("threadsAwaitingConnection")));
                if (waitCmp != 0) return waitCmp;
                int actCmp = Integer.compare(mapIntVal(b.get("activeConnections")), mapIntVal(a.get("activeConnections")));
                if (actCmp != 0) return actCmp;
                return Integer.compare(mapIntVal(b.get("totalConnections")), mapIntVal(a.get("totalConnections")));
            }
        });

        Map<String, Object> summary = new LinkedHashMap<String, Object>();
        summary.put("poolCount", Integer.valueOf((ctrlStats.isInitialized() ? 1 : 0) + activeDynamicCount));
        summary.put("dynamicPoolCount", Integer.valueOf(activeDynamicCount));
        summary.put("configuredDatasourceCount", Integer.valueOf(allDs != null ? allDs.size() : 0));
        summary.put("activeConnections", Integer.valueOf(active));
        summary.put("idleConnections", Integer.valueOf(idle));
        summary.put("totalConnections", Integer.valueOf(total));
        summary.put("maxPoolSize", Integer.valueOf(max));
        summary.put("threadsAwaitingConnection", Integer.valueOf(awaiting));

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("capturedAt", Long.valueOf(System.currentTimeMillis()));
        out.put("summary", summary);
        out.put("controlPlane", ctrlItem);
        out.put("datasources", dsItems);
        return out;
    }

    private static Map<String, Object> toPoolStatsMap(DynamicDataSourceManager.PoolRuntimeStats s) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("initialized", Boolean.valueOf(s.isInitialized()));
        if (!isBlank(s.getPoolName())) m.put("poolName", s.getPoolName());
        m.put("activeConnections", Integer.valueOf(s.getActiveConnections()));
        m.put("idleConnections", Integer.valueOf(s.getIdleConnections()));
        m.put("totalConnections", Integer.valueOf(s.getTotalConnections()));
        m.put("maxPoolSize", Integer.valueOf(s.getMaxPoolSize()));
        m.put("minIdle", Integer.valueOf(s.getMinIdle()));
        m.put("threadsAwaitingConnection", Integer.valueOf(s.getThreadsAwaitingConnection()));
        m.put("sshEnabled", Boolean.valueOf(s.isSshEnabled()));
        m.put("sshAlive", Boolean.valueOf(s.isSshAlive()));
        return m;
    }

    private static int mapIntVal(Object o) {
        return o instanceof Number ? ((Number) o).intValue() : 0;
    }

    private Map<String, Object> buildBackupsSnapshot() {
        MetaBackupService.BackupOverviewVo ov = metaBackupService.getOverview();
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        MetaBackupService.BackupConfig cfg = ov.getConfig();
        if (cfg != null) {
            Map<String, Object> safeCfg = new LinkedHashMap<String, Object>();
            safeCfg.put("enabled", Boolean.valueOf(cfg.isEnabled()));
            safeCfg.put("intervalMinutes", Integer.valueOf(cfg.getIntervalMinutes()));
            safeCfg.put("maxRetainCount", Integer.valueOf(cfg.getMaxRetainCount()));
            safeCfg.put("backupOnChange", Boolean.valueOf(cfg.isBackupOnChange()));
            safeCfg.put("changeDebounceSeconds", Integer.valueOf(cfg.getChangeDebounceSeconds()));
            if (!isBlank(cfg.getUpdatedAt())) safeCfg.put("updatedAt", cfg.getUpdatedAt());
            safeCfg.put("customDirConfigured", Boolean.valueOf(!isBlank(cfg.getBackupDir())));
            out.put("policy", safeCfg);
        }
        out.put("backupCount", Integer.valueOf(ov.getBackupCount()));
        out.put("totalSizeBytes", Long.valueOf(ov.getTotalSizeBytes()));
        out.put("lastRunTime", ov.getLastRunTime());
        out.put("lastRunStatus", ov.getLastRunStatus());
        out.put("lastRunMessage", ov.getLastRunMessage());
        out.put("lastBackupId", ov.getLastBackupId());
        out.put("coreTables", ov.getCoreTables());

        List<Map<String, Object>> recent = new ArrayList<Map<String, Object>>();
        if (ov.getBackups() != null) {
            int cap = Math.min(ov.getBackups().size(), MAX_RECENT_BACKUPS);
            for (int i = 0; i < cap; i++) {
                MetaBackupService.BackupRecordVo rec = ov.getBackups().get(i);
                if (rec == null) continue;
                Map<String, Object> rm = new LinkedHashMap<String, Object>();
                rm.put("backupId", rec.getBackupId());
                rm.put("createdAt", rec.getCreatedAt());
                rm.put("trigger", rec.getTrigger());
                rm.put("reason", rec.getReason());
                rm.put("sourceDbType", rec.getSourceDbType());
                rm.put("sourceSchema", rec.getSourceSchema());
                rm.put("fileSizeBytes", Long.valueOf(rec.getFileSizeBytes()));
                rm.put("summary", rec.getSummary());
                recent.add(rm);
            }
        }
        out.put("returnedCount", Integer.valueOf(recent.size()));
        if (ov.getBackups() != null && ov.getBackups().size() > MAX_RECENT_BACKUPS) {
            out.put("truncated", Boolean.TRUE);
        }
        out.put("recentBackups", recent);
        return out;
    }

    // ==================== 2. mig_inspect_metadata ====================

    private Map<String, Object> handleInspectMetadata(Map<String, Object> args) {
        String action = getString(args, "action").toLowerCase(Locale.ROOT);
        Long projectId = getLong(args, "projectId");
        String side = getString(args, "side").toLowerCase(Locale.ROOT);
        Long dsId = getLong(args, "datasourceId");
        String schema = getString(args, "schema");
        String keyword = getString(args, "keyword");
        List<String> tables = getStringList(args, "tables");
        if (tables.isEmpty()) {
            String singleTbl = getString(args, "table");
            if (!singleTbl.isEmpty()) tables = Collections.singletonList(singleTbl);
        }
        List<String> sourceTables = getStringList(args, "sourceTables");
        List<String> targetTables = getStringList(args, "targetTables");
        int limit = clamp(getInt(args, "limit", 50), 1, 200);
        boolean compact = getBool(args, "compact", true);
        boolean refresh = getBool(args, "refresh", false);

        if (action.isEmpty()) {
            if (!tables.isEmpty() || !sourceTables.isEmpty() || !targetTables.isEmpty()) {
                action = "columns";
            } else if (!schema.isEmpty() || projectId != null) {
                action = "tables";
            } else {
                action = "schemas";
            }
        }

        // 双端快捷模式：传 projectId + side="both" 并行拿齐老库与新库元数据
        if (projectId != null && "both".equals(side)) {
            final MigProject project = projectService.getById(projectId);
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("projectId", String.valueOf(project.getId()));
            out.put("projectName", project.getName());
            if ("columns".equals(action)) {
                final List<String> srcReq = !sourceTables.isEmpty() ? sourceTables : tables;
                final List<String> tgtReq = !targetTables.isEmpty() ? targetTables : tables;
                if (srcReq.isEmpty() && tgtReq.isEmpty()) {
                    throw new McpToolRecoveryException("MCP_ARG_REQUIRED",
                            "side=\"both\" 且 action=\"columns\" 时请传 sourceTables 和/或 targetTables（或 tables）",
                            McpSchemaBuilder.example("example", McpSchemaBuilder.example(
                                    "projectId", String.valueOf(project.getId()),
                                    "side", "both",
                                    "sourceTables", Collections.singletonList("OLD_TABLE"),
                                    "targetTables", Collections.singletonList("NEW_TABLE")
                            )));
                }
                Future<Map<String, Object>> fSrc = !srcReq.isEmpty()
                        ? parallelMetaPool.submit(new Callable<Map<String, Object>>() {
                            @Override
                            public Map<String, Object> call() {
                                return inspectColumnsPayload(project.getSourceDsId(), project.getSourceSchema(), srcReq, compact, refresh);
                            }
                        }) : null;
                Future<Map<String, Object>> fTgt = !tgtReq.isEmpty()
                        ? parallelMetaPool.submit(new Callable<Map<String, Object>>() {
                            @Override
                            public Map<String, Object> call() {
                                return inspectColumnsPayload(project.getTargetDsId(), project.getTargetSchema(), tgtReq, compact, refresh);
                            }
                        }) : null;
                if (fSrc != null) out.put("source", unwrapFuture(fSrc));
                if (fTgt != null) out.put("target", unwrapFuture(fTgt));
                return out;
            }
            Future<Map<String, Object>> fSrc = parallelMetaPool.submit(new Callable<Map<String, Object>>() {
                @Override
                public Map<String, Object> call() {
                    return listTablesPayload(project.getSourceDsId(), project.getSourceSchema(), keyword, limit, refresh);
                }
            });
            Future<Map<String, Object>> fTgt = parallelMetaPool.submit(new Callable<Map<String, Object>>() {
                @Override
                public Map<String, Object> call() {
                    return listTablesPayload(project.getTargetDsId(), project.getTargetSchema(), keyword, limit, refresh);
                }
            });
            out.put("source", unwrapFuture(fSrc));
            out.put("target", unwrapFuture(fTgt));
            return out;
        }

        // 解析单端 datasourceId + schema
        if (projectId != null) {
            MigProject project = projectService.getById(projectId);
            boolean useTarget = "target".equals(side);
            if (dsId == null) {
                dsId = useTarget ? project.getTargetDsId() : project.getSourceDsId();
            }
            if (schema.isEmpty()) {
                schema = useTarget ? safeStr(project.getTargetSchema()) : safeStr(project.getSourceSchema());
            }
        }
        if (dsId == null) {
            throw new McpToolRecoveryException("MCP_ARG_REQUIRED",
                    "请提供 projectId（推荐）或 datasourceId",
                    buildDatasourceIdRecoveryHint());
        }

        if ("schemas".equals(action)) {
            List<String> schemas = metadataService.listSchemas(dsId, refresh);
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("datasourceId", String.valueOf(dsId));
            out.put("total", Integer.valueOf(schemas.size()));
            out.put("schemas", schemas);
            return out;
        }
        if ("tables".equals(action)) {
            return listTablesPayload(dsId, schema.isEmpty() ? null : schema, keyword, limit, refresh);
        }
        if ("columns".equals(action)) {
            List<String> reqTables = !tables.isEmpty() ? tables : ("target".equals(side) ? targetTables : sourceTables);
            if (reqTables.isEmpty()) {
                throw new McpToolRecoveryException("MCP_ARG_REQUIRED",
                        "action=\"columns\" 必须提供 tables 数组",
                        McpSchemaBuilder.example("hint", "请先调 mig_inspect_metadata(action=\"tables\") 查询表名"));
            }
            return inspectColumnsPayload(dsId, schema.isEmpty() ? null : schema, reqTables, compact, refresh);
        }
        throw new McpToolRecoveryException("MCP_ARG_INVALID", "不支持的 action: " + action + "，合法值为 schemas / tables / columns", null);
    }

    private Map<String, Object> listTablesPayload(Long dsId, String schema, String keyword, int limit, boolean refresh) {
        List<TableSummary> all = metadataService.listTables(dsId, schema, refresh);
        List<Map<String, Object>> matched = new ArrayList<Map<String, Object>>();
        int totalMatched = 0;
        for (TableSummary t : all) {
            if (!matchesFuzzy(keyword, t.getTableName(), t.getComment())) {
                continue;
            }
            totalMatched++;
            if (matched.size() < limit) {
                Map<String, Object> item = new LinkedHashMap<String, Object>();
                item.put("table", t.getTableName());
                if (t.getComment() != null && !t.getComment().trim().isEmpty()) {
                    item.put("comment", t.getComment().trim());
                }
                if (t.getEstimatedRows() != null && t.getEstimatedRows().longValue() >= 0) {
                    item.put("rows", t.getEstimatedRows());
                }
                matched.add(item);
            }
        }
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("datasourceId", String.valueOf(dsId));
        out.put("schema", schema);
        out.put("totalInSchema", Integer.valueOf(all.size()));
        out.put("matchedTotal", Integer.valueOf(totalMatched));
        out.put("returned", Integer.valueOf(matched.size()));
        if (totalMatched > matched.size()) {
            out.put("hasMore", Boolean.TRUE);
            out.put("hint", "结果已截断，请传 keyword 模糊筛选（如 tebillinfo 匹配 te_bill_info）或调大 limit");
        }
        out.put("tables", matched);
        return out;
    }

    private Map<String, Object> inspectColumnsPayload(Long dsId, String schema, List<String> tables,
                                                      boolean compact, boolean refresh) {
        List<String> dedup = new ArrayList<String>(new LinkedHashSet<String>(tables));
        if (dedup.size() > MAX_INSPECT_TABLES_PER_CALL) {
            dedup = dedup.subList(0, MAX_INSPECT_TABLES_PER_CALL);
        }
        Map<String, TableMeta> metaMap = metadataService.inspectTablesBatch(dsId, schema, dedup, refresh);
        List<Map<String, Object>> tableViews = new ArrayList<Map<String, Object>>();
        List<String> notFound = new ArrayList<String>();
        for (String reqName : dedup) {
            TableMeta tm = findTableMetaIgnoreCase(metaMap, reqName);
            if (tm == null || tm.getColumns() == null || tm.getColumns().isEmpty()) {
                notFound.add(reqName);
                continue;
            }
            Map<String, Object> tv = new LinkedHashMap<String, Object>();
            tv.put("table", tm.getTableName());
            if (tm.getComment() != null && !tm.getComment().trim().isEmpty()) {
                tv.put("comment", tm.getComment().trim());
            }
            if (tm.getPrimaryKeys() != null && !tm.getPrimaryKeys().isEmpty()) {
                tv.put("primaryKeys", tm.getPrimaryKeys());
            }
            List<ColumnMeta> cols = tm.getColumns() != null ? tm.getColumns() : Collections.<ColumnMeta>emptyList();
            tv.put("columnCount", Integer.valueOf(cols.size()));
            List<Object> colViews = new ArrayList<Object>(cols.size());
            for (ColumnMeta c : cols) {
                if (compact) {
                    Map<String, Object> cm = new LinkedHashMap<String, Object>();
                    cm.put("col", c.getName());
                    cm.put("type", formatCompactType(c));
                    if (c.isPrimaryKey()) cm.put("pk", Boolean.TRUE);
                    if (!c.isNullable()) cm.put("nn", Boolean.TRUE);
                    if (c.getComment() != null && !c.getComment().trim().isEmpty()) {
                        cm.put("comment", c.getComment().trim());
                    }
                    colViews.add(cm);
                } else {
                    colViews.add(c);
                }
            }
            tv.put("columns", colViews);
            tableViews.add(tv);
        }
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("datasourceId", String.valueOf(dsId));
        out.put("schema", schema);
        out.put("tables", tableViews);
        if (!notFound.isEmpty()) {
            out.put("notFoundTables", notFound);
        }
        return out;
    }

    // ==================== 3. mig_query_projects_and_dicts ====================

    private Map<String, Object> handleQueryProjectsAndDicts(Map<String, Object> args) {
        String scope = getString(args, "scope").toLowerCase(Locale.ROOT);
        Long projectId = getLong(args, "projectId");
        String keyword = getString(args, "keyword");
        int page = Math.max(1, getInt(args, "page", 1));
        int pageSize = clamp(getInt(args, "pageSize", 30), 1, 100);
        if (scope.isEmpty()) {
            scope = projectId != null ? "projectdetail" : "projects";
        }

        if ("projects".equals(scope)) {
            List<MigProject> all = projectService.listAll();
            Map<Long, MigDatasource> dsById = indexDatasources();
            List<Map<String, Object>> filtered = new ArrayList<Map<String, Object>>();
            for (MigProject p : all) {
                if (!matchesFuzzy(keyword, p.getName(), p.getProjectCode(), p.getSourceSchema(), p.getTargetSchema(), p.getRemark())) {
                    continue;
                }
                filtered.add(toProjectSummary(p, dsById));
            }
            return paginateList("projects", filtered, page, pageSize);
        }

        if ("projectdetail".equals(scope)) {
            requireNotNull(projectId, "scope=\"projectDetail\" 必须提供 projectId");
            MigProject p = projectService.getById(projectId);
            Map<Long, MigDatasource> dsById = indexDatasources();
            Map<String, Object> out = toProjectSummary(p, dsById);
            List<MigMappingJob> jobs = mappingJobService.listSummaryByProject(projectId);
            int enabledCnt = 0;
            for (MigMappingJob j : jobs) {
                if (j.getEnabled() != null && j.getEnabled().intValue() == 1) enabledCnt++;
            }
            out.put("jobCount", Integer.valueOf(jobs.size()));
            out.put("enabledJobCount", Integer.valueOf(enabledCnt));
            out.put("idMappingDomains", mappingJobService.listIdMappingDomains(projectId));
            out.put("tableSequence", toTableSequenceSummary(tableSequenceService.getConfig(projectId)));
            return out;
        }

        if ("tablesequence".equals(scope)) {
            requireNotNull(projectId, "scope=\"tableSequence\" 必须提供 projectId");
            TableSequenceConfig cfg = tableSequenceService.getConfig(projectId);
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("projectId", String.valueOf(projectId));
            out.put("config", cfg);
            if (cfg != null && !isBlank(cfg.getTableName()) && !isBlank(cfg.getCodeColumn()) && !isBlank(cfg.getValueColumn())) {
                try {
                    TableSequenceConfig.TableSequencePreviewRes prev = tableSequenceService.previewEntries(projectId, null);
                    Map<String, Object> prevMap = new LinkedHashMap<String, Object>();
                    prevMap.put("valid", Boolean.valueOf(prev.isValid()));
                    prevMap.put("message", prev.getMessage());
                    prevMap.put("resolvedSchema", prev.getResolvedSchema());
                    prevMap.put("tableName", prev.getTableName());
                    prevMap.put("valueMode", prev.getValueMode());
                    prevMap.put("totalCount", Integer.valueOf(prev.getTotalCount()));
                    if (prev.getInvalidRowCount() > 0) {
                        prevMap.put("invalidRowCount", Integer.valueOf(prev.getInvalidRowCount()));
                    }
                    List<TableSequenceConfig.TableSequenceEntry> entries = prev.getEntries() != null
                            ? prev.getEntries() : Collections.<TableSequenceConfig.TableSequenceEntry>emptyList();
                    boolean truncated = prev.isTruncated() || entries.size() > MAX_TABLE_SEQ_PREVIEW_ENTRIES;
                    List<TableSequenceConfig.TableSequenceEntry> slice = entries.size() > MAX_TABLE_SEQ_PREVIEW_ENTRIES
                            ? entries.subList(0, MAX_TABLE_SEQ_PREVIEW_ENTRIES) : entries;
                    prevMap.put("returnedEntryCount", Integer.valueOf(slice.size()));
                    prevMap.put("truncated", Boolean.valueOf(truncated));
                    prevMap.put("entries", slice);
                    out.put("preview", prevMap);
                } catch (Exception ex) {
                    Map<String, Object> prevErr = new LinkedHashMap<String, Object>();
                    prevErr.put("valid", Boolean.FALSE);
                    prevErr.put("message", "只读预览序列表失败: " + ex.getMessage());
                    out.put("preview", prevErr);
                }
            } else {
                out.put("preview", null);
                out.put("tip", "项目尚未配置业务序列表，可通过 mig_upsert_project(projectId=\"" + projectId
                        + "\", tableSequence={enabled:true, tableName:..., codeColumn:..., valueColumn:...}) 启用配置。");
            }
            return out;
        }

        if ("fieldreviews".equals(scope)) {
            requireNotNull(projectId, "scope=\"fieldReviews\" 必须提供 projectId");
            Long filterJobId = getLong(args, "jobId");
            String reviewStatus = getString(args, "reviewStatus").toLowerCase(Locale.ROOT);
            boolean onlyWithRemark = getBool(args, "onlyWithRemark", false);
            String svcScope;
            if ("pending".equals(reviewStatus)) {
                svcScope = "pending";
            } else if ("ai_draft".equals(reviewStatus) || "aidraft".equals(reviewStatus)) {
                svcScope = "ai_draft";
            } else if ("remarked".equals(reviewStatus)) {
                svcScope = "remarked";
            } else if ("confirmed".equals(reviewStatus)) {
                svcScope = "remarked";
            } else {
                svcScope = onlyWithRemark ? "remarked" : "all";
            }
            MappingJobService.ProjectFieldReviewResponse resp = mappingJobService.listProjectFieldReviews(
                    projectId, svcScope, filterJobId, keyword.isEmpty() ? null : keyword);
            List<Map<String, Object>> rows = new ArrayList<Map<String, Object>>();
            if (resp.getItems() != null) {
                for (MappingJobService.ProjectFieldReviewItem item : resp.getItems()) {
                    if (item == null) continue;
                    if (onlyWithRemark && isBlank(item.getRemark())) continue;
                    if ("confirmed".equals(reviewStatus) && !"CONFIRMED".equalsIgnoreCase(safeStr(item.getReviewStatus()))) {
                        continue;
                    }
                    Map<String, Object> rm = new LinkedHashMap<String, Object>();
                    rm.put("jobId", item.getJobId() != null ? String.valueOf(item.getJobId()) : null);
                    rm.put("jobCode", item.getJobCode());
                    rm.put("jobName", item.getJobName());
                    rm.put("enabled", item.getEnabled());
                    rm.put("targetTable", item.getTargetTable());
                    rm.put("targetCol", item.getTargetCol());
                    rm.put("rowIdx", Integer.valueOf(item.getRowIdx()));
                    rm.put("mode", item.getMode());
                    if (!isBlank(item.getSourceSummary())) rm.put("sourceSummary", truncateStr(item.getSourceSummary(), 180));
                    rm.put("reviewStatus", item.getReviewStatus());
                    if (!isBlank(item.getRemark())) rm.put("remark", truncateStr(item.getRemark(), 300));
                    if (!isBlank(item.getRemarkUpdatedAt())) rm.put("remarkUpdatedAt", item.getRemarkUpdatedAt());
                    rows.add(rm);
                }
            }
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("projectId", String.valueOf(projectId));
            out.put("totalPendingCount", Integer.valueOf(resp.getTotalPendingCount()));
            out.put("totalAiDraftCount", Integer.valueOf(resp.getTotalAiDraftCount()));
            out.put("totalRemarkedCount", Integer.valueOf(resp.getTotalRemarkedCount()));
            out.put("totalJobCount", Integer.valueOf(resp.getTotalJobCount()));
            out.putAll(paginateList("items", rows, page, pageSize));
            return out;
        }

        if ("idmapproviders".equals(scope)) {
            requireNotNull(projectId, "scope=\"idMapProviders\" 必须提供 projectId");
            List<MappingJobService.IdMapProviderDto> providers = mappingJobService.listIdMapProviders(projectId);
            List<Map<String, Object>> filtered = new ArrayList<Map<String, Object>>();
            if (providers != null) {
                for (MappingJobService.IdMapProviderDto p : providers) {
                    if (p == null) continue;
                    if (!matchesFuzzy(keyword, p.getJobCode(), p.getJobName(), p.getSourceTable(), p.getPrimaryTargetTable(), p.getDomain())) {
                        continue;
                    }
                    Map<String, Object> pm = new LinkedHashMap<String, Object>();
                    pm.put("jobId", p.getJobId() != null ? String.valueOf(p.getJobId()) : null);
                    pm.put("jobCode", p.getJobCode());
                    pm.put("jobName", p.getJobName());
                    pm.put("enabled", p.getEnabled());
                    pm.put("sourceMode", p.getSourceMode());
                    pm.put("sourceTable", p.getSourceTable());
                    if (p.getSourcePkCols() != null && !p.getSourcePkCols().isEmpty()) pm.put("sourcePkCols", p.getSourcePkCols());
                    pm.put("primaryTargetTable", p.getPrimaryTargetTable());
                    if (p.getTargetTables() != null && p.getTargetTables().size() > 1) pm.put("targetTables", p.getTargetTables());
                    pm.put("targetPkCol", p.getTargetPkCol());
                    if (!isBlank(p.getPkGenExpr())) pm.put("pkGenExpr", p.getPkGenExpr());
                    pm.put("idMappingEnabled", Boolean.valueOf(p.isIdMappingEnabled()));
                    pm.put("canAutoEnable", Boolean.valueOf(p.isCanAutoEnable()));
                    if (!isBlank(p.getDomain())) pm.put("domain", p.getDomain());
                    if (!isBlank(p.getOldKeyExpr())) pm.put("oldKeyExpr", p.getOldKeyExpr());
                    if (!isBlank(p.getNewKeyExpr())) pm.put("newKeyExpr", p.getNewKeyExpr());
                    filtered.add(pm);
                }
            }
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("projectId", String.valueOf(projectId));
            out.putAll(paginateList("providers", filtered, page, pageSize));
            return out;
        }

        if ("dicts".equals(scope)) {
            boolean includeItems = getBool(args, "includeItems", true);
            List<DictService.DictGroupVo> list = dictService.listGroups(projectId);
            List<Map<String, Object>> filtered = new ArrayList<Map<String, Object>>();
            for (DictService.DictGroupVo g : list) {
                if (!matchesFuzzy(keyword, g.getDictCode(), g.getDictName(), g.getRemark())) {
                    continue;
                }
                Map<String, Object> m = new LinkedHashMap<String, Object>();
                m.put("id", String.valueOf(g.getId()));
                m.put("projectId", g.getProjectId() == null ? null : String.valueOf(g.getProjectId()));
                m.put("dictCode", g.getDictCode());
                m.put("dictName", g.getDictName());
                if (g.getRemark() != null && !g.getRemark().isEmpty()) m.put("remark", g.getRemark());
                int itemCount = g.getItems() != null ? g.getItems().size() : 0;
                m.put("itemCount", Integer.valueOf(itemCount));
                if (includeItems && g.getItems() != null) {
                    Map<String, String> kv = new LinkedHashMap<String, String>();
                    for (MigDictItem it : g.getItems()) {
                        kv.put(safeStr(it.getSourceVal()), safeStr(it.getTargetVal()));
                    }
                    m.put("mapping", kv);
                }
                filtered.add(m);
            }
            return paginateList("dicts", filtered, page, pageSize);
        }

        if ("coverage".equals(scope)) {
            requireNotNull(projectId, "scope=\"coverage\" 必须提供 projectId");
            boolean unmappedOnly = getBool(args, "unmappedOnly", false);
            CoverageAuditService.TableCoverageReport report = coverageAuditService.getTableCoverage(projectId, false, false);
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("projectId", String.valueOf(projectId));
            out.put("totalSourceTables", Integer.valueOf(report.getTotalSourceTables()));
            out.put("mappedCount", Integer.valueOf(report.getMappedCount()));
            out.put("ignoredCount", Integer.valueOf(report.getIgnoredCount()));
            out.put("unmappedNonEmptyCount", Integer.valueOf(report.getUnmappedNonEmptyCount()));
            List<Map<String, Object>> rows = new ArrayList<Map<String, Object>>();
            if (report.getTables() != null) {
                for (CoverageAuditService.SourceTableCoverageItem item : report.getTables()) {
                    if (unmappedOnly && !"UNMAPPED".equalsIgnoreCase(item.getStatus())) continue;
                    if (!matchesFuzzy(keyword, item.getTableName(), item.getComment())) continue;
                    Map<String, Object> r = new LinkedHashMap<String, Object>();
                    r.put("table", item.getTableName());
                    r.put("status", item.getStatus());
                    if (item.getComment() != null && !item.getComment().isEmpty()) r.put("comment", item.getComment());
                    if (item.getEstimatedRows() != null) r.put("rows", item.getEstimatedRows());
                    if (item.getJobs() != null && !item.getJobs().isEmpty()) {
                        List<String> jNames = new ArrayList<String>();
                        for (CoverageAuditService.TableJobRef ref : item.getJobs()) {
                            jNames.add(ref.getJobName());
                        }
                        r.put("jobs", jNames);
                    }
                    rows.add(r);
                }
            }
            Map<String, Object> paged = paginateList("tables", rows, page, pageSize);
            out.putAll(paged);
            return out;
        }

        if ("columncoverage".equals(scope)) {
            requireNotNull(projectId, "scope=\"columnCoverage\" 必须提供 projectId");
            String sourceTable = getString(args, "sourceTable");
            requireNotBlank(sourceTable, "scope=\"columnCoverage\" 必须提供 sourceTable");
            return objectMapper.convertValue(coverageAuditService.getColumnCoverage(projectId, sourceTable), Map.class);
        }

        if ("lineage".equals(scope)) {
            requireNotNull(projectId, "scope=\"lineage\" 必须提供 projectId");
            String sourceTableFilter = getString(args, "sourceTable");
            String targetTableFilter = getString(args, "targetTable");
            boolean refresh = getBool(args, "refresh", false);
            boolean hasFilter = !sourceTableFilter.isEmpty() || !targetTableFilter.isEmpty() || !keyword.isEmpty();
            boolean includeColumnEdges = getBool(args, "includeColumnEdges", hasFilter);

            LineageService.ProjectLineageGraph graph = lineageService.buildProjectLineage(projectId, refresh);
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("projectId", graph.getProjectId());
            out.put("projectName", graph.getProjectName());
            out.put("sourceSchema", graph.getSourceSchema());
            out.put("targetSchema", graph.getTargetSchema());
            out.put("fromCache", Boolean.valueOf(graph.isFromCache()));
            out.put("elapsedMs", Long.valueOf(graph.getElapsedMs()));
            if (graph.isMetadataDegraded()) {
                out.put("metadataDegraded", Boolean.TRUE);
                out.put("metadataNotice", graph.getMetadataNotice());
            }
            out.put("summary", graph.getSummary());

            // 过滤跨任务依赖链（DEPENDS_ON / ID_MAP / TARGET_LOOKUP）
            List<LineageService.LineageCrossJobLink> crossLinks = new ArrayList<LineageService.LineageCrossJobLink>();
            if (graph.getCrossJobLinks() != null) {
                for (LineageService.LineageCrossJobLink lk : graph.getCrossJobLinks()) {
                    if (!keyword.isEmpty() && !matchesFuzzy(keyword, lk.getFromJobCode(), lk.getFromJobName(), lk.getToJobCode(), lk.getToJobName(), lk.getDetail(), lk.getKind())) {
                        continue;
                    }
                    crossLinks.add(lk);
                }
            }
            out.put("crossJobLinks", crossLinks);

            // 精简表级任务映射骨架（过滤后分页，避免大项目撑爆上下文）
            List<Map<String, Object>> jobNodes = new ArrayList<Map<String, Object>>();
            if (graph.getJobs() != null) {
                for (LineageService.LineageJobNode jn : graph.getJobs()) {
                    String srcJoined = jn.getSourceTables() != null ? String.join(" ", jn.getSourceTables()) : "";
                    String tgtJoined = jn.getTargetTables() != null ? String.join(" ", jn.getTargetTables()) : "";
                    if (!sourceTableFilter.isEmpty() && !containsTableIgnoreCase(jn.getSourceTables(), sourceTableFilter)) {
                        continue;
                    }
                    if (!targetTableFilter.isEmpty() && !containsTableIgnoreCase(jn.getTargetTables(), targetTableFilter)) {
                        continue;
                    }
                    if (!keyword.isEmpty() && !matchesFuzzy(keyword, jn.getJobCode(), jn.getJobName(), srcJoined, tgtJoined, jn.getIdMapDomain())) {
                        continue;
                    }
                    Map<String, Object> jm = new LinkedHashMap<String, Object>();
                    jm.put("jobId", jn.getJobId());
                    jm.put("jobCode", jn.getJobCode());
                    jm.put("jobName", jn.getJobName());
                    jm.put("mappingType", jn.getMappingType());
                    jm.put("sourceMode", jn.getSourceMode());
                    jm.put("enabled", Boolean.valueOf(jn.isEnabled()));
                    jm.put("sourceTables", jn.getSourceTables());
                    jm.put("targetTables", jn.getTargetTables());
                    jm.put("fieldCount", Integer.valueOf(jn.getFieldCount()));
                    if (jn.getDependsOn() != null && !jn.getDependsOn().isEmpty()) jm.put("dependsOn", jn.getDependsOn());
                    if (jn.getIdMapDomain() != null && !jn.getIdMapDomain().isEmpty()) jm.put("idMapDomain", jn.getIdMapDomain());
                    if (jn.getDictCodes() != null && !jn.getDictCodes().isEmpty()) jm.put("dictCodes", jn.getDictCodes());
                    jobNodes.add(jm);
                }
            }
            out.putAll(paginateList("jobs", jobNodes, page, pageSize));

            // 未映射新表必填列告警汇总（按需提示，极省 Token）
            List<Map<String, Object>> reqGaps = new ArrayList<Map<String, Object>>();
            if (graph.getTargetTables() != null) {
                for (LineageService.LineageTableNode tn : graph.getTargetTables()) {
                    if (tn.getUnmappedRequiredCount() <= 0) continue;
                    if (!targetTableFilter.isEmpty() && !targetTableFilter.equalsIgnoreCase(tn.getTableName())) continue;
                    if (!keyword.isEmpty() && !matchesFuzzy(keyword, tn.getTableName(), tn.getComment())) continue;
                    Map<String, Object> gm = new LinkedHashMap<String, Object>();
                    gm.put("targetTable", tn.getTableName());
                    gm.put("mappedColumns", Integer.valueOf(tn.getMappedColumnCount()));
                    gm.put("totalColumns", Integer.valueOf(tn.getTotalColumnCount()));
                    gm.put("unmappedRequiredCount", Integer.valueOf(tn.getUnmappedRequiredCount()));
                    reqGaps.add(gm);
                }
            }
            if (!reqGaps.isEmpty()) {
                out.put("targetRequiredGapTables", reqGaps.size() > 30 ? reqGaps.subList(0, 30) : reqGaps);
            }

            if (includeColumnEdges) {
                List<Map<String, Object>> matchedEdges = new ArrayList<Map<String, Object>>();
                if (graph.getFieldEdges() != null) {
                    for (LineageService.LineageFieldEdge fe : graph.getFieldEdges()) {
                        if (!sourceTableFilter.isEmpty() && !sourceTableFilter.equalsIgnoreCase(safeStr(fe.getSourceTable()))) continue;
                        if (!targetTableFilter.isEmpty() && !targetTableFilter.equalsIgnoreCase(safeStr(fe.getTargetTable()))) continue;
                        if (!keyword.isEmpty() && !matchesFuzzy(keyword, fe.getSourceTable(), fe.getSourceCol(), fe.getTargetTable(), fe.getTargetCol(), fe.getJobCode(), fe.getDictCode(), fe.getExpr())) {
                            continue;
                        }
                        Map<String, Object> em = new LinkedHashMap<String, Object>();
                        em.put("jobId", fe.getJobId());
                        em.put("jobCode", fe.getJobCode());
                        em.put("sourceTable", fe.getSourceTable());
                        em.put("sourceCol", fe.getSourceCol());
                        em.put("targetTable", fe.getTargetTable());
                        em.put("targetCol", fe.getTargetCol());
                        em.put("mode", fe.getMode());
                        if (fe.getDictCode() != null && !fe.getDictCode().isEmpty()) em.put("dictCode", fe.getDictCode());
                        if (fe.getExpr() != null && !fe.getExpr().isEmpty()) em.put("expr", truncateStr(fe.getExpr(), 200));
                        if (fe.getConstVal() != null && !fe.getConstVal().isEmpty()) em.put("constVal", truncateStr(fe.getConstVal(), 100));
                        if (fe.getTransforms() != null && !fe.getTransforms().isEmpty()) em.put("transforms", fe.getTransforms());
                        if (fe.getIdMapDomain() != null && !fe.getIdMapDomain().isEmpty()) em.put("idMapDomain", fe.getIdMapDomain());
                        matchedEdges.add(em);
                    }
                }
                Map<String, Object> edgePage = paginateList("fieldEdges", matchedEdges, page, pageSize);
                out.put("fieldEdgesTotal", edgePage.get("total"));
                out.put("fieldEdges", edgePage.get("fieldEdges"));
            } else {
                out.put("columnEdgesTip", "已默认省略全库字段级血缘边以节省 Token；传 sourceTable / targetTable / keyword 或 includeColumnEdges=true 可精准查询字段级血缘。");
            }
            return out;
        }

        if ("mappingmemory".equals(scope)) {
            requireNotNull(projectId, "scope=\"mappingMemory\" 必须提供 projectId");
            Long excludeJobId = getLong(args, "excludeJobId");
            MappingJobService.ProjectMappingMemoryVo mem = mappingJobService.getProjectMappingMemory(projectId, excludeJobId);
            List<Map<String, Object>> filtered = new ArrayList<Map<String, Object>>();
            if (mem.getTemplates() != null) {
                for (MappingJobService.MemoryRecipeVo r : mem.getTemplates()) {
                    if (!matchesFuzzy(keyword, r.getTargetCol(), r.getSourceCol(), r.getMode(), r.getDictCode(), r.getExpr(), r.getConstVal())) {
                        continue;
                    }
                    Map<String, Object> rm = new LinkedHashMap<String, Object>();
                    rm.put("targetCol", r.getTargetCol());
                    if (r.getSourceCol() != null && !r.getSourceCol().isEmpty()) rm.put("sourceCol", r.getSourceCol());
                    rm.put("mode", r.getMode());
                    rm.put("hits", Integer.valueOf(r.getHits()));
                    if (r.getDictCode() != null && !r.getDictCode().isEmpty()) rm.put("dictCode", r.getDictCode());
                    if (r.getExpr() != null && !r.getExpr().isEmpty()) rm.put("expr", truncateStr(r.getExpr(), 200));
                    if (r.getConstVal() != null && !r.getConstVal().isEmpty()) rm.put("constVal", r.getConstVal());
                    if (r.getDefaultVal() != null && !r.getDefaultVal().isEmpty()) rm.put("defaultVal", r.getDefaultVal());
                    if (r.getTransforms() != null && !r.getTransforms().isEmpty()) rm.put("transforms", r.getTransforms());
                    if (r.getOnExceedLen() != null && !"ERROR".equalsIgnoreCase(r.getOnExceedLen())) rm.put("onExceedLen", r.getOnExceedLen());
                    filtered.add(rm);
                }
            }
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("projectId", String.valueOf(projectId));
            out.put("analyzedJobs", Integer.valueOf(mem.getAnalyzedJobs()));
            out.putAll(paginateList("templates", filtered, page, pageSize));
            return out;
        }

        if ("iddomains".equals(scope)) {
            requireNotNull(projectId, "scope=\"idDomains\" 必须提供 projectId");
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("projectId", String.valueOf(projectId));
            out.put("domains", mappingJobService.listIdMappingDomains(projectId));
            return out;
        }

        if ("precheck".equals(scope)) {
            requireNotNull(projectId, "scope=\"precheck\" 必须提供 projectId");
            String levelFilter = getString(args, "level").toUpperCase(Locale.ROOT);
            boolean refresh = getBool(args, "refresh", false);
            MetadataService.PrecheckReport report = metadataService.runProjectPrecheck(projectId, refresh);
            int warnCount = 0;
            int infoCount = 0;
            List<Map<String, Object>> filtered = new ArrayList<Map<String, Object>>();
            if (report.getRisks() != null) {
                for (MetadataService.RiskItem risk : report.getRisks()) {
                    if ("WARN".equalsIgnoreCase(risk.getLevel())) warnCount++;
                    else infoCount++;
                    if (!levelFilter.isEmpty() && !levelFilter.equalsIgnoreCase(risk.getLevel())) continue;
                    if (!matchesFuzzy(keyword, risk.getTableName(), risk.getColumnName(), risk.getMessage())) continue;
                    Map<String, Object> rm = new LinkedHashMap<String, Object>();
                    rm.put("level", risk.getLevel());
                    rm.put("table", risk.getTableName());
                    rm.put("column", risk.getColumnName());
                    rm.put("message", risk.getMessage());
                    filtered.add(rm);
                }
            }
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("projectId", String.valueOf(projectId));
            out.put("sourceTableCount", Integer.valueOf(report.getSourceTableCount()));
            out.put("targetTableCount", Integer.valueOf(report.getTargetTableCount()));
            out.put("totalRisks", Integer.valueOf(report.getRisks() != null ? report.getRisks().size() : 0));
            out.put("warnCount", Integer.valueOf(warnCount));
            out.put("infoCount", Integer.valueOf(infoCount));
            out.putAll(paginateList("risks", filtered, page, pageSize));
            return out;
        }

        throw new McpToolRecoveryException("MCP_ARG_INVALID", "不支持的 scope: " + scope, null);
    }

    // ==================== 4. mig_query_jobs ====================

    private Map<String, Object> handleQueryJobs(Map<String, Object> args) throws Exception {
        String action = getString(args, "action").toLowerCase(Locale.ROOT);
        Long projectId = getLong(args, "projectId");
        Long jobId = getLong(args, "jobId");
        String jobCode = getString(args, "jobCode");
        Long snapshotId = getLong(args, "snapshotId");
        Integer targetVersion = getNullableInt(args, "version");
        Long fromSnapshotId = getLong(args, "fromSnapshotId");
        Integer fromVersion = getNullableInt(args, "fromVersion");
        Long toSnapshotId = getLong(args, "toSnapshotId");
        Integer toVersion = getNullableInt(args, "toVersion");
        String keyword = getString(args, "keyword");
        String mappingType = getString(args, "mappingType");
        Integer enabled = getNullableInt(args, "enabled");
        boolean compactFields = getBool(args, "compactFields", true);
        boolean includeFields = getBool(args, "includeFields", true);
        boolean nonDirectOnly = getBool(args, "nonDirectOnly", false);
        String fieldKeyword = getString(args, "fieldKeyword");
        int page = Math.max(1, getInt(args, "page", 1));
        int pageSize = clamp(getInt(args, "pageSize", 30), 1, 100);

        if (action.isEmpty()) {
            if (fromSnapshotId != null || fromVersion != null || toSnapshotId != null || toVersion != null) {
                action = "snapshotdiff";
            } else if (snapshotId != null || targetVersion != null) {
                action = "snapshotdetail";
            } else {
                action = (jobId != null || !jobCode.isEmpty()) ? "detail" : "list";
            }
        }

        if ("list".equals(action)) {
            requireNotNull(projectId, "action=\"list\" 必须提供 projectId");
            Map<String, Set<String>> srcTablesByJobId = new HashMap<String, Set<String>>();
            Map<String, Set<String>> tgtTablesByJobId = new HashMap<String, Set<String>>();
            try {
                CoverageAuditService.TableCoverageReport cov = coverageAuditService.getTableCoverage(projectId, false, false);
                if (cov != null && cov.getTables() != null) {
                    for (CoverageAuditService.SourceTableCoverageItem item : cov.getTables()) {
                        if (item.getJobs() == null) continue;
                        for (CoverageAuditService.TableJobRef ref : item.getJobs()) {
                            if (ref.getJobId() == null) continue;
                            srcTablesByJobId.computeIfAbsent(ref.getJobId(), k -> new LinkedHashSet<String>()).add(item.getTableName());
                            if (ref.getTargetTables() != null) {
                                tgtTablesByJobId.computeIfAbsent(ref.getJobId(), k -> new LinkedHashSet<String>()).addAll(ref.getTargetTables());
                            }
                        }
                    }
                }
            } catch (Exception ignored) {
            }

            List<MigMappingJob> allJobs = mappingJobService.listSummaryByProject(projectId);
            int totalAll = allJobs.size();
            int enabledAll = 0;
            List<MigMappingJob> matched = new ArrayList<MigMappingJob>();
            for (MigMappingJob j : allJobs) {
                if (j.getEnabled() != null && j.getEnabled().intValue() == 1) enabledAll++;
                if (!mappingType.isEmpty() && !mappingType.equalsIgnoreCase(safeStr(j.getMappingType()))) continue;
                if (enabled != null && (j.getEnabled() == null || !enabled.equals(j.getEnabled()))) continue;
                if (!keyword.isEmpty()) {
                    String jidStr = String.valueOf(j.getId());
                    Set<String> sSet = srcTablesByJobId.get(jidStr);
                    Set<String> tSet = tgtTablesByJobId.get(jidStr);
                    String srcJoined = sSet != null ? String.join(" ", sSet) : "";
                    String tgtJoined = tSet != null ? String.join(" ", tSet) : "";
                    if (!matchesFuzzy(keyword, j.getJobName(), j.getJobCode(), srcJoined, tgtJoined)) {
                        continue;
                    }
                }
                matched.add(j);
            }
            // 按 ID 倒序（最新创建的在前）
            Collections.reverse(matched);
            int total = matched.size();
            int from = (page - 1) * pageSize;
            List<MigMappingJob> slice = from >= total ? Collections.<MigMappingJob>emptyList()
                    : matched.subList(from, Math.min(total, from + pageSize));

            List<Map<String, Object>> records = new ArrayList<Map<String, Object>>(slice.size());
            for (MigMappingJob j : slice) {
                String jidStr = String.valueOf(j.getId());
                Map<String, Object> m = new LinkedHashMap<String, Object>();
                m.put("id", jidStr);
                m.put("jobCode", j.getJobCode());
                m.put("jobName", j.getJobName());
                m.put("mappingType", j.getMappingType());
                m.put("enabled", j.getEnabled());
                m.put("version", j.getVersion());
                Set<String> sSet = srcTablesByJobId.get(jidStr);
                Set<String> tSet = tgtTablesByJobId.get(jidStr);
                if (sSet != null && !sSet.isEmpty()) m.put("sourceTables", new ArrayList<String>(sSet));
                if (tSet != null && !tSet.isEmpty()) m.put("targetTables", new ArrayList<String>(tSet));
                if (j.getDependsOnJson() != null && !"[]".equals(j.getDependsOnJson().trim())) {
                    m.put("dependsOn", j.getDependsOnJson());
                }
                records.add(m);
            }
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("projectId", String.valueOf(projectId));
            out.put("total", Integer.valueOf(total));
            out.put("totalAllInProject", Integer.valueOf(totalAll));
            out.put("enabledAllInProject", Integer.valueOf(enabledAll));
            out.put("page", Integer.valueOf(page));
            out.put("pageSize", Integer.valueOf(pageSize));
            out.put("jobs", records);
            return out;
        }

        MigMappingJob job = resolveJobEntity(projectId, jobId, jobCode);
        if ("snapshots".equals(action)) {
            List<MigMappingSnapshot> snaps = mappingJobService.listSnapshotSummaries(job.getId());
            List<Map<String, Object>> list = new ArrayList<Map<String, Object>>();
            for (MigMappingSnapshot s : snaps) {
                Map<String, Object> m = new LinkedHashMap<String, Object>();
                m.put("id", String.valueOf(s.getId()));
                m.put("version", s.getVersion());
                m.put("changeNote", s.getChangeNote());
                m.put("createdBy", s.getCreatedBy());
                m.put("createdAt", s.getCreatedAt() != null ? s.getCreatedAt().toString() : null);
                list.add(m);
            }
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("jobId", String.valueOf(job.getId()));
            out.put("jobCode", job.getJobCode());
            out.put("jobName", job.getJobName());
            out.put("currentVersion", job.getVersion());
            out.put("snapshots", list);
            return out;
        }

        if ("snapshotdiff".equals(action)) {
            // 智能默认：to 默认当前最新，from 默认 to - 1（单行索引查 CLOB，零全表扫描）
            MigMappingSnapshot toSnap = (toSnapshotId != null || toVersion != null)
                    ? resolveJobSnapshot(job, toSnapshotId, toVersion)
                    : null;
            int resolvedToVer = toSnap != null && toSnap.getVersion() != null
                    ? toSnap.getVersion().intValue()
                    : (job.getVersion() != null ? job.getVersion().intValue() : 1);
            MappingJobDsl toDsl = toSnap != null
                    ? parseDslQuietly(toSnap.getDslJson())
                    : parseDslQuietly(job.getDslJson());

            Integer effectiveFromVer = (fromSnapshotId == null && fromVersion == null)
                    ? Integer.valueOf(Math.max(1, resolvedToVer - 1))
                    : fromVersion;
            MigMappingSnapshot fromSnap = resolveJobSnapshot(job, fromSnapshotId, effectiveFromVer);
            MappingJobDsl fromDsl = parseDslQuietly(fromSnap.getDslJson());

            Map<String, Object> diff = computeSemanticDslDiff(fromDsl, toDsl);
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("jobId", String.valueOf(job.getId()));
            out.put("jobCode", job.getJobCode());
            out.put("jobName", job.getJobName());
            out.put("fromVersion", fromSnap.getVersion());
            out.put("fromSnapshotId", String.valueOf(fromSnap.getId()));
            out.put("fromChangeNote", fromSnap.getChangeNote());
            out.put("toVersion", Integer.valueOf(resolvedToVer));
            if (toSnap != null) {
                out.put("toSnapshotId", String.valueOf(toSnap.getId()));
                out.put("toChangeNote", toSnap.getChangeNote());
            } else {
                out.put("toSource", "CURRENT_LIVE");
            }
            out.put("diff", diff);
            return out;
        }

        if ("snapshotdetail".equals(action)) {
            MigMappingSnapshot snap = resolveJobSnapshot(job, snapshotId, targetVersion);
            MappingJobDsl snapDsl = parseDslQuietly(snap.getDslJson());
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("jobId", String.valueOf(job.getId()));
            out.put("jobCode", job.getJobCode());
            out.put("jobName", job.getJobName());
            out.put("currentVersion", job.getVersion());
            out.put("snapshotId", String.valueOf(snap.getId()));
            out.put("version", snap.getVersion());
            out.put("changeNote", snap.getChangeNote());
            out.put("createdBy", snap.getCreatedBy());
            out.put("createdAt", snap.getCreatedAt() != null ? snap.getCreatedAt().toString() : null);
            out.put("dsl", (compactFields || !includeFields || nonDirectOnly || !fieldKeyword.isEmpty()) && snapDsl != null
                    ? compactDslView(snapDsl, includeFields, nonDirectOnly, fieldKeyword)
                    : snapDsl);
            if (snapDsl != null) {
                out.put("validation", runStrictValidationReport(snapDsl));
            }
            out.put("rollbackTip", "如需回滚至此快照，可调用 mig_update_mapping_job(jobId=\"" + job.getId()
                    + "\", rollbackSnapshotId=\"" + snap.getId() + "\")");
            return out;
        }

        if ("detail".equals(action)) {
            MappingJobDsl dsl = parseDslQuietly(job.getDslJson());
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("id", String.valueOf(job.getId()));
            out.put("projectId", String.valueOf(job.getProjectId()));
            out.put("jobCode", job.getJobCode());
            out.put("jobName", job.getJobName());
            out.put("mappingType", job.getMappingType());
            out.put("enabled", job.getEnabled());
            out.put("version", job.getVersion());
            out.put("dsl", (compactFields || !includeFields || nonDirectOnly || !fieldKeyword.isEmpty()) && dsl != null
                    ? compactDslView(dsl, includeFields, nonDirectOnly, fieldKeyword)
                    : dsl);
            if (dsl != null) {
                MigProject proj = null;
                try {
                    proj = projectService.getById(job.getProjectId());
                } catch (Exception ignored) {
                }
                out.put("validation", runStrictValidationReport(proj, dsl));
                if (proj != null) {
                    try {
                        Map<String, Object> lint = semanticAnalyzer.lintDsl(proj, dsl);
                        if (lint.get("warnings") instanceof List && !((List<?>) lint.get("warnings")).isEmpty()) {
                            out.put("lintWarnings", lint.get("warnings"));
                        }
                    } catch (Exception ignored) {
                    }
                }
            }
            return out;
        }

        throw new McpToolRecoveryException("MCP_ARG_INVALID", "不支持的 action: " + action, null);
    }

    // ==================== 5. mig_query_runtime_and_audit ====================

    private Map<String, Object> handleQueryRuntimeAndAudit(Map<String, Object> args) {
        String scope = getString(args, "scope").toLowerCase(Locale.ROOT);
        Long projectId = getLong(args, "projectId");
        Long batchId = getLong(args, "batchId");
        String keyword = getString(args, "keyword");
        int page = Math.max(1, getInt(args, "page", 1));
        int pageSize = clamp(getInt(args, "pageSize", 20), 1, 50);

        if ("batches".equals(scope)) {
            requireNotNull(projectId, "scope=\"batches\" 必须提供 projectId");
            Page<MigExecBatch> mp = batchMapper.selectPage(
                    new Page<MigExecBatch>(page, pageSize),
                    new LambdaQueryWrapper<MigExecBatch>()
                            .select(MigExecBatch.class, info -> !"selected_jobs_json".equalsIgnoreCase(info.getColumn()))
                            .eq(MigExecBatch::getProjectId, projectId)
                            .orderByDesc(MigExecBatch::getCreatedAt));
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("total", Long.valueOf(mp.getTotal()));
            out.put("page", Integer.valueOf(page));
            out.put("pageSize", Integer.valueOf(pageSize));
            out.put("batches", mp.getRecords());
            return out;
        }

        if ("batchdetail".equals(scope)) {
            requireNotNull(batchId, "scope=\"batchDetail\" 必须提供 batchId");
            MigExecBatch batch = batchMapper.selectById(batchId);
            if (batch == null) {
                throw new McpToolRecoveryException("NOT_FOUND", "迁移批次不存在: " + batchId, null);
            }
            List<MigExecJobRun> jobRuns = jobRunMapper.selectList(
                    new LambdaQueryWrapper<MigExecJobRun>()
                            .select(MigExecJobRun.class, info -> !"dsl_snapshot_json".equalsIgnoreCase(info.getColumn()))
                            .eq(MigExecJobRun::getBatchId, batchId)
                            .orderByAsc(MigExecJobRun::getId));
            List<MigExecShard> shards = shardMapper.selectList(
                    new LambdaQueryWrapper<MigExecShard>()
                            .select(MigExecShard.class, info ->
                                    !"split_range_json".equalsIgnoreCase(info.getColumn())
                                            && !"id_block_json".equalsIgnoreCase(info.getColumn()))
                            .eq(MigExecShard::getBatchId, batchId)
                            .orderByAsc(MigExecShard::getJobRunId, MigExecShard::getShardIndex));
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("batch", batch);
            try {
                out.put("liveMetrics", batchOrchestrator.getLiveMetrics(batch));
            } catch (Exception ignored) {
            }
            out.put("jobRuns", jobRuns);
            out.put("shardCount", Integer.valueOf(shards.size()));
            List<MigExecShard> failedShards = new ArrayList<MigExecShard>();
            for (MigExecShard s : shards) {
                if ("FAILED".equalsIgnoreCase(s.getStatus()) || (s.getDirtyRows() != null && s.getDirtyRows().longValue() > 0)) {
                    failedShards.add(s);
                }
            }
            out.put("abnormalShards", failedShards);
            return out;
        }

        if ("sharddetail".equals(scope)) {
            Long shardId = getLong(args, "shardId");
            requireNotNull(shardId, "scope=\"shardDetail\" 必须提供 shardId");
            MigExecShard shard = shardMapper.selectById(shardId);
            if (shard == null) {
                throw new McpToolRecoveryException("NOT_FOUND", "分片记录不存在: " + shardId, null);
            }
            return objectMapper.convertValue(shard, Map.class);
        }

        if ("dirty".equals(scope)) {
            requireNotNull(batchId, "scope=\"dirty\" 必须提供 batchId");
            String targetTable = getString(args, "targetTable");
            String fixStatus = getString(args, "fixStatus");
            if ("PENDING".equalsIgnoreCase(fixStatus)) {
                fixStatus = "UNFIXED";
            }
            String errorType = getString(args, "errorType");
            DirtyRecordService.DirtyPageResult pr = dirtyRecordService.pageByBatch(
                    batchId, targetTable.isEmpty() ? null : targetTable,
                    fixStatus.isEmpty() ? null : fixStatus,
                    errorType.isEmpty() ? null : errorType, page, pageSize);
            List<Map<String, Object>> compactRows = new ArrayList<Map<String, Object>>();
            for (MigDirtyRecord r : pr.getRecords()) {
                Map<String, Object> m = new LinkedHashMap<String, Object>();
                m.put("id", String.valueOf(r.getId()));
                m.put("targetTable", r.getTargetTable());
                m.put("sourcePk", r.getSourcePk());
                m.put("errorType", r.getErrorType());
                m.put("errorMsg", truncateStr(r.getErrorMsg(), 400));
                m.put("fixStatus", r.getFixStatus());
                compactRows.add(m);
            }
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("batchId", String.valueOf(batchId));
            out.put("total", Long.valueOf(pr.getTotal()));
            out.put("page", Integer.valueOf(page));
            out.put("pageSize", Integer.valueOf(pageSize));
            if (page == 1) {
                out.put("summaryByTableAndError", dirtyRecordService.summarizeByBatch(batchId));
            }
            out.put("dirtyRecords", compactRows);
            out.put("detailTip", "查看某条脏数据的完整原始源行(sourceRowJson)与转换后字段，请调 scope=\"dirtyDetail\", dirtyId=\"<id>\"");
            return out;
        }

        if ("dirtydetail".equals(scope)) {
            Long dirtyId = getLong(args, "dirtyId");
            requireNotNull(dirtyId, "scope=\"dirtyDetail\" 必须提供 dirtyId");
            MigDirtyRecord rec = dirtyRecordService.getById(dirtyId);
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("id", String.valueOf(rec.getId()));
            out.put("batchId", rec.getBatchId() != null ? String.valueOf(rec.getBatchId()) : null);
            out.put("jobRunId", rec.getJobRunId() != null ? String.valueOf(rec.getJobRunId()) : null);
            out.put("targetTable", rec.getTargetTable());
            out.put("sourcePk", rec.getSourcePk());
            out.put("errorType", rec.getErrorType());
            out.put("errorMsg", rec.getErrorMsg());
            out.put("fixStatus", rec.getFixStatus());
            out.put("sourceRowJson", rec.getSourceRowJson());
            out.put("transformedRowJson", rec.getTransformedRowJson());
            if (!isBlank(rec.getFixedRowJson())) out.put("fixedRowJson", rec.getFixedRowJson());
            out.put("createdAt", rec.getCreatedAt() != null ? rec.getCreatedAt().toString() : null);
            return out;
        }

        if ("verify".equals(scope)) {
            requireNotNull(batchId, "scope=\"verify\" 必须提供 batchId");
            List<MigVerifyReport> reports = verifyService.listReports(batchId);
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("batchId", String.valueOf(batchId));
            out.put("total", Integer.valueOf(reports.size()));
            out.put("reports", reports);
            return out;
        }

        if ("watermarks".equals(scope)) {
            requireNotNull(projectId, "scope=\"watermarks\" 必须提供 projectId");
            List<MigJobWatermark> list = watermarkMapper.selectList(
                    new LambdaQueryWrapper<MigJobWatermark>()
                            .eq(MigJobWatermark::getProjectId, projectId)
                            .orderByDesc(MigJobWatermark::getUpdatedAt));
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("projectId", String.valueOf(projectId));
            out.put("watermarks", list);
            return out;
        }

        if ("ddlhistory".equals(scope)) {
            requireNotNull(projectId, "scope=\"ddlHistory\" 必须提供 projectId");
            List<MigDdlHistory> all = ddlMigrationService.listHistory(projectId);
            List<Map<String, Object>> filtered = new ArrayList<Map<String, Object>>();
            for (MigDdlHistory h : all) {
                if (!matchesFuzzy(keyword, h.getSourceTable(), h.getTargetTable(), h.getDdlType(), h.getStatus(), h.getErrorMsg())) {
                    continue;
                }
                Map<String, Object> m = new LinkedHashMap<String, Object>();
                m.put("id", String.valueOf(h.getId()));
                m.put("sourceTable", h.getSourceTable());
                m.put("targetTable", h.getTargetTable());
                m.put("ddlType", h.getDdlType());
                m.put("status", h.getStatus());
                if (h.getErrorMsg() != null && !h.getErrorMsg().isEmpty()) {
                    m.put("errorMsg", truncateStr(h.getErrorMsg(), 400));
                }
                if (h.getDdlSql() != null && !h.getDdlSql().isEmpty()) {
                    m.put("ddlSql", truncateStr(h.getDdlSql(), 800));
                }
                m.put("clientIp", h.getClientIp());
                m.put("executedAt", h.getExecutedAt() != null ? h.getExecutedAt().toString() : null);
                filtered.add(m);
            }
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("projectId", String.valueOf(projectId));
            out.putAll(paginateList("records", filtered, page, pageSize));
            return out;
        }

        if ("jobrecentdirty".equals(scope)) {
            Long jobId = getLong(args, "jobId");
            String jobCode = getString(args, "jobCode");
            MigMappingJob job = resolveJobEntity(projectId, jobId, jobCode);
            int limit = clamp(getInt(args, "limit", 10), 1, 20);
            MappingJobService.RecentDirtySamplesVo vo = mappingJobService.getRecentDirtySamples(job.getId(), limit);
            List<Map<String, Object>> safeSamples = new ArrayList<Map<String, Object>>();
            if (vo.getSamples() != null) {
                for (MappingJobService.DirtySampleItem item : vo.getSamples()) {
                    Map<String, Object> sm = new LinkedHashMap<String, Object>();
                    sm.put("id", item.getId() != null ? String.valueOf(item.getId()) : null);
                    sm.put("targetTable", item.getTargetTable());
                    sm.put("stage", item.getStage());
                    sm.put("errorType", item.getErrorType());
                    sm.put("errorMsg", truncateStr(item.getErrorMsg(), 500));
                    if (item.getSourceRow() != null) {
                        Map<String, Object> compactRow = new LinkedHashMap<String, Object>();
                        for (Map.Entry<String, Object> en : item.getSourceRow().entrySet()) {
                            Object v = en.getValue();
                            compactRow.put(en.getKey(), v instanceof String ? truncateStr((String) v, MAX_CELL_STR_LEN) : v);
                        }
                        sm.put("sourceRow", compactRow);
                    }
                    safeSamples.add(sm);
                }
            }
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("jobId", String.valueOf(job.getId()));
            out.put("jobCode", job.getJobCode());
            out.put("jobName", job.getJobName());
            out.put("batchId", vo.getBatchId() != null ? String.valueOf(vo.getBatchId()) : null);
            out.put("jobRunId", vo.getJobRunId() != null ? String.valueOf(vo.getJobRunId()) : null);
            out.put("totalDirtyRows", Long.valueOf(vo.getTotalDirtyRows()));
            out.put("errorTypeCounts", vo.getErrorTypeCounts());
            out.put("sampleCount", Integer.valueOf(safeSamples.size()));
            out.put("samples", safeSamples);
            return out;
        }

        if ("rowxray".equals(scope)) {
            requireNotNull(projectId, "scope=\"rowXRay\" 必须提供 projectId");
            String pkValue = getString(args, "pkValue");
            if (pkValue.isEmpty()) pkValue = getString(args, "sourcePkValue");
            String targetTable = getString(args, "targetTable");
            Long jobId = getLong(args, "jobId");
            String lookupBy = getString(args, "lookupBy");
            String pkColumn = getString(args, "pkColumn");
            boolean onlyMismatches = getBool(args, "onlyMismatches", false);

            if (pkValue.isEmpty()) {
                RowXRayService.XRayTargetsResult targetsRes = rowXRayService.listTargets(projectId);
                List<Map<String, Object>> filteredTargets = new ArrayList<Map<String, Object>>();
                if (targetsRes.getTargets() != null) {
                    for (RowXRayService.XRayTargetOption opt : targetsRes.getTargets()) {
                        if (opt == null) continue;
                        if (!targetTable.isEmpty() && !targetTable.equalsIgnoreCase(safeStr(opt.getTargetTable()))) {
                            continue;
                        }
                        if (!matchesFuzzy(keyword, opt.getJobCode(), opt.getJobName(), opt.getSourceTable(), opt.getTargetTable())) {
                            continue;
                        }
                        Map<String, Object> tm = new LinkedHashMap<String, Object>();
                        tm.put("jobId", opt.getJobId() != null ? String.valueOf(opt.getJobId()) : null);
                        tm.put("jobCode", opt.getJobCode());
                        tm.put("jobName", opt.getJobName());
                        tm.put("enabled", Boolean.valueOf(opt.isEnabled()));
                        tm.put("sourceMode", opt.getSourceMode());
                        tm.put("sourceTable", opt.getSourceTable());
                        if (opt.getSourcePkColumns() != null && !opt.getSourcePkColumns().isEmpty()) {
                            tm.put("sourcePkColumns", opt.getSourcePkColumns());
                        }
                        tm.put("targetTable", opt.getTargetTable());
                        tm.put("targetPkColumn", opt.getTargetPkColumn());
                        tm.put("pkStrategyMode", opt.getPkStrategyMode());
                        if (opt.isIdMappingEnabled()) tm.put("idMappingDomain", opt.getIdMappingDomain());
                        tm.put("fieldCount", Integer.valueOf(opt.getFieldCount()));
                        filteredTargets.add(tm);
                    }
                }
                Map<String, Object> out = new LinkedHashMap<String, Object>();
                out.put("mode", "LIST_TARGETS");
                out.put("projectId", String.valueOf(projectId));
                out.put("projectName", targetsRes.getProjectName());
                out.put("sourceSchema", targetsRes.getSourceSchema());
                out.put("targetSchema", targetsRes.getTargetSchema());
                out.put("idMapAvailable", Boolean.valueOf(targetsRes.isIdMapAvailable()));
                if (targetsRes.getIdMapDomains() != null && !targetsRes.getIdMapDomains().isEmpty()) {
                    out.put("idMapDomains", targetsRes.getIdMapDomains());
                }
                out.putAll(paginateList("targets", filteredTargets, page, pageSize));
                out.put("traceTip", "传入 targetTable + pkValue（或 sourcePkValue）即可执行单行 X 光全链路追踪。");
                return out;
            }

            RowXRayService.TraceRequest traceReq = new RowXRayService.TraceRequest();
            if (jobId != null) traceReq.setJobId(String.valueOf(jobId));
            if (!targetTable.isEmpty()) traceReq.setTargetTable(targetTable);
            traceReq.setLookupBy(!lookupBy.isEmpty() ? lookupBy.toUpperCase(Locale.ROOT) : "SOURCE_PK");
            traceReq.setPkValue(pkValue);
            if (!pkColumn.isEmpty()) traceReq.setPkColumn(pkColumn);

            RowXRayService.RowXRayResult tr = rowXRayService.trace(projectId, traceReq);
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("mode", "TRACE");
            out.put("projectId", String.valueOf(projectId));
            out.put("jobId", tr.getJobId() != null ? String.valueOf(tr.getJobId()) : null);
            out.put("jobCode", tr.getJobCode());
            out.put("jobName", tr.getJobName());
            out.put("overallStatus", tr.getOverallStatus());
            out.put("lookupBy", tr.getLookupBy());
            out.put("lookupPkValue", tr.getLookupPkValue());
            out.put("sourceTable", tr.getSourceTable());
            out.put("sourcePkCol", tr.getSourcePkCol());
            out.put("sourcePkValue", tr.getSourcePkValue());
            out.put("sourceFound", Boolean.valueOf(tr.isSourceFound()));
            if (tr.isSourceWhereFiltered()) out.put("sourceWhereFiltered", Boolean.TRUE);
            out.put("targetTable", tr.getTargetTable());
            out.put("targetPkCol", tr.getTargetPkCol());
            out.put("targetPkValue", tr.getTargetPkValue());
            out.put("targetFound", Boolean.valueOf(tr.isTargetFound()));
            out.put("pkStrategyMode", tr.getPkStrategyMode());
            out.put("pkResolutionMode", tr.getPkResolutionMode());
            if (!isBlank(tr.getRouteCondition())) {
                out.put("routeCondition", tr.getRouteCondition());
                out.put("routeMatched", Boolean.valueOf(tr.isRouteMatched()));
            }
            if (tr.getExplodedCount() != null) out.put("explodedCount", tr.getExplodedCount());
            if (tr.getIdMapping() != null && tr.getIdMapping().isEnabled()) out.put("idMapping", tr.getIdMapping());
            if (tr.getContextVars() != null && !tr.getContextVars().isEmpty()) out.put("contextVars", tr.getContextVars());
            out.put("summary", tr.getSummary());
            if (tr.getWarnings() != null && !tr.getWarnings().isEmpty()) out.put("warnings", tr.getWarnings());
            if (tr.getDirtyRecords() != null && !tr.getDirtyRecords().isEmpty()) {
                out.put("dirtyRecords", tr.getDirtyRecords());
            }
            out.put("elapsedMs", Long.valueOf(tr.getElapsedMs()));

            if (tr.getSourceRow() != null) {
                Map<String, Object> compactSrc = new LinkedHashMap<String, Object>();
                for (Map.Entry<String, Object> en : tr.getSourceRow().entrySet()) {
                    compactSrc.put(en.getKey(), compactCellValue(en.getValue()));
                }
                out.put("sourceRow", compactSrc);
            }
            if (tr.getTargetRow() != null) {
                Map<String, Object> compactTgt = new LinkedHashMap<String, Object>();
                for (Map.Entry<String, Object> en : tr.getTargetRow().entrySet()) {
                    compactTgt.put(en.getKey(), compactCellValue(en.getValue()));
                }
                out.put("targetRow", compactTgt);
            }

            List<Map<String, Object>> fieldViews = new ArrayList<Map<String, Object>>();
            int totalFields = tr.getFields() != null ? tr.getFields().size() : 0;
            if (tr.getFields() != null) {
                List<RowXRayService.FieldTraceItem> ordered = new ArrayList<RowXRayService.FieldTraceItem>(tr.getFields());
                Collections.sort(ordered, new Comparator<RowXRayService.FieldTraceItem>() {
                    @Override
                    public int compare(RowXRayService.FieldTraceItem a, RowXRayService.FieldTraceItem b) {
                        int pa = "MATCH".equalsIgnoreCase(safeStr(a.getStatus())) ? 1 : 0;
                        int pb = "MATCH".equalsIgnoreCase(safeStr(b.getStatus())) ? 1 : 0;
                        return Integer.compare(pa, pb);
                    }
                });
                int maxFields = 80;
                for (RowXRayService.FieldTraceItem fi : ordered) {
                    if (fi == null) continue;
                    if (onlyMismatches && "MATCH".equalsIgnoreCase(safeStr(fi.getStatus())) && isBlank(fi.getEvalError())) {
                        continue;
                    }
                    if (fieldViews.size() >= maxFields) {
                        out.put("fieldsTruncated", Boolean.TRUE);
                        break;
                    }
                    Map<String, Object> fm = new LinkedHashMap<String, Object>();
                    fm.put("targetCol", fi.getTargetCol());
                    fm.put("mode", fi.getMode());
                    fm.put("status", fi.getStatus());
                    if (!isBlank(fi.getSourceCol())) fm.put("sourceCol", fi.getSourceCol());
                    if (!isBlank(fi.getDictCode())) fm.put("dictCode", fi.getDictCode());
                    if (!isBlank(fi.getExpr())) fm.put("expr", truncateStr(fi.getExpr(), 200));
                    if (fi.getRawValue() != null) fm.put("rawValue", truncateStr(fi.getRawValue(), MAX_CELL_STR_LEN));
                    if (fi.getExpectedValue() != null) fm.put("expectedValue", truncateStr(fi.getExpectedValue(), MAX_CELL_STR_LEN));
                    if (fi.getActualValue() != null) fm.put("actualValue", truncateStr(fi.getActualValue(), MAX_CELL_STR_LEN));
                    if (!isBlank(fi.getEvalError())) fm.put("evalError", fi.getEvalError());
                    if (!isBlank(fi.getDiffNote())) fm.put("diffNote", fi.getDiffNote());
                    if (fi.getTransformSteps() != null && !fi.getTransformSteps().isEmpty()) {
                        fm.put("transformSteps", fi.getTransformSteps());
                    }
                    fieldViews.add(fm);
                }
            }
            out.put("totalFieldCount", Integer.valueOf(totalFields));
            out.put("returnedFieldCount", Integer.valueOf(fieldViews.size()));
            out.put("fields", fieldViews);
            return out;
        }

        if ("bucketverify".equals(scope)) {
            requireNotNull(batchId, "scope=\"bucketVerify\" 必须提供 batchId");
            String mode = getString(args, "mode").toLowerCase(Locale.ROOT);
            if (mode.isEmpty()) mode = "verify";
            if ("repair".equals(mode)) {
                throw new McpToolRecoveryException("MCP_SAFETY_BLOCKED",
                        "安全红线拦截：MCP 严禁调用分桶差异回写修复（repair），仅允许只读 verify 核验与 bisect 二分定位；如需修复请由用户在 Web 界面复核后执行。",
                        null);
            }
            String jobCode = getString(args, "jobCode");
            String targetTable = getString(args, "targetTable");

            if ("verify".equals(mode)) {
                BucketFingerprintVerifyService.BucketVerifyReq req = new BucketFingerprintVerifyService.BucketVerifyReq();
                if (!jobCode.isEmpty()) req.setJobCode(jobCode);
                if (!targetTable.isEmpty()) req.setTargetTable(targetTable);
                req.setBucketCount(Integer.valueOf(clamp(getInt(args, "bucketCount", 16), 4, 64)));
                List<String> compareCols = getStringList(args, "compareColumns");
                if (!compareCols.isEmpty()) req.setCompareColumns(compareCols);

                BucketFingerprintVerifyService.BucketVerifyBatchResult res =
                        bucketFingerprintVerifyService.runBucketVerify(batchId, req);

                List<Map<String, Object>> tableViews = new ArrayList<Map<String, Object>>();
                if (res.getTables() != null) {
                    for (BucketFingerprintVerifyService.TableBucketVerifyResult tb : res.getTables()) {
                        if (tb == null) continue;
                        Map<String, Object> tm = new LinkedHashMap<String, Object>();
                        tm.put("jobCode", tb.getJobCode());
                        tm.put("jobName", tb.getJobName());
                        tm.put("targetTable", tb.getTargetTable());
                        tm.put("pkColumn", tb.getPkColumn());
                        tm.put("pkIsNumeric", Boolean.valueOf(tb.isPkIsNumeric()));
                        tm.put("status", tb.getStatus());
                        tm.put("passed", Boolean.valueOf(tb.isPassed()));
                        tm.put("sourceTotalRows", Long.valueOf(tb.getSourceTotalRows()));
                        tm.put("targetTotalRows", Long.valueOf(tb.getTargetTotalRows()));
                        tm.put("matchedBucketCount", Integer.valueOf(tb.getMatchedBucketCount()));
                        tm.put("mismatchBucketCount", Integer.valueOf(tb.getMismatchBucketCount()));
                        if (!isBlank(tb.getSkipReason())) tm.put("skipReason", tb.getSkipReason());
                        if (!isBlank(tb.getErrorMessage())) tm.put("errorMessage", tb.getErrorMessage());
                        if (tb.getCompareColumns() != null && !tb.getCompareColumns().isEmpty()) {
                            tm.put("compareColumns", tb.getCompareColumns());
                        }
                        if (tb.getWarnings() != null && !tb.getWarnings().isEmpty()) {
                            tm.put("warnings", tb.getWarnings());
                        }
                        if (tb.getBuckets() != null) {
                            List<Map<String, Object>> mismatchBuckets = new ArrayList<Map<String, Object>>();
                            for (BucketFingerprintVerifyService.BucketFingerprintItem bk : tb.getBuckets()) {
                                if (bk == null || !"MISMATCH".equalsIgnoreCase(bk.getStatus())) continue;
                                Map<String, Object> bm = new LinkedHashMap<String, Object>();
                                bm.put("bucketIndex", Integer.valueOf(bk.getBucketIndex()));
                                bm.put("minPk", bk.getMinPk());
                                bm.put("maxPk", bk.getMaxPk());
                                bm.put("minInclusive", Boolean.valueOf(bk.isMinInclusive()));
                                bm.put("maxInclusive", Boolean.valueOf(bk.isMaxInclusive()));
                                bm.put("sourceCount", Long.valueOf(bk.getSourceCount()));
                                bm.put("targetCount", Long.valueOf(bk.getTargetCount()));
                                bm.put("countDiff", Long.valueOf(bk.getCountDiff()));
                                if (!isBlank(bk.getMismatchSummary())) bm.put("mismatchSummary", bk.getMismatchSummary());
                                if (bk.getMismatchColumns() != null && !bk.getMismatchColumns().isEmpty()) {
                                    bm.put("mismatchColumns", bk.getMismatchColumns());
                                }
                                mismatchBuckets.add(bm);
                            }
                            if (!mismatchBuckets.isEmpty()) {
                                tm.put("mismatchBuckets", mismatchBuckets);
                            }
                        }
                        tableViews.add(tm);
                    }
                }
                Map<String, Object> out = new LinkedHashMap<String, Object>();
                out.put("mode", "verify");
                out.put("batchId", String.valueOf(batchId));
                out.put("batchNo", res.getBatchNo());
                out.put("sourceDbType", res.getSourceDbType());
                out.put("targetDbType", res.getTargetDbType());
                out.put("bucketCount", Integer.valueOf(res.getBucketCount()));
                out.put("verifiedTableCount", Integer.valueOf(res.getVerifiedTableCount()));
                out.put("passedTableCount", Integer.valueOf(res.getPassedTableCount()));
                out.put("mismatchTableCount", Integer.valueOf(res.getMismatchTableCount()));
                out.put("skippedTableCount", Integer.valueOf(res.getSkippedTableCount()));
                out.put("totalBucketCount", Integer.valueOf(res.getTotalBucketCount()));
                out.put("mismatchBucketCount", Integer.valueOf(res.getMismatchBucketCount()));
                out.put("totalSourceRows", Long.valueOf(res.getTotalSourceRows()));
                out.put("totalTargetRows", Long.valueOf(res.getTotalTargetRows()));
                out.put("allPassed", Boolean.valueOf(res.isAllPassed()));
                out.put("elapsedMs", Long.valueOf(res.getElapsedMs()));
                out.putAll(paginateList("tables", tableViews, page, pageSize));
                out.put("bisectTip", "发现异常桶后，可调用 scope=\"bucketVerify\", mode=\"bisect\", batchId=\"" + batchId
                        + "\", targetTable=..., minPk=..., maxPk=... 只读二分定位具体差异行（严禁自动回写）。");
                return out;
            }

            if ("bisect".equals(mode)) {
                String minPk = getString(args, "minPk");
                String maxPk = getString(args, "maxPk");
                if (targetTable.isEmpty() && jobCode.isEmpty()) {
                    throw new McpToolRecoveryException("MCP_ARG_REQUIRED",
                            "mode=\"bisect\" 必须提供 targetTable 或 jobCode", null);
                }
                requireNotBlank(minPk, "mode=\"bisect\" 必须提供 minPk");
                requireNotBlank(maxPk, "mode=\"bisect\" 必须提供 maxPk");

                BucketFingerprintVerifyService.BisectReq req = new BucketFingerprintVerifyService.BisectReq();
                if (!jobCode.isEmpty()) req.setJobCode(jobCode);
                if (!targetTable.isEmpty()) req.setTargetTable(targetTable);
                req.setMinPk(minPk);
                req.setMaxPk(maxPk);
                if (args.containsKey("pkIsNumeric") && args.get("pkIsNumeric") != null) {
                    req.setPkIsNumeric(Boolean.valueOf(getBool(args, "pkIsNumeric", false)));
                }
                req.setMinInclusive(Boolean.valueOf(getBool(args, "minInclusive", true)));
                req.setMaxInclusive(Boolean.valueOf(getBool(args, "maxInclusive", true)));
                req.setMaxDiffRows(Integer.valueOf(clamp(getInt(args, "maxDiffRows", 30), 1, 100)));

                BucketFingerprintVerifyService.BisectResult res =
                        bucketFingerprintVerifyService.bisectBucket(batchId, req);

                List<Map<String, Object>> compactDiffs = new ArrayList<Map<String, Object>>();
                if (res.getDiffRows() != null) {
                    for (BucketFingerprintVerifyService.DiffRowItem dr : res.getDiffRows()) {
                        if (dr == null) continue;
                        Map<String, Object> dm = new LinkedHashMap<String, Object>();
                        dm.put("pkValue", dr.getPkValue());
                        dm.put("diffType", dr.getDiffType());
                        if (!isBlank(dr.getSummary())) dm.put("summary", truncateStr(dr.getSummary(), 300));
                        if (dr.getDiffColumns() != null && !dr.getDiffColumns().isEmpty()) {
                            List<Map<String, Object>> dcols = new ArrayList<Map<String, Object>>();
                            for (BucketFingerprintVerifyService.ColumnDiffItem ci : dr.getDiffColumns()) {
                                if (ci == null) continue;
                                Map<String, Object> cm = new LinkedHashMap<String, Object>();
                                cm.put("col", ci.getCol());
                                cm.put("expected", truncateStr(ci.getExpected(), MAX_CELL_STR_LEN));
                                cm.put("actual", truncateStr(ci.getActual(), MAX_CELL_STR_LEN));
                                if (!isBlank(ci.getMappingMode())) cm.put("mappingMode", ci.getMappingMode());
                                dcols.add(cm);
                            }
                            dm.put("diffColumns", dcols);
                        }
                        compactDiffs.add(dm);
                    }
                }
                Map<String, Object> out = new LinkedHashMap<String, Object>();
                out.put("mode", "bisect");
                out.put("batchId", String.valueOf(batchId));
                out.put("jobCode", res.getJobCode());
                out.put("targetTable", res.getTargetTable());
                out.put("pkColumn", res.getPkColumn());
                out.put("pkIsNumeric", Boolean.valueOf(res.isPkIsNumeric()));
                out.put("minPk", res.getMinPk());
                out.put("maxPk", res.getMaxPk());
                out.put("totalSteps", Integer.valueOf(res.getTotalSteps()));
                out.put("prunedSteps", Integer.valueOf(res.getPrunedSteps()));
                out.put("leafInspections", Integer.valueOf(res.getLeafInspections()));
                out.put("maxDepthReached", Integer.valueOf(res.getMaxDepthReached()));
                out.put("totalDiffRows", Integer.valueOf(res.getTotalDiffRows()));
                out.put("missingCount", Integer.valueOf(res.getMissingCount()));
                out.put("extraCount", Integer.valueOf(res.getExtraCount()));
                out.put("valueMismatchCount", Integer.valueOf(res.getValueMismatchCount()));
                out.put("truncated", Boolean.valueOf(res.isTruncated()));
                out.put("leafTruncated", Boolean.valueOf(res.isLeafTruncated()));
                if (res.getWarnings() != null && !res.getWarnings().isEmpty()) out.put("warnings", res.getWarnings());
                out.put("elapsedMs", Long.valueOf(res.getElapsedMs()));
                if (res.getBisectPath() != null && !res.getBisectPath().isEmpty()) {
                    out.put("bisectPath", res.getBisectPath().size() > 30 ? res.getBisectPath().subList(0, 30) : res.getBisectPath());
                }
                out.put("diffRows", compactDiffs);
                out.put("safetyNote", "纯只读二分差异定位，未修改目标库任何数据；如需修复请由用户在 Web 界面确认操作。");
                return out;
            }

            throw new McpToolRecoveryException("MCP_ARG_INVALID",
                    "bucketVerify 不支持的 mode: " + mode + "，仅支持 verify 或 bisect（严禁 repair）", null);
        }

        if ("auditlogs".equals(scope)) {
            String module = getString(args, "module");
            String auditAction = getString(args, "auditAction");
            String clientIp = getString(args, "clientIp");
            AuditLogService.AuditPageResult pr = auditLogService.pageLogs(
                    clientIp.isEmpty() ? null : clientIp,
                    module.isEmpty() ? null : module,
                    auditAction.isEmpty() ? null : auditAction,
                    keyword.isEmpty() ? null : keyword, page, pageSize);
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("total", Long.valueOf(pr.getTotal()));
            out.put("page", Integer.valueOf(page));
            out.put("pageSize", Integer.valueOf(pageSize));
            out.put("records", pr.getRecords());
            return out;
        }

        throw new McpToolRecoveryException("MCP_ARG_INVALID", "不支持的 scope: " + scope, null);
    }

    // ==================== 6. mig_design_and_dryrun ====================

    @SuppressWarnings("unchecked")
    private Map<String, Object> handleDesignAndDryRun(Map<String, Object> args) throws Exception {
        String action = getString(args, "action").toLowerCase(Locale.ROOT);
        Long projectId = getLong(args, "projectId");
        Long jobId = getLong(args, "jobId");

        if ("automatch".equals(action)) {
            requireNotNull(projectId, "action=\"autoMatch\" 必须提供 projectId");
            String sourceTable = getString(args, "sourceTable");
            if (sourceTable.isEmpty()) sourceTable = getString(args, "table");
            String targetTable = getString(args, "targetTable");
            String sourceAlias = getString(args, "sourceAlias");
            requireNotBlank(sourceTable, "action=\"autoMatch\" 必须提供 sourceTable");
            requireNotBlank(targetTable, "action=\"autoMatch\" 必须提供 targetTable");
            MigProject project = projectService.getById(projectId);
            TableMeta srcMeta = metadataService.inspectTable(project.getSourceDsId(), project.getSourceSchema(), sourceTable);
            TableMeta tgtMeta = metadataService.inspectTable(project.getTargetDsId(), project.getTargetSchema(), targetTable);
            List<MappingJobService.ColBrief> srcBriefs = toColBriefs(srcMeta.getColumns(), sourceAlias);
            List<MappingJobService.ColBrief> tgtBriefs = toColBriefs(tgtMeta.getColumns(), null);
            List<MappingJobService.AutoMatchPair> pairs = mappingJobService.autoMatch(srcBriefs, tgtBriefs, sourceTable, targetTable);
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("sourceTable", sourceTable);
            out.put("targetTable", targetTable);
            out.put("matchedCount", Integer.valueOf(pairs.size()));
            out.put("targetColumnCount", Integer.valueOf(tgtBriefs.size()));
            out.put("pairs", pairs);
            return out;
        }

        if ("batchpreview".equals(action)) {
            requireNotNull(projectId, "action=\"batchPreview\" 必须提供 projectId");
            boolean unmappedOnly = getBool(args, "unmappedOnly", true);
            boolean matchedOnly = getBool(args, "matchedOnly", false);
            String keyword = getString(args, "keyword");
            int page = Math.max(1, getInt(args, "page", 1));
            int pageSize = clamp(getInt(args, "pageSize", 30), 1, 100);

            MappingJobService.BatchPreviewResult preview = mappingJobService.batchPreview(projectId);
            int mappedCnt = 0;
            int ignoredCnt = 0;
            int unmappedCnt = 0;
            int unmappedMatchedCnt = 0;
            int highConfCnt = 0;
            List<Map<String, Object>> filtered = new ArrayList<Map<String, Object>>();
            if (preview.getItems() != null) {
                for (MappingJobService.BatchPreviewItem it : preview.getItems()) {
                    if (it.isAlreadyMapped()) {
                        mappedCnt++;
                    } else if (it.isIgnored()) {
                        ignoredCnt++;
                    } else {
                        unmappedCnt++;
                        if (it.getMatchedTargetTable() != null && !it.getMatchedTargetTable().isEmpty()) {
                            unmappedMatchedCnt++;
                            if (it.getMatchScore() != null && it.getMatchScore().intValue() >= 90) {
                                highConfCnt++;
                            }
                        }
                    }
                    if (unmappedOnly && (it.isAlreadyMapped() || it.isIgnored())) continue;
                    if (matchedOnly && isBlank(it.getMatchedTargetTable())) continue;
                    if (!matchesFuzzy(keyword, it.getSourceTable(), it.getSourceComment(), it.getMatchedTargetTable())) {
                        continue;
                    }
                    Map<String, Object> row = new LinkedHashMap<String, Object>();
                    row.put("sourceTable", it.getSourceTable());
                    if (!isBlank(it.getSourceComment())) row.put("sourceComment", it.getSourceComment());
                    if (it.getEstimatedRows() != null) row.put("rows", it.getEstimatedRows());
                    row.put("matchedTargetTable", it.getMatchedTargetTable());
                    row.put("matchReason", it.getMatchReason());
                    row.put("matchScore", it.getMatchScore());
                    if (!isBlank(it.getMatchDetail())) row.put("matchDetail", it.getMatchDetail());
                    if (it.isAlreadyMapped()) row.put("alreadyMapped", Boolean.TRUE);
                    if (it.isIgnored()) row.put("ignored", Boolean.TRUE);
                    if (it.getCandidates() != null && !it.getCandidates().isEmpty()
                            && (it.getMatchScore() == null || it.getMatchScore().intValue() < 90)) {
                        List<Map<String, Object>> cands = new ArrayList<Map<String, Object>>();
                        for (MappingJobService.TableCandidateVo c : it.getCandidates()) {
                            Map<String, Object> cm = new LinkedHashMap<String, Object>();
                            cm.put("table", c.getTableName());
                            cm.put("score", c.getScore());
                            cm.put("reason", c.getReason());
                            cands.add(cm);
                        }
                        row.put("candidates", cands);
                    }
                    filtered.add(row);
                }
            }
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("projectId", String.valueOf(projectId));
            out.put("totalSourceTables", Integer.valueOf(preview.getItems() != null ? preview.getItems().size() : 0));
            out.put("totalTargetTables", Integer.valueOf(preview.getTargetTables() != null ? preview.getTargetTables().size() : 0));
            out.put("alreadyMappedCount", Integer.valueOf(mappedCnt));
            out.put("ignoredCount", Integer.valueOf(ignoredCnt));
            out.put("unmappedCount", Integer.valueOf(unmappedCnt));
            out.put("unmappedMatchedCount", Integer.valueOf(unmappedMatchedCnt));
            out.put("unmappedHighConfidenceCount", Integer.valueOf(highConfCnt));
            out.putAll(paginateList("items", filtered, page, pageSize));
            if (unmappedCnt > 0) {
                out.put("nextStepTip", "确认高置信度匹配表后，可调用 mig_batch_generate_jobs(projectId=\"" + projectId
                        + "\", autoSelectMatched=true, minMatchScore=90, validateOnly=true) 预览或批量生成 1:1 任务。");
            } else {
                out.put("nextStepTip", "源表已全部映射或标记忽略，无需再批量生成 1:1 任务。");
            }
            return out;
        }

        if ("previewddl".equals(action)) {
            requireNotNull(projectId, "action=\"previewDdl\" 必须提供 projectId");
            List<String> reqTables = getStringList(args, "sourceTables");
            if (reqTables.isEmpty()) reqTables = getStringList(args, "tables");
            if (reqTables.isEmpty()) {
                String single = getString(args, "sourceTable");
                if (single.isEmpty()) single = getString(args, "table");
                if (!single.isEmpty()) reqTables = Collections.singletonList(single);
            }
            if (reqTables.isEmpty()) {
                throw new McpToolRecoveryException("MCP_ARG_REQUIRED",
                        "action=\"previewDdl\" 必须提供 sourceTables（或 sourceTable）",
                        McpSchemaBuilder.example("hint", "请先用 mig_inspect_metadata(projectId=..., side=\"source\", action=\"tables\") 查询源表名"));
            }
            List<String> dedup = new ArrayList<String>(new LinkedHashSet<String>(reqTables));
            boolean truncatedTables = dedup.size() > MAX_DDL_PREVIEW_TABLES;
            if (truncatedTables) {
                dedup = dedup.subList(0, MAX_DDL_PREVIEW_TABLES);
            }

            DdlMigrationService.DdlPreviewReq ddlReq = new DdlMigrationService.DdlPreviewReq();
            ddlReq.setSourceTables(dedup);
            double scale = getDouble(args, "varcharScale", 1.5);
            if (scale >= 1.0 && scale <= 4.0) {
                ddlReq.setVarcharScale(Double.valueOf(scale));
            }
            String prefix = getString(args, "targetTablePrefix");
            if (!prefix.isEmpty()) ddlReq.setTargetTablePrefix(prefix);
            String casePolicy = getString(args, "casePolicy");
            if (!casePolicy.isEmpty()) ddlReq.setCasePolicy(casePolicy.toUpperCase(Locale.ROOT));
            boolean includeComments = getBool(args, "includeComments", true);
            boolean includeIndexes = getBool(args, "includeIndexes", true);
            ddlReq.setIncludeComments(Boolean.valueOf(includeComments));

            List<DdlMigrationService.DdlTablePreview> previews = ddlMigrationService.preview(projectId, ddlReq);
            int existingCount = 0;
            List<Map<String, Object>> outList = new ArrayList<Map<String, Object>>(previews.size());
            for (DdlMigrationService.DdlTablePreview p : previews) {
                if (p.isTargetExists()) existingCount++;
                Map<String, Object> pm = new LinkedHashMap<String, Object>();
                pm.put("sourceTable", p.getSourceTable());
                pm.put("targetTable", p.getTargetTable());
                pm.put("targetExists", Boolean.valueOf(p.isTargetExists()));
                pm.put("columnCount", Integer.valueOf(p.getColumnCount()));
                pm.put("indexCount", Integer.valueOf(p.getIndexCount()));
                pm.put("createTableDdl", p.getCreateTableDdl());
                if (includeComments && p.getCommentDdls() != null && !p.getCommentDdls().isEmpty()) {
                    pm.put("commentDdls", p.getCommentDdls());
                }
                if (includeIndexes && p.getCreateIndexDdls() != null && !p.getCreateIndexDdls().isEmpty()) {
                    pm.put("createIndexDdls", p.getCreateIndexDdls());
                }
                outList.add(pm);
            }
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("projectId", String.valueOf(projectId));
            out.put("tableCount", Integer.valueOf(outList.size()));
            out.put("existingTargetCount", Integer.valueOf(existingCount));
            out.put("missingTargetCount", Integer.valueOf(outList.size() - existingCount));
            if (truncatedTables) {
                out.put("note", "单次最多预览 " + MAX_DDL_PREVIEW_TABLES + " 张表，已自动截取前 " + MAX_DDL_PREVIEW_TABLES + " 张");
            }
            out.put("safetyNote", "纯只读 DDL 预览，未在目标库执行任何建表或建索引语句；可将 SQL 交由 DBA 或在 Web 界面确认执行。");
            out.put("previews", outList);
            return out;
        }

        if ("profilecolumn".equals(action)) {
            requireNotNull(projectId, "action=\"profileColumn\" 必须提供 projectId");
            String side = getString(args, "side");
            if (side.isEmpty()) side = "source";
            String tbl = getString(args, "sourceTable");
            if (tbl.isEmpty()) tbl = getString(args, "table");
            if (tbl.isEmpty() && "target".equalsIgnoreCase(side)) tbl = getString(args, "targetTable");
            requireNotBlank(tbl, "action=\"profileColumn\" 必须提供 sourceTable（或 table）");
            List<String> cols = getStringList(args, "columns");
            if (cols.isEmpty()) cols = getStringList(args, "cols");
            int sampleLim = getNullableInt(args, "sampleSize") != null
                    ? getInt(args, "sampleSize", 5000)
                    : getInt(args, "limit", 5000);
            MigProject project = projectService.getById(projectId);
            return semanticAnalyzer.profileColumns(project, side, tbl, cols, sampleLim);
        }

        if ("unionalign".equals(action)) {
            requireNotNull(projectId, "action=\"unionAlign\" 必须提供 projectId");
            List<String> unionTables = getStringList(args, "unionTables");
            if (unionTables.isEmpty()) unionTables = getStringList(args, "tables");
            if (unionTables.isEmpty()) unionTables = getStringList(args, "sourceTables");
            if (unionTables.size() < 2) {
                throw new McpToolRecoveryException("MCP_ARG_INVALID", "unionAlign 至少需要 2 张源表（unionTables）", null);
            }
            MigProject project = projectService.getById(projectId);
            Map<String, TableMeta> metaMap = metadataService.inspectTablesBatch(
                    project.getSourceDsId(), project.getSourceSchema(), unionTables);
            UnionColumnAligner.UnionAlignRequest req = new UnionColumnAligner.UnionAlignRequest();
            for (String tbl : unionTables) {
                TableMeta tm = findTableMetaIgnoreCase(metaMap, tbl);
                if (tm == null) {
                    throw new McpToolRecoveryException("TABLE_NOT_FOUND", "源库中未找到表: " + tbl, null);
                }
                UnionColumnAligner.SourceTableInput st = new UnionColumnAligner.SourceTableInput();
                st.setTableName(tm.getTableName());
                st.setColumns(tm.getColumns());
                req.getTables().add(st);
            }
            String targetTable = getString(args, "targetTable");
            if (!targetTable.isEmpty()) {
                TableMeta tgtMeta = metadataService.inspectTable(project.getTargetDsId(), project.getTargetSchema(), targetTable);
                req.setTargetTableName(tgtMeta.getTableName());
                req.setTargetColumns(tgtMeta.getColumns());
            }
            UnionColumnAligner.UnionAlignResult aligned = mappingJobService.unionAlign(req);
            return objectMapper.convertValue(aligned, Map.class);
        }

        if ("validatedsl".equals(action)) {
            MappingJobDsl dsl = parseDslArg(args.get("dsl"));
            if (dsl == null && jobId != null) {
                MigMappingJob job = mappingJobService.getById(jobId);
                dsl = parseDslQuietly(job.getDslJson());
                if (projectId == null) projectId = job.getProjectId();
            }
            if (dsl == null) {
                throw new McpToolRecoveryException("MCP_ARG_REQUIRED", "validateDsl 必须提供 dsl 对象或 jobId", null);
            }
            MigProject project = null;
            if (projectId != null) {
                project = projectService.getById(projectId);
                fillMissingSchemas(dsl, project);
            }
            Map<String, Object> rep = runStrictValidationReport(project, dsl);
            int errorCount = Boolean.TRUE.equals(rep.get("valid")) ? 0 : 1;
            int warnCount = 0;
            if (project != null) {
                Map<String, Object> lint = semanticAnalyzer.lintDsl(project, dsl);
                rep.put("semanticLint", lint);
                Object rawWarnings = lint.get("warnings");
                if (rawWarnings instanceof List) {
                    List<Map<String, Object>> structuredIssues = new ArrayList<Map<String, Object>>();
                    for (Object wObj : (List<?>) rawWarnings) {
                        if (wObj == null) continue;
                        String msg = String.valueOf(wObj).trim();
                        if (msg.isEmpty()) continue;
                        Map<String, Object> issue = buildStructuredLintIssue(msg, dsl, null);
                        if ("ERROR".equals(issue.get("severity"))) {
                            errorCount++;
                        } else {
                            warnCount++;
                        }
                        structuredIssues.add(issue);
                    }
                    if (!structuredIssues.isEmpty()) {
                        rep.put("issues", structuredIssues);
                    }
                }
            }
            rep.put("errorCount", Integer.valueOf(errorCount));
            rep.put("warnCount", Integer.valueOf(warnCount));
            rep.put("validationSummary", errorCount == 0 && warnCount == 0
                    ? "严格校验与语义体检全部通过（0 错误，0 警告）"
                    : ("发现 " + errorCount + " 个阻断级错误（ERROR）、" + warnCount + " 个提示级警告（WARN）"));
            return rep;
        }

        if ("batchlint".equals(action)) {
            requireNotNull(projectId, "action=\"batchLint\" 必须提供 projectId");
            boolean issuesOnly = getBool(args, "issuesOnly", true);
            int page = Math.max(1, getInt(args, "page", 1));
            int pageSize = clamp(getInt(args, "pageSize", 30), 1, 100);
            List<String> reqJobIdStrs = getStringList(args, "jobIds");
            Set<Long> filterIds = null;
            if (!reqJobIdStrs.isEmpty()) {
                filterIds = new LinkedHashSet<Long>();
                for (String s : reqJobIdStrs) {
                    try {
                        filterIds.add(Long.valueOf(s.trim()));
                    } catch (NumberFormatException ignored) {
                    }
                }
            }

            MigProject project = projectService.getById(projectId);
            List<MigMappingJob> allJobs = mappingJobService.listByProject(projectId);
            Set<String> dictCodesUpper = dictService.listDictCodesUpper(projectId);
            Map<String, String> idDomainProducerCode = buildIdDomainProducerCodeMap(allJobs);

            // Batch prefetch target metas across selected jobs to keep batchLint fast
            Map<String, Set<String>> tgtTablesBySchema = new LinkedHashMap<String, Set<String>>();
            List<MigMappingJob> selectedJobs = new ArrayList<MigMappingJob>();
            Map<Long, MappingJobDsl> parsedDsls = new HashMap<Long, MappingJobDsl>();
            for (MigMappingJob job : allJobs) {
                if (job == null) continue;
                if (filterIds != null && !filterIds.contains(job.getId())) continue;
                selectedJobs.add(job);
                MappingJobDsl dsl = parseDslQuietly(job.getDslJson());
                if (dsl != null) {
                    parsedDsls.put(job.getId(), dsl);
                    if (dsl.getTargets() != null) {
                        for (MappingJobDsl.TargetTableSpec t : dsl.getTargets()) {
                            if (t == null || isBlank(t.getTable())) continue;
                            String sc = !isBlank(t.getSchema()) ? t.getSchema().trim() : safeStr(project.getTargetSchema());
                            tgtTablesBySchema.computeIfAbsent(sc, k -> new LinkedHashSet<String>()).add(t.getTable().trim());
                        }
                    }
                }
            }
            Map<String, TableMeta> prefetchedTargetMetas = new HashMap<String, TableMeta>();
            for (Map.Entry<String, Set<String>> en : tgtTablesBySchema.entrySet()) {
                try {
                    Map<String, TableMeta> batchMeta = metadataService.inspectTablesBatch(
                            project.getTargetDsId(), en.getKey().isEmpty() ? null : en.getKey(),
                            new ArrayList<String>(en.getValue()), false);
                    if (batchMeta != null) {
                        for (Map.Entry<String, TableMeta> me : batchMeta.entrySet()) {
                            if (me.getKey() != null && me.getValue() != null) {
                                prefetchedTargetMetas.put(me.getKey().trim().toLowerCase(Locale.ROOT), me.getValue());
                            }
                        }
                    }
                } catch (Exception ignored) {
                }
            }

            int totalJobs = 0;
            int passedJobs = 0;
            int errorJobs = 0;
            int warningJobs = 0;
            List<Map<String, Object>> resultRows = new ArrayList<Map<String, Object>>();

            for (MigMappingJob job : selectedJobs) {
                totalJobs++;
                List<Map<String, Object>> issues = new ArrayList<Map<String, Object>>();
                int errCnt = 0;
                int warnCnt = 0;
                MappingJobDsl dsl = parsedDsls.get(job.getId());
                if (dsl == null) {
                    errCnt++;
                    Map<String, Object> parseErr = new LinkedHashMap<String, Object>();
                    parseErr.put("severity", "ERROR");
                    parseErr.put("code", "DSL_PARSE");
                    parseErr.put("message", "DSL 为空或 JSON 解析失败");
                    issues.add(parseErr);
                } else {
                    try {
                        MappingJobService.validateDslStrict(dsl, exprValidator, dictCodesUpper, prefetchedTargetMetas);
                    } catch (BizException be) {
                        errCnt++;
                        Map<String, Object> strictIssue = new LinkedHashMap<String, Object>();
                        strictIssue.put("severity", "ERROR");
                        strictIssue.put("code", "DSL_STRICT");
                        strictIssue.put("message", be.getMessage());
                        issues.add(strictIssue);
                    }
                    try {
                        Map<String, Object> rawLint = semanticAnalyzer.lintDsl(project, dsl);
                        Object rw = rawLint.get("warnings");
                        if (rw instanceof List) {
                            for (Object wObj : (List<?>) rw) {
                                if (wObj == null) continue;
                                String msg = String.valueOf(wObj).trim();
                                if (msg.isEmpty()) continue;
                                Map<String, Object> item = buildStructuredLintIssue(msg, dsl, idDomainProducerCode);
                                if ("ERROR".equals(item.get("severity"))) errCnt++;
                                else warnCnt++;
                                if (issues.size() < 15) {
                                    issues.add(item);
                                }
                            }
                        }
                    } catch (Exception lintEx) {
                        warnCnt++;
                        Map<String, Object> w = new LinkedHashMap<String, Object>();
                        w.put("severity", "WARN");
                        w.put("code", "LINT_RUNTIME");
                        w.put("message", "语义体检部分降级: " + lintEx.getMessage());
                        if (issues.size() < 15) issues.add(w);
                    }
                }
                boolean passed = (errCnt == 0 && warnCnt == 0);
                if (passed) {
                    passedJobs++;
                } else if (errCnt > 0) {
                    errorJobs++;
                } else {
                    warningJobs++;
                }
                if (!issuesOnly || !passed) {
                    Map<String, Object> jr = new LinkedHashMap<String, Object>();
                    jr.put("jobId", String.valueOf(job.getId()));
                    jr.put("jobCode", job.getJobCode());
                    jr.put("jobName", job.getJobName());
                    jr.put("enabled", job.getEnabled());
                    jr.put("passed", Boolean.valueOf(passed));
                    jr.put("errorCount", Integer.valueOf(errCnt));
                    jr.put("warningCount", Integer.valueOf(warnCnt));
                    if (!issues.isEmpty()) jr.put("issues", issues);
                    resultRows.add(jr);
                }
            }

            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("projectId", String.valueOf(projectId));
            out.put("totalJobs", Integer.valueOf(totalJobs));
            out.put("passedJobs", Integer.valueOf(passedJobs));
            out.put("errorJobs", Integer.valueOf(errorJobs));
            out.put("warningJobs", Integer.valueOf(warningJobs));
            out.put("issuesOnly", Boolean.valueOf(issuesOnly));
            out.putAll(paginateList("results", resultRows, page, pageSize));
            return out;
        }

        if ("chaosscan".equals(action)) {
            requireNotNull(projectId, "action=\"chaosScan\" 必须提供 projectId");
            String scanMode = getString(args, "scanMode").toUpperCase(Locale.ROOT);
            if (!"FULL_SCAN".equals(scanMode)) scanMode = PreflightChaosService.MODE_FAST_SAMPLE;
            int sampleSize = clamp(getInt(args, "sampleSize", 5000), 100, 50000);
            boolean includeWidenDdl = getBool(args, "includeWidenDdl", false);
            int page = Math.max(1, getInt(args, "page", 1));
            int pageSize = clamp(getInt(args, "pageSize", 30), 1, 100);

            List<String> reqJobIdStrs = getStringList(args, "jobIds");
            List<String> reqSourceTables = getStringList(args, "sourceTables");
            if (reqSourceTables.isEmpty()) reqSourceTables = getStringList(args, "tables");
            if (reqSourceTables.isEmpty()) {
                String singleTbl = getString(args, "sourceTable");
                if (!singleTbl.isEmpty()) reqSourceTables = Collections.singletonList(singleTbl);
            }
            Set<String> sourceTableFilterLower = new HashSet<String>();
            for (String t : reqSourceTables) {
                sourceTableFilterLower.add(t.trim().toLowerCase(Locale.ROOT));
            }

            List<Long> resolvedJobIds = new ArrayList<Long>();
            for (String s : reqJobIdStrs) {
                try {
                    resolvedJobIds.add(Long.valueOf(s.trim()));
                } catch (NumberFormatException ignored) {
                }
            }
            if (resolvedJobIds.isEmpty() && !sourceTableFilterLower.isEmpty()) {
                List<MigMappingJob> allJobs = mappingJobService.listByProject(projectId);
                for (MigMappingJob j : allJobs) {
                    if (j == null || isBlank(j.getDslJson())) continue;
                    MappingJobDsl d = parseDslQuietly(j.getDslJson());
                    if (d != null && dslReferencesAnySourceTable(d, sourceTableFilterLower)) {
                        resolvedJobIds.add(j.getId());
                    }
                }
                if (resolvedJobIds.isEmpty()) {
                    Map<String, Object> empty = new LinkedHashMap<String, Object>();
                    empty.put("projectId", String.valueOf(projectId));
                    empty.put("scannedJobs", Integer.valueOf(0));
                    empty.put("totalRisks", Integer.valueOf(0));
                    empty.put("risks", Collections.emptyList());
                    empty.put("hint", "未找到引用指定源表 " + reqSourceTables + " 的映射任务，无法执行映射列级极值体检。");
                    return empty;
                }
            }

            PreflightChaosService.ChaosScanReq scanReq = new PreflightChaosService.ChaosScanReq();
            scanReq.setMode(scanMode);
            scanReq.setSampleLimit(Integer.valueOf(sampleSize));
            if (!resolvedJobIds.isEmpty()) {
                scanReq.setJobIds(resolvedJobIds);
            }

            PreflightChaosService.ChaosScanReport report = preflightChaosService.runChaosScan(projectId, scanReq);
            List<PreflightChaosService.ChaosRiskItem> matchedRisks = new ArrayList<PreflightChaosService.ChaosRiskItem>();
            if (report.getRisks() != null) {
                for (PreflightChaosService.ChaosRiskItem r : report.getRisks()) {
                    if (r == null) continue;
                    if (!sourceTableFilterLower.isEmpty()
                            && !sourceTableFilterLower.contains(safeStr(r.getSourceTable()).toLowerCase(Locale.ROOT))) {
                        continue;
                    }
                    matchedRisks.add(r);
                }
            }

            List<Map<String, Object>> riskViews = new ArrayList<Map<String, Object>>(matchedRisks.size());
            for (PreflightChaosService.ChaosRiskItem r : matchedRisks) {
                Map<String, Object> rm = new LinkedHashMap<String, Object>();
                rm.put("riskType", r.getRiskType());
                rm.put("severity", r.getSeverity());
                rm.put("jobId", r.getJobId() != null ? String.valueOf(r.getJobId()) : null);
                rm.put("jobCode", r.getJobCode());
                rm.put("sourceTable", r.getSourceTable());
                rm.put("sourceColumn", r.getSourceColumn());
                rm.put("targetTable", r.getTargetTable());
                rm.put("targetColumn", r.getTargetColumn());
                rm.put("affectedRows", Long.valueOf(r.getAffectedRows()));
                rm.put("measuredValue", r.getMeasuredValue());
                rm.put("targetLimit", r.getTargetLimit());
                if (r.getRecommendedLength() != null) rm.put("recommendedLength", r.getRecommendedLength());
                if (r.getRecommendedPrecision() != null) rm.put("recommendedPrecision", r.getRecommendedPrecision());
                if (r.getRecommendedScale() != null) rm.put("recommendedScale", r.getRecommendedScale());
                rm.put("canWidenDdl", Boolean.valueOf(r.isCanWidenDdl()));
                if (!isBlank(r.getSuggestedAction())) rm.put("suggestedAction", r.getSuggestedAction());
                rm.put("message", r.getMessage());
                riskViews.add(rm);
            }

            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("projectId", String.valueOf(projectId));
            out.put("sourceDbType", report.getSourceDbType());
            out.put("targetDbType", report.getTargetDbType());
            out.put("scanMode", report.getScanMode());
            out.put("sampleLimit", Integer.valueOf(report.getSampleLimit()));
            out.put("scannedJobs", Integer.valueOf(report.getScannedJobs()));
            out.put("scannedTables", Integer.valueOf(report.getScannedTables()));
            out.put("scannedColumns", Integer.valueOf(report.getScannedColumns()));
            out.put("scannedRows", Long.valueOf(report.getScannedRows()));
            out.put("totalRisks", Integer.valueOf(matchedRisks.size()));
            out.put("highRiskCount", Integer.valueOf(report.getHighRiskCount()));
            out.put("mediumRiskCount", Integer.valueOf(report.getMediumRiskCount()));
            out.put("riskTypeCounts", report.getRiskTypeCounts());
            out.put("elapsedMs", Long.valueOf(report.getElapsedMs()));
            out.putAll(paginateList("risks", riskViews, page, pageSize));
            if (report.getWarnings() != null && !report.getWarnings().isEmpty()) {
                out.put("warnings", report.getWarnings().size() > 20 ? report.getWarnings().subList(0, 20) : report.getWarnings());
            }

            if (includeWidenDdl) {
                PreflightChaosService.WidenDdlReq widenReq = new PreflightChaosService.WidenDdlReq();
                for (PreflightChaosService.ChaosRiskItem r : matchedRisks) {
                    if (!r.isCanWidenDdl()) continue;
                    if (widenReq.getItems().size() >= 30) break;
                    PreflightChaosService.WidenDdlItemReq wi = new PreflightChaosService.WidenDdlItemReq();
                    wi.setTargetSchema(r.getTargetSchema());
                    wi.setTargetTable(r.getTargetTable());
                    wi.setTargetColumn(r.getTargetColumn());
                    wi.setRecommendedLength(r.getRecommendedLength());
                    wi.setMeasuredLength(r.getMeasuredLength());
                    wi.setRecommendedPrecision(r.getRecommendedPrecision());
                    wi.setRecommendedScale(r.getRecommendedScale());
                    wi.setCanonicalType(r.getCanonicalType());
                    wi.setCharUsed(r.getCharUsed());
                    widenReq.getItems().add(wi);
                }
                if (!widenReq.getItems().isEmpty()) {
                    PreflightChaosService.WidenDdlReport ddlRep = preflightChaosService.generateWidenDdl(projectId, widenReq);
                    Map<String, Object> ddlMap = new LinkedHashMap<String, Object>();
                    ddlMap.put("targetDialect", ddlRep.getTargetDialect());
                    ddlMap.put("statementCount", Integer.valueOf(ddlRep.getStatementCount()));
                    ddlMap.put("combinedSql", ddlRep.getCombinedSql());
                    ddlMap.put("statements", ddlRep.getStatements());
                    out.put("widenDdl", ddlMap);
                }
            }
            out.put("safetyNote", "纯只读极值体检与扩列 DDL 预览，未修改任何任务配置（不调用 applyFixes）也未在目标库执行 DDL。");
            return out;
        }

        if ("discoverimplicitfk".equals(action)) {
            requireNotNull(projectId, "action=\"discoverImplicitFk\" 必须提供 projectId");
            int sampleSize = clamp(getInt(args, "sampleSize", 300), 50, 1000);
            double minConfidence = Math.max(0.1, Math.min(1.0, getDouble(args, "minConfidence", 0.55)));
            boolean onlyMappedTables = getBool(args, "onlyMappedTables", true);
            boolean refresh = getBool(args, "refresh", false);
            boolean checkOrphans = getBool(args, "checkOrphans", false);
            String keyword = getString(args, "keyword");
            int page = Math.max(1, getInt(args, "page", 1));
            int pageSize = clamp(getInt(args, "pageSize", 30), 1, 100);

            ImplicitFkDiscoveryService.DiscoverRequest req = new ImplicitFkDiscoveryService.DiscoverRequest();
            req.setSampleSize(Integer.valueOf(sampleSize));
            req.setMinConfidence(Double.valueOf(minConfidence));
            req.setOnlyMappedTables(Boolean.valueOf(onlyMappedTables));
            req.setForceRefresh(Boolean.valueOf(refresh));

            ImplicitFkDiscoveryService.DiscoverResponse resp = implicitFkDiscoveryService.discover(projectId, req);
            List<ImplicitFkDiscoveryService.ImplicitFkRelation> matchedRels = new ArrayList<ImplicitFkDiscoveryService.ImplicitFkRelation>();
            List<Map<String, Object>> relViews = new ArrayList<Map<String, Object>>();
            if (resp.getRelations() != null) {
                for (ImplicitFkDiscoveryService.ImplicitFkRelation r : resp.getRelations()) {
                    if (r == null) continue;
                    if (!matchesFuzzy(keyword, r.getChildTable(), r.getChildColumn(), r.getParentTable(), r.getParentColumn(), r.getChildJobCode(), r.getParentJobCode())) {
                        continue;
                    }
                    matchedRels.add(r);
                    Map<String, Object> rm = new LinkedHashMap<String, Object>();
                    rm.put("childTable", r.getChildTable());
                    rm.put("childColumn", r.getChildColumn());
                    rm.put("parentTable", r.getParentTable());
                    rm.put("parentColumn", r.getParentColumn());
                    rm.put("physicalFk", Boolean.valueOf(r.isPhysicalFk()));
                    rm.put("confidence", Double.valueOf(r.getConfidence()));
                    rm.put("inclusionRatio", Double.valueOf(r.getInclusionRatio()));
                    rm.put("orphanRatio", Double.valueOf(r.getOrphanRatio()));
                    rm.put("orphanSampleCount", Integer.valueOf(r.getOrphanSampleCount()));
                    if (!isBlank(r.getChildJobCode())) rm.put("childJobCode", r.getChildJobCode());
                    if (!isBlank(r.getParentJobCode())) rm.put("parentJobCode", r.getParentJobCode());
                    rm.put("alreadyInDag", Boolean.valueOf(r.isAlreadyInDag()));
                    if (r.isWouldCreateCycle()) rm.put("wouldCreateCycle", Boolean.TRUE);
                    rm.put("canApplyDep", Boolean.valueOf(r.isCanApplyDep()));
                    if (!isBlank(r.getRecommendedIdLookupExpr())) rm.put("recommendedIdLookupExpr", r.getRecommendedIdLookupExpr());
                    if (r.getSampleOrphanValues() != null && !r.getSampleOrphanValues().isEmpty()) {
                        rm.put("sampleOrphanValues", r.getSampleOrphanValues().size() > 5
                                ? r.getSampleOrphanValues().subList(0, 5) : r.getSampleOrphanValues());
                    }
                    relViews.add(rm);
                }
            }

            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("projectId", String.valueOf(projectId));
            out.put("sourceSchema", resp.getSourceSchema());
            out.put("sourceDbType", resp.getSourceDbType());
            out.put("fromCache", Boolean.valueOf(resp.isFromCache()));
            out.put("totalTablesScanned", Integer.valueOf(resp.getTotalTablesScanned()));
            out.put("discoveredCount", Integer.valueOf(resp.getDiscoveredCount()));
            out.put("actionableDepCount", Integer.valueOf(resp.getActionableDepCount()));
            out.put("alreadyInDagCount", Integer.valueOf(resp.getAlreadyInDagCount()));
            out.put("orphanRiskCount", Integer.valueOf(resp.getOrphanRiskCount()));
            out.put("physicalFkCount", Integer.valueOf(resp.getPhysicalFkCount()));
            out.put("elapsedMs", Long.valueOf(resp.getElapsedMs()));
            out.putAll(paginateList("relations", relViews, page, pageSize));

            if (checkOrphans && !matchedRels.isEmpty()) {
                List<ImplicitFkDiscoveryService.ImplicitFkRelation> orphanTargets = new ArrayList<ImplicitFkDiscoveryService.ImplicitFkRelation>();
                for (ImplicitFkDiscoveryService.ImplicitFkRelation r : matchedRels) {
                    if (r.getOrphanSampleCount() > 0) {
                        orphanTargets.add(r);
                        if (orphanTargets.size() >= 5) break;
                    }
                }
                if (orphanTargets.isEmpty()) {
                    for (int i = 0; i < Math.min(3, matchedRels.size()); i++) {
                        orphanTargets.add(matchedRels.get(i));
                    }
                }
                List<Map<String, Object>> orphanReports = new ArrayList<Map<String, Object>>();
                for (ImplicitFkDiscoveryService.ImplicitFkRelation r : orphanTargets) {
                    try {
                        ImplicitFkDiscoveryService.OrphanScanRequest oReq = new ImplicitFkDiscoveryService.OrphanScanRequest();
                        oReq.setChildTable(r.getChildTable());
                        oReq.setChildColumn(r.getChildColumn());
                        oReq.setParentTable(r.getParentTable());
                        oReq.setParentColumn(r.getParentColumn());
                        oReq.setSampleLimit(Integer.valueOf(10));
                        ImplicitFkDiscoveryService.OrphanScanResponse oRes = implicitFkDiscoveryService.scanOrphans(projectId, oReq);
                        Map<String, Object> om = new LinkedHashMap<String, Object>();
                        om.put("childTable", oRes.getChildTable());
                        om.put("childColumn", oRes.getChildColumn());
                        om.put("parentTable", oRes.getParentTable());
                        om.put("parentColumn", oRes.getParentColumn());
                        om.put("orphanRowCount", Long.valueOf(oRes.getOrphanRowCount()));
                        om.put("distinctOrphanKeyCount", Long.valueOf(oRes.getDistinctOrphanKeyCount()));
                        om.put("countExact", Boolean.valueOf(oRes.isCountExact()));
                        om.put("countCapped", Boolean.valueOf(oRes.isCountCapped()));
                        om.put("samples", oRes.getSamples());
                        orphanReports.add(om);
                    } catch (Exception ex) {
                        Map<String, Object> oErr = new LinkedHashMap<String, Object>();
                        oErr.put("childTable", r.getChildTable());
                        oErr.put("childColumn", r.getChildColumn());
                        oErr.put("parentTable", r.getParentTable());
                        oErr.put("error", ex.getMessage());
                        orphanReports.add(oErr);
                    }
                }
                out.put("orphanReports", orphanReports);
            }
            out.put("safetyNote", "纯只读隐式外键嗅探与孤儿数据扫描，未自动修改任何任务 dependsOn 依赖关系。");
            return out;
        }

        if ("validatepostsql".equals(action)) {
            boolean explainCheck = getBool(args, "explainCheck", false);
            List<Map<String, Object>> sqlEntries = new ArrayList<Map<String, Object>>();

            Object rawList = args.get("postSqls");
            if (rawList instanceof Collection) {
                for (Object item : (Collection<?>) rawList) {
                    if (sqlEntries.size() >= 20) break;
                    if (item instanceof Map) {
                        sqlEntries.add((Map<String, Object>) item);
                    }
                }
            }
            String singleSql = getString(args, "sql");
            if (sqlEntries.isEmpty() && !singleSql.isEmpty()) {
                Map<String, Object> one = new LinkedHashMap<String, Object>();
                one.put("name", getString(args, "name"));
                one.put("phase", getString(args, "phase"));
                one.put("targetTable", getString(args, "targetTable"));
                one.put("targetSchema", getString(args, "targetSchema"));
                one.put("sql", singleSql);
                sqlEntries.add(one);
            }
            if (sqlEntries.isEmpty() && jobId != null) {
                MigMappingJob job = mappingJobService.getById(jobId);
                if (projectId == null) projectId = job.getProjectId();
                MappingJobDsl jobDsl = parseDslQuietly(job.getDslJson());
                if (jobDsl != null && jobDsl.getTargets() != null) {
                    for (MappingJobDsl.TargetTableSpec t : jobDsl.getTargets()) {
                        if (t == null || t.getPostSqls() == null) continue;
                        for (MappingJobDsl.PostSqlSpec ps : t.getPostSqls()) {
                            if (ps == null || sqlEntries.size() >= 20) continue;
                            Map<String, Object> e = new LinkedHashMap<String, Object>();
                            e.put("name", ps.getName());
                            e.put("phase", MappingJobDsl.normalizePostSqlPhase(ps.getPhase()));
                            e.put("targetTable", t.getTable());
                            e.put("targetSchema", t.getSchema());
                            e.put("sql", ps.getSql());
                            sqlEntries.add(e);
                        }
                    }
                }
            }
            if (sqlEntries.isEmpty()) {
                throw new McpToolRecoveryException("MCP_ARG_REQUIRED",
                        "action=\"validatePostSql\" 必须提供 sql、postSqls 数组或包含 postSqls 的 jobId", null);
            }

            MigProject project = null;
            MigDatasource tgtDs = null;
            DbDialect tgtDialect = null;
            if (projectId != null) {
                project = projectService.getById(projectId);
                if (explainCheck) {
                    tgtDs = datasourceService.getEntityRaw(project.getTargetDsId());
                    tgtDialect = dialectRegistry.get(tgtDs.getDbType());
                }
            } else if (explainCheck) {
                throw new McpToolRecoveryException("MCP_ARG_REQUIRED",
                        "开启 explainCheck=true 对目标库做 EXPLAIN 语法预检时必须提供 projectId（或 jobId）", null);
            }

            int validCount = 0;
            int invalidCount = 0;
            List<Map<String, Object>> results = new ArrayList<Map<String, Object>>(sqlEntries.size());
            for (int i = 0; i < sqlEntries.size(); i++) {
                Map<String, Object> entry = sqlEntries.get(i);
                String sql = getString(entry, "sql");
                String tTable = getString(entry, "targetTable");
                if (tTable.isEmpty()) tTable = getString(args, "targetTable");
                String tSchema = getString(entry, "targetSchema");
                if (tSchema.isEmpty()) tSchema = getString(args, "targetSchema");
                if (tSchema.isEmpty() && project != null) tSchema = safeStr(project.getTargetSchema());
                String phase = MappingJobDsl.normalizePostSqlPhase(getString(entry, "phase"));
                String name = getString(entry, "name");

                PostSqlExecutor.PostSqlValidateResult vr;
                if (explainCheck && tgtDs != null && tgtDialect != null) {
                    vr = postSqlExecutor.validate(tgtDs, tgtDialect, tSchema, tTable, sql);
                } else {
                    String rendered;
                    try {
                        rendered = PostSqlExecutor.renderPlaceholders(sql, tSchema, tTable, "PREVIEW_BATCH");
                        vr = PostSqlExecutor.validateStatic(rendered);
                        vr.setRenderedSql(rendered);
                    } catch (BizException be) {
                        vr = new PostSqlExecutor.PostSqlValidateResult();
                        vr.setValid(false);
                        vr.setError(be.getMessage());
                    }
                }
                if (vr.isValid()) validCount++;
                else invalidCount++;

                Map<String, Object> rm = new LinkedHashMap<String, Object>();
                rm.put("index", Integer.valueOf(i));
                if (!name.isEmpty()) rm.put("name", name);
                rm.put("phase", phase);
                if (!tTable.isEmpty()) rm.put("targetTable", tTable);
                rm.put("valid", Boolean.valueOf(vr.isValid()));
                if (!isBlank(vr.getStatementType())) rm.put("statementType", vr.getStatementType());
                if (!isBlank(vr.getRenderedSql())) rm.put("renderedSql", truncateStr(vr.getRenderedSql(), 800));
                if (vr.getWarnings() != null && !vr.getWarnings().isEmpty()) rm.put("warnings", vr.getWarnings());
                if (!isBlank(vr.getError())) rm.put("error", vr.getError());
                rm.put("explainChecked", Boolean.valueOf(vr.isExplainChecked()));
                if (!isBlank(vr.getExplainError())) rm.put("explainError", vr.getExplainError());
                results.add(rm);
            }

            Map<String, Object> out = new LinkedHashMap<String, Object>();
            if (projectId != null) out.put("projectId", String.valueOf(projectId));
            out.put("explainCheck", Boolean.valueOf(explainCheck));
            out.put("totalChecked", Integer.valueOf(results.size()));
            out.put("validCount", Integer.valueOf(validCount));
            out.put("invalidCount", Integer.valueOf(invalidCount));
            out.put("results", results);
            out.put("safetyNote", "纯只读静态安全校验与 EXPLAIN 语法预检，绝不实际执行任何清洗 DML。");
            return out;
        }

        if ("previewsequences".equals(action)) {
            requireNotNull(projectId, "action=\"previewSequences\" 必须提供 projectId");
            boolean refresh = getBool(args, "refresh", false);
            String keyword = getString(args, "keyword");
            int limit = clamp(getInt(args, "limit", 30), 1, 100);
            List<String> reqSeqs = getStringList(args, "sourceSequences");

            List<DdlMigrationService.DdlSequenceSummary> allSummaries = ddlMigrationService.listSourceSequences(projectId, refresh);
            List<DdlMigrationService.DdlSequenceSummary> filteredSummaries = new ArrayList<DdlMigrationService.DdlSequenceSummary>();
            Set<String> reqUpper = new HashSet<String>();
            for (String s : reqSeqs) reqUpper.add(s.trim().toUpperCase(Locale.ROOT));

            List<String> previewNames = new ArrayList<String>();
            for (DdlMigrationService.DdlSequenceSummary s : allSummaries) {
                if (s == null || isBlank(s.getSequenceName())) continue;
                if (!reqUpper.isEmpty() && !reqUpper.contains(s.getSequenceName().trim().toUpperCase(Locale.ROOT))) {
                    continue;
                }
                if (!matchesFuzzy(keyword, s.getSequenceName())) continue;
                filteredSummaries.add(s);
                if (previewNames.size() < limit) {
                    previewNames.add(s.getSequenceName());
                }
            }

            List<DdlMigrationService.DdlSequencePreview> previews = Collections.emptyList();
            String previewNote = null;
            if (!previewNames.isEmpty()) {
                DdlMigrationService.DdlSequencePreviewReq seqReq = new DdlMigrationService.DdlSequencePreviewReq();
                seqReq.setSourceSequences(previewNames);
                String prefix = getString(args, "targetTablePrefix");
                if (!prefix.isEmpty()) seqReq.setTargetTablePrefix(prefix);
                String casePolicy = getString(args, "casePolicy");
                if (!casePolicy.isEmpty()) seqReq.setCasePolicy(casePolicy.toUpperCase(Locale.ROOT));
                long startOffset = Math.max(0L, (long) getInt(args, "startOffset", 0));
                seqReq.setStartOffset(Long.valueOf(startOffset));
                seqReq.setForceRefresh(Boolean.valueOf(refresh));
                try {
                    previews = ddlMigrationService.previewSequences(projectId, seqReq);
                } catch (BizException be) {
                    previewNote = be.getMessage();
                }
            }

            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("projectId", String.valueOf(projectId));
            out.put("totalSourceSequences", Integer.valueOf(allSummaries.size()));
            out.put("matchedCount", Integer.valueOf(filteredSummaries.size()));
            out.put("returnedCount", Integer.valueOf(previews.size()));
            if (filteredSummaries.size() > limit) {
                out.put("truncated", Boolean.TRUE);
            }
            if (previewNote != null) {
                out.put("previewNote", previewNote);
                out.put("summaries", filteredSummaries.size() > limit ? filteredSummaries.subList(0, limit) : filteredSummaries);
            } else {
                out.put("previews", previews);
            }
            out.put("safetyNote", "纯只读源库序列列表与目标方言 CREATE SEQUENCE DDL 预览，未在目标库执行任何建序列语句。");
            return out;
        }

        if ("previewsource".equals(action)) {
            int rawLim = getNullableInt(args, "sampleSize") != null
                    ? getInt(args, "sampleSize", 5) : getInt(args, "limit", 5);
            int limit = clamp(rawLim, 1, MAX_PREVIEW_ROWS);
            MappingJobDsl.SourceSpec srcSpec = null;
            if (args.get("source") != null) {
                srcSpec = objectMapper.convertValue(args.get("source"), MappingJobDsl.SourceSpec.class);
            } else if (args.get("dsl") != null) {
                MappingJobDsl d = parseDslArg(args.get("dsl"));
                if (d != null) srcSpec = d.getSource();
            } else if (jobId != null) {
                MigMappingJob job = mappingJobService.getById(jobId);
                if (projectId == null) projectId = job.getProjectId();
                MappingJobDsl d = parseDslQuietly(job.getDslJson());
                if (d != null) srcSpec = d.getSource();
            }
            requireNotNull(projectId, "previewSource 必须提供 projectId（或 jobId）");
            if (srcSpec == null) {
                throw new McpToolRecoveryException("MCP_ARG_REQUIRED", "previewSource 必须提供 source / dsl / jobId 之一", null);
            }
            MigProject project = projectService.getById(projectId);
            MigDatasource srcDs = datasourceService.getEntityRaw(project.getSourceDsId());
            DbDialect srcDialect = dialectRegistry.get(srcDs.getDbType());
            try (Connection conn = dsManager.getConnection(srcDs)) {
                if ("CUSTOM_SQL".equalsIgnoreCase(srcSpec.getMode())) {
                    SourceSqlBuilder.applySessionSchema(conn, srcDs.getDbType(), project.getSourceSchema());
                }
                boolean origRo = false;
                try { origRo = conn.isReadOnly(); conn.setReadOnly(true); } catch (Throwable ignored) {}
                try {
                    SourceSqlBuilder.CompiledSourceSql compiled = SourceSqlBuilder.build(
                            srcSpec, project.getSourceSchema(), conn,
                            srcDialect.metadataInspector(), srcDialect.sqlQuoter());
                    String previewSql = srcDialect.sqlQuoter().wrapLimit(compiled.getSql(), limit);
                    List<String> columns = new ArrayList<String>();
                    List<Map<String, Object>> rows = new ArrayList<Map<String, Object>>();
                    boolean isCustomSql = "CUSTOM_SQL".equalsIgnoreCase(srcSpec.getMode());
                    try {
                        executeMcpPreviewQuery(conn, previewSql, limit, compiled, srcDialect, columns, rows);
                    } catch (Exception firstEx) {
                        if (isCustomSql && SourceSqlBuilder.shouldFallbackUnwrappedCustomSql(firstEx, compiled.getSql())) {
                            columns.clear();
                            rows.clear();
                            previewSql = compiled.getSql();
                            try {
                                executeMcpPreviewQuery(conn, previewSql, limit, compiled, srcDialect, columns, rows);
                            } catch (Exception retryEx) {
                                throw new BizException(ErrorCode.ENGINE_ERR,
                                        "源端 SQL 预览失败: " + SourceSqlBuilder.formatSourceSqlErrorHint(
                                                retryEx, srcSpec, project.getSourceSchema(), conn, srcDialect.metadataInspector()),
                                        retryEx);
                            }
                        } else {
                            throw new BizException(ErrorCode.ENGINE_ERR,
                                    "源端 SQL 预览失败: " + SourceSqlBuilder.formatSourceSqlErrorHint(
                                            firstEx, srcSpec, project.getSourceSchema(), conn, srcDialect.metadataInspector()),
                                    firstEx);
                        }
                    }
                    Map<String, Object> res = new LinkedHashMap<String, Object>();
                    res.put("sql", previewSql);
                    res.put("columns", columns);
                    res.put("rowCount", Integer.valueOf(rows.size()));
                    res.put("rows", rows);
                    return res;
                } catch (BizException be) {
                    throw be;
                } catch (Exception e) {
                    throw new BizException(ErrorCode.ENGINE_ERR,
                            "源端 SQL 预览失败: " + SourceSqlBuilder.formatSourceSqlErrorHint(
                                    e, srcSpec, project.getSourceSchema(), conn, srcDialect.metadataInspector()),
                            e);
                } finally {
                    try { conn.setReadOnly(origRo); } catch (Throwable ignored) {}
                }
            } catch (BizException be) {
                throw be;
            } catch (Exception e) {
                throw new BizException(ErrorCode.ENGINE_ERR,
                        "源端 SQL 预览失败: " + SourceSqlBuilder.formatSourceSqlErrorHint(
                                e, srcSpec, project.getSourceSchema(), null, null),
                        e);
            }
        }

        if ("dryrun".equals(action)) {
            int rawSample = getNullableInt(args, "sampleSize") != null
                    ? getInt(args, "sampleSize", 5) : getInt(args, "limit", 5);
            int sampleSize = clamp(rawSample, 1, MAX_DRY_RUN_SAMPLES);
            MappingJobDsl draftDsl = parseDslArg(args.get("dsl"));
            DryRunExecutor.DryRunResult dryRes;
            MigProject dryProject;
            MappingJobDsl effectiveDsl;
            if (jobId != null) {
                MigMappingJob job = mappingJobService.getById(jobId);
                dryProject = projectService.getById(job.getProjectId());
                effectiveDsl = draftDsl != null ? draftDsl : parseDslQuietly(job.getDslJson());
                String overrideJson = draftDsl != null ? objectMapper.writeValueAsString(draftDsl) : null;
                dryRes = mappingJobService.dryRun(jobId, overrideJson, sampleSize);
            } else {
                requireNotNull(projectId, "dryRun 未传 jobId 时必须提供 projectId + dsl");
                if (draftDsl == null) {
                    throw new McpToolRecoveryException("MCP_ARG_REQUIRED", "dryRun 必须提供 jobId 或 (projectId + dsl)", null);
                }
                dryProject = projectService.getById(projectId);
                fillMissingSchemas(draftDsl, dryProject);
                effectiveDsl = draftDsl;
                MigDatasource srcDs = datasourceService.getEntityRaw(dryProject.getSourceDsId());
                MigDatasource tgtDs = datasourceService.getEntityRaw(dryProject.getTargetDsId());
                Map<String, Map<String, String>> dicts = dictService.loadProjectDicts(dryProject.getId());
                dryRes = dryRunExecutor.execute(dryProject, srcDs, tgtDs, draftDsl, dicts, sampleSize);
            }
            Map<String, Object> out = compactDryRunResult(dryRes);
            List<String> lintWarns = extractLintWarnings(dryProject, effectiveDsl);
            if (!lintWarns.isEmpty()) {
                out.put("warnings", lintWarns);
            }
            return out;
        }

        if ("evalexpr".equals(action)) {
            String expr = getString(args, "expr");
            requireNotBlank(expr, "action=\"evalExpr\" 必须提供 expr");
            String exprMode = getString(args, "exprMode");
            if (exprMode.isEmpty()) exprMode = "expr";

            List<Map<String, Object>> targetRows = null;
            Object rawTargetRows = args.get("targetRows");
            if (rawTargetRows instanceof Collection) {
                targetRows = new ArrayList<Map<String, Object>>();
                for (Object item : (Collection<?>) rawTargetRows) {
                    if (targetRows.size() >= 20) break;
                    if (item instanceof Map) {
                        targetRows.add(new LinkedHashMap<String, Object>((Map<String, Object>) item));
                    } else {
                        targetRows.add(new LinkedHashMap<String, Object>());
                    }
                }
            }

            List<Map<String, Object>> rows = new ArrayList<Map<String, Object>>();
            Object rawRows = args.get("rows");
            if (rawRows instanceof Collection) {
                for (Object item : (Collection<?>) rawRows) {
                    if (rows.size() >= 20) break;
                    if (item instanceof Map) {
                        rows.add(new LinkedHashMap<String, Object>((Map<String, Object>) item));
                    }
                }
            }
            int targetCount = targetRows != null ? targetRows.size() : 0;
            if (targetCount > rows.size()) {
                while (rows.size() < targetCount && rows.size() < 20) {
                    rows.add(new LinkedHashMap<String, Object>());
                }
            } else if (rows.isEmpty()) {
                rows.add(new LinkedHashMap<String, Object>());
            }

            List<MappingJobDsl.ContextVarSpec> contextVars = null;
            Object rawCtx = args.get("contextVars");
            if (rawCtx instanceof Collection) {
                contextVars = new ArrayList<MappingJobDsl.ContextVarSpec>();
                for (Object item : (Collection<?>) rawCtx) {
                    if (item instanceof Map) {
                        Map<String, Object> cm = (Map<String, Object>) item;
                        MappingJobDsl.ContextVarSpec spec = new MappingJobDsl.ContextVarSpec();
                        spec.setName(getString(cm, "name"));
                        spec.setExpr(getString(cm, "expr"));
                        if (!spec.getName().isEmpty() && !spec.getExpr().isEmpty()) {
                            contextVars.add(spec);
                        }
                    }
                }
            }

            List<TransformEngine.ExprEvalItem> results = mappingJobService.evalExprSandbox(
                    projectId, expr, exprMode, rows, contextVars, targetRows);
            int passCount = 0;
            int errCount = 0;
            List<Map<String, Object>> compactRes = new ArrayList<Map<String, Object>>(results.size());
            for (int ri = 0; ri < results.size(); ri++) {
                TransformEngine.ExprEvalItem r = results.get(ri);
                if (r.isOk()) passCount++;
                else errCount++;
                Map<String, Object> rm = new LinkedHashMap<String, Object>();
                rm.put("rowIndex", Integer.valueOf(ri));
                rm.put("ok", Boolean.valueOf(r.isOk()));
                if (r.isOk()) {
                    rm.put("value", truncateStr(r.getValue(), MAX_CELL_STR_LEN));
                } else {
                    rm.put("error", r.getError());
                }
                if (r.getCtxValues() != null && !r.getCtxValues().isEmpty()) {
                    rm.put("ctxValues", r.getCtxValues());
                }
                if (r.getCtxErrors() != null && !r.getCtxErrors().isEmpty()) {
                    rm.put("ctxErrors", r.getCtxErrors());
                }
                compactRes.add(rm);
            }
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("expr", expr);
            out.put("exprMode", exprMode);
            out.put("sampleCount", Integer.valueOf(rows.size()));
            out.put("passCount", Integer.valueOf(passCount));
            out.put("errorCount", Integer.valueOf(errCount));
            out.put("results", compactRes);
            return out;
        }

        if ("suggestwidenddl".equals(action)) {
            requireNotNull(projectId, "action=\"suggestWidenDdl\" 必须提供 projectId");
            List<Map<String, Object>> reqItems = new ArrayList<Map<String, Object>>();
            Object rawItems = args.get("items");
            if (rawItems instanceof Collection) {
                for (Object it : (Collection<?>) rawItems) {
                    if (reqItems.size() >= 50) break;
                    if (it instanceof Map) {
                        reqItems.add((Map<String, Object>) it);
                    }
                }
            }
            if (reqItems.isEmpty()) {
                String singleTable = getString(args, "targetTable");
                String singleCol = getString(args, "targetCol");
                if (!singleTable.isEmpty() && !singleCol.isEmpty()) {
                    Map<String, Object> one = new LinkedHashMap<String, Object>();
                    one.put("targetTable", singleTable);
                    one.put("targetCol", singleCol);
                    one.put("measuredLen", Integer.valueOf(getInt(args, "measuredLen", 0)));
                    if (args.containsKey("currentCap")) one.put("currentCap", args.get("currentCap"));
                    reqItems.add(one);
                }
            }
            if (reqItems.isEmpty()) {
                throw new McpToolRecoveryException("MCP_ARG_REQUIRED",
                        "action=\"suggestWidenDdl\" 必须提供 items 数组或单列参数 targetTable + targetCol + measuredLen",
                        McpSchemaBuilder.example("example", McpSchemaBuilder.example(
                                "action", "suggestWidenDdl",
                                "projectId", String.valueOf(projectId),
                                "targetTable", "T_USER_NEW",
                                "targetCol", "REMARK",
                                "measuredLen", Integer.valueOf(240)
                        )));
            }

            MigProject project = projectService.getById(projectId);
            MigDatasource tgtDs = datasourceService.getEntityRaw(project.getTargetDsId());
            String dbType = tgtDs.getDbType() != null ? tgtDs.getDbType().toUpperCase(Locale.ROOT) : "GENERIC";
            DbDialect tgtDialect = dialectRegistry.get(dbType);
            SqlQuoter quoter = tgtDialect.sqlQuoter();

            List<Map<String, Object>> resultItems = new ArrayList<Map<String, Object>>(reqItems.size());
            StringBuilder combined = new StringBuilder();
            combined.append("-- 目标库无损扩容 DDL（仅只读预览，方言: ").append(dbType).append("）\n");

            Map<String, TableMeta> tableMetaCache = new HashMap<String, TableMeta>();
            for (Map<String, Object> item : reqItems) {
                String tTable = getString(item, "targetTable");
                String tCol = getString(item, "targetCol");
                if (tTable.isEmpty() || tCol.isEmpty()) continue;
                String tSchema = getString(item, "targetSchema");
                if (tSchema.isEmpty()) tSchema = safeStr(project.getTargetSchema());
                String cacheKey = tSchema.toLowerCase(Locale.ROOT) + "::" + tTable.toLowerCase(Locale.ROOT);
                TableMeta tm = tableMetaCache.get(cacheKey);
                if (tm == null && !tableMetaCache.containsKey(cacheKey)) {
                    try {
                        tm = metadataService.inspectTable(tgtDs.getId(), tSchema, tTable);
                    } catch (Exception ignored) {
                    }
                    tableMetaCache.put(cacheKey, tm);
                }
                ColumnMeta colMeta = null;
                if (tm != null && tm.getColumns() != null) {
                    for (ColumnMeta c : tm.getColumns()) {
                        if (c.getName() != null && c.getName().equalsIgnoreCase(tCol)) {
                            colMeta = c;
                            break;
                        }
                    }
                }
                int measured = getInt(item, "measuredLen", 0);
                int currentCapArg = getInt(item, "currentCap", 0);
                int currentCap = currentCapArg > 0 ? currentCapArg : (colMeta != null ? colMeta.getLength() : 0);
                int targetSize = computeSafeWidenSize(Math.max(measured, currentCap + 1));
                String charUsed = colMeta != null ? colMeta.getCharUsed() : null;
                String currentType = colMeta != null && colMeta.getNativeType() != null
                        ? colMeta.getNativeType() + (currentCap > 0 ? "(" + currentCap + ("B".equalsIgnoreCase(charUsed) ? " BYTE" : "") + ")" : "")
                        : "VARCHAR(" + currentCap + ")";
                String qualifiedTable = !tSchema.isEmpty()
                        ? quoter.quoteIdentifier(tSchema) + "." + quoter.quoteIdentifier(tTable)
                        : quoter.quoteIdentifier(tTable);
                String quotedCol = quoter.quoteIdentifier(tCol);

                String suggestedType;
                String alterSql;
                if (dbType.contains("ORACLE") || dbType.contains("DM")) {
                    suggestedType = targetSize > 4000 ? "CLOB" : ("VARCHAR2(" + targetSize + " CHAR)");
                    alterSql = "ALTER TABLE " + qualifiedTable + " MODIFY (" + quotedCol + " " + suggestedType + ");";
                } else if (dbType.contains("POSTGRES") || dbType.contains("GAUSS")) {
                    suggestedType = targetSize > 4000 ? "TEXT" : ("VARCHAR(" + targetSize + ")");
                    alterSql = "ALTER TABLE " + qualifiedTable + " ALTER COLUMN " + quotedCol + " TYPE " + suggestedType + ";";
                } else if (dbType.contains("MYSQL") || dbType.contains("MARIA")) {
                    suggestedType = targetSize > 4000 ? "TEXT" : ("VARCHAR(" + targetSize + ")");
                    String nullClause = (colMeta != null && !colMeta.isNullable()) ? " NOT NULL" : " NULL";
                    alterSql = "ALTER TABLE " + qualifiedTable + " MODIFY COLUMN " + quotedCol + " " + suggestedType + nullClause + ";";
                } else {
                    suggestedType = "VARCHAR(" + targetSize + ")";
                    alterSql = "ALTER TABLE " + qualifiedTable + " ALTER COLUMN " + quotedCol + " " + suggestedType + ";";
                }

                Map<String, Object> outItem = new LinkedHashMap<String, Object>();
                outItem.put("targetTable", tTable);
                outItem.put("targetCol", tCol);
                outItem.put("currentType", currentType);
                outItem.put("suggestedType", suggestedType);
                outItem.put("measuredLen", Integer.valueOf(measured));
                outItem.put("currentCap", Integer.valueOf(currentCap));
                if (charUsed != null) outItem.put("charUsed", charUsed);
                outItem.put("alterSql", alterSql);
                resultItems.add(outItem);
                combined.append("-- 源端实测最大 ").append(measured).append("，当前容量 ").append(currentCap).append("\n");
                combined.append(alterSql).append("\n");
            }

            Map<String, Object> res = new LinkedHashMap<String, Object>();
            res.put("projectId", String.valueOf(projectId));
            res.put("dialect", dbType);
            res.put("readOnlyPreview", Boolean.TRUE);
            res.put("count", Integer.valueOf(resultItems.size()));
            res.put("items", resultItems);
            res.put("combinedSql", combined.toString());
            return res;
        }

        throw new McpToolRecoveryException("MCP_ARG_INVALID", "不支持的 action: " + action, null);
    }

    // ==================== 7. mig_upsert_project ====================

    private Map<String, Object> handleUpsertProject(Map<String, Object> args) {
        Long projectId = getLong(args, "projectId");
        String name = getString(args, "name");
        String projectCode = getString(args, "projectCode");
        Long sourceDsId = getLong(args, "sourceDsId");
        String sourceSchema = getString(args, "sourceSchema");
        Long targetDsId = getLong(args, "targetDsId");
        String targetSchema = getString(args, "targetSchema");
        String remark = args.containsKey("remark") ? safeStr(args.get("remark")) : null;
        List<String> ignoredTables = getStringList(args, "ignoredTables");
        List<String> unignoreTables = getStringList(args, "unignoreTables");
        String ignoreReason = getString(args, "ignoreReason");
        Object rawTableSeq = args.get("tableSequence");
        boolean hasTableSeqUpdate = rawTableSeq instanceof Map;

        if (projectId == null) {
            if (!ignoredTables.isEmpty() || !unignoreTables.isEmpty()) {
                throw new McpToolRecoveryException("MCP_ARG_REQUIRED",
                        "标记或取消忽略表清单（ignoredTables / unignoreTables）必须提供已有 projectId", null);
            }
            requireNotBlank(name, "新建项目必须提供 name");
            if (sourceDsId == null || targetDsId == null) {
                throw new McpToolRecoveryException("MCP_ARG_REQUIRED", "新建项目必须提供 sourceDsId 和 targetDsId", buildDatasourceIdRecoveryHint());
            }
            requireNotBlank(sourceSchema, "新建项目必须提供 sourceSchema");
            requireNotBlank(targetSchema, "新建项目必须提供 targetSchema");
            // 校验数据源存在
            datasourceService.getEntityRaw(sourceDsId);
            datasourceService.getEntityRaw(targetDsId);

            MigProject req = new MigProject();
            req.setName(name);
            if (!projectCode.isEmpty()) req.setProjectCode(projectCode);
            req.setSourceDsId(sourceDsId);
            req.setSourceSchema(sourceSchema);
            req.setTargetDsId(targetDsId);
            req.setTargetSchema(targetSchema);
            req.setRemark(remark);
            MigProject created = projectService.create(req, true);
            Map<String, Object> out = toProjectSummary(created, indexDatasources());
            out.put("operation", "CREATED");
            if (hasTableSeqUpdate) {
                TableSequenceConfig tsCfg = objectMapper.convertValue(rawTableSeq, TableSequenceConfig.class);
                TableSequenceConfig savedTs = tableSequenceService.saveConfig(created.getId(), tsCfg);
                out.put("tableSequenceUpdated", Boolean.TRUE);
                out.put("tableSequence", savedTs);
            }
            return out;
        } else {
            boolean hasMetaUpdate = !name.isEmpty() || !projectCode.isEmpty()
                    || sourceDsId != null || !sourceSchema.isEmpty()
                    || targetDsId != null || !targetSchema.isEmpty()
                    || remark != null;
            boolean hasIgnoreUpdate = !ignoredTables.isEmpty() || !unignoreTables.isEmpty();

            MigProject current = projectService.getById(projectId);
            if (hasMetaUpdate || (!hasIgnoreUpdate && !hasTableSeqUpdate)) {
                MigProject req = new MigProject();
                req.setName(!name.isEmpty() ? name : current.getName());
                req.setProjectCode(!projectCode.isEmpty() ? projectCode : current.getProjectCode());
                req.setSourceDsId(sourceDsId != null ? sourceDsId : current.getSourceDsId());
                req.setSourceSchema(!sourceSchema.isEmpty() ? sourceSchema : current.getSourceSchema());
                req.setTargetDsId(targetDsId != null ? targetDsId : current.getTargetDsId());
                req.setTargetSchema(!targetSchema.isEmpty() ? targetSchema : current.getTargetSchema());
                req.setRemark(remark != null ? remark : current.getRemark());
                req.setStatus(current.getStatus());
                req.setGlobalConfigJson(current.getGlobalConfigJson());
                datasourceService.getEntityRaw(req.getSourceDsId());
                datasourceService.getEntityRaw(req.getTargetDsId());
                current = projectService.update(projectId, req, true);
            }

            TableSequenceConfig savedTs = null;
            if (hasTableSeqUpdate) {
                TableSequenceConfig tsCfg = objectMapper.convertValue(rawTableSeq, TableSequenceConfig.class);
                savedTs = tableSequenceService.saveConfig(projectId, tsCfg);
            }

            int ignoredChanged = 0;
            int unignoredChanged = 0;
            if (!ignoredTables.isEmpty()) {
                CoverageAuditService.IgnoreTablesReq igReq = new CoverageAuditService.IgnoreTablesReq();
                igReq.setTables(ignoredTables);
                igReq.setIgnored(true);
                igReq.setReason(!ignoreReason.isEmpty() ? ignoreReason : "MCP 标记无需迁移");
                ignoredChanged = coverageAuditService.updateIgnoredTables(projectId, igReq);
            }
            if (!unignoreTables.isEmpty()) {
                CoverageAuditService.IgnoreTablesReq unReq = new CoverageAuditService.IgnoreTablesReq();
                unReq.setTables(unignoreTables);
                unReq.setIgnored(false);
                unignoredChanged = coverageAuditService.updateIgnoredTables(projectId, unReq);
            }

            Map<String, Object> out = toProjectSummary(current, indexDatasources());
            String op = "UPDATED";
            if (!hasMetaUpdate && hasTableSeqUpdate && !hasIgnoreUpdate) {
                op = "TABLE_SEQUENCE_UPDATED";
            } else if (!hasMetaUpdate && hasIgnoreUpdate && !hasTableSeqUpdate) {
                op = "IGNORED_TABLES_UPDATED";
            }
            out.put("operation", op);
            if (hasTableSeqUpdate) {
                out.put("tableSequenceUpdated", Boolean.TRUE);
                out.put("tableSequence", savedTs);
            }
            if (hasIgnoreUpdate) {
                out.put("ignoredTablesUpdated", Integer.valueOf(ignoredChanged));
                out.put("unignoredTablesUpdated", Integer.valueOf(unignoredChanged));
            }
            return out;
        }
    }

    // ==================== 8. mig_upsert_dict ====================

    @SuppressWarnings("unchecked")
    private Map<String, Object> handleUpsertDict(Map<String, Object> args) {
        Long dictId = getLong(args, "dictId");
        Long projectId = getLong(args, "projectId");
        String dictCode = getString(args, "dictCode");
        String dictName = getString(args, "dictName");
        String remark = args.containsKey("remark") ? safeStr(args.get("remark")) : null;

        DictService.DictGroupVo existing = null;
        List<DictService.DictGroupVo> all = dictService.listGroups(projectId);
        for (DictService.DictGroupVo g : all) {
            if (dictId != null && dictId.equals(g.getId())) {
                existing = g;
                break;
            }
            if (dictId == null && !dictCode.isEmpty() && dictCode.equalsIgnoreCase(g.getDictCode())) {
                existing = g;
                break;
            }
        }

        DictService.DictGroupVo vo = new DictService.DictGroupVo();
        if (existing != null) {
            vo.setId(existing.getId());
            vo.setProjectId(projectId != null ? projectId : existing.getProjectId());
            vo.setDictCode(!dictCode.isEmpty() ? dictCode : existing.getDictCode());
            vo.setDictName(!dictName.isEmpty() ? dictName : existing.getDictName());
            vo.setRemark(remark != null ? remark : existing.getRemark());
        } else {
            requireNotBlank(dictName, "新建字典必须提供 dictName");
            vo.setProjectId(projectId);
            if (!dictCode.isEmpty()) vo.setDictCode(dictCode);
            vo.setDictName(dictName);
            vo.setRemark(remark);
        }

        List<MigDictItem> items = parseDictItems(args);
        if (items != null) {
            vo.setItems(items);
        } else if (existing != null) {
            vo.setItems(existing.getItems());
        }

        DictService.DictGroupVo saved = dictService.saveGroup(vo);
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("operation", existing != null ? "UPDATED" : "CREATED");
        out.put("id", String.valueOf(saved.getId()));
        out.put("dictCode", saved.getDictCode());
        out.put("dictName", saved.getDictName());
        out.put("itemCount", Integer.valueOf(saved.getItems() != null ? saved.getItems().size() : 0));
        return out;
    }

    // ==================== 9. mig_create_mapping_job ====================

    private Map<String, Object> handleCreateMappingJob(Map<String, Object> args) throws Exception {
        Long projectId = getLong(args, "projectId");
        requireNotNull(projectId, "新建映射任务必须提供 projectId");
        String jobName = getString(args, "jobName");
        requireNotBlank(jobName, "新建映射任务必须提供 jobName");
        String jobCode = getString(args, "jobCode");
        int enabled = getInt(args, "enabled", 1) == 0 ? 0 : 1; // 默认已启用
        boolean autoFill = getBool(args, "autoFillRemainingFields", false);
        boolean defaultNullFallback = getBool(args, "defaultNullFallback", true);
        boolean confirmTruncate = getBool(args, "confirmTruncate", false);
        boolean forceSave = getBool(args, "forceSave", false);
        boolean validateOnly = getBool(args, "validateOnly", false);
        String changeNote = getString(args, "changeNote");

        MappingJobDsl dsl = parseDslArg(args.get("dsl"));
        if (dsl == null) {
            throw new McpToolRecoveryException("MCP_ARG_REQUIRED", "新建映射任务必须提供 dsl 对象",
                    McpSchemaBuilder.example("hint", "可先调用 mig_query_platform(sections=[\"dslGuide\"], guideTopic=\"patterns\") 查看完整范例"));
        }

        MigProject project = projectService.getById(projectId);
        dsl.setJobName(jobName);
        if (!jobCode.isEmpty()) dsl.setJobCode(jobCode);
        fillMissingSchemas(dsl, project);
        normalizeDslDefaults(dsl);

        int autoFilledCount = 0;
        if (autoFill) {
            autoFilledCount = autoFillRemainingTargetFields(project, dsl, defaultNullFallback);
        }

        Map<String, Object> valReport = runStrictValidationReport(project, dsl);
        boolean strictValid = Boolean.TRUE.equals(valReport.get("valid"));
        if (!strictValid && !forceSave) {
            throw new McpToolRecoveryException("DSL_VALIDATION_FAILED",
                    "映射 DSL 校验未通过: " + valReport.get("errorMessage") + "（若需先保存草稿可显式传 forceSave=true）",
                    valReport);
        }

        List<String> lintWarns = extractLintWarnings(project, dsl);
        if (validateOnly) {
            Map<String, Object> preview = new LinkedHashMap<String, Object>();
            preview.put("validateOnly", Boolean.TRUE);
            preview.put("valid", Boolean.valueOf(strictValid));
            if (!strictValid) {
                preview.put("forceSave", Boolean.valueOf(forceSave));
                preview.put("validationError", valReport.get("errorMessage"));
            }
            preview.put("autoFilledFieldCount", Integer.valueOf(autoFilledCount));
            if (!lintWarns.isEmpty()) preview.put("warnings", lintWarns);
            preview.put("dsl", compactDslView(dsl));
            return preview;
        }

        enforceTruncateConfirmation(dsl, confirmTruncate);

        MigMappingJob req = new MigMappingJob();
        req.setProjectId(projectId);
        req.setJobName(jobName);
        if (!jobCode.isEmpty()) req.setJobCode(jobCode);
        req.setEnabled(Integer.valueOf(enabled));
        req.setDslJson(objectMapper.writeValueAsString(dsl));
        req.setDependsOnJson(objectMapper.writeValueAsString(dsl.getDependsOn() != null ? dsl.getDependsOn() : Collections.emptyList()));

        String note = !changeNote.isEmpty() ? changeNote : (forceSave ? "MCP AI 强制保存映射任务草稿" : "MCP AI 新建映射任务");
        MigMappingJob saved = mappingJobService.save(req, note, false, forceSave);
        Map<String, Object> summary = buildCompactSavedJobSummary(saved, dsl, "CREATED", autoFilledCount);
        if (forceSave) {
            summary.put("forceSaved", Boolean.TRUE);
            if (!strictValid) {
                summary.put("validationWarning", valReport.get("errorMessage"));
            }
        }
        if (!lintWarns.isEmpty()) summary.put("warnings", lintWarns);
        return summary;
    }

    // ==================== 10. mig_update_mapping_job ====================

    @SuppressWarnings("unchecked")
    private Map<String, Object> handleUpdateMappingJob(Map<String, Object> args) throws Exception {
        Long projectId = getLong(args, "projectId");
        Long jobId = getLong(args, "jobId");
        String jobCode = getString(args, "jobCode");
        List<String> batchJobIdStrs = getStringList(args, "jobIds");
        List<String> batchJobCodes = getStringList(args, "jobCodes");
        Integer batchEnabled = getNullableInt(args, "enabled");
        Long rollbackSnapshotId = getLong(args, "rollbackSnapshotId");
        Integer rollbackToVersion = getNullableInt(args, "rollbackToVersion");
        Integer expectedVersion = getNullableInt(args, "expectedVersion");
        boolean confirmTruncate = getBool(args, "confirmTruncate", false);
        boolean forceSave = getBool(args, "forceSave", false);
        boolean autoFill = getBool(args, "autoFillRemainingFields", false);
        boolean defaultNullFallback = getBool(args, "defaultNullFallback", true);
        boolean validateOnly = getBool(args, "validateOnly", false);
        String changeNote = getString(args, "changeNote");

        boolean hasBatchConfig = args.get("batchConfig") instanceof Map;
        boolean hasResolveReviews = args.get("resolveFieldReviews") instanceof Map;
        boolean hasEnableIdMap = args.get("enableIdMapping") instanceof Map;
        boolean hasPatch = args.get("patch") instanceof Map;
        boolean hasDsl = args.get("dsl") != null;
        boolean hasRollback = rollbackSnapshotId != null || rollbackToVersion != null;
        boolean hasBatchIds = !batchJobIdStrs.isEmpty() || !batchJobCodes.isEmpty();

        // 互斥检查：单任务修改 / 回滚 / 批量改配置 / 审阅消标 / 开启主表对照 / 批量启停不能混用
        int modeCount = 0;
        if (hasBatchConfig) modeCount++;
        if (hasResolveReviews) modeCount++;
        if (hasEnableIdMap) modeCount++;
        if (hasPatch || hasDsl) modeCount++;
        if (hasRollback) modeCount++;
        if (hasBatchIds && !hasBatchConfig) modeCount++;
        if (modeCount > 1) {
            throw new McpToolRecoveryException("MCP_ARG_CONFLICT",
                    "mig_update_mapping_job 每次调用仅允许选择一种更新模式（patch/dsl、rollback、batchConfig、resolveFieldReviews、enableIdMapping、批量启停彼此互斥）",
                    null);
        }

        // 受控模式 1：批量改配置（batchConfig + projectId + jobIds/jobCodes）
        if (hasBatchConfig) {
            requireNotNull(projectId, "batchConfig 模式必须提供 projectId");
            Map<String, Object> bcMap = (Map<String, Object>) args.get("batchConfig");
            List<String> effIdStrs = !batchJobIdStrs.isEmpty() ? batchJobIdStrs : getStringList(bcMap, "jobIds");
            List<String> effCodes = !batchJobCodes.isEmpty() ? batchJobCodes : getStringList(bcMap, "jobCodes");
            if (effIdStrs.isEmpty() && effCodes.isEmpty()) {
                throw new McpToolRecoveryException("MCP_ARG_REQUIRED",
                        "batchConfig 模式必须提供 jobIds 或 jobCodes 指定待批量修改的任务", null);
            }
            List<MigMappingJob> matchedJobs = resolveMatchedProjectJobs(projectId, effIdStrs, effCodes);
            if (matchedJobs.isEmpty()) {
                throw new McpToolRecoveryException("JOB_NOT_FOUND",
                        "在项目 " + projectId + " 中未匹配到任何待批量改配置的任务", null);
            }
            List<Long> matchedIds = new ArrayList<Long>(matchedJobs.size());
            List<Map<String, Object>> matchedItems = new ArrayList<Map<String, Object>>();
            for (MigMappingJob j : matchedJobs) {
                matchedIds.add(j.getId());
                if (matchedItems.size() < 50) {
                    Map<String, Object> jm = new LinkedHashMap<String, Object>();
                    jm.put("jobId", String.valueOf(j.getId()));
                    jm.put("jobCode", j.getJobCode());
                    jm.put("jobName", j.getJobName());
                    matchedItems.add(jm);
                }
            }

            MappingJobService.BatchUpdateConfigReq req = new MappingJobService.BatchUpdateConfigReq();
            req.setJobIds(matchedIds);
            Map<String, Object> appliedChanges = new LinkedHashMap<String, Object>();
            String writeMode = getString(bcMap, "writeMode");
            if (!writeMode.isEmpty()) {
                req.setWriteMode(writeMode.toUpperCase(Locale.ROOT));
                appliedChanges.put("writeMode", req.getWriteMode());
            }
            String preCleanMode = getString(bcMap, "preCleanMode");
            if (!preCleanMode.isEmpty()) {
                req.setPreCleanMode(preCleanMode.toUpperCase(Locale.ROOT));
                appliedChanges.put("preCleanMode", req.getPreCleanMode());
            }
            Integer batchSize = getNullableInt(bcMap, "batchSize");
            if (batchSize != null && batchSize.intValue() > 0) {
                req.setBatchSize(batchSize);
                appliedChanges.put("batchSize", batchSize);
            }
            Integer fetchSize = getNullableInt(bcMap, "fetchSize");
            if (fetchSize != null && fetchSize.intValue() > 0) {
                req.setFetchSize(fetchSize);
                appliedChanges.put("fetchSize", fetchSize);
            }
            Integer parallelShards = getNullableInt(bcMap, "parallelShards");
            if (parallelShards != null && parallelShards.intValue() > 0) {
                req.setParallelShards(parallelShards);
                appliedChanges.put("parallelShards", parallelShards);
            }
            Integer maxDirtyRows = getNullableInt(bcMap, "maxDirtyRows");
            if (maxDirtyRows != null && maxDirtyRows.intValue() > 0) {
                req.setMaxDirtyRows(maxDirtyRows);
                appliedChanges.put("maxDirtyRows", maxDirtyRows);
            }
            if (bcMap.containsKey("maxDirtyRatio") && bcMap.get("maxDirtyRatio") != null) {
                double ratio = getDouble(bcMap, "maxDirtyRatio", -1.0);
                if (ratio > 0.0 && ratio <= 1.0) {
                    req.setMaxDirtyRatio(Double.valueOf(ratio));
                    appliedChanges.put("maxDirtyRatio", Double.valueOf(ratio));
                }
            }
            if (bcMap.containsKey("clearWhereClause") && getBool(bcMap, "clearWhereClause", false)) {
                req.setClearWhereClause(Boolean.TRUE);
                appliedChanges.put("clearWhereClause", Boolean.TRUE);
            } else if (bcMap.containsKey("whereClause") && bcMap.get("whereClause") != null) {
                String wc = getString(bcMap, "whereClause");
                if (!wc.isEmpty()) {
                    req.setWhereClause(wc);
                    appliedChanges.put("whereClause", wc);
                }
            }
            String onExceedLen = getString(bcMap, "onExceedLen");
            if (!onExceedLen.isEmpty()) {
                req.setOnExceedLen(onExceedLen.toUpperCase(Locale.ROOT));
                appliedChanges.put("onExceedLen", req.getOnExceedLen());
            }
            if (appliedChanges.isEmpty()) {
                throw new McpToolRecoveryException("MCP_ARG_REQUIRED",
                        "batchConfig 中未指定任何有效配置修改项（writeMode/preCleanMode/batchSize/fetchSize/parallelShards/maxDirtyRows/maxDirtyRatio/whereClause/clearWhereClause/onExceedLen）",
                        null);
            }

            if (validateOnly) {
                Map<String, Object> out = new LinkedHashMap<String, Object>();
                out.put("validateOnly", Boolean.TRUE);
                out.put("operation", "BATCH_CONFIG_PREVIEW");
                out.put("projectId", String.valueOf(projectId));
                out.put("matchedCount", Integer.valueOf(matchedIds.size()));
                out.put("changes", appliedChanges);
                if ("TRUNCATE".equalsIgnoreCase(req.getPreCleanMode())) {
                    out.put("warning", "batchConfig 包含高危 preCleanMode=\"TRUNCATE\"，正式保存时必须同步传 confirmTruncate=true。");
                }
                out.put("jobs", matchedItems);
                return out;
            }

            if ("TRUNCATE".equalsIgnoreCase(req.getPreCleanMode()) && !confirmTruncate) {
                throw new McpToolRecoveryException("TRUNCATE_CONFIRM_REQUIRED",
                        "高危安全拦截：batchConfig 将把 " + matchedIds.size()
                                + " 个任务的 preCleanMode 改为 TRUNCATE（后续迁移将清空目标表）。若用户明确要求，请显式传 confirmTruncate=true。",
                        McpSchemaBuilder.example("affectedJobCount", Integer.valueOf(matchedIds.size()), "requiredParam", "confirmTruncate=true"));
            }

            MappingJobService.BatchUpdateConfigResult res = mappingJobService.batchUpdateConfig(projectId, req);
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("operation", "BATCH_CONFIG_UPDATED");
            out.put("projectId", String.valueOf(projectId));
            out.put("matchedCount", Integer.valueOf(matchedIds.size()));
            out.put("updatedCount", Integer.valueOf(res.getUpdatedCount()));
            out.put("skippedCount", Integer.valueOf(res.getSkippedCount()));
            out.put("changes", appliedChanges);
            if (res.getErrors() != null && !res.getErrors().isEmpty()) out.put("errors", res.getErrors());
            out.put("jobs", matchedItems);
            return out;
        }

        // 高性能批量启停模式（单条批量 UPDATE，零 CLOB 读写、零快照冗余）
        if (hasBatchIds) {
            requireNotNull(projectId, "批量启停任务必须提供 projectId");
            if (batchEnabled == null || (batchEnabled.intValue() != 0 && batchEnabled.intValue() != 1)) {
                throw new McpToolRecoveryException("MCP_ARG_REQUIRED",
                        "批量启停必须提供 enabled=1（启用）或 enabled=0（停用）", null);
            }
            List<MigMappingJob> matchedJobs = resolveMatchedProjectJobs(projectId, batchJobIdStrs, batchJobCodes);
            List<Long> matchedIds = new ArrayList<Long>();
            List<Map<String, Object>> matchedItems = new ArrayList<Map<String, Object>>();
            for (MigMappingJob j : matchedJobs) {
                matchedIds.add(j.getId());
                Map<String, Object> jm = new LinkedHashMap<String, Object>();
                jm.put("jobId", String.valueOf(j.getId()));
                jm.put("jobCode", j.getJobCode());
                jm.put("jobName", j.getJobName());
                jm.put("previousEnabled", j.getEnabled());
                jm.put("nextEnabled", batchEnabled);
                matchedItems.add(jm);
            }
            if (matchedIds.isEmpty()) {
                throw new McpToolRecoveryException("JOB_NOT_FOUND",
                        "在项目 " + projectId + " 中未匹配到任何待启停的任务", null);
            }
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("projectId", String.valueOf(projectId));
            out.put("enabled", batchEnabled);
            out.put("matchedCount", Integer.valueOf(matchedIds.size()));
            if (validateOnly) {
                out.put("validateOnly", Boolean.TRUE);
                out.put("operation", "BATCH_ENABLED_PREVIEW");
                out.put("jobs", matchedItems.size() > 50 ? matchedItems.subList(0, 50) : matchedItems);
                return out;
            }
            int updated = mappingJobService.batchSetEnabled(projectId, matchedIds, batchEnabled.intValue());
            out.put("operation", batchEnabled.intValue() == 1 ? "BATCH_ENABLED" : "BATCH_DISABLED");
            out.put("updatedCount", Integer.valueOf(updated));
            out.put("jobs", matchedItems.size() > 50 ? matchedItems.subList(0, 50) : matchedItems);
            return out;
        }

        MigMappingJob existing = resolveJobEntity(projectId, jobId, jobCode);
        if (expectedVersion != null && !expectedVersion.equals(existing.getVersion())) {
            throw new McpToolRecoveryException("VERSION_CONFLICT",
                    "乐观锁版本冲突：期望版本 v" + expectedVersion + "，但当前任务最新版本为 v" + existing.getVersion()
                            + "（可能已被其他用户修改），请重新读取最新配置后再更新",
                    McpSchemaBuilder.example(
                            "jobId", String.valueOf(existing.getId()),
                            "jobCode", existing.getJobCode(),
                            "currentVersion", existing.getVersion(),
                            "expectedVersion", expectedVersion
                    ));
        }

        // 受控模式 2：字段审阅消标/批注（resolveFieldReviews）
        if (hasResolveReviews) {
            Map<String, Object> rrMap = (Map<String, Object>) args.get("resolveFieldReviews");
            List<MappingJobService.FieldReviewResolveItemReq> resolveItems = parseFieldReviewResolveItems(rrMap);
            if (resolveItems.isEmpty()) {
                throw new McpToolRecoveryException("MCP_ARG_REQUIRED",
                        "resolveFieldReviews 必须提供 targetCols（或 items 数组）指定待审阅/批注的字段", null);
            }
            if (validateOnly) {
                Map<String, Object> preview = new LinkedHashMap<String, Object>();
                preview.put("validateOnly", Boolean.TRUE);
                preview.put("operation", "FIELD_REVIEWS_RESOLVE_PREVIEW");
                preview.put("jobId", String.valueOf(existing.getId()));
                preview.put("jobCode", existing.getJobCode());
                preview.put("itemCount", Integer.valueOf(resolveItems.size()));
                preview.put("items", resolveItems);
                return preview;
            }
            MappingJobService.FieldReviewResolveResult res = mappingJobService.resolveJobFieldReviews(
                    existing.getId(), resolveItems, existing.getProjectId(), expectedVersion);
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("operation", "FIELD_REVIEWS_RESOLVED");
            out.put("jobId", String.valueOf(existing.getId()));
            out.put("jobCode", existing.getJobCode());
            out.put("jobName", existing.getJobName());
            out.put("updatedCount", Integer.valueOf(res.getUpdatedCount()));
            out.put("pendingReviewFieldCount", Integer.valueOf(res.getPendingReviewFieldCount()));
            out.put("remarkedFieldCount", Integer.valueOf(res.getRemarkedFieldCount()));
            out.put("version", Integer.valueOf(res.getVersion()));
            return out;
        }

        // 受控模式 3：一键开启主表对照（enableIdMapping）
        if (hasEnableIdMap) {
            Map<String, Object> emMap = (Map<String, Object>) args.get("enableIdMapping");
            MappingJobService.EnableIdMappingReq req = new MappingJobService.EnableIdMappingReq();
            req.setProjectId(existing.getProjectId());
            req.setExpectedVersion(expectedVersion);
            String domain = getString(emMap, "domain");
            if (!domain.isEmpty()) req.setDomain(domain);
            String oldKeyExpr = getString(emMap, "oldKeyExpr");
            if (!oldKeyExpr.isEmpty()) req.setOldKeyExpr(oldKeyExpr);
            String targetTable = getString(emMap, "targetTable");
            if (!targetTable.isEmpty()) req.setTargetTable(targetTable);
            if (emMap.containsKey("trimOldKey") && emMap.get("trimOldKey") != null) {
                req.setTrimOldKey(Boolean.valueOf(getBool(emMap, "trimOldKey", false)));
            }
            String triggeredBy = getString(emMap, "triggeredByJobName");
            req.setTriggeredByJobName(!triggeredBy.isEmpty() ? triggeredBy : "MCP");
            String customNewKeyExpr = getString(emMap, "newKeyExpr");

            if (validateOnly) {
                Map<String, Object> preview = new LinkedHashMap<String, Object>();
                preview.put("validateOnly", Boolean.TRUE);
                preview.put("operation", "ENABLE_ID_MAPPING_PREVIEW");
                preview.put("jobId", String.valueOf(existing.getId()));
                preview.put("jobCode", existing.getJobCode());
                preview.put("jobName", existing.getJobName());
                preview.put("requestedDomain", domain.isEmpty() ? "(自动推断)" : domain);
                if (!oldKeyExpr.isEmpty()) preview.put("requestedOldKeyExpr", oldKeyExpr);
                if (!customNewKeyExpr.isEmpty()) preview.put("requestedNewKeyExpr", customNewKeyExpr);
                return preview;
            }

            MappingJobService.IdMapProviderDto res = mappingJobService.enableJobIdMapping(existing.getId(), req);
            String finalNewKeyExpr = res.getNewKeyExpr();
            boolean customNewKeyApplied = false;
            if (!customNewKeyExpr.isEmpty() && !customNewKeyExpr.equals(safeStr(res.getNewKeyExpr()))) {
                MigMappingJob latest = mappingJobService.getById(existing.getId());
                MappingJobDsl latestDsl = parseDslQuietly(latest.getDslJson());
                if (latestDsl != null && latestDsl.getIdMappingOutput() != null) {
                    latestDsl.getIdMappingOutput().setNewKeyExpr(customNewKeyExpr);
                    MigProject projForVal = projectService.getById(latest.getProjectId());
                    Map<String, Object> vr = runStrictValidationReport(projForVal, latestDsl);
                    if (!Boolean.TRUE.equals(vr.get("valid"))) {
                        throw new McpToolRecoveryException("DSL_VALIDATION_FAILED",
                                "自定义 newKeyExpr 校验失败: " + vr.get("errorMessage"), vr);
                    }
                    MigMappingJob upd = new MigMappingJob();
                    upd.setId(latest.getId());
                    upd.setProjectId(latest.getProjectId());
                    upd.setJobCode(latest.getJobCode());
                    upd.setJobName(latest.getJobName());
                    upd.setEnabled(latest.getEnabled());
                    upd.setUiLayoutJson(latest.getUiLayoutJson());
                    upd.setDslJson(objectMapper.writeValueAsString(latestDsl));
                    upd.setDependsOnJson(latest.getDependsOnJson());
                    mappingJobService.save(upd, "MCP 开启主表对照并指定 newKeyExpr", false, false);
                    finalNewKeyExpr = customNewKeyExpr;
                    customNewKeyApplied = true;
                }
            }

            MigMappingJob refreshedAfterIdMap = mappingJobService.getById(existing.getId());
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("operation", "ID_MAPPING_ENABLED");
            out.put("jobId", String.valueOf(existing.getId()));
            out.put("jobCode", res.getJobCode());
            out.put("jobName", res.getJobName());
            if (refreshedAfterIdMap != null && refreshedAfterIdMap.getVersion() != null) {
                out.put("version", refreshedAfterIdMap.getVersion());
            }
            out.put("idMappingEnabled", Boolean.valueOf(res.isIdMappingEnabled()));
            out.put("modified", Boolean.valueOf(res.isModified() || customNewKeyApplied));
            out.put("domain", res.getDomain());
            out.put("oldKeyExpr", res.getOldKeyExpr());
            out.put("newKeyExpr", finalNewKeyExpr);
            out.put("nextStepTip", "子表任务在字段公式中可使用 idLookup('" + safeStr(res.getDomain())
                    + "', <源外键列>) 翻译新主键，并将本任务编码「" + safeStr(res.getJobCode()) + "」加入子表 dependsOn。");
            return out;
        }

        MigProject project = projectService.getById(existing.getProjectId());

        // 一键回滚至指定历史快照
        if (hasRollback) {
            MigMappingSnapshot targetSnap = resolveJobSnapshot(existing, rollbackSnapshotId, rollbackToVersion);
            MappingJobDsl snapDsl = parseDslQuietly(targetSnap.getDslJson());
            if (validateOnly) {
                Map<String, Object> preview = new LinkedHashMap<String, Object>();
                preview.put("validateOnly", Boolean.TRUE);
                preview.put("operation", "ROLLBACK_PREVIEW");
                preview.put("jobId", String.valueOf(existing.getId()));
                preview.put("jobCode", existing.getJobCode());
                preview.put("currentVersion", existing.getVersion());
                preview.put("targetSnapshotId", String.valueOf(targetSnap.getId()));
                preview.put("targetVersion", targetSnap.getVersion());
                preview.put("targetChangeNote", targetSnap.getChangeNote());
                preview.put("dsl", snapDsl != null ? compactDslView(snapDsl) : null);
                return preview;
            }
            MigMappingJob rolled = mappingJobService.rollbackSnapshot(existing.getId(), targetSnap.getId());
            MappingJobDsl restoredDsl = parseDslQuietly(rolled.getDslJson());
            Map<String, Object> summary = buildCompactSavedJobSummary(
                    rolled, restoredDsl != null ? restoredDsl : new MappingJobDsl(), "ROLLED_BACK", 0);
            summary.put("rolledBackFromSnapshotId", String.valueOf(targetSnap.getId()));
            summary.put("rolledBackFromVersion", targetSnap.getVersion());
            return summary;
        }

        MappingJobDsl dsl;
        Integer nextEnabled = existing.getEnabled();
        String nextJobName = existing.getJobName();

        if (hasDsl) {
            dsl = parseDslArg(args.get("dsl"));
            if (dsl == null) {
                throw new McpToolRecoveryException("MCP_ARG_INVALID", "dsl 格式无法解析", null);
            }
            if (dsl.getJobName() != null && !dsl.getJobName().trim().isEmpty()) {
                nextJobName = dsl.getJobName().trim();
            } else {
                dsl.setJobName(nextJobName);
            }
        } else if (hasPatch) {
            dsl = parseDslQuietly(existing.getDslJson());
            if (dsl == null) {
                dsl = new MappingJobDsl();
            }
            Map<String, Object> patch = (Map<String, Object>) args.get("patch");
            nextJobName = applyPatchToDsl(dsl, patch, project, nextJobName);
            Integer patchEnabled = getNullableInt(patch, "enabled");
            if (patchEnabled != null) {
                nextEnabled = Integer.valueOf(patchEnabled.intValue() == 0 ? 0 : 1);
            }
        } else {
            throw new McpToolRecoveryException("MCP_ARG_REQUIRED",
                    "更新任务必须提供 patch、dsl、rollbackSnapshotId/rollbackToVersion、batchConfig、resolveFieldReviews 或 enableIdMapping 之一",
                    null);
        }

        dsl.setJobCode(existing.getJobCode());
        dsl.setJobName(nextJobName);
        fillMissingSchemas(dsl, project);
        normalizeDslDefaults(dsl);

        int autoFilledCount = 0;
        if (autoFill) {
            autoFilledCount = autoFillRemainingTargetFields(project, dsl, defaultNullFallback);
        }

        Map<String, Object> valReport = runStrictValidationReport(project, dsl);
        boolean strictValid = Boolean.TRUE.equals(valReport.get("valid"));
        if (!strictValid && !forceSave) {
            throw new McpToolRecoveryException("DSL_VALIDATION_FAILED",
                    "修改后的映射 DSL 校验未通过: " + valReport.get("errorMessage") + "（若需先保存草稿可显式传 forceSave=true）",
                    valReport);
        }

        List<String> lintWarns = extractLintWarnings(project, dsl);
        if (validateOnly) {
            Map<String, Object> preview = new LinkedHashMap<String, Object>();
            preview.put("validateOnly", Boolean.TRUE);
            preview.put("valid", Boolean.valueOf(strictValid));
            if (!strictValid) {
                preview.put("forceSave", Boolean.valueOf(forceSave));
                preview.put("validationError", valReport.get("errorMessage"));
            }
            preview.put("autoFilledFieldCount", Integer.valueOf(autoFilledCount));
            if (!lintWarns.isEmpty()) preview.put("warnings", lintWarns);
            preview.put("dsl", compactDslView(dsl));
            return preview;
        }

        enforceTruncateConfirmation(dsl, confirmTruncate);

        MigMappingJob req = new MigMappingJob();
        req.setId(existing.getId());
        req.setProjectId(existing.getProjectId());
        req.setJobCode(existing.getJobCode());
        req.setJobName(nextJobName);
        req.setEnabled(nextEnabled);
        req.setUiLayoutJson(existing.getUiLayoutJson());
        req.setDslJson(objectMapper.writeValueAsString(dsl));
        req.setDependsOnJson(objectMapper.writeValueAsString(dsl.getDependsOn() != null ? dsl.getDependsOn() : Collections.emptyList()));

        String note = !changeNote.isEmpty() ? changeNote : (forceSave ? "MCP AI 强制保存映射任务草稿" : "MCP AI 增量修改映射任务");
        MigMappingJob saved = mappingJobService.save(req, note, false, forceSave);
        Map<String, Object> summary = buildCompactSavedJobSummary(saved, dsl, "UPDATED", autoFilledCount);
        if (forceSave) {
            summary.put("forceSaved", Boolean.TRUE);
            if (!strictValid) {
                summary.put("validationWarning", valReport.get("errorMessage"));
            }
        }
        if (!lintWarns.isEmpty()) summary.put("warnings", lintWarns);
        return summary;
    }

    // ==================== 局部 Patch 引擎（专为 128k 宽表编辑优化） ====================

    @SuppressWarnings("unchecked")
    private String applyPatchToDsl(MappingJobDsl dsl, Map<String, Object> patch,
                                   MigProject project, String currentJobName) {
        String nextName = currentJobName;
        String patchName = getString(patch, "jobName");
        if (!patchName.isEmpty()) {
            nextName = patchName;
        }
        if (patch.containsKey("dependsOn")) {
            dsl.setDependsOn(new ArrayList<String>(getStringList(patch, "dependsOn")));
        }
        List<String> addDeps = getStringList(patch, "addDependsOn");
        if (!addDeps.isEmpty()) {
            LinkedHashSet<String> set = new LinkedHashSet<String>(
                    dsl.getDependsOn() != null ? dsl.getDependsOn() : Collections.<String>emptyList());
            set.addAll(addDeps);
            dsl.setDependsOn(new ArrayList<String>(set));
        }
        List<String> removeDeps = getStringList(patch, "removeDependsOn");
        if (!removeDeps.isEmpty() && dsl.getDependsOn() != null) {
            Set<String> rem = new HashSet<String>(removeDeps);
            List<String> kept = new ArrayList<String>();
            for (String dep : dsl.getDependsOn()) {
                if (!rem.contains(dep)) kept.add(dep);
            }
            dsl.setDependsOn(kept);
        }

        if (patch.get("source") instanceof Map) {
            Map<String, Object> srcMap = (Map<String, Object>) patch.get("source");
            Map<String, Object> mergedSrc = objectMapper.convertValue(
                    dsl.getSource() != null ? dsl.getSource() : new MappingJobDsl.SourceSpec(), Map.class);
            for (Map.Entry<String, Object> e : srcMap.entrySet()) {
                String k = e.getKey();
                Object v = e.getValue();
                if (("incremental".equals(k) || "splitConfig".equals(k))
                        && v instanceof Map && mergedSrc.get(k) instanceof Map) {
                    Map<String, Object> nested = new LinkedHashMap<String, Object>((Map<String, Object>) mergedSrc.get(k));
                    nested.putAll((Map<String, Object>) v);
                    mergedSrc.put(k, nested);
                } else {
                    mergedSrc.put(k, v);
                }
            }
            dsl.setSource(objectMapper.convertValue(mergedSrc, MappingJobDsl.SourceSpec.class));
        }

        if (patch.get("runtimePolicy") instanceof Map) {
            Map<String, Object> curRp = objectMapper.convertValue(
                    dsl.getRuntimePolicy() != null ? dsl.getRuntimePolicy() : new MappingJobDsl.RuntimePolicySpec(), Map.class);
            curRp.putAll((Map<String, Object>) patch.get("runtimePolicy"));
            dsl.setRuntimePolicy(objectMapper.convertValue(curRp, MappingJobDsl.RuntimePolicySpec.class));
        }

        if (patch.get("idMappingOutput") instanceof Map) {
            dsl.setIdMappingOutput(objectMapper.convertValue(patch.get("idMappingOutput"), MappingJobDsl.IdMappingOutputSpec.class));
        }

        if (patch.get("upsertContextVars") instanceof List) {
            List<MappingJobDsl.ContextVarSpec> existingVars = dsl.getContextVars() != null
                    ? new ArrayList<MappingJobDsl.ContextVarSpec>(dsl.getContextVars())
                    : new ArrayList<MappingJobDsl.ContextVarSpec>();
            for (Object item : (List<?>) patch.get("upsertContextVars")) {
                MappingJobDsl.ContextVarSpec spec = objectMapper.convertValue(item, MappingJobDsl.ContextVarSpec.class);
                if (spec == null || spec.getName() == null || spec.getName().trim().isEmpty()) continue;
                boolean replaced = false;
                for (int i = 0; i < existingVars.size(); i++) {
                    if (spec.getName().trim().equalsIgnoreCase(existingVars.get(i).getName())) {
                        existingVars.set(i, spec);
                        replaced = true;
                        break;
                    }
                }
                if (!replaced) existingVars.add(spec);
            }
            dsl.setContextVars(existingVars);
        }

        List<String> removeCtxVars = getStringList(patch, "removeContextVars");
        if (!removeCtxVars.isEmpty() && dsl.getContextVars() != null) {
            Set<String> remLower = new HashSet<String>();
            for (String s : removeCtxVars) remLower.add(s.toLowerCase(Locale.ROOT));
            List<MappingJobDsl.ContextVarSpec> kept = new ArrayList<MappingJobDsl.ContextVarSpec>();
            for (MappingJobDsl.ContextVarSpec cv : dsl.getContextVars()) {
                if (cv.getName() == null || !remLower.contains(cv.getName().toLowerCase(Locale.ROOT))) {
                    kept.add(cv);
                }
            }
            dsl.setContextVars(kept);
        }

        if (patch.get("upsertTargets") instanceof List) {
            if (dsl.getTargets() == null) dsl.setTargets(new ArrayList<MappingJobDsl.TargetTableSpec>());
            for (Object item : (List<?>) patch.get("upsertTargets")) {
                if (!(item instanceof Map)) continue;
                Map<String, Object> tMap = (Map<String, Object>) item;
                String tId = getString(tMap, "targetId");
                String tTable = getString(tMap, "table");
                MappingJobDsl.TargetTableSpec found = findTargetSpec(dsl, tId, tTable);
                if (found == null) {
                    MappingJobDsl.TargetTableSpec created = objectMapper.convertValue(tMap, MappingJobDsl.TargetTableSpec.class);
                    if (created.getTargetId() == null || created.getTargetId().trim().isEmpty()) {
                        created.setTargetId("t_" + (dsl.getTargets().size() + 1));
                    }
                    if (created.getSchema() == null || created.getSchema().trim().isEmpty()) {
                        created.setSchema(project.getTargetSchema());
                    }
                    dsl.getTargets().add(created);
                } else {
                    if (!tTable.isEmpty()) found.setTable(tTable);
                    if (tMap.containsKey("schema")) found.setSchema(getString(tMap, "schema"));
                    if (tMap.containsKey("routeCondition")) found.setRouteCondition(getString(tMap, "routeCondition"));
                    if (tMap.get("pkStrategy") instanceof Map) {
                        Map<String, Object> curPk = objectMapper.convertValue(found.getPkStrategy(), Map.class);
                        curPk.putAll((Map<String, Object>) tMap.get("pkStrategy"));
                        found.setPkStrategy(objectMapper.convertValue(curPk, MappingJobDsl.PkStrategySpec.class));
                    }
                    if (tMap.get("writeStrategy") instanceof Map) {
                        Map<String, Object> curWs = objectMapper.convertValue(found.getWriteStrategy(), Map.class);
                        curWs.putAll((Map<String, Object>) tMap.get("writeStrategy"));
                        found.setWriteStrategy(objectMapper.convertValue(curWs, MappingJobDsl.WriteStrategySpec.class));
                    }
                    if (tMap.get("rowExplode") instanceof Map) {
                        found.setRowExplode(objectMapper.convertValue(tMap.get("rowExplode"), MappingJobDsl.RowExplodeSpec.class));
                    }
                    if (tMap.get("fieldMappings") instanceof List) {
                        upsertTargetFieldMappings(found, (List<?>) tMap.get("fieldMappings"));
                    }
                    if (tMap.get("postSqls") instanceof List) {
                        List<?> psList = (List<?>) tMap.get("postSqls");
                        if (psList.isEmpty()) {
                            found.setPostSqls(new ArrayList<MappingJobDsl.PostSqlSpec>());
                        } else {
                            upsertTargetPostSqls(found, psList);
                        }
                    }
                }
            }
        }

        List<String> removeTargets = getStringList(patch, "removeTargets");
        if (!removeTargets.isEmpty() && dsl.getTargets() != null) {
            Set<String> remLower = new HashSet<String>();
            for (String s : removeTargets) remLower.add(s.toLowerCase(Locale.ROOT));
            List<MappingJobDsl.TargetTableSpec> kept = new ArrayList<MappingJobDsl.TargetTableSpec>();
            for (MappingJobDsl.TargetTableSpec t : dsl.getTargets()) {
                String tId = t.getTargetId() != null ? t.getTargetId().trim().toLowerCase(Locale.ROOT) : "";
                String tTbl = t.getTable() != null ? t.getTable().trim().toLowerCase(Locale.ROOT) : "";
                if (!remLower.contains(tId) && !remLower.contains(tTbl)) {
                    kept.add(t);
                }
            }
            dsl.setTargets(kept);
        }

        if (patch.get("upsertFieldMappings") instanceof List) {
            for (Object entryObj : (List<?>) patch.get("upsertFieldMappings")) {
                if (!(entryObj instanceof Map)) continue;
                Map<String, Object> entry = (Map<String, Object>) entryObj;
                if (entry.containsKey("targetCol")
                        || (!entry.containsKey("mappings") && !entry.containsKey("fieldMappings")
                        && (entry.containsKey("sourceCol") || entry.containsKey("expr")
                        || entry.containsKey("constVal") || entry.containsKey("mode")))) {
                    // 便捷简写：直接传 FieldMappingSpec 列表（含空目标列占位行），默认作用于第一个目标表
                    if (dsl.getTargets() != null && !dsl.getTargets().isEmpty()) {
                        upsertTargetFieldMappings(dsl.getTargets().get(0), Collections.singletonList(entry));
                    }
                    continue;
                }
                String tId = getString(entry, "targetId");
                String tTable = getString(entry, "targetTable");
                if (tTable.isEmpty()) tTable = getString(entry, "table");
                MappingJobDsl.TargetTableSpec tgt = findTargetSpec(dsl, tId, tTable);
                if (tgt == null && dsl.getTargets() != null && dsl.getTargets().size() == 1) {
                    tgt = dsl.getTargets().get(0);
                }
                if (tgt == null) {
                    throw new McpToolRecoveryException("TARGET_NOT_FOUND",
                            "patch.upsertFieldMappings 未找到目标表: " + (!tTable.isEmpty() ? tTable : tId), null);
                }
                Object mappingsObj = entry.get("mappings");
                if (mappingsObj == null) mappingsObj = entry.get("fieldMappings");
                if (mappingsObj instanceof List) {
                    upsertTargetFieldMappings(tgt, (List<?>) mappingsObj);
                }
            }
        }

        if (patch.get("removeFieldMappings") instanceof List) {
            List<?> rawRem = (List<?>) patch.get("removeFieldMappings");
            List<String> flatCols = new ArrayList<String>();
            for (Object entryObj : rawRem) {
                if (entryObj instanceof String) {
                    String col = ((String) entryObj).trim();
                    if (!col.isEmpty()) flatCols.add(col);
                } else if (entryObj instanceof Map) {
                    Map<String, Object> entry = (Map<String, Object>) entryObj;
                    String tId = getString(entry, "targetId");
                    String tTable = getString(entry, "targetTable");
                    if (tTable.isEmpty()) tTable = getString(entry, "table");
                    MappingJobDsl.TargetTableSpec tgt = findTargetSpec(dsl, tId, tTable);
                    if (tgt == null && dsl.getTargets() != null && dsl.getTargets().size() == 1) {
                        tgt = dsl.getTargets().get(0);
                    }
                    if (tgt == null) {
                        throw new McpToolRecoveryException("TARGET_NOT_FOUND",
                                "patch.removeFieldMappings 未找到目标表: " + (!tTable.isEmpty() ? tTable : tId), null);
                    }
                    List<String> cols = getStringList(entry, "targetCols");
                    if (cols.isEmpty()) cols = getStringList(entry, "columns");
                    if (cols.isEmpty()) cols = getStringList(entry, "cols");
                    String singleCol = getString(entry, "targetCol");
                    if (!singleCol.isEmpty()) {
                        cols = new ArrayList<String>(cols);
                        cols.add(singleCol);
                    }
                    removeTargetFieldMappings(tgt, cols);
                }
            }
            if (!flatCols.isEmpty() && dsl.getTargets() != null && !dsl.getTargets().isEmpty()) {
                removeTargetFieldMappings(dsl.getTargets().get(0), flatCols);
            }
        }

        if (patch.get("upsertPostSqls") instanceof List) {
            for (Object entryObj : (List<?>) patch.get("upsertPostSqls")) {
                if (!(entryObj instanceof Map)) continue;
                Map<String, Object> entry = (Map<String, Object>) entryObj;
                if (entry.get("postSqls") instanceof List) {
                    String tId = getString(entry, "targetId");
                    String tTable = getString(entry, "targetTable");
                    if (tTable.isEmpty()) tTable = getString(entry, "table");
                    MappingJobDsl.TargetTableSpec tgt = findTargetSpec(dsl, tId, tTable);
                    if (tgt == null && dsl.getTargets() != null && dsl.getTargets().size() == 1) {
                        tgt = dsl.getTargets().get(0);
                    }
                    if (tgt == null) {
                        throw new McpToolRecoveryException("TARGET_NOT_FOUND",
                                "patch.upsertPostSqls 未找到目标表: " + (!tTable.isEmpty() ? tTable : tId), null);
                    }
                    upsertTargetPostSqls(tgt, (List<?>) entry.get("postSqls"));
                } else {
                    String tId = getString(entry, "targetId");
                    String tTable = getString(entry, "targetTable");
                    MappingJobDsl.TargetTableSpec tgt = (!tId.isEmpty() || !tTable.isEmpty())
                            ? findTargetSpec(dsl, tId, tTable)
                            : (dsl.getTargets() != null && !dsl.getTargets().isEmpty() ? dsl.getTargets().get(0) : null);
                    if (tgt == null) {
                        throw new McpToolRecoveryException("TARGET_NOT_FOUND",
                                "patch.upsertPostSqls 未找到目标表: " + (!tTable.isEmpty() ? tTable : tId), null);
                    }
                    upsertTargetPostSqls(tgt, Collections.singletonList(entry));
                }
            }
        }

        if (patch.get("removePostSqls") instanceof List) {
            List<?> rawRem = (List<?>) patch.get("removePostSqls");
            List<String> flatKeys = new ArrayList<String>();
            for (Object entryObj : rawRem) {
                if (entryObj instanceof String) {
                    String key = ((String) entryObj).trim();
                    if (!key.isEmpty()) flatKeys.add(key);
                } else if (entryObj instanceof Map) {
                    Map<String, Object> entry = (Map<String, Object>) entryObj;
                    String tId = getString(entry, "targetId");
                    String tTable = getString(entry, "targetTable");
                    if (tTable.isEmpty()) tTable = getString(entry, "table");
                    MappingJobDsl.TargetTableSpec tgt = findTargetSpec(dsl, tId, tTable);
                    if (tgt == null && dsl.getTargets() != null && dsl.getTargets().size() == 1) {
                        tgt = dsl.getTargets().get(0);
                    }
                    if (tgt == null) {
                        throw new McpToolRecoveryException("TARGET_NOT_FOUND",
                                "patch.removePostSqls 未找到目标表: " + (!tTable.isEmpty() ? tTable : tId), null);
                    }
                    List<String> keys = new ArrayList<String>();
                    keys.addAll(getStringList(entry, "ids"));
                    keys.addAll(getStringList(entry, "names"));
                    keys.addAll(getStringList(entry, "postSqls"));
                    String singleId = getString(entry, "id");
                    if (!singleId.isEmpty()) keys.add(singleId);
                    String singleName = getString(entry, "name");
                    if (!singleName.isEmpty()) keys.add(singleName);
                    removeTargetPostSqls(tgt, keys);
                }
            }
            if (!flatKeys.isEmpty() && dsl.getTargets() != null && !dsl.getTargets().isEmpty()) {
                removeTargetPostSqls(dsl.getTargets().get(0), flatKeys);
            }
        }
        return nextName;
    }

    private void removeTargetFieldMappings(MappingJobDsl.TargetTableSpec tgt, List<String> targetCols) {
        if (tgt == null || tgt.getFieldMappings() == null || targetCols == null || targetCols.isEmpty()) {
            return;
        }
        Set<String> remLower = new HashSet<String>();
        for (String c : targetCols) {
            if (c != null && !c.trim().isEmpty()) {
                remLower.add(c.trim().toLowerCase(Locale.ROOT));
            }
        }
        List<MappingJobDsl.FieldMappingSpec> kept = new ArrayList<MappingJobDsl.FieldMappingSpec>();
        for (MappingJobDsl.FieldMappingSpec fm : tgt.getFieldMappings()) {
            if (fm == null) continue;
            String tc = fm.getTargetCol() != null ? fm.getTargetCol().trim().toLowerCase(Locale.ROOT) : "";
            if (tc.isEmpty() || !remLower.contains(tc)) {
                kept.add(fm);
            }
        }
        tgt.setFieldMappings(kept);
    }

    // ==================== 11. mig_batch_generate_jobs ====================

    @SuppressWarnings("unchecked")
    private Map<String, Object> handleBatchGenerateJobs(Map<String, Object> args) {
        Long projectId = getLong(args, "projectId");
        requireNotNull(projectId, "批量生成映射任务必须提供 projectId");
        projectService.getById(projectId);

        boolean autoSelect = getBool(args, "autoSelectMatched", false);
        boolean createSkeletonForUnmatched = getBool(args, "createSkeletonForUnmatched", false);
        int minScore = clamp(getInt(args, "minMatchScore", 90), 50, 100);
        String keyword = getString(args, "keyword");
        int limit = clamp(getInt(args, "limit", 100), 1, MAX_BATCH_GENERATE_ITEMS);
        String writeMode = getString(args, "writeMode");
        if (writeMode.isEmpty()) writeMode = "AUTO";
        String preCleanMode = getString(args, "preCleanMode");
        if (preCleanMode.isEmpty()) preCleanMode = "NONE";
        int batchSize = clamp(getInt(args, "batchSize", 5000), 100, 50000);
        boolean defaultNullFallback = getBool(args, "defaultNullFallback", true);
        boolean confirmTruncate = getBool(args, "confirmTruncate", false);
        boolean validateOnly = getBool(args, "validateOnly", false);

        List<MappingJobService.BatchGenerateItem> items = new ArrayList<MappingJobService.BatchGenerateItem>();
        if (args.get("items") instanceof List) {
            for (Object obj : (List<?>) args.get("items")) {
                if (!(obj instanceof Map)) continue;
                Map<String, Object> m = (Map<String, Object>) obj;
                String src = getString(m, "sourceTable");
                String tgt = getString(m, "targetTable");
                if (src.isEmpty()) continue;
                MappingJobService.BatchGenerateItem it = new MappingJobService.BatchGenerateItem();
                it.setSourceTable(src);
                if (!tgt.isEmpty()) {
                    it.setTargetTable(tgt);
                }
                String jName = getString(m, "jobName");
                if (!jName.isEmpty()) it.setJobName(jName);
                items.add(it);
                if (items.size() >= MAX_BATCH_GENERATE_ITEMS) break;
            }
        } else if (autoSelect || createSkeletonForUnmatched) {
            Set<String> excludedLower = new HashSet<String>();
            for (String ex : getStringList(args, "excludeTables")) {
                excludedLower.add(ex.toLowerCase(Locale.ROOT));
            }
            MappingJobService.BatchPreviewResult preview = mappingJobService.batchPreview(projectId);
            if (preview.getItems() != null) {
                for (MappingJobService.BatchPreviewItem pi : preview.getItems()) {
                    if (pi.isAlreadyMapped() || pi.isIgnored()) continue;
                    if (excludedLower.contains(pi.getSourceTable().trim().toLowerCase(Locale.ROOT))) continue;
                    if (!matchesFuzzy(keyword, pi.getSourceTable(), pi.getSourceComment(), pi.getMatchedTargetTable())) {
                        continue;
                    }
                    boolean matched = !isBlank(pi.getMatchedTargetTable())
                            && pi.getMatchScore() != null
                            && pi.getMatchScore().intValue() >= minScore;
                    if (matched) {
                        MappingJobService.BatchGenerateItem it = new MappingJobService.BatchGenerateItem();
                        it.setSourceTable(pi.getSourceTable());
                        it.setTargetTable(pi.getMatchedTargetTable());
                        items.add(it);
                    } else if (createSkeletonForUnmatched) {
                        MappingJobService.BatchGenerateItem it = new MappingJobService.BatchGenerateItem();
                        it.setSourceTable(pi.getSourceTable());
                        it.setTargetTable(null);
                        items.add(it);
                    } else {
                        continue;
                    }
                    if (items.size() >= limit) break;
                }
            }
        } else {
            throw new McpToolRecoveryException("MCP_ARG_REQUIRED",
                    "请传 items 数组 [{sourceTable, targetTable?}]，或设 autoSelectMatched=true 自动选取高置信度匹配表",
                    McpSchemaBuilder.example("hint", "建议先调 mig_design_and_dryrun(action=\"batchPreview\", projectId=\"" + projectId + "\") 查看推荐匹配情况"));
        }

        if (items.isEmpty()) {
            Map<String, Object> emptyOut = new LinkedHashMap<String, Object>();
            emptyOut.put("operation", "NO_OP");
            emptyOut.put("projectId", String.valueOf(projectId));
            emptyOut.put("candidateCount", Integer.valueOf(0));
            emptyOut.put("message", "未找到符合条件的待生成 1:1 映射表对（可能已全部映射、被忽略或低于 minMatchScore=" + minScore + "）");
            return emptyOut;
        }

        if (validateOnly) {
            MigProject project = projectService.getById(projectId);
            Set<String> srcExisting = loadTableNameSetLower(project.getSourceDsId(), project.getSourceSchema());
            Set<String> tgtExisting = loadTableNameSetLower(project.getTargetDsId(), project.getTargetSchema());
            List<String> missingSrc = new ArrayList<String>();
            List<String> missingTgt = new ArrayList<String>();
            int skeletonNoTargetCount = 0;
            List<Map<String, Object>> previewPairs = new ArrayList<Map<String, Object>>(items.size());
            for (MappingJobService.BatchGenerateItem it : items) {
                boolean sOk = srcExisting.isEmpty() || srcExisting.contains(it.getSourceTable().trim().toLowerCase(Locale.ROOT));
                boolean hasTarget = !isBlank(it.getTargetTable());
                boolean tOk = !hasTarget || tgtExisting.isEmpty() || tgtExisting.contains(it.getTargetTable().trim().toLowerCase(Locale.ROOT));
                if (!sOk) missingSrc.add(it.getSourceTable());
                if (hasTarget && !tOk) missingTgt.add(it.getTargetTable());
                if (!hasTarget) skeletonNoTargetCount++;
                Map<String, Object> pm = new LinkedHashMap<String, Object>();
                pm.put("sourceTable", it.getSourceTable());
                pm.put("targetTable", hasTarget ? it.getTargetTable() : null);
                if (!hasTarget) pm.put("skeletonDisabled", Boolean.TRUE);
                if (!sOk) pm.put("sourceExists", Boolean.FALSE);
                if (hasTarget && !tOk) pm.put("targetExists", Boolean.FALSE);
                if (!isBlank(it.getJobName())) pm.put("jobName", it.getJobName());
                previewPairs.add(pm);
            }
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("validateOnly", Boolean.TRUE);
            out.put("projectId", String.valueOf(projectId));
            out.put("candidateCount", Integer.valueOf(previewPairs.size()));
            if (skeletonNoTargetCount > 0) {
                out.put("noTargetCount", Integer.valueOf(skeletonNoTargetCount));
                out.put("skeletonNoTargetCount", Integer.valueOf(skeletonNoTargetCount));
            }
            out.put("writeMode", writeMode.toUpperCase(Locale.ROOT));
            out.put("preCleanMode", preCleanMode.toUpperCase(Locale.ROOT));
            out.put("batchSize", Integer.valueOf(batchSize));
            out.put("defaultNullFallback", Boolean.valueOf(defaultNullFallback));
            if (!missingSrc.isEmpty()) out.put("missingSourceTables", missingSrc);
            if (!missingTgt.isEmpty()) {
                out.put("missingTargetTables", missingTgt);
                out.put("warnings", Collections.singletonList(
                        "有 " + missingTgt.size() + " 张目标表在目标库中不存在，直接生成将会失败；请先用 previewDdl 生成建表 SQL 或核对目标表名。"));
            }
            out.put("items", previewPairs);
            return out;
        }

        if ("TRUNCATE".equalsIgnoreCase(preCleanMode) && !confirmTruncate) {
            throw new McpToolRecoveryException("TRUNCATE_CONFIRM_REQUIRED",
                    "高危安全拦截：批量生成勾选了 preCleanMode=\"TRUNCATE\"（将导致后续迁移清空全部 " + items.size()
                            + " 张目标表）。若用户明确要求，请显式传 confirmTruncate=true，否则请改为 preCleanMode=\"NONE\"。",
                    McpSchemaBuilder.example("affectedTableCount", Integer.valueOf(items.size()), "safeDefault", "NONE"));
        }

        MappingJobService.BatchGenerateReq req = new MappingJobService.BatchGenerateReq();
        req.setItems(items);
        req.setWriteMode(writeMode.toUpperCase(Locale.ROOT));
        req.setPreCleanMode(preCleanMode.toUpperCase(Locale.ROOT));
        req.setBatchSize(Integer.valueOf(batchSize));
        req.setDefaultNullFallback(Boolean.valueOf(defaultNullFallback));

        MappingJobService.BatchGenerateResult res = mappingJobService.batchGenerate(projectId, req);
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("operation", "BATCH_CREATED");
        out.put("projectId", String.valueOf(projectId));
        out.put("requestedCount", Integer.valueOf(items.size()));
        out.put("createdCount", Integer.valueOf(res.getCreatedCount()));
        out.put("emptyFieldCount", Integer.valueOf(res.getEmptyFieldCount()));
        out.put("noTargetCount", Integer.valueOf(res.getNoTargetCount()));
        out.put("skippedCount", Integer.valueOf(res.getSkippedCount()));
        out.put("failedCount", Integer.valueOf(res.getFailedCount()));
        out.put("createdJobCodes", res.getCreatedJobCodes());
        if (res.getWarnings() != null && !res.getWarnings().isEmpty()) {
            out.put("warnings", res.getWarnings());
        }
        if (res.getErrors() != null && !res.getErrors().isEmpty()) {
            out.put("errors", res.getErrors());
        }
        out.put("nextStepTip", "可调用 mig_query_jobs(action=\"list\", projectId=\"" + projectId
                + "\") 查看已生成任务，或抽检重点任务调 mig_design_and_dryrun(action=\"dryRun\") 验证。");
        return out;
    }

    private void upsertTargetFieldMappings(MappingJobDsl.TargetTableSpec tgt, List<?> items) {
        if (tgt.getFieldMappings() == null) {
            tgt.setFieldMappings(new ArrayList<MappingJobDsl.FieldMappingSpec>());
        }
        for (Object obj : items) {
            MappingJobDsl.FieldMappingSpec fm = objectMapper.convertValue(obj, MappingJobDsl.FieldMappingSpec.class);
            if (fm == null) continue;
            if (fm.getMode() == null || fm.getMode().trim().isEmpty()) fm.setMode("DIRECT");
            if (fm.getOnExceedLen() == null || fm.getOnExceedLen().trim().isEmpty()) fm.setOnExceedLen("ERROR");
            if (!MappingJobDsl.hasTargetCol(fm)) {
                // Blank targetCol placeholder row: append with targetCol="" and default reviewStatus="PENDING"
                fm.setTargetCol("");
                if (isBlank(fm.getReviewStatus())) {
                    fm.setReviewStatus("PENDING");
                }
                tgt.getFieldMappings().add(fm);
                continue;
            }
            String trimmedTgt = fm.getTargetCol().trim();
            fm.setTargetCol(trimmedTgt);
            boolean replaced = false;
            for (int i = 0; i < tgt.getFieldMappings().size(); i++) {
                MappingJobDsl.FieldMappingSpec ex = tgt.getFieldMappings().get(i);
                if (ex != null && ex.getTargetCol() != null && ex.getTargetCol().trim().equalsIgnoreCase(trimmedTgt)) {
                    tgt.getFieldMappings().set(i, fm);
                    replaced = true;
                    break;
                }
            }
            if (!replaced) {
                tgt.getFieldMappings().add(fm);
            }
        }
    }

    // ==================== 智能补全常规字段（大幅降低 AI 输出 Token） ====================

    private int autoFillRemainingTargetFields(MigProject project, MappingJobDsl dsl, boolean defaultNullFallback) {
        List<MappingJobService.ColBrief> srcBriefs = collectSourceColBriefs(project, dsl);
        if (srcBriefs.isEmpty() || dsl.getTargets() == null || dsl.getTargets().isEmpty()) {
            return 0;
        }
        int totalAdded = 0;
        String srcTableCtx = "SINGLE".equalsIgnoreCase(dsl.getSource().getMode())
                && dsl.getSource().getBaseTable() != null
                ? dsl.getSource().getBaseTable().getTable() : null;

        for (MappingJobDsl.TargetTableSpec tgt : dsl.getTargets()) {
            if (tgt.getTable() == null || tgt.getTable().trim().isEmpty()) continue;
            TableMeta tgtMeta;
            try {
                String tSchema = tgt.getSchema() != null && !tgt.getSchema().trim().isEmpty()
                        ? tgt.getSchema() : project.getTargetSchema();
                tgtMeta = metadataService.inspectTable(project.getTargetDsId(), tSchema, tgt.getTable());
            } catch (Exception e) {
                continue;
            }
            if (tgtMeta == null || tgtMeta.getColumns() == null) continue;
            if (tgt.getFieldMappings() == null) tgt.setFieldMappings(new ArrayList<MappingJobDsl.FieldMappingSpec>());

            Set<String> mappedCols = new HashSet<String>();
            for (MappingJobDsl.FieldMappingSpec fm : MappingJobDsl.effectiveFieldMappings(tgt)) {
                mappedCols.add(fm.getTargetCol().trim().toLowerCase(Locale.ROOT));
            }

            List<MappingJobService.ColBrief> unmappedTargets = new ArrayList<MappingJobService.ColBrief>();
            Map<String, ColumnMeta> tgtMetaByLower = new HashMap<String, ColumnMeta>();
            for (ColumnMeta cm : tgtMeta.getColumns()) {
                String low = cm.getName().toLowerCase(Locale.ROOT);
                tgtMetaByLower.put(low, cm);
                if (!mappedCols.contains(low)) {
                    MappingJobService.ColBrief b = new MappingJobService.ColBrief();
                    b.setName(cm.getName());
                    b.setComment(cm.getComment());
                    b.setCanonicalType(cm.getCanonicalType() != null ? cm.getCanonicalType().name() : null);
                    unmappedTargets.add(b);
                }
            }
            if (unmappedTargets.isEmpty()) continue;

            List<MappingJobService.AutoMatchPair> pairs = mappingJobService.autoMatch(
                    srcBriefs, unmappedTargets, srcTableCtx, tgt.getTable());
            for (MappingJobService.AutoMatchPair p : pairs) {
                if (p.getSourceCol() == null || p.getTargetCol() == null) continue;
                MappingJobDsl.FieldMappingSpec fm = new MappingJobDsl.FieldMappingSpec();
                fm.setTargetCol(p.getTargetCol());
                fm.setMode("DIRECT");
                fm.setSourceCol(p.getSourceCol());
                fm.setOnExceedLen("ERROR");
                if (defaultNullFallback) {
                    ColumnMeta cm = tgtMetaByLower.get(p.getTargetCol().toLowerCase(Locale.ROOT));
                    if (cm != null && !cm.isNullable() && !cm.isPrimaryKey()) {
                        fm.getTransforms().add("NULL_TO_DEFAULT");
                    }
                }
                tgt.getFieldMappings().add(fm);
                totalAdded++;
            }
        }
        return totalAdded;
    }

    private List<MappingJobService.ColBrief> collectSourceColBriefs(MigProject project, MappingJobDsl dsl) {
        List<MappingJobService.ColBrief> out = new ArrayList<MappingJobService.ColBrief>();
        if (dsl.getSource() == null) return out;
        String mode = dsl.getSource().getMode() != null ? dsl.getSource().getMode().toUpperCase(Locale.ROOT) : "SINGLE";
        try {
            if ("UNION".equals(mode)) {
                if (dsl.getSource().getUnionColumns() != null && !dsl.getSource().getUnionColumns().isEmpty()) {
                    for (MappingJobDsl.UnionColumnSpec uc : dsl.getSource().getUnionColumns()) {
                        if (uc.getOutputAlias() == null || uc.getOutputAlias().trim().isEmpty()) continue;
                        MappingJobService.ColBrief b = new MappingJobService.ColBrief();
                        b.setName(uc.getOutputAlias().trim());
                        b.setCanonicalType(uc.getCanonicalType());
                        out.add(b);
                    }
                } else if (dsl.getSource().getUnionSources() != null && !dsl.getSource().getUnionSources().isEmpty()) {
                    MappingJobDsl.UnionSourceSpec first = dsl.getSource().getUnionSources().get(0);
                    String sc = first.getSchema() != null && !first.getSchema().isEmpty() ? first.getSchema() : project.getSourceSchema();
                    TableMeta tm = metadataService.inspectTable(project.getSourceDsId(), sc, first.getTable());
                    out.addAll(toColBriefs(tm.getColumns(), null));
                }
            } else if ("SINGLE".equals(mode) || "JOIN".equals(mode)) {
                if (dsl.getSource().getBaseTable() != null && dsl.getSource().getBaseTable().getTable() != null) {
                    MappingJobDsl.TableRef base = dsl.getSource().getBaseTable();
                    String sc = base.getSchema() != null && !base.getSchema().isEmpty() ? base.getSchema() : project.getSourceSchema();
                    String alias = base.getAlias() != null && !base.getAlias().trim().isEmpty() ? base.getAlias().trim() : "t0";
                    TableMeta tm = metadataService.inspectTable(project.getSourceDsId(), sc, base.getTable());
                    out.addAll(toColBriefs(tm.getColumns(), alias));
                }
                if ("JOIN".equals(mode) && dsl.getSource().getJoins() != null) {
                    for (MappingJobDsl.JoinSpec j : dsl.getSource().getJoins()) {
                        if (j.getTable() == null || j.getTable().trim().isEmpty()) continue;
                        String sc = j.getSchema() != null && !j.getSchema().isEmpty() ? j.getSchema() : project.getSourceSchema();
                        String alias = j.getAlias() != null && !j.getAlias().trim().isEmpty() ? j.getAlias().trim() : "j";
                        TableMeta tm = metadataService.inspectTable(project.getSourceDsId(), sc, j.getTable());
                        out.addAll(toColBriefs(tm.getColumns(), alias));
                    }
                }
            } else if ("CUSTOM_SQL".equals(mode) && !isBlank(dsl.getSource().getCustomSql())) {
                List<ColumnMeta> probed = semanticAnalyzer.probeCustomSqlColumns(project, dsl.getSource());
                out.addAll(toColBriefs(probed, null));
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    // ==================== 内部辅助与精简视图工具 ====================

    private List<String> findMissingTargetTables(MigProject project, MappingJobDsl dsl) {
        if (project == null || dsl == null || dsl.getTargets() == null || dsl.getTargets().isEmpty()) {
            return Collections.emptyList();
        }
        Map<String, List<String>> tablesBySchema = new LinkedHashMap<String, List<String>>();
        for (MappingJobDsl.TargetTableSpec t : dsl.getTargets()) {
            if (t == null || isBlank(t.getTable())) continue;
            String sc = !isBlank(t.getSchema()) ? t.getSchema().trim() : safeStr(project.getTargetSchema());
            tablesBySchema.computeIfAbsent(sc, k -> new ArrayList<String>()).add(t.getTable().trim());
        }
        List<String> missing = new ArrayList<String>();
        for (Map.Entry<String, List<String>> e : tablesBySchema.entrySet()) {
            try {
                Map<String, TableMeta> metaMap = metadataService.inspectTablesBatch(
                        project.getTargetDsId(), e.getKey().isEmpty() ? null : e.getKey(), e.getValue(), false);
                for (String tbl : new LinkedHashSet<String>(e.getValue())) {
                    TableMeta tm = findTableMetaIgnoreCase(metaMap, tbl);
                    if (tm == null || tm.getColumns() == null || tm.getColumns().isEmpty()) {
                        missing.add(tbl);
                    }
                }
            } catch (Exception ignored) {
            }
        }
        return missing;
    }

    private Set<String> loadTableNameSetLower(Long dsId, String schema) {
        Set<String> set = new HashSet<String>();
        if (dsId == null) return set;
        try {
            List<TableSummary> list = metadataService.listTables(dsId, isBlank(schema) ? null : schema, false);
            if (list != null) {
                for (TableSummary ts : list) {
                    if (ts != null && !isBlank(ts.getTableName())) {
                        set.add(ts.getTableName().trim().toLowerCase(Locale.ROOT));
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return set;
    }

    private static Object sanitizeSensitiveKeys(Object node) {
        if (node instanceof Map) {
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            for (Map.Entry<?, ?> e : ((Map<?, ?>) node).entrySet()) {
                if (e.getKey() == null) continue;
                String k = String.valueOf(e.getKey());
                String low = k.toLowerCase(Locale.ROOT);
                if ("password".equals(low) || "passwordenc".equals(low)
                        || "sshpassword".equals(low) || "sshpasswordenc".equals(low)
                        || "sshprivatekey".equals(low) || "sshprivatekeyenc".equals(low)
                        || "sshpassphrase".equals(low) || "sshpassphraseenc".equals(low)
                        || "sshprivatekeypath".equals(low)) {
                    continue;
                }
                out.put(k, sanitizeSensitiveKeys(e.getValue()));
            }
            return out;
        }
        if (node instanceof List) {
            List<Object> out = new ArrayList<Object>();
            for (Object item : (List<?>) node) {
                out.add(sanitizeSensitiveKeys(item));
            }
            return out;
        }
        return node;
    }

    private Map<String, Object> runStrictValidationReport(MappingJobDsl dsl) {
        return runStrictValidationReport(null, dsl);
    }

    private Map<String, Object> runStrictValidationReport(MigProject project, MappingJobDsl dsl) {
        Map<String, Object> rep = new LinkedHashMap<String, Object>();
        try {
            if (project != null) {
                Set<String> dictCodesUpper = null;
                try {
                    dictCodesUpper = dictService.listDictCodesUpper(project.getId());
                } catch (Exception ignored) {
                }
                Map<String, TableMeta> targetMetas = loadTargetTableMetasLower(project, dsl);
                MappingJobService.validateDslStrict(dsl, exprValidator, dictCodesUpper, targetMetas);
            } else {
                MappingJobService.validateDslStrict(dsl, exprValidator);
            }
            rep.put("valid", Boolean.TRUE);
        } catch (Exception e) {
            rep.put("valid", Boolean.FALSE);
            rep.put("errorMessage", e.getMessage());
            rep.put("hint", "请检查 source 模式/表名/ON条件、targets 字段映射、字典编码、目标表列、postSqls 及 Aviator 表达式语法（判空用 nil、字符串用单引号）");
        }
        return rep;
    }

    private Map<String, TableMeta> loadTargetTableMetasLower(MigProject project, MappingJobDsl dsl) {
        if (project == null || project.getTargetDsId() == null || dsl == null || dsl.getTargets() == null || dsl.getTargets().isEmpty()) {
            return null;
        }
        Map<String, Set<String>> tablesBySchema = new LinkedHashMap<String, Set<String>>();
        for (MappingJobDsl.TargetTableSpec t : dsl.getTargets()) {
            if (t == null || isBlank(t.getTable())) continue;
            String sc = !isBlank(t.getSchema()) ? t.getSchema().trim() : safeStr(project.getTargetSchema());
            tablesBySchema.computeIfAbsent(sc, k -> new LinkedHashSet<String>()).add(t.getTable().trim());
        }
        if (tablesBySchema.isEmpty()) {
            return null;
        }
        Map<String, TableMeta> out = new HashMap<String, TableMeta>();
        for (Map.Entry<String, Set<String>> en : tablesBySchema.entrySet()) {
            try {
                Map<String, TableMeta> batch = metadataService.inspectTablesBatch(
                        project.getTargetDsId(), en.getKey().isEmpty() ? null : en.getKey(),
                        new ArrayList<String>(en.getValue()), false);
                if (batch != null) {
                    for (Map.Entry<String, TableMeta> me : batch.entrySet()) {
                        if (me.getKey() != null && me.getValue() != null) {
                            out.put(me.getKey().trim().toLowerCase(Locale.ROOT), me.getValue());
                        }
                    }
                }
            } catch (Exception ignored) {
            }
        }
        return out.isEmpty() ? null : out;
    }

    @SuppressWarnings("unchecked")
    private List<String> extractLintWarnings(MigProject project, MappingJobDsl dsl) {
        if (project == null || dsl == null) return Collections.emptyList();
        try {
            Map<String, Object> lint = semanticAnalyzer.lintDsl(project, dsl);
            Object w = lint.get("warnings");
            if (w instanceof List) {
                return (List<String>) w;
            }
        } catch (Exception ignored) {
        }
        return Collections.emptyList();
    }

    private void enforceTruncateConfirmation(MappingJobDsl dsl, boolean confirmTruncate) {
        if (confirmTruncate) return;
        List<String> truncates = semanticAnalyzer.detectTruncateTargets(dsl);
        if (!truncates.isEmpty()) {
            throw new McpToolRecoveryException("TRUNCATE_CONFIRM_REQUIRED",
                    "高危安全拦截：DSL 中以下目标表配置了 preCleanMode=\"TRUNCATE\"（后续执行将清空表数据）：" + truncates
                            + "。若用户明确要求清空重灌，请显式传 confirmTruncate=true；否则请改为 NONE。",
                    McpSchemaBuilder.example("truncateTargets", truncates, "requiredParam", "confirmTruncate=true"));
        }
    }

    private static <T> T unwrapFuture(Future<T> future) {
        try {
            return future.get();
        } catch (Exception e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            if (cause instanceof RuntimeException) {
                throw (RuntimeException) cause;
            }
            throw new RuntimeException(cause.getMessage(), cause);
        }
    }

    private Map<String, Object> compactDslView(MappingJobDsl dsl) {
        return compactDslView(dsl, true, false, "");
    }

    private Map<String, Object> compactDslView(MappingJobDsl dsl, boolean includeFields,
                                               boolean nonDirectOnly, String fieldKeyword) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("jobCode", dsl.getJobCode());
        m.put("jobName", dsl.getJobName());
        if (dsl.getDependsOn() != null && !dsl.getDependsOn().isEmpty()) m.put("dependsOn", dsl.getDependsOn());
        m.put("source", dsl.getSource());
        if (dsl.getContextVars() != null && !dsl.getContextVars().isEmpty()) m.put("contextVars", dsl.getContextVars());
        if (dsl.getIdMappingOutput() != null && dsl.getIdMappingOutput().isEnabled()) m.put("idMappingOutput", dsl.getIdMappingOutput());
        if (dsl.getRuntimePolicy() != null) m.put("runtimePolicy", dsl.getRuntimePolicy());

        List<String> kwTokens = new ArrayList<String>();
        if (!isBlank(fieldKeyword)) {
            for (String p : fieldKeyword.split("[,;\\s]+")) {
                String t = p.trim();
                if (!t.isEmpty()) kwTokens.add(t);
            }
        }

        List<Map<String, Object>> targets = new ArrayList<Map<String, Object>>();
        if (dsl.getTargets() != null) {
            for (MappingJobDsl.TargetTableSpec t : dsl.getTargets()) {
                Map<String, Object> tm = new LinkedHashMap<String, Object>();
                tm.put("targetId", t.getTargetId());
                tm.put("schema", t.getSchema());
                tm.put("table", t.getTable());
                tm.put("pkStrategy", t.getPkStrategy());
                tm.put("writeStrategy", t.getWriteStrategy());
                if (t.getRouteCondition() != null && !"true".equalsIgnoreCase(t.getRouteCondition().trim())) {
                    tm.put("routeCondition", t.getRouteCondition());
                }
                if (t.getRowExplode() != null && t.getRowExplode().isEnabled()) {
                    tm.put("rowExplode", t.getRowExplode());
                }
                if (t.getPostSqls() != null && !t.getPostSqls().isEmpty()) {
                    List<Map<String, Object>> postSqlViews = new ArrayList<Map<String, Object>>(t.getPostSqls().size());
                    for (MappingJobDsl.PostSqlSpec ps : t.getPostSqls()) {
                        if (ps == null) continue;
                        Map<String, Object> pm = new LinkedHashMap<String, Object>();
                        pm.put("id", ps.getId());
                        pm.put("name", ps.getName());
                        pm.put("phase", MappingJobDsl.normalizePostSqlPhase(ps.getPhase()));
                        pm.put("enabled", Boolean.valueOf(ps.isEnabled()));
                        pm.put("sql", ps.getSql());
                        pm.put("onError", !isBlank(ps.getOnError()) ? ps.getOnError().trim().toUpperCase(Locale.ROOT) : "FAIL_JOB");
                        pm.put("runWhenZeroRows", Boolean.valueOf(ps.isRunWhenZeroRows()));
                        pm.put("timeoutSec", Integer.valueOf(ps.getTimeoutSec() > 0 ? ps.getTimeoutSec() : 300));
                        postSqlViews.add(pm);
                    }
                    if (!postSqlViews.isEmpty()) {
                        tm.put("postSqls", postSqlViews);
                    }
                }
                int effectiveFields = MappingJobDsl.effectiveFieldMappings(t).size();
                int totalRawFields = t.getFieldMappings() != null ? t.getFieldMappings().size() : 0;
                int placeholderFields = countPlaceholderFieldMappings(t);
                tm.put("fieldCount", Integer.valueOf(effectiveFields));
                tm.put("placeholderFieldCount", Integer.valueOf(placeholderFields));
                if (includeFields) {
                    List<Map<String, Object>> fms = new ArrayList<Map<String, Object>>();
                    if (t.getFieldMappings() != null) {
                        for (MappingJobDsl.FieldMappingSpec fm : t.getFieldMappings()) {
                            if (fm == null) continue;
                            if (nonDirectOnly && isPlainDirectField(fm)) {
                                continue;
                            }
                            if (!kwTokens.isEmpty() && !matchesAnyKeywordToken(kwTokens, fm)) {
                                continue;
                            }
                            Map<String, Object> f = new LinkedHashMap<String, Object>();
                            f.put("targetCol", fm.getTargetCol());
                            f.put("mode", fm.getMode());
                            if (fm.getSourceCol() != null && !fm.getSourceCol().isEmpty()) f.put("sourceCol", fm.getSourceCol());
                            if (fm.getExpr() != null && !fm.getExpr().isEmpty()) f.put("expr", fm.getExpr());
                            if (fm.getDictCode() != null && !fm.getDictCode().isEmpty()) f.put("dictCode", fm.getDictCode());
                            if (fm.getConstVal() != null) f.put("constVal", fm.getConstVal());
                            if (fm.getTransforms() != null && !fm.getTransforms().isEmpty()) f.put("transforms", fm.getTransforms());
                            if (fm.getDefaultVal() != null && !fm.getDefaultVal().isEmpty()) f.put("defaultVal", fm.getDefaultVal());
                            if (fm.getOnExceedLen() != null && !"ERROR".equalsIgnoreCase(fm.getOnExceedLen())) {
                                f.put("onExceedLen", fm.getOnExceedLen());
                            }
                            if (!isBlank(fm.getReviewStatus())) f.put("reviewStatus", fm.getReviewStatus());
                            if (!isBlank(fm.getRemark())) f.put("remark", fm.getRemark());
                            fms.add(f);
                        }
                    }
                    if (fms.size() != totalRawFields) {
                        tm.put("returnedFieldCount", Integer.valueOf(fms.size()));
                    }
                    tm.put("fieldMappings", fms);
                }
                targets.add(tm);
            }
        }
        m.put("targets", targets);
        return m;
    }

    private static int countPlaceholderFieldMappings(MappingJobDsl.TargetTableSpec t) {
        if (t == null || t.getFieldMappings() == null || t.getFieldMappings().isEmpty()) {
            return 0;
        }
        int cnt = 0;
        for (MappingJobDsl.FieldMappingSpec fm : t.getFieldMappings()) {
            if (fm != null && !MappingJobDsl.hasTargetCol(fm)) {
                cnt++;
            }
        }
        return cnt;
    }

    private static boolean isPlainDirectField(MappingJobDsl.FieldMappingSpec fm) {
        if (!MappingJobDsl.hasTargetCol(fm)) {
            return false;
        }
        String mode = fm.getMode() != null ? fm.getMode().trim().toUpperCase(Locale.ROOT) : "DIRECT";
        boolean hasTransforms = fm.getTransforms() != null && !fm.getTransforms().isEmpty();
        boolean hasDefault = !isBlank(fm.getDefaultVal());
        boolean hasTruncate = "TRUNCATE".equalsIgnoreCase(safeStr(fm.getOnExceedLen()));
        return "DIRECT".equals(mode) && !hasTransforms && !hasDefault && !hasTruncate;
    }

    private static boolean matchesAnyKeywordToken(List<String> tokens, MappingJobDsl.FieldMappingSpec fm) {
        for (String tok : tokens) {
            if (matchesFuzzy(tok, fm.getTargetCol(), fm.getSourceCol(), fm.getExpr(), fm.getDictCode(), fm.getConstVal(), fm.getRemark())) {
                return true;
            }
        }
        return false;
    }

    private Map<String, Object> compactDryRunResult(DryRunExecutor.DryRunResult res) {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("sampleSql", res.getSampleSql());
        out.put("sampledSourceRows", Integer.valueOf(res.getSourceRows() != null ? res.getSourceRows().size() : 0));
        out.put("sourceColumns", res.getSourceColumns());
        out.put("errors", res.getErrors());
        List<Map<String, Object>> tgtPreviews = new ArrayList<Map<String, Object>>();
        if (res.getTargets() != null) {
            for (DryRunExecutor.TargetPreview tp : res.getTargets().values()) {
                Map<String, Object> m = new LinkedHashMap<String, Object>();
                m.put("targetId", tp.getTargetId());
                m.put("targetTable", tp.getTableName());
                m.put("columns", tp.getColumns());
                m.put("skippedCount", Integer.valueOf(tp.getSkippedCount()));
                m.put("emittedRows", Integer.valueOf(tp.getPreviewRows() != null ? tp.getPreviewRows().size() : 0));
                List<Map<String, Object>> rows = new ArrayList<Map<String, Object>>();
                if (tp.getPreviewRows() != null) {
                    int cap = Math.min(tp.getPreviewRows().size(), MAX_DRY_RUN_SAMPLES);
                    for (int i = 0; i < cap; i++) {
                        Map<String, Object> rowCopy = new LinkedHashMap<String, Object>();
                        for (Map.Entry<String, Object> e : tp.getPreviewRows().get(i).entrySet()) {
                            rowCopy.put(e.getKey(), compactCellValue(e.getValue()));
                        }
                        rows.add(rowCopy);
                    }
                }
                m.put("rows", rows);
                tgtPreviews.add(m);
            }
        }
        out.put("targetPreviews", tgtPreviews);
        return out;
    }

    private Map<String, Object> buildCompactSavedJobSummary(MigMappingJob saved, MappingJobDsl dsl,
                                                            String operation, int autoFilledCount) {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("operation", operation);
        out.put("jobId", String.valueOf(saved.getId()));
        out.put("projectId", String.valueOf(saved.getProjectId()));
        out.put("jobCode", saved.getJobCode());
        out.put("jobName", saved.getJobName());
        out.put("mappingType", saved.getMappingType());
        out.put("enabled", saved.getEnabled());
        out.put("version", saved.getVersion());
        if (autoFilledCount > 0) out.put("autoFilledFieldCount", Integer.valueOf(autoFilledCount));
        List<Map<String, Object>> tgtSummary = new ArrayList<Map<String, Object>>();
        if (dsl.getTargets() != null) {
            for (MappingJobDsl.TargetTableSpec t : dsl.getTargets()) {
                Map<String, Object> ts = new LinkedHashMap<String, Object>();
                ts.put("targetId", t.getTargetId());
                ts.put("table", t.getTable());
                ts.put("fieldCount", Integer.valueOf(MappingJobDsl.effectiveFieldMappings(t).size()));
                ts.put("placeholderFieldCount", Integer.valueOf(countPlaceholderFieldMappings(t)));
                tgtSummary.add(ts);
            }
        }
        out.put("targets", tgtSummary);
        out.put("nextStepTip", "可调用 mig_design_and_dryrun(action=\"dryRun\", jobId=\"" + saved.getId()
                + "\", sampleSize=5) 内存试跑验证，或让用户在 Web 界面复核后点击执行。");
        return out;
    }

    private void fillMissingSchemas(MappingJobDsl dsl, MigProject project) {
        if (dsl == null || project == null) return;
        if (dsl.getSource() != null) {
            if (dsl.getSource().getBaseTable() != null) {
                if (isBlank(dsl.getSource().getBaseTable().getSchema())) {
                    dsl.getSource().getBaseTable().setSchema(project.getSourceSchema());
                }
                if (isBlank(dsl.getSource().getBaseTable().getAlias())) {
                    dsl.getSource().getBaseTable().setAlias("t0");
                }
            }
            if (dsl.getSource().getJoins() != null) {
                int idx = 1;
                for (MappingJobDsl.JoinSpec j : dsl.getSource().getJoins()) {
                    if (isBlank(j.getSchema())) j.setSchema(project.getSourceSchema());
                    if (isBlank(j.getAlias())) j.setAlias("j" + idx);
                    if (isBlank(j.getType())) j.setType("LEFT_JOIN");
                    idx++;
                }
            }
            if (dsl.getSource().getUnionSources() != null) {
                for (MappingJobDsl.UnionSourceSpec u : dsl.getSource().getUnionSources()) {
                    if (isBlank(u.getSchema())) u.setSchema(project.getSourceSchema());
                }
            }
        }
        if (dsl.getTargets() != null) {
            int idx = 1;
            for (MappingJobDsl.TargetTableSpec t : dsl.getTargets()) {
                if (isBlank(t.getTargetId())) t.setTargetId("t_" + idx);
                if (isBlank(t.getSchema())) t.setSchema(project.getTargetSchema());
                idx++;
            }
        }
    }

    private void normalizeDslDefaults(MappingJobDsl dsl) {
        if (dsl.getDependsOn() == null) dsl.setDependsOn(new ArrayList<String>());
        if (dsl.getContextVars() == null) dsl.setContextVars(new ArrayList<MappingJobDsl.ContextVarSpec>());
        if (dsl.getRuntimePolicy() == null) dsl.setRuntimePolicy(new MappingJobDsl.RuntimePolicySpec());
        if (dsl.getSource() != null) {
            String mode = isBlank(dsl.getSource().getMode()) ? "SINGLE" : dsl.getSource().getMode().trim().toUpperCase(Locale.ROOT);
            dsl.getSource().setMode(mode);
            if (dsl.getSource().getSplitConfig() == null) {
                MappingJobDsl.SplitConfigSpec sc = new MappingJobDsl.SplitConfigSpec();
                sc.setStrategy(("UNION".equals(mode) || "CUSTOM_SQL".equals(mode)) ? "SINGLE_STREAM" : "AUTO");
                sc.setShardCount(("UNION".equals(mode) || "CUSTOM_SQL".equals(mode)) ? 1 : 0);
                dsl.getSource().setSplitConfig(sc);
            }
        }
        if (dsl.getTargets() != null) {
            for (MappingJobDsl.TargetTableSpec t : dsl.getTargets()) {
                if (t.getPkStrategy() == null) t.setPkStrategy(new MappingJobDsl.PkStrategySpec());
                if (t.getWriteStrategy() == null) t.setWriteStrategy(new MappingJobDsl.WriteStrategySpec());
                if (isBlank(t.getRouteCondition())) t.setRouteCondition("true");
                if (t.getFieldMappings() == null) t.setFieldMappings(new ArrayList<MappingJobDsl.FieldMappingSpec>());
                if (t.getPostSqls() != null && !t.getPostSqls().isEmpty()) {
                    List<MappingJobDsl.PostSqlSpec> normalizedPs = new ArrayList<MappingJobDsl.PostSqlSpec>(t.getPostSqls().size());
                    int psIdx = 1;
                    for (MappingJobDsl.PostSqlSpec ps : t.getPostSqls()) {
                        if (ps == null) continue;
                        normalizePostSqlSpec(ps, psIdx++);
                        normalizedPs.add(ps);
                    }
                    t.setPostSqls(normalizedPs);
                }
            }
        }
    }

    private MigMappingSnapshot resolveJobSnapshot(MigMappingJob job, Long snapshotId, Integer version) {
        if (snapshotId == null && version == null) {
            List<MigMappingSnapshot> summaries = mappingJobService.listSnapshotSummaries(job.getId());
            throw new McpToolRecoveryException("MCP_ARG_REQUIRED",
                    "请提供 snapshotId 或 version 指定要查看/回滚的历史快照",
                    buildSnapshotHint(summaries));
        }
        MigMappingSnapshot found = mappingJobService.findSnapshot(job.getId(), snapshotId, version);
        if (found != null) {
            return found;
        }
        List<MigMappingSnapshot> summaries = mappingJobService.listSnapshotSummaries(job.getId());
        throw new McpToolRecoveryException("SNAPSHOT_NOT_FOUND",
                "任务 " + job.getJobCode() + " 未找到指定历史快照"
                        + (snapshotId != null ? (" snapshotId=" + snapshotId) : (" version=" + version)),
                buildSnapshotHint(summaries));
    }

    private boolean containsTableIgnoreCase(List<String> tables, String target) {
        if (tables == null || target == null || target.isEmpty()) return false;
        for (String t : tables) {
            if (t != null && t.equalsIgnoreCase(target)) return true;
        }
        return false;
    }

    private int computeSafeWidenSize(int minRequired) {
        int padded = (int) Math.ceil(minRequired * 1.35);
        int[] tiers = new int[] { 32, 64, 128, 256, 512, 1024, 2000, 4000 };
        for (int t : tiers) {
            if (t >= padded) return t;
        }
        return Math.max(padded, 4001);
    }

    private Map<String, Object> computeSemanticDslDiff(MappingJobDsl fromDsl, MappingJobDsl toDsl) {
        Map<String, Object> diff = new LinkedHashMap<String, Object>();
        MappingJobDsl a = fromDsl != null ? fromDsl : new MappingJobDsl();
        MappingJobDsl b = toDsl != null ? toDsl : new MappingJobDsl();

        int changeCount = 0;

        // 1. Source diff
        String srcJsonA = writeJsonQuietly(a.getSource());
        String srcJsonB = writeJsonQuietly(b.getSource());
        if (!Objects.equals(srcJsonA, srcJsonB)) {
            changeCount++;
            Map<String, Object> sd = new LinkedHashMap<String, Object>();
            sd.put("before", a.getSource());
            sd.put("after", b.getSource());
            diff.put("sourceChanged", sd);
        }

        // 2. DependsOn diff
        List<String> depA = a.getDependsOn() != null ? a.getDependsOn() : Collections.<String>emptyList();
        List<String> depB = b.getDependsOn() != null ? b.getDependsOn() : Collections.<String>emptyList();
        if (!new LinkedHashSet<String>(depA).equals(new LinkedHashSet<String>(depB))) {
            changeCount++;
            List<String> added = new ArrayList<String>();
            List<String> removed = new ArrayList<String>();
            for (String d : depB) if (!depA.contains(d)) added.add(d);
            for (String d : depA) if (!depB.contains(d)) removed.add(d);
            Map<String, Object> dd = new LinkedHashMap<String, Object>();
            if (!added.isEmpty()) dd.put("added", added);
            if (!removed.isEmpty()) dd.put("removed", removed);
            diff.put("dependsOnChanged", dd);
        }

        // 3. ContextVars diff
        Map<String, String> ctxA = indexContextVars(a.getContextVars());
        Map<String, String> ctxB = indexContextVars(b.getContextVars());
        if (!ctxA.equals(ctxB)) {
            changeCount++;
            List<Map<String, Object>> ctxAdded = new ArrayList<Map<String, Object>>();
            List<Map<String, Object>> ctxRemoved = new ArrayList<Map<String, Object>>();
            List<Map<String, Object>> ctxModified = new ArrayList<Map<String, Object>>();
            for (Map.Entry<String, String> en : ctxB.entrySet()) {
                if (!ctxA.containsKey(en.getKey())) {
                    ctxAdded.add(McpSchemaBuilder.example("name", en.getKey(), "expr", en.getValue()));
                } else if (!Objects.equals(ctxA.get(en.getKey()), en.getValue())) {
                    ctxModified.add(McpSchemaBuilder.example("name", en.getKey(), "before", ctxA.get(en.getKey()), "after", en.getValue()));
                }
            }
            for (Map.Entry<String, String> en : ctxA.entrySet()) {
                if (!ctxB.containsKey(en.getKey())) {
                    ctxRemoved.add(McpSchemaBuilder.example("name", en.getKey(), "expr", en.getValue()));
                }
            }
            Map<String, Object> cd = new LinkedHashMap<String, Object>();
            if (!ctxAdded.isEmpty()) cd.put("added", ctxAdded);
            if (!ctxRemoved.isEmpty()) cd.put("removed", ctxRemoved);
            if (!ctxModified.isEmpty()) cd.put("modified", ctxModified);
            diff.put("contextVarsChanged", cd);
        }

        // 4. idMappingOutput & runtimePolicy diff
        if (!Objects.equals(writeJsonQuietly(a.getIdMappingOutput()), writeJsonQuietly(b.getIdMappingOutput()))) {
            changeCount++;
            diff.put("idMappingOutputChanged", McpSchemaBuilder.example("before", a.getIdMappingOutput(), "after", b.getIdMappingOutput()));
        }
        if (!Objects.equals(writeJsonQuietly(a.getRuntimePolicy()), writeJsonQuietly(b.getRuntimePolicy()))) {
            changeCount++;
            diff.put("runtimePolicyChanged", McpSchemaBuilder.example("before", a.getRuntimePolicy(), "after", b.getRuntimePolicy()));
        }

        // 5. Targets & FieldMappings semantic diff
        Map<String, MappingJobDsl.TargetTableSpec> tgtMapA = indexTargetsByKey(a.getTargets());
        Map<String, MappingJobDsl.TargetTableSpec> tgtMapB = indexTargetsByKey(b.getTargets());
        List<Map<String, Object>> targetDiffs = new ArrayList<Map<String, Object>>();

        for (Map.Entry<String, MappingJobDsl.TargetTableSpec> en : tgtMapB.entrySet()) {
            String key = en.getKey();
            MappingJobDsl.TargetTableSpec tb = en.getValue();
            MappingJobDsl.TargetTableSpec ta = tgtMapA.get(key);
            if (ta == null) {
                changeCount++;
                Map<String, Object> td = new LinkedHashMap<String, Object>();
                td.put("targetTable", tb.getTable());
                td.put("status", "ADDED");
                td.put("fieldCount", Integer.valueOf(MappingJobDsl.effectiveFieldMappings(tb).size()));
                td.put("placeholderFieldCount", Integer.valueOf(countPlaceholderFieldMappings(tb)));
                targetDiffs.add(td);
                continue;
            }
            Map<String, Object> metaDiff = new LinkedHashMap<String, Object>();
            if (!Objects.equals(safeStr(ta.getRouteCondition()), safeStr(tb.getRouteCondition()))) {
                metaDiff.put("routeCondition", McpSchemaBuilder.example("before", ta.getRouteCondition(), "after", tb.getRouteCondition()));
            }
            if (!Objects.equals(writeJsonQuietly(ta.getWriteStrategy()), writeJsonQuietly(tb.getWriteStrategy()))) {
                metaDiff.put("writeStrategy", McpSchemaBuilder.example("before", ta.getWriteStrategy(), "after", tb.getWriteStrategy()));
            }
            if (!Objects.equals(writeJsonQuietly(ta.getPkStrategy()), writeJsonQuietly(tb.getPkStrategy()))) {
                metaDiff.put("pkStrategy", McpSchemaBuilder.example("before", ta.getPkStrategy(), "after", tb.getPkStrategy()));
            }
            if (!Objects.equals(writeJsonQuietly(ta.getRowExplode()), writeJsonQuietly(tb.getRowExplode()))) {
                metaDiff.put("rowExplode", McpSchemaBuilder.example("before", ta.getRowExplode(), "after", tb.getRowExplode()));
            }
            List<Map<String, Object>> psBefore = normalizePostSqlsForDiff(ta.getPostSqls());
            List<Map<String, Object>> psAfter = normalizePostSqlsForDiff(tb.getPostSqls());
            if (!Objects.equals(writeJsonQuietly(psBefore), writeJsonQuietly(psAfter))) {
                metaDiff.put("postSqls", McpSchemaBuilder.example("before", psBefore, "after", psAfter));
            }

            Map<String, MappingJobDsl.FieldMappingSpec> fmA = indexFieldsByTargetCol(ta.getFieldMappings());
            Map<String, MappingJobDsl.FieldMappingSpec> fmB = indexFieldsByTargetCol(tb.getFieldMappings());
            List<Map<String, Object>> addedFields = new ArrayList<Map<String, Object>>();
            List<Map<String, Object>> removedFields = new ArrayList<Map<String, Object>>();
            List<Map<String, Object>> modifiedFields = new ArrayList<Map<String, Object>>();

            for (Map.Entry<String, MappingJobDsl.FieldMappingSpec> fe : fmB.entrySet()) {
                MappingJobDsl.FieldMappingSpec fBefore = fmA.get(fe.getKey());
                MappingJobDsl.FieldMappingSpec fAfter = fe.getValue();
                if (fBefore == null) {
                    addedFields.add(compactFieldSpecForDiff(fAfter));
                } else if (!Objects.equals(writeJsonQuietly(compactFieldSpecForDiff(fBefore)), writeJsonQuietly(compactFieldSpecForDiff(fAfter)))) {
                    Map<String, Object> md = new LinkedHashMap<String, Object>();
                    boolean isPlaceholder = !MappingJobDsl.hasTargetCol(fAfter);
                    md.put("targetCol", isPlaceholder ? "" : fAfter.getTargetCol());
                    if (isPlaceholder) {
                        md.put("placeholder", Boolean.TRUE);
                    }
                    md.put("before", compactFieldSpecForDiff(fBefore));
                    md.put("after", compactFieldSpecForDiff(fAfter));
                    modifiedFields.add(md);
                }
            }
            for (Map.Entry<String, MappingJobDsl.FieldMappingSpec> fe : fmA.entrySet()) {
                if (!fmB.containsKey(fe.getKey())) {
                    removedFields.add(compactFieldSpecForDiff(fe.getValue()));
                }
            }

            if (!metaDiff.isEmpty() || !addedFields.isEmpty() || !removedFields.isEmpty() || !modifiedFields.isEmpty()) {
                changeCount++;
                Map<String, Object> td = new LinkedHashMap<String, Object>();
                td.put("targetTable", tb.getTable());
                td.put("status", "MODIFIED");
                if (!metaDiff.isEmpty()) td.put("metaChanges", metaDiff);
                if (!addedFields.isEmpty()) td.put("addedFields", addedFields);
                if (!removedFields.isEmpty()) td.put("removedFields", removedFields);
                if (!modifiedFields.isEmpty()) td.put("modifiedFields", modifiedFields);
                targetDiffs.add(td);
            }
        }
        for (Map.Entry<String, MappingJobDsl.TargetTableSpec> en : tgtMapA.entrySet()) {
            if (!tgtMapB.containsKey(en.getKey())) {
                changeCount++;
                Map<String, Object> td = new LinkedHashMap<String, Object>();
                td.put("targetTable", en.getValue().getTable());
                td.put("status", "REMOVED");
                targetDiffs.add(td);
            }
        }
        if (!targetDiffs.isEmpty()) {
            diff.put("targetsChanged", targetDiffs);
        }
        diff.put("identical", Boolean.valueOf(changeCount == 0));
        diff.put("changeSectionCount", Integer.valueOf(changeCount));
        return diff;
    }

    private String writeJsonQuietly(Object obj) {
        if (obj == null) return "null";
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            return String.valueOf(obj);
        }
    }

    private Map<String, String> indexContextVars(List<MappingJobDsl.ContextVarSpec> vars) {
        Map<String, String> map = new LinkedHashMap<String, String>();
        if (vars != null) {
            for (MappingJobDsl.ContextVarSpec v : vars) {
                if (v != null && v.getName() != null) {
                    map.put(v.getName(), safeStr(v.getExpr()));
                }
            }
        }
        return map;
    }

    private Map<String, MappingJobDsl.TargetTableSpec> indexTargetsByKey(List<MappingJobDsl.TargetTableSpec> targets) {
        Map<String, MappingJobDsl.TargetTableSpec> map = new LinkedHashMap<String, MappingJobDsl.TargetTableSpec>();
        if (targets != null) {
            int i = 0;
            for (MappingJobDsl.TargetTableSpec t : targets) {
                if (t == null) continue;
                String k = (t.getTargetId() != null && !t.getTargetId().trim().isEmpty())
                        ? t.getTargetId().trim().toLowerCase(Locale.ROOT)
                        : (t.getTable() != null && !t.getTable().trim().isEmpty()
                        ? t.getTable().trim().toLowerCase(Locale.ROOT) : ("tgt_" + i));
                map.put(k, t);
                i++;
            }
        }
        return map;
    }

    private Map<String, MappingJobDsl.FieldMappingSpec> indexFieldsByTargetCol(List<MappingJobDsl.FieldMappingSpec> fields) {
        Map<String, MappingJobDsl.FieldMappingSpec> map = new LinkedHashMap<String, MappingJobDsl.FieldMappingSpec>();
        if (fields != null) {
            Map<String, Integer> placeholderCounts = new HashMap<String, Integer>();
            for (MappingJobDsl.FieldMappingSpec f : fields) {
                if (f == null) continue;
                if (MappingJobDsl.hasTargetCol(f)) {
                    map.put(f.getTargetCol().trim().toLowerCase(Locale.ROOT), f);
                } else {
                    String srcLow = f.getSourceCol() != null ? f.getSourceCol().trim().toLowerCase(Locale.ROOT) : "";
                    String modeUp = (f.getMode() == null || "TRANSFORM".equalsIgnoreCase(f.getMode()))
                            ? "DIRECT" : f.getMode().trim().toUpperCase(Locale.ROOT);
                    String baseKey = "\0ph|" + srcLow + "|" + modeUp;
                    int occ = placeholderCounts.containsKey(baseKey) ? placeholderCounts.get(baseKey).intValue() + 1 : 1;
                    placeholderCounts.put(baseKey, Integer.valueOf(occ));
                    map.put(baseKey + "#" + occ, f);
                }
            }
        }
        return map;
    }

    private Map<String, Object> compactFieldSpecForDiff(MappingJobDsl.FieldMappingSpec f) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("targetCol", MappingJobDsl.hasTargetCol(f) ? f.getTargetCol().trim() : "");
        String mode = (f.getMode() == null || "TRANSFORM".equalsIgnoreCase(f.getMode())) ? "DIRECT" : f.getMode().toUpperCase(Locale.ROOT);
        m.put("mode", mode);
        if (f.getSourceCol() != null && !f.getSourceCol().isEmpty()) m.put("sourceCol", f.getSourceCol());
        if (f.getExpr() != null && !f.getExpr().isEmpty()) m.put("expr", f.getExpr());
        if (f.getDictCode() != null && !f.getDictCode().isEmpty()) m.put("dictCode", f.getDictCode());
        if (f.getConstVal() != null && !f.getConstVal().isEmpty()) m.put("constVal", f.getConstVal());
        if (f.getDefaultVal() != null && !f.getDefaultVal().isEmpty()) m.put("defaultVal", f.getDefaultVal());
        if (f.getTransforms() != null && !f.getTransforms().isEmpty()) m.put("transforms", f.getTransforms());
        if (f.getOnExceedLen() != null && !"ERROR".equalsIgnoreCase(f.getOnExceedLen())) m.put("onExceedLen", f.getOnExceedLen());
        if (!isBlank(f.getReviewStatus()) && !"CONFIRMED".equalsIgnoreCase(f.getReviewStatus().trim())) {
            m.put("reviewStatus", f.getReviewStatus().trim().toUpperCase(Locale.ROOT));
        }
        if (!isBlank(f.getRemark())) {
            m.put("remark", f.getRemark().trim());
        }
        return m;
    }

    private Map<String, Object> buildSnapshotHint(List<MigMappingSnapshot> snaps) {
        List<Map<String, Object>> avail = new ArrayList<Map<String, Object>>();
        if (snaps != null) {
            for (MigMappingSnapshot s : snaps) {
                avail.add(McpSchemaBuilder.example(
                        "snapshotId", String.valueOf(s.getId()),
                        "version", s.getVersion(),
                        "changeNote", safeStr(s.getChangeNote())
                ));
            }
        }
        return McpSchemaBuilder.example("availableSnapshots", avail);
    }

    private MigMappingJob resolveJobEntity(Long projectId, Long jobId, String jobCode) {
        if (jobId != null) {
            return mappingJobService.getById(jobId);
        }
        if (projectId != null && !isBlank(jobCode)) {
            List<MigMappingJob> list = mappingJobService.listSummaryByProject(projectId);
            for (MigMappingJob j : list) {
                if (jobCode.equalsIgnoreCase(j.getJobCode()) || jobCode.equalsIgnoreCase(j.getJobName())) {
                    return mappingJobService.getById(j.getId());
                }
            }
            throw new McpToolRecoveryException("JOB_NOT_FOUND", "项目内未找到任务: " + jobCode, null);
        }
        throw new McpToolRecoveryException("MCP_ARG_REQUIRED", "请提供 jobId，或提供 projectId + jobCode", null);
    }

    private MappingJobDsl.TargetTableSpec findTargetSpec(MappingJobDsl dsl, String targetId, String table) {
        if (dsl.getTargets() == null) return null;
        for (MappingJobDsl.TargetTableSpec t : dsl.getTargets()) {
            if (!isBlank(targetId) && targetId.equalsIgnoreCase(t.getTargetId())) return t;
            if (!isBlank(table) && table.equalsIgnoreCase(t.getTable())) return t;
        }
        return null;
    }

    private MappingJobDsl parseDslArg(Object raw) throws Exception {
        if (raw == null) return null;
        if (raw instanceof String) {
            String s = ((String) raw).trim();
            return s.isEmpty() ? null : objectMapper.readValue(s, MappingJobDsl.class);
        }
        return objectMapper.convertValue(raw, MappingJobDsl.class);
    }

    private MappingJobDsl parseDslQuietly(String json) {
        if (isBlank(json)) return null;
        try {
            return objectMapper.readValue(json, MappingJobDsl.class);
        } catch (Exception e) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private List<MigDictItem> parseDictItems(Map<String, Object> args) {
        if (args.get("items") instanceof List) {
            List<MigDictItem> list = new ArrayList<MigDictItem>();
            for (Object o : (List<?>) args.get("items")) {
                if (!(o instanceof Map)) continue;
                Map<String, Object> m = (Map<String, Object>) o;
                MigDictItem it = new MigDictItem();
                it.setSourceVal(safeStr(m.get("sourceVal")));
                it.setTargetVal(safeStr(m.get("targetVal")));
                it.setRemark(m.get("remark") != null ? String.valueOf(m.get("remark")) : null);
                list.add(it);
            }
            return list;
        }
        if (args.get("mapping") instanceof Map) {
            List<MigDictItem> list = new ArrayList<MigDictItem>();
            for (Map.Entry<?, ?> e : ((Map<?, ?>) args.get("mapping")).entrySet()) {
                MigDictItem it = new MigDictItem();
                it.setSourceVal(safeStr(e.getKey()));
                it.setTargetVal(safeStr(e.getValue()));
                list.add(it);
            }
            return list;
        }
        return null;
    }

    private Map<Long, MigDatasource> indexDatasources() {
        Map<Long, MigDatasource> map = new HashMap<Long, MigDatasource>();
        for (MigDatasource ds : datasourceService.listAll()) {
            map.put(ds.getId(), ds);
        }
        return map;
    }

    private Map<String, Object> toProjectSummary(MigProject p, Map<Long, MigDatasource> dsById) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("id", String.valueOf(p.getId()));
        m.put("projectCode", p.getProjectCode());
        m.put("name", p.getName());
        m.put("sourceDsId", p.getSourceDsId() != null ? String.valueOf(p.getSourceDsId()) : null);
        MigDatasource sds = dsById.get(p.getSourceDsId());
        if (sds != null) {
            m.put("sourceDsName", sds.getName());
            m.put("sourceDbType", sds.getDbType());
        }
        m.put("sourceSchema", p.getSourceSchema());
        m.put("targetDsId", p.getTargetDsId() != null ? String.valueOf(p.getTargetDsId()) : null);
        MigDatasource tds = dsById.get(p.getTargetDsId());
        if (tds != null) {
            m.put("targetDsName", tds.getName());
            m.put("targetDbType", tds.getDbType());
        }
        m.put("targetSchema", p.getTargetSchema());
        if (p.getRemark() != null && !p.getRemark().isEmpty()) m.put("remark", p.getRemark());
        return m;
    }

    private Map<String, Object> buildDatasourceIdRecoveryHint() {
        List<Map<String, Object>> ds = new ArrayList<Map<String, Object>>();
        for (MigDatasource d : datasourceService.listAll()) {
            ds.add(McpSchemaBuilder.example(
                    "id", String.valueOf(d.getId()),
                    "name", d.getName(),
                    "role", d.getRole() != null ? d.getRole() : "BOTH",
                    "dbType", d.getDbType(),
                    "defaultSchema", d.getDefaultSchema()));
        }
        return McpSchemaBuilder.example("availableDatasources", ds);
    }

    private Map<String, Object> buildAutoRecoveryHint(String toolName, Map<String, Object> args, String msg) {
        if (msg != null && (msg.contains("数据源不存在")
                || msg.contains("datasource")
                || msg.contains("仅配置为")
                || msg.contains("不能作为来源库")
                || msg.contains("不能作为目标库")
                || msg.contains("数据源用途"))) {
            return buildDatasourceIdRecoveryHint();
        }
        if ("mig_create_mapping_job".equals(toolName) || "mig_update_mapping_job".equals(toolName)) {
            return McpSchemaBuilder.example("tip", "请先用 mig_inspect_metadata(projectId=..., side=\"both\", ...) 核对真实表名/列名，并用 mig_query_platform(sections=[\"dslGuide\"]) 检查 DSL 字段格式。");
        }
        return null;
    }

    private Map<String, Object> buildErrorEnvelope(String toolName, String code, String message,
                                                   long startMs, Map<String, Object> recoveryHint) {
        Map<String, Object> res = new LinkedHashMap<String, Object>();
        res.put("ok", Boolean.FALSE);
        res.put("tool", toolName);
        res.put("errorCode", code);
        res.put("error", message);
        res.put("elapsedMs", Long.valueOf(System.currentTimeMillis() - startMs));
        if (recoveryHint != null && !recoveryHint.isEmpty()) {
            res.put("recoveryHint", recoveryHint);
        }
        return res;
    }

    private List<MappingJobService.ColBrief> toColBriefs(List<ColumnMeta> cols, String aliasPrefix) {
        List<MappingJobService.ColBrief> out = new ArrayList<MappingJobService.ColBrief>();
        if (cols == null) return out;
        String prefix = isBlank(aliasPrefix) ? "" : (aliasPrefix.trim() + ".");
        for (ColumnMeta c : cols) {
            MappingJobService.ColBrief b = new MappingJobService.ColBrief();
            b.setName(prefix + c.getName());
            b.setComment(c.getComment());
            b.setCanonicalType(c.getCanonicalType() != null ? c.getCanonicalType().name() : null);
            out.add(b);
        }
        return out;
    }

    private static TableMeta findTableMetaIgnoreCase(Map<String, TableMeta> map, String name) {
        if (map == null || name == null) return null;
        if (map.containsKey(name)) return map.get(name);
        for (Map.Entry<String, TableMeta> e : map.entrySet()) {
            if (e.getKey() != null && e.getKey().equalsIgnoreCase(name)) return e.getValue();
        }
        return null;
    }

    private static String formatCompactType(ColumnMeta c) {
        String base = !isBlank(c.getNativeType()) ? c.getNativeType()
                : (c.getCanonicalType() != null ? c.getCanonicalType().name() : "UNKNOWN");
        if (base.contains("(")) return base;
        if (c.getPrecision() > 0 && c.getScale() > 0) {
            return base + "(" + c.getPrecision() + "," + c.getScale() + ")";
        }
        if (c.getPrecision() > 0 && base.toUpperCase(Locale.ROOT).startsWith("NUM")) {
            return base + "(" + c.getPrecision() + ")";
        }
        if (c.getLength() > 0 && !base.toUpperCase(Locale.ROOT).contains("DATE")
                && !base.toUpperCase(Locale.ROOT).contains("TIME")
                && !base.toUpperCase(Locale.ROOT).contains("CLOB")
                && !base.toUpperCase(Locale.ROOT).contains("BLOB")
                && !base.toUpperCase(Locale.ROOT).contains("TEXT")
                && !base.toUpperCase(Locale.ROOT).contains("INT")) {
            return base + "(" + c.getLength() + ")";
        }
        return base;
    }

    private static Object compactCellValue(Object val) {
        if (val == null) return null;
        if (val instanceof String) {
            return truncateStr((String) val, MAX_CELL_STR_LEN);
        }
        return val;
    }

    private static String maskJdbcUrlCredentials(String url) {
        if (url == null) return "";
        return url.replaceAll("(?i)(password|pwd)=[^&;]+", "$1=******");
    }

    private static boolean matchesFuzzy(String rawQuery, String... fields) {
        if (isBlank(rawQuery)) return true;
        String q = rawQuery.trim().toLowerCase(Locale.ROOT);
        String compactQ = FUZZY_SEP_PATTERN.matcher(q).replaceAll("");
        String[] tokens = q.split("\\s+");
        for (String f : fields) {
            if (f == null || f.isEmpty()) continue;
            String low = f.toLowerCase(Locale.ROOT);
            if (low.contains(q)) return true;
            if (!compactQ.isEmpty() && FUZZY_SEP_PATTERN.matcher(low).replaceAll("").contains(compactQ)) {
                return true;
            }
        }
        if (tokens.length > 1) {
            for (String tok : tokens) {
                if (tok.isEmpty()) continue;
                String cTok = FUZZY_SEP_PATTERN.matcher(tok).replaceAll("");
                boolean hit = false;
                for (String f : fields) {
                    if (f == null || f.isEmpty()) continue;
                    String low = f.toLowerCase(Locale.ROOT);
                    if (low.contains(tok) || (!cTok.isEmpty() && FUZZY_SEP_PATTERN.matcher(low).replaceAll("").contains(cTok))) {
                        hit = true;
                        break;
                    }
                }
                if (!hit) return false;
            }
            return true;
        }
        return false;
    }

    private static <T> Map<String, Object> paginateList(String listKey, List<T> all, int page, int pageSize) {
        int total = all.size();
        int from = (page - 1) * pageSize;
        List<T> slice = from >= total ? Collections.<T>emptyList() : all.subList(from, Math.min(total, from + pageSize));
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("total", Integer.valueOf(total));
        out.put("page", Integer.valueOf(page));
        out.put("pageSize", Integer.valueOf(pageSize));
        out.put(listKey, slice);
        return out;
    }

    private static String buildAuditResource(String toolName, Map<String, Object> args) {
        if (args.get("batchConfig") instanceof Map) {
            String pid = getString(args, "projectId");
            return toolName + ":batchConfig" + (!pid.isEmpty() ? ("#project:" + pid) : "");
        }
        if (args.get("resolveFieldReviews") instanceof Map) {
            String jid = getString(args, "jobId");
            String jc = getString(args, "jobCode");
            return toolName + ":resolveFieldReviews" + (!jid.isEmpty() ? ("#" + jid) : (!jc.isEmpty() ? (":" + jc) : ""));
        }
        if (args.get("enableIdMapping") instanceof Map) {
            String jid = getString(args, "jobId");
            String jc = getString(args, "jobCode");
            return toolName + ":enableIdMapping" + (!jid.isEmpty() ? ("#" + jid) : (!jc.isEmpty() ? (":" + jc) : ""));
        }
        String jobName = getString(args, "jobName");
        if (!jobName.isEmpty()) return toolName + ":" + jobName;
        String name = getString(args, "name");
        if (!name.isEmpty()) return toolName + ":" + name;
        String jobId = getString(args, "jobId");
        if (!jobId.isEmpty()) return toolName + "#" + jobId;
        String jobCode = getString(args, "jobCode");
        if (!jobCode.isEmpty()) return toolName + ":" + jobCode;
        String dictCode = getString(args, "dictCode");
        if (!dictCode.isEmpty()) return toolName + ":" + dictCode;
        String projectId = getString(args, "projectId");
        if (!projectId.isEmpty()) return toolName + "#project:" + projectId;
        return toolName;
    }

    private Map<String, Object> toTableSequenceSummary(TableSequenceConfig cfg) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        if (cfg == null) {
            m.put("enabled", Boolean.FALSE);
            return m;
        }
        m.put("enabled", Boolean.valueOf(cfg.isEnabled()));
        if (!isBlank(cfg.getSchema())) m.put("schema", cfg.getSchema());
        if (!isBlank(cfg.getTableName())) m.put("tableName", cfg.getTableName());
        if (!isBlank(cfg.getCodeColumn())) m.put("codeColumn", cfg.getCodeColumn());
        if (!isBlank(cfg.getValueColumn())) m.put("valueColumn", cfg.getValueColumn());
        if (!isBlank(cfg.getPrefixColumn())) m.put("prefixColumn", cfg.getPrefixColumn());
        if (!isBlank(cfg.getLengthColumn())) m.put("lengthColumn", cfg.getLengthColumn());
        m.put("valueMode", cfg.normalizedValueMode());
        m.put("autoSync", Boolean.valueOf(cfg.isAutoSync()));
        return m;
    }

    @SuppressWarnings("unchecked")
    private void upsertTargetPostSqls(MappingJobDsl.TargetTableSpec tgt, List<?> items) {
        if (tgt.getPostSqls() == null) {
            tgt.setPostSqls(new ArrayList<MappingJobDsl.PostSqlSpec>());
        }
        int seq = tgt.getPostSqls().size() + 1;
        for (Object obj : items) {
            if (obj == null) continue;
            MappingJobDsl.PostSqlSpec ps;
            if (obj instanceof Map) {
                Map<String, Object> m = (Map<String, Object>) obj;
                ps = new MappingJobDsl.PostSqlSpec();
                String idVal = getString(m, "id");
                if (!idVal.isEmpty()) ps.setId(idVal);
                String nameVal = getString(m, "name");
                if (!nameVal.isEmpty()) ps.setName(nameVal);
                String phaseVal = getString(m, "phase");
                ps.setPhase(MappingJobDsl.normalizePostSqlPhase(phaseVal));
                ps.setEnabled(getBool(m, "enabled", true));
                ps.setSql(m.get("sql") != null ? String.valueOf(m.get("sql")) : "");
                String onErrorVal = getString(m, "onError");
                ps.setOnError(!onErrorVal.isEmpty() ? onErrorVal.toUpperCase(Locale.ROOT) : "FAIL_JOB");
                ps.setRunWhenZeroRows(getBool(m, "runWhenZeroRows", false));
                int timeoutVal = getInt(m, "timeoutSec", 300);
                ps.setTimeoutSec(timeoutVal > 0 ? timeoutVal : 300);
            } else {
                ps = objectMapper.convertValue(obj, MappingJobDsl.PostSqlSpec.class);
            }
            if (ps == null) continue;

            String incomingId = !isBlank(ps.getId()) ? ps.getId().trim() : "";
            String incomingName = !isBlank(ps.getName()) ? ps.getName().trim() : "";
            int matchedIdx = -1;
            for (int i = 0; i < tgt.getPostSqls().size(); i++) {
                MappingJobDsl.PostSqlSpec ex = tgt.getPostSqls().get(i);
                if (ex == null) continue;
                if (!incomingId.isEmpty() && !isBlank(ex.getId()) && incomingId.equalsIgnoreCase(ex.getId().trim())) {
                    matchedIdx = i;
                    break;
                }
            }
            if (matchedIdx < 0 && !incomingName.isEmpty()) {
                for (int i = 0; i < tgt.getPostSqls().size(); i++) {
                    MappingJobDsl.PostSqlSpec ex = tgt.getPostSqls().get(i);
                    if (ex == null) continue;
                    if (!isBlank(ex.getName()) && incomingName.equalsIgnoreCase(ex.getName().trim())) {
                        matchedIdx = i;
                        break;
                    }
                }
            }
            if (matchedIdx >= 0) {
                MappingJobDsl.PostSqlSpec prev = tgt.getPostSqls().get(matchedIdx);
                if (incomingId.isEmpty() && prev != null && !isBlank(prev.getId())) {
                    ps.setId(prev.getId());
                }
                normalizePostSqlSpec(ps, seq++);
                tgt.getPostSqls().set(matchedIdx, ps);
            } else {
                normalizePostSqlSpec(ps, seq++);
                tgt.getPostSqls().add(ps);
            }
        }
    }

    private void removeTargetPostSqls(MappingJobDsl.TargetTableSpec tgt, List<String> keys) {
        if (tgt == null || tgt.getPostSqls() == null || keys == null || keys.isEmpty()) {
            return;
        }
        Set<String> remLower = new HashSet<String>();
        for (String k : keys) {
            if (k != null && !k.trim().isEmpty()) {
                remLower.add(k.trim().toLowerCase(Locale.ROOT));
            }
        }
        List<MappingJobDsl.PostSqlSpec> kept = new ArrayList<MappingJobDsl.PostSqlSpec>();
        for (MappingJobDsl.PostSqlSpec ps : tgt.getPostSqls()) {
            if (ps == null) continue;
            String idLow = !isBlank(ps.getId()) ? ps.getId().trim().toLowerCase(Locale.ROOT) : "";
            String nameLow = !isBlank(ps.getName()) ? ps.getName().trim().toLowerCase(Locale.ROOT) : "";
            if ((!idLow.isEmpty() && remLower.contains(idLow)) || (!nameLow.isEmpty() && remLower.contains(nameLow))) {
                continue;
            }
            kept.add(ps);
        }
        tgt.setPostSqls(kept);
    }

    private static void normalizePostSqlSpec(MappingJobDsl.PostSqlSpec ps, int fallbackIdx) {
        if (ps == null) return;
        if (isBlank(ps.getId())) {
            ps.setId("ps_" + System.currentTimeMillis() + "_" + fallbackIdx);
        } else {
            ps.setId(ps.getId().trim());
        }
        ps.setPhase(MappingJobDsl.normalizePostSqlPhase(ps.getPhase()));
        if (isBlank(ps.getOnError())) {
            ps.setOnError("FAIL_JOB");
        } else {
            ps.setOnError(ps.getOnError().trim().toUpperCase(Locale.ROOT));
        }
        if (ps.getTimeoutSec() <= 0) {
            ps.setTimeoutSec(300);
        }
    }

    private static List<Map<String, Object>> normalizePostSqlsForDiff(List<MappingJobDsl.PostSqlSpec> list) {
        if (list == null || list.isEmpty()) {
            return Collections.emptyList();
        }
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>(list.size());
        for (MappingJobDsl.PostSqlSpec ps : list) {
            if (ps == null) continue;
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("id", safeStr(ps.getId()));
            m.put("name", safeStr(ps.getName()));
            m.put("phase", MappingJobDsl.normalizePostSqlPhase(ps.getPhase()));
            m.put("enabled", Boolean.valueOf(ps.isEnabled()));
            m.put("sql", safeStr(ps.getSql()));
            m.put("onError", !isBlank(ps.getOnError()) ? ps.getOnError().trim().toUpperCase(Locale.ROOT) : "FAIL_JOB");
            m.put("runWhenZeroRows", Boolean.valueOf(ps.isRunWhenZeroRows()));
            m.put("timeoutSec", Integer.valueOf(ps.getTimeoutSec() > 0 ? ps.getTimeoutSec() : 300));
            out.add(m);
        }
        return out;
    }

    private List<MigMappingJob> resolveMatchedProjectJobs(Long projectId, List<String> idStrs, List<String> codes) {
        Set<Long> reqIds = new LinkedHashSet<Long>();
        for (String s : idStrs) {
            try {
                reqIds.add(Long.valueOf(s.trim()));
            } catch (NumberFormatException ignored) {
            }
        }
        Set<String> reqCodesLower = new LinkedHashSet<String>();
        for (String c : codes) {
            if (c != null && !c.trim().isEmpty()) {
                reqCodesLower.add(c.trim().toLowerCase(Locale.ROOT));
            }
        }
        List<MigMappingJob> summaries = mappingJobService.listSummaryByProject(projectId);
        List<MigMappingJob> matched = new ArrayList<MigMappingJob>();
        for (MigMappingJob j : summaries) {
            if (j == null) continue;
            boolean hit = reqIds.contains(j.getId())
                    || (j.getJobCode() != null && reqCodesLower.contains(j.getJobCode().trim().toLowerCase(Locale.ROOT)));
            if (hit) {
                matched.add(j);
            }
        }
        return matched;
    }

    @SuppressWarnings("unchecked")
    private List<MappingJobService.FieldReviewResolveItemReq> parseFieldReviewResolveItems(Map<String, Object> rrMap) {
        List<MappingJobService.FieldReviewResolveItemReq> out = new ArrayList<MappingJobService.FieldReviewResolveItemReq>();
        if (rrMap == null) return out;

        if (rrMap.get("items") instanceof Collection) {
            for (Object obj : (Collection<?>) rrMap.get("items")) {
                if (!(obj instanceof Map)) continue;
                Map<String, Object> im = (Map<String, Object>) obj;
                MappingJobService.FieldReviewResolveItemReq req = new MappingJobService.FieldReviewResolveItemReq();
                req.setTargetIdx(getNullableInt(im, "targetIdx"));
                String tbl = getString(im, "targetTable");
                if (!tbl.isEmpty()) req.setTargetTable(tbl);
                req.setRowIdx(getNullableInt(im, "rowIdx"));
                String col = getString(im, "targetCol");
                if (!col.isEmpty()) req.setTargetCol(col);
                String status = getString(im, "reviewStatus");
                if (!status.isEmpty()) req.setReviewStatus(status.toUpperCase(Locale.ROOT));
                if (im.containsKey("remark")) {
                    req.setRemark(im.get("remark") != null ? String.valueOf(im.get("remark")) : "");
                }
                if (im.containsKey("keepExistingRemark") && im.get("keepExistingRemark") != null) {
                    req.setKeepExistingRemark(Boolean.valueOf(getBool(im, "keepExistingRemark", false)));
                }
                out.add(req);
            }
            return out;
        }

        String targetTable = getString(rrMap, "targetTable");
        Integer targetIdx = getNullableInt(rrMap, "targetIdx");
        String reviewStatus = getString(rrMap, "reviewStatus");
        boolean hasRemarkKey = rrMap.containsKey("remark");
        String remarkVal = hasRemarkKey && rrMap.get("remark") != null ? String.valueOf(rrMap.get("remark")) : (hasRemarkKey ? "" : null);
        Boolean keepExisting = (rrMap.containsKey("keepExistingRemark") && rrMap.get("keepExistingRemark") != null)
                ? Boolean.valueOf(getBool(rrMap, "keepExistingRemark", false)) : null;

        List<String> targetCols = new ArrayList<String>(getStringList(rrMap, "targetCols"));
        String singleCol = getString(rrMap, "targetCol");
        if (!singleCol.isEmpty() && !targetCols.contains(singleCol)) {
            targetCols.add(singleCol);
        }
        for (String col : targetCols) {
            MappingJobService.FieldReviewResolveItemReq req = new MappingJobService.FieldReviewResolveItemReq();
            if (targetIdx != null) req.setTargetIdx(targetIdx);
            if (!targetTable.isEmpty()) req.setTargetTable(targetTable);
            req.setTargetCol(col);
            if (!reviewStatus.isEmpty()) req.setReviewStatus(reviewStatus.toUpperCase(Locale.ROOT));
            if (hasRemarkKey) req.setRemark(remarkVal);
            if (keepExisting != null) req.setKeepExistingRemark(keepExisting);
            out.add(req);
        }
        return out;
    }

    private Map<String, String> buildIdDomainProducerCodeMap(List<MigMappingJob> jobs) {
        Map<String, String> map = new HashMap<String, String>();
        if (jobs == null) return map;
        for (MigMappingJob j : jobs) {
            if (j == null || isBlank(j.getDslJson()) || isBlank(j.getJobCode())) continue;
            MappingJobDsl d = parseDslQuietly(j.getDslJson());
            if (d != null && d.getIdMappingOutput() != null && d.getIdMappingOutput().isEnabled()
                    && !isBlank(d.getIdMappingOutput().getDomain())) {
                map.put(d.getIdMappingOutput().getDomain().trim().toLowerCase(Locale.ROOT), j.getJobCode().trim());
            }
        }
        return map;
    }

    private Map<String, Object> buildStructuredLintIssue(String msg, MappingJobDsl dsl, Map<String, String> idDomainProducerCode) {
        boolean isTableSeqMsg = msg.contains("tableSeq");
        boolean isTableSeqUnconfigured = isTableSeqMsg && (msg.contains("尚未启用") || msg.contains("未配置"));
        boolean isTableSeqInvalidArg = isTableSeqMsg
                && (msg.contains("参数") || msg.contains("补零宽度") || msg.contains("超出合法范围") || msg.contains("不能为空") || msg.contains("非法"));
        boolean isTgtCycle = msg.contains("循环引用") || msg.contains("循环依赖");
        boolean isTgtSelfRef = msg.contains("自引用");
        boolean isTgtInvalidScope = msg.contains("$tgt")
                && (msg.contains("仅可在") || msg.contains("禁止引用 $tgt"));
        boolean isTgtMissingCol = msg.contains("$tgt")
                && (msg.contains("未映射") || msg.contains("不存在"));
        boolean isTgtDepErr = isTgtCycle || isTgtSelfRef || isTgtInvalidScope || isTgtMissingCol;
        boolean isErr = msg.contains("不存在") || msg.contains("未定义") || msg.contains("语法错误") || msg.contains("缺失")
                || isTableSeqUnconfigured || isTableSeqInvalidArg || isTgtDepErr;
        String code = isTableSeqUnconfigured ? "TABLE_SEQ_UNCONFIGURED"
                : isTableSeqInvalidArg ? "TABLE_SEQ_INVALID_ARG"
                : isTgtCycle ? "TARGET_DERIVE_CYCLE"
                : isTgtSelfRef ? "TARGET_DERIVE_SELF_REF"
                : isTgtInvalidScope ? "TARGET_REF_INVALID_SCOPE"
                : isTgtMissingCol ? "TARGET_DERIVE_MISSING_COL"
                : msg.contains("idLookup") ? "ID_LOOKUP_DEP"
                : msg.contains("dict") ? "DICT_MISSING"
                : msg.contains("$ctx") ? "CTX_UNDECLARED"
                : "SERVER_LINT";
        Map<String, Object> item = new LinkedHashMap<String, Object>();
        item.put("severity", isErr ? "ERROR" : "WARN");
        item.put("code", code);
        item.put("message", msg);
        if (msg.contains("idLookup") && idDomainProducerCode != null && !idDomainProducerCode.isEmpty()) {
            Matcher dm = LINT_ID_LOOKUP_DOMAIN_PATTERN.matcher(msg);
            if (dm.find()) {
                String producer = idDomainProducerCode.get(dm.group(1).trim().toLowerCase(Locale.ROOT));
                boolean alreadyDepends = false;
                if (producer != null && dsl != null && dsl.getDependsOn() != null) {
                    for (String dep : dsl.getDependsOn()) {
                        if (dep != null && dep.trim().equalsIgnoreCase(producer)) {
                            alreadyDepends = true;
                            break;
                        }
                    }
                }
                boolean isSelf = producer != null && dsl != null && dsl.getJobCode() != null
                        && dsl.getJobCode().trim().equalsIgnoreCase(producer);
                if (producer != null && !alreadyDepends && !isSelf) {
                    item.put("missingDependsOnJobCode", producer);
                    item.put("suggestion", "建议将上游任务「" + producer + "」加入前置依赖 dependsOn");
                }
            }
        }
        return item;
    }

    private static boolean dslReferencesAnySourceTable(MappingJobDsl dsl, Set<String> sourceTableLower) {
        if (dsl == null || dsl.getSource() == null || sourceTableLower == null || sourceTableLower.isEmpty()) {
            return false;
        }
        MappingJobDsl.SourceSpec src = dsl.getSource();
        if (src.getBaseTable() != null && !isBlank(src.getBaseTable().getTable())
                && sourceTableLower.contains(src.getBaseTable().getTable().trim().toLowerCase(Locale.ROOT))) {
            return true;
        }
        if (src.getJoins() != null) {
            for (MappingJobDsl.JoinSpec j : src.getJoins()) {
                if (j != null && !isBlank(j.getTable())
                        && sourceTableLower.contains(j.getTable().trim().toLowerCase(Locale.ROOT))) {
                    return true;
                }
            }
        }
        if (src.getUnionSources() != null) {
            for (MappingJobDsl.UnionSourceSpec u : src.getUnionSources()) {
                if (u != null && !isBlank(u.getTable())
                        && sourceTableLower.contains(u.getTable().trim().toLowerCase(Locale.ROOT))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static Long tryExtractLong(Map<String, Object> args, String key) {
        try {
            return getLong(args, key);
        } catch (Exception e) {
            return null;
        }
    }

    private static void requireNotNull(Object val, String msg) {
        if (val == null) {
            throw new McpToolRecoveryException("MCP_ARG_REQUIRED", msg, null);
        }
    }

    private static void requireNotBlank(String val, String msg) {
        if (isBlank(val)) {
            throw new McpToolRecoveryException("MCP_ARG_REQUIRED", msg, null);
        }
    }

    private static String getString(Map<String, Object> args, String key) {
        Object v = args.get(key);
        return v == null ? "" : String.valueOf(v).trim();
    }

    private static Long getLong(Map<String, Object> args, String key) {
        Object v = args.get(key);
        if (v == null) return null;
        if (v instanceof Number) return Long.valueOf(((Number) v).longValue());
        String s = String.valueOf(v).trim();
        if (s.isEmpty()) return null;
        try {
            return Long.valueOf(Long.parseLong(s));
        } catch (NumberFormatException e) {
            throw new McpToolRecoveryException("MCP_ARG_INVALID", key + " 必须是数字 ID: " + s, null);
        }
    }

    private static int getInt(Map<String, Object> args, String key, int def) {
        Integer v = getNullableInt(args, key);
        return v != null ? v.intValue() : def;
    }

    private static double getDouble(Map<String, Object> args, String key, double def) {
        Object v = args.get(key);
        if (v == null) return def;
        if (v instanceof Number) return ((Number) v).doubleValue();
        String s = String.valueOf(v).trim();
        if (s.isEmpty()) return def;
        try {
            return Double.parseDouble(s);
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static Integer getNullableInt(Map<String, Object> args, String key) {
        Object v = args.get(key);
        if (v == null) return null;
        if (v instanceof Number) return Integer.valueOf(((Number) v).intValue());
        String s = String.valueOf(v).trim();
        if (s.isEmpty()) return null;
        try {
            return Integer.valueOf(Integer.parseInt(s));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static boolean getBool(Map<String, Object> args, String key, boolean def) {
        Object v = args.get(key);
        if (v == null) return def;
        if (v instanceof Boolean) return ((Boolean) v).booleanValue();
        String s = String.valueOf(v).trim().toLowerCase(Locale.ROOT);
        if ("true".equals(s) || "1".equals(s)) return true;
        if ("false".equals(s) || "0".equals(s)) return false;
        return def;
    }

    private static List<String> getStringList(Map<String, Object> args, String key) {
        Object v = args.get(key);
        if (v == null) return Collections.emptyList();
        List<String> out = new ArrayList<String>();
        if (v instanceof Collection) {
            for (Object item : (Collection<?>) v) {
                if (item != null) {
                    String s = String.valueOf(item).trim();
                    if (!s.isEmpty()) out.add(s);
                }
            }
        } else if (v instanceof String) {
            for (String part : ((String) v).split(",")) {
                String s = part.trim();
                if (!s.isEmpty()) out.add(s);
            }
        }
        return out;
    }

    private void executeMcpPreviewQuery(Connection conn, String sql, int limit,
                                        SourceSqlBuilder.CompiledSourceSql compiled,
                                        DbDialect srcDialect,
                                        List<String> columns,
                                        List<Map<String, Object>> rows) throws java.sql.SQLException {
        try (Statement st = conn.createStatement()) {
            try { st.setQueryTimeout(15); } catch (Throwable ignored) {}
            try { st.setMaxRows(limit); } catch (Throwable ignored) {}
            try { st.setFetchSize(limit); } catch (Throwable ignored) {}
            try (ResultSet rs = st.executeQuery(sql)) {
                ResultSetMetaData rsmd = rs.getMetaData();
                int colCount = rsmd.getColumnCount();
                List<String> uniqueCols = SourceSqlBuilder.extractUniqueColumnLabels(rsmd, compiled.getColumnAliases());
                columns.addAll(uniqueCols);
                while (rows.size() < limit && rs.next()) {
                    Map<String, Object> row = new LinkedHashMap<String, Object>();
                    for (int i = 1; i <= colCount; i++) {
                        ColumnMeta cm = i <= compiled.getColumnMetas().size()
                                ? compiled.getColumnMetas().get(i - 1) : null;
                        Object val = srcDialect.typeMapper().readValue(rs, i, cm);
                        row.put(columns.get(i - 1), compactCellValue(val));
                    }
                    rows.add(row);
                }
            }
        }
    }

    private static int clamp(int val, int min, int max) {
        return Math.max(min, Math.min(max, val));
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    private static String safeStr(Object o) {
        return o == null ? "" : String.valueOf(o).trim();
    }

    private static String truncateStr(String s, int max) {
        if (s == null || s.length() <= max) return s;
        return s.substring(0, max) + "...(truncated, len=" + s.length() + ")";
    }

    public static class McpToolRecoveryException extends RuntimeException {
        private final String errorCode;
        private final Map<String, Object> recoveryHint;

        public McpToolRecoveryException(String errorCode, String message, Map<String, Object> recoveryHint) {
            super(message);
            this.errorCode = errorCode;
            this.recoveryHint = recoveryHint;
        }

        public String getErrorCode() {
            return errorCode;
        }

        public Map<String, Object> getRecoveryHint() {
            return recoveryHint;
        }
    }
}
