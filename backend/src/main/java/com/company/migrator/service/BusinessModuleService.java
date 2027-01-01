package com.company.migrator.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.company.migrator.common.BizException;
import com.company.migrator.common.ErrorCode;
import com.company.migrator.config.HotSwappableControlDataSource;
import com.company.migrator.config.MetaStoreConfig;
import com.company.migrator.controller.OverviewController;
import com.company.migrator.engine.BatchOrchestrator;
import com.company.migrator.entity.MigBusinessModule;
import com.company.migrator.entity.MigDatasource;
import com.company.migrator.entity.MigDirtyRecord;
import com.company.migrator.entity.MigExecBatch;
import com.company.migrator.entity.MigMappingJob;
import com.company.migrator.entity.MigProject;
import com.company.migrator.mapper.MigBusinessModuleMapper;
import com.company.migrator.mapper.MigDatasourceMapper;
import com.company.migrator.mapper.MigDirtyRecordMapper;
import com.company.migrator.mapper.MigExecBatchMapper;
import com.company.migrator.mapper.MigMappingJobMapper;
import com.company.migrator.mapper.MigProjectMapper;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import lombok.Data;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Service
public class BusinessModuleService {
    private static final Logger log = LoggerFactory.getLogger(BusinessModuleService.class);
    private static final long CACHE_TTL_RUNNING_MS = 2_000L;
    private static final long CACHE_TTL_IDLE_MS = 15_000L;
    private static final int IN_CLAUSE_CHUNK_SIZE = 500;
    private static final List<String> ACTIVE_RUN_STATUSES = Collections.unmodifiableList(
            Arrays.asList("RUNNING", "PENDING"));

    private final MigBusinessModuleMapper moduleMapper;
    private final MigProjectMapper projectMapper;
    private final MigDatasourceMapper datasourceMapper;
    private final MigMappingJobMapper jobMapper;
    private final MigExecBatchMapper batchMapper;
    private final MigDirtyRecordMapper dirtyMapper;
    private final ObjectProvider<BatchOrchestrator> orchestratorProvider;
    private final ObjectProvider<OverviewController> overviewControllerProvider;
    private final ObjectProvider<MetaBackupService> metaBackupServiceProvider;

    @Autowired(required = false)
    private HotSwappableControlDataSource controlDs;

    @Autowired(required = false)
    @Qualifier("controlPlaneIoExecutor")
    private ExecutorService sharedIoExecutor;

    private final Object summaryCacheLock = new Object();
    private final AtomicLong cacheEpoch = new AtomicLong(0L);
    private volatile ModuleSummaryCacheSnapshot cachedSummary;

    private static final class ModuleSummaryCacheSnapshot {
        final BusinessModuleSummaryVo payload;
        final String storeKey;
        final long expiresAtMs;
        final long epoch;

        ModuleSummaryCacheSnapshot(BusinessModuleSummaryVo payload, String storeKey, long expiresAtMs, long epoch) {
            this.payload = payload;
            this.storeKey = storeKey;
            this.expiresAtMs = expiresAtMs;
            this.epoch = epoch;
        }
    }

    public BusinessModuleService(MigBusinessModuleMapper moduleMapper,
                                 MigProjectMapper projectMapper,
                                 MigDatasourceMapper datasourceMapper,
                                 MigMappingJobMapper jobMapper,
                                 MigExecBatchMapper batchMapper,
                                 MigDirtyRecordMapper dirtyMapper,
                                 ObjectProvider<BatchOrchestrator> orchestratorProvider,
                                 ObjectProvider<OverviewController> overviewControllerProvider,
                                 ObjectProvider<MetaBackupService> metaBackupServiceProvider) {
        this.moduleMapper = moduleMapper;
        this.projectMapper = projectMapper;
        this.datasourceMapper = datasourceMapper;
        this.jobMapper = jobMapper;
        this.batchMapper = batchMapper;
        this.dirtyMapper = dirtyMapper;
        this.orchestratorProvider = orchestratorProvider;
        this.overviewControllerProvider = overviewControllerProvider;
        this.metaBackupServiceProvider = metaBackupServiceProvider;
    }

    private void clearCacheNow() {
        cacheEpoch.incrementAndGet();
        cachedSummary = null;
    }

    /**
     * 无锁失效业务模块摘要短缓存（事务内同步注册 afterCommit 再次失效），避免并发写后脏回填。
     */
    public void invalidateCache() {
        clearCacheNow();
        if (TransactionSynchronizationManager.isSynchronizationActive()
                && TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    clearCacheNow();
                }
            });
        }
    }

    @EventListener(ApplicationReadyEvent.class)
    public void warmUpOnReady() {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    getModulesSummary();
                } catch (Exception e) {
                    log.debug("BusinessModule summary cache warm-up skipped: {}", e.getMessage());
                }
            }
        }, "module-summary-warmup");
        t.setDaemon(true);
        t.start();
    }

    private <T> CompletableFuture<T> supplyQuery(Supplier<T> supplier) {
        ExecutorService exec = this.sharedIoExecutor;
        if (exec == null || Thread.currentThread().getName().startsWith("cp-io-")) {
            return CompletableFuture.completedFuture(supplier.get());
        }
        return CompletableFuture.supplyAsync(supplier, exec);
    }

    private static <T> T awaitFuture(CompletableFuture<T> future) {
        try {
            return future.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while loading business modules summary", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException) {
                throw (RuntimeException) cause;
            }
            throw new IllegalStateException("Failed loading business modules summary", cause != null ? cause : e);
        }
    }

    private static String buildStoreKey(MetaStoreConfig ms) {
        if (ms == null) {
            return "H2|";
        }
        String url = ms.getJdbcUrl() != null ? ms.getJdbcUrl() : "";
        String schema = ms.getSchema() != null ? ms.getSchema() : "";
        return url + "|" + schema;
    }

    /**
     * 查询所有未删除业务模块（按 sort_order ASC, id ASC），复用摘要短缓存快照。
     */
    public List<BusinessModuleVo> listModules() {
        BusinessModuleSummaryVo summary = getModulesSummary();
        return summary != null && summary.getModules() != null
                ? summary.getModules()
                : Collections.<BusinessModuleVo>emptyList();
    }

    /**
     * 查询业务模块聚合摘要与未分组批次数，带自适应短缓存（运行态 2s / 空闲态 15s）与 3 阶段并发查库。
     */
    public BusinessModuleSummaryVo getModulesSummary() {
        String storeKey = buildStoreKey(controlDs != null ? controlDs.getCurrentConfig() : null);
        long now = System.currentTimeMillis();
        long curEpoch = cacheEpoch.get();
        ModuleSummaryCacheSnapshot snap = cachedSummary;
        if (snap != null && snap.epoch == curEpoch && snap.expiresAtMs > now && storeKey.equals(snap.storeKey)) {
            return snap.payload;
        }
        synchronized (summaryCacheLock) {
            now = System.currentTimeMillis();
            long startEpoch = cacheEpoch.get();
            snap = cachedSummary;
            if (snap != null && snap.epoch == startEpoch && snap.expiresAtMs > now && storeKey.equals(snap.storeKey)) {
                return snap.payload;
            }
            LoadedModuleSummary loaded = loadModulesSummary();
            if (cacheEpoch.get() == startEpoch) {
                long ttlMs = loaded.hasRunning ? CACHE_TTL_RUNNING_MS : CACHE_TTL_IDLE_MS;
                cachedSummary = new ModuleSummaryCacheSnapshot(
                        loaded.summary, storeKey, System.currentTimeMillis() + ttlMs, startEpoch);
            }
            return loaded.summary;
        }
    }

    private static final class LoadedModuleSummary {
        final BusinessModuleSummaryVo summary;
        final boolean hasRunning;

        LoadedModuleSummary(BusinessModuleSummaryVo summary, boolean hasRunning) {
            this.summary = summary;
            this.hasRunning = hasRunning;
        }
    }

    private LoadedModuleSummary loadModulesSummary() {
        // Stage 1 (1 RTT): parallel fetch of modules, datasources, assignedProjects (with sortOrder), and ungroupedCount
        CompletableFuture<List<MigBusinessModule>> modulesFuture = supplyQuery(() ->
                moduleMapper.selectList(
                        new LambdaQueryWrapper<MigBusinessModule>()
                                .orderByAsc(MigBusinessModule::getSortOrder, MigBusinessModule::getId)));
        CompletableFuture<List<MigDatasource>> datasourcesFuture = supplyQuery(() ->
                datasourceMapper.selectList(
                        new LambdaQueryWrapper<MigDatasource>()
                                .select(MigDatasource::getId, MigDatasource::getName, MigDatasource::getDbType)));
        CompletableFuture<List<MigProject>> assignedProjectsFuture = supplyQuery(() ->
                projectMapper.selectList(
                        new LambdaQueryWrapper<MigProject>()
                                .select(MigProject::getId, MigProject::getModuleId, MigProject::getStatus, MigProject::getSortOrder)
                                .isNotNull(MigProject::getModuleId)));
        CompletableFuture<Long> ungroupedCountFuture = supplyQuery(() ->
                projectMapper.selectCount(
                        new LambdaQueryWrapper<MigProject>()
                                .isNull(MigProject::getModuleId)));

        List<MigBusinessModule> modules = awaitFuture(modulesFuture);
        List<MigDatasource> datasources = awaitFuture(datasourcesFuture);
        List<MigProject> assignedProjects = awaitFuture(assignedProjectsFuture);
        Long ungroupedCountObj = awaitFuture(ungroupedCountFuture);
        long ungroupedCount = ungroupedCountObj != null ? ungroupedCountObj.longValue() : 0L;

        if (modules == null || modules.isEmpty()) {
            return new LoadedModuleSummary(
                    new BusinessModuleSummaryVo(Collections.<BusinessModuleVo>emptyList(), ungroupedCount),
                    false);
        }

        Set<Long> activeModuleIds = new HashSet<Long>(modules.size() * 2);
        for (MigBusinessModule m : modules) {
            if (m != null && m.getId() != null) {
                activeModuleIds.add(m.getId());
            }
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

        Map<Long, List<MigProject>> projectsByModule = new HashMap<Long, List<MigProject>>();
        final List<Long> projectIds = new ArrayList<Long>();
        final Set<Long> projectIdSet = new HashSet<Long>();
        if (assignedProjects != null) {
            for (MigProject p : assignedProjects) {
                if (p == null || p.getId() == null || p.getModuleId() == null || !activeModuleIds.contains(p.getModuleId())) {
                    continue;
                }
                List<MigProject> list = projectsByModule.get(p.getModuleId());
                if (list == null) {
                    list = new ArrayList<MigProject>();
                    projectsByModule.put(p.getModuleId(), list);
                }
                list.add(p);
                if (projectIdSet.add(p.getId())) {
                    projectIds.add(p.getId());
                }
            }
        }

        Map<Long, int[]> jobCountsByProject = Collections.emptyMap();
        Map<Long, MigExecBatch> latestRunByProject = Collections.emptyMap();
        Map<Long, Long> pendingDirtyByRun = Collections.emptyMap();

        if (!projectIds.isEmpty()) {
            // Stage 2 (1 RTT): parallel fetch of jobStats, latestBatchMaxIds, and activeRuns
            CompletableFuture<Map<Long, int[]>> jobStatsFuture = supplyQuery(() -> {
                Map<Long, int[]> map = new HashMap<Long, int[]>();
                for (int i = 0; i < projectIds.size(); i += IN_CLAUSE_CHUNK_SIZE) {
                    List<Long> chunk = projectIds.subList(i, Math.min(projectIds.size(), i + IN_CLAUSE_CHUNK_SIZE));
                    List<Map<String, Object>> jobStats = jobMapper.selectMaps(
                            new QueryWrapper<MigMappingJob>()
                                    .select("project_id, COUNT(*) AS total_cnt, SUM(CASE WHEN enabled = 1 THEN 1 ELSE 0 END) AS enabled_cnt")
                                    .in("project_id", chunk)
                                    .groupBy("project_id"));
                    if (jobStats != null) {
                        for (Map<String, Object> row : jobStats) {
                            Long pid = toLong(getIgnoreCase(row, "project_id"));
                            if (pid == null) continue;
                            int totalCnt = (int) toLongPrimitive(getIgnoreCase(row, "total_cnt"));
                            int enabledCnt = (int) toLongPrimitive(getIgnoreCase(row, "enabled_cnt"));
                            map.put(pid, new int[]{totalCnt, enabledCnt});
                        }
                    }
                }
                return map;
            });

            CompletableFuture<List<Long>> latestBatchMaxIdsFuture = supplyQuery(() -> {
                List<Long> ids = new ArrayList<Long>();
                for (int i = 0; i < projectIds.size(); i += IN_CLAUSE_CHUNK_SIZE) {
                    List<Long> chunk = projectIds.subList(i, Math.min(projectIds.size(), i + IN_CLAUSE_CHUNK_SIZE));
                    List<Map<String, Object>> batchAggRows = batchMapper.selectMaps(
                            new QueryWrapper<MigExecBatch>()
                                    .select("project_id, MAX(id) AS latest_id")
                                    .in("project_id", chunk)
                                    .groupBy("project_id"));
                    if (batchAggRows != null) {
                        for (Map<String, Object> row : batchAggRows) {
                            Long latestId = toLong(getIgnoreCase(row, "latest_id"));
                            if (latestId != null) {
                                ids.add(latestId);
                            }
                        }
                    }
                }
                return ids;
            });

            CompletableFuture<List<Long>> activeRunsFuture = supplyQuery(() -> {
                List<Long> ids = new ArrayList<Long>();
                for (int i = 0; i < projectIds.size(); i += IN_CLAUSE_CHUNK_SIZE) {
                    List<Long> chunk = projectIds.subList(i, Math.min(projectIds.size(), i + IN_CLAUSE_CHUNK_SIZE));
                    List<MigExecBatch> activeRuns = batchMapper.selectList(
                            new LambdaQueryWrapper<MigExecBatch>()
                                    .select(MigExecBatch::getId)
                                    .in(MigExecBatch::getProjectId, chunk)
                                    .in(MigExecBatch::getStatus, ACTIVE_RUN_STATUSES));
                    if (activeRuns != null) {
                        for (MigExecBatch rb : activeRuns) {
                            if (rb != null && rb.getId() != null) {
                                ids.add(rb.getId());
                            }
                        }
                    }
                }
                return ids;
            });

            jobCountsByProject = awaitFuture(jobStatsFuture);
            List<Long> latestMaxIds = awaitFuture(latestBatchMaxIdsFuture);
            List<Long> activeRunIds = awaitFuture(activeRunsFuture);

            LinkedHashSet<Long> targetBatchIds = new LinkedHashSet<Long>();
            if (latestMaxIds != null) {
                targetBatchIds.addAll(latestMaxIds);
            }
            if (activeRunIds != null) {
                targetBatchIds.addAll(activeRunIds);
            }

            if (!targetBatchIds.isEmpty()) {
                final List<Long> idList = new ArrayList<Long>(targetBatchIds);
                // Stage 3 (1 RTT): parallel fetch of batchDetails and dirtyStats
                CompletableFuture<Map<Long, MigExecBatch>> batchDetailsFuture = supplyQuery(() -> {
                    Map<Long, MigExecBatch> map = new HashMap<Long, MigExecBatch>();
                    for (int i = 0; i < idList.size(); i += IN_CLAUSE_CHUNK_SIZE) {
                        List<Long> chunk = idList.subList(i, Math.min(idList.size(), i + IN_CLAUSE_CHUNK_SIZE));
                        List<MigExecBatch> part = batchMapper.selectList(
                                new LambdaQueryWrapper<MigExecBatch>()
                                        .select(MigExecBatch.class, info ->
                                                !"selected_jobs_json".equalsIgnoreCase(info.getColumn())
                                                        && !"idmap_dir".equalsIgnoreCase(info.getColumn()))
                                        .in(MigExecBatch::getId, chunk)
                                        .orderByDesc(MigExecBatch::getCreatedAt, MigExecBatch::getId));
                        if (part != null) {
                            for (MigExecBatch run : part) {
                                if (run == null || run.getProjectId() == null || !projectIdSet.contains(run.getProjectId())) {
                                    continue;
                                }
                                MigExecBatch cur = map.get(run.getProjectId());
                                if (cur == null || shouldPreferRun(run, cur)) {
                                    map.put(run.getProjectId(), run);
                                }
                            }
                        }
                    }
                    return map;
                });

                CompletableFuture<Map<Long, Long>> dirtyStatsFuture = supplyQuery(() -> {
                    Map<Long, Long> map = new HashMap<Long, Long>();
                    for (int i = 0; i < idList.size(); i += IN_CLAUSE_CHUNK_SIZE) {
                        List<Long> chunk = idList.subList(i, Math.min(idList.size(), i + IN_CLAUSE_CHUNK_SIZE));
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

                latestRunByProject = awaitFuture(batchDetailsFuture);
                pendingDirtyByRun = awaitFuture(dirtyStatsFuture);
            }
        }

        BatchOrchestrator orchestrator = orchestratorProvider != null ? orchestratorProvider.getIfAvailable() : null;

        // 4. Assemble VOs
        boolean hasRunning = false;
        List<BusinessModuleVo> result = new ArrayList<BusinessModuleVo>(modules.size());
        for (MigBusinessModule mod : modules) {
            BusinessModuleVo vo = toVo(mod);
            MigDatasource srcDs = mod.getDefaultSourceDsId() != null ? dsMap.get(mod.getDefaultSourceDsId()) : null;
            MigDatasource tgtDs = mod.getDefaultTargetDsId() != null ? dsMap.get(mod.getDefaultTargetDsId()) : null;
            if (srcDs != null) {
                vo.setDefaultSourceDsName(srcDs.getName());
                vo.setDefaultSourceDbType(srcDs.getDbType());
            }
            if (tgtDs != null) {
                vo.setDefaultTargetDsName(tgtDs.getName());
                vo.setDefaultTargetDbType(tgtDs.getDbType());
            }

            List<MigProject> modProjects = projectsByModule.get(mod.getId());
            if (modProjects != null && !modProjects.isEmpty()) {
                int batchCount = modProjects.size();
                int completedBatchCount = 0;
                int runningBatchCount = 0;
                int warningBatchCount = 0;
                int totalJobsSum = 0;
                int totalEnabledJobsSum = 0;
                int completedJobsSum = 0;
                int maxSortOrder = 0;

                for (MigProject p : modProjects) {
                    if (p.getSortOrder() != null && p.getSortOrder().intValue() > maxSortOrder) {
                        maxSortOrder = p.getSortOrder().intValue();
                    }
                    int[] jCnts = jobCountsByProject.get(p.getId());
                    int pTotalJobs = jCnts != null ? jCnts[0] : 0;
                    int pEnabledJobs = jCnts != null ? jCnts[1] : 0;
                    totalJobsSum += pTotalJobs;
                    totalEnabledJobsSum += pEnabledJobs;

                    MigExecBatch latest = latestRunByProject.get(p.getId());
                    if (latest != null) {
                        BatchOrchestrator.LiveBatchMetrics live = orchestrator != null ? orchestrator.getLiveMetrics(latest) : null;
                        String status = (live != null && live.getStatus() != null && !live.getStatus().isEmpty())
                                ? live.getStatus()
                                : (latest.getStatus() != null ? latest.getStatus() : "PENDING");
                        int runTotal = live != null && live.getTotalJobs() > 0
                                ? live.getTotalJobs()
                                : (latest.getTotalJobs() != null ? latest.getTotalJobs() : 0);
                        int runFinished = live != null
                                ? Math.max(live.getFinishedJobs(), latest.getFinishedJobs() != null ? latest.getFinishedJobs() : 0)
                                : (latest.getFinishedJobs() != null ? latest.getFinishedJobs() : 0);
                        long pendingDirty = pendingDirtyByRun.containsKey(latest.getId()) ? pendingDirtyByRun.get(latest.getId()) : 0L;

                        int denom = runTotal > 0 ? runTotal : pEnabledJobs;
                        int effectiveCompleted = "SUCCESS".equalsIgnoreCase(status)
                                ? Math.min(pEnabledJobs > 0 ? pEnabledJobs : denom, denom)
                                : Math.min(runFinished, pEnabledJobs > 0 ? pEnabledJobs : denom);
                        completedJobsSum += effectiveCompleted;

                        boolean isRunning = "RUNNING".equalsIgnoreCase(status) || "PENDING".equalsIgnoreCase(status);
                        boolean isSuccess = "SUCCESS".equalsIgnoreCase(status);
                        boolean isCancelled = "CANCELLED".equalsIgnoreCase(status);
                        boolean isWarningStatus = "PARTIAL_FAIL".equalsIgnoreCase(status)
                                || "FAILED".equalsIgnoreCase(status)
                                || "FUSED".equalsIgnoreCase(status)
                                || "PAUSED".equalsIgnoreCase(status);
                        if (isRunning) {
                            runningBatchCount++;
                        } else if (isSuccess) {
                            completedBatchCount++;
                        } else if (!isCancelled) {
                            isWarningStatus = true;
                        }
                        if (isWarningStatus || pendingDirty > 0L) {
                            warningBatchCount++;
                        }
                    }
                }

                if (runningBatchCount > 0) {
                    hasRunning = true;
                }

                int cappedCompletedJobs = Math.min(completedJobsSum,
                        totalEnabledJobsSum > 0 ? totalEnabledJobsSum : (totalJobsSum > 0 ? totalJobsSum : completedJobsSum));
                int progressPct = 0;
                if (totalEnabledJobsSum > 0) {
                    progressPct = Math.min(100, (int) Math.round(cappedCompletedJobs * 100.0 / totalEnabledJobsSum));
                } else if (batchCount > 0) {
                    progressPct = Math.min(100, (int) Math.round(completedBatchCount * 100.0 / batchCount));
                }

                vo.setBatchCount(batchCount);
                vo.setCompletedBatchCount(completedBatchCount);
                vo.setRunningBatchCount(runningBatchCount);
                vo.setWarningBatchCount(warningBatchCount);
                vo.setTotalJobs(totalJobsSum);
                vo.setEnabledJobs(totalEnabledJobsSum);
                vo.setCompletedJobs(cappedCompletedJobs);
                vo.setProgressPct(progressPct);
                vo.setMaxSortOrder(maxSortOrder);
            }
            result.add(vo);
        }
        BusinessModuleSummaryVo summary = new BusinessModuleSummaryVo(
                Collections.unmodifiableList(result), ungroupedCount);
        return new LoadedModuleSummary(summary, hasRunning);
    }

    public MigBusinessModule getById(Long id) {
        MigBusinessModule mod = moduleMapper.selectById(id);
        if (mod == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "业务模块不存在: " + id);
        }
        return mod;
    }

    public MigBusinessModule create(MigBusinessModule req) {
        if (req == null) {
            throw new BizException(ErrorCode.INVALID_PARAM, "业务模块参数不能为空");
        }
        String name = normalizeAndCheckName(req.getName(), null);
        String code;
        if (req.getModuleCode() == null || req.getModuleCode().trim().isEmpty()) {
            code = generateUniqueModuleCode();
        } else {
            code = normalizeAndCheckCode(req.getModuleCode(), null);
        }
        validateDefaultDatasource(req.getDefaultSourceDsId(), true);
        validateDefaultDatasource(req.getDefaultTargetDsId(), false);
        String owner = validateMaxLength(req.getOwner(), 128, "负责人");
        String defaultSourceSchema = validateMaxLength(req.getDefaultSourceSchema(), 128, "默认源 Schema");
        String defaultTargetSchema = validateMaxLength(req.getDefaultTargetSchema(), 128, "默认目标 Schema");
        String remark = validateMaxLength(req.getRemark(), 512, "备注说明");
        String createdBy = validateMaxLength(req.getCreatedBy(), 64, "创建人");

        int sortOrder = (req.getSortOrder() != null && req.getSortOrder().intValue() > 0)
                ? req.getSortOrder().intValue()
                : nextSortOrder();

        LocalDateTime now = LocalDateTime.now();
        MigBusinessModule entity = new MigBusinessModule();
        entity.setModuleCode(code);
        entity.setName(name);
        entity.setOwner(owner);
        entity.setColorTone(normalizeColorTone(req.getColorTone()));
        entity.setSortOrder(sortOrder);
        entity.setDefaultSourceDsId(req.getDefaultSourceDsId());
        entity.setDefaultSourceSchema(defaultSourceSchema);
        entity.setDefaultTargetDsId(req.getDefaultTargetDsId());
        entity.setDefaultTargetSchema(defaultTargetSchema);
        entity.setRemark(remark);
        entity.setCreatedBy(createdBy != null ? createdBy : "admin");
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);
        entity.setDeleted(0);
        try {
            moduleMapper.insert(entity);
        } catch (DuplicateKeyException ex) {
            throw new BizException(ErrorCode.INVALID_PARAM, "业务模块编码已存在，请更换其他编码", ex);
        }

        invalidateCache();
        invalidateOverviewCache();
        notifyBackupChanged("MODULE/CREATE · " + entity.getModuleCode());
        return entity;
    }

    public MigBusinessModule update(Long id, MigBusinessModule req) {
        if (req == null) {
            throw new BizException(ErrorCode.INVALID_PARAM, "业务模块参数不能为空");
        }
        MigBusinessModule existing = getById(id);
        String name = normalizeAndCheckName(req.getName(), id);
        String code = existing.getModuleCode();
        if (req.getModuleCode() != null && !req.getModuleCode().trim().isEmpty()) {
            code = normalizeAndCheckCode(req.getModuleCode(), id);
        }

        if (req.getDefaultSourceDsId() != null) {
            validateDefaultDatasource(req.getDefaultSourceDsId(), true);
        }
        if (req.getDefaultTargetDsId() != null) {
            validateDefaultDatasource(req.getDefaultTargetDsId(), false);
        }
        String owner = validateMaxLength(req.getOwner(), 128, "负责人");
        String defaultSourceSchema = validateMaxLength(req.getDefaultSourceSchema(), 128, "默认源 Schema");
        String defaultTargetSchema = validateMaxLength(req.getDefaultTargetSchema(), 128, "默认目标 Schema");
        String remark = validateMaxLength(req.getRemark(), 512, "备注说明");
        if (req.getCreatedBy() != null) {
            validateMaxLength(req.getCreatedBy(), 64, "创建人");
        }

        String colorTone = (req.getColorTone() != null && !req.getColorTone().trim().isEmpty())
                ? normalizeColorTone(req.getColorTone())
                : normalizeColorTone(existing.getColorTone());
        int sortOrder = (req.getSortOrder() != null && req.getSortOrder().intValue() > 0)
                ? req.getSortOrder().intValue()
                : (existing.getSortOrder() != null ? existing.getSortOrder().intValue() : 0);
        LocalDateTime now = LocalDateTime.now();

        // Use LambdaUpdateWrapper so nullable default datasource / schema / owner / remark can be explicitly cleared
        try {
            moduleMapper.update(null, new LambdaUpdateWrapper<MigBusinessModule>()
                    .eq(MigBusinessModule::getId, id)
                    .set(MigBusinessModule::getModuleCode, code)
                    .set(MigBusinessModule::getName, name)
                    .set(MigBusinessModule::getOwner, owner)
                    .set(MigBusinessModule::getColorTone, colorTone)
                    .set(MigBusinessModule::getSortOrder, sortOrder)
                    .set(MigBusinessModule::getDefaultSourceDsId, req.getDefaultSourceDsId())
                    .set(MigBusinessModule::getDefaultSourceSchema, defaultSourceSchema)
                    .set(MigBusinessModule::getDefaultTargetDsId, req.getDefaultTargetDsId())
                    .set(MigBusinessModule::getDefaultTargetSchema, defaultTargetSchema)
                    .set(MigBusinessModule::getRemark, remark)
                    .set(MigBusinessModule::getUpdatedAt, now));
        } catch (DuplicateKeyException ex) {
            throw new BizException(ErrorCode.INVALID_PARAM, "业务模块编码已存在，请更换其他编码", ex);
        }

        invalidateCache();
        invalidateOverviewCache();
        notifyBackupChanged("MODULE/UPDATE · " + code);
        return getById(id);
    }

    @Transactional
    public MigBusinessModule delete(Long id) {
        MigBusinessModule existing = getById(id);
        LocalDateTime now = LocalDateTime.now();

        // Archive moduleCode with #id suffix before soft-deleting so uk_migzyz_module_code(module_code, deleted) never collides
        String raw = existing.getModuleCode() != null ? existing.getModuleCode() : "MOD";
        String suffix = "#" + id;
        int maxPrefix = Math.max(1, 64 - suffix.length());
        String archivedCode = (raw.length() > maxPrefix ? raw.substring(0, maxPrefix) : raw) + suffix;
        moduleMapper.update(null, new LambdaUpdateWrapper<MigBusinessModule>()
                .eq(MigBusinessModule::getId, id)
                .set(MigBusinessModule::getModuleCode, archivedCode)
                .set(MigBusinessModule::getUpdatedAt, now));

        // Detach all child projects to ungrouped (module_id = NULL) without deleting any batch data
        projectMapper.clearModuleIdByModule(id, now);
        moduleMapper.deleteById(id);

        invalidateCache();
        invalidateOverviewCache();
        notifyBackupChanged("MODULE/DELETE · " + raw);
        return existing;
    }

    @Transactional
    public void reorder(List<Long> orderedIds) {
        if (orderedIds == null || orderedIds.isEmpty()) {
            throw new BizException(ErrorCode.INVALID_PARAM, "排序模块 ID 列表不能为空");
        }
        Set<Long> seen = new LinkedHashSet<Long>();
        for (Long id : orderedIds) {
            if (id != null) {
                seen.add(id);
            }
        }
        if (seen.isEmpty()) {
            throw new BizException(ErrorCode.INVALID_PARAM, "排序模块 ID 列表不能为空");
        }
        LocalDateTime now = LocalDateTime.now();
        int order = 1;
        for (Long id : seen) {
            moduleMapper.update(null, new LambdaUpdateWrapper<MigBusinessModule>()
                    .eq(MigBusinessModule::getId, id)
                    .set(MigBusinessModule::getSortOrder, order++)
                    .set(MigBusinessModule::getUpdatedAt, now));
        }
        invalidateCache();
        invalidateOverviewCache();
        notifyBackupChanged("MODULE/REORDER");
    }

    private void validateDefaultDatasource(Long dsId, boolean forSource) {
        if (dsId == null) {
            return;
        }
        MigDatasource ds = datasourceMapper.selectById(dsId);
        if (ds == null) {
            throw new BizException(ErrorCode.INVALID_PARAM,
                    (forSource ? "默认源数据源不存在或已删除: " : "默认目标数据源不存在或已删除: ") + dsId);
        }
        String role = ds.getRole() == null || ds.getRole().trim().isEmpty()
                ? "BOTH" : ds.getRole().trim().toUpperCase(Locale.ROOT);
        if (forSource) {
            if (!"SOURCE".equals(role) && !"BOTH".equals(role)) {
                throw new BizException(ErrorCode.INVALID_PARAM,
                        String.format("数据源「%s」仅配置为「目标库」，不能作为默认来源库", ds.getName()));
            }
        } else {
            if (!"TARGET".equals(role) && !"BOTH".equals(role)) {
                throw new BizException(ErrorCode.INVALID_PARAM,
                        String.format("数据源「%s」仅配置为「来源库」，不能作为默认目标库", ds.getName()));
            }
        }
    }

    private String normalizeAndCheckName(String rawName, Long excludeId) {
        String name = rawName != null ? rawName.trim() : "";
        if (name.isEmpty()) {
            throw new BizException(ErrorCode.INVALID_PARAM, "业务模块名称不能为空");
        }
        if (name.length() > 128) {
            throw new BizException(ErrorCode.INVALID_PARAM, "业务模块名称长度不能超过 128 个字符");
        }
        LambdaQueryWrapper<MigBusinessModule> qw = new LambdaQueryWrapper<MigBusinessModule>()
                .apply("LOWER(name) = {0}", name.toLowerCase(Locale.ROOT));
        if (excludeId != null) {
            qw.ne(MigBusinessModule::getId, excludeId);
        }
        Long dupCount = moduleMapper.selectCount(qw);
        if (dupCount != null && dupCount > 0) {
            throw new BizException(ErrorCode.INVALID_PARAM, "业务模块名称「" + name + "」已存在，请更换其他名称");
        }
        return name;
    }

    private String normalizeAndCheckCode(String rawCode, Long excludeId) {
        String code = rawCode != null ? rawCode.trim().toUpperCase(Locale.ROOT) : "";
        if (code.isEmpty()) {
            throw new BizException(ErrorCode.INVALID_PARAM, "业务模块编码不能为空");
        }
        if (code.length() > 64) {
            throw new BizException(ErrorCode.INVALID_PARAM, "业务模块编码长度不能超过 64 个字符");
        }
        LambdaQueryWrapper<MigBusinessModule> qw = new LambdaQueryWrapper<MigBusinessModule>()
                .apply("LOWER(module_code) = {0}", code.toLowerCase(Locale.ROOT));
        if (excludeId != null) {
            qw.ne(MigBusinessModule::getId, excludeId);
        }
        Long dupCount = moduleMapper.selectCount(qw);
        if (dupCount != null && dupCount > 0) {
            throw new BizException(ErrorCode.INVALID_PARAM, "业务模块编码「" + code + "」已存在，请更换其他编码");
        }
        return code;
    }

    private String generateUniqueModuleCode() {
        for (int i = 0; i < 20; i++) {
            String candidate = "MOD_" + System.currentTimeMillis() + "_"
                    + UUID.randomUUID().toString().substring(0, 4).toUpperCase(Locale.ROOT);
            Long cnt = moduleMapper.selectCount(
                    new LambdaQueryWrapper<MigBusinessModule>()
                            .apply("LOWER(module_code) = {0}", candidate.toLowerCase(Locale.ROOT)));
            if (cnt == null || cnt == 0L) {
                return candidate;
            }
        }
        return "MOD_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12).toUpperCase(Locale.ROOT);
    }

    private int nextSortOrder() {
        Integer max = moduleMapper.selectMaxSortOrder();
        return (max != null && max.intValue() > 0 ? max.intValue() : 0) + 1;
    }

    private static String normalizeColorTone(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return "indigo";
        }
        String t = raw.trim().toLowerCase(Locale.ROOT);
        return t.length() > 24 ? t.substring(0, 24) : t;
    }

    private static String validateMaxLength(String value, int maxLen, String fieldLabel) {
        String trimmed = trimToNull(value);
        if (trimmed != null && trimmed.length() > maxLen) {
            throw new BizException(ErrorCode.INVALID_PARAM,
                    fieldLabel + "长度不能超过 " + maxLen + " 个字符");
        }
        return trimmed;
    }

    private static String trimToNull(String val) {
        if (val == null) {
            return null;
        }
        String t = val.trim();
        return t.isEmpty() ? null : t;
    }

    private void invalidateOverviewCache() {
        if (overviewControllerProvider == null) {
            return;
        }
        final OverviewController oc = overviewControllerProvider.getIfAvailable();
        if (oc == null) {
            return;
        }
        oc.invalidateCache();
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    oc.invalidateCache();
                }
            });
        }
    }

    private void notifyBackupChanged(final String reason) {
        if (metaBackupServiceProvider == null) {
            return;
        }
        final MetaBackupService backupSvc = metaBackupServiceProvider.getIfAvailable();
        if (backupSvc == null) {
            return;
        }
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    try {
                        backupSvc.notifyConfigChanged(reason);
                    } catch (Throwable ignored) {
                    }
                }
            });
        } else {
            try {
                backupSvc.notifyConfigChanged(reason);
            } catch (Throwable ignored) {
            }
        }
    }

    private static BusinessModuleVo toVo(MigBusinessModule m) {
        BusinessModuleVo vo = new BusinessModuleVo();
        vo.setId(m.getId());
        vo.setModuleCode(m.getModuleCode());
        vo.setName(m.getName());
        vo.setOwner(m.getOwner());
        vo.setColorTone(m.getColorTone());
        vo.setSortOrder(m.getSortOrder());
        vo.setDefaultSourceDsId(m.getDefaultSourceDsId());
        vo.setDefaultSourceSchema(m.getDefaultSourceSchema());
        vo.setDefaultTargetDsId(m.getDefaultTargetDsId());
        vo.setDefaultTargetSchema(m.getDefaultTargetSchema());
        vo.setRemark(m.getRemark());
        vo.setCreatedBy(m.getCreatedBy());
        vo.setCreatedAt(m.getCreatedAt());
        vo.setUpdatedAt(m.getUpdatedAt());
        return vo;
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
    public static class BusinessModuleVo {
        private Long id;
        private String moduleCode;
        private String name;
        private String owner;
        private String colorTone;
        private Integer sortOrder;
        private Long defaultSourceDsId;
        private String defaultSourceSchema;
        private Long defaultTargetDsId;
        private String defaultTargetSchema;
        private String remark;
        private String createdBy;
        private LocalDateTime createdAt;
        private LocalDateTime updatedAt;

        private int batchCount;
        private int completedBatchCount;
        private int runningBatchCount;
        private int warningBatchCount;
        private int totalJobs;
        private int enabledJobs;
        private int completedJobs;
        private int progressPct;
        private int maxSortOrder;
        private String defaultSourceDsName;
        private String defaultSourceDbType;
        private String defaultTargetDsName;
        private String defaultTargetDbType;
    }

    @Data
    public static class BusinessModuleSummaryVo {
        private List<BusinessModuleVo> modules;
        private long ungroupedCount;

        public BusinessModuleSummaryVo() {
        }

        public BusinessModuleSummaryVo(List<BusinessModuleVo> modules, long ungroupedCount) {
            this.modules = modules;
            this.ungroupedCount = ungroupedCount;
        }
    }

    @Data
    public static class ReorderModulesReq {
        private List<Long> orderedIds;
    }
}
