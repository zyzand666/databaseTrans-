package com.company.migrator.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.company.migrator.common.BizException;
import com.company.migrator.common.ClientIpUtil;
import com.company.migrator.common.ErrorCode;
import com.company.migrator.datasource.DynamicDataSourceManager;
import com.company.migrator.entity.MigDatasource;
import com.company.migrator.entity.MigDdlHistory;
import com.company.migrator.entity.MigProject;
import com.company.migrator.mapper.MigDdlHistoryMapper;
import com.company.migrator.spi.DbDialect;
import com.company.migrator.spi.DialectRegistry;
import com.company.migrator.spi.SqlQuoter;
import com.company.migrator.spi.model.CanonicalType;
import com.company.migrator.spi.model.ColumnMeta;
import com.company.migrator.spi.model.TableMeta;
import com.company.migrator.spi.model.TableSummary;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.CRC32;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.apache.ibatis.session.ExecutorType;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

/**
 * 异构库结构迁移服务：
 * - 将源库表结构转换为目标库（DM8 / openGauss / H2）建裸表 DDL（仅含表与主键约束，不含二级索引以保障大表灌入速率）
 * - 自动提取源库独立二级索引并生成后置重建索引 DDL
 * - 执行落库并记录 mig_ddl_history 与操作审计日志
 */
@Slf4j
@Service
public class DdlMigrationService {
    private static final int PARALLEL_DDL_THRESHOLD = 8;
    private static final int MAX_PARALLEL_DDL_WORKERS = 4;
    private static final BigDecimal BIGINT_MAX = BigDecimal.valueOf(Long.MAX_VALUE);
    private static final BigDecimal BIGINT_MIN = BigDecimal.valueOf(Long.MIN_VALUE);
    private static final Pattern NUMBER_LITERAL_PATTERN = Pattern.compile("^[+-]?(?:\\d+(?:\\.\\d*)?|\\.\\d+)$");
    private static final Pattern STRING_LITERAL_PATTERN = Pattern.compile("^'(?:[^']|'')*'$");
    private static final Pattern ORACLE_NEXTVAL_PATTERN = Pattern.compile(
            "^(?:(?:\"([^\"]+)\"|([A-Za-z0-9_$#]+))\\s*\\.\\s*)?(?:\"([^\"]+)\"|([A-Za-z0-9_$#]+))\\s*\\.\\s*NEXTVAL$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern PG_NEXTVAL_PATTERN = Pattern.compile(
            "^nextval\\s*\\(\\s*'([^']+)'(?:::regclass)?\\s*\\)$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern TS_FRAC_PRECISION_PATTERN = Pattern.compile("\\((\\d+)\\)");

    private final ProjectService projectService;
    private final DatasourceService datasourceService;
    private final MetadataService metadataService;
    private final DynamicDataSourceManager dsManager;
    private final DialectRegistry dialectRegistry;
    private final MigDdlHistoryMapper ddlHistoryMapper;
    private final AuditLogService auditLogService;
    private final SqlSessionFactory sqlSessionFactory;

    @Autowired(required = false)
    @Qualifier("controlPlaneIoExecutor")
    private ExecutorService sharedIoExecutor;

    public DdlMigrationService(ProjectService projectService,
                               DatasourceService datasourceService,
                               MetadataService metadataService,
                               DynamicDataSourceManager dsManager,
                               DialectRegistry dialectRegistry,
                               MigDdlHistoryMapper ddlHistoryMapper,
                               AuditLogService auditLogService,
                               SqlSessionFactory sqlSessionFactory) {
        this.projectService = projectService;
        this.datasourceService = datasourceService;
        this.metadataService = metadataService;
        this.dsManager = dsManager;
        this.dialectRegistry = dialectRegistry;
        this.ddlHistoryMapper = ddlHistoryMapper;
        this.auditLogService = auditLogService;
        this.sqlSessionFactory = sqlSessionFactory;
    }

    public List<DdlTablePreview> preview(Long projectId, DdlPreviewReq req) {
        if (req == null || req.getSourceTables() == null || req.getSourceTables().isEmpty()) {
            throw new BizException(ErrorCode.INVALID_PARAM, "请至少选择一张源表进行 DDL 预览");
        }
        List<String> cleanTables = new ArrayList<String>();
        for (String srcTable : req.getSourceTables()) {
            if (srcTable != null && !srcTable.trim().isEmpty()) {
                cleanTables.add(srcTable.trim());
            }
        }
        if (cleanTables.isEmpty()) {
            return new ArrayList<DdlTablePreview>();
        }

        MigProject project = projectService.getById(projectId);
        MigDatasource srcDs = datasourceService.getEntityRaw(project.getSourceDsId());
        MigDatasource tgtDs = datasourceService.getEntityRaw(project.getTargetDsId());
        DbDialect srcDialect = dialectRegistry.get(srcDs.getDbType());
        DbDialect tgtDialect = dialectRegistry.get(tgtDs.getDbType());
        SqlQuoter tgtQuoter = tgtDialect.sqlQuoter();

        double varcharScale = req.getVarcharScale() != null && req.getVarcharScale() >= 1.0 && req.getVarcharScale() <= 4.0
                ? req.getVarcharScale() : 1.5;
        String prefix = req.getTargetTablePrefix() != null ? req.getTargetTablePrefix().trim() : "";
        String tgtDbType = tgtDs.getDbType() != null ? tgtDs.getDbType().toUpperCase() : "DM8";
        String casePolicy = req.getCasePolicy() != null && !req.getCasePolicy().trim().isEmpty()
                ? req.getCasePolicy().trim().toUpperCase()
                : ("DM8".equals(tgtDbType) ? "UPPER" : "LOWER");
        boolean includeComments = req.getIncludeComments() == null || req.getIncludeComments();
        final boolean forceRefresh = Boolean.TRUE.equals(req.getForceRefresh());

        long totalStartMs = System.currentTimeMillis();
        final Long tgtDsId = tgtDs.getId();
        final Long srcDsId = srcDs.getId();
        final String targetSchema = project.getTargetSchema();
        final String sourceSchema = project.getSourceSchema();

        final long[] targetListMs = new long[1];
        final long[] tableMetaMs = new long[1];
        final long[] indexMetaMs = new long[1];

        Set<String> existingTargetTables = new HashSet<String>();
        Map<String, TableMeta> tableMetaMap;
        Map<String, List<MetadataService.SecondaryIndexMeta>> rawIndexesByTableUpper;

        // Run target table existence check, source batch table metadata, and source batch secondary indexes in parallel
        boolean ownExec = (sharedIoExecutor == null);
        ExecutorService exec = ownExec ? Executors.newFixedThreadPool(3) : sharedIoExecutor;
        try {
            Future<Set<String>> fTargetTables = exec.submit(new Callable<Set<String>>() {
                @Override
                public Set<String> call() {
                    long t0 = System.currentTimeMillis();
                    Set<String> set = new HashSet<String>();
                    try {
                        List<TableSummary> existing = metadataService.listTables(tgtDsId, targetSchema, forceRefresh);
                        for (TableSummary ts : existing) {
                            if (ts.getTableName() != null) {
                                set.add(ts.getTableName().trim().toLowerCase());
                            }
                        }
                    } catch (Exception e) {
                        log.warn("加载目标表列表用于存在性检查失败: {}", e.getMessage());
                    } finally {
                        targetListMs[0] = System.currentTimeMillis() - t0;
                    }
                    return set;
                }
            });

            Future<Map<String, TableMeta>> fTableMeta = exec.submit(new Callable<Map<String, TableMeta>>() {
                @Override
                public Map<String, TableMeta> call() {
                    long t0 = System.currentTimeMillis();
                    try {
                        return metadataService.inspectTablesBatch(srcDsId, sourceSchema, cleanTables, forceRefresh);
                    } finally {
                        tableMetaMs[0] = System.currentTimeMillis() - t0;
                    }
                }
            });

            Future<Map<String, List<MetadataService.SecondaryIndexMeta>>> fIndexes = exec.submit(
                    new Callable<Map<String, List<MetadataService.SecondaryIndexMeta>>>() {
                        @Override
                        public Map<String, List<MetadataService.SecondaryIndexMeta>> call() {
                            long t0 = System.currentTimeMillis();
                            try {
                                return metadataService.inspectSecondaryIndexesBatch(srcDsId, sourceSchema, cleanTables, forceRefresh);
                            } finally {
                                indexMetaMs[0] = System.currentTimeMillis() - t0;
                            }
                        }
                    });

            existingTargetTables = fTargetTables.get();
            tableMetaMap = fTableMeta.get();
            rawIndexesByTableUpper = fIndexes.get();
        } catch (ExecutionException ee) {
            Throwable cause = ee.getCause();
            if (cause instanceof BizException) {
                throw (BizException) cause;
            }
            throw new BizException(ErrorCode.ENGINE_ERR,
                    "生成结构迁移 DDL 失败: " + (cause != null ? cause.getMessage() : ee.getMessage()), cause);
        } catch (Exception e) {
            throw new BizException(ErrorCode.ENGINE_ERR, "生成结构迁移 DDL 失败: " + e.getMessage(), e);
        } finally {
            if (ownExec) {
                exec.shutdownNow();
            }
        }

        // Build case-insensitive lookup over batch-loaded TableMeta so we never trigger redundant per-table JDBC fallback
        Map<String, TableMeta> tableMetaByUpper = new HashMap<String, TableMeta>(tableMetaMap.size() * 2);
        for (Map.Entry<String, TableMeta> entry : tableMetaMap.entrySet()) {
            if (entry.getKey() != null && entry.getValue() != null) {
                tableMetaByUpper.put(entry.getKey().trim().toUpperCase(), entry.getValue());
            }
        }

        List<String> missedTables = new ArrayList<String>();
        for (String cleanSrc : cleanTables) {
            if (!tableMetaByUpper.containsKey(cleanSrc.toUpperCase())) {
                missedTables.add(cleanSrc);
            }
        }
        if (!missedTables.isEmpty()) {
            try (Connection srcConn = dsManager.getConnection(srcDs)) {
                for (String missed : missedTables) {
                    TableMeta m = srcDialect.metadataInspector().inspectTable(srcConn, sourceSchema, missed);
                    if (m != null) {
                        tableMetaByUpper.put(missed.toUpperCase(), m);
                    }
                }
            } catch (BizException be) {
                throw be;
            } catch (Exception e) {
                throw new BizException(ErrorCode.ENGINE_ERR, "生成结构迁移 DDL 失败: " + e.getMessage(), e);
            }
        }

        List<DdlTablePreview> previews = new ArrayList<DdlTablePreview>(cleanTables.size());
        int totalIndexCount = 0;
        for (String cleanSrc : cleanTables) {
            TableMeta meta = tableMetaByUpper.get(cleanSrc.toUpperCase());
            if (meta == null) {
                meta = new TableMeta();
                meta.setSchema(sourceSchema);
                meta.setTableName(cleanSrc);
            }
            Set<String> pkLower = new HashSet<String>();
            if (meta.getPrimaryKeys() != null) {
                for (String p : meta.getPrimaryKeys()) {
                    if (p != null) {
                        pkLower.add(p.toLowerCase());
                    }
                }
            }
            List<MetadataService.SecondaryIndexMeta> rawIdxList = rawIndexesByTableUpper.get(cleanSrc.toUpperCase());
            List<MetadataService.SecondaryIndexMeta> indexes = rawIdxList != null
                    ? filterOutPkIndexes(rawIdxList, pkLower)
                    : Collections.<MetadataService.SecondaryIndexMeta>emptyList();

            // Collect PK + secondary index columns so we never auto-promote indexed VARCHAR columns to CLOB/TEXT
            Set<String> keyOrIndexedColsLower = new HashSet<String>(pkLower);
            for (MetadataService.SecondaryIndexMeta idx : indexes) {
                for (String col : idx.getColumns()) {
                    if (col != null) {
                        keyOrIndexedColsLower.add(col.toLowerCase());
                    }
                }
            }

            String tgtTable = applyCase(prefix + cleanSrc, casePolicy);
            String qualifiedTgt = tgtQuoter.qualifyTable(targetSchema, tgtTable);

            List<String> warnings = new ArrayList<String>();
            String createTableDdl = buildCreateTableDdl(
                    qualifiedTgt, targetSchema, prefix, meta, tgtDbType, tgtQuoter, varcharScale, casePolicy,
                    keyOrIndexedColsLower, warnings);
            List<String> commentDdls = includeComments
                    ? buildCommentDdls(qualifiedTgt, meta, tgtDbType, tgtQuoter, casePolicy)
                    : new ArrayList<String>();
            List<String> indexDdls = buildIndexDdls(targetSchema, tgtTable, prefix, indexes, tgtDbType, tgtQuoter, casePolicy);
            totalIndexCount += indexDdls.size();

            DdlTablePreview item = new DdlTablePreview();
            item.setSourceTable(cleanSrc);
            item.setTargetTable(tgtTable);
            item.setTargetExists(existingTargetTables.contains(tgtTable.toLowerCase()));
            item.setColumnCount(meta.getColumns() != null ? meta.getColumns().size() : 0);
            item.setIndexCount(indexDdls.size());
            item.setCreateTableDdl(createTableDdl);
            item.setCommentDdls(commentDdls);
            item.setCreateIndexDdls(indexDdls);
            item.setWarnings(warnings);
            previews.add(item);
        }

        long totalMs = System.currentTimeMillis() - totalStartMs;
        log.info("DDL preview generated for project#{}: tables={}, indexes={}, forceRefresh={}, targetListMs={}, tableMetaMs={}, indexMetaMs={}, totalMs={}",
                projectId, previews.size(), totalIndexCount, forceRefresh, targetListMs[0], tableMetaMs[0], indexMetaMs[0], totalMs);
        return previews;
    }

    /**
     * List all sequences from the project's source schema along with target existence status.
     */
    public List<DdlSequenceSummary> listSourceSequences(Long projectId, boolean forceRefresh) {
        MigProject project = projectService.getById(projectId);
        final Long srcDsId = project.getSourceDsId();
        final Long tgtDsId = project.getTargetDsId();
        final String srcSchema = project.getSourceSchema();
        final String tgtSchema = project.getTargetSchema();

        List<MetadataService.SequenceObjectMeta> srcSeqs;
        Set<String> tgtSeqLower = new HashSet<String>();
        boolean ownExec = (sharedIoExecutor == null);
        ExecutorService exec = ownExec ? Executors.newFixedThreadPool(2) : sharedIoExecutor;
        try {
            Future<List<MetadataService.SequenceObjectMeta>> fSrc = exec.submit(
                    () -> metadataService.listSequences(srcDsId, srcSchema, forceRefresh));
            Future<List<MetadataService.SequenceObjectMeta>> fTgt = exec.submit(() -> {
                try {
                    return metadataService.listSequences(tgtDsId, tgtSchema, forceRefresh);
                } catch (Exception e) {
                    log.debug("Failed to inspect target sequences for existence check: {}", e.getMessage());
                    return Collections.<MetadataService.SequenceObjectMeta>emptyList();
                }
            });
            srcSeqs = fSrc.get();
            for (MetadataService.SequenceObjectMeta sm : fTgt.get()) {
                if (sm.getSequenceName() != null) {
                    tgtSeqLower.add(sm.getSequenceName().trim().toLowerCase());
                }
            }
        } catch (Exception e) {
            throw new BizException(ErrorCode.ENGINE_ERR, "加载源库序列清单失败: " + e.getMessage(), e);
        } finally {
            if (ownExec) {
                exec.shutdownNow();
            }
        }

        List<DdlSequenceSummary> res = new ArrayList<DdlSequenceSummary>(srcSeqs.size());
        for (MetadataService.SequenceObjectMeta sm : srcSeqs) {
            DdlSequenceSummary item = new DdlSequenceSummary();
            item.setSequenceName(sm.getSequenceName());
            item.setLastNumber(sm.getLastNumber() != null ? sm.getLastNumber().toPlainString() : "1");
            item.setIncrementBy(sm.getIncrementBy() != null ? sm.getIncrementBy().toPlainString() : "1");
            item.setTargetExists(tgtSeqLower.contains(sm.getSequenceName().toLowerCase()));
            res.add(item);
        }
        return res;
    }

    /**
     * Generate target-compatible CREATE SEQUENCE DDLs (DM8 / openGauss / GaussDB),
     * automatically chaining START WITH from Oracle LAST_NUMBER and clamping 28-digit Oracle MAXVALUE to 64-bit bounds.
     */
    public List<DdlSequencePreview> previewSequences(Long projectId, DdlSequencePreviewReq req) {
        MigProject project = projectService.getById(projectId);
        MigDatasource tgtDs = datasourceService.getEntityRaw(project.getTargetDsId());
        DbDialect tgtDialect = dialectRegistry.get(tgtDs.getDbType());
        SqlQuoter tgtQuoter = tgtDialect.sqlQuoter();

        String tgtDbType = tgtDs.getDbType() != null ? tgtDs.getDbType().toUpperCase() : "DM8";
        String prefix = req != null && req.getTargetTablePrefix() != null ? req.getTargetTablePrefix().trim() : "";
        String casePolicy = req != null && req.getCasePolicy() != null && !req.getCasePolicy().trim().isEmpty()
                ? req.getCasePolicy().trim().toUpperCase()
                : ("DM8".equals(tgtDbType) ? "UPPER" : "LOWER");
        long startOffset = req != null && req.getStartOffset() != null ? Math.max(0L, req.getStartOffset()) : 0L;
        final boolean forceRefresh = req != null && Boolean.TRUE.equals(req.getForceRefresh());

        Set<String> filterUpper = null;
        if (req != null && req.getSourceSequences() != null && !req.getSourceSequences().isEmpty()) {
            filterUpper = new HashSet<String>();
            for (String s : req.getSourceSequences()) {
                if (s != null && !s.trim().isEmpty()) {
                    filterUpper.add(s.trim().toUpperCase());
                }
            }
        }

        final Long srcDsId = project.getSourceDsId();
        final Long tgtDsId = project.getTargetDsId();
        final String srcSchema = project.getSourceSchema();
        final String tgtSchema = project.getTargetSchema();

        List<MetadataService.SequenceObjectMeta> srcSeqs;
        Set<String> existingTgtSeqs = new HashSet<String>();
        boolean ownExec = (sharedIoExecutor == null);
        ExecutorService exec = ownExec ? Executors.newFixedThreadPool(2) : sharedIoExecutor;
        try {
            Future<List<MetadataService.SequenceObjectMeta>> fSrc = exec.submit(
                    () -> metadataService.listSequences(srcDsId, srcSchema, forceRefresh));
            Future<List<MetadataService.SequenceObjectMeta>> fTgt = exec.submit(() -> {
                try {
                    return metadataService.listSequences(tgtDsId, tgtSchema, forceRefresh);
                } catch (Exception e) {
                    return Collections.<MetadataService.SequenceObjectMeta>emptyList();
                }
            });
            srcSeqs = fSrc.get();
            for (MetadataService.SequenceObjectMeta sm : fTgt.get()) {
                if (sm.getSequenceName() != null) {
                    existingTgtSeqs.add(sm.getSequenceName().trim().toLowerCase());
                }
            }
        } catch (Exception e) {
            throw new BizException(ErrorCode.ENGINE_ERR, "生成序列迁移 DDL 失败: " + e.getMessage(), e);
        } finally {
            if (ownExec) {
                exec.shutdownNow();
            }
        }

        List<DdlSequencePreview> previews = new ArrayList<DdlSequencePreview>();
        for (MetadataService.SequenceObjectMeta sm : srcSeqs) {
            if (sm.getSequenceName() == null) continue;
            if (filterUpper != null && !filterUpper.contains(sm.getSequenceName().toUpperCase())) {
                continue;
            }
            String tgtSeq = applyCase(prefix + sm.getSequenceName(), casePolicy);
            String qualifiedSeq = tgtQuoter.qualifyTable(tgtSchema, tgtSeq);
            String ddl = buildCreateSequenceDdl(qualifiedSeq, sm, tgtDbType, startOffset);

            DdlSequencePreview p = new DdlSequencePreview();
            p.setSourceSequence(sm.getSequenceName());
            p.setTargetSequence(tgtSeq);
            p.setTargetExists(existingTgtSeqs.contains(tgtSeq.toLowerCase()));
            p.setIncrementBy(sm.getIncrementBy() != null ? sm.getIncrementBy().toPlainString() : "1");
            p.setLastNumber(sm.getLastNumber() != null ? sm.getLastNumber().toPlainString() : "1");
            p.setMinValue(sm.getMinValue() != null ? sm.getMinValue().toPlainString() : null);
            p.setMaxValue(sm.getMaxValue() != null ? sm.getMaxValue().toPlainString() : null);
            p.setCacheSize(sm.getCacheSize() != null ? sm.getCacheSize().longValue() : 0L);
            p.setCycle(sm.isCycle());
            p.setCreateSequenceDdl(ddl);
            previews.add(p);
        }
        return previews;
    }

    static String buildCreateSequenceDdl(String qualifiedSeq, MetadataService.SequenceObjectMeta sm,
                                         String tgtDbType, long startOffset) {
        boolean isDm = "DM8".equalsIgnoreCase(tgtDbType);
        BigDecimal inc = sm.getIncrementBy() != null && sm.getIncrementBy().compareTo(BigDecimal.ZERO) != 0
                ? sm.getIncrementBy() : BigDecimal.ONE;
        boolean ascending = inc.compareTo(BigDecimal.ZERO) > 0;

        BigDecimal minVal = sm.getMinValue();
        BigDecimal maxVal = sm.getMaxValue();
        boolean clampMin = minVal != null && minVal.compareTo(BIGINT_MIN) <= 0;
        boolean clampMax = maxVal != null && maxVal.compareTo(BIGINT_MAX) >= 0;

        BigDecimal startVal = sm.getLastNumber() != null ? sm.getLastNumber() : (ascending ? BigDecimal.ONE : BigDecimal.valueOf(-1));
        if (startOffset > 0 && ascending) {
            startVal = startVal.add(BigDecimal.valueOf(startOffset));
        }
        if (startVal.compareTo(BIGINT_MAX) > 0) {
            startVal = BIGINT_MAX;
        }
        if (startVal.compareTo(BIGINT_MIN) < 0) {
            startVal = BIGINT_MIN;
        }
        if (minVal != null && !clampMin && startVal.compareTo(minVal) < 0) {
            startVal = minVal;
        }
        if (maxVal != null && !clampMax && startVal.compareTo(maxVal) > 0) {
            startVal = maxVal;
        }

        StringBuilder sb = new StringBuilder();
        sb.append("CREATE SEQUENCE ").append(qualifiedSeq)
                .append(" INCREMENT BY ").append(inc.toBigInteger().toString())
                .append(" START WITH ").append(startVal.toBigInteger().toString());

        if (minVal == null || clampMin) {
            sb.append(isDm ? " NOMINVALUE" : " NO MINVALUE");
        } else {
            sb.append(" MINVALUE ").append(minVal.toBigInteger().toString());
        }

        if (maxVal == null || clampMax) {
            sb.append(isDm ? " NOMAXVALUE" : " NO MAXVALUE");
        } else {
            sb.append(" MAXVALUE ").append(maxVal.toBigInteger().toString());
        }

        long cache = sm.getCacheSize() != null ? sm.getCacheSize().longValue() : 0L;
        if (cache > 1) {
            sb.append(" CACHE ").append(cache);
        } else if (isDm) {
            sb.append(" NOCACHE");
        } else {
            sb.append(" CACHE 1");
        }

        if (sm.isCycle()) {
            sb.append(" CYCLE");
        } else {
            sb.append(isDm ? " NOCYCLE" : " NO CYCLE");
        }
        return sb.toString();
    }

    public DdlExecuteResult execute(Long projectId, DdlExecuteReq req) {
        if (req == null || req.getItems() == null || req.getItems().isEmpty()) {
            throw new BizException(ErrorCode.INVALID_PARAM, "待执行的 DDL 列表不能为空");
        }
        final MigProject project = projectService.getById(projectId);
        final MigDatasource tgtDs = datasourceService.getEntityRaw(project.getTargetDsId());
        DbDialect tgtDialect = dialectRegistry.get(tgtDs.getDbType());
        final SqlQuoter tgtQuoter = tgtDialect.sqlQuoter();
        final String clientIp = ClientIpUtil.getCurrentClientIp();
        final String ddlType = req.getDdlType() != null && !req.getDdlType().trim().isEmpty()
                ? req.getDdlType().trim().toUpperCase() : "CREATE_TABLE";
        final boolean dropIfExists = Boolean.TRUE.equals(req.getDropIfExists());
        List<DdlExecuteItem> items = req.getItems();

        DdlExecuteResult result = new DdlExecuteResult();
        List<MigDdlHistory> allHistories = new ArrayList<MigDdlHistory>();
        // Partition sequence items ahead of table items so column DEFAULT nextval('seq') resolves cleanly
        List<DdlExecuteItem> seqItems = new ArrayList<DdlExecuteItem>();
        List<DdlExecuteItem> nonSeqItems = new ArrayList<DdlExecuteItem>();
        for (DdlExecuteItem item : items) {
            if (isPureSequenceItem(item)) {
                seqItems.add(item);
            } else {
                nonSeqItems.add(item);
            }
        }
        try {
            if (!seqItems.isEmpty()) {
                executeItemBatch(tgtDs, projectId, project.getTargetSchema(), tgtQuoter, ddlType, dropIfExists,
                        seqItems, clientIp, result, allHistories);
            }
            if (!nonSeqItems.isEmpty()) {
                executeItemBatch(tgtDs, projectId, project.getTargetSchema(), tgtQuoter, ddlType, dropIfExists,
                        nonSeqItems, clientIp, result, allHistories);
            }
        } catch (BizException be) {
            throw be;
        } catch (Exception e) {
            throw new BizException(ErrorCode.ENGINE_ERR, "执行目标库 DDL 失败: " + e.getMessage(), e);
        } finally {
            if (!allHistories.isEmpty()) {
                batchInsertDdlHistories(allHistories);
            }
            metadataService.evictDatasourceCache(project.getTargetDsId());
        }

        auditLogService.recordSuccess("DDL", "EXECUTE_" + ddlType, "project#" + projectId, projectId,
                String.format("执行结构迁移 [%s]: 成功=%d, 失败=%d", ddlType, result.getSucceeded(), result.getFailed()));
        return result;
    }

    private static boolean isPureSequenceItem(DdlExecuteItem item) {
        if (item == null || item.getSqls() == null || item.getSqls().isEmpty()) {
            return false;
        }
        boolean hasSeq = false;
        for (String raw : item.getSqls()) {
            if (raw == null || raw.trim().isEmpty()) continue;
            if (raw.trim().toUpperCase().startsWith("CREATE SEQUENCE")) {
                hasSeq = true;
            } else {
                return false;
            }
        }
        return hasSeq;
    }

    private void executeItemBatch(final MigDatasource tgtDs, final Long projectId, final String targetSchema,
                                  final SqlQuoter tgtQuoter, final String ddlType, final boolean dropIfExists,
                                  List<DdlExecuteItem> batchItems, final String clientIp,
                                  DdlExecuteResult result, List<MigDdlHistory> allHistories) throws Exception {
        if (batchItems.size() <= PARALLEL_DDL_THRESHOLD) {
            try (Connection tgtConn = dsManager.getConnection(tgtDs)) {
                if (!tgtConn.getAutoCommit()) {
                    tgtConn.setAutoCommit(true);
                }
                for (DdlExecuteItem item : batchItems) {
                    ItemExecOutcome outcome = executeSingleItem(
                            tgtConn, tgtDs.getDbType(), projectId, targetSchema, tgtQuoter, ddlType, dropIfExists, item, clientIp);
                    mergeOutcome(result, allHistories, outcome);
                }
            }
        } else {
            int poolSize = Math.min(MAX_PARALLEL_DDL_WORKERS, batchItems.size());
            ExecutorService pool = Executors.newFixedThreadPool(poolSize);
            List<Future<ItemExecOutcome>> futures = new ArrayList<Future<ItemExecOutcome>>(batchItems.size());
            try {
                for (final DdlExecuteItem item : batchItems) {
                    futures.add(pool.submit(new Callable<ItemExecOutcome>() {
                        @Override
                        public ItemExecOutcome call() throws Exception {
                            try (Connection tgtConn = dsManager.getConnection(tgtDs)) {
                                if (!tgtConn.getAutoCommit()) {
                                    tgtConn.setAutoCommit(true);
                                }
                                return executeSingleItem(
                                        tgtConn, tgtDs.getDbType(), projectId, targetSchema, tgtQuoter, ddlType, dropIfExists, item, clientIp);
                            }
                        }
                    }));
                }
                for (Future<ItemExecOutcome> f : futures) {
                    ItemExecOutcome outcome = f.get();
                    mergeOutcome(result, allHistories, outcome);
                }
            } catch (ExecutionException ee) {
                Throwable cause = ee.getCause();
                if (cause instanceof BizException) {
                    throw (BizException) cause;
                }
                throw new BizException(ErrorCode.ENGINE_ERR,
                        "并发执行目标库 DDL 失败: " + (cause != null ? cause.getMessage() : ee.getMessage()), cause);
            } finally {
                pool.shutdownNow();
            }
        }
    }

    private static boolean supportsDropIfExists(String dbType) {
        if (dbType == null) return false;
        String u = dbType.trim().toUpperCase();
        return "OPENGAUSS".equals(u) || "GAUSSDB".equals(u) || "POSTGRESQL".equals(u)
                || "PG".equals(u) || "POSTGRES".equals(u) || "MYSQL".equals(u)
                || "MARIADB".equals(u) || "H2".equals(u) || "DM8".equals(u);
    }

    private ItemExecOutcome executeSingleItem(Connection tgtConn, String tgtDbType, Long projectId, String targetSchema,
                                              SqlQuoter tgtQuoter, String ddlType, boolean dropIfExists,
                                              DdlExecuteItem item, String clientIp) {
        ItemExecOutcome outcome = new ItemExecOutcome();
        if (item == null || item.getSqls() == null) {
            return outcome;
        }
        List<String> nonCommentSqls = new ArrayList<String>();
        List<String> commentSqls = new ArrayList<String>();
        boolean hasCreateTable = false;
        boolean hasCreateSequence = false;
        for (String rawSql : item.getSqls()) {
            if (rawSql == null || rawSql.trim().isEmpty()) continue;
            String sql = stripTrailingSemicolon(rawSql.trim());
            String upper = sql.toUpperCase();
            if (upper.startsWith("COMMENT ON ")) {
                commentSqls.add(sql);
            } else {
                if (upper.startsWith("CREATE TABLE")) {
                    hasCreateTable = true;
                } else if (upper.startsWith("CREATE SEQUENCE")) {
                    hasCreateSequence = true;
                }
                nonCommentSqls.add(sql);
            }
        }

        if (dropIfExists && item.getTargetTable() != null && !item.getTargetTable().trim().isEmpty()) {
            boolean useIfExists = supportsDropIfExists(tgtDbType);
            if (hasCreateTable && ("CREATE_TABLE".equals(ddlType) || "ALL".equals(ddlType))) {
                String dropSql = (useIfExists ? "DROP TABLE IF EXISTS " : "DROP TABLE ")
                        + tgtQuoter.qualifyTable(targetSchema, item.getTargetTable().trim());
                try (Statement st = tgtConn.createStatement()) {
                    st.execute(dropSql);
                } catch (Exception ignored) {
                    // Table may not exist yet
                }
            }
            if (hasCreateSequence && ("CREATE_SEQUENCE".equals(ddlType) || "ALL".equals(ddlType))) {
                String dropSeqSql = (useIfExists ? "DROP SEQUENCE IF EXISTS " : "DROP SEQUENCE ")
                        + tgtQuoter.qualifyTable(targetSchema, item.getTargetTable().trim());
                try (Statement st = tgtConn.createStatement()) {
                    st.execute(dropSeqSql);
                } catch (Exception ignored) {
                    // Sequence may not exist yet
                }
            }
        }

        // 1. Execute primary DDL statements (CREATE TABLE / CREATE INDEX / CREATE SEQUENCE) individually for clear diagnostics
        for (String sql : nonCommentSqls) {
            String upperSql = sql.toUpperCase();
            String stmtDdlType = ddlType;
            if (upperSql.startsWith("CREATE INDEX") || upperSql.startsWith("CREATE UNIQUE INDEX")) {
                stmtDdlType = "CREATE_INDEX";
            } else if (upperSql.startsWith("CREATE TABLE")) {
                stmtDdlType = "CREATE_TABLE";
            } else if (upperSql.startsWith("CREATE SEQUENCE")) {
                stmtDdlType = "CREATE_SEQUENCE";
            }
            execSingleDdl(tgtConn, projectId, item, stmtDdlType, sql, clientIp, outcome);
        }

        // 2. Batch-execute COMMENT ON statements in a single JDBC batch round-trip (10x-30x faster over remote/SSH links)
        if (!commentSqls.isEmpty()) {
            boolean batchOk = false;
            try (Statement st = tgtConn.createStatement()) {
                for (String cSql : commentSqls) {
                    st.addBatch(cSql);
                }
                st.executeBatch();
                batchOk = true;
            } catch (Exception batchEx) {
                log.debug("Batch COMMENT execution fallback for {}: {}", item.getTargetTable(), batchEx.getMessage());
            }

            if (batchOk) {
                outcome.succeeded += commentSqls.size();
                String summarySql = "/* 批量执行 " + commentSqls.size() + " 条表/列注释 (COMMENT ON) */ " + commentSqls.get(0);
                DdlExecEntry entry = new DdlExecEntry();
                entry.setSourceTable(item.getSourceTable());
                entry.setTargetTable(item.getTargetTable());
                entry.setDdlType("COMMENT");
                entry.setSql(summarySql);
                entry.setStatus("SUCCESS");
                outcome.details.add(entry);

                MigDdlHistory hist = new MigDdlHistory();
                hist.setId(IdWorker.getId());
                hist.setProjectId(projectId);
                hist.setSourceTable(item.getSourceTable());
                hist.setTargetTable(item.getTargetTable());
                hist.setDdlType("COMMENT");
                hist.setDdlSql(truncate(summarySql, 2000));
                hist.setStatus("SUCCESS");
                hist.setClientIp(clientIp);
                hist.setExecutedAt(LocalDateTime.now());
                outcome.histories.add(hist);
            } else {
                for (String cSql : commentSqls) {
                    execSingleDdl(tgtConn, projectId, item, "COMMENT", cSql, clientIp, outcome);
                }
            }
        }
        return outcome;
    }

    private void mergeOutcome(DdlExecuteResult result, List<MigDdlHistory> allHistories, ItemExecOutcome outcome) {
        if (outcome == null) return;
        result.setSucceeded(result.getSucceeded() + outcome.succeeded);
        result.setFailed(result.getFailed() + outcome.failed);
        result.getDetails().addAll(outcome.details);
        allHistories.addAll(outcome.histories);
    }

    private void execSingleDdl(Connection tgtConn, Long projectId, DdlExecuteItem item, String ddlType,
                               String sql, String clientIp, ItemExecOutcome outcome) {
        DdlExecEntry entry = new DdlExecEntry();
        entry.setSourceTable(item.getSourceTable());
        entry.setTargetTable(item.getTargetTable());
        entry.setDdlType(ddlType);
        entry.setSql(sql);

        MigDdlHistory hist = new MigDdlHistory();
        hist.setId(IdWorker.getId());
        hist.setProjectId(projectId);
        hist.setSourceTable(item.getSourceTable());
        hist.setTargetTable(item.getTargetTable());
        hist.setDdlType(ddlType);
        hist.setDdlSql(sql);
        hist.setClientIp(clientIp);
        hist.setExecutedAt(LocalDateTime.now());

        try (Statement st = tgtConn.createStatement()) {
            st.execute(sql);
            entry.setStatus("SUCCESS");
            hist.setStatus("SUCCESS");
            outcome.succeeded++;
        } catch (Exception ex) {
            entry.setStatus("FAILED");
            entry.setErrorMsg(ex.getMessage());
            hist.setStatus("FAILED");
            hist.setErrorMsg(truncate(ex.getMessage(), 1000));
            outcome.failed++;
        }
        outcome.histories.add(hist);
        outcome.details.add(entry);
    }

    private void batchInsertDdlHistories(List<MigDdlHistory> histories) {
        if (histories == null || histories.isEmpty()) {
            return;
        }
        try (SqlSession batchSession = sqlSessionFactory.openSession(ExecutorType.BATCH, false)) {
            try {
                MigDdlHistoryMapper batchMapper = batchSession.getMapper(MigDdlHistoryMapper.class);
                for (int i = 0; i < histories.size(); i++) {
                    MigDdlHistory h = histories.get(i);
                    if (h.getId() == null) {
                        h.setId(IdWorker.getId());
                    }
                    batchMapper.insert(h);
                    if ((i + 1) % 100 == 0) {
                        batchSession.flushStatements();
                    }
                }
                batchSession.flushStatements();
                batchSession.commit();
            } catch (Exception batchEx) {
                batchSession.rollback();
                log.warn("Batch insert migzyz_ddl_history failed, falling back to row-by-row: {}", batchEx.getMessage());
                for (MigDdlHistory h : histories) {
                    try {
                        ddlHistoryMapper.insert(h);
                    } catch (Exception rowEx) {
                        log.warn("Insert migzyz_ddl_history row failed for {}: {}", h.getTargetTable(), rowEx.getMessage());
                    }
                }
            }
        }
    }

    public List<MigDdlHistory> listHistory(Long projectId) {
        return ddlHistoryMapper.selectPage(
                new Page<MigDdlHistory>(1, 100, false),
                new LambdaQueryWrapper<MigDdlHistory>()
                        .eq(MigDdlHistory::getProjectId, projectId)
                        .orderByDesc(MigDdlHistory::getExecutedAt)).getRecords();
    }

    private String buildCreateTableDdl(String qualifiedTgt, String targetSchema, String prefix,
                                       TableMeta meta, String tgtDbType, SqlQuoter quoter,
                                       double varcharScale, String casePolicy,
                                       Set<String> keyOrIndexedColsLower, List<String> warnings) {
        StringBuilder sb = new StringBuilder();
        sb.append("CREATE TABLE ").append(qualifiedTgt).append(" (\n");
        List<ColumnMeta> cols = meta.getColumns() != null ? meta.getColumns() : new ArrayList<ColumnMeta>();
        for (int i = 0; i < cols.size(); i++) {
            ColumnMeta c = cols.get(i);
            String colName = applyCase(c.getName(), casePolicy);
            boolean isKeyOrIndexed = c.getName() != null && keyOrIndexedColsLower.contains(c.getName().toLowerCase());
            sb.append("  ").append(quoter.quoteIdentifier(colName)).append(" ")
                    .append(mapColumnType(c, tgtDbType, varcharScale, isKeyOrIndexed));
            String defaultClause = formatColumnDefault(c, targetSchema, prefix, tgtDbType, quoter, casePolicy, warnings);
            if (defaultClause != null && !defaultClause.isEmpty()) {
                sb.append(" DEFAULT ").append(defaultClause);
            }
            if (!c.isNullable()) {
                sb.append(" NOT NULL");
            }
            if (i < cols.size() - 1 || (meta.getPrimaryKeys() != null && !meta.getPrimaryKeys().isEmpty())) {
                sb.append(",");
            }
            sb.append("\n");
        }
        if (meta.getPrimaryKeys() != null && !meta.getPrimaryKeys().isEmpty()) {
            sb.append("  PRIMARY KEY (");
            for (int i = 0; i < meta.getPrimaryKeys().size(); i++) {
                if (i > 0) sb.append(", ");
                sb.append(quoter.quoteIdentifier(applyCase(meta.getPrimaryKeys().get(i), casePolicy)));
            }
            sb.append(")\n");
        }
        sb.append(")");
        return sb.toString();
    }

    /**
     * Convert source column DEFAULT expression into target-dialect-safe DEFAULT expression (DM8 / openGauss / PG).
     * Unsupported proprietary expressions are skipped and recorded into warnings so CREATE TABLE never fails.
     */
    static String formatColumnDefault(ColumnMeta c, String targetSchema, String prefix,
                                      String tgtDbType, SqlQuoter quoter, String casePolicy,
                                      List<String> warnings) {
        if (c == null || c.getDefaultValue() == null) {
            return null;
        }
        String raw = c.getDefaultValue().trim();
        if (raw.isEmpty()) {
            return null;
        }
        // Normalize embedded newlines/tabs common in Oracle ALL_TAB_COLUMNS.DATA_DEFAULT
        String cleaned = raw.replaceAll("[\\r\\n]+", " ").trim();
        // Strip single outer parentheses around literals like (0), ('N'), (-1)
        String unwrapped = cleaned;
        while (unwrapped.startsWith("(") && unwrapped.endsWith(")") && isBalancedOuterParens(unwrapped)) {
            unwrapped = unwrapped.substring(1, unwrapped.length() - 1).trim();
        }
        if (unwrapped.isEmpty() || "NULL".equalsIgnoreCase(unwrapped)) {
            return null;
        }

        boolean isDm = "DM8".equalsIgnoreCase(tgtDbType);
        String upper = unwrapped.toUpperCase();

        // 1. Numeric literal (0, -1, 0.00, 100)
        if (NUMBER_LITERAL_PATTERN.matcher(unwrapped).matches()) {
            return unwrapped;
        }

        // 2. String literal ('N', '0', '')
        if (STRING_LITERAL_PATTERN.matcher(unwrapped).matches()) {
            return unwrapped;
        }
        // PG typed string literal e.g. 'N'::character varying -> 'N'
        if (unwrapped.startsWith("'") && unwrapped.contains("'::")) {
            int castPos = unwrapped.indexOf("'::");
            String lit = unwrapped.substring(0, castPos + 1);
            if (STRING_LITERAL_PATTERN.matcher(lit).matches()) {
                return lit;
            }
        }

        // 3. Boolean literal
        if ("TRUE".equals(upper)) {
            return isDm ? "1" : "TRUE";
        }
        if ("FALSE".equals(upper)) {
            return isDm ? "0" : "FALSE";
        }

        // 4. Standard date / timestamp functions
        if ("SYSDATE".equals(upper) || "SYSDATE()".equals(upper)) {
            return isDm ? "SYSDATE" : "CURRENT_TIMESTAMP";
        }
        if ("SYSTIMESTAMP".equals(upper) || "CURRENT_TIMESTAMP".equals(upper)
                || upper.startsWith("CURRENT_TIMESTAMP(")
                || "LOCALTIMESTAMP".equals(upper) || upper.startsWith("LOCALTIMESTAMP(")
                || "NOW()".equals(upper) || "GETDATE()".equals(upper)) {
            return "CURRENT_TIMESTAMP";
        }
        if ("CURRENT_DATE".equals(upper) || "CURDATE()".equals(upper)) {
            return isDm ? "CURRENT_DATE" : "CURRENT_TIMESTAMP";
        }
        if (upper.startsWith("TO_DATE(") || upper.startsWith("TO_TIMESTAMP(")) {
            return unwrapped;
        }

        // 5. Session user function
        if ("USER".equals(upper) || "CURRENT_USER".equals(upper)) {
            return isDm ? "USER" : "CURRENT_USER";
        }

        // 6. Oracle SYS_GUID()
        if ("SYS_GUID()".equals(upper)) {
            if (isDm) {
                return "SYS_GUID()";
            }
            if (warnings != null) {
                warnings.add("列 " + c.getName() + " 默认值 SYS_GUID() 在目标库不直接兼容，已跳过请按需手工补充");
            }
            return null;
        }

        // 7. Oracle sequence default: [schema.]seq.NEXTVAL
        Matcher oraSeq = ORACLE_NEXTVAL_PATTERN.matcher(unwrapped);
        if (oraSeq.matches()) {
            String seqName = oraSeq.group(3) != null ? oraSeq.group(3) : oraSeq.group(4);
            if (seqName != null && seqName.toUpperCase().startsWith("ISEQ$$_")) {
                if (warnings != null) {
                    warnings.add("列 " + c.getName() + " 使用了 Oracle 隐式自增序列 " + seqName + "，已跳过默认值请按需配置自增");
                }
                return null;
            }
            if (seqName != null && !seqName.isEmpty()) {
                String tgtSeq = applyCaseStatic((prefix != null ? prefix : "") + seqName, casePolicy);
                String qualifiedSeq = quoter.qualifyTable(targetSchema, tgtSeq);
                return isDm ? (qualifiedSeq + ".NEXTVAL") : ("nextval('" + qualifiedSeq.replace("'", "''") + "')");
            }
        }

        // 8. PG / openGauss nextval('seq'::regclass)
        Matcher pgSeq = PG_NEXTVAL_PATTERN.matcher(unwrapped);
        if (pgSeq.matches()) {
            String rawRef = pgSeq.group(1);
            String seqName = rawRef.contains(".") ? rawRef.substring(rawRef.lastIndexOf('.') + 1) : rawRef;
            seqName = seqName.replace("\"", "").trim();
            if (!seqName.isEmpty()) {
                String tgtSeq = applyCaseStatic((prefix != null ? prefix : "") + seqName, casePolicy);
                String qualifiedSeq = quoter.qualifyTable(targetSchema, tgtSeq);
                return isDm ? (qualifiedSeq + ".NEXTVAL") : ("nextval('" + qualifiedSeq.replace("'", "''") + "')");
            }
        }

        // 9. Unsupported proprietary expression (e.g. SYS_CONTEXT, USERENV, custom PL/SQL function)
        if (warnings != null) {
            warnings.add("列 " + c.getName() + " 默认值 [" + truncateStatic(cleaned, 60) + "] 含源库专有表达式，已跳过请手工复核");
        }
        return null;
    }

    private static boolean isBalancedOuterParens(String s) {
        if (s.length() < 2 || s.charAt(0) != '(' || s.charAt(s.length() - 1) != ')') {
            return false;
        }
        int depth = 0;
        boolean inQuote = false;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == '\'') {
                inQuote = !inQuote;
            } else if (!inQuote) {
                if (ch == '(') depth++;
                else if (ch == ')') {
                    depth--;
                    if (depth == 0 && i < s.length() - 1) {
                        return false;
                    }
                }
            }
        }
        return depth == 0;
    }

    static String mapColumnType(ColumnMeta c, String tgtDbType, double varcharScale, boolean isKeyOrIndexed) {
        String nt = c.getNativeType() != null ? c.getNativeType().toUpperCase().trim() : "";
        CanonicalType ct = c.getCanonicalType();
        String uDb = tgtDbType != null ? tgtDbType.trim().toUpperCase() : "DM8";
        boolean isDm = "DM8".equals(uDb);
        boolean isPgLike = "OPENGAUSS".equals(uDb) || "GAUSSDB".equals(uDb)
                || "POSTGRESQL".equals(uDb) || "PG".equals(uDb) || "POSTGRES".equals(uDb);
        boolean isMysql = "MYSQL".equals(uDb) || "MARIADB".equals(uDb);

        if (ct == CanonicalType.BLOB || ct == CanonicalType.BYTES || nt.contains("BLOB") || nt.contains("RAW") || nt.contains("IMAGE") || nt.contains("BYTEA")) {
            return isDm ? "BLOB" : "BYTEA";
        }
        // Structured JSON / JSONB types (avoid truncating to VARCHAR(255))
        if ("JSONB".equals(nt) || "JSON".equals(nt)) {
            if (isPgLike) {
                return "JSONB".equals(nt) ? "JSONB" : "JSON";
            }
            if (isMysql) {
                return "JSON";
            }
            return isDm ? "CLOB" : "TEXT";
        }
        // UUID type
        if ("UUID".equals(nt)) {
            if (isPgLike) {
                return "UUID";
            }
            return isDm ? "VARCHAR2(36)" : "VARCHAR(36)";
        }
        if (ct == CanonicalType.TEXT || nt.contains("CLOB") || nt.equals("LONG") || nt.equals("TEXT") || nt.contains("NCLOB")) {
            return isDm ? "CLOB" : "TEXT";
        }
        if (ct == CanonicalType.BOOLEAN || nt.equals("BIT") || nt.equals("BOOLEAN") || nt.equals("BOOL")) {
            return isDm ? "BIT" : "BOOLEAN";
        }
        // Small / tiny integer types (map cleanly instead of falling through to NUMBER / VARCHAR)
        if (ct == CanonicalType.TINYINT || nt.equals("TINYINT") || nt.startsWith("TINYINT(")) {
            if (isPgLike) {
                return "SMALLINT";
            }
            return "TINYINT";
        }
        if (ct == CanonicalType.SMALLINT || nt.equals("SMALLINT") || nt.startsWith("SMALLINT(") || nt.equals("INT2")) {
            return "SMALLINT";
        }
        // INTERVAL YEAR TO MONTH / INTERVAL DAY TO SECOND (both DM8 and openGauss support standard syntax)
        if (nt.startsWith("INTERVAL ")) {
            if (nt.contains("YEAR")) {
                return "INTERVAL YEAR TO MONTH";
            }
            if (nt.contains("DAY")) {
                return "INTERVAL DAY TO SECOND";
            }
            return nt;
        }
        // TIMESTAMP WITH [LOCAL] TIME ZONE / TIMESTAMPTZ
        if (ct == CanonicalType.TIMESTAMPTZ || nt.contains("TIME ZONE") || nt.equals("TIMESTAMPTZ")) {
            Matcher m = TS_FRAC_PRECISION_PATTERN.matcher(nt);
            String prec = m.find() ? ("(" + Math.min(6, Math.max(0, Integer.parseInt(m.group(1)))) + ")") : "";
            return "TIMESTAMP" + prec + " WITH TIME ZONE";
        }
        if (ct == CanonicalType.TIMESTAMP || ct == CanonicalType.DATE || nt.equals("DATE") || nt.startsWith("TIMESTAMP") || nt.equals("DATETIME")) {
            return "TIMESTAMP";
        }
        if (ct == CanonicalType.TIME || nt.equals("TIME")) {
            return "TIME";
        }
        // Floating-point types (BINARY_FLOAT / BINARY_DOUBLE / FLOAT / DOUBLE / REAL)
        if (ct == CanonicalType.FLOAT || nt.equals("BINARY_FLOAT") || nt.equals("FLOAT4") || nt.equals("REAL")) {
            return "REAL";
        }
        if (ct == CanonicalType.DOUBLE || nt.equals("BINARY_DOUBLE") || nt.equals("FLOAT8")
                || nt.startsWith("DOUBLE") || nt.startsWith("FLOAT")) {
            return "DOUBLE PRECISION";
        }
        // Exact numeric & integer types
        if (ct == CanonicalType.INT || ct == CanonicalType.BIGINT || ct == CanonicalType.DECIMAL
                || nt.startsWith("NUMBER") || nt.startsWith("DEC") || nt.startsWith("NUMERIC") || nt.contains("INT")) {
            int p = c.getPrecision();
            int s = c.getScale();
            if (s < 0) {
                // Negative scale (e.g. Oracle NUMBER(10, -2)) is unsupported in PG/openGauss and strict DM8
                return isDm ? "NUMBER" : "NUMERIC";
            }
            if (p > 0) {
                if (s > 0) {
                    int safeP = Math.min(Math.max(p, s), 38);
                    int safeS = Math.min(s, safeP);
                    return (isDm ? "NUMBER(" : "NUMERIC(") + safeP + "," + safeS + ")";
                }
                if (p <= 9 && ct == CanonicalType.INT) {
                    return "INTEGER";
                }
                if (p <= 18 && ct == CanonicalType.BIGINT) {
                    return "BIGINT";
                }
                return (isDm ? "NUMBER(" : "NUMERIC(") + Math.min(p, 38) + ",0)";
            }
            if (s > 0) {
                // Oracle NUMBER(*, s) where precision is null/0 but scale > 0
                return (isDm ? "NUMBER(38," : "NUMERIC(38,") + Math.min(s, 38) + ")";
            }
            if (ct == CanonicalType.INT) return "INTEGER";
            if (ct == CanonicalType.BIGINT) return "BIGINT";
            return isDm ? "NUMBER" : "NUMERIC";
        }

        // String / VARCHAR / CHAR
        int baseLen = c.getCharLength() > 0 ? c.getCharLength() : c.getLength();
        if (baseLen <= 0) baseLen = 255;
        boolean charSemantic = "C".equalsIgnoreCase(c.getCharUsed()) || nt.startsWith("NCHAR") || nt.startsWith("NVARCHAR");
        if (isDm) {
            // DM8 VARCHAR2 defaults to UTF-8 BYTE semantics: Oracle CHAR-semantic columns (e.g. VARCHAR2(4000 CHAR))
            // can need up to 3 bytes per Chinese char; cap at 8188 for PK/indexed columns to prevent illegal CLOB keys.
            double effScale = charSemantic ? Math.max(varcharScale, 2.0) : varcharScale;
            int scaled = (int) Math.ceil(baseLen * effScale);
            boolean overflow = scaled > 8188 || (charSemantic && baseLen * 3 > 8188 && baseLen > 2700);
            if (overflow) {
                return isKeyOrIndexed ? "VARCHAR2(8188)" : "CLOB";
            }
            return "VARCHAR2(" + Math.max(1, scaled) + ")";
        } else {
            int scaled = (int) Math.ceil(baseLen * varcharScale);
            if (scaled > 10000) {
                return isKeyOrIndexed ? "VARCHAR(10000)" : "TEXT";
            }
            return "VARCHAR(" + Math.max(1, scaled) + ")";
        }
    }

    private List<String> buildCommentDdls(String qualifiedTgt, TableMeta meta, String tgtDbType,
                                          SqlQuoter quoter, String casePolicy) {
        List<String> list = new ArrayList<String>();
        if ("H2".equals(tgtDbType)) {
            return list;
        }
        if (meta.getComment() != null && !meta.getComment().trim().isEmpty()) {
            list.add("COMMENT ON TABLE " + qualifiedTgt + " IS '" + escapeSql(meta.getComment().trim()) + "'");
        }
        if (meta.getColumns() != null) {
            for (ColumnMeta c : meta.getColumns()) {
                if (c.getComment() != null && !c.getComment().trim().isEmpty()) {
                    String colName = applyCase(c.getName(), casePolicy);
                    list.add("COMMENT ON COLUMN " + qualifiedTgt + "." + quoter.quoteIdentifier(colName)
                            + " IS '" + escapeSql(c.getComment().trim()) + "'");
                }
            }
        }
        return list;
    }

    static List<String> buildIndexDdls(String targetSchema, String tgtTable, String prefix,
                                       List<MetadataService.SecondaryIndexMeta> indexes, String tgtDbType,
                                       SqlQuoter quoter, String casePolicy) {
        List<String> ddls = new ArrayList<String>();
        String qualifiedTgt = quoter.qualifyTable(targetSchema, tgtTable);
        for (MetadataService.SecondaryIndexMeta idx : indexes) {
            if (idx.getColumns().isEmpty()) continue;
            String rawIdxName = (prefix != null && !prefix.isEmpty() ? prefix : "") + idx.getName();
            if (rawIdxName.length() > 60) {
                // Deterministic 8-hex CRC32 suffix over table + index name prevents cross-table truncation collisions
                String hash8 = shortHash8((tgtTable != null ? tgtTable : "") + ":" + rawIdxName);
                rawIdxName = rawIdxName.substring(0, 51) + "_" + hash8;
            }
            String idxName = applyCaseStatic(rawIdxName, casePolicy);
            StringBuilder cols = new StringBuilder();
            for (int i = 0; i < idx.getColumns().size(); i++) {
                if (i > 0) cols.append(", ");
                cols.append(quoter.quoteIdentifier(applyCaseStatic(idx.getColumns().get(i), casePolicy)));
                if (idx.isColumnDesc(i)) {
                    cols.append(" DESC");
                }
            }
            String qualifiedIdx = "DM8".equalsIgnoreCase(tgtDbType) && targetSchema != null && !targetSchema.trim().isEmpty()
                    ? quoter.qualifyTable(targetSchema, idxName)
                    : quoter.quoteIdentifier(idxName);
            ddls.add("CREATE " + (idx.isUnique() ? "UNIQUE " : "") + "INDEX " + qualifiedIdx
                    + " ON " + qualifiedTgt + " (" + cols + ")");
        }
        return ddls;
    }

    private static String shortHash8(String input) {
        CRC32 crc = new CRC32();
        crc.update(input.getBytes(StandardCharsets.UTF_8));
        return String.format("%08x", crc.getValue());
    }

    static List<MetadataService.SecondaryIndexMeta> filterOutPkIndexes(
            List<MetadataService.SecondaryIndexMeta> list, Set<String> pkLower) {
        List<MetadataService.SecondaryIndexMeta> res = new ArrayList<MetadataService.SecondaryIndexMeta>();
        if (list == null || list.isEmpty()) {
            return res;
        }
        for (MetadataService.SecondaryIndexMeta im : list) {
            if (im == null || im.getName() == null || im.getColumns().isEmpty()) {
                continue;
            }
            String upperName = im.getName().toUpperCase();
            // Do NOT blanket-skip DM8 INDEX3355* indexes because DM8 also uses INDEX3355* for non-PK unique/secondary indexes;
            // PK indexes are excluded via exact PK constraint index_name in MetadataService and PK column-set matching below.
            if (upperName.equals("PRIMARY") || upperName.startsWith("PRIMARY_KEY_")) {
                continue;
            }
            if (!pkLower.isEmpty() && im.isUnique() && im.getColumns().size() == pkLower.size()) {
                boolean sameAsPk = true;
                for (String c : im.getColumns()) {
                    if (c == null || !pkLower.contains(c.toLowerCase())) {
                        sameAsPk = false;
                        break;
                    }
                }
                if (sameAsPk) {
                    continue;
                }
            }
            res.add(im);
        }
        return res;
    }

    private String applyCase(String name, String casePolicy) {
        return applyCaseStatic(name, casePolicy);
    }

    private static String applyCaseStatic(String name, String casePolicy) {
        if (name == null) return "";
        if ("UPPER".equals(casePolicy)) return name.toUpperCase();
        if ("LOWER".equals(casePolicy)) return name.toLowerCase();
        return name;
    }

    private String escapeSql(String s) {
        return s.replace("'", "''");
    }

    private String stripTrailingSemicolon(String sql) {
        String s = sql;
        while (s.endsWith(";")) {
            s = s.substring(0, s.length() - 1).trim();
        }
        return s;
    }

    private String truncate(String s, int max) {
        return truncateStatic(s, max);
    }

    private static String truncateStatic(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max);
    }

    private static class ItemExecOutcome {
        int succeeded;
        int failed;
        final List<DdlExecEntry> details = new ArrayList<DdlExecEntry>();
        final List<MigDdlHistory> histories = new ArrayList<MigDdlHistory>();
    }

    @Data
    public static class DdlPreviewReq {
        private List<String> sourceTables = new ArrayList<String>();
        private Double varcharScale = 1.5;
        private String targetTablePrefix = "";
        private String casePolicy;
        private Boolean includeComments = true;
        private Boolean forceRefresh = false;
    }

    @Data
    public static class DdlTablePreview {
        private String sourceTable;
        private String targetTable;
        private boolean targetExists;
        private int columnCount;
        private int indexCount;
        private String createTableDdl;
        private List<String> commentDdls = new ArrayList<String>();
        private List<String> createIndexDdls = new ArrayList<String>();
        private List<String> warnings = new ArrayList<String>();
    }

    @Data
    public static class DdlSequenceSummary {
        private String sequenceName;
        private String lastNumber;
        private String incrementBy;
        private boolean targetExists;
    }

    @Data
    public static class DdlSequencePreviewReq {
        private List<String> sourceSequences = new ArrayList<String>();
        private String targetTablePrefix = "";
        private String casePolicy;
        private Long startOffset = 0L;
        private Boolean forceRefresh = false;
    }

    @Data
    public static class DdlSequencePreview {
        private String sourceSequence;
        private String targetSequence;
        private boolean targetExists;
        private String incrementBy;
        private String lastNumber;
        private String minValue;
        private String maxValue;
        private long cacheSize;
        private boolean cycle;
        private String createSequenceDdl;
    }

    @Data
    public static class DdlExecuteReq {
        private String ddlType = "CREATE_TABLE"; // CREATE_TABLE / CREATE_INDEX / CREATE_SEQUENCE / ALL
        private Boolean dropIfExists = false;
        private List<DdlExecuteItem> items = new ArrayList<DdlExecuteItem>();
    }

    @Data
    public static class DdlExecuteItem {
        private String sourceTable;
        private String targetTable;
        private List<String> sqls = new ArrayList<String>();
    }

    @Data
    public static class DdlExecEntry {
        private String sourceTable;
        private String targetTable;
        private String ddlType;
        private String sql;
        private String status;
        private String errorMsg;
    }

    @Data
    public static class DdlExecuteResult {
        private int succeeded;
        private int failed;
        private List<DdlExecEntry> details = new ArrayList<DdlExecEntry>();
    }
}
