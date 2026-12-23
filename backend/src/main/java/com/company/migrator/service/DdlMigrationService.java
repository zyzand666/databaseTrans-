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
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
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
    private static final BigDecimal SEQ_SAFE_MIN = BigDecimal.valueOf(-9223372036854775807L);
    private static final BigDecimal SEQ_CACHE_MAX = BigDecimal.valueOf(Integer.MAX_VALUE);
    private static final int PG_UNBOUNDED_VARCHAR_SENTINEL = 10485760;
    private static final Pattern NUMBER_LITERAL_PATTERN = Pattern.compile(
            "^[+-]?\\s*(?:\\d+(?:\\.\\d*)?|\\.\\d+)(?:[eE][+-]?\\d+)?$");
    private static final Pattern STRING_LITERAL_PATTERN = Pattern.compile("^'(?:[^']|'')*'$");
    private static final Pattern NATIONAL_STRING_LITERAL_PATTERN = Pattern.compile("^[nN]('(?:[^']|'')*')$");
    private static final Pattern BIT_LITERAL_PATTERN = Pattern.compile("^[bB]'([01]+)'$");
    private static final Pattern ANSI_TYPED_LITERAL_PATTERN = Pattern.compile(
            "^(DATE|TIMESTAMP|TIME)\\s+('(?:[^']|'')*')$", Pattern.CASE_INSENSITIVE);
    private static final Pattern ORACLE_NEXTVAL_PATTERN = Pattern.compile(
            "^(?:(?:\"([^\"]+)\"|([A-Za-z0-9_$#]+))\\s*\\.\\s*)?(?:\"([^\"]+)\"|([A-Za-z0-9_$#]+))\\s*\\.\\s*NEXTVAL$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern H2_NEXT_VALUE_PATTERN = Pattern.compile(
            "^NEXT\\s+VALUE\\s+FOR\\s+(?:(?:\"([^\"]+)\"|([A-Za-z0-9_$#]+))\\s*\\.\\s*)?(?:\"([^\"]+)\"|([A-Za-z0-9_$#]+))$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern PG_NEXTVAL_CALL_PATTERN = Pattern.compile(
            "^(?:(?:pg_catalog|\"pg_catalog\")\\s*\\.\\s*)?nextval\\s*\\((.*)\\)$",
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
            "^\\d{4}-\\d{2}-\\d{2}[ T]\\d{2}:\\d{2}:\\d{2}(?:\\.\\d+)?(?:\\s*(?:[Zz]|[+-]\\d{2}(?::?\\d{2})?))$");
    private static final Pattern ISO_TIME_LITERAL_PATTERN = Pattern.compile("^\\d{2}:\\d{2}:\\d{2}(?:\\.\\d+)?$");
    private static final Pattern DOLLAR_TAG_PATTERN = Pattern.compile(
            "\\$[A-Za-z_\\u0080-\\uffff][A-Za-z0-9_\\u0080-\\uffff]*\\$");
    private static final Pattern NATIVE_TYPE_LEN_PATTERN = Pattern.compile("\\(\\s*(\\d+)(?:\\s+(?:CHAR|BYTE))?\\s*\\)", Pattern.CASE_INSENSITIVE);
    private static final Pattern TS_FRAC_PRECISION_PATTERN = Pattern.compile("\\(\\s*(\\d+)\\s*\\)");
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
    private static final Pattern FORBIDDEN_CTAS_PATTERN = Pattern.compile(
            "\\bAS\\s*(?:\\(\\s*)?(?:SELECT|WITH|VALUES|TABLE)\\b");
    private static final Pattern FORBIDDEN_ALTER_ACTION_PATTERN = Pattern.compile(
            "\\b(?:DROP|RENAME|TRUNCATE|DISABLE|ENABLE|EXCHANGE|SPLIT|MERGE|ATTACH|DETACH|DELETE|UPDATE|INSERT)\\b");
    private static final Set<String> PORTABLE_PG_FUNCTIONS = new HashSet<String>(java.util.Arrays.asList(
            "BTRIM", "LTRIM", "RTRIM", "TRIM", "LOWER", "UPPER", "COALESCE", "NULLIF",
            "CONCAT", "CONCAT_WS", "MD5", "SUBSTR", "SUBSTRING", "REPLACE", "LENGTH",
            "CHAR_LENGTH", "CHARACTER_LENGTH", "LPAD", "RPAD", "LEFT", "RIGHT",
            "TO_CHAR", "TO_NUMBER", "TO_DATE", "TO_TIMESTAMP", "NOW", "CURRENT_TIMESTAMP",
            "CURRENT_DATE", "CURRENT_TIME", "LOCALTIMESTAMP", "LOCALTIME", "EXTRACT",
            "DATE_TRUNC", "ABS", "ROUND", "FLOOR", "CEIL", "CEILING", "CAST", "ARRAY",
            "CLOCK_TIMESTAMP", "STATEMENT_TIMESTAMP", "TRANSACTION_TIMESTAMP"
    ));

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

    private boolean canUseSharedIoExecutor() {
        if (sharedIoExecutor == null) {
            return false;
        }
        String threadName = Thread.currentThread().getName();
        return threadName == null || !threadName.startsWith("cp-io-");
    }

    public List<DdlTablePreview> preview(Long projectId, DdlPreviewReq req) {
        if (req == null || req.getSourceTables() == null || req.getSourceTables().isEmpty()) {
            throw new BizException(ErrorCode.INVALID_PARAM, "请至少选择一张源表进行 DDL 预览");
        }
        Map<String, String> dedupTables = new LinkedHashMap<String, String>();
        for (String srcTable : req.getSourceTables()) {
            if (srcTable != null && !srcTable.trim().isEmpty()) {
                String trimmed = srcTable.trim();
                String key = trimmed.toUpperCase();
                if (!dedupTables.containsKey(key)) {
                    dedupTables.put(key, trimmed);
                }
            }
        }
        if (dedupTables.isEmpty()) {
            throw new BizException(ErrorCode.INVALID_PARAM, "请至少选择一张有效的源表进行 DDL 预览");
        }
        List<String> cleanTables = new ArrayList<String>(dedupTables.values());

        String prefix = req.getTargetTablePrefix() != null ? req.getTargetTablePrefix().trim() : "";
        if (!prefix.isEmpty()) {
            validateSafeDdlIdentifier(prefix, "targetTablePrefix");
        }

        MigProject project = projectService.getById(projectId);
        MigDatasource srcDs = datasourceService.getEntityRaw(project.getSourceDsId());
        MigDatasource tgtDs = datasourceService.getEntityRaw(project.getTargetDsId());
        DbDialect srcDialect = dialectRegistry.get(srcDs.getDbType());
        DbDialect tgtDialect = dialectRegistry.get(tgtDs.getDbType());
        SqlQuoter tgtQuoter = tgtDialect.sqlQuoter();

        double varcharScale = req.getVarcharScale() != null && req.getVarcharScale() >= 1.0 && req.getVarcharScale() <= 4.0
                ? req.getVarcharScale() : 1.5;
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

        // Nested-executor deadlock guard:
        // - If already running on controlPlaneIoExecutor ("cp-io-*"), run sequentially on current thread.
        // - Otherwise run inspectTablesBatch on calling thread while submitting the two leaf queries in parallel.
        boolean onSharedPool = Thread.currentThread().getName() != null
                && Thread.currentThread().getName().startsWith("cp-io-");
        if (onSharedPool) {
            long t0 = System.currentTimeMillis();
            try {
                List<TableSummary> existing = metadataService.listTables(tgtDsId, targetSchema, forceRefresh);
                for (TableSummary ts : existing) {
                    if (ts.getTableName() != null) {
                        existingTargetTables.add(ts.getTableName().trim().toLowerCase());
                    }
                }
            } catch (Exception e) {
                log.warn("加载目标表列表用于存在性检查失败: {}", e.getMessage());
            } finally {
                targetListMs[0] = System.currentTimeMillis() - t0;
            }
            long t1 = System.currentTimeMillis();
            try {
                tableMetaMap = metadataService.inspectTablesBatch(srcDsId, sourceSchema, cleanTables, forceRefresh);
            } finally {
                tableMetaMs[0] = System.currentTimeMillis() - t1;
            }
            long t2 = System.currentTimeMillis();
            try {
                rawIndexesByTableUpper = metadataService.inspectSecondaryIndexesBatch(srcDsId, sourceSchema, cleanTables, forceRefresh);
            } finally {
                indexMetaMs[0] = System.currentTimeMillis() - t2;
            }
        } else {
            boolean ownExec = (sharedIoExecutor == null);
            ExecutorService exec = ownExec ? Executors.newFixedThreadPool(2) : sharedIoExecutor;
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

                long tMeta0 = System.currentTimeMillis();
                try {
                    tableMetaMap = metadataService.inspectTablesBatch(srcDsId, sourceSchema, cleanTables, forceRefresh);
                } finally {
                    tableMetaMs[0] = System.currentTimeMillis() - tMeta0;
                }

                existingTargetTables = fTargetTables.get();
                rawIndexesByTableUpper = fIndexes.get();
            } catch (BizException be) {
                throw be;
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new BizException(ErrorCode.ENGINE_ERR, "生成结构迁移 DDL 被中断: " + ie.getMessage(), ie);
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
            List<String> pkOrderedLower = new ArrayList<String>();
            Set<String> pkLower = new LinkedHashSet<String>();
            if (meta.getPrimaryKeys() != null) {
                for (String p : meta.getPrimaryKeys()) {
                    if (p != null && !p.trim().isEmpty()) {
                        String lp = p.toLowerCase();
                        pkOrderedLower.add(lp);
                        pkLower.add(lp);
                    }
                }
            }
            List<MetadataService.SecondaryIndexMeta> rawIdxList = rawIndexesByTableUpper.get(cleanSrc.toUpperCase());
            List<MetadataService.SecondaryIndexMeta> indexes = rawIdxList != null
                    ? filterOutPkIndexes(rawIdxList, pkOrderedLower)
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
                indexDdls = buildIndexDdls(targetSchema, tgtTable, prefix, indexes, srcDbType, tgtDbType, tgtQuoter, casePolicy);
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
        if (canUseSharedIoExecutor()) {
            Future<List<MetadataService.SequenceObjectMeta>> fTgt = sharedIoExecutor.submit(() -> {
                try {
                    return metadataService.listSequences(tgtDsId, tgtSchema, forceRefresh);
                } catch (Exception e) {
                    log.debug("Failed to inspect target sequences for existence check: {}", e.getMessage());
                    return Collections.<MetadataService.SequenceObjectMeta>emptyList();
                }
            });
            try {
                srcSeqs = metadataService.listSequences(srcDsId, srcSchema, forceRefresh);
                for (MetadataService.SequenceObjectMeta sm : fTgt.get()) {
                    if (sm.getSequenceName() != null) {
                        tgtSeqLower.add(sm.getSequenceName().trim().toLowerCase());
                    }
                }
            } catch (BizException be) {
                throw be;
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new BizException(ErrorCode.ENGINE_ERR, "加载源库序列清单被中断: " + ie.getMessage(), ie);
            } catch (Exception e) {
                Throwable cause = e instanceof ExecutionException && e.getCause() != null ? e.getCause() : e;
                if (cause instanceof BizException) {
                    throw (BizException) cause;
                }
                throw new BizException(ErrorCode.ENGINE_ERR, "加载源库序列清单失败: " + cause.getMessage(), cause);
            }
        } else {
            try {
                srcSeqs = metadataService.listSequences(srcDsId, srcSchema, forceRefresh);
                try {
                    for (MetadataService.SequenceObjectMeta sm : metadataService.listSequences(tgtDsId, tgtSchema, forceRefresh)) {
                        if (sm.getSequenceName() != null) {
                            tgtSeqLower.add(sm.getSequenceName().trim().toLowerCase());
                        }
                    }
                } catch (Exception e) {
                    log.debug("Failed to inspect target sequences for existence check: {}", e.getMessage());
                }
            } catch (BizException be) {
                throw be;
            } catch (Exception e) {
                throw new BizException(ErrorCode.ENGINE_ERR, "加载源库序列清单失败: " + e.getMessage(), e);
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
        if ("MYSQL".equals(tgtDbType)) {
            throw new BizException(ErrorCode.INVALID_PARAM, "目标库 MySQL 不支持 SEQUENCE（序列）对象，无法生成 CREATE SEQUENCE DDL，请改用 AUTO_INCREMENT 自增列");
        }
        String prefix = req != null && req.getTargetTablePrefix() != null ? req.getTargetTablePrefix().trim() : "";
        if (!prefix.isEmpty()) {
            validateSafeDdlIdentifier(prefix, "targetTablePrefix");
        }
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
        if (canUseSharedIoExecutor()) {
            Future<List<MetadataService.SequenceObjectMeta>> fTgt = sharedIoExecutor.submit(() -> {
                try {
                    return metadataService.listSequences(tgtDsId, tgtSchema, forceRefresh);
                } catch (Exception e) {
                    return Collections.<MetadataService.SequenceObjectMeta>emptyList();
                }
            });
            try {
                srcSeqs = metadataService.listSequences(srcDsId, srcSchema, forceRefresh);
                for (MetadataService.SequenceObjectMeta sm : fTgt.get()) {
                    if (sm.getSequenceName() != null) {
                        existingTgtSeqs.add(sm.getSequenceName().trim().toLowerCase());
                    }
                }
            } catch (BizException be) {
                throw be;
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new BizException(ErrorCode.ENGINE_ERR, "生成序列迁移 DDL 被中断: " + ie.getMessage(), ie);
            } catch (Exception e) {
                Throwable cause = e instanceof ExecutionException && e.getCause() != null ? e.getCause() : e;
                if (cause instanceof BizException) {
                    throw (BizException) cause;
                }
                throw new BizException(ErrorCode.ENGINE_ERR, "生成序列迁移 DDL 失败: " + cause.getMessage(), cause);
            }
        } else {
            try {
                srcSeqs = metadataService.listSequences(srcDsId, srcSchema, forceRefresh);
                try {
                    for (MetadataService.SequenceObjectMeta sm : metadataService.listSequences(tgtDsId, tgtSchema, forceRefresh)) {
                        if (sm.getSequenceName() != null) {
                            existingTgtSeqs.add(sm.getSequenceName().trim().toLowerCase());
                        }
                    }
                } catch (Exception ignored) {
                }
            } catch (BizException be) {
                throw be;
            } catch (Exception e) {
                throw new BizException(ErrorCode.ENGINE_ERR, "生成序列迁移 DDL 失败: " + e.getMessage(), e);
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
            p.setCacheSize(clampSequenceCacheSize(sm.getCacheSize()));
            p.setCycle(sm.isCycle());
            p.setCreateSequenceDdl(ddl);
            previews.add(p);
        }
        return previews;
    }

    private static long clampSequenceCacheSize(BigDecimal rawCache) {
        if (rawCache == null || rawCache.compareTo(BigDecimal.ZERO) <= 0) {
            return 0L;
        }
        if (rawCache.compareTo(SEQ_CACHE_MAX) > 0) {
            return Integer.MAX_VALUE;
        }
        return rawCache.longValue();
    }

    static String buildCreateSequenceDdl(String qualifiedSeq, MetadataService.SequenceObjectMeta sm,
                                         String tgtDbType, long startOffset) {
        String normDb = normalizeDbType(tgtDbType);
        if ("MYSQL".equals(normDb)) {
            throw new BizException(ErrorCode.INVALID_PARAM, "目标库 MySQL 不支持 CREATE SEQUENCE 语句，请改用 AUTO_INCREMENT");
        }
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
        if (startVal.compareTo(SEQ_SAFE_MIN) < 0) {
            startVal = SEQ_SAFE_MIN;
        }
        if (minVal != null && !clampMin && startVal.compareTo(minVal) < 0) {
            startVal = minVal;
        }
        if (maxVal != null && !clampMax && startVal.compareTo(maxVal) > 0) {
            startVal = maxVal;
        }

        boolean emitNoMin = (minVal == null || clampMin);
        boolean emitNoMax = (maxVal == null || clampMax);

        // Guard NO MINVALUE / NO MAXVALUE conflicts with CYCLE and startVal bounds across Oracle/DM8/PG/H2:
        // - CYCLE requires explicit MAXVALUE (ascending) / MINVALUE (descending) on Oracle/DM8 (ORA-04015)
        // - Ascending NO MINVALUE defaults to 1 (fails if startVal < 1)
        // - Descending NO MAXVALUE defaults to -1 (fails if startVal > -1)
        BigDecimal effectiveMin = minVal;
        BigDecimal effectiveMax = maxVal;
        if (emitNoMin && ((sm.isCycle() && !ascending) || (ascending && startVal.compareTo(BigDecimal.ONE) < 0))) {
            emitNoMin = false;
            effectiveMin = SEQ_SAFE_MIN;
        }
        if (emitNoMax && ((sm.isCycle() && ascending) || (!ascending && startVal.compareTo(BigDecimal.valueOf(-1)) > 0))) {
            emitNoMax = false;
            effectiveMax = BIGINT_MAX;
        }

        StringBuilder sb = new StringBuilder();
        sb.append("CREATE SEQUENCE ").append(qualifiedSeq)
                .append(" INCREMENT BY ").append(inc.toBigInteger().toString())
                .append(" START WITH ").append(startVal.toBigInteger().toString());

        if (emitNoMin) {
            sb.append(isDm ? " NOMINVALUE" : " NO MINVALUE");
        } else {
            sb.append(" MINVALUE ").append(effectiveMin.toBigInteger().toString());
        }

        if (emitNoMax) {
            sb.append(isDm ? " NOMAXVALUE" : " NO MAXVALUE");
        } else {
            sb.append(" MAXVALUE ").append(effectiveMax.toBigInteger().toString());
        }

        long cache = clampSequenceCacheSize(sm.getCacheSize());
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

        // Fail-fast upfront validation: strict DDL whitelist, single-statement guard, non-empty SQLs, and DROP safety check
        if (dropIfExists && project.getTargetSchema() != null && !project.getTargetSchema().trim().isEmpty()) {
            validateSafeDdlIdentifier(project.getTargetSchema(), "targetSchema");
        }
        int totalValidSqls = 0;
        for (DdlExecuteItem item : items) {
            if (item == null) {
                throw new BizException(ErrorCode.INVALID_PARAM, "待执行的 DDL 项不能为空");
            }
            if (dropIfExists && item.getTargetTable() != null && !item.getTargetTable().trim().isEmpty()) {
                validateSafeDdlIdentifier(item.getTargetTable(), "targetTable");
            }
            int itemValidSqls = 0;
            String createTableTarget = null;
            String createSeqTarget = null;
            if (item.getSqls() != null) {
                for (String rawSql : item.getSqls()) {
                    if (rawSql == null || rawSql.trim().isEmpty()) {
                        continue;
                    }
                    String normalized = validateAndNormalizeDdlSql(rawSql);
                    itemValidSqls++;
                    totalValidSqls++;
                    if (normalized.startsWith("CREATE TABLE ")) {
                        String parsedTbl = extractCreateTargetName(rawSql, "TABLE");
                        if (createTableTarget == null) {
                            createTableTarget = parsedTbl;
                        }
                    } else if (normalized.startsWith("CREATE SEQUENCE ")) {
                        String parsedSeq = extractCreateTargetName(rawSql, "SEQUENCE");
                        if (createSeqTarget == null) {
                            createSeqTarget = parsedSeq;
                        }
                    }
                }
            }
            if (itemValidSqls == 0) {
                throw new BizException(ErrorCode.INVALID_PARAM,
                        "DDL 执行项 [" + safeTableLabel(item.getTargetTable(), item.getSourceTable()) + "] 不包含有效 SQL 语句");
            }
            if (dropIfExists) {
                if (createTableTarget != null && ("CREATE_TABLE".equals(ddlType) || "ALL".equals(ddlType))) {
                    verifyDropTargetMatchesSql(item.getTargetTable(), createTableTarget, "CREATE TABLE");
                }
                if (createSeqTarget != null && ("CREATE_SEQUENCE".equals(ddlType) || "ALL".equals(ddlType))) {
                    verifyDropTargetMatchesSql(item.getTargetTable(), createSeqTarget, "CREATE SEQUENCE");
                }
            }
        }
        if (totalValidSqls == 0) {
            throw new BizException(ErrorCode.INVALID_PARAM, "待执行的 DDL 语句列表不能为空");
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
                Throwable firstFatal = null;
                for (int i = 0; i < futures.size(); i++) {
                    Future<ItemExecOutcome> f = futures.get(i);
                    DdlExecuteItem item = batchItems.get(i);
                    try {
                        ItemExecOutcome outcome = f.get();
                        mergeOutcome(result, allHistories, outcome);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        if (firstFatal == null) {
                            firstFatal = ie;
                        }
                    } catch (ExecutionException ee) {
                        Throwable cause = ee.getCause() != null ? ee.getCause() : ee;
                        if (cause instanceof BizException) {
                            if (firstFatal == null) {
                                firstFatal = cause;
                            }
                        } else {
                            ItemExecOutcome failOutcome = buildWorkerFailureOutcome(projectId, item, ddlType, clientIp, cause);
                            mergeOutcome(result, allHistories, failOutcome);
                        }
                    }
                }
                if (firstFatal instanceof BizException) {
                    throw (BizException) firstFatal;
                }
                if (firstFatal != null) {
                    throw new BizException(ErrorCode.ENGINE_ERR,
                            "并发执行目标库 DDL 被中断: " + firstFatal.getMessage(), firstFatal);
                }
            } finally {
                pool.shutdownNow();
            }
        }
    }

    private ItemExecOutcome buildWorkerFailureOutcome(Long projectId, DdlExecuteItem item, String ddlType,
                                                      String clientIp, Throwable cause) {
        ItemExecOutcome outcome = new ItemExecOutcome();
        String srcTbl = safeTableLabel(item != null ? item.getSourceTable() : null, item != null ? item.getTargetTable() : null);
        String tgtTbl = safeTableLabel(item != null ? item.getTargetTable() : null, item != null ? item.getSourceTable() : null);
        String errMsg = cause != null ? cause.getMessage() : "并发执行失败";
        List<String> sqls = item != null && item.getSqls() != null ? item.getSqls() : Collections.<String>emptyList();
        boolean recorded = false;
        for (String rawSql : sqls) {
            if (rawSql == null || rawSql.trim().isEmpty()) continue;
            DdlExecEntry entry = new DdlExecEntry();
            entry.setSourceTable(srcTbl);
            entry.setTargetTable(tgtTbl);
            entry.setDdlType(ddlType);
            entry.setSql(rawSql.trim());
            entry.setStatus("FAILED");
            entry.setErrorMsg(errMsg);
            outcome.details.add(entry);

            MigDdlHistory hist = new MigDdlHistory();
            hist.setId(IdWorker.getId());
            hist.setProjectId(projectId);
            hist.setSourceTable(srcTbl);
            hist.setTargetTable(tgtTbl);
            hist.setDdlType(ddlType);
            hist.setDdlSql(truncate(rawSql.trim(), 2000));
            hist.setStatus("FAILED");
            hist.setErrorMsg(truncate(errMsg, 1000));
            hist.setClientIp(clientIp);
            hist.setExecutedAt(LocalDateTime.now());
            outcome.histories.add(hist);
            outcome.failed++;
            recorded = true;
        }
        if (!recorded) {
            outcome.failed++;
        }
        return outcome;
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

    private static String safeTableLabel(String primary, String fallback) {
        if (primary != null && !primary.trim().isEmpty()) {
            return primary.trim();
        }
        if (fallback != null && !fallback.trim().isEmpty()) {
            return fallback.trim();
        }
        return "(unknown)";
    }

    private static String stripOuterIdentQuotes(String raw) {
        if (raw == null) {
            return "";
        }
        String t = raw.trim();
        if (t.length() >= 2 && t.startsWith("\"") && t.endsWith("\"")) {
            return t.substring(1, t.length() - 1).replace("\"\"", "\"");
        }
        if (t.length() >= 2 && t.startsWith("`") && t.endsWith("`")) {
            return t.substring(1, t.length() - 1).replace("``", "`");
        }
        return t;
    }

    static void verifyDropTargetMatchesSql(String itemTargetTable, String parsedSqlTarget, String stmtKind) {
        if (itemTargetTable == null || itemTargetTable.trim().isEmpty()) {
            throw new BizException(ErrorCode.INVALID_PARAM,
                    "安全校验失败：开启 dropIfExists 时 targetTable 不能为空");
        }
        validateSafeDdlIdentifier(itemTargetTable, "targetTable");
        String normItem = stripOuterIdentQuotes(itemTargetTable);
        String normSql = stripOuterIdentQuotes(parsedSqlTarget);
        if (normSql.isEmpty() || !normItem.equalsIgnoreCase(normSql)) {
            throw new BizException(ErrorCode.INVALID_PARAM,
                    "安全校验失败：开启 dropIfExists 时 targetTable [" + normItem + "] 与 " + stmtKind
                            + " 目标对象 [" + normSql + "] 不一致，拒绝执行 DROP");
        }
    }

    /**
     * 从 CREATE TABLE / CREATE SEQUENCE 语句中安全解析目标对象名（不含 Schema，已去引号），
     * 用于在 dropIfExists=true 时与 item.targetTable 做一致性核对，防止错删无关表或序列。
     */
    static String extractCreateTargetName(String rawSql, String expectedKind) {
        if (rawSql == null || rawSql.trim().isEmpty()) {
            return null;
        }
        int len = rawSql.length();
        int[] pos = new int[]{0};
        String t1 = readNextSqlToken(rawSql, len, pos);
        if (!"CREATE".equalsIgnoreCase(t1)) {
            return null;
        }
        String t2 = readNextSqlToken(rawSql, len, pos);
        if (expectedKind == null || !expectedKind.equalsIgnoreCase(t2)) {
            return null;
        }
        String next = readNextSqlToken(rawSql, len, pos);
        if ("IF".equalsIgnoreCase(next)) {
            String notTok = readNextSqlToken(rawSql, len, pos);
            String existsTok = readNextSqlToken(rawSql, len, pos);
            if (!"NOT".equalsIgnoreCase(notTok) || !"EXISTS".equalsIgnoreCase(existsTok)) {
                return null;
            }
            next = readNextSqlToken(rawSql, len, pos);
        }
        if (next == null || next.isEmpty()) {
            return null;
        }
        int savedPos = pos[0];
        String dot = readNextSqlToken(rawSql, len, pos);
        if (".".equals(dot)) {
            String obj = readNextSqlToken(rawSql, len, pos);
            return obj != null ? stripOuterIdentQuotes(obj) : null;
        }
        pos[0] = savedPos;
        return stripOuterIdentQuotes(next);
    }

    private static String readNextSqlToken(String sql, int len, int[] pos) {
        int i = pos[0];
        while (i < len) {
            char c = sql.charAt(i);
            if (Character.isWhitespace(c)) {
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
                int depth = 1;
                i += 2;
                while (i < len && depth > 0) {
                    if (sql.charAt(i) == '/' && i + 1 < len && sql.charAt(i + 1) == '*') {
                        depth++;
                        i += 2;
                    } else if (sql.charAt(i) == '*' && i + 1 < len && sql.charAt(i + 1) == '/') {
                        depth--;
                        i += 2;
                    } else {
                        i++;
                    }
                }
                continue;
            }
            break;
        }
        if (i >= len) {
            pos[0] = i;
            return null;
        }
        char start = sql.charAt(i);
        if (start == '"') {
            int begin = i;
            i++;
            while (i < len) {
                if (sql.charAt(i) == '"') {
                    if (i + 1 < len && sql.charAt(i + 1) == '"') {
                        i += 2;
                        continue;
                    }
                    i++;
                    pos[0] = i;
                    return sql.substring(begin, i);
                }
                i++;
            }
            pos[0] = len;
            return null;
        }
        if (start == '`') {
            int begin = i;
            i++;
            while (i < len) {
                if (sql.charAt(i) == '`') {
                    if (i + 1 < len && sql.charAt(i + 1) == '`') {
                        i += 2;
                        continue;
                    }
                    i++;
                    pos[0] = i;
                    return sql.substring(begin, i);
                }
                i++;
            }
            pos[0] = len;
            return null;
        }
        if (start == '.') {
            pos[0] = i + 1;
            return ".";
        }
        int begin = i;
        while (i < len) {
            char c = sql.charAt(i);
            if (Character.isWhitespace(c) || c == '.' || c == '(' || c == ')' || c == ',' || c == ';'
                    || c == '"' || c == '`' || c == '\'' || c == '/' || c == '-') {
                if (c == '-' && i > begin && i + 1 < len && sql.charAt(i + 1) != '-') {
                    i++;
                    continue;
                }
                break;
            }
            i++;
        }
        if (i == begin) {
            pos[0] = i + 1;
            return sql.substring(begin, i + 1);
        }
        pos[0] = i;
        return sql.substring(begin, i);
    }

    /**
     * 状态机 SQL 词法扫描与白名单校验：
     * - 完整追踪单引号（含 '' 与 E'...' 转义及反斜杠引号二义性双模校验）、双引号标识符（""）、反引号标识符（``）
     * - 完整追踪行注释（--）与块注释（/* ... *\/），拦截条件注释（/*!）与嵌套块注释（/* /* *\/ *\/）
     * - 拦截引号外任意美元引号标签（$$ / $tag$）
     * - 仅允许末尾单个分号，严禁多语句走私
     * - 严格校验受控 DDL 白名单，同时拦截 CTAS (CREATE TABLE ... AS SELECT) 与破坏性 ALTER TABLE 动作
     */
    private enum BackslashQuoteMode {
        PG_ESCAPE_ONLY,
        ALL_BACKSLASH,
        STRICT_STANDARD
    }

    static String validateAndNormalizeDdlSql(String rawSql) {
        if (rawSql == null || rawSql.trim().isEmpty()) {
            throw new BizException(ErrorCode.INVALID_PARAM, "DDL 语句不能为空");
        }
        if (rawSql.indexOf('\0') >= 0) {
            throw new BizException(ErrorCode.INVALID_PARAM, "DDL 语句包含非法控制字符");
        }
        LexScanResult primary = scanDdlSql(rawSql, BackslashQuoteMode.PG_ESCAPE_ONLY, false);
        String normalized = validateScannedSkeleton(primary.skeleton);

        // Multi-dialect backslash-escape & MySQL #-comment parser-differential guards:
        // 1. If an odd-backslash quote (\') appeared inside a non-E'...' literal (before '' or closing with trailing tokens),
        //    re-verify under MySQL backslash-escape semantics (ALL_BACKSLASH).
        // 2. If an E'...' escape literal contained \', re-verify under strict standard SQL semantics (STRICT_STANDARD,
        //    Oracle/DM8/H2 where E'...' is NOT backslash-escaped) so E'a\'); DROP TABLE ... -- ' cannot smuggle statements.
        // 3. If '#' appeared outside quotes/comments, re-verify under MySQL '#' line-comment semantics so
        //    "# '\n; DROP TABLE ... -- '" is blocked while unquoted Oracle identifiers like COL#1 still pass.
        if (primary.needsAllBackslashCheck) {
            LexScanResult mysqlMode = scanDdlSql(rawSql, BackslashQuoteMode.ALL_BACKSLASH, false);
            validateScannedSkeleton(mysqlMode.skeleton);
        }
        if (primary.needsStrictStandardCheck) {
            LexScanResult stdMode = scanDdlSql(rawSql, BackslashQuoteMode.STRICT_STANDARD, false);
            validateScannedSkeleton(stdMode.skeleton);
        }
        if (primary.seenHashOutsideQuotes) {
            LexScanResult mysqlHashMode = scanDdlSql(rawSql, BackslashQuoteMode.ALL_BACKSLASH, true);
            validateScannedSkeleton(mysqlHashMode.skeleton);
        }
        return normalized;
    }

    private static final class LexScanResult {
        final String skeleton;
        final boolean needsAllBackslashCheck;
        final boolean needsStrictStandardCheck;
        final boolean seenHashOutsideQuotes;

        LexScanResult(String skeleton, boolean needsAllBackslashCheck,
                      boolean needsStrictStandardCheck, boolean seenHashOutsideQuotes) {
            this.skeleton = skeleton;
            this.needsAllBackslashCheck = needsAllBackslashCheck;
            this.needsStrictStandardCheck = needsStrictStandardCheck;
            this.seenHashOutsideQuotes = seenHashOutsideQuotes;
        }
    }

    private static LexScanResult scanDdlSql(String rawSql, BackslashQuoteMode mode, boolean hashLineComment) {
        int len = rawSql.length();
        StringBuilder stripped = new StringBuilder(len);
        boolean inSingleQuote = false;
        boolean currentStringEscapeMode = false;
        boolean inDoubleQuote = false;
        boolean inBacktick = false;
        boolean needsAllBackslashCheck = false;
        boolean needsStrictStandardCheck = false;
        boolean seenHashOutsideQuotes = false;
        int i = 0;

        while (i < len) {
            char c = rawSql.charAt(i);
            if (inSingleQuote) {
                if (currentStringEscapeMode && c == '\\') {
                    if (i + 1 < len) {
                        if (rawSql.charAt(i + 1) == '\'' && mode == BackslashQuoteMode.PG_ESCAPE_ONLY) {
                            needsStrictStandardCheck = true;
                        }
                        i += 2;
                        continue;
                    }
                    i++;
                    continue;
                }
                if (c == '\'') {
                    boolean doubledQuote = (i + 1 < len && rawSql.charAt(i + 1) == '\'');
                    // Check odd backslash run BEFORE doubled-quote early-continue so '\''); DROP... is caught under MySQL mode
                    if (!currentStringEscapeMode && mode == BackslashQuoteMode.PG_ESCAPE_ONLY) {
                        int bsCount = 0;
                        int k = i - 1;
                        while (k >= 0 && rawSql.charAt(k) == '\\') {
                            bsCount++;
                            k--;
                        }
                        if ((bsCount & 1) == 1) {
                            if (doubledQuote) {
                                needsAllBackslashCheck = true;
                            } else {
                                String afterQuote = rawSql.substring(i + 1).trim();
                                if (!afterQuote.isEmpty() && !";".equals(afterQuote)) {
                                    needsAllBackslashCheck = true;
                                }
                            }
                        }
                    }
                    if (doubledQuote) {
                        i += 2;
                        continue;
                    }
                    inSingleQuote = false;
                    currentStringEscapeMode = false;
                    stripped.append('\'');
                }
                i++;
                continue;
            }
            if (inDoubleQuote) {
                if (c == '"') {
                    if (i + 1 < len && rawSql.charAt(i + 1) == '"') {
                        i += 2;
                        continue;
                    }
                    inDoubleQuote = false;
                    stripped.append("_\"");
                }
                i++;
                continue;
            }
            if (inBacktick) {
                if (c == '`') {
                    if (i + 1 < len && rawSql.charAt(i + 1) == '`') {
                        i += 2;
                        continue;
                    }
                    inBacktick = false;
                    stripped.append("_`");
                }
                i++;
                continue;
            }
            if (c == '\'') {
                inSingleQuote = true;
                boolean isPgEscapeLiteral = i > 0
                        && (rawSql.charAt(i - 1) == 'E' || rawSql.charAt(i - 1) == 'e')
                        && (i == 1 || !isIdentPart(rawSql.charAt(i - 2)));
                if (mode == BackslashQuoteMode.ALL_BACKSLASH) {
                    currentStringEscapeMode = true;
                } else if (mode == BackslashQuoteMode.STRICT_STANDARD) {
                    currentStringEscapeMode = false;
                } else {
                    currentStringEscapeMode = isPgEscapeLiteral;
                }
                stripped.append('\'');
                i++;
                continue;
            }
            if (c == '"') {
                inDoubleQuote = true;
                stripped.append('"');
                i++;
                continue;
            }
            if (c == '`') {
                inBacktick = true;
                stripped.append('`');
                i++;
                continue;
            }
            if (c == '#') {
                seenHashOutsideQuotes = true;
                if (hashLineComment) {
                    stripped.append(' ');
                    i++;
                    while (i < len && rawSql.charAt(i) != '\n' && rawSql.charAt(i) != '\r') {
                        i++;
                    }
                    continue;
                }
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
                int depth = 1;
                i += 2;
                while (i < len && depth > 0) {
                    if (rawSql.charAt(i) == '/' && i + 1 < len && rawSql.charAt(i + 1) == '*') {
                        throw new BizException(ErrorCode.INVALID_PARAM, "DDL 语句包含禁止的嵌套块注释");
                    }
                    if (rawSql.charAt(i) == '*' && i + 1 < len && rawSql.charAt(i + 1) == '/') {
                        depth--;
                        i += 2;
                    } else {
                        i++;
                    }
                }
                if (depth > 0) {
                    throw new BizException(ErrorCode.INVALID_PARAM, "DDL 语句包含未闭合的块注释");
                }
                stripped.append(' ');
                continue;
            }
            if (c == '$') {
                if (i + 1 < len && rawSql.charAt(i + 1) == '$') {
                    throw new BizException(ErrorCode.INVALID_PARAM, "DDL 语句包含禁止的 $$ 语句块");
                }
                Matcher tagMatcher = DOLLAR_TAG_PATTERN.matcher(rawSql);
                tagMatcher.region(i, len);
                if (tagMatcher.lookingAt()) {
                    throw new BizException(ErrorCode.INVALID_PARAM, "DDL 语句包含禁止的美元引号语句块 ($tag$)");
                }
            }
            stripped.append(c);
            i++;
        }
        if (inSingleQuote) {
            throw new BizException(ErrorCode.INVALID_PARAM, "DDL 语句包含未闭合的单引号字符串");
        }
        if (inDoubleQuote) {
            throw new BizException(ErrorCode.INVALID_PARAM, "DDL 语句包含未闭合的双引号标识符");
        }
        if (inBacktick) {
            throw new BizException(ErrorCode.INVALID_PARAM, "DDL 语句包含未闭合的反引号标识符");
        }
        return new LexScanResult(stripped.toString(), needsAllBackslashCheck, needsStrictStandardCheck, seenHashOutsideQuotes);
    }

    private static String validateScannedSkeleton(String rawSkeleton) {
        String skeleton = rawSkeleton.trim();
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
        if (normalized.startsWith("CREATE TABLE ") && FORBIDDEN_CTAS_PATTERN.matcher(normalized).find()) {
            throw new BizException(ErrorCode.INVALID_PARAM,
                    "拒绝执行 CREATE TABLE ... AS SELECT/WITH/VALUES 语句");
        }
        if (normalized.startsWith("ALTER TABLE ") && FORBIDDEN_ALTER_ACTION_PATTERN.matcher(normalized).find()) {
            throw new BizException(ErrorCode.INVALID_PARAM,
                    "拒绝执行包含 DROP/RENAME/TRUNCATE 等高危子句的 ALTER TABLE 语句");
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
        String createTableTarget = null;
        String createSeqTarget = null;
        for (String rawSql : item.getSqls()) {
            if (rawSql == null || rawSql.trim().isEmpty()) continue;
            String normalized = validateAndNormalizeDdlSql(rawSql);
            String sql = stripSingleTrailingSemicolon(rawSql.trim());
            if (normalized.startsWith("COMMENT ON ")) {
                commentSqls.add(sql);
            } else {
                if (normalized.startsWith("CREATE TABLE ")) {
                    hasCreateTable = true;
                    if (createTableTarget == null) {
                        createTableTarget = extractCreateTargetName(rawSql, "TABLE");
                    }
                } else if (normalized.startsWith("CREATE SEQUENCE ")) {
                    hasCreateSequence = true;
                    if (createSeqTarget == null) {
                        createSeqTarget = extractCreateTargetName(rawSql, "SEQUENCE");
                    }
                }
                nonCommentSqls.add(sql);
                nonCommentNorms.add(normalized);
            }
        }

        String safeTargetTable = safeTableLabel(
                item.getTargetTable(),
                createTableTarget != null ? createTableTarget : (createSeqTarget != null ? createSeqTarget : item.getSourceTable()));
        String safeSourceTable = safeTableLabel(item.getSourceTable(), safeTargetTable);

        if (dropIfExists) {
            if (targetSchema != null && !targetSchema.trim().isEmpty()) {
                validateSafeDdlIdentifier(targetSchema, "targetSchema");
            }
            boolean useIfExists = supportsDropIfExists(tgtDbType);
            if (hasCreateTable && ("CREATE_TABLE".equals(ddlType) || "ALL".equals(ddlType))) {
                verifyDropTargetMatchesSql(item.getTargetTable(), createTableTarget, "CREATE TABLE");
                String dropSql = (useIfExists ? "DROP TABLE IF EXISTS " : "DROP TABLE ")
                        + tgtQuoter.qualifyTable(targetSchema, item.getTargetTable().trim());
                executeDropWithHistory(tgtConn, projectId, safeSourceTable, safeTargetTable,
                        "DROP_TABLE", dropSql, clientIp, outcome);
            }
            if (hasCreateSequence && ("CREATE_SEQUENCE".equals(ddlType) || "ALL".equals(ddlType))) {
                verifyDropTargetMatchesSql(item.getTargetTable(), createSeqTarget, "CREATE SEQUENCE");
                String dropSeqSql = (useIfExists ? "DROP SEQUENCE IF EXISTS " : "DROP SEQUENCE ")
                        + tgtQuoter.qualifyTable(targetSchema, item.getTargetTable().trim());
                executeDropWithHistory(tgtConn, projectId, safeSourceTable, safeTargetTable,
                        "DROP_SEQUENCE", dropSeqSql, clientIp, outcome);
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
            execSingleDdl(tgtConn, projectId, safeSourceTable, safeTargetTable, stmtDdlType, sql, clientIp, outcome);
        }

        // 2. Batch-execute COMMENT ON statements in a single JDBC batch round-trip (10x-30x faster over remote/SSH links)
        //    while recording per-statement details & history so succeeded, details.size(), and migzyz_ddl_history stay 100% consistent.
        if (!commentSqls.isEmpty()) {
            boolean batchOk = false;
            try (Statement st = tgtConn.createStatement()) {
                for (String cSql : commentSqls) {
                    st.addBatch(cSql);
                }
                st.executeBatch();
                batchOk = true;
            } catch (Exception batchEx) {
                log.debug("Batch COMMENT execution fallback for {}: {}", safeTargetTable, batchEx.getMessage());
            }

            if (batchOk) {
                LocalDateTime now = LocalDateTime.now();
                for (String cSql : commentSqls) {
                    outcome.succeeded++;
                    DdlExecEntry entry = new DdlExecEntry();
                    entry.setSourceTable(safeSourceTable);
                    entry.setTargetTable(safeTargetTable);
                    entry.setDdlType("COMMENT");
                    entry.setSql(cSql);
                    entry.setStatus("SUCCESS");
                    outcome.details.add(entry);

                    MigDdlHistory hist = new MigDdlHistory();
                    hist.setId(IdWorker.getId());
                    hist.setProjectId(projectId);
                    hist.setSourceTable(safeSourceTable);
                    hist.setTargetTable(safeTargetTable);
                    hist.setDdlType("COMMENT");
                    hist.setDdlSql(truncate(cSql, 2000));
                    hist.setStatus("SUCCESS");
                    hist.setClientIp(clientIp);
                    hist.setExecutedAt(now);
                    outcome.histories.add(hist);
                }
            } else {
                for (String cSql : commentSqls) {
                    execSingleDdl(tgtConn, projectId, safeSourceTable, safeTargetTable, "COMMENT", cSql, clientIp, outcome);
                }
            }
        }
        return outcome;
    }

    private void executeDropWithHistory(Connection tgtConn, Long projectId, String sourceTable, String targetTable,
                                        String dropDdlType, String dropSql, String clientIp, ItemExecOutcome outcome) {
        MigDdlHistory hist = new MigDdlHistory();
        hist.setId(IdWorker.getId());
        hist.setProjectId(projectId);
        hist.setSourceTable(sourceTable);
        hist.setTargetTable(targetTable);
        hist.setDdlType(dropDdlType);
        hist.setDdlSql(truncate(dropSql, 2000));
        hist.setClientIp(clientIp);
        hist.setExecutedAt(LocalDateTime.now());
        try (Statement st = tgtConn.createStatement()) {
            st.execute(dropSql);
            hist.setStatus("SUCCESS");
        } catch (Exception ex) {
            // Target object may not exist yet (e.g. Oracle without DROP IF EXISTS)
            hist.setStatus("SKIPPED");
            hist.setErrorMsg(truncate(ex.getMessage(), 1000));
        }
        outcome.histories.add(hist);
    }

    private void mergeOutcome(DdlExecuteResult result, List<MigDdlHistory> allHistories, ItemExecOutcome outcome) {
        if (outcome == null) return;
        result.setSucceeded(result.getSucceeded() + outcome.succeeded);
        result.setFailed(result.getFailed() + outcome.failed);
        result.getDetails().addAll(outcome.details);
        allHistories.addAll(outcome.histories);
    }

    private void execSingleDdl(Connection tgtConn, Long projectId, String sourceTable, String targetTable, String ddlType,
                               String sql, String clientIp, ItemExecOutcome outcome) {
        DdlExecEntry entry = new DdlExecEntry();
        entry.setSourceTable(sourceTable);
        entry.setTargetTable(targetTable);
        entry.setDdlType(ddlType);
        entry.setSql(sql);

        MigDdlHistory hist = new MigDdlHistory();
        hist.setId(IdWorker.getId());
        hist.setProjectId(projectId);
        hist.setSourceTable(sourceTable);
        hist.setTargetTable(targetTable);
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
        projectService.getById(projectId);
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
            String mappedType = mapColumnType(c, srcDbType, tgtDbType, varcharScale, isKeyOrIndexed);
            sb.append("  ").append(quoter.quoteIdentifier(colName)).append(" ").append(mappedType);
            String defaultClause = formatColumnDefault(c, targetSchema, prefix, srcDbType, tgtDbType, quoter, casePolicy, warnings);
            if (isMysql && defaultClause != null && !defaultClause.isEmpty() && isMysqlNoDefaultType(mappedType)) {
                if (warnings != null) {
                    warnings.add("列 " + c.getName() + " 在 MySQL 映射为 " + mappedType
                            + "，不支持默认值 [" + truncateStatic(defaultClause, 40) + "]，已跳过请手工复核");
                }
                defaultClause = null;
            }
            if (defaultClause != null && !defaultClause.isEmpty()) {
                sb.append(" DEFAULT ").append(defaultClause);
            }
            if (!c.isNullable()) {
                sb.append(" NOT NULL");
            }
            if (isMysql && includeComments && c.getComment() != null && !c.getComment().trim().isEmpty()) {
                sb.append(" COMMENT '").append(escapeMysqlStringStatic(c.getComment().trim())).append("'");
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
            sb.append(" COMMENT='").append(escapeMysqlStringStatic(meta.getComment().trim())).append("'");
        }
        return sb.toString();
    }

    private static boolean isMysqlNoDefaultType(String mappedType) {
        if (mappedType == null) {
            return false;
        }
        String u = mappedType.trim().toUpperCase();
        return "TEXT".equals(u) || "TINYTEXT".equals(u) || "MEDIUMTEXT".equals(u) || "LONGTEXT".equals(u)
                || "BLOB".equals(u) || "TINYBLOB".equals(u) || "MEDIUMBLOB".equals(u) || "LONGBLOB".equals(u)
                || "JSON".equals(u);
    }

    private static boolean isColumnMysqlNoDefault(ColumnMeta c) {
        if (c == null) {
            return false;
        }
        String nt = c.getNativeType() != null ? c.getNativeType().trim().toUpperCase() : "";
        CanonicalType ct = c.getCanonicalType();
        if ("JSON".equals(nt) || "JSONB".equals(nt) || "TEXT".equals(nt) || "LONGTEXT".equals(nt)
                || "MEDIUMTEXT".equals(nt) || "TINYTEXT".equals(nt) || nt.contains("CLOB")
                || "BLOB".equals(nt) || "LONGBLOB".equals(nt) || "MEDIUMBLOB".equals(nt) || "TINYBLOB".equals(nt)
                || "BYTEA".equals(nt) || "IMAGE".equals(nt)) {
            return true;
        }
        return ct == CanonicalType.TEXT || ct == CanonicalType.BLOB;
    }

    private static boolean isColumnDateOnlyForMysql(ColumnMeta c, String srcDbType) {
        if (c == null) {
            return false;
        }
        String nt = c.getNativeType() != null ? c.getNativeType().trim().toUpperCase() : "";
        CanonicalType ct = c.getCanonicalType();
        if (ct == CanonicalType.TIMESTAMP || ct == CanonicalType.TIMESTAMPTZ) {
            return false;
        }
        return ct == CanonicalType.DATE || ("DATE".equals(nt) && !"ORACLE".equals(normalizeDbType(srcDbType)));
    }

    private static boolean isStringOrCharColumn(ColumnMeta c) {
        if (c == null) {
            return false;
        }
        CanonicalType ct = c.getCanonicalType();
        if (ct == CanonicalType.STRING || ct == CanonicalType.TEXT) {
            return true;
        }
        String nt = c.getNativeType() != null ? c.getNativeType().trim().toUpperCase() : "";
        return nt.startsWith("VARCHAR") || nt.startsWith("CHAR") || nt.startsWith("NCHAR")
                || nt.startsWith("NVARCHAR") || nt.startsWith("ENUM") || nt.startsWith("SET")
                || nt.endsWith("TEXT") || nt.equals("BPCHAR") || nt.equals("UUID") || nt.equals("JSON");
    }

    private static boolean isTemporalColumn(ColumnMeta c) {
        if (c == null) {
            return false;
        }
        CanonicalType ct = c.getCanonicalType();
        if (ct == CanonicalType.DATE || ct == CanonicalType.TIME
                || ct == CanonicalType.TIMESTAMP || ct == CanonicalType.TIMESTAMPTZ) {
            return true;
        }
        String nt = c.getNativeType() != null ? c.getNativeType().trim().toUpperCase() : "";
        return "DATE".equals(nt) || nt.startsWith("DATETIME") || nt.startsWith("TIMESTAMP") || nt.startsWith("TIME");
    }

    private static boolean isPgArrayColumn(ColumnMeta c) {
        if (c == null || c.getNativeType() == null) {
            return false;
        }
        String nt = c.getNativeType().trim().toUpperCase();
        return nt.startsWith("_") || nt.endsWith("[]");
    }

    private static boolean isKnownSqlDefaultKeywordOrFunc(String s) {
        String u = s.trim().toUpperCase().replaceAll("\\s+", "");
        return "NULL".equals(u) || "CURRENT_TIMESTAMP".equals(u) || u.startsWith("CURRENT_TIMESTAMP(")
                || "CURRENT_DATE".equals(u) || "CURDATE()".equals(u) || "NOW()".equals(u)
                || "LOCALTIMESTAMP".equals(u) || u.startsWith("LOCALTIMESTAMP(")
                || "SYSDATE".equals(u) || "SYSDATE()".equals(u)
                || "CURRENT_USER".equals(u) || "USER".equals(u)
                || "UUID()".equals(u) || "TRUE".equals(u) || "FALSE".equals(u);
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

        String normSrc = srcDbType != null && !srcDbType.trim().isEmpty() ? normalizeDbType(srcDbType) : "";
        String normDb = normalizeDbType(tgtDbType);
        boolean isDm = "DM8".equals(normDb) || "ORACLE".equals(normDb);
        boolean isMysql = "MYSQL".equals(normDb);
        boolean isOracle = "ORACLE".equals(normDb);
        boolean isH2 = "H2".equals(normDb);
        boolean isMysqlSrc = "MYSQL".equals(normSrc);
        boolean homogeneousPgLike = isPgLike(srcDbType) && isPgLike(tgtDbType);
        boolean samePgEngine = homogeneousPgLike && normSrc.equals(normDb);
        boolean sameNonPgEngine = !homogeneousPgLike && !normSrc.isEmpty() && normSrc.equals(normDb);

        // MySQL target: TEXT/LONGTEXT/BLOB/LONGBLOB/JSON columns cannot have literal DEFAULTs in standard MySQL
        // (Still allow NULL / NULL::type to be omitted silently without false warnings below)
        String raw = rawInput.trim();
        if (isMysqlSrc && isStringOrCharColumn(c) && raw.isEmpty()) {
            // MySQL information_schema returns raw "" for DEFAULT '' and " " for DEFAULT ' '
            String quoted = "'" + rawInput.replace("'", "''") + "'";
            if (isMysql && isColumnMysqlNoDefault(c)) {
                if (warnings != null) {
                    warnings.add("列 " + c.getName() + " 在 MySQL 中为 TEXT/BLOB/JSON 类型，不支持字面量默认值 [" + quoted + "]，已跳过请手工复核");
                }
                return null;
            }
            if ((isDm || isOracle) && !c.isNullable() && "''".equals(quoted) && warnings != null) {
                warnings.add("列 " + c.getName() + " 为 NOT NULL 且默认值为空字符串 ''，Oracle/DM8 将空字符串视作 NULL，插入时可能触发非空约束错误，请手工复核");
            }
            return quoted;
        }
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

        // MySQL target: TEXT/BLOB/JSON columns reject non-null defaults
        if (isMysql && isColumnMysqlNoDefault(c)) {
            if (warnings != null) {
                warnings.add("列 " + c.getName() + " 在 MySQL 中为 TEXT/BLOB/JSON 类型，不支持默认值 [" + truncateStatic(cleaned, 60) + "]，已跳过请手工复核");
            }
            return null;
        }

        // Heterogeneous array column: skip incompatible array defaults (e.g. '{1,2}'::integer[], ARRAY[...])
        if (isPgArrayColumn(c) && !isPgLike(tgtDbType)) {
            if (warnings != null) {
                warnings.add("列 " + c.getName() + " 为数组类型，默认值 [" + truncateStatic(cleaned, 60) + "] 在目标库不兼容，已跳过请手工复核");
            }
            return null;
        }

        // Source MySQL: information_schema returns unquoted string/date/time defaults (e.g. ACTIVE, 001, 2020-01-01)
        if (isMysqlSrc && outerCastType == null && !STRING_LITERAL_PATTERN.matcher(unwrapped).matches()
                && !BIT_LITERAL_PATTERN.matcher(unwrapped).matches()
                && !ANSI_TYPED_LITERAL_PATTERN.matcher(unwrapped).matches()
                && !isKnownSqlDefaultKeywordOrFunc(unwrapped)) {
            if (isStringOrCharColumn(c) && !(unwrapped.startsWith("(") && unwrapped.endsWith(")"))) {
                String quoted = "'" + rawInput.replace("'", "''") + "'";
                if ((isDm || isOracle) && !c.isNullable() && "''".equals(quoted) && warnings != null) {
                    warnings.add("列 " + c.getName() + " 为 NOT NULL 且默认值为空字符串 ''，Oracle/DM8 将空字符串视作 NULL，插入时可能触发非空约束错误，请手工复核");
                }
                return quoted;
            }
            if (isTemporalColumn(c)) {
                if (ISO_DATE_LITERAL_PATTERN.matcher(unwrapped).matches()) {
                    return isMysql ? ("'" + unwrapped + "'") : ("DATE '" + unwrapped + "'");
                }
                if (ISO_TIMESTAMP_LITERAL_PATTERN.matcher(unwrapped).matches()) {
                    String normTs = unwrapped.replace('T', ' ');
                    return isMysql ? ("'" + normTs + "'") : ("TIMESTAMP '" + normTs + "'");
                }
                if (ISO_TIME_LITERAL_PATTERN.matcher(unwrapped).matches()) {
                    return (isMysql || isOracle) ? ("'" + unwrapped + "'") : ("TIME '" + unwrapped + "'");
                }
            }
        }

        String upper = unwrapped.toUpperCase();

        // 0. BIT string literals (MySQL b'0'/b'1', PG B'1010'::"bit")
        Matcher bitMatcher = BIT_LITERAL_PATTERN.matcher(unwrapped);
        if (bitMatcher.matches()) {
            String bits = bitMatcher.group(1);
            if (bits.length() == 1) {
                boolean isOne = "1".equals(bits);
                if (isMysql) {
                    return isOne ? "b'1'" : "b'0'";
                }
                if (isDm || isOracle) {
                    return isOne ? "1" : "0";
                }
                return isOne ? "TRUE" : "FALSE";
            }
            if (isPgLike(tgtDbType)) {
                return homogeneousPgLike && isSafeHomogeneousDefault(raw) ? raw : ("B'" + bits + "'");
            }
            if (isMysql) {
                return "b'" + bits + "'";
            }
            if (warnings != null) {
                warnings.add("列 " + c.getName() + " 位串默认值 [" + truncateStatic(cleaned, 60) + "] 在目标库不兼容，已跳过请手工复核");
            }
            return null;
        }

        // 0b. ANSI typed literals: DATE '...', TIMESTAMP '...', TIME '...'
        Matcher ansiLit = ANSI_TYPED_LITERAL_PATTERN.matcher(unwrapped);
        if (ansiLit.matches()) {
            String kind = ansiLit.group(1).toUpperCase();
            String lit = ansiLit.group(2);
            if ("DATE".equals(kind)) {
                return isMysql ? lit : ("DATE " + lit);
            }
            if ("TIMESTAMP".equals(kind)) {
                String inner = lit.substring(1, lit.length() - 1).replace('T', ' ');
                String normLit = "'" + inner + "'";
                return isMysql ? normLit : ("TIMESTAMP " + normLit);
            }
            if ("TIME".equals(kind)) {
                return (isMysql || isOracle) ? lit : ("TIME " + lit);
            }
        }

        // 0c. Oracle N'...' national string literals
        Matcher natStr = NATIONAL_STRING_LITERAL_PATTERN.matcher(unwrapped);
        if (natStr.matches()) {
            String plainLit = natStr.group(1);
            if ((isDm || isOracle) && !c.isNullable() && "''".equals(plainLit) && warnings != null) {
                warnings.add("列 " + c.getName() + " 为 NOT NULL 且默认值为空字符串 ''，Oracle/DM8 将空字符串视作 NULL，插入时可能触发非空约束错误，请手工复核");
            }
            return isOracle ? ("N" + plainLit) : plainLit;
        }

        // 0d. PG escape string literal E'...' (e.g. E'a\'b'::text)
        if ((unwrapped.startsWith("E'") || unwrapped.startsWith("e'")) && unwrapped.endsWith("'") && unwrapped.length() >= 3) {
            if (homogeneousPgLike && isSafeHomogeneousDefault(raw)) {
                return raw;
            }
            String converted = tryConvertPgEscapeStringToStandard(unwrapped);
            if (converted != null && outerCastType == null) {
                return converted;
            }
            if (converted != null && outerCastType != null) {
                String castUpper = outerCastType.trim().toUpperCase().replaceAll("\\s+", " ");
                String castBase = stripSchemaPrefix(castUpper);
                if (!castUpper.replaceAll("\\s+", "").endsWith("[]")
                        && !castBase.startsWith("INTERVAL") && !"BYTEA".equals(castBase)) {
                    return converted;
                }
            }
            return handleFallbackDefault(c, raw, cleaned, samePgEngine, homogeneousPgLike, sameNonPgEngine, outerCastType, warnings);
        }

        // 1. Numeric literal (0, -1, - 1, 0.00, 1.5e-3) including cast forms like 0::numeric, (-1)::integer, -(1)::int
        if (NUMBER_LITERAL_PATTERN.matcher(unwrapped).matches()) {
            return unwrapped.replaceFirst("^([+-])\\s+", "$1");
        }

        // 2. String literal ('N', '0', ' ', '', 'a::b') and typed PG string literals
        if (STRING_LITERAL_PATTERN.matcher(unwrapped).matches()) {
            if (outerCastType == null) {
                if ((isDm || isOracle) && !c.isNullable() && "''".equals(unwrapped) && warnings != null) {
                    warnings.add("列 " + c.getName() + " 为 NOT NULL 且默认值为空字符串 ''，Oracle/DM8 将空字符串视作 NULL，插入时可能触发非空约束错误，请手工复核");
                }
                return unwrapped;
            }
            String castUpper = outerCastType.trim().toUpperCase().replaceAll("\\s+", " ");
            String castBase = stripSchemaPrefix(castUpper);
            // Array literal cast e.g. '{a,b}'::text[] or '{a,b}'::text[ ] -> do NOT strip into scalar string
            if (castUpper.replaceAll("\\s+", "").endsWith("[]")) {
                return handleFallbackDefault(c, raw, cleaned, samePgEngine, homogeneousPgLike, sameNonPgEngine, outerCastType, warnings);
            }
            // Interval / bytea typed string literals -> preserve verbatim on homogeneous PG, warn on heterogeneous
            if (castBase.startsWith("INTERVAL") || "BYTEA".equals(castBase)) {
                return handleFallbackDefault(c, raw, cleaned, samePgEngine, homogeneousPgLike, sameNonPgEngine, outerCastType, warnings);
            }
            // Multi-bit BIT / BIT VARYING cast on heterogeneous target -> skip with warning
            if ((castBase.equals("BIT") || castBase.startsWith("BIT(") || castBase.startsWith("BIT VARYING") || castBase.startsWith("VARBIT"))
                    && !isPgLike(tgtDbType)) {
                if (warnings != null) {
                    warnings.add("列 " + c.getName() + " 位串默认值 [" + truncateStatic(cleaned, 60) + "] 在目标库不兼容，已跳过请手工复核");
                }
                return null;
            }
            String inner = unwrapped.substring(1, unwrapped.length() - 1);
            // Boolean string cast e.g. 't'::boolean / 'false'::pg_catalog.bool / '1'::bool / 'yes'::bool / 'on'::bool
            if ("BOOLEAN".equals(castBase) || "BOOL".equals(castBase)) {
                if ("TRUE".equalsIgnoreCase(inner) || "T".equalsIgnoreCase(inner)
                        || "1".equals(inner) || "YES".equalsIgnoreCase(inner)
                        || "Y".equalsIgnoreCase(inner) || "ON".equalsIgnoreCase(inner)) {
                    return isDm ? "1" : "TRUE";
                }
                if ("FALSE".equalsIgnoreCase(inner) || "F".equalsIgnoreCase(inner)
                        || "0".equals(inner) || "NO".equalsIgnoreCase(inner)
                        || "N".equalsIgnoreCase(inner) || "OFF".equalsIgnoreCase(inner)) {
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
                return handleFallbackDefault(c, raw, cleaned, samePgEngine, homogeneousPgLike, sameNonPgEngine, outerCastType, warnings);
            }
            if (isPgTimestampTzCast(castUpper)) {
                if (homogeneousPgLike) {
                    return handleFallbackDefault(c, raw, cleaned, samePgEngine, true, sameNonPgEngine, outerCastType, warnings);
                }
                if (ISO_TIMESTAMPTZ_LITERAL_PATTERN.matcher(inner).matches()
                        || ISO_TIMESTAMP_LITERAL_PATTERN.matcher(inner).matches()) {
                    if (isMysql) {
                        return handleFallbackDefault(c, raw, cleaned, false, false, false, outerCastType, warnings);
                    }
                    return "TIMESTAMP '" + normalizeTimestamptzLiteral(inner) + "'";
                }
                return handleFallbackDefault(c, raw, cleaned, false, false, false, outerCastType, warnings);
            }
            if (isPgTimestampCast(castUpper)) {
                if (ISO_TIMESTAMP_LITERAL_PATTERN.matcher(inner).matches()) {
                    String normTsLit = "'" + inner.replace('T', ' ') + "'";
                    return isMysql ? normTsLit : ("TIMESTAMP " + normTsLit);
                }
                if (ISO_DATE_LITERAL_PATTERN.matcher(inner).matches()) {
                    return isMysql ? ("'" + inner + " 00:00:00'") : ("TIMESTAMP '" + inner + " 00:00:00'");
                }
                return handleFallbackDefault(c, raw, cleaned, samePgEngine, homogeneousPgLike, sameNonPgEngine, outerCastType, warnings);
            }
            if (isPgTimeTzCast(castUpper)) {
                return handleFallbackDefault(c, raw, cleaned, samePgEngine, homogeneousPgLike, sameNonPgEngine, outerCastType, warnings);
            }
            if (isPgTimeCast(castUpper)) {
                if (ISO_TIME_LITERAL_PATTERN.matcher(inner).matches()) {
                    return (isMysql || isOracle) ? unwrapped : ("TIME " + unwrapped);
                }
                return handleFallbackDefault(c, raw, cleaned, samePgEngine, homogeneousPgLike, sameNonPgEngine, outerCastType, warnings);
            }
            // Numeric string cast e.g. '0'::numeric / '0'::"numeric"(18,2) -> unquoted numeric literal when valid
            if (isPgNumericCast(castUpper) && NUMBER_LITERAL_PATTERN.matcher(inner.trim()).matches()) {
                return inner.trim().replaceFirst("^([+-])\\s+", "$1");
            }
            // Character / text / json / jsonb / uuid / general scalar string cast -> return clean string literal
            if ((isDm || isOracle) && !c.isNullable() && "''".equals(unwrapped) && warnings != null) {
                warnings.add("列 " + c.getName() + " 为 NOT NULL 且默认值为空字符串 ''，Oracle/DM8 将空字符串视作 NULL，插入时可能触发非空约束错误，请手工复核");
            }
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
            if (isMysql && isColumnDateOnlyForMysql(c, srcDbType)) {
                if (warnings != null) {
                    warnings.add("列 " + c.getName() + " 为 MySQL DATE 列，不支持 DEFAULT CURRENT_TIMESTAMP，已跳过请手工复核");
                }
                return null;
            }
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
            if (isMysql && isColumnDateOnlyForMysql(c, srcDbType)) {
                if (warnings != null) {
                    warnings.add("列 " + c.getName() + " 为 MySQL DATE 列，不支持 DEFAULT CURRENT_TIMESTAMP，已跳过请手工复核");
                }
                return null;
            }
            return "CURRENT_TIMESTAMP";
        }
        if ("CURRENT_DATE".equals(compactFuncUpper) || "CURDATE()".equals(compactFuncUpper)) {
            if (isMysql) {
                if (warnings != null) {
                    warnings.add("列 " + c.getName() + " 默认值 " + unwrapped + " 在 MySQL 列默认值中不兼容，已跳过请手工复核");
                }
                return null;
            }
            return isDm ? "CURRENT_DATE" : "CURRENT_TIMESTAMP";
        }
        if ((upper.startsWith("TO_DATE(") || upper.startsWith("TO_TIMESTAMP("))
                && isSingleFunctionCall(unwrapped)
                && isSafeHomogeneousDefault(unwrapped)) {
            if (isMysql || isH2) {
                if (warnings != null) {
                    warnings.add("列 " + c.getName() + " 默认值 [" + truncateStatic(cleaned, 60) + "] 在目标库 " + normDb + " 不支持，已跳过请手工复核");
                }
                return null;
            }
            return unwrapped;
        }

        // 5. Session user function
        if ("USER".equals(upper) || "CURRENT_USER".equals(upper)) {
            if (isMysql) {
                if (warnings != null) {
                    warnings.add("列 " + c.getName() + " 默认值 " + unwrapped + " 在 MySQL 不支持裸函数默认值，已跳过请手工复核");
                }
                return null;
            }
            return isDm ? "USER" : "CURRENT_USER";
        }

        // 6. Oracle / GaussDB A-mode SYS_GUID()
        if ("SYS_GUID()".equals(compactFuncUpper)) {
            if (isDm) {
                return "SYS_GUID()";
            }
            if (samePgEngine && isSafeHomogeneousDefault(unwrapped)) {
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
                return formatSequenceDefault(c, seqName, targetSchema, prefix, isDm, isMysql, quoter, casePolicy, warnings);
            }
        }

        // 7b. H2 sequence default: NEXT VALUE FOR ["SCHEMA".]"SEQ"
        Matcher h2Seq = H2_NEXT_VALUE_PATTERN.matcher(unwrapped);
        if (h2Seq.matches()) {
            String seqName = h2Seq.group(3) != null ? h2Seq.group(3) : h2Seq.group(4);
            if (seqName != null && seqName.toUpperCase().startsWith("SYSTEM_SEQUENCE_")) {
                if (warnings != null) {
                    warnings.add("列 " + c.getName() + " 使用了 H2 隐式自增序列 " + seqName + "，已跳过默认值请按需配置自增");
                }
                return null;
            }
            if (seqName != null && !seqName.isEmpty()) {
                return formatSequenceDefault(c, seqName, targetSchema, prefix, isDm, isMysql, quoter, casePolicy, warnings);
            }
        }

        // 8. PG / openGauss nextval(...) including pg_catalog.nextval(...) and nextval(('seq'::text)::regclass)
        String pgSeqName = extractPgNextvalSequenceName(unwrapped);
        if (pgSeqName != null && !pgSeqName.isEmpty()) {
            return formatSequenceDefault(c, pgSeqName, targetSchema, prefix, isDm, isMysql, quoter, casePolicy, warnings);
        }

        // 9. Homogeneous native expression passthrough vs cross-engine / heterogeneous strict skip+warn
        return handleFallbackDefault(c, raw, cleaned, samePgEngine, homogeneousPgLike, sameNonPgEngine, outerCastType, warnings);
    }

    private static String formatSequenceDefault(ColumnMeta c, String seqName, String targetSchema, String prefix,
                                                boolean isDm, boolean isMysql, SqlQuoter quoter, String casePolicy,
                                                List<String> warnings) {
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

    private static String extractPgNextvalSequenceName(String expr) {
        if (expr == null) {
            return null;
        }
        Matcher m = PG_NEXTVAL_CALL_PATTERN.matcher(expr.trim());
        if (!m.matches()) {
            return null;
        }
        String innerArg = m.group(1).trim();
        if (innerArg.isEmpty()) {
            return null;
        }
        String unwrappedArg = parseOuterPgTypeCasts(innerArg).expr;
        if (!STRING_LITERAL_PATTERN.matcher(unwrappedArg).matches()) {
            return null;
        }
        String rawRef = unwrappedArg.substring(1, unwrappedArg.length() - 1).replace("''", "'");
        String seqName = rawRef.contains(".") ? rawRef.substring(rawRef.lastIndexOf('.') + 1) : rawRef;
        seqName = seqName.replace("\"", "").trim();
        return seqName.isEmpty() ? null : seqName;
    }

    private static String normalizeTimestamptzLiteral(String inner) {
        String s = inner.trim().replace('T', ' ');
        if (s.endsWith("Z") || s.endsWith("z")) {
            return s.substring(0, s.length() - 1).trim() + "+00:00";
        }
        int len = s.length();
        // +08 or -05 -> +08:00 / -05:00
        if (len >= 3 && (s.charAt(len - 3) == '+' || s.charAt(len - 3) == '-')
                && isAsciiDigit(s.charAt(len - 2)) && isAsciiDigit(s.charAt(len - 1))) {
            return s + ":00";
        }
        // +0800 -> +08:00
        if (len >= 5 && (s.charAt(len - 5) == '+' || s.charAt(len - 5) == '-')
                && isAsciiDigit(s.charAt(len - 4)) && isAsciiDigit(s.charAt(len - 3))
                && isAsciiDigit(s.charAt(len - 2)) && isAsciiDigit(s.charAt(len - 1))) {
            return s.substring(0, len - 2) + ":" + s.substring(len - 2);
        }
        return s;
    }

    private static String tryConvertPgEscapeStringToStandard(String pgEsc) {
        // Only safely convert simple E'...' with \' and \\ (avoid silently mangling \n/\t/\x binary escapes)
        String body = pgEsc.substring(2, pgEsc.length() - 1);
        StringBuilder out = new StringBuilder(body.length() + 2);
        out.append('\'');
        for (int i = 0; i < body.length(); i++) {
            char ch = body.charAt(i);
            if (ch == '\\') {
                if (i + 1 >= body.length()) {
                    return null;
                }
                char next = body.charAt(i + 1);
                if (next == '\'') {
                    out.append("''");
                    i++;
                } else if (next == '\\') {
                    out.append('\\');
                    i++;
                } else {
                    return null;
                }
            } else if (ch == '\'') {
                if (i + 1 < body.length() && body.charAt(i + 1) == '\'') {
                    out.append("''");
                    i++;
                } else {
                    return null;
                }
            } else {
                out.append(ch);
            }
        }
        out.append('\'');
        return out.toString();
    }

    private static boolean isSingleFunctionCall(String expr) {
        if (expr == null) {
            return false;
        }
        int open = expr.indexOf('(');
        if (open <= 0 || !expr.endsWith(")")) {
            return false;
        }
        return findMatchingParen(expr, open) == expr.length() - 1;
    }

    private static String handleFallbackDefault(ColumnMeta c, String rawTrimmed, String cleaned,
                                                boolean samePgEngine, boolean homogeneousPgLike,
                                                boolean sameNonPgEngine, String outerCastType,
                                                List<String> warnings) {
        if (samePgEngine || sameNonPgEngine) {
            if (isSafeHomogeneousDefault(rawTrimmed)) {
                return rawTrimmed;
            }
            if (warnings != null) {
                warnings.add("列 " + c.getName() + " 默认值 [" + truncateStatic(cleaned, 60) + "] 含不安全字符或未闭合语法，已跳过请手工复核");
            }
            return null;
        }
        if (homogeneousPgLike) {
            // Cross-engine OPENGAUSS/GAUSSDB <-> POSTGRESQL: only allow portable PG expressions
            if (!isSafeHomogeneousDefault(rawTrimmed)) {
                if (warnings != null) {
                    warnings.add("列 " + c.getName() + " 默认值 [" + truncateStatic(cleaned, 60) + "] 含不安全字符或未闭合语法，已跳过请手工复核");
                }
                return null;
            }
            if (isPortableCrossPgExpression(rawTrimmed, outerCastType)) {
                return rawTrimmed;
            }
            if (warnings != null) {
                warnings.add("列 " + c.getName() + " 默认值 [" + truncateStatic(cleaned, 60) + "] 为跨 PG/openGauss 引擎专有表达式，已跳过请手工复核");
            }
            return null;
        }
        if (warnings != null) {
            warnings.add("列 " + c.getName() + " 默认值 [" + truncateStatic(cleaned, 60) + "] 含源库专有表达式，已跳过请手工复核");
        }
        return null;
    }

    private static boolean isPortableCrossPgExpression(String expr, String outerCastType) {
        if (outerCastType != null) {
            String castUpper = outerCastType.trim().toUpperCase().replaceAll("\\s+", " ");
            String castBase = stripSchemaPrefix(castUpper);
            if (castUpper.replaceAll("\\s+", "").endsWith("[]")
                    || castBase.startsWith("INTERVAL")
                    || "BYTEA".equals(castBase)
                    || isPgTimestampTzCast(castUpper)
                    || isPgTimeTzCast(castUpper)) {
                return true;
            }
        }
        String trimmed = expr.trim();
        if (trimmed.toUpperCase().startsWith("ARRAY[")) {
            return true;
        }
        // Check all function call names outside quotes against PORTABLE_PG_FUNCTIONS
        int len = trimmed.length();
        boolean inSingle = false;
        boolean inDouble = false;
        boolean foundFunc = false;
        int i = 0;
        while (i < len) {
            char ch = trimmed.charAt(i);
            if (inSingle) {
                if (ch == '\'') {
                    if (i + 1 < len && trimmed.charAt(i + 1) == '\'') {
                        i += 2;
                        continue;
                    }
                    inSingle = false;
                }
                i++;
                continue;
            }
            if (inDouble) {
                if (ch == '"') {
                    if (i + 1 < len && trimmed.charAt(i + 1) == '"') {
                        i += 2;
                        continue;
                    }
                    inDouble = false;
                }
                i++;
                continue;
            }
            if (ch == '\'') {
                inSingle = true;
                i++;
                continue;
            }
            if (ch == '"') {
                inDouble = true;
                i++;
                continue;
            }
            if (isIdentStart(ch)) {
                int start = i;
                while (i < len && isIdentPart(trimmed.charAt(i))) {
                    i++;
                }
                String ident = trimmed.substring(start, i).toUpperCase();
                int next = skipWhitespace(trimmed, i);
                if (next < len && trimmed.charAt(next) == '(') {
                    // Check if preceded by "::" (type modifier like varchar(10), NOT a function call)
                    int prev = start - 1;
                    while (prev >= 0 && Character.isWhitespace(trimmed.charAt(prev))) {
                        prev--;
                    }
                    boolean isTypeMod = prev >= 1 && trimmed.charAt(prev) == ':' && trimmed.charAt(prev - 1) == ':';
                    if (!isTypeMod) {
                        foundFunc = true;
                        if (!PORTABLE_PG_FUNCTIONS.contains(ident)) {
                            return false;
                        }
                    }
                }
                continue;
            }
            i++;
        }
        return foundFunc || trimmed.contains("||");
    }

    /**
     * Basic SQL-injection & DDL-whitelist safety guard for homogeneous DEFAULT passthrough.
     * Ensures the expression contains no semicolons/comments/dollar-quoting outside single quotes,
     * no control/newline injection, no top-level commas, and balanced quotes/parentheses/brackets.
     */
    static boolean isSafeHomogeneousDefault(String expr) {
        if (expr == null || expr.isEmpty()) {
            return false;
        }
        int len = expr.length();
        boolean inSingleQuote = false;
        boolean inPgEscapeQuote = false;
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
                if (inPgEscapeQuote && ch == '\\') {
                    if (i + 1 < len) {
                        i++;
                        continue;
                    }
                    return false;
                }
                if (ch == '\'') {
                    if (i + 1 < len && expr.charAt(i + 1) == '\'') {
                        i++;
                    } else {
                        inSingleQuote = false;
                        inPgEscapeQuote = false;
                    }
                }
                continue;
            }
            if (inDoubleQuote) {
                if (ch == '\'') {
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
                inPgEscapeQuote = i > 0
                        && (expr.charAt(i - 1) == 'E' || expr.charAt(i - 1) == 'e')
                        && (i == 1 || !isIdentPart(expr.charAt(i - 2)));
                outsideSingleQuote.append(' ');
                continue;
            }
            if (ch == '"') {
                inDoubleQuote = true;
                outsideSingleQuote.append(' ');
                continue;
            }
            if (ch == ';') {
                return false;
            }
            if (ch == '-' && i + 1 < len && expr.charAt(i + 1) == '-') {
                return false;
            }
            if (ch == '/' && i + 1 < len && expr.charAt(i + 1) == '*') {
                return false;
            }
            if (ch == '*' && i + 1 < len && expr.charAt(i + 1) == '/') {
                return false;
            }
            if (ch == '$' && i + 1 < len && expr.charAt(i + 1) == '$') {
                return false;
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
     * Quote-aware, paren-balanced outer PG/GaussDB type-cast and ANSI CAST(... AS ...) stripper.
     * Repeatedly unwraps balanced outer parentheses, ANSI CAST(expr AS type), and trailing `::&lt;type&gt;` casts
     * applied to the whole expression, never truncating `::` inside single-quoted string literals or inner sub-expressions.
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
            // Simplify unary sign applied to parenthesized numeric literal e.g. -(1) -> -1, +(-2) -> -2
            if ((current.charAt(0) == '-' || current.charAt(0) == '+') && current.endsWith(")")) {
                int parenStart = skipWhitespace(current, 1);
                if (parenStart < current.length() && current.charAt(parenStart) == '('
                        && findMatchingParen(current, parenStart) == current.length() - 1) {
                    String innerNum = current.substring(parenStart + 1, current.length() - 1).trim();
                    if (NUMBER_LITERAL_PATTERN.matcher(innerNum).matches()) {
                        String normInner = innerNum.replaceFirst("^([+-])\\s+", "$1");
                        if (current.charAt(0) == '-') {
                            if (normInner.startsWith("-")) {
                                current = normInner.substring(1);
                            } else if (normInner.startsWith("+")) {
                                current = "-" + normInner.substring(1);
                            } else {
                                current = "-" + normInner;
                            }
                        } else {
                            current = normInner;
                        }
                        changed = true;
                        continue;
                    }
                }
            }
            // Unwrap ANSI CAST(inner AS type)
            PgCastStripResult ansiCast = tryUnwrapAnsiCast(current);
            if (ansiCast != null) {
                if (outermostCast == null) {
                    outermostCast = ansiCast.outermostCastType;
                }
                current = ansiCast.expr;
                changed = true;
                continue;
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

    private static PgCastStripResult tryUnwrapAnsiCast(String s) {
        if (s == null || s.length() < 9) {
            return null;
        }
        if (!s.regionMatches(true, 0, "CAST", 0, 4)) {
            return null;
        }
        int openParen = skipWhitespace(s, 4);
        if (openParen >= s.length() || s.charAt(openParen) != '(') {
            return null;
        }
        if (findMatchingParen(s, openParen) != s.length() - 1) {
            return null;
        }
        String inner = s.substring(openParen + 1, s.length() - 1).trim();
        int len = inner.length();
        int depth = 0;
        boolean inSingle = false;
        boolean inDouble = false;
        int asPos = -1;
        for (int i = 0; i < len; i++) {
            char ch = inner.charAt(i);
            if (inSingle) {
                if (ch == '\'') {
                    if (i + 1 < len && inner.charAt(i + 1) == '\'') {
                        i++;
                    } else {
                        inSingle = false;
                    }
                }
                continue;
            }
            if (inDouble) {
                if (ch == '"') {
                    if (i + 1 < len && inner.charAt(i + 1) == '"') {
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
            } else if (depth == 0 && (ch == 'A' || ch == 'a') && i + 1 < len
                    && (inner.charAt(i + 1) == 'S' || inner.charAt(i + 1) == 's')) {
                boolean prevBoundary = (i > 0 && Character.isWhitespace(inner.charAt(i - 1)));
                boolean nextBoundary = (i + 2 < len && Character.isWhitespace(inner.charAt(i + 2)));
                if (prevBoundary && nextBoundary) {
                    asPos = i;
                }
            }
        }
        if (asPos <= 0) {
            return null;
        }
        String lhs = inner.substring(0, asPos).trim();
        String rhsType = inner.substring(asPos + 2).trim();
        if (lhs.isEmpty() || !isValidPgTypeName(rhsType)) {
            return null;
        }
        return new PgCastStripResult(lhs, rhsType);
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
        // 1b. PG escape string literal E'...' / e'...' or bit literal B'...' / b'...' or national literal N'...'
        if ((first == 'E' || first == 'e' || first == 'B' || first == 'b' || first == 'N' || first == 'n')
                && len > 1 && s.charAt(1) == '\'') {
            boolean esc = (first == 'E' || first == 'e');
            int i = 2;
            while (i < len) {
                char ch = s.charAt(i);
                if (esc && ch == '\\') {
                    if (i + 1 < len) {
                        i += 2;
                        continue;
                    }
                    return -1;
                }
                if (ch == '\'') {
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
        // 3. Numeric literal (with optional unary + / -, scientific notation e/E, or unary sign + parenthesized expr like -(1))
        if (isAsciiDigit(first) || (first == '.' && len > 1 && isAsciiDigit(s.charAt(1)))
                || first == '+' || first == '-') {
            int i = 0;
            if (first == '+' || first == '-') {
                i = skipWhitespace(s, 1);
                if (i >= len) {
                    return -1;
                }
                if (s.charAt(i) == '(') {
                    int close = findMatchingParen(s, i);
                    return close >= 0 ? close + 1 : -1;
                }
                if (!isAsciiDigit(s.charAt(i))
                        && !(s.charAt(i) == '.' && i + 1 < len && isAsciiDigit(s.charAt(i + 1)))) {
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
            // Optional scientific exponent e[+-]?digits
            if (i < len && (s.charAt(i) == 'e' || s.charAt(i) == 'E')) {
                int expIdx = i + 1;
                if (expIdx < len && (s.charAt(expIdx) == '+' || s.charAt(expIdx) == '-')) {
                    expIdx++;
                }
                int digStart = expIdx;
                while (expIdx < len && isAsciiDigit(s.charAt(expIdx))) {
                    expIdx++;
                }
                if (expIdx > digStart) {
                    i = expIdx;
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
        String norm = typeUpper.trim().replaceAll("\\s+", " ").replaceAll("\\s*\\(\\s*", "(").replaceAll("\\s*\\)", ")");
        int paren = norm.indexOf('(');
        String head = paren >= 0 ? norm.substring(0, paren).trim() : norm;
        String tail = paren >= 0 ? norm.substring(paren) : "";
        int dot = head.lastIndexOf('.');
        if (dot >= 0) {
            head = head.substring(dot + 1).trim();
        }
        if (head.length() >= 2 && head.startsWith("\"") && head.endsWith("\"")) {
            head = head.substring(1, head.length() - 1).trim();
        }
        return head + tail;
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
        base = base.replaceAll("\\s+", " ");
        return "BPCHAR".equals(base) || "CHAR".equals(base) || "CHARACTER".equals(base)
                || "NCHAR".equals(base) || "NATIONAL CHAR".equals(base) || "NATIONAL CHARACTER".equals(base);
    }

    private static boolean isIntegerNativeType(String nt) {
        if (nt == null || nt.isEmpty() || nt.startsWith("_") || nt.indexOf('[') >= 0) {
            return false;
        }
        String base = nt.trim().replaceAll("\\s+", " ");
        int paren = base.indexOf('(');
        if (paren >= 0) {
            base = base.substring(0, paren).trim();
        }
        if (base.endsWith(" UNSIGNED")) {
            base = base.substring(0, base.length() - 9).trim();
        } else if (base.endsWith(" SIGNED")) {
            base = base.substring(0, base.length() - 7).trim();
        }
        return "INT".equals(base) || "INT2".equals(base) || "INT4".equals(base) || "INT8".equals(base)
                || "INTEGER".equals(base) || "SMALLINT".equals(base) || "BIGINT".equals(base)
                || "TINYINT".equals(base) || "MEDIUMINT".equals(base)
                || "SERIAL".equals(base) || "BIGSERIAL".equals(base) || "SMALLSERIAL".equals(base)
                || "SERIAL2".equals(base) || "SERIAL4".equals(base) || "SERIAL8".equals(base)
                || "PLS_INTEGER".equals(base) || "BINARY_INTEGER".equals(base) || "BYTEINT".equals(base);
    }

    private static String mapPgArrayElementType(String elemRaw) {
        String elem = elemRaw != null ? elemRaw.trim().toUpperCase() : "";
        int paren = elem.indexOf('(');
        if (paren >= 0) {
            elem = elem.substring(0, paren).trim();
        }
        if ("INT2".equals(elem) || "SMALLINT".equals(elem)) return "SMALLINT[]";
        if ("INT4".equals(elem) || "INT".equals(elem) || "INTEGER".equals(elem)) return "INTEGER[]";
        if ("INT8".equals(elem) || "BIGINT".equals(elem)) return "BIGINT[]";
        if ("TEXT".equals(elem)) return "TEXT[]";
        if ("VARCHAR".equals(elem) || "CHARACTER VARYING".equals(elem)) return "VARCHAR[]";
        if ("BPCHAR".equals(elem) || "CHAR".equals(elem) || "CHARACTER".equals(elem)) return "CHAR[]";
        if ("BYTEA".equals(elem)) return "BYTEA[]";
        if ("NUMERIC".equals(elem) || "DECIMAL".equals(elem)) return "NUMERIC[]";
        if ("BOOL".equals(elem) || "BOOLEAN".equals(elem)) return "BOOLEAN[]";
        if ("FLOAT4".equals(elem) || "REAL".equals(elem)) return "REAL[]";
        if ("FLOAT8".equals(elem) || "DOUBLE PRECISION".equals(elem)) return "DOUBLE PRECISION[]";
        if ("DATE".equals(elem)) return "DATE[]";
        if ("TIMESTAMP".equals(elem)) return "TIMESTAMP[]";
        if ("TIMESTAMPTZ".equals(elem)) return "TIMESTAMPTZ[]";
        if ("UUID".equals(elem)) return "UUID[]";
        if ("JSON".equals(elem)) return "JSON[]";
        if ("JSONB".equals(elem)) return "JSONB[]";
        return "TEXT[]";
    }

    private static String extractTemporalPrecision(ColumnMeta c, String nt) {
        if (nt != null) {
            Matcher m = TS_FRAC_PRECISION_PATTERN.matcher(nt);
            if (m.find()) {
                try {
                    int p = Math.min(6, Math.max(0, Integer.parseInt(m.group(1))));
                    return "(" + p + ")";
                } catch (NumberFormatException ignored) {
                }
            }
        }
        if (c != null && c.getScale() > 0 && c.getScale() <= 6) {
            return "(" + c.getScale() + ")";
        }
        return "";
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
        String normSrc = srcDbType != null && !srcDbType.trim().isEmpty() ? normalizeDbType(srcDbType) : "";
        String uDb = normalizeDbType(tgtDbType);
        boolean isDm = "DM8".equals(uDb);
        boolean isOracle = "ORACLE".equals(uDb);
        boolean isPgLike = "OPENGAUSS".equals(uDb) || "POSTGRESQL".equals(uDb);
        boolean isMysql = "MYSQL".equals(uDb);
        boolean isH2 = "H2".equals(uDb);

        // 1. PG/openGauss array types (_int4, _int8, _text, _bytea, integer[], text[], etc.)
        //    MUST be checked before BLOB/BYTEA, TEXT, BOOLEAN, and INT checks!
        if (nt.startsWith("_") || nt.endsWith("[]")) {
            if (isPgLike) {
                String elem = nt.startsWith("_") ? nt.substring(1) : nt.substring(0, nt.length() - 2).trim();
                return mapPgArrayElementType(elem);
            }
            if (isDm || isOracle) {
                return isKeyOrIndexed ? "VARCHAR2(4000)" : "CLOB";
            }
            if (isMysql) {
                return isKeyOrIndexed ? "VARCHAR(768)" : "LONGTEXT";
            }
            return isKeyOrIndexed ? "VARCHAR(4000)" : "TEXT";
        }

        // 2. INTERVAL types (bare "INTERVAL", "INTERVAL(6)", "INTERVAL YEAR TO MONTH", "INTERVAL DAY TO SECOND")
        //    MUST be checked before integer/numeric checks!
        if ("INTERVAL".equals(nt) || nt.startsWith("INTERVAL ") || nt.startsWith("INTERVAL(")) {
            if (isMysql) {
                return "VARCHAR(64)";
            }
            if (nt.contains("YEAR")) {
                return "INTERVAL YEAR TO MONTH";
            }
            if (nt.contains("DAY")) {
                return "INTERVAL DAY TO SECOND";
            }
            if (isPgLike) {
                return "INTERVAL";
            }
            return "INTERVAL DAY TO SECOND";
        }

        // 3. PG geometric & range types (POINT, LINE, LSEG, BOX, PATH, POLYGON, CIRCLE, *RANGE)
        //    Prevent POINT / INT4RANGE from ever falling into numeric/integer matching!
        if ("POINT".equals(nt) || "LINE".equals(nt) || "LSEG".equals(nt) || "BOX".equals(nt)
                || "PATH".equals(nt) || "POLYGON".equals(nt) || "CIRCLE".equals(nt)
                || nt.endsWith("RANGE")) {
            if (isPgLike) {
                return nt;
            }
            if (isDm || isOracle) {
                return ("PATH".equals(nt) || "POLYGON".equals(nt)) ? "CLOB" : "VARCHAR2(255)";
            }
            return ("PATH".equals(nt) || "POLYGON".equals(nt)) ? "TEXT" : "VARCHAR(255)";
        }

        // 4. Oracle RAW(n) (distinct from LONG RAW) -> preserve VARBINARY(n) on MySQL even when CanonicalType == BLOB
        if ("RAW".equals(nt) || nt.startsWith("RAW(")) {
            int rawLen = c.getLength() > 0 ? c.getLength() : extractLengthFromNativeType(nt);
            if (rawLen <= 0) {
                rawLen = 255;
            }
            if (isOracle) {
                return rawLen <= 2000 ? ("RAW(" + rawLen + ")") : "BLOB";
            }
            if (isDm) {
                return rawLen <= 8188 ? ("RAW(" + rawLen + ")") : "BLOB";
            }
            if (isMysql) {
                return rawLen <= 4000 ? ("VARBINARY(" + rawLen + ")") : "LONGBLOB";
            }
            return "BYTEA";
        }

        // 5. Binary / BLOB / BYTEA / VARBINARY / BINARY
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
                if ((nt.contains("VARBINARY") || "BINARY".equals(nt) || nt.startsWith("BINARY("))
                        && !nt.contains("BLOB")) {
                    int binLen = c.getLength() > 0 ? c.getLength() : extractLengthFromNativeType(nt);
                    if (binLen <= 0) binLen = 255;
                    if (binLen <= 4000) {
                        return "VARBINARY(" + binLen + ")";
                    }
                }
                return "LONGBLOB";
            }
            return "BYTEA";
        }

        // 6. Structured JSON / JSONB types (avoid truncating to VARCHAR(255))
        if ("JSONB".equals(nt) || "JSON".equals(nt)) {
            if (isPgLike) {
                return "JSONB".equals(nt) ? "JSONB" : "JSON";
            }
            if (isMysql) {
                return "JSON";
            }
            return (isDm || isOracle) ? "CLOB" : "TEXT";
        }

        // 7. UUID type
        if ("UUID".equals(nt)) {
            if (isPgLike) {
                return "UUID";
            }
            return (isDm || isOracle) ? "VARCHAR2(36)" : "VARCHAR(36)";
        }

        // 8. CLOB / TEXT / LONG
        if (ct == CanonicalType.TEXT || nt.contains("CLOB") || nt.equals("LONG") || nt.equals("TEXT")
                || nt.equals("LONGTEXT") || nt.equals("MEDIUMTEXT") || nt.equals("TINYTEXT")) {
            if (isDm || isOracle) {
                return "CLOB";
            }
            if (isMysql) {
                return "LONGTEXT";
            }
            return "TEXT";
        }

        // 9. Multi-bit BIT(n>1) and VARBIT / BIT VARYING vs 1-bit BOOLEAN/BIT
        boolean isVarBit = "VARBIT".equals(nt) || nt.startsWith("VARBIT(")
                || "BIT VARYING".equals(nt) || nt.startsWith("BIT VARYING(");
        boolean isBitType = "BIT".equals(nt) || nt.startsWith("BIT(");
        if (isVarBit || isBitType) {
            int bitLen = c.getLength() > 0 ? c.getLength()
                    : (c.getPrecision() > 0 ? c.getPrecision() : extractLengthFromNativeType(nt));
            if (isVarBit || bitLen > 1) {
                if (isPgLike) {
                    if (isVarBit) {
                        return (bitLen > 0 && bitLen < PG_UNBOUNDED_VARCHAR_SENTINEL) ? ("VARBIT(" + bitLen + ")") : "VARBIT";
                    }
                    return "BIT(" + bitLen + ")";
                }
                if (isMysql) {
                    if (!isVarBit && bitLen > 0 && bitLen <= 64) {
                        return "BIT(" + bitLen + ")";
                    }
                    int byteLen = bitLen > 0 ? Math.max(1, (bitLen + 7) / 8) : 64;
                    return byteLen <= 4000 ? ("VARBINARY(" + byteLen + ")") : "LONGBLOB";
                }
                int strLen = (bitLen > 0 && bitLen <= 4000) ? bitLen : 255;
                return (isDm || isOracle) ? ("VARCHAR2(" + strLen + ")") : ("VARCHAR(" + strLen + ")");
            }
        }
        if (ct == CanonicalType.BOOLEAN || isBitType || nt.equals("BOOLEAN") || nt.equals("BOOL")) {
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

        // 10. Small / tiny integer types (H2 MODE=PostgreSQL rejects TINYINT -> map H2 TINYINT to SMALLINT!)
        boolean isUnsigned = nt.contains("UNSIGNED");
        if (ct == CanonicalType.TINYINT || nt.equals("TINYINT") || nt.startsWith("TINYINT(") || nt.startsWith("TINYINT ")) {
            if (isOracle) {
                return "NUMBER(3)";
            }
            if (isPgLike || isH2 || (isUnsigned && !isMysql)) {
                return "SMALLINT";
            }
            return isUnsigned && isMysql ? "TINYINT UNSIGNED" : "TINYINT";
        }
        if (ct == CanonicalType.SMALLINT || nt.equals("SMALLINT") || nt.startsWith("SMALLINT(") || nt.startsWith("SMALLINT ") || nt.equals("INT2")) {
            if (isOracle) {
                return "NUMBER(5)";
            }
            if (isUnsigned && !isMysql) {
                return "INTEGER";
            }
            return isUnsigned && isMysql ? "SMALLINT UNSIGNED" : "SMALLINT";
        }

        // 11. TIME WITH TIME ZONE / TIMETZ (MUST come BEFORE TIMESTAMP WITH TIME ZONE!)
        boolean isTimeTz = "TIMETZ".equals(nt) || nt.startsWith("TIMETZ(")
                || ((nt.startsWith("TIME ") || nt.startsWith("TIME(")) && !nt.startsWith("TIMESTAMP") && nt.contains("TIME ZONE"));
        if (isTimeTz) {
            String prec = extractTemporalPrecision(c, nt);
            if (isOracle) {
                return "VARCHAR2(24)";
            }
            if (isMysql) {
                return "TIME" + prec;
            }
            return "TIME" + prec + " WITH TIME ZONE";
        }

        // 12. TIMESTAMP WITH [LOCAL] TIME ZONE / TIMESTAMPTZ
        if (ct == CanonicalType.TIMESTAMPTZ || "TIMESTAMPTZ".equals(nt) || nt.startsWith("TIMESTAMPTZ(")
                || (nt.startsWith("TIMESTAMP") && nt.contains("TIME ZONE"))) {
            String prec = extractTemporalPrecision(c, nt);
            if (isMysql) {
                return "DATETIME" + prec;
            }
            return "TIMESTAMP" + prec + " WITH TIME ZONE";
        }

        // 13. DATE vs TIMESTAMP / DATETIME (preserve Oracle DATE time-of-day on MySQL as DATETIME; preserve pure PG/H2/MySQL DATE!)
        if (ct == CanonicalType.DATE || ("DATE".equals(nt) && ct != CanonicalType.TIMESTAMP)) {
            if (isOracle) {
                return "DATE";
            }
            if (isMysql) {
                return "DATE";
            }
            if ("POSTGRESQL".equals(uDb) && "POSTGRESQL".equals(normSrc)) {
                return "DATE";
            }
            if (isH2 && ("H2".equals(normSrc) || "POSTGRESQL".equals(normSrc) || "MYSQL".equals(normSrc))) {
                return "DATE";
            }
            return "TIMESTAMP";
        }
        if (ct == CanonicalType.TIMESTAMP || "DATE".equals(nt) || nt.startsWith("TIMESTAMP")
                || "DATETIME".equals(nt) || nt.startsWith("DATETIME(")) {
            String prec = extractTemporalPrecision(c, nt);
            if (isOracle) {
                return ("DATE".equals(nt) && "ORACLE".equals(normSrc)) ? "DATE" : ("TIMESTAMP" + prec);
            }
            if (isMysql) {
                return "DATETIME" + prec;
            }
            return "TIMESTAMP" + prec;
        }

        // 14. TIME(p)
        if (ct == CanonicalType.TIME || "TIME".equals(nt) || nt.startsWith("TIME(")
                || (nt.startsWith("TIME ") && !nt.startsWith("TIMESTAMP"))) {
            String prec = extractTemporalPrecision(c, nt);
            return isOracle ? "VARCHAR2(16)" : ("TIME" + prec);
        }

        // 15. Floating-point types: handle 64-bit Oracle FLOAT(p>24)/FLOAT and DM8 FLOAT BEFORE 32-bit REAL!
        boolean isExplicitFloat32 = "BINARY_FLOAT".equals(nt) || "FLOAT4".equals(nt) || "REAL".equals(nt);
        boolean isFloatKeyword = "FLOAT".equals(nt) || nt.startsWith("FLOAT(");
        if (isFloatKeyword && !isExplicitFloat32) {
            int fp = c.getPrecision() > 0 ? c.getPrecision() : extractLengthFromNativeType(nt);
            boolean isDoublePrec = fp > 24
                    || (fp == 0 && ("ORACLE".equals(normSrc) || "DM8".equals(normSrc) || ct == CanonicalType.DOUBLE));
            if (isDoublePrec) {
                if (isOracle) return "BINARY_DOUBLE";
                if (isMysql) return "DOUBLE";
                return "DOUBLE PRECISION";
            }
        }
        if (isExplicitFloat32 || ct == CanonicalType.FLOAT) {
            if (isOracle) {
                return "BINARY_FLOAT";
            }
            if (isMysql) {
                return "FLOAT";
            }
            return "REAL";
        }
        if (ct == CanonicalType.DOUBLE || "BINARY_DOUBLE".equals(nt) || "FLOAT8".equals(nt)
                || nt.startsWith("DOUBLE") || isFloatKeyword) {
            if (isOracle) {
                return "BINARY_DOUBLE";
            }
            if (isMysql) {
                return "DOUBLE";
            }
            return "DOUBLE PRECISION";
        }

        // 16. Exact numeric & integer types (using exact integer token check instead of nt.contains("INT"))
        if (ct == CanonicalType.INT || ct == CanonicalType.BIGINT || ct == CanonicalType.DECIMAL
                || nt.startsWith("NUMBER") || nt.startsWith("DEC") || nt.startsWith("NUMERIC")
                || isIntegerNativeType(nt)) {
            int p = c.getPrecision();
            int s = c.getScale();
            String decType = (isDm || isOracle) ? "NUMBER" : (isMysql ? "DECIMAL" : "NUMERIC");
            // Unbounded NUMERIC/NUMBER sentinels: PG JDBC 131089, H2 JDBC 100000, Oracle scale=-127
            if (s == -127 || p >= 1000) {
                return isMysql ? "DECIMAL(38,8)" : decType;
            }
            if (s < 0) {
                // Negative scale (e.g. Oracle NUMBER(10, -2)) is unsupported in PG/openGauss and strict DM8
                return isMysql ? "DECIMAL(38,0)" : decType;
            }
            // Native / canonical integer types (s == 0): never downgrade H2 BIGINT (precision=64 bit width) or INT (precision=32) to NUMERIC(38,0)
            boolean isNativeBigInt = "BIGINT".equals(nt) || "INT8".equals(nt) || nt.startsWith("BIGINT(") || nt.startsWith("BIGINT ")
                    || "BIGSERIAL".equals(nt) || "SERIAL8".equals(nt);
            boolean isNativeInt = "INT".equals(nt) || "INTEGER".equals(nt) || "INT4".equals(nt)
                    || nt.startsWith("INT(") || nt.startsWith("INT ") || nt.startsWith("INTEGER(") || nt.startsWith("INTEGER ")
                    || "SERIAL".equals(nt) || "SERIAL4".equals(nt) || "MEDIUMINT".equals(nt)
                    || nt.startsWith("MEDIUMINT(") || nt.startsWith("MEDIUMINT ");
            if (s == 0) {
                if (isNativeBigInt || ct == CanonicalType.BIGINT) {
                    if (isUnsigned) {
                        if (isMysql) return "BIGINT UNSIGNED";
                        return (isDm || isOracle) ? "NUMBER(20)" : "NUMERIC(20,0)";
                    }
                    return isOracle ? "NUMBER(19)" : "BIGINT";
                }
                if (isNativeInt || ct == CanonicalType.INT) {
                    if (isUnsigned) {
                        if (isMysql) return "INT UNSIGNED";
                        return isOracle ? "NUMBER(10)" : "BIGINT";
                    }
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

        // 17. String / VARCHAR / CHAR / NCHAR
        // Homogeneous PG / openGauss / GaussDB fixed-length character fidelity (BPCHAR / CHAR / CHARACTER / NCHAR -> CHAR(n) / BPCHAR)
        if (isPgLike(srcDbType) && isPgLike(tgtDbType) && isFixedCharNativeType(nt)) {
            int rawLen = c.getCharLength() > 0 ? c.getCharLength() : c.getLength();
            if (rawLen <= 0) {
                rawLen = extractLengthFromNativeType(nt);
            }
            if (rawLen > 0 && rawLen < PG_UNBOUNDED_VARCHAR_SENTINEL) {
                return "CHAR(" + rawLen + ")";
            }
            return "BPCHAR";
        }
        int baseLen = c.getCharLength() > 0 ? c.getCharLength() : c.getLength();
        if (baseLen <= 0) {
            baseLen = extractLengthFromNativeType(nt);
        }
        // Guard PG unbounded varchar / bpchar sentinel (>= 10485760 or Integer.MAX_VALUE)
        if (baseLen >= PG_UNBOUNDED_VARCHAR_SENTINEL) {
            if (isDm) {
                return isKeyOrIndexed ? "VARCHAR2(8188)" : "CLOB";
            }
            if (isOracle) {
                return isKeyOrIndexed ? "VARCHAR2(4000)" : "CLOB";
            }
            if (isMysql) {
                return isKeyOrIndexed ? "VARCHAR(768)" : "LONGTEXT";
            }
            return isKeyOrIndexed ? "VARCHAR(10000)" : "TEXT";
        }
        if (baseLen <= 0) baseLen = 255;
        boolean charSemantic = "C".equalsIgnoreCase(c.getCharUsed())
                || nt.startsWith("NCHAR") || nt.startsWith("NVARCHAR")
                || nt.contains(" CHAR)");
        if (isDm) {
            // DM8 VARCHAR2 defaults to UTF-8 BYTE semantics: Oracle CHAR-semantic columns need 3 bytes per Chinese char;
            // cap at 8188 for PK/indexed columns to prevent illegal CLOB keys.
            double effScale = charSemantic ? Math.max(varcharScale, 3.0) : varcharScale;
            int scaled = (int) Math.ceil(baseLen * effScale);
            if (scaled > 8188) {
                return isKeyOrIndexed ? "VARCHAR2(8188)" : "CLOB";
            }
            return "VARCHAR2(" + Math.max(1, scaled) + ")";
        } else if (isOracle) {
            // Oracle VARCHAR2 max 4000 bytes (standard mode)
            double effScale = charSemantic ? Math.max(varcharScale, 3.0) : varcharScale;
            int scaled = (int) Math.ceil(baseLen * effScale);
            if (scaled > 4000) {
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
        return buildIndexDdls(targetSchema, tgtTable, prefix, indexes, null, tgtDbType, quoter, casePolicy);
    }

    static List<String> buildIndexDdls(String targetSchema, String tgtTable, String prefix,
                                       List<MetadataService.SecondaryIndexMeta> indexes, String srcDbType,
                                       String tgtDbType, SqlQuoter quoter, String casePolicy) {
        List<String> ddls = new ArrayList<String>();
        String qualifiedTgt = quoter.qualifyTable(targetSchema, tgtTable);
        String normSrc = srcDbType != null && !srcDbType.trim().isEmpty() ? normalizeDbType(srcDbType) : "";
        String normDb = normalizeDbType(tgtDbType);
        boolean qualifyIdxWithSchema = ("DM8".equals(normDb) || "ORACLE".equals(normDb) || "H2".equals(normDb))
                && targetSchema != null && !targetSchema.trim().isEmpty();
        boolean disambiguateMysqlIdx = "MYSQL".equals(normSrc) && !"MYSQL".equals(normDb)
                && tgtTable != null && !tgtTable.trim().isEmpty();
        int maxIdxBytes = "ORACLE".equals(normDb) ? 30
                : (("OPENGAUSS".equals(normDb) || "POSTGRESQL".equals(normDb)) ? 63 : 60);

        for (MetadataService.SecondaryIndexMeta idx : indexes) {
            if (idx.getColumns().isEmpty()) continue;
            String baseIdxName;
            if (disambiguateMysqlIdx) {
                String tblTrim = tgtTable.trim();
                String rawSrcIdx = idx.getName();
                if (rawSrcIdx.toLowerCase().startsWith(tblTrim.toLowerCase() + "_")) {
                    baseIdxName = rawSrcIdx;
                } else {
                    baseIdxName = tblTrim + "_" + rawSrcIdx;
                }
            } else {
                baseIdxName = (prefix != null && !prefix.isEmpty() ? prefix : "") + idx.getName();
            }
            String casedIdxName = applyCaseStatic(baseIdxName, casePolicy);
            String idxName = truncateIdentifierByUtf8Bytes(
                    casedIdxName,
                    (tgtTable != null ? tgtTable : "") + ":" + baseIdxName,
                    maxIdxBytes,
                    casePolicy);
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

    static String truncateIdentifierByUtf8Bytes(String name, String hashSeed, int maxBytes, String casePolicy) {
        if (name == null) {
            return "";
        }
        byte[] utf8 = name.getBytes(StandardCharsets.UTF_8);
        if (utf8.length <= maxBytes) {
            return name;
        }
        // Deterministic 8-hex CRC32 suffix ("_" + 8 hex = 9 ASCII bytes) prevents cross-table truncation collisions
        String suffix = "_" + applyCaseStatic(shortHash8(hashSeed != null ? hashSeed : name), casePolicy);
        int prefixBudget = Math.max(1, maxBytes - suffix.getBytes(StandardCharsets.UTF_8).length);
        StringBuilder sb = new StringBuilder();
        int usedBytes = 0;
        for (int i = 0; i < name.length(); ) {
            int cp = name.codePointAt(i);
            int charCount = Character.charCount(cp);
            String piece = name.substring(i, i + charCount);
            int pieceBytes = piece.getBytes(StandardCharsets.UTF_8).length;
            if (usedBytes + pieceBytes > prefixBudget) {
                break;
            }
            sb.append(piece);
            usedBytes += pieceBytes;
            i += charCount;
        }
        return sb.append(suffix).toString();
    }

    private static String shortHash8(String input) {
        CRC32 crc = new CRC32();
        crc.update(input.getBytes(StandardCharsets.UTF_8));
        return String.format("%08x", crc.getValue());
    }

    static List<MetadataService.SecondaryIndexMeta> filterOutPkIndexes(
            List<MetadataService.SecondaryIndexMeta> list, Set<String> pkLower) {
        if (pkLower == null || pkLower.isEmpty()) {
            return filterOutPkIndexesOrdered(list, Collections.<String>emptyList(), true);
        }
        boolean preserveOrder = (pkLower instanceof LinkedHashSet) || pkLower.size() <= 1;
        return filterOutPkIndexesOrdered(list, new ArrayList<String>(pkLower), preserveOrder);
    }

    static List<MetadataService.SecondaryIndexMeta> filterOutPkIndexes(
            List<MetadataService.SecondaryIndexMeta> list, List<String> pkColsOrdered) {
        return filterOutPkIndexesOrdered(list, pkColsOrdered != null ? pkColsOrdered : Collections.<String>emptyList(), true);
    }

    private static List<MetadataService.SecondaryIndexMeta> filterOutPkIndexesOrdered(
            List<MetadataService.SecondaryIndexMeta> list, List<String> pkCols, boolean compareInOrder) {
        List<MetadataService.SecondaryIndexMeta> res = new ArrayList<MetadataService.SecondaryIndexMeta>();
        if (list == null || list.isEmpty()) {
            return res;
        }
        List<String> pkLowerList = new ArrayList<String>(pkCols.size());
        Set<String> pkLowerSet = new HashSet<String>(pkCols.size() * 2);
        for (String p : pkCols) {
            if (p != null && !p.trim().isEmpty()) {
                String lp = p.toLowerCase();
                pkLowerList.add(lp);
                pkLowerSet.add(lp);
            }
        }
        for (MetadataService.SecondaryIndexMeta im : list) {
            if (im == null || im.getName() == null || im.getColumns().isEmpty()) {
                continue;
            }
            String upperName = im.getName().toUpperCase();
            // Do NOT blanket-skip DM8 INDEX3355* indexes because DM8 also uses INDEX3355* for non-PK unique/secondary indexes;
            // PK indexes are excluded via exact PK constraint index_name in MetadataService and PK column matching below.
            if (upperName.equals("PRIMARY") || upperName.startsWith("PRIMARY_KEY_")) {
                continue;
            }
            if (!pkLowerList.isEmpty() && im.isUnique() && im.getColumns().size() == pkLowerList.size()) {
                boolean sameAsPk = true;
                if (compareInOrder) {
                    for (int i = 0; i < im.getColumns().size(); i++) {
                        String c = im.getColumns().get(i);
                        if (c == null || !pkLowerList.get(i).equals(c.toLowerCase())) {
                            sameAsPk = false;
                            break;
                        }
                    }
                } else {
                    for (String c : im.getColumns()) {
                        if (c == null || !pkLowerSet.contains(c.toLowerCase())) {
                            sameAsPk = false;
                            break;
                        }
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

    private static String escapeMysqlStringStatic(String s) {
        return s.replace("\\", "\\\\").replace("'", "''");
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
        boolean inEscapeQuote = false;
        boolean inDoubleQuote = false;
        boolean inBacktick = false;
        int i = 0;
        while (i < len) {
            char c = sql.charAt(i);
            if (inSingleQuote) {
                if (inEscapeQuote && c == '\\') {
                    i += (i + 1 < len) ? 2 : 1;
                    continue;
                }
                if (c == '\'') {
                    if (i + 1 < len && sql.charAt(i + 1) == '\'') {
                        i += 2;
                        continue;
                    }
                    inSingleQuote = false;
                    inEscapeQuote = false;
                }
                i++;
                continue;
            }
            if (inDoubleQuote) {
                if (c == '"') {
                    if (i + 1 < len && sql.charAt(i + 1) == '"') {
                        i += 2;
                        continue;
                    }
                    inDoubleQuote = false;
                }
                i++;
                continue;
            }
            if (inBacktick) {
                if (c == '`') {
                    if (i + 1 < len && sql.charAt(i + 1) == '`') {
                        i += 2;
                        continue;
                    }
                    inBacktick = false;
                }
                i++;
                continue;
            }
            if (c == '\'') {
                inSingleQuote = true;
                inEscapeQuote = i > 0
                        && (sql.charAt(i - 1) == 'E' || sql.charAt(i - 1) == 'e')
                        && (i == 1 || !isIdentPart(sql.charAt(i - 2)));
                i++;
                continue;
            }
            if (c == '"') {
                inDoubleQuote = true;
                i++;
                continue;
            }
            if (c == '`') {
                inBacktick = true;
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
                int depth = 1;
                i += 2;
                while (i < len && depth > 0) {
                    if (sql.charAt(i) == '/' && i + 1 < len && sql.charAt(i + 1) == '*') {
                        depth++;
                        i += 2;
                    } else if (sql.charAt(i) == '*' && i + 1 < len && sql.charAt(i + 1) == '/') {
                        depth--;
                        i += 2;
                    } else {
                        i++;
                    }
                }
                if (depth > 0) {
                    break;
                }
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
