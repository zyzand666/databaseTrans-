package com.company.migrator.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.company.migrator.common.BizException;
import com.company.migrator.common.ClientIpUtil;
import com.company.migrator.common.ErrorCode;
import com.company.migrator.common.SnowflakeIdGenerator;
import com.company.migrator.config.MigratorProperties;
import com.company.migrator.config.WorkDirManager;
import com.company.migrator.controller.OverviewController;
import com.company.migrator.datasource.DynamicDataSourceManager;
import com.company.migrator.dto.dsl.MappingJobDsl;
import com.company.migrator.engine.BatchOrchestrator;
import com.company.migrator.engine.IdMapStore;
import com.company.migrator.engine.Jdk8SafeMmapVolume;
import com.company.migrator.engine.SequenceBlockAllocator;
import com.company.migrator.engine.SourceSqlBuilder;
import com.company.migrator.engine.TargetLookupCache;
import com.company.migrator.engine.TransformEngine;
import com.company.migrator.entity.MigDatasource;
import com.company.migrator.entity.MigExecBatch;
import com.company.migrator.entity.MigExecJobRun;
import com.company.migrator.entity.MigFullVerifyDiff;
import com.company.migrator.entity.MigFullVerifyRun;
import com.company.migrator.entity.MigFullVerifyTable;
import com.company.migrator.entity.MigProject;
import com.company.migrator.mapper.MigExecBatchMapper;
import com.company.migrator.mapper.MigExecJobRunMapper;
import com.company.migrator.mapper.MigFullVerifyDiffMapper;
import com.company.migrator.mapper.MigFullVerifyRunMapper;
import com.company.migrator.mapper.MigFullVerifyTableMapper;
import com.company.migrator.spi.DbDialect;
import com.company.migrator.spi.DialectRegistry;
import com.company.migrator.spi.TableWriteSession;
import com.company.migrator.spi.model.CanonicalType;
import com.company.migrator.spi.model.ColumnMeta;
import com.company.migrator.spi.model.RowData;
import com.company.migrator.spi.model.RowSchema;
import com.company.migrator.spi.model.TableMeta;
import com.company.migrator.spi.model.TargetRow;
import com.company.migrator.spi.model.TargetWriteSpec;
import com.company.migrator.spi.model.WriteBatchResult;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.BufferedWriter;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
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
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.annotation.PostConstruct;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.apache.ibatis.session.ExecutorType;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.mapdb.DB;
import org.mapdb.HTreeMap;
import org.mapdb.Serializer;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 4000万级异步全量逐行全字段精校核心引擎（Full-Row Streaming Verification）：
 * <ul>
 *   <li>全局单实例互斥（AtomicReference 锁），并发冲突时精准播报发起人姓名/IP/批次/进度/耗时；</li>
 *   <li>默认「迁移优先自动暂停让路」（yieldOnMigration=PAUSE，兼容 THROTTLE）：检测到迁移批次运行立即释放 DB 游标与连接，迁移完成后从断点无重复续跑；</li>
 *   <li>4 类全表型比对策略：SORT_MERGE_PK（单主键分片双指针流式归并）、SORT_MERGE_COMPOSITE_PK（联合主键双指针流式归并）、IDMAP_LOOKUP（IdMapStore 反查批量点查）、MULTISET_HASH（堆外 MapDB 128-bit 行哈希频次对账）；</li>
 *   <li>安全定向修复：仅修复 MISSING_IN_TARGET 与 VALUE_MISMATCH，严禁自动删除 EXTRA_IN_TARGET；</li>
 *   <li>全链路审计留痕（启动/取消/修复/导出 CSV）。</li>
 * </ul>
 */
@Slf4j
@Service
public class FullRowVerifyService {

    public static final String STRATEGY_SORT_MERGE_PK = "SORT_MERGE_PK";
    public static final String STRATEGY_SORT_MERGE_COMPOSITE_PK = "SORT_MERGE_COMPOSITE_PK";
    public static final String STRATEGY_IDMAP_LOOKUP = "IDMAP_LOOKUP";
    public static final String STRATEGY_MULTISET_HASH = "MULTISET_HASH";

    public static final String STATUS_PENDING = "PENDING";
    public static final String STATUS_RUNNING = "RUNNING";
    public static final String STATUS_PAUSED_FOR_MIGRATION = "PAUSED_FOR_MIGRATION";
    public static final String STATUS_PASSED = "PASSED";
    public static final String STATUS_DIFF = "DIFF";
    public static final String STATUS_FAILED = "FAILED";
    public static final String STATUS_CANCELLED = "CANCELLED";
    public static final String STATUS_INTERRUPTED = "INTERRUPTED";

    public static final String YIELD_PAUSE = "PAUSE";
    public static final String YIELD_THROTTLE = "THROTTLE";

    public static final String DIFF_MISSING = "MISSING_IN_TARGET";
    public static final String DIFF_EXTRA = "EXTRA_IN_TARGET";
    public static final String DIFF_MISMATCH = "VALUE_MISMATCH";

    private static final int STREAM_FETCH_SIZE = 5000;
    private static final int IDMAP_BATCH_SIZE = 500;
    private static final int DIFF_FLUSH_BATCH_SIZE = 200;
    private static final int DEFAULT_PARALLEL_TABLES = 2;
    private static final int DEFAULT_SHARDS_PER_TABLE = 4;
    private static final int DEFAULT_MAX_DIFF_PER_TABLE = 10000;
    private static final int MAX_ALLOWED_DIFF_PER_TABLE = 100000;
    private static final int CHECK_YIELD_EVERY_ROWS = 100;
    private static final long PROGRESS_FLUSH_INTERVAL_MS = 1500L;
    private static final int QUERY_TIMEOUT_SECONDS = 14400;
    private static final int QUANTILE_QUERY_TIMEOUT_SECONDS = 30;
    private static final int MAX_REPAIR_CHUNK = 500;
    private static final Pattern CTX_VAR_EXACT = Pattern.compile("^\\$ctx\\.([A-Za-z_\\u4e00-\\u9fa5][A-Za-z0-9_\\u4e00-\\u9fa5]*)$");
    private static final DateTimeFormatter CSV_DT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final MigExecBatchMapper batchMapper;
    private final MigExecJobRunMapper jobRunMapper;
    private final MigFullVerifyRunMapper runMapper;
    private final MigFullVerifyTableMapper tableMapper;
    private final MigFullVerifyDiffMapper diffMapper;
    private final ProjectService projectService;
    private final DatasourceService datasourceService;
    private final MetadataService metadataService;
    private final DictService dictService;
    private final DynamicDataSourceManager dsManager;
    private final DialectRegistry dialectRegistry;
    private final BatchOrchestrator batchOrchestrator;
    private final BucketFingerprintVerifyService bucketVerifyService;
    private final AuditLogService auditLogService;
    private final WorkDirManager workDirManager;
    private final ObjectMapper objectMapper;
    private final TransformEngine transformEngine;
    private final ExecutorService verifyExecutor;

    @Autowired(required = false)
    private AuditOperatorDirectoryService operatorDirectoryService;

    @Autowired(required = false)
    private SqlSessionFactory sqlSessionFactory;

    @Autowired(required = false)
    private MigratorProperties properties;

    @Autowired(required = false)
    private ObjectProvider<OverviewController> overviewControllerProvider;

    /** 全局单实例互斥锁：全平台同一时刻仅允许 1 个精校任务运行 */
    private final AtomicReference<RunningFullVerifyHandle> activeRun = new AtomicReference<RunningFullVerifyHandle>(null);

    /** 自动暂停让路轮询间隔（默认 1500ms，测试可通过包级 setter 调小加速） */
    private volatile long pausePollIntervalMs = 1500L;

    /** 触发轻量等频分位数采样切分的行数阈值（默认 50,000，测试可通过包级 setter 调整） */
    private volatile long quantileShardThreshold = 50_000L;

    public FullRowVerifyService(
            MigExecBatchMapper batchMapper,
            MigExecJobRunMapper jobRunMapper,
            MigFullVerifyRunMapper runMapper,
            MigFullVerifyTableMapper tableMapper,
            MigFullVerifyDiffMapper diffMapper,
            ProjectService projectService,
            DatasourceService datasourceService,
            MetadataService metadataService,
            DictService dictService,
            DynamicDataSourceManager dsManager,
            DialectRegistry dialectRegistry,
            BatchOrchestrator batchOrchestrator,
            BucketFingerprintVerifyService bucketVerifyService,
            AuditLogService auditLogService,
            WorkDirManager workDirManager,
            ObjectMapper objectMapper,
            SnowflakeIdGenerator snowflakeIdGenerator,
            @Qualifier("fullRowVerifyExecutor") ExecutorService verifyExecutor) {
        this.batchMapper = batchMapper;
        this.jobRunMapper = jobRunMapper;
        this.runMapper = runMapper;
        this.tableMapper = tableMapper;
        this.diffMapper = diffMapper;
        this.projectService = projectService;
        this.datasourceService = datasourceService;
        this.metadataService = metadataService;
        this.dictService = dictService;
        this.dsManager = dsManager;
        this.dialectRegistry = dialectRegistry;
        this.batchOrchestrator = batchOrchestrator;
        this.bucketVerifyService = bucketVerifyService;
        this.auditLogService = auditLogService;
        this.workDirManager = workDirManager;
        this.objectMapper = objectMapper;
        this.transformEngine = new TransformEngine(
                snowflakeIdGenerator != null ? snowflakeIdGenerator : new SnowflakeIdGenerator(6L));
        this.verifyExecutor = verifyExecutor;
    }

    void setPausePollIntervalMs(long pausePollIntervalMs) {
        this.pausePollIntervalMs = Math.max(20L, pausePollIntervalMs);
    }

    void setQuantileShardThreshold(long quantileShardThreshold) {
        this.quantileShardThreshold = Math.max(10L, quantileShardThreshold);
    }

    /**
     * 服务启动恢复：将异常中断遗留的 RUNNING / PAUSED_FOR_MIGRATION 精校任务修正为 INTERRUPTED。
     */
    @PostConstruct
    public void recoverInterruptedRunsOnStartup() {
        try {
            List<MigFullVerifyRun> dangling = runMapper.selectList(
                    new LambdaQueryWrapper<MigFullVerifyRun>()
                            .in(MigFullVerifyRun::getStatus, Arrays.asList(STATUS_RUNNING, STATUS_PAUSED_FOR_MIGRATION)));
            if (dangling == null || dangling.isEmpty()) {
                return;
            }
            LocalDateTime now = LocalDateTime.now();
            for (MigFullVerifyRun run : dangling) {
                run.setStatus(STATUS_INTERRUPTED);
                run.setEndTime(now);
                run.setPauseReason(null);
                if (isBlank(run.getErrorMsg())) {
                    run.setErrorMsg("服务重启导致精校任务中断");
                }
                runMapper.updateById(run);

                tableMapper.update(null,
                        new LambdaUpdateWrapper<MigFullVerifyTable>()
                                .eq(MigFullVerifyTable::getRunId, run.getId())
                                .in(MigFullVerifyTable::getStatus, Arrays.asList(STATUS_PENDING, STATUS_RUNNING, STATUS_PAUSED_FOR_MIGRATION))
                                .set(MigFullVerifyTable::getStatus, STATUS_INTERRUPTED)
                                .set(MigFullVerifyTable::getEndTime, now));
            }
            log.info("Recovered {} interrupted full-verify run(s) on startup", Integer.valueOf(dangling.size()));
            invalidateOverviewCache();
        } catch (Exception ex) {
            log.warn("Startup recovery for full-verify runs skipped: {}", ex.getMessage());
        }
    }

    // =========================================================================
    // 1. Query Active Run & Candidate Discovery
    // =========================================================================

    public ActiveFullVerifySummary getActiveSummary() {
        RunningFullVerifyHandle h = activeRun.get();
        if (h == null || h.runId == null) {
            return null;
        }
        ActiveFullVerifySummary summary = new ActiveFullVerifySummary();
        summary.setRunId(h.runId);
        summary.setProjectId(h.projectId);
        summary.setProjectName(h.projectName);
        summary.setBatchId(h.batchId);
        summary.setBatchNo(h.batchNo);
        summary.setScopeMode(h.scopeMode);
        summary.setStatus(h.status);
        summary.setYieldOnMigration(h.yieldOnMigration);
        summary.setPauseReason(h.pauseReason);
        summary.setPauseCount(h.pauseCount.get());
        summary.setPausedDurationMs(h.getEffectivePausedMs());
        summary.setClientIp(h.clientIp);
        summary.setOperatorName(resolveOperatorName(h.clientIp));
        summary.setTableTotal(h.tableTotal);
        summary.setTableDone(h.tableDone.get());
        summary.setCheckedRows(h.checkedRows.get());
        summary.setTotalEstimatedRows(h.totalEstimatedRows.get());
        summary.setDiffRows(h.diffRows.get());
        long elapsed = h.getElapsedMs();
        summary.setElapsedMs(elapsed);
        summary.setRowsPerSecond(computeRowsPerSec(h.checkedRows.get(), elapsed, h.getEffectivePausedMs()));
        summary.setStartTime(h.startTime);
        return summary;
    }

    public List<FullVerifyCandidate> listCandidates(Long batchId) {
        MigExecBatch batch = requireBatch(batchId);
        MigProject project = projectService.getById(batch.getProjectId());
        MigDatasource srcDs = datasourceService.getEntityRaw(project.getSourceDsId());
        MigDatasource tgtDs = datasourceService.getEntityRaw(project.getTargetDsId());
        DbDialect srcDialect = dialectRegistry.get(srcDs.getDbType());
        DbDialect tgtDialect = dialectRegistry.get(tgtDs.getDbType());

        List<CandidateContext> contexts = resolveCandidateContexts(batch, project, srcDs, tgtDs, srcDialect, tgtDialect, null);
        List<FullVerifyCandidate> out = new ArrayList<FullVerifyCandidate>(contexts.size());
        for (CandidateContext cc : contexts) {
            FullVerifyCandidate c = new FullVerifyCandidate();
            c.setJobRunId(cc.jobRun.getId());
            c.setJobCode(cc.jobRun.getJobCode());
            c.setJobName(cc.jobName);
            c.setTargetTable(cc.targetSpec.getTable());
            c.setEstimatedRows(cc.estimatedRows);
            c.setStrategy(cc.strategy);
            c.setStrategyLabel(strategyLabel(cc.strategy));
            c.setPkColumns(new ArrayList<String>(cc.tgtPkCols));
            c.setMappingMode(cc.mappingMode);
            c.setNonDeterministicCols(new ArrayList<String>(cc.nonDeterministicCols));
            out.add(c);
        }
        return out;
    }

    // =========================================================================
    // 2. Start / List / Detail / Cancel Full Verify Run
    // =========================================================================

    public FullVerifyRunDetail startFullVerify(Long batchId, FullVerifyStartReq req) {
        MigExecBatch batch = requireBatch(batchId);
        MigProject project = projectService.getById(batch.getProjectId());

        // L1 Guard: forbid starting verification while the same project is migrating
        if (batchOrchestrator.isProjectMigrating(project.getId())) {
            throw new BizException(ErrorCode.INVALID_PARAM,
                    "当前项目 [" + project.getName() + "] 正在执行迁移任务，请等待迁移完成后再发起全量精校");
        }

        // Fast check on global single-instance lock
        RunningFullVerifyHandle existing = activeRun.get();
        if (existing != null) {
            throw buildActiveRunBusyException(existing);
        }

        // Parse and normalize configuration
        FullVerifyConfig cfg = normalizeConfig(req);
        List<String> requestedTables = (req != null && req.getTargetTables() != null)
                ? normalizeNonEmptyList(req.getTargetTables()) : Collections.<String>emptyList();
        String scopeMode = requestedTables.isEmpty() ? "ALL" : "SELECTED";

        MigDatasource srcDs = datasourceService.getEntityRaw(project.getSourceDsId());
        MigDatasource tgtDs = datasourceService.getEntityRaw(project.getTargetDsId());
        DbDialect srcDialect = dialectRegistry.get(srcDs.getDbType());
        DbDialect tgtDialect = dialectRegistry.get(tgtDs.getDbType());

        List<CandidateContext> candidates = resolveCandidateContexts(
                batch, project, srcDs, tgtDs, srcDialect, tgtDialect,
                requestedTables.isEmpty() ? null : toLowerSet(requestedTables));
        if (candidates.isEmpty()) {
            throw new BizException(ErrorCode.INVALID_PARAM, "未找到可精校的目标表，请确认批次已包含有效映射任务");
        }

        String clientIp = ClientIpUtil.getCurrentClientIp();
        LocalDateTime now = LocalDateTime.now();

        // Compute connection pool quota (L3: 25% of HikariCP max pool size per datasource,
        // capped by SSH shard limit when SSH tunnel is active, and halved when source & target share one datasource)
        int poolMax = dsManager.getConfiguredDynamicMaxPoolSize();
        int poolQuotaShards = Math.max(2, Math.min(16, (int) Math.floor(poolMax * 0.25)));
        boolean sshActive = dsManager.isSshTunnelEnabled(srcDs) || dsManager.isSshTunnelEnabled(tgtDs);
        if (sshActive && properties != null && properties.getSshMaxConcurrentShards() > 0) {
            poolQuotaShards = Math.max(1, Math.min(poolQuotaShards, properties.getSshMaxConcurrentShards()));
        }
        if (srcDs.getId() != null && srcDs.getId().equals(tgtDs.getId())) {
            poolQuotaShards = Math.max(1, poolQuotaShards / 2);
        }
        int effectiveMaxShards = Math.max(1, Math.min(cfg.getParallelTables() * cfg.getShardsPerTable(), poolQuotaShards));

        RunningFullVerifyHandle handle = new RunningFullVerifyHandle(
                project.getId(),
                project.getName(),
                batch.getId(),
                batch.getBatchNo(),
                scopeMode,
                cfg.getYieldOnMigration(),
                clientIp,
                candidates.size(),
                effectiveMaxShards,
                now);

        // Atomic CAS acquisition of global single-instance lock
        if (!activeRun.compareAndSet(null, handle)) {
            RunningFullVerifyHandle winner = activeRun.get();
            if (winner != null) {
                throw buildActiveRunBusyException(winner);
            }
            throw new BizException(ErrorCode.INVALID_PARAM, "当前已有全量精校任务正在启动，请稍后重试");
        }

        boolean threadStarted = false;
        try {
            MigFullVerifyRun runEntity = new MigFullVerifyRun();
            runEntity.setProjectId(project.getId());
            runEntity.setBatchId(batch.getId());
            runEntity.setBatchNo(batch.getBatchNo());
            runEntity.setScopeMode(scopeMode);
            runEntity.setStatus(STATUS_RUNNING);
            runEntity.setYieldOnMigration(cfg.getYieldOnMigration());
            runEntity.setPauseReason(null);
            runEntity.setPauseCount(0);
            runEntity.setPausedDurationMs(0L);
            runEntity.setClientIp(clientIp);
            runEntity.setTableTotal(candidates.size());
            runEntity.setTableDone(0);
            runEntity.setTablePassed(0);
            runEntity.setTableDiff(0);
            runEntity.setTableFailed(0);
            runEntity.setTotalSourceRows(0L);
            runEntity.setTotalTargetRows(0L);
            runEntity.setCheckedRows(0L);
            runEntity.setDiffRows(0L);
            runEntity.setConfigJson(writeJsonQuietly(cfg));
            runEntity.setStartTime(now);
            runEntity.setCreatedAt(now);
            runMapper.insert(runEntity);
            handle.runId = runEntity.getId();

            long totalEst = 0L;
            List<TableRunRuntime> tableRuntimes = new ArrayList<TableRunRuntime>(candidates.size());
            for (CandidateContext cc : candidates) {
                MigFullVerifyTable tbl = new MigFullVerifyTable();
                tbl.setRunId(runEntity.getId());
                tbl.setBatchId(batch.getId());
                tbl.setJobRunId(cc.jobRun.getId());
                tbl.setJobCode(cc.jobRun.getJobCode());
                tbl.setTargetTable(cc.targetSpec.getTable());
                tbl.setStrategy(cc.strategy);
                tbl.setStatus(STATUS_PENDING);
                tbl.setShardTotal(1);
                tbl.setShardDone(0);
                tbl.setSourceRows(0L);
                tbl.setTargetRows(0L);
                tbl.setCheckedRows(0L);
                tbl.setMissingRows(0L);
                tbl.setExtraRows(0L);
                tbl.setMismatchRows(0L);
                tbl.setStoredDiffCount(0);
                List<String> skipped = cfg.isIgnoreNonDeterministic()
                        ? cc.nonDeterministicCols : Collections.<String>emptyList();
                tbl.setSkippedColsJson(writeJsonQuietly(skipped));
                tbl.setElapsedMs(0L);
                tableMapper.insert(tbl);

                TableRunRuntime rt = new TableRunRuntime(tbl, cc, skipped);
                tableRuntimes.add(rt);
                handle.tableRuntimes.put(tbl.getId(), rt);
                totalEst += Math.max(0L, cc.estimatedRows);
            }
            handle.totalEstimatedRows.set(totalEst);

            final RunningFullVerifyHandle finalHandle = handle;
            final MigFullVerifyRun finalRunEntity = runEntity;
            final MigProject finalProject = project;
            final MigDatasource finalSrcDs = srcDs;
            final MigDatasource finalTgtDs = tgtDs;
            final DbDialect finalSrcDialect = srcDialect;
            final DbDialect finalTgtDialect = tgtDialect;
            final FullVerifyConfig finalCfg = cfg;
            final List<TableRunRuntime> finalTables = tableRuntimes;

            // Use a dedicated lightweight daemon coordinator thread for the single active run so
            // fullRowVerifyExecutor worker threads NEVER nest-wait on child futures submitted to the same pool.
            Thread coordThread = new Thread(new Runnable() {
                @Override
                public void run() {
                    executeFullVerifyRunAsync(
                            finalHandle, finalRunEntity, finalProject,
                            finalSrcDs, finalTgtDs, finalSrcDialect, finalTgtDialect,
                            finalCfg, finalTables);
                }
            }, "full-verify-coord-" + runEntity.getId());
            coordThread.setDaemon(true);
            coordThread.start();
            threadStarted = true;
            invalidateOverviewCache();

            auditLogService.recordSuccess(
                    "VERIFY",
                    "FULL_VERIFY_START",
                    batch.getBatchNo() + " (run#" + runEntity.getId() + ")",
                    project.getId(),
                    String.format("启动全量逐行精校: 范围=%s, 表数=%d, 并发表=%d, 每表分片=%d, 迁移让路=%s",
                            scopeMode,
                            Integer.valueOf(candidates.size()),
                            Integer.valueOf(cfg.getParallelTables()),
                            Integer.valueOf(cfg.getShardsPerTable()),
                            cfg.getYieldOnMigration()));

            return getRunDetail(batchId, runEntity.getId());
        } catch (Throwable t) {
            if (!threadStarted) {
                activeRun.compareAndSet(handle, null);
            }
            if (t instanceof BizException) {
                throw (BizException) t;
            }
            if (t instanceof RuntimeException) {
                throw (RuntimeException) t;
            }
            throw new BizException(ErrorCode.ENGINE_ERR, "启动全量精校失败: " + t.getMessage(), t);
        }
    }

    public List<FullVerifyRunSummary> listRuns(Long batchId) {
        requireBatch(batchId);
        RunningFullVerifyHandle active = activeRun.get();
        List<MigFullVerifyRun> runs = runMapper.selectList(
                new LambdaQueryWrapper<MigFullVerifyRun>()
                        .eq(MigFullVerifyRun::getBatchId, batchId)
                        .orderByDesc(MigFullVerifyRun::getId));
        List<FullVerifyRunSummary> out = new ArrayList<FullVerifyRunSummary>(runs.size());
        for (MigFullVerifyRun r : runs) {
            out.add(toRunSummary(r, active != null && r.getId().equals(active.runId) ? active : null));
        }
        return out;
    }

    public FullVerifyRunDetail getRunDetail(Long batchId, Long runId) {
        MigExecBatch batch = requireBatch(batchId);
        // Read active handle BEFORE querying DB so we never read a stale DB row and then see activeRun == null
        RunningFullVerifyHandle active = activeRun.get();
        RunningFullVerifyHandle live = (active != null && runId.equals(active.runId)) ? active : null;
        MigFullVerifyRun run = requireRun(batchId, runId);
        MigProject project = projectService.getById(batch.getProjectId());
        List<MigFullVerifyTable> tables = tableMapper.selectList(
                new LambdaQueryWrapper<MigFullVerifyTable>()
                        .eq(MigFullVerifyTable::getRunId, runId)
                        .orderByAsc(MigFullVerifyTable::getId));

        return buildRunDetail(run, project != null ? project.getName() : null, tables, live);
    }

    public FullVerifyRunDetail cancelRun(Long batchId, Long runId) {
        MigExecBatch batch = requireBatch(batchId);
        MigFullVerifyRun run = requireRun(batchId, runId);
        RunningFullVerifyHandle active = activeRun.get();
        if (active != null && runId.equals(active.runId)) {
            active.requestCancel();
        } else if (STATUS_RUNNING.equals(run.getStatus()) || STATUS_PAUSED_FOR_MIGRATION.equals(run.getStatus())) {
            LocalDateTime now = LocalDateTime.now();
            run.setStatus(STATUS_CANCELLED);
            run.setPauseReason(null);
            run.setEndTime(now);
            runMapper.updateById(run);
            tableMapper.update(null,
                    new LambdaUpdateWrapper<MigFullVerifyTable>()
                            .eq(MigFullVerifyTable::getRunId, runId)
                            .in(MigFullVerifyTable::getStatus, Arrays.asList(STATUS_PENDING, STATUS_RUNNING, STATUS_PAUSED_FOR_MIGRATION))
                            .set(MigFullVerifyTable::getStatus, STATUS_CANCELLED)
                            .set(MigFullVerifyTable::getEndTime, now));
        }
        invalidateOverviewCache();

        auditLogService.recordSuccess(
                "VERIFY",
                "FULL_VERIFY_CANCEL",
                batch.getBatchNo() + " (run#" + runId + ")",
                batch.getProjectId(),
                "手动取消全量逐行精校任务");

        return getRunDetail(batchId, runId);
    }

    // =========================================================================
    // 3. Diff Pagination, Safe Targeted Repair & UTF-8 BOM CSV Export
    // =========================================================================

    public FullVerifyDiffPage pageDiffs(Long batchId, Long runId, Long tableRunId,
                                        String diffType, String keyword, int page, int pageSize) {
        requireRun(batchId, runId);
        requireTableRun(runId, tableRunId);
        int safePage = Math.max(1, Math.min(100000, page));
        int safeSize = Math.max(1, Math.min(200, pageSize));

        LambdaQueryWrapper<MigFullVerifyDiff> qw = new LambdaQueryWrapper<MigFullVerifyDiff>()
                .eq(MigFullVerifyDiff::getRunId, runId)
                .eq(MigFullVerifyDiff::getTableRunId, tableRunId);
        if (!isBlank(diffType)) {
            qw.eq(MigFullVerifyDiff::getDiffType, diffType.trim().toUpperCase(Locale.ROOT));
        }
        if (!isBlank(keyword)) {
            String kw = keyword.trim();
            qw.and(w -> w.like(MigFullVerifyDiff::getPkValue, kw)
                    .or().like(MigFullVerifyDiff::getDiffFieldsJson, kw));
        }
        qw.orderByAsc(MigFullVerifyDiff::getId);

        Page<MigFullVerifyDiff> mpPage = diffMapper.selectPage(new Page<MigFullVerifyDiff>(safePage, safeSize), qw);
        List<FullVerifyDiffItem> items = new ArrayList<FullVerifyDiffItem>(mpPage.getRecords().size());
        for (MigFullVerifyDiff rec : mpPage.getRecords()) {
            items.add(toDiffItem(rec));
        }

        FullVerifyDiffPage out = new FullVerifyDiffPage();
        out.setRecords(items);
        out.setTotal(mpPage.getTotal());
        out.setPage(safePage);
        out.setPageSize(safeSize);
        return out;
    }

    /**
     * 安全定向修复：仅修复 MISSING_IN_TARGET 与 VALUE_MISMATCH，严禁自动删除 EXTRA_IN_TARGET。
     */
    public FullVerifyRepairResult repairDiffs(Long batchId, Long runId, Long tableRunId, FullVerifyRepairReq req) {
        MigExecBatch batch = requireBatch(batchId);
        requireRun(batchId, runId);
        MigFullVerifyTable tableRun = requireTableRun(runId, tableRunId);

        if (req == null || ((req.getDiffIds() == null || req.getDiffIds().isEmpty())
                && !Boolean.TRUE.equals(req.getRepairAllFixable()))) {
            throw new BizException(ErrorCode.INVALID_PARAM, "请指定 diffIds 或启用 repairAllFixable");
        }

        List<MigFullVerifyDiff> selected;
        if (req.getDiffIds() != null && !req.getDiffIds().isEmpty()) {
            selected = diffMapper.selectList(
                    new LambdaQueryWrapper<MigFullVerifyDiff>()
                            .eq(MigFullVerifyDiff::getRunId, runId)
                            .eq(MigFullVerifyDiff::getTableRunId, tableRunId)
                            .in(MigFullVerifyDiff::getId, req.getDiffIds())
                            .orderByAsc(MigFullVerifyDiff::getId));
        } else {
            selected = diffMapper.selectPage(
                    new Page<MigFullVerifyDiff>(1, 2000, false),
                    new LambdaQueryWrapper<MigFullVerifyDiff>()
                            .eq(MigFullVerifyDiff::getRunId, runId)
                            .eq(MigFullVerifyDiff::getTableRunId, tableRunId)
                            .in(MigFullVerifyDiff::getDiffType, Arrays.asList(DIFF_MISSING, DIFF_MISMATCH))
                            .ne(MigFullVerifyDiff::getFixStatus, "FIXED")
                            .orderByAsc(MigFullVerifyDiff::getId))
                    .getRecords();
        }

        FullVerifyRepairResult result = new FullVerifyRepairResult();
        result.setTargetTable(tableRun.getTargetTable());
        result.setRequestedCount(selected.size());

        int skippedExtra = 0;
        List<MigFullVerifyDiff> fixable = new ArrayList<MigFullVerifyDiff>();
        for (MigFullVerifyDiff d : selected) {
            if (DIFF_EXTRA.equalsIgnoreCase(d.getDiffType())) {
                skippedExtra++;
            } else if (DIFF_MISSING.equalsIgnoreCase(d.getDiffType())
                    || DIFF_MISMATCH.equalsIgnoreCase(d.getDiffType())) {
                fixable.add(d);
            }
        }
        result.setSkippedExtraCount(skippedExtra);

        if (fixable.isEmpty()) {
            auditLogService.recordSuccess(
                    "VERIFY",
                    "FULL_VERIFY_REPAIR",
                    tableRun.getTargetTable() + "@" + batch.getBatchNo(),
                    batch.getProjectId(),
                    String.format("全量精校定向修复: 表=%s, 请求=%d, 可修复=0, 安全跳过目标多行=%d",
                            tableRun.getTargetTable(), Integer.valueOf(selected.size()), Integer.valueOf(skippedExtra)));
            return result;
        }

        String strategy = tableRun.getStrategy();
        if (STRATEGY_SORT_MERGE_PK.equals(strategy)) {
            repairSinglePkDiffsViaBucketService(batch, tableRun, fixable, result);
        } else if (STRATEGY_SORT_MERGE_COMPOSITE_PK.equals(strategy)) {
            repairCompositePkDiffs(batch, tableRun, fixable, result);
        } else {
            result.setFailedCount(fixable.size());
            result.getErrors().add("策略 [" + strategyLabel(strategy) + "] 无直连同源主键，暂不支持自动定向修复，请通过批次重跑或业务脚本处理");
        }
        if (result.getRepairedCount() > 0) {
            invalidateOverviewCache();
        }

        auditLogService.recordSuccess(
                "VERIFY",
                "FULL_VERIFY_REPAIR",
                tableRun.getTargetTable() + "@" + batch.getBatchNo(),
                batch.getProjectId(),
                String.format("全量精校安全定向修复: 表=%s, 请求=%d, 成功=%d, 失败=%d, 安全跳过目标多行=%d",
                        tableRun.getTargetTable(),
                        Integer.valueOf(result.getRequestedCount()),
                        Integer.valueOf(result.getRepairedCount()),
                        Integer.valueOf(result.getFailedCount()),
                        Integer.valueOf(result.getSkippedExtraCount())));

        return result;
    }

    private void repairSinglePkDiffsViaBucketService(MigExecBatch batch,
                                                     MigFullVerifyTable tableRun,
                                                     List<MigFullVerifyDiff> fixable,
                                                     FullVerifyRepairResult result) {
        Map<String, List<MigFullVerifyDiff>> diffsByPk = new LinkedHashMap<String, List<MigFullVerifyDiff>>();
        List<String> pkList = new ArrayList<String>(fixable.size());
        for (MigFullVerifyDiff d : fixable) {
            if (isBlank(d.getPkValue())) {
                result.setFailedCount(result.getFailedCount() + 1);
                result.getErrors().add("diff#" + d.getId() + ": 缺少主键值");
                continue;
            }
            String pk = d.getPkValue().trim();
            if (!diffsByPk.containsKey(pk)) {
                diffsByPk.put(pk, new ArrayList<MigFullVerifyDiff>());
                pkList.add(pk);
            }
            diffsByPk.get(pk).add(d);
        }

        int totalRepaired = 0;
        int totalFailed = result.getFailedCount();
        List<Long> fixedDiffIds = new ArrayList<Long>();

        for (int offset = 0; offset < pkList.size(); offset += MAX_REPAIR_CHUNK) {
            List<String> chunk = pkList.subList(offset, Math.min(pkList.size(), offset + MAX_REPAIR_CHUNK));
            BucketFingerprintVerifyService.BucketRepairReq breq = new BucketFingerprintVerifyService.BucketRepairReq();
            breq.setJobCode(tableRun.getJobCode());
            breq.setTargetTable(tableRun.getTargetTable());
            breq.setPkValues(new ArrayList<String>(chunk));
            try {
                BucketFingerprintVerifyService.BucketRepairResult bres =
                        bucketVerifyService.repairDiffRows(batch.getId(), breq, false);
                Set<String> failedPks = new HashSet<String>();
                if (bres.getNotFoundPks() != null) {
                    for (String nf : bres.getNotFoundPks()) {
                        if (nf != null) {
                            failedPks.add(nf.trim());
                            result.getErrors().add("PK=" + nf + ": 源库未找到该记录");
                        }
                    }
                }
                if (bres.getFailedDetails() != null) {
                    for (String fd : bres.getFailedDetails()) {
                        result.getErrors().add(fd);
                        if (fd != null && fd.startsWith("PK=")) {
                            int colon = fd.indexOf(':');
                            if (colon > 3) {
                                failedPks.add(fd.substring(3, colon).trim());
                            }
                        }
                    }
                }
                for (String pk : chunk) {
                    List<MigFullVerifyDiff> group = diffsByPk.get(pk);
                    if (group == null) continue;
                    if (failedPks.contains(pk)) {
                        totalFailed += group.size();
                    } else {
                        for (MigFullVerifyDiff d : group) {
                            fixedDiffIds.add(d.getId());
                            totalRepaired++;
                        }
                    }
                }
            } catch (Exception ex) {
                result.getErrors().add("批次修复失败: " + ex.getMessage());
                for (String pk : chunk) {
                    List<MigFullVerifyDiff> group = diffsByPk.get(pk);
                    totalFailed += (group != null ? group.size() : 1);
                }
            }
        }

        markDiffsFixed(fixedDiffIds);
        result.setRepairedCount(totalRepaired);
        result.setFailedCount(totalFailed);
    }

    private void repairCompositePkDiffs(MigExecBatch batch,
                                        MigFullVerifyTable tableRun,
                                        List<MigFullVerifyDiff> fixable,
                                        FullVerifyRepairResult result) {
        MigProject project = projectService.getById(batch.getProjectId());
        MigDatasource srcDs = datasourceService.getEntityRaw(project.getSourceDsId());
        MigDatasource tgtDs = datasourceService.getEntityRaw(project.getTargetDsId());
        DbDialect srcDialect = dialectRegistry.get(srcDs.getDbType());
        DbDialect tgtDialect = dialectRegistry.get(tgtDs.getDbType());

        List<CandidateContext> ccs = resolveCandidateContexts(
                batch, project, srcDs, tgtDs, srcDialect, tgtDialect,
                Collections.singleton(tableRun.getTargetTable().toLowerCase(Locale.ROOT)));
        if (ccs.isEmpty()) {
            result.setFailedCount(fixable.size());
            result.getErrors().add("未找到表 " + tableRun.getTargetTable() + " 的任务快照");
            return;
        }
        CandidateContext matched = null;
        for (CandidateContext item : ccs) {
            if (tableRun.getJobRunId() != null && item.jobRun != null
                    && tableRun.getJobRunId().equals(item.jobRun.getId())) {
                matched = item;
                break;
            }
        }
        if (matched == null && !isBlank(tableRun.getJobCode())) {
            for (CandidateContext item : ccs) {
                if (item.jobRun != null && tableRun.getJobCode().equalsIgnoreCase(item.jobRun.getJobCode())) {
                    matched = item;
                    break;
                }
            }
        }
        final CandidateContext cc = matched != null ? matched : ccs.get(0);
        final Map<String, Map<String, String>> projectDicts = dictService.loadProjectDicts(project.getId());
        final List<Long> fixedIds = new ArrayList<Long>();

        batchOrchestrator.withProjectIdMapIfExists(project.getId(), new Function<IdMapStore, Void>() {
            @Override
            public Void apply(IdMapStore idMapStore) {
                String tSchema = resolveSchema(cc.targetSpec.getSchema(), project.getTargetSchema());
                try (Connection srcConn = dsManager.getConnection(srcDs);
                     Connection tgtConn = dsManager.getConnection(tgtDs);
                     TargetLookupCache lookupCache = new TargetLookupCache(dsManager, tgtDs, tgtDialect, tSchema, "targetSql/targetRow");
                     TargetLookupCache srcLookupCache = new TargetLookupCache(dsManager, srcDs, srcDialect, project.getSourceSchema(), "sourceSql/sourceRow")) {
                    List<ColumnMeta> orderedWriteCols = buildOrderedWriteCols(cc.targetSpec, cc.tgtMeta);
                    Map<String, List<ColumnMeta>> targetColMetas = buildTargetColMetasMap(cc, tSchema, tgtDs.getId());
                    SequenceBlockAllocator seqAlloc = new SequenceBlockAllocator();
                    TransformEngine.TransformContext tCtx = new TransformEngine.TransformContext(
                            seqAlloc.newShardSequenceView(), projectDicts, idMapStore, lookupCache, srcLookupCache);

                    String targetKey = cc.targetSpec.getTargetId() != null ? cc.targetSpec.getTargetId() : cc.targetSpec.getTable();
                    StringBuilder wherePk = new StringBuilder();
                    for (int i = 0; i < cc.srcPkAliases.size(); i++) {
                        if (i > 0) wherePk.append(" AND ");
                        wherePk.append(srcDialect.sqlQuoter().quoteIdentifier(cc.srcPkAliases.get(i))).append(" = ?");
                    }
                    String srcSql = "SELECT * FROM (" + cc.compiledSource.getSql() + "\n) v_src WHERE " + wherePk;

                    List<TargetRow> targetRows = new ArrayList<TargetRow>();
                    Map<String, MigFullVerifyDiff> diffByPkKey = new LinkedHashMap<String, MigFullVerifyDiff>();
                    RowSchema schema = null;
                    TransformEngine.PreparedTransformPlan plan = null;
                    MappingJobDsl verifyDsl = buildReadOnlyVerifyDsl(cc.dsl, null, null);

                    try (PreparedStatement ps = srcConn.prepareStatement(srcSql)) {
                        for (MigFullVerifyDiff d : fixable) {
                            String[] parts = splitCompositePk(d.getPkValue(), cc.srcPkAliases.size());
                            if (parts == null) {
                                result.setFailedCount(result.getFailedCount() + 1);
                                result.getErrors().add("PK=" + d.getPkValue() + ": 联合主键格式不合法");
                                continue;
                            }
                            for (int i = 0; i < parts.length; i++) {
                                bindJdbcParam(ps, i + 1, parsePkParam(parts[i], cc.pkNumericFlags[i], cc.srcPkColMetas.get(i)));
                            }
                            boolean found = false;
                            try (ResultSet rs = ps.executeQuery()) {
                                if (schema == null) {
                                    schema = buildRowSchemaFromResultSet(cc.compiledSource, rs.getMetaData());
                                    plan = transformEngine.preparePlan(schema, verifyDsl, targetColMetas, true);
                                }
                                if (rs.next()) {
                                    found = true;
                                    RowData rd = readRowData(rs, schema);
                                    rd.setSourcePk(d.getPkValue());
                                    TransformEngine.TransformResult tr = transformEngine.transformRow(
                                            rd, schema, verifyDsl, targetColMetas, tgtDialect.typeMapper(), tCtx, plan);
                                    List<TargetRow> emitted = tr.getRowsByTarget().get(targetKey);
                                    if (emitted != null && !emitted.isEmpty()) {
                                        TargetRow trow = emitted.get(0);
                                        trow.setSourcePk(d.getPkValue());
                                        targetRows.add(trow);
                                        diffByPkKey.put(d.getPkValue(), d);
                                    } else {
                                        result.setFailedCount(result.getFailedCount() + 1);
                                        result.getErrors().add("PK=" + d.getPkValue() + ": 转换后未产出目标行");
                                    }
                                }
                            }
                            if (!found) {
                                result.setFailedCount(result.getFailedCount() + 1);
                                result.getErrors().add("PK=" + d.getPkValue() + ": 源库未找到该记录");
                            }
                        }
                    }

                    if (!targetRows.isEmpty()) {
                        TargetWriteSpec upsertSpec = new TargetWriteSpec();
                        upsertSpec.setSchema(tSchema);
                        upsertSpec.setTable(cc.targetSpec.getTable());
                        upsertSpec.setTargetColumns(orderedWriteCols);
                        upsertSpec.setPkColumns(cc.tgtPkCols);
                        upsertSpec.setWriteMode("UPSERT");
                        upsertSpec.setBatchSize(200);
                        upsertSpec.setEnableStagingUpsert(false);

                        final Set<String> failedKeys = new HashSet<String>();
                        final List<TargetRow> conflicts = new ArrayList<TargetRow>();
                        boolean upsertOpened = false;
                        try (TableWriteSession session = tgtDialect.bulkWriter().openSession(tgtConn, upsertSpec)) {
                            upsertOpened = true;
                            session.writeBatch(targetRows, (tbl, row, stage, errType, errMsg) -> {
                                if ("UNIQUE_CONFLICT".equalsIgnoreCase(errType)) {
                                    conflicts.add(row);
                                } else {
                                    failedKeys.add(row.getSourcePk());
                                    result.getErrors().add("PK=" + row.getSourcePk() + ": " + errMsg);
                                }
                            });
                        } catch (Exception upsertEx) {
                            if (!upsertOpened) {
                                log.warn("联合主键定向修复 UPSERT 打开失败，回退为 JDBC_BATCH + 冲突行 UPDATE: {}",
                                        upsertEx.getMessage());
                                TargetWriteSpec insertSpec = new TargetWriteSpec();
                                insertSpec.setSchema(tSchema);
                                insertSpec.setTable(cc.targetSpec.getTable());
                                insertSpec.setTargetColumns(orderedWriteCols);
                                insertSpec.setPkColumns(cc.tgtPkCols);
                                insertSpec.setWriteMode("JDBC_BATCH");
                                insertSpec.setBatchSize(200);
                                try (TableWriteSession insertSession = tgtDialect.bulkWriter().openSession(tgtConn, insertSpec)) {
                                    insertSession.writeBatch(targetRows, (tbl, row, stage, errType, errMsg) -> {
                                        if ("UNIQUE_CONFLICT".equalsIgnoreCase(errType)) {
                                            conflicts.add(row);
                                        } else {
                                            failedKeys.add(row.getSourcePk());
                                            result.getErrors().add("PK=" + row.getSourcePk() + ": " + errMsg);
                                        }
                                    });
                                }
                            } else {
                                throw upsertEx;
                            }
                        }
                        if (!conflicts.isEmpty()) {
                            updateCompositePkConflictRows(tgtConn, tgtDialect, tSchema, cc.targetSpec.getTable(),
                                    orderedWriteCols, cc.tgtPkCols, conflicts, failedKeys, result.getErrors());
                        }
                        for (TargetRow row : targetRows) {
                            MigFullVerifyDiff d = diffByPkKey.get(row.getSourcePk());
                            if (d == null) continue;
                            if (failedKeys.contains(row.getSourcePk())) {
                                result.setFailedCount(result.getFailedCount() + 1);
                            } else {
                                fixedIds.add(d.getId());
                                result.setRepairedCount(result.getRepairedCount() + 1);
                            }
                        }
                    }
                } catch (Exception ex) {
                    result.setFailedCount(Math.max(result.getFailedCount(), fixable.size() - fixedIds.size()));
                    result.getErrors().add("联合主键定向修复失败: " + ex.getMessage());
                }
                return null;
            }
        });
        markDiffsFixed(fixedIds);
    }

    private void updateCompositePkConflictRows(Connection tgtConn, DbDialect tgtDialect,
                                               String schema, String table,
                                               List<ColumnMeta> orderedWriteCols,
                                               List<String> pkCols,
                                               List<TargetRow> conflicts,
                                               Set<String> failedKeys,
                                               List<String> errors) throws SQLException {
        Set<String> pkLower = toLowerSet(pkCols);
        List<Integer> setIdx = new ArrayList<Integer>();
        List<Integer> pkIdx = new ArrayList<Integer>();
        StringBuilder setSql = new StringBuilder();
        StringBuilder whereSql = new StringBuilder();
        for (int i = 0; i < orderedWriteCols.size(); i++) {
            String name = orderedWriteCols.get(i).getName();
            String q = tgtDialect.sqlQuoter().quoteIdentifier(name);
            if (pkLower.contains(name.toLowerCase(Locale.ROOT))) {
                if (whereSql.length() > 0) whereSql.append(" AND ");
                whereSql.append(q).append(" = ?");
                pkIdx.add(Integer.valueOf(i));
            } else {
                if (setSql.length() > 0) setSql.append(", ");
                setSql.append(q).append(" = ?");
                setIdx.add(Integer.valueOf(i));
            }
        }
        if (setIdx.isEmpty() || pkIdx.isEmpty()) {
            return;
        }
        String sql = "UPDATE " + tgtDialect.sqlQuoter().qualifyTable(schema, table)
                + " SET " + setSql + " WHERE " + whereSql;
        boolean prevAuto = tgtConn.getAutoCommit();
        try {
            if (prevAuto) tgtConn.setAutoCommit(false);
            try (PreparedStatement ps = tgtConn.prepareStatement(sql)) {
                for (TargetRow row : conflicts) {
                    try {
                        int p = 1;
                        Object[] vals = row.getValues();
                        for (Integer si : setIdx) {
                            bindJdbcParam(ps, p++, vals[si.intValue()]);
                        }
                        for (Integer pi : pkIdx) {
                            bindJdbcParam(ps, p++, vals[pi.intValue()]);
                        }
                        ps.executeUpdate();
                    } catch (SQLException ex) {
                        failedKeys.add(row.getSourcePk());
                        errors.add("PK=" + row.getSourcePk() + ": UPDATE 失败 - " + ex.getMessage());
                    }
                }
            }
            tgtConn.commit();
        } finally {
            try {
                if (prevAuto) tgtConn.setAutoCommit(true);
            } catch (SQLException ignored) {
            }
        }
    }

    private void markDiffsFixed(List<Long> diffIds) {
        if (diffIds == null || diffIds.isEmpty()) {
            return;
        }
        for (int offset = 0; offset < diffIds.size(); offset += 500) {
            List<Long> slice = diffIds.subList(offset, Math.min(diffIds.size(), offset + 500));
            diffMapper.update(null,
                    new LambdaUpdateWrapper<MigFullVerifyDiff>()
                            .in(MigFullVerifyDiff::getId, slice)
                            .set(MigFullVerifyDiff::getFixStatus, "FIXED"));
        }
    }

    /**
     * 导出 CSV 前参数校验：在返回 HTTP 200 流之前先校验 batchId / runId / tableRunId 合法性。
     */
    public void validateExportTarget(Long batchId, Long runId, Long tableRunId) {
        requireBatch(batchId);
        requireRun(batchId, runId);
        if (tableRunId != null) {
            requireTableRun(runId, tableRunId);
        }
    }

    /**
     * 流式导出 UTF-8 BOM CSV 差异明细，支持整批导出或按 tableRunId 单表导出。
     */
    public void exportCsv(Long batchId, Long runId, Long tableRunId, OutputStream outputStream) throws IOException {
        MigExecBatch batch = requireBatch(batchId);
        requireRun(batchId, runId);
        if (tableRunId != null) {
            requireTableRun(runId, tableRunId);
        }

        // Write UTF-8 BOM so Excel opens Chinese characters cleanly
        outputStream.write(0xEF);
        outputStream.write(0xBB);
        outputStream.write(0xBF);

        BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(outputStream, StandardCharsets.UTF_8));
        writer.write("表名,主键/行标识,差异类型,差异列数,差异字段详情,修复状态,发现时间");
        writer.newLine();

        long exportedRows = 0L;
        long lastId = 0L;
        while (true) {
            LambdaQueryWrapper<MigFullVerifyDiff> qw = new LambdaQueryWrapper<MigFullVerifyDiff>()
                    .eq(MigFullVerifyDiff::getRunId, runId)
                    .gt(MigFullVerifyDiff::getId, lastId)
                    .orderByAsc(MigFullVerifyDiff::getId);
            if (tableRunId != null) {
                qw.eq(MigFullVerifyDiff::getTableRunId, tableRunId);
            }
            List<MigFullVerifyDiff> page = diffMapper.selectPage(
                    new Page<MigFullVerifyDiff>(1, 500, false), qw).getRecords();
            if (page == null || page.isEmpty()) {
                break;
            }
            for (MigFullVerifyDiff d : page) {
                lastId = d.getId().longValue();
                writer.write(csvCell(d.getTargetTable()));
                writer.write(',');
                writer.write(csvCell(d.getPkValue()));
                writer.write(',');
                writer.write(csvCell(d.getDiffType()));
                writer.write(',');
                writer.write(String.valueOf(d.getDiffColsCount() != null ? d.getDiffColsCount().intValue() : 0));
                writer.write(',');
                writer.write(csvCell(d.getDiffFieldsJson()));
                writer.write(',');
                writer.write(csvCell(d.getFixStatus()));
                writer.write(',');
                writer.write(csvCell(d.getCreatedAt() != null ? d.getCreatedAt().format(CSV_DT_FMT) : ""));
                writer.newLine();
                exportedRows++;
            }
            writer.flush();
            if (page.size() < 500) {
                break;
            }
        }
        writer.flush();

        auditLogService.recordSuccess(
                "VERIFY",
                "FULL_VERIFY_EXPORT",
                batch.getBatchNo() + " (run#" + runId + ")",
                batch.getProjectId(),
                String.format("导出全量精校差异 CSV: runId=%d, tableRunId=%s, 导出行数=%d",
                        runId, tableRunId != null ? String.valueOf(tableRunId) : "ALL", Long.valueOf(exportedRows)));
    }

    // =========================================================================
    // 4. Async Run Execution & Migration-Yield Coordination
    // =========================================================================

    private void executeFullVerifyRunAsync(
            final RunningFullVerifyHandle handle,
            final MigFullVerifyRun runEntity,
            final MigProject project,
            final MigDatasource srcDs,
            final MigDatasource tgtDs,
            final DbDialect srcDialect,
            final DbDialect tgtDialect,
            final FullVerifyConfig cfg,
            final List<TableRunRuntime> tableRuntimes) {
        final Map<String, Map<String, String>> projectDicts = dictService.loadProjectDicts(project.getId());
        final FullRowVerifyComparator.CompareOptions compareOptions = new FullRowVerifyComparator.CompareOptions(
                cfg.isIgnoreNonDeterministic(),
                cfg.getNumericTolerance(),
                cfg.isIgnoreTimestampTrailingZeros());

        try {
            int tableParallelism = Math.max(1, Math.min(cfg.getParallelTables(), tableRuntimes.size()));
            if (tableParallelism == 1) {
                for (TableRunRuntime tr : tableRuntimes) {
                    if (handle.cancelled.get()) {
                        markTableCancelled(tr);
                        continue;
                    }
                    executeSingleTableVerification(
                            handle, project, srcDs, tgtDs, srcDialect, tgtDialect,
                            cfg, compareOptions, projectDicts, tr);
                    flushRunProgressToDb(handle, runEntity, false);
                }
            } else {
                // Bounded table-level concurrency: each table coordinator runs on a lightweight daemon thread
                // while all shard/streaming tasks execute on fullRowVerifyExecutor (zero nested pool deadlock!).
                final AtomicInteger nextIndex = new AtomicInteger(0);
                List<Thread> tableThreads = new ArrayList<Thread>(tableParallelism);
                for (int w = 0; w < tableParallelism; w++) {
                    Thread t = new Thread(new Runnable() {
                        @Override
                        public void run() {
                            while (true) {
                                int idx = nextIndex.getAndIncrement();
                                if (idx >= tableRuntimes.size()) {
                                    break;
                                }
                                TableRunRuntime tr = tableRuntimes.get(idx);
                                if (handle.cancelled.get()) {
                                    markTableCancelled(tr);
                                    continue;
                                }
                                executeSingleTableVerification(
                                        handle, project, srcDs, tgtDs, srcDialect, tgtDialect,
                                        cfg, compareOptions, projectDicts, tr);
                                flushRunProgressToDb(handle, runEntity, false);
                            }
                        }
                    }, "full-verify-tbl-" + handle.runId + "-" + (w + 1));
                    t.setDaemon(true);
                    t.start();
                    tableThreads.add(t);
                }
                for (Thread t : tableThreads) {
                    try {
                        t.join();
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        handle.requestCancel();
                    }
                }
            }

            // Finalize run status
            int passed = 0;
            int diff = 0;
            int failed = 0;
            long totalSrc = 0L;
            long totalTgt = 0L;
            long totalChecked = 0L;
            long totalDiff = 0L;
            for (TableRunRuntime tr : tableRuntimes) {
                totalSrc += tr.sourceRows.get();
                totalTgt += tr.targetRows.get();
                totalChecked += tr.checkedRows.get();
                totalDiff += tr.getTotalDiffRows();
                String st = tr.status;
                if (STATUS_PASSED.equals(st)) passed++;
                else if (STATUS_DIFF.equals(st)) diff++;
                else if (STATUS_FAILED.equals(st)) failed++;
            }

            String finalStatus;
            if (handle.cancelled.get()) {
                finalStatus = STATUS_CANCELLED;
            } else if (failed > 0) {
                finalStatus = STATUS_FAILED;
            } else if (diff > 0) {
                finalStatus = STATUS_DIFF;
            } else {
                finalStatus = STATUS_PASSED;
            }

            handle.status = finalStatus;
            handle.pauseReason = null;
            handle.checkedRows.set(totalChecked);
            handle.diffRows.set(totalDiff);

            LocalDateTime endTime = LocalDateTime.now();
            runEntity.setStatus(finalStatus);
            runEntity.setPauseReason(null);
            runEntity.setPauseCount(handle.pauseCount.get());
            runEntity.setPausedDurationMs(handle.getEffectivePausedMs());
            runEntity.setTableDone(handle.tableDone.get());
            runEntity.setTablePassed(passed);
            runEntity.setTableDiff(diff);
            runEntity.setTableFailed(failed);
            runEntity.setTotalSourceRows(totalSrc);
            runEntity.setTotalTargetRows(totalTgt);
            runEntity.setCheckedRows(totalChecked);
            runEntity.setDiffRows(totalDiff);
            runEntity.setEndTime(endTime);
            runMapper.updateById(runEntity);
        } catch (Throwable t) {
            log.error("Full verify run#{} failed unexpectedly: {}", handle.runId, t.getMessage(), t);
            handle.status = STATUS_FAILED;
            handle.pauseReason = null;
            LocalDateTime failTime = LocalDateTime.now();
            String errMsg = truncate(t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName(), 2000);
            runEntity.setStatus(STATUS_FAILED);
            runEntity.setPauseReason(null);
            runEntity.setErrorMsg(errMsg);
            runEntity.setEndTime(failTime);
            try {
                runMapper.updateById(runEntity);
            } catch (Exception ignored) {
            }
            try {
                for (TableRunRuntime tr : tableRuntimes) {
                    if (STATUS_PENDING.equals(tr.status) || STATUS_RUNNING.equals(tr.status)
                            || STATUS_PAUSED_FOR_MIGRATION.equals(tr.status)) {
                        tr.status = STATUS_FAILED;
                    }
                }
                tableMapper.update(null,
                        new LambdaUpdateWrapper<MigFullVerifyTable>()
                                .eq(MigFullVerifyTable::getRunId, handle.runId)
                                .in(MigFullVerifyTable::getStatus,
                                        Arrays.asList(STATUS_PENDING, STATUS_RUNNING, STATUS_PAUSED_FOR_MIGRATION))
                                .set(MigFullVerifyTable::getStatus, STATUS_FAILED)
                                .set(MigFullVerifyTable::getErrorMsg, errMsg)
                                .set(MigFullVerifyTable::getEndTime, failTime));
            } catch (Exception ignored) {
            }
        } finally {
            activeRun.compareAndSet(handle, null);
            invalidateOverviewCache();
        }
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

    private void executeSingleTableVerification(
            RunningFullVerifyHandle handle,
            MigProject project,
            MigDatasource srcDs,
            MigDatasource tgtDs,
            DbDialect srcDialect,
            DbDialect tgtDialect,
            FullVerifyConfig cfg,
            FullRowVerifyComparator.CompareOptions compareOptions,
            Map<String, Map<String, String>> projectDicts,
            TableRunRuntime tr) {
        long startNs = System.nanoTime();
        LocalDateTime startDt = LocalDateTime.now();
        tr.status = STATUS_RUNNING;
        tr.entity.setStatus(STATUS_RUNNING);
        tr.entity.setStartTime(startDt);
        tableMapper.updateById(tr.entity);

        try {
            // Check migration yield before starting table
            checkCancelOrYield(handle, tr);

            String strategy = tr.context.strategy;
            if (STRATEGY_SORT_MERGE_PK.equals(strategy)) {
                verifySortMergeSinglePk(handle, project, srcDs, tgtDs, srcDialect, tgtDialect, cfg, compareOptions, projectDicts, tr);
            } else if (STRATEGY_SORT_MERGE_COMPOSITE_PK.equals(strategy)) {
                verifySortMergeCompositePk(handle, project, srcDs, tgtDs, srcDialect, tgtDialect, cfg, compareOptions, projectDicts, tr);
            } else if (STRATEGY_IDMAP_LOOKUP.equals(strategy)) {
                verifyIdMapLookup(handle, project, srcDs, tgtDs, srcDialect, tgtDialect, cfg, compareOptions, projectDicts, tr);
            } else {
                verifyMultisetHash(handle, project, srcDs, tgtDs, srcDialect, tgtDialect, cfg, compareOptions, projectDicts, tr);
            }

            if (handle.cancelled.get()) {
                markTableCancelled(tr);
            } else {
                long totalDiffs = tr.getTotalDiffRows();
                String tableStatus = (totalDiffs == 0L) ? STATUS_PASSED : STATUS_DIFF;
                tr.status = tableStatus;
                tr.entity.setStatus(tableStatus);
                tr.entity.setShardTotal(tr.shardTotal.get());
                tr.entity.setShardDone(tr.shardDone.get());
                tr.entity.setSourceRows(tr.sourceRows.get());
                tr.entity.setTargetRows(tr.targetRows.get());
                tr.entity.setCheckedRows(tr.checkedRows.get());
                tr.entity.setMissingRows(tr.missingRows.get());
                tr.entity.setExtraRows(tr.extraRows.get());
                tr.entity.setMismatchRows(tr.mismatchRows.get());
                tr.entity.setStoredDiffCount(tr.storedDiffCount.get());
                tr.entity.setElapsedMs(elapsedMs(startNs));
                tr.entity.setEndTime(LocalDateTime.now());
                tableMapper.updateById(tr.entity);
            }
        } catch (CancelledException ce) {
            markTableCancelled(tr);
        } catch (Throwable ex) {
            log.warn("Full verify table [{}] failed: {}", tr.entity.getTargetTable(), ex.getMessage(), ex);
            tr.status = STATUS_FAILED;
            tr.entity.setStatus(STATUS_FAILED);
            tr.entity.setErrorMsg(truncate(ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName(), 2000));
            tr.entity.setSourceRows(tr.sourceRows.get());
            tr.entity.setTargetRows(tr.targetRows.get());
            tr.entity.setCheckedRows(tr.checkedRows.get());
            tr.entity.setMissingRows(tr.missingRows.get());
            tr.entity.setExtraRows(tr.extraRows.get());
            tr.entity.setMismatchRows(tr.mismatchRows.get());
            tr.entity.setStoredDiffCount(tr.storedDiffCount.get());
            tr.entity.setElapsedMs(elapsedMs(startNs));
            tr.entity.setEndTime(LocalDateTime.now());
            tableMapper.updateById(tr.entity);
        } finally {
            handle.tableDone.incrementAndGet();
        }
    }

    private void markTableCancelled(TableRunRuntime tr) {
        tr.status = STATUS_CANCELLED;
        tr.entity.setStatus(STATUS_CANCELLED);
        tr.entity.setSourceRows(tr.sourceRows.get());
        tr.entity.setTargetRows(tr.targetRows.get());
        tr.entity.setCheckedRows(tr.checkedRows.get());
        tr.entity.setMissingRows(tr.missingRows.get());
        tr.entity.setExtraRows(tr.extraRows.get());
        tr.entity.setMismatchRows(tr.mismatchRows.get());
        tr.entity.setStoredDiffCount(tr.storedDiffCount.get());
        tr.entity.setEndTime(LocalDateTime.now());
        tableMapper.updateById(tr.entity);
    }

    private void checkCancelOrYield(RunningFullVerifyHandle handle, TableRunRuntime tr) {
        if (handle.cancelled.get()) {
            throw new CancelledException();
        }
        int activeMigrations = batchOrchestrator.getActiveBatchCount();
        if (activeMigrations > 0) {
            if (YIELD_PAUSE.equalsIgnoreCase(handle.yieldOnMigration)) {
                awaitMigrationClear(handle, tr);
            } else if (YIELD_THROTTLE.equalsIgnoreCase(handle.yieldOnMigration)) {
                handle.shardGate.setLimit(Math.min(2, handle.normalMaxShards));
            }
        } else if (YIELD_THROTTLE.equalsIgnoreCase(handle.yieldOnMigration)) {
            handle.shardGate.setLimit(handle.normalMaxShards);
        }
    }

    /**
     * 游标循环内检查：PAUSE 模式下抛出 YieldForMigrationException 立即释放 DB 连接，由外层循环等待迁移结束后断点续跑。
     */
    private void checkInCursorCancelOrYield(RunningFullVerifyHandle handle) {
        if (handle.cancelled.get()) {
            throw new CancelledException();
        }
        int activeMigrations = batchOrchestrator.getActiveBatchCount();
        if (activeMigrations > 0) {
            if (YIELD_PAUSE.equalsIgnoreCase(handle.yieldOnMigration)) {
                throw new YieldForMigrationException();
            }
            if (YIELD_THROTTLE.equalsIgnoreCase(handle.yieldOnMigration)) {
                handle.shardGate.setLimit(Math.min(2, handle.normalMaxShards));
            }
        } else if (YIELD_THROTTLE.equalsIgnoreCase(handle.yieldOnMigration)) {
            handle.shardGate.setLimit(handle.normalMaxShards);
        }
    }

    /**
     * 迁移优先自动暂停让路等待器（此时调用线程已释放所有数据库连接与分片许可，零 DB 占用）。
     */
    private void awaitMigrationClear(RunningFullVerifyHandle handle, TableRunRuntime tr) {
        while (!handle.cancelled.get() && batchOrchestrator.getActiveBatchCount() > 0) {
            synchronized (handle.pauseLock) {
                if (handle.cancelled.get()) {
                    break;
                }
                if (!handle.pauseActive && batchOrchestrator.getActiveBatchCount() > 0) {
                    handle.pauseActive = true;
                    handle.pauseStartedAtMs = System.currentTimeMillis();
                    handle.pauseCount.incrementAndGet();
                    handle.status = STATUS_PAUSED_FOR_MIGRATION;
                    handle.pauseReason = buildPauseReason();
                    persistPauseStateToDb(handle, true);
                    log.info("Full verify run#{} paused for active migration: {}", handle.runId, handle.pauseReason);
                }
            }
            if (tr != null && STATUS_RUNNING.equals(tr.status)) {
                tr.status = STATUS_PAUSED_FOR_MIGRATION;
                tableMapper.update(null,
                        new LambdaUpdateWrapper<MigFullVerifyTable>()
                                .eq(MigFullVerifyTable::getId, tr.entity.getId())
                                .set(MigFullVerifyTable::getStatus, STATUS_PAUSED_FOR_MIGRATION));
            }
            synchronized (handle.pauseLock) {
                if (handle.cancelled.get() || batchOrchestrator.getActiveBatchCount() <= 0) {
                    break;
                }
                try {
                    handle.pauseLock.wait(pausePollIntervalMs);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    if (handle.cancelled.get()) {
                        throw new CancelledException();
                    }
                }
            }
        }

        if (handle.cancelled.get()) {
            synchronized (handle.pauseLock) {
                if (handle.pauseActive) {
                    long dur = Math.max(0L, System.currentTimeMillis() - handle.pauseStartedAtMs);
                    handle.pausedDurationMs.addAndGet(dur);
                    handle.pauseActive = false;
                    handle.pauseStartedAtMs = 0L;
                }
            }
            throw new CancelledException();
        }

        synchronized (handle.pauseLock) {
            if (handle.pauseActive) {
                long dur = Math.max(0L, System.currentTimeMillis() - handle.pauseStartedAtMs);
                handle.pausedDurationMs.addAndGet(dur);
                handle.pauseActive = false;
                handle.pauseStartedAtMs = 0L;
                handle.status = STATUS_RUNNING;
                handle.pauseReason = null;
                persistPauseStateToDb(handle, false);
                log.info("Full verify run#{} resumed automatically after {}ms migration yield",
                        handle.runId, Long.valueOf(dur));
            }
        }
        if (tr != null && STATUS_PAUSED_FOR_MIGRATION.equals(tr.status)) {
            tr.status = STATUS_RUNNING;
            tableMapper.update(null,
                    new LambdaUpdateWrapper<MigFullVerifyTable>()
                            .eq(MigFullVerifyTable::getId, tr.entity.getId())
                            .set(MigFullVerifyTable::getStatus, STATUS_RUNNING));
        }
    }

    private String buildPauseReason() {
        List<String> batchNos = batchOrchestrator.getActiveBatchNumbers();
        String joined = (batchNos != null && !batchNos.isEmpty())
                ? joinStrings(batchNos, ", ")
                : "运行中迁移任务";
        return "检测到迁移批次 [" + joined + "] 正在运行，已自动暂停让路并释放数据库连接，迁移完成后自动续跑";
    }

    private void persistPauseStateToDb(RunningFullVerifyHandle handle, boolean paused) {
        try {
            runMapper.update(null,
                    new LambdaUpdateWrapper<MigFullVerifyRun>()
                            .eq(MigFullVerifyRun::getId, handle.runId)
                            .set(MigFullVerifyRun::getStatus, paused ? STATUS_PAUSED_FOR_MIGRATION : STATUS_RUNNING)
                            .set(MigFullVerifyRun::getPauseReason, paused ? handle.pauseReason : null)
                            .set(MigFullVerifyRun::getPauseCount, Integer.valueOf(handle.pauseCount.get()))
                            .set(MigFullVerifyRun::getPausedDurationMs, Long.valueOf(handle.getEffectivePausedMs()))
                            .set(MigFullVerifyRun::getCheckedRows, Long.valueOf(handle.checkedRows.get()))
                            .set(MigFullVerifyRun::getDiffRows, Long.valueOf(handle.diffRows.get())));
            String fromStatus = paused ? STATUS_RUNNING : STATUS_PAUSED_FOR_MIGRATION;
            String toStatus = paused ? STATUS_PAUSED_FOR_MIGRATION : STATUS_RUNNING;
            for (TableRunRuntime tr : handle.tableRuntimes.values()) {
                if (fromStatus.equals(tr.status)) {
                    tr.status = toStatus;
                    tableMapper.update(null,
                            new LambdaUpdateWrapper<MigFullVerifyTable>()
                                    .eq(MigFullVerifyTable::getId, tr.entity.getId())
                                    .set(MigFullVerifyTable::getStatus, toStatus));
                }
            }
        } catch (Exception ex) {
            log.debug("Persist pause state note: {}", ex.getMessage());
        }
    }

    private void flushRunProgressToDb(RunningFullVerifyHandle handle, MigFullVerifyRun runEntity, boolean throttled) {
        long now = System.currentTimeMillis();
        if (throttled) {
            long last = handle.lastDbFlushMs.get();
            if (now - last < PROGRESS_FLUSH_INTERVAL_MS) {
                return;
            }
            if (!handle.lastDbFlushMs.compareAndSet(last, now)) {
                return;
            }
        } else {
            handle.lastDbFlushMs.set(now);
        }
        try {
            runMapper.update(null,
                    new LambdaUpdateWrapper<MigFullVerifyRun>()
                            .eq(MigFullVerifyRun::getId, handle.runId)
                            .set(MigFullVerifyRun::getTableDone, Integer.valueOf(handle.tableDone.get()))
                            .set(MigFullVerifyRun::getCheckedRows, Long.valueOf(handle.checkedRows.get()))
                            .set(MigFullVerifyRun::getDiffRows, Long.valueOf(handle.diffRows.get()))
                            .set(MigFullVerifyRun::getPauseCount, Integer.valueOf(handle.pauseCount.get()))
                            .set(MigFullVerifyRun::getPausedDurationMs, Long.valueOf(handle.getEffectivePausedMs())));
        } catch (Exception ignored) {
        }
    }

    private void flushTableProgressIfDue(RunningFullVerifyHandle handle, TableRunRuntime tr) {
        long now = System.currentTimeMillis();
        long last = tr.lastDbFlushMs.get();
        if (now - last < PROGRESS_FLUSH_INTERVAL_MS) {
            return;
        }
        if (!tr.lastDbFlushMs.compareAndSet(last, now)) {
            return;
        }
        try {
            tableMapper.update(null,
                    new LambdaUpdateWrapper<MigFullVerifyTable>()
                            .eq(MigFullVerifyTable::getId, tr.entity.getId())
                            .set(MigFullVerifyTable::getShardDone, Integer.valueOf(tr.shardDone.get()))
                            .set(MigFullVerifyTable::getCheckedRows, Long.valueOf(tr.checkedRows.get()))
                            .set(MigFullVerifyTable::getMissingRows, Long.valueOf(tr.missingRows.get()))
                            .set(MigFullVerifyTable::getExtraRows, Long.valueOf(tr.extraRows.get()))
                            .set(MigFullVerifyTable::getMismatchRows, Long.valueOf(tr.mismatchRows.get()))
                            .set(MigFullVerifyTable::getStoredDiffCount, Integer.valueOf(tr.storedDiffCount.get())));
        } catch (Exception ignored) {
        }
    }

    // =========================================================================
    // 5. Strategy 1: SORT_MERGE_PK (Single-PK Sharded Streaming Merge)
    // =========================================================================

    private void verifySortMergeSinglePk(
            final RunningFullVerifyHandle handle,
            final MigProject project,
            final MigDatasource srcDs,
            final MigDatasource tgtDs,
            final DbDialect srcDialect,
            final DbDialect tgtDialect,
            final FullVerifyConfig cfg,
            final FullRowVerifyComparator.CompareOptions compareOptions,
            final Map<String, Map<String, String>> projectDicts,
            final TableRunRuntime tr) throws Exception {
        final CandidateContext cc = tr.context;
        final String srcPkAlias = cc.srcPkAliases.get(0);
        final String tgtPkCol = cc.tgtPkCols.get(0);
        final boolean pkNumeric = cc.pkNumericFlags[0];

        // Step 1: Probe bounds & counts (releases connections immediately before shard phase)
        BoundsInfo srcBounds;
        BoundsInfo tgtBounds;
        List<PkShardState> shards;
        while (true) {
            checkCancelOrYield(handle, tr);
            handle.shardGate.acquire(handle.cancelled);
            try (Connection srcConn = dsManager.getConnection(srcDs);
                 Connection tgtConn = dsManager.getConnection(tgtDs)) {
                srcBounds = querySinglePkBounds(srcConn, srcDialect,
                        "(" + cc.compiledSource.getSql() + "\n) v_src", srcPkAlias, pkNumeric, handle);
                tgtBounds = querySinglePkBounds(tgtConn, tgtDialect,
                        cc.qualifiedTgt, tgtPkCol, pkNumeric, handle);

                tr.sourceRows.set(srcBounds.count);
                tr.targetRows.set(tgtBounds.count);
                adjustEstimatedRows(handle, cc.estimatedRows, Math.max(srcBounds.count, tgtBounds.count));

                if (srcBounds.count == 0L && tgtBounds.count == 0L) {
                    tr.shardTotal.set(1);
                    tr.shardDone.set(1);
                    return;
                }

                int desiredShards = (Math.max(srcBounds.count, tgtBounds.count) < 100L)
                        ? 1 : cfg.getShardsPerTable();
                shards = buildSinglePkShards(srcConn, tgtConn, srcDialect, tgtDialect, cc, srcBounds, tgtBounds, desiredShards, handle);
                break;
            } catch (YieldForMigrationException yfe) {
                // connections already closed; loop will pause and retry
            } finally {
                handle.shardGate.release();
            }
        }

        tr.shardTotal.set(shards.size());
        tableMapper.update(null,
                new LambdaUpdateWrapper<MigFullVerifyTable>()
                        .eq(MigFullVerifyTable::getId, tr.entity.getId())
                        .set(MigFullVerifyTable::getShardTotal, Integer.valueOf(shards.size()))
                        .set(MigFullVerifyTable::getSourceRows, Long.valueOf(tr.sourceRows.get()))
                        .set(MigFullVerifyTable::getTargetRows, Long.valueOf(tr.targetRows.get())));

        final TableCompareMeta cmpMeta = buildTableCompareMeta(cc, tgtDialect, tr.skippedCols, compareOptions);
        final List<PkShardState> finalShards = shards;
        final String tSchema = resolveSchema(cc.targetSpec.getSchema(), project.getTargetSchema());

        batchOrchestrator.withProjectIdMapIfExists(project.getId(), new Function<IdMapStore, Void>() {
            @Override
            public Void apply(final IdMapStore idMapStore) {
                TargetLookupCache sharedTgtLookup = null;
                TargetLookupCache sharedSrcLookup = null;
                try {
                    if (!cmpMeta.pureDirect) {
                        sharedTgtLookup = new TargetLookupCache(dsManager, tgtDs, tgtDialect, tSchema, "targetSql/targetRow");
                        sharedSrcLookup = new TargetLookupCache(dsManager, srcDs, srcDialect, project.getSourceSchema(), "sourceSql/sourceRow");
                    }
                    final TargetLookupCache finalTgtLookup = sharedTgtLookup;
                    final TargetLookupCache finalSrcLookup = sharedSrcLookup;

                    if (finalShards.size() == 1 || cfg.getShardsPerTable() <= 1) {
                        for (PkShardState shard : finalShards) {
                            runSinglePkShardWithYieldResume(
                                    handle, project, srcDs, tgtDs, srcDialect, tgtDialect,
                                    cfg, compareOptions, projectDicts, idMapStore,
                                    finalTgtLookup, finalSrcLookup, tr, cmpMeta, shard);
                            tr.shardDone.incrementAndGet();
                        }
                    } else {
                        List<Future<Void>> futures = new ArrayList<Future<Void>>(finalShards.size());
                        for (final PkShardState shard : finalShards) {
                            futures.add(verifyExecutor.submit(new Callable<Void>() {
                                @Override
                                public Void call() throws Exception {
                                    runSinglePkShardWithYieldResume(
                                            handle, project, srcDs, tgtDs, srcDialect, tgtDialect,
                                            cfg, compareOptions, projectDicts, idMapStore,
                                            finalTgtLookup, finalSrcLookup, tr, cmpMeta, shard);
                                    tr.shardDone.incrementAndGet();
                                    return null;
                                }
                            }));
                        }
                        Throwable firstErr = null;
                        for (Future<Void> f : futures) {
                            try {
                                f.get();
                            } catch (Exception ex) {
                                Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
                                if (firstErr == null) {
                                    firstErr = cause;
                                }
                            }
                        }
                        if (firstErr != null) {
                            if (firstErr instanceof CancelledException) {
                                throw (CancelledException) firstErr;
                            }
                            if (firstErr instanceof RuntimeException) {
                                throw (RuntimeException) firstErr;
                            }
                            throw new RuntimeException(firstErr);
                        }
                    }
                    return null;
                } catch (RuntimeException re) {
                    throw re;
                } catch (Exception ex) {
                    throw new RuntimeException(ex);
                } finally {
                    closeQuietly(sharedTgtLookup);
                    closeQuietly(sharedSrcLookup);
                }
            }
        });
    }

    private void runSinglePkShardWithYieldResume(
            RunningFullVerifyHandle handle,
            MigProject project,
            MigDatasource srcDs,
            MigDatasource tgtDs,
            DbDialect srcDialect,
            DbDialect tgtDialect,
            FullVerifyConfig cfg,
            FullRowVerifyComparator.CompareOptions compareOptions,
            Map<String, Map<String, String>> projectDicts,
            IdMapStore idMapStore,
            TargetLookupCache sharedTgtLookup,
            TargetLookupCache sharedSrcLookup,
            TableRunRuntime tr,
            TableCompareMeta cmpMeta,
            PkShardState shard) throws Exception {
        while (!shard.completed) {
            checkCancelOrYield(handle, tr);
            handle.shardGate.acquire(handle.cancelled);
            try {
                executeSinglePkShardPass(
                        handle, project, srcDs, tgtDs, srcDialect, tgtDialect,
                        cfg, compareOptions, projectDicts, idMapStore,
                        sharedTgtLookup, sharedSrcLookup, tr, cmpMeta, shard);
                shard.completed = true;
            } catch (YieldForMigrationException yfe) {
                // DB connections & statements are already closed inside executeSinglePkShardPass!
                // Release shardGate in finally, then next iteration calls checkCancelOrYield -> awaitMigrationClear!
            } finally {
                handle.shardGate.release();
            }
        }
    }

    private void executeSinglePkShardPass(
            RunningFullVerifyHandle handle,
            MigProject project,
            MigDatasource srcDs,
            MigDatasource tgtDs,
            DbDialect srcDialect,
            DbDialect tgtDialect,
            FullVerifyConfig cfg,
            FullRowVerifyComparator.CompareOptions compareOptions,
            Map<String, Map<String, String>> projectDicts,
            IdMapStore idMapStore,
            TargetLookupCache sharedTgtLookup,
            TargetLookupCache sharedSrcLookup,
            TableRunRuntime tr,
            TableCompareMeta cmpMeta,
            PkShardState shard) throws Exception {
        CandidateContext cc = tr.context;
        String srcPkAlias = cc.srcPkAliases.get(0);
        String tgtPkCol = cc.tgtPkCols.get(0);
        boolean pkNumeric = cc.pkNumericFlags[0];
        String qSrcPk = srcDialect.sqlQuoter().quoteIdentifier(srcPkAlias);
        String qTgtPk = tgtDialect.sqlQuoter().quoteIdentifier(tgtPkCol);
        String srcPkExpr = formatPkColExpr(qSrcPk, pkNumeric, srcDialect);
        String tgtPkExpr = formatPkColExpr(qTgtPk, pkNumeric, tgtDialect);

        // Effective lower bound: strictly after lastCheckedPk on resume!
        String effMin = shard.lastCheckedPk != null ? shard.lastCheckedPk : shard.minPk;
        boolean effMinInc = (shard.lastCheckedPk == null) && shard.minInclusive;
        String opLo = effMinInc ? " >= ? " : " > ? ";
        String opHi = shard.maxInclusive ? " <= ? " : " < ? ";

        String srcSql = "SELECT * FROM (" + cc.compiledSource.getSql() + "\n) v_src WHERE "
                + srcPkExpr + opLo + "AND " + srcPkExpr + opHi + "ORDER BY " + srcPkExpr + " ASC";
        String tgtSql = "SELECT " + cmpMeta.targetSelectColsSql + " FROM " + cc.qualifiedTgt + " WHERE "
                + tgtPkExpr + opLo + "AND " + tgtPkExpr + opHi + "ORDER BY " + tgtPkExpr + " ASC";

        List<MigFullVerifyDiff> diffBuffer = new ArrayList<MigFullVerifyDiff>(DIFF_FLUSH_BATCH_SIZE);
        boolean srcPrevAuto = true;
        boolean tgtPrevAuto = true;
        boolean normalExit = false;

        try (Connection srcConn = dsManager.getConnection(srcDs);
             Connection tgtConn = dsManager.getConnection(tgtDs)) {
            srcPrevAuto = prepareStreamingConnection(srcConn, srcDialect);
            tgtPrevAuto = prepareStreamingConnection(tgtConn, tgtDialect);

            PreparedStatement srcPs = null;
            PreparedStatement tgtPs = null;
            ResultSet srcRs = null;
            ResultSet tgtRs = null;
            try {
                srcPs = srcConn.prepareStatement(srcSql, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY);
                tgtPs = tgtConn.prepareStatement(tgtSql, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY);
                configureStreamingStatement(srcPs, srcDialect, handle);
                configureStreamingStatement(tgtPs, tgtDialect, handle);

                bindJdbcParam(srcPs, 1, parsePkParam(effMin, pkNumeric, cc.srcPkColMetas.get(0)));
                bindJdbcParam(srcPs, 2, parsePkParam(shard.maxPk, pkNumeric, cc.srcPkColMetas.get(0)));
                bindJdbcParam(tgtPs, 1, parsePkParam(effMin, pkNumeric, cc.tgtPkColMetas.get(0)));
                bindJdbcParam(tgtPs, 2, parsePkParam(shard.maxPk, pkNumeric, cc.tgtPkColMetas.get(0)));

                srcRs = srcPs.executeQuery();
                tgtRs = tgtPs.executeQuery();

                RowSchema srcSchema = buildRowSchemaFromResultSet(cc.compiledSource, srcRs.getMetaData());
                int srcPkIdx = resolvePkIndex(srcSchema, srcPkAlias);
                int[] directSrcIndices = cmpMeta.pureDirect ? resolveDirectSourceIndices(srcSchema, cmpMeta) : null;
                Object[] expectedBuf = cmpMeta.pureDirect ? new Object[cmpMeta.colCount] : null;
                Object[] curTgtBuf = new Object[cmpMeta.colCount];

                // Prepare TransformEngine only when table has non-direct columns (EXPR/DICT/TRANSFORM/CONST/defaultVal)
                TransformEngine.PreparedTransformPlan plan = null;
                TransformEngine.TransformContext tCtx = null;
                Map<String, List<ColumnMeta>> targetColMetas = null;
                MappingJobDsl verifyDsl = null;
                String targetKey = cc.targetSpec.getTargetId() != null ? cc.targetSpec.getTargetId() : cc.targetSpec.getTable();
                if (!cmpMeta.pureDirect) {
                    String tSchema = resolveSchema(cc.targetSpec.getSchema(), project.getTargetSchema());
                    targetColMetas = buildTargetColMetasMap(cc, tSchema, tgtDs.getId());
                    verifyDsl = buildReadOnlyVerifyDsl(cc.dsl, null, null);
                    plan = transformEngine.preparePlan(srcSchema, verifyDsl, targetColMetas, false);
                    SequenceBlockAllocator seqAlloc = new SequenceBlockAllocator();
                    tCtx = new TransformEngine.TransformContext(
                            seqAlloc.newShardSequenceView(), projectDicts, idMapStore, sharedTgtLookup, sharedSrcLookup);
                }

                boolean hasSrc = srcRs.next();
                boolean hasTgt = tgtRs.next();
                RowData curSrcRow = hasSrc ? readRowData(srcRs, srcSchema) : null;
                String curSrcPk = (curSrcRow != null && srcPkIdx >= 0)
                        ? FullRowVerifyComparator.formatPkValue(curSrcRow.get(srcPkIdx), pkNumeric) : null;
                Object[] curTgtVals = hasTgt ? readTargetRowValuesInto(tgtRs, curTgtBuf) : null;
                String curTgtPk = (curTgtVals != null)
                        ? FullRowVerifyComparator.formatPkValue(curTgtVals[cmpMeta.pkColIndices[0]], pkNumeric) : null;

                long loopRows = 0L;
                while (hasSrc || hasTgt) {
                    if ((++loopRows % CHECK_YIELD_EVERY_ROWS) == 0L) {
                        flushDiffBuffer(diffBuffer);
                        flushTableProgressIfDue(handle, tr);
                        checkInCursorCancelOrYield(handle);
                    }

                    int cmp;
                    if (!hasSrc) {
                        cmp = 1; // target has extra row
                    } else if (!hasTgt) {
                        cmp = -1; // target missing row
                    } else {
                        cmp = FullRowVerifyComparator.compareSinglePk(curSrcPk, curTgtPk, pkNumeric);
                    }

                    if (cmp == 0) {
                        Object[] expectedVals;
                        String transformErr = null;
                        try {
                            expectedVals = computeExpectedTargetValues(
                                    curSrcRow, srcSchema, cmpMeta, directSrcIndices, expectedBuf,
                                    verifyDsl, targetColMetas, tgtDialect, tCtx, plan, targetKey);
                        } catch (Exception tex) {
                            expectedVals = null;
                            transformErr = tex.getMessage();
                        }
                        if (transformErr != null) {
                            List<FullRowVerifyComparator.FieldDiff> errDiff = Collections.singletonList(
                                    new FullRowVerifyComparator.FieldDiff("_TRANSFORM_ERROR", transformErr, "目标行已存在", "TRANSFORM"));
                            recordDiffRow(handle, tr, cfg, curSrcPk, DIFF_MISMATCH, errDiff, diffBuffer);
                            tr.mismatchRows.incrementAndGet();
                            handle.diffRows.incrementAndGet();
                        } else if (expectedVals == null) {
                            // Route condition filtered out this row, so target shouldn't have it
                            recordDiffRow(handle, tr, cfg, curTgtPk, DIFF_EXTRA,
                                    Collections.<FullRowVerifyComparator.FieldDiff>emptyList(), diffBuffer);
                            tr.extraRows.incrementAndGet();
                            handle.diffRows.incrementAndGet();
                        } else {
                            List<FullRowVerifyComparator.FieldDiff> diffs = FullRowVerifyComparator.compareRowFields(
                                    expectedVals, curTgtVals, cmpMeta.colNames, cmpMeta.mappingModes,
                                    cmpMeta.skipFlags, compareOptions);
                            if (!diffs.isEmpty()) {
                                recordDiffRow(handle, tr, cfg, curSrcPk, DIFF_MISMATCH, diffs, diffBuffer);
                                tr.mismatchRows.incrementAndGet();
                                handle.diffRows.incrementAndGet();
                            }
                        }
                        shard.lastCheckedPk = curSrcPk;
                        tr.checkedRows.incrementAndGet();
                        handle.checkedRows.incrementAndGet();

                        hasSrc = srcRs.next();
                        curSrcRow = hasSrc ? readRowData(srcRs, srcSchema) : null;
                        curSrcPk = (curSrcRow != null && srcPkIdx >= 0)
                                ? FullRowVerifyComparator.formatPkValue(curSrcRow.get(srcPkIdx), pkNumeric) : null;
                        hasTgt = tgtRs.next();
                        curTgtVals = hasTgt ? readTargetRowValuesInto(tgtRs, curTgtBuf) : null;
                        curTgtPk = (curTgtVals != null)
                                ? FullRowVerifyComparator.formatPkValue(curTgtVals[cmpMeta.pkColIndices[0]], pkNumeric) : null;
                    } else if (cmp < 0) {
                        Object[] expectedVals = null;
                        String transformErr = null;
                        try {
                            expectedVals = computeExpectedTargetValues(
                                    curSrcRow, srcSchema, cmpMeta, directSrcIndices, expectedBuf,
                                    verifyDsl, targetColMetas, tgtDialect, tCtx, plan, targetKey);
                        } catch (Exception tex) {
                            transformErr = tex.getMessage();
                        }
                        if (transformErr != null) {
                            List<FullRowVerifyComparator.FieldDiff> errDiff = Collections.singletonList(
                                    new FullRowVerifyComparator.FieldDiff("_TRANSFORM_ERROR", transformErr, null, "TRANSFORM"));
                            recordDiffRow(handle, tr, cfg, curSrcPk, DIFF_MISSING, errDiff, diffBuffer);
                            tr.missingRows.incrementAndGet();
                            handle.diffRows.incrementAndGet();
                        } else if (expectedVals != null) {
                            recordDiffRow(handle, tr, cfg, curSrcPk, DIFF_MISSING,
                                    Collections.<FullRowVerifyComparator.FieldDiff>emptyList(), diffBuffer);
                            tr.missingRows.incrementAndGet();
                            handle.diffRows.incrementAndGet();
                        }
                        shard.lastCheckedPk = curSrcPk;
                        tr.checkedRows.incrementAndGet();
                        handle.checkedRows.incrementAndGet();

                        hasSrc = srcRs.next();
                        curSrcRow = hasSrc ? readRowData(srcRs, srcSchema) : null;
                        curSrcPk = (curSrcRow != null && srcPkIdx >= 0)
                                ? FullRowVerifyComparator.formatPkValue(curSrcRow.get(srcPkIdx), pkNumeric) : null;
                    } else {
                        recordDiffRow(handle, tr, cfg, curTgtPk, DIFF_EXTRA,
                                Collections.<FullRowVerifyComparator.FieldDiff>emptyList(), diffBuffer);
                        tr.extraRows.incrementAndGet();
                        handle.diffRows.incrementAndGet();
                        shard.lastCheckedPk = curTgtPk;
                        tr.checkedRows.incrementAndGet();
                        handle.checkedRows.incrementAndGet();

                        hasTgt = tgtRs.next();
                        curTgtVals = hasTgt ? readTargetRowValuesInto(tgtRs, curTgtBuf) : null;
                        curTgtPk = (curTgtVals != null)
                                ? FullRowVerifyComparator.formatPkValue(curTgtVals[cmpMeta.pkColIndices[0]], pkNumeric) : null;
                    }
                }
                flushDiffBuffer(diffBuffer);
                normalExit = true;
            } finally {
                flushDiffBuffer(diffBuffer);
                closeQuietly(srcRs);
                closeQuietly(tgtRs);
                unregisterAndClose(handle, srcPs);
                unregisterAndClose(handle, tgtPs);
                restoreAutoCommit(srcConn, srcPrevAuto, normalExit);
                restoreAutoCommit(tgtConn, tgtPrevAuto, normalExit);
            }
        }
    }

    // =========================================================================
    // 6. Strategy 2: SORT_MERGE_COMPOSITE_PK (Composite-PK Streaming Merge)
    // =========================================================================

    private void verifySortMergeCompositePk(
            final RunningFullVerifyHandle handle,
            final MigProject project,
            final MigDatasource srcDs,
            final MigDatasource tgtDs,
            final DbDialect srcDialect,
            final DbDialect tgtDialect,
            final FullVerifyConfig cfg,
            final FullRowVerifyComparator.CompareOptions compareOptions,
            final Map<String, Map<String, String>> projectDicts,
            final TableRunRuntime tr) throws Exception {
        final CandidateContext cc = tr.context;

        // Count rows
        while (true) {
            checkCancelOrYield(handle, tr);
            handle.shardGate.acquire(handle.cancelled);
            try (Connection srcConn = dsManager.getConnection(srcDs);
                 Connection tgtConn = dsManager.getConnection(tgtDs)) {
                long srcCnt = queryTableCount(srcConn, "(" + cc.compiledSource.getSql() + "\n) v_src", handle);
                long tgtCnt = queryTableCount(tgtConn, cc.qualifiedTgt, handle);
                tr.sourceRows.set(srcCnt);
                tr.targetRows.set(tgtCnt);
                adjustEstimatedRows(handle, cc.estimatedRows, Math.max(srcCnt, tgtCnt));
                break;
            } catch (YieldForMigrationException yfe) {
                // retry after pause
            } finally {
                handle.shardGate.release();
            }
        }

        tr.shardTotal.set(1);
        tableMapper.update(null,
                new LambdaUpdateWrapper<MigFullVerifyTable>()
                        .eq(MigFullVerifyTable::getId, tr.entity.getId())
                        .set(MigFullVerifyTable::getShardTotal, Integer.valueOf(1))
                        .set(MigFullVerifyTable::getSourceRows, Long.valueOf(tr.sourceRows.get()))
                        .set(MigFullVerifyTable::getTargetRows, Long.valueOf(tr.targetRows.get())));

        if (tr.sourceRows.get() == 0L && tr.targetRows.get() == 0L) {
            tr.shardDone.set(1);
            return;
        }

        final TableCompareMeta cmpMeta = buildTableCompareMeta(cc, tgtDialect, tr.skippedCols, compareOptions);
        final CompositeResumeState resumeState = new CompositeResumeState();
        final String tSchema = resolveSchema(cc.targetSpec.getSchema(), project.getTargetSchema());

        batchOrchestrator.withProjectIdMapIfExists(project.getId(), new Function<IdMapStore, Void>() {
            @Override
            public Void apply(IdMapStore idMapStore) {
                TargetLookupCache sharedTgtLookup = null;
                TargetLookupCache sharedSrcLookup = null;
                try {
                    if (!cmpMeta.pureDirect) {
                        sharedTgtLookup = new TargetLookupCache(dsManager, tgtDs, tgtDialect, tSchema, "targetSql/targetRow");
                        sharedSrcLookup = new TargetLookupCache(dsManager, srcDs, srcDialect, project.getSourceSchema(), "sourceSql/sourceRow");
                    }
                    while (!resumeState.completed) {
                        checkCancelOrYield(handle, tr);
                        handle.shardGate.acquire(handle.cancelled);
                        try {
                            executeCompositePkPass(
                                    handle, project, srcDs, tgtDs, srcDialect, tgtDialect,
                                    cfg, compareOptions, projectDicts, idMapStore,
                                    sharedTgtLookup, sharedSrcLookup, tr, cmpMeta, resumeState);
                            resumeState.completed = true;
                        } catch (YieldForMigrationException yfe) {
                            // DB connections released; pause on next loop
                        } finally {
                            handle.shardGate.release();
                        }
                    }
                    tr.shardDone.set(1);
                    return null;
                } catch (RuntimeException re) {
                    throw re;
                } catch (Exception ex) {
                    throw new RuntimeException(ex);
                } finally {
                    closeQuietly(sharedTgtLookup);
                    closeQuietly(sharedSrcLookup);
                }
            }
        });
    }

    private void executeCompositePkPass(
            RunningFullVerifyHandle handle,
            MigProject project,
            MigDatasource srcDs,
            MigDatasource tgtDs,
            DbDialect srcDialect,
            DbDialect tgtDialect,
            FullVerifyConfig cfg,
            FullRowVerifyComparator.CompareOptions compareOptions,
            Map<String, Map<String, String>> projectDicts,
            IdMapStore idMapStore,
            TargetLookupCache sharedTgtLookup,
            TargetLookupCache sharedSrcLookup,
            TableRunRuntime tr,
            TableCompareMeta cmpMeta,
            CompositeResumeState resumeState) throws Exception {
        CandidateContext cc = tr.context;
        int pkCount = cc.tgtPkCols.size();
        List<String> srcPkExprs = new ArrayList<String>(pkCount);
        List<String> tgtPkExprs = new ArrayList<String>(pkCount);
        StringBuilder srcOrder = new StringBuilder();
        StringBuilder tgtOrder = new StringBuilder();
        for (int i = 0; i < pkCount; i++) {
            String qs = formatPkColExpr(
                    srcDialect.sqlQuoter().quoteIdentifier(cc.srcPkAliases.get(i)),
                    cc.pkNumericFlags[i], srcDialect);
            String qt = formatPkColExpr(
                    tgtDialect.sqlQuoter().quoteIdentifier(cc.tgtPkCols.get(i)),
                    cc.pkNumericFlags[i], tgtDialect);
            srcPkExprs.add(qs);
            tgtPkExprs.add(qt);
            if (i > 0) {
                srcOrder.append(", ");
                tgtOrder.append(", ");
            }
            srcOrder.append(qs).append(" ASC");
            tgtOrder.append(qt).append(" ASC");
        }

        List<Object> srcBind = new ArrayList<Object>();
        List<Object> tgtBind = new ArrayList<Object>();
        String srcWhere = "";
        String tgtWhere = "";
        if (resumeState.lastCheckedPkTuple != null) {
            srcWhere = " WHERE " + buildTupleGtPredicate(srcPkExprs, resumeState.lastCheckedPkTuple,
                    cc.pkNumericFlags, cc.srcPkColMetas, srcBind);
            tgtWhere = " WHERE " + buildTupleGtPredicate(tgtPkExprs, resumeState.lastCheckedPkTuple,
                    cc.pkNumericFlags, cc.tgtPkColMetas, tgtBind);
        }

        String srcSql = "SELECT * FROM (" + cc.compiledSource.getSql() + "\n) v_src" + srcWhere + " ORDER BY " + srcOrder;
        String tgtSql = "SELECT " + cmpMeta.targetSelectColsSql + " FROM " + cc.qualifiedTgt + tgtWhere + " ORDER BY " + tgtOrder;

        List<MigFullVerifyDiff> diffBuffer = new ArrayList<MigFullVerifyDiff>(DIFF_FLUSH_BATCH_SIZE);
        boolean srcPrevAuto = true;
        boolean tgtPrevAuto = true;
        boolean normalExit = false;

        try (Connection srcConn = dsManager.getConnection(srcDs);
             Connection tgtConn = dsManager.getConnection(tgtDs)) {
            srcPrevAuto = prepareStreamingConnection(srcConn, srcDialect);
            tgtPrevAuto = prepareStreamingConnection(tgtConn, tgtDialect);

            PreparedStatement srcPs = null;
            PreparedStatement tgtPs = null;
            ResultSet srcRs = null;
            ResultSet tgtRs = null;
            try {
                srcPs = srcConn.prepareStatement(srcSql, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY);
                tgtPs = tgtConn.prepareStatement(tgtSql, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY);
                configureStreamingStatement(srcPs, srcDialect, handle);
                configureStreamingStatement(tgtPs, tgtDialect, handle);
                for (int i = 0; i < srcBind.size(); i++) {
                    bindJdbcParam(srcPs, i + 1, srcBind.get(i));
                }
                for (int i = 0; i < tgtBind.size(); i++) {
                    bindJdbcParam(tgtPs, i + 1, tgtBind.get(i));
                }

                srcRs = srcPs.executeQuery();
                tgtRs = tgtPs.executeQuery();

                RowSchema srcSchema = buildRowSchemaFromResultSet(cc.compiledSource, srcRs.getMetaData());
                int[] srcPkIndices = new int[pkCount];
                for (int i = 0; i < pkCount; i++) {
                    srcPkIndices[i] = resolvePkIndex(srcSchema, cc.srcPkAliases.get(i));
                }
                int[] directSrcIndices = cmpMeta.pureDirect ? resolveDirectSourceIndices(srcSchema, cmpMeta) : null;
                Object[] expectedBuf = cmpMeta.pureDirect ? new Object[cmpMeta.colCount] : null;
                Object[] curTgtBuf = new Object[cmpMeta.colCount];

                TransformEngine.PreparedTransformPlan plan = null;
                TransformEngine.TransformContext tCtx = null;
                Map<String, List<ColumnMeta>> targetColMetas = null;
                MappingJobDsl verifyDsl = null;
                String targetKey = cc.targetSpec.getTargetId() != null ? cc.targetSpec.getTargetId() : cc.targetSpec.getTable();
                if (!cmpMeta.pureDirect) {
                    String tSchema = resolveSchema(cc.targetSpec.getSchema(), project.getTargetSchema());
                    targetColMetas = buildTargetColMetasMap(cc, tSchema, tgtDs.getId());
                    verifyDsl = buildReadOnlyVerifyDsl(cc.dsl, null, null);
                    plan = transformEngine.preparePlan(srcSchema, verifyDsl, targetColMetas, false);
                    SequenceBlockAllocator seqAlloc = new SequenceBlockAllocator();
                    tCtx = new TransformEngine.TransformContext(
                            seqAlloc.newShardSequenceView(), projectDicts, idMapStore, sharedTgtLookup, sharedSrcLookup);
                }

                boolean hasSrc = srcRs.next();
                boolean hasTgt = tgtRs.next();
                RowData curSrcRow = hasSrc ? readRowData(srcRs, srcSchema) : null;
                String[] curSrcTuple = hasSrc ? extractSourcePkTuple(curSrcRow, srcPkIndices, cc.pkNumericFlags) : null;
                Object[] curTgtVals = hasTgt ? readTargetRowValuesInto(tgtRs, curTgtBuf) : null;
                String[] curTgtTuple = hasTgt ? extractTargetPkTuple(curTgtVals, cmpMeta.pkColIndices, cc.pkNumericFlags) : null;

                long loopRows = 0L;
                while (hasSrc || hasTgt) {
                    if ((++loopRows % CHECK_YIELD_EVERY_ROWS) == 0L) {
                        flushDiffBuffer(diffBuffer);
                        flushTableProgressIfDue(handle, tr);
                        checkInCursorCancelOrYield(handle);
                    }

                    int cmp;
                    if (!hasSrc) {
                        cmp = 1;
                    } else if (!hasTgt) {
                        cmp = -1;
                    } else {
                        cmp = FullRowVerifyComparator.compareCompositePk(curSrcTuple, curTgtTuple, cc.pkNumericFlags);
                    }

                    if (cmp == 0) {
                        String pkLabel = FullRowVerifyComparator.formatCompositePk(curSrcTuple);
                        Object[] expectedVals = null;
                        String transformErr = null;
                        try {
                            expectedVals = computeExpectedTargetValues(
                                    curSrcRow, srcSchema, cmpMeta, directSrcIndices, expectedBuf,
                                    verifyDsl, targetColMetas, tgtDialect, tCtx, plan, targetKey);
                        } catch (Exception tex) {
                            transformErr = tex.getMessage();
                        }
                        if (transformErr != null) {
                            List<FullRowVerifyComparator.FieldDiff> errDiff = Collections.singletonList(
                                    new FullRowVerifyComparator.FieldDiff("_TRANSFORM_ERROR", transformErr, "目标行已存在", "TRANSFORM"));
                            recordDiffRow(handle, tr, cfg, pkLabel, DIFF_MISMATCH, errDiff, diffBuffer);
                            tr.mismatchRows.incrementAndGet();
                            handle.diffRows.incrementAndGet();
                        } else if (expectedVals == null) {
                            recordDiffRow(handle, tr, cfg, pkLabel, DIFF_EXTRA,
                                    Collections.<FullRowVerifyComparator.FieldDiff>emptyList(), diffBuffer);
                            tr.extraRows.incrementAndGet();
                            handle.diffRows.incrementAndGet();
                        } else {
                            List<FullRowVerifyComparator.FieldDiff> diffs = FullRowVerifyComparator.compareRowFields(
                                    expectedVals, curTgtVals, cmpMeta.colNames, cmpMeta.mappingModes,
                                    cmpMeta.skipFlags, compareOptions);
                            if (!diffs.isEmpty()) {
                                recordDiffRow(handle, tr, cfg, pkLabel, DIFF_MISMATCH, diffs, diffBuffer);
                                tr.mismatchRows.incrementAndGet();
                                handle.diffRows.incrementAndGet();
                            }
                        }
                        resumeState.lastCheckedPkTuple = curSrcTuple;
                        tr.checkedRows.incrementAndGet();
                        handle.checkedRows.incrementAndGet();

                        hasSrc = srcRs.next();
                        curSrcRow = hasSrc ? readRowData(srcRs, srcSchema) : null;
                        curSrcTuple = hasSrc ? extractSourcePkTuple(curSrcRow, srcPkIndices, cc.pkNumericFlags) : null;
                        hasTgt = tgtRs.next();
                        curTgtVals = hasTgt ? readTargetRowValuesInto(tgtRs, curTgtBuf) : null;
                        curTgtTuple = hasTgt ? extractTargetPkTuple(curTgtVals, cmpMeta.pkColIndices, cc.pkNumericFlags) : null;
                    } else if (cmp < 0) {
                        String pkLabel = FullRowVerifyComparator.formatCompositePk(curSrcTuple);
                        Object[] expectedVals = null;
                        String transformErr = null;
                        try {
                            expectedVals = computeExpectedTargetValues(
                                    curSrcRow, srcSchema, cmpMeta, directSrcIndices, expectedBuf,
                                    verifyDsl, targetColMetas, tgtDialect, tCtx, plan, targetKey);
                        } catch (Exception tex) {
                            transformErr = tex.getMessage();
                        }
                        if (transformErr != null) {
                            List<FullRowVerifyComparator.FieldDiff> errDiff = Collections.singletonList(
                                    new FullRowVerifyComparator.FieldDiff("_TRANSFORM_ERROR", transformErr, null, "TRANSFORM"));
                            recordDiffRow(handle, tr, cfg, pkLabel, DIFF_MISSING, errDiff, diffBuffer);
                            tr.missingRows.incrementAndGet();
                            handle.diffRows.incrementAndGet();
                        } else if (expectedVals != null) {
                            recordDiffRow(handle, tr, cfg, pkLabel, DIFF_MISSING,
                                    Collections.<FullRowVerifyComparator.FieldDiff>emptyList(), diffBuffer);
                            tr.missingRows.incrementAndGet();
                            handle.diffRows.incrementAndGet();
                        }
                        resumeState.lastCheckedPkTuple = curSrcTuple;
                        tr.checkedRows.incrementAndGet();
                        handle.checkedRows.incrementAndGet();

                        hasSrc = srcRs.next();
                        curSrcRow = hasSrc ? readRowData(srcRs, srcSchema) : null;
                        curSrcTuple = hasSrc ? extractSourcePkTuple(curSrcRow, srcPkIndices, cc.pkNumericFlags) : null;
                    } else {
                        String pkLabel = FullRowVerifyComparator.formatCompositePk(curTgtTuple);
                        recordDiffRow(handle, tr, cfg, pkLabel, DIFF_EXTRA,
                                Collections.<FullRowVerifyComparator.FieldDiff>emptyList(), diffBuffer);
                        tr.extraRows.incrementAndGet();
                        handle.diffRows.incrementAndGet();
                        resumeState.lastCheckedPkTuple = curTgtTuple;
                        tr.checkedRows.incrementAndGet();
                        handle.checkedRows.incrementAndGet();

                        hasTgt = tgtRs.next();
                        curTgtVals = hasTgt ? readTargetRowValuesInto(tgtRs, curTgtBuf) : null;
                        curTgtTuple = hasTgt ? extractTargetPkTuple(curTgtVals, cmpMeta.pkColIndices, cc.pkNumericFlags) : null;
                    }
                }
                flushDiffBuffer(diffBuffer);
                normalExit = true;
            } finally {
                flushDiffBuffer(diffBuffer);
                closeQuietly(srcRs);
                closeQuietly(tgtRs);
                unregisterAndClose(handle, srcPs);
                unregisterAndClose(handle, tgtPs);
                restoreAutoCommit(srcConn, srcPrevAuto, normalExit);
                restoreAutoCommit(tgtConn, tgtPrevAuto, normalExit);
            }
        }
    }

    // =========================================================================
    // 7. Strategy 3: IDMAP_LOOKUP (IdMapStore -> Batch IN Point Lookup)
    // =========================================================================

    private void verifyIdMapLookup(
            final RunningFullVerifyHandle handle,
            final MigProject project,
            final MigDatasource srcDs,
            final MigDatasource tgtDs,
            final DbDialect srcDialect,
            final DbDialect tgtDialect,
            final FullVerifyConfig cfg,
            final FullRowVerifyComparator.CompareOptions compareOptions,
            final Map<String, Map<String, String>> projectDicts,
            final TableRunRuntime tr) throws Exception {
        final CandidateContext cc = tr.context;
        final MappingJobDsl.IdMappingOutputSpec idOut = cc.dsl.getIdMappingOutput();
        if (idOut == null || !idOut.isEnabled() || isBlank(idOut.getDomain())) {
            verifyMultisetHash(handle, project, srcDs, tgtDs, srcDialect, tgtDialect, cfg, compareOptions, projectDicts, tr);
            return;
        }

        batchOrchestrator.withProjectIdMapIfExists(project.getId(), new Function<IdMapStore, Void>() {
            @Override
            public Void apply(IdMapStore idMapStore) {
                if (idMapStore == null) {
                    try {
                        verifyMultisetHash(handle, project, srcDs, tgtDs, srcDialect, tgtDialect, cfg, compareOptions, projectDicts, tr);
                    } catch (Exception ex) {
                        throw new RuntimeException(ex);
                    }
                    return null;
                }
                try {
                    executeIdMapLookupInternal(
                            handle, project, srcDs, tgtDs, srcDialect, tgtDialect,
                            cfg, compareOptions, projectDicts, idMapStore, tr);
                    return null;
                } catch (RuntimeException re) {
                    throw re;
                } catch (Exception ex) {
                    throw new RuntimeException(ex);
                }
            }
        });
    }

    private void executeIdMapLookupInternal(
            RunningFullVerifyHandle handle,
            MigProject project,
            MigDatasource srcDs,
            MigDatasource tgtDs,
            DbDialect srcDialect,
            DbDialect tgtDialect,
            FullVerifyConfig cfg,
            FullRowVerifyComparator.CompareOptions compareOptions,
            Map<String, Map<String, String>> projectDicts,
            IdMapStore idMapStore,
            TableRunRuntime tr) throws Exception {
        CandidateContext cc = tr.context;
        MappingJobDsl.IdMappingOutputSpec idOut = cc.dsl.getIdMappingOutput();
        String domain = idOut.getDomain().trim();
        String tgtPkCol = cc.tgtPkCols.get(0);
        boolean tgtPkNumeric = cc.pkNumericFlags[0];
        ColumnMeta tgtPkMeta = cc.tgtPkColMetas.get(0);

        String substitutedCtxVar = extractExactCtxVarName(idOut.getNewKeyExpr());
        MappingJobDsl verifyDsl = buildReadOnlyVerifyDsl(cc.dsl, domain, idOut.getOldKeyExpr());
        List<String> effSkipped = cfg.isIgnoreNonDeterministic()
                ? FullRowVerifyComparator.detectNonDeterministicCols(cc.dsl, cc.targetSpec, substitutedCtxVar)
                : Collections.<String>emptyList();
        TableCompareMeta cmpMeta = buildTableCompareMeta(cc, tgtDialect, effSkipped, compareOptions);

        // Determine if source has an orderable PK for exact pause/resume
        String srcOrderCol = null;
        boolean srcOrderNum = false;
        ColumnMeta srcOrderMeta = null;
        if (cc.compiledSource.getPkColumnAliases() != null && cc.compiledSource.getPkColumnAliases().size() == 1) {
            String alias = cc.compiledSource.getPkColumnAliases().get(0);
            srcOrderCol = cc.compiledSource.resolvePhysicalAlias(alias);
            srcOrderMeta = findSourceColMeta(cc.compiledSource, alias);
            srcOrderNum = isNumericColMeta(srcOrderMeta);
        }

        // Count target rows & source rows
        while (true) {
            checkCancelOrYield(handle, tr);
            handle.shardGate.acquire(handle.cancelled);
            try (Connection srcConn = dsManager.getConnection(srcDs);
                 Connection tgtConn = dsManager.getConnection(tgtDs)) {
                long srcCnt = queryTableCount(srcConn, "(" + cc.compiledSource.getSql() + "\n) v_src", handle);
                long tgtCnt = queryTableCount(tgtConn, cc.qualifiedTgt, handle);
                tr.sourceRows.set(srcCnt);
                tr.targetRows.set(tgtCnt);
                adjustEstimatedRows(handle, cc.estimatedRows, Math.max(srcCnt, tgtCnt));
                break;
            } catch (YieldForMigrationException yfe) {
                // retry after pause
            } finally {
                handle.shardGate.release();
            }
        }

        tr.shardTotal.set(1);
        tableMapper.update(null,
                new LambdaUpdateWrapper<MigFullVerifyTable>()
                        .eq(MigFullVerifyTable::getId, tr.entity.getId())
                        .set(MigFullVerifyTable::getShardTotal, Integer.valueOf(1))
                        .set(MigFullVerifyTable::getSourceRows, Long.valueOf(tr.sourceRows.get()))
                        .set(MigFullVerifyTable::getTargetRows, Long.valueOf(tr.targetRows.get())));

        final Set<String> matchedTargetPks = new HashSet<String>();
        final boolean trackMatchedInMemory = tr.targetRows.get() <= 500_000L;
        long matchedTargetCount = 0L;
        String lastSrcPk = null;
        long processedSrcRows = 0L;
        boolean sourceDone = false;

        String tSchema = resolveSchema(cc.targetSpec.getSchema(), project.getTargetSchema());
        Map<String, List<ColumnMeta>> targetColMetas = buildTargetColMetasMap(cc, tSchema, tgtDs.getId());
        String targetKey = cc.targetSpec.getTargetId() != null ? cc.targetSpec.getTargetId() : cc.targetSpec.getTable();

        try (TargetLookupCache sharedTgtLookup = new TargetLookupCache(dsManager, tgtDs, tgtDialect, tSchema, "targetSql/targetRow");
             TargetLookupCache sharedSrcLookup = new TargetLookupCache(dsManager, srcDs, srcDialect, project.getSourceSchema(), "sourceSql/sourceRow")) {
            // Stream source rows in 500-row batches with full pause/resume support
            while (!sourceDone) {
                checkCancelOrYield(handle, tr);
                handle.shardGate.acquire(handle.cancelled);
                List<MigFullVerifyDiff> diffBuffer = new ArrayList<MigFullVerifyDiff>(DIFF_FLUSH_BATCH_SIZE);
                boolean srcPrevAuto = true;
                boolean normalExit = false;
                boolean resetUnorderedOnYield = false;
                try (Connection srcConn = dsManager.getConnection(srcDs);
                     Connection tgtConn = dsManager.getConnection(tgtDs)) {
                    srcPrevAuto = prepareStreamingConnection(srcConn, srcDialect);
                    String srcSql;
                    if (srcOrderCol != null) {
                        String qOrdExpr = formatPkColExpr(
                                srcDialect.sqlQuoter().quoteIdentifier(srcOrderCol), srcOrderNum, srcDialect);
                        srcSql = "SELECT * FROM (" + cc.compiledSource.getSql() + "\n) v_src"
                                + (lastSrcPk != null ? (" WHERE " + qOrdExpr + " > ?") : "")
                                + " ORDER BY " + qOrdExpr + " ASC";
                    } else {
                        srcSql = cc.compiledSource.getSql();
                    }

                    PreparedStatement srcPs = null;
                    ResultSet srcRs = null;
                    try {
                        srcPs = srcConn.prepareStatement(srcSql, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY);
                        configureStreamingStatement(srcPs, srcDialect, handle);
                        if (srcOrderCol != null && lastSrcPk != null) {
                            bindJdbcParam(srcPs, 1, parsePkParam(lastSrcPk, srcOrderNum, srcOrderMeta));
                        }
                        srcRs = srcPs.executeQuery();
                        RowSchema srcSchema = buildRowSchemaFromResultSet(cc.compiledSource, srcRs.getMetaData());
                        int srcOrderIdx = srcOrderCol != null ? resolvePkIndex(srcSchema, srcOrderCol) : -1;
                        int oldKeyDirectIdx = resolveOldKeyDirectIndex(srcSchema, idOut.getOldKeyExpr());

                        TransformEngine.PreparedTransformPlan plan = transformEngine.preparePlan(
                                srcSchema, verifyDsl, targetColMetas, false);
                        SequenceBlockAllocator seqAlloc = new SequenceBlockAllocator();
                        TransformEngine.TransformContext tCtx = new TransformEngine.TransformContext(
                                seqAlloc.newShardSequenceView(), projectDicts, idMapStore, sharedTgtLookup, sharedSrcLookup);

                        List<IdMapPendingRow> batchPending = new ArrayList<IdMapPendingRow>(IDMAP_BATCH_SIZE);
                        String batchLastSrcPk = lastSrcPk;
                        long loopRows = 0L;
                        while (srcRs.next()) {
                            RowData rd = readRowData(srcRs, srcSchema);
                            if (srcOrderIdx >= 0) {
                                batchLastSrcPk = FullRowVerifyComparator.formatPkValue(rd.get(srcOrderIdx), srcOrderNum);
                            }
                            Object oldKeyVal = (oldKeyDirectIdx >= 0) ? rd.get(oldKeyDirectIdx) : null;
                            TransformEngine.TransformResult tRes;
                            try {
                                tRes = transformEngine.transformRow(
                                        rd, srcSchema, verifyDsl, targetColMetas, tgtDialect.typeMapper(), tCtx, plan);
                            } catch (Exception tex) {
                                String missKey = "src:" + (oldKeyVal != null ? String.valueOf(oldKeyVal) : String.valueOf(processedSrcRows));
                                List<FullRowVerifyComparator.FieldDiff> errDiff = Collections.singletonList(
                                        new FullRowVerifyComparator.FieldDiff("_TRANSFORM_ERROR", tex.getMessage(), null, "TRANSFORM"));
                                recordDiffRow(handle, tr, cfg, missKey, DIFF_MISSING, errDiff, diffBuffer);
                                tr.missingRows.incrementAndGet();
                                handle.diffRows.incrementAndGet();
                                tr.checkedRows.incrementAndGet();
                                handle.checkedRows.incrementAndGet();
                                processedSrcRows++;
                                if (srcOrderCol != null && batchPending.isEmpty()) {
                                    lastSrcPk = batchLastSrcPk;
                                }
                                if ((++loopRows % CHECK_YIELD_EVERY_ROWS) == 0L && batchPending.isEmpty()) {
                                    flushDiffBuffer(diffBuffer);
                                    flushTableProgressIfDue(handle, tr);
                                    checkInCursorCancelOrYield(handle);
                                }
                                continue;
                            }
                            List<TargetRow> emitted = tRes.getRowsByTarget().get(targetKey);
                            if (emitted == null || emitted.isEmpty()) {
                                processedSrcRows++;
                                if (srcOrderCol != null && batchPending.isEmpty()) {
                                    lastSrcPk = batchLastSrcPk;
                                }
                                if ((++loopRows % CHECK_YIELD_EVERY_ROWS) == 0L && batchPending.isEmpty()) {
                                    flushDiffBuffer(diffBuffer);
                                    flushTableProgressIfDue(handle, tr);
                                    checkInCursorCancelOrYield(handle);
                                }
                                continue;
                            }
                            TargetRow trow = emitted.get(0);
                            Object[] expVals = trow.getValues();
                            Object mappedTargetPk = null;
                            if (oldKeyVal != null) {
                                mappedTargetPk = idMapStore.getValue(domain, String.valueOf(oldKeyVal));
                                if (mappedTargetPk == null && oldKeyVal instanceof BigDecimal) {
                                    mappedTargetPk = idMapStore.getValue(domain, FullRowVerifyComparator.fmtDecimal((BigDecimal) oldKeyVal));
                                }
                            }
                            if (mappedTargetPk == null && cmpMeta.pkColIndices[0] >= 0 && cmpMeta.pkColIndices[0] < expVals.length) {
                                mappedTargetPk = expVals[cmpMeta.pkColIndices[0]];
                            }
                            String tgtPkStr = FullRowVerifyComparator.formatPkValue(mappedTargetPk, tgtPkNumeric);
                            if (tgtPkStr == null) {
                                String missKey = "src:" + (oldKeyVal != null ? String.valueOf(oldKeyVal) : String.valueOf(processedSrcRows));
                                recordDiffRow(handle, tr, cfg, missKey, DIFF_MISSING,
                                        Collections.<FullRowVerifyComparator.FieldDiff>emptyList(), diffBuffer);
                                tr.missingRows.incrementAndGet();
                                handle.diffRows.incrementAndGet();
                                tr.checkedRows.incrementAndGet();
                                handle.checkedRows.incrementAndGet();
                                if (srcOrderCol != null && batchPending.isEmpty()) {
                                    lastSrcPk = batchLastSrcPk;
                                }
                            } else {
                                // Ensure expected PK cell equals mapped target PK
                                if (cmpMeta.pkColIndices[0] >= 0 && cmpMeta.pkColIndices[0] < expVals.length) {
                                    expVals[cmpMeta.pkColIndices[0]] = mappedTargetPk;
                                }
                                batchPending.add(new IdMapPendingRow(tgtPkStr, expVals));
                            }
                            processedSrcRows++;
                            loopRows++;

                            if (batchPending.size() >= IDMAP_BATCH_SIZE) {
                                matchedTargetCount += compareIdMapBatchAgainstTarget(
                                        tgtConn, tgtDialect, cc, tgtPkCol, tgtPkNumeric, tgtPkMeta,
                                        cmpMeta, compareOptions, handle, tr, cfg,
                                        batchPending, matchedTargetPks, trackMatchedInMemory, diffBuffer);
                                batchPending.clear();
                                lastSrcPk = batchLastSrcPk;
                                flushDiffBuffer(diffBuffer);
                                flushTableProgressIfDue(handle, tr);
                                checkInCursorCancelOrYield(handle);
                            }
                        }

                        if (!batchPending.isEmpty()) {
                            matchedTargetCount += compareIdMapBatchAgainstTarget(
                                    tgtConn, tgtDialect, cc, tgtPkCol, tgtPkNumeric, tgtPkMeta,
                                    cmpMeta, compareOptions, handle, tr, cfg,
                                    batchPending, matchedTargetPks, trackMatchedInMemory, diffBuffer);
                            batchPending.clear();
                            lastSrcPk = batchLastSrcPk;
                        }
                        flushDiffBuffer(diffBuffer);
                        sourceDone = true;
                        normalExit = true;
                    } catch (YieldForMigrationException yfe) {
                        if (srcOrderCol == null) {
                            resetUnorderedOnYield = true;
                            diffBuffer.clear();
                        }
                        throw yfe;
                    } finally {
                        if (!resetUnorderedOnYield) {
                            flushDiffBuffer(diffBuffer);
                        }
                        closeQuietly(srcRs);
                        unregisterAndClose(handle, srcPs);
                        restoreAutoCommit(srcConn, srcPrevAuto, normalExit);
                    }
                } catch (YieldForMigrationException yfe) {
                    if (srcOrderCol == null) {
                        // Unordered source query MUST NOT blindly skip rows on resume: cleanly reset and rescan from 0
                        resetUnorderedIdMapState(handle, tr, matchedTargetPks);
                        matchedTargetCount = 0L;
                        processedSrcRows = 0L;
                    }
                } finally {
                    handle.shardGate.release();
                }
            }
        }

        // Check total target rows vs matched target rows to detect EXTRA_IN_TARGET
        long targetTotal = tr.targetRows.get();
        if (targetTotal > matchedTargetCount) {
            long extraCount = targetTotal - matchedTargetCount;
            if (trackMatchedInMemory) {
                detectExtraTargetPksInTarget(handle, tgtDs, tgtDialect, cc, tgtPkCol, tgtPkNumeric, tgtPkMeta,
                        matchedTargetPks, tr, cfg);
            } else {
                tr.extraRows.addAndGet(extraCount);
                handle.diffRows.addAndGet(extraCount);
                List<MigFullVerifyDiff> buf = new ArrayList<MigFullVerifyDiff>(1);
                List<FullRowVerifyComparator.FieldDiff> note = Collections.singletonList(
                        new FullRowVerifyComparator.FieldDiff("_SUMMARY", "0", String.valueOf(extraCount), "COUNT_CHECK"));
                recordDiffRow(handle, tr, cfg, "EXTRA_SUMMARY(" + extraCount + ")", DIFF_EXTRA, note, buf);
                flushDiffBuffer(buf);
            }
        }
        tr.shardDone.set(1);
    }

    private void resetUnorderedIdMapState(RunningFullVerifyHandle handle,
                                          TableRunRuntime tr,
                                          Set<String> matchedTargetPks) {
        matchedTargetPks.clear();
        long prevChecked = tr.checkedRows.getAndSet(0L);
        if (prevChecked > 0L) {
            handle.checkedRows.addAndGet(-prevChecked);
        }
        long prevDiff = tr.missingRows.getAndSet(0L) + tr.mismatchRows.getAndSet(0L) + tr.extraRows.getAndSet(0L);
        if (prevDiff > 0L) {
            handle.diffRows.addAndGet(-prevDiff);
        }
        int prevStored = tr.storedDiffCount.getAndSet(0);
        if (prevStored > 0) {
            try {
                diffMapper.delete(new LambdaQueryWrapper<MigFullVerifyDiff>()
                        .eq(MigFullVerifyDiff::getRunId, handle.runId)
                        .eq(MigFullVerifyDiff::getTableRunId, tr.entity.getId()));
            } catch (Exception ex) {
                log.warn("Clean unordered IDMAP_LOOKUP diffs before restart failed: {}", ex.getMessage());
            }
        }
    }

    private long compareIdMapBatchAgainstTarget(
            Connection tgtConn,
            DbDialect tgtDialect,
            CandidateContext cc,
            String tgtPkCol,
            boolean tgtPkNumeric,
            ColumnMeta tgtPkMeta,
            TableCompareMeta cmpMeta,
            FullRowVerifyComparator.CompareOptions compareOptions,
            RunningFullVerifyHandle handle,
            TableRunRuntime tr,
            FullVerifyConfig cfg,
            List<IdMapPendingRow> pending,
            Set<String> matchedTargetPks,
            boolean trackMatchedInMemory,
            List<MigFullVerifyDiff> diffBuffer) throws Exception {
        StringBuilder inSql = new StringBuilder();
        for (int i = 0; i < pending.size(); i++) {
            if (i > 0) inSql.append(", ");
            inSql.append("?");
        }
        String qTgtPk = tgtDialect.sqlQuoter().quoteIdentifier(tgtPkCol);
        String sql = "SELECT " + cmpMeta.targetSelectColsSql + " FROM " + cc.qualifiedTgt
                + " WHERE " + qTgtPk + " IN (" + inSql + ")";

        Map<String, Object[]> actualByPk = new HashMap<String, Object[]>(pending.size() * 2);
        PreparedStatement ps = null;
        ResultSet rs = null;
        try {
            ps = tgtConn.prepareStatement(sql);
            handle.registerStatement(ps);
            for (int i = 0; i < pending.size(); i++) {
                bindJdbcParam(ps, i + 1, parsePkParam(pending.get(i).targetPk, tgtPkNumeric, tgtPkMeta));
            }
            rs = ps.executeQuery();
            while (rs.next()) {
                Object[] vals = readTargetRowValues(rs, cmpMeta.colCount);
                String pkStr = FullRowVerifyComparator.formatPkValue(vals[cmpMeta.pkColIndices[0]], tgtPkNumeric);
                if (pkStr != null) {
                    actualByPk.put(pkStr, vals);
                }
            }
        } finally {
            closeQuietly(rs);
            unregisterAndClose(handle, ps);
        }

        long matched = 0L;
        for (IdMapPendingRow pr : pending) {
            Object[] actualVals = actualByPk.get(pr.targetPk);
            tr.checkedRows.incrementAndGet();
            handle.checkedRows.incrementAndGet();
            if (actualVals == null) {
                recordDiffRow(handle, tr, cfg, pr.targetPk, DIFF_MISSING,
                        Collections.<FullRowVerifyComparator.FieldDiff>emptyList(), diffBuffer);
                tr.missingRows.incrementAndGet();
                handle.diffRows.incrementAndGet();
            } else {
                matched++;
                if (trackMatchedInMemory) {
                    matchedTargetPks.add(pr.targetPk);
                }
                List<FullRowVerifyComparator.FieldDiff> diffs = FullRowVerifyComparator.compareRowFields(
                        pr.expectedVals, actualVals, cmpMeta.colNames, cmpMeta.mappingModes,
                        cmpMeta.skipFlags, compareOptions);
                if (!diffs.isEmpty()) {
                    recordDiffRow(handle, tr, cfg, pr.targetPk, DIFF_MISMATCH, diffs, diffBuffer);
                    tr.mismatchRows.incrementAndGet();
                    handle.diffRows.incrementAndGet();
                }
            }
        }
        return matched;
    }

    private void detectExtraTargetPksInTarget(
            RunningFullVerifyHandle handle,
            MigDatasource tgtDs,
            DbDialect tgtDialect,
            CandidateContext cc,
            String tgtPkCol,
            boolean tgtPkNumeric,
            ColumnMeta tgtPkMeta,
            Set<String> matchedTargetPks,
            TableRunRuntime tr,
            FullVerifyConfig cfg) throws Exception {
        String qTgtPk = tgtDialect.sqlQuoter().quoteIdentifier(tgtPkCol);
        String tgtPkExpr = formatPkColExpr(qTgtPk, tgtPkNumeric, tgtDialect);
        String lastCheckedPk = null;
        boolean done = false;
        while (!done) {
            checkCancelOrYield(handle, tr);
            handle.shardGate.acquire(handle.cancelled);
            List<MigFullVerifyDiff> diffBuffer = new ArrayList<MigFullVerifyDiff>(DIFF_FLUSH_BATCH_SIZE);
            boolean prevAuto = true;
            boolean normalExit = false;
            try (Connection tgtConn = dsManager.getConnection(tgtDs)) {
                prevAuto = prepareStreamingConnection(tgtConn, tgtDialect);
                String sql = "SELECT " + qTgtPk + " FROM " + cc.qualifiedTgt
                        + (lastCheckedPk != null ? (" WHERE " + tgtPkExpr + " > ?") : "")
                        + " ORDER BY " + tgtPkExpr + " ASC";
                PreparedStatement ps = null;
                ResultSet rs = null;
                try {
                    ps = tgtConn.prepareStatement(sql, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY);
                    configureStreamingStatement(ps, tgtDialect, handle);
                    if (lastCheckedPk != null) {
                        bindJdbcParam(ps, 1, parsePkParam(lastCheckedPk, tgtPkNumeric, tgtPkMeta));
                    }
                    rs = ps.executeQuery();
                    long loopRows = 0L;
                    while (rs.next()) {
                        String pkStr = FullRowVerifyComparator.formatPkValue(readCellValue(rs, 1), tgtPkNumeric);
                        if (pkStr != null) {
                            if (!matchedTargetPks.contains(pkStr)) {
                                recordDiffRow(handle, tr, cfg, pkStr, DIFF_EXTRA,
                                        Collections.<FullRowVerifyComparator.FieldDiff>emptyList(), diffBuffer);
                                tr.extraRows.incrementAndGet();
                                handle.diffRows.incrementAndGet();
                            }
                            lastCheckedPk = pkStr;
                        }
                        if ((++loopRows % CHECK_YIELD_EVERY_ROWS) == 0L) {
                            flushDiffBuffer(diffBuffer);
                            flushTableProgressIfDue(handle, tr);
                            checkInCursorCancelOrYield(handle);
                        }
                    }
                    flushDiffBuffer(diffBuffer);
                    done = true;
                    normalExit = true;
                } finally {
                    flushDiffBuffer(diffBuffer);
                    closeQuietly(rs);
                    unregisterAndClose(handle, ps);
                    restoreAutoCommit(tgtConn, prevAuto, normalExit);
                }
            } catch (YieldForMigrationException yfe) {
                // connections closed; loop pauses and resumes cleanly from lastCheckedPk
            } finally {
                handle.shardGate.release();
            }
        }
    }

    // =========================================================================
    // 8. Strategy 4: MULTISET_HASH (Off-Heap MapDB 128-bit Row Hash Frequency)
    // =========================================================================

    private void verifyMultisetHash(
            final RunningFullVerifyHandle handle,
            final MigProject project,
            final MigDatasource srcDs,
            final MigDatasource tgtDs,
            final DbDialect srcDialect,
            final DbDialect tgtDialect,
            final FullVerifyConfig cfg,
            final FullRowVerifyComparator.CompareOptions compareOptions,
            final Map<String, Map<String, String>> projectDicts,
            final TableRunRuntime tr) throws Exception {
        final CandidateContext cc = tr.context;
        Path tmpDir = workDirManager.getTmpDir();
        Files.createDirectories(tmpDir);
        final Path dbPath = tmpDir.resolve("fullverify_" + handle.runId + "_" + tr.entity.getId() + ".db");
        final String tSchema = resolveSchema(cc.targetSpec.getSchema(), project.getTargetSchema());

        tr.shardTotal.set(2); // Phase 1: source hash (+1), Phase 2: target hash (-1)
        tableMapper.update(null,
                new LambdaUpdateWrapper<MigFullVerifyTable>()
                        .eq(MigFullVerifyTable::getId, tr.entity.getId())
                        .set(MigFullVerifyTable::getShardTotal, Integer.valueOf(2)));

        batchOrchestrator.withProjectIdMapIfExists(project.getId(), new Function<IdMapStore, Void>() {
            @Override
            public Void apply(IdMapStore idMapStore) {
                DB mapDb = null;
                TargetLookupCache sharedTgtLookup = null;
                TargetLookupCache sharedSrcLookup = null;
                try {
                    mapDb = Jdk8SafeMmapVolume.openDb(
                            dbPath.toFile(),
                            Jdk8SafeMmapVolume.DEFAULT_SLICE_SHIFT,
                            16L * 1024L * 1024L,
                            32L * 1024L * 1024L,
                            16,
                            true,
                            true);
                    HTreeMap<String, Long> freqMap = mapDb.hashMap("fv_freq", Serializer.STRING, Serializer.LONG)
                            .valueInline()
                            .create();
                    HTreeMap<String, String> sampleMap = mapDb.hashMap("fv_sample", Serializer.STRING, Serializer.STRING)
                            .create();
                    int sampleCap = Math.min(20000, Math.max(500, cfg.getMaxDiffPerTable() * 2));
                    int[] sampleCount = new int[1];

                    // Substitute $ctx.<idVar> via IdMapStore if idMappingOutput is enabled and idMapStore exists
                    MappingJobDsl.IdMappingOutputSpec idOut = cc.dsl.getIdMappingOutput();
                    String substitutedCtxVar = null;
                    MappingJobDsl verifyDsl;
                    if (idMapStore != null && idOut != null && idOut.isEnabled() && !isBlank(idOut.getDomain())) {
                        substitutedCtxVar = extractExactCtxVarName(idOut.getNewKeyExpr());
                        verifyDsl = buildReadOnlyVerifyDsl(cc.dsl, idOut.getDomain().trim(), idOut.getOldKeyExpr());
                    } else {
                        verifyDsl = buildReadOnlyVerifyDsl(cc.dsl, null, null);
                    }
                    List<String> effSkipped = cfg.isIgnoreNonDeterministic()
                            ? FullRowVerifyComparator.detectNonDeterministicCols(cc.dsl, cc.targetSpec, substitutedCtxVar)
                            : Collections.<String>emptyList();
                    TableCompareMeta cmpMeta = buildTableCompareMeta(cc, tgtDialect, effSkipped, compareOptions);

                    if (!cmpMeta.pureDirect) {
                        sharedTgtLookup = new TargetLookupCache(dsManager, tgtDs, tgtDialect, tSchema, "targetSql/targetRow");
                        sharedSrcLookup = new TargetLookupCache(dsManager, srcDs, srcDialect, project.getSourceSchema(), "sourceSql/sourceRow");
                    }

                    // Unordered phases MUST NOT blindly skip rows on YieldForMigrationException:
                    // on pause, cleanly reset MapDB state & counters, wait for migration clear, and rescan cleanly.
                    boolean phasesDone = false;
                    while (!phasesDone) {
                        checkCancelOrYield(handle, tr);
                        freqMap.clear();
                        sampleMap.clear();
                        sampleCount[0] = 0;
                        tr.sourceRows.set(0L);
                        tr.targetRows.set(0L);
                        long prevChecked = tr.checkedRows.getAndSet(0L);
                        if (prevChecked > 0L) {
                            handle.checkedRows.addAndGet(-prevChecked);
                        }
                        tr.shardDone.set(0);

                        try {
                            // Phase 1: Stream source -> +1 in freqMap
                            streamSourceIntoMultisetHash(
                                    handle, project, srcDs, tgtDs, srcDialect, tgtDialect,
                                    verifyDsl, cmpMeta, compareOptions, projectDicts, idMapStore,
                                    sharedTgtLookup, sharedSrcLookup,
                                    tr, freqMap, sampleMap, sampleCount, sampleCap);
                            tr.shardDone.set(1);

                            // Phase 2: Stream target -> -1 in freqMap
                            streamTargetAgainstMultisetHash(
                                    handle, tgtDs, tgtDialect, cc, cmpMeta, compareOptions,
                                    tr, freqMap, sampleMap, sampleCount, sampleCap);
                            tr.shardDone.set(2);
                            phasesDone = true;
                        } catch (YieldForMigrationException yfe) {
                            // All DB connections & shardGate are already released; pause before clean restart
                            awaitMigrationClear(handle, tr);
                        }
                    }

                    // Phase 3: Reconcile remaining non-zero entries
                    List<MigFullVerifyDiff> diffBuffer = new ArrayList<MigFullVerifyDiff>(DIFF_FLUSH_BATCH_SIZE);
                    for (Map.Entry<String, Long> entry : freqMap.entrySet()) {
                        if (handle.cancelled.get()) {
                            throw new CancelledException();
                        }
                        long delta = entry.getValue() != null ? entry.getValue().longValue() : 0L;
                        if (delta == 0L) {
                            continue;
                        }
                        String hash = entry.getKey();
                        String sampleJson = sampleMap.get(hash);
                        if (delta > 0L) {
                            tr.missingRows.addAndGet(delta);
                            handle.diffRows.addAndGet(delta);
                            long toRecord = Math.min(delta, 5L);
                            for (long k = 0; k < toRecord; k++) {
                                List<FullRowVerifyComparator.FieldDiff> sampleList = Collections.singletonList(
                                        new FullRowVerifyComparator.FieldDiff("_ROW_SAMPLE",
                                                sampleJson != null ? sampleJson : ("hash=" + hash),
                                                "缺失 " + delta + " 行", "MULTISET_HASH"));
                                recordDiffRow(handle, tr, cfg, "hash:" + hash.substring(0, 12), DIFF_MISSING, sampleList, diffBuffer);
                            }
                        } else {
                            long extra = -delta;
                            tr.extraRows.addAndGet(extra);
                            handle.diffRows.addAndGet(extra);
                            long toRecord = Math.min(extra, 5L);
                            for (long k = 0; k < toRecord; k++) {
                                List<FullRowVerifyComparator.FieldDiff> sampleList = Collections.singletonList(
                                        new FullRowVerifyComparator.FieldDiff("_ROW_SAMPLE",
                                                "多余 " + extra + " 行",
                                                sampleJson != null ? sampleJson : ("hash=" + hash), "MULTISET_HASH"));
                                recordDiffRow(handle, tr, cfg, "hash:" + hash.substring(0, 12), DIFF_EXTRA, sampleList, diffBuffer);
                            }
                        }
                    }
                    flushDiffBuffer(diffBuffer);
                    return null;
                } catch (RuntimeException re) {
                    throw re;
                } catch (Exception ex) {
                    throw new RuntimeException(ex);
                } finally {
                    closeQuietly(sharedTgtLookup);
                    closeQuietly(sharedSrcLookup);
                    if (mapDb != null) {
                        try {
                            if (!mapDb.isClosed()) {
                                mapDb.close();
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                    deleteMapDbFilesQuietly(dbPath);
                }
            }
        });
    }

    private void streamSourceIntoMultisetHash(
            RunningFullVerifyHandle handle,
            MigProject project,
            MigDatasource srcDs,
            MigDatasource tgtDs,
            DbDialect srcDialect,
            DbDialect tgtDialect,
            MappingJobDsl verifyDsl,
            TableCompareMeta cmpMeta,
            FullRowVerifyComparator.CompareOptions compareOptions,
            Map<String, Map<String, String>> projectDicts,
            IdMapStore idMapStore,
            TargetLookupCache sharedTgtLookup,
            TargetLookupCache sharedSrcLookup,
            TableRunRuntime tr,
            HTreeMap<String, Long> freqMap,
            HTreeMap<String, String> sampleMap,
            int[] sampleCount,
            int sampleCap) throws Exception {
        CandidateContext cc = tr.context;
        String tSchema = resolveSchema(cc.targetSpec.getSchema(), project.getTargetSchema());
        String targetKey = cc.targetSpec.getTargetId() != null ? cc.targetSpec.getTargetId() : cc.targetSpec.getTable();

        checkCancelOrYield(handle, tr);
        handle.shardGate.acquire(handle.cancelled);
        boolean prevAuto = true;
        boolean normalExit = false;
        try (Connection srcConn = dsManager.getConnection(srcDs)) {
            prevAuto = prepareStreamingConnection(srcConn, srcDialect);
            PreparedStatement ps = null;
            ResultSet rs = null;
            try {
                ps = srcConn.prepareStatement(cc.compiledSource.getSql(),
                        ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY);
                configureStreamingStatement(ps, srcDialect, handle);
                rs = ps.executeQuery();
                RowSchema srcSchema = buildRowSchemaFromResultSet(cc.compiledSource, rs.getMetaData());
                long loopCnt = 0L;

                if (cmpMeta.pureDirect) {
                    int[] directSrcIndices = resolveDirectSourceIndices(srcSchema, cmpMeta);
                    int srcColCnt = srcSchema.size();
                    Object[] srcVals = new Object[srcColCnt];
                    Object[] expectedBuf = new Object[cmpMeta.colCount];
                    while (rs.next()) {
                        for (int c = 0; c < srcColCnt; c++) {
                            srcVals[c] = readCellValue(rs, c + 1);
                        }
                        for (int i = 0; i < cmpMeta.colCount; i++) {
                            int sIdx = directSrcIndices[i];
                            expectedBuf[i] = (sIdx >= 0 && sIdx < srcColCnt) ? srcVals[sIdx] : null;
                        }
                        String hash = FullRowVerifyComparator.computeRowHash128(
                                expectedBuf, cmpMeta.colNamesLowerUtf8, cmpMeta.skipFlags, compareOptions);
                        Long prev = freqMap.get(hash);
                        freqMap.put(hash, Long.valueOf(prev == null ? 1L : prev.longValue() + 1L));
                        if (sampleCount[0] < sampleCap && !sampleMap.containsKey(hash)) {
                            sampleMap.put(hash, buildRowSamplePreview(expectedBuf, cmpMeta, compareOptions));
                            sampleCount[0]++;
                        }
                        tr.sourceRows.incrementAndGet();
                        if ((++loopCnt % CHECK_YIELD_EVERY_ROWS) == 0L) {
                            flushTableProgressIfDue(handle, tr);
                            checkInCursorCancelOrYield(handle);
                        }
                    }
                } else {
                    Map<String, List<ColumnMeta>> targetColMetas = buildTargetColMetasMap(cc, tSchema, tgtDs.getId());
                    TransformEngine.PreparedTransformPlan plan = transformEngine.preparePlan(
                            srcSchema, verifyDsl, targetColMetas, false);
                    SequenceBlockAllocator seqAlloc = new SequenceBlockAllocator();
                    TransformEngine.TransformContext tCtx = new TransformEngine.TransformContext(
                            seqAlloc.newShardSequenceView(), projectDicts, idMapStore, sharedTgtLookup, sharedSrcLookup);

                    while (rs.next()) {
                        RowData rd = readRowData(rs, srcSchema);
                        TransformEngine.TransformResult tRes;
                        try {
                            tRes = transformEngine.transformRow(
                                    rd, srcSchema, verifyDsl, targetColMetas, tgtDialect.typeMapper(), tCtx, plan);
                        } catch (Exception tex) {
                            // Dirty source rows isolated during migration fail transformRow and never land in targets
                            log.debug("MULTISET_HASH skipped dirty/untransformable source row on {}: {}",
                                    tr.entity.getTargetTable(), tex.getMessage());
                            if ((++loopCnt % CHECK_YIELD_EVERY_ROWS) == 0L) {
                                flushTableProgressIfDue(handle, tr);
                                checkInCursorCancelOrYield(handle);
                            }
                            continue;
                        }
                        List<TargetRow> emitted = tRes.getRowsByTarget().get(targetKey);
                        if (emitted != null && !emitted.isEmpty()) {
                            for (TargetRow trow : emitted) {
                                Object[] vals = trow.getValues();
                                String hash = FullRowVerifyComparator.computeRowHash128(
                                        vals, cmpMeta.colNamesLowerUtf8, cmpMeta.skipFlags, compareOptions);
                                Long prev = freqMap.get(hash);
                                freqMap.put(hash, Long.valueOf(prev == null ? 1L : prev.longValue() + 1L));
                                if (sampleCount[0] < sampleCap && !sampleMap.containsKey(hash)) {
                                    sampleMap.put(hash, buildRowSamplePreview(vals, cmpMeta, compareOptions));
                                    sampleCount[0]++;
                                }
                                tr.sourceRows.incrementAndGet();
                            }
                        }
                        if ((++loopCnt % CHECK_YIELD_EVERY_ROWS) == 0L) {
                            flushTableProgressIfDue(handle, tr);
                            checkInCursorCancelOrYield(handle);
                        }
                    }
                }
                normalExit = true;
            } finally {
                closeQuietly(rs);
                unregisterAndClose(handle, ps);
                restoreAutoCommit(srcConn, prevAuto, normalExit);
            }
        } finally {
            handle.shardGate.release();
        }
    }

    private void streamTargetAgainstMultisetHash(
            RunningFullVerifyHandle handle,
            MigDatasource tgtDs,
            DbDialect tgtDialect,
            CandidateContext cc,
            TableCompareMeta cmpMeta,
            FullRowVerifyComparator.CompareOptions compareOptions,
            TableRunRuntime tr,
            HTreeMap<String, Long> freqMap,
            HTreeMap<String, String> sampleMap,
            int[] sampleCount,
            int sampleCap) throws Exception {
        String tgtSql = "SELECT " + cmpMeta.targetSelectColsSql + " FROM " + cc.qualifiedTgt;
        checkCancelOrYield(handle, tr);
        handle.shardGate.acquire(handle.cancelled);
        boolean prevAuto = true;
        boolean normalExit = false;
        try (Connection tgtConn = dsManager.getConnection(tgtDs)) {
            prevAuto = prepareStreamingConnection(tgtConn, tgtDialect);
            PreparedStatement ps = null;
            ResultSet rs = null;
            try {
                ps = tgtConn.prepareStatement(tgtSql, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY);
                configureStreamingStatement(ps, tgtDialect, handle);
                rs = ps.executeQuery();

                Object[] valsBuf = new Object[cmpMeta.colCount];
                long loopCnt = 0L;
                while (rs.next()) {
                    readTargetRowValuesInto(rs, valsBuf);
                    String hash = FullRowVerifyComparator.computeRowHash128(
                            valsBuf, cmpMeta.colNamesLowerUtf8, cmpMeta.skipFlags, compareOptions);
                    Long prev = freqMap.get(hash);
                    if (prev == null) {
                        freqMap.put(hash, Long.valueOf(-1L));
                        if (sampleCount[0] < sampleCap && !sampleMap.containsKey(hash)) {
                            sampleMap.put(hash, buildRowSamplePreview(valsBuf, cmpMeta, compareOptions));
                            sampleCount[0]++;
                        }
                    } else if (prev.longValue() == 1L) {
                        freqMap.remove(hash);
                        if (sampleMap.remove(hash) != null && sampleCount[0] > 0) {
                            sampleCount[0]--;
                        }
                    } else {
                        freqMap.put(hash, Long.valueOf(prev.longValue() - 1L));
                    }
                    tr.targetRows.incrementAndGet();
                    tr.checkedRows.incrementAndGet();
                    handle.checkedRows.incrementAndGet();
                    if ((++loopCnt % CHECK_YIELD_EVERY_ROWS) == 0L) {
                        flushTableProgressIfDue(handle, tr);
                        checkInCursorCancelOrYield(handle);
                    }
                }
                normalExit = true;
            } finally {
                closeQuietly(rs);
                unregisterAndClose(handle, ps);
                restoreAutoCommit(tgtConn, prevAuto, normalExit);
            }
        } finally {
            handle.shardGate.release();
        }
    }

    // =========================================================================
    // 9. Candidate & Strategy Resolution Helpers
    // =========================================================================

    private List<CandidateContext> resolveCandidateContexts(
            MigExecBatch batch,
            MigProject project,
            MigDatasource srcDs,
            MigDatasource tgtDs,
            DbDialect srcDialect,
            DbDialect tgtDialect,
            Set<String> filterTablesLower) {
        List<MigExecJobRun> jobRuns = jobRunMapper.selectList(
                new LambdaQueryWrapper<MigExecJobRun>()
                        .eq(MigExecJobRun::getBatchId, batch.getId())
                        .orderByAsc(MigExecJobRun::getId));
        if (jobRuns == null || jobRuns.isEmpty()) {
            return Collections.emptyList();
        }

        List<CandidateContext> out = new ArrayList<CandidateContext>();
        try (Connection srcConn = dsManager.getConnection(srcDs);
             Connection tgtConn = dsManager.getConnection(tgtDs)) {
            for (MigExecJobRun jr : jobRuns) {
                if (isBlank(jr.getDslSnapshotJson())) {
                    continue;
                }
                MappingJobDsl dsl;
                try {
                    dsl = objectMapper.readValue(jr.getDslSnapshotJson(), MappingJobDsl.class);
                } catch (Exception ex) {
                    log.warn("解析全量精校任务快照失败 job={}: {}", jr.getJobCode(), ex.getMessage());
                    continue;
                }
                if (dsl == null || dsl.getTargets() == null || dsl.getTargets().isEmpty()) {
                    continue;
                }

                SourceSqlBuilder.CompiledSourceSql compiledSource = null;
                Map<String, String> srcAliasByLower = null;
                Map<String, ColumnMeta> srcMetaByLower = null;

                for (MappingJobDsl.TargetTableSpec ts : dsl.getTargets()) {
                    if (ts == null || isBlank(ts.getTable())) {
                        continue;
                    }
                    String tblName = ts.getTable().trim();
                    if (filterTablesLower != null && !filterTablesLower.contains(tblName.toLowerCase(Locale.ROOT))) {
                        continue;
                    }
                    String tSchema = resolveSchema(ts.getSchema(), project.getTargetSchema());
                    TableMeta tgtMeta = null;
                    try {
                        tgtMeta = metadataService.inspectTable(tgtDs.getId(), tSchema, tblName);
                    } catch (Exception ignored) {
                    }
                    if (tgtMeta == null) {
                        try {
                            tgtMeta = tgtDialect.metadataInspector().inspectTable(tgtConn, tSchema, tblName);
                        } catch (Exception ignored) {
                        }
                    }
                    if (tgtMeta == null || tgtMeta.getColumns() == null || tgtMeta.getColumns().isEmpty()) {
                        continue;
                    }

                    if (compiledSource == null) {
                        boolean enablePruning = properties == null || properties.isEnableColumnPruning();
                        compiledSource = SourceSqlBuilder.build(
                                dsl, project.getSourceSchema(), srcConn,
                                srcDialect.metadataInspector(), srcDialect.sqlQuoter(),
                                transformEngine, enablePruning);
                        srcAliasByLower = buildSrcAliasLookup(compiledSource);
                        srcMetaByLower = buildSrcMetaLookup(compiledSource);
                    }

                    CandidateContext cc = buildCandidateContext(
                            jr, dsl, ts, tSchema, tgtMeta, tgtDialect,
                            compiledSource, srcAliasByLower, srcMetaByLower);
                    out.add(cc);
                }
            }
        } catch (BizException be) {
            throw be;
        } catch (Exception ex) {
            throw new BizException(ErrorCode.ENGINE_ERR, "解析全量精校候选表失败: " + ex.getMessage(), ex);
        }
        return out;
    }

    private CandidateContext buildCandidateContext(
            MigExecJobRun jr,
            MappingJobDsl dsl,
            MappingJobDsl.TargetTableSpec ts,
            String targetSchema,
            TableMeta tgtMeta,
            DbDialect tgtDialect,
            SourceSqlBuilder.CompiledSourceSql compiledSource,
            Map<String, String> srcAliasByLower,
            Map<String, ColumnMeta> srcMetaByLower) {
        CandidateContext cc = new CandidateContext();
        cc.jobRun = jr;
        cc.dsl = dsl;
        cc.targetSpec = ts;
        cc.jobName = !isBlank(dsl.getJobName()) ? dsl.getJobName().trim() : jr.getJobCode();
        cc.targetSchema = targetSchema;
        cc.qualifiedTgt = tgtDialect.sqlQuoter().qualifyTable(targetSchema, ts.getTable().trim());
        cc.tgtMeta = tgtMeta;
        cc.compiledSource = compiledSource;
        cc.estimatedRows = jr.getWriteRows() != null && jr.getWriteRows().longValue() > 0L
                ? jr.getWriteRows().longValue()
                : (jr.getReadRows() != null ? jr.getReadRows().longValue() : 0L);

        // Determine mappingMode
        boolean hasExplode = ts.getRowExplode() != null && ts.getRowExplode().isEnabled();
        String rc = ts.getRouteCondition();
        boolean hasRouteFilter = !isBlank(rc) && !"true".equalsIgnoreCase(rc.trim());
        if (hasExplode) {
            cc.mappingMode = "ROW_EXPLODE";
        } else if (dsl.getTargets().size() > 1) {
            cc.mappingMode = "1:N";
        } else if (dsl.getSource() != null && !isBlank(dsl.getSource().getMode())
                && !"SINGLE".equalsIgnoreCase(dsl.getSource().getMode().trim())) {
            cc.mappingMode = dsl.getSource().getMode().trim().toUpperCase(Locale.ROOT);
        } else {
            cc.mappingMode = "1:1";
        }

        // Resolve target PK columns
        Map<String, ColumnMeta> tgtByLower = new HashMap<String, ColumnMeta>();
        for (ColumnMeta cm : tgtMeta.getColumns()) {
            tgtByLower.put(cm.getName().toLowerCase(Locale.ROOT), cm);
        }
        List<String> pkCols = new ArrayList<String>();
        if (tgtMeta.getPrimaryKeys() != null && !tgtMeta.getPrimaryKeys().isEmpty()) {
            for (String pk : tgtMeta.getPrimaryKeys()) {
                if (!isBlank(pk) && tgtByLower.containsKey(pk.trim().toLowerCase(Locale.ROOT))) {
                    pkCols.add(tgtByLower.get(pk.trim().toLowerCase(Locale.ROOT)).getName());
                }
            }
        }
        if (pkCols.isEmpty() && ts.getPkStrategy() != null && !isBlank(ts.getPkStrategy().getPkColumn())) {
            String pk = ts.getPkStrategy().getPkColumn().trim();
            ColumnMeta cm = tgtByLower.get(pk.toLowerCase(Locale.ROOT));
            if (cm != null) {
                pkCols.add(cm.getName());
            }
        }
        cc.tgtPkCols = pkCols;
        for (String pk : pkCols) {
            cc.tgtPkColMetas.add(tgtByLower.get(pk.toLowerCase(Locale.ROOT)));
        }

        // Check if every target PK column is a direct mapping from source
        Map<String, MappingJobDsl.FieldMappingSpec> fmByTgtLower = new HashMap<String, MappingJobDsl.FieldMappingSpec>();
        for (MappingJobDsl.FieldMappingSpec fm : MappingJobDsl.effectiveFieldMappings(ts)) {
            fmByTgtLower.put(fm.getTargetCol().trim().toLowerCase(Locale.ROOT), fm);
        }

        boolean allPksDirect = !pkCols.isEmpty();
        List<String> srcPkAliases = new ArrayList<String>(pkCols.size());
        List<ColumnMeta> srcPkMetas = new ArrayList<ColumnMeta>(pkCols.size());
        for (String pk : pkCols) {
            MappingJobDsl.FieldMappingSpec fm = fmByTgtLower.get(pk.toLowerCase(Locale.ROOT));
            if (fm == null) {
                allPksDirect = false;
                break;
            }
            String mode = fm.getMode() != null ? fm.getMode().trim().toUpperCase(Locale.ROOT) : "DIRECT";
            boolean hasTransforms = fm.getTransforms() != null && !fm.getTransforms().isEmpty();
            if (!"DIRECT".equals(mode) || hasTransforms) {
                allPksDirect = false;
                break;
            }
            String sa = resolveSourceAlias(fm.getSourceCol(), srcAliasByLower);
            if (sa == null) {
                allPksDirect = false;
                break;
            }
            srcPkAliases.add(sa);
            srcPkMetas.add(srcMetaByLower.get(sa.toLowerCase(Locale.ROOT)));
        }

        // Select strategy
        if (hasExplode || hasRouteFilter || pkCols.isEmpty()) {
            cc.strategy = STRATEGY_MULTISET_HASH;
        } else if (allPksDirect && pkCols.size() == 1) {
            cc.strategy = STRATEGY_SORT_MERGE_PK;
            cc.srcPkAliases = srcPkAliases;
            cc.srcPkColMetas = srcPkMetas;
        } else if (allPksDirect && pkCols.size() > 1) {
            cc.strategy = STRATEGY_SORT_MERGE_COMPOSITE_PK;
            cc.srcPkAliases = srcPkAliases;
            cc.srcPkColMetas = srcPkMetas;
        } else if (pkCols.size() == 1 && isIdMapEligible(dsl, ts, pkCols.get(0))) {
            cc.strategy = STRATEGY_IDMAP_LOOKUP;
        } else {
            cc.strategy = STRATEGY_MULTISET_HASH;
        }

        cc.pkNumericFlags = new boolean[pkCols.size()];
        for (int i = 0; i < pkCols.size(); i++) {
            ColumnMeta tgtCm = cc.tgtPkColMetas.get(i);
            ColumnMeta srcCm = (i < cc.srcPkColMetas.size()) ? cc.srcPkColMetas.get(i) : null;
            cc.pkNumericFlags[i] = isIntegralOrNumericPk(tgtCm, srcCm);
        }

        // Detect non-deterministic columns (note: if IDMAP_LOOKUP or MULTISET_HASH with idMap, substitutedCtxVar is deterministic)
        String substitutedCtxVar = null;
        if (dsl.getIdMappingOutput() != null && dsl.getIdMappingOutput().isEnabled()
                && !isBlank(dsl.getIdMappingOutput().getDomain())) {
            substitutedCtxVar = extractExactCtxVarName(dsl.getIdMappingOutput().getNewKeyExpr());
        }
        cc.nonDeterministicCols = FullRowVerifyComparator.detectNonDeterministicCols(dsl, ts, substitutedCtxVar);
        return cc;
    }

    private boolean isIdMapEligible(MappingJobDsl dsl, MappingJobDsl.TargetTableSpec ts, String tgtPkCol) {
        MappingJobDsl.IdMappingOutputSpec idOut = dsl.getIdMappingOutput();
        if (idOut == null || !idOut.isEnabled() || isBlank(idOut.getDomain()) || isBlank(idOut.getOldKeyExpr())) {
            return false;
        }
        String newKeyExpr = idOut.getNewKeyExpr() != null ? idOut.getNewKeyExpr().trim() : "";
        for (MappingJobDsl.FieldMappingSpec fm : MappingJobDsl.effectiveFieldMappings(ts)) {
            if (fm.getTargetCol().trim().equalsIgnoreCase(tgtPkCol)) {
                String fmExpr = fm.getExpr() != null ? fm.getExpr().trim() : "";
                if (!newKeyExpr.isEmpty() && newKeyExpr.equals(fmExpr)) {
                    return true;
                }
                // Also eligible if single-target job with ALLOC_AUTO_INC or EXPR PK
                if (dsl.getTargets().size() == 1) {
                    return true;
                }
            }
        }
        return false;
    }

    // =========================================================================
    // 10. SQL, Metadata, Sharding, Diff Buffer & DTO Helpers
    // =========================================================================

    private TableCompareMeta buildTableCompareMeta(
            CandidateContext cc,
            DbDialect tgtDialect,
            List<String> skippedCols,
            FullRowVerifyComparator.CompareOptions opts) {
        List<MappingJobDsl.FieldMappingSpec> mappings = MappingJobDsl.effectiveFieldMappings(cc.targetSpec);
        int n = mappings.size();
        TableCompareMeta meta = new TableCompareMeta();
        meta.colCount = n;
        meta.colNames = new String[n];
        meta.colNamesLower = new String[n];
        meta.colNamesLowerUtf8 = new byte[n][];
        meta.mappingModes = new String[n];
        meta.sourceCols = new String[n];
        meta.skipFlags = new boolean[n];

        Set<String> skippedLower = toLowerSet(skippedCols);
        StringBuilder selectSql = new StringBuilder();
        boolean allDirect = true;
        if (cc.dsl.getContextVars() != null && !cc.dsl.getContextVars().isEmpty()) {
            allDirect = false;
        }
        String rc = cc.targetSpec.getRouteCondition();
        if (!isBlank(rc) && !"true".equalsIgnoreCase(rc.trim())) {
            allDirect = false;
        }
        if (cc.targetSpec.getRowExplode() != null && cc.targetSpec.getRowExplode().isEnabled()) {
            allDirect = false;
        }

        for (int i = 0; i < n; i++) {
            MappingJobDsl.FieldMappingSpec fm = mappings.get(i);
            String col = fm.getTargetCol().trim();
            String mode = fm.getMode() != null ? fm.getMode().trim().toUpperCase(Locale.ROOT) : "DIRECT";
            meta.colNames[i] = col;
            meta.colNamesLower[i] = col.toLowerCase(Locale.ROOT);
            meta.colNamesLowerUtf8[i] = meta.colNamesLower[i].getBytes(StandardCharsets.UTF_8);
            meta.mappingModes[i] = mode;
            meta.sourceCols[i] = fm.getSourceCol();
            meta.skipFlags[i] = opts.isIgnoreNonDeterministic() && skippedLower.contains(meta.colNamesLower[i]);

            if (!meta.skipFlags[i]) {
                boolean hasTransforms = fm.getTransforms() != null && !fm.getTransforms().isEmpty();
                boolean hasDefault = !isBlank(fm.getDefaultVal());
                if (!"DIRECT".equals(mode) || hasTransforms || hasDefault) {
                    allDirect = false;
                }
            }
            if (i > 0) selectSql.append(", ");
            selectSql.append(tgtDialect.sqlQuoter().quoteIdentifier(col));
        }
        meta.pureDirect = allDirect;

        meta.pkColIndices = new int[cc.tgtPkCols.size()];
        for (int p = 0; p < cc.tgtPkCols.size(); p++) {
            String pk = cc.tgtPkCols.get(p);
            int found = -1;
            for (int i = 0; i < n; i++) {
                if (meta.colNames[i].equalsIgnoreCase(pk)) {
                    found = i;
                    break;
                }
            }
            meta.pkColIndices[p] = found;
        }
        meta.targetSelectColsSql = selectSql.toString();
        return meta;
    }

    private Object[] computeExpectedTargetValues(
            RowData srcRow,
            RowSchema srcSchema,
            TableCompareMeta cmpMeta,
            int[] directSrcIndices,
            Object[] expectedBuf,
            MappingJobDsl verifyDsl,
            Map<String, List<ColumnMeta>> targetColMetas,
            DbDialect tgtDialect,
            TransformEngine.TransformContext tCtx,
            TransformEngine.PreparedTransformPlan plan,
            String targetKey) {
        if (cmpMeta.pureDirect && directSrcIndices != null) {
            Object[] vals = expectedBuf != null ? expectedBuf : new Object[cmpMeta.colCount];
            Object[] srcArr = srcRow.getValues();
            for (int i = 0; i < cmpMeta.colCount; i++) {
                int sIdx = directSrcIndices[i];
                vals[i] = (sIdx >= 0 && sIdx < srcArr.length) ? srcArr[sIdx] : null;
            }
            return vals;
        }
        TransformEngine.TransformResult tRes = transformEngine.transformRow(
                srcRow, srcSchema, verifyDsl, targetColMetas, tgtDialect.typeMapper(), tCtx, plan);
        List<TargetRow> emitted = tRes.getRowsByTarget().get(targetKey);
        if (emitted == null || emitted.isEmpty()) {
            return null;
        }
        return emitted.get(0).getValues();
    }

    private int[] resolveDirectSourceIndices(RowSchema srcSchema, TableCompareMeta cmpMeta) {
        int[] indices = new int[cmpMeta.colCount];
        for (int i = 0; i < cmpMeta.colCount; i++) {
            String sc = cmpMeta.sourceCols[i];
            if (isBlank(sc)) {
                indices[i] = -1;
                continue;
            }
            Integer idx = srcSchema.indexOf(sc.trim());
            if (idx == null) {
                int dot = sc.lastIndexOf('.');
                if (dot > 0 && dot < sc.length() - 1) {
                    idx = srcSchema.indexOf(sc.substring(dot + 1).trim());
                }
            }
            indices[i] = idx != null ? idx.intValue() : -1;
        }
        return indices;
    }

    private void recordDiffRow(
            RunningFullVerifyHandle handle,
            TableRunRuntime tr,
            FullVerifyConfig cfg,
            String pkValue,
            String diffType,
            List<FullRowVerifyComparator.FieldDiff> diffs,
            List<MigFullVerifyDiff> buffer) {
        int current = tr.storedDiffCount.incrementAndGet();
        if (current > cfg.getMaxDiffPerTable()) {
            tr.storedDiffCount.decrementAndGet();
            return;
        }
        MigFullVerifyDiff rec = new MigFullVerifyDiff();
        rec.setRunId(handle.runId);
        rec.setTableRunId(tr.entity.getId());
        rec.setBatchId(handle.batchId);
        rec.setTargetTable(tr.entity.getTargetTable());
        rec.setPkValue(truncate(pkValue, 256));
        rec.setDiffType(diffType);
        rec.setDiffColsCount(diffs != null ? diffs.size() : 0);
        rec.setDiffFieldsJson(diffs != null && !diffs.isEmpty() ? writeJsonQuietly(diffs) : "[]");
        rec.setFixStatus("UNFIXED");
        rec.setCreatedAt(LocalDateTime.now());
        buffer.add(rec);
        if (buffer.size() >= DIFF_FLUSH_BATCH_SIZE) {
            flushDiffBuffer(buffer);
        }
    }

    private void flushDiffBuffer(List<MigFullVerifyDiff> buffer) {
        if (buffer == null || buffer.isEmpty()) {
            return;
        }
        SqlSessionFactory factory = this.sqlSessionFactory;
        if (factory != null && buffer.size() > 1) {
            try (SqlSession batchSession = factory.openSession(ExecutorType.BATCH, false)) {
                MigFullVerifyDiffMapper batchMapper = batchSession.getMapper(MigFullVerifyDiffMapper.class);
                for (MigFullVerifyDiff rec : buffer) {
                    batchMapper.insert(rec);
                }
                batchSession.flushStatements();
                batchSession.commit();
                buffer.clear();
                return;
            } catch (Exception ex) {
                log.warn("Batch insert full-verify diffs ({} rows) failed, falling back to row-by-row: {}",
                        Integer.valueOf(buffer.size()), ex.getMessage());
            }
        }
        for (MigFullVerifyDiff rec : buffer) {
            try {
                diffMapper.insert(rec);
            } catch (Exception ex) {
                log.debug("Insert full-verify diff failed: {}", ex.getMessage());
            }
        }
        buffer.clear();
    }

    /**
     * 为跨异构库非数值主键列附加严格二进制排序规则（对齐 Oracle/DM8 字节序与 Java String.compareTo）：
     * - POSTGRESQL / OPENGAUSS: col COLLATE "C"
     * - MYSQL: col COLLATE utf8mb4_bin
     */
    static String formatPkColExpr(String quotedCol, boolean numeric, DbDialect dialect) {
        if (numeric || dialect == null || dialect.dbType() == null) {
            return quotedCol;
        }
        String dt = dialect.dbType().trim().toUpperCase(Locale.ROOT);
        if ("POSTGRESQL".equals(dt) || "OPENGAUSS".equals(dt)) {
            return quotedCol + " COLLATE \"C\"";
        }
        if ("MYSQL".equals(dt)) {
            return quotedCol + " COLLATE utf8mb4_bin";
        }
        return quotedCol;
    }

    private BoundsInfo querySinglePkBounds(
            Connection conn, DbDialect dialect, String fromClause, String pkCol,
            boolean numeric, RunningFullVerifyHandle handle) throws SQLException {
        String qPk = dialect.sqlQuoter().quoteIdentifier(pkCol);
        String pkExpr = formatPkColExpr(qPk, numeric, dialect);
        String sql = "SELECT MIN(" + pkExpr + "), MAX(" + pkExpr + "), COUNT(*) FROM " + fromClause;
        BoundsInfo b = new BoundsInfo();
        Statement st = null;
        ResultSet rs = null;
        try {
            st = conn.createStatement();
            applyQueryTimeout(st);
            handle.registerStatement(st);
            rs = st.executeQuery(sql);
            if (rs.next()) {
                b.minPk = FullRowVerifyComparator.formatPkValue(rs.getObject(1), numeric);
                b.maxPk = FullRowVerifyComparator.formatPkValue(rs.getObject(2), numeric);
                b.count = rs.getLong(3);
            }
        } finally {
            closeQuietly(rs);
            unregisterAndClose(handle, st);
        }
        return b;
    }

    private long queryTableCount(Connection conn, String fromClause, RunningFullVerifyHandle handle) throws SQLException {
        String sql = "SELECT COUNT(*) FROM " + fromClause;
        Statement st = null;
        ResultSet rs = null;
        try {
            st = conn.createStatement();
            applyQueryTimeout(st);
            handle.registerStatement(st);
            rs = st.executeQuery(sql);
            return rs.next() ? rs.getLong(1) : 0L;
        } finally {
            closeQuietly(rs);
            unregisterAndClose(handle, st);
        }
    }

    private List<PkShardState> buildSinglePkShards(
            Connection srcConn, Connection tgtConn,
            DbDialect srcDialect, DbDialect tgtDialect,
            CandidateContext cc,
            BoundsInfo srcBounds, BoundsInfo tgtBounds,
            int requestedShards,
            RunningFullVerifyHandle handle) {
        boolean numeric = cc.pkNumericFlags[0];
        String loStr;
        String hiStr;
        if (numeric) {
            BigInteger lo = minBigInt(toBigInteger(srcBounds.minPk), toBigInteger(tgtBounds.minPk));
            BigInteger hi = maxBigInt(toBigInteger(srcBounds.maxPk), toBigInteger(tgtBounds.maxPk));
            if (lo == null || hi == null) {
                return Collections.emptyList();
            }
            loStr = lo.toString();
            hiStr = hi.toString();
            if (requestedShards <= 1 || lo.compareTo(hi) >= 0) {
                return Collections.singletonList(new PkShardState(0, loStr, hiStr, true, true));
            }
        } else {
            loStr = minString(srcBounds.minPk, tgtBounds.minPk);
            hiStr = maxString(srcBounds.maxPk, tgtBounds.maxPk);
            if (loStr == null || hiStr == null) {
                return Collections.emptyList();
            }
            if (requestedShards <= 1 || loStr.equals(hiStr)) {
                return Collections.singletonList(new PkShardState(0, loStr, hiStr, true, true));
            }
        }

        // For >50,000 rows and multi-shard requests, attempt lightweight equi-frequency quantile sampling
        // (fixes skewed numeric PKs and enables parallel multi-shard streaming on string PKs).
        long maxCount = Math.max(srcBounds.count, tgtBounds.count);
        if (maxCount > quantileShardThreshold && requestedShards > 1) {
            List<PkShardState> quantileShards = tryBuildQuantileShards(
                    srcConn, tgtConn, srcDialect, tgtDialect, cc,
                    srcBounds, tgtBounds, loStr, hiStr, numeric, requestedShards, handle);
            if (quantileShards != null && !quantileShards.isEmpty()) {
                return quantileShards;
            }
        }

        if (numeric) {
            BigInteger lo = new BigInteger(loStr);
            BigInteger hi = new BigInteger(hiStr);
            BigInteger span = hi.subtract(lo).add(BigInteger.ONE);
            int actual = (span.compareTo(BigInteger.valueOf(requestedShards)) < 0)
                    ? span.intValue() : requestedShards;
            if (actual <= 1) {
                return Collections.singletonList(new PkShardState(0, loStr, hiStr, true, true));
            }
            BigInteger cnt = BigInteger.valueOf(actual);
            List<PkShardState> out = new ArrayList<PkShardState>(actual);
            for (int i = 0; i < actual; i++) {
                BigInteger sLo = lo.add(span.multiply(BigInteger.valueOf(i)).divide(cnt));
                BigInteger sHi = (i == actual - 1)
                        ? hi
                        : lo.add(span.multiply(BigInteger.valueOf(i + 1)).divide(cnt)).subtract(BigInteger.ONE);
                out.add(new PkShardState(i, sLo.toString(), sHi.toString(), true, true));
            }
            return out;
        }
        return Collections.singletonList(new PkShardState(0, loStr, hiStr, true, true));
    }

    private List<PkShardState> tryBuildQuantileShards(
            Connection srcConn, Connection tgtConn,
            DbDialect srcDialect, DbDialect tgtDialect,
            CandidateContext cc,
            BoundsInfo srcBounds, BoundsInfo tgtBounds,
            String loStr, String hiStr,
            boolean numeric, int requestedShards,
            RunningFullVerifyHandle handle) {
        try {
            // Prefer sampling target table (physical indexed table) unless target has far fewer rows than source
            boolean useTarget = tgtBounds.count > 0L && tgtBounds.count >= Math.max(1000L, srcBounds.count / 4L);
            Connection sampleConn = useTarget ? tgtConn : srcConn;
            DbDialect sampleDialect = useTarget ? tgtDialect : srcDialect;
            String fromClause = useTarget ? cc.qualifiedTgt : ("(" + cc.compiledSource.getSql() + "\n) v_src");
            String pkCol = useTarget ? cc.tgtPkCols.get(0) : cc.srcPkAliases.get(0);
            long totalRows = useTarget ? tgtBounds.count : srcBounds.count;
            if (totalRows < (long) requestedShards * 4L) {
                return null;
            }

            String qPk = sampleDialect.sqlQuoter().quoteIdentifier(pkCol);
            String pkExpr = formatPkColExpr(qPk, numeric, sampleDialect);
            String dt = sampleDialect.dbType() != null ? sampleDialect.dbType().trim().toUpperCase(Locale.ROOT) : "";

            List<String> splitPoints = null;
            // 1. Fast block-level sampling on physical table for PG/openGauss (milliseconds even on 40M rows)
            if (useTarget && ("POSTGRESQL".equals(dt) || "OPENGAUSS".equals(dt))) {
                splitPoints = sampleQuantilesViaBlockSample(
                        sampleConn, qPk, fromClause, totalRows, numeric, requestedShards, handle,
                        "TABLESAMPLE SYSTEM");
            } else if (useTarget && "ORACLE".equals(dt)) {
                splitPoints = sampleQuantilesViaBlockSample(
                        sampleConn, qPk, fromClause, totalRows, numeric, requestedShards, handle,
                        "SAMPLE BLOCK");
            }
            // 2. Universal lightweight index-offset probe fallback (MySQL/H2/DM8/Oracle/PG/openGauss)
            if (splitPoints == null || splitPoints.isEmpty()) {
                splitPoints = sampleQuantilesViaOffsetProbes(
                        sampleConn, dt, qPk, pkExpr, fromClause, totalRows, numeric, requestedShards, handle);
            }
            if (splitPoints == null || splitPoints.isEmpty()) {
                return null;
            }
            return buildShardsFromSplitPoints(loStr, hiStr, splitPoints, numeric);
        } catch (Exception ex) {
            log.debug("Quantile shard sampling skipped for table {}: {}", cc.targetSpec.getTable(), ex.getMessage());
            return null;
        }
    }

    private List<String> sampleQuantilesViaBlockSample(
            Connection conn, String qPk, String qualifiedTable, long totalRows,
            boolean numeric, int requestedShards, RunningFullVerifyHandle handle, String sampleClause) {
        double targetSamples = Math.min(4096.0, Math.max(512.0, requestedShards * 256.0));
        double pct = Math.min(10.0, Math.max(0.01, (targetSamples * 100.0) / Math.max(1L, totalRows)));
        String sql = "SELECT " + qPk + " FROM " + qualifiedTable + " " + sampleClause
                + "(" + String.format(Locale.ROOT, "%.4f", Double.valueOf(pct)) + ")";
        List<String> samples = new ArrayList<String>();
        Statement st = null;
        ResultSet rs = null;
        try {
            st = conn.createStatement();
            try { st.setQueryTimeout(QUANTILE_QUERY_TIMEOUT_SECONDS); } catch (Exception ignored) {}
            try { st.setMaxRows(8192); } catch (Exception ignored) {}
            handle.registerStatement(st);
            rs = st.executeQuery(sql);
            while (rs.next()) {
                String v = FullRowVerifyComparator.formatPkValue(rs.getObject(1), numeric);
                if (v != null) {
                    samples.add(v);
                }
            }
        } catch (Exception ex) {
            return null;
        } finally {
            closeQuietly(rs);
            unregisterAndClose(handle, st);
        }
        if (samples.size() < requestedShards * 2) {
            return null;
        }
        Collections.sort(samples, (a, b) -> FullRowVerifyComparator.compareSinglePk(a, b, numeric));
        List<String> splits = new ArrayList<String>(requestedShards - 1);
        int n = samples.size();
        for (int i = 1; i < requestedShards; i++) {
            int idx = (int) (((long) i * (long) n) / (long) requestedShards);
            if (idx >= 0 && idx < n) {
                splits.add(samples.get(idx));
            }
        }
        return splits;
    }

    private List<String> sampleQuantilesViaOffsetProbes(
            Connection conn, String dt, String qPk, String pkExpr, String fromClause,
            long totalRows, boolean numeric, int requestedShards, RunningFullVerifyHandle handle) {
        boolean useAnsiFetch = "ORACLE".equals(dt) || "DM8".equals(dt);
        List<String> splits = new ArrayList<String>(requestedShards - 1);
        for (int i = 1; i < requestedShards; i++) {
            long offset = (totalRows * (long) i) / (long) requestedShards;
            if (offset <= 0L || offset >= totalRows) {
                continue;
            }
            String sql = useAnsiFetch
                    ? ("SELECT " + qPk + " FROM " + fromClause + " ORDER BY " + pkExpr
                            + " ASC OFFSET " + offset + " ROWS FETCH NEXT 1 ROWS ONLY")
                    : ("SELECT " + qPk + " FROM " + fromClause + " ORDER BY " + pkExpr
                            + " ASC LIMIT 1 OFFSET " + offset);
            Statement st = null;
            ResultSet rs = null;
            try {
                st = conn.createStatement();
                try { st.setQueryTimeout(QUANTILE_QUERY_TIMEOUT_SECONDS); } catch (Exception ignored) {}
                handle.registerStatement(st);
                rs = st.executeQuery(sql);
                if (rs.next()) {
                    String v = FullRowVerifyComparator.formatPkValue(rs.getObject(1), numeric);
                    if (v != null) {
                        splits.add(v);
                    }
                }
            } catch (Exception ex) {
                return null;
            } finally {
                closeQuietly(rs);
                unregisterAndClose(handle, st);
            }
        }
        return splits;
    }

    static List<PkShardState> buildShardsFromSplitPoints(
            String loStr, String hiStr, List<String> rawSplits, boolean numeric) {
        List<String> valid = new ArrayList<String>(rawSplits.size());
        for (String sp : rawSplits) {
            if (sp != null
                    && FullRowVerifyComparator.compareSinglePk(loStr, sp, numeric) < 0
                    && FullRowVerifyComparator.compareSinglePk(sp, hiStr, numeric) < 0) {
                valid.add(sp);
            }
        }
        if (valid.isEmpty()) {
            return null;
        }
        Collections.sort(valid, (a, b) -> FullRowVerifyComparator.compareSinglePk(a, b, numeric));
        List<String> dedup = new ArrayList<String>(valid.size());
        for (String sp : valid) {
            if (dedup.isEmpty() || FullRowVerifyComparator.compareSinglePk(dedup.get(dedup.size() - 1), sp, numeric) < 0) {
                dedup.add(sp);
            }
        }
        if (dedup.isEmpty()) {
            return null;
        }
        List<PkShardState> shards = new ArrayList<PkShardState>(dedup.size() + 1);
        shards.add(new PkShardState(0, loStr, dedup.get(0), true, true));
        for (int i = 0; i < dedup.size() - 1; i++) {
            shards.add(new PkShardState(i + 1, dedup.get(i), dedup.get(i + 1), false, true));
        }
        shards.add(new PkShardState(dedup.size(), dedup.get(dedup.size() - 1), hiStr, false, true));
        return shards;
    }

    static String buildTupleGtPredicate(
            List<String> colExprs,
            String[] lastTuple,
            boolean[] numericFlags,
            List<ColumnMeta> colMetas,
            List<Object> bindOut) {
        if (colExprs.size() == 1) {
            bindOut.add(parsePkParam(lastTuple[0], numericFlags[0], colMetas.get(0)));
            return "(" + colExprs.get(0) + " > ?)";
        }
        // Leading-column range prefix (c0 >= ?) lets DB optimizer use composite index range scan before OR filter:
        // (c0 >= ? AND ((c0 > ?) OR (c0 = ? AND c1 > ?) OR (c0 = ? AND c1 = ? AND c2 > ?) ...))
        StringBuilder sb = new StringBuilder("(");
        sb.append(colExprs.get(0)).append(" >= ? AND (");
        bindOut.add(parsePkParam(lastTuple[0], numericFlags[0], colMetas.get(0)));
        for (int i = 0; i < colExprs.size(); i++) {
            if (i > 0) sb.append(" OR ");
            sb.append("(");
            for (int j = 0; j < i; j++) {
                sb.append(colExprs.get(j)).append(" = ? AND ");
                bindOut.add(parsePkParam(lastTuple[j], numericFlags[j], colMetas.get(j)));
            }
            sb.append(colExprs.get(i)).append(" > ?)");
            bindOut.add(parsePkParam(lastTuple[i], numericFlags[i], colMetas.get(i)));
        }
        sb.append("))");
        return sb.toString();
    }

    private MappingJobDsl buildReadOnlyVerifyDsl(MappingJobDsl original, String idMapDomain, String oldKeyExpr) {
        try {
            String json = objectMapper.writeValueAsString(original);
            MappingJobDsl copy = objectMapper.readValue(json, MappingJobDsl.class);
            String substitutedCtxVar = null;
            if (copy.getIdMappingOutput() != null) {
                if (!isBlank(idMapDomain) && !isBlank(oldKeyExpr)) {
                    substitutedCtxVar = extractExactCtxVarName(copy.getIdMappingOutput().getNewKeyExpr());
                }
                // CRITICAL: disable idMappingOutput during verification so TransformEngine NEVER mutates IdMapStore!
                copy.getIdMappingOutput().setEnabled(false);
            }
            if (substitutedCtxVar != null && copy.getContextVars() != null) {
                String escapedDomain = idMapDomain.replace("'", "\\'");
                for (MappingJobDsl.ContextVarSpec cv : copy.getContextVars()) {
                    if (cv != null && substitutedCtxVar.equals(cv.getName() != null ? cv.getName().trim() : null)) {
                        cv.setExpr("idLookup('" + escapedDomain + "', " + oldKeyExpr.trim() + ")");
                    }
                }
            }
            return copy;
        } catch (Exception ex) {
            throw new BizException(ErrorCode.ENGINE_ERR, "构造只读核验 DSL 副本失败: " + ex.getMessage(), ex);
        }
    }

    private String buildRowSamplePreview(Object[] vals, TableCompareMeta cmpMeta,
                                         FullRowVerifyComparator.CompareOptions opts) {
        Map<String, String> preview = new LinkedHashMap<String, String>();
        int added = 0;
        for (int i = 0; i < cmpMeta.colCount && added < 8; i++) {
            if (cmpMeta.skipFlags[i]) continue;
            preview.put(cmpMeta.colNames[i], FullRowVerifyComparator.formatDisplayValue(vals[i], opts));
            added++;
        }
        return writeJsonQuietly(preview);
    }

    private boolean prepareStreamingConnection(Connection conn, DbDialect dialect) {
        boolean prevAuto = true;
        try {
            prevAuto = conn.getAutoCommit();
            String dt = dialect != null && dialect.dbType() != null ? dialect.dbType().toUpperCase(Locale.ROOT) : "";
            if ("POSTGRESQL".equals(dt) || "OPENGAUSS".equals(dt)) {
                if (prevAuto) {
                    conn.setAutoCommit(false);
                }
            }
        } catch (SQLException ignored) {
        }
        return prevAuto;
    }

    private void restoreAutoCommit(Connection conn, boolean prevAuto, boolean normalExit) {
        if (conn == null) return;
        try {
            if (!conn.getAutoCommit()) {
                if (!normalExit) {
                    try {
                        conn.rollback();
                    } catch (SQLException ignored) {
                    }
                } else {
                    try {
                        conn.commit();
                    } catch (SQLException ignored) {
                    }
                }
            }
            if (conn.getAutoCommit() != prevAuto) {
                conn.setAutoCommit(prevAuto);
            }
        } catch (SQLException ignored) {
        }
    }

    private void configureStreamingStatement(PreparedStatement ps, DbDialect dialect, RunningFullVerifyHandle handle) {
        handle.registerStatement(ps);
        applyQueryTimeout(ps);
        try {
            ps.setFetchDirection(ResultSet.FETCH_FORWARD);
        } catch (Exception ignored) {
        }
        try {
            String dt = dialect != null && dialect.dbType() != null ? dialect.dbType().toUpperCase(Locale.ROOT) : "";
            if ("MYSQL".equals(dt)) {
                ps.setFetchSize(Integer.MIN_VALUE);
            } else {
                ps.setFetchSize(STREAM_FETCH_SIZE);
            }
        } catch (Exception ignored) {
        }
    }

    private BizException buildActiveRunBusyException(RunningFullVerifyHandle existing) {
        String operatorName = resolveOperatorName(existing.clientIp);
        String who = !isBlank(operatorName)
                ? (operatorName + " (" + existing.clientIp + ")")
                : existing.clientIp;
        double progressPct = existing.computeProgressPercent();
        String elapsedStr = formatDuration(existing.getElapsedMs());
        return new BizException(ErrorCode.INVALID_PARAM, String.format(
                "当前已有全量精校任务正在运行（发起人：%s，批次：%s，当前进度：%.1f%%，已运行：%s），全平台同一时刻仅允许 1 个精校任务运行，请等待完成后再启动",
                who,
                existing.batchNo,
                Double.valueOf(progressPct),
                elapsedStr));
    }

    private String resolveOperatorName(String clientIp) {
        if (operatorDirectoryService == null || isBlank(clientIp)) {
            return null;
        }
        return operatorDirectoryService.resolveName(clientIp);
    }

    private FullVerifyRunSummary toRunSummary(MigFullVerifyRun r, RunningFullVerifyHandle live) {
        FullVerifyRunSummary s = new FullVerifyRunSummary();
        s.setId(r.getId());
        s.setProjectId(r.getProjectId());
        s.setBatchId(r.getBatchId());
        s.setBatchNo(r.getBatchNo());
        s.setScopeMode(r.getScopeMode());
        s.setStatus(live != null ? live.status : r.getStatus());
        s.setYieldOnMigration(r.getYieldOnMigration());
        s.setPauseReason(live != null ? live.pauseReason : r.getPauseReason());
        s.setPauseCount(live != null ? live.pauseCount.get() : safeInt(r.getPauseCount()));
        s.setPausedDurationMs(live != null ? live.getEffectivePausedMs() : safeLong(r.getPausedDurationMs()));
        s.setClientIp(r.getClientIp());
        s.setOperatorName(resolveOperatorName(r.getClientIp()));
        s.setTableTotal(safeInt(r.getTableTotal()));
        s.setTableDone(live != null ? live.tableDone.get() : safeInt(r.getTableDone()));
        s.setTablePassed(safeInt(r.getTablePassed()));
        s.setTableDiff(safeInt(r.getTableDiff()));
        s.setTableFailed(safeInt(r.getTableFailed()));
        s.setTotalSourceRows(safeLong(r.getTotalSourceRows()));
        s.setTotalTargetRows(safeLong(r.getTotalTargetRows()));
        long checked = live != null ? live.checkedRows.get() : safeLong(r.getCheckedRows());
        s.setCheckedRows(checked);
        s.setDiffRows(live != null ? live.diffRows.get() : safeLong(r.getDiffRows()));
        long elapsed = live != null ? live.getElapsedMs() : computeElapsedBetween(r.getStartTime(), r.getEndTime());
        s.setElapsedMs(elapsed);
        s.setRowsPerSecond(computeRowsPerSec(checked, elapsed, s.getPausedDurationMs()));
        s.setErrorMsg(r.getErrorMsg());
        s.setStartTime(r.getStartTime());
        s.setEndTime(r.getEndTime());
        s.setCreatedAt(r.getCreatedAt());
        return s;
    }

    private FullVerifyRunDetail buildRunDetail(MigFullVerifyRun r, String projectName,
                                               List<MigFullVerifyTable> tables,
                                               RunningFullVerifyHandle live) {
        FullVerifyRunDetail d = new FullVerifyRunDetail();
        d.setId(r.getId());
        d.setProjectId(r.getProjectId());
        d.setProjectName(projectName);
        d.setBatchId(r.getBatchId());
        d.setBatchNo(r.getBatchNo());
        d.setScopeMode(r.getScopeMode());
        d.setStatus(live != null ? live.status : r.getStatus());
        d.setYieldOnMigration(r.getYieldOnMigration());
        d.setPauseReason(live != null ? live.pauseReason : r.getPauseReason());
        d.setPauseCount(live != null ? live.pauseCount.get() : safeInt(r.getPauseCount()));
        d.setPausedDurationMs(live != null ? live.getEffectivePausedMs() : safeLong(r.getPausedDurationMs()));
        d.setClientIp(r.getClientIp());
        d.setOperatorName(resolveOperatorName(r.getClientIp()));
        d.setTableTotal(safeInt(r.getTableTotal()));
        d.setTableDone(live != null ? live.tableDone.get() : safeInt(r.getTableDone()));
        d.setTablePassed(safeInt(r.getTablePassed()));
        d.setTableDiff(safeInt(r.getTableDiff()));
        d.setTableFailed(safeInt(r.getTableFailed()));
        d.setConfigJson(r.getConfigJson());
        d.setErrorMsg(r.getErrorMsg());
        d.setStartTime(r.getStartTime());
        d.setEndTime(r.getEndTime());
        d.setCreatedAt(r.getCreatedAt());

        long sumSrc = 0L;
        long sumTgt = 0L;
        long sumChecked = 0L;
        long sumDiff = 0L;
        List<FullVerifyTableDetail> tblDetails = new ArrayList<FullVerifyTableDetail>(tables.size());
        for (MigFullVerifyTable t : tables) {
            TableRunRuntime trt = live != null ? live.tableRuntimes.get(t.getId()) : null;
            FullVerifyTableDetail td = new FullVerifyTableDetail();
            td.setId(t.getId());
            td.setRunId(t.getRunId());
            td.setBatchId(t.getBatchId());
            td.setJobRunId(t.getJobRunId());
            td.setJobCode(t.getJobCode());
            td.setTargetTable(t.getTargetTable());
            td.setStrategy(t.getStrategy());
            td.setStrategyLabel(strategyLabel(t.getStrategy()));
            td.setStatus(trt != null ? trt.status : t.getStatus());
            td.setShardTotal(trt != null ? trt.shardTotal.get() : safeInt(t.getShardTotal()));
            td.setShardDone(trt != null ? trt.shardDone.get() : safeInt(t.getShardDone()));
            long sr = trt != null ? trt.sourceRows.get() : safeLong(t.getSourceRows());
            long trw = trt != null ? trt.targetRows.get() : safeLong(t.getTargetRows());
            long cr = trt != null ? trt.checkedRows.get() : safeLong(t.getCheckedRows());
            long mr = trt != null ? trt.missingRows.get() : safeLong(t.getMissingRows());
            long er = trt != null ? trt.extraRows.get() : safeLong(t.getExtraRows());
            long mm = trt != null ? trt.mismatchRows.get() : safeLong(t.getMismatchRows());
            int stored = trt != null ? trt.storedDiffCount.get() : safeInt(t.getStoredDiffCount());
            long totalTblDiff = mr + er + mm;

            td.setSourceRows(sr);
            td.setTargetRows(trw);
            td.setCheckedRows(cr);
            td.setMissingRows(mr);
            td.setExtraRows(er);
            td.setMismatchRows(mm);
            td.setDiffRows(totalTblDiff);
            td.setStoredDiffCount(stored);
            td.setDiffTruncated(totalTblDiff > (long) stored);
            td.setSkippedCols(parseStringListQuietly(t.getSkippedColsJson()));
            td.setElapsedMs(safeLong(t.getElapsedMs()));
            td.setErrorMsg(t.getErrorMsg());
            td.setStartTime(t.getStartTime());
            td.setEndTime(t.getEndTime());
            tblDetails.add(td);

            sumSrc += sr;
            sumTgt += trw;
            sumChecked += cr;
            sumDiff += totalTblDiff;
        }
        d.setTables(tblDetails);
        d.setTotalSourceRows(live != null ? sumSrc : safeLong(r.getTotalSourceRows()));
        d.setTotalTargetRows(live != null ? sumTgt : safeLong(r.getTotalTargetRows()));
        long checked = live != null ? live.checkedRows.get() : safeLong(r.getCheckedRows());
        long diffRows = live != null ? live.diffRows.get() : safeLong(r.getDiffRows());
        long estTotal = live != null ? live.totalEstimatedRows.get() : Math.max(d.getTotalSourceRows(), d.getTotalTargetRows());
        d.setCheckedRows(checked);
        d.setDiffRows(diffRows);
        d.setTotalEstimatedRows(estTotal);

        long elapsed = live != null ? live.getElapsedMs() : computeElapsedBetween(r.getStartTime(), r.getEndTime());
        double rps = computeRowsPerSec(checked, elapsed, d.getPausedDurationMs());
        d.setElapsedMs(elapsed);
        d.setRowsPerSecond(rps);
        if (live != null && rps > 0.0 && estTotal > checked) {
            d.setEtaSeconds((long) Math.ceil((estTotal - checked) / rps));
        } else {
            d.setEtaSeconds(0L);
        }
        return d;
    }

    private FullVerifyDiffItem toDiffItem(MigFullVerifyDiff rec) {
        FullVerifyDiffItem item = new FullVerifyDiffItem();
        item.setId(rec.getId());
        item.setRunId(rec.getRunId());
        item.setTableRunId(rec.getTableRunId());
        item.setBatchId(rec.getBatchId());
        item.setTargetTable(rec.getTargetTable());
        item.setPkValue(rec.getPkValue());
        item.setDiffType(rec.getDiffType());
        item.setDiffColsCount(safeInt(rec.getDiffColsCount()));
        item.setDiffFieldsJson(rec.getDiffFieldsJson());
        item.setDiffFields(parseFieldDiffListQuietly(rec.getDiffFieldsJson()));
        item.setFixStatus(rec.getFixStatus());
        item.setCreatedAt(rec.getCreatedAt());
        return item;
    }

    private FullVerifyConfig normalizeConfig(FullVerifyStartReq req) {
        FullVerifyConfig cfg = new FullVerifyConfig();
        if (req == null) {
            return cfg;
        }
        if (req.getParallelTables() != null) {
            cfg.setParallelTables(clamp(req.getParallelTables().intValue(), 1, 8));
        }
        if (req.getShardsPerTable() != null) {
            cfg.setShardsPerTable(clamp(req.getShardsPerTable().intValue(), 1, 16));
        }
        if (req.getMaxDiffPerTable() != null) {
            cfg.setMaxDiffPerTable(clamp(req.getMaxDiffPerTable().intValue(), 100, MAX_ALLOWED_DIFF_PER_TABLE));
        }
        if (req.getIgnoreNonDeterministic() != null) {
            cfg.setIgnoreNonDeterministic(req.getIgnoreNonDeterministic().booleanValue());
        }
        if (req.getNumericTolerance() != null && req.getNumericTolerance().compareTo(BigDecimal.ZERO) >= 0) {
            cfg.setNumericTolerance(req.getNumericTolerance());
        }
        if (req.getIgnoreTimestampTrailingZeros() != null) {
            cfg.setIgnoreTimestampTrailingZeros(req.getIgnoreTimestampTrailingZeros().booleanValue());
        }
        if (!isBlank(req.getYieldOnMigration())) {
            String y = req.getYieldOnMigration().trim().toUpperCase(Locale.ROOT);
            if (YIELD_THROTTLE.equals(y)) {
                cfg.setYieldOnMigration(YIELD_THROTTLE);
            } else {
                cfg.setYieldOnMigration(YIELD_PAUSE);
            }
        }
        return cfg;
    }

    private MigExecBatch requireBatch(Long batchId) {
        MigExecBatch batch = batchMapper.selectById(batchId);
        if (batch == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "迁移批次不存在: " + batchId);
        }
        return batch;
    }

    private MigFullVerifyRun requireRun(Long batchId, Long runId) {
        MigFullVerifyRun run = runMapper.selectById(runId);
        if (run == null || (batchId != null && !batchId.equals(run.getBatchId()))) {
            throw new BizException(ErrorCode.NOT_FOUND, "全量精校记录不存在: " + runId);
        }
        return run;
    }

    private MigFullVerifyTable requireTableRun(Long runId, Long tableRunId) {
        MigFullVerifyTable tbl = tableMapper.selectById(tableRunId);
        if (tbl == null || !runId.equals(tbl.getRunId())) {
            throw new BizException(ErrorCode.NOT_FOUND, "全量精校表记录不存在: " + tableRunId);
        }
        return tbl;
    }

    private Map<String, List<ColumnMeta>> buildTargetColMetasMap(
            CandidateContext cc, String defaultSchema, Long tgtDsId) {
        Map<String, List<ColumnMeta>> map = new LinkedHashMap<String, List<ColumnMeta>>();
        String matchedKey = cc.targetSpec.getTargetId() != null ? cc.targetSpec.getTargetId() : cc.targetSpec.getTable();
        for (MappingJobDsl.TargetTableSpec ts : cc.dsl.getTargets()) {
            if (ts == null || isBlank(ts.getTable())) continue;
            String k = ts.getTargetId() != null ? ts.getTargetId() : ts.getTable();
            if (k.equals(matchedKey)) {
                map.put(k, cc.tgtMeta.getColumns());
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
            byLower.put(c.getName().toLowerCase(Locale.ROOT), c);
        }
        List<MappingJobDsl.FieldMappingSpec> eff = MappingJobDsl.effectiveFieldMappings(ts);
        List<ColumnMeta> out = new ArrayList<ColumnMeta>(eff.size());
        for (MappingJobDsl.FieldMappingSpec fm : eff) {
            String col = fm.getTargetCol().trim();
            ColumnMeta cm = byLower.get(col.toLowerCase(Locale.ROOT));
            if (cm == null) {
                cm = new ColumnMeta();
                cm.setName(col);
            }
            out.add(cm);
        }
        return out;
    }

    private static String[] extractSourcePkTuple(RowData row, int[] pkIndices, boolean[] numFlags) {
        String[] tuple = new String[pkIndices.length];
        Object[] srcArr = row.getValues();
        for (int i = 0; i < pkIndices.length; i++) {
            Object v = (pkIndices[i] >= 0 && pkIndices[i] < srcArr.length) ? srcArr[pkIndices[i]] : null;
            tuple[i] = FullRowVerifyComparator.formatPkValue(v, numFlags[i]);
        }
        return tuple;
    }

    private static String[] extractTargetPkTuple(Object[] vals, int[] pkIndices, boolean[] numFlags) {
        String[] tuple = new String[pkIndices.length];
        for (int i = 0; i < pkIndices.length; i++) {
            Object v = (pkIndices[i] >= 0 && pkIndices[i] < vals.length) ? vals[pkIndices[i]] : null;
            tuple[i] = FullRowVerifyComparator.formatPkValue(v, numFlags[i]);
        }
        return tuple;
    }

    private static String[] splitCompositePk(String pkValue, int expectedParts) {
        return FullRowVerifyComparator.parseCompositePk(pkValue, expectedParts);
    }

    private static RowData readRowData(ResultSet rs, RowSchema schema) throws Exception {
        int cnt = schema.size();
        RowData rd = new RowData(cnt);
        for (int i = 0; i < cnt; i++) {
            rd.set(i, readCellValue(rs, i + 1));
        }
        return rd;
    }

    private static Object[] readTargetRowValues(ResultSet rs, int colCount) throws Exception {
        return readTargetRowValuesInto(rs, new Object[colCount]);
    }

    private static Object[] readTargetRowValuesInto(ResultSet rs, Object[] targetBuf) throws Exception {
        for (int i = 0; i < targetBuf.length; i++) {
            targetBuf[i] = readCellValue(rs, i + 1);
        }
        return targetBuf;
    }

    private static Object readCellValue(ResultSet rs, int colIndex) throws Exception {
        Object v = rs.getObject(colIndex);
        if (v == null
                || v instanceof String
                || v instanceof Number
                || v instanceof Timestamp
                || v instanceof Date
                || v instanceof Boolean) {
            return v;
        }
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

    private static RowSchema buildRowSchemaFromResultSet(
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

    private static int resolvePkIndex(RowSchema schema, String colAlias) {
        if (schema == null || isBlank(colAlias)) return -1;
        Integer idx = schema.indexOf(colAlias);
        return idx != null ? idx.intValue() : -1;
    }

    private static int resolveOldKeyDirectIndex(RowSchema schema, String oldKeyExpr) {
        if (schema == null || isBlank(oldKeyExpr)) return -1;
        String t = oldKeyExpr.trim();
        Integer idx = schema.indexOf(t);
        if (idx != null) return idx.intValue();
        int dot = t.lastIndexOf('.');
        if (dot > 0 && dot < t.length() - 1) {
            idx = schema.indexOf(t.substring(dot + 1).trim());
            if (idx != null) return idx.intValue();
        }
        return -1;
    }

    private static ColumnMeta findSourceColMeta(SourceSqlBuilder.CompiledSourceSql compiled, String alias) {
        if (compiled == null || alias == null || compiled.getColumnAliases() == null || compiled.getColumnMetas() == null) {
            return null;
        }
        int n = Math.min(compiled.getColumnAliases().size(), compiled.getColumnMetas().size());
        for (int i = 0; i < n; i++) {
            if (alias.equalsIgnoreCase(compiled.getColumnAliases().get(i))) {
                return compiled.getColumnMetas().get(i);
            }
        }
        return null;
    }

    private static Map<String, String> buildSrcAliasLookup(SourceSqlBuilder.CompiledSourceSql compiled) {
        Map<String, String> map = new HashMap<String, String>();
        if (compiled.getColumnAliases() != null) {
            for (String a : compiled.getColumnAliases()) {
                String phys = compiled.resolvePhysicalAlias(a);
                map.put(a.toLowerCase(Locale.ROOT), phys);
                if (phys != null && !phys.equalsIgnoreCase(a)) {
                    map.putIfAbsent(phys.toLowerCase(Locale.ROOT), phys);
                }
                int dot = a.lastIndexOf('.');
                if (dot > 0 && dot < a.length() - 1) {
                    map.putIfAbsent(a.substring(dot + 1).toLowerCase(Locale.ROOT), phys);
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
                    map.put(alias.toLowerCase(Locale.ROOT), cm);
                    String phys = compiled.resolvePhysicalAlias(alias);
                    if (phys != null) {
                        map.put(phys.toLowerCase(Locale.ROOT), cm);
                    }
                }
            }
        }
        return map;
    }

    private static String resolveSourceAlias(String sourceCol, Map<String, String> lookup) {
        if (isBlank(sourceCol)) return null;
        String exact = lookup.get(sourceCol.trim().toLowerCase(Locale.ROOT));
        if (exact != null) return exact;
        int dot = sourceCol.lastIndexOf('.');
        if (dot > 0 && dot < sourceCol.length() - 1) {
            return lookup.get(sourceCol.substring(dot + 1).trim().toLowerCase(Locale.ROOT));
        }
        return null;
    }

    private static boolean isIntegralOrNumericPk(ColumnMeta tgtPk, ColumnMeta srcPk) {
        if (!isNumericColMeta(tgtPk)) return false;
        if (srcPk != null && srcPk.getCanonicalType() != null) {
            return isNumericColMeta(srcPk);
        }
        return true;
    }

    private static boolean isNumericColMeta(ColumnMeta cm) {
        if (cm == null || cm.getCanonicalType() == null) return false;
        CanonicalType ct = cm.getCanonicalType();
        return ct == CanonicalType.TINYINT || ct == CanonicalType.SMALLINT
                || ct == CanonicalType.INT || ct == CanonicalType.BIGINT
                || (ct == CanonicalType.DECIMAL && cm.getScale() == 0);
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

    private static String extractExactCtxVarName(String expr) {
        if (isBlank(expr)) return null;
        Matcher m = CTX_VAR_EXACT.matcher(expr.trim());
        return m.matches() ? m.group(1) : null;
    }

    private static void deleteMapDbFilesQuietly(Path dbPath) {
        if (dbPath == null) return;
        String base = dbPath.toString();
        String[] candidates = new String[] { base, base + ".p", base + ".t", base + ".wal.0" };
        for (String p : candidates) {
            File f = new File(p);
            if (!f.exists()) continue;
            try {
                if (!Files.deleteIfExists(f.toPath())) {
                    f.deleteOnExit();
                }
            } catch (Exception ignored) {
                f.deleteOnExit();
            }
        }
        Path parent = dbPath.getParent();
        Path fn = dbPath.getFileName();
        if (parent != null && fn != null && Files.isDirectory(parent)) {
            String prefix = fn.toString() + ".";
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(parent)) {
                for (Path p : ds) {
                    Path pName = p.getFileName();
                    if (pName != null && pName.toString().startsWith(prefix) && Files.isRegularFile(p)) {
                        try {
                            Files.deleteIfExists(p);
                        } catch (Exception ignored) {
                        }
                    }
                }
            } catch (Exception ignored) {
            }
        }
    }

    private static void adjustEstimatedRows(RunningFullVerifyHandle handle, long oldEst, long actualRows) {
        long delta = actualRows - Math.max(0L, oldEst);
        if (delta != 0L) {
            handle.totalEstimatedRows.addAndGet(delta);
        }
    }

    public static String strategyLabel(String strategy) {
        if (STRATEGY_SORT_MERGE_PK.equals(strategy)) return "单主键流式归并";
        if (STRATEGY_SORT_MERGE_COMPOSITE_PK.equals(strategy)) return "联合主键流式归并";
        if (STRATEGY_IDMAP_LOOKUP.equals(strategy)) return "ID映射点查精校";
        if (STRATEGY_MULTISET_HASH.equals(strategy)) return "多集合哈希频次精校";
        return strategy != null ? strategy : "UNKNOWN";
    }

    private String writeJsonQuietly(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception ex) {
            return "{}";
        }
    }

    private List<String> parseStringListQuietly(String json) {
        if (isBlank(json)) return Collections.emptyList();
        try {
            List<String> list = objectMapper.readValue(json, new TypeReference<List<String>>() {});
            return list != null ? list : Collections.<String>emptyList();
        } catch (Exception ex) {
            return Collections.emptyList();
        }
    }

    private List<FullRowVerifyComparator.FieldDiff> parseFieldDiffListQuietly(String json) {
        if (isBlank(json)) return Collections.emptyList();
        try {
            List<FullRowVerifyComparator.FieldDiff> list = objectMapper.readValue(
                    json, new TypeReference<List<FullRowVerifyComparator.FieldDiff>>() {});
            return list != null ? list : Collections.<FullRowVerifyComparator.FieldDiff>emptyList();
        } catch (Exception ex) {
            return Collections.emptyList();
        }
    }

    private static double computeRowsPerSec(long checkedRows, long elapsedMs, long pausedMs) {
        long activeMs = Math.max(1L, elapsedMs - Math.max(0L, pausedMs));
        return Math.round((checkedRows * 10000.0) / activeMs) / 10.0;
    }

    private static long computeElapsedBetween(LocalDateTime start, LocalDateTime end) {
        if (start == null) return 0L;
        LocalDateTime to = end != null ? end : LocalDateTime.now();
        return Math.max(0L, java.time.Duration.between(start, to).toMillis());
    }

    private static String formatDuration(long ms) {
        long sec = Math.max(0L, ms / 1000L);
        if (sec < 60L) return sec + "秒";
        long min = sec / 60L;
        long remSec = sec % 60L;
        if (min < 60L) return min + "分" + remSec + "秒";
        long hr = min / 60L;
        long remMin = min % 60L;
        return hr + "小时" + remMin + "分";
    }

    /**
     * CSV 单元格转义 + Excel 公式注入防护：对以 = / + / @ / \t / \r 及非纯数字 - 开头的单元格添加前导单引号 '。
     */
    static String csvCell(String s) {
        if (s == null) return "";
        String safe = s;
        if (!safe.isEmpty()) {
            char first = safe.charAt(0);
            boolean formulaRisk = (first == '=' || first == '+' || first == '@' || first == '\t' || first == '\r')
                    || (first == '-' && !isPureNegativeNumeric(safe));
            if (formulaRisk) {
                safe = "'" + safe;
            }
        }
        boolean needQuote = safe.indexOf(',') >= 0 || safe.indexOf('"') >= 0
                || safe.indexOf('\n') >= 0 || safe.indexOf('\r') >= 0;
        if (!needQuote) return safe;
        return "\"" + safe.replace("\"", "\"\"") + "\"";
    }

    private static boolean isPureNegativeNumeric(String s) {
        if (s == null || s.length() < 2 || s.charAt(0) != '-') {
            return false;
        }
        boolean seenDigit = false;
        boolean seenDot = false;
        for (int i = 1; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= '0' && c <= '9') {
                seenDigit = true;
            } else if (c == '.' && !seenDot) {
                seenDot = true;
            } else {
                return false;
            }
        }
        return seenDigit;
    }

    private static String resolveSchema(String schema, String defaultSchema) {
        return !isBlank(schema) ? schema.trim() : defaultSchema;
    }

    private static List<String> normalizeNonEmptyList(List<String> input) {
        List<String> out = new ArrayList<String>();
        for (String s : input) {
            if (!isBlank(s)) out.add(s.trim());
        }
        return out;
    }

    private static Set<String> toLowerSet(List<String> list) {
        Set<String> set = new LinkedHashSet<String>();
        if (list != null) {
            for (String s : list) {
                if (!isBlank(s)) set.add(s.trim().toLowerCase(Locale.ROOT));
            }
        }
        return set;
    }

    private static BigInteger toBigInteger(String s) {
        if (isBlank(s)) return null;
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

    private static String joinStrings(List<String> list, String sep) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) sb.append(sep);
            sb.append(list.get(i));
        }
        return sb.toString();
    }

    private static void applyQueryTimeout(Statement st) {
        if (st == null) return;
        try {
            st.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
        } catch (Exception ignored) {
        }
    }

    private static void closeQuietly(ResultSet rs) {
        if (rs != null) {
            try { rs.close(); } catch (Throwable ignored) {}
        }
    }

    private static void closeQuietly(AutoCloseable closeable) {
        if (closeable != null) {
            try { closeable.close(); } catch (Throwable ignored) {}
        }
    }

    private static void unregisterAndClose(RunningFullVerifyHandle handle, Statement st) {
        if (st != null) {
            handle.unregisterStatement(st);
            try { st.close(); } catch (Throwable ignored) {}
        }
    }

    private static int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }

    private static int safeInt(Integer v) {
        return v != null ? v.intValue() : 0;
    }

    private static long safeLong(Long v) {
        return v != null ? v.longValue() : 0L;
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    private static String truncate(String s, int maxLen) {
        if (s == null) return null;
        return s.length() <= maxLen ? s : s.substring(0, maxLen);
    }

    private static long elapsedMs(long startNs) {
        return Math.max(0L, (System.nanoTime() - startNs) / 1_000_000L);
    }

    // =========================================================================
    // Internal Runtime State & Control Exceptions
    // =========================================================================

    private static final class YieldForMigrationException extends RuntimeException {
        private static final long serialVersionUID = 1L;
    }

    private static final class CancelledException extends RuntimeException {
        private static final long serialVersionUID = 1L;
    }

    private static final class DynamicShardGate {
        private final ReentrantLock lock = new ReentrantLock();
        private final Condition cond = lock.newCondition();
        private int limit;
        private int inUse = 0;

        DynamicShardGate(int initialLimit) {
            this.limit = Math.max(1, initialLimit);
        }

        void setLimit(int newLimit) {
            lock.lock();
            try {
                int eff = Math.max(1, newLimit);
                if (eff != this.limit) {
                    this.limit = eff;
                    cond.signalAll();
                }
            } finally {
                lock.unlock();
            }
        }

        void acquire() throws InterruptedException {
            acquire(null);
        }

        void acquire(AtomicBoolean cancelled) throws InterruptedException {
            lock.lock();
            try {
                while (inUse >= limit) {
                    if (cancelled != null && cancelled.get()) {
                        throw new CancelledException();
                    }
                    cond.await();
                }
                if (cancelled != null && cancelled.get()) {
                    throw new CancelledException();
                }
                inUse++;
            } finally {
                lock.unlock();
            }
        }

        void wakeAll() {
            lock.lock();
            try {
                cond.signalAll();
            } finally {
                lock.unlock();
            }
        }

        void release() {
            lock.lock();
            try {
                if (inUse > 0) {
                    inUse--;
                }
                cond.signalAll();
            } finally {
                lock.unlock();
            }
        }
    }

    private static final class RunningFullVerifyHandle {
        volatile Long runId;
        final Long projectId;
        final String projectName;
        final Long batchId;
        final String batchNo;
        final String scopeMode;
        final String yieldOnMigration;
        final String clientIp;
        final int tableTotal;
        final int normalMaxShards;
        final LocalDateTime startTime;
        final long startEpochMs = System.currentTimeMillis();

        volatile String status = STATUS_RUNNING;
        volatile String pauseReason = null;
        final Object pauseLock = new Object();
        volatile boolean pauseActive = false;
        volatile long pauseStartedAtMs = 0L;
        final AtomicInteger pauseCount = new AtomicInteger(0);
        final AtomicLong pausedDurationMs = new AtomicLong(0L);

        final AtomicBoolean cancelled = new AtomicBoolean(false);
        final AtomicInteger tableDone = new AtomicInteger(0);
        final AtomicLong checkedRows = new AtomicLong(0L);
        final AtomicLong totalEstimatedRows = new AtomicLong(0L);
        final AtomicLong diffRows = new AtomicLong(0L);
        final AtomicLong lastDbFlushMs = new AtomicLong(0L);
        final DynamicShardGate shardGate;
        final Map<Long, TableRunRuntime> tableRuntimes = new ConcurrentHashMap<Long, TableRunRuntime>();
        final Set<Statement> activeStatements = Collections.newSetFromMap(new ConcurrentHashMap<Statement, Boolean>());

        RunningFullVerifyHandle(Long projectId, String projectName, Long batchId, String batchNo,
                                String scopeMode, String yieldOnMigration, String clientIp,
                                int tableTotal, int normalMaxShards, LocalDateTime startTime) {
            this.projectId = projectId;
            this.projectName = projectName;
            this.batchId = batchId;
            this.batchNo = batchNo;
            this.scopeMode = scopeMode;
            this.yieldOnMigration = yieldOnMigration;
            this.clientIp = clientIp;
            this.tableTotal = tableTotal;
            this.normalMaxShards = Math.max(1, normalMaxShards);
            this.shardGate = new DynamicShardGate(this.normalMaxShards);
            this.startTime = startTime;
        }

        long getElapsedMs() {
            return Math.max(0L, System.currentTimeMillis() - startEpochMs);
        }

        long getEffectivePausedMs() {
            long base = pausedDurationMs.get();
            if (pauseActive && pauseStartedAtMs > 0L) {
                base += Math.max(0L, System.currentTimeMillis() - pauseStartedAtMs);
            }
            return base;
        }

        double computeProgressPercent() {
            long est = totalEstimatedRows.get();
            if (est > 0L) {
                double pct = (checkedRows.get() * 100.0) / est;
                return Math.min(99.9, Math.max(0.0, pct));
            }
            if (tableTotal > 0) {
                return Math.min(99.9, (tableDone.get() * 100.0) / tableTotal);
            }
            return 0.0;
        }

        void registerStatement(Statement st) {
            if (st != null) {
                activeStatements.add(st);
                if (cancelled.get()) {
                    try { st.cancel(); } catch (Throwable ignored) {}
                }
            }
        }

        void unregisterStatement(Statement st) {
            if (st != null) {
                activeStatements.remove(st);
            }
        }

        void requestCancel() {
            cancelled.set(true);
            synchronized (pauseLock) {
                status = STATUS_CANCELLED;
                pauseReason = null;
                pauseLock.notifyAll();
            }
            shardGate.wakeAll();
            for (Statement st : activeStatements) {
                try { st.cancel(); } catch (Throwable ignored) {}
            }
        }
    }

    private static final class TableRunRuntime {
        final MigFullVerifyTable entity;
        final CandidateContext context;
        final List<String> skippedCols;
        volatile String status = STATUS_PENDING;
        final AtomicInteger shardTotal = new AtomicInteger(1);
        final AtomicInteger shardDone = new AtomicInteger(0);
        final AtomicLong sourceRows = new AtomicLong(0L);
        final AtomicLong targetRows = new AtomicLong(0L);
        final AtomicLong checkedRows = new AtomicLong(0L);
        final AtomicLong missingRows = new AtomicLong(0L);
        final AtomicLong extraRows = new AtomicLong(0L);
        final AtomicLong mismatchRows = new AtomicLong(0L);
        final AtomicInteger storedDiffCount = new AtomicInteger(0);
        final AtomicLong lastDbFlushMs = new AtomicLong(0L);

        TableRunRuntime(MigFullVerifyTable entity, CandidateContext context, List<String> skippedCols) {
            this.entity = entity;
            this.context = context;
            this.skippedCols = skippedCols != null ? skippedCols : Collections.<String>emptyList();
        }

        long getTotalDiffRows() {
            return missingRows.get() + extraRows.get() + mismatchRows.get();
        }
    }

    private static final class CandidateContext {
        MigExecJobRun jobRun;
        MappingJobDsl dsl;
        MappingJobDsl.TargetTableSpec targetSpec;
        String jobName;
        String targetSchema;
        String qualifiedTgt;
        TableMeta tgtMeta;
        SourceSqlBuilder.CompiledSourceSql compiledSource;
        long estimatedRows;
        String strategy;
        String mappingMode;
        List<String> tgtPkCols = new ArrayList<String>();
        List<ColumnMeta> tgtPkColMetas = new ArrayList<ColumnMeta>();
        List<String> srcPkAliases = new ArrayList<String>();
        List<ColumnMeta> srcPkColMetas = new ArrayList<ColumnMeta>();
        boolean[] pkNumericFlags = new boolean[0];
        List<String> nonDeterministicCols = new ArrayList<String>();
    }

    private static final class TableCompareMeta {
        int colCount;
        String[] colNames;
        String[] colNamesLower;
        byte[][] colNamesLowerUtf8;
        String[] mappingModes;
        String[] sourceCols;
        boolean[] skipFlags;
        int[] pkColIndices;
        String targetSelectColsSql;
        boolean pureDirect;
    }

    private static final class BoundsInfo {
        String minPk;
        String maxPk;
        long count;
    }

    private static final class PkShardState {
        final int index;
        final String minPk;
        final String maxPk;
        final boolean minInclusive;
        final boolean maxInclusive;
        volatile String lastCheckedPk;
        volatile boolean completed;

        PkShardState(int index, String minPk, String maxPk, boolean minInclusive, boolean maxInclusive) {
            this.index = index;
            this.minPk = minPk;
            this.maxPk = maxPk;
            this.minInclusive = minInclusive;
            this.maxInclusive = maxInclusive;
        }
    }

    private static final class CompositeResumeState {
        volatile String[] lastCheckedPkTuple;
        volatile boolean completed;
    }

    private static final class IdMapPendingRow {
        final String targetPk;
        final Object[] expectedVals;

        IdMapPendingRow(String targetPk, Object[] expectedVals) {
            this.targetPk = targetPk;
            this.expectedVals = expectedVals;
        }
    }

    // =========================================================================
    // Public Request / Response DTOs (Strict API Contract)
    // =========================================================================

    @Data
    public static class FullVerifyConfig {
        private int parallelTables = DEFAULT_PARALLEL_TABLES;
        private int shardsPerTable = DEFAULT_SHARDS_PER_TABLE;
        private int maxDiffPerTable = DEFAULT_MAX_DIFF_PER_TABLE;
        private boolean ignoreNonDeterministic = true;
        private BigDecimal numericTolerance = FullRowVerifyComparator.DEFAULT_NUMERIC_TOLERANCE;
        private boolean ignoreTimestampTrailingZeros = true;
        private String yieldOnMigration = YIELD_PAUSE;
    }

    @Data
    public static class FullVerifyStartReq {
        private List<String> targetTables;
        private Integer parallelTables;
        private Integer shardsPerTable;
        private Integer maxDiffPerTable;
        private Boolean ignoreNonDeterministic;
        private BigDecimal numericTolerance;
        private Boolean ignoreTimestampTrailingZeros;
        private String yieldOnMigration;
    }

    @Data
    public static class ActiveFullVerifySummary {
        private Long runId;
        private Long projectId;
        private String projectName;
        private Long batchId;
        private String batchNo;
        private String scopeMode;
        private String status;
        private String yieldOnMigration;
        private String pauseReason;
        private int pauseCount;
        private long pausedDurationMs;
        private String clientIp;
        private String operatorName;
        private int tableTotal;
        private int tableDone;
        private long checkedRows;
        private long totalEstimatedRows;
        private long diffRows;
        private double rowsPerSecond;
        private long elapsedMs;
        private LocalDateTime startTime;
    }

    @Data
    public static class FullVerifyCandidate {
        private Long jobRunId;
        private String jobCode;
        private String jobName;
        private String targetTable;
        private long estimatedRows;
        private String strategy;
        private String strategyLabel;
        private List<String> pkColumns = new ArrayList<String>();
        private String mappingMode;
        private List<String> nonDeterministicCols = new ArrayList<String>();
    }

    @Data
    public static class FullVerifyRunSummary {
        private Long id;
        private Long projectId;
        private Long batchId;
        private String batchNo;
        private String scopeMode;
        private String status;
        private String yieldOnMigration;
        private String pauseReason;
        private int pauseCount;
        private long pausedDurationMs;
        private String clientIp;
        private String operatorName;
        private int tableTotal;
        private int tableDone;
        private int tablePassed;
        private int tableDiff;
        private int tableFailed;
        private long totalSourceRows;
        private long totalTargetRows;
        private long checkedRows;
        private long diffRows;
        private double rowsPerSecond;
        private long elapsedMs;
        private String errorMsg;
        private LocalDateTime startTime;
        private LocalDateTime endTime;
        private LocalDateTime createdAt;
    }

    @Data
    public static class FullVerifyRunDetail {
        private Long id;
        private Long projectId;
        private String projectName;
        private Long batchId;
        private String batchNo;
        private String scopeMode;
        private String status;
        private String yieldOnMigration;
        private String pauseReason;
        private int pauseCount;
        private long pausedDurationMs;
        private String clientIp;
        private String operatorName;
        private int tableTotal;
        private int tableDone;
        private int tablePassed;
        private int tableDiff;
        private int tableFailed;
        private long totalSourceRows;
        private long totalTargetRows;
        private long checkedRows;
        private long totalEstimatedRows;
        private long diffRows;
        private double rowsPerSecond;
        private long etaSeconds;
        private long elapsedMs;
        private String configJson;
        private String errorMsg;
        private LocalDateTime startTime;
        private LocalDateTime endTime;
        private LocalDateTime createdAt;
        private List<FullVerifyTableDetail> tables = new ArrayList<FullVerifyTableDetail>();
    }

    @Data
    public static class FullVerifyTableDetail {
        private Long id;
        private Long runId;
        private Long batchId;
        private Long jobRunId;
        private String jobCode;
        private String targetTable;
        private String strategy;
        private String strategyLabel;
        private String status;
        private int shardTotal;
        private int shardDone;
        private long sourceRows;
        private long targetRows;
        private long checkedRows;
        private long missingRows;
        private long extraRows;
        private long mismatchRows;
        private long diffRows;
        private int storedDiffCount;
        private boolean diffTruncated;
        private List<String> skippedCols = new ArrayList<String>();
        private long elapsedMs;
        private String errorMsg;
        private LocalDateTime startTime;
        private LocalDateTime endTime;
    }

    @Data
    public static class FullVerifyDiffPage {
        private List<FullVerifyDiffItem> records = new ArrayList<FullVerifyDiffItem>();
        private long total;
        private int page;
        private int pageSize;
    }

    @Data
    public static class FullVerifyDiffItem {
        private Long id;
        private Long runId;
        private Long tableRunId;
        private Long batchId;
        private String targetTable;
        private String pkValue;
        private String diffType;
        private int diffColsCount;
        private List<FullRowVerifyComparator.FieldDiff> diffFields = new ArrayList<FullRowVerifyComparator.FieldDiff>();
        private String diffFieldsJson;
        private String fixStatus;
        private LocalDateTime createdAt;
    }

    @Data
    public static class FullVerifyRepairReq {
        private List<Long> diffIds;
        private Boolean repairAllFixable;
    }

    @Data
    public static class FullVerifyRepairResult {
        private String targetTable;
        private int requestedCount;
        private int repairedCount;
        private int failedCount;
        private int skippedExtraCount;
        private List<String> errors = new ArrayList<String>();
    }
}
