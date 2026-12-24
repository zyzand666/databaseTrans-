package com.company.migrator.engine;

import com.company.migrator.common.SnowflakeIdGenerator;
import com.company.migrator.datasource.DynamicDataSourceManager;
import com.company.migrator.dto.dsl.MappingJobDsl;
import com.company.migrator.spi.DbDialect;
import com.company.migrator.spi.impl.generic.H2Dialect;
import com.company.migrator.spi.model.ColumnMeta;
import com.company.migrator.spi.model.ShardSpec;
import com.company.migrator.spi.model.TargetRow;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.mockito.Mockito;

/**
 * Isolated performance benchmark suite for:
 * 1) Commit 33e87609: Pre-SQL + Post-SQL dual-phase execution overhead, concurrent shard handoff, and guard latency.
 * 2) Commit 1ac8b0fe: 1-to-N multi-table split with shared PK/formula, route-guarded sequence continuity, and row explode.
 *
 * Uses strictly isolated in-memory H2 databases; never touches ./data/.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
public class OptimizationPerfBenchmarkTest {

    private static final double MB = 1024.0 * 1024.0;

    private static double usedHeapMb() {
        Runtime rt = Runtime.getRuntime();
        return (rt.totalMemory() - rt.freeMemory()) / MB;
    }

    private static double gcAndMeasureHeapMb() {
        System.gc();
        try {
            Thread.sleep(40);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        return usedHeapMb();
    }

    private static DirtyRecordSink newNoOpDirtySink(Map<String, List<ColumnMeta>> colsByTable) {
        return new DirtyRecordSink(
                1L, "BENCH_BATCH", 1L, 1L, 1000, 0.1,
                null, null, new ObjectMapper(), colsByTable,
                new AtomicInteger(0), new AtomicLong(0)) {
            @Override
            public void onDirtyRow(String targetTable, TargetRow row, String stage, String errorType, String errorMsg) {
                throw new AssertionError("Unexpected dirty row on " + targetTable + ": " + errorType + " - " + errorMsg);
            }

            @Override
            public void flush() {
            }
        };
    }

    // =========================================================================
    // Benchmark A: Pre-SQL + Post-SQL Throughput & Overhead (10k and 50k rows)
    // =========================================================================

    @Test
    @Order(1)
    void benchmarkA_PreAndPostSqlThroughputAndOverhead() throws Exception {
        System.out.println("\n================ BENCHMARK A: Pre-SQL + Post-SQL Throughput & Overhead ================");
        // Warmup run (2,000 rows) to trigger JIT compilation before timed runs
        runBenchAScenario("WARMUP", 2_000, 200, 1, 1);

        int[] rowCounts = new int[]{10_000, 50_000};
        for (int rows : rowCounts) {
            int staleRows = rows == 10_000 ? 1_000 : 5_000;
            BenchAResult base = runBenchAScenario("A_" + rows + "_NONE", rows, staleRows, 0, 0);
            BenchAResult single = runBenchAScenario("A_" + rows + "_1PRE_1POST", rows, staleRows, 1, 1);
            BenchAResult batch20 = runBenchAScenario("A_" + rows + "_20PRE_20POST", rows, staleRows, 20, 20);

            printBenchASummary(rows, base, single, batch20);

            Assertions.assertEquals(rows, base.migratedRows);
            Assertions.assertEquals(rows, single.migratedRows);
            Assertions.assertEquals(rows, batch20.migratedRows);
            Assertions.assertEquals(rows, single.finalTargetRows);
            Assertions.assertEquals(rows, batch20.finalTargetRows);
            Assertions.assertEquals(rows, single.cleanedTargetRows);
            Assertions.assertEquals(rows, batch20.cleanedTargetRows);
        }
    }

    private static final class BenchAResult {
        final String label;
        final int sourceRows;
        final int preSqlCount;
        final int postSqlCount;
        final long preSqlMs;
        final long migrateMs;
        final long postSqlMs;
        final long totalMs;
        final double overallRowsPerSec;
        final double migrateRowsPerSec;
        final double heapBeforeMb;
        final double heapPeakMb;
        final double heapDeltaMb;
        final long migratedRows;
        final long finalTargetRows;
        final long cleanedTargetRows;

        BenchAResult(String label, int sourceRows, int preSqlCount, int postSqlCount,
                     long preSqlMs, long migrateMs, long postSqlMs, long totalMs,
                     double heapBeforeMb, double heapPeakMb,
                     long migratedRows, long finalTargetRows, long cleanedTargetRows) {
            this.label = label;
            this.sourceRows = sourceRows;
            this.preSqlCount = preSqlCount;
            this.postSqlCount = postSqlCount;
            this.preSqlMs = preSqlMs;
            this.migrateMs = migrateMs;
            this.postSqlMs = postSqlMs;
            this.totalMs = Math.max(1L, totalMs);
            this.overallRowsPerSec = sourceRows * 1000.0 / this.totalMs;
            this.migrateRowsPerSec = sourceRows * 1000.0 / Math.max(1L, migrateMs);
            this.heapBeforeMb = heapBeforeMb;
            this.heapPeakMb = heapPeakMb;
            this.heapDeltaMb = Math.max(0.0, heapPeakMb - heapBeforeMb);
            this.migratedRows = migratedRows;
            this.finalTargetRows = finalTargetRows;
            this.cleanedTargetRows = cleanedTargetRows;
        }
    }

    private BenchAResult runBenchAScenario(String tag, int rowCount, int staleTargetRows,
                                           int preSqlCount, int postSqlCount) throws Exception {
        DbDialect h2 = new H2Dialect();
        TransformEngine engine = new TransformEngine(new SnowflakeIdGenerator(11));
        PostSqlExecutor postSqlExecutor = new PostSqlExecutor(Mockito.mock(DynamicDataSourceManager.class));
        ExecutorService readerPool = Executors.newFixedThreadPool(2);
        ExecutorService writerPool = Executors.newFixedThreadPool(2);

        String srcUrl = "jdbc:h2:mem:ba_src_" + tag + "_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1";
        String tgtUrl = "jdbc:h2:mem:ba_tgt_" + tag + "_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1";

        try (Connection srcConn = DriverManager.getConnection(srcUrl, "sa", "");
             Connection tgtConn = DriverManager.getConnection(tgtUrl, "sa", "")) {

            // Prepare source table & target table (excluded from timed window)
            try (Statement st = srcConn.createStatement()) {
                st.execute("CREATE TABLE T_SRC_ORD ("
                        + "ID BIGINT PRIMARY KEY, "
                        + "ORDER_NO VARCHAR(64), "
                        + "CUST_NAME VARCHAR(64), "
                        + "AMOUNT DECIMAL(12,2), "
                        + "STATUS VARCHAR(16))");
            }
            srcConn.setAutoCommit(false);
            try (PreparedStatement ps = srcConn.prepareStatement("INSERT INTO T_SRC_ORD VALUES (?, ?, ?, ?, ?)")) {
                for (int i = 1; i <= rowCount; i++) {
                    ps.setLong(1, i);
                    ps.setString(2, "ORD_" + i);
                    ps.setString(3, "  Customer_" + i + "  ");
                    ps.setDouble(4, (i % 1000) + 10.5);
                    ps.setString(5, "RAW");
                    ps.addBatch();
                    if (i % 5000 == 0) {
                        ps.executeBatch();
                    }
                }
                ps.executeBatch();
            }
            srcConn.commit();
            srcConn.setAutoCommit(true);

            try (Statement st = tgtConn.createStatement()) {
                st.execute("CREATE TABLE T_TGT_ORD ("
                        + "ID BIGINT PRIMARY KEY, "
                        + "ORDER_NO VARCHAR(64), "
                        + "CUST_NAME VARCHAR(64), "
                        + "AMOUNT DECIMAL(12,2), "
                        + "STATUS VARCHAR(16), "
                        + "CLEAN_TAG VARCHAR(32))");
                st.execute("CREATE INDEX IDX_TGT_ORD_STATUS ON T_TGT_ORD(STATUS)");
            }
            // Seed stale rows when Pre-SQL is enabled (to be deleted by Pre-SQL before migration)
            if (preSqlCount > 0 && staleTargetRows > 0) {
                tgtConn.setAutoCommit(false);
                try (PreparedStatement ps = tgtConn.prepareStatement("INSERT INTO T_TGT_ORD VALUES (?, ?, ?, ?, ?, ?)")) {
                    for (int i = 1; i <= staleTargetRows; i++) {
                        ps.setLong(1, -i);
                        ps.setString(2, "OLD_" + i);
                        ps.setString(3, "Stale_" + i);
                        ps.setDouble(4, 0.0);
                        ps.setString(5, "STALE_" + (i % Math.max(1, preSqlCount)));
                        ps.setString(6, "OLD");
                        ps.addBatch();
                        if (i % 2000 == 0) {
                            ps.executeBatch();
                        }
                    }
                    ps.executeBatch();
                }
                tgtConn.commit();
                tgtConn.setAutoCommit(true);
            }

            MappingJobDsl dsl = buildBenchADsl();
            SourceSqlBuilder.CompiledSourceSql compiled = SourceSqlBuilder.build(
                    dsl, "PUBLIC", srcConn, h2.metadataInspector(), h2.sqlQuoter(), engine, true);
            List<ColumnMeta> tgtCols = h2.metadataInspector().inspectTable(tgtConn, "PUBLIC", "T_TGT_ORD").getColumns();
            Map<String, List<ColumnMeta>> tgtColMap = Collections.singletonMap("t1", tgtCols);

            List<MappingJobDsl.PostSqlSpec> preSpecs = buildPreSqlSpecs(preSqlCount);
            List<MappingJobDsl.PostSqlSpec> postSpecs = buildPostSqlSpecs(postSqlCount);

            double heapBefore = gcAndMeasureHeapMb();
            double heapPeak = heapBefore;

            long totalStartNs = System.nanoTime();

            // Phase 1: Pre-SQL
            long preStartNs = System.nanoTime();
            AtomicBoolean cancelled = new AtomicBoolean(false);
            if (!preSpecs.isEmpty()) {
                try (Connection preConn = DriverManager.getConnection(tgtUrl, "sa", "")) {
                    for (MappingJobDsl.PostSqlSpec spec : preSpecs) {
                        PostSqlExecutor.PostSqlRunResult rr = postSqlExecutor.executeInBatch(
                                preConn, "H2", "PUBLIC", "T_TGT_ORD", "BENCH_A", spec, cancelled, null, null);
                        Assertions.assertTrue(rr.isSuccess(), "Pre-SQL failed: " + rr.getError());
                    }
                }
            }
            long preEndNs = System.nanoTime();
            heapPeak = Math.max(heapPeak, usedHeapMb());

            // Phase 2: Data Migration
            long migStartNs = System.nanoTime();
            ShardSpec shardSpec = new ShardSpec();
            shardSpec.setShardIndex(0);
            shardSpec.setStrategy("SINGLE_STREAM");

            ShardPipelineWorker.PipelineOptions opts = new ShardPipelineWorker.PipelineOptions();
            opts.setCommitBatchCount(2);
            opts.setEnableAsyncWriter(true);
            opts.setWriterExecutor(writerPool);

            ShardPipelineWorker worker = new ShardPipelineWorker();
            ShardPipelineWorker.ShardMetrics metrics = worker.runShard(
                    srcConn, tgtConn, h2, h2, compiled, shardSpec, dsl, "PUBLIC", tgtColMap,
                    engine, new TransformEngine.TransformContext(null, null, null),
                    newNoOpDirtySink(Collections.singletonMap("T_TGT_ORD", tgtCols)),
                    readerPool, cancelled, new AtomicBoolean(false),
                    2000, 8, new AtomicLong(), new AtomicLong(), new AtomicLong(), opts);
            long migEndNs = System.nanoTime();
            heapPeak = Math.max(heapPeak, usedHeapMb());

            // Phase 3: Post-SQL
            long postStartNs = System.nanoTime();
            if (!postSpecs.isEmpty()) {
                try (Connection postConn = DriverManager.getConnection(tgtUrl, "sa", "")) {
                    for (MappingJobDsl.PostSqlSpec spec : postSpecs) {
                        PostSqlExecutor.PostSqlRunResult rr = postSqlExecutor.executeInBatch(
                                postConn, "H2", "PUBLIC", "T_TGT_ORD", "BENCH_A", spec, cancelled, null, null);
                        Assertions.assertTrue(rr.isSuccess(), "Post-SQL failed: " + rr.getError());
                    }
                }
            }
            long postEndNs = System.nanoTime();
            heapPeak = Math.max(heapPeak, usedHeapMb());

            long totalMs = (postEndNs - totalStartNs) / 1_000_000L;
            long preMs = (preEndNs - preStartNs) / 1_000_000L;
            long migMs = (migEndNs - migStartNs) / 1_000_000L;
            long postMs = (postEndNs - postStartNs) / 1_000_000L;

            long finalCount = queryLong(tgtConn, "SELECT COUNT(*) FROM T_TGT_ORD");
            long cleanedCount = queryLong(tgtConn, "SELECT COUNT(*) FROM T_TGT_ORD WHERE STATUS = 'CLEANED'");

            try (Statement st = srcConn.createStatement()) { st.execute("SHUTDOWN"); }
            try (Statement st = tgtConn.createStatement()) { st.execute("SHUTDOWN"); }

            return new BenchAResult(tag, rowCount, preSqlCount, postSqlCount,
                    preMs, migMs, postMs, totalMs, heapBefore, heapPeak,
                    metrics.writeRows.get(), finalCount, cleanedCount);
        } finally {
            readerPool.shutdownNow();
            writerPool.shutdownNow();
        }
    }

    private MappingJobDsl buildBenchADsl() {
        MappingJobDsl dsl = new MappingJobDsl();
        MappingJobDsl.SourceSpec src = new MappingJobDsl.SourceSpec();
        src.setMode("SINGLE");
        MappingJobDsl.TableRef base = new MappingJobDsl.TableRef();
        base.setAlias("t0");
        base.setSchema("PUBLIC");
        base.setTable("T_SRC_ORD");
        src.setBaseTable(base);
        dsl.setSource(src);

        MappingJobDsl.TargetTableSpec tgt = new MappingJobDsl.TargetTableSpec();
        tgt.setTargetId("t1");
        tgt.setSchema("PUBLIC");
        tgt.setTable("T_TGT_ORD");
        tgt.getWriteStrategy().setBatchSize(2000);

        List<MappingJobDsl.FieldMappingSpec> fms = new ArrayList<MappingJobDsl.FieldMappingSpec>();
        fms.add(directField("ID", "t0.ID"));
        fms.add(directField("ORDER_NO", "t0.ORDER_NO"));
        fms.add(directField("CUST_NAME", "t0.CUST_NAME"));
        fms.add(directField("AMOUNT", "t0.AMOUNT"));
        fms.add(directField("STATUS", "t0.STATUS"));
        MappingJobDsl.FieldMappingSpec tagFm = new MappingJobDsl.FieldMappingSpec();
        tagFm.setTargetCol("CLEAN_TAG");
        tagFm.setMode("CONST");
        tagFm.setConstVal("PENDING");
        fms.add(tagFm);
        tgt.setFieldMappings(fms);
        dsl.setTargets(Collections.singletonList(tgt));
        return dsl;
    }

    private List<MappingJobDsl.PostSqlSpec> buildPreSqlSpecs(int count) {
        List<MappingJobDsl.PostSqlSpec> list = new ArrayList<MappingJobDsl.PostSqlSpec>(count);
        for (int i = 0; i < count; i++) {
            MappingJobDsl.PostSqlSpec spec = new MappingJobDsl.PostSqlSpec();
            spec.setId("pre-" + (i + 1));
            spec.setName("迁前清理#" + (i + 1));
            spec.setPhase("PRE");
            spec.setEnabled(true);
            spec.setSql("DELETE FROM ${targetSchema}.${targetTable} WHERE STATUS = 'STALE_" + i + "'");
            list.add(spec);
        }
        return list;
    }

    private List<MappingJobDsl.PostSqlSpec> buildPostSqlSpecs(int count) {
        List<MappingJobDsl.PostSqlSpec> list = new ArrayList<MappingJobDsl.PostSqlSpec>(count);
        if (count == 1) {
            MappingJobDsl.PostSqlSpec spec = new MappingJobDsl.PostSqlSpec();
            spec.setId("post-1");
            spec.setName("迁后规范化清洗#1");
            spec.setPhase("POST");
            spec.setEnabled(true);
            spec.setSql("UPDATE ${targetSchema}.${targetTable} SET CUST_NAME = TRIM(CUST_NAME), STATUS = 'CLEANED', CLEAN_TAG = '${batchNo}' WHERE STATUS = 'RAW'");
            list.add(spec);
        } else {
            for (int i = 0; i < count; i++) {
                MappingJobDsl.PostSqlSpec spec = new MappingJobDsl.PostSqlSpec();
                spec.setId("post-" + (i + 1));
                spec.setName("迁后分桶清洗#" + (i + 1));
                spec.setPhase("POST");
                spec.setEnabled(true);
                spec.setSql("UPDATE ${targetSchema}.${targetTable} SET CUST_NAME = TRIM(CUST_NAME), STATUS = 'CLEANED', CLEAN_TAG = '${batchNo}' WHERE STATUS = 'RAW' AND MOD(ID, " + count + ") = " + i);
                list.add(spec);
            }
        }
        return list;
    }

    private void printBenchASummary(int rows, BenchAResult base, BenchAResult single, BenchAResult batch20) {
        System.out.printf(Locale.ROOT,
                "[BENCH_A_%d] Baseline(0+0):   total=%dms (pre=%d, mig=%d, post=%d), throughput=%.0f rows/s, heapPeak=%.1fMB (delta=%.1fMB)%n",
                rows, base.totalMs, base.preSqlMs, base.migrateMs, base.postSqlMs,
                base.overallRowsPerSec, base.heapPeakMb, base.heapDeltaMb);
        long sExtra = single.totalMs - base.totalMs;
        double sPct = sExtra * 100.0 / Math.max(1L, base.totalMs);
        double sSqlPct = (single.preSqlMs + single.postSqlMs) * 100.0 / Math.max(1L, single.totalMs);
        System.out.printf(Locale.ROOT,
                "[BENCH_A_%d] 1Pre+1Post:      total=%dms (pre=%d, mig=%d, post=%d), throughput=%.0f rows/s, extra=%+dms (%+.1f%% vs base, sqlShare=%.1f%%), heapPeak=%.1fMB (delta=%.1fMB)%n",
                rows, single.totalMs, single.preSqlMs, single.migrateMs, single.postSqlMs,
                single.overallRowsPerSec, sExtra, sPct, sSqlPct, single.heapPeakMb, single.heapDeltaMb);
        long bExtra = batch20.totalMs - base.totalMs;
        double bPct = bExtra * 100.0 / Math.max(1L, base.totalMs);
        double bSqlPct = (batch20.preSqlMs + batch20.postSqlMs) * 100.0 / Math.max(1L, batch20.totalMs);
        System.out.printf(Locale.ROOT,
                "[BENCH_A_%d] 20Pre+20Post:    total=%dms (pre=%d, mig=%d, post=%d), throughput=%.0f rows/s, extra=%+dms (%+.1f%% vs base, sqlShare=%.1f%%), heapPeak=%.1fMB (delta=%.1fMB)%n",
                rows, batch20.totalMs, batch20.preSqlMs, batch20.migrateMs, batch20.postSqlMs,
                batch20.overallRowsPerSec, bExtra, bPct, bSqlPct, batch20.heapPeakMb, batch20.heapDeltaMb);
    }

    // =========================================================================
    // Benchmark B: Concurrent Shards (4 / 8) Pre-SQL Handoff & Guard Latency
    // =========================================================================

    @Test
    @Order(2)
    void benchmarkB_ConcurrentShardsPreSqlAndGuardLatency() throws Exception {
        System.out.println("\n================ BENCHMARK B: Concurrent Shards (4/8) & Guard Latency ================");
        int totalRows = 50_000;
        runBenchBShards(4, totalRows);
        runBenchBShards(8, totalRows);
        runBenchBGuardMicrobenchmark();
    }

    private void runBenchBShards(int shardCount, int totalRows) throws Exception {
        DbDialect h2 = new H2Dialect();
        TransformEngine engine = new TransformEngine(new SnowflakeIdGenerator(21));
        PostSqlExecutor postSqlExecutor = new PostSqlExecutor(Mockito.mock(DynamicDataSourceManager.class));

        String srcUrl = "jdbc:h2:mem:bb_src_" + shardCount + "_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1";
        String tgtUrl = "jdbc:h2:mem:bb_tgt_" + shardCount + "_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1";

        ExecutorService shardPool = Executors.newFixedThreadPool(shardCount);
        ExecutorService readerPool = Executors.newFixedThreadPool(shardCount);
        ExecutorService writerPool = Executors.newFixedThreadPool(shardCount);

        try (Connection setupSrc = DriverManager.getConnection(srcUrl, "sa", "");
             Connection setupTgt = DriverManager.getConnection(tgtUrl, "sa", "")) {

            try (Statement st = setupSrc.createStatement()) {
                st.execute("CREATE TABLE T_SRC_PAR (ID BIGINT PRIMARY KEY, CODE VARCHAR(32), NAME VARCHAR(64), AMOUNT DECIMAL(12,2))");
            }
            setupSrc.setAutoCommit(false);
            try (PreparedStatement ps = setupSrc.prepareStatement("INSERT INTO T_SRC_PAR VALUES (?, ?, ?, ?)")) {
                for (int i = 1; i <= totalRows; i++) {
                    ps.setLong(1, i);
                    ps.setString(2, "C_" + i);
                    ps.setString(3, "User_" + i);
                    ps.setDouble(4, (i % 500) + 1.25);
                    ps.addBatch();
                    if (i % 5000 == 0) ps.executeBatch();
                }
                ps.executeBatch();
            }
            setupSrc.commit();
            setupSrc.setAutoCommit(true);

            try (Statement st = setupTgt.createStatement()) {
                st.execute("CREATE TABLE T_TGT_PAR (ID BIGINT PRIMARY KEY, CODE VARCHAR(32), NAME VARCHAR(64), AMOUNT DECIMAL(12,2), FLAG VARCHAR(16))");
                st.execute("CREATE INDEX IDX_TGT_PAR_FLAG ON T_TGT_PAR(FLAG)");
            }
            // Seed 3,000 stale rows to be cleaned once by Pre-SQL
            setupTgt.setAutoCommit(false);
            try (PreparedStatement ps = setupTgt.prepareStatement("INSERT INTO T_TGT_PAR VALUES (?, ?, ?, ?, ?)")) {
                for (int i = 1; i <= 3000; i++) {
                    ps.setLong(1, -i);
                    ps.setString(2, "OLD_" + i);
                    ps.setString(3, "Stale_" + i);
                    ps.setDouble(4, 0.0);
                    ps.setString(5, "STALE");
                    ps.addBatch();
                }
                ps.executeBatch();
            }
            setupTgt.commit();
            setupTgt.setAutoCommit(true);

            MappingJobDsl dsl = new MappingJobDsl();
            MappingJobDsl.SourceSpec src = new MappingJobDsl.SourceSpec();
            src.setMode("SINGLE");
            MappingJobDsl.TableRef base = new MappingJobDsl.TableRef();
            base.setAlias("t0");
            base.setSchema("PUBLIC");
            base.setTable("T_SRC_PAR");
            base.setPkColumns(Collections.singletonList("ID"));
            src.setBaseTable(base);
            dsl.setSource(src);

            MappingJobDsl.TargetTableSpec tgt = new MappingJobDsl.TargetTableSpec();
            tgt.setTargetId("t1");
            tgt.setSchema("PUBLIC");
            tgt.setTable("T_TGT_PAR");
            tgt.getWriteStrategy().setBatchSize(2000);
            MappingJobDsl.FieldMappingSpec flagConst = new MappingJobDsl.FieldMappingSpec();
            flagConst.setTargetCol("FLAG");
            flagConst.setMode("CONST");
            flagConst.setConstVal("ACTIVE");
            tgt.setFieldMappings(Arrays.asList(
                    directField("ID", "t0.ID"),
                    directField("CODE", "t0.CODE"),
                    directField("NAME", "t0.NAME"),
                    directField("AMOUNT", "t0.AMOUNT"),
                    flagConst
            ));
            dsl.setTargets(Collections.singletonList(tgt));

            SourceSqlBuilder.CompiledSourceSql compiled = SourceSqlBuilder.build(
                    dsl, "PUBLIC", setupSrc, h2.metadataInspector(), h2.sqlQuoter(), engine, true);
            List<ColumnMeta> tgtCols = h2.metadataInspector().inspectTable(setupTgt, "PUBLIC", "T_TGT_PAR").getColumns();
            Map<String, List<ColumnMeta>> tgtColMap = Collections.singletonMap("t1", tgtCols);

            // Build PK_RANGE shards across 1..totalRows
            List<ShardSpec> shards = new ArrayList<ShardSpec>(shardCount);
            long step = totalRows / shardCount;
            for (int i = 0; i < shardCount; i++) {
                long lo = i * step + 1;
                long hi = (i == shardCount - 1) ? totalRows : (i + 1) * step;
                ShardSpec sp = new ShardSpec();
                sp.setShardIndex(i);
                sp.setStrategy("PK_RANGE");
                sp.setSplitTableAlias("t0");
                sp.setSplitColumn("ID");
                sp.setLowerBound(String.valueOf(lo));
                sp.setUpperBound(String.valueOf(hi));
                sp.setIncludeUpper(true);
                shards.add(sp);
            }

            MappingJobDsl.PostSqlSpec preSpec = new MappingJobDsl.PostSqlSpec();
            preSpec.setId("pre-once");
            preSpec.setName("一次性迁前清理");
            preSpec.setPhase("PRE");
            preSpec.setEnabled(true);
            preSpec.setSql("DELETE FROM ${targetSchema}.${targetTable} WHERE FLAG = 'STALE'");

            double heapBefore = gcAndMeasureHeapMb();
            AtomicBoolean cancelled = new AtomicBoolean(false);
            AtomicInteger preExecCounter = new AtomicInteger(0);
            AtomicInteger lockErrors = new AtomicInteger(0);

            long overallStartNs = System.nanoTime();

            // 1. Pre-SQL runs strictly ONCE before any shard starts (matching BatchOrchestrator step 1b)
            long preStartNs = System.nanoTime();
            try (Connection preConn = DriverManager.getConnection(tgtUrl, "sa", "")) {
                PostSqlExecutor.PostSqlRunResult preRes = postSqlExecutor.executeInBatch(
                        preConn, "H2", "PUBLIC", "T_TGT_PAR", "BENCH_B", preSpec, cancelled, null, null);
                Assertions.assertTrue(preRes.isSuccess(), "Pre-SQL failed: " + preRes.getError());
                Assertions.assertEquals(3000L, preRes.getAffectedRows());
                preExecCounter.incrementAndGet();
            }
            long preEndNs = System.nanoTime();

            // 2. Launch N concurrent shards immediately after Pre-SQL commit & connection release
            CountDownLatch readyLatch = new CountDownLatch(shardCount);
            CountDownLatch goLatch = new CountDownLatch(1);
            AtomicLong firstShardBeginNs = new AtomicLong(0);
            AtomicLong totalWritten = new AtomicLong(0);
            List<Future<Long>> futures = new ArrayList<Future<Long>>(shardCount);

            for (final ShardSpec sp : shards) {
                futures.add(shardPool.submit(new Callable<Long>() {
                    @Override
                    public Long call() throws Exception {
                        readyLatch.countDown();
                        goLatch.await();
                        long sStart = System.nanoTime();
                        firstShardBeginNs.compareAndSet(0L, sStart);
                        try (Connection sConn = DriverManager.getConnection(srcUrl, "sa", "");
                             Connection tConn = DriverManager.getConnection(tgtUrl, "sa", "")) {
                            ShardPipelineWorker.PipelineOptions opts = new ShardPipelineWorker.PipelineOptions();
                            opts.setCommitBatchCount(2);
                            opts.setEnableAsyncWriter(true);
                            opts.setWriterExecutor(writerPool);
                            ShardPipelineWorker worker = new ShardPipelineWorker();
                            ShardPipelineWorker.ShardMetrics m = worker.runShard(
                                    sConn, tConn, h2, h2, compiled, sp, dsl, "PUBLIC", tgtColMap,
                                    engine, new TransformEngine.TransformContext(null, null, null),
                                    newNoOpDirtySink(Collections.singletonMap("T_TGT_PAR", tgtCols)),
                                    readerPool, cancelled, new AtomicBoolean(false),
                                    2000, 8, new AtomicLong(), new AtomicLong(), new AtomicLong(), opts);
                            totalWritten.addAndGet(m.writeRows.get());
                            return (System.nanoTime() - sStart) / 1_000_000L;
                        } catch (Exception ex) {
                            lockErrors.incrementAndGet();
                            throw ex;
                        }
                    }
                }));
            }

            readyLatch.await();
            long dispatchNs = System.nanoTime();
            goLatch.countDown();

            long maxShardMs = 0L;
            long sumShardMs = 0L;
            for (Future<Long> f : futures) {
                long ms = f.get();
                maxShardMs = Math.max(maxShardMs, ms);
                sumShardMs += ms;
            }
            long overallEndNs = System.nanoTime();
            double heapPeak = Math.max(heapBefore, usedHeapMb());

            long preMs = Math.max(1L, (preEndNs - preStartNs) / 1_000_000L);
            double handoffUs = (firstShardBeginNs.get() - dispatchNs) / 1_000.0;
            long parallelMs = Math.max(1L, (overallEndNs - dispatchNs) / 1_000_000L);
            long totalMs = Math.max(1L, (overallEndNs - overallStartNs) / 1_000_000L);
            double throughput = totalRows * 1000.0 / totalMs;
            double avgShardMs = sumShardMs * 1.0 / shardCount;

            long finalRows = queryLong(setupTgt, "SELECT COUNT(*) FROM T_TGT_PAR");
            Assertions.assertEquals(1, preExecCounter.get(), "Pre-SQL must execute strictly once");
            Assertions.assertEquals(0, lockErrors.get(), "Zero lock/contention errors expected");
            Assertions.assertEquals(totalRows, totalWritten.get());
            Assertions.assertEquals(totalRows, finalRows);

            System.out.printf(Locale.ROOT,
                    "[BENCH_B_%dSHARDS] rows=%d, preSqlOnce=%dms (execCount=%d), dispatchToFirstShard=%.1fus, parallelShards=%dms (avgShard=%.1fms, maxShard=%dms), total=%dms, throughput=%.0f rows/s, lockErrors=%d, heapPeak=%.1fMB%n",
                    shardCount, totalRows, preMs, preExecCounter.get(), handoffUs, parallelMs, avgShardMs, maxShardMs,
                    totalMs, throughput, lockErrors.get(), heapPeak);

            try (Statement st = setupSrc.createStatement()) { st.execute("SHUTDOWN"); }
            try (Statement st = setupTgt.createStatement()) { st.execute("SHUTDOWN"); }
        } finally {
            shardPool.shutdownNow();
            readerPool.shutdownNow();
            writerPool.shutdownNow();
        }
    }

    private void runBenchBGuardMicrobenchmark() {
        List<PostSqlExecutor.PostSqlExecItem> mixed40 = new ArrayList<PostSqlExecutor.PostSqlExecItem>(40);
        for (int i = 0; i < 20; i++) {
            PostSqlExecutor.PostSqlExecItem pre = new PostSqlExecutor.PostSqlExecItem();
            pre.setPhase("PRE");
            pre.setStatus("SUCCESS");
            mixed40.add(pre);
        }
        for (int i = 0; i < 20; i++) {
            PostSqlExecutor.PostSqlExecItem post = new PostSqlExecutor.PostSqlExecItem();
            post.setPhase("POST");
            post.setStatus(i == 19 ? "WARN_FAILED" : "SUCCESS");
            mixed40.add(post);
        }
        List<PostSqlExecutor.PostSqlExecItem> pre20 = BatchOrchestrator.extractPreSqlItems(mixed40);

        String sampleSql = "/* clean */ UPDATE ${targetSchema}.${targetTable} SET CUST_NAME = TRIM(CUST_NAME), STATUS = 'CLEANED', TAG = '${batchNo}' WHERE STATUS = 'RAW' AND ID > 0;";
        String sampleCteSql = "WITH cte AS (SELECT id FROM ${targetSchema}.${targetTable} WHERE status = 'STALE') DELETE FROM ${targetSchema}.${targetTable} WHERE id IN (SELECT id FROM cte)";

        int warmup = 10_000;
        int iters = 100_000;
        long blackhole = 0;

        // Warmup
        for (int i = 0; i < warmup; i++) {
            blackhole += BatchOrchestrator.shouldSkipPreSqlOnResume(pre20, false) ? 1 : 0;
            blackhole += BatchOrchestrator.extractPreSqlItems(mixed40).size();
            blackhole += BatchOrchestrator.computeCleanSqlOverallStatus(mixed40, false).length();
            blackhole += MappingJobDsl.normalizePostSqlPhase((i & 1) == 0 ? "PRE" : "POST").length();
            blackhole += PostSqlExecutor.validateStatic(sampleSql).isValid() ? 1 : 0;
            blackhole += PostSqlExecutor.renderPlaceholders(sampleSql, "PUBLIC", "T_TGT_ORD", "B20261224").length();
        }

        // 1. shouldSkipPreSqlOnResume (20 PRE items)
        long t0 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            blackhole += BatchOrchestrator.shouldSkipPreSqlOnResume(pre20, (i & 3) == 0) ? 1 : 0;
        }
        long dResume = System.nanoTime() - t0;

        // 2. extractPreSqlItems + computeCleanSqlOverallStatus (40 items)
        long t1 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            List<PostSqlExecutor.PostSqlExecItem> pre = BatchOrchestrator.extractPreSqlItems(mixed40);
            String status = BatchOrchestrator.computeCleanSqlOverallStatus(mixed40, false);
            blackhole += pre.size() + status.length();
        }
        long dExtractStatus = System.nanoTime() - t1;

        // 3. validateStatic (standard UPDATE with comment + placeholders)
        long t2 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            PostSqlExecutor.PostSqlValidateResult vr = PostSqlExecutor.validateStatic(sampleSql);
            blackhole += vr.isValid() ? 1 : 0;
        }
        long dValidateUpdate = System.nanoTime() - t2;

        // 4. validateStatic (WITH CTE DELETE)
        long t3 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            PostSqlExecutor.PostSqlValidateResult vr = PostSqlExecutor.validateStatic(sampleCteSql);
            blackhole += vr.isValid() ? 1 : 0;
        }
        long dValidateCte = System.nanoTime() - t3;

        // 5. renderPlaceholders
        long t4 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            blackhole += PostSqlExecutor.renderPlaceholders(sampleSql, "PUBLIC", "T_TGT_ORD", "B20261224").length();
        }
        long dRender = System.nanoTime() - t4;

        Assertions.assertTrue(blackhole > 0);
        printGuardMetric("shouldSkipPreSqlOnResume(20 items)", iters, dResume);
        printGuardMetric("extractPreSql+overallStatus(40 items)", iters, dExtractStatus);
        printGuardMetric("PostSqlExecutor.validateStatic(UPDATE)", iters, dValidateUpdate);
        printGuardMetric("PostSqlExecutor.validateStatic(WITH_DELETE)", iters, dValidateCte);
        printGuardMetric("PostSqlExecutor.renderPlaceholders", iters, dRender);
    }

    private void printGuardMetric(String name, int iters, long elapsedNs) {
        double totalMs = elapsedNs / 1_000_000.0;
        double nsPerOp = elapsedNs * 1.0 / iters;
        double opsPerSec = iters * 1_000_000_000.0 / Math.max(1L, elapsedNs);
        System.out.printf(Locale.ROOT,
                "[BENCH_B_GUARD] %-44s iters=%d, total=%.2fms, avg=%.1fns/op (%.3fus/op), rate=%.0f ops/s%n",
                name, iters, totalMs, nsPerOp, nsPerOp / 1000.0, opsPerSec);
    }

    // =========================================================================
    // Benchmark C: 1-to-3 Split + Shared PK/Formula + Route Guard + Row Explode
    // =========================================================================

    @Test
    @Order(3)
    void benchmarkC_OneToThreeSplitSharedPkFormulaRouteGuardAndExplode() throws Exception {
        System.out.println("\n================ BENCHMARK C: 1-to-3 Split (Shared PK/Formula + Route Guard + Row Explode) ================");
        // Warmup (2,000 source rows)
        runBenchCScenario("WARMUP", 2_000, true, 1);

        int sourceRows = 50_000;
        BenchCResult guarded1 = runBenchCScenario("C1_GUARDED_1SHARD", sourceRows, true, 1);
        BenchCResult unguarded1 = runBenchCScenario("C2_UNGUARDED_1SHARD", sourceRows, false, 1);
        BenchCResult guarded4 = runBenchCScenario("C3_GUARDED_4SHARDS", sourceRows, true, 4);

        // Assertions for C1 (Route-Guarded Single Stream): 100% strict contiguous sequence!
        Assertions.assertEquals(30_000L, guarded1.acctRows);
        Assertions.assertEquals(30_000L, guarded1.profRows);
        Assertions.assertEquals(90_000L, guarded1.tagRows);
        Assertions.assertEquals(1L, guarded1.acctMinId);
        Assertions.assertEquals(30_000L, guarded1.acctMaxId, "Route guard must eliminate all sequence jumps");
        Assertions.assertEquals(0L, guarded1.acctGapCount, "Expected ZERO gaps in TGT_USER_ACCOUNT.ID");
        Assertions.assertEquals(30_000L, guarded1.profJoinMatchRows, "100% shared PK + shared formula match expected");
        Assertions.assertEquals(0L, guarded1.tagOrphanRows, "0 orphan tags expected");
        Assertions.assertEquals(1L, guarded1.tagMinId);
        Assertions.assertEquals(90_000L, guarded1.tagMaxId, "Exploded table own sequence must be contiguous 1..90000");

        // Assertions for C2 (Unguarded Control): proves 20,000 sequence jumps occur without route guard!
        Assertions.assertEquals(30_000L, unguarded1.acctRows);
        Assertions.assertEquals(30_000L, unguarded1.profRows);
        Assertions.assertEquals(90_000L, unguarded1.tagRows);
        Assertions.assertTrue(unguarded1.acctGapCount >= 19_999L,
                "Control group without route guard should exhibit ~20,000 sequence jumps, actual=" + unguarded1.acctGapCount);

        // Assertions for C3 (Route-Guarded 4 Shards): exact counts, 0 orphans, bounded block-allocator max ID
        Assertions.assertEquals(30_000L, guarded4.acctRows);
        Assertions.assertEquals(30_000L, guarded4.profRows);
        Assertions.assertEquals(90_000L, guarded4.tagRows);
        Assertions.assertEquals(30_000L, guarded4.profJoinMatchRows);
        Assertions.assertEquals(0L, guarded4.tagOrphanRows);
        Assertions.assertTrue(guarded4.acctMaxId <= 34_000L,
                "4-shard guarded allocator should not consume sequences on filtered rows (maxId=" + guarded4.acctMaxId + ")");

        long guardDeltaMs = guarded1.totalMs - unguarded1.totalMs;
        double guardDeltaPct = guardDeltaMs * 100.0 / Math.max(1L, unguarded1.totalMs);
        double speedup4 = guarded1.totalMs * 1.0 / Math.max(1L, guarded4.totalMs);
        System.out.printf(Locale.ROOT,
                "[BENCH_C_COMPARE] RouteGuard overhead vs unguarded (1-shard): %+dms (%+.1f%%), gaps reduced %d -> %d; 4-shard speedup=%.2fx%n",
                guardDeltaMs, guardDeltaPct, unguarded1.acctGapCount, guarded1.acctGapCount, speedup4);
    }

    private static final class BenchCResult {
        final String label;
        final long totalMs;
        final double srcRowsPerSec;
        final double tgtRowsPerSec;
        final double heapBeforeMb;
        final double heapPeakMb;
        final double heapDeltaMb;
        final long acctRows;
        final long profRows;
        final long tagRows;
        final long acctMinId;
        final long acctMaxId;
        final long acctGapCount;
        final long profJoinMatchRows;
        final long tagOrphanRows;
        final long tagMinId;
        final long tagMaxId;

        BenchCResult(String label, int srcRows, long totalMs, double heapBeforeMb, double heapPeakMb,
                     long acctRows, long profRows, long tagRows,
                     long acctMinId, long acctMaxId, long acctGapCount,
                     long profJoinMatchRows, long tagOrphanRows, long tagMinId, long tagMaxId) {
            this.label = label;
            this.totalMs = Math.max(1L, totalMs);
            this.srcRowsPerSec = srcRows * 1000.0 / this.totalMs;
            this.tgtRowsPerSec = (acctRows + profRows + tagRows) * 1000.0 / this.totalMs;
            this.heapBeforeMb = heapBeforeMb;
            this.heapPeakMb = heapPeakMb;
            this.heapDeltaMb = Math.max(0.0, heapPeakMb - heapBeforeMb);
            this.acctRows = acctRows;
            this.profRows = profRows;
            this.tagRows = tagRows;
            this.acctMinId = acctMinId;
            this.acctMaxId = acctMaxId;
            this.acctGapCount = acctGapCount;
            this.profJoinMatchRows = profJoinMatchRows;
            this.tagOrphanRows = tagOrphanRows;
            this.tagMinId = tagMinId;
            this.tagMaxId = tagMaxId;
        }
    }

    private BenchCResult runBenchCScenario(String tag, int sourceRows, boolean routeGuarded, int shardCount) throws Exception {
        DbDialect h2 = new H2Dialect();
        TransformEngine engine = new TransformEngine(new SnowflakeIdGenerator(31));

        String srcUrl = "jdbc:h2:mem:bc_src_" + tag + "_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1";
        String tgtUrl = "jdbc:h2:mem:bc_tgt_" + tag + "_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1";

        ExecutorService shardPool = Executors.newFixedThreadPool(shardCount);
        ExecutorService readerPool = Executors.newFixedThreadPool(shardCount);
        ExecutorService writerPool = Executors.newFixedThreadPool(shardCount);

        try (Connection setupSrc = DriverManager.getConnection(srcUrl, "sa", "");
             Connection setupTgt = DriverManager.getConnection(tgtUrl, "sa", "")) {

            try (Statement st = setupSrc.createStatement()) {
                st.execute("CREATE TABLE T_SRC_CUST ("
                        + "ID BIGINT PRIMARY KEY, "
                        + "STATUS INT, "
                        + "CODE VARCHAR(32), "
                        + "REGION VARCHAR(16), "
                        + "NAME VARCHAR(64), "
                        + "EMAIL VARCHAR(96), "
                        + "AMOUNT DECIMAL(12,2), "
                        + "TAGS VARCHAR(128))");
            }
            setupSrc.setAutoCommit(false);
            try (PreparedStatement ps = setupSrc.prepareStatement(
                    "INSERT INTO T_SRC_CUST VALUES (?, ?, ?, ?, ?, ?, ?, ?)")) {
                for (int i = 1; i <= sourceRows; i++) {
                    // Deterministic 60% active (STATUS=1 -> 30,000 of 50,000) and 40% inactive (STATUS=0 -> 20,000)
                    int status = (i % 5 == 0 || i % 5 == 3) ? 0 : 1;
                    ps.setLong(1, i);
                    ps.setInt(2, status);
                    ps.setString(3, " c" + i + " ");
                    ps.setString(4, (i % 2 == 0) ? "EAST" : "WEST");
                    ps.setString(5, "  Cust_" + i + "  ");
                    ps.setString(6, "cust_" + i + "@corp.example");
                    ps.setDouble(7, (i % 1000) + 50.0);
                    ps.setString(8, "vip,region_" + (i % 4) + ",tier_" + (i % 3));
                    ps.addBatch();
                    if (i % 5000 == 0) ps.executeBatch();
                }
                ps.executeBatch();
            }
            setupSrc.commit();
            setupSrc.setAutoCommit(true);

            try (Statement st = setupTgt.createStatement()) {
                st.execute("CREATE TABLE TGT_USER_ACCOUNT ("
                        + "ID BIGINT PRIMARY KEY, "
                        + "USER_CODE VARCHAR(64) NOT NULL, "
                        + "USER_NAME VARCHAR(64) NOT NULL, "
                        + "AMOUNT DECIMAL(12,2))");
                st.execute("CREATE TABLE TGT_USER_PROFILE ("
                        + "USER_ID BIGINT PRIMARY KEY, "
                        + "USER_CODE VARCHAR(64) NOT NULL, "
                        + "EMAIL VARCHAR(96), "
                        + "VIP_LEVEL VARCHAR(16))");
                st.execute("CREATE TABLE TGT_USER_TAG ("
                        + "TAG_ID BIGINT PRIMARY KEY, "
                        + "USER_ID BIGINT NOT NULL, "
                        + "TAG_NAME VARCHAR(64) NOT NULL, "
                        + "TAG_ORDER INT)");
            }

            MappingJobDsl dsl = buildBenchCDsl(routeGuarded);
            SourceSqlBuilder.CompiledSourceSql compiled = SourceSqlBuilder.build(
                    dsl, "PUBLIC", setupSrc, h2.metadataInspector(), h2.sqlQuoter(), engine, true);

            List<ColumnMeta> acctCols = h2.metadataInspector().inspectTable(setupTgt, "PUBLIC", "TGT_USER_ACCOUNT").getColumns();
            List<ColumnMeta> profCols = h2.metadataInspector().inspectTable(setupTgt, "PUBLIC", "TGT_USER_PROFILE").getColumns();
            List<ColumnMeta> tagCols = h2.metadataInspector().inspectTable(setupTgt, "PUBLIC", "TGT_USER_TAG").getColumns();

            Map<String, List<ColumnMeta>> tgtColMap = new LinkedHashMap<String, List<ColumnMeta>>();
            tgtColMap.put("t_acct", acctCols);
            tgtColMap.put("t_prof", profCols);
            tgtColMap.put("t_tag", tagCols);

            Map<String, List<ColumnMeta>> colsByTable = new LinkedHashMap<String, List<ColumnMeta>>();
            colsByTable.put("TGT_USER_ACCOUNT", acctCols);
            colsByTable.put("TGT_USER_PROFILE", profCols);
            colsByTable.put("TGT_USER_TAG", tagCols);

            SequenceBlockAllocator seqAllocator = new SequenceBlockAllocator();
            seqAllocator.initTableCursor("tgt_user_account", 1L);
            seqAllocator.initTableCursor("tgt_user_tag", 1L);

            List<ShardSpec> shards = new ArrayList<ShardSpec>(shardCount);
            if (shardCount == 1) {
                ShardSpec sp = new ShardSpec();
                sp.setShardIndex(0);
                sp.setStrategy("SINGLE_STREAM");
                shards.add(sp);
            } else {
                long step = sourceRows / shardCount;
                for (int i = 0; i < shardCount; i++) {
                    long lo = i * step + 1;
                    long hi = (i == shardCount - 1) ? sourceRows : (i + 1) * step;
                    ShardSpec sp = new ShardSpec();
                    sp.setShardIndex(i);
                    sp.setStrategy("PK_RANGE");
                    sp.setSplitTableAlias("t0");
                    sp.setSplitColumn("ID");
                    sp.setLowerBound(String.valueOf(lo));
                    sp.setUpperBound(String.valueOf(hi));
                    sp.setIncludeUpper(true);
                    shards.add(sp);
                }
            }

            double heapBefore = gcAndMeasureHeapMb();
            AtomicBoolean cancelled = new AtomicBoolean(false);
            long startNs = System.nanoTime();

            List<Future<?>> futures = new ArrayList<Future<?>>(shardCount);
            for (final ShardSpec sp : shards) {
                futures.add(shardPool.submit(new Callable<Void>() {
                    @Override
                    public Void call() throws Exception {
                        try (Connection sConn = DriverManager.getConnection(srcUrl, "sa", "");
                             Connection tConn = DriverManager.getConnection(tgtUrl, "sa", "")) {
                            ShardPipelineWorker.PipelineOptions opts = new ShardPipelineWorker.PipelineOptions();
                            opts.setCommitBatchCount(2);
                            opts.setEnableAsyncWriter(true);
                            opts.setWriterExecutor(writerPool);
                            TransformEngine.TransformContext tCtx = new TransformEngine.TransformContext(
                                    seqAllocator.newShardSequenceView(),
                                    Collections.<String, Map<String, String>>emptyMap(),
                                    null);
                            ShardPipelineWorker worker = new ShardPipelineWorker();
                            worker.runShard(
                                    sConn, tConn, h2, h2, compiled, sp, dsl, "PUBLIC", tgtColMap,
                                    engine, tCtx, newNoOpDirtySink(colsByTable),
                                    readerPool, cancelled, new AtomicBoolean(false),
                                    2000, 8, new AtomicLong(), new AtomicLong(), new AtomicLong(), opts);
                        }
                        return null;
                    }
                }));
            }
            for (Future<?> f : futures) {
                f.get();
            }
            long totalMs = Math.max(1L, (System.nanoTime() - startNs) / 1_000_000L);
            double heapPeak = Math.max(heapBefore, usedHeapMb());

            // Integrity & continuity verification queries
            long acctRows = queryLong(setupTgt, "SELECT COUNT(*) FROM TGT_USER_ACCOUNT");
            long profRows = queryLong(setupTgt, "SELECT COUNT(*) FROM TGT_USER_PROFILE");
            long tagRows = queryLong(setupTgt, "SELECT COUNT(*) FROM TGT_USER_TAG");
            long acctMinId = queryLong(setupTgt, "SELECT MIN(ID) FROM TGT_USER_ACCOUNT");
            long acctMaxId = queryLong(setupTgt, "SELECT MAX(ID) FROM TGT_USER_ACCOUNT");
            long acctDistinct = queryLong(setupTgt, "SELECT COUNT(DISTINCT ID) FROM TGT_USER_ACCOUNT");
            long acctGapCount = (acctMaxId - acctMinId + 1L) - acctDistinct;
            long profJoinMatch = queryLong(setupTgt,
                    "SELECT COUNT(*) FROM TGT_USER_ACCOUNT a JOIN TGT_USER_PROFILE p ON a.ID = p.USER_ID AND a.USER_CODE = p.USER_CODE");
            long tagOrphan = queryLong(setupTgt,
                    "SELECT COUNT(*) FROM TGT_USER_TAG t LEFT JOIN TGT_USER_ACCOUNT a ON t.USER_ID = a.ID WHERE a.ID IS NULL");
            long tagMinId = queryLong(setupTgt, "SELECT MIN(TAG_ID) FROM TGT_USER_TAG");
            long tagMaxId = queryLong(setupTgt, "SELECT MAX(TAG_ID) FROM TGT_USER_TAG");

            BenchCResult res = new BenchCResult(
                    tag, sourceRows, totalMs, heapBefore, heapPeak,
                    acctRows, profRows, tagRows, acctMinId, acctMaxId, acctGapCount,
                    profJoinMatch, tagOrphan, tagMinId, tagMaxId);

            if (!"WARMUP".equals(tag)) {
                System.out.printf(Locale.ROOT,
                        "[BENCH_C_%s] src=%d -> tgt=%d (acct=%d, prof=%d, tag=%d), total=%dms, srcRate=%.0f rows/s, tgtRate=%.0f rows/s, acctId=[%d..%d] gaps=%d, profJoin=%d, tagOrphan=%d, tagId=[%d..%d], heapPeak=%.1fMB (delta=%.1fMB)%n",
                        tag, sourceRows, (acctRows + profRows + tagRows), acctRows, profRows, tagRows,
                        res.totalMs, res.srcRowsPerSec, res.tgtRowsPerSec,
                        acctMinId, acctMaxId, acctGapCount, profJoinMatch, tagOrphan, tagMinId, tagMaxId,
                        res.heapPeakMb, res.heapDeltaMb);
            }

            try (Statement st = setupSrc.createStatement()) { st.execute("SHUTDOWN"); }
            try (Statement st = setupTgt.createStatement()) { st.execute("SHUTDOWN"); }
            return res;
        } finally {
            shardPool.shutdownNow();
            readerPool.shutdownNow();
            writerPool.shutdownNow();
        }
    }

    private MappingJobDsl buildBenchCDsl(boolean routeGuarded) {
        MappingJobDsl dsl = new MappingJobDsl();
        MappingJobDsl.SourceSpec src = new MappingJobDsl.SourceSpec();
        src.setMode("SINGLE");
        MappingJobDsl.TableRef base = new MappingJobDsl.TableRef();
        base.setAlias("t0");
        base.setSchema("PUBLIC");
        base.setTable("T_SRC_CUST");
        base.setPkColumns(Collections.singletonList("ID"));
        src.setBaseTable(base);
        dsl.setSource(src);

        // Shared PK & Shared Formula in contextVars (exact pattern generated by commit 1ac8b0fe)
        MappingJobDsl.ContextVarSpec pkCtx = new MappingJobDsl.ContextVarSpec();
        pkCtx.setName("_pk_tgt_user_account");
        pkCtx.setExpr(routeGuarded
                ? "(t0.STATUS == 1) ? (seqNext('tgt_user_account')) : nil"
                : "seqNext('tgt_user_account')");

        MappingJobDsl.ContextVarSpec formulaCtx = new MappingJobDsl.ContextVarSpec();
        formulaCtx.setName("_share_tgt_user_account_code");
        formulaCtx.setExpr(routeGuarded
                ? "(t0.STATUS == 1) ? (concat('USR_', upper(trim(t0.CODE)), '_', t0.REGION)) : nil"
                : "concat('USR_', upper(trim(t0.CODE)), '_', t0.REGION)");

        dsl.setContextVars(Arrays.asList(pkCtx, formulaCtx));

        // Target 1: Primary table TGT_USER_ACCOUNT (filtered by routeCondition)
        MappingJobDsl.TargetTableSpec tAcct = new MappingJobDsl.TargetTableSpec();
        tAcct.setTargetId("t_acct");
        tAcct.setSchema("PUBLIC");
        tAcct.setTable("TGT_USER_ACCOUNT");
        tAcct.setRouteCondition("t0.STATUS == 1");
        tAcct.getWriteStrategy().setBatchSize(2000);
        MappingJobDsl.FieldMappingSpec nameTrim = directField("USER_NAME", "t0.NAME");
        nameTrim.setTransforms(Collections.singletonList("TRIM"));
        tAcct.setFieldMappings(Arrays.asList(
                exprField("ID", "$ctx._pk_tgt_user_account"),
                exprField("USER_CODE", "$ctx._share_tgt_user_account_code"),
                nameTrim,
                directField("AMOUNT", "t0.AMOUNT")
        ));

        // Target 2: Child table TGT_USER_PROFILE (shares PK + shared formula)
        MappingJobDsl.TargetTableSpec tProf = new MappingJobDsl.TargetTableSpec();
        tProf.setTargetId("t_prof");
        tProf.setSchema("PUBLIC");
        tProf.setTable("TGT_USER_PROFILE");
        tProf.setRouteCondition("t0.STATUS == 1");
        tProf.getWriteStrategy().setBatchSize(2000);
        tProf.setFieldMappings(Arrays.asList(
                exprField("USER_ID", "$ctx._pk_tgt_user_account"),
                exprField("USER_CODE", "$ctx._share_tgt_user_account_code"),
                directField("EMAIL", "t0.EMAIL"),
                exprField("VIP_LEVEL", "(t0.AMOUNT >= 500) ? 'GOLD' : 'STD'")
        ));

        // Target 3: Row-exploded table TGT_USER_TAG (references parent shared PK + own seqNext PK)
        MappingJobDsl.TargetTableSpec tTag = new MappingJobDsl.TargetTableSpec();
        tTag.setTargetId("t_tag");
        tTag.setSchema("PUBLIC");
        tTag.setTable("TGT_USER_TAG");
        tTag.setRouteCondition("t0.STATUS == 1");
        tTag.getWriteStrategy().setBatchSize(3000);
        MappingJobDsl.RowExplodeSpec explode = new MappingJobDsl.RowExplodeSpec();
        explode.setEnabled(true);
        explode.setMode("SPLIT_STR");
        explode.setSourceCols(Collections.singletonList("t0.TAGS"));
        explode.setDelimiter(",");
        explode.setItemAlias("item");
        explode.setSkipEmpty(true);
        tTag.setRowExplode(explode);
        tTag.setFieldMappings(Arrays.asList(
                exprField("TAG_ID", "seqNext('tgt_user_tag')"),
                exprField("USER_ID", "$ctx._pk_tgt_user_account"),
                exprField("TAG_NAME", "item"),
                exprField("TAG_ORDER", "$explodeIdx")
        ));

        dsl.setTargets(Arrays.asList(tAcct, tProf, tTag));
        return dsl;
    }

    private static MappingJobDsl.FieldMappingSpec directField(String targetCol, String sourceCol) {
        MappingJobDsl.FieldMappingSpec fm = new MappingJobDsl.FieldMappingSpec();
        fm.setTargetCol(targetCol);
        fm.setMode("DIRECT");
        fm.setSourceCol(sourceCol);
        return fm;
    }

    private static MappingJobDsl.FieldMappingSpec exprField(String targetCol, String expr) {
        MappingJobDsl.FieldMappingSpec fm = new MappingJobDsl.FieldMappingSpec();
        fm.setTargetCol(targetCol);
        fm.setMode("EXPR");
        fm.setExpr(expr);
        return fm;
    }

    private static long queryLong(Connection conn, String sql) throws Exception {
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            Assertions.assertTrue(rs.next());
            return rs.getLong(1);
        }
    }
}
