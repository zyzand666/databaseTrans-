package com.company.migrator.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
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
import com.company.migrator.entity.MigExecBatch;
import com.company.migrator.entity.MigExecJobRun;
import com.company.migrator.entity.MigProject;
import com.company.migrator.mapper.MigExecBatchMapper;
import com.company.migrator.mapper.MigExecJobRunMapper;
import com.company.migrator.spi.DbDialect;
import com.company.migrator.spi.DialectRegistry;
import com.company.migrator.spi.MetadataInspector;
import com.company.migrator.spi.TableWriteSession;
import com.company.migrator.spi.model.CanonicalType;
import com.company.migrator.spi.model.ColumnMeta;
import com.company.migrator.spi.model.RowData;
import com.company.migrator.spi.model.RowSchema;
import com.company.migrator.spi.model.SequenceMeta;
import com.company.migrator.spi.model.TableMeta;
import com.company.migrator.spi.model.TableSummary;
import com.company.migrator.spi.model.TargetRow;
import com.company.migrator.spi.model.TargetWriteSpec;
import com.company.migrator.spi.model.WriteBatchResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Blob;
import java.sql.Clob;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Time;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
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
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.function.Function;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

/**
 * 千万级 O(1) 内存异构分桶指纹核对 + Merkle 二分下钻定位差异行 + 一键精准修复服务：
 * 1. 全下推 DB 单次扫描 GROUP BY 分桶聚合（O(1) JVM 内存，最多返回 64 个桶摘要，零 OOM 风险）；
 * 2. Merkle 递归二分下钻（O(log N) 剪枝，对正常子树即时剪枝，仅对差异子树下钻到 <= 200 行叶子层并用 TransformEngine 计算理论期望值逐字段比对）；
 * 3. 一键精准修复（按差异主键从源库精确点查 -> TransformEngine 重算 -> 目标库 BulkWriter UPSERT 覆写/补录，自动回退 INSERT/UPDATE 并落审计日志）。
 */
@Slf4j
@Service
public class BucketFingerprintVerifyService {

    private static final int DEFAULT_BUCKET_COUNT = 16;
    private static final int MIN_BUCKET_COUNT = 4;
    private static final int MAX_BUCKET_COUNT = 64;
    private static final int MAX_NUMERIC_COLS = 6;
    private static final int MAX_TEXT_COLS = 6;
    private static final int BISECT_LEAF_THRESHOLD = 200;
    private static final int MAX_BISECT_DEPTH = 12;
    private static final int MAX_LEAF_FETCH_LIMIT = 2000;
    private static final int DEFAULT_MAX_DIFF_ROWS = 100;
    private static final int MAX_ALLOWED_DIFF_ROWS = 500;
    private static final int MAX_REPAIR_PKS = 2000;
    private static final int REPAIR_CHUNK_SIZE = 200;
    private static final int QUERY_TIMEOUT_SECONDS = 120;
    private static final BigDecimal SUM_TOLERANCE = new BigDecimal("0.0001");
    private static final DateTimeFormatter DT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final char[] HEX_CHARS = "0123456789abcdef".toCharArray();

    private final MigExecBatchMapper batchMapper;
    private final MigExecJobRunMapper jobRunMapper;
    private final ProjectService projectService;
    private final DatasourceService datasourceService;
    private final MetadataService metadataService;
    private final DictService dictService;
    private final DynamicDataSourceManager dsManager;
    private final DialectRegistry dialectRegistry;
    private final BatchOrchestrator batchOrchestrator;
    private final AuditLogService auditLogService;
    private final ObjectMapper objectMapper;
    private final TransformEngine transformEngine;
    private final ExecutorService ioExecutor;

    public BucketFingerprintVerifyService(
            MigExecBatchMapper batchMapper,
            MigExecJobRunMapper jobRunMapper,
            ProjectService projectService,
            DatasourceService datasourceService,
            MetadataService metadataService,
            DictService dictService,
            DynamicDataSourceManager dsManager,
            DialectRegistry dialectRegistry,
            BatchOrchestrator batchOrchestrator,
            AuditLogService auditLogService,
            ObjectMapper objectMapper,
            SnowflakeIdGenerator snowflakeIdGenerator,
            @Qualifier("controlPlaneIoExecutor") ExecutorService ioExecutor) {
        this.batchMapper = batchMapper;
        this.jobRunMapper = jobRunMapper;
        this.projectService = projectService;
        this.datasourceService = datasourceService;
        this.metadataService = metadataService;
        this.dictService = dictService;
        this.dsManager = dsManager;
        this.dialectRegistry = dialectRegistry;
        this.batchOrchestrator = batchOrchestrator;
        this.auditLogService = auditLogService;
        this.objectMapper = objectMapper;
        this.transformEngine = new TransformEngine(
                snowflakeIdGenerator != null ? snowflakeIdGenerator : new SnowflakeIdGenerator(5L));
        this.ioExecutor = ioExecutor;
    }

    // =========================================================================
    // 1. O(1) Memory DB-Pushed Bucket Fingerprint Verification
    // =========================================================================

    public BucketVerifyBatchResult runBucketVerify(Long batchId, BucketVerifyReq req) {
        long startNs = System.nanoTime();
        MigExecBatch batch = requireBatch(batchId);
        MigProject project = projectService.getById(batch.getProjectId());
        MigDatasource srcDs = datasourceService.getEntityRaw(project.getSourceDsId());
        MigDatasource tgtDs = datasourceService.getEntityRaw(project.getTargetDsId());
        DbDialect srcDialect = dialectRegistry.get(srcDs.getDbType());
        DbDialect tgtDialect = dialectRegistry.get(tgtDs.getDbType());

        int bucketCount = clamp(req != null && req.getBucketCount() != null ? req.getBucketCount() : DEFAULT_BUCKET_COUNT,
                MIN_BUCKET_COUNT, MAX_BUCKET_COUNT);
        String filterJobCode = req != null && req.getJobCode() != null && !req.getJobCode().trim().isEmpty()
                ? req.getJobCode().trim() : null;
        String filterTargetTable = req != null && req.getTargetTable() != null && !req.getTargetTable().trim().isEmpty()
                ? req.getTargetTable().trim() : null;
        Set<String> requestedCompareCols = normalizeLowerSet(req != null ? req.getCompareColumns() : null);

        List<MigExecJobRun> jobRuns = jobRunMapper.selectList(
                new LambdaQueryWrapper<MigExecJobRun>()
                        .eq(MigExecJobRun::getBatchId, batchId)
                        .orderByAsc(MigExecJobRun::getId));

        BucketVerifyBatchResult result = new BucketVerifyBatchResult();
        result.setBatchId(batch.getId());
        result.setBatchNo(batch.getBatchNo());
        result.setBucketCount(bucketCount);
        result.setSourceDbType(srcDs.getDbType());
        result.setTargetDbType(tgtDs.getDbType());

        if (jobRuns == null || jobRuns.isEmpty()) {
            result.setElapsedMs(elapsedMs(startNs));
            return result;
        }

        // Parse jobRuns & collect schemas/tables for metadata prewarm
        List<JobTargetCandidate> candidates = new ArrayList<JobTargetCandidate>();
        Map<String, Set<String>> srcTablesBySchema = new LinkedHashMap<String, Set<String>>();
        Map<String, Set<String>> tgtTablesBySchema = new LinkedHashMap<String, Set<String>>();

        for (MigExecJobRun jr : jobRuns) {
            if (filterJobCode != null && !filterJobCode.equalsIgnoreCase(jr.getJobCode())) {
                continue;
            }
            if (jr.getDslSnapshotJson() == null || jr.getDslSnapshotJson().trim().isEmpty()) {
                continue;
            }
            MappingJobDsl dsl;
            try {
                dsl = objectMapper.readValue(jr.getDslSnapshotJson(), MappingJobDsl.class);
            } catch (Exception ex) {
                log.warn("解析分桶核验任务快照失败 job={}: {}", jr.getJobCode(), ex.getMessage());
                continue;
            }
            if (dsl == null || dsl.getTargets() == null || dsl.getTargets().isEmpty()) {
                continue;
            }
            boolean matchedAnyTarget = false;
            for (MappingJobDsl.TargetTableSpec ts : dsl.getTargets()) {
                if (ts == null || ts.getTable() == null || ts.getTable().trim().isEmpty()) {
                    continue;
                }
                if (filterTargetTable != null && !filterTargetTable.equalsIgnoreCase(ts.getTable().trim())) {
                    continue;
                }
                matchedAnyTarget = true;
                candidates.add(new JobTargetCandidate(jr, dsl, ts));
                String tSchema = resolveSchema(ts.getSchema(), project.getTargetSchema());
                tgtTablesBySchema.computeIfAbsent(tSchema != null ? tSchema : "", k -> new LinkedHashSet<String>())
                        .add(ts.getTable().trim());
            }
            if (matchedAnyTarget) {
                collectSourceTables(dsl, project.getSourceSchema(), srcTablesBySchema);
            }
        }

        if (candidates.isEmpty()) {
            result.setElapsedMs(elapsedMs(startNs));
            return result;
        }

        // Parallel metadata prewarm
        final Map<String, TableMeta> srcMetaCache = new ConcurrentHashMap<String, TableMeta>();
        final Map<String, TableMeta> tgtMetaCache = new ConcurrentHashMap<String, TableMeta>();
        prewarmMetadata(srcDs, tgtDs, srcTablesBySchema, tgtTablesBySchema, srcMetaCache, tgtMetaCache);

        final MetadataInspector cachedSrcInspector = new CachedMetadataInspector(
                srcDialect.metadataInspector(), srcMetaCache, project.getSourceSchema());

        // Run candidate table verifications in parallel via shared controlPlaneIoExecutor
        // Avoid nested submit+get on the same pool (allowNestedParallel=false when submitted to ioExecutor)
        final boolean singleCandidate = (candidates.size() == 1 || ioExecutor == null);
        List<Future<TableBucketVerifyResult>> futures = new ArrayList<Future<TableBucketVerifyResult>>(candidates.size());
        for (final JobTargetCandidate candidate : candidates) {
            if (singleCandidate) {
                TableBucketVerifyResult tr = verifySingleTargetBuckets(
                        project, srcDs, tgtDs, srcDialect, tgtDialect,
                        cachedSrcInspector, tgtMetaCache, candidate,
                        bucketCount, requestedCompareCols, true);
                result.getTables().add(tr);
            } else {
                futures.add(ioExecutor.submit(new Callable<TableBucketVerifyResult>() {
                    @Override
                    public TableBucketVerifyResult call() {
                        return verifySingleTargetBuckets(
                                project, srcDs, tgtDs, srcDialect, tgtDialect,
                                cachedSrcInspector, tgtMetaCache, candidate,
                                bucketCount, requestedCompareCols, false);
                    }
                }));
            }
        }
        for (Future<TableBucketVerifyResult> f : futures) {
            try {
                result.getTables().add(f.get());
            } catch (ExecutionException ee) {
                Throwable cause = ee.getCause();
                if (cause instanceof BizException) {
                    throw (BizException) cause;
                }
                throw new BizException(ErrorCode.ENGINE_ERR,
                        "分桶指纹核对失败: " + (cause != null ? cause.getMessage() : ee.getMessage()), cause);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new BizException(ErrorCode.ENGINE_ERR, "分桶指纹核对被中断", ie);
            }
        }

        // Aggregate summary counters
        int verifiedTables = 0;
        int passedTables = 0;
        int mismatchTables = 0;
        int skippedTables = 0;
        int totalBuckets = 0;
        int mismatchBuckets = 0;
        long totalSourceRows = 0L;
        long totalTargetRows = 0L;

        for (TableBucketVerifyResult t : result.getTables()) {
            if ("SKIPPED".equals(t.getStatus())) {
                skippedTables++;
                continue;
            }
            verifiedTables++;
            totalBuckets += t.getBuckets().size();
            mismatchBuckets += t.getMismatchBucketCount();
            totalSourceRows += t.getSourceTotalRows();
            totalTargetRows += t.getTargetTotalRows();
            if (t.isPassed()) {
                passedTables++;
            } else {
                mismatchTables++;
            }
        }

        result.setVerifiedTableCount(verifiedTables);
        result.setPassedTableCount(passedTables);
        result.setMismatchTableCount(mismatchTables);
        result.setSkippedTableCount(skippedTables);
        result.setTotalBucketCount(totalBuckets);
        result.setMismatchBucketCount(mismatchBuckets);
        result.setTotalSourceRows(totalSourceRows);
        result.setTotalTargetRows(totalTargetRows);
        result.setAllPassed(verifiedTables > 0 && mismatchTables == 0);
        result.setElapsedMs(elapsedMs(startNs));
        return result;
    }

    private TableBucketVerifyResult verifySingleTargetBuckets(
            MigProject project,
            MigDatasource srcDs,
            MigDatasource tgtDs,
            DbDialect srcDialect,
            DbDialect tgtDialect,
            MetadataInspector cachedSrcInspector,
            Map<String, TableMeta> tgtMetaCache,
            JobTargetCandidate candidate,
            int bucketCount,
            Set<String> requestedCompareCols,
            boolean allowNestedParallel) {
        long tStart = System.nanoTime();
        MigExecJobRun jr = candidate.jobRun;
        MappingJobDsl dsl = candidate.dsl;
        MappingJobDsl.TargetTableSpec ts = candidate.targetSpec;

        TableBucketVerifyResult res = new TableBucketVerifyResult();
        res.setJobRunId(jr.getId());
        res.setJobCode(jr.getJobCode());
        res.setJobName(dsl.getJobName() != null ? dsl.getJobName() : jr.getJobCode());
        res.setTargetTable(ts.getTable());
        String targetSchema = resolveSchema(ts.getSchema(), project.getTargetSchema());
        res.setTargetSchema(targetSchema);

        // Guard conditions for 1:1 bucketable primary-key correspondence
        if (ts.getRowExplode() != null && ts.getRowExplode().isEnabled()) {
            return markSkipped(res, "目标表启用了一拆多行（列转多行），源与目标非 1:1 主键对应", tStart);
        }
        String rc = ts.getRouteCondition();
        if (rc != null && !rc.trim().isEmpty() && !"true".equalsIgnoreCase(rc.trim())) {
            return markSkipped(res, "目标表配置了条件分流路由，暂不支持全源表直连分桶比对", tStart);
        }
        if (dsl.getSource() != null && dsl.getSource().getIncremental() != null
                && dsl.getSource().getIncremental().isEnabled()) {
            return markSkipped(res, "增量水位迁移任务仅同步局部增量窗口，暂不支持全表分桶对账", tStart);
        }

        try (Connection srcConn = dsManager.getConnection(srcDs);
             Connection tgtConn = dsManager.getConnection(tgtDs)) {

            ResolvedTableContext ctx = resolveTableContext(
                    project, srcConn, tgtConn, srcDialect, tgtDialect,
                    cachedSrcInspector, tgtMetaCache, dsl, ts, requestedCompareCols);
            if (ctx.skipReason != null) {
                return markSkipped(res, ctx.skipReason, tStart);
            }

            res.setPkColumn(ctx.tgtPkCol);
            res.setSourcePkAlias(ctx.srcPkAlias);
            res.setPkIsNumeric(ctx.pkIsNumeric);
            for (CompareColPair cp : ctx.numericCols) {
                res.getCompareColumns().add(cp.targetCol);
            }
            for (CompareColPair cp : ctx.textCols) {
                res.getCompareColumns().add(cp.targetCol);
            }
            res.getSkippedTransformColumns().addAll(ctx.skippedTransformCols);

            // Step 1: Query MIN(pk), MAX(pk), COUNT(*) on source and target
            final BoundsResult[] boundsPair = queryMinMaxCountParallel(srcConn, tgtConn, ctx, allowNestedParallel);
            BoundsResult srcBounds = boundsPair[0];
            BoundsResult tgtBounds = boundsPair[1];

            res.setSourceTotalRows(srcBounds.count);
            res.setTargetTotalRows(tgtBounds.count);

            if (srcBounds.count == 0L && tgtBounds.count == 0L) {
                res.setStatus("PASS");
                res.setPassed(true);
                res.setExecutionMode("SINGLE_SCAN_GROUP_BY");
                res.setElapsedMs(elapsedMs(tStart));
                return res;
            }

            // Step 2: Build disjoint bucket intervals [minPk, maxPk]
            List<BucketInterval> intervals = buildBucketIntervals(
                    srcConn, tgtConn, ctx, srcBounds, tgtBounds, bucketCount);
            if (intervals.isEmpty()) {
                res.setStatus("PASS");
                res.setPassed(true);
                res.setElapsedMs(elapsedMs(tStart));
                return res;
            }

            res.setGlobalMinPk(intervals.get(0).minPk);
            res.setGlobalMaxPk(intervals.get(intervals.size() - 1).maxPk);

            // Step 3: Pushdown O(1) memory bucket aggregation on source and target
            final boolean[] fallbackUsed = new boolean[] { false };
            Map<Integer, BucketAgg> srcAggs;
            Map<Integer, BucketAgg> tgtAggs;
            try {
                Object[] pair = queryAllBucketsParallel(srcConn, tgtConn, ctx, intervals, allowNestedParallel);
                @SuppressWarnings("unchecked")
                Map<Integer, BucketAgg> sa = (Map<Integer, BucketAgg>) pair[0];
                @SuppressWarnings("unchecked")
                Map<Integer, BucketAgg> ta = (Map<Integer, BucketAgg>) pair[1];
                srcAggs = sa;
                tgtAggs = ta;
            } catch (Exception pushEx) {
                log.warn("单次扫描 CASE 分桶下推回退为区间分桶查询 table={}: {}", ts.getTable(), pushEx.getMessage());
                fallbackUsed[0] = true;
                srcAggs = queryBucketsByRangeFallback(srcDs, ctx, intervals, true, allowNestedParallel);
                tgtAggs = queryBucketsByRangeFallback(tgtDs, ctx, intervals, false, allowNestedParallel);
            }

            res.setExecutionMode(fallbackUsed[0] ? "PARALLEL_RANGE_FALLBACK" : "SINGLE_SCAN_GROUP_BY");

            // Step 4: Compare source vs target bucket fingerprints
            int matchedCount = 0;
            int mismatchCount = 0;
            int emptyCount = 0;
            Set<String> collationWarnCols = new LinkedHashSet<String>();
            for (int i = 0; i < intervals.size(); i++) {
                BucketInterval iv = intervals.get(i);
                BucketAgg sa = srcAggs.get(i);
                BucketAgg ta = tgtAggs.get(i);
                if (sa == null) sa = BucketAgg.empty(ctx.numericCols.size(), ctx.textCols.size());
                if (ta == null) ta = BucketAgg.empty(ctx.numericCols.size(), ctx.textCols.size());

                BucketFingerprintItem item = compareBucketAgg(iv, sa, ta, ctx, collationWarnCols);
                res.getBuckets().add(item);
                if ("EMPTY".equals(item.getStatus())) {
                    emptyCount++;
                } else if ("MATCH".equals(item.getStatus())) {
                    matchedCount++;
                } else {
                    mismatchCount++;
                }
            }
            if (!collationWarnCols.isEmpty()) {
                res.getWarnings().add("跨库方言 (" + srcDialect.dbType() + " → " + tgtDialect.dbType()
                        + ") 文本排序规则存在差异，列 [" + joinStrings(collationWarnCols, ", ")
                        + "] 仅 MIN/MAX 文本序不同，已按行数、字符总长、空值与长度极值一致兼容通过");
            }

            res.setMatchedBucketCount(matchedCount);
            res.setMismatchBucketCount(mismatchCount);
            res.setEmptyBucketCount(emptyCount);
            res.setPassed(mismatchCount == 0 && srcBounds.count == tgtBounds.count);
            res.setStatus(res.isPassed() ? "PASS" : "MISMATCH");
            res.setElapsedMs(elapsedMs(tStart));
            return res;
        } catch (Exception ex) {
            log.warn("分桶指纹核对表 {} 失败: {}", ts.getTable(), ex.getMessage(), ex);
            res.setStatus("ERROR");
            res.setPassed(false);
            res.setErrorMessage(ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName());
            res.setElapsedMs(elapsedMs(tStart));
            return res;
        }
    }

    // =========================================================================
    // 2. Merkle Recursive Bisect Drill-Down (O(log N) Pruning)
    // =========================================================================

    public BisectResult bisectBucket(Long batchId, BisectReq req) {
        long startNs = System.nanoTime();
        if (req == null || isBlank(req.getTargetTable()) || isBlank(req.getMinPk()) || isBlank(req.getMaxPk())) {
            throw new BizException(ErrorCode.INVALID_PARAM, "targetTable、minPk、maxPk 不能为空");
        }
        MigExecBatch batch = requireBatch(batchId);
        MigProject project = projectService.getById(batch.getProjectId());
        MigDatasource srcDs = datasourceService.getEntityRaw(project.getSourceDsId());
        MigDatasource tgtDs = datasourceService.getEntityRaw(project.getTargetDsId());
        DbDialect srcDialect = dialectRegistry.get(srcDs.getDbType());
        DbDialect tgtDialect = dialectRegistry.get(tgtDs.getDbType());

        int maxDiffRows = clamp(req.getMaxDiffRows() != null ? req.getMaxDiffRows() : DEFAULT_MAX_DIFF_ROWS,
                1, MAX_ALLOWED_DIFF_ROWS);
        boolean minInclusive = req.getMinInclusive() == null || req.getMinInclusive().booleanValue();
        boolean maxInclusive = req.getMaxInclusive() == null || req.getMaxInclusive().booleanValue();

        JobTargetCandidate candidate = locateJobTargetCandidate(batchId, req.getJobCode(), req.getTargetTable());
        final Map<String, Map<String, String>> projectDicts = dictService.loadProjectDicts(project.getId());

        return batchOrchestrator.withProjectIdMapIfExists(project.getId(), new Function<IdMapStore, BisectResult>() {
            @Override
            public BisectResult apply(IdMapStore idMapStore) {
                try (Connection srcConn = dsManager.getConnection(srcDs);
                     Connection tgtConn = dsManager.getConnection(tgtDs)) {
                    Map<String, TableMeta> tgtMetaCache = new HashMap<String, TableMeta>();
                    String tSchema = resolveSchema(candidate.targetSpec.getSchema(), project.getTargetSchema());
                    TableMeta tm = metadataService.inspectTable(tgtDs.getId(), tSchema, candidate.targetSpec.getTable());
                    if (tm != null) {
                        tgtMetaCache.put(schemaTableKey(tSchema, candidate.targetSpec.getTable()), tm);
                    }
                    ResolvedTableContext ctx = resolveTableContext(
                            project, srcConn, tgtConn, srcDialect, tgtDialect,
                            srcDialect.metadataInspector(), tgtMetaCache,
                            candidate.dsl, candidate.targetSpec, null);
                    if (ctx.skipReason != null) {
                        throw new BizException(ErrorCode.INVALID_PARAM, ctx.skipReason);
                    }
                    boolean metaPkIsNumeric = ctx.pkIsNumeric;
                    if (req.getPkIsNumeric() != null && !metaPkIsNumeric) {
                        ctx.pkIsNumeric = req.getPkIsNumeric().booleanValue();
                    }
                    String trimmedMinPk = req.getMinPk().trim();
                    String trimmedMaxPk = req.getMaxPk().trim();
                    if (ctx.pkIsNumeric) {
                        validateNumericPkBound(trimmedMinPk, "minPk");
                        validateNumericPkBound(trimmedMaxPk, "maxPk");
                    }

                    TargetLookupCache lookupCache = new TargetLookupCache(dsManager, tgtDs, tgtDialect, tSchema, "targetSql/targetRow");
                    TargetLookupCache sourceLookupCache = new TargetLookupCache(dsManager, srcDs, srcDialect, project.getSourceSchema(), "sourceSql/sourceRow");
                    BisectResult result = new BisectResult();
                    result.setBatchId(batchId);
                    result.setJobCode(candidate.jobRun.getJobCode());
                    result.setTargetTable(candidate.targetSpec.getTable());
                    result.setPkColumn(ctx.tgtPkCol);
                    result.setPkIsNumeric(ctx.pkIsNumeric);
                    result.setMinPk(trimmedMinPk);
                    result.setMaxPk(trimmedMaxPk);

                    BisectState state = new BisectState(maxDiffRows, projectDicts, idMapStore, lookupCache, sourceLookupCache);
                    bisectRecursive(srcConn, tgtConn, ctx,
                            trimmedMinPk, trimmedMaxPk,
                            minInclusive, maxInclusive, 0, -1L, -1L, state, result);

                    result.setTotalSteps(result.getBisectPath().size());
                    result.setPrunedSteps(state.prunedSteps);
                    result.setLeafInspections(state.leafInspections);
                    result.setMaxDepthReached(state.maxDepth);
                    result.setTruncated(state.truncated);
                    result.setLeafTruncated(state.leafTruncated);
                    if (state.leafTruncated) {
                        result.getWarnings().add("叶子区间数据量超过单次拉取上限 (" + MAX_LEAF_FETCH_LIMIT
                                + " 行) 已截断比对，建议继续缩小主键区间下钻或先定向修复后再复核");
                    }
                    int missingCnt = 0;
                    int extraCnt = 0;
                    int mismatchCnt = 0;
                    for (DiffRowItem d : result.getDiffRows()) {
                        if ("MISSING_IN_TARGET".equals(d.getDiffType())) missingCnt++;
                        else if ("EXTRA_IN_TARGET".equals(d.getDiffType())) extraCnt++;
                        else if ("VALUE_MISMATCH".equals(d.getDiffType())) mismatchCnt++;
                    }
                    result.setMissingCount(missingCnt);
                    result.setExtraCount(extraCnt);
                    result.setValueMismatchCount(mismatchCnt);
                    result.setTotalDiffRows(result.getDiffRows().size());
                    result.setElapsedMs(elapsedMs(startNs));
                    return result;
                } catch (BizException be) {
                    throw be;
                } catch (Exception ex) {
                    throw new BizException(ErrorCode.ENGINE_ERR, "Merkle 二分下钻失败: " + ex.getMessage(), ex);
                }
            }
        });
    }

    private void bisectRecursive(
            Connection srcConn,
            Connection tgtConn,
            ResolvedTableContext ctx,
            String minPk,
            String maxPk,
            boolean minInc,
            boolean maxInc,
            int depth,
            long parentSrcCount,
            long parentTgtCount,
            BisectState state,
            BisectResult result) throws Exception {
        if (result.getDiffRows().size() >= state.maxDiffRows) {
            state.truncated = true;
            return;
        }
        if (depth > state.maxDepth) {
            state.maxDepth = depth;
        }
        long stepStart = System.nanoTime();
        BucketInterval range = new BucketInterval(0, minPk, maxPk, minInc, maxInc);

        BucketAgg[] aggs = querySingleRangeAggParallel(srcConn, tgtConn, ctx, range);
        BucketAgg srcAgg = aggs[0];
        BucketAgg tgtAgg = aggs[1];

        BisectStep step = new BisectStep();
        step.setStepIndex(result.getBisectPath().size() + 1);
        step.setDepth(depth);
        step.setMinPk(minPk);
        step.setMaxPk(maxPk);
        step.setRangeLabel((minInc ? "[" : "(") + minPk + ", " + maxPk + (maxInc ? "]" : ")"));
        step.setSourceCount(srcAgg.count);
        step.setTargetCount(tgtAgg.count);

        if (srcAgg.count == 0L && tgtAgg.count == 0L) {
            step.setAction("EMPTY");
            step.setElapsedMs(elapsedMs(stepStart));
            result.getBisectPath().add(step);
            return;
        }

        BucketFingerprintItem cmp = compareBucketAgg(range, srcAgg, tgtAgg, ctx, null);
        boolean aggMatched = "MATCH".equals(cmp.getStatus());
        long maxSide = Math.max(srcAgg.count, tgtAgg.count);

        // Merkle pruning: prune clean subtrees (for depth > 0, or if depth == 0 and large & clean)
        if (aggMatched && (depth > 0 || maxSide > BISECT_LEAF_THRESHOLD)) {
            step.setAction("PRUNED_MATCH");
            step.setElapsedMs(elapsedMs(stepStart));
            result.getBisectPath().add(step);
            state.prunedSteps++;
            return;
        }

        step.setMismatchSummary(cmp.getMismatchSummary());

        // Leaf inspection if small enough or reached max depth
        boolean canSplit = canSplitInterval(ctx.pkIsNumeric, minPk, maxPk, minInc, maxInc);
        if (maxSide <= BISECT_LEAF_THRESHOLD || depth >= MAX_BISECT_DEPTH || !canSplit) {
            step.setAction("LEAF_INSPECT");
            int beforeDiffs = result.getDiffRows().size();
            inspectLeafRange(srcConn, tgtConn, ctx, range, srcAgg.count, tgtAgg.count, state, result);
            step.setFoundDiffs(result.getDiffRows().size() - beforeDiffs);
            step.setElapsedMs(elapsedMs(stepStart));
            result.getBisectPath().add(step);
            state.leafInspections++;
            return;
        }

        // Detect severe skew on sparse numeric PKs (e.g. one side had 0 rows and this side holds all parent rows)
        long parentMax = Math.max(parentSrcCount, parentTgtCount);
        boolean severeNumericSkew = ctx.pkIsNumeric && depth > 0 && parentMax > 0L
                && ((srcAgg.count == parentSrcCount && tgtAgg.count == parentTgtCount)
                    || (maxSide * 20L >= parentMax * 19L && maxSide > BISECT_LEAF_THRESHOLD));

        // Split interval into two halves (tightening sparse numeric bounds via lightweight MIN/MAX on skew)
        SplitPair split = splitInterval(srcConn, tgtConn, ctx, range, srcAgg.count, tgtAgg.count, severeNumericSkew);
        if (split == null) {
            step.setAction("LEAF_INSPECT");
            int beforeDiffs = result.getDiffRows().size();
            inspectLeafRange(srcConn, tgtConn, ctx, range, srcAgg.count, tgtAgg.count, state, result);
            step.setFoundDiffs(result.getDiffRows().size() - beforeDiffs);
            step.setElapsedMs(elapsedMs(stepStart));
            result.getBisectPath().add(step);
            state.leafInspections++;
            return;
        }

        step.setAction("SPLIT");
        step.setElapsedMs(elapsedMs(stepStart));
        result.getBisectPath().add(step);

        bisectRecursive(srcConn, tgtConn, ctx,
                split.leftMin, split.leftMax, split.leftMinInc, split.leftMaxInc,
                depth + 1, srcAgg.count, tgtAgg.count, state, result);
        if (result.getDiffRows().size() < state.maxDiffRows) {
            bisectRecursive(srcConn, tgtConn, ctx,
                    split.rightMin, split.rightMax, split.rightMinInc, split.rightMaxInc,
                    depth + 1, srcAgg.count, tgtAgg.count, state, result);
        } else {
            state.truncated = true;
        }
    }

    private void inspectLeafRange(
            Connection srcConn,
            Connection tgtConn,
            ResolvedTableContext ctx,
            BucketInterval range,
            long srcRangeCount,
            long tgtRangeCount,
            BisectState state,
            BisectResult result) throws Exception {
        if (srcRangeCount > MAX_LEAF_FETCH_LIMIT || tgtRangeCount > MAX_LEAF_FETCH_LIMIT) {
            state.leafTruncated = true;
        }
        // 1. Fetch source rows in leaf range & transform via TransformEngine to compute real expected target rows
        Map<String, Map<String, String>> expectedByPk = loadExpectedTargetRowsInRange(srcConn, ctx, range, state);

        // 2. Fetch actual target rows in leaf range
        Map<String, Map<String, String>> actualByPk = loadActualTargetRowsInRange(tgtConn, ctx, range, state);

        // 3. Collect union of PKs in deterministic order
        List<String> allPks = new ArrayList<String>();
        Set<String> seen = new LinkedHashSet<String>();
        seen.addAll(expectedByPk.keySet());
        seen.addAll(actualByPk.keySet());
        allPks.addAll(seen);
        sortPkStrings(allPks, ctx.pkIsNumeric);

        List<MappingJobDsl.FieldMappingSpec> mappings = MappingJobDsl.effectiveFieldMappings(ctx.targetSpec);
        for (String pk : allPks) {
            if (result.getDiffRows().size() >= state.maxDiffRows) {
                state.truncated = true;
                break;
            }
            Map<String, String> exp = expectedByPk.get(pk);
            Map<String, String> act = actualByPk.get(pk);
            if (exp != null && act == null) {
                DiffRowItem item = new DiffRowItem();
                item.setPkValue(pk);
                item.setDiffType("MISSING_IN_TARGET");
                item.setSourceExpected(exp);
                item.setTargetActual(null);
                item.setSummary("目标库缺失该主键记录");
                result.getDiffRows().add(item);
            } else if (exp == null && act != null) {
                DiffRowItem item = new DiffRowItem();
                item.setPkValue(pk);
                item.setDiffType("EXTRA_IN_TARGET");
                item.setSourceExpected(null);
                item.setTargetActual(act);
                item.setSummary("目标库存在源库中不存在的多余记录");
                result.getDiffRows().add(item);
            } else if (exp != null && act != null) {
                List<ColumnDiffItem> colDiffs = new ArrayList<ColumnDiffItem>();
                for (MappingJobDsl.FieldMappingSpec fm : mappings) {
                    if (!MappingJobDsl.hasTargetCol(fm)) continue;
                    String colName = fm.getTargetCol().trim();
                    if (ctx.nonDeterministicColsLower.contains(colName.toLowerCase())) {
                        continue;
                    }
                    String ev = exp.get(colName);
                    String av = act.get(colName);
                    if (!equalsCell(ev, av)) {
                        ColumnDiffItem cd = new ColumnDiffItem();
                        cd.setCol(colName);
                        cd.setExpected(ev);
                        cd.setActual(av);
                        cd.setMappingMode(fm.getMode() != null ? fm.getMode().toUpperCase() : "DIRECT");
                        colDiffs.add(cd);
                    }
                }
                if (!colDiffs.isEmpty()) {
                    DiffRowItem item = new DiffRowItem();
                    item.setPkValue(pk);
                    item.setDiffType("VALUE_MISMATCH");
                    item.setSourceExpected(exp);
                    item.setTargetActual(act);
                    item.setDiffColumns(colDiffs);
                    StringBuilder sb = new StringBuilder();
                    for (int i = 0; i < Math.min(colDiffs.size(), 3); i++) {
                        if (i > 0) sb.append(", ");
                        sb.append(colDiffs.get(i).getCol());
                    }
                    if (colDiffs.size() > 3) {
                        sb.append(" 等 ").append(colDiffs.size()).append(" 列");
                    }
                    item.setSummary("字段值不一致: " + sb.toString());
                    result.getDiffRows().add(item);
                }
            }
        }
    }

    // =========================================================================
    // 3. Surgical Precision Repair (Source Point-Query -> Transform -> UPSERT)
    // =========================================================================

    public BucketRepairResult repairDiffRows(Long batchId, BucketRepairReq req) {
        return repairDiffRows(batchId, req, true);
    }

    public BucketRepairResult repairDiffRows(Long batchId, BucketRepairReq req, boolean recordAudit) {
        long startNs = System.nanoTime();
        if (req == null || isBlank(req.getTargetTable()) || req.getPkValues() == null || req.getPkValues().isEmpty()) {
            throw new BizException(ErrorCode.INVALID_PARAM, "targetTable 与 pkValues 不能为空");
        }
        MigExecBatch batch = requireBatch(batchId);
        MigProject project = projectService.getById(batch.getProjectId());
        MigDatasource srcDs = datasourceService.getEntityRaw(project.getSourceDsId());
        MigDatasource tgtDs = datasourceService.getEntityRaw(project.getTargetDsId());
        DbDialect srcDialect = dialectRegistry.get(srcDs.getDbType());
        DbDialect tgtDialect = dialectRegistry.get(tgtDs.getDbType());

        List<String> uniquePks = deduplicateStrings(req.getPkValues(), MAX_REPAIR_PKS);
        if (uniquePks.isEmpty()) {
            throw new BizException(ErrorCode.INVALID_PARAM, "待修复主键列表不能为空");
        }

        JobTargetCandidate candidate = locateJobTargetCandidate(batchId, req.getJobCode(), req.getTargetTable());
        final Map<String, Map<String, String>> projectDicts = dictService.loadProjectDicts(project.getId());

        try {
            BucketRepairResult result = batchOrchestrator.withProjectIdMapIfExists(
                    project.getId(), new Function<IdMapStore, BucketRepairResult>() {
                        @Override
                        public BucketRepairResult apply(IdMapStore idMapStore) {
                            return executeRepairInternal(
                                    batch, project, srcDs, tgtDs, srcDialect, tgtDialect,
                                    candidate, uniquePks, projectDicts, idMapStore, startNs);
                        }
                    });
            if (recordAudit) {
                String auditDetail = String.format("分桶差异精准修复: 表=%s, 请求=%d, 源库命中=%d, 修复成功=%d, 失败=%d, 写入策略=%s, 耗时=%dms",
                        result.getTargetTable(), result.getRequestedCount(), result.getSourceFoundCount(),
                        result.getRepairedCount(), result.getFailedCount(), result.getWriteModeUsed(), result.getElapsedMs());
                auditLogService.recordSuccess("VERIFY", "BUCKET_REPAIR",
                        result.getTargetTable() + "@" + batch.getBatchNo(), project.getId(), auditDetail);
            }
            return result;
        } catch (BizException be) {
            if (recordAudit) {
                auditLogService.recordFailure("VERIFY", "BUCKET_REPAIR",
                        req.getTargetTable() + "@" + batch.getBatchNo(), project.getId(),
                        "分桶差异精准修复失败, 请求主键数=" + uniquePks.size(), be.getMessage());
            }
            throw be;
        } catch (Exception ex) {
            if (recordAudit) {
                auditLogService.recordFailure("VERIFY", "BUCKET_REPAIR",
                        req.getTargetTable() + "@" + batch.getBatchNo(), project.getId(),
                        "分桶差异精准修复异常, 请求主键数=" + uniquePks.size(), ex.getMessage());
            }
            throw new BizException(ErrorCode.ENGINE_ERR, "精准修复失败: " + ex.getMessage(), ex);
        }
    }

    private BucketRepairResult executeRepairInternal(
            MigExecBatch batch,
            MigProject project,
            MigDatasource srcDs,
            MigDatasource tgtDs,
            DbDialect srcDialect,
            DbDialect tgtDialect,
            JobTargetCandidate candidate,
            List<String> uniquePks,
            Map<String, Map<String, String>> projectDicts,
            IdMapStore idMapStore,
            long startNs) {
        BucketRepairResult result = new BucketRepairResult();
        result.setBatchId(batch.getId());
        result.setJobCode(candidate.jobRun.getJobCode());
        result.setTargetTable(candidate.targetSpec.getTable());
        result.setRequestedCount(uniquePks.size());

        try (Connection srcConn = dsManager.getConnection(srcDs);
             Connection tgtConn = dsManager.getConnection(tgtDs)) {
            String tSchema = resolveSchema(candidate.targetSpec.getSchema(), project.getTargetSchema());
            TableMeta tm = metadataService.inspectTable(tgtDs.getId(), tSchema, candidate.targetSpec.getTable());
            Map<String, TableMeta> tgtMetaCache = new HashMap<String, TableMeta>();
            if (tm != null) {
                tgtMetaCache.put(schemaTableKey(tSchema, candidate.targetSpec.getTable()), tm);
            }
            ResolvedTableContext ctx = resolveTableContext(
                    project, srcConn, tgtConn, srcDialect, tgtDialect,
                    srcDialect.metadataInspector(), tgtMetaCache,
                    candidate.dsl, candidate.targetSpec, null);
            if (ctx.skipReason != null) {
                throw new BizException(ErrorCode.INVALID_PARAM, ctx.skipReason);
            }

            // 1. Point-query source rows by PK IN (...) in chunks
            SourceRowsBatch fetched = fetchSourceRowsByPks(srcConn, ctx, uniquePks);
            result.setSourceFoundCount(fetched.rows.size());
            Set<String> foundPks = new HashSet<String>(fetched.foundPkStrings);
            for (String reqPk : uniquePks) {
                boolean found = foundPks.contains(reqPk);
                if (!found && ctx.pkIsNumeric) {
                    String canon = formatPkValue(parsePkParam(reqPk, true, ctx.srcPkColMeta), true);
                    found = canon != null && foundPks.contains(canon);
                }
                if (!found) {
                    result.getNotFoundPks().add(reqPk);
                }
            }
            if (fetched.rows.isEmpty()) {
                result.setWriteModeUsed("NONE");
                result.setElapsedMs(elapsedMs(startNs));
                return result;
            }

            // 2. Transform source rows using TransformEngine with dicts + IdMapStore + TargetLookupCache
            String targetKey = ctx.targetSpec.getTargetId() != null
                    ? ctx.targetSpec.getTargetId() : ctx.targetSpec.getTable();
            Map<String, List<ColumnMeta>> targetColMetas = buildTargetColMetasMap(ctx.dsl, ctx.targetSpec, ctx.tgtMeta, project.getTargetSchema(), tgtDs.getId());
            TransformEngine.PreparedTransformPlan plan = transformEngine.preparePlan(
                    fetched.schema, ctx.dsl, targetColMetas, true);
            SequenceBlockAllocator seqAlloc = new SequenceBlockAllocator();
            List<TargetRow> targetRows = new ArrayList<TargetRow>(fetched.rows.size());
            try (TargetLookupCache lookupCache = new TargetLookupCache(dsManager, tgtDs, tgtDialect, tSchema, "targetSql/targetRow");
                 TargetLookupCache sourceLookupCache = new TargetLookupCache(dsManager, srcDs, srcDialect, project.getSourceSchema(), "sourceSql/sourceRow")) {
                TransformEngine.TransformContext tCtx = new TransformEngine.TransformContext(
                        seqAlloc.newShardSequenceView(), projectDicts, idMapStore, lookupCache, sourceLookupCache);

                for (RowData row : fetched.rows) {
                    try {
                        TransformEngine.TransformResult tr = transformEngine.transformRow(
                                row, fetched.schema, ctx.dsl, targetColMetas,
                                tgtDialect.typeMapper(), tCtx, plan);
                        List<TargetRow> emitted = tr.getRowsByTarget().get(targetKey);
                        if (emitted != null && !emitted.isEmpty()) {
                            for (TargetRow er : emitted) {
                                if (er.getSourcePk() == null) {
                                    er.setSourcePk(row.getSourcePk());
                                }
                                targetRows.add(er);
                            }
                        } else {
                            result.getFailedDetails().add("PK=" + row.getSourcePk() + ": 经转换/分流规则后未产出目标行");
                        }
                    } catch (Exception ex) {
                        result.getFailedDetails().add("PK=" + row.getSourcePk() + ": 转换失败 - " + ex.getMessage());
                    }
                }
            }

            if (targetRows.isEmpty()) {
                result.setFailedCount(result.getFailedDetails().size());
                result.setWriteModeUsed("UPSERT");
                result.setElapsedMs(elapsedMs(startNs));
                return result;
            }

            // 3. Build aligned TargetWriteSpec and write via tgtDialect.bulkWriter() (UPSERT, fallback INSERT/UPDATE)
            List<ColumnMeta> orderedWriteCols = buildOrderedWriteCols(ctx.targetSpec, ctx.tgtMeta);
            int pkColIdx = findColIndexIgnoreCase(orderedWriteCols, ctx.tgtPkCol);

            TargetWriteSpec upsertSpec = new TargetWriteSpec();
            upsertSpec.setSchema(tSchema);
            upsertSpec.setTable(ctx.targetSpec.getTable());
            upsertSpec.setTargetColumns(orderedWriteCols);
            upsertSpec.setPkColumns(Collections.singletonList(ctx.tgtPkCol));
            upsertSpec.setWriteMode("UPSERT");
            upsertSpec.setBatchSize(REPAIR_CHUNK_SIZE);
            upsertSpec.setEnableStagingUpsert(false);

            int repaired = 0;
            String modeUsed = "UPSERT";
            final List<TargetRow> conflictRows = new ArrayList<TargetRow>();
            final List<String> otherErrs = new ArrayList<String>();

            boolean upsertOpened = false;
            try (TableWriteSession session = tgtDialect.bulkWriter().openSession(tgtConn, upsertSpec)) {
                upsertOpened = true;
                WriteBatchResult wbr = session.writeBatch(targetRows, (tbl, row, stage, errType, errMsg) -> {
                    if ("UNIQUE_CONFLICT".equalsIgnoreCase(errType)) {
                        conflictRows.add(row);
                    } else {
                        otherErrs.add("PK=" + row.getSourcePk() + ": " + errMsg);
                    }
                });
                repaired += wbr.getWrittenCount();
            } catch (Exception upsertEx) {
                log.warn("目标方言 {} UPSERT 写入回退为 INSERT/UPDATE: {}", tgtDialect.dbType(), upsertEx.getMessage());
                if (!upsertOpened) {
                    modeUsed = "INSERT_FALLBACK";
                    TargetWriteSpec insertSpec = new TargetWriteSpec();
                    insertSpec.setSchema(tSchema);
                    insertSpec.setTable(ctx.targetSpec.getTable());
                    insertSpec.setTargetColumns(orderedWriteCols);
                    insertSpec.setPkColumns(Collections.singletonList(ctx.tgtPkCol));
                    insertSpec.setWriteMode("JDBC_BATCH");
                    insertSpec.setBatchSize(REPAIR_CHUNK_SIZE);
                    try (TableWriteSession insertSession = tgtDialect.bulkWriter().openSession(tgtConn, insertSpec)) {
                        WriteBatchResult wbr = insertSession.writeBatch(targetRows, (tbl, row, stage, errType, errMsg) -> {
                            if ("UNIQUE_CONFLICT".equalsIgnoreCase(errType)) {
                                conflictRows.add(row);
                            } else {
                                otherErrs.add("PK=" + row.getSourcePk() + ": " + errMsg);
                            }
                        });
                        repaired += wbr.getWrittenCount();
                    }
                } else {
                    throw upsertEx;
                }
            }

            // If dialect's bulkWriter fell back to plain INSERT and hit UNIQUE_CONFLICT on existing rows, execute parameterized UPDATE
            if (!conflictRows.isEmpty() && pkColIdx >= 0) {
                modeUsed = "UPSERT_WITH_UPDATE_FALLBACK";
                int updated = updateExistingRowsByPk(tgtConn, tgtDialect, tSchema,
                        ctx.targetSpec.getTable(), orderedWriteCols, pkColIdx, conflictRows, otherErrs);
                repaired += updated;
            } else if (!conflictRows.isEmpty()) {
                for (TargetRow cr : conflictRows) {
                    otherErrs.add("PK=" + cr.getSourcePk() + ": 主键冲突且无法定位主键列执行 UPDATE");
                }
            }

            result.setRepairedCount(repaired);
            result.getFailedDetails().addAll(otherErrs);
            result.setFailedCount(result.getFailedDetails().size());
            result.setWriteModeUsed(modeUsed);
            result.setElapsedMs(elapsedMs(startNs));
            return result;
        } catch (BizException be) {
            throw be;
        } catch (Exception ex) {
            throw new BizException(ErrorCode.ENGINE_ERR, "精准修复执行失败: " + ex.getMessage(), ex);
        }
    }

    // =========================================================================
    // Core SQL Pushdown & Metadata Helpers
    // =========================================================================

    private ResolvedTableContext resolveTableContext(
            MigProject project,
            Connection srcConn,
            Connection tgtConn,
            DbDialect srcDialect,
            DbDialect tgtDialect,
            MetadataInspector srcInspector,
            Map<String, TableMeta> tgtMetaCache,
            MappingJobDsl dsl,
            MappingJobDsl.TargetTableSpec ts,
            Set<String> requestedCompareCols) throws Exception {
        ResolvedTableContext ctx = new ResolvedTableContext();
        ctx.dsl = dsl;
        ctx.targetSpec = ts;
        ctx.srcDialect = srcDialect;
        ctx.tgtDialect = tgtDialect;
        ctx.targetSchema = resolveSchema(ts.getSchema(), project.getTargetSchema());
        ctx.qualifiedTgt = tgtDialect.sqlQuoter().qualifyTable(ctx.targetSchema, ts.getTable());

        // Inspect target table metadata
        TableMeta tgtMeta = tgtMetaCache != null ? tgtMetaCache.get(schemaTableKey(ctx.targetSchema, ts.getTable())) : null;
        if (tgtMeta == null) {
            tgtMeta = tgtDialect.metadataInspector().inspectTable(tgtConn, ctx.targetSchema, ts.getTable());
        }
        if (tgtMeta == null || tgtMeta.getColumns() == null || tgtMeta.getColumns().isEmpty()) {
            ctx.skipReason = "无法读取目标表结构元数据: " + ts.getTable();
            return ctx;
        }
        ctx.tgtMeta = tgtMeta;

        // Resolve single target primary key
        String tgtPkCol = null;
        if (tgtMeta.getPrimaryKeys() != null && tgtMeta.getPrimaryKeys().size() == 1) {
            tgtPkCol = tgtMeta.getPrimaryKeys().get(0);
        } else if (tgtMeta.getPrimaryKeys() != null && tgtMeta.getPrimaryKeys().size() > 1) {
            ctx.skipReason = "目标表为联合主键 (" + tgtMeta.getPrimaryKeys().size() + " 列)，暂不支持单键分桶核对";
            return ctx;
        } else if (ts.getPkStrategy() != null && !isBlank(ts.getPkStrategy().getPkColumn())) {
            tgtPkCol = ts.getPkStrategy().getPkColumn().trim();
        } else {
            ctx.skipReason = "目标表无主键定义，无法按主键区间分桶核对";
            return ctx;
        }
        ctx.tgtPkCol = tgtPkCol;

        Map<String, ColumnMeta> tgtByLower = new HashMap<String, ColumnMeta>();
        for (ColumnMeta c : tgtMeta.getColumns()) {
            tgtByLower.put(c.getName().toLowerCase(), c);
        }
        ctx.tgtPkColMeta = tgtByLower.get(tgtPkCol.toLowerCase());
        if (ctx.tgtPkColMeta == null) {
            ctx.skipReason = "目标表主键列不存在: " + tgtPkCol;
            return ctx;
        }

        // Compile source SQL
        SourceSqlBuilder.CompiledSourceSql compiledSource = SourceSqlBuilder.build(
                dsl.getSource(), project.getSourceSchema(), srcConn, srcInspector, srcDialect.sqlQuoter());
        ctx.compiledSource = compiledSource;
        Map<String, String> srcAliasByLower = buildSrcAliasLookup(compiledSource);
        Map<String, ColumnMeta> srcMetaByAliasLower = buildSrcMetaLookup(compiledSource);

        // Locate DIRECT mapping for target PK
        String srcPkAlias = null;
        for (MappingJobDsl.FieldMappingSpec fm : MappingJobDsl.effectiveFieldMappings(ts)) {
            if (fm.getTargetCol().trim().equalsIgnoreCase(tgtPkCol)) {
                String mode = fm.getMode() != null ? fm.getMode().trim().toUpperCase() : "DIRECT";
                boolean hasTransforms = fm.getTransforms() != null && !fm.getTransforms().isEmpty();
                if ("DIRECT".equals(mode) && !hasTransforms) {
                    srcPkAlias = resolveSourceAlias(fm.getSourceCol(), srcAliasByLower);
                }
                break;
            }
        }
        if (srcPkAlias == null) {
            ctx.skipReason = "目标主键 [" + tgtPkCol + "] 非源列直连映射（使用自增序列/表达式生成），源与目标主键不同，不支持同键分桶";
            return ctx;
        }
        ctx.srcPkAlias = srcPkAlias;
        ctx.srcPkColMeta = srcMetaByAliasLower.get(srcPkAlias.toLowerCase());
        ctx.pkIsNumeric = isIntegralOrNumericPk(ctx.tgtPkColMeta, ctx.srcPkColMeta);

        // Select comparable direct columns (numeric + text) & mark transformed / non-deterministic columns
        for (MappingJobDsl.FieldMappingSpec fm : MappingJobDsl.effectiveFieldMappings(ts)) {
            String targetCol = fm.getTargetCol().trim();
            String mode = fm.getMode() != null ? fm.getMode().trim().toUpperCase() : "DIRECT";
            boolean hasTransforms = fm.getTransforms() != null && !fm.getTransforms().isEmpty();

            if ("EXPR".equals(mode) && isNonDeterministicExpr(fm.getExpr())) {
                ctx.nonDeterministicColsLower.add(targetCol.toLowerCase());
            }
            if (targetCol.equalsIgnoreCase(tgtPkCol)) {
                continue;
            }
            if (!"DIRECT".equals(mode) || hasTransforms) {
                ctx.skippedTransformCols.add(targetCol);
                continue;
            }
            if (requestedCompareCols != null && !requestedCompareCols.isEmpty()
                    && !requestedCompareCols.contains(targetCol.toLowerCase())) {
                continue;
            }
            ColumnMeta tgtCm = tgtByLower.get(targetCol.toLowerCase());
            if (tgtCm == null) continue;
            String sa = resolveSourceAlias(fm.getSourceCol(), srcAliasByLower);
            if (sa == null) continue;
            ColumnMeta srcCm = srcMetaByAliasLower.get(sa.toLowerCase());

            CanonicalType ct = tgtCm.getCanonicalType();
            if (isNumericAggType(ct) && (srcCm == null || isNumericAggType(srcCm.getCanonicalType()))) {
                if (ctx.numericCols.size() < MAX_NUMERIC_COLS) {
                    ctx.numericCols.add(new CompareColPair(sa, tgtCm.getName(), ct));
                }
            } else if (isTextAggType(ct) && (srcCm == null || isTextAggType(srcCm.getCanonicalType()))) {
                if (ctx.textCols.size() < MAX_TEXT_COLS) {
                    ctx.textCols.add(new CompareColPair(sa, tgtCm.getName(), ct));
                }
            }
        }
        return ctx;
    }

    private BoundsResult[] queryMinMaxCountParallel(
            final Connection srcConn, final Connection tgtConn, final ResolvedTableContext ctx,
            boolean allowParallel) throws Exception {
        final String srcSql = "SELECT MIN(" + ctx.srcDialect.sqlQuoter().quoteIdentifier(ctx.srcPkAlias) + "), "
                + "MAX(" + ctx.srcDialect.sqlQuoter().quoteIdentifier(ctx.srcPkAlias) + "), COUNT(*) "
                + "FROM (" + ctx.compiledSource.getSql() + ") v_src";
        final String tgtSql = "SELECT MIN(" + ctx.tgtDialect.sqlQuoter().quoteIdentifier(ctx.tgtPkCol) + "), "
                + "MAX(" + ctx.tgtDialect.sqlQuoter().quoteIdentifier(ctx.tgtPkCol) + "), COUNT(*) "
                + "FROM " + ctx.qualifiedTgt;

        if (allowParallel && ioExecutor != null) {
            Future<BoundsResult> tgtFuture = ioExecutor.submit(new Callable<BoundsResult>() {
                @Override
                public BoundsResult call() throws Exception {
                    return queryBounds(tgtConn, tgtSql, ctx.pkIsNumeric);
                }
            });
            BoundsResult srcBounds = queryBounds(srcConn, srcSql, ctx.pkIsNumeric);
            BoundsResult tgtBounds = tgtFuture.get();
            return new BoundsResult[] { srcBounds, tgtBounds };
        }
        return new BoundsResult[] {
                queryBounds(srcConn, srcSql, ctx.pkIsNumeric),
                queryBounds(tgtConn, tgtSql, ctx.pkIsNumeric)
        };
    }

    private BoundsResult queryBounds(Connection conn, String sql, boolean numeric) throws SQLException {
        BoundsResult b = new BoundsResult();
        try (Statement st = conn.createStatement()) {
            applyQueryTimeout(st);
            try (ResultSet rs = st.executeQuery(sql)) {
                if (rs.next()) {
                    Object minObj = rs.getObject(1);
                    Object maxObj = rs.getObject(2);
                    b.count = rs.getLong(3);
                    b.minPk = formatPkValue(minObj, numeric);
                    b.maxPk = formatPkValue(maxObj, numeric);
                }
            }
        }
        return b;
    }

    private List<BucketInterval> buildBucketIntervals(
            Connection srcConn,
            Connection tgtConn,
            ResolvedTableContext ctx,
            BoundsResult srcBounds,
            BoundsResult tgtBounds,
            int requestedBuckets) throws Exception {
        if (ctx.pkIsNumeric) {
            BigInteger globalMin = minBigInt(toBigInteger(srcBounds.minPk), toBigInteger(tgtBounds.minPk));
            BigInteger globalMax = maxBigInt(toBigInteger(srcBounds.maxPk), toBigInteger(tgtBounds.maxPk));
            if (globalMin == null || globalMax == null) {
                return Collections.emptyList();
            }
            BigInteger span = globalMax.subtract(globalMin).add(BigInteger.ONE);
            if (span.compareTo(BigInteger.ONE) <= 0) {
                String p = globalMin.toString();
                return Collections.singletonList(new BucketInterval(0, p, p, true, true));
            }
            int actualBuckets = span.compareTo(BigInteger.valueOf(requestedBuckets)) < 0
                    ? span.intValue() : requestedBuckets;
            BigInteger bCount = BigInteger.valueOf(actualBuckets);
            List<BucketInterval> list = new ArrayList<BucketInterval>(actualBuckets);
            for (int i = 0; i < actualBuckets; i++) {
                BigInteger lo = globalMin.add(span.multiply(BigInteger.valueOf(i)).divide(bCount));
                BigInteger hi = (i == actualBuckets - 1)
                        ? globalMax
                        : globalMin.add(span.multiply(BigInteger.valueOf(i + 1)).divide(bCount)).subtract(BigInteger.ONE);
                list.add(new BucketInterval(i, lo.toString(), hi.toString(), true, true));
            }
            return list;
        }

        // String PK bucketing: sample ordered quantile boundaries via ROW_NUMBER()
        String globalMin = minString(srcBounds.minPk, tgtBounds.minPk);
        String globalMax = maxString(srcBounds.maxPk, tgtBounds.maxPk);
        if (globalMin == null || globalMax == null) {
            return Collections.emptyList();
        }
        if (globalMin.equals(globalMax)) {
            return Collections.singletonList(new BucketInterval(0, globalMin, globalMax, true, true));
        }

        boolean sampleFromSource = srcBounds.count >= tgtBounds.count;
        long total = Math.max(srcBounds.count, tgtBounds.count);
        int actualBuckets = (int) Math.min(requestedBuckets, Math.max(1L, total));
        List<String> cutPoints = sampleStringSplitPoints(
                sampleFromSource ? srcConn : tgtConn, ctx, sampleFromSource, total, actualBuckets);

        if (cutPoints.isEmpty()) {
            return Collections.singletonList(new BucketInterval(0, globalMin, globalMax, true, true));
        }

        List<BucketInterval> list = new ArrayList<BucketInterval>(cutPoints.size() + 1);
        String prev = globalMin;
        for (int i = 0; i < cutPoints.size(); i++) {
            String cp = cutPoints.get(i);
            list.add(new BucketInterval(i, prev, cp, i == 0, true));
            prev = cp;
        }
        list.add(new BucketInterval(cutPoints.size(), prev, globalMax, false, true));
        return list;
    }

    private List<String> sampleStringSplitPoints(
            Connection conn, ResolvedTableContext ctx, boolean isSource, long totalCount, int bucketCount) {
        if (bucketCount <= 1 || totalCount <= 1L) {
            return Collections.emptyList();
        }
        String qPk = isSource
                ? ctx.srcDialect.sqlQuoter().quoteIdentifier(ctx.srcPkAlias)
                : ctx.tgtDialect.sqlQuoter().quoteIdentifier(ctx.tgtPkCol);
        String fromPart = isSource
                ? "(" + ctx.compiledSource.getSql() + ") v_src"
                : ctx.qualifiedTgt;

        StringBuilder rnIn = new StringBuilder();
        Set<Long> targetRns = new LinkedHashSet<Long>();
        for (int i = 1; i < bucketCount; i++) {
            long rn = (totalCount * i) / bucketCount;
            if (rn >= 1L && rn < totalCount && targetRns.add(rn)) {
                if (rnIn.length() > 0) rnIn.append(", ");
                rnIn.append(rn);
            }
        }
        if (rnIn.length() == 0) {
            return Collections.emptyList();
        }

        String sql = "SELECT pk_val FROM ("
                + "SELECT " + qPk + " AS pk_val, ROW_NUMBER() OVER (ORDER BY " + qPk + ") AS rn "
                + "FROM " + fromPart + " WHERE " + qPk + " IS NOT NULL"
                + ") v_rn WHERE rn IN (" + rnIn + ") ORDER BY rn";
        List<String> points = new ArrayList<String>();
        String last = null;
        try (Statement st = conn.createStatement()) {
            applyQueryTimeout(st);
            try (ResultSet rs = st.executeQuery(sql)) {
                while (rs.next()) {
                    String s = rs.getString(1);
                    if (s != null && !s.equals(last)) {
                        points.add(s);
                        last = s;
                    }
                }
            }
        } catch (Exception ex) {
            log.debug("字符串主键抽样分位点降级为单桶: {}", ex.getMessage());
            return Collections.emptyList();
        }
        return points;
    }

    private Object[] queryAllBucketsParallel(
            final Connection srcConn,
            final Connection tgtConn,
            final ResolvedTableContext ctx,
            final List<BucketInterval> intervals,
            boolean allowParallel) throws Exception {
        if (allowParallel && ioExecutor != null) {
            Future<Map<Integer, BucketAgg>> tgtFuture = ioExecutor.submit(new Callable<Map<Integer, BucketAgg>>() {
                @Override
                public Map<Integer, BucketAgg> call() throws Exception {
                    return executeSingleScanBucketQuery(tgtConn, ctx, intervals, false);
                }
            });
            Map<Integer, BucketAgg> srcMap = executeSingleScanBucketQuery(srcConn, ctx, intervals, true);
            Map<Integer, BucketAgg> tgtMap = tgtFuture.get();
            return new Object[] { srcMap, tgtMap };
        }
        return new Object[] {
                executeSingleScanBucketQuery(srcConn, ctx, intervals, true),
                executeSingleScanBucketQuery(tgtConn, ctx, intervals, false)
        };
    }

    /**
     * Single-pass DB pushdown GROUP BY query: computes COUNT(*) + numeric SUM/MIN/MAX/NULL + text SUM(LEN)/MIN/MAX/NULL
     * across ALL buckets in 1 table scan, returning at most 64 rows -> O(1) JVM memory!
     */
    private Map<Integer, BucketAgg> executeSingleScanBucketQuery(
            Connection conn,
            ResolvedTableContext ctx,
            List<BucketInterval> intervals,
            boolean isSource) throws SQLException {
        DbDialect dialect = isSource ? ctx.srcDialect : ctx.tgtDialect;
        String qPk = dialect.sqlQuoter().quoteIdentifier(isSource ? ctx.srcPkAlias : ctx.tgtPkCol);
        String fromClause = isSource ? "(" + ctx.compiledSource.getSql() + ") v_src" : ctx.qualifiedTgt;

        StringBuilder innerSelect = new StringBuilder();
        List<Object> bindParams = new ArrayList<Object>();
        if (intervals.size() == 1) {
            innerSelect.append("0 AS b_idx");
        } else {
            innerSelect.append("CASE");
            for (int i = 0; i < intervals.size() - 1; i++) {
                innerSelect.append(" WHEN ").append(qPk).append(" <= ? THEN ").append(i);
                bindParams.add(parsePkParam(intervals.get(i).maxPk, ctx.pkIsNumeric, isSource ? ctx.srcPkColMeta : ctx.tgtPkColMeta));
            }
            innerSelect.append(" ELSE ").append(intervals.size() - 1).append(" END AS b_idx");
        }

        for (int i = 0; i < ctx.numericCols.size(); i++) {
            CompareColPair cp = ctx.numericCols.get(i);
            String qCol = dialect.sqlQuoter().quoteIdentifier(isSource ? cp.sourceAlias : cp.targetCol);
            innerSelect.append(", ").append(qCol).append(" AS n_").append(i);
        }
        for (int i = 0; i < ctx.textCols.size(); i++) {
            CompareColPair cp = ctx.textCols.get(i);
            String qCol = dialect.sqlQuoter().quoteIdentifier(isSource ? cp.sourceAlias : cp.targetCol);
            innerSelect.append(", ").append(qCol).append(" AS s_").append(i);
        }

        StringBuilder outerSelect = new StringBuilder("SELECT b_idx, COUNT(*)");
        for (int i = 0; i < ctx.numericCols.size(); i++) {
            String alias = "n_" + i;
            outerSelect.append(", SUM(").append(alias).append(")")
                    .append(", MIN(").append(alias).append(")")
                    .append(", MAX(").append(alias).append(")")
                    .append(", SUM(CASE WHEN ").append(alias).append(" IS NULL THEN 1 ELSE 0 END)");
        }
        for (int i = 0; i < ctx.textCols.size(); i++) {
            String alias = "s_" + i;
            String normExpr = normalizedTextColExpr(dialect.dbType(), alias);
            String lenExpr = charLengthExpr(dialect.dbType(), normExpr);
            outerSelect.append(", SUM(COALESCE(").append(lenExpr).append(", 0))")
                    .append(", MIN(").append(normExpr).append(")")
                    .append(", MAX(").append(normExpr).append(")")
                    .append(", SUM(CASE WHEN ").append(normExpr).append(" IS NULL OR COALESCE(")
                    .append(lenExpr).append(", 0) = 0 THEN 1 ELSE 0 END)")
                    .append(", MAX(COALESCE(").append(lenExpr).append(", 0))")
                    .append(", COALESCE(MIN(CASE WHEN COALESCE(").append(lenExpr)
                    .append(", 0) > 0 THEN ").append(lenExpr).append(" ELSE NULL END), 0)");
        }

        String sql = outerSelect.toString()
                + " FROM (SELECT " + innerSelect.toString()
                + " FROM " + fromClause
                + " WHERE " + qPk + " IS NOT NULL) v_b GROUP BY b_idx";

        Map<Integer, BucketAgg> map = new HashMap<Integer, BucketAgg>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            applyQueryTimeout(ps);
            for (int i = 0; i < bindParams.size(); i++) {
                bindJdbcParam(ps, i + 1, bindParams.get(i));
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    int bIdx = rs.getInt(1);
                    BucketAgg agg = readBucketAggFromResultSet(rs, 2, ctx.numericCols.size(), ctx.textCols.size());
                    map.put(bIdx, agg);
                }
            }
        }
        return map;
    }

    private Map<Integer, BucketAgg> queryBucketsByRangeFallback(
            final MigDatasource ds,
            final ResolvedTableContext ctx,
            final List<BucketInterval> intervals,
            final boolean isSource,
            boolean allowParallel) throws Exception {
        final Map<Integer, BucketAgg> out = new ConcurrentHashMap<Integer, BucketAgg>();
        if (!allowParallel || ioExecutor == null) {
            try (Connection conn = dsManager.getConnection(ds)) {
                for (BucketInterval iv : intervals) {
                    out.put(iv.index, executeSingleRangeAgg(conn, ctx, iv, isSource));
                }
            }
            return out;
        }
        List<Future<?>> futures = new ArrayList<Future<?>>(intervals.size());
        for (final BucketInterval iv : intervals) {
            futures.add(ioExecutor.submit(new Callable<Void>() {
                @Override
                public Void call() throws Exception {
                    try (Connection conn = dsManager.getConnection(ds)) {
                        BucketAgg agg = executeSingleRangeAgg(conn, ctx, iv, isSource);
                        out.put(iv.index, agg);
                    }
                    return null;
                }
            }));
        }
        for (Future<?> f : futures) {
            f.get();
        }
        return out;
    }

    private BucketAgg[] querySingleRangeAggParallel(
            final Connection srcConn,
            final Connection tgtConn,
            final ResolvedTableContext ctx,
            final BucketInterval range) throws Exception {
        if (ioExecutor != null) {
            Future<BucketAgg> tgtFuture = ioExecutor.submit(new Callable<BucketAgg>() {
                @Override
                public BucketAgg call() throws Exception {
                    return executeSingleRangeAgg(tgtConn, ctx, range, false);
                }
            });
            BucketAgg srcAgg = executeSingleRangeAgg(srcConn, ctx, range, true);
            BucketAgg tgtAgg = tgtFuture.get();
            return new BucketAgg[] { srcAgg, tgtAgg };
        }
        return new BucketAgg[] {
                executeSingleRangeAgg(srcConn, ctx, range, true),
                executeSingleRangeAgg(tgtConn, ctx, range, false)
        };
    }

    private BucketAgg executeSingleRangeAgg(
            Connection conn, ResolvedTableContext ctx, BucketInterval range, boolean isSource) throws SQLException {
        DbDialect dialect = isSource ? ctx.srcDialect : ctx.tgtDialect;
        String qPk = dialect.sqlQuoter().quoteIdentifier(isSource ? ctx.srcPkAlias : ctx.tgtPkCol);
        String fromClause = isSource ? "(" + ctx.compiledSource.getSql() + ") v_src" : ctx.qualifiedTgt;

        StringBuilder select = new StringBuilder("SELECT COUNT(*)");
        for (CompareColPair cp : ctx.numericCols) {
            String qCol = dialect.sqlQuoter().quoteIdentifier(isSource ? cp.sourceAlias : cp.targetCol);
            select.append(", SUM(").append(qCol).append(")")
                    .append(", MIN(").append(qCol).append(")")
                    .append(", MAX(").append(qCol).append(")")
                    .append(", SUM(CASE WHEN ").append(qCol).append(" IS NULL THEN 1 ELSE 0 END)");
        }
        for (CompareColPair cp : ctx.textCols) {
            String qCol = dialect.sqlQuoter().quoteIdentifier(isSource ? cp.sourceAlias : cp.targetCol);
            String normExpr = normalizedTextColExpr(dialect.dbType(), qCol);
            String lenExpr = charLengthExpr(dialect.dbType(), normExpr);
            select.append(", SUM(COALESCE(").append(lenExpr).append(", 0))")
                    .append(", MIN(").append(normExpr).append(")")
                    .append(", MAX(").append(normExpr).append(")")
                    .append(", SUM(CASE WHEN ").append(normExpr).append(" IS NULL OR COALESCE(")
                    .append(lenExpr).append(", 0) = 0 THEN 1 ELSE 0 END)")
                    .append(", MAX(COALESCE(").append(lenExpr).append(", 0))")
                    .append(", COALESCE(MIN(CASE WHEN COALESCE(").append(lenExpr)
                    .append(", 0) > 0 THEN ").append(lenExpr).append(" ELSE NULL END), 0)");
        }

        String opLo = range.minInclusive ? " >= ? " : " > ? ";
        String opHi = range.maxInclusive ? " <= ?" : " < ?";
        String sql = select.toString() + " FROM " + fromClause + " WHERE " + qPk + opLo + "AND " + qPk + opHi;

        ColumnMeta pkMeta = isSource ? ctx.srcPkColMeta : ctx.tgtPkColMeta;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            applyQueryTimeout(ps);
            bindJdbcParam(ps, 1, parsePkParam(range.minPk, ctx.pkIsNumeric, pkMeta));
            bindJdbcParam(ps, 2, parsePkParam(range.maxPk, ctx.pkIsNumeric, pkMeta));
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return readBucketAggFromResultSet(rs, 1, ctx.numericCols.size(), ctx.textCols.size());
                }
            }
        }
        return BucketAgg.empty(ctx.numericCols.size(), ctx.textCols.size());
    }

    private BucketAgg readBucketAggFromResultSet(ResultSet rs, int startCol, int numCount, int txtCount) throws SQLException {
        BucketAgg agg = new BucketAgg(numCount, txtCount);
        int idx = startCol;
        agg.count = rs.getLong(idx++);
        for (int i = 0; i < numCount; i++) {
            agg.numSums[i] = rs.getBigDecimal(idx++);
            agg.numMins[i] = rs.getBigDecimal(idx++);
            agg.numMaxs[i] = rs.getBigDecimal(idx++);
            agg.numNulls[i] = rs.getLong(idx++);
        }
        for (int i = 0; i < txtCount; i++) {
            agg.txtLenSums[i] = rs.getLong(idx++);
            agg.txtMins[i] = readSafeString(rs, idx++);
            agg.txtMaxs[i] = readSafeString(rs, idx++);
            agg.txtNulls[i] = rs.getLong(idx++);
            agg.txtMaxLens[i] = rs.getLong(idx++);
            agg.txtMinLens[i] = rs.getLong(idx++);
        }
        return agg;
    }

    private BucketFingerprintItem compareBucketAgg(
            BucketInterval iv, BucketAgg sa, BucketAgg ta, ResolvedTableContext ctx,
            Set<String> collationWarnColsOut) {
        boolean crossDialectCollation = hasCrossDialectCollationRisk(
                ctx.srcDialect != null ? ctx.srcDialect.dbType() : null,
                ctx.tgtDialect != null ? ctx.tgtDialect.dbType() : null);

        BucketFingerprintItem item = new BucketFingerprintItem();
        item.setBucketIndex(iv.index);
        item.setMinPk(iv.minPk);
        item.setMaxPk(iv.maxPk);
        item.setMinInclusive(iv.minInclusive);
        item.setMaxInclusive(iv.maxInclusive);
        item.setRangeLabel((iv.minInclusive ? "[" : "(") + iv.minPk + ", " + iv.maxPk + (iv.maxInclusive ? "]" : ")"));
        item.setSourceCount(sa.count);
        item.setTargetCount(ta.count);
        item.setCountDiff(ta.count - sa.count);
        item.setSourceFingerprint(computeFingerprintHash(sa, crossDialectCollation));
        item.setTargetFingerprint(computeFingerprintHash(ta, crossDialectCollation));

        if (sa.count == 0L && ta.count == 0L) {
            item.setStatus("EMPTY");
            return item;
        }

        List<String> reasons = new ArrayList<String>();
        List<String> collationCols = new ArrayList<String>();
        if (sa.count != ta.count) {
            long d = ta.count - sa.count;
            reasons.add("行数差异: 源 " + sa.count + " vs 目标 " + ta.count + " (" + (d > 0 ? "+" + d : d) + ")");
        }
        for (int i = 0; i < ctx.numericCols.size(); i++) {
            String col = ctx.numericCols.get(i).targetCol;
            boolean sumOk = eqDec(sa.numSums[i], ta.numSums[i]);
            boolean minOk = eqDec(sa.numMins[i], ta.numMins[i]);
            boolean maxOk = eqDec(sa.numMaxs[i], ta.numMaxs[i]);
            boolean nullOk = sa.numNulls[i] == ta.numNulls[i];
            if (!sumOk || !minOk || !maxOk || !nullOk) {
                item.getMismatchColumns().add(col);
                if (!sumOk) {
                    BigDecimal sVal = sa.numSums[i] != null ? sa.numSums[i] : BigDecimal.ZERO;
                    BigDecimal tVal = ta.numSums[i] != null ? ta.numSums[i] : BigDecimal.ZERO;
                    reasons.add(col + " SUM 差异: 源 " + fmtDec(sVal) + " vs 目标 " + fmtDec(tVal));
                } else {
                    reasons.add(col + " 极值/空值指纹差异");
                }
            }
        }
        for (int i = 0; i < ctx.textCols.size(); i++) {
            String col = ctx.textCols.get(i).targetCol;
            boolean lenOk = sa.txtLenSums[i] == ta.txtLenSums[i];
            boolean nullOk = sa.txtNulls[i] == ta.txtNulls[i];
            boolean maxLenOk = sa.txtMaxLens[i] == ta.txtMaxLens[i];
            boolean minLenOk = sa.txtMinLens[i] == ta.txtMinLens[i];
            boolean minOk = equalsCell(sa.txtMins[i], ta.txtMins[i]);
            boolean maxOk = equalsCell(sa.txtMaxs[i], ta.txtMaxs[i]);
            if (!lenOk || !nullOk || !maxLenOk || !minLenOk) {
                item.getMismatchColumns().add(col);
                if (!lenOk) {
                    reasons.add(col + " 字符总长差异: 源 " + sa.txtLenSums[i] + " vs 目标 " + ta.txtLenSums[i]);
                } else if (!nullOk) {
                    reasons.add(col + " 空值/空串计数差异: 源 " + sa.txtNulls[i] + " vs 目标 " + ta.txtNulls[i]);
                } else {
                    reasons.add(col + " 文本长度极值差异: 源 [" + sa.txtMinLens[i] + "~" + sa.txtMaxLens[i]
                            + "] vs 目标 [" + ta.txtMinLens[i] + "~" + ta.txtMaxLens[i] + "]");
                }
            } else if (!minOk || !maxOk) {
                if (crossDialectCollation) {
                    collationCols.add(col);
                    if (collationWarnColsOut != null) {
                        collationWarnColsOut.add(col);
                    }
                } else {
                    item.getMismatchColumns().add(col);
                    reasons.add(col + " 文本极值指纹差异");
                }
            }
        }

        if (!collationCols.isEmpty()) {
            item.setCollationNote("跨库排序规则差异已兼容忽略列: " + joinStrings(collationCols, ", "));
        }

        if (reasons.isEmpty()) {
            item.setStatus("MATCH");
        } else {
            item.setStatus("MISMATCH");
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < reasons.size(); i++) {
                if (i > 0) sb.append("；");
                sb.append(reasons.get(i));
            }
            item.setMismatchSummary(sb.toString());
        }
        return item;
    }

    // =========================================================================
    // Leaf Inspection & Row Transform / Repair Helpers
    // =========================================================================

    private Map<String, Map<String, String>> loadExpectedTargetRowsInRange(
            Connection srcConn, ResolvedTableContext ctx, BucketInterval range, BisectState state) throws Exception {
        String qSrcPk = ctx.srcDialect.sqlQuoter().quoteIdentifier(ctx.srcPkAlias);
        String opLo = range.minInclusive ? " >= ? " : " > ? ";
        String opHi = range.maxInclusive ? " <= ?" : " < ?";
        String baseSql = "SELECT * FROM (" + ctx.compiledSource.getSql() + "\n) v_src WHERE "
                + qSrcPk + opLo + "AND " + qSrcPk + opHi + " ORDER BY " + qSrcPk;
        String sql = ctx.srcDialect.sqlQuoter().wrapLimit(baseSql, MAX_LEAF_FETCH_LIMIT + 1);

        List<RowData> srcRows = new ArrayList<RowData>();
        RowSchema schema;
        try (PreparedStatement ps = srcConn.prepareStatement(sql)) {
            applyQueryTimeout(ps);
            bindJdbcParam(ps, 1, parsePkParam(range.minPk, ctx.pkIsNumeric, ctx.srcPkColMeta));
            bindJdbcParam(ps, 2, parsePkParam(range.maxPk, ctx.pkIsNumeric, ctx.srcPkColMeta));
            try (ResultSet rs = ps.executeQuery()) {
                schema = buildRowSchemaFromResultSet(ctx.compiledSource, rs.getMetaData());
                int pkIdx = resolvePkIndex(schema, ctx.srcPkAlias);
                int colCount = schema.size();
                while (rs.next()) {
                    if (srcRows.size() >= MAX_LEAF_FETCH_LIMIT) {
                        state.leafTruncated = true;
                        break;
                    }
                    RowData rd = new RowData(colCount);
                    for (int i = 0; i < colCount; i++) {
                        rd.set(i, readCellValue(rs, i + 1));
                    }
                    if (pkIdx >= 0) {
                        rd.setSourcePk(formatPkValue(rd.get(pkIdx), ctx.pkIsNumeric));
                    }
                    srcRows.add(rd);
                }
            }
        }

        Map<String, Map<String, String>> expectedByPk = new LinkedHashMap<String, Map<String, String>>();
        if (srcRows.isEmpty()) {
            return expectedByPk;
        }

        String targetKey = ctx.targetSpec.getTargetId() != null ? ctx.targetSpec.getTargetId() : ctx.targetSpec.getTable();
        Map<String, List<ColumnMeta>> targetColMetas = new LinkedHashMap<String, List<ColumnMeta>>();
        for (MappingJobDsl.TargetTableSpec ts : ctx.dsl.getTargets()) {
            if (ts == null || ts.getTable() == null) continue;
            String k = ts.getTargetId() != null ? ts.getTargetId() : ts.getTable();
            if (k.equals(targetKey)) {
                targetColMetas.put(k, ctx.tgtMeta.getColumns());
            } else {
                targetColMetas.put(k, Collections.<ColumnMeta>emptyList());
            }
        }

        TransformEngine.PreparedTransformPlan plan = transformEngine.preparePlan(schema, ctx.dsl, targetColMetas, false);
        SequenceBlockAllocator seqAlloc = new SequenceBlockAllocator();
        TransformEngine.TransformContext tCtx = new TransformEngine.TransformContext(
                seqAlloc.newShardSequenceView(), state.projectDicts, state.idMapStore, state.lookupCache, state.sourceLookupCache);

        List<MappingJobDsl.FieldMappingSpec> mappings = MappingJobDsl.effectiveFieldMappings(ctx.targetSpec);
        int tgtPkMappingIdx = -1;
        for (int i = 0; i < mappings.size(); i++) {
            if (mappings.get(i).getTargetCol().trim().equalsIgnoreCase(ctx.tgtPkCol)) {
                tgtPkMappingIdx = i;
                break;
            }
        }

        for (RowData row : srcRows) {
            try {
                TransformEngine.TransformResult tr = transformEngine.transformRow(
                        row, schema, ctx.dsl, targetColMetas, ctx.tgtDialect.typeMapper(), tCtx, plan);
                List<TargetRow> emitted = tr.getRowsByTarget().get(targetKey);
                if (emitted == null || emitted.isEmpty()) {
                    continue;
                }
                TargetRow trow = emitted.get(0);
                Object[] vals = trow.getValues();
                Map<String, String> rowMap = new LinkedHashMap<String, String>();
                String pkStr = row.getSourcePk();
                for (int i = 0; i < mappings.size() && i < vals.length; i++) {
                    String col = mappings.get(i).getTargetCol().trim();
                    Object v = vals[i];
                    if (i == tgtPkMappingIdx && v != null) {
                        pkStr = formatPkValue(v, ctx.pkIsNumeric);
                    }
                    rowMap.put(col, normalizeCellValue(v));
                }
                if (pkStr != null) {
                    expectedByPk.put(pkStr, rowMap);
                }
            } catch (Exception ex) {
                if (row.getSourcePk() != null) {
                    Map<String, String> errRow = new LinkedHashMap<String, String>();
                    errRow.put(ctx.tgtPkCol, row.getSourcePk());
                    errRow.put("_transformError", ex.getMessage());
                    expectedByPk.put(row.getSourcePk(), errRow);
                }
            }
        }
        return expectedByPk;
    }

    private Map<String, Map<String, String>> loadActualTargetRowsInRange(
            Connection tgtConn, ResolvedTableContext ctx, BucketInterval range, BisectState state) throws Exception {
        List<MappingJobDsl.FieldMappingSpec> mappings = MappingJobDsl.effectiveFieldMappings(ctx.targetSpec);
        StringBuilder colsSql = new StringBuilder();
        for (int i = 0; i < mappings.size(); i++) {
            if (i > 0) colsSql.append(", ");
            colsSql.append(ctx.tgtDialect.sqlQuoter().quoteIdentifier(mappings.get(i).getTargetCol().trim()));
        }
        String qTgtPk = ctx.tgtDialect.sqlQuoter().quoteIdentifier(ctx.tgtPkCol);
        String opLo = range.minInclusive ? " >= ? " : " > ? ";
        String opHi = range.maxInclusive ? " <= ?" : " < ?";
        String baseSql = "SELECT " + colsSql + " FROM " + ctx.qualifiedTgt
                + " WHERE " + qTgtPk + opLo + "AND " + qTgtPk + opHi + " ORDER BY " + qTgtPk;
        String sql = ctx.tgtDialect.sqlQuoter().wrapLimit(baseSql, MAX_LEAF_FETCH_LIMIT + 1);

        Map<String, Map<String, String>> actualByPk = new LinkedHashMap<String, Map<String, String>>();
        int fetchedRows = 0;
        try (PreparedStatement ps = tgtConn.prepareStatement(sql)) {
            applyQueryTimeout(ps);
            bindJdbcParam(ps, 1, parsePkParam(range.minPk, ctx.pkIsNumeric, ctx.tgtPkColMeta));
            bindJdbcParam(ps, 2, parsePkParam(range.maxPk, ctx.pkIsNumeric, ctx.tgtPkColMeta));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    if (fetchedRows >= MAX_LEAF_FETCH_LIMIT) {
                        state.leafTruncated = true;
                        break;
                    }
                    fetchedRows++;
                    Map<String, String> rowMap = new LinkedHashMap<String, String>();
                    String pkStr = null;
                    for (int i = 0; i < mappings.size(); i++) {
                        String col = mappings.get(i).getTargetCol().trim();
                        Object v = readCellValue(rs, i + 1);
                        if (col.equalsIgnoreCase(ctx.tgtPkCol)) {
                            pkStr = formatPkValue(v, ctx.pkIsNumeric);
                        }
                        rowMap.put(col, normalizeCellValue(v));
                    }
                    if (pkStr != null) {
                        actualByPk.put(pkStr, rowMap);
                    }
                }
            }
        }
        return actualByPk;
    }

    private SourceRowsBatch fetchSourceRowsByPks(
            Connection srcConn, ResolvedTableContext ctx, List<String> pkStrings) throws Exception {
        String qSrcPk = ctx.srcDialect.sqlQuoter().quoteIdentifier(ctx.srcPkAlias);
        List<RowData> allRows = new ArrayList<RowData>(pkStrings.size());
        List<String> foundPkStrings = new ArrayList<String>(pkStrings.size());
        RowSchema schema = null;

        for (int offset = 0; offset < pkStrings.size(); offset += REPAIR_CHUNK_SIZE) {
            List<String> chunk = pkStrings.subList(offset, Math.min(pkStrings.size(), offset + REPAIR_CHUNK_SIZE));
            StringBuilder inClause = new StringBuilder();
            for (int i = 0; i < chunk.size(); i++) {
                if (i > 0) inClause.append(", ");
                inClause.append("?");
            }
            String sql = "SELECT * FROM (" + ctx.compiledSource.getSql() + "\n) v_src WHERE "
                    + qSrcPk + " IN (" + inClause + ")";
            try (PreparedStatement ps = srcConn.prepareStatement(sql)) {
                applyQueryTimeout(ps);
                for (int i = 0; i < chunk.size(); i++) {
                    bindJdbcParam(ps, i + 1, parsePkParam(chunk.get(i), ctx.pkIsNumeric, ctx.srcPkColMeta));
                }
                try (ResultSet rs = ps.executeQuery()) {
                    if (schema == null) {
                        schema = buildRowSchemaFromResultSet(ctx.compiledSource, rs.getMetaData());
                    }
                    int pkIdx = resolvePkIndex(schema, ctx.srcPkAlias);
                    int colCount = schema.size();
                    while (rs.next()) {
                        RowData rd = new RowData(colCount);
                        for (int i = 0; i < colCount; i++) {
                            rd.set(i, readCellValue(rs, i + 1));
                        }
                        if (pkIdx >= 0) {
                            String pkFormatted = formatPkValue(rd.get(pkIdx), ctx.pkIsNumeric);
                            rd.setSourcePk(pkFormatted);
                            if (pkFormatted != null) {
                                foundPkStrings.add(pkFormatted);
                            }
                        }
                        allRows.add(rd);
                    }
                }
            }
        }
        return new SourceRowsBatch(schema, allRows, foundPkStrings);
    }

    private int updateExistingRowsByPk(
            Connection tgtConn,
            DbDialect tgtDialect,
            String schema,
            String table,
            List<ColumnMeta> orderedWriteCols,
            int pkColIdx,
            List<TargetRow> conflictRows,
            List<String> errorOut) throws SQLException {
        List<Integer> nonPkIndexes = new ArrayList<Integer>();
        StringBuilder setClause = new StringBuilder();
        for (int i = 0; i < orderedWriteCols.size(); i++) {
            if (i == pkColIdx) continue;
            if (setClause.length() > 0) setClause.append(", ");
            setClause.append(tgtDialect.sqlQuoter().quoteIdentifier(orderedWriteCols.get(i).getName())).append(" = ?");
            nonPkIndexes.add(i);
        }
        if (nonPkIndexes.isEmpty()) {
            return conflictRows.size();
        }
        String pkQuoted = tgtDialect.sqlQuoter().quoteIdentifier(orderedWriteCols.get(pkColIdx).getName());
        String updateSql = "UPDATE " + tgtDialect.sqlQuoter().qualifyTable(schema, table)
                + " SET " + setClause + " WHERE " + pkQuoted + " = ?";

        int updated = 0;
        boolean prevAuto = tgtConn.getAutoCommit();
        try {
            if (prevAuto) {
                tgtConn.setAutoCommit(false);
            }
            try (PreparedStatement ps = tgtConn.prepareStatement(updateSql)) {
                for (TargetRow row : conflictRows) {
                    try {
                        Object[] vals = row.getValues();
                        int p = 1;
                        for (Integer colIdx : nonPkIndexes) {
                            bindJdbcParam(ps, p++, vals[colIdx]);
                        }
                        bindJdbcParam(ps, p, vals[pkColIdx]);
                        ps.executeUpdate();
                        updated++;
                    } catch (SQLException ex) {
                        errorOut.add("PK=" + row.getSourcePk() + ": UPDATE 回退失败 - " + ex.getMessage());
                    }
                }
            }
            tgtConn.commit();
        } finally {
            try {
                if (prevAuto) {
                    tgtConn.setAutoCommit(true);
                }
            } catch (SQLException ignored) {
            }
        }
        return updated;
    }

    // =========================================================================
    // Bisect Interval Split Helpers
    // =========================================================================

    private boolean canSplitInterval(boolean numeric, String minPk, String maxPk, boolean minInc, boolean maxInc) {
        if (minPk == null || maxPk == null) return false;
        if (numeric) {
            BigInteger lo = toBigInteger(minPk);
            BigInteger hi = toBigInteger(maxPk);
            if (lo == null || hi == null) return false;
            if (!minInc) lo = lo.add(BigInteger.ONE);
            if (!maxInc) hi = hi.subtract(BigInteger.ONE);
            return hi.compareTo(lo) > 0;
        }
        return !minPk.equals(maxPk);
    }

    private SplitPair splitInterval(
            Connection srcConn, Connection tgtConn, ResolvedTableContext ctx,
            BucketInterval range, long srcCount, long tgtCount, boolean severeNumericSkew) {
        if (ctx.pkIsNumeric) {
            BigInteger lo = toBigInteger(range.minPk);
            BigInteger hi = toBigInteger(range.maxPk);
            if (lo == null || hi == null) {
                return null;
            }
            if (!range.minInclusive) lo = lo.add(BigInteger.ONE);
            if (!range.maxInclusive) hi = hi.subtract(BigInteger.ONE);
            if (hi.compareTo(lo) <= 0) {
                return null;
            }

            BigInteger origSpan = hi.subtract(lo);
            BucketInterval activeRange = new BucketInterval(0, lo.toString(), hi.toString(), true, true);
            if (severeNumericSkew) {
                BigInteger[] tightened = queryRangeNumericMinMax(srcConn, tgtConn, ctx, activeRange);
                if (tightened != null && tightened[0] != null && tightened[1] != null) {
                    BigInteger tLo = tightened[0].compareTo(lo) > 0 ? tightened[0] : lo;
                    BigInteger tHi = tightened[1].compareTo(hi) < 0 ? tightened[1] : hi;
                    if (tHi.compareTo(tLo) <= 0) {
                        return null;
                    }
                    BigInteger newSpan = tHi.subtract(tLo);
                    lo = tLo;
                    hi = tHi;
                    activeRange = new BucketInterval(0, lo.toString(), hi.toString(), true, true);
                    // If MIN/MAX could not shrink the range meaningfully (outliers at both ends), try median split
                    long maxSide = Math.max(srcCount, tgtCount);
                    if (origSpan.compareTo(BigInteger.ZERO) > 0
                            && newSpan.multiply(BigInteger.valueOf(10L)).compareTo(origSpan.multiply(BigInteger.valueOf(9L))) > 0
                            && maxSide <= 200_000L) {
                        SplitPair medianSplit = splitNumericByRowNumberMedian(
                                srcConn, tgtConn, ctx, activeRange, lo, hi, srcCount, tgtCount);
                        if (medianSplit != null) {
                            return medianSplit;
                        }
                    }
                }
            }

            BigInteger mid = lo.add(hi).divide(BigInteger.valueOf(2L));
            BigInteger rightLo = mid.add(BigInteger.ONE);
            if (rightLo.compareTo(hi) > 0) {
                return null;
            }
            return new SplitPair(lo.toString(), mid.toString(), true, true,
                    rightLo.toString(), hi.toString(), true, true);
        }

        // String median query via ROW_NUMBER()
        boolean useSource = srcCount >= tgtCount;
        long total = Math.max(srcCount, tgtCount);
        if (total < 2L) return null;
        long midRn = total / 2L;
        DbDialect dialect = useSource ? ctx.srcDialect : ctx.tgtDialect;
        String qPk = dialect.sqlQuoter().quoteIdentifier(useSource ? ctx.srcPkAlias : ctx.tgtPkCol);
        String fromPart = useSource ? "(" + ctx.compiledSource.getSql() + ") v_src" : ctx.qualifiedTgt;
        String opLo = range.minInclusive ? " >= ? " : " > ? ";
        String opHi = range.maxInclusive ? " <= ?" : " < ?";

        String sql = "SELECT pk_val FROM ("
                + "SELECT " + qPk + " AS pk_val, ROW_NUMBER() OVER (ORDER BY " + qPk + ") AS rn "
                + "FROM " + fromPart + " WHERE " + qPk + opLo + "AND " + qPk + opHi
                + ") v_mid WHERE rn = " + midRn;
        try (PreparedStatement ps = (useSource ? srcConn : tgtConn).prepareStatement(sql)) {
            applyQueryTimeout(ps);
            ps.setString(1, range.minPk);
            ps.setString(2, range.maxPk);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    String mid = rs.getString(1);
                    if (mid != null && !mid.equals(range.maxPk)
                            && (!mid.equals(range.minPk) || range.minInclusive)) {
                        return new SplitPair(range.minPk, mid, range.minInclusive, true,
                                mid, range.maxPk, false, range.maxInclusive);
                    }
                }
            }
        } catch (Exception ex) {
            log.debug("字符串区间中位点查询失败，回退叶子检查: {}", ex.getMessage());
        }
        return null;
    }

    private BigInteger[] queryRangeNumericMinMax(
            final Connection srcConn, final Connection tgtConn, final ResolvedTableContext ctx,
            final BucketInterval range) {
        try {
            BigInteger[] srcPair;
            BigInteger[] tgtPair;
            if (ioExecutor != null) {
                Future<BigInteger[]> tgtFut = ioExecutor.submit(new Callable<BigInteger[]>() {
                    @Override
                    public BigInteger[] call() throws Exception {
                        return executeRangeNumericMinMax(tgtConn, ctx, range, false);
                    }
                });
                srcPair = executeRangeNumericMinMax(srcConn, ctx, range, true);
                tgtPair = tgtFut.get();
            } else {
                srcPair = executeRangeNumericMinMax(srcConn, ctx, range, true);
                tgtPair = executeRangeNumericMinMax(tgtConn, ctx, range, false);
            }
            BigInteger lo = minBigInt(srcPair != null ? srcPair[0] : null, tgtPair != null ? tgtPair[0] : null);
            BigInteger hi = maxBigInt(srcPair != null ? srcPair[1] : null, tgtPair != null ? tgtPair[1] : null);
            if (lo != null && hi != null) {
                return new BigInteger[] { lo, hi };
            }
        } catch (Exception ex) {
            log.debug("稀疏数值主键区间 MIN/MAX 收紧失败，继续均值切分: {}", ex.getMessage());
        }
        return null;
    }

    private BigInteger[] executeRangeNumericMinMax(
            Connection conn, ResolvedTableContext ctx, BucketInterval range, boolean isSource) throws SQLException {
        DbDialect dialect = isSource ? ctx.srcDialect : ctx.tgtDialect;
        String qPk = dialect.sqlQuoter().quoteIdentifier(isSource ? ctx.srcPkAlias : ctx.tgtPkCol);
        String fromClause = isSource ? "(" + ctx.compiledSource.getSql() + ") v_src" : ctx.qualifiedTgt;
        String opLo = range.minInclusive ? " >= ? " : " > ? ";
        String opHi = range.maxInclusive ? " <= ?" : " < ?";
        String sql = "SELECT MIN(" + qPk + "), MAX(" + qPk + ") FROM " + fromClause
                + " WHERE " + qPk + opLo + "AND " + qPk + opHi;
        ColumnMeta pkMeta = isSource ? ctx.srcPkColMeta : ctx.tgtPkColMeta;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            applyQueryTimeout(ps);
            bindJdbcParam(ps, 1, parsePkParam(range.minPk, true, pkMeta));
            bindJdbcParam(ps, 2, parsePkParam(range.maxPk, true, pkMeta));
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    BigInteger lo = toBigInteger(formatPkValue(rs.getObject(1), true));
                    BigInteger hi = toBigInteger(formatPkValue(rs.getObject(2), true));
                    return new BigInteger[] { lo, hi };
                }
            }
        }
        return null;
    }

    private SplitPair splitNumericByRowNumberMedian(
            Connection srcConn, Connection tgtConn, ResolvedTableContext ctx,
            BucketInterval range, BigInteger lo, BigInteger hi, long srcCount, long tgtCount) {
        boolean useSource = srcCount >= tgtCount;
        long total = Math.max(srcCount, tgtCount);
        if (total < 2L) return null;
        long midRn = total / 2L;
        DbDialect dialect = useSource ? ctx.srcDialect : ctx.tgtDialect;
        String qPk = dialect.sqlQuoter().quoteIdentifier(useSource ? ctx.srcPkAlias : ctx.tgtPkCol);
        String fromPart = useSource ? "(" + ctx.compiledSource.getSql() + ") v_src" : ctx.qualifiedTgt;
        ColumnMeta pkMeta = useSource ? ctx.srcPkColMeta : ctx.tgtPkColMeta;
        String sql = "SELECT pk_val FROM ("
                + "SELECT " + qPk + " AS pk_val, ROW_NUMBER() OVER (ORDER BY " + qPk + ") AS rn "
                + "FROM " + fromPart + " WHERE " + qPk + " >= ? AND " + qPk + " <= ?"
                + ") v_mid WHERE rn = " + midRn;
        try (PreparedStatement ps = (useSource ? srcConn : tgtConn).prepareStatement(sql)) {
            applyQueryTimeout(ps);
            bindJdbcParam(ps, 1, parsePkParam(range.minPk, true, pkMeta));
            bindJdbcParam(ps, 2, parsePkParam(range.maxPk, true, pkMeta));
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    BigInteger mid = toBigInteger(formatPkValue(rs.getObject(1), true));
                    if (mid != null && mid.compareTo(lo) >= 0 && mid.compareTo(hi) < 0) {
                        BigInteger rightLo = mid.add(BigInteger.ONE);
                        if (rightLo.compareTo(hi) <= 0) {
                            return new SplitPair(lo.toString(), mid.toString(), true, true,
                                    rightLo.toString(), hi.toString(), true, true);
                        }
                    }
                }
            }
        } catch (Exception ex) {
            log.debug("稀疏数值主键中位点查询失败，回退均值切分: {}", ex.getMessage());
        }
        return null;
    }

    // =========================================================================
    // Utility & Normalization Helpers
    // =========================================================================

    private MigExecBatch requireBatch(Long batchId) {
        MigExecBatch batch = batchMapper.selectById(batchId);
        if (batch == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "迁移批次不存在: " + batchId);
        }
        return batch;
    }

    private JobTargetCandidate locateJobTargetCandidate(Long batchId, String jobCode, String targetTable) {
        List<MigExecJobRun> jobRuns = jobRunMapper.selectList(
                new LambdaQueryWrapper<MigExecJobRun>()
                        .eq(MigExecJobRun::getBatchId, batchId)
                        .orderByAsc(MigExecJobRun::getId));
        if (jobRuns == null || jobRuns.isEmpty()) {
            throw new BizException(ErrorCode.NOT_FOUND, "批次下无任务运行记录: " + batchId);
        }
        for (MigExecJobRun jr : jobRuns) {
            if (!isBlank(jobCode) && !jobCode.trim().equalsIgnoreCase(jr.getJobCode())) {
                continue;
            }
            if (isBlank(jr.getDslSnapshotJson())) continue;
            try {
                MappingJobDsl dsl = objectMapper.readValue(jr.getDslSnapshotJson(), MappingJobDsl.class);
                if (dsl == null || dsl.getTargets() == null) continue;
                for (MappingJobDsl.TargetTableSpec ts : dsl.getTargets()) {
                    if (ts != null && ts.getTable() != null && ts.getTable().equalsIgnoreCase(targetTable.trim())) {
                        return new JobTargetCandidate(jr, dsl, ts);
                    }
                }
            } catch (Exception ignored) {
            }
        }
        throw new BizException(ErrorCode.NOT_FOUND,
                "批次 " + batchId + " 中未找到目标表 " + targetTable + (isBlank(jobCode) ? "" : (" (job=" + jobCode + ")")));
    }

    private Map<String, List<ColumnMeta>> buildTargetColMetasMap(
            MappingJobDsl dsl, MappingJobDsl.TargetTableSpec matchedTs, TableMeta matchedTm,
            String defaultSchema, Long tgtDsId) {
        Map<String, List<ColumnMeta>> map = new LinkedHashMap<String, List<ColumnMeta>>();
        String matchedKey = matchedTs.getTargetId() != null ? matchedTs.getTargetId() : matchedTs.getTable();
        for (MappingJobDsl.TargetTableSpec ts : dsl.getTargets()) {
            if (ts == null || ts.getTable() == null) continue;
            String k = ts.getTargetId() != null ? ts.getTargetId() : ts.getTable();
            if (k.equals(matchedKey)) {
                map.put(k, matchedTm.getColumns());
            } else {
                try {
                    String sc = resolveSchema(ts.getSchema(), defaultSchema);
                    TableMeta other = metadataService.inspectTable(tgtDsId, sc, ts.getTable());
                    map.put(k, other != null ? other.getColumns() : Collections.<ColumnMeta>emptyList());
                } catch (Exception ignored) {
                    map.put(k, Collections.<ColumnMeta>emptyList());
                }
            }
        }
        return map;
    }

    private List<ColumnMeta> buildOrderedWriteCols(MappingJobDsl.TargetTableSpec ts, TableMeta tm) {
        Map<String, ColumnMeta> byLower = new HashMap<String, ColumnMeta>();
        for (ColumnMeta c : tm.getColumns()) {
            byLower.put(c.getName().toLowerCase(), c);
        }
        List<MappingJobDsl.FieldMappingSpec> effMappings = MappingJobDsl.effectiveFieldMappings(ts);
        List<ColumnMeta> ordered = new ArrayList<ColumnMeta>(effMappings.size());
        for (MappingJobDsl.FieldMappingSpec fm : effMappings) {
            String tgtColName = fm.getTargetCol().trim();
            ColumnMeta cm = byLower.get(tgtColName.toLowerCase());
            if (cm == null) {
                cm = new ColumnMeta();
                cm.setName(tgtColName);
            }
            ordered.add(cm);
        }
        return ordered;
    }

    private int findColIndexIgnoreCase(List<ColumnMeta> cols, String colName) {
        for (int i = 0; i < cols.size(); i++) {
            if (cols.get(i).getName().equalsIgnoreCase(colName)) {
                return i;
            }
        }
        return -1;
    }

    private void prewarmMetadata(
            final MigDatasource srcDs,
            final MigDatasource tgtDs,
            final Map<String, Set<String>> srcTablesBySchema,
            final Map<String, Set<String>> tgtTablesBySchema,
            final Map<String, TableMeta> srcMetaCache,
            final Map<String, TableMeta> tgtMetaCache) {
        Runnable srcJob = new Runnable() {
            @Override
            public void run() {
                for (Map.Entry<String, Set<String>> e : srcTablesBySchema.entrySet()) {
                    String sc = e.getKey().isEmpty() ? null : e.getKey();
                    try {
                        Map<String, TableMeta> bm = metadataService.inspectTablesBatch(srcDs.getId(), sc, e.getValue(), false);
                        for (Map.Entry<String, TableMeta> me : bm.entrySet()) {
                            if (me.getKey() != null && me.getValue() != null) {
                                srcMetaCache.put(schemaTableKey(sc, me.getKey()), me.getValue());
                            }
                        }
                    } catch (Exception ignored) {
                    }
                }
            }
        };
        Runnable tgtJob = new Runnable() {
            @Override
            public void run() {
                for (Map.Entry<String, Set<String>> e : tgtTablesBySchema.entrySet()) {
                    String sc = e.getKey().isEmpty() ? null : e.getKey();
                    try {
                        Map<String, TableMeta> bm = metadataService.inspectTablesBatch(tgtDs.getId(), sc, e.getValue(), false);
                        for (Map.Entry<String, TableMeta> me : bm.entrySet()) {
                            if (me.getKey() != null && me.getValue() != null) {
                                tgtMetaCache.put(schemaTableKey(sc, me.getKey()), me.getValue());
                            }
                        }
                    } catch (Exception ignored) {
                    }
                }
            }
        };
        if (ioExecutor != null) {
            Future<?> f1 = ioExecutor.submit(srcJob);
            Future<?> f2 = ioExecutor.submit(tgtJob);
            try { f1.get(); } catch (Exception ignored) {}
            try { f2.get(); } catch (Exception ignored) {}
        } else {
            srcJob.run();
            tgtJob.run();
        }
    }

    private void collectSourceTables(MappingJobDsl dsl, String defaultSchema, Map<String, Set<String>> out) {
        if (dsl == null || dsl.getSource() == null) return;
        MappingJobDsl.SourceSpec src = dsl.getSource();
        String mode = src.getMode() != null ? src.getMode().toUpperCase() : "SINGLE";
        if ("CUSTOM_SQL".equals(mode)) return;
        if ("UNION".equals(mode)) {
            if (src.getUnionSources() != null) {
                for (MappingJobDsl.UnionSourceSpec u : src.getUnionSources()) {
                    if (u != null && !isBlank(u.getTable())) {
                        String sc = resolveSchema(u.getSchema(), defaultSchema);
                        out.computeIfAbsent(sc != null ? sc : "", k -> new LinkedHashSet<String>()).add(u.getTable().trim());
                    }
                }
            }
            return;
        }
        if (src.getBaseTable() != null && !isBlank(src.getBaseTable().getTable())) {
            String sc = resolveSchema(src.getBaseTable().getSchema(), defaultSchema);
            out.computeIfAbsent(sc != null ? sc : "", k -> new LinkedHashSet<String>())
                    .add(src.getBaseTable().getTable().trim());
        }
        if ("JOIN".equals(mode) && src.getJoins() != null) {
            for (MappingJobDsl.JoinSpec j : src.getJoins()) {
                if (j != null && !isBlank(j.getTable())) {
                    String sc = resolveSchema(j.getSchema(), defaultSchema);
                    out.computeIfAbsent(sc != null ? sc : "", k -> new LinkedHashSet<String>()).add(j.getTable().trim());
                }
            }
        }
    }

    private RowSchema buildRowSchemaFromResultSet(
            SourceSqlBuilder.CompiledSourceSql compiled, ResultSetMetaData rsmd) throws SQLException {
        if (compiled.getColumnAliases() != null && !compiled.getColumnAliases().isEmpty()) {
            List<String> names = new ArrayList<String>(compiled.getColumnAliases());
            List<CanonicalType> types = new ArrayList<CanonicalType>(names.size());
            for (int i = 0; i < names.size(); i++) {
                ColumnMeta cm = (compiled.getColumnMetas() != null && i < compiled.getColumnMetas().size())
                        ? compiled.getColumnMetas().get(i) : null;
                types.add(cm != null && cm.getCanonicalType() != null ? cm.getCanonicalType() : CanonicalType.STRING);
            }
            return new RowSchema(names, types, compiled.getPkColumnAliases());
        }
        int cnt = rsmd.getColumnCount();
        List<String> names = new ArrayList<String>(cnt);
        List<CanonicalType> types = new ArrayList<CanonicalType>(cnt);
        for (int i = 1; i <= cnt; i++) {
            names.add(rsmd.getColumnLabel(i));
            types.add(CanonicalType.STRING);
        }
        return new RowSchema(names, types);
    }

    private int resolvePkIndex(RowSchema schema, String srcPkAlias) {
        Integer idx = schema.indexOf(srcPkAlias);
        return idx != null ? idx.intValue() : -1;
    }

    private static TableBucketVerifyResult markSkipped(TableBucketVerifyResult res, String reason, long startNs) {
        res.setStatus("SKIPPED");
        res.setPassed(true);
        res.setSkipReason(reason);
        res.setElapsedMs(elapsedMs(startNs));
        return res;
    }

    private static String normalizedTextColExpr(String dbType, String colExpr) {
        String dt = dbType != null ? dbType.toUpperCase() : "";
        if ("ORACLE".equals(dt)) {
            return colExpr;
        }
        return "CASE WHEN " + colExpr + " = '' THEN NULL ELSE " + colExpr + " END";
    }

    private static String normalizeDialectFamily(String dbType) {
        String dt = dbType != null ? dbType.trim().toUpperCase() : "";
        if (dt.contains("ORACLE")) return "ORACLE";
        if (dt.contains("DM") || dt.contains("DAMENG")) return "DM";
        if (dt.contains("POSTGRES") || dt.contains("OPENGAUSS") || dt.contains("KINGBASE")) return "PG";
        if (dt.contains("MYSQL") || dt.contains("MARIADB")) return "MYSQL";
        if (dt.contains("SQLSERVER") || dt.contains("MSSQL")) return "MSSQL";
        if (dt.contains("H2")) return "H2";
        return dt;
    }

    private static boolean hasCrossDialectCollationRisk(String srcDbType, String tgtDbType) {
        String sf = normalizeDialectFamily(srcDbType);
        String tf = normalizeDialectFamily(tgtDbType);
        if (sf.isEmpty() || tf.isEmpty() || sf.equals(tf)) {
            return false;
        }
        return "PG".equals(sf) || "PG".equals(tf)
                || "MYSQL".equals(sf) || "MYSQL".equals(tf)
                || "MSSQL".equals(sf) || "MSSQL".equals(tf);
    }

    private static void validateNumericPkBound(String raw, String fieldName) {
        if (raw == null || raw.trim().isEmpty()) {
            throw new BizException(ErrorCode.INVALID_PARAM, "数值型主键区间边界必须为合法数字 (" + fieldName + ")");
        }
        try {
            new BigDecimal(raw.trim());
        } catch (NumberFormatException ex) {
            throw new BizException(ErrorCode.INVALID_PARAM, "数值型主键区间边界必须为合法数字 (" + fieldName + ")");
        }
    }

    private static String joinStrings(java.util.Collection<String> items, String sep) {
        if (items == null || items.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        boolean first = true;
        for (String s : items) {
            if (!first) sb.append(sep);
            sb.append(s);
            first = false;
        }
        return sb.toString();
    }

    private static String charLengthExpr(String dbType, String colExpr) {
        String dt = dbType != null ? dbType.toUpperCase() : "";
        if (dt.contains("MYSQL") || dt.contains("MARIADB")) {
            return "CHAR_LENGTH(" + colExpr + ")";
        }
        return "LENGTH(" + colExpr + ")";
    }

    private static boolean isIntegralOrNumericPk(ColumnMeta tgtPk, ColumnMeta srcPk) {
        CanonicalType ct = tgtPk != null ? tgtPk.getCanonicalType() : null;
        boolean tgtNum = ct == CanonicalType.TINYINT || ct == CanonicalType.SMALLINT
                || ct == CanonicalType.INT || ct == CanonicalType.BIGINT
                || (ct == CanonicalType.DECIMAL && (tgtPk.getScale() == 0));
        if (!tgtNum) return false;
        if (srcPk != null && srcPk.getCanonicalType() != null) {
            CanonicalType sct = srcPk.getCanonicalType();
            return sct == CanonicalType.TINYINT || sct == CanonicalType.SMALLINT
                    || sct == CanonicalType.INT || sct == CanonicalType.BIGINT
                    || sct == CanonicalType.DECIMAL;
        }
        return true;
    }

    private static boolean isNumericAggType(CanonicalType ct) {
        return ct == CanonicalType.TINYINT || ct == CanonicalType.SMALLINT
                || ct == CanonicalType.INT || ct == CanonicalType.BIGINT
                || ct == CanonicalType.DECIMAL;
    }

    private static boolean isTextAggType(CanonicalType ct) {
        return ct == CanonicalType.STRING;
    }

    private static boolean isNonDeterministicExpr(String expr) {
        if (expr == null) return false;
        String low = expr.toLowerCase();
        return low.contains("now(") || low.contains("uuid(") || low.contains("uuid32(")
                || low.contains("uuid7(") || low.contains("uuid7_32(")
                || low.contains("snowflake(") || low.contains("seqnext(") || low.contains("tableseq(") || low.contains("timestamp()");
    }

    private static Object parsePkParam(String pkStr, boolean numeric, ColumnMeta colMeta) {
        if (pkStr == null) return null;
        if (!numeric) return pkStr;
        String trimmed = pkStr.trim();
        CanonicalType ct = colMeta != null ? colMeta.getCanonicalType() : CanonicalType.BIGINT;
        try {
            if (ct == CanonicalType.INT || ct == CanonicalType.SMALLINT || ct == CanonicalType.TINYINT) {
                return Integer.valueOf(new BigInteger(trimmed).intValueExact());
            }
            if (ct == CanonicalType.BIGINT) {
                return Long.valueOf(new BigInteger(trimmed).longValueExact());
            }
            return new BigDecimal(trimmed);
        } catch (Exception ex) {
            try {
                return new BigDecimal(trimmed);
            } catch (Exception ignored) {
                return trimmed;
            }
        }
    }

    private static void bindJdbcParam(PreparedStatement ps, int index, Object val) throws SQLException {
        if (val == null) {
            ps.setObject(index, null);
        } else if (val instanceof LocalDateTime) {
            ps.setTimestamp(index, Timestamp.valueOf((LocalDateTime) val));
        } else if (val instanceof LocalDate) {
            ps.setDate(index, Date.valueOf((LocalDate) val));
        } else if (val instanceof LocalTime) {
            ps.setTime(index, Time.valueOf((LocalTime) val));
        } else {
            ps.setObject(index, val);
        }
    }

    private static String formatPkValue(Object v, boolean numeric) {
        if (v == null) return null;
        if (numeric) {
            if (v instanceof BigInteger) return ((BigInteger) v).toString();
            if (v instanceof BigDecimal) return ((BigDecimal) v).toBigInteger().toString();
            if (v instanceof Number) return String.valueOf(((Number) v).longValue());
            BigInteger bi = toBigInteger(String.valueOf(v));
            return bi != null ? bi.toString() : String.valueOf(v).trim();
        }
        return String.valueOf(v);
    }

    private static BigInteger toBigInteger(String s) {
        if (s == null || s.trim().isEmpty()) return null;
        try {
            return new BigDecimal(s.trim()).toBigInteger();
        } catch (Exception ignored) {
            return null;
        }
    }

    private static BigInteger minBigInt(BigInteger a, BigInteger b) {
        if (a == null) return b;
        if (b == null) return a;
        return a.compareTo(b) <= 0 ? a : b;
    }

    private static BigInteger maxBigInt(BigInteger a, BigInteger b) {
        if (a == null) return b;
        if (b == null) return a;
        return a.compareTo(b) >= 0 ? a : b;
    }

    private static String minString(String a, String b) {
        if (a == null) return b;
        if (b == null) return a;
        return a.compareTo(b) <= 0 ? a : b;
    }

    private static String maxString(String a, String b) {
        if (a == null) return b;
        if (b == null) return a;
        return a.compareTo(b) >= 0 ? a : b;
    }

    private static void sortPkStrings(List<String> pks, final boolean numeric) {
        Collections.sort(pks, new Comparator<String>() {
            @Override
            public int compare(String a, String b) {
                if (a == null && b == null) return 0;
                if (a == null) return -1;
                if (b == null) return 1;
                if (numeric) {
                    BigInteger ba = toBigInteger(a);
                    BigInteger bb = toBigInteger(b);
                    if (ba != null && bb != null) {
                        return ba.compareTo(bb);
                    }
                }
                return a.compareTo(b);
            }
        });
    }

    private static String computeFingerprintHash(BucketAgg agg, boolean ignoreTextCollationOrder) {
        StringBuilder sb = new StringBuilder(128);
        sb.append("c=").append(agg.count);
        for (int i = 0; i < agg.numSums.length; i++) {
            sb.append("|n").append(i).append('=')
                    .append(fmtDec(agg.numSums[i])).append(',')
                    .append(fmtDec(agg.numMins[i])).append(',')
                    .append(fmtDec(agg.numMaxs[i])).append(',')
                    .append(agg.numNulls[i]);
        }
        for (int i = 0; i < agg.txtLenSums.length; i++) {
            sb.append("|s").append(i).append('=')
                    .append(agg.txtLenSums[i]).append(',');
            if (!ignoreTextCollationOrder) {
                sb.append(agg.txtMins[i] != null ? agg.txtMins[i].trim() : "").append(',')
                        .append(agg.txtMaxs[i] != null ? agg.txtMaxs[i].trim() : "").append(',');
            }
            sb.append(agg.txtNulls[i]).append(',')
                    .append(agg.txtMaxLens[i]).append(',')
                    .append(agg.txtMinLens[i]);
        }
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(sb.toString().getBytes(StandardCharsets.UTF_8));
            char[] hex = new char[12];
            for (int i = 0; i < 6; i++) {
                int b = digest[i] & 0xFF;
                hex[i * 2] = HEX_CHARS[b >>> 4];
                hex[i * 2 + 1] = HEX_CHARS[b & 0x0F];
            }
            return new String(hex);
        } catch (Exception ex) {
            return Integer.toHexString(sb.toString().hashCode());
        }
    }

    private static Map<String, String> buildSrcAliasLookup(SourceSqlBuilder.CompiledSourceSql compiled) {
        Map<String, String> map = new HashMap<String, String>();
        if (compiled.getColumnAliases() != null) {
            for (String a : compiled.getColumnAliases()) {
                String phys = compiled.resolvePhysicalAlias(a);
                map.put(a.toLowerCase(), phys);
                if (phys != null && !phys.equalsIgnoreCase(a)) {
                    map.putIfAbsent(phys.toLowerCase(), phys);
                }
                int dot = a.lastIndexOf('.');
                if (dot > 0 && dot < a.length() - 1) {
                    map.putIfAbsent(a.substring(dot + 1).toLowerCase(), phys);
                }
            }
        }
        return map;
    }

    private static Map<String, ColumnMeta> buildSrcMetaLookup(SourceSqlBuilder.CompiledSourceSql compiled) {
        Map<String, ColumnMeta> map = new HashMap<String, ColumnMeta>();
        if (compiled.getColumnAliases() != null && compiled.getColumnMetas() != null) {
            int n = Math.min(compiled.getColumnAliases().size(), compiled.getColumnMetas().size());
            for (int i = 0; i < n; i++) {
                String alias = compiled.getColumnAliases().get(i);
                ColumnMeta cm = compiled.getColumnMetas().get(i);
                if (alias != null && cm != null) {
                    map.put(alias.toLowerCase(), cm);
                    String phys = compiled.resolvePhysicalAlias(alias);
                    if (phys != null) {
                        map.put(phys.toLowerCase(), cm);
                    }
                }
            }
        }
        return map;
    }

    private static String resolveSourceAlias(String sourceCol, Map<String, String> lookup) {
        if (sourceCol == null || sourceCol.trim().isEmpty()) return null;
        String exact = lookup.get(sourceCol.trim().toLowerCase());
        if (exact != null) return exact;
        int dot = sourceCol.lastIndexOf('.');
        if (dot > 0 && dot < sourceCol.length() - 1) {
            return lookup.get(sourceCol.substring(dot + 1).trim().toLowerCase());
        }
        return null;
    }

    private static Object readCellValue(ResultSet rs, int colIndex) throws Exception {
        Object v = rs.getObject(colIndex);
        if (v == null) return null;
        if (v instanceof Clob) {
            Clob clob = (Clob) v;
            try {
                long len = clob.length();
                return len == 0L ? "" : clob.getSubString(1L, (int) Math.min(len, Integer.MAX_VALUE));
            } finally {
                try { clob.free(); } catch (Throwable ignored) {}
            }
        }
        if (v instanceof Blob) {
            Blob blob = (Blob) v;
            try {
                long len = blob.length();
                return len == 0L ? new byte[0] : blob.getBytes(1L, (int) Math.min(len, Integer.MAX_VALUE));
            } finally {
                try { blob.free(); } catch (Throwable ignored) {}
            }
        }
        String cls = v.getClass().getName();
        if (cls.startsWith("oracle.sql.TIMESTAMP") || cls.startsWith("oracle.sql.DATE")) {
            return rs.getTimestamp(colIndex);
        }
        return v;
    }

    private static String readSafeString(ResultSet rs, int colIndex) throws SQLException {
        Object v = rs.getObject(colIndex);
        if (v == null) return null;
        if (v instanceof Clob) {
            Clob clob = (Clob) v;
            try {
                long len = clob.length();
                return len == 0L ? "" : clob.getSubString(1L, (int) Math.min(len, Integer.MAX_VALUE));
            } finally {
                try { clob.free(); } catch (Throwable ignored) {}
            }
        }
        return String.valueOf(v);
    }

    private static String normalizeCellValue(Object v) {
        if (v == null) return null;
        if (v instanceof byte[]) {
            byte[] bytes = (byte[]) v;
            char[] out = new char[bytes.length * 2];
            for (int i = 0; i < bytes.length; i++) {
                int b = bytes[i] & 0xFF;
                out[i * 2] = HEX_CHARS[b >>> 4];
                out[i * 2 + 1] = HEX_CHARS[b & 0x0F];
            }
            return new String(out);
        }
        if (v instanceof BigDecimal) {
            return fmtDec((BigDecimal) v);
        }
        if (v instanceof Number) {
            try {
                return fmtDec(new BigDecimal(String.valueOf(v)));
            } catch (Exception ignored) {
            }
        }
        if (v instanceof Timestamp) {
            return ((Timestamp) v).toLocalDateTime().format(DT_FMT);
        }
        if (v instanceof LocalDateTime) {
            return ((LocalDateTime) v).format(DT_FMT);
        }
        if (v instanceof Date) {
            return ((Date) v).toLocalDate().toString();
        }
        if (v instanceof LocalDate) {
            return ((LocalDate) v).toString();
        }
        String s = String.valueOf(v);
        if (s.matches("^\\d{4}-\\d{2}-\\d{2}[ T]\\d{2}:\\d{2}:\\d{2}(\\.\\d+)?$")) {
            return s.substring(0, 19).replace('T', ' ');
        }
        return s.trim();
    }

    private static boolean equalsCell(String a, String b) {
        if ((a == null || a.trim().isEmpty()) && (b == null || b.trim().isEmpty())) return true;
        if (a == null || b == null) return false;
        String ta = a.trim();
        String tb = b.trim();
        if (ta.equals(tb)) return true;
        try {
            BigDecimal da = new BigDecimal(ta);
            BigDecimal db = new BigDecimal(tb);
            return da.subtract(db).abs().compareTo(SUM_TOLERANCE) <= 0;
        } catch (Exception ignored) {
            return false;
        }
    }

    private static boolean eqDec(BigDecimal a, BigDecimal b) {
        if (a == null && b == null) return true;
        if (a == null) return b.abs().compareTo(SUM_TOLERANCE) <= 0;
        if (b == null) return a.abs().compareTo(SUM_TOLERANCE) <= 0;
        return a.subtract(b).abs().compareTo(SUM_TOLERANCE) <= 0;
    }

    private static String fmtDec(BigDecimal d) {
        if (d == null) return "0";
        BigDecimal stripped = d.stripTrailingZeros();
        return stripped.scale() < 0 ? stripped.setScale(0).toPlainString() : stripped.toPlainString();
    }

    private static List<String> deduplicateStrings(List<String> input, int maxLimit) {
        List<String> out = new ArrayList<String>();
        Set<String> seen = new LinkedHashSet<String>();
        for (String s : input) {
            if (s != null && !s.trim().isEmpty()) {
                String trimmed = s.trim();
                if (seen.add(trimmed)) {
                    out.add(trimmed);
                    if (out.size() >= maxLimit) break;
                }
            }
        }
        return out;
    }

    private static Set<String> normalizeLowerSet(List<String> list) {
        if (list == null || list.isEmpty()) return null;
        Set<String> set = new LinkedHashSet<String>();
        for (String s : list) {
            if (s != null && !s.trim().isEmpty()) {
                set.add(s.trim().toLowerCase());
            }
        }
        return set.isEmpty() ? null : set;
    }

    private static String resolveSchema(String schema, String defaultSchema) {
        if (schema != null && !schema.trim().isEmpty()) return schema.trim();
        return defaultSchema;
    }

    private static String schemaTableKey(String schema, String table) {
        String s = schema != null ? schema.trim().toUpperCase() : "";
        String t = table != null ? table.trim().toUpperCase() : "";
        return s + "::" + t;
    }

    private static void applyQueryTimeout(Statement st) {
        if (st == null) return;
        try {
            st.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
        } catch (Exception ignored) {
        }
    }

    private static int clamp(int val, int min, int max) {
        return Math.max(min, Math.min(max, val));
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    private static long elapsedMs(long startNs) {
        return Math.max(0L, (System.nanoTime() - startNs) / 1_000_000L);
    }

    // =========================================================================
    // Internal Helper Structures
    // =========================================================================

    private static class JobTargetCandidate {
        final MigExecJobRun jobRun;
        final MappingJobDsl dsl;
        final MappingJobDsl.TargetTableSpec targetSpec;

        JobTargetCandidate(MigExecJobRun jobRun, MappingJobDsl dsl, MappingJobDsl.TargetTableSpec targetSpec) {
            this.jobRun = jobRun;
            this.dsl = dsl;
            this.targetSpec = targetSpec;
        }
    }

    private static class CompareColPair {
        final String sourceAlias;
        final String targetCol;
        final CanonicalType canonicalType;

        CompareColPair(String sourceAlias, String targetCol, CanonicalType canonicalType) {
            this.sourceAlias = sourceAlias;
            this.targetCol = targetCol;
            this.canonicalType = canonicalType;
        }
    }

    private static class ResolvedTableContext {
        MappingJobDsl dsl;
        MappingJobDsl.TargetTableSpec targetSpec;
        DbDialect srcDialect;
        DbDialect tgtDialect;
        String targetSchema;
        String qualifiedTgt;
        TableMeta tgtMeta;
        SourceSqlBuilder.CompiledSourceSql compiledSource;
        String tgtPkCol;
        ColumnMeta tgtPkColMeta;
        String srcPkAlias;
        ColumnMeta srcPkColMeta;
        boolean pkIsNumeric;
        String skipReason;
        final List<CompareColPair> numericCols = new ArrayList<CompareColPair>();
        final List<CompareColPair> textCols = new ArrayList<CompareColPair>();
        final List<String> skippedTransformCols = new ArrayList<String>();
        final Set<String> nonDeterministicColsLower = new HashSet<String>();
    }

    private static class BoundsResult {
        String minPk;
        String maxPk;
        long count;
    }

    private static class BucketInterval {
        final int index;
        final String minPk;
        final String maxPk;
        final boolean minInclusive;
        final boolean maxInclusive;

        BucketInterval(int index, String minPk, String maxPk, boolean minInclusive, boolean maxInclusive) {
            this.index = index;
            this.minPk = minPk;
            this.maxPk = maxPk;
            this.minInclusive = minInclusive;
            this.maxInclusive = maxInclusive;
        }
    }

    private static class BucketAgg {
        long count;
        final BigDecimal[] numSums;
        final BigDecimal[] numMins;
        final BigDecimal[] numMaxs;
        final long[] numNulls;
        final long[] txtLenSums;
        final String[] txtMins;
        final String[] txtMaxs;
        final long[] txtNulls;
        final long[] txtMaxLens;
        final long[] txtMinLens;

        BucketAgg(int numCount, int txtCount) {
            this.numSums = new BigDecimal[numCount];
            this.numMins = new BigDecimal[numCount];
            this.numMaxs = new BigDecimal[numCount];
            this.numNulls = new long[numCount];
            this.txtLenSums = new long[txtCount];
            this.txtMins = new String[txtCount];
            this.txtMaxs = new String[txtCount];
            this.txtNulls = new long[txtCount];
            this.txtMaxLens = new long[txtCount];
            this.txtMinLens = new long[txtCount];
        }

        static BucketAgg empty(int numCount, int txtCount) {
            return new BucketAgg(numCount, txtCount);
        }
    }

    private static class SplitPair {
        final String leftMin;
        final String leftMax;
        final boolean leftMinInc;
        final boolean leftMaxInc;
        final String rightMin;
        final String rightMax;
        final boolean rightMinInc;
        final boolean rightMaxInc;

        SplitPair(String leftMin, String leftMax, boolean leftMinInc, boolean leftMaxInc,
                  String rightMin, String rightMax, boolean rightMinInc, boolean rightMaxInc) {
            this.leftMin = leftMin;
            this.leftMax = leftMax;
            this.leftMinInc = leftMinInc;
            this.leftMaxInc = leftMaxInc;
            this.rightMin = rightMin;
            this.rightMax = rightMax;
            this.rightMinInc = rightMinInc;
            this.rightMaxInc = rightMaxInc;
        }
    }

    private static class BisectState {
        final int maxDiffRows;
        final Map<String, Map<String, String>> projectDicts;
        final IdMapStore idMapStore;
        final TargetLookupCache lookupCache;
        final TargetLookupCache sourceLookupCache;
        int prunedSteps;
        int leafInspections;
        int maxDepth;
        boolean truncated;
        boolean leafTruncated;

        BisectState(int maxDiffRows, Map<String, Map<String, String>> projectDicts,
                    IdMapStore idMapStore, TargetLookupCache lookupCache, TargetLookupCache sourceLookupCache) {
            this.maxDiffRows = maxDiffRows;
            this.projectDicts = projectDicts;
            this.idMapStore = idMapStore;
            this.lookupCache = lookupCache;
            this.sourceLookupCache = sourceLookupCache;
        }
    }

    private static class SourceRowsBatch {
        final RowSchema schema;
        final List<RowData> rows;
        final List<String> foundPkStrings;

        SourceRowsBatch(RowSchema schema, List<RowData> rows, List<String> foundPkStrings) {
            this.schema = schema;
            this.rows = rows;
            this.foundPkStrings = foundPkStrings;
        }
    }

    private static class CachedMetadataInspector implements MetadataInspector {
        private final MetadataInspector delegate;
        private final Map<String, TableMeta> preloaded;
        private final String defaultSchema;

        CachedMetadataInspector(MetadataInspector delegate, Map<String, TableMeta> preloaded, String defaultSchema) {
            this.delegate = delegate;
            this.preloaded = preloaded;
            this.defaultSchema = defaultSchema;
        }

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
            if (table != null && preloaded != null) {
                String resolved = resolveSchema(schema, defaultSchema);
                TableMeta hit = preloaded.get(schemaTableKey(resolved, table));
                if (hit != null) {
                    return hit;
                }
            }
            return delegate.inspectTable(conn, schema, table);
        }

        @Override
        public SequenceMeta inspectAutoIncrement(Connection conn, String schema, String table, String pkCol) throws SQLException {
            return delegate.inspectAutoIncrement(conn, schema, table, pkCol);
        }
    }

    // =========================================================================
    // Public Request & Response DTOs
    // =========================================================================

    @Data
    public static class BucketVerifyReq {
        private String jobCode;
        private String targetTable;
        private Integer bucketCount;
        private List<String> compareColumns;
    }

    @Data
    public static class BucketVerifyBatchResult {
        private Long batchId;
        private String batchNo;
        private String sourceDbType;
        private String targetDbType;
        private int bucketCount;
        private int verifiedTableCount;
        private int passedTableCount;
        private int mismatchTableCount;
        private int skippedTableCount;
        private int totalBucketCount;
        private int mismatchBucketCount;
        private long totalSourceRows;
        private long totalTargetRows;
        private boolean allPassed;
        private long elapsedMs;
        private List<TableBucketVerifyResult> tables = new ArrayList<TableBucketVerifyResult>();
    }

    @Data
    public static class TableBucketVerifyResult {
        private Long jobRunId;
        private String jobCode;
        private String jobName;
        private String targetSchema;
        private String targetTable;
        private String pkColumn;
        private String sourcePkAlias;
        private boolean pkIsNumeric;
        private String globalMinPk;
        private String globalMaxPk;
        private long sourceTotalRows;
        private long targetTotalRows;
        private String status; // PASS / MISMATCH / SKIPPED / ERROR
        private boolean passed;
        private String skipReason;
        private String errorMessage;
        private String executionMode;
        private int matchedBucketCount;
        private int mismatchBucketCount;
        private int emptyBucketCount;
        private long elapsedMs;
        private List<String> compareColumns = new ArrayList<String>();
        private List<String> skippedTransformColumns = new ArrayList<String>();
        private List<String> warnings = new ArrayList<String>();
        private List<BucketFingerprintItem> buckets = new ArrayList<BucketFingerprintItem>();
    }

    @Data
    public static class BucketFingerprintItem {
        private int bucketIndex;
        private String minPk;
        private String maxPk;
        private boolean minInclusive;
        private boolean maxInclusive;
        private String rangeLabel;
        private long sourceCount;
        private long targetCount;
        private long countDiff;
        private String sourceFingerprint;
        private String targetFingerprint;
        private String status; // MATCH / MISMATCH / EMPTY
        private String mismatchSummary;
        private String collationNote;
        private List<String> mismatchColumns = new ArrayList<String>();
    }

    @Data
    public static class BisectReq {
        private String jobCode;
        private String targetTable;
        private String minPk;
        private String maxPk;
        private Boolean pkIsNumeric;
        private Boolean minInclusive;
        private Boolean maxInclusive;
        private Integer maxDiffRows;
    }

    @Data
    public static class BisectResult {
        private Long batchId;
        private String jobCode;
        private String targetTable;
        private String pkColumn;
        private boolean pkIsNumeric;
        private String minPk;
        private String maxPk;
        private int totalSteps;
        private int prunedSteps;
        private int leafInspections;
        private int maxDepthReached;
        private int totalDiffRows;
        private int missingCount;
        private int extraCount;
        private int valueMismatchCount;
        private boolean truncated;
        private boolean leafTruncated;
        private long elapsedMs;
        private List<String> warnings = new ArrayList<String>();
        private List<BisectStep> bisectPath = new ArrayList<BisectStep>();
        private List<DiffRowItem> diffRows = new ArrayList<DiffRowItem>();
    }

    @Data
    public static class BisectStep {
        private int stepIndex;
        private int depth;
        private String minPk;
        private String maxPk;
        private String rangeLabel;
        private long sourceCount;
        private long targetCount;
        private String action; // SPLIT / PRUNED_MATCH / LEAF_INSPECT / EMPTY
        private String mismatchSummary;
        private int foundDiffs;
        private long elapsedMs;
    }

    @Data
    public static class DiffRowItem {
        private String pkValue;
        private String diffType; // MISSING_IN_TARGET / EXTRA_IN_TARGET / VALUE_MISMATCH
        private String summary;
        private Map<String, String> sourceExpected;
        private Map<String, String> targetActual;
        private List<ColumnDiffItem> diffColumns = new ArrayList<ColumnDiffItem>();
    }

    @Data
    public static class ColumnDiffItem {
        private String col;
        private String expected;
        private String actual;
        private String mappingMode;
    }

    @Data
    public static class BucketRepairReq {
        private String jobCode;
        private String targetTable;
        private List<String> pkValues;
    }

    @Data
    public static class BucketRepairResult {
        private Long batchId;
        private String jobCode;
        private String targetTable;
        private int requestedCount;
        private int sourceFoundCount;
        private int repairedCount;
        private int failedCount;
        private String writeModeUsed;
        private long elapsedMs;
        private List<String> notFoundPks = new ArrayList<String>();
        private List<String> failedDetails = new ArrayList<String>();
    }
}
