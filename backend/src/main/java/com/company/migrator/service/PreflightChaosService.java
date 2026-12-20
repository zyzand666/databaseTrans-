package com.company.migrator.service;

import com.company.migrator.common.BizException;
import com.company.migrator.common.ErrorCode;
import com.company.migrator.datasource.DynamicDataSourceManager;
import com.company.migrator.dto.dsl.MappingJobDsl;
import com.company.migrator.entity.MigDatasource;
import com.company.migrator.entity.MigMappingJob;
import com.company.migrator.entity.MigProject;
import com.company.migrator.spi.DbDialect;
import com.company.migrator.spi.DialectRegistry;
import com.company.migrator.spi.SqlQuoter;
import com.company.migrator.spi.model.CanonicalType;
import com.company.migrator.spi.model.ColumnMeta;
import com.company.migrator.spi.model.TableMeta;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.regex.Pattern;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

/**
 * 全库长尾雷区极值预体检引擎（Preflight Chaos Scanner）：
 * <ul>
 *   <li>单表合并单 SQL 全列聚合扫描（每批最多 35 列，O(1) JVM 内存，仅回传 1 行极值统计）</li>
 *   <li>支持 FAST_SAMPLE（方言 wrapLimit 采样）与 FULL_SCAN（库内全表聚合下推）</li>
 *   <li>精准识别 6 大生产雷区：字节语义超长、字符数超长、NUL 空字符、非空列含 NULL、首尾空格、数值精度溢出</li>
 *   <li>提供跨方言一键扩容 DDL（1.25x 安全余量向上规整）与幂等批量规则加固（自动留存可回滚快照）</li>
 * </ul>
 */
@Slf4j
@Service
public class PreflightChaosService {

    public static final String MODE_FAST_SAMPLE = "FAST_SAMPLE";
    public static final String MODE_FULL_SCAN = "FULL_SCAN";

    public static final String RISK_BYTE_LENGTH_OVERFLOW = "BYTE_LENGTH_OVERFLOW";
    public static final String RISK_CHAR_LENGTH_OVERFLOW = "CHAR_LENGTH_OVERFLOW";
    public static final String RISK_NUL_BYTE_DETECTED = "NUL_BYTE_DETECTED";
    public static final String RISK_NOT_NULL_VIOLATION = "NOT_NULL_VIOLATION";
    public static final String RISK_TRAILING_SPACE_RISK = "TRAILING_SPACE_RISK";
    public static final String RISK_NUMERIC_PRECISION_OVERFLOW = "NUMERIC_PRECISION_OVERFLOW";

    public static final String ACTION_ADD_STRIP_NUL = "ADD_STRIP_NUL";
    public static final String ACTION_ADD_TRIM = "ADD_TRIM";
    public static final String ACTION_SET_TRUNCATE = "SET_TRUNCATE";
    public static final String ACTION_ADD_NULL_DEFAULT = "ADD_NULL_DEFAULT";

    public static final String SEVERITY_HIGH = "HIGH";
    public static final String SEVERITY_MEDIUM = "MEDIUM";

    private static final int DEFAULT_SAMPLE_LIMIT = 5000;
    private static final int MIN_SAMPLE_LIMIT = 100;
    private static final int MAX_SAMPLE_LIMIT = 50000;
    private static final int MAX_COLS_PER_BATCH = 35;
    private static final int MAX_CONCURRENT_SCANS = 6;
    private static final int TABLE_QUERY_TIMEOUT_SEC = 20;
    private static final int ORACLE_VARCHAR2_MAX_LEN = 4000;
    private static final int DM8_VARCHAR2_MAX_LEN = 8188;

    private static final int[] WIDEN_TIERS = new int[] { 16, 32, 64, 128, 256, 512, 1024, 2000, 4000 };
    private static final BigDecimal TINYINT_MIN = BigDecimal.valueOf(-128L);
    private static final BigDecimal TINYINT_MAX = BigDecimal.valueOf(127L);
    private static final BigDecimal SMALLINT_MIN = BigDecimal.valueOf(-32768L);
    private static final BigDecimal SMALLINT_MAX = BigDecimal.valueOf(32767L);
    private static final BigDecimal INT_MIN = BigDecimal.valueOf(Integer.MIN_VALUE);
    private static final BigDecimal INT_MAX = BigDecimal.valueOf(Integer.MAX_VALUE);
    private static final BigDecimal BIGINT_MIN = BigDecimal.valueOf(Long.MIN_VALUE);
    private static final BigDecimal BIGINT_MAX = BigDecimal.valueOf(Long.MAX_VALUE);

    private static final Pattern FORBIDDEN_WHERE_PATTERN = Pattern.compile(
            "(?is)\\b(INSERT|UPDATE|DELETE|DROP|ALTER|TRUNCATE|GRANT|REVOKE|MERGE|EXEC|CALL|CREATE)\\b|;");
    private static final Pattern SAFE_ALIAS_PATTERN = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]{0,30}$");

    private final ProjectService projectService;
    private final DatasourceService datasourceService;
    private final MetadataService metadataService;
    private final MappingJobService mappingJobService;
    private final DynamicDataSourceManager dsManager;
    private final DialectRegistry dialectRegistry;
    private final AuditLogService auditLogService;
    private final ObjectMapper objectMapper;

    @Autowired(required = false)
    @Qualifier("controlPlaneIoExecutor")
    private ExecutorService sharedIoExecutor;

    public PreflightChaosService(ProjectService projectService,
                                 DatasourceService datasourceService,
                                 MetadataService metadataService,
                                 MappingJobService mappingJobService,
                                 DynamicDataSourceManager dsManager,
                                 DialectRegistry dialectRegistry,
                                 AuditLogService auditLogService,
                                 ObjectMapper objectMapper) {
        this.projectService = projectService;
        this.datasourceService = datasourceService;
        this.metadataService = metadataService;
        this.mappingJobService = mappingJobService;
        this.dsManager = dsManager;
        this.dialectRegistry = dialectRegistry;
        this.auditLogService = auditLogService;
        this.objectMapper = objectMapper;
    }

    /**
     * 执行项目级全库长尾雷区极值预体检。
     */
    public ChaosScanReport runChaosScan(Long projectId, ChaosScanReq req) {
        long startMs = System.currentTimeMillis();
        MigProject project = projectService.getById(projectId);
        MigDatasource srcDs = datasourceService.getEntityRaw(project.getSourceDsId());
        MigDatasource tgtDs = datasourceService.getEntityRaw(project.getTargetDsId());
        String srcDbType = normalizeDbType(srcDs.getDbType());
        String tgtDbType = normalizeDbType(tgtDs.getDbType());
        DbDialect srcDialect = dialectRegistry.get(srcDs.getDbType());
        SqlQuoter srcQuoter = srcDialect.sqlQuoter();

        String scanMode = resolveScanMode(req != null ? req.getMode() : null);
        int sampleLimit = resolveSampleLimit(req != null ? req.getSampleLimit() : null);

        Set<Long> jobIdFilter = null;
        if (req != null && req.getJobIds() != null && !req.getJobIds().isEmpty()) {
            jobIdFilter = new HashSet<Long>(req.getJobIds());
        }

        List<MigMappingJob> allJobs = mappingJobService.listByProject(projectId);
        List<ParsedJobEntry> activeJobs = new ArrayList<ParsedJobEntry>();
        List<ScanWarning> warnings = new ArrayList<ScanWarning>();

        for (MigMappingJob job : allJobs) {
            if (job == null || isBlank(job.getDslJson())) {
                continue;
            }
            if (jobIdFilter != null) {
                if (!jobIdFilter.contains(job.getId())) {
                    continue;
                }
            } else {
                if (job.getEnabled() != null && job.getEnabled().intValue() != 1) {
                    continue;
                }
            }
            try {
                MappingJobDsl dsl = objectMapper.readValue(job.getDslJson(), MappingJobDsl.class);
                if (dsl != null && dsl.getSource() != null && dsl.getTargets() != null && !dsl.getTargets().isEmpty()) {
                    activeJobs.add(new ParsedJobEntry(job, dsl));
                }
            } catch (Exception e) {
                warnings.add(new ScanWarning(job.getJobName(), "解析任务 DSL 失败，已跳过: " + e.getMessage()));
            }
        }

        ChaosScanReport report = new ChaosScanReport();
        report.setProjectId(projectId);
        report.setProjectName(project.getName());
        report.setSourceDbType(srcDbType);
        report.setTargetDbType(tgtDbType);
        report.setScanMode(scanMode);
        report.setSampleLimit(MODE_FAST_SAMPLE.equals(scanMode) ? sampleLimit : 0);
        report.setScannedJobs(activeJobs.size());

        if (activeJobs.isEmpty()) {
            report.setWarnings(warnings);
            report.setElapsedMs(System.currentTimeMillis() - startMs);
            return report;
        }

        // 1. Collect all source & target tables grouped by schema for parallel batch metadata inspection
        Map<String, Set<String>> srcTablesBySchema = new LinkedHashMap<String, Set<String>>();
        Map<String, Set<String>> tgtTablesBySchema = new LinkedHashMap<String, Set<String>>();

        for (ParsedJobEntry entry : activeJobs) {
            collectTablesForMetadata(entry.dsl, project, srcTablesBySchema, tgtTablesBySchema);
        }

        Map<String, TableMeta> srcMetaByKey = new HashMap<String, TableMeta>();
        Map<String, TableMeta> tgtMetaByKey = new HashMap<String, TableMeta>();
        prefetchAllTableMetas(srcDs.getId(), tgtDs.getId(), srcTablesBySchema, tgtTablesBySchema, srcMetaByKey, tgtMetaByKey);

        // 2. Build deduplicated table-level column scan plan + mapping binding list
        Map<String, TableScanPlan> scanPlansByKey = new LinkedHashMap<String, TableScanPlan>();
        List<ColumnBinding> bindings = new ArrayList<ColumnBinding>();

        for (ParsedJobEntry entry : activeJobs) {
            extractBindingsAndPlans(entry, project, srcMetaByKey, tgtMetaByKey, scanPlansByKey, bindings, warnings);
        }

        // 3. Execute merged SQL scans in parallel (bounded concurrency = 6)
        List<TableScanPlan> plans = new ArrayList<TableScanPlan>(scanPlansByKey.values());
        Map<String, TableScanOutcome> outcomesByKey = executePlansInParallel(
                srcDs, srcDbType, srcQuoter, scanMode, sampleLimit, plans);

        long totalRowsScanned = 0L;
        int totalSqlBatches = 0;
        int totalColumnsScanned = 0;
        for (TableScanPlan plan : plans) {
            totalColumnsScanned += plan.columns.size();
            TableScanOutcome out = outcomesByKey.get(plan.planKey);
            if (out != null) {
                totalRowsScanned += out.sampledRows;
                totalSqlBatches += out.executedBatches;
                if (out.warning != null) {
                    warnings.add(out.warning);
                }
            }
        }

        // 4. Evaluate 6 production risk rules against measured column extremes
        List<ChaosRiskItem> risks = new ArrayList<ChaosRiskItem>();
        int seq = 1;
        for (ColumnBinding b : bindings) {
            TableScanOutcome outcome = outcomesByKey.get(b.planKey);
            if (outcome == null || outcome.statsByColUpper == null) {
                continue;
            }
            ColumnExtremeStats stats = outcome.statsByColUpper.get(b.sourceColumn.toUpperCase(Locale.ROOT));
            if (stats == null) {
                continue;
            }
            seq = evaluateColumnRisks(b, stats, outcome.sampledRows, srcDbType, tgtDbType, risks, seq);
        }

        // Sort risks: HIGH first, then by riskType, targetTable, targetColumn
        Collections.sort(risks, new Comparator<ChaosRiskItem>() {
            @Override
            public int compare(ChaosRiskItem a, ChaosRiskItem b) {
                int sevCmp = Integer.compare(severityRank(a.getSeverity()), severityRank(b.getSeverity()));
                if (sevCmp != 0) return sevCmp;
                int typeCmp = safeStr(a.getRiskType()).compareTo(safeStr(b.getRiskType()));
                if (typeCmp != 0) return typeCmp;
                int tblCmp = safeStr(a.getTargetTable()).compareToIgnoreCase(safeStr(b.getTargetTable()));
                if (tblCmp != 0) return tblCmp;
                return safeStr(a.getTargetColumn()).compareToIgnoreCase(safeStr(b.getTargetColumn()));
            }
        });

        int highCount = 0;
        int mediumCount = 0;
        Map<String, Integer> riskTypeCounts = new LinkedHashMap<String, Integer>();
        for (ChaosRiskItem r : risks) {
            if (SEVERITY_HIGH.equals(r.getSeverity())) {
                highCount++;
            } else {
                mediumCount++;
            }
            Integer prev = riskTypeCounts.get(r.getRiskType());
            riskTypeCounts.put(r.getRiskType(), Integer.valueOf(prev != null ? prev.intValue() + 1 : 1));
        }

        report.setScannedTables(plans.size());
        report.setScannedColumns(totalColumnsScanned);
        report.setScannedRows(totalRowsScanned);
        report.setExecutedSqlBatches(totalSqlBatches);
        report.setTotalRisks(risks.size());
        report.setHighRiskCount(highCount);
        report.setMediumRiskCount(mediumCount);
        report.setRiskTypeCounts(riskTypeCounts);
        report.setRisks(risks);
        report.setWarnings(warnings);
        report.setElapsedMs(System.currentTimeMillis() - startMs);

        log.info("Preflight chaos scan completed for project#{}: mode={}, tables={}, cols={}, batches={}, high={}, medium={}, elapsedMs={}",
                projectId, scanMode, plans.size(), totalColumnsScanned, totalSqlBatches, highCount, mediumCount, report.getElapsedMs());
        return report;
    }

    /**
     * 按目标库方言生成可执行的精准扩容 ALTER TABLE DDL 脚本（自动 1.25x 安全余量并向上规整到标准档位）。
     */
    public WidenDdlReport generateWidenDdl(Long projectId, WidenDdlReq req) {
        if (req == null || req.getItems() == null || req.getItems().isEmpty()) {
            throw new BizException(ErrorCode.INVALID_PARAM, "扩容列列表不能为空");
        }
        MigProject project = projectService.getById(projectId);
        MigDatasource tgtDs = datasourceService.getEntityRaw(project.getTargetDsId());
        String tgtDbType = normalizeDbType(tgtDs.getDbType());
        DbDialect tgtDialect = dialectRegistry.get(tgtDs.getDbType());
        SqlQuoter quoter = tgtDialect.sqlQuoter();

        // Deduplicate by (schema, table, column), keeping max recommendedLength / precision
        Map<String, WidenDdlItemReq> merged = new LinkedHashMap<String, WidenDdlItemReq>();
        Map<String, Set<String>> tablesBySchema = new LinkedHashMap<String, Set<String>>();
        for (WidenDdlItemReq raw : req.getItems()) {
            if (raw == null || isBlank(raw.getTargetTable()) || isBlank(raw.getTargetColumn())) {
                continue;
            }
            String schema = !isBlank(raw.getTargetSchema()) ? raw.getTargetSchema().trim() : project.getTargetSchema();
            String key = (schema != null ? schema.toUpperCase(Locale.ROOT) : "")
                    + "::" + raw.getTargetTable().trim().toUpperCase(Locale.ROOT)
                    + "::" + raw.getTargetColumn().trim().toUpperCase(Locale.ROOT);
            WidenDdlItemReq existing = merged.get(key);
            if (existing == null) {
                WidenDdlItemReq copy = new WidenDdlItemReq();
                copy.setTargetSchema(schema);
                copy.setTargetTable(raw.getTargetTable().trim());
                copy.setTargetColumn(raw.getTargetColumn().trim());
                copy.setRecommendedLength(raw.getRecommendedLength());
                copy.setMeasuredLength(raw.getMeasuredLength());
                copy.setRecommendedPrecision(raw.getRecommendedPrecision());
                copy.setRecommendedScale(raw.getRecommendedScale());
                copy.setCanonicalType(raw.getCanonicalType());
                copy.setCharUsed(raw.getCharUsed());
                merged.put(key, copy);
            } else {
                int newLen = raw.getRecommendedLength() != null ? raw.getRecommendedLength().intValue() : 0;
                int oldLen = existing.getRecommendedLength() != null ? existing.getRecommendedLength().intValue() : 0;
                if (newLen > oldLen) {
                    existing.setRecommendedLength(Integer.valueOf(newLen));
                }
                int newMeas = raw.getMeasuredLength() != null ? raw.getMeasuredLength().intValue() : 0;
                int oldMeas = existing.getMeasuredLength() != null ? existing.getMeasuredLength().intValue() : 0;
                if (newMeas > oldMeas) {
                    existing.setMeasuredLength(Integer.valueOf(newMeas));
                }
                int newPrec = raw.getRecommendedPrecision() != null ? raw.getRecommendedPrecision().intValue() : 0;
                int oldPrec = existing.getRecommendedPrecision() != null ? existing.getRecommendedPrecision().intValue() : 0;
                if (newPrec > oldPrec) {
                    existing.setRecommendedPrecision(Integer.valueOf(newPrec));
                }
            }
            addTableToSchemaMap(tablesBySchema, schema, raw.getTargetTable().trim());
        }

        if (merged.isEmpty()) {
            throw new BizException(ErrorCode.INVALID_PARAM, "未找到有效的目标表与扩容列");
        }

        Map<String, TableMeta> tgtMetaByKey = new HashMap<String, TableMeta>();
        for (Map.Entry<String, Set<String>> e : tablesBySchema.entrySet()) {
            String sc = e.getKey().isEmpty() ? null : e.getKey();
            try {
                Map<String, TableMeta> batch = metadataService.inspectTablesBatch(tgtDs.getId(), sc, e.getValue(), false);
                for (Map.Entry<String, TableMeta> te : batch.entrySet()) {
                    if (te.getValue() != null) {
                        tgtMetaByKey.put(tableMetaKey(sc, te.getKey()), te.getValue());
                    }
                }
            } catch (Exception ignored) {
            }
        }

        List<WidenDdlStatement> statements = new ArrayList<WidenDdlStatement>(merged.size());
        StringBuilder combined = new StringBuilder();
        combined.append("-- ============================================================\n");
        combined.append("-- DB Migrator 全库雷区预体检 · 目标库一键扩容 DDL\n");
        combined.append("-- 项目: ").append(safeStr(project.getName()))
                .append(" | 目标方言: ").append(tgtDbType)
                .append(" | 扩容列数: ").append(merged.size()).append("\n");
        combined.append("-- 说明: 已按 1.25x 安全余量向上规整至标准长度档位 (16/32/64/128/256/512/1024/2000/4000)；Oracle >4000 / DM8 >8188 自动输出 CLOB 安全四步迁移脚本\n");
        combined.append("-- ============================================================\n\n");

        for (WidenDdlItemReq item : merged.values()) {
            TableMeta tm = tgtMetaByKey.get(tableMetaKey(item.getTargetSchema(), item.getTargetTable()));
            ColumnMeta colMeta = findColumnIgnoreCase(tm, item.getTargetColumn());
            WidenDdlStatement stmt = buildWidenAlterSql(tgtDbType, quoter, item.getTargetSchema(), item, colMeta);
            statements.add(stmt);
            combined.append("-- ").append(item.getTargetTable()).append(".").append(item.getTargetColumn());
            if (!isBlank(stmt.getCurrentType())) {
                combined.append(" (当前: ").append(stmt.getCurrentType()).append(" -> 建议: ").append(stmt.getTargetType()).append(")");
            }
            combined.append("\n");
            combined.append(stmt.getAlterSql()).append("\n\n");
        }

        WidenDdlReport report = new WidenDdlReport();
        report.setProjectId(projectId);
        report.setTargetDialect(tgtDbType);
        report.setStatementCount(statements.size());
        report.setStatements(statements);
        report.setCombinedSql(combined.toString());
        return report;
    }

    /**
     * 幂等批量加固映射任务 DSL 清洗规则（通过 MappingJobService.save 自动留存可回滚快照并记录审计日志）。
     */
    public ApplyFixesResult applyQuickFixes(Long projectId, ApplyFixesReq req) {
        if (req == null || req.getFixes() == null || req.getFixes().isEmpty()) {
            throw new BizException(ErrorCode.INVALID_PARAM, "加固操作列表不能为空");
        }
        // Validate project exists
        projectService.getById(projectId);

        Map<Long, List<QuickFixItem>> byJob = new LinkedHashMap<Long, List<QuickFixItem>>();
        for (QuickFixItem item : req.getFixes()) {
            if (item == null || item.getJobId() == null || isBlank(item.getTargetTable())
                    || isBlank(item.getTargetColumn()) || isBlank(item.getAction())) {
                continue;
            }
            List<QuickFixItem> list = byJob.get(item.getJobId());
            if (list == null) {
                list = new ArrayList<QuickFixItem>();
                byJob.put(item.getJobId(), list);
            }
            list.add(item);
        }

        if (byJob.isEmpty()) {
            throw new BizException(ErrorCode.INVALID_PARAM, "未包含有效的任务加固项");
        }

        ApplyFixesResult result = new ApplyFixesResult();
        result.setProjectId(projectId);

        for (Map.Entry<Long, List<QuickFixItem>> entry : byJob.entrySet()) {
            Long jobId = entry.getKey();
            List<QuickFixItem> items = entry.getValue();
            try {
                MigMappingJob job = mappingJobService.getById(jobId);
                if (!projectId.equals(job.getProjectId())) {
                    result.setSkippedFixes(result.getSkippedFixes() + items.size());
                    result.getErrors().add("任务 #" + jobId + " 不属于当前项目 #" + projectId);
                    continue;
                }
                MappingJobDsl dsl = objectMapper.readValue(job.getDslJson(), MappingJobDsl.class);
                if (dsl == null || dsl.getTargets() == null) {
                    result.setSkippedFixes(result.getSkippedFixes() + items.size());
                    continue;
                }

                int appliedForJob = 0;
                int skippedForJob = 0;
                Set<String> appliedSummary = new LinkedHashSet<String>();

                for (QuickFixItem fix : items) {
                    String action = fix.getAction().trim().toUpperCase(Locale.ROOT);
                    MappingJobDsl.FieldMappingSpec fm = findFieldMapping(dsl, fix.getTargetTable(), fix.getTargetColumn());
                    if (fm == null) {
                        skippedForJob++;
                        continue;
                    }
                    boolean changed = applySingleFixToField(dsl, fm, action);
                    if (changed) {
                        appliedForJob++;
                        appliedSummary.add(fix.getTargetColumn().trim() + ":" + action);
                    } else {
                        skippedForJob++;
                    }
                }

                result.setAppliedFixes(result.getAppliedFixes() + appliedForJob);
                result.setSkippedFixes(result.getSkippedFixes() + skippedForJob);

                if (appliedForJob > 0) {
                    job.setDslJson(objectMapper.writeValueAsString(dsl));
                    String note = "雷区预体检一键加固 (" + appliedForJob + " 项: " + joinLimited(appliedSummary, 5) + ")";
                    MigMappingJob saved = mappingJobService.save(job, note, false, true);
                    result.setUpdatedJobs(result.getUpdatedJobs() + 1);

                    JobFixOutcome jobOut = new JobFixOutcome();
                    jobOut.setJobId(saved.getId());
                    jobOut.setJobCode(saved.getJobCode());
                    jobOut.setJobName(saved.getJobName());
                    jobOut.setNewVersion(saved.getVersion());
                    jobOut.setAppliedCount(appliedForJob);
                    jobOut.setSkippedCount(skippedForJob);
                    result.getJobOutcomes().add(jobOut);
                }
            } catch (Exception ex) {
                result.setSkippedFixes(result.getSkippedFixes() + items.size());
                result.getErrors().add("任务 #" + jobId + " 加固失败: " + ex.getMessage());
            }
        }

        auditLogService.recordSuccess(
                "CHAOS_SCAN",
                "APPLY_FIXES",
                "project#" + projectId,
                projectId,
                String.format("雷区体检一键加固: 更新任务=%d, 生效规则=%d, 跳过=%d",
                        result.getUpdatedJobs(), result.getAppliedFixes(), result.getSkippedFixes()));
        return result;
    }

    /**
     * 按 1.25x 安全余量向上规整至标准字段长度档位（16/32/64/128/256/512/1024/2000/4000），避免碎片长度。
     */
    public static int roundUpSafeLength(int rawLength) {
        int base = Math.max(1, rawLength);
        int padded = (int) Math.ceil(base * 1.25d);
        for (int i = 0; i < WIDEN_TIERS.length; i++) {
            if (WIDEN_TIERS[i] >= padded) {
                return WIDEN_TIERS[i];
            }
        }
        return padded;
    }

    private static boolean isStandardTier(int len) {
        for (int i = 0; i < WIDEN_TIERS.length; i++) {
            if (WIDEN_TIERS[i] == len) {
                return true;
            }
        }
        return false;
    }

    /**
     * 生成单列跨方言 ALTER TABLE 扩容语句（公开静态方法，便于单元测试校验全方言 SQL 正确性）。
     */
    public static WidenDdlStatement buildWidenAlterSql(String tgtDbType,
                                                       SqlQuoter quoter,
                                                       String schema,
                                                       WidenDdlItemReq item,
                                                       ColumnMeta colMeta) {
        String db = normalizeDbType(tgtDbType);
        String qualifiedTable = quoter.qualifyTable(schema, item.getTargetTable());
        String quotedCol = quoter.quoteIdentifier(item.getTargetColumn());
        String canonical = !isBlank(item.getCanonicalType())
                ? item.getCanonicalType().trim().toUpperCase(Locale.ROOT)
                : (colMeta != null && colMeta.getCanonicalType() != null ? colMeta.getCanonicalType().name() : "STRING");

        boolean isNumeric = "DECIMAL".equals(canonical) || "NUMBER".equals(canonical)
                || "INT".equals(canonical) || "BIGINT".equals(canonical)
                || "SMALLINT".equals(canonical) || "TINYINT".equals(canonical);

        WidenDdlStatement stmt = new WidenDdlStatement();
        stmt.setTargetSchema(schema);
        stmt.setTargetTable(item.getTargetTable());
        stmt.setTargetColumn(item.getTargetColumn());

        if (isNumeric) {
            int curPrec = colMeta != null ? colMeta.getPrecision() : 0;
            int curScale = colMeta != null ? Math.max(0, colMeta.getScale()) : 0;
            String curType = colMeta != null && !isBlank(colMeta.getNativeType())
                    ? (curPrec > 0 ? colMeta.getNativeType() + "(" + curPrec + (curScale > 0 ? "," + curScale : "") + ")" : colMeta.getNativeType())
                    : canonical;
            stmt.setCurrentType(curType);

            int recPrec = item.getRecommendedPrecision() != null && item.getRecommendedPrecision().intValue() > 0
                    ? Math.min(38, item.getRecommendedPrecision().intValue())
                    : (item.getRecommendedLength() != null && item.getRecommendedLength().intValue() > 0
                    ? Math.min(38, item.getRecommendedLength().intValue()) : 38);
            int recScale = item.getRecommendedScale() != null && item.getRecommendedScale().intValue() >= 0
                    ? item.getRecommendedScale().intValue() : curScale;
            if (recPrec <= recScale) {
                recPrec = Math.min(38, recScale + 18);
            }

            String targetType;
            if ("INT".equals(canonical) || "SMALLINT".equals(canonical) || "TINYINT".equals(canonical)) {
                targetType = "ORACLE".equals(db) ? "NUMBER(19)" : "BIGINT";
            } else if ("ORACLE".equals(db) || "DM8".equals(db)) {
                targetType = recScale > 0 ? ("NUMBER(" + recPrec + "," + recScale + ")") : ("NUMBER(" + recPrec + ")");
            } else if ("OPENGAUSS".equals(db) || "POSTGRESQL".equals(db)) {
                targetType = recScale > 0 ? ("NUMERIC(" + recPrec + "," + recScale + ")") : ("NUMERIC(" + recPrec + ")");
            } else {
                targetType = recScale > 0 ? ("DECIMAL(" + recPrec + "," + recScale + ")") : ("DECIMAL(" + recPrec + ")");
            }
            stmt.setTargetType(targetType);
            stmt.setRecommendedLength(recPrec);
            stmt.setAlterSql(formatAlterColumnSql(db, qualifiedTable, quotedCol, targetType, colMeta));
            return stmt;
        }

        // String column widening with 1.25x canonical tier rounding
        int currentCap = colMeta != null ? Math.max(colMeta.getCharLength(), colMeta.getLength()) : 0;
        String charUsed = !isBlank(item.getCharUsed())
                ? item.getCharUsed().trim().toUpperCase(Locale.ROOT)
                : (colMeta != null ? colMeta.getCharUsed() : null);

        int finalLen;
        if (item.getMeasuredLength() != null && item.getMeasuredLength().intValue() > 0) {
            finalLen = roundUpSafeLength(Math.max(item.getMeasuredLength().intValue(), currentCap + 1));
        } else {
            int reqLen = item.getRecommendedLength() != null ? item.getRecommendedLength().intValue() : Math.max(currentCap + 1, 32);
            if (reqLen > 4000) {
                finalLen = reqLen;
            } else if (isStandardTier(reqLen)) {
                finalLen = reqLen;
            } else {
                finalLen = roundUpSafeLength(reqLen);
            }
        }

        String curType = colMeta != null && !isBlank(colMeta.getNativeType())
                ? colMeta.getNativeType() + (currentCap > 0 ? "(" + currentCap + ("B".equalsIgnoreCase(charUsed) ? " BYTE" : "") + ")" : "")
                : (currentCap > 0 ? "VARCHAR(" + currentCap + ")" : "");
        stmt.setCurrentType(curType);
        stmt.setRecommendedLength(finalLen);

        String targetType;
        boolean needSafeClobMigration = false;
        if ("ORACLE".equals(db)) {
            if (finalLen > ORACLE_VARCHAR2_MAX_LEN) {
                targetType = "CLOB";
                needSafeClobMigration = true;
            } else {
                String unit = "B".equalsIgnoreCase(charUsed) ? "BYTE" : "CHAR";
                targetType = "VARCHAR2(" + finalLen + " " + unit + ")";
            }
        } else if ("DM8".equals(db)) {
            if (finalLen > DM8_VARCHAR2_MAX_LEN) {
                targetType = "CLOB";
                needSafeClobMigration = true;
            } else if ("C".equalsIgnoreCase(charUsed)) {
                targetType = "VARCHAR2(" + finalLen + " CHAR)";
            } else {
                targetType = "VARCHAR2(" + finalLen + ")";
            }
        } else if ("OPENGAUSS".equals(db) || "POSTGRESQL".equals(db)) {
            targetType = finalLen > ORACLE_VARCHAR2_MAX_LEN ? "TEXT" : ("VARCHAR(" + finalLen + ")");
        } else if ("MYSQL".equals(db)) {
            targetType = finalLen > ORACLE_VARCHAR2_MAX_LEN ? "TEXT" : ("VARCHAR(" + finalLen + ")");
        } else {
            // H2 / GENERIC
            targetType = finalLen > ORACLE_VARCHAR2_MAX_LEN ? "CLOB" : ("VARCHAR(" + finalLen + ")");
        }

        stmt.setTargetType(targetType);
        if (needSafeClobMigration) {
            stmt.setAlterSql(buildSafeClobMigrationSql(db, quoter, qualifiedTable, quotedCol, item.getTargetColumn(), colMeta));
        } else {
            stmt.setAlterSql(formatAlterColumnSql(db, qualifiedTable, quotedCol, targetType, colMeta));
        }
        return stmt;
    }

    private static String buildSafeClobMigrationSql(String db,
                                                    SqlQuoter quoter,
                                                    String qualifiedTable,
                                                    String quotedCol,
                                                    String rawColName,
                                                    ColumnMeta colMeta) {
        String tempColName = buildTempClobColumnName(rawColName);
        String quotedTempCol = quoter.quoteIdentifier(tempColName);
        String errHint = "DM8".equals(db)
                ? "超过 DM8 VARCHAR2(8188) 上限，直接 MODIFY 转 CLOB 将触发 [-2685]"
                : "超过 Oracle VARCHAR2(4000) 上限，直接 MODIFY 转 CLOB 将触发 ORA-22858";
        StringBuilder sb = new StringBuilder();
        sb.append("-- [警告] ").append(db).append(" 不支持将 VARCHAR2 直接升级为 CLOB（").append(errHint).append("）\n");
        sb.append("-- 请在停机维护窗口分步执行以下 4 步安全迁移脚本（执行前请先核查原列关联的索引、唯一/非空约束及触发器）：\n");
        sb.append("-- Step 1: 新增临时 CLOB 列\n");
        sb.append("ALTER TABLE ").append(qualifiedTable).append(" ADD (").append(quotedTempCol).append(" CLOB);\n");
        sb.append("-- Step 2: 拷贝原列数据至临时 CLOB 列\n");
        sb.append("UPDATE ").append(qualifiedTable).append(" SET ").append(quotedTempCol).append(" = ").append(quotedCol).append(";\n");
        sb.append("COMMIT;\n");
        sb.append("-- Step 3: 删除原列\n");
        sb.append("ALTER TABLE ").append(qualifiedTable).append(" DROP COLUMN ").append(quotedCol).append(";\n");
        sb.append("-- Step 4: 重命名临时 CLOB 列为原列名\n");
        sb.append("ALTER TABLE ").append(qualifiedTable).append(" RENAME COLUMN ").append(quotedTempCol)
                .append(" TO ").append(quotedCol).append(";");
        if (colMeta != null && !colMeta.isNullable()) {
            sb.append("\n-- Step 5 (可选): 原列存在 NOT NULL 约束，确认无空值后请手工恢复约束:\n");
            sb.append("-- ALTER TABLE ").append(qualifiedTable).append(" MODIFY (").append(quotedCol).append(" NOT NULL);");
        }
        return sb.toString();
    }

    private static String buildTempClobColumnName(String rawCol) {
        String base = rawCol != null ? rawCol.trim() : "COL";
        if (base.isEmpty()) {
            base = "COL";
        }
        String suffix = "_TMP_CLOB";
        int maxBaseLen = 30 - suffix.length(); // Stay within Oracle 11g 30-byte identifier limit
        if (base.length() > maxBaseLen) {
            base = base.substring(0, maxBaseLen);
        }
        return base + suffix;
    }

    private static String formatAlterColumnSql(String db, String qualifiedTable, String quotedCol,
                                               String targetType, ColumnMeta colMeta) {
        if ("ORACLE".equals(db) || "DM8".equals(db)) {
            return "ALTER TABLE " + qualifiedTable + " MODIFY (" + quotedCol + " " + targetType + ");";
        }
        if ("OPENGAUSS".equals(db) || "POSTGRESQL".equals(db)) {
            return "ALTER TABLE " + qualifiedTable + " ALTER COLUMN " + quotedCol + " TYPE " + targetType + ";";
        }
        if ("MYSQL".equals(db)) {
            String nullClause = (colMeta != null && !colMeta.isNullable()) ? " NOT NULL" : " NULL";
            return "ALTER TABLE " + qualifiedTable + " MODIFY COLUMN " + quotedCol + " " + targetType + nullClause + ";";
        }
        // H2 / GENERIC ANSI SQL
        return "ALTER TABLE " + qualifiedTable + " ALTER COLUMN " + quotedCol + " SET DATA TYPE " + targetType + ";";
    }

    // ==================== Scan Planning & Metadata Prefetch ====================

    private void collectTablesForMetadata(MappingJobDsl dsl,
                                          MigProject project,
                                          Map<String, Set<String>> srcTablesBySchema,
                                          Map<String, Set<String>> tgtTablesBySchema) {
        MappingJobDsl.SourceSpec src = dsl.getSource();
        String mode = !isBlank(src.getMode()) ? src.getMode().trim().toUpperCase(Locale.ROOT) : "SINGLE";
        if ("SINGLE".equals(mode) || "JOIN".equals(mode)) {
            if (src.getBaseTable() != null && !isBlank(src.getBaseTable().getTable())) {
                String sc = resolveSchema(src.getBaseTable().getSchema(), project.getSourceSchema());
                addTableToSchemaMap(srcTablesBySchema, sc, src.getBaseTable().getTable().trim());
            }
            if ("JOIN".equals(mode) && src.getJoins() != null) {
                for (MappingJobDsl.JoinSpec j : src.getJoins()) {
                    if (j != null && !isBlank(j.getTable())) {
                        String sc = resolveSchema(j.getSchema(), project.getSourceSchema());
                        addTableToSchemaMap(srcTablesBySchema, sc, j.getTable().trim());
                    }
                }
            }
        } else if ("UNION".equals(mode) && src.getUnionSources() != null) {
            for (MappingJobDsl.UnionSourceSpec u : src.getUnionSources()) {
                if (u != null && !isBlank(u.getTable())) {
                    String sc = resolveSchema(u.getSchema(), project.getSourceSchema());
                    addTableToSchemaMap(srcTablesBySchema, sc, u.getTable().trim());
                }
            }
        }
        if (dsl.getTargets() != null) {
            for (MappingJobDsl.TargetTableSpec t : dsl.getTargets()) {
                if (t != null && !isBlank(t.getTable())) {
                    String sc = resolveSchema(t.getSchema(), project.getTargetSchema());
                    addTableToSchemaMap(tgtTablesBySchema, sc, t.getTable().trim());
                }
            }
        }
    }

    private void prefetchAllTableMetas(final Long srcDsId,
                                       final Long tgtDsId,
                                       final Map<String, Set<String>> srcTablesBySchema,
                                       final Map<String, Set<String>> tgtTablesBySchema,
                                       final Map<String, TableMeta> srcMetaOut,
                                       final Map<String, TableMeta> tgtMetaOut) {
        boolean ownExec = (sharedIoExecutor == null);
        ExecutorService exec = ownExec ? Executors.newFixedThreadPool(2) : sharedIoExecutor;
        try {
            Future<?> fSrc = exec.submit(new Runnable() {
                @Override
                public void run() {
                    for (Map.Entry<String, Set<String>> e : srcTablesBySchema.entrySet()) {
                        String sc = e.getKey().isEmpty() ? null : e.getKey();
                        try {
                            Map<String, TableMeta> batch = metadataService.inspectTablesBatch(srcDsId, sc, e.getValue(), false);
                            for (Map.Entry<String, TableMeta> te : batch.entrySet()) {
                                if (te.getValue() != null) {
                                    synchronized (srcMetaOut) {
                                        srcMetaOut.put(tableMetaKey(sc, te.getKey()), te.getValue());
                                    }
                                }
                            }
                        } catch (Exception ex) {
                            log.warn("批量加载源表元数据失败 (schema={}): {}", sc, ex.getMessage());
                        }
                    }
                }
            });
            Future<?> fTgt = exec.submit(new Runnable() {
                @Override
                public void run() {
                    for (Map.Entry<String, Set<String>> e : tgtTablesBySchema.entrySet()) {
                        String sc = e.getKey().isEmpty() ? null : e.getKey();
                        try {
                            Map<String, TableMeta> batch = metadataService.inspectTablesBatch(tgtDsId, sc, e.getValue(), false);
                            for (Map.Entry<String, TableMeta> te : batch.entrySet()) {
                                if (te.getValue() != null) {
                                    synchronized (tgtMetaOut) {
                                        tgtMetaOut.put(tableMetaKey(sc, te.getKey()), te.getValue());
                                    }
                                }
                            }
                        } catch (Exception ex) {
                            log.warn("批量加载目标表元数据失败 (schema={}): {}", sc, ex.getMessage());
                        }
                    }
                }
            });
            fSrc.get();
            fTgt.get();
        } catch (Exception e) {
            log.warn("并行预加载元数据异常: {}", e.getMessage());
        } finally {
            if (ownExec) {
                exec.shutdownNow();
            }
        }
    }

    private void extractBindingsAndPlans(ParsedJobEntry entry,
                                         MigProject project,
                                         Map<String, TableMeta> srcMetaByKey,
                                         Map<String, TableMeta> tgtMetaByKey,
                                         Map<String, TableScanPlan> scanPlansByKey,
                                         List<ColumnBinding> bindings,
                                         List<ScanWarning> warnings) {
        MappingJobDsl dsl = entry.dsl;
        MappingJobDsl.SourceSpec src = dsl.getSource();
        String srcMode = !isBlank(src.getMode()) ? src.getMode().trim().toUpperCase(Locale.ROOT) : "SINGLE";

        if ("CUSTOM_SQL".equals(srcMode)) {
            warnings.add(new ScanWarning(entry.job.getJobName(), "自定义 SQL 任务暂不拆解物理表扫描，已跳过"));
            return;
        }

        // Map source alias -> SourceTableRef
        Map<String, SourceTableRef> aliasMap = new LinkedHashMap<String, SourceTableRef>();
        SourceTableRef defaultRef = null;

        if ("SINGLE".equals(srcMode) || "JOIN".equals(srcMode)) {
            if (src.getBaseTable() != null && !isBlank(src.getBaseTable().getTable())) {
                String rawBaseAlias = !isBlank(src.getBaseTable().getAlias()) ? src.getBaseTable().getAlias().trim() : "t0";
                String alias = sanitizeTableAlias(rawBaseAlias, "t0");
                boolean aliasSanitizedChanged = !alias.equals(rawBaseAlias);
                String sc = resolveSchema(src.getBaseTable().getSchema(), project.getSourceSchema());
                String tbl = src.getBaseTable().getTable().trim();
                String whereForBase = null;
                if (!aliasSanitizedChanged && !isBlank(src.getWhereClause()) && isSafeWhereClause(src.getWhereClause())) {
                    if ("SINGLE".equals(srcMode) || !referencesOtherJoinAlias(src.getWhereClause(), alias, src.getJoins())) {
                        whereForBase = src.getWhereClause().trim();
                    }
                }
                SourceTableRef ref = new SourceTableRef(alias, sc, tbl, whereForBase,
                        srcMetaByKey.get(tableMetaKey(sc, tbl)));
                aliasMap.put(alias.toLowerCase(Locale.ROOT), ref);
                defaultRef = ref;
            }
            if ("JOIN".equals(srcMode) && src.getJoins() != null) {
                int jIdx = 1;
                for (MappingJobDsl.JoinSpec j : src.getJoins()) {
                    if (j == null || isBlank(j.getTable())) {
                        continue;
                    }
                    String alias = sanitizeTableAlias(j.getAlias(), "t" + jIdx++);
                    String sc = resolveSchema(j.getSchema(), project.getSourceSchema());
                    String tbl = j.getTable().trim();
                    SourceTableRef ref = new SourceTableRef(alias, sc, tbl, null,
                            srcMetaByKey.get(tableMetaKey(sc, tbl)));
                    aliasMap.put(alias.toLowerCase(Locale.ROOT), ref);
                }
            }
        } else if ("UNION".equals(srcMode) && src.getUnionSources() != null && !src.getUnionSources().isEmpty()) {
            // Bind union outputs to each underlying physical source table
            extractUnionBindings(entry, project, srcMetaByKey, tgtMetaByKey, scanPlansByKey, bindings);
            return;
        }

        if (aliasMap.isEmpty()) {
            return;
        }

        for (MappingJobDsl.TargetTableSpec ts : dsl.getTargets()) {
            if (ts == null || isBlank(ts.getTable()) || ts.getFieldMappings() == null) {
                continue;
            }
            String tgtSchema = resolveSchema(ts.getSchema(), project.getTargetSchema());
            String tgtTable = ts.getTable().trim();
            TableMeta tgtMeta = tgtMetaByKey.get(tableMetaKey(tgtSchema, tgtTable));
            if (tgtMeta == null || tgtMeta.getColumns() == null || tgtMeta.getColumns().isEmpty()) {
                continue;
            }
            boolean hasRouteCondition = !isBlank(ts.getRouteCondition())
                    && !"true".equalsIgnoreCase(ts.getRouteCondition().trim());

            for (MappingJobDsl.FieldMappingSpec fm : ts.getFieldMappings()) {
                if (fm == null || isBlank(fm.getTargetCol())) {
                    continue;
                }
                String fmMode = !isBlank(fm.getMode()) ? fm.getMode().trim().toUpperCase(Locale.ROOT) : "DIRECT";
                if ("CONST".equals(fmMode) || "EXPR".equals(fmMode) || isBlank(fm.getSourceCol())) {
                    continue;
                }
                ColumnMeta tgtCol = findColumnIgnoreCase(tgtMeta, fm.getTargetCol().trim());
                if (tgtCol == null) {
                    continue;
                }
                ResolvedSourceCol resolved = resolveSourceColumn(fm.getSourceCol().trim(), aliasMap, defaultRef);
                if (resolved == null || resolved.srcColMeta == null) {
                    continue;
                }
                String planKey = buildPlanKey(resolved.tableRef.schema, resolved.tableRef.table, resolved.tableRef.whereClause);
                TableScanPlan plan = scanPlansByKey.get(planKey);
                if (plan == null) {
                    plan = new TableScanPlan(planKey, resolved.tableRef.schema, resolved.tableRef.table,
                            resolved.tableRef.alias, resolved.tableRef.whereClause);
                    scanPlansByKey.put(planKey, plan);
                }
                plan.addColumn(resolved.srcColMeta);

                ColumnBinding binding = new ColumnBinding();
                binding.planKey = planKey;
                binding.jobId = entry.job.getId();
                binding.jobCode = entry.job.getJobCode();
                binding.jobName = entry.job.getJobName();
                binding.sourceSchema = resolved.tableRef.schema;
                binding.sourceTable = resolved.tableRef.table;
                binding.sourceColumn = resolved.srcColMeta.getName();
                binding.srcColMeta = resolved.srcColMeta;
                binding.targetSchema = tgtSchema;
                binding.targetTable = tgtTable;
                binding.targetColumn = tgtCol.getName();
                binding.tgtColMeta = tgtCol;
                binding.fieldMapping = fm;
                binding.hasRouteCondition = hasRouteCondition;
                bindings.add(binding);
            }
        }
    }

    private void extractUnionBindings(ParsedJobEntry entry,
                                      MigProject project,
                                      Map<String, TableMeta> srcMetaByKey,
                                      Map<String, TableMeta> tgtMetaByKey,
                                      Map<String, TableScanPlan> scanPlansByKey,
                                      List<ColumnBinding> bindings) {
        MappingJobDsl dsl = entry.dsl;
        MappingJobDsl.SourceSpec src = dsl.getSource();
        List<MappingJobDsl.UnionSourceSpec> unionSources = src.getUnionSources();
        List<MappingJobDsl.UnionColumnSpec> unionCols = src.getUnionColumns();

        // Build outputAlias -> list of (sourceIdx, physicalColName)
        Map<String, List<UnionColOrigin>> originByAliasLower = new HashMap<String, List<UnionColOrigin>>();
        if (unionCols != null && !unionCols.isEmpty()) {
            for (MappingJobDsl.UnionColumnSpec uc : unionCols) {
                if (uc == null || isBlank(uc.getOutputAlias()) || uc.getCells() == null) continue;
                List<UnionColOrigin> origins = new ArrayList<UnionColOrigin>();
                for (int i = 0; i < Math.min(unionSources.size(), uc.getCells().size()); i++) {
                    MappingJobDsl.UnionCellSpec cell = uc.getCells().get(i);
                    if (cell != null && ("COLUMN".equalsIgnoreCase(cell.getKind()) || isBlank(cell.getKind()))
                            && !isBlank(cell.getValue())) {
                        origins.add(new UnionColOrigin(i, cell.getValue().trim()));
                    }
                }
                originByAliasLower.put(uc.getOutputAlias().trim().toLowerCase(Locale.ROOT), origins);
            }
        }

        for (MappingJobDsl.TargetTableSpec ts : dsl.getTargets()) {
            if (ts == null || isBlank(ts.getTable()) || ts.getFieldMappings() == null) continue;
            String tgtSchema = resolveSchema(ts.getSchema(), project.getTargetSchema());
            String tgtTable = ts.getTable().trim();
            TableMeta tgtMeta = tgtMetaByKey.get(tableMetaKey(tgtSchema, tgtTable));
            if (tgtMeta == null || tgtMeta.getColumns() == null) continue;

            for (MappingJobDsl.FieldMappingSpec fm : ts.getFieldMappings()) {
                if (fm == null || isBlank(fm.getTargetCol()) || isBlank(fm.getSourceCol())) continue;
                String fmMode = !isBlank(fm.getMode()) ? fm.getMode().trim().toUpperCase(Locale.ROOT) : "DIRECT";
                if ("CONST".equals(fmMode) || "EXPR".equals(fmMode)) continue;
                ColumnMeta tgtCol = findColumnIgnoreCase(tgtMeta, fm.getTargetCol().trim());
                if (tgtCol == null) continue;

                String bareCol = stripAliasPrefix(fm.getSourceCol().trim());
                List<UnionColOrigin> origins = originByAliasLower.get(bareCol.toLowerCase(Locale.ROOT));
                if (origins == null) {
                    origins = new ArrayList<UnionColOrigin>();
                    for (int i = 0; i < unionSources.size(); i++) {
                        origins.add(new UnionColOrigin(i, bareCol));
                    }
                }
                for (UnionColOrigin origin : origins) {
                    MappingJobDsl.UnionSourceSpec us = unionSources.get(origin.sourceIndex);
                    if (us == null || isBlank(us.getTable())) continue;
                    String sc = resolveSchema(us.getSchema(), project.getSourceSchema());
                    String tbl = us.getTable().trim();
                    TableMeta srcMeta = srcMetaByKey.get(tableMetaKey(sc, tbl));
                    ColumnMeta srcCol = findColumnIgnoreCase(srcMeta, origin.columnName);
                    if (srcCol == null) continue;
                    String safeWhere = (!isBlank(us.getWhereClause()) && isSafeWhereClause(us.getWhereClause()))
                            ? us.getWhereClause().trim() : null;
                    String planKey = buildPlanKey(sc, tbl, safeWhere);
                    TableScanPlan plan = scanPlansByKey.get(planKey);
                    if (plan == null) {
                        plan = new TableScanPlan(planKey, sc, tbl, null, safeWhere);
                        scanPlansByKey.put(planKey, plan);
                    }
                    plan.addColumn(srcCol);

                    ColumnBinding binding = new ColumnBinding();
                    binding.planKey = planKey;
                    binding.jobId = entry.job.getId();
                    binding.jobCode = entry.job.getJobCode();
                    binding.jobName = entry.job.getJobName();
                    binding.sourceSchema = sc;
                    binding.sourceTable = tbl;
                    binding.sourceColumn = srcCol.getName();
                    binding.srcColMeta = srcCol;
                    binding.targetSchema = tgtSchema;
                    binding.targetTable = tgtTable;
                    binding.targetColumn = tgtCol.getName();
                    binding.tgtColMeta = tgtCol;
                    binding.fieldMapping = fm;
                    bindings.add(binding);
                }
            }
        }
    }

    // ==================== Parallel Merged-SQL Table Execution ====================

    private Map<String, TableScanOutcome> executePlansInParallel(final MigDatasource srcDs,
                                                                 final String srcDbType,
                                                                 final SqlQuoter srcQuoter,
                                                                 final String scanMode,
                                                                 final int sampleLimit,
                                                                 final List<TableScanPlan> plans) {
        Map<String, TableScanOutcome> results = new LinkedHashMap<String, TableScanOutcome>();
        if (plans.isEmpty()) {
            return results;
        }
        if (plans.size() == 1) {
            TableScanPlan p = plans.get(0);
            results.put(p.planKey, scanSingleTable(srcDs, srcDbType, srcQuoter, scanMode, sampleLimit, p));
            return results;
        }

        final Semaphore concurrencyGate = new Semaphore(MAX_CONCURRENT_SCANS);
        boolean ownExec = (sharedIoExecutor == null);
        ExecutorService exec = ownExec
                ? Executors.newFixedThreadPool(Math.min(MAX_CONCURRENT_SCANS, plans.size()))
                : sharedIoExecutor;
        List<Future<TableScanOutcome>> futures = new ArrayList<Future<TableScanOutcome>>(plans.size());
        try {
            for (final TableScanPlan plan : plans) {
                futures.add(exec.submit(new Callable<TableScanOutcome>() {
                    @Override
                    public TableScanOutcome call() {
                        boolean acquired = false;
                        try {
                            concurrencyGate.acquire();
                            acquired = true;
                            return scanSingleTable(srcDs, srcDbType, srcQuoter, scanMode, sampleLimit, plan);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            TableScanOutcome aborted = new TableScanOutcome(plan.planKey);
                            aborted.warning = new ScanWarning(plan.tableName, "表体检被中断");
                            return aborted;
                        } finally {
                            if (acquired) {
                                concurrencyGate.release();
                            }
                        }
                    }
                }));
            }
            for (int i = 0; i < futures.size(); i++) {
                TableScanPlan plan = plans.get(i);
                try {
                    TableScanOutcome out = futures.get(i).get();
                    results.put(plan.planKey, out);
                } catch (Exception ex) {
                    TableScanOutcome err = new TableScanOutcome(plan.planKey);
                    err.warning = new ScanWarning(plan.tableName, "表极值扫描异常，已降级跳过: " + ex.getMessage());
                    results.put(plan.planKey, err);
                }
            }
        } finally {
            if (ownExec) {
                exec.shutdownNow();
            }
        }
        return results;
    }

    private TableScanOutcome scanSingleTable(MigDatasource srcDs,
                                             String srcDbType,
                                             SqlQuoter srcQuoter,
                                             String scanMode,
                                             int sampleLimit,
                                             TableScanPlan plan) {
        TableScanOutcome outcome = new TableScanOutcome(plan.planKey);
        if (plan.columns.isEmpty()) {
            return outcome;
        }

        List<ColumnMeta> allCols = new ArrayList<ColumnMeta>(plan.columns.values());
        try (Connection conn = dsManager.getConnection(srcDs)) {
            boolean useWhere = !isBlank(plan.whereClause);
            for (int start = 0; start < allCols.size(); start += MAX_COLS_PER_BATCH) {
                List<ColumnMeta> batch = allCols.subList(start, Math.min(allCols.size(), start + MAX_COLS_PER_BATCH));
                BatchExecResult batchRes = executeBatchWithGracefulFallback(
                        conn, srcDbType, srcQuoter, scanMode, sampleLimit, plan, batch, useWhere);
                if (batchRes.whereDropped) {
                    useWhere = false;
                }
                if (batchRes.timedOut) {
                    outcome.warning = new ScanWarning(plan.tableName,
                            "源表 [" + plan.tableName + "] " + batchRes.errorMsg);
                    break;
                }
                if (batchRes.errorMsg != null) {
                    outcome.warning = new ScanWarning(plan.tableName,
                            "源表 [" + plan.tableName + "] 极值扫描局部降级: " + batchRes.errorMsg);
                } else {
                    outcome.executedBatches++;
                    if (batchRes.rowCount > outcome.sampledRows) {
                        outcome.sampledRows = batchRes.rowCount;
                    }
                    outcome.statsByColUpper.putAll(batchRes.statsByColUpper);
                }
            }
        } catch (Exception ex) {
            log.warn("Chaos scan failed on table {}.{}: {}", plan.schema, plan.tableName, ex.getMessage());
            outcome.warning = new ScanWarning(plan.tableName,
                    "源表 [" + plan.tableName + "] 连接或查询异常，已跳过: " + ex.getMessage());
        }
        return outcome;
    }

    private BatchExecResult executeBatchWithGracefulFallback(Connection conn,
                                                             String srcDbType,
                                                             SqlQuoter srcQuoter,
                                                             String scanMode,
                                                             int sampleLimit,
                                                             TableScanPlan plan,
                                                             List<ColumnMeta> batch,
                                                             boolean useWhere) {
        // Attempt 1: Full feature SQL (byte len + char len + NUL check + trailing space + numeric min/max)
        try {
            return runMergedBatchSql(conn, srcDbType, srcQuoter, scanMode, sampleLimit, plan, batch, useWhere, true, true);
        } catch (SQLException firstEx) {
            if (isQueryTimeoutException(firstEx)) {
                log.warn("Chaos batch SQL timed out on {} (mode={}), aborting retries to prevent scan storm: {}",
                        plan.tableName, scanMode, firstEx.getMessage());
                return buildTimeoutResult(firstEx);
            }
            log.debug("Full chaos batch SQL failed on {} ({}), retrying degraded modes", plan.tableName, firstEx.getMessage());
        }

        // Attempt 2: Retry without whereClause if whereClause was present (e.g. JOIN alias mismatch)
        if (useWhere) {
            try {
                BatchExecResult res = runMergedBatchSql(conn, srcDbType, srcQuoter, scanMode, sampleLimit, plan, batch, false, true, true);
                res.whereDropped = true;
                return res;
            } catch (SQLException secondEx) {
                if (isQueryTimeoutException(secondEx)) {
                    log.warn("No-where chaos batch SQL timed out on {} (mode={}), aborting retries: {}",
                            plan.tableName, scanMode, secondEx.getMessage());
                    return buildTimeoutResult(secondEx);
                }
                log.debug("No-where chaos batch SQL failed on {} ({})", plan.tableName, secondEx.getMessage());
            }
        }

        // Attempt 3: Retry without NUL-byte check (handles DBs with restricted CHR(0)/LOCATE/INSTR)
        try {
            BatchExecResult res = runMergedBatchSql(conn, srcDbType, srcQuoter, scanMode, sampleLimit, plan, batch, false, false, true);
            res.whereDropped = useWhere;
            return res;
        } catch (SQLException thirdEx) {
            if (isQueryTimeoutException(thirdEx)) {
                log.warn("No-NUL chaos batch SQL timed out on {} (mode={}), aborting retries: {}",
                        plan.tableName, scanMode, thirdEx.getMessage());
                return buildTimeoutResult(thirdEx);
            }
            log.debug("No-NUL chaos batch SQL failed on {} ({})", plan.tableName, thirdEx.getMessage());
        }

        // Attempt 4: Minimal safe SQL (character length + NULL count + numeric MIN/MAX only, no byte/NUL/TRIM functions)
        try {
            BatchExecResult res = runMergedBatchSql(conn, srcDbType, srcQuoter, scanMode, sampleLimit, plan, batch, false, false, false);
            res.whereDropped = useWhere;
            return res;
        } catch (SQLException fourthEx) {
            if (isQueryTimeoutException(fourthEx)) {
                log.warn("Minimal chaos batch SQL timed out on {} (mode={}): {}",
                        plan.tableName, scanMode, fourthEx.getMessage());
                return buildTimeoutResult(fourthEx);
            }
            BatchExecResult fail = new BatchExecResult();
            fail.errorMsg = fourthEx.getMessage();
            return fail;
        }
    }

    private static BatchExecResult buildTimeoutResult(SQLException ex) {
        BatchExecResult timeout = new BatchExecResult();
        timeout.timedOut = true;
        timeout.errorMsg = "表数据量较大查询超时，建议改用快速采样模式(FAST_SAMPLE)（单批超时阈值 "
                + TABLE_QUERY_TIMEOUT_SEC + "s）";
        return timeout;
    }

    private static boolean isQueryTimeoutException(Throwable ex) {
        Throwable cur = ex;
        int depth = 0;
        while (cur != null && depth < 16) {
            if (cur instanceof SQLTimeoutException) {
                return true;
            }
            if (cur instanceof SQLException) {
                SQLException sqlEx = (SQLException) cur;
                String sqlState = sqlEx.getSQLState();
                if ("57014".equals(sqlState) || "HYT00".equalsIgnoreCase(sqlState) || "HYT01".equalsIgnoreCase(sqlState)) {
                    return true;
                }
                if (sqlEx.getErrorCode() == 1013) { // Oracle ORA-01013: user requested cancel of current operation
                    return true;
                }
            }
            String msg = cur.getMessage();
            if (msg != null) {
                String lower = msg.toLowerCase(Locale.ROOT);
                if (lower.contains("timeout") || lower.contains("timed out")
                        || lower.contains("ora-01013") || lower.contains("57014")
                        || lower.contains("query canceled") || lower.contains("query cancelled")
                        || lower.contains("statement canceled") || lower.contains("statement cancelled")
                        || lower.contains("statement was canceled") || lower.contains("statement was cancelled")
                        || lower.contains("execution time exceeded") || lower.contains("cancel of current operation")) {
                    return true;
                }
            }
            Throwable next = cur.getCause();
            if (next == null && cur instanceof SQLException) {
                SQLException nextSql = ((SQLException) cur).getNextException();
                if (nextSql != cur) {
                    next = nextSql;
                }
            }
            cur = next;
            depth++;
        }
        return false;
    }

    private BatchExecResult runMergedBatchSql(Connection conn,
                                              String srcDbType,
                                              SqlQuoter srcQuoter,
                                              String scanMode,
                                              int sampleLimit,
                                              TableScanPlan plan,
                                              List<ColumnMeta> batch,
                                              boolean includeWhere,
                                              boolean includeNulCheck,
                                              boolean includeByteAndSpace) throws SQLException {
        String qualifiedTable = srcQuoter.qualifyTable(plan.schema, plan.tableName);
        boolean isSample = MODE_FAST_SAMPLE.equals(scanMode);

        // Build inner projection selecting only the batch columns (projection pushdown!)
        StringBuilder innerSelect = new StringBuilder();
        innerSelect.append("SELECT ");
        String safeAlias = isValidTableAlias(plan.tableAlias) ? plan.tableAlias.trim() : null;
        String tblAliasPrefix = (includeWhere && safeAlias != null) ? (safeAlias + ".") : "";
        for (int i = 0; i < batch.size(); i++) {
            ColumnMeta cm = batch.get(i);
            if (i > 0) {
                innerSelect.append(", ");
            }
            innerSelect.append(tblAliasPrefix).append(srcQuoter.quoteIdentifier(cm.getName()))
                    .append(" AS ").append(srcQuoter.quoteIdentifier("col_" + i));
        }
        innerSelect.append(" FROM ").append(qualifiedTable);
        if (includeWhere && safeAlias != null) {
            innerSelect.append(" ").append(safeAlias);
        }
        if (includeWhere && !isBlank(plan.whereClause)) {
            innerSelect.append(" WHERE ").append(plan.whereClause);
        }

        String fromSource;
        if (isSample) {
            String limitedInner = srcQuoter.wrapLimit(innerSelect.toString(), sampleLimit);
            fromSource = "(" + limitedInner + ") chaos_s";
        } else {
            fromSource = "(" + innerSelect.toString() + ") chaos_s";
        }

        // Build outer single-row aggregate projection
        StringBuilder aggSql = new StringBuilder();
        aggSql.append("SELECT COUNT(*) AS row_cnt");

        List<ColQueryPlan> colPlans = new ArrayList<ColQueryPlan>(batch.size());
        int colCursor = 2; // 1-based JDBC index; index 1 is row_cnt

        for (int i = 0; i < batch.size(); i++) {
            ColumnMeta cm = batch.get(i);
            String colRef = srcQuoter.quoteIdentifier("col_" + i);
            ColKind kind = classifySourceColumn(cm, srcDbType);
            ColQueryPlan qp = new ColQueryPlan(cm.getName(), kind);

            // Always measure NULL count for every column
            qp.nullCntIdx = colCursor++;
            aggSql.append(", SUM(CASE WHEN ").append(colRef).append(" IS NULL THEN 1 ELSE 0 END) AS c").append(i).append("_null");

            if (kind == ColKind.STRING || kind == ColKind.CLOB_TEXT) {
                boolean isClob = (kind == ColKind.CLOB_TEXT);

                // Empty string count
                qp.emptyCntIdx = colCursor++;
                if (isClob && ("ORACLE".equals(srcDbType) || "DM8".equals(srcDbType))) {
                    aggSql.append(", 0 AS c").append(i).append("_emp");
                } else {
                    aggSql.append(", SUM(CASE WHEN ").append(colRef).append(" = '' THEN 1 ELSE 0 END) AS c").append(i).append("_emp");
                }

                // Max char length
                String charExpr = charLengthExpr(srcDbType, colRef, isClob);
                qp.maxCharIdx = colCursor++;
                aggSql.append(", MAX(").append(charExpr).append(") AS c").append(i).append("_maxc");

                // Max UTF-8 byte length
                if (includeByteAndSpace && !(isClob && ("ORACLE".equals(srcDbType) || "DM8".equals(srcDbType)))) {
                    String byteExpr = byteLengthExpr(srcDbType, colRef);
                    qp.maxByteIdx = colCursor++;
                    aggSql.append(", MAX(").append(byteExpr).append(") AS c").append(i).append("_maxb");
                }

                // NUL (\u0000) byte presence
                if (includeNulCheck && !isClob) {
                    String nulPred = nulBytePredicate(srcDbType, colRef);
                    if (nulPred != null) {
                        qp.nulCntIdx = colCursor++;
                        aggSql.append(", SUM(CASE WHEN ").append(nulPred).append(" THEN 1 ELSE 0 END) AS c").append(i).append("_nul");
                    }
                }

                // Leading/trailing whitespace presence (PAD SPACE & Oracle empty-string safe)
                if (includeByteAndSpace && !isClob) {
                    String trimCharExpr = charLengthExpr(srcDbType, "TRIM(" + colRef + ")", false);
                    qp.spaceCntIdx = colCursor++;
                    aggSql.append(", SUM(CASE WHEN ").append(colRef).append(" IS NOT NULL AND (TRIM(")
                            .append(colRef).append(") IS NULL OR ").append(charExpr).append(" <> ")
                            .append(trimCharExpr).append(") THEN 1 ELSE 0 END) AS c").append(i).append("_spc");
                }
            } else if (kind == ColKind.NUMERIC) {
                qp.minNumIdx = colCursor++;
                aggSql.append(", MIN(").append(colRef).append(") AS c").append(i).append("_min");
                qp.maxNumIdx = colCursor++;
                aggSql.append(", MAX(").append(colRef).append(") AS c").append(i).append("_max");
            }
            colPlans.add(qp);
        }

        aggSql.append(" FROM ").append(fromSource);

        BatchExecResult res = new BatchExecResult();
        try (Statement st = conn.createStatement()) {
            try {
                st.setQueryTimeout(TABLE_QUERY_TIMEOUT_SEC);
            } catch (Throwable ignored) {
            }
            try (ResultSet rs = st.executeQuery(aggSql.toString())) {
                if (rs.next()) {
                    res.rowCount = readLongSafe(rs, 1);
                    for (ColQueryPlan qp : colPlans) {
                        ColumnExtremeStats stats = new ColumnExtremeStats();
                        stats.nullCount = qp.nullCntIdx > 0 ? readLongSafe(rs, qp.nullCntIdx) : 0L;
                        stats.emptyStringCount = qp.emptyCntIdx > 0 ? readLongSafe(rs, qp.emptyCntIdx) : 0L;
                        stats.maxCharLen = qp.maxCharIdx > 0 ? (int) readLongSafe(rs, qp.maxCharIdx) : 0;
                        stats.maxByteLen = qp.maxByteIdx > 0 ? (int) readLongSafe(rs, qp.maxByteIdx) : stats.maxCharLen;
                        stats.nulRowCount = qp.nulCntIdx > 0 ? readLongSafe(rs, qp.nulCntIdx) : 0L;
                        stats.trailingSpaceRowCount = qp.spaceCntIdx > 0 ? readLongSafe(rs, qp.spaceCntIdx) : 0L;
                        if (qp.minNumIdx > 0) {
                            stats.minNumeric = readBigDecimalSafe(rs, qp.minNumIdx);
                        }
                        if (qp.maxNumIdx > 0) {
                            stats.maxNumeric = readBigDecimalSafe(rs, qp.maxNumIdx);
                        }
                        res.statsByColUpper.put(qp.colName.toUpperCase(Locale.ROOT), stats);
                    }
                }
            }
        }
        return res;
    }

    // ==================== 6 Risk Evaluators ====================

    private int evaluateColumnRisks(ColumnBinding b,
                                    ColumnExtremeStats stats,
                                    long sampledRows,
                                    String srcDbType,
                                    String tgtDbType,
                                    List<ChaosRiskItem> out,
                                    int seq) {
        MappingJobDsl.FieldMappingSpec fm = b.fieldMapping;
        ColumnMeta tgt = b.tgtColMeta;
        CanonicalType tgtType = tgt.getCanonicalType();
        boolean isTruncateEnabled = "TRUNCATE".equalsIgnoreCase(fm.getOnExceedLen());
        ColKind srcKind = classifySourceColumn(b.srcColMeta, srcDbType);
        boolean isStringSource = srcKind == ColKind.STRING || srcKind == ColKind.CLOB_TEXT;
        boolean isStringTarget = tgtType == CanonicalType.STRING;
        boolean isByteSemanticTarget = isByteSemanticTarget(tgtDbType, tgt);

        // 1 & 2. String length overflow checks (BYTE_LENGTH_OVERFLOW & CHAR_LENGTH_OVERFLOW)
        if (isStringSource && isStringTarget) {
            int targetCharCap = resolveTargetCharCapacity(tgt);
            int targetByteCap = resolveTargetByteCapacity(tgt, tgtDbType);
            boolean finiteTarget = targetCharCap > 0 && targetCharCap < 65535;

            if (finiteTarget && !isTruncateEnabled) {
                boolean charOverflow = stats.maxCharLen > targetCharCap;
                // Only byte-semantic target columns (e.g. DM8/Oracle BYTE) suffer UTF-8 byte expansion overflow;
                // CHAR-semantic targets (openGauss/PostgreSQL/MySQL/H2/Oracle CHAR) measure capacity in characters.
                boolean byteOverflow = isByteSemanticTarget && stats.maxByteLen > targetByteCap;

                if (byteOverflow) {
                    int recLen = roundUpSafeLength(Math.max(stats.maxByteLen, targetByteCap + 1));
                    ChaosRiskItem item = createBaseRisk(seq++, RISK_BYTE_LENGTH_OVERFLOW, SEVERITY_HIGH, b, sampledRows);
                    item.setMeasuredValue(stats.maxByteLen + " B (" + stats.maxCharLen + " 字)");
                    item.setTargetLimit(formatTargetCap(tgt, tgtDbType));
                    item.setMeasuredLength(stats.maxByteLen);
                    item.setTargetCapacity(targetByteCap);
                    item.setRecommendedLength(recLen);
                    item.setCanWidenDdl(true);
                    item.setSuggestedAction(ACTION_SET_TRUNCATE);
                    item.setMessage(String.format(
                            "源列实测最大 UTF-8 字节数 %d B（%d 字符），超出目标列 %s 容量 %d（多字节中文膨胀风险），建议扩容至 %d 或开启自动截断",
                            stats.maxByteLen, stats.maxCharLen, formatTargetCap(tgt, tgtDbType), targetByteCap, recLen));
                    out.add(item);
                }

                if (charOverflow) {
                    int needed = isByteSemanticTarget ? Math.max(stats.maxByteLen, stats.maxCharLen) : stats.maxCharLen;
                    int recLen = roundUpSafeLength(Math.max(needed, targetCharCap + 1));
                    ChaosRiskItem item = createBaseRisk(seq++, RISK_CHAR_LENGTH_OVERFLOW, SEVERITY_HIGH, b, sampledRows);
                    item.setMeasuredValue(stats.maxCharLen + " 字符");
                    item.setTargetLimit(formatTargetCap(tgt, tgtDbType));
                    item.setMeasuredLength(stats.maxCharLen);
                    item.setTargetCapacity(targetCharCap);
                    item.setRecommendedLength(recLen);
                    item.setCanWidenDdl(true);
                    item.setSuggestedAction(ACTION_SET_TRUNCATE);
                    item.setMessage(String.format(
                            "源列实测最大字符数 %d 超出目标列容量 %d 且当前策略为报错(ERROR)，建议扩容至 %d 或设为自动截断(TRUNCATE)",
                            stats.maxCharLen, targetCharCap, recLen));
                    out.add(item);
                }
            }
        }

        // 3. NUL (\u0000) byte detection
        if (isStringSource && stats.nulRowCount > 0L && !hasTransform(fm, "STRIP_NUL")) {
            boolean strictNulRejectTarget = "OPENGAUSS".equals(tgtDbType) || "POSTGRESQL".equals(tgtDbType);
            ChaosRiskItem item = createBaseRisk(seq++, RISK_NUL_BYTE_DETECTED, SEVERITY_HIGH, b, sampledRows);
            item.setAffectedRows(stats.nulRowCount);
            item.setMeasuredValue(stats.nulRowCount + " 行含 \\u0000");
            item.setSuggestedAction(ACTION_ADD_STRIP_NUL);
            if (strictNulRejectTarget) {
                item.setTargetLimit(tgtDbType + " 严禁 NUL 字节");
                item.setMessage(String.format(
                        "检测到 %d 行包含不可见 \\u0000 (NUL) 控制字符，写入 %s 将直接报错，建议一键追加 STRIP_NUL 清洗算子",
                        stats.nulRowCount, tgtDbType));
            } else {
                item.setTargetLimit("目标库 (" + tgtDbType + ") 建议清洗 NUL 控制字符");
                item.setMessage(String.format(
                        "检测到 %d 行包含不可见 \\u0000 (NUL) 控制字符，当前目标库为 %s，建议一键追加 STRIP_NUL 清洗算子以避免下游兼容隐患",
                        stats.nulRowCount, tgtDbType));
            }
            out.add(item);
        }

        // 4. NOT NULL violation detection
        if (!tgt.isNullable() && !tgt.isAutoIncrement() && isBlank(tgt.getDefaultValue())
                && !hasAnyNullFallback(fm)) {
            boolean targetTreatsEmptyAsNull = "ORACLE".equals(tgtDbType) || "DM8".equals(tgtDbType);
            long violatingRows = stats.nullCount + (targetTreatsEmptyAsNull ? stats.emptyStringCount : 0L);
            if (violatingRows > 0L) {
                ChaosRiskItem item = createBaseRisk(seq++, RISK_NOT_NULL_VIOLATION, SEVERITY_HIGH, b, sampledRows);
                item.setAffectedRows(violatingRows);
                item.setMeasuredValue(stats.nullCount + " NULL"
                        + (targetTreatsEmptyAsNull && stats.emptyStringCount > 0 ? (" + " + stats.emptyStringCount + " 空串") : ""));
                item.setTargetLimit("NOT NULL (无默认值)");
                item.setSuggestedAction(ACTION_ADD_NULL_DEFAULT);
                item.setMessage(String.format(
                        "目标列 [%s] 为 NOT NULL 且无默认值/空值兜底，但源列实测存在 %d 行空值，迁移将触发非空约束报错，建议一键追加 NULL_TO_DEFAULT",
                        tgt.getName(), violatingRows));
                out.add(item);
            }
        }

        // 5. Leading / trailing whitespace risk
        if (isStringSource && stats.trailingSpaceRowCount > 0L && !hasTransform(fm, "TRIM")) {
            ChaosRiskItem item = createBaseRisk(seq++, RISK_TRAILING_SPACE_RISK, SEVERITY_MEDIUM, b, sampledRows);
            item.setAffectedRows(stats.trailingSpaceRowCount);
            item.setMeasuredValue(stats.trailingSpaceRowCount + " 行含首尾空格");
            item.setTargetLimit("未配置 TRIM 清洗");
            item.setSuggestedAction(ACTION_ADD_TRIM);
            item.setMessage(String.format(
                    "检测到 %d 行存在首尾空格且未配置 TRIM，可能引起字典码表匹配失败或触发字段超长，建议一键追加 TRIM 算子",
                    stats.trailingSpaceRowCount));
            out.add(item);
        }

        // 6. Numeric precision / range overflow
        if ((stats.minNumeric != null || stats.maxNumeric != null) && isNumericCanonical(tgtType)) {
            NumericOverflowCheck numCheck = checkNumericOverflow(stats.minNumeric, stats.maxNumeric, tgt);
            if (numCheck.overflow) {
                ChaosRiskItem item = createBaseRisk(seq++, RISK_NUMERIC_PRECISION_OVERFLOW, SEVERITY_HIGH, b, sampledRows);
                item.setMeasuredValue("[" + formatDecimal(stats.minNumeric) + ", " + formatDecimal(stats.maxNumeric) + "]");
                item.setTargetLimit(numCheck.targetLimitDesc);
                item.setRecommendedLength(numCheck.recommendedPrecision);
                item.setRecommendedPrecision(numCheck.recommendedPrecision);
                item.setRecommendedScale(numCheck.recommendedScale);
                item.setCanWidenDdl(true);
                item.setMessage(numCheck.message);
                out.add(item);
            }
        }

        return seq;
    }

    private ChaosRiskItem createBaseRisk(int seq, String riskType, String severity, ColumnBinding b, long sampledRows) {
        ChaosRiskItem item = new ChaosRiskItem();
        item.setRiskId("RISK_" + seq);
        item.setRiskType(riskType);
        item.setSeverity(severity);
        item.setJobId(b.jobId);
        item.setJobCode(b.jobCode);
        item.setJobName(b.jobName);
        item.setSourceSchema(b.sourceSchema);
        item.setSourceTable(b.sourceTable);
        item.setSourceColumn(b.sourceColumn);
        item.setTargetSchema(b.targetSchema);
        item.setTargetTable(b.targetTable);
        item.setTargetColumn(b.targetColumn);
        item.setCanonicalType(b.tgtColMeta.getCanonicalType() != null ? b.tgtColMeta.getCanonicalType().name() : "STRING");
        item.setCharUsed(b.tgtColMeta.getCharUsed());
        item.setSampledRows(sampledRows);
        return item;
    }

    // ==================== Quick-Fix Helpers ====================

    private static MappingJobDsl.FieldMappingSpec findFieldMapping(MappingJobDsl dsl, String targetTable, String targetColumn) {
        if (dsl == null || dsl.getTargets() == null) {
            return null;
        }
        String wantTbl = targetTable.trim();
        String wantCol = targetColumn.trim();
        for (MappingJobDsl.TargetTableSpec ts : dsl.getTargets()) {
            if (ts == null || isBlank(ts.getTable()) || !ts.getTable().trim().equalsIgnoreCase(wantTbl)) {
                continue;
            }
            if (ts.getFieldMappings() == null) {
                continue;
            }
            for (MappingJobDsl.FieldMappingSpec fm : ts.getFieldMappings()) {
                if (fm != null && !isBlank(fm.getTargetCol()) && fm.getTargetCol().trim().equalsIgnoreCase(wantCol)) {
                    return fm;
                }
            }
        }
        return null;
    }

    private static boolean applySingleFixToField(MappingJobDsl dsl, MappingJobDsl.FieldMappingSpec fm, String action) {
        if (ACTION_ADD_STRIP_NUL.equals(action)) {
            boolean changed = addTransformIdempotent(fm, "STRIP_NUL");
            if (dsl.getRuntimePolicy() == null) {
                dsl.setRuntimePolicy(new MappingJobDsl.RuntimePolicySpec());
            }
            if (!dsl.getRuntimePolicy().isStripNul()) {
                dsl.getRuntimePolicy().setStripNul(true);
                changed = true;
            }
            return changed;
        }
        if (ACTION_ADD_TRIM.equals(action)) {
            return addTransformIdempotent(fm, "TRIM");
        }
        if (ACTION_SET_TRUNCATE.equals(action)) {
            if (!"TRUNCATE".equalsIgnoreCase(fm.getOnExceedLen())) {
                fm.setOnExceedLen("TRUNCATE");
                return true;
            }
            return false;
        }
        if (ACTION_ADD_NULL_DEFAULT.equals(action)) {
            if (hasAnyNullFallback(fm)) {
                return false;
            }
            return addTransformIdempotent(fm, "NULL_TO_DEFAULT");
        }
        throw new BizException(ErrorCode.INVALID_PARAM, "不支持的加固动作: " + action);
    }

    private static boolean addTransformIdempotent(MappingJobDsl.FieldMappingSpec fm, String transformName) {
        if (fm.getTransforms() == null) {
            fm.setTransforms(new ArrayList<String>());
        }
        if (hasTransform(fm, transformName)) {
            return false;
        }
        fm.getTransforms().add(transformName);
        return true;
    }

    private static boolean hasTransform(MappingJobDsl.FieldMappingSpec fm, String transformName) {
        if (fm == null || fm.getTransforms() == null) {
            return false;
        }
        for (String tr : fm.getTransforms()) {
            if (tr != null && tr.trim().equalsIgnoreCase(transformName)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasAnyNullFallback(MappingJobDsl.FieldMappingSpec fm) {
        if (fm == null) {
            return false;
        }
        if (fm.getDefaultVal() != null && !fm.getDefaultVal().isEmpty()) {
            return true;
        }
        if (fm.getTransforms() != null) {
            for (String tr : fm.getTransforms()) {
                if (tr == null) continue;
                String up = tr.trim().toUpperCase(Locale.ROOT);
                if ("NULL_TO_DEFAULT".equals(up) || "NULL_TO_EMPTY".equals(up)
                        || "NULL_TO_SPACE".equals(up) || "NULL_TO_ZERO".equals(up)) {
                    return true;
                }
            }
        }
        return false;
    }

    // ==================== Dialect SQL Expression Helpers ====================

    private static String byteLengthExpr(String dbType, String colRef) {
        if ("DM8".equals(dbType) || "ORACLE".equals(dbType)) {
            return "LENGTHB(" + colRef + ")";
        }
        if ("H2".equals(dbType)) {
            // H2 OCTET_LENGTH(varchar) uses UTF-16 (2 bytes/char); STRINGTOUTF8 yields exact UTF-8 byte length
            return "OCTET_LENGTH(STRINGTOUTF8(" + colRef + "))";
        }
        // OPENGAUSS / POSTGRESQL / MYSQL / GENERIC
        return "OCTET_LENGTH(" + colRef + ")";
    }

    private static String charLengthExpr(String dbType, String colRef, boolean isClob) {
        if ("ORACLE".equals(dbType)) {
            return isClob ? ("DBMS_LOB.GETLENGTH(" + colRef + ")") : ("LENGTH(" + colRef + ")");
        }
        if ("DM8".equals(dbType)) {
            return "LENGTH(" + colRef + ")";
        }
        if ("H2".equals(dbType)) {
            return "CHARACTER_LENGTH(" + colRef + ")";
        }
        // OPENGAUSS / POSTGRESQL / MYSQL / GENERIC
        return "CHAR_LENGTH(" + colRef + ")";
    }

    private static String nulBytePredicate(String dbType, String colRef) {
        if ("ORACLE".equals(dbType) || "DM8".equals(dbType)) {
            return "INSTR(" + colRef + ", CHR(0)) > 0";
        }
        if ("OPENGAUSS".equals(dbType) || "POSTGRESQL".equals(dbType)) {
            // PostgreSQL/openGauss disallow NUL byte in text/varchar and reject CHR(0) at runtime
            return null;
        }
        if ("MYSQL".equals(dbType) || "H2".equals(dbType)) {
            return "LOCATE(CHAR(0), " + colRef + ") > 0";
        }
        return "INSTR(" + colRef + ", CHR(0)) > 0";
    }

    // ==================== Numeric & Type Analysis Helpers ====================

    private static NumericOverflowCheck checkNumericOverflow(BigDecimal minVal, BigDecimal maxVal, ColumnMeta tgt) {
        NumericOverflowCheck res = new NumericOverflowCheck();
        CanonicalType ct = tgt.getCanonicalType();
        BigDecimal maxAbs = maxAbs(minVal, maxVal);
        if (maxAbs == null) {
            return res;
        }

        if (ct == CanonicalType.TINYINT) {
            if ((minVal != null && minVal.compareTo(TINYINT_MIN) < 0)
                    || (maxVal != null && maxVal.compareTo(TINYINT_MAX) > 0)) {
                res.overflow = true;
                res.targetLimitDesc = "TINYINT [-128, 127]";
                res.recommendedPrecision = 10;
                res.message = "源列数值极值超出目标 TINYINT 范围 [-128, 127]，建议扩容为 INT/BIGINT";
            }
            return res;
        }
        if (ct == CanonicalType.SMALLINT) {
            if ((minVal != null && minVal.compareTo(SMALLINT_MIN) < 0)
                    || (maxVal != null && maxVal.compareTo(SMALLINT_MAX) > 0)) {
                res.overflow = true;
                res.targetLimitDesc = "SMALLINT [-32768, 32767]";
                res.recommendedPrecision = 10;
                res.message = "源列数值极值超出目标 SMALLINT 范围 [-32768, 32767]，建议扩容为 INT/BIGINT";
            }
            return res;
        }
        if (ct == CanonicalType.INT) {
            if ((minVal != null && minVal.compareTo(INT_MIN) < 0)
                    || (maxVal != null && maxVal.compareTo(INT_MAX) > 0)) {
                res.overflow = true;
                res.targetLimitDesc = "INT [-2147483648, 2147483647]";
                res.recommendedPrecision = 19;
                res.message = "源列数值极值超出目标 32 位 INT 范围，写入将直接溢出报错，建议扩容为 BIGINT";
            }
            return res;
        }
        if (ct == CanonicalType.BIGINT) {
            if ((minVal != null && minVal.compareTo(BIGINT_MIN) < 0)
                    || (maxVal != null && maxVal.compareTo(BIGINT_MAX) > 0)) {
                res.overflow = true;
                res.targetLimitDesc = "BIGINT (64-bit)";
                res.recommendedPrecision = 38;
                res.message = "源列数值极值超出 64 位 BIGINT 范围，建议改为 DECIMAL(38,0)";
            }
            return res;
        }
        if (ct == CanonicalType.DECIMAL && tgt.getPrecision() > 0) {
            int scale = Math.max(0, tgt.getScale());
            int maxIntDigits = tgt.getPrecision() - scale;
            if (maxIntDigits > 0) {
                int actualIntDigits = countIntegerDigits(maxAbs);
                if (actualIntDigits > maxIntDigits) {
                    res.overflow = true;
                    res.targetLimitDesc = "DECIMAL(" + tgt.getPrecision() + "," + scale + ") [整数位上限 " + maxIntDigits + " 位]";
                    res.recommendedScale = scale;
                    res.recommendedPrecision = Math.min(38, actualIntDigits + scale + 2);
                    res.message = String.format(
                            "源列数值极值整数部分达 %d 位，超出目标 %s 允许的 %d 位整数精度，建议扩容至 DECIMAL(%d,%d)",
                            actualIntDigits, res.targetLimitDesc, maxIntDigits, res.recommendedPrecision, scale);
                }
            }
        }
        return res;
    }

    private static int countIntegerDigits(BigDecimal absVal) {
        if (absVal == null) return 0;
        BigDecimal stripped = absVal.abs().stripTrailingZeros();
        if (stripped.compareTo(BigDecimal.ONE) < 0) {
            return 1;
        }
        int intDigits = stripped.precision() - stripped.scale();
        return Math.max(1, intDigits);
    }

    private static BigDecimal maxAbs(BigDecimal a, BigDecimal b) {
        BigDecimal aa = a != null ? a.abs() : null;
        BigDecimal bb = b != null ? b.abs() : null;
        if (aa == null) return bb;
        if (bb == null) return aa;
        return aa.compareTo(bb) >= 0 ? aa : bb;
    }

    private static String formatDecimal(BigDecimal bd) {
        if (bd == null) return "NULL";
        return bd.stripTrailingZeros().toPlainString();
    }

    private static boolean isNumericCanonical(CanonicalType ct) {
        return ct == CanonicalType.TINYINT || ct == CanonicalType.SMALLINT
                || ct == CanonicalType.INT || ct == CanonicalType.BIGINT
                || ct == CanonicalType.DECIMAL;
    }

    private static ColKind classifySourceColumn(ColumnMeta cm, String srcDbType) {
        if (cm == null) {
            return ColKind.OTHER;
        }
        CanonicalType ct = cm.getCanonicalType();
        String nativeUp = cm.getNativeType() != null ? cm.getNativeType().trim().toUpperCase(Locale.ROOT) : "";
        if (ct == CanonicalType.BLOB || ct == CanonicalType.BYTES
                || nativeUp.contains("BLOB") || nativeUp.contains("BINARY") || nativeUp.contains("BYTEA") || nativeUp.contains("RAW")) {
            return ColKind.BINARY_LOB;
        }
        // Oracle LONG columns reject DBMS_LOB.GETLENGTH / LENGTH / LENGTHB / INSTR with ORA-00997;
        // classify as OTHER so merged batch SQL skips string/LOB functions and avoids degrading the whole batch.
        if ("LONG".equals(nativeUp) || ("ORACLE".equals(srcDbType) && nativeUp.startsWith("LONG"))) {
            return ColKind.OTHER;
        }
        if (ct == CanonicalType.TEXT || nativeUp.contains("CLOB")
                || (nativeUp.contains("LONG") && !nativeUp.contains("BIGINT"))) {
            return ColKind.CLOB_TEXT;
        }
        if (ct == CanonicalType.STRING || nativeUp.contains("CHAR") || nativeUp.contains("TEXT") || nativeUp.contains("STR")) {
            return ColKind.STRING;
        }
        if (ct == CanonicalType.TINYINT || ct == CanonicalType.SMALLINT || ct == CanonicalType.INT
                || ct == CanonicalType.BIGINT || ct == CanonicalType.DECIMAL
                || ct == CanonicalType.FLOAT || ct == CanonicalType.DOUBLE) {
            return ColKind.NUMERIC;
        }
        return ColKind.OTHER;
    }

    private static boolean isByteSemanticTarget(String tgtDbType, ColumnMeta tgt) {
        if ("DM8".equals(tgtDbType)) {
            return !"C".equalsIgnoreCase(tgt.getCharUsed());
        }
        if ("ORACLE".equals(tgtDbType)) {
            return !"C".equalsIgnoreCase(tgt.getCharUsed());
        }
        return "B".equalsIgnoreCase(tgt.getCharUsed());
    }

    private static int resolveTargetCharCapacity(ColumnMeta tgt) {
        if (tgt.getCharLength() > 0) {
            return tgt.getCharLength();
        }
        return tgt.getLength();
    }

    private static int resolveTargetByteCapacity(ColumnMeta tgt, String tgtDbType) {
        if (tgt.getLength() > 0) {
            return tgt.getLength();
        }
        return tgt.getCharLength();
    }

    private static String formatTargetCap(ColumnMeta tgt, String tgtDbType) {
        String nt = !isBlank(tgt.getNativeType()) ? tgt.getNativeType() : "VARCHAR";
        int cap = resolveTargetCharCapacity(tgt);
        String suffix = isByteSemanticTarget(tgtDbType, tgt) ? " BYTE" : "";
        return cap > 0 ? (nt + "(" + cap + suffix + ")") : nt;
    }

    // ==================== General Utilities ====================

    private static ResolvedSourceCol resolveSourceColumn(String rawSourceCol,
                                                         Map<String, SourceTableRef> aliasMap,
                                                         SourceTableRef defaultRef) {
        int dot = rawSourceCol.indexOf('.');
        if (dot > 0 && dot < rawSourceCol.length() - 1) {
            String alias = rawSourceCol.substring(0, dot).trim().toLowerCase(Locale.ROOT);
            String colName = rawSourceCol.substring(dot + 1).trim();
            SourceTableRef ref = aliasMap.get(alias);
            if (ref != null) {
                ColumnMeta cm = findColumnIgnoreCase(ref.tableMeta, colName);
                if (cm != null) {
                    return new ResolvedSourceCol(ref, cm);
                }
            }
        }
        String bare = stripAliasPrefix(rawSourceCol);
        if (defaultRef != null) {
            ColumnMeta cm = findColumnIgnoreCase(defaultRef.tableMeta, bare);
            if (cm != null) {
                return new ResolvedSourceCol(defaultRef, cm);
            }
        }
        for (SourceTableRef ref : aliasMap.values()) {
            ColumnMeta cm = findColumnIgnoreCase(ref.tableMeta, bare);
            if (cm != null) {
                return new ResolvedSourceCol(ref, cm);
            }
        }
        return null;
    }

    private static boolean referencesOtherJoinAlias(String whereClause, String baseAlias, List<MappingJobDsl.JoinSpec> joins) {
        if (joins == null || joins.isEmpty() || isBlank(whereClause)) {
            return false;
        }
        String lower = whereClause.toLowerCase(Locale.ROOT);
        int idx = 1;
        for (MappingJobDsl.JoinSpec j : joins) {
            String a = sanitizeTableAlias(j != null ? j.getAlias() : null, "t" + idx++).toLowerCase(Locale.ROOT);
            if (!a.equalsIgnoreCase(baseAlias) && lower.contains(a + ".")) {
                return true;
            }
        }
        return false;
    }

    private static boolean isValidTableAlias(String alias) {
        return !isBlank(alias) && SAFE_ALIAS_PATTERN.matcher(alias.trim()).matches();
    }

    private static String sanitizeTableAlias(String rawAlias, String fallback) {
        if (isValidTableAlias(rawAlias)) {
            return rawAlias.trim();
        }
        return fallback;
    }

    private static boolean isSafeWhereClause(String whereClause) {
        return !isBlank(whereClause) && !FORBIDDEN_WHERE_PATTERN.matcher(whereClause).find();
    }

    private static long readLongSafe(ResultSet rs, int index) {
        try {
            Object obj = rs.getObject(index);
            if (obj == null) return 0L;
            if (obj instanceof Number) return ((Number) obj).longValue();
            return Long.parseLong(String.valueOf(obj).trim());
        } catch (Exception ignored) {
            return 0L;
        }
    }

    private static BigDecimal readBigDecimalSafe(ResultSet rs, int index) {
        try {
            BigDecimal bd = rs.getBigDecimal(index);
            if (bd != null) return bd;
            Object obj = rs.getObject(index);
            if (obj == null) return null;
            return new BigDecimal(String.valueOf(obj).trim());
        } catch (Exception ignored) {
            return null;
        }
    }

    private static ColumnMeta findColumnIgnoreCase(TableMeta tm, String colName) {
        if (tm == null || tm.getColumns() == null || isBlank(colName)) {
            return null;
        }
        for (ColumnMeta c : tm.getColumns()) {
            if (c != null && c.getName() != null && c.getName().equalsIgnoreCase(colName)) {
                return c;
            }
        }
        return null;
    }

    private static String normalizeDbType(String raw) {
        if (isBlank(raw)) return "GENERIC";
        String up = raw.trim().toUpperCase(Locale.ROOT);
        if ("DM".equals(up) || "DAMENG".equals(up) || "DM8".equals(up)) return "DM8";
        if ("GAUSSDB".equals(up) || "OPENGAUSS".equals(up)) return "OPENGAUSS";
        if ("PG".equals(up) || "POSTGRES".equals(up) || "POSTGRESQL".equals(up)) return "POSTGRESQL";
        if ("MARIADB".equals(up) || "MYSQL".equals(up)) return "MYSQL";
        if ("ORACLE".equals(up)) return "ORACLE";
        if ("H2".equals(up)) return "H2";
        return up;
    }

    private static String resolveScanMode(String rawMode) {
        if (!isBlank(rawMode) && MODE_FULL_SCAN.equalsIgnoreCase(rawMode.trim())) {
            return MODE_FULL_SCAN;
        }
        return MODE_FAST_SAMPLE;
    }

    private static int resolveSampleLimit(Integer rawLimit) {
        if (rawLimit == null || rawLimit.intValue() <= 0) {
            return DEFAULT_SAMPLE_LIMIT;
        }
        return Math.max(MIN_SAMPLE_LIMIT, Math.min(MAX_SAMPLE_LIMIT, rawLimit.intValue()));
    }

    private static String resolveSchema(String explicit, String fallback) {
        if (!isBlank(explicit)) return explicit.trim();
        if (!isBlank(fallback)) return fallback.trim();
        return null;
    }

    private static void addTableToSchemaMap(Map<String, Set<String>> map, String schema, String table) {
        String key = schema != null ? schema.trim() : "";
        Set<String> set = map.get(key);
        if (set == null) {
            set = new LinkedHashSet<String>();
            map.put(key, set);
        }
        set.add(table);
    }

    private static String tableMetaKey(String schema, String table) {
        return (schema != null ? schema.trim().toUpperCase(Locale.ROOT) : "")
                + "::" + (table != null ? table.trim().toUpperCase(Locale.ROOT) : "");
    }

    private static String buildPlanKey(String schema, String table, String whereClause) {
        return tableMetaKey(schema, table) + "::" + (whereClause != null ? whereClause.trim() : "");
    }

    private static String stripAliasPrefix(String col) {
        int dot = col.lastIndexOf('.');
        return dot >= 0 && dot < col.length() - 1 ? col.substring(dot + 1).trim() : col.trim();
    }

    private static int severityRank(String sev) {
        return SEVERITY_HIGH.equals(sev) ? 0 : 1;
    }

    private static String joinLimited(Set<String> items, int max) {
        StringBuilder sb = new StringBuilder();
        int idx = 0;
        for (String it : items) {
            if (idx > 0) sb.append(", ");
            if (idx >= max) {
                sb.append("...等").append(items.size()).append("项");
                break;
            }
            sb.append(it);
            idx++;
        }
        return sb.toString();
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    private static String safeStr(String s) {
        return s != null ? s : "";
    }

    // ==================== Internal Structures ====================

    private enum ColKind {
        STRING,
        CLOB_TEXT,
        NUMERIC,
        BINARY_LOB,
        OTHER
    }

    private static final class ParsedJobEntry {
        final MigMappingJob job;
        final MappingJobDsl dsl;

        ParsedJobEntry(MigMappingJob job, MappingJobDsl dsl) {
            this.job = job;
            this.dsl = dsl;
        }
    }

    private static final class SourceTableRef {
        final String alias;
        final String schema;
        final String table;
        final String whereClause;
        final TableMeta tableMeta;

        SourceTableRef(String alias, String schema, String table, String whereClause, TableMeta tableMeta) {
            this.alias = alias;
            this.schema = schema;
            this.table = table;
            this.whereClause = whereClause;
            this.tableMeta = tableMeta;
        }
    }

    private static final class ResolvedSourceCol {
        final SourceTableRef tableRef;
        final ColumnMeta srcColMeta;

        ResolvedSourceCol(SourceTableRef tableRef, ColumnMeta srcColMeta) {
            this.tableRef = tableRef;
            this.srcColMeta = srcColMeta;
        }
    }

    private static final class UnionColOrigin {
        final int sourceIndex;
        final String columnName;

        UnionColOrigin(int sourceIndex, String columnName) {
            this.sourceIndex = sourceIndex;
            this.columnName = columnName;
        }
    }

    private static final class TableScanPlan {
        final String planKey;
        final String schema;
        final String tableName;
        final String tableAlias;
        final String whereClause;
        final Map<String, ColumnMeta> columns = new LinkedHashMap<String, ColumnMeta>();

        TableScanPlan(String planKey, String schema, String tableName, String tableAlias, String whereClause) {
            this.planKey = planKey;
            this.schema = schema;
            this.tableName = tableName;
            this.tableAlias = tableAlias;
            this.whereClause = whereClause;
        }

        void addColumn(ColumnMeta cm) {
            if (cm != null && !isBlank(cm.getName())) {
                String k = cm.getName().toUpperCase(Locale.ROOT);
                if (!columns.containsKey(k)) {
                    columns.put(k, cm);
                }
            }
        }
    }

    private static final class ColumnBinding {
        String planKey;
        Long jobId;
        String jobCode;
        String jobName;
        String sourceSchema;
        String sourceTable;
        String sourceColumn;
        ColumnMeta srcColMeta;
        String targetSchema;
        String targetTable;
        String targetColumn;
        ColumnMeta tgtColMeta;
        MappingJobDsl.FieldMappingSpec fieldMapping;
        boolean hasRouteCondition;
    }

    private static final class ColQueryPlan {
        final String colName;
        final ColKind kind;
        int nullCntIdx = -1;
        int emptyCntIdx = -1;
        int maxCharIdx = -1;
        int maxByteIdx = -1;
        int nulCntIdx = -1;
        int spaceCntIdx = -1;
        int minNumIdx = -1;
        int maxNumIdx = -1;

        ColQueryPlan(String colName, ColKind kind) {
            this.colName = colName;
            this.kind = kind;
        }
    }

    private static final class ColumnExtremeStats {
        long nullCount;
        long emptyStringCount;
        int maxCharLen;
        int maxByteLen;
        long nulRowCount;
        long trailingSpaceRowCount;
        BigDecimal minNumeric;
        BigDecimal maxNumeric;
    }

    private static final class BatchExecResult {
        long rowCount;
        boolean whereDropped;
        boolean timedOut;
        String errorMsg;
        final Map<String, ColumnExtremeStats> statsByColUpper = new HashMap<String, ColumnExtremeStats>();
    }

    private static final class TableScanOutcome {
        final String planKey;
        long sampledRows;
        int executedBatches;
        ScanWarning warning;
        final Map<String, ColumnExtremeStats> statsByColUpper = new HashMap<String, ColumnExtremeStats>();

        TableScanOutcome(String planKey) {
            this.planKey = planKey;
        }
    }

    private static final class NumericOverflowCheck {
        boolean overflow;
        String targetLimitDesc;
        int recommendedPrecision;
        int recommendedScale;
        String message;
    }

    // ==================== Public API DTOs ====================

    @Data
    public static class ChaosScanReq {
        /** FAST_SAMPLE (default) | FULL_SCAN */
        private String mode = MODE_FAST_SAMPLE;
        /** Sample row limit per table under FAST_SAMPLE (default 5000, max 50000) */
        private Integer sampleLimit = Integer.valueOf(DEFAULT_SAMPLE_LIMIT);
        /** Optional subset of job IDs to scan; null/empty scans all enabled jobs */
        private List<Long> jobIds;
    }

    @Data
    public static class ChaosScanReport {
        private Long projectId;
        private String projectName;
        private String sourceDbType;
        private String targetDbType;
        private String scanMode;
        private int sampleLimit;
        private int scannedJobs;
        private int scannedTables;
        private int scannedColumns;
        private long scannedRows;
        private int executedSqlBatches;
        private int totalRisks;
        private int highRiskCount;
        private int mediumRiskCount;
        private long elapsedMs;
        private Map<String, Integer> riskTypeCounts = new LinkedHashMap<String, Integer>();
        private List<ChaosRiskItem> risks = new ArrayList<ChaosRiskItem>();
        private List<ScanWarning> warnings = new ArrayList<ScanWarning>();
    }

    @Data
    public static class ChaosRiskItem {
        private String riskId;
        private String riskType;
        private String severity; // HIGH | MEDIUM
        private Long jobId;
        private String jobCode;
        private String jobName;
        private String sourceSchema;
        private String sourceTable;
        private String sourceColumn;
        private String targetSchema;
        private String targetTable;
        private String targetColumn;
        private String canonicalType;
        private String charUsed;
        private long sampledRows;
        private long affectedRows;
        private String measuredValue;
        private String targetLimit;
        private Integer measuredLength;
        private Integer targetCapacity;
        private Integer recommendedLength;
        private Integer recommendedPrecision;
        private Integer recommendedScale;
        private boolean canWidenDdl;
        private String suggestedAction; // ADD_STRIP_NUL | ADD_TRIM | SET_TRUNCATE | ADD_NULL_DEFAULT
        private String message;
    }

    @Data
    public static class ScanWarning {
        private String target;
        private String message;

        public ScanWarning() {
        }

        public ScanWarning(String target, String message) {
            this.target = target;
            this.message = message;
        }
    }

    @Data
    public static class WidenDdlReq {
        private List<WidenDdlItemReq> items = new ArrayList<WidenDdlItemReq>();
    }

    @Data
    public static class WidenDdlItemReq {
        private String targetTable;
        private String targetColumn;
        private String targetSchema;
        private Integer recommendedLength;
        private Integer measuredLength;
        private Integer recommendedPrecision;
        private Integer recommendedScale;
        private String canonicalType;
        private String charUsed;
    }

    @Data
    public static class WidenDdlStatement {
        private String targetSchema;
        private String targetTable;
        private String targetColumn;
        private String currentType;
        private String targetType;
        private int recommendedLength;
        private String alterSql;
    }

    @Data
    public static class WidenDdlReport {
        private Long projectId;
        private String targetDialect;
        private int statementCount;
        private List<WidenDdlStatement> statements = new ArrayList<WidenDdlStatement>();
        private String combinedSql;
    }

    @Data
    public static class ApplyFixesReq {
        private List<QuickFixItem> fixes = new ArrayList<QuickFixItem>();
    }

    @Data
    public static class QuickFixItem {
        private Long jobId;
        private String targetTable;
        private String targetColumn;
        /** ADD_STRIP_NUL | ADD_TRIM | SET_TRUNCATE | ADD_NULL_DEFAULT */
        private String action;
    }

    @Data
    public static class JobFixOutcome {
        private Long jobId;
        private String jobCode;
        private String jobName;
        private Integer newVersion;
        private int appliedCount;
        private int skippedCount;
    }

    @Data
    public static class ApplyFixesResult {
        private Long projectId;
        private int updatedJobs;
        private int appliedFixes;
        private int skippedFixes;
        private List<JobFixOutcome> jobOutcomes = new ArrayList<JobFixOutcome>();
        private List<String> errors = new ArrayList<String>();
    }
}
