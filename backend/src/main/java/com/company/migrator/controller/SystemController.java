package com.company.migrator.controller;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.company.migrator.common.AesGcmCryptoUtil;
import com.company.migrator.common.BizException;
import com.company.migrator.common.ErrorCode;
import com.company.migrator.common.Result;
import com.company.migrator.config.HotSwappableControlDataSource;
import com.company.migrator.config.MetaStoreConfig;
import com.company.migrator.config.MetaStoreSchemaInitializer;
import com.company.migrator.config.WorkDirManager;
import com.company.migrator.datasource.DynamicDataSourceManager;
import com.company.migrator.entity.MigDatasource;
import com.company.migrator.entity.MigExecBatch;
import com.company.migrator.entity.MigMappingJob;
import com.company.migrator.entity.MigProject;
import com.company.migrator.mapper.MigDatasourceMapper;
import com.company.migrator.mapper.MigExecBatchMapper;
import com.company.migrator.mapper.MigMappingJobMapper;
import com.company.migrator.mapper.MigProjectMapper;
import com.company.migrator.service.AuditLogService;
import com.company.migrator.service.DemoSandboxService;
import com.company.migrator.service.EngineTuningService;
import com.company.migrator.service.SystemBrandingService;
import com.company.migrator.spi.DialectRegistry;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class SystemController {
    private static final long COUNTS_CACHE_TTL_MS = 15_000L;

    private final DemoSandboxService demoSandboxService;
    private final WorkDirManager workDirManager;
    private final DialectRegistry dialectRegistry;
    private final MigDatasourceMapper datasourceMapper;
    private final MigProjectMapper projectMapper;
    private final MigMappingJobMapper jobMapper;
    private final MigExecBatchMapper batchMapper;
    private final HotSwappableControlDataSource controlDs;
    private final EngineTuningService engineTuningService;
    private final SystemBrandingService systemBrandingService;
    private final AuditLogService auditLogService;
    private final AesGcmCryptoUtil cryptoUtil;
    private final DynamicDataSourceManager dynamicDataSourceManager;
    private final Object countsLock = new Object();
    private volatile CountsSnapshot cachedCounts;

    public SystemController(DemoSandboxService demoSandboxService,
                            WorkDirManager workDirManager,
                            DialectRegistry dialectRegistry,
                            MigDatasourceMapper datasourceMapper,
                            MigProjectMapper projectMapper,
                            MigMappingJobMapper jobMapper,
                            MigExecBatchMapper batchMapper,
                            HotSwappableControlDataSource controlDs,
                            EngineTuningService engineTuningService,
                            SystemBrandingService systemBrandingService,
                            AuditLogService auditLogService,
                            AesGcmCryptoUtil cryptoUtil,
                            DynamicDataSourceManager dynamicDataSourceManager) {
        this.demoSandboxService = demoSandboxService;
        this.workDirManager = workDirManager;
        this.dialectRegistry = dialectRegistry;
        this.datasourceMapper = datasourceMapper;
        this.projectMapper = projectMapper;
        this.jobMapper = jobMapper;
        this.batchMapper = batchMapper;
        this.controlDs = controlDs;
        this.engineTuningService = engineTuningService;
        this.systemBrandingService = systemBrandingService;
        this.auditLogService = auditLogService;
        this.cryptoUtil = cryptoUtil;
        this.dynamicDataSourceManager = dynamicDataSourceManager;
    }

    @GetMapping("/api/system/branding")
    public Result<SystemBrandingService.SystemBrandingConfig> getBranding() {
        return Result.ok(systemBrandingService.getBranding());
    }

    @PutMapping("/api/system/branding")
    public Result<SystemBrandingService.SystemBrandingConfig> updateBranding(
            @RequestBody SystemBrandingService.SystemBrandingUpdateRequest req) {
        SystemBrandingService.SystemBrandingConfig res = systemBrandingService.updateBranding(req);
        auditLogService.recordSuccess("SYSTEM", "UPDATE_BRANDING", "system-branding", null,
                String.format("更新左上角项目显示名称: name=%s, mark=%s, tone=%s",
                        res.getDisplayProjectName(),
                        res.getDisplayLogoMark(), res.getBadgeTone()));
        return Result.ok(res);
    }

    @PostMapping("/api/system/branding/reset")
    public Result<SystemBrandingService.SystemBrandingConfig> resetBranding() {
        SystemBrandingService.SystemBrandingConfig res = systemBrandingService.resetBranding();
        auditLogService.recordSuccess("SYSTEM", "RESET_BRANDING", "system-branding", null,
                "恢复左上角项目显示名称为默认配置");
        return Result.ok(res);
    }

    @GetMapping("/api/system/tuning")
    public Result<EngineTuningService.EngineTuningView> getTuning() {
        return Result.ok(engineTuningService.getTuningView());
    }

    @PutMapping("/api/system/tuning")
    public Result<EngineTuningService.EngineTuningUpdateResult> updateTuning(
            @RequestBody EngineTuningService.EngineTuningConfig req) {
        EngineTuningService.EngineTuningUpdateResult res = engineTuningService.updateTuning(req);
        EngineTuningService.EngineTuningConfig cur = res.getCurrent();
        auditLogService.recordSuccess("SYSTEM", "UPDATE_TUNING", "engine-tuning", null,
                String.format("更新引擎性能调优参数: jobs=%d, shards=%d, sshShards=%d, batch=%dx%d, sshTimeout=%dms",
                        cur.getMaxConcurrentJobs(), cur.getMaxConcurrentShards(),
                        cur.getSshMaxConcurrentShards(), cur.getDefaultBatchSize(),
                        cur.getDefaultCommitBatchCount(), cur.getSshConnectionTimeoutMs()));
        return Result.ok(res);
    }

    @PostMapping("/api/system/tuning/reset")
    public Result<EngineTuningService.EngineTuningUpdateResult> resetTuning() {
        EngineTuningService.EngineTuningUpdateResult res = engineTuningService.resetDefaults();
        auditLogService.recordSuccess("SYSTEM", "RESET_TUNING", "engine-tuning", null,
                "恢复引擎性能调优参数为生产推荐默认值");
        return Result.ok(res);
    }

    @PostMapping("/api/demo/init")
    public Result<DemoSandboxService.DemoInitResult> initDemo() {
        invalidateCountsCache();
        try {
            return Result.ok(demoSandboxService.initDemoSandbox());
        } finally {
            invalidateCountsCache();
        }
    }

    /**
     * 写操作（数据源/项目增删改克隆恢复清理等）完成后立即失效 KPI 计数缓存，避免前端出现 15 秒统计滞后。
     */
    public void invalidateCountsCache() {
        synchronized (countsLock) {
            cachedCounts = null;
        }
    }

    @GetMapping("/api/system/info")
    public Result<Map<String, Object>> systemInfo(
            @RequestParam(defaultValue = "true") boolean includeCounts) {
        Runtime rt = Runtime.getRuntime();
        MetaStoreConfig ms = controlDs.getCurrentConfig();
        String storeKey = buildStoreKey(ms);

        Map<String, Object> info = new LinkedHashMap<String, Object>();
        info.put("appName", "通用异构数据库迁移平台 (DB Migrator)");
        info.put("version", "1.0.0-MVP");
        info.put("javaVersion", System.getProperty("java.version"));
        info.put("workDir", formatDisplayPath(workDirManager.getWorkDir(), "./data"));
        info.put("driversDir", formatDisplayPath(workDirManager.getDriversDir(), "./drivers"));
        info.put("dialectCount", dialectRegistry.listDescriptors().size());

        if (includeCounts) {
            CountsSnapshot snap = getOrLoadCounts(storeKey);
            info.put("datasourceCount", snap.datasourceCount);
            info.put("projectCount", snap.projectCount);
            info.put("jobCount", snap.jobCount);
            info.put("batchCount", snap.batchCount);
        } else {
            CountsSnapshot snap = cachedCounts;
            if (snap != null && storeKey.equals(snap.storeKey)) {
                info.put("datasourceCount", snap.datasourceCount);
                info.put("projectCount", snap.projectCount);
                info.put("jobCount", snap.jobCount);
                info.put("batchCount", snap.batchCount);
            } else {
                info.put("datasourceCount", -1L);
                info.put("projectCount", -1L);
                info.put("jobCount", -1L);
                info.put("batchCount", -1L);
            }
        }

        info.put("heapUsedMb", (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024));
        info.put("heapMaxMb", rt.maxMemory() / (1024 * 1024));
        info.put("metaStoreType", ms != null ? ms.getStorageType() : "EMBEDDED_H2");
        info.put("metaStoreDbType", ms != null ? ms.getDbType() : "H2");
        info.put("metaStoreSchema", ms != null ? ms.getSchema() : "");
        info.put("metaStoreTablePrefix", MetaStoreSchemaInitializer.TABLE_PREFIX);
        info.put("branding", systemBrandingService.getBranding());
        info.put("crypto", cryptoUtil.getDiagnostics());
        info.put("poolSummary", buildPoolSummary());
        return Result.ok(info);
    }

    @GetMapping("/api/system/pools")
    public Result<Map<String, Object>> getConnectionPools() {
        return Result.ok(buildConnectionPoolsSnapshot());
    }

    @PostMapping("/api/system/pools/{dsId}/evict")
    public Result<Map<String, Object>> evictConnectionPool(@PathVariable Long dsId) {
        MigDatasource ds = datasourceMapper.selectById(dsId);
        if (ds == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "数据源不存在或已删除: " + dsId);
        }
        dynamicDataSourceManager.evict(dsId);
        auditLogService.recordSuccess("SYSTEM", "EVICT_POOL", ds.getName(), null,
                String.format("手动释放数据源连接池 #%d (%s · %s)", dsId, ds.getName(), ds.getDbType()));
        return Result.ok(buildConnectionPoolsSnapshot());
    }

    private Map<String, Object> buildPoolSummary() {
        HikariDataSource ctrlHikari = controlDs.getActivePool();
        DynamicDataSourceManager.PoolRuntimeStats ctrlStats =
                DynamicDataSourceManager.extractPoolStats(null, ctrlHikari, false, false);
        Map<Long, DynamicDataSourceManager.PoolRuntimeStats> dynMap = dynamicDataSourceManager.snapshotPools();

        int poolCount = ctrlStats.isInitialized() ? 1 : 0;
        int dynamicPoolCount = dynMap.size();
        poolCount += dynamicPoolCount;
        int active = ctrlStats.getActiveConnections();
        int idle = ctrlStats.getIdleConnections();
        int total = ctrlStats.getTotalConnections();
        int max = ctrlStats.getMaxPoolSize();
        int awaiting = ctrlStats.getThreadsAwaitingConnection();

        for (DynamicDataSourceManager.PoolRuntimeStats s : dynMap.values()) {
            active += s.getActiveConnections();
            idle += s.getIdleConnections();
            total += s.getTotalConnections();
            max += s.getMaxPoolSize();
            awaiting += s.getThreadsAwaitingConnection();
        }

        Map<String, Object> summary = new LinkedHashMap<String, Object>();
        summary.put("poolCount", poolCount);
        summary.put("dynamicPoolCount", dynamicPoolCount);
        summary.put("activeConnections", active);
        summary.put("idleConnections", idle);
        summary.put("totalConnections", total);
        summary.put("maxPoolSize", max);
        summary.put("threadsAwaitingConnection", awaiting);
        return summary;
    }

    private Map<String, Object> buildConnectionPoolsSnapshot() {
        MetaStoreConfig ms = controlDs.getCurrentConfig();
        HikariDataSource ctrlHikari = controlDs.getActivePool();
        DynamicDataSourceManager.PoolRuntimeStats ctrlStats =
                DynamicDataSourceManager.extractPoolStats(null, ctrlHikari, false, false);

        Map<String, Object> ctrlItem = toPoolItemMap(ctrlStats);
        ctrlItem.put("kind", "CONTROL_PLANE");
        ctrlItem.put("name", "系统管控库");
        ctrlItem.put("role", "CONTROL_PLANE");
        ctrlItem.put("dbType", ms != null && ms.getDbType() != null ? ms.getDbType() : "H2");
        ctrlItem.put("schema", ms != null ? ms.getSchema() : "");
        ctrlItem.put("storageType", ms != null ? ms.getStorageType() : "EMBEDDED_H2");

        Map<Long, DynamicDataSourceManager.PoolRuntimeStats> dynMap = dynamicDataSourceManager.snapshotPools();
        List<MigDatasource> allDs = datasourceMapper.selectList(
                new LambdaQueryWrapper<MigDatasource>().orderByDesc(MigDatasource::getUpdatedAt));
        int defaultDynMax = dynamicDataSourceManager.getConfiguredDynamicMaxPoolSize();

        List<Map<String, Object>> dsItems = new ArrayList<Map<String, Object>>();
        int active = ctrlStats.getActiveConnections();
        int idle = ctrlStats.getIdleConnections();
        int total = ctrlStats.getTotalConnections();
        int max = ctrlStats.getMaxPoolSize();
        int awaiting = ctrlStats.getThreadsAwaitingConnection();
        int activeDynamicCount = 0;

        if (allDs != null) {
            for (MigDatasource ds : allDs) {
                if (ds == null || ds.getId() == null) {
                    continue;
                }
                DynamicDataSourceManager.PoolRuntimeStats s = dynMap.get(ds.getId());
                Map<String, Object> item;
                if (s != null && s.isInitialized()) {
                    activeDynamicCount++;
                    active += s.getActiveConnections();
                    idle += s.getIdleConnections();
                    total += s.getTotalConnections();
                    max += s.getMaxPoolSize();
                    awaiting += s.getThreadsAwaitingConnection();
                    item = toPoolItemMap(s);
                } else {
                    DynamicDataSourceManager.PoolRuntimeStats idleStub = new DynamicDataSourceManager.PoolRuntimeStats();
                    idleStub.setDatasourceId(ds.getId());
                    idleStub.setInitialized(false);
                    idleStub.setMaxPoolSize(defaultDynMax);
                    idleStub.setSshEnabled(dynamicDataSourceManager.isSshTunnelEnabled(ds));
                    idleStub.setSshAlive(false);
                    item = toPoolItemMap(idleStub);
                }
                item.put("kind", "DATASOURCE");
                item.put("datasourceId", String.valueOf(ds.getId()));
                item.put("name", ds.getName());
                item.put("role", ds.getRole());
                item.put("dbType", ds.getDbType());
                item.put("host", ds.getHost());
                item.put("port", ds.getPort());
                item.put("schema", ds.getDefaultSchema());
                dsItems.add(item);
            }
        }

        Collections.sort(dsItems, new Comparator<Map<String, Object>>() {
            @Override
            public int compare(Map<String, Object> a, Map<String, Object> b) {
                boolean initA = Boolean.TRUE.equals(a.get("initialized"));
                boolean initB = Boolean.TRUE.equals(b.get("initialized"));
                if (initA != initB) {
                    return initA ? -1 : 1;
                }
                int waitCmp = Integer.compare(intVal(b.get("threadsAwaitingConnection")), intVal(a.get("threadsAwaitingConnection")));
                if (waitCmp != 0) {
                    return waitCmp;
                }
                int actCmp = Integer.compare(intVal(b.get("activeConnections")), intVal(a.get("activeConnections")));
                if (actCmp != 0) {
                    return actCmp;
                }
                return Integer.compare(intVal(b.get("totalConnections")), intVal(a.get("totalConnections")));
            }
        });

        Map<String, Object> summary = new LinkedHashMap<String, Object>();
        summary.put("poolCount", (ctrlStats.isInitialized() ? 1 : 0) + activeDynamicCount);
        summary.put("dynamicPoolCount", activeDynamicCount);
        summary.put("configuredDatasourceCount", dsItems.size());
        summary.put("activeConnections", active);
        summary.put("idleConnections", idle);
        summary.put("totalConnections", total);
        summary.put("maxPoolSize", max);
        summary.put("threadsAwaitingConnection", awaiting);

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("capturedAt", System.currentTimeMillis());
        out.put("summary", summary);
        out.put("controlPlane", ctrlItem);
        out.put("datasources", dsItems);
        return out;
    }

    private static Map<String, Object> toPoolItemMap(DynamicDataSourceManager.PoolRuntimeStats s) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("initialized", s.isInitialized());
        m.put("poolName", s.getPoolName());
        m.put("activeConnections", s.getActiveConnections());
        m.put("idleConnections", s.getIdleConnections());
        m.put("totalConnections", s.getTotalConnections());
        m.put("maxPoolSize", s.getMaxPoolSize());
        m.put("minIdle", s.getMinIdle());
        m.put("threadsAwaitingConnection", s.getThreadsAwaitingConnection());
        m.put("connectionTimeoutMs", s.getConnectionTimeoutMs());
        m.put("idleTimeoutMs", s.getIdleTimeoutMs());
        m.put("maxLifetimeMs", s.getMaxLifetimeMs());
        m.put("sshEnabled", s.isSshEnabled());
        m.put("sshAlive", s.isSshAlive());
        return m;
    }

    private static int intVal(Object o) {
        return o instanceof Number ? ((Number) o).intValue() : 0;
    }

    private CountsSnapshot getOrLoadCounts(String storeKey) {
        long now = System.currentTimeMillis();
        CountsSnapshot snap = cachedCounts;
        if (snap != null && snap.expiresAtMs > now && storeKey.equals(snap.storeKey)) {
            return snap;
        }
        synchronized (countsLock) {
            now = System.currentTimeMillis();
            snap = cachedCounts;
            if (snap != null && snap.expiresAtMs > now && storeKey.equals(snap.storeKey)) {
                return snap;
            }
            List<MigProject> activeProjects = projectMapper.selectList(
                    new LambdaQueryWrapper<MigProject>().select(MigProject::getId));
            List<Long> activeProjectIds = new ArrayList<Long>();
            if (activeProjects != null) {
                for (MigProject p : activeProjects) {
                    if (p != null && p.getId() != null) {
                        activeProjectIds.add(p.getId());
                    }
                }
            }
            long activeJobCount = activeProjectIds.isEmpty()
                    ? 0L
                    : safeCount(jobMapper.selectCount(
                            new LambdaQueryWrapper<MigMappingJob>().in(MigMappingJob::getProjectId, activeProjectIds)));
            long activeBatchCount = activeProjectIds.isEmpty()
                    ? 0L
                    : safeCount(batchMapper.selectCount(
                            new LambdaQueryWrapper<MigExecBatch>().in(MigExecBatch::getProjectId, activeProjectIds)));
            CountsSnapshot fresh = new CountsSnapshot(
                    safeCount(datasourceMapper.selectCount(null)),
                    activeProjectIds.size(),
                    activeJobCount,
                    activeBatchCount,
                    storeKey,
                    now + COUNTS_CACHE_TTL_MS);
            cachedCounts = fresh;
            return fresh;
        }
    }

    private static long safeCount(Long val) {
        return val != null ? val : 0L;
    }

    private static String formatDisplayPath(Path path, String fallback) {
        if (path == null) {
            return fallback;
        }
        if (!path.isAbsolute()) {
            String normalized = path.normalize().toString().replace('\\', '/');
            if (normalized.isEmpty() || ".".equals(normalized)) {
                return ".";
            }
            if (normalized.startsWith("./") || normalized.startsWith("../")) {
                return normalized;
            }
            return "./" + normalized;
        }
        try {
            Path cwd = Paths.get("").toAbsolutePath().normalize();
            Path abs = path.toAbsolutePath().normalize();
            if (abs.startsWith(cwd)) {
                String rel = cwd.relativize(abs).toString().replace('\\', '/');
                return rel.isEmpty() ? "." : "./" + rel;
            }
            Path name = abs.getFileName();
            return name != null ? "./" + name.toString() : fallback;
        } catch (Exception ignored) {
            Path name = path.getFileName();
            return name != null ? "./" + name.toString() : fallback;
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

    private static final class CountsSnapshot {
        final long datasourceCount;
        final long projectCount;
        final long jobCount;
        final long batchCount;
        final String storeKey;
        final long expiresAtMs;

        CountsSnapshot(long datasourceCount, long projectCount, long jobCount, long batchCount,
                       String storeKey, long expiresAtMs) {
            this.datasourceCount = datasourceCount;
            this.projectCount = projectCount;
            this.jobCount = jobCount;
            this.batchCount = batchCount;
            this.storeKey = storeKey;
            this.expiresAtMs = expiresAtMs;
        }
    }
}
