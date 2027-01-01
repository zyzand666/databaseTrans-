package com.company.migrator.engine;

import com.company.migrator.dto.dsl.MappingJobDsl;
import com.company.migrator.spi.DbDialect;
import com.company.migrator.spi.TableWriteSession;
import com.company.migrator.spi.model.BoundSql;
import com.company.migrator.spi.model.CanonicalType;
import com.company.migrator.spi.model.ColumnMeta;
import com.company.migrator.spi.model.RowData;
import com.company.migrator.spi.model.RowSchema;
import com.company.migrator.spi.model.ShardSpec;
import com.company.migrator.spi.model.TargetRow;
import com.company.migrator.spi.model.TargetWriteSpec;
import com.company.migrator.spi.model.WriteBatchResult;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Single-shard streaming pipeline:
 * Reader thread -> Bounded rawQueue (backpressure) -> Transform thread -> optional Bounded writeQueue (double-buffer) -> Async BulkWriter.
 */
public class ShardPipelineWorker {

    private static final Logger log = LoggerFactory.getLogger(ShardPipelineWorker.class);
    private static final List<RowData> POISON_PILL = Collections.emptyList();
    private static final WriteTask WRITE_POISON_PILL = new WriteTask(null, null, null);
    private static final int LOB_MAX_BATCH_SIZE = 500;
    private static final int LOB_MAX_FETCH_SIZE = 500;
    private static final long LARGE_HEAP_THRESHOLD_MB = 6144L;
    private static final int DEFAULT_MAX_COMMIT_BATCH_COUNT = 2;
    private static final int LARGE_HEAP_MAX_COMMIT_BATCH_COUNT = 4;
    private static final int WIDE_TABLE_COL_THRESHOLD = 30;
    private static final int WIDE_TABLE_MAX_CELLS_PER_BATCH = 300_000;
    private static final int LARGE_HEAP_WIDE_TABLE_MAX_CELLS_PER_BATCH = 600_000;
    private static final int MAX_COMBINED_COMMIT_ROWS = 20_000;
    private static final int LARGE_HEAP_MAX_COMBINED_COMMIT_ROWS = 50_000;
    private static final int DEFAULT_CHUNK_LIMIT = 500;
    private static final int LARGE_HEAP_CHUNK_LIMIT = 1000;

    public static class ShardMetrics {
        public final AtomicLong readRows = new AtomicLong(0);
        public final AtomicLong writeRows = new AtomicLong(0);
        public final AtomicLong dirtyRows = new AtomicLong(0);
        public volatile boolean pausedBeforeCommit = false;
        public volatile long startNanos = 0L;
        public final AtomicLong readNs = new AtomicLong(0);
        public final AtomicLong lookupNs = new AtomicLong(0);
        public final AtomicLong transformNs = new AtomicLong(0);
        public final AtomicLong writeExecNs = new AtomicLong(0);
        public final AtomicLong commitNs = new AtomicLong(0);
        public final AtomicLong readStarveNs = new AtomicLong(0);
        public final AtomicLong writeBackpressureNs = new AtomicLong(0);
        public final AtomicLong readerBackpressureNs = new AtomicLong(0);
        public final AtomicLong wallClockNs = new AtomicLong(0);
    }

    public static class PipelineOptions {
        private int commitBatchCount = 1;
        private boolean enableAsyncWriter = false;
        private ExecutorService writerExecutor;
        private boolean opengaussAsyncCommit = false;
        private boolean enableStagingUpsert = true;
        private boolean enableClientNotNullPrecheck = true;
        private ShardMetrics metrics;
        private LookupBatchPrefetcher lookupPrefetcher;
        private int lookupBatchSize = 300;
        private int lookupCompositeBatchSize = 150;

        public int getCommitBatchCount() { return commitBatchCount; }
        public void setCommitBatchCount(int commitBatchCount) { this.commitBatchCount = Math.max(1, commitBatchCount); }
        public boolean isEnableAsyncWriter() { return enableAsyncWriter; }
        public void setEnableAsyncWriter(boolean enableAsyncWriter) { this.enableAsyncWriter = enableAsyncWriter; }
        public ExecutorService getWriterExecutor() { return writerExecutor; }
        public void setWriterExecutor(ExecutorService writerExecutor) { this.writerExecutor = writerExecutor; }
        public boolean isOpengaussAsyncCommit() { return opengaussAsyncCommit; }
        public void setOpengaussAsyncCommit(boolean opengaussAsyncCommit) { this.opengaussAsyncCommit = opengaussAsyncCommit; }
        public boolean isEnableStagingUpsert() { return enableStagingUpsert; }
        public void setEnableStagingUpsert(boolean enableStagingUpsert) { this.enableStagingUpsert = enableStagingUpsert; }
        public boolean isEnableClientNotNullPrecheck() { return enableClientNotNullPrecheck; }
        public void setEnableClientNotNullPrecheck(boolean enableClientNotNullPrecheck) { this.enableClientNotNullPrecheck = enableClientNotNullPrecheck; }
        public ShardMetrics getMetrics() { return metrics; }
        public void setMetrics(ShardMetrics metrics) { this.metrics = metrics; }
        public LookupBatchPrefetcher getLookupPrefetcher() { return lookupPrefetcher; }
        public void setLookupPrefetcher(LookupBatchPrefetcher lookupPrefetcher) { this.lookupPrefetcher = lookupPrefetcher; }
        public int getLookupBatchSize() { return lookupBatchSize; }
        public void setLookupBatchSize(int lookupBatchSize) { this.lookupBatchSize = lookupBatchSize > 0 ? lookupBatchSize : 300; }
        public int getLookupCompositeBatchSize() { return lookupCompositeBatchSize; }
        public void setLookupCompositeBatchSize(int lookupCompositeBatchSize) {
            this.lookupCompositeBatchSize = lookupCompositeBatchSize > 0 ? lookupCompositeBatchSize : 150;
        }
    }

    private static final class WriteTask {
        final String targetKey;
        final TableWriteSession session;
        final List<TargetRow> rows;

        WriteTask(String targetKey, TableWriteSession session, List<TargetRow> rows) {
            this.targetKey = targetKey;
            this.session = session;
            this.rows = rows;
        }
    }

    public ShardMetrics runShard(
            Connection srcConn,
            Connection tgtConn,
            DbDialect srcDialect,
            DbDialect tgtDialect,
            SourceSqlBuilder.CompiledSourceSql compiledSource,
            ShardSpec shardSpec,
            MappingJobDsl dsl,
            String targetDefaultSchema,
            Map<String, List<ColumnMeta>> targetColMetasByTargetId,
            TransformEngine transformEngine,
            TransformEngine.TransformContext transformCtx,
            DirtyRecordSink dirtySink,
            ExecutorService readerExecutor,
            AtomicBoolean cancelled,
            AtomicBoolean paused,
            int fetchSize,
            int queueCapacity) throws Exception {
        return runShard(srcConn, tgtConn, srcDialect, tgtDialect, compiledSource, shardSpec, dsl,
                targetDefaultSchema, targetColMetasByTargetId, transformEngine, transformCtx, dirtySink,
                readerExecutor, cancelled, paused, fetchSize, queueCapacity, null, null, null, null);
    }

    public ShardMetrics runShard(
            Connection srcConn,
            Connection tgtConn,
            DbDialect srcDialect,
            DbDialect tgtDialect,
            SourceSqlBuilder.CompiledSourceSql compiledSource,
            ShardSpec shardSpec,
            MappingJobDsl dsl,
            String targetDefaultSchema,
            Map<String, List<ColumnMeta>> targetColMetasByTargetId,
            TransformEngine transformEngine,
            TransformEngine.TransformContext transformCtx,
            DirtyRecordSink dirtySink,
            ExecutorService readerExecutor,
            AtomicBoolean cancelled,
            AtomicBoolean paused,
            int fetchSize,
            int queueCapacity,
            AtomicLong liveBatchRead,
            AtomicLong liveBatchWrite,
            AtomicLong liveBatchDirty) throws Exception {
        return runShard(srcConn, tgtConn, srcDialect, tgtDialect, compiledSource, shardSpec, dsl,
                targetDefaultSchema, targetColMetasByTargetId, transformEngine, transformCtx, dirtySink,
                readerExecutor, cancelled, paused, fetchSize, queueCapacity,
                liveBatchRead, liveBatchWrite, liveBatchDirty, null);
    }

    public ShardMetrics runShard(
            Connection srcConn,
            Connection tgtConn,
            DbDialect srcDialect,
            DbDialect tgtDialect,
            SourceSqlBuilder.CompiledSourceSql compiledSource,
            ShardSpec shardSpec,
            MappingJobDsl dsl,
            String targetDefaultSchema,
            Map<String, List<ColumnMeta>> targetColMetasByTargetId,
            TransformEngine transformEngine,
            TransformEngine.TransformContext transformCtx,
            DirtyRecordSink dirtySink,
            ExecutorService readerExecutor,
            AtomicBoolean cancelled,
            AtomicBoolean paused,
            int fetchSize,
            int queueCapacity,
            AtomicLong liveBatchRead,
            AtomicLong liveBatchWrite,
            AtomicLong liveBatchDirty,
            PipelineOptions options) throws Exception {

        final PipelineOptions opts = options != null ? options : new PipelineOptions();
        final ShardMetrics metrics = opts.getMetrics() != null ? opts.getMetrics() : new ShardMetrics();
        final long shardStartNs = System.nanoTime();
        metrics.startNanos = shardStartNs;
        if (dirtySink != null) {
            dirtySink.setCancelledFlag(cancelled);
        }
        final long maxHeapMb = Runtime.getRuntime().maxMemory() / (1024L * 1024L);
        final boolean largeHeap = maxHeapMb >= LARGE_HEAP_THRESHOLD_MB;
        final int maxCommitBatchCount = largeHeap ? LARGE_HEAP_MAX_COMMIT_BATCH_COUNT : DEFAULT_MAX_COMMIT_BATCH_COUNT;
        final int maxCombinedCommitRows = largeHeap ? LARGE_HEAP_MAX_COMBINED_COMMIT_ROWS : MAX_COMBINED_COMMIT_ROWS;
        final int wideTableMaxCells = largeHeap ? LARGE_HEAP_WIDE_TABLE_MAX_CELLS_PER_BATCH : WIDE_TABLE_MAX_CELLS_PER_BATCH;
        final boolean hasLobColumns = detectLobColumns(compiledSource, dsl, targetColMetasByTargetId);
        final int maxColumnCount = detectMaxColumnCount(compiledSource, dsl);
        final boolean isWideTable = maxColumnCount > WIDE_TABLE_COL_THRESHOLD;
        final int effectiveFetchSize = hasLobColumns ? Math.min(Math.max(100, fetchSize), LOB_MAX_FETCH_SIZE) : Math.max(200, fetchSize);
        final int effectiveQueueCap = hasLobColumns ? Math.min(Math.max(2, queueCapacity), 4) : Math.max(4, queueCapacity);
        final int chunkLimit = hasLobColumns ? 100 : (isWideTable ? 250 : (largeHeap ? LARGE_HEAP_CHUNK_LIMIT : DEFAULT_CHUNK_LIMIT));
        final int effectiveCommitCount = hasLobColumns
                ? 1 : Math.min(maxCommitBatchCount, Math.max(1, opts.getCommitBatchCount()));
        if (hasLobColumns) {
            log.info("Detected mapped CLOB/BLOB/TEXT columns on shard #{}; auto-throttling fetchSize={}, batchSize<={}, queueCap={}, chunk={}",
                    shardSpec.getShardIndex(), effectiveFetchSize, LOB_MAX_BATCH_SIZE, effectiveQueueCap, chunkLimit);
        }
        final boolean needCursorTxn = isPostgresFamilySource(srcDialect);
        final BoundSql shardSql = srcDialect.splitStrategy().buildShardSql(
                compiledSource.getSql(), shardSpec, srcDialect.sqlQuoter());
        final BlockingQueue<List<RowData>> queue = new ArrayBlockingQueue<List<RowData>>(effectiveQueueCap);
        final AtomicReference<RowSchema> schemaRef = new AtomicReference<RowSchema>();
        final AtomicReference<Throwable> readerErr = new AtomicReference<Throwable>();
        final AtomicReference<Throwable> writerErr = new AtomicReference<Throwable>();
        final AtomicBoolean writerAborted = new AtomicBoolean(false);
        final AtomicBoolean hasCommitted = new AtomicBoolean(false);
        final AtomicBoolean stopBeforeCommit = new AtomicBoolean(false);

        // 1. Async Reader thread with JDBC streaming fetchSize + PG/openGauss server-side cursor + bounded queue backpressure
        Future<?> readerFuture = readerExecutor.submit(new Runnable() {
            @Override
            public void run() {
                boolean changedAutoCommit = false;
                try {
                    if (needCursorTxn && srcConn.getAutoCommit()) {
                        srcConn.setAutoCommit(false);
                        changedAutoCommit = true;
                        log.debug("Enabled server-side cursor transaction (autoCommit=false, fetchSize={}) for {} shard #{}",
                                effectiveFetchSize, srcDialect.dbType(), shardSpec.getShardIndex());
                    }
                    try (PreparedStatement ps = srcConn.prepareStatement(
                            shardSql.getSql(), ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY)) {
                        ps.setFetchSize(effectiveFetchSize);
                        List<Object> params = shardSql.getParams();
                        for (int i = 0; i < params.size(); i++) {
                            ps.setObject(i + 1, params.get(i));
                        }
                        long readSegmentStartNs = System.nanoTime();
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
                            schemaRef.set(rowSchema);

                            List<RowData> chunk = new ArrayList<RowData>(chunkLimit);
                            while (rs.next()) {
                                if (cancelled.get() || stopBeforeCommit.get() || writerAborted.get()
                                        || dirtySink.isFused() || Thread.currentThread().isInterrupted()) {
                                    break;
                                }
                                RowData row = new RowData(colCount);
                                for (int i = 1; i <= colCount; i++) {
                                    row.set(i - 1, srcDialect.typeMapper().readValue(rs, i, colMetasArr[i - 1]));
                                }
                                chunk.add(row);
                                if (chunk.size() >= chunkLimit) {
                                    long beforeOfferNs = System.nanoTime();
                                    metrics.readNs.addAndGet(Math.max(0L, beforeOfferNs - readSegmentStartNs));
                                    offerWithCancel(queue, chunk, cancelled, stopBeforeCommit, writerAborted, dirtySink);
                                    long afterOfferNs = System.nanoTime();
                                    metrics.readerBackpressureNs.addAndGet(Math.max(0L, afterOfferNs - beforeOfferNs));
                                    chunk = new ArrayList<RowData>(chunkLimit);
                                    readSegmentStartNs = afterOfferNs;
                                }
                            }
                            long afterLoopNs = System.nanoTime();
                            metrics.readNs.addAndGet(Math.max(0L, afterLoopNs - readSegmentStartNs));
                            if (!chunk.isEmpty() && !cancelled.get() && !stopBeforeCommit.get()
                                    && !writerAborted.get() && !dirtySink.isFused()) {
                                long beforeFinalOfferNs = System.nanoTime();
                                offerWithCancel(queue, chunk, cancelled, stopBeforeCommit, writerAborted, dirtySink);
                                metrics.readerBackpressureNs.addAndGet(Math.max(0L, System.nanoTime() - beforeFinalOfferNs));
                            }
                        }
                    }
                } catch (Throwable t) {
                    if (!cancelled.get() && !stopBeforeCommit.get() && !writerAborted.get() && !dirtySink.isFused()) {
                        readerErr.set(t);
                    }
                } finally {
                    if (changedAutoCommit) {
                        boolean wasInterrupted = Thread.interrupted();
                        try {
                            try {
                                srcConn.rollback();
                            } catch (Exception rollbackEx) {
                                log.debug("Source cursor transaction rollback warning on shard #{}: {}",
                                        shardSpec.getShardIndex(), rollbackEx.getMessage());
                            }
                            try {
                                srcConn.setAutoCommit(true);
                            } catch (Exception acEx) {
                                log.warn("Failed to restore source connection autoCommit=true on shard #{}: {}",
                                        shardSpec.getShardIndex(), acEx.getMessage());
                            }
                        } finally {
                            if (wasInterrupted) {
                                Thread.currentThread().interrupt();
                            }
                        }
                    }
                    // Non-deadlocking poison pill enqueue: abort if consumer already exited early
                    try {
                        while (!cancelled.get() && !stopBeforeCommit.get() && !writerAborted.get() && !dirtySink.isFused()) {
                            if (queue.offer(POISON_PILL, 200, TimeUnit.MILLISECONDS)) {
                                break;
                            }
                        }
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        });

        // 2. Open writer sessions & micro-batch buffers for each target table in this M:N Job
        final Map<String, TableWriteSession> sessions = new LinkedHashMap<String, TableWriteSession>();
        final Map<String, List<TargetRow>> buffers = new LinkedHashMap<String, List<TargetRow>>();
        final Map<String, Integer> flushThresholds = new java.util.concurrent.ConcurrentHashMap<String, Integer>();
        final TargetLookupCache targetLookupCache =
                (transformCtx != null && transformCtx.getTargetLookup() instanceof TargetLookupCache)
                        ? (TargetLookupCache) transformCtx.getTargetLookup() : null;
        final TargetLookupCache sourceLookupCache =
                (transformCtx != null && transformCtx.getSourceLookup() instanceof TargetLookupCache)
                        ? (TargetLookupCache) transformCtx.getSourceLookup() : null;
        final boolean singleTargetSession = dsl.getTargets().size() == 1;
        final boolean useAsyncWriter = opts.isEnableAsyncWriter() && opts.getWriterExecutor() != null;
        final BlockingQueue<WriteTask> writeQueue = useAsyncWriter
                ? new ArrayBlockingQueue<WriteTask>((hasLobColumns || isWideTable) ? 1 : 2) : null;
        final CountDownLatch writerExited = useAsyncWriter ? new CountDownLatch(1) : null;
        Future<?> writerFuture = null;

        try {
            for (MappingJobDsl.TargetTableSpec ts : dsl.getTargets()) {
                String tKey = ts.getTargetId() != null ? ts.getTargetId() : ts.getTable();
                String tSchema = (ts.getSchema() != null && !ts.getSchema().trim().isEmpty())
                        ? ts.getSchema().trim() : targetDefaultSchema;
                TargetWriteSpec writeSpec = new TargetWriteSpec();
                writeSpec.setSchema(tSchema);
                writeSpec.setTable(ts.getTable());
                writeSpec.setWriteMode(ts.getWriteStrategy() != null ? ts.getWriteStrategy().getWriteMode() : "AUTO");
                int bs = (ts.getWriteStrategy() != null && ts.getWriteStrategy().getBatchSize() > 0)
                        ? ts.getWriteStrategy().getBatchSize() : 5000;
                if (hasLobColumns) {
                    bs = Math.min(bs, LOB_MAX_BATCH_SIZE);
                }
                writeSpec.setBatchSize(bs);
                writeSpec.setCommitBatchCount(effectiveCommitCount);
                writeSpec.setSingleTargetSession(singleTargetSession);
                writeSpec.setAsyncCommit(opts.isOpengaussAsyncCommit());
                writeSpec.setEnableStagingUpsert(opts.isEnableStagingUpsert());

                // Align target columns strictly to fieldMappings order
                List<ColumnMeta> allCols = targetColMetasByTargetId.get(tKey);
                Map<String, ColumnMeta> colByName = new HashMap<String, ColumnMeta>();
                if (allCols != null) {
                    for (ColumnMeta c : allCols) {
                        colByName.put(c.getName().toLowerCase(), c);
                    }
                }
                List<ColumnMeta> orderedCols = new ArrayList<ColumnMeta>();
                List<String> pkCols = new ArrayList<String>();
                for (MappingJobDsl.FieldMappingSpec fm : MappingJobDsl.effectiveFieldMappings(ts)) {
                    String tgtColName = fm.getTargetCol().trim();
                    ColumnMeta cm = colByName.get(tgtColName.toLowerCase());
                    if (cm == null) {
                        cm = new ColumnMeta();
                        cm.setName(tgtColName);
                    }
                    orderedCols.add(cm);
                    if (cm.isPrimaryKey() && !pkCols.contains(cm.getName())) {
                        pkCols.add(cm.getName());
                    }
                }
                if (pkCols.isEmpty() && ts.getPkStrategy() != null
                        && ts.getPkStrategy().getPkColumn() != null
                        && !ts.getPkStrategy().getPkColumn().trim().isEmpty()) {
                    pkCols.add(ts.getPkStrategy().getPkColumn().trim());
                }
                writeSpec.setTargetColumns(orderedCols);
                writeSpec.setPkColumns(pkCols);
                int colCount = Math.max(orderedCols.size(),
                        compiledSource != null && compiledSource.getColumnAliases() != null
                                ? compiledSource.getColumnAliases().size() : 0);
                int triggerSize = Math.min(maxCombinedCommitRows, Math.max(bs, bs * effectiveCommitCount));
                if (!hasLobColumns && colCount > WIDE_TABLE_COL_THRESHOLD) {
                    int wideCap = Math.max(500, wideTableMaxCells / colCount);
                    if (wideCap < triggerSize) {
                        triggerSize = wideCap;
                        log.info("Wide table detected ({} cols) on shard #{} target {}; adapting flush triggerSize={}",
                                colCount, shardSpec.getShardIndex(), ts.getTable(), triggerSize);
                    }
                }
                writeSpec.setBatchSize(Math.min(bs, triggerSize));
                sessions.put(tKey, tgtDialect.bulkWriter().openSession(tgtConn, writeSpec));
                buffers.put(tKey, new ArrayList<TargetRow>(Math.min(triggerSize, 4096)));
                flushThresholds.put(tKey, triggerSize);
            }

            if (useAsyncWriter) {
                writerFuture = opts.getWriterExecutor().submit(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            while (true) {
                                WriteTask task = writeQueue.poll(200, TimeUnit.MILLISECONDS);
                                if (task == null) {
                                    if (cancelled.get() || stopBeforeCommit.get() || dirtySink.isFused()
                                            || Thread.currentThread().isInterrupted()) {
                                        break;
                                    }
                                    continue;
                                }
                                if (task == WRITE_POISON_PILL) {
                                    break;
                                }
                                if (cancelled.get() || dirtySink.isFused()) {
                                    break;
                                }
                                flushBuffer(task.targetKey, task.session, task.rows, flushThresholds,
                                        dirtySink, metrics, liveBatchWrite, liveBatchDirty);
                            }
                        } catch (Throwable t) {
                            if (!cancelled.get() && !stopBeforeCommit.get()) {
                                writerErr.set(t);
                                writerAborted.set(true);
                            }
                        } finally {
                            writerExited.countDown();
                        }
                    }
                });
            }

            // 3. Consume chunks -> batch prefetch lookups -> transform -> dispatch micro-batches (sync or async double-buffered)
            TransformEngine.PreparedTransformPlan preparedPlan = null;
            TransformEngine.ReusableRowEnv reusableEnv = null;
            LookupBatchPrefetcher lookupPrefetcher = opts.getLookupPrefetcher();
            final int lookupBatchSize = opts.getLookupBatchSize() > 0 ? opts.getLookupBatchSize() : 300;
            final int lookupCompositeBatchSize = opts.getLookupCompositeBatchSize() > 0 ? opts.getLookupCompositeBatchSize() : 150;
            boolean hasAnyLookups = (lookupPrefetcher != null
                    && (lookupPrefetcher.hasTargetLookups() || lookupPrefetcher.hasActiveSourceLookups()))
                    || (lookupPrefetcher == null && (targetLookupCache != null || sourceLookupCache != null)
                    && LookupBatchPrefetcher.hasAnyLookups(dsl));
            final TransformEngine.TargetRowSink rowSink = new TransformEngine.TargetRowSink() {
                @Override
                public void accept(String targetKey, TargetRow targetRow) {
                    List<TargetRow> buf = buffers.get(targetKey);
                    if (buf != null) {
                        buf.add(targetRow);
                    }
                }
            };

            while (true) {
                if (writerAborted.get() || cancelled.get() || dirtySink.isFused()) {
                    break;
                }
                long pollStartNs = System.nanoTime();
                List<RowData> chunk = queue.poll(500, TimeUnit.MILLISECONDS);
                if (chunk == null) {
                    if (readerFuture.isDone() && queue.isEmpty()) {
                        break;
                    }
                    metrics.readStarveNs.addAndGet(Math.max(0L, System.nanoTime() - pollStartNs));
                    continue;
                }
                if (chunk == POISON_PILL) {
                    break;
                }
                metrics.readStarveNs.addAndGet(Math.max(0L, System.nanoTime() - pollStartNs));
                RowSchema rowSchema = schemaRef.get();
                if (preparedPlan == null && rowSchema != null) {
                    preparedPlan = transformEngine.preparePlan(
                            rowSchema, dsl, targetColMetasByTargetId,
                            opts.isEnableClientNotNullPrecheck(),
                            compiledSource != null ? compiledSource.getPushedSourceLookups() : null);
                    reusableEnv = preparedPlan.newReusableEnv();
                }
                if (lookupPrefetcher == null && rowSchema != null
                        && (targetLookupCache != null || sourceLookupCache != null) && hasAnyLookups) {
                    lookupPrefetcher = LookupBatchPrefetcher.compile(dsl, rowSchema);
                    if (compiledSource != null && !compiledSource.getPushedSourceLookupKeys().isEmpty()) {
                        lookupPrefetcher.markPushedSourceLookups(compiledSource.getPushedSourceLookupKeys());
                    }
                    hasAnyLookups = lookupPrefetcher.hasTargetLookups() || lookupPrefetcher.hasActiveSourceLookups();
                }
                boolean chunkScopeActive = false;
                if (!chunk.isEmpty() && (targetLookupCache != null || sourceLookupCache != null)) {
                    if (targetLookupCache != null) {
                        targetLookupCache.beginChunkPrefetchScope();
                    }
                    if (sourceLookupCache != null) {
                        sourceLookupCache.beginChunkPrefetchScope();
                    }
                    chunkScopeActive = true;
                }
                try {
                    if (lookupPrefetcher != null && rowSchema != null && !chunk.isEmpty()
                            && (targetLookupCache != null || sourceLookupCache != null)) {
                        if (paused.get() && !hasCommitted.get()) {
                            stopBeforeCommit.set(true);
                            metrics.pausedBeforeCommit = true;
                            break;
                        }
                        if (!cancelled.get() && !writerAborted.get() && !dirtySink.isFused()) {
                            long lookupStartNs = System.nanoTime();
                            lookupPrefetcher.prefetchChunk(
                                    chunk, rowSchema, targetLookupCache, sourceLookupCache,
                                    lookupBatchSize, lookupCompositeBatchSize, cancelled);
                            metrics.lookupNs.addAndGet(Math.max(0L, System.nanoTime() - lookupStartNs));
                        }
                    }

                    long chunkRead = 0L;
                    long lastReadFlushMs = hasAnyLookups ? System.currentTimeMillis() : 0L;
                    final long chunkTransformStartNs = System.nanoTime();
                    long chunkFlushWaitNs = 0L;
                    for (int rIdx = 0; rIdx < chunk.size(); rIdx++) {
                        RowData row = chunk.get(rIdx);
                        chunk.set(rIdx, null);
                        if (cancelled.get() || writerAborted.get() || dirtySink.isFused()) {
                            break;
                        }
                        if (paused.get() && !hasCommitted.get()) {
                            stopBeforeCommit.set(true);
                            metrics.pausedBeforeCommit = true;
                            break;
                        }
                        chunkRead++;
                        try {
                            transformEngine.transformRowInto(
                                    row, rowSchema, dsl, targetColMetasByTargetId,
                                    tgtDialect.typeMapper(), transformCtx, preparedPlan, reusableEnv, rowSink);

                            boolean anyThresholdHit = false;
                            boolean firstLookupFlush = hasAnyLookups && !hasCommitted.get();
                            for (Map.Entry<String, List<TargetRow>> entry : buffers.entrySet()) {
                                String tKey = entry.getKey();
                                List<TargetRow> buf = entry.getValue();
                                int triggerSize = flushThresholds.get(tKey).intValue();
                                int effectiveTrigger = firstLookupFlush ? Math.min(triggerSize, 1000) : triggerSize;
                                if (buf.size() >= effectiveTrigger) {
                                    anyThresholdHit = true;
                                    break;
                                }
                            }
                            if (anyThresholdHit) {
                                if (paused.get() && !hasCommitted.get()) {
                                    stopBeforeCommit.set(true);
                                    metrics.pausedBeforeCommit = true;
                                } else {
                                    hasCommitted.set(true);
                                    // Flush ALL non-empty targets in declared order (dsl.targets order) so parent tables
                                    // always flush & commit before child tables in 1:N multi-target jobs (preventing FK violations).
                                    for (Map.Entry<String, List<TargetRow>> entry : buffers.entrySet()) {
                                        String tKey = entry.getKey();
                                        List<TargetRow> buf = entry.getValue();
                                        if (buf.isEmpty()) {
                                            continue;
                                        }
                                        int triggerSize = flushThresholds.get(tKey).intValue();
                                        if (useAsyncWriter) {
                                            // Swap ownership for zero-copy double buffering
                                            entry.setValue(new ArrayList<TargetRow>(Math.min(triggerSize, 4096)));
                                            long offerStartNs = System.nanoTime();
                                            boolean offered = offerWriteTask(writeQueue, new WriteTask(tKey, sessions.get(tKey), buf),
                                                    cancelled, stopBeforeCommit, writerAborted, dirtySink);
                                            long offerElapsedNs = Math.max(0L, System.nanoTime() - offerStartNs);
                                            metrics.writeBackpressureNs.addAndGet(offerElapsedNs);
                                            chunkFlushWaitNs += offerElapsedNs;
                                            if (!offered) {
                                                releaseRowBuffer(buf);
                                                break;
                                            }
                                        } else {
                                            long syncFlushStartNs = System.nanoTime();
                                            flushBuffer(tKey, sessions.get(tKey), buf, flushThresholds,
                                                    dirtySink, metrics, liveBatchWrite, liveBatchDirty);
                                            chunkFlushWaitNs += Math.max(0L, System.nanoTime() - syncFlushStartNs);
                                        }
                                    }
                                }
                            }
                            if (stopBeforeCommit.get() || writerAborted.get()) {
                                break;
                            }
                        } catch (TransformEngine.TransformRowException trEx) {
                            if (chunkRead > 0L) {
                                flushReadCounters(chunkRead, metrics, liveBatchRead, dirtySink);
                                chunkRead = 0L;
                                if (hasAnyLookups) {
                                    lastReadFlushMs = System.currentTimeMillis();
                                }
                            }
                            metrics.dirtyRows.incrementAndGet();
                            if (liveBatchDirty != null) {
                                liveBatchDirty.incrementAndGet();
                            }
                            String pk = rowSchema != null ? rowSchema.extractSourcePk(row) : row.getSourcePk();
                            dirtySink.onDirtyRow(trEx.getTargetTable(),
                                    new TargetRow(pk, row.toMap(rowSchema), trEx.getPartialValues()),
                                    "TRANSFORM", trEx.getErrorType(), trEx.getMessage());
                        } catch (Exception transformEx) {
                            if (chunkRead > 0L) {
                                flushReadCounters(chunkRead, metrics, liveBatchRead, dirtySink);
                                chunkRead = 0L;
                                if (hasAnyLookups) {
                                    lastReadFlushMs = System.currentTimeMillis();
                                }
                            }
                            metrics.dirtyRows.incrementAndGet();
                            if (liveBatchDirty != null) {
                                liveBatchDirty.incrementAndGet();
                            }
                            String firstTable = dsl.getTargets().isEmpty() ? "UNKNOWN" : dsl.getTargets().get(0).getTable();
                            String pk = rowSchema != null ? rowSchema.extractSourcePk(row) : row.getSourcePk();
                            dirtySink.onDirtyRow(firstTable, new TargetRow(pk, row.toMap(rowSchema), null),
                                    "TRANSFORM", "TRANSFORM_ERR", transformEx.getMessage());
                        }
                        if (hasAnyLookups && chunkRead > 0L) {
                            long now = System.currentTimeMillis();
                            if (chunkRead >= 50L || (now - lastReadFlushMs) >= 1000L) {
                                flushReadCounters(chunkRead, metrics, liveBatchRead, dirtySink);
                                chunkRead = 0L;
                                lastReadFlushMs = now;
                            }
                        }
                    }
                    long chunkLoopElapsedNs = Math.max(0L, System.nanoTime() - chunkTransformStartNs);
                    metrics.transformNs.addAndGet(Math.max(0L, chunkLoopElapsedNs - chunkFlushWaitNs));
                    if (chunkRead > 0L) {
                        flushReadCounters(chunkRead, metrics, liveBatchRead, dirtySink);
                    }
                } finally {
                    if (chunkScopeActive) {
                        clearChunkScopeQuietly(targetLookupCache);
                        clearChunkScopeQuietly(sourceLookupCache);
                    }
                }
                if (stopBeforeCommit.get() || cancelled.get() || writerAborted.get() || dirtySink.isFused()) {
                    break;
                }
            }

            // Flush remaining rows: if paused BEFORE any commit, discard buffer cleanly so Resume has 0 duplicates;
            // if already committed >= 1 batch, flush remaining rows to finish this shard cleanly!
            if (!cancelled.get() && !stopBeforeCommit.get() && !writerAborted.get() && !dirtySink.isFused()) {
                if (paused.get() && !hasCommitted.get()) {
                    metrics.pausedBeforeCommit = true;
                } else {
                    for (Map.Entry<String, List<TargetRow>> entry : buffers.entrySet()) {
                        String tKey = entry.getKey();
                        List<TargetRow> rem = entry.getValue();
                        if (!rem.isEmpty()) {
                            hasCommitted.set(true);
                            if (useAsyncWriter) {
                                entry.setValue(Collections.<TargetRow>emptyList());
                                long offerStartNs = System.nanoTime();
                                offerWriteTask(writeQueue, new WriteTask(tKey, sessions.get(tKey), rem),
                                        cancelled, stopBeforeCommit, writerAborted, dirtySink);
                                metrics.writeBackpressureNs.addAndGet(Math.max(0L, System.nanoTime() - offerStartNs));
                            } else {
                                flushBuffer(tKey, sessions.get(tKey), rem, flushThresholds,
                                        dirtySink, metrics, liveBatchWrite, liveBatchDirty);
                            }
                        }
                    }
                }
            }

            if (useAsyncWriter) {
                boolean earlyWriterStop = cancelled.get() || stopBeforeCommit.get() || writerAborted.get() || dirtySink.isFused();
                if (earlyWriterStop) {
                    writeQueue.clear();
                    writeQueue.offer(WRITE_POISON_PILL);
                } else {
                    while (!cancelled.get() && !writerAborted.get() && !dirtySink.isFused()) {
                        if (writeQueue.offer(WRITE_POISON_PILL, 200, TimeUnit.MILLISECONDS)) {
                            break;
                        }
                    }
                }
                if (writerFuture != null) {
                    try {
                        writerFuture.get();
                    } catch (CancellationException ignored) {
                    }
                }
            }

            if (metrics.pausedBeforeCommit && liveBatchRead != null) {
                // Roll back uncommitted read/dirty deltas from live counters
                liveBatchRead.addAndGet(-metrics.readRows.get());
                if (liveBatchDirty != null) {
                    liveBatchDirty.addAndGet(-metrics.dirtyRows.get());
                }
            }
            boolean earlyExit = cancelled.get() || stopBeforeCommit.get() || writerAborted.get() || dirtySink.isFused();
            if (earlyExit) {
                // Prevent full-queue deadlock: clear queue and interrupt reader before awaiting termination
                queue.clear();
                readerFuture.cancel(true);
            }
            try {
                readerFuture.get();
            } catch (CancellationException ignored) {
                if (!earlyExit) {
                    throw ignored;
                }
            }
            if (writerErr.get() != null) {
                Throwable we = writerErr.get();
                if (we instanceof Exception) {
                    throw (Exception) we;
                }
                throw new RuntimeException("Writer failed: " + we.getMessage(), we);
            }
            if (readerErr.get() != null && !earlyExit) {
                throw new RuntimeException("Reader failed: " + readerErr.get().getMessage(), readerErr.get());
            }
            return metrics;
        } finally {
            clearChunkScopeQuietly(targetLookupCache);
            clearChunkScopeQuietly(sourceLookupCache);
            queue.clear();
            if (!readerFuture.isDone()) {
                readerFuture.cancel(true);
                try {
                    readerFuture.get(3, TimeUnit.SECONDS);
                } catch (Exception ignored) {
                }
            }
            if (writeQueue != null) {
                writerAborted.set(true);
                List<WriteTask> drained = new ArrayList<WriteTask>();
                writeQueue.drainTo(drained);
                for (WriteTask dt : drained) {
                    if (dt != null && dt != WRITE_POISON_PILL) {
                        releaseRowBuffer(dt.rows);
                    }
                }
                writeQueue.offer(WRITE_POISON_PILL);
            }
            // Wait/join writer thread cleanly BEFORE closing JDBC sessions to avoid close-while-writing races
            if (writerFuture != null) {
                if (!writerFuture.isDone()) {
                    try {
                        writerFuture.get(30, TimeUnit.SECONDS);
                    } catch (Exception ignored) {
                        writerFuture.cancel(true);
                    }
                }
                if (writerExited != null && writerExited.getCount() > 0) {
                    boolean interrupted = Thread.interrupted();
                    try {
                        writerExited.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException ie) {
                        interrupted = true;
                    } finally {
                        if (interrupted) {
                            Thread.currentThread().interrupt();
                        }
                    }
                }
            }
            for (List<TargetRow> remBuf : buffers.values()) {
                releaseRowBuffer(remBuf);
            }
            buffers.clear();
            if (dirtySink != null) {
                dirtySink.flush();
            }
            for (TableWriteSession s : sessions.values()) {
                try {
                    s.close();
                } catch (Exception ignored) {
                }
            }
            metrics.wallClockNs.set(Math.max(0L, System.nanoTime() - shardStartNs));
        }
    }

    private static void clearChunkScopeQuietly(TargetLookupCache cache) {
        if (cache != null) {
            try {
                cache.clearChunkPrefetchScope();
            } catch (Exception ignored) {
            }
        }
    }

    private void flushReadCounters(long delta, ShardMetrics metrics, AtomicLong liveBatchRead, DirtyRecordSink dirtySink) {
        metrics.readRows.addAndGet(delta);
        if (liveBatchRead != null) {
            liveBatchRead.addAndGet(delta);
        }
        if (dirtySink != null) {
            dirtySink.recordReadBatch(delta);
        }
    }

    private void flushBuffer(String targetKey, TableWriteSession session, List<TargetRow> buf,
                             Map<String, Integer> flushThresholds,
                             DirtyRecordSink dirtySink, ShardMetrics metrics,
                             AtomicLong liveBatchWrite, AtomicLong liveBatchDirty) throws Exception {
        if (buf == null || buf.isEmpty()) return;
        long writeStartNs = System.nanoTime();
        WriteBatchResult res = null;
        try {
            res = session.writeBatch(buf, dirtySink);
            long totalWriteNs = Math.max(0L, System.nanoTime() - writeStartNs);
            long commitNs = Math.max(0L, res.getCommitNanos());
            metrics.writeExecNs.addAndGet(Math.max(0L, totalWriteNs - commitNs));
            metrics.commitNs.addAndGet(commitNs);
            metrics.writeRows.addAndGet(res.getWrittenCount());
            metrics.dirtyRows.addAndGet(res.getDirtyCount());
            if (liveBatchWrite != null && res.getWrittenCount() > 0) {
                liveBatchWrite.addAndGet(res.getWrittenCount());
            }
            if (liveBatchDirty != null && res.getDirtyCount() > 0) {
                liveBatchDirty.addAndGet(res.getDirtyCount());
            }
            // Adaptive batch-size backoff when DB-side dirty rows occur: avoid packing 20,000 rows into failing CopyIn/MERGE batches
            if (res.getDirtyCount() > 0 && targetKey != null && flushThresholds != null) {
                Integer cur = flushThresholds.get(targetKey);
                if (cur != null && cur.intValue() > 500) {
                    flushThresholds.put(targetKey, 500);
                }
            }
        } catch (Exception ex) {
            if (res == null) {
                metrics.writeExecNs.addAndGet(Math.max(0L, System.nanoTime() - writeStartNs));
            }
            throw ex;
        } finally {
            releaseRowBuffer(buf);
        }
    }

    private static void releaseRowBuffer(List<TargetRow> buf) {
        if (buf == null || buf.isEmpty()) {
            return;
        }
        for (int i = 0; i < buf.size(); i++) {
            TargetRow tr = buf.get(i);
            if (tr != null) {
                tr.setLazySourceRow(null);
                tr.setLazySourceSchema(null);
                tr.setSourceRowSnapshot(null);
                tr.setValues(null);
            }
        }
        try {
            buf.clear();
        } catch (UnsupportedOperationException ignored) {
            // Collections.emptyList() guard
        }
    }

    private static boolean isPostgresFamilySource(DbDialect srcDialect) {
        if (srcDialect == null || srcDialect.dbType() == null) {
            return false;
        }
        String t = srcDialect.dbType().trim().toUpperCase();
        return "POSTGRESQL".equals(t) || "OPENGAUSS".equals(t) || "GAUSSDB".equals(t)
                || "POSTGRES".equals(t) || "PG".equals(t);
    }

    private static int detectMaxColumnCount(SourceSqlBuilder.CompiledSourceSql compiledSource, MappingJobDsl dsl) {
        int maxCols = 0;
        if (compiledSource != null && compiledSource.getColumnAliases() != null) {
            maxCols = Math.max(maxCols, compiledSource.getColumnAliases().size());
        }
        if (dsl != null && dsl.getTargets() != null) {
            for (MappingJobDsl.TargetTableSpec ts : dsl.getTargets()) {
                if (ts != null) {
                    maxCols = Math.max(maxCols, MappingJobDsl.effectiveFieldMappings(ts).size());
                }
            }
        }
        return maxCols;
    }

    private boolean detectLobColumns(SourceSqlBuilder.CompiledSourceSql compiledSource,
                                     MappingJobDsl dsl,
                                     Map<String, List<ColumnMeta>> targetColMetasByTargetId) {
        if (compiledSource != null && compiledSource.getColumnMetas() != null) {
            for (ColumnMeta cm : compiledSource.getColumnMetas()) {
                if (isLobType(cm)) return true;
            }
        }
        if (dsl != null && dsl.getTargets() != null && targetColMetasByTargetId != null) {
            for (MappingJobDsl.TargetTableSpec ts : dsl.getTargets()) {
                String tKey = ts.getTargetId() != null ? ts.getTargetId() : ts.getTable();
                List<ColumnMeta> allCols = targetColMetasByTargetId.get(tKey);
                List<MappingJobDsl.FieldMappingSpec> effMappings = MappingJobDsl.effectiveFieldMappings(ts);
                if (allCols == null || effMappings.isEmpty()) continue;
                Map<String, ColumnMeta> byLower = new HashMap<String, ColumnMeta>();
                for (ColumnMeta c : allCols) {
                    byLower.put(c.getName().toLowerCase(), c);
                }
                for (MappingJobDsl.FieldMappingSpec fm : effMappings) {
                    ColumnMeta cm = byLower.get(fm.getTargetCol().trim().toLowerCase());
                    if (isLobType(cm)) return true;
                }
            }
        }
        return false;
    }

    private boolean isLobType(ColumnMeta cm) {
        if (cm == null) return false;
        if (cm.getCanonicalType() == CanonicalType.BLOB
                || cm.getCanonicalType() == CanonicalType.TEXT
                || cm.getCanonicalType() == CanonicalType.BYTES) {
            return true;
        }
        String nt = cm.getNativeType() != null ? cm.getNativeType().toUpperCase() : "";
        return nt.contains("CLOB") || nt.contains("BLOB") || nt.contains("BFILE") || nt.contains("IMAGE");
    }

    private void offerWithCancel(BlockingQueue<List<RowData>> queue, List<RowData> chunk,
                                 AtomicBoolean cancelled, AtomicBoolean paused, AtomicBoolean writerAborted,
                                 DirtyRecordSink dirtySink) throws InterruptedException {
        while (!cancelled.get() && !paused.get() && !writerAborted.get()
                && (dirtySink == null || !dirtySink.isFused())) {
            if (queue.offer(chunk, 200, TimeUnit.MILLISECONDS)) {
                return;
            }
        }
    }

    private boolean offerWriteTask(BlockingQueue<WriteTask> queue, WriteTask task,
                                   AtomicBoolean cancelled, AtomicBoolean stopBeforeCommit, AtomicBoolean writerAborted,
                                   DirtyRecordSink dirtySink) throws InterruptedException {
        while (!cancelled.get() && !stopBeforeCommit.get() && !writerAborted.get()
                && (dirtySink == null || !dirtySink.isFused())) {
            if (queue.offer(task, 200, TimeUnit.MILLISECONDS)) {
                return true;
            }
        }
        return false;
    }
}
