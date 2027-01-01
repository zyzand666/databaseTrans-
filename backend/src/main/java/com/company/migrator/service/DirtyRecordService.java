package com.company.migrator.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.company.migrator.common.BizException;
import com.company.migrator.common.ErrorCode;
import com.company.migrator.common.SnowflakeIdGenerator;
import com.company.migrator.controller.OverviewController;
import com.company.migrator.datasource.DynamicDataSourceManager;
import com.company.migrator.dto.TableSequenceConfig;
import com.company.migrator.dto.dsl.MappingJobDsl;
import com.company.migrator.engine.SequenceBlockAllocator;
import com.company.migrator.engine.TableSequenceManager;
import com.company.migrator.engine.TargetLookupCache;
import com.company.migrator.engine.TransformEngine;
import com.company.migrator.entity.MigDatasource;
import com.company.migrator.entity.MigDirtyRecord;
import com.company.migrator.entity.MigExecBatch;
import com.company.migrator.entity.MigExecJobRun;
import com.company.migrator.entity.MigMappingJob;
import com.company.migrator.entity.MigProject;
import com.company.migrator.mapper.MigDirtyRecordMapper;
import com.company.migrator.mapper.MigExecBatchMapper;
import com.company.migrator.mapper.MigExecJobRunMapper;
import com.company.migrator.mapper.MigMappingJobMapper;
import com.company.migrator.spi.DbDialect;
import com.company.migrator.spi.DialectRegistry;
import com.company.migrator.spi.TableWriteSession;
import com.company.migrator.spi.model.CanonicalType;
import com.company.migrator.spi.model.ColumnMeta;
import com.company.migrator.spi.model.ConvertOptions;
import com.company.migrator.spi.model.RowData;
import com.company.migrator.spi.model.RowSchema;
import com.company.migrator.spi.model.TableMeta;
import com.company.migrator.spi.model.TargetRow;
import com.company.migrator.spi.model.TargetWriteSpec;
import com.company.migrator.spi.model.WriteBatchResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.BufferedWriter;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Closed-loop dirty record query, online fix & retry, batch retry, and CSV export service.
 */
@Slf4j
@Service
public class DirtyRecordService {
    private static final int BULK_CHUNK_SIZE = 500;
    private static final int WRITE_MICRO_BATCH_SIZE = 200;
    private static final int CSV_STREAM_CHUNK_SIZE = 1000;
    private static final int MAX_ERROR_MSG_LEN = 2000;

    private final MigDirtyRecordMapper dirtyMapper;
    private final MigExecBatchMapper batchMapper;
    private final MigExecJobRunMapper jobRunMapper;
    private final ProjectService projectService;
    private final DatasourceService datasourceService;
    private final DynamicDataSourceManager dsManager;
    private final DialectRegistry dialectRegistry;
    private final MetadataService metadataService;
    private final ObjectMapper objectMapper;

    @Autowired(required = false)
    private MigMappingJobMapper mappingJobMapper;

    @Autowired(required = false)
    private DictService dictService;

    @Autowired(required = false)
    private SnowflakeIdGenerator snowflakeIdGenerator;

    @Autowired(required = false)
    private ObjectProvider<OverviewController> overviewControllerProvider;

    public DirtyRecordService(MigDirtyRecordMapper dirtyMapper,
                              MigExecBatchMapper batchMapper,
                              MigExecJobRunMapper jobRunMapper,
                              ProjectService projectService,
                              DatasourceService datasourceService,
                              DynamicDataSourceManager dsManager,
                              DialectRegistry dialectRegistry,
                              MetadataService metadataService,
                              ObjectMapper objectMapper) {
        this.dirtyMapper = dirtyMapper;
        this.batchMapper = batchMapper;
        this.jobRunMapper = jobRunMapper;
        this.projectService = projectService;
        this.datasourceService = datasourceService;
        this.dsManager = dsManager;
        this.dialectRegistry = dialectRegistry;
        this.metadataService = metadataService;
        this.objectMapper = objectMapper;
    }

    public MigDirtyRecord getById(Long id) {
        MigDirtyRecord rec = dirtyMapper.selectById(id);
        if (rec == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "脏数据记录不存在: " + id);
        }
        return rec;
    }

    public List<MigDirtyRecord> listByBatch(Long batchId, String targetTable, String fixStatus, String errorType) {
        // Bounded to 200 rows to protect heap; paginated UI should always use pageByBatch() which excludes CLOBs
        Page<MigDirtyRecord> mpPage = new Page<MigDirtyRecord>(1, 200, false);
        return dirtyMapper.selectPage(mpPage, buildFilterWrapper(batchId, targetTable, fixStatus, errorType)).getRecords();
    }

    public DirtyPageResult pageByBatch(Long batchId, String targetTable, String fixStatus, String errorType,
                                       int page, int pageSize) {
        int safePage = Math.max(1, page);
        int safeSize = Math.max(1, Math.min(pageSize, 200));
        Page<MigDirtyRecord> mpPage = new Page<MigDirtyRecord>(safePage, safeSize);
        LambdaQueryWrapper<MigDirtyRecord> qw = buildFilterWrapper(batchId, targetTable, fixStatus, errorType)
                .select(MigDirtyRecord.class, info ->
                        !"source_row_json".equalsIgnoreCase(info.getColumn())
                                && !"transformed_row_json".equalsIgnoreCase(info.getColumn())
                                && !"fixed_row_json".equalsIgnoreCase(info.getColumn()));
        Page<MigDirtyRecord> res = dirtyMapper.selectPage(mpPage, qw);
        DirtyPageResult out = new DirtyPageResult();
        out.setRecords(res.getRecords());
        out.setTotal(res.getTotal());
        out.setPage(safePage);
        out.setPageSize(safeSize);
        return out;
    }

    /** 聚合统计某批次脏数据的表/错误类型/处理状态分布（单条 SQL GROUP BY，供 AI 快速定位根因）。 */
    public List<Map<String, Object>> summarizeByBatch(Long batchId) {
        List<Map<String, Object>> rows = dirtyMapper.selectMaps(
                new QueryWrapper<MigDirtyRecord>()
                        .select("target_table, error_type, fix_status, COUNT(*) AS cnt, MIN(id) AS sample_id")
                        .eq("batch_id", batchId)
                        .groupBy("target_table", "error_type", "fix_status")
                        .orderByDesc("cnt"));
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        if (rows != null) {
            for (Map<String, Object> r : rows) {
                if (r == null) continue;
                Map<String, Object> item = new LinkedHashMap<String, Object>();
                item.put("targetTable", getMapValIgnoreCase(r, "target_table"));
                item.put("errorType", getMapValIgnoreCase(r, "error_type"));
                item.put("fixStatus", getMapValIgnoreCase(r, "fix_status"));
                Object cntObj = getMapValIgnoreCase(r, "cnt");
                item.put("count", cntObj instanceof Number ? Long.valueOf(((Number) cntObj).longValue()) : Long.valueOf(0L));
                Object sampleIdObj = getMapValIgnoreCase(r, "sample_id");
                if (sampleIdObj != null) item.put("sampleDirtyId", String.valueOf(sampleIdObj));
                out.add(item);
            }
        }
        return out;
    }

    /** 按 (targetTable, errorType) 聚合统计脏数据分布，供前端脏数据工作台一键点击筛选。 */
    public List<DirtyErrorSummaryItem> getErrorSummaryByBatch(Long batchId) {
        List<Map<String, Object>> rows = dirtyMapper.selectMaps(
                new QueryWrapper<MigDirtyRecord>()
                        .select("target_table, error_type, fix_status, COUNT(*) AS cnt")
                        .eq("batch_id", batchId)
                        .groupBy("target_table", "error_type", "fix_status"));
        Map<String, DirtyErrorSummaryItem> grouped = new LinkedHashMap<String, DirtyErrorSummaryItem>();
        if (rows != null) {
            for (Map<String, Object> r : rows) {
                if (r == null) continue;
                Object tblObj = getMapValIgnoreCase(r, "target_table");
                Object errObj = getMapValIgnoreCase(r, "error_type");
                Object stObj = getMapValIgnoreCase(r, "fix_status");
                Object cntObj = getMapValIgnoreCase(r, "cnt");
                String tbl = tblObj != null ? String.valueOf(tblObj) : "UNKNOWN";
                String errType = errObj != null ? String.valueOf(errObj) : "UNKNOWN";
                String st = stObj != null ? String.valueOf(stObj).trim().toUpperCase() : "UNFIXED";
                long cnt = cntObj instanceof Number ? ((Number) cntObj).longValue() : 0L;
                String key = tbl + "||" + errType;
                DirtyErrorSummaryItem item = grouped.get(key);
                if (item == null) {
                    item = new DirtyErrorSummaryItem();
                    item.setTargetTable(tbl);
                    item.setErrorType(errType);
                    grouped.put(key, item);
                }
                item.setTotalCount(item.getTotalCount() + cnt);
                if ("FIXED_RETRY_OK".equals(st)) {
                    item.setFixedCount(item.getFixedCount() + cnt);
                } else if ("IGNORED".equals(st)) {
                    item.setIgnoredCount(item.getIgnoredCount() + cnt);
                } else {
                    item.setPendingCount(item.getPendingCount() + cnt);
                }
            }
        }
        List<DirtyErrorSummaryItem> result = new ArrayList<DirtyErrorSummaryItem>(grouped.values());
        Collections.sort(result, new Comparator<DirtyErrorSummaryItem>() {
            @Override
            public int compare(DirtyErrorSummaryItem a, DirtyErrorSummaryItem b) {
                int c = Long.compare(b.getPendingCount(), a.getPendingCount());
                return c != 0 ? c : Long.compare(b.getTotalCount(), a.getTotalCount());
            }
        });
        return result;
    }

    private static Object getMapValIgnoreCase(Map<String, Object> row, String key) {
        if (row.containsKey(key)) return row.get(key);
        for (Map.Entry<String, Object> e : row.entrySet()) {
            if (e.getKey() != null && e.getKey().equalsIgnoreCase(key)) return e.getValue();
        }
        return null;
    }

    private LambdaQueryWrapper<MigDirtyRecord> buildFilterWrapper(
            Long batchId, String targetTable, String fixStatus, String errorType) {
        LambdaQueryWrapper<MigDirtyRecord> qw = new LambdaQueryWrapper<MigDirtyRecord>()
                .eq(MigDirtyRecord::getBatchId, batchId)
                .orderByDesc(MigDirtyRecord::getId);
        if (targetTable != null && !targetTable.trim().isEmpty()) {
            qw.eq(MigDirtyRecord::getTargetTable, targetTable.trim());
        }
        if (fixStatus != null && !fixStatus.trim().isEmpty()) {
            qw.eq(MigDirtyRecord::getFixStatus, fixStatus.trim().toUpperCase());
        }
        if (errorType != null && !errorType.trim().isEmpty()) {
            qw.eq(MigDirtyRecord::getErrorType, errorType.trim().toUpperCase());
        }
        return qw;
    }

    @SuppressWarnings("unchecked")
    public MigDirtyRecord fixAndRetry(Long dirtyId, Map<String, Object> fixedFields) {
        MigDirtyRecord rec = dirtyMapper.selectById(dirtyId);
        if (rec == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "脏数据记录不存在: " + dirtyId);
        }
        MigExecBatch batch = batchMapper.selectById(rec.getBatchId());
        MigProject project = projectService.getById(batch.getProjectId());
        MigDatasource tgtDs = datasourceService.getEntityRaw(project.getTargetDsId());
        DbDialect tgtDialect = dialectRegistry.get(tgtDs.getDbType());

        String targetSchema = project.getTargetSchema();
        String targetTable = rec.getTargetTable();
        MappingJobDsl.TargetTableSpec matchedTargetSpec = null;
        if (rec.getJobRunId() != null) {
            MigExecJobRun jr = jobRunMapper.selectById(rec.getJobRunId());
            if (jr != null && jr.getDslSnapshotJson() != null) {
                try {
                    MappingJobDsl dsl = objectMapper.readValue(jr.getDslSnapshotJson(), MappingJobDsl.class);
                    matchedTargetSpec = findTargetSpec(dsl, targetTable);
                    if (matchedTargetSpec != null && matchedTargetSpec.getSchema() != null && !matchedTargetSpec.getSchema().trim().isEmpty()) {
                        targetSchema = matchedTargetSpec.getSchema().trim();
                    }
                } catch (Exception ignored) {
                }
            }
        }

        if (fixedFields == null || fixedFields.isEmpty()) {
            throw new BizException(ErrorCode.INVALID_PARAM, "修正数据不能为空");
        }

        // Merge incoming fixedFields onto existing transformed/fixed row so partial patches never wipe unedited columns to NULL
        Map<String, Object> mergedFields = new LinkedHashMap<String, Object>();
        String baseJson = (rec.getFixedRowJson() != null && !rec.getFixedRowJson().trim().isEmpty())
                ? rec.getFixedRowJson() : rec.getTransformedRowJson();
        if (baseJson != null && !baseJson.trim().isEmpty() && !"{}".equals(baseJson.trim())) {
            try {
                Map<String, Object> baseMap = objectMapper.readValue(baseJson, Map.class);
                if (baseMap != null) {
                    mergedFields.putAll(baseMap);
                }
            } catch (Exception ignored) {
            }
        }
        Map<String, String> existingKeyByLower = new HashMap<String, String>();
        for (String k : mergedFields.keySet()) {
            existingKeyByLower.put(k.toLowerCase(), k);
        }
        for (Map.Entry<String, Object> e : fixedFields.entrySet()) {
            String canonicalKey = existingKeyByLower.get(e.getKey().toLowerCase());
            if (canonicalKey != null) {
                mergedFields.put(canonicalKey, e.getValue());
            } else {
                mergedFields.put(e.getKey(), e.getValue());
            }
        }

        TableMeta tm = metadataService.inspectTable(tgtDs.getId(), targetSchema, targetTable);
        try (Connection conn = dsManager.getConnection(tgtDs)) {
            Map<String, ColumnMeta> colMap = new HashMap<String, ColumnMeta>();
            for (ColumnMeta c : tm.getColumns()) {
                colMap.put(c.getName().toLowerCase(), c);
            }

            List<ColumnMeta> writeCols = new ArrayList<ColumnMeta>();
            List<Object> values = new ArrayList<Object>();
            ConvertOptions opt = new ConvertOptions();
            opt.setStripNul(true);
            opt.setOnExceedLen("ERROR");

            for (Map.Entry<String, Object> e : mergedFields.entrySet()) {
                ColumnMeta cm = colMap.get(e.getKey().toLowerCase());
                if (cm != null) {
                    writeCols.add(cm);
                    values.add(tgtDialect.typeMapper().convertForTarget(e.getValue(), cm, opt));
                }
            }
            if (writeCols.isEmpty()) {
                throw new BizException(ErrorCode.INVALID_PARAM, "修正字段未匹配目标表列: " + targetTable);
            }

            TargetWriteSpec spec = buildReplayWriteSpec(targetSchema, targetTable, writeCols, tm, matchedTargetSpec, 1);

            final List<String> writeErrs = new ArrayList<String>();
            try (TableWriteSession session = tgtDialect.bulkWriter().openSession(conn, spec)) {
                TargetRow row = new TargetRow(rec.getSourcePk(), mergedFields, values.toArray());
                WriteBatchResult res = session.writeBatch(Collections.singletonList(row),
                        (tbl, r, stage, errType, errMsg) -> writeErrs.add(errMsg));
                boolean skipDup = "SKIP_DUPLICATE".equalsIgnoreCase(spec.getWriteMode());
                if (!writeErrs.isEmpty() || (!skipDup && res.getWrittenCount() == 0)) {
                    throw new BizException(ErrorCode.ENGINE_ERR,
                            "重写目标库失败: " + (writeErrs.isEmpty() ? "未写入任何行" : writeErrs.get(0)));
                }
            }

            rec.setFixedRowJson(objectMapper.writeValueAsString(mergedFields));
            rec.setFixStatus("FIXED_RETRY_OK");
            dirtyMapper.updateById(rec);
            invalidateOverviewCache();
            return rec;
        } catch (BizException be) {
            throw be;
        } catch (Exception e) {
            throw new BizException(ErrorCode.ENGINE_ERR, "脏数据修复重试失败: " + e.getMessage(), e);
        }
    }

    public MigDirtyRecord ignoreRecord(Long dirtyId) {
        MigDirtyRecord rec = dirtyMapper.selectById(dirtyId);
        if (rec == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "脏数据记录不存在: " + dirtyId);
        }
        rec.setFixStatus("IGNORED");
        dirtyMapper.updateById(rec);
        invalidateOverviewCache();
        return rec;
    }

    public int batchIgnore(Long batchId, List<Long> ids) {
        if (batchId == null || ids == null || ids.isEmpty()) {
            return 0;
        }
        List<Long> uniqueIds = deduplicateIds(ids);
        if (uniqueIds.isEmpty()) {
            return 0;
        }
        int ignored = 0;
        for (int i = 0; i < uniqueIds.size(); i += BULK_CHUNK_SIZE) {
            List<Long> chunk = uniqueIds.subList(i, Math.min(uniqueIds.size(), i + BULK_CHUNK_SIZE));
            ignored += dirtyMapper.update(null,
                    new LambdaUpdateWrapper<MigDirtyRecord>()
                            .set(MigDirtyRecord::getFixStatus, "IGNORED")
                            .eq(MigDirtyRecord::getBatchId, batchId)
                            .in(MigDirtyRecord::getId, chunk)
                            .eq(MigDirtyRecord::getFixStatus, "UNFIXED"));
        }
        if (ignored > 0) {
            invalidateOverviewCache();
        }
        return ignored;
    }

    public RetrySummary batchRetry(Long batchId, List<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return new RetrySummary();
        }
        return retryRecordsChunked(batchId, ids);
    }

    public RetrySummary retryAllUnfixed(Long batchId) {
        return retryRecordsChunked(batchId, null);
    }

    private RetrySummary retryRecordsChunked(Long batchId, List<Long> specificIds) {
        MigExecBatch batch = batchMapper.selectById(batchId);
        if (batch == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "迁移批次不存在: " + batchId);
        }
        MigProject project = projectService.getById(batch.getProjectId());
        MigDatasource tgtDs = datasourceService.getEntityRaw(project.getTargetDsId());
        DbDialect tgtDialect = dialectRegistry.get(tgtDs.getDbType());

        RetrySummary summary = new RetrySummary();
        Map<Long, MappingJobDsl> dslCache = new HashMap<Long, MappingJobDsl>();
        Set<Long> loadedJobRunIds = new HashSet<Long>();
        Map<String, TableMeta> tableMetaCache = new HashMap<String, TableMeta>();
        ConvertOptions convertOpt = new ConvertOptions();
        convertOpt.setStripNul(true);
        convertOpt.setOnExceedLen("ERROR");

        if (specificIds != null) {
            List<Long> uniqueIds = deduplicateIds(specificIds);
            for (int i = 0; i < uniqueIds.size(); i += BULK_CHUNK_SIZE) {
                List<Long> idChunk = uniqueIds.subList(i, Math.min(uniqueIds.size(), i + BULK_CHUNK_SIZE));
                List<MigDirtyRecord> records = dirtyMapper.selectList(
                        new LambdaQueryWrapper<MigDirtyRecord>()
                                .select(MigDirtyRecord::getId, MigDirtyRecord::getBatchId,
                                        MigDirtyRecord::getJobRunId, MigDirtyRecord::getTargetTable,
                                        MigDirtyRecord::getSourcePk, MigDirtyRecord::getTransformedRowJson,
                                        MigDirtyRecord::getFixedRowJson, MigDirtyRecord::getSourceRowJson)
                                .eq(MigDirtyRecord::getBatchId, batchId)
                                .in(MigDirtyRecord::getId, idChunk)
                                .eq(MigDirtyRecord::getFixStatus, "UNFIXED")
                                .orderByAsc(MigDirtyRecord::getId));
                if (records != null && !records.isEmpty()) {
                    processRetryChunk(batchId, project, tgtDs, tgtDialect, records,
                            dslCache, loadedJobRunIds, tableMetaCache, convertOpt, summary);
                }
            }
        } else {
            Long lastId = null;
            while (true) {
                Page<MigDirtyRecord> page = new Page<MigDirtyRecord>(1, BULK_CHUNK_SIZE, false);
                LambdaQueryWrapper<MigDirtyRecord> qw = new LambdaQueryWrapper<MigDirtyRecord>()
                        .select(MigDirtyRecord::getId, MigDirtyRecord::getBatchId,
                                MigDirtyRecord::getJobRunId, MigDirtyRecord::getTargetTable,
                                MigDirtyRecord::getSourcePk, MigDirtyRecord::getTransformedRowJson,
                                MigDirtyRecord::getFixedRowJson, MigDirtyRecord::getSourceRowJson)
                        .eq(MigDirtyRecord::getBatchId, batchId)
                        .eq(MigDirtyRecord::getFixStatus, "UNFIXED")
                        .orderByAsc(MigDirtyRecord::getId);
                if (lastId != null) {
                    qw.gt(MigDirtyRecord::getId, lastId);
                }
                List<MigDirtyRecord> records = dirtyMapper.selectPage(page, qw).getRecords();
                if (records == null || records.isEmpty()) {
                    break;
                }
                lastId = records.get(records.size() - 1).getId();
                processRetryChunk(batchId, project, tgtDs, tgtDialect, records,
                        dslCache, loadedJobRunIds, tableMetaCache, convertOpt, summary);
                if (records.size() < BULK_CHUNK_SIZE) {
                    break;
                }
            }
        }
        if (summary.getSuccess() > 0) {
            invalidateOverviewCache();
        }
        return summary;
    }

    @SuppressWarnings("unchecked")
    private void processRetryChunk(Long batchId,
                                   MigProject project,
                                   MigDatasource tgtDs,
                                   DbDialect tgtDialect,
                                   List<MigDirtyRecord> chunk,
                                   Map<Long, MappingJobDsl> dslCache,
                                   Set<Long> loadedJobRunIds,
                                   Map<String, TableMeta> tableMetaCache,
                                   ConvertOptions convertOpt,
                                   RetrySummary summary) {
        summary.setTotal(summary.getTotal() + chunk.size());

        // 1. Batch-load any unseen job runs once per chunk and cache parsed MappingJobDsl
        Set<Long> missingJobRunIds = new LinkedHashSet<Long>();
        for (MigDirtyRecord rec : chunk) {
            if (rec.getJobRunId() != null && !loadedJobRunIds.contains(rec.getJobRunId())) {
                missingJobRunIds.add(rec.getJobRunId());
            }
        }
        if (!missingJobRunIds.isEmpty()) {
            List<MigExecJobRun> jobRuns = jobRunMapper.selectBatchIds(missingJobRunIds);
            if (jobRuns != null) {
                for (MigExecJobRun jr : jobRuns) {
                    if (jr.getDslSnapshotJson() != null && !jr.getDslSnapshotJson().trim().isEmpty()) {
                        try {
                            dslCache.put(jr.getId(), objectMapper.readValue(jr.getDslSnapshotJson(), MappingJobDsl.class));
                        } catch (Exception ignored) {
                        }
                    }
                }
            }
            loadedJobRunIds.addAll(missingJobRunIds);
        }

        // 2. Resolve target (schema, table) per record and pre-warm missing TableMeta via batch catalog query
        Map<Long, String> resolvedSchemaByRec = new HashMap<Long, String>(chunk.size());
        Map<String, Set<String>> missingTablesBySchema = new LinkedHashMap<String, Set<String>>();
        for (MigDirtyRecord rec : chunk) {
            String targetTable = rec.getTargetTable();
            if (targetTable == null || targetTable.trim().isEmpty()) {
                continue;
            }
            String targetSchema = resolveTargetSchema(project, rec, dslCache);
            resolvedSchemaByRec.put(rec.getId(), targetSchema);
            String metaKey = tableCacheKey(targetSchema, targetTable);
            if (!tableMetaCache.containsKey(metaKey)) {
                String schemaKey = targetSchema != null ? targetSchema : "";
                missingTablesBySchema.computeIfAbsent(schemaKey, k -> new LinkedHashSet<String>())
                        .add(targetTable.trim());
            }
        }
        for (Map.Entry<String, Set<String>> entry : missingTablesBySchema.entrySet()) {
            String schema = entry.getKey().isEmpty() ? null : entry.getKey();
            Map<String, TableMeta> fetched = metadataService.inspectTablesBatch(tgtDs.getId(), schema, entry.getValue());
            for (String tbl : entry.getValue()) {
                TableMeta tm = fetched.get(tbl);
                tableMetaCache.put(tableCacheKey(schema, tbl), tm);
            }
        }

        // 3. Parse JSON & convert values, grouping valid rows by targetTable -> column signature
        List<Long> succeededIds = new ArrayList<Long>();
        Map<Long, String> failedErrors = new LinkedHashMap<Long, String>();
        Map<String, TableRetryGroup> groupsByTable = new LinkedHashMap<String, TableRetryGroup>();

        for (MigDirtyRecord rec : chunk) {
            String targetTable = rec.getTargetTable();
            if (targetTable == null || targetTable.trim().isEmpty()) {
                failedErrors.put(rec.getId(), "目标表名为空");
                continue;
            }
            String targetSchema = resolvedSchemaByRec.get(rec.getId());
            TableMeta tm = tableMetaCache.get(tableCacheKey(targetSchema, targetTable));
            if (tm == null || tm.getColumns() == null || tm.getColumns().isEmpty()) {
                failedErrors.put(rec.getId(), "无法获取目标表结构: " + targetTable);
                continue;
            }
            String json = (rec.getFixedRowJson() != null && !rec.getFixedRowJson().trim().isEmpty())
                    ? rec.getFixedRowJson() : rec.getTransformedRowJson();
            if (json == null || json.trim().isEmpty() || "{}".equals(json.trim())) {
                failedErrors.put(rec.getId(), "缺少可重放的字段数据");
                continue;
            }

            Map<String, Object> rowMap;
            try {
                rowMap = objectMapper.readValue(json, Map.class);
            } catch (Exception ex) {
                failedErrors.put(rec.getId(), "JSON 解析失败: " + ex.getMessage());
                continue;
            }
            if (rowMap == null || rowMap.isEmpty()) {
                failedErrors.put(rec.getId(), "缺少可重放的字段数据");
                continue;
            }

            Map<String, Object> lowerValMap = new HashMap<String, Object>(rowMap.size() * 2);
            for (Map.Entry<String, Object> e : rowMap.entrySet()) {
                if (e.getKey() != null) {
                    lowerValMap.put(e.getKey().toLowerCase(), e.getValue());
                }
            }

            List<ColumnMeta> writeCols = new ArrayList<ColumnMeta>();
            List<Object> convertedVals = new ArrayList<Object>();
            StringBuilder colSig = new StringBuilder();
            String convertErr = null;
            for (ColumnMeta cm : tm.getColumns()) {
                String lowerName = cm.getName().toLowerCase();
                if (!lowerValMap.containsKey(lowerName)) {
                    continue;
                }
                try {
                    Object converted = tgtDialect.typeMapper().convertForTarget(lowerValMap.get(lowerName), cm, convertOpt);
                    writeCols.add(cm);
                    convertedVals.add(converted);
                    if (colSig.length() > 0) {
                        colSig.append(',');
                    }
                    colSig.append(lowerName);
                } catch (Exception ex) {
                    convertErr = "字段[" + cm.getName() + "]类型转换失败: " + ex.getMessage();
                    break;
                }
            }
            if (convertErr != null) {
                failedErrors.put(rec.getId(), convertErr);
                continue;
            }
            if (writeCols.isEmpty()) {
                failedErrors.put(rec.getId(), "修正字段未匹配目标表列: " + targetTable);
                continue;
            }

            MappingJobDsl.TargetTableSpec targetSpec = resolveTargetSpec(rec, dslCache);
            String resolvedWriteMode = resolveReplayWriteMode(targetSpec);
            List<String> pkCols = resolveReplayPkCols(writeCols, tm, targetSpec);
            String tblKey = tableCacheKey(targetSchema, targetTable) + "|" + resolvedWriteMode;
            TableRetryGroup tblGroup = groupsByTable.get(tblKey);
            if (tblGroup == null) {
                tblGroup = new TableRetryGroup(targetSchema, targetTable.trim(), resolvedWriteMode, pkCols);
                groupsByTable.put(tblKey, tblGroup);
            }
            String sigKey = colSig.toString();
            ColumnSignatureGroup sigGroup = tblGroup.byColSignature.get(sigKey);
            if (sigGroup == null) {
                sigGroup = new ColumnSignatureGroup(writeCols, pkCols);
                tblGroup.byColSignature.put(sigKey, sigGroup);
            }
            TargetRow targetRow = new TargetRow(rec.getSourcePk(), rowMap, convertedVals.toArray());
            sigGroup.items.add(new PreparedRetryRow(rec, targetRow));
        }

        // 4. Open ONE target Connection per target table & write micro-batches via TableWriteSession
        for (TableRetryGroup tblGroup : groupsByTable.values()) {
            try (Connection conn = dsManager.getConnection(tgtDs)) {
                for (ColumnSignatureGroup sigGroup : tblGroup.byColSignature.values()) {
                    TargetWriteSpec spec = new TargetWriteSpec();
                    spec.setSchema(tblGroup.schema);
                    spec.setTable(tblGroup.table);
                    spec.setTargetColumns(sigGroup.columns);
                    spec.setPkColumns(sigGroup.pkColumns);
                    spec.setWriteMode(tblGroup.writeMode);
                    spec.setBatchSize(WRITE_MICRO_BATCH_SIZE);

                    try (TableWriteSession session = tgtDialect.bulkWriter().openSession(conn, spec)) {
                        List<PreparedRetryRow> items = sigGroup.items;
                        for (int i = 0; i < items.size(); i += WRITE_MICRO_BATCH_SIZE) {
                            List<PreparedRetryRow> slice = items.subList(i, Math.min(items.size(), i + WRITE_MICRO_BATCH_SIZE));
                            List<TargetRow> batchRows = new ArrayList<TargetRow>(slice.size());
                            final IdentityHashMap<TargetRow, MigDirtyRecord> rowToRec =
                                    new IdentityHashMap<TargetRow, MigDirtyRecord>(slice.size());
                            for (PreparedRetryRow item : slice) {
                                batchRows.add(item.targetRow);
                                rowToRec.put(item.targetRow, item.record);
                            }
                            final Map<Long, String> sliceFailed = new LinkedHashMap<Long, String>();
                            try {
                                session.writeBatch(batchRows, (tbl, row, stage, errType, errMsg) -> {
                                    MigDirtyRecord dr = rowToRec.get(row);
                                    if (dr != null) {
                                        sliceFailed.put(dr.getId(), errMsg != null ? errMsg : errType);
                                    }
                                });
                                for (PreparedRetryRow item : slice) {
                                    Long recId = item.record.getId();
                                    if (sliceFailed.containsKey(recId)) {
                                        failedErrors.put(recId, sliceFailed.get(recId));
                                    } else {
                                        succeededIds.add(recId);
                                    }
                                }
                            } catch (Exception batchEx) {
                                String msg = "批量重放写入异常: " + batchEx.getMessage();
                                for (PreparedRetryRow item : slice) {
                                    failedErrors.put(item.record.getId(), msg);
                                }
                            }
                        }
                    } catch (Exception sessionEx) {
                        String msg = "打开目标写入会话失败: " + sessionEx.getMessage();
                        for (PreparedRetryRow item : sigGroup.items) {
                            failedErrors.put(item.record.getId(), msg);
                        }
                    }
                }
            } catch (Exception connEx) {
                String msg = "连接目标库失败: " + connEx.getMessage();
                for (ColumnSignatureGroup sigGroup : tblGroup.byColSignature.values()) {
                    for (PreparedRetryRow item : sigGroup.items) {
                        failedErrors.put(item.record.getId(), msg);
                    }
                }
            }
        }

        // 5. Batch-update succeeded IDs and failed rows' error_msg
        if (!succeededIds.isEmpty()) {
            for (int i = 0; i < succeededIds.size(); i += BULK_CHUNK_SIZE) {
                List<Long> idSlice = succeededIds.subList(i, Math.min(succeededIds.size(), i + BULK_CHUNK_SIZE));
                dirtyMapper.update(null,
                        new LambdaUpdateWrapper<MigDirtyRecord>()
                                .set(MigDirtyRecord::getFixStatus, "FIXED_RETRY_OK")
                                .eq(MigDirtyRecord::getBatchId, batchId)
                                .in(MigDirtyRecord::getId, idSlice));
            }
        }
        if (!failedErrors.isEmpty()) {
            Map<String, List<Long>> idsByErrMsg = new LinkedHashMap<String, List<Long>>();
            for (Map.Entry<Long, String> e : failedErrors.entrySet()) {
                String msg = truncateError(e.getValue());
                idsByErrMsg.computeIfAbsent(msg, k -> new ArrayList<Long>()).add(e.getKey());
            }
            for (Map.Entry<String, List<Long>> e : idsByErrMsg.entrySet()) {
                List<Long> errIds = e.getValue();
                for (int i = 0; i < errIds.size(); i += BULK_CHUNK_SIZE) {
                    List<Long> idSlice = errIds.subList(i, Math.min(errIds.size(), i + BULK_CHUNK_SIZE));
                    dirtyMapper.update(null,
                            new LambdaUpdateWrapper<MigDirtyRecord>()
                                    .set(MigDirtyRecord::getErrorMsg, e.getKey())
                                    .eq(MigDirtyRecord::getBatchId, batchId)
                                    .in(MigDirtyRecord::getId, idSlice));
                }
            }
        }

        summary.setSuccess(summary.getSuccess() + succeededIds.size());
        summary.setFailed(summary.getFailed() + failedErrors.size());
    }

    private static MappingJobDsl.TargetTableSpec findTargetSpec(MappingJobDsl dsl, String targetTable) {
        if (dsl == null || dsl.getTargets() == null || targetTable == null) return null;
        for (MappingJobDsl.TargetTableSpec ts : dsl.getTargets()) {
            if (ts != null && ts.getTable() != null && ts.getTable().equalsIgnoreCase(targetTable.trim())) {
                return ts;
            }
        }
        return null;
    }

    private MappingJobDsl.TargetTableSpec resolveTargetSpec(MigDirtyRecord rec, Map<Long, MappingJobDsl> dslCache) {
        if (rec == null || rec.getJobRunId() == null) return null;
        return findTargetSpec(dslCache.get(rec.getJobRunId()), rec.getTargetTable());
    }

    private static String resolveReplayWriteMode(MappingJobDsl.TargetTableSpec ts) {
        if (ts != null && ts.getWriteStrategy() != null && ts.getWriteStrategy().getWriteMode() != null
                && !ts.getWriteStrategy().getWriteMode().trim().isEmpty()) {
            String wm = ts.getWriteStrategy().getWriteMode().trim().toUpperCase();
            if ("UPSERT".equals(wm) || "SKIP_DUPLICATE".equals(wm) || "AUTO".equals(wm) || "JDBC_BATCH".equals(wm)) {
                return wm;
            }
            if ("COPY".equals(wm)) {
                return "AUTO";
            }
            return wm;
        }
        return "AUTO";
    }

    private static List<String> resolveReplayPkCols(List<ColumnMeta> writeCols, TableMeta tm, MappingJobDsl.TargetTableSpec ts) {
        List<String> pkCols = new ArrayList<String>();
        if (writeCols != null) {
            for (ColumnMeta c : writeCols) {
                if (c != null && c.isPrimaryKey() && !pkCols.contains(c.getName())) {
                    pkCols.add(c.getName());
                }
            }
        }
        if (pkCols.isEmpty() && tm != null && tm.getPrimaryKeys() != null) {
            for (String pk : tm.getPrimaryKeys()) {
                if (pk != null && !pk.trim().isEmpty() && !pkCols.contains(pk.trim())) {
                    pkCols.add(pk.trim());
                }
            }
        }
        if (pkCols.isEmpty() && ts != null && ts.getPkStrategy() != null
                && ts.getPkStrategy().getPkColumn() != null && !ts.getPkStrategy().getPkColumn().trim().isEmpty()) {
            pkCols.add(ts.getPkStrategy().getPkColumn().trim());
        }
        return pkCols;
    }

    private static TargetWriteSpec buildReplayWriteSpec(String targetSchema, String targetTable,
                                                        List<ColumnMeta> writeCols, TableMeta tm,
                                                        MappingJobDsl.TargetTableSpec ts, int batchSize) {
        TargetWriteSpec spec = new TargetWriteSpec();
        spec.setSchema(targetSchema);
        spec.setTable(targetTable);
        spec.setTargetColumns(writeCols);
        spec.setPkColumns(resolveReplayPkCols(writeCols, tm, ts));
        spec.setWriteMode(resolveReplayWriteMode(ts));
        spec.setBatchSize(batchSize);
        return spec;
    }

    /**
     * Re-runs each dirty record's sourceRowJson through the job's LATEST MappingJobDsl & project dicts
     * via TransformEngine, and replays the newly transformed rows into the target database.
     */
    @SuppressWarnings("unchecked")
    public DirtyBatchReplayResult retransformAndReplay(Long batchId, RetransformReplayReq req) {
        MigExecBatch batch = batchMapper.selectById(batchId);
        if (batch == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "迁移批次不存在: " + batchId);
        }
        MigProject project = projectService.getById(batch.getProjectId());
        MigDatasource srcDs = project.getSourceDsId() != null ? datasourceService.getEntityRaw(project.getSourceDsId()) : null;
        DbDialect srcDialect = srcDs != null ? dialectRegistry.get(srcDs.getDbType()) : null;
        MigDatasource tgtDs = datasourceService.getEntityRaw(project.getTargetDsId());
        DbDialect tgtDialect = dialectRegistry.get(tgtDs.getDbType());

        int limit = (req != null && req.getLimit() != null && req.getLimit() > 0)
                ? Math.min(req.getLimit(), 5000) : 1000;
        List<MigDirtyRecord> targets = queryUnfixedDirtyRecords(
                batchId,
                req != null ? req.getDirtyIds() : null,
                req != null ? req.getTargetTable() : null,
                req != null ? req.getErrorType() : null,
                limit);

        DirtyBatchReplayResult result = new DirtyBatchReplayResult();
        if (targets.isEmpty()) {
            return result;
        }
        result.setAttempted(targets.size());

        // 1. Load jobRuns -> latest MappingJob DSLs
        Set<Long> jobRunIds = new LinkedHashSet<Long>();
        for (MigDirtyRecord r : targets) {
            if (r.getJobRunId() != null) jobRunIds.add(r.getJobRunId());
        }
        Map<Long, MigExecJobRun> jobRunMap = new HashMap<Long, MigExecJobRun>();
        Set<Long> jobIds = new LinkedHashSet<Long>();
        if (!jobRunIds.isEmpty()) {
            List<MigExecJobRun> runs = jobRunMapper.selectBatchIds(jobRunIds);
            if (runs != null) {
                for (MigExecJobRun jr : runs) {
                    jobRunMap.put(jr.getId(), jr);
                    if (jr.getJobId() != null) jobIds.add(jr.getJobId());
                }
            }
        }
        Map<Long, MappingJobDsl> latestDslByJobId = new HashMap<Long, MappingJobDsl>();
        if (mappingJobMapper != null && !jobIds.isEmpty()) {
            List<MigMappingJob> latestJobs = mappingJobMapper.selectBatchIds(jobIds);
            if (latestJobs != null) {
                for (MigMappingJob j : latestJobs) {
                    if (j != null && j.getDslJson() != null && !j.getDslJson().trim().isEmpty()) {
                        try {
                            latestDslByJobId.put(j.getId(), objectMapper.readValue(j.getDslJson(), MappingJobDsl.class));
                        } catch (Exception ignored) {
                        }
                    }
                }
            }
        }
        Map<Long, MappingJobDsl> dslByJobRunId = new HashMap<Long, MappingJobDsl>();
        for (Map.Entry<Long, MigExecJobRun> e : jobRunMap.entrySet()) {
            MigExecJobRun jr = e.getValue();
            MappingJobDsl dsl = jr.getJobId() != null ? latestDslByJobId.get(jr.getJobId()) : null;
            if (dsl == null && jr.getDslSnapshotJson() != null && !jr.getDslSnapshotJson().trim().isEmpty()) {
                try {
                    dsl = objectMapper.readValue(jr.getDslSnapshotJson(), MappingJobDsl.class);
                } catch (Exception ignored) {
                }
            }
            if (dsl != null) {
                dslByJobRunId.put(e.getKey(), dsl);
            }
        }

        // 2. Load latest dicts & TransformEngine
        Map<String, Map<String, String>> dicts = dictService != null
                ? dictService.loadProjectDicts(project.getId()) : Collections.<String, Map<String, String>>emptyMap();
        SnowflakeIdGenerator sf = snowflakeIdGenerator != null ? snowflakeIdGenerator : new SnowflakeIdGenerator(3L);
        TransformEngine engine = new TransformEngine(sf);
        TargetLookupCache lookupCache = new TargetLookupCache(dsManager, tgtDs, tgtDialect, project.getTargetSchema(), "targetSql/targetRow");
        TargetLookupCache sourceLookupCache = (srcDs != null && srcDialect != null)
                ? new TargetLookupCache(dsManager, srcDs, srcDialect, project.getSourceSchema(), "sourceSql/sourceRow")
                : null;
        SequenceBlockAllocator seqAlloc = new SequenceBlockAllocator();
        TableSequenceConfig tableSeqCfg = TableSequenceConfig.fromGlobalConfigJson(project.getGlobalConfigJson(), objectMapper);
        TableSequenceManager tableSeqManager = new TableSequenceManager(
                dsManager, tgtDs, tgtDialect, project.getTargetSchema(), tableSeqCfg, false);
        Map<String, TableMeta> tableMetaCache = new HashMap<String, TableMeta>();

        // Group transformed rows by target table + writeMode + column signature
        Map<String, TableRetryGroup> groupsByTable = new LinkedHashMap<String, TableRetryGroup>();
        Map<Long, String> newTransformedJsonById = new HashMap<Long, String>();
        List<Long> succeededIds = new ArrayList<Long>();
        Map<Long, String> failedErrors = new LinkedHashMap<Long, String>();

        for (MigDirtyRecord rec : targets) {
            MappingJobDsl dsl = rec.getJobRunId() != null ? dslByJobRunId.get(rec.getJobRunId()) : null;
            if (dsl == null || dsl.getTargets() == null || dsl.getTargets().isEmpty()) {
                failedErrors.put(rec.getId(), "无法加载该脏数据关联任务的最新映射规则");
                continue;
            }
            String srcJson = rec.getSourceRowJson();
            if (srcJson == null || srcJson.trim().isEmpty() || "{}".equals(srcJson.trim())) {
                failedErrors.put(rec.getId(), "缺少源端原始行快照 (sourceRowJson)，无法按最新规则重算");
                continue;
            }
            Map<String, Object> srcMap;
            try {
                srcMap = objectMapper.readValue(srcJson, Map.class);
            } catch (Exception ex) {
                failedErrors.put(rec.getId(), "源行 JSON 解析失败: " + ex.getMessage());
                continue;
            }
            if (srcMap == null || srcMap.isEmpty()) {
                failedErrors.put(rec.getId(), "源端原始行快照为空");
                continue;
            }

            // Prepare target column metas for all targets in this DSL
            Map<String, List<ColumnMeta>> targetColMetas = new LinkedHashMap<String, List<ColumnMeta>>();
            MappingJobDsl.TargetTableSpec matchedTs = null;
            String matchedTKey = null;
            TableMeta matchedTm = null;
            String matchedSchema = project.getTargetSchema();
            for (MappingJobDsl.TargetTableSpec ts : dsl.getTargets()) {
                if (ts == null || ts.getTable() == null) continue;
                String tKey = ts.getTargetId() != null ? ts.getTargetId() : ts.getTable();
                String tSchema = (ts.getSchema() != null && !ts.getSchema().trim().isEmpty())
                        ? ts.getSchema().trim() : project.getTargetSchema();
                String metaKey = tableCacheKey(tSchema, ts.getTable());
                TableMeta tm = tableMetaCache.get(metaKey);
                if (tm == null && !tableMetaCache.containsKey(metaKey)) {
                    try {
                        tm = metadataService.inspectTable(tgtDs.getId(), tSchema, ts.getTable());
                    } catch (Exception ignored) {
                    }
                    tableMetaCache.put(metaKey, tm);
                }
                if (tm != null && tm.getColumns() != null) {
                    targetColMetas.put(tKey, tm.getColumns());
                } else {
                    targetColMetas.put(tKey, Collections.<ColumnMeta>emptyList());
                }
                if (matchedTs == null && rec.getTargetTable() != null && ts.getTable().equalsIgnoreCase(rec.getTargetTable().trim())) {
                    matchedTs = ts;
                    matchedTKey = tKey;
                    matchedTm = tm;
                    matchedSchema = tSchema;
                }
            }
            if (matchedTs == null || matchedTm == null) {
                failedErrors.put(rec.getId(), "最新映射规则中未找到目标表: " + rec.getTargetTable());
                continue;
            }

            List<String> srcColNames = new ArrayList<String>(srcMap.keySet());
            List<CanonicalType> srcColTypes = new ArrayList<CanonicalType>(srcColNames.size());
            RowData rowData = new RowData(srcColNames.size());
            for (int i = 0; i < srcColNames.size(); i++) {
                srcColTypes.add(CanonicalType.STRING);
                rowData.set(i, srcMap.get(srcColNames.get(i)));
            }
            RowSchema rowSchema = new RowSchema(srcColNames, srcColTypes);
            TransformEngine.TransformContext tCtx = new TransformEngine.TransformContext(
                    seqAlloc.newShardSequenceView(), dicts, null, lookupCache, sourceLookupCache, tableSeqManager);

            try {
                TransformEngine.PreparedTransformPlan plan = engine.preparePlan(rowSchema, dsl, targetColMetas, true);
                TransformEngine.TransformResult tr = engine.transformRow(
                        rowData, rowSchema, dsl, targetColMetas, tgtDialect.typeMapper(), tCtx, plan);
                List<TargetRow> emitted = tr.getRowsByTarget().get(matchedTKey);
                if (emitted == null || emitted.isEmpty()) {
                    failedErrors.put(rec.getId(), "按最新规则重算后该行被分流条件或拆行规则过滤，未产出目标行");
                    continue;
                }

                // Align ordered writeCols to matchedTs.fieldMappings
                Map<String, ColumnMeta> colByLower = new HashMap<String, ColumnMeta>();
                for (ColumnMeta c : matchedTm.getColumns()) {
                    colByLower.put(c.getName().toLowerCase(), c);
                }
                List<ColumnMeta> writeCols = new ArrayList<ColumnMeta>();
                StringBuilder sigSb = new StringBuilder();
                for (MappingJobDsl.FieldMappingSpec fm : MappingJobDsl.effectiveFieldMappings(matchedTs)) {
                    String tgtColName = fm.getTargetCol().trim();
                    ColumnMeta cm = colByLower.get(tgtColName.toLowerCase());
                    if (cm == null) {
                        cm = new ColumnMeta();
                        cm.setName(tgtColName);
                    }
                    writeCols.add(cm);
                    if (sigSb.length() > 0) sigSb.append(',');
                    sigSb.append(cm.getName().toLowerCase());
                }
                if (writeCols.isEmpty()) {
                    failedErrors.put(rec.getId(), "最新映射规则中目标表 [" + matchedTs.getTable() + "] 无有效目标列映射，无法重放写入");
                    continue;
                }

                TargetRow firstRow = emitted.get(0);
                Map<String, Object> newRowMap = new LinkedHashMap<String, Object>();
                Object[] vals = firstRow.getValues();
                for (int i = 0; i < writeCols.size() && i < vals.length; i++) {
                    newRowMap.put(writeCols.get(i).getName(), vals[i]);
                }
                newTransformedJsonById.put(rec.getId(), objectMapper.writeValueAsString(newRowMap));

                String resolvedWriteMode = resolveReplayWriteMode(matchedTs);
                List<String> pkCols = resolveReplayPkCols(writeCols, matchedTm, matchedTs);
                String tblKey = tableCacheKey(matchedSchema, matchedTs.getTable()) + "|" + resolvedWriteMode;
                TableRetryGroup tblGroup = groupsByTable.get(tblKey);
                if (tblGroup == null) {
                    tblGroup = new TableRetryGroup(matchedSchema, matchedTs.getTable().trim(), resolvedWriteMode, pkCols);
                    groupsByTable.put(tblKey, tblGroup);
                }
                String sigKey = sigSb.toString();
                ColumnSignatureGroup sigGroup = tblGroup.byColSignature.get(sigKey);
                if (sigGroup == null) {
                    sigGroup = new ColumnSignatureGroup(writeCols, pkCols);
                    tblGroup.byColSignature.put(sigKey, sigGroup);
                }
                for (TargetRow trRow : emitted) {
                    sigGroup.items.add(new PreparedRetryRow(rec, trRow));
                }
            } catch (Exception ex) {
                failedErrors.put(rec.getId(), "重算失败: " + ex.getMessage());
            }
        }

        // 3. Replay grouped rows into target DB respecting writeMode
        executeReplayGroups(tgtDs, tgtDialect, groupsByTable, succeededIds, failedErrors);

        // 3b. Sync table sequence back if any dirty retries consumed tableSeq(...) and succeeded
        if (!succeededIds.isEmpty() && tableSeqManager.isAutoSyncEnabled() && !tableSeqManager.snapshotIssuedCounts().isEmpty()) {
            try (Connection seqConn = dsManager.getConnection(tgtDs)) {
                tableSeqManager.syncToTarget(seqConn, null);
            } catch (Exception seqEx) {
                log.warn("Dirty retry table sequence sync warning for batch {}: {}", batchId, seqEx.getMessage());
            }
        }

        // 4. Persist status & updated transformed/fixed JSON
        Set<Long> uniqueSucceeded = new LinkedHashSet<Long>(succeededIds);
        uniqueSucceeded.removeAll(failedErrors.keySet());
        for (Long id : uniqueSucceeded) {
            String newJson = newTransformedJsonById.get(id);
            LambdaUpdateWrapper<MigDirtyRecord> uw = new LambdaUpdateWrapper<MigDirtyRecord>()
                    .eq(MigDirtyRecord::getBatchId, batchId)
                    .eq(MigDirtyRecord::getId, id)
                    .set(MigDirtyRecord::getFixStatus, "FIXED_RETRY_OK");
            if (newJson != null) {
                uw.set(MigDirtyRecord::getFixedRowJson, newJson)
                  .set(MigDirtyRecord::getTransformedRowJson, newJson);
            }
            dirtyMapper.update(null, uw);
        }
        persistFailedErrorMessages(batchId, failedErrors);
        if (!uniqueSucceeded.isEmpty()) {
            invalidateOverviewCache();
        }

        result.setSucceeded(uniqueSucceeded.size());
        result.setFailed(failedErrors.size());
        collectSampleErrors(failedErrors, result.getErrors());
        return result;
    }

    /**
     * Applies a bulk column patch (SET_VALUE / SET_NULL / TRUNCATE / TRIM) onto matching unfixed dirty records
     * and replays them into the target database respecting each job's configured writeMode.
     */
    @SuppressWarnings("unchecked")
    public DirtyBatchReplayResult batchPatchAndReplay(Long batchId, BatchPatchReplayReq req) {
        if (req == null || req.getTargetColumn() == null || req.getTargetColumn().trim().isEmpty()) {
            throw new BizException(ErrorCode.INVALID_PARAM, "请指定要批量修补的目标列名 (targetColumn)");
        }
        String op = req.getOperation() != null ? req.getOperation().trim().toUpperCase() : "";
        if (!"SET_VALUE".equals(op) && !"SET_NULL".equals(op) && !"TRUNCATE".equals(op) && !"TRIM".equals(op)) {
            throw new BizException(ErrorCode.INVALID_PARAM, "不支持的批量修补操作: " + op);
        }
        if ("TRUNCATE".equals(op) && (req.getMaxLength() == null || req.getMaxLength() < 0)) {
            throw new BizException(ErrorCode.INVALID_PARAM, "TRUNCATE 操作必须指定非负的截断长度 (maxLength)");
        }

        MigExecBatch batch = batchMapper.selectById(batchId);
        if (batch == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "迁移批次不存在: " + batchId);
        }
        MigProject project = projectService.getById(batch.getProjectId());
        MigDatasource tgtDs = datasourceService.getEntityRaw(project.getTargetDsId());
        DbDialect tgtDialect = dialectRegistry.get(tgtDs.getDbType());

        int limit = (req.getLimit() != null && req.getLimit() > 0) ? Math.min(req.getLimit(), 5000) : 1000;
        List<MigDirtyRecord> targets = queryUnfixedDirtyRecords(
                batchId, req.getDirtyIds(), req.getTargetTable(), req.getErrorType(), limit);

        DirtyBatchReplayResult result = new DirtyBatchReplayResult();
        if (targets.isEmpty()) {
            return result;
        }
        result.setAttempted(targets.size());

        Map<Long, MappingJobDsl> dslCache = new HashMap<Long, MappingJobDsl>();
        Set<Long> jobRunIds = new LinkedHashSet<Long>();
        for (MigDirtyRecord r : targets) {
            if (r.getJobRunId() != null) jobRunIds.add(r.getJobRunId());
        }
        if (!jobRunIds.isEmpty()) {
            List<MigExecJobRun> runs = jobRunMapper.selectBatchIds(jobRunIds);
            if (runs != null) {
                for (MigExecJobRun jr : runs) {
                    if (jr.getDslSnapshotJson() != null && !jr.getDslSnapshotJson().trim().isEmpty()) {
                        try {
                            dslCache.put(jr.getId(), objectMapper.readValue(jr.getDslSnapshotJson(), MappingJobDsl.class));
                        } catch (Exception ignored) {
                        }
                    }
                }
            }
        }

        Map<String, TableMeta> tableMetaCache = new HashMap<String, TableMeta>();
        ConvertOptions convertOpt = new ConvertOptions();
        convertOpt.setStripNul(true);
        convertOpt.setOnExceedLen("ERROR");

        String patchCol = req.getTargetColumn().trim();
        Map<String, TableRetryGroup> groupsByTable = new LinkedHashMap<String, TableRetryGroup>();
        Map<Long, String> patchedJsonById = new HashMap<Long, String>();
        List<Long> succeededIds = new ArrayList<Long>();
        Map<Long, String> failedErrors = new LinkedHashMap<Long, String>();

        for (MigDirtyRecord rec : targets) {
            String targetTable = rec.getTargetTable();
            if (targetTable == null || targetTable.trim().isEmpty()) {
                failedErrors.put(rec.getId(), "目标表名为空");
                continue;
            }
            String targetSchema = resolveTargetSchema(project, rec, dslCache);
            String metaKey = tableCacheKey(targetSchema, targetTable);
            TableMeta tm = tableMetaCache.get(metaKey);
            if (tm == null && !tableMetaCache.containsKey(metaKey)) {
                try {
                    tm = metadataService.inspectTable(tgtDs.getId(), targetSchema, targetTable);
                } catch (Exception ignored) {
                }
                tableMetaCache.put(metaKey, tm);
            }
            if (tm == null || tm.getColumns() == null || tm.getColumns().isEmpty()) {
                failedErrors.put(rec.getId(), "无法获取目标表结构: " + targetTable);
                continue;
            }
            String baseJson = (rec.getFixedRowJson() != null && !rec.getFixedRowJson().trim().isEmpty())
                    ? rec.getFixedRowJson() : rec.getTransformedRowJson();
            if (baseJson == null || baseJson.trim().isEmpty() || "{}".equals(baseJson.trim())) {
                failedErrors.put(rec.getId(), "缺少可修补的目标行数据");
                continue;
            }
            Map<String, Object> rowMap;
            try {
                rowMap = new LinkedHashMap<String, Object>(objectMapper.readValue(baseJson, Map.class));
            } catch (Exception ex) {
                failedErrors.put(rec.getId(), "JSON 解析失败: " + ex.getMessage());
                continue;
            }

            // Locate canonical key case-insensitively
            String canonicalKey = patchCol;
            for (String k : rowMap.keySet()) {
                if (k != null && k.equalsIgnoreCase(patchCol)) {
                    canonicalKey = k;
                    break;
                }
            }
            Object oldVal = rowMap.get(canonicalKey);
            Object newVal = oldVal;
            if ("SET_VALUE".equals(op)) {
                newVal = req.getValue();
            } else if ("SET_NULL".equals(op)) {
                newVal = null;
            } else if ("TRIM".equals(op)) {
                newVal = oldVal != null ? String.valueOf(oldVal).trim() : null;
            } else if ("TRUNCATE".equals(op)) {
                if (oldVal != null) {
                    String s = String.valueOf(oldVal);
                    int maxLen = req.getMaxLength();
                    newVal = s.length() > maxLen ? s.substring(0, maxLen) : s;
                }
            }
            rowMap.put(canonicalKey, newVal);

            try {
                patchedJsonById.put(rec.getId(), objectMapper.writeValueAsString(rowMap));
            } catch (Exception ignored) {
            }

            Map<String, Object> lowerValMap = new HashMap<String, Object>(rowMap.size() * 2);
            for (Map.Entry<String, Object> e : rowMap.entrySet()) {
                if (e.getKey() != null) {
                    lowerValMap.put(e.getKey().toLowerCase(), e.getValue());
                }
            }
            List<ColumnMeta> writeCols = new ArrayList<ColumnMeta>();
            List<Object> convertedVals = new ArrayList<Object>();
            StringBuilder colSig = new StringBuilder();
            String convertErr = null;
            for (ColumnMeta cm : tm.getColumns()) {
                String lowerName = cm.getName().toLowerCase();
                if (!lowerValMap.containsKey(lowerName)) continue;
                try {
                    Object converted = tgtDialect.typeMapper().convertForTarget(lowerValMap.get(lowerName), cm, convertOpt);
                    writeCols.add(cm);
                    convertedVals.add(converted);
                    if (colSig.length() > 0) colSig.append(',');
                    colSig.append(lowerName);
                } catch (Exception ex) {
                    convertErr = "字段[" + cm.getName() + "]类型转换失败: " + ex.getMessage();
                    break;
                }
            }
            if (convertErr != null) {
                failedErrors.put(rec.getId(), convertErr);
                continue;
            }
            if (writeCols.isEmpty()) {
                failedErrors.put(rec.getId(), "修补字段未匹配目标表列: " + targetTable);
                continue;
            }

            MappingJobDsl.TargetTableSpec targetSpec = resolveTargetSpec(rec, dslCache);
            String resolvedWriteMode = resolveReplayWriteMode(targetSpec);
            List<String> pkCols = resolveReplayPkCols(writeCols, tm, targetSpec);
            String tblKey = tableCacheKey(targetSchema, targetTable) + "|" + resolvedWriteMode;
            TableRetryGroup tblGroup = groupsByTable.get(tblKey);
            if (tblGroup == null) {
                tblGroup = new TableRetryGroup(targetSchema, targetTable.trim(), resolvedWriteMode, pkCols);
                groupsByTable.put(tblKey, tblGroup);
            }
            String sigKey = colSig.toString();
            ColumnSignatureGroup sigGroup = tblGroup.byColSignature.get(sigKey);
            if (sigGroup == null) {
                sigGroup = new ColumnSignatureGroup(writeCols, pkCols);
                tblGroup.byColSignature.put(sigKey, sigGroup);
            }
            sigGroup.items.add(new PreparedRetryRow(rec, new TargetRow(rec.getSourcePk(), rowMap, convertedVals.toArray())));
        }

        executeReplayGroups(tgtDs, tgtDialect, groupsByTable, succeededIds, failedErrors);

        Set<Long> uniqueSucceeded = new LinkedHashSet<Long>(succeededIds);
        uniqueSucceeded.removeAll(failedErrors.keySet());
        for (Long id : uniqueSucceeded) {
            String fixedJson = patchedJsonById.get(id);
            LambdaUpdateWrapper<MigDirtyRecord> uw = new LambdaUpdateWrapper<MigDirtyRecord>()
                    .eq(MigDirtyRecord::getBatchId, batchId)
                    .eq(MigDirtyRecord::getId, id)
                    .set(MigDirtyRecord::getFixStatus, "FIXED_RETRY_OK");
            if (fixedJson != null) {
                uw.set(MigDirtyRecord::getFixedRowJson, fixedJson);
            }
            dirtyMapper.update(null, uw);
        }
        persistFailedErrorMessages(batchId, failedErrors);
        if (!uniqueSucceeded.isEmpty()) {
            invalidateOverviewCache();
        }

        result.setSucceeded(uniqueSucceeded.size());
        result.setFailed(failedErrors.size());
        collectSampleErrors(failedErrors, result.getErrors());
        return result;
    }

    private void invalidateOverviewCache() {
        if (overviewControllerProvider == null) {
            return;
        }
        final OverviewController oc = overviewControllerProvider.getIfAvailable();
        if (oc == null) {
            return;
        }
        oc.invalidateRuntimeCache();
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    oc.invalidateRuntimeCache();
                }
            });
        }
    }

    private List<MigDirtyRecord> queryUnfixedDirtyRecords(Long batchId, List<Long> dirtyIds,
                                                          String targetTable, String errorType, int limit) {
        if (dirtyIds != null && !dirtyIds.isEmpty()) {
            List<Long> uniqueIds = deduplicateIds(dirtyIds);
            if (uniqueIds.size() > limit) {
                uniqueIds = uniqueIds.subList(0, limit);
            }
            List<MigDirtyRecord> out = new ArrayList<MigDirtyRecord>();
            for (int i = 0; i < uniqueIds.size(); i += BULK_CHUNK_SIZE) {
                List<Long> chunk = uniqueIds.subList(i, Math.min(uniqueIds.size(), i + BULK_CHUNK_SIZE));
                out.addAll(dirtyMapper.selectList(
                        new LambdaQueryWrapper<MigDirtyRecord>()
                                .eq(MigDirtyRecord::getBatchId, batchId)
                                .in(MigDirtyRecord::getId, chunk)
                                .eq(MigDirtyRecord::getFixStatus, "UNFIXED")
                                .orderByAsc(MigDirtyRecord::getId)));
            }
            return out;
        }
        LambdaQueryWrapper<MigDirtyRecord> qw = new LambdaQueryWrapper<MigDirtyRecord>()
                .eq(MigDirtyRecord::getBatchId, batchId)
                .eq(MigDirtyRecord::getFixStatus, "UNFIXED")
                .orderByAsc(MigDirtyRecord::getId);
        if (targetTable != null && !targetTable.trim().isEmpty()) {
            qw.eq(MigDirtyRecord::getTargetTable, targetTable.trim());
        }
        if (errorType != null && !errorType.trim().isEmpty()) {
            qw.eq(MigDirtyRecord::getErrorType, errorType.trim().toUpperCase());
        }
        return dirtyMapper.selectPage(new Page<MigDirtyRecord>(1, limit, false), qw).getRecords();
    }

    private void executeReplayGroups(MigDatasource tgtDs,
                                     DbDialect tgtDialect,
                                     Map<String, TableRetryGroup> groupsByTable,
                                     List<Long> succeededIds,
                                     Map<Long, String> failedErrors) {
        for (TableRetryGroup tblGroup : groupsByTable.values()) {
            try (Connection conn = dsManager.getConnection(tgtDs)) {
                for (ColumnSignatureGroup sigGroup : tblGroup.byColSignature.values()) {
                    TargetWriteSpec spec = new TargetWriteSpec();
                    spec.setSchema(tblGroup.schema);
                    spec.setTable(tblGroup.table);
                    spec.setTargetColumns(sigGroup.columns);
                    spec.setPkColumns(sigGroup.pkColumns);
                    spec.setWriteMode(tblGroup.writeMode);
                    spec.setBatchSize(WRITE_MICRO_BATCH_SIZE);

                    try (TableWriteSession session = tgtDialect.bulkWriter().openSession(conn, spec)) {
                        List<PreparedRetryRow> items = sigGroup.items;
                        for (int i = 0; i < items.size(); i += WRITE_MICRO_BATCH_SIZE) {
                            List<PreparedRetryRow> slice = items.subList(i, Math.min(items.size(), i + WRITE_MICRO_BATCH_SIZE));
                            List<TargetRow> batchRows = new ArrayList<TargetRow>(slice.size());
                            final IdentityHashMap<TargetRow, MigDirtyRecord> rowToRec =
                                    new IdentityHashMap<TargetRow, MigDirtyRecord>(slice.size());
                            for (PreparedRetryRow item : slice) {
                                batchRows.add(item.targetRow);
                                rowToRec.put(item.targetRow, item.record);
                            }
                            final Map<Long, String> sliceFailed = new LinkedHashMap<Long, String>();
                            try {
                                session.writeBatch(batchRows, (tbl, row, stage, errType, errMsg) -> {
                                    MigDirtyRecord dr = rowToRec.get(row);
                                    if (dr != null) {
                                        sliceFailed.put(dr.getId(), errMsg != null ? errMsg : errType);
                                    }
                                });
                                for (PreparedRetryRow item : slice) {
                                    Long recId = item.record.getId();
                                    if (sliceFailed.containsKey(recId)) {
                                        failedErrors.put(recId, sliceFailed.get(recId));
                                    } else {
                                        succeededIds.add(recId);
                                    }
                                }
                            } catch (Exception batchEx) {
                                String msg = "批量重放写入异常: " + batchEx.getMessage();
                                for (PreparedRetryRow item : slice) {
                                    failedErrors.put(item.record.getId(), msg);
                                }
                            }
                        }
                    } catch (Exception sessionEx) {
                        String msg = "打开目标写入会话失败: " + sessionEx.getMessage();
                        for (PreparedRetryRow item : sigGroup.items) {
                            failedErrors.put(item.record.getId(), msg);
                        }
                    }
                }
            } catch (Exception connEx) {
                String msg = "连接目标库失败: " + connEx.getMessage();
                for (ColumnSignatureGroup sigGroup : tblGroup.byColSignature.values()) {
                    for (PreparedRetryRow item : sigGroup.items) {
                        failedErrors.put(item.record.getId(), msg);
                    }
                }
            }
        }
    }

    private void persistFailedErrorMessages(Long batchId, Map<Long, String> failedErrors) {
        if (failedErrors.isEmpty()) return;
        Map<String, List<Long>> idsByErrMsg = new LinkedHashMap<String, List<Long>>();
        for (Map.Entry<Long, String> e : failedErrors.entrySet()) {
            String msg = truncateError(e.getValue());
            idsByErrMsg.computeIfAbsent(msg, k -> new ArrayList<Long>()).add(e.getKey());
        }
        for (Map.Entry<String, List<Long>> e : idsByErrMsg.entrySet()) {
            List<Long> errIds = e.getValue();
            for (int i = 0; i < errIds.size(); i += BULK_CHUNK_SIZE) {
                List<Long> idSlice = errIds.subList(i, Math.min(errIds.size(), i + BULK_CHUNK_SIZE));
                dirtyMapper.update(null,
                        new LambdaUpdateWrapper<MigDirtyRecord>()
                                .set(MigDirtyRecord::getErrorMsg, e.getKey())
                                .eq(MigDirtyRecord::getBatchId, batchId)
                                .in(MigDirtyRecord::getId, idSlice));
            }
        }
    }

    private static void collectSampleErrors(Map<Long, String> failedErrors, List<String> out) {
        Set<String> seen = new LinkedHashSet<String>();
        for (Map.Entry<Long, String> e : failedErrors.entrySet()) {
            if (out.size() >= 30) break;
            String msg = e.getValue() != null ? e.getValue() : "重放失败";
            if (seen.add(msg)) {
                out.add(msg);
            }
        }
    }

    private String resolveTargetSchema(MigProject project, MigDirtyRecord rec, Map<Long, MappingJobDsl> dslCache) {
        String targetSchema = project.getTargetSchema();
        if (rec.getJobRunId() != null) {
            MappingJobDsl dsl = dslCache.get(rec.getJobRunId());
            if (dsl != null && dsl.getTargets() != null) {
                for (MappingJobDsl.TargetTableSpec ts : dsl.getTargets()) {
                    if (ts.getTable() != null && ts.getTable().equalsIgnoreCase(rec.getTargetTable())
                            && ts.getSchema() != null && !ts.getSchema().trim().isEmpty()) {
                        return ts.getSchema().trim();
                    }
                }
            }
        }
        return targetSchema;
    }

    private static String tableCacheKey(String schema, String table) {
        String s = schema != null ? schema.trim().toUpperCase() : "";
        String t = table != null ? table.trim().toUpperCase() : "";
        return s + "|" + t;
    }

    private static List<Long> deduplicateIds(List<Long> ids) {
        Set<Long> set = new LinkedHashSet<Long>();
        for (Long id : ids) {
            if (id != null) {
                set.add(id);
            }
        }
        return new ArrayList<Long>(set);
    }

    private static String truncateError(String errMsg) {
        if (errMsg == null) {
            return "重放写入失败";
        }
        return errMsg.length() > MAX_ERROR_MSG_LEN ? errMsg.substring(0, MAX_ERROR_MSG_LEN) : errMsg;
    }

    private static final class TableRetryGroup {
        final String schema;
        final String table;
        final String writeMode;
        final List<String> pkColumns;
        final Map<String, ColumnSignatureGroup> byColSignature = new LinkedHashMap<String, ColumnSignatureGroup>();

        TableRetryGroup(String schema, String table, String writeMode, List<String> pkColumns) {
            this.schema = schema;
            this.table = table;
            this.writeMode = writeMode != null ? writeMode : "AUTO";
            this.pkColumns = pkColumns != null ? pkColumns : Collections.<String>emptyList();
        }
    }

    private static final class ColumnSignatureGroup {
        final List<ColumnMeta> columns;
        final List<String> pkColumns;
        final List<PreparedRetryRow> items = new ArrayList<PreparedRetryRow>();

        ColumnSignatureGroup(List<ColumnMeta> columns, List<String> pkColumns) {
            this.columns = columns;
            this.pkColumns = pkColumns != null ? pkColumns : Collections.<String>emptyList();
        }
    }

    private static final class PreparedRetryRow {
        final MigDirtyRecord record;
        final TargetRow targetRow;

        PreparedRetryRow(MigDirtyRecord record, TargetRow targetRow) {
            this.record = record;
            this.targetRow = targetRow;
        }
    }

    public void streamCsv(Long batchId, String targetTable, String fixStatus, String errorType,
                          OutputStream outputStream) throws IOException {
        BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(outputStream, StandardCharsets.UTF_8), 16384);
        writer.write('\uFEFF');
        writer.write("id,target_table,source_pk,stage,error_type,fix_status,error_msg,transformed_row_json,source_row_json\n");
        Long lastId = null;
        while (true) {
            Page<MigDirtyRecord> page = new Page<MigDirtyRecord>(1, CSV_STREAM_CHUNK_SIZE, false);
            LambdaQueryWrapper<MigDirtyRecord> qw = buildFilterWrapper(batchId, targetTable, fixStatus, errorType)
                    .select(MigDirtyRecord.class, info -> !"fixed_row_json".equalsIgnoreCase(info.getColumn()));
            if (lastId != null) {
                qw.lt(MigDirtyRecord::getId, lastId);
            }
            List<MigDirtyRecord> chunk = dirtyMapper.selectPage(page, qw).getRecords();
            if (chunk == null || chunk.isEmpty()) {
                break;
            }
            for (MigDirtyRecord r : chunk) {
                writer.write(csvCell(r.getId()));
                writer.write(',');
                writer.write(csvCell(r.getTargetTable()));
                writer.write(',');
                writer.write(csvCell(r.getSourcePk()));
                writer.write(',');
                writer.write(csvCell(r.getStage()));
                writer.write(',');
                writer.write(csvCell(r.getErrorType()));
                writer.write(',');
                writer.write(csvCell(r.getFixStatus()));
                writer.write(',');
                writer.write(csvCell(r.getErrorMsg()));
                writer.write(',');
                writer.write(csvCell(r.getTransformedRowJson()));
                writer.write(',');
                writer.write(csvCell(r.getSourceRowJson()));
                writer.write('\n');
            }
            writer.flush();
            lastId = chunk.get(chunk.size() - 1).getId();
            if (chunk.size() < CSV_STREAM_CHUNK_SIZE) {
                break;
            }
        }
        writer.flush();
    }

    public String exportCsv(Long batchId) {
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            streamCsv(batchId, null, null, null, baos);
            String s = new String(baos.toByteArray(), StandardCharsets.UTF_8);
            return s.startsWith("\uFEFF") ? s.substring(1) : s;
        } catch (IOException e) {
            throw new BizException(ErrorCode.ENGINE_ERR, "导出脏数据 CSV 失败: " + e.getMessage(), e);
        }
    }

    private String csvCell(Object val) {
        if (val == null) return "";
        String s = String.valueOf(val);
        if (!s.isEmpty()) {
            char first = s.charAt(0);
            if (first == '=' || first == '+' || first == '-' || first == '@' || first == '\t' || first == '\r') {
                s = "'" + s;
            }
        }
        return "\"" + s.replace("\"", "\"\"") + "\"";
    }

    @Data
    public static class RetrySummary {
        private int total;
        private int success;
        private int failed;
    }

    @Data
    public static class DirtyPageResult {
        private List<MigDirtyRecord> records;
        private long total;
        private int page;
        private int pageSize;
    }

    @Data
    public static class DirtyErrorSummaryItem {
        private String targetTable;
        private String errorType;
        private long totalCount;
        private long pendingCount;
        private long fixedCount;
        private long ignoredCount;
    }

    @Data
    public static class RetransformReplayReq {
        private List<Long> dirtyIds;
        private String targetTable;
        private String errorType;
        private Integer limit = 1000;
    }

    @Data
    public static class BatchPatchReplayReq {
        private List<Long> dirtyIds;
        private String targetTable;
        private String errorType;
        private String targetColumn;
        private String operation; // SET_VALUE | SET_NULL | TRUNCATE | TRIM
        private String value;
        private Integer maxLength;
        private Integer limit = 1000;
    }

    @Data
    public static class DirtyBatchReplayResult {
        private int attempted;
        private int succeeded;
        private int failed;
        private List<String> errors = new ArrayList<String>();
    }
}
