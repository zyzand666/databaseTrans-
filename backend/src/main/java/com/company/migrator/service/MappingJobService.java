package com.company.migrator.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import org.apache.ibatis.session.ExecutorType;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import com.company.migrator.common.BizException;
import com.company.migrator.common.ClientIpUtil;
import com.company.migrator.common.ErrorCode;
import com.company.migrator.common.SnowflakeIdGenerator;
import com.company.migrator.config.HotSwappableControlDataSource;
import com.company.migrator.config.MetaStoreConfig;
import com.company.migrator.config.MetaStoreSchemaInitializer;
import com.company.migrator.controller.OverviewController;
import com.company.migrator.dto.MappingJobSummaryDto;
import com.company.migrator.dto.dsl.MappingJobDsl;
import com.company.migrator.engine.BatchOrchestrator;
import com.company.migrator.engine.DryRunExecutor;
import com.company.migrator.engine.PostSqlExecutor;
import com.company.migrator.engine.SmartMetadataMatcher;
import com.company.migrator.engine.SourceDataProfiler;
import com.company.migrator.engine.SourceSqlBuilder;
import com.company.migrator.engine.TransformEngine;
import com.company.migrator.engine.UnionColumnAligner;
import com.company.migrator.entity.MigAuditLog;
import com.company.migrator.entity.MigDatasource;
import com.company.migrator.entity.MigDictItem;
import com.company.migrator.entity.MigDirtyRecord;
import com.company.migrator.entity.MigExecJobRun;
import com.company.migrator.entity.MigMappingJob;
import com.company.migrator.entity.MigMappingSnapshot;
import com.company.migrator.entity.MigProject;
import com.company.migrator.mapper.MigAuditLogMapper;
import com.company.migrator.mapper.MigDirtyRecordMapper;
import com.company.migrator.mapper.MigExecJobRunMapper;
import com.company.migrator.mapper.MigMappingJobMapper;
import com.company.migrator.mapper.MigMappingSnapshotMapper;
import com.company.migrator.spi.model.ColumnMeta;
import com.company.migrator.spi.model.TableMeta;
import com.company.migrator.spi.model.TableSummary;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.sql.Clob;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import lombok.Data;
import org.apache.poi.ss.usermodel.BorderStyle;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.FillPatternType;
import org.apache.poi.ss.usermodel.Font;
import org.apache.poi.ss.usermodel.HorizontalAlignment;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.VerticalAlignment;
import org.apache.poi.xssf.usermodel.XSSFCellStyle;
import org.apache.poi.xssf.usermodel.XSSFColor;
import org.apache.poi.xssf.usermodel.XSSFFont;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class MappingJobService {
    private static final Logger log = LoggerFactory.getLogger(MappingJobService.class);
    private final MigMappingJobMapper jobMapper;
    private final MigMappingSnapshotMapper snapshotMapper;
    private final ProjectService projectService;
    private final DatasourceService datasourceService;
    private final MetadataService metadataService;
    private final DictService dictService;
    private final BatchOrchestrator orchestrator;
    private static final Pattern IDENTIFIER_PATTERN = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]*$");
    private static final Pattern ID_MAP_DOMAIN_PATTERN = Pattern.compile("^[A-Za-z0-9_.\\-]{1,80}$");
    private static final Pattern FUZZY_SEP_PATTERN = Pattern.compile("[\\s_\\-./\\\\:,;()\\[\\]{}<>→|]+");
    private static final Pattern DICT_CALL_PATTERN =
            Pattern.compile("\\bdict(?:OrDefault)?\\s*\\(\\s*['\"]([^'\"]+)['\"]");

    private final DryRunExecutor dryRunExecutor;
    private final SourceDataProfiler sourceDataProfiler;
    private final MigExecJobRunMapper jobRunMapper;
    private final MigDirtyRecordMapper dirtyRecordMapper;
    private final ObjectMapper objectMapper;
    private final SqlSessionFactory sqlSessionFactory;
    private final TransformEngine exprValidator = new TransformEngine(new SnowflakeIdGenerator(2L));
    private final UnionColumnAligner unionColumnAligner = new UnionColumnAligner();
    private final Map<Long, CachedJobDslEntry> jobDslCache = new ConcurrentHashMap<Long, CachedJobDslEntry>();
    private final Map<String, CachedProjectMemory> projectMemoryCache = new ConcurrentHashMap<String, CachedProjectMemory>();
    private final ConcurrentHashMap<Long, Object> jobWriteLocks = new ConcurrentHashMap<Long, Object>();
    private volatile Boolean summaryColumnAvailable;

    @Autowired(required = false)
    private HotSwappableControlDataSource controlDataSource;

    @Autowired(required = false)
    @Qualifier("controlPlaneIoExecutor")
    private ExecutorService sharedIoExecutor;

    @Autowired(required = false)
    private PlatformTransactionManager transactionManager;

    @Autowired(required = false)
    private ObjectProvider<OverviewController> overviewControllerProvider;

    @Autowired(required = false)
    private ObjectProvider<BusinessModuleService> businessModuleServiceProvider;

    @Autowired(required = false)
    private MigAuditLogMapper auditLogMapper;

    @Autowired(required = false)
    private AuditOperatorDirectoryService operatorDirectoryService;

    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady() {
        probeSummaryColumnAvailable();
    }

    /**
     * 管控库切换或结构变更后刷新列可用性探测标志，并清空任务级 DSL 与项目记忆缓存。
     */
    public void refreshSchemaCapabilitiesAndClearCaches() {
        this.summaryColumnAvailable = null;
        jobDslCache.clear();
        projectMemoryCache.clear();
        probeSummaryColumnAvailable();
    }

    private boolean isSummaryColumnAvailable() {
        Boolean cached = this.summaryColumnAvailable;
        if (cached != null) {
            return cached.booleanValue();
        }
        return probeSummaryColumnAvailable();
    }

    private boolean probeSummaryColumnAvailable() {
        if (controlDataSource == null) {
            this.summaryColumnAvailable = Boolean.FALSE;
            return false;
        }
        try (Connection conn = controlDataSource.getConnection()) {
            MetaStoreConfig cfg = controlDataSource.getCurrentConfig();
            String dbType = cfg != null ? cfg.getDbType() : null;
            String schema = cfg != null ? cfg.getSchema() : null;
            boolean exists = MetaStoreSchemaInitializer.hasColumn(
                    conn, dbType, schema, "migzyz_mapping_job", "summary_json");
            this.summaryColumnAvailable = Boolean.valueOf(exists);
            return exists;
        } catch (Exception e) {
            log.debug("Probing migzyz_mapping_job.summary_json failed: {}", e.getMessage());
            this.summaryColumnAvailable = Boolean.FALSE;
            return false;
        }
    }

    private String resolveMappingJobTableRef(Connection conn) {
        MetaStoreConfig cfg = controlDataSource != null ? controlDataSource.getCurrentConfig() : null;
        String dbType = MetaStoreSchemaInitializer.normalizeDbType(cfg != null ? cfg.getDbType() : null, conn);
        String schema = cfg != null ? cfg.getSchema() : null;
        return MetaStoreSchemaInitializer.qualifyTable(dbType, schema, "migzyz_mapping_job");
    }

    private void invalidateOverviewCache() {
        final OverviewController oc = overviewControllerProvider != null
                ? overviewControllerProvider.getIfAvailable() : null;
        final BusinessModuleService bms = businessModuleServiceProvider != null
                ? businessModuleServiceProvider.getIfAvailable() : null;
        if (oc != null) {
            oc.invalidateCache();
        }
        if (bms != null) {
            bms.invalidateCache();
        }
        if ((oc != null || bms != null) && TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    if (oc != null) {
                        oc.invalidateCache();
                    }
                    if (bms != null) {
                        bms.invalidateCache();
                    }
                }
            });
        }
    }

    private Object getJobWriteLock(Long jobId) {
        if (jobId == null) {
            return new Object();
        }
        return jobWriteLocks.computeIfAbsent(jobId, k -> new Object());
    }

    private <T> T executeInTx(Supplier<T> action) {
        if (transactionManager != null) {
            TransactionTemplate txTemplate = new TransactionTemplate(transactionManager);
            return txTemplate.execute(status -> action.get());
        }
        return action.get();
    }

    /**
     * 轻量物化摘要结构（对应 V9 增量列 migzyz_mapping_job.summary_json，序列化约 300B）。
     * 用于列表与分页场景免读大 CLOB dsl_json；老库无此列时自动回退至任务级解析缓存。
     */
    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class MaterializedJobSummary {
        private Integer version;
        private String sourceSummary;
        private List<String> targetTables = new ArrayList<String>();
        private Integer mappedFieldCount;
        private Integer pendingReviewFieldCount;
        private Integer remarkedFieldCount;
        private int preSqlCount;
        private int postSqlCount;
        private String configStatus;
        private String writeModeSummary;
        private String preCleanModeSummary;
        private Boolean incrementalEnabled;
    }

    /**
     * 不可变任务级已解析快照，供本服务内部与 CoverageAuditService 直接共享复用，彻底消灭二次 CLOB 读取与二次反序列化。
     */
    public static final class ParsedJobSnapshot {
        private final Long id;
        private final Long projectId;
        private final String jobCode;
        private final String jobName;
        private final String mappingType;
        private final Integer enabled;
        private final Integer version;
        private final LocalDateTime updatedAt;
        private final MappingJobDsl dsl;
        private final List<String> targetTables;

        public ParsedJobSnapshot(Long id, Long projectId, String jobCode, String jobName,
                                 String mappingType, Integer enabled, Integer version,
                                 LocalDateTime updatedAt, MappingJobDsl dsl, List<String> targetTables) {
            this.id = id;
            this.projectId = projectId;
            this.jobCode = jobCode;
            this.jobName = jobName;
            this.mappingType = mappingType;
            this.enabled = enabled;
            this.version = version;
            this.updatedAt = updatedAt;
            this.dsl = dsl;
            this.targetTables = targetTables != null
                    ? Collections.unmodifiableList(new ArrayList<String>(targetTables))
                    : Collections.<String>emptyList();
        }

        public Long getId() {
            return id;
        }

        public Long getProjectId() {
            return projectId;
        }

        public String getJobCode() {
            return jobCode;
        }

        public String getJobName() {
            return jobName;
        }

        public String getMappingType() {
            return mappingType;
        }

        public Integer getEnabled() {
            return enabled;
        }

        public Integer getVersion() {
            return version;
        }

        public LocalDateTime getUpdatedAt() {
            return updatedAt;
        }

        public MappingJobDsl getDsl() {
            return dsl;
        }

        public List<String> getTargetTables() {
            return targetTables;
        }

        public MigMappingJob toLightweightJob() {
            MigMappingJob j = new MigMappingJob();
            j.setId(id);
            j.setProjectId(projectId);
            j.setJobCode(jobCode);
            j.setJobName(jobName);
            j.setMappingType(mappingType);
            j.setEnabled(enabled);
            j.setVersion(version);
            j.setUpdatedAt(updatedAt);
            return j;
        }
    }

    private static final class CachedJobDslEntry {
        final Long jobId;
        final Long projectId;
        final Integer version;
        final LocalDateTime updatedAt;
        final String jobCode;
        final String jobName;
        final String mappingType;
        final Integer enabled;
        final MappingJobDsl dsl;
        final List<String> targetTables;
        final boolean dslMatchesVersionOnly;

        CachedJobDslEntry(Long jobId, Long projectId, Integer version, LocalDateTime updatedAt,
                          String jobCode, String jobName, String mappingType, Integer enabled,
                          MappingJobDsl dsl, List<String> targetTables, boolean dslMatchesVersionOnly) {
            this.jobId = jobId;
            this.projectId = projectId;
            this.version = version;
            this.updatedAt = updatedAt;
            this.jobCode = jobCode;
            this.jobName = jobName;
            this.mappingType = mappingType;
            this.enabled = enabled;
            this.dsl = dsl;
            this.targetTables = targetTables != null
                    ? Collections.unmodifiableList(new ArrayList<String>(targetTables))
                    : Collections.<String>emptyList();
            this.dslMatchesVersionOnly = dslMatchesVersionOnly;
        }

        CachedJobDslEntry withAlignedRowMeta(MigMappingJob row) {
            return new CachedJobDslEntry(
                    jobId,
                    row.getProjectId() != null ? row.getProjectId() : projectId,
                    row.getVersion() != null ? row.getVersion() : version,
                    row.getUpdatedAt(),
                    row.getJobCode(),
                    row.getJobName(),
                    row.getMappingType(),
                    row.getEnabled(),
                    dsl,
                    targetTables,
                    false);
        }

        CachedJobDslEntry withUpdatedMeta(String nextCode, String nextName, String nextMappingType,
                                          Integer nextEnabled, LocalDateTime nextUpdatedAt) {
            return new CachedJobDslEntry(
                    jobId,
                    projectId,
                    version,
                    nextUpdatedAt != null ? nextUpdatedAt : updatedAt,
                    nextCode != null ? nextCode : jobCode,
                    nextName != null ? nextName : jobName,
                    nextMappingType != null ? nextMappingType : mappingType,
                    nextEnabled != null ? nextEnabled : enabled,
                    dsl,
                    targetTables,
                    true);
        }

        ParsedJobSnapshot toSnapshot() {
            return new ParsedJobSnapshot(
                    jobId, projectId, jobCode, jobName, mappingType, enabled, version, updatedAt, dsl, targetTables);
        }
    }

    private static class CachedProjectMemory {
        final String fingerprint;
        final ProjectMemoryIndex index;

        CachedProjectMemory(String fingerprint, ProjectMemoryIndex index) {
            this.fingerprint = fingerprint;
            this.index = index;
        }
    }

    private static List<String> extractTargetTablesFromDsl(MappingJobDsl dsl) {
        if (dsl == null || dsl.getTargets() == null || dsl.getTargets().isEmpty()) {
            return Collections.emptyList();
        }
        Set<String> set = new LinkedHashSet<String>();
        for (MappingJobDsl.TargetTableSpec t : dsl.getTargets()) {
            if (t != null && !isBlank(t.getTable())) {
                set.add(t.getTable().trim());
            }
        }
        return set.isEmpty() ? Collections.<String>emptyList()
                : Collections.unmodifiableList(new ArrayList<String>(set));
    }

    private static boolean isCachedEntryValid(CachedJobDslEntry entry, MigMappingJob row) {
        if (entry == null || row == null) {
            return false;
        }
        if (row.getProjectId() != null && entry.projectId != null && !entry.projectId.equals(row.getProjectId())) {
            return false;
        }
        if (!Objects.equals(entry.version, row.getVersion())) {
            return false;
        }
        if (Objects.equals(entry.updatedAt, row.getUpdatedAt())) {
            return true;
        }
        return entry.dslMatchesVersionOnly;
    }

    private static String computeSnapshotsFingerprint(List<ParsedJobSnapshot> snapshots) {
        if (snapshots == null || snapshots.isEmpty()) {
            return "0";
        }
        StringBuilder sb = new StringBuilder(snapshots.size() * 24);
        sb.append(snapshots.size());
        for (ParsedJobSnapshot s : snapshots) {
            sb.append('|').append(s.getId())
                    .append(':').append(s.getVersion())
                    .append(':').append(s.getEnabled())
                    .append(':').append(s.getUpdatedAt());
        }
        return sb.toString();
    }

    private void runAfterCommitOrNow(final Runnable action) {
        if (action == null) {
            return;
        }
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    try {
                        action.run();
                    } catch (Exception e) {
                        log.debug("After-commit cache/summary hook warning: {}", e.getMessage());
                    }
                }
            });
        } else {
            try {
                action.run();
            } catch (Exception e) {
                log.debug("Post-write cache/summary hook warning: {}", e.getMessage());
            }
        }
    }

    private void evictProjectMemoryCache(Long projectId) {
        if (projectId == null) {
            return;
        }
        String prefix = projectId + "|";
        for (String key : new ArrayList<String>(projectMemoryCache.keySet())) {
            if (key != null && key.startsWith(prefix)) {
                projectMemoryCache.remove(key);
            }
        }
    }

    private void putCachedJobDslAfterCommit(final MigMappingJob saved, final Long fallbackProjectId, final MappingJobDsl dsl) {
        if (saved == null || saved.getId() == null) {
            return;
        }
        final Long pid = saved.getProjectId() != null ? saved.getProjectId() : fallbackProjectId;
        final CachedJobDslEntry entry = new CachedJobDslEntry(
                saved.getId(),
                pid,
                saved.getVersion(),
                saved.getUpdatedAt(),
                saved.getJobCode(),
                saved.getJobName(),
                saved.getMappingType(),
                saved.getEnabled(),
                dsl,
                extractTargetTablesFromDsl(dsl),
                true);
        runAfterCommitOrNow(new Runnable() {
            @Override
            public void run() {
                if (jobDslCache.size() > 10000) {
                    jobDslCache.clear();
                    projectMemoryCache.clear();
                }
                jobDslCache.put(entry.jobId, entry);
                evictProjectMemoryCache(pid);
            }
        });
    }

    private void putCachedJobDslsAfterCommit(final Long projectId, final List<MigMappingJob> jobs, final List<MappingJobDsl> dsls) {
        if (jobs == null || jobs.isEmpty()) {
            return;
        }
        final List<CachedJobDslEntry> entries = new ArrayList<CachedJobDslEntry>(jobs.size());
        for (int i = 0; i < jobs.size(); i++) {
            MigMappingJob j = jobs.get(i);
            if (j == null || j.getId() == null) continue;
            MappingJobDsl d = (dsls != null && i < dsls.size()) ? dsls.get(i) : null;
            Long pid = j.getProjectId() != null ? j.getProjectId() : projectId;
            entries.add(new CachedJobDslEntry(
                    j.getId(), pid, j.getVersion(), j.getUpdatedAt(),
                    j.getJobCode(), j.getJobName(), j.getMappingType(), j.getEnabled(),
                    d, extractTargetTablesFromDsl(d), true));
        }
        if (entries.isEmpty()) {
            return;
        }
        runAfterCommitOrNow(new Runnable() {
            @Override
            public void run() {
                if (jobDslCache.size() + entries.size() > 10000) {
                    jobDslCache.clear();
                    projectMemoryCache.clear();
                }
                for (CachedJobDslEntry e : entries) {
                    jobDslCache.put(e.jobId, e);
                }
                evictProjectMemoryCache(projectId);
            }
        });
    }

    private void updateCachedJobMetaAfterCommit(final Long jobId, final Long projectId,
                                                final String jobCode, final String jobName,
                                                final String mappingType, final Integer enabled,
                                                final LocalDateTime updatedAt) {
        if (jobId == null) {
            return;
        }
        runAfterCommitOrNow(new Runnable() {
            @Override
            public void run() {
                jobDslCache.computeIfPresent(jobId, (k, old) ->
                        old.withUpdatedMeta(jobCode, jobName, mappingType, enabled, updatedAt));
                evictProjectMemoryCache(projectId);
            }
        });
    }

    private void updateCachedJobsEnabledAfterCommit(final Long projectId, final List<Long> jobIds,
                                                    final int enabled, final LocalDateTime updatedAt) {
        if (jobIds == null || jobIds.isEmpty()) {
            return;
        }
        final List<Long> copy = new ArrayList<Long>(jobIds);
        runAfterCommitOrNow(new Runnable() {
            @Override
            public void run() {
                for (Long jid : copy) {
                    if (jid == null) continue;
                    jobDslCache.computeIfPresent(jid, (k, old) ->
                            old.withUpdatedMeta(null, null, null, Integer.valueOf(enabled), updatedAt));
                }
                evictProjectMemoryCache(projectId);
            }
        });
    }

    private void touchCachedJobsUpdatedAt(final Set<Long> jobIds, final LocalDateTime updatedAt) {
        if (jobIds == null || jobIds.isEmpty()) {
            return;
        }
        for (Long jid : jobIds) {
            if (jid == null) continue;
            jobDslCache.computeIfPresent(jid, (k, old) ->
                    old.withUpdatedMeta(null, null, null, null, updatedAt));
        }
    }

    private void evictCachedJobsAfterCommit(final Long projectId, final List<Long> jobIds) {
        final List<Long> copy = jobIds != null ? new ArrayList<Long>(jobIds) : Collections.<Long>emptyList();
        runAfterCommitOrNow(new Runnable() {
            @Override
            public void run() {
                for (Long jid : copy) {
                    if (jid != null) {
                        jobDslCache.remove(jid);
                    }
                }
                evictProjectMemoryCache(projectId);
            }
        });
    }

    private MaterializedJobSummary computeMaterializedSummary(MappingJobDsl dsl, Integer version) {
        if (dsl == null) {
            return null;
        }
        MappingJobSummaryDto tmp = new MappingJobSummaryDto();
        populateDslSummaryFields(tmp, dsl);
        MaterializedJobSummary s = new MaterializedJobSummary();
        s.setVersion(version);
        s.setSourceSummary(tmp.getSourceSummary());
        s.setTargetTables(tmp.getTargetTables() != null
                ? new ArrayList<String>(tmp.getTargetTables()) : new ArrayList<String>());
        s.setMappedFieldCount(tmp.getMappedFieldCount());
        s.setPendingReviewFieldCount(tmp.getPendingReviewFieldCount());
        s.setRemarkedFieldCount(tmp.getRemarkedFieldCount());
        s.setPreSqlCount(tmp.getPreSqlCount());
        s.setPostSqlCount(tmp.getPostSqlCount());
        s.setConfigStatus(tmp.getConfigStatus());
        s.setWriteModeSummary(tmp.getWriteModeSummary());
        s.setPreCleanModeSummary(tmp.getPreCleanModeSummary());
        s.setIncrementalEnabled(tmp.getIncrementalEnabled());
        return s;
    }

    private String serializeMaterializedSummary(MaterializedJobSummary summary) {
        if (summary == null) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(summary);
        } catch (Exception e) {
            log.debug("Failed to serialize MaterializedJobSummary: {}", e.getMessage());
            return null;
        }
    }

    private static void applyMaterializedSummary(MappingJobSummaryDto dto, MaterializedJobSummary s) {
        if (dto == null || s == null) {
            return;
        }
        dto.setSourceSummary(s.getSourceSummary());
        dto.setTargetTables(s.getTargetTables() != null
                ? new ArrayList<String>(s.getTargetTables()) : new ArrayList<String>());
        dto.setMappedFieldCount(s.getMappedFieldCount());
        dto.setPendingReviewFieldCount(s.getPendingReviewFieldCount());
        dto.setRemarkedFieldCount(s.getRemarkedFieldCount());
        dto.setPreSqlCount(s.getPreSqlCount());
        dto.setPostSqlCount(s.getPostSqlCount());
        dto.setConfigStatus(s.getConfigStatus());
        dto.setWriteModeSummary(s.getWriteModeSummary());
        dto.setPreCleanModeSummary(s.getPreCleanModeSummary());
        dto.setIncrementalEnabled(s.getIncrementalEnabled());
    }

    private void persistSummaryJsonAfterCommit(Long jobId, Integer version, MappingJobDsl dsl) {
        if (jobId == null || dsl == null || !isSummaryColumnAvailable()) {
            return;
        }
        String json = serializeMaterializedSummary(computeMaterializedSummary(dsl, version));
        if (json == null) {
            return;
        }
        final Map<Long, String> single = Collections.singletonMap(jobId, json);
        runAfterCommitOrNow(new Runnable() {
            @Override
            public void run() {
                writeSummaryJsonsJdbc(single);
            }
        });
    }

    private void persistSummaryJsonsAfterCommit(List<MigMappingJob> jobs, List<MappingJobDsl> dsls) {
        if (jobs == null || jobs.isEmpty() || !isSummaryColumnAvailable()) {
            return;
        }
        final Map<Long, String> map = new LinkedHashMap<Long, String>(jobs.size() * 2);
        for (int i = 0; i < jobs.size(); i++) {
            MigMappingJob j = jobs.get(i);
            MappingJobDsl d = (dsls != null && i < dsls.size()) ? dsls.get(i) : null;
            if (j == null || j.getId() == null || d == null) continue;
            String json = serializeMaterializedSummary(computeMaterializedSummary(d, j.getVersion()));
            if (json != null) {
                map.put(j.getId(), json);
            }
        }
        if (map.isEmpty()) {
            return;
        }
        runAfterCommitOrNow(new Runnable() {
            @Override
            public void run() {
                writeSummaryJsonsJdbc(map);
            }
        });
    }

    private void scheduleAsyncSummaryBackfill(final Map<Long, String> backfillJsons) {
        if (backfillJsons == null || backfillJsons.isEmpty() || !isSummaryColumnAvailable()) {
            return;
        }
        final Map<Long, String> copy = new LinkedHashMap<Long, String>(backfillJsons);
        if (sharedIoExecutor != null) {
            try {
                sharedIoExecutor.execute(new Runnable() {
                    @Override
                    public void run() {
                        writeSummaryJsonsJdbc(copy);
                    }
                });
                return;
            } catch (Exception e) {
                log.debug("Submit async summary_json backfill skipped: {}", e.getMessage());
            }
        }
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            writeSummaryJsonsJdbc(copy);
        }
    }

    private void writeSummaryJsonsJdbc(Map<Long, String> summaryJsonByJobId) {
        if (controlDataSource == null || summaryJsonByJobId == null || summaryJsonByJobId.isEmpty()
                || !isSummaryColumnAvailable()) {
            return;
        }
        try (Connection conn = controlDataSource.getConnection()) {
            String tbl = resolveMappingJobTableRef(conn);
            String sql = "UPDATE " + tbl + " SET summary_json = ? WHERE id = ?";
            boolean prevAutoCommit = conn.getAutoCommit();
            boolean batchMode = summaryJsonByJobId.size() > 1;
            if (batchMode && prevAutoCommit) {
                conn.setAutoCommit(false);
            }
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                int count = 0;
                for (Map.Entry<Long, String> e : summaryJsonByJobId.entrySet()) {
                    if (e.getKey() == null) continue;
                    ps.setString(1, e.getValue());
                    ps.setLong(2, e.getKey().longValue());
                    if (batchMode) {
                        ps.addBatch();
                        if (++count % 200 == 0) {
                            ps.executeBatch();
                        }
                    } else {
                        ps.executeUpdate();
                    }
                }
                if (batchMode && count % 200 != 0) {
                    ps.executeBatch();
                }
                if (batchMode && prevAutoCommit) {
                    conn.commit();
                }
            } catch (Exception ex) {
                if (batchMode && prevAutoCommit) {
                    try {
                        conn.rollback();
                    } catch (Exception ignored) {
                    }
                }
                throw ex;
            } finally {
                if (batchMode && prevAutoCommit) {
                    try {
                        conn.setAutoCommit(true);
                    } catch (Exception ignored) {
                    }
                }
            }
        } catch (Exception e) {
            log.debug("Failed to persist summary_json for {} job(s): {}", summaryJsonByJobId.size(), e.getMessage());
        }
    }

    private Map<Long, MaterializedJobSummary> loadMaterializedSummariesJdbc(Long projectId, List<Long> jobIds) {
        Map<Long, MaterializedJobSummary> out = new HashMap<Long, MaterializedJobSummary>();
        if (controlDataSource == null || jobIds == null || jobIds.isEmpty() || !isSummaryColumnAvailable()) {
            return out;
        }
        try (Connection conn = controlDataSource.getConnection()) {
            String tbl = resolveMappingJobTableRef(conn);
            if (projectId != null && jobIds.size() > 200) {
                String sql = "SELECT id, summary_json FROM " + tbl + " WHERE project_id = ? AND deleted = 0";
                try (PreparedStatement ps = conn.prepareStatement(sql)) {
                    ps.setLong(1, projectId.longValue());
                    ps.setFetchSize(500);
                    try (ResultSet rs = ps.executeQuery()) {
                        readMaterializedSummaryRows(rs, out);
                    }
                }
            } else {
                for (int start = 0; start < jobIds.size(); start += 500) {
                    List<Long> chunk = jobIds.subList(start, Math.min(start + 500, jobIds.size()));
                    StringBuilder sql = new StringBuilder("SELECT id, summary_json FROM ")
                            .append(tbl).append(" WHERE id IN (");
                    for (int i = 0; i < chunk.size(); i++) {
                        if (i > 0) sql.append(',');
                        sql.append('?');
                    }
                    sql.append(')');
                    try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
                        for (int i = 0; i < chunk.size(); i++) {
                            ps.setLong(i + 1, chunk.get(i).longValue());
                        }
                        try (ResultSet rs = ps.executeQuery()) {
                            readMaterializedSummaryRows(rs, out);
                        }
                    }
                }
            }
        } catch (Exception e) {
            log.debug("Lightweight summary_json JDBC load failed, falling back to DSL cache: {}", e.getMessage());
        }
        return out;
    }

    private void readMaterializedSummaryRows(ResultSet rs, Map<Long, MaterializedJobSummary> out) throws SQLException {
        while (rs.next()) {
            long id = rs.getLong(1);
            if (rs.wasNull()) continue;
            String raw = readClobOrString(rs, 2);
            if (isBlank(raw)) continue;
            try {
                MaterializedJobSummary ms = objectMapper.readValue(raw, MaterializedJobSummary.class);
                if (ms != null) {
                    out.put(Long.valueOf(id), ms);
                }
            } catch (Exception ignored) {
            }
        }
    }

    private static String readClobOrString(ResultSet rs, int colIndex) throws SQLException {
        Object val = rs.getObject(colIndex);
        if (val == null) {
            return null;
        }
        if (val instanceof String) {
            return (String) val;
        }
        if (val instanceof Clob) {
            Clob clob = (Clob) val;
            long len = clob.length();
            return len == 0L ? "" : clob.getSubString(1L, (int) Math.min(len, Integer.MAX_VALUE));
        }
        return rs.getString(colIndex);
    }

    /**
     * 任务级精细解析缓存：先以极轻标量查询获取 (id, project_id, job_code, job_name, mapping_type, enabled, version, updated_at)，
     * 仅对缓存缺失或 version/updatedAt 变化的少数任务批量加载 dsl_json 并更新缓存，彻底避免修改 1 个任务触发全项目 CLOB 重读。
     */
    public List<ParsedJobSnapshot> listParsedJobsCached(Long projectId) {
        if (projectId == null) {
            return Collections.emptyList();
        }
        List<MigMappingJob> scalarRows = jobMapper.selectList(
                new LambdaQueryWrapper<MigMappingJob>()
                        .select(MigMappingJob::getId,
                                MigMappingJob::getProjectId,
                                MigMappingJob::getJobCode,
                                MigMappingJob::getJobName,
                                MigMappingJob::getMappingType,
                                MigMappingJob::getEnabled,
                                MigMappingJob::getVersion,
                                MigMappingJob::getUpdatedAt)
                        .eq(MigMappingJob::getProjectId, projectId)
                        .orderByAsc(MigMappingJob::getId));
        if (scalarRows == null || scalarRows.isEmpty()) {
            return Collections.emptyList();
        }

        List<Long> missingJobIds = new ArrayList<Long>();
        Map<Long, CachedJobDslEntry> hitMap = new HashMap<Long, CachedJobDslEntry>(scalarRows.size() * 2);
        for (MigMappingJob row : scalarRows) {
            if (row == null || row.getId() == null) continue;
            CachedJobDslEntry entry = jobDslCache.get(row.getId());
            if (entry != null && isCachedEntryValid(entry, row)) {
                if (entry.dslMatchesVersionOnly
                        || !Objects.equals(entry.updatedAt, row.getUpdatedAt())
                        || !Objects.equals(entry.jobCode, row.getJobCode())
                        || !Objects.equals(entry.jobName, row.getJobName())
                        || !Objects.equals(entry.mappingType, row.getMappingType())
                        || !Objects.equals(entry.enabled, row.getEnabled())) {
                    entry = entry.withAlignedRowMeta(row);
                    jobDslCache.put(row.getId(), entry);
                }
                hitMap.put(row.getId(), entry);
            } else {
                missingJobIds.add(row.getId());
            }
        }

        if (!missingJobIds.isEmpty()) {
            Map<Long, MigMappingJob> rowById = new HashMap<Long, MigMappingJob>(scalarRows.size() * 2);
            for (MigMappingJob row : scalarRows) {
                if (row != null && row.getId() != null) {
                    rowById.put(row.getId(), row);
                }
            }
            Map<Long, String> loadedDslJson = new HashMap<Long, String>(missingJobIds.size() * 2);
            for (int start = 0; start < missingJobIds.size(); start += 500) {
                List<Long> chunk = missingJobIds.subList(start, Math.min(start + 500, missingJobIds.size()));
                List<MigMappingJob> dslRows = jobMapper.selectList(
                        new LambdaQueryWrapper<MigMappingJob>()
                                .select(MigMappingJob::getId, MigMappingJob::getDslJson)
                                .in(MigMappingJob::getId, chunk));
                if (dslRows != null) {
                    for (MigMappingJob dr : dslRows) {
                        if (dr != null && dr.getId() != null) {
                            loadedDslJson.put(dr.getId(), dr.getDslJson());
                        }
                    }
                }
            }
            if (jobDslCache.size() + missingJobIds.size() > 10000) {
                jobDslCache.clear();
                projectMemoryCache.clear();
            }
            for (Long missingId : missingJobIds) {
                MigMappingJob metaRow = rowById.get(missingId);
                if (metaRow == null) continue;
                String dslJson = loadedDslJson.get(missingId);
                MappingJobDsl dsl = null;
                if (!isBlank(dslJson)) {
                    try {
                        dsl = objectMapper.readValue(dslJson, MappingJobDsl.class);
                    } catch (Exception ignored) {
                    }
                }
                CachedJobDslEntry fresh = new CachedJobDslEntry(
                        metaRow.getId(),
                        metaRow.getProjectId() != null ? metaRow.getProjectId() : projectId,
                        metaRow.getVersion(),
                        metaRow.getUpdatedAt(),
                        metaRow.getJobCode(),
                        metaRow.getJobName(),
                        metaRow.getMappingType(),
                        metaRow.getEnabled(),
                        dsl,
                        extractTargetTablesFromDsl(dsl),
                        false);
                jobDslCache.put(missingId, fresh);
                hitMap.put(missingId, fresh);
            }
        }

        List<ParsedJobSnapshot> out = new ArrayList<ParsedJobSnapshot>(scalarRows.size());
        for (MigMappingJob row : scalarRows) {
            if (row == null || row.getId() == null) continue;
            CachedJobDslEntry e = hitMap.get(row.getId());
            if (e != null) {
                out.add(e.toSnapshot());
            }
        }
        return Collections.unmodifiableList(out);
    }

    @Value("${migrator.max-snapshots-per-job:10}")
    private int maxSnapshotsPerJob = 10;

    public MappingJobService(MigMappingJobMapper jobMapper, MigMappingSnapshotMapper snapshotMapper,
                             ProjectService projectService, DatasourceService datasourceService,
                             MetadataService metadataService,
                             DictService dictService, BatchOrchestrator orchestrator,
                             DryRunExecutor dryRunExecutor, SourceDataProfiler sourceDataProfiler,
                             MigExecJobRunMapper jobRunMapper, MigDirtyRecordMapper dirtyRecordMapper,
                             ObjectMapper objectMapper,
                             SqlSessionFactory sqlSessionFactory) {
        this.jobMapper = jobMapper;
        this.snapshotMapper = snapshotMapper;
        this.projectService = projectService;
        this.datasourceService = datasourceService;
        this.metadataService = metadataService;
        this.dictService = dictService;
        this.orchestrator = orchestrator;
        this.dryRunExecutor = dryRunExecutor;
        this.sourceDataProfiler = sourceDataProfiler;
        this.jobRunMapper = jobRunMapper;
        this.dirtyRecordMapper = dirtyRecordMapper;
        this.objectMapper = objectMapper;
        this.sqlSessionFactory = sqlSessionFactory;
    }

    /** Full job rows including dsl_json (for internal execution / template export / batch preview). */
    public List<MigMappingJob> listByProject(Long projectId) {
        return jobMapper.selectList(
                new LambdaQueryWrapper<MigMappingJob>()
                        .eq(MigMappingJob::getProjectId, projectId)
                        .orderByAsc(MigMappingJob::getId));
    }

    /** Full job rows including dsl_json AND enriched summary/review counts (for includeDsl=true API). */
    public List<MigMappingJob> listFullEnrichedByProject(Long projectId) {
        List<MigMappingJob> raw = listByProject(projectId);
        return enrichJobSummaries(projectId, raw);
    }

    /** Lightweight projection excluding heavy dsl_json CLOB/TEXT column, enriched with cached DSL & latest-run summaries. */
    public List<MigMappingJob> listSummaryByProject(Long projectId) {
        List<MigMappingJob> raw = jobMapper.selectList(
                lightweightJobQuery(projectId).orderByAsc(MigMappingJob::getId));
        return enrichJobSummaries(projectId, raw);
    }

    /**
     * Ultra-lightweight projection for lineage / cache fingerprint validation.
     * Only selects scalar columns (id, job_code, enabled, version, updated_at),
     * avoiding dsl_json CLOB loading, enrichJobSummaries, latest-run queries, and DSL deserialization.
     */
    public List<MigMappingJob> listJobFingerprintRows(Long projectId) {
        return jobMapper.selectList(
                new LambdaQueryWrapper<MigMappingJob>()
                        .select(MigMappingJob::getId,
                                MigMappingJob::getJobCode,
                                MigMappingJob::getEnabled,
                                MigMappingJob::getVersion,
                                MigMappingJob::getUpdatedAt)
                        .eq(MigMappingJob::getProjectId, projectId)
                        .orderByAsc(MigMappingJob::getId));
    }

    /**
     * Ultra-lightweight projection for DAG cycle detection (topologicalSort).
     * Only selects (id, job_code, depends_on_json), avoiding dsl_json CLOB loading,
     * DSL deserialization, and exec_job_run queries.
     */
    public List<MigMappingJob> listJobDagNodes(Long projectId) {
        return jobMapper.selectList(
                new LambdaQueryWrapper<MigMappingJob>()
                        .select(MigMappingJob::getId,
                                MigMappingJob::getJobCode,
                                MigMappingJob::getDependsOnJson)
                        .eq(MigMappingJob::getProjectId, projectId)
                        .orderByAsc(MigMappingJob::getId));
    }

    /** Enriches lightweight MigMappingJob rows into MappingJobSummaryDto using materialized summary_json (0 CLOB reads) or job-level DSL cache fallback + single grouped latest-run query. */
    private List<MigMappingJob> enrichJobSummaries(Long projectId, List<MigMappingJob> rawJobs) {
        if (rawJobs == null || rawJobs.isEmpty()) {
            return rawJobs != null ? rawJobs : new ArrayList<MigMappingJob>();
        }
        List<Long> jobIds = new ArrayList<Long>(rawJobs.size());
        for (MigMappingJob j : rawJobs) {
            if (j != null && j.getId() != null) {
                jobIds.add(j.getId());
            }
        }
        Map<Long, MigExecJobRun> latestRuns = loadLatestJobRunSummaries(jobIds);

        if (isSummaryColumnAvailable()) {
            Map<Long, MaterializedJobSummary> matSummaries = loadMaterializedSummariesJdbc(projectId, jobIds);
            List<MigMappingJob> missingJobs = new ArrayList<MigMappingJob>();
            for (MigMappingJob j : rawJobs) {
                if (j == null || j.getId() == null) continue;
                MaterializedJobSummary ms = matSummaries.get(j.getId());
                if (ms == null || (ms.getVersion() != null && j.getVersion() != null
                        && !ms.getVersion().equals(j.getVersion()))) {
                    missingJobs.add(j);
                }
            }

            Map<Long, MappingJobDsl> fallbackDsls = new HashMap<Long, MappingJobDsl>();
            Map<Long, String> backfillJsons = new LinkedHashMap<Long, String>();
            if (!missingJobs.isEmpty()) {
                List<Long> needDbDslIds = new ArrayList<Long>();
                for (MigMappingJob j : missingJobs) {
                    if (!isBlank(j.getDslJson())) {
                        try {
                            MappingJobDsl parsed = objectMapper.readValue(j.getDslJson(), MappingJobDsl.class);
                            if (parsed != null) {
                                fallbackDsls.put(j.getId(), parsed);
                                continue;
                            }
                        } catch (Exception ignored) {
                        }
                    }
                    CachedJobDslEntry cached = jobDslCache.get(j.getId());
                    if (cached != null && cached.dsl != null && isCachedEntryValid(cached, j)) {
                        fallbackDsls.put(j.getId(), cached.dsl);
                    } else {
                        needDbDslIds.add(j.getId());
                    }
                }
                if (!needDbDslIds.isEmpty()) {
                    for (int start = 0; start < needDbDslIds.size(); start += 500) {
                        List<Long> chunk = needDbDslIds.subList(start, Math.min(start + 500, needDbDslIds.size()));
                        List<MigMappingJob> dslRows = jobMapper.selectList(
                                new LambdaQueryWrapper<MigMappingJob>()
                                        .select(MigMappingJob::getId, MigMappingJob::getDslJson)
                                        .in(MigMappingJob::getId, chunk));
                        if (dslRows != null) {
                            for (MigMappingJob dr : dslRows) {
                                if (dr == null || dr.getId() == null || isBlank(dr.getDslJson())) continue;
                                try {
                                    MappingJobDsl parsed = objectMapper.readValue(dr.getDslJson(), MappingJobDsl.class);
                                    if (parsed != null) {
                                        fallbackDsls.put(dr.getId(), parsed);
                                    }
                                } catch (Exception ignored) {
                                }
                            }
                        }
                    }
                }
                for (MigMappingJob j : missingJobs) {
                    MappingJobDsl dsl = fallbackDsls.get(j.getId());
                    if (dsl != null) {
                        MaterializedJobSummary computed = computeMaterializedSummary(dsl, j.getVersion());
                        if (computed != null) {
                            matSummaries.put(j.getId(), computed);
                            String json = serializeMaterializedSummary(computed);
                            if (json != null) {
                                backfillJsons.put(j.getId(), json);
                            }
                        }
                    }
                }
                if (!backfillJsons.isEmpty()) {
                    scheduleAsyncSummaryBackfill(backfillJsons);
                }
            }

            List<MigMappingJob> enriched = new ArrayList<MigMappingJob>(rawJobs.size());
            for (MigMappingJob j : rawJobs) {
                if (j == null) continue;
                MappingJobSummaryDto dto = MappingJobSummaryDto.from(j);
                MaterializedJobSummary ms = matSummaries.get(j.getId());
                if (ms != null) {
                    applyMaterializedSummary(dto, ms);
                } else {
                    MappingJobDsl dsl = fallbackDsls.get(j.getId());
                    if (dsl != null) {
                        populateDslSummaryFields(dto, dsl);
                    }
                }
                MigExecJobRun lr = latestRuns.get(j.getId());
                if (lr != null) {
                    dto.setLastRunStatus(lr.getStatus());
                    dto.setLastWriteRows(lr.getWriteRows());
                }
                enriched.add(dto);
            }
            return enriched;
        }

        // Legacy fallback when V9 summary_json column is not yet available
        Map<Long, MappingJobDsl> dslByJobId = new HashMap<Long, MappingJobDsl>();
        if (projectId != null) {
            try {
                List<ParsedJobSnapshot> snapshots = listParsedJobsCached(projectId);
                for (ParsedJobSnapshot pj : snapshots) {
                    if (pj.getId() != null && pj.getDsl() != null) {
                        dslByJobId.put(pj.getId(), pj.getDsl());
                    }
                }
            } catch (Exception ignored) {
            }
        }

        List<MigMappingJob> enriched = new ArrayList<MigMappingJob>(rawJobs.size());
        for (MigMappingJob j : rawJobs) {
            if (j == null) continue;
            MappingJobSummaryDto dto = MappingJobSummaryDto.from(j);
            MappingJobDsl dsl = dslByJobId.get(j.getId());
            if (dsl == null && !isBlank(j.getDslJson())) {
                try {
                    dsl = objectMapper.readValue(j.getDslJson(), MappingJobDsl.class);
                } catch (Exception ignored) {
                }
            }
            if (dsl != null) {
                populateDslSummaryFields(dto, dsl);
            }
            MigExecJobRun lr = latestRuns.get(j.getId());
            if (lr != null) {
                dto.setLastRunStatus(lr.getStatus());
                dto.setLastWriteRows(lr.getWriteRows());
            }
            enriched.add(dto);
        }
        return enriched;
    }

    void populateDslSummaryFields(MappingJobSummaryDto dto, MappingJobDsl dsl) {
        if (dsl.getSource() != null) {
            MappingJobDsl.SourceSpec src = dsl.getSource();
            String mode = !isBlank(src.getMode()) ? src.getMode().trim().toUpperCase() : "SINGLE";
            if ("CUSTOM_SQL".equals(mode)) {
                dto.setSourceSummary("自定义 SQL");
            } else if ("UNION".equals(mode)) {
                List<MappingJobDsl.UnionSourceSpec> us = src.getUnionSources();
                int cnt = us != null ? us.size() : 0;
                if (cnt == 1 && !isBlank(us.get(0).getTable())) {
                    dto.setSourceSummary(us.get(0).getTable().trim());
                } else if (cnt == 2 && !isBlank(us.get(0).getTable()) && !isBlank(us.get(1).getTable())) {
                    dto.setSourceSummary(us.get(0).getTable().trim() + " ∪ " + us.get(1).getTable().trim());
                } else {
                    dto.setSourceSummary("UNION (" + cnt + " 表)");
                }
            } else if ("JOIN".equals(mode)) {
                String baseTbl = (src.getBaseTable() != null && !isBlank(src.getBaseTable().getTable()))
                        ? src.getBaseTable().getTable().trim() : "";
                int joinCnt = src.getJoins() != null ? src.getJoins().size() : 0;
                if (joinCnt == 1 && !isBlank(src.getJoins().get(0).getTable())) {
                    dto.setSourceSummary(baseTbl + " ⋈ " + src.getJoins().get(0).getTable().trim());
                } else {
                    dto.setSourceSummary(baseTbl + (joinCnt > 0 ? (" JOIN +" + joinCnt) : ""));
                }
            } else {
                String baseTbl = (src.getBaseTable() != null && !isBlank(src.getBaseTable().getTable()))
                        ? src.getBaseTable().getTable().trim() : "";
                dto.setSourceSummary(baseTbl);
            }
            boolean incOn = src.getIncremental() != null && src.getIncremental().isEnabled()
                    && !isBlank(src.getIncremental().getWatermarkColumn());
            dto.setIncrementalEnabled(Boolean.valueOf(incOn));
        } else {
            dto.setIncrementalEnabled(Boolean.FALSE);
        }

        List<String> targetTables = new ArrayList<String>();
        Set<String> targetSeen = new LinkedHashSet<String>();
        Set<String> writeModes = new LinkedHashSet<String>();
        boolean anyTruncate = false;
        int mappedFieldCount = 0;
        int pendingReviewFieldCount = 0;
        int remarkedFieldCount = 0;
        int preSqlCount = 0;
        int postSqlCount = 0;
        boolean anyBlankTarget = false;
        boolean anyEmptyFields = false;
        if (dsl.getTargets() == null || dsl.getTargets().isEmpty()) {
            anyBlankTarget = true;
        } else {
            for (MappingJobDsl.TargetTableSpec ts : dsl.getTargets()) {
                if (ts == null) {
                    anyBlankTarget = true;
                    continue;
                }
                if (isBlank(ts.getTable())) {
                    anyBlankTarget = true;
                } else if (targetSeen.add(ts.getTable().trim())) {
                    targetTables.add(ts.getTable().trim());
                }
                List<MappingJobDsl.FieldMappingSpec> fms = ts.getFieldMappings();
                int validFmSize = MappingJobDsl.effectiveFieldMappings(ts).size();
                mappedFieldCount += validFmSize;
                if (validFmSize == 0) {
                    anyEmptyFields = true;
                }
                if (fms != null && !fms.isEmpty()) {
                    for (MappingJobDsl.FieldMappingSpec fm : fms) {
                        if (fm == null) continue;
                        String normStatus = normalizeFieldReviewStatus(fm.getReviewStatus());
                        if ("PENDING".equals(normStatus) || "AI_DRAFT".equals(normStatus)) {
                            pendingReviewFieldCount++;
                        }
                        if (!isBlank(fm.getRemark())) {
                            remarkedFieldCount++;
                        }
                    }
                }
                if (ts.getWriteStrategy() != null) {
                    if (!isBlank(ts.getWriteStrategy().getWriteMode())) {
                        writeModes.add(ts.getWriteStrategy().getWriteMode().trim().toUpperCase());
                    }
                    if ("TRUNCATE".equalsIgnoreCase(ts.getWriteStrategy().getPreCleanMode())) {
                        anyTruncate = true;
                    }
                }
                if (ts.getPostSqls() != null) {
                    for (MappingJobDsl.PostSqlSpec ps : ts.getPostSqls()) {
                        if (ps != null && ps.isEnabled()) {
                            if ("PRE".equals(MappingJobDsl.normalizePostSqlPhase(ps.getPhase()))) {
                                preSqlCount++;
                            } else {
                                postSqlCount++;
                            }
                        }
                    }
                }
            }
        }
        dto.setTargetTables(targetTables);
        dto.setMappedFieldCount(Integer.valueOf(mappedFieldCount));
        dto.setPendingReviewFieldCount(Integer.valueOf(pendingReviewFieldCount));
        dto.setRemarkedFieldCount(Integer.valueOf(remarkedFieldCount));
        dto.setPreSqlCount(preSqlCount);
        dto.setPostSqlCount(postSqlCount);
        if (anyBlankTarget) {
            dto.setConfigStatus("NEED_TARGET");
        } else if (anyEmptyFields || mappedFieldCount == 0) {
            dto.setConfigStatus("NEED_FIELDS");
        } else {
            dto.setConfigStatus("READY");
        }
        if (writeModes.size() == 1) {
            dto.setWriteModeSummary(writeModes.iterator().next());
        } else if (writeModes.size() > 1) {
            dto.setWriteModeSummary("MIXED");
        } else {
            dto.setWriteModeSummary("AUTO");
        }
        dto.setPreCleanModeSummary(anyTruncate ? "TRUNCATE" : "NONE");
    }

    private Map<Long, MigExecJobRun> loadLatestJobRunSummaries(List<Long> jobIds) {
        Map<Long, MigExecJobRun> latest = new HashMap<Long, MigExecJobRun>();
        if (jobIds == null || jobIds.isEmpty()) {
            return latest;
        }
        try {
            List<Long> latestRunIds = new ArrayList<Long>();
            for (int start = 0; start < jobIds.size(); start += 500) {
                List<Long> chunk = jobIds.subList(start, Math.min(start + 500, jobIds.size()));
                List<MigExecJobRun> maxRows = jobRunMapper.selectList(
                        new QueryWrapper<MigExecJobRun>()
                                .select("MAX(id) AS id")
                                .in("job_id", chunk)
                                .groupBy("job_id"));
                if (maxRows != null) {
                    for (MigExecJobRun row : maxRows) {
                        if (row != null && row.getId() != null) {
                            latestRunIds.add(row.getId());
                        }
                    }
                }
            }
            for (int start = 0; start < latestRunIds.size(); start += 500) {
                List<Long> chunk = latestRunIds.subList(start, Math.min(start + 500, latestRunIds.size()));
                List<MigExecJobRun> runs = jobRunMapper.selectList(
                        new LambdaQueryWrapper<MigExecJobRun>()
                                .select(MigExecJobRun::getId, MigExecJobRun::getJobId,
                                        MigExecJobRun::getStatus, MigExecJobRun::getWriteRows)
                                .in(MigExecJobRun::getId, chunk));
                if (runs != null) {
                    for (MigExecJobRun r : runs) {
                        if (r != null && r.getJobId() != null) {
                            latest.put(r.getJobId(), r);
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return latest;
    }

    /** Lightweight pagination excluding heavy dsl_json CLOB/TEXT column, with case- and separator-insensitive fuzzy search. */
    public JobPageResult pageByProject(Long projectId, String keyword, String mappingType,
                                       Integer enabled, int page, int pageSize) {
        int safePage = Math.min(100000, Math.max(1, page));
        int safeSize = Math.min(100, Math.max(1, pageSize));
        String kw = keyword != null ? keyword.trim() : "";

        LambdaQueryWrapper<MigMappingJob> qw = lightweightJobQuery(projectId);
        if (mappingType != null && !mappingType.trim().isEmpty()) {
            qw.eq(MigMappingJob::getMappingType, mappingType.trim().toUpperCase());
        }
        if (enabled != null) {
            qw.eq(MigMappingJob::getEnabled, enabled);
        }
        qw.orderByDesc(MigMappingJob::getCreatedAt).orderByDesc(MigMappingJob::getId);

        List<MigMappingJob> records;
        long total;
        if (kw.isEmpty()) {
            Page<MigMappingJob> p = jobMapper.selectPage(new Page<MigMappingJob>(safePage, safeSize), qw);
            records = p.getRecords();
            total = p.getTotal();
        } else {
            // Lightweight projection for fuzzy keyword matching (avoids transferring ui_layout_json / depends_on_json CLOBs for all rows)
            LambdaQueryWrapper<MigMappingJob> scanQw = new LambdaQueryWrapper<MigMappingJob>()
                    .select(MigMappingJob::getId, MigMappingJob::getJobCode, MigMappingJob::getJobName,
                            MigMappingJob::getMappingType, MigMappingJob::getEnabled, MigMappingJob::getCreatedAt)
                    .eq(MigMappingJob::getProjectId, projectId);
            if (mappingType != null && !mappingType.trim().isEmpty()) {
                scanQw.eq(MigMappingJob::getMappingType, mappingType.trim().toUpperCase());
            }
            if (enabled != null) {
                scanQw.eq(MigMappingJob::getEnabled, enabled);
            }
            scanQw.orderByDesc(MigMappingJob::getCreatedAt).orderByDesc(MigMappingJob::getId);
            List<MigMappingJob> candidates = jobMapper.selectList(scanQw);
            List<Long> matchedIds = new ArrayList<Long>();
            for (MigMappingJob j : candidates) {
                if (matchesFuzzyKeyword(j, kw)) {
                    matchedIds.add(j.getId());
                }
            }
            total = matchedIds.size();
            long fromIdxLong = (long) (safePage - 1) * safeSize;
            if (fromIdxLong < 0L || fromIdxLong >= matchedIds.size()) {
                records = new ArrayList<MigMappingJob>();
            } else {
                int fromIdx = (int) fromIdxLong;
                int toIdx = (int) Math.min((long) matchedIds.size(), fromIdxLong + safeSize);
                List<Long> pageIds = matchedIds.subList(fromIdx, toIdx);
                List<MigMappingJob> fetched = jobMapper.selectList(
                        lightweightJobQuery(projectId).in(MigMappingJob::getId, pageIds));
                Map<Long, MigMappingJob> byId = new HashMap<Long, MigMappingJob>(fetched.size() * 2);
                for (MigMappingJob f : fetched) {
                    byId.put(f.getId(), f);
                }
                records = new ArrayList<MigMappingJob>(pageIds.size());
                for (Long pid : pageIds) {
                    MigMappingJob hit = byId.get(pid);
                    if (hit != null) {
                        records.add(hit);
                    }
                }
            }
        }

        boolean hasFilter = !kw.isEmpty()
                || (mappingType != null && !mappingType.trim().isEmpty())
                || enabled != null;
        long totalAll = 0L;
        long enabledAll = 0L;
        if (hasFilter || total > 0) {
            // Single GROUP BY query replaces 2 separate COUNT(*) round-trips
            List<Map<String, Object>> statRows = jobMapper.selectMaps(
                    new QueryWrapper<MigMappingJob>()
                            .select("enabled, COUNT(*) AS cnt")
                            .eq("project_id", projectId)
                            .groupBy("enabled"));
            if (statRows != null) {
                for (Map<String, Object> row : statRows) {
                    if (row == null) continue;
                    Object enObj = getMapValueIgnoreCase(row, "enabled");
                    Object cntObj = getMapValueIgnoreCase(row, "cnt");
                    long cnt = cntObj instanceof Number ? ((Number) cntObj).longValue() : 0L;
                    totalAll += cnt;
                    if ((enObj instanceof Number && ((Number) enObj).intValue() == 1)
                            || Boolean.TRUE.equals(enObj)) {
                        enabledAll += cnt;
                    }
                }
            }
        }

        JobPageResult res = new JobPageResult();
        res.setRecords(enrichJobSummaries(projectId, records));
        res.setTotal(total);
        res.setPage(safePage);
        res.setPageSize(safeSize);
        res.setTotalAll(totalAll);
        res.setEnabledAll(enabledAll);
        return res;
    }

    private static boolean matchesFuzzyKeyword(MigMappingJob job, String rawQuery) {
        if (rawQuery == null || rawQuery.trim().isEmpty()) {
            return true;
        }
        String q = rawQuery.trim().toLowerCase();
        String nameLower = job.getJobName() != null ? job.getJobName().toLowerCase() : "";
        String codeLower = job.getJobCode() != null ? job.getJobCode().toLowerCase() : "";
        String nameCompact = FUZZY_SEP_PATTERN.matcher(nameLower).replaceAll("");
        String codeCompact = FUZZY_SEP_PATTERN.matcher(codeLower).replaceAll("");

        if (matchFuzzyToken(nameLower, nameCompact, codeLower, codeCompact, q)) {
            return true;
        }
        String[] tokens = q.split("\\s+");
        if (tokens.length > 1) {
            for (String tok : tokens) {
                if (!tok.isEmpty() && !matchFuzzyToken(nameLower, nameCompact, codeLower, codeCompact, tok)) {
                    return false;
                }
            }
            return true;
        }
        return false;
    }

    private static boolean matchFuzzyToken(String nameLower, String nameCompact,
                                           String codeLower, String codeCompact, String token) {
        if (nameLower.contains(token) || codeLower.contains(token)) {
            return true;
        }
        String compactTok = FUZZY_SEP_PATTERN.matcher(token).replaceAll("");
        return !compactTok.isEmpty()
                && (nameCompact.contains(compactTok) || codeCompact.contains(compactTok));
    }

    private static Object getMapValueIgnoreCase(Map<String, Object> row, String key) {
        if (row.containsKey(key)) {
            return row.get(key);
        }
        for (Map.Entry<String, Object> entry : row.entrySet()) {
            if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(key)) {
                return entry.getValue();
            }
        }
        return null;
    }

    /** Cached lookup for enabled idMappingOutput domains (uses job-level parsed DSL cache instead of CLOB LIKE scan). */
    public List<String> listIdMappingDomains(Long projectId) {
        List<ParsedJobSnapshot> snapshots = listParsedJobsCached(projectId);
        Set<String> domains = new LinkedHashSet<String>();
        for (ParsedJobSnapshot row : snapshots) {
            MappingJobDsl dsl = row.getDsl();
            if (dsl != null && dsl.getIdMappingOutput() != null && dsl.getIdMappingOutput().isEnabled()
                    && !isBlank(dsl.getIdMappingOutput().getDomain())) {
                domains.add(dsl.getIdMappingOutput().getDomain().trim());
            }
        }
        return new ArrayList<String>(domains);
    }

    /**
     * Lists all jobs in a project as potential parent-table ID-mapping providers for the Smart Source Picker.
     * Uses the job-level cached parsed DSLs (zero extra CLOB round-trips).
     */
    public List<IdMapProviderDto> listIdMapProviders(Long projectId) {
        List<ParsedJobSnapshot> snapshots = listParsedJobsCached(projectId);
        List<IdMapProviderDto> list = new ArrayList<IdMapProviderDto>(snapshots.size());
        for (ParsedJobSnapshot row : snapshots) {
            if (row.getDsl() == null) continue;
            list.add(buildIdMapProviderDto(row.getId(), row.getJobCode(), row.getJobName(), row.getEnabled(), row.getDsl()));
        }
        return list;
    }

    /**
     * One-click helper triggered from a child job's Smart Source Picker:
     * safely hoists the parent job's PK generator into a managed $ctx variable (if needed),
     * enables idMappingOutput, saves a snapshot with a clear Chinese change note, and returns the updated provider.
     */
    public IdMapProviderDto enableJobIdMapping(Long jobId, EnableIdMappingReq req) {
        if (jobId == null) {
            throw new BizException(ErrorCode.INVALID_PARAM, "jobId 不能为空");
        }
        synchronized (getJobWriteLock(jobId)) {
            final Long[] projectIdToEvict = new Long[1];
            IdMapProviderDto result = executeInTx(() -> doEnableJobIdMappingInTx(jobId, req, projectIdToEvict));
            if (result != null && result.isModified()) {
                invalidateOverviewCache();
            }
            return result;
        }
    }

    private IdMapProviderDto doEnableJobIdMappingInTx(Long jobId, EnableIdMappingReq req, Long[] projectIdToEvict) {
        MigMappingJob job = getById(jobId);
        if (req != null && req.getProjectId() != null && !Objects.equals(job.getProjectId(), req.getProjectId())) {
            throw new BizException(ErrorCode.INVALID_PARAM, "映射任务不属于当前项目，禁止跨项目修改主键对照配置");
        }
        int currentVersion = job.getVersion() != null ? job.getVersion().intValue() : 1;
        if (req != null && req.getExpectedVersion() != null && req.getExpectedVersion().intValue() != currentVersion) {
            throw new BizException(ErrorCode.INVALID_PARAM,
                    "主表任务「" + job.getJobName() + "」已被其他操作更新（当前版本 v" + currentVersion + "），请刷新后重试");
        }
        if (isBlank(job.getDslJson())) {
            throw new BizException(ErrorCode.INVALID_PARAM, "主表任务「" + job.getJobName() + "」尚未保存映射配置，请先在主表中完成基础配置");
        }
        MappingJobDsl dsl;
        try {
            dsl = objectMapper.readValue(job.getDslJson(), MappingJobDsl.class);
        } catch (Exception e) {
            throw new BizException(ErrorCode.INVALID_PARAM, "解析主表任务 DSL 失败: " + e.getMessage());
        }
        if (dsl == null || dsl.getTargets() == null || dsl.getTargets().isEmpty()) {
            throw new BizException(ErrorCode.INVALID_PARAM, "主表任务「" + job.getJobName() + "」尚未配置目标表");
        }

        // Defend against null elements inside dsl.getTargets()
        MappingJobDsl.TargetTableSpec firstValidTarget = null;
        int validTargetCount = 0;
        for (MappingJobDsl.TargetTableSpec ts : dsl.getTargets()) {
            if (ts != null && !isBlank(ts.getTable())) {
                if (firstValidTarget == null) {
                    firstValidTarget = ts;
                }
                validTargetCount++;
            }
        }
        if (firstValidTarget == null) {
            throw new BizException(ErrorCode.INVALID_PARAM, "主表任务「" + job.getJobName() + "」尚未配置目标表");
        }

        // Validate explicit req.domain format early (whitelist against quote/injection)
        String requestedDomain = (req != null && !isBlank(req.getDomain())) ? req.getDomain().trim() : null;
        if (requestedDomain != null && !ID_MAP_DOMAIN_PATTERN.matcher(requestedDomain).matches()) {
            throw new BizException(ErrorCode.INVALID_PARAM,
                    "主键对照分组名「" + requestedDomain + "」格式不合法，仅允许 1-80 位字母、数字、下划线、点或短横线");
        }

        // Strict target table matching: never silently fall back to targets.get(0) when explicit req.targetTable misses
        boolean explicitTargetRequested = req != null && !isBlank(req.getTargetTable());
        MappingJobDsl.TargetTableSpec primaryTarget = firstValidTarget;
        if (explicitTargetRequested) {
            String wantedTable = req.getTargetTable().trim();
            MappingJobDsl.TargetTableSpec matched = null;
            for (MappingJobDsl.TargetTableSpec ts : dsl.getTargets()) {
                if (ts != null && ts.getTable() != null && ts.getTable().trim().equalsIgnoreCase(wantedTable)) {
                    matched = ts;
                    break;
                }
            }
            if (matched == null) {
                throw new BizException(ErrorCode.INVALID_PARAM,
                        "主表任务「" + job.getJobName() + "」中未找到目标表「" + wantedTable + "」");
            }
            primaryTarget = matched;
        }

        MappingJobDsl.IdMappingOutputSpec existingOut = dsl.getIdMappingOutput();
        boolean wasEnabled = existingOut != null && existingOut.isEnabled();
        boolean alreadyEnabledComplete = wasEnabled
                && !isBlank(existingOut.getDomain())
                && !isBlank(existingOut.getOldKeyExpr())
                && !isBlank(existingOut.getNewKeyExpr());

        // Idempotent fast-path: if already enabled with complete config and caller requests no parameter change,
        // return current DTO immediately without bumping version, creating redundant snapshot/audit, or overwriting custom config.
        if (alreadyEnabledComplete) {
            boolean domainDiff = requestedDomain != null
                    && !requestedDomain.equals(existingOut.getDomain().trim());
            boolean oldKeyDiff;
            if (req != null && !isBlank(req.getOldKeyExpr())) {
                String desiredOld = req.getOldKeyExpr().trim();
                if (Boolean.TRUE.equals(req.getTrimOldKey())
                        && !desiredOld.toLowerCase(Locale.ROOT).startsWith("trim(")) {
                    desiredOld = "trim(" + desiredOld + ")";
                }
                oldKeyDiff = !desiredOld.equals(existingOut.getOldKeyExpr().trim());
            } else if (req != null && Boolean.TRUE.equals(req.getTrimOldKey())) {
                oldKeyDiff = !existingOut.getOldKeyExpr().trim().toLowerCase(Locale.ROOT).startsWith("trim(");
            } else {
                oldKeyDiff = false;
            }
            boolean targetDiff = false;
            if (explicitTargetRequested && validTargetCount > 1) {
                MappingJobDsl.FieldMappingSpec targetPk = locatePrimaryPkField(primaryTarget, dsl.getContextVars());
                String existingNew = existingOut.getNewKeyExpr().trim();
                targetDiff = !fieldMatchesNewKeyExpr(targetPk, existingNew);
            }
            if (!domainDiff && !oldKeyDiff && !targetDiff) {
                MappingJobDsl.TargetTableSpec dtoTarget = explicitTargetRequested
                        ? primaryTarget
                        : resolveTargetMatchingNewKey(dsl, existingOut.getNewKeyExpr());
                IdMapProviderDto dto = buildIdMapProviderDto(
                        job.getId(), job.getJobCode(), job.getJobName(), job.getEnabled(), dsl, dtoTarget);
                dto.setModified(false);
                return dto;
            }
        }

        MappingJobDsl.FieldMappingSpec pkField = locatePrimaryPkField(primaryTarget, dsl.getContextVars());
        if (pkField == null) {
            throw new BizException(ErrorCode.INVALID_PARAM,
                    "主表任务「" + job.getJobName() + "」未能识别目标主键列，请先在主表中配置主键映射后再试");
        }

        // 1. Resolve or hoist newKeyExpr so PK write & idMappingOutput share the exact same generated value
        String newKeyExpr;
        String mode = pkField.getMode() != null ? pkField.getMode().trim().toUpperCase(Locale.ROOT) : "DIRECT";
        if ("EXPR".equals(mode) && !isBlank(pkField.getExpr())) {
            String trimmedExpr = pkField.getExpr().trim();
            if (trimmedExpr.matches("^\\$ctx\\.[A-Za-z_][A-Za-z0-9_]*$")) {
                newKeyExpr = trimmedExpr;
            } else {
                TransformEngine.ExprValidationResult pkExprRes = exprValidator.validateExpression(trimmedExpr, "expr");
                if (!pkExprRes.isValid()) {
                    throw new BizException(ErrorCode.DSL_INVALID, "主表主键发号公式" + pkExprRes.getMessage());
                }
                List<String> pkLookupErrs = TransformEngine.validateLookupCallsInExpr(trimmedExpr);
                if (!pkLookupErrs.isEmpty()) {
                    throw new BizException(ErrorCode.DSL_INVALID, "主表主键发号公式" + pkLookupErrs.get(0));
                }
                // Hoist generator / function expression into managed $ctx variable
                String baseVar = "_pk_" + sanitizeIdentifierPart(primaryTarget.getTable());
                String varName = pickUniqueCtxVarName(dsl.getContextVars(), baseVar);
                if (dsl.getContextVars() == null) {
                    dsl.setContextVars(new ArrayList<MappingJobDsl.ContextVarSpec>());
                }
                MappingJobDsl.ContextVarSpec cv = new MappingJobDsl.ContextVarSpec();
                cv.setName(varName);
                cv.setExpr(trimmedExpr);
                dsl.getContextVars().add(cv);
                pkField.setExpr("$ctx." + varName);
                newKeyExpr = "$ctx." + varName;
                if (primaryTarget.getPkStrategy() != null
                        && "KEEP_SOURCE".equalsIgnoreCase(primaryTarget.getPkStrategy().getMode())) {
                    primaryTarget.getPkStrategy().setMode("EXPR");
                }
            }
        } else if (("DIRECT".equals(mode) || "TRANSFORM".equals(mode)) && !isBlank(pkField.getSourceCol())) {
            newKeyExpr = pkField.getSourceCol().trim();
        } else {
            throw new BizException(ErrorCode.INVALID_PARAM,
                    "主表任务「" + job.getJobName() + "」主键列「" + pkField.getTargetCol() + "」尚未配置有效来源或发号公式");
        }

        // 2. Resolve oldKeyExpr (explicit > existing enabled > baseTable PK > pkField.sourceCol > metadata PK)
        String oldKeyExpr = (req != null && !isBlank(req.getOldKeyExpr())) ? req.getOldKeyExpr().trim() : null;
        if (isBlank(oldKeyExpr) && wasEnabled && existingOut != null && !isBlank(existingOut.getOldKeyExpr())) {
            oldKeyExpr = existingOut.getOldKeyExpr().trim();
        }
        if (isBlank(oldKeyExpr)) {
            oldKeyExpr = inferSourcePkExpr(job.getProjectId(), dsl, pkField);
        }
        if (isBlank(oldKeyExpr) && existingOut != null && !isBlank(existingOut.getOldKeyExpr())) {
            oldKeyExpr = existingOut.getOldKeyExpr().trim();
        }
        if (isBlank(oldKeyExpr)) {
            throw new BizException(ErrorCode.INVALID_PARAM,
                    "未能自动识别主表「" + job.getJobName() + "」的老主键列，请在主表中手动指定老键");
        }
        if (req != null && Boolean.TRUE.equals(req.getTrimOldKey())
                && !oldKeyExpr.toLowerCase(Locale.ROOT).startsWith("trim(")) {
            oldKeyExpr = "trim(" + oldKeyExpr + ")";
        }

        // Validate final oldKeyExpr & newKeyExpr explicitly (Aviator syntax + lookup SQL read-only security)
        TransformEngine.ExprValidationResult oldExprRes = exprValidator.validateExpression(oldKeyExpr, "expr");
        if (!oldExprRes.isValid()) {
            throw new BizException(ErrorCode.DSL_INVALID, "新旧主键对照「老主键」" + oldExprRes.getMessage());
        }
        List<String> oldLookupErrs = TransformEngine.validateLookupCallsInExpr(oldKeyExpr);
        if (!oldLookupErrs.isEmpty()) {
            throw new BizException(ErrorCode.DSL_INVALID, "新旧主键对照「老主键」" + oldLookupErrs.get(0));
        }
        TransformEngine.ExprValidationResult newExprRes = exprValidator.validateExpression(newKeyExpr, "expr");
        if (!newExprRes.isValid()) {
            throw new BizException(ErrorCode.DSL_INVALID, "新旧主键对照「新主键」" + newExprRes.getMessage());
        }
        List<String> newLookupErrs = TransformEngine.validateLookupCallsInExpr(newKeyExpr);
        if (!newLookupErrs.isEmpty()) {
            throw new BizException(ErrorCode.DSL_INVALID, "新旧主键对照「新主键」" + newLookupErrs.get(0));
        }

        // Collect enabled domains used by OTHER jobs in the same project for conflict detection / auto-dedup
        Set<String> otherUsedDomainsUpper = new HashSet<String>();
        List<ParsedJobSnapshot> snapshots = listParsedJobsCached(job.getProjectId());
        for (ParsedJobSnapshot row : snapshots) {
            if (row == null || (row.getId() != null && row.getId().equals(job.getId()))) continue;
            MappingJobDsl rowDsl = row.getDsl();
            if (rowDsl != null && rowDsl.getIdMappingOutput() != null
                    && rowDsl.getIdMappingOutput().isEnabled()
                    && !isBlank(rowDsl.getIdMappingOutput().getDomain())) {
                otherUsedDomainsUpper.add(rowDsl.getIdMappingOutput().getDomain().trim().toUpperCase(Locale.ROOT));
            }
        }

        // 3. Resolve domain:
        //    - NEVER inherit a disabled residual domain (e.g., template default ENTITY_ID_MAP when enabled == false)
        //    - Explicit req.domain takes precedence (validated against whitelist regex and cross-job uniqueness)
        //    - Otherwise preserve existing enabled domain, or generate conflict-free MAP_<TARGET_TABLE>
        String existingEnabledDomain = (wasEnabled && existingOut != null && !isBlank(existingOut.getDomain()))
                ? existingOut.getDomain().trim() : null;
        String domain;
        if (requestedDomain != null) {
            boolean isSameAsSelfEnabled = existingEnabledDomain != null
                    && requestedDomain.equalsIgnoreCase(existingEnabledDomain);
            if (!isSameAsSelfEnabled && otherUsedDomainsUpper.contains(requestedDomain.toUpperCase(Locale.ROOT))) {
                throw new BizException(ErrorCode.INVALID_PARAM,
                        "主键对照分组名「" + requestedDomain + "」已被同项目其他任务占用，请更换其他分组名");
            }
            domain = requestedDomain;
        } else if (existingEnabledDomain != null && ID_MAP_DOMAIN_PATTERN.matcher(existingEnabledDomain).matches()) {
            domain = existingEnabledDomain;
        } else {
            String baseDomain = "MAP_" + sanitizeIdentifierPart(primaryTarget.getTable()).toUpperCase(Locale.ROOT);
            domain = baseDomain;
            int suffix = 2;
            while (otherUsedDomainsUpper.contains(domain.toUpperCase(Locale.ROOT))) {
                domain = baseDomain + "_" + (suffix++);
            }
        }

        MappingJobDsl.IdMappingOutputSpec outSpec = existingOut != null
                ? existingOut
                : new MappingJobDsl.IdMappingOutputSpec();
        outSpec.setEnabled(true);
        outSpec.setDomain(domain);
        outSpec.setOldKeyExpr(oldKeyExpr);
        outSpec.setNewKeyExpr(newKeyExpr);
        dsl.setIdMappingOutput(outSpec);

        try {
            job.setDslJson(objectMapper.writeValueAsString(dsl));
        } catch (Exception e) {
            throw new BizException(ErrorCode.INTERNAL_ERR, "序列化主表 DSL 失败: " + e.getMessage());
        }

        String caller = (req != null && !isBlank(req.getTriggeredByJobName()))
                ? "由子表任务「" + req.getTriggeredByJobName().trim() + "」"
                : "通过智能拾取器";
        String changeNote = caller + "一键开启跨任务主键对照（分组 " + domain + "：" + oldKeyExpr + " → " + newKeyExpr + "）";
        MigMappingJob saved = saveInternal(job, changeNote, false, false, false);
        if (saved != null && saved.getProjectId() != null) {
            projectIdToEvict[0] = saved.getProjectId();
        }
        IdMapProviderDto dto = buildIdMapProviderDto(
                saved.getId(), saved.getJobCode(), saved.getJobName(), saved.getEnabled(), dsl, primaryTarget);
        dto.setModified(true);
        return dto;
    }

    private static boolean fieldMatchesNewKeyExpr(MappingJobDsl.FieldMappingSpec pkField, String newKeyExpr) {
        if (pkField == null || isBlank(newKeyExpr)) {
            return false;
        }
        String mode = pkField.getMode() != null ? pkField.getMode().trim().toUpperCase(Locale.ROOT) : "DIRECT";
        if ("EXPR".equals(mode) && !isBlank(pkField.getExpr())) {
            return pkField.getExpr().trim().equals(newKeyExpr.trim());
        }
        if (("DIRECT".equals(mode) || "TRANSFORM".equals(mode)) && !isBlank(pkField.getSourceCol())) {
            return pkField.getSourceCol().trim().equals(newKeyExpr.trim());
        }
        return false;
    }

    private static MappingJobDsl.TargetTableSpec resolveTargetMatchingNewKey(MappingJobDsl dsl, String newKeyExpr) {
        if (dsl == null || dsl.getTargets() == null || isBlank(newKeyExpr)) {
            return null;
        }
        for (MappingJobDsl.TargetTableSpec ts : dsl.getTargets()) {
            if (ts == null || isBlank(ts.getTable())) continue;
            MappingJobDsl.FieldMappingSpec pk = locatePrimaryPkField(ts, dsl.getContextVars());
            if (fieldMatchesNewKeyExpr(pk, newKeyExpr)) {
                return ts;
            }
        }
        return null;
    }

    private IdMapProviderDto buildIdMapProviderDto(Long jobId, String jobCode, String jobName,
                                                   Integer enabled, MappingJobDsl dsl) {
        return buildIdMapProviderDto(jobId, jobCode, jobName, enabled, dsl, null);
    }

    private IdMapProviderDto buildIdMapProviderDto(Long jobId, String jobCode, String jobName,
                                                   Integer enabled, MappingJobDsl dsl,
                                                   MappingJobDsl.TargetTableSpec preferredTarget) {
        IdMapProviderDto dto = new IdMapProviderDto();
        dto.setJobId(jobId);
        dto.setJobCode(jobCode);
        dto.setJobName(jobName);
        dto.setEnabled(enabled);

        if (dsl == null) {
            return dto;
        }
        Set<String> srcPkDedup = new LinkedHashSet<String>();
        MappingJobDsl.SourceSpec src = dsl.getSource();
        if (src != null) {
            dto.setSourceMode(src.getMode());
            if (src.getBaseTable() != null) {
                dto.setSourceTable(src.getBaseTable().getTable());
                dto.setSourceBaseAlias(src.getBaseTable().getAlias());
                if (src.getBaseTable().getPkColumns() != null) {
                    for (String pk : src.getBaseTable().getPkColumns()) {
                        String bare = stripTableAliasPrefix(pk);
                        if (!bare.isEmpty()) {
                            srcPkDedup.add(bare);
                        }
                    }
                }
            } else if (src.getUnionSources() != null && !src.getUnionSources().isEmpty()
                    && src.getUnionSources().get(0) != null) {
                dto.setSourceTable(src.getUnionSources().get(0).getTable());
            }
        }

        List<String> targetTables = new ArrayList<String>();
        MappingJobDsl.TargetTableSpec firstTarget = null;
        if (dsl.getTargets() != null) {
            for (MappingJobDsl.TargetTableSpec t : dsl.getTargets()) {
                if (t != null && !isBlank(t.getTable())) {
                    if (firstTarget == null) {
                        firstTarget = t;
                    }
                    targetTables.add(t.getTable().trim());
                }
            }
        }
        dto.setTargetTables(targetTables);
        MappingJobDsl.TargetTableSpec activeTarget = (preferredTarget != null && !isBlank(preferredTarget.getTable()))
                ? preferredTarget : firstTarget;
        if (activeTarget != null) {
            dto.setPrimaryTargetTable(activeTarget.getTable().trim());
            MappingJobDsl.FieldMappingSpec pkField = locatePrimaryPkField(activeTarget, dsl.getContextVars());
            if (pkField != null) {
                dto.setTargetPkCol(pkField.getTargetCol());
                dto.setPkGenExpr(resolvePkDisplayExpr(pkField, dsl.getContextVars()));
                dto.setCanAutoEnable(hasValidPkSource(pkField));
                if (srcPkDedup.isEmpty() && !isBlank(pkField.getSourceCol())) {
                    String bare = stripTableAliasPrefix(pkField.getSourceCol());
                    if (!bare.isEmpty()) {
                        srcPkDedup.add(bare);
                    }
                }
            }
        }
        dto.setSourcePkCols(new ArrayList<String>(srcPkDedup));

        MappingJobDsl.IdMappingOutputSpec idOut = dsl.getIdMappingOutput();
        if (idOut != null) {
            boolean fullyEnabled = idOut.isEnabled()
                    && !isBlank(idOut.getDomain())
                    && !isBlank(idOut.getOldKeyExpr())
                    && !isBlank(idOut.getNewKeyExpr());
            dto.setIdMappingEnabled(fullyEnabled);
            dto.setDomain(idOut.getDomain());
            dto.setOldKeyExpr(idOut.getOldKeyExpr());
            dto.setNewKeyExpr(idOut.getNewKeyExpr());
        }
        return dto;
    }

    private static boolean hasValidPkSource(MappingJobDsl.FieldMappingSpec pkField) {
        if (pkField == null) {
            return false;
        }
        String mode = pkField.getMode() != null ? pkField.getMode().trim().toUpperCase(Locale.ROOT) : "DIRECT";
        if ("EXPR".equals(mode)) {
            return !isBlank(pkField.getExpr());
        }
        if ("DIRECT".equals(mode) || "TRANSFORM".equals(mode)) {
            return !isBlank(pkField.getSourceCol());
        }
        return false;
    }

    private static String stripTableAliasPrefix(String col) {
        if (col == null) {
            return "";
        }
        String trimmed = col.trim();
        int dot = trimmed.lastIndexOf('.');
        if (dot >= 0 && dot < trimmed.length() - 1) {
            return trimmed.substring(dot + 1).trim();
        }
        return trimmed;
    }

    static MappingJobDsl.FieldMappingSpec locatePrimaryPkField(
            MappingJobDsl.TargetTableSpec target, List<MappingJobDsl.ContextVarSpec> ctxVars) {
        if (target == null || target.getFieldMappings() == null) return null;
        List<MappingJobDsl.FieldMappingSpec> effective = MappingJobDsl.effectiveFieldMappings(target);
        if (effective.isEmpty()) return null;

        // 1. Explicit pkStrategy.pkColumn
        String explicitPk = target.getPkStrategy() != null ? target.getPkStrategy().getPkColumn() : null;
        if (!isBlank(explicitPk)) {
            for (MappingJobDsl.FieldMappingSpec fm : effective) {
                if (fm.getTargetCol().trim().equalsIgnoreCase(explicitPk.trim())) {
                    return fm;
                }
            }
        }
        // 2. Any EXPR field calling a known PK generator (direct or via $ctx)
        Map<String, String> ctxMap = new HashMap<String, String>();
        if (ctxVars != null) {
            for (MappingJobDsl.ContextVarSpec cv : ctxVars) {
                if (cv != null && !isBlank(cv.getName()) && !isBlank(cv.getExpr())) {
                    ctxMap.put(cv.getName().trim().toLowerCase(Locale.ROOT), cv.getExpr().trim());
                }
            }
        }
        for (MappingJobDsl.FieldMappingSpec fm : effective) {
            if ("EXPR".equalsIgnoreCase(fm.getMode()) && !isBlank(fm.getExpr())) {
                String resolved = resolveSimpleCtxExpr(fm.getExpr().trim(), ctxMap);
                if (looksLikePkGenerator(resolved)) {
                    return fm;
                }
            }
        }
        // 3. Column literally named ID or PK
        for (MappingJobDsl.FieldMappingSpec fm : effective) {
            String col = fm.getTargetCol().trim();
            if ("ID".equalsIgnoreCase(col) || "PK".equalsIgnoreCase(col)) {
                return fm;
            }
        }
        // 4. First non-CONST column ending with _ID, starting with PK_, or ending with _PK
        //    (avoid broad endsWith("ID") which falsely matches VALID/PAID/VOID, and never blindly pick CONST/first col)
        for (MappingJobDsl.FieldMappingSpec fm : effective) {
            if ("CONST".equalsIgnoreCase(fm.getMode())) {
                continue;
            }
            String u = fm.getTargetCol().trim().toUpperCase(Locale.ROOT);
            if (u.endsWith("_ID") || u.startsWith("PK_") || u.endsWith("_PK")) {
                return fm;
            }
        }
        return null;
    }

    private static String resolveSimpleCtxExpr(String expr, Map<String, String> ctxMap) {
        if (expr != null && expr.matches("^\\$ctx\\.[A-Za-z_][A-Za-z0-9_]*$")) {
            String ref = ctxMap.get(expr.substring(5).toLowerCase(Locale.ROOT));
            if (ref != null) return ref;
        }
        return expr;
    }

    static boolean looksLikePkGenerator(String expr) {
        if (expr == null) return false;
        String unwrapped = stripLeadingReturn(unwrapRouteGuardForPkCheck(expr.trim(), 0));
        if (unwrapped.isEmpty()) return false;
        if (startsWithPkGeneratorCall(unwrapped)) {
            return true;
        }
        // Handle multi-statement block bodies (e.g., "let a = 1; tableSeq('ORD')" or "let a = 1; return uuid32();")
        String lastStmt = extractLastTopLevelStatement(unwrapped);
        if (!lastStmt.isEmpty() && !lastStmt.equals(unwrapped)) {
            String lastUnwrapped = stripLeadingReturn(unwrapRouteGuardForPkCheck(lastStmt, 0));
            return startsWithPkGeneratorCall(lastUnwrapped);
        }
        return false;
    }

    private static String stripLeadingReturn(String s) {
        if (s == null) return "";
        String trimmed = s.trim();
        if (trimmed.length() > 7
                && trimmed.regionMatches(true, 0, "return", 0, 6)
                && Character.isWhitespace(trimmed.charAt(6))) {
            return stripOuterBalancedParens(trimmed.substring(6).trim());
        }
        return trimmed;
    }

    private static boolean startsWithPkGeneratorCall(String expr) {
        if (expr == null) return false;
        String trimmed = stripOuterBalancedParens(expr.trim());
        String lower = trimmed.toLowerCase(Locale.ROOT);
        return matchesCallPrefix(lower, "tableseq")
                || matchesCallPrefix(lower, "seqnext")
                || matchesCallPrefix(lower, "snowflake")
                || matchesCallPrefix(lower, "uuid")
                || matchesCallPrefix(lower, "uuid32")
                || matchesCallPrefix(lower, "uuid7")
                || matchesCallPrefix(lower, "uuid7_32");
    }

    private static boolean matchesCallPrefix(String lowerExpr, String fnName) {
        if (!lowerExpr.startsWith(fnName)) {
            return false;
        }
        int idx = fnName.length();
        while (idx < lowerExpr.length() && Character.isWhitespace(lowerExpr.charAt(idx))) {
            idx++;
        }
        return idx < lowerExpr.length() && lowerExpr.charAt(idx) == '(';
    }

    private static String unwrapRouteGuardForPkCheck(String expr, int depth) {
        if (expr == null || depth > 6) {
            return expr == null ? "" : expr.trim();
        }
        String s = stripOuterBalancedParens(expr.trim());
        if (s.endsWith(";")) {
            s = stripOuterBalancedParens(s.substring(0, s.length() - 1).trim());
        }
        if (s.isEmpty()) {
            return "";
        }
        // 1. Check "if (<cond>) { <thenBody> } else { nil }"
        String fromIf = unwrapIfNilGuard(s);
        if (fromIf != null) {
            return unwrapRouteGuardForPkCheck(fromIf, depth + 1);
        }
        // 2. Check "<cond> ? <thenExpr> : nil"
        String fromTernary = unwrapTernaryNilGuard(s);
        if (fromTernary != null) {
            return unwrapRouteGuardForPkCheck(fromTernary, depth + 1);
        }
        return s;
    }

    private static String unwrapIfNilGuard(String s) {
        int len = s.length();
        if (len < 12 || !s.regionMatches(true, 0, "if", 0, 2)) {
            return null;
        }
        int p = 2;
        if (p < len && (Character.isLetterOrDigit(s.charAt(p)) || s.charAt(p) == '_')) {
            return null;
        }
        p = skipSpaces(s, p);
        if (p >= len || s.charAt(p) != '(') {
            return null;
        }
        int condEnd = findMatchingClose(s, p, '(', ')');
        if (condEnd < 0) {
            return null;
        }
        p = skipSpaces(s, condEnd + 1);
        if (p >= len || s.charAt(p) != '{') {
            return null;
        }
        int thenEnd = findMatchingClose(s, p, '{', '}');
        if (thenEnd < 0) {
            return null;
        }
        String thenBody = s.substring(p + 1, thenEnd).trim();
        p = skipSpaces(s, thenEnd + 1);
        if (p + 4 > len || !s.regionMatches(true, p, "else", 0, 4)) {
            return null;
        }
        p += 4;
        if (p < len && (Character.isLetterOrDigit(s.charAt(p)) || s.charAt(p) == '_')) {
            return null;
        }
        p = skipSpaces(s, p);
        if (p >= len || s.charAt(p) != '{') {
            return null;
        }
        int elseEnd = findMatchingClose(s, p, '{', '}');
        if (elseEnd < 0) {
            return null;
        }
        String elseBody = s.substring(p + 1, elseEnd).trim();
        if (elseBody.endsWith(";")) {
            elseBody = elseBody.substring(0, elseBody.length() - 1).trim();
        }
        if (!"nil".equalsIgnoreCase(elseBody) && !"null".equalsIgnoreCase(elseBody)) {
            return null;
        }
        int tail = skipSpaces(s, elseEnd + 1);
        if (tail < len && s.charAt(tail) == ';') {
            tail = skipSpaces(s, tail + 1);
        }
        return tail == len ? thenBody : null;
    }

    private static String unwrapTernaryNilGuard(String s) {
        int len = s.length();
        int paren = 0;
        int bracket = 0;
        int brace = 0;
        char quote = 0;
        int qIdx = -1;
        int nestedQ = 0;
        int colonIdx = -1;
        for (int i = 0; i < len; i++) {
            char c = s.charAt(i);
            if (quote != 0) {
                if (c == '\\') {
                    i++;
                } else if (c == quote) {
                    quote = 0;
                }
                continue;
            }
            if (c == '\'' || c == '"') {
                quote = c;
                continue;
            }
            if (c == '(') paren++;
            else if (c == ')') paren--;
            else if (c == '[') bracket++;
            else if (c == ']') bracket--;
            else if (c == '{') brace++;
            else if (c == '}') brace--;
            else if (paren == 0 && bracket == 0 && brace == 0) {
                if (c == '?') {
                    if (qIdx < 0) {
                        qIdx = i;
                    } else {
                        nestedQ++;
                    }
                } else if (c == ':' && qIdx >= 0) {
                    if (nestedQ == 0) {
                        colonIdx = i;
                        break;
                    } else {
                        nestedQ--;
                    }
                }
            }
        }
        if (qIdx < 0 || colonIdx < 0) {
            return null;
        }
        String elseBranch = stripOuterBalancedParens(s.substring(colonIdx + 1).trim());
        if (!"nil".equalsIgnoreCase(elseBranch) && !"null".equalsIgnoreCase(elseBranch)) {
            return null;
        }
        return s.substring(qIdx + 1, colonIdx).trim();
    }

    private static String stripOuterBalancedParens(String s) {
        String cur = s;
        while (cur.length() >= 2 && cur.charAt(0) == '(' && cur.charAt(cur.length() - 1) == ')') {
            if (findMatchingClose(cur, 0, '(', ')') == cur.length() - 1) {
                cur = cur.substring(1, cur.length() - 1).trim();
            } else {
                break;
            }
        }
        return cur;
    }

    private static String extractLastTopLevelStatement(String s) {
        int len = s.length();
        int paren = 0;
        int bracket = 0;
        int brace = 0;
        char quote = 0;
        int lastStart = 0;
        String lastNonEmpty = "";
        for (int i = 0; i < len; i++) {
            char c = s.charAt(i);
            if (quote != 0) {
                if (c == '\\') {
                    i++;
                } else if (c == quote) {
                    quote = 0;
                }
                continue;
            }
            if (c == '\'' || c == '"') {
                quote = c;
                continue;
            }
            if (c == '(') paren++;
            else if (c == ')') paren--;
            else if (c == '[') bracket++;
            else if (c == ']') bracket--;
            else if (c == '{') brace++;
            else if (c == '}') brace--;
            else if (c == ';' && paren == 0 && bracket == 0 && brace == 0) {
                String seg = s.substring(lastStart, i).trim();
                if (!seg.isEmpty()) {
                    lastNonEmpty = seg;
                }
                lastStart = i + 1;
            }
        }
        String tail = s.substring(lastStart).trim();
        return !tail.isEmpty() ? tail : lastNonEmpty;
    }

    private static int findMatchingClose(String s, int openIdx, char openCh, char closeCh) {
        int depth = 0;
        char quote = 0;
        for (int i = openIdx; i < s.length(); i++) {
            char c = s.charAt(i);
            if (quote != 0) {
                if (c == '\\') {
                    i++;
                } else if (c == quote) {
                    quote = 0;
                }
                continue;
            }
            if (c == '\'' || c == '"') {
                quote = c;
                continue;
            }
            if (c == openCh) {
                depth++;
            } else if (c == closeCh) {
                depth--;
                if (depth == 0) {
                    return i;
                }
            }
        }
        return -1;
    }

    private static int skipSpaces(String s, int idx) {
        while (idx < s.length() && Character.isWhitespace(s.charAt(idx))) {
            idx++;
        }
        return idx;
    }

    private static String resolvePkDisplayExpr(MappingJobDsl.FieldMappingSpec fm,
                                               List<MappingJobDsl.ContextVarSpec> ctxVars) {
        if (fm == null) return null;
        if ("EXPR".equalsIgnoreCase(fm.getMode()) && !isBlank(fm.getExpr())) {
            Map<String, String> ctxMap = new HashMap<String, String>();
            if (ctxVars != null) {
                for (MappingJobDsl.ContextVarSpec cv : ctxVars) {
                    if (cv != null && !isBlank(cv.getName()) && !isBlank(cv.getExpr())) {
                        ctxMap.put(cv.getName().trim().toLowerCase(Locale.ROOT), cv.getExpr().trim());
                    }
                }
            }
            return resolveSimpleCtxExpr(fm.getExpr().trim(), ctxMap);
        }
        return fm.getSourceCol();
    }

    private String inferSourcePkExpr(Long projectId, MappingJobDsl dsl, MappingJobDsl.FieldMappingSpec pkField) {
        MappingJobDsl.SourceSpec src = dsl.getSource();
        boolean isJoin = src != null && "JOIN".equalsIgnoreCase(src.getMode());
        String aliasPrefix = "";
        if (isJoin) {
            String baseAlias = (src.getBaseTable() != null && !isBlank(src.getBaseTable().getAlias()))
                    ? src.getBaseTable().getAlias().trim()
                    : "t0";
            aliasPrefix = baseAlias + ".";
        }
        if (src != null && src.getBaseTable() != null
                && src.getBaseTable().getPkColumns() != null
                && !src.getBaseTable().getPkColumns().isEmpty()) {
            String pk = src.getBaseTable().getPkColumns().get(0);
            if (!isBlank(pk)) {
                return pk.contains(".") ? pk.trim() : aliasPrefix + pk.trim();
            }
        }
        if (pkField != null && !isBlank(pkField.getSourceCol())) {
            String sc = pkField.getSourceCol().trim();
            return sc.contains(".") ? sc : aliasPrefix + sc;
        }
        if (src != null && src.getBaseTable() != null && !isBlank(src.getBaseTable().getTable())) {
            try {
                MigProject proj = projectService.getById(projectId);
                if (proj != null && proj.getSourceDsId() != null) {
                    String schema = !isBlank(src.getBaseTable().getSchema())
                            ? src.getBaseTable().getSchema().trim()
                            : proj.getSourceSchema();
                    TableMeta meta = metadataService.inspectTable(proj.getSourceDsId(), schema, src.getBaseTable().getTable().trim());
                    if (meta != null && meta.getPrimaryKeys() != null && !meta.getPrimaryKeys().isEmpty()) {
                        return aliasPrefix + meta.getPrimaryKeys().get(0);
                    }
                }
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    private static String sanitizeIdentifierPart(String raw) {
        if (raw == null) return "tbl";
        String s = raw.trim().replaceAll("[^A-Za-z0-9_]", "_").replaceAll("_+", "_");
        s = s.replaceAll("^_+|_+$", "");
        if (s.isEmpty()) return "tbl";
        if (s.length() > 28) s = s.substring(0, 28);
        return s.toLowerCase();
    }

    private static String pickUniqueCtxVarName(List<MappingJobDsl.ContextVarSpec> existing, String base) {
        Set<String> used = new HashSet<String>();
        if (existing != null) {
            for (MappingJobDsl.ContextVarSpec cv : existing) {
                if (cv != null && !isBlank(cv.getName())) {
                    used.add(cv.getName().trim().toLowerCase());
                }
            }
        }
        String candidate = base;
        int idx = 2;
        while (used.contains(candidate.toLowerCase())) {
            candidate = base + "_" + (idx++);
        }
        return candidate;
    }

    /** Cached pre-run check for TRUNCATE targets (uses job-level parsed DSL cache instead of CLOB LIKE scan). */
    public List<TruncateTargetHit> checkTruncateTargets(Long projectId, List<Long> jobIds) {
        List<ParsedJobSnapshot> snapshots = listParsedJobsCached(projectId);
        Set<Long> filterIds = (jobIds != null && !jobIds.isEmpty()) ? new HashSet<Long>(jobIds) : null;
        List<TruncateTargetHit> hits = new ArrayList<TruncateTargetHit>();
        for (ParsedJobSnapshot row : snapshots) {
            if (row.getEnabled() == null || row.getEnabled() != 1) continue;
            if (filterIds != null && !filterIds.contains(row.getId())) continue;
            MappingJobDsl dsl = row.getDsl();
            if (dsl != null && dsl.getTargets() != null) {
                for (MappingJobDsl.TargetTableSpec t : dsl.getTargets()) {
                    if (t.getWriteStrategy() != null
                            && "TRUNCATE".equalsIgnoreCase(t.getWriteStrategy().getPreCleanMode())
                            && !isBlank(t.getTable())) {
                        TruncateTargetHit hit = new TruncateTargetHit();
                        hit.setJobName(row.getJobName());
                        hit.setTableName(t.getTable());
                        hits.add(hit);
                    }
                }
            }
        }
        return hits;
    }

    private LambdaQueryWrapper<MigMappingJob> lightweightJobQuery(Long projectId) {
        return new LambdaQueryWrapper<MigMappingJob>()
                .select(MigMappingJob.class, info -> !"dsl_json".equalsIgnoreCase(info.getColumn()))
                .eq(MigMappingJob::getProjectId, projectId);
    }

    public MigMappingJob getById(Long id) {
        MigMappingJob job = jobMapper.selectById(id);
        if (job == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "映射任务不存在: " + id);
        }
        return job;
    }

    /** Lightweight single-row projection excluding heavy dsl_json CLOB column. */
    public MigMappingJob getSummaryById(Long id) {
        MigMappingJob job = jobMapper.selectOne(
                new LambdaQueryWrapper<MigMappingJob>()
                        .select(MigMappingJob.class, info -> !"dsl_json".equalsIgnoreCase(info.getColumn()))
                        .eq(MigMappingJob::getId, id));
        if (job == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "映射任务不存在: " + id);
        }
        return job;
    }

    public MigMappingJob save(MigMappingJob req, String changeNote) {
        return save(req, changeNote, false, false, null);
    }

    public MigMappingJob save(MigMappingJob req, String changeNote, boolean autoSave) {
        return save(req, changeNote, autoSave, false, null);
    }

    public MigMappingJob save(MigMappingJob req, String changeNote, boolean autoSave, boolean forceSave) {
        return save(req, changeNote, autoSave, forceSave, null);
    }

    public MigMappingJob save(MigMappingJob req, String changeNote, boolean autoSave, boolean forceSave,
                              Integer expectedVersion) {
        boolean strictValidate = !autoSave && !forceSave && req != null && req.getId() != null;
        boolean validatePostSqls = !autoSave && !forceSave;
        if (req != null && req.getId() != null) {
            synchronized (getJobWriteLock(req.getId())) {
                MigMappingJob saved = executeInTx(() -> saveInternal(
                        req, changeNote, autoSave, strictValidate, validatePostSqls, expectedVersion));
                invalidateOverviewCache();
                return saved;
            }
        }
        MigMappingJob saved = executeInTx(() -> saveInternal(
                req, changeNote, autoSave, strictValidate, validatePostSqls, expectedVersion));
        invalidateOverviewCache();
        return saved;
    }

    protected MigMappingJob saveInternal(MigMappingJob req, String changeNote, boolean autoSave, boolean strictValidate) {
        return saveInternal(req, changeNote, autoSave, strictValidate, strictValidate || !autoSave, null);
    }

    protected MigMappingJob saveInternal(MigMappingJob req, String changeNote, boolean autoSave,
                                         boolean strictValidate, boolean validatePostSqls) {
        return saveInternal(req, changeNote, autoSave, strictValidate, validatePostSqls, null);
    }

    protected MigMappingJob saveInternal(MigMappingJob req, String changeNote, boolean autoSave,
                                         boolean strictValidate, boolean validatePostSqls,
                                         Integer expectedVersion) {
        // Fast-path for pure metadata-only updates (uiLayoutJson / enabled only):
        // zero dsl_json CLOB read/write, zero DSL parse, zero duplicate-name check, zero topo sort
        if (req.getId() != null && isBlank(req.getDslJson())) {
            MigMappingJob summary = getSummaryById(req.getId());
            String existingName = summary.getJobName() != null ? summary.getJobName().trim() : "";
            String existingCode = summary.getJobCode() != null ? summary.getJobCode().trim() : "";
            boolean nameChanged = !isBlank(req.getJobName()) && !req.getJobName().trim().equals(existingName);
            boolean codeChanged = !isBlank(req.getJobCode()) && !req.getJobCode().trim().equals(existingCode);
            boolean depsChanged = req.getDependsOnJson() != null
                    && !normalizeDepsJson(req.getDependsOnJson()).equals(normalizeDepsJson(summary.getDependsOnJson()));
            if (!nameChanged && !codeChanged && !depsChanged) {
                LocalDateTime now = LocalDateTime.now();
                LambdaUpdateWrapper<MigMappingJob> uw = new LambdaUpdateWrapper<MigMappingJob>()
                        .eq(MigMappingJob::getId, summary.getId())
                        .set(MigMappingJob::getUpdatedAt, now);
                if (req.getEnabled() != null) {
                    uw.set(MigMappingJob::getEnabled, req.getEnabled());
                    summary.setEnabled(req.getEnabled());
                }
                if (req.getUiLayoutJson() != null) {
                    uw.set(MigMappingJob::getUiLayoutJson, req.getUiLayoutJson());
                    summary.setUiLayoutJson(req.getUiLayoutJson());
                }
                jobMapper.update(null, uw);
                summary.setUpdatedAt(now);
                updateCachedJobMetaAfterCommit(summary.getId(), summary.getProjectId(),
                        summary.getJobCode(), summary.getJobName(), summary.getMappingType(),
                        summary.getEnabled(), now);
                invalidateOverviewCache();
                return summary;
            }
        }

        MigMappingJob existing = req.getId() != null ? getById(req.getId()) : null;
        if (existing != null && expectedVersion != null && existing.getVersion() != null
                && !expectedVersion.equals(existing.getVersion())) {
            throw buildVersionConflictException(existing, expectedVersion);
        }
        String prevDependsOn = existing != null ? existing.getDependsOnJson() : null;
        String prevJobCode = existing != null ? existing.getJobCode() : null;
        String prevJobName = existing != null ? existing.getJobName() : null;

        boolean lightweightMetaUpdate = existing != null && isBlank(req.getDslJson());
        if (lightweightMetaUpdate) {
            // Preserve stored dsl_json when client performs lightweight metadata updates (dependsOn / jobName)
            req.setDslJson(existing.getDslJson());
            if (isBlank(req.getJobName())) {
                req.setJobName(existing.getJobName());
            }
            if (req.getUiLayoutJson() == null) {
                req.setUiLayoutJson(existing.getUiLayoutJson());
            }
            if (req.getDependsOnJson() == null) {
                req.setDependsOnJson(existing.getDependsOnJson());
            }
        }

        Long projectId = req.getProjectId();
        if (projectId == null && existing != null) {
            projectId = existing.getProjectId();
        }
        MappingJobDsl dsl = validateDsl(req.getDslJson(), strictValidate && !lightweightMetaUpdate, projectId);
        if (!lightweightMetaUpdate) {
            if (!strictValidate) {
                validateLookupSqlSecurity(dsl);
            }
            if (validatePostSqls && !strictValidate) {
                validatePostSqlsStatic(dsl);
            }
            normalizeAndValidateDslFieldReviews(dsl);
        }

        // If client updated dependsOnJson without passing full dslJson, keep dsl.dependsOn synchronized
        if (lightweightMetaUpdate && req.getDependsOnJson() != null) {
            try {
                List<String> nextDeps = objectMapper.readValue(req.getDependsOnJson(), new TypeReference<List<String>>() {});
                dsl.setDependsOn(nextDeps != null ? nextDeps : new ArrayList<String>());
            } catch (Exception ignored) {
            }
        }

        String trimmedName = req.getJobName() != null ? req.getJobName().trim() : "";
        if (trimmedName.isEmpty() && dsl.getJobName() != null) {
            trimmedName = dsl.getJobName().trim();
        }
        if (trimmedName.isEmpty()) {
            throw new BizException(ErrorCode.INVALID_PARAM, "迁移任务名称不能为空");
        }

        boolean nameUnchanged = existing != null && prevJobName != null
                && prevJobName.trim().equalsIgnoreCase(trimmedName);
        if (!nameUnchanged) {
            checkDuplicateJobName(projectId, trimmedName, req.getId());
        }

        String resolvedCode = req.getJobCode() != null ? req.getJobCode().trim() : "";
        if (resolvedCode.isEmpty()) {
            if (existing != null && existing.getJobCode() != null && !existing.getJobCode().trim().isEmpty()) {
                resolvedCode = existing.getJobCode().trim();
            } else {
                resolvedCode = "JOB_" + System.currentTimeMillis() + "_"
                        + UUID.randomUUID().toString().substring(0, 4).toUpperCase();
            }
        }
        req.setJobCode(resolvedCode);
        req.setJobName(trimmedName);

        // Keep DSL jobCode/jobName in sync using compact JSON (~40% smaller CLOB payload)
        dsl.setJobCode(resolvedCode);
        dsl.setJobName(trimmedName);
        try {
            req.setDslJson(objectMapper.writeValueAsString(dsl));
        } catch (Exception ignored) {
        }

        if (req.getDependsOnJson() == null && dsl.getDependsOn() != null) {
            try {
                req.setDependsOnJson(objectMapper.writeValueAsString(dsl.getDependsOn()));
            } catch (Exception ignored) {
            }
        }
        req.setMappingType(inferMappingType(dsl));

        MigMappingJob saved;
        boolean createSnapshot = !autoSave || existing == null;
        if (existing != null) {
            boolean contentChanged = !equalsNullSafe(existing.getDslJson(), req.getDslJson())
                    || !equalsNullSafe(prevJobCode, resolvedCode)
                    || !equalsNullSafe(prevJobName, trimmedName)
                    || !normalizeDepsJson(prevDependsOn).equals(normalizeDepsJson(req.getDependsOnJson()));
            existing.setJobCode(resolvedCode);
            existing.setJobName(trimmedName);
            existing.setMappingType(req.getMappingType());
            existing.setEnabled(req.getEnabled() != null ? req.getEnabled() : 1);
            existing.setDslJson(req.getDslJson());
            existing.setDependsOnJson(req.getDependsOnJson());
            existing.setUiLayoutJson(req.getUiLayoutJson());
            if (createSnapshot || contentChanged) {
                existing.setVersion((existing.getVersion() != null ? existing.getVersion() : 1) + 1);
            }
            existing.setUpdatedAt(LocalDateTime.now());
            jobMapper.updateById(existing);
            saved = existing;
        } else {
            req.setEnabled(req.getEnabled() != null ? req.getEnabled() : 1);
            req.setVersion(1);
            req.setCreatedAt(LocalDateTime.now());
            req.setUpdatedAt(LocalDateTime.now());
            jobMapper.insert(req);
            saved = req;
        }

        // Validate DAG has no cycle only when dependencies or jobCode actually changed (or new job has deps)
        String nextDepsNorm = normalizeDepsJson(saved.getDependsOnJson());
        boolean needTopoCheck = (existing == null && !"[]".equals(nextDepsNorm))
                || (existing != null && (!normalizeDepsJson(prevDependsOn).equals(nextDepsNorm)
                        || !equalsNullSafe(prevJobCode, saved.getJobCode())));
        if (needTopoCheck) {
            List<MigMappingJob> dagNodes = listJobDagNodes(saved.getProjectId());
            orchestrator.topologicalSort(dagNodes);
        }

        if (createSnapshot) {
            MigMappingSnapshot snap = new MigMappingSnapshot();
            snap.setJobId(saved.getId());
            snap.setVersion(saved.getVersion());
            snap.setDslJson(saved.getDslJson());
            snap.setChangeNote(changeNote != null ? changeNote : "保存映射配置");
            snap.setCreatedBy(resolveSnapshotCreator());
            snap.setCreatedAt(LocalDateTime.now());
            snapshotMapper.insert(snap);
            pruneOldSnapshots(saved.getId());
        }
        putCachedJobDslAfterCommit(saved, projectId, dsl);
        persistSummaryJsonAfterCommit(saved.getId(), saved.getVersion(), dsl);
        invalidateOverviewCache();
        return saved;
    }

    private String resolveSnapshotCreator() {
        String ip = ClientIpUtil.getCurrentClientIp();
        if (ip != null) {
            String trimmed = ip.trim();
            if (!trimmed.isEmpty()
                    && !"SYSTEM".equalsIgnoreCase(trimmed)
                    && !"UNKNOWN".equalsIgnoreCase(trimmed)) {
                return trimmed.length() <= 64 ? trimmed : trimmed.substring(0, 64);
            }
        }
        return "admin";
    }

    private BizException buildVersionConflictException(MigMappingJob existing, Integer expectedVersion) {
        String updatedByIp = null;
        String updatedByName = null;

        try {
            Page<MigMappingSnapshot> snapPage = snapshotMapper.selectPage(
                    new Page<MigMappingSnapshot>(1, 1, false),
                    new LambdaQueryWrapper<MigMappingSnapshot>()
                            .select(MigMappingSnapshot::getId, MigMappingSnapshot::getVersion,
                                    MigMappingSnapshot::getCreatedBy, MigMappingSnapshot::getCreatedAt)
                            .eq(MigMappingSnapshot::getJobId, existing.getId())
                            .orderByDesc(MigMappingSnapshot::getVersion)
                            .orderByDesc(MigMappingSnapshot::getId));
            List<MigMappingSnapshot> snaps = snapPage != null ? snapPage.getRecords() : null;
            if (snaps != null && !snaps.isEmpty() && snaps.get(0) != null) {
                String cb = snaps.get(0).getCreatedBy();
                if (!isBlank(cb)) {
                    String trimmed = cb.trim();
                    if (!"admin".equalsIgnoreCase(trimmed)
                            && !"SYSTEM".equalsIgnoreCase(trimmed)
                            && !"UNKNOWN".equalsIgnoreCase(trimmed)) {
                        if (looksLikeIp(trimmed)) {
                            updatedByIp = CollabPresenceService.normalizeIp(trimmed);
                        } else {
                            updatedByName = trimmed;
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }

        if (isBlank(updatedByIp) && auditLogMapper != null && !isBlank(existing.getJobCode())) {
            try {
                updatedByIp = findLatestAuditClientIp(existing.getJobCode(), true);
                if (isBlank(updatedByIp)) {
                    updatedByIp = findLatestAuditClientIp(existing.getJobCode(), false);
                }
            } catch (Exception ignored) {
            }
        }

        if (isBlank(updatedByName) && !isBlank(updatedByIp)) {
            if (operatorDirectoryService != null) {
                String resolved = operatorDirectoryService.resolveName(updatedByIp);
                if (!isBlank(resolved)) {
                    updatedByName = resolved.trim();
                }
            }
            if (isBlank(updatedByName)) {
                updatedByName = CollabPresenceService.formatFallbackOperatorName(updatedByIp);
            }
        }

        if (isBlank(updatedByName)) {
            updatedByName = "其他同事";
        }
        String safeIp = updatedByIp != null ? updatedByIp : "";

        Map<String, Object> conflictData = new LinkedHashMap<String, Object>();
        conflictData.put("latestJob", existing);
        conflictData.put("latestVersion", existing.getVersion());
        conflictData.put("expectedVersion", expectedVersion);
        conflictData.put("updatedByName", updatedByName);
        conflictData.put("updatedByIp", safeIp);
        conflictData.put("updatedAt", existing.getUpdatedAt());

        return new BizException(
                ErrorCode.VERSION_CONFLICT,
                "映射任务已被 " + updatedByName + " 更新至 v" + existing.getVersion() + "，请先合并冲突",
                conflictData);
    }

    private String findLatestAuditClientIp(String jobCode, boolean updateActionOnly) {
        LambdaQueryWrapper<MigAuditLog> qw = new LambdaQueryWrapper<MigAuditLog>()
                .select(MigAuditLog::getId, MigAuditLog::getClientIp, MigAuditLog::getCreatedAt)
                .eq(MigAuditLog::getModule, "JOB")
                .eq(MigAuditLog::getResourceName, jobCode);
        if (updateActionOnly) {
            qw.eq(MigAuditLog::getAction, "UPDATE");
        }
        qw.orderByDesc(MigAuditLog::getCreatedAt).orderByDesc(MigAuditLog::getId);
        Page<MigAuditLog> logPage = auditLogMapper.selectPage(new Page<MigAuditLog>(1, 1, false), qw);
        List<MigAuditLog> rows = logPage != null ? logPage.getRecords() : null;
        if (rows != null && !rows.isEmpty() && rows.get(0) != null && !isBlank(rows.get(0).getClientIp())) {
            String ip = rows.get(0).getClientIp().trim();
            if (!"SYSTEM".equalsIgnoreCase(ip) && !"UNKNOWN".equalsIgnoreCase(ip)) {
                return CollabPresenceService.normalizeIp(ip);
            }
        }
        return null;
    }

    private static boolean looksLikeIp(String value) {
        if (value == null) {
            return false;
        }
        String s = value.trim();
        if (s.contains(":")) {
            return true;
        }
        String[] parts = s.split("\\.");
        if (parts.length != 4) {
            return false;
        }
        for (String p : parts) {
            if (p.isEmpty() || p.length() > 3) {
                return false;
            }
            for (int i = 0; i < p.length(); i++) {
                char c = p.charAt(i);
                if (c < '0' || c > '9') {
                    return false;
                }
            }
        }
        return true;
    }

    private static String normalizeDepsJson(String raw) {
        if (raw == null) {
            return "[]";
        }
        String t = raw.trim();
        return t.isEmpty() ? "[]" : t;
    }

    private static boolean equalsNullSafe(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }

    private void pruneOldSnapshots(Long jobId) {
        if (maxSnapshotsPerJob <= 0 || jobId == null) {
            return;
        }
        List<MigMappingSnapshot> all = snapshotMapper.selectList(
                new LambdaQueryWrapper<MigMappingSnapshot>()
                        .select(MigMappingSnapshot::getId, MigMappingSnapshot::getVersion)
                        .eq(MigMappingSnapshot::getJobId, jobId)
                        .orderByDesc(MigMappingSnapshot::getVersion)
                        .orderByDesc(MigMappingSnapshot::getId));
        if (all.size() <= maxSnapshotsPerJob) {
            return;
        }
        List<Long> staleIds = new ArrayList<Long>(all.size() - maxSnapshotsPerJob);
        for (int i = maxSnapshotsPerJob; i < all.size(); i++) {
            staleIds.add(all.get(i).getId());
        }
        snapshotMapper.deleteBatchIds(staleIds);
    }

    private void checkDuplicateJobName(Long projectId, String jobName, Long excludeId) {
        if (projectId == null) {
            return;
        }
        LambdaQueryWrapper<MigMappingJob> qw = new LambdaQueryWrapper<MigMappingJob>()
                .eq(MigMappingJob::getProjectId, projectId)
                .apply("LOWER(job_name) = {0}", jobName.toLowerCase());
        if (excludeId != null) {
            qw.ne(MigMappingJob::getId, excludeId);
        }
        Long dupCount = jobMapper.selectCount(qw);
        if (dupCount != null && dupCount > 0) {
            throw new BizException(ErrorCode.INVALID_PARAM,
                    "当前项目下已存在名为「" + jobName + "」的迁移任务，请更换其他名称");
        }
    }

    @Transactional
    public void delete(Long id) {
        MigMappingJob existing = jobMapper.selectOne(
                new LambdaQueryWrapper<MigMappingJob>()
                        .select(MigMappingJob::getId, MigMappingJob::getProjectId, MigMappingJob::getJobCode)
                        .eq(MigMappingJob::getId, id));
        if (existing == null) {
            return;
        }
        // Suffix jobCode with #id without reading or rewriting heavy dsl_json CLOB
        String archivedCode = buildArchivedJobCode(existing.getJobCode(), id);
        jobMapper.update(null,
                new LambdaUpdateWrapper<MigMappingJob>()
                        .eq(MigMappingJob::getId, id)
                        .set(MigMappingJob::getJobCode, archivedCode)
                        .set(MigMappingJob::getUpdatedAt, LocalDateTime.now()));
        jobMapper.deleteById(id);
        evictCachedJobsAfterCommit(existing.getProjectId(), Collections.singletonList(id));
        invalidateOverviewCache();
    }

    /**
     * High-speed batch soft delete: avoids reading/rewriting dsl_json CLOBs and executes in a single JDBC batch transaction.
     */
    public int batchDelete(Long projectId, List<Long> jobIds) {
        if (projectId == null || jobIds == null || jobIds.isEmpty()) {
            return 0;
        }
        List<Long> uniqueIds = new ArrayList<Long>(new LinkedHashSet<Long>(jobIds));
        List<MigMappingJob> targets = new ArrayList<MigMappingJob>();
        for (int start = 0; start < uniqueIds.size(); start += 500) {
            List<Long> chunk = uniqueIds.subList(start, Math.min(uniqueIds.size(), start + 500));
            targets.addAll(jobMapper.selectList(
                    new LambdaQueryWrapper<MigMappingJob>()
                            .select(MigMappingJob::getId, MigMappingJob::getJobCode)
                            .eq(MigMappingJob::getProjectId, projectId)
                            .in(MigMappingJob::getId, chunk)));
        }
        if (targets.isEmpty()) {
            return 0;
        }

        LocalDateTime now = LocalDateTime.now();
        try (SqlSession batchSession = sqlSessionFactory.openSession(ExecutorType.BATCH, false)) {
            try {
                MigMappingJobMapper batchJobMapper = batchSession.getMapper(MigMappingJobMapper.class);
                int ops = 0;
                for (MigMappingJob j : targets) {
                    String archivedCode = buildArchivedJobCode(j.getJobCode(), j.getId());
                    batchJobMapper.update(null,
                            new LambdaUpdateWrapper<MigMappingJob>()
                                    .eq(MigMappingJob::getId, j.getId())
                                    .set(MigMappingJob::getJobCode, archivedCode)
                                    .set(MigMappingJob::getUpdatedAt, now));
                    if (++ops % 100 == 0) {
                        batchSession.flushStatements();
                    }
                }
                batchSession.flushStatements();

                List<Long> foundIds = new ArrayList<Long>(targets.size());
                for (MigMappingJob j : targets) {
                    foundIds.add(j.getId());
                }
                for (int start = 0; start < foundIds.size(); start += 500) {
                    List<Long> chunk = foundIds.subList(start, Math.min(foundIds.size(), start + 500));
                    batchJobMapper.delete(
                            new LambdaQueryWrapper<MigMappingJob>()
                                    .eq(MigMappingJob::getProjectId, projectId)
                                    .in(MigMappingJob::getId, chunk));
                }
                batchSession.flushStatements();
                batchSession.commit();
            } catch (Exception e) {
                batchSession.rollback();
                throw new BizException(ErrorCode.ENGINE_ERR, "批量删除映射任务失败: " + e.getMessage(), e);
            }
        }
        List<Long> deletedIds = new ArrayList<Long>(targets.size());
        for (MigMappingJob j : targets) {
            if (j != null && j.getId() != null) {
                deletedIds.add(j.getId());
            }
        }
        evictCachedJobsAfterCommit(projectId, deletedIds);
        invalidateOverviewCache();
        return targets.size();
    }

    /**
     * High-speed batch enable/disable using a single bulk UPDATE (zero CLOB reads/writes, zero snapshot churn).
     */
    @Transactional
    public int batchSetEnabled(Long projectId, List<Long> jobIds, int enabled) {
        if (projectId == null || jobIds == null || jobIds.isEmpty()) {
            return 0;
        }
        int flag = enabled == 1 ? 1 : 0;
        List<Long> uniqueIds = new ArrayList<Long>(new LinkedHashSet<Long>(jobIds));
        LocalDateTime now = LocalDateTime.now();
        int updated = 0;
        for (int start = 0; start < uniqueIds.size(); start += 500) {
            List<Long> chunk = uniqueIds.subList(start, Math.min(uniqueIds.size(), start + 500));
            updated += jobMapper.update(null,
                    new LambdaUpdateWrapper<MigMappingJob>()
                            .eq(MigMappingJob::getProjectId, projectId)
                            .in(MigMappingJob::getId, chunk)
                            .set(MigMappingJob::getEnabled, flag)
                            .set(MigMappingJob::getUpdatedAt, now));
        }
        if (updated > 0) {
            updateCachedJobsEnabledAfterCommit(projectId, uniqueIds, flag, now);
            invalidateOverviewCache();
        }
        return updated;
    }

    /**
     * High-speed batch DAG layout save: updates ONLY ui_layout_json and updated_at in a single
     * JDBC batch transaction (ZERO dsl_json CLOB read/write, ZERO topo sort).
     */
    public int batchUpdateLayout(Long projectId, List<BatchLayoutItem> items) {
        if (projectId == null || items == null || items.isEmpty()) {
            return 0;
        }
        Map<Long, String> dedup = new LinkedHashMap<Long, String>();
        for (BatchLayoutItem item : items) {
            if (item != null && item.getId() != null) {
                dedup.put(item.getId(), item.getUiLayoutJson());
            }
        }
        if (dedup.isEmpty()) {
            return 0;
        }
        LocalDateTime now = LocalDateTime.now();
        int ops = 0;
        try (SqlSession batchSession = sqlSessionFactory.openSession(ExecutorType.BATCH, false)) {
            try {
                MigMappingJobMapper batchJobMapper = batchSession.getMapper(MigMappingJobMapper.class);
                for (Map.Entry<Long, String> entry : dedup.entrySet()) {
                    batchJobMapper.update(null,
                            new LambdaUpdateWrapper<MigMappingJob>()
                                    .eq(MigMappingJob::getProjectId, projectId)
                                    .eq(MigMappingJob::getId, entry.getKey())
                                    .set(MigMappingJob::getUiLayoutJson, entry.getValue())
                                    .set(MigMappingJob::getUpdatedAt, now));
                    if (++ops % 100 == 0) {
                        batchSession.flushStatements();
                    }
                }
                batchSession.flushStatements();
                batchSession.commit();
            } catch (Exception e) {
                batchSession.rollback();
                throw new BizException(ErrorCode.ENGINE_ERR, "批量保存画布布局失败: " + e.getMessage(), e);
            }
        }
        touchCachedJobsUpdatedAt(dedup.keySet(), now);
        return ops;
    }

    private String buildArchivedJobCode(String rawCode, Long id) {
        String raw = rawCode != null ? rawCode : "JOB";
        String suffix = "#" + id;
        int maxPrefix = Math.max(1, 64 - suffix.length());
        return (raw.length() > maxPrefix ? raw.substring(0, maxPrefix) : raw) + suffix;
    }

    private String stripArchivedJobCode(String rawCode, Long id) {
        if (rawCode == null) return "";
        String suffix = "#" + id;
        if (rawCode.endsWith(suffix)) {
            return rawCode.substring(0, rawCode.length() - suffix.length());
        }
        return rawCode;
    }

    /** Lists soft-deleted mapping jobs in the recycle bin for a specific migration batch. */
    public List<MigMappingJob> listDeletedByProject(Long projectId) {
        List<MigMappingJob> list = jobMapper.selectDeletedSummaryByProject(projectId);
        if (list == null) {
            return new ArrayList<MigMappingJob>();
        }
        for (MigMappingJob j : list) {
            j.setJobCode(stripArchivedJobCode(j.getJobCode(), j.getId()));
        }
        return list;
    }

    /** Restores a single soft-deleted mapping job from the recycle bin. */
    @Transactional
    public MigMappingJob restore(Long id) {
        MigMappingJob deleted = jobMapper.selectDeletedById(id);
        if (deleted == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "回收站中未找到该映射任务: " + id);
        }
        Long projectId = deleted.getProjectId();
        MigProject parent = projectId != null ? projectService.getById(projectId) : null;
        if (parent == null) {
            throw new BizException(ErrorCode.INVALID_PARAM, "所属迁移批次已移入回收站，请先恢复该迁移批次");
        }
        String baseCode = stripArchivedJobCode(deleted.getJobCode(), id);
        if (baseCode.isEmpty()) {
            baseCode = "JOB_" + id;
        }
        String finalCode = resolveAvailableJobCode(projectId, baseCode, id);
        String baseName = deleted.getJobName() != null && !deleted.getJobName().trim().isEmpty()
                ? deleted.getJobName().trim() : ("映射任务_" + id);
        String finalName = resolveAvailableJobName(projectId, baseName, id);

        int updated = jobMapper.restoreById(id, finalCode, finalName, LocalDateTime.now());
        if (updated <= 0) {
            throw new BizException(ErrorCode.NOT_FOUND, "映射任务恢复失败，可能已被恢复或不存在");
        }
        evictCachedJobsAfterCommit(projectId, Collections.singletonList(id));
        invalidateOverviewCache();
        return getSummaryById(id);
    }

    /** Batch-restores soft-deleted mapping jobs inside a migration batch (zero N+1: single active-name prefetch + batch SQL). */
    @Transactional
    public int batchRestore(Long projectId, List<Long> jobIds) {
        if (projectId == null || jobIds == null || jobIds.isEmpty()) {
            return 0;
        }
        projectService.getById(projectId);
        List<Long> uniqueIds = new ArrayList<Long>(new LinkedHashSet<Long>(jobIds));

        List<MigMappingJob> deletedAll = jobMapper.selectDeletedSummaryByProject(projectId);
        Map<Long, MigMappingJob> deletedById = new HashMap<Long, MigMappingJob>(deletedAll.size() * 2);
        for (MigMappingJob d : deletedAll) {
            if (d != null && d.getId() != null) {
                deletedById.put(d.getId(), d);
            }
        }

        List<MigMappingJob> activeLite = jobMapper.selectList(
                new LambdaQueryWrapper<MigMappingJob>()
                        .select(MigMappingJob::getJobCode, MigMappingJob::getJobName)
                        .eq(MigMappingJob::getProjectId, projectId));
        Set<String> usedCodesLower = new HashSet<String>(activeLite.size() * 2);
        Set<String> usedNamesLower = new HashSet<String>(activeLite.size() * 2);
        for (MigMappingJob a : activeLite) {
            if (a.getJobCode() != null) usedCodesLower.add(a.getJobCode().trim().toLowerCase());
            if (a.getJobName() != null) usedNamesLower.add(a.getJobName().trim().toLowerCase());
        }

        List<Object[]> plans = new ArrayList<Object[]>(uniqueIds.size());
        LocalDateTime now = LocalDateTime.now();
        for (Long jid : uniqueIds) {
            MigMappingJob deleted = deletedById.get(jid);
            if (deleted == null || !projectId.equals(deleted.getProjectId())) {
                continue;
            }
            String baseCode = stripArchivedJobCode(deleted.getJobCode(), jid);
            if (baseCode.isEmpty()) baseCode = "JOB_" + jid;
            String finalCode = allocUniqueCodeInMem(baseCode, jid, usedCodesLower);
            String baseName = deleted.getJobName() != null && !deleted.getJobName().trim().isEmpty()
                    ? deleted.getJobName().trim() : ("映射任务_" + jid);
            String finalName = allocUniqueNameInMem(baseName, jid, usedNamesLower);
            plans.add(new Object[]{jid, finalCode, finalName});
        }
        if (plans.isEmpty()) {
            return 0;
        }
        int count = 0;
        if (sqlSessionFactory != null && plans.size() > 1) {
            try (SqlSession batchSession = sqlSessionFactory.openSession(ExecutorType.BATCH, false)) {
                MigMappingJobMapper batchJobMapper = batchSession.getMapper(MigMappingJobMapper.class);
                for (int i = 0; i < plans.size(); i++) {
                    Object[] p = plans.get(i);
                    batchJobMapper.restoreById((Long) p[0], (String) p[1], (String) p[2], now);
                    if ((i + 1) % 200 == 0) {
                        batchSession.flushStatements();
                    }
                }
                batchSession.flushStatements();
                batchSession.commit();
                List<Long> restoredIds = new ArrayList<Long>(plans.size());
                for (Object[] p : plans) {
                    restoredIds.add((Long) p[0]);
                }
                evictCachedJobsAfterCommit(projectId, restoredIds);
                invalidateOverviewCache();
                return plans.size();
            } catch (Exception ignored) {
                // fallback to single-statement execution inside outer transaction
            }
        }
        List<Long> restoredIds = new ArrayList<Long>(plans.size());
        for (Object[] p : plans) {
            if (jobMapper.restoreById((Long) p[0], (String) p[1], (String) p[2], now) > 0) {
                count++;
                restoredIds.add((Long) p[0]);
            }
        }
        if (count > 0) {
            evictCachedJobsAfterCommit(projectId, restoredIds);
            invalidateOverviewCache();
        }
        return count;
    }

    private String allocUniqueCodeInMem(String baseCode, Long selfId, Set<String> usedCodesLower) {
        String candidate = baseCode.length() > 64 ? baseCode.substring(0, 64) : baseCode;
        for (int i = 0; i < 50; i++) {
            if (usedCodesLower.add(candidate.toLowerCase())) {
                return candidate;
            }
            String suf = "_R" + (i + 1);
            int maxLen = Math.max(1, 64 - suf.length());
            candidate = (baseCode.length() > maxLen ? baseCode.substring(0, maxLen) : baseCode) + suf;
        }
        String fallback = "JOB_" + selfId;
        usedCodesLower.add(fallback.toLowerCase());
        return fallback;
    }

    private String allocUniqueNameInMem(String baseName, Long selfId, Set<String> usedNamesLower) {
        String candidate = baseName;
        for (int i = 0; i < 50; i++) {
            if (usedNamesLower.add(candidate.toLowerCase())) {
                return candidate;
            }
            String suf = i == 0 ? " (已恢复)" : (" (已恢复" + (i + 1) + ")");
            int maxLen = Math.max(1, 128 - suf.length());
            candidate = (baseName.length() > maxLen ? baseName.substring(0, maxLen) : baseName) + suf;
        }
        String fallback = baseName + "_" + selfId;
        usedNamesLower.add(fallback.toLowerCase());
        return fallback;
    }

    private String resolveAvailableJobCode(Long projectId, String baseCode, Long selfId) {
        String candidate = baseCode.length() > 64 ? baseCode.substring(0, 64) : baseCode;
        for (int i = 0; i < 50; i++) {
            Long cnt = jobMapper.selectCount(
                    new LambdaQueryWrapper<MigMappingJob>()
                            .eq(MigMappingJob::getProjectId, projectId)
                            .apply("LOWER(job_code) = {0}", candidate.toLowerCase())
                            .ne(MigMappingJob::getId, selfId));
            if (cnt == null || cnt == 0L) {
                return candidate;
            }
            String suf = "_R" + (i + 1);
            int maxLen = Math.max(1, 64 - suf.length());
            candidate = (baseCode.length() > maxLen ? baseCode.substring(0, maxLen) : baseCode) + suf;
        }
        return "JOB_" + selfId;
    }

    private String resolveAvailableJobName(Long projectId, String baseName, Long selfId) {
        String candidate = baseName;
        for (int i = 0; i < 50; i++) {
            Long cnt = jobMapper.selectCount(
                    new LambdaQueryWrapper<MigMappingJob>()
                            .eq(MigMappingJob::getProjectId, projectId)
                            .apply("LOWER(job_name) = {0}", candidate.toLowerCase())
                            .ne(MigMappingJob::getId, selfId));
            if (cnt == null || cnt == 0L) {
                return candidate;
            }
            String suf = i == 0 ? " (已恢复)" : (" (已恢复" + (i + 1) + ")");
            int maxLen = Math.max(1, 128 - suf.length());
            candidate = (baseName.length() > maxLen ? baseName.substring(0, maxLen) : baseName) + suf;
        }
        return baseName + "_" + selfId;
    }

    public List<MigMappingSnapshot> listSnapshots(Long jobId) {
        return snapshotMapper.selectList(
                new LambdaQueryWrapper<MigMappingSnapshot>()
                        .eq(MigMappingSnapshot::getJobId, jobId)
                        .orderByDesc(MigMappingSnapshot::getVersion));
    }

    /**
     * Lightweight snapshot metadata query (excludes heavy dsl_json CLOB) for fast list/hint rendering.
     */
    public List<MigMappingSnapshot> listSnapshotSummaries(Long jobId) {
        return snapshotMapper.selectList(
                new LambdaQueryWrapper<MigMappingSnapshot>()
                        .select(MigMappingSnapshot.class, info -> !"dsl_json".equalsIgnoreCase(info.getColumn()))
                        .eq(MigMappingSnapshot::getJobId, jobId)
                        .orderByDesc(MigMappingSnapshot::getVersion));
    }

    /**
     * Single-row indexed snapshot lookup by snapshotId or (jobId, version), avoiding loading all historical CLOBs.
     */
    public MigMappingSnapshot findSnapshot(Long jobId, Long snapshotId, Integer version) {
        if (jobId == null) {
            return null;
        }
        if (snapshotId != null) {
            MigMappingSnapshot snap = snapshotMapper.selectById(snapshotId);
            return (snap != null && jobId.equals(snap.getJobId())) ? snap : null;
        }
        if (version != null) {
            List<MigMappingSnapshot> rows = snapshotMapper.selectPage(
                    new Page<MigMappingSnapshot>(1, 1, false),
                    new LambdaQueryWrapper<MigMappingSnapshot>()
                            .eq(MigMappingSnapshot::getJobId, jobId)
                            .eq(MigMappingSnapshot::getVersion, version)
                            .orderByDesc(MigMappingSnapshot::getId)).getRecords();
            return (rows != null && !rows.isEmpty()) ? rows.get(0) : null;
        }
        return null;
    }

    public MigMappingJob rollbackSnapshot(Long jobId, Long snapshotId) {
        synchronized (getJobWriteLock(jobId)) {
            MigMappingJob saved = executeInTx(() -> {
                MigMappingJob job = getById(jobId);
                MigMappingSnapshot snap = snapshotMapper.selectById(snapshotId);
                if (snap == null || !jobId.equals(snap.getJobId())) {
                    throw new BizException(ErrorCode.NOT_FOUND, "快照不存在: " + snapshotId);
                }
                job.setDslJson(snap.getDslJson());
                return saveInternal(job, "回滚至版本 v" + snap.getVersion(), false, false);
            });
            invalidateOverviewCache();
            return saved;
        }
    }

    public DryRunExecutor.DryRunResult dryRun(Long jobId, String overrideDslJson, int sampleSize) {
        return dryRun(jobId, overrideDslJson, sampleSize, false);
    }

    public DryRunExecutor.DryRunResult dryRun(Long jobId, String overrideDslJson, int sampleSize, boolean sandboxWrite) {
        return dryRun(jobId, overrideDslJson, sampleSize, sandboxWrite, null, null);
    }

    public DryRunExecutor.DryRunResult dryRun(Long jobId, String overrideDslJson, int sampleSize, boolean sandboxWrite,
                                              String sampleWhere, List<Map<String, Object>> customSourceRows) {
        MigMappingJob job = getById(jobId);
        MigProject project = projectService.getById(job.getProjectId());
        MigDatasource srcDs = datasourceService.getEntityRaw(project.getSourceDsId());
        MigDatasource tgtDs = datasourceService.getEntityRaw(project.getTargetDsId());
        MappingJobDsl dsl = parseDsl(overrideDslJson != null && !overrideDslJson.trim().isEmpty()
                ? overrideDslJson : job.getDslJson());
        try {
            return dryRunExecutor.execute(project, srcDs, tgtDs, dsl,
                    dictService.loadProjectDicts(project.getId()), sampleSize, sandboxWrite,
                    sampleWhere, customSourceRows);
        } catch (Exception e) {
            throw new BizException(ErrorCode.ENGINE_ERR, "抽样试跑失败: " + e.getMessage(), e);
        }
    }

    public SourceDataProfiler.SourceProfileResult profileSource(Long projectId,
                                                                MappingJobDsl.SourceSpec source,
                                                                int sampleSize) {
        MigProject project = projectService.getById(projectId);
        MigDatasource srcDs = datasourceService.getEntityRaw(project.getSourceDsId());
        try {
            return sourceDataProfiler.profile(project, srcDs, source, sampleSize);
        } catch (BizException be) {
            throw be;
        } catch (Exception e) {
            throw new BizException(ErrorCode.ENGINE_ERR, "源表采样画像失败: " + e.getMessage(), e);
        }
    }

    public List<TransformEngine.ExprEvalItem> evalExprSandbox(Long projectId,
                                                              String expr,
                                                              String mode,
                                                              List<Map<String, Object>> rows) {
        return evalExprSandbox(projectId, expr, mode, rows, null, null);
    }

    public List<TransformEngine.ExprEvalItem> evalExprSandbox(Long projectId,
                                                              String expr,
                                                              String mode,
                                                              List<Map<String, Object>> rows,
                                                              List<MappingJobDsl.ContextVarSpec> contextVars) {
        return evalExprSandbox(projectId, expr, mode, rows, contextVars, null);
    }

    public List<TransformEngine.ExprEvalItem> evalExprSandbox(Long projectId,
                                                              String expr,
                                                              String mode,
                                                              List<Map<String, Object>> rows,
                                                              List<MappingJobDsl.ContextVarSpec> contextVars,
                                                              List<Map<String, Object>> targetRows) {
        Map<String, Map<String, String>> dicts = projectId != null
                ? dictService.loadProjectDicts(projectId)
                : Collections.<String, Map<String, String>>emptyMap();
        if (projectId != null && dryRunExecutor != null) {
            try {
                MigProject project = projectService.getById(projectId);
                MigDatasource srcDs = project.getSourceDsId() != null
                        ? datasourceService.getEntityRaw(project.getSourceDsId()) : null;
                MigDatasource tgtDs = project.getTargetDsId() != null
                        ? datasourceService.getEntityRaw(project.getTargetDsId()) : null;
                return dryRunExecutor.evalExpressionSandbox(
                        project, srcDs, tgtDs, expr, mode, rows, dicts, contextVars, targetRows);
            } catch (Exception ignored) {
                // Fall back to pure in-memory sandbox if project/source/target DS lookup fails
            }
        }
        return exprValidator.evalExpressionSandbox(
                expr, mode, rows, dicts, contextVars, null, null, null, null, targetRows);
    }

    /**
     * Fetches recent dirty record samples from the latest execution run of this mapping job
     * so the editor can load authentic failing rows into inline live sample debugging.
     */
    public RecentDirtySamplesVo getRecentDirtySamples(Long jobId, int limit) {
        int safeLimit = Math.min(Math.max(1, limit), 20);
        RecentDirtySamplesVo out = new RecentDirtySamplesVo();
        List<MigExecJobRun> runs = jobRunMapper.selectPage(
                new Page<MigExecJobRun>(1, 1, false),
                new LambdaQueryWrapper<MigExecJobRun>()
                        .select(MigExecJobRun::getId, MigExecJobRun::getBatchId, MigExecJobRun::getDirtyRows)
                        .eq(MigExecJobRun::getJobId, jobId)
                        .gt(MigExecJobRun::getDirtyRows, 0L)
                        .orderByDesc(MigExecJobRun::getId)).getRecords();
        if (runs == null || runs.isEmpty()) {
            return out;
        }
        MigExecJobRun latest = runs.get(0);
        out.setBatchId(latest.getBatchId());
        out.setJobRunId(latest.getId());
        out.setTotalDirtyRows(latest.getDirtyRows() != null ? latest.getDirtyRows() : 0L);

        List<MigDirtyRecord> recs = dirtyRecordMapper.selectPage(
                new Page<MigDirtyRecord>(1, safeLimit, false),
                new LambdaQueryWrapper<MigDirtyRecord>()
                        .select(MigDirtyRecord::getId, MigDirtyRecord::getTargetTable,
                                MigDirtyRecord::getErrorType, MigDirtyRecord::getErrorMsg,
                                MigDirtyRecord::getStage, MigDirtyRecord::getSourceRowJson)
                        .eq(MigDirtyRecord::getJobRunId, latest.getId())
                        .orderByDesc(MigDirtyRecord::getId)).getRecords();
        Map<String, Integer> errCounts = new LinkedHashMap<String, Integer>();
        for (MigDirtyRecord r : recs) {
            DirtySampleItem item = new DirtySampleItem();
            item.setId(r.getId());
            item.setTargetTable(r.getTargetTable());
            item.setErrorType(r.getErrorType());
            item.setErrorMsg(r.getErrorMsg());
            item.setStage(r.getStage());
            if (!isBlank(r.getSourceRowJson())) {
                try {
                    Map<String, Object> parsed = objectMapper.readValue(
                            r.getSourceRowJson(), new TypeReference<Map<String, Object>>() {});
                    item.setSourceRow(parsed);
                } catch (Exception ignored) {
                }
            }
            out.getSamples().add(item);
            String et = !isBlank(r.getErrorType()) ? r.getErrorType() : "OTHER";
            errCounts.put(et, errCounts.getOrDefault(et, 0) + 1);
        }
        out.setErrorTypeCounts(errCounts);
        return out;
    }

    /**
     * Smart vertical merge (UNION ALL) multi-table column alignment.
     */
    public UnionColumnAligner.UnionAlignResult unionAlign(UnionColumnAligner.UnionAlignRequest req) {
        return unionColumnAligner.align(req);
    }

    /**
     * Smart auto-matching of source columns -> target columns via unified multi-signal matcher +
     * optional project-wide mapping memory (reusing frequent column pairs, dicts, transforms, and rules).
     */
    public List<AutoMatchPair> autoMatch(List<ColBrief> sourceCols, List<ColBrief> targetCols) {
        return autoMatch(sourceCols, targetCols, null, null, null, null);
    }

    public List<AutoMatchPair> autoMatch(List<ColBrief> sourceCols,
                                         List<ColBrief> targetCols,
                                         String sourceTable,
                                         String targetTable) {
        return autoMatch(sourceCols, targetCols, sourceTable, targetTable, null, null);
    }

    public List<AutoMatchPair> autoMatch(List<ColBrief> sourceCols,
                                         List<ColBrief> targetCols,
                                         String sourceTable,
                                         String targetTable,
                                         Long projectId,
                                         Long excludeJobId) {
        List<AutoMatchPair> pairs = new ArrayList<AutoMatchPair>();
        if (sourceCols == null || sourceCols.isEmpty() || targetCols == null || targetCols.isEmpty()) {
            return pairs;
        }
        ProjectMemoryIndex memory = projectId != null
                ? buildProjectMemoryIndex(projectId, excludeJobId)
                : null;

        List<SmartMetadataMatcher.MatchItem> srcItems = new ArrayList<SmartMetadataMatcher.MatchItem>(sourceCols.size());
        Map<String, Integer> srcBareToIdx = new HashMap<String, Integer>();
        for (int i = 0; i < sourceCols.size(); i++) {
            ColBrief sc = sourceCols.get(i);
            String raw = sc != null && sc.getName() != null ? sc.getName().trim() : "";
            String bare = stripAlias(raw);
            srcItems.add(new SmartMetadataMatcher.MatchItem(
                    raw, bare, sc != null ? sc.getComment() : null, sc != null ? sc.getCanonicalType() : null));
            if (!bare.isEmpty() && !srcBareToIdx.containsKey(bare.toLowerCase())) {
                srcBareToIdx.put(bare.toLowerCase(), i);
            }
        }
        List<SmartMetadataMatcher.MatchItem> tgtItems = new ArrayList<SmartMetadataMatcher.MatchItem>(targetCols.size());
        for (ColBrief tc : targetCols) {
            String raw = tc != null && tc.getName() != null ? tc.getName().trim() : "";
            tgtItems.add(new SmartMetadataMatcher.MatchItem(
                    raw, stripAlias(raw), tc != null ? tc.getComment() : null, tc != null ? tc.getCanonicalType() : null));
        }

        SmartMetadataMatcher.BatchMatchOutcome outcome = SmartMetadataMatcher.matchAll(
                srcItems, tgtItems, SmartMetadataMatcher.Mode.COLUMN,
                SmartMetadataMatcher.COLUMN_AUTO_THRESHOLD,
                SmartMetadataMatcher.COLUMN_AUTO_THRESHOLD,
                1,
                sourceTable,
                targetTable);

        Map<Integer, SmartMetadataMatcher.CandidateMatch> byTargetIdx = new HashMap<Integer, SmartMetadataMatcher.CandidateMatch>();
        Set<Integer> usedSrcIdx = new HashSet<Integer>();
        for (SmartMetadataMatcher.CandidateMatch cm : outcome.getBestBySource().values()) {
            byTargetIdx.put(cm.getTargetIndex(), cm);
            usedSrcIdx.add(cm.getSourceIndex());
        }

        // Emit matched pairs ordered by target column index, enriched with Project Mapping Memory
        for (int j = 0; j < targetCols.size(); j++) {
            String tgtName = targetCols.get(j).getName();
            String tgtLow = tgtName != null ? tgtName.trim().toLowerCase() : "";
            SmartMetadataMatcher.CandidateMatch cm = byTargetIdx.get(j);
            if (cm != null) {
                AutoMatchPair p = new AutoMatchPair();
                String matchedSrcName = sourceCols.get(cm.getSourceIndex()).getName();
                p.setSourceCol(matchedSrcName);
                p.setTargetCol(tgtName);
                p.setReason(cm.getReason());
                p.setScore(cm.getScore());
                p.setDetail(cm.getDetail());
                if (memory != null) {
                    String srcBareLow = stripAlias(matchedSrcName).toLowerCase();
                    MemoryRecipe rec = memory.pairRecipes.get(srcBareLow + "->" + tgtLow);
                    if (rec != null && rec.hits > 0) {
                        applyMemoryToPair(p, rec);
                    }
                }
                pairs.add(p);
            } else if (memory != null && !tgtLow.isEmpty()) {
                // Memory rescue: check if project memory has a high-confidence historical pair for this unmatched target col
                List<MemoryRecipe> cands = memory.byTargetCol.get(tgtLow);
                if (cands != null) {
                    for (MemoryRecipe rec : cands) {
                        if (rec.sourceColBare != null && !rec.sourceColBare.isEmpty()) {
                            Integer sIdx = srcBareToIdx.get(rec.sourceColBare.toLowerCase());
                            if (sIdx != null && !usedSrcIdx.contains(sIdx)) {
                                usedSrcIdx.add(sIdx);
                                AutoMatchPair p = new AutoMatchPair();
                                p.setSourceCol(sourceCols.get(sIdx).getName());
                                p.setTargetCol(tgtName);
                                p.setReason("MEMORY");
                                p.setScore(Math.min(98, 82 + rec.hits * 3));
                                p.setDetail("项目记忆复用（参考 " + rec.hits + " 张表）");
                                applyMemoryToPair(p, rec);
                                pairs.add(p);
                                break;
                            }
                        }
                    }
                }
            }
        }
        return pairs;
    }

    /**
     * Returns reusable project-wide mapping memory templates (audit fields, frequent EXPR/CONST/DICT/transform rules).
     */
    public ProjectMappingMemoryVo getProjectMappingMemory(Long projectId, Long excludeJobId) {
        ProjectMemoryIndex idx = buildProjectMemoryIndex(projectId, excludeJobId);
        ProjectMappingMemoryVo vo = new ProjectMappingMemoryVo();
        vo.setAnalyzedJobs(idx.analyzedJobs);
        List<MemoryRecipeVo> templates = new ArrayList<MemoryRecipeVo>();
        for (List<MemoryRecipe> list : idx.byTargetCol.values()) {
            if (list == null || list.isEmpty()) continue;
            MemoryRecipe best = list.get(0);
            boolean hasRichRule = !"DIRECT".equalsIgnoreCase(best.mode)
                    || (best.transforms != null && !best.transforms.isEmpty())
                    || !isBlank(best.dictCode)
                    || !isBlank(best.expr)
                    || !isBlank(best.constVal);
            if (!hasRichRule && best.hits < 2) {
                continue;
            }
            MemoryRecipeVo r = new MemoryRecipeVo();
            r.setTargetCol(best.targetColDisplay);
            r.setSourceCol(best.sourceColDisplay);
            r.setMode(best.mode);
            r.setDictCode(best.dictCode);
            r.setExpr(best.expr);
            r.setConstVal(best.constVal);
            r.setDefaultVal(best.defaultVal);
            r.setTransforms(best.transforms != null ? new ArrayList<String>(best.transforms) : new ArrayList<String>());
            r.setOnExceedLen(best.onExceedLen);
            r.setHits(best.hits);
            templates.add(r);
        }
        Collections.sort(templates, new java.util.Comparator<MemoryRecipeVo>() {
            @Override
            public int compare(MemoryRecipeVo a, MemoryRecipeVo b) {
                int c = Integer.compare(b.getHits(), a.getHits());
                return c != 0 ? c : String.valueOf(a.getTargetCol()).compareToIgnoreCase(String.valueOf(b.getTargetCol()));
            }
        });
        if (templates.size() > 60) {
            templates = new ArrayList<MemoryRecipeVo>(templates.subList(0, 60));
        }
        vo.setTemplates(templates);
        return vo;
    }

    private void applyMemoryToPair(AutoMatchPair p, MemoryRecipe rec) {
        p.setMemoryHits(rec.hits);
        if (!isBlank(rec.mode)) {
            p.setSuggestedMode(rec.mode);
        }
        if (!isBlank(rec.dictCode)) {
            p.setSuggestedDictCode(rec.dictCode);
        }
        if (!isBlank(rec.expr)) {
            p.setSuggestedExpr(rec.expr);
        }
        if (rec.constVal != null) {
            p.setSuggestedConstVal(rec.constVal);
        }
        if (rec.defaultVal != null) {
            p.setSuggestedDefaultVal(rec.defaultVal);
        }
        if (rec.transforms != null && !rec.transforms.isEmpty()) {
            p.setSuggestedTransforms(new ArrayList<String>(rec.transforms));
        }
        if (!isBlank(rec.onExceedLen)) {
            p.setSuggestedOnExceedLen(rec.onExceedLen);
        }
    }

    private ProjectMemoryIndex buildProjectMemoryIndex(Long projectId, Long excludeJobId) {
        List<ParsedJobSnapshot> snapshots = listParsedJobsCached(projectId);
        String fingerprint = computeSnapshotsFingerprint(snapshots);
        String memKey = projectId + "|" + (excludeJobId != null ? excludeJobId : "ALL");
        CachedProjectMemory memHit = projectMemoryCache.get(memKey);
        if (memHit != null && fingerprint.equals(memHit.fingerprint)) {
            return memHit.index;
        }
        ProjectMemoryIndex index = new ProjectMemoryIndex();
        Map<String, Map<String, MemoryRecipe>> pairSigMap = new HashMap<String, Map<String, MemoryRecipe>>();
        Map<String, Map<String, MemoryRecipe>> tgtSigMap = new HashMap<String, Map<String, MemoryRecipe>>();

        for (ParsedJobSnapshot j : snapshots) {
            if (excludeJobId != null && excludeJobId.equals(j.getId())) continue;
            MappingJobDsl dsl = j.getDsl();
            if (dsl == null || dsl.getTargets() == null) continue;
            index.analyzedJobs++;
            for (MappingJobDsl.TargetTableSpec ts : dsl.getTargets()) {
                if (ts == null || ts.getFieldMappings() == null) continue;
                for (MappingJobDsl.FieldMappingSpec fm : ts.getFieldMappings()) {
                    if (fm == null || isBlank(fm.getTargetCol())) continue;
                    String tgtDisp = fm.getTargetCol().trim();
                    String tgtLow = tgtDisp.toLowerCase();
                    String rawMode = isBlank(fm.getMode()) ? "DIRECT" : fm.getMode().trim().toUpperCase();
                    if ("TRANSFORM".equals(rawMode)) rawMode = "DIRECT";
                    String srcDisp = !isBlank(fm.getSourceCol()) ? stripAlias(fm.getSourceCol().trim()) : "";
                    String srcLow = srcDisp.toLowerCase();
                    List<String> trs = fm.getTransforms() != null ? fm.getTransforms() : Collections.<String>emptyList();
                    String sig = rawMode + "|" + srcLow + "|" + safeStr(fm.getDictCode()) + "|"
                            + safeStr(fm.getExpr()) + "|" + safeStr(fm.getConstVal()) + "|"
                            + String.join(",", trs) + "|" + safeStr(fm.getOnExceedLen());

                    Map<String, MemoryRecipe> tgtBuckets = tgtSigMap.computeIfAbsent(tgtLow, k -> new HashMap<String, MemoryRecipe>());
                    MemoryRecipe rec = tgtBuckets.get(sig);
                    if (rec == null) {
                        rec = new MemoryRecipe();
                        rec.targetColDisplay = tgtDisp;
                        rec.sourceColDisplay = srcDisp;
                        rec.sourceColBare = srcLow;
                        rec.mode = rawMode;
                        rec.dictCode = fm.getDictCode();
                        rec.expr = fm.getExpr();
                        rec.constVal = fm.getConstVal();
                        rec.defaultVal = fm.getDefaultVal();
                        rec.transforms = new ArrayList<String>(trs);
                        rec.onExceedLen = fm.getOnExceedLen();
                        tgtBuckets.put(sig, rec);
                    }
                    rec.hits++;

                    if (!srcLow.isEmpty() && ("DIRECT".equals(rawMode) || "DICT".equals(rawMode))) {
                        String pairKey = srcLow + "->" + tgtLow;
                        Map<String, MemoryRecipe> pBuckets = pairSigMap.computeIfAbsent(pairKey, k -> new HashMap<String, MemoryRecipe>());
                        MemoryRecipe pRec = pBuckets.get(sig);
                        if (pRec == null) {
                            pRec = new MemoryRecipe();
                            pRec.targetColDisplay = tgtDisp;
                            pRec.sourceColDisplay = srcDisp;
                            pRec.sourceColBare = srcLow;
                            pRec.mode = rawMode;
                            pRec.dictCode = fm.getDictCode();
                            pRec.defaultVal = fm.getDefaultVal();
                            pRec.transforms = new ArrayList<String>(trs);
                            pRec.onExceedLen = fm.getOnExceedLen();
                            pBuckets.put(sig, pRec);
                        }
                        pRec.hits++;
                    }
                }
            }
        }

        for (Map.Entry<String, Map<String, MemoryRecipe>> e : pairSigMap.entrySet()) {
            MemoryRecipe best = null;
            for (MemoryRecipe r : e.getValue().values()) {
                if (best == null || r.hits > best.hits) best = r;
            }
            if (best != null) {
                index.pairRecipes.put(e.getKey(), best);
            }
        }
        for (Map.Entry<String, Map<String, MemoryRecipe>> e : tgtSigMap.entrySet()) {
            List<MemoryRecipe> list = new ArrayList<MemoryRecipe>(e.getValue().values());
            Collections.sort(list, new java.util.Comparator<MemoryRecipe>() {
                @Override
                public int compare(MemoryRecipe a, MemoryRecipe b) {
                    return Integer.compare(b.hits, a.hits);
                }
            });
            index.byTargetCol.put(e.getKey(), list);
        }
        if (projectMemoryCache.size() > 256) {
            projectMemoryCache.clear();
        }
        projectMemoryCache.put(memKey, new CachedProjectMemory(fingerprint, index));
        return index;
    }

    private static String safeStr(String s) {
        return s == null ? "" : s.trim();
    }

    private static class ProjectMemoryIndex {
        int analyzedJobs = 0;
        final Map<String, MemoryRecipe> pairRecipes = new HashMap<String, MemoryRecipe>();
        final Map<String, List<MemoryRecipe>> byTargetCol = new HashMap<String, List<MemoryRecipe>>();
    }

    private static class MemoryRecipe {
        String targetColDisplay;
        String sourceColDisplay;
        String sourceColBare;
        String mode;
        String dictCode;
        String expr;
        String constVal;
        String defaultVal;
        List<String> transforms;
        String onExceedLen;
        int hits;
    }

    private String stripAlias(String col) {
        int dot = col.lastIndexOf('.');
        return dot > 0 ? col.substring(dot + 1) : col;
    }

    private String inferMappingType(MappingJobDsl dsl) {
        int srcCount = 1;
        if (dsl != null && dsl.getSource() != null) {
            MappingJobDsl.SourceSpec src = dsl.getSource();
            if ("JOIN".equalsIgnoreCase(src.getMode()) && src.getJoins() != null) {
                srcCount += src.getJoins().size();
            } else if ("UNION".equalsIgnoreCase(src.getMode()) && src.getUnionSources() != null) {
                srcCount = Math.max(1, src.getUnionSources().size());
            } else if ("CUSTOM_SQL".equalsIgnoreCase(src.getMode()) && src.getCustomSql() != null) {
                String upperSql = src.getCustomSql().toUpperCase();
                if (upperSql.contains(" JOIN ") || upperSql.contains(" UNION ")) {
                    srcCount = 2;
                }
            }
        }
        int tgtCount = (dsl != null && dsl.getTargets() != null && !dsl.getTargets().isEmpty())
                ? dsl.getTargets().size() : 1;
        if (srcCount == 1 && tgtCount == 1) return "ONE_TO_ONE";
        if (srcCount > 1 && tgtCount == 1) return "N_TO_ONE";
        if (srcCount == 1 && tgtCount > 1) return "ONE_TO_N";
        return "M_TO_N";
    }

    public MappingJobDsl validateDsl(String dslJson, boolean strict) {
        return validateDsl(dslJson, strict, null);
    }

    public MappingJobDsl validateDsl(String dslJson, boolean strict, Long projectId) {
        MappingJobDsl dsl = parseDsl(dslJson);
        if (dsl.getTargets() == null || dsl.getTargets().isEmpty()) {
            throw new BizException(ErrorCode.DSL_INVALID, "映射任务至少需要配置 1 张目标表");
        }
        if (strict) {
            Set<String> availableDictCodesUpper = null;
            Map<String, TableMeta> targetMetaByTableLower = null;
            if (projectId != null) {
                try {
                    availableDictCodesUpper = new HashSet<String>(dictService.listDictCodesUpper(projectId));
                    // Also allow dictName references matching runtime DictService.putDict behavior
                    for (DictService.DictGroupVo dg : dictService.listGroups(projectId)) {
                        if (dg != null && !isBlank(dg.getDictName())) {
                            availableDictCodesUpper.add(dg.getDictName().trim().toUpperCase());
                        }
                    }
                } catch (Exception ignored) {
                }
                boolean needsPkMeta = false;
                for (MappingJobDsl.TargetTableSpec ts : dsl.getTargets()) {
                    if (ts != null && ts.getWriteStrategy() != null) {
                        String wm = ts.getWriteStrategy().getWriteMode();
                        if ("UPSERT".equalsIgnoreCase(wm) || "SKIP_DUPLICATE".equalsIgnoreCase(wm)) {
                            needsPkMeta = true;
                            break;
                        }
                    }
                }
                if (needsPkMeta) {
                    try {
                        MigProject proj = projectService.getById(projectId);
                        if (proj != null && proj.getTargetDsId() != null) {
                            Map<String, TableMeta> metaMap = new HashMap<String, TableMeta>();
                            for (MappingJobDsl.TargetTableSpec ts : dsl.getTargets()) {
                                if (ts == null || isBlank(ts.getTable())) continue;
                                String sc = !isBlank(ts.getSchema()) ? ts.getSchema().trim() : proj.getTargetSchema();
                                try {
                                    TableMeta tm = metadataService.inspectTable(proj.getTargetDsId(), sc, ts.getTable().trim());
                                    if (tm != null && tm.getColumns() != null && !tm.getColumns().isEmpty()) {
                                        metaMap.put(ts.getTable().trim().toLowerCase(), tm);
                                    }
                                } catch (Exception ignored) {
                                }
                            }
                            if (!metaMap.isEmpty()) {
                                targetMetaByTableLower = metaMap;
                            }
                        }
                    } catch (Exception ignored) {
                    }
                }
            }
            validateDslStrict(dsl, exprValidator, availableDictCodesUpper, targetMetaByTableLower);
        }
        return dsl;
    }

    public static void validateDslStrict(MappingJobDsl dsl, TransformEngine validator) {
        validateDslStrict(dsl, validator, null, null);
    }

    public static void validateDslStrict(MappingJobDsl dsl,
                                         TransformEngine validator,
                                         Set<String> availableDictCodesUpper,
                                         Map<String, TableMeta> targetMetaByTableLower) {
        if (dsl == null || dsl.getTargets() == null || dsl.getTargets().isEmpty()) {
            throw new BizException(ErrorCode.DSL_INVALID, "映射任务至少需要配置 1 张目标表");
        }
        TransformEngine exprValidator = validator;

        // 1. Source validation
        MappingJobDsl.SourceSpec src = dsl.getSource();
        if (src == null) {
            throw new BizException(ErrorCode.DSL_INVALID, "老表数据来源配置不能为空");
        }
        String srcMode = src.getMode() != null ? src.getMode().toUpperCase() : "SINGLE";
        Set<String> sourceAliases = new HashSet<String>();
        if ("SINGLE".equals(srcMode) || "JOIN".equals(srcMode)) {
            if (src.getBaseTable() == null || isBlank(src.getBaseTable().getTable())) {
                throw new BizException(ErrorCode.DSL_INVALID, "请先选择老表主源表");
            }
            String baseAlias = !isBlank(src.getBaseTable().getAlias()) ? src.getBaseTable().getAlias().trim() : "t0";
            if ("JOIN".equals(srcMode)) {
                if (!IDENTIFIER_PATTERN.matcher(baseAlias).matches()) {
                    throw new BizException(ErrorCode.DSL_INVALID, "主源表别名「" + baseAlias + "」格式不合法（仅支持字母/数字/下划线且不能以数字开头）");
                }
                sourceAliases.add(baseAlias.toLowerCase());
                if (src.getJoins() != null) {
                    for (int i = 0; i < src.getJoins().size(); i++) {
                        MappingJobDsl.JoinSpec j = src.getJoins().get(i);
                        int idx = i + 1;
                        if (isBlank(j.getTable())) {
                            throw new BizException(ErrorCode.DSL_INVALID, "第 " + idx + " 张关联表未选择表名");
                        }
                        String jAlias = j.getAlias() != null ? j.getAlias().trim() : "";
                        if (jAlias.isEmpty() || !IDENTIFIER_PATTERN.matcher(jAlias).matches()) {
                            throw new BizException(ErrorCode.DSL_INVALID, "第 " + idx + " 张关联表别名「" + jAlias + "」不合法");
                        }
                        if (!sourceAliases.add(jAlias.toLowerCase())) {
                            throw new BizException(ErrorCode.DSL_INVALID, "关联表别名「" + jAlias + "」存在重复，请修改为唯一别名");
                        }
                        if (isBlank(j.getOn())) {
                            throw new BizException(ErrorCode.DSL_INVALID, "第 " + idx + " 张关联表（" + j.getTable() + "）缺少 ON 关联条件");
                        }
                        SourceSqlBuilder.validateReadOnlyFragment(j.getOn(), "joins[].on");
                    }
                }
            }
            if (!isBlank(src.getWhereClause())) {
                SourceSqlBuilder.validateReadOnlyFragment(src.getWhereClause(), "source.whereClause");
            }
        } else if ("UNION".equals(srcMode)) {
            List<MappingJobDsl.UnionSourceSpec> unions = src.getUnionSources();
            if (unions == null || unions.size() < 2) {
                throw new BizException(ErrorCode.DSL_INVALID, "纵向合并 (UNION) 模式至少需要配置 2 张源表");
            }
            for (int i = 0; i < unions.size(); i++) {
                MappingJobDsl.UnionSourceSpec u = unions.get(i);
                if (isBlank(u.getTable())) {
                    throw new BizException(ErrorCode.DSL_INVALID, "纵向合并第 " + (i + 1) + " 张源表未选择表名");
                }
                if (!isBlank(u.getWhereClause())) {
                    SourceSqlBuilder.validateReadOnlyFragment(u.getWhereClause(), "unionSources[].whereClause");
                }
            }
            List<MappingJobDsl.UnionColumnSpec> unionCols = src.getUnionColumns();
            if (unionCols != null && !unionCols.isEmpty()) {
                Set<String> seenOutAliases = new HashSet<String>();
                for (int c = 0; c < unionCols.size(); c++) {
                    MappingJobDsl.UnionColumnSpec uc = unionCols.get(c);
                    String alias = uc.getOutputAlias() != null ? uc.getOutputAlias().trim() : "";
                    if (alias.isEmpty() || !IDENTIFIER_PATTERN.matcher(alias).matches()) {
                        throw new BizException(ErrorCode.DSL_INVALID, "纵向合并第 " + (c + 1) + " 个输出列名「" + alias + "」不合法");
                    }
                    if (!seenOutAliases.add(alias.toLowerCase())) {
                        throw new BizException(ErrorCode.DSL_INVALID, "纵向合并输出列名「" + alias + "」重复");
                    }
                    if (uc.getCells() == null || uc.getCells().size() != unions.size()) {
                        throw new BizException(ErrorCode.DSL_INVALID, "纵向合并输出列「" + alias + "」的源表绑定数量与源表数不一致，请重新打开字段对齐工作台确认");
                    }
                }
            } else {
                Integer expectedCols = null;
                for (int i = 0; i < unions.size(); i++) {
                    MappingJobDsl.UnionSourceSpec u = unions.get(i);
                    if (u.getSelectColumns() != null && !u.getSelectColumns().isEmpty()) {
                        if (expectedCols == null) {
                            expectedCols = u.getSelectColumns().size();
                        } else if (!expectedCols.equals(u.getSelectColumns().size())) {
                            throw new BizException(ErrorCode.DSL_INVALID, "纵向合并各源表勾选的对齐列数量不一致（" + expectedCols + " vs " + u.getSelectColumns().size() + "）");
                        }
                    }
                }
            }
        } else if ("CUSTOM_SQL".equals(srcMode)) {
            String sql = src.getCustomSql();
            if (isBlank(sql)) {
                throw new BizException(ErrorCode.DSL_INVALID, "自定义 SQL 不能为空");
            }
            SourceSqlBuilder.validateReadOnlySql(sql, "CUSTOM_SQL", "自定义 SQL 必须以 SELECT 或 WITH 开头且为单条只读查询");
        }

        // 2. Context variables
        validateLookupSqlSecurity(dsl);
        if (dsl.getContextVars() != null) {
            Set<String> seenVars = new HashSet<String>();
            for (int i = 0; i < dsl.getContextVars().size(); i++) {
                MappingJobDsl.ContextVarSpec cv = dsl.getContextVars().get(i);
                String name = cv.getName() != null ? cv.getName().trim() : "";
                if (name.isEmpty() || !IDENTIFIER_PATTERN.matcher(name).matches()) {
                    throw new BizException(ErrorCode.DSL_INVALID, "第 " + (i + 1) + " 个公共临时变量名「" + name + "」不合法");
                }
                if (!seenVars.add(name.toLowerCase())) {
                    throw new BizException(ErrorCode.DSL_INVALID, "公共临时变量名「$ctx." + name + "」重复");
                }
                if (isBlank(cv.getExpr())) {
                    throw new BizException(ErrorCode.DSL_INVALID, "公共临时变量「$ctx." + name + "」公式不能为空");
                }
                TransformEngine.ExprValidationResult vr = exprValidator.validateExpression(cv.getExpr(), "expr");
                if (!vr.isValid()) {
                    throw new BizException(ErrorCode.DSL_INVALID, "公共临时变量「$ctx." + name + "」" + vr.getMessage());
                }
                List<String> cvLookupErrs = TransformEngine.validateLookupCallsInExpr(cv.getExpr());
                if (!cvLookupErrs.isEmpty()) {
                    throw new BizException(ErrorCode.DSL_INVALID, "公共临时变量「$ctx." + name + "」" + cvLookupErrs.get(0));
                }
            }
        }

        // 3. ID mapping output
        MappingJobDsl.IdMappingOutputSpec idOut = dsl.getIdMappingOutput();
        if (idOut != null && idOut.isEnabled()) {
            if (isBlank(idOut.getDomain()) || isBlank(idOut.getOldKeyExpr()) || isBlank(idOut.getNewKeyExpr())) {
                throw new BizException(ErrorCode.DSL_INVALID, "启用「记录新旧主键对照」时，分组名、老主键和新主键均不能为空");
            }
            TransformEngine.ExprValidationResult oldRes = exprValidator.validateExpression(idOut.getOldKeyExpr(), "expr");
            if (!oldRes.isValid()) {
                throw new BizException(ErrorCode.DSL_INVALID, "新旧主键对照「老主键」" + oldRes.getMessage());
            }
            List<String> oldLookupErrs = TransformEngine.validateLookupCallsInExpr(idOut.getOldKeyExpr());
            if (!oldLookupErrs.isEmpty()) {
                throw new BizException(ErrorCode.DSL_INVALID, "新旧主键对照「老主键」" + oldLookupErrs.get(0));
            }
            TransformEngine.ExprValidationResult newRes = exprValidator.validateExpression(idOut.getNewKeyExpr(), "expr");
            if (!newRes.isValid()) {
                throw new BizException(ErrorCode.DSL_INVALID, "新旧主键对照「新主键」" + newRes.getMessage());
            }
            List<String> newLookupErrs = TransformEngine.validateLookupCallsInExpr(idOut.getNewKeyExpr());
            if (!newLookupErrs.isEmpty()) {
                throw new BizException(ErrorCode.DSL_INVALID, "新旧主键对照「新主键」" + newLookupErrs.get(0));
            }
        }

        // 4. Target tables & field mappings
        Set<String> seenTables = new HashSet<String>();
        for (int tIdx = 0; tIdx < dsl.getTargets().size(); tIdx++) {
            MappingJobDsl.TargetTableSpec t = dsl.getTargets().get(tIdx);
            String tLabel = !isBlank(t.getTable()) ? t.getTable().trim() : ("目标表 #" + (tIdx + 1));
            if (isBlank(t.getTable())) {
                throw new BizException(ErrorCode.DSL_INVALID, "第 " + (tIdx + 1) + " 张目标表未选择表名");
            }
            String tblKey = t.getTable().trim().toLowerCase();
            if (!seenTables.add(tblKey) && t.getWriteStrategy() != null
                    && "TRUNCATE".equalsIgnoreCase(t.getWriteStrategy().getPreCleanMode())) {
                throw new BizException(ErrorCode.DSL_INVALID, "目标表「" + tLabel + "」被重复配置且后续分表勾选了「先清空目标表」，会清空前序写入数据");
            }

            if (!isBlank(t.getRouteCondition())) {
                TransformEngine.ExprValidationResult rcRes = exprValidator.validateExpression(t.getRouteCondition(), "condition");
                if (!rcRes.isValid()) {
                    throw new BizException(ErrorCode.DSL_INVALID, "目标表「" + tLabel + "」条件写入" + rcRes.getMessage());
                }
                List<String> rcLookupErrs = TransformEngine.validateLookupCallsInExpr(t.getRouteCondition());
                if (!rcLookupErrs.isEmpty()) {
                    throw new BizException(ErrorCode.DSL_INVALID, "目标表「" + tLabel + "」条件写入" + rcLookupErrs.get(0));
                }
            }

            if (t.getRowExplode() != null && t.getRowExplode().isEnabled()) {
                MappingJobDsl.RowExplodeSpec exp = t.getRowExplode();
                if (exp.getSourceCols() == null || exp.getSourceCols().isEmpty() || isBlank(exp.getSourceCols().get(0))) {
                    throw new BizException(ErrorCode.DSL_INVALID, "目标表「" + tLabel + "」启用拆行时必须选择要拆分的列");
                }
                if ("SPLIT_STR".equalsIgnoreCase(exp.getMode()) && (exp.getDelimiter() == null || exp.getDelimiter().isEmpty())) {
                    throw new BizException(ErrorCode.DSL_INVALID, "目标表「" + tLabel + "」启用拆行时分隔符不能为空");
                }
                String alias = exp.getItemAlias() != null ? exp.getItemAlias().trim() : "";
                if (alias.isEmpty() || !IDENTIFIER_PATTERN.matcher(alias).matches()) {
                    throw new BizException(ErrorCode.DSL_INVALID, "目标表「" + tLabel + "」拆行别名「" + alias + "」不合法");
                }
                if (sourceAliases.contains(alias.toLowerCase())) {
                    throw new BizException(ErrorCode.DSL_INVALID, "目标表「" + tLabel + "」拆行别名「" + alias + "」与源表别名冲突");
                }
            }

            List<MappingJobDsl.FieldMappingSpec> fms = t.getFieldMappings();
            if (fms == null || fms.isEmpty()) {
                throw new BizException(ErrorCode.DSL_INVALID, "目标表「" + tLabel + "」至少需要配置 1 条已指定目标列的有效字段映射");
            }
            Map<String, Integer> seenTargetCols = new HashMap<String, Integer>();
            int validTargetColCount = 0;
            for (int rIdx = 0; rIdx < fms.size(); rIdx++) {
                MappingJobDsl.FieldMappingSpec fm = fms.get(rIdx);
                int rowNum = rIdx + 1;
                if (fm != null && !isBlank(fm.getExpr())) {
                    List<String> fmLookupErrs = TransformEngine.validateLookupCallsInExpr(fm.getExpr());
                    if (!fmLookupErrs.isEmpty()) {
                        String colDesc = MappingJobDsl.hasTargetCol(fm) ? fm.getTargetCol().trim() : "待评估占位行";
                        throw new BizException(ErrorCode.DSL_INVALID,
                                "目标表「" + tLabel + "」第 " + rowNum + " 行（" + colDesc + "）" + fmLookupErrs.get(0));
                    }
                }
                if (!MappingJobDsl.hasTargetCol(fm)) {
                    // Placeholder row with blank targetCol (e.g. legacy source column pending evaluation):
                    // lookup SQL safety was already enforced above; skip normal blocking validation so drafts can be saved cleanly.
                    continue;
                }
                validTargetColCount++;
                String colKey = fm.getTargetCol().trim().toLowerCase();
                Integer prevRow = seenTargetCols.put(colKey, rowNum);
                if (prevRow != null) {
                    throw new BizException(ErrorCode.DSL_INVALID,
                            "目标表「" + tLabel + "」的目标列「" + fm.getTargetCol() + "」重复映射（第 " + prevRow + " 行与第 " + rowNum + " 行）");
                }
                String mode = fm.getMode() != null ? fm.getMode().toUpperCase() : "DIRECT";
                if ("DIRECT".equals(mode) || "TRANSFORM".equals(mode)) {
                    if (isBlank(fm.getSourceCol())) {
                        throw new BizException(ErrorCode.DSL_INVALID,
                                "目标表「" + tLabel + "」第 " + rowNum + " 行（" + fm.getTargetCol() + "）未选择老表来源列");
                    }
                } else if ("DICT".equals(mode)) {
                    if (isBlank(fm.getSourceCol())) {
                        throw new BizException(ErrorCode.DSL_INVALID,
                                "目标表「" + tLabel + "」第 " + rowNum + " 行（" + fm.getTargetCol() + "）字典翻译缺少来源列");
                    }
                    if (isBlank(fm.getDictCode())) {
                        throw new BizException(ErrorCode.DSL_INVALID,
                                "目标表「" + tLabel + "」第 " + rowNum + " 行（" + fm.getTargetCol() + "）未选择字典码表");
                    }
                    if (availableDictCodesUpper != null
                            && !availableDictCodesUpper.contains(fm.getDictCode().trim().toUpperCase())) {
                        throw new BizException(ErrorCode.DSL_INVALID,
                                "目标表「" + tLabel + "」第 " + rowNum + " 行（" + fm.getTargetCol() + "）引用的字典码表「"
                                        + fm.getDictCode().trim() + "」不存在，请先在码表管理中创建");
                    }
                } else if ("EXPR".equals(mode)) {
                    if (isBlank(fm.getExpr())) {
                        throw new BizException(ErrorCode.DSL_INVALID,
                                "目标表「" + tLabel + "」第 " + rowNum + " 行（" + fm.getTargetCol() + "）自定义公式不能为空");
                    }
                    TransformEngine.ExprValidationResult exRes = exprValidator.validateExpression(fm.getExpr(), "expr");
                    if (!exRes.isValid()) {
                        throw new BizException(ErrorCode.DSL_INVALID,
                                "目标表「" + tLabel + "」第 " + rowNum + " 行（" + fm.getTargetCol() + "）" + exRes.getMessage());
                    }
                    if (availableDictCodesUpper != null) {
                        Set<String> exprDicts = new LinkedHashSet<String>();
                        collectDictCallsFromExpr(fm.getExpr(), exprDicts);
                        for (String dc : exprDicts) {
                            if (!availableDictCodesUpper.contains(dc)) {
                                throw new BizException(ErrorCode.DSL_INVALID,
                                        "目标表「" + tLabel + "」第 " + rowNum + " 行（" + fm.getTargetCol() + "）表达式中引用的字典码表「"
                                                + dc + "」不存在");
                            }
                        }
                    }
                }
            }
            if (validTargetColCount == 0) {
                throw new BizException(ErrorCode.DSL_INVALID, "目标表「" + tLabel + "」至少需要配置 1 条已指定目标列的有效字段映射");
            }

            // Validate UPSERT / SKIP_DUPLICATE targets have PK columns available
            if (t.getWriteStrategy() != null) {
                String wm = t.getWriteStrategy().getWriteMode() != null
                        ? t.getWriteStrategy().getWriteMode().trim().toUpperCase() : "";
                if ("UPSERT".equals(wm) || "SKIP_DUPLICATE".equals(wm)) {
                    boolean hasExplicitPk = t.getPkStrategy() != null && !isBlank(t.getPkStrategy().getPkColumn());
                    TableMeta tm = targetMetaByTableLower != null ? targetMetaByTableLower.get(tblKey) : null;
                    boolean hasMetaPk = tm != null && tm.getPrimaryKeys() != null && !tm.getPrimaryKeys().isEmpty();
                    if (tm != null && !hasMetaPk && !hasExplicitPk) {
                        throw new BizException(ErrorCode.DSL_INVALID,
                                "目标表「" + tLabel + "」配置了 " + wm
                                        + " 模式，但目标表无主键且未配置主键策略列，请先指定主键或切换为 AUTO / JDBC_BATCH 模式");
                    }
                    if (hasExplicitPk && !seenTargetCols.containsKey(t.getPkStrategy().getPkColumn().trim().toLowerCase())) {
                        throw new BizException(ErrorCode.DSL_INVALID,
                                "目标表「" + tLabel + "」配置了 " + wm + " 模式，但主键列「"
                                        + t.getPkStrategy().getPkColumn().trim() + "」未包含在字段映射中");
                    }
                }
            }

            // Validate enabled Post-SQLs strictly (single safe DML/ANALYZE statement only)
            validateTargetPostSqlsStatic(t, tLabel);
        }

        // 5. Same-table target field derivation ($tgt.<COL>) DAG & scope validation
        TransformEngine.TargetDependencyResult targetDepRes = TransformEngine.validateDslTargetDependencies(dsl);
        if (targetDepRes != null && !targetDepRes.isValid()) {
            throw new BizException(ErrorCode.DSL_INVALID, targetDepRes.getFirstError());
        }
    }

    /**
     * Static read-only SQL & literal-first-arg security audit for all sourceSql/sourceRow/targetSql/targetRow
     * invocations across contextVars, idMappingOutput, routeCondition, and fieldMappings (including placeholder rows).
     * Enforced on POST /api/jobs, PUT /api/jobs/{id}, and forceSave so malicious write SQL can never be persisted.
     */
    public static void validateLookupSqlSecurity(MappingJobDsl dsl) {
        if (dsl == null) {
            return;
        }
        if (dsl.getContextVars() != null) {
            for (int i = 0; i < dsl.getContextVars().size(); i++) {
                MappingJobDsl.ContextVarSpec cv = dsl.getContextVars().get(i);
                if (cv == null || isBlank(cv.getExpr())) {
                    continue;
                }
                List<String> errs = TransformEngine.validateLookupCallsInExpr(cv.getExpr());
                if (!errs.isEmpty()) {
                    String name = !isBlank(cv.getName()) ? cv.getName().trim() : ("#" + (i + 1));
                    throw new BizException(ErrorCode.DSL_INVALID, "公共临时变量「$ctx." + name + "」" + errs.get(0));
                }
            }
        }
        MappingJobDsl.IdMappingOutputSpec idOut = dsl.getIdMappingOutput();
        if (idOut != null && idOut.isEnabled()) {
            if (!isBlank(idOut.getOldKeyExpr())) {
                List<String> errs = TransformEngine.validateLookupCallsInExpr(idOut.getOldKeyExpr());
                if (!errs.isEmpty()) {
                    throw new BizException(ErrorCode.DSL_INVALID, "新旧主键对照「老主键」" + errs.get(0));
                }
            }
            if (!isBlank(idOut.getNewKeyExpr())) {
                List<String> errs = TransformEngine.validateLookupCallsInExpr(idOut.getNewKeyExpr());
                if (!errs.isEmpty()) {
                    throw new BizException(ErrorCode.DSL_INVALID, "新旧主键对照「新主键」" + errs.get(0));
                }
            }
        }
        if (dsl.getTargets() != null) {
            for (int tIdx = 0; tIdx < dsl.getTargets().size(); tIdx++) {
                MappingJobDsl.TargetTableSpec t = dsl.getTargets().get(tIdx);
                if (t == null) {
                    continue;
                }
                String tLabel = !isBlank(t.getTable()) ? t.getTable().trim()
                        : (!isBlank(t.getTargetId()) ? t.getTargetId().trim() : ("目标表 #" + (tIdx + 1)));
                if (!isBlank(t.getRouteCondition())) {
                    List<String> rcErrs = TransformEngine.validateLookupCallsInExpr(t.getRouteCondition());
                    if (!rcErrs.isEmpty()) {
                        throw new BizException(ErrorCode.DSL_INVALID, "目标表「" + tLabel + "」条件写入" + rcErrs.get(0));
                    }
                }
                if (t.getFieldMappings() != null) {
                    for (int rIdx = 0; rIdx < t.getFieldMappings().size(); rIdx++) {
                        MappingJobDsl.FieldMappingSpec fm = t.getFieldMappings().get(rIdx);
                        if (fm == null || isBlank(fm.getExpr())) {
                            continue;
                        }
                        List<String> fmErrs = TransformEngine.validateLookupCallsInExpr(fm.getExpr());
                        if (!fmErrs.isEmpty()) {
                            String colDesc = MappingJobDsl.hasTargetCol(fm) ? fm.getTargetCol().trim() : "待评估占位行";
                            throw new BizException(ErrorCode.DSL_INVALID,
                                    "目标表「" + tLabel + "」第 " + (rIdx + 1) + " 行（" + colDesc + "）" + fmErrs.get(0));
                        }
                    }
                }
            }
        }
    }

    /**
     * Static safety check for all enabled target-table Post-SQLs (used by both strict DSL validation and POST /api/jobs).
     */
    public static void validatePostSqlsStatic(MappingJobDsl dsl) {
        if (dsl == null || dsl.getTargets() == null) {
            return;
        }
        for (int tIdx = 0; tIdx < dsl.getTargets().size(); tIdx++) {
            MappingJobDsl.TargetTableSpec t = dsl.getTargets().get(tIdx);
            if (t == null) {
                continue;
            }
            String tLabel = !isBlank(t.getTable()) ? t.getTable().trim()
                    : (!isBlank(t.getTargetId()) ? t.getTargetId().trim() : ("目标表 #" + (tIdx + 1)));
            validateTargetPostSqlsStatic(t, tLabel);
        }
    }

    private static void validateTargetPostSqlsStatic(MappingJobDsl.TargetTableSpec t, String tLabel) {
        if (t == null || t.getPostSqls() == null) {
            return;
        }
        for (int pIdx = 0; pIdx < t.getPostSqls().size(); pIdx++) {
            MappingJobDsl.PostSqlSpec ps = t.getPostSqls().get(pIdx);
            if (ps == null || !ps.isEnabled()) {
                continue;
            }
            String stepLabel = !isBlank(ps.getName()) ? ps.getName().trim() : ("#" + (pIdx + 1));
            String phaseLabel = "PRE".equals(MappingJobDsl.normalizePostSqlPhase(ps.getPhase()))
                    ? "迁前清洗 SQL" : "迁后清洗 SQL";
            PostSqlExecutor.PostSqlValidateResult pvr = PostSqlExecutor.validateStatic(ps.getSql());
            if (!pvr.isValid()) {
                throw new BizException(ErrorCode.DSL_INVALID,
                        "目标表「" + tLabel + "」" + phaseLabel + "「" + stepLabel + "」校验未通过：" + pvr.getError());
            }
        }
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    public MappingJobDsl parseDsl(String dslJson) {
        try {
            return objectMapper.readValue(dslJson, MappingJobDsl.class);
        } catch (Exception e) {
            throw new BizException(ErrorCode.DSL_INVALID, "映射 DSL JSON 格式无效: " + e.getMessage(), e);
        }
    }

    public BatchPreviewResult batchPreview(Long projectId) {
        return batchPreview(projectId, false);
    }

    public BatchPreviewResult batchPreview(Long projectId, boolean forceRefresh) {
        MigProject project = projectService.getById(projectId);
        if (forceRefresh) {
            if (project.getSourceDsId() != null) {
                metadataService.evictDatasourceCache(project.getSourceDsId());
            }
            if (project.getTargetDsId() != null) {
                metadataService.evictDatasourceCache(project.getTargetDsId());
            }
        }
        List<TableSummary> srcTables;
        List<TableSummary> tgtTables;
        if (sharedIoExecutor != null) {
            try {
                Future<List<TableSummary>> fSrc = sharedIoExecutor.submit(
                        () -> metadataService.listTables(project.getSourceDsId(), project.getSourceSchema(), forceRefresh));
                Future<List<TableSummary>> fTgt = sharedIoExecutor.submit(
                        () -> metadataService.listTables(project.getTargetDsId(), project.getTargetSchema(), forceRefresh));
                srcTables = fSrc.get();
                tgtTables = fTgt.get();
            } catch (Exception e) {
                srcTables = metadataService.listTables(project.getSourceDsId(), project.getSourceSchema(), forceRefresh);
                tgtTables = metadataService.listTables(project.getTargetDsId(), project.getTargetSchema(), forceRefresh);
            }
        } else {
            srcTables = metadataService.listTables(project.getSourceDsId(), project.getSourceSchema(), forceRefresh);
            tgtTables = metadataService.listTables(project.getTargetDsId(), project.getTargetSchema(), forceRefresh);
        }
        List<ParsedJobSnapshot> snapshots = listParsedJobsCached(projectId);

        Set<String> allSourceNamesLower = new HashSet<String>();
        for (TableSummary s : srcTables) {
            if (s.getTableName() != null) {
                allSourceNamesLower.add(s.getTableName().trim().toLowerCase());
            }
        }

        // Unified with CoverageAuditService: detect SINGLE, JOIN, UNION, and CUSTOM_SQL source tables (using cached parsed DSLs)
        Set<String> existingSourceTables = new HashSet<String>();
        for (ParsedJobSnapshot job : snapshots) {
            if (job.getDsl() == null) continue;
            try {
                existingSourceTables.addAll(CoverageAuditService.extractSourceTableRoles(job.getDsl(), allSourceNamesLower).keySet());
            } catch (Exception ignored) {
            }
        }
        Set<String> ignoredTables = CoverageAuditService.extractIgnoredTableKeys(project.getGlobalConfigJson(), objectMapper);

        List<TableSummary> validSrc = new ArrayList<TableSummary>();
        List<SmartMetadataMatcher.MatchItem> srcItems = new ArrayList<SmartMetadataMatcher.MatchItem>();
        for (TableSummary s : srcTables) {
            if (s.getTableName() == null) continue;
            validSrc.add(s);
            srcItems.add(new SmartMetadataMatcher.MatchItem(s.getTableName(), s.getTableName(), s.getComment(), null));
        }

        List<SmartMetadataMatcher.MatchItem> tgtItems = new ArrayList<SmartMetadataMatcher.MatchItem>();
        for (TableSummary t : tgtTables) {
            if (t.getTableName() == null) continue;
            tgtItems.add(new SmartMetadataMatcher.MatchItem(t.getTableName(), t.getTableName(), t.getComment(), null));
        }

        SmartMetadataMatcher.BatchMatchOutcome outcome = SmartMetadataMatcher.matchAll(
                srcItems, tgtItems, SmartMetadataMatcher.Mode.TABLE,
                SmartMetadataMatcher.TABLE_AUTO_THRESHOLD,
                SmartMetadataMatcher.TABLE_CANDIDATE_THRESHOLD,
                3);

        List<BatchPreviewItem> items = new ArrayList<BatchPreviewItem>();
        for (int i = 0; i < validSrc.size(); i++) {
            TableSummary s = validSrc.get(i);
            String tblLower = s.getTableName().trim().toLowerCase();
            boolean mapped = existingSourceTables.contains(tblLower);
            BatchPreviewItem item = new BatchPreviewItem();
            item.setSourceTable(s.getTableName());
            item.setSourceComment(s.getComment());
            item.setEstimatedRows(s.getEstimatedRows());
            item.setAlreadyMapped(mapped);
            item.setIgnored(!mapped && ignoredTables.contains(tblLower));

            SmartMetadataMatcher.CandidateMatch best = outcome.getBestBySource().get(i);
            if (best != null) {
                item.setMatchedTargetTable(best.getTargetName());
                item.setMatchReason(best.getReason());
                item.setMatchScore(best.getScore());
                item.setMatchDetail(best.getDetail());
            } else {
                item.setMatchReason("UNMATCHED");
                item.setMatchScore(0);
            }

            List<SmartMetadataMatcher.CandidateMatch> cands = outcome.getTopCandidatesBySource().get(i);
            if (cands != null && !cands.isEmpty()) {
                List<TableCandidateVo> voList = new ArrayList<TableCandidateVo>(cands.size());
                for (SmartMetadataMatcher.CandidateMatch c : cands) {
                    TableCandidateVo vo = new TableCandidateVo();
                    vo.setTableName(c.getTargetName());
                    vo.setComment(c.getTargetComment());
                    vo.setScore(c.getScore());
                    vo.setReason(c.getReason());
                    vo.setDetail(c.getDetail());
                    voList.add(vo);
                }
                item.setCandidates(voList);
            }
            items.add(item);
        }

        BatchPreviewResult res = new BatchPreviewResult();
        res.setItems(items);
        res.setTargetTables(tgtTables);
        return res;
    }

    public BatchGenerateResult batchGenerate(Long projectId, BatchGenerateReq req) {
        if (req == null || req.getItems() == null || req.getItems().isEmpty()) {
            throw new BizException(ErrorCode.INVALID_PARAM, "请至少选择一张需要生成任务的表");
        }
        MigProject project = projectService.getById(projectId);
        String writeMode = !isBlank(req.getWriteMode()) ? req.getWriteMode().trim().toUpperCase() : "AUTO";
        String preCleanMode = !isBlank(req.getPreCleanMode()) ? req.getPreCleanMode().trim().toUpperCase() : "NONE";
        int batchSize = req.getBatchSize() != null && req.getBatchSize() > 0 ? req.getBatchSize() : 5000;

        BatchGenerateResult result = new BatchGenerateResult();
        Set<String> usedNames = new HashSet<String>();
        for (MigMappingJob existing : listSummaryByProject(projectId)) {
            if (existing.getJobName() != null) {
                usedNames.add(existing.getJobName().trim().toLowerCase());
            }
        }

        // Batch catalog metadata prefetch (1-2 SQL queries per datasource instead of N*6 sequential queries)
        Map<String, TableMeta> prefetchedSrc = new ConcurrentHashMap<String, TableMeta>();
        Map<String, TableMeta> prefetchedTgt = new ConcurrentHashMap<String, TableMeta>();
        prefetchTableMetas(project, req.getItems(), prefetchedSrc, prefetchedTgt);

        List<MigMappingJob> jobsToInsert = new ArrayList<MigMappingJob>(req.getItems().size());
        List<MappingJobDsl> dslsToInsert = new ArrayList<MappingJobDsl>(req.getItems().size());
        List<MigMappingSnapshot> snapsToInsert = new ArrayList<MigMappingSnapshot>(req.getItems().size());
        // 0 = normal ready job, 1 = 0-field skeleton (NEED_FIELDS), 2 = no-target skeleton (NEED_TARGET)
        List<Integer> jobKinds = new ArrayList<Integer>(req.getItems().size());
        LocalDateTime batchNow = LocalDateTime.now();

        for (BatchGenerateItem item : req.getItems()) {
            if (item == null || isBlank(item.getSourceTable())) {
                result.setSkippedCount(result.getSkippedCount() + 1);
                continue;
            }
            String srcTableTrimmed = item.getSourceTable().trim();
            boolean hasTarget = !isBlank(item.getTargetTable());
            String tgtTableTrimmed = hasTarget ? item.getTargetTable().trim() : "";
            String itemLabel = hasTarget ? (srcTableTrimmed + " → " + tgtTableTrimmed) : srcTableTrimmed;
            try {
                TableMeta srcMeta = prefetchedSrc.get(srcTableTrimmed);
                if (srcMeta == null) {
                    srcMeta = metadataService.inspectTable(project.getSourceDsId(), project.getSourceSchema(), srcTableTrimmed);
                }
                if (srcMeta == null || srcMeta.getColumns() == null || srcMeta.getColumns().isEmpty()) {
                    result.setFailedCount(result.getFailedCount() + 1);
                    result.getErrors().add(itemLabel + ": 源表不存在或未读取到任何字段");
                    continue;
                }

                MappingJobDsl dsl = new MappingJobDsl();
                MappingJobDsl.TableRef base = new MappingJobDsl.TableRef();
                base.setAlias("t0");
                base.setSchema(project.getSourceSchema());
                base.setTable(srcTableTrimmed);
                base.setPkColumns(srcMeta.getPrimaryKeys() != null ? srcMeta.getPrimaryKeys() : new ArrayList<String>());

                MappingJobDsl.SourceSpec srcSpec = new MappingJobDsl.SourceSpec();
                srcSpec.setMode("SINGLE");
                srcSpec.setBaseTable(base);
                dsl.setSource(srcSpec);

                MappingJobDsl.TargetTableSpec tgtSpec = new MappingJobDsl.TargetTableSpec();
                tgtSpec.setTargetId("tgt_1");
                tgtSpec.setSchema(project.getTargetSchema());

                MappingJobDsl.PkStrategySpec pkSpec = new MappingJobDsl.PkStrategySpec();
                pkSpec.setMode("KEEP_SOURCE");

                MappingJobDsl.WriteStrategySpec ws = new MappingJobDsl.WriteStrategySpec();
                ws.setWriteMode(writeMode);
                ws.setPreCleanMode(preCleanMode);
                ws.setBatchSize(batchSize);
                tgtSpec.setWriteStrategy(ws);

                int jobKind;
                int enabledFlag;
                String baseJobName;
                String changeNote;
                String warningMsg = null;

                if (!hasTarget) {
                    // Case 1: No-target skeleton (NEED_TARGET) — disabled draft so full batch run won't break
                    tgtSpec.setTable("");
                    tgtSpec.setPkStrategy(pkSpec);
                    tgtSpec.setFieldMappings(new ArrayList<MappingJobDsl.FieldMappingSpec>());
                    dsl.getTargets().add(tgtSpec);

                    jobKind = 2;
                    enabledFlag = 0;
                    baseJobName = !isBlank(item.getJobName())
                            ? item.getJobName().trim()
                            : (srcTableTrimmed + "（待选目标表）");
                    changeNote = "整库批量生成骨架（未指定目标表，待手工选择目标表与字段）";
                } else {
                    TableMeta tgtMeta = prefetchedTgt.get(tgtTableTrimmed);
                    if (tgtMeta == null) {
                        tgtMeta = metadataService.inspectTable(project.getTargetDsId(), project.getTargetSchema(), tgtTableTrimmed);
                    }
                    if (tgtMeta == null || tgtMeta.getColumns() == null || tgtMeta.getColumns().isEmpty()) {
                        result.setFailedCount(result.getFailedCount() + 1);
                        result.getErrors().add(itemLabel
                                + ": 目标表在目标库中不存在或无可用字段，请先执行结构迁移(DDL)建表");
                        continue;
                    }

                    tgtSpec.setTable(tgtTableTrimmed);
                    if (tgtMeta.getPrimaryKeys() != null && !tgtMeta.getPrimaryKeys().isEmpty()) {
                        pkSpec.setPkColumn(tgtMeta.getPrimaryKeys().get(0));
                    }
                    tgtSpec.setPkStrategy(pkSpec);

                    List<ColBrief> srcBriefs = new ArrayList<ColBrief>();
                    for (ColumnMeta c : srcMeta.getColumns()) {
                        ColBrief b = new ColBrief();
                        b.setName("t0." + c.getName());
                        b.setComment(c.getComment());
                        b.setCanonicalType(c.getCanonicalType() != null ? c.getCanonicalType().name() : null);
                        srcBriefs.add(b);
                    }
                    List<ColBrief> tgtBriefs = new ArrayList<ColBrief>();
                    for (ColumnMeta c : tgtMeta.getColumns()) {
                        ColBrief b = new ColBrief();
                        b.setName(c.getName());
                        b.setComment(c.getComment());
                        b.setCanonicalType(c.getCanonicalType() != null ? c.getCanonicalType().name() : null);
                        tgtBriefs.add(b);
                    }
                    List<AutoMatchPair> matched = autoMatch(srcBriefs, tgtBriefs, srcTableTrimmed, tgtTableTrimmed);

                    baseJobName = !isBlank(item.getJobName())
                            ? item.getJobName().trim()
                            : (srcTableTrimmed + " → " + tgtTableTrimmed);

                    if (matched.isEmpty()) {
                        // Case 2: 0-field skeleton (NEED_FIELDS) — disabled draft for manual field configuration
                        tgtSpec.setFieldMappings(new ArrayList<MappingJobDsl.FieldMappingSpec>());
                        dsl.getTargets().add(tgtSpec);

                        jobKind = 1;
                        enabledFlag = 0;
                        changeNote = "整库批量生成骨架（0 个自动匹配字段，待手工配置映射）";
                    } else {
                        // Case 3: Matched fields (READY) — enabled standard 1:1 job
                        int fuzzyColCount = 0;
                        for (AutoMatchPair pair : matched) {
                            if (pair.getScore() != null && pair.getScore() < SmartMetadataMatcher.TABLE_HIGH_CONFIDENCE) {
                                fuzzyColCount++;
                            }
                        }

                        Map<String, ColumnMeta> tgtColByName = new HashMap<String, ColumnMeta>();
                        for (ColumnMeta c : tgtMeta.getColumns()) {
                            tgtColByName.put(c.getName().toLowerCase(), c);
                        }
                        boolean enableNullFallback = req.getDefaultNullFallback() == null || req.getDefaultNullFallback().booleanValue();

                        List<MappingJobDsl.FieldMappingSpec> fieldMappings = new ArrayList<MappingJobDsl.FieldMappingSpec>();
                        for (AutoMatchPair pair : matched) {
                            MappingJobDsl.FieldMappingSpec fm = new MappingJobDsl.FieldMappingSpec();
                            fm.setTargetCol(pair.getTargetCol());
                            fm.setMode("DIRECT");
                            fm.setSourceCol(pair.getSourceCol());
                            fm.setOnExceedLen("ERROR");
                            if (enableNullFallback) {
                                ColumnMeta tCol = tgtColByName.get(pair.getTargetCol().toLowerCase());
                                if (tCol != null && !tCol.isNullable() && !tCol.isPrimaryKey()
                                        && isBlank(tCol.getDefaultValue()) && !tCol.isAutoIncrement()) {
                                    fm.getTransforms().add("NULL_TO_DEFAULT");
                                }
                            }
                            fieldMappings.add(fm);
                        }
                        tgtSpec.setFieldMappings(fieldMappings);
                        dsl.getTargets().add(tgtSpec);

                        jobKind = 0;
                        enabledFlag = 1;
                        changeNote = "整库批量生成 1:1 映射（匹配字段 " + fieldMappings.size() + " 个"
                                + (fuzzyColCount > 0 ? "，含模糊推荐 " + fuzzyColCount + " 个" : "") + "）";
                        if (fuzzyColCount > 0) {
                            warningMsg = ": 包含 " + fuzzyColCount + " 个模糊/注释推荐字段，建议执行前抽检确认";
                        }
                    }
                }

                String finalJobName = baseJobName;
                int suffix = 2;
                while (usedNames.contains(finalJobName.toLowerCase())) {
                    finalJobName = baseJobName + " (" + suffix++ + ")";
                }
                usedNames.add(finalJobName.toLowerCase());

                String jobCode = "JOB_" + System.currentTimeMillis() + "_"
                        + UUID.randomUUID().toString().substring(0, 4).toUpperCase();
                dsl.setJobCode(jobCode);
                dsl.setJobName(finalJobName);
                // Compact JSON cuts CLOB payload size by ~40% on remote control-plane DBs
                String dslJson = objectMapper.writeValueAsString(dsl);

                long jobId = IdWorker.getId();
                MigMappingJob job = new MigMappingJob();
                job.setId(jobId);
                job.setProjectId(projectId);
                job.setJobCode(jobCode);
                job.setJobName(finalJobName);
                job.setMappingType("ONE_TO_ONE");
                job.setEnabled(enabledFlag);
                job.setVersion(1);
                job.setDependsOnJson("[]");
                job.setDslJson(dslJson);
                job.setCreatedAt(batchNow);
                job.setUpdatedAt(batchNow);
                job.setDeleted(0);
                jobsToInsert.add(job);
                dslsToInsert.add(dsl);
                jobKinds.add(Integer.valueOf(jobKind));

                MigMappingSnapshot snap = new MigMappingSnapshot();
                snap.setId(IdWorker.getId());
                snap.setJobId(jobId);
                snap.setVersion(1);
                snap.setDslJson(dslJson);
                snap.setChangeNote(changeNote);
                snap.setCreatedBy("admin");
                snap.setCreatedAt(batchNow);
                snapsToInsert.add(snap);

                if (jobKind == 2) {
                    result.getWarnings().add(finalJobName + ": 未指定目标表，已创建为停用骨架任务，请在映射编辑器中选择目标表并配置字段");
                } else if (jobKind == 1) {
                    result.getWarnings().add(finalJobName + ": 源表与目标表无自动匹配字段（0 列），已创建为停用骨架任务，请在映射编辑器中手工配置字段映射");
                } else if (warningMsg != null) {
                    result.getWarnings().add(finalJobName + warningMsg);
                }
            } catch (Exception ex) {
                result.setFailedCount(result.getFailedCount() + 1);
                result.getErrors().add(itemLabel + ": " + ex.getMessage());
            }
        }

        // Persist all generated jobs + initial snapshots in a single JDBC batch transaction
        if (!jobsToInsert.isEmpty()) {
            try (SqlSession batchSession = sqlSessionFactory.openSession(ExecutorType.BATCH, false)) {
                try {
                    MigMappingJobMapper batchJobMapper = batchSession.getMapper(MigMappingJobMapper.class);
                    MigMappingSnapshotMapper batchSnapMapper = batchSession.getMapper(MigMappingSnapshotMapper.class);
                    for (int i = 0; i < jobsToInsert.size(); i++) {
                        batchJobMapper.insert(jobsToInsert.get(i));
                        if ((i + 1) % 100 == 0) {
                            batchSession.flushStatements();
                        }
                    }
                    batchSession.flushStatements();
                    for (int i = 0; i < snapsToInsert.size(); i++) {
                        batchSnapMapper.insert(snapsToInsert.get(i));
                        if ((i + 1) % 100 == 0) {
                            batchSession.flushStatements();
                        }
                    }
                    batchSession.flushStatements();
                    batchSession.commit();
                    putCachedJobDslsAfterCommit(projectId, jobsToInsert, dslsToInsert);
                    persistSummaryJsonsAfterCommit(jobsToInsert, dslsToInsert);
                    result.setCreatedCount(jobsToInsert.size());
                    for (int i = 0; i < jobsToInsert.size(); i++) {
                        result.getCreatedJobCodes().add(jobsToInsert.get(i).getJobCode());
                        int k = jobKinds.get(i).intValue();
                        if (k == 1) {
                            result.setEmptyFieldCount(result.getEmptyFieldCount() + 1);
                        } else if (k == 2) {
                            result.setNoTargetCount(result.getNoTargetCount() + 1);
                        }
                    }
                } catch (Exception batchEx) {
                    batchSession.rollback();
                    // Fallback per-row persistence so one bad row does not abort valid rows
                    List<MigMappingJob> okJobs = new ArrayList<MigMappingJob>();
                    List<MappingJobDsl> okDsls = new ArrayList<MappingJobDsl>();
                    for (int i = 0; i < jobsToInsert.size(); i++) {
                        MigMappingJob j = jobsToInsert.get(i);
                        MappingJobDsl d = dslsToInsert.get(i);
                        MigMappingSnapshot s = snapsToInsert.get(i);
                        int k = jobKinds.get(i).intValue();
                        try {
                            jobMapper.insert(j);
                            snapshotMapper.insert(s);
                            okJobs.add(j);
                            okDsls.add(d);
                            result.setCreatedCount(result.getCreatedCount() + 1);
                            result.getCreatedJobCodes().add(j.getJobCode());
                            if (k == 1) {
                                result.setEmptyFieldCount(result.getEmptyFieldCount() + 1);
                            } else if (k == 2) {
                                result.setNoTargetCount(result.getNoTargetCount() + 1);
                            }
                        } catch (Exception rowEx) {
                            result.setFailedCount(result.getFailedCount() + 1);
                            result.getErrors().add(j.getJobName() + ": " + rowEx.getMessage());
                        }
                    }
                    if (!okJobs.isEmpty()) {
                        putCachedJobDslsAfterCommit(projectId, okJobs, okDsls);
                        persistSummaryJsonsAfterCommit(okJobs, okDsls);
                    }
                }
            }
        }
        if (result.getCreatedCount() > 0) {
            invalidateOverviewCache();
        }
        return result;
    }

    private void prefetchTableMetas(MigProject project,
                                    List<BatchGenerateItem> items,
                                    Map<String, TableMeta> srcOut,
                                    Map<String, TableMeta> tgtOut) {
        final Set<String> srcNames = new LinkedHashSet<String>();
        final Set<String> tgtNames = new LinkedHashSet<String>();
        for (BatchGenerateItem item : items) {
            if (item == null) continue;
            if (!isBlank(item.getSourceTable())) srcNames.add(item.getSourceTable().trim());
            if (!isBlank(item.getTargetTable())) tgtNames.add(item.getTargetTable().trim());
        }
        if (srcNames.isEmpty() && tgtNames.isEmpty()) {
            return;
        }
        ExecutorService exec = Executors.newFixedThreadPool(2);
        try {
            Future<?> fSrc = exec.submit(new Runnable() {
                @Override
                public void run() {
                    try {
                        srcOut.putAll(metadataService.inspectTablesBatch(
                                project.getSourceDsId(), project.getSourceSchema(), srcNames));
                    } catch (Exception ignored) {
                    }
                }
            });
            Future<?> fTgt = exec.submit(new Runnable() {
                @Override
                public void run() {
                    try {
                        tgtOut.putAll(metadataService.inspectTablesBatch(
                                project.getTargetDsId(), project.getTargetSchema(), tgtNames));
                    } catch (Exception ignored) {
                    }
                }
            });
            try {
                fSrc.get();
            } catch (Exception ignored) {
            }
            try {
                fTgt.get();
            } catch (Exception ignored) {
            }
        } finally {
            exec.shutdownNow();
        }
    }

    @Data
    public static class ColBrief {
        private String name;
        private String comment;
        private String canonicalType;
    }

    @Data
    public static class AutoMatchPair {
        private String sourceCol;
        private String targetCol;
        private String reason;
        private Integer score;
        private String detail;
        private Integer memoryHits;
        private String suggestedMode;
        private String suggestedDictCode;
        private List<String> suggestedTransforms;
        private String suggestedExpr;
        private String suggestedConstVal;
        private String suggestedDefaultVal;
        private String suggestedOnExceedLen;
    }

    @Data
    public static class ProjectMappingMemoryVo {
        private int analyzedJobs;
        private List<MemoryRecipeVo> templates = new ArrayList<MemoryRecipeVo>();
    }

    @Data
    public static class MemoryRecipeVo {
        private String targetCol;
        private String sourceCol;
        private String mode;
        private String dictCode;
        private String expr;
        private String constVal;
        private String defaultVal;
        private List<String> transforms = new ArrayList<String>();
        private String onExceedLen;
        private int hits;
    }

    @Data
    public static class RecentDirtySamplesVo {
        private Long batchId;
        private Long jobRunId;
        private long totalDirtyRows;
        private Map<String, Integer> errorTypeCounts = new LinkedHashMap<String, Integer>();
        private List<DirtySampleItem> samples = new ArrayList<DirtySampleItem>();
    }

    @Data
    public static class DirtySampleItem {
        private Long id;
        private String targetTable;
        private String stage;
        private String errorType;
        private String errorMsg;
        private Map<String, Object> sourceRow;
    }

    @Data
    public static class TableCandidateVo {
        private String tableName;
        private String comment;
        private Integer score;
        private String reason;
        private String detail;
    }

    @Data
    public static class BatchPreviewItem {
        private String sourceTable;
        private String sourceComment;
        private Long estimatedRows;
        private String matchedTargetTable;
        private String matchReason; // EXACT / PREFIX_NORM / COMMENT_EXACT / COMBINED / COMMENT_FUZZY / NAME_FUZZY / UNMATCHED
        private Integer matchScore;
        private String matchDetail;
        private List<TableCandidateVo> candidates = new ArrayList<TableCandidateVo>();
        private boolean alreadyMapped;
        private boolean ignored;
    }

    @Data
    public static class BatchPreviewResult {
        private List<BatchPreviewItem> items = new ArrayList<BatchPreviewItem>();
        private List<TableSummary> targetTables = new ArrayList<TableSummary>();
    }

    @Data
    public static class BatchGenerateItem {
        private String sourceTable;
        private String targetTable;
        private String jobName;
    }

    @Data
    public static class BatchGenerateReq {
        private List<BatchGenerateItem> items = new ArrayList<BatchGenerateItem>();
        private String writeMode = "AUTO";
        private String preCleanMode = "NONE";
        private Integer batchSize = 5000;
        private Boolean defaultNullFallback = Boolean.TRUE;
    }

    @Data
    public static class BatchGenerateResult {
        private int createdCount;
        private int skippedCount;
        private int failedCount;
        private int emptyFieldCount;
        private int noTargetCount;
        private List<String> createdJobCodes = new ArrayList<String>();
        private List<String> errors = new ArrayList<String>();
        private List<String> warnings = new ArrayList<String>();
    }

    @Data
    public static class JobPageResult {
        private List<MigMappingJob> records = new ArrayList<MigMappingJob>();
        private long total;
        private int page;
        private int pageSize;
        private long totalAll;
        private long enabledAll;
    }

    @Data
    public static class TruncateTargetHit {
        private String jobName;
        private String tableName;
    }

    @Data
    public static class BatchLayoutItem {
        private Long id;
        private String uiLayoutJson;
    }

    /**
     * Exports a single mapping job along with only the code dictionaries referenced by its DSL.
     */
    public Map<String, Object> exportJob(Long jobId) {
        MigMappingJob job = getById(jobId);
        MigProject project = projectService.getById(job.getProjectId());
        return buildJobExportBundle(project, Collections.singletonList(job), true, "SINGLE_JOB");
    }

    /**
     * Exports one or more selected mapping jobs in a project along with their referenced code dictionaries.
     */
    public Map<String, Object> exportJobs(Long projectId, List<Long> jobIds, boolean includeDicts) {
        MigProject project = projectService.getById(projectId);
        if (jobIds == null || jobIds.isEmpty()) {
            throw new BizException(ErrorCode.INVALID_PARAM, "请至少选择 1 个要导出的映射任务");
        }
        List<Long> uniqueIds = new ArrayList<Long>(new LinkedHashSet<Long>(jobIds));
        Map<Long, MigMappingJob> foundMap = new HashMap<Long, MigMappingJob>();
        for (int start = 0; start < uniqueIds.size(); start += 500) {
            List<Long> chunk = uniqueIds.subList(start, Math.min(uniqueIds.size(), start + 500));
            List<MigMappingJob> rows = jobMapper.selectList(
                    new LambdaQueryWrapper<MigMappingJob>()
                            .eq(MigMappingJob::getProjectId, projectId)
                            .in(MigMappingJob::getId, chunk));
            if (rows != null) {
                for (MigMappingJob row : rows) {
                    foundMap.put(row.getId(), row);
                }
            }
        }
        List<MigMappingJob> ordered = new ArrayList<MigMappingJob>();
        for (Long jid : uniqueIds) {
            MigMappingJob j = foundMap.get(jid);
            if (j != null) {
                ordered.add(j);
            }
        }
        if (ordered.isEmpty()) {
            throw new BizException(ErrorCode.NOT_FOUND, "未找到可导出的映射任务");
        }
        String scope = ordered.size() == 1 ? "SINGLE_JOB" : "SELECTED_JOBS";
        return buildJobExportBundle(project, ordered, includeDicts, scope);
    }

    private Map<String, Object> buildJobExportBundle(MigProject project,
                                                     List<MigMappingJob> jobs,
                                                     boolean includeDicts,
                                                     String exportScope) {
        Set<String> referencedDictKeysUpper = new LinkedHashSet<String>();
        List<Map<String, Object>> portableJobs = new ArrayList<Map<String, Object>>(jobs.size());
        for (MigMappingJob j : jobs) {
            if (!isBlank(j.getDslJson())) {
                try {
                    MappingJobDsl dsl = objectMapper.readValue(j.getDslJson(), MappingJobDsl.class);
                    collectReferencedDictKeys(dsl, referencedDictKeysUpper);
                } catch (Exception ignored) {
                }
            }
            Map<String, Object> jm = new LinkedHashMap<String, Object>();
            jm.put("jobCode", j.getJobCode());
            jm.put("jobName", j.getJobName());
            jm.put("mappingType", j.getMappingType());
            jm.put("enabled", j.getEnabled() != null ? j.getEnabled() : 1);
            jm.put("dslJson", j.getDslJson());
            jm.put("dependsOnJson", j.getDependsOnJson());
            jm.put("uiLayoutJson", j.getUiLayoutJson());
            jm.put("version", j.getVersion() != null ? j.getVersion() : 1);
            portableJobs.add(jm);
        }

        List<DictService.DictGroupVo> portableDicts = new ArrayList<DictService.DictGroupVo>();
        if (includeDicts && !referencedDictKeysUpper.isEmpty()) {
            List<DictService.DictGroupVo> allDicts = dictService.listGroups(project.getId());
            for (DictService.DictGroupVo g : allDicts) {
                if (g == null) continue;
                String codeUp = g.getDictCode() != null ? g.getDictCode().trim().toUpperCase() : "";
                String nameUp = g.getDictName() != null ? g.getDictName().trim().toUpperCase() : "";
                if ((!codeUp.isEmpty() && referencedDictKeysUpper.contains(codeUp))
                        || (!nameUp.isEmpty() && referencedDictKeysUpper.contains(nameUp))) {
                    DictService.DictGroupVo clean = new DictService.DictGroupVo();
                    clean.setDictCode(g.getDictCode());
                    clean.setDictName(g.getDictName());
                    clean.setRemark(g.getRemark());
                    List<MigDictItem> cleanItems = new ArrayList<MigDictItem>();
                    if (g.getItems() != null) {
                        int order = 0;
                        for (MigDictItem it : g.getItems()) {
                            if (it == null) continue;
                            MigDictItem ci = new MigDictItem();
                            ci.setSourceVal(it.getSourceVal());
                            ci.setTargetVal(it.getTargetVal());
                            ci.setSortOrder(order++);
                            ci.setRemark(it.getRemark());
                            cleanItems.add(ci);
                        }
                    }
                    clean.setItems(cleanItems);
                    portableDicts.add(clean);
                }
            }
        }

        Map<String, Object> bundle = new LinkedHashMap<String, Object>();
        bundle.put("templateVersion", "1.1");
        bundle.put("exportScope", exportScope);
        bundle.put("exportedAt", LocalDateTime.now().toString());
        bundle.put("projectName", project.getName());
        bundle.put("projectCode", project.getProjectCode());
        bundle.put("sourceSchema", project.getSourceSchema());
        bundle.put("targetSchema", project.getTargetSchema());
        bundle.put("jobs", portableJobs);
        bundle.put("dicts", portableDicts);
        return bundle;
    }

    private static void collectReferencedDictKeys(MappingJobDsl dsl, Set<String> outUpper) {
        if (dsl == null) return;
        if (dsl.getContextVars() != null) {
            for (MappingJobDsl.ContextVarSpec cv : dsl.getContextVars()) {
                if (cv != null) collectDictCallsFromExpr(cv.getExpr(), outUpper);
            }
        }
        if (dsl.getIdMappingOutput() != null && dsl.getIdMappingOutput().isEnabled()) {
            collectDictCallsFromExpr(dsl.getIdMappingOutput().getOldKeyExpr(), outUpper);
            collectDictCallsFromExpr(dsl.getIdMappingOutput().getNewKeyExpr(), outUpper);
        }
        if (dsl.getTargets() != null) {
            for (MappingJobDsl.TargetTableSpec t : dsl.getTargets()) {
                if (t == null) continue;
                collectDictCallsFromExpr(t.getRouteCondition(), outUpper);
                if (t.getFieldMappings() != null) {
                    for (MappingJobDsl.FieldMappingSpec fm : t.getFieldMappings()) {
                        if (fm == null) continue;
                        if (!isBlank(fm.getDictCode())) {
                            outUpper.add(fm.getDictCode().trim().toUpperCase());
                        }
                        collectDictCallsFromExpr(fm.getExpr(), outUpper);
                    }
                }
            }
        }
    }

    private static void collectDictCallsFromExpr(String expr, Set<String> outUpper) {
        if (isBlank(expr)) return;
        Matcher m = DICT_CALL_PATTERN.matcher(expr);
        while (m.find()) {
            String key = m.group(1);
            if (!isBlank(key)) {
                outUpper.add(key.trim().toUpperCase());
            }
        }
    }

    /**
     * Imports one or more mapping jobs into a project from a single-job export, selected-jobs export,
     * full project template, bare job JSON, or bare DSL JSON.
     * Supports conflict strategies (RENAME / OVERWRITE / SKIP), selective job indices,
     * schema auto-adaptation, intra-batch dependsOn remapping, snapshot creation, and dict bundling.
     */
    @Transactional
    @SuppressWarnings("unchecked")
    public ImportJobsResult importJobs(Long projectId, ImportJobsReq req) {
        if (req == null || req.getPayload() == null || req.getPayload().isEmpty()) {
            throw new BizException(ErrorCode.INVALID_PARAM, "导入文件内容不能为空");
        }
        MigProject targetProject = projectService.getById(projectId);
        String targetSrcSchema = targetProject.getSourceSchema() != null
                ? targetProject.getSourceSchema().trim() : null;
        String targetTgtSchema = targetProject.getTargetSchema() != null
                ? targetProject.getTargetSchema().trim() : null;

        Map<String, Object> payload = req.getPayload();
        List<Map<String, Object>> allRawJobs = extractRawJobsFromPayload(payload);
        if (allRawJobs.isEmpty()) {
            throw new BizException(ErrorCode.INVALID_PARAM, "导入文件中不包含任何映射任务");
        }

        List<Map<String, Object>> selectedRawJobs;
        boolean isPartialSelection = false;
        if (req.getSelectedIndices() != null && !req.getSelectedIndices().isEmpty()) {
            selectedRawJobs = new ArrayList<Map<String, Object>>();
            Set<Integer> seenIdx = new LinkedHashSet<Integer>(req.getSelectedIndices());
            for (Integer idx : seenIdx) {
                if (idx != null && idx >= 0 && idx < allRawJobs.size()) {
                    selectedRawJobs.add(allRawJobs.get(idx));
                }
            }
            if (selectedRawJobs.isEmpty()) {
                throw new BizException(ErrorCode.INVALID_PARAM, "未选中有效的待导入映射任务");
            }
            isPartialSelection = selectedRawJobs.size() < allRawJobs.size();
        } else {
            selectedRawJobs = allRawJobs;
        }

        String rawStrategy = req.getConflictStrategy() != null
                ? req.getConflictStrategy().trim().toUpperCase() : "RENAME";
        final String strategy = ("OVERWRITE".equals(rawStrategy) || "SKIP".equals(rawStrategy))
                ? rawStrategy : "RENAME";
        final boolean rewriteSchema = req.getRewriteSchema() == null || req.getRewriteSchema().booleanValue();
        final boolean importDicts = req.getImportDicts() == null || req.getImportDicts().booleanValue();

        // Parse & validate all selected raw jobs upfront
        List<ParsedImportJob> parsedList = new ArrayList<ParsedImportJob>(selectedRawJobs.size());
        for (int i = 0; i < selectedRawJobs.size(); i++) {
            parsedList.add(parseRawImportJob(selectedRawJobs.get(i), i + 1));
        }

        // Load existing active jobs in target project
        List<MigMappingJob> existingJobs = listSummaryByProject(projectId);
        Map<String, MigMappingJob> existingByCodeUpper = new HashMap<String, MigMappingJob>();
        Map<String, MigMappingJob> existingByNameLower = new HashMap<String, MigMappingJob>();
        Set<String> usedCodesUpper = new HashSet<String>();
        Set<String> usedNamesLower = new HashSet<String>();
        for (MigMappingJob ej : existingJobs) {
            if (!isBlank(ej.getJobCode())) {
                String cu = ej.getJobCode().trim().toUpperCase();
                existingByCodeUpper.put(cu, ej);
                usedCodesUpper.add(cu);
            }
            if (!isBlank(ej.getJobName())) {
                String nl = ej.getJobName().trim().toLowerCase();
                existingByNameLower.put(nl, ej);
                usedNamesLower.add(nl);
            }
        }

        // Pass 1: Plan action, target code/name, and build intra-batch codeRemap table
        List<PlannedImportJob> plannedList = new ArrayList<PlannedImportJob>(parsedList.size());
        Map<String, String> codeRemap = new LinkedHashMap<String, String>();
        Set<Long> claimedOverwriteIds = new HashSet<Long>();

        for (ParsedImportJob pj : parsedList) {
            PlannedImportJob plan = new PlannedImportJob();
            plan.parsed = pj;

            MigMappingJob matchByCode = !isBlank(pj.sourceJobCode)
                    ? existingByCodeUpper.get(pj.sourceJobCode.toUpperCase()) : null;
            MigMappingJob matchByName = !isBlank(pj.sourceJobName)
                    ? existingByNameLower.get(pj.sourceJobName.toLowerCase()) : null;
            MigMappingJob matchedExisting = matchByCode != null ? matchByCode : matchByName;

            if (matchedExisting != null && "SKIP".equals(strategy)) {
                plan.action = "SKIPPED";
                plan.existingTarget = matchedExisting;
                plan.finalCode = matchedExisting.getJobCode();
                plan.finalName = matchedExisting.getJobName();
                plan.message = "已存在同名或同编码任务「" + matchedExisting.getJobName() + "」，已跳过";
                if (!isBlank(pj.sourceJobCode) && !pj.sourceJobCode.equals(matchedExisting.getJobCode())) {
                    codeRemap.put(pj.sourceJobCode, matchedExisting.getJobCode());
                }
            } else if (matchedExisting != null && "OVERWRITE".equals(strategy)
                    && !claimedOverwriteIds.contains(matchedExisting.getId())) {
                claimedOverwriteIds.add(matchedExisting.getId());
                plan.action = "OVERWRITTEN";
                plan.existingTarget = matchedExisting;
                plan.finalCode = matchedExisting.getJobCode();

                String desiredName = !isBlank(pj.sourceJobName) ? pj.sourceJobName : matchedExisting.getJobName();
                String oldNameLower = matchedExisting.getJobName() != null
                        ? matchedExisting.getJobName().trim().toLowerCase() : "";
                if (!oldNameLower.isEmpty()) {
                    usedNamesLower.remove(oldNameLower);
                }
                String resolvedName = pickUniqueJobName(desiredName, usedNamesLower);
                usedNamesLower.add(resolvedName.toLowerCase());
                plan.finalName = resolvedName;
                plan.message = "已覆盖已有任务「" + matchedExisting.getJobName() + "」并生成新版本快照";
                if (!isBlank(pj.sourceJobCode) && !pj.sourceJobCode.equals(plan.finalCode)) {
                    codeRemap.put(pj.sourceJobCode, plan.finalCode);
                }
            } else {
                plan.action = "CREATED";
                String baseCode = !isBlank(pj.sourceJobCode)
                        ? pj.sourceJobCode
                        : ("JOB_IMP_" + System.currentTimeMillis() + "_"
                                + UUID.randomUUID().toString().substring(0, 4).toUpperCase());
                String resolvedCode = pickUniqueJobCode(baseCode, usedCodesUpper);
                usedCodesUpper.add(resolvedCode.toUpperCase());

                String baseName = !isBlank(pj.sourceJobName) ? pj.sourceJobName : resolvedCode;
                String resolvedName = pickUniqueJobName(baseName, usedNamesLower);
                usedNamesLower.add(resolvedName.toLowerCase());

                plan.finalCode = resolvedCode;
                plan.finalName = resolvedName;
                boolean renamed = (!isBlank(pj.sourceJobCode) && !resolvedCode.equalsIgnoreCase(pj.sourceJobCode))
                        || (!isBlank(pj.sourceJobName) && !resolvedName.equalsIgnoreCase(pj.sourceJobName));
                plan.message = renamed ? "检测到重名/重码，已自动重命名并新建" : "已作为新任务导入";
                if (!isBlank(pj.sourceJobCode) && !pj.sourceJobCode.equals(resolvedCode)) {
                    codeRemap.put(pj.sourceJobCode, resolvedCode);
                }
            }
            plannedList.add(plan);
        }

        // Pass 2: Persist jobs & snapshots, collect referenced dict keys
        LocalDateTime now = LocalDateTime.now();
        ImportJobsResult result = new ImportJobsResult();
        result.setTotalInFile(allRawJobs.size());
        Set<String> referencedDictKeysUpper = new LinkedHashSet<String>();
        boolean hasAnyDeps = false;
        List<MigMappingJob> persistedJobs = new ArrayList<MigMappingJob>();
        List<MappingJobDsl> persistedDsls = new ArrayList<MappingJobDsl>();

        for (PlannedImportJob plan : plannedList) {
            ImportJobItemResult itemRes = new ImportJobItemResult();
            itemRes.setSourceJobCode(plan.parsed.sourceJobCode);
            itemRes.setSourceJobName(plan.parsed.sourceJobName);
            itemRes.setAction(plan.action);
            itemRes.setMessage(plan.message);

            if ("SKIPPED".equals(plan.action)) {
                if (plan.existingTarget != null) {
                    itemRes.setFinalJobId(plan.existingTarget.getId());
                    itemRes.setFinalJobCode(plan.existingTarget.getJobCode());
                    itemRes.setFinalJobName(plan.existingTarget.getJobName());
                }
                result.setSkippedCount(result.getSkippedCount() + 1);
                result.getItems().add(itemRes);
                continue;
            }

            String workingDslJson = plan.parsed.dslJson;
            if (rewriteSchema && (!isBlank(targetSrcSchema) || !isBlank(targetTgtSchema))) {
                String rewritten = ProjectService.rewriteDslSchemas(
                        workingDslJson,
                        null, targetSrcSchema,
                        null, targetTgtSchema,
                        true, objectMapper);
                if (rewritten != null) {
                    workingDslJson = rewritten;
                }
            }

            MappingJobDsl dsl = validateDsl(workingDslJson, false);
            normalizeAndValidateDslFieldReviews(dsl);
            List<String> remappedDeps = new ArrayList<String>();
            Set<String> depSeen = new LinkedHashSet<String>();
            List<String> rawDeps = plan.parsed.dependsOn != null ? plan.parsed.dependsOn : dsl.getDependsOn();
            if (rawDeps != null) {
                for (String dep : rawDeps) {
                    if (isBlank(dep)) continue;
                    String trimmedDep = dep.trim();
                    String mapped = codeRemap.containsKey(trimmedDep) ? codeRemap.get(trimmedDep) : trimmedDep;
                    if (!mapped.equals(plan.finalCode) && depSeen.add(mapped)) {
                        remappedDeps.add(mapped);
                    }
                }
            }
            if (!remappedDeps.isEmpty()) {
                hasAnyDeps = true;
            }

            dsl.setJobCode(plan.finalCode);
            dsl.setJobName(plan.finalName);
            dsl.setDependsOn(remappedDeps);
            collectReferencedDictKeys(dsl, referencedDictKeysUpper);

            String compactDslJson;
            String depsJson;
            try {
                compactDslJson = objectMapper.writeValueAsString(dsl);
                depsJson = objectMapper.writeValueAsString(remappedDeps);
            } catch (Exception e) {
                throw new BizException(ErrorCode.DSL_INVALID,
                        "序列化映射任务「" + plan.finalName + "」DSL 失败: " + e.getMessage(), e);
            }
            String mappingType = inferMappingType(dsl);

            MigMappingJob saved;
            String snapNote;
            boolean shouldPrune = false;
            if ("OVERWRITTEN".equals(plan.action) && plan.existingTarget != null) {
                MigMappingJob upd = new MigMappingJob();
                upd.setId(plan.existingTarget.getId());
                upd.setProjectId(projectId);
                int nextVer = (plan.existingTarget.getVersion() != null ? plan.existingTarget.getVersion() : 1) + 1;
                upd.setJobCode(plan.finalCode);
                upd.setJobName(plan.finalName);
                upd.setMappingType(mappingType);
                upd.setEnabled(plan.parsed.enabled != null ? plan.parsed.enabled : plan.existingTarget.getEnabled());
                upd.setDslJson(compactDslJson);
                upd.setDependsOnJson(depsJson);
                if (plan.parsed.uiLayoutJson != null) {
                    upd.setUiLayoutJson(plan.parsed.uiLayoutJson);
                }
                upd.setVersion(nextVer);
                upd.setUpdatedAt(now);
                jobMapper.updateById(upd);
                saved = upd;
                snapNote = "导入映射任务覆盖 (v" + nextVer + ")";
                shouldPrune = nextVer > Math.max(1, maxSnapshotsPerJob);
                result.setOverwrittenCount(result.getOverwrittenCount() + 1);
            } else {
                MigMappingJob created = new MigMappingJob();
                created.setId(IdWorker.getId());
                created.setProjectId(projectId);
                created.setJobCode(plan.finalCode);
                created.setJobName(plan.finalName);
                created.setMappingType(mappingType);
                created.setEnabled(plan.parsed.enabled != null ? plan.parsed.enabled : 1);
                created.setDslJson(compactDslJson);
                created.setDependsOnJson(depsJson);
                created.setUiLayoutJson(plan.parsed.uiLayoutJson);
                created.setVersion(1);
                created.setCreatedAt(now);
                created.setUpdatedAt(now);
                created.setDeleted(0);
                jobMapper.insert(created);
                saved = created;
                snapNote = "导入映射任务";
                result.setCreatedCount(result.getCreatedCount() + 1);
            }

            MigMappingSnapshot snap = new MigMappingSnapshot();
            snap.setJobId(saved.getId());
            snap.setVersion(saved.getVersion());
            snap.setDslJson(saved.getDslJson());
            snap.setChangeNote(snapNote);
            snap.setCreatedBy("admin");
            snap.setCreatedAt(now);
            snapshotMapper.insert(snap);
            if (shouldPrune) {
                pruneOldSnapshots(saved.getId());
            }
            persistedJobs.add(saved);
            persistedDsls.add(dsl);

            itemRes.setFinalJobId(saved.getId());
            itemRes.setFinalJobCode(saved.getJobCode());
            itemRes.setFinalJobName(saved.getJobName());
            result.getItems().add(itemRes);
        }

        // Validate DAG acyclicity after persisting all imported jobs
        if (hasAnyDeps && (result.getCreatedCount() > 0 || result.getOverwrittenCount() > 0)) {
            orchestrator.topologicalSort(listJobDagNodes(projectId));
        }

        // Import missing bundled dictionaries referenced by the imported jobs
        int dictsImported = 0;
        if (importDicts && (result.getCreatedCount() > 0 || result.getOverwrittenCount() > 0)) {
            Object rawDictsObj = payload.get("dicts");
            if (rawDictsObj instanceof List) {
                List<?> rawDicts = (List<?>) rawDictsObj;
                if (!rawDicts.isEmpty()) {
                    Set<String> existingDictCodesUpper = dictService.listDictCodesUpper(projectId);
                    Set<String> existingDictNamesLower = dictService.listAllDictNamesLower();
                    for (Object dObj : rawDicts) {
                        try {
                            DictService.DictGroupVo vo = objectMapper.convertValue(dObj, DictService.DictGroupVo.class);
                            if (vo == null || isBlank(vo.getDictCode()) || isBlank(vo.getDictName())) {
                                continue;
                            }
                            String dCode = vo.getDictCode().trim();
                            String dName = vo.getDictName().trim();
                            if (isPartialSelection
                                    && !referencedDictKeysUpper.contains(dCode.toUpperCase())
                                    && !referencedDictKeysUpper.contains(dName.toUpperCase())) {
                                continue;
                            }
                            if (existingDictCodesUpper.contains(dCode.toUpperCase())
                                    || existingDictNamesLower.contains(dName.toLowerCase())) {
                                continue;
                            }
                            DictService.DictGroupVo createReq = new DictService.DictGroupVo();
                            createReq.setProjectId(projectId);
                            createReq.setDictCode(dCode);
                            createReq.setDictName(dName);
                            createReq.setRemark(vo.getRemark());
                            createReq.setItems(vo.getItems() != null ? vo.getItems() : new ArrayList<MigDictItem>());
                            dictService.saveGroup(createReq);
                            existingDictCodesUpper.add(dCode.toUpperCase());
                            existingDictNamesLower.add(dName.toLowerCase());
                            dictsImported++;
                        } catch (Exception ignored) {
                        }
                    }
                }
            }
        }
        result.setImportedDictsCount(dictsImported);
        if (!persistedJobs.isEmpty()) {
            putCachedJobDslsAfterCommit(projectId, persistedJobs, persistedDsls);
            persistSummaryJsonsAfterCommit(persistedJobs, persistedDsls);
        }
        if (result.getCreatedCount() > 0 || result.getOverwrittenCount() > 0) {
            invalidateOverviewCache();
        }
        return result;
    }

    /**
     * Batch-updates strategy/runtime/where/onExceedLen configuration across selected mapping jobs in a project.
     */
    @Transactional
    public BatchUpdateConfigResult batchUpdateConfig(Long projectId, BatchUpdateConfigReq req) {
        if (projectId == null || req == null || req.getJobIds() == null || req.getJobIds().isEmpty()) {
            throw new BizException(ErrorCode.INVALID_PARAM, "请至少选择 1 个要批量修改配置的映射任务");
        }
        List<Long> uniqueIds = new ArrayList<Long>(new LinkedHashSet<Long>(req.getJobIds()));
        List<MigMappingJob> jobs = new ArrayList<MigMappingJob>();
        for (int start = 0; start < uniqueIds.size(); start += 500) {
            List<Long> chunk = uniqueIds.subList(start, Math.min(uniqueIds.size(), start + 500));
            jobs.addAll(jobMapper.selectList(
                    new LambdaQueryWrapper<MigMappingJob>()
                            .eq(MigMappingJob::getProjectId, projectId)
                            .in(MigMappingJob::getId, chunk)));
        }
        BatchUpdateConfigResult result = new BatchUpdateConfigResult();
        LocalDateTime now = LocalDateTime.now();

        String writeMode = !isBlank(req.getWriteMode()) ? req.getWriteMode().trim().toUpperCase() : null;
        String preCleanMode = !isBlank(req.getPreCleanMode()) ? req.getPreCleanMode().trim().toUpperCase() : null;
        String onExceedLen = !isBlank(req.getOnExceedLen()) ? req.getOnExceedLen().trim().toUpperCase() : null;
        List<MigMappingJob> updatedJobs = new ArrayList<MigMappingJob>();
        List<MappingJobDsl> updatedDsls = new ArrayList<MappingJobDsl>();

        for (MigMappingJob job : jobs) {
            if (job == null || isBlank(job.getDslJson())) {
                result.setSkippedCount(result.getSkippedCount() + 1);
                continue;
            }
            try {
                MappingJobDsl dsl = objectMapper.readValue(job.getDslJson(), MappingJobDsl.class);
                boolean modified = false;
                if (dsl.getTargets() != null) {
                    for (MappingJobDsl.TargetTableSpec ts : dsl.getTargets()) {
                        if (ts == null) continue;
                        if (ts.getWriteStrategy() == null) {
                            ts.setWriteStrategy(new MappingJobDsl.WriteStrategySpec());
                        }
                        if (writeMode != null) {
                            ts.getWriteStrategy().setWriteMode(writeMode);
                            modified = true;
                        }
                        if (preCleanMode != null) {
                            ts.getWriteStrategy().setPreCleanMode(preCleanMode);
                            modified = true;
                        }
                        if (req.getBatchSize() != null && req.getBatchSize() > 0) {
                            ts.getWriteStrategy().setBatchSize(req.getBatchSize());
                            modified = true;
                        }
                        if (onExceedLen != null && ts.getFieldMappings() != null) {
                            for (MappingJobDsl.FieldMappingSpec fm : ts.getFieldMappings()) {
                                if (fm != null) {
                                    fm.setOnExceedLen(onExceedLen);
                                    modified = true;
                                }
                            }
                        }
                    }
                }
                if (req.getFetchSize() != null || req.getParallelShards() != null
                        || req.getMaxDirtyRows() != null || req.getMaxDirtyRatio() != null) {
                    if (dsl.getRuntimePolicy() == null) {
                        dsl.setRuntimePolicy(new MappingJobDsl.RuntimePolicySpec());
                    }
                    if (req.getFetchSize() != null && req.getFetchSize() >= 0) {
                        dsl.getRuntimePolicy().setFetchSize(req.getFetchSize());
                        modified = true;
                    }
                    if (req.getParallelShards() != null && req.getParallelShards() >= 0) {
                        dsl.getRuntimePolicy().setParallelShards(req.getParallelShards());
                        if (dsl.getSource() != null) {
                            String modeStr = dsl.getSource().getMode() != null ? dsl.getSource().getMode().trim().toUpperCase() : "SINGLE";
                            if ("SINGLE".equals(modeStr) || "JOIN".equals(modeStr)) {
                                if (dsl.getSource().getSplitConfig() == null) {
                                    dsl.getSource().setSplitConfig(new MappingJobDsl.SplitConfigSpec());
                                }
                                dsl.getSource().getSplitConfig().setShardCount(req.getParallelShards());
                                if (req.getParallelShards() == 0 && "PK_RANGE".equalsIgnoreCase(dsl.getSource().getSplitConfig().getStrategy())) {
                                    dsl.getSource().getSplitConfig().setStrategy("AUTO");
                                }
                            }
                        }
                        modified = true;
                    }
                    if (req.getMaxDirtyRows() != null && req.getMaxDirtyRows() > 0) {
                        dsl.getRuntimePolicy().setMaxDirtyRows(req.getMaxDirtyRows());
                        modified = true;
                    }
                    if (req.getMaxDirtyRatio() != null && req.getMaxDirtyRatio() > 0.0 && req.getMaxDirtyRatio() <= 1.0) {
                        dsl.getRuntimePolicy().setMaxDirtyRatio(req.getMaxDirtyRatio());
                        modified = true;
                    }
                }
                if (dsl.getSource() != null) {
                    String sMode = dsl.getSource().getMode() != null ? dsl.getSource().getMode().trim().toUpperCase() : "SINGLE";
                    if (Boolean.TRUE.equals(req.getClearWhereClause())) {
                        dsl.getSource().setWhereClause(null);
                        modified = true;
                    } else if (req.getWhereClause() != null && ("SINGLE".equals(sMode) || "JOIN".equals(sMode))) {
                        dsl.getSource().setWhereClause(req.getWhereClause().trim());
                        modified = true;
                    }
                }
                if (!modified) {
                    result.setSkippedCount(result.getSkippedCount() + 1);
                    continue;
                }
                String updatedDslJson = objectMapper.writeValueAsString(dsl);
                int nextVer = (job.getVersion() != null ? job.getVersion() : 1) + 1;
                job.setDslJson(updatedDslJson);
                job.setVersion(nextVer);
                job.setUpdatedAt(now);
                jobMapper.updateById(job);

                MigMappingSnapshot snap = new MigMappingSnapshot();
                snap.setJobId(job.getId());
                snap.setVersion(nextVer);
                snap.setDslJson(updatedDslJson);
                snap.setChangeNote("批量修改任务配置");
                snap.setCreatedBy("admin");
                snap.setCreatedAt(now);
                snapshotMapper.insert(snap);
                pruneOldSnapshots(job.getId());
                updatedJobs.add(job);
                updatedDsls.add(dsl);
                result.setUpdatedCount(result.getUpdatedCount() + 1);
            } catch (Exception ex) {
                result.setSkippedCount(result.getSkippedCount() + 1);
                result.getErrors().add(job.getJobName() + ": " + ex.getMessage());
            }
        }
        if (!updatedJobs.isEmpty()) {
            putCachedJobDslsAfterCommit(projectId, updatedJobs, updatedDsls);
            persistSummaryJsonsAfterCommit(updatedJobs, updatedDsls);
        }
        if (result.getUpdatedCount() > 0) {
            invalidateOverviewCache();
        }
        return result;
    }

    /**
     * Clones an existing mapping job inside the same project with unique jobCode/jobName and an initial snapshot.
     */
    @Transactional
    public MigMappingJob cloneJob(Long jobId, CloneJobReq req) {
        MigMappingJob orig = getById(jobId);
        Long projectId = orig.getProjectId();
        List<MigMappingJob> existing = jobMapper.selectList(
                new LambdaQueryWrapper<MigMappingJob>()
                        .select(MigMappingJob::getJobCode, MigMappingJob::getJobName)
                        .eq(MigMappingJob::getProjectId, projectId));
        Set<String> usedCodesUpper = new HashSet<String>();
        Set<String> usedNamesLower = new HashSet<String>();
        for (MigMappingJob ej : existing) {
            if (!isBlank(ej.getJobCode())) usedCodesUpper.add(ej.getJobCode().trim().toUpperCase());
            if (!isBlank(ej.getJobName())) usedNamesLower.add(ej.getJobName().trim().toLowerCase());
        }

        String requestedCode = req != null && !isBlank(req.getJobCode()) ? req.getJobCode().trim() : null;
        String requestedName = req != null && !isBlank(req.getJobName()) ? req.getJobName().trim() : null;
        String finalCode;
        if (requestedCode != null) {
            if (usedCodesUpper.contains(requestedCode.toUpperCase())) {
                throw new BizException(ErrorCode.INVALID_PARAM, "任务编码「" + requestedCode + "」已存在，请更换其他编码");
            }
            finalCode = requestedCode;
        } else {
            finalCode = pickUniqueJobCode(orig.getJobCode() + "_COPY", usedCodesUpper);
        }
        String finalName;
        if (requestedName != null) {
            if (usedNamesLower.contains(requestedName.toLowerCase())) {
                throw new BizException(ErrorCode.INVALID_PARAM, "任务名称「" + requestedName + "」已存在，请更换其他名称");
            }
            finalName = requestedName;
        } else {
            finalName = pickUniqueJobName(orig.getJobName() + " (副本)", usedNamesLower);
        }

        boolean preserveFieldReviews = req != null && Boolean.TRUE.equals(req.getPreserveFieldReviews());
        String clonedDslJson = orig.getDslJson();
        MappingJobDsl clonedDsl = null;
        if (!isBlank(clonedDslJson)) {
            try {
                MappingJobDsl dsl = objectMapper.readValue(clonedDslJson, MappingJobDsl.class);
                dsl.setJobCode(finalCode);
                dsl.setJobName(finalName);
                if (!preserveFieldReviews && dsl.getTargets() != null) {
                    for (MappingJobDsl.TargetTableSpec ts : dsl.getTargets()) {
                        if (ts == null || ts.getFieldMappings() == null) continue;
                        for (MappingJobDsl.FieldMappingSpec fm : ts.getFieldMappings()) {
                            if (fm == null) continue;
                            // Preserve remark & reviewStatus on blank-targetCol placeholder rows so pending-evaluation hints are retained after clone
                            if (!MappingJobDsl.hasTargetCol(fm)) continue;
                            fm.setReviewStatus(null);
                            fm.setRemark(null);
                            fm.setRemarkUpdatedAt(null);
                        }
                    }
                }
                clonedDsl = dsl;
                clonedDslJson = objectMapper.writeValueAsString(dsl);
            } catch (Exception ignored) {
            }
        }

        LocalDateTime now = LocalDateTime.now();
        MigMappingJob cloned = new MigMappingJob();
        cloned.setId(IdWorker.getId());
        cloned.setProjectId(projectId);
        cloned.setJobCode(finalCode);
        cloned.setJobName(finalName);
        cloned.setMappingType(orig.getMappingType());
        cloned.setEnabled(orig.getEnabled() != null ? orig.getEnabled() : 1);
        cloned.setDslJson(clonedDslJson);
        cloned.setDependsOnJson(orig.getDependsOnJson() != null ? orig.getDependsOnJson() : "[]");
        cloned.setUiLayoutJson(null); // Let DAG layout auto-place cloned node cleanly
        cloned.setVersion(1);
        cloned.setCreatedAt(now);
        cloned.setUpdatedAt(now);
        cloned.setDeleted(0);
        jobMapper.insert(cloned);

        MigMappingSnapshot snap = new MigMappingSnapshot();
        snap.setJobId(cloned.getId());
        snap.setVersion(1);
        snap.setDslJson(clonedDslJson);
        snap.setChangeNote("克隆自任务「" + orig.getJobName() + "」");
        snap.setCreatedBy("admin");
        snap.setCreatedAt(now);
        snapshotMapper.insert(snap);

        putCachedJobDslAfterCommit(cloned, projectId, clonedDsl);
        persistSummaryJsonAfterCommit(cloned.getId(), cloned.getVersion(), clonedDsl);
        invalidateOverviewCache();
        return cloned;
    }

    // =========================================================================
    // Field Mapping Review Flags, Remarks & Project-level Review Checklist
    // =========================================================================

    private static final int MAX_FIELD_REMARK_LEN = 500;
    private static final int MAX_EXCEL_CELL_CHARS = 32767;
    private static final String[] FIELD_REVIEW_EXPORT_HEADERS = {
            "任务编号", "任务名称", "目标表", "目标字段", "映射方式",
            "映射规则简览", "审阅状态", "批注/疑点说明", "最近更新时间", "确认结论(评审填写)"
    };

    /**
     * UTF-16 surrogate-pair safe truncation so supplementary characters (e.g. Emoji) are never split.
     */
    public static String truncateSafeUtf16(String s, int maxChars) {
        if (s == null) {
            return null;
        }
        if (maxChars <= 0) {
            return "";
        }
        if (s.length() <= maxChars) {
            return s;
        }
        int end = maxChars;
        if (end > 0 && Character.isHighSurrogate(s.charAt(end - 1))) {
            end--;
        }
        return s.substring(0, end);
    }

    public static String normalizeFieldRemark(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        return truncateSafeUtf16(trimmed, MAX_FIELD_REMARK_LEN);
    }

    public static String normalizeFieldReviewStatus(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return "CONFIRMED";
        }
        String up = raw.trim().toUpperCase(Locale.ROOT);
        if ("PENDING".equals(up)) {
            return "PENDING";
        }
        if ("AI_DRAFT".equals(up)) {
            return "AI_DRAFT";
        }
        return "CONFIRMED";
    }

    public static String parseExplicitFieldReviewStatus(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return null;
        }
        String trimmed = raw.trim();
        String up = trimmed.toUpperCase(Locale.ROOT);
        if ("CONFIRMED".equals(up) || "已确认".equals(trimmed) || "确认".equals(trimmed)) {
            return "CONFIRMED";
        }
        if ("PENDING".equals(up) || "待确认".equals(trimmed) || "待核对".equals(trimmed) || "待核".equals(trimmed)) {
            return "PENDING";
        }
        if ("AI_DRAFT".equals(up) || "AI生成".equals(up) || "AI待核".equals(up) || "AI草稿".equals(up)) {
            return "AI_DRAFT";
        }
        throw new BizException(ErrorCode.INVALID_PARAM, "不支持的字段审阅状态: " + raw);
    }

    /**
     * Normalizes & validates field-level review metadata on a DSL before persisting via save() / importJobs().
     */
    private static void normalizeAndValidateDslFieldReviews(MappingJobDsl dsl) {
        if (dsl == null || dsl.getTargets() == null) {
            return;
        }
        String isoNow = null;
        for (MappingJobDsl.TargetTableSpec ts : dsl.getTargets()) {
            if (ts == null || ts.getFieldMappings() == null) {
                continue;
            }
            for (MappingJobDsl.FieldMappingSpec fm : ts.getFieldMappings()) {
                if (fm == null) {
                    continue;
                }
                String parsedStatus = parseExplicitFieldReviewStatus(fm.getReviewStatus());
                if (fm.getReviewStatus() != null) {
                    fm.setReviewStatus(parsedStatus);
                }
                String normRemark = normalizeFieldRemark(fm.getRemark());
                fm.setRemark(normRemark);

                boolean needsAttention = "PENDING".equals(parsedStatus) || "AI_DRAFT".equals(parsedStatus);
                if (needsAttention || normRemark != null) {
                    if (isBlank(fm.getRemarkUpdatedAt())) {
                        if (isoNow == null) {
                            isoNow = OffsetDateTime.now().truncatedTo(ChronoUnit.SECONDS)
                                    .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
                        }
                        fm.setRemarkUpdatedAt(isoNow);
                    } else {
                        fm.setRemarkUpdatedAt(fm.getRemarkUpdatedAt().trim());
                    }
                } else {
                    fm.setRemarkUpdatedAt(null);
                }
            }
        }
    }

    private static String formatReviewStatusLabel(String status) {
        String norm = normalizeFieldReviewStatus(status);
        if ("PENDING".equals(norm)) {
            return "待确认";
        }
        if ("AI_DRAFT".equals(norm)) {
            return "AI待核";
        }
        return "已确认";
    }

    private static String buildFieldSourceSummary(MappingJobDsl.FieldMappingSpec fm) {
        if (fm == null) {
            return "-";
        }
        String mode = !isBlank(fm.getMode()) ? fm.getMode().trim().toUpperCase(Locale.ROOT) : "DIRECT";
        String srcCol = !isBlank(fm.getSourceCol()) ? fm.getSourceCol().trim() : "";
        if ("DICT".equals(mode)) {
            String srcPart = !srcCol.isEmpty() ? srcCol : "-";
            String dictPart = !isBlank(fm.getDictCode()) ? fm.getDictCode().trim() : "?";
            return srcPart + " -> 字典:" + dictPart;
        }
        if ("EXPR".equals(mode)) {
            String expr = fm.getExpr() != null ? fm.getExpr().trim().replaceAll("\\s+", " ") : "";
            if (expr.isEmpty()) {
                return "-";
            }
            return expr.length() > 80 ? (truncateSafeUtf16(expr, 77) + "...") : expr;
        }
        if ("CONST".equals(mode)) {
            String val = fm.getConstVal() != null ? fm.getConstVal() : "";
            String preview = val.length() > 60 ? (truncateSafeUtf16(val, 57) + "...") : val;
            return "常量:" + preview;
        }
        return !srcCol.isEmpty() ? srcCol : "-";
    }

    private static String normalizeFieldReviewScope(String scope) {
        String normScope = !isBlank(scope) ? scope.trim().toLowerCase(Locale.ROOT) : "all";
        if (!"pending".equals(normScope) && !"ai_draft".equals(normScope) && !"remarked".equals(normScope)) {
            return "all";
        }
        return normScope;
    }

    private static boolean matchesFieldReviewKeyword(ProjectFieldReviewItem item, String kwLower) {
        if (kwLower == null || kwLower.isEmpty()) {
            return true;
        }
        String tgtTable = item.getTargetTable() != null ? item.getTargetTable() : "";
        String tgtCol = item.getTargetCol() != null ? item.getTargetCol() : "";
        return (item.getJobName() != null && item.getJobName().toLowerCase(Locale.ROOT).contains(kwLower))
                || (item.getJobCode() != null && item.getJobCode().toLowerCase(Locale.ROOT).contains(kwLower))
                || tgtTable.toLowerCase(Locale.ROOT).contains(kwLower)
                || tgtCol.toLowerCase(Locale.ROOT).contains(kwLower)
                || (tgtTable + "." + tgtCol).toLowerCase(Locale.ROOT).contains(kwLower)
                || (item.getSourceSummary() != null && item.getSourceSummary().toLowerCase(Locale.ROOT).contains(kwLower))
                || (item.getMode() != null && item.getMode().toLowerCase(Locale.ROOT).contains(kwLower))
                || (item.getRemark() != null && item.getRemark().toLowerCase(Locale.ROOT).contains(kwLower));
    }

    /**
     * Aggregates project-wide field review flags and remarks from cached parsed DSLs (ordered by job id ASC).
     */
    public ProjectFieldReviewResponse listProjectFieldReviews(Long projectId, String scope) {
        return listProjectFieldReviews(projectId, scope, null, null);
    }

    public ProjectFieldReviewResponse listProjectFieldReviews(Long projectId, String scope, Long jobId, String keyword) {
        projectService.getById(projectId);
        String normScope = normalizeFieldReviewScope(scope);
        String kwLower = !isBlank(keyword) ? keyword.trim().toLowerCase(Locale.ROOT) : null;
        List<ParsedJobSnapshot> snapshots = listParsedJobsCached(projectId);
        ProjectFieldReviewResponse resp = new ProjectFieldReviewResponse();
        int totalPendingCount = 0;
        int totalAiDraftCount = 0;
        int totalRemarkedCount = 0;
        Set<Long> matchedJobIds = new LinkedHashSet<Long>();

        for (ParsedJobSnapshot pj : snapshots) {
            if (pj == null || pj.getDsl() == null || pj.getDsl().getTargets() == null) {
                continue;
            }
            if (jobId != null && !jobId.equals(pj.getId())) {
                continue;
            }
            MappingJobDsl pjDsl = pj.getDsl();
            String jobCode = !isBlank(pj.getJobCode()) ? pj.getJobCode().trim()
                    : (!isBlank(pjDsl.getJobCode()) ? pjDsl.getJobCode().trim() : "");
            String jobName = !isBlank(pj.getJobName()) ? pj.getJobName().trim()
                    : (!isBlank(pjDsl.getJobName()) ? pjDsl.getJobName().trim() : "");
            int enabled = pj.getEnabled() != null ? pj.getEnabled().intValue() : 1;

            List<MappingJobDsl.TargetTableSpec> targets = pjDsl.getTargets();
            for (int tIdx = 0; tIdx < targets.size(); tIdx++) {
                MappingJobDsl.TargetTableSpec ts = targets.get(tIdx);
                if (ts == null || ts.getFieldMappings() == null) {
                    continue;
                }
                String targetTable = !isBlank(ts.getTable()) ? ts.getTable().trim() : "";
                List<MappingJobDsl.FieldMappingSpec> fms = ts.getFieldMappings();
                for (int rIdx = 0; rIdx < fms.size(); rIdx++) {
                    MappingJobDsl.FieldMappingSpec fm = fms.get(rIdx);
                    if (fm == null) {
                        continue;
                    }
                    String normStatus = normalizeFieldReviewStatus(fm.getReviewStatus());
                    boolean isPending = "PENDING".equals(normStatus);
                    boolean isAiDraft = "AI_DRAFT".equals(normStatus);
                    boolean hasRemark = !isBlank(fm.getRemark());

                    if (isPending) {
                        totalPendingCount++;
                    } else if (isAiDraft) {
                        totalAiDraftCount++;
                    }
                    if (hasRemark) {
                        totalRemarkedCount++;
                    }

                    boolean include;
                    if ("pending".equals(normScope)) {
                        include = isPending;
                    } else if ("ai_draft".equals(normScope)) {
                        include = isAiDraft;
                    } else if ("remarked".equals(normScope)) {
                        include = hasRemark;
                    } else {
                        include = isPending || isAiDraft || hasRemark;
                    }
                    if (!include) {
                        continue;
                    }
                    ProjectFieldReviewItem item = new ProjectFieldReviewItem();
                    item.setJobId(pj.getId());
                    item.setJobCode(jobCode);
                    item.setJobName(jobName);
                    item.setEnabled(enabled);
                    item.setTargetIdx(tIdx);
                    item.setTargetTable(targetTable);
                    item.setRowIdx(rIdx);
                    item.setTargetCol(!isBlank(fm.getTargetCol()) ? fm.getTargetCol().trim() : "");
                    item.setMode(!isBlank(fm.getMode()) ? fm.getMode().trim().toUpperCase(Locale.ROOT) : "DIRECT");
                    item.setSourceSummary(buildFieldSourceSummary(fm));
                    item.setReviewStatus(normStatus);
                    item.setRemark(hasRemark ? fm.getRemark().trim() : null);
                    item.setRemarkUpdatedAt(!isBlank(fm.getRemarkUpdatedAt()) ? fm.getRemarkUpdatedAt().trim() : null);
                    if (kwLower != null && !matchesFieldReviewKeyword(item, kwLower)) {
                        continue;
                    }
                    resp.getItems().add(item);
                    if (pj.getId() != null) {
                        matchedJobIds.add(pj.getId());
                    }
                }
            }
        }

        resp.setTotalPendingCount(totalPendingCount);
        resp.setTotalAiDraftCount(totalAiDraftCount);
        resp.setTotalRemarkedCount(totalRemarkedCount);
        resp.setTotalJobCount(matchedJobIds.size());
        return resp;
    }

    /**
     * In-place updates reviewStatus / remark for one or more field mappings of a job,
     * bumps version, records a MigMappingSnapshot, and refreshes jobDslCache + summary_json.
     */
    public FieldReviewResolveResult resolveJobFieldReviews(Long jobId, List<FieldReviewResolveItemReq> items) {
        return resolveJobFieldReviews(jobId, items, null, null);
    }

    public FieldReviewResolveResult resolveJobFieldReviews(
            Long jobId, List<FieldReviewResolveItemReq> items, Long projectId, Integer expectedVersion) {
        if (jobId == null || items == null || items.isEmpty()) {
            throw new BizException(ErrorCode.INVALID_PARAM, "jobId 与待更新字段审阅项不能为空");
        }
        synchronized (getJobWriteLock(jobId)) {
            final Long[] projectIdToEvict = new Long[1];
            FieldReviewResolveResult result = executeInTx(() ->
                    doResolveJobFieldReviewsInTx(jobId, items, projectId, expectedVersion, projectIdToEvict));
            if (result != null && result.getUpdatedCount() > 0) {
                invalidateOverviewCache();
            }
            return result;
        }
    }

    private FieldReviewResolveResult doResolveJobFieldReviewsInTx(
            Long jobId, List<FieldReviewResolveItemReq> items, Long projectId, Integer expectedVersion,
            Long[] projectIdToEvict) {
        MigMappingJob job = getById(jobId);
        if (projectId != null && !projectId.equals(job.getProjectId())) {
            throw new BizException(ErrorCode.NOT_FOUND, "映射任务不存在或不属于当前项目");
        }
        int currentVersion = job.getVersion() != null ? job.getVersion().intValue() : 1;
        if (expectedVersion != null && expectedVersion.intValue() != currentVersion) {
            throw new BizException(ErrorCode.INVALID_PARAM, "任务已被其他操作更新，请刷新后重试");
        }

        MappingJobDsl dsl = parseDsl(job.getDslJson());
        List<MappingJobDsl.TargetTableSpec> targets = dsl != null && dsl.getTargets() != null
                ? dsl.getTargets() : Collections.<MappingJobDsl.TargetTableSpec>emptyList();

        String isoNow = OffsetDateTime.now().truncatedTo(ChronoUnit.SECONDS)
                .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
        int updatedCount = 0;

        for (FieldReviewResolveItemReq reqItem : items) {
            if (reqItem == null) {
                continue;
            }
            // Always validate reviewStatus eagerly even if target/field does not match
            String parsedStatus = parseExplicitFieldReviewStatus(reqItem.getReviewStatus());
            String wantedCol = reqItem.getTargetCol() != null ? reqItem.getTargetCol().trim() : "";
            Integer wantedRowIdx = reqItem.getRowIdx();
            if (wantedCol.isEmpty() && (wantedRowIdx == null || wantedRowIdx.intValue() < 0)) {
                continue;
            }
            MappingJobDsl.TargetTableSpec target = locateTargetForReview(targets, reqItem.getTargetIdx(), reqItem.getTargetTable());
            if (target == null || target.getFieldMappings() == null) {
                continue;
            }
            MappingJobDsl.FieldMappingSpec matchedFm = locateFieldForReview(target.getFieldMappings(), wantedRowIdx, wantedCol);
            if (matchedFm == null) {
                continue;
            }

            String prevStatusNorm = normalizeFieldReviewStatus(matchedFm.getReviewStatus());
            String prevRemarkNorm = normalizeFieldRemark(matchedFm.getRemark());

            String nextStatusNorm = parsedStatus != null ? parsedStatus : prevStatusNorm;
            boolean preserveRemark = Boolean.TRUE.equals(reqItem.getKeepExistingRemark())
                    || (reqItem.getKeepExistingRemark() == null && reqItem.getRemark() == null);
            String nextRemarkNorm = preserveRemark ? prevRemarkNorm : normalizeFieldRemark(reqItem.getRemark());

            boolean statusChanged = !prevStatusNorm.equals(nextStatusNorm);
            boolean remarkChanged = !equalsNullSafe(prevRemarkNorm, nextRemarkNorm);
            if (!statusChanged && !remarkChanged) {
                continue;
            }

            matchedFm.setReviewStatus(nextStatusNorm);
            matchedFm.setRemark(nextRemarkNorm);
            if ("PENDING".equals(nextStatusNorm) || "AI_DRAFT".equals(nextStatusNorm) || nextRemarkNorm != null) {
                matchedFm.setRemarkUpdatedAt(isoNow);
            } else {
                matchedFm.setRemarkUpdatedAt(null);
            }
            updatedCount++;
        }

        int pendingCount = 0;
        int remarkedCount = 0;
        for (MappingJobDsl.TargetTableSpec ts : targets) {
            if (ts == null || ts.getFieldMappings() == null) continue;
            for (MappingJobDsl.FieldMappingSpec fm : ts.getFieldMappings()) {
                if (fm == null) continue;
                String normStatus = normalizeFieldReviewStatus(fm.getReviewStatus());
                if ("PENDING".equals(normStatus) || "AI_DRAFT".equals(normStatus)) {
                    pendingCount++;
                }
                if (!isBlank(fm.getRemark())) {
                    remarkedCount++;
                }
            }
        }

        if (updatedCount > 0) {
            String updatedDslJson;
            try {
                updatedDslJson = objectMapper.writeValueAsString(dsl);
            } catch (Exception e) {
                throw new BizException(ErrorCode.ENGINE_ERR, "序列化更新后的映射 DSL 失败: " + e.getMessage(), e);
            }
            int nextVer = currentVersion + 1;
            LocalDateTime now = LocalDateTime.now();
            job.setDslJson(updatedDslJson);
            job.setVersion(Integer.valueOf(nextVer));
            job.setUpdatedAt(now);
            jobMapper.updateById(job);

            MigMappingSnapshot snap = new MigMappingSnapshot();
            snap.setJobId(job.getId());
            snap.setVersion(Integer.valueOf(nextVer));
            snap.setDslJson(updatedDslJson);
            snap.setChangeNote("字段审阅更新（更新 " + updatedCount + " 列）");
            snap.setCreatedBy("admin");
            snap.setCreatedAt(now);
            snapshotMapper.insert(snap);
            pruneOldSnapshots(job.getId());

            if (job.getProjectId() != null) {
                projectIdToEvict[0] = job.getProjectId();
            }
            putCachedJobDslAfterCommit(job, projectId, dsl);
            persistSummaryJsonAfterCommit(job.getId(), job.getVersion(), dsl);
            invalidateOverviewCache();
            currentVersion = nextVer;
        }

        FieldReviewResolveResult result = new FieldReviewResolveResult();
        result.setJobId(job.getId());
        result.setUpdatedCount(updatedCount);
        result.setPendingReviewFieldCount(pendingCount);
        result.setRemarkedFieldCount(remarkedCount);
        result.setVersion(currentVersion);
        return result;
    }

    private static MappingJobDsl.FieldMappingSpec locateFieldForReview(
            List<MappingJobDsl.FieldMappingSpec> fms, Integer rowIdx, String wantedCol) {
        if (fms == null || fms.isEmpty()) {
            return null;
        }
        String col = wantedCol != null ? wantedCol.trim() : "";
        if (rowIdx != null && rowIdx.intValue() >= 0 && rowIdx.intValue() < fms.size()) {
            MappingJobDsl.FieldMappingSpec byRow = fms.get(rowIdx.intValue());
            if (byRow != null) {
                String rowCol = byRow.getTargetCol() != null ? byRow.getTargetCol().trim() : "";
                if (col.isEmpty() && rowCol.isEmpty()) {
                    return byRow;
                }
                if (!col.isEmpty() && rowCol.equalsIgnoreCase(col)) {
                    return byRow;
                }
            }
        }
        if (!col.isEmpty()) {
            for (MappingJobDsl.FieldMappingSpec fm : fms) {
                if (fm != null && !isBlank(fm.getTargetCol()) && fm.getTargetCol().trim().equalsIgnoreCase(col)) {
                    return fm;
                }
            }
        }
        return null;
    }

    private static MappingJobDsl.TargetTableSpec locateTargetForReview(
            List<MappingJobDsl.TargetTableSpec> targets, Integer targetIdx, String targetTable) {
        if (targets == null || targets.isEmpty()) {
            return null;
        }
        String wantedTbl = targetTable != null ? targetTable.trim() : "";
        if (targetIdx != null && targetIdx.intValue() >= 0 && targetIdx.intValue() < targets.size()) {
            MappingJobDsl.TargetTableSpec byIdx = targets.get(targetIdx.intValue());
            if (byIdx != null) {
                if (wantedTbl.isEmpty()
                        || (byIdx.getTable() != null && byIdx.getTable().trim().equalsIgnoreCase(wantedTbl))) {
                    return byIdx;
                }
                // targetIdx exists but table name differs (e.g. reordered); match by table name and NEVER fall back to byIdx
                for (MappingJobDsl.TargetTableSpec ts : targets) {
                    if (ts != null && ts.getTable() != null && ts.getTable().trim().equalsIgnoreCase(wantedTbl)) {
                        return ts;
                    }
                }
                return null;
            }
        }
        if (!wantedTbl.isEmpty()) {
            for (MappingJobDsl.TargetTableSpec ts : targets) {
                if (ts != null && ts.getTable() != null && ts.getTable().trim().equalsIgnoreCase(wantedTbl)) {
                    return ts;
                }
            }
            return null;
        }
        return targets.size() == 1 ? targets.get(0) : null;
    }

    /**
     * Generates a polished .xlsx review checklist workbook for business sign-off.
     */
    public FieldReviewExportBinary exportProjectFieldReviewsExcel(Long projectId, String scope) {
        return exportProjectFieldReviewsExcel(projectId, scope, null, null);
    }

    public FieldReviewExportBinary exportProjectFieldReviewsExcel(Long projectId, String scope, Long jobId, String keyword) {
        MigProject project = projectService.getById(projectId);
        String normScope = normalizeFieldReviewScope(scope);
        ProjectFieldReviewResponse data = listProjectFieldReviews(projectId, normScope, jobId, keyword);

        try (XSSFWorkbook wb = new XSSFWorkbook();
             ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            Sheet sheet = wb.createSheet("字段审阅评审清单");
            sheet.createFreezePane(0, 1);

            XSSFColor lightBorder = new XSSFColor(new byte[]{(byte) 0xE4, (byte) 0xE4, (byte) 0xE7}, null);
            XSSFColor headerBorder = new XSSFColor(new byte[]{(byte) 0x3F, (byte) 0x3F, (byte) 0x46}, null);

            XSSFFont headerFont = wb.createFont();
            headerFont.setFontName("Microsoft YaHei");
            headerFont.setFontHeightInPoints((short) 10);
            headerFont.setBold(true);
            headerFont.setColor(new XSSFColor(new byte[]{(byte) 0xFA, (byte) 0xFA, (byte) 0xFA}, null));

            XSSFCellStyle headerStyle = wb.createCellStyle();
            headerStyle.setFillForegroundColor(new XSSFColor(new byte[]{(byte) 0x18, (byte) 0x18, (byte) 0x1B}, null));
            headerStyle.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            headerStyle.setFont(headerFont);
            headerStyle.setAlignment(HorizontalAlignment.LEFT);
            headerStyle.setVerticalAlignment(VerticalAlignment.CENTER);
            headerStyle.setWrapText(false);
            applyThinBorder(headerStyle, headerBorder);

            Font bodyFont = wb.createFont();
            bodyFont.setFontName("Microsoft YaHei");
            bodyFont.setFontHeightInPoints((short) 10);

            XSSFCellStyle dataStyle = wb.createCellStyle();
            dataStyle.setFont(bodyFont);
            dataStyle.setAlignment(HorizontalAlignment.LEFT);
            dataStyle.setVerticalAlignment(VerticalAlignment.CENTER);
            dataStyle.setWrapText(true);
            applyThinBorder(dataStyle, lightBorder);

            XSSFCellStyle stripeStyle = wb.createCellStyle();
            stripeStyle.cloneStyleFrom(dataStyle);
            stripeStyle.setFillForegroundColor(new XSSFColor(new byte[]{(byte) 0xFA, (byte) 0xFA, (byte) 0xFA}, null));
            stripeStyle.setFillPattern(FillPatternType.SOLID_FOREGROUND);

            XSSFCellStyle dataQuoteStyle = wb.createCellStyle();
            dataQuoteStyle.cloneStyleFrom(dataStyle);
            dataQuoteStyle.setQuotePrefixed(true);

            XSSFCellStyle stripeQuoteStyle = wb.createCellStyle();
            stripeQuoteStyle.cloneStyleFrom(stripeStyle);
            stripeQuoteStyle.setQuotePrefixed(true);

            XSSFCellStyle pendingStatusStyle = buildStatusBadgeStyle(wb, dataStyle,
                    new byte[]{(byte) 0xFF, (byte) 0xFB, (byte) 0xEB},
                    new byte[]{(byte) 0xB4, (byte) 0x53, (byte) 0x09});
            XSSFCellStyle aiDraftStatusStyle = buildStatusBadgeStyle(wb, dataStyle,
                    new byte[]{(byte) 0xF5, (byte) 0xF3, (byte) 0xFF},
                    new byte[]{(byte) 0x6D, (byte) 0x28, (byte) 0xD9});
            XSSFCellStyle confirmedStatusStyle = buildStatusBadgeStyle(wb, dataStyle,
                    new byte[]{(byte) 0xEC, (byte) 0xFD, (byte) 0xF5},
                    new byte[]{(byte) 0x04, (byte) 0x78, (byte) 0x57});

            int colCount = FIELD_REVIEW_EXPORT_HEADERS.length;
            int[] maxWidths = new int[colCount];
            Row headerRow = sheet.createRow(0);
            headerRow.setHeightInPoints(24f);
            for (int c = 0; c < colCount; c++) {
                String title = FIELD_REVIEW_EXPORT_HEADERS[c];
                Cell cell = headerRow.createCell(c, CellType.STRING);
                cell.setCellValue(title);
                cell.setCellStyle(headerStyle);
                maxWidths[c] = estimateExcelDisplayWidth(title);
            }

            List<ProjectFieldReviewItem> items = data.getItems();
            for (int i = 0; i < items.size(); i++) {
                ProjectFieldReviewItem it = items.get(i);
                int rowIdx = i + 1;
                Row row = sheet.createRow(rowIdx);
                boolean stripe = (rowIdx % 2 == 0);
                String statusNorm = normalizeFieldReviewStatus(it.getReviewStatus());
                String[] vals = new String[]{
                        it.getJobCode() != null ? it.getJobCode() : "",
                        it.getJobName() != null ? it.getJobName() : "",
                        it.getTargetTable() != null ? it.getTargetTable() : "",
                        it.getTargetCol() != null ? it.getTargetCol() : "",
                        it.getMode() != null ? it.getMode() : "",
                        it.getSourceSummary() != null ? it.getSourceSummary() : "",
                        formatReviewStatusLabel(statusNorm),
                        it.getRemark() != null ? it.getRemark() : "",
                        it.getRemarkUpdatedAt() != null ? it.getRemarkUpdatedAt() : "",
                        ""
                };
                String safeSourceSummary = "";
                String safeRemark = "";
                for (int c = 0; c < colCount; c++) {
                    String val = truncateSafeUtf16(vals[c] != null ? vals[c] : "", MAX_EXCEL_CELL_CHARS);
                    if (c == 5) {
                        safeSourceSummary = val;
                    } else if (c == 7) {
                        safeRemark = val;
                    }
                    Cell cell = row.createCell(c, CellType.STRING);
                    cell.setCellValue(val);
                    if (c == 6) {
                        if ("PENDING".equals(statusNorm)) {
                            cell.setCellStyle(pendingStatusStyle);
                        } else if ("AI_DRAFT".equals(statusNorm)) {
                            cell.setCellStyle(aiDraftStatusStyle);
                        } else {
                            cell.setCellStyle(confirmedStatusStyle);
                        }
                    } else {
                        boolean quote = startsWithExcelFormulaTrigger(val);
                        CellStyle st = stripe
                                ? (quote ? stripeQuoteStyle : stripeStyle)
                                : (quote ? dataQuoteStyle : dataStyle);
                        cell.setCellStyle(st);
                    }
                    int w = estimateExcelDisplayWidth(val);
                    if (w > maxWidths[c]) {
                        maxWidths[c] = w;
                    }
                }
                int lines = Math.max(
                        estimateExcelWrappedLineCount(safeRemark, 44),
                        estimateExcelWrappedLineCount(safeSourceSummary, 44));
                row.setHeightInPoints(Math.min(180f, Math.max(22f, lines * 16f + 8f)));
            }

            // Generous minimum width for reviewer sign-off column
            maxWidths[9] = Math.max(maxWidths[9], 24);
            for (int c = 0; c < colCount; c++) {
                int chars = Math.max(12, Math.min(48, maxWidths[c] + 4));
                sheet.setColumnWidth(c, chars * 256);
            }

            wb.write(baos);
            String projToken = (project != null && !isBlank(project.getProjectCode()))
                    ? sanitizeExportFileToken(project.getProjectCode()) : ("project_" + projectId);
            String dateTag = LocalDate.now().format(DateTimeFormatter.BASIC_ISO_DATE);
            String fileName = "field_review_" + projToken + "_" + normScope + "_" + dateTag + ".xlsx";
            return new FieldReviewExportBinary(baos.toByteArray(), fileName, items.size());
        } catch (IOException e) {
            throw new BizException(ErrorCode.ENGINE_ERR, "导出字段审阅评审清单失败: " + e.getMessage(), e);
        }
    }

    private static void applyThinBorder(XSSFCellStyle st, XSSFColor color) {
        st.setBorderTop(BorderStyle.THIN);
        st.setBorderBottom(BorderStyle.THIN);
        st.setBorderLeft(BorderStyle.THIN);
        st.setBorderRight(BorderStyle.THIN);
        st.setTopBorderColor(color);
        st.setBottomBorderColor(color);
        st.setLeftBorderColor(color);
        st.setRightBorderColor(color);
    }

    private static XSSFCellStyle buildStatusBadgeStyle(XSSFWorkbook wb, XSSFCellStyle base, byte[] bgRgb, byte[] fgRgb) {
        XSSFFont font = wb.createFont();
        font.setFontName("Microsoft YaHei");
        font.setFontHeightInPoints((short) 10);
        font.setBold(true);
        font.setColor(new XSSFColor(fgRgb, null));
        XSSFCellStyle st = wb.createCellStyle();
        st.cloneStyleFrom(base);
        st.setFont(font);
        st.setAlignment(HorizontalAlignment.CENTER);
        st.setFillForegroundColor(new XSSFColor(bgRgb, null));
        st.setFillPattern(FillPatternType.SOLID_FOREGROUND);
        return st;
    }

    private static boolean startsWithExcelFormulaTrigger(String s) {
        if (s == null || s.isEmpty()) return false;
        char c = s.charAt(0);
        if (c == '=' || c == '+' || c == '-' || c == '@' || c == '\t' || c == '\r' || c == '\n') {
            return true;
        }
        String trimmed = s.trim();
        if (!trimmed.isEmpty()) {
            char tc = trimmed.charAt(0);
            if (tc == '=' || tc == '+' || tc == '-' || tc == '@') {
                return true;
            }
        }
        return false;
    }

    private static int estimateExcelWrappedLineCount(String text, int wrapWidth) {
        if (text == null || text.isEmpty()) {
            return 1;
        }
        int safeWrap = Math.max(10, wrapWidth);
        int totalLines = 0;
        int curWidth = 0;
        int len = text.length();
        for (int i = 0; i < len; i++) {
            char ch = text.charAt(i);
            if (ch == '\r') {
                if (i + 1 < len && text.charAt(i + 1) == '\n') {
                    i++;
                }
                totalLines += Math.max(1, (curWidth + safeWrap - 1) / safeWrap);
                curWidth = 0;
            } else if (ch == '\n') {
                totalLines += Math.max(1, (curWidth + safeWrap - 1) / safeWrap);
                curWidth = 0;
            } else {
                curWidth += (ch > 127 ? 2 : 1);
            }
        }
        totalLines += Math.max(1, (curWidth + safeWrap - 1) / safeWrap);
        return Math.max(1, totalLines);
    }

    private static int estimateExcelDisplayWidth(String text) {
        if (text == null || text.isEmpty()) return 0;
        int maxLine = 0;
        int cur = 0;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch == '\n' || ch == '\r') {
                if (cur > maxLine) maxLine = cur;
                cur = 0;
            } else {
                cur += (ch > 127 ? 2 : 1);
            }
        }
        return Math.max(maxLine, cur);
    }

    private static String sanitizeExportFileToken(String raw) {
        if (isBlank(raw)) return "export";
        String s = raw.trim().replaceAll("[^A-Za-z0-9_\\-]", "_");
        return s.isEmpty() ? "export" : (s.length() > 60 ? s.substring(0, 60) : s);
    }

    @Data
    public static class ProjectFieldReviewItem {
        private Long jobId;
        private String jobCode;
        private String jobName;
        private Integer enabled;
        private int targetIdx;
        private String targetTable;
        private int rowIdx;
        private String targetCol;
        private String mode;
        private String sourceSummary;
        private String reviewStatus;
        private String remark;
        private String remarkUpdatedAt;
    }

    @Data
    public static class ProjectFieldReviewResponse {
        private int totalPendingCount;
        private int totalAiDraftCount;
        private int totalRemarkedCount;
        private int totalJobCount;
        private List<ProjectFieldReviewItem> items = new ArrayList<ProjectFieldReviewItem>();
    }

    @Data
    public static class FieldReviewResolveItemReq {
        private Integer targetIdx;
        private String targetTable;
        private Integer rowIdx;
        private String targetCol;
        private String reviewStatus;
        private String remark;
        private Boolean keepExistingRemark;
    }

    @Data
    public static class FieldReviewResolveResult {
        private Long jobId;
        private int updatedCount;
        private int pendingReviewFieldCount;
        private int remarkedFieldCount;
        private int version;
    }

    @Data
    public static class FieldReviewExportBinary {
        private byte[] bytes;
        private String fileName;
        private int itemCount;

        public FieldReviewExportBinary(byte[] bytes, String fileName, int itemCount) {
            this.bytes = bytes;
            this.fileName = fileName;
            this.itemCount = itemCount;
        }
    }

    @Data
    public static class BatchUpdateConfigReq {
        private List<Long> jobIds = new ArrayList<Long>();
        private String writeMode;
        private String preCleanMode;
        private Integer batchSize;
        private Integer fetchSize;
        private Integer parallelShards;
        private Integer maxDirtyRows;
        private Double maxDirtyRatio;
        private String whereClause;
        private Boolean clearWhereClause;
        private String onExceedLen;
    }

    @Data
    public static class BatchUpdateConfigResult {
        private int updatedCount;
        private int skippedCount;
        private List<String> errors = new ArrayList<String>();
    }

    @Data
    public static class CloneJobReq {
        private String jobCode;
        private String jobName;
        private Boolean preserveFieldReviews;
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> extractRawJobsFromPayload(Map<String, Object> payload) {
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        Object jobsObj = payload.get("jobs");
        if (jobsObj instanceof List) {
            for (Object item : (List<?>) jobsObj) {
                if (item instanceof Map) {
                    out.add((Map<String, Object>) item);
                }
            }
            return out;
        }
        Object singleJobObj = payload.get("job");
        if (singleJobObj instanceof Map) {
            out.add((Map<String, Object>) singleJobObj);
            return out;
        }
        if (payload.containsKey("dslJson") || payload.containsKey("dsl")) {
            out.add(payload);
            return out;
        }
        if (payload.containsKey("source") && payload.containsKey("targets")) {
            Map<String, Object> wrapped = new LinkedHashMap<String, Object>();
            wrapped.put("jobCode", payload.get("jobCode"));
            wrapped.put("jobName", payload.get("jobName"));
            wrapped.put("enabled", 1);
            wrapped.put("dsl", payload);
            if (payload.get("dependsOn") instanceof List) {
                try {
                    wrapped.put("dependsOnJson", objectMapper.writeValueAsString(payload.get("dependsOn")));
                } catch (Exception ignored) {
                }
            }
            out.add(wrapped);
            return out;
        }
        throw new BizException(ErrorCode.INVALID_PARAM,
                "无法识别的映射任务 JSON 格式，请上传由本平台导出的任务 JSON 或批次模板 JSON");
    }

    private ParsedImportJob parseRawImportJob(Map<String, Object> raw, int index) {
        ParsedImportJob pj = new ParsedImportJob();
        String dslJson = null;
        Object rawDslJson = raw.get("dslJson");
        if (rawDslJson instanceof String && !isBlank((String) rawDslJson)) {
            dslJson = ((String) rawDslJson).trim();
        } else if (rawDslJson instanceof Map) {
            try {
                dslJson = objectMapper.writeValueAsString(rawDslJson);
            } catch (Exception e) {
                throw new BizException(ErrorCode.DSL_INVALID, "第 " + index + " 条任务 dslJson 格式无效");
            }
        } else if (raw.get("dsl") instanceof Map) {
            try {
                dslJson = objectMapper.writeValueAsString(raw.get("dsl"));
            } catch (Exception e) {
                throw new BizException(ErrorCode.DSL_INVALID, "第 " + index + " 条任务 dsl 格式无效");
            }
        } else if (raw.get("dsl") instanceof String && !isBlank((String) raw.get("dsl"))) {
            dslJson = ((String) raw.get("dsl")).trim();
        }
        if (isBlank(dslJson)) {
            throw new BizException(ErrorCode.DSL_INVALID, "第 " + index + " 条映射任务缺少 dslJson 映射规则定义");
        }
        MappingJobDsl dsl = validateDsl(dslJson, false);
        pj.dslJson = dslJson;

        String code = asTrimmedString(raw.get("jobCode"));
        if (isBlank(code)) {
            code = !isBlank(dsl.getJobCode()) ? dsl.getJobCode().trim() : "";
        }
        String name = asTrimmedString(raw.get("jobName"));
        if (isBlank(name)) {
            name = !isBlank(dsl.getJobName()) ? dsl.getJobName().trim() : code;
        }
        pj.sourceJobCode = code;
        pj.sourceJobName = name;

        Object enabledObj = raw.get("enabled");
        if (enabledObj instanceof Number) {
            pj.enabled = ((Number) enabledObj).intValue() == 0 ? 0 : 1;
        } else if (enabledObj instanceof Boolean) {
            pj.enabled = ((Boolean) enabledObj).booleanValue() ? 1 : 0;
        } else {
            pj.enabled = 1;
        }

        Object layoutObj = raw.get("uiLayoutJson");
        if (layoutObj instanceof String && !isBlank((String) layoutObj)) {
            pj.uiLayoutJson = (String) layoutObj;
        }

        List<String> deps = null;
        Object depsJsonObj = raw.get("dependsOnJson");
        if (depsJsonObj instanceof String && !isBlank((String) depsJsonObj)) {
            try {
                deps = objectMapper.readValue((String) depsJsonObj, new TypeReference<List<String>>() {});
            } catch (Exception ignored) {
            }
        } else if (raw.get("dependsOn") instanceof List) {
            deps = new ArrayList<String>();
            for (Object d : (List<?>) raw.get("dependsOn")) {
                if (d != null && !String.valueOf(d).trim().isEmpty()) {
                    deps.add(String.valueOf(d).trim());
                }
            }
        }
        pj.dependsOn = deps != null ? deps : dsl.getDependsOn();
        return pj;
    }

    private static String asTrimmedString(Object obj) {
        if (obj == null) return "";
        return String.valueOf(obj).trim();
    }

    private static String pickUniqueJobCode(String baseCode, Set<String> usedCodesUpper) {
        String cleanBase = baseCode != null ? baseCode.trim() : "";
        if (cleanBase.isEmpty()) {
            cleanBase = "JOB_IMP_" + System.currentTimeMillis();
        }
        if (cleanBase.length() > 64) {
            cleanBase = cleanBase.substring(0, 64);
        }
        String candidate = cleanBase;
        int idx = 2;
        while (usedCodesUpper.contains(candidate.toUpperCase())) {
            String suf = "_" + (idx++);
            int maxLen = Math.max(1, 64 - suf.length());
            candidate = (cleanBase.length() > maxLen ? cleanBase.substring(0, maxLen) : cleanBase) + suf;
        }
        return candidate;
    }

    private static String pickUniqueJobName(String baseName, Set<String> usedNamesLower) {
        String cleanBase = baseName != null ? baseName.trim() : "";
        if (cleanBase.isEmpty()) {
            cleanBase = "导入映射任务";
        }
        if (cleanBase.length() > 128) {
            cleanBase = cleanBase.substring(0, 128);
        }
        String candidate = cleanBase;
        int idx = 2;
        while (usedNamesLower.contains(candidate.toLowerCase())) {
            String suf = " (" + (idx++) + ")";
            int maxLen = Math.max(1, 128 - suf.length());
            candidate = (cleanBase.length() > maxLen ? cleanBase.substring(0, maxLen) : cleanBase) + suf;
        }
        return candidate;
    }

    private static class ParsedImportJob {
        String sourceJobCode;
        String sourceJobName;
        Integer enabled;
        String dslJson;
        String uiLayoutJson;
        List<String> dependsOn;
    }

    private static class PlannedImportJob {
        ParsedImportJob parsed;
        String action; // CREATED / OVERWRITTEN / SKIPPED
        MigMappingJob existingTarget;
        String finalCode;
        String finalName;
        String message;
    }

    @Data
    public static class ImportJobsReq {
        private Map<String, Object> payload;
        /** RENAME (default) | OVERWRITE | SKIP */
        private String conflictStrategy = "RENAME";
        private Boolean rewriteSchema = Boolean.TRUE;
        private Boolean importDicts = Boolean.TRUE;
        private List<Integer> selectedIndices;
    }

    @Data
    public static class ImportJobItemResult {
        private String sourceJobCode;
        private String sourceJobName;
        private Long finalJobId;
        private String finalJobCode;
        private String finalJobName;
        private String action; // CREATED / OVERWRITTEN / SKIPPED
        private String message;
    }

    @Data
    public static class ImportJobsResult {
        private int totalInFile;
        private int createdCount;
        private int overwrittenCount;
        private int skippedCount;
        private int importedDictsCount;
        private List<ImportJobItemResult> items = new ArrayList<ImportJobItemResult>();
    }

    @Data
    public static class IdMapProviderDto {
        private Long jobId;
        private String jobCode;
        private String jobName;
        private Integer enabled;
        private String sourceTable;
        private String sourceMode;
        private String sourceBaseAlias;
        private List<String> sourcePkCols = new ArrayList<String>();
        private List<String> targetTables = new ArrayList<String>();
        private String primaryTargetTable;
        private String targetPkCol;
        private String pkGenExpr;
        private boolean idMappingEnabled;
        private String domain;
        private String oldKeyExpr;
        private String newKeyExpr;
        private boolean canAutoEnable;
        @JsonIgnore
        private boolean modified;
    }

    @Data
    public static class EnableIdMappingReq {
        private Long projectId;
        private Integer expectedVersion;
        private String oldKeyExpr;
        private String domain;
        private Boolean trimOldKey;
        private String targetTable;
        private String triggeredByJobName;
    }
}
