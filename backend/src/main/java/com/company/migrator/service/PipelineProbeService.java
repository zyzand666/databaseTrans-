package com.company.migrator.service;

import com.company.migrator.common.BizException;
import com.company.migrator.common.ErrorCode;
import com.company.migrator.common.SnowflakeIdGenerator;
import com.company.migrator.config.MigratorProperties;
import com.company.migrator.datasource.DynamicDataSourceManager;
import com.company.migrator.dto.TableSequenceConfig;
import com.company.migrator.dto.dsl.MappingJobDsl;
import com.company.migrator.engine.LookupBatchPrefetcher;
import com.company.migrator.engine.SequenceBlockAllocator;
import com.company.migrator.engine.SourceSqlBuilder;
import com.company.migrator.engine.TableSequenceManager;
import com.company.migrator.engine.TargetLookupCache;
import com.company.migrator.engine.TransformEngine;
import com.company.migrator.entity.MigDatasource;
import com.company.migrator.entity.MigMappingJob;
import com.company.migrator.entity.MigProject;
import com.company.migrator.mapper.MigDatasourceMapper;
import com.company.migrator.mapper.MigMappingJobMapper;
import com.company.migrator.mapper.MigProjectMapper;
import com.company.migrator.spi.DbDialect;
import com.company.migrator.spi.DialectRegistry;
import com.company.migrator.spi.MetadataInspector;
import com.company.migrator.spi.SqlQuoter;
import com.company.migrator.spi.impl.generic.GenericJdbcBulkWriter;
import com.company.migrator.spi.model.CanonicalType;
import com.company.migrator.spi.model.ColumnMeta;
import com.company.migrator.spi.model.RowData;
import com.company.migrator.spi.model.RowSchema;
import com.company.migrator.spi.model.SequenceMeta;
import com.company.migrator.spi.model.TableMeta;
import com.company.migrator.spi.model.TableSummary;
import com.company.migrator.spi.model.TargetRow;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Time;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import lombok.Data;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 10 秒端到端链路极限探针服务（零副作用、零落库）：
 * - Phase 1 (sourceRead): 编译真实源 SQL，拉取最多 sampleRows 行（10s 自动截断），测量 TTFB、纯读 TPS 与估算 MB/s。
 * - Phase 2 (transform): 使用只读隔离的 SequenceBlockAllocator + 不回写 DB 的 TableSequence 空视图，测量纯转换吞吐与零脚本快路径命中。
 * - Phase 3 (targetWrite): 在 autoCommit=false 事务内执行批量写入并无条件 ROLLBACK，测量目标库网络 RTT 与写入极限，异常自动降级为 RTT 探测不抛 500。
 */
@Service
public class PipelineProbeService {

    private static final Logger log = LoggerFactory.getLogger(PipelineProbeService.class);

    public static final int DEFAULT_SAMPLE_ROWS = 20_000;
    public static final int MAX_SAMPLE_ROWS = 50_000;
    public static final int DEFAULT_TARGET_WRITE_ROWS = 5_000;
    public static final int MAX_TARGET_WRITE_ROWS = 10_000;
    private static final long TOTAL_PROBE_BUDGET_NS = 10_000_000_000L;
    private static final long PHASE_READ_MAX_NS = 5_000_000_000L;
    private static final long PHASE_TRANSFORM_MAX_NS = 3_000_000_000L;
    private static final long PHASE_WRITE_MAX_NS = 3_000_000_000L;
    private static final int MAX_CONCURRENT_PROBES = 2;
    private static final long PROBE_SEQ_SEED = 900_000_001L;
    private static final int BYTE_ESTIMATE_SAMPLE_ROWS = 500;
    private static final DateTimeFormatter PROBE_TIME_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final Semaphore globalProbeSemaphore = new Semaphore(MAX_CONCURRENT_PROBES, true);
    private final Set<Long> inflightJobProbes = ConcurrentHashMap.newKeySet();

    private final MigMappingJobMapper mappingJobMapper;
    private final MigProjectMapper projectMapper;
    private final MigDatasourceMapper datasourceMapper;
    private final DynamicDataSourceManager dsManager;
    private final DialectRegistry dialectRegistry;
    private final MetadataService metadataService;
    private final DictService dictService;
    private final AuditLogService auditLogService;
    private final MigratorProperties properties;
    private final ObjectMapper objectMapper;
    private final TransformEngine transformEngine;

    public PipelineProbeService(
            MigMappingJobMapper mappingJobMapper,
            MigProjectMapper projectMapper,
            MigDatasourceMapper datasourceMapper,
            DynamicDataSourceManager dsManager,
            DialectRegistry dialectRegistry,
            MetadataService metadataService,
            DictService dictService,
            AuditLogService auditLogService,
            MigratorProperties properties,
            ObjectMapper objectMapper,
            SnowflakeIdGenerator snowflake) {
        this.mappingJobMapper = mappingJobMapper;
        this.projectMapper = projectMapper;
        this.datasourceMapper = datasourceMapper;
        this.dsManager = dsManager;
        this.dialectRegistry = dialectRegistry;
        this.metadataService = metadataService;
        this.dictService = dictService;
        this.auditLogService = auditLogService;
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.transformEngine = new TransformEngine(snowflake);
    }

    @Data
    public static class PipelineProbeRequest {
        private Integer sampleRows;
        private Boolean testTargetWrite;
        private Integer targetWriteRows;
    }

    @Data
    public static class SourceReadProbe {
        private String status;
        private int sampleRows;
        private long ttfbMs;
        private long elapsedMs;
        private double rowsPerSec;
        private double estimatedMbPerSec;
        private String message;
    }

    @Data
    public static class TransformProbe {
        private String status;
        private int sampleRows;
        private long elapsedMs;
        private double rowsPerSec;
        private boolean zeroAviatorFastPath;
        private boolean hasLookups;
        private String message;
    }

    @Data
    public static class TargetWriteProbe {
        private String status;
        private int sampleRows;
        private long elapsedMs;
        private long rttMs;
        private double rowsPerSec;
        private boolean rolledBack;
        private String writeModeTested;
        private String message;
    }

    @Data
    public static class PipelineProbeResult {
        private Long jobId;
        private String jobCode;
        private String jobName;
        private String sourceTable;
        private String targetTable;
        private String probedAt;
        private long totalElapsedMs;
        private SourceReadProbe sourceRead;
        private TransformProbe transform;
        private TargetWriteProbe targetWrite;
        private String bottleneckPhase;
        private String bottleneckLabel;
        private String diagnosis;
        private List<String> prescriptions = new ArrayList<String>();
        private Long estimatedSourceTotalRows;
        private Double estimatedMinEtaSeconds;
        private Integer recommendedShards;
    }

    public PipelineProbeResult probeJob(Long jobId, PipelineProbeRequest req) {
        if (jobId == null) {
            throw new BizException(ErrorCode.INVALID_PARAM, "jobId 不能为空");
        }
        if (!inflightJobProbes.add(jobId)) {
            throw new BizException(ErrorCode.INVALID_PARAM, "当前任务已有正在执行的链路探针，请等待完成（约数秒）后再试");
        }
        boolean permitAcquired = globalProbeSemaphore.tryAcquire();
        if (!permitAcquired) {
            inflightJobProbes.remove(jobId);
            throw new BizException(ErrorCode.INVALID_PARAM, "系统当前同时运行的链路探针已达上限（" + MAX_CONCURRENT_PROBES + "），请稍候重试");
        }
        try {
            return doProbeJob(jobId, req);
        } finally {
            globalProbeSemaphore.release();
            inflightJobProbes.remove(jobId);
        }
    }

    private PipelineProbeResult doProbeJob(Long jobId, PipelineProbeRequest req) {
        long totalStartNs = System.nanoTime();
        long totalDeadlineNs = totalStartNs + TOTAL_PROBE_BUDGET_NS;
        MigMappingJob job = mappingJobMapper.selectById(jobId);
        if (job == null || (job.getDeleted() != null && job.getDeleted().intValue() != 0)) {
            throw new BizException(ErrorCode.NOT_FOUND, "映射任务不存在: " + jobId);
        }
        MigProject project = projectMapper.selectById(job.getProjectId());
        if (project == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "迁移项目不存在: " + job.getProjectId());
        }
        MigDatasource sourceDs = datasourceMapper.selectById(project.getSourceDsId());
        MigDatasource targetDs = datasourceMapper.selectById(project.getTargetDsId());
        if (sourceDs == null || targetDs == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "项目关联的源或目标数据源不存在");
        }

        MappingJobDsl dsl;
        try {
            dsl = objectMapper.readValue(job.getDslJson(), MappingJobDsl.class);
        } catch (Exception ex) {
            throw new BizException(ErrorCode.DSL_INVALID, "任务 DSL 解析失败: " + ex.getMessage(), ex);
        }

        int sampleRowsLimit = resolveSampleRows(req);
        boolean testTargetWrite = (req == null || req.getTestTargetWrite() == null) || req.getTestTargetWrite().booleanValue();
        int targetWriteLimit = resolveTargetWriteRows(req, sampleRowsLimit);

        DbDialect srcDialect = dialectRegistry.get(sourceDs.getDbType());
        DbDialect tgtDialect = dialectRegistry.get(targetDs.getDbType());

        PipelineProbeResult result = new PipelineProbeResult();
        result.setJobId(job.getId());
        result.setJobCode(job.getJobCode());
        result.setJobName(job.getJobName());
        result.setSourceTable(resolveSourceLabel(dsl));
        result.setTargetTable(resolvePrimaryTargetLabel(dsl));
        result.setProbedAt(LocalDateTime.now().format(PROBE_TIME_FMT));

        Map<String, List<ColumnMeta>> targetColMetas = loadTargetColumnMetas(project, targetDs, tgtDialect, dsl);

        // Phase 1: Source Read Probe
        SourceReadProbe sourceRead = new SourceReadProbe();
        result.setSourceRead(sourceRead);
        List<RowData> sampledRows = new ArrayList<RowData>();
        RowSchema rowSchema = null;
        SourceSqlBuilder.CompiledSourceSql compiledSource = null;
        Long estimatedTotalRows = null;

        try (Connection srcConn = dsManager.getConnection(sourceDs)) {
            MetadataInspector cachedSrcInspector = buildCachedInspector(
                    project.getSourceDsId(), project.getSourceSchema(), srcDialect.metadataInspector());
            boolean enablePruning = properties == null || properties.isEnableColumnPruning();
            boolean enablePushdown = properties != null && properties.isEnableSourceLookupJoinPushdown();
            compiledSource = SourceSqlBuilder.build(
                    dsl, project.getSourceSchema(), srcConn, cachedSrcInspector,
                    srcDialect.sqlQuoter(), transformEngine, enablePruning, enablePushdown);

            long readDeadlineNs = Math.min(totalDeadlineNs, System.nanoTime() + PHASE_READ_MAX_NS);
            rowSchema = runSourceReadPhase(srcConn, srcDialect, dsl, compiledSource,
                    sampleRowsLimit, sampledRows, sourceRead, readDeadlineNs);

            estimatedTotalRows = estimateSourceTotalRowsFast(
                    project.getSourceDsId(), project.getSourceSchema(), srcConn, srcDialect, dsl);
            if (estimatedTotalRows != null && estimatedTotalRows.longValue() < sampledRows.size()) {
                estimatedTotalRows = Long.valueOf(sampledRows.size());
            }
            result.setEstimatedSourceTotalRows(estimatedTotalRows);
        } catch (Exception ex) {
            log.warn("Pipeline probe Phase 1 (sourceRead) failed for job {}: {}", job.getJobCode(), ex.getMessage());
            sourceRead.setStatus("FAILED");
            sourceRead.setSampleRows(sampledRows.size());
            sourceRead.setMessage("源库查询探测失败: " + safeMsg(ex));
        }

        // Phase 2: Transform Probe
        TransformProbe transformProbe = new TransformProbe();
        result.setTransform(transformProbe);
        List<TargetRow> primaryTargetSamples = new ArrayList<TargetRow>();
        MappingJobDsl.TargetTableSpec primaryTargetSpec =
                (dsl.getTargets() != null && !dsl.getTargets().isEmpty()) ? dsl.getTargets().get(0) : null;
        double fanoutRatio = 1.0;

        if (!"OK".equals(sourceRead.getStatus()) || sampledRows.isEmpty() || rowSchema == null) {
            transformProbe.setStatus("SKIPPED");
            transformProbe.setMessage("OK".equals(sourceRead.getStatus())
                    ? "源查询返回 0 行样本，跳过转换阶段测速"
                    : "源库读取阶段未成功，跳过转换阶段测速");
        } else {
            long transDeadlineNs = Math.min(totalDeadlineNs, System.nanoTime() + PHASE_TRANSFORM_MAX_NS);
            fanoutRatio = runTransformPhase(project, sourceDs, targetDs, srcDialect, tgtDialect, dsl,
                    compiledSource, rowSchema, sampledRows, targetColMetas,
                    primaryTargetSpec, targetWriteLimit, primaryTargetSamples, transformProbe, transDeadlineNs);
        }

        // Phase 3: Target Write Probe (strictly zero-commit with unconditional ROLLBACK)
        TargetWriteProbe targetWriteProbe = new TargetWriteProbe();
        result.setTargetWrite(targetWriteProbe);
        if (!testTargetWrite) {
            targetWriteProbe.setStatus("SKIPPED");
            targetWriteProbe.setRolledBack(true);
            targetWriteProbe.setWriteModeTested("DISABLED");
            targetWriteProbe.setMessage("未启用目标库写入探测");
        } else if (primaryTargetSpec == null || primaryTargetSamples.isEmpty()) {
            targetWriteProbe.setStatus("SKIPPED");
            targetWriteProbe.setRolledBack(true);
            targetWriteProbe.setWriteModeTested("SKIPPED");
            targetWriteProbe.setMessage("无可写入的目标转换样本行，跳过目标写入探测");
        } else {
            long writeDeadlineNs = Math.min(totalDeadlineNs, System.nanoTime() + PHASE_WRITE_MAX_NS);
            runTargetWritePhase(project, targetDs, tgtDialect, primaryTargetSpec,
                    targetColMetas, primaryTargetSamples, targetWriteProbe, writeDeadlineNs);
        }

        // Synthesize diagnosis, bottleneck phase, ETA & recommended shards
        finalizeProbeDiagnosis(result, fanoutRatio);
        result.setTotalElapsedMs(Math.max(1L, nsToMs(System.nanoTime() - totalStartNs)));

        if (auditLogService != null) {
            try {
                auditLogService.recordSuccess(
                        "JOB",
                        "PIPELINE_PROBE",
                        job.getJobCode(),
                        job.getProjectId(),
                        String.format("10 秒链路极限探针完成: 瓶颈=%s, 读=%.0f行/s, 转=%.0f行/s, 写=%s(%.0f行/s), 回滚=%s",
                                result.getBottleneckLabel(),
                                sourceRead.getRowsPerSec(),
                                transformProbe.getRowsPerSec(),
                                targetWriteProbe.getStatus(),
                                targetWriteProbe.getRowsPerSec(),
                                targetWriteProbe.isRolledBack()));
            } catch (Exception ignored) {
            }
        }
        return result;
    }

    private RowSchema runSourceReadPhase(
            Connection srcConn,
            DbDialect srcDialect,
            MappingJobDsl dsl,
            SourceSqlBuilder.CompiledSourceSql compiledSource,
            int sampleRowsLimit,
            List<RowData> outRows,
            SourceReadProbe probe,
            long phaseDeadlineNs) throws Exception {
        String baseSql = compiledSource.getSql();
        String limitedSql = srcDialect.sqlQuoter().wrapLimit(baseSql, sampleRowsLimit);
        boolean isCustomSql = dsl.getSource() != null && "CUSTOM_SQL".equalsIgnoreCase(dsl.getSource().getMode());
        try {
            return executeSourceSampleQuery(srcConn, srcDialect, limitedSql, sampleRowsLimit, compiledSource, outRows, probe, phaseDeadlineNs);
        } catch (Exception ex) {
            if (isCustomSql && SourceSqlBuilder.shouldFallbackUnwrappedCustomSql(ex, baseSql)) {
                outRows.clear();
                return executeSourceSampleQuery(srcConn, srcDialect, baseSql, sampleRowsLimit, compiledSource, outRows, probe, phaseDeadlineNs);
            }
            throw ex;
        }
    }

    private RowSchema executeSourceSampleQuery(
            Connection srcConn,
            DbDialect srcDialect,
            String sql,
            int sampleRowsLimit,
            SourceSqlBuilder.CompiledSourceSql compiledSource,
            List<RowData> outRows,
            SourceReadProbe probe,
            long phaseDeadlineNs) throws SQLException {
        boolean needCursorTxn = isPostgresFamily(srcDialect);
        boolean changedAutoCommit = false;
        boolean origReadOnly = false;
        boolean changedReadOnly = false;
        try {
            try {
                origReadOnly = srcConn.isReadOnly();
                if (!origReadOnly) {
                    srcConn.setReadOnly(true);
                    changedReadOnly = true;
                }
            } catch (Throwable ignored) {
            }
            if (needCursorTxn && srcConn.getAutoCommit()) {
                srcConn.setAutoCommit(false);
                changedAutoCommit = true;
            }
            int fetchSize = properties != null ? Math.min(2000, Math.max(200, properties.getDefaultFetchSize())) : 2000;
            try (PreparedStatement ps = srcConn.prepareStatement(
                    sql, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY)) {
                try {
                    int remainingSec = Math.max(2, (int) Math.ceil((phaseDeadlineNs - System.nanoTime()) / 1_000_000_000.0));
                    ps.setQueryTimeout(Math.min(6, remainingSec));
                } catch (Throwable ignored) {
                }
                try {
                    ps.setFetchSize(fetchSize);
                } catch (Throwable ignored) {
                }

                long startNs = System.nanoTime();
                long ttfbNs = -1L;
                boolean truncatedByTimeout = false;
                long estimatedSampleBytes = 0L;
                int byteSampledRows = 0;

                try (ResultSet rs = ps.executeQuery()) {
                    ResultSetMetaData rsmd = rs.getMetaData();
                    int colCount = rsmd.getColumnCount();
                    List<String> colNames = SourceSqlBuilder.extractUniqueColumnLabels(
                            rsmd, compiledSource.getColumnAliases());
                    List<CanonicalType> colTypes = new ArrayList<CanonicalType>(colCount);
                    ColumnMeta[] colMetasArr = new ColumnMeta[colCount];
                    for (int i = 1; i <= colCount; i++) {
                        ColumnMeta cm = i <= compiledSource.getColumnMetas().size()
                                ? compiledSource.getColumnMetas().get(i - 1) : null;
                        colMetasArr[i - 1] = cm;
                        colTypes.add(cm != null ? cm.getCanonicalType() : CanonicalType.STRING);
                    }
                    RowSchema rowSchema = new RowSchema(colNames, colTypes, compiledSource.getPkColumnAliases());

                    int count = 0;
                    while (count < sampleRowsLimit && rs.next()) {
                        if (ttfbNs < 0L) {
                            ttfbNs = Math.max(0L, System.nanoTime() - startNs);
                        }
                        RowData row = new RowData(colCount);
                        long rowBytes = 0L;
                        boolean measureBytes = byteSampledRows < BYTE_ESTIMATE_SAMPLE_ROWS;
                        for (int i = 1; i <= colCount; i++) {
                            Object val = srcDialect.typeMapper().readValue(rs, i, colMetasArr[i - 1]);
                            row.set(i - 1, val);
                            if (measureBytes) {
                                rowBytes += estimateValueBytes(val);
                            }
                        }
                        if (measureBytes) {
                            estimatedSampleBytes += rowBytes;
                            byteSampledRows++;
                        }
                        outRows.add(row);
                        count++;
                        // Check shared wall-clock budget every 256 rows (zero per-row nanoTime overhead)
                        if ((count & 0xFF) == 0 && System.nanoTime() >= phaseDeadlineNs) {
                            truncatedByTimeout = true;
                            break;
                        }
                    }

                    long totalNs = Math.max(1L, System.nanoTime() - startNs);
                    if (ttfbNs < 0L) {
                        ttfbNs = totalNs;
                    }
                    double elapsedSec = (double) totalNs / 1_000_000_000.0;
                    double tps = count > 0 ? round1((double) count / elapsedSec) : 0.0;
                    double totalEstimatedBytes = (byteSampledRows > 0 && count > 0)
                            ? ((double) estimatedSampleBytes / (double) byteSampledRows) * (double) count
                            : 0.0;
                    double mbPerSec = totalEstimatedBytes > 0.0
                            ? round2((totalEstimatedBytes / (1024.0 * 1024.0)) / elapsedSec)
                            : 0.0;

                    probe.setStatus("OK");
                    probe.setSampleRows(count);
                    probe.setTtfbMs(nsToMs(ttfbNs));
                    probe.setElapsedMs(Math.max(1L, nsToMs(totalNs)));
                    probe.setRowsPerSec(tps);
                    probe.setEstimatedMbPerSec(mbPerSec);
                    if (count == 0) {
                        probe.setMessage("源库查询执行成功但返回 0 行数据");
                    } else if (truncatedByTimeout) {
                        probe.setMessage("达到 10 秒安全上限已自动截断，实测拉取 " + count + " 行");
                    } else {
                        probe.setMessage("已从源库拉取 " + count + " 行真实样本");
                    }
                    return rowSchema;
                }
            }
        } finally {
            if (changedAutoCommit) {
                try {
                    srcConn.rollback();
                } catch (Exception ignored) {
                }
                try {
                    srcConn.setAutoCommit(true);
                } catch (Exception ignored) {
                }
            }
            if (changedReadOnly) {
                try {
                    srcConn.setReadOnly(origReadOnly);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private double runTransformPhase(
            MigProject project,
            MigDatasource sourceDs,
            MigDatasource targetDs,
            DbDialect srcDialect,
            DbDialect tgtDialect,
            MappingJobDsl dsl,
            SourceSqlBuilder.CompiledSourceSql compiledSource,
            RowSchema rowSchema,
            List<RowData> sampledRows,
            Map<String, List<ColumnMeta>> targetColMetas,
            MappingJobDsl.TargetTableSpec primaryTargetSpec,
            int targetWriteLimit,
            List<TargetRow> outPrimaryRows,
            TransformProbe probe,
            long phaseDeadlineNs) {
        TargetLookupCache targetLookupCache = null;
        TargetLookupCache sourceLookupCache = null;
        try {
            boolean enableNotNull = properties == null || properties.isEnableClientNotNullPrecheck();
            TransformEngine.PreparedTransformPlan plan = transformEngine.preparePlan(
                    rowSchema, dsl, targetColMetas, enableNotNull,
                    compiledSource != null ? compiledSource.getPushedSourceLookups() : null);

            boolean zeroAviator = !plan.usesAviatorEnv();
            boolean hasAnyLookups = LookupBatchPrefetcher.hasAnyLookups(dsl);
            probe.setZeroAviatorFastPath(zeroAviator);
            probe.setHasLookups(hasAnyLookups);

            // Isolated read-only sequence allocator & read-only TableSequence view (zero DB writeback, zero IdMap mutation)
            SequenceBlockAllocator isolatedSeqAlloc = new SequenceBlockAllocator();
            if (dsl.getTargets() != null) {
                for (MappingJobDsl.TargetTableSpec ts : dsl.getTargets()) {
                    if (ts != null && ts.getTable() != null && !ts.getTable().trim().isEmpty()) {
                        isolatedSeqAlloc.initTableCursor(ts.getTable(), PROBE_SEQ_SEED);
                    }
                }
            }
            TransformEngine.TableSequenceProvider isolatedTableSeq = createReadOnlyTableSequenceProvider(
                    project, targetDs, tgtDialect);
            Map<String, Map<String, String>> dicts = dictService != null
                    ? dictService.loadProjectDicts(project.getId())
                    : Collections.<String, Map<String, String>>emptyMap();

            LookupBatchPrefetcher prefetcher = null;
            if (hasAnyLookups) {
                prefetcher = LookupBatchPrefetcher.compile(dsl, rowSchema);
                if (compiledSource != null && !compiledSource.getPushedSourceLookupKeys().isEmpty()) {
                    prefetcher.markPushedSourceLookups(compiledSource.getPushedSourceLookupKeys());
                }
                if (prefetcher.hasTargetLookups()) {
                    targetLookupCache = new TargetLookupCache(
                            dsManager, targetDs, tgtDialect, project.getTargetSchema(), "targetSql/targetRow");
                    targetLookupCache.beginChunkPrefetchScope();
                }
                if (prefetcher.hasActiveSourceLookups()) {
                    sourceLookupCache = new TargetLookupCache(
                            dsManager, sourceDs, srcDialect, project.getSourceSchema(), "sourceSql/sourceRow");
                    sourceLookupCache.beginChunkPrefetchScope();
                }
            }

            TransformEngine.TransformContext ctx = new TransformEngine.TransformContext(
                    isolatedSeqAlloc.newShardSequenceView(),
                    dicts,
                    null, // Never touch real project IdMapStore
                    targetLookupCache,
                    sourceLookupCache,
                    isolatedTableSeq);

            final String primaryTargetKey = primaryTargetSpec != null
                    ? (primaryTargetSpec.getTargetId() != null ? primaryTargetSpec.getTargetId() : primaryTargetSpec.getTable())
                    : null;
            final int[] producedCount = new int[]{0};
            final TransformEngine.TargetRowSink sink = new TransformEngine.TargetRowSink() {
                @Override
                public void accept(String targetKey, TargetRow targetRow) {
                    producedCount[0]++;
                    if (primaryTargetKey != null && primaryTargetKey.equals(targetKey)
                            && outPrimaryRows.size() < targetWriteLimit) {
                        outPrimaryRows.add(targetRow);
                    }
                }
            };

            TransformEngine.ReusableRowEnv reusableEnv = plan.newReusableEnv();
            int lookupBatchSize = properties != null && properties.getLookupBatchSize() > 0
                    ? properties.getLookupBatchSize() : 300;
            int lookupCompositeBatchSize = properties != null && properties.getLookupCompositeBatchSize() > 0
                    ? properties.getLookupCompositeBatchSize() : 150;
            AtomicBoolean cancelled = new AtomicBoolean(false);

            long startNs = System.nanoTime();
            int processed = 0;
            int failedRows = 0;
            int chunkStep = 500;
            for (int offset = 0; offset < sampledRows.size(); offset += chunkStep) {
                int end = Math.min(sampledRows.size(), offset + chunkStep);
                List<RowData> subChunk = sampledRows.subList(offset, end);
                if (prefetcher != null && (targetLookupCache != null || sourceLookupCache != null)) {
                    prefetcher.prefetchChunk(subChunk, rowSchema, targetLookupCache, sourceLookupCache,
                            lookupBatchSize, lookupCompositeBatchSize, cancelled);
                }
                for (int i = 0; i < subChunk.size(); i++) {
                    RowData row = subChunk.get(i);
                    try {
                        transformEngine.transformRowInto(
                                row, rowSchema, dsl, targetColMetas,
                                tgtDialect.typeMapper(), ctx, plan, reusableEnv, sink);
                    } catch (Exception rowEx) {
                        failedRows++;
                    }
                    processed++;
                }
                if (System.nanoTime() >= phaseDeadlineNs) {
                    break;
                }
            }
            long elapsedNs = Math.max(1L, System.nanoTime() - startNs);
            double elapsedSec = (double) elapsedNs / 1_000_000_000.0;
            double tps = processed > 0 ? round1((double) processed / elapsedSec) : 0.0;
            double fanoutRatio = (processed > 0 && producedCount[0] > 0)
                    ? ((double) producedCount[0] / (double) processed) : 1.0;

            probe.setStatus("OK");
            probe.setSampleRows(processed);
            probe.setElapsedMs(Math.max(1L, nsToMs(elapsedNs)));
            probe.setRowsPerSec(tps);
            StringBuilder msg = new StringBuilder();
            msg.append("纯内存转换 ").append(processed).append(" 行（输出 ").append(producedCount[0]).append(" 行）");
            if (zeroAviator) {
                msg.append("，已命中零脚本快路径");
            }
            if (failedRows > 0) {
                msg.append("，其中 ").append(failedRows).append(" 行规则校验异常（已跳过）");
            }
            probe.setMessage(msg.toString());
            return fanoutRatio;
        } catch (Exception ex) {
            log.warn("Pipeline probe Phase 2 (transform) failed: {}", ex.getMessage());
            probe.setStatus("FAILED");
            probe.setMessage("规则转换测速失败: " + safeMsg(ex));
            return 1.0;
        } finally {
            if (targetLookupCache != null) {
                try { targetLookupCache.clearChunkPrefetchScope(); } catch (Exception ignored) {}
                try { targetLookupCache.close(); } catch (Exception ignored) {}
            }
            if (sourceLookupCache != null) {
                try { sourceLookupCache.clearChunkPrefetchScope(); } catch (Exception ignored) {}
                try { sourceLookupCache.close(); } catch (Exception ignored) {}
            }
        }
    }

    private void runTargetWritePhase(
            MigProject project,
            MigDatasource targetDs,
            DbDialect tgtDialect,
            MappingJobDsl.TargetTableSpec targetSpec,
            Map<String, List<ColumnMeta>> targetColMetas,
            List<TargetRow> sampleRows,
            TargetWriteProbe probe,
            long phaseDeadlineNs) {
        String tKey = targetSpec.getTargetId() != null ? targetSpec.getTargetId() : targetSpec.getTable();
        List<MappingJobDsl.FieldMappingSpec> fms = MappingJobDsl.effectiveFieldMappings(targetSpec);
        if (fms.isEmpty()) {
            probe.setStatus("SKIPPED");
            probe.setRolledBack(true);
            probe.setWriteModeTested("SKIPPED");
            probe.setMessage("主目标表未配置有效字段映射，跳过目标写入探测");
            return;
        }

        SqlQuoter quoter = tgtDialect.sqlQuoter();
        String tSchema = (targetSpec.getSchema() != null && !targetSpec.getSchema().trim().isEmpty())
                ? targetSpec.getSchema().trim() : project.getTargetSchema();
        String qualifiedTarget = quoter.qualifyTable(tSchema, targetSpec.getTable());

        List<ColumnMeta> allTargetCols = targetColMetas.get(tKey);
        Map<String, ColumnMeta> colByLower = new HashMap<String, ColumnMeta>();
        if (allTargetCols != null) {
            for (ColumnMeta c : allTargetCols) {
                if (c != null && c.getName() != null) {
                    colByLower.put(c.getName().toLowerCase(Locale.ROOT), c);
                }
            }
        }

        StringBuilder colsSql = new StringBuilder();
        StringBuilder phSql = new StringBuilder();
        List<ColumnMeta> orderedMetas = new ArrayList<ColumnMeta>(fms.size());
        for (int i = 0; i < fms.size(); i++) {
            String rawCol = fms.get(i) != null ? fms.get(i).getTargetCol() : null;
            if (rawCol == null || rawCol.trim().isEmpty()) {
                continue;
            }
            String colName = rawCol.trim();
            if (orderedMetas.size() > 0) {
                colsSql.append(", ");
                phSql.append(", ");
            }
            colsSql.append(quoter.quoteIdentifier(colName));
            phSql.append("?");
            orderedMetas.add(colByLower.get(colName.toLowerCase(Locale.ROOT)));
        }
        if (orderedMetas.isEmpty()) {
            probe.setStatus("SKIPPED");
            probe.setRolledBack(true);
            probe.setWriteModeTested("SKIPPED");
            probe.setMessage("主目标表未配置有效目标列，跳过目标写入探测");
            return;
        }
        String insertSql = "INSERT INTO " + qualifiedTarget + " (" + colsSql + ") VALUES (" + phSql + ")";

        Connection tgtConn = null;
        boolean origAutoCommit = true;
        boolean rolledBack = false;
        boolean identityInsertEnabled = false;
        boolean writeSucceeded = false;
        int written = 0;
        boolean truncatedByTimeout = false;
        long measuredRttMs = 0L;

        try {
            tgtConn = dsManager.getConnection(targetDs);
            measuredRttMs = measureTargetRttMs(tgtConn, quoter);
            probe.setRttMs(measuredRttMs);

            origAutoCommit = tgtConn.getAutoCommit();
            tgtConn.setAutoCommit(false);

            boolean isDm = "DM8".equalsIgnoreCase(tgtDialect.dbType());
            if (isDm) {
                boolean hasIdentity = false;
                for (ColumnMeta cm : orderedMetas) {
                    if (cm != null && cm.isAutoIncrement()) {
                        hasIdentity = true;
                        break;
                    }
                }
                if (hasIdentity) {
                    try (Statement idSt = tgtConn.createStatement()) {
                        idSt.execute("SET IDENTITY_INSERT " + qualifiedTarget + " ON");
                        identityInsertEnabled = true;
                    } catch (SQLException ignored) {
                    }
                }
            }

            int configuredBs = (targetSpec.getWriteStrategy() != null && targetSpec.getWriteStrategy().getBatchSize() > 0)
                    ? targetSpec.getWriteStrategy().getBatchSize() : 1000;
            int subBatchSize = Math.min(Math.max(100, configuredBs), 1000);

            long writeStartNs = System.nanoTime();
            try (PreparedStatement ps = tgtConn.prepareStatement(insertSql)) {
                try {
                    int remainingSec = Math.max(2, (int) Math.ceil((phaseDeadlineNs - System.nanoTime()) / 1_000_000_000.0));
                    ps.setQueryTimeout(Math.min(5, remainingSec));
                } catch (Throwable ignored) {
                }
                int pending = 0;
                for (int i = 0; i < sampleRows.size(); i++) {
                    bindTargetRow(ps, sampleRows.get(i), orderedMetas);
                    ps.addBatch();
                    pending++;
                    if (pending >= subBatchSize) {
                        ps.executeBatch();
                        written += pending;
                        pending = 0;
                        if (System.nanoTime() >= phaseDeadlineNs) {
                            truncatedByTimeout = true;
                            break;
                        }
                    }
                }
                if (pending > 0) {
                    ps.executeBatch();
                    written += pending;
                }
            }
            long elapsedNs = Math.max(1L, System.nanoTime() - writeStartNs);
            double elapsedSec = (double) elapsedNs / 1_000_000_000.0;
            double tps = written > 0 ? round1((double) written / elapsedSec) : 0.0;

            writeSucceeded = true;
            probe.setStatus("OK");
            probe.setSampleRows(written);
            probe.setElapsedMs(Math.max(1L, nsToMs(elapsedNs)));
            probe.setRowsPerSec(tps);
            probe.setWriteModeTested("JDBC_BATCH_TX");
        } catch (Exception ex) {
            if (tgtConn != null) {
                try {
                    tgtConn.rollback();
                    rolledBack = true;
                } catch (SQLException ignored) {
                }
            }
            String errType = (ex instanceof SQLException)
                    ? GenericJdbcBulkWriter.JdbcBatchSession.classifySqlError((SQLException) ex)
                    : ex.getClass().getSimpleName();
            log.info("Pipeline probe Phase 3 (targetWrite) fallback to RTT-only for {}: {}",
                    qualifiedTarget, ex.getMessage());
            probe.setStatus("FALLBACK");
            probe.setSampleRows(0);
            probe.setElapsedMs(measuredRttMs);
            probe.setRttMs(measuredRttMs);
            probe.setRowsPerSec(0.0);
            probe.setWriteModeTested("RTT_ONLY_FALLBACK");
            probe.setMessage("目标写入沙盒受限于目标表约束或写入模式（" + errType + ": " + briefMsg(ex)
                    + "），已安全回滚并降级为目标库网络 RTT 探测（RTT=" + measuredRttMs + " ms）");
        } finally {
            if (tgtConn != null) {
                // ALWAYS rollback FIRST before issuing SET IDENTITY_INSERT OFF (prevents DM8 implicit commit!)
                try {
                    tgtConn.rollback();
                    rolledBack = true;
                } catch (SQLException rbEx) {
                    log.error("Pipeline probe rollback failed on {}: {}", qualifiedTarget, rbEx.getMessage());
                }
                if (identityInsertEnabled) {
                    try (Statement idSt = tgtConn.createStatement()) {
                        idSt.execute("SET IDENTITY_INSERT " + qualifiedTarget + " OFF");
                    } catch (SQLException ignored) {
                    }
                }
                try {
                    tgtConn.setAutoCommit(origAutoCommit);
                } catch (SQLException ignored) {
                }
                try {
                    tgtConn.close();
                } catch (SQLException ignored) {
                }
            }
            probe.setRolledBack(rolledBack);
            if (writeSucceeded) {
                if (rolledBack) {
                    probe.setMessage(truncatedByTimeout
                            ? ("事务沙盒批量写入 " + written + " 行（达到时间上限截断），已强制 ROLLBACK 零落库")
                            : ("事务沙盒批量写入 " + written + " 行，已强制 ROLLBACK 零落库"));
                } else {
                    probe.setStatus("FAILED");
                    probe.setMessage("事务沙盒写入 " + written + " 行后回滚确认失败，请检查目标库连接与事务状态");
                }
            }
        }
    }

    private void finalizeProbeDiagnosis(PipelineProbeResult result, double fanoutRatio) {
        SourceReadProbe sr = result.getSourceRead();
        TransformProbe tr = result.getTransform();
        TargetWriteProbe tw = result.getTargetWrite();

        double effectiveFanout = (Double.isFinite(fanoutRatio) && fanoutRatio > 1.0) ? fanoutRatio : 1.0;
        double readTps = (sr != null && "OK".equals(sr.getStatus())) ? sr.getRowsPerSec() : -1.0;
        double transTps = (tr != null && "OK".equals(tr.getStatus())) ? tr.getRowsPerSec() : -1.0;
        // Normalize target write TPS back to source-row-equivalent TPS for fair comparison on 1:N / M:N jobs
        double rawWriteTps = (tw != null && "OK".equals(tw.getStatus())) ? tw.getRowsPerSec() : -1.0;
        double writeTps = rawWriteTps > 0.0 ? round1(rawWriteTps / effectiveFanout) : -1.0;

        String minPhase = "BALANCED";
        double minTps = Double.MAX_VALUE;
        double maxTps = 0.0;
        int validCount = 0;

        if (readTps > 0.0) {
            validCount++;
            if (readTps < minTps) { minTps = readTps; minPhase = "SOURCE_READ"; }
            if (readTps > maxTps) { maxTps = readTps; }
        }
        if (transTps > 0.0) {
            validCount++;
            if (transTps < minTps) { minTps = transTps; minPhase = "TRANSFORM"; }
            if (transTps > maxTps) { maxTps = transTps; }
        }
        if (writeTps > 0.0) {
            validCount++;
            if (writeTps < minTps) { minTps = writeTps; minPhase = "TARGET_WRITE"; }
            if (writeTps > maxTps) { maxTps = writeTps; }
        }

        if (validCount == 0) {
            result.setBottleneckPhase("BALANCED");
            result.setBottleneckLabel("暂无有效测速样本");
            result.setDiagnosis("当前未采集到有效吞吐样本，请确认源表有数据且连接正常。");
            List<String> rx = new ArrayList<String>();
            rx.add("检查源库连接、WHERE 过滤条件及目标表元数据后再重新发起探针。");
            result.setPrescriptions(rx);
            result.setRecommendedShards(Integer.valueOf(1));
            return;
        }

        if (validCount >= 2 && minTps > 0.0 && (maxTps / minTps) <= 1.35) {
            minPhase = "BALANCED";
        }
        result.setBottleneckPhase(minPhase);
        result.setBottleneckLabel(probePhaseLabel(minPhase));

        int maxCap = properties != null ? Math.max(1, properties.getMaxConcurrentShards()) : 8;
        int recShards = recommendShardsForProbe(result.getEstimatedSourceTotalRows(), maxCap);
        result.setRecommendedShards(Integer.valueOf(recShards));

        if (result.getEstimatedSourceTotalRows() != null && result.getEstimatedSourceTotalRows().longValue() > 0L && minTps > 0.0) {
            double parallelGain = recShards <= 1 ? 1.0 : Math.max(1.0, recShards * 0.75);
            double etaSec = (double) result.getEstimatedSourceTotalRows().longValue() / (minTps * parallelGain);
            result.setEstimatedMinEtaSeconds(Double.valueOf(round1(etaSec)));
        }

        StringBuilder diag = new StringBuilder();
        if ("SOURCE_READ".equals(minPhase)) {
            diag.append("单分片源库读取天花板最低（").append(formatTps(readTps)).append(" 行/秒，TTFB ")
                    .append(sr.getTtfbMs()).append(" ms），整体吞吐主要受限于源库扫描或网络传输。");
        } else if ("TRANSFORM".equals(minPhase)) {
            diag.append("单分片规则转换天花板最低（").append(formatTps(transTps)).append(" 行/秒），")
                    .append(tr.isHasLookups() ? "跨库反查或复杂脚本成为主要耗时点。" : "表达式脚本计算成为 CPU 瓶颈。");
        } else if ("TARGET_WRITE".equals(minPhase)) {
            diag.append("单分片目标写入天花板最低（");
            if (effectiveFanout > 1.05) {
                diag.append("折算源端 ").append(formatTps(writeTps)).append(" 行/秒，写入放大 ")
                        .append(String.format(Locale.ROOT, "%.2fx", effectiveFanout)).append("，");
            } else {
                diag.append(formatTps(rawWriteTps)).append(" 行/秒，");
            }
            diag.append("RTT ").append(tw.getRttMs()).append(" ms），目标库写入与索引/约束开销为主短板。");
        } else {
            diag.append("各可测阶段单分片吞吐较为接近（最低 ").append(formatTps(minTps))
                    .append(" 行/秒），链路无明显单点短板。");
        }
        if (tw != null && "FALLBACK".equals(tw.getStatus())) {
            diag.append("（注：目标写入因约束降级为 RTT 探测，实际写入需按目标库模式评估。）");
        }
        result.setDiagnosis(diag.toString());

        List<String> rx = new ArrayList<String>(3);
        if ("SOURCE_READ".equals(minPhase)) {
            if (recShards <= 1) {
                rx.add("当前源表数据量较小（< 1 万行），保持单分片顺序读取即可（parallelShards=1），避免多分片调度开销；可检查 WHERE 过滤条件索引。");
            } else {
                rx.add("建议开启 " + recShards + " 路并行分片（parallelShards=" + recShards + "）并检查分片列/WHERE 条件索引，成倍放大读端带宽。");
            }
            rx.add("保持列裁剪开启避免读取未映射大字段，如网络 RTT 偏高可适当调大 JDBC fetchSize。");
        } else if ("TRANSFORM".equals(minPhase)) {
            if (tr != null && tr.isHasLookups()) {
                rx.add("检测到任务含跨库反查，建议优先为反查关联列建立索引并启用源库 LEFT JOIN 下推与小表预加载。");
            }
            if (tr != null && !tr.isZeroAviatorFastPath()) {
                rx.add("当前任务未命中零脚本快路径，建议将简单表达式简化为直连/内置转换以释放数倍 CPU 吞吐。");
            }
            if (recShards <= 1) {
                rx.add("当前表体量较小（< 1 万行），保持单分片即可快速完成；大表场景可开启多路分片利用多核 CPU 并发转换。");
            } else {
                rx.add("建议配置 " + recShards + " 路并行分片充分利用多核 CPU 并发转换。");
            }
        } else if ("TARGET_WRITE".equals(minPhase)) {
            rx.add("建议优先使用原生高速写模式（如 openGauss CopyIn）并开启异步双缓冲写线程 + 适当调大 commitBatchCount。");
            if (recShards <= 1) {
                rx.add("当前表体量较小，保持单分片（parallelShards=1）即可；大表全量迁移前可评估暂缓非唯一二级索引以加速写入。");
            } else {
                rx.add("建议并行分片设为 " + recShards + " 路；大表全量迁移前可评估暂缓非唯一二级索引以加速写入。");
            }
        } else {
            if (recShards <= 1) {
                rx.add("链路整体较均衡且表体量较小，保持单分片（parallelShards=1）即可高速完成正式迁移。");
            } else {
                rx.add("链路整体较均衡，建议按预估规模配置 " + recShards + " 路并行分片（parallelShards=" + recShards + "）执行正式迁移。");
            }
        }
        result.setPrescriptions(rx);
    }

    private TransformEngine.TableSequenceProvider createReadOnlyTableSequenceProvider(
            MigProject project, MigDatasource targetDs, DbDialect tgtDialect) {
        try {
            TableSequenceConfig cfg = TableSequenceConfig.fromGlobalConfigJson(project.getGlobalConfigJson(), objectMapper);
            if (cfg != null && cfg.isEnabled()) {
                TableSequenceManager roManager = new TableSequenceManager(
                        dsManager, targetDs, tgtDialect, project.getTargetSchema(), cfg, true);
                return roManager.newJobScopedView(Collections.<String>emptyList());
            }
        } catch (Exception e) {
            log.debug("Read-only TableSequenceManager init skipped during probe: {}", e.getMessage());
        }
        // Fallback isolated in-memory provider (never touches DB)
        final ConcurrentHashMap<String, AtomicLong> localSeqs = new ConcurrentHashMap<String, AtomicLong>();
        return new TransformEngine.TableSequenceProvider() {
            @Override
            public long nextId(String seqCode) {
                String k = seqCode != null ? seqCode.trim() : "_default";
                AtomicLong cur = localSeqs.get(k);
                if (cur == null) {
                    AtomicLong fresh = new AtomicLong(PROBE_SEQ_SEED);
                    AtomicLong prev = localSeqs.putIfAbsent(k, fresh);
                    cur = prev != null ? prev : fresh;
                }
                return cur.getAndIncrement();
            }
        };
    }

    private Map<String, List<ColumnMeta>> loadTargetColumnMetas(
            MigProject project, MigDatasource targetDs, DbDialect tgtDialect, MappingJobDsl dsl) {
        Map<String, List<ColumnMeta>> map = new LinkedHashMap<String, List<ColumnMeta>>();
        if (dsl.getTargets() == null) {
            return map;
        }
        Connection fallbackConn = null;
        try {
            for (MappingJobDsl.TargetTableSpec ts : dsl.getTargets()) {
                if (ts == null || ts.getTable() == null || ts.getTable().trim().isEmpty()) {
                    continue;
                }
                String tKey = ts.getTargetId() != null ? ts.getTargetId() : ts.getTable();
                String tSchema = (ts.getSchema() != null && !ts.getSchema().trim().isEmpty())
                        ? ts.getSchema().trim() : project.getTargetSchema();
                TableMeta tm = null;
                if (metadataService != null && targetDs.getId() != null) {
                    try {
                        tm = metadataService.inspectTable(targetDs.getId(), tSchema, ts.getTable());
                    } catch (Exception ignored) {
                    }
                }
                if (tm == null || tm.getColumns() == null || tm.getColumns().isEmpty()) {
                    if (fallbackConn == null) {
                        fallbackConn = dsManager.getConnection(targetDs);
                    }
                    tm = tgtDialect.metadataInspector().inspectTable(fallbackConn, tSchema, ts.getTable());
                }
                if (tm != null && tm.getColumns() != null) {
                    map.put(tKey, tm.getColumns());
                }
            }
        } catch (Exception e) {
            log.debug("Target column metadata load warning during probe: {}", e.getMessage());
        } finally {
            if (fallbackConn != null) {
                try {
                    fallbackConn.close();
                } catch (SQLException ignored) {
                }
            }
        }
        return map;
    }

    private Long estimateSourceTotalRowsFast(
            Long sourceDsId, String defaultSchema, Connection srcConn, DbDialect srcDialect, MappingJobDsl dsl) {
        if (dsl == null || dsl.getSource() == null || dsl.getSource().getBaseTable() == null) {
            return null;
        }
        String mode = dsl.getSource().getMode() != null ? dsl.getSource().getMode().trim().toUpperCase(Locale.ROOT) : "SINGLE";
        if ("UNION".equals(mode) || "CUSTOM_SQL".equals(mode)) {
            return null;
        }
        // Skip unfiltered table row estimates when a custom WHERE clause filters the source
        if (dsl.getSource().getWhereClause() != null && !dsl.getSource().getWhereClause().trim().isEmpty()) {
            return null;
        }
        MappingJobDsl.TableRef base = dsl.getSource().getBaseTable();
        String table = base.getTable();
        if (table == null || table.trim().isEmpty()) {
            return null;
        }
        String schema = (base.getSchema() != null && !base.getSchema().trim().isEmpty())
                ? base.getSchema().trim() : defaultSchema;
        try {
            List<TableSummary> summaries = (sourceDsId != null && metadataService != null)
                    ? metadataService.listTables(sourceDsId, schema, false)
                    : srcDialect.metadataInspector().listTables(srcConn, schema);
            if (summaries != null) {
                for (TableSummary ts : summaries) {
                    if (ts != null && ts.getTableName() != null && ts.getTableName().equalsIgnoreCase(table.trim())) {
                        if (ts.getEstimatedRows() != null && ts.getEstimatedRows().longValue() > 0L) {
                            return ts.getEstimatedRows();
                        }
                        break;
                    }
                }
            }
        } catch (Exception e) {
            log.debug("Metadata row estimate skipped for {}.{}: {}", schema, table, e.getMessage());
        }
        // Bounded 3s COUNT(*) fallback (ignored on timeout/error so probe never blocks)
        String qualified = srcDialect.sqlQuoter().qualifyTable(schema, table.trim());
        try (Statement st = srcConn.createStatement()) {
            try {
                st.setQueryTimeout(3);
            } catch (Throwable ignored) {
            }
            try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + qualified)) {
                if (rs.next()) {
                    return Long.valueOf(rs.getLong(1));
                }
            }
        } catch (Exception e) {
            log.debug("Fast 3s COUNT(*) skipped for {}.{}: {}", schema, table, e.getMessage());
        }
        return null;
    }

    private long measureTargetRttMs(Connection conn, SqlQuoter quoter) {
        String pingSql = (quoter != null && quoter.validationQuery() != null && !quoter.validationQuery().trim().isEmpty())
                ? quoter.validationQuery() : "SELECT 1";
        long totalNs = 0L;
        int ok = 0;
        for (int i = 0; i < 3; i++) {
            long t0 = System.nanoTime();
            try (Statement st = conn.createStatement()) {
                try {
                    st.setQueryTimeout(3);
                } catch (Throwable ignored) {
                }
                try (ResultSet rs = st.executeQuery(pingSql)) {
                    rs.next();
                }
                totalNs += Math.max(0L, System.nanoTime() - t0);
                ok++;
            } catch (Exception ignored) {
                break;
            }
        }
        if (ok == 0) {
            return 0L;
        }
        return nsToMs(totalNs / ok);
    }

    private MetadataInspector buildCachedInspector(
            final Long dsId, final String defaultSchema, final MetadataInspector delegate) {
        return new MetadataInspector() {
            @Override
            public List<String> listSchemas(Connection conn) throws SQLException {
                return delegate.listSchemas(conn);
            }

            @Override
            public List<TableSummary> listTables(Connection conn, String schema) throws SQLException {
                return delegate.listTables(conn, schema);
            }

            @Override
            public TableMeta inspectTable(Connection conn, String schema, String table) throws SQLException {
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
            public SequenceMeta inspectAutoIncrement(Connection conn, String schema, String table, String pkCol) throws SQLException {
                return delegate.inspectAutoIncrement(conn, schema, table, pkCol);
            }
        };
    }

    private static void bindTargetRow(PreparedStatement ps, TargetRow row, List<ColumnMeta> cols) throws SQLException {
        Object[] vals = row.getValues();
        for (int i = 0; i < vals.length; i++) {
            Object v = vals[i];
            if (v == null) {
                ColumnMeta cm = (cols != null && i < cols.size()) ? cols.get(i) : null;
                ps.setNull(i + 1, GenericJdbcBulkWriter.JdbcBatchSession.resolveJdbcNullType(cm));
            } else if (v instanceof LocalDateTime) {
                ps.setTimestamp(i + 1, Timestamp.valueOf((LocalDateTime) v));
            } else if (v instanceof OffsetDateTime) {
                ps.setTimestamp(i + 1, Timestamp.from(((OffsetDateTime) v).toInstant()));
            } else if (v instanceof ZonedDateTime) {
                ps.setTimestamp(i + 1, Timestamp.from(((ZonedDateTime) v).toInstant()));
            } else if (v instanceof LocalDate) {
                ps.setDate(i + 1, Date.valueOf((LocalDate) v));
            } else if (v instanceof LocalTime) {
                ps.setTime(i + 1, Time.valueOf((LocalTime) v));
            } else if (v instanceof java.util.Date && !(v instanceof Date) && !(v instanceof Time) && !(v instanceof Timestamp)) {
                ps.setTimestamp(i + 1, new Timestamp(((java.util.Date) v).getTime()));
            } else {
                ps.setObject(i + 1, v);
            }
        }
    }

    private static long estimateValueBytes(Object val) {
        if (val == null) {
            return 2L;
        }
        if (val instanceof String) {
            return ((String) val).getBytes(StandardCharsets.UTF_8).length + 2L;
        }
        if (val instanceof byte[]) {
            return ((byte[]) val).length + 2L;
        }
        if (val instanceof Number) {
            return 8L;
        }
        if (val instanceof Boolean) {
            return 1L;
        }
        return String.valueOf(val).length() + 2L;
    }

    private static int resolveSampleRows(PipelineProbeRequest req) {
        if (req == null || req.getSampleRows() == null) {
            return DEFAULT_SAMPLE_ROWS;
        }
        int v = req.getSampleRows().intValue();
        if (v < 100) return 100;
        return Math.min(v, MAX_SAMPLE_ROWS);
    }

    private static int resolveTargetWriteRows(PipelineProbeRequest req, int sampleRowsLimit) {
        int raw = (req == null || req.getTargetWriteRows() == null)
                ? DEFAULT_TARGET_WRITE_ROWS : req.getTargetWriteRows().intValue();
        if (raw < 1) raw = 1;
        return Math.min(Math.min(raw, MAX_TARGET_WRITE_ROWS), sampleRowsLimit);
    }

    private static int recommendShardsForProbe(Long estimatedRows, int maxCap) {
        int cap = Math.max(1, maxCap);
        if (estimatedRows == null || estimatedRows.longValue() < 0L) {
            return Math.min(4, cap);
        }
        long rows = estimatedRows.longValue();
        if (rows < 10_000L) return 1;
        if (rows < 100_000L) return Math.min(2, cap);
        if (rows < 500_000L) return Math.min(4, cap);
        if (rows < 2_000_000L) return Math.min(6, cap);
        return Math.min(8, cap);
    }

    private static String probePhaseLabel(String phase) {
        if ("SOURCE_READ".equals(phase)) return "源库读取受限";
        if ("TRANSFORM".equals(phase)) return "规则转换受限";
        if ("TARGET_WRITE".equals(phase)) return "目标写入受限";
        return "三段吞吐均衡";
    }

    private static String resolveSourceLabel(MappingJobDsl dsl) {
        if (dsl == null || dsl.getSource() == null) {
            return "-";
        }
        if (dsl.getSource().getBaseTable() != null && dsl.getSource().getBaseTable().getTable() != null) {
            return dsl.getSource().getBaseTable().getTable();
        }
        return dsl.getSource().getMode() != null ? dsl.getSource().getMode() : "-";
    }

    private static String resolvePrimaryTargetLabel(MappingJobDsl dsl) {
        if (dsl == null || dsl.getTargets() == null || dsl.getTargets().isEmpty()) {
            return "-";
        }
        MappingJobDsl.TargetTableSpec first = dsl.getTargets().get(0);
        return first != null && first.getTable() != null ? first.getTable() : "-";
    }

    private static boolean isPostgresFamily(DbDialect dialect) {
        if (dialect == null || dialect.dbType() == null) {
            return false;
        }
        String t = dialect.dbType().trim().toUpperCase(Locale.ROOT);
        return "POSTGRESQL".equals(t) || "OPENGAUSS".equals(t) || "GAUSSDB".equals(t)
                || "POSTGRES".equals(t) || "PG".equals(t);
    }

    private static long nsToMs(long ns) {
        return ns <= 0L ? 0L : Math.round((double) ns / 1_000_000.0);
    }

    private static double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private static String formatTps(double tps) {
        return String.format(Locale.ROOT, "%.0f", Double.valueOf(tps));
    }

    private static String safeMsg(Throwable ex) {
        if (ex == null) return "未知错误";
        return ex.getMessage() != null && !ex.getMessage().trim().isEmpty()
                ? ex.getMessage().trim() : ex.getClass().getSimpleName();
    }

    private static String briefMsg(Throwable ex) {
        String s = safeMsg(ex);
        return s.length() > 120 ? (s.substring(0, 120) + "...") : s;
    }
}
