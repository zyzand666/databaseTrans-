package com.company.migrator.controller;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.company.migrator.common.AesGcmCryptoUtil;
import com.company.migrator.common.Result;
import com.company.migrator.config.HotSwappableControlDataSource;
import com.company.migrator.config.MetaStoreConfig;
import com.company.migrator.config.MetaStoreSchemaInitializer;
import com.company.migrator.config.WorkDirManager;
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
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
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
                            AesGcmCryptoUtil cryptoUtil) {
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
        return Result.ok(info);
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
