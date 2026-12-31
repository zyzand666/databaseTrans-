package com.company.migrator.controller;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.company.migrator.common.Result;
import com.company.migrator.config.HotSwappableControlDataSource;
import com.company.migrator.config.MetaStoreConfig;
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
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lombok.Data;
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
    private static final long OVERVIEW_CACHE_TTL_MS = 1_500L;
    private static final int IN_CLAUSE_CHUNK_SIZE = 500;
    private static final List<String> ACTIVE_RUN_STATUSES = Collections.unmodifiableList(
            Arrays.asList("RUNNING", "PENDING"));

    private final MigBusinessModuleMapper moduleMapper;
    private final MigProjectMapper projectMapper;
    private final MigDatasourceMapper datasourceMapper;
    private final MigMappingJobMapper jobMapper;
    private final MigExecBatchMapper batchMapper;
    private final MigDirtyRecordMapper dirtyMapper;
    private final BatchOrchestrator orchestrator;
    private final HotSwappableControlDataSource controlDs;
    private final Object overviewCacheLock = new Object();
    private volatile OverviewCacheSnapshot cachedOverview;

    public OverviewController(MigBusinessModuleMapper moduleMapper,
                              MigProjectMapper projectMapper,
                              MigDatasourceMapper datasourceMapper,
                              MigMappingJobMapper jobMapper,
                              MigExecBatchMapper batchMapper,
                              MigDirtyRecordMapper dirtyMapper,
                              BatchOrchestrator orchestrator,
                              HotSwappableControlDataSource controlDs) {
        this.moduleMapper = moduleMapper;
        this.projectMapper = projectMapper;
        this.datasourceMapper = datasourceMapper;
        this.jobMapper = jobMapper;
        this.batchMapper = batchMapper;
        this.dirtyMapper = dirtyMapper;
        this.orchestrator = orchestrator;
        this.controlDs = controlDs;
    }

    /**
     * 业务模块或批次归属/排序变更后立即失效总览短缓存，确保前端刷新立即可见最新分组。
     */
    public void invalidateCache() {
        synchronized (overviewCacheLock) {
            cachedOverview = null;
        }
    }

    @GetMapping("/batches-progress")
    public Result<OverviewProgressPayload> batchesProgress(
            @RequestParam(value = "refresh", defaultValue = "false") boolean refresh) {
        String storeKey = buildStoreKey(controlDs != null ? controlDs.getCurrentConfig() : null);
        long now = System.currentTimeMillis();
        if (!refresh) {
            OverviewCacheSnapshot snap = cachedOverview;
            if (snap != null && snap.expiresAtMs > now && storeKey.equals(snap.storeKey)) {
                return Result.ok(snap.payload);
            }
        }
        synchronized (overviewCacheLock) {
            now = System.currentTimeMillis();
            if (!refresh) {
                OverviewCacheSnapshot snap = cachedOverview;
                if (snap != null && snap.expiresAtMs > now && storeKey.equals(snap.storeKey)) {
                    return Result.ok(snap.payload);
                }
            }
            OverviewProgressPayload payload = loadOverviewProgressPayload();
            cachedOverview = new OverviewCacheSnapshot(payload, storeKey, System.currentTimeMillis() + OVERVIEW_CACHE_TTL_MS);
            return Result.ok(payload);
        }
    }

    private OverviewProgressPayload loadOverviewProgressPayload() {
        List<MigBusinessModule> allModules = moduleMapper.selectList(
                new LambdaQueryWrapper<MigBusinessModule>()
                        .orderByAsc(MigBusinessModule::getSortOrder, MigBusinessModule::getId));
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

        List<MigProject> projects = projectMapper.selectList(
                new LambdaQueryWrapper<MigProject>()
                        .select(MigProject.class, info -> !"global_config_json".equalsIgnoreCase(info.getColumn()))
                        .orderByDesc(MigProject::getUpdatedAt, MigProject::getId));

        if (projects == null || projects.isEmpty()) {
            return buildEmptyPayload(moduleMetas);
        }

        List<Long> activeProjectIds = new ArrayList<Long>(projects.size());
        Set<Long> activeProjectIdSet = new HashSet<Long>(projects.size() * 2);
        for (MigProject p : projects) {
            if (p != null && p.getId() != null && activeProjectIdSet.add(p.getId())) {
                activeProjectIds.add(p.getId());
            }
        }
        if (activeProjectIds.isEmpty()) {
            return buildEmptyPayload(moduleMetas);
        }

        List<MigDatasource> datasources = datasourceMapper.selectList(
                new LambdaQueryWrapper<MigDatasource>()
                        .select(MigDatasource::getId, MigDatasource::getName, MigDatasource::getDbType));
        Map<Long, MigDatasource> dsMap = new HashMap<Long, MigDatasource>(datasources.size() * 2);
        for (MigDatasource ds : datasources) {
            if (ds != null && ds.getId() != null) {
                dsMap.put(ds.getId(), ds);
            }
        }

        // 1. GROUP BY query for job counts restricted to active (non-deleted) projects only
        Map<Long, int[]> jobCountsByProject = new HashMap<Long, int[]>();
        for (int i = 0; i < activeProjectIds.size(); i += IN_CLAUSE_CHUNK_SIZE) {
            List<Long> chunk = activeProjectIds.subList(i, Math.min(activeProjectIds.size(), i + IN_CLAUSE_CHUNK_SIZE));
            List<Map<String, Object>> jobStats = jobMapper.selectMaps(
                    new QueryWrapper<MigMappingJob>()
                            .select("project_id, COUNT(*) AS total_cnt, SUM(CASE WHEN enabled = 1 THEN 1 ELSE 0 END) AS enabled_cnt")
                            .in("project_id", chunk)
                            .groupBy("project_id"));
            if (jobStats != null) {
                for (Map<String, Object> row : jobStats) {
                    Long pid = toLong(getIgnoreCase(row, "project_id"));
                    if (pid == null || !activeProjectIdSet.contains(pid)) continue;
                    int totalCnt = (int) toLongPrimitive(getIgnoreCase(row, "total_cnt"));
                    int enabledCnt = (int) toLongPrimitive(getIgnoreCase(row, "enabled_cnt"));
                    jobCountsByProject.put(pid, new int[]{totalCnt, enabledCnt});
                }
            }
        }

        // 2. Aggregate run count & latest batch ID per active project via GROUP BY (excludes soft-deleted projects)
        Map<Long, Integer> runCountByProject = new HashMap<Long, Integer>();
        LinkedHashSet<Long> targetBatchIds = new LinkedHashSet<Long>();
        int totalRunCount = 0;
        for (int i = 0; i < activeProjectIds.size(); i += IN_CLAUSE_CHUNK_SIZE) {
            List<Long> chunk = activeProjectIds.subList(i, Math.min(activeProjectIds.size(), i + IN_CLAUSE_CHUNK_SIZE));
            List<Map<String, Object>> batchAggRows = batchMapper.selectMaps(
                    new QueryWrapper<MigExecBatch>()
                            .select("project_id, COUNT(*) AS run_cnt, MAX(id) AS latest_id")
                            .in("project_id", chunk)
                            .groupBy("project_id"));
            if (batchAggRows != null) {
                for (Map<String, Object> row : batchAggRows) {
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
            }
        }

        // Also pin any actively RUNNING or PENDING batch belonging to active projects
        for (int i = 0; i < activeProjectIds.size(); i += IN_CLAUSE_CHUNK_SIZE) {
            List<Long> chunk = activeProjectIds.subList(i, Math.min(activeProjectIds.size(), i + IN_CLAUSE_CHUNK_SIZE));
            List<MigExecBatch> activeRuns = batchMapper.selectList(
                    new LambdaQueryWrapper<MigExecBatch>()
                            .select(MigExecBatch::getId)
                            .in(MigExecBatch::getProjectId, chunk)
                            .in(MigExecBatch::getStatus, ACTIVE_RUN_STATUSES));
            if (activeRuns != null) {
                for (MigExecBatch rb : activeRuns) {
                    if (rb != null && rb.getId() != null) {
                        targetBatchIds.add(rb.getId());
                    }
                }
            }
        }

        Map<Long, MigExecBatch> latestRunByProject = new HashMap<Long, MigExecBatch>();
        if (!targetBatchIds.isEmpty()) {
            List<Long> idList = new ArrayList<Long>(targetBatchIds);
            List<MigExecBatch> fetchedRuns = new ArrayList<MigExecBatch>(idList.size());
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
                    fetchedRuns.addAll(part);
                }
            }
            for (MigExecBatch run : fetchedRuns) {
                if (run == null || run.getProjectId() == null || !activeProjectIdSet.contains(run.getProjectId())) {
                    continue;
                }
                Long pid = run.getProjectId();
                MigExecBatch cur = latestRunByProject.get(pid);
                if (cur == null || shouldPreferRun(run, cur)) {
                    latestRunByProject.put(pid, run);
                }
            }
        }

        // 3. Single GROUP BY query for UNFIXED dirty record counts on latest runs of active projects only
        List<Long> latestRunIds = new ArrayList<Long>(latestRunByProject.size());
        for (MigExecBatch run : latestRunByProject.values()) {
            if (run != null && run.getId() != null) {
                latestRunIds.add(run.getId());
            }
        }
        Map<Long, Long> pendingDirtyByRun = new HashMap<Long, Long>();
        if (!latestRunIds.isEmpty()) {
            for (int i = 0; i < latestRunIds.size(); i += IN_CLAUSE_CHUNK_SIZE) {
                List<Long> chunk = latestRunIds.subList(i, Math.min(latestRunIds.size(), i + IN_CLAUSE_CHUNK_SIZE));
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
                            pendingDirtyByRun.put(bid, toLongPrimitive(getIgnoreCase(row, "cnt")));
                        }
                    }
                }
            }
        }

        OverviewSummary summary = new OverviewSummary();
        summary.setTotalBatches(projects.size());
        summary.setTotalModules(moduleMetas.size());
        summary.setTotalRunCount(totalRunCount);
        summary.setServerTime(LocalDateTime.now());

        // [0] = total batches in module, [1] = completed batches in module
        Map<Long, int[]> moduleBatchCounts = new HashMap<Long, int[]>();

        List<BatchProgressItem> items = new ArrayList<BatchProgressItem>(projects.size());
        int totalJobsSum = 0;
        int totalEnabledJobsSum = 0;
        int completedJobsSum = 0;
        long totalReadSum = 0L;
        long totalWriteSum = 0L;
        long totalDirtySum = 0L;
        long totalPendingDirtySum = 0L;
        double totalTpsSum = 0.0;
        int runningCnt = 0;
        int completedCnt = 0;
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
            }
            if (tgtDs != null) {
                item.setTargetDsName(tgtDs.getName());
                item.setTargetDbType(tgtDs.getDbType());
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
                BatchOrchestrator.LiveBatchMetrics live = orchestrator.getLiveMetrics(latest);
                String status = (live != null && live.getStatus() != null && !live.getStatus().isEmpty())
                        ? live.getStatus()
                        : (latest.getStatus() != null ? latest.getStatus() : "PENDING");
                int runTotal = live != null && live.getTotalJobs() > 0
                        ? live.getTotalJobs()
                        : (latest.getTotalJobs() != null ? latest.getTotalJobs() : 0);
                int runFinished = live != null
                        ? Math.max(live.getFinishedJobs(), latest.getFinishedJobs() != null ? latest.getFinishedJobs() : 0)
                        : (latest.getFinishedJobs() != null ? latest.getFinishedJobs() : 0);
                long readRows = live != null ? live.getTotalRead() : (latest.getTotalRead() != null ? latest.getTotalRead() : 0L);
                long writeRows = live != null ? live.getTotalWrite() : (latest.getTotalWrite() != null ? latest.getTotalWrite() : 0L);
                long rawDirtyRows = live != null ? live.getTotalDirty() : (latest.getTotalDirty() != null ? latest.getTotalDirty() : 0L);
                double tps = "RUNNING".equalsIgnoreCase(status) && live != null ? live.getCurrentTps() : 0.0;
                long pendingDirty = pendingDirtyByRun.containsKey(latest.getId()) ? pendingDirtyByRun.get(latest.getId()) : 0L;
                // Ensure cumulative dirtyRows is never less than current unfixed dirty records
                long dirtyRows = Math.max(rawDirtyRows, pendingDirty);

                int denom = runTotal > 0 ? runTotal : pEnabledJobs;
                int pct;
                if ("SUCCESS".equalsIgnoreCase(status)) {
                    pct = 100;
                } else if (denom > 0) {
                    pct = Math.min(100, (int) Math.round(runFinished * 100.0 / denom));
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
                item.setRunFinishedJobs(Math.min(runFinished, denom > 0 ? denom : runFinished));
                item.setProgressPct(pct);
                item.setReadRows(readRows);
                item.setWriteRows(writeRows);
                item.setDirtyRows(dirtyRows);
                item.setPendingDirtyRows(pendingDirty);
                item.setCurrentTps(tps);

                int effectiveCompleted = "SUCCESS".equalsIgnoreCase(status)
                        ? Math.min(pEnabledJobs > 0 ? pEnabledJobs : denom, denom)
                        : Math.min(runFinished, pEnabledJobs > 0 ? pEnabledJobs : denom);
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
                } else if (isCancelled) {
                    notStartedCnt++;
                } else {
                    isWarningStatus = true;
                }
                if (isWarningStatus || pendingDirty > 0L) {
                    warningCnt++;
                }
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
        summary.setWarningBatches(warningCnt);
        summary.setNotStartedBatches(notStartedCnt);
        summary.setTotalJobs(totalJobsSum);
        summary.setTotalEnabledJobs(totalEnabledJobsSum);
        summary.setCompletedJobs(Math.min(completedJobsSum, totalEnabledJobsSum > 0 ? totalEnabledJobsSum : completedJobsSum));
        int overallPct = 0;
        if (totalEnabledJobsSum > 0) {
            overallPct = Math.min(100, (int) Math.round(summary.getCompletedJobs() * 100.0 / totalEnabledJobsSum));
        } else if (projects.size() > 0) {
            overallPct = Math.min(100, (int) Math.round(completedCnt * 100.0 / projects.size()));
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

    private static final class OverviewCacheSnapshot {
        final OverviewProgressPayload payload;
        final String storeKey;
        final long expiresAtMs;

        OverviewCacheSnapshot(OverviewProgressPayload payload, String storeKey, long expiresAtMs) {
            this.payload = payload;
            this.storeKey = storeKey;
            this.expiresAtMs = expiresAtMs;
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
        private Long id;
        private String moduleCode;
        private String name;
        private String owner;
        private String colorTone;
        private Integer sortOrder;
        private String remark;
    }

    @Data
    public static class OverviewSummary {
        private int totalModules;
        private int completedModules;
        private int totalBatches;
        private int runningBatches;
        private int completedBatches;
        private int warningBatches;
        private int notStartedBatches;
        private int totalJobs;
        private int totalEnabledJobs;
        private int completedJobs;
        private int overallProgressPct;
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
        private Long projectId;
        private String projectCode;
        private String projectName;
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
        private int runCount;
        private String status;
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
