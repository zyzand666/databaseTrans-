package com.company.migrator.service;

import com.company.migrator.common.BizException;
import com.company.migrator.common.ErrorCode;
import com.company.migrator.config.HotSwappableControlDataSource;
import com.company.migrator.config.MetaStoreConfig;
import com.company.migrator.config.MetaStoreSchemaInitializer;
import com.company.migrator.config.WorkDirManager;
import com.company.migrator.controller.OverviewController;
import com.company.migrator.controller.SystemController;
import com.company.migrator.datasource.DynamicDataSourceManager;
import com.company.migrator.engine.BatchOrchestrator;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.Reader;
import java.io.StringReader;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.sql.Clob;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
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
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import javax.annotation.PostConstruct;
import javax.annotation.PreDestroy;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * 核心管控配置自动备份与恢复服务（方案 A：定时 + 变更防抖落盘压缩 JSON 快照 + 滚动保留最近 100 份）：
 * - 物理独立于管控库存储，即使外部/本地管控库被误删或清空，所有备份配置与历史快照依然完好可恢复
 * - 仅备份高价值核心层 10 张表（数据源、业务模块、项目、字典、表映射及版本快照、水位线、批次与任务记录），轻量高速
 * - 支持内容哈希去重（无变更不写盘）、原子落盘、滚动保留最新 N 份（默认 100 份）
 * - 支持全量恢复（FULL）与按项目/单表映射挑拣安全合并恢复（SELECTIVE），恢复前自动打 PRE_RESTORE 保护快照
 */
@Slf4j
@Service
public class MetaBackupService {
    public static final int FORMAT_VERSION = 1;
    public static final String CONFIG_FILE_NAME = "backup-config.json";
    public static final String DEFAULT_BACKUP_SUBDIR = "backups";
    public static final String BACKUP_FILE_PREFIX = "migzyz_backup_";
    public static final String BACKUP_GZ_SUFFIX = ".json.gz";
    public static final String BACKUP_JSON_SUFFIX = ".json";
    private static final long MAX_UNCOMPRESSED_BACKUP_BYTES = 128L * 1024L * 1024L;

    private static final DateTimeFormatter FILE_TS_FMT = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss_SSS");
    private static final DateTimeFormatter DISPLAY_TS_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter ROW_TS_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");
    private static final Pattern SAFE_BACKUP_ID_PATTERN = Pattern.compile("^[A-Za-z0-9._-]{4,140}$");

    /** 核心层全量 10 张表（按父子依赖正序排列） */
    public static final List<String> CORE_TABLES = Collections.unmodifiableList(Arrays.asList(
            "migzyz_datasource",
            "migzyz_business_module",
            "migzyz_project",
            "migzyz_dict_group",
            "migzyz_dict_item",
            "migzyz_mapping_job",
            "migzyz_mapping_snapshot",
            "migzyz_job_watermark",
            "migzyz_exec_batch",
            "migzyz_exec_job_run"
    ));

    private static final Map<String, String> CORE_TABLE_LABELS;
    static {
        Map<String, String> m = new LinkedHashMap<String, String>();
        m.put("migzyz_datasource", "数据源配置");
        m.put("migzyz_business_module", "业务模块");
        m.put("migzyz_project", "迁移项目");
        m.put("migzyz_dict_group", "业务字典分组");
        m.put("migzyz_dict_item", "业务字典明细");
        m.put("migzyz_mapping_job", "表映射任务配置");
        m.put("migzyz_mapping_snapshot", "映射历史版本快照");
        m.put("migzyz_job_watermark", "增量同步水位线");
        m.put("migzyz_exec_batch", "执行批次主表");
        m.put("migzyz_exec_job_run", "批次任务执行记录");
        CORE_TABLE_LABELS = Collections.unmodifiableMap(m);
    }

    private final HotSwappableControlDataSource controlDs;
    private final WorkDirManager workDirManager;
    private final DynamicDataSourceManager dsManager;
    private final ObjectMapper objectMapper;
    private final AuditLogService auditLogService;
    private final ObjectProvider<BatchOrchestrator> batchOrchestratorProvider;
    private final ObjectProvider<OverviewController> overviewControllerProvider;
    private final ObjectProvider<SystemController> systemControllerProvider;

    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(new ThreadFactory() {
        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "meta-backup-scheduler");
            t.setDaemon(true);
            return t;
        }
    });

    private volatile BackupConfig currentConfig;
    private volatile String lastRunTime;
    private volatile String lastRunStatus;
    private volatile String lastRunMessage;
    private volatile String lastBackupId;
    private volatile String lastContentSha256;

    private final Object debounceLock = new Object();
    private ScheduledFuture<?> periodicFuture;
    private ScheduledFuture<?> changeDebounceFuture;
    private volatile String pendingChangeReason;

    private final Map<String, CachedBackupEntry> entryCache = new ConcurrentHashMap<String, CachedBackupEntry>();

    @Autowired
    public MetaBackupService(HotSwappableControlDataSource controlDs,
                             WorkDirManager workDirManager,
                             DynamicDataSourceManager dsManager,
                             ObjectMapper objectMapper,
                             AuditLogService auditLogService,
                             ObjectProvider<BatchOrchestrator> batchOrchestratorProvider,
                             ObjectProvider<OverviewController> overviewControllerProvider,
                             ObjectProvider<SystemController> systemControllerProvider) {
        this.controlDs = controlDs;
        this.workDirManager = workDirManager;
        this.dsManager = dsManager;
        this.objectMapper = objectMapper;
        this.auditLogService = auditLogService;
        this.batchOrchestratorProvider = batchOrchestratorProvider;
        this.overviewControllerProvider = overviewControllerProvider;
        this.systemControllerProvider = systemControllerProvider;
    }

    public MetaBackupService(HotSwappableControlDataSource controlDs,
                             WorkDirManager workDirManager,
                             DynamicDataSourceManager dsManager,
                             ObjectMapper objectMapper,
                             AuditLogService auditLogService,
                             ObjectProvider<BatchOrchestrator> batchOrchestratorProvider) {
        this(controlDs, workDirManager, dsManager, objectMapper, auditLogService,
                batchOrchestratorProvider, null, null);
    }

    @PostConstruct
    public void init() {
        this.currentConfig = loadOrInitConfig();
        try {
            Files.createDirectories(resolveBackupDir(this.currentConfig));
        } catch (Exception e) {
            log.warn("初始化核心配置备份目录失败: {}", e.getMessage());
        }
        primeLastBackupHash();
        reschedulePeriodicTask();
        // Delay startup baseline check so boot completes cleanly first
        if (this.currentConfig.isEnabled()) {
            scheduler.schedule(new Runnable() {
                @Override
                public void run() {
                    try {
                        createBackup("STARTUP", "服务启动基线自动检查备份", false);
                    } catch (Throwable ex) {
                        log.warn("启动基线自动备份异常: {}", ex.getMessage());
                    }
                }
            }, 25L, TimeUnit.SECONDS);
        }
    }

    @PreDestroy
    public void shutdown() {
        try {
            scheduler.shutdownNow();
        } catch (Throwable ignored) {
        }
    }

    /**
     * 供核心业务 Service 在保存/删除映射、项目、数据源、字典或批次结束时调用。
     * 异步防抖合并（默认 30 秒），绝不阻塞业务接口，且无实际内容变化时自动跳过。
     */
    public void notifyConfigChanged(String reason) {
        BackupConfig cfg = getEffectiveConfig();
        if (!cfg.isEnabled() || !cfg.isBackupOnChange()) {
            return;
        }
        synchronized (debounceLock) {
            this.pendingChangeReason = (reason != null && !reason.trim().isEmpty())
                    ? reason.trim() : "配置变更自动快照";
            if (changeDebounceFuture != null && !changeDebounceFuture.isDone()) {
                changeDebounceFuture.cancel(false);
            }
            int debounceSec = Math.max(5, Math.min(cfg.getChangeDebounceSeconds(), 600));
            changeDebounceFuture = scheduler.schedule(new Runnable() {
                @Override
                public void run() {
                    String r = pendingChangeReason;
                    try {
                        createBackup("CHANGE", r != null ? r : "配置变更自动快照", false);
                    } catch (Throwable ex) {
                        log.warn("变更触发自动备份失败 ({}): {}", r, ex.getMessage());
                    }
                }
            }, debounceSec, TimeUnit.SECONDS);
        }
    }

    public BackupOverviewVo getOverview() {
        BackupConfig cfg = getEffectiveConfig();
        Path dir = resolveBackupDir(cfg);
        List<BackupRecordVo> list = listBackupRecordsInternal(dir);
        long totalBytes = 0L;
        for (BackupRecordVo item : list) {
            totalBytes += item.getFileSizeBytes();
        }

        BackupOverviewVo vo = new BackupOverviewVo();
        vo.setConfig(copyConfig(cfg));
        vo.setEffectiveBackupDir(dir.toAbsolutePath().normalize().toString());
        vo.setSecretKeyFingerprint(computeSecretKeyFingerprint());
        vo.setBackupCount(list.size());
        vo.setTotalSizeBytes(totalBytes);
        vo.setLastRunTime(lastRunTime);
        vo.setLastRunStatus(lastRunStatus);
        vo.setLastRunMessage(lastRunMessage);
        vo.setLastBackupId(lastBackupId != null ? lastBackupId : (!list.isEmpty() ? list.get(0).getBackupId() : null));
        vo.setCoreTables(buildCoreTableDescriptions());
        vo.setBackups(list);
        return vo;
    }

    public synchronized BackupConfig updateConfig(BackupConfig req) {
        if (req == null) {
            throw new BizException(ErrorCode.INVALID_PARAM, "备份配置不能为空");
        }
        BackupConfig next = new BackupConfig();
        next.setEnabled(req.isEnabled());
        next.setIntervalMinutes(clamp(req.getIntervalMinutes() > 0 ? req.getIntervalMinutes() : 30, 5, 1440));
        next.setMaxRetainCount(clamp(req.getMaxRetainCount() > 0 ? req.getMaxRetainCount() : 100, 5, 500));
        next.setBackupOnChange(req.isBackupOnChange());
        next.setChangeDebounceSeconds(clamp(req.getChangeDebounceSeconds() > 0 ? req.getChangeDebounceSeconds() : 30, 5, 600));
        String rawDir = req.getBackupDir() != null ? req.getBackupDir().trim() : "";
        validateSafeBackupDir(rawDir);
        next.setBackupDir(rawDir);
        next.setUpdatedAt(LocalDateTime.now().format(DISPLAY_TS_FMT));

        // Verify target backup directory is creatable and writable
        Path targetDir = resolveBackupDir(next);
        try {
            Files.createDirectories(targetDir);
            Path probe = targetDir.resolve(".write_probe_" + System.nanoTime() + ".tmp");
            Files.write(probe, "ok".getBytes(StandardCharsets.UTF_8));
            Files.deleteIfExists(probe);
        } catch (Exception e) {
            throw new BizException(ErrorCode.INVALID_PARAM,
                    "备份目录不可写或路径无效 (" + targetDir.toAbsolutePath() + "): " + e.getMessage());
        }

        saveConfigFile(next);
        this.currentConfig = next;
        this.entryCache.clear();
        primeLastBackupHash();
        reschedulePeriodicTask();
        pruneOldBackups(targetDir, next.getMaxRetainCount());

        auditLogService.recordSuccess("META_BACKUP", "UPDATE_CONFIG", targetDir.toAbsolutePath().toString(), null,
                String.format("更新核心配置自动备份策略：开关=%s，周期=%d分钟，变更触发=%s，滚动保留=%d份，目录=%s",
                        next.isEnabled() ? "开启" : "关闭", next.getIntervalMinutes(),
                        next.isBackupOnChange() ? "开启" : "关闭", next.getMaxRetainCount(),
                        targetDir.toAbsolutePath()));
        return copyConfig(next);
    }

    /**
     * 执行一次核心层 10 张表全量备份。
     * @param trigger MANUAL / SCHEDULED / CHANGE / STARTUP / PRE_RESTORE
     * @param reason  可读触发原因
     * @param force   true=即使内容哈希未变化也强制落盘；false=无变化时自动跳过
     */
    public synchronized BackupTriggerResult createBackup(String trigger, String reason, boolean force) {
        BackupConfig cfg = getEffectiveConfig();
        Path backupDir = resolveBackupDir(cfg);
        String safeTrigger = normalizeTrigger(trigger);
        String nowDisplay = LocalDateTime.now().format(DISPLAY_TS_FMT);

        try {
            Files.createDirectories(backupDir);
            MetaStoreConfig curMeta = controlDs.getCurrentConfig();
            Map<String, List<Map<String, Object>>> tableRows = new LinkedHashMap<String, List<Map<String, Object>>>();
            BackupSummary summary = new BackupSummary();

            try (Connection conn = controlDs.getConnection()) {
                String dbType = MetaStoreSchemaInitializer.normalizeDbType(
                        curMeta != null ? curMeta.getDbType() : null, conn);
                String schema = curMeta != null ? MetaStoreSchemaInitializer.sanitizeSchema(curMeta.getSchema()) : null;
                MetaStoreSchemaInitializer.applySchemaContext(conn, dbType, schema);

                for (String tbl : CORE_TABLES) {
                    String qualified = MetaStoreSchemaInitializer.qualifyTable(dbType, schema, tbl);
                    List<Map<String, Object>> rows = exportTableRows(conn, qualified);
                    tableRows.put(tbl, rows);
                }
            }

            populateSummary(summary, tableRows);
            String contentSha256 = computeTablesSha256(tableRows);

            if (!force && lastContentSha256 != null && lastContentSha256.equals(contentSha256)) {
                this.lastRunTime = nowDisplay;
                this.lastRunStatus = "SKIPPED";
                this.lastRunMessage = "核心配置与上次备份完全一致，已自动跳过重复写盘";
                BackupTriggerResult res = new BackupTriggerResult();
                res.setCreated(false);
                res.setSkipped(true);
                res.setMessage(this.lastRunMessage);
                res.setBackupId(this.lastBackupId);
                res.setContentSha256(contentSha256);
                res.setSummary(summary);
                return res;
            }

            String baseId = BACKUP_FILE_PREFIX
                    + LocalDateTime.now().format(FILE_TS_FMT)
                    + "_" + safeTrigger.toLowerCase(Locale.ROOT);
            String backupId = baseId;
            Path finalFile = backupDir.resolve(backupId + BACKUP_GZ_SUFFIX);
            int seq = 1;
            while (Files.exists(finalFile)) {
                backupId = baseId + "_" + (seq++);
                finalFile = backupDir.resolve(backupId + BACKUP_GZ_SUFFIX);
            }

            BackupArchive archive = new BackupArchive();
            archive.setFormatVersion(FORMAT_VERSION);
            archive.setAppName("DB Migrator");
            archive.setBackupId(backupId);
            archive.setCreatedAt(nowDisplay);
            archive.setTrigger(safeTrigger);
            archive.setReason(reason != null && !reason.trim().isEmpty() ? reason.trim() : defaultTriggerReason(safeTrigger));
            archive.setSourceDbType(curMeta != null ? curMeta.getDbType() : "H2");
            archive.setSourceSchema(curMeta != null ? curMeta.getSchema() : null);
            archive.setSecretKeyFingerprint(computeSecretKeyFingerprint());
            archive.setContentSha256(contentSha256);
            archive.setSummary(summary);
            archive.setTables(tableRows);

            byte[] jsonBytes = objectMapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(archive);
            Path tmpFile = backupDir.resolve("." + backupId + ".tmp");
            try {
                try (OutputStream fos = Files.newOutputStream(tmpFile);
                     GZIPOutputStream gzos = new GZIPOutputStream(fos)) {
                    gzos.write(jsonBytes);
                }
                try {
                    Files.move(tmpFile, finalFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (IOException atomicEx) {
                    Files.move(tmpFile, finalFile, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                try { Files.deleteIfExists(tmpFile); } catch (IOException ignored) {}
            }

            long fileSize = Files.size(finalFile);
            long fileMtime = Files.getLastModifiedTime(finalFile).toMillis();
            int pruned = pruneOldBackups(backupDir, cfg.getMaxRetainCount(), finalFile.getFileName().toString());

            this.lastRunTime = nowDisplay;
            this.lastRunStatus = "SUCCESS";
            this.lastRunMessage = String.format("已备份 %d 张核心表共 %d 条记录（压缩后 %s）",
                    CORE_TABLES.size(), summary.getTotalRows(), formatByteSize(fileSize));
            this.lastBackupId = backupId;
            this.lastContentSha256 = contentSha256;

            BackupRecordVo record = toRecordVo(archive, finalFile.getFileName().toString(), fileSize);
            entryCache.put(finalFile.getFileName().toString(),
                    new CachedBackupEntry(fileMtime, fileSize, record));

            if ("MANUAL".equals(safeTrigger)) {
                auditLogService.recordSuccess("META_BACKUP", "CREATE_MANUAL", backupId, null,
                        this.lastRunMessage + (pruned > 0 ? ("，清理过期快照 " + pruned + " 份") : ""));
            } else {
                log.info("核心配置自动备份完成 [{}]: id={}, rows={}, size={}, pruned={}",
                        safeTrigger, backupId, summary.getTotalRows(), formatByteSize(fileSize), pruned);
            }

            BackupTriggerResult res = new BackupTriggerResult();
            res.setCreated(true);
            res.setSkipped(false);
            res.setBackupId(backupId);
            res.setFileName(finalFile.getFileName().toString());
            res.setFileSizeBytes(fileSize);
            res.setContentSha256(contentSha256);
            res.setPrunedCount(pruned);
            res.setMessage(this.lastRunMessage);
            res.setSummary(summary);
            res.setRecord(record);
            return res;
        } catch (BizException be) {
            this.lastRunTime = nowDisplay;
            this.lastRunStatus = "FAILED";
            this.lastRunMessage = be.getMessage();
            throw be;
        } catch (Exception e) {
            this.lastRunTime = nowDisplay;
            this.lastRunStatus = "FAILED";
            this.lastRunMessage = "备份失败: " + e.getMessage();
            log.error("执行核心配置备份失败 [{}]: {}", safeTrigger, e.getMessage(), e);
            throw new BizException(ErrorCode.ENGINE_ERR, "执行核心配置备份失败: " + e.getMessage(), e);
        }
    }

    public BackupDetailVo inspectBackup(String backupId) {
        Path file = resolveExistingBackupFile(backupId);
        BackupArchive archive = readArchive(file);
        long size = 0L;
        try {
            size = Files.size(file);
        } catch (IOException ignored) {
        }

        BackupDetailVo detail = new BackupDetailVo();
        detail.setRecord(toRecordVo(archive, file.getFileName().toString(), size));
        String curFp = computeSecretKeyFingerprint();
        detail.setCurrentSecretKeyFingerprint(curFp);
        detail.setSecretKeyMatched(archive.getSecretKeyFingerprint() == null
                || archive.getSecretKeyFingerprint().isEmpty()
                || archive.getSecretKeyFingerprint().equalsIgnoreCase(curFp));

        Map<String, List<Map<String, Object>>> tables = archive.getTables() != null
                ? archive.getTables() : Collections.<String, List<Map<String, Object>>>emptyMap();

        // Build datasources preview
        Map<Long, String> dsNameMap = new HashMap<Long, String>();
        List<BackupDatasourceItem> dsItems = new ArrayList<BackupDatasourceItem>();
        for (Map<String, Object> row : safeRows(tables, "migzyz_datasource")) {
            Long id = asLong(row.get("id"));
            String name = asString(row.get("name"));
            if (id != null) {
                dsNameMap.put(id, name);
            }
            BackupDatasourceItem di = new BackupDatasourceItem();
            di.setId(id);
            di.setName(name);
            di.setRole(asString(row.get("role")));
            di.setDbType(asString(row.get("db_type")));
            di.setDefaultSchema(asString(row.get("default_schema")));
            di.setDeleted(asInt(row.get("deleted"), 0) != 0);
            dsItems.add(di);
        }
        detail.setDatasources(dsItems);

        // Group jobs, snapshots, dicts, watermarks, batches by project_id
        Map<Long, List<BackupJobItem>> jobsByProject = new HashMap<Long, List<BackupJobItem>>();
        Map<Long, Integer> snapCountByJob = new HashMap<Long, Integer>();
        for (Map<String, Object> s : safeRows(tables, "migzyz_mapping_snapshot")) {
            Long jid = asLong(s.get("job_id"));
            if (jid != null) {
                Integer prev = snapCountByJob.get(jid);
                snapCountByJob.put(jid, prev == null ? 1 : prev + 1);
            }
        }
        for (Map<String, Object> j : safeRows(tables, "migzyz_mapping_job")) {
            Long pid = asLong(j.get("project_id"));
            Long jid = asLong(j.get("id"));
            BackupJobItem ji = new BackupJobItem();
            ji.setId(jid);
            ji.setProjectId(pid);
            ji.setJobCode(asString(j.get("job_code")));
            String jName = asString(j.get("job_name"));
            ji.setName(jName != null ? jName : asString(j.get("name")));
            String mType = asString(j.get("mapping_type"));
            ji.setSourceMode(mType != null ? mType : asString(j.get("source_mode")));
            ji.setVersion(asInt(j.get("version"), 1));
            ji.setUpdatedAt(asString(j.get("updated_at")));
            ji.setDeleted(asInt(j.get("deleted"), 0) != 0);
            ji.setSnapshotCount(jid != null ? snapCountByJob.getOrDefault(jid, 0) : 0);
            if (pid != null) {
                jobsByProject.computeIfAbsent(pid, k -> new ArrayList<BackupJobItem>()).add(ji);
            }
        }

        Map<Long, Integer> batchCountByProject = new HashMap<Long, Integer>();
        for (Map<String, Object> b : safeRows(tables, "migzyz_exec_batch")) {
            Long pid = asLong(b.get("project_id"));
            if (pid != null) {
                Integer prev = batchCountByProject.get(pid);
                batchCountByProject.put(pid, prev == null ? 1 : prev + 1);
            }
        }

        Map<Long, Integer> dictCountByProject = new HashMap<Long, Integer>();
        int globalDictCount = 0;
        for (Map<String, Object> dg : safeRows(tables, "migzyz_dict_group")) {
            Long pid = asLong(dg.get("project_id"));
            if (pid == null) {
                globalDictCount++;
            } else {
                Integer prev = dictCountByProject.get(pid);
                dictCountByProject.put(pid, prev == null ? 1 : prev + 1);
            }
        }
        detail.setGlobalDictGroupCount(globalDictCount);

        List<BackupProjectItem> projects = new ArrayList<BackupProjectItem>();
        for (Map<String, Object> p : safeRows(tables, "migzyz_project")) {
            Long pid = asLong(p.get("id"));
            BackupProjectItem pi = new BackupProjectItem();
            pi.setId(pid);
            pi.setProjectCode(asString(p.get("project_code")));
            pi.setName(asString(p.get("name")));
            pi.setSourceSchema(asString(p.get("source_schema")));
            pi.setTargetSchema(asString(p.get("target_schema")));
            Long srcDsId = asLong(p.get("source_ds_id"));
            Long tgtDsId = asLong(p.get("target_ds_id"));
            pi.setSourceDsName(srcDsId != null ? dsNameMap.get(srcDsId) : null);
            pi.setTargetDsName(tgtDsId != null ? dsNameMap.get(tgtDsId) : null);
            pi.setDeleted(asInt(p.get("deleted"), 0) != 0);
            List<BackupJobItem> pJobs = pid != null
                    ? jobsByProject.getOrDefault(pid, Collections.<BackupJobItem>emptyList())
                    : Collections.<BackupJobItem>emptyList();
            pi.setJobs(pJobs);
            pi.setJobCount(pJobs.size());
            pi.setBatchCount(pid != null ? batchCountByProject.getOrDefault(pid, 0) : 0);
            pi.setDictGroupCount(pid != null ? dictCountByProject.getOrDefault(pid, 0) : 0);
            projects.add(pi);
        }
        detail.setProjects(projects);
        return detail;
    }

    public DownloadPayload downloadBackup(String backupId, boolean plainJson) {
        Path file = resolveExistingBackupFile(backupId);
        try {
            byte[] raw = Files.readAllBytes(file);
            boolean isGzip = isGzipBytes(raw);
            if (plainJson) {
                byte[] out = isGzip ? gunzipBytes(raw) : raw;
                return new DownloadPayload(stripExt(file.getFileName().toString()) + ".json",
                        "application/json;charset=UTF-8", out);
            }
            if (!isGzip) {
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                try (GZIPOutputStream gzos = new GZIPOutputStream(baos)) {
                    gzos.write(raw);
                }
                raw = baos.toByteArray();
            }
            return new DownloadPayload(stripExt(file.getFileName().toString()) + BACKUP_GZ_SUFFIX,
                    "application/gzip", raw);
        } catch (IOException e) {
            throw new BizException(ErrorCode.ENGINE_ERR, "读取备份文件失败: " + e.getMessage(), e);
        }
    }

    public synchronized BackupRecordVo uploadBackup(String originalFilename, byte[] rawBytes) {
        if (rawBytes == null || rawBytes.length == 0) {
            throw new BizException(ErrorCode.INVALID_PARAM, "上传的备份文件为空");
        }
        if (rawBytes.length > 64 * 1024 * 1024) {
            throw new BizException(ErrorCode.INVALID_PARAM, "备份文件超过 64MB 上限");
        }
        try {
            byte[] jsonBytes = isGzipBytes(rawBytes) ? gunzipBytes(rawBytes) : rawBytes;
            BackupArchive archive = objectMapper.readValue(jsonBytes, BackupArchive.class);
            if (archive == null || archive.getTables() == null || archive.getTables().isEmpty()) {
                throw new BizException(ErrorCode.INVALID_PARAM, "文件不是有效的 DB Migrator 核心配置备份 JSON");
            }
            boolean hasAnyCore = false;
            for (String tbl : CORE_TABLES) {
                if (archive.getTables().containsKey(tbl)) {
                    hasAnyCore = true;
                    break;
                }
            }
            if (!hasAnyCore) {
                throw new BizException(ErrorCode.INVALID_PARAM, "备份文件中不包含任何 MIGZYZ_* 核心表数据");
            }

            BackupConfig cfg = getEffectiveConfig();
            Path dir = resolveBackupDir(cfg);
            Files.createDirectories(dir);

            String backupId = BACKUP_FILE_PREFIX + LocalDateTime.now().format(FILE_TS_FMT) + "_imported";
            Path finalFile = dir.resolve(backupId + BACKUP_GZ_SUFFIX);
            int seq = 1;
            while (Files.exists(finalFile)) {
                backupId = BACKUP_FILE_PREFIX + LocalDateTime.now().format(FILE_TS_FMT) + "_imported_" + (seq++);
                finalFile = dir.resolve(backupId + BACKUP_GZ_SUFFIX);
            }
            archive.setBackupId(backupId);
            if (archive.getCreatedAt() == null || archive.getCreatedAt().trim().isEmpty()) {
                archive.setCreatedAt(LocalDateTime.now().format(DISPLAY_TS_FMT));
            }
            archive.setTrigger("IMPORTED");
            String origName = (originalFilename != null && !originalFilename.trim().isEmpty())
                    ? originalFilename.trim() : "离线备份文件";
            archive.setReason("离线上传导入：" + origName);
            BackupSummary summary = new BackupSummary();
            populateSummary(summary, archive.getTables());
            archive.setSummary(summary);
            if (archive.getContentSha256() == null || archive.getContentSha256().isEmpty()) {
                archive.setContentSha256(computeTablesSha256(archive.getTables()));
            }

            byte[] pretty = objectMapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(archive);
            Path tmp = dir.resolve("." + backupId + ".tmp");
            try {
                try (OutputStream fos = Files.newOutputStream(tmp);
                     GZIPOutputStream gzos = new GZIPOutputStream(fos)) {
                    gzos.write(pretty);
                }
                Files.move(tmp, finalFile, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                try { Files.deleteIfExists(tmp); } catch (IOException ignored) {}
            }
            long size = Files.size(finalFile);
            long mtime = Files.getLastModifiedTime(finalFile).toMillis();
            pruneOldBackups(dir, cfg.getMaxRetainCount(), finalFile.getFileName().toString());

            BackupRecordVo rec = toRecordVo(archive, finalFile.getFileName().toString(), size);
            entryCache.put(finalFile.getFileName().toString(),
                    new CachedBackupEntry(mtime, size, rec));

            auditLogService.recordSuccess("META_BACKUP", "UPLOAD", backupId, null,
                    String.format("上传导入离线核心配置备份 %s（共 %d 条记录）", origName, summary.getTotalRows()));
            return rec;
        } catch (BizException be) {
            throw be;
        } catch (Exception e) {
            throw new BizException(ErrorCode.INVALID_PARAM, "解析备份文件失败: " + e.getMessage(), e);
        }
    }

    public synchronized void deleteBackup(String backupId) {
        Path file = resolveExistingBackupFile(backupId);
        String fileName = file.getFileName().toString();
        try {
            Files.deleteIfExists(file);
            entryCache.remove(fileName);
            primeLastBackupHash();
            auditLogService.recordSuccess("META_BACKUP", "DELETE", backupId, null, "删除历史核心配置备份文件 " + fileName);
        } catch (IOException e) {
            throw new BizException(ErrorCode.ENGINE_ERR, "删除备份文件失败: " + e.getMessage(), e);
        }
    }

    /**
     * 从指定备份恢复核心层数据：
     * - mode = FULL：单事务清空核心 10 表并全量回灌（恢复前强制先打 PRE_RESTORE 保护快照）
     * - mode = SELECTIVE：按勾选的项目 / 映射任务安全 UPSERT 合并，绝不清空其他项目与任务
     */
    public synchronized RestoreResult restoreBackup(String backupId, RestoreReq req) {
        if (req == null) {
            req = new RestoreReq();
        }
        String mode = req.getMode() != null ? req.getMode().trim().toUpperCase(Locale.ROOT) : "FULL";
        if (!"FULL".equals(mode) && !"SELECTIVE".equals(mode)) {
            throw new BizException(ErrorCode.INVALID_PARAM, "不支持的恢复模式: " + mode);
        }
        BatchOrchestrator orchestrator = batchOrchestratorProvider != null
                ? batchOrchestratorProvider.getIfAvailable() : null;
        if ("FULL".equals(mode) && orchestrator != null && orchestrator.hasActiveBatches()) {
            throw new BizException(ErrorCode.INVALID_PARAM,
                    "当前存在正在执行的迁移批次，请先等待任务完成或暂停/取消后再执行全量恢复");
        }

        Path file = resolveExistingBackupFile(backupId);
        BackupArchive archive = readArchive(file);
        Map<String, List<Map<String, Object>>> allTables = archive.getTables() != null
                ? archive.getTables() : Collections.<String, List<Map<String, Object>>>emptyMap();

        // 1. Always take a PRE_RESTORE safety snapshot before mutating current control-plane DB
        String preBackupId = null;
        if (req.getCreatePreRestoreBackup() == null || req.getCreatePreRestoreBackup()) {
            try {
                BackupTriggerResult pre = createBackup("PRE_RESTORE",
                        "恢复 [" + archive.getBackupId() + "] 前自动保护快照", true);
                preBackupId = pre.getBackupId();
            } catch (Exception preEx) {
                log.warn("恢复前自动保护快照创建失败（可能当前库为空或异常，继续恢复）: {}", preEx.getMessage());
            }
        }

        Map<String, List<Map<String, Object>>> rowsToRestore;
        if ("FULL".equals(mode)) {
            rowsToRestore = new LinkedHashMap<String, List<Map<String, Object>>>();
            for (String tbl : CORE_TABLES) {
                rowsToRestore.put(tbl, safeRows(allTables, tbl));
            }
        } else {
            rowsToRestore = buildSelectiveSubset(allTables, req);
        }

        MetaStoreConfig curMeta = controlDs.getCurrentConfig();
        RestoreResult result = new RestoreResult();
        result.setBackupId(archive.getBackupId());
        result.setMode(mode);
        result.setPreRestoreBackupId(preBackupId);
        String curFp = computeSecretKeyFingerprint();
        boolean keyMatched = archive.getSecretKeyFingerprint() == null
                || archive.getSecretKeyFingerprint().isEmpty()
                || archive.getSecretKeyFingerprint().equalsIgnoreCase(curFp);
        result.setSecretKeyMatched(keyMatched);

        long totalRestored = 0L;
        try (Connection conn = controlDs.getConnection()) {
            String dbType = MetaStoreSchemaInitializer.normalizeDbType(
                    curMeta != null ? curMeta.getDbType() : null, conn);
            String schema = curMeta != null ? MetaStoreSchemaInitializer.sanitizeSchema(curMeta.getSchema()) : null;
            MetaStoreSchemaInitializer.ensureSchema(conn, dbType, schema);
            MetaStoreSchemaInitializer.applySchemaContext(conn, dbType, schema);

            boolean prevAuto = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                if ("FULL".equals(mode)) {
                    // Delete in reverse order first
                    for (int i = CORE_TABLES.size() - 1; i >= 0; i--) {
                        String tbl = CORE_TABLES.get(i);
                        String qualified = MetaStoreSchemaInitializer.qualifyTable(dbType, schema, tbl);
                        try (Statement st = conn.createStatement()) {
                            st.execute("DELETE FROM " + qualified);
                        }
                    }
                    // Insert in dependency order
                    for (String tbl : CORE_TABLES) {
                        List<Map<String, Object>> rows = rowsToRestore.get(tbl);
                        String qualified = MetaStoreSchemaInitializer.qualifyTable(dbType, schema, tbl);
                        long count = insertTableRows(conn, qualified, dbType, rows);
                        result.getTableCounts().put(tbl.toUpperCase(Locale.ROOT), count);
                        totalRestored += count;
                    }
                } else {
                    boolean reviveDeleted = req.getReviveDeleted() == null || req.getReviveDeleted();
                    for (String tbl : CORE_TABLES) {
                        List<Map<String, Object>> rows = rowsToRestore.get(tbl);
                        if (rows == null || rows.isEmpty()) {
                            result.getTableCounts().put(tbl.toUpperCase(Locale.ROOT), 0L);
                            continue;
                        }
                        String qualified = MetaStoreSchemaInitializer.qualifyTable(dbType, schema, tbl);
                        long count = upsertTableRowsById(conn, tbl, qualified, dbType, schema, rows, reviveDeleted);
                        result.getTableCounts().put(tbl.toUpperCase(Locale.ROOT), count);
                        totalRestored += count;
                    }
                }
                conn.commit();
            } catch (Exception txEx) {
                try {
                    conn.rollback();
                } catch (SQLException ignored) {
                }
                throw txEx;
            } finally {
                try {
                    conn.setAutoCommit(prevAuto);
                } catch (SQLException ignored) {
                }
            }
        } catch (BizException be) {
            throw be;
        } catch (Exception e) {
            log.error("从核心配置备份恢复失败 (backupId={}, mode={}): {}", backupId, mode, e.getMessage(), e);
            throw new BizException(ErrorCode.ENGINE_ERR, "恢复核心配置失败（已自动回滚）: " + e.getMessage(), e);
        }

        // Refresh datasource pools and invalidate cached overview/system counts immediately
        try {
            if (dsManager != null) {
                dsManager.evictPoolsOnly();
            }
        } catch (Throwable ignored) {
        }
        try {
            OverviewController oc = overviewControllerProvider != null ? overviewControllerProvider.getIfAvailable() : null;
            if (oc != null) {
                oc.invalidateCache();
            }
        } catch (Throwable ignored) {
        }
        try {
            SystemController sc = systemControllerProvider != null ? systemControllerProvider.getIfAvailable() : null;
            if (sc != null) {
                sc.invalidateCountsCache();
            }
        } catch (Throwable ignored) {
        }

        result.setTotalRestoredRows(totalRestored);
        result.setMessage(String.format("已通过%s成功恢复 %d 条核心记录%s",
                "FULL".equals(mode) ? "全量核心恢复" : "按选定范围合并恢复",
                totalRestored,
                keyMatched ? "" : "（注意：当前 .secret.key 指纹与备份时不一致，请检查数据源密码是否需重新保存）"));

        auditLogService.recordSuccess("META_BACKUP", "RESTORE_" + mode, archive.getBackupId(), null,
                result.getMessage() + (preBackupId != null ? ("；恢复前保护快照=" + preBackupId) : ""));
        return result;
    }

    private Map<String, List<Map<String, Object>>> buildSelectiveSubset(
            Map<String, List<Map<String, Object>>> allTables, RestoreReq req) {
        Set<Long> selectedProjectIds = new LinkedHashSet<Long>();
        if (req.getProjectIds() != null) {
            selectedProjectIds.addAll(req.getProjectIds());
        }
        Set<Long> selectedJobIds = new LinkedHashSet<Long>();
        if (req.getJobIds() != null) {
            selectedJobIds.addAll(req.getJobIds());
        }
        if (selectedProjectIds.isEmpty() && selectedJobIds.isEmpty()) {
            throw new BizException(ErrorCode.INVALID_PARAM, "挑拣恢复至少需要勾选 1 个迁移项目或 1 个表映射任务");
        }

        boolean includeDatasources = req.getIncludeDatasources() == null || req.getIncludeDatasources();
        boolean includeDicts = req.getIncludeDicts() == null || req.getIncludeDicts();
        boolean includeSnapshots = req.getIncludeSnapshots() == null || req.getIncludeSnapshots();
        boolean includeBatches = req.getIncludeBatches() != null && req.getIncludeBatches();

        // Find parent projects for any individually selected jobs
        Set<Long> neededProjectIds = new LinkedHashSet<Long>(selectedProjectIds);
        List<Map<String, Object>> restoredJobs = new ArrayList<Map<String, Object>>();
        Set<Long> restoredJobIds = new LinkedHashSet<Long>();
        for (Map<String, Object> j : safeRows(allTables, "migzyz_mapping_job")) {
            Long jid = asLong(j.get("id"));
            Long pid = asLong(j.get("project_id"));
            boolean hit = (pid != null && selectedProjectIds.contains(pid))
                    || (jid != null && selectedJobIds.contains(jid));
            if (hit) {
                restoredJobs.add(j);
                if (jid != null) restoredJobIds.add(jid);
                if (pid != null) neededProjectIds.add(pid);
            }
        }

        List<Map<String, Object>> restoredProjects = new ArrayList<Map<String, Object>>();
        Set<Long> neededDsIds = new LinkedHashSet<Long>();
        Set<Long> neededModuleIds = new LinkedHashSet<Long>();
        for (Map<String, Object> p : safeRows(allTables, "migzyz_project")) {
            Long pid = asLong(p.get("id"));
            if (pid != null && neededProjectIds.contains(pid)) {
                restoredProjects.add(p);
                Long sds = asLong(p.get("source_ds_id"));
                Long tds = asLong(p.get("target_ds_id"));
                Long mid = asLong(p.get("module_id"));
                if (sds != null) neededDsIds.add(sds);
                if (tds != null) neededDsIds.add(tds);
                if (mid != null) neededModuleIds.add(mid);
            }
        }

        List<Map<String, Object>> restoredModules = new ArrayList<Map<String, Object>>();
        if (!neededModuleIds.isEmpty()) {
            for (Map<String, Object> mod : safeRows(allTables, "migzyz_business_module")) {
                Long mid = asLong(mod.get("id"));
                if (mid != null && neededModuleIds.contains(mid)) {
                    restoredModules.add(mod);
                    Long defSrcDs = asLong(mod.get("default_source_ds_id"));
                    Long defTgtDs = asLong(mod.get("default_target_ds_id"));
                    if (defSrcDs != null) neededDsIds.add(defSrcDs);
                    if (defTgtDs != null) neededDsIds.add(defTgtDs);
                }
            }
        }

        List<Map<String, Object>> restoredDatasources = new ArrayList<Map<String, Object>>();
        if (includeDatasources && !neededDsIds.isEmpty()) {
            for (Map<String, Object> ds : safeRows(allTables, "migzyz_datasource")) {
                Long dsid = asLong(ds.get("id"));
                if (dsid != null && neededDsIds.contains(dsid)) {
                    restoredDatasources.add(ds);
                }
            }
        }

        List<Map<String, Object>> restoredDictGroups = new ArrayList<Map<String, Object>>();
        List<Map<String, Object>> restoredDictItems = new ArrayList<Map<String, Object>>();
        if (includeDicts) {
            Set<Long> dictGroupIds = new LinkedHashSet<Long>();
            for (Map<String, Object> dg : safeRows(allTables, "migzyz_dict_group")) {
                Long pid = asLong(dg.get("project_id"));
                if (pid == null || neededProjectIds.contains(pid)) {
                    restoredDictGroups.add(dg);
                    Long dgid = asLong(dg.get("id"));
                    if (dgid != null) dictGroupIds.add(dgid);
                }
            }
            for (Map<String, Object> di : safeRows(allTables, "migzyz_dict_item")) {
                Long gid = asLong(di.get("group_id"));
                if (gid != null && dictGroupIds.contains(gid)) {
                    restoredDictItems.add(di);
                }
            }
        }

        List<Map<String, Object>> restoredSnapshots = new ArrayList<Map<String, Object>>();
        if (includeSnapshots && !restoredJobIds.isEmpty()) {
            for (Map<String, Object> sn : safeRows(allTables, "migzyz_mapping_snapshot")) {
                Long jid = asLong(sn.get("job_id"));
                if (jid != null && restoredJobIds.contains(jid)) {
                    restoredSnapshots.add(sn);
                }
            }
        }

        List<Map<String, Object>> restoredWatermarks = new ArrayList<Map<String, Object>>();
        if (!restoredJobIds.isEmpty()) {
            for (Map<String, Object> wm : safeRows(allTables, "migzyz_job_watermark")) {
                Long jid = asLong(wm.get("job_id"));
                if (jid != null && restoredJobIds.contains(jid)) {
                    restoredWatermarks.add(wm);
                }
            }
        }

        List<Map<String, Object>> restoredBatches = new ArrayList<Map<String, Object>>();
        List<Map<String, Object>> restoredJobRuns = new ArrayList<Map<String, Object>>();
        if (includeBatches && !selectedProjectIds.isEmpty()) {
            Set<Long> batchIds = new LinkedHashSet<Long>();
            for (Map<String, Object> b : safeRows(allTables, "migzyz_exec_batch")) {
                Long pid = asLong(b.get("project_id"));
                if (pid != null && selectedProjectIds.contains(pid)) {
                    restoredBatches.add(b);
                    Long bid = asLong(b.get("id"));
                    if (bid != null) batchIds.add(bid);
                }
            }
            for (Map<String, Object> jr : safeRows(allTables, "migzyz_exec_job_run")) {
                Long bid = asLong(jr.get("batch_id"));
                if (bid != null && batchIds.contains(bid)) {
                    restoredJobRuns.add(jr);
                }
            }
        }

        Map<String, List<Map<String, Object>>> subset = new LinkedHashMap<String, List<Map<String, Object>>>();
        subset.put("migzyz_datasource", restoredDatasources);
        subset.put("migzyz_business_module", restoredModules);
        subset.put("migzyz_project", restoredProjects);
        subset.put("migzyz_dict_group", restoredDictGroups);
        subset.put("migzyz_dict_item", restoredDictItems);
        subset.put("migzyz_mapping_job", restoredJobs);
        subset.put("migzyz_mapping_snapshot", restoredSnapshots);
        subset.put("migzyz_job_watermark", restoredWatermarks);
        subset.put("migzyz_exec_batch", restoredBatches);
        subset.put("migzyz_exec_job_run", restoredJobRuns);
        return subset;
    }

    // ==================== SQL Export & Multi-Dialect Restore Helpers ====================

    private List<Map<String, Object>> exportTableRows(Connection conn, String qualifiedTable) throws SQLException {
        List<Map<String, Object>> rows = new ArrayList<Map<String, Object>>();
        String sql = "SELECT * FROM " + qualifiedTable + " ORDER BY id ASC";
        try (Statement st = conn.createStatement()) {
            try {
                st.setFetchSize(500);
            } catch (SQLException ignored) {
            }
            try (ResultSet rs = st.executeQuery(sql)) {
                readResultSetRows(rs, rows);
            }
        } catch (SQLException orderEx) {
            // Fallback without ORDER BY if a table lacks id column
            rows.clear();
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery("SELECT * FROM " + qualifiedTable)) {
                readResultSetRows(rs, rows);
            }
        }
        return rows;
    }

    private void readResultSetRows(ResultSet rs, List<Map<String, Object>> out) throws SQLException {
        ResultSetMetaData rsmd = rs.getMetaData();
        int colCount = rsmd.getColumnCount();
        String[] colNames = new String[colCount];
        int[] colTypes = new int[colCount];
        for (int i = 1; i <= colCount; i++) {
            String name = rsmd.getColumnLabel(i);
            if (name == null || name.trim().isEmpty()) {
                name = rsmd.getColumnName(i);
            }
            colNames[i - 1] = name.trim().toLowerCase(Locale.ROOT);
            colTypes[i - 1] = rsmd.getColumnType(i);
        }
        while (rs.next()) {
            Map<String, Object> row = new LinkedHashMap<String, Object>(colCount * 2);
            for (int i = 1; i <= colCount; i++) {
                row.put(colNames[i - 1], readJsonSafeValue(rs, i, colTypes[i - 1]));
            }
            out.add(row);
        }
    }

    private Object readJsonSafeValue(ResultSet rs, int idx, int jdbcType) throws SQLException {
        if (jdbcType == Types.CLOB || jdbcType == Types.NCLOB) {
            Clob clob = rs.getClob(idx);
            return readClobText(clob);
        }
        if (jdbcType == Types.TIMESTAMP || jdbcType == Types.TIMESTAMP_WITH_TIMEZONE || jdbcType == Types.DATE) {
            Timestamp ts = rs.getTimestamp(idx);
            if (ts == null) return null;
            return ts.toLocalDateTime().format(ROW_TS_FMT);
        }
        Object obj = rs.getObject(idx);
        if (obj == null) return null;
        if (obj instanceof Clob) {
            return readClobText((Clob) obj);
        }
        if (obj instanceof Timestamp) {
            return ((Timestamp) obj).toLocalDateTime().format(ROW_TS_FMT);
        }
        if (obj instanceof java.sql.Date) {
            return ((java.sql.Date) obj).toLocalDate().atStartOfDay().format(ROW_TS_FMT);
        }
        if (obj instanceof java.util.Date) {
            return LocalDateTime.ofInstant(Instant.ofEpochMilli(((java.util.Date) obj).getTime()),
                    ZoneId.systemDefault()).format(ROW_TS_FMT);
        }
        if (obj instanceof LocalDateTime) {
            return ((LocalDateTime) obj).format(ROW_TS_FMT);
        }
        if (obj instanceof BigDecimal) {
            BigDecimal bd = (BigDecimal) obj;
            if (bd.scale() <= 0) {
                try {
                    return bd.longValueExact();
                } catch (ArithmeticException ignored) {
                    return bd;
                }
            }
            return bd;
        }
        return obj;
    }

    private Map<String, Integer> inspectTargetTableColumns(Connection conn, String qualifiedTable) throws SQLException {
        Map<String, Integer> cols = new LinkedHashMap<String, Integer>();
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT * FROM " + qualifiedTable + " WHERE 1=0")) {
            ResultSetMetaData rsmd = rs.getMetaData();
            int count = rsmd.getColumnCount();
            for (int i = 1; i <= count; i++) {
                String name = rsmd.getColumnLabel(i);
                if (name == null || name.trim().isEmpty()) {
                    name = rsmd.getColumnName(i);
                }
                cols.put(name.trim().toLowerCase(Locale.ROOT), rsmd.getColumnType(i));
            }
        }
        return cols;
    }

    private static String readClobText(Clob clob) throws SQLException {
        if (clob == null) return null;
        try (Reader r = clob.getCharacterStream()) {
            if (r == null) return null;
            StringBuilder sb = new StringBuilder();
            char[] buf = new char[4096];
            int n;
            while ((n = r.read(buf)) >= 0) {
                sb.append(buf, 0, n);
            }
            return sb.toString();
        } catch (IOException ioEx) {
            throw new SQLException("Failed to read CLOB column: " + ioEx.getMessage(), ioEx);
        }
    }

    private long insertTableRows(Connection conn, String qualifiedTable, String dbType,
                                 List<Map<String, Object>> rows) throws SQLException {
        if (rows == null || rows.isEmpty()) {
            return 0L;
        }
        Map<String, Integer> tgtCols = inspectTargetTableColumns(conn, qualifiedTable);
        if (tgtCols.isEmpty()) {
            return 0L;
        }
        // Only write columns that actually exist in the backup archive so future NOT NULL DEFAULT columns keep defaults
        Set<String> presentKeys = new LinkedHashSet<String>();
        for (Map<String, Object> row : rows) {
            if (row != null) {
                presentKeys.addAll(row.keySet());
            }
        }
        List<String> colNames = new ArrayList<String>();
        for (String tc : tgtCols.keySet()) {
            if (presentKeys.contains(tc)) {
                colNames.add(tc);
            }
        }
        if (colNames.isEmpty()) {
            return 0L;
        }
        StringBuilder colsSql = new StringBuilder();
        StringBuilder phSql = new StringBuilder();
        for (int i = 0; i < colNames.size(); i++) {
            if (i > 0) {
                colsSql.append(", ");
                phSql.append(", ");
            }
            colsSql.append(colNames.get(i));
            phSql.append("?");
        }
        String insertSql = "INSERT INTO " + qualifiedTable + " (" + colsSql + ") VALUES (" + phSql + ")";
        long inserted = 0L;
        try (PreparedStatement ps = conn.prepareStatement(insertSql)) {
            int batch = 0;
            for (Map<String, Object> row : rows) {
                for (int i = 0; i < colNames.size(); i++) {
                    String col = colNames.get(i);
                    int jdbcType = tgtCols.get(col);
                    bindTypedParam(ps, i + 1, row.get(col), jdbcType, dbType);
                }
                ps.addBatch();
                batch++;
                inserted++;
                if (batch >= 500) {
                    ps.executeBatch();
                    batch = 0;
                }
            }
            if (batch > 0) {
                ps.executeBatch();
            }
        }
        return inserted;
    }

    private long upsertTableRowsById(Connection conn, String tableName, String qualifiedTable, String dbType,
                                     String schema, List<Map<String, Object>> rows, boolean reviveDeleted) throws SQLException {
        if (rows == null || rows.isEmpty()) {
            return 0L;
        }
        Map<String, Integer> tgtCols = inspectTargetTableColumns(conn, qualifiedTable);
        if (tgtCols.isEmpty() || !tgtCols.containsKey("id")) {
            return 0L;
        }
        Set<String> presentKeys = new LinkedHashSet<String>();
        for (Map<String, Object> r : rows) {
            if (r != null) presentKeys.addAll(r.keySet());
        }
        List<String> allCols = new ArrayList<String>();
        List<String> nonIdCols = new ArrayList<String>();
        for (String c : tgtCols.keySet()) {
            if (!presentKeys.contains(c)) continue;
            allCols.add(c);
            if (!"id".equals(c)) nonIdCols.add(c);
        }
        if (!allCols.contains("id")) {
            return 0L;
        }

        String existsSql = "SELECT COUNT(1) FROM " + qualifiedTable + " WHERE id = ?";
        StringBuilder insertCols = new StringBuilder();
        StringBuilder insertPh = new StringBuilder();
        for (int i = 0; i < allCols.size(); i++) {
            if (i > 0) {
                insertCols.append(", ");
                insertPh.append(", ");
            }
            insertCols.append(allCols.get(i));
            insertPh.append("?");
        }
        String insertSql = "INSERT INTO " + qualifiedTable + " (" + insertCols + ") VALUES (" + insertPh + ")";

        StringBuilder setSql = new StringBuilder();
        for (int i = 0; i < nonIdCols.size(); i++) {
            if (i > 0) setSql.append(", ");
            setSql.append(nonIdCols.get(i)).append(" = ?");
        }
        String updateSql = "UPDATE " + qualifiedTable + " SET " + setSql + " WHERE id = ?";

        long affected = 0L;
        // Deduplicate natural unique keys within the same selective batch (prefer active rows over deleted rows)
        List<Map<String, Object>> orderedRows = new ArrayList<Map<String, Object>>(rows);
        orderedRows.sort(new Comparator<Map<String, Object>>() {
            @Override
            public int compare(Map<String, Object> a, Map<String, Object> b) {
                return Integer.compare(asInt(a.get("deleted"), 0), asInt(b.get("deleted"), 0));
            }
        });
        Set<String> seenNaturalKeys = new HashSet<String>();

        try (PreparedStatement existsPs = conn.prepareStatement(existsSql);
             PreparedStatement insertPs = conn.prepareStatement(insertSql);
             PreparedStatement updatePs = conn.prepareStatement(updateSql)) {
            for (Map<String, Object> rawRow : orderedRows) {
                Object idVal = rawRow.get("id");
                if (idVal == null) continue;
                Map<String, Object> row = reviveDeleted && rawRow.containsKey("deleted")
                        ? new LinkedHashMap<String, Object>(rawRow) : rawRow;
                if (reviveDeleted && row.containsKey("deleted")) {
                    row.put("deleted", 0);
                }

                String natKey = buildNaturalUniqueKey(tableName, row);
                if (natKey != null && !seenNaturalKeys.add(natKey)) {
                    continue;
                }

                // Resolve natural unique key conflicts with existing rows carrying a different id
                resolveNaturalUniqueConflict(conn, tableName, qualifiedTable, dbType, schema, tgtCols, row, idVal);

                bindTypedParam(existsPs, 1, idVal, tgtCols.get("id"), dbType);
                boolean exists = false;
                try (ResultSet rs = existsPs.executeQuery()) {
                    if (rs.next()) {
                        exists = rs.getLong(1) > 0L;
                    }
                }
                if (exists && !nonIdCols.isEmpty()) {
                    for (int i = 0; i < nonIdCols.size(); i++) {
                        String col = nonIdCols.get(i);
                        bindTypedParam(updatePs, i + 1, row.get(col), tgtCols.get(col), dbType);
                    }
                    bindTypedParam(updatePs, nonIdCols.size() + 1, idVal, tgtCols.get("id"), dbType);
                    updatePs.executeUpdate();
                } else if (!exists) {
                    for (int i = 0; i < allCols.size(); i++) {
                        String col = allCols.get(i);
                        bindTypedParam(insertPs, i + 1, row.get(col), tgtCols.get(col), dbType);
                    }
                    insertPs.executeUpdate();
                }
                affected++;
            }
        }
        return affected;
    }

    private static String buildNaturalUniqueKey(String tableName, Map<String, Object> row) {
        if ("migzyz_business_module".equalsIgnoreCase(tableName)) {
            return "M|" + row.get("module_code") + "|" + asInt(row.get("deleted"), 0);
        }
        if ("migzyz_project".equalsIgnoreCase(tableName)) {
            return "P|" + row.get("project_code") + "|" + asInt(row.get("deleted"), 0);
        }
        if ("migzyz_mapping_job".equalsIgnoreCase(tableName)) {
            return "J|" + row.get("project_id") + "|" + row.get("job_code") + "|" + asInt(row.get("deleted"), 0);
        }
        if ("migzyz_job_watermark".equalsIgnoreCase(tableName)) {
            return "W|" + row.get("project_id") + "|" + row.get("job_id");
        }
        if ("migzyz_exec_batch".equalsIgnoreCase(tableName)) {
            return "B|" + row.get("batch_no");
        }
        return null;
    }

    /**
     * Prevents unique-index violations during SELECTIVE restore when the target DB already holds
     * a different-ID row sharing the same business unique key (module_code / project_code / job_code / watermark / batch_no).
     */
    private void resolveNaturalUniqueConflict(Connection conn, String tableName, String qualifiedTable, String dbType,
                                              String schema, Map<String, Integer> tgtCols, Map<String, Object> row, Object targetId)
            throws SQLException {
        if ("migzyz_business_module".equalsIgnoreCase(tableName) && row.get("module_code") != null) {
            String qualifiedProjectTable = MetaStoreSchemaInitializer.qualifyTable(dbType, schema, "migzyz_project");
            Map<String, Integer> projectCols = inspectTargetTableColumns(conn, qualifiedProjectTable);
            if (projectCols.containsKey("module_id")) {
                String remapSql = "UPDATE " + qualifiedProjectTable + " SET module_id = ? "
                        + "WHERE module_id IN (SELECT id FROM " + qualifiedTable
                        + " WHERE module_code = ? AND deleted = ? AND id <> ?)";
                try (PreparedStatement remapPs = conn.prepareStatement(remapSql)) {
                    bindTypedParam(remapPs, 1, targetId, projectCols.get("module_id"), dbType);
                    bindTypedParam(remapPs, 2, row.get("module_code"), tgtCols.get("module_code"), dbType);
                    bindTypedParam(remapPs, 3, asInt(row.get("deleted"), 0), tgtCols.get("deleted"), dbType);
                    bindTypedParam(remapPs, 4, targetId, tgtCols.get("id"), dbType);
                    remapPs.executeUpdate();
                }
            }
            String sql = "DELETE FROM " + qualifiedTable + " WHERE module_code = ? AND deleted = ? AND id <> ?";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                bindTypedParam(ps, 1, row.get("module_code"), tgtCols.get("module_code"), dbType);
                bindTypedParam(ps, 2, asInt(row.get("deleted"), 0), tgtCols.get("deleted"), dbType);
                bindTypedParam(ps, 3, targetId, tgtCols.get("id"), dbType);
                ps.executeUpdate();
            }
        } else if ("migzyz_project".equalsIgnoreCase(tableName) && row.get("project_code") != null) {
            String sql = "DELETE FROM " + qualifiedTable + " WHERE project_code = ? AND deleted = ? AND id <> ?";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                bindTypedParam(ps, 1, row.get("project_code"), tgtCols.get("project_code"), dbType);
                bindTypedParam(ps, 2, asInt(row.get("deleted"), 0), tgtCols.get("deleted"), dbType);
                bindTypedParam(ps, 3, targetId, tgtCols.get("id"), dbType);
                ps.executeUpdate();
            }
        } else if ("migzyz_mapping_job".equalsIgnoreCase(tableName)
                && row.get("project_id") != null && row.get("job_code") != null) {
            String sql = "DELETE FROM " + qualifiedTable + " WHERE project_id = ? AND job_code = ? AND deleted = ? AND id <> ?";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                bindTypedParam(ps, 1, row.get("project_id"), tgtCols.get("project_id"), dbType);
                bindTypedParam(ps, 2, row.get("job_code"), tgtCols.get("job_code"), dbType);
                bindTypedParam(ps, 3, asInt(row.get("deleted"), 0), tgtCols.get("deleted"), dbType);
                bindTypedParam(ps, 4, targetId, tgtCols.get("id"), dbType);
                ps.executeUpdate();
            }
        } else if ("migzyz_job_watermark".equalsIgnoreCase(tableName)
                && row.get("project_id") != null && row.get("job_id") != null) {
            String sql = "DELETE FROM " + qualifiedTable + " WHERE project_id = ? AND job_id = ? AND id <> ?";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                bindTypedParam(ps, 1, row.get("project_id"), tgtCols.get("project_id"), dbType);
                bindTypedParam(ps, 2, row.get("job_id"), tgtCols.get("job_id"), dbType);
                bindTypedParam(ps, 3, targetId, tgtCols.get("id"), dbType);
                ps.executeUpdate();
            }
        } else if ("migzyz_exec_batch".equalsIgnoreCase(tableName) && row.get("batch_no") != null) {
            String sql = "DELETE FROM " + qualifiedTable + " WHERE batch_no = ? AND id <> ?";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                bindTypedParam(ps, 1, row.get("batch_no"), tgtCols.get("batch_no"), dbType);
                bindTypedParam(ps, 2, targetId, tgtCols.get("id"), dbType);
                ps.executeUpdate();
            }
        }
    }

    private void bindTypedParam(PreparedStatement ps, int idx, Object val, int jdbcType, String dbType) throws SQLException {
        if (val == null) {
            ps.setNull(idx, mapNullType(jdbcType, dbType));
            return;
        }
        if (jdbcType == Types.TIMESTAMP || jdbcType == Types.TIMESTAMP_WITH_TIMEZONE || jdbcType == Types.DATE) {
            Timestamp ts = parseTimestamp(val);
            if (ts == null) {
                ps.setNull(idx, Types.TIMESTAMP);
            } else {
                ps.setTimestamp(idx, ts);
            }
            return;
        }
        if (jdbcType == Types.BIGINT) {
            Long lv = asLong(val);
            if (lv != null) ps.setLong(idx, lv);
            else ps.setObject(idx, val);
            return;
        }
        if (jdbcType == Types.INTEGER || jdbcType == Types.SMALLINT || jdbcType == Types.TINYINT) {
            Integer iv = asIntegerOrNull(val);
            if (iv != null) ps.setInt(idx, iv);
            else ps.setObject(idx, val);
            return;
        }
        if (jdbcType == Types.DECIMAL || jdbcType == Types.NUMERIC) {
            if (val instanceof BigDecimal) {
                ps.setBigDecimal(idx, (BigDecimal) val);
            } else if (val instanceof Number) {
                ps.setBigDecimal(idx, new BigDecimal(val.toString()));
            } else {
                try {
                    ps.setBigDecimal(idx, new BigDecimal(String.valueOf(val).trim()));
                } catch (Exception ignored) {
                    ps.setObject(idx, val);
                }
            }
            return;
        }
        if (jdbcType == Types.DOUBLE || jdbcType == Types.FLOAT || jdbcType == Types.REAL
                || jdbcType == 100 || jdbcType == 101) { // Oracle BINARY_FLOAT (100) / BINARY_DOUBLE (101)
            if (val instanceof Number) {
                ps.setDouble(idx, ((Number) val).doubleValue());
            } else {
                ps.setDouble(idx, Double.parseDouble(String.valueOf(val).trim()));
            }
            return;
        }
        if (jdbcType == Types.BOOLEAN || jdbcType == Types.BIT) {
            if (val instanceof Boolean) {
                ps.setBoolean(idx, (Boolean) val);
            } else if (val instanceof Number) {
                ps.setBoolean(idx, ((Number) val).intValue() != 0);
            } else {
                ps.setBoolean(idx, "true".equalsIgnoreCase(String.valueOf(val).trim()) || "1".equals(String.valueOf(val).trim()));
            }
            return;
        }
        String text = String.valueOf(val);
        if (jdbcType == Types.CLOB || jdbcType == Types.NCLOB || jdbcType == Types.LONGVARCHAR) {
            ps.setCharacterStream(idx, new StringReader(text), text.length());
            return;
        }
        ps.setString(idx, text);
    }

    private static int mapNullType(int jdbcType, String dbType) {
        if ("ORACLE".equals(dbType) || "DM8".equals(dbType)) {
            if (jdbcType == Types.CLOB || jdbcType == Types.NCLOB || jdbcType == Types.LONGVARCHAR) {
                return Types.CLOB;
            }
            if (jdbcType == Types.TIMESTAMP || jdbcType == Types.DATE) {
                return Types.TIMESTAMP;
            }
            if (jdbcType == Types.BIGINT || jdbcType == Types.INTEGER || jdbcType == Types.SMALLINT
                    || jdbcType == Types.DECIMAL || jdbcType == Types.NUMERIC || jdbcType == Types.DOUBLE
                    || jdbcType == 100 || jdbcType == 101) {
                return Types.NUMERIC;
            }
            return Types.VARCHAR;
        }
        return jdbcType == Types.OTHER ? Types.VARCHAR : jdbcType;
    }

    private static Timestamp parseTimestamp(Object val) {
        if (val instanceof Timestamp) return (Timestamp) val;
        if (val instanceof Number) return new Timestamp(((Number) val).longValue());
        String s = String.valueOf(val).trim();
        if (s.isEmpty()) return null;
        try {
            return Timestamp.valueOf(s.replace('T', ' '));
        } catch (Exception ignored) {
        }
        try {
            return Timestamp.valueOf(LocalDateTime.parse(s, ROW_TS_FMT));
        } catch (Exception ignored) {
        }
        try {
            return Timestamp.valueOf(LocalDateTime.parse(s, DISPLAY_TS_FMT));
        } catch (Exception ignored) {
        }
        try {
            return Timestamp.valueOf(LocalDate.parse(s).atStartOfDay());
        } catch (Exception ignored) {
        }
        return null;
    }

    // ==================== Internal File & Scheduler Management ====================

    private synchronized void reschedulePeriodicTask() {
        if (periodicFuture != null && !periodicFuture.isDone()) {
            periodicFuture.cancel(false);
            periodicFuture = null;
        }
        BackupConfig cfg = getEffectiveConfig();
        if (!cfg.isEnabled()) {
            log.info("核心配置定时备份已暂停");
            return;
        }
        long intervalMin = Math.max(5L, cfg.getIntervalMinutes());
        periodicFuture = scheduler.scheduleAtFixedRate(new Runnable() {
            @Override
            public void run() {
                try {
                    createBackup("SCHEDULED", "定时自动备份（每 " + intervalMin + " 分钟）", false);
                } catch (Throwable ex) {
                    log.warn("定时自动备份执行异常: {}", ex.getMessage());
                }
            }
        }, intervalMin, intervalMin, TimeUnit.MINUTES);
        log.info("已调度核心配置定时备份：每 {} 分钟执行，滚动保留最近 {} 份，目录={}",
                intervalMin, cfg.getMaxRetainCount(), resolveBackupDir(cfg).toAbsolutePath());
    }

    private BackupConfig loadOrInitConfig() {
        Path cfgFile = workDirManager.getWorkDir().resolve(CONFIG_FILE_NAME);
        if (Files.exists(cfgFile)) {
            try {
                byte[] bytes = Files.readAllBytes(cfgFile);
                BackupConfig parsed = objectMapper.readValue(bytes, BackupConfig.class);
                if (parsed != null) {
                    if (parsed.getIntervalMinutes() <= 0) parsed.setIntervalMinutes(30);
                    if (parsed.getMaxRetainCount() <= 0) parsed.setMaxRetainCount(100);
                    if (parsed.getChangeDebounceSeconds() <= 0) parsed.setChangeDebounceSeconds(30);
                    return parsed;
                }
            } catch (Exception e) {
                log.warn("读取备份配置文件失败，回退默认配置: {}", e.getMessage());
            }
        }
        BackupConfig def = new BackupConfig();
        def.setUpdatedAt(LocalDateTime.now().format(DISPLAY_TS_FMT));
        try {
            saveConfigFile(def);
        } catch (Exception ignored) {
        }
        return def;
    }

    private void saveConfigFile(BackupConfig cfg) {
        try {
            Path cfgFile = workDirManager.getWorkDir().resolve(CONFIG_FILE_NAME);
            Files.createDirectories(cfgFile.getParent());
            byte[] json = objectMapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(cfg);
            Files.write(cfgFile, json);
        } catch (IOException e) {
            throw new BizException(ErrorCode.ENGINE_ERR, "保存备份配置失败: " + e.getMessage(), e);
        }
    }

    private BackupConfig getEffectiveConfig() {
        BackupConfig cfg = this.currentConfig;
        if (cfg == null) {
            cfg = loadOrInitConfig();
            this.currentConfig = cfg;
        }
        return cfg;
    }

    public Path resolveBackupDir(BackupConfig cfg) {
        if (cfg != null && cfg.getBackupDir() != null && !cfg.getBackupDir().trim().isEmpty()) {
            return Paths.get(cfg.getBackupDir().trim());
        }
        return workDirManager.getWorkDir().resolve(DEFAULT_BACKUP_SUBDIR);
    }

    private void primeLastBackupHash() {
        try {
            List<BackupRecordVo> list = listBackupRecordsInternal(resolveBackupDir(getEffectiveConfig()));
            if (!list.isEmpty()) {
                this.lastBackupId = list.get(0).getBackupId();
                this.lastContentSha256 = list.get(0).getContentSha256();
                if (this.lastRunTime == null) {
                    this.lastRunTime = list.get(0).getCreatedAt();
                    this.lastRunStatus = "READY";
                    this.lastRunMessage = "已加载本地历史备份基线";
                }
            } else {
                this.lastBackupId = null;
                this.lastContentSha256 = null;
            }
        } catch (Exception ignored) {
        }
    }

    private List<BackupRecordVo> listBackupRecordsInternal(Path dir) {
        if (dir == null || !Files.isDirectory(dir)) {
            return Collections.emptyList();
        }
        List<Path> files = new ArrayList<Path>();
        try (Stream<Path> s = Files.list(dir)) {
            s.filter(new java.util.function.Predicate<Path>() {
                @Override
                public boolean test(Path p) {
                    if (!Files.isRegularFile(p)) return false;
                    String fn = p.getFileName().toString();
                    return fn.startsWith(BACKUP_FILE_PREFIX)
                            && (fn.endsWith(BACKUP_GZ_SUFFIX) || fn.endsWith(BACKUP_JSON_SUFFIX));
                }
            }).forEach(files::add);
        } catch (IOException e) {
            log.warn("扫描备份目录失败 {}: {}", dir, e.getMessage());
            return Collections.emptyList();
        }

        // Sort newest first by filename timestamp (descending)
        files.sort(new Comparator<Path>() {
            @Override
            public int compare(Path a, Path b) {
                return b.getFileName().toString().compareTo(a.getFileName().toString());
            }
        });

        List<BackupRecordVo> out = new ArrayList<BackupRecordVo>(files.size());
        Set<String> activeNames = new HashSet<String>();
        for (Path p : files) {
            String fn = p.getFileName().toString();
            activeNames.add(fn);
            try {
                long mtime = Files.getLastModifiedTime(p).toMillis();
                long size = Files.size(p);
                CachedBackupEntry cached = entryCache.get(fn);
                if (cached != null && cached.mtime == mtime && cached.size == size) {
                    out.add(cached.record);
                    continue;
                }
                BackupArchive archive = readArchive(p);
                BackupRecordVo rec = toRecordVo(archive, fn, size);
                entryCache.put(fn, new CachedBackupEntry(mtime, size, rec));
                out.add(rec);
            } catch (Exception ex) {
                log.debug("跳过损坏的备份文件 {}: {}", fn, ex.getMessage());
            }
        }
        entryCache.keySet().retainAll(activeNames);
        return out;
    }

    private int pruneOldBackups(Path dir, int maxRetainCount) {
        return pruneOldBackups(dir, maxRetainCount, null);
    }

    private int pruneOldBackups(Path dir, int maxRetainCount, String protectedFileName) {
        if (dir == null || !Files.isDirectory(dir) || maxRetainCount <= 0) {
            return 0;
        }
        List<Path> files = new ArrayList<Path>();
        try (Stream<Path> s = Files.list(dir)) {
            s.filter(p -> {
                if (!Files.isRegularFile(p)) return false;
                String fn = p.getFileName().toString();
                return fn.startsWith(BACKUP_FILE_PREFIX)
                        && (fn.endsWith(BACKUP_GZ_SUFFIX) || fn.endsWith(BACKUP_JSON_SUFFIX));
            }).forEach(files::add);
        } catch (IOException e) {
            return 0;
        }
        if (files.size() <= maxRetainCount) {
            return 0;
        }
        files.sort(new Comparator<Path>() {
            @Override
            public int compare(Path a, Path b) {
                try {
                    int cmp = Long.compare(Files.getLastModifiedTime(b).toMillis(),
                            Files.getLastModifiedTime(a).toMillis());
                    if (cmp != 0) return cmp;
                } catch (IOException ignored) {
                }
                return b.getFileName().toString().compareTo(a.getFileName().toString());
            }
        });
        int removed = 0;
        for (int i = maxRetainCount; i < files.size(); i++) {
            Path old = files.get(i);
            if (protectedFileName != null && protectedFileName.equals(old.getFileName().toString())) {
                continue;
            }
            try {
                Files.deleteIfExists(old);
                entryCache.remove(old.getFileName().toString());
                removed++;
            } catch (IOException ignored) {
            }
        }
        return removed;
    }

    private void validateSafeBackupDir(String rawDir) {
        if (rawDir == null || rawDir.isEmpty()) {
            return;
        }
        if (rawDir.startsWith("\\\\") || rawDir.startsWith("//")) {
            throw new BizException(ErrorCode.INVALID_PARAM, "不支持直接配置未挂载的 UNC 网络路径，请挂载为本地盘符后再配置");
        }
        Path candidate;
        try {
            candidate = Paths.get(rawDir).toAbsolutePath().normalize();
        } catch (Exception e) {
            throw new BizException(ErrorCode.INVALID_PARAM, "备份目录路径格式不合法: " + e.getMessage());
        }
        Path workRoot = workDirManager.getWorkDir().toAbsolutePath().normalize();
        if (candidate.equals(workRoot)) {
            throw new BizException(ErrorCode.INVALID_PARAM,
                    "备份目录不能与工作根目录（./data）重合，请使用子目录（如 ./data/backups）或其他独立目录");
        }
        String normLower = candidate.toString().replace('\\', '/').toLowerCase(Locale.ROOT);
        if (normLower.equals("/") || normLower.matches("^[a-z]:/?$")
                || normLower.startsWith("c:/windows") || normLower.startsWith("/etc")
                || normLower.startsWith("/usr") || normLower.startsWith("/bin")
                || normLower.startsWith("/proc") || normLower.startsWith("/sys")) {
            throw new BizException(ErrorCode.INVALID_PARAM, "禁止将系统敏感目录或磁盘根目录设为备份目录");
        }
    }

    private Path resolveExistingBackupFile(String backupId) {
        if (backupId == null || backupId.trim().isEmpty()) {
            throw new BizException(ErrorCode.INVALID_PARAM, "backupId 不能为空");
        }
        String clean = backupId.trim();
        if (clean.contains("..") || clean.contains("/") || clean.contains("\\")
                || !SAFE_BACKUP_ID_PATTERN.matcher(clean).matches()) {
            throw new BizException(ErrorCode.INVALID_PARAM, "非法的备份 ID: " + clean);
        }
        String base = stripExt(clean);
        if (!base.startsWith(BACKUP_FILE_PREFIX)) {
            throw new BizException(ErrorCode.INVALID_PARAM, "非法的备份文件命名（仅允许访问平台生成的备份文件）: " + clean);
        }
        Path dir = resolveBackupDir(getEffectiveConfig()).toAbsolutePath().normalize();
        Path realDir;
        try {
            realDir = Files.exists(dir) ? dir.toRealPath() : dir;
        } catch (IOException e) {
            realDir = dir;
        }
        Path gz = dir.resolve(base + BACKUP_GZ_SUFFIX).normalize();
        if (gz.startsWith(dir) && Files.isRegularFile(gz)) {
            try {
                if (gz.toRealPath().startsWith(realDir)) return gz;
            } catch (IOException ignored) {
            }
        }
        Path plain = dir.resolve(base + BACKUP_JSON_SUFFIX).normalize();
        if (plain.startsWith(dir) && Files.isRegularFile(plain)) {
            try {
                if (plain.toRealPath().startsWith(realDir)) return plain;
            } catch (IOException ignored) {
            }
        }
        throw new BizException(ErrorCode.NOT_FOUND, "备份文件不存在: " + clean);
    }

    private BackupArchive readArchive(Path file) {
        try (InputStream rawIn = new BufferedInputStream(Files.newInputStream(file))) {
            rawIn.mark(4);
            byte[] header = new byte[2];
            int n = rawIn.read(header);
            rawIn.reset();
            InputStream effective = (n == 2 && header[0] == (byte) 0x1f && header[1] == (byte) 0x8b)
                    ? new GZIPInputStream(rawIn) : rawIn;
            byte[] bounded = readStreamWithLimit(effective, MAX_UNCOMPRESSED_BACKUP_BYTES);
            return objectMapper.readValue(bounded, BackupArchive.class);
        } catch (BizException be) {
            throw be;
        } catch (Exception e) {
            throw new BizException(ErrorCode.ENGINE_ERR, "读取备份归档失败 (" + file.getFileName() + "): " + e.getMessage(), e);
        }
    }

    private String computeTablesSha256(Map<String, List<Map<String, Object>>> tables) {
        try {
            byte[] bytes = objectMapper.writeValueAsBytes(tables);
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(bytes);
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    private String computeSecretKeyFingerprint() {
        try {
            Path keyFile = workDirManager.getWorkDir().resolve(".secret.key");
            if (!Files.isRegularFile(keyFile)) {
                return "";
            }
            byte[] keyBytes = Files.readAllBytes(keyFile);
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(keyBytes);
            StringBuilder sb = new StringBuilder(16);
            for (int i = 0; i < 8 && i < digest.length; i++) {
                sb.append(String.format("%02x", digest[i]));
            }
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    private static void populateSummary(BackupSummary s, Map<String, List<Map<String, Object>>> tables) {
        s.setDatasourceCount(safeRows(tables, "migzyz_datasource").size());
        s.setBusinessModuleCount(safeRows(tables, "migzyz_business_module").size());
        s.setProjectCount(safeRows(tables, "migzyz_project").size());
        s.setDictGroupCount(safeRows(tables, "migzyz_dict_group").size());
        s.setDictItemCount(safeRows(tables, "migzyz_dict_item").size());
        s.setMappingJobCount(safeRows(tables, "migzyz_mapping_job").size());
        s.setSnapshotCount(safeRows(tables, "migzyz_mapping_snapshot").size());
        s.setWatermarkCount(safeRows(tables, "migzyz_job_watermark").size());
        s.setBatchCount(safeRows(tables, "migzyz_exec_batch").size());
        s.setJobRunCount(safeRows(tables, "migzyz_exec_job_run").size());
        s.setTotalRows(s.getDatasourceCount() + s.getBusinessModuleCount() + s.getProjectCount() + s.getDictGroupCount()
                + s.getDictItemCount() + s.getMappingJobCount() + s.getSnapshotCount()
                + s.getWatermarkCount() + s.getBatchCount() + s.getJobRunCount());
    }

    private static BackupRecordVo toRecordVo(BackupArchive a, String fileName, long fileSize) {
        BackupRecordVo vo = new BackupRecordVo();
        vo.setBackupId(a.getBackupId() != null ? a.getBackupId() : stripExt(fileName));
        vo.setFileName(fileName);
        vo.setFileSizeBytes(fileSize);
        vo.setCreatedAt(a.getCreatedAt());
        vo.setTrigger(a.getTrigger());
        vo.setReason(a.getReason());
        vo.setSourceDbType(a.getSourceDbType());
        vo.setSourceSchema(a.getSourceSchema());
        vo.setSecretKeyFingerprint(a.getSecretKeyFingerprint());
        vo.setContentSha256(a.getContentSha256());
        BackupSummary s = a.getSummary();
        if (s == null) {
            s = new BackupSummary();
            populateSummary(s, a.getTables());
        }
        vo.setSummary(s);
        return vo;
    }

    private static List<CoreTableDesc> buildCoreTableDescriptions() {
        List<CoreTableDesc> list = new ArrayList<CoreTableDesc>(CORE_TABLES.size());
        for (String tbl : CORE_TABLES) {
            CoreTableDesc d = new CoreTableDesc();
            d.setTableName(tbl.toUpperCase(Locale.ROOT));
            d.setLabel(CORE_TABLE_LABELS.getOrDefault(tbl, tbl));
            list.add(d);
        }
        return list;
    }

    private static List<Map<String, Object>> safeRows(Map<String, List<Map<String, Object>>> tables, String key) {
        if (tables == null) return Collections.emptyList();
        List<Map<String, Object>> rows = tables.get(key);
        if (rows == null) {
            rows = tables.get(key.toUpperCase(Locale.ROOT));
        }
        return rows != null ? rows : Collections.<Map<String, Object>>emptyList();
    }

    private static String stripExt(String name) {
        if (name.endsWith(BACKUP_GZ_SUFFIX)) {
            return name.substring(0, name.length() - BACKUP_GZ_SUFFIX.length());
        }
        if (name.endsWith(BACKUP_JSON_SUFFIX)) {
            return name.substring(0, name.length() - BACKUP_JSON_SUFFIX.length());
        }
        return name;
    }

    private static boolean isGzipBytes(byte[] bytes) {
        return bytes != null && bytes.length >= 2 && bytes[0] == (byte) 0x1f && bytes[1] == (byte) 0x8b;
    }

    private static byte[] gunzipBytes(byte[] gz) throws IOException {
        try (GZIPInputStream gzis = new GZIPInputStream(new ByteArrayInputStream(gz))) {
            return readStreamWithLimit(gzis, MAX_UNCOMPRESSED_BACKUP_BYTES);
        }
    }

    private static byte[] readStreamWithLimit(InputStream in, long maxBytes) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        long total = 0L;
        int n;
        while ((n = in.read(buf)) >= 0) {
            total += n;
            if (total > maxBytes) {
                throw new BizException(ErrorCode.INVALID_PARAM,
                        "备份文件解压后体积超过安全上限（最大允许 " + (maxBytes / (1024L * 1024L)) + "MB）");
            }
            baos.write(buf, 0, n);
        }
        return baos.toByteArray();
    }

    private static String normalizeTrigger(String trigger) {
        if (trigger == null || trigger.trim().isEmpty()) return "MANUAL";
        String up = trigger.trim().toUpperCase(Locale.ROOT);
        if ("SCHEDULED".equals(up) || "MANUAL".equals(up) || "CHANGE".equals(up)
                || "STARTUP".equals(up) || "PRE_RESTORE".equals(up) || "IMPORTED".equals(up)) {
            return up;
        }
        return "MANUAL";
    }

    private static String defaultTriggerReason(String trigger) {
        if ("SCHEDULED".equals(trigger)) return "定时自动备份";
        if ("CHANGE".equals(trigger)) return "配置变更自动快照";
        if ("STARTUP".equals(trigger)) return "服务启动基线检查";
        if ("PRE_RESTORE".equals(trigger)) return "恢复前自动保护快照";
        return "手动立即备份";
    }

    private static int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }

    private static String formatByteSize(long bytes) {
        if (bytes < 1024L) return bytes + " B";
        if (bytes < 1024L * 1024L) return String.format("%.1f KB", bytes / 1024.0);
        return String.format("%.2f MB", bytes / (1024.0 * 1024.0));
    }

    private static BackupConfig copyConfig(BackupConfig src) {
        BackupConfig c = new BackupConfig();
        if (src == null) return c;
        c.setEnabled(src.isEnabled());
        c.setIntervalMinutes(src.getIntervalMinutes());
        c.setMaxRetainCount(src.getMaxRetainCount());
        c.setBackupOnChange(src.isBackupOnChange());
        c.setChangeDebounceSeconds(src.getChangeDebounceSeconds());
        c.setBackupDir(src.getBackupDir());
        c.setUpdatedAt(src.getUpdatedAt());
        return c;
    }

    private static Long asLong(Object v) {
        if (v == null) return null;
        if (v instanceof Number) return ((Number) v).longValue();
        try {
            return Long.parseLong(String.valueOf(v).trim());
        } catch (Exception e) {
            return null;
        }
    }

    private static Integer asIntegerOrNull(Object v) {
        if (v == null) return null;
        if (v instanceof Number) return ((Number) v).intValue();
        try {
            return Integer.parseInt(String.valueOf(v).trim());
        } catch (Exception e) {
            return null;
        }
    }

    private static int asInt(Object v, int def) {
        Integer iv = asIntegerOrNull(v);
        return iv != null ? iv : def;
    }

    private static String asString(Object v) {
        return v == null ? null : String.valueOf(v);
    }

    // ==================== DTOs ====================

    private static final class CachedBackupEntry {
        final long mtime;
        final long size;
        final BackupRecordVo record;

        CachedBackupEntry(long mtime, long size, BackupRecordVo record) {
            this.mtime = mtime;
            this.size = size;
            this.record = record;
        }
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class BackupConfig {
        private boolean enabled = true;
        private int intervalMinutes = 30;
        private int maxRetainCount = 100;
        private boolean backupOnChange = true;
        private int changeDebounceSeconds = 30;
        private String backupDir = "";
        private String updatedAt;
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class BackupSummary {
        private int datasourceCount;
        private int businessModuleCount;
        private int projectCount;
        private int dictGroupCount;
        private int dictItemCount;
        private int mappingJobCount;
        private int snapshotCount;
        private int watermarkCount;
        private int batchCount;
        private int jobRunCount;
        private int totalRows;
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class BackupArchive {
        private int formatVersion = FORMAT_VERSION;
        private String appName;
        private String backupId;
        private String createdAt;
        private String trigger;
        private String reason;
        private String sourceDbType;
        private String sourceSchema;
        private String secretKeyFingerprint;
        private String contentSha256;
        private BackupSummary summary;
        private Map<String, List<Map<String, Object>>> tables = new LinkedHashMap<String, List<Map<String, Object>>>();
    }

    @Data
    public static class BackupRecordVo {
        private String backupId;
        private String fileName;
        private long fileSizeBytes;
        private String createdAt;
        private String trigger;
        private String reason;
        private String sourceDbType;
        private String sourceSchema;
        private String secretKeyFingerprint;
        private String contentSha256;
        private BackupSummary summary;
    }

    @Data
    public static class CoreTableDesc {
        private String tableName;
        private String label;
    }

    @Data
    public static class BackupOverviewVo {
        private BackupConfig config;
        private String effectiveBackupDir;
        private String secretKeyFingerprint;
        private int backupCount;
        private long totalSizeBytes;
        private String lastRunTime;
        private String lastRunStatus;
        private String lastRunMessage;
        private String lastBackupId;
        private List<CoreTableDesc> coreTables = new ArrayList<CoreTableDesc>();
        private List<BackupRecordVo> backups = new ArrayList<BackupRecordVo>();
    }

    @Data
    public static class BackupTriggerResult {
        private boolean created;
        private boolean skipped;
        private String backupId;
        private String fileName;
        private long fileSizeBytes;
        private String contentSha256;
        private int prunedCount;
        private String message;
        private BackupSummary summary;
        private BackupRecordVo record;
    }

    @Data
    public static class BackupDatasourceItem {
        private Long id;
        private String name;
        private String role;
        private String dbType;
        private String defaultSchema;
        private boolean deleted;
    }

    @Data
    public static class BackupJobItem {
        private Long id;
        private Long projectId;
        private String jobCode;
        private String name;
        private String sourceMode;
        private int version;
        private int snapshotCount;
        private String updatedAt;
        private boolean deleted;
    }

    @Data
    public static class BackupProjectItem {
        private Long id;
        private String projectCode;
        private String name;
        private String sourceSchema;
        private String targetSchema;
        private String sourceDsName;
        private String targetDsName;
        private int jobCount;
        private int dictGroupCount;
        private int batchCount;
        private boolean deleted;
        private List<BackupJobItem> jobs = new ArrayList<BackupJobItem>();
    }

    @Data
    public static class BackupDetailVo {
        private BackupRecordVo record;
        private String currentSecretKeyFingerprint;
        private boolean secretKeyMatched;
        private int globalDictGroupCount;
        private List<BackupDatasourceItem> datasources = new ArrayList<BackupDatasourceItem>();
        private List<BackupProjectItem> projects = new ArrayList<BackupProjectItem>();
    }

    @Data
    public static class RestoreReq {
        private String mode = "FULL"; // FULL or SELECTIVE
        private List<Long> projectIds;
        private List<Long> jobIds;
        private Boolean includeDatasources = Boolean.TRUE;
        private Boolean includeDicts = Boolean.TRUE;
        private Boolean includeSnapshots = Boolean.TRUE;
        private Boolean includeBatches = Boolean.FALSE;
        private Boolean reviveDeleted = Boolean.TRUE;
        private Boolean createPreRestoreBackup = Boolean.TRUE;
    }

    @Data
    public static class RestoreResult {
        private String backupId;
        private String mode;
        private String preRestoreBackupId;
        private boolean secretKeyMatched;
        private long totalRestoredRows;
        private String message;
        private Map<String, Long> tableCounts = new LinkedHashMap<String, Long>();
    }

    public static class DownloadPayload {
        private final String fileName;
        private final String contentType;
        private final byte[] bytes;

        public DownloadPayload(String fileName, String contentType, byte[] bytes) {
            this.fileName = fileName;
            this.contentType = contentType;
            this.bytes = bytes;
        }

        public String getFileName() { return fileName; }
        public String getContentType() { return contentType; }
        public byte[] getBytes() { return bytes; }
    }
}
