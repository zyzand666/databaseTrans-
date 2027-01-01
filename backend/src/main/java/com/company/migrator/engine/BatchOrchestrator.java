package com.company.migrator.engine;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.company.migrator.common.BizException;
import com.company.migrator.common.ErrorCode;
import com.company.migrator.common.SnowflakeIdGenerator;
import com.company.migrator.config.MigratorProperties;
import com.company.migrator.config.WorkDirManager;
import com.company.migrator.controller.OverviewController;
import com.company.migrator.controller.SystemController;
import com.company.migrator.datasource.DynamicDataSourceManager;
import com.company.migrator.dto.TableSequenceConfig;
import com.company.migrator.dto.dsl.MappingJobDsl;
import com.company.migrator.entity.MigDatasource;
import com.company.migrator.entity.MigExecBatch;
import com.company.migrator.entity.MigExecJobRun;
import com.company.migrator.entity.MigExecShard;
import com.company.migrator.entity.MigJobWatermark;
import com.company.migrator.entity.MigMappingJob;
import com.company.migrator.entity.MigProject;
import com.company.migrator.mapper.MigDatasourceMapper;
import com.company.migrator.mapper.MigDirtyRecordMapper;
import com.company.migrator.mapper.MigExecBatchMapper;
import com.company.migrator.mapper.MigExecJobRunMapper;
import com.company.migrator.mapper.MigExecShardMapper;
import com.company.migrator.mapper.MigJobWatermarkMapper;
import com.company.migrator.mapper.MigMappingJobMapper;
import com.company.migrator.mapper.MigProjectMapper;
import com.company.migrator.service.DictService;
import com.company.migrator.service.MappingJobService;
import com.company.migrator.service.MetadataService;
import com.company.migrator.spi.DbDialect;
import com.company.migrator.spi.DialectRegistry;
import com.company.migrator.spi.model.CanonicalType;
import com.company.migrator.spi.model.ColumnMeta;
import com.company.migrator.spi.model.SequenceMeta;
import com.company.migrator.spi.model.ShardSpec;
import com.company.migrator.spi.model.SourceSplitRequest;
import com.company.migrator.spi.model.TableMeta;
import com.company.migrator.spi.model.TableSummary;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import org.apache.ibatis.session.ExecutorType;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import java.util.concurrent.atomic.AtomicLong;
import lombok.Data;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * DAG Topological Batch Orchestrator supporting multi-job scheduling, shard-level RESUME, sequence sync & live metrics.
 */
@Component
public class BatchOrchestrator {
    private static final Logger log = LoggerFactory.getLogger(BatchOrchestrator.class);
    private static final DateTimeFormatter BATCH_FMT = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");
    private static final AtomicInteger BATCH_NO_SEQ = new AtomicInteger(0);

    private final MigProjectMapper projectMapper;
    private final MigDatasourceMapper datasourceMapper;
    private final MigMappingJobMapper mappingJobMapper;
    private final MigExecBatchMapper batchMapper;
    private final MigExecJobRunMapper jobRunMapper;
    private final MigExecShardMapper shardMapper;
    private final MigDirtyRecordMapper dirtyMapper;
    private final MigJobWatermarkMapper watermarkMapper;
    private final DynamicDataSourceManager dsManager;
    private final DialectRegistry dialectRegistry;
    private final DictService dictService;
    private final MetadataService metadataService;
    private final WorkDirManager workDirManager;
    private final MigratorProperties properties;
    private final ObjectMapper objectMapper;
    private final TransformEngine transformEngine;
    private final PostSqlExecutor postSqlExecutor;
    private final ExecutorService jobExecutor;
    private final ExecutorService taskExecutor;
    private final ExecutorService shardExecutor;
    private final ExecutorService readerExecutor;
    private final ExecutorService writerExecutor;

    private final Map<Long, RunningBatchHandle> activeBatches = new ConcurrentHashMap<Long, RunningBatchHandle>();
    /** JVM-wide concurrency gate across all running batches so multi-batch runs never exhaust HikariCP pools. */
    private final DynamicPermitGate jvmGlobalShardGate = new DynamicPermitGate();
    private final Object idMapPoolLock = new Object();
    private final Map<Long, SharedIdMapHolder> projectIdMapPool = new HashMap<Long, SharedIdMapHolder>();

    private static final class SharedIdMapHolder {
        final IdMapStore store;
        int refCount;

        SharedIdMapHolder(IdMapStore store) {
            this.store = store;
            this.refCount = 1;
        }
    }

    public Path getProjectIdMapDir(Long projectId) {
        return workDirManager.getIdMapDir("project_" + projectId);
    }

    public IdMapStore getActiveProjectIdMapStore(Long projectId) {
        if (projectId == null) return null;
        synchronized (idMapPoolLock) {
            SharedIdMapHolder h = projectIdMapPool.get(projectId);
            return h != null ? h.store : null;
        }
    }

    /**
     * Safely borrows the reference-counted project IdMapStore if an active batch holds it or idmap.db already exists on disk.
     * Prevents MapDB file lock contention with running migration batches and never creates empty db files.
     */
    public <T> T withProjectIdMapIfExists(Long projectId, java.util.function.Function<IdMapStore, T> fn) {
        if (projectId == null || fn == null) {
            return null;
        }
        Path dir = getProjectIdMapDir(projectId);
        IdMapStore store = null;
        boolean acquired = false;
        synchronized (idMapPoolLock) {
            SharedIdMapHolder h = projectIdMapPool.get(projectId);
            if (h != null) {
                h.refCount++;
                store = h.store;
                acquired = true;
            } else if (Files.exists(dir.resolve("idmap.db"))) {
                store = new IdMapStore(dir);
                projectIdMapPool.put(projectId, new SharedIdMapHolder(store));
                acquired = true;
            }
        }
        if (!acquired || store == null) {
            return fn.apply(null);
        }
        try {
            return fn.apply(store);
        } finally {
            releaseProjectIdMapStore(projectId);
        }
    }

    private IdMapStore acquireProjectIdMapStore(Long projectId, Path idMapDir) {
        synchronized (idMapPoolLock) {
            SharedIdMapHolder h = projectIdMapPool.get(projectId);
            if (h != null) {
                h.refCount++;
                return h.store;
            }
            IdMapStore store = new IdMapStore(idMapDir);
            projectIdMapPool.put(projectId, new SharedIdMapHolder(store));
            return store;
        }
    }

    private void releaseProjectIdMapStore(Long projectId) {
        IdMapStore toClose = null;
        synchronized (idMapPoolLock) {
            SharedIdMapHolder h = projectIdMapPool.get(projectId);
            if (h != null) {
                h.refCount--;
                if (h.refCount <= 0) {
                    projectIdMapPool.remove(projectId);
                    toClose = h.store;
                }
            }
        }
        if (toClose != null) {
            toClose.close();
        }
    }

    /** Explicitly clears the per-project IdMapStore DB on full project reset. */
    public void resetProjectIdMap(Long projectId) {
        if (projectId == null) return;
        synchronized (idMapPoolLock) {
            if (projectIdMapPool.containsKey(projectId)) {
                throw new BizException(ErrorCode.INVALID_PARAM, "该项目存在正在运行的迁移批次，无法清空主键映射库");
            }
        }
        deleteDirQuietly(getProjectIdMapDir(projectId));
    }

    @Autowired(required = false)
    private SqlSessionFactory sqlSessionFactory;

    @Autowired(required = false)
    private ObjectProvider<OverviewController> overviewControllerProvider;

    @Autowired(required = false)
    private ObjectProvider<SystemController> systemControllerProvider;

    public BatchOrchestrator(
            MigProjectMapper projectMapper,
            MigDatasourceMapper datasourceMapper,
            MigMappingJobMapper mappingJobMapper,
            MigExecBatchMapper batchMapper,
            MigExecJobRunMapper jobRunMapper,
            MigExecShardMapper shardMapper,
            MigDirtyRecordMapper dirtyMapper,
            MigJobWatermarkMapper watermarkMapper,
            DynamicDataSourceManager dsManager,
            DialectRegistry dialectRegistry,
            DictService dictService,
            MetadataService metadataService,
            WorkDirManager workDirManager,
            MigratorProperties properties,
            ObjectMapper objectMapper,
            SnowflakeIdGenerator snowflake,
            PostSqlExecutor postSqlExecutor,
            @Qualifier("etlJobExecutor") ExecutorService jobExecutor,
            @Qualifier("etlTaskExecutor") ExecutorService taskExecutor,
            @Qualifier("etlShardExecutor") ExecutorService shardExecutor,
            @Qualifier("etlReaderExecutor") ExecutorService readerExecutor,
            @Qualifier("etlWriterExecutor") ExecutorService writerExecutor) {
        this.projectMapper = projectMapper;
        this.datasourceMapper = datasourceMapper;
        this.mappingJobMapper = mappingJobMapper;
        this.batchMapper = batchMapper;
        this.jobRunMapper = jobRunMapper;
        this.shardMapper = shardMapper;
        this.dirtyMapper = dirtyMapper;
        this.watermarkMapper = watermarkMapper;
        this.dsManager = dsManager;
        this.dialectRegistry = dialectRegistry;
        this.dictService = dictService;
        this.metadataService = metadataService;
        this.workDirManager = workDirManager;
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.transformEngine = new TransformEngine(snowflake);
        this.postSqlExecutor = postSqlExecutor;
        this.jobExecutor = jobExecutor;
        this.taskExecutor = taskExecutor;
        this.shardExecutor = shardExecutor;
        this.readerExecutor = readerExecutor;
        this.writerExecutor = writerExecutor;
    }

    /**
     * Validates DAG and returns topologically ordered jobs (throws DAG_CYCLE_ERR if cyclic).
     */
    public List<MigMappingJob> topologicalSort(List<MigMappingJob> jobs) {
        Map<String, MigMappingJob> byCode = new LinkedHashMap<String, MigMappingJob>();
        for (MigMappingJob j : jobs) {
            byCode.put(j.getJobCode(), j);
        }
        Map<String, Integer> inDegree = new HashMap<String, Integer>();
        Map<String, List<String>> adj = new HashMap<String, List<String>>();
        for (MigMappingJob j : jobs) {
            inDegree.put(j.getJobCode(), 0);
            adj.put(j.getJobCode(), new ArrayList<String>());
        }
        for (MigMappingJob j : jobs) {
            List<String> deps = parseDeps(j.getDependsOnJson());
            for (String dep : deps) {
                if (byCode.containsKey(dep)) {
                    adj.get(dep).add(j.getJobCode());
                    inDegree.put(j.getJobCode(), inDegree.get(j.getJobCode()) + 1);
                }
            }
        }
        Deque<String> q = new ArrayDeque<String>();
        for (Map.Entry<String, Integer> e : inDegree.entrySet()) {
            if (e.getValue() == 0) {
                q.add(e.getKey());
            }
        }
        List<MigMappingJob> ordered = new ArrayList<MigMappingJob>();
        while (!q.isEmpty()) {
            String cur = q.poll();
            ordered.add(byCode.get(cur));
            for (String next : adj.get(cur)) {
                int d = inDegree.get(next) - 1;
                inDegree.put(next, d);
                if (d == 0) {
                    q.add(next);
                }
            }
        }
        if (ordered.size() != jobs.size()) {
            throw new BizException(ErrorCode.DAG_CYCLE_ERR, "映射任务依赖存在循环依赖，请检查 DAG 配置");
        }
        return ordered;
    }

    public MigExecBatch startBatch(Long projectId, List<Long> selectedJobIds, boolean async) {
        MigProject project = projectMapper.selectById(projectId);
        if (project == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "项目不存在: " + projectId);
        }
        LambdaQueryWrapper<MigMappingJob> qw = new LambdaQueryWrapper<MigMappingJob>()
                .eq(MigMappingJob::getProjectId, projectId)
                .eq(MigMappingJob::getEnabled, 1);
        if (selectedJobIds != null && !selectedJobIds.isEmpty()) {
            qw.in(MigMappingJob::getId, selectedJobIds);
        }
        List<MigMappingJob> jobs = mappingJobMapper.selectList(qw);
        if (jobs.isEmpty()) {
            throw new BizException(ErrorCode.INVALID_PARAM, "当前项目没有可执行的已启用映射任务");
        }
        List<MigMappingJob> ordered = topologicalSort(jobs);
        Set<String> availableDictCodesUpper = null;
        try {
            availableDictCodesUpper = new HashSet<String>(dictService.listDictCodesUpper(projectId));
            for (DictService.DictGroupVo dg : dictService.listGroups(projectId)) {
                if (dg != null && dg.getDictName() != null && !dg.getDictName().trim().isEmpty()) {
                    availableDictCodesUpper.add(dg.getDictName().trim().toUpperCase());
                }
            }
        } catch (Exception ignored) {
        }
        for (MigMappingJob j : ordered) {
            try {
                MappingJobDsl parsedDsl = objectMapper.readValue(j.getDslJson(), MappingJobDsl.class);
                MappingJobService.validateDslStrict(parsedDsl, transformEngine, availableDictCodesUpper, null);
            } catch (BizException be) {
                throw new BizException(be.getCode(), "任务「" + j.getJobName() + "」配置校验未通过：" + be.getMessage(), be);
            } catch (Exception ex) {
                throw new BizException(ErrorCode.DSL_INVALID, "任务「" + j.getJobName() + "」DSL 格式无效：" + ex.getMessage(), ex);
            }
        }

        int seq = Math.floorMod(BATCH_NO_SEQ.incrementAndGet(), 10000);
        String randTag = UUID.randomUUID().toString().substring(0, 4).toUpperCase();
        String batchNo = "B" + LocalDateTime.now().format(BATCH_FMT)
                + "_" + String.format("%04d", seq) + "_" + randTag;
        // Share per-project IdMapStore directory so SELECTED child runs can reuse parent ID mappings
        Path idMapDir = getProjectIdMapDir(projectId);

        MigExecBatch batch = new MigExecBatch();
        batch.setProjectId(projectId);
        batch.setBatchNo(batchNo);
        batch.setTriggerType(selectedJobIds != null && !selectedJobIds.isEmpty() ? "SELECTED" : "FULL");
        batch.setStatus("PENDING");
        batch.setTotalJobs(ordered.size());
        batch.setFinishedJobs(0);
        batch.setTotalRead(0L);
        batch.setTotalWrite(0L);
        batch.setTotalDirty(0L);
        batch.setIdmapDir(idMapDir.toAbsolutePath().toString());
        batch.setCreatedBy("admin");
        batch.setCreatedAt(LocalDateTime.now());
        batchMapper.insert(batch);

        List<MigExecJobRun> jobRuns = new ArrayList<MigExecJobRun>(ordered.size());
        for (MigMappingJob j : ordered) {
            MigExecJobRun jr = new MigExecJobRun();
            jr.setBatchId(batch.getId());
            jr.setJobId(j.getId());
            jr.setJobCode(j.getJobCode());
            jr.setDslSnapshotJson(j.getDslJson());
            jr.setStatus("PENDING");
            jr.setTotalShards(0);
            jr.setFinishedShards(0);
            jr.setReadRows(0L);
            jr.setWriteRows(0L);
            jr.setDirtyRows(0L);
            jr.setAvgTps(0.0);
            jobRuns.add(jr);
        }
        batchInsertJobRuns(jobRuns);
        invalidateOverviewCache();
        invalidateSystemCountsCache();

        Runnable runner = () -> executeBatchInternal(batch, project, jobRuns, false);
        if (async) {
            jobExecutor.submit(runner);
        } else {
            runner.run();
        }
        return batchMapper.selectById(batch.getId());
    }

    public MigExecBatch resumeBatch(Long batchId, boolean async) {
        MigExecBatch batch = batchMapper.selectById(batchId);
        if (batch == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "批次不存在: " + batchId);
        }
        if ("RUNNING".equals(batch.getStatus())) {
            throw new BizException(ErrorCode.INVALID_PARAM, "该批次正在运行中");
        }
        MigProject project = projectMapper.selectById(batch.getProjectId());
        List<MigExecJobRun> jobRuns = jobRunMapper.selectList(
                new LambdaQueryWrapper<MigExecJobRun>().eq(MigExecJobRun::getBatchId, batchId).orderByAsc(MigExecJobRun::getId));

        batch.setStatus("RUNNING");
        batch.setEndTime(null);
        batchMapper.updateById(batch);
        invalidateOverviewCache();

        Runnable runner = () -> executeBatchInternal(batch, project, jobRuns, true);
        if (async) {
            jobExecutor.submit(runner);
        } else {
            runner.run();
        }
        return batchMapper.selectById(batchId);
    }

    public void pauseBatch(Long batchId) {
        MigExecBatch batch = batchId != null ? batchMapper.selectById(batchId) : null;
        if (batch == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "批次不存在: " + batchId);
        }
        String status = batch.getStatus();
        if (!"RUNNING".equals(status) && !"PENDING".equals(status)) {
            throw new BizException(ErrorCode.INVALID_PARAM, "当前批次状态不允许该操作: " + status);
        }
        RunningBatchHandle h = activeBatches.get(batchId);
        if (h != null) {
            h.paused.set(true);
        } else {
            batch.setStatus("PAUSED");
            batch.setEndTime(LocalDateTime.now());
            batchMapper.updateById(batch);
        }
        invalidateOverviewCache();
    }

    public void cancelBatch(Long batchId) {
        MigExecBatch batch = batchId != null ? batchMapper.selectById(batchId) : null;
        if (batch == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "批次不存在: " + batchId);
        }
        String status = batch.getStatus();
        if (!"RUNNING".equals(status) && !"PENDING".equals(status)) {
            throw new BizException(ErrorCode.INVALID_PARAM, "当前批次状态不允许该操作: " + status);
        }
        RunningBatchHandle h = activeBatches.get(batchId);
        if (h != null) {
            h.cancelled.set(true);
            h.cancelActiveStatements();
        } else {
            batch.setStatus("CANCELLED");
            batch.setEndTime(LocalDateTime.now());
            batchMapper.updateById(batch);
        }
        invalidateOverviewCache();
    }

    public boolean hasActiveBatches() {
        return !activeBatches.isEmpty();
    }

    public int getActiveBatchCount() {
        return activeBatches.size();
    }

    public boolean isProjectMigrating(Long projectId) {
        if (projectId == null) {
            return false;
        }
        for (RunningBatchHandle h : activeBatches.values()) {
            if (h != null && projectId.equals(h.projectId)) {
                return true;
            }
        }
        return false;
    }

    public List<String> getActiveBatchNumbers() {
        List<String> out = new ArrayList<String>();
        for (RunningBatchHandle h : activeBatches.values()) {
            if (h != null && h.batchNo != null) {
                out.add(h.batchNo);
            }
        }
        return out;
    }

    public LiveBatchMetrics getLiveMetrics(Long batchId) {
        RunningBatchHandle h = activeBatches.get(batchId);
        if (h != null) {
            return buildLiveMetricsFromHandle(h);
        }
        return buildLiveMetricsFromBatch(batchMapper.selectById(batchId));
    }

    public LiveBatchMetrics getLiveMetrics(MigExecBatch batch) {
        if (batch == null) {
            return buildLiveMetricsFromBatch(null);
        }
        RunningBatchHandle h = activeBatches.get(batch.getId());
        if (h != null) {
            return buildLiveMetricsFromHandle(h);
        }
        return buildLiveMetricsFromBatch(batch);
    }

    private LiveBatchMetrics buildLiveMetricsFromHandle(RunningBatchHandle h) {
        LiveBatchMetrics m = new LiveBatchMetrics();
        m.setBatchId(h.batchId);
        m.setBatchNo(h.batchNo);
        m.setStatus(h.status);
        m.setTotalJobs(h.totalJobs);
        m.setFinishedJobs(h.finishedJobs.get());
        m.setTotalRead(h.totalRead.get());
        m.setTotalWrite(h.totalWrite.get());
        m.setTotalDirty(h.totalDirty.get());
        long elapsedSec = Math.max(1L, (System.currentTimeMillis() - h.startEpochMs) / 1000L);
        m.setCurrentTps((double) h.totalWrite.get() / elapsedSec);
        Map<String, PipelineBottleneckAnalyzer.PipelineProfileSummary> profiles =
                new LinkedHashMap<String, PipelineBottleneckAnalyzer.PipelineProfileSummary>();
        for (Map.Entry<Long, PipelineBottleneckAnalyzer.PipelineProfileSummary> e : h.completedJobRunProfiles.entrySet()) {
            if (e.getKey() != null && e.getValue() != null) {
                profiles.put(String.valueOf(e.getKey()), e.getValue());
            }
        }
        for (Map.Entry<Long, java.util.Collection<ShardPipelineWorker.ShardMetrics>> e : h.jobRunLiveShardMetrics.entrySet()) {
            Long jrId = e.getKey();
            java.util.Collection<ShardPipelineWorker.ShardMetrics> col = e.getValue();
            List<PipelineBottleneckAnalyzer.PipelineProfileSummary> resumed = h.jobRunResumedShardProfiles.get(jrId);
            boolean hasLive = col != null && !col.isEmpty();
            boolean hasResumed = resumed != null && !resumed.isEmpty();
            if (jrId != null && (hasLive || hasResumed)) {
                List<ShardPipelineWorker.ShardMetrics> liveList = hasLive
                        ? new ArrayList<ShardPipelineWorker.ShardMetrics>(col)
                        : Collections.<ShardPipelineWorker.ShardMetrics>emptyList();
                PipelineBottleneckAnalyzer.PipelineProfileSummary liveAgg =
                        buildJobRunProfileSummary(resumed, liveList);
                if (liveAgg != null) {
                    profiles.put(String.valueOf(jrId), liveAgg);
                }
            }
        }
        m.setJobRunProfiles(profiles);
        populateHeapMetrics(m);
        return m;
    }

    private LiveBatchMetrics buildLiveMetricsFromBatch(MigExecBatch batch) {
        LiveBatchMetrics m = new LiveBatchMetrics();
        if (batch != null) {
            m.setBatchId(batch.getId());
            m.setBatchNo(batch.getBatchNo());
            m.setStatus(batch.getStatus());
            m.setTotalJobs(batch.getTotalJobs() != null ? batch.getTotalJobs() : Integer.valueOf(0));
            m.setFinishedJobs(batch.getFinishedJobs() != null ? batch.getFinishedJobs() : Integer.valueOf(0));
            m.setTotalRead(batch.getTotalRead() != null ? batch.getTotalRead() : Long.valueOf(0L));
            m.setTotalWrite(batch.getTotalWrite() != null ? batch.getTotalWrite() : Long.valueOf(0L));
            m.setTotalDirty(batch.getTotalDirty() != null ? batch.getTotalDirty() : Long.valueOf(0L));
            m.setCurrentTps(0.0);
            if (batch.getId() != null) {
                try {
                    List<MigExecJobRun> jrs = jobRunMapper.selectList(
                            new LambdaQueryWrapper<MigExecJobRun>()
                                    .select(MigExecJobRun::getId, MigExecJobRun::getProfileJson)
                                    .eq(MigExecJobRun::getBatchId, batch.getId()));
                    if (jrs != null && !jrs.isEmpty()) {
                        Map<String, PipelineBottleneckAnalyzer.PipelineProfileSummary> profiles =
                                new LinkedHashMap<String, PipelineBottleneckAnalyzer.PipelineProfileSummary>();
                        for (MigExecJobRun jr : jrs) {
                            PipelineBottleneckAnalyzer.PipelineProfileSummary parsed = parseProfileQuietly(jr.getProfileJson());
                            if (jr.getId() != null && parsed != null) {
                                profiles.put(String.valueOf(jr.getId()), parsed);
                            }
                        }
                        m.setJobRunProfiles(profiles);
                    }
                } catch (Exception ignored) {
                }
            }
        } else {
            m.setTotalJobs(Integer.valueOf(0));
            m.setFinishedJobs(Integer.valueOf(0));
            m.setTotalRead(Long.valueOf(0L));
            m.setTotalWrite(Long.valueOf(0L));
            m.setTotalDirty(Long.valueOf(0L));
            m.setCurrentTps(0.0);
        }
        populateHeapMetrics(m);
        return m;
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

    private void invalidateSystemCountsCache() {
        if (systemControllerProvider == null) {
            return;
        }
        final SystemController sc = systemControllerProvider.getIfAvailable();
        if (sc == null) {
            return;
        }
        sc.invalidateCountsCache();
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    sc.invalidateCountsCache();
                }
            });
        }
    }

    private void populateHeapMetrics(LiveBatchMetrics m) {
        Runtime rt = Runtime.getRuntime();
        m.setHeapUsedMb((rt.totalMemory() - rt.freeMemory()) / (1024 * 1024));
        m.setHeapMaxMb(rt.maxMemory() / (1024 * 1024));
    }

    private void executeBatchInternal(MigExecBatch batch, MigProject project, List<MigExecJobRun> jobRuns, boolean isResume) {
        if (!isResume) {
            MigExecBatch latest = batchMapper.selectById(batch.getId());
            if (latest != null && ("CANCELLED".equals(latest.getStatus()) || "PAUSED".equals(latest.getStatus()))) {
                log.info("Batch {} already {} before execution started; skipping", batch.getBatchNo(), latest.getStatus());
                return;
            }
        }
        int totalJobCount = batch.getTotalJobs() != null ? batch.getTotalJobs() : jobRuns.size();
        RunningBatchHandle handle = new RunningBatchHandle(batch.getId(), project.getId(), batch.getBatchNo(), totalJobCount);
        activeBatches.put(batch.getId(), handle);
        MigDatasource sourceDs = datasourceMapper.selectById(project.getSourceDsId());
        MigDatasource targetDs = datasourceMapper.selectById(project.getTargetDsId());
        DbDialect srcDialect = dialectRegistry.get(sourceDs.getDbType());
        DbDialect tgtDialect = dialectRegistry.get(targetDs.getDbType());
        Map<String, Map<String, String>> dicts = dictService.loadProjectDicts(project.getId());
        TableSequenceConfig tableSeqCfg = TableSequenceConfig.fromGlobalConfigJson(project.getGlobalConfigJson(), objectMapper);
        final TableSequenceManager tableSequenceManager = new TableSequenceManager(
                dsManager, targetDs, tgtDialect, project.getTargetSchema(), tableSeqCfg, false);

        batch.setStatus("RUNNING");
        if (batch.getStartTime() == null) {
            batch.setStartTime(LocalDateTime.now());
        }
        batchMapper.updateById(batch);
        invalidateOverviewCache();

        boolean anyFailed = false;
        int finishedJobs = 0;
        Path idMapDir = (batch.getIdmapDir() != null && !batch.getIdmapDir().trim().isEmpty())
                ? java.nio.file.Paths.get(batch.getIdmapDir().trim())
                : getProjectIdMapDir(project.getId());
        IdMapStore idMapStore = null;

        try {
            idMapStore = acquireProjectIdMapStore(project.getId(), idMapDir);
            // Build intra-batch DAG dependency graph for parallel execution of independent jobs
            Map<String, MigExecJobRun> runByCode = new LinkedHashMap<String, MigExecJobRun>();
            Map<String, MappingJobDsl> dslByCode = new HashMap<String, MappingJobDsl>();
            Map<String, Integer> inDegree = new HashMap<String, Integer>();
            Map<String, List<String>> dependents = new HashMap<String, List<String>>();
            Set<String> completedOkCodes = new HashSet<String>();
            Set<String> failedJobCodes = new HashSet<String>();

            for (MigExecJobRun jr : jobRuns) {
                runByCode.put(jr.getJobCode(), jr);
                inDegree.put(jr.getJobCode(), 0);
                dependents.put(jr.getJobCode(), new ArrayList<String>());
                if ("SUCCESS".equals(jr.getStatus())) {
                    finishedJobs++;
                    completedOkCodes.add(jr.getJobCode());
                    handle.totalRead.addAndGet(jr.getReadRows() != null ? jr.getReadRows() : 0L);
                    handle.totalWrite.addAndGet(jr.getWriteRows() != null ? jr.getWriteRows() : 0L);
                    handle.totalDirty.addAndGet(jr.getDirtyRows() != null ? jr.getDirtyRows() : 0L);
                } else {
                    dslByCode.put(jr.getJobCode(), objectMapper.readValue(jr.getDslSnapshotJson(), MappingJobDsl.class));
                }
            }
            handle.finishedJobs.set(finishedJobs);
            for (MigExecJobRun jr : jobRuns) {
                if (completedOkCodes.contains(jr.getJobCode())) {
                    continue;
                }
                MappingJobDsl dsl = dslByCode.get(jr.getJobCode());
                if (dsl != null && dsl.getDependsOn() != null) {
                    for (String dep : dsl.getDependsOn()) {
                        if (runByCode.containsKey(dep) && !completedOkCodes.contains(dep)) {
                            dependents.get(dep).add(jr.getJobCode());
                            inDegree.put(jr.getJobCode(), inDegree.get(jr.getJobCode()) + 1);
                        }
                    }
                }
            }

            Deque<String> readyQueue = new ArrayDeque<String>();
            for (MigExecJobRun jr : jobRuns) {
                if (!completedOkCodes.contains(jr.getJobCode()) && inDegree.get(jr.getJobCode()) == 0) {
                    readyQueue.add(jr.getJobCode());
                }
            }

            int maxConcurrentJobs = Math.max(1, properties.getMaxConcurrentJobs());
            boolean sshTunnelActive = dsManager.isSshTunnelEnabled(sourceDs) || dsManager.isSshTunnelEnabled(targetDs);
            boolean sameDs = isSameDatasource(sourceDs, targetDs);
            boolean anyJobUsesLookups = false;
            for (MappingJobDsl candidateDsl : dslByCode.values()) {
                if (LookupBatchPrefetcher.hasAnyLookups(candidateDsl)) {
                    anyJobUsesLookups = true;
                    break;
                }
            }
            int globalShards = resolveJvmMaxConcurrentShards();
            if (sshTunnelActive) {
                int sshCap = Math.max(1, properties.getSshMaxConcurrentShards());
                if (sshCap < globalShards) {
                    log.info("SSH tunnel detected on batch {}: capping batch concurrent shards {} -> {}",
                            batch.getBatchNo(), globalShards, sshCap);
                    globalShards = sshCap;
                }
            }
            int poolSize = dsManager.getConfiguredDynamicMaxPoolSize();
            if (anyJobUsesLookups) {
                int lookupBatchCap = computeLookupSafeParallelShards(poolSize, sameDs);
                if (lookupBatchCap < globalShards) {
                    log.info("DB lookups detected in batch {} (sameDs={}, poolSize={}): capping batch concurrent shards {} -> {}",
                            batch.getBatchNo(), sameDs, poolSize, globalShards, lookupBatchCap);
                    globalShards = lookupBatchCap;
                }
            } else if (sameDs) {
                int sameDsCap = Math.max(1, (poolSize - 4) / 2);
                if (sameDsCap < globalShards) {
                    globalShards = sameDsCap;
                }
            }
            final Semaphore batchShardPermits = new Semaphore(globalShards, true);
            ExecutorCompletionService<JobOutcome> ecs = new ExecutorCompletionService<JobOutcome>(taskExecutor);
            int inFlight = 0;

            while (!readyQueue.isEmpty() || inFlight > 0) {
                while (inFlight < maxConcurrentJobs && !readyQueue.isEmpty()) {
                    if (handle.cancelled.get() || handle.paused.get()) {
                        readyQueue.clear();
                        break;
                    }
                    final String code = readyQueue.poll();
                    final MigExecJobRun jr = runByCode.get(code);
                    final MappingJobDsl dsl = dslByCode.get(code);

                    boolean upstreamFailed = false;
                    if (dsl != null && dsl.getDependsOn() != null) {
                        for (String dep : dsl.getDependsOn()) {
                            if (failedJobCodes.contains(dep)) {
                                upstreamFailed = true;
                                break;
                            }
                        }
                    }
                    if (upstreamFailed) {
                        jr.setStatus("FAILED");
                        jr.setErrorMsg("上游依赖任务失败，已跳过执行");
                        jobRunMapper.updateById(jr);
                        failedJobCodes.add(code);
                        anyFailed = true;
                        for (String next : dependents.get(code)) {
                            int d = inDegree.get(next) - 1;
                            inDegree.put(next, d);
                            if (d == 0) {
                                readyQueue.add(next);
                            }
                        }
                        continue;
                    }

                    final IdMapStore activeIdMapStore = idMapStore;
                    inFlight++;
                    ecs.submit(() -> {
                        boolean ok = executeSingleJobRun(batch, project, sourceDs, targetDs, srcDialect, tgtDialect,
                                jr, dsl, dicts, activeIdMapStore, tableSequenceManager, handle, batchShardPermits, isResume);
                        return new JobOutcome(code, ok);
                    });
                }

                if (inFlight == 0) {
                    break;
                }
                JobOutcome outcome = ecs.take().get();
                inFlight--;

                if (outcome.success) {
                    finishedJobs++;
                    handle.finishedJobs.set(finishedJobs);
                    completedOkCodes.add(outcome.jobCode);
                } else {
                    failedJobCodes.add(outcome.jobCode);
                    anyFailed = true;
                }
                idMapStore.flush();

                for (String next : dependents.get(outcome.jobCode)) {
                    int d = inDegree.get(next) - 1;
                    inDegree.put(next, d);
                    if (d == 0) {
                        readyQueue.add(next);
                    }
                }

                batch.setFinishedJobs(finishedJobs);
                ShardAggregate progressAgg = aggregateShardCountsForBatchSafe(batch.getId());
                if (progressAgg != null) {
                    batch.setTotalRead(Math.max(progressAgg.readRows, handle.totalRead.get()));
                    batch.setTotalWrite(Math.max(progressAgg.writeRows, handle.totalWrite.get()));
                    batch.setTotalDirty(Math.max(progressAgg.dirtyRows, handle.totalDirty.get()));
                } else {
                    batch.setTotalRead(handle.totalRead.get());
                    batch.setTotalWrite(handle.totalWrite.get());
                    batch.setTotalDirty(handle.totalDirty.get());
                }
                batchMapper.updateById(batch);
            }

            if (handle.cancelled.get()) {
                batch.setStatus("CANCELLED");
            } else if (handle.paused.get() && finishedJobs < jobRuns.size()) {
                batch.setStatus("PAUSED");
            } else if (anyFailed) {
                batch.setStatus(finishedJobs > 0 ? "PARTIAL_FAIL" : "FAILED");
            } else {
                batch.setStatus("SUCCESS");
            }
            handle.status = batch.getStatus();
        } catch (Exception e) {
            log.error("Batch execution error batchId={}", batch.getId(), e);
            batch.setStatus("FAILED");
            handle.status = "FAILED";
        } finally {
            if (idMapStore != null) {
                releaseProjectIdMapStore(project.getId());
            }
            batch.setEndTime(LocalDateTime.now());
            batch.setFinishedJobs(finishedJobs);
            // Authoritative terminal writeback from mig_exec_shard (includes SUCCESS/FUSED/FAILED/CANCELLED/PAUSED shards)
            ShardAggregate finalBatchAgg = aggregateShardCountsForBatchSafe(batch.getId());
            if (finalBatchAgg != null) {
                batch.setTotalRead(finalBatchAgg.readRows);
                batch.setTotalWrite(finalBatchAgg.writeRows);
                batch.setTotalDirty(finalBatchAgg.dirtyRows);
                handle.totalRead.set(finalBatchAgg.readRows);
                handle.totalWrite.set(finalBatchAgg.writeRows);
                handle.totalDirty.set(finalBatchAgg.dirtyRows);
            } else {
                batch.setTotalRead(handle.totalRead.get());
                batch.setTotalWrite(handle.totalWrite.get());
                batch.setTotalDirty(handle.totalDirty.get());
            }
            batchMapper.updateById(batch);
            activeBatches.remove(batch.getId());
            invalidateOverviewCache();
            // Retain per-project idmap.db across batches so subsequent SELECTED child jobs can resolve idLookup()
        }
    }

    private static final class JobOutcome {
        final String jobCode;
        final boolean success;
        JobOutcome(String jobCode, boolean success) {
            this.jobCode = jobCode;
            this.success = success;
        }
    }

    private void deleteDirQuietly(Path dir) {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        try {
            java.util.stream.Stream<Path> walk = Files.walk(dir);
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
        } catch (Exception e) {
            log.debug("IdMap directory cleanup skipped for {}: {}", dir, e.getMessage());
        }
    }

    private boolean executeSingleJobRun(
            MigExecBatch batch, MigProject project, MigDatasource sourceDs, MigDatasource targetDs,
            DbDialect srcDialect, DbDialect tgtDialect, MigExecJobRun jr, MappingJobDsl dsl,
            Map<String, Map<String, String>> dicts, IdMapStore idMapStore,
            TableSequenceManager tableSequenceManager,
            RunningBatchHandle handle, Semaphore batchShardPermits, boolean isResume) {

        long jobStartMs = System.currentTimeMillis();
        List<PostSqlExecutor.PostSqlExecItem> prevPreItems = isResume
                ? extractPreSqlItems(parsePostSqlReportItems(jr.getPostSqlReportJson()))
                : Collections.<PostSqlExecutor.PostSqlExecItem>emptyList();

        jr.setStatus("RUNNING");
        if (jr.getStartTime() == null) jr.setStartTime(LocalDateTime.now());
        jr.setErrorMsg(null);
        boolean clearPostSqlAtStart = !isResume;
        if (clearPostSqlAtStart) {
            jr.setPostSqlStatus(null);
            jr.setPostSqlReportJson(null);
        }
        jobRunMapper.updateById(jr);
        clearJobRunNullableColumns(jr.getId(), true, clearPostSqlAtStart);

        Set<String> jobTableSeqCodes = TableSequenceManager.extractTableSeqCodes(dsl);
        final TableSequenceManager.JobScopedSequenceView jobTableSeqView = tableSequenceManager != null
                ? tableSequenceManager.newJobScopedView(jobTableSeqCodes)
                : null;

        final boolean sameDs = isSameDatasource(sourceDs, targetDs);
        final int poolSize = dsManager.getConfiguredDynamicMaxPoolSize();
        final boolean hasTargetLookups = LookupBatchPrefetcher.hasTargetLookups(dsl);
        final boolean hasSourceLookups = LookupBatchPrefetcher.hasSourceLookups(dsl);
        final boolean hasAnyLookups = hasTargetLookups || hasSourceLookups;
        final int maxConcurrentLookupQueries = computeMaxConcurrentLookupQueries(
                poolSize, sameDs, hasTargetLookups && hasSourceLookups);

        final TargetLookupCache targetLookupCache = new TargetLookupCache(
                dsManager, targetDs, tgtDialect, project.getTargetSchema(), "targetSql/targetRow")
                .configureRuntime(
                        handle.cancelled,
                        handle::registerActiveStatement,
                        handle::unregisterActiveStatement,
                        maxConcurrentLookupQueries,
                        properties.getLookupCacheMaxEntries(),
                        properties.getLookupQueryTimeoutSec(),
                        properties.getLookupSlowQueryThresholdMs())
                .setColumnMetaResolver(buildCachedColumnMetaResolver(project.getTargetDsId(), project.getTargetSchema()));
        final TargetLookupCache sourceLookupCache = new TargetLookupCache(
                dsManager, sourceDs, srcDialect, project.getSourceSchema(), "sourceSql/sourceRow")
                .configureRuntime(
                        handle.cancelled,
                        handle::registerActiveStatement,
                        handle::unregisterActiveStatement,
                        maxConcurrentLookupQueries,
                        properties.getLookupCacheMaxEntries(),
                        properties.getLookupQueryTimeoutSec(),
                        properties.getLookupSlowQueryThresholdMs())
                .setColumnMetaResolver(buildCachedColumnMetaResolver(project.getSourceDsId(), project.getSourceSchema()));

        List<PostSqlExecutor.PostSqlExecItem> accumulatedCleanReport = new ArrayList<PostSqlExecutor.PostSqlExecItem>();
        final java.util.concurrent.ConcurrentLinkedQueue<ShardPipelineWorker.ShardMetrics> liveJobShardMetrics =
                new java.util.concurrent.ConcurrentLinkedQueue<ShardPipelineWorker.ShardMetrics>();
        final List<PipelineBottleneckAnalyzer.PipelineProfileSummary> resumedShardProfiles =
                new CopyOnWriteArrayList<PipelineBottleneckAnalyzer.PipelineProfileSummary>();
        if (jr.getId() != null) {
            handle.jobRunLiveShardMetrics.put(jr.getId(), liveJobShardMetrics);
            handle.jobRunResumedShardProfiles.put(jr.getId(), resumedShardProfiles);
        }

        try {
            // 0. Load existing shards (for RESUME detection) and pre-check incremental watermark window
            MappingJobDsl.IncrementalSpec incSpec = (dsl.getSource() != null) ? dsl.getSource().getIncremental() : null;
            boolean incrementalActive = incSpec != null && incSpec.isEnabled()
                    && incSpec.getWatermarkColumn() != null && !incSpec.getWatermarkColumn().trim().isEmpty()
                    && dsl.getSource().getBaseTable() != null
                    && !"UNION".equalsIgnoreCase(dsl.getSource().getMode())
                    && !"CUSTOM_SQL".equalsIgnoreCase(dsl.getSource().getMode());

            List<MigExecShard> shards = shardMapper.selectList(
                    new LambdaQueryWrapper<MigExecShard>().eq(MigExecShard::getJobRunId, jr.getId())
                            .orderByAsc(MigExecShard::getShardIndex));

            boolean hasCompletedShardsBeforeRun = false;
            for (MigExecShard existingShard : shards) {
                if ("SUCCESS".equalsIgnoreCase(existingShard.getStatus())) {
                    hasCompletedShardsBeforeRun = true;
                    break;
                }
            }

            String pendingWatermarkUpper = null;
            WatermarkWindow initialIncWindow = null;
            if (incrementalActive && shards.isEmpty()) {
                try (Connection incConn = dsManager.getConnection(sourceDs)) {
                    initialIncWindow = computeWatermarkWindow(incConn, srcDialect, project, jr, dsl.getSource(), incSpec);
                }
                if (initialIncWindow.noNewData) {
                    log.info("增量水位线无新数据，跳过同步: job={}, col={}, watermark={}",
                            jr.getJobCode(), incSpec.getWatermarkColumn(), initialIncWindow.lastValue);
                    jr.setTotalShards(0);
                    jr.setFinishedShards(0);
                    jr.setReadRows(0L);
                    jr.setWriteRows(0L);
                    jr.setDirtyRows(0L);
                    jr.setAvgTps(0.0);
                    jr.setSeqSyncStatus("SKIPPED");
                    boolean skipPreSqlOnResume = isResume
                            && shouldSkipPreSqlOnResume(prevPreItems, hasCompletedShardsBeforeRun);
                    boolean preSqlOk = executePreSqlsForJobRun(
                            batch, project, targetDs, tgtDialect, jr, dsl,
                            true, isResume, skipPreSqlOnResume, hasCompletedShardsBeforeRun,
                            prevPreItems, accumulatedCleanReport, handle);
                    boolean cleanOk = preSqlOk;
                    if (preSqlOk && !handle.cancelled.get() && !handle.paused.get()) {
                        cleanOk = executePostSqlsForJobRun(
                                batch, project, targetDs, tgtDialect, jr, dsl, 0L,
                                Collections.<String, Long>emptyMap(), accumulatedCleanReport, handle);
                    }
                    if (handle.cancelled.get()) {
                        jr.setStatus("CANCELLED");
                    } else if (handle.paused.get()) {
                        jr.setStatus("PAUSED");
                    } else {
                        jr.setStatus(cleanOk ? "SUCCESS" : "FAILED");
                    }
                    if ("SUCCESS".equals(jr.getStatus())) {
                        jr.setErrorMsg(null);
                    }
                    jr.setEndTime(LocalDateTime.now());
                    jobRunMapper.updateById(jr);
                    if ("SUCCESS".equals(jr.getStatus())) {
                        clearJobRunNullableColumns(jr.getId(), true, false);
                    }
                    return cleanOk && !handle.cancelled.get() && !handle.paused.get();
                }
            }

            // 1a. Execute optional preClean TRUNCATE (fresh run only) before Pre-SQL
            if (!isResume) {
                boolean anyTruncate = false;
                for (MappingJobDsl.TargetTableSpec ts : dsl.getTargets()) {
                    if (ts != null && ts.getWriteStrategy() != null
                            && "TRUNCATE".equalsIgnoreCase(ts.getWriteStrategy().getPreCleanMode())) {
                        anyTruncate = true;
                        break;
                    }
                }
                if (anyTruncate) {
                    try (Connection truncConn = dsManager.getConnection(targetDs)) {
                        for (MappingJobDsl.TargetTableSpec ts : dsl.getTargets()) {
                            if (ts != null && ts.getWriteStrategy() != null
                                    && "TRUNCATE".equalsIgnoreCase(ts.getWriteStrategy().getPreCleanMode())) {
                                String tSchema = (ts.getSchema() != null && !ts.getSchema().trim().isEmpty())
                                        ? ts.getSchema().trim() : project.getTargetSchema();
                                tgtDialect.lifecycleHook().truncateTable(truncConn, tSchema, ts.getTable(), tgtDialect.sqlQuoter());
                            }
                        }
                    }
                }
            }

            // 1b. Execute target-table Pre-SQLs AFTER TRUNCATE and BEFORE sequence cursor inspection & shard writes
            boolean skipPreSqlOnResume = isResume && shouldSkipPreSqlOnResume(prevPreItems, hasCompletedShardsBeforeRun);
            boolean preSqlOk = executePreSqlsForJobRun(
                    batch, project, targetDs, tgtDialect, jr, dsl,
                    false, isResume, skipPreSqlOnResume, hasCompletedShardsBeforeRun,
                    prevPreItems, accumulatedCleanReport, handle);
            if (!preSqlOk || handle.cancelled.get() || handle.paused.get()) {
                jr.setStatus(handle.cancelled.get() ? "CANCELLED"
                        : (handle.paused.get() ? "PAUSED" : "FAILED"));
                jr.setEndTime(LocalDateTime.now());
                jobRunMapper.updateById(jr);
                return false;
            }
            if (!accumulatedCleanReport.isEmpty()) {
                jobRunMapper.updateById(jr);
            }

            // 1c. Inspect target tables and initialize SequenceBlockAllocator (after TRUNCATE & Pre-SQL)
            Map<String, List<ColumnMeta>> targetColMetas = new LinkedHashMap<String, List<ColumnMeta>>();
            Map<String, List<ColumnMeta>> targetColsByTable = new LinkedHashMap<String, List<ColumnMeta>>();
            Map<String, String> targetPkCols = new LinkedHashMap<String, String>();
            SequenceBlockAllocator seqAllocator = new SequenceBlockAllocator();
            if (!jobTableSeqCodes.isEmpty() && tableSequenceManager != null) {
                tableSequenceManager.preloadCodes(jobTableSeqCodes);
            }

            try (Connection tgtConn = dsManager.getConnection(targetDs)) {
                for (MappingJobDsl.TargetTableSpec ts : dsl.getTargets()) {
                    String tKey = ts.getTargetId() != null ? ts.getTargetId() : ts.getTable();
                    String tSchema = (ts.getSchema() != null && !ts.getSchema().trim().isEmpty())
                            ? ts.getSchema().trim() : project.getTargetSchema();
                    TableMeta tm = inspectTableCached(project.getTargetDsId(), tSchema, ts.getTable(), tgtConn, tgtDialect);
                    targetColMetas.put(tKey, tm.getColumns());
                    List<ColumnMeta> mappedCols = new ArrayList<ColumnMeta>();
                    Map<String, ColumnMeta> byLower = new HashMap<String, ColumnMeta>();
                    for (ColumnMeta c : tm.getColumns()) {
                        byLower.put(c.getName().toLowerCase(), c);
                    }
                    for (MappingJobDsl.FieldMappingSpec fm : MappingJobDsl.effectiveFieldMappings(ts)) {
                        String tgtColName = fm.getTargetCol().trim();
                        ColumnMeta c = byLower.get(tgtColName.toLowerCase());
                        if (c == null) {
                            c = new ColumnMeta();
                            c.setName(tgtColName);
                        }
                        mappedCols.add(c);
                    }
                    // Key by tKey (targetId + fallback table) so multi-branch same-table targets don't overwrite column labels
                    targetColsByTable.put(tKey, mappedCols);
                    if (ts.getTable() != null && !ts.getTable().trim().isEmpty()) {
                        targetColsByTable.put(tKey + "::" + ts.getTable(), mappedCols);
                        targetColsByTable.putIfAbsent(ts.getTable(), mappedCols);
                    }

                    String pkCol = (ts.getPkStrategy() != null
                            && ts.getPkStrategy().getPkColumn() != null
                            && !ts.getPkStrategy().getPkColumn().trim().isEmpty())
                            ? ts.getPkStrategy().getPkColumn().trim()
                            : (tm.getPrimaryKeys().isEmpty() ? null : tm.getPrimaryKeys().get(0));
                    if (pkCol == null) {
                        for (ColumnMeta c : tm.getColumns()) {
                            if (c.isAutoIncrement()) {
                                pkCol = c.getName();
                                break;
                            }
                        }
                    }
                    if (pkCol != null) {
                        targetPkCols.put(tKey, pkCol);
                    }
                    long nextStart = 1L;
                    if (pkCol != null && needsSequenceAllocator(dsl, ts)) {
                        SequenceMeta seqMeta = tgtDialect.metadataInspector()
                                .inspectAutoIncrement(tgtConn, tSchema, ts.getTable(), pkCol);
                        if (seqMeta != null) {
                            long maxTbl = seqMeta.getMaxTableValue() != null ? seqMeta.getMaxTableValue() : 0L;
                            long seqVal = seqMeta.getCurrentValue() != null ? seqMeta.getCurrentValue() : 0L;
                            nextStart = Math.max(maxTbl, seqVal) + 1L;
                        }
                    }
                    seqAllocator.initTableCursor(ts.getTable(), nextStart);
                }
            }

            // 2. Apply incremental watermark window (if active), compile source SQL and plan/load shards
            final SourceSqlBuilder.CompiledSourceSql compiledSource;
            try (Connection srcConn = dsManager.getConnection(sourceDs)) {
                if (incrementalActive) {
                    if (shards.isEmpty()) {
                        WatermarkWindow window = initialIncWindow != null
                                ? initialIncWindow
                                : computeWatermarkWindow(srcConn, srcDialect, project, jr, dsl.getSource(), incSpec);
                        pendingWatermarkUpper = window.upperBound;
                        if (pendingWatermarkUpper != null) {
                            incSpec.setLockedUpperBound(pendingWatermarkUpper);
                        }
                        if (window.predicate != null && !window.predicate.isEmpty()) {
                            String origWhere = dsl.getSource().getWhereClause();
                            String mergedWhere = (origWhere != null && !origWhere.trim().isEmpty())
                                    ? "(" + origWhere.trim() + ") AND (" + window.predicate + ")"
                                    : window.predicate;
                            dsl.getSource().setWhereClause(mergedWhere);
                            // Persist locked watermark window & upperBound inside jobRun DSL snapshot so RESUME reuses exact same window
                            jr.setDslSnapshotJson(objectMapper.writeValueAsString(dsl));
                            jobRunMapper.updateById(jr);
                        } else if (pendingWatermarkUpper != null) {
                            jr.setDslSnapshotJson(objectMapper.writeValueAsString(dsl));
                            jobRunMapper.updateById(jr);
                        }
                    } else {
                        // On RESUME with existing shards, preserve the interrupted run's locked upper bound
                        // (NEVER re-query live source MAX, which would advance watermark past pause-window rows!)
                        if (incSpec.getLockedUpperBound() != null && !incSpec.getLockedUpperBound().trim().isEmpty()) {
                            pendingWatermarkUpper = incSpec.getLockedUpperBound().trim();
                        } else {
                            pendingWatermarkUpper = extractLockedWatermarkUpperFromWhere(dsl.getSource().getWhereClause());
                        }
                    }
                }

                com.company.migrator.spi.MetadataInspector cachedSrcInspector = buildCachedInspector(
                        project.getSourceDsId(), project.getSourceSchema(), srcDialect.metadataInspector());
                compiledSource = SourceSqlBuilder.build(dsl, project.getSourceSchema(),
                        srcConn, cachedSrcInspector, srcDialect.sqlQuoter(),
                        transformEngine, properties.isEnableColumnPruning(),
                        properties.isEnableSourceLookupJoinPushdown());

                if (shards.isEmpty()) {
                    SourceSplitRequest splitReq = buildSplitRequest(dsl, project.getSourceDsId(), project.getSourceSchema(), srcConn, srcDialect);
                    List<ShardSpec> specs = srcDialect.splitStrategy().planShards(srcConn, splitReq);
                    shards = new ArrayList<MigExecShard>(specs.size());
                    for (ShardSpec sp : specs) {
                        MigExecShard sh = new MigExecShard();
                        sh.setBatchId(batch.getId());
                        sh.setJobRunId(jr.getId());
                        sh.setShardIndex(sp.getShardIndex());
                        sh.setSplitStrategy(sp.getStrategy());
                        sh.setSplitRangeJson(objectMapper.writeValueAsString(sp));
                        sh.setStatus("PENDING");
                        sh.setReadRows(0L);
                        sh.setWriteRows(0L);
                        sh.setDirtyRows(0L);
                        sh.setRetryCount(0);
                        shards.add(sh);
                    }
                    batchInsertShards(shards);
                    jr.setTotalShards(shards.size());
                    jobRunMapper.updateById(jr);
                }
            }

            // 2b. Compile LookupBatchPrefetcher & mark source lookups pushed down into native SQL LEFT JOIN
            final LookupBatchPrefetcher lookupPrefetcher = hasAnyLookups
                    ? LookupBatchPrefetcher.compile(dsl, compiledSource.getColumnAliases())
                    : null;
            if (lookupPrefetcher != null && !compiledSource.getPushedSourceLookupKeys().isEmpty()) {
                lookupPrefetcher.markPushedSourceLookups(compiledSource.getPushedSourceLookupKeys());
            }
            final boolean activeSourceLookups = lookupPrefetcher != null
                    ? lookupPrefetcher.hasActiveSourceLookups() : hasSourceLookups;
            final boolean activeAnyLookups = hasTargetLookups || activeSourceLookups;
            if (!compiledSource.getPushedSourceLookups().isEmpty()) {
                log.info("Job {} pushed down {} source lookup(s) into native SQL LEFT JOIN (remainingActiveSourceLookups={})",
                        jr.getJobCode(), compiledSource.getPushedSourceLookups().size(), activeSourceLookups);
            }

            // 3. Dispatch pending/failed shards concurrently (bounded by parallelShards)
            int maxDirty = (dsl.getRuntimePolicy() != null && dsl.getRuntimePolicy().getMaxDirtyRows() > 0)
                    ? dsl.getRuntimePolicy().getMaxDirtyRows() : properties.getDefaultMaxDirtyRows();
            double maxDirtyRatio = (dsl.getRuntimePolicy() != null && dsl.getRuntimePolicy().getMaxDirtyRatio() > 0.0
                    && dsl.getRuntimePolicy().getMaxDirtyRatio() <= 1.0)
                    ? dsl.getRuntimePolicy().getMaxDirtyRatio() : properties.getDefaultMaxDirtyRatio();
            int fetchSize = (dsl.getRuntimePolicy() != null && dsl.getRuntimePolicy().getFetchSize() > 0)
                    ? dsl.getRuntimePolicy().getFetchSize() : properties.getDefaultFetchSize();
            int defaultParallel = Math.max(1, properties.getDefaultParallelShards());
            boolean sshTunnelActive = dsManager.isSshTunnelEnabled(sourceDs) || dsManager.isSshTunnelEnabled(targetDs);
            int maxAllowedShards = resolveJvmMaxConcurrentShards();
            if (sshTunnelActive) {
                maxAllowedShards = Math.min(maxAllowedShards, Math.max(1, properties.getSshMaxConcurrentShards()));
            }
            if (activeAnyLookups) {
                int lookupSafeCap = computeLookupSafeParallelShards(poolSize, sameDs);
                if (lookupSafeCap < maxAllowedShards) {
                    log.info("Job {} uses active DB lookups (sameDs={}, poolSize={}, target={}, source={}): capping parallelShards {} -> {}, maxConcurrentLookupQueries={}",
                            jr.getJobCode(), sameDs, poolSize, hasTargetLookups, activeSourceLookups,
                            maxAllowedShards, lookupSafeCap, maxConcurrentLookupQueries);
                    maxAllowedShards = lookupSafeCap;
                }
            } else if (sameDs) {
                maxAllowedShards = Math.min(maxAllowedShards, Math.max(1, (poolSize - 4) / 2));
            }
            int configuredParallel = dsl.getRuntimePolicy() != null ? dsl.getRuntimePolicy().getParallelShards() : 0;
            int plannedShardCount = Math.max(1, shards.size());
            int parallelShards;
            if (configuredParallel > 0) {
                parallelShards = Math.min(configuredParallel, maxAllowedShards);
            } else {
                // Auto mode (0): match actual planned shard count up to safe runtime cap
                parallelShards = Math.min(Math.max(1, Math.min(plannedShardCount, Math.max(defaultParallel, plannedShardCount))), maxAllowedShards);
            }
            final Semaphore shardPermits = new Semaphore(parallelShards, true);

            final AtomicInteger finishedShards = new AtomicInteger(0);
            final AtomicLong jobRead = new AtomicLong(0);
            final AtomicLong jobWrite = new AtomicLong(0);
            final AtomicLong jobDirty = new AtomicLong(0);
            final ConcurrentHashMap<String, AtomicLong> writtenByTarget = new ConcurrentHashMap<String, AtomicLong>();
            if (dsl.getTargets() != null) {
                for (MappingJobDsl.TargetTableSpec ts : dsl.getTargets()) {
                    if (ts == null || ts.getTable() == null || ts.getTable().trim().isEmpty()) {
                        continue;
                    }
                    String tSchema = (ts.getSchema() != null && !ts.getSchema().trim().isEmpty())
                            ? ts.getSchema().trim() : project.getTargetSchema();
                    writtenByTarget.putIfAbsent(targetWriteKey(tSchema, ts.getTable()), new AtomicLong(0L));
                }
            }
            final DbDialect trackingTgtDialect = wrapDialectForTargetWriteTracking(tgtDialect, writtenByTarget);

            // Pre-accumulate previously completed shards (for RESUME) into BOTH job & batch counters
            boolean hasResumedCompletedShards = false;
            List<MigExecShard> pendingShards = new ArrayList<MigExecShard>();
            for (MigExecShard sh : shards) {
                if ("SUCCESS".equals(sh.getStatus())) {
                    hasResumedCompletedShards = true;
                    finishedShards.incrementAndGet();
                    long sRead = sh.getReadRows() != null ? sh.getReadRows() : 0L;
                    long sWrite = sh.getWriteRows() != null ? sh.getWriteRows() : 0L;
                    long sDirty = sh.getDirtyRows() != null ? sh.getDirtyRows() : 0L;
                    jobRead.addAndGet(sRead);
                    jobWrite.addAndGet(sWrite);
                    jobDirty.addAndGet(sDirty);
                    handle.totalRead.addAndGet(sRead);
                    handle.totalWrite.addAndGet(sWrite);
                    handle.totalDirty.addAndGet(sDirty);
                    PipelineBottleneckAnalyzer.PipelineProfileSummary prevProf = parseProfileQuietly(sh.getProfileJson());
                    if (prevProf != null) {
                        resumedShardProfiles.add(prevProf);
                    }
                } else {
                    pendingShards.add(sh);
                }
            }

            final AtomicInteger jobDirtyCounter = new AtomicInteger((int) jobDirty.get());
            final AtomicLong jobReadCounter = new AtomicLong(jobRead.get());

            // 2c. Adaptive L1 JVM -> L2 off-heap MapDB preload for static lookup tables once before shard dispatch
            final int lookupBatchSize = properties.getLookupBatchSize();
            final int lookupCompositeBatchSize = properties.getLookupCompositeBatchSize();
            if (lookupPrefetcher != null && activeAnyLookups && !pendingShards.isEmpty()
                    && !handle.cancelled.get() && !handle.paused.get()) {
                int l1Threshold = properties.getLookupSmallTablePreloadThreshold();
                int l2OffHeapThreshold = properties.getLookupOffHeapPreloadThreshold();
                long preloadMaxTimeMs = properties.getLookupPreloadMaxTimeMs();
                if (l1Threshold > 0 || l2OffHeapThreshold > 0) {
                    Set<String> activeWriteTargetTablesLower = new HashSet<String>();
                    if (dsl.getTargets() != null) {
                        for (MappingJobDsl.TargetTableSpec ts : dsl.getTargets()) {
                            if (ts == null || ts.getTable() == null || ts.getTable().trim().isEmpty()) {
                                continue;
                            }
                            String tNameLow = ts.getTable().trim().toLowerCase(Locale.ROOT);
                            activeWriteTargetTablesLower.add(tNameLow);
                            String tSchema = (ts.getSchema() != null && !ts.getSchema().trim().isEmpty())
                                    ? ts.getSchema().trim() : project.getTargetSchema();
                            if (tSchema != null && !tSchema.trim().isEmpty()) {
                                activeWriteTargetTablesLower.add(
                                        tSchema.trim().toLowerCase(Locale.ROOT) + "." + tNameLow);
                            }
                        }
                    }
                    Path offHeapTempDir = workDirManager.getTmpDir();
                    try {
                        Files.createDirectories(offHeapTempDir);
                    } catch (Exception dirEx) {
                        log.warn("Failed to create lookup off-heap temp dir {}: {}", offHeapTempDir, dirEx.getMessage());
                    }
                    lookupPrefetcher.preloadSmallTables(
                            targetLookupCache, sourceLookupCache,
                            activeWriteTargetTablesLower,
                            l1Threshold, l2OffHeapThreshold, preloadMaxTimeMs, offHeapTempDir,
                            handle.cancelled);
                }
            }

            // Acquire per-job, per-batch and JVM-global shard permits BEFORE submitting to etlShardExecutor
            // to eliminate head-of-line thread starvation and prevent HikariCP pool exhaustion across concurrent batches.
            boolean allShardsOk = true;
            List<Future<Boolean>> futures = new ArrayList<Future<Boolean>>();
            for (final MigExecShard sh : pendingShards) {
                if (handle.cancelled.get() || handle.paused.get()
                        || isJobFusedFast(jobDirtyCounter, jobReadCounter, maxDirty, maxDirtyRatio)) {
                    allShardsOk = false;
                    break;
                }
                boolean shardAcquired = false;
                boolean batchAcquired = false;
                boolean jvmAcquired = false;
                try {
                    shardAcquired = acquireSemaphoreResponsive(
                            shardPermits, handle, jobDirtyCounter, jobReadCounter, maxDirty, maxDirtyRatio);
                    if (!shardAcquired) {
                        allShardsOk = false;
                        break;
                    }
                    if (batchShardPermits != null) {
                        batchAcquired = acquireSemaphoreResponsive(
                                batchShardPermits, handle, jobDirtyCounter, jobReadCounter, maxDirty, maxDirtyRatio);
                        if (!batchAcquired) {
                            allShardsOk = false;
                            break;
                        }
                    }
                    jvmAcquired = acquireJvmGateResponsive(
                            handle, jobDirtyCounter, jobReadCounter, maxDirty, maxDirtyRatio);
                    if (!jvmAcquired) {
                        allShardsOk = false;
                        break;
                    }
                    if (handle.cancelled.get() || handle.paused.get()
                            || isJobFusedFast(jobDirtyCounter, jobReadCounter, maxDirty, maxDirtyRatio)) {
                        allShardsOk = false;
                        break;
                    }

                    final boolean releaseBatchPermit = batchAcquired;
                    Future<Boolean> submitted = shardExecutor.submit(() -> {
                        ShardPipelineWorker.ShardMetrics shardMetrics = new ShardPipelineWorker.ShardMetrics();
                        DirtyRecordSink dirtySink = null;
                        boolean registeredLiveMetric = false;
                        try {
                            if (handle.cancelled.get() || handle.paused.get()) {
                                return false;
                            }
                            liveJobShardMetrics.add(shardMetrics);
                            registeredLiveMetric = true;
                            sh.setStatus("RUNNING");
                            sh.setStartTime(LocalDateTime.now());
                            sh.setEndTime(null);
                            sh.setErrorMsg(null);
                            sh.setReadRows(0L);
                            sh.setWriteRows(0L);
                            sh.setDirtyRows(0L);
                            sh.setRetryCount((sh.getRetryCount() != null ? sh.getRetryCount() : 0) + (isResume ? 1 : 0));
                            shardMapper.updateById(sh);

                            try (Connection sConn = borrowConnectionWithRetry(sourceDs, handle);
                                 Connection tConn = borrowConnectionWithRetry(targetDs, handle)) {
                                if (dsl.getSource() != null && "CUSTOM_SQL".equalsIgnoreCase(dsl.getSource().getMode())) {
                                    SourceSqlBuilder.applySessionSchema(sConn, sourceDs.getDbType(), project.getSourceSchema());
                                }
                                ShardSpec spec = objectMapper.readValue(sh.getSplitRangeJson(), ShardSpec.class);
                                TransformEngine.TransformContext tCtx = new TransformEngine.TransformContext(
                                        seqAllocator.newShardSequenceView(), dicts, idMapStore, targetLookupCache, sourceLookupCache,
                                        jobTableSeqView != null ? jobTableSeqView : tableSequenceManager);
                                dirtySink = new DirtyRecordSink(
                                        batch.getId(), batch.getBatchNo(), jr.getId(), sh.getId(), maxDirty, maxDirtyRatio,
                                        dirtyMapper, workDirManager, objectMapper, targetColsByTable,
                                        jobDirtyCounter, jobReadCounter);
                                dirtySink.setSqlSessionFactory(this.sqlSessionFactory);
                                ShardPipelineWorker worker = new ShardPipelineWorker();
                                ShardPipelineWorker.PipelineOptions pipeOpts = new ShardPipelineWorker.PipelineOptions();
                                long maxHeapMb = Runtime.getRuntime().maxMemory() / (1024L * 1024L);
                                pipeOpts.setCommitBatchCount(Math.min(maxHeapMb >= 6144L ? 4 : 2, Math.max(1, properties.getDefaultCommitBatchCount())));
                                pipeOpts.setEnableAsyncWriter(properties.isEnableAsyncWriter());
                                pipeOpts.setWriterExecutor(writerExecutor);
                                pipeOpts.setOpengaussAsyncCommit(properties.isOpengaussAsyncCommit());
                                pipeOpts.setEnableStagingUpsert(properties.isEnableStagingUpsert());
                                pipeOpts.setEnableClientNotNullPrecheck(properties.isEnableClientNotNullPrecheck());
                                pipeOpts.setMetrics(shardMetrics);
                                pipeOpts.setLookupPrefetcher(lookupPrefetcher);
                                pipeOpts.setLookupBatchSize(lookupBatchSize);
                                pipeOpts.setLookupCompositeBatchSize(lookupCompositeBatchSize);
                                ShardPipelineWorker.ShardMetrics m = worker.runShard(
                                        sConn, tConn, srcDialect, trackingTgtDialect, compiledSource, spec, dsl,
                                        project.getTargetSchema(), targetColMetas, transformEngine, tCtx, dirtySink,
                                        readerExecutor, handle.cancelled, handle.paused, fetchSize,
                                        properties.getDefaultQueueCapacity(),
                                        handle.totalRead, handle.totalWrite, handle.totalDirty, pipeOpts);

                                if (m.pausedBeforeCommit) {
                                    if (registeredLiveMetric) {
                                        liveJobShardMetrics.remove(shardMetrics);
                                    }
                                    sh.setStatus("PENDING");
                                    sh.setReadRows(0L);
                                    sh.setWriteRows(0L);
                                    sh.setDirtyRows(0L);
                                    sh.setEndTime(null);
                                    shardMapper.updateById(sh);
                                    return false;
                                }

                                long rRows = m.readRows.get();
                                long wRows = m.writeRows.get();
                                long dRows = m.dirtyRows.get();
                                sh.setReadRows(rRows);
                                sh.setWriteRows(wRows);
                                sh.setDirtyRows(dRows);
                                sh.setProfileJson(serializeProfileQuietly(PipelineBottleneckAnalyzer.fromShard(m)));
                                sh.setEndTime(LocalDateTime.now());
                                jobRead.addAndGet(rRows);
                                jobWrite.addAndGet(wRows);
                                jobDirty.addAndGet(dRows);

                                if (handle.cancelled.get()) {
                                    sh.setStatus("CANCELLED");
                                    shardMapper.updateById(sh);
                                    return false;
                                }
                                if (dirtySink.isFused()) {
                                    sh.setStatus("FUSED");
                                    String reason = dirtySink.getFuseReason();
                                    sh.setErrorMsg(reason != null ? reason : ("脏数据超过熔断阈值(" + maxDirty + ")"));
                                    shardMapper.updateById(sh);
                                    return false;
                                }
                                sh.setStatus("SUCCESS");
                                shardMapper.updateById(sh);
                                finishedShards.incrementAndGet();
                                return true;
                            }
                        } catch (Exception ex) {
                            log.error("Shard failed shardId={}", sh.getId(), ex);
                            long rRows = shardMetrics.readRows.get();
                            long wRows = shardMetrics.writeRows.get();
                            long dRows = shardMetrics.dirtyRows.get();
                            sh.setReadRows(rRows);
                            sh.setWriteRows(wRows);
                            sh.setDirtyRows(dRows);
                            sh.setProfileJson(serializeProfileQuietly(PipelineBottleneckAnalyzer.fromShard(shardMetrics)));
                            jobRead.addAndGet(rRows);
                            jobWrite.addAndGet(wRows);
                            jobDirty.addAndGet(dRows);
                            if (dirtySink != null && dirtySink.isFused()) {
                                sh.setStatus("FUSED");
                                String reason = dirtySink.getFuseReason();
                                sh.setErrorMsg(reason != null ? reason : ex.getMessage());
                            } else {
                                sh.setStatus("FAILED");
                                sh.setErrorMsg(ex.getMessage());
                            }
                            sh.setEndTime(LocalDateTime.now());
                            shardMapper.updateById(sh);
                            return false;
                        } finally {
                            jvmGlobalShardGate.release();
                            if (releaseBatchPermit) {
                                batchShardPermits.release();
                            }
                            shardPermits.release();
                        }
                    });
                    // Ownership of permits transferred to submitted worker task
                    shardAcquired = false;
                    batchAcquired = false;
                    jvmAcquired = false;
                    futures.add(submitted);
                } finally {
                    if (jvmAcquired) {
                        jvmGlobalShardGate.release();
                    }
                    if (batchAcquired && batchShardPermits != null) {
                        batchShardPermits.release();
                    }
                    if (shardAcquired) {
                        shardPermits.release();
                    }
                }
            }

            for (Future<Boolean> f : futures) {
                if (!Boolean.TRUE.equals(f.get())) {
                    allShardsOk = false;
                }
            }

            // Aggregate authoritative counts across ALL shards of this jobRun (including SUCCESS/FUSED/FAILED/CANCELLED)
            ShardAggregate jobAgg = aggregateShardCountsForJobRunSafe(jr.getId());
            long finalJobRead = jobAgg != null ? jobAgg.readRows : jobRead.get();
            long finalJobWrite = jobAgg != null ? jobAgg.writeRows : jobWrite.get();
            long finalJobDirty = jobAgg != null ? jobAgg.dirtyRows : jobDirty.get();
            int finalFinishedShards = jobAgg != null ? jobAgg.finishedShards : finishedShards.get();

            boolean countFused = Math.max((long) jobDirtyCounter.get(), finalJobDirty) > maxDirty;
            boolean ratioFused = !handle.cancelled.get()
                    && !(handle.paused.get() && finalFinishedShards < shards.size())
                    && finalJobRead > 0L
                    && maxDirtyRatio > 0.0 && maxDirtyRatio < 1.0
                    && ((double) finalJobDirty / (double) finalJobRead) > maxDirtyRatio;
            boolean isFused = countFused || ratioFused || (jobAgg != null && jobAgg.anyFused);
            if (isFused) {
                allShardsOk = false;
            }

            // 4. Sync auto-increment sequences & project table sequences on target tables after all shards complete
            if (allShardsOk && !handle.cancelled.get() && finalFinishedShards == shards.size()) {
                boolean anySynced = false;
                boolean anyFailed = false;
                try (Connection tgtConn = dsManager.getConnection(targetDs)) {
                    for (MappingJobDsl.TargetTableSpec ts : dsl.getTargets()) {
                        boolean autoSync = ts.getPkStrategy() == null || ts.getPkStrategy().isAutoSyncSeq();
                        if (!autoSync) {
                            continue;
                        }
                        String tKey = ts.getTargetId() != null ? ts.getTargetId() : ts.getTable();
                        String resolvedPkCol = targetPkCols.get(tKey);
                        String explicitSeq = ts.getPkStrategy() != null ? ts.getPkStrategy().getSequenceName() : null;
                        boolean hasExplicitSeq = explicitSeq != null && !explicitSeq.trim().isEmpty();
                        if (resolvedPkCol != null && !resolvedPkCol.trim().isEmpty()
                                && (hasExplicitSeq || isNumericPkColumn(targetColMetas.get(tKey), resolvedPkCol))) {
                            String tSchema = (ts.getSchema() != null && !ts.getSchema().trim().isEmpty())
                                    ? ts.getSchema().trim() : project.getTargetSchema();
                            try {
                                tgtDialect.lifecycleHook().syncAutoIncrementSequence(
                                        tgtConn, tSchema, ts.getTable(), resolvedPkCol, explicitSeq);
                                anySynced = true;
                            } catch (Exception autoSeqEx) {
                                anyFailed = true;
                                log.warn("Auto-increment sequence sync warning for job {} table {}.{}: {}",
                                        jr.getJobCode(), tSchema, ts.getTable(), autoSeqEx.getMessage());
                            }
                        }
                    }
                    if (tableSequenceManager != null && tableSequenceManager.isAutoSyncEnabled()) {
                        Set<String> jobSyncCodes = jobTableSeqView != null
                                ? jobTableSeqView.snapshotUsedCodes()
                                : null;
                        boolean shouldSyncTableSeq = (jobSyncCodes != null)
                                ? !jobSyncCodes.isEmpty()
                                : (TableSequenceManager.dslUsesTableSeq(dsl)
                                || !jobTableSeqCodes.isEmpty()
                                || !tableSequenceManager.snapshotIssuedCounts().isEmpty());
                        if (shouldSyncTableSeq) {
                            try {
                                List<TableSequenceManager.SyncItemResult> syncedItems =
                                        tableSequenceManager.syncToTarget(tgtConn, jobSyncCodes);
                                if (!syncedItems.isEmpty()) {
                                    anySynced = true;
                                    log.info("Job {} table sequence synced: {}",
                                            jr.getJobCode(), TableSequenceManager.formatSyncSummary(syncedItems));
                                }
                            } catch (Exception tableSeqEx) {
                                anyFailed = true;
                                log.warn("Table sequence sync warning for job {}: {}",
                                        jr.getJobCode(), tableSeqEx.getMessage());
                            }
                        }
                    }
                    jr.setSeqSyncStatus(anyFailed ? "FAILED" : (anySynced ? "SUCCESS" : "SKIPPED"));
                } catch (Exception seqEx) {
                    log.warn("Sequence sync warning for job {}: {}", jr.getJobCode(), seqEx.getMessage());
                    jr.setSeqSyncStatus("FAILED");
                }

                // 4a. Execute target-table Post-SQLs in order AFTER shards & sequence sync, BEFORE advancing watermark
                if (!handle.cancelled.get()) {
                    Map<String, Long> targetWriteSnapshot = new HashMap<String, Long>();
                    for (Map.Entry<String, AtomicLong> entry : writtenByTarget.entrySet()) {
                        long val = entry.getValue() != null ? entry.getValue().get() : 0L;
                        if (!hasResumedCompletedShards || val > 0L) {
                            targetWriteSnapshot.put(entry.getKey(), Long.valueOf(val));
                        }
                    }
                    boolean postSqlOk = executePostSqlsForJobRun(
                            batch, project, targetDs, tgtDialect, jr, dsl, finalJobWrite, targetWriteSnapshot,
                            accumulatedCleanReport, handle);
                    if (!postSqlOk) {
                        allShardsOk = false;
                    }
                }

                // 4b. Persist incremental watermark upper bound once all shards & Post-SQLs succeed
                if (allShardsOk && !handle.cancelled.get() && incrementalActive && pendingWatermarkUpper != null) {
                    saveWatermark(project.getId(), jr.getJobId(), jr.getJobCode(), incSpec, pendingWatermarkUpper, batch.getId());
                }
            } else if (finalJobWrite > 0L
                    && tableSequenceManager != null
                    && tableSequenceManager.isAutoSyncEnabled()
                    && !tableSequenceManager.snapshotIssuedCounts().isEmpty()) {
                // 兜底保护：任务发生部分分片失败/熔断/暂停/取消时，只要已有分片 COMMIT 落库，仍单调回写本任务已消耗序号防后续撞号
                Set<String> fallbackCodes = jobTableSeqView != null ? jobTableSeqView.snapshotUsedCodes() : null;
                syncTableSequenceFallback(targetDs, tableSequenceManager, fallbackCodes, jr, finalJobWrite);
            }

            long elapsedMs = Math.max(1L, System.currentTimeMillis() - jobStartMs);
            jr.setFinishedShards(finalFinishedShards);
            jr.setReadRows(finalJobRead);
            jr.setWriteRows(finalJobWrite);
            jr.setDirtyRows(finalJobDirty);
            jr.setAvgTps((double) finalJobWrite * 1000.0 / elapsedMs);
            jr.setEndTime(LocalDateTime.now());
            if (handle.cancelled.get()) {
                jr.setStatus("CANCELLED");
            } else if (handle.paused.get() && finalFinishedShards < shards.size()) {
                jr.setStatus("PAUSED");
            } else if (isFused) {
                jr.setStatus("FUSED");
                if (countFused) {
                    jr.setErrorMsg("任务因脏数据行数(" + Math.max((long) jobDirtyCounter.get(), finalJobDirty)
                            + ")超过熔断阈值(" + maxDirty + ")已停止");
                } else if (finalJobRead > 0L) {
                    jr.setErrorMsg(String.format("任务因脏数据比例(%.1f%%, %d/%d)超过熔断阈值(%.1f%%)已停止",
                            (double) finalJobDirty * 100.0 / finalJobRead, finalJobDirty, finalJobRead, maxDirtyRatio * 100.0));
                } else {
                    jr.setErrorMsg("任务因脏数据超过熔断阈值已停止");
                }
            } else {
                jr.setStatus(allShardsOk ? "SUCCESS" : "FAILED");
            }
            PipelineBottleneckAnalyzer.PipelineProfileSummary jobProfile =
                    buildJobRunProfileSummary(resumedShardProfiles, liveJobShardMetrics);
            if (jobProfile != null) {
                jr.setProfileJson(serializeProfileQuietly(jobProfile));
                if (jr.getId() != null) {
                    handle.completedJobRunProfiles.put(jr.getId(), jobProfile);
                }
            }
            if ("SUCCESS".equals(jr.getStatus())) {
                jr.setErrorMsg(null);
            }
            jobRunMapper.updateById(jr);
            if ("SUCCESS".equals(jr.getStatus())) {
                clearJobRunNullableColumns(jr.getId(), true, false);
            }
            return allShardsOk;
        } catch (Exception e) {
            log.error("Job run failed jobRunId={}", jr.getId(), e);
            ShardAggregate errAgg = aggregateShardCountsForJobRunSafe(jr.getId());
            if (errAgg != null) {
                long elapsedMs = Math.max(1L, System.currentTimeMillis() - jobStartMs);
                jr.setFinishedShards(errAgg.finishedShards);
                jr.setReadRows(errAgg.readRows);
                jr.setWriteRows(errAgg.writeRows);
                jr.setDirtyRows(errAgg.dirtyRows);
                jr.setAvgTps((double) errAgg.writeRows * 1000.0 / elapsedMs);
                if (errAgg.writeRows > 0L
                        && tableSequenceManager != null
                        && tableSequenceManager.isAutoSyncEnabled()
                        && !tableSequenceManager.snapshotIssuedCounts().isEmpty()) {
                    Set<String> fallbackCodes = jobTableSeqView != null ? jobTableSeqView.snapshotUsedCodes() : null;
                    syncTableSequenceFallback(targetDs, tableSequenceManager, fallbackCodes, jr, errAgg.writeRows);
                }
            }
            PipelineBottleneckAnalyzer.PipelineProfileSummary errProfile =
                    buildJobRunProfileSummary(resumedShardProfiles, liveJobShardMetrics);
            if (errProfile != null) {
                jr.setProfileJson(serializeProfileQuietly(errProfile));
                if (jr.getId() != null) {
                    handle.completedJobRunProfiles.put(jr.getId(), errProfile);
                }
            }
            jr.setStatus(handle.cancelled.get() ? "CANCELLED"
                    : (errAgg != null && errAgg.anyFused ? "FUSED" : "FAILED"));
            jr.setErrorMsg(e.getMessage());
            jr.setEndTime(LocalDateTime.now());
            jobRunMapper.updateById(jr);
            return false;
        } finally {
            if (jr.getId() != null) {
                handle.jobRunLiveShardMetrics.remove(jr.getId());
                handle.jobRunResumedShardProfiles.remove(jr.getId());
            }
            logLookupDiagnosticsSummary(jr.getJobCode(), targetLookupCache);
            logLookupDiagnosticsSummary(jr.getJobCode(), sourceLookupCache);
            closeLookupCacheQuietly(jr.getJobCode(), targetLookupCache);
            closeLookupCacheQuietly(jr.getJobCode(), sourceLookupCache);
        }
    }

    private static boolean isSameDatasource(MigDatasource sourceDs, MigDatasource targetDs) {
        return sourceDs != null && targetDs != null
                && sourceDs.getId() != null && sourceDs.getId().equals(targetDs.getId());
    }

    private static int computeLookupSafeParallelShards(int poolSize, boolean sameDs) {
        int effectivePool = Math.max(6, poolSize);
        return Math.max(1, (effectivePool - 4) / (sameDs ? 4 : 3));
    }

    private static int computeMaxConcurrentLookupQueries(int poolSize, boolean sameDs, boolean bothSidesActive) {
        int effectivePool = Math.max(6, poolSize);
        if (sameDs) {
            return bothSidesActive ? Math.max(2, effectivePool / 6) : Math.max(2, effectivePool / 4);
        }
        return Math.max(2, effectivePool / 3);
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
            String cacheKey = (schema != null ? schema.trim().toUpperCase(Locale.ROOT) : "")
                    + "|" + bareTable.toUpperCase(Locale.ROOT);
            Map<String, ColumnMeta> colsByLower = tableColCache.get(cacheKey);
            if (colsByLower == null) {
                colsByLower = loadTableColumnMetaMap(dsId, schema, bareTable);
                tableColCache.putIfAbsent(cacheKey, colsByLower);
            }
            return colsByLower.get(cleanCol.toLowerCase(Locale.ROOT));
        };
    }

    private Map<String, ColumnMeta> loadTableColumnMetaMap(Long dsId, String schema, String table) {
        try {
            TableMeta tm = metadataService.inspectTable(dsId, schema, table);
            if (tm != null && tm.getColumns() != null && !tm.getColumns().isEmpty()) {
                Map<String, ColumnMeta> map = new HashMap<String, ColumnMeta>(tm.getColumns().size() * 2);
                for (ColumnMeta c : tm.getColumns()) {
                    if (c != null && c.getName() != null) {
                        map.put(c.getName().trim().toLowerCase(Locale.ROOT), c);
                    }
                }
                return Collections.unmodifiableMap(map);
            }
        } catch (Exception e) {
            log.debug("Lookup column metadata resolution skipped for dsId={} {}.{}: {}",
                    dsId, schema, table, e.getMessage());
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

    private void logLookupDiagnosticsSummary(String jobCode, TargetLookupCache cache) {
        if (cache == null) {
            return;
        }
        try {
            TargetLookupCache.LookupDiagnosticsSnapshot snap = cache.snapshotDiagnostics();
            if (snap == null) {
                return;
            }
            boolean hasActivity = snap.getTotalRequests() > 0L
                    || (snap.getPreloadedTables() != null && !snap.getPreloadedTables().isEmpty())
                    || (snap.getOffHeapPreloadedTables() != null && !snap.getOffHeapPreloadedTables().isEmpty());
            if (!hasActivity) {
                return;
            }
            log.info("Job {} {}", jobCode, snap.formatSummary());
            if (snap.getWarnings() != null && !snap.getWarnings().isEmpty()) {
                for (String w : snap.getWarnings()) {
                    log.warn("Job {} lookup warning: {}", jobCode, w);
                }
            }
        } catch (Exception ignored) {
        }
    }

    private void closeLookupCacheQuietly(String jobCode, TargetLookupCache cache) {
        if (cache == null) {
            return;
        }
        try {
            cache.close();
        } catch (Exception ex) {
            log.warn("Job {} lookup cache cleanup warning: {}", jobCode, ex.getMessage());
        }
    }

    private void syncTableSequenceFallback(
            MigDatasource targetDs,
            TableSequenceManager tableSequenceManager,
            java.util.Collection<String> filterCodes,
            MigExecJobRun jr,
            long writtenRows) {
        if (filterCodes != null && filterCodes.isEmpty()) {
            return;
        }
        try (Connection tgtConn = dsManager.getConnection(targetDs)) {
            List<TableSequenceManager.SyncItemResult> syncedItems =
                    tableSequenceManager.syncToTarget(tgtConn, filterCodes);
            if (!syncedItems.isEmpty()) {
                if (jr.getSeqSyncStatus() == null || jr.getSeqSyncStatus().isEmpty()) {
                    jr.setSeqSyncStatus("SUCCESS");
                }
                log.info("Job {} partial-write fallback table sequence synced (writtenRows={}): {}",
                        jr.getJobCode(), writtenRows, TableSequenceManager.formatSyncSummary(syncedItems));
            }
        } catch (Exception seqEx) {
            log.warn("Partial-write fallback table sequence sync warning for job {}: {}",
                    jr.getJobCode(), seqEx.getMessage());
            if (jr.getSeqSyncStatus() == null || jr.getSeqSyncStatus().isEmpty()) {
                jr.setSeqSyncStatus("FAILED");
            }
        }
    }

    static boolean isNumericPkColumn(List<ColumnMeta> cols, String pkCol) {
        if (cols == null || cols.isEmpty() || pkCol == null || pkCol.trim().isEmpty()) {
            return true;
        }
        for (ColumnMeta c : cols) {
            if (c != null && c.getName() != null && c.getName().equalsIgnoreCase(pkCol.trim())) {
                if (c.isAutoIncrement()) {
                    return true;
                }
                CanonicalType ct = c.getCanonicalType();
                if (ct != null) {
                    return ct == CanonicalType.TINYINT
                            || ct == CanonicalType.SMALLINT
                            || ct == CanonicalType.INT
                            || ct == CanonicalType.BIGINT
                            || ct == CanonicalType.DECIMAL;
                }
                String nt = c.getNativeType();
                if (nt == null || nt.trim().isEmpty()) {
                    return true;
                }
                String base = nt.trim().toUpperCase(Locale.ROOT);
                int paren = base.indexOf('(');
                if (paren > 0) {
                    base = base.substring(0, paren).trim();
                }
                if (base.endsWith(" UNSIGNED")) {
                    base = base.substring(0, base.length() - " UNSIGNED".length()).trim();
                }
                if (base.endsWith(" ZEROFILL")) {
                    base = base.substring(0, base.length() - " ZEROFILL".length()).trim();
                }
                if ("TINYINT".equals(base) || "SMALLINT".equals(base) || "MEDIUMINT".equals(base)
                        || "INT".equals(base) || "INTEGER".equals(base) || "BIGINT".equals(base)
                        || "INT2".equals(base) || "INT4".equals(base) || "INT8".equals(base)
                        || "DECIMAL".equals(base) || "DEC".equals(base)
                        || "NUMBER".equals(base) || "NUMERIC".equals(base)
                        || "SERIAL".equals(base) || "SMALLSERIAL".equals(base) || "BIGSERIAL".equals(base)) {
                    return true;
                }
                if (base.contains("CHAR") || base.contains("TEXT") || base.contains("CLOB")
                        || base.contains("UUID") || base.contains("GUID") || base.contains("STRING")
                        || base.contains("DATE") || base.contains("TIME")
                        || base.contains("BOOL") || base.contains("BLOB") || base.contains("BIN")) {
                    return false;
                }
                return true;
            }
        }
        return true;
    }

    private int resolveJvmMaxConcurrentShards() {
        int cfgMax = Math.max(1, properties.getMaxConcurrentShards());
        int poolSafeCap = Math.max(1, properties.getMaxPoolSize() - 4);
        return Math.min(cfgMax, poolSafeCap);
    }

    private static boolean isJobFusedFast(AtomicInteger jobDirtyCounter, AtomicLong jobReadCounter,
                                          int maxDirty, double maxDirtyRatio) {
        int dirty = jobDirtyCounter.get();
        if (dirty > maxDirty) {
            return true;
        }
        long read = jobReadCounter.get();
        return maxDirtyRatio > 0.0 && maxDirtyRatio < 1.0
                && read >= DirtyRecordSink.MIN_RATIO_SAMPLE_ROWS
                && ((double) dirty / (double) read) > maxDirtyRatio;
    }

    private static boolean acquireSemaphoreResponsive(Semaphore sem, RunningBatchHandle handle,
                                                      AtomicInteger jobDirtyCounter, AtomicLong jobReadCounter,
                                                      int maxDirty, double maxDirtyRatio) throws InterruptedException {
        while (!handle.cancelled.get() && !handle.paused.get()
                && !isJobFusedFast(jobDirtyCounter, jobReadCounter, maxDirty, maxDirtyRatio)) {
            if (sem.tryAcquire(200L, TimeUnit.MILLISECONDS)) {
                return true;
            }
        }
        return false;
    }

    private boolean acquireJvmGateResponsive(RunningBatchHandle handle,
                                             AtomicInteger jobDirtyCounter, AtomicLong jobReadCounter,
                                             int maxDirty, double maxDirtyRatio) throws InterruptedException {
        while (!handle.cancelled.get() && !handle.paused.get()
                && !isJobFusedFast(jobDirtyCounter, jobReadCounter, maxDirty, maxDirtyRatio)) {
            if (jvmGlobalShardGate.tryAcquire(resolveJvmMaxConcurrentShards(), 200L)) {
                return true;
            }
        }
        return false;
    }

    private static final class ShardAggregate {
        long readRows;
        long writeRows;
        long dirtyRows;
        int finishedShards;
        boolean anyFused;
    }

    private ShardAggregate aggregateShardCountsForJobRunSafe(Long jobRunId) {
        if (jobRunId == null) {
            return null;
        }
        try {
            List<MigExecShard> allShards = shardMapper.selectList(
                    new LambdaQueryWrapper<MigExecShard>().eq(MigExecShard::getJobRunId, jobRunId));
            return summarizeShards(allShards);
        } catch (Exception ex) {
            log.warn("Failed to aggregate shard counts for jobRunId={}: {}", jobRunId, ex.getMessage());
            return null;
        }
    }

    private ShardAggregate aggregateShardCountsForBatchSafe(Long batchId) {
        if (batchId == null) {
            return null;
        }
        try {
            List<MigExecShard> allShards = shardMapper.selectList(
                    new LambdaQueryWrapper<MigExecShard>().eq(MigExecShard::getBatchId, batchId));
            return summarizeShards(allShards);
        } catch (Exception ex) {
            log.warn("Failed to aggregate shard counts for batchId={}: {}", batchId, ex.getMessage());
            return null;
        }
    }

    private static ShardAggregate summarizeShards(List<MigExecShard> shards) {
        ShardAggregate agg = new ShardAggregate();
        if (shards == null) {
            return agg;
        }
        for (MigExecShard sh : shards) {
            if (sh == null) {
                continue;
            }
            if (sh.getReadRows() != null) {
                agg.readRows += sh.getReadRows().longValue();
            }
            if (sh.getWriteRows() != null) {
                agg.writeRows += sh.getWriteRows().longValue();
            }
            if (sh.getDirtyRows() != null) {
                agg.dirtyRows += sh.getDirtyRows().longValue();
            }
            if ("SUCCESS".equals(sh.getStatus())) {
                agg.finishedShards++;
            } else if ("FUSED".equals(sh.getStatus())) {
                agg.anyFused = true;
            }
        }
        return agg;
    }

    /**
     * Fair JVM-wide concurrency gate supporting dynamic limit adjustments from EngineTuningService.
     */
    private static final class DynamicPermitGate {
        private final ReentrantLock lock = new ReentrantLock(true);
        private final Condition permitAvailable = lock.newCondition();
        private int activeCount = 0;

        boolean tryAcquire(int maxPermits, long timeoutMs) throws InterruptedException {
            int limit = Math.max(1, maxPermits);
            long remainingNanos = TimeUnit.MILLISECONDS.toNanos(Math.max(1L, timeoutMs));
            lock.lockInterruptibly();
            try {
                while (activeCount >= limit) {
                    if (remainingNanos <= 0L) {
                        return false;
                    }
                    remainingNanos = permitAvailable.awaitNanos(remainingNanos);
                }
                activeCount++;
                return true;
            } finally {
                lock.unlock();
            }
        }

        void release() {
            lock.lock();
            try {
                if (activeCount > 0) {
                    activeCount--;
                }
                permitAvailable.signalAll();
            } finally {
                lock.unlock();
            }
        }
    }

    private Connection borrowConnectionWithRetry(MigDatasource ds, RunningBatchHandle handle) throws Exception {
        try {
            return dsManager.getConnection(ds);
        } catch (Exception firstEx) {
            if (!dsManager.isSshTunnelEnabled(ds) || handle.cancelled.get() || handle.paused.get()) {
                throw firstEx;
            }
            log.warn("Transient connection acquisition failure over SSH tunnel for ds={}; retrying once: {}",
                    ds.getName(), firstEx.getMessage());
            try {
                Thread.sleep(600L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw firstEx;
            }
            if (handle.cancelled.get() || handle.paused.get()) {
                throw firstEx;
            }
            return dsManager.getConnection(ds);
        }
    }

    private SourceSplitRequest buildSplitRequest(
            MappingJobDsl dsl, Long sourceDsId, String defaultSchema, Connection srcConn, DbDialect srcDialect) {
        SourceSplitRequest req = new SourceSplitRequest();
        MappingJobDsl.SourceSpec src = dsl.getSource();
        MappingJobDsl.SplitConfigSpec sc = src.getSplitConfig();
        String mode = src.getMode() != null ? src.getMode().toUpperCase() : "SINGLE";
        if ("UNION".equals(mode) || "CUSTOM_SQL".equals(mode) || src.getBaseTable() == null) {
            req.setPreferredStrategy("SINGLE_STREAM");
            req.setShardCount(1);
            return req;
        }
        MappingJobDsl.TableRef base = src.getBaseTable();
        String schema = (base.getSchema() != null && !base.getSchema().isEmpty()) ? base.getSchema() : defaultSchema;
        String table = base.getTable();
        req.setSchema(schema);
        req.setTable(table);
        req.setAlias(base.getAlias() != null && !base.getAlias().trim().isEmpty() ? base.getAlias().trim() : "t0");
        req.setWhereClause(src.getWhereClause());

        String preferredStrategy = (sc != null && sc.getStrategy() != null && !sc.getStrategy().trim().isEmpty())
                ? sc.getStrategy().trim().toUpperCase() : "AUTO";
        req.setPreferredStrategy(preferredStrategy);

        int maxHardCap = Math.max(1, properties.getMaxConcurrentShards());
        int autoCap = Math.max(1, Math.min(properties.getMaxAutoShards(), maxHardCap));

        int shardCount;
        if ("SINGLE_STREAM".equals(preferredStrategy)) {
            shardCount = 1;
        } else if (sc == null || sc.getShardCount() <= 0) {
            long estRows = estimateSourceRowCount(sourceDsId, srcConn, srcDialect, schema, table);
            shardCount = recommendShardCount(estRows, autoCap);
            log.info("Auto-planned shard concurrency for {}.{}: estimatedRows={}, shards={} (cap={})",
                    schema, table, estRows, shardCount, autoCap);
        } else {
            shardCount = Math.max(1, Math.min(sc.getShardCount(), maxHardCap));
        }
        req.setShardCount(shardCount);

        String splitCol = (sc != null && sc.getSplitColumn() != null && !sc.getSplitColumn().trim().isEmpty())
                ? sc.getSplitColumn().trim()
                : (base.getPkColumns() != null && !base.getPkColumns().isEmpty() ? base.getPkColumns().get(0) : null);
        if (splitCol == null && shardCount > 1) {
            splitCol = detectNumericOrFirstPk(sourceDsId, srcConn, srcDialect, schema, table);
        }
        req.setSplitColumn(splitCol);
        return req;
    }

    /**
     * Estimates source table row count using cached MetadataService first, falling back to a bounded COUNT(*).
     * Returns -1 when unknown (e.g., query timeout on a huge unanalyzed table).
     */
    private long estimateSourceRowCount(Long sourceDsId, Connection conn, DbDialect dialect, String schema, String table) {
        if (table == null || table.trim().isEmpty()) {
            return 0L;
        }
        try {
            List<TableSummary> summaries = sourceDsId != null
                    ? metadataService.listTables(sourceDsId, schema, false)
                    : dialect.metadataInspector().listTables(conn, schema);
            for (TableSummary ts : summaries) {
                if (ts.getTableName() != null && ts.getTableName().equalsIgnoreCase(table)) {
                    if (ts.getEstimatedRows() != null && ts.getEstimatedRows() > 0L) {
                        return ts.getEstimatedRows();
                    }
                    break;
                }
            }
        } catch (Exception e) {
            log.debug("Catalog row estimate unavailable for {}.{}: {}", schema, table, e.getMessage());
        }
        String qualified = dialect.sqlQuoter().qualifyTable(schema, table);
        try (Statement st = conn.createStatement()) {
            st.setQueryTimeout(5);
            try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + qualified)) {
                if (rs.next()) {
                    return rs.getLong(1);
                }
            }
        } catch (Exception e) {
            log.debug("Fast COUNT(*) skipped for {}.{}: {}", schema, table, e.getMessage());
            return -1L;
        }
        return 0L;
    }

    /**
     * Picks an optimal shard count based on table size while respecting the configured upper cap (maxAutoShards).
     */
    static int recommendShardCount(long estimatedRows, int maxCap) {
        int cap = Math.max(1, maxCap);
        if (estimatedRows < 0L) {
            return Math.min(4, cap);
        }
        if (estimatedRows < 10_000L) {
            return 1;
        }
        if (estimatedRows < 50_000L) {
            return Math.min(2, cap);
        }
        if (estimatedRows < 200_000L) {
            return Math.min(4, cap);
        }
        if (estimatedRows < 1_000_000L) {
            return Math.min(8, cap);
        }
        if (estimatedRows < 5_000_000L) {
            return Math.min(12, cap);
        }
        return Math.min(16, cap);
    }

    private String detectNumericOrFirstPk(Long sourceDsId, Connection conn, DbDialect dialect, String schema, String table) {
        try {
            TableMeta meta = inspectTableCached(sourceDsId, schema, table, conn, dialect);
            if (meta == null || meta.getPrimaryKeys() == null || meta.getPrimaryKeys().isEmpty()) {
                return null;
            }
            if (meta.getColumns() != null) {
                for (String pk : meta.getPrimaryKeys()) {
                    for (ColumnMeta cm : meta.getColumns()) {
                        if (pk.equalsIgnoreCase(cm.getName()) && cm.getCanonicalType() != null) {
                            String ct = cm.getCanonicalType().name();
                            if ("INT".equals(ct) || "BIGINT".equals(ct) || "DECIMAL".equals(ct)) {
                                return cm.getName();
                            }
                        }
                    }
                }
            }
            return meta.getPrimaryKeys().get(0);
        } catch (Exception e) {
            log.debug("Auto PK detection skipped for {}.{}: {}", schema, table, e.getMessage());
            return null;
        }
    }

    private TableMeta inspectTableCached(Long dsId, String schema, String table, Connection conn, DbDialect dialect) throws java.sql.SQLException {
        if (dsId != null && metadataService != null && table != null && !table.trim().isEmpty()) {
            try {
                TableMeta cached = metadataService.inspectTable(dsId, schema, table);
                if (cached != null && cached.getColumns() != null && !cached.getColumns().isEmpty()) {
                    return cached;
                }
            } catch (Exception ignored) {
            }
        }
        return dialect.metadataInspector().inspectTable(conn, schema, table);
    }

    private com.company.migrator.spi.MetadataInspector buildCachedInspector(
            final Long dsId, final String defaultSchema, final com.company.migrator.spi.MetadataInspector delegate) {
        return new com.company.migrator.spi.MetadataInspector() {
            @Override
            public List<String> listSchemas(Connection conn) throws java.sql.SQLException {
                return delegate.listSchemas(conn);
            }

            @Override
            public List<TableSummary> listTables(Connection conn, String schema) throws java.sql.SQLException {
                return delegate.listTables(conn, schema);
            }

            @Override
            public TableMeta inspectTable(Connection conn, String schema, String table) throws java.sql.SQLException {
                if (dsId != null && metadataService != null && table != null && !table.trim().isEmpty()) {
                    try {
                        String sc = (schema != null && !schema.trim().isEmpty()) ? schema.trim() : defaultSchema;
                        TableMeta cached = metadataService.inspectTable(dsId, sc, table);
                        if (cached != null && cached.getColumns() != null && !cached.getColumns().isEmpty()) {
                            return cached;
                        }
                    } catch (Exception ignored) {
                    }
                }
                return delegate.inspectTable(conn, schema, table);
            }

            @Override
            public SequenceMeta inspectAutoIncrement(Connection conn, String schema, String table, String pkCol) throws java.sql.SQLException {
                return delegate.inspectAutoIncrement(conn, schema, table, pkCol);
            }
        };
    }

    private boolean needsSequenceAllocator(MappingJobDsl dsl, MappingJobDsl.TargetTableSpec ts) {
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

    private void batchInsertJobRuns(List<MigExecJobRun> jobRuns) {
        if (jobRuns == null || jobRuns.isEmpty()) return;
        if (sqlSessionFactory != null && jobRuns.size() > 1) {
            try (SqlSession session = sqlSessionFactory.openSession(ExecutorType.BATCH, false)) {
                MigExecJobRunMapper batchMapperRef = session.getMapper(MigExecJobRunMapper.class);
                for (int i = 0; i < jobRuns.size(); i++) {
                    batchMapperRef.insert(jobRuns.get(i));
                    if ((i + 1) % 200 == 0) {
                        session.flushStatements();
                    }
                }
                session.flushStatements();
                session.commit();
                return;
            } catch (Exception e) {
                log.warn("Batch insert jobRuns fallback to single insert: {}", e.getMessage());
            }
        }
        for (MigExecJobRun jr : jobRuns) {
            jobRunMapper.insert(jr);
        }
    }

    private void batchInsertShards(List<MigExecShard> shards) {
        if (shards == null || shards.isEmpty()) return;
        if (sqlSessionFactory != null && shards.size() > 1) {
            try (SqlSession session = sqlSessionFactory.openSession(ExecutorType.BATCH, false)) {
                MigExecShardMapper batchMapperRef = session.getMapper(MigExecShardMapper.class);
                for (int i = 0; i < shards.size(); i++) {
                    batchMapperRef.insert(shards.get(i));
                    if ((i + 1) % 200 == 0) {
                        session.flushStatements();
                    }
                }
                session.flushStatements();
                session.commit();
                return;
            } catch (Exception e) {
                log.warn("Batch insert shards fallback to single insert: {}", e.getMessage());
            }
        }
        for (MigExecShard sh : shards) {
            shardMapper.insert(sh);
        }
    }

    private static final DateTimeFormatter WM_DT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter WM_DT_MILLIS_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");
    private static final java.util.regex.Pattern LEGACY_WM_UPPER_PATTERN = java.util.regex.Pattern.compile(
            "(?i)<=\\s*(?:TO_TIMESTAMP\\(\\s*'([^']+)'|TIMESTAMP\\s+'([^']+)'|'([^']+)'|(-?\\d+(?:\\.\\d+)?))");

    private static String extractLockedWatermarkUpperFromWhere(String whereClause) {
        if (whereClause == null || whereClause.trim().isEmpty()) {
            return null;
        }
        java.util.regex.Matcher m = LEGACY_WM_UPPER_PATTERN.matcher(whereClause);
        String lastMatch = null;
        while (m.find()) {
            for (int g = 1; g <= 4; g++) {
                if (m.group(g) != null && !m.group(g).trim().isEmpty()) {
                    lastMatch = m.group(g).trim();
                    break;
                }
            }
        }
        return lastMatch;
    }

    private static class WatermarkWindow {
        boolean noNewData;
        String lastValue;
        String upperBound;
        String predicate;
    }

    private WatermarkWindow computeWatermarkWindow(
            Connection srcConn, DbDialect srcDialect, MigProject project, MigExecJobRun jr,
            MappingJobDsl.SourceSpec source, MappingJobDsl.IncrementalSpec inc) throws Exception {
        WatermarkWindow win = new WatermarkWindow();
        MigJobWatermark existing = watermarkMapper.selectOne(
                new LambdaQueryWrapper<MigJobWatermark>().eq(MigJobWatermark::getJobId, jr.getJobId()));
        String lastVal = (existing != null && existing.getWatermarkVal() != null && !existing.getWatermarkVal().trim().isEmpty())
                ? existing.getWatermarkVal().trim()
                : (inc.getInitialValue() != null && !inc.getInitialValue().trim().isEmpty() ? inc.getInitialValue().trim() : null);
        win.lastValue = lastVal;

        MappingJobDsl.TableRef base = source.getBaseTable();
        String baseSchema = (base.getSchema() != null && !base.getSchema().trim().isEmpty())
                ? base.getSchema().trim() : project.getSourceSchema();
        String baseAlias = (base.getAlias() != null && !base.getAlias().trim().isEmpty())
                ? base.getAlias().trim() : "t0";
        String wmColRaw = inc.getWatermarkColumn().trim();
        String qualifiedCol;
        int dot = wmColRaw.indexOf('.');
        if (dot > 0 && dot < wmColRaw.length() - 1) {
            qualifiedCol = wmColRaw.substring(0, dot).trim() + "."
                    + srcDialect.sqlQuoter().quoteIdentifier(wmColRaw.substring(dot + 1).trim());
        } else {
            qualifiedCol = baseAlias + "." + srcDialect.sqlQuoter().quoteIdentifier(wmColRaw);
        }

        StringBuilder maxSql = new StringBuilder();
        maxSql.append("SELECT MAX(").append(qualifiedCol).append(") FROM ")
                .append(srcDialect.sqlQuoter().qualifyTable(baseSchema, base.getTable()))
                .append(" ").append(baseAlias);
        // Emit source.joins so JOIN-mode watermark columns or join-table WHERE filters resolve cleanly
        if (source.getJoins() != null && !source.getJoins().isEmpty()) {
            int jIdx = 1;
            for (MappingJobDsl.JoinSpec j : source.getJoins()) {
                if (j == null || j.getTable() == null || j.getTable().trim().isEmpty()) {
                    jIdx++;
                    continue;
                }
                String jSchema = (j.getSchema() != null && !j.getSchema().trim().isEmpty())
                        ? j.getSchema().trim() : project.getSourceSchema();
                String jAlias = (j.getAlias() != null && !j.getAlias().trim().isEmpty())
                        ? j.getAlias().trim() : ("t" + jIdx);
                String jType = j.getType() != null ? j.getType().trim().toUpperCase() : "LEFT_JOIN";
                String joinKw;
                if ("INNER_JOIN".equals(jType) || "INNER JOIN".equals(jType)) {
                    joinKw = " INNER JOIN ";
                } else if ("RIGHT_JOIN".equals(jType) || "RIGHT JOIN".equals(jType)) {
                    joinKw = " RIGHT JOIN ";
                } else {
                    joinKw = " LEFT JOIN ";
                }
                maxSql.append(joinKw)
                        .append(srcDialect.sqlQuoter().qualifyTable(jSchema, j.getTable().trim()))
                        .append(" ").append(jAlias);
                if (j.getOn() != null && !j.getOn().trim().isEmpty()) {
                    maxSql.append(" ON ").append(j.getOn().trim());
                }
                jIdx++;
            }
        }
        if (source.getWhereClause() != null && !source.getWhereClause().trim().isEmpty()) {
            maxSql.append(" WHERE ").append(source.getWhereClause().trim());
        }

        Object rawMax = null;
        try (Statement st = srcConn.createStatement(); ResultSet rs = st.executeQuery(maxSql.toString())) {
            if (rs.next()) {
                rawMax = rs.getObject(1);
            }
        }
        if (rawMax == null) {
            win.noNewData = true;
            return win;
        }
        String wmType = inc.getWatermarkType() != null ? inc.getWatermarkType().trim().toUpperCase() : "TIMESTAMP";
        String upperStr = formatWatermarkValue(rawMax, wmType);
        win.upperBound = upperStr;

        if (lastVal != null && !isGreater(upperStr, lastVal, wmType)) {
            win.noNewData = true;
            return win;
        }

        String upperLit = toSqlLiteral(upperStr, wmType, srcDialect.dbType());
        if (lastVal != null) {
            String lowerLit = toSqlLiteral(lastVal, wmType, srcDialect.dbType());
            win.predicate = qualifiedCol + " > " + lowerLit + " AND " + qualifiedCol + " <= " + upperLit;
        } else {
            win.predicate = qualifiedCol + " <= " + upperLit;
        }
        return win;
    }

    private String formatWatermarkValue(Object raw, String wmType) {
        if (raw instanceof Timestamp) {
            LocalDateTime ldt = ((Timestamp) raw).toLocalDateTime();
            return ldt.getNano() != 0 ? ldt.format(WM_DT_MILLIS_FMT) : ldt.format(WM_DT_FMT);
        }
        if (raw instanceof LocalDateTime) {
            LocalDateTime ldt = (LocalDateTime) raw;
            return ldt.getNano() != 0 ? ldt.format(WM_DT_MILLIS_FMT) : ldt.format(WM_DT_FMT);
        }
        if (raw instanceof java.sql.Date) {
            return ((java.sql.Date) raw).toLocalDate().atStartOfDay().format(WM_DT_FMT);
        }
        if (raw instanceof LocalDate) {
            return ((LocalDate) raw).atStartOfDay().format(WM_DT_FMT);
        }
        if (raw instanceof BigDecimal) {
            return ((BigDecimal) raw).stripTrailingZeros().toPlainString();
        }
        String s = String.valueOf(raw).trim();
        if ("TIMESTAMP".equals(wmType) && s.length() >= 19) {
            if (s.charAt(10) == 'T') {
                s = s.substring(0, 10) + " " + s.substring(11);
            }
            if (s.length() > 19 && s.charAt(19) == '.') {
                String frac = s.substring(20).replaceAll("[^0-9].*$", "");
                if (frac.length() > 3) {
                    frac = frac.substring(0, 3);
                }
                while (frac.length() < 3 && !frac.isEmpty()) {
                    frac = frac + "0";
                }
                if (frac.isEmpty() || "000".equals(frac)) {
                    s = s.substring(0, 19);
                } else {
                    s = s.substring(0, 19) + "." + frac;
                }
            }
        }
        return s;
    }

    private boolean isGreater(String upper, String last, String wmType) {
        if ("NUMBER".equals(wmType)) {
            try {
                return new BigDecimal(upper).compareTo(new BigDecimal(last)) > 0;
            } catch (Exception ignored) {
            }
        }
        if ("TIMESTAMP".equals(wmType)) {
            LocalDateTime uDt = parseWatermarkDateTime(upper);
            LocalDateTime lDt = parseWatermarkDateTime(last);
            if (uDt != null && lDt != null) {
                return uDt.isAfter(lDt);
            }
        }
        return upper.compareTo(last) > 0;
    }

    private static LocalDateTime parseWatermarkDateTime(String s) {
        if (s == null || s.trim().isEmpty()) {
            return null;
        }
        String norm = s.trim().replace('T', ' ');
        try {
            if (norm.contains(".")) {
                int dot = norm.indexOf('.');
                String frac = norm.substring(dot + 1);
                if (frac.length() > 3) frac = frac.substring(0, 3);
                while (frac.length() < 3) frac = frac + "0";
                return LocalDateTime.parse(norm.substring(0, dot) + "." + frac, WM_DT_MILLIS_FMT);
            }
            if (norm.length() == 10) {
                return LocalDate.parse(norm).atStartOfDay();
            }
            return LocalDateTime.parse(norm, WM_DT_FMT);
        } catch (Exception ignored) {
            return null;
        }
    }

    private String toSqlLiteral(String val, String wmType, String dbType) {
        String safe = val.replace("'", "''");
        if ("NUMBER".equals(wmType)) {
            if (!safe.matches("^-?\\d+(\\.\\d+)?$")) {
                throw new BizException(ErrorCode.INVALID_PARAM, "数值型水位线值格式非法: " + val);
            }
            return safe;
        }
        if ("TIMESTAMP".equals(wmType)) {
            String upperDb = dbType != null ? dbType.toUpperCase() : "";
            if ("ORACLE".equals(upperDb) || "DM8".equals(upperDb)) {
                String fmt = safe.contains(".") ? "YYYY-MM-DD HH24:MI:SS.FF" : "YYYY-MM-DD HH24:MI:SS";
                return "TO_TIMESTAMP('" + safe + "', '" + fmt + "')";
            }
            return "TIMESTAMP '" + safe + "'";
        }
        return "'" + safe + "'";
    }

    private void saveWatermark(Long projectId, Long jobId, String jobCode,
                               MappingJobDsl.IncrementalSpec inc, String upperVal, Long batchId) {
        MigJobWatermark existing = watermarkMapper.selectOne(
                new LambdaQueryWrapper<MigJobWatermark>().eq(MigJobWatermark::getJobId, jobId));
        if (existing == null) {
            MigJobWatermark row = new MigJobWatermark();
            row.setProjectId(projectId);
            row.setJobId(jobId);
            row.setJobCode(jobCode);
            row.setWatermarkCol(inc.getWatermarkColumn());
            row.setWatermarkType(inc.getWatermarkType() != null ? inc.getWatermarkType() : "TIMESTAMP");
            row.setWatermarkVal(upperVal);
            row.setLastBatchId(batchId);
            row.setUpdatedAt(LocalDateTime.now());
            watermarkMapper.insert(row);
        } else {
            existing.setJobCode(jobCode);
            existing.setWatermarkCol(inc.getWatermarkColumn());
            existing.setWatermarkType(inc.getWatermarkType() != null ? inc.getWatermarkType() : "TIMESTAMP");
            existing.setWatermarkVal(upperVal);
            existing.setLastBatchId(batchId);
            existing.setUpdatedAt(LocalDateTime.now());
            watermarkMapper.updateById(existing);
        }
    }

    @SuppressWarnings("unchecked")
    private List<String> parseDeps(String json) {
        if (json == null || json.trim().isEmpty()) {
            return Collections.emptyList();
        }
        try {
            return objectMapper.readValue(json, List.class);
        } catch (Exception e) {
            return Collections.emptyList();
        }
    }

    /**
     * Collects enabled target-table Clean SQL steps matching the requested phase ("PRE" or "POST").
     */
    private static List<PostSqlTaskRef> collectCleanSqlSteps(
            MigProject project, MappingJobDsl dsl, String targetPhase) {
        List<PostSqlTaskRef> enabledSteps = new ArrayList<PostSqlTaskRef>();
        if (dsl == null || dsl.getTargets() == null || dsl.getTargets().isEmpty()) {
            return enabledSteps;
        }
        String normTargetPhase = MappingJobDsl.normalizePostSqlPhase(targetPhase);
        String defaultPrefix = "PRE".equals(normTargetPhase) ? "迁前清洗 #" : "清洗步骤 #";
        for (MappingJobDsl.TargetTableSpec ts : dsl.getTargets()) {
            if (ts == null || ts.getPostSqls() == null || ts.getPostSqls().isEmpty()) {
                continue;
            }
            String tSchema = (ts.getSchema() != null && !ts.getSchema().trim().isEmpty())
                    ? ts.getSchema().trim() : project.getTargetSchema();
            String tTable = ts.getTable() != null ? ts.getTable().trim() : "";
            int phaseIdx = 0;
            for (MappingJobDsl.PostSqlSpec ps : ts.getPostSqls()) {
                if (ps == null || !ps.isEnabled()) {
                    continue;
                }
                if (!normTargetPhase.equals(MappingJobDsl.normalizePostSqlPhase(ps.getPhase()))) {
                    continue;
                }
                phaseIdx++;
                String stepName = (ps.getName() != null && !ps.getName().trim().isEmpty())
                        ? ps.getName().trim() : (defaultPrefix + phaseIdx);
                enabledSteps.add(new PostSqlTaskRef(tSchema, tTable, stepName, ps));
            }
        }
        return enabledSteps;
    }

    private void clearJobRunNullableColumns(Long jobRunId, boolean clearErrorMsg, boolean clearPostSql) {
        if (jobRunId == null || (!clearErrorMsg && !clearPostSql)) {
            return;
        }
        LambdaUpdateWrapper<MigExecJobRun> uw = new LambdaUpdateWrapper<MigExecJobRun>()
                .eq(MigExecJobRun::getId, jobRunId);
        if (clearErrorMsg) {
            uw.set(MigExecJobRun::getErrorMsg, null);
        }
        if (clearPostSql) {
            uw.set(MigExecJobRun::getPostSqlStatus, null)
                    .set(MigExecJobRun::getPostSqlReportJson, null);
        }
        jobRunMapper.update(null, uw);
    }

    /**
     * Executes all enabled target-table Pre-SQL steps (phase == "PRE") in target order BEFORE shard writes.
     * Enforces resume idempotency (skips when shards already completed or previous PRE phase succeeded,
     * and skips already-COMMITTED leading steps on partial-failure/paused resume), pause responsiveness,
     * and incremental empty-run guard (skips unless runWhenZeroRows is enabled).
     */
    private boolean executePreSqlsForJobRun(
            MigExecBatch batch, MigProject project, MigDatasource targetDs, DbDialect tgtDialect,
            MigExecJobRun jr, MappingJobDsl dsl,
            boolean incrementalNoNewData,
            boolean isResume,
            boolean skipOnResume,
            boolean hasCompletedShards,
            List<PostSqlExecutor.PostSqlExecItem> prevPreItems,
            List<PostSqlExecutor.PostSqlExecItem> accumulatedReport,
            RunningBatchHandle handle) {
        List<PostSqlTaskRef> enabledSteps = collectCleanSqlSteps(project, dsl, "PRE");
        if (enabledSteps.isEmpty()) {
            if (skipOnResume && prevPreItems != null && !prevPreItems.isEmpty()) {
                accumulatedReport.addAll(prevPreItems);
                persistCleanSqlReport(jr, accumulatedReport, handle.cancelled.get());
            } else {
                jr.setPostSqlStatus(null);
                jr.setPostSqlReportJson(null);
                clearJobRunNullableColumns(jr.getId(), false, true);
            }
            return true;
        }

        // If the previous run paused mid-way through multi-step Pre-SQL (no completed shards yet and
        // fewer prevPreItems than enabledSteps), do NOT wholesale-skip the remaining unexecuted steps;
        // let the per-step prefix resume logic below preserve already-COMMITTED steps and run the rest.
        boolean effectiveSkipAll = skipOnResume
                && (hasCompletedShards || (prevPreItems != null && prevPreItems.size() >= enabledSteps.size()));

        if (effectiveSkipAll) {
            if (prevPreItems != null && !prevPreItems.isEmpty()) {
                accumulatedReport.addAll(prevPreItems);
            } else {
                for (PostSqlTaskRef ref : enabledSteps) {
                    PostSqlExecutor.PostSqlExecItem item = new PostSqlExecutor.PostSqlExecItem();
                    item.setId(ref.spec.getId());
                    item.setName(ref.stepName);
                    item.setPhase("PRE");
                    item.setTargetTable(ref.targetTable);
                    PostSqlExecutor.PostSqlValidateResult vr = PostSqlExecutor.validateStatic(ref.spec.getSql());
                    item.setStatementType(vr.getStatementType());
                    item.setStatus("SKIPPED");
                    item.setAffectedRows(0L);
                    item.setElapsedMs(0L);
                    item.setMessage("断点续跑：该任务已有已完成分片，自动跳过迁前清洗 SQL 防止误删已写入数据");
                    item.setSqlPreview(buildSafePostSqlPreview(ref.spec.getSql(), ref.targetSchema, ref.targetTable, batch.getBatchNo()));
                    accumulatedReport.add(item);
                }
            }
            persistCleanSqlReport(jr, accumulatedReport, handle.cancelled.get());
            log.info("Pre-SQL skipped on RESUME to prevent duplicate deletion: job={}, steps={}",
                    jr.getJobCode(), enabledSteps.size());
            return true;
        }

        // On RESUME after partial Pre-SQL failure or pause (e.g. step 1 COMMITTED, step 2 FAILED/PAUSED),
        // preserve already-COMMITTED leading SUCCESS steps and resume from the first non-SUCCESS step.
        int resumeStartIdx = 0;
        if (isResume && prevPreItems != null && !prevPreItems.isEmpty()) {
            while (resumeStartIdx < enabledSteps.size()) {
                PostSqlExecutor.PostSqlExecItem prevOk = findPreviousSucceededPreItem(
                        enabledSteps.get(resumeStartIdx), resumeStartIdx, prevPreItems);
                if (prevOk == null) {
                    break;
                }
                accumulatedReport.add(prevOk);
                log.info("Pre-SQL step already COMMITTED in previous run, skipping on RESUME: job={}, step={}",
                        jr.getJobCode(), enabledSteps.get(resumeStartIdx).stepName);
                resumeStartIdx++;
            }
        }
        if (resumeStartIdx >= enabledSteps.size()) {
            persistCleanSqlReport(jr, accumulatedReport, handle.cancelled.get());
            return !handle.cancelled.get() && !handle.paused.get();
        }

        boolean anyFailed = false;
        boolean pausedDuringPre = false;
        String fatalErrorMsg = null;

        boolean needDbConnection = false;
        PostSqlTaskRef firstRunnableRef = null;
        for (int idx = resumeStartIdx; idx < enabledSteps.size(); idx++) {
            PostSqlTaskRef ref = enabledSteps.get(idx);
            if (!incrementalNoNewData || ref.spec.isRunWhenZeroRows()) {
                needDbConnection = true;
                if (firstRunnableRef == null) {
                    firstRunnableRef = ref;
                }
            }
        }

        String dbType = (tgtDialect != null && tgtDialect.dbType() != null && !tgtDialect.dbType().trim().isEmpty())
                ? tgtDialect.dbType() : targetDs.getDbType();

        Connection tgtConn = null;
        PostSqlExecutor.BatchSession sqlSession = null;
        PostSqlTaskRef currentStepRef = firstRunnableRef != null ? firstRunnableRef : enabledSteps.get(resumeStartIdx);
        try {
            if (needDbConnection && !handle.cancelled.get() && !handle.paused.get()) {
                tgtConn = borrowConnectionWithRetry(targetDs, handle);
                sqlSession = postSqlExecutor.openBatchSession(tgtConn, dbType);
            }
            for (int idx = resumeStartIdx; idx < enabledSteps.size(); idx++) {
                PostSqlTaskRef ref = enabledSteps.get(idx);
                MappingJobDsl.PostSqlSpec spec = ref.spec;
                String renderedPreview = buildSafePostSqlPreview(spec.getSql(), ref.targetSchema, ref.targetTable, batch.getBatchNo());

                if (handle.cancelled.get()) {
                    PostSqlExecutor.PostSqlExecItem item = new PostSqlExecutor.PostSqlExecItem();
                    item.setId(spec.getId());
                    item.setName(ref.stepName);
                    item.setPhase("PRE");
                    item.setTargetTable(ref.targetTable);
                    item.setStatus("FAILED");
                    item.setAffectedRows(0L);
                    item.setElapsedMs(0L);
                    item.setMessage("批次已取消，未执行该迁前清洗 SQL");
                    item.setSqlPreview(renderedPreview);
                    accumulatedReport.add(item);
                    anyFailed = true;
                    break;
                }

                if (handle.paused.get()) {
                    pausedDuringPre = true;
                    log.info("Batch paused before Pre-SQL step: job={}, step={}", jr.getJobCode(), ref.stepName);
                    break;
                }

                if (incrementalNoNewData && !spec.isRunWhenZeroRows()) {
                    PostSqlExecutor.PostSqlExecItem item = new PostSqlExecutor.PostSqlExecItem();
                    item.setId(spec.getId());
                    item.setName(ref.stepName);
                    item.setPhase("PRE");
                    item.setTargetTable(ref.targetTable);
                    PostSqlExecutor.PostSqlValidateResult vr = PostSqlExecutor.validateStatic(spec.getSql());
                    item.setStatementType(vr.getStatementType());
                    item.setStatus("SKIPPED");
                    item.setAffectedRows(0L);
                    item.setElapsedMs(0L);
                    item.setMessage("增量同步源库无新数据且未开启空跑仍执行，已跳过迁前清洗 SQL");
                    item.setSqlPreview(renderedPreview);
                    accumulatedReport.add(item);
                    continue;
                }

                currentStepRef = ref;
                PostSqlExecutor.PostSqlRunResult runRes = postSqlExecutor.executeInBatch(
                        sqlSession, ref.targetSchema, ref.targetTable, batch.getBatchNo(), spec,
                        handle.cancelled, handle::registerActiveStatement, handle::unregisterActiveStatement);

                PostSqlExecutor.PostSqlExecItem item = new PostSqlExecutor.PostSqlExecItem();
                item.setId(spec.getId());
                item.setName(ref.stepName);
                item.setPhase("PRE");
                item.setTargetTable(ref.targetTable);
                item.setStatementType(runRes.getStatementType());
                item.setAffectedRows(runRes.getAffectedRows());
                item.setElapsedMs(runRes.getElapsedMs());
                item.setSqlPreview(PostSqlExecutor.truncateSqlPreview(
                        runRes.getRenderedSql() != null && !runRes.getRenderedSql().isEmpty()
                                ? runRes.getRenderedSql() : spec.getSql()));

                if (runRes.isSuccess()) {
                    item.setStatus("SUCCESS");
                    item.setMessage("执行成功，影响 " + runRes.getAffectedRows() + " 行");
                    accumulatedReport.add(item);
                    log.info("Pre-SQL succeeded job={}, target={}, step={}, affectedRows={}, elapsedMs={}",
                            jr.getJobCode(), ref.targetTable, ref.stepName, runRes.getAffectedRows(), runRes.getElapsedMs());
                } else {
                    String err = runRes.getError() != null ? runRes.getError() : "未知执行错误";
                    boolean warnContinue = !handle.cancelled.get()
                            && "WARN_CONTINUE".equalsIgnoreCase(spec.getOnError());
                    if (warnContinue) {
                        item.setStatus("WARN_FAILED");
                        item.setMessage(err);
                        accumulatedReport.add(item);
                        log.warn("Pre-SQL failed (WARN_CONTINUE) job={}, target={}, step={}: {}",
                                jr.getJobCode(), ref.targetTable, ref.stepName, err);
                    } else {
                        item.setStatus("FAILED");
                        item.setMessage(err);
                        accumulatedReport.add(item);
                        anyFailed = true;
                        fatalErrorMsg = "迁前清洗 SQL「" + ref.stepName + "」执行失败: " + err;
                        log.error("Pre-SQL failed (FAIL_JOB) job={}, target={}, step={}: {}",
                                jr.getJobCode(), ref.targetTable, ref.stepName, err);
                        break;
                    }
                }
            }
        } catch (Exception ex) {
            String err = ex.getMessage() != null ? ex.getMessage() : ex.toString();
            PostSqlExecutor.PostSqlExecItem item = new PostSqlExecutor.PostSqlExecItem();
            PostSqlTaskRef failedRef = currentStepRef != null ? currentStepRef
                    : (firstRunnableRef != null ? firstRunnableRef : enabledSteps.get(resumeStartIdx));
            item.setId(failedRef.spec.getId());
            item.setName(failedRef.stepName);
            item.setPhase("PRE");
            item.setTargetTable(failedRef.targetTable);
            item.setStatus("FAILED");
            item.setAffectedRows(0L);
            item.setElapsedMs(0L);
            item.setMessage("获取目标库连接执行迁前清洗 SQL 失败: " + err);
            item.setSqlPreview(buildSafePostSqlPreview(
                    failedRef.spec.getSql(), failedRef.targetSchema, failedRef.targetTable, batch.getBatchNo()));
            accumulatedReport.add(item);
            anyFailed = true;
            fatalErrorMsg = "迁前清洗 SQL「" + failedRef.stepName + "」执行失败: " + err;
            log.error("Pre-SQL connection/setup failed job={}, step={}: {}",
                    jr.getJobCode(), failedRef.stepName, err, ex);
        } finally {
            if (sqlSession != null) {
                try {
                    sqlSession.close();
                } catch (Exception ignored) {
                }
            }
            if (tgtConn != null) {
                try {
                    tgtConn.close();
                } catch (Exception ignored) {
                }
            }
        }

        persistCleanSqlReport(jr, accumulatedReport, anyFailed || handle.cancelled.get());
        if (fatalErrorMsg != null && !handle.cancelled.get()) {
            jr.setErrorMsg(fatalErrorMsg);
        }
        return !anyFailed && !pausedDuringPre && !handle.cancelled.get() && !handle.paused.get();
    }

    private static PostSqlExecutor.PostSqlExecItem findPreviousSucceededPreItem(
            PostSqlTaskRef ref, int stepIndex, List<PostSqlExecutor.PostSqlExecItem> prevPreItems) {
        if (prevPreItems == null || prevPreItems.isEmpty() || ref == null) {
            return null;
        }
        String stepId = (ref.spec != null && ref.spec.getId() != null && !ref.spec.getId().trim().isEmpty())
                ? ref.spec.getId().trim() : null;
        if (stepId != null) {
            for (PostSqlExecutor.PostSqlExecItem prev : prevPreItems) {
                if (prev != null && prev.getId() != null && stepId.equals(prev.getId().trim())) {
                    return "SUCCESS".equalsIgnoreCase(prev.getStatus()) ? prev : null;
                }
            }
        }
        if (stepIndex >= 0 && stepIndex < prevPreItems.size()) {
            PostSqlExecutor.PostSqlExecItem byPos = prevPreItems.get(stepIndex);
            if (byPos != null && "SUCCESS".equalsIgnoreCase(byPos.getStatus())) {
                String prevId = byPos.getId() != null ? byPos.getId().trim() : "";
                if (stepId == null || prevId.isEmpty() || stepId.equals(prevId)) {
                    return byPos;
                }
            }
        }
        return null;
    }

    /**
     * Executes all enabled target-table Post-SQL steps (phase == "POST") in target order,
     * merging with any Pre-SQL report items onto {@code jr}.
     * Returns false if any FAIL_JOB step failed or batch was cancelled.
     */
    private boolean executePostSqlsForJobRun(
            MigExecBatch batch, MigProject project, MigDatasource targetDs, DbDialect tgtDialect,
            MigExecJobRun jr, MappingJobDsl dsl, long finalJobWrite,
            Map<String, Long> targetWriteCounts,
            List<PostSqlExecutor.PostSqlExecItem> accumulatedReport,
            RunningBatchHandle handle) {
        List<PostSqlTaskRef> enabledSteps = collectCleanSqlSteps(project, dsl, "POST");
        if (enabledSteps.isEmpty()) {
            if (accumulatedReport != null && !accumulatedReport.isEmpty()) {
                persistCleanSqlReport(jr, accumulatedReport, handle.cancelled.get());
            }
            return true;
        }

        List<PostSqlExecutor.PostSqlExecItem> reportItems = accumulatedReport != null
                ? accumulatedReport
                : new ArrayList<PostSqlExecutor.PostSqlExecItem>(enabledSteps.size());
        boolean anyFailed = false;
        String fatalErrorMsg = null;

        boolean needDbConnection = false;
        PostSqlTaskRef firstRunnableRef = null;
        for (PostSqlTaskRef ref : enabledSteps) {
            long targetWritten = resolveTargetWrittenRows(ref, targetWriteCounts, finalJobWrite);
            if (ref.spec.isRunWhenZeroRows() || targetWritten > 0L) {
                needDbConnection = true;
                if (firstRunnableRef == null) {
                    firstRunnableRef = ref;
                }
            }
        }

        String dbType = (tgtDialect != null && tgtDialect.dbType() != null && !tgtDialect.dbType().trim().isEmpty())
                ? tgtDialect.dbType() : targetDs.getDbType();

        Connection tgtConn = null;
        PostSqlExecutor.BatchSession sqlSession = null;
        PostSqlTaskRef currentStepRef = firstRunnableRef != null ? firstRunnableRef : enabledSteps.get(0);
        try {
            if (needDbConnection) {
                tgtConn = borrowConnectionWithRetry(targetDs, handle);
                sqlSession = postSqlExecutor.openBatchSession(tgtConn, dbType);
            }
            for (PostSqlTaskRef ref : enabledSteps) {
                MappingJobDsl.PostSqlSpec spec = ref.spec;
                String renderedPreview = buildSafePostSqlPreview(spec.getSql(), ref.targetSchema, ref.targetTable, batch.getBatchNo());

                if (handle.cancelled.get()) {
                    PostSqlExecutor.PostSqlExecItem item = new PostSqlExecutor.PostSqlExecItem();
                    item.setId(spec.getId());
                    item.setName(ref.stepName);
                    item.setPhase("POST");
                    item.setTargetTable(ref.targetTable);
                    item.setStatus("FAILED");
                    item.setAffectedRows(0L);
                    item.setElapsedMs(0L);
                    item.setMessage("批次已取消，未执行该迁后清洗 SQL");
                    item.setSqlPreview(renderedPreview);
                    reportItems.add(item);
                    anyFailed = true;
                    break;
                }

                long targetWritten = resolveTargetWrittenRows(ref, targetWriteCounts, finalJobWrite);
                if (!spec.isRunWhenZeroRows() && targetWritten <= 0L) {
                    PostSqlExecutor.PostSqlExecItem item = new PostSqlExecutor.PostSqlExecItem();
                    item.setId(spec.getId());
                    item.setName(ref.stepName);
                    item.setPhase("POST");
                    item.setTargetTable(ref.targetTable);
                    PostSqlExecutor.PostSqlValidateResult vr = PostSqlExecutor.validateStatic(spec.getSql());
                    item.setStatementType(vr.getStatementType());
                    item.setStatus("SKIPPED");
                    item.setAffectedRows(0L);
                    item.setElapsedMs(0L);
                    item.setMessage("目标表本次写入 0 行且未开启 0 行仍执行，已跳过");
                    item.setSqlPreview(renderedPreview);
                    reportItems.add(item);
                    continue;
                }

                currentStepRef = ref;
                PostSqlExecutor.PostSqlRunResult runRes = postSqlExecutor.executeInBatch(
                        sqlSession, ref.targetSchema, ref.targetTable, batch.getBatchNo(), spec,
                        handle.cancelled, handle::registerActiveStatement, handle::unregisterActiveStatement);

                PostSqlExecutor.PostSqlExecItem item = new PostSqlExecutor.PostSqlExecItem();
                item.setId(spec.getId());
                item.setName(ref.stepName);
                item.setPhase("POST");
                item.setTargetTable(ref.targetTable);
                item.setStatementType(runRes.getStatementType());
                item.setAffectedRows(runRes.getAffectedRows());
                item.setElapsedMs(runRes.getElapsedMs());
                item.setSqlPreview(PostSqlExecutor.truncateSqlPreview(
                        runRes.getRenderedSql() != null && !runRes.getRenderedSql().isEmpty()
                                ? runRes.getRenderedSql() : spec.getSql()));

                if (runRes.isSuccess()) {
                    item.setStatus("SUCCESS");
                    item.setMessage("执行成功，影响 " + runRes.getAffectedRows() + " 行");
                    reportItems.add(item);
                    log.info("Post-SQL succeeded job={}, target={}, step={}, affectedRows={}, elapsedMs={}",
                            jr.getJobCode(), ref.targetTable, ref.stepName, runRes.getAffectedRows(), runRes.getElapsedMs());
                } else {
                    String err = runRes.getError() != null ? runRes.getError() : "未知执行错误";
                    boolean warnContinue = !handle.cancelled.get()
                            && "WARN_CONTINUE".equalsIgnoreCase(spec.getOnError());
                    if (warnContinue) {
                        item.setStatus("WARN_FAILED");
                        item.setMessage(err);
                        reportItems.add(item);
                        log.warn("Post-SQL failed (WARN_CONTINUE) job={}, target={}, step={}: {}",
                                jr.getJobCode(), ref.targetTable, ref.stepName, err);
                    } else {
                        item.setStatus("FAILED");
                        item.setMessage(err);
                        reportItems.add(item);
                        anyFailed = true;
                        fatalErrorMsg = "迁后清洗 SQL「" + ref.stepName + "」执行失败: " + err;
                        log.error("Post-SQL failed (FAIL_JOB) job={}, target={}, step={}: {}",
                                jr.getJobCode(), ref.targetTable, ref.stepName, err);
                        break;
                    }
                }
            }
        } catch (Exception ex) {
            String err = ex.getMessage() != null ? ex.getMessage() : ex.toString();
            PostSqlExecutor.PostSqlExecItem item = new PostSqlExecutor.PostSqlExecItem();
            PostSqlTaskRef failedRef = currentStepRef != null ? currentStepRef
                    : (firstRunnableRef != null ? firstRunnableRef : enabledSteps.get(0));
            item.setId(failedRef.spec.getId());
            item.setName(failedRef.stepName);
            item.setPhase("POST");
            item.setTargetTable(failedRef.targetTable);
            item.setStatus("FAILED");
            item.setAffectedRows(0L);
            item.setElapsedMs(0L);
            item.setMessage("获取目标库连接执行迁后清洗 SQL 失败: " + err);
            item.setSqlPreview(buildSafePostSqlPreview(
                    failedRef.spec.getSql(), failedRef.targetSchema, failedRef.targetTable, batch.getBatchNo()));
            reportItems.add(item);
            anyFailed = true;
            fatalErrorMsg = "迁后清洗 SQL「" + failedRef.stepName + "」执行失败: " + err;
            log.error("Post-SQL connection/setup failed job={}, step={}: {}",
                    jr.getJobCode(), failedRef.stepName, err, ex);
        } finally {
            if (sqlSession != null) {
                try {
                    sqlSession.close();
                } catch (Exception ignored) {
                }
            }
            if (tgtConn != null) {
                try {
                    tgtConn.close();
                } catch (Exception ignored) {
                }
            }
        }

        persistCleanSqlReport(jr, reportItems, anyFailed || handle.cancelled.get());
        if (fatalErrorMsg != null && !handle.cancelled.get()) {
            jr.setErrorMsg(fatalErrorMsg);
        }
        return !anyFailed && !handle.cancelled.get();
    }

    private void persistCleanSqlReport(
            MigExecJobRun jr, List<PostSqlExecutor.PostSqlExecItem> reportItems, boolean forceFailed) {
        if (reportItems == null || reportItems.isEmpty()) {
            return;
        }
        jr.setPostSqlStatus(computeCleanSqlOverallStatus(reportItems, forceFailed));
        try {
            jr.setPostSqlReportJson(objectMapper.writeValueAsString(reportItems));
        } catch (Exception serEx) {
            log.warn("Failed to serialize postSqlReportJson for job {}: {}", jr.getJobCode(), serEx.getMessage());
        }
    }

    static String computeCleanSqlOverallStatus(
            List<PostSqlExecutor.PostSqlExecItem> reportItems, boolean forceFailed) {
        if (reportItems == null || reportItems.isEmpty()) {
            return null;
        }
        boolean anyFailed = forceFailed;
        boolean anyWarnFailed = false;
        boolean anySuccess = false;
        for (PostSqlExecutor.PostSqlExecItem it : reportItems) {
            if (it == null || it.getStatus() == null) continue;
            String st = it.getStatus().toUpperCase(Locale.ROOT);
            if ("FAILED".equals(st)) {
                anyFailed = true;
            } else if ("WARN_FAILED".equals(st)) {
                anyWarnFailed = true;
            } else if ("SUCCESS".equals(st)) {
                anySuccess = true;
            }
        }
        if (anyFailed) {
            return "FAILED";
        }
        if (anyWarnFailed) {
            return "PARTIAL_WARN";
        }
        if (anySuccess) {
            return "SUCCESS";
        }
        return "SKIPPED";
    }

    static boolean shouldSkipPreSqlOnResume(
            List<PostSqlExecutor.PostSqlExecItem> prevPreItems, boolean hasCompletedShards) {
        if (hasCompletedShards) {
            return true;
        }
        if (prevPreItems == null || prevPreItems.isEmpty()) {
            return false;
        }
        boolean anyExecuted = false;
        for (PostSqlExecutor.PostSqlExecItem it : prevPreItems) {
            if (it == null || it.getStatus() == null) {
                continue;
            }
            if ("FAILED".equalsIgnoreCase(it.getStatus())) {
                return false;
            }
            if ("SUCCESS".equalsIgnoreCase(it.getStatus())
                    || "WARN_FAILED".equalsIgnoreCase(it.getStatus())) {
                anyExecuted = true;
            }
        }
        return anyExecuted;
    }

    static List<PostSqlExecutor.PostSqlExecItem> extractPreSqlItems(
            List<PostSqlExecutor.PostSqlExecItem> allItems) {
        if (allItems == null || allItems.isEmpty()) {
            return Collections.emptyList();
        }
        List<PostSqlExecutor.PostSqlExecItem> pre = new ArrayList<PostSqlExecutor.PostSqlExecItem>();
        for (PostSqlExecutor.PostSqlExecItem it : allItems) {
            if (it != null && "PRE".equals(MappingJobDsl.normalizePostSqlPhase(it.getPhase()))) {
                pre.add(it);
            }
        }
        return pre;
    }

    private List<PostSqlExecutor.PostSqlExecItem> parsePostSqlReportItems(String rawJson) {
        if (rawJson == null || rawJson.trim().isEmpty()) {
            return Collections.emptyList();
        }
        try {
            PostSqlExecutor.PostSqlExecItem[] arr = objectMapper.readValue(
                    rawJson, PostSqlExecutor.PostSqlExecItem[].class);
            if (arr == null || arr.length == 0) {
                return Collections.emptyList();
            }
            return new ArrayList<PostSqlExecutor.PostSqlExecItem>(java.util.Arrays.asList(arr));
        } catch (Exception e) {
            log.debug("Failed to parse previous postSqlReportJson: {}", e.getMessage());
            return Collections.emptyList();
        }
    }

    static String targetWriteKey(String schema, String table) {
        String sc = schema != null ? schema.trim().toLowerCase(Locale.ROOT) : "";
        String tb = table != null ? table.trim().toLowerCase(Locale.ROOT) : "";
        return sc + "." + tb;
    }

    static long resolveTargetWrittenRows(
            String targetSchema, String targetTable, Map<String, Long> targetWriteCounts, long fallbackJobWrite) {
        if (targetWriteCounts != null) {
            Long exact = targetWriteCounts.get(targetWriteKey(targetSchema, targetTable));
            if (exact != null) {
                return exact.longValue();
            }
            Long bare = targetWriteCounts.get(targetWriteKey("", targetTable));
            if (bare != null) {
                return bare.longValue();
            }
        }
        return fallbackJobWrite;
    }

    private static long resolveTargetWrittenRows(
            PostSqlTaskRef ref, Map<String, Long> targetWriteCounts, long fallbackJobWrite) {
        if (ref == null) {
            return fallbackJobWrite;
        }
        return resolveTargetWrittenRows(ref.targetSchema, ref.targetTable, targetWriteCounts, fallbackJobWrite);
    }

    private static String buildSafePostSqlPreview(String rawSql, String targetSchema, String targetTable, String batchNo) {
        try {
            return PostSqlExecutor.truncateSqlPreview(
                    PostSqlExecutor.renderPlaceholders(rawSql, targetSchema, targetTable, batchNo));
        } catch (Exception ignored) {
            return PostSqlExecutor.truncateSqlPreview(rawSql);
        }
    }

    private static DbDialect wrapDialectForTargetWriteTracking(
            final DbDialect delegate,
            final ConcurrentHashMap<String, AtomicLong> writtenByTarget) {
        if (delegate == null || writtenByTarget == null) {
            return delegate;
        }
        final com.company.migrator.spi.BulkWriter origWriter = delegate.bulkWriter();
        final com.company.migrator.spi.BulkWriter trackingWriter = new com.company.migrator.spi.BulkWriter() {
            @Override
            public com.company.migrator.spi.TableWriteSession openSession(
                    Connection conn, com.company.migrator.spi.model.TargetWriteSpec spec) throws java.sql.SQLException {
                final com.company.migrator.spi.TableWriteSession origSession = origWriter.openSession(conn, spec);
                final String key = spec != null ? targetWriteKey(spec.getSchema(), spec.getTable()) : ".";
                final AtomicLong counter = writtenByTarget.computeIfAbsent(key, k -> new AtomicLong(0L));
                return new com.company.migrator.spi.TableWriteSession() {
                    @Override
                    public com.company.migrator.spi.model.WriteBatchResult writeBatch(
                            List<com.company.migrator.spi.model.TargetRow> rows,
                            com.company.migrator.spi.DirtyRowHandler dirtyHandler) throws java.sql.SQLException {
                        com.company.migrator.spi.model.WriteBatchResult res = origSession.writeBatch(rows, dirtyHandler);
                        if (res != null && res.getWrittenCount() > 0) {
                            counter.addAndGet(res.getWrittenCount());
                        }
                        return res;
                    }

                    @Override
                    public void close() throws java.sql.SQLException {
                        origSession.close();
                    }
                };
            }
        };
        return new DbDialect() {
            @Override public String dbType() { return delegate.dbType(); }
            @Override public com.company.migrator.spi.model.DialectDescriptor descriptor() { return delegate.descriptor(); }
            @Override public com.company.migrator.spi.MetadataInspector metadataInspector() { return delegate.metadataInspector(); }
            @Override public com.company.migrator.spi.TypeMapper typeMapper() { return delegate.typeMapper(); }
            @Override public com.company.migrator.spi.SqlQuoter sqlQuoter() { return delegate.sqlQuoter(); }
            @Override public com.company.migrator.spi.SplitStrategy splitStrategy() { return delegate.splitStrategy(); }
            @Override public com.company.migrator.spi.BulkWriter bulkWriter() { return trackingWriter; }
            @Override public com.company.migrator.spi.LifecycleHook lifecycleHook() { return delegate.lifecycleHook(); }
        };
    }

    private static final class PostSqlTaskRef {
        final String targetSchema;
        final String targetTable;
        final String stepName;
        final MappingJobDsl.PostSqlSpec spec;

        PostSqlTaskRef(String targetSchema, String targetTable, String stepName, MappingJobDsl.PostSqlSpec spec) {
            this.targetSchema = targetSchema;
            this.targetTable = targetTable;
            this.stepName = stepName;
            this.spec = spec;
        }
    }

    private static class RunningBatchHandle {
        final Long batchId;
        final Long projectId;
        final String batchNo;
        final int totalJobs;
        final AtomicInteger finishedJobs = new AtomicInteger(0);
        volatile String status = "RUNNING";
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        final AtomicBoolean paused = new AtomicBoolean(false);
        final AtomicLong totalRead = new AtomicLong(0);
        final AtomicLong totalWrite = new AtomicLong(0);
        final AtomicLong totalDirty = new AtomicLong(0);
        final long startEpochMs = System.currentTimeMillis();
        final Set<Statement> activeStatements = Collections.newSetFromMap(new ConcurrentHashMap<Statement, Boolean>());
        final ConcurrentHashMap<Long, java.util.Collection<ShardPipelineWorker.ShardMetrics>> jobRunLiveShardMetrics =
                new ConcurrentHashMap<Long, java.util.Collection<ShardPipelineWorker.ShardMetrics>>();
        final ConcurrentHashMap<Long, List<PipelineBottleneckAnalyzer.PipelineProfileSummary>> jobRunResumedShardProfiles =
                new ConcurrentHashMap<Long, List<PipelineBottleneckAnalyzer.PipelineProfileSummary>>();
        final ConcurrentHashMap<Long, PipelineBottleneckAnalyzer.PipelineProfileSummary> completedJobRunProfiles =
                new ConcurrentHashMap<Long, PipelineBottleneckAnalyzer.PipelineProfileSummary>();

        RunningBatchHandle(Long batchId, Long projectId, String batchNo, int totalJobs) {
            this.batchId = batchId;
            this.projectId = projectId;
            this.batchNo = batchNo;
            this.totalJobs = totalJobs;
        }

        void registerActiveStatement(Statement stmt) {
            if (stmt != null) {
                activeStatements.add(stmt);
                if (cancelled.get()) {
                    try {
                        stmt.cancel();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }

        void unregisterActiveStatement(Statement stmt) {
            if (stmt != null) {
                activeStatements.remove(stmt);
            }
        }

        void cancelActiveStatements() {
            for (Statement st : activeStatements) {
                try {
                    st.cancel();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private PipelineBottleneckAnalyzer.PipelineProfileSummary buildJobRunProfileSummary(
            List<PipelineBottleneckAnalyzer.PipelineProfileSummary> resumedProfiles,
            java.util.Collection<ShardPipelineWorker.ShardMetrics> liveShardMetrics) {
        boolean hasResumed = resumedProfiles != null && !resumedProfiles.isEmpty();
        boolean hasLive = liveShardMetrics != null && !liveShardMetrics.isEmpty();
        if (!hasResumed && !hasLive) {
            return null;
        }
        List<ShardPipelineWorker.ShardMetrics> liveList = hasLive
                ? new ArrayList<ShardPipelineWorker.ShardMetrics>(liveShardMetrics)
                : Collections.<ShardPipelineWorker.ShardMetrics>emptyList();
        if (!hasResumed) {
            return PipelineBottleneckAnalyzer.aggregateShards(liveList);
        }
        List<PipelineBottleneckAnalyzer.PipelineProfileSummary> combined =
                new ArrayList<PipelineBottleneckAnalyzer.PipelineProfileSummary>(
                        resumedProfiles.size() + liveList.size());
        combined.addAll(resumedProfiles);
        for (ShardPipelineWorker.ShardMetrics m : liveList) {
            if (m != null) {
                combined.add(PipelineBottleneckAnalyzer.fromShard(m));
            }
        }
        return PipelineBottleneckAnalyzer.aggregateSummaries(combined);
    }

    private String serializeProfileQuietly(PipelineBottleneckAnalyzer.PipelineProfileSummary summary) {
        if (summary == null) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(summary);
        } catch (Exception e) {
            log.debug("Failed to serialize PipelineProfileSummary: {}", e.getMessage());
            return null;
        }
    }

    private PipelineBottleneckAnalyzer.PipelineProfileSummary parseProfileQuietly(String rawJson) {
        if (rawJson == null || rawJson.trim().isEmpty()) {
            return null;
        }
        try {
            return objectMapper.readValue(rawJson, PipelineBottleneckAnalyzer.PipelineProfileSummary.class);
        } catch (Exception e) {
            log.debug("Failed to parse PipelineProfileSummary: {}", e.getMessage());
            return null;
        }
    }

    @Data
    public static class LiveBatchMetrics {
        private Long batchId;
        private String batchNo;
        private String status;
        private Integer totalJobs = 0;
        private Integer finishedJobs = 0;
        private Long totalRead = 0L;
        private Long totalWrite = 0L;
        private Long totalDirty = 0L;
        private double currentTps;
        private long heapUsedMb;
        private long heapMaxMb;
        private Map<String, PipelineBottleneckAnalyzer.PipelineProfileSummary> jobRunProfiles =
                new LinkedHashMap<String, PipelineBottleneckAnalyzer.PipelineProfileSummary>();
    }
}
