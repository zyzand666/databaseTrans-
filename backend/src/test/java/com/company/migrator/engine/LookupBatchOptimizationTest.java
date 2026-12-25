package com.company.migrator.engine;

import com.company.migrator.common.SnowflakeIdGenerator;
import com.company.migrator.datasource.DynamicDataSourceManager;
import com.company.migrator.dto.dsl.MappingJobDsl;
import com.company.migrator.entity.MigDatasource;
import com.company.migrator.entity.MigProject;
import com.company.migrator.service.MetadataService;
import com.company.migrator.spi.BulkWriter;
import com.company.migrator.spi.DbDialect;
import com.company.migrator.spi.DialectRegistry;
import com.company.migrator.spi.DirtyRowHandler;
import com.company.migrator.spi.LifecycleHook;
import com.company.migrator.spi.MetadataInspector;
import com.company.migrator.spi.SplitStrategy;
import com.company.migrator.spi.SqlQuoter;
import com.company.migrator.spi.TableWriteSession;
import com.company.migrator.spi.TypeMapper;
import com.company.migrator.spi.impl.generic.H2Dialect;
import com.company.migrator.spi.model.CanonicalType;
import com.company.migrator.spi.model.ColumnMeta;
import com.company.migrator.spi.model.DialectDescriptor;
import com.company.migrator.spi.model.RowData;
import com.company.migrator.spi.model.RowSchema;
import com.company.migrator.spi.model.ShardSpec;
import com.company.migrator.spi.model.TableMeta;
import com.company.migrator.spi.model.TargetRow;
import com.company.migrator.spi.model.TargetWriteSpec;
import com.company.migrator.spi.model.WriteBatchResult;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.Date;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

/**
 * Comprehensive functional, RTT-elimination, latency-simulated benchmark, concurrency,
 * Single-Flight, HikariCP deadlock-stress, cancellation, and progress-smoothness test suite
 * for database lookup batch prefetching & small-table preload optimization.
 */
class LookupBatchOptimizationTest {

    private static final Set<String> EXPECTED_DIAGNOSTICS_FIELDS = Collections.unmodifiableSet(
            new HashSet<String>(Arrays.asList(
                    "side",
                    "totalRequests",
                    "cacheHits",
                    "preloadHits",
                    "batchSqlCount",
                    "batchPrefetchedKeys",
                    "pointSqlCount",
                    "preloadedTables",
                    "avgQueryMs",
                    "maxQueryMs",
                    "totalQueryMs",
                    "slowQueryCount",
                    "errorCount",
                    "warnings"
            )));

    // =========================================================================
    // 1. Functional Correctness Matrix (both 查新库表 & 查老库表)
    // =========================================================================

    @Test
    void testDbLookupBatchInPrefetchWithHitsDuplicatesMissingAndNullKeys() throws Exception {
        final String url = uniqueH2Url("dblookup_batch_600");
        try (Connection keep = DriverManager.getConnection(url, "sa", "")) {
            try (Statement st = keep.createStatement()) {
                st.execute("CREATE SCHEMA TGT_DB");
                st.execute("CREATE TABLE TGT_DB.DIM_CUSTOMER (CUST_CODE VARCHAR(32) PRIMARY KEY, CUST_NAME VARCHAR(64))");
            }
            try (PreparedStatement ps = keep.prepareStatement("INSERT INTO TGT_DB.DIM_CUSTOMER VALUES (?, ?)")) {
                for (int i = 1; i <= 450; i++) {
                    ps.setString(1, "K" + i);
                    ps.setString(2, "Customer_" + i);
                    ps.addBatch();
                }
                ps.executeBatch();
            }

            DynamicDataSourceManager dsManager = mockDsManager(url, 1L, null);
            MigDatasource tgtDs = h2Datasource(1L);
            H2Dialect dialect = new H2Dialect();
            TargetLookupCache targetCache = new TargetLookupCache(dsManager, tgtDs, dialect, "TGT_DB", "targetSql/targetRow");

            MappingJobDsl dsl = new MappingJobDsl();
            MappingJobDsl.TargetTableSpec tgt = new MappingJobDsl.TargetTableSpec();
            tgt.setTargetId("t1");
            tgt.setTable("OUT_ORDER");
            tgt.setFieldMappings(Arrays.asList(
                    exprField("NAME_WITH_DEF", "dbLookup('TGT_DB.DIM_CUSTOMER', 'CUST_CODE', t0.CUST_CODE, 'CUST_NAME', 'UNKNOWN')"),
                    exprField("NAME_NO_DEF", "dbLookup('TGT_DB.DIM_CUSTOMER', 'CUST_CODE', t0.CUST_CODE, 'CUST_NAME')")
            ));
            dsl.setTargets(Collections.singletonList(tgt));

            List<ColumnMeta> tgtMetas = Arrays.asList(
                    colMeta("NAME_WITH_DEF", CanonicalType.STRING, 64),
                    colMeta("NAME_NO_DEF", CanonicalType.STRING, 64));
            Map<String, List<ColumnMeta>> tgtColMap = Collections.singletonMap("t1", tgtMetas);

            RowSchema schema = new RowSchema(
                    Collections.singletonList("t0.CUST_CODE"),
                    Collections.singletonList(CanonicalType.STRING));
            // 600 rows = 450 unique hits + 30 duplicate hits + 100 unique missing keys + 20 null keys
            // Unique non-null keys = 550 -> ceil(550 / 300) = 2 batch chunks
            List<RowData> rows = new ArrayList<RowData>(600);
            List<String> expectedWithDef = new ArrayList<String>(600);
            List<String> expectedNoDef = new ArrayList<String>(600);
            for (int i = 1; i <= 450; i++) {
                rows.add(row("K" + i));
                expectedWithDef.add("Customer_" + i);
                expectedNoDef.add("Customer_" + i);
            }
            for (int i = 1; i <= 30; i++) {
                rows.add(row("K" + i));
                expectedWithDef.add("Customer_" + i);
                expectedNoDef.add("Customer_" + i);
            }
            for (int i = 1; i <= 100; i++) {
                rows.add(row("MISS_" + i));
                expectedWithDef.add("UNKNOWN");
                expectedNoDef.add(null);
            }
            for (int i = 1; i <= 20; i++) {
                rows.add(row((Object) null));
                expectedWithDef.add("UNKNOWN");
                expectedNoDef.add(null);
            }
            Assertions.assertEquals(600, rows.size());

            LookupBatchPrefetcher prefetcher = LookupBatchPrefetcher.compile(dsl, schema);
            Assertions.assertTrue(prefetcher.hasTargetLookups());
            Assertions.assertTrue(prefetcher.hasBatchableLookups());
            prefetcher.prefetchChunk(rows, schema, targetCache, null, 300, new AtomicBoolean(false));

            TransformEngine engine = new TransformEngine(new SnowflakeIdGenerator(1L));
            TransformEngine.PreparedTransformPlan plan = engine.preparePlan(schema, dsl, tgtColMap);
            TransformEngine.TransformContext ctx = new TransformEngine.TransformContext(
                    new SequenceBlockAllocator().newShardSequenceView(), null, null, targetCache, null);

            for (int i = 0; i < rows.size(); i++) {
                TargetRow out = engine.transformRow(rows.get(i), schema, dsl, tgtColMap, dialect.typeMapper(), ctx, plan)
                        .getRowsByTarget().get("t1").get(0);
                Assertions.assertEquals(expectedWithDef.get(i), out.getValues()[0], "Row " + i + " NAME_WITH_DEF mismatch");
                Assertions.assertEquals(expectedNoDef.get(i), out.getValues()[1], "Row " + i + " NAME_NO_DEF mismatch");
            }

            TargetLookupCache.LookupDiagnosticsSnapshot snap = targetCache.snapshotDiagnostics();
            Assertions.assertEquals("TARGET", snap.getSide());
            Assertions.assertEquals(2L, snap.getBatchSqlCount(), "550 unique keys at batchSize=300 must execute exactly 2 batch IN SQLs");
            Assertions.assertEquals(550L, snap.getBatchPrefetchedKeys());
            Assertions.assertEquals(0L, snap.getPointSqlCount(), "Zero point queries allowed after batch IN prefetch");
            Assertions.assertEquals(580L * 2L, snap.getTotalRequests(), "580 non-null rows x 2 dbLookup calls");
            Assertions.assertEquals(580L * 2L, snap.getCacheHits(), "All 1160 non-null lookup calls must hit L1 cache");
            Assertions.assertEquals(0L, snap.getErrorCount());
        }
    }

    @Test
    void testTargetRowAndSourceRowMultiColumnCtxReuseSelectStarConstWhereTrimCoalesce() throws Exception {
        final String tgtUrl = uniqueH2Url("tgt_ctx_star");
        final String srcUrl = uniqueH2Url("src_ctx_star");
        try (Connection keepTgt = DriverManager.getConnection(tgtUrl, "sa", "");
             Connection keepSrc = DriverManager.getConnection(srcUrl, "sa", "")) {
            try (Statement st = keepTgt.createStatement()) {
                st.execute("CREATE SCHEMA TGT_SC");
                st.execute("CREATE TABLE TGT_SC.DIM_ACC ("
                        + "CODE VARCHAR(32), STATUS VARCHAR(16), ACC_NAME VARCHAR(64), LEVEL_NO INT)");
                st.execute("INSERT INTO TGT_SC.DIM_ACC VALUES ('A001', 'INACTIVE', 'OldInactiveA1', 0)");
                st.execute("INSERT INTO TGT_SC.DIM_ACC VALUES ('A001', 'ACTIVE',   'ActiveNameA1',  5)");
                st.execute("INSERT INTO TGT_SC.DIM_ACC VALUES ('A002', 'INACTIVE', 'OnlyInactive2', 1)");
                st.execute("INSERT INTO TGT_SC.DIM_ACC VALUES ('A003', 'ACTIVE',   'ActiveNameA3',  9)");
            }
            try (Statement st = keepSrc.createStatement()) {
                st.execute("CREATE SCHEMA SRC_SC");
                st.execute("CREATE TABLE SRC_SC.OLD_ORG ("
                        + "ORG_CODE VARCHAR(32), STATUS VARCHAR(16), ORG_NAME VARCHAR(64), REGION VARCHAR(32))");
                st.execute("INSERT INTO SRC_SC.OLD_ORG VALUES ('O10', 'INACTIVE', 'ClosedOrg10', 'NONE')");
                st.execute("INSERT INTO SRC_SC.OLD_ORG VALUES ('O10', 'ACTIVE',   'NorthHQ',     'NORTH')");
                st.execute("INSERT INTO SRC_SC.OLD_ORG VALUES ('O20', 'ACTIVE',   'SouthBranch', 'SOUTH')");
                st.execute("INSERT INTO SRC_SC.OLD_ORG VALUES ('O30', 'INACTIVE', 'ArchivedOrg', 'WEST')");
            }

            MigDatasource srcDs = h2Datasource(10L);
            MigDatasource tgtDs = h2Datasource(20L);
            DynamicDataSourceManager dsManager = mockDualDsManager(srcDs, srcUrl, tgtDs, tgtUrl, null, null);
            H2Dialect dialect = new H2Dialect();

            TargetLookupCache targetCache = new TargetLookupCache(dsManager, tgtDs, dialect, "TGT_SC", "targetSql/targetRow");
            TargetLookupCache sourceCache = new TargetLookupCache(dsManager, srcDs, dialect, "SRC_SC", "sourceSql/sourceRow");

            String tgtRowSql = "SELECT * FROM TGT_SC.DIM_ACC WHERE CODE = ? AND STATUS = 'ACTIVE'";
            String srcRowSql = "SELECT * FROM SRC_SC.OLD_ORG WHERE ORG_CODE = ? AND STATUS = 'ACTIVE'";

            MappingJobDsl dsl = new MappingJobDsl();
            MappingJobDsl.ContextVarSpec cv1 = new MappingJobDsl.ContextVarSpec();
            cv1.setName("acc");
            cv1.setExpr("targetRow(\"" + tgtRowSql + "\", trim(t0.CODE))");
            MappingJobDsl.ContextVarSpec cv2 = new MappingJobDsl.ContextVarSpec();
            cv2.setName("org");
            cv2.setExpr("sourceRow(\"" + srcRowSql + "\", trim(t0.ORG_CODE))");
            dsl.setContextVars(Arrays.asList(cv1, cv2));

            MappingJobDsl.TargetTableSpec tgt = new MappingJobDsl.TargetTableSpec();
            tgt.setTargetId("t1");
            tgt.setTable("NEW_LEDGER");
            tgt.setFieldMappings(Arrays.asList(
                    exprField("ACC_NAME", "coalesce($ctx.acc != nil ? $ctx.acc.ACC_NAME : nil, 'DEFAULT')"),
                    exprField("ACC_LEVEL", "coalesce($ctx.acc != nil ? $ctx.acc.level_no : nil, -1)"),
                    exprField("ORG_NAME", "coalesce($ctx.org != nil ? $ctx.org.ORG_NAME : nil, 'DEFAULT_ORG')"),
                    exprField("ORG_REGION", "coalesce($ctx.org != nil ? $ctx.org.region : nil, 'DEFAULT_REG')")
            ));
            dsl.setTargets(Collections.singletonList(tgt));

            List<ColumnMeta> tgtMetas = Arrays.asList(
                    colMeta("ACC_NAME", CanonicalType.STRING, 64),
                    colMeta("ACC_LEVEL", CanonicalType.INT, 10),
                    colMeta("ORG_NAME", CanonicalType.STRING, 64),
                    colMeta("ORG_REGION", CanonicalType.STRING, 32));
            Map<String, List<ColumnMeta>> tgtColMap = Collections.singletonMap("t1", tgtMetas);

            RowSchema schema = new RowSchema(
                    Arrays.asList("t0.CODE", "t0.ORG_CODE"),
                    Arrays.asList(CanonicalType.STRING, CanonicalType.STRING));

            List<RowData> chunk = Arrays.asList(
                    row("  A001  ", " O10 "),     // both ACTIVE (despite INACTIVE sibling rows)
                    row("A002",     "  O20"),     // ACC only INACTIVE -> DEFAULT; ORG ACTIVE
                    row("A003 ",    "O30 "),      // ACC ACTIVE; ORG only INACTIVE -> DEFAULT
                    row("MISSING",  "NO_ORG")     // both missing -> DEFAULT
            );

            LookupBatchPrefetcher prefetcher = LookupBatchPrefetcher.compile(dsl, schema);
            Assertions.assertTrue(prefetcher.hasTargetLookups());
            Assertions.assertTrue(prefetcher.hasSourceLookups());
            Assertions.assertEquals(2, prefetcher.getDescriptorCount());
            prefetcher.prefetchChunk(chunk, schema, targetCache, sourceCache, 300, new AtomicBoolean(false));

            TransformEngine engine = new TransformEngine(new SnowflakeIdGenerator(2L));
            TransformEngine.PreparedTransformPlan plan = engine.preparePlan(schema, dsl, tgtColMap);
            TransformEngine.TransformContext ctx = new TransformEngine.TransformContext(
                    new SequenceBlockAllocator().newShardSequenceView(), null, null, targetCache, sourceCache);

            Object[][] expected = new Object[][]{
                    {"ActiveNameA1", 5, "NorthHQ", "NORTH"},
                    {"DEFAULT", -1, "SouthBranch", "SOUTH"},
                    {"ActiveNameA3", 9, "DEFAULT_ORG", "DEFAULT_REG"},
                    {"DEFAULT", -1, "DEFAULT_ORG", "DEFAULT_REG"}
            };
            for (int i = 0; i < chunk.size(); i++) {
                TargetRow out = engine.transformRow(chunk.get(i), schema, dsl, tgtColMap, dialect.typeMapper(), ctx, plan)
                        .getRowsByTarget().get("t1").get(0);
                Assertions.assertEquals(expected[i][0], out.getValues()[0], "Row " + i + " ACC_NAME");
                Assertions.assertEquals(expected[i][1], ((Number) out.getValues()[1]).intValue(), "Row " + i + " ACC_LEVEL");
                Assertions.assertEquals(expected[i][2], out.getValues()[2], "Row " + i + " ORG_NAME");
                Assertions.assertEquals(expected[i][3], out.getValues()[3], "Row " + i + " ORG_REGION");
            }

            // Inspect cached SELECT * maps directly: verify CaseInsensitiveRowMap and ZERO leaked internal columns
            Map<String, Object> tgtMap = targetCache.queryRow(tgtRowSql, new Object[]{"A001"});
            assertCleanSelectStarMap(tgtMap, Arrays.asList("CODE", "STATUS", "ACC_NAME", "LEVEL_NO"));
            Assertions.assertEquals("ActiveNameA1", tgtMap.get("acc_name"));
            Assertions.assertEquals("ActiveNameA1", tgtMap.get("ACC_NAME"));

            Map<String, Object> srcMap = sourceCache.queryRow(srcRowSql, new Object[]{"O10"});
            assertCleanSelectStarMap(srcMap, Arrays.asList("ORG_CODE", "STATUS", "ORG_NAME", "REGION"));
            Assertions.assertEquals("NORTH", srcMap.get("region"));
            Assertions.assertEquals("NORTH", srcMap.get("REGION"));

            TargetLookupCache.LookupDiagnosticsSnapshot tgtSnap = targetCache.snapshotDiagnostics();
            TargetLookupCache.LookupDiagnosticsSnapshot srcSnap = sourceCache.snapshotDiagnostics();
            Assertions.assertEquals(1L, tgtSnap.getBatchSqlCount());
            Assertions.assertEquals(0L, tgtSnap.getPointSqlCount());
            Assertions.assertEquals(1L, srcSnap.getBatchSqlCount());
            Assertions.assertEquals(0L, srcSnap.getPointSqlCount());
        }
    }

    @Test
    void testOrderByDescAndAscTop1BatchPrefetchViaRowNumber() throws Exception {
        final String tgtUrl = uniqueH2Url("orderby_tgt");
        final String srcUrl = uniqueH2Url("orderby_src");
        try (Connection keepTgt = DriverManager.getConnection(tgtUrl, "sa", "");
             Connection keepSrc = DriverManager.getConnection(srcUrl, "sa", "")) {
            try (Statement st = keepTgt.createStatement()) {
                st.execute("CREATE SCHEMA VER_TGT");
                st.execute("CREATE TABLE VER_TGT.RATING_HIST ("
                        + "CLTNO VARCHAR(32), VER_NO INT, RATING_NBR VARCHAR(32), SCORE INT)");
            }
            try (Statement st = keepSrc.createStatement()) {
                st.execute("CREATE SCHEMA VER_SRC");
                st.execute("CREATE TABLE VER_SRC.AUDIT_HIST ("
                        + "CLTNO VARCHAR(32), EFF_DATE VARCHAR(16), STAGE VARCHAR(32))");
            }
            // Insert 5 versions per key in scrambled order so natural scan order != sorted order
            int[] versionOrder = new int[]{3, 1, 5, 2, 4};
            try (PreparedStatement psT = keepTgt.prepareStatement("INSERT INTO VER_TGT.RATING_HIST VALUES (?, ?, ?, ?)");
                 PreparedStatement psS = keepSrc.prepareStatement("INSERT INTO VER_SRC.AUDIT_HIST VALUES (?, ?, ?)")) {
                for (int k = 1; k <= 120; k++) {
                    String clt = "C" + String.format(Locale.ROOT, "%04d", k);
                    for (int v : versionOrder) {
                        psT.setString(1, clt);
                        psT.setInt(2, v);
                        psT.setString(3, "R_" + k + "_V" + v);
                        psT.setInt(4, k * 10 + v);
                        psT.addBatch();

                        psS.setString(1, clt);
                        psS.setString(2, "202" + v + "-01-15");
                        psS.setString(3, "STAGE_" + k + "_V" + v);
                        psS.addBatch();
                    }
                }
                psT.executeBatch();
                psS.executeBatch();
            }

            MigDatasource srcDs = h2Datasource(11L);
            MigDatasource tgtDs = h2Datasource(21L);
            DynamicDataSourceManager dsManager = mockDualDsManager(srcDs, srcUrl, tgtDs, tgtUrl, null, null);
            H2Dialect dialect = new H2Dialect();

            TargetLookupCache targetCache = new TargetLookupCache(dsManager, tgtDs, dialect, "VER_TGT", "targetSql/targetRow");
            TargetLookupCache sourceCache = new TargetLookupCache(dsManager, srcDs, dialect, "VER_SRC", "sourceSql/sourceRow");

            // Test BOTH SELECT * + ORDER BY DESC (target) AND explicit columns + ORDER BY ASC (source)
            String latestDescSql = "SELECT * FROM VER_TGT.RATING_HIST WHERE CLTNO = ? ORDER BY VER_NO DESC";
            String earliestAscSql = "SELECT EFF_DATE, STAGE FROM VER_SRC.AUDIT_HIST WHERE CLTNO = ? ORDER BY EFF_DATE ASC";

            MappingJobDsl dsl = new MappingJobDsl();
            MappingJobDsl.ContextVarSpec cvLatest = new MappingJobDsl.ContextVarSpec();
            cvLatest.setName("latest");
            cvLatest.setExpr("targetRow(\"" + latestDescSql + "\", t0.CLTNO)");
            MappingJobDsl.ContextVarSpec cvEarliest = new MappingJobDsl.ContextVarSpec();
            cvEarliest.setName("earliest");
            cvEarliest.setExpr("sourceRow(\"" + earliestAscSql + "\", t0.CLTNO)");
            dsl.setContextVars(Arrays.asList(cvLatest, cvEarliest));

            MappingJobDsl.TargetTableSpec tgt = new MappingJobDsl.TargetTableSpec();
            tgt.setTargetId("t1");
            tgt.setTable("OUT_VER");
            tgt.setFieldMappings(Arrays.asList(
                    exprField("LATEST_NBR", "$ctx.latest != nil ? $ctx.latest.RATING_NBR : nil"),
                    exprField("LATEST_SCORE", "$ctx.latest != nil ? $ctx.latest.SCORE : nil"),
                    exprField("FIRST_STAGE", "$ctx.earliest != nil ? $ctx.earliest.STAGE : nil"),
                    exprField("FIRST_DATE", "$ctx.earliest != nil ? $ctx.earliest.EFF_DATE : nil")
            ));
            dsl.setTargets(Collections.singletonList(tgt));

            List<ColumnMeta> tgtMetas = Arrays.asList(
                    colMeta("LATEST_NBR", CanonicalType.STRING, 32),
                    colMeta("LATEST_SCORE", CanonicalType.INT, 10),
                    colMeta("FIRST_STAGE", CanonicalType.STRING, 32),
                    colMeta("FIRST_DATE", CanonicalType.STRING, 16));
            Map<String, List<ColumnMeta>> tgtColMap = Collections.singletonMap("t1", tgtMetas);

            RowSchema schema = new RowSchema(
                    Collections.singletonList("t0.CLTNO"),
                    Collections.singletonList(CanonicalType.STRING));

            List<RowData> chunk = new ArrayList<RowData>(125);
            for (int k = 1; k <= 120; k++) {
                chunk.add(row("C" + String.format(Locale.ROOT, "%04d", k)));
            }
            for (int m = 1; m <= 5; m++) {
                chunk.add(row("C_MISS_" + m));
            }

            LookupBatchPrefetcher prefetcher = LookupBatchPrefetcher.compile(dsl, schema);
            prefetcher.prefetchChunk(chunk, schema, targetCache, sourceCache, 300, new AtomicBoolean(false));

            TransformEngine engine = new TransformEngine(new SnowflakeIdGenerator(3L));
            TransformEngine.PreparedTransformPlan plan = engine.preparePlan(schema, dsl, tgtColMap);
            TransformEngine.TransformContext ctx = new TransformEngine.TransformContext(
                    new SequenceBlockAllocator().newShardSequenceView(), null, null, targetCache, sourceCache);

            for (int k = 1; k <= 120; k++) {
                TargetRow out = engine.transformRow(chunk.get(k - 1), schema, dsl, tgtColMap, dialect.typeMapper(), ctx, plan)
                        .getRowsByTarget().get("t1").get(0);
                Assertions.assertEquals("R_" + k + "_V5", out.getValues()[0], "DESC must select version 5");
                Assertions.assertEquals(k * 10 + 5, ((Number) out.getValues()[1]).intValue());
                Assertions.assertEquals("STAGE_" + k + "_V1", out.getValues()[2], "ASC must select version 1");
                Assertions.assertEquals("2021-01-15", out.getValues()[3]);
            }
            for (int m = 120; m < 125; m++) {
                TargetRow out = engine.transformRow(chunk.get(m), schema, dsl, tgtColMap, dialect.typeMapper(), ctx, plan)
                        .getRowsByTarget().get("t1").get(0);
                Assertions.assertNull(out.getValues()[0]);
                Assertions.assertNull(out.getValues()[2]);
            }

            // Verify zero leaked __MIG_KEY__ / __MIG_RN__ / MIG_LKP_KEY_X / MIG_LKP_RN_X columns
            assertCleanSelectStarMap(
                    targetCache.queryRow(latestDescSql, new Object[]{"C0001"}),
                    Arrays.asList("CLTNO", "VER_NO", "RATING_NBR", "SCORE"));
            assertCleanSelectStarMap(
                    sourceCache.queryRow(earliestAscSql, new Object[]{"C0001"}),
                    Arrays.asList("EFF_DATE", "STAGE"));

            Assertions.assertEquals(1L, targetCache.snapshotDiagnostics().getBatchSqlCount());
            Assertions.assertEquals(0L, targetCache.snapshotDiagnostics().getPointSqlCount());
            Assertions.assertEquals(1L, sourceCache.snapshotDiagnostics().getBatchSqlCount());
            Assertions.assertEquals(0L, sourceCache.snapshotDiagnostics().getPointSqlCount());
        }
    }

    @Test
    void testParameterTypeCoercionAndAlignmentInBatchAndPointModes() throws Exception {
        final String url = uniqueH2Url("type_coercion");
        try (Connection keep = DriverManager.getConnection(url, "sa", "")) {
            try (Statement st = keep.createStatement()) {
                st.execute("CREATE SCHEMA COERCE_SC");
                st.execute("CREATE TABLE COERCE_SC.STR_DIM (CODE VARCHAR(32) PRIMARY KEY, VAL_STR VARCHAR(64))");
                st.execute("CREATE TABLE COERCE_SC.NUM_DIM (ID BIGINT PRIMARY KEY, VAL_NUM VARCHAR(64))");
                st.execute("INSERT INTO COERCE_SC.STR_DIM VALUES ('1001', 'StrHit_1001')");
                st.execute("INSERT INTO COERCE_SC.STR_DIM VALUES ('1002', 'StrHit_1002')");
                st.execute("INSERT INTO COERCE_SC.NUM_DIM VALUES (2001, 'NumHit_2001')");
                st.execute("INSERT INTO COERCE_SC.NUM_DIM VALUES (2002, 'NumHit_2002')");
            }

            final JdbcSpyMetrics spy = new JdbcSpyMetrics();
            MigDatasource ds = h2Datasource(30L);
            DynamicDataSourceManager dsManager = mockDsManager(url, 30L, spy);
            H2Dialect dialect = new H2Dialect();

            final java.util.function.BiFunction<String, String, ColumnMeta> resolver = (tbl, col) -> {
                String t = tbl.toUpperCase(Locale.ROOT);
                String c = col.toUpperCase(Locale.ROOT);
                if (t.endsWith("STR_DIM") && "CODE".equals(c)) {
                    return colMeta("CODE", CanonicalType.STRING, 32);
                }
                if (t.endsWith("NUM_DIM") && "ID".equals(c)) {
                    return colMeta("ID", CanonicalType.BIGINT, 19);
                }
                return null;
            };

            String strSql = "SELECT VAL_STR FROM COERCE_SC.STR_DIM WHERE CODE = ?";
            String numSql = "SELECT VAL_NUM FROM COERCE_SC.NUM_DIM WHERE ID = ?";

            // --- Mode A: Batch IN prefetch ---
            TargetLookupCache batchCache = new TargetLookupCache(dsManager, ds, dialect, "COERCE_SC", "targetSql/targetRow")
                    .setColumnMetaResolver(resolver);

            TargetLookupCache.BatchQuerySpec strSpec = new TargetLookupCache.BatchQuerySpec(
                    strSql, "COERCE_SC", "STR_DIM", "COERCE_SC.STR_DIM",
                    "CODE", "CODE", Collections.singletonList("VAL_STR"), Collections.singletonList("VAL_STR"),
                    Collections.<TargetLookupCache.ConstCondition>emptyList(), new Object[]{null}, 0,
                    null, null, "ASC");
            TargetLookupCache.BatchQuerySpec numSpec = new TargetLookupCache.BatchQuerySpec(
                    numSql, "COERCE_SC", "NUM_DIM", "COERCE_SC.NUM_DIM",
                    "ID", "ID", Collections.singletonList("VAL_NUM"), Collections.singletonList("VAL_NUM"),
                    Collections.<TargetLookupCache.ConstCondition>emptyList(), new Object[]{null}, 0,
                    null, null, "ASC");

            // Query VARCHAR col with Long(1001L) and BigDecimal("1002.00")
            spy.resetBindCounters();
            batchCache.prefetchSimpleQueryBatch(strSpec, Arrays.<Object>asList(Long.valueOf(1001L), new BigDecimal("1002.00")), 300);
            Assertions.assertEquals(2, spy.setStringCalls.get(), "VARCHAR batch IN must bind via ps.setString");
            Assertions.assertEquals(0, spy.setLongCalls.get());
            Assertions.assertEquals(0, spy.setObjectCalls.get());
            Assertions.assertEquals("StrHit_1001", batchCache.queryScalar(strSql, new Object[]{Long.valueOf(1001L)}));
            Assertions.assertEquals("StrHit_1002", batchCache.queryScalar(strSql, new Object[]{new BigDecimal("1002.00")}));

            // Query BIGINT col with String("2001") and String("2002")
            spy.resetBindCounters();
            batchCache.prefetchSimpleQueryBatch(numSpec, Arrays.<Object>asList("2001", "2002"), 300);
            Assertions.assertEquals(2, spy.setLongCalls.get(), "BIGINT batch IN must bind via ps.setLong");
            Assertions.assertEquals(0, spy.setStringCalls.get());
            Assertions.assertEquals(0, spy.setObjectCalls.get());
            Assertions.assertEquals("NumHit_2001", batchCache.queryScalar(numSql, new Object[]{"2001"}));
            Assertions.assertEquals("NumHit_2002", batchCache.queryScalar(numSql, new Object[]{"2002"}));

            // Also verify dbLookup batch IN coercion in both directions
            spy.resetBindCounters();
            batchCache.prefetchDbLookupBatch("COERCE_SC.STR_DIM", "CODE", "VAL_STR",
                    Arrays.<Object>asList(Long.valueOf(1001L), new BigDecimal("1002.00")), 300);
            Assertions.assertEquals(2, spy.setStringCalls.get());
            Assertions.assertEquals("StrHit_1001", batchCache.lookup("COERCE_SC.STR_DIM", "CODE", Long.valueOf(1001L), "VAL_STR"));
            Assertions.assertEquals("StrHit_1002", batchCache.lookup("COERCE_SC.STR_DIM", "CODE", new BigDecimal("1002.00"), "VAL_STR"));

            spy.resetBindCounters();
            batchCache.prefetchDbLookupBatch("COERCE_SC.NUM_DIM", "ID", "VAL_NUM",
                    Arrays.<Object>asList("2001", "2002"), 300);
            Assertions.assertEquals(2, spy.setLongCalls.get());
            Assertions.assertEquals("NumHit_2001", batchCache.lookup("COERCE_SC.NUM_DIM", "ID", "2001", "VAL_NUM"));
            Assertions.assertEquals("NumHit_2002", batchCache.lookup("COERCE_SC.NUM_DIM", "ID", "2002", "VAL_NUM"));

            Assertions.assertEquals(0L, batchCache.snapshotDiagnostics().getPointSqlCount(), "Batch mode must do 0 point queries");

            // --- Mode B: Point query mode (fresh cache, no prefetch) ---
            TargetLookupCache pointCache = new TargetLookupCache(dsManager, ds, dialect, "COERCE_SC", "sourceSql/sourceRow")
                    .setColumnMetaResolver(resolver);

            spy.resetBindCounters();
            Assertions.assertEquals("StrHit_1001", pointCache.queryScalar(strSql, new Object[]{Long.valueOf(1001L)}));
            Assertions.assertEquals("StrHit_1002", pointCache.queryScalar(strSql, new Object[]{new BigDecimal("1002.00")}));
            Assertions.assertEquals(2, spy.setStringCalls.get(), "VARCHAR point query must coerce Long/BigDecimal via ps.setString");
            Assertions.assertEquals(0, spy.setObjectCalls.get());

            spy.resetBindCounters();
            Assertions.assertEquals("NumHit_2001", pointCache.queryScalar(numSql, new Object[]{"2001"}));
            Assertions.assertEquals("NumHit_2002", pointCache.queryScalar(numSql, new Object[]{"2002"}));
            Assertions.assertEquals(2, spy.setLongCalls.get(), "BIGINT point query must coerce String via ps.setLong");
            Assertions.assertEquals(0, spy.setObjectCalls.get());

            spy.resetBindCounters();
            Assertions.assertEquals("StrHit_1001", pointCache.lookup("COERCE_SC.STR_DIM", "CODE", Long.valueOf(1001L), "VAL_STR"));
            Assertions.assertEquals(1, spy.setStringCalls.get());
            spy.resetBindCounters();
            Assertions.assertEquals("NumHit_2001", pointCache.lookup("COERCE_SC.NUM_DIM", "ID", "2001", "VAL_NUM"));
            Assertions.assertEquals(1, spy.setLongCalls.get());
        }
    }

    @Test
    void testSmallTablePreloadForTargetAndSourceWithOrderByAndMissingKeys() throws Exception {
        final String tgtUrl = uniqueH2Url("preload_tgt");
        final String srcUrl = uniqueH2Url("preload_src");
        try (Connection keepTgt = DriverManager.getConnection(tgtUrl, "sa", "");
             Connection keepSrc = DriverManager.getConnection(srcUrl, "sa", "")) {
            try (Statement st = keepTgt.createStatement()) {
                st.execute("CREATE SCHEMA PL_TGT");
                st.execute("CREATE TABLE PL_TGT.DIM_TIER (CODE VARCHAR(32), VER INT, TIER_NAME VARCHAR(64))");
            }
            try (Statement st = keepSrc.createStatement()) {
                st.execute("CREATE SCHEMA PL_SRC");
                st.execute("CREATE TABLE PL_SRC.OLD_DICT (CODE VARCHAR(32), SEQ_NO INT, LABEL VARCHAR(64))");
            }
            // 50 keys x 2 versions = 100 rows on each side (inserted in non-sorted order)
            try (PreparedStatement psT = keepTgt.prepareStatement("INSERT INTO PL_TGT.DIM_TIER VALUES (?, ?, ?)");
                 PreparedStatement psS = keepSrc.prepareStatement("INSERT INTO PL_SRC.OLD_DICT VALUES (?, ?, ?)")) {
                for (int k = 1; k <= 50; k++) {
                    String code = "T" + k;
                    psT.setString(1, code); psT.setInt(2, 1); psT.setString(3, "TierOld_" + k); psT.addBatch();
                    psT.setString(1, code); psT.setInt(2, 3); psT.setString(3, "TierMax_" + k); psT.addBatch();
                    psT.setString(1, code); psT.setInt(2, 2); psT.setString(3, "TierMid_" + k); psT.addBatch();

                    psS.setString(1, code); psS.setInt(2, 20); psS.setString(3, "LabelLate_" + k); psS.addBatch();
                    psS.setString(1, code); psS.setInt(2, 10); psS.setString(3, "LabelFirst_" + k); psS.addBatch();
                }
                psT.executeBatch();
                psS.executeBatch();
            }

            final JdbcSpyMetrics tgtSpy = new JdbcSpyMetrics();
            final JdbcSpyMetrics srcSpy = new JdbcSpyMetrics();
            MigDatasource srcDs = h2Datasource(41L);
            MigDatasource tgtDs = h2Datasource(42L);
            DynamicDataSourceManager dsManager = mockDualDsManager(srcDs, srcUrl, tgtDs, tgtUrl, srcSpy, tgtSpy);
            H2Dialect dialect = new H2Dialect();

            TargetLookupCache targetCache = new TargetLookupCache(dsManager, tgtDs, dialect, "PL_TGT", "targetSql/targetRow");
            TargetLookupCache sourceCache = new TargetLookupCache(dsManager, srcDs, dialect, "PL_SRC", "sourceSql/sourceRow");

            MappingJobDsl dsl = new MappingJobDsl();
            MappingJobDsl.ContextVarSpec cvT = new MappingJobDsl.ContextVarSpec();
            cvT.setName("tier");
            cvT.setExpr("targetRow(\"SELECT TIER_NAME FROM PL_TGT.DIM_TIER WHERE CODE = ? ORDER BY VER DESC\", t0.CODE)");
            MappingJobDsl.ContextVarSpec cvS = new MappingJobDsl.ContextVarSpec();
            cvS.setName("oldDict");
            cvS.setExpr("sourceRow(\"SELECT LABEL FROM PL_SRC.OLD_DICT WHERE CODE = ? ORDER BY SEQ_NO ASC\", t0.CODE)");
            dsl.setContextVars(Arrays.asList(cvT, cvS));

            MappingJobDsl.TargetTableSpec tgt = new MappingJobDsl.TargetTableSpec();
            tgt.setTargetId("t1");
            tgt.setTable("OUT_PRELOAD");
            tgt.setFieldMappings(Arrays.asList(
                    exprField("TIER_NAME", "$ctx.tier != nil ? $ctx.tier.TIER_NAME : nil"),
                    exprField("OLD_LABEL", "$ctx.oldDict != nil ? $ctx.oldDict.LABEL : nil")
            ));
            dsl.setTargets(Collections.singletonList(tgt));

            List<ColumnMeta> tgtMetas = Arrays.asList(
                    colMeta("TIER_NAME", CanonicalType.STRING, 64),
                    colMeta("OLD_LABEL", CanonicalType.STRING, 64));
            Map<String, List<ColumnMeta>> tgtColMap = Collections.singletonMap("t1", tgtMetas);

            RowSchema schema = new RowSchema(
                    Collections.singletonList("t0.CODE"),
                    Collections.singletonList(CanonicalType.STRING));

            LookupBatchPrefetcher prefetcher = LookupBatchPrefetcher.compile(dsl, schema);
            prefetcher.preloadSmallTables(targetCache, sourceCache, Collections.<String>emptySet(), 5000, new AtomicBoolean(false));

            int tgtQueriesAfterPreload = tgtSpy.executeQueryCalls.get();
            int srcQueriesAfterPreload = srcSpy.executeQueryCalls.get();
            Assertions.assertTrue(tgtQueriesAfterPreload >= 1 && tgtQueriesAfterPreload <= 2, "Preload must stream table once");
            Assertions.assertTrue(srcQueriesAfterPreload >= 1 && srcQueriesAfterPreload <= 2, "Preload must stream table once");

            // Transform 1,000 rows: 900 hits + 100 missing keys
            List<RowData> rows = new ArrayList<RowData>(1000);
            for (int i = 0; i < 900; i++) {
                rows.add(row("T" + ((i % 50) + 1)));
            }
            for (int i = 0; i < 100; i++) {
                rows.add(row("MISSING_" + i));
            }

            // prefetchChunk must no-op on already-preloaded descriptors
            prefetcher.prefetchChunk(rows, schema, targetCache, sourceCache, 300, new AtomicBoolean(false));

            TransformEngine engine = new TransformEngine(new SnowflakeIdGenerator(4L));
            TransformEngine.PreparedTransformPlan plan = engine.preparePlan(schema, dsl, tgtColMap);
            TransformEngine.TransformContext ctx = new TransformEngine.TransformContext(
                    new SequenceBlockAllocator().newShardSequenceView(), null, null, targetCache, sourceCache);

            for (int i = 0; i < 1000; i++) {
                TargetRow out = engine.transformRow(rows.get(i), schema, dsl, tgtColMap, dialect.typeMapper(), ctx, plan)
                        .getRowsByTarget().get("t1").get(0);
                if (i < 900) {
                    int k = (i % 50) + 1;
                    Assertions.assertEquals("TierMax_" + k, out.getValues()[0], "In-memory ORDER BY DESC failed");
                    Assertions.assertEquals("LabelFirst_" + k, out.getValues()[1], "In-memory ORDER BY ASC failed");
                } else {
                    Assertions.assertNull(out.getValues()[0], "Missing key must return null");
                    Assertions.assertNull(out.getValues()[1], "Missing key must return null");
                }
            }

            // ZERO additional DB queries during all 1,000 rows (including 100 missing keys)!
            Assertions.assertEquals(tgtQueriesAfterPreload, tgtSpy.executeQueryCalls.get(), "0 DB queries allowed after preload (target)");
            Assertions.assertEquals(srcQueriesAfterPreload, srcSpy.executeQueryCalls.get(), "0 DB queries allowed after preload (source)");

            TargetLookupCache.LookupDiagnosticsSnapshot tgtSnap = targetCache.snapshotDiagnostics();
            TargetLookupCache.LookupDiagnosticsSnapshot srcSnap = sourceCache.snapshotDiagnostics();
            Assertions.assertEquals(1000L, tgtSnap.getPreloadHits());
            Assertions.assertEquals(0L, tgtSnap.getBatchSqlCount());
            Assertions.assertEquals(0L, tgtSnap.getPointSqlCount());
            Assertions.assertTrue(tgtSnap.getPreloadedTables().contains("PL_TGT.DIM_TIER"));

            Assertions.assertEquals(1000L, srcSnap.getPreloadHits());
            Assertions.assertEquals(0L, srcSnap.getBatchSqlCount());
            Assertions.assertEquals(0L, srcSnap.getPointSqlCount());
            Assertions.assertTrue(srcSnap.getPreloadedTables().contains("PL_SRC.OLD_DICT"));
        }
    }

    @Test
    void testActiveWriteTargetGuardSkipsPreloadForWrittenTableButPreloadsStaticTables() throws Exception {
        final String tgtUrl = uniqueH2Url("active_guard_tgt");
        final String srcUrl = uniqueH2Url("active_guard_src");
        try (Connection keepTgt = DriverManager.getConnection(tgtUrl, "sa", "");
             Connection keepSrc = DriverManager.getConnection(srcUrl, "sa", "")) {
            try (Statement st = keepTgt.createStatement()) {
                st.execute("CREATE SCHEMA GUARD_TGT");
                st.execute("CREATE TABLE GUARD_TGT.ACTIVE_OUT (CODE VARCHAR(32) PRIMARY KEY, VAL VARCHAR(64))");
                st.execute("CREATE TABLE GUARD_TGT.STATIC_DIM (CODE VARCHAR(32) PRIMARY KEY, VAL VARCHAR(64))");
                st.execute("INSERT INTO GUARD_TGT.ACTIVE_OUT VALUES ('K1', 'InitialK1')");
                st.execute("INSERT INTO GUARD_TGT.STATIC_DIM VALUES ('S1', 'StaticVal1')");
            }
            try (Statement st = keepSrc.createStatement()) {
                st.execute("CREATE SCHEMA GUARD_SRC");
                st.execute("CREATE TABLE GUARD_SRC.ACTIVE_OUT (CODE VARCHAR(32) PRIMARY KEY, VAL VARCHAR(64))");
                st.execute("INSERT INTO GUARD_SRC.ACTIVE_OUT VALUES ('K1', 'SourceReadOnlyK1')");
            }

            MigDatasource srcDs = h2Datasource(51L);
            MigDatasource tgtDs = h2Datasource(52L);
            DynamicDataSourceManager dsManager = mockDualDsManager(srcDs, srcUrl, tgtDs, tgtUrl, null, null);
            H2Dialect dialect = new H2Dialect();

            TargetLookupCache targetCache = new TargetLookupCache(dsManager, tgtDs, dialect, "GUARD_TGT", "targetSql/targetRow");
            TargetLookupCache sourceCache = new TargetLookupCache(dsManager, srcDs, dialect, "GUARD_SRC", "sourceSql/sourceRow");

            MappingJobDsl dsl = new MappingJobDsl();
            MappingJobDsl.TargetTableSpec tgt = new MappingJobDsl.TargetTableSpec();
            tgt.setTargetId("t1");
            tgt.setTable("ACTIVE_OUT");
            tgt.setFieldMappings(Arrays.asList(
                    exprField("FROM_ACTIVE_TGT", "targetSql(\"SELECT VAL FROM GUARD_TGT.ACTIVE_OUT WHERE CODE = ?\", t0.CODE)"),
                    exprField("FROM_STATIC_TGT", "targetSql(\"SELECT VAL FROM GUARD_TGT.STATIC_DIM WHERE CODE = ?\", t0.SCODE)"),
                    exprField("FROM_SRC", "sourceSql(\"SELECT VAL FROM GUARD_SRC.ACTIVE_OUT WHERE CODE = ?\", t0.CODE)")
            ));
            dsl.setTargets(Collections.singletonList(tgt));

            List<ColumnMeta> tgtMetas = Arrays.asList(
                    colMeta("FROM_ACTIVE_TGT", CanonicalType.STRING, 64),
                    colMeta("FROM_STATIC_TGT", CanonicalType.STRING, 64),
                    colMeta("FROM_SRC", CanonicalType.STRING, 64));
            Map<String, List<ColumnMeta>> tgtColMap = Collections.singletonMap("t1", tgtMetas);

            RowSchema schema = new RowSchema(
                    Arrays.asList("t0.CODE", "t0.SCODE"),
                    Arrays.asList(CanonicalType.STRING, CanonicalType.STRING));

            Set<String> activeWriteTargets = new HashSet<String>(Arrays.asList("active_out", "guard_tgt.active_out"));
            LookupBatchPrefetcher prefetcher = LookupBatchPrefetcher.compile(dsl, schema);
            prefetcher.preloadSmallTables(targetCache, sourceCache, activeWriteTargets, 5000, new AtomicBoolean(false));

            // STATIC_DIM (target) and GUARD_SRC.ACTIVE_OUT (source) MUST be preloaded; GUARD_TGT.ACTIVE_OUT MUST be skipped!
            List<String> preloadedTgt = targetCache.snapshotDiagnostics().getPreloadedTables();
            Assertions.assertFalse(preloadedTgt.contains("GUARD_TGT.ACTIVE_OUT"), "Actively written target table must NEVER preload");
            Assertions.assertTrue(preloadedTgt.contains("GUARD_TGT.STATIC_DIM"), "Static non-written target table must preload");
            Assertions.assertTrue(sourceCache.snapshotDiagnostics().getPreloadedTables().contains("GUARD_SRC.ACTIVE_OUT"),
                    "Read-only source table must still preload even with matching bare table name");

            // Insert a new row into ACTIVE_OUT AFTER preload phase to verify Batch IN sees live data
            try (Statement st = keepTgt.createStatement()) {
                st.execute("INSERT INTO GUARD_TGT.ACTIVE_OUT VALUES ('K2', 'WrittenAfterPreload')");
            }

            List<RowData> chunk = Arrays.asList(row("K1", "S1"), row("K2", "S1"));
            prefetcher.prefetchChunk(chunk, schema, targetCache, sourceCache, 300, new AtomicBoolean(false));

            TransformEngine engine = new TransformEngine(new SnowflakeIdGenerator(5L));
            TransformEngine.PreparedTransformPlan plan = engine.preparePlan(schema, dsl, tgtColMap);
            TransformEngine.TransformContext ctx = new TransformEngine.TransformContext(
                    new SequenceBlockAllocator().newShardSequenceView(), null, null, targetCache, sourceCache);

            TargetRow out1 = engine.transformRow(chunk.get(0), schema, dsl, tgtColMap, dialect.typeMapper(), ctx, plan)
                    .getRowsByTarget().get("t1").get(0);
            TargetRow out2 = engine.transformRow(chunk.get(1), schema, dsl, tgtColMap, dialect.typeMapper(), ctx, plan)
                    .getRowsByTarget().get("t1").get(0);

            Assertions.assertEquals("InitialK1", out1.getValues()[0]);
            Assertions.assertEquals("StaticVal1", out1.getValues()[1]);
            Assertions.assertEquals("SourceReadOnlyK1", out1.getValues()[2]);

            Assertions.assertEquals("WrittenAfterPreload", out2.getValues()[0]);
            Assertions.assertEquals("StaticVal1", out2.getValues()[1]);
            Assertions.assertNull(out2.getValues()[2]);

            // Target: ACTIVE_OUT ran 1 Batch IN SQL (0 point SQLs), STATIC_DIM got 2 preloadHits
            TargetLookupCache.LookupDiagnosticsSnapshot tSnap = targetCache.snapshotDiagnostics();
            Assertions.assertEquals(1L, tSnap.getBatchSqlCount());
            Assertions.assertEquals(0L, tSnap.getPointSqlCount());
            Assertions.assertEquals(2L, tSnap.getPreloadHits());
            Assertions.assertEquals(2L, tSnap.getCacheHits());

            // Source: 100% preload hits, 0 batch/point SQLs
            TargetLookupCache.LookupDiagnosticsSnapshot sSnap = sourceCache.snapshotDiagnostics();
            Assertions.assertEquals(2L, sSnap.getPreloadHits());
            Assertions.assertEquals(0L, sSnap.getBatchSqlCount());
            Assertions.assertEquals(0L, sSnap.getPointSqlCount());
        }
    }

    @Test
    void testComplexUnbatchableSqlFallbackTop1SingleFlightAndZeroSetReadOnly() throws Exception {
        final String url = uniqueH2Url("complex_fallback");
        try (Connection keep = DriverManager.getConnection(url, "sa", "")) {
            try (Statement st = keep.createStatement()) {
                st.execute("CREATE SCHEMA CPLX_SC");
                st.execute("CREATE TABLE CPLX_SC.DEPT (ID INT PRIMARY KEY, DEPT_NAME VARCHAR(64))");
                st.execute("CREATE TABLE CPLX_SC.EMP (ID INT PRIMARY KEY, CODE VARCHAR(32), DEPT_ID INT)");
                st.execute("CREATE TABLE CPLX_SC.CATALOG (CODE VARCHAR(32) PRIMARY KEY, TITLE VARCHAR(64))");
                st.execute("INSERT INTO CPLX_SC.DEPT VALUES (1, 'Engineering'), (2, 'Finance')");
                st.execute("INSERT INTO CPLX_SC.EMP VALUES (10, 'E001', 1), (11, 'E001', 2)");
                st.execute("INSERT INTO CPLX_SC.CATALOG VALUES ('CAT_A1', 'Alpha One'), ('CAT_A2', 'Alpha Two')");
            }

            final JdbcSpyMetrics spy = new JdbcSpyMetrics();
            MigDatasource ds = h2Datasource(60L);
            DynamicDataSourceManager dsManager = mockDsManager(url, 60L, spy);
            H2Dialect dialect = new H2Dialect();
            TargetLookupCache cache = new TargetLookupCache(dsManager, ds, dialect, "CPLX_SC", "targetSql/targetRow");

            String joinSql = "SELECT e.ID, d.DEPT_NAME FROM CPLX_SC.EMP e JOIN CPLX_SC.DEPT d ON e.DEPT_ID = d.ID WHERE e.CODE = ? ORDER BY e.ID DESC";
            String likeSql = "SELECT CODE, TITLE FROM CPLX_SC.CATALOG WHERE CODE LIKE ? ORDER BY CODE ASC";
            String cteSql = "WITH cte AS (SELECT CODE, TITLE FROM CPLX_SC.CATALOG) SELECT CODE, TITLE FROM cte WHERE CODE = ?";

            MappingJobDsl dsl = new MappingJobDsl();
            MappingJobDsl.TargetTableSpec tgt = new MappingJobDsl.TargetTableSpec();
            tgt.setTargetId("t1");
            tgt.setTable("OUT_CPLX");
            tgt.setFieldMappings(Arrays.asList(
                    exprField("JOIN_COL", "targetSql(\"" + joinSql + "\", t0.CODE)"),
                    exprField("LIKE_COL", "targetSql(\"" + likeSql + "\", t0.PAT)"),
                    exprField("CTE_COL", "targetSql(\"" + cteSql + "\", t0.CAT_CODE)")
            ));
            dsl.setTargets(Collections.singletonList(tgt));

            RowSchema schema = new RowSchema(
                    Arrays.asList("t0.CODE", "t0.PAT", "t0.CAT_CODE"),
                    Arrays.asList(CanonicalType.STRING, CanonicalType.STRING, CanonicalType.STRING));

            LookupBatchPrefetcher prefetcher = LookupBatchPrefetcher.compile(dsl, schema);
            Assertions.assertTrue(prefetcher.hasAnyLookups(), "Complex SQL must still be flagged as hasAnyLookups");
            Assertions.assertFalse(prefetcher.hasBatchableLookups(), "JOIN / LIKE / WITH CTE must not be batch-rewritten");
            Assertions.assertEquals(0, prefetcher.getDescriptorCount());

            // 1. JOIN with Top-1 pushdown (ORDER BY e.ID DESC -> ID 11, Finance)
            Map<String, Object> joinRow = cache.queryRow(joinSql, new Object[]{"E001"});
            Assertions.assertNotNull(joinRow);
            Assertions.assertEquals(11, ((Number) joinRow.get("ID")).intValue());
            Assertions.assertEquals("Finance", joinRow.get("DEPT_NAME"));

            // 2. LIKE with Top-1 pushdown (ORDER BY CODE ASC -> CAT_A1)
            Map<String, Object> likeRow = cache.queryRow(likeSql, new Object[]{"CAT_A%"});
            Assertions.assertNotNull(likeRow);
            Assertions.assertEquals("CAT_A1", likeRow.get("CODE"));
            Assertions.assertEquals("Alpha One", likeRow.get("TITLE"));

            // 3. WITH CTE runs unwrapped with setMaxRows(1)
            Map<String, Object> cteRow = cache.queryRow(cteSql, new Object[]{"CAT_A2"});
            Assertions.assertNotNull(cteRow);
            Assertions.assertEquals("Alpha Two", cteRow.get("TITLE"));

            // Verify Top-1 limit pushdown applied to JOIN and LIKE queries, and ZERO setReadOnly calls
            Assertions.assertEquals(0, spy.setReadOnlyCalls.get(), "Complex point queries must make 0 setReadOnly calls");
            boolean joinHadFetchFirst = false;
            boolean likeHadFetchFirst = false;
            for (String s : spy.executedSqls) {
                String up = s.toUpperCase(Locale.ROOT);
                if (up.contains("JOIN CPLX_SC.DEPT") && up.contains("FETCH FIRST 1 ROWS ONLY")) {
                    joinHadFetchFirst = true;
                }
                if (up.contains("LIKE ?") && up.contains("FETCH FIRST 1 ROWS ONLY")) {
                    likeHadFetchFirst = true;
                }
            }
            Assertions.assertTrue(joinHadFetchFirst, "JOIN point query must push down FETCH FIRST 1 ROWS ONLY");
            Assertions.assertTrue(likeHadFetchFirst, "LIKE point query must push down FETCH FIRST 1 ROWS ONLY");

            // 4. Single-Flight dedup on cold complex JOIN key
            spy.resetQueryCount();
            spy.queryDelayMs = 40L;
            ExecutorService pool = Executors.newFixedThreadPool(6);
            try {
                CyclicBarrier barrier = new CyclicBarrier(6);
                List<Future<Map<String, Object>>> futs = new ArrayList<Future<Map<String, Object>>>(6);
                for (int i = 0; i < 6; i++) {
                    futs.add(pool.submit(() -> {
                        barrier.await(5, TimeUnit.SECONDS);
                        return cache.queryRow(joinSql, new Object[]{"E_CONCURRENT_MISS"});
                    }));
                }
                for (Future<Map<String, Object>> f : futs) {
                    Assertions.assertNull(f.get(10, TimeUnit.SECONDS));
                }
                Assertions.assertEquals(1, spy.executeQueryCalls.get(), "Single-Flight must dedup concurrent complex SQL cold misses to 1 DB query");
            } finally {
                pool.shutdownNow();
            }
        }
    }

    // =========================================================================
    // 2. Redundant RTT Elimination Verification
    // =========================================================================

    @Test
    void testZeroRedundantRttsOnSchemaQualifiedAndDefaultSchemaQueries() throws Exception {
        final String url = uniqueH2Url("zero_rtt_verify");
        try (Connection keep = DriverManager.getConnection(url, "sa", "")) {
            try (Statement st = keep.createStatement()) {
                st.execute("CREATE SCHEMA RTT_SC");
                st.execute("CREATE TABLE RTT_SC.DIM_ITEMS (CODE VARCHAR(32) PRIMARY KEY, LABEL VARCHAR(64))");
                st.execute("CREATE TABLE PUBLIC.PUB_ITEMS (CODE VARCHAR(32) PRIMARY KEY, LABEL VARCHAR(64))");
            }
            try (PreparedStatement ps1 = keep.prepareStatement("INSERT INTO RTT_SC.DIM_ITEMS VALUES (?, ?)");
                 PreparedStatement ps2 = keep.prepareStatement("INSERT INTO PUBLIC.PUB_ITEMS VALUES (?, ?)")) {
                for (int i = 1; i <= 30; i++) {
                    ps1.setString(1, "Q" + i); ps1.setString(2, "Qual_" + i); ps1.addBatch();
                    ps2.setString(1, "P" + i); ps2.setString(2, "Pub_" + i); ps2.addBatch();
                }
                ps1.executeBatch();
                ps2.executeBatch();
            }

            final JdbcSpyMetrics qualSpy = new JdbcSpyMetrics();
            MigDatasource ds = h2Datasource(70L);
            DynamicDataSourceManager qualDsMgr = mockDsManager(url, 70L, qualSpy);
            H2Dialect dialect = new H2Dialect();

            // Part A: Schema-qualified queries when defaultSchema != connection's PUBLIC schema
            TargetLookupCache qualCache = new TargetLookupCache(qualDsMgr, ds, dialect, "RTT_SC", "targetSql/targetRow");
            String qualSql = "SELECT LABEL FROM RTT_SC.DIM_ITEMS WHERE CODE = ?";
            for (int i = 1; i <= 20; i++) {
                Assertions.assertEquals("Qual_" + i, qualCache.queryScalar(qualSql, new Object[]{"Q" + i}));
            }
            // Also test dbLookup (auto-qualified) and batch IN prefetch
            Assertions.assertEquals("Qual_21", qualCache.lookup("DIM_ITEMS", "CODE", "Q21", "LABEL"));
            TargetLookupCache.BatchQuerySpec bSpec = new TargetLookupCache.BatchQuerySpec(
                    qualSql, "RTT_SC", "DIM_ITEMS", "RTT_SC.DIM_ITEMS",
                    "CODE", "CODE", Collections.singletonList("LABEL"), Collections.singletonList("LABEL"),
                    Collections.<TargetLookupCache.ConstCondition>emptyList(), new Object[]{null}, 0,
                    null, null, "ASC");
            qualCache.prefetchSimpleQueryBatch(bSpec, Arrays.<Object>asList("Q22", "Q23", "Q24", "Q25"), 300);
            Assertions.assertEquals("Qual_25", qualCache.queryScalar(qualSql, new Object[]{"Q25"}));

            Assertions.assertEquals(0, qualSpy.setReadOnlyCalls.get(), "0 setReadOnly calls expected");
            Assertions.assertEquals(0, qualSpy.isReadOnlyCalls.get(), "0 isReadOnly calls expected");
            Assertions.assertEquals(0, qualSpy.getSchemaCalls.get(), "0 getSchema calls expected on schema-qualified SQL");
            Assertions.assertEquals(0, qualSpy.setSchemaStmtCalls.get(), "0 SET SCHEMA statements expected on schema-qualified SQL");

            // Part B: Unqualified queries when defaultSchema matches connection's pool default ("PUBLIC")
            final JdbcSpyMetrics unqualSpy = new JdbcSpyMetrics();
            DynamicDataSourceManager unqualDsMgr = mockDsManager(url, 70L, unqualSpy);
            TargetLookupCache pubCache = new TargetLookupCache(unqualDsMgr, ds, dialect, "PUBLIC", "sourceSql/sourceRow");
            String unqualSql = "SELECT LABEL FROM PUB_ITEMS WHERE CODE = ?";
            for (int i = 1; i <= 20; i++) {
                Assertions.assertEquals("Pub_" + i, pubCache.queryScalar(unqualSql, new Object[]{"P" + i}));
            }
            Assertions.assertEquals(0, unqualSpy.setReadOnlyCalls.get(), "0 setReadOnly calls expected");
            Assertions.assertEquals(0, unqualSpy.isReadOnlyCalls.get(), "0 isReadOnly calls expected");
            Assertions.assertEquals(1, unqualSpy.getSchemaCalls.get(), "Pool default schema must be probed lazily at most ONCE across 20 queries");
            Assertions.assertEquals(0, unqualSpy.setSchemaStmtCalls.get(), "0 SET SCHEMA statements expected when pool default matches");
        }
    }

    // =========================================================================
    // 3. Latency-Injected Performance Benchmarks (Quantified Proof!)
    // =========================================================================

    @Test
    void benchmark1_LargeTableBatchInVsNPlus1PointQuery() throws Exception {
        final String url = uniqueH2Url("bench1_batch_in");
        final int rowCount = 400;
        final long rttMs = 3L;
        try (Connection keep = DriverManager.getConnection(url, "sa", "")) {
            try (Statement st = keep.createStatement()) {
                st.execute("CREATE SCHEMA B1");
                st.execute("CREATE TABLE B1.SRC_TXN (ID BIGINT PRIMARY KEY, CUST_CODE VARCHAR(32))");
                st.execute("CREATE TABLE B1.DIM_CUST (CUST_CODE VARCHAR(32) PRIMARY KEY, CUST_NAME VARCHAR(64), TIER VARCHAR(16))");
                st.execute("CREATE TABLE B1.TGT_TXN (ID BIGINT PRIMARY KEY, CUST_NAME VARCHAR(64), TIER VARCHAR(16))");
            }
            try (PreparedStatement psS = keep.prepareStatement("INSERT INTO B1.SRC_TXN VALUES (?, ?)");
                 PreparedStatement psD = keep.prepareStatement("INSERT INTO B1.DIM_CUST VALUES (?, ?, ?)")) {
                for (int i = 1; i <= rowCount; i++) {
                    String code = "C" + String.format(Locale.ROOT, "%05d", i);
                    psS.setLong(1, i);
                    psS.setString(2, code);
                    psS.addBatch();
                    psD.setString(1, code);
                    psD.setString(2, "Name_" + i);
                    psD.setString(3, "T" + (i % 5));
                    psD.addBatch();
                }
                psS.executeBatch();
                psD.executeBatch();
            }

            H2Dialect dialect = new H2Dialect();
            MigDatasource ds = h2Datasource(101L);
            MappingJobDsl dsl = buildLookupDsl(
                    "B1", "SRC_TXN", "B1", "TGT_TXN",
                    "targetRow(\"SELECT CUST_NAME, TIER FROM B1.DIM_CUST WHERE CUST_CODE = ?\", t0.CUST_CODE)",
                    null, 5000);
            List<ColumnMeta> tgtMetas = Arrays.asList(
                    pkColMeta("ID", CanonicalType.BIGINT),
                    colMeta("CUST_NAME", CanonicalType.STRING, 64),
                    colMeta("TIER", CanonicalType.STRING, 16));
            Map<String, List<ColumnMeta>> tgtColMap = Collections.singletonMap("t1", tgtMetas);
            RowSchema schema = new RowSchema(
                    Arrays.asList("t0.ID", "t0.CUST_CODE"),
                    Arrays.asList(CanonicalType.BIGINT, CanonicalType.STRING));

            List<RowData> allRows = new ArrayList<RowData>(rowCount);
            for (int i = 1; i <= rowCount; i++) {
                allRows.add(row(Long.valueOf(i), "C" + String.format(Locale.ROOT, "%05d", i)));
            }

            TransformEngine engine = new TransformEngine(new SnowflakeIdGenerator(10L));
            TransformEngine.PreparedTransformPlan plan = engine.preparePlan(schema, dsl, tgtColMap);

            // Tiny 2-row JVM/H2/Aviator warmup (unmeasured) so JIT cold-start doesn't skew ms numbers
            {
                DynamicDataSourceManager warmMgr = mockDsManager(url, 101L, new JdbcSpyMetrics());
                TargetLookupCache warmCache = new TargetLookupCache(warmMgr, ds, dialect, "B1", "targetSql/targetRow");
                LookupBatchPrefetcher warmPref = LookupBatchPrefetcher.compile(dsl, schema);
                warmPref.prefetchChunk(allRows.subList(0, 2), schema, warmCache, null, 300, new AtomicBoolean(false));
                TransformEngine.TransformContext warmCtx = new TransformEngine.TransformContext(
                        new SequenceBlockAllocator().newShardSequenceView(), null, null, warmCache, null);
                engine.transformRow(allRows.get(0), schema, dsl, tgtColMap, dialect.typeMapper(), warmCtx, plan);
            }

            // 1. Baseline: Unprefetched N+1 Point Queries (400 distinct keys x 3ms simulated RTT)
            JdbcSpyMetrics n1Spy = new JdbcSpyMetrics();
            n1Spy.queryDelayMs = rttMs;
            DynamicDataSourceManager n1DsMgr = mockDsManager(url, 101L, n1Spy);
            TargetLookupCache n1Cache = new TargetLookupCache(n1DsMgr, ds, dialect, "B1", "targetSql/targetRow");
            TransformEngine.TransformContext n1Ctx = new TransformEngine.TransformContext(
                    new SequenceBlockAllocator().newShardSequenceView(), null, null, n1Cache, null);

            long n1StartNs = System.nanoTime();
            for (int i = 0; i < rowCount; i++) {
                TargetRow tr = engine.transformRow(allRows.get(i), schema, dsl, tgtColMap, dialect.typeMapper(), n1Ctx, plan)
                        .getRowsByTarget().get("t1").get(0);
                Assertions.assertEquals("Name_" + (i + 1), tr.getValues()[1]);
            }
            long n1ElapsedMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - n1StartNs));
            long n1SqlCount = n1Cache.snapshotDiagnostics().getPointSqlCount();

            // 2. Optimized: Batch IN Prefetch (smallTableThreshold = 0, batchSize = 300) via real ShardPipelineWorker
            JdbcSpyMetrics optSpy = new JdbcSpyMetrics();
            optSpy.queryDelayMs = rttMs;
            DynamicDataSourceManager optDsMgr = mockDsManager(url, 101L, optSpy);
            TargetLookupCache optCache = new TargetLookupCache(optDsMgr, ds, dialect, "B1", "targetSql/targetRow");
            LookupBatchPrefetcher prefetcher = LookupBatchPrefetcher.compile(dsl, schema);
            // smallTableThreshold = 0 -> preload disabled
            prefetcher.preloadSmallTables(optCache, null, Collections.<String>emptySet(), 0, new AtomicBoolean(false));

            SourceSqlBuilder.CompiledSourceSql compiledSrc = new SourceSqlBuilder.CompiledSourceSql(
                    "SELECT t0.\"ID\" AS \"t0.ID\", t0.\"CUST_CODE\" AS \"t0.CUST_CODE\" FROM \"B1\".\"SRC_TXN\" t0",
                    Arrays.asList("t0.ID", "t0.CUST_CODE"),
                    Arrays.asList(pkColMeta("ID", CanonicalType.BIGINT), colMeta("CUST_CODE", CanonicalType.STRING, 32)),
                    Collections.singletonList("t0.ID"));
            ShardSpec shardSpec = singleStreamShard();
            TransformEngine.TransformContext optCtx = new TransformEngine.TransformContext(
                    new SequenceBlockAllocator().newShardSequenceView(), null, null, optCache, null);
            DirtyRecordSink dirtySink = newNoOpDirtySink(tgtColMap);
            ShardPipelineWorker.PipelineOptions pipeOpts = new ShardPipelineWorker.PipelineOptions();
            pipeOpts.setLookupPrefetcher(prefetcher);
            pipeOpts.setLookupBatchSize(300);

            ExecutorService readerExec = Executors.newSingleThreadExecutor();
            long optElapsedMs;
            try (Connection srcConn = DriverManager.getConnection(url, "sa", "");
                 Connection tgtConn = DriverManager.getConnection(url, "sa", "")) {
                long optStartNs = System.nanoTime();
                ShardPipelineWorker.ShardMetrics sm = new ShardPipelineWorker().runShard(
                        srcConn, tgtConn, dialect, dialect, compiledSrc, shardSpec, dsl,
                        "B1", tgtColMap, engine, optCtx, dirtySink, readerExec,
                        new AtomicBoolean(false), new AtomicBoolean(false), 500, 4,
                        null, null, null, pipeOpts);
                optElapsedMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - optStartNs));
                Assertions.assertEquals(rowCount, sm.readRows.get());
                Assertions.assertEquals(rowCount, sm.writeRows.get());
                Assertions.assertEquals(0L, sm.dirtyRows.get());
            } finally {
                readerExec.shutdownNow();
            }

            // Verify all 400 written rows in H2 target table
            try (Statement st = keep.createStatement();
                 ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM B1.TGT_TXN WHERE CUST_NAME = CONCAT('Name_', CAST(ID AS VARCHAR))")) {
                Assertions.assertTrue(rs.next());
                Assertions.assertEquals(rowCount, rs.getInt(1), "All 400 written rows must match expected lookup values");
            }

            TargetLookupCache.LookupDiagnosticsSnapshot optSnap = optCache.snapshotDiagnostics();
            long optSqlCount = optSnap.getBatchSqlCount() + optSnap.getPointSqlCount();
            double speedup = (double) n1ElapsedMs / (double) optElapsedMs;
            double sqlReductionPct = ((double) (n1SqlCount - optSqlCount) * 100.0) / (double) n1SqlCount;

            System.out.println(String.format(Locale.ROOT,
                    "[BENCH-1 Large Table Batch IN vs N+1 | 400 distinct keys, %dms RTT] "
                            + "N+1: %dms (%d SQLs) | Batch IN (ShardPipelineWorker): %dms (%d batch SQLs, %d point SQLs) | "
                            + "Speedup: %.1fx | SQL reduction: %.2f%%",
                    rttMs, n1ElapsedMs, n1SqlCount, optElapsedMs,
                    optSnap.getBatchSqlCount(), optSnap.getPointSqlCount(), speedup, sqlReductionPct));

            Assertions.assertEquals(400L, n1SqlCount);
            Assertions.assertEquals(2L, optSnap.getBatchSqlCount());
            Assertions.assertEquals(0L, optSnap.getPointSqlCount());
            Assertions.assertTrue(optElapsedMs < 200L, "Batch IN ShardPipelineWorker expected fast (<200ms), got " + optElapsedMs + "ms");
            Assertions.assertTrue(speedup >= 15.0, "Expected >= 15x speedup, got " + speedup + "x");
            Assertions.assertTrue(sqlReductionPct >= 99.0, "Expected >= 99% SQL reduction, got " + sqlReductionPct + "%");
        }
    }

    @Test
    void benchmark2_SmallDimTablePreloadVsNPlus1() throws Exception {
        final String url = uniqueH2Url("bench2_preload");
        final int dimRows = 200;
        final int srcRows = 1000;
        final long rttMs = 3L;
        try (Connection keep = DriverManager.getConnection(url, "sa", "")) {
            try (Statement st = keep.createStatement()) {
                st.execute("CREATE SCHEMA B2");
                st.execute("CREATE TABLE B2.DIM_BRANCH (BR_CODE VARCHAR(32) PRIMARY KEY, BR_NAME VARCHAR(64))");
            }
            try (PreparedStatement ps = keep.prepareStatement("INSERT INTO B2.DIM_BRANCH VALUES (?, ?)")) {
                for (int i = 1; i <= dimRows; i++) {
                    ps.setString(1, "BR" + i);
                    ps.setString(2, "Branch_" + i);
                    ps.addBatch();
                }
                ps.executeBatch();
            }

            H2Dialect dialect = new H2Dialect();
            MigDatasource ds = h2Datasource(102L);

            MappingJobDsl dsl = new MappingJobDsl();
            MappingJobDsl.TargetTableSpec tgt = new MappingJobDsl.TargetTableSpec();
            tgt.setTargetId("t1");
            tgt.setTable("TGT_B2");
            tgt.setFieldMappings(Collections.singletonList(
                    exprField("BR_NAME", "targetSql(\"SELECT BR_NAME FROM B2.DIM_BRANCH WHERE BR_CODE = ?\", t0.BR_CODE)")
            ));
            dsl.setTargets(Collections.singletonList(tgt));

            List<ColumnMeta> tgtMetas = Collections.singletonList(colMeta("BR_NAME", CanonicalType.STRING, 64));
            Map<String, List<ColumnMeta>> tgtColMap = Collections.singletonMap("t1", tgtMetas);
            RowSchema schema = new RowSchema(
                    Collections.singletonList("t0.BR_CODE"),
                    Collections.singletonList(CanonicalType.STRING));

            // 1,000 rows referencing all 200 existing branch codes (x4 = 800 rows) + 200 distinct unknown codes (200 rows)
            List<RowData> rows = new ArrayList<RowData>(srcRows);
            for (int i = 0; i < 800; i++) {
                rows.add(row("BR" + ((i % dimRows) + 1)));
            }
            for (int i = 1; i <= 200; i++) {
                rows.add(row("UNKNOWN_BR_" + i));
            }

            TransformEngine engine = new TransformEngine(new SnowflakeIdGenerator(11L));
            TransformEngine.PreparedTransformPlan plan = engine.preparePlan(schema, dsl, tgtColMap);

            // Warmup Aviator/H2
            {
                DynamicDataSourceManager warmMgr = mockDsManager(url, 102L, new JdbcSpyMetrics());
                TargetLookupCache warmCache = new TargetLookupCache(warmMgr, ds, dialect, "B2", "targetSql/targetRow");
                TransformEngine.TransformContext warmCtx = new TransformEngine.TransformContext(
                        new SequenceBlockAllocator().newShardSequenceView(), null, null, warmCache, null);
                engine.transformRow(rows.get(0), schema, dsl, tgtColMap, dialect.typeMapper(), warmCtx, plan);
            }

            // 1. Baseline: N+1 Point Query (even with L1 cache: 400 distinct keys = 400 point SQLs x 3ms)
            JdbcSpyMetrics n1Spy = new JdbcSpyMetrics();
            n1Spy.queryDelayMs = rttMs;
            DynamicDataSourceManager n1Mgr = mockDsManager(url, 102L, n1Spy);
            TargetLookupCache n1Cache = new TargetLookupCache(n1Mgr, ds, dialect, "B2", "targetSql/targetRow");
            TransformEngine.TransformContext n1Ctx = new TransformEngine.TransformContext(
                    new SequenceBlockAllocator().newShardSequenceView(), null, null, n1Cache, null);

            long n1StartNs = System.nanoTime();
            for (int i = 0; i < srcRows; i++) {
                TargetRow out = engine.transformRow(rows.get(i), schema, dsl, tgtColMap, dialect.typeMapper(), n1Ctx, plan)
                        .getRowsByTarget().get("t1").get(0);
                if (i < 800) {
                    Assertions.assertEquals("Branch_" + ((i % dimRows) + 1), out.getValues()[0]);
                } else {
                    Assertions.assertNull(out.getValues()[0]);
                }
            }
            long n1ElapsedMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - n1StartNs));
            long n1SqlCount = n1Cache.snapshotDiagnostics().getPointSqlCount();

            // 2. Optimized: Small-Table Full Preload (threshold = 50000)
            JdbcSpyMetrics plSpy = new JdbcSpyMetrics();
            plSpy.queryDelayMs = rttMs;
            DynamicDataSourceManager plMgr = mockDsManager(url, 102L, plSpy);
            TargetLookupCache plCache = new TargetLookupCache(plMgr, ds, dialect, "B2", "targetSql/targetRow");
            TransformEngine.TransformContext plCtx = new TransformEngine.TransformContext(
                    new SequenceBlockAllocator().newShardSequenceView(), null, null, plCache, null);
            LookupBatchPrefetcher prefetcher = LookupBatchPrefetcher.compile(dsl, schema);

            long plStartNs = System.nanoTime();
            prefetcher.preloadSmallTables(plCache, null, Collections.<String>emptySet(), 50_000, new AtomicBoolean(false));
            int sqlsAfterPreload = plSpy.executeQueryCalls.get();
            for (int i = 0; i < srcRows; i++) {
                TargetRow out = engine.transformRow(rows.get(i), schema, dsl, tgtColMap, dialect.typeMapper(), plCtx, plan)
                        .getRowsByTarget().get("t1").get(0);
                if (i < 800) {
                    Assertions.assertEquals("Branch_" + ((i % dimRows) + 1), out.getValues()[0]);
                } else {
                    Assertions.assertNull(out.getValues()[0]);
                }
            }
            long plElapsedMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - plStartNs));
            int lookupSqlsDuringTransform = plSpy.executeQueryCalls.get() - sqlsAfterPreload;

            TargetLookupCache.LookupDiagnosticsSnapshot plSnap = plCache.snapshotDiagnostics();
            double speedup = (double) n1ElapsedMs / (double) plElapsedMs;

            System.out.println(String.format(Locale.ROOT,
                    "[BENCH-2 Small Dim Preload vs N+1 | 1000 rows, 200-row dim, %dms RTT] "
                            + "N+1: %dms (%d SQLs) | Preload+Transform: %dms (preload SQLs=%d, transform lookup SQLs=%d, preloadHits=%d) | "
                            + "Speedup: %.1fx",
                    rttMs, n1ElapsedMs, n1SqlCount, plElapsedMs,
                    sqlsAfterPreload, lookupSqlsDuringTransform, plSnap.getPreloadHits(), speedup));

            Assertions.assertEquals(400L, n1SqlCount);
            Assertions.assertEquals(0, lookupSqlsDuringTransform, "0 lookup SQLs allowed after preload");
            Assertions.assertEquals(1000L, plSnap.getPreloadHits());
            Assertions.assertEquals(0L, plSnap.getBatchSqlCount());
            Assertions.assertEquals(0L, plSnap.getPointSqlCount());
            Assertions.assertTrue(speedup >= 30.0, "Expected >= 30x speedup for small-table preload, got " + speedup + "x");
        }
    }

    @Test
    void benchmark3_DryRun200RowsTargetRowAndSourceSqlUnderSimulated4msRtt() throws Exception {
        final String srcUrl = uniqueH2Url("bench3_dryrun_src");
        final String tgtUrl = uniqueH2Url("bench3_dryrun_tgt");
        final int sampleRows = 200;
        final long rttMs = 4L;
        try (Connection keepSrc = DriverManager.getConnection(srcUrl, "sa", "");
             Connection keepTgt = DriverManager.getConnection(tgtUrl, "sa", "")) {
            try (Statement st = keepSrc.createStatement()) {
                st.execute("CREATE SCHEMA SRC_B3");
                st.execute("CREATE TABLE SRC_B3.OLD_APP (ID BIGINT PRIMARY KEY, CUST_ID VARCHAR(32), DEPT_CODE VARCHAR(32))");
                st.execute("CREATE TABLE SRC_B3.OLD_DEPT (DEPT_CODE VARCHAR(32) PRIMARY KEY, DEPT_NAME VARCHAR(64))");
            }
            try (Statement st = keepTgt.createStatement()) {
                st.execute("CREATE SCHEMA TGT_B3");
                st.execute("CREATE TABLE TGT_B3.RATING_INFO (CUST_ID VARCHAR(32) PRIMARY KEY, RATING VARCHAR(16), TIER VARCHAR(16))");
                st.execute("CREATE TABLE TGT_B3.NEW_APP (ID BIGINT PRIMARY KEY, RATING VARCHAR(16), TIER VARCHAR(16), DEPT_NAME VARCHAR(64))");
            }
            try (PreparedStatement psApp = keepSrc.prepareStatement("INSERT INTO SRC_B3.OLD_APP VALUES (?, ?, ?)");
                 PreparedStatement psDept = keepSrc.prepareStatement("INSERT INTO SRC_B3.OLD_DEPT VALUES (?, ?)");
                 PreparedStatement psRat = keepTgt.prepareStatement("INSERT INTO TGT_B3.RATING_INFO VALUES (?, ?, ?)")) {
                for (int i = 1; i <= sampleRows; i++) {
                    String cid = "CUST_" + i;
                    String dcode = "DEPT_" + i;
                    psApp.setLong(1, i);
                    psApp.setString(2, cid);
                    psApp.setString(3, dcode);
                    psApp.addBatch();

                    psDept.setString(1, dcode);
                    psDept.setString(2, "DeptName_" + i);
                    psDept.addBatch();

                    psRat.setString(1, cid);
                    psRat.setString(2, "AA" + (i % 10));
                    psRat.setString(3, "L" + ((i % 4) + 1));
                    psRat.addBatch();
                }
                psApp.executeBatch();
                psDept.executeBatch();
                psRat.executeBatch();
            }

            MigDatasource srcDs = h2Datasource(201L);
            MigDatasource tgtDs = h2Datasource(202L);
            MigProject project = new MigProject();
            project.setId(99L);
            project.setSourceDsId(201L);
            project.setTargetDsId(202L);
            project.setSourceSchema("SRC_B3");
            project.setTargetSchema("TGT_B3");

            H2Dialect dialect = new H2Dialect();
            DialectRegistry registry = new DialectRegistry(Collections.<DbDialect>singletonList(dialect));

            // Mock MetadataService returning TableMeta in-memory (matching production's cached MetadataService)
            MetadataService metaSvc = Mockito.mock(MetadataService.class);
            TableMeta srcAppMeta = buildTableMeta("SRC_B3", "OLD_APP", Arrays.asList(
                    pkColMeta("ID", CanonicalType.BIGINT),
                    colMeta("CUST_ID", CanonicalType.STRING, 32),
                    colMeta("DEPT_CODE", CanonicalType.STRING, 32)));
            TableMeta srcDeptMeta = buildTableMeta("SRC_B3", "OLD_DEPT", Arrays.asList(
                    pkColMeta("DEPT_CODE", CanonicalType.STRING),
                    colMeta("DEPT_NAME", CanonicalType.STRING, 64)));
            TableMeta tgtRatingMeta = buildTableMeta("TGT_B3", "RATING_INFO", Arrays.asList(
                    pkColMeta("CUST_ID", CanonicalType.STRING),
                    colMeta("RATING", CanonicalType.STRING, 16),
                    colMeta("TIER", CanonicalType.STRING, 16)));
            TableMeta tgtAppMeta = buildTableMeta("TGT_B3", "NEW_APP", Arrays.asList(
                    pkColMeta("ID", CanonicalType.BIGINT),
                    colMeta("RATING", CanonicalType.STRING, 16),
                    colMeta("TIER", CanonicalType.STRING, 16),
                    colMeta("DEPT_NAME", CanonicalType.STRING, 64)));

            Mockito.when(metaSvc.inspectTable(Mockito.eq(201L), Mockito.any(), Mockito.eq("OLD_APP"))).thenReturn(srcAppMeta);
            Mockito.when(metaSvc.inspectTable(Mockito.eq(201L), Mockito.any(), Mockito.eq("OLD_DEPT"))).thenReturn(srcDeptMeta);
            Mockito.when(metaSvc.inspectTable(Mockito.eq(202L), Mockito.any(), Mockito.eq("RATING_INFO"))).thenReturn(tgtRatingMeta);
            Mockito.when(metaSvc.inspectTable(Mockito.eq(202L), Mockito.any(), Mockito.eq("NEW_APP"))).thenReturn(tgtAppMeta);

            JdbcSpyMetrics srcSpy = new JdbcSpyMetrics();
            srcSpy.queryDelayMs = rttMs;
            JdbcSpyMetrics tgtSpy = new JdbcSpyMetrics();
            tgtSpy.queryDelayMs = rttMs;
            DynamicDataSourceManager dsManager = mockDualDsManager(srcDs, srcUrl, tgtDs, tgtUrl, srcSpy, tgtSpy);

            MappingJobDsl dsl = new MappingJobDsl();
            MappingJobDsl.SourceSpec srcSpec = new MappingJobDsl.SourceSpec();
            srcSpec.setMode("SINGLE");
            MappingJobDsl.TableRef base = new MappingJobDsl.TableRef();
            base.setSchema("SRC_B3");
            base.setTable("OLD_APP");
            base.setAlias("t0");
            srcSpec.setBaseTable(base);
            dsl.setSource(srcSpec);

            MappingJobDsl.ContextVarSpec cvRat = new MappingJobDsl.ContextVarSpec();
            cvRat.setName("rat");
            cvRat.setExpr("targetRow(\"SELECT RATING, TIER FROM TGT_B3.RATING_INFO WHERE CUST_ID = ?\", t0.CUST_ID)");
            dsl.setContextVars(Collections.singletonList(cvRat));

            MappingJobDsl.TargetTableSpec tgtSpec = new MappingJobDsl.TargetTableSpec();
            tgtSpec.setTargetId("t1");
            tgtSpec.setSchema("TGT_B3");
            tgtSpec.setTable("NEW_APP");
            tgtSpec.setFieldMappings(Arrays.asList(
                    directField("ID", "t0.ID"),
                    exprField("RATING", "$ctx.rat != nil ? $ctx.rat.RATING : nil"),
                    exprField("TIER", "$ctx.rat != nil ? $ctx.rat.TIER : nil"),
                    exprField("DEPT_NAME", "sourceSql(\"SELECT DEPT_NAME FROM SRC_B3.OLD_DEPT WHERE DEPT_CODE = ?\", t0.DEPT_CODE)")
            ));
            dsl.setTargets(Collections.singletonList(tgtSpec));

            DryRunExecutor dryRunExecutor = new DryRunExecutor(dsManager, registry, metaSvc, new SnowflakeIdGenerator(12L));

            long startNs = System.nanoTime();
            DryRunExecutor.DryRunResult res = dryRunExecutor.execute(
                    project, srcDs, tgtDs, dsl, Collections.<String, Map<String, String>>emptyMap(), sampleRows);
            long elapsedMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs));

            Assertions.assertTrue(res.getErrors().isEmpty(), "DryRun must have 0 errors: " + res.getErrors());
            List<Map<String, Object>> previewRows = res.getTargets().get("t1").getPreviewRows();
            Assertions.assertEquals(sampleRows, previewRows.size(), "All 200 preview rows must be returned");

            // Verify 200/200 preview rows accuracy
            Set<Long> seenIds = new HashSet<Long>();
            for (Map<String, Object> rowMap : previewRows) {
                long id = ((Number) rowMap.get("ID")).longValue();
                seenIds.add(Long.valueOf(id));
                Assertions.assertEquals("AA" + (id % 10), rowMap.get("RATING"));
                Assertions.assertEquals("L" + ((id % 4) + 1), rowMap.get("TIER"));
                Assertions.assertEquals("DeptName_" + id, rowMap.get("DEPT_NAME"));
            }
            Assertions.assertEquals(sampleRows, seenIds.size());

            // Verify lookupDiagnostics contains BOTH TARGET and SOURCE with batchSqlCount == 1, pointSqlCount == 0
            List<TargetLookupCache.LookupDiagnosticsSnapshot> diags = res.getLookupDiagnostics();
            Assertions.assertNotNull(diags);
            Assertions.assertEquals(2, diags.size());

            Map<String, TargetLookupCache.LookupDiagnosticsSnapshot> bySide =
                    new HashMap<String, TargetLookupCache.LookupDiagnosticsSnapshot>();
            for (TargetLookupCache.LookupDiagnosticsSnapshot d : diags) {
                bySide.put(d.getSide(), d);
            }
            Assertions.assertTrue(bySide.containsKey("TARGET"));
            Assertions.assertTrue(bySide.containsKey("SOURCE"));

            for (String side : Arrays.asList("TARGET", "SOURCE")) {
                TargetLookupCache.LookupDiagnosticsSnapshot d = bySide.get(side);
                Assertions.assertEquals(1L, d.getBatchSqlCount(), side + " batchSqlCount must be 1");
                Assertions.assertEquals(0L, d.getPointSqlCount(), side + " pointSqlCount must be 0");
                Assertions.assertEquals(200L, d.getBatchPrefetchedKeys(), side + " batchPrefetchedKeys must be 200");
                Assertions.assertEquals(200L, d.getTotalRequests(), side + " totalRequests must be 200");
                Assertions.assertEquals(200L, d.getCacheHits(), side + " cacheHits must be 200");
                Assertions.assertEquals(0L, d.getErrorCount(), side + " errorCount must be 0");
            }

            // Verify exact 14 fields JSON-serializable matching frontend LookupDiagnosticsItem contract
            ObjectMapper om = new ObjectMapper();
            String json = om.writeValueAsString(diags);
            JsonNode arr = om.readTree(json);
            Assertions.assertTrue(arr.isArray());
            Assertions.assertEquals(2, arr.size());
            for (int i = 0; i < arr.size(); i++) {
                Set<String> actualFields = new HashSet<String>();
                Iterator<String> it = arr.get(i).fieldNames();
                while (it.hasNext()) {
                    actualFields.add(it.next());
                }
                Assertions.assertEquals(EXPECTED_DIAGNOSTICS_FIELDS, actualFields,
                        "LookupDiagnosticsSnapshot JSON must have exact 14 fields");
            }

            long n1EstMs = (long) sampleRows * 2L * rttMs;
            System.out.println(String.format(Locale.ROOT,
                    "[BENCH-3 200-row DryRun (targetRow + sourceSql, %dms RTT)] "
                            + "Elapsed: %dms (vs >=%dms N+1 single-RTT / >=%dms N+1 2-RTT) | "
                            + "TARGET: batch=%d, point=%d, keys=%d | SOURCE: batch=%d, point=%d, keys=%d",
                    rttMs, elapsedMs, n1EstMs, n1EstMs * 2L,
                    bySide.get("TARGET").getBatchSqlCount(), bySide.get("TARGET").getPointSqlCount(), bySide.get("TARGET").getBatchPrefetchedKeys(),
                    bySide.get("SOURCE").getBatchSqlCount(), bySide.get("SOURCE").getPointSqlCount(), bySide.get("SOURCE").getBatchPrefetchedKeys()));

            Assertions.assertTrue(elapsedMs < 500L, "200-row DryRun under 4ms RTT must finish in < 500ms, took " + elapsedMs + "ms");
        }
    }

    // =========================================================================
    // 4. Concurrency, Single-Flight, Deadlock Stress & Cancellation Tests
    // =========================================================================

    @Test
    void testDeadlockStressWithTightHikariPoolSameDsBothLookupSides() throws Exception {
        // 1. Verify BatchOrchestrator's pool-safety formulas via reflection across tight & production pool sizes
        Method safeShardsMethod = BatchOrchestrator.class.getDeclaredMethod("computeLookupSafeParallelShards", int.class, boolean.class);
        safeShardsMethod.setAccessible(true);
        Method maxLookupMethod = BatchOrchestrator.class.getDeclaredMethod("computeMaxConcurrentLookupQueries", int.class, boolean.class, boolean.class);
        maxLookupMethod.setAccessible(true);

        int safeShardsPool8 = ((Integer) safeShardsMethod.invoke(null, 8, true)).intValue();
        int safeShardsPool12 = ((Integer) safeShardsMethod.invoke(null, 12, true)).intValue();
        int maxLkpPool8 = ((Integer) maxLookupMethod.invoke(null, 8, true, true)).intValue();
        int maxLkpPool12 = ((Integer) maxLookupMethod.invoke(null, 12, true, true)).intValue();

        Assertions.assertEquals(1, safeShardsPool8, "poolSize=8, sameDs=true must cap to 1 concurrent shard");
        Assertions.assertEquals(2, safeShardsPool12, "poolSize=12, sameDs=true must cap to 2 concurrent shards");
        Assertions.assertTrue(safeShardsPool8 * 2 + maxLkpPool8 * 2 <= 8,
                "poolSize=8 invariant violated: shards*2 + lookups*2 > 8");
        Assertions.assertTrue(safeShardsPool12 * 2 + maxLkpPool12 * 2 <= 12,
                "poolSize=12 invariant violated: shards*2 + lookups*2 > 12");

        // 2. Real HikariCP deadlock stress test (maximumPoolSize=12, connectionTimeout=3000ms, sameDs=true, 4 shards, 2000 rows, 2ms RTT)
        runHikariDeadlockStress(12, safeShardsPool12, maxLkpPool12, 4, 2000, 2L);

        // 3. Also verify ultra-tight maximumPoolSize=8 (safeShards=1, connectionTimeout=3000ms, sameDs=true, 2 shards, 400 rows, 2ms RTT)
        runHikariDeadlockStress(8, safeShardsPool8, maxLkpPool8, 2, 400, 2L);
    }

    private void runHikariDeadlockStress(int maxPoolSize,
                                         int safeParallelShards,
                                         int maxConcurrentLookupPerSide,
                                         int totalShards,
                                         int totalRows,
                                         long rttMs) throws Exception {
        final String url = uniqueH2Url("hikari_deadlock_" + maxPoolSize);
        HikariConfig cfg = new HikariConfig();
        cfg.setJdbcUrl(url);
        cfg.setUsername("sa");
        cfg.setPassword("");
        cfg.setMaximumPoolSize(maxPoolSize);
        cfg.setMinimumIdle(Math.min(4, maxPoolSize));
        cfg.setConnectionTimeout(3000L);
        cfg.setPoolName("stress-pool-" + maxPoolSize);

        HikariDataSource hikari = new HikariDataSource(cfg);
        ExecutorService shardExec = Executors.newFixedThreadPool(totalShards);
        ExecutorService readerExec = Executors.newFixedThreadPool(totalShards);
        try {
            try (Connection init = hikari.getConnection(); Statement st = init.createStatement()) {
                st.execute("CREATE SCHEMA DL");
                st.execute("CREATE TABLE DL.SRC_ROWS (ID BIGINT PRIMARY KEY, CUST_CODE VARCHAR(32), DEPT_CODE VARCHAR(32))");
                st.execute("CREATE TABLE DL.TGT_LKP (CUST_CODE VARCHAR(32) PRIMARY KEY, CUST_NAME VARCHAR(64), GRADE VARCHAR(16))");
                st.execute("CREATE TABLE DL.SRC_LKP (DEPT_CODE VARCHAR(32) PRIMARY KEY, DEPT_NAME VARCHAR(64))");
                st.execute("CREATE TABLE DL.TGT_OUT (ID BIGINT PRIMARY KEY, CUST_NAME VARCHAR(64), GRADE VARCHAR(16), DEPT_NAME VARCHAR(64))");
            }
            try (Connection init = hikari.getConnection();
                 PreparedStatement psS = init.prepareStatement("INSERT INTO DL.SRC_ROWS VALUES (?, ?, ?)");
                 PreparedStatement psT = init.prepareStatement("INSERT INTO DL.TGT_LKP VALUES (?, ?, ?)");
                 PreparedStatement psD = init.prepareStatement("INSERT INTO DL.SRC_LKP VALUES (?, ?)")) {
                for (int i = 1; i <= totalRows; i++) {
                    String c = "C" + i;
                    String d = "D" + i;
                    psS.setLong(1, i); psS.setString(2, c); psS.setString(3, d); psS.addBatch();
                    psT.setString(1, c); psT.setString(2, "Cust_" + i); psT.setString(3, "G" + (i % 5)); psT.addBatch();
                    psD.setString(1, d); psD.setString(2, "Dept_" + i); psD.addBatch();
                }
                psS.executeBatch();
                psT.executeBatch();
                psD.executeBatch();
            }

            final JdbcSpyMetrics spy = new JdbcSpyMetrics();
            spy.queryDelayMs = rttMs;
            DynamicDataSourceManager dsManager = Mockito.mock(DynamicDataSourceManager.class);
            Mockito.when(dsManager.getConfiguredDynamicMaxPoolSize()).thenReturn(maxPoolSize);
            Mockito.when(dsManager.getConnection(Mockito.any(MigDatasource.class)))
                    .thenAnswer(inv -> wrapConnection(hikari.getConnection(), spy));

            // Same datasource ID for BOTH source and target (sameDs = true)
            MigDatasource sharedDs = h2Datasource(300L);
            H2Dialect dialect = new H2Dialect();
            AtomicBoolean cancelled = new AtomicBoolean(false);
            AtomicBoolean paused = new AtomicBoolean(false);

            TargetLookupCache targetCache = new TargetLookupCache(dsManager, sharedDs, dialect, "DL", "targetSql/targetRow")
                    .configureRuntime(cancelled, null, null, maxConcurrentLookupPerSide, 200_000, 15, 500L);
            TargetLookupCache sourceCache = new TargetLookupCache(dsManager, sharedDs, dialect, "DL", "sourceSql/sourceRow")
                    .configureRuntime(cancelled, null, null, maxConcurrentLookupPerSide, 200_000, 15, 500L);

            MappingJobDsl dsl = new MappingJobDsl();
            MappingJobDsl.ContextVarSpec cv = new MappingJobDsl.ContextVarSpec();
            cv.setName("cust");
            cv.setExpr("targetRow(\"SELECT CUST_NAME, GRADE FROM DL.TGT_LKP WHERE CUST_CODE = ?\", t0.CUST_CODE)");
            dsl.setContextVars(Collections.singletonList(cv));

            MappingJobDsl.TargetTableSpec tgtSpec = new MappingJobDsl.TargetTableSpec();
            tgtSpec.setTargetId("t1");
            tgtSpec.setSchema("DL");
            tgtSpec.setTable("TGT_OUT");
            MappingJobDsl.WriteStrategySpec ws = new MappingJobDsl.WriteStrategySpec();
            ws.setWriteMode("INSERT");
            ws.setBatchSize(500);
            tgtSpec.setWriteStrategy(ws);
            tgtSpec.setFieldMappings(Arrays.asList(
                    directField("ID", "t0.ID"),
                    exprField("CUST_NAME", "$ctx.cust != nil ? $ctx.cust.CUST_NAME : nil"),
                    exprField("GRADE", "$ctx.cust != nil ? $ctx.cust.GRADE : nil"),
                    exprField("DEPT_NAME", "sourceSql(\"SELECT DEPT_NAME FROM DL.SRC_LKP WHERE DEPT_CODE = ?\", t0.DEPT_CODE)")
            ));
            dsl.setTargets(Collections.singletonList(tgtSpec));

            List<ColumnMeta> tgtMetas = Arrays.asList(
                    pkColMeta("ID", CanonicalType.BIGINT),
                    colMeta("CUST_NAME", CanonicalType.STRING, 64),
                    colMeta("GRADE", CanonicalType.STRING, 16),
                    colMeta("DEPT_NAME", CanonicalType.STRING, 64));
            Map<String, List<ColumnMeta>> tgtColMap = Collections.singletonMap("t1", tgtMetas);

            SourceSqlBuilder.CompiledSourceSql compiledSrc = new SourceSqlBuilder.CompiledSourceSql(
                    "SELECT t0.\"ID\" AS \"t0.ID\", t0.\"CUST_CODE\" AS \"t0.CUST_CODE\", t0.\"DEPT_CODE\" AS \"t0.DEPT_CODE\" "
                            + "FROM \"DL\".\"SRC_ROWS\" t0",
                    Arrays.asList("t0.ID", "t0.CUST_CODE", "t0.DEPT_CODE"),
                    Arrays.asList(
                            pkColMeta("ID", CanonicalType.BIGINT),
                            colMeta("CUST_CODE", CanonicalType.STRING, 32),
                            colMeta("DEPT_CODE", CanonicalType.STRING, 32)),
                    Collections.singletonList("t0.ID"));

            // Disable preload so all shards actively pull HikariCP lookup connections concurrently!
            LookupBatchPrefetcher sharedPrefetcher = LookupBatchPrefetcher.compile(dsl, compiledSrc.getColumnAliases());
            TransformEngine engine = new TransformEngine(new SnowflakeIdGenerator(20L));
            SequenceBlockAllocator seqAlloc = new SequenceBlockAllocator();
            Semaphore shardPermits = new Semaphore(safeParallelShards, true);
            int rowsPerShard = totalRows / totalShards;

            long startNs = System.nanoTime();
            List<Future<ShardPipelineWorker.ShardMetrics>> futures = new ArrayList<Future<ShardPipelineWorker.ShardMetrics>>(totalShards);
            for (int s = 0; s < totalShards; s++) {
                final int shardIdx = s;
                final long lo = (long) s * rowsPerShard + 1L;
                final long hi = (s == totalShards - 1) ? totalRows : (long) (s + 1) * rowsPerShard;
                futures.add(shardExec.submit(() -> {
                    shardPermits.acquire();
                    try (Connection sConn = hikari.getConnection();
                         Connection tConn = hikari.getConnection()) {
                        ShardSpec spec = new ShardSpec();
                        spec.setShardIndex(shardIdx);
                        spec.setStrategy("PK_RANGE");
                        spec.setSplitTableAlias("t0");
                        spec.setSplitColumn("ID");
                        spec.setLowerBound(String.valueOf(lo));
                        spec.setUpperBound(String.valueOf(hi));
                        spec.setIncludeUpper(true);

                        TransformEngine.TransformContext tCtx = new TransformEngine.TransformContext(
                                seqAlloc.newShardSequenceView(), null, null, targetCache, sourceCache);
                        ShardPipelineWorker.PipelineOptions opts = new ShardPipelineWorker.PipelineOptions();
                        opts.setLookupPrefetcher(sharedPrefetcher);
                        opts.setLookupBatchSize(300);

                        return new ShardPipelineWorker().runShard(
                                sConn, tConn, dialect, dialect, compiledSrc, spec, dsl,
                                "DL", tgtColMap, engine, tCtx, newNoOpDirtySink(tgtColMap),
                                readerExec, cancelled, paused, 500, 4, null, null, null, opts);
                    } finally {
                        shardPermits.release();
                    }
                }));
            }

            long totalWritten = 0L;
            long totalDirty = 0L;
            for (Future<ShardPipelineWorker.ShardMetrics> f : futures) {
                ShardPipelineWorker.ShardMetrics sm = f.get(15, TimeUnit.SECONDS);
                totalWritten += sm.writeRows.get();
                totalDirty += sm.dirtyRows.get();
            }
            long elapsedMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs));

            Assertions.assertEquals(totalRows, totalWritten, "All rows must be written");
            Assertions.assertEquals(0L, totalDirty, "0 dirty rows expected");

            // Verify every single row written accurately in DB
            try (Connection check = hikari.getConnection();
                 Statement st = check.createStatement();
                 ResultSet rs = st.executeQuery(
                         "SELECT COUNT(*) FROM DL.TGT_OUT "
                                 + "WHERE CUST_NAME = CONCAT('Cust_', CAST(ID AS VARCHAR)) "
                                 + "AND DEPT_NAME = CONCAT('Dept_', CAST(ID AS VARCHAR)) "
                                 + "AND GRADE = CONCAT('G', CAST(MOD(ID, 5) AS VARCHAR))")) {
                Assertions.assertTrue(rs.next());
                Assertions.assertEquals(totalRows, rs.getInt(1), "Every row must have exact targetRow + sourceSql values");
            }

            TargetLookupCache.LookupDiagnosticsSnapshot tSnap = targetCache.snapshotDiagnostics();
            TargetLookupCache.LookupDiagnosticsSnapshot sSnap = sourceCache.snapshotDiagnostics();
            Assertions.assertEquals(0L, tSnap.getPointSqlCount(), "0 point SQLs on target lookup");
            Assertions.assertEquals(0L, sSnap.getPointSqlCount(), "0 point SQLs on source lookup");
            Assertions.assertEquals(0L, tSnap.getErrorCount());
            Assertions.assertEquals(0L, sSnap.getErrorCount());

            System.out.println(String.format(Locale.ROOT,
                    "[DEADLOCK STRESS pool=%d, sameDs=true, parallelShards=%d/%d, maxLkpPerSide=%d, rows=%d, %dms RTT] "
                            + "PASSED in %dms | written=%d/%d | targetBatchSQLs=%d | sourceBatchSQLs=%d | errors=0",
                    maxPoolSize, safeParallelShards, totalShards, maxConcurrentLookupPerSide, totalRows, rttMs,
                    elapsedMs, totalWritten, totalRows, tSnap.getBatchSqlCount(), sSnap.getBatchSqlCount()));
        } finally {
            shardExec.shutdownNow();
            readerExec.shutdownNow();
            hikari.close();
        }
    }

    @Test
    void testSingleFlightDeduplicationUnderConcurrentColdKeyStorm() throws Exception {
        final String url = uniqueH2Url("single_flight_12");
        try (Connection keep = DriverManager.getConnection(url, "sa", "")) {
            try (Statement st = keep.createStatement()) {
                st.execute("CREATE SCHEMA SF");
                st.execute("CREATE TABLE SF.ORG (ID INT PRIMARY KEY, ORG_NAME VARCHAR(64))");
                st.execute("CREATE TABLE SF.EMP (CODE VARCHAR(32) PRIMARY KEY, ORG_ID INT, FULL_NAME VARCHAR(64))");
                st.execute("INSERT INTO SF.ORG VALUES (7, 'CorePlatform')");
                st.execute("INSERT INTO SF.EMP VALUES ('HOT_KEY_1', 7, 'Alice Zhang')");
            }

            final JdbcSpyMetrics spy = new JdbcSpyMetrics();
            spy.queryDelayMs = 60L; // 60ms simulated DB latency on cold query
            MigDatasource ds = h2Datasource(401L);
            DynamicDataSourceManager dsManager = mockDsManager(url, 401L, spy);
            H2Dialect dialect = new H2Dialect();

            TargetLookupCache cache = new TargetLookupCache(dsManager, ds, dialect, "SF", "targetSql/targetRow");
            final String complexSql = "SELECT e.FULL_NAME, o.ORG_NAME FROM SF.EMP e JOIN SF.ORG o ON e.ORG_ID = o.ID WHERE e.CODE = ?";

            final int threads = 12;
            ExecutorService pool = Executors.newFixedThreadPool(threads);
            try {
                final CyclicBarrier startBarrier = new CyclicBarrier(threads);
                List<Future<Map<String, Object>>> futures = new ArrayList<Future<Map<String, Object>>>(threads);
                for (int i = 0; i < threads; i++) {
                    futures.add(pool.submit(new Callable<Map<String, Object>>() {
                        @Override
                        public Map<String, Object> call() throws Exception {
                            startBarrier.await(5, TimeUnit.SECONDS);
                            return cache.queryRow(complexSql, new Object[]{"HOT_KEY_1"});
                        }
                    }));
                }

                Map<String, Object> firstRow = null;
                for (Future<Map<String, Object>> f : futures) {
                    Map<String, Object> r = f.get(10, TimeUnit.SECONDS);
                    Assertions.assertNotNull(r);
                    Assertions.assertEquals("Alice Zhang", r.get("FULL_NAME"));
                    Assertions.assertEquals("CorePlatform", r.get("ORG_NAME"));
                    if (firstRow == null) {
                        firstRow = r;
                    } else {
                        Assertions.assertSame(firstRow, r, "All 12 threads must receive the identical cached row instance");
                    }
                }

                Assertions.assertEquals(1, spy.executeQueryCalls.get(), "Underlying DB query must execute EXACTLY 1 time");
                TargetLookupCache.LookupDiagnosticsSnapshot snap = cache.snapshotDiagnostics();
                Assertions.assertEquals(1L, snap.getPointSqlCount());
                Assertions.assertEquals(12L, snap.getTotalRequests());
                Assertions.assertEquals(11L, snap.getCacheHits());
            } finally {
                pool.shutdownNow();
            }
        }
    }

    @Test
    void testCancellationCancelsActiveStatementAndExitsPromptly() throws Exception {
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        final Set<Statement> activeStatements = Collections.newSetFromMap(new ConcurrentHashMap<Statement, Boolean>());
        final CountDownLatch queryStarted = new CountDownLatch(1);
        final CountDownLatch cancelSignalled = new CountDownLatch(1);
        final AtomicBoolean stmtCancelInvoked = new AtomicBoolean(false);
        final AtomicInteger connOpenCount = new AtomicInteger(0);

        // Dynamic Proxy PreparedStatement that blocks inside executeQuery() until cancel() is invoked
        final PreparedStatement blockingPs = (PreparedStatement) Proxy.newProxyInstance(
                PreparedStatement.class.getClassLoader(),
                new Class<?>[]{PreparedStatement.class},
                new InvocationHandler() {
                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
                        String name = method.getName();
                        if ("executeQuery".equals(name)) {
                            queryStarted.countDown();
                            boolean released = cancelSignalled.await(10, TimeUnit.SECONDS);
                            if (released) {
                                throw new SQLException("Query cancelled by user", "57014");
                            }
                            throw new SQLException("Timed out waiting for cancellation");
                        }
                        if ("cancel".equals(name)) {
                            stmtCancelInvoked.set(true);
                            cancelSignalled.countDown();
                            return null;
                        }
                        if ("close".equals(name) || "setQueryTimeout".equals(name)
                                || "setMaxRows".equals(name) || "setFetchSize".equals(name)
                                || name.startsWith("set")) {
                            return null;
                        }
                        if ("isClosed".equals(name)) {
                            return Boolean.FALSE;
                        }
                        if ("equals".equals(name)) {
                            return proxy == args[0];
                        }
                        if ("hashCode".equals(name)) {
                            return System.identityHashCode(proxy);
                        }
                        if ("toString".equals(name)) {
                            return "BlockingCancelProxyPreparedStatement";
                        }
                        return defaultReturnValue(method.getReturnType());
                    }
                });

        final Connection mockConn = (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[]{Connection.class},
                new InvocationHandler() {
                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
                        String name = method.getName();
                        if ("prepareStatement".equals(name)) {
                            return blockingPs;
                        }
                        if ("close".equals(name)) {
                            return null;
                        }
                        if ("getSchema".equals(name)) {
                            return "SC_CANCEL";
                        }
                        return defaultReturnValue(method.getReturnType());
                    }
                });

        DynamicDataSourceManager dsManager = Mockito.mock(DynamicDataSourceManager.class);
        Mockito.when(dsManager.getConnection(Mockito.any(MigDatasource.class))).thenAnswer(inv -> {
            connOpenCount.incrementAndGet();
            return mockConn;
        });

        MigDatasource ds = h2Datasource(501L);
        TargetLookupCache cache = new TargetLookupCache(dsManager, ds, new H2Dialect(), "SC_CANCEL", "targetSql/targetRow")
                .configureRuntime(cancelled, activeStatements::add, activeStatements::remove, 4, 1000, 15, 500L);

        ExecutorService exec = Executors.newSingleThreadExecutor();
        try {
            Future<Map<String, Object>> fut = exec.submit(() ->
                    cache.queryRow("SELECT NAME FROM SC_CANCEL.SLOW_TBL WHERE ID = ?", new Object[]{1L}));

            Assertions.assertTrue(queryStarted.await(3, TimeUnit.SECONDS), "Lookup must reach executeQuery()");
            Assertions.assertFalse(activeStatements.isEmpty(), "Active PreparedStatement must be registered");

            long cancelStartNs = System.nanoTime();
            cancelled.set(true);
            for (Statement st : activeStatements) {
                st.cancel();
            }

            Map<String, Object> result = fut.get(2, TimeUnit.SECONDS);
            long exitMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - cancelStartNs);

            Assertions.assertNull(result, "Cancelled lookup must return null cleanly");
            Assertions.assertTrue(stmtCancelInvoked.get(), "PreparedStatement.cancel() must be invoked");
            Assertions.assertTrue(exitMs < 1000L, "Cancelled lookup must exit promptly, took " + exitMs + "ms");
            Assertions.assertTrue(activeStatements.isEmpty(), "Statement must be unregistered in finally");
            Assertions.assertEquals(0L, cache.snapshotDiagnostics().getErrorCount(), "Cancellation must not count as SQL error");

            // Subsequent lookup after cancellation must exit immediately without opening any connection
            int opensBefore = connOpenCount.get();
            Assertions.assertNull(cache.queryRow("SELECT NAME FROM SC_CANCEL.SLOW_TBL WHERE ID = ?", new Object[]{2L}));
            Assertions.assertEquals(opensBefore, connOpenCount.get(), "No new DB connection should open once cancelled=true");
        } finally {
            exec.shutdownNow();
        }
    }

    @Test
    void testSmoothProgressAndFirstFlushUnder1000Rows() throws Exception {
        final String url = uniqueH2Url("smooth_progress_1500");
        final int totalRows = 1500;
        try (Connection keep = DriverManager.getConnection(url, "sa", "")) {
            try (Statement st = keep.createStatement()) {
                st.execute("CREATE SCHEMA SP");
                st.execute("CREATE TABLE SP.SRC_ITEMS (ID BIGINT PRIMARY KEY, CODE VARCHAR(32))");
                st.execute("CREATE TABLE SP.DIM_MAP (CODE VARCHAR(32) PRIMARY KEY, LABEL VARCHAR(64))");
                st.execute("CREATE TABLE SP.TGT_ITEMS (ID BIGINT PRIMARY KEY, LABEL VARCHAR(64))");
            }
            try (PreparedStatement psS = keep.prepareStatement("INSERT INTO SP.SRC_ITEMS VALUES (?, ?)");
                 PreparedStatement psD = keep.prepareStatement("INSERT INTO SP.DIM_MAP VALUES (?, ?)")) {
                for (int i = 1; i <= totalRows; i++) {
                    String code = "ITEM_" + i;
                    psS.setLong(1, i);
                    psS.setString(2, code);
                    psS.addBatch();
                    psD.setString(1, code);
                    psD.setString(2, "Label_" + i);
                    psD.addBatch();
                }
                psS.executeBatch();
                psD.executeBatch();
            }

            H2Dialect baseDialect = new H2Dialect();
            final CopyOnWriteArrayList<Integer> flushBatchSizes = new CopyOnWriteArrayList<Integer>();
            DbDialect trackingDialect = wrapDialectRecordingFlushSizes(baseDialect, flushBatchSizes);

            MigDatasource ds = h2Datasource(601L);
            DynamicDataSourceManager dsManager = mockDsManager(url, 601L, null);
            TargetLookupCache targetCache = new TargetLookupCache(dsManager, ds, baseDialect, "SP", "targetSql/targetRow");

            // batchSize = 5000 (much larger than 1500), yet lookup-enabled first flush MUST trigger at <= 1000 rows!
            MappingJobDsl dsl = new MappingJobDsl();
            MappingJobDsl.ContextVarSpec cv = new MappingJobDsl.ContextVarSpec();
            cv.setName("m");
            cv.setExpr("targetRow(\"SELECT LABEL FROM SP.DIM_MAP WHERE CODE = ?\", t0.CODE)");
            dsl.setContextVars(Collections.singletonList(cv));

            MappingJobDsl.TargetTableSpec tgtSpec = new MappingJobDsl.TargetTableSpec();
            tgtSpec.setTargetId("t1");
            tgtSpec.setSchema("SP");
            tgtSpec.setTable("TGT_ITEMS");
            MappingJobDsl.WriteStrategySpec ws = new MappingJobDsl.WriteStrategySpec();
            ws.setWriteMode("INSERT");
            ws.setBatchSize(5000);
            tgtSpec.setWriteStrategy(ws);
            tgtSpec.setFieldMappings(Arrays.asList(
                    directField("ID", "t0.ID"),
                    exprField("LABEL", "$ctx.m != nil ? $ctx.m.LABEL : nil")
            ));
            dsl.setTargets(Collections.singletonList(tgtSpec));

            List<ColumnMeta> tgtMetas = Arrays.asList(
                    pkColMeta("ID", CanonicalType.BIGINT),
                    colMeta("LABEL", CanonicalType.STRING, 64));
            Map<String, List<ColumnMeta>> tgtColMap = Collections.singletonMap("t1", tgtMetas);

            SourceSqlBuilder.CompiledSourceSql compiledSrc = new SourceSqlBuilder.CompiledSourceSql(
                    "SELECT t0.\"ID\" AS \"t0.ID\", t0.\"CODE\" AS \"t0.CODE\" FROM \"SP\".\"SRC_ITEMS\" t0",
                    Arrays.asList("t0.ID", "t0.CODE"),
                    Arrays.asList(pkColMeta("ID", CanonicalType.BIGINT), colMeta("CODE", CanonicalType.STRING, 32)),
                    Collections.singletonList("t0.ID"));

            final AtomicLong liveBatchRead = new AtomicLong(0L);
            final AtomicLong liveBatchWrite = new AtomicLong(0L);
            final AtomicLong liveBatchDirty = new AtomicLong(0L);
            final CopyOnWriteArrayList<Long> observedLiveReads = new CopyOnWriteArrayList<Long>();
            final CopyOnWriteArrayList<Long> observedReadDeltas = new CopyOnWriteArrayList<Long>();

            DirtyRecordSink progressSpySink = new DirtyRecordSink(
                    1L, "B_SP", 1L, 1L, 1000, 1.0,
                    null, null, new ObjectMapper(), tgtColMap,
                    new AtomicInteger(0), new AtomicLong(0L)) {
                @Override
                public void recordReadBatch(long delta) {
                    super.recordReadBatch(delta);
                    observedReadDeltas.add(Long.valueOf(delta));
                    observedLiveReads.add(Long.valueOf(liveBatchRead.get()));
                }

                @Override
                public void flush() {
                    // no-op for in-memory test
                }
            };

            LookupBatchPrefetcher prefetcher = LookupBatchPrefetcher.compile(dsl, compiledSrc.getColumnAliases());
            ShardPipelineWorker.PipelineOptions opts = new ShardPipelineWorker.PipelineOptions();
            opts.setCommitBatchCount(1);
            opts.setLookupPrefetcher(prefetcher);
            opts.setLookupBatchSize(300);

            TransformEngine engine = new TransformEngine(new SnowflakeIdGenerator(30L));
            TransformEngine.TransformContext tCtx = new TransformEngine.TransformContext(
                    new SequenceBlockAllocator().newShardSequenceView(), null, null, targetCache, null);

            ExecutorService readerExec = Executors.newSingleThreadExecutor();
            try (Connection srcConn = DriverManager.getConnection(url, "sa", "");
                 Connection tgtConn = DriverManager.getConnection(url, "sa", "")) {
                ShardPipelineWorker.ShardMetrics sm = new ShardPipelineWorker().runShard(
                        srcConn, tgtConn, baseDialect, trackingDialect, compiledSrc, singleStreamShard(), dsl,
                        "SP", tgtColMap, engine, tCtx, progressSpySink,
                        readerExec, new AtomicBoolean(false), new AtomicBoolean(false), 500, 4,
                        liveBatchRead, liveBatchWrite, liveBatchDirty, opts);

                Assertions.assertEquals(totalRows, sm.readRows.get());
                Assertions.assertEquals(totalRows, sm.writeRows.get());
                Assertions.assertEquals(0L, sm.dirtyRows.get());
            } finally {
                readerExec.shutdownNow();
            }

            // 1. Verify liveBatchRead advanced mid-chunk (every 50 rows inside 500-row chunks -> e.g. 50, 100, 150, ... < 500)
            int midChunkTicksUnder500 = 0;
            for (Long r : observedLiveReads) {
                if (r.longValue() > 0L && r.longValue() < 500L) {
                    midChunkTicksUnder500++;
                }
            }
            Assertions.assertTrue(midChunkTicksUnder500 >= 8,
                    "liveBatchRead must advance mid-chunk (expected >= 8 ticks under 500 rows, got " + midChunkTicksUnder500
                            + ", observed=" + observedLiveReads + ")");
            Assertions.assertTrue(observedReadDeltas.contains(50L),
                    "Expected 50-row incremental liveBatchRead ticks, got deltas=" + observedReadDeltas);
            Assertions.assertEquals(totalRows, liveBatchRead.get());
            Assertions.assertEquals(totalRows, liveBatchWrite.get());

            // 2. Verify first write flush happened at <= 1000 rows (specifically [1000, 500] despite batchSize=5000!)
            Assertions.assertEquals(Arrays.asList(1000, 500), flushBatchSizes,
                    "First flush must be capped at 1000 rows for lookup-enabled DSL even when batchSize=5000");

            // 3. Verify DB accuracy and zero point SQLs
            try (Statement st = keep.createStatement();
                 ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM SP.TGT_ITEMS WHERE LABEL = CONCAT('Label_', CAST(ID AS VARCHAR))")) {
                Assertions.assertTrue(rs.next());
                Assertions.assertEquals(totalRows, rs.getInt(1));
            }
            Assertions.assertEquals(0L, targetCache.snapshotDiagnostics().getPointSqlCount());
        }
    }

    // =========================================================================
    // 5. Audit Regression Tests (Locking Down All #11/#14 Fixes Permanently)
    // =========================================================================

    @Test
    void testAudit1_SiblingKeyUnionNoNegativeCachePoisoningAndNoVarcharContamination() throws Exception {
        final String url = uniqueH2Url("audit1_sibling_union");
        try (Connection keep = DriverManager.getConnection(url, "sa", "")) {
            try (Statement st = keep.createStatement()) {
                st.execute("CREATE SCHEMA A1");
                st.execute("CREATE TABLE A1.NUM_TBL (ID BIGINT PRIMARY KEY, VAL VARCHAR(64))");
                st.execute("CREATE TABLE A1.CHAR_TBL (CODE CHAR(4) PRIMARY KEY, VAL VARCHAR(64))");
                st.execute("CREATE TABLE A1.STR_TBL (CODE VARCHAR(32) PRIMARY KEY, VAL VARCHAR(64))");
                st.execute("INSERT INTO A1.NUM_TBL VALUES (1, 'NumOne')");
                st.execute("INSERT INTO A1.CHAR_TBL VALUES ('AB  ', 'CharAB')");
                st.execute("INSERT INTO A1.STR_TBL VALUES ('01', 'StrZeroOne'), ('VIP', 'VipRow')");
            }

            H2Dialect dialect = new H2Dialect();
            DynamicDataSourceManager dsMgr = mockDsManager(url, 701L, null);
            MigDatasource h2Ds = h2Datasource(701L);

            java.util.function.BiFunction<String, String, ColumnMeta> resolver = (tbl, col) -> {
                String t = tbl.toUpperCase(Locale.ROOT);
                String c = col.toUpperCase(Locale.ROOT);
                if (t.endsWith("NUM_TBL") && "ID".equals(c)) {
                    return colMeta("ID", CanonicalType.BIGINT, 19);
                }
                if ((t.endsWith("CHAR_TBL") || t.endsWith("STR_TBL")) && "CODE".equals(c)) {
                    return colMeta("CODE", CanonicalType.STRING, 32);
                }
                return null;
            };

            TargetLookupCache cache = new TargetLookupCache(dsMgr, h2Ds, dialect, "A1", "targetSql/targetRow")
                    .setColumnMetaResolver(resolver);

            // 1a. Numeric BIGINT col: "1", "01", " 1", and 1L in the SAME batch chunk -> all 4 hit (0 false NULLs!)
            String numSql = "SELECT VAL FROM A1.NUM_TBL WHERE ID = ?";
            TargetLookupCache.BatchQuerySpec numSpec = new TargetLookupCache.BatchQuerySpec(
                    numSql, "A1", "NUM_TBL", "A1.NUM_TBL", "ID", "ID",
                    Collections.singletonList("VAL"), Collections.singletonList("VAL"),
                    Collections.<TargetLookupCache.ConstCondition>emptyList(), new Object[]{null}, 0,
                    null, null, "ASC");
            cache.prefetchSimpleQueryBatch(numSpec, Arrays.<Object>asList("1", "01", " 1", Long.valueOf(1L)), 300);
            Assertions.assertEquals("NumOne", cache.queryScalar(numSql, new Object[]{"1"}));
            Assertions.assertEquals("NumOne", cache.queryScalar(numSql, new Object[]{"01"}));
            Assertions.assertEquals("NumOne", cache.queryScalar(numSql, new Object[]{" 1"}));
            Assertions.assertEquals("NumOne", cache.queryScalar(numSql, new Object[]{Long.valueOf(1L)}));

            // 1b. CHAR(4) col: "AB  " and "AB" in the SAME batch chunk -> BOTH hit!
            String charSql = "SELECT VAL FROM A1.CHAR_TBL WHERE CODE = ?";
            TargetLookupCache.BatchQuerySpec charSpec = new TargetLookupCache.BatchQuerySpec(
                    charSql, "A1", "CHAR_TBL", "A1.CHAR_TBL", "CODE", "CODE",
                    Collections.singletonList("VAL"), Collections.singletonList("VAL"),
                    Collections.<TargetLookupCache.ConstCondition>emptyList(), new Object[]{null}, 0,
                    null, null, "ASC");
            cache.prefetchSimpleQueryBatch(charSpec, Arrays.<Object>asList("AB  ", "AB"), 300);
            Assertions.assertEquals("CharAB", cache.queryScalar(charSql, new Object[]{"AB  "}));
            Assertions.assertEquals("CharAB", cache.queryScalar(charSql, new Object[]{"AB"}));

            // 1c. VARCHAR col: "01" and "001" in the SAME batch chunk -> "01" hits, "001" MUST be NULL (no cross-key contamination!)
            String strSql = "SELECT VAL FROM A1.STR_TBL WHERE CODE = ?";
            TargetLookupCache.BatchQuerySpec strSpec = new TargetLookupCache.BatchQuerySpec(
                    strSql, "A1", "STR_TBL", "A1.STR_TBL", "CODE", "CODE",
                    Collections.singletonList("VAL"), Collections.singletonList("VAL"),
                    Collections.<TargetLookupCache.ConstCondition>emptyList(), new Object[]{null}, 0,
                    null, null, "ASC");
            cache.prefetchSimpleQueryBatch(strSpec, Arrays.<Object>asList("01", "001"), 300);
            Assertions.assertEquals("StrZeroOne", cache.queryScalar(strSql, new Object[]{"01"}));
            Assertions.assertNull(cache.queryScalar(strSql, new Object[]{"001"}),
                    "VARCHAR key '001' must NEVER be contaminated by row '01'");
            Assertions.assertEquals(0L, cache.snapshotDiagnostics().getPointSqlCount());

            // 1d. MySQL CI VARCHAR col: "VIP" and "vip" in the SAME batch chunk -> BOTH hit!
            MigDatasource mysqlDs = new MigDatasource();
            mysqlDs.setId(702L);
            mysqlDs.setDbType("MYSQL");
            TargetLookupCache mysqlCache = new TargetLookupCache(dsMgr, mysqlDs, dialect, "A1", "targetSql/targetRow")
                    .setColumnMetaResolver(resolver);
            mysqlCache.prefetchSimpleQueryBatch(strSpec, Arrays.<Object>asList("VIP", "vip"), 300);
            Assertions.assertEquals("VipRow", mysqlCache.queryScalar(strSql, new Object[]{"VIP"}));
            Assertions.assertEquals("VipRow", mysqlCache.queryScalar(strSql, new Object[]{"vip"}));
            Assertions.assertEquals(0L, mysqlCache.snapshotDiagnostics().getPointSqlCount());
        }
    }

    @Test
    void testAudit2_TemporalKeysInBatchPreloadAndDbLookupPreserveTimeOfDay() throws Exception {
        final String url = uniqueH2Url("audit2_temporal");
        try (Connection keep = DriverManager.getConnection(url, "sa", "")) {
            try (Statement st = keep.createStatement()) {
                st.execute("CREATE SCHEMA A2");
                st.execute("CREATE TABLE A2.EVENTS ("
                        + "EVT_CODE VARCHAR(16) PRIMARY KEY, "
                        + "EVT_DATE DATE, "
                        + "EVT_TS TIMESTAMP, "
                        + "LABEL VARCHAR(64))");
                st.execute("INSERT INTO A2.EVENTS VALUES ('E1', DATE '2026-03-15', TIMESTAMP '2026-03-15 14:30:45', 'AfternoonEvt')");
                st.execute("INSERT INTO A2.EVENTS VALUES ('E2', DATE '2026-03-16', TIMESTAMP '2026-03-16 00:00:00', 'MidnightEvt')");
            }

            H2Dialect dialect = new H2Dialect();
            MigDatasource ds = h2Datasource(710L);
            DynamicDataSourceManager dsMgr = mockDsManager(url, 710L, null);
            java.util.function.BiFunction<String, String, ColumnMeta> resolver = (tbl, col) -> {
                String c = col.toUpperCase(Locale.ROOT);
                if ("EVT_DATE".equals(c)) return colMeta("EVT_DATE", CanonicalType.DATE, 10);
                if ("EVT_TS".equals(c)) return colMeta("EVT_TS", CanonicalType.TIMESTAMP, 26);
                return null;
            };

            String dateSql = "SELECT LABEL, EVT_TS FROM A2.EVENTS WHERE EVT_DATE = ?";
            String tsSql = "SELECT LABEL, EVT_TS FROM A2.EVENTS WHERE EVT_TS = ?";

            // 2a. Batch IN prefetch with java.sql.Date, LocalDate, Timestamp, LocalDateTime
            TargetLookupCache batchCache = new TargetLookupCache(dsMgr, ds, dialect, "A2", "targetSql/targetRow")
                    .setColumnMetaResolver(resolver);
            TargetLookupCache.BatchQuerySpec dateSpec = new TargetLookupCache.BatchQuerySpec(
                    dateSql, "A2", "EVENTS", "A2.EVENTS", "EVT_DATE", "EVT_DATE",
                    Arrays.asList("LABEL", "EVT_TS"), Arrays.asList("LABEL", "EVT_TS"),
                    Collections.<TargetLookupCache.ConstCondition>emptyList(), new Object[]{null}, 0,
                    null, null, "ASC");
            TargetLookupCache.BatchQuerySpec tsSpec = new TargetLookupCache.BatchQuerySpec(
                    tsSql, "A2", "EVENTS", "A2.EVENTS", "EVT_TS", "EVT_TS",
                    Arrays.asList("LABEL", "EVT_TS"), Arrays.asList("LABEL", "EVT_TS"),
                    Collections.<TargetLookupCache.ConstCondition>emptyList(), new Object[]{null}, 0,
                    null, null, "ASC");

            LocalDate ld15 = LocalDate.of(2026, 3, 15);
            Date sqlD15 = Date.valueOf("2026-03-15");
            Timestamp ts15Mid = Timestamp.valueOf("2026-03-15 00:00:00");
            batchCache.prefetchSimpleQueryBatch(dateSpec, Arrays.<Object>asList(ld15, sqlD15, ts15Mid), 300);
            Assertions.assertEquals("AfternoonEvt", batchCache.queryRow(dateSql, new Object[]{ld15}).get("LABEL"));
            Assertions.assertEquals("AfternoonEvt", batchCache.queryRow(dateSql, new Object[]{sqlD15}).get("LABEL"));
            Assertions.assertEquals("AfternoonEvt", batchCache.queryRow(dateSql, new Object[]{ts15Mid}).get("LABEL"));

            LocalDateTime ldt15 = LocalDateTime.of(2026, 3, 15, 14, 30, 45);
            Timestamp ts15Exact = Timestamp.valueOf("2026-03-15 14:30:45");
            LocalDate ld16 = LocalDate.of(2026, 3, 16);
            Timestamp ts16Mid = Timestamp.valueOf("2026-03-16 00:00:00");
            batchCache.prefetchSimpleQueryBatch(tsSpec, Arrays.<Object>asList(ldt15, ts15Exact, ts15Mid, ld16, ts16Mid), 300);

            Map<String, Object> exactRow = batchCache.queryRow(tsSql, new Object[]{ldt15});
            Assertions.assertNotNull(exactRow);
            Assertions.assertEquals("AfternoonEvt", exactRow.get("LABEL"));
            Assertions.assertEquals(ts15Exact, exactRow.get("EVT_TS"), "TIMESTAMP time-of-day must be preserved");
            Assertions.assertEquals("AfternoonEvt", batchCache.queryRow(tsSql, new Object[]{ts15Exact}).get("LABEL"));
            Assertions.assertNull(batchCache.queryRow(tsSql, new Object[]{ts15Mid}),
                    "Midnight timestamp must NOT wrongly match 14:30:45 TIMESTAMP row");
            Assertions.assertEquals("MidnightEvt", batchCache.queryRow(tsSql, new Object[]{ld16}).get("LABEL"));
            Assertions.assertEquals("MidnightEvt", batchCache.queryRow(tsSql, new Object[]{ts16Mid}).get("LABEL"));

            // 2b. dbLookup batch IN + point lookup returning & matching TIMESTAMP (verifies rsmd.getColumnType(1))
            batchCache.prefetchDbLookupBatch("A2.EVENTS", "EVT_TS", "LABEL", Arrays.<Object>asList(ldt15, ts16Mid), 300);
            Assertions.assertEquals("AfternoonEvt", batchCache.lookup("A2.EVENTS", "EVT_TS", ldt15, "LABEL"));
            Assertions.assertEquals("MidnightEvt", batchCache.lookup("A2.EVENTS", "EVT_TS", ts16Mid, "LABEL"));
            Assertions.assertEquals(0L, batchCache.snapshotDiagnostics().getPointSqlCount());

            TargetLookupCache dbPointCache = new TargetLookupCache(dsMgr, ds, dialect, "A2", "targetSql/targetRow")
                    .setColumnMetaResolver(resolver);
            Object returnedTs = dbPointCache.lookup("A2.EVENTS", "EVT_CODE", "E1", "EVT_TS");
            Assertions.assertTrue(returnedTs instanceof Timestamp, "dbLookup on TIMESTAMP must return java.sql.Timestamp");
            Assertions.assertEquals(ts15Exact, returnedTs, "dbLookup must preserve exact time-of-day on TIMESTAMP");

            // 2c. Preload with temporal keys (DATE + TIMESTAMP)
            TargetLookupCache preloadCache = new TargetLookupCache(dsMgr, ds, dialect, "A2", "targetSql/targetRow")
                    .setColumnMetaResolver(resolver);
            MappingJobDsl dsl = new MappingJobDsl();
            MappingJobDsl.TargetTableSpec tgt = new MappingJobDsl.TargetTableSpec();
            tgt.setTargetId("t1");
            tgt.setTable("OUT_TMP");
            tgt.setFieldMappings(Arrays.asList(
                    exprField("BY_DATE", "targetSql(\"" + dateSql + "\", t0.D)"),
                    exprField("BY_TS", "targetSql(\"" + tsSql + "\", t0.TS)")
            ));
            dsl.setTargets(Collections.singletonList(tgt));
            RowSchema schema = new RowSchema(
                    Arrays.asList("t0.D", "t0.TS"),
                    Arrays.asList(CanonicalType.DATE, CanonicalType.TIMESTAMP));
            LookupBatchPrefetcher prefetcher = LookupBatchPrefetcher.compile(dsl, schema);
            prefetcher.preloadSmallTables(preloadCache, null, Collections.<String>emptySet(), 5000, new AtomicBoolean(false));

            Assertions.assertEquals("AfternoonEvt", preloadCache.queryRow(dateSql, new Object[]{ld15}).get("LABEL"));
            Assertions.assertEquals("AfternoonEvt", preloadCache.queryRow(dateSql, new Object[]{sqlD15}).get("LABEL"));
            Assertions.assertEquals("AfternoonEvt", preloadCache.queryRow(tsSql, new Object[]{ldt15}).get("LABEL"));
            Assertions.assertEquals("AfternoonEvt", preloadCache.queryRow(tsSql, new Object[]{ts15Exact}).get("LABEL"));
            Assertions.assertNull(preloadCache.queryRow(tsSql, new Object[]{ts15Mid}));
            Assertions.assertEquals("MidnightEvt", preloadCache.queryRow(tsSql, new Object[]{ld16}).get("LABEL"));
            Assertions.assertEquals(0L, preloadCache.snapshotDiagnostics().getBatchSqlCount());
            Assertions.assertEquals(0L, preloadCache.snapshotDiagnostics().getPointSqlCount());
            Assertions.assertEquals(6L, preloadCache.snapshotDiagnostics().getPreloadHits());
        }
    }

    @Test
    void testAudit3_PreloadSecondaryIndexOrderByWinnerAndCompositeNumericStringKey() throws Exception {
        final String url = uniqueH2Url("audit3_preload_secondary");
        try (Connection keep = DriverManager.getConnection(url, "sa", "")) {
            try (Statement st = keep.createStatement()) {
                st.execute("CREATE SCHEMA A3");
                st.execute("CREATE TABLE A3.CI_VER (CODE VARCHAR(32), VER INT, VAL VARCHAR(64))");
                // Insert winning high-version row BEFORE losing lower-version row (different case) AND vice-versa
                st.execute("INSERT INTO A3.CI_VER VALUES ('VIP',  10, 'VipWinner10')");
                st.execute("INSERT INTO A3.CI_VER VALUES ('vip',   2, 'VipLoser2')");
                st.execute("INSERT INTO A3.CI_VER VALUES ('gold',  1, 'GoldLoser1')");
                st.execute("INSERT INTO A3.CI_VER VALUES ('GOLD',  9, 'GoldWinner9')");

                st.execute("CREATE TABLE A3.SPACE_VER (CODE VARCHAR(16), VER INT, VAL VARCHAR(64))");
                st.execute("INSERT INTO A3.SPACE_VER VALUES ('AB  ', 10, 'SpaceWinner10')");
                st.execute("INSERT INTO A3.SPACE_VER VALUES ('AB',    2, 'SpaceLoser2')");

                st.execute("CREATE TABLE A3.COMP_DIM (NUM_ID BIGINT, TAG VARCHAR(16), VAL VARCHAR(64))");
                st.execute("INSERT INTO A3.COMP_DIM VALUES (7, '01', 'CompositeHit7_01')");
            }

            H2Dialect dialect = new H2Dialect();
            DynamicDataSourceManager dsMgr = mockDsManager(url, 720L, null);
            MigDatasource mysqlDs = new MigDatasource();
            mysqlDs.setId(720L);
            mysqlDs.setDbType("MYSQL");

            TargetLookupCache cache = new TargetLookupCache(dsMgr, mysqlDs, dialect, "A3", "targetSql/targetRow");
            String ciSql = "SELECT VAL FROM A3.CI_VER WHERE CODE = ? ORDER BY VER DESC";
            String spSql = "SELECT VAL FROM A3.SPACE_VER WHERE CODE = ? ORDER BY VER DESC";
            String compSql = "SELECT VAL FROM A3.COMP_DIM WHERE NUM_ID = ? AND TAG = ?";

            MappingJobDsl dsl = new MappingJobDsl();
            MappingJobDsl.TargetTableSpec tgt = new MappingJobDsl.TargetTableSpec();
            tgt.setTargetId("t1");
            tgt.setTable("OUT_A3");
            tgt.setFieldMappings(Arrays.asList(
                    exprField("C1", "targetSql(\"" + ciSql + "\", t0.CODE)"),
                    exprField("C2", "targetSql(\"" + spSql + "\", t0.SCODE)"),
                    exprField("C3", "targetSql(\"" + compSql + "\", t0.NID, t0.TAG)")
            ));
            dsl.setTargets(Collections.singletonList(tgt));
            RowSchema schema = new RowSchema(
                    Arrays.asList("t0.CODE", "t0.SCODE", "t0.NID", "t0.TAG"),
                    Arrays.asList(CanonicalType.STRING, CanonicalType.STRING, CanonicalType.STRING, CanonicalType.STRING));

            LookupBatchPrefetcher prefetcher = LookupBatchPrefetcher.compile(dsl, schema);
            prefetcher.preloadSmallTables(cache, null, Collections.<String>emptySet(), 5000, new AtomicBoolean(false));

            // 3a. MySQL CI ORDER BY DESC: both cases MUST resolve to highest VER winner
            Assertions.assertEquals("VipWinner10", cache.queryScalar(ciSql, new Object[]{"VIP"}));
            Assertions.assertEquals("VipWinner10", cache.queryScalar(ciSql, new Object[]{"vip"}));
            Assertions.assertEquals("GoldWinner9", cache.queryScalar(ciSql, new Object[]{"GOLD"}));
            Assertions.assertEquals("GoldWinner9", cache.queryScalar(ciSql, new Object[]{"gold"}));

            // 3b. Trailing-space ORDER BY DESC: both trimmed and padded forms resolve to highest VER winner
            Assertions.assertEquals("SpaceWinner10", cache.queryScalar(spSql, new Object[]{"AB"}));
            Assertions.assertEquals("SpaceWinner10", cache.queryScalar(spSql, new Object[]{"AB  "}));

            // 3c. Composite preload key mixing numeric (BIGINT) + string (VARCHAR)
            Assertions.assertEquals("CompositeHit7_01", cache.queryScalar(compSql, new Object[]{Long.valueOf(7L), "01"}));
            Assertions.assertEquals("CompositeHit7_01", cache.queryScalar(compSql, new Object[]{"7", "01"}));
            Assertions.assertEquals("CompositeHit7_01", cache.queryScalar(compSql, new Object[]{" 07 ", "01"}));
            Assertions.assertNull(cache.queryScalar(compSql, new Object[]{Long.valueOf(7L), "001"}),
                    "Composite VARCHAR part '001' must NOT match '01'");

            TargetLookupCache.LookupDiagnosticsSnapshot snap = cache.snapshotDiagnostics();
            Assertions.assertEquals(10L, snap.getPreloadHits());
            Assertions.assertEquals(0L, snap.getBatchSqlCount());
            Assertions.assertEquals(0L, snap.getPointSqlCount());
        }
    }

    @Test
    void testAudit4_TransientTimeoutDoesNotDowngradeBatchOrInflateStatsAndSyntaxFallbackDoesNotInflate() throws Exception {
        final String url = uniqueH2Url("audit4_transient_and_stats");
        try (Connection keep = DriverManager.getConnection(url, "sa", "")) {
            try (Statement st = keep.createStatement()) {
                st.execute("CREATE SCHEMA A4");
                st.execute("CREATE TABLE A4.DIM_T (CODE VARCHAR(32) PRIMARY KEY, VAL VARCHAR(64))");
                st.execute("INSERT INTO A4.DIM_T VALUES ('K1', 'Val1'), ('K2', 'Val2'), ('K3', 'Val3')");
            }

            H2Dialect dialect = new H2Dialect();
            MigDatasource ds = h2Datasource(730L);

            // 4a. Inject a single transient SQLTimeoutException on the 1st executeQuery
            final AtomicInteger failNextWithTimeout = new AtomicInteger(1);
            DynamicDataSourceManager timeoutDsMgr = Mockito.mock(DynamicDataSourceManager.class);
            Mockito.when(timeoutDsMgr.getConnection(Mockito.any(MigDatasource.class))).thenAnswer(inv -> {
                Connection realConn = DriverManager.getConnection(url, "sa", "");
                return (Connection) Proxy.newProxyInstance(
                        Connection.class.getClassLoader(),
                        new Class<?>[]{Connection.class},
                        new InvocationHandler() {
                            @Override
                            public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
                                try {
                                    Object res = method.invoke(realConn, args);
                                    if (res instanceof PreparedStatement) {
                                        final PreparedStatement realPs = (PreparedStatement) res;
                                        return Proxy.newProxyInstance(
                                                PreparedStatement.class.getClassLoader(),
                                                new Class<?>[]{PreparedStatement.class},
                                                new InvocationHandler() {
                                                    @Override
                                                    public Object invoke(Object p, Method m, Object[] a) throws Throwable {
                                                        if ("executeQuery".equals(m.getName())
                                                                && failNextWithTimeout.getAndDecrement() > 0) {
                                                            throw new SQLTimeoutException("Simulated transient timeout");
                                                        }
                                                        try {
                                                            return m.invoke(realPs, a);
                                                        } catch (InvocationTargetException ite) {
                                                            throw ite.getTargetException();
                                                        }
                                                    }
                                                });
                                    }
                                    return res;
                                } catch (InvocationTargetException ite) {
                                    throw ite.getTargetException();
                                }
                            }
                        });
            });

            String sql = "SELECT VAL FROM A4.DIM_T WHERE CODE = ?";
            TargetLookupCache.BatchQuerySpec spec = new TargetLookupCache.BatchQuerySpec(
                    sql, "A4", "DIM_T", "A4.DIM_T", "CODE", "CODE",
                    Collections.singletonList("VAL"), Collections.singletonList("VAL"),
                    Collections.<TargetLookupCache.ConstCondition>emptyList(), new Object[]{null}, 0,
                    null, null, "ASC");

            TargetLookupCache timeoutCache = new TargetLookupCache(timeoutDsMgr, ds, dialect, "A4", "targetSql/targetRow");
            int firstRes = timeoutCache.prefetchSimpleQueryBatch(spec, Arrays.<Object>asList("K1", "K2"), 300);
            Assertions.assertEquals(0, firstRes);
            Assertions.assertEquals(0L, timeoutCache.snapshotDiagnostics().getBatchSqlCount(),
                    "Failed timeout batch must NOT inflate batchSqlCount");
            Assertions.assertEquals(0L, timeoutCache.snapshotDiagnostics().getBatchPrefetchedKeys(),
                    "Failed timeout batch must NOT inflate batchPrefetchedKeys");

            // Second attempt MUST still execute via Batch IN (not permanently blacklisted!)
            int secondRes = timeoutCache.prefetchSimpleQueryBatch(spec, Arrays.<Object>asList("K1", "K2", "K3"), 300);
            Assertions.assertEquals(3, secondRes, "Batch IN must stay enabled after transient SQLTimeoutException");
            Assertions.assertEquals("Val1", timeoutCache.queryScalar(sql, new Object[]{"K1"}));
            Assertions.assertEquals("Val2", timeoutCache.queryScalar(sql, new Object[]{"K2"}));
            Assertions.assertEquals("Val3", timeoutCache.queryScalar(sql, new Object[]{"K3"}));
            Assertions.assertEquals(1L, timeoutCache.snapshotDiagnostics().getBatchSqlCount());
            Assertions.assertEquals(3L, timeoutCache.snapshotDiagnostics().getBatchPrefetchedKeys());
            Assertions.assertEquals(0L, timeoutCache.snapshotDiagnostics().getPointSqlCount());

            // 4b. Syntax error on batch SQL (e.g. non-existent orderByCol in BatchQuerySpec) falls back cleanly without inflating counters
            DynamicDataSourceManager cleanDsMgr = mockDsManager(url, 730L, null);
            TargetLookupCache syntaxCache = new TargetLookupCache(cleanDsMgr, ds, dialect, "A4", "targetSql/targetRow");
            TargetLookupCache.BatchQuerySpec badOrderSpec = new TargetLookupCache.BatchQuerySpec(
                    sql, "A4", "DIM_T", "A4.DIM_T", "CODE", "CODE",
                    Collections.singletonList("VAL"), Collections.singletonList("VAL"),
                    Collections.<TargetLookupCache.ConstCondition>emptyList(), new Object[]{null}, 0,
                    "NO_SUCH_ORD_COL", "NO_SUCH_ORD_COL", "DESC");
            int badRes = syntaxCache.prefetchSimpleQueryBatch(badOrderSpec, Arrays.<Object>asList("K1", "K2"), 300);
            Assertions.assertEquals(0, badRes);
            Assertions.assertEquals(0L, syntaxCache.snapshotDiagnostics().getBatchSqlCount(),
                    "Syntax-failed batch must NOT inflate batchSqlCount");
            Assertions.assertEquals(0L, syntaxCache.snapshotDiagnostics().getBatchPrefetchedKeys(),
                    "Syntax-failed batch must NOT inflate batchPrefetchedKeys");
            // Point query fallback still returns accurate value
            Assertions.assertEquals("Val1", syntaxCache.queryScalar(sql, new Object[]{"K1"}));
            Assertions.assertEquals(1L, syntaxCache.snapshotDiagnostics().getPointSqlCount());
        }
    }

    @Test
    void testAudit5_ParamHintsSkipJoinAndUnquoteQuotedSchemaTableProperly() throws Exception {
        final String url = uniqueH2Url("audit5_param_hints");
        try (Connection keep = DriverManager.getConnection(url, "sa", "")) {
            try (Statement st = keep.createStatement()) {
                st.execute("CREATE SCHEMA Q_SC");
                st.execute("CREATE TABLE Q_SC.Q_TBL (CODE VARCHAR(32) PRIMARY KEY, VAL VARCHAR(64))");
                st.execute("CREATE TABLE Q_SC.EMP (ID INT PRIMARY KEY, CODE BIGINT, DEPT_ID INT)");
                st.execute("CREATE TABLE Q_SC.DEPT (ID INT PRIMARY KEY, CODE VARCHAR(32), NAME VARCHAR(64))");
                st.execute("INSERT INTO Q_SC.Q_TBL VALUES ('101', 'QuotedHit101')");
                st.execute("INSERT INTO Q_SC.DEPT VALUES (1, 'D_ALPHA', 'AlphaDept')");
                st.execute("INSERT INTO Q_SC.EMP VALUES (10, 999, 1)");
            }

            final JdbcSpyMetrics spy = new JdbcSpyMetrics();
            MigDatasource ds = h2Datasource(740L);
            DynamicDataSourceManager dsMgr = mockDsManager(url, 740L, spy);
            H2Dialect dialect = new H2Dialect();

            final CopyOnWriteArrayList<String> resolvedPairs = new CopyOnWriteArrayList<String>();
            java.util.function.BiFunction<String, String, ColumnMeta> resolver = (tbl, col) -> {
                resolvedPairs.add(tbl + "|" + col);
                String t = tbl.toUpperCase(Locale.ROOT);
                String c = col.toUpperCase(Locale.ROOT);
                if ("Q_SC.Q_TBL".equals(t) && "CODE".equals(c)) {
                    return colMeta("CODE", CanonicalType.STRING, 32);
                }
                if (t.endsWith("EMP") && "CODE".equals(c)) {
                    // Deliberately BIGINT on EMP.CODE while DEPT.CODE is VARCHAR('D_ALPHA')
                    return colMeta("CODE", CanonicalType.BIGINT, 19);
                }
                return null;
            };

            TargetLookupCache cache = new TargetLookupCache(dsMgr, ds, dialect, "Q_SC", "targetSql/targetRow")
                    .setColumnMetaResolver(resolver);

            // 5a. Quoted "Q_SC"."Q_TBL" must split+unquote cleanly into "Q_SC.Q_TBL" and coerce Long -> ps.setString
            spy.resetBindCounters();
            Object val = cache.queryScalar("SELECT VAL FROM \"Q_SC\".\"Q_TBL\" WHERE \"CODE\" = ?", new Object[]{Long.valueOf(101L)});
            Assertions.assertEquals("QuotedHit101", val);
            Assertions.assertEquals(1, spy.setStringCalls.get(), "Quoted \"Q_SC\".\"Q_TBL\" must resolve ColumnMeta and bind via ps.setString");
            Assertions.assertEquals(0, spy.setObjectCalls.get());
            Assertions.assertTrue(resolvedPairs.contains("Q_SC.Q_TBL|CODE"),
                    "Expected clean unquoted Q_SC.Q_TBL|CODE, got " + resolvedPairs);

            // 5b. Multi-table JOIN must skip extractSimpleSqlParamHints so d.CODE='D_ALPHA' is NOT resolved against EMP.CODE (BIGINT)
            resolvedPairs.clear();
            spy.resetBindCounters();
            Map<String, Object> joinRow = cache.queryRow(
                    "SELECT e.ID, d.NAME FROM Q_SC.EMP e JOIN Q_SC.DEPT d ON e.DEPT_ID = d.ID WHERE d.CODE = ?",
                    new Object[]{"D_ALPHA"});
            Assertions.assertNotNull(joinRow);
            Assertions.assertEquals("AlphaDept", joinRow.get("NAME"));
            Assertions.assertTrue(resolvedPairs.isEmpty(),
                    "JOIN query must skip simple param-hint resolution to avoid wrong-table coercion, got " + resolvedPairs);
            Assertions.assertEquals(0, spy.setLongCalls.get());
        }
    }

    // =========================================================================
    // Helper Factories & Lightweight JDBC Spy / Latency Proxy
    // =========================================================================

    private static final class JdbcSpyMetrics {
        final AtomicInteger setReadOnlyCalls = new AtomicInteger(0);
        final AtomicInteger isReadOnlyCalls = new AtomicInteger(0);
        final AtomicInteger getSchemaCalls = new AtomicInteger(0);
        final AtomicInteger setSchemaStmtCalls = new AtomicInteger(0);
        final AtomicInteger executeQueryCalls = new AtomicInteger(0);
        final AtomicInteger setStringCalls = new AtomicInteger(0);
        final AtomicInteger setLongCalls = new AtomicInteger(0);
        final AtomicInteger setIntCalls = new AtomicInteger(0);
        final AtomicInteger setBigDecimalCalls = new AtomicInteger(0);
        final AtomicInteger setObjectCalls = new AtomicInteger(0);
        final CopyOnWriteArrayList<String> executedSqls = new CopyOnWriteArrayList<String>();
        volatile long queryDelayMs = 0L;

        void resetBindCounters() {
            setStringCalls.set(0);
            setLongCalls.set(0);
            setIntCalls.set(0);
            setBigDecimalCalls.set(0);
            setObjectCalls.set(0);
        }

        void resetQueryCount() {
            executeQueryCalls.set(0);
        }
    }

    /**
     * Accurate sub-10ms RTT simulator (avoids Windows 15.6ms Thread.sleep timer quantization on 2-4ms RTTs
     * while using Thread.sleep for longer delays like 40-60ms).
     */
    private static void simulateRttMs(long ms) {
        if (ms <= 0L) {
            return;
        }
        if (ms >= 20L) {
            try {
                Thread.sleep(ms);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            return;
        }
        long deadline = System.nanoTime() + ms * 1_000_000L;
        while (System.nanoTime() < deadline) {
            if (Thread.currentThread().isInterrupted()) {
                return;
            }
            Thread.yield();
        }
    }

    private static Connection wrapConnection(final Connection delegate, final JdbcSpyMetrics spy) {
        if (spy == null) {
            return delegate;
        }
        return (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[]{Connection.class},
                new InvocationHandler() {
                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
                        String name = method.getName();
                        if ("setReadOnly".equals(name)) {
                            spy.setReadOnlyCalls.incrementAndGet();
                        } else if ("isReadOnly".equals(name)) {
                            spy.isReadOnlyCalls.incrementAndGet();
                        } else if ("getSchema".equals(name)) {
                            spy.getSchemaCalls.incrementAndGet();
                        }
                        try {
                            Object res = method.invoke(delegate, args);
                            if (res instanceof PreparedStatement) {
                                String sql = (args != null && args.length > 0 && args[0] instanceof String) ? (String) args[0] : "";
                                return wrapPreparedStatement((PreparedStatement) res, sql, spy);
                            }
                            if (res instanceof Statement) {
                                return wrapStatement((Statement) res, spy);
                            }
                            return res;
                        } catch (InvocationTargetException ite) {
                            throw ite.getTargetException();
                        }
                    }
                });
    }

    private static Statement wrapStatement(final Statement delegate, final JdbcSpyMetrics spy) {
        return (Statement) Proxy.newProxyInstance(
                Statement.class.getClassLoader(),
                new Class<?>[]{Statement.class},
                new InvocationHandler() {
                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
                        String name = method.getName();
                        if (name.startsWith("execute") && args != null && args.length > 0 && args[0] instanceof String) {
                            String sql = (String) args[0];
                            spy.executedSqls.add(sql);
                            if (isSchemaSwitchSql(sql)) {
                                spy.setSchemaStmtCalls.incrementAndGet();
                            }
                            if ("executeQuery".equals(name)) {
                                spy.executeQueryCalls.incrementAndGet();
                                simulateRttMs(spy.queryDelayMs);
                            }
                        }
                        try {
                            return method.invoke(delegate, args);
                        } catch (InvocationTargetException ite) {
                            throw ite.getTargetException();
                        }
                    }
                });
    }

    private static PreparedStatement wrapPreparedStatement(final PreparedStatement delegate,
                                                           final String sql,
                                                           final JdbcSpyMetrics spy) {
        return (PreparedStatement) Proxy.newProxyInstance(
                PreparedStatement.class.getClassLoader(),
                new Class<?>[]{PreparedStatement.class},
                new InvocationHandler() {
                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
                        String name = method.getName();
                        if ("executeQuery".equals(name)) {
                            spy.executeQueryCalls.incrementAndGet();
                            spy.executedSqls.add(sql);
                            if (isSchemaSwitchSql(sql)) {
                                spy.setSchemaStmtCalls.incrementAndGet();
                            }
                            simulateRttMs(spy.queryDelayMs);
                        } else if ("setString".equals(name)) {
                            spy.setStringCalls.incrementAndGet();
                        } else if ("setLong".equals(name)) {
                            spy.setLongCalls.incrementAndGet();
                        } else if ("setInt".equals(name)) {
                            spy.setIntCalls.incrementAndGet();
                        } else if ("setBigDecimal".equals(name)) {
                            spy.setBigDecimalCalls.incrementAndGet();
                        } else if ("setObject".equals(name)) {
                            spy.setObjectCalls.incrementAndGet();
                        }
                        try {
                            return method.invoke(delegate, args);
                        } catch (InvocationTargetException ite) {
                            throw ite.getTargetException();
                        }
                    }
                });
    }

    private static boolean isSchemaSwitchSql(String sql) {
        if (sql == null) {
            return false;
        }
        String up = sql.trim().toUpperCase(Locale.ROOT);
        return up.startsWith("SET SCHEMA")
                || up.startsWith("SET SEARCH_PATH")
                || up.startsWith("ALTER SESSION SET CURRENT_SCHEMA")
                || up.startsWith("USE ");
    }

    private static DynamicDataSourceManager mockDsManager(final String url, final long dsId, final JdbcSpyMetrics spy) {
        DynamicDataSourceManager dsManager = Mockito.mock(DynamicDataSourceManager.class);
        Mockito.when(dsManager.getConfiguredDynamicMaxPoolSize()).thenReturn(40);
        try {
            Mockito.when(dsManager.getConnection(Mockito.any(MigDatasource.class)))
                    .thenAnswer(inv -> wrapConnection(DriverManager.getConnection(url, "sa", ""), spy));
        } catch (SQLException e) {
            throw new RuntimeException(e);
        }
        return dsManager;
    }

    private static DynamicDataSourceManager mockDualDsManager(final MigDatasource srcDs, final String srcUrl,
                                                              final MigDatasource tgtDs, final String tgtUrl,
                                                              final JdbcSpyMetrics srcSpy, final JdbcSpyMetrics tgtSpy) {
        DynamicDataSourceManager dsManager = Mockito.mock(DynamicDataSourceManager.class);
        Mockito.when(dsManager.getConfiguredDynamicMaxPoolSize()).thenReturn(40);
        try {
            Mockito.when(dsManager.getConnection(Mockito.any(MigDatasource.class))).thenAnswer(inv -> {
                MigDatasource req = inv.getArgument(0);
                if (req != null && srcDs.getId().equals(req.getId())) {
                    return wrapConnection(DriverManager.getConnection(srcUrl, "sa", ""), srcSpy);
                }
                return wrapConnection(DriverManager.getConnection(tgtUrl, "sa", ""), tgtSpy);
            });
        } catch (SQLException e) {
            throw new RuntimeException(e);
        }
        return dsManager;
    }

    private static DbDialect wrapDialectRecordingFlushSizes(final DbDialect delegate,
                                                            final CopyOnWriteArrayList<Integer> flushSizes) {
        final BulkWriter origWriter = delegate.bulkWriter();
        final BulkWriter wrappedWriter = new BulkWriter() {
            @Override
            public TableWriteSession openSession(Connection conn, TargetWriteSpec spec) throws SQLException {
                final TableWriteSession session = origWriter.openSession(conn, spec);
                return new TableWriteSession() {
                    @Override
                    public WriteBatchResult writeBatch(List<TargetRow> rows, DirtyRowHandler dirtyHandler) throws SQLException {
                        flushSizes.add(Integer.valueOf(rows != null ? rows.size() : 0));
                        return session.writeBatch(rows, dirtyHandler);
                    }

                    @Override
                    public void close() throws SQLException {
                        session.close();
                    }
                };
            }
        };
        return new DbDialect() {
            @Override public String dbType() { return delegate.dbType(); }
            @Override public DialectDescriptor descriptor() { return delegate.descriptor(); }
            @Override public MetadataInspector metadataInspector() { return delegate.metadataInspector(); }
            @Override public TypeMapper typeMapper() { return delegate.typeMapper(); }
            @Override public SqlQuoter sqlQuoter() { return delegate.sqlQuoter(); }
            @Override public SplitStrategy splitStrategy() { return delegate.splitStrategy(); }
            @Override public BulkWriter bulkWriter() { return wrappedWriter; }
            @Override public LifecycleHook lifecycleHook() { return delegate.lifecycleHook(); }
        };
    }

    private static DirtyRecordSink newNoOpDirtySink(Map<String, List<ColumnMeta>> tgtColMap) {
        return new DirtyRecordSink(
                1L, "B_TEST", 1L, 1L, 1000, 1.0,
                null, null, new ObjectMapper(), tgtColMap,
                new AtomicInteger(0), new AtomicLong(0L)) {
            @Override
            public void flush() {
                // no-op for in-memory test
            }
        };
    }

    private static MappingJobDsl buildLookupDsl(String srcSchema, String srcTable,
                                                String tgtSchema, String tgtTable,
                                                String tgtRowExpr, String srcSqlExpr, int batchSize) {
        MappingJobDsl dsl = new MappingJobDsl();
        MappingJobDsl.SourceSpec srcSpec = new MappingJobDsl.SourceSpec();
        srcSpec.setMode("SINGLE");
        MappingJobDsl.TableRef base = new MappingJobDsl.TableRef();
        base.setSchema(srcSchema);
        base.setTable(srcTable);
        base.setAlias("t0");
        srcSpec.setBaseTable(base);
        dsl.setSource(srcSpec);

        MappingJobDsl.ContextVarSpec cv = new MappingJobDsl.ContextVarSpec();
        cv.setName("cust");
        cv.setExpr(tgtRowExpr);
        dsl.setContextVars(Collections.singletonList(cv));

        MappingJobDsl.TargetTableSpec tgtSpec = new MappingJobDsl.TargetTableSpec();
        tgtSpec.setTargetId("t1");
        tgtSpec.setSchema(tgtSchema);
        tgtSpec.setTable(tgtTable);
        MappingJobDsl.WriteStrategySpec ws = new MappingJobDsl.WriteStrategySpec();
        ws.setWriteMode("INSERT");
        ws.setBatchSize(batchSize);
        tgtSpec.setWriteStrategy(ws);

        List<MappingJobDsl.FieldMappingSpec> fms = new ArrayList<MappingJobDsl.FieldMappingSpec>();
        fms.add(directField("ID", "t0.ID"));
        fms.add(exprField("CUST_NAME", "$ctx.cust != nil ? $ctx.cust.CUST_NAME : nil"));
        fms.add(exprField("TIER", "$ctx.cust != nil ? $ctx.cust.TIER : nil"));
        if (srcSqlExpr != null) {
            fms.add(exprField("DEPT_NAME", srcSqlExpr));
        }
        tgtSpec.setFieldMappings(fms);
        dsl.setTargets(Collections.singletonList(tgtSpec));
        return dsl;
    }

    private static void assertCleanSelectStarMap(Map<String, Object> rowMap, List<String> expectedCols) {
        Assertions.assertNotNull(rowMap);
        Assertions.assertTrue(rowMap instanceof TargetLookupCache.CaseInsensitiveRowMap,
                "Expected CaseInsensitiveRowMap, got " + rowMap.getClass().getName());
        Assertions.assertEquals(expectedCols.size(), rowMap.size(),
                "Row map must contain exact projected columns with no duplicates or internal columns: " + rowMap.keySet());
        for (String key : rowMap.keySet()) {
            String up = key.toUpperCase(Locale.ROOT);
            Assertions.assertFalse(up.contains("__MIG_KEY__") || up.contains("__MIG_RN__")
                            || up.startsWith("MIG_LKP_"),
                    "Internal prefetch column leaked into row map: " + key);
        }
        for (String col : expectedCols) {
            Assertions.assertTrue(rowMap.containsKey(col), "Missing column: " + col);
            Assertions.assertTrue(rowMap.containsKey(col.toLowerCase(Locale.ROOT)),
                    "Case-insensitive lookup failed for: " + col);
        }
    }

    private static String uniqueH2Url(String prefix) {
        return "jdbc:h2:mem:" + prefix + "_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1";
    }

    private static MigDatasource h2Datasource(long id) {
        MigDatasource ds = new MigDatasource();
        ds.setId(Long.valueOf(id));
        ds.setDbType("H2");
        return ds;
    }

    private static RowData row(Object... vals) {
        RowData r = new RowData(vals.length);
        for (int i = 0; i < vals.length; i++) {
            r.set(i, vals[i]);
        }
        return r;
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

    private static ColumnMeta colMeta(String name, CanonicalType type, int length) {
        ColumnMeta cm = new ColumnMeta();
        cm.setName(name);
        cm.setCanonicalType(type);
        cm.setLength(length);
        cm.setNullable(true);
        return cm;
    }

    private static ColumnMeta pkColMeta(String name, CanonicalType type) {
        ColumnMeta cm = new ColumnMeta();
        cm.setName(name);
        cm.setCanonicalType(type);
        cm.setLength(32);
        cm.setNullable(false);
        cm.setPrimaryKey(true);
        return cm;
    }

    private static TableMeta buildTableMeta(String schema, String table, List<ColumnMeta> cols) {
        TableMeta tm = new TableMeta();
        tm.setSchema(schema);
        tm.setTableName(table);
        tm.setColumns(cols);
        List<String> pks = new ArrayList<String>();
        for (ColumnMeta c : cols) {
            if (c.isPrimaryKey()) {
                pks.add(c.getName());
            }
        }
        tm.setPrimaryKeys(pks);
        return tm;
    }

    private static ShardSpec singleStreamShard() {
        ShardSpec s = new ShardSpec();
        s.setShardIndex(0);
        s.setStrategy("SINGLE_STREAM");
        return s;
    }

    private static Object defaultReturnValue(Class<?> returnType) {
        if (returnType == boolean.class) return Boolean.FALSE;
        if (returnType == byte.class) return Byte.valueOf((byte) 0);
        if (returnType == short.class) return Short.valueOf((short) 0);
        if (returnType == int.class) return Integer.valueOf(0);
        if (returnType == long.class) return Long.valueOf(0L);
        if (returnType == float.class) return Float.valueOf(0F);
        if (returnType == double.class) return Double.valueOf(0D);
        if (returnType == char.class) return Character.valueOf('\0');
        return null;
    }
}
