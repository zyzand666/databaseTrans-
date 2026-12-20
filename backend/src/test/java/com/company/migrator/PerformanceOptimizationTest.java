package com.company.migrator;

import com.company.migrator.common.SnowflakeIdGenerator;
import com.company.migrator.dto.dsl.MappingJobDsl;
import com.company.migrator.engine.DirtyRecordSink;
import com.company.migrator.engine.SequenceBlockAllocator;
import com.company.migrator.engine.ShardPipelineWorker;
import com.company.migrator.engine.SourceSqlBuilder;
import com.company.migrator.engine.TransformEngine;
import com.company.migrator.spi.DbDialect;
import com.company.migrator.spi.impl.generic.H2Dialect;
import com.company.migrator.spi.impl.opengauss.OpenGaussDialect;
import com.company.migrator.spi.model.CanonicalType;
import com.company.migrator.spi.model.ColumnMeta;
import com.company.migrator.spi.model.RowData;
import com.company.migrator.spi.model.RowSchema;
import com.company.migrator.spi.model.ShardSpec;
import com.company.migrator.spi.model.TargetRow;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

public class PerformanceOptimizationTest {

    @Test
    void testColumnPruningDropsUnmappedWideAndLobColumns() throws Exception {
        H2Dialect h2 = new H2Dialect();
        TransformEngine engine = new TransformEngine(new SnowflakeIdGenerator(1));
        try (Connection conn = DriverManager.getConnection("jdbc:h2:mem:prune_test;DB_CLOSE_DELAY=-1", "sa", "")) {
            try (Statement st = conn.createStatement()) {
                st.execute("CREATE TABLE wide_src ("
                        + "id BIGINT PRIMARY KEY, "
                        + "user_name VARCHAR(64), "
                        + "price DECIMAL(12,2), "
                        + "unused_col1 VARCHAR(100), "
                        + "unused_clob CLOB, "
                        + "unused_blob BLOB)");
            }

            MappingJobDsl dsl = new MappingJobDsl();
            MappingJobDsl.SourceSpec src = new MappingJobDsl.SourceSpec();
            src.setMode("SINGLE");
            MappingJobDsl.TableRef base = new MappingJobDsl.TableRef();
            base.setAlias("t0");
            base.setSchema("PUBLIC");
            base.setTable("WIDE_SRC");
            src.setBaseTable(base);
            dsl.setSource(src);

            MappingJobDsl.TargetTableSpec tgt = new MappingJobDsl.TargetTableSpec();
            tgt.setTargetId("t1");
            tgt.setTable("NARROW_TGT");

            MappingJobDsl.FieldMappingSpec f1 = new MappingJobDsl.FieldMappingSpec();
            f1.setTargetCol("NAME");
            f1.setMode("DIRECT");
            f1.setSourceCol("t0.USER_NAME");

            MappingJobDsl.FieldMappingSpec f2 = new MappingJobDsl.FieldMappingSpec();
            f2.setTargetCol("FEN");
            f2.setMode("EXPR");
            f2.setExpr("t0.PRICE * 100");

            tgt.setFieldMappings(Arrays.asList(f1, f2));
            dsl.setTargets(Collections.singletonList(tgt));

            SourceSqlBuilder.CompiledSourceSql pruned = SourceSqlBuilder.build(
                    dsl, "PUBLIC", conn, h2.metadataInspector(), h2.sqlQuoter(), engine, true);

            // Should keep PK (ID) + USER_NAME + PRICE = 3 columns; drop UNUSED_COL1, UNUSED_CLOB, UNUSED_BLOB
            Assertions.assertEquals(3, pruned.getColumnAliases().size());
            String upperSql = pruned.getSql().toUpperCase();
            Assertions.assertTrue(upperSql.contains("ID"));
            Assertions.assertTrue(upperSql.contains("USER_NAME"));
            Assertions.assertTrue(upperSql.contains("PRICE"));
            Assertions.assertFalse(upperSql.contains("UNUSED_COL1"));
            Assertions.assertFalse(upperSql.contains("UNUSED_CLOB"));
            Assertions.assertFalse(upperSql.contains("UNUSED_BLOB"));
        }
    }

    @Test
    void testTransformFastPathAndZeroCopyReusableEnv() {
        TransformEngine engine = new TransformEngine(new SnowflakeIdGenerator(2));
        RowSchema schema = new RowSchema(
                Arrays.asList("t0.ID", "t0.NAME", "t0.SCORE"),
                Arrays.asList(CanonicalType.BIGINT, CanonicalType.STRING, CanonicalType.INT),
                Collections.singletonList("t0.ID"));

        // 1. Fast-path plan: contextVar seqNext + $ctx.newId + snowflake() -> should NOT need Aviator env!
        MappingJobDsl fastDsl = new MappingJobDsl();
        MappingJobDsl.ContextVarSpec cv = new MappingJobDsl.ContextVarSpec();
        cv.setName("newId");
        cv.setExpr("seqNext('tgt_user')");
        fastDsl.setContextVars(Collections.singletonList(cv));

        MappingJobDsl.TargetTableSpec fastTgt = new MappingJobDsl.TargetTableSpec();
        fastTgt.setTargetId("t1");
        fastTgt.setTable("TGT_USER");

        MappingJobDsl.FieldMappingSpec mId = new MappingJobDsl.FieldMappingSpec();
        mId.setTargetCol("ID");
        mId.setMode("EXPR");
        mId.setExpr("$ctx.newId");

        MappingJobDsl.FieldMappingSpec mSnow = new MappingJobDsl.FieldMappingSpec();
        mSnow.setTargetCol("TRACE_ID");
        mSnow.setMode("EXPR");
        mSnow.setExpr("snowflake()");

        MappingJobDsl.FieldMappingSpec mName = new MappingJobDsl.FieldMappingSpec();
        mName.setTargetCol("NAME");
        mName.setMode("DIRECT");
        mName.setSourceCol("t0.NAME");
        mName.setTransforms(Collections.singletonList("TRIM"));

        fastTgt.setFieldMappings(Arrays.asList(mId, mSnow, mName));
        fastDsl.setTargets(Collections.singletonList(fastTgt));

        TransformEngine.PreparedTransformPlan fastPlan = engine.preparePlan(schema, fastDsl, Collections.<String, List<ColumnMeta>>emptyMap());
        Assertions.assertFalse(fastPlan.usesAviatorEnv(), "Native fast-path expressions should bypass Aviator env");

        SequenceBlockAllocator alloc = new SequenceBlockAllocator();
        alloc.initTableCursor("tgt_user", 100L);
        TransformEngine.TransformContext ctx = new TransformEngine.TransformContext(
                alloc.newShardSequenceView(), Collections.<String, Map<String, String>>emptyMap(), null);
        TransformEngine.ReusableRowEnv reusableEnv = fastPlan.newReusableEnv();

        List<TargetRow> out = new ArrayList<TargetRow>();
        engine.transformRowInto(new RowData(new Object[]{1L, " Alice ", 90}), schema, fastDsl,
                Collections.<String, List<ColumnMeta>>emptyMap(), null, ctx, fastPlan, reusableEnv,
                (k, r) -> out.add(r));
        engine.transformRowInto(new RowData(new Object[]{2L, " Bob ", 80}), schema, fastDsl,
                Collections.<String, List<ColumnMeta>>emptyMap(), null, ctx, fastPlan, reusableEnv,
                (k, r) -> out.add(r));

        Assertions.assertEquals(2, out.size());
        Assertions.assertEquals(100L, out.get(0).getValues()[0]);
        Assertions.assertEquals("Alice", out.get(0).getValues()[2]);
        Assertions.assertEquals("1", out.get(0).getSourcePk()); // lazily resolved from RowSchema
        Assertions.assertEquals(101L, out.get(1).getValues()[0]);
        Assertions.assertEquals("Bob", out.get(1).getValues()[2]);
        Assertions.assertEquals("2", out.get(1).getSourcePk());

        // 2. Complex Aviator expression with ReusableRowEnv across consecutive rows (no state bleed)
        MappingJobDsl exprDsl = new MappingJobDsl();
        MappingJobDsl.TargetTableSpec exprTgt = new MappingJobDsl.TargetTableSpec();
        exprTgt.setTargetId("t1");
        exprTgt.setTable("TGT_EXPR");
        exprTgt.setRouteCondition("t0.SCORE >= 85");

        MappingJobDsl.FieldMappingSpec mLabel = new MappingJobDsl.FieldMappingSpec();
        mLabel.setTargetCol("LABEL");
        mLabel.setMode("EXPR");
        mLabel.setExpr("concat(t0.NAME, '#', t0.SCORE * 2)");
        exprTgt.setFieldMappings(Collections.singletonList(mLabel));
        exprDsl.setTargets(Collections.singletonList(exprTgt));

        TransformEngine.PreparedTransformPlan exprPlan = engine.preparePlan(schema, exprDsl, Collections.<String, List<ColumnMeta>>emptyMap());
        Assertions.assertTrue(exprPlan.usesAviatorEnv());
        TransformEngine.ReusableRowEnv exprEnv = exprPlan.newReusableEnv();
        List<TargetRow> exprOut = new ArrayList<TargetRow>();
        AtomicInteger skipped = new AtomicInteger(0);
        TransformEngine.TargetRowSink sink = new TransformEngine.TargetRowSink() {
            @Override public void accept(String targetKey, TargetRow row) { exprOut.add(row); }
            @Override public void onSkipped(String targetKey) { skipped.incrementAndGet(); }
        };

        engine.transformRowInto(new RowData(new Object[]{1L, "Alice", 90}), schema, exprDsl,
                Collections.<String, List<ColumnMeta>>emptyMap(), null, ctx, exprPlan, exprEnv, sink);
        engine.transformRowInto(new RowData(new Object[]{2L, "Bob", 60}), schema, exprDsl,
                Collections.<String, List<ColumnMeta>>emptyMap(), null, ctx, exprPlan, exprEnv, sink);
        engine.transformRowInto(new RowData(new Object[]{3L, "Carol", 95}), schema, exprDsl,
                Collections.<String, List<ColumnMeta>>emptyMap(), null, ctx, exprPlan, exprEnv, sink);

        Assertions.assertEquals(2, exprOut.size());
        Assertions.assertEquals(1, skipped.get());
        Assertions.assertEquals("Alice#180", exprOut.get(0).getValues()[0]);
        Assertions.assertEquals("Carol#190", exprOut.get(1).getValues()[0]);
    }

    @Test
    void testOpenGaussReusableUtf8CopyBufferStreamingAndBytea() throws Exception {
        // Use small buffer capacity (1024) + many fields to verify multi-chunk streaming flush
        OpenGaussDialect.ReusableUtf8CopyBuffer buf = new OpenGaussDialect.ReusableUtf8CopyBuffer(1024);
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        AtomicInteger flushCalls = new AtomicInteger(0);

        List<TargetRow> rows = new ArrayList<TargetRow>();
        rows.add(new TargetRow("1", (Map<String, Object>) null, new Object[]{
                123,
                Long.MIN_VALUE,
                Boolean.TRUE,
                null,
                "\\N",
                "hello\0世界\nline2" + (char) 0x1e + "q",
                new byte[]{0x00, 0x0a, (byte) 0xff},
                Timestamp.valueOf(LocalDateTime.of(2026, 12, 16, 8, 5, 9, 123_456_000)),
                new BigDecimal("9876543210.25")
        }));
        // Add extra long row to force >1 flush chunk
        StringBuilder big = new StringBuilder();
        for (int i = 0; i < 600; i++) big.append("中");
        rows.add(new TargetRow("2", (Map<String, Object>) null, new Object[]{
                456, 0L, Boolean.FALSE, null, "ok", big.toString(), new byte[0],
                LocalDateTime.of(2026, 1, 2, 3, 4, 5), BigDecimal.ZERO
        }));

        buf.writeRows(rows, (data, len) -> {
            flushCalls.incrementAndGet();
            baos.write(data, 0, len);
        });

        Assertions.assertTrue(flushCalls.get() >= 2, "Expected multiple streaming flushes");
        String encoded = new String(baos.toByteArray(), StandardCharsets.UTF_8);
        String[] lines = encoded.split("\n", -1);
        // Line 1 has embedded \n inside quoted field, so check full payload tokens
        char d = 0x1f;
        char q = 0x1e;
        String expectedPrefix = "123" + d + "-9223372036854775808" + d + "t" + d + "\\N" + d
                + q + "\\N" + q + d
                + q + "hello世界\nline2" + q + q + "q" + q + d
                + "\\x000aff" + d
                + "2026-12-16 08:05:09.123456" + d
                + "9876543210.25\n";
        Assertions.assertTrue(encoded.startsWith(expectedPrefix), "Encoded COPY stream mismatch:\n" + encoded.substring(0, Math.min(200, encoded.length())));
        Assertions.assertTrue(encoded.contains(d + "\\x" + d + "2026-01-02 03:04:05" + d + "0\n"));
        Assertions.assertFalse(encoded.contains("\0"), "NUL bytes must be stripped");
    }

    @Test
    void testAsyncDoubleBufferPipelineAndMultiSubBatchCommitWithDirtyBisect() throws Exception {
        DbDialect h2 = new H2Dialect();
        TransformEngine engine = new TransformEngine(new SnowflakeIdGenerator(3));
        ExecutorService readerPool = Executors.newFixedThreadPool(2);
        ExecutorService writerPool = Executors.newFixedThreadPool(2);
        try (Connection srcConn = DriverManager.getConnection("jdbc:h2:mem:pipe_src;DB_CLOSE_DELAY=-1", "sa", "");
             Connection tgtConn = DriverManager.getConnection("jdbc:h2:mem:pipe_tgt;DB_CLOSE_DELAY=-1", "sa", "")) {
            try (Statement st = srcConn.createStatement()) {
                st.execute("CREATE TABLE t_src (id BIGINT PRIMARY KEY, name VARCHAR(64))");
            }
            try (PreparedStatement ps = srcConn.prepareStatement("INSERT INTO t_src VALUES (?, ?)")) {
                for (int i = 1; i <= 320; i++) {
                    ps.setLong(1, i);
                    // Inject 2 dirty rows (NULL into NOT NULL target column) across different sub-batches
                    if (i == 75 || i == 260) {
                        ps.setString(2, null);
                    } else {
                        ps.setString(2, "user_" + i);
                    }
                    ps.addBatch();
                }
                ps.executeBatch();
            }
            try (Statement st = tgtConn.createStatement()) {
                st.execute("CREATE TABLE t_tgt (id BIGINT PRIMARY KEY, name VARCHAR(64) NOT NULL)");
            }

            MappingJobDsl dsl = new MappingJobDsl();
            MappingJobDsl.SourceSpec src = new MappingJobDsl.SourceSpec();
            src.setMode("SINGLE");
            MappingJobDsl.TableRef base = new MappingJobDsl.TableRef();
            base.setAlias("t0");
            base.setSchema("PUBLIC");
            base.setTable("T_SRC");
            src.setBaseTable(base);
            dsl.setSource(src);

            MappingJobDsl.TargetTableSpec tgt = new MappingJobDsl.TargetTableSpec();
            tgt.setTargetId("t1");
            tgt.setSchema("PUBLIC");
            tgt.setTable("T_TGT");
            tgt.getWriteStrategy().setBatchSize(50);
            MappingJobDsl.FieldMappingSpec fm1 = new MappingJobDsl.FieldMappingSpec();
            fm1.setTargetCol("ID");
            fm1.setMode("DIRECT");
            fm1.setSourceCol("t0.ID");
            MappingJobDsl.FieldMappingSpec fm2 = new MappingJobDsl.FieldMappingSpec();
            fm2.setTargetCol("NAME");
            fm2.setMode("DIRECT");
            fm2.setSourceCol("t0.NAME");
            tgt.setFieldMappings(Arrays.asList(fm1, fm2));
            dsl.setTargets(Collections.singletonList(tgt));

            SourceSqlBuilder.CompiledSourceSql compiled = SourceSqlBuilder.build(
                    dsl, "PUBLIC", srcConn, h2.metadataInspector(), h2.sqlQuoter(), engine, true);
            List<ColumnMeta> tgtCols = h2.metadataInspector().inspectTable(tgtConn, "PUBLIC", "T_TGT").getColumns();
            Map<String, List<ColumnMeta>> tgtColMap = Collections.singletonMap("t1", tgtCols);

            List<String> recordedDirtyPks = Collections.synchronizedList(new ArrayList<String>());
            DirtyRecordSink dirtySink = new DirtyRecordSink(
                    1L, "B_TEST", 1L, 1L, 100, 0.5,
                    null, null, new ObjectMapper(), Collections.singletonMap("T_TGT", tgtCols),
                    new AtomicInteger(0), new AtomicLong(0)) {
                @Override
                public void onDirtyRow(String targetTable, TargetRow row, String stage, String errorType, String errorMsg) {
                    recordedDirtyPks.add(row != null ? row.getSourcePk() : null);
                }
                @Override
                public void flush() {}
            };

            ShardSpec shardSpec = new ShardSpec();
            shardSpec.setShardIndex(0);
            shardSpec.setStrategy("SINGLE_STREAM");

            ShardPipelineWorker.PipelineOptions opts = new ShardPipelineWorker.PipelineOptions();
            opts.setCommitBatchCount(4); // 4 * 50 = 200 rows per commit
            opts.setEnableAsyncWriter(true);
            opts.setWriterExecutor(writerPool);

            AtomicLong liveRead = new AtomicLong(0);
            AtomicLong liveWrite = new AtomicLong(0);
            AtomicLong liveDirty = new AtomicLong(0);
            ShardPipelineWorker worker = new ShardPipelineWorker();
            ShardPipelineWorker.ShardMetrics m = worker.runShard(
                    srcConn, tgtConn, h2, h2, compiled, shardSpec, dsl, "PUBLIC", tgtColMap,
                    engine, new TransformEngine.TransformContext(null, null, null), dirtySink,
                    readerPool, new AtomicBoolean(false), new AtomicBoolean(false),
                    100, 4, liveRead, liveWrite, liveDirty, opts);

            Assertions.assertEquals(320L, m.readRows.get());
            Assertions.assertEquals(318L, m.writeRows.get());
            Assertions.assertEquals(2L, m.dirtyRows.get());
            Assertions.assertEquals(320L, liveRead.get());
            Assertions.assertEquals(318L, liveWrite.get());
            Assertions.assertEquals(2L, liveDirty.get());
            Assertions.assertTrue(recordedDirtyPks.contains("75"));
            Assertions.assertTrue(recordedDirtyPks.contains("260"));

            try (Statement st = tgtConn.createStatement(); ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM t_tgt")) {
                Assertions.assertTrue(rs.next());
                Assertions.assertEquals(318L, rs.getLong(1));
            }
        } finally {
            readerPool.shutdownNow();
            writerPool.shutdownNow();
        }
    }
}
