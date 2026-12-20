package com.company.migrator.engine;

import com.company.migrator.config.WorkDirManager;
import com.company.migrator.entity.MigDirtyRecord;
import com.company.migrator.mapper.MigDirtyRecordMapper;
import com.company.migrator.spi.DirtyRowHandler;
import com.company.migrator.spi.model.ColumnMeta;
import com.company.migrator.spi.model.TargetRow;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.BufferedWriter;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.ibatis.session.ExecutorType;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Isolates dirty rows into mig_dirty_record up to fuse threshold, overflowing cleanly to JSONL when exceeded.
 */
public class DirtyRecordSink implements DirtyRowHandler {
    private static final Logger log = LoggerFactory.getLogger(DirtyRecordSink.class);
    public static final long MIN_RATIO_SAMPLE_ROWS = 100L;
    private static final int DB_FLUSH_BATCH_SIZE = 50;
    private static final int MAX_OVERFLOW_LOCKS = 256;
    private static final ConcurrentHashMap<String, Object> OVERFLOW_FILE_LOCKS = new ConcurrentHashMap<String, Object>();

    private final Long batchId;
    private final String batchNo;
    private final Long jobRunId;
    private final Long shardId;
    private final int maxDbRows;
    private final double maxDirtyRatio;
    private final MigDirtyRecordMapper dirtyMapper;
    private final WorkDirManager workDirManager;
    private final ObjectMapper objectMapper;
    private final Map<String, List<ColumnMeta>> targetColsByTable;
    private final AtomicInteger jobDirtyCounter;
    private final AtomicLong jobReadCounter;
    private final List<MigDirtyRecord> pendingDbRecords = new ArrayList<MigDirtyRecord>(DB_FLUSH_BATCH_SIZE);
    private volatile AtomicBoolean cancelledFlag;
    private volatile SqlSessionFactory sqlSessionFactory;

    public DirtyRecordSink(Long batchId, String batchNo, Long jobRunId, Long shardId, int maxDbRows,
                           MigDirtyRecordMapper dirtyMapper, WorkDirManager workDirManager,
                           ObjectMapper objectMapper, Map<String, List<ColumnMeta>> targetColsByTable,
                           AtomicInteger jobDirtyCounter) {
        this(batchId, batchNo, jobRunId, shardId, maxDbRows, 1.0, dirtyMapper, workDirManager,
                objectMapper, targetColsByTable, jobDirtyCounter, new AtomicLong(0L));
    }

    public DirtyRecordSink(Long batchId, String batchNo, Long jobRunId, Long shardId, int maxDbRows,
                           double maxDirtyRatio,
                           MigDirtyRecordMapper dirtyMapper, WorkDirManager workDirManager,
                           ObjectMapper objectMapper, Map<String, List<ColumnMeta>> targetColsByTable,
                           AtomicInteger jobDirtyCounter, AtomicLong jobReadCounter) {
        this.batchId = batchId;
        this.batchNo = batchNo;
        this.jobRunId = jobRunId;
        this.shardId = shardId;
        this.maxDbRows = maxDbRows > 0 ? maxDbRows : 10000;
        this.maxDirtyRatio = (maxDirtyRatio > 0.0 && maxDirtyRatio <= 1.0) ? maxDirtyRatio : 1.0;
        this.dirtyMapper = dirtyMapper;
        this.workDirManager = workDirManager;
        this.objectMapper = objectMapper;
        this.targetColsByTable = targetColsByTable;
        this.jobDirtyCounter = jobDirtyCounter;
        this.jobReadCounter = jobReadCounter != null ? jobReadCounter : new AtomicLong(0L);
    }

    public void setCancelledFlag(AtomicBoolean cancelledFlag) {
        this.cancelledFlag = cancelledFlag;
    }

    public void setSqlSessionFactory(SqlSessionFactory sqlSessionFactory) {
        this.sqlSessionFactory = sqlSessionFactory;
    }

    @Override
    public boolean shouldStop() {
        return (cancelledFlag != null && cancelledFlag.get()) || isFused();
    }

    public void recordRead() {
        jobReadCounter.incrementAndGet();
    }

    public void recordReadBatch(long delta) {
        if (delta > 0L) {
            jobReadCounter.addAndGet(delta);
        }
    }

    @Override
    public void onDirtyRow(String targetTable, TargetRow row, String stage, String errorType, String errorMsg) {
        int currentCount = jobDirtyCounter.incrementAndGet();
        String srcJson = toJsonSafe(row != null ? row.getSourceRowSnapshot() : null);
        String transformedJson = toJsonSafe(buildTransformedMap(targetTable, row));

        if (currentCount <= maxDbRows) {
            MigDirtyRecord rec = new MigDirtyRecord();
            rec.setBatchId(batchId);
            rec.setJobRunId(jobRunId);
            rec.setShardId(shardId);
            rec.setTargetTable(targetTable);
            rec.setSourcePk(row != null ? row.getSourcePk() : null);
            rec.setSourceRowJson(srcJson);
            rec.setTransformedRowJson(transformedJson);
            rec.setStage(stage);
            rec.setErrorType(errorType);
            rec.setErrorMsg(errorMsg != null && errorMsg.length() > 2000 ? errorMsg.substring(0, 2000) : errorMsg);
            rec.setFixStatus("UNFIXED");
            rec.setCreatedAt(LocalDateTime.now());
            synchronized (pendingDbRecords) {
                pendingDbRecords.add(rec);
                if (pendingDbRecords.size() >= DB_FLUSH_BATCH_SIZE) {
                    flushPendingLocked();
                }
            }
        } else {
            appendOverflowJsonl(targetTable, row, stage, errorType, errorMsg, srcJson, transformedJson);
        }
    }

    public void flush() {
        synchronized (pendingDbRecords) {
            flushPendingLocked();
        }
    }

    private void flushPendingLocked() {
        if (pendingDbRecords.isEmpty()) {
            return;
        }
        boolean committed = false;
        try {
            SqlSessionFactory factory = this.sqlSessionFactory;
            if (factory != null && pendingDbRecords.size() > 1) {
                try (SqlSession session = factory.openSession(ExecutorType.BATCH, false)) {
                    MigDirtyRecordMapper batchMapper = session.getMapper(MigDirtyRecordMapper.class);
                    for (MigDirtyRecord rec : pendingDbRecords) {
                        batchMapper.insert(rec);
                    }
                    session.flushStatements();
                    session.commit();
                    committed = true;
                }
            } else {
                for (MigDirtyRecord rec : pendingDbRecords) {
                    dirtyMapper.insert(rec);
                }
                committed = true;
            }
        } catch (Exception e) {
            log.error("Failed to flush dirty record batch ({} rows), spilling to overflow JSONL: {}",
                    pendingDbRecords.size(), e.getMessage());
            for (MigDirtyRecord rec : pendingDbRecords) {
                appendOverflowJsonlRaw(rec.getTargetTable(), rec.getSourcePk(), rec.getStage(),
                        rec.getErrorType(), rec.getErrorMsg(), rec.getSourceRowJson(), rec.getTransformedRowJson());
            }
        }
        if (committed || !pendingDbRecords.isEmpty()) {
            // Cleared only after successful DB commit OR after spilling failed batch to overflow JSONL
            pendingDbRecords.clear();
        }
    }

    public boolean isFused() {
        int dirty = jobDirtyCounter.get();
        if (dirty > maxDbRows) {
            return true;
        }
        long read = jobReadCounter.get();
        if (maxDirtyRatio > 0.0 && maxDirtyRatio < 1.0 && read >= MIN_RATIO_SAMPLE_ROWS) {
            return ((double) dirty / (double) read) > maxDirtyRatio;
        }
        return false;
    }

    public String getFuseReason() {
        int dirty = jobDirtyCounter.get();
        if (dirty > maxDbRows) {
            return "脏数据行数(" + dirty + ")超过熔断上限(" + maxDbRows + ")";
        }
        long read = jobReadCounter.get();
        if (maxDirtyRatio > 0.0 && maxDirtyRatio < 1.0 && read > 0 && ((double) dirty / (double) read) > maxDirtyRatio) {
            return String.format("脏数据比例(%.1f%%, %d/%d)超过熔断阈值(%.1f%%)",
                    (double) dirty * 100.0 / read, dirty, read, maxDirtyRatio * 100.0);
        }
        return null;
    }

    private Map<String, Object> buildTransformedMap(String targetTable, TargetRow row) {
        if (row == null || row.getValues() == null) {
            return null;
        }
        Map<String, Object> map = new LinkedHashMap<String, Object>();
        Object[] vals = row.getValues();
        List<ColumnMeta> cols = targetColsByTable != null ? targetColsByTable.get(targetTable) : null;
        if ((cols == null || cols.size() != vals.length) && targetColsByTable != null && targetTable != null) {
            // Fallback search when multi-branch targets share a table name with different column sets
            for (Map.Entry<String, List<ColumnMeta>> entry : targetColsByTable.entrySet()) {
                List<ColumnMeta> candidate = entry.getValue();
                if (candidate != null && candidate.size() == vals.length
                        && (entry.getKey().equalsIgnoreCase(targetTable)
                                || entry.getKey().endsWith("::" + targetTable)
                                || entry.getKey().toLowerCase().endsWith("::" + targetTable.toLowerCase()))) {
                    cols = candidate;
                    break;
                }
            }
        }
        for (int i = 0; i < vals.length; i++) {
            String name = (cols != null && i < cols.size()) ? cols.get(i).getName() : ("col_" + i);
            map.put(name, vals[i]);
        }
        return map;
    }

    private void appendOverflowJsonl(String targetTable, TargetRow row, String stage,
                                     String errorType, String errorMsg,
                                     String srcJson, String transformedJson) {
        appendOverflowJsonlRaw(targetTable, row != null ? row.getSourcePk() : null,
                stage, errorType, errorMsg, srcJson, transformedJson);
    }

    private void appendOverflowJsonlRaw(String targetTable, String sourcePk, String stage,
                                        String errorType, String errorMsg,
                                        String srcJson, String transformedJson) {
        String lockKey = batchNo + "|" + jobRunId;
        if (OVERFLOW_FILE_LOCKS.size() >= MAX_OVERFLOW_LOCKS && !OVERFLOW_FILE_LOCKS.containsKey(lockKey)) {
            OVERFLOW_FILE_LOCKS.clear();
        }
        Object fileLock = OVERFLOW_FILE_LOCKS.computeIfAbsent(lockKey, k -> new Object());
        synchronized (fileLock) {
            try {
                Path dir = workDirManager.getDirtyDir(batchNo);
                Files.createDirectories(dir);
                Path file = dir.resolve(jobRunId + ".jsonl");
                Map<String, Object> line = new LinkedHashMap<String, Object>();
                line.put("targetTable", targetTable);
                line.put("sourcePk", sourcePk);
                line.put("stage", stage);
                line.put("errorType", errorType);
                line.put("errorMsg", errorMsg);
                line.put("sourceRow", srcJson);
                line.put("transformedRow", transformedJson);
                try (BufferedWriter bw = new BufferedWriter(new OutputStreamWriter(
                        new FileOutputStream(file.toFile(), true), StandardCharsets.UTF_8))) {
                    bw.write(objectMapper.writeValueAsString(line));
                    bw.newLine();
                }
            } catch (Exception e) {
                log.error("Failed to write overflow dirty record JSONL", e);
            }
        }
    }

    private String toJsonSafe(Object obj) {
        if (obj == null) return "{}";
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            return String.valueOf(obj);
        }
    }
}
