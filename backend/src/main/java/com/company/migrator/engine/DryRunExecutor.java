package com.company.migrator.engine;

import com.company.migrator.common.SnowflakeIdGenerator;
import com.company.migrator.config.MigratorProperties;
import com.company.migrator.datasource.DynamicDataSourceManager;
import com.company.migrator.dto.TableSequenceConfig;
import com.company.migrator.dto.dsl.MappingJobDsl;
import com.company.migrator.entity.MigDatasource;
import com.company.migrator.entity.MigProject;
import com.company.migrator.service.MetadataService;
import com.company.migrator.spi.DbDialect;
import com.company.migrator.spi.DialectRegistry;
import com.company.migrator.spi.MetadataInspector;
import com.company.migrator.spi.SqlQuoter;
import com.company.migrator.spi.impl.generic.GenericJdbcBulkWriter;
import com.company.migrator.spi.model.CanonicalType;
import com.company.migrator.spi.model.ColumnMeta;
import com.company.migrator.spi.model.RowData;
import com.company.migrator.spi.model.RowSchema;
import com.company.migrator.spi.model.SequenceMeta;
import com.company.migrator.spi.model.TableMeta;
import com.company.migrator.spi.model.TableSummary;
import com.company.migrator.spi.model.TargetRow;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Statement;
import java.sql.Time;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import lombok.Data;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

/**
 * Zero-write in-memory Dry-Run engine: samples Top N real rows, runs TransformEngine, and highlights field errors.
 */
@Component
public class DryRunExecutor {
    private static final long DEFAULT_DRY_RUN_SEQ_SEED = 900_000_001L;
    private static final ObjectMapper DRY_RUN_OM = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private final DynamicDataSourceManager dsManager;
    private final DialectRegistry dialectRegistry;
    private final MetadataService metadataService;
    private final TransformEngine transformEngine;

    @Autowired(required = false)
    private MigratorProperties properties;

    @Autowired(required = false)
    @Lazy
    private BatchOrchestrator batchOrchestrator;

    public DryRunExecutor(DynamicDataSourceManager dsManager, DialectRegistry dialectRegistry,
                          MetadataService metadataService, SnowflakeIdGenerator snowflake) {
        this.dsManager = dsManager;
        this.dialectRegistry = dialectRegistry;
        this.metadataService = metadataService;
        this.transformEngine = new TransformEngine(snowflake);
    }

    /**
     * Evaluates an Aviator expression in sandbox mode, wiring TargetLookupCache for dbLookup/targetSql/targetRow
     * (against targetDs) and sourceSql/sourceRow (against sourceDs) whenever available, plus a synthetic
     * IdMapStore fallback when idLookup(...) is referenced.
     */
    public List<TransformEngine.ExprEvalItem> evalExpressionSandbox(
            MigProject project,
            MigDatasource targetDs,
            String expr,
            String mode,
            List<Map<String, Object>> rows,
            Map<String, Map<String, String>> dicts,
            List<MappingJobDsl.ContextVarSpec> contextVars) {
        return evalExpressionSandbox(project, null, targetDs, expr, mode, rows, dicts, contextVars, null);
    }

    public List<TransformEngine.ExprEvalItem> evalExpressionSandbox(
            MigProject project,
            MigDatasource sourceDs,
            MigDatasource targetDs,
            String expr,
            String mode,
            List<Map<String, Object>> rows,
            Map<String, Map<String, String>> dicts,
            List<MappingJobDsl.ContextVarSpec> contextVars) {
        return evalExpressionSandbox(project, sourceDs, targetDs, expr, mode, rows, dicts, contextVars, null);
    }

    public List<TransformEngine.ExprEvalItem> evalExpressionSandbox(
            MigProject project,
            MigDatasource sourceDs,
            MigDatasource targetDs,
            String expr,
            String mode,
            List<Map<String, Object>> rows,
            Map<String, Map<String, String>> dicts,
            List<MappingJobDsl.ContextVarSpec> contextVars,
            List<Map<String, Object>> targetRows) {
        boolean needsTargetLookup = containsFunctionCall(expr, "dbLookup")
                || containsFunctionCall(expr, "targetSql")
                || containsFunctionCall(expr, "targetRow")
                || contextVarsContain(contextVars, "dbLookup")
                || contextVarsContain(contextVars, "targetSql")
                || contextVarsContain(contextVars, "targetRow");
        boolean needsSourceLookup = containsFunctionCall(expr, "sourceSql")
                || containsFunctionCall(expr, "sourceRow")
                || contextVarsContain(contextVars, "sourceSql")
                || contextVarsContain(contextVars, "sourceRow");
        boolean needsIdLookup = containsFunctionCall(expr, "idLookup")
                || contextVarsContain(contextVars, "idLookup");
        boolean needsTableSeq = containsFunctionCall(expr, "tableSeq")
                || contextVarsContain(contextVars, "tableSeq");
        TargetLookupCache lookupCache = null;
        if (needsTargetLookup && targetDs != null) {
            try {
                DbDialect tgtDialect = dialectRegistry.get(targetDs.getDbType());
                String defaultSchema = project != null ? project.getTargetSchema() : null;
                lookupCache = createConfiguredLookupCache(targetDs, tgtDialect, defaultSchema, "targetSql/targetRow");
            } catch (Exception ignored) {
            }
        }
        TableSequenceManager tableSeqManager = null;
        if (needsTableSeq) {
            try {
                DbDialect tgtDialect = targetDs != null ? dialectRegistry.get(targetDs.getDbType()) : null;
                String defaultSchema = project != null ? project.getTargetSchema() : null;
                TableSequenceConfig cfg = project != null
                        ? TableSequenceConfig.fromGlobalConfigJson(project.getGlobalConfigJson(), DRY_RUN_OM)
                        : TableSequenceConfig.defaultDisabled();
                tableSeqManager = new TableSequenceManager(dsManager, targetDs, tgtDialect, defaultSchema, cfg, true);
            } catch (Exception ignored) {
            }
        }
        TargetLookupCache sourceLookupCache = null;
        if (needsSourceLookup && sourceDs != null) {
            try {
                DbDialect srcDialect = dialectRegistry.get(sourceDs.getDbType());
                String defaultSrcSchema = project != null ? project.getSourceSchema() : null;
                sourceLookupCache = createConfiguredLookupCache(sourceDs, srcDialect, defaultSrcSchema, "sourceSql/sourceRow");
            } catch (Exception ignored) {
            }
        }
        DryRunIdMapStore dryIdMap = null;
        try {
            if (lookupCache != null) {
                lookupCache.beginChunkPrefetchScope();
            }
            if (sourceLookupCache != null) {
                sourceLookupCache.beginChunkPrefetchScope();
            }
            if ((lookupCache != null || sourceLookupCache != null) && rows != null && rows.size() > 1) {
                prefetchSandboxLookups(expr, contextVars, rows, lookupCache, sourceLookupCache);
            }
            if (needsIdLookup) {
                dryIdMap = openDryRunIdMapStore(project != null ? project.getId() : null);
            }
            return transformEngine.evalExpressionSandbox(
                    expr, mode, rows, dicts, contextVars,
                    lookupCache, sourceLookupCache, dryIdMap, tableSeqManager, targetRows);
        } finally {
            clearChunkScopeQuietly(lookupCache);
            clearChunkScopeQuietly(sourceLookupCache);
            closeLookupCacheQuietly(lookupCache);
            closeLookupCacheQuietly(sourceLookupCache);
            if (dryIdMap != null) {
                dryIdMap.close();
            }
        }
    }

    public DryRunResult execute(MigProject project, MigDatasource sourceDs, MigDatasource targetDs,
                                MappingJobDsl dsl, Map<String, Map<String, String>> dicts, int sampleSize) throws Exception {
        return execute(project, sourceDs, targetDs, dsl, dicts, sampleSize, false);
    }

    public DryRunResult execute(MigProject project, MigDatasource sourceDs, MigDatasource targetDs,
                                MappingJobDsl dsl, Map<String, Map<String, String>> dicts,
                                int sampleSize, boolean sandboxWrite) throws Exception {
        return execute(project, sourceDs, targetDs, dsl, dicts, sampleSize, sandboxWrite, null, null);
    }

    public DryRunResult execute(MigProject project, MigDatasource sourceDs, MigDatasource targetDs,
                                MappingJobDsl dsl, Map<String, Map<String, String>> dicts,
                                int sampleSize, boolean sandboxWrite,
                                String sampleWhere,
                                List<Map<String, Object>> customSourceRows) throws Exception {
        int limit = Math.min(Math.max(1, sampleSize), 500);
        DbDialect srcDialect = dialectRegistry.get(sourceDs.getDbType());
        DbDialect tgtDialect = dialectRegistry.get(targetDs.getDbType());

        DryRunResult result = new DryRunResult();
        Map<String, List<ColumnMeta>> targetColMetas = new LinkedHashMap<String, List<ColumnMeta>>();
        Map<String, List<SandboxRowEnvelope>> sandboxRowsByTarget = new LinkedHashMap<String, List<SandboxRowEnvelope>>();
        SequenceBlockAllocator mockAlloc = new SequenceBlockAllocator();

        // Load target TableMeta via cached MetadataService (batch per schema when >1 targets)
        Map<String, Set<String>> targetTablesBySchema = new LinkedHashMap<String, Set<String>>();
        for (MappingJobDsl.TargetTableSpec ts : dsl.getTargets()) {
            String tSchema = resolveSchema(ts.getSchema(), project.getTargetSchema());
            String sKey = tSchema != null ? tSchema : "";
            targetTablesBySchema.computeIfAbsent(sKey, k -> new LinkedHashSet<String>()).add(ts.getTable());
        }
        Map<String, TableMeta> prefetchedTargets = new HashMap<String, TableMeta>();
        for (Map.Entry<String, Set<String>> entry : targetTablesBySchema.entrySet()) {
            String tSchema = entry.getKey().isEmpty() ? null : entry.getKey();
            if (entry.getValue().size() > 1) {
                Map<String, TableMeta> batch = metadataService.inspectTablesBatch(targetDs.getId(), tSchema, entry.getValue());
                for (Map.Entry<String, TableMeta> me : batch.entrySet()) {
                    prefetchedTargets.put(metaCacheKey(tSchema, me.getKey()), me.getValue());
                }
            }
        }
        Map<String, TableMeta> resolvedTargetMetas = new LinkedHashMap<String, TableMeta>();
        boolean anyNeedsSeq = false;
        for (MappingJobDsl.TargetTableSpec ts : dsl.getTargets()) {
            String tKey = ts.getTargetId() != null ? ts.getTargetId() : ts.getTable();
            String tSchema = resolveSchema(ts.getSchema(), project.getTargetSchema());
            TableMeta tm = prefetchedTargets.get(metaCacheKey(tSchema, ts.getTable()));
            if (tm == null) {
                tm = metadataService.inspectTable(targetDs.getId(), tSchema, ts.getTable());
            }
            resolvedTargetMetas.put(tKey, tm);
            targetColMetas.put(tKey, tm.getColumns());
            if (needsSequenceAllocator(dsl, ts)) {
                anyNeedsSeq = true;
            }
            TargetPreview tp = new TargetPreview();
            tp.setTargetId(tKey);
            tp.setTableName(ts.getTable());
            for (MappingJobDsl.FieldMappingSpec fm : MappingJobDsl.effectiveFieldMappings(ts)) {
                tp.getColumns().add(fm.getTargetCol().trim());
            }
            result.getTargets().put(tKey, tp);
        }

        // Probe non-colliding sequence seed from target DB when sequence allocation is used (or use high offset fallback)
        if (anyNeedsSeq) {
            try (Connection probeConn = dsManager.getConnection(targetDs)) {
                for (MappingJobDsl.TargetTableSpec ts : dsl.getTargets()) {
                    String tKey = ts.getTargetId() != null ? ts.getTargetId() : ts.getTable();
                    TableMeta tm = resolvedTargetMetas.get(tKey);
                    long seed = DEFAULT_DRY_RUN_SEQ_SEED;
                    if (needsSequenceAllocator(dsl, ts)) {
                        String pkCol = resolveTargetPkCol(ts, tm);
                        if (pkCol != null) {
                            try {
                                String tSchema = resolveSchema(ts.getSchema(), project.getTargetSchema());
                                SequenceMeta seqMeta = tgtDialect.metadataInspector()
                                        .inspectAutoIncrement(probeConn, tSchema, ts.getTable(), pkCol);
                                if (seqMeta != null) {
                                    long maxTbl = seqMeta.getMaxTableValue() != null ? seqMeta.getMaxTableValue() : 0L;
                                    long seqVal = seqMeta.getCurrentValue() != null ? seqMeta.getCurrentValue() : 0L;
                                    seed = Math.max(DEFAULT_DRY_RUN_SEQ_SEED, Math.max(maxTbl, seqVal) + 1_000_001L);
                                }
                            } catch (Exception ignored) {
                            }
                        }
                    }
                    mockAlloc.initTableCursor(ts.getTable(), seed);
                }
            } catch (Exception ignored) {
                for (MappingJobDsl.TargetTableSpec ts : dsl.getTargets()) {
                    mockAlloc.initTableCursor(ts.getTable(), DEFAULT_DRY_RUN_SEQ_SEED);
                }
            }
        } else {
            for (MappingJobDsl.TargetTableSpec ts : dsl.getTargets()) {
                mockAlloc.initTableCursor(ts.getTable(), DEFAULT_DRY_RUN_SEQ_SEED);
            }
        }

        TargetLookupCache lookupCache = createConfiguredLookupCache(
                targetDs, tgtDialect, project.getTargetSchema(), "targetSql/targetRow");
        TargetLookupCache sourceLookupCache = sourceDs != null
                ? createConfiguredLookupCache(sourceDs, srcDialect, project.getSourceSchema(), "sourceSql/sourceRow")
                : null;
        TableSequenceConfig tableSeqCfg = TableSequenceConfig.fromGlobalConfigJson(project.getGlobalConfigJson(), DRY_RUN_OM);
        TableSequenceManager tableSeqManager = new TableSequenceManager(
                dsManager, targetDs, tgtDialect, project.getTargetSchema(), tableSeqCfg, true);
        DryRunIdMapStore dryIdMap = dslUsesIdLookup(dsl) ? openDryRunIdMapStore(project.getId()) : null;
        try {
        TransformEngine.TransformContext ctx = new TransformEngine.TransformContext(
                mockAlloc.newShardSequenceView(), dicts, dryIdMap, lookupCache, sourceLookupCache, tableSeqManager);

        // Path A: Evaluate user-provided custom source rows directly (e.g. real dirty rows or pinned boundary rows)
        if (customSourceRows != null && !customSourceRows.isEmpty()) {
            result.setSampleSql("-- CUSTOM_SOURCE_ROWS (inline dirty/pinned sample replay, " + Math.min(customSourceRows.size(), limit) + " rows)");
            LinkedHashSet<String> allKeys = new LinkedHashSet<String>();
            int maxRows = Math.min(customSourceRows.size(), limit);
            for (int i = 0; i < maxRows; i++) {
                Map<String, Object> r = customSourceRows.get(i);
                if (r != null) {
                    allKeys.addAll(r.keySet());
                }
            }
            List<String> colNames = new ArrayList<String>(allKeys);
            List<CanonicalType> colTypes = new ArrayList<CanonicalType>(colNames.size());
            for (int i = 0; i < colNames.size(); i++) {
                colTypes.add(CanonicalType.STRING);
            }
            RowSchema rowSchema = new RowSchema(colNames, colTypes);
            result.setSourceColumns(colNames);

            List<RowData> bufferedRows = new ArrayList<RowData>(maxRows);
            for (int idx = 0; idx < maxRows; idx++) {
                Map<String, Object> rawMap = customSourceRows.get(idx);
                RowData row = new RowData(colNames.size());
                for (int c = 0; c < colNames.size(); c++) {
                    row.set(c, rawMap != null ? rawMap.get(colNames.get(c)) : null);
                }
                bufferedRows.add(row);
                result.getSourceRows().add(rawMap != null ? new LinkedHashMap<String, Object>(rawMap) : new LinkedHashMap<String, Object>());
            }

            TransformEngine.PreparedTransformPlan plan = preparePlanWithTargetDepCheck(rowSchema, dsl, targetColMetas, result);
            if (plan == null) {
                return result;
            }

            if (!bufferedRows.isEmpty()) {
                if (lookupCache != null) {
                    lookupCache.beginChunkPrefetchScope();
                }
                if (sourceLookupCache != null) {
                    sourceLookupCache.beginChunkPrefetchScope();
                }
                try {
                    LookupBatchPrefetcher prefetcher = LookupBatchPrefetcher.compile(dsl, rowSchema);
                    if (prefetcher.hasBatchableLookups()) {
                        prefetcher.prefetchChunk(
                                bufferedRows, rowSchema, lookupCache, sourceLookupCache,
                                resolveLookupBatchSize(), resolveLookupCompositeBatchSize(), null);
                    }
                    for (int idx = 0; idx < bufferedRows.size(); idx++) {
                        evaluateDryRunRow(idx + 1, bufferedRows.get(idx), rowSchema, dsl, targetColMetas, tgtDialect, ctx, plan, sandboxWrite, sandboxRowsByTarget, result);
                    }
                } finally {
                    clearChunkScopeQuietly(lookupCache);
                    clearChunkScopeQuietly(sourceLookupCache);
                }
            }

            if (sandboxWrite) {
                runZeroCommitSandboxWrite(project, targetDs, tgtDialect, dsl, targetColMetas, sandboxRowsByTarget, limit, result);
            }
            return result;
        }

        MetadataInspector cachedSrcInspector = buildCachedSourceInspector(
                sourceDs.getId(), project.getSourceSchema(), dsl.getSource(), srcDialect.metadataInspector());

        boolean planOk = false;
        try (Connection srcConn = dsManager.getConnection(sourceDs)) {
            MappingJobDsl.SourceSpec effectiveSource = dsl.getSource();
            boolean applyOuterSniper = false;
            String safeWhere = null;
            if (sampleWhere != null && !sampleWhere.trim().isEmpty()) {
                safeWhere = sanitizeSampleWhere(sampleWhere);
                if (safeWhere != null && !safeWhere.isEmpty()) {
                    String srcMode = effectiveSource != null && effectiveSource.getMode() != null
                            ? effectiveSource.getMode().trim().toUpperCase(java.util.Locale.ROOT)
                            : "SINGLE";
                    if ("SINGLE".equals(srcMode) || "JOIN".equals(srcMode)) {
                        // For SINGLE/JOIN modes, SourceSqlBuilder aliases projected columns as "u.COL".
                        // Wrapping an outer subquery breaks natural WHERE clauses like `u.STATUS_FLAG = 'A'`.
                        // Merge sampleWhere directly into a shallow copy of SourceSpec.whereClause instead.
                        MappingJobDsl.SourceSpec copy = new MappingJobDsl.SourceSpec();
                        copy.setMode(effectiveSource.getMode());
                        copy.setBaseTable(effectiveSource.getBaseTable());
                        copy.setJoins(effectiveSource.getJoins());
                        copy.setUnionSources(effectiveSource.getUnionSources());
                        copy.setUnionColumns(effectiveSource.getUnionColumns());
                        copy.setCustomSql(effectiveSource.getCustomSql());
                        copy.setSplitConfig(effectiveSource.getSplitConfig());
                        copy.setIncremental(effectiveSource.getIncremental());
                        String existingWhere = effectiveSource.getWhereClause();
                        if (existingWhere != null && !existingWhere.trim().isEmpty()) {
                            copy.setWhereClause("(" + existingWhere.trim() + ") AND (" + safeWhere + ")");
                        } else {
                            copy.setWhereClause(safeWhere);
                        }
                        effectiveSource = copy;
                    } else {
                        applyOuterSniper = true;
                    }
                }
            }
            // Validate incremental watermark column / SQL syntax cleanly when incremental mode is enabled
            validateIncrementalWatermarkInDryRun(srcConn, srcDialect, project, dsl.getSource(), result);

            // Build source SQL with column pruning parity matching real execution (disabled only when outer sniper wraps subquery)
            MappingJobDsl effectiveDsl = new MappingJobDsl();
            effectiveDsl.setSource(effectiveSource);
            effectiveDsl.setTargets(dsl.getTargets());
            effectiveDsl.setContextVars(dsl.getContextVars());
            effectiveDsl.setIdMappingOutput(dsl.getIdMappingOutput());
            // Disable column pruning in dry-run when pending placeholder rows exist so inline sample preview can display source values of unmapped legacy columns
            boolean hasPlaceholderRows = false;
            if (dsl.getTargets() != null) {
                for (MappingJobDsl.TargetTableSpec ts : dsl.getTargets()) {
                    if (ts == null || ts.getFieldMappings() == null) continue;
                    for (MappingJobDsl.FieldMappingSpec fm : ts.getFieldMappings()) {
                        if (fm != null && !MappingJobDsl.hasTargetCol(fm)) {
                            hasPlaceholderRows = true;
                            break;
                        }
                    }
                    if (hasPlaceholderRows) break;
                }
            }
            boolean enablePruning = (properties == null || properties.isEnableColumnPruning()) && !applyOuterSniper && !hasPlaceholderRows;
            SourceSqlBuilder.CompiledSourceSql compiled = SourceSqlBuilder.build(
                    effectiveDsl, project.getSourceSchema(), srcConn,
                    cachedSrcInspector, srcDialect.sqlQuoter(), transformEngine, enablePruning);
            String baseSql = compiled.getSql();
            if (applyOuterSniper && safeWhere != null && !safeWhere.isEmpty()) {
                baseSql = "SELECT * FROM (" + baseSql + "\n) v_sniper WHERE (" + safeWhere + ")";
            }
            String sampleSql = srcDialect.sqlQuoter().wrapLimit(baseSql, limit);
            result.setSampleSql(sampleSql);

            boolean origReadOnly = false;
            boolean readOnlyChanged = false;
            try {
                origReadOnly = srcConn.isReadOnly();
                if (!origReadOnly) {
                    srcConn.setReadOnly(true);
                    readOnlyChanged = true;
                }
            } catch (Throwable ignored) {
            }
            try {
                boolean isCustomSqlMode = effectiveSource != null && "CUSTOM_SQL".equalsIgnoreCase(effectiveSource.getMode());
                try {
                    planOk = runDryRunSampleQuery(srcConn, sampleSql, limit, compiled, dsl, targetColMetas, srcDialect, tgtDialect,
                            ctx, sandboxWrite, sandboxRowsByTarget, result);
                } catch (Exception sampleEx) {
                    if (isCustomSqlMode && !applyOuterSniper
                            && SourceSqlBuilder.shouldFallbackUnwrappedCustomSql(sampleEx, baseSql)) {
                        result.getSourceRows().clear();
                        result.getErrors().clear();
                        sandboxRowsByTarget.clear();
                        for (TargetPreview tp : result.getTargets().values()) {
                            tp.getPreviewRows().clear();
                            tp.getPreviewRowsBySourceRow().clear();
                            tp.getSkippedSourceRows().clear();
                            tp.setSkippedCount(0);
                        }
                        result.setSampleSql(baseSql);
                        planOk = runDryRunSampleQuery(srcConn, baseSql, limit, compiled, dsl, targetColMetas, srcDialect, tgtDialect,
                                ctx, sandboxWrite, sandboxRowsByTarget, result);
                    } else {
                        throw sampleEx;
                    }
                }
            } finally {
                if (readOnlyChanged) {
                    try {
                        srcConn.setReadOnly(origReadOnly);
                    } catch (Throwable ignored) {
                    }
                }
            }
        }

        if (sandboxWrite && planOk) {
            runZeroCommitSandboxWrite(project, targetDs, tgtDialect, dsl, targetColMetas, sandboxRowsByTarget, limit, result);
        }
        return result;
        } finally {
            populateLookupDiagnostics(result, lookupCache, sourceLookupCache);
            clearChunkScopeQuietly(lookupCache);
            clearChunkScopeQuietly(sourceLookupCache);
            closeLookupCacheQuietly(lookupCache);
            closeLookupCacheQuietly(sourceLookupCache);
            if (dryIdMap != null) {
                dryIdMap.close();
            }
        }
    }

    private boolean runDryRunSampleQuery(Connection srcConn, String sampleSql, int limit,
                                         SourceSqlBuilder.CompiledSourceSql compiled,
                                         MappingJobDsl dsl,
                                         Map<String, List<ColumnMeta>> targetColMetas,
                                         DbDialect srcDialect,
                                         DbDialect tgtDialect,
                                         TransformEngine.TransformContext ctx,
                                         boolean sandboxWrite,
                                         Map<String, List<SandboxRowEnvelope>> sandboxRowsByTarget,
                                         DryRunResult result) throws Exception {
        RowSchema rowSchema;
        List<RowData> bufferedRows = new ArrayList<RowData>(Math.min(limit, 64));
        try (Statement st = srcConn.createStatement()) {
            try { st.setQueryTimeout(30); } catch (Throwable ignored) {}
            try { st.setMaxRows(limit); } catch (Throwable ignored) {}
            try { st.setFetchSize(limit); } catch (Throwable ignored) {}
            try (ResultSet rs = st.executeQuery(sampleSql)) {
                ResultSetMetaData rsmd = rs.getMetaData();
                int colCount = rsmd.getColumnCount();
                List<String> colNames = SourceSqlBuilder.extractUniqueColumnLabels(rsmd, compiled.getColumnAliases());
                List<CanonicalType> colTypes = new ArrayList<CanonicalType>(colCount);
                for (int i = 1; i <= colCount; i++) {
                    colTypes.add(i <= compiled.getColumnMetas().size() && compiled.getColumnMetas().get(i - 1) != null
                            ? compiled.getColumnMetas().get(i - 1).getCanonicalType() : CanonicalType.STRING);
                }
                rowSchema = new RowSchema(colNames, colTypes);
                result.setSourceColumns(colNames);

                int rowNum = 0;
                while (rowNum < limit && rs.next()) {
                    rowNum++;
                    RowData row = new RowData(colCount);
                    for (int i = 1; i <= colCount; i++) {
                        ColumnMeta cm = i <= compiled.getColumnMetas().size() ? compiled.getColumnMetas().get(i - 1) : null;
                        row.set(i - 1, srcDialect.typeMapper().readValue(rs, i, cm));
                    }
                    bufferedRows.add(row);
                    result.getSourceRows().add(row.toMap(rowSchema));
                }
            }
        }

        TransformEngine.PreparedTransformPlan plan = preparePlanWithTargetDepCheck(rowSchema, dsl, targetColMetas, result);
        if (plan == null) {
            return false;
        }
        if (!bufferedRows.isEmpty()) {
            TargetLookupCache targetCache =
                    (ctx != null && ctx.getTargetLookup() instanceof TargetLookupCache)
                            ? (TargetLookupCache) ctx.getTargetLookup() : null;
            TargetLookupCache sourceCache =
                    (ctx != null && ctx.getSourceLookup() instanceof TargetLookupCache)
                            ? (TargetLookupCache) ctx.getSourceLookup() : null;
            if (targetCache != null) {
                targetCache.beginChunkPrefetchScope();
            }
            if (sourceCache != null) {
                sourceCache.beginChunkPrefetchScope();
            }
            try {
                if (targetCache != null || sourceCache != null) {
                    LookupBatchPrefetcher prefetcher = LookupBatchPrefetcher.compile(dsl, rowSchema);
                    if (prefetcher.hasBatchableLookups()) {
                        prefetcher.prefetchChunk(
                                bufferedRows, rowSchema, targetCache, sourceCache,
                                resolveLookupBatchSize(), resolveLookupCompositeBatchSize(), null);
                    }
                }
                for (int idx = 0; idx < bufferedRows.size(); idx++) {
                    evaluateDryRunRow(idx + 1, bufferedRows.get(idx), rowSchema, dsl, targetColMetas, tgtDialect,
                            ctx, plan, sandboxWrite, sandboxRowsByTarget, result);
                }
            } finally {
                clearChunkScopeQuietly(targetCache);
                clearChunkScopeQuietly(sourceCache);
            }
        }
        return true;
    }

    private TransformEngine.PreparedTransformPlan preparePlanWithTargetDepCheck(
            RowSchema rowSchema,
            MappingJobDsl dsl,
            Map<String, List<ColumnMeta>> targetColMetas,
            DryRunResult result) {
        TransformEngine.TargetDependencyResult depRes = TransformEngine.validateDslTargetDependencies(dsl);
        if (depRes != null && !depRes.isValid()) {
            for (TransformEngine.TargetDependencyIssue issue : depRes.getIssues()) {
                if (issue == null) {
                    continue;
                }
                RowError err = new RowError();
                err.setRowIndex(-1);
                err.setSource("TARGET_DEP");
                String matchedTargetId = resolveTargetIdByLabel(dsl, issue.getTargetTable());
                if (matchedTargetId != null) {
                    err.setTargetId(matchedTargetId);
                    if (issue.getTargetCol() != null && !issue.getTargetCol().trim().isEmpty()) {
                        err.setColumnName(issue.getTargetCol().trim());
                    }
                }
                err.setMessage(issue.getMessage());
                result.getErrors().add(err);
            }
            return null;
        }
        try {
            return transformEngine.preparePlan(rowSchema, dsl, targetColMetas);
        } catch (IllegalArgumentException planEx) {
            RowError err = new RowError();
            err.setRowIndex(-1);
            err.setSource("PLAN_CHECK");
            String planMsg = planEx.getMessage() != null ? planEx.getMessage() : planEx.toString();
            err.setMessage(planMsg);
            if (planMsg != null && dsl != null && dsl.getTargets() != null) {
                java.util.regex.Matcher fm = java.util.regex.Pattern
                        .compile("^\\[字段\\s+(.+?)(?:\\s*->\\s*[^\\]]+)?\\]")
                        .matcher(planMsg);
                if (fm.find()) {
                    String failedCol = fm.group(1).trim();
                    err.setColumnName(failedCol);
                    for (MappingJobDsl.TargetTableSpec ts : dsl.getTargets()) {
                        if (ts == null) continue;
                        for (MappingJobDsl.FieldMappingSpec spec : MappingJobDsl.effectiveFieldMappings(ts)) {
                            if (MappingJobDsl.hasTargetCol(spec)
                                    && spec.getTargetCol().trim().equalsIgnoreCase(failedCol)) {
                                err.setTargetId(ts.getTargetId() != null ? ts.getTargetId() : ts.getTable());
                                break;
                            }
                        }
                        if (err.getTargetId() != null) break;
                    }
                } else {
                    java.util.regex.Matcher rm = java.util.regex.Pattern
                            .compile("^\\[表\\s+([^\\]]+)\\s+路由条件\\]")
                            .matcher(planMsg);
                    if (rm.find()) {
                        err.setTargetId(resolveTargetIdByLabel(dsl, rm.group(1)));
                    }
                }
            }
            result.getErrors().add(err);
            return null;
        }
    }

    private static String resolveTargetIdByLabel(MappingJobDsl dsl, String targetLabel) {
        if (dsl == null || dsl.getTargets() == null || targetLabel == null || targetLabel.trim().isEmpty()) {
            return null;
        }
        String label = targetLabel.trim();
        for (MappingJobDsl.TargetTableSpec ts : dsl.getTargets()) {
            if (ts == null) {
                continue;
            }
            String tKey = ts.getTargetId() != null ? ts.getTargetId() : ts.getTable();
            if ((ts.getTable() != null && label.equalsIgnoreCase(ts.getTable().trim()))
                    || (ts.getTargetId() != null && label.equalsIgnoreCase(ts.getTargetId().trim()))) {
                return tKey;
            }
        }
        return null;
    }

    private int resolveLookupBatchSize() {
        return (properties != null && properties.getLookupBatchSize() > 0)
                ? properties.getLookupBatchSize() : 300;
    }

    private int resolveLookupCompositeBatchSize() {
        return (properties != null && properties.getLookupCompositeBatchSize() > 0)
                ? properties.getLookupCompositeBatchSize() : 150;
    }

    private static void clearChunkScopeQuietly(TargetLookupCache cache) {
        if (cache != null) {
            try {
                cache.clearChunkPrefetchScope();
            } catch (Exception ignored) {
            }
        }
    }

    private static void closeLookupCacheQuietly(TargetLookupCache cache) {
        if (cache != null) {
            try {
                cache.close();
            } catch (Exception ignored) {
            }
        }
    }

    private TargetLookupCache createConfiguredLookupCache(MigDatasource ds,
                                                          DbDialect dialect,
                                                          String defaultSchema,
                                                          String queryLabel) {
        int maxEntries = (properties != null && properties.getLookupCacheMaxEntries() > 0)
                ? properties.getLookupCacheMaxEntries() : 200_000;
        int timeoutSec = (properties != null && properties.getLookupQueryTimeoutSec() > 0)
                ? properties.getLookupQueryTimeoutSec() : 15;
        long slowMs = (properties != null && properties.getLookupSlowQueryThresholdMs() > 0L)
                ? properties.getLookupSlowQueryThresholdMs() : 500L;
        int poolSize = dsManager != null ? dsManager.getConfiguredDynamicMaxPoolSize() : 40;
        int maxConcurrent = Math.max(2, Math.min(8, poolSize / 3));
        return new TargetLookupCache(dsManager, ds, dialect, defaultSchema, queryLabel)
                .configureRuntime(null, null, null, maxConcurrent, maxEntries, timeoutSec, slowMs)
                .setColumnMetaResolver(buildCachedColumnMetaResolver(ds != null ? ds.getId() : null, defaultSchema));
    }

    private java.util.function.BiFunction<String, String, ColumnMeta> buildCachedColumnMetaResolver(
            final Long dsId, final String defaultSchema) {
        final ConcurrentHashMap<String, Map<String, ColumnMeta>> tableColCache =
                new ConcurrentHashMap<String, Map<String, ColumnMeta>>();
        return (tableName, colName) -> {
            if (dsId == null || metadataService == null || tableName == null || colName == null) {
                return null;
            }
            String cleanTbl = stripIdentQuotes(tableName.trim());
            String cleanCol = stripIdentQuotes(colName.trim());
            if (cleanTbl.isEmpty() || cleanCol.isEmpty()) {
                return null;
            }
            String schema = defaultSchema;
            String bareTable = cleanTbl;
            int dot = cleanTbl.indexOf('.');
            if (dot > 0 && dot < cleanTbl.length() - 1) {
                schema = stripIdentQuotes(cleanTbl.substring(0, dot).trim());
                bareTable = stripIdentQuotes(cleanTbl.substring(dot + 1).trim());
            }
            String cacheKey = metaCacheKey(schema, bareTable);
            Map<String, ColumnMeta> colsByLower = tableColCache.get(cacheKey);
            if (colsByLower == null) {
                colsByLower = loadTableColumnMetaMap(dsId, schema, bareTable);
                tableColCache.putIfAbsent(cacheKey, colsByLower);
            }
            return colsByLower.get(cleanCol.toLowerCase(java.util.Locale.ROOT));
        };
    }

    private Map<String, ColumnMeta> loadTableColumnMetaMap(Long dsId, String schema, String table) {
        try {
            TableMeta tm = metadataService.inspectTable(dsId, schema, table);
            if (tm != null && tm.getColumns() != null && !tm.getColumns().isEmpty()) {
                Map<String, ColumnMeta> map = new HashMap<String, ColumnMeta>(tm.getColumns().size() * 2);
                for (ColumnMeta c : tm.getColumns()) {
                    if (c != null && c.getName() != null) {
                        map.put(c.getName().trim().toLowerCase(java.util.Locale.ROOT), c);
                    }
                }
                return Collections.unmodifiableMap(map);
            }
        } catch (Exception ignored) {
        }
        return Collections.emptyMap();
    }

    private static String stripIdentQuotes(String raw) {
        if (raw == null || raw.length() < 2) {
            return raw == null ? "" : raw;
        }
        char first = raw.charAt(0);
        char last = raw.charAt(raw.length() - 1);
        if ((first == '"' && last == '"')
                || (first == '`' && last == '`')
                || (first == '[' && last == ']')) {
            return raw.substring(1, raw.length() - 1);
        }
        return raw;
    }

    private void prefetchSandboxLookups(String expr,
                                        List<MappingJobDsl.ContextVarSpec> contextVars,
                                        List<Map<String, Object>> rows,
                                        TargetLookupCache targetCache,
                                        TargetLookupCache sourceCache) {
        try {
            List<String> expressions = new ArrayList<String>();
            if (contextVars != null) {
                for (MappingJobDsl.ContextVarSpec cv : contextVars) {
                    if (cv != null && cv.getExpr() != null && !cv.getExpr().trim().isEmpty()) {
                        expressions.add(cv.getExpr());
                    }
                }
            }
            if (expr != null && !expr.trim().isEmpty()) {
                expressions.add(expr);
            }
            if (expressions.isEmpty()) {
                return;
            }
            int limit = Math.min(rows.size(), 10);
            LinkedHashSet<String> allKeys = new LinkedHashSet<String>();
            for (int i = 0; i < limit; i++) {
                Map<String, Object> r = rows.get(i);
                if (r != null) {
                    for (String k : r.keySet()) {
                        if (k != null && !k.startsWith("__")) {
                            allKeys.add(k);
                        }
                    }
                }
            }
            if (allKeys.isEmpty()) {
                return;
            }
            List<String> colNames = new ArrayList<String>(allKeys);
            List<CanonicalType> colTypes = new ArrayList<CanonicalType>(colNames.size());
            for (int i = 0; i < colNames.size(); i++) {
                colTypes.add(CanonicalType.STRING);
            }
            RowSchema rowSchema = new RowSchema(colNames, colTypes);
            LookupBatchPrefetcher prefetcher = LookupBatchPrefetcher.compileExpressions(expressions, rowSchema);
            if (!prefetcher.hasBatchableLookups()) {
                return;
            }
            List<RowData> bufferedRows = new ArrayList<RowData>(limit);
            for (int i = 0; i < limit; i++) {
                Map<String, Object> rawMap = rows.get(i);
                RowData row = new RowData(colNames.size());
                for (int c = 0; c < colNames.size(); c++) {
                    row.set(c, rawMap != null ? rawMap.get(colNames.get(c)) : null);
                }
                bufferedRows.add(row);
            }
            prefetcher.prefetchChunk(
                    bufferedRows, rowSchema, targetCache, sourceCache,
                    resolveLookupBatchSize(), resolveLookupCompositeBatchSize(), null);
        } catch (Exception ignored) {
            // Never block sandbox expression evaluation if prefetch analysis fails on partial/invalid expressions
        }
    }

    private static void populateLookupDiagnostics(DryRunResult result,
                                                  TargetLookupCache targetCache,
                                                  TargetLookupCache sourceCache) {
        if (result == null) {
            return;
        }
        List<TargetLookupCache.LookupDiagnosticsSnapshot> list =
                new ArrayList<TargetLookupCache.LookupDiagnosticsSnapshot>(2);
        if (targetCache != null) {
            TargetLookupCache.LookupDiagnosticsSnapshot snap = targetCache.snapshotDiagnostics();
            if (snap != null && snap.getTotalRequests() > 0L) {
                list.add(snap);
            }
        }
        if (sourceCache != null) {
            TargetLookupCache.LookupDiagnosticsSnapshot snap = sourceCache.snapshotDiagnostics();
            if (snap != null && snap.getTotalRequests() > 0L) {
                list.add(snap);
            }
        }
        result.setLookupDiagnostics(list);
    }

    private String sanitizeSampleWhere(String rawWhere) {
        String s = SourceSqlBuilder.normalizeWhereFragment(rawWhere);
        if (s.isEmpty()) {
            return null;
        }
        SourceSqlBuilder.validateReadOnlyFragment(s, "sampleWhere");
        return s;
    }

    private void evaluateDryRunRow(int rowNum,
                                   RowData row,
                                   RowSchema rowSchema,
                                   MappingJobDsl dsl,
                                   Map<String, List<ColumnMeta>> targetColMetas,
                                   DbDialect tgtDialect,
                                   TransformEngine.TransformContext ctx,
                                   TransformEngine.PreparedTransformPlan plan,
                                   boolean sandboxWrite,
                                   Map<String, List<SandboxRowEnvelope>> sandboxRowsByTarget,
                                   DryRunResult result) {
        try {
            TransformEngine.TransformResult tr = transformEngine.transformRow(
                    row, rowSchema, dsl, targetColMetas, tgtDialect.typeMapper(), ctx, plan);
            for (MappingJobDsl.TargetTableSpec ts : dsl.getTargets()) {
                String tKey = ts.getTargetId() != null ? ts.getTargetId() : ts.getTable();
                TargetPreview tp = result.getTargets().get(tKey);
                List<TargetRow> emitted = tr.getRowsByTarget().get(tKey);
                if (emitted != null && !emitted.isEmpty()) {
                    List<Map<String, Object>> bucket = new ArrayList<Map<String, Object>>(emitted.size());
                    for (TargetRow targetRow : emitted) {
                        Map<String, Object> m = new LinkedHashMap<String, Object>();
                        Object[] vals = targetRow.getValues();
                        List<MappingJobDsl.FieldMappingSpec> fms = MappingJobDsl.effectiveFieldMappings(ts);
                        for (int j = 0; j < fms.size() && j < vals.length; j++) {
                            m.put(fms.get(j).getTargetCol().trim(), vals[j]);
                        }
                        tp.getPreviewRows().add(m);
                        bucket.add(m);
                        validateNullability(rowNum, tKey, m, targetColMetas.get(tKey), result);
                        if (sandboxWrite) {
                            sandboxRowsByTarget.computeIfAbsent(tKey, k -> new ArrayList<SandboxRowEnvelope>())
                                    .add(new SandboxRowEnvelope(rowNum, targetRow));
                        }
                    }
                    // 0-based sourceRowIndex -> emitted rows for exact inline-sample alignment
                    tp.getPreviewRowsBySourceRow().put(rowNum - 1, bucket);
                } else {
                    tp.setSkippedCount(tp.getSkippedCount() + 1);
                    tp.getSkippedSourceRows().add(rowNum - 1);
                }
            }
        } catch (Exception ex) {
            RowError err = new RowError();
            err.setRowIndex(rowNum);
            String errMsg = ex.getMessage();
            if (ex instanceof TransformEngine.TransformRowException) {
                TransformEngine.TransformRowException tre = (TransformEngine.TransformRowException) ex;
                String tgtTbl = tre.getTargetTable();
                if (tgtTbl != null) {
                    for (MappingJobDsl.TargetTableSpec ts : dsl.getTargets()) {
                        if (tgtTbl.equalsIgnoreCase(ts.getTable())) {
                            err.setTargetId(ts.getTargetId() != null ? ts.getTargetId() : ts.getTable());
                            String col = tre.getFailedColumn();
                            boolean nonFieldScopedErr = errMsg != null
                                    && (errMsg.startsWith("[上下文变量 ")
                                            || errMsg.startsWith("[ID映射键 ")
                                            || errMsg.startsWith("[表 "));
                            if ((col == null || col.trim().isEmpty()) && !nonFieldScopedErr) {
                                col = inferColumnFromTransformError(errMsg, MappingJobDsl.effectiveFieldMappings(ts));
                            }
                            err.setColumnName(col);
                            break;
                        }
                    }
                }
            }
            err.setMessage(errMsg);
            result.getErrors().add(err);
        }
    }

    /**
     * Zero-Commit Target DB Sandbox Dry-Run:
     * Opens a single target JDBC connection with autoCommit=false, executes real INSERTs for up to {@code maxRows} sample rows
     * with per-row Savepoints to capture authentic DB constraints (UNIQUE/FK/CHECK/BYTE-LENGTH/TRIGGER),
     * and unconditionally rolls back in finally so zero rows are ever persisted.
     */
    private void runZeroCommitSandboxWrite(MigProject project,
                                           MigDatasource targetDs,
                                           DbDialect tgtDialect,
                                           MappingJobDsl dsl,
                                           Map<String, List<ColumnMeta>> targetColMetas,
                                           Map<String, List<SandboxRowEnvelope>> sandboxRowsByTarget,
                                           int maxRows,
                                           DryRunResult result) {
        result.setSandboxWriteExecuted(true);
        SqlQuoter quoter = tgtDialect.sqlQuoter();
        Connection tgtConn = null;
        boolean origAutoCommit = true;
        boolean rolledBack = false;
        try {
            tgtConn = dsManager.getConnection(targetDs);
            origAutoCommit = tgtConn.getAutoCommit();
            tgtConn.setAutoCommit(false);

            for (MappingJobDsl.TargetTableSpec ts : dsl.getTargets()) {
                String tKey = ts.getTargetId() != null ? ts.getTargetId() : ts.getTable();
                List<SandboxRowEnvelope> envelopes = sandboxRowsByTarget.get(tKey);
                if (envelopes == null || envelopes.isEmpty()) {
                    continue;
                }
                List<MappingJobDsl.FieldMappingSpec> fms = MappingJobDsl.effectiveFieldMappings(ts);
                if (fms.isEmpty()) {
                    continue;
                }
                List<ColumnMeta> allTargetCols = targetColMetas.get(tKey);
                Map<String, ColumnMeta> colMetaMap = new HashMap<String, ColumnMeta>();
                if (allTargetCols != null) {
                    for (ColumnMeta cm : allTargetCols) {
                        colMetaMap.put(cm.getName().toLowerCase(), cm);
                    }
                }

                String tSchema = resolveSchema(ts.getSchema(), project.getTargetSchema());
                StringBuilder colsSql = new StringBuilder();
                StringBuilder phSql = new StringBuilder();
                List<ColumnMeta> orderedMetas = new ArrayList<ColumnMeta>(fms.size());
                for (int i = 0; i < fms.size(); i++) {
                    String colName = fms.get(i).getTargetCol().trim();
                    if (i > 0) {
                        colsSql.append(", ");
                        phSql.append(", ");
                    }
                    colsSql.append(quoter.quoteIdentifier(colName));
                    phSql.append("?");
                    orderedMetas.add(colMetaMap.get(colName.toLowerCase()));
                }
                String qualifiedTarget = quoter.qualifyTable(tSchema, ts.getTable());
                String insertSql = "INSERT INTO " + qualifiedTarget
                        + " (" + colsSql + ") VALUES (" + phSql + ")";
                boolean skipDup = ts.getWriteStrategy() != null
                        && "SKIP_DUPLICATE".equalsIgnoreCase(ts.getWriteStrategy().getWriteMode());
                boolean isUpsert = ts.getWriteStrategy() != null
                        && "UPSERT".equalsIgnoreCase(ts.getWriteStrategy().getWriteMode());
                boolean isDm = "DM8".equalsIgnoreCase(tgtDialect.dbType());
                boolean hasIdentityCol = false;
                if (isDm) {
                    for (ColumnMeta om : orderedMetas) {
                        if (om != null && om.isAutoIncrement()) {
                            hasIdentityCol = true;
                            break;
                        }
                    }
                }
                boolean identityInsertEnabled = false;
                if (isDm && hasIdentityCol) {
                    try (Statement idSt = tgtConn.createStatement()) {
                        idSt.execute("SET IDENTITY_INSERT " + qualifiedTarget + " ON");
                        identityInsertEnabled = true;
                    } catch (SQLException ignored) {
                    }
                }

                int cap = Math.min(envelopes.size(), Math.max(1, maxRows));
                try (PreparedStatement ps = tgtConn.prepareStatement(insertSql)) {
                    try { ps.setQueryTimeout(10); } catch (Throwable ignored) {}
                    for (int idx = 0; idx < cap; idx++) {
                        SandboxRowEnvelope env = envelopes.get(idx);
                        Savepoint sp = null;
                        try {
                            sp = tgtConn.setSavepoint();
                        } catch (SQLException ignored) {
                            // Some drivers may not support savepoints; proceed safely inside outer rollback
                        }
                        try {
                            bindSandboxRow(ps, env.row, orderedMetas);
                            ps.executeUpdate();
                            result.setSandboxWriteOkCount(result.getSandboxWriteOkCount() + 1);
                            if (sp != null) {
                                try { tgtConn.releaseSavepoint(sp); } catch (SQLException ignored) {}
                            }
                        } catch (SQLException rowEx) {
                            if (sp != null) {
                                try { tgtConn.rollback(sp); } catch (SQLException ignored) {}
                                try { tgtConn.releaseSavepoint(sp); } catch (SQLException ignored) {}
                            }
                            String errType = GenericJdbcBulkWriter.JdbcBatchSession.classifySqlError(rowEx);
                            if ("UNIQUE_CONFLICT".equals(errType) && (skipDup || isUpsert)) {
                                result.setSandboxSkippedDuplicateCount(result.getSandboxSkippedDuplicateCount() + 1);
                                continue;
                            }
                            result.setSandboxWriteFailCount(result.getSandboxWriteFailCount() + 1);
                            RowError err = new RowError();
                            err.setRowIndex(env.rowNum);
                            err.setTargetId(tKey);
                            err.setColumnName(inferColumnFromDbError(rowEx.getMessage(), fms));
                            err.setSource("SANDBOX_DB");
                            err.setMessage("[目标库真写拦截 · " + errType + "] " + sanitizeDbMsg(rowEx.getMessage()));
                            result.getSandboxErrors().add(err);
                            result.getErrors().add(err);
                        }
                    }
                } finally {
                    if (identityInsertEnabled) {
                        try (Statement idSt = tgtConn.createStatement()) {
                            idSt.execute("SET IDENTITY_INSERT " + qualifiedTarget + " OFF");
                        } catch (SQLException ignored) {
                        }
                    }
                }
            }
        } catch (Exception ex) {
            RowError err = new RowError();
            err.setRowIndex(-1);
            err.setSource("SANDBOX_DB");
            err.setMessage("[目标库事务沙盒初始化失败] " + ex.getMessage());
            result.getSandboxErrors().add(err);
            result.getErrors().add(err);
        } finally {
            if (tgtConn != null) {
                try {
                    tgtConn.rollback();
                    rolledBack = true;
                } catch (SQLException ignored) {
                }
                try {
                    tgtConn.setAutoCommit(origAutoCommit);
                } catch (SQLException ignored) {
                }
                try {
                    tgtConn.close();
                } catch (SQLException ignored) {
                }
            }
            result.setSandboxRolledBack(rolledBack);
        }
    }

    private static void bindSandboxRow(PreparedStatement ps, TargetRow row, List<ColumnMeta> cols) throws SQLException {
        Object[] vals = row.getValues();
        for (int i = 0; i < vals.length; i++) {
            Object v = vals[i];
            if (v == null) {
                ColumnMeta cm = (cols != null && i < cols.size()) ? cols.get(i) : null;
                ps.setNull(i + 1, resolveSandboxJdbcNullType(cm));
            } else if (v instanceof LocalDateTime) {
                ps.setTimestamp(i + 1, Timestamp.valueOf((LocalDateTime) v));
            } else if (v instanceof LocalDate) {
                ps.setDate(i + 1, Date.valueOf((LocalDate) v));
            } else if (v instanceof LocalTime) {
                ps.setTime(i + 1, Time.valueOf((LocalTime) v));
            } else {
                ps.setObject(i + 1, v);
            }
        }
    }

    private static int resolveSandboxJdbcNullType(ColumnMeta cm) {
        if (cm == null) return Types.VARCHAR;
        if (cm.getJdbcType() != 0) return cm.getJdbcType();
        CanonicalType ct = cm.getCanonicalType();
        if (ct == null) return Types.VARCHAR;
        switch (ct) {
            case BOOLEAN: return Types.BOOLEAN;
            case TINYINT:
            case SMALLINT:
            case INT: return Types.INTEGER;
            case BIGINT: return Types.BIGINT;
            case DECIMAL: return Types.NUMERIC;
            case FLOAT:
            case DOUBLE: return Types.DOUBLE;
            case DATE: return Types.DATE;
            case TIME: return Types.TIME;
            case TIMESTAMP:
            case TIMESTAMPTZ: return Types.TIMESTAMP;
            case BYTES:
            case BLOB: return Types.BINARY;
            default: return Types.VARCHAR;
        }
    }

    private static String inferColumnFromTransformError(String msg, List<MappingJobDsl.FieldMappingSpec> fms) {
        if (msg == null || msg.isEmpty()) return null;
        Map<String, String> mappedColsLower = new HashMap<String, String>();
        if (fms != null) {
            for (MappingJobDsl.FieldMappingSpec fm : fms) {
                if (MappingJobDsl.hasTargetCol(fm)) {
                    String c = fm.getTargetCol().trim();
                    mappedColsLower.putIfAbsent(c.toLowerCase(java.util.Locale.ROOT), c);
                }
            }
        }
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("\\[([A-Za-z0-9_\\u4e00-\\u9fa5.$]+)\\]")
                .matcher(msg);
        String firstPlainBracket = null;
        while (m.find()) {
            String token = m.group(1);
            if (token == null || token.isEmpty()) continue;
            if (token.startsWith("$tgt.") || token.startsWith("$ctx.")) {
                continue;
            }
            String candidate = token;
            int dot = token.lastIndexOf('.');
            if (dot > 0 && dot < token.length() - 1) {
                candidate = token.substring(dot + 1);
            }
            if (!mappedColsLower.isEmpty()) {
                String matched = mappedColsLower.get(candidate.toLowerCase(java.util.Locale.ROOT));
                if (matched != null) {
                    return matched;
                }
            }
            if (firstPlainBracket == null && token.indexOf('.') < 0 && token.indexOf('$') < 0) {
                firstPlainBracket = token;
            }
        }
        if (firstPlainBracket != null) {
            return firstPlainBracket;
        }
        return inferColumnFromDbError(msg, fms);
    }

    private static String inferColumnFromDbError(String msg, List<MappingJobDsl.FieldMappingSpec> fms) {
        if (msg == null || msg.isEmpty() || fms == null) return null;
        String upper = msg.toUpperCase();
        String best = null;
        for (MappingJobDsl.FieldMappingSpec fm : fms) {
            if (!MappingJobDsl.hasTargetCol(fm)) continue;
            String c = fm.getTargetCol().trim();
            if (c.length() >= 2 && upper.contains(c.toUpperCase())) {
                if (best == null || c.length() > best.length()) {
                    best = c;
                }
            }
        }
        return best;
    }

    private static String sanitizeDbMsg(String msg) {
        if (msg == null) return "未知数据库约束异常";
        String oneLine = msg.replaceAll("[\\r\\n]+", " ").trim();
        return oneLine.length() > 260 ? oneLine.substring(0, 260) + "…" : oneLine;
    }

    private static class SandboxRowEnvelope {
        final int rowNum;
        final TargetRow row;
        SandboxRowEnvelope(int rowNum, TargetRow row) {
            this.rowNum = rowNum;
            this.row = row;
        }
    }

    private MetadataInspector buildCachedSourceInspector(final Long sourceDsId,
                                                         final String defaultSchema,
                                                         final MappingJobDsl.SourceSpec sourceSpec,
                                                         final MetadataInspector delegate) {
        final Map<String, TableMeta> preloaded = new HashMap<String, TableMeta>();
        if (sourceSpec != null && sourceDsId != null) {
            Map<String, Set<String>> bySchema = new LinkedHashMap<String, Set<String>>();
            String mode = sourceSpec.getMode() != null ? sourceSpec.getMode().toUpperCase() : "SINGLE";
            if ("JOIN".equals(mode)) {
                if (sourceSpec.getBaseTable() != null && sourceSpec.getBaseTable().getTable() != null) {
                    String sc = resolveSchema(sourceSpec.getBaseTable().getSchema(), defaultSchema);
                    bySchema.computeIfAbsent(sc != null ? sc : "", k -> new LinkedHashSet<String>())
                            .add(sourceSpec.getBaseTable().getTable());
                }
                if (sourceSpec.getJoins() != null) {
                    for (MappingJobDsl.JoinSpec j : sourceSpec.getJoins()) {
                        if (j != null && j.getTable() != null) {
                            String sc = resolveSchema(j.getSchema(), defaultSchema);
                            bySchema.computeIfAbsent(sc != null ? sc : "", k -> new LinkedHashSet<String>())
                                    .add(j.getTable());
                        }
                    }
                }
            } else if ("UNION".equals(mode) && sourceSpec.getUnionSources() != null) {
                for (MappingJobDsl.UnionSourceSpec u : sourceSpec.getUnionSources()) {
                    if (u != null && u.getTable() != null) {
                        String sc = resolveSchema(u.getSchema(), defaultSchema);
                        bySchema.computeIfAbsent(sc != null ? sc : "", k -> new LinkedHashSet<String>())
                                .add(u.getTable());
                    }
                }
            }
            for (Map.Entry<String, Set<String>> entry : bySchema.entrySet()) {
                if (entry.getValue().size() > 1) {
                    String sc = entry.getKey().isEmpty() ? null : entry.getKey();
                    Map<String, TableMeta> batch = metadataService.inspectTablesBatch(sourceDsId, sc, entry.getValue());
                    for (Map.Entry<String, TableMeta> me : batch.entrySet()) {
                        preloaded.put(metaCacheKey(sc, me.getKey()), me.getValue());
                    }
                }
            }
        }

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
                if (sourceDsId != null && table != null) {
                    TableMeta hit = preloaded.get(metaCacheKey(schema, table));
                    if (hit != null) {
                        return hit;
                    }
                    try {
                        return metadataService.inspectTable(sourceDsId, schema, table);
                    } catch (Exception ignored) {
                        // Fall back to direct dialect inspector if cached lookup fails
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

    private static String resolveSchema(String schema, String defaultSchema) {
        return (schema != null && !schema.trim().isEmpty()) ? schema.trim() : defaultSchema;
    }

    private static String metaCacheKey(String schema, String table) {
        String s = schema != null ? schema.trim().toUpperCase() : "";
        String t = table != null ? table.trim().toUpperCase() : "";
        return s + "|" + t;
    }

    private void validateIncrementalWatermarkInDryRun(Connection srcConn,
                                                      DbDialect srcDialect,
                                                      MigProject project,
                                                      MappingJobDsl.SourceSpec source,
                                                      DryRunResult result) {
        if (source == null || source.getIncremental() == null || !source.getIncremental().isEnabled()) {
            return;
        }
        MappingJobDsl.IncrementalSpec inc = source.getIncremental();
        String mode = source.getMode() != null ? source.getMode().trim().toUpperCase() : "SINGLE";
        if ("UNION".equals(mode) || "CUSTOM_SQL".equals(mode)) {
            return;
        }
        if (inc.getWatermarkColumn() == null || inc.getWatermarkColumn().trim().isEmpty()) {
            RowError err = new RowError();
            err.setRowIndex(-1);
            err.setSource("WATERMARK");
            err.setMessage("[增量水位线校验失败] 已启用增量同步，但未配置水位线列名");
            result.getErrors().add(err);
            return;
        }
        if (source.getBaseTable() == null || source.getBaseTable().getTable() == null) {
            return;
        }
        MappingJobDsl.TableRef base = source.getBaseTable();
        String baseSchema = resolveSchema(base.getSchema(), project.getSourceSchema());
        String baseAlias = SourceSqlBuilder.validateSafeAlias(
                (base.getAlias() != null && !base.getAlias().trim().isEmpty()) ? base.getAlias().trim() : "t0",
                "source.baseTable.alias");
        String wmColRaw = inc.getWatermarkColumn().trim();
        String qualifiedCol;
        int dot = wmColRaw.indexOf('.');
        if (dot > 0 && dot < wmColRaw.length() - 1) {
            String wmAlias = SourceSqlBuilder.validateSafeAlias(wmColRaw.substring(0, dot).trim(), "incremental.watermarkColumn");
            qualifiedCol = wmAlias + "."
                    + srcDialect.sqlQuoter().quoteIdentifier(wmColRaw.substring(dot + 1).trim());
        } else {
            qualifiedCol = baseAlias + "." + srcDialect.sqlQuoter().quoteIdentifier(wmColRaw);
        }
        StringBuilder probeSql = new StringBuilder();
        probeSql.append("SELECT MAX(").append(qualifiedCol).append(") FROM ")
                .append(srcDialect.sqlQuoter().qualifyTable(baseSchema, base.getTable()))
                .append(" ").append(baseAlias);
        if (source.getJoins() != null && !source.getJoins().isEmpty()) {
            int jIdx = 1;
            for (MappingJobDsl.JoinSpec j : source.getJoins()) {
                if (j == null || j.getTable() == null || j.getTable().trim().isEmpty()) {
                    jIdx++;
                    continue;
                }
                String jSchema = resolveSchema(j.getSchema(), project.getSourceSchema());
                String jAlias = SourceSqlBuilder.validateSafeAlias(
                        (j.getAlias() != null && !j.getAlias().trim().isEmpty()) ? j.getAlias().trim() : ("t" + jIdx),
                        "source.joins[].alias");
                String jType = j.getType() != null ? j.getType().trim().toUpperCase() : "LEFT_JOIN";
                String joinKw = ("INNER_JOIN".equals(jType) || "INNER JOIN".equals(jType)) ? " INNER JOIN "
                        : (("RIGHT_JOIN".equals(jType) || "RIGHT JOIN".equals(jType)) ? " RIGHT JOIN " : " LEFT JOIN ");
                probeSql.append(joinKw)
                        .append(srcDialect.sqlQuoter().qualifyTable(jSchema, j.getTable().trim()))
                        .append(" ").append(jAlias);
                if (j.getOn() != null && !j.getOn().trim().isEmpty()) {
                    SourceSqlBuilder.validateReadOnlyFragment(j.getOn(), "joins[].on");
                    probeSql.append(" ON ").append(j.getOn().trim());
                }
                jIdx++;
            }
        }
        if (source.getWhereClause() != null && !source.getWhereClause().trim().isEmpty()) {
            SourceSqlBuilder.validateReadOnlyFragment(source.getWhereClause(), "source.whereClause");
            probeSql.append(" WHERE (").append(source.getWhereClause().trim()).append(") AND 1=0");
        } else {
            probeSql.append(" WHERE 1=0");
        }
        boolean origRo = false;
        boolean roChanged = false;
        try {
            origRo = srcConn.isReadOnly();
            if (!origRo) {
                srcConn.setReadOnly(true);
                roChanged = true;
            }
        } catch (Throwable ignored) {
        }
        try (Statement st = srcConn.createStatement()) {
            try { st.setQueryTimeout(5); } catch (Throwable ignored) {}
            try (ResultSet rs = st.executeQuery(probeSql.toString())) {
                // Schema/SQL validation succeeded
            }
        } catch (Exception ex) {
            RowError err = new RowError();
            err.setRowIndex(-1);
            err.setSource("WATERMARK");
            err.setColumnName(wmColRaw);
            err.setMessage("[增量水位线校验失败] 水位线列或过滤 SQL 无效 (" + wmColRaw + "): " + sanitizeDbMsg(ex.getMessage()));
            result.getErrors().add(err);
        } finally {
            if (roChanged) {
                try {
                    srcConn.setReadOnly(origRo);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static boolean needsSequenceAllocator(MappingJobDsl dsl, MappingJobDsl.TargetTableSpec ts) {
        for (MappingJobDsl.FieldMappingSpec fm : MappingJobDsl.effectiveFieldMappings(ts)) {
            if (fm.getExpr() != null && fm.getExpr().contains("seqNext")) {
                return true;
            }
        }
        if (dsl != null && dsl.getContextVars() != null) {
            for (MappingJobDsl.ContextVarSpec cv : dsl.getContextVars()) {
                if (cv != null && cv.getExpr() != null && cv.getExpr().contains("seqNext")) {
                    return true;
                }
            }
        }
        return false;
    }

    private static String resolveTargetPkCol(MappingJobDsl.TargetTableSpec ts, TableMeta tm) {
        if (ts != null && ts.getPkStrategy() != null && ts.getPkStrategy().getPkColumn() != null
                && !ts.getPkStrategy().getPkColumn().trim().isEmpty()) {
            return ts.getPkStrategy().getPkColumn().trim();
        }
        if (tm != null && tm.getPrimaryKeys() != null && !tm.getPrimaryKeys().isEmpty()) {
            return tm.getPrimaryKeys().get(0);
        }
        if (tm != null && tm.getColumns() != null) {
            for (ColumnMeta c : tm.getColumns()) {
                if (c != null && c.isAutoIncrement()) {
                    return c.getName();
                }
            }
        }
        return null;
    }

    private static boolean containsFunctionCall(String expr, String fnName) {
        return expr != null && expr.contains(fnName);
    }

    private static boolean contextVarsContain(List<MappingJobDsl.ContextVarSpec> contextVars, String fnName) {
        if (contextVars == null) return false;
        for (MappingJobDsl.ContextVarSpec cv : contextVars) {
            if (cv != null && cv.getExpr() != null && cv.getExpr().contains(fnName)) {
                return true;
            }
        }
        return false;
    }

    private static boolean dslUsesIdLookup(MappingJobDsl dsl) {
        if (dsl == null) return false;
        if (contextVarsContain(dsl.getContextVars(), "idLookup")) {
            return true;
        }
        if (dsl.getTargets() != null) {
            for (MappingJobDsl.TargetTableSpec ts : dsl.getTargets()) {
                if (ts == null) continue;
                if (containsFunctionCall(ts.getRouteCondition(), "idLookup")) {
                    return true;
                }
                for (MappingJobDsl.FieldMappingSpec fm : MappingJobDsl.effectiveFieldMappings(ts)) {
                    if (containsFunctionCall(fm.getExpr(), "idLookup")) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private DryRunIdMapStore openDryRunIdMapStore(Long projectId) {
        IdMapStore realStore = null;
        boolean ownsRealStore = false;
        if (projectId != null && batchOrchestrator != null) {
            realStore = batchOrchestrator.getActiveProjectIdMapStore(projectId);
            if (realStore == null) {
                try {
                    Path projectDir = batchOrchestrator.getProjectIdMapDir(projectId);
                    if (projectDir != null && Files.exists(projectDir.resolve("idmap.db"))) {
                        realStore = new IdMapStore(projectDir);
                        ownsRealStore = true;
                    }
                } catch (Exception ignored) {
                    // Fall back to synthetic IDs cleanly if file is locked or unreadable
                }
            }
        }
        try {
            Path tempDir = Files.createTempDirectory("mig-dryrun-idmap-");
            return new DryRunIdMapStore(tempDir, realStore, ownsRealStore);
        } catch (Exception e) {
            if (ownsRealStore && realStore != null) {
                realStore.close();
            }
            return null;
        }
    }

    /**
     * Dry-run IdMapStore adapter: queries the real project IdMapStore when present,
     * and falls back to deterministic synthetic preview IDs (900001+) so dry-run never triggers false NOT_NULL errors.
     */
    private static final class DryRunIdMapStore extends IdMapStore {
        private final Path tempDir;
        private final IdMapStore delegate;
        private final boolean closeDelegate;
        private final Map<String, Object> syntheticCache = new ConcurrentHashMap<String, Object>();
        private final AtomicLong syntheticSeq = new AtomicLong(900001L);

        DryRunIdMapStore(Path tempDir, IdMapStore delegate, boolean closeDelegate) {
            super(tempDir);
            this.tempDir = tempDir;
            this.delegate = delegate;
            this.closeDelegate = closeDelegate;
        }

        @Override
        public void put(String domain, String oldKey, Long newId) {
            if (domain == null || oldKey == null || newId == null) return;
            syntheticCache.put(domain.trim().toUpperCase() + "|" + oldKey, newId);
        }

        public void putValue(String domain, String oldKey, Object newVal) {
            if (domain == null || oldKey == null || newVal == null) return;
            syntheticCache.put(domain.trim().toUpperCase() + "|" + oldKey, newVal);
        }

        @Override
        public Long get(String domain, String oldKey) {
            if (domain == null || oldKey == null) return null;
            String k = domain.trim().toUpperCase() + "|" + oldKey;
            Object cached = syntheticCache.get(k);
            if (cached instanceof Long) {
                return (Long) cached;
            }
            if (delegate != null) {
                try {
                    Long real = delegate.get(domain, oldKey);
                    if (real != null) {
                        return real;
                    }
                } catch (Exception ignored) {
                }
            }
            Object synth = syntheticCache.computeIfAbsent(k, x -> Long.valueOf(syntheticSeq.getAndIncrement()));
            return synth instanceof Long ? (Long) synth : Long.valueOf(syntheticSeq.getAndIncrement());
        }

        public Object getValue(String domain, String oldKey) {
            if (domain == null || oldKey == null) return null;
            String k = domain.trim().toUpperCase() + "|" + oldKey;
            Object cached = syntheticCache.get(k);
            if (cached != null) {
                return cached;
            }
            if (delegate != null) {
                try {
                    Method m = delegate.getClass().getMethod("getValue", String.class, String.class);
                    Object real = m.invoke(delegate, domain, oldKey);
                    if (real != null) {
                        return real;
                    }
                } catch (NoSuchMethodException nsme) {
                    try {
                        Long real = delegate.get(domain, oldKey);
                        if (real != null) {
                            return real;
                        }
                    } catch (Exception ignored) {
                    }
                } catch (Exception ignored) {
                }
            }
            return syntheticCache.computeIfAbsent(k, x -> Long.valueOf(syntheticSeq.getAndIncrement()));
        }

        @Override
        public void close() {
            super.close();
            if (closeDelegate && delegate != null) {
                try {
                    delegate.close();
                } catch (Exception ignored) {
                }
            }
            if (tempDir != null) {
                try {
                    java.util.stream.Stream<Path> walk = Files.walk(tempDir);
                    try {
                        List<Path> paths = new ArrayList<Path>();
                        walk.forEach(paths::add);
                        Collections.reverse(paths);
                        for (Path p : paths) {
                            Files.deleteIfExists(p);
                        }
                    } finally {
                        walk.close();
                    }
                } catch (Exception ignored) {
                }
            }
        }
    }

    private void validateNullability(int rowNum, String targetId, Map<String, Object> rowMap,
                                     List<ColumnMeta> targetCols, DryRunResult result) {
        if (targetCols == null) return;
        for (ColumnMeta cm : targetCols) {
            if (!cm.isNullable() && !cm.isAutoIncrement() && cm.getDefaultValue() == null) {
                Object v = rowMap.get(cm.getName());
                if (v == null) {
                    RowError err = new RowError();
                    err.setRowIndex(rowNum);
                    err.setTargetId(targetId);
                    err.setColumnName(cm.getName());
                    err.setMessage("目标列 [" + cm.getName() + "] 不可为空 (NOT NULL)");
                    result.getErrors().add(err);
                }
            }
        }
    }

    @Data
    public static class DryRunResult {
        private String sampleSql;
        private List<String> sourceColumns = new ArrayList<String>();
        private List<Map<String, Object>> sourceRows = new ArrayList<Map<String, Object>>();
        private Map<String, TargetPreview> targets = new LinkedHashMap<String, TargetPreview>();
        private List<RowError> errors = new ArrayList<RowError>();
        private boolean sandboxWriteExecuted;
        private boolean sandboxRolledBack;
        private int sandboxWriteOkCount;
        private int sandboxWriteFailCount;
        private int sandboxSkippedDuplicateCount;
        private List<RowError> sandboxErrors = new ArrayList<RowError>();
        private List<TargetLookupCache.LookupDiagnosticsSnapshot> lookupDiagnostics =
                new ArrayList<TargetLookupCache.LookupDiagnosticsSnapshot>();
    }

    @Data
    public static class TargetPreview {
        private String targetId;
        private String tableName;
        private List<String> columns = new ArrayList<String>();
        private List<Map<String, Object>> previewRows = new ArrayList<Map<String, Object>>();
        private Map<Integer, List<Map<String, Object>>> previewRowsBySourceRow =
                new LinkedHashMap<Integer, List<Map<String, Object>>>();
        private List<Integer> skippedSourceRows = new ArrayList<Integer>();
        private int skippedCount;
    }

    @Data
    public static class RowError {
        private int rowIndex;
        private String targetId;
        private String columnName;
        private String source;
        private String message;
    }
}
