package com.company.migrator.service;

import com.company.migrator.common.BizException;
import com.company.migrator.common.ErrorCode;
import com.company.migrator.config.MigratorProperties;
import com.company.migrator.config.WorkDirManager;
import com.company.migrator.datasource.DynamicDataSourceManager;
import com.company.migrator.engine.BatchOrchestrator;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import javax.annotation.PostConstruct;
import lombok.Data;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;

/**
 * Runtime-configurable Engine Performance Tuning Service.
 * Persists overrides to <workDir>/engine-tuning.json and hot-applies to MigratorProperties,
 * ETL ThreadPoolExecutors, and dynamic HikariCP pools without restarting the server.
 */
@Service
public class EngineTuningService {
    private static final Logger log = LoggerFactory.getLogger(EngineTuningService.class);
    private static final String TUNING_FILE = "engine-tuning.json";
    private static final String RECOMMENDED_8C32G_JVM_ARGS =
            "java -Xms16g -Xmx16g -XX:+UseG1GC -XX:MaxGCPauseMillis=150 -XX:G1HeapRegionSize=16m "
            + "-XX:InitiatingHeapOccupancyPercent=45 -XX:ParallelGCThreads=8 -XX:ConcGCThreads=2 "
            + "-XX:+ParallelRefProcEnabled -XX:+AlwaysPreTouch -XX:+UseStringDeduplication "
            + "-XX:MetaspaceSize=256m -XX:MaxMetaspaceSize=512m -XX:MaxDirectMemorySize=2g "
            + "-XX:+HeapDumpOnOutOfMemoryError -XX:HeapDumpPath=./data/logs/heapdump.hprof "
            + "-jar db-migrator-app.jar --server.port=8899";
    private static final String RECOMMENDED_WINDOWS_JVM_ARGS =
            "java -Xms1g -Xmx4g -XX:+UseG1GC -XX:MaxGCPauseMillis=150 -jar db-migrator-app.jar --server.port=8899";

    private final MigratorProperties properties;
    private final WorkDirManager workDirManager;
    private final ObjectMapper objectMapper;
    private final DynamicDataSourceManager dsManager;
    private final BatchOrchestrator orchestrator;
    private final ExecutorService jobExecutor;
    private final ExecutorService taskExecutor;
    private final ExecutorService shardExecutor;
    private final ExecutorService readerExecutor;
    private final ExecutorService writerExecutor;
    private final Object lock = new Object();

    public EngineTuningService(
            MigratorProperties properties,
            WorkDirManager workDirManager,
            ObjectMapper objectMapper,
            DynamicDataSourceManager dsManager,
            @Lazy BatchOrchestrator orchestrator,
            @Qualifier("etlJobExecutor") ExecutorService jobExecutor,
            @Qualifier("etlTaskExecutor") ExecutorService taskExecutor,
            @Qualifier("etlShardExecutor") ExecutorService shardExecutor,
            @Qualifier("etlReaderExecutor") ExecutorService readerExecutor,
            @Qualifier("etlWriterExecutor") ExecutorService writerExecutor) {
        this.properties = properties;
        this.workDirManager = workDirManager;
        this.objectMapper = objectMapper;
        this.dsManager = dsManager;
        this.orchestrator = orchestrator;
        this.jobExecutor = jobExecutor;
        this.taskExecutor = taskExecutor;
        this.shardExecutor = shardExecutor;
        this.readerExecutor = readerExecutor;
        this.writerExecutor = writerExecutor;
    }

    @PostConstruct
    public void loadPersistedTuning() {
        Path file = getConfigFile();
        if (!Files.exists(file)) {
            return;
        }
        try {
            String json = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
            if (json.startsWith("\uFEFF")) {
                json = json.substring(1);
            }
            if (json.trim().isEmpty()) {
                return;
            }
            JsonNode tree = objectMapper.readTree(json);
            EngineTuningConfig saved = objectMapper.readValue(json, EngineTuningConfig.class);
            if (saved != null) {
                applyLegacyMissingFieldDefaults(saved, tree);
                sanitizeAndApply(saved);
                resizeThreadPools();
                log.info("Loaded engine performance tuning from {}: jobs={}, shards={}, sshShards={}, batch={}x{}, sshTimeout={}ms, lookupL1={}, lookupL2={}, lookupCache={}, joinPushdown={}",
                        file.toAbsolutePath(),
                        properties.getMaxConcurrentJobs(),
                        properties.getMaxConcurrentShards(),
                        properties.getSshMaxConcurrentShards(),
                        properties.getDefaultBatchSize(),
                        properties.getDefaultCommitBatchCount(),
                        properties.getSshConnectionTimeoutMs(),
                        properties.getLookupSmallTablePreloadThreshold(),
                        properties.getLookupOffHeapPreloadThreshold(),
                        properties.getLookupCacheMaxEntries(),
                        properties.isEnableSourceLookupJoinPushdown());
            }
        } catch (Exception ex) {
            log.warn("Failed to load persisted engine-tuning.json (falling back to optimal defaults): {}", ex.getMessage());
        }
    }

    public EngineTuningView getTuningView() {
        synchronized (lock) {
            EngineTuningView view = new EngineTuningView();
            view.setCurrent(snapshotFromProperties());
            view.setDefaults(buildOptimalDefaults());
            view.setPresets(buildPresets());
            view.setActiveBatchRunning(orchestrator != null && orchestrator.hasActiveBatches());
            view.setConfigFilePath(getConfigFile().toAbsolutePath().toString());
            view.setCustomized(Files.exists(getConfigFile()));
            view.setDetectedCpuCores(Runtime.getRuntime().availableProcessors());
            view.setDetectedJvmMaxHeapMb(Runtime.getRuntime().maxMemory() / (1024L * 1024L));
            view.setDetectedOsName(detectOsName());
            view.setRecommended8c32gJvmArgs(RECOMMENDED_8C32G_JVM_ARGS);
            view.setRecommendedWindowsJvmArgs(RECOMMENDED_WINDOWS_JVM_ARGS);
            return view;
        }
    }

    public EngineTuningUpdateResult updateTuning(EngineTuningConfig req) {
        if (req == null) {
            throw new BizException(ErrorCode.INVALID_PARAM, "性能调优配置不能为空");
        }
        validate(req);
        synchronized (lock) {
            boolean poolChanged = isPoolConfigChanged(req);
            sanitizeAndApply(req);
            persistToFile(snapshotFromProperties());
            resizeThreadPools();

            boolean poolsRecreated = false;
            boolean activeBatch = orchestrator != null && orchestrator.hasActiveBatches();
            if (poolChanged && !activeBatch) {
                dsManager.evictPoolsOnly();
                poolsRecreated = true;
            }

            EngineTuningUpdateResult result = new EngineTuningUpdateResult();
            result.setCurrent(snapshotFromProperties());
            result.setPoolsRecreated(poolsRecreated);
            result.setActiveBatchRunning(activeBatch);
            if (poolChanged && activeBatch) {
                result.setMessage("参数已保存并实时生效；当前存在运行中批次，连接池参数将在下一次新建连接池时生效。");
            } else if (poolsRecreated) {
                result.setMessage("参数已保存并热生效（已同步刷新动态数据源连接池）。");
            } else {
                result.setMessage("参数已保存并热生效，下次启动迁移批次立即应用。");
            }
            return result;
        }
    }

    public EngineTuningUpdateResult resetDefaults() {
        synchronized (lock) {
            EngineTuningConfig defaults = buildOptimalDefaults();
            boolean poolChanged = isPoolConfigChanged(defaults);
            sanitizeAndApply(defaults);
            try {
                Files.deleteIfExists(getConfigFile());
            } catch (Exception ex) {
                log.warn("Failed to delete engine-tuning.json on reset: {}", ex.getMessage());
            }
            resizeThreadPools();

            boolean poolsRecreated = false;
            boolean activeBatch = orchestrator != null && orchestrator.hasActiveBatches();
            if (poolChanged && !activeBatch) {
                dsManager.evictPoolsOnly();
                poolsRecreated = true;
            }

            EngineTuningUpdateResult result = new EngineTuningUpdateResult();
            result.setCurrent(snapshotFromProperties());
            result.setPoolsRecreated(poolsRecreated);
            result.setActiveBatchRunning(activeBatch);
            result.setMessage("已恢复为实测推荐的生产最优默认参数。");
            return result;
        }
    }

    private Path getConfigFile() {
        return workDirManager.getWorkDir().resolve(TUNING_FILE);
    }

    private void persistToFile(EngineTuningConfig cfg) {
        Path tmp = null;
        try {
            Path dir = workDirManager.getWorkDir();
            if (!Files.exists(dir)) {
                Files.createDirectories(dir);
            }
            Path target = getConfigFile();
            tmp = dir.resolve(TUNING_FILE + ".tmp");
            String json = objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(cfg);
            byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
            Files.write(tmp, bytes);
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            } catch (java.io.IOException moveEx) {
                // Windows NTFS / antivirus scanners can briefly lock target on rename; fallback to in-place UTF-8 write
                Files.write(target, bytes);
                Files.deleteIfExists(tmp);
            }
        } catch (Exception ex) {
            if (tmp != null) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (Exception ignore) {
                    // best effort
                }
            }
            throw new BizException(ErrorCode.ENGINE_ERR, "持久化性能调优配置失败: " + ex.getMessage(), ex);
        }
    }

    private static String detectOsName() {
        String os = System.getProperty("os.name");
        if (os == null || os.trim().isEmpty()) {
            return "Unknown";
        }
        return os.trim();
    }

    private boolean isPoolConfigChanged(EngineTuningConfig req) {
        return req.getMaxPoolSize() != properties.getMaxPoolSize()
                || req.getConnectionTimeoutMs() != properties.getConnectionTimeoutMs()
                || req.getSshConnectionTimeoutMs() != properties.getSshConnectionTimeoutMs()
                || req.getSshMinimumIdle() != properties.getSshMinimumIdle()
                || req.getOracleReadTimeoutMs() != properties.getOracleReadTimeoutMs();
    }

    private void validate(EngineTuningConfig c) {
        checkRange("单批次最大并行任务数", c.getMaxConcurrentJobs(), 1, 16);
        checkRange("全局最大并行分片数", c.getMaxConcurrentShards(), 1, 64);
        checkRange("SSH 隧道并发分片上限", c.getSshMaxConcurrentShards(), 1, 32);
        checkRange("单表 AUTO 自动分片上限", c.getMaxAutoShards(), 1, 16);
        checkRange("单任务默认并行分片数", c.getDefaultParallelShards(), 1, 16);
        checkRange("源库流式抓取行数 (fetchSize)", c.getDefaultFetchSize(), 200, 20000);
        checkRange("单次批量写入行数 (batchSize)", c.getDefaultBatchSize(), 200, 20000);
        checkRange("合并提交批次数", c.getDefaultCommitBatchCount(), 1, 10);
        checkRange("读转背压队列深度", c.getDefaultQueueCapacity(), 4, 64);
        checkRange("默认最大脏数据熔断条数", c.getDefaultMaxDirtyRows(), 1, 1000000);
        double dirtyRatio = c.getDefaultMaxDirtyRatio();
        if (Double.isNaN(dirtyRatio) || Double.isInfinite(dirtyRatio) || dirtyRatio <= 0.0 || dirtyRatio > 1.0) {
            throw new BizException(ErrorCode.INVALID_PARAM, "默认脏数据熔断比例必须在 (0, 1] 之间");
        }
        checkRange("数据源连接池最大连接数", c.getMaxPoolSize(), 10, 128);
        checkRange("普通库建连超时(ms)", c.getConnectionTimeoutMs(), 3000L, 120000L);
        checkRange("SSH 隧道建连超时(ms)", c.getSshConnectionTimeoutMs(), 5000L, 180000L);
        checkRange("SSH 隧道预热空闲连接数", c.getSshMinimumIdle(), 1, 16);
        checkRange("Oracle Socket 读超时(ms)", c.getOracleReadTimeoutMs(), 10000, 1800000);
        checkRange("查表 L1 全内存预热阈值", c.getLookupSmallTablePreloadThreshold(), 0, 1_000_000);
        checkRange("查表 L2 堆外预热阈值", c.getLookupOffHeapPreloadThreshold(), 0, 10_000_000);
        checkRange("查表热点缓存最大条目数", c.getLookupCacheMaxEntries(), 10_000, 5_000_000);
        checkRange("单键查表批量大小", c.getLookupBatchSize(), 50, 500);
        checkRange("复合键查表批量大小", c.getLookupCompositeBatchSize(), 20, 300);
        checkRange("查表预热最大超时(ms)", c.getLookupPreloadMaxTimeMs(), 3000L, 180000L);
    }

    private static void checkRange(String label, long val, long min, long max) {
        if (val < min || val > max) {
            throw new BizException(ErrorCode.INVALID_PARAM,
                    String.format("%s 超出允许范围 [%d, %d]，当前值=%d", label, min, max, val));
        }
    }

    private void sanitizeAndApply(EngineTuningConfig c) {
        properties.setMaxConcurrentJobs(clamp(c.getMaxConcurrentJobs(), 1, 16));
        properties.setMaxConcurrentShards(clamp(c.getMaxConcurrentShards(), 1, 64));
        properties.setSshMaxConcurrentShards(clamp(c.getSshMaxConcurrentShards(), 1, 32));
        properties.setMaxAutoShards(clamp(c.getMaxAutoShards(), 1, 16));
        properties.setDefaultParallelShards(clamp(c.getDefaultParallelShards(), 1, 16));
        properties.setDefaultFetchSize(clamp(c.getDefaultFetchSize(), 200, 20000));
        properties.setDefaultBatchSize(clamp(c.getDefaultBatchSize(), 200, 20000));
        properties.setDefaultCommitBatchCount(clamp(c.getDefaultCommitBatchCount(), 1, 10));
        properties.setDefaultQueueCapacity(clamp(c.getDefaultQueueCapacity(), 4, 64));
        properties.setEnableAsyncWriter(c.isEnableAsyncWriter());
        properties.setEnableColumnPruning(c.isEnableColumnPruning());
        properties.setOpengaussAsyncCommit(c.isOpengaussAsyncCommit());
        properties.setEnableStagingUpsert(c.isEnableStagingUpsert());
        properties.setEnableClientNotNullPrecheck(c.isEnableClientNotNullPrecheck());
        properties.setDefaultMaxDirtyRows(clamp(c.getDefaultMaxDirtyRows(), 1, 1000000));
        double ratio = c.getDefaultMaxDirtyRatio();
        properties.setDefaultMaxDirtyRatio((ratio > 0.0 && ratio <= 1.0) ? ratio : 0.05);
        properties.setMaxPoolSize(clamp(c.getMaxPoolSize(), 10, 128));
        properties.setConnectionTimeoutMs(clampLong(c.getConnectionTimeoutMs(), 3000L, 120000L));
        properties.setSshConnectionTimeoutMs(clampLong(c.getSshConnectionTimeoutMs(), 5000L, 180000L));
        properties.setSshMinimumIdle(clamp(c.getSshMinimumIdle(), 1, 16));
        properties.setOracleReadTimeoutMs(clamp(c.getOracleReadTimeoutMs(), 10000, 1800000));
        properties.setLookupSmallTablePreloadThreshold(clamp(c.getLookupSmallTablePreloadThreshold(), 0, 1_000_000));
        properties.setLookupOffHeapPreloadThreshold(clamp(c.getLookupOffHeapPreloadThreshold(), 0, 10_000_000));
        properties.setLookupCacheMaxEntries(clamp(c.getLookupCacheMaxEntries(), 10_000, 5_000_000));
        properties.setLookupBatchSize(clamp(c.getLookupBatchSize(), 50, 500));
        properties.setLookupCompositeBatchSize(clamp(c.getLookupCompositeBatchSize(), 20, 300));
        properties.setLookupPreloadMaxTimeMs(clampLong(c.getLookupPreloadMaxTimeMs(), 3000L, 180000L));
        properties.setEnableSourceLookupJoinPushdown(c.isEnableSourceLookupJoinPushdown());
    }

    private static void applyLegacyMissingFieldDefaults(EngineTuningConfig saved, JsonNode tree) {
        EngineTuningConfig defaults = buildOptimalDefaults();
        if (!hasNonNullField(tree, "lookupSmallTablePreloadThreshold") || saved.getLookupSmallTablePreloadThreshold() < 0) {
            saved.setLookupSmallTablePreloadThreshold(defaults.getLookupSmallTablePreloadThreshold());
        }
        if (!hasNonNullField(tree, "lookupOffHeapPreloadThreshold") || saved.getLookupOffHeapPreloadThreshold() < 0) {
            saved.setLookupOffHeapPreloadThreshold(defaults.getLookupOffHeapPreloadThreshold());
        }
        if (!hasNonNullField(tree, "lookupCacheMaxEntries") || saved.getLookupCacheMaxEntries() <= 0) {
            saved.setLookupCacheMaxEntries(defaults.getLookupCacheMaxEntries());
        }
        if (!hasNonNullField(tree, "lookupBatchSize") || saved.getLookupBatchSize() <= 0) {
            saved.setLookupBatchSize(defaults.getLookupBatchSize());
        }
        if (!hasNonNullField(tree, "lookupCompositeBatchSize") || saved.getLookupCompositeBatchSize() <= 0) {
            saved.setLookupCompositeBatchSize(defaults.getLookupCompositeBatchSize());
        }
        if (!hasNonNullField(tree, "lookupPreloadMaxTimeMs") || saved.getLookupPreloadMaxTimeMs() <= 0L) {
            saved.setLookupPreloadMaxTimeMs(defaults.getLookupPreloadMaxTimeMs());
        }
        if (!hasNonNullField(tree, "enableSourceLookupJoinPushdown")) {
            saved.setEnableSourceLookupJoinPushdown(defaults.isEnableSourceLookupJoinPushdown());
        }
    }

    private static boolean hasNonNullField(JsonNode tree, String fieldName) {
        if (tree == null || !tree.isObject()) {
            return false;
        }
        JsonNode node = tree.get(fieldName);
        return node != null && !node.isNull();
    }

    private void resizeThreadPools() {
        int jobs = Math.max(2, properties.getMaxConcurrentJobs());
        int shards = Math.max(4, properties.getMaxConcurrentShards());
        resizePool(jobExecutor, jobs, jobs * 2);
        resizePool(taskExecutor, jobs, jobs * 2);
        resizePool(shardExecutor, shards, shards * 2);
        resizePool(readerExecutor, shards, shards * 2);
        resizePool(writerExecutor, shards, shards * 2);
    }

    private static void resizePool(ExecutorService exec, int newCore, int newMax) {
        if (!(exec instanceof ThreadPoolExecutor)) {
            return;
        }
        ThreadPoolExecutor tpe = (ThreadPoolExecutor) exec;
        int curMax = tpe.getMaximumPoolSize();
        if (newCore > curMax) {
            tpe.setMaximumPoolSize(newMax);
            tpe.setCorePoolSize(newCore);
        } else {
            tpe.setCorePoolSize(newCore);
            tpe.setMaximumPoolSize(newMax);
        }
    }

    private EngineTuningConfig snapshotFromProperties() {
        EngineTuningConfig c = new EngineTuningConfig();
        c.setMaxConcurrentJobs(properties.getMaxConcurrentJobs());
        c.setMaxConcurrentShards(properties.getMaxConcurrentShards());
        c.setSshMaxConcurrentShards(properties.getSshMaxConcurrentShards());
        c.setMaxAutoShards(properties.getMaxAutoShards());
        c.setDefaultParallelShards(properties.getDefaultParallelShards());
        c.setDefaultFetchSize(properties.getDefaultFetchSize());
        c.setDefaultBatchSize(properties.getDefaultBatchSize());
        c.setDefaultCommitBatchCount(properties.getDefaultCommitBatchCount());
        c.setDefaultQueueCapacity(properties.getDefaultQueueCapacity());
        c.setEnableAsyncWriter(properties.isEnableAsyncWriter());
        c.setEnableColumnPruning(properties.isEnableColumnPruning());
        c.setOpengaussAsyncCommit(properties.isOpengaussAsyncCommit());
        c.setEnableStagingUpsert(properties.isEnableStagingUpsert());
        c.setEnableClientNotNullPrecheck(properties.isEnableClientNotNullPrecheck());
        c.setDefaultMaxDirtyRows(properties.getDefaultMaxDirtyRows());
        c.setDefaultMaxDirtyRatio(properties.getDefaultMaxDirtyRatio());
        c.setMaxPoolSize(properties.getMaxPoolSize());
        c.setConnectionTimeoutMs(properties.getConnectionTimeoutMs());
        c.setSshConnectionTimeoutMs(properties.getSshConnectionTimeoutMs());
        c.setSshMinimumIdle(properties.getSshMinimumIdle());
        c.setOracleReadTimeoutMs(properties.getOracleReadTimeoutMs());
        c.setLookupSmallTablePreloadThreshold(properties.getLookupSmallTablePreloadThreshold());
        c.setLookupOffHeapPreloadThreshold(properties.getLookupOffHeapPreloadThreshold());
        c.setLookupCacheMaxEntries(properties.getLookupCacheMaxEntries());
        c.setLookupBatchSize(properties.getLookupBatchSize());
        c.setLookupCompositeBatchSize(properties.getLookupCompositeBatchSize());
        c.setLookupPreloadMaxTimeMs(properties.getLookupPreloadMaxTimeMs());
        c.setEnableSourceLookupJoinPushdown(properties.isEnableSourceLookupJoinPushdown());
        return c;
    }

    public static EngineTuningConfig buildOptimalDefaults() {
        EngineTuningConfig c = new EngineTuningConfig();
        c.setMaxConcurrentJobs(4);
        c.setMaxConcurrentShards(16);
        c.setSshMaxConcurrentShards(8);
        c.setMaxAutoShards(6);
        c.setDefaultParallelShards(4);
        c.setDefaultFetchSize(2000);
        c.setDefaultBatchSize(5000);
        c.setDefaultCommitBatchCount(4);
        c.setDefaultQueueCapacity(16);
        c.setEnableAsyncWriter(true);
        c.setEnableColumnPruning(true);
        c.setOpengaussAsyncCommit(true);
        c.setEnableStagingUpsert(true);
        c.setEnableClientNotNullPrecheck(true);
        c.setDefaultMaxDirtyRows(10000);
        c.setDefaultMaxDirtyRatio(0.05);
        c.setMaxPoolSize(40);
        c.setConnectionTimeoutMs(15000L);
        c.setSshConnectionTimeoutMs(45000L);
        c.setSshMinimumIdle(4);
        c.setOracleReadTimeoutMs(300000);
        c.setLookupSmallTablePreloadThreshold(50000);
        c.setLookupOffHeapPreloadThreshold(1500000);
        c.setLookupCacheMaxEntries(200000);
        c.setLookupBatchSize(300);
        c.setLookupCompositeBatchSize(150);
        c.setLookupPreloadMaxTimeMs(25000L);
        c.setEnableSourceLookupJoinPushdown(true);
        return c;
    }

    private List<EngineTuningPreset> buildPresets() {
        List<EngineTuningPreset> list = new ArrayList<EngineTuningPreset>();

        EngineTuningPreset balanced = new EngineTuningPreset();
        balanced.setCode("PRODUCTION_OPTIMAL");
        balanced.setName("生产均衡最优（默认）");
        balanced.setTag("推荐");
        balanced.setDescription("兼顾本地/内网 DM8 极速并发（16 分片）与公网 SSH 隧道 openGauss 稳健防超时（自动限流 8 分片、45s 超时），全加速特性开启。");
        balanced.setConfig(buildOptimalDefaults());
        list.add(balanced);

        EngineTuningConfig lanCfg = buildOptimalDefaults();
        lanCfg.setMaxConcurrentJobs(6);
        lanCfg.setMaxConcurrentShards(24);
        lanCfg.setSshMaxConcurrentShards(10);
        lanCfg.setMaxAutoShards(8);
        lanCfg.setDefaultParallelShards(6);
        lanCfg.setDefaultFetchSize(3000);
        lanCfg.setDefaultBatchSize(5000);
        lanCfg.setDefaultCommitBatchCount(6);
        lanCfg.setDefaultQueueCapacity(24);
        lanCfg.setMaxPoolSize(60);
        lanCfg.setLookupSmallTablePreloadThreshold(100000);
        lanCfg.setLookupOffHeapPreloadThreshold(2500000);
        lanCfg.setLookupCacheMaxEntries(400000);
        lanCfg.setLookupBatchSize(400);
        lanCfg.setLookupCompositeBatchSize(200);
        lanCfg.setLookupPreloadMaxTimeMs(40000L);
        lanCfg.setEnableSourceLookupJoinPushdown(true);
        EngineTuningPreset lan = new EngineTuningPreset();
        lan.setCode("LAN_HIGH_THROUGHPUT");
        lan.setName("同机房内网极速模式");
        lan.setTag("高吞吐");
        lan.setDescription("适用于千兆/万兆同机房直连（如本地 DM8 或内网直连 openGauss，内存 >= 4GB），拉高并发至 6 任务 / 24 分片与 6 批合并提交。");
        lan.setConfig(lanCfg);
        list.add(lan);

        EngineTuningConfig sshCfg = buildOptimalDefaults();
        sshCfg.setMaxConcurrentJobs(3);
        sshCfg.setMaxConcurrentShards(12);
        sshCfg.setSshMaxConcurrentShards(6);
        sshCfg.setMaxAutoShards(4);
        sshCfg.setDefaultParallelShards(3);
        sshCfg.setDefaultFetchSize(2000);
        sshCfg.setDefaultBatchSize(4000);
        sshCfg.setDefaultCommitBatchCount(4);
        sshCfg.setDefaultQueueCapacity(12);
        sshCfg.setSshConnectionTimeoutMs(60000L);
        sshCfg.setSshMinimumIdle(6);
        sshCfg.setLookupSmallTablePreloadThreshold(50000);
        sshCfg.setLookupOffHeapPreloadThreshold(1000000);
        sshCfg.setLookupCacheMaxEntries(200000);
        sshCfg.setLookupBatchSize(250);
        sshCfg.setLookupCompositeBatchSize(120);
        sshCfg.setLookupPreloadMaxTimeMs(45000L);
        sshCfg.setEnableSourceLookupJoinPushdown(true);
        EngineTuningPreset ssh = new EngineTuningPreset();
        ssh.setCode("WAN_SSH_STABLE");
        ssh.setName("公网 / SSH 隧道稳健模式");
        ssh.setTag("弱网防超时");
        ssh.setDescription("适用于跨机房公网或经 SSH 跳板机转发的高延迟链路，收紧隧道并发至 6 分片并预热 6 连接、延长建连超时至 60s。");
        ssh.setConfig(sshCfg);
        list.add(ssh);

        EngineTuningConfig turboCfg = buildOptimalDefaults();
        turboCfg.setMaxConcurrentJobs(8);
        turboCfg.setMaxConcurrentShards(32);
        turboCfg.setSshMaxConcurrentShards(12);
        turboCfg.setMaxAutoShards(8);
        turboCfg.setDefaultParallelShards(8);
        turboCfg.setDefaultFetchSize(5000);
        turboCfg.setDefaultBatchSize(10000);
        turboCfg.setDefaultCommitBatchCount(4);
        turboCfg.setDefaultQueueCapacity(32);
        turboCfg.setMaxPoolSize(96);
        turboCfg.setLookupSmallTablePreloadThreshold(500000);
        turboCfg.setLookupOffHeapPreloadThreshold(5000000);
        turboCfg.setLookupCacheMaxEntries(1000000);
        turboCfg.setLookupBatchSize(500);
        turboCfg.setLookupCompositeBatchSize(200);
        turboCfg.setLookupPreloadMaxTimeMs(60000L);
        turboCfg.setEnableSourceLookupJoinPushdown(true);
        EngineTuningPreset turbo = new EngineTuningPreset();
        turbo.setCode("DEDICATED_8C32G_TURBO");
        turbo.setName("8C32G 独享服务器极限模式");
        turbo.setTag("百万级拉满");
        turbo.setDescription("专为 8核 32G 内存 200G 硬盘独享内网服务器打造（推荐 -Xms16g -Xmx16g + G1 16m Region + 字符串去重，余下 16G 供 OS Page Cache 加速 4000 万级堆外 MapDB）：32 并发分片、96 连接池、50万行 L1 全内存预热 + 500万行 L2 堆外预热 + 100万热点缓存。");
        turbo.setConfig(turboCfg);
        list.add(turbo);

        return list;
    }

    private static int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }

    private static long clampLong(long v, long min, long max) {
        return Math.max(min, Math.min(max, v));
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class EngineTuningConfig {
        private int maxConcurrentJobs = 4;
        private int maxConcurrentShards = 16;
        private int sshMaxConcurrentShards = 8;
        private int maxAutoShards = 6;
        private int defaultParallelShards = 4;
        private int defaultFetchSize = 2000;
        private int defaultBatchSize = 5000;
        private int defaultCommitBatchCount = 4;
        private int defaultQueueCapacity = 16;
        private boolean enableAsyncWriter = true;
        private boolean enableColumnPruning = true;
        private boolean opengaussAsyncCommit = true;
        private boolean enableStagingUpsert = true;
        private boolean enableClientNotNullPrecheck = true;
        private int defaultMaxDirtyRows = 10000;
        private double defaultMaxDirtyRatio = 0.05;
        private int maxPoolSize = 40;
        private long connectionTimeoutMs = 15000L;
        private long sshConnectionTimeoutMs = 45000L;
        private int sshMinimumIdle = 4;
        private int oracleReadTimeoutMs = 300000;
        private int lookupSmallTablePreloadThreshold = 50000;
        private int lookupOffHeapPreloadThreshold = 1500000;
        private int lookupCacheMaxEntries = 200000;
        private int lookupBatchSize = 300;
        private int lookupCompositeBatchSize = 150;
        private long lookupPreloadMaxTimeMs = 25000L;
        private boolean enableSourceLookupJoinPushdown = true;
    }

    @Data
    public static class EngineTuningPreset {
        private String code;
        private String name;
        private String tag;
        private String description;
        private EngineTuningConfig config;
    }

    @Data
    public static class EngineTuningView {
        private EngineTuningConfig current;
        private EngineTuningConfig defaults;
        private List<EngineTuningPreset> presets = new ArrayList<EngineTuningPreset>();
        private boolean activeBatchRunning;
        private String configFilePath;
        private boolean customized;
        private int detectedCpuCores;
        private long detectedJvmMaxHeapMb;
        private String detectedOsName;
        private String recommended8c32gJvmArgs;
        private String recommendedWindowsJvmArgs;
    }

    @Data
    public static class EngineTuningUpdateResult {
        private EngineTuningConfig current;
        private boolean poolsRecreated;
        private boolean activeBatchRunning;
        private String message;
    }
}
