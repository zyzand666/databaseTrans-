package com.company.migrator.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.company.migrator.common.BizException;
import com.company.migrator.common.ClientIpUtil;
import com.company.migrator.common.ErrorCode;
import com.company.migrator.controller.OverviewController;
import com.company.migrator.datasource.DynamicDataSourceManager;
import com.company.migrator.dto.dsl.MappingJobDsl;
import com.company.migrator.engine.SourceSqlBuilder;
import com.company.migrator.entity.MigDatasource;
import com.company.migrator.entity.MigDirtyRecord;
import com.company.migrator.entity.MigExecBatch;
import com.company.migrator.entity.MigExecJobRun;
import com.company.migrator.entity.MigProject;
import com.company.migrator.entity.MigVerifyReport;
import com.company.migrator.mapper.MigDirtyRecordMapper;
import com.company.migrator.mapper.MigExecBatchMapper;
import com.company.migrator.mapper.MigExecJobRunMapper;
import com.company.migrator.mapper.MigVerifyReportMapper;
import com.company.migrator.spi.DbDialect;
import com.company.migrator.spi.DialectRegistry;
import com.company.migrator.spi.MetadataInspector;
import com.company.migrator.spi.model.CanonicalType;
import com.company.migrator.spi.model.ColumnMeta;
import com.company.migrator.spi.model.SequenceMeta;
import com.company.migrator.spi.model.TableMeta;
import com.company.migrator.spi.model.TableSummary;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.sql.Blob;
import java.sql.Clob;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import org.apache.ibatis.session.ExecutorType;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 自动化迁后数据核验服务：
 * - L1 (COUNT): 全量行数核对（自动扣除已修补重放成功的脏数据）
 * - L2 (SUM / MIN_MAX): 数值列聚合和、极值与 NULL 计数对账
 * - L3 (SAMPLE): 主键抽样逐行逐字段精度比对（含差异明细 JSON）
 * - 一键导出可打印 HTML 迁移验收报告
 */
@Slf4j
@Service
public class VerifyService {
    private static final BigDecimal SUM_TOLERANCE = new BigDecimal("0.0001");
    private static final int MAX_L2_NUMERIC_COLS = 5;
    private static final int MAX_L3_SAMPLE_ROWS = 20;
    private static final int MAX_VERIFY_WORKERS = 6;
    private static final int VERIFY_QUERY_TIMEOUT_SECONDS = 120;
    private static final DateTimeFormatter DT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final MigExecBatchMapper batchMapper;
    private final MigExecJobRunMapper jobRunMapper;
    private final MigVerifyReportMapper verifyMapper;
    private final MigDirtyRecordMapper dirtyMapper;
    private final ProjectService projectService;
    private final DatasourceService datasourceService;
    private final MetadataService metadataService;
    private final DynamicDataSourceManager dsManager;
    private final DialectRegistry dialectRegistry;
    private final ObjectMapper objectMapper;
    private final SqlSessionFactory sqlSessionFactory;

    @Autowired(required = false)
    @Qualifier("controlPlaneIoExecutor")
    private ExecutorService controlPlaneIoExecutor;

    @Autowired(required = false)
    private ObjectProvider<OverviewController> overviewControllerProvider;

    public VerifyService(MigExecBatchMapper batchMapper, MigExecJobRunMapper jobRunMapper,
                         MigVerifyReportMapper verifyMapper, MigDirtyRecordMapper dirtyMapper,
                         ProjectService projectService,
                         DatasourceService datasourceService, MetadataService metadataService,
                         DynamicDataSourceManager dsManager,
                         DialectRegistry dialectRegistry, ObjectMapper objectMapper,
                         SqlSessionFactory sqlSessionFactory) {
        this.batchMapper = batchMapper;
        this.jobRunMapper = jobRunMapper;
        this.verifyMapper = verifyMapper;
        this.dirtyMapper = dirtyMapper;
        this.projectService = projectService;
        this.datasourceService = datasourceService;
        this.metadataService = metadataService;
        this.dsManager = dsManager;
        this.dialectRegistry = dialectRegistry;
        this.objectMapper = objectMapper;
        this.sqlSessionFactory = sqlSessionFactory;
    }

    public List<MigVerifyReport> runBatchVerify(final Long batchId) {
        return runBatchVerify(batchId, null);
    }

    public List<MigVerifyReport> runBatchVerify(final Long batchId, final List<String> targetTables) {
        MigExecBatch batch = batchMapper.selectById(batchId);
        if (batch == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "批次不存在: " + batchId);
        }
        final MigProject project = projectService.getById(batch.getProjectId());
        final MigDatasource srcDs = datasourceService.getEntityRaw(project.getSourceDsId());
        final MigDatasource tgtDs = datasourceService.getEntityRaw(project.getTargetDsId());
        final DbDialect srcDialect = dialectRegistry.get(srcDs.getDbType());
        final DbDialect tgtDialect = dialectRegistry.get(tgtDs.getDbType());

        final Set<String> targetFilterLower;
        if (targetTables != null && !targetTables.isEmpty()) {
            targetFilterLower = new LinkedHashSet<String>();
            for (String t : targetTables) {
                if (t != null && !t.trim().isEmpty()) {
                    targetFilterLower.add(t.trim().toLowerCase());
                }
            }
        } else {
            targetFilterLower = null;
        }

        List<MigExecJobRun> jobRuns = jobRunMapper.selectList(
                new LambdaQueryWrapper<MigExecJobRun>()
                        .eq(MigExecJobRun::getBatchId, batchId)
                        .orderByAsc(MigExecJobRun::getId));
        if (targetFilterLower == null || targetFilterLower.isEmpty()) {
            verifyMapper.delete(new LambdaQueryWrapper<MigVerifyReport>().eq(MigVerifyReport::getBatchId, batchId));
        } else {
            // Selective re-verify: delete ONLY previous verify rows for the requested target tables
            List<MigVerifyReport> existing = verifyMapper.selectList(
                    new LambdaQueryWrapper<MigVerifyReport>()
                            .select(MigVerifyReport::getId, MigVerifyReport::getTargetTable)
                            .eq(MigVerifyReport::getBatchId, batchId));
            List<Long> idsToDelete = new ArrayList<Long>();
            for (MigVerifyReport er : existing) {
                if (er != null && er.getId() != null && er.getTargetTable() != null
                        && targetFilterLower.contains(er.getTargetTable().trim().toLowerCase())) {
                    idsToDelete.add(er.getId());
                }
            }
            if (!idsToDelete.isEmpty()) {
                for (int i = 0; i < idsToDelete.size(); i += 500) {
                    verifyMapper.deleteBatchIds(idsToDelete.subList(i, Math.min(idsToDelete.size(), i + 500)));
                }
            }
        }
        invalidateOverviewCache();
        if (jobRuns == null || jobRuns.isEmpty()) {
            return targetFilterLower != null && !targetFilterLower.isEmpty()
                    ? listReports(batchId) : new ArrayList<MigVerifyReport>();
        }

        // 1. Parse DSL snapshots upfront & collect all source/target tables to pre-warm in 2 parallel batch calls
        List<JobRunVerifyInput> inputs = new ArrayList<JobRunVerifyInput>(jobRuns.size());
        final Map<String, Set<String>> srcTablesBySchema = new LinkedHashMap<String, Set<String>>();
        final Map<String, Set<String>> tgtTablesBySchema = new LinkedHashMap<String, Set<String>>();
        boolean hasAnyDirty = false;
        try {
            for (MigExecJobRun jr : jobRuns) {
                MappingJobDsl dsl = objectMapper.readValue(jr.getDslSnapshotJson(), MappingJobDsl.class);
                if (targetFilterLower != null && !targetFilterLower.isEmpty() && !dslMatchesTargetFilter(dsl, targetFilterLower)) {
                    continue;
                }
                inputs.add(new JobRunVerifyInput(jr, dsl));
                if (jr.getDirtyRows() != null && jr.getDirtyRows() > 0L) {
                    hasAnyDirty = true;
                }
                collectSourceTables(dsl, project.getSourceSchema(), srcTablesBySchema);
                collectTargetTables(dsl, project.getTargetSchema(), tgtTablesBySchema);
            }
        } catch (BizException be) {
            throw be;
        } catch (Exception e) {
            throw new BizException(ErrorCode.ENGINE_ERR, "解析核验任务快照失败: " + e.getMessage(), e);
        }
        if (inputs.isEmpty()) {
            return listReports(batchId);
        }

        // 2. Pre-warm source & target TableMeta in parallel (2 batch catalog queries instead of 2*N round-trips)
        final Map<String, TableMeta> srcMetaCache = new ConcurrentHashMap<String, TableMeta>();
        final Map<String, TableMeta> tgtMetaCache = new ConcurrentHashMap<String, TableMeta>();
        final AtomicBoolean sourceAvailableFlag = new AtomicBoolean(true);

        Runnable srcPrewarmTask = new Runnable() {
            @Override
            public void run() {
                try {
                    if (srcTablesBySchema.isEmpty()) {
                        try (Connection probe = dsManager.getConnection(srcDs)) {
                            // connectivity check for CUSTOM_SQL-only batches
                        }
                    } else {
                        for (Map.Entry<String, Set<String>> e : srcTablesBySchema.entrySet()) {
                            String schema = e.getKey().isEmpty() ? null : e.getKey();
                            Map<String, TableMeta> batchMeta = metadataService.inspectTablesBatch(
                                    srcDs.getId(), schema, e.getValue(), false);
                            for (Map.Entry<String, TableMeta> me : batchMeta.entrySet()) {
                                if (me.getKey() != null && me.getValue() != null) {
                                    srcMetaCache.put(schemaTableKey(schema, me.getKey()), me.getValue());
                                }
                            }
                        }
                    }
                } catch (Exception srcEx) {
                    sourceAvailableFlag.set(false);
                    log.warn("核验时源库连接不可用，将仅执行 L1 目标行数核验: {}", srcEx.getMessage());
                }
            }
        };
        Runnable tgtPrewarmTask = new Runnable() {
            @Override
            public void run() {
                for (Map.Entry<String, Set<String>> e : tgtTablesBySchema.entrySet()) {
                    String schema = e.getKey().isEmpty() ? null : e.getKey();
                    try {
                        Map<String, TableMeta> batchMeta = metadataService.inspectTablesBatch(
                                tgtDs.getId(), schema, e.getValue(), false);
                        for (Map.Entry<String, TableMeta> me : batchMeta.entrySet()) {
                            if (me.getKey() != null && me.getValue() != null) {
                                tgtMetaCache.put(schemaTableKey(schema, me.getKey()), me.getValue());
                            }
                        }
                    } catch (Exception tgtEx) {
                        log.debug("Batch pre-warm target metadata skipped for schema {}: {}", schema, tgtEx.getMessage());
                    }
                }
            }
        };

        if (controlPlaneIoExecutor != null) {
            try {
                CompletableFuture<Void> srcPrewarm = CompletableFuture.runAsync(srcPrewarmTask, controlPlaneIoExecutor);
                CompletableFuture<Void> tgtPrewarm = CompletableFuture.runAsync(tgtPrewarmTask, controlPlaneIoExecutor);
                CompletableFuture.allOf(srcPrewarm, tgtPrewarm).get();
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                log.debug("Metadata pre-warm interrupted: {}", ie.getMessage());
            } catch (Exception e) {
                log.debug("Metadata pre-warm failed: {}", e.getMessage());
            }
        } else {
            srcPrewarmTask.run();
            tgtPrewarmTask.run();
        }

        final boolean sourceAvailable = sourceAvailableFlag.get();
        final MetadataInspector cachedSrcInspector = new CachedMetadataInspector(
                srcDialect.metadataInspector(), srcMetaCache, project.getSourceSchema());

        // 3. Pre-aggregate FIXED_RETRY_OK dirty counts per (job_run_id, target_table) in ONE GROUP BY query
        final Map<String, Long> fixedOkCountsByRunAndTable = hasAnyDirty
                ? loadFixedRetryOkCountsByJobRunAndTable(batchId)
                : Collections.<String, Long>emptyMap();

        // 4. Verify independent jobRuns in parallel via shared controlPlaneIoExecutor (bounded concurrency, no nested pool blocking)
        List<MigVerifyReport> reports = Collections.synchronizedList(new ArrayList<MigVerifyReport>());
        try {
            if (inputs.size() == 1 || controlPlaneIoExecutor == null) {
                boolean allowNested = (controlPlaneIoExecutor != null);
                for (JobRunVerifyInput input : inputs) {
                    List<MigVerifyReport> singleOut = verifySingleJobRun(
                            batchId, project, srcDs, tgtDs, srcDialect, tgtDialect,
                            sourceAvailable, cachedSrcInspector, tgtMetaCache, fixedOkCountsByRunAndTable,
                            input, targetFilterLower, allowNested);
                    if (singleOut != null && !singleOut.isEmpty()) {
                        reports.addAll(singleOut);
                    }
                }
            } else {
                final Semaphore permits = new Semaphore(Math.min(MAX_VERIFY_WORKERS, inputs.size()));
                List<CompletableFuture<List<MigVerifyReport>>> futures =
                        new ArrayList<CompletableFuture<List<MigVerifyReport>>>(inputs.size());
                for (final JobRunVerifyInput input : inputs) {
                    futures.add(CompletableFuture.supplyAsync(new Supplier<List<MigVerifyReport>>() {
                        @Override
                        public List<MigVerifyReport> get() {
                            boolean acquired = false;
                            try {
                                permits.acquire();
                                acquired = true;
                                return verifySingleJobRun(
                                        batchId, project, srcDs, tgtDs, srcDialect, tgtDialect,
                                        sourceAvailable, cachedSrcInspector, tgtMetaCache, fixedOkCountsByRunAndTable,
                                        input, targetFilterLower, false);
                            } catch (BizException be) {
                                throw be;
                            } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                                throw new BizException(ErrorCode.ENGINE_ERR, "执行对账被中断", ie);
                            } catch (Exception ex) {
                                throw new CompletionException(ex);
                            } finally {
                                if (acquired) {
                                    permits.release();
                                }
                            }
                        }
                    }, controlPlaneIoExecutor));
                }
                try {
                    for (CompletableFuture<List<MigVerifyReport>> f : futures) {
                        List<MigVerifyReport> sub = f.get();
                        if (sub != null && !sub.isEmpty()) {
                            reports.addAll(sub);
                        }
                    }
                } catch (ExecutionException ee) {
                    Throwable cause = unwrapCompletionCause(ee.getCause());
                    if (cause instanceof BizException) {
                        throw (BizException) cause;
                    }
                    throw new BizException(ErrorCode.ENGINE_ERR,
                            "执行对账失败: " + (cause != null ? cause.getMessage() : ee.getMessage()), cause);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new BizException(ErrorCode.ENGINE_ERR, "执行对账被中断", ie);
                }
            }
        } catch (BizException be) {
            throw be;
        } catch (Exception e) {
            throw new BizException(ErrorCode.ENGINE_ERR, "执行对账失败: " + e.getMessage(), e);
        }

        // 5. Batch-insert all collected verification reports in ONE ExecutorType.BATCH transaction
        List<MigVerifyReport> finalReports = new ArrayList<MigVerifyReport>(reports);
        batchInsertVerifyReports(finalReports);
        invalidateOverviewCache();
        if (targetFilterLower != null && !targetFilterLower.isEmpty()) {
            return listReports(batchId);
        }
        return finalReports;
    }

    private void invalidateOverviewCache() {
        if (overviewControllerProvider == null) {
            return;
        }
        final OverviewController oc = overviewControllerProvider.getIfAvailable();
        if (oc == null) {
            return;
        }
        oc.invalidateRuntimeCache();
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    oc.invalidateRuntimeCache();
                }
            });
        }
    }

    private static boolean dslMatchesTargetFilter(MappingJobDsl dsl, Set<String> targetFilterLower) {
        if (dsl == null || dsl.getTargets() == null) return false;
        for (MappingJobDsl.TargetTableSpec ts : dsl.getTargets()) {
            if (ts != null && ts.getTable() != null && targetFilterLower.contains(ts.getTable().trim().toLowerCase())) {
                return true;
            }
        }
        return false;
    }

    private static Throwable unwrapCompletionCause(Throwable t) {
        Throwable cur = t;
        while (cur instanceof CompletionException && cur.getCause() != null) {
            cur = cur.getCause();
        }
        return cur;
    }

    private List<MigVerifyReport> verifySingleJobRun(
            Long batchId, MigProject project, MigDatasource srcDs, MigDatasource tgtDs,
            DbDialect srcDialect, DbDialect tgtDialect, boolean sourceAvailable,
            MetadataInspector cachedSrcInspector, Map<String, TableMeta> tgtMetaCache,
            Map<String, Long> fixedOkCountsByRunAndTable, JobRunVerifyInput input,
            Set<String> targetFilterLower, boolean allowNestedParallel) throws Exception {
        MigExecJobRun jr = input.jobRun;
        MappingJobDsl dsl = input.dsl;
        List<MigVerifyReport> localReports = new ArrayList<MigVerifyReport>();

        Connection srcConn = null;
        if (sourceAvailable) {
            try {
                srcConn = dsManager.getConnection(srcDs);
            } catch (Exception srcEx) {
                log.warn("核验任务 {} 获取源库连接失败，降级为 L1 目标行数核验: {}", jr.getJobCode(), srcEx.getMessage());
            }
        }

        try (Connection tgtConn = dsManager.getConnection(tgtDs)) {
            SourceSqlBuilder.CompiledSourceSql compiledSource = null;
            if (srcConn != null) {
                try {
                    compiledSource = SourceSqlBuilder.build(dsl.getSource(), project.getSourceSchema(),
                            srcConn, cachedSrcInspector, srcDialect.sqlQuoter());
                } catch (Exception ex) {
                    log.warn("编译核验源 SQL 失败 job={}: {}", jr.getJobCode(), ex.getMessage());
                }
            }

            if (dsl.getTargets() == null) {
                return localReports;
            }
            for (MappingJobDsl.TargetTableSpec ts : dsl.getTargets()) {
                if (targetFilterLower != null && !targetFilterLower.isEmpty()
                        && (ts.getTable() == null || !targetFilterLower.contains(ts.getTable().trim().toLowerCase()))) {
                    continue;
                }
                String tSchema = (ts.getSchema() != null && !ts.getSchema().trim().isEmpty())
                        ? ts.getSchema().trim() : project.getTargetSchema();
                String qualifiedTgt = tgtDialect.sqlQuoter().qualifyTable(tSchema, ts.getTable());

                // === L1: COUNT reconciliation ===
                long targetCount = 0L;
                try (Statement st = tgtConn.createStatement()) {
                    applyQueryTimeout(st);
                    try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + qualifiedTgt)) {
                        if (rs.next()) {
                            targetCount = rs.getLong(1);
                        }
                    }
                }
                long readRows = jr.getReadRows() != null ? jr.getReadRows() : 0L;
                long writeRows = jr.getWriteRows() != null ? jr.getWriteRows() : 0L;
                long dirtyRows = jr.getDirtyRows() != null ? jr.getDirtyRows() : 0L;
                long fixedOkCount = 0L;
                if (dirtyRows > 0L && ts.getTable() != null) {
                    String dirtyKey = jr.getId() + "::" + ts.getTable().trim().toLowerCase();
                    Long cnt = fixedOkCountsByRunAndTable.get(dirtyKey);
                    fixedOkCount = cnt != null ? cnt : 0L;
                }
                long remainingDirty = Math.max(0L, dirtyRows - fixedOkCount);
                boolean hasRouteCond = ts.getRouteCondition() != null
                        && !ts.getRouteCondition().trim().isEmpty()
                        && !"true".equalsIgnoreCase(ts.getRouteCondition().trim());
                boolean hasExplode = ts.getRowExplode() != null && ts.getRowExplode().isEnabled();
                boolean multiTarget = dsl.getTargets().size() > 1;
                boolean simpleDirect = !multiTarget && !hasRouteCond && !hasExplode;

                MigVerifyReport l1 = new MigVerifyReport();
                l1.setId(IdWorker.getId());
                l1.setBatchId(batchId);
                l1.setJobRunId(jr.getId());
                l1.setTargetTable(ts.getTable());
                l1.setVerifyType("COUNT");
                l1.setColumnName("*");
                l1.setTargetVal(String.valueOf(targetCount));
                l1.setVerifiedAt(LocalDateTime.now());

                if (simpleDirect) {
                    long expectedMin = Math.max(0L, readRows - remainingDirty);
                    long diff = targetCount - expectedMin;
                    String srcDesc = fixedOkCount > 0L
                            ? (readRows + " (dirty:" + dirtyRows + ", fixed:" + fixedOkCount + ")")
                            : (readRows + " (dirty:" + dirtyRows + ")");
                    l1.setSourceVal(srcDesc);
                    l1.setDiffVal(String.valueOf(diff));
                    l1.setPassed(diff == 0 ? 1 : 0);
                } else if (!multiTarget) {
                    // Single-target routed or exploded job: compare target count against actual job writeRows + fixedOkCount
                    long expectedWritten = Math.max(0L, writeRows + fixedOkCount);
                    long diff = targetCount - expectedWritten;
                    String modeTag = hasExplode ? (hasRouteCond ? "分流+拆行" : "拆行") : "条件分流";
                    String srcDesc = "源读:" + readRows + " / 实写:" + writeRows
                            + (fixedOkCount > 0L ? (" + 补录:" + fixedOkCount) : "")
                            + (dirtyRows > 0L ? (" (dirty:" + dirtyRows + ")") : "")
                            + " [" + modeTag + "]";
                    l1.setSourceVal(srcDesc);
                    l1.setDiffVal(String.valueOf(diff));
                    l1.setPassed(diff == 0 ? 1 : 0);
                } else {
                    // 1:N multi-target job: report real counts honestly without faking diff=0
                    String srcDesc = "源读:" + readRows + " / 任务总写入:" + writeRows
                            + (dirtyRows > 0L ? (" (dirty:" + dirtyRows + ")") : "")
                            + " [1:N 多目标表]";
                    l1.setSourceVal(srcDesc);
                    long maxExpected = writeRows + fixedOkCount;
                    if (writeRows == 0L && targetCount == 0L) {
                        l1.setDiffVal("0 (1:N 参考)");
                        l1.setPassed(1);
                    } else if (targetCount == 0L && writeRows > 0L) {
                        l1.setDiffVal("目标表 0 行 (任务总写入:" + writeRows + "，请确认路由条件)");
                        l1.setPassed(0);
                    } else if (targetCount > maxExpected) {
                        l1.setDiffVal("+" + (targetCount - maxExpected) + " (超出任务总写入，可能含存量数据)");
                        l1.setPassed(0);
                    } else {
                        l1.setDiffVal("INFO (1:N 分表实测 " + targetCount + " / 任务总写入 " + maxExpected + ")");
                        l1.setPassed(1);
                    }
                }
                localReports.add(l1);

                // Only execute L2 & L3 when source is reachable, 1:1 non-exploded direct, and target has rows
                if (srcConn == null || compiledSource == null || !simpleDirect || targetCount == 0L) {
                    continue;
                }
                boolean incrementalJob = dsl.getSource() != null && dsl.getSource().getIncremental() != null
                        && dsl.getSource().getIncremental().isEnabled();
                if (incrementalJob) {
                    continue;
                }

                TableMeta tgtMeta = tgtMetaCache.get(schemaTableKey(tSchema, ts.getTable()));
                if (tgtMeta == null) {
                    try {
                        tgtMeta = tgtDialect.metadataInspector().inspectTable(tgtConn, tSchema, ts.getTable());
                    } catch (Exception ex) {
                        log.debug("Inspect target for L2/L3 skipped: {}", ex.getMessage());
                    }
                }
                if (tgtMeta == null) {
                    continue;
                }

                // === L2: Numeric SUM / MIN / MAX / NULL_CNT ===
                runL2AggregateChecks(batchId, jr.getId(), ts, tgtMeta, qualifiedTgt,
                        compiledSource, srcConn, tgtConn, srcDialect, tgtDialect, localReports, allowNestedParallel);

                // === L3: Primary Key Sample Field-by-Field Diff ===
                runL3SampleCheck(batchId, jr.getId(), ts, tgtMeta, qualifiedTgt,
                        compiledSource, srcConn, tgtConn, srcDialect, tgtDialect, localReports);
            }
        } finally {
            if (srcConn != null) {
                try {
                    srcConn.close();
                } catch (Exception ignored) {
                }
            }
        }
        return localReports;
    }

    private void batchInsertVerifyReports(List<MigVerifyReport> reports) {
        if (reports == null || reports.isEmpty()) {
            return;
        }
        for (MigVerifyReport r : reports) {
            if (r.getId() == null) {
                r.setId(IdWorker.getId());
            }
        }
        try (SqlSession batchSession = sqlSessionFactory.openSession(ExecutorType.BATCH, false)) {
            try {
                MigVerifyReportMapper batchVerifyMapper = batchSession.getMapper(MigVerifyReportMapper.class);
                for (int i = 0; i < reports.size(); i++) {
                    batchVerifyMapper.insert(reports.get(i));
                    if ((i + 1) % 100 == 0) {
                        batchSession.flushStatements();
                    }
                }
                batchSession.flushStatements();
                batchSession.commit();
            } catch (Exception batchEx) {
                batchSession.rollback();
                log.warn("Batch insert migzyz_verify_report failed, falling back to row-by-row: {}", batchEx.getMessage());
                for (MigVerifyReport r : reports) {
                    verifyMapper.insert(r);
                }
            }
        }
    }

    private void collectSourceTables(MappingJobDsl dsl, String defaultSchema, Map<String, Set<String>> out) {
        if (dsl == null || dsl.getSource() == null) return;
        MappingJobDsl.SourceSpec src = dsl.getSource();
        String mode = src.getMode() != null ? src.getMode().toUpperCase() : "SINGLE";
        if ("CUSTOM_SQL".equals(mode)) {
            return;
        }
        if ("UNION".equals(mode)) {
            if (src.getUnionSources() != null) {
                for (MappingJobDsl.UnionSourceSpec u : src.getUnionSources()) {
                    if (u != null && u.getTable() != null && !u.getTable().trim().isEmpty()) {
                        String sc = (u.getSchema() != null && !u.getSchema().trim().isEmpty()) ? u.getSchema().trim() : defaultSchema;
                        out.computeIfAbsent(sc != null ? sc : "", k -> new LinkedHashSet<String>()).add(u.getTable().trim());
                    }
                }
            }
            return;
        }
        if (src.getBaseTable() != null && src.getBaseTable().getTable() != null && !src.getBaseTable().getTable().trim().isEmpty()) {
            String sc = (src.getBaseTable().getSchema() != null && !src.getBaseTable().getSchema().trim().isEmpty())
                    ? src.getBaseTable().getSchema().trim() : defaultSchema;
            out.computeIfAbsent(sc != null ? sc : "", k -> new LinkedHashSet<String>()).add(src.getBaseTable().getTable().trim());
        }
        if ("JOIN".equals(mode) && src.getJoins() != null) {
            for (MappingJobDsl.JoinSpec j : src.getJoins()) {
                if (j != null && j.getTable() != null && !j.getTable().trim().isEmpty()) {
                    String sc = (j.getSchema() != null && !j.getSchema().trim().isEmpty()) ? j.getSchema().trim() : defaultSchema;
                    out.computeIfAbsent(sc != null ? sc : "", k -> new LinkedHashSet<String>()).add(j.getTable().trim());
                }
            }
        }
    }

    private void collectTargetTables(MappingJobDsl dsl, String defaultSchema, Map<String, Set<String>> out) {
        if (dsl == null || dsl.getTargets() == null) return;
        for (MappingJobDsl.TargetTableSpec ts : dsl.getTargets()) {
            if (ts != null && ts.getTable() != null && !ts.getTable().trim().isEmpty()) {
                String sc = (ts.getSchema() != null && !ts.getSchema().trim().isEmpty()) ? ts.getSchema().trim() : defaultSchema;
                out.computeIfAbsent(sc != null ? sc : "", k -> new LinkedHashSet<String>()).add(ts.getTable().trim());
            }
        }
    }

    private Map<String, Long> loadFixedRetryOkCountsByJobRunAndTable(Long batchId) {
        Map<String, Long> counts = new HashMap<String, Long>();
        List<Map<String, Object>> rows = dirtyMapper.selectMaps(
                new QueryWrapper<MigDirtyRecord>()
                        .select("job_run_id, target_table, COUNT(*) AS cnt")
                        .eq("batch_id", batchId)
                        .eq("fix_status", "FIXED_RETRY_OK")
                        .groupBy("job_run_id", "target_table"));
        if (rows != null) {
            for (Map<String, Object> row : rows) {
                Object jrObj = getMapValIgnoreCase(row, "job_run_id");
                Object tblObj = getMapValIgnoreCase(row, "target_table");
                Object cntObj = getMapValIgnoreCase(row, "cnt");
                if (jrObj != null && tblObj != null && cntObj != null) {
                    String key = String.valueOf(jrObj) + "::" + String.valueOf(tblObj).trim().toLowerCase();
                    counts.put(key, toLongVal(cntObj));
                }
            }
        }
        return counts;
    }

    private Map<String, Long> loadDirtyCountsByFixStatus(Long batchId) {
        Map<String, Long> counts = new HashMap<String, Long>();
        List<Map<String, Object>> rows = dirtyMapper.selectMaps(
                new QueryWrapper<MigDirtyRecord>()
                        .select("fix_status, COUNT(*) AS cnt")
                        .eq("batch_id", batchId)
                        .groupBy("fix_status"));
        if (rows != null) {
            for (Map<String, Object> row : rows) {
                Object statusObj = getMapValIgnoreCase(row, "fix_status");
                Object cntObj = getMapValIgnoreCase(row, "cnt");
                String statusKey = statusObj != null ? String.valueOf(statusObj).trim().toUpperCase() : "";
                counts.put(statusKey, counts.getOrDefault(statusKey, 0L) + toLongVal(cntObj));
            }
        }
        return counts;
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

    private static long toLongVal(Object obj) {
        if (obj == null) return 0L;
        if (obj instanceof Number) return ((Number) obj).longValue();
        try {
            return Long.parseLong(String.valueOf(obj).trim());
        } catch (Exception ignored) {
            return 0L;
        }
    }

    private static String schemaTableKey(String schema, String table) {
        String s = schema != null ? schema.trim().toUpperCase() : "";
        String t = table != null ? table.trim().toUpperCase() : "";
        return s + "::" + t;
    }

    private static void applyQueryTimeout(Statement st) {
        if (st == null) return;
        try {
            st.setQueryTimeout(VERIFY_QUERY_TIMEOUT_SECONDS);
        } catch (Exception ignored) {
        }
    }

    private static class JobRunVerifyInput {
        final MigExecJobRun jobRun;
        final MappingJobDsl dsl;
        JobRunVerifyInput(MigExecJobRun jobRun, MappingJobDsl dsl) {
            this.jobRun = jobRun;
            this.dsl = dsl;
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
                String resolved = (schema != null && !schema.trim().isEmpty()) ? schema.trim() : defaultSchema;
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

    private void runL2AggregateChecks(
            Long batchId, Long jobRunId, MappingJobDsl.TargetTableSpec ts, TableMeta tgtMeta,
            String qualifiedTgt, SourceSqlBuilder.CompiledSourceSql compiledSource,
            Connection srcConn, Connection tgtConn, DbDialect srcDialect, DbDialect tgtDialect,
            List<MigVerifyReport> reports, boolean allowNestedParallel) {
        Map<String, ColumnMeta> tgtByLower = new HashMap<String, ColumnMeta>();
        for (ColumnMeta c : tgtMeta.getColumns()) {
            tgtByLower.put(c.getName().toLowerCase(), c);
        }
        Map<String, String> srcAliasByLower = buildSrcAliasLookup(compiledSource);

        List<ColumnMeta> targetNumCols = new ArrayList<ColumnMeta>();
        List<String> sourceAliases = new ArrayList<String>();
        for (MappingJobDsl.FieldMappingSpec fm : MappingJobDsl.effectiveFieldMappings(ts)) {
            if (targetNumCols.size() >= MAX_L2_NUMERIC_COLS) break;
            if (!"DIRECT".equalsIgnoreCase(fm.getMode())) continue;
            if (fm.getTransforms() != null && !fm.getTransforms().isEmpty()) continue;
            ColumnMeta tgtCol = tgtByLower.get(fm.getTargetCol().trim().toLowerCase());
            if (tgtCol == null || tgtCol.isPrimaryKey()) continue;
            CanonicalType ct = tgtCol.getCanonicalType();
            if (ct != CanonicalType.INT && ct != CanonicalType.BIGINT && ct != CanonicalType.DECIMAL) continue;

            String srcAlias = resolveSourceAlias(fm.getSourceCol(), srcAliasByLower);
            if (srcAlias == null) continue;
            targetNumCols.add(tgtCol);
            sourceAliases.add(srcAlias);
        }
        if (targetNumCols.isEmpty()) {
            return;
        }

        // Single-pass multi-column aggregate on source and target (avoids 5x full table scans)
        StringBuilder srcSelect = new StringBuilder();
        StringBuilder tgtSelect = new StringBuilder();
        for (int i = 0; i < targetNumCols.size(); i++) {
            if (i > 0) {
                srcSelect.append(", ");
                tgtSelect.append(", ");
            }
            String qSrc = srcDialect.sqlQuoter().quoteIdentifier(sourceAliases.get(i));
            String qTgt = tgtDialect.sqlQuoter().quoteIdentifier(targetNumCols.get(i).getName());
            srcSelect.append("SUM(").append(qSrc).append("), MIN(").append(qSrc).append("), MAX(").append(qSrc)
                    .append("), SUM(CASE WHEN ").append(qSrc).append(" IS NULL THEN 1 ELSE 0 END)");
            tgtSelect.append("SUM(").append(qTgt).append("), MIN(").append(qTgt).append("), MAX(").append(qTgt)
                    .append("), SUM(CASE WHEN ").append(qTgt).append(" IS NULL THEN 1 ELSE 0 END)");
        }
        String srcSql = "SELECT " + srcSelect + " FROM (" + compiledSource.getSql() + ") v_src";
        String tgtSql = "SELECT " + tgtSelect + " FROM " + qualifiedTgt;

        try {
            final int totalMetrics = targetNumCols.size() * 4;
            final BigDecimal[] srcAggAll;
            final BigDecimal[] tgtAggAll;
            if (allowNestedParallel && controlPlaneIoExecutor != null) {
                CompletableFuture<BigDecimal[]> tgtFuture = CompletableFuture.supplyAsync(new Supplier<BigDecimal[]>() {
                    @Override
                    public BigDecimal[] get() {
                        try {
                            return queryMultiNumericAgg(tgtConn, tgtSql, totalMetrics);
                        } catch (Exception ex) {
                            throw new CompletionException(ex);
                        }
                    }
                }, controlPlaneIoExecutor);
                srcAggAll = queryMultiNumericAgg(srcConn, srcSql, totalMetrics);
                tgtAggAll = tgtFuture.get();
            } else {
                srcAggAll = queryMultiNumericAgg(srcConn, srcSql, totalMetrics);
                tgtAggAll = queryMultiNumericAgg(tgtConn, tgtSql, totalMetrics);
            }

            for (int i = 0; i < targetNumCols.size(); i++) {
                ColumnMeta tgtCol = targetNumCols.get(i);
                int off = i * 4;
                BigDecimal sSum = srcAggAll[off] != null ? srcAggAll[off] : BigDecimal.ZERO;
                BigDecimal tSum = tgtAggAll[off] != null ? tgtAggAll[off] : BigDecimal.ZERO;
                BigDecimal sumDiff = tSum.subtract(sSum);
                boolean sumPass = sumDiff.abs().compareTo(SUM_TOLERANCE) <= 0;

                MigVerifyReport sumRep = new MigVerifyReport();
                sumRep.setId(IdWorker.getId());
                sumRep.setBatchId(batchId);
                sumRep.setJobRunId(jobRunId);
                sumRep.setTargetTable(ts.getTable());
                sumRep.setVerifyType("SUM");
                sumRep.setColumnName(tgtCol.getName());
                sumRep.setSourceVal(fmtDec(sSum));
                sumRep.setTargetVal(fmtDec(tSum));
                sumRep.setDiffVal(fmtDec(sumDiff));
                sumRep.setPassed(sumPass ? 1 : 0);
                sumRep.setVerifiedAt(LocalDateTime.now());
                reports.add(sumRep);

                boolean minEq = eqDec(srcAggAll[off + 1], tgtAggAll[off + 1]);
                boolean maxEq = eqDec(srcAggAll[off + 2], tgtAggAll[off + 2]);
                long sNull = srcAggAll[off + 3] != null ? srcAggAll[off + 3].longValue() : 0L;
                long tNull = tgtAggAll[off + 3] != null ? tgtAggAll[off + 3].longValue() : 0L;
                boolean mmPass = minEq && maxEq && (sNull == tNull);

                MigVerifyReport mmRep = new MigVerifyReport();
                mmRep.setId(IdWorker.getId());
                mmRep.setBatchId(batchId);
                mmRep.setJobRunId(jobRunId);
                mmRep.setTargetTable(ts.getTable());
                mmRep.setVerifyType("MIN_MAX");
                mmRep.setColumnName(tgtCol.getName());
                mmRep.setSourceVal(String.format("[%s ~ %s] NULL:%d", fmtDec(srcAggAll[off + 1]), fmtDec(srcAggAll[off + 2]), sNull));
                mmRep.setTargetVal(String.format("[%s ~ %s] NULL:%d", fmtDec(tgtAggAll[off + 1]), fmtDec(tgtAggAll[off + 2]), tNull));
                mmRep.setDiffVal(mmPass ? "一致" : String.format("MIN:%s MAX:%s NULLΔ:%d",
                        minEq ? "OK" : "DIFF", maxEq ? "OK" : "DIFF", tNull - sNull));
                mmRep.setPassed(mmPass ? 1 : 0);
                mmRep.setVerifiedAt(LocalDateTime.now());
                reports.add(mmRep);
            }
        } catch (Exception ex) {
            log.warn("L2 aggregate check failed for {}: {}", ts.getTable(), ex.getMessage());
            MigVerifyReport errRep = new MigVerifyReport();
            errRep.setId(IdWorker.getId());
            errRep.setBatchId(batchId);
            errRep.setJobRunId(jobRunId);
            errRep.setTargetTable(ts.getTable());
            errRep.setVerifyType("SUM");
            errRep.setColumnName("*");
            errRep.setSourceVal("执行异常");
            errRep.setTargetVal("-");
            String msg = ex.getMessage() != null ? ex.getMessage() : ex.toString();
            errRep.setDiffVal("L2 核验失败: " + (msg.length() > 180 ? msg.substring(0, 180) : msg));
            errRep.setPassed(0);
            errRep.setVerifiedAt(LocalDateTime.now());
            reports.add(errRep);
        }
    }

    private void runL3SampleCheck(
            Long batchId, Long jobRunId, MappingJobDsl.TargetTableSpec ts, TableMeta tgtMeta,
            String qualifiedTgt, SourceSqlBuilder.CompiledSourceSql compiledSource,
            Connection srcConn, Connection tgtConn, DbDialect srcDialect, DbDialect tgtDialect,
            List<MigVerifyReport> reports) {
        if (tgtMeta.getPrimaryKeys() == null || tgtMeta.getPrimaryKeys().size() != 1) {
            return;
        }
        String pkCol = tgtMeta.getPrimaryKeys().get(0);
        Map<String, String> srcAliasByLower = buildSrcAliasLookup(compiledSource);

        // Find DIRECT pk mapping + all DIRECT field mappings (without transforms)
        String srcPkAlias = null;
        List<MappingJobDsl.FieldMappingSpec> directFields = new ArrayList<MappingJobDsl.FieldMappingSpec>();
        Map<String, String> targetToSrcAlias = new LinkedHashMap<String, String>();
        for (MappingJobDsl.FieldMappingSpec fm : MappingJobDsl.effectiveFieldMappings(ts)) {
            if (!"DIRECT".equalsIgnoreCase(fm.getMode())) continue;
            if (fm.getTransforms() != null && !fm.getTransforms().isEmpty()) continue;
            String sa = resolveSourceAlias(fm.getSourceCol(), srcAliasByLower);
            if (sa == null) continue;
            String tgtColName = fm.getTargetCol().trim();
            if (tgtColName.equalsIgnoreCase(pkCol)) {
                srcPkAlias = sa;
            }
            directFields.add(fm);
            targetToSrcAlias.put(tgtColName, sa);
        }
        if (srcPkAlias == null || directFields.isEmpty()) {
            return;
        }

        try {
            // 1. Query sample rows from Target
            StringBuilder tgtCols = new StringBuilder();
            for (int i = 0; i < directFields.size(); i++) {
                if (i > 0) tgtCols.append(", ");
                tgtCols.append(tgtDialect.sqlQuoter().quoteIdentifier(directFields.get(i).getTargetCol().trim()));
            }
            String qTgtPk = tgtDialect.sqlQuoter().quoteIdentifier(pkCol);
            String baseTgtSql = "SELECT " + tgtCols + " FROM " + qualifiedTgt + " ORDER BY " + qTgtPk;
            String sampleTgtSql = tgtDialect.sqlQuoter().wrapLimit(baseTgtSql, MAX_L3_SAMPLE_ROWS);

            Map<String, Map<String, String>> tgtRowsByPk = new LinkedHashMap<String, Map<String, String>>();
            List<Object> rawPkParams = new ArrayList<Object>();
            try (Statement st = tgtConn.createStatement()) {
                applyQueryTimeout(st);
                try (ResultSet rs = st.executeQuery(sampleTgtSql)) {
                    while (rs.next()) {
                        Map<String, String> rowMap = new LinkedHashMap<String, String>();
                        Object pkObj = null;
                        for (int i = 0; i < directFields.size(); i++) {
                            String col = directFields.get(i).getTargetCol().trim();
                            Object v = readSampleCellValue(rs, i + 1);
                            if (col.equalsIgnoreCase(pkCol)) {
                                pkObj = v;
                            }
                            rowMap.put(col, normalizeCellValue(v));
                        }
                        if (pkObj != null) {
                            tgtRowsByPk.put(normalizeCellValue(pkObj), rowMap);
                            rawPkParams.add(pkObj);
                        }
                    }
                }
            }
            if (rawPkParams.isEmpty()) {
                return;
            }

            // 2. Query matching rows from Source by PK IN (...)
            StringBuilder srcCols = new StringBuilder();
            for (int i = 0; i < directFields.size(); i++) {
                if (i > 0) srcCols.append(", ");
                String sa = targetToSrcAlias.get(directFields.get(i).getTargetCol().trim());
                srcCols.append(srcDialect.sqlQuoter().quoteIdentifier(sa));
            }
            StringBuilder inClause = new StringBuilder();
            for (int i = 0; i < rawPkParams.size(); i++) {
                if (i > 0) inClause.append(", ");
                inClause.append("?");
            }
            String srcSampleSql = "SELECT " + srcCols + " FROM (" + compiledSource.getSql() + ") v_src WHERE "
                    + srcDialect.sqlQuoter().quoteIdentifier(srcPkAlias) + " IN (" + inClause + ")";

            Map<String, Map<String, String>> srcRowsByPk = new HashMap<String, Map<String, String>>();
            try (PreparedStatement ps = srcConn.prepareStatement(srcSampleSql)) {
                applyQueryTimeout(ps);
                for (int i = 0; i < rawPkParams.size(); i++) {
                    ps.setObject(i + 1, rawPkParams.get(i));
                }
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        Map<String, String> rowMap = new LinkedHashMap<String, String>();
                        String pkKey = null;
                        for (int i = 0; i < directFields.size(); i++) {
                            String col = directFields.get(i).getTargetCol().trim();
                            Object v = readSampleCellValue(rs, i + 1);
                            String norm = normalizeCellValue(v);
                            if (col.equalsIgnoreCase(pkCol)) {
                                pkKey = norm;
                            }
                            rowMap.put(col, norm);
                        }
                        if (pkKey != null) {
                            srcRowsByPk.put(pkKey, rowMap);
                        }
                    }
                }
            }

            // 3. Field-by-field comparison
            int sampledRows = tgtRowsByPk.size();
            int matchedRows = 0;
            int missingInSource = 0;
            int fieldDiffs = 0;
            List<Map<String, Object>> diffList = new ArrayList<Map<String, Object>>();

            for (Map.Entry<String, Map<String, String>> entry : tgtRowsByPk.entrySet()) {
                String pkKey = entry.getKey();
                Map<String, String> tRow = entry.getValue();
                Map<String, String> sRow = srcRowsByPk.get(pkKey);
                if (sRow == null) {
                    missingInSource++;
                    if (diffList.size() < 50) {
                        Map<String, Object> d = new LinkedHashMap<String, Object>();
                        d.put("pk", pkKey);
                        d.put("column", pkCol);
                        d.put("sourceVal", "<源端缺失>");
                        d.put("targetVal", pkKey);
                        diffList.add(d);
                    }
                    continue;
                }
                boolean rowOk = true;
                for (MappingJobDsl.FieldMappingSpec fm : directFields) {
                    String col = fm.getTargetCol().trim();
                    String sv = sRow.get(col);
                    String tv = tRow.get(col);
                    if (!equalsCell(sv, tv)) {
                        rowOk = false;
                        fieldDiffs++;
                        if (diffList.size() < 50) {
                            Map<String, Object> d = new LinkedHashMap<String, Object>();
                            d.put("pk", pkKey);
                            d.put("column", col);
                            d.put("sourceVal", sv);
                            d.put("targetVal", tv);
                            diffList.add(d);
                        }
                    }
                }
                if (rowOk) {
                    matchedRows++;
                }
            }

            Map<String, Object> detail = new LinkedHashMap<String, Object>();
            detail.put("sampledRows", sampledRows);
            detail.put("matchedRows", matchedRows);
            detail.put("missingInSource", missingInSource);
            detail.put("fieldDiffCount", fieldDiffs);
            detail.put("checkedColumns", directFields.size());
            detail.put("diffs", diffList);

            boolean passed = (missingInSource == 0 && fieldDiffs == 0);
            MigVerifyReport rep = new MigVerifyReport();
            rep.setId(IdWorker.getId());
            rep.setBatchId(batchId);
            rep.setJobRunId(jobRunId);
            rep.setTargetTable(ts.getTable());
            rep.setVerifyType("SAMPLE");
            rep.setColumnName(sampledRows + "行×" + directFields.size() + "列");
            rep.setSourceVal("源端命中 " + (sampledRows - missingInSource) + "/" + sampledRows + " 行");
            rep.setTargetVal("完全一致 " + matchedRows + "/" + sampledRows + " 行");
            rep.setDiffVal(passed ? "0 处字段差异" : (fieldDiffs + " 处字段差异, " + missingInSource + " 行缺失"));
            rep.setPassed(passed ? 1 : 0);
            rep.setDetailJson(objectMapper.writeValueAsString(detail));
            rep.setVerifiedAt(LocalDateTime.now());
            reports.add(rep);
        } catch (Exception ex) {
            log.warn("L3 sample check failed for {}: {}", ts.getTable(), ex.getMessage());
            MigVerifyReport errRep = new MigVerifyReport();
            errRep.setId(IdWorker.getId());
            errRep.setBatchId(batchId);
            errRep.setJobRunId(jobRunId);
            errRep.setTargetTable(ts.getTable());
            errRep.setVerifyType("SAMPLE");
            errRep.setColumnName("抽样核验");
            errRep.setSourceVal("执行异常");
            errRep.setTargetVal("-");
            String msg = ex.getMessage() != null ? ex.getMessage() : ex.toString();
            errRep.setDiffVal("L3 核验失败: " + (msg.length() > 180 ? msg.substring(0, 180) : msg));
            errRep.setPassed(0);
            errRep.setVerifiedAt(LocalDateTime.now());
            reports.add(errRep);
        }
    }

    public List<MigVerifyReport> listReports(Long batchId) {
        return verifyMapper.selectList(
                new LambdaQueryWrapper<MigVerifyReport>()
                        .eq(MigVerifyReport::getBatchId, batchId)
                        .orderByAsc(MigVerifyReport::getId));
    }

    /**
     * 生成可离线打开、支持浏览器直接打印/另存 PDF 的自包含 HTML 迁移验收报告。
     */
    public String exportHtmlReport(Long batchId) {
        MigExecBatch batch = batchMapper.selectById(batchId);
        if (batch == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "批次不存在: " + batchId);
        }
        MigProject project = projectService.getById(batch.getProjectId());
        List<MigExecJobRun> jobRuns = jobRunMapper.selectList(
                new LambdaQueryWrapper<MigExecJobRun>()
                        .select(MigExecJobRun.class, info -> !"dsl_snapshot_json".equalsIgnoreCase(info.getColumn()))
                        .eq(MigExecJobRun::getBatchId, batchId)
                        .orderByAsc(MigExecJobRun::getId));
        List<MigVerifyReport> reports = verifyMapper.selectList(
                new LambdaQueryWrapper<MigVerifyReport>()
                        .eq(MigVerifyReport::getBatchId, batchId)
                        .orderByAsc(MigVerifyReport::getId));
        Map<String, Long> dirtyByStatus = loadDirtyCountsByFixStatus(batchId);
        long dirtyTotal = 0L;
        for (Long cnt : dirtyByStatus.values()) {
            if (cnt != null) dirtyTotal += cnt;
        }
        long dirtyFixed = dirtyByStatus.getOrDefault("FIXED_RETRY_OK", 0L);
        long dirtyIgnored = dirtyByStatus.getOrDefault("IGNORED", 0L);
        long dirtyUnfixed = Math.max(0L, dirtyTotal - dirtyFixed - dirtyIgnored);
        long passCount = 0;
        for (MigVerifyReport r : reports) {
            if (r.getPassed() != null && r.getPassed() == 1) passCount++;
        }
        String durationStr = "-";
        if (batch.getStartTime() != null && batch.getEndTime() != null) {
            long ms = Duration.between(batch.getStartTime(), batch.getEndTime()).toMillis();
            durationStr = ms < 1000 ? (ms + " ms") : String.format("%.2f s", ms / 1000.0);
        }

        StringBuilder html = new StringBuilder();
        html.append("<!DOCTYPE html><html lang=\"zh-CN\"><head><meta charset=\"UTF-8\"/>")
                .append("<title>数据迁移验收报告 - ").append(escHtml(batch.getBatchNo())).append("</title>")
                .append("<style>")
                .append("body{font-family:-apple-system,BlinkMacSystemFont,'Segoe UI','PingFang SC','Microsoft YaHei',sans-serif;background:#fafafa;color:#09090b;margin:0;padding:32px;}")
                .append(".sheet{max-width:1080px;margin:0 auto;background:#fff;border:1px solid #e4e4e7;border-radius:10px;padding:32px 36px;}")
                .append(".header{display:flex;justify-content:space-between;align-items:flex-start;border-bottom:1px solid #e4e4e7;padding-bottom:18px;margin-bottom:24px;}")
                .append("h1{font-size:22px;margin:0 0 6px;}h2{font-size:15px;margin:26px 0 12px;padding-left:10px;border-left:3px solid #18181b;}")
                .append(".muted{color:#71717a;font-size:12px;}.mono{font-family:ui-monospace,SFMono-Regular,Menlo,Consolas,monospace;font-variant-numeric:tabular-nums;}")
                .append(".kpi-grid{display:grid;grid-template-columns:repeat(4,1fr);gap:12px;margin-bottom:20px;}")
                .append(".kpi{border:1px solid #e4e4e7;border-radius:8px;padding:12px 14px;background:#fafafa;}")
                .append(".kpi-label{font-size:12px;color:#71717a;margin-bottom:4px;}.kpi-val{font-size:20px;font-weight:600;}")
                .append("table{width:100%;border-collapse:collapse;font-size:12.5px;margin-bottom:16px;}")
                .append("th,td{border:1px solid #e4e4e7;padding:8px 10px;text-align:left;}")
                .append("th{background:#f4f4f5;color:#52525b;font-weight:600;}")
                .append(".pill{display:inline-block;padding:2px 8px;border-radius:999px;font-size:11.5px;font-weight:500;border:1px solid;}")
                .append(".ok{background:#ecfdf5;color:#059669;border-color:#a7f3d0;}.err{background:#fef2f2;color:#dc2626;border-color:#fecaca;}")
                .append(".info{background:#eff6ff;color:#2563eb;border-color:#bfdbfe;}.warn{background:#fffbeb;color:#d97706;border-color:#fde68a;}")
                .append(".print-btn{background:#18181b;color:#fff;border:none;border-radius:6px;padding:8px 14px;font-size:12.5px;cursor:pointer;}")
                .append("@media print{body{background:#fff;padding:0;}.sheet{border:none;padding:0;}.print-btn{display:none;}}")
                .append("</style></head><body><div class=\"sheet\">")
                .append("<div class=\"header\"><div>")
                .append("<h1>数据迁移验收报告</h1>")
                .append("<div class=\"muted\">项目：").append(escHtml(project.getName()))
                .append(" (<span class=\"mono\">").append(escHtml(project.getProjectCode())).append("</span>)")
                .append(" · Schema：<span class=\"mono\">").append(escHtml(project.getSourceSchema()))
                .append(" → ").append(escHtml(project.getTargetSchema())).append("</span></div>")
                .append("<div class=\"muted\" style=\"margin-top:4px;\">批次号：<span class=\"mono\">").append(escHtml(batch.getBatchNo()))
                .append("</span> · 触发方式：").append("SELECTED".equals(batch.getTriggerType()) ? "自选任务" : "全量执行")
                .append(" · 耗时：<span class=\"mono\">").append(durationStr).append("</span></div>")
                .append("</div><div><button class=\"print-btn\" onclick=\"window.print()\">打印 / 另存为 PDF</button></div></div>");

        html.append("<div class=\"kpi-grid\">")
                .append(kpiBox("批次状态", escHtml(batch.getStatus())))
                .append(kpiBox("总读取 / 总写入", (batch.getTotalRead() != null ? batch.getTotalRead() : 0)
                        + " / " + (batch.getTotalWrite() != null ? batch.getTotalWrite() : 0)))
                .append(kpiBox("核验通过率", reports.isEmpty() ? "未核验" : (passCount + " / " + reports.size())))
                .append(kpiBox("脏数据（未修/已修/忽略）", dirtyUnfixed + " / " + dirtyFixed + " / " + dirtyIgnored))
                .append("</div>");

        html.append("<h2>一、迁移任务执行明细</h2><table><thead><tr>")
                .append("<th>任务编码</th><th>状态</th><th>分片进度</th><th>读取行数</th><th>写入行数</th><th>脏数据</th><th>平均速率 (行/秒)</th><th>序列同步</th>")
                .append("</tr></thead><tbody>");
        for (MigExecJobRun jr : jobRuns) {
            boolean ok = "SUCCESS".equals(jr.getStatus());
            html.append("<tr>")
                    .append("<td class=\"mono\">").append(escHtml(jr.getJobCode())).append("</td>")
                    .append("<td><span class=\"pill ").append(ok ? "ok" : "err").append("\">").append(escHtml(jr.getStatus())).append("</span></td>")
                    .append("<td class=\"mono\">").append(jr.getFinishedShards()).append("/").append(jr.getTotalShards()).append("</td>")
                    .append("<td class=\"mono\">").append(jr.getReadRows()).append("</td>")
                    .append("<td class=\"mono\">").append(jr.getWriteRows()).append("</td>")
                    .append("<td class=\"mono\">").append(jr.getDirtyRows()).append("</td>")
                    .append("<td class=\"mono\">").append(String.format("%.1f", jr.getAvgTps() != null ? jr.getAvgTps() : 0.0)).append("</td>")
                    .append("<td class=\"mono\">").append(escHtml(jr.getSeqSyncStatus() != null ? jr.getSeqSyncStatus() : "-")).append("</td>")
                    .append("</tr>");
        }
        html.append("</tbody></table>");

        html.append("<h2>二、深度数据核验结果（L1 行数 / L2 聚合 / L3 抽样）</h2>");
        if (reports.isEmpty()) {
            html.append("<p class=\"muted\">当前批次尚未执行自动化核验，请在工作台「脏数据与核验」页点击「执行核验」后再导出。</p>");
        } else {
            html.append("<table><thead><tr>")
                    .append("<th>目标表</th><th>核验层级</th><th>核验列/范围</th><th>源端基准值</th><th>目标端实测值</th><th>差异值</th><th>结论</th>")
                    .append("</tr></thead><tbody>");
            for (MigVerifyReport r : reports) {
                boolean passed = r.getPassed() != null && r.getPassed() == 1;
                html.append("<tr>")
                        .append("<td class=\"mono\">").append(escHtml(r.getTargetTable())).append("</td>")
                        .append("<td><span class=\"pill info mono\">").append(escHtml(r.getVerifyType())).append("</span></td>")
                        .append("<td class=\"mono\">").append(escHtml(r.getColumnName())).append("</td>")
                        .append("<td class=\"mono\">").append(escHtml(r.getSourceVal())).append("</td>")
                        .append("<td class=\"mono\">").append(escHtml(r.getTargetVal())).append("</td>")
                        .append("<td class=\"mono\">").append(escHtml(r.getDiffVal())).append("</td>")
                        .append("<td><span class=\"pill ").append(passed ? "ok" : "err").append("\">")
                        .append(passed ? "通过" : "存在差异").append("</span></td>")
                        .append("</tr>");
            }
            html.append("</tbody></table>");

            // Render Section Three: L3 Sample Diff Summary (from detail_json)
            List<MigVerifyReport> sampleReports = new ArrayList<MigVerifyReport>();
            for (MigVerifyReport r : reports) {
                if ("SAMPLE".equalsIgnoreCase(r.getVerifyType())
                        && r.getDetailJson() != null && !r.getDetailJson().trim().isEmpty()) {
                    sampleReports.add(r);
                }
            }
            if (!sampleReports.isEmpty()) {
                html.append("<h2>三、L3 抽样逐字段比对明细</h2>");
                for (MigVerifyReport sr : sampleReports) {
                    try {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> detail = objectMapper.readValue(sr.getDetailJson(), Map.class);
                        if (detail == null) continue;
                        Object sampled = detail.get("sampledRows");
                        Object matched = detail.get("matchedRows");
                        Object missing = detail.get("missingInSource");
                        Object fieldDiffs = detail.get("fieldDiffCount");
                        Object checkedCols = detail.get("checkedColumns");
                        boolean ok = sr.getPassed() != null && sr.getPassed() == 1;
                        html.append("<div style=\"margin-bottom:14px;border:1px solid #e4e4e7;border-radius:8px;padding:12px 14px;background:#fafafa;\">")
                                .append("<div style=\"display:flex;justify-content:space-between;align-items:center;margin-bottom:8px;\">")
                                .append("<span class=\"mono\" style=\"font-weight:600;\">").append(escHtml(sr.getTargetTable())).append("</span>")
                                .append("<span class=\"pill ").append(ok ? "ok" : "err").append("\">")
                                .append(ok ? "抽样完全一致" : "存在字段差异").append("</span>")
                                .append("</div>")
                                .append("<div class=\"muted mono\" style=\"margin-bottom:8px;\">")
                                .append("抽样行数: ").append(escHtml(String.valueOf(sampled != null ? sampled : 0)))
                                .append(" · 完全一致: ").append(escHtml(String.valueOf(matched != null ? matched : 0)))
                                .append(" · 核验列数: ").append(escHtml(String.valueOf(checkedCols != null ? checkedCols : 0)))
                                .append(" · 源端缺失: ").append(escHtml(String.valueOf(missing != null ? missing : 0)))
                                .append(" · 字段差异数: ").append(escHtml(String.valueOf(fieldDiffs != null ? fieldDiffs : 0)))
                                .append("</div>");
                        Object diffsObj = detail.get("diffs");
                        if (diffsObj instanceof List && !((List<?>) diffsObj).isEmpty()) {
                            List<?> diffs = (List<?>) diffsObj;
                            html.append("<table style=\"margin-bottom:0;background:#fff;\"><thead><tr>")
                                    .append("<th>主键值</th><th>差异列</th><th>源端值</th><th>目标端值</th>")
                                    .append("</tr></thead><tbody>");
                            int shown = 0;
                            for (Object dObj : diffs) {
                                if (!(dObj instanceof Map) || shown >= 50) continue;
                                Map<?, ?> dm = (Map<?, ?>) dObj;
                                html.append("<tr>")
                                        .append("<td class=\"mono\">").append(escHtml(dm.get("pk") != null ? String.valueOf(dm.get("pk")) : "")).append("</td>")
                                        .append("<td class=\"mono\">").append(escHtml(dm.get("column") != null ? String.valueOf(dm.get("column")) : "")).append("</td>")
                                        .append("<td class=\"mono\">").append(escHtml(dm.get("sourceVal") != null ? String.valueOf(dm.get("sourceVal")) : "NULL")).append("</td>")
                                        .append("<td class=\"mono\">").append(escHtml(dm.get("targetVal") != null ? String.valueOf(dm.get("targetVal")) : "NULL")).append("</td>")
                                        .append("</tr>");
                                shown++;
                            }
                            html.append("</tbody></table>");
                        }
                        html.append("</div>");
                    } catch (Exception ignored) {
                    }
                }
            }
        }

        html.append("<div class=\"muted\" style=\"margin-top:28px;border-top:1px solid #e4e4e7;padding-top:12px;\">")
                .append("生成时间：<span class=\"mono\">").append(LocalDateTime.now().format(DT_FMT))
                .append("</span> · 导出终端 IP：<span class=\"mono\">").append(escHtml(ClientIpUtil.getCurrentClientIp()))
                .append("</span> · DB Migrator 异构数据可视化迁移平台</div>")
                .append("</div></body></html>");
        return html.toString();
    }

    /**
     * 导出核验结果为 UTF-8 BOM CSV（兼容 Excel 直接打开中文不乱码）。
     */
    public String exportCsvReport(Long batchId) {
        MigExecBatch batch = batchMapper.selectById(batchId);
        if (batch == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "批次不存在: " + batchId);
        }
        List<MigVerifyReport> reports = listReports(batchId);
        StringBuilder sb = new StringBuilder();
        sb.append('\uFEFF');
        sb.append("目标表,核验层级,核验列/范围,源端基准值,目标端实测值,差异值,结论,核验时间\n");
        for (MigVerifyReport r : reports) {
            boolean passed = r.getPassed() != null && r.getPassed() == 1;
            sb.append(csvCell(r.getTargetTable())).append(',')
                    .append(csvCell(r.getVerifyType())).append(',')
                    .append(csvCell(r.getColumnName())).append(',')
                    .append(csvCell(r.getSourceVal())).append(',')
                    .append(csvCell(r.getTargetVal())).append(',')
                    .append(csvCell(r.getDiffVal())).append(',')
                    .append(csvCell(passed ? "通过" : "存在差异")).append(',')
                    .append(csvCell(r.getVerifiedAt() != null ? r.getVerifiedAt().format(DT_FMT) : ""))
                    .append('\n');
        }
        return sb.toString();
    }

    private static String csvCell(String val) {
        if (val == null) return "";
        String v = val.replace("\r", " ").replace("\n", " ");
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

    private String kpiBox(String label, String val) {
        return "<div class=\"kpi\"><div class=\"kpi-label\">" + escHtml(label)
                + "</div><div class=\"kpi-val mono\">" + escHtml(val) + "</div></div>";
    }

    private Map<String, String> buildSrcAliasLookup(SourceSqlBuilder.CompiledSourceSql compiled) {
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
                    String shortName = a.substring(dot + 1).toLowerCase();
                    map.putIfAbsent(shortName, phys);
                }
            }
        }
        return map;
    }

    private String resolveSourceAlias(String sourceCol, Map<String, String> lookup) {
        if (sourceCol == null || sourceCol.trim().isEmpty()) return null;
        String exact = lookup.get(sourceCol.trim().toLowerCase());
        if (exact != null) return exact;
        int dot = sourceCol.lastIndexOf('.');
        if (dot > 0 && dot < sourceCol.length() - 1) {
            return lookup.get(sourceCol.substring(dot + 1).trim().toLowerCase());
        }
        return null;
    }

    private BigDecimal[] queryMultiNumericAgg(Connection conn, String sql, int expectedCols) throws Exception {
        BigDecimal[] out = new BigDecimal[expectedCols];
        try (Statement st = conn.createStatement()) {
            applyQueryTimeout(st);
            try (ResultSet rs = st.executeQuery(sql)) {
                if (rs.next()) {
                    for (int i = 0; i < expectedCols; i++) {
                        out[i] = rs.getBigDecimal(i + 1);
                    }
                }
            }
        }
        return out;
    }

    private String fmtDec(BigDecimal d) {
        if (d == null) return "NULL";
        BigDecimal stripped = d.stripTrailingZeros();
        return stripped.scale() < 0 ? stripped.setScale(0).toPlainString() : stripped.toPlainString();
    }

    private boolean eqDec(BigDecimal a, BigDecimal b) {
        if (a == null && b == null) return true;
        if (a == null || b == null) return false;
        return a.subtract(b).abs().compareTo(SUM_TOLERANCE) <= 0;
    }

    private Object readSampleCellValue(ResultSet rs, int colIndex) throws Exception {
        Object v = rs.getObject(colIndex);
        if (v == null) {
            return null;
        }
        if (v instanceof Clob) {
            return extractClobText((Clob) v);
        }
        if (v instanceof Blob) {
            return extractBlobBytes((Blob) v);
        }
        String clsName = v.getClass().getName();
        if (clsName.startsWith("oracle.sql.TIMESTAMP") || clsName.startsWith("oracle.sql.DATE")) {
            return rs.getTimestamp(colIndex);
        }
        return v;
    }

    private String extractClobText(Clob clob) {
        if (clob == null) {
            return null;
        }
        try {
            long len = clob.length();
            return len == 0L ? "" : clob.getSubString(1L, (int) Math.min(len, Integer.MAX_VALUE));
        } catch (Exception ex) {
            return String.valueOf(clob);
        } finally {
            try {
                clob.free();
            } catch (Throwable ignored) {
            }
        }
    }

    private byte[] extractBlobBytes(Blob blob) {
        if (blob == null) {
            return null;
        }
        try {
            long len = blob.length();
            return len == 0L ? new byte[0] : blob.getBytes(1L, (int) Math.min(len, Integer.MAX_VALUE));
        } catch (Exception ex) {
            return null;
        } finally {
            try {
                blob.free();
            } catch (Throwable ignored) {
            }
        }
    }

    private static String bytesToHex(byte[] bytes) {
        if (bytes == null) {
            return null;
        }
        final char[] hex = "0123456789abcdef".toCharArray();
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int b = bytes[i] & 0xFF;
            out[i * 2] = hex[b >>> 4];
            out[i * 2 + 1] = hex[b & 0x0F];
        }
        return new String(out);
    }

    private String normalizeCellValue(Object v) {
        if (v == null) return null;
        if (v instanceof Clob) {
            String text = extractClobText((Clob) v);
            return text != null ? text.trim() : null;
        }
        if (v instanceof Blob) {
            return bytesToHex(extractBlobBytes((Blob) v));
        }
        if (v instanceof byte[]) {
            return bytesToHex((byte[]) v);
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
        String s = String.valueOf(v);
        if (s.matches("^\\d{4}-\\d{2}-\\d{2}[ T]\\d{2}:\\d{2}:\\d{2}(\\.\\d+)?$")) {
            return s.substring(0, 19).replace('T', ' ');
        }
        return s.trim();
    }

    private boolean equalsCell(String a, String b) {
        if ((a == null || a.isEmpty()) && (b == null || b.isEmpty())) return true;
        if (a == null || b == null) return false;
        return a.equals(b);
    }

    private String escHtml(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }
}
