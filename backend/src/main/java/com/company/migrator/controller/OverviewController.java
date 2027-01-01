package com.company.migrator.controller;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.company.migrator.common.Result;
import com.company.migrator.config.HotSwappableControlDataSource;
import com.company.migrator.config.MetaStoreConfig;
import com.company.migrator.dto.dsl.MappingJobDsl;
import com.company.migrator.engine.BatchOrchestrator;
import com.company.migrator.entity.MigBusinessModule;
import com.company.migrator.entity.MigDatasource;
import com.company.migrator.entity.MigDirtyRecord;
import com.company.migrator.entity.MigExecBatch;
import com.company.migrator.entity.MigFullVerifyRun;
import com.company.migrator.entity.MigMappingJob;
import com.company.migrator.entity.MigProject;
import com.company.migrator.entity.MigVerifyReport;
import com.company.migrator.mapper.MigBusinessModuleMapper;
import com.company.migrator.mapper.MigDatasourceMapper;
import com.company.migrator.mapper.MigDirtyRecordMapper;
import com.company.migrator.mapper.MigExecBatchMapper;
import com.company.migrator.mapper.MigFullVerifyRunMapper;
import com.company.migrator.mapper.MigMappingJobMapper;
import com.company.migrator.mapper.MigProjectMapper;
import com.company.migrator.mapper.MigVerifyReportMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.annotation.PreDestroy;
import lombok.Data;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 全局迁移总览监控（聚合所有迁移批次的进度、最新执行状态、吞吐与异常汇总，零 N+1 查询）.
 */
@RestController
@RequestMapping("/api/overview")
public class OverviewController {
    private static final Logger log = LoggerFactory.getLogger(OverviewController.class);
    private static final long OVERVIEW_CACHE_TTL_RUNNING_MS = 2_000L;
    private static final long OVERVIEW_CACHE_TTL_IDLE_MS = 15_000L;
    private static final int IN_CLAUSE_CHUNK_SIZE = 500;
    private static final int QUERY_PARALLELISM = 6;
    private static final List<String> ACTIVE_RUN_STATUSES = Collections.unmodifiableList(
            Arrays.asList("RUNNING", "PENDING"));
    private static final List<String> TERMINAL_FULL_VERIFY_STATUSES = Collections.unmodifiableList(
            Arrays.asList("PASSED", "DIFF", "FAILED", "SUCCESS", "COMPLETED"));
    private static final Pattern SQL_TABLE_REF_PATTERN = Pattern.compile(
            "(?i)\\b(?:from|join)\\s+((?:[\"`\\[]?[a-zA-Z0-9_$]+[\"`\\]]?\\s*\\.\\s*){0,2}[\"`\\[]?[a-zA-Z0-9_$]+[\"`\\]]?)");
    private static final Pattern CTE_ALIAS_PATTERN = Pattern.compile(
            "(?i)(?:\\bwith(?:\\s+recursive)?\\s+|,\\s*)[\"`\\[]?([a-zA-Z_][a-zA-Z0-9_$]*)[\"`\\]]?(?:\\s*\\([^)]*\\))?\\s+as\\s*(?:(?:not\\s+)?materialized\\s+)?\\(");
    private static final Pattern EXTRACT_OR_TRIM_PATTERN = Pattern.compile(
            "(?i)\\b(?:extract|trim|substring)\\s*\\(");

    private final MigBusinessModuleMapper moduleMapper;
    private final MigProjectMapper projectMapper;
    private final MigDatasourceMapper datasourceMapper;
    private final MigMappingJobMapper jobMapper;
    private final MigExecBatchMapper batchMapper;
    private final MigDirtyRecordMapper dirtyMapper;
    private final MigVerifyReportMapper verifyReportMapper;
    private final MigFullVerifyRunMapper fullVerifyRunMapper;
    private final BatchOrchestrator orchestrator;
    private final HotSwappableControlDataSource controlDs;
    private final ObjectMapper objectMapper;
    private final Object overviewCacheLock = new Object();
    private final AtomicLong cacheEpoch = new AtomicLong(0L);
    private final Map<String, ProjectAssetSummary> assetSummaryCache = new ConcurrentHashMap<String, ProjectAssetSummary>();
    private final ExecutorService queryExecutor = createQueryExecutor();
    private volatile OverviewCacheSnapshot cachedOverview;

    private static ExecutorService createQueryExecutor() {
        final AtomicInteger seq = new AtomicInteger(1);
        return Executors.newFixedThreadPool(QUERY_PARALLELISM, new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "overview-query-" + seq.getAndIncrement());
                t.setDaemon(true);
                return t;
            }
        });
    }

    @PreDestroy
    public void shutdownExecutor() {
        queryExecutor.shutdownNow();
    }

    @EventListener(ApplicationReadyEvent.class)
    public void warmUpOnReady() {
        queryExecutor.submit(() -> {
            try {
                batchesProgress(false);
            } catch (Exception e) {
                log.debug("Overview cache warm-up skipped: {}", e.getMessage());
            }
        });
    }

    public OverviewController(MigBusinessModuleMapper moduleMapper,
                              MigProjectMapper projectMapper,
                              MigDatasourceMapper datasourceMapper,
                              MigMappingJobMapper jobMapper,
                              MigExecBatchMapper batchMapper,
                              MigDirtyRecordMapper dirtyMapper,
                              MigVerifyReportMapper verifyReportMapper,
                              MigFullVerifyRunMapper fullVerifyRunMapper,
                              BatchOrchestrator orchestrator,
                              HotSwappableControlDataSource controlDs,
                              ObjectMapper objectMapper) {
        this.moduleMapper = moduleMapper;
        this.projectMapper = projectMapper;
        this.datasourceMapper = datasourceMapper;
        this.jobMapper = jobMapper;
        this.batchMapper = batchMapper;
        this.dirtyMapper = dirtyMapper;
        this.verifyReportMapper = verifyReportMapper;
        this.fullVerifyRunMapper = fullVerifyRunMapper;
        this.orchestrator = orchestrator;
        this.controlDs = controlDs;
        this.objectMapper = objectMapper;
    }

    /**
     * 业务模块或批次归属/排序/DSL变更后无锁失效总览短缓存与资产摘要缓存，确保写事务不阻塞于 DB/CLOB 加载且刷新立即可见最新数据。
     */
    public void invalidateCache() {
        cacheEpoch.incrementAndGet();
        cachedOverview = null;
        assetSummaryCache.clear();
    }

    /**
     * 运行态变更（执行批次/修脏数据/核验完成）仅失效总览快照缓存，保留按指纹校验的 DSL 资产摘要缓存，避免远程管控库重复拉取大 CLOB。
     */
    public void invalidateRuntimeCache() {
        cacheEpoch.incrementAndGet();
        cachedOverview = null;
    }

    int getAssetSummaryCacheSize() {
        return assetSummaryCache.size();
    }

    @GetMapping("/batches-progress")
    public Result<OverviewProgressPayload> batchesProgress(
            @RequestParam(value = "refresh", defaultValue = "false") boolean refresh) {
        String storeKey = buildStoreKey(controlDs != null ? controlDs.getCurrentConfig() : null);
        long now = System.currentTimeMillis();
        if (!refresh) {
            long curEpoch = cacheEpoch.get();
            OverviewCacheSnapshot snap = cachedOverview;
            if (snap != null && snap.epoch == curEpoch && snap.expiresAtMs > now && storeKey.equals(snap.storeKey)) {
                return Result.ok(snap.payload);
            }
        }
        synchronized (overviewCacheLock) {
            now = System.currentTimeMillis();
            long startEpoch = cacheEpoch.get();
            if (!refresh) {
                OverviewCacheSnapshot snap = cachedOverview;
                if (snap != null && snap.epoch == startEpoch && snap.expiresAtMs > now && storeKey.equals(snap.storeKey)) {
                    return Result.ok(snap.payload);
                }
            }
            OverviewProgressPayload payload = loadOverviewProgressPayload(storeKey, startEpoch);
            if (cacheEpoch.get() == startEpoch) {
                boolean hasRunning = payload != null && payload.getSummary() != null && payload.getSummary().isHasRunning();
                long ttlMs = hasRunning ? OVERVIEW_CACHE_TTL_RUNNING_MS : OVERVIEW_CACHE_TTL_IDLE_MS;
                cachedOverview = new OverviewCacheSnapshot(
                        payload, storeKey, System.currentTimeMillis() + ttlMs, startEpoch);
            }
            return Result.ok(payload);
        }
    }

    private <T> CompletableFuture<T> supplyQuery(Supplier<T> supplier) {
        return CompletableFuture.supplyAsync(supplier, queryExecutor);
    }

    private static <T> T awaitFuture(CompletableFuture<T> future) {
        try {
            return future.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while loading overview metrics", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException) {
                throw (RuntimeException) cause;
            }
            throw new IllegalStateException("Failed loading overview metrics", cause != null ? cause : e);
        }
    }

    private OverviewProgressPayload loadOverviewProgressPayload(String storeKey, long startEpoch) {
        // Stage 1 (1 RTT): parallel fetch of modules, projects, and datasources
        CompletableFuture<List<MigBusinessModule>> modulesFuture = supplyQuery(() ->
                moduleMapper.selectList(
                        new LambdaQueryWrapper<MigBusinessModule>()
                                .orderByAsc(MigBusinessModule::getSortOrder, MigBusinessModule::getId)));
        CompletableFuture<List<MigProject>> projectsFuture = supplyQuery(() ->
                projectMapper.selectList(
                        new LambdaQueryWrapper<MigProject>()
                                .select(MigProject.class, info -> !"global_config_json".equalsIgnoreCase(info.getColumn()))
                                .orderByDesc(MigProject::getUpdatedAt, MigProject::getId)));
        CompletableFuture<List<MigDatasource>> datasourcesFuture = supplyQuery(() ->
                datasourceMapper.selectList(
                        new LambdaQueryWrapper<MigDatasource>()
                                .select(MigDatasource::getId, MigDatasource::getName, MigDatasource::getDbType)));

        List<MigBusinessModule> allModules = awaitFuture(modulesFuture);
        List<MigProject> rawProjects = awaitFuture(projectsFuture);
        List<MigDatasource> datasources = awaitFuture(datasourcesFuture);

        List<OverviewModuleMeta> moduleMetas = new ArrayList<OverviewModuleMeta>();
        Map<Long, MigBusinessModule> moduleMap = new HashMap<Long, MigBusinessModule>();
        if (allModules != null) {
            for (MigBusinessModule m : allModules) {
                if (m == null || m.getId() == null) {
                    continue;
                }
                moduleMap.put(m.getId(), m);
                OverviewModuleMeta meta = new OverviewModuleMeta();
                meta.setId(m.getId());
                meta.setModuleCode(m.getModuleCode());
                meta.setName(m.getName());
                meta.setOwner(m.getOwner());
                meta.setColorTone(m.getColorTone());
                meta.setSortOrder(m.getSortOrder());
                meta.setRemark(m.getRemark());
                moduleMetas.add(meta);
            }
        }

        if (rawProjects == null || rawProjects.isEmpty()) {
            assetSummaryCache.clear();
            return buildEmptyPayload(moduleMetas);
        }

        final List<MigProject> projects = new ArrayList<MigProject>(rawProjects.size());
        final List<Long> activeProjectIds = new ArrayList<Long>(rawProjects.size());
        final Set<Long> activeProjectIdSet = new HashSet<Long>(rawProjects.size() * 2);
        for (MigProject p : rawProjects) {
            if (p != null && p.getId() != null && activeProjectIdSet.add(p.getId())) {
                projects.add(p);
                activeProjectIds.add(p.getId());
            }
        }
        if (projects.isEmpty()) {
            assetSummaryCache.clear();
            return buildEmptyPayload(moduleMetas);
        }

        Map<Long, MigDatasource> dsMap = new HashMap<Long, MigDatasource>(
                datasources != null ? Math.max(16, datasources.size() * 2) : 16);
        if (datasources != null) {
            for (MigDatasource ds : datasources) {
                if (ds != null && ds.getId() != null) {
                    dsMap.put(ds.getId(), ds);
                }
            }
        }

        // Stage 2 (1 RTT): parallel GROUP BY queries for job counts/fingerprints, batch run aggregates, and active runs
        CompletableFuture<List<Map<String, Object>>> jobStatsFuture = supplyQuery(() -> {
            List<Map<String, Object>> merged = new ArrayList<Map<String, Object>>();
            for (int i = 0; i < activeProjectIds.size(); i += IN_CLAUSE_CHUNK_SIZE) {
                List<Long> chunk = activeProjectIds.subList(i, Math.min(activeProjectIds.size(), i + IN_CLAUSE_CHUNK_SIZE));
                List<Map<String, Object>> part = jobMapper.selectMaps(
                        new QueryWrapper<MigMappingJob>()
                                .select("project_id, COUNT(*) AS total_cnt, "
                                        + "SUM(CASE WHEN enabled = 1 THEN 1 ELSE 0 END) AS enabled_cnt, "
                                        + "SUM(COALESCE(version, 0)) AS ver_sum, "
                                        + "MAX(updated_at) AS max_upd")
                                .in("project_id", chunk)
                                .groupBy("project_id"));
                if (part != null) {
                    merged.addAll(part);
                }
            }
            return merged;
        });

        CompletableFuture<List<Map<String, Object>>> batchAggFuture = supplyQuery(() -> {
            List<Map<String, Object>> merged = new ArrayList<Map<String, Object>>();
            for (int i = 0; i < activeProjectIds.size(); i += IN_CLAUSE_CHUNK_SIZE) {
                List<Long> chunk = activeProjectIds.subList(i, Math.min(activeProjectIds.size(), i + IN_CLAUSE_CHUNK_SIZE));
                List<Map<String, Object>> part = batchMapper.selectMaps(
                        new QueryWrapper<MigExecBatch>()
                                .select("project_id, COUNT(*) AS run_cnt, MAX(id) AS latest_id")
                                .in("project_id", chunk)
                                .groupBy("project_id"));
                if (part != null) {
                    merged.addAll(part);
                }
            }
            return merged;
        });

        CompletableFuture<List<MigExecBatch>> activeRunsFuture = supplyQuery(() -> {
            List<MigExecBatch> merged = new ArrayList<MigExecBatch>();
            for (int i = 0; i < activeProjectIds.size(); i += IN_CLAUSE_CHUNK_SIZE) {
                List<Long> chunk = activeProjectIds.subList(i, Math.min(activeProjectIds.size(), i + IN_CLAUSE_CHUNK_SIZE));
                List<MigExecBatch> part = batchMapper.selectList(
                        new LambdaQueryWrapper<MigExecBatch>()
                                .select(MigExecBatch::getId)
                                .in(MigExecBatch::getProjectId, chunk)
                                .in(MigExecBatch::getStatus, ACTIVE_RUN_STATUSES));
                if (part != null) {
                    merged.addAll(part);
                }
            }
            return merged;
        });

        List<Map<String, Object>> allJobStats = awaitFuture(jobStatsFuture);
        List<Map<String, Object>> allBatchAggRows = awaitFuture(batchAggFuture);
        List<MigExecBatch> allActiveRuns = awaitFuture(activeRunsFuture);

        Map<Long, int[]> jobCountsByProject = new HashMap<Long, int[]>();
        final Map<Long, String> jobFingerprintByProject = new HashMap<Long, String>();
        for (Map<String, Object> row : allJobStats) {
            Long pid = toLong(getIgnoreCase(row, "project_id"));
            if (pid == null || !activeProjectIdSet.contains(pid)) continue;
            int totalCnt = (int) toLongPrimitive(getIgnoreCase(row, "total_cnt"));
            int enabledCnt = (int) toLongPrimitive(getIgnoreCase(row, "enabled_cnt"));
            long verSum = toLongPrimitive(getIgnoreCase(row, "ver_sum"));
            Object maxUpd = getIgnoreCase(row, "max_upd");
            jobCountsByProject.put(pid, new int[]{totalCnt, enabledCnt});
            jobFingerprintByProject.put(pid,
                    totalCnt + "|" + enabledCnt + "|" + verSum + "|" + normalizeTimestampFingerprint(maxUpd));
        }

        Map<Long, Integer> runCountByProject = new HashMap<Long, Integer>();
        LinkedHashSet<Long> targetBatchIds = new LinkedHashSet<Long>();
        int totalRunCount = 0;
        for (Map<String, Object> row : allBatchAggRows) {
            Long pid = toLong(getIgnoreCase(row, "project_id"));
            if (pid == null || !activeProjectIdSet.contains(pid)) continue;
            int cnt = (int) toLongPrimitive(getIgnoreCase(row, "run_cnt"));
            runCountByProject.put(pid, cnt);
            totalRunCount += cnt;
            Long latestId = toLong(getIgnoreCase(row, "latest_id"));
            if (latestId != null) {
                targetBatchIds.add(latestId);
            }
        }
        for (MigExecBatch rb : allActiveRuns) {
            if (rb != null && rb.getId() != null) {
                targetBatchIds.add(rb.getId());
            }
        }

        final List<Long> targetBatchIdList = new ArrayList<Long>(targetBatchIds);

        // Stage 3 (1 RTT): parallel incremental asset summary refresh + batch details + dirty counts + verify reports + full verify
        CompletableFuture<Map<Long, ProjectAssetSummary>> assetFuture = supplyQuery(() ->
                resolveProjectAssetSummaries(storeKey, projects, activeProjectIdSet, jobFingerprintByProject, startEpoch));

        CompletableFuture<Map<Long, MigExecBatch>> latestRunsFuture = targetBatchIdList.isEmpty()
                ? CompletableFuture.completedFuture(Collections.<Long, MigExecBatch>emptyMap())
                : supplyQuery(() -> {
                    List<MigExecBatch> fetchedRuns = new ArrayList<MigExecBatch>(targetBatchIdList.size());
                    for (int i = 0; i < targetBatchIdList.size(); i += IN_CLAUSE_CHUNK_SIZE) {
                        List<Long> chunk = targetBatchIdList.subList(i, Math.min(targetBatchIdList.size(), i + IN_CLAUSE_CHUNK_SIZE));
                        List<MigExecBatch> part = batchMapper.selectList(
                                new LambdaQueryWrapper<MigExecBatch>()
                                        .select(MigExecBatch.class, info ->
                                                !"selected_jobs_json".equalsIgnoreCase(info.getColumn())
                                                        && !"idmap_dir".equalsIgnoreCase(info.getColumn()))
                                        .in(MigExecBatch::getId, chunk)
                                        .orderByDesc(MigExecBatch::getCreatedAt, MigExecBatch::getId));
                        if (part != null) {
                            fetchedRuns.addAll(part);
                        }
                    }
                    Map<Long, MigExecBatch> map = new HashMap<Long, MigExecBatch>();
                    for (MigExecBatch run : fetchedRuns) {
                        if (run == null || run.getProjectId() == null || !activeProjectIdSet.contains(run.getProjectId())) {
                            continue;
                        }
                        Long pid = run.getProjectId();
                        MigExecBatch cur = map.get(pid);
                        if (cur == null || shouldPreferRun(run, cur)) {
                            map.put(pid, run);
                        }
                    }
                    return map;
                });

        CompletableFuture<Map<Long, Long>> dirtyFuture = targetBatchIdList.isEmpty()
                ? CompletableFuture.completedFuture(Collections.<Long, Long>emptyMap())
                : supplyQuery(() -> {
                    Map<Long, Long> map = new HashMap<Long, Long>();
                    for (int i = 0; i < targetBatchIdList.size(); i += IN_CLAUSE_CHUNK_SIZE) {
                        List<Long> chunk = targetBatchIdList.subList(i, Math.min(targetBatchIdList.size(), i + IN_CLAUSE_CHUNK_SIZE));
                        List<Map<String, Object>> dirtyStats = dirtyMapper.selectMaps(
                                new QueryWrapper<MigDirtyRecord>()
                                        .select("batch_id, COUNT(*) AS cnt")
                                        .in("batch_id", chunk)
                                        .eq("fix_status", "UNFIXED")
                                        .groupBy("batch_id"));
                        if (dirtyStats != null) {
                            for (Map<String, Object> row : dirtyStats) {
                                Long bid = toLong(getIgnoreCase(row, "batch_id"));
                                if (bid != null) {
                                    map.put(bid, toLongPrimitive(getIgnoreCase(row, "cnt")));
                                }
                            }
                        }
                    }
                    return map;
                });

        CompletableFuture<Map<Long, int[]>> verifyReportFuture = (targetBatchIdList.isEmpty() || verifyReportMapper == null)
                ? CompletableFuture.completedFuture(Collections.<Long, int[]>emptyMap())
                : supplyQuery(() -> {
                    Map<Long, int[]> map = new HashMap<Long, int[]>();
                    for (int i = 0; i < targetBatchIdList.size(); i += IN_CLAUSE_CHUNK_SIZE) {
                        List<Long> chunk = targetBatchIdList.subList(i, Math.min(targetBatchIdList.size(), i + IN_CLAUSE_CHUNK_SIZE));
                        List<Map<String, Object>> vrStats = verifyReportMapper.selectMaps(
                                new QueryWrapper<MigVerifyReport>()
                                        .select("batch_id, COUNT(*) AS total_cnt, SUM(CASE WHEN passed = 1 THEN 1 ELSE 0 END) AS pass_cnt")
                                        .in("batch_id", chunk)
                                        .groupBy("batch_id"));
                        if (vrStats != null) {
                            for (Map<String, Object> row : vrStats) {
                                Long bid = toLong(getIgnoreCase(row, "batch_id"));
                                if (bid != null) {
                                    map.put(bid, new int[]{
                                            (int) toLongPrimitive(getIgnoreCase(row, "total_cnt")),
                                            (int) toLongPrimitive(getIgnoreCase(row, "pass_cnt"))
                                    });
                                }
                            }
                        }
                    }
                    return map;
                });

        CompletableFuture<Map<Long, MigFullVerifyRun>> fullVerifyFuture = (targetBatchIdList.isEmpty() || fullVerifyRunMapper == null)
                ? CompletableFuture.completedFuture(Collections.<Long, MigFullVerifyRun>emptyMap())
                : supplyQuery(() -> {
                    LinkedHashSet<Long> latestFvIds = new LinkedHashSet<Long>();
                    for (int i = 0; i < targetBatchIdList.size(); i += IN_CLAUSE_CHUNK_SIZE) {
                        List<Long> chunk = targetBatchIdList.subList(i, Math.min(targetBatchIdList.size(), i + IN_CLAUSE_CHUNK_SIZE));
                        List<Map<String, Object>> fvAgg = fullVerifyRunMapper.selectMaps(
                                new QueryWrapper<MigFullVerifyRun>()
                                        .select("batch_id, MAX(id) AS latest_id")
                                        .in("batch_id", chunk)
                                        .in("status", TERMINAL_FULL_VERIFY_STATUSES)
                                        .groupBy("batch_id"));
                        if (fvAgg != null) {
                            for (Map<String, Object> row : fvAgg) {
                                Long fvId = toLong(getIgnoreCase(row, "latest_id"));
                                if (fvId != null) {
                                    latestFvIds.add(fvId);
                                }
                            }
                        }
                    }
                    Map<Long, MigFullVerifyRun> map = new HashMap<Long, MigFullVerifyRun>();
                    if (!latestFvIds.isEmpty()) {
                        List<Long> fvIdList = new ArrayList<Long>(latestFvIds);
                        for (int i = 0; i < fvIdList.size(); i += IN_CLAUSE_CHUNK_SIZE) {
                            List<Long> chunk = fvIdList.subList(i, Math.min(fvIdList.size(), i + IN_CLAUSE_CHUNK_SIZE));
                            List<MigFullVerifyRun> fvRuns = fullVerifyRunMapper.selectList(
                                    new LambdaQueryWrapper<MigFullVerifyRun>()
                                            .select(MigFullVerifyRun::getId, MigFullVerifyRun::getProjectId,
                                                    MigFullVerifyRun::getBatchId, MigFullVerifyRun::getStatus,
                                                    MigFullVerifyRun::getTableTotal, MigFullVerifyRun::getTablePassed,
                                                    MigFullVerifyRun::getTableDiff, MigFullVerifyRun::getTableFailed,
                                                    MigFullVerifyRun::getDiffRows)
                                            .in(MigFullVerifyRun::getId, chunk));
                            if (fvRuns != null) {
                                for (MigFullVerifyRun fv : fvRuns) {
                                    if (fv != null && fv.getBatchId() != null) {
                                        map.put(fv.getBatchId(), fv);
                                    }
                                }
                            }
                        }
                    }
                    return map;
                });

        Map<Long, ProjectAssetSummary> assetByProject = awaitFuture(assetFuture);
        Map<Long, MigExecBatch> latestRunByProject = awaitFuture(latestRunsFuture);
        Map<Long, Long> pendingDirtyByRun = awaitFuture(dirtyFuture);
        Map<Long, int[]> verifyReportByRun = awaitFuture(verifyReportFuture);
        Map<Long, MigFullVerifyRun> latestFullVerifyByBatch = awaitFuture(fullVerifyFuture);

        OverviewSummary summary = new OverviewSummary();
        summary.setTotalBatches(projects.size());
        summary.setTotalModules(moduleMetas.size());
        summary.setTotalRunCount(totalRunCount);
        summary.setServerTime(LocalDateTime.now());

        // [0] = total batches in module, [1] = completed batches in module
        Map<Long, int[]> moduleBatchCounts = new HashMap<Long, int[]>();
        Map<Long, Set<String>> moduleSrcTables = new HashMap<Long, Set<String>>();
        Map<Long, Set<String>> moduleTgtTables = new HashMap<Long, Set<String>>();

        List<BatchProgressItem> items = new ArrayList<BatchProgressItem>(projects.size());
        Set<String> globalSrcTables = new HashSet<String>();
        Set<String> globalTgtTables = new HashSet<String>();
        Set<String> distinctSrcSchemas = new LinkedHashSet<String>();
        Set<String> distinctTgtSchemas = new LinkedHashSet<String>();
        Map<String, Integer> srcArchFreq = new LinkedHashMap<String, Integer>();
        Map<String, Integer> tgtArchFreq = new LinkedHashMap<String, Integer>();
        Map<String, String[]> srcArchMeta = new HashMap<String, String[]>();
        Map<String, String[]> tgtArchMeta = new HashMap<String, String[]>();

        int totalJobsSum = 0;
        int totalEnabledJobsSum = 0;
        int completedJobsSum = 0;
        int totalFieldsSum = 0;
        int pendingReviewsSum = 0;
        int verifiedBatchesCnt = 0;
        int diffVerifyBatchesCnt = 0;
        long totalReadSum = 0L;
        long totalWriteSum = 0L;
        long totalDirtySum = 0L;
        long totalPendingDirtySum = 0L;
        double totalTpsSum = 0.0;
        int runningCnt = 0;
        int completedCnt = 0;
        int cleanCompletedCnt = 0;
        int dirtyCompletedCnt = 0;
        int blockedCnt = 0;
        int warningCnt = 0;
        int notStartedCnt = 0;

        for (MigProject p : projects) {
            BatchProgressItem item = new BatchProgressItem();
            item.setProjectId(p.getId());
            item.setProjectCode(p.getProjectCode());
            item.setProjectName(p.getName());
            item.setRemark(p.getRemark());
            item.setSourceSchema(p.getSourceSchema());
            item.setTargetSchema(p.getTargetSchema());
            item.setUpdatedAt(p.getUpdatedAt());
            item.setSortOrder(p.getSortOrder() != null ? p.getSortOrder() : 0);

            MigBusinessModule mod = p.getModuleId() != null ? moduleMap.get(p.getModuleId()) : null;
            if (mod != null) {
                item.setModuleId(mod.getId());
                item.setModuleCode(mod.getModuleCode());
                item.setModuleName(mod.getName());
                item.setModuleOwner(mod.getOwner());
                item.setModuleColorTone(mod.getColorTone());
                item.setModuleSortOrder(mod.getSortOrder() != null ? mod.getSortOrder() : 0);
            }

            MigDatasource srcDs = p.getSourceDsId() != null ? dsMap.get(p.getSourceDsId()) : null;
            MigDatasource tgtDs = p.getTargetDsId() != null ? dsMap.get(p.getTargetDsId()) : null;
            if (srcDs != null) {
                item.setSourceDsName(srcDs.getName());
                item.setSourceDbType(srcDs.getDbType());
                String normDb = srcDs.getDbType() != null ? srcDs.getDbType().trim().toUpperCase(Locale.ROOT) : "";
                String normSch = p.getSourceSchema() != null ? p.getSourceSchema().trim().toUpperCase(Locale.ROOT) : "";
                String sKey = normDb + "|" + normSch;
                srcArchFreq.put(sKey, srcArchFreq.getOrDefault(sKey, 0) + 1);
                if (!srcArchMeta.containsKey(sKey)) {
                    srcArchMeta.put(sKey, new String[]{
                            srcDs.getDbType() != null ? srcDs.getDbType().trim() : null,
                            p.getSourceSchema() != null ? p.getSourceSchema().trim() : null,
                            srcDs.getName()
                    });
                }
                distinctSrcSchemas.add(sKey);
            }
            if (tgtDs != null) {
                item.setTargetDsName(tgtDs.getName());
                item.setTargetDbType(tgtDs.getDbType());
                String normDb = tgtDs.getDbType() != null ? tgtDs.getDbType().trim().toUpperCase(Locale.ROOT) : "";
                String normSch = p.getTargetSchema() != null ? p.getTargetSchema().trim().toUpperCase(Locale.ROOT) : "";
                String tKey = normDb + "|" + normSch;
                tgtArchFreq.put(tKey, tgtArchFreq.getOrDefault(tKey, 0) + 1);
                if (!tgtArchMeta.containsKey(tKey)) {
                    tgtArchMeta.put(tKey, new String[]{
                            tgtDs.getDbType() != null ? tgtDs.getDbType().trim() : null,
                            p.getTargetSchema() != null ? p.getTargetSchema().trim() : null,
                            tgtDs.getName()
                    });
                }
                distinctTgtSchemas.add(tKey);
            }

            ProjectAssetSummary asset = assetByProject.get(p.getId());
            if (asset != null) {
                item.setMappedSourceTables(asset.sourceTables.size());
                item.setMappedTargetTables(asset.targetTables.size());
                item.setTotalFields(asset.totalFields);
                item.setPendingReviewFields(asset.pendingReviewFields);
                item.setPatterns(asset.patterns);
                item.setComplexityLevel(asset.complexityLevel);

                String srcDsPrefix = (p.getSourceDsId() != null ? p.getSourceDsId().longValue() : 0L) + ":";
                String tgtDsPrefix = (p.getTargetDsId() != null ? p.getTargetDsId().longValue() : 0L) + ":";
                Set<String> modSrcSet = mod != null
                        ? moduleSrcTables.computeIfAbsent(mod.getId(), k -> new HashSet<String>())
                        : null;
                Set<String> modTgtSet = mod != null
                        ? moduleTgtTables.computeIfAbsent(mod.getId(), k -> new HashSet<String>())
                        : null;
                for (String tbl : asset.sourceTables) {
                    String nsKey = srcDsPrefix + tbl;
                    globalSrcTables.add(nsKey);
                    if (modSrcSet != null) {
                        modSrcSet.add(nsKey);
                    }
                }
                for (String tbl : asset.targetTables) {
                    String nsKey = tgtDsPrefix + tbl;
                    globalTgtTables.add(nsKey);
                    if (modTgtSet != null) {
                        modTgtSet.add(nsKey);
                    }
                }
                totalFieldsSum += asset.totalFields;
                pendingReviewsSum += asset.pendingReviewFields;
            } else {
                item.setPatterns(Collections.<String>emptyList());
                item.setComplexityLevel("LOW");
            }

            int[] jCnts = jobCountsByProject.get(p.getId());
            int pTotalJobs = jCnts != null ? jCnts[0] : 0;
            int pEnabledJobs = jCnts != null ? jCnts[1] : 0;
            item.setTotalJobs(pTotalJobs);
            item.setEnabledJobs(pEnabledJobs);
            item.setRunCount(runCountByProject.containsKey(p.getId()) ? runCountByProject.get(p.getId()) : 0);

            totalJobsSum += pTotalJobs;
            totalEnabledJobsSum += pEnabledJobs;

            MigExecBatch latest = latestRunByProject.get(p.getId());
            if (latest == null) {
                item.setStatus("NOT_STARTED");
                item.setRunTotalJobs(pEnabledJobs);
                item.setRunFinishedJobs(0);
                item.setProgressPct(0);
                item.setReadRows(0L);
                item.setWriteRows(0L);
                item.setDirtyRows(0L);
                item.setPendingDirtyRows(0L);
                item.setCurrentTps(0.0);
                notStartedCnt++;
            } else {
                BatchOrchestrator.LiveBatchMetrics live = orchestrator != null ? orchestrator.getLiveMetrics(latest) : null;
                String status = (live != null && live.getStatus() != null && !live.getStatus().isEmpty())
                        ? live.getStatus()
                        : (latest.getStatus() != null ? latest.getStatus() : "PENDING");
                int latestTotal = latest.getTotalJobs() != null ? latest.getTotalJobs().intValue() : 0;
                int latestFinished = latest.getFinishedJobs() != null ? latest.getFinishedJobs().intValue() : 0;
                int liveTotal = (live != null && live.getTotalJobs() != null) ? live.getTotalJobs().intValue() : 0;
                int liveFinished = (live != null && live.getFinishedJobs() != null) ? live.getFinishedJobs().intValue() : 0;
                int runTotal = liveTotal > 0 ? liveTotal : latestTotal;
                int runFinished = (live != null && live.getFinishedJobs() != null)
                        ? Math.max(liveFinished, latestFinished)
                        : latestFinished;
                long readRows = (live != null && live.getTotalRead() != null)
                        ? live.getTotalRead().longValue()
                        : (latest.getTotalRead() != null ? latest.getTotalRead().longValue() : 0L);
                long writeRows = (live != null && live.getTotalWrite() != null)
                        ? live.getTotalWrite().longValue()
                        : (latest.getTotalWrite() != null ? latest.getTotalWrite().longValue() : 0L);
                long rawDirtyRows = (live != null && live.getTotalDirty() != null)
                        ? live.getTotalDirty().longValue()
                        : (latest.getTotalDirty() != null ? latest.getTotalDirty().longValue() : 0L);
                double tps = "RUNNING".equalsIgnoreCase(status) && live != null ? live.getCurrentTps() : 0.0;
                long pendingDirty = pendingDirtyByRun.containsKey(latest.getId()) ? pendingDirtyByRun.get(latest.getId()) : 0L;
                // Ensure cumulative dirtyRows is never less than current unfixed dirty records
                long dirtyRows = Math.max(rawDirtyRows, pendingDirty);

                int denom = runTotal > 0 ? runTotal : pEnabledJobs;
                int clampedFinished = denom > 0
                        ? Math.min(Math.max(0, runFinished), denom)
                        : Math.max(0, runFinished);

                int effectiveCompleted;
                if (pEnabledJobs <= 0) {
                    effectiveCompleted = 0;
                } else if ("SUCCESS".equalsIgnoreCase(status)) {
                    int completedForProject = runTotal > 0 ? runTotal : pEnabledJobs;
                    effectiveCompleted = Math.min(pEnabledJobs, Math.max(0, completedForProject));
                } else {
                    effectiveCompleted = Math.min(pEnabledJobs, Math.max(0, runFinished));
                }

                int pct;
                if ("SUCCESS".equalsIgnoreCase(status)) {
                    if (pEnabledJobs > 0 && runTotal > 0 && runTotal < pEnabledJobs) {
                        pct = computeProgressPct(effectiveCompleted, pEnabledJobs, false);
                    } else {
                        pct = 100;
                    }
                } else if (pEnabledJobs > 0) {
                    pct = computeProgressPct(effectiveCompleted, pEnabledJobs, false);
                } else if (denom > 0) {
                    pct = computeProgressPct(clampedFinished, denom, false);
                } else {
                    pct = 0;
                }

                item.setStatus(status);
                item.setLatestRunId(latest.getId());
                item.setLatestRunNo(latest.getBatchNo());
                item.setLatestTriggerType(latest.getTriggerType());
                item.setLatestStartTime(latest.getStartTime() != null ? latest.getStartTime() : latest.getCreatedAt());
                item.setLatestEndTime(latest.getEndTime());
                item.setRunTotalJobs(denom);
                item.setRunFinishedJobs(clampedFinished);
                item.setProgressPct(pct);
                item.setReadRows(readRows);
                item.setWriteRows(writeRows);
                item.setDirtyRows(dirtyRows);
                item.setPendingDirtyRows(pendingDirty);
                item.setCurrentTps(tps);

                completedJobsSum += effectiveCompleted;
                totalReadSum += readRows;
                totalWriteSum += writeRows;
                totalDirtySum += dirtyRows;
                totalPendingDirtySum += pendingDirty;
                totalTpsSum += tps;

                boolean isRunning = "RUNNING".equalsIgnoreCase(status) || "PENDING".equalsIgnoreCase(status);
                boolean isSuccess = "SUCCESS".equalsIgnoreCase(status);
                boolean isCancelled = "CANCELLED".equalsIgnoreCase(status);
                boolean isWarningStatus = "PARTIAL_FAIL".equalsIgnoreCase(status)
                        || "FAILED".equalsIgnoreCase(status)
                        || "FUSED".equalsIgnoreCase(status)
                        || "PAUSED".equalsIgnoreCase(status);

                if (isRunning) {
                    runningCnt++;
                } else if (isSuccess) {
                    completedCnt++;
                    if (pendingDirty > 0L) {
                        dirtyCompletedCnt++;
                    } else {
                        cleanCompletedCnt++;
                    }
                } else if (isCancelled) {
                    notStartedCnt++;
                } else {
                    isWarningStatus = true;
                    blockedCnt++;
                }
                if (isWarningStatus || pendingDirty > 0L) {
                    warningCnt++;
                }
            }

            // Compute real verification status for this batch using live status & batch-scoped terminal full verify
            MigFullVerifyRun latestFullVerify = (latest != null && latest.getId() != null)
                    ? latestFullVerifyByBatch.get(latest.getId())
                    : null;
            String verifyStatus = resolveBatchVerifyStatus(latest, item.getStatus(), verifyReportByRun, latestFullVerify);
            item.setVerifyStatus(verifyStatus);
            if ("PASSED".equals(verifyStatus)) {
                verifiedBatchesCnt++;
            } else if ("DIFF".equals(verifyStatus)) {
                diffVerifyBatchesCnt++;
            }
            if (mod != null) {
                int[] mc = moduleBatchCounts.get(mod.getId());
                if (mc == null) {
                    mc = new int[]{0, 0};
                    moduleBatchCounts.put(mod.getId(), mc);
                }
                mc[0]++;
                if ("SUCCESS".equalsIgnoreCase(item.getStatus())) {
                    mc[1]++;
                }
            }
            items.add(item);
        }

        int completedModulesCnt = 0;
        for (OverviewModuleMeta meta : moduleMetas) {
            int[] mc = moduleBatchCounts.get(meta.getId());
            if (mc != null && mc[0] > 0 && mc[1] == mc[0]) {
                completedModulesCnt++;
            }
            Set<String> modSrc = moduleSrcTables.get(meta.getId());
            Set<String> modTgt = moduleTgtTables.get(meta.getId());
            meta.setMappedSourceTables(modSrc != null ? modSrc.size() : 0);
            meta.setMappedTargetTables(modTgt != null ? modTgt.size() : 0);
        }
        summary.setCompletedModules(completedModulesCnt);

        // Priority sort: RUNNING -> FAILED/PARTIAL_FAIL/FUSED/PAUSED -> SUCCESS -> CANCELLED/NOT_STARTED
        Collections.sort(items, new Comparator<BatchProgressItem>() {
            @Override
            public int compare(BatchProgressItem a, BatchProgressItem b) {
                int pa = statusPriority(a.getStatus());
                int pb = statusPriority(b.getStatus());
                if (pa != pb) {
                    return Integer.compare(pa, pb);
                }
                LocalDateTime ta = a.getLatestStartTime() != null ? a.getLatestStartTime() : a.getUpdatedAt();
                LocalDateTime tb = b.getLatestStartTime() != null ? b.getLatestStartTime() : b.getUpdatedAt();
                if (ta == null && tb == null) return 0;
                if (ta == null) return 1;
                if (tb == null) return -1;
                return tb.compareTo(ta);
            }
        });

        summary.setRunningBatches(runningCnt);
        summary.setCompletedBatches(completedCnt);
        summary.setCleanCompletedBatches(cleanCompletedCnt);
        summary.setDirtyCompletedBatches(dirtyCompletedCnt);
        summary.setBlockedBatches(blockedCnt);
        summary.setWarningBatches(warningCnt);
        summary.setNotStartedBatches(notStartedCnt);
        summary.setTotalJobs(totalJobsSum);
        summary.setTotalEnabledJobs(totalEnabledJobsSum);
        int boundedCompletedJobs = totalEnabledJobsSum > 0
                ? Math.min(completedJobsSum, totalEnabledJobsSum)
                : 0;
        summary.setCompletedJobs(boundedCompletedJobs);
        summary.setTotalMappedSourceTables(globalSrcTables.size());
        summary.setTotalMappedTargetTables(globalTgtTables.size());
        summary.setTotalFieldMappings(totalFieldsSum);
        summary.setPendingReviewFields(pendingReviewsSum);
        summary.setVerifiedBatches(verifiedBatchesCnt);
        summary.setDiffVerifyBatches(diffVerifyBatchesCnt);
        summary.setDistinctSourceSchemaCount(distinctSrcSchemas.size());
        summary.setDistinctTargetSchemaCount(distinctTgtSchemas.size());
        String[] topSrc = pickMostFrequentArch(srcArchFreq, srcArchMeta);
        if (topSrc != null) {
            summary.setPrimarySourceDbType(topSrc[0]);
            summary.setPrimarySourceSchema(topSrc[1]);
            summary.setPrimarySourceDsName(topSrc[2]);
        }
        String[] topTgt = pickMostFrequentArch(tgtArchFreq, tgtArchMeta);
        if (topTgt != null) {
            summary.setPrimaryTargetDbType(topTgt[0]);
            summary.setPrimaryTargetSchema(topTgt[1]);
            summary.setPrimaryTargetDsName(topTgt[2]);
        }
        int overallPct = 0;
        if (totalEnabledJobsSum > 0) {
            overallPct = computeProgressPct(boundedCompletedJobs, totalEnabledJobsSum, true);
        } else if (projects.size() > 0) {
            overallPct = computeProgressPct(completedCnt, projects.size(), true);
        }
        summary.setOverallProgressPct(overallPct);
        summary.setTotalReadRows(totalReadSum);
        summary.setTotalWriteRows(totalWriteSum);
        summary.setTotalDirtyRows(totalDirtySum);
        summary.setTotalPendingDirtyRows(totalPendingDirtySum);
        summary.setTotalCurrentTps(totalTpsSum);
        summary.setHasRunning(runningCnt > 0);

        OverviewProgressPayload payload = new OverviewProgressPayload();
        payload.setSummary(summary);
        payload.setModules(moduleMetas);
        payload.setItems(items);
        return payload;
    }

    private static OverviewProgressPayload buildEmptyPayload(List<OverviewModuleMeta> moduleMetas) {
        OverviewSummary summary = new OverviewSummary();
        summary.setTotalModules(moduleMetas != null ? moduleMetas.size() : 0);
        summary.setCompletedModules(0);
        summary.setServerTime(LocalDateTime.now());
        OverviewProgressPayload payload = new OverviewProgressPayload();
        payload.setSummary(summary);
        payload.setModules(moduleMetas != null ? moduleMetas : Collections.<OverviewModuleMeta>emptyList());
        payload.setItems(Collections.<BatchProgressItem>emptyList());
        return payload;
    }

    private static boolean shouldPreferRun(MigExecBatch candidate, MigExecBatch current) {
        int candRank = pinStatusRank(candidate.getStatus());
        int curRank = pinStatusRank(current.getStatus());
        if (candRank != curRank) {
            return candRank < curRank;
        }
        long candId = candidate.getId() != null ? candidate.getId().longValue() : 0L;
        long curId = current.getId() != null ? current.getId().longValue() : 0L;
        return candId > curId;
    }

    private static int pinStatusRank(String status) {
        if ("RUNNING".equalsIgnoreCase(status)) return 0;
        if ("PENDING".equalsIgnoreCase(status)) return 1;
        return 2;
    }

    private static String buildStoreKey(MetaStoreConfig ms) {
        if (ms == null) {
            return "H2|";
        }
        String url = ms.getJdbcUrl() != null ? ms.getJdbcUrl() : "";
        String schema = ms.getSchema() != null ? ms.getSchema() : "";
        return url + "|" + schema;
    }

    static int computeProgressPct(int done, int total, boolean allowHundred) {
        if (total <= 0) {
            return allowHundred ? 100 : 0;
        }
        int clampedDone = Math.max(0, Math.min(done, total));
        int rounded = (int) Math.round(clampedDone * 100.0 / total);
        if (clampedDone < total || !allowHundred) {
            return Math.min(99, rounded);
        }
        return Math.min(100, rounded);
    }

    static String normalizeTimestampFingerprint(Object val) {
        if (val == null) {
            return "";
        }
        if (val instanceof Timestamp) {
            return String.valueOf(((Timestamp) val).getTime());
        }
        if (val instanceof Date) {
            return String.valueOf(((Date) val).getTime());
        }
        if (val instanceof LocalDateTime) {
            return String.valueOf(((LocalDateTime) val).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli());
        }
        if (val instanceof OffsetDateTime) {
            return String.valueOf(((OffsetDateTime) val).toInstant().toEpochMilli());
        }
        if (val instanceof Instant) {
            return String.valueOf(((Instant) val).toEpochMilli());
        }
        try {
            java.lang.reflect.Method m = val.getClass().getMethod("timestampValue");
            Object ts = m.invoke(val);
            if (ts instanceof Timestamp) {
                return String.valueOf(((Timestamp) ts).getTime());
            }
        } catch (Exception ignored) {
        }
        return String.valueOf(val).trim();
    }

    private Map<Long, ProjectAssetSummary> resolveProjectAssetSummaries(
            String storeKey,
            List<MigProject> projects,
            Set<Long> activeProjectIdSet,
            Map<Long, String> fingerprintByProject,
            long startEpoch) {
        String keyPrefix = storeKey + "|";
        assetSummaryCache.entrySet().removeIf(entry -> {
            String k = entry.getKey();
            ProjectAssetSummary v = entry.getValue();
            return k == null || !k.startsWith(keyPrefix)
                    || v == null || v.projectId == null
                    || !activeProjectIdSet.contains(v.projectId);
        });

        Map<Long, ProjectAssetSummary> out = new HashMap<Long, ProjectAssetSummary>(projects.size() * 2);
        Map<Long, MigProject> projById = new HashMap<Long, MigProject>(projects.size() * 2);
        Map<Long, String> fullFingerprintByProject = new HashMap<Long, String>(projects.size() * 2);
        List<Long> dirtyProjectIds = new ArrayList<Long>();

        for (MigProject p : projects) {
            if (p == null || p.getId() == null) continue;
            projById.put(p.getId(), p);
            String jobFp = fingerprintByProject.get(p.getId());
            String cacheKey = keyPrefix + p.getId();
            if (jobFp == null) {
                assetSummaryCache.remove(cacheKey);
                out.put(p.getId(), ProjectAssetSummary.EMPTY);
                continue;
            }
            String fullFp = jobFp
                    + "|sDs=" + (p.getSourceDsId() != null ? p.getSourceDsId() : "")
                    + "|sSch=" + (p.getSourceSchema() != null ? p.getSourceSchema().trim().toLowerCase(Locale.ROOT) : "")
                    + "|tDs=" + (p.getTargetDsId() != null ? p.getTargetDsId() : "")
                    + "|tSch=" + (p.getTargetSchema() != null ? p.getTargetSchema().trim().toLowerCase(Locale.ROOT) : "");
            fullFingerprintByProject.put(p.getId(), fullFp);
            ProjectAssetSummary cached = assetSummaryCache.get(cacheKey);
            if (cached != null && fullFp.equals(cached.fingerprint)) {
                out.put(p.getId(), cached);
            } else {
                dirtyProjectIds.add(p.getId());
            }
        }

        if (!dirtyProjectIds.isEmpty()) {
            Map<Long, List<MigMappingJob>> jobsByProj = new HashMap<Long, List<MigMappingJob>>();
            for (int i = 0; i < dirtyProjectIds.size(); i += IN_CLAUSE_CHUNK_SIZE) {
                List<Long> chunk = dirtyProjectIds.subList(i, Math.min(dirtyProjectIds.size(), i + IN_CLAUSE_CHUNK_SIZE));
                List<MigMappingJob> rows = jobMapper.selectList(
                        new LambdaQueryWrapper<MigMappingJob>()
                                .select(MigMappingJob::getId, MigMappingJob::getProjectId,
                                        MigMappingJob::getMappingType, MigMappingJob::getEnabled,
                                        MigMappingJob::getDslJson, MigMappingJob::getDependsOnJson)
                                .in(MigMappingJob::getProjectId, chunk)
                                .eq(MigMappingJob::getEnabled, 1));
                if (rows != null) {
                    for (MigMappingJob job : rows) {
                        if (job == null || job.getProjectId() == null) continue;
                        jobsByProj.computeIfAbsent(job.getProjectId(), k -> new ArrayList<MigMappingJob>()).add(job);
                    }
                }
            }
            for (Long pid : dirtyProjectIds) {
                String fullFp = fullFingerprintByProject.get(pid);
                MigProject p = projById.get(pid);
                List<MigMappingJob> jobs = jobsByProj.getOrDefault(pid, Collections.<MigMappingJob>emptyList());
                ProjectAssetSummary computed = computeProjectAssetSummary(pid, fullFp, p, jobs);
                if (cacheEpoch.get() == startEpoch) {
                    assetSummaryCache.put(keyPrefix + pid, computed);
                }
                out.put(pid, computed);
            }
        }
        return out;
    }

    private ProjectAssetSummary computeProjectAssetSummary(Long projectId, String fp, MigProject project, List<MigMappingJob> jobs) {
        if (jobs == null || jobs.isEmpty()) {
            return new ProjectAssetSummary(projectId, fp, Collections.<String>emptySet(), Collections.<String>emptySet(),
                    0, 0, Collections.<String>emptyList(), "LOW");
        }
        Set<String> srcTables = new LinkedHashSet<String>();
        Set<String> tgtTables = new LinkedHashSet<String>();
        LinkedHashSet<String> patternSet = new LinkedHashSet<String>();
        int totalFields = 0;
        int pendingReviews = 0;
        String defSrcSchema = project != null ? cleanSqlIdent(project.getSourceSchema()) : "";
        String defTgtSchema = project != null ? cleanSqlIdent(project.getTargetSchema()) : "";

        for (MigMappingJob job : jobs) {
            if (job == null || !Integer.valueOf(1).equals(job.getEnabled())) {
                continue;
            }
            String mt = job.getMappingType() != null ? job.getMappingType().trim().toUpperCase(Locale.ROOT) : "";
            boolean jobIsOneToOne = "ONE_TO_ONE".equals(mt) || "1:1".equals(mt);
            boolean jobIsNToOne = "N_TO_ONE".equals(mt) || "N:1".equals(mt);
            boolean jobIsOneToN = "ONE_TO_N".equals(mt) || "1:N".equals(mt);
            boolean jobIsMn = "M_TO_N".equals(mt) || "M:N".equals(mt);
            if (jobIsOneToOne) patternSet.add("1:1");
            else if (jobIsNToOne) patternSet.add("N:1");
            else if (jobIsOneToN) patternSet.add("1:N");
            else if (jobIsMn) patternSet.add("M:N");

            if (hasNonEmptyDependsOn(job.getDependsOnJson())) {
                patternSet.add("DAG");
            }

            if (job.getDslJson() == null || job.getDslJson().trim().isEmpty() || objectMapper == null) {
                continue;
            }
            try {
                MappingJobDsl dsl = objectMapper.readValue(job.getDslJson(), MappingJobDsl.class);
                if (dsl == null) continue;
                if (dsl.getDependsOn() != null) {
                    for (String dep : dsl.getDependsOn()) {
                        if (dep != null && !dep.trim().isEmpty()) {
                            patternSet.add("DAG");
                            break;
                        }
                    }
                }
                MappingJobDsl.SourceSpec src = dsl.getSource();
                if (src != null) {
                    String sMode = src.getMode() != null ? src.getMode().trim().toUpperCase(Locale.ROOT) : "SINGLE";
                    if ("CUSTOM_SQL".equals(sMode)) {
                        patternSet.add("SQL");
                        extractSqlSourceTables(src.getCustomSql(), defSrcSchema, srcTables);
                    } else if ("UNION".equals(sMode)) {
                        if (!jobIsMn && !jobIsOneToN) {
                            patternSet.add("N:1");
                        }
                        if (src.getUnionSources() != null) {
                            for (MappingJobDsl.UnionSourceSpec u : src.getUnionSources()) {
                                if (u != null) addQualifiedTable(srcTables, u.getSchema(), u.getTable(), defSrcSchema);
                            }
                        }
                    } else {
                        if (src.getBaseTable() != null) {
                            addQualifiedTable(srcTables, src.getBaseTable().getSchema(), src.getBaseTable().getTable(), defSrcSchema);
                        }
                        if ("JOIN".equals(sMode) && src.getJoins() != null && !src.getJoins().isEmpty()) {
                            if (!jobIsMn && !jobIsOneToN) {
                                patternSet.add("N:1");
                            }
                            for (MappingJobDsl.JoinSpec j : src.getJoins()) {
                                if (j != null) addQualifiedTable(srcTables, j.getSchema(), j.getTable(), defSrcSchema);
                            }
                        }
                    }
                }
                if (dsl.getTargets() != null) {
                    if (dsl.getTargets().size() > 1 && !jobIsMn) {
                        patternSet.add("1:N");
                    }
                    for (MappingJobDsl.TargetTableSpec ts : dsl.getTargets()) {
                        if (ts == null) continue;
                        addQualifiedTable(tgtTables, ts.getSchema(), ts.getTable(), defTgtSchema);
                        if (ts.getRowExplode() != null && ts.getRowExplode().isEnabled()) {
                            if (!jobIsMn) patternSet.add("1:N");
                        }
                        if (ts.getFieldMappings() != null) {
                            for (MappingJobDsl.FieldMappingSpec fm : ts.getFieldMappings()) {
                                if (fm == null) continue;
                                if (MappingJobDsl.hasTargetCol(fm)) {
                                    totalFields++;
                                }
                                String rs = fm.getReviewStatus();
                                if (rs != null) {
                                    String rsu = rs.trim().toUpperCase(Locale.ROOT);
                                    if ("PENDING".equals(rsu) || "AI_DRAFT".equals(rsu)) {
                                        pendingReviews++;
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (Exception ignored) {
            }
        }

        List<String> patterns = new ArrayList<String>(patternSet);
        String complexity = "LOW";
        if (patternSet.contains("M:N") || patternSet.contains("1:N") || patternSet.contains("DAG")) {
            complexity = "HIGH";
        } else if (patternSet.contains("N:1") || patternSet.contains("SQL")) {
            complexity = "MEDIUM";
        }
        return new ProjectAssetSummary(projectId, fp,
                Collections.unmodifiableSet(srcTables),
                Collections.unmodifiableSet(tgtTables),
                totalFields,
                pendingReviews,
                Collections.unmodifiableList(patterns),
                complexity);
    }

    boolean hasNonEmptyDependsOn(String depJson) {
        if (depJson == null) {
            return false;
        }
        String trimmed = depJson.trim();
        if (trimmed.isEmpty() || "[]".equals(trimmed) || "null".equalsIgnoreCase(trimmed)) {
            return false;
        }
        if (objectMapper == null) {
            return false;
        }
        try {
            JsonNode node = objectMapper.readTree(trimmed);
            if (node == null || !node.isArray() || node.size() == 0) {
                return false;
            }
            for (JsonNode elem : node) {
                if (elem != null && !elem.isNull()) {
                    String val = elem.isTextual() ? elem.asText() : elem.toString();
                    if (val != null && !val.trim().isEmpty()) {
                        return true;
                    }
                }
            }
            return false;
        } catch (Exception ignored) {
            return false;
        }
    }

    private static String cleanSqlIdent(String raw) {
        if (raw == null) {
            return "";
        }
        return raw.trim()
                .replace("\"", "")
                .replace("`", "")
                .replace("[", "")
                .replace("]", "")
                .trim()
                .toLowerCase(Locale.ROOT);
    }

    static void addQualifiedTable(Set<String> set, String schema, String table, String fallbackSchema) {
        String cleanTbl = cleanSqlIdent(table);
        if (cleanTbl.isEmpty() || "dual".equals(cleanTbl)) return;
        if (cleanTbl.contains(".")) {
            String[] parts = cleanTbl.split("\\.");
            StringBuilder sb = new StringBuilder();
            for (String part : parts) {
                String p = part.trim();
                if (!p.isEmpty()) {
                    if (sb.length() > 0) sb.append('.');
                    sb.append(p);
                }
            }
            String normalized = sb.toString();
            if (!normalized.isEmpty() && !"dual".equals(normalized)) {
                set.add(normalized);
            }
            return;
        }
        String sch = cleanSqlIdent(schema);
        if (sch.isEmpty()) {
            sch = cleanSqlIdent(fallbackSchema);
        }
        set.add(!sch.isEmpty() ? (sch + "." + cleanTbl) : cleanTbl);
    }

    static String stripSqlCommentsAndStrings(String sql) {
        StringBuilder sb = new StringBuilder(sql.length());
        int len = sql.length();
        int i = 0;
        while (i < len) {
            char c = sql.charAt(i);
            if (c == '-' && i + 1 < len && sql.charAt(i + 1) == '-') {
                sb.append(' ');
                i += 2;
                while (i < len && sql.charAt(i) != '\n' && sql.charAt(i) != '\r') {
                    i++;
                }
                continue;
            }
            if (c == '/' && i + 1 < len && sql.charAt(i + 1) == '*') {
                sb.append(' ');
                i += 2;
                while (i + 1 < len && !(sql.charAt(i) == '*' && sql.charAt(i + 1) == '/')) {
                    i++;
                }
                i = (i + 1 < len) ? i + 2 : len;
                continue;
            }
            if (c == '\'') {
                sb.append(" '' ");
                i++;
                while (i < len) {
                    if (sql.charAt(i) == '\'') {
                        if (i + 1 < len && sql.charAt(i + 1) == '\'') {
                            i += 2;
                            continue;
                        }
                        i++;
                        break;
                    }
                    i++;
                }
                continue;
            }
            sb.append(c);
            i++;
        }
        return sb.toString();
    }

    private static String stripExtractAndTrimFromKeywords(String sanitizedSql) {
        Matcher m = EXTRACT_OR_TRIM_PATTERN.matcher(sanitizedSql);
        if (!m.find()) {
            return sanitizedSql;
        }
        char[] chars = sanitizedSql.toCharArray();
        int len = chars.length;
        m.reset();
        while (m.find()) {
            int openParen = m.end() - 1;
            int depth = 1;
            int i = openParen + 1;
            while (i < len && depth > 0) {
                char c = chars[i];
                if (c == '(') {
                    depth++;
                    i++;
                } else if (c == ')') {
                    depth--;
                    i++;
                } else if (depth == 1 && i + 4 <= len
                        && (chars[i] == 'f' || chars[i] == 'F')
                        && (chars[i + 1] == 'r' || chars[i + 1] == 'R')
                        && (chars[i + 2] == 'o' || chars[i + 2] == 'O')
                        && (chars[i + 3] == 'm' || chars[i + 3] == 'M')) {
                    boolean prevBoundary = (i == 0) || !(Character.isLetterOrDigit(chars[i - 1]) || chars[i - 1] == '_');
                    boolean nextBoundary = (i + 4 == len) || !(Character.isLetterOrDigit(chars[i + 4]) || chars[i + 4] == '_');
                    if (prevBoundary && nextBoundary) {
                        chars[i] = ' ';
                        chars[i + 1] = ' ';
                        chars[i + 2] = ' ';
                        chars[i + 3] = ' ';
                        i += 4;
                        continue;
                    }
                    i++;
                } else {
                    i++;
                }
            }
        }
        return new String(chars);
    }

    static void extractSqlSourceTables(String sql, String fallbackSchema, Set<String> out) {
        if (sql == null || sql.trim().isEmpty()) return;
        String cleaned = stripExtractAndTrimFromKeywords(stripSqlCommentsAndStrings(sql));
        Set<String> ctes = new HashSet<String>();
        Matcher cm = CTE_ALIAS_PATTERN.matcher(cleaned);
        while (cm.find()) {
            String alias = cleanSqlIdent(cm.group(1));
            if (!alias.isEmpty()) {
                ctes.add(alias);
            }
        }
        Matcher m = SQL_TABLE_REF_PATTERN.matcher(cleaned);
        while (m.find()) {
            String raw = cleanSqlIdent(m.group(1));
            if (raw.isEmpty() || raw.startsWith("(")) continue;
            if ("dual".equals(raw) || "lateral".equals(raw) || "unnest".equals(raw) || "values".equals(raw)) continue;
            if (!raw.contains(".") && ctes.contains(raw)) continue;
            addQualifiedTable(out, fallbackSchema, raw, fallbackSchema);
        }
    }

    static String resolveBatchVerifyStatus(MigExecBatch latestRun,
                                           String liveStatus,
                                           Map<Long, int[]> verifyReportByRun,
                                           MigFullVerifyRun latestFullVerify) {
        if (latestRun == null || latestRun.getId() == null) {
            return "UNVERIFIED";
        }
        String runStatus = (liveStatus != null && !liveStatus.trim().isEmpty())
                ? liveStatus
                : latestRun.getStatus();
        if (!"SUCCESS".equalsIgnoreCase(runStatus) && !"PARTIAL_FAIL".equalsIgnoreCase(runStatus)) {
            return "UNVERIFIED";
        }
        if (latestFullVerify != null && latestRun.getId().equals(latestFullVerify.getBatchId())) {
            String st = latestFullVerify.getStatus() != null ? latestFullVerify.getStatus().trim().toUpperCase(Locale.ROOT) : "";
            if ("SUCCESS".equals(st) || "COMPLETED".equals(st) || "PASSED".equals(st)) {
                long diffRows = latestFullVerify.getDiffRows() != null ? latestFullVerify.getDiffRows() : 0L;
                int tDiff = latestFullVerify.getTableDiff() != null ? latestFullVerify.getTableDiff() : 0;
                int tFail = latestFullVerify.getTableFailed() != null ? latestFullVerify.getTableFailed() : 0;
                return (diffRows == 0L && tDiff == 0 && tFail == 0) ? "PASSED" : "DIFF";
            }
            if ("DIFF".equals(st) || "FAILED".equals(st)) {
                return "DIFF";
            }
        }
        int[] vr = verifyReportByRun != null ? verifyReportByRun.get(latestRun.getId()) : null;
        if (vr != null && vr[0] > 0) {
            return vr[1] >= vr[0] ? "PASSED" : "DIFF";
        }
        return "UNVERIFIED";
    }

    private static String[] pickMostFrequentArch(Map<String, Integer> freq, Map<String, String[]> meta) {
        String bestKey = null;
        int bestCnt = -1;
        for (Map.Entry<String, Integer> e : freq.entrySet()) {
            if (e.getValue() > bestCnt) {
                bestCnt = e.getValue();
                bestKey = e.getKey();
            }
        }
        return bestKey != null ? meta.get(bestKey) : null;
    }

    private static final class ProjectAssetSummary {
        static final ProjectAssetSummary EMPTY = new ProjectAssetSummary(
                null, "", Collections.<String>emptySet(), Collections.<String>emptySet(),
                0, 0, Collections.<String>emptyList(), "LOW");
        final Long projectId;
        final String fingerprint;
        final Set<String> sourceTables;
        final Set<String> targetTables;
        final int totalFields;
        final int pendingReviewFields;
        final List<String> patterns;
        final String complexityLevel;

        ProjectAssetSummary(Long projectId, String fingerprint, Set<String> sourceTables, Set<String> targetTables,
                            int totalFields, int pendingReviewFields, List<String> patterns, String complexityLevel) {
            this.projectId = projectId;
            this.fingerprint = fingerprint;
            this.sourceTables = sourceTables;
            this.targetTables = targetTables;
            this.totalFields = totalFields;
            this.pendingReviewFields = pendingReviewFields;
            this.patterns = patterns;
            this.complexityLevel = complexityLevel;
        }
    }

    private static final class OverviewCacheSnapshot {
        final OverviewProgressPayload payload;
        final String storeKey;
        final long expiresAtMs;
        final long epoch;

        OverviewCacheSnapshot(OverviewProgressPayload payload, String storeKey, long expiresAtMs, long epoch) {
            this.payload = payload;
            this.storeKey = storeKey;
            this.expiresAtMs = expiresAtMs;
            this.epoch = epoch;
        }
    }

    private static int statusPriority(String status) {
        if (status == null) return 4;
        String s = status.toUpperCase();
        if ("RUNNING".equals(s) || "PENDING".equals(s)) return 0;
        if ("FAILED".equals(s) || "FUSED".equals(s) || "PARTIAL_FAIL".equals(s) || "PAUSED".equals(s)) return 1;
        if ("SUCCESS".equals(s)) return 2;
        return 3;
    }

    private static Object getIgnoreCase(Map<String, Object> map, String key) {
        if (map == null || key == null) return null;
        if (map.containsKey(key)) return map.get(key);
        for (Map.Entry<String, Object> e : map.entrySet()) {
            if (e.getKey() != null && e.getKey().equalsIgnoreCase(key)) {
                return e.getValue();
            }
        }
        return null;
    }

    private static Long toLong(Object val) {
        if (val == null) return null;
        if (val instanceof Number) return ((Number) val).longValue();
        try {
            return Long.parseLong(String.valueOf(val).trim());
        } catch (Exception ignored) {
            return null;
        }
    }

    private static long toLongPrimitive(Object val) {
        Long l = toLong(val);
        return l != null ? l.longValue() : 0L;
    }

    @Data
    public static class OverviewProgressPayload {
        private OverviewSummary summary;
        private List<OverviewModuleMeta> modules;
        private List<BatchProgressItem> items;
    }

    @Data
    public static class OverviewModuleMeta {
        @JsonSerialize(using = ToStringSerializer.class)
        private Long id;
        private String moduleCode;
        private String name;
        private String owner;
        private String colorTone;
        private Integer sortOrder;
        private String remark;
        private int mappedSourceTables;
        private int mappedTargetTables;
    }

    @Data
    public static class OverviewSummary {
        private int totalModules;
        private int completedModules;
        private int totalBatches;
        private int runningBatches;
        private int completedBatches;
        private int cleanCompletedBatches;
        private int dirtyCompletedBatches;
        private int blockedBatches;
        private int warningBatches;
        private int notStartedBatches;
        private int totalJobs;
        private int totalEnabledJobs;
        private int completedJobs;
        private int overallProgressPct;
        private int totalMappedSourceTables;
        private int totalMappedTargetTables;
        private int totalFieldMappings;
        private int pendingReviewFields;
        private int verifiedBatches;
        private int diffVerifyBatches;
        private String primarySourceDbType;
        private String primarySourceSchema;
        private String primarySourceDsName;
        private String primaryTargetDbType;
        private String primaryTargetSchema;
        private String primaryTargetDsName;
        private int distinctSourceSchemaCount;
        private int distinctTargetSchemaCount;
        private long totalReadRows;
        private long totalWriteRows;
        private long totalDirtyRows;
        private long totalPendingDirtyRows;
        private double totalCurrentTps;
        private int totalRunCount;
        private boolean hasRunning;
        private LocalDateTime serverTime;
    }

    @Data
    public static class BatchProgressItem {
        @JsonSerialize(using = ToStringSerializer.class)
        private Long projectId;
        private String projectCode;
        private String projectName;
        @JsonSerialize(using = ToStringSerializer.class)
        private Long moduleId;
        private String moduleCode;
        private String moduleName;
        private String moduleOwner;
        private String moduleColorTone;
        private Integer moduleSortOrder;
        private Integer sortOrder;
        private String remark;
        private String sourceDsName;
        private String sourceDbType;
        private String sourceSchema;
        private String targetDsName;
        private String targetDbType;
        private String targetSchema;
        private int totalJobs;
        private int enabledJobs;
        private int mappedSourceTables;
        private int mappedTargetTables;
        private int totalFields;
        private int pendingReviewFields;
        private List<String> patterns;
        private String complexityLevel;
        private String verifyStatus;
        private int runCount;
        private String status;
        @JsonSerialize(using = ToStringSerializer.class)
        private Long latestRunId;
        private String latestRunNo;
        private String latestTriggerType;
        private LocalDateTime latestStartTime;
        private LocalDateTime latestEndTime;
        private int runTotalJobs;
        private int runFinishedJobs;
        private int progressPct;
        private long readRows;
        private long writeRows;
        private long dirtyRows;
        private long pendingDirtyRows;
        private double currentTps;
        private LocalDateTime updatedAt;
    }
}
