package com.company.migrator.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.company.migrator.common.BizException;
import com.company.migrator.common.ErrorCode;
import com.company.migrator.dto.dsl.MappingJobDsl;
import com.company.migrator.entity.MigExecJobRun;
import com.company.migrator.entity.MigMappingJob;
import com.company.migrator.entity.MigProject;
import com.company.migrator.mapper.MigExecBatchMapper;
import com.company.migrator.mapper.MigExecJobRunMapper;
import com.company.migrator.mapper.MigMappingJobMapper;
import com.company.migrator.mapper.MigProjectMapper;
import com.company.migrator.spi.model.ColumnMeta;
import com.company.migrator.spi.model.TableMeta;
import com.company.migrator.spi.model.TableSummary;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import lombok.Data;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Migration coverage audit service:
 * 1. Table-level coverage inventory across SINGLE / JOIN / UNION / CUSTOM_SQL jobs + ignored tables persistence;
 * 2. On-demand column-level lineage & coverage analysis (DIRECT / TRANSFORM / DICT / EXPR / CTX / EXPLODE / CONDITION)
 *    plus target required-column gap check;
 * 3. UTF-8 BOM CSV export for project sign-off.
 */
@Service
public class CoverageAuditService {
    private static final Logger log = LoggerFactory.getLogger(CoverageAuditService.class);
    private static final String IGNORED_TABLES_KEY = "ignoredTables";
    private static final int SQL_IN_CHUNK_SIZE = 500;

    private static final Pattern CTX_VAR_PATTERN = Pattern.compile("\\$ctx\\.([A-Za-z_][A-Za-z0-9_]*)");
    /** Precompiled bare identifier matcher that excludes property access, $ctx vars, and function calls like date(...). */
    private static final Pattern BARE_IDENT_PATTERN = Pattern.compile("(?<![.$a-z0-9_])([a-z_][a-z0-9_]*)(?!\\s*\\()\\b");
    /** Strips single- and double-quoted string literals before expression/SQL identifier scanning. */
    private static final Pattern QUOTED_LITERAL_PATTERN = Pattern.compile("'([^'\\\\]|\\\\.|'')*'|\"([^\"\\\\]|\\\\.|\"\")*\"");
    private static final Pattern SQL_BLOCK_COMMENT = Pattern.compile("/\\*.*?\\*/", Pattern.DOTALL);
    private static final Pattern SQL_LINE_COMMENT = Pattern.compile("--[^\\r\\n]*");
    /** Matches FROM / JOIN table-reference clauses up to the next major SQL keyword or closing paren. */
    private static final Pattern SQL_TABLE_CLAUSE_PATTERN = Pattern.compile(
            "(?is)\\b(?:FROM|JOIN)\\s+((?:(?!\\b(?:WHERE|ON|GROUP|ORDER|HAVING|UNION|INTERSECT|EXCEPT|LIMIT|FETCH|OFFSET|LEFT|RIGHT|INNER|OUTER|FULL|CROSS|JOIN|SET|INTO|VALUES)\\b)[^;)])+)");
    private static final Pattern SQL_TABLE_IDENT_PATTERN = Pattern.compile(
            "^\\s*(?:[`\"\\[]?[A-Za-z_][A-Za-z0-9_$]*[`\"\\]]?\\s*\\.\\s*)?[`\"\\[]?([A-Za-z_][A-Za-z0-9_$]*)[`\"\\]]?");

    private final ProjectService projectService;
    private final MigProjectMapper projectMapper;
    private final MetadataService metadataService;
    private final MappingJobService mappingJobService;
    private final MigMappingJobMapper jobMapper;
    @SuppressWarnings("unused")
    private final MigExecBatchMapper batchMapper;
    private final MigExecJobRunMapper jobRunMapper;
    private final ObjectMapper objectMapper;
    private final ConcurrentHashMap<Long, Object> ignoreLocks = new ConcurrentHashMap<Long, Object>();
    private final ConcurrentHashMap<Long, CachedProjectJobs> parsedJobCache = new ConcurrentHashMap<Long, CachedProjectJobs>();
    private final ConcurrentHashMap<String, Pattern> aliasPatternCache = new ConcurrentHashMap<String, Pattern>();

    public CoverageAuditService(ProjectService projectService,
                                MigProjectMapper projectMapper,
                                MetadataService metadataService,
                                MappingJobService mappingJobService,
                                MigMappingJobMapper jobMapper,
                                MigExecBatchMapper batchMapper,
                                MigExecJobRunMapper jobRunMapper,
                                ObjectMapper objectMapper) {
        this.projectService = projectService;
        this.projectMapper = projectMapper;
        this.metadataService = metadataService;
        this.mappingJobService = mappingJobService;
        this.jobMapper = jobMapper;
        this.batchMapper = batchMapper;
        this.jobRunMapper = jobRunMapper;
        this.objectMapper = objectMapper;
    }

    public TableCoverageReport getTableCoverage(Long projectId) {
        return getTableCoverage(projectId, false, false);
    }

    public TableCoverageReport getTableCoverage(Long projectId, boolean forceRefresh) {
        return getTableCoverage(projectId, forceRefresh, false);
    }

    public TableCoverageReport getTableCoverage(Long projectId, boolean forceRefresh, boolean summaryOnly) {
        MigProject project = projectService.getById(projectId);
        List<TableSummary> srcTables = metadataService.listTables(project.getSourceDsId(), project.getSourceSchema(), forceRefresh);
        List<ParsedJobEntry> parsedJobs = loadParsedJobs(projectId);
        Map<String, IgnoredTableEntry> ignoredMap = loadIgnoredTables(project);

        List<Long> jobIds = new ArrayList<Long>(parsedJobs.size());
        for (ParsedJobEntry pe : parsedJobs) {
            if (pe.job.getId() != null) {
                jobIds.add(pe.job.getId());
            }
        }
        Map<Long, MigExecJobRun> latestRunByJob = loadLatestJobRuns(jobIds);

        Set<String> allSourceNamesLower = new HashSet<String>();
        for (TableSummary s : srcTables) {
            if (s.getTableName() != null) {
                allSourceNamesLower.add(s.getTableName().trim().toLowerCase());
            }
        }

        // Map lower(sourceTable) -> list of job references, plus preserve raw table name for missing-source detection
        Map<String, List<TableJobRef>> refsByTable = new HashMap<String, List<TableJobRef>>();
        Map<String, String> rawTableNameByLower = new LinkedHashMap<String, String>();
        for (ParsedJobEntry pe : parsedJobs) {
            MigMappingJob job = pe.job;
            MappingJobDsl dsl = pe.dsl;
            if (dsl == null || dsl.getSource() == null) continue;

            List<String> targetNames = pe.targetTables;
            MigExecJobRun lastRun = latestRunByJob.get(job.getId());
            Map<String, String> srcTableRoles = extractSourceTableRoles(dsl, allSourceNamesLower, project.getSourceSchema());
            collectRawSourceTableNames(dsl, project.getSourceSchema(), rawTableNameByLower);

            for (Map.Entry<String, String> entry : srcTableRoles.entrySet()) {
                String tblLower = entry.getKey();
                TableJobRef ref = new TableJobRef();
                ref.setJobId(String.valueOf(job.getId()));
                ref.setJobCode(job.getJobCode());
                ref.setJobName(job.getJobName());
                ref.setMappingType(job.getMappingType());
                ref.setEnabled(job.getEnabled() != null && job.getEnabled() == 1);
                ref.setSourceRole(entry.getValue());
                ref.setTargetTables(targetNames);
                if (lastRun != null) {
                    ref.setLastRunStatus(lastRun.getStatus());
                    ref.setLastWriteRows(lastRun.getWriteRows());
                    ref.setLastRunTime(lastRun.getEndTime() != null ? lastRun.getEndTime().toString()
                            : (lastRun.getStartTime() != null ? lastRun.getStartTime().toString() : null));
                }
                refsByTable.computeIfAbsent(tblLower, k -> new ArrayList<TableJobRef>()).add(ref);
            }
        }

        int totalSourceTables = 0;
        int mappedCount = 0;
        int disabledOnlyCount = 0;
        int unmappedCount = 0;
        int unmappedNonEmptyCount = 0;
        int ignoredCount = 0;
        int executedSuccessCount = 0;

        List<SourceTableCoverageItem> items = summaryOnly
                ? Collections.<SourceTableCoverageItem>emptyList()
                : new ArrayList<SourceTableCoverageItem>(srcTables.size());
        for (TableSummary s : srcTables) {
            if (s.getTableName() == null) continue;
            totalSourceTables++;
            String tblName = s.getTableName().trim();
            String tblLower = tblName.toLowerCase();

            List<TableJobRef> refs = refsByTable.getOrDefault(tblLower, Collections.<TableJobRef>emptyList());

            boolean hasEnabledJob = false;
            boolean hasAnyJob = !refs.isEmpty();
            boolean hasExecutedOk = false;
            for (TableJobRef r : refs) {
                if (r.isEnabled()) {
                    hasEnabledJob = true;
                    if ("SUCCESS".equalsIgnoreCase(r.getLastRunStatus())) {
                        hasExecutedOk = true;
                    }
                }
            }

            IgnoredTableEntry ig = ignoredMap.get(tblLower);
            String status;
            String ignoreReason = null;
            if (hasEnabledJob) {
                status = "MAPPED";
                mappedCount++;
                if (hasExecutedOk) {
                    executedSuccessCount++;
                }
            } else if (hasAnyJob) {
                status = "DISABLED_ONLY";
                disabledOnlyCount++;
            } else if (ig != null) {
                status = "IGNORED";
                ignoreReason = ig.getReason();
                ignoredCount++;
            } else {
                status = "UNMAPPED";
                unmappedCount++;
                if (s.getEstimatedRows() != null && s.getEstimatedRows() > 0) {
                    unmappedNonEmptyCount++;
                }
            }

            if (!summaryOnly) {
                SourceTableCoverageItem item = new SourceTableCoverageItem();
                item.setTableName(tblName);
                item.setComment(s.getComment());
                item.setEstimatedRows(s.getEstimatedRows());
                item.setJobs(refs);
                item.setStatus(status);
                item.setIgnoreReason(ignoreReason);
                items.add(item);
            }
        }

        if (!summaryOnly) {
            // Priority sort: non-empty UNMAPPED (desc rows) -> DISABLED_ONLY -> MAPPED -> empty UNMAPPED -> IGNORED
            Collections.sort(items, new Comparator<SourceTableCoverageItem>() {
                @Override
                public int compare(SourceTableCoverageItem a, SourceTableCoverageItem b) {
                    int pa = sortPriority(a);
                    int pb = sortPriority(b);
                    if (pa != pb) return Integer.compare(pa, pb);
                    long ra = a.getEstimatedRows() != null ? a.getEstimatedRows() : -1L;
                    long rb = b.getEstimatedRows() != null ? b.getEstimatedRows() : -1L;
                    if (ra != rb) return Long.compare(rb, ra);
                    return a.getTableName().compareToIgnoreCase(b.getTableName());
                }
            });
        }

        // Detect schema drift: source tables referenced by jobs (in project's default source schema) that no longer exist
        List<MissingSourceTableAlert> missingSources = new ArrayList<MissingSourceTableAlert>();
        for (Map.Entry<String, List<TableJobRef>> entry : refsByTable.entrySet()) {
            String tblLower = entry.getKey();
            // Skip explicit cross-schema references (schema.table) since srcTables only lists project.sourceSchema
            if (tblLower.contains(".")) {
                continue;
            }
            if (!allSourceNamesLower.contains(tblLower)) {
                MissingSourceTableAlert alert = new MissingSourceTableAlert();
                alert.setTableName(rawTableNameByLower.getOrDefault(tblLower, tblLower));
                alert.setJobs(entry.getValue());
                missingSources.add(alert);
            }
        }
        Collections.sort(missingSources, new Comparator<MissingSourceTableAlert>() {
            @Override
            public int compare(MissingSourceTableAlert a, MissingSourceTableAlert b) {
                return a.getTableName().compareToIgnoreCase(b.getTableName());
            }
        });

        int effectiveTotal = Math.max(0, totalSourceTables - ignoredCount);
        double pct = effectiveTotal == 0 ? 100.0 : Math.round((mappedCount * 1000.0) / effectiveTotal) / 10.0;

        TableCoverageReport report = new TableCoverageReport();
        report.setProjectId(String.valueOf(projectId));
        report.setSourceSchema(project.getSourceSchema());
        report.setTargetSchema(project.getTargetSchema());
        report.setTotalSourceTables(totalSourceTables);
        report.setMappedCount(mappedCount);
        report.setDisabledOnlyCount(disabledOnlyCount);
        report.setUnmappedCount(unmappedCount);
        report.setUnmappedNonEmptyCount(unmappedNonEmptyCount);
        report.setIgnoredCount(ignoredCount);
        report.setExecutedSuccessCount(executedSuccessCount);
        report.setEffectiveCoveragePct(pct);
        report.setTables(items);
        report.setMissingSourceTables(missingSources);
        return report;
    }

    /**
     * Loads and caches parsed MappingJobDsl entries for a project, validated cheaply on every call
     * via an aggregate fingerprint query on migzyz_mapping_job so any create/update/delete/toggle
     * immediately invalidates the cache without re-reading/re-parsing hundreds of dsl_json CLOBs.
     */
    private List<ParsedJobEntry> loadParsedJobs(Long projectId) {
        String fingerprint = computeJobsFingerprint(projectId);
        CachedProjectJobs cached = parsedJobCache.get(projectId);
        if (cached != null && cached.fingerprint.equals(fingerprint)) {
            return cached.entries;
        }
        List<MigMappingJob> rawJobs = mappingJobService.listByProject(projectId);
        List<ParsedJobEntry> parsed = new ArrayList<ParsedJobEntry>(rawJobs != null ? rawJobs.size() : 0);
        if (rawJobs != null) {
            for (MigMappingJob job : rawJobs) {
                MappingJobDsl dsl = tryParseDsl(job.getDslJson());
                List<String> targetNames = dsl != null ? extractTargetTables(dsl) : Collections.<String>emptyList();
                parsed.add(new ParsedJobEntry(job, dsl, targetNames));
            }
        }
        List<ParsedJobEntry> unmodifiable = Collections.unmodifiableList(parsed);
        if (parsedJobCache.size() > 64) {
            parsedJobCache.clear();
        }
        parsedJobCache.put(projectId, new CachedProjectJobs(fingerprint, unmodifiable));
        return unmodifiable;
    }

    private String computeJobsFingerprint(Long projectId) {
        try {
            List<Map<String, Object>> rows = jobMapper.selectMaps(
                    new QueryWrapper<MigMappingJob>()
                            .select("COUNT(*) AS cnt, MAX(updated_at) AS max_upd, MAX(id) AS max_id, "
                                    + "SUM(COALESCE(version, 0)) AS sum_ver, SUM(COALESCE(enabled, 0)) AS sum_en")
                            .eq("project_id", projectId));
            if (rows == null || rows.isEmpty() || rows.get(0) == null) {
                return "0|null|null|null|null";
            }
            Map<String, Object> row = rows.get(0);
            return String.valueOf(getMapValIgnoreCase(row, "cnt"))
                    + "|" + String.valueOf(getMapValIgnoreCase(row, "max_upd"))
                    + "|" + String.valueOf(getMapValIgnoreCase(row, "max_id"))
                    + "|" + String.valueOf(getMapValIgnoreCase(row, "sum_ver"))
                    + "|" + String.valueOf(getMapValIgnoreCase(row, "sum_en"));
        } catch (Exception e) {
            log.debug("Fallback fingerprint for project {}: {}", projectId, e.getMessage());
            return "nocache-" + System.nanoTime();
        }
    }

    private static Object getMapValIgnoreCase(Map<String, Object> map, String key) {
        if (map == null || key == null) return null;
        if (map.containsKey(key)) return map.get(key);
        for (Map.Entry<String, Object> e : map.entrySet()) {
            if (e.getKey() != null && e.getKey().equalsIgnoreCase(key)) {
                return e.getValue();
            }
        }
        return null;
    }

    private static void collectRawSourceTableNames(MappingJobDsl dsl, String projectSourceSchema, Map<String, String> out) {
        if (dsl == null || dsl.getSource() == null) return;
        MappingJobDsl.SourceSpec src = dsl.getSource();
        String mode = src.getMode() != null ? src.getMode().toUpperCase() : "SINGLE";
        if ("UNION".equals(mode)) {
            if (src.getUnionSources() != null) {
                for (MappingJobDsl.UnionSourceSpec us : src.getUnionSources()) {
                    if (us != null && !isBlank(us.getTable())) {
                        String key = sourceTableKey(us.getSchema(), us.getTable(), projectSourceSchema);
                        out.putIfAbsent(key, formatSourceTableRaw(us.getSchema(), us.getTable(), projectSourceSchema));
                    }
                }
            }
            return;
        }
        if ("CUSTOM_SQL".equals(mode)) {
            return;
        }
        if (src.getBaseTable() != null && !isBlank(src.getBaseTable().getTable())) {
            String key = sourceTableKey(src.getBaseTable().getSchema(), src.getBaseTable().getTable(), projectSourceSchema);
            out.putIfAbsent(key, formatSourceTableRaw(src.getBaseTable().getSchema(), src.getBaseTable().getTable(), projectSourceSchema));
        }
        if (src.getJoins() != null) {
            for (MappingJobDsl.JoinSpec j : src.getJoins()) {
                if (j != null && !isBlank(j.getTable())) {
                    String key = sourceTableKey(j.getSchema(), j.getTable(), projectSourceSchema);
                    out.putIfAbsent(key, formatSourceTableRaw(j.getSchema(), j.getTable(), projectSourceSchema));
                }
            }
        }
    }

    private static String sourceTableKey(String tableSchema, String tableName, String projectSourceSchema) {
        String t = tableName.trim().toLowerCase();
        if (t.contains(".")) {
            return t;
        }
        if (!isBlank(tableSchema) && !isBlank(projectSourceSchema)
                && !tableSchema.trim().equalsIgnoreCase(projectSourceSchema.trim())) {
            return tableSchema.trim().toLowerCase() + "." + t;
        }
        return t;
    }

    private static String formatSourceTableRaw(String tableSchema, String tableName, String projectSourceSchema) {
        String t = tableName.trim();
        if (!isBlank(tableSchema) && !isBlank(projectSourceSchema)
                && !tableSchema.trim().equalsIgnoreCase(projectSourceSchema.trim())) {
            return tableSchema.trim() + "." + t;
        }
        return t;
    }

    private static int sortPriority(SourceTableCoverageItem item) {
        String st = item.getStatus();
        long rows = item.getEstimatedRows() != null ? item.getEstimatedRows() : 0L;
        if ("UNMAPPED".equals(st) && rows > 0) return 1;
        if ("DISABLED_ONLY".equals(st)) return 2;
        if ("MAPPED".equals(st)) return 3;
        if ("UNMAPPED".equals(st)) return 4;
        return 5; // IGNORED
    }

    @Transactional
    public int updateIgnoredTables(Long projectId, IgnoreTablesReq req) {
        if (req == null || req.getTables() == null || req.getTables().isEmpty()) {
            throw new BizException(ErrorCode.INVALID_PARAM, "请至少选择一张源表");
        }
        Object lock = ignoreLocks.computeIfAbsent(projectId, k -> new Object());
        synchronized (lock) {
            MigProject project = projectService.getById(projectId);
            Map<String, Object> globalCfg = parseGlobalConfig(project.getGlobalConfigJson());
            Map<String, IgnoredTableEntry> ignoredMap = loadIgnoredTablesFromMap(globalCfg);

            // Prevent marking tables that are already actively covered by enabled jobs
            Set<String> activeMappedTables = Collections.emptySet();
            if (req.isIgnored()) {
                activeMappedTables = collectActiveMappedTables(projectId);
            }

            int changed = 0;
            String nowStr = LocalDateTime.now().toString();
            String reason = req.getReason() != null && !req.getReason().trim().isEmpty()
                    ? req.getReason().trim() : "无需迁移";

            for (String rawTbl : req.getTables()) {
                if (rawTbl == null || rawTbl.trim().isEmpty()) continue;
                String key = rawTbl.trim().toLowerCase();
                if (req.isIgnored()) {
                    if (activeMappedTables.contains(key)) {
                        continue;
                    }
                    IgnoredTableEntry e = new IgnoredTableEntry();
                    e.setTableName(rawTbl.trim());
                    e.setReason(reason);
                    e.setUpdatedAt(nowStr);
                    ignoredMap.put(key, e);
                    changed++;
                } else {
                    if (ignoredMap.remove(key) != null) {
                        changed++;
                    }
                }
            }

            globalCfg.put(IGNORED_TABLES_KEY, ignoredMap);
            try {
                project.setGlobalConfigJson(objectMapper.writeValueAsString(globalCfg));
                project.setUpdatedAt(LocalDateTime.now());
                projectMapper.updateById(project);
            } catch (Exception e) {
                throw new BizException(ErrorCode.ENGINE_ERR, "保存无需迁移表配置失败: " + e.getMessage(), e);
            }
            return changed;
        }
    }

    private Set<String> collectActiveMappedTables(Long projectId) {
        Set<String> mapped = new HashSet<String>();
        MigProject project = projectService.getById(projectId);
        List<ParsedJobEntry> jobs = loadParsedJobs(projectId);
        if (jobs == null) return mapped;
        for (ParsedJobEntry pe : jobs) {
            MigMappingJob job = pe.job;
            if (job.getEnabled() == null || job.getEnabled() != 1) continue;
            MappingJobDsl dsl = pe.dsl;
            if (dsl == null || dsl.getSource() == null) continue;
            mapped.addAll(extractSourceTableRoles(dsl, null, project.getSourceSchema()).keySet());
        }
        return mapped;
    }

    public ColumnCoverageDetail getColumnCoverage(Long projectId, String sourceTable) {
        return getColumnCoverage(projectId, sourceTable, false);
    }

    public ColumnCoverageDetail getColumnCoverage(Long projectId, String sourceTable, boolean forceRefresh) {
        if (sourceTable == null || sourceTable.trim().isEmpty()) {
            throw new BizException(ErrorCode.INVALID_PARAM, "源表名不能为空");
        }
        String cleanTable = sourceTable.trim();
        String tableLower = cleanTable.toLowerCase();

        MigProject project = projectService.getById(projectId);
        TableMeta srcMeta = metadataService.inspectTable(project.getSourceDsId(), project.getSourceSchema(), cleanTable, forceRefresh);
        if (srcMeta == null || srcMeta.getColumns() == null || srcMeta.getColumns().isEmpty()) {
            throw new BizException(ErrorCode.NOT_FOUND, "源表不存在或未读取到任何字段: " + cleanTable);
        }
        List<ColumnMeta> srcCols = srcMeta.getColumns();

        List<ParsedJobEntry> allJobs = loadParsedJobs(projectId);
        Map<String, List<ColumnUsageRef>> usagesByCol = new LinkedHashMap<String, List<ColumnUsageRef>>();
        Set<String> srcColNamesLower = new HashSet<String>();
        for (ColumnMeta c : srcCols) {
            String key = c.getName().trim().toLowerCase();
            srcColNamesLower.add(key);
            usagesByCol.put(key, new ArrayList<ColumnUsageRef>());
        }

        // First pass: find matched jobs and pre-warm all required target tables in ONE batch call per target schema
        List<MatchedJobBinding> matchedJobs = new ArrayList<MatchedJobBinding>();
        Map<String, Set<String>> neededTargetsBySchema = new LinkedHashMap<String, Set<String>>();
        for (ParsedJobEntry pe : allJobs) {
            MappingJobDsl dsl = pe.dsl;
            if (dsl == null || dsl.getSource() == null) continue;
            JobSourceBinding binding = findTableBinding(dsl, tableLower, project.getSourceSchema());
            if (binding == null) continue;
            matchedJobs.add(new MatchedJobBinding(pe.job, dsl, binding));
            boolean jobEnabled = pe.job.getEnabled() != null && pe.job.getEnabled() == 1;
            if (jobEnabled && dsl.getTargets() != null) {
                for (MappingJobDsl.TargetTableSpec tgt : dsl.getTargets()) {
                    if (tgt == null || isBlank(tgt.getTable())) continue;
                    String schema = !isBlank(tgt.getSchema()) ? tgt.getSchema().trim() : project.getTargetSchema();
                    String schemaKey = schema != null ? schema : "";
                    neededTargetsBySchema.computeIfAbsent(schemaKey, k -> new LinkedHashSet<String>())
                            .add(tgt.getTable().trim());
                }
            }
        }

        Map<String, TableMeta> prefetchedTargets = new HashMap<String, TableMeta>();
        Map<String, String> targetSchemaErrors = new HashMap<String, String>();
        for (Map.Entry<String, Set<String>> se : neededTargetsBySchema.entrySet()) {
            String schema = se.getKey().isEmpty() ? null : se.getKey();
            String schemaLower = schema != null ? schema.trim().toLowerCase() : "";
            try {
                Map<String, TableMeta> batchMeta = metadataService.inspectTablesBatch(
                        project.getTargetDsId(), schema, se.getValue(), forceRefresh);
                for (Map.Entry<String, TableMeta> te : batchMeta.entrySet()) {
                    if (te.getKey() != null && te.getValue() != null) {
                        prefetchedTargets.put(schemaLower + "::" + te.getKey().trim().toLowerCase(), te.getValue());
                    }
                }
            } catch (Exception e) {
                log.debug("Batch target inspect failed for schema {}: {}", schema, e.getMessage());
                targetSchemaErrors.put(schemaLower, abbreviate(e.getMessage(), 120));
            }
        }

        List<TargetRequiredGap> targetGaps = new ArrayList<TargetRequiredGap>();
        List<MissingTargetTableAlert> missingTargets = new ArrayList<MissingTargetTableAlert>();
        List<MissingSourceColumnAlert> missingSourceCols = new ArrayList<MissingSourceColumnAlert>();
        Set<String> seenMissingSrcCols = new HashSet<String>();
        Set<String> checkedGapTargets = new HashSet<String>();
        int matchedJobCount = matchedJobs.size();

        for (MatchedJobBinding mj : matchedJobs) {
            MigMappingJob job = mj.job;
            MappingJobDsl dsl = mj.dsl;
            JobSourceBinding binding = mj.binding;

            boolean jobEnabled = job.getEnabled() != null && job.getEnabled() == 1;

            // Detect UNION branch columns that no longer exist in source table
            if (jobEnabled && binding.unionMode && binding.hasUnionColumns) {
                for (String unionSrcCol : binding.unionOutAliasesBySrcCol.keySet()) {
                    if (!srcColNamesLower.contains(unionSrcCol)) {
                        String key = job.getId() + "|" + unionSrcCol + "|UNION";
                        if (seenMissingSrcCols.add(key)) {
                            MissingSourceColumnAlert a = new MissingSourceColumnAlert();
                            a.setJobId(String.valueOf(job.getId()));
                            a.setJobName(job.getJobName());
                            a.setColumnName(unionSrcCol);
                            a.setTargetTable("-");
                            a.setTargetCol("UNION对齐列");
                            missingSourceCols.add(a);
                        }
                    }
                }
            }

            // 1. Analyze contextVars with fixed-point transitive propagation ($ctx.v1 -> $ctx.v2 -> target)
            Map<String, Set<String>> ctxVarToSrcCols = resolveContextVarLineage(dsl.getContextVars(), srcColNamesLower, binding);

            // 2. Analyze idMappingOutput.oldKeyExpr & newKeyExpr (direct + via $ctx)
            if (dsl.getIdMappingOutput() != null && dsl.getIdMappingOutput().isEnabled()) {
                String domain = dsl.getIdMappingOutput().getDomain();
                if (!isBlank(dsl.getIdMappingOutput().getOldKeyExpr())) {
                    for (String colKey : findColsIncludingCtx(dsl.getIdMappingOutput().getOldKeyExpr(), srcColNamesLower, binding, ctxVarToSrcCols)) {
                        addUsage(usagesByCol, colKey, job, jobEnabled, "ID映射(" + domain + ")",
                                "oldKey", "ID_MAP", "用于跨任务新旧主键映射");
                    }
                }
                if (!isBlank(dsl.getIdMappingOutput().getNewKeyExpr())) {
                    for (String colKey : findColsIncludingCtx(dsl.getIdMappingOutput().getNewKeyExpr(), srcColNamesLower, binding, ctxVarToSrcCols)) {
                        addUsage(usagesByCol, colKey, job, jobEnabled, "ID映射(" + domain + ")",
                                "newKey", "ID_MAP", "用于生成跨任务新主键");
                    }
                }
            }

            // 3. Analyze JOIN ON / WHERE / Watermark as CONDITION
            if (dsl.getSource().getJoins() != null) {
                for (MappingJobDsl.JoinSpec j : dsl.getSource().getJoins()) {
                    if (j != null && !isBlank(j.getOn())) {
                        for (String colKey : findColsInExpression(j.getOn(), srcColNamesLower, binding)) {
                            addUsage(usagesByCol, colKey, job, jobEnabled, "-", "-", "CONDITION", "JOIN 关联条件: " + abbreviate(j.getOn(), 40));
                        }
                    }
                }
            }
            if (!isBlank(dsl.getSource().getWhereClause())) {
                for (String colKey : findColsInExpression(dsl.getSource().getWhereClause(), srcColNamesLower, binding)) {
                    addUsage(usagesByCol, colKey, job, jobEnabled, "-", "-", "CONDITION", "源表 WHERE 过滤条件");
                }
            }
            if (dsl.getSource().getIncremental() != null && dsl.getSource().getIncremental().isEnabled()
                    && !isBlank(dsl.getSource().getIncremental().getWatermarkColumn())) {
                String wmCol = stripAlias(dsl.getSource().getIncremental().getWatermarkColumn()).toLowerCase();
                if (srcColNamesLower.contains(wmCol)) {
                    addUsage(usagesByCol, wmCol, job, jobEnabled, "-", "-", "CONDITION", "增量水位线列");
                }
            }

            // 4. Analyze each target table
            if (dsl.getTargets() != null) {
                for (MappingJobDsl.TargetTableSpec tgt : dsl.getTargets()) {
                    if (tgt == null || isBlank(tgt.getTable())) continue;
                    String tgtTable = tgt.getTable().trim();

                    // Route condition (direct + via $ctx)
                    if (!isBlank(tgt.getRouteCondition()) && !"true".equalsIgnoreCase(tgt.getRouteCondition().trim())) {
                        for (String colKey : findColsIncludingCtx(tgt.getRouteCondition(), srcColNamesLower, binding, ctxVarToSrcCols)) {
                            addUsage(usagesByCol, colKey, job, jobEnabled, tgtTable, "-", "CONDITION",
                                    "分流路由条件: " + abbreviate(tgt.getRouteCondition(), 40));
                        }
                    }

                    // Row explode sourceCols
                    if (tgt.getRowExplode() != null && tgt.getRowExplode().isEnabled()
                            && tgt.getRowExplode().getSourceCols() != null) {
                        for (String exCol : tgt.getRowExplode().getSourceCols()) {
                            Set<String> exHits = matchDirectSourceCol(exCol, srcColNamesLower, binding);
                            if (exHits.isEmpty() && jobEnabled) {
                                recordIfMissingSourceCol(exCol, srcColNamesLower, binding, job, tgtTable,
                                        tgt.getRowExplode().getItemAlias(), seenMissingSrcCols, missingSourceCols);
                            }
                            for (String colKey : exHits) {
                                addUsage(usagesByCol, colKey, job, jobEnabled, tgtTable,
                                        tgt.getRowExplode().getItemAlias(), "EXPLODE",
                                        "列转行炸裂 (" + tgt.getRowExplode().getMode() + ")");
                            }
                        }
                    }

                    // Field mappings
                    Set<String> mappedTargetColsLower = new HashSet<String>();
                    if (tgt.getFieldMappings() != null) {
                        for (MappingJobDsl.FieldMappingSpec fm : tgt.getFieldMappings()) {
                            if (fm == null || isBlank(fm.getTargetCol())) continue;
                            String tCol = fm.getTargetCol().trim();
                            // Only count target column as mapped when it has an effective value source!
                            if (hasEffectiveValueSource(fm)) {
                                mappedTargetColsLower.add(tCol.toLowerCase());
                            }
                            String mode = fm.getMode() != null ? fm.getMode().trim().toUpperCase() : "DIRECT";

                            if ("DIRECT".equals(mode) || "TRANSFORM".equals(mode) || "DICT".equals(mode)) {
                                String detail = "DIRECT".equals(mode) ? "字段直连"
                                        : ("DICT".equals(mode) ? "字典转换 (" + fm.getDictCode() + ")"
                                        : "内置清洗 (" + (fm.getTransforms() != null ? String.join(",", fm.getTransforms()) : "") + ")");
                                Set<String> colHits = matchDirectSourceCol(fm.getSourceCol(), srcColNamesLower, binding);
                                if (colHits.isEmpty() && jobEnabled && !isBlank(fm.getSourceCol())) {
                                    recordIfMissingSourceCol(fm.getSourceCol(), srcColNamesLower, binding, job,
                                            tgtTable, tCol, seenMissingSrcCols, missingSourceCols);
                                }
                                for (String colKey : colHits) {
                                    addUsage(usagesByCol, colKey, job, jobEnabled, tgtTable, tCol, mode, detail);
                                }
                            } else if ("EXPR".equals(mode) && !isBlank(fm.getExpr())) {
                                // Direct column references inside Aviator expression
                                for (String colKey : findColsInExpression(fm.getExpr(), srcColNamesLower, binding)) {
                                    addUsage(usagesByCol, colKey, job, jobEnabled, tgtTable, tCol, "EXPR",
                                            "表达式: " + abbreviate(fm.getExpr(), 48));
                                }
                                // Indirect references via $ctx.varName (including transitive chains)
                                Matcher m = CTX_VAR_PATTERN.matcher(stripQuotedLiterals(fm.getExpr()));
                                while (m.find()) {
                                    String varName = m.group(1);
                                    Set<String> viaCols = ctxVarToSrcCols.get(varName);
                                    if (viaCols != null) {
                                        for (String colKey : viaCols) {
                                            addUsage(usagesByCol, colKey, job, jobEnabled, tgtTable, tCol, "CTX",
                                                    "经公共变量 $ctx." + varName + " 写入");
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // 5. Reverse check: target existence & required (NOT NULL, no default, not auto-inc) columns without effective mapping
                    String tgtSchemaForKey = !isBlank(tgt.getSchema()) ? tgt.getSchema().trim().toLowerCase()
                            : (project.getTargetSchema() != null ? project.getTargetSchema().trim().toLowerCase() : "");
                    String gapKey = job.getId() + "::" + tgtSchemaForKey + "::" + tgtTable.toLowerCase();
                    if (jobEnabled && checkedGapTargets.add(gapKey)) {
                        checkTargetRequiredGaps(project, job, tgt, mappedTargetColsLower, targetGaps, missingTargets,
                                prefetchedTargets, targetSchemaErrors);
                    }
                }
            }
        }

        int mappedCols = 0;
        int conditionOnlyCols = 0;
        int disabledOnlyCols = 0;
        int unmappedCols = 0;
        int unmappedPkOrNotNull = 0;

        List<SourceColumnCoverageItem> colItems = new ArrayList<SourceColumnCoverageItem>(srcCols.size());
        for (ColumnMeta c : srcCols) {
            String key = c.getName().trim().toLowerCase();
            List<ColumnUsageRef> refs = deduplicateUsages(usagesByCol.getOrDefault(key, Collections.<ColumnUsageRef>emptyList()));

            boolean hasEnabledDataFlow = false;
            boolean hasEnabledCondition = false;
            boolean hasDisabledRef = false;
            for (ColumnUsageRef u : refs) {
                if (!u.isJobEnabled()) {
                    hasDisabledRef = true;
                    continue;
                }
                if ("CONDITION".equals(u.getUsageType())) {
                    hasEnabledCondition = true;
                } else {
                    hasEnabledDataFlow = true;
                }
            }

            String st;
            if (hasEnabledDataFlow) {
                st = "MAPPED";
                mappedCols++;
            } else if (hasEnabledCondition) {
                st = "CONDITION_ONLY";
                conditionOnlyCols++;
            } else if (hasDisabledRef) {
                st = "DISABLED_ONLY";
                disabledOnlyCols++;
            } else {
                st = "UNMAPPED";
                unmappedCols++;
                if (c.isPrimaryKey() || !c.isNullable()) {
                    unmappedPkOrNotNull++;
                }
            }

            SourceColumnCoverageItem ci = new SourceColumnCoverageItem();
            ci.setColumnName(c.getName());
            ci.setNativeType(c.getNativeType());
            ci.setCanonicalType(c.getCanonicalType() != null ? c.getCanonicalType().name() : null);
            ci.setPrimaryKey(c.isPrimaryKey());
            ci.setNullable(c.isNullable());
            ci.setComment(c.getComment());
            ci.setStatus(st);
            ci.setUsages(refs);
            colItems.add(ci);
        }

        ColumnCoverageDetail detail = new ColumnCoverageDetail();
        detail.setSourceTable(cleanTable);
        detail.setSourceComment(srcMeta.getComment());
        detail.setMatchedJobCount(matchedJobCount);
        detail.setTotalColumns(colItems.size());
        detail.setMappedColumns(mappedCols);
        detail.setConditionOnlyColumns(conditionOnlyCols);
        detail.setDisabledOnlyColumns(disabledOnlyCols);
        detail.setUnmappedColumns(unmappedCols);
        detail.setUnmappedPkOrNotNullCount(unmappedPkOrNotNull);
        detail.setCoveragePct(colItems.isEmpty() ? 100.0 : Math.round((mappedCols * 1000.0) / colItems.size()) / 10.0);
        detail.setColumns(colItems);
        detail.setTargetGaps(targetGaps);
        detail.setMissingTargets(missingTargets);
        detail.setMissingSourceColumns(missingSourceCols);
        return detail;
    }

    private void recordIfMissingSourceCol(String rawSourceCol,
                                          Set<String> srcColNamesLower,
                                          JobSourceBinding binding,
                                          MigMappingJob job,
                                          String targetTable,
                                          String targetCol,
                                          Set<String> seenKeys,
                                          List<MissingSourceColumnAlert> out) {
        if (isBlank(rawSourceCol) || binding.customSqlMode || binding.unionMode) {
            return;
        }
        String clean = rawSourceCol.trim();
        int dot = clean.lastIndexOf('.');
        String alias = dot > 0 ? clean.substring(0, dot).trim().toLowerCase() : null;
        String colRaw = (dot > 0 ? clean.substring(dot + 1) : clean).trim();
        if (colRaw.isEmpty()) return;
        String colLower = colRaw.toLowerCase();

        boolean belongsToThisTable = (alias != null && binding.aliases.contains(alias))
                || (alias == null && binding.singleTableJob);
        if (belongsToThisTable && !srcColNamesLower.contains(colLower)) {
            String key = job.getId() + "|" + colLower + "|" + targetTable + "|" + targetCol;
            if (seenKeys.add(key)) {
                MissingSourceColumnAlert alert = new MissingSourceColumnAlert();
                alert.setJobId(String.valueOf(job.getId()));
                alert.setJobName(job.getJobName());
                alert.setColumnName(colRaw);
                alert.setTargetTable(targetTable);
                alert.setTargetCol(targetCol);
                out.add(alert);
            }
        }
    }

    private static boolean hasEffectiveValueSource(MappingJobDsl.FieldMappingSpec fm) {
        if (fm == null) return false;
        if (!isBlank(fm.getDefaultVal())) {
            return true;
        }
        String mode = fm.getMode() != null ? fm.getMode().trim().toUpperCase() : "DIRECT";
        if ("DIRECT".equals(mode) || "TRANSFORM".equals(mode)) {
            return !isBlank(fm.getSourceCol());
        }
        if ("DICT".equals(mode)) {
            return !isBlank(fm.getSourceCol()) && !isBlank(fm.getDictCode());
        }
        if ("CONST".equals(mode)) {
            return fm.getConstVal() != null;
        }
        if ("EXPR".equals(mode)) {
            return !isBlank(fm.getExpr());
        }
        return !isBlank(fm.getSourceCol()) || !isBlank(fm.getExpr()) || fm.getConstVal() != null;
    }

    private Map<String, Set<String>> resolveContextVarLineage(List<MappingJobDsl.ContextVarSpec> contextVars,
                                                              Set<String> srcColNamesLower,
                                                              JobSourceBinding binding) {
        Map<String, Set<String>> ctxVarToSrcCols = new HashMap<String, Set<String>>();
        if (contextVars == null || contextVars.isEmpty()) {
            return ctxVarToSrcCols;
        }
        Map<String, Set<String>> ctxVarDeps = new HashMap<String, Set<String>>();
        for (MappingJobDsl.ContextVarSpec cv : contextVars) {
            if (cv == null || isBlank(cv.getName()) || isBlank(cv.getExpr())) continue;
            String name = cv.getName().trim();
            Set<String> direct = findColsInExpression(cv.getExpr(), srcColNamesLower, binding);
            if (!direct.isEmpty()) {
                ctxVarToSrcCols.computeIfAbsent(name, k -> new HashSet<String>()).addAll(direct);
            }
            Matcher m = CTX_VAR_PATTERN.matcher(stripQuotedLiterals(cv.getExpr()));
            while (m.find()) {
                String dep = m.group(1);
                if (!dep.equals(name)) {
                    ctxVarDeps.computeIfAbsent(name, k -> new HashSet<String>()).add(dep);
                }
            }
        }
        // Fixed-point propagation for chained $ctx variables ($ctx.v1 -> $ctx.v2 -> ...)
        if (!ctxVarDeps.isEmpty()) {
            int maxRounds = Math.min(contextVars.size(), 16);
            for (int round = 0; round < maxRounds; round++) {
                boolean changed = false;
                for (Map.Entry<String, Set<String>> entry : ctxVarDeps.entrySet()) {
                    String varName = entry.getKey();
                    for (String dep : entry.getValue()) {
                        Set<String> depCols = ctxVarToSrcCols.get(dep);
                        if (depCols != null && !depCols.isEmpty()) {
                            Set<String> targetSet = ctxVarToSrcCols.computeIfAbsent(varName, k -> new HashSet<String>());
                            if (targetSet.addAll(depCols)) {
                                changed = true;
                            }
                        }
                    }
                }
                if (!changed) break;
            }
        }
        return ctxVarToSrcCols;
    }

    private Set<String> findColsIncludingCtx(String expr,
                                             Set<String> srcColNamesLower,
                                             JobSourceBinding binding,
                                             Map<String, Set<String>> ctxVarToSrcCols) {
        Set<String> hits = findColsInExpression(expr, srcColNamesLower, binding);
        if (!isBlank(expr) && ctxVarToSrcCols != null && !ctxVarToSrcCols.isEmpty()) {
            Matcher m = CTX_VAR_PATTERN.matcher(stripQuotedLiterals(expr));
            while (m.find()) {
                Set<String> viaCols = ctxVarToSrcCols.get(m.group(1));
                if (viaCols != null) {
                    hits.addAll(viaCols);
                }
            }
        }
        return hits;
    }

    public String exportCoverageCsv(Long projectId) {
        TableCoverageReport report = getTableCoverage(projectId);
        StringBuilder sb = new StringBuilder();
        sb.append('\uFEFF'); // UTF-8 BOM for Excel Chinese compatibility
        sb.append("源表名,中文注释,预估行数,覆盖状态,关联任务,映射模式,目标表,最近执行状态,最近写入行数,无需迁移原因\n");
        for (SourceTableCoverageItem item : report.getTables()) {
            String jobNames = "";
            String modes = "";
            String targets = "";
            String runSt = "";
            String writeRows = "";
            if (item.getJobs() != null && !item.getJobs().isEmpty()) {
                List<String> jn = new ArrayList<String>();
                List<String> md = new ArrayList<String>();
                Set<String> tg = new LinkedHashSet<String>();
                List<String> rs = new ArrayList<String>();
                List<String> wr = new ArrayList<String>();
                for (TableJobRef r : item.getJobs()) {
                    jn.add(r.getJobName() + (r.isEnabled() ? "" : "(已停用)"));
                    md.add(r.getSourceRole());
                    if (r.getTargetTables() != null) tg.addAll(r.getTargetTables());
                    if (r.getLastRunStatus() != null) rs.add(r.getLastRunStatus());
                    if (r.getLastWriteRows() != null) wr.add(String.valueOf(r.getLastWriteRows()));
                }
                jobNames = String.join(" / ", jn);
                modes = String.join(" / ", md);
                targets = String.join(" / ", tg);
                runSt = String.join(" / ", rs);
                writeRows = String.join(" / ", wr);
            }
            sb.append(csvCell(item.getTableName())).append(',')
                    .append(csvCell(item.getComment())).append(',')
                    .append(item.getEstimatedRows() != null ? item.getEstimatedRows() : "").append(',')
                    .append(csvCell(translateTableStatus(item.getStatus()))).append(',')
                    .append(csvCell(jobNames)).append(',')
                    .append(csvCell(modes)).append(',')
                    .append(csvCell(targets)).append(',')
                    .append(csvCell(runSt)).append(',')
                    .append(csvCell(writeRows)).append(',')
                    .append(csvCell(item.getIgnoreReason())).append('\n');
        }
        return sb.toString();
    }

    private void checkTargetRequiredGaps(MigProject project,
                                         MigMappingJob job,
                                         MappingJobDsl.TargetTableSpec tgt,
                                         Set<String> mappedTargetColsLower,
                                         List<TargetRequiredGap> outGaps,
                                         List<MissingTargetTableAlert> outMissingTargets,
                                         Map<String, TableMeta> prefetchedTargets,
                                         Map<String, String> targetSchemaErrors) {
        String tgtTableName = tgt.getTable().trim();
        try {
            String schema = !isBlank(tgt.getSchema()) ? tgt.getSchema().trim() : project.getTargetSchema();
            String schemaLower = schema != null ? schema.trim().toLowerCase() : "";
            String schemaErr = targetSchemaErrors.get(schemaLower);
            if (schemaErr != null) {
                MissingTargetTableAlert miss = new MissingTargetTableAlert();
                miss.setJobId(String.valueOf(job.getId()));
                miss.setJobName(job.getJobName());
                miss.setTargetTable(tgtTableName);
                miss.setReason("读取目标表结构失败: " + schemaErr);
                outMissingTargets.add(miss);
                return;
            }
            TableMeta tMeta = prefetchedTargets.get(schemaLower + "::" + tgtTableName.toLowerCase());
            if (tMeta == null || tMeta.getColumns() == null || tMeta.getColumns().isEmpty()) {
                MissingTargetTableAlert miss = new MissingTargetTableAlert();
                miss.setJobId(String.valueOf(job.getId()));
                miss.setJobName(job.getJobName());
                miss.setTargetTable(tgtTableName);
                miss.setReason("目标库中未找到该表或无可用字段（可能已被删除或尚未建表）");
                outMissingTargets.add(miss);
                return;
            }
            String autoIncPk = (tgt.getPkStrategy() != null && "ALLOC_AUTO_INC".equalsIgnoreCase(tgt.getPkStrategy().getMode())
                    && !isBlank(tgt.getPkStrategy().getPkColumn()))
                    ? tgt.getPkStrategy().getPkColumn().trim().toLowerCase() : null;
            for (ColumnMeta tc : tMeta.getColumns()) {
                if (tc.isNullable() || tc.isAutoIncrement() || !isBlank(tc.getDefaultValue())) {
                    continue;
                }
                String colLower = tc.getName().trim().toLowerCase();
                if (colLower.equals(autoIncPk) || mappedTargetColsLower.contains(colLower)) {
                    continue;
                }
                TargetRequiredGap gap = new TargetRequiredGap();
                gap.setJobId(String.valueOf(job.getId()));
                gap.setJobName(job.getJobName());
                gap.setTargetTable(tgtTableName);
                gap.setColumnName(tc.getName());
                gap.setNativeType(tc.getNativeType());
                gap.setComment(tc.getComment());
                gap.setPrimaryKey(tc.isPrimaryKey());
                outGaps.add(gap);
            }
        } catch (Exception e) {
            log.debug("Target required gap check failed for {}: {}", tgtTableName, e.getMessage());
            MissingTargetTableAlert miss = new MissingTargetTableAlert();
            miss.setJobId(String.valueOf(job.getId()));
            miss.setJobName(job.getJobName());
            miss.setTargetTable(tgtTableName);
            miss.setReason("读取目标表结构失败: " + abbreviate(e.getMessage(), 120));
            outMissingTargets.add(miss);
        }
    }

    private static class ParsedJobEntry {
        final MigMappingJob job;
        final MappingJobDsl dsl;
        final List<String> targetTables;
        ParsedJobEntry(MigMappingJob job, MappingJobDsl dsl, List<String> targetTables) {
            this.job = job;
            this.dsl = dsl;
            this.targetTables = targetTables;
        }
    }

    private static class CachedProjectJobs {
        final String fingerprint;
        final List<ParsedJobEntry> entries;
        CachedProjectJobs(String fingerprint, List<ParsedJobEntry> entries) {
            this.fingerprint = fingerprint;
            this.entries = entries;
        }
    }

    private static class MatchedJobBinding {
        final MigMappingJob job;
        final MappingJobDsl dsl;
        final JobSourceBinding binding;
        MatchedJobBinding(MigMappingJob job, MappingJobDsl dsl, JobSourceBinding binding) {
            this.job = job;
            this.dsl = dsl;
            this.binding = binding;
        }
    }

    private static class JobSourceBinding {
        Set<String> aliases = new HashSet<String>();
        List<Pattern> aliasPatterns = new ArrayList<Pattern>();
        boolean singleTableJob;
        boolean unionMode;
        boolean hasUnionColumns;
        boolean customSqlMode;
        /** For UNION mode: lower(sourceCol) -> Set<lower(outputAlias)> */
        Map<String, Set<String>> unionOutAliasesBySrcCol = new HashMap<String, Set<String>>();
        /** Reverse lookup: lower(outputAlias) -> Set<lower(sourceCol)> */
        Map<String, Set<String>> unionSrcColsByOutAlias = new HashMap<String, Set<String>>();
    }

    private Pattern getOrCompileAliasPattern(String alias) {
        Pattern p = aliasPatternCache.get(alias);
        if (p != null) {
            return p;
        }
        Pattern compiled = Pattern.compile("\\b" + Pattern.quote(alias) + "\\.([a-z_][a-z0-9_]*)\\b");
        if (aliasPatternCache.size() > 512) {
            aliasPatternCache.clear();
        }
        aliasPatternCache.put(alias, compiled);
        return compiled;
    }

    private void populateAliasPatterns(JobSourceBinding binding) {
        binding.aliasPatterns.clear();
        for (String alias : binding.aliases) {
            binding.aliasPatterns.add(getOrCompileAliasPattern(alias));
        }
    }

    private JobSourceBinding findTableBinding(MappingJobDsl dsl, String targetTableLower, String projectSourceSchema) {
        MappingJobDsl.SourceSpec src = dsl.getSource();
        if (src == null) return null;
        String mode = src.getMode() != null ? src.getMode().toUpperCase() : "SINGLE";
        JobSourceBinding b = new JobSourceBinding();

        if ("UNION".equals(mode)) {
            List<MappingJobDsl.UnionSourceSpec> uSources = src.getUnionSources();
            if (uSources == null) return null;
            List<Integer> matchedBranches = new ArrayList<Integer>();
            for (int i = 0; i < uSources.size(); i++) {
                MappingJobDsl.UnionSourceSpec us = uSources.get(i);
                if (us != null && us.getTable() != null
                        && sourceTableKey(us.getSchema(), us.getTable(), projectSourceSchema).equals(targetTableLower)) {
                    matchedBranches.add(i);
                }
            }
            if (matchedBranches.isEmpty()) return null;
            b.unionMode = true;
            b.singleTableJob = true;
            b.aliases.add("u");
            populateAliasPatterns(b);
            if (src.getUnionColumns() != null && !src.getUnionColumns().isEmpty()) {
                b.hasUnionColumns = true;
                for (MappingJobDsl.UnionColumnSpec uc : src.getUnionColumns()) {
                    if (uc == null || isBlank(uc.getOutputAlias()) || uc.getCells() == null) continue;
                    String outLower = uc.getOutputAlias().trim().toLowerCase();
                    for (Integer idx : matchedBranches) {
                        if (idx < uc.getCells().size()) {
                            MappingJobDsl.UnionCellSpec cell = uc.getCells().get(idx);
                            if (cell != null && "COLUMN".equalsIgnoreCase(cell.getKind()) && !isBlank(cell.getValue())) {
                                String sCol = stripAlias(cell.getValue()).toLowerCase();
                                b.unionOutAliasesBySrcCol.computeIfAbsent(sCol, k -> new HashSet<String>()).add(outLower);
                                b.unionSrcColsByOutAlias.computeIfAbsent(outLower, k -> new HashSet<String>()).add(sCol);
                            }
                        }
                    }
                }
            }
            return b;
        }

        if ("CUSTOM_SQL".equals(mode)) {
            if (!isBlank(src.getCustomSql()) && extractCustomSqlTableNames(src.getCustomSql()).contains(targetTableLower)) {
                b.singleTableJob = true;
                b.customSqlMode = true;
                return b;
            }
            return null;
        }

        // SINGLE or JOIN
        boolean matched = false;
        int totalTables = 0;
        if (src.getBaseTable() != null && !isBlank(src.getBaseTable().getTable())) {
            totalTables++;
            if (sourceTableKey(src.getBaseTable().getSchema(), src.getBaseTable().getTable(), projectSourceSchema)
                    .equals(targetTableLower)) {
                matched = true;
                if (!isBlank(src.getBaseTable().getAlias())) {
                    b.aliases.add(src.getBaseTable().getAlias().trim().toLowerCase());
                }
            }
        }
        if (src.getJoins() != null) {
            for (MappingJobDsl.JoinSpec j : src.getJoins()) {
                if (j == null || isBlank(j.getTable())) continue;
                totalTables++;
                if (sourceTableKey(j.getSchema(), j.getTable(), projectSourceSchema).equals(targetTableLower)) {
                    matched = true;
                    if (!isBlank(j.getAlias())) {
                        b.aliases.add(j.getAlias().trim().toLowerCase());
                    }
                }
            }
        }
        if (!matched) return null;
        b.singleTableJob = (totalTables <= 1);
        populateAliasPatterns(b);
        return b;
    }

    private Set<String> matchDirectSourceCol(String rawSourceCol, Set<String> srcColNamesLower, JobSourceBinding binding) {
        Set<String> hits = new HashSet<String>();
        if (isBlank(rawSourceCol)) return hits;
        String clean = rawSourceCol.trim();
        int dot = clean.lastIndexOf('.');
        String alias = dot > 0 ? clean.substring(0, dot).trim().toLowerCase() : null;
        String col = (dot > 0 ? clean.substring(dot + 1) : clean).trim().toLowerCase();

        // In structured UNION mode, strictly resolve via unionColumns mapping so NULL/CONST cells never falsely fall back
        if (binding.unionMode && binding.hasUnionColumns) {
            Set<String> mapped = binding.unionSrcColsByOutAlias.get(col);
            if (mapped != null) {
                for (String sc : mapped) {
                    if (srcColNamesLower.contains(sc)) hits.add(sc);
                }
            }
            return hits;
        }

        if (alias != null) {
            if (binding.aliases.contains(alias) && srcColNamesLower.contains(col)) {
                hits.add(col);
            }
        } else if ((binding.singleTableJob || binding.aliases.isEmpty()) && srcColNamesLower.contains(col)) {
            hits.add(col);
        }
        return hits;
    }

    private Set<String> findColsInExpression(String expr, Set<String> srcColNamesLower, JobSourceBinding binding) {
        Set<String> hits = new HashSet<String>();
        if (isBlank(expr)) return hits;
        String lowerExpr = stripQuotedLiterals(expr).toLowerCase();

        // 1. Prefer explicit alias.col matches (using precompiled alias patterns)
        for (Pattern aliasPattern : binding.aliasPatterns) {
            Matcher m = aliasPattern.matcher(lowerExpr);
            while (m.find()) {
                String col = m.group(1);
                if (binding.unionMode && binding.hasUnionColumns) {
                    Set<String> mapped = binding.unionSrcColsByOutAlias.get(col);
                    if (mapped != null) {
                        for (String sc : mapped) {
                            if (srcColNamesLower.contains(sc)) hits.add(sc);
                        }
                    }
                } else if (srcColNamesLower.contains(col)) {
                    hits.add(col);
                }
            }
        }

        // 2. For UNION or single-table jobs, also check bare column/outputAlias identifiers (excluding function calls)
        if (binding.singleTableJob || binding.aliases.isEmpty()) {
            Matcher m = BARE_IDENT_PATTERN.matcher(lowerExpr);
            while (m.find()) {
                String token = m.group(1);
                if (binding.unionMode && binding.hasUnionColumns) {
                    Set<String> mapped = binding.unionSrcColsByOutAlias.get(token);
                    if (mapped != null) {
                        for (String sc : mapped) {
                            if (srcColNamesLower.contains(sc)) hits.add(sc);
                        }
                    }
                } else if (srcColNamesLower.contains(token)) {
                    hits.add(token);
                }
            }
        }
        return hits;
    }

    /**
     * Shared source-table extractor used by both CoverageAuditService and MappingJobService.batchPreview
     * across SINGLE / JOIN / UNION / CUSTOM_SQL modes.
     */
    public static Map<String, String> extractSourceTableRoles(MappingJobDsl dsl, Set<String> knownSourceTablesLower) {
        return extractSourceTableRoles(dsl, knownSourceTablesLower, null);
    }

    public static Map<String, String> extractSourceTableRoles(MappingJobDsl dsl, Set<String> knownSourceTablesLower,
                                                            String projectSourceSchema) {
        Map<String, String> roles = new LinkedHashMap<String, String>();
        if (dsl == null || dsl.getSource() == null) return roles;
        MappingJobDsl.SourceSpec src = dsl.getSource();
        String mode = src.getMode() != null ? src.getMode().toUpperCase() : "SINGLE";

        if ("UNION".equals(mode)) {
            if (src.getUnionSources() != null) {
                for (MappingJobDsl.UnionSourceSpec us : src.getUnionSources()) {
                    if (us != null && !isBlank(us.getTable())) {
                        roles.put(sourceTableKey(us.getSchema(), us.getTable(), projectSourceSchema), "UNION分支");
                    }
                }
            }
            return roles;
        }
        if ("CUSTOM_SQL".equals(mode)) {
            if (!isBlank(src.getCustomSql())) {
                Set<String> referencedTables = extractCustomSqlTableNames(src.getCustomSql());
                for (String tblLower : referencedTables) {
                    if (knownSourceTablesLower == null || knownSourceTablesLower.contains(tblLower)) {
                        roles.put(tblLower, "自定义SQL");
                    }
                }
            }
            return roles;
        }
        if (src.getBaseTable() != null && !isBlank(src.getBaseTable().getTable())) {
            roles.put(sourceTableKey(src.getBaseTable().getSchema(), src.getBaseTable().getTable(), projectSourceSchema), "主表");
        }
        if (src.getJoins() != null) {
            for (MappingJobDsl.JoinSpec j : src.getJoins()) {
                if (j != null && !isBlank(j.getTable())) {
                    String k = sourceTableKey(j.getSchema(), j.getTable(), projectSourceSchema);
                    if (!roles.containsKey(k)) {
                        roles.put(k, "关联表");
                    }
                }
            }
        }
        return roles;
    }

    /**
     * Extracts referenced table names from FROM/JOIN clauses after stripping SQL comments and string literals,
     * preventing false positives on comments, string constants, and SELECT column names.
     */
    static Set<String> extractCustomSqlTableNames(String sql) {
        Set<String> tables = new LinkedHashSet<String>();
        if (isBlank(sql)) return tables;
        String cleaned = stripSqlCommentsAndLiterals(sql);
        Matcher clauseMatcher = SQL_TABLE_CLAUSE_PATTERN.matcher(cleaned);
        while (clauseMatcher.find()) {
            String clause = clauseMatcher.group(1);
            if (isBlank(clause)) continue;
            // Handle comma-separated tables (e.g. FROM tbl_a a, schema.tbl_b b) while ignoring parenthesized subqueries
            int depth = 0;
            int start = 0;
            for (int i = 0; i <= clause.length(); i++) {
                char c = i < clause.length() ? clause.charAt(i) : ',';
                if (c == '(') {
                    depth++;
                } else if (c == ')' && depth > 0) {
                    depth--;
                } else if (c == ',' && depth == 0) {
                    String segment = clause.substring(start, i).trim();
                    start = i + 1;
                    if (segment.isEmpty() || segment.startsWith("(")) continue;
                    Matcher im = SQL_TABLE_IDENT_PATTERN.matcher(segment);
                    if (im.find()) {
                        tables.add(im.group(1).toLowerCase());
                    }
                }
            }
        }
        return tables;
    }

    private static String stripSqlCommentsAndLiterals(String sql) {
        if (sql == null) return "";
        String s = SQL_BLOCK_COMMENT.matcher(sql).replaceAll(" ");
        s = SQL_LINE_COMMENT.matcher(s).replaceAll(" ");
        s = QUOTED_LITERAL_PATTERN.matcher(s).replaceAll(" ");
        return s;
    }

    private static String stripQuotedLiterals(String expr) {
        if (expr == null) return "";
        return QUOTED_LITERAL_PATTERN.matcher(expr).replaceAll(" ");
    }

    public static Set<String> extractIgnoredTableKeys(String globalConfigJson, ObjectMapper om) {
        if (isBlank(globalConfigJson) || om == null) {
            return Collections.emptySet();
        }
        try {
            Map<String, Object> parsed = om.readValue(globalConfigJson, new TypeReference<Map<String, Object>>() {});
            if (parsed == null) return Collections.emptySet();
            Object raw = parsed.get(IGNORED_TABLES_KEY);
            if (raw == null) return Collections.emptySet();
            Map<String, Object> map = om.convertValue(raw, new TypeReference<Map<String, Object>>() {});
            if (map == null || map.isEmpty()) return Collections.emptySet();
            Set<String> keys = new HashSet<String>();
            for (String k : map.keySet()) {
                if (k != null && !k.trim().isEmpty()) {
                    keys.add(k.trim().toLowerCase());
                }
            }
            return keys;
        } catch (Exception e) {
            return Collections.emptySet();
        }
    }

    private List<String> extractTargetTables(MappingJobDsl dsl) {
        Set<String> set = new LinkedHashSet<String>();
        if (dsl.getTargets() != null) {
            for (MappingJobDsl.TargetTableSpec t : dsl.getTargets()) {
                if (t != null && !isBlank(t.getTable())) {
                    set.add(t.getTable().trim());
                }
            }
        }
        return new ArrayList<String>(set);
    }

    /**
     * Fetches the single latest execution run per job across ALL historical batches (no 20-batch cap)
     * while excluding the heavy dsl_snapshot_json CLOB column.
     */
    private Map<Long, MigExecJobRun> loadLatestJobRuns(List<Long> jobIds) {
        Map<Long, MigExecJobRun> latest = new HashMap<Long, MigExecJobRun>();
        if (jobIds == null || jobIds.isEmpty()) {
            return latest;
        }

        List<Long> latestRunIds = new ArrayList<Long>();
        for (int start = 0; start < jobIds.size(); start += SQL_IN_CHUNK_SIZE) {
            List<Long> chunk = jobIds.subList(start, Math.min(start + SQL_IN_CHUNK_SIZE, jobIds.size()));
            List<MigExecJobRun> maxRows = jobRunMapper.selectList(
                    new QueryWrapper<MigExecJobRun>()
                            .select("MAX(id) AS id")
                            .in("job_id", chunk)
                            .groupBy("job_id"));
            if (maxRows != null) {
                for (MigExecJobRun row : maxRows) {
                    if (row != null && row.getId() != null) {
                        latestRunIds.add(row.getId());
                    }
                }
            }
        }

        if (latestRunIds.isEmpty()) {
            return latest;
        }

        for (int start = 0; start < latestRunIds.size(); start += SQL_IN_CHUNK_SIZE) {
            List<Long> chunk = latestRunIds.subList(start, Math.min(start + SQL_IN_CHUNK_SIZE, latestRunIds.size()));
            List<MigExecJobRun> runs = jobRunMapper.selectList(
                    new LambdaQueryWrapper<MigExecJobRun>()
                            .select(MigExecJobRun::getId, MigExecJobRun::getJobId, MigExecJobRun::getStatus,
                                    MigExecJobRun::getWriteRows, MigExecJobRun::getStartTime, MigExecJobRun::getEndTime)
                            .in(MigExecJobRun::getId, chunk));
            if (runs != null) {
                for (MigExecJobRun r : runs) {
                    if (r != null && r.getJobId() != null) {
                        latest.put(r.getJobId(), r);
                    }
                }
            }
        }
        return latest;
    }

    private Map<String, Object> parseGlobalConfig(String json) {
        if (isBlank(json)) {
            return new LinkedHashMap<String, Object>();
        }
        try {
            Map<String, Object> parsed = objectMapper.readValue(json, new TypeReference<Map<String, Object>>() {});
            return parsed != null ? new LinkedHashMap<String, Object>(parsed) : new LinkedHashMap<String, Object>();
        } catch (Exception e) {
            return new LinkedHashMap<String, Object>();
        }
    }

    private Map<String, IgnoredTableEntry> loadIgnoredTables(MigProject project) {
        return loadIgnoredTablesFromMap(parseGlobalConfig(project.getGlobalConfigJson()));
    }

    private Map<String, IgnoredTableEntry> loadIgnoredTablesFromMap(Map<String, Object> globalCfg) {
        Map<String, IgnoredTableEntry> res = new LinkedHashMap<String, IgnoredTableEntry>();
        Object raw = globalCfg.get(IGNORED_TABLES_KEY);
        if (raw == null) return res;
        try {
            Map<String, IgnoredTableEntry> parsed = objectMapper.convertValue(
                    raw, new TypeReference<Map<String, IgnoredTableEntry>>() {});
            if (parsed != null) {
                for (Map.Entry<String, IgnoredTableEntry> e : parsed.entrySet()) {
                    if (e.getKey() != null && e.getValue() != null) {
                        res.put(e.getKey().trim().toLowerCase(), e.getValue());
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return res;
    }

    private MappingJobDsl tryParseDsl(String dslJson) {
        if (isBlank(dslJson)) return null;
        try {
            return objectMapper.readValue(dslJson, MappingJobDsl.class);
        } catch (Exception e) {
            return null;
        }
    }

    private void addUsage(Map<String, List<ColumnUsageRef>> map,
                          String colKey,
                          MigMappingJob job,
                          boolean jobEnabled,
                          String targetTable,
                          String targetCol,
                          String usageType,
                          String detail) {
        List<ColumnUsageRef> list = map.get(colKey);
        if (list == null) return;
        ColumnUsageRef ref = new ColumnUsageRef();
        ref.setJobId(String.valueOf(job.getId()));
        ref.setJobName(job.getJobName());
        ref.setJobEnabled(jobEnabled);
        ref.setTargetTable(targetTable);
        ref.setTargetCol(targetCol);
        ref.setUsageType(usageType);
        ref.setDetail(detail);
        list.add(ref);
    }

    private List<ColumnUsageRef> deduplicateUsages(List<ColumnUsageRef> raw) {
        List<ColumnUsageRef> out = new ArrayList<ColumnUsageRef>();
        Set<String> seen = new HashSet<String>();
        for (ColumnUsageRef u : raw) {
            String key = u.getJobId() + "|" + u.getTargetTable() + "|" + u.getTargetCol() + "|" + u.getUsageType();
            if (seen.add(key)) {
                out.add(u);
            }
        }
        return out;
    }

    private static String stripAlias(String col) {
        if (col == null) return "";
        String s = col.trim();
        int dot = s.lastIndexOf('.');
        return dot > 0 ? s.substring(dot + 1).trim() : s;
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    private static String abbreviate(String s, int maxLen) {
        if (s == null || s.length() <= maxLen) return s;
        return s.substring(0, maxLen) + "…";
    }

    private static String translateTableStatus(String st) {
        if ("MAPPED".equals(st)) return "已覆盖迁移";
        if ("DISABLED_ONLY".equals(st)) return "仅停用任务";
        if ("IGNORED".equals(st)) return "无需迁移";
        return "未映射";
    }

    private static String csvCell(String val) {
        if (val == null) return "";
        String v = val.replace("\r", " ").replace("\n", " ");
        // Guard against Excel CSV formula injection (=, +, -, @, tab)
        if (!v.isEmpty()) {
            char first = v.charAt(0);
            if (first == '=' || first == '+' || first == '-' || first == '@' || first == '\t') {
                v = "'" + v;
            }
        }
        if (v.contains(",") || v.contains("\"")) {
            return "\"" + v.replace("\"", "\"\"") + "\"";
        }
        return v;
    }

    @Data
    public static class IgnoredTableEntry {
        private String tableName;
        private String reason;
        private String updatedAt;
    }

    @Data
    public static class IgnoreTablesReq {
        private List<String> tables = new ArrayList<String>();
        private boolean ignored = true;
        private String reason;
    }

    @Data
    public static class TableJobRef {
        private String jobId;
        private String jobCode;
        private String jobName;
        private String mappingType;
        private boolean enabled;
        private String sourceRole;
        private List<String> targetTables = new ArrayList<String>();
        private String lastRunStatus;
        private Long lastWriteRows;
        private String lastRunTime;
    }

    @Data
    public static class SourceTableCoverageItem {
        private String tableName;
        private String comment;
        private Long estimatedRows;
        private String status; // MAPPED / DISABLED_ONLY / UNMAPPED / IGNORED
        private String ignoreReason;
        private List<TableJobRef> jobs = new ArrayList<TableJobRef>();
    }

    @Data
    public static class MissingSourceTableAlert {
        private String tableName;
        private List<TableJobRef> jobs = new ArrayList<TableJobRef>();
    }

    @Data
    public static class TableCoverageReport {
        private String projectId;
        private String sourceSchema;
        private String targetSchema;
        private int totalSourceTables;
        private int mappedCount;
        private int disabledOnlyCount;
        private int unmappedCount;
        private int unmappedNonEmptyCount;
        private int ignoredCount;
        private int executedSuccessCount;
        private double effectiveCoveragePct;
        private List<SourceTableCoverageItem> tables = new ArrayList<SourceTableCoverageItem>();
        private List<MissingSourceTableAlert> missingSourceTables = new ArrayList<MissingSourceTableAlert>();
    }

    @Data
    public static class ColumnUsageRef {
        private String jobId;
        private String jobName;
        private boolean jobEnabled;
        private String targetTable;
        private String targetCol;
        private String usageType; // DIRECT / TRANSFORM / DICT / EXPR / CTX / EXPLODE / ID_MAP / CONDITION
        private String detail;
    }

    @Data
    public static class SourceColumnCoverageItem {
        private String columnName;
        private String nativeType;
        private String canonicalType;
        private boolean primaryKey;
        private boolean nullable;
        private String comment;
        private String status; // MAPPED / CONDITION_ONLY / DISABLED_ONLY / UNMAPPED
        private List<ColumnUsageRef> usages = new ArrayList<ColumnUsageRef>();
    }

    @Data
    public static class TargetRequiredGap {
        private String jobId;
        private String jobName;
        private String targetTable;
        private String columnName;
        private String nativeType;
        private String comment;
        private boolean primaryKey;
    }

    @Data
    public static class MissingTargetTableAlert {
        private String jobId;
        private String jobName;
        private String targetTable;
        private String reason;
    }

    @Data
    public static class MissingSourceColumnAlert {
        private String jobId;
        private String jobName;
        private String columnName;
        private String targetTable;
        private String targetCol;
    }

    @Data
    public static class ColumnCoverageDetail {
        private String sourceTable;
        private String sourceComment;
        private int matchedJobCount;
        private int totalColumns;
        private int mappedColumns;
        private int conditionOnlyColumns;
        private int disabledOnlyColumns;
        private int unmappedColumns;
        private int unmappedPkOrNotNullCount;
        private double coveragePct;
        private List<SourceColumnCoverageItem> columns = new ArrayList<SourceColumnCoverageItem>();
        private List<TargetRequiredGap> targetGaps = new ArrayList<TargetRequiredGap>();
        private List<MissingTargetTableAlert> missingTargets = new ArrayList<MissingTargetTableAlert>();
        private List<MissingSourceColumnAlert> missingSourceColumns = new ArrayList<MissingSourceColumnAlert>();
    }
}
