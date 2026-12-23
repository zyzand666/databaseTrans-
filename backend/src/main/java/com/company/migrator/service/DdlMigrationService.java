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
            "^nextval\\s*\\(\\s*'([^']+)'(?:\\s*::\\s*(?:pg_catalog\\.)?regclass)?\\s*\\)$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern PG_MULTIWORD_TYPE_PATTERN = Pattern.compile(
            "^(?:(?:\"[A-Za-z0-9_$# -]+\"|[A-Za-z_][A-Za-z0-9_$#]*)\\s*\\.\\s*)?"
                    + "(?:"
                    + "(?:NATIONAL\\s+)?CHAR(?:ACTER)?\\s+VARYING(?:\\s*\\(\\s*\\d+(?:\\s+(?:CHAR|BYTE))?\\s*\\))?"
                    + "|NATIONAL\\s+CHAR(?:ACTER)?(?:\\s*\\(\\s*\\d+(?:\\s+(?:CHAR|BYTE))?\\s*\\))?"
                    + "|DOUBLE\\s+PRECISION"
                    + "|BIT\\s+VARYING(?:\\s*\\(\\s*\\d+\\s*\\))?"
                    + "|TIMESTAMP(?:\\s*\\(\\s*\\d+\\s*\\))?\\s+(?:WITH|WITHOUT)\\s+TIME\\s+ZONE"
                    + "|TIME(?:\\s*\\(\\s*\\d+\\s*\\))?\\s+(?:WITH|WITHOUT)\\s+TIME\\s+ZONE"
                    + "|INTERVAL(?:\\s+(?:YEAR|MONTH|DAY|HOUR|MINUTE|SECOND)(?:\\s+TO\\s+(?:YEAR|MONTH|DAY|HOUR|MINUTE|SECOND))?)?(?:\\s*\\(\\s*\\d+\\s*\\))?"
                    + ")$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern PG_SINGLE_TYPE_PATTERN = Pattern.compile(
            "^(?:(?:\"[A-Za-z0-9_$# -]+\"|[A-Za-z_][A-Za-z0-9_$#]*)\\s*\\.\\s*)?"
                    + "(?:\"[A-Za-z0-9_$# -]+\"|[A-Za-z_][A-Za-z0-9_$#]*)"
                    + "(?:\\s*\\(\\s*\\d+(?:\\s*,\\s*\\d+|\\s+(?:CHAR|BYTE))?\\s*\\))?$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern ISO_DATE_LITERAL_PATTERN = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}$");
    private static final Pattern ISO_TIMESTAMP_LITERAL_PATTERN = Pattern.compile(
            "^\\d{4}-\\d{2}-\\d{2}[ T]\\d{2}:\\d{2}:\\d{2}(?:\\.\\d+)?$");
    private static final Pattern ISO_TIMESTAMPTZ_LITERAL_PATTERN = Pattern.compile(
            "^\\d{4}-\\d{2}-\\d{2}[ T]\\d{2}:\\d{2}:\\d{2}(?:\\.\\d+)?(?:\\s*[+-]\\d{2}:\\d{2})$");
    private static final Pattern ISO_TIME_LITERAL_PATTERN = Pattern.compile("^\\d{2}:\\d{2}:\\d{2}(?:\\.\\d+)?$");
    private static final Pattern DOLLAR_TAG_PATTERN = Pattern.compile("\\$[A-Za-z_][A-Za-z0-9_]*\\$");
    private static final Pattern NATIVE_TYPE_LEN_PATTERN = Pattern.compile("\\(\\s*(\\d+)(?:\\s+(?:CHAR|BYTE))?\\s*\\)", Pattern.CASE_INSENSITIVE);
    private static final Pattern TS_FRAC_PRECISION_PATTERN = Pattern.compile("\\((\\d+)\\)");
    private static final Pattern SAFE_DDL_IDENT_PATTERN = Pattern.compile(
            "^[A-Za-z0-9_$#\\u4e00-\\u9fa5][A-Za-z0-9_$#\\u4e00-\\u9fa5-]{0,127}$");
    private static final Pattern ALLOWED_DDL_PATTERN = Pattern.compile(
            "^(?:"
                    + "CREATE\\s+TABLE\\s+"
                    + "|CREATE\\s+(?:UNIQUE\\s+)?INDEX\\s+"
                    + "|CREATE\\s+SEQUENCE\\s+"
                    + "|COMMENT\\s+ON\\s+(?:TABLE|COLUMN|INDEX|SEQUENCE)\\s+"
                    + "|ALTER\\s+TABLE\\s+(?:ONLY\\s+)?(?:IF\\s+EXISTS\\s+)?"
                    + "(?:(?:\"[^\"]+\"|`[^`]+`|[A-Za-z0-9_$#]+)\\s*\\.\\s*)?"
                    + "(?:\"[^\"]+\"|`[^`]+`|[A-Za-z0-9_$#]+)"
                    + "\\s+(?:MODIFY|ALTER|ADD)\\b"
                    + ").*$");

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
        String srcDbType = normalizeDbType(srcDs.getDbType());
        String tgtDbType = normalizeDbType(tgtDs.getDbType());
        String casePolicy = req.getCasePolicy() != null && !req.getCasePolicy().trim().isEmpty()
                ? req.getCasePolicy().trim().toUpperCase()
                : (("DM8".equals(tgtDbType) || "ORACLE".equals(tgtDbType)) ? "UPPER" : "LOWER");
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
            boolean hasColumns = meta.getColumns() != null && !meta.getColumns().isEmpty();
            String createTableDdl;
            List<String> commentDdls;
            List<String> indexDdls;
            if (!hasColumns) {
                warnings.add("源表 " + cleanSrc + " 不存在或无可用列元数据，已跳过建表 DDL 生成");
                createTableDdl = "";
                commentDdls = new ArrayList<String>();
                indexDdls = new ArrayList<String>();
            } else {
                createTableDdl = buildCreateTableDdl(
                        qualifiedTgt, targetSchema, prefix, meta, srcDbType, tgtDbType, tgtQuoter, varcharScale, casePolicy,
                        includeComments, keyOrIndexedColsLower, warnings);
                commentDdls = includeComments
                        ? buildCommentDdls(qualifiedTgt, meta, tgtDbType, tgtQuoter, casePolicy)
                        : new ArrayList<String>();
                indexDdls = buildIndexDdls(targetSchema, tgtTable, prefix, indexes, tgtDbType, tgtQuoter, casePolicy);
                totalIndexCount += indexDdls.size();
            }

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

        String tgtDbType = normalizeDbType(tgtDs.getDbType());
        String prefix = req != null && req.getTargetTablePrefix() != null ? req.getTargetTablePrefix().trim() : "";
        String casePolicy = req != null && req.getCasePolicy() != null && !req.getCasePolicy().trim().isEmpty()
                ? req.getCasePolicy().trim().toUpperCase()
                : (("DM8".equals(tgtDbType) || "ORACLE".equals(tgtDbType)) ? "UPPER" : "LOWER");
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
        String normDb = normalizeDbType(tgtDbType);
        boolean isDm = "DM8".equals(normDb) || "ORACLE".equals(normDb);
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

        // Fail-fast upfront validation: strict DDL whitelist, single-statement guard, and DROP identifier safety check
        if (dropIfExists && project.getTargetSchema() != null && !project.getTargetSchema().trim().isEmpty()) {
            validateSafeDdlIdentifier(project.getTargetSchema(), "targetSchema");
        }
        for (DdlExecuteItem item : items) {
            if (item == null) {
                continue;
            }
            if (dropIfExists && item.getTargetTable() != null && !item.getTargetTable().trim().isEmpty()) {
                validateSafeDdlIdentifier(item.getTargetTable(), "targetTable");
            }
            if (item.getSqls() != null) {
                for (String rawSql : item.getSqls()) {
                    if (rawSql == null || rawSql.trim().isEmpty()) {
                        continue;
                    }
                    validateAndNormalizeDdlSql(rawSql);
                }
            }
        }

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
            String norm = validateAndNormalizeDdlSql(raw);
            if (norm.startsWith("CREATE SEQUENCE ")) {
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
        String u = normalizeDbType(dbType);
        return "OPENGAUSS".equals(u) || "POSTGRESQL".equals(u)
                || "MYSQL".equals(u) || "H2".equals(u) || "DM8".equals(u);
    }

    static String normalizeDbType(String dbType) {
        if (dbType == null || dbType.trim().isEmpty()) {
            return "DM8";
        }
        String u = dbType.trim().toUpperCase();
        if ("DM".equals(u) || "DAMENG".equals(u) || "DM8".equals(u)) {
            return "DM8";
        }
        if ("PG".equals(u) || "POSTGRES".equals(u) || "POSTGRESQL".equals(u)) {
            return "POSTGRESQL";
        }
        if ("GAUSSDB".equals(u) || "OPENGAUSS".equals(u)) {
            return "OPENGAUSS";
        }
        if ("MARIADB".equals(u) || "MYSQL".equals(u)) {
            return "MYSQL";
        }
        return u;
    }

    static void validateSafeDdlIdentifier(String rawIdent, String fieldName) {
        if (rawIdent == null || rawIdent.trim().isEmpty()) {
            throw new BizException(ErrorCode.INVALID_PARAM, fieldName + " 不能为空");
        }
        String trimmed = rawIdent.trim();
        if (trimmed.contains(";") || trimmed.contains("--") || trimmed.contains("/*") || trimmed.contains("*/")
                || trimmed.indexOf('\r') >= 0 || trimmed.indexOf('\n') >= 0 || trimmed.indexOf('\0') >= 0) {
            throw new BizException(ErrorCode.INVALID_PARAM, fieldName + " 包含非法标识符字符，拒绝执行 DDL: " + trimmed);
        }
        String body = trimmed;
        if (body.length() >= 2 && ((body.startsWith("\"") && body.endsWith("\""))
                || (body.startsWith("`") && body.endsWith("`")))) {
            body = body.substring(1, body.length() - 1);
        }
        if (body.isEmpty() || body.contains("--") || !SAFE_DDL_IDENT_PATTERN.matcher(body).matches()) {
            throw new BizException(ErrorCode.INVALID_PARAM, fieldName + " 包含非法标识符字符，拒绝执行 DDL: " + trimmed);
        }
    }

    /**
     * 剥离 SQL 注释与单引号字面量，禁止多语句分号，并严格校验受控 DDL 白名单前缀。
     * 返回折叠空格且大写的骨架语句用于安全分类与白名单校验。
     */
    static String validateAndNormalizeDdlSql(String rawSql) {
        if (rawSql == null || rawSql.trim().isEmpty()) {
            throw new BizException(ErrorCode.INVALID_PARAM, "DDL 语句不能为空");
        }
        if (rawSql.indexOf('\0') >= 0) {
            throw new BizException(ErrorCode.INVALID_PARAM, "DDL 语句包含非法控制字符");
        }
        StringBuilder stripped = new StringBuilder(rawSql.length());
        int len = rawSql.length();
        boolean inSingleQuote = false;
        int i = 0;
        while (i < len) {
            char c = rawSql.charAt(i);
            if (inSingleQuote) {
                if (c == '\'') {
                    if (i + 1 < len && rawSql.charAt(i + 1) == '\'') {
                        i += 2;
                        continue;
                    }
                    inSingleQuote = false;
                    stripped.append('\'');
                }
                i++;
                continue;
            }
            if (c == '\'') {
                inSingleQuote = true;
                stripped.append('\'');
                i++;
                continue;
            }
            if (c == '-' && i + 1 < len && rawSql.charAt(i + 1) == '-') {
                stripped.append(' ');
                i += 2;
                while (i < len && rawSql.charAt(i) != '\n' && rawSql.charAt(i) != '\r') {
                    i++;
                }
                continue;
            }
            if (c == '/' && i + 1 < len && rawSql.charAt(i + 1) == '*') {
                if (i + 2 < len && rawSql.charAt(i + 2) == '!') {
                    throw new BizException(ErrorCode.INVALID_PARAM, "DDL 语句包含禁止的条件可执行注释 (/*! ... */)");
                }
                int close = rawSql.indexOf("*/", i + 2);
                if (close < 0) {
                    throw new BizException(ErrorCode.INVALID_PARAM, "DDL 语句包含未闭合的块注释");
                }
                stripped.append(' ');
                i = close + 2;
                continue;
            }
            if (c == '$' && i + 1 < len && rawSql.charAt(i + 1) == '$') {
                throw new BizException(ErrorCode.INVALID_PARAM, "DDL 语句包含禁止的 $$ 语句块");
            }
            stripped.append(c);
            i++;
        }
        if (inSingleQuote) {
            throw new BizException(ErrorCode.INVALID_PARAM, "DDL 语句包含未闭合的单引号字符串");
        }

        String skeleton = stripped.toString().trim();
        if (skeleton.isEmpty()) {
            throw new BizException(ErrorCode.INVALID_PARAM, "DDL 语句为空或仅包含注释");
        }
        if (skeleton.endsWith(";")) {
            skeleton = skeleton.substring(0, skeleton.length() - 1).trim();
        }
        if (skeleton.indexOf(';') >= 0) {
            throw new BizException(ErrorCode.INVALID_PARAM, "禁止在单条 DDL 中包含分号多语句");
        }
        String normalized = skeleton.replaceAll("\\s+", " ").trim().toUpperCase();
        if (!ALLOWED_DDL_PATTERN.matcher(normalized).matches()) {
            throw new BizException(ErrorCode.INVALID_PARAM,
                    "拒绝执行非白名单 DDL 语句（仅允许 CREATE TABLE / CREATE [UNIQUE] INDEX / CREATE SEQUENCE / COMMENT ON / ALTER TABLE MODIFY|ALTER|ADD）");
        }
        return normalized;
    }

    private ItemExecOutcome executeSingleItem(Connection tgtConn, String tgtDbType, Long projectId, String targetSchema,
                                              SqlQuoter tgtQuoter, String ddlType, boolean dropIfExists,
                                              DdlExecuteItem item, String clientIp) {
        ItemExecOutcome outcome = new ItemExecOutcome();
        if (item == null || item.getSqls() == null) {
            return outcome;
        }
        List<String> nonCommentSqls = new ArrayList<String>();
        List<String> nonCommentNorms = new ArrayList<String>();
        List<String> commentSqls = new ArrayList<String>();
        boolean hasCreateTable = false;
        boolean hasCreateSequence = false;
        for (String rawSql : item.getSqls()) {
            if (rawSql == null || rawSql.trim().isEmpty()) continue;
            String normalized = validateAndNormalizeDdlSql(rawSql);
            String sql = stripSingleTrailingSemicolon(rawSql.trim());
            if (normalized.startsWith("COMMENT ON ")) {
                commentSqls.add(sql);
            } else {
                if (normalized.startsWith("CREATE TABLE ")) {
                    hasCreateTable = true;
                } else if (normalized.startsWith("CREATE SEQUENCE ")) {
                    hasCreateSequence = true;
                }
                nonCommentSqls.add(sql);
                nonCommentNorms.add(normalized);
            }
        }

        if (dropIfExists && item.getTargetTable() != null && !item.getTargetTable().trim().isEmpty()) {
            if (targetSchema != null && !targetSchema.trim().isEmpty()) {
                validateSafeDdlIdentifier(targetSchema, "targetSchema");
            }
            validateSafeDdlIdentifier(item.getTargetTable(), "targetTable");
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

        // 1. Execute primary DDL statements (CREATE TABLE / CREATE INDEX / CREATE SEQUENCE / ALTER TABLE) individually for clear diagnostics
        for (int idx = 0; idx < nonCommentSqls.size(); idx++) {
            String sql = nonCommentSqls.get(idx);
            String upperSql = nonCommentNorms.get(idx);
            String stmtDdlType = ddlType;
            if (upperSql.startsWith("CREATE INDEX ") || upperSql.startsWith("CREATE UNIQUE INDEX ")) {
                stmtDdlType = "CREATE_INDEX";
            } else if (upperSql.startsWith("CREATE TABLE ")) {
                stmtDdlType = "CREATE_TABLE";
            } else if (upperSql.startsWith("CREATE SEQUENCE ")) {
                stmtDdlType = "CREATE_SEQUENCE";
            } else if (upperSql.startsWith("ALTER TABLE ")) {
                stmtDdlType = "ALTER_TABLE";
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

    static String buildCreateTableDdl(String qualifiedTgt, String targetSchema, String prefix,
                                      TableMeta meta, String srcDbType, String tgtDbType, SqlQuoter quoter,
                                      double varcharScale, String casePolicy, boolean includeComments,
                                      Set<String> keyOrIndexedColsLower, List<String> warnings) {
        List<ColumnMeta> cols = meta.getColumns() != null ? meta.getColumns() : new ArrayList<ColumnMeta>();
        if (cols.isEmpty()) {
            return "";
        }
        boolean isMysql = "MYSQL".equals(normalizeDbType(tgtDbType));
        StringBuilder sb = new StringBuilder();
        sb.append("CREATE TABLE ").append(qualifiedTgt).append(" (\n");
        for (int i = 0; i < cols.size(); i++) {
            ColumnMeta c = cols.get(i);
            String colName = applyCaseStatic(c.getName(), casePolicy);
            boolean isKeyOrIndexed = c.getName() != null && keyOrIndexedColsLower != null
                    && keyOrIndexedColsLower.contains(c.getName().toLowerCase());
            sb.append("  ").append(quoter.quoteIdentifier(colName)).append(" ")
                    .append(mapColumnType(c, srcDbType, tgtDbType, varcharScale, isKeyOrIndexed));
            String defaultClause = formatColumnDefault(c, targetSchema, prefix, srcDbType, tgtDbType, quoter, casePolicy, warnings);
            if (defaultClause != null && !defaultClause.isEmpty()) {
                sb.append(" DEFAULT ").append(defaultClause);
            }
            if (!c.isNullable()) {
                sb.append(" NOT NULL");
            }
            if (isMysql && includeComments && c.getComment() != null && !c.getComment().trim().isEmpty()) {
                sb.append(" COMMENT '").append(escapeSqlStatic(c.getComment().trim())).append("'");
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
                sb.append(quoter.quoteIdentifier(applyCaseStatic(meta.getPrimaryKeys().get(i), casePolicy)));
            }
            sb.append(")\n");
        }
        sb.append(")");
        if (isMysql && includeComments && meta.getComment() != null && !meta.getComment().trim().isEmpty()) {
            sb.append(" COMMENT='").append(escapeSqlStatic(meta.getComment().trim())).append("'");
        }
        return sb.toString();
    }

    /**
     * Backward-compatible 7-parameter overload (srcDbType unknown / heterogeneous safe mode).
     */
    static String formatColumnDefault(ColumnMeta c, String targetSchema, String prefix,
                                      String tgtDbType, SqlQuoter quoter, String casePolicy,
                                      List<String> warnings) {
        return formatColumnDefault(c, targetSchema, prefix, null, tgtDbType, quoter, casePolicy, warnings);
    }

    /**
     * Convert source column DEFAULT expression into target-dialect-safe DEFAULT expression (DM8 / openGauss / PG / MySQL / Oracle).
     * Supports PG/GaussDB outer type-cast stripping (quote-aware and paren-balanced), silent omission of NULL::&lt;type&gt; defaults,
     * and safe native expression passthrough for homogeneous PG/openGauss/GaussDB migrations.
     */
    static String formatColumnDefault(ColumnMeta c, String targetSchema, String prefix,
                                      String srcDbType, String tgtDbType, SqlQuoter quoter, String casePolicy,
                                      List<String> warnings) {
        if (c == null || c.getDefaultValue() == null) {
            return null;
        }
        String rawInput = c.getDefaultValue();
        // Check NUL before trim() because String.trim() strips <= '\u0020' including '\0'
        if (rawInput.indexOf('\0') >= 0) {
            if (warnings != null) {
                warnings.add("列 " + c.getName() + " 默认值包含非法控制字符，已跳过请手工复核");
            }
            return null;
        }
        String raw = rawInput.trim();
        if (raw.isEmpty()) {
            return null;
        }
        // Normalize embedded newlines/tabs common in Oracle ALL_TAB_COLUMNS.DATA_DEFAULT
        String cleaned = raw.replaceAll("[\\r\\n]+", " ").trim();
        PgCastStripResult stripped = parseOuterPgTypeCasts(cleaned);
        String unwrapped = stripped.expr;
        String outerCastType = stripped.outermostCastType;

        if (unwrapped.isEmpty() || "NULL".equalsIgnoreCase(unwrapped)) {
            return null;
        }

        String normDb = normalizeDbType(tgtDbType);
        boolean isDm = "DM8".equals(normDb) || "ORACLE".equals(normDb);
        boolean isMysql = "MYSQL".equals(normDb);
        boolean isOracle = "ORACLE".equals(normDb);
        boolean homogeneousPgLike = isPgLike(srcDbType) && isPgLike(tgtDbType);
        boolean samePgEngine = homogeneousPgLike && normalizeDbType(srcDbType).equals(normDb);
        String upper = unwrapped.toUpperCase();

        // 1. Numeric literal (0, -1, 0.00, 100) including cast forms like 0::numeric, (-1)::integer
        if (NUMBER_LITERAL_PATTERN.matcher(unwrapped).matches()) {
            return unwrapped;
        }

        // 2. String literal ('N', '0', ' ', '', 'a::b') and typed PG string literals
        if (STRING_LITERAL_PATTERN.matcher(unwrapped).matches()) {
            if (outerCastType == null) {
                return unwrapped;
            }
            String castUpper = outerCastType.trim().toUpperCase().replaceAll("\\s+", " ");
            String castBase = stripSchemaPrefix(castUpper);
            // Array literal cast e.g. '{a,b}'::text[] -> do NOT strip into scalar string; handle via homogeneous passthrough / warning
            if (castUpper.endsWith("[]")) {
                return handleFallbackDefault(c, raw, cleaned, homogeneousPgLike, warnings);
            }
            // Interval / bytea typed string literals -> preserve verbatim on homogeneous PG, warn on heterogeneous
            if (castBase.startsWith("INTERVAL") || "BYTEA".equals(castBase)) {
                return handleFallbackDefault(c, raw, cleaned, homogeneousPgLike, warnings);
            }
            String inner = unwrapped.substring(1, unwrapped.length() - 1);
            // Boolean string cast e.g. 't'::boolean / 'false'::pg_catalog.bool
            if ("BOOLEAN".equals(castBase) || "BOOL".equals(castBase)) {
                if ("TRUE".equalsIgnoreCase(inner) || "T".equalsIgnoreCase(inner)) {
                    return isDm ? "1" : "TRUE";
                }
                if ("FALSE".equalsIgnoreCase(inner) || "F".equalsIgnoreCase(inner)) {
                    return isDm ? "0" : "FALSE";
                }
            }
            // Date / Time / Timestamp typed string literals
            if (isPgDateCast(castUpper)) {
                if (ISO_DATE_LITERAL_PATTERN.matcher(inner).matches()) {
                    return isMysql ? unwrapped : ("DATE " + unwrapped);
                }
                if (ISO_TIMESTAMP_LITERAL_PATTERN.matcher(inner).matches()) {
                    String normTsLit = "'" + inner.replace('T', ' ') + "'";
                    return isMysql ? normTsLit : ("TIMESTAMP " + normTsLit);
                }
                return handleFallbackDefault(c, raw, cleaned, homogeneousPgLike, warnings);
            }
            if (isPgTimestampTzCast(castUpper)) {
                if (homogeneousPgLike) {
                    return handleFallbackDefault(c, raw, cleaned, true, warnings);
                }
                if (ISO_TIMESTAMPTZ_LITERAL_PATTERN.matcher(inner).matches()
                        || ISO_TIMESTAMP_LITERAL_PATTERN.matcher(inner).matches()) {
                    if (isMysql) {
                        return handleFallbackDefault(c, raw, cleaned, false, warnings);
                    }
                    return "TIMESTAMP '" + inner.replace('T', ' ') + "'";
                }
                return handleFallbackDefault(c, raw, cleaned, false, warnings);
            }
            if (isPgTimestampCast(castUpper)) {
                if (ISO_TIMESTAMP_LITERAL_PATTERN.matcher(inner).matches()) {
                    String normTsLit = "'" + inner.replace('T', ' ') + "'";
                    return isMysql ? normTsLit : ("TIMESTAMP " + normTsLit);
                }
                if (ISO_DATE_LITERAL_PATTERN.matcher(inner).matches()) {
                    return isMysql ? ("'" + inner + " 00:00:00'") : ("TIMESTAMP '" + inner + " 00:00:00'");
                }
                return handleFallbackDefault(c, raw, cleaned, homogeneousPgLike, warnings);
            }
            if (isPgTimeTzCast(castUpper)) {
                return handleFallbackDefault(c, raw, cleaned, homogeneousPgLike, warnings);
            }
            if (isPgTimeCast(castUpper)) {
                if (ISO_TIME_LITERAL_PATTERN.matcher(inner).matches()) {
                    return (isMysql || isOracle) ? unwrapped : ("TIME " + unwrapped);
                }
                return handleFallbackDefault(c, raw, cleaned, homogeneousPgLike, warnings);
            }
            // Numeric string cast e.g. '0'::numeric -> unquoted numeric literal when valid
            if (isPgNumericCast(castUpper) && NUMBER_LITERAL_PATTERN.matcher(inner.trim()).matches()) {
                return inner.trim();
            }
            // Character / text / json / jsonb / uuid / general scalar string cast -> return clean string literal
            return unwrapped;
        }

        // 3. Boolean literal (true, false, true::boolean, false::bool)
        if ("TRUE".equals(upper)) {
            return isDm ? "1" : "TRUE";
        }
        if ("FALSE".equals(upper)) {
            return isDm ? "0" : "FALSE";
        }

        // 4. Standard & PG/GaussDB date / timestamp functions
        String compactFuncUpper = upper.replaceAll("\\s+", "");
        if ("SYSDATE".equals(compactFuncUpper) || "SYSDATE()".equals(compactFuncUpper)) {
            return isDm ? "SYSDATE" : "CURRENT_TIMESTAMP";
        }
        if ("SYSTIMESTAMP".equals(compactFuncUpper) || "CURRENT_TIMESTAMP".equals(compactFuncUpper)
                || compactFuncUpper.startsWith("CURRENT_TIMESTAMP(")
                || "LOCALTIMESTAMP".equals(compactFuncUpper) || compactFuncUpper.startsWith("LOCALTIMESTAMP(")
                || "NOW()".equals(compactFuncUpper) || "GETDATE()".equals(compactFuncUpper)
                || "PG_SYSTIMESTAMP()".equals(compactFuncUpper)
                || "PG_CATALOG.PG_SYSTIMESTAMP()".equals(compactFuncUpper)
                || "CLOCK_TIMESTAMP()".equals(compactFuncUpper)
                || "PG_CATALOG.CLOCK_TIMESTAMP()".equals(compactFuncUpper)
                || "STATEMENT_TIMESTAMP()".equals(compactFuncUpper)
                || "PG_CATALOG.STATEMENT_TIMESTAMP()".equals(compactFuncUpper)
                || "TRANSACTION_TIMESTAMP()".equals(compactFuncUpper)
                || "PG_CATALOG.TRANSACTION_TIMESTAMP()".equals(compactFuncUpper)
                || "PG_CATALOG.NOW()".equals(compactFuncUpper)) {
            return "CURRENT_TIMESTAMP";
        }
        if ("CURRENT_DATE".equals(compactFuncUpper) || "CURDATE()".equals(compactFuncUpper)) {
            return isDm ? "CURRENT_DATE" : "CURRENT_TIMESTAMP";
        }
        if ((upper.startsWith("TO_DATE(") || upper.startsWith("TO_TIMESTAMP("))
                && isSafeHomogeneousDefault(unwrapped)) {
            return unwrapped;
        }

        // 5. Session user function
        if ("USER".equals(upper) || "CURRENT_USER".equals(upper)) {
            return isDm ? "USER" : "CURRENT_USER";
        }

        // 6. Oracle / GaussDB A-mode SYS_GUID()
        if ("SYS_GUID()".equals(compactFuncUpper)) {
            if (isDm) {
                return "SYS_GUID()";
            }
            if (samePgEngine && isSafeHomogeneousDefault(raw)) {
                return unwrapped;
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
                if (isMysql) {
                    if (warnings != null) {
                        warnings.add("列 " + c.getName() + " 序列默认值在 MySQL 目标库不支持，已跳过请按需配置 AUTO_INCREMENT");
                    }
                    return null;
                }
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
                if (isMysql) {
                    if (warnings != null) {
                        warnings.add("列 " + c.getName() + " 序列默认值在 MySQL 目标库不支持，已跳过请按需配置 AUTO_INCREMENT");
                    }
                    return null;
                }
                String tgtSeq = applyCaseStatic((prefix != null ? prefix : "") + seqName, casePolicy);
                String qualifiedSeq = quoter.qualifyTable(targetSchema, tgtSeq);
                return isDm ? (qualifiedSeq + ".NEXTVAL") : ("nextval('" + qualifiedSeq.replace("'", "''") + "')");
            }
        }

        // 9. Homogeneous PG/openGauss/GaussDB native expression passthrough vs heterogeneous strict skip+warn
        return handleFallbackDefault(c, raw, cleaned, homogeneousPgLike, warnings);
    }

    private static String handleFallbackDefault(ColumnMeta c, String rawTrimmed, String cleaned,
                                                boolean homogeneousPgLike, List<String> warnings) {
        if (homogeneousPgLike) {
            if (isSafeHomogeneousDefault(rawTrimmed)) {
                return rawTrimmed;
            }
            if (warnings != null) {
                warnings.add("列 " + c.getName() + " 默认值 [" + truncateStatic(cleaned, 60) + "] 含不安全字符或未闭合语法，已跳过请手工复核");
            }
            return null;
        }
        if (warnings != null) {
            warnings.add("列 " + c.getName() + " 默认值 [" + truncateStatic(cleaned, 60) + "] 含源库专有表达式，已跳过请手工复核");
        }
        return null;
    }

    /**
     * Basic SQL-injection & DDL-whitelist safety guard for homogeneous PG/openGauss/GaussDB DEFAULT passthrough.
     * Ensures the expression contains no semicolons, SQL comments, dollar-quoting, control/newline injection,
     * top-level commas, or unbalanced quotes/parentheses/brackets.
     */
    static boolean isSafeHomogeneousDefault(String expr) {
        if (expr == null || expr.isEmpty()) {
            return false;
        }
        if (expr.contains(";") || expr.contains("--") || expr.contains("/*") || expr.contains("*/")
                || expr.contains("$$")) {
            return false;
        }
        int len = expr.length();
        boolean inSingleQuote = false;
        boolean inDoubleQuote = false;
        int parenDepth = 0;
        int bracketDepth = 0;
        StringBuilder outsideSingleQuote = new StringBuilder(len);
        for (int i = 0; i < len; i++) {
            char ch = expr.charAt(i);
            if (ch == '\0' || ch == '\r' || ch == '\n' || (ch < 0x20 && ch != '\t')) {
                return false;
            }
            if (inSingleQuote) {
                if (ch == '\'') {
                    if (i + 1 < len && expr.charAt(i + 1) == '\'') {
                        i++;
                    } else {
                        inSingleQuote = false;
                    }
                }
                continue;
            }
            if (inDoubleQuote) {
                if (ch == '\'') {
                    // Keep aligned with validateAndNormalizeDdlSql (which does not track double-quoted identifiers)
                    return false;
                }
                if (ch == '"') {
                    if (i + 1 < len && expr.charAt(i + 1) == '"') {
                        i++;
                    } else {
                        inDoubleQuote = false;
                    }
                }
                continue;
            }
            if (ch == '\'') {
                inSingleQuote = true;
                outsideSingleQuote.append(' ');
                continue;
            }
            if (ch == '"') {
                inDoubleQuote = true;
                outsideSingleQuote.append(' ');
                continue;
            }
            outsideSingleQuote.append(ch);
            if (ch == '(') {
                parenDepth++;
            } else if (ch == ')') {
                parenDepth--;
                if (parenDepth < 0) {
                    return false;
                }
            } else if (ch == '[') {
                bracketDepth++;
            } else if (ch == ']') {
                bracketDepth--;
                if (bracketDepth < 0) {
                    return false;
                }
            } else if (ch == ',' && parenDepth == 0 && bracketDepth == 0) {
                return false;
            }
        }
        if (inSingleQuote || inDoubleQuote || parenDepth != 0 || bracketDepth != 0) {
            return false;
        }
        return !DOLLAR_TAG_PATTERN.matcher(outsideSingleQuote.toString()).find();
    }

    private static final class PgCastStripResult {
        final String expr;
        final String outermostCastType;

        PgCastStripResult(String expr, String outermostCastType) {
            this.expr = expr;
            this.outermostCastType = outermostCastType;
        }
    }

    /**
     * Quote-aware, paren-balanced outer PG/GaussDB type-cast stripper.
     * Repeatedly unwraps balanced outer parentheses and trailing `::&lt;type&gt;` casts applied to the whole expression,
     * never truncating `::` inside single-quoted string literals or inner sub-expressions.
     */
    static String stripOuterPgTypeCasts(String expr) {
        return parseOuterPgTypeCasts(expr).expr;
    }

    private static PgCastStripResult parseOuterPgTypeCasts(String expr) {
        if (expr == null) {
            return new PgCastStripResult("", null);
        }
        String current = expr.trim();
        String outermostCast = null;
        int guard = 0;
        while (!current.isEmpty() && guard++ < 16) {
            boolean changed = false;
            while (current.startsWith("(") && current.endsWith(")") && isBalancedOuterParens(current)) {
                current = current.substring(1, current.length() - 1).trim();
                changed = true;
            }
            if (current.isEmpty()) {
                break;
            }
            int atomEnd = findLeadingPrimaryAtomEnd(current);
            if (atomEnd > 0 && atomEnd < current.length()) {
                int pos = skipWhitespace(current, atomEnd);
                if (pos + 1 < current.length() && current.charAt(pos) == ':' && current.charAt(pos + 1) == ':') {
                    String castChain = current.substring(pos + 2).trim();
                    String lastValidCast = validateAndExtractLastCastType(castChain);
                    if (lastValidCast != null) {
                        if (outermostCast == null) {
                            outermostCast = lastValidCast;
                        }
                        current = current.substring(0, atomEnd).trim();
                        changed = true;
                    }
                }
            }
            if (!changed) {
                break;
            }
        }
        return new PgCastStripResult(current, outermostCast);
    }

    private static int findLeadingPrimaryAtomEnd(String s) {
        int len = s.length();
        if (len == 0) {
            return -1;
        }
        char first = s.charAt(0);
        // 1. Single-quoted string literal (handles '' escapes)
        if (first == '\'') {
            int i = 1;
            while (i < len) {
                if (s.charAt(i) == '\'') {
                    if (i + 1 < len && s.charAt(i + 1) == '\'') {
                        i += 2;
                        continue;
                    }
                    return i + 1;
                }
                i++;
            }
            return -1;
        }
        // 2. Parenthesized sub-expression
        if (first == '(') {
            int close = findMatchingParen(s, 0);
            return close >= 0 ? close + 1 : -1;
        }
        // 3. Numeric literal (with optional unary + / -)
        if (isAsciiDigit(first) || (first == '.' && len > 1 && isAsciiDigit(s.charAt(1)))
                || first == '+' || first == '-') {
            int i = 0;
            if (first == '+' || first == '-') {
                i = skipWhitespace(s, 1);
                if (i >= len || (!isAsciiDigit(s.charAt(i))
                        && !(s.charAt(i) == '.' && i + 1 < len && isAsciiDigit(s.charAt(i + 1))))) {
                    return -1;
                }
            }
            boolean seenDot = false;
            while (i < len) {
                char ch = s.charAt(i);
                if (isAsciiDigit(ch)) {
                    i++;
                } else if (ch == '.' && !seenDot) {
                    seenDot = true;
                    i++;
                } else {
                    break;
                }
            }
            return i;
        }
        // 4. Identifier / qualified identifier / function call
        if (isIdentStart(first) || first == '"') {
            int i = consumeSqlIdentSegment(s, 0);
            if (i <= 0) {
                return -1;
            }
            while (i < len) {
                int dotPos = skipWhitespace(s, i);
                if (dotPos < len && s.charAt(dotPos) == '.') {
                    int nextStart = skipWhitespace(s, dotPos + 1);
                    int nextEnd = consumeSqlIdentSegment(s, nextStart);
                    if (nextEnd <= nextStart) {
                        return -1;
                    }
                    i = nextEnd;
                } else {
                    break;
                }
            }
            int parenPos = skipWhitespace(s, i);
            if (parenPos < len && s.charAt(parenPos) == '(') {
                int close = findMatchingParen(s, parenPos);
                if (close < 0) {
                    return -1;
                }
                return close + 1;
            }
            return i;
        }
        return -1;
    }

    private static int consumeSqlIdentSegment(String s, int start) {
        int len = s.length();
        if (start >= len) {
            return -1;
        }
        char ch = s.charAt(start);
        if (ch == '"') {
            int i = start + 1;
            while (i < len) {
                if (s.charAt(i) == '"') {
                    if (i + 1 < len && s.charAt(i + 1) == '"') {
                        i += 2;
                        continue;
                    }
                    return i + 1;
                }
                i++;
            }
            return -1;
        }
        if (!isIdentStart(ch)) {
            return -1;
        }
        int i = start + 1;
        while (i < len && isIdentPart(s.charAt(i))) {
            i++;
        }
        return i;
    }

    private static int findMatchingParen(String s, int openIdx) {
        int len = s.length();
        int depth = 0;
        boolean inSingle = false;
        boolean inDouble = false;
        for (int i = openIdx; i < len; i++) {
            char ch = s.charAt(i);
            if (inSingle) {
                if (ch == '\'') {
                    if (i + 1 < len && s.charAt(i + 1) == '\'') {
                        i++;
                    } else {
                        inSingle = false;
                    }
                }
                continue;
            }
            if (inDouble) {
                if (ch == '"') {
                    if (i + 1 < len && s.charAt(i + 1) == '"') {
                        i++;
                    } else {
                        inDouble = false;
                    }
                }
                continue;
            }
            if (ch == '\'') {
                inSingle = true;
            } else if (ch == '"') {
                inDouble = true;
            } else if (ch == '(') {
                depth++;
            } else if (ch == ')') {
                depth--;
                if (depth == 0) {
                    return i;
                }
            }
        }
        return -1;
    }

    private static String validateAndExtractLastCastType(String castChain) {
        if (castChain == null || castChain.isEmpty()) {
            return null;
        }
        List<String> segments = new ArrayList<String>(2);
        int len = castChain.length();
        int segStart = 0;
        int parenDepth = 0;
        boolean inDouble = false;
        for (int i = 0; i < len; i++) {
            char ch = castChain.charAt(i);
            if (inDouble) {
                if (ch == '"') {
                    if (i + 1 < len && castChain.charAt(i + 1) == '"') {
                        i++;
                    } else {
                        inDouble = false;
                    }
                }
                continue;
            }
            if (ch == '"') {
                inDouble = true;
            } else if (ch == '(') {
                parenDepth++;
            } else if (ch == ')') {
                parenDepth--;
                if (parenDepth < 0) {
                    return null;
                }
            } else if (ch == ':' && parenDepth == 0 && i + 1 < len && castChain.charAt(i + 1) == ':') {
                segments.add(castChain.substring(segStart, i).trim());
                i++;
                segStart = i + 1;
            }
        }
        if (inDouble || parenDepth != 0) {
            return null;
        }
        segments.add(castChain.substring(segStart).trim());
        String last = null;
        for (String seg : segments) {
            if (!isValidPgTypeName(seg)) {
                return null;
            }
            last = seg;
        }
        return last;
    }

    private static boolean isValidPgTypeName(String rawType) {
        if (rawType == null) {
            return false;
        }
        String t = rawType.trim();
        if (t.isEmpty()) {
            return false;
        }
        // Strip trailing PG array dimensions: [], [][], etc.
        while (t.endsWith("]")) {
            int openBracket = t.lastIndexOf('[');
            if (openBracket < 0) {
                return false;
            }
            String inside = t.substring(openBracket + 1, t.length() - 1).trim();
            if (!inside.isEmpty()) {
                return false;
            }
            t = t.substring(0, openBracket).trim();
        }
        if (t.isEmpty()) {
            return false;
        }
        if (PG_MULTIWORD_TYPE_PATTERN.matcher(t).matches()) {
            return true;
        }
        if (!PG_SINGLE_TYPE_PATTERN.matcher(t).matches()) {
            return false;
        }
        String upper = t.toUpperCase();
        return !("AND".equals(upper) || "OR".equals(upper) || "NOT".equals(upper)
                || "THEN".equals(upper) || "ELSE".equals(upper) || "END".equals(upper)
                || "FROM".equals(upper) || "WHERE".equals(upper) || "SELECT".equals(upper)
                || "UNION".equals(upper));
    }

    private static boolean isPgDateCast(String castUpper) {
        String base = stripSchemaPrefix(castUpper);
        return "DATE".equals(base);
    }

    private static boolean isPgTimestampTzCast(String castUpper) {
        String base = stripSchemaPrefix(castUpper);
        return "TIMESTAMPTZ".equals(base)
                || base.startsWith("TIMESTAMPTZ(")
                || (base.startsWith("TIMESTAMP") && base.endsWith("WITH TIME ZONE"));
    }

    private static boolean isPgTimestampCast(String castUpper) {
        String base = stripSchemaPrefix(castUpper);
        if (isPgTimestampTzCast(castUpper)) {
            return false;
        }
        return "TIMESTAMP".equals(base)
                || (base.startsWith("TIMESTAMP(") && base.endsWith(")"))
                || (base.startsWith("TIMESTAMP") && base.endsWith("WITHOUT TIME ZONE"));
    }

    private static boolean isPgTimeTzCast(String castUpper) {
        String base = stripSchemaPrefix(castUpper);
        return "TIMETZ".equals(base)
                || base.startsWith("TIMETZ(")
                || (base.startsWith("TIME") && !base.startsWith("TIMESTAMP") && base.endsWith("WITH TIME ZONE"));
    }

    private static boolean isPgTimeCast(String castUpper) {
        if (isPgTimeTzCast(castUpper)) {
            return false;
        }
        String base = stripSchemaPrefix(castUpper);
        return "TIME".equals(base)
                || (base.startsWith("TIME(") && base.endsWith(")"))
                || (base.startsWith("TIME") && !base.startsWith("TIMESTAMP") && base.endsWith("WITHOUT TIME ZONE"));
    }

    private static boolean isPgNumericCast(String castUpper) {
        String base = stripSchemaPrefix(castUpper);
        int paren = base.indexOf('(');
        if (paren >= 0) {
            base = base.substring(0, paren).trim();
        }
        return "INT".equals(base) || "INT2".equals(base) || "INT4".equals(base) || "INT8".equals(base)
                || "SMALLINT".equals(base) || "INTEGER".equals(base) || "BIGINT".equals(base)
                || "NUMERIC".equals(base) || "DECIMAL".equals(base) || "DEC".equals(base) || "NUMBER".equals(base)
                || "REAL".equals(base) || "FLOAT4".equals(base) || "FLOAT8".equals(base)
                || "DOUBLE PRECISION".equals(base);
    }

    private static String stripSchemaPrefix(String typeUpper) {
        int dot = typeUpper.lastIndexOf('.');
        String s = dot >= 0 ? typeUpper.substring(dot + 1).trim() : typeUpper.trim();
        if (s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"")) {
            s = s.substring(1, s.length() - 1).trim();
        }
        return s;
    }

    private static int skipWhitespace(String s, int idx) {
        int len = s.length();
        while (idx < len && Character.isWhitespace(s.charAt(idx))) {
            idx++;
        }
        return idx;
    }

    private static boolean isAsciiDigit(char ch) {
        return ch >= '0' && ch <= '9';
    }

    private static boolean isIdentStart(char ch) {
        return (ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z') || ch == '_';
    }

    private static boolean isIdentPart(char ch) {
        return isIdentStart(ch) || isAsciiDigit(ch) || ch == '$' || ch == '#';
    }

    private static boolean isPgLike(String dbType) {
        if (dbType == null || dbType.trim().isEmpty()) {
            return false;
        }
        String u = normalizeDbType(dbType);
        return "OPENGAUSS".equals(u) || "POSTGRESQL".equals(u);
    }

    private static boolean isFixedCharNativeType(String nt) {
        if (nt == null || nt.isEmpty() || nt.indexOf('[') >= 0) {
            return false;
        }
        String base = nt;
        int paren = nt.indexOf('(');
        if (paren >= 0) {
            if (!nt.endsWith(")")) {
                return false;
            }
            base = nt.substring(0, paren).trim();
        }
        return "BPCHAR".equals(base) || "CHAR".equals(base) || "CHARACTER".equals(base);
    }

    private static int extractLengthFromNativeType(String nt) {
        if (nt == null || nt.isEmpty()) {
            return 0;
        }
        Matcher m = NATIVE_TYPE_LEN_PATTERN.matcher(nt);
        if (m.find()) {
            try {
                return Integer.parseInt(m.group(1));
            } catch (NumberFormatException ignored) {
                return 0;
            }
        }
        return 0;
    }

    private static boolean isBalancedOuterParens(String s) {
        if (s.length() < 2 || s.charAt(0) != '(' || s.charAt(s.length() - 1) != ')') {
            return false;
        }
        int depth = 0;
        boolean inQuote = false;
        boolean inDouble = false;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (inQuote) {
                if (ch == '\'') {
                    if (i + 1 < s.length() && s.charAt(i + 1) == '\'') {
                        i++;
                    } else {
                        inQuote = false;
                    }
                }
                continue;
            }
            if (inDouble) {
                if (ch == '"') {
                    if (i + 1 < s.length() && s.charAt(i + 1) == '"') {
                        i++;
                    } else {
                        inDouble = false;
                    }
                }
                continue;
            }
            if (ch == '\'') {
                inQuote = true;
            } else if (ch == '"') {
                inDouble = true;
            } else if (ch == '(') {
                depth++;
            } else if (ch == ')') {
                depth--;
                if (depth == 0 && i < s.length() - 1) {
                    return false;
                }
                if (depth < 0) {
                    return false;
                }
            }
        }
        return depth == 0 && !inQuote && !inDouble;
    }

    /**
     * Backward-compatible 4-parameter overload (srcDbType unknown / heterogeneous safe mode).
     */
    static String mapColumnType(ColumnMeta c, String tgtDbType, double varcharScale, boolean isKeyOrIndexed) {
        return mapColumnType(c, null, tgtDbType, varcharScale, isKeyOrIndexed);
    }

    static String mapColumnType(ColumnMeta c, String srcDbType, String tgtDbType, double varcharScale, boolean isKeyOrIndexed) {
        String nt = c.getNativeType() != null ? c.getNativeType().toUpperCase().trim() : "";
        CanonicalType ct = c.getCanonicalType();
        String uDb = normalizeDbType(tgtDbType);
        boolean isDm = "DM8".equals(uDb);
        boolean isOracle = "ORACLE".equals(uDb);
        boolean isPgLike = "OPENGAUSS".equals(uDb) || "POSTGRESQL".equals(uDb);
        boolean isMysql = "MYSQL".equals(uDb);

        boolean isFloatDouble = ct == CanonicalType.FLOAT || ct == CanonicalType.DOUBLE
                || "BINARY_FLOAT".equals(nt) || "BINARY_DOUBLE".equals(nt);
        if (!isFloatDouble && (ct == CanonicalType.BLOB || ct == CanonicalType.BYTES
                || nt.contains("BLOB") || nt.contains("RAW") || nt.contains("IMAGE")
                || nt.contains("BYTEA") || nt.contains("VARBINARY")
                || "BINARY".equals(nt) || nt.startsWith("BINARY("))) {
            if (isDm || isOracle) {
                return "BLOB";
            }
            if (isMysql) {
                if ((nt.contains("VARBINARY") || nt.contains("RAW")
                        || "BINARY".equals(nt) || nt.startsWith("BINARY("))
                        && ct != CanonicalType.BLOB) {
                    int binLen = c.getLength() > 0 ? c.getLength() : 255;
                    if (binLen <= 4000) {
                        return "VARBINARY(" + binLen + ")";
                    }
                }
                return "LONGBLOB";
            }
            return "BYTEA";
        }
        // Structured JSON / JSONB types (avoid truncating to VARCHAR(255))
        if ("JSONB".equals(nt) || "JSON".equals(nt)) {
            if (isPgLike) {
                return "JSONB".equals(nt) ? "JSONB" : "JSON";
            }
            if (isMysql) {
                return "JSON";
            }
            return (isDm || isOracle) ? "CLOB" : "TEXT";
        }
        // UUID type
        if ("UUID".equals(nt)) {
            if (isPgLike) {
                return "UUID";
            }
            return (isDm || isOracle) ? "VARCHAR2(36)" : "VARCHAR(36)";
        }
        if (ct == CanonicalType.TEXT || nt.contains("CLOB") || nt.equals("LONG") || nt.equals("TEXT") || nt.contains("NCLOB")) {
            if (isDm || isOracle) {
                return "CLOB";
            }
            if (isMysql) {
                return "LONGTEXT";
            }
            return "TEXT";
        }
        if (ct == CanonicalType.BOOLEAN || nt.equals("BIT") || nt.equals("BOOLEAN") || nt.equals("BOOL")) {
            if (isDm) {
                return "BIT";
            }
            if (isOracle) {
                return "NUMBER(1)";
            }
            if (isMysql) {
                return "TINYINT(1)";
            }
            return "BOOLEAN";
        }
        // Small / tiny integer types (map cleanly instead of falling through to NUMBER / VARCHAR)
        if (ct == CanonicalType.TINYINT || nt.equals("TINYINT") || nt.startsWith("TINYINT(")) {
            if (isOracle) {
                return "NUMBER(3)";
            }
            if (isPgLike) {
                return "SMALLINT";
            }
            return "TINYINT";
        }
        if (ct == CanonicalType.SMALLINT || nt.equals("SMALLINT") || nt.startsWith("SMALLINT(") || nt.equals("INT2")) {
            if (isOracle) {
                return "NUMBER(5)";
            }
            return "SMALLINT";
        }
        // INTERVAL YEAR TO MONTH / INTERVAL DAY TO SECOND (both DM8, Oracle and openGauss support standard syntax)
        if (nt.startsWith("INTERVAL ")) {
            if (isMysql) {
                return "VARCHAR(64)";
            }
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
            if (isMysql) {
                return "DATETIME" + prec;
            }
            return "TIMESTAMP" + prec + " WITH TIME ZONE";
        }
        if (ct == CanonicalType.TIMESTAMP || ct == CanonicalType.DATE || nt.equals("DATE") || nt.startsWith("TIMESTAMP") || nt.equals("DATETIME")) {
            if (isOracle) {
                return (ct == CanonicalType.DATE || "DATE".equals(nt)) ? "DATE" : "TIMESTAMP";
            }
            if (isMysql) {
                return (ct == CanonicalType.DATE || "DATE".equals(nt)) ? "DATE" : "DATETIME";
            }
            return "TIMESTAMP";
        }
        if (ct == CanonicalType.TIME || nt.equals("TIME")) {
            return isOracle ? "VARCHAR2(16)" : "TIME";
        }
        // Floating-point types (BINARY_FLOAT / BINARY_DOUBLE / FLOAT / DOUBLE / REAL)
        if (ct == CanonicalType.FLOAT || nt.equals("BINARY_FLOAT") || nt.equals("FLOAT4") || nt.equals("REAL")) {
            if (isOracle) {
                return "BINARY_FLOAT";
            }
            if (isMysql) {
                return "FLOAT";
            }
            return "REAL";
        }
        if (ct == CanonicalType.DOUBLE || nt.equals("BINARY_DOUBLE") || nt.equals("FLOAT8")
                || nt.startsWith("DOUBLE") || nt.startsWith("FLOAT")) {
            if (isOracle) {
                return "BINARY_DOUBLE";
            }
            if (isMysql) {
                return "DOUBLE";
            }
            return "DOUBLE PRECISION";
        }
        // Exact numeric & integer types
        if (ct == CanonicalType.INT || ct == CanonicalType.BIGINT || ct == CanonicalType.DECIMAL
                || nt.startsWith("NUMBER") || nt.startsWith("DEC") || nt.startsWith("NUMERIC") || nt.contains("INT")) {
            int p = c.getPrecision();
            int s = c.getScale();
            String decType = (isDm || isOracle) ? "NUMBER" : (isMysql ? "DECIMAL" : "NUMERIC");
            if (s < 0) {
                // Negative scale (e.g. Oracle NUMBER(10, -2)) is unsupported in PG/openGauss and strict DM8
                return isMysql ? "DECIMAL(38,0)" : decType;
            }
            // Native / canonical integer types (s == 0): never downgrade H2 BIGINT (precision=64 bit width) or INT (precision=32) to NUMERIC(38,0)
            boolean isNativeBigInt = "BIGINT".equals(nt) || "INT8".equals(nt) || nt.startsWith("BIGINT(");
            boolean isNativeInt = "INT".equals(nt) || "INTEGER".equals(nt) || "INT4".equals(nt)
                    || nt.startsWith("INT(") || nt.startsWith("INTEGER(");
            if (s == 0) {
                if (isNativeBigInt || ct == CanonicalType.BIGINT) {
                    return isOracle ? "NUMBER(19)" : "BIGINT";
                }
                if (isNativeInt || ct == CanonicalType.INT) {
                    return isOracle ? "NUMBER(10)" : "INTEGER";
                }
            }
            if (p > 0) {
                if (s > 0) {
                    int safeP = Math.min(Math.max(p, s), 38);
                    int safeS = Math.min(s, safeP);
                    return decType + "(" + safeP + "," + safeS + ")";
                }
                return decType + "(" + Math.min(p, 38) + ",0)";
            }
            if (s > 0) {
                // Oracle NUMBER(*, s) where precision is null/0 but scale > 0
                return decType + "(38," + Math.min(s, 38) + ")";
            }
            return isMysql ? "DECIMAL(38,8)" : decType;
        }

        // String / VARCHAR / CHAR
        // Homogeneous PG / openGauss / GaussDB fixed-length character fidelity (BPCHAR / CHAR / CHARACTER -> CHAR(n) / BPCHAR)
        if (isPgLike(srcDbType) && isPgLike(tgtDbType) && isFixedCharNativeType(nt)) {
            int rawLen = c.getCharLength() > 0 ? c.getCharLength() : c.getLength();
            if (rawLen <= 0) {
                rawLen = extractLengthFromNativeType(nt);
            }
            if (rawLen > 0 && rawLen < Integer.MAX_VALUE) {
                return "CHAR(" + rawLen + ")";
            }
            return "BPCHAR";
        }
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
        } else if (isOracle) {
            // Oracle VARCHAR2 max 4000 bytes (standard mode)
            double effScale = charSemantic ? Math.max(varcharScale, 2.0) : varcharScale;
            int scaled = (int) Math.ceil(baseLen * effScale);
            boolean overflow = scaled > 4000 || (charSemantic && baseLen * 3 > 4000 && baseLen > 1333);
            if (overflow) {
                return isKeyOrIndexed ? "VARCHAR2(4000)" : "CLOB";
            }
            return "VARCHAR2(" + Math.max(1, scaled) + ")";
        } else if (isMysql) {
            int scaled = (int) Math.ceil(baseLen * varcharScale);
            if (scaled > 4000) {
                return isKeyOrIndexed ? "VARCHAR(768)" : "TEXT";
            }
            return "VARCHAR(" + Math.max(1, scaled) + ")";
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
        String normDb = normalizeDbType(tgtDbType);
        // H2 与 MySQL 不支持标准 COMMENT ON TABLE/COLUMN（MySQL 注释已内联于 CREATE TABLE）
        if ("H2".equals(normDb) || "MYSQL".equals(normDb)) {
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
        String normDb = normalizeDbType(tgtDbType);
        boolean qualifyIdxWithSchema = ("DM8".equals(normDb) || "ORACLE".equals(normDb))
                && targetSchema != null && !targetSchema.trim().isEmpty();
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
            String qualifiedIdx = qualifyIdxWithSchema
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
        return escapeSqlStatic(s);
    }

    private static String escapeSqlStatic(String s) {
        return s.replace("'", "''");
    }

    private String stripSingleTrailingSemicolon(String sql) {
        if (sql == null) {
            return "";
        }
        String s = sql.trim();
        if (s.endsWith(";")) {
            return s.substring(0, s.length() - 1).trim();
        }
        // Handle optional trailing comment after a single trailing semicolon (e.g. "CREATE TABLE t (id INT); -- ok")
        int lastSemi = findLastSemicolonOutsideQuotesAndComments(s);
        if (lastSemi >= 0) {
            String after = s.substring(lastSemi + 1).trim();
            if (after.startsWith("--") || (after.startsWith("/*") && after.endsWith("*/"))) {
                return s.substring(0, lastSemi).trim();
            }
        }
        return s;
    }

    private static int findLastSemicolonOutsideQuotesAndComments(String sql) {
        int lastSemi = -1;
        int len = sql.length();
        boolean inSingleQuote = false;
        int i = 0;
        while (i < len) {
            char c = sql.charAt(i);
            if (inSingleQuote) {
                if (c == '\'') {
                    if (i + 1 < len && sql.charAt(i + 1) == '\'') {
                        i += 2;
                        continue;
                    }
                    inSingleQuote = false;
                }
                i++;
                continue;
            }
            if (c == '\'') {
                inSingleQuote = true;
                i++;
                continue;
            }
            if (c == '-' && i + 1 < len && sql.charAt(i + 1) == '-') {
                i += 2;
                while (i < len && sql.charAt(i) != '\n' && sql.charAt(i) != '\r') {
                    i++;
                }
                continue;
            }
            if (c == '/' && i + 1 < len && sql.charAt(i + 1) == '*') {
                int close = sql.indexOf("*/", i + 2);
                if (close < 0) {
                    break;
                }
                i = close + 2;
                continue;
            }
            if (c == ';') {
                lastSemi = i;
            }
            i++;
        }
        return lastSemi;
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
