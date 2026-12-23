package com.company.migrator.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.company.migrator.common.BizException;
import com.company.migrator.common.ErrorCode;
import com.company.migrator.common.SnowflakeIdGenerator;
import com.company.migrator.datasource.DynamicDataSourceManager;
import com.company.migrator.dto.dsl.MappingJobDsl;
import com.company.migrator.engine.BatchOrchestrator;
import com.company.migrator.engine.IdMapStore;
import com.company.migrator.engine.SequenceBlockAllocator;
import com.company.migrator.engine.SourceSqlBuilder;
import com.company.migrator.engine.TargetLookupCache;
import com.company.migrator.engine.TransformEngine;
import com.company.migrator.entity.MigDatasource;
import com.company.migrator.entity.MigDirtyRecord;
import com.company.migrator.entity.MigExecBatch;
import com.company.migrator.entity.MigMappingJob;
import com.company.migrator.entity.MigProject;
import com.company.migrator.mapper.MigDirtyRecordMapper;
import com.company.migrator.mapper.MigExecBatchMapper;
import com.company.migrator.mapper.MigMappingJobMapper;
import com.company.migrator.spi.DbDialect;
import com.company.migrator.spi.DialectRegistry;
import com.company.migrator.spi.MetadataInspector;
import com.company.migrator.spi.SqlQuoter;
import com.company.migrator.spi.TypeMapper;
import com.company.migrator.spi.impl.generic.GenericTypeMapper;
import com.company.migrator.spi.model.CanonicalType;
import com.company.migrator.spi.model.ColumnMeta;
import com.company.migrator.spi.model.ConvertOptions;
import com.company.migrator.spi.model.RowData;
import com.company.migrator.spi.model.RowSchema;
import com.company.migrator.spi.model.SequenceMeta;
import com.company.migrator.spi.model.TableMeta;
import com.company.migrator.spi.model.TableSummary;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Time;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import lombok.Data;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Row-Level X-Ray Tracer: millisecond O(1) point-lookup diagnostics across source DB,
 * zero-side-effect step-by-step TransformEngine replay, target DB actual row diff,
 * MapDB IdMap bidirectional resolution, and historical dirty record correlation.
 */
@Service
public class RowXRayService {
    private static final Logger log = LoggerFactory.getLogger(RowXRayService.class);

    private static final int POINT_QUERY_TIMEOUT_SEC = 8;
    private static final int POINT_QUERY_MAX_ROWS = 5;
    private static final int IDMAP_REVERSE_SCAN_LIMIT = 200_000;
    private static final int MAX_DIRTY_HISTORY = 10;
    private static final int MAX_RECENT_BATCHES = 10;
    private static final int MAX_PROJECT_BATCH_IDS_FOR_DIRTY = 100;
    private static final long MOCK_SEQ_SEED = 900_000_001L;

    private static final DateTimeFormatter DEFAULT_DT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);
    private static final Pattern SAFE_IDENT = Pattern.compile("^[A-Za-z_][A-Za-z0-9_$]*$");
    private static final Pattern FORBIDDEN_SQL = Pattern.compile(
            "(?is)\\b(INSERT|UPDATE|DELETE|DROP|ALTER|TRUNCATE|GRANT|REVOKE|MERGE|EXEC|CALL|CREATE)\\b|\\bFOR\\s+UPDATE\\b|\\bSELECT\\b[\\s\\S]*?\\bINTO\\b");
    private static final Pattern PARAM_FUNC = Pattern.compile("^([A-Z0-9_]+)\\((.*)\\)$");
    private static final Pattern SEQ_NEXT_PATTERN = Pattern.compile("\\bseqNext\\s*\\(");
    private static final Pattern SNOWFLAKE_PATTERN = Pattern.compile("\\bsnowflake\\s*\\(");
    private static final Pattern UUID_PATTERN = Pattern.compile("\\buuid(?:32)?\\s*\\(");
    private static final Pattern NOW_PATTERN = Pattern.compile("\\bnow\\s*\\(");
    private static final Pattern CTX_VAR_REF_PATTERN = Pattern.compile("^\\$ctx\\.([A-Za-z0-9_]+)$");
    private static final Pattern PG_DEFAULT_CAST_PATTERN = Pattern.compile("::[A-Za-z0-9_\\s\"()\\[\\]]+$");
    private static final Pattern NUMERIC_DEFAULT_PATTERN = Pattern.compile("^[+-]?\\d+(?:\\.\\d+)?$");

    private final ProjectService projectService;
    private final DatasourceService datasourceService;
    private final MetadataService metadataService;
    private final DictService dictService;
    private final BatchOrchestrator batchOrchestrator;
    private final DynamicDataSourceManager dsManager;
    private final DialectRegistry dialectRegistry;
    private final MigMappingJobMapper mappingJobMapper;
    private final MigExecBatchMapper batchMapper;
    private final MigDirtyRecordMapper dirtyRecordMapper;
    private final ObjectMapper objectMapper;
    private final TransformEngine transformEngine = new TransformEngine(new SnowflakeIdGenerator(7L));

    public RowXRayService(ProjectService projectService,
                          DatasourceService datasourceService,
                          MetadataService metadataService,
                          DictService dictService,
                          BatchOrchestrator batchOrchestrator,
                          DynamicDataSourceManager dsManager,
                          DialectRegistry dialectRegistry,
                          MigMappingJobMapper mappingJobMapper,
                          MigExecBatchMapper batchMapper,
                          MigDirtyRecordMapper dirtyRecordMapper,
                          ObjectMapper objectMapper) {
        this.projectService = projectService;
        this.datasourceService = datasourceService;
        this.metadataService = metadataService;
        this.dictService = dictService;
        this.batchOrchestrator = batchOrchestrator;
        this.dsManager = dsManager;
        this.dialectRegistry = dialectRegistry;
        this.mappingJobMapper = mappingJobMapper;
        this.batchMapper = batchMapper;
        this.dirtyRecordMapper = dirtyRecordMapper;
        this.objectMapper = objectMapper;
    }

    /**
     * Quickly returns all traceable mapping targets and recent batches for a project without full DB scans.
     */
    public XRayTargetsResult listTargets(Long projectId) {
        MigProject project = projectService.getById(projectId);
        List<MigMappingJob> jobs = mappingJobMapper.selectList(
                new LambdaQueryWrapper<MigMappingJob>()
                        .select(MigMappingJob::getId, MigMappingJob::getProjectId,
                                MigMappingJob::getJobCode, MigMappingJob::getJobName,
                                MigMappingJob::getEnabled, MigMappingJob::getDslJson)
                        .eq(MigMappingJob::getProjectId, projectId)
                        .orderByAsc(MigMappingJob::getId));

        List<XRayTargetOption> targets = new ArrayList<XRayTargetOption>();
        for (MigMappingJob job : jobs) {
            if (job == null || job.getDslJson() == null || job.getDslJson().trim().isEmpty()) {
                continue;
            }
            MappingJobDsl dsl = parseDslQuietly(job.getDslJson());
            if (dsl == null || dsl.getTargets() == null || dsl.getTargets().isEmpty()) {
                continue;
            }
            MappingJobDsl.SourceSpec src = dsl.getSource();
            String srcMode = src != null && src.getMode() != null ? src.getMode().toUpperCase(Locale.ROOT) : "SINGLE";
            String srcSchema = project.getSourceSchema();
            String srcTable = null;
            String srcAlias = "t0";
            List<String> srcPks = new ArrayList<String>();
            if (src != null && src.getBaseTable() != null) {
                srcSchema = resolveSchema(src.getBaseTable().getSchema(), project.getSourceSchema());
                srcTable = src.getBaseTable().getTable();
                if (src.getBaseTable().getAlias() != null && !src.getBaseTable().getAlias().trim().isEmpty()) {
                    srcAlias = src.getBaseTable().getAlias().trim();
                }
                if (src.getBaseTable().getPkColumns() != null && !src.getBaseTable().getPkColumns().isEmpty()) {
                    srcPks.addAll(src.getBaseTable().getPkColumns());
                }
            }
            if (srcPks.isEmpty() && src != null && src.getSplitConfig() != null
                    && src.getSplitConfig().getSplitColumn() != null
                    && !src.getSplitConfig().getSplitColumn().trim().isEmpty()) {
                srcPks.add(src.getSplitConfig().getSplitColumn().trim());
            }

            boolean idMapEnabled = dsl.getIdMappingOutput() != null && dsl.getIdMappingOutput().isEnabled();
            String idMapDomain = idMapEnabled ? dsl.getIdMappingOutput().getDomain() : null;

            for (MappingJobDsl.TargetTableSpec ts : dsl.getTargets()) {
                if (ts == null || ts.getTable() == null || ts.getTable().trim().isEmpty()) {
                    continue;
                }
                XRayTargetOption opt = new XRayTargetOption();
                opt.setJobId(job.getId());
                opt.setJobCode(job.getJobCode());
                opt.setJobName(job.getJobName());
                opt.setEnabled(job.getEnabled() != null && job.getEnabled().intValue() == 1);
                opt.setSourceMode(srcMode);
                opt.setSourceSchema(srcSchema);
                opt.setSourceTable(srcTable);
                opt.setSourceAlias(srcAlias);
                opt.setSourcePkColumns(new ArrayList<String>(srcPks));
                opt.setTargetId(ts.getTargetId() != null ? ts.getTargetId() : ts.getTable());
                opt.setTargetSchema(resolveSchema(ts.getSchema(), project.getTargetSchema()));
                opt.setTargetTable(ts.getTable());
                String pkMode = ts.getPkStrategy() != null && ts.getPkStrategy().getMode() != null
                        ? ts.getPkStrategy().getMode() : "KEEP_SOURCE";
                String tgtPk = ts.getPkStrategy() != null && ts.getPkStrategy().getPkColumn() != null
                        && !ts.getPkStrategy().getPkColumn().trim().isEmpty()
                        ? ts.getPkStrategy().getPkColumn().trim() : null;
                opt.setPkStrategyMode(pkMode);
                opt.setTargetPkColumn(tgtPk);
                opt.setIdMappingEnabled(idMapEnabled);
                opt.setIdMappingDomain(idMapDomain);
                String rc = ts.getRouteCondition();
                boolean hasRc = rc != null && !rc.trim().isEmpty() && !"true".equalsIgnoreCase(rc.trim());
                opt.setHasRouteCondition(hasRc);
                opt.setRouteCondition(hasRc ? rc.trim() : null);
                opt.setRowExplodeEnabled(ts.getRowExplode() != null && ts.getRowExplode().isEnabled());
                opt.setFieldCount(MappingJobDsl.effectiveFieldMappings(ts).size());
                targets.add(opt);
            }
        }

        Page<MigExecBatch> batchPage = new Page<MigExecBatch>(1, MAX_RECENT_BATCHES, false);
        List<MigExecBatch> batches = batchMapper.selectPage(batchPage,
                new LambdaQueryWrapper<MigExecBatch>()
                        .select(MigExecBatch::getId, MigExecBatch::getBatchNo, MigExecBatch::getStatus,
                                MigExecBatch::getTotalRead, MigExecBatch::getTotalWrite, MigExecBatch::getTotalDirty,
                                MigExecBatch::getStartTime, MigExecBatch::getEndTime)
                        .eq(MigExecBatch::getProjectId, projectId)
                        .orderByDesc(MigExecBatch::getCreatedAt)).getRecords();

        List<BatchSummaryItem> recentBatches = new ArrayList<BatchSummaryItem>();
        for (MigExecBatch b : batches) {
            BatchSummaryItem bi = new BatchSummaryItem();
            bi.setBatchId(b.getId());
            bi.setBatchNo(b.getBatchNo());
            bi.setStatus(b.getStatus());
            bi.setTotalRead(b.getTotalRead());
            bi.setTotalWrite(b.getTotalWrite());
            bi.setTotalDirty(b.getTotalDirty());
            bi.setStartTime(b.getStartTime() != null ? b.getStartTime().toString() : null);
            bi.setEndTime(b.getEndTime() != null ? b.getEndTime().toString() : null);
            recentBatches.add(bi);
        }

        List<String> idMapDomains = batchOrchestrator.withProjectIdMapIfExists(projectId,
                new java.util.function.Function<IdMapStore, List<String>>() {
                    @Override
                    public List<String> apply(IdMapStore store) {
                        return store != null ? store.listDomains() : Collections.<String>emptyList();
                    }
                });

        XRayTargetsResult result = new XRayTargetsResult();
        result.setProjectId(projectId);
        result.setProjectName(project.getName());
        result.setSourceSchema(project.getSourceSchema());
        result.setTargetSchema(project.getTargetSchema());
        result.setIdMapAvailable(idMapDomains != null && !idMapDomains.isEmpty());
        result.setIdMapDomains(idMapDomains != null ? idMapDomains : Collections.<String>emptyList());
        result.setTargets(targets);
        result.setRecentBatches(recentBatches);
        return result;
    }

    /**
     * Executes an O(1) point-lookup Row X-Ray trace across source DB, TransformEngine step replay,
     * target DB actual row diff, IdMap resolution, and historical dirty records.
     */
    public RowXRayResult trace(Long projectId, TraceRequest req) {
        final long startNanos = System.nanoTime();
        if (req == null || req.getPkValue() == null || req.getPkValue().trim().isEmpty()) {
            throw new BizException(ErrorCode.INVALID_PARAM, "主键值 (pkValue) 不能为空");
        }
        final String pkValue = req.getPkValue().trim();
        final String lookupBy = (req.getLookupBy() != null && "TARGET_PK".equalsIgnoreCase(req.getLookupBy().trim()))
                ? "TARGET_PK" : "SOURCE_PK";

        final MigProject project = projectService.getById(projectId);
        final MigDatasource sourceDs = datasourceService.getEntityRaw(project.getSourceDsId());
        final MigDatasource targetDs = datasourceService.getEntityRaw(project.getTargetDsId());
        final DbDialect srcDialect = dialectRegistry.get(sourceDs.getDbType());
        final DbDialect tgtDialect = dialectRegistry.get(targetDs.getDbType());

        final ResolvedJobTarget resolved = resolveJobAndTarget(projectId, req.getJobId(), req.getTargetTable());
        final MigMappingJob job = resolved.job;
        final MappingJobDsl dsl = resolved.dsl;
        final MappingJobDsl.TargetTableSpec targetSpec = resolved.targetSpec;

        final String targetSchema = resolveSchema(targetSpec.getSchema(), project.getTargetSchema());
        final TableMeta targetMeta = inspectTableQuietly(targetDs.getId(), targetSchema, targetSpec.getTable());
        final MappingJobDsl.SourceSpec sourceSpec = dsl.getSource();
        final String sourceMode = sourceSpec != null && sourceSpec.getMode() != null
                ? sourceSpec.getMode().trim().toUpperCase(Locale.ROOT) : "SINGLE";

        String sourceSchema = project.getSourceSchema();
        String sourceTable = null;
        String sourceAlias = "t0";
        TableMeta baseSourceMeta = null;
        if (sourceSpec != null && sourceSpec.getBaseTable() != null) {
            sourceSchema = resolveSchema(sourceSpec.getBaseTable().getSchema(), project.getSourceSchema());
            sourceTable = sourceSpec.getBaseTable().getTable();
            if (sourceSpec.getBaseTable().getAlias() != null && !sourceSpec.getBaseTable().getAlias().trim().isEmpty()) {
                sourceAlias = sanitizeAlias(sourceSpec.getBaseTable().getAlias());
            }
            if (sourceTable != null && !sourceTable.trim().isEmpty()) {
                baseSourceMeta = inspectTableQuietly(sourceDs.getId(), sourceSchema, sourceTable);
            }
        }

        final String resolvedSourcePkCol = resolveSourcePkColumn(
                "SOURCE_PK".equals(lookupBy) ? req.getPkColumn() : null, sourceSpec, baseSourceMeta);
        final String resolvedTargetPkCol = resolveTargetPkColumn(
                "TARGET_PK".equals(lookupBy) ? req.getPkColumn() : null, targetSpec, targetMeta);

        final String finalSourceSchema = sourceSchema;
        final String finalSourceTable = sourceTable;
        final String finalSourceAlias = sourceAlias;
        final TableMeta finalBaseSourceMeta = baseSourceMeta;

        RowXRayResult result = batchOrchestrator.withProjectIdMapIfExists(projectId,
                new java.util.function.Function<IdMapStore, RowXRayResult>() {
                    @Override
                    public RowXRayResult apply(IdMapStore idMapStore) {
                        return executeTraceWithIdMap(
                                project, sourceDs, targetDs, srcDialect, tgtDialect,
                                job, dsl, targetSpec, targetSchema, targetMeta,
                                sourceMode, finalSourceSchema, finalSourceTable, finalSourceAlias, finalBaseSourceMeta,
                                resolvedSourcePkCol, resolvedTargetPkCol, lookupBy, pkValue, idMapStore);
                    }
                });

        // Step 4: Correlate historical dirty records (outside IdMap lock)
        String dirtyLookupPk = result.getSourcePkValue() != null
                ? result.getSourcePkValue()
                : ("SOURCE_PK".equals(lookupBy) ? pkValue : null);
        if (dirtyLookupPk != null && !dirtyLookupPk.trim().isEmpty()) {
            List<DirtyHistoryItem> dirtyHistory = loadDirtyHistory(projectId, targetSpec.getTable(), dirtyLookupPk.trim());
            result.setDirtyRecords(dirtyHistory);
            if (result.getSummary() != null) {
                result.getSummary().setDirtyHistoryCount(dirtyHistory.size());
            }
        }

        long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
        result.setElapsedMs(elapsedMs);
        return result;
    }

    private RowXRayResult executeTraceWithIdMap(
            MigProject project,
            MigDatasource sourceDs,
            MigDatasource targetDs,
            DbDialect srcDialect,
            DbDialect tgtDialect,
            MigMappingJob job,
            MappingJobDsl dsl,
            MappingJobDsl.TargetTableSpec targetSpec,
            String targetSchema,
            TableMeta targetMeta,
            String sourceMode,
            String sourceSchema,
            String sourceTable,
            String sourceAlias,
            TableMeta baseSourceMeta,
            String sourcePkCol,
            String targetPkCol,
            String lookupBy,
            String pkValue,
            IdMapStore idMapStore) {

        RowXRayResult res = new RowXRayResult();
        res.setProjectId(project.getId());
        res.setJobId(job.getId());
        res.setJobCode(job.getJobCode());
        res.setJobName(job.getJobName());
        res.setLookupBy(lookupBy);
        res.setLookupPkValue(pkValue);
        res.setSourceMode(sourceMode);
        res.setSourceSchema(sourceSchema);
        res.setSourceTable(sourceTable);
        res.setSourcePkCol(sourcePkCol);
        res.setTargetId(targetSpec.getTargetId() != null ? targetSpec.getTargetId() : targetSpec.getTable());
        res.setTargetSchema(targetSchema);
        res.setTargetTable(targetSpec.getTable());
        res.setTargetPkCol(targetPkCol);
        String pkMode = targetSpec.getPkStrategy() != null && targetSpec.getPkStrategy().getMode() != null
                ? targetSpec.getPkStrategy().getMode() : "KEEP_SOURCE";
        res.setPkStrategyMode(pkMode);

        MappingJobDsl.SourceSpec srcSpec = dsl.getSource();
        if (srcSpec != null && srcSpec.getWhereClause() != null && !srcSpec.getWhereClause().trim().isEmpty()) {
            res.setSourceWhereClause(srcSpec.getWhereClause().trim());
        }
        String rc = targetSpec.getRouteCondition();
        boolean hasRouteCond = rc != null && !rc.trim().isEmpty() && !"true".equalsIgnoreCase(rc.trim());
        res.setRouteCondition(hasRouteCond ? rc.trim() : null);

        MappingJobDsl.IdMappingOutputSpec idOut = dsl.getIdMappingOutput();
        IdMappingTrace idTrace = new IdMappingTrace();
        idTrace.setEnabled(idOut != null && idOut.isEnabled());
        idTrace.setDomain(idTrace.isEnabled() ? idOut.getDomain() : null);
        idTrace.setStoreAvailable(idMapStore != null);
        res.setIdMapping(idTrace);

        String resolvedSourcePk = null;
        String resolvedTargetPk = null;
        SourceQueryOutcome sourceOutcome = null;
        List<Map<String, Object>> actualTargetRows = Collections.emptyList();

        // Step 1: Bidirectional O(1) point-lookup
        if ("SOURCE_PK".equals(lookupBy)) {
            resolvedSourcePk = pkValue;
            res.setSourcePkValue(resolvedSourcePk);
            res.setPkResolutionMode("DIRECT_SOURCE_PK");
            sourceOutcome = fetchSourceRowByPk(
                    project, sourceDs, srcDialect, dsl, sourceMode, sourceSchema, sourceTable,
                    sourceAlias, baseSourceMeta, sourcePkCol, resolvedSourcePk, res.getWarnings());
            if (sourceOutcome.row != null) {
                res.setSourceFound(true);
                res.setSourceWhereFiltered(sourceOutcome.filteredByWhereClause);
                res.setSourceRow(sourceOutcome.rowMap);
                Object exactSrcPkVal = extractValueIgnoreCase(sourceOutcome.row, sourceOutcome.schema, sourcePkCol);
                if (exactSrcPkVal != null) {
                    resolvedSourcePk = stringifyScalar(exactSrcPkVal);
                    res.setSourcePkValue(resolvedSourcePk);
                }
            }
            // Forward IdMap lookup
            if (idTrace.isEnabled() && idMapStore != null) {
                String oldKeyForLookup = resolveIdMapOldKey(idOut, sourceOutcome, resolvedSourcePk);
                idTrace.setOldKey(oldKeyForLookup);
                if (oldKeyForLookup != null) {
                    Object mappedNew = idMapStore.getValue(idOut.getDomain(), oldKeyForLookup);
                    if (mappedNew != null) {
                        idTrace.setNewKey(stringifyScalar(mappedNew));
                        idTrace.setHit(true);
                    }
                }
            }
        } else {
            // TARGET_PK reverse lookup
            resolvedTargetPk = pkValue;
            res.setTargetPkValue(resolvedTargetPk);
            actualTargetRows = fetchTargetRowsByColumn(
                    targetDs, tgtDialect, targetSchema, targetSpec.getTable(), targetMeta, targetPkCol, resolvedTargetPk, res.getWarnings());
            Map<String, Object> primaryTargetRow = actualTargetRows.isEmpty() ? null : actualTargetRows.get(0);
            if (primaryTargetRow != null) {
                res.setTargetFound(true);
                res.setTargetRow(primaryTargetRow);
                res.setExtraTargetRowsCount(Math.max(0, actualTargetRows.size() - 1));
            }

            ReversePkResolution rev = reverseResolveSourcePk(
                    dsl, targetSpec, sourcePkCol, targetPkCol, resolvedTargetPk, primaryTargetRow, idMapStore, idTrace);
            resolvedSourcePk = rev.sourcePk;
            res.setSourcePkValue(resolvedSourcePk);
            res.setPkResolutionMode(rev.mode);
            if (rev.note != null) {
                res.getWarnings().add(rev.note);
            }

            if (resolvedSourcePk != null && !resolvedSourcePk.trim().isEmpty()) {
                sourceOutcome = fetchSourceRowByPk(
                        project, sourceDs, srcDialect, dsl, sourceMode, sourceSchema, sourceTable,
                        sourceAlias, baseSourceMeta, sourcePkCol, resolvedSourcePk, res.getWarnings());
                if (sourceOutcome.row != null) {
                    res.setSourceFound(true);
                    res.setSourceWhereFiltered(sourceOutcome.filteredByWhereClause);
                    res.setSourceRow(sourceOutcome.rowMap);
                }
            }
        }

        // Load cached project dicts and lazy TargetLookupCache / SourceLookupCache
        Map<String, Map<String, String>> dicts = dictService.loadProjectDicts(project.getId());
        TargetLookupCache targetLookup = dslUsesDbLookup(dsl)
                ? new TargetLookupCache(dsManager, targetDs, tgtDialect, project.getTargetSchema(), "targetSql/targetRow")
                : null;
        TargetLookupCache sourceLookup = dslUsesSourceLookup(dsl)
                ? new TargetLookupCache(dsManager, sourceDs, srcDialect, project.getSourceSchema(), "sourceSql/sourceRow")
                : null;

        // Build target column meta map
        Map<String, ColumnMeta> targetColMetaMap = new HashMap<String, ColumnMeta>();
        if (targetMeta != null && targetMeta.getColumns() != null) {
            for (ColumnMeta cm : targetMeta.getColumns()) {
                targetColMetaMap.put(cm.getName().toLowerCase(Locale.ROOT), cm);
            }
        }

        // Step 2: Zero-side-effect step-by-step replay (if source row found)
        Map<String, Object> resolvedCtxVars = new LinkedHashMap<String, Object>();
        Set<String> dynamicCtxVarNames = new LinkedHashSet<String>();
        boolean routeMatched = true;
        List<FieldTraceInternal> tracedFields = new ArrayList<FieldTraceInternal>();
        boolean explodeEnabled = targetSpec.getRowExplode() != null && targetSpec.getRowExplode().isEnabled();

        if (sourceOutcome != null && sourceOutcome.row != null) {
            SequenceBlockAllocator mockSeq = new SequenceBlockAllocator();
            mockSeq.initTableCursor(targetSpec.getTable(), MOCK_SEQ_SEED);
            if (dsl.getTargets() != null) {
                for (MappingJobDsl.TargetTableSpec ts : dsl.getTargets()) {
                    if (ts != null && ts.getTable() != null) {
                        mockSeq.initTableCursor(ts.getTable(), MOCK_SEQ_SEED);
                    }
                }
            }

            Map<String, Object> env = buildAviatorEnv(
                    sourceOutcome.row, sourceOutcome.schema,
                    mockSeq.newShardSequenceView(), dicts, idMapStore, targetLookup, sourceLookup);

            // Evaluate contextVars, substituting persisted IdMap newKey when available
            String idMapCtxVarName = extractCtxVarName(idOut != null && idOut.isEnabled() ? idOut.getNewKeyExpr() : null);
            Object persistedNewId = parseNumericIfPossible(idTrace.getNewKey());
            if (persistedNewId == null && "TARGET_PK".equals(lookupBy) && idMapCtxVarName != null) {
                // If target PK column maps to $ctx.<idMapCtxVarName>, use actual target PK as the known context var
                MappingJobDsl.FieldMappingSpec pkFm = findFieldMapping(targetSpec, targetPkCol);
                if (pkFm != null && "EXPR".equalsIgnoreCase(pkFm.getMode())
                        && idMapCtxVarName.equals(extractCtxVarName(pkFm.getExpr()))) {
                    persistedNewId = parseNumericIfPossible(resolvedTargetPk);
                }
            }

            Map<String, Object> ctxMap = new LinkedHashMap<String, Object>();
            env.put("$ctx", ctxMap);
            if (dsl.getContextVars() != null) {
                for (MappingJobDsl.ContextVarSpec cv : dsl.getContextVars()) {
                    if (cv == null || cv.getName() == null || cv.getName().trim().isEmpty()) {
                        continue;
                    }
                    String name = cv.getName().trim();
                    String expr = cv.getExpr() != null ? cv.getExpr().trim() : "";
                    if (name.equals(idMapCtxVarName) && persistedNewId != null) {
                        ctxMap.put(name, persistedNewId);
                        resolvedCtxVars.put(name, persistedNewId);
                        continue;
                    }
                    String dynKind = detectDynamicExprKind(expr);
                    if (dynKind != null) {
                        dynamicCtxVarNames.add(name);
                    }
                    try {
                        Object val = transformEngine.evalExpr(expr, env);
                        ctxMap.put(name, val);
                        resolvedCtxVars.put(name, dynKind != null ? "<运行时动态生成: " + expr + ">" : val);
                    } catch (Exception ex) {
                        ctxMap.put(name, null);
                        resolvedCtxVars.put(name, "<求值失败: " + ex.getMessage() + ">");
                    }
                }
            }
            res.setContextVars(resolvedCtxVars);

            // Route condition evaluation
            if (hasRouteCond) {
                try {
                    Object condVal = transformEngine.evalExpr(rc.trim(), env);
                    routeMatched = isTruthyValue(condVal);
                } catch (Exception ex) {
                    routeMatched = false;
                    res.getWarnings().add("路由条件求值异常 [" + rc.trim() + "]: " + ex.getMessage());
                }
            }
            res.setRouteMatched(routeMatched);

            // Handle row explode if enabled
            ExplodedChoice chosenExplode = null;
            if (explodeEnabled) {
                List<ExplodedChoice> items = resolveExplodedChoices(targetSpec.getRowExplode(), sourceOutcome.row, sourceOutcome.schema);
                res.setExplodedCount(items.size());
                if (items.isEmpty()) {
                    routeMatched = false;
                    res.setRouteMatched(false);
                } else {
                    chosenExplode = items.get(0);
                    if ("TARGET_PK".equals(lookupBy) && !actualTargetRows.isEmpty()) {
                        chosenExplode = matchExplodeItemToTargetRow(items, targetSpec, actualTargetRows.get(0), env);
                    }
                    String alias = targetSpec.getRowExplode().getItemAlias();
                    String itemAlias = (alias != null && !alias.trim().isEmpty()) ? alias.trim() : "item";
                    env.put(itemAlias, chosenExplode.value);
                    env.put("$explodeIdx", Integer.valueOf(chosenExplode.index));
                    if (chosenExplode.sourceCol != null) {
                        env.put("$explodeCol", chosenExplode.sourceCol);
                    }
                }
            }

            // Step-by-step trace every effective FieldMappingSpec
            boolean stripNul = dsl.getRuntimePolicy() == null || dsl.getRuntimePolicy().isStripNul();
            for (MappingJobDsl.FieldMappingSpec fm : MappingJobDsl.effectiveFieldMappings(targetSpec)) {
                ColumnMeta targetCm = targetColMetaMap.get(fm.getTargetCol().trim().toLowerCase(Locale.ROOT));
                FieldTraceInternal fti = traceSingleField(
                        fm, sourceOutcome.row, sourceOutcome.schema, env, dicts,
                        targetCm, tgtDialect.typeMapper(), stripNul, dynamicCtxVarNames, idTrace, idMapCtxVarName);
                tracedFields.add(fti);
            }

            // If lookupBy == SOURCE_PK, now resolve and fetch actual target row(s)
            if ("SOURCE_PK".equals(lookupBy)) {
                TargetLookupPlan plan = determineTargetLookupPlan(
                        targetSpec, targetPkCol, idTrace, idMapCtxVarName, tracedFields, sourcePkCol, resolvedSourcePk);
                if (plan != null && plan.lookupValue != null) {
                    actualTargetRows = fetchTargetRowsByColumn(
                            targetDs, tgtDialect, targetSchema, targetSpec.getTable(), targetMeta, plan.lookupCol, plan.lookupValue, res.getWarnings());
                    if (!actualTargetRows.isEmpty()) {
                        Map<String, Object> primaryTargetRow = actualTargetRows.get(0);
                        res.setTargetFound(true);
                        res.setTargetRow(primaryTargetRow);
                        res.setExtraTargetRowsCount(Math.max(0, actualTargetRows.size() - 1));
                        Object actualPkVal = getMapValueIgnoreCase(primaryTargetRow, targetPkCol);
                        resolvedTargetPk = actualPkVal != null ? stringifyScalar(actualPkVal) : plan.lookupValue;
                        res.setTargetPkValue(resolvedTargetPk);
                        if (!plan.lookupCol.equalsIgnoreCase(targetPkCol)) {
                            res.setPkResolutionMode("TARGET_FK_" + plan.lookupCol.toUpperCase(Locale.ROOT));
                        } else if (idTrace.isHit()) {
                            res.setPkResolutionMode("ID_MAP_FORWARD");
                        }
                    } else {
                        res.setTargetPkValue(plan.lookupCol.equalsIgnoreCase(targetPkCol) ? plan.lookupValue : null);
                    }
                }
            }
        } else {
            // Source row not found: still emit target field skeleton so UI shows actual target values cleanly
            res.setRouteMatched(false);
            for (MappingJobDsl.FieldMappingSpec fm : MappingJobDsl.effectiveFieldMappings(targetSpec)) {
                String tgtColName = fm.getTargetCol().trim();
                ColumnMeta targetCm = targetColMetaMap.get(tgtColName.toLowerCase(Locale.ROOT));
                FieldTraceInternal fti = new FieldTraceInternal();
                fti.item = new FieldTraceItem();
                fti.item.setTargetCol(tgtColName);
                fti.item.setTargetType(formatColType(targetCm));
                fti.item.setMode(normalizeMode(fm.getMode()));
                fti.item.setSourceCol(fm.getSourceCol());
                fti.item.setDictCode(fm.getDictCode());
                fti.item.setExpr(fm.getExpr());
                fti.item.setConstVal(fm.getConstVal());
                fti.item.setDefaultVal(fm.getDefaultVal());
                tracedFields.add(fti);
            }
        }

        // Step 3: Compare expected vs actual target row field-by-field
        Map<String, Object> actualRow = res.isTargetFound() ? res.getTargetRow() : null;
        int matchCount = 0;
        int mismatchCount = 0;
        int evalErrorCount = 0;
        int dynamicCount = 0;
        int missingCount = 0;
        int truncatedCount = 0;

        List<FieldTraceItem> finalFields = new ArrayList<FieldTraceItem>(tracedFields.size());
        for (FieldTraceInternal fti : tracedFields) {
            FieldTraceItem item = fti.item;
            ColumnMeta targetCm = targetColMetaMap.get(item.getTargetCol().toLowerCase(Locale.ROOT));
            Object actualRaw = actualRow != null ? getMapValueIgnoreCase(actualRow, item.getTargetCol()) : null;
            item.setActualValue(actualRow != null ? formatDisplayValue(actualRaw) : null);

            if (item.isTruncated()) {
                truncatedCount++;
            }
            if (item.getEvalError() != null) {
                evalErrorCount++;
            }

            if (!res.isSourceFound()) {
                item.setStatus("SOURCE_MISSING");
                item.setDiffNote("老库未找到对应主键记录");
                missingCount++;
            } else if (!res.isTargetFound()) {
                if (item.getEvalError() != null) {
                    item.setStatus("MISMATCH");
                    item.setDiffNote("变换校验异常: " + item.getEvalError());
                    mismatchCount++;
                } else if (fti.dynamicValue) {
                    item.setStatus("DYNAMIC_SEQ");
                    dynamicCount++;
                } else {
                    item.setStatus("TARGET_MISSING");
                    item.setDiffNote(res.isSourceWhereFiltered()
                            ? "源记录被任务 WHERE 条件过滤"
                            : (!res.isRouteMatched() ? "源记录未命中目标路由条件" : "目标库未找到对应落盘记录"));
                    missingCount++;
                }
            } else if (fti.dynamicValue) {
                item.setStatus("DYNAMIC_SEQ");
                if (item.getDiffNote() == null) {
                    item.setDiffNote("运行时动态生成值（序列/雪花/UUID/当前时间），已落盘值为 " + formatDisplayValue(actualRaw));
                }
                dynamicCount++;
            } else if (item.getEvalError() != null) {
                item.setStatus("MISMATCH");
                item.setDiffNote("变换校验异常: " + item.getEvalError());
                mismatchCount++;
            } else {
                boolean eq = valuesNormalizedEqual(fti.expectedRaw, actualRaw, targetCm);
                if (eq) {
                    item.setStatus("MATCH");
                    matchCount++;
                } else {
                    item.setStatus("MISMATCH");
                    item.setDiffNote("理论写入值 [" + formatDisplayValue(fti.expectedRaw)
                            + "] 与目标实存值 [" + formatDisplayValue(actualRaw) + "] 不一致");
                    mismatchCount++;
                }
            }
            finalFields.add(item);
        }
        res.setFields(finalFields);

        // Compute overall status
        TraceSummary summary = new TraceSummary();
        summary.setTotalFields(finalFields.size());
        summary.setMatchCount(matchCount);
        summary.setMismatchCount(mismatchCount);
        summary.setEvalErrorCount(evalErrorCount);
        summary.setDynamicCount(dynamicCount);
        summary.setMissingCount(missingCount);
        summary.setTruncatedCount(truncatedCount);
        res.setSummary(summary);

        if (!res.isSourceFound() && !res.isTargetFound()) {
            res.setOverallStatus("BOTH_MISSING");
        } else if (!res.isSourceFound()) {
            res.setOverallStatus("SOURCE_MISSING");
        } else if (!res.isTargetFound()) {
            if (res.isSourceWhereFiltered() || !res.isRouteMatched()) {
                res.setOverallStatus("ROUTE_SKIPPED");
            } else {
                res.setOverallStatus("TARGET_MISSING");
            }
        } else if (mismatchCount > 0) {
            res.setOverallStatus("MISMATCH");
        } else {
            res.setOverallStatus("MATCH");
        }

        return res;
    }

    private FieldTraceInternal traceSingleField(
            MappingJobDsl.FieldMappingSpec fm,
            RowData row,
            RowSchema schema,
            Map<String, Object> env,
            Map<String, Map<String, String>> dicts,
            ColumnMeta targetCm,
            TypeMapper targetTypeMapper,
            boolean stripNul,
            Set<String> dynamicCtxVarNames,
            IdMappingTrace idTrace,
            String idMapCtxVarName) {

        FieldTraceInternal out = new FieldTraceInternal();
        FieldTraceItem item = new FieldTraceItem();
        out.item = item;

        String mode = normalizeMode(fm.getMode());
        item.setTargetCol(fm.getTargetCol().trim());
        item.setTargetType(formatColType(targetCm));
        item.setMode(mode);
        item.setSourceCol(fm.getSourceCol());
        item.setDictCode(fm.getDictCode());
        item.setExpr(fm.getExpr());
        item.setConstVal(fm.getConstVal());
        item.setDefaultVal(fm.getDefaultVal());

        List<TransformStep> steps = new ArrayList<TransformStep>();
        Object val = null;

        if ("CONST".equals(mode)) {
            val = fm.getConstVal();
            item.setRawValue(fm.getConstVal());
            steps.add(new TransformStep("CONST", "常量赋值", null, formatDisplayValue(val), true));
        } else if ("EXPR".equals(mode)) {
            String expr = fm.getExpr() != null ? fm.getExpr().trim() : "";
            String ctxVarRef = extractCtxVarName(expr);
            if (ctxVarRef != null && ctxVarRef.equals(idMapCtxVarName) && idTrace != null && idTrace.isHit()) {
                val = parseNumericIfPossible(idTrace.getNewKey());
                item.setRawValue(idTrace.getOldKey());
                steps.add(new TransformStep("ID_MAP",
                        "命中 IdMap[" + idTrace.getDomain() + "] (" + idTrace.getOldKey() + " -> " + idTrace.getNewKey() + ")",
                        idTrace.getOldKey(), idTrace.getNewKey(), true));
            } else {
                String dynKind = detectDynamicExprKind(expr);
                if (dynKind == null && ctxVarRef != null && dynamicCtxVarNames.contains(ctxVarRef)) {
                    dynKind = "SEQ_NEXT";
                }
                if (dynKind != null) {
                    out.dynamicValue = true;
                    item.setDynamicKind(dynKind);
                    if ("SEQ_NEXT".equals(dynKind)) {
                        item.setExpectedValue("<运行时序列分配>");
                        item.setDiffNote("主键/字段采用运行时序列分配 (" + expr + ")，未在 IdMap 中记录独立映射");
                        steps.add(new TransformStep("DYNAMIC_SEQ", expr, null, "<运行时序列分配>", false));
                    } else {
                        try {
                            val = transformEngine.evalExpr(expr, env);
                        } catch (Exception ignored) {
                        }
                        item.setExpectedValue("<运行时动态生成: " + expr + ">");
                        item.setDiffNote("运行时动态函数 (" + expr + ")，每次执行值随时间/随机因子变化");
                        steps.add(new TransformStep(dynKind, expr, null, formatDisplayValue(val), true));
                    }
                    item.setTransformSteps(steps);
                    out.expectedRaw = val;
                    return out;
                }
                try {
                    val = transformEngine.evalExpr(expr, env);
                    steps.add(new TransformStep("EXPR", expr, null, formatDisplayValue(val), true));
                } catch (Exception ex) {
                    String err = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
                    item.setEvalError("表达式求值失败: " + err);
                    steps.add(new TransformStep("EXPR_ERROR", expr + " -> " + err, null, null, false));
                }
            }
        } else if ("DICT".equals(mode)) {
            Object srcRaw = getSourceVal(fm.getSourceCol(), row, schema);
            item.setRawValue(formatDisplayValue(srcRaw));
            String dictCode = fm.getDictCode();
            String srcStr = srcRaw != null ? String.valueOf(srcRaw) : null;
            boolean hit = false;
            String mapped = null;
            if (dictCode != null && srcStr != null && dicts != null) {
                Map<String, String> dictItems = dicts.get(dictCode);
                if (dictItems != null) {
                    if (dictItems.containsKey(srcStr)) {
                        mapped = dictItems.get(srcStr);
                        hit = true;
                    } else {
                        String trimmed = srcStr.trim();
                        if (!trimmed.equals(srcStr) && dictItems.containsKey(trimmed)) {
                            mapped = dictItems.get(trimmed);
                            hit = true;
                        }
                    }
                }
            }
            item.setDictHit(Boolean.valueOf(hit));
            if (hit) {
                val = mapped;
                steps.add(new TransformStep("DICT", "字典 [" + dictCode + "] 命中映射",
                        formatDisplayValue(srcRaw), formatDisplayValue(val), !safeStrEquals(srcRaw, val)));
            } else if (fm.getDefaultVal() != null && !fm.getDefaultVal().isEmpty()) {
                val = fm.getDefaultVal();
                item.setDictDefaultUsed(true);
                steps.add(new TransformStep("DICT_DEFAULT", "字典 [" + dictCode + "] 未命中，使用兜底值",
                        formatDisplayValue(srcRaw), formatDisplayValue(val), true));
            } else {
                val = null;
                steps.add(new TransformStep("DICT_MISS", "字典 [" + dictCode + "] 未命中且无兜底值",
                        formatDisplayValue(srcRaw), null, srcRaw != null));
            }
        } else {
            // DIRECT / TRANSFORM
            Object srcRaw = getSourceVal(fm.getSourceCol(), row, schema);
            item.setRawValue(formatDisplayValue(srcRaw));
            val = srcRaw;
        }

        // Default value fallback before transforms (matches TransformEngine.resolveCompiledField)
        boolean hasDefaultVal = fm.getDefaultVal() != null && !fm.getDefaultVal().isEmpty();
        if (val == null && hasDefaultVal && !"DICT".equals(mode)) {
            Object before = val;
            val = fm.getDefaultVal();
            steps.add(new TransformStep("DEFAULT_VAL", "空值回退字段默认值",
                    formatDisplayValue(before), formatDisplayValue(val), true));
        }

        // Automatic NUL stripping (matches runtimePolicy.stripNul)
        if (val instanceof String && stripNul) {
            String s = (String) val;
            if (s.indexOf('\0') >= 0) {
                String cleaned = s.replace("\0", "");
                steps.add(new TransformStep("STRIP_NUL(AUTO)", "自动剥离 \\0 异常空字符",
                        escapeVisibleControlChars(s), cleaned, true));
                val = cleaned;
            }
        }

        // Split transforms into normalOps and fallbackOps (exact parity with TransformEngine)
        List<String> normalOps = new ArrayList<String>();
        List<String> fallbackOps = new ArrayList<String>();
        if (fm.getTransforms() != null) {
            for (String tr : fm.getTransforms()) {
                if (tr == null || tr.trim().isEmpty()) {
                    continue;
                }
                String upper = tr.trim().toUpperCase(Locale.ROOT);
                if ("NULL_TO_DEFAULT".equals(upper) || "NULL_TO_SPACE".equals(upper)
                        || "NULL_TO_ZERO".equals(upper) || "NULL_TO_EMPTY".equals(upper)) {
                    fallbackOps.add(tr.trim());
                } else {
                    normalOps.add(tr.trim());
                }
            }
        }

        for (String opSpec : normalOps) {
            Object before = val;
            try {
                val = applyTransformOpStep(opSpec, val, targetCm, fm.getDefaultVal(), targetTypeMapper);
                boolean changed = !safeStrEquals(before, val);
                steps.add(new TransformStep(opSpec, changed ? "已清洗变换" : "无变化",
                        escapeVisibleControlChars(formatDisplayValue(before)),
                        escapeVisibleControlChars(formatDisplayValue(val)), changed));
            } catch (Exception ex) {
                item.setEvalError("清洗算子 [" + opSpec + "] 失败: " + ex.getMessage());
                steps.add(new TransformStep(opSpec, "执行失败: " + ex.getMessage(),
                        formatDisplayValue(before), null, false));
                break;
            }
        }

        // Re-apply defaultVal if normalOps turned value into null
        if (val == null && hasDefaultVal) {
            val = fm.getDefaultVal();
            steps.add(new TransformStep("DEFAULT_VAL", "清洗后为空，回退字段默认值", null, formatDisplayValue(val), true));
        }

        for (String opSpec : fallbackOps) {
            Object before = val;
            try {
                val = applyTransformOpStep(opSpec, val, targetCm, fm.getDefaultVal(), targetTypeMapper);
                boolean changed = !safeStrEquals(before, val);
                steps.add(new TransformStep(opSpec, changed ? "空值兜底生效" : "非空跳过",
                        formatDisplayValue(before), formatDisplayValue(val), changed));
            } catch (Exception ex) {
                item.setEvalError("兜底算子 [" + opSpec + "] 失败: " + ex.getMessage());
                steps.add(new TransformStep(opSpec, "执行失败: " + ex.getMessage(),
                        formatDisplayValue(before), null, false));
                break;
            }
        }

        // Target type conversion & length / NOT NULL checks
        if (item.getEvalError() == null && targetCm != null && targetTypeMapper != null) {
            ConvertOptions opt = new ConvertOptions();
            opt.setStripNul(stripNul);
            opt.setOnExceedLen(fm.getOnExceedLen());
            Object beforeConvert = val;
            String beforeStr = beforeConvert != null ? String.valueOf(beforeConvert) : null;
            try {
                val = targetTypeMapper.convertForTarget(val, targetCm, opt);
                if ("TRUNCATE".equalsIgnoreCase(fm.getOnExceedLen())
                        && beforeStr != null && val instanceof String
                        && ((String) val).length() < beforeStr.length()) {
                    item.setTruncated(true);
                    steps.add(new TransformStep("TRUNCATE",
                            "超长自动截断 (" + beforeStr.length() + " -> " + ((String) val).length() + ")",
                            beforeStr, (String) val, true));
                }
                if (val == null && !targetCm.isNullable() && !targetCm.isAutoIncrement()
                        && (targetCm.getDefaultValue() == null || targetCm.getDefaultValue().trim().isEmpty())) {
                    item.setEvalError("目标列 [" + targetCm.getName() + "] 为 NOT NULL，当前理论值为空");
                    steps.add(new TransformStep("NOT_NULL_CHECK", item.getEvalError(), null, null, false));
                }
            } catch (Exception ex) {
                item.setEvalError(ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName());
                steps.add(new TransformStep("TARGET_CONVERT_ERR", item.getEvalError(),
                        formatDisplayValue(beforeConvert), null, false));
            }
        }

        item.setTransformSteps(steps);
        item.setExpectedValue(formatDisplayValue(val));
        out.expectedRaw = val;
        return out;
    }

    private SourceQueryOutcome fetchSourceRowByPk(
            MigProject project,
            MigDatasource sourceDs,
            DbDialect srcDialect,
            MappingJobDsl dsl,
            String sourceMode,
            String sourceSchema,
            String sourceTable,
            String sourceAlias,
            TableMeta baseSourceMeta,
            String sourcePkCol,
            String pkValue,
            List<String> warnings) {

        SourceQueryOutcome outcome = new SourceQueryOutcome();
        if (sourcePkCol == null || sourcePkCol.trim().isEmpty()) {
            return outcome;
        }
        String safePkCol = sanitizeIdent(sourcePkCol);
        String safeSourceAlias = sanitizeAlias(sourceAlias);
        SqlQuoter quoter = srcDialect.sqlQuoter();
        ColumnMeta pkMeta = findColumnMeta(baseSourceMeta, safePkCol);
        String physicalPkCol = (pkMeta != null && pkMeta.getName() != null) ? pkMeta.getName() : safePkCol;
        Object boundPk = coercePkParam(pkValue, pkMeta);

        MetadataInspector cachedInspector = buildCachedInspector(sourceDs.getId(), srcDialect.metadataInspector());

        try (Connection conn = dsManager.getConnection(sourceDs)) {
            if ("SINGLE".equals(sourceMode) || "JOIN".equals(sourceMode)) {
                MappingJobDsl.SourceSpec origSrc = dsl.getSource();
                if (origSrc != null && origSrc.getJoins() != null) {
                    for (MappingJobDsl.JoinSpec js : origSrc.getJoins()) {
                        if (js != null && js.getAlias() != null && !js.getAlias().trim().isEmpty()) {
                            sanitizeAlias(js.getAlias());
                        }
                    }
                }
                MappingJobDsl.SourceSpec noWhereCopy = shallowCopySourceWithoutWhere(origSrc);
                SourceSqlBuilder.CompiledSourceSql compiled = SourceSqlBuilder.build(
                        noWhereCopy, project.getSourceSchema(), conn, cachedInspector, quoter);

                String pkPredicate = safeSourceAlias + "." + quoter.quoteIdentifier(physicalPkCol) + " = ?";
                String sqlAll = compiled.getSql() + " WHERE " + pkPredicate;
                QueryRowResult rowRes = executePointQuery(conn, sqlAll, boundPk, pkMeta, compiled, srcDialect.typeMapper());
                outcome.row = rowRes.row;
                outcome.schema = rowRes.schema;
                outcome.rowMap = rowRes.rowMap;

                // Check if source.whereClause filters this row out
                if (outcome.row != null && origSrc != null && origSrc.getWhereClause() != null
                        && !origSrc.getWhereClause().trim().isEmpty()) {
                    validateReadOnlyFragment(origSrc.getWhereClause(), "source.whereClause");
                    String sqlWithWhere = compiled.getSql()
                            + " WHERE (" + origSrc.getWhereClause().trim() + ") AND " + pkPredicate;
                    try {
                        QueryRowResult filteredCheck = executePointQuery(
                                conn, sqlWithWhere, boundPk, pkMeta, compiled, srcDialect.typeMapper());
                        if (filteredCheck.row == null) {
                            outcome.filteredByWhereClause = true;
                        }
                    } catch (Exception whereEx) {
                        log.debug("Row X-Ray whereClause check failed: {}", whereEx.getMessage());
                        if (warnings != null) {
                            warnings.add("源表 WHERE 条件校验查询异常: " + summarizeSqlException(whereEx));
                        }
                    }
                }
            } else {
                // UNION / CUSTOM_SQL: wrap compiled SQL as subquery with parameterized PK filter
                SourceSqlBuilder.CompiledSourceSql compiled = SourceSqlBuilder.build(
                        dsl.getSource(), project.getSourceSchema(), conn, cachedInspector, quoter);
                String resolvedPkAlias = compiled.resolvePhysicalAlias(physicalPkCol);
                String sql = "SELECT * FROM (" + compiled.getSql() + ") v_xray_src WHERE "
                        + quoter.quoteIdentifier(resolvedPkAlias) + " = ?";
                QueryRowResult rowRes = executePointQuery(conn, sql, boundPk, pkMeta, compiled, srcDialect.typeMapper());
                outcome.row = rowRes.row;
                outcome.schema = rowRes.schema;
                outcome.rowMap = rowRes.rowMap;
            }
        } catch (BizException be) {
            throw be;
        } catch (Exception ex) {
            log.warn("Row X-Ray source point-lookup failed [table={}, pkCol={}, pkVal={}]: {}",
                    sourceTable, sourcePkCol, pkValue, ex.getMessage());
            if (warnings != null) {
                warnings.add("源库点查失败 [" + (sourceTable != null ? sourceTable : sourceMode)
                        + "." + sourcePkCol + "=" + pkValue + "]: " + summarizeSqlException(ex));
            }
        }
        return outcome;
    }

    private QueryRowResult executePointQuery(
            Connection conn,
            String sql,
            Object boundPk,
            ColumnMeta pkMeta,
            SourceSqlBuilder.CompiledSourceSql compiled,
            TypeMapper typeMapper) throws SQLException {
        QueryRowResult out = new QueryRowResult();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            try { ps.setQueryTimeout(POINT_QUERY_TIMEOUT_SEC); } catch (Throwable ignored) {}
            try { ps.setMaxRows(POINT_QUERY_MAX_ROWS); } catch (Throwable ignored) {}
            bindPreparedParam(ps, 1, boundPk, pkMeta);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    ResultSetMetaData rsmd = rs.getMetaData();
                    int colCount = rsmd.getColumnCount();
                    List<String> colNames = new ArrayList<String>(colCount);
                    List<CanonicalType> colTypes = new ArrayList<CanonicalType>(colCount);
                    List<ColumnMeta> metas = compiled != null ? compiled.getColumnMetas() : Collections.<ColumnMeta>emptyList();
                    List<String> aliases = compiled != null ? compiled.getColumnAliases() : Collections.<String>emptyList();
                    for (int i = 1; i <= colCount; i++) {
                        String name = i <= aliases.size() ? aliases.get(i - 1) : rsmd.getColumnLabel(i);
                        colNames.add(name);
                        colTypes.add(i <= metas.size() && metas.get(i - 1) != null && metas.get(i - 1).getCanonicalType() != null
                                ? metas.get(i - 1).getCanonicalType() : CanonicalType.STRING);
                    }
                    RowSchema schema = new RowSchema(colNames, colTypes,
                            compiled != null ? compiled.getPkColumnAliases() : null);
                    RowData row = new RowData(colCount);
                    for (int i = 1; i <= colCount; i++) {
                        ColumnMeta cm = i <= metas.size() ? metas.get(i - 1) : null;
                        row.set(i - 1, typeMapper.readValue(rs, i, cm));
                    }
                    out.schema = schema;
                    out.row = row;
                    out.rowMap = row.toMap(schema);
                }
            }
        }
        return out;
    }

    private List<Map<String, Object>> fetchTargetRowsByColumn(
            MigDatasource targetDs,
            DbDialect tgtDialect,
            String targetSchema,
            String targetTable,
            TableMeta targetMeta,
            String lookupCol,
            String lookupValue,
            List<String> warnings) {
        if (lookupCol == null || lookupCol.trim().isEmpty() || lookupValue == null) {
            return Collections.emptyList();
        }
        String safeCol = sanitizeIdent(lookupCol);
        SqlQuoter quoter = tgtDialect.sqlQuoter();
        ColumnMeta lookupColMeta = findColumnMeta(targetMeta, safeCol);
        String physicalCol = (lookupColMeta != null && lookupColMeta.getName() != null) ? lookupColMeta.getName() : safeCol;
        Object boundVal = coercePkParam(lookupValue, lookupColMeta);

        String qualified = quoter.qualifyTable(targetSchema, targetTable);
        String sql = "SELECT * FROM " + qualified + " WHERE " + quoter.quoteIdentifier(physicalCol) + " = ?";

        List<Map<String, Object>> rows = new ArrayList<Map<String, Object>>();
        try (Connection conn = dsManager.getConnection(targetDs);
             PreparedStatement ps = conn.prepareStatement(sql)) {
            try { ps.setQueryTimeout(POINT_QUERY_TIMEOUT_SEC); } catch (Throwable ignored) {}
            try { ps.setMaxRows(POINT_QUERY_MAX_ROWS); } catch (Throwable ignored) {}
            bindPreparedParam(ps, 1, boundVal, lookupColMeta);
            try (ResultSet rs = ps.executeQuery()) {
                ResultSetMetaData rsmd = rs.getMetaData();
                int colCount = rsmd.getColumnCount();
                List<String> labels = new ArrayList<String>(colCount);
                List<ColumnMeta> colMetas = new ArrayList<ColumnMeta>(colCount);
                for (int i = 1; i <= colCount; i++) {
                    String lbl = rsmd.getColumnLabel(i);
                    labels.add(lbl);
                    colMetas.add(findColumnMeta(targetMeta, lbl));
                }
                while (rs.next()) {
                    Map<String, Object> m = new LinkedHashMap<String, Object>();
                    for (int i = 1; i <= colCount; i++) {
                        m.put(labels.get(i - 1), tgtDialect.typeMapper().readValue(rs, i, colMetas.get(i - 1)));
                    }
                    rows.add(m);
                }
            }
        } catch (BizException be) {
            throw be;
        } catch (Exception ex) {
            log.warn("Row X-Ray target point-lookup failed [table={}, col={}, val={}]: {}",
                    targetTable, lookupCol, lookupValue, ex.getMessage());
            if (warnings != null) {
                warnings.add("目标库点查失败 [" + targetTable + "." + lookupCol + "=" + lookupValue + "]: "
                        + summarizeSqlException(ex));
            }
        }
        return rows;
    }

    private ReversePkResolution reverseResolveSourcePk(
            MappingJobDsl dsl,
            MappingJobDsl.TargetTableSpec targetSpec,
            String sourcePkCol,
            String targetPkCol,
            String targetPkValue,
            Map<String, Object> actualTargetRow,
            IdMapStore idMapStore,
            IdMappingTrace idTrace) {

        MappingJobDsl.IdMappingOutputSpec idOut = dsl.getIdMappingOutput();
        boolean idMapEnabled = idOut != null && idOut.isEnabled() && idOut.getDomain() != null;
        String idMapCtxVar = idMapEnabled ? extractCtxVarName(idOut.getNewKeyExpr()) : null;

        // 1. Direct column mapping in actualTargetRow that carries sourcePkCol (e.g. legacy_cust_id <- u.CUST_ID or id <- o.ORDER_ID)
        if (actualTargetRow != null && sourcePkCol != null) {
            for (MappingJobDsl.FieldMappingSpec fm : MappingJobDsl.effectiveFieldMappings(targetSpec)) {
                if (fm.getSourceCol() == null) {
                    continue;
                }
                String mode = normalizeMode(fm.getMode());
                if (("DIRECT".equals(mode) || "TRANSFORM".equals(mode))
                        && columnMatchesSourcePk(fm.getSourceCol(), sourcePkCol)) {
                    Object directVal = getMapValueIgnoreCase(actualTargetRow, fm.getTargetCol().trim());
                    if (directVal != null) {
                        String oldKey = stringifyScalar(directVal);
                        // Also populate idTrace forward if available
                        if (idMapEnabled && idMapStore != null) {
                            idTrace.setOldKey(oldKey);
                            Object mapped = idMapStore.getValue(idOut.getDomain(), oldKey);
                            if (mapped != null) {
                                idTrace.setNewKey(stringifyScalar(mapped));
                                idTrace.setHit(true);
                            }
                        }
                        return new ReversePkResolution(oldKey, "TARGET_COL_DIRECT", null);
                    }
                }
            }
        }

        // 2. IdMapStore reverse lookup (newKey -> oldKey)
        if (idMapEnabled && idMapStore != null) {
            String lookupNewVal = targetPkValue;
            // If another column (e.g. user_id in 1:N child table) holds $ctx.newUid instead of targetPkCol
            if (actualTargetRow != null && idMapCtxVar != null) {
                MappingJobDsl.FieldMappingSpec pkFm = findFieldMapping(targetSpec, targetPkCol);
                boolean pkMapsToCtx = pkFm != null && "EXPR".equalsIgnoreCase(pkFm.getMode())
                        && idMapCtxVar.equals(extractCtxVarName(pkFm.getExpr()));
                if (!pkMapsToCtx) {
                    for (MappingJobDsl.FieldMappingSpec fm : MappingJobDsl.effectiveFieldMappings(targetSpec)) {
                        if ("EXPR".equalsIgnoreCase(fm.getMode())
                                && idMapCtxVar.equals(extractCtxVarName(fm.getExpr()))) {
                            Object fkVal = getMapValueIgnoreCase(actualTargetRow, fm.getTargetCol().trim());
                            if (fkVal != null) {
                                lookupNewVal = stringifyScalar(fkVal);
                                break;
                            }
                        }
                    }
                }
            }
            if (lookupNewVal != null) {
                String foundOld = idMapStore.findOldKeyByNewValue(idOut.getDomain(), lookupNewVal, IDMAP_REVERSE_SCAN_LIMIT);
                if (foundOld != null) {
                    idTrace.setOldKey(foundOld);
                    idTrace.setNewKey(lookupNewVal);
                    idTrace.setHit(true);
                    return new ReversePkResolution(foundOld, "ID_MAP_REVERSE", null);
                }
            }
        }

        // 3. KEEP_SOURCE strategy fallback
        String pkMode = targetSpec.getPkStrategy() != null && targetSpec.getPkStrategy().getMode() != null
                ? targetSpec.getPkStrategy().getMode() : "KEEP_SOURCE";
        if ("KEEP_SOURCE".equalsIgnoreCase(pkMode)) {
            return new ReversePkResolution(targetPkValue, "KEEP_SOURCE", null);
        }

        return new ReversePkResolution(null, "UNRESOLVED",
                "目标表采用 [" + pkMode + "] 主键策略，未能从 IdMap 或目标直连列反推出老库主键");
    }

    private TargetLookupPlan determineTargetLookupPlan(
            MappingJobDsl.TargetTableSpec targetSpec,
            String targetPkCol,
            IdMappingTrace idTrace,
            String idMapCtxVarName,
            List<FieldTraceInternal> tracedFields,
            String sourcePkCol,
            String resolvedSourcePk) {

        // 1. If targetPkCol has a concrete non-dynamic expected value, point-lookup by targetPkCol directly!
        for (FieldTraceInternal fti : tracedFields) {
            if (fti.item.getTargetCol().equalsIgnoreCase(targetPkCol)
                    && !fti.dynamicValue && fti.expectedRaw != null) {
                return new TargetLookupPlan(targetPkCol, stringifyScalar(fti.expectedRaw));
            }
        }

        // 2. If another column holds $ctx.<idMapCtxVarName> (e.g. sys_user_profile.user_id / sys_user_tag.user_id)
        if (idTrace != null && idTrace.isHit() && idTrace.getNewKey() != null && idMapCtxVarName != null) {
            for (MappingJobDsl.FieldMappingSpec fm : MappingJobDsl.effectiveFieldMappings(targetSpec)) {
                if ("EXPR".equalsIgnoreCase(fm.getMode())
                        && idMapCtxVarName.equals(extractCtxVarName(fm.getExpr()))) {
                    return new TargetLookupPlan(fm.getTargetCol().trim(), idTrace.getNewKey());
                }
            }
        }

        // 3. If a DIRECT column maps from sourcePkCol (e.g. legacy_cust_id <- u.CUST_ID)
        if (sourcePkCol != null && resolvedSourcePk != null) {
            for (MappingJobDsl.FieldMappingSpec fm : MappingJobDsl.effectiveFieldMappings(targetSpec)) {
                if (fm.getSourceCol() != null
                        && ("DIRECT".equalsIgnoreCase(fm.getMode()) || "TRANSFORM".equalsIgnoreCase(fm.getMode()))
                        && columnMatchesSourcePk(fm.getSourceCol(), sourcePkCol)) {
                    String tgtColName = fm.getTargetCol().trim();
                    for (FieldTraceInternal fti : tracedFields) {
                        if (fti.item.getTargetCol().equalsIgnoreCase(tgtColName) && fti.expectedRaw != null) {
                            return new TargetLookupPlan(tgtColName, stringifyScalar(fti.expectedRaw));
                        }
                    }
                    return new TargetLookupPlan(tgtColName, resolvedSourcePk);
                }
            }
        }

        // 4. Fallback for KEEP_SOURCE
        String pkMode = targetSpec.getPkStrategy() != null && targetSpec.getPkStrategy().getMode() != null
                ? targetSpec.getPkStrategy().getMode() : "KEEP_SOURCE";
        if ("KEEP_SOURCE".equalsIgnoreCase(pkMode) && resolvedSourcePk != null) {
            return new TargetLookupPlan(targetPkCol, resolvedSourcePk);
        }
        return null;
    }

    private List<DirtyHistoryItem> loadDirtyHistory(Long projectId, String targetTable, String sourcePk) {
        Page<MigExecBatch> bp = new Page<MigExecBatch>(1, MAX_PROJECT_BATCH_IDS_FOR_DIRTY, false);
        List<MigExecBatch> batches = batchMapper.selectPage(bp,
                new LambdaQueryWrapper<MigExecBatch>()
                        .select(MigExecBatch::getId, MigExecBatch::getBatchNo)
                        .eq(MigExecBatch::getProjectId, projectId)
                        .orderByDesc(MigExecBatch::getCreatedAt)).getRecords();
        if (batches == null || batches.isEmpty()) {
            return Collections.emptyList();
        }
        Map<Long, String> batchNoMap = new HashMap<Long, String>();
        List<Long> batchIds = new ArrayList<Long>(batches.size());
        for (MigExecBatch b : batches) {
            batchIds.add(b.getId());
            batchNoMap.put(b.getId(), b.getBatchNo());
        }

        Page<MigDirtyRecord> dp = new Page<MigDirtyRecord>(1, MAX_DIRTY_HISTORY, false);
        LambdaQueryWrapper<MigDirtyRecord> dirtyQuery = new LambdaQueryWrapper<MigDirtyRecord>()
                .in(MigDirtyRecord::getBatchId, batchIds)
                .eq(MigDirtyRecord::getSourcePk, sourcePk);
        if (targetTable != null && !targetTable.trim().isEmpty()) {
            dirtyQuery.eq(MigDirtyRecord::getTargetTable, targetTable.trim());
        }
        dirtyQuery.orderByDesc(MigDirtyRecord::getCreatedAt)
                .orderByDesc(MigDirtyRecord::getId);
        List<MigDirtyRecord> dirtyList = dirtyRecordMapper.selectPage(dp, dirtyQuery).getRecords();

        List<DirtyHistoryItem> out = new ArrayList<DirtyHistoryItem>();
        if (dirtyList != null) {
            for (MigDirtyRecord d : dirtyList) {
                DirtyHistoryItem hi = new DirtyHistoryItem();
                hi.setId(d.getId());
                hi.setBatchId(d.getBatchId());
                hi.setBatchNo(batchNoMap.get(d.getBatchId()));
                hi.setTargetTable(d.getTargetTable());
                hi.setSourcePk(d.getSourcePk());
                hi.setStage(d.getStage());
                hi.setErrorType(d.getErrorType());
                hi.setErrorMsg(d.getErrorMsg());
                hi.setFixStatus(d.getFixStatus());
                hi.setFixedRowJson(d.getFixedRowJson());
                hi.setCreatedAt(d.getCreatedAt() != null ? d.getCreatedAt().toString() : null);
                out.add(hi);
            }
        }
        return out;
    }

    private ResolvedJobTarget resolveJobAndTarget(Long projectId, String jobIdStr, String targetTable) {
        if (jobIdStr != null && !jobIdStr.trim().isEmpty()) {
            Long jobId;
            try {
                jobId = Long.valueOf(jobIdStr.trim());
            } catch (NumberFormatException ex) {
                throw new BizException(ErrorCode.INVALID_PARAM, "无效的任务 ID: " + jobIdStr);
            }
            MigMappingJob job = mappingJobMapper.selectById(jobId);
            if (job == null || !projectId.equals(job.getProjectId())) {
                throw new BizException(ErrorCode.NOT_FOUND, "该项目下未找到映射任务: " + jobIdStr);
            }
            MappingJobDsl dsl = parseDslOrThrow(job);
            MappingJobDsl.TargetTableSpec chosen = matchTargetInDsl(dsl, targetTable, true);
            return new ResolvedJobTarget(job, dsl, chosen);
        }

        if (targetTable == null || targetTable.trim().isEmpty()) {
            throw new BizException(ErrorCode.INVALID_PARAM, "请指定要追踪的任务 (jobId) 或目标表 (targetTable)");
        }

        List<MigMappingJob> jobs = mappingJobMapper.selectList(
                new LambdaQueryWrapper<MigMappingJob>()
                        .eq(MigMappingJob::getProjectId, projectId)
                        .orderByDesc(MigMappingJob::getEnabled)
                        .orderByAsc(MigMappingJob::getId));

        for (MigMappingJob job : jobs) {
            MappingJobDsl dsl = parseDslQuietly(job.getDslJson());
            if (dsl == null || dsl.getTargets() == null) {
                continue;
            }
            MappingJobDsl.TargetTableSpec hit = matchTargetInDsl(dsl, targetTable, false);
            if (hit != null) {
                return new ResolvedJobTarget(job, dsl, hit);
            }
        }
        throw new BizException(ErrorCode.NOT_FOUND, "项目中未找到写入目标表 [" + targetTable + "] 的映射任务");
    }

    private MappingJobDsl.TargetTableSpec matchTargetInDsl(MappingJobDsl dsl, String targetTable, boolean fallbackFirst) {
        List<MappingJobDsl.TargetTableSpec> targets = dsl.getTargets();
        if (targets == null || targets.isEmpty()) {
            throw new BizException(ErrorCode.DSL_INVALID, "任务未配置任何目标表映射");
        }
        if (targetTable != null && !targetTable.trim().isEmpty()) {
            String key = targetTable.trim();
            for (MappingJobDsl.TargetTableSpec ts : targets) {
                if (ts != null && (key.equalsIgnoreCase(ts.getTable()) || key.equalsIgnoreCase(ts.getTargetId()))) {
                    return ts;
                }
            }
        }
        return fallbackFirst ? targets.get(0) : null;
    }

    private MappingJobDsl parseDslOrThrow(MigMappingJob job) {
        try {
            MappingJobDsl dsl = objectMapper.readValue(job.getDslJson(), MappingJobDsl.class);
            if (dsl == null) {
                throw new BizException(ErrorCode.DSL_INVALID, "任务 DSL 为空: " + job.getJobCode());
            }
            return dsl;
        } catch (BizException be) {
            throw be;
        } catch (Exception ex) {
            throw new BizException(ErrorCode.DSL_INVALID, "解析任务 DSL 失败: " + ex.getMessage());
        }
    }

    private MappingJobDsl parseDslQuietly(String json) {
        if (json == null || json.trim().isEmpty()) {
            return null;
        }
        try {
            return objectMapper.readValue(json, MappingJobDsl.class);
        } catch (Exception ignored) {
            return null;
        }
    }

    private TableMeta inspectTableQuietly(Long dsId, String schema, String table) {
        if (dsId == null || table == null || table.trim().isEmpty()) {
            return null;
        }
        try {
            return metadataService.inspectTable(dsId, schema, table);
        } catch (Exception ex) {
            log.debug("Inspect table failed quietly [dsId={}, schema={}, table={}]: {}", dsId, schema, table, ex.getMessage());
            return null;
        }
    }

    private MetadataInspector buildCachedInspector(final Long dsId, final MetadataInspector delegate) {
        return new MetadataInspector() {
            @Override
            public List<String> listSchemas(Connection conn) throws SQLException {
                return delegate.listSchemas(conn);
            }

            @Override
            public List<TableSummary> listTables(Connection conn, String schema) throws SQLException {
                return delegate.listTables(conn, schema);
            }

            @Override
            public TableMeta inspectTable(Connection conn, String schema, String table) throws SQLException {
                if (dsId != null && table != null) {
                    try {
                        return metadataService.inspectTable(dsId, schema, table);
                    } catch (Exception ignored) {
                    }
                }
                return delegate.inspectTable(conn, schema, table);
            }

            @Override
            public SequenceMeta inspectAutoIncrement(Connection conn, String schema, String table, String pkCol) throws SQLException {
                return delegate.inspectAutoIncrement(conn, schema, table, pkCol);
            }
        };
    }

    private static MappingJobDsl.SourceSpec shallowCopySourceWithoutWhere(MappingJobDsl.SourceSpec orig) {
        MappingJobDsl.SourceSpec copy = new MappingJobDsl.SourceSpec();
        copy.setMode(orig.getMode());
        copy.setBaseTable(orig.getBaseTable());
        copy.setJoins(orig.getJoins());
        copy.setUnionSources(orig.getUnionSources());
        copy.setUnionColumns(orig.getUnionColumns());
        copy.setCustomSql(orig.getCustomSql());
        copy.setWhereClause(null);
        copy.setSplitConfig(orig.getSplitConfig());
        copy.setIncremental(null);
        return copy;
    }

    private static String resolveSourcePkColumn(String overrideCol, MappingJobDsl.SourceSpec source, TableMeta baseMeta) {
        if (overrideCol != null && !overrideCol.trim().isEmpty()) {
            return overrideCol.trim();
        }
        if (source != null && source.getBaseTable() != null
                && source.getBaseTable().getPkColumns() != null && !source.getBaseTable().getPkColumns().isEmpty()) {
            return source.getBaseTable().getPkColumns().get(0);
        }
        if (baseMeta != null && baseMeta.getPrimaryKeys() != null && !baseMeta.getPrimaryKeys().isEmpty()) {
            return baseMeta.getPrimaryKeys().get(0);
        }
        if (source != null && source.getSplitConfig() != null
                && source.getSplitConfig().getSplitColumn() != null
                && !source.getSplitConfig().getSplitColumn().trim().isEmpty()) {
            return source.getSplitConfig().getSplitColumn().trim();
        }
        if (baseMeta != null && baseMeta.getColumns() != null && !baseMeta.getColumns().isEmpty()) {
            return baseMeta.getColumns().get(0).getName();
        }
        return null;
    }

    private static String resolveTargetPkColumn(String overrideCol, MappingJobDsl.TargetTableSpec ts, TableMeta targetMeta) {
        if (overrideCol != null && !overrideCol.trim().isEmpty()) {
            return overrideCol.trim();
        }
        if (ts.getPkStrategy() != null && ts.getPkStrategy().getPkColumn() != null
                && !ts.getPkStrategy().getPkColumn().trim().isEmpty()) {
            return ts.getPkStrategy().getPkColumn().trim();
        }
        if (targetMeta != null && targetMeta.getPrimaryKeys() != null && !targetMeta.getPrimaryKeys().isEmpty()) {
            return targetMeta.getPrimaryKeys().get(0);
        }
        if (targetMeta != null && targetMeta.getColumns() != null) {
            for (ColumnMeta cm : targetMeta.getColumns()) {
                if ("id".equalsIgnoreCase(cm.getName())) {
                    return cm.getName();
                }
            }
        }
        List<MappingJobDsl.FieldMappingSpec> effMappings = MappingJobDsl.effectiveFieldMappings(ts);
        if (!effMappings.isEmpty()) {
            return effMappings.get(0).getTargetCol().trim();
        }
        return "id";
    }

    private static String sanitizeIdent(String col) {
        String c = col != null ? col.trim() : "";
        int dot = c.lastIndexOf('.');
        if (dot >= 0 && dot < c.length() - 1) {
            c = c.substring(dot + 1).trim();
        }
        if (!SAFE_IDENT.matcher(c).matches()) {
            throw new BizException(ErrorCode.INVALID_PARAM, "非法主键列名标识符: " + col);
        }
        return c;
    }

    private static String sanitizeAlias(String alias) {
        String a = alias != null ? alias.trim() : "";
        if (a.isEmpty() || a.length() > 64 || !SAFE_IDENT.matcher(a).matches()) {
            throw new BizException(ErrorCode.INVALID_PARAM, "非法表别名标识符: " + alias);
        }
        return a;
    }

    private static void validateReadOnlyFragment(String fragment, String fieldName) {
        if (fragment == null || fragment.trim().isEmpty()) {
            return;
        }
        String stripped = stripSqlLiteralsAndComments(fragment, fieldName);
        if (stripped.contains(";") || FORBIDDEN_SQL.matcher(stripped).find()) {
            throw new BizException(ErrorCode.DSL_INVALID,
                    fieldName + " must be a read-only SQL expression without semicolons or DDL/DML keywords");
        }
    }

    private static String stripSqlLiteralsAndComments(String sql, String fieldName) {
        int len = sql.length();
        StringBuilder out = new StringBuilder(len);
        int i = 0;
        while (i < len) {
            char c = sql.charAt(i);
            if (c == '\'') {
                i++;
                boolean closed = false;
                while (i < len) {
                    if (sql.charAt(i) == '\'') {
                        if (i + 1 < len && sql.charAt(i + 1) == '\'') {
                            i += 2;
                            continue;
                        }
                        closed = true;
                        i++;
                        break;
                    }
                    i++;
                }
                if (!closed) {
                    throw new BizException(ErrorCode.DSL_INVALID, fieldName + " contains an unclosed SQL string literal");
                }
                out.append(" '' ");
                continue;
            }
            if (c == '-' && i + 1 < len && sql.charAt(i + 1) == '-') {
                i += 2;
                while (i < len && sql.charAt(i) != '\n') {
                    i++;
                }
                out.append(' ');
                continue;
            }
            if (c == '/' && i + 1 < len && sql.charAt(i + 1) == '*') {
                i += 2;
                boolean closed = false;
                while (i + 1 < len) {
                    if (sql.charAt(i) == '*' && sql.charAt(i + 1) == '/') {
                        closed = true;
                        i += 2;
                        break;
                    }
                    i++;
                }
                if (!closed) {
                    throw new BizException(ErrorCode.DSL_INVALID, fieldName + " contains an unclosed SQL block comment");
                }
                out.append(' ');
                continue;
            }
            out.append(c);
            i++;
        }
        return out.toString();
    }

    private static String summarizeSqlException(Throwable ex) {
        if (ex == null) {
            return "未知数据库查询异常";
        }
        Throwable target = ex;
        Throwable cur = ex;
        while (cur != null) {
            if (cur instanceof SQLException) {
                target = cur;
                break;
            }
            cur = cur.getCause();
        }
        String msg = target.getMessage();
        if (msg == null || msg.trim().isEmpty()) {
            return target.getClass().getSimpleName();
        }
        String clean = msg.replace('\r', ' ').replace('\n', ' ').trim();
        return clean.length() > 180 ? clean.substring(0, 180) + "..." : clean;
    }

    private static ColumnMeta findColumnMeta(TableMeta tm, String colName) {
        if (tm == null || tm.getColumns() == null || colName == null) {
            return null;
        }
        for (ColumnMeta cm : tm.getColumns()) {
            if (cm.getName() != null && cm.getName().equalsIgnoreCase(colName)) {
                return cm;
            }
        }
        return null;
    }

    private static Object coercePkParam(String rawVal, ColumnMeta meta) {
        if (rawVal == null) {
            return null;
        }
        String trimmed = rawVal.trim();
        if (meta == null) {
            return trimmed;
        }
        CanonicalType ct = meta.getCanonicalType();
        if (ct == null) {
            return trimmed;
        }
        try {
            switch (ct) {
                case TINYINT:
                case SMALLINT:
                case INT:
                    return Integer.valueOf(trimmed);
                case BIGINT:
                    return Long.valueOf(trimmed);
                case DECIMAL:
                    return new BigDecimal(trimmed);
                case FLOAT:
                case DOUBLE:
                    return Double.valueOf(trimmed);
                default:
                    return trimmed;
            }
        } catch (NumberFormatException ignored) {
            return trimmed;
        }
    }

    private static void bindPreparedParam(PreparedStatement ps, int index, Object val, ColumnMeta meta) throws SQLException {
        if (val instanceof Long) {
            ps.setLong(index, ((Long) val).longValue());
        } else if (val instanceof Integer) {
            ps.setInt(index, ((Integer) val).intValue());
        } else if (val instanceof BigDecimal) {
            ps.setBigDecimal(index, (BigDecimal) val);
        } else if (val instanceof Double) {
            ps.setDouble(index, ((Double) val).doubleValue());
        } else if (val instanceof String) {
            ps.setString(index, (String) val);
        } else {
            ps.setObject(index, val);
        }
    }

    private Map<String, Object> buildAviatorEnv(
            RowData row,
            RowSchema schema,
            SequenceBlockAllocator.ThreadLocalSequence seqView,
            Map<String, Map<String, String>> dicts,
            IdMapStore idMapStore,
            TargetLookupCache targetLookup,
            TargetLookupCache sourceLookup) {
        Map<String, Object> env = new HashMap<String, Object>();
        Map<String, Map<String, Object>> aliasBuckets = new HashMap<String, Map<String, Object>>();
        for (int i = 0; i < schema.size(); i++) {
            String fullName = schema.getColumnNames().get(i);
            Object val = row.get(i);
            int dot = fullName.indexOf('.');
            if (dot > 0 && dot < fullName.length() - 1) {
                String alias = fullName.substring(0, dot);
                String col = fullName.substring(dot + 1);
                Map<String, Object> bucket = aliasBuckets.computeIfAbsent(alias, k -> new HashMap<String, Object>());
                bucket.put(col, val);
                bucket.put(col.toUpperCase(Locale.ROOT), val);
                bucket.put(col.toLowerCase(Locale.ROOT), val);
                env.putIfAbsent(col, val);
                env.putIfAbsent(col.toUpperCase(Locale.ROOT), val);
                env.putIfAbsent(col.toLowerCase(Locale.ROOT), val);
            } else {
                env.put(fullName, val);
                env.put(fullName.toUpperCase(Locale.ROOT), val);
                env.put(fullName.toLowerCase(Locale.ROOT), val);
            }
        }
        env.putAll(aliasBuckets);
        env.put("__seq", seqView);
        env.put("__dicts", dicts != null ? dicts : Collections.<String, Map<String, String>>emptyMap());
        env.put("__idMapStore", idMapStore);
        env.put("__targetLookup", targetLookup);
        env.put("__sourceLookup", sourceLookup);
        return env;
    }

    private String resolveIdMapOldKey(MappingJobDsl.IdMappingOutputSpec idOut, SourceQueryOutcome src, String fallbackPk) {
        if (src != null && src.row != null && idOut != null && idOut.getOldKeyExpr() != null) {
            String expr = idOut.getOldKeyExpr().trim();
            Integer idx = src.schema.indexOf(expr);
            if (idx != null) {
                Object v = src.row.get(idx.intValue());
                if (v != null) {
                    return stringifyScalar(v);
                }
            }
            try {
                Map<String, Object> quickEnv = buildAviatorEnv(src.row, src.schema, null, null, null, null, null);
                Object v = transformEngine.evalExpr(expr, quickEnv);
                if (v != null) {
                    return stringifyScalar(v);
                }
            } catch (Exception ignored) {
            }
        }
        return fallbackPk;
    }

    private List<ExplodedChoice> resolveExplodedChoices(MappingJobDsl.RowExplodeSpec explode, RowData row, RowSchema schema) {
        List<ExplodedChoice> items = new ArrayList<ExplodedChoice>();
        if (explode == null || !explode.isEnabled()) {
            return items;
        }
        int idx = 0;
        if ("SPLIT_STR".equalsIgnoreCase(explode.getMode())) {
            if (explode.getSourceCols() != null && !explode.getSourceCols().isEmpty()) {
                Object val = getSourceVal(explode.getSourceCols().get(0), row, schema);
                if (val != null) {
                    String delim = explode.getDelimiter() != null ? explode.getDelimiter() : ",";
                    for (String part : String.valueOf(val).split(Pattern.quote(delim))) {
                        String trimmed = part.trim();
                        if (!explode.isSkipEmpty() || !trimmed.isEmpty()) {
                            items.add(new ExplodedChoice(trimmed, null, idx++));
                        }
                    }
                }
            }
        } else if (explode.getSourceCols() != null) {
            for (String col : explode.getSourceCols()) {
                Object val = getSourceVal(col, row, schema);
                boolean empty = val == null || String.valueOf(val).trim().isEmpty();
                if (!explode.isSkipEmpty() || !empty) {
                    items.add(new ExplodedChoice(val, col, idx++));
                }
            }
        }
        return items;
    }

    private ExplodedChoice matchExplodeItemToTargetRow(
            List<ExplodedChoice> items,
            MappingJobDsl.TargetTableSpec targetSpec,
            Map<String, Object> targetRow,
            Map<String, Object> baseEnv) {
        String alias = targetSpec.getRowExplode().getItemAlias();
        String itemAlias = (alias != null && !alias.trim().isEmpty()) ? alias.trim() : "item";
        MappingJobDsl.FieldMappingSpec itemField = null;
        for (MappingJobDsl.FieldMappingSpec fm : MappingJobDsl.effectiveFieldMappings(targetSpec)) {
            if ("EXPR".equalsIgnoreCase(fm.getMode())
                    && fm.getExpr() != null && fm.getExpr().contains(itemAlias)) {
                itemField = fm;
                break;
            }
        }
        if (itemField == null) {
            return items.get(0);
        }
        Object actualVal = getMapValueIgnoreCase(targetRow, itemField.getTargetCol());
        if (actualVal == null) {
            return items.get(0);
        }
        for (ExplodedChoice c : items) {
            Map<String, Object> probeEnv = new HashMap<String, Object>(baseEnv);
            probeEnv.put(itemAlias, c.value);
            probeEnv.put("$explodeIdx", Integer.valueOf(c.index));
            if (c.sourceCol != null) {
                probeEnv.put("$explodeCol", c.sourceCol);
            }
            try {
                Object ev = transformEngine.evalExpr(itemField.getExpr(), probeEnv);
                if (valuesNormalizedEqual(ev, actualVal, null)) {
                    return c;
                }
            } catch (Exception ignored) {
            }
        }
        return items.get(0);
    }

    /**
     * Step-level built-in transform operator matching TransformEngine.applyCompiledTransform semantics exactly.
     */
    private Object applyTransformOpStep(String spec, Object val, ColumnMeta targetCol,
                                        String fieldDefaultVal, TypeMapper targetTypeMapper) {
        String trimmed = spec.trim();
        String fnName = trimmed.toUpperCase(Locale.ROOT);
        String arg = null;
        Matcher m = PARAM_FUNC.matcher(trimmed);
        if (m.matches()) {
            fnName = m.group(1).toUpperCase(Locale.ROOT);
            arg = m.group(2).trim();
        }
        if ("NULL_TO_EMPTY".equals(fnName)) {
            return val == null ? "" : val;
        }
        if ("NULL_TO_SPACE".equals(fnName)) {
            return (val == null || (val instanceof String && ((String) val).isEmpty())) ? " " : val;
        }
        if ("NULL_TO_ZERO".equals(fnName)) {
            return (val == null || (val instanceof String && ((String) val).trim().isEmpty())) ? Integer.valueOf(0) : val;
        }
        if ("NULL_TO_DEFAULT".equals(fnName)) {
            return applyNullToDefault(val, targetCol, fieldDefaultVal, targetTypeMapper);
        }
        if (val == null) {
            return null;
        }
        if ("TRIM".equals(fnName)) return String.valueOf(val).trim();
        if ("UPPER".equals(fnName)) return String.valueOf(val).toUpperCase(Locale.ROOT);
        if ("LOWER".equals(fnName)) return String.valueOf(val).toLowerCase(Locale.ROOT);
        if ("STRIP_NUL".equals(fnName)) return String.valueOf(val).replace("\0", "");
        if ("REMOVE_NEWLINE".equals(fnName)) return String.valueOf(val).replace("\r\n", "").replace("\n", "").replace("\r", "");
        if ("EMPTY_TO_NULL".equals(fnName)) return String.valueOf(val).trim().isEmpty() ? null : val;
        if ("MASK_PHONE".equals(fnName)) {
            String t = String.valueOf(val).trim();
            return t.length() == 11 ? t.substring(0, 3) + "****" + t.substring(7) : t;
        }
        if ("MASK_IDCARD".equals(fnName)) {
            String t = String.valueOf(val).trim();
            return t.length() >= 15 ? t.substring(0, 6) + "********" + t.substring(t.length() - 4) : t;
        }
        if ("TO_INT".equals(fnName)) {
            BigDecimal bd = GenericTypeMapper.parseBigDecimal(String.valueOf(val));
            return bd != null ? Integer.valueOf(bd.setScale(0, RoundingMode.HALF_UP).intValueExact()) : null;
        }
        if ("TO_LONG".equals(fnName)) {
            BigDecimal bd = GenericTypeMapper.parseBigDecimal(String.valueOf(val));
            return bd != null ? Long.valueOf(bd.setScale(0, RoundingMode.HALF_UP).longValueExact()) : null;
        }
        if ("TO_DECIMAL".equals(fnName)) {
            BigDecimal bd = GenericTypeMapper.parseBigDecimal(String.valueOf(val));
            if (bd == null) return null;
            return (arg != null && !arg.isEmpty()) ? bd.setScale(Integer.parseInt(arg), RoundingMode.HALF_UP) : bd;
        }
        if ("YUAN_TO_FEN".equals(fnName)) {
            BigDecimal bd = GenericTypeMapper.parseBigDecimal(String.valueOf(val));
            return bd != null ? Long.valueOf(bd.multiply(HUNDRED).setScale(0, RoundingMode.HALF_UP).longValueExact()) : null;
        }
        if ("FEN_TO_YUAN".equals(fnName)) {
            BigDecimal bd = GenericTypeMapper.parseBigDecimal(String.valueOf(val));
            return bd != null ? bd.divide(HUNDRED, 2, RoundingMode.HALF_UP) : null;
        }
        if ("STRIP_TRAILING_ZERO".equals(fnName)) {
            BigDecimal bd = toBigDecimalSafe(val);
            if (bd != null) {
                BigDecimal stripped = bd.stripTrailingZeros();
                return stripped.compareTo(BigDecimal.ZERO) == 0 ? "0" : stripped.toPlainString();
            }
            return val;
        }
        if ("ZERO_TO_NULL".equals(fnName)) {
            BigDecimal bd = toBigDecimalSafe(val);
            return (bd != null && bd.compareTo(BigDecimal.ZERO) == 0) ? null : val;
        }
        if ("FORMAT_DATE".equals(fnName)) {
            DateTimeFormatter fmt = (arg != null && !arg.isEmpty()) ? DateTimeFormatter.ofPattern(arg) : DEFAULT_DT;
            LocalDateTime ldt = toLocalDateTimeSafe(val);
            return ldt != null ? ldt.format(fmt) : String.valueOf(val);
        }
        return val;
    }

    private static Object applyNullToDefault(Object val, ColumnMeta targetCol, String fieldDefaultVal, TypeMapper targetTypeMapper) {
        CanonicalType ct = targetCol != null && targetCol.getCanonicalType() != null
                ? targetCol.getCanonicalType() : CanonicalType.STRING;
        boolean emptyIsNull = targetTypeMapper != null
                && (targetTypeMapper.getClass().getName().toLowerCase(Locale.ROOT).contains("oracle")
                || targetTypeMapper.getClass().getName().toLowerCase(Locale.ROOT).contains(".dm."));
        boolean isEmpty = val == null
                || (val instanceof String && ((ct == CanonicalType.STRING || ct == CanonicalType.TEXT)
                ? ((String) val).isEmpty() : ((String) val).trim().isEmpty()));
        if (!isEmpty) {
            return val;
        }
        if (fieldDefaultVal != null) {
            if (!fieldDefaultVal.isEmpty()) return fieldDefaultVal;
            if (!emptyIsNull && (ct == CanonicalType.STRING || ct == CanonicalType.TEXT)) return "";
        }
        if (targetCol != null && targetCol.getDefaultValue() != null) {
            String s = PG_DEFAULT_CAST_PATTERN.matcher(targetCol.getDefaultValue().trim()).replaceFirst("").trim();
            if (s.length() >= 2 && s.startsWith("'") && s.endsWith("'")) {
                String unq = s.substring(1, s.length() - 1).replace("''", "'");
                if (!unq.isEmpty() || !emptyIsNull) return unq;
            }
            if (NUMERIC_DEFAULT_PATTERN.matcher(s).matches()) {
                return s;
            }
        }
        switch (ct) {
            case TINYINT:
            case SMALLINT:
            case INT:
                return Integer.valueOf(0);
            case BIGINT:
                return Long.valueOf(0L);
            case DECIMAL:
                return BigDecimal.ZERO;
            case FLOAT:
                return Float.valueOf(0.0f);
            case DOUBLE:
                return Double.valueOf(0.0d);
            case BOOLEAN:
                return Boolean.FALSE;
            case DATE:
                return LocalDate.of(1970, 1, 1);
            case TIME:
                return LocalTime.of(0, 0, 0);
            case TIMESTAMP:
            case TIMESTAMPTZ:
                return LocalDateTime.of(1970, 1, 1, 0, 0, 0);
            case BYTES:
            case BLOB:
                return new byte[0];
            default:
                return " ";
        }
    }

    /**
     * Normalized comparison handling BigDecimal trailing zeros (100.00 == 100), numeric type widening,
     * Timestamp/LocalDateTime formatting, Boolean representations, and byte arrays.
     */
    static boolean valuesNormalizedEqual(Object expected, Object actual, ColumnMeta targetCol) {
        if (expected == null && actual == null) {
            return true;
        }
        if (expected == null || actual == null) {
            return false;
        }
        if (expected instanceof byte[] && actual instanceof byte[]) {
            return Arrays.equals((byte[]) expected, (byte[]) actual);
        }
        if (expected.equals(actual)) {
            return true;
        }
        // Numeric tolerant comparison (BigDecimal 100.00 vs 100, Long vs Integer vs BigDecimal)
        boolean numericCol = targetCol != null && targetCol.getCanonicalType() != null && (
                targetCol.getCanonicalType() == CanonicalType.TINYINT
                        || targetCol.getCanonicalType() == CanonicalType.SMALLINT
                        || targetCol.getCanonicalType() == CanonicalType.INT
                        || targetCol.getCanonicalType() == CanonicalType.BIGINT
                        || targetCol.getCanonicalType() == CanonicalType.DECIMAL
                        || targetCol.getCanonicalType() == CanonicalType.FLOAT
                        || targetCol.getCanonicalType() == CanonicalType.DOUBLE);
        if ((expected instanceof Number && actual instanceof Number) || numericCol) {
            BigDecimal b1 = toBigDecimalSafe(expected);
            BigDecimal b2 = toBigDecimalSafe(actual);
            if (b1 != null && b2 != null) {
                return b1.compareTo(b2) == 0;
            }
        }
        // Temporal tolerant comparison
        boolean temporalCol = targetCol != null && targetCol.getCanonicalType() != null && (
                targetCol.getCanonicalType() == CanonicalType.DATE
                        || targetCol.getCanonicalType() == CanonicalType.TIMESTAMP
                        || targetCol.getCanonicalType() == CanonicalType.TIMESTAMPTZ);
        if (isTemporalValue(expected) || isTemporalValue(actual) || temporalCol) {
            LocalDateTime dt1 = toLocalDateTimeSafe(expected);
            LocalDateTime dt2 = toLocalDateTimeSafe(actual);
            if (dt1 != null && dt2 != null) {
                if (targetCol != null && targetCol.getCanonicalType() == CanonicalType.DATE) {
                    return dt1.toLocalDate().equals(dt2.toLocalDate());
                }
                return dt1.truncatedTo(ChronoUnit.MILLIS).equals(dt2.truncatedTo(ChronoUnit.MILLIS))
                        || dt1.truncatedTo(ChronoUnit.SECONDS).equals(dt2.truncatedTo(ChronoUnit.SECONDS));
            }
        }
        // Boolean tolerant comparison
        if (expected instanceof Boolean || actual instanceof Boolean
                || (targetCol != null && targetCol.getCanonicalType() == CanonicalType.BOOLEAN)) {
            Boolean bl1 = toBooleanSafe(expected);
            Boolean bl2 = toBooleanSafe(actual);
            if (bl1 != null && bl2 != null) {
                return bl1.equals(bl2);
            }
        }
        return String.valueOf(expected).equals(String.valueOf(actual));
    }

    private static boolean isTemporalValue(Object v) {
        return v instanceof Timestamp || v instanceof Date || v instanceof Time
                || v instanceof java.util.Date || v instanceof LocalDateTime
                || v instanceof LocalDate || v instanceof LocalTime || v instanceof Instant;
    }

    private static LocalDateTime toLocalDateTimeSafe(Object v) {
        if (v == null) return null;
        if (v instanceof LocalDateTime) return (LocalDateTime) v;
        if (v instanceof LocalDate) return ((LocalDate) v).atStartOfDay();
        if (v instanceof Timestamp) return ((Timestamp) v).toLocalDateTime();
        if (v instanceof Date) return ((Date) v).toLocalDate().atStartOfDay();
        if (v instanceof java.util.Date) {
            return Instant.ofEpochMilli(((java.util.Date) v).getTime()).atZone(ZoneId.systemDefault()).toLocalDateTime();
        }
        if (v instanceof Instant) {
            return LocalDateTime.ofInstant((Instant) v, ZoneId.systemDefault());
        }
        if (v instanceof CharSequence) {
            String s = v.toString().trim();
            if (s.isEmpty()) return null;
            try {
                return GenericTypeMapper.parseLocalDateTime(s, null);
            } catch (Exception ignored) {
                return null;
            }
        }
        return null;
    }

    private static BigDecimal toBigDecimalSafe(Object v) {
        if (v == null) return null;
        if (v instanceof BigDecimal) return (BigDecimal) v;
        if (v instanceof Byte || v instanceof Short || v instanceof Integer || v instanceof Long) {
            return BigDecimal.valueOf(((Number) v).longValue());
        }
        if (v instanceof Number) {
            double d = ((Number) v).doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d)) return null;
            return BigDecimal.valueOf(d);
        }
        String s = String.valueOf(v).trim();
        if (s.isEmpty()) return null;
        try {
            return GenericTypeMapper.parseBigDecimal(s);
        } catch (Exception ignored) {
            return null;
        }
    }

    private static Boolean toBooleanSafe(Object v) {
        if (v == null) return null;
        if (v instanceof Boolean) return (Boolean) v;
        if (v instanceof Number) return Boolean.valueOf(((Number) v).intValue() != 0);
        String s = String.valueOf(v).trim().toLowerCase(Locale.ROOT);
        if ("1".equals(s) || "true".equals(s) || "t".equals(s) || "y".equals(s) || "yes".equals(s)) return Boolean.TRUE;
        if ("0".equals(s) || "false".equals(s) || "f".equals(s) || "n".equals(s) || "no".equals(s)) return Boolean.FALSE;
        return null;
    }

    private static String detectDynamicExprKind(String expr) {
        if (expr == null || expr.trim().isEmpty()) return null;
        if (SEQ_NEXT_PATTERN.matcher(expr).find()) return "SEQ_NEXT";
        if (SNOWFLAKE_PATTERN.matcher(expr).find()) return "SNOWFLAKE";
        if (UUID_PATTERN.matcher(expr).find()) return "UUID";
        if (NOW_PATTERN.matcher(expr).find()) return "NOW";
        return null;
    }

    private static String extractCtxVarName(String expr) {
        if (expr == null) return null;
        Matcher m = CTX_VAR_REF_PATTERN.matcher(expr.trim());
        return m.matches() ? m.group(1) : null;
    }

    private static Object parseNumericIfPossible(String s) {
        if (s == null || s.trim().isEmpty()) return null;
        try {
            return Long.valueOf(s.trim());
        } catch (NumberFormatException ignored) {
            return s.trim();
        }
    }

    private static MappingJobDsl.FieldMappingSpec findFieldMapping(MappingJobDsl.TargetTableSpec ts, String targetCol) {
        if (ts == null || targetCol == null) return null;
        for (MappingJobDsl.FieldMappingSpec fm : MappingJobDsl.effectiveFieldMappings(ts)) {
            if (targetCol.equalsIgnoreCase(fm.getTargetCol().trim())) {
                return fm;
            }
        }
        return null;
    }

    private static boolean columnMatchesSourcePk(String sourceColRef, String sourcePkCol) {
        if (sourceColRef == null || sourcePkCol == null) return false;
        String c = sourceColRef.trim();
        int dot = c.lastIndexOf('.');
        String shortName = (dot >= 0 && dot < c.length() - 1) ? c.substring(dot + 1) : c;
        return shortName.equalsIgnoreCase(sourcePkCol.trim()) || c.equalsIgnoreCase(sourcePkCol.trim());
    }

    private static Object getSourceVal(String sourceCol, RowData row, RowSchema schema) {
        if (sourceCol == null || row == null || schema == null) return null;
        Integer idx = schema.indexOf(sourceCol);
        return idx != null ? row.get(idx.intValue()) : null;
    }

    private static Object extractValueIgnoreCase(RowData row, RowSchema schema, String col) {
        if (row == null || schema == null || col == null) return null;
        Integer idx = schema.indexOf(col);
        return idx != null ? row.get(idx.intValue()) : null;
    }

    private static Object getMapValueIgnoreCase(Map<String, Object> map, String key) {
        if (map == null || key == null) return null;
        if (map.containsKey(key)) return map.get(key);
        for (Map.Entry<String, Object> e : map.entrySet()) {
            if (e.getKey() != null && e.getKey().equalsIgnoreCase(key)) {
                return e.getValue();
            }
        }
        return null;
    }

    private static boolean exprUsesTargetLookup(String expr) {
        return expr != null && (expr.contains("dbLookup") || expr.contains("targetSql") || expr.contains("targetRow"));
    }

    private static boolean exprUsesSourceLookup(String expr) {
        return expr != null && (expr.contains("sourceSql") || expr.contains("sourceRow"));
    }

    private static boolean dslUsesDbLookup(MappingJobDsl dsl) {
        if (dsl == null) return false;
        if (dsl.getContextVars() != null) {
            for (MappingJobDsl.ContextVarSpec cv : dsl.getContextVars()) {
                if (cv != null && exprUsesTargetLookup(cv.getExpr())) return true;
            }
        }
        if (dsl.getIdMappingOutput() != null && dsl.getIdMappingOutput().isEnabled()) {
            if (exprUsesTargetLookup(dsl.getIdMappingOutput().getOldKeyExpr())
                    || exprUsesTargetLookup(dsl.getIdMappingOutput().getNewKeyExpr())) {
                return true;
            }
        }
        if (dsl.getTargets() != null) {
            for (MappingJobDsl.TargetTableSpec ts : dsl.getTargets()) {
                if (ts == null) continue;
                if (exprUsesTargetLookup(ts.getRouteCondition())) return true;
                for (MappingJobDsl.FieldMappingSpec fm : MappingJobDsl.effectiveFieldMappings(ts)) {
                    if (exprUsesTargetLookup(fm.getExpr())) return true;
                }
            }
        }
        return false;
    }

    private static boolean dslUsesSourceLookup(MappingJobDsl dsl) {
        if (dsl == null) return false;
        if (dsl.getContextVars() != null) {
            for (MappingJobDsl.ContextVarSpec cv : dsl.getContextVars()) {
                if (cv != null && exprUsesSourceLookup(cv.getExpr())) return true;
            }
        }
        if (dsl.getIdMappingOutput() != null && dsl.getIdMappingOutput().isEnabled()) {
            if (exprUsesSourceLookup(dsl.getIdMappingOutput().getOldKeyExpr())
                    || exprUsesSourceLookup(dsl.getIdMappingOutput().getNewKeyExpr())) {
                return true;
            }
        }
        if (dsl.getTargets() != null) {
            for (MappingJobDsl.TargetTableSpec ts : dsl.getTargets()) {
                if (ts == null) continue;
                if (exprUsesSourceLookup(ts.getRouteCondition())) return true;
                for (MappingJobDsl.FieldMappingSpec fm : MappingJobDsl.effectiveFieldMappings(ts)) {
                    if (exprUsesSourceLookup(fm.getExpr())) return true;
                }
            }
        }
        return false;
    }

    private static boolean isTruthyValue(Object v) {
        if (v == null) return false;
        if (v instanceof Boolean) return ((Boolean) v).booleanValue();
        if (v instanceof Number) return ((Number) v).doubleValue() != 0.0d;
        String s = String.valueOf(v).trim();
        return !s.isEmpty() && !"false".equalsIgnoreCase(s) && !"0".equals(s);
    }

    private static String normalizeMode(String mode) {
        return (mode == null || mode.trim().isEmpty()) ? "DIRECT" : mode.trim().toUpperCase(Locale.ROOT);
    }

    private static String resolveSchema(String schema, String defaultSchema) {
        return (schema != null && !schema.trim().isEmpty()) ? schema.trim() : defaultSchema;
    }

    private static String formatColType(ColumnMeta cm) {
        if (cm == null) return null;
        String nt = cm.getNativeType() != null ? cm.getNativeType()
                : (cm.getCanonicalType() != null ? cm.getCanonicalType().name() : "");
        if (cm.getPrecision() > 0 && cm.getScale() > 0) {
            return nt + "(" + cm.getPrecision() + "," + cm.getScale() + ")";
        }
        if (cm.getLength() > 0 && !nt.contains("(")) {
            return nt + "(" + cm.getLength() + ")";
        }
        return nt;
    }

    private static String stringifyScalar(Object val) {
        if (val == null) return null;
        if (val instanceof BigDecimal) {
            BigDecimal stripped = ((BigDecimal) val).stripTrailingZeros();
            return stripped.scale() <= 0 ? stripped.toPlainString() : ((BigDecimal) val).toPlainString();
        }
        return String.valueOf(val);
    }

    private static String formatDisplayValue(Object val) {
        if (val == null) return null;
        if (val instanceof BigDecimal) {
            return ((BigDecimal) val).toPlainString();
        }
        if (val instanceof Timestamp) {
            return ((Timestamp) val).toLocalDateTime().format(DEFAULT_DT);
        }
        if (val instanceof LocalDateTime) {
            return ((LocalDateTime) val).format(DEFAULT_DT);
        }
        if (val instanceof Date) {
            return ((Date) val).toLocalDate().toString();
        }
        if (val instanceof byte[]) {
            return "<BINARY:" + ((byte[]) val).length + "B>";
        }
        return String.valueOf(val);
    }

    private static String escapeVisibleControlChars(String s) {
        if (s == null) return null;
        return s.indexOf('\0') >= 0 ? s.replace("\0", "\\0") : s;
    }

    private static boolean safeStrEquals(Object a, Object b) {
        if (a == b) return true;
        if (a == null || b == null) return false;
        return String.valueOf(a).equals(String.valueOf(b));
    }

    // ==================== Internal Helpers ====================

    private static final class ResolvedJobTarget {
        final MigMappingJob job;
        final MappingJobDsl dsl;
        final MappingJobDsl.TargetTableSpec targetSpec;

        ResolvedJobTarget(MigMappingJob job, MappingJobDsl dsl, MappingJobDsl.TargetTableSpec targetSpec) {
            this.job = job;
            this.dsl = dsl;
            this.targetSpec = targetSpec;
        }
    }

    private static final class SourceQueryOutcome {
        RowData row;
        RowSchema schema;
        Map<String, Object> rowMap;
        boolean filteredByWhereClause;
    }

    private static final class QueryRowResult {
        RowData row;
        RowSchema schema;
        Map<String, Object> rowMap;
    }

    private static final class ReversePkResolution {
        final String sourcePk;
        final String mode;
        final String note;

        ReversePkResolution(String sourcePk, String mode, String note) {
            this.sourcePk = sourcePk;
            this.mode = mode;
            this.note = note;
        }
    }

    private static final class TargetLookupPlan {
        final String lookupCol;
        final String lookupValue;

        TargetLookupPlan(String lookupCol, String lookupValue) {
            this.lookupCol = lookupCol;
            this.lookupValue = lookupValue;
        }
    }

    private static final class ExplodedChoice {
        final Object value;
        final String sourceCol;
        final int index;

        ExplodedChoice(Object value, String sourceCol, int index) {
            this.value = value;
            this.sourceCol = sourceCol;
            this.index = index;
        }
    }

    private static final class FieldTraceInternal {
        FieldTraceItem item;
        Object expectedRaw;
        boolean dynamicValue;
    }

    // ==================== Public Request & Response DTOs ====================

    @Data
    public static class TraceRequest {
        private String jobId;
        private String targetTable;
        private String lookupBy = "SOURCE_PK"; // SOURCE_PK | TARGET_PK
        private String pkValue;
        private String pkColumn;
    }

    @Data
    public static class XRayTargetsResult {
        private Long projectId;
        private String projectName;
        private String sourceSchema;
        private String targetSchema;
        private boolean idMapAvailable;
        private List<String> idMapDomains = new ArrayList<String>();
        private List<XRayTargetOption> targets = new ArrayList<XRayTargetOption>();
        private List<BatchSummaryItem> recentBatches = new ArrayList<BatchSummaryItem>();
    }

    @Data
    public static class XRayTargetOption {
        private Long jobId;
        private String jobCode;
        private String jobName;
        private boolean enabled;
        private String sourceMode;
        private String sourceSchema;
        private String sourceTable;
        private String sourceAlias;
        private List<String> sourcePkColumns = new ArrayList<String>();
        private String targetId;
        private String targetSchema;
        private String targetTable;
        private String targetPkColumn;
        private String pkStrategyMode;
        private boolean idMappingEnabled;
        private String idMappingDomain;
        private boolean hasRouteCondition;
        private String routeCondition;
        private boolean rowExplodeEnabled;
        private int fieldCount;
    }

    @Data
    public static class BatchSummaryItem {
        private Long batchId;
        private String batchNo;
        private String status;
        private Long totalRead;
        private Long totalWrite;
        private Long totalDirty;
        private String startTime;
        private String endTime;
    }

    @Data
    public static class RowXRayResult {
        private Long projectId;
        private Long jobId;
        private String jobCode;
        private String jobName;
        private String lookupBy;
        private String lookupPkValue;
        private String sourceMode;
        private String sourceSchema;
        private String sourceTable;
        private String sourcePkCol;
        private String sourcePkValue;
        private boolean sourceFound;
        private String sourceWhereClause;
        private boolean sourceWhereFiltered;
        private String targetId;
        private String targetSchema;
        private String targetTable;
        private String targetPkCol;
        private String targetPkValue;
        private boolean targetFound;
        private String pkStrategyMode;
        private String pkResolutionMode;
        private String routeCondition;
        private boolean routeMatched = true;
        private Integer explodedCount;
        private int extraTargetRowsCount;
        private IdMappingTrace idMapping;
        private Map<String, Object> contextVars = new LinkedHashMap<String, Object>();
        private String overallStatus; // MATCH | MISMATCH | TARGET_MISSING | SOURCE_MISSING | BOTH_MISSING | ROUTE_SKIPPED
        private TraceSummary summary;
        private List<FieldTraceItem> fields = new ArrayList<FieldTraceItem>();
        private Map<String, Object> sourceRow;
        private Map<String, Object> targetRow;
        private List<DirtyHistoryItem> dirtyRecords = new ArrayList<DirtyHistoryItem>();
        private List<String> warnings = new ArrayList<String>();
        private long elapsedMs;
    }

    @Data
    public static class IdMappingTrace {
        private boolean enabled;
        private boolean storeAvailable;
        private String domain;
        private String oldKey;
        private String newKey;
        private boolean hit;
    }

    @Data
    public static class TraceSummary {
        private int totalFields;
        private int matchCount;
        private int mismatchCount;
        private int evalErrorCount;
        private int dynamicCount;
        private int missingCount;
        private int truncatedCount;
        private int dirtyHistoryCount;
    }

    @Data
    public static class FieldTraceItem {
        private String targetCol;
        private String targetType;
        private String mode;
        private String sourceCol;
        private String dictCode;
        private Boolean dictHit;
        private boolean dictDefaultUsed;
        private String expr;
        private String constVal;
        private String defaultVal;
        private String rawValue;
        private List<TransformStep> transformSteps = new ArrayList<TransformStep>();
        private String expectedValue;
        private String actualValue;
        private boolean truncated;
        private String dynamicKind;
        private String evalError;
        private String status; // MATCH | MISMATCH | TARGET_MISSING | SOURCE_MISSING | DYNAMIC_SEQ
        private String diffNote;
    }

    @Data
    public static class TransformStep {
        private String op;
        private String detail;
        private String before;
        private String after;
        private boolean changed;

        public TransformStep() {}

        public TransformStep(String op, String detail, String before, String after, boolean changed) {
            this.op = op;
            this.detail = detail;
            this.before = before;
            this.after = after;
            this.changed = changed;
        }
    }

    @Data
    public static class DirtyHistoryItem {
        private Long id;
        private Long batchId;
        private String batchNo;
        private String targetTable;
        private String sourcePk;
        private String stage;
        private String errorType;
        private String errorMsg;
        private String fixStatus;
        private String fixedRowJson;
        private String createdAt;
    }
}
