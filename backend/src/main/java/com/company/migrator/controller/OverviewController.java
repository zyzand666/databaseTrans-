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
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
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
    private static final Pattern SQL_TABLE_REF_PATTERN = Pattern.compile(
            "(?i)\\b(?:from|join)\\s+([\"`\\[]?[a-zA-Z0-9_$.]+[\"`\\]]?)");
    private static final Pattern CTE_ALIAS_PATTERN = Pattern.compile(
            "(?i)(?:\\bwith\\s+|,\\s*)([a-zA-Z_][a-zA-Z0-9_]*)\\s+as\\s*\\(");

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
    private final Map<String, ProjectAssetSummary> assetSummaryCache = new ConcurrentHashMap<String, ProjectAssetSummary>();
    private volatile OverviewCacheSnapshot cachedOverview;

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
            OverviewProgressPayload payload = loadOverviewProgressPayload(storeKey);
            cachedOverview = new OverviewCacheSnapshot(payload, storeKey, System.currentTimeMillis() + OVERVIEW_CACHE_TTL_MS);
            return Result.ok(payload);
        }
    }

    private OverviewProgressPayload loadOverviewProgressPayload(String storeKey) {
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

        // 1. GROUP BY query for job counts + lightweight DSL change fingerprint (ZERO CLOB reads on cache hit!)
        Map<Long, int[]> jobCountsByProject = new HashMap<Long, int[]>();
        Map<Long, String> jobFingerprintByProject = new HashMap<Long, String>();
        for (int i = 0; i < activeProjectIds.size(); i += IN_CLAUSE_CHUNK_SIZE) {
            List<Long> chunk = activeProjectIds.subList(i, Math.min(activeProjectIds.size(), i + IN_CLAUSE_CHUNK_SIZE));
            List<Map<String, Object>> jobStats = jobMapper.selectMaps(
                    new QueryWrapper<MigMappingJob>()
                            .select("project_id, COUNT(*) AS total_cnt, "
                                    + "SUM(CASE WHEN enabled = 1 THEN 1 ELSE 0 END) AS enabled_cnt, "
                                    + "SUM(COALESCE(version, 0)) AS ver_sum, "
                                    + "MAX(updated_at) AS max_upd")
                            .in("project_id", chunk)
                            .groupBy("project_id"));
            if (jobStats != null) {
                for (Map<String, Object> row : jobStats) {
                    Long pid = toLong(getIgnoreCase(row, "project_id"));
                    if (pid == null || !activeProjectIdSet.contains(pid)) continue;
                    int totalCnt = (int) toLongPrimitive(getIgnoreCase(row, "total_cnt"));
                    int enabledCnt = (int) toLongPrimitive(getIgnoreCase(row, "enabled_cnt"));
                    long verSum = toLongPrimitive(getIgnoreCase(row, "ver_sum"));
                    Object maxUpd = getIgnoreCase(row, "max_upd");
                    jobCountsByProject.put(pid, new int[]{totalCnt, enabledCnt});
                    jobFingerprintByProject.put(pid, totalCnt + "|" + enabledCnt + "|" + verSum + "|" + (maxUpd != null ? maxUpd.toString() : ""));
                }
            }
        }

        // Incremental asset summary cache refresh (only parses CLOB dsl_json for projects whose fingerprint changed)
        Map<Long, ProjectAssetSummary> assetByProject = resolveProjectAssetSummaries(
                storeKey, projects, jobFingerprintByProject);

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

        // 3b. Single GROUP BY query for MigVerifyReport on latest runs + latest MigFullVerifyRun per project (ZERO N+1)
        Map<Long, int[]> verifyReportByRun = new HashMap<Long, int[]>();
        if (!latestRunIds.isEmpty() && verifyReportMapper != null) {
            for (int i = 0; i < latestRunIds.size(); i += IN_CLAUSE_CHUNK_SIZE) {
                List<Long> chunk = latestRunIds.subList(i, Math.min(latestRunIds.size(), i + IN_CLAUSE_CHUNK_SIZE));
                List<Map<String, Object>> vrStats = verifyReportMapper.selectMaps(
                        new QueryWrapper<MigVerifyReport>()
                                .select("batch_id, COUNT(*) AS total_cnt, SUM(CASE WHEN passed = 1 THEN 1 ELSE 0 END) AS pass_cnt")
                                .in("batch_id", chunk)
                                .groupBy("batch_id"));
                if (vrStats != null) {
                    for (Map<String, Object> row : vrStats) {
                        Long bid = toLong(getIgnoreCase(row, "batch_id"));
                        if (bid != null) {
                            verifyReportByRun.put(bid, new int[]{
                                    (int) toLongPrimitive(getIgnoreCase(row, "total_cnt")),
                                    (int) toLongPrimitive(getIgnoreCase(row, "pass_cnt"))
                            });
                        }
                    }
                }
            }
        }
        Map<Long, MigFullVerifyRun> latestFullVerifyByProject = new HashMap<Long, MigFullVerifyRun>();
        if (fullVerifyRunMapper != null) {
            LinkedHashSet<Long> latestFvIds = new LinkedHashSet<Long>();
            for (int i = 0; i < activeProjectIds.size(); i += IN_CLAUSE_CHUNK_SIZE) {
                List<Long> chunk = activeProjectIds.subList(i, Math.min(activeProjectIds.size(), i + IN_CLAUSE_CHUNK_SIZE));
                List<Map<String, Object>> fvAgg = fullVerifyRunMapper.selectMaps(
                        new QueryWrapper<MigFullVerifyRun>()
                                .select("project_id, MAX(id) AS latest_id")
                                .in("project_id", chunk)
                                .groupBy("project_id"));
                if (fvAgg != null) {
                    for (Map<String, Object> row : fvAgg) {
                        Long fvId = toLong(getIgnoreCase(row, "latest_id"));
                        if (fvId != null) {
                            latestFvIds.add(fvId);
                        }
                    }
                }
            }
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
                            if (fv != null && fv.getProjectId() != null) {
                                latestFullVerifyByProject.put(fv.getProjectId(), fv);
                            }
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
                String sKey = (srcDs.getDbType() != null ? srcDs.getDbType() : "") + "|" + (p.getSourceSchema() != null ? p.getSourceSchema() : "");
                srcArchFreq.put(sKey, srcArchFreq.getOrDefault(sKey, 0) + 1);
                srcArchMeta.put(sKey, new String[]{srcDs.getDbType(), p.getSourceSchema(), srcDs.getName()});
                distinctSrcSchemas.add(sKey);
            }
            if (tgtDs != null) {
                item.setTargetDsName(tgtDs.getName());
                item.setTargetDbType(tgtDs.getDbType());
                String tKey = (tgtDs.getDbType() != null ? tgtDs.getDbType() : "") + "|" + (p.getTargetSchema() != null ? p.getTargetSchema() : "");
                tgtArchFreq.put(tKey, tgtArchFreq.getOrDefault(tKey, 0) + 1);
                tgtArchMeta.put(tKey, new String[]{tgtDs.getDbType(), p.getTargetSchema(), tgtDs.getName()});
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
                globalSrcTables.addAll(asset.sourceTables);
                globalTgtTables.addAll(asset.targetTables);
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

            // Compute real verification status for this batch
            String verifyStatus = resolveBatchVerifyStatus(latest, verifyReportByRun, latestFullVerifyByProject.get(p.getId()));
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
        summary.setCompletedJobs(Math.min(completedJobsSum, totalEnabledJobsSum > 0 ? totalEnabledJobsSum : completedJobsSum));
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

    private Map<Long, ProjectAssetSummary> resolveProjectAssetSummaries(
            String storeKey,
            List<MigProject> projects,
            Map<Long, String> fingerprintByProject) {
        Map<Long, ProjectAssetSummary> out = new HashMap<Long, ProjectAssetSummary>(projects.size() * 2);
        Map<Long, MigProject> projById = new HashMap<Long, MigProject>(projects.size() * 2);
        List<Long> dirtyProjectIds = new ArrayList<Long>();

        for (MigProject p : projects) {
            if (p == null || p.getId() == null) continue;
            projById.put(p.getId(), p);
            String fp = fingerprintByProject.get(p.getId());
            if (fp == null) {
                out.put(p.getId(), ProjectAssetSummary.EMPTY);
                continue;
            }
            String cacheKey = storeKey + "|" + p.getId();
            ProjectAssetSummary cached = assetSummaryCache.get(cacheKey);
            if (cached != null && fp.equals(cached.fingerprint)) {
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
                                .in(MigMappingJob::getProjectId, chunk));
                if (rows != null) {
                    for (MigMappingJob job : rows) {
                        if (job == null || job.getProjectId() == null) continue;
                        jobsByProj.computeIfAbsent(job.getProjectId(), k -> new ArrayList<MigMappingJob>()).add(job);
                    }
                }
            }
            for (Long pid : dirtyProjectIds) {
                String fp = fingerprintByProject.get(pid);
                MigProject p = projById.get(pid);
                List<MigMappingJob> jobs = jobsByProj.getOrDefault(pid, Collections.<MigMappingJob>emptyList());
                ProjectAssetSummary computed = computeProjectAssetSummary(fp, p, jobs);
                assetSummaryCache.put(storeKey + "|" + pid, computed);
                out.put(pid, computed);
            }
        }
        return out;
    }

    private ProjectAssetSummary computeProjectAssetSummary(String fp, MigProject project, List<MigMappingJob> jobs) {
        if (jobs == null || jobs.isEmpty()) {
            return new ProjectAssetSummary(fp, Collections.<String>emptySet(), Collections.<String>emptySet(),
                    0, 0, Collections.<String>emptyList(), "LOW");
        }
        Set<String> srcTables = new LinkedHashSet<String>();
        Set<String> tgtTables = new LinkedHashSet<String>();
        LinkedHashSet<String> patternSet = new LinkedHashSet<String>();
        int totalFields = 0;
        int pendingReviews = 0;
        String defSrcSchema = project != null && project.getSourceSchema() != null ? project.getSourceSchema().trim().toLowerCase(Locale.ROOT) : "";
        String defTgtSchema = project != null && project.getTargetSchema() != null ? project.getTargetSchema().trim().toLowerCase(Locale.ROOT) : "";

        for (MigMappingJob job : jobs) {
            if (job == null || (job.getEnabled() != null && job.getEnabled() == 0)) {
                continue;
            }
            String mt = job.getMappingType() != null ? job.getMappingType().trim().toUpperCase(Locale.ROOT) : "";
            if ("ONE_TO_ONE".equals(mt) || "1:1".equals(mt)) patternSet.add("1:1");
            else if ("N_TO_ONE".equals(mt) || "N:1".equals(mt)) patternSet.add("N:1");
            else if ("ONE_TO_N".equals(mt) || "1:N".equals(mt)) patternSet.add("1:N");
            else if ("M_TO_N".equals(mt) || "M:N".equals(mt)) patternSet.add("M:N");

            String depJson = job.getDependsOnJson();
            if (depJson != null && depJson.trim().length() > 2 && !"[]".equals(depJson.trim())) {
                patternSet.add("DAG");
            }

            if (job.getDslJson() == null || job.getDslJson().trim().isEmpty() || objectMapper == null) {
                continue;
            }
            try {
                MappingJobDsl dsl = objectMapper.readValue(job.getDslJson(), MappingJobDsl.class);
                if (dsl == null) continue;
                if (dsl.getDependsOn() != null && !dsl.getDependsOn().isEmpty()) {
                    patternSet.add("DAG");
                }
                MappingJobDsl.SourceSpec src = dsl.getSource();
                if (src != null) {
                    String sMode = src.getMode() != null ? src.getMode().trim().toUpperCase(Locale.ROOT) : "SINGLE";
                    if ("CUSTOM_SQL".equals(sMode)) {
                        patternSet.add("SQL");
                        extractSqlSourceTables(src.getCustomSql(), defSrcSchema, srcTables);
                    } else if ("UNION".equals(sMode)) {
                        patternSet.add("N:1");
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
                            if (!patternSet.contains("M:N") && !patternSet.contains("1:N")) {
                                patternSet.add("N:1");
                            }
                            for (MappingJobDsl.JoinSpec j : src.getJoins()) {
                                if (j != null) addQualifiedTable(srcTables, j.getSchema(), j.getTable(), defSrcSchema);
                            }
                        }
                    }
                }
                if (dsl.getTargets() != null) {
                    if (dsl.getTargets().size() > 1 && !patternSet.contains("M:N")) {
                        patternSet.add("1:N");
                    }
                    for (MappingJobDsl.TargetTableSpec ts : dsl.getTargets()) {
                        if (ts == null) continue;
                        addQualifiedTable(tgtTables, ts.getSchema(), ts.getTable(), defTgtSchema);
                        if (ts.getRowExplode() != null && ts.getRowExplode().isEnabled()) {
                            if (!patternSet.contains("M:N")) patternSet.add("1:N");
                        }
                        if (ts.getFieldMappings() != null) {
                            for (MappingJobDsl.FieldMappingSpec fm : ts.getFieldMappings()) {
                                if (MappingJobDsl.hasTargetCol(fm)) {
                                    totalFields++;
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
        return new ProjectAssetSummary(fp,
                Collections.unmodifiableSet(srcTables),
                Collections.unmodifiableSet(tgtTables),
                totalFields,
                pendingReviews,
                Collections.unmodifiableList(patterns),
                complexity);
    }

    private static void addQualifiedTable(Set<String> set, String schema, String table, String fallbackSchema) {
        if (table == null || table.trim().isEmpty()) return;
        String cleanTbl = table.trim().replace("\"", "").replace("`", "").replace("[", "").replace("]", "").toLowerCase(Locale.ROOT);
        if (cleanTbl.isEmpty() || "dual".equals(cleanTbl)) return;
        if (cleanTbl.contains(".")) {
            set.add(cleanTbl);
            return;
        }
        String sch = (schema != null && !schema.trim().isEmpty()) ? schema.trim().toLowerCase(Locale.ROOT) : fallbackSchema;
        set.add((sch != null && !sch.isEmpty()) ? (sch + "." + cleanTbl) : cleanTbl);
    }

    private static void extractSqlSourceTables(String sql, String fallbackSchema, Set<String> out) {
        if (sql == null || sql.trim().isEmpty()) return;
        Set<String> ctes = new HashSet<String>();
        Matcher cm = CTE_ALIAS_PATTERN.matcher(sql);
        while (cm.find()) {
            ctes.add(cm.group(1).toLowerCase(Locale.ROOT));
        }
        Matcher m = SQL_TABLE_REF_PATTERN.matcher(sql);
        while (m.find()) {
            String raw = m.group(1).replace("\"", "").replace("`", "").replace("[", "").replace("]", "").trim();
            if (raw.isEmpty() || raw.startsWith("(")) continue;
            String lower = raw.toLowerCase(Locale.ROOT);
            if ("dual".equals(lower) || ctes.contains(lower)) continue;
            if (lower.contains(".")) {
                out.add(lower);
            } else {
                addQualifiedTable(out, fallbackSchema, lower, fallbackSchema);
            }
        }
    }

    private static String resolveBatchVerifyStatus(MigExecBatch latestRun,
                                                   Map<Long, int[]> verifyReportByRun,
                                                   MigFullVerifyRun latestFullVerify) {
        if (latestRun == null || latestRun.getId() == null) {
            return "UNVERIFIED";
        }
        if (!"SUCCESS".equalsIgnoreCase(latestRun.getStatus()) && !"PARTIAL_FAIL".equalsIgnoreCase(latestRun.getStatus())) {
            return "UNVERIFIED";
        }
        if (latestFullVerify != null
                && (latestFullVerify.getBatchId() == null || latestRun.getId().equals(latestFullVerify.getBatchId()))) {
            String st = latestFullVerify.getStatus() != null ? latestFullVerify.getStatus().trim().toUpperCase(Locale.ROOT) : "";
            if ("SUCCESS".equals(st) || "COMPLETED".equals(st) || "PASSED".equals(st)) {
                long diffRows = latestFullVerify.getDiffRows() != null ? latestFullVerify.getDiffRows() : 0L;
                int tDiff = latestFullVerify.getTableDiff() != null ? latestFullVerify.getTableDiff() : 0;
                int tFail = latestFullVerify.getTableFailed() != null ? latestFullVerify.getTableFailed() : 0;
                return (diffRows == 0L && tDiff == 0 && tFail == 0) ? "PASSED" : "DIFF";
            }
            if ("FAILED".equals(st)) {
                return "DIFF";
            }
        }
        int[] vr = verifyReportByRun.get(latestRun.getId());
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
                "", Collections.<String>emptySet(), Collections.<String>emptySet(),
                0, 0, Collections.<String>emptyList(), "LOW");
        final String fingerprint;
        final Set<String> sourceTables;
        final Set<String> targetTables;
        final int totalFields;
        final int pendingReviewFields;
        final List<String> patterns;
        final String complexityLevel;

        ProjectAssetSummary(String fingerprint, Set<String> sourceTables, Set<String> targetTables,
                            int totalFields, int pendingReviewFields, List<String> patterns, String complexityLevel) {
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
        private int mappedSourceTables;
        private int mappedTargetTables;
        private int totalFields;
        private int pendingReviewFields;
        private List<String> patterns;
        private String complexityLevel;
        private String verifyStatus;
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
