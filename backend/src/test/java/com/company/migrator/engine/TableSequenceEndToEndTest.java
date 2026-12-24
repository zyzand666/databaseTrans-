package com.company.migrator.engine;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.company.migrator.common.BizException;
import com.company.migrator.common.SnowflakeIdGenerator;
import com.company.migrator.datasource.DynamicDataSourceManager;
import com.company.migrator.dto.TableSequenceConfig;
import com.company.migrator.dto.dsl.MappingJobDsl;
import com.company.migrator.entity.MigDatasource;
import com.company.migrator.entity.MigProject;
import com.company.migrator.mapper.MigProjectMapper;
import com.company.migrator.mcp.McpSemanticAnalyzer;
import com.company.migrator.service.DatasourceService;
import com.company.migrator.service.DictService;
import com.company.migrator.service.MappingJobService;
import com.company.migrator.service.MetadataService;
import com.company.migrator.service.ProjectService;
import com.company.migrator.service.TableSequenceService;
import com.company.migrator.spi.DbDialect;
import com.company.migrator.spi.DialectRegistry;
import com.company.migrator.spi.impl.generic.GenericTypeMapper;
import com.company.migrator.spi.impl.generic.H2Dialect;
import com.company.migrator.spi.impl.mysql.MySqlDialect;
import com.company.migrator.spi.impl.opengauss.OpenGaussDialect;
import com.company.migrator.spi.model.CanonicalType;
import com.company.migrator.spi.model.ColumnMeta;
import com.company.migrator.spi.model.RowData;
import com.company.migrator.spi.model.RowSchema;
import com.company.migrator.spi.model.TableMeta;
import com.company.migrator.spi.model.TargetRow;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * 业务序列表（Table Sequence）全链路单测：
 * 覆盖配置 JSON 无损合并、SQLi 标识符拦截、tableSeq('CODE'[, padWidth]) 表达式拼接、
 * 多线程并发无跳号发号、LAST_USED/NEXT_VALUE 两种语义回写、单调防回退保护与 Dry-Run 只读零污染。
 */
public class TableSequenceEndToEndTest {

    private static final ObjectMapper OM = new ObjectMapper();

    @Test
    public void testConfigMergePreservesOtherGlobalConfigKeysAndBlocksUnsafeIdentifiers() {
        String existing = "{\"ignoredTables\":[\"OLD_TEMP_1\",\"OLD_TEMP_2\"],\"customFlag\":true}";
        TableSequenceConfig cfg = new TableSequenceConfig();
        cfg.setEnabled(true);
        cfg.setSchema("PUBLIC");
        cfg.setTableName("SYS_SEQ_TABLE");
        cfg.setCodeColumn("SEQ_CODE");
        cfg.setValueColumn("CUR_VAL");
        cfg.setValueMode("LAST_USED");
        cfg.setAutoSync(true);

        String merged = TableSequenceConfig.mergeIntoGlobalConfigJson(existing, cfg, OM);
        assertTrue(merged.contains("OLD_TEMP_1"));
        assertTrue(merged.contains("customFlag"));

        TableSequenceConfig parsed = TableSequenceConfig.fromGlobalConfigJson(merged, OM);
        assertTrue(parsed.isEnabled());
        assertEquals("SYS_SEQ_TABLE", parsed.getTableName());
        assertEquals("SEQ_CODE", parsed.getCodeColumn());
        assertEquals("CUR_VAL", parsed.getValueColumn());
        assertEquals("LAST_USED", parsed.normalizedValueMode());
        assertTrue(parsed.isAutoSync());

        TableSequenceConfig bad = new TableSequenceConfig();
        bad.setEnabled(true);
        bad.setTableName("SYS_SEQ; DROP TABLE USERS");
        bad.setCodeColumn("SEQ_CODE");
        bad.setValueColumn("CUR_VAL");
        assertThrows(BizException.class, bad::validateForUse);
    }

    @Test
    public void testTransformEngineTableSeqConcatPaddingAndContextVarReuse() {
        TransformEngine engine = new TransformEngine(new SnowflakeIdGenerator(1L));
        Map<String, Long> counters = new HashMap<String, Long>();
        TransformEngine.TableSequenceProvider mockProvider = new TransformEngine.TableSequenceProvider() {
            @Override
            public long nextId(String seqCode) {
                Long prev = counters.get(seqCode);
                long next = (prev == null ? 1000L : prev.longValue()) + 1L;
                counters.put(seqCode, Long.valueOf(next));
                return next;
            }
        };

        List<Map<String, Object>> rows = Arrays.asList(
                Collections.<String, Object>singletonMap("ORG_CODE", "BJ01"),
                Collections.<String, Object>singletonMap("ORG_CODE", "SH02")
        );
        MappingJobDsl.ContextVarSpec cv = new MappingJobDsl.ContextVarSpec();
        cv.setName("newPk");
        cv.setExpr("concat(ORG_CODE, '_', tableSeq('BIZ_ORDER', 8), '_CN')");

        List<TransformEngine.ExprEvalItem> items = engine.evalExpressionSandbox(
                "$ctx.newPk", "EXPR", rows, Collections.<String, Map<String, String>>emptyMap(),
                Collections.singletonList(cv), null, null, null, mockProvider);

        assertEquals(2, items.size());
        assertTrue(items.get(0).isOk());
        assertEquals("BJ01_00001001_CN", items.get(0).getValue());
        assertTrue(items.get(1).isOk());
        assertEquals("SH02_00001002_CN", items.get(1).getValue());

        // Overflow width does NOT truncate digits
        List<TransformEngine.ExprEvalItem> overflow = engine.evalExpressionSandbox(
                "tableSeq('BIZ_ORDER', 2)", "EXPR",
                Collections.singletonList(Collections.<String, Object>emptyMap()),
                Collections.<String, Map<String, String>>emptyMap(),
                null, null, null, null, mockProvider);
        assertEquals(1, overflow.size());
        assertTrue(overflow.get(0).isOk());
        assertEquals("1003", overflow.get(0).getValue());

        // 1-arg returns Long
        List<TransformEngine.ExprEvalItem> rawNum = engine.evalExpressionSandbox(
                "tableSeq('BIZ_ORDER')", "EXPR",
                Collections.singletonList(Collections.<String, Object>emptyMap()),
                Collections.<String, Map<String, String>>emptyMap(),
                null, null, null, null, mockProvider);
        assertTrue(rawNum.get(0).isOk());
        assertEquals("1004", rawNum.get(0).getValue());
    }

    @Test
    public void testRealH2TableSequenceLiveConcurrentAllocationSyncAndReadOnlyDryRun() throws Exception {
        String jdbcUrl = "jdbc:h2:mem:table_seq_e2e_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1";
        try (Connection setupConn = DriverManager.getConnection(jdbcUrl, "sa", "");
             Statement st = setupConn.createStatement()) {
            st.execute("CREATE TABLE \"PUBLIC\".\"SYS_SEQ_TABLE\" (\"SEQ_CODE\" VARCHAR(64) PRIMARY KEY, \"CUR_VAL\" BIGINT)");
            st.execute("INSERT INTO \"PUBLIC\".\"SYS_SEQ_TABLE\" (\"SEQ_CODE\", \"CUR_VAL\") VALUES ('BIZ_ORDER', 1000)");
            st.execute("INSERT INTO \"PUBLIC\".\"SYS_SEQ_TABLE\" (\"SEQ_CODE\", \"CUR_VAL\") VALUES ('CUST_NO', 5000)");
        }

        DynamicDataSourceManager dsManager = new DynamicDataSourceManager(null, null, null, null, null) {
            @Override
            public Connection getConnection(MigDatasource ds) {
                try {
                    return DriverManager.getConnection(jdbcUrl, "sa", "");
                } catch (Exception ex) {
                    throw new RuntimeException(ex);
                }
            }
        };
        MigDatasource targetDs = new MigDatasource();
        targetDs.setId(1L);
        targetDs.setDbType("H2");
        DbDialect h2Dialect = new H2Dialect();

        // 1) LAST_USED mode: concurrent 4 threads x 25 = 100 IDs -> exact 1001..1100, sync back = 1100
        TableSequenceConfig lastUsedCfg = new TableSequenceConfig();
        lastUsedCfg.setEnabled(true);
        lastUsedCfg.setSchema("PUBLIC");
        lastUsedCfg.setTableName("SYS_SEQ_TABLE");
        lastUsedCfg.setCodeColumn("SEQ_CODE");
        lastUsedCfg.setValueColumn("CUR_VAL");
        lastUsedCfg.setValueMode(TableSequenceConfig.MODE_LAST_USED);
        lastUsedCfg.setAutoSync(true);

        final TableSequenceManager liveMgr = new TableSequenceManager(
                dsManager, targetDs, h2Dialect, "PUBLIC", lastUsedCfg, false);

        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Future<List<Long>>> futures = new ArrayList<Future<List<Long>>>();
            for (int t = 0; t < 4; t++) {
                futures.add(pool.submit(new Callable<List<Long>>() {
                    @Override
                    public List<Long> call() {
                        List<Long> ids = new ArrayList<Long>();
                        for (int i = 0; i < 25; i++) {
                            ids.add(Long.valueOf(liveMgr.nextId("BIZ_ORDER")));
                        }
                        return ids;
                    }
                }));
            }
            Set<Long> allIds = new HashSet<Long>();
            for (Future<List<Long>> f : futures) {
                allIds.addAll(f.get());
            }
            assertEquals(100, allIds.size());
            assertTrue(allIds.contains(1001L));
            assertTrue(allIds.contains(1100L));
            assertFalse(allIds.contains(1000L));
            assertFalse(allIds.contains(1101L));
        } finally {
            pool.shutdownNow();
        }

        try (Connection syncConn = DriverManager.getConnection(jdbcUrl, "sa", "")) {
            List<TableSequenceManager.SyncItemResult> synced = liveMgr.syncToTarget(syncConn, Collections.singleton("BIZ_ORDER"));
            assertEquals(1, synced.size());
            assertEquals(1000L, synced.get(0).getInitialValue());
            assertEquals(1100L, synced.get(0).getSyncedValue());
            assertEquals(100L, synced.get(0).getIssuedCount());
            assertEquals(1, synced.get(0).getUpdatedRows());
        }
        assertEquals(1100L, queryCurVal(jdbcUrl, "BIZ_ORDER"));

        // 2) READ_ONLY mode (Dry-Run): reads real 1100, issues 1101 & 1102, NEVER modifies target DB
        TableSequenceManager dryMgr = new TableSequenceManager(
                dsManager, targetDs, h2Dialect, "PUBLIC", lastUsedCfg, true);
        assertEquals(1101L, dryMgr.nextId("BIZ_ORDER"));
        assertEquals(1102L, dryMgr.nextId("BIZ_ORDER"));
        try (Connection syncConn = DriverManager.getConnection(jdbcUrl, "sa", "")) {
            List<TableSequenceManager.SyncItemResult> drySync = dryMgr.syncToTarget(syncConn, null);
            assertTrue(drySync.isEmpty());
        }
        assertEquals(1100L, queryCurVal(jdbcUrl, "BIZ_ORDER"));

        // 3) NEXT_VALUE mode: CUST_NO starts at 5000 -> issues 5000..5009 -> syncs back 5010
        TableSequenceConfig nextValCfg = new TableSequenceConfig();
        nextValCfg.setEnabled(true);
        nextValCfg.setSchema("PUBLIC");
        nextValCfg.setTableName("SYS_SEQ_TABLE");
        nextValCfg.setCodeColumn("SEQ_CODE");
        nextValCfg.setValueColumn("CUR_VAL");
        nextValCfg.setValueMode(TableSequenceConfig.MODE_NEXT_VALUE);
        nextValCfg.setAutoSync(true);

        TableSequenceManager nextValMgr = new TableSequenceManager(
                dsManager, targetDs, h2Dialect, "PUBLIC", nextValCfg, false);
        for (int i = 0; i < 10; i++) {
            assertEquals(5000L + i, nextValMgr.nextId("CUST_NO"));
        }
        try (Connection syncConn = DriverManager.getConnection(jdbcUrl, "sa", "")) {
            List<TableSequenceManager.SyncItemResult> synced = nextValMgr.syncToTarget(syncConn, Collections.singleton("CUST_NO"));
            assertEquals(1, synced.size());
            assertEquals(5010L, synced.get(0).getSyncedValue());
        }
        assertEquals(5010L, queryCurVal(jdbcUrl, "CUST_NO"));

        // 4) Monotonic anti-rollback guard: externally bumped to 9999 -> syncToTarget with 5010 must NOT roll back
        try (Connection conn = DriverManager.getConnection(jdbcUrl, "sa", "");
             Statement st = conn.createStatement()) {
            st.execute("UPDATE \"PUBLIC\".\"SYS_SEQ_TABLE\" SET \"CUR_VAL\" = 9999 WHERE \"SEQ_CODE\" = 'CUST_NO'");
        }
        try (Connection syncConn = DriverManager.getConnection(jdbcUrl, "sa", "")) {
            nextValMgr.syncToTarget(syncConn, Collections.singleton("CUST_NO"));
        }
        assertEquals(9999L, queryCurVal(jdbcUrl, "CUST_NO"));

        // 5) Missing code fail-fast in LIVE mode
        assertThrows(BizException.class, () -> liveMgr.nextId("NON_EXISTENT_CODE"));
    }

    @Test
    public void testExtractTableSeqCodesFromDsl() {
        MappingJobDsl dsl = new MappingJobDsl();
        MappingJobDsl.ContextVarSpec cv = new MappingJobDsl.ContextVarSpec();
        cv.setName("pk");
        cv.setExpr("concat('ORD_', tableSeq('BIZ_ORDER', 8), '_CN')");
        dsl.setContextVars(Collections.singletonList(cv));

        MappingJobDsl.TargetTableSpec ts = new MappingJobDsl.TargetTableSpec();
        ts.setTable("NEW_ORDER");
        MappingJobDsl.FieldMappingSpec fm = new MappingJobDsl.FieldMappingSpec();
        fm.setTargetCol("SUB_NO");
        fm.setMode("EXPR");
        fm.setExpr("concat('SUB_', tableSeq(\"SUB_SEQ\"))");
        ts.setFieldMappings(Collections.singletonList(fm));
        dsl.setTargets(Collections.singletonList(ts));

        Set<String> codes = TableSequenceManager.extractTableSeqCodes(dsl);
        assertEquals(new HashSet<String>(Arrays.asList("BIZ_ORDER", "SUB_SEQ")), codes);
        assertTrue(TableSequenceManager.dslUsesTableSeq(dsl));
    }

    /**
     * [P0-1 回归] 通过 TransformEngine.preparePlan + transformRow / transformRowInto（真正走 ReusableRowEnv）
     * 执行含 tableSeq('BIZ_ORDER', 8) 的 contextVars 与 fieldMappings 表达式，验证产出值与连续发号正确。
     */
    @Test
    public void testP0_1_PreparedPlanAndReusableRowEnvWithTableSeq() {
        TransformEngine engine = new TransformEngine(new SnowflakeIdGenerator(1L));
        final Map<String, Long> counters = new HashMap<String, Long>();
        counters.put("BIZ_ORDER", Long.valueOf(1000L));
        TransformEngine.TableSequenceProvider provider = new TransformEngine.TableSequenceProvider() {
            @Override
            public long nextId(String seqCode) {
                Long prev = counters.get(seqCode);
                long next = (prev == null ? 0L : prev.longValue()) + 1L;
                counters.put(seqCode, Long.valueOf(next));
                return next;
            }
        };

        RowSchema schema = new RowSchema(
                Arrays.asList("t0.ORG_CODE", "t0.BIZ_TYPE"),
                Arrays.asList(CanonicalType.STRING, CanonicalType.STRING)
        );

        MappingJobDsl dsl = new MappingJobDsl();
        MappingJobDsl.ContextVarSpec cv = new MappingJobDsl.ContextVarSpec();
        cv.setName("orderNo");
        cv.setExpr("concat(t0.ORG_CODE, '_', tableSeq('BIZ_ORDER', 8))");
        dsl.setContextVars(Collections.singletonList(cv));

        MappingJobDsl.TargetTableSpec tgt = new MappingJobDsl.TargetTableSpec();
        tgt.setTargetId("t_order");
        tgt.setTable("NEW_ORDER");
        MappingJobDsl.FieldMappingSpec fmOrderNo = new MappingJobDsl.FieldMappingSpec();
        fmOrderNo.setTargetCol("ORDER_NO");
        fmOrderNo.setMode("EXPR");
        fmOrderNo.setExpr("$ctx.orderNo");
        MappingJobDsl.FieldMappingSpec fmSubSeq = new MappingJobDsl.FieldMappingSpec();
        fmSubSeq.setTargetCol("SUB_SEQ");
        fmSubSeq.setMode("EXPR");
        fmSubSeq.setExpr("concat(t0.BIZ_TYPE, '_', tableSeq('SUB_ORDER', 6))");
        tgt.setFieldMappings(Arrays.asList(fmOrderNo, fmSubSeq));
        dsl.setTargets(Collections.singletonList(tgt));

        TransformEngine.PreparedTransformPlan plan = engine.preparePlan(schema, dsl, null, false);
        assertTrue(plan.usesAviatorEnv());

        TransformEngine.TransformContext ctx = new TransformEngine.TransformContext(
                null, null, null, null, null, provider);
        GenericTypeMapper typeMapper = new GenericTypeMapper();

        // 1) transformRow (internally creates and uses ReusableRowEnv)
        TransformEngine.TransformResult r1 = engine.transformRow(
                new RowData(new Object[]{"BJ", "A"}), schema, dsl, null, typeMapper, ctx, plan);
        TransformEngine.TransformResult r2 = engine.transformRow(
                new RowData(new Object[]{"SH", "B"}), schema, dsl, null, typeMapper, ctx, plan);

        TargetRow tr1 = r1.getRowsByTarget().get("t_order").get(0);
        TargetRow tr2 = r2.getRowsByTarget().get("t_order").get(0);
        assertEquals("BJ_00001001", tr1.getValues()[0]);
        assertEquals("A_000001", tr1.getValues()[1]);
        assertEquals("SH_00001002", tr2.getValues()[0]);
        assertEquals("B_000002", tr2.getValues()[1]);

        // 2) transformRowInto with explicit reused ReusableRowEnv across multiple rows
        TransformEngine.ReusableRowEnv reusableEnv = plan.newReusableEnv();
        assertNotNull(reusableEnv);
        assertTrue(reusableEnv.containsKey("__tableSeq"));

        final List<TargetRow> sinkRows = new ArrayList<TargetRow>();
        TransformEngine.TargetRowSink sink = new TransformEngine.TargetRowSink() {
            @Override
            public void accept(String targetKey, TargetRow row) {
                sinkRows.add(row);
            }
            @Override
            public void onSkipped(String targetKey) {
                fail("Should not skip target row");
            }
        };

        engine.transformRowInto(new RowData(new Object[]{"GZ", "C"}), schema, dsl, null, typeMapper, ctx, plan, reusableEnv, sink);
        engine.transformRowInto(new RowData(new Object[]{"SZ", "D"}), schema, dsl, null, typeMapper, ctx, plan, reusableEnv, sink);

        assertEquals(2, sinkRows.size());
        assertEquals("GZ_00001003", sinkRows.get(0).getValues()[0]);
        assertEquals("C_000003", sinkRows.get(0).getValues()[1]);
        assertEquals("SZ_00001004", sinkRows.get(1).getValues()[0]);
        assertEquals("D_000004", sinkRows.get(1).getValues()[1]);
    }

    /**
     * [P1-1 回归] 静态 tableSeq('STATIC_A') 与动态 tableSeq(t0.CODE) 混用，
     * 验证 syncToTarget(conn, null) 同时将 STATIC_A 与 DYNAMIC_B 全部回写到目标库。
     */
    @Test
    public void testP1_1_StaticAndDynamicTableSeqMixedSyncAll() throws Exception {
        final String jdbcUrl = "jdbc:h2:mem:table_seq_p1_1_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1";
        try (Connection setupConn = DriverManager.getConnection(jdbcUrl, "sa", "");
             Statement st = setupConn.createStatement()) {
            st.execute("CREATE TABLE \"PUBLIC\".\"SYS_SEQ_TABLE\" (\"SEQ_CODE\" VARCHAR(64) PRIMARY KEY, \"CUR_VAL\" BIGINT)");
            st.execute("INSERT INTO \"PUBLIC\".\"SYS_SEQ_TABLE\" (\"SEQ_CODE\", \"CUR_VAL\") VALUES ('STATIC_A', 100)");
            st.execute("INSERT INTO \"PUBLIC\".\"SYS_SEQ_TABLE\" (\"SEQ_CODE\", \"CUR_VAL\") VALUES ('DYNAMIC_B', 200)");
            st.execute("INSERT INTO \"PUBLIC\".\"SYS_SEQ_TABLE\" (\"SEQ_CODE\", \"CUR_VAL\") VALUES ('UNUSED_C', 300)");
        }

        DynamicDataSourceManager dsManager = createH2DsManager(jdbcUrl);
        MigDatasource targetDs = createH2Datasource();
        TableSequenceConfig cfg = createBasicSeqConfig("SYS_SEQ_TABLE", TableSequenceConfig.MODE_LAST_USED);

        TableSequenceManager mgr = new TableSequenceManager(
                dsManager, targetDs, new H2Dialect(), "PUBLIC", cfg, false);

        TransformEngine engine = new TransformEngine(new SnowflakeIdGenerator(1L));
        RowSchema schema = new RowSchema(
                Collections.singletonList("t0.CODE"),
                Collections.singletonList(CanonicalType.STRING)
        );
        MappingJobDsl dsl = new MappingJobDsl();
        MappingJobDsl.TargetTableSpec tgt = new MappingJobDsl.TargetTableSpec();
        tgt.setTargetId("t_mix");
        tgt.setTable("NEW_MIX");
        MappingJobDsl.FieldMappingSpec fmStatic = new MappingJobDsl.FieldMappingSpec();
        fmStatic.setTargetCol("STATIC_NO");
        fmStatic.setMode("EXPR");
        fmStatic.setExpr("tableSeq('STATIC_A', 6)");
        MappingJobDsl.FieldMappingSpec fmDynamic = new MappingJobDsl.FieldMappingSpec();
        fmDynamic.setTargetCol("DYNAMIC_NO");
        fmDynamic.setMode("EXPR");
        fmDynamic.setExpr("tableSeq(t0.CODE, 6)");
        tgt.setFieldMappings(Arrays.asList(fmStatic, fmDynamic));
        dsl.setTargets(Collections.singletonList(tgt));

        TransformEngine.PreparedTransformPlan plan = engine.preparePlan(schema, dsl, null, false);
        TransformEngine.TransformContext ctx = new TransformEngine.TransformContext(null, null, null, null, null, mgr);
        GenericTypeMapper typeMapper = new GenericTypeMapper();

        TransformEngine.TransformResult r1 = engine.transformRow(
                new RowData(new Object[]{"DYNAMIC_B"}), schema, dsl, null, typeMapper, ctx, plan);
        TransformEngine.TransformResult r2 = engine.transformRow(
                new RowData(new Object[]{"DYNAMIC_B"}), schema, dsl, null, typeMapper, ctx, plan);

        assertEquals("000101", r1.getRowsByTarget().get("t_mix").get(0).getValues()[0]);
        assertEquals("000201", r1.getRowsByTarget().get("t_mix").get(0).getValues()[1]);
        assertEquals("000102", r2.getRowsByTarget().get("t_mix").get(0).getValues()[0]);
        assertEquals("000202", r2.getRowsByTarget().get("t_mix").get(0).getValues()[1]);

        // Static code extraction only finds STATIC_A, so syncToTarget(conn, null) MUST sync both STATIC_A and DYNAMIC_B
        assertEquals(Collections.singleton("STATIC_A"), TableSequenceManager.extractTableSeqCodes(dsl));

        try (Connection syncConn = DriverManager.getConnection(jdbcUrl, "sa", "")) {
            List<TableSequenceManager.SyncItemResult> synced = mgr.syncToTarget(syncConn, null);
            assertEquals(2, synced.size());
            Set<String> syncedCodes = new HashSet<String>();
            for (TableSequenceManager.SyncItemResult item : synced) {
                syncedCodes.add(item.getCode());
                assertEquals(1, item.getUpdatedRows());
            }
            assertEquals(new HashSet<String>(Arrays.asList("STATIC_A", "DYNAMIC_B")), syncedCodes);
        }

        assertEquals(102L, queryCurVal(jdbcUrl, "STATIC_A"));
        assertEquals(202L, queryCurVal(jdbcUrl, "DYNAMIC_B"));
        assertEquals(300L, queryCurVal(jdbcUrl, "UNUSED_C"));
    }

    /**
     * [P1-2 回归] 目标库 CUR_VAL 列为 VARCHAR(32) 且初始值为 '999'，发号至 1001 后调用 syncToTarget，
     * 验证库内成功更新为 '1001'（不受字典序 '999' > '1001' 干扰），且外部改为 '9999' 后单调防回退保护依然生效。
     */
    @Test
    public void testP1_2_VarcharValueColumnSyncAndAntiRollback() throws Exception {
        final String jdbcUrl = "jdbc:h2:mem:table_seq_p1_2_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1";
        try (Connection setupConn = DriverManager.getConnection(jdbcUrl, "sa", "");
             Statement st = setupConn.createStatement()) {
            st.execute("CREATE TABLE \"PUBLIC\".\"SYS_SEQ_STR\" (\"SEQ_CODE\" VARCHAR(64) PRIMARY KEY, \"CUR_VAL\" VARCHAR(32))");
            st.execute("INSERT INTO \"PUBLIC\".\"SYS_SEQ_STR\" (\"SEQ_CODE\", \"CUR_VAL\") VALUES ('ORD_STR', '999')");
            st.execute("INSERT INTO \"PUBLIC\".\"SYS_SEQ_STR\" (\"SEQ_CODE\", \"CUR_VAL\") VALUES ('NULL_STR', NULL)");
        }

        DynamicDataSourceManager dsManager = createH2DsManager(jdbcUrl);
        MigDatasource targetDs = createH2Datasource();
        TableSequenceConfig cfg = createBasicSeqConfig("SYS_SEQ_STR", TableSequenceConfig.MODE_LAST_USED);

        TableSequenceManager mgr = new TableSequenceManager(
                dsManager, targetDs, new H2Dialect(), "PUBLIC", cfg, false);

        assertEquals(1000L, mgr.nextId("ORD_STR"));
        assertEquals(1001L, mgr.nextId("ORD_STR"));
        assertEquals(1L, mgr.nextId("NULL_STR"));

        try (Connection syncConn = DriverManager.getConnection(jdbcUrl, "sa", "")) {
            List<TableSequenceManager.SyncItemResult> synced = mgr.syncToTarget(syncConn, null);
            assertEquals(2, synced.size());
            for (TableSequenceManager.SyncItemResult item : synced) {
                assertEquals(1, item.getUpdatedRows());
            }
        }
        assertEquals("1001", queryCurValString(jdbcUrl, "SYS_SEQ_STR", "ORD_STR"));
        assertEquals("1", queryCurValString(jdbcUrl, "SYS_SEQ_STR", "NULL_STR"));

        // External bump to '9999' -> monotonic guard must NOT roll back to '1001'
        try (Connection conn = DriverManager.getConnection(jdbcUrl, "sa", "");
             Statement st = conn.createStatement()) {
            st.execute("UPDATE \"PUBLIC\".\"SYS_SEQ_STR\" SET \"CUR_VAL\" = '9999' WHERE \"SEQ_CODE\" = 'ORD_STR'");
        }
        try (Connection syncConn = DriverManager.getConnection(jdbcUrl, "sa", "")) {
            List<TableSequenceManager.SyncItemResult> reSynced = mgr.syncToTarget(syncConn, Collections.singleton("ORD_STR"));
            assertEquals(1, reSynced.size());
            assertEquals(0, reSynced.get(0).getUpdatedRows());
        }
        assertEquals("9999", queryCurValString(jdbcUrl, "SYS_SEQ_STR", "ORD_STR"));
    }

    /**
     * [P1-3 回归] TableSequenceService.saveConfig 传入非法 valueMode="BOGUS"（无论 enabled=true 或 false）
     * 必须抛出 BizException，绝不被提前归一化吞掉。
     */
    @Test
    public void testP1_3_SaveConfigRejectsInvalidValueModeRegardlessOfEnabled() {
        ProjectService projectService = mock(ProjectService.class);
        MigProjectMapper projectMapper = mock(MigProjectMapper.class);
        DatasourceService datasourceService = mock(DatasourceService.class);
        DynamicDataSourceManager dsManager = mock(DynamicDataSourceManager.class);
        DialectRegistry dialectRegistry = mock(DialectRegistry.class);

        MigProject project = new MigProject();
        project.setId(1L);
        project.setTargetDsId(10L);
        project.setTargetSchema("PUBLIC");
        project.setGlobalConfigJson("{}");
        when(projectService.getById(1L)).thenReturn(project);

        TableSequenceService service = new TableSequenceService(
                projectService, projectMapper, datasourceService, dsManager, dialectRegistry, OM);

        TableSequenceConfig enabledBad = createBasicSeqConfig("SYS_SEQ_TABLE", "BOGUS");
        enabledBad.setEnabled(true);
        BizException exEnabled = assertThrows(BizException.class, () -> service.saveConfig(1L, enabledBad));
        assertTrue(exEnabled.getMessage().contains("不支持的序列数值语义"));

        TableSequenceConfig disabledBad = createBasicSeqConfig("SYS_SEQ_TABLE", "BOGUS");
        disabledBad.setEnabled(false);
        BizException exDisabled = assertThrows(BizException.class, () -> service.saveConfig(1L, disabledBad));
        assertTrue(exDisabled.getMessage().contains("不支持的序列数值语义"));

        verify(projectMapper, never()).updateById(any(MigProject.class));

        // Valid case-insensitive valueMode succeeds and normalizes
        TableSequenceConfig validCfg = createBasicSeqConfig("SYS_SEQ_TABLE", "next_value");
        validCfg.setEnabled(true);
        TableSequenceConfig saved = service.saveConfig(1L, validCfg);
        assertTrue(saved.isEnabled());
        assertEquals(TableSequenceConfig.MODE_NEXT_VALUE, saved.getValueMode());
    }

    /**
     * [P1-4 回归] 目标库序列表包含 2 条正常编码 + 1 条非整数脏行('ABC') + 1 条小数行('12.5')，
     * 验证 TableSequenceService.previewEntries 不崩溃，正常返回 2 条有效编码且 invalidRowCount == 2。
     */
    @Test
    public void testP1_4_PreviewEntriesToleratesDirtyRowsAndCountsInvalid() throws Exception {
        final String jdbcUrl = "jdbc:h2:mem:table_seq_p1_4_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1";
        try (Connection setupConn = DriverManager.getConnection(jdbcUrl, "sa", "");
             Statement st = setupConn.createStatement()) {
            st.execute("CREATE TABLE \"PUBLIC\".\"SYS_SEQ_MIXED\" (\"SEQ_CODE\" VARCHAR(64) PRIMARY KEY, \"CUR_VAL\" VARCHAR(32))");
            st.execute("INSERT INTO \"PUBLIC\".\"SYS_SEQ_MIXED\" (\"SEQ_CODE\", \"CUR_VAL\") VALUES ('GOOD_A', '100')");
            st.execute("INSERT INTO \"PUBLIC\".\"SYS_SEQ_MIXED\" (\"SEQ_CODE\", \"CUR_VAL\") VALUES ('GOOD_B', '250')");
            st.execute("INSERT INTO \"PUBLIC\".\"SYS_SEQ_MIXED\" (\"SEQ_CODE\", \"CUR_VAL\") VALUES ('DIRTY_STR', 'ABC')");
            st.execute("INSERT INTO \"PUBLIC\".\"SYS_SEQ_MIXED\" (\"SEQ_CODE\", \"CUR_VAL\") VALUES ('DIRTY_DEC', '12.5')");
        }

        ProjectService projectService = mock(ProjectService.class);
        MigProjectMapper projectMapper = mock(MigProjectMapper.class);
        DatasourceService datasourceService = mock(DatasourceService.class);
        DialectRegistry dialectRegistry = mock(DialectRegistry.class);

        MigProject project = new MigProject();
        project.setId(2L);
        project.setTargetDsId(20L);
        project.setTargetSchema("PUBLIC");
        when(projectService.getById(2L)).thenReturn(project);

        MigDatasource targetDs = createH2Datasource();
        targetDs.setId(20L);
        when(datasourceService.getEntityRaw(20L)).thenReturn(targetDs);
        when(dialectRegistry.get("H2")).thenReturn(new H2Dialect());

        DynamicDataSourceManager dsManager = createH2DsManager(jdbcUrl);
        TableSequenceService service = new TableSequenceService(
                projectService, projectMapper, datasourceService, dsManager, dialectRegistry, OM);

        TableSequenceConfig draftCfg = createBasicSeqConfig("SYS_SEQ_MIXED", TableSequenceConfig.MODE_LAST_USED);
        TableSequenceConfig.TableSequencePreviewRes res = service.previewEntries(2L, draftCfg);

        assertTrue(res.isValid());
        assertEquals(2, res.getEntries().size());
        assertEquals(2, res.getTotalCount());
        assertEquals(2, res.getInvalidRowCount());
        assertEquals("GOOD_A", res.getEntries().get(0).getCode());
        assertEquals(Long.valueOf(100L), res.getEntries().get(0).getCurrentValue());
        assertEquals(Long.valueOf(101L), res.getEntries().get(0).getNextPreview());
        assertEquals("GOOD_B", res.getEntries().get(1).getCode());
        assertEquals(Long.valueOf(250L), res.getEntries().get(1).getCurrentValue());
        assertEquals(Long.valueOf(251L), res.getEntries().get(1).getNextPreview());
        assertNotNull(res.getMessage());
        assertTrue(res.getMessage().contains("已跳过 2 条非整数异常行"));
    }

    /**
     * [P1-5 回归] McpSemanticAnalyzer.lintDsl 在项目未启用业务序列表但 DSL 含 tableSeq('BIZ_ORDER', 8) 时
     * 产生明确告警；启用并完整配置后无未配置告警。
     */
    @Test
    @SuppressWarnings("unchecked")
    public void testP1_5_LintDslChecksTableSeqProjectConfig() {
        MetadataService metadataService = mock(MetadataService.class);
        DictService dictService = mock(DictService.class);
        MappingJobService mappingJobService = mock(MappingJobService.class);
        DatasourceService datasourceService = mock(DatasourceService.class);
        DynamicDataSourceManager dsManager = mock(DynamicDataSourceManager.class);
        DialectRegistry dialectRegistry = mock(DialectRegistry.class);

        when(dictService.listDictCodesUpper(anyLong())).thenReturn(Collections.<String>emptySet());
        when(mappingJobService.listIdMappingDomains(anyLong())).thenReturn(Collections.<String>emptyList());

        TableMeta srcMeta = new TableMeta();
        srcMeta.setTableName("OLD_ORDER");
        ColumnMeta srcCol = new ColumnMeta();
        srcCol.setName("ORG_CODE");
        srcCol.setNativeType("VARCHAR(32)");
        srcCol.setNullable(true);
        srcMeta.setColumns(Collections.singletonList(srcCol));

        TableMeta tgtMeta = new TableMeta();
        tgtMeta.setTableName("NEW_ORDER");
        ColumnMeta tgtCol = new ColumnMeta();
        tgtCol.setName("ORDER_NO");
        tgtCol.setNativeType("VARCHAR(64)");
        tgtCol.setNullable(true);
        tgtMeta.setColumns(Collections.singletonList(tgtCol));

        when(metadataService.inspectTablesBatch(anyLong(), anyString(), anyList(), anyBoolean()))
                .thenAnswer(invocation -> {
                    Long dsId = invocation.getArgument(0);
                    Map<String, TableMeta> map = new HashMap<String, TableMeta>();
                    if (Long.valueOf(101L).equals(dsId)) {
                        map.put("OLD_ORDER", srcMeta);
                    } else {
                        map.put("NEW_ORDER", tgtMeta);
                    }
                    return map;
                });

        McpSemanticAnalyzer analyzer = new McpSemanticAnalyzer(
                metadataService, dictService, mappingJobService, datasourceService, dsManager, dialectRegistry);

        MappingJobDsl dsl = new MappingJobDsl();
        MappingJobDsl.SourceSpec src = new MappingJobDsl.SourceSpec();
        src.setMode("SINGLE");
        MappingJobDsl.TableRef base = new MappingJobDsl.TableRef();
        base.setAlias("t0");
        base.setTable("OLD_ORDER");
        src.setBaseTable(base);
        dsl.setSource(src);

        MappingJobDsl.ContextVarSpec cv = new MappingJobDsl.ContextVarSpec();
        cv.setName("orderNo");
        cv.setExpr("tableSeq('BIZ_ORDER', 8)");
        dsl.setContextVars(Collections.singletonList(cv));

        MappingJobDsl.TargetTableSpec tgt = new MappingJobDsl.TargetTableSpec();
        tgt.setTargetId("t1");
        tgt.setTable("NEW_ORDER");
        MappingJobDsl.FieldMappingSpec fm = new MappingJobDsl.FieldMappingSpec();
        fm.setTargetCol("ORDER_NO");
        fm.setMode("EXPR");
        fm.setExpr("$ctx.orderNo");
        tgt.setFieldMappings(Collections.singletonList(fm));
        dsl.setTargets(Collections.singletonList(tgt));

        // Case 1: project has NOT enabled table sequence -> warning MUST be emitted
        MigProject disabledProj = new MigProject();
        disabledProj.setId(3L);
        disabledProj.setSourceDsId(101L);
        disabledProj.setTargetDsId(202L);
        disabledProj.setSourceSchema("PUBLIC");
        disabledProj.setTargetSchema("PUBLIC");
        disabledProj.setGlobalConfigJson("{}");

        Map<String, Object> reportDisabled = analyzer.lintDsl(disabledProj, dsl);
        List<String> warnsDisabled = (List<String>) reportDisabled.get("warnings");
        assertNotNull(warnsDisabled);
        boolean foundUnconfiguredWarn = false;
        for (String w : warnsDisabled) {
            if (w.contains("tableSeq") && w.contains("尚未启用并配置「业务序列表」")) {
                foundUnconfiguredWarn = true;
                break;
            }
        }
        assertTrue(foundUnconfiguredWarn, "Expected unconfigured tableSeq warning, got: " + warnsDisabled);

        // Case 2: project HAS enabled & configured table sequence -> NO unconfigured warning
        TableSequenceConfig enabledCfg = createBasicSeqConfig("SYS_SEQ_TABLE", TableSequenceConfig.MODE_LAST_USED);
        MigProject enabledProj = new MigProject();
        enabledProj.setId(3L);
        enabledProj.setSourceDsId(101L);
        enabledProj.setTargetDsId(202L);
        enabledProj.setSourceSchema("PUBLIC");
        enabledProj.setTargetSchema("PUBLIC");
        enabledProj.setGlobalConfigJson(TableSequenceConfig.mergeIntoGlobalConfigJson("{}", enabledCfg, OM));

        Map<String, Object> reportEnabled = analyzer.lintDsl(enabledProj, dsl);
        List<String> warnsEnabled = (List<String>) reportEnabled.get("warnings");
        assertNotNull(warnsEnabled);
        for (String w : warnsEnabled) {
            assertFalse(w.contains("尚未启用并配置「业务序列表」"),
                    "Should not emit unconfigured tableSeq warning when enabled, got: " + w);
        }
    }

    /**
     * [P2-1 回归] 负数发号左补零、非法补零宽度（'abc'/8.5/-1/65）抛出清晰中文异常、
     * Long.MAX_VALUE 溢出抛 BizException、NULL 初始值在 LAST_USED 与 NEXT_VALUE 下首条均为 1。
     */
    @Test
    public void testP2_1_NegativePaddingInvalidWidthOverflowAndNullInitialValue() throws Exception {
        TransformEngine engine = new TransformEngine(new SnowflakeIdGenerator(1L));

        // 1) Negative value left-padding: -5 padded to 8 -> "-0000005" (NOT "000000-5"), Long.MIN_VALUE safe
        TransformEngine.TableSequenceProvider negProvider = new TransformEngine.TableSequenceProvider() {
            @Override
            public long nextId(String seqCode) {
                if ("MIN_VAL".equals(seqCode)) {
                    return Long.MIN_VALUE;
                }
                if ("NEG_EXACT".equals(seqCode)) {
                    return -12345678L;
                }
                return -5L;
            }
        };

        List<TransformEngine.ExprEvalItem> negRes = engine.evalExpressionSandbox(
                "tableSeq('NEG', 8)", "EXPR",
                Collections.singletonList(Collections.<String, Object>emptyMap()),
                Collections.<String, Map<String, String>>emptyMap(),
                null, null, null, null, negProvider);
        assertTrue(negRes.get(0).isOk());
        assertEquals("-0000005", negRes.get(0).getValue());

        List<TransformEngine.ExprEvalItem> negExact = engine.evalExpressionSandbox(
                "tableSeq('NEG_EXACT', 8)", "EXPR",
                Collections.singletonList(Collections.<String, Object>emptyMap()),
                Collections.<String, Map<String, String>>emptyMap(),
                null, null, null, null, negProvider);
        assertTrue(negExact.get(0).isOk());
        assertEquals("-12345678", negExact.get(0).getValue());

        List<TransformEngine.ExprEvalItem> minVal = engine.evalExpressionSandbox(
                "tableSeq('MIN_VAL', 25)", "EXPR",
                Collections.singletonList(Collections.<String, Object>emptyMap()),
                Collections.<String, Map<String, String>>emptyMap(),
                null, null, null, null, negProvider);
        assertTrue(minVal.get(0).isOk());
        assertEquals("-000009223372036854775808", minVal.get(0).getValue());

        // 2) Invalid pad widths: 'abc', 8.5, -1, 65 -> clear Chinese error message
        List<String> invalidWidthExprs = Arrays.asList(
                "tableSeq('NEG', 'abc')",
                "tableSeq('NEG', 8.5)",
                "tableSeq('NEG', -1)",
                "tableSeq('NEG', 65)"
        );
        for (String expr : invalidWidthExprs) {
            List<TransformEngine.ExprEvalItem> items = engine.evalExpressionSandbox(
                    expr, "EXPR",
                    Collections.singletonList(Collections.<String, Object>emptyMap()),
                    Collections.<String, Map<String, String>>emptyMap(),
                    null, null, null, null, negProvider);
            assertEquals(1, items.size());
            assertFalse(items.get(0).isOk(), "Expected failure for expr: " + expr);
            assertNotNull(items.get(0).getError());
            assertTrue(items.get(0).getError().contains("tableSeq 补零宽度必须是 0..64 之间的整数"),
                    "Unexpected error for " + expr + ": " + items.get(0).getError());
        }

        // 3) Long.MAX_VALUE overflow & NULL initial value in both LAST_USED and NEXT_VALUE modes
        final String jdbcUrl = "jdbc:h2:mem:table_seq_p2_1_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1";
        try (Connection setupConn = DriverManager.getConnection(jdbcUrl, "sa", "");
             Statement st = setupConn.createStatement()) {
            st.execute("CREATE TABLE \"PUBLIC\".\"SYS_SEQ_EDGE\" (\"SEQ_CODE\" VARCHAR(64) PRIMARY KEY, \"CUR_VAL\" BIGINT)");
            st.execute("INSERT INTO \"PUBLIC\".\"SYS_SEQ_EDGE\" (\"SEQ_CODE\", \"CUR_VAL\") VALUES ('MAX_CODE', " + Long.MAX_VALUE + ")");
            st.execute("INSERT INTO \"PUBLIC\".\"SYS_SEQ_EDGE\" (\"SEQ_CODE\", \"CUR_VAL\") VALUES ('NEAR_MAX', " + (Long.MAX_VALUE - 1L) + ")");
            st.execute("INSERT INTO \"PUBLIC\".\"SYS_SEQ_EDGE\" (\"SEQ_CODE\", \"CUR_VAL\") VALUES ('NULL_LAST', NULL)");
            st.execute("INSERT INTO \"PUBLIC\".\"SYS_SEQ_EDGE\" (\"SEQ_CODE\", \"CUR_VAL\") VALUES ('NULL_NEXT', NULL)");
        }

        DynamicDataSourceManager dsManager = createH2DsManager(jdbcUrl);
        MigDatasource targetDs = createH2Datasource();

        TableSequenceManager lastUsedMgr = new TableSequenceManager(
                dsManager, targetDs, new H2Dialect(), "PUBLIC",
                createBasicSeqConfig("SYS_SEQ_EDGE", TableSequenceConfig.MODE_LAST_USED), false);

        // Overflow at Long.MAX_VALUE throws BizException
        BizException maxEx = assertThrows(BizException.class, () -> lastUsedMgr.nextId("MAX_CODE"));
        assertTrue(maxEx.getMessage().contains("Long 最大值"));

        assertEquals(Long.MAX_VALUE, lastUsedMgr.nextId("NEAR_MAX"));
        BizException nearMaxEx = assertThrows(BizException.class, () -> lastUsedMgr.nextId("NEAR_MAX"));
        assertTrue(nearMaxEx.getMessage().contains("Long 最大值"));

        // NULL initial value in LAST_USED mode -> first ID is 1, second is 2, sync back is 2
        assertEquals(1L, lastUsedMgr.nextId("NULL_LAST"));
        assertEquals(2L, lastUsedMgr.nextId("NULL_LAST"));
        try (Connection syncConn = DriverManager.getConnection(jdbcUrl, "sa", "")) {
            lastUsedMgr.syncToTarget(syncConn, Collections.singleton("NULL_LAST"));
        }
        assertEquals(2L, queryCurValFromTable(jdbcUrl, "SYS_SEQ_EDGE", "NULL_LAST"));

        // NULL initial value in NEXT_VALUE mode -> first ID is 1, second is 2, sync back is 3
        TableSequenceManager nextValMgr = new TableSequenceManager(
                dsManager, targetDs, new H2Dialect(), "PUBLIC",
                createBasicSeqConfig("SYS_SEQ_EDGE", TableSequenceConfig.MODE_NEXT_VALUE), false);
        assertEquals(1L, nextValMgr.nextId("NULL_NEXT"));
        assertEquals(2L, nextValMgr.nextId("NULL_NEXT"));
        try (Connection syncConn = DriverManager.getConnection(jdbcUrl, "sa", "")) {
            nextValMgr.syncToTarget(syncConn, Collections.singleton("NULL_NEXT"));
        }
        assertEquals(3L, queryCurValFromTable(jdbcUrl, "SYS_SEQ_EDGE", "NULL_NEXT"));
    }

    /**
     * [P2-2 回归] 多编码（4 个不同 seqCode × 80ms 模拟延迟）并发冷启动验证并行完成
     * （显著小于 4×80ms=320ms 串行耗时，且并发度 > 1）。
     */
    @Test
    public void testP2_2_MultiCodeColdStartLoadsConcurrently() throws Exception {
        final String jdbcUrl = "jdbc:h2:mem:table_seq_p2_2_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1";
        try (Connection setupConn = DriverManager.getConnection(jdbcUrl, "sa", "");
             Statement st = setupConn.createStatement()) {
            st.execute("CREATE TABLE \"PUBLIC\".\"SYS_SEQ_CONC\" (\"SEQ_CODE\" VARCHAR(64) PRIMARY KEY, \"CUR_VAL\" BIGINT)");
            st.execute("INSERT INTO \"PUBLIC\".\"SYS_SEQ_CONC\" (\"SEQ_CODE\", \"CUR_VAL\") VALUES ('CODE_1', 10)");
            st.execute("INSERT INTO \"PUBLIC\".\"SYS_SEQ_CONC\" (\"SEQ_CODE\", \"CUR_VAL\") VALUES ('CODE_2', 20)");
            st.execute("INSERT INTO \"PUBLIC\".\"SYS_SEQ_CONC\" (\"SEQ_CODE\", \"CUR_VAL\") VALUES ('CODE_3', 30)");
            st.execute("INSERT INTO \"PUBLIC\".\"SYS_SEQ_CONC\" (\"SEQ_CODE\", \"CUR_VAL\") VALUES ('CODE_4', 40)");
        }

        final AtomicInteger inFlight = new AtomicInteger(0);
        final AtomicInteger maxInFlight = new AtomicInteger(0);
        final CountDownLatch allEntered = new CountDownLatch(4);

        DynamicDataSourceManager slowDsManager = new DynamicDataSourceManager(null, null, null, null, null) {
            @Override
            public Connection getConnection(MigDatasource ds) {
                int current = inFlight.incrementAndGet();
                while (true) {
                    int prevMax = maxInFlight.get();
                    if (current <= prevMax || maxInFlight.compareAndSet(prevMax, current)) {
                        break;
                    }
                }
                allEntered.countDown();
                try {
                    Thread.sleep(80L);
                    return DriverManager.getConnection(jdbcUrl, "sa", "");
                } catch (Exception ex) {
                    throw new RuntimeException(ex);
                } finally {
                    inFlight.decrementAndGet();
                }
            }
        };

        final TableSequenceManager mgr = new TableSequenceManager(
                slowDsManager, createH2Datasource(), new H2Dialect(), "PUBLIC",
                createBasicSeqConfig("SYS_SEQ_CONC", TableSequenceConfig.MODE_LAST_USED), false);

        final List<String> codes = Arrays.asList("CODE_1", "CODE_2", "CODE_3", "CODE_4");
        final CountDownLatch startGate = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Future<Long>> futures = new ArrayList<Future<Long>>();
            for (final String code : codes) {
                futures.add(pool.submit(new Callable<Long>() {
                    @Override
                    public Long call() throws Exception {
                        startGate.await(5, TimeUnit.SECONDS);
                        return Long.valueOf(mgr.nextId(code));
                    }
                }));
            }
            long startNs = System.nanoTime();
            startGate.countDown();

            assertTrue(allEntered.await(2, TimeUnit.SECONDS), "All 4 distinct codes should enter DB load concurrently");
            assertEquals(Long.valueOf(11L), futures.get(0).get(5, TimeUnit.SECONDS));
            assertEquals(Long.valueOf(21L), futures.get(1).get(5, TimeUnit.SECONDS));
            assertEquals(Long.valueOf(31L), futures.get(2).get(5, TimeUnit.SECONDS));
            assertEquals(Long.valueOf(41L), futures.get(3).get(5, TimeUnit.SECONDS));
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);

            assertTrue(maxInFlight.get() >= 2,
                    "Expected concurrent cold-start DB loads across distinct codes, maxInFlight=" + maxInFlight.get());
            assertTrue(elapsedMs < 280L,
                    "Expected parallel cold-start significantly faster than 4x80ms (320ms), actual=" + elapsedMs + "ms");
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * [P2-3 回归] TableSequenceConfig JSON 序列化结果不包含 "nextValueMode" 多余属性。
     */
    @Test
    public void testP2_3_TableSequenceConfigJsonExcludesNextValueMode() throws Exception {
        TableSequenceConfig cfg = createBasicSeqConfig("SYS_SEQ_TABLE", TableSequenceConfig.MODE_NEXT_VALUE);
        String json = OM.writeValueAsString(cfg);
        assertFalse(json.contains("nextValueMode"), "Serialized JSON must not contain nextValueMode: " + json);

        JsonNode tree = OM.readTree(json);
        assertFalse(tree.has("nextValueMode"));
        assertTrue(tree.get("enabled").asBoolean());
        assertEquals("SYS_SEQ_TABLE", tree.get("tableName").asText());
        assertEquals("SEQ_CODE", tree.get("codeColumn").asText());
        assertEquals("CUR_VAL", tree.get("valueColumn").asText());
        assertEquals(TableSequenceConfig.MODE_NEXT_VALUE, tree.get("valueMode").asText());
        assertTrue(tree.get("autoSync").asBoolean());
        assertFalse(tree.has("hasPrefixColumn"));
        assertFalse(tree.has("hasLengthColumn"));
    }

    /**
     * 前缀列（prefixColumn）+ 编码位数列（lengthColumn）全链路测试：
     * - tableSeq('ORDER_NO') 自动拼接静态前缀 + 按编码位数左补零（如 1 -> ORD000001，500 -> ORD000500）
     * - 仅位数无前缀（000001）、仅前缀无位数（HT-10）、位数溢出不截断（X1000）
     * - tableSeq('ORDER_NO', 8) 覆盖补零位数且保留表内静态前缀
     * - 迁完回写仅更新纯数字当前值列，不改动前缀列和位数列
     * - 预览接口正确返回 prefix / codeLength / formattedNextPreview 并跳过非法位数行
     */
    @Test
    public void testPrefixAndLengthColumnsFormattingPreviewAndSync() throws Exception {
        final String jdbcUrl = "jdbc:h2:mem:table_seq_prefix_len_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1";
        try (Connection setupConn = DriverManager.getConnection(jdbcUrl, "sa", "");
             Statement st = setupConn.createStatement()) {
            st.execute("CREATE TABLE \"PUBLIC\".\"SYS_SEQ_FMT\" ("
                    + "\"SEQ_CODE\" VARCHAR(64) PRIMARY KEY, "
                    + "\"CUR_VAL\" BIGINT, "
                    + "\"SEQ_PREFIX\" VARCHAR(32), "
                    + "\"SEQ_LEN\" VARCHAR(16))");
            st.execute("INSERT INTO \"PUBLIC\".\"SYS_SEQ_FMT\" VALUES ('ORDER_NO', 0, 'ORD', '6')");
            st.execute("INSERT INTO \"PUBLIC\".\"SYS_SEQ_FMT\" VALUES ('ORDER_500', 499, 'ORD', '6')");
            st.execute("INSERT INTO \"PUBLIC\".\"SYS_SEQ_FMT\" VALUES ('ONLY_LEN', 0, NULL, '6')");
            st.execute("INSERT INTO \"PUBLIC\".\"SYS_SEQ_FMT\" VALUES ('ONLY_PREFIX', 9, 'HT-', NULL)");
            st.execute("INSERT INTO \"PUBLIC\".\"SYS_SEQ_FMT\" VALUES ('OVERFLOW_LEN', 999, 'X', '3')");
            st.execute("INSERT INTO \"PUBLIC\".\"SYS_SEQ_FMT\" VALUES ('PLAIN_NUM', 10, NULL, '0')");
            st.execute("INSERT INTO \"PUBLIC\".\"SYS_SEQ_FMT\" VALUES ('BAD_LEN', 1, 'ERR', 'abc')");
        }

        TableSequenceConfig cfg = createBasicSeqConfig("SYS_SEQ_FMT", TableSequenceConfig.MODE_LAST_USED);
        cfg.setPrefixColumn("SEQ_PREFIX");
        cfg.setLengthColumn("SEQ_LEN");

        // Config merge & restore preserves prefixColumn and lengthColumn
        String merged = TableSequenceConfig.mergeIntoGlobalConfigJson("{}", cfg, OM);
        TableSequenceConfig restored = TableSequenceConfig.fromGlobalConfigJson(merged, OM);
        assertEquals("SEQ_PREFIX", restored.getPrefixColumn());
        assertEquals("SEQ_LEN", restored.getLengthColumn());

        // Unsafe prefix/length identifiers rejected
        TableSequenceConfig badPrefix = createBasicSeqConfig("SYS_SEQ_FMT", TableSequenceConfig.MODE_LAST_USED);
        badPrefix.setPrefixColumn("SEQ_PREFIX; DROP TABLE X");
        assertThrows(BizException.class, badPrefix::validateForUse);

        TableSequenceConfig badLen = createBasicSeqConfig("SYS_SEQ_FMT", TableSequenceConfig.MODE_LAST_USED);
        badLen.setLengthColumn("SEQ_LEN -- comment");
        assertThrows(BizException.class, badLen::validateForUse);

        DynamicDataSourceManager dsManager = createH2DsManager(jdbcUrl);
        MigDatasource targetDs = createH2Datasource();
        TableSequenceManager mgr = new TableSequenceManager(
                dsManager, targetDs, new H2Dialect(), "PUBLIC", restored, false);
        TransformEngine engine = new TransformEngine(new SnowflakeIdGenerator(1L));

        List<Map<String, Object>> oneRow = Collections.singletonList(Collections.<String, Object>emptyMap());
        Map<String, Map<String, String>> noDicts = Collections.emptyMap();

        // 1) prefix='ORD', len=6, val=1 -> ORD000001
        TransformEngine.ExprEvalItem r1 = engine.evalExpressionSandbox(
                "tableSeq('ORDER_NO')", "EXPR", oneRow, noDicts, null, null, null, null, mgr).get(0);
        assertTrue(r1.isOk(), r1.getError());
        assertEquals("ORD000001", r1.getValue());

        // 2) 2-arg override width=8 still keeps table prefix='ORD' -> ORD00000002
        TransformEngine.ExprEvalItem r2 = engine.evalExpressionSandbox(
                "tableSeq('ORDER_NO', 8)", "EXPR", oneRow, noDicts, null, null, null, null, mgr).get(0);
        assertTrue(r2.isOk(), r2.getError());
        assertEquals("ORD00000002", r2.getValue());

        // 3) prefix='ORD', len=6, val=500 -> ORD000500
        TransformEngine.ExprEvalItem r500 = engine.evalExpressionSandbox(
                "tableSeq('ORDER_500')", "EXPR", oneRow, noDicts, null, null, null, null, mgr).get(0);
        assertTrue(r500.isOk(), r500.getError());
        assertEquals("ORD000500", r500.getValue());

        // 4) only length=6, no prefix -> 000001
        TransformEngine.ExprEvalItem rOnlyLen = engine.evalExpressionSandbox(
                "tableSeq('ONLY_LEN')", "EXPR", oneRow, noDicts, null, null, null, null, mgr).get(0);
        assertTrue(rOnlyLen.isOk(), rOnlyLen.getError());
        assertEquals("000001", rOnlyLen.getValue());

        // 5) only prefix='HT-', no length -> HT-10
        TransformEngine.ExprEvalItem rOnlyPrefix = engine.evalExpressionSandbox(
                "tableSeq('ONLY_PREFIX')", "EXPR", oneRow, noDicts, null, null, null, null, mgr).get(0);
        assertTrue(rOnlyPrefix.isOk(), rOnlyPrefix.getError());
        assertEquals("HT-10", rOnlyPrefix.getValue());

        // 6) overflow length=3, val=1000 -> X1000 (no truncation)
        TransformEngine.ExprEvalItem rOverflow = engine.evalExpressionSandbox(
                "tableSeq('OVERFLOW_LEN')", "EXPR", oneRow, noDicts, null, null, null, null, mgr).get(0);
        assertTrue(rOverflow.isOk(), rOverflow.getError());
        assertEquals("X1000", rOverflow.getValue());

        // 7) plain num (prefix=NULL, len=0) -> 11
        TransformEngine.ExprEvalItem rPlain = engine.evalExpressionSandbox(
                "tableSeq('PLAIN_NUM')", "EXPR", oneRow, noDicts, null, null, null, null, mgr).get(0);
        assertTrue(rPlain.isOk(), rPlain.getError());
        assertEquals("11", rPlain.getValue());

        // 8) invalid length in LIVE mode fails fast
        assertThrows(BizException.class, () -> mgr.nextAllocation("BAD_LEN"));

        // 9) syncToTarget updates ONLY numeric CUR_VAL, keeping SEQ_PREFIX & SEQ_LEN intact
        try (Connection syncConn = DriverManager.getConnection(jdbcUrl, "sa", "")) {
            List<TableSequenceManager.SyncItemResult> synced = mgr.syncToTarget(syncConn, null);
            assertEquals(6, synced.size());
        }
        assertEquals(2L, queryCurValFromTable(jdbcUrl, "SYS_SEQ_FMT", "ORDER_NO"));
        assertEquals(500L, queryCurValFromTable(jdbcUrl, "SYS_SEQ_FMT", "ORDER_500"));
        try (Connection checkConn = DriverManager.getConnection(jdbcUrl, "sa", "");
             PreparedStatement ps = checkConn.prepareStatement(
                     "SELECT \"SEQ_PREFIX\", \"SEQ_LEN\" FROM \"PUBLIC\".\"SYS_SEQ_FMT\" WHERE \"SEQ_CODE\" = 'ORDER_NO'");
             ResultSet rs = ps.executeQuery()) {
            assertTrue(rs.next());
            assertEquals("ORD", rs.getString(1));
            assertEquals("6", rs.getString(2));
        }

        // 10) previewEntries returns prefix, codeLength, formattedNextPreview and skips BAD_LEN row
        ProjectService projectService = mock(ProjectService.class);
        MigProjectMapper projectMapper = mock(MigProjectMapper.class);
        DatasourceService datasourceService = mock(DatasourceService.class);
        DialectRegistry dialectRegistry = mock(DialectRegistry.class);
        MigProject project = new MigProject();
        project.setId(9L);
        project.setTargetDsId(90L);
        project.setTargetSchema("PUBLIC");
        when(projectService.getById(9L)).thenReturn(project);
        when(datasourceService.getEntityRaw(90L)).thenReturn(targetDs);
        when(dialectRegistry.get("H2")).thenReturn(new H2Dialect());

        TableSequenceService service = new TableSequenceService(
                projectService, projectMapper, datasourceService, dsManager, dialectRegistry, OM);
        TableSequenceConfig.TableSequencePreviewRes preview = service.previewEntries(9L, restored);
        assertTrue(preview.isValid());
        assertEquals("SEQ_PREFIX", preview.getPrefixColumn());
        assertEquals("SEQ_LEN", preview.getLengthColumn());
        assertEquals(6, preview.getEntries().size());
        assertEquals(1, preview.getInvalidRowCount());

        Map<String, TableSequenceConfig.TableSequenceEntry> byCode = new HashMap<String, TableSequenceConfig.TableSequenceEntry>();
        for (TableSequenceConfig.TableSequenceEntry e : preview.getEntries()) {
            byCode.put(e.getCode(), e);
        }
        // ORDER_NO was synced to 2 -> next preview is ORD000003
        assertEquals("ORD", byCode.get("ORDER_NO").getPrefix());
        assertEquals(Integer.valueOf(6), byCode.get("ORDER_NO").getCodeLength());
        assertEquals("ORD000003", byCode.get("ORDER_NO").getFormattedNextPreview());
        // ORDER_500 was synced to 500 -> next preview is ORD000501
        assertEquals("ORD000501", byCode.get("ORDER_500").getFormattedNextPreview());
        // ONLY_LEN was synced to 1 -> next preview is 000002
        assertEquals("000002", byCode.get("ONLY_LEN").getFormattedNextPreview());
        // ONLY_PREFIX was synced to 10 -> next preview is HT-11
        assertEquals("HT-11", byCode.get("ONLY_PREFIX").getFormattedNextPreview());

        // 11) Empty draft object ({}) falls back to saved project globalConfigJson cleanly
        project.setGlobalConfigJson(TableSequenceConfig.mergeIntoGlobalConfigJson("{}", restored, OM));
        TableSequenceConfig.TableSequencePreviewRes fallbackPreview =
                service.previewEntries(9L, new TableSequenceConfig());
        assertTrue(fallbackPreview.isValid());
        assertEquals(6, fallbackPreview.getEntries().size());
        assertEquals("SEQ_PREFIX", fallbackPreview.getPrefixColumn());
        assertEquals("SEQ_LEN", fallbackPreview.getLengthColumn());
    }

    /**
     * [P2-02 回归] TableSequenceConfig 带未知/扩展字段的 JSON 反序列化保持 100% 兼容。
     */
    @Test
    public void testP2_02_UnknownFieldsDeserializationCompatible() throws Exception {
        String rawJson = "{\"enabled\":true,\"schema\":\"PUBLIC\",\"tableName\":\"SYS_SEQ_TABLE\","
                + "\"codeColumn\":\"SEQ_CODE\",\"valueColumn\":\"CUR_VAL\","
                + "\"prefixColumn\":\"SEQ_PREFIX\",\"lengthColumn\":\"SEQ_LEN\","
                + "\"valueMode\":\"NEXT_VALUE\",\"autoSync\":false,"
                + "\"nextValueMode\":true,\"legacyFlag\":\"v1\",\"futureExt\":{\"k\":1}}";
        TableSequenceConfig direct = OM.readValue(rawJson, TableSequenceConfig.class);
        assertNotNull(direct);
        assertTrue(direct.isEnabled());
        assertEquals("SYS_SEQ_TABLE", direct.getTableName());
        assertEquals("SEQ_CODE", direct.getCodeColumn());
        assertEquals("CUR_VAL", direct.getValueColumn());
        assertEquals("SEQ_PREFIX", direct.getPrefixColumn());
        assertEquals("SEQ_LEN", direct.getLengthColumn());
        assertEquals(TableSequenceConfig.MODE_NEXT_VALUE, direct.normalizedValueMode());
        assertFalse(direct.isAutoSync());

        String globalJson = "{\"tableSequence\":" + rawJson + ",\"otherKey\":123}";
        TableSequenceConfig fromGlobal = TableSequenceConfig.fromGlobalConfigJson(globalJson, OM);
        assertTrue(fromGlobal.isEnabled());
        assertEquals("SYS_SEQ_TABLE", fromGlobal.getTableName());
        assertEquals(TableSequenceConfig.MODE_NEXT_VALUE, fromGlobal.getValueMode());
    }

    /**
     * [P2-14 & P3-01 回归] 重名列拦截（忽略大小写）、预览 SQL 显式别名防 Duplicate column name、
     * 局部草稿（仅 schema/prefixColumn/lengthColumn 无 tableName）自动合并已保存配置。
     */
    @Test
    public void testP2_14_DuplicateColumnRejectedExplicitAliasAndPartialDraftMerge() throws Exception {
        // 1) Duplicate columns rejected (case-insensitive) across validateForUse / saveConfig / previewEntries
        TableSequenceConfig dupCodeVal = createBasicSeqConfig("SYS_SEQ_ALIAS", TableSequenceConfig.MODE_LAST_USED);
        dupCodeVal.setValueColumn("seq_code");
        BizException ex1 = assertThrows(BizException.class, dupCodeVal::validateForUse);
        assertTrue(ex1.getMessage().contains("不能选择同一个字段"), ex1.getMessage());

        TableSequenceConfig dupPrefixLen = createBasicSeqConfig("SYS_SEQ_ALIAS", TableSequenceConfig.MODE_LAST_USED);
        dupPrefixLen.setPrefixColumn("SEQ_PREFIX");
        dupPrefixLen.setLengthColumn("seq_prefix");
        BizException ex2 = assertThrows(BizException.class, dupPrefixLen::validateForUse);
        assertTrue(ex2.getMessage().contains("不能选择同一个字段"), ex2.getMessage());

        final String jdbcUrl = "jdbc:h2:mem:table_seq_p2_14_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1";
        try (Connection setupConn = DriverManager.getConnection(jdbcUrl, "sa", "");
             Statement st = setupConn.createStatement()) {
            st.execute("CREATE TABLE \"PUBLIC\".\"SYS_SEQ_ALIAS\" ("
                    + "\"SEQ_CODE\" VARCHAR(64) PRIMARY KEY, "
                    + "\"CUR_VAL\" BIGINT, "
                    + "\"SEQ_PREFIX\" VARCHAR(32), "
                    + "\"SEQ_PREFIX_ALT\" VARCHAR(32), "
                    + "\"SEQ_LEN\" VARCHAR(16))");
            st.execute("INSERT INTO \"PUBLIC\".\"SYS_SEQ_ALIAS\" VALUES ('ORD', 10, 'P1-', 'ALT-', '6')");
        }

        ProjectService projectService = mock(ProjectService.class);
        MigProjectMapper projectMapper = mock(MigProjectMapper.class);
        DatasourceService datasourceService = mock(DatasourceService.class);
        DialectRegistry dialectRegistry = mock(DialectRegistry.class);

        TableSequenceConfig savedCfg = createBasicSeqConfig("SYS_SEQ_ALIAS", TableSequenceConfig.MODE_LAST_USED);
        savedCfg.setPrefixColumn("SEQ_PREFIX");
        savedCfg.setLengthColumn("SEQ_LEN");

        MigProject project = new MigProject();
        project.setId(21L);
        project.setTargetDsId(210L);
        project.setTargetSchema("PUBLIC");
        project.setGlobalConfigJson(TableSequenceConfig.mergeIntoGlobalConfigJson("{}", savedCfg, OM));
        when(projectService.getById(21L)).thenReturn(project);

        MigDatasource targetDs = createH2Datasource();
        targetDs.setId(210L);
        when(datasourceService.getEntityRaw(210L)).thenReturn(targetDs);

        final List<String> capturedSqls = new ArrayList<String>();
        final H2Dialect h2 = new H2Dialect();
        DbDialect capturingDialect = new DbDialect() {
            @Override public String dbType() { return h2.dbType(); }
            @Override public com.company.migrator.spi.model.DialectDescriptor descriptor() { return h2.descriptor(); }
            @Override public com.company.migrator.spi.MetadataInspector metadataInspector() { return h2.metadataInspector(); }
            @Override public com.company.migrator.spi.TypeMapper typeMapper() { return h2.typeMapper(); }
            @Override public com.company.migrator.spi.SplitStrategy splitStrategy() { return h2.splitStrategy(); }
            @Override public com.company.migrator.spi.BulkWriter bulkWriter() { return h2.bulkWriter(); }
            @Override public com.company.migrator.spi.LifecycleHook lifecycleHook() { return h2.lifecycleHook(); }
            @Override public com.company.migrator.spi.SqlQuoter sqlQuoter() {
                final com.company.migrator.spi.SqlQuoter delegate = h2.sqlQuoter();
                return new com.company.migrator.spi.SqlQuoter() {
                    @Override public String quoteIdentifier(String identifier) { return delegate.quoteIdentifier(identifier); }
                    @Override public String qualifyTable(String schema, String table) { return delegate.qualifyTable(schema, table); }
                    @Override public String validationQuery() { return delegate.validationQuery(); }
                    @Override public String wrapLimit(String baseSql, int limit) {
                        capturedSqls.add(baseSql);
                        return delegate.wrapLimit(baseSql, limit);
                    }
                };
            }
        };
        when(dialectRegistry.get("H2")).thenReturn(capturingDialect);

        TableSequenceService service = new TableSequenceService(
                projectService, projectMapper, datasourceService, createH2DsManager(jdbcUrl), dialectRegistry, OM);

        // saveConfig rejects duplicate columns even when disabled
        TableSequenceConfig disabledDup = createBasicSeqConfig("SYS_SEQ_ALIAS", TableSequenceConfig.MODE_LAST_USED);
        disabledDup.setEnabled(false);
        disabledDup.setLengthColumn("CUR_VAL");
        assertThrows(BizException.class, () -> service.saveConfig(21L, disabledDup));
        verify(projectMapper, never()).updateById(any(MigProject.class));

        // previewEntries rejects duplicate columns
        assertThrows(BizException.class, () -> service.previewEntries(21L, dupPrefixLen));

        // Partial draft (only prefixColumn set, tableName is null) merges with saved config cleanly
        TableSequenceConfig partialDraft = new TableSequenceConfig();
        partialDraft.setPrefixColumn("SEQ_PREFIX_ALT");
        TableSequenceConfig.TableSequencePreviewRes partialRes = service.previewEntries(21L, partialDraft);
        assertTrue(partialRes.isValid(), partialRes.getMessage());
        assertEquals("SYS_SEQ_ALIAS", partialRes.getTableName());
        assertEquals("SEQ_PREFIX_ALT", partialRes.getPrefixColumn());
        assertEquals("SEQ_LEN", partialRes.getLengthColumn());
        assertEquals(1, partialRes.getEntries().size());
        assertEquals("ALT-000011", partialRes.getEntries().get(0).getFormattedNextPreview());

        // Verify explicit non-conflicting column aliases in SELECT SQL
        assertFalse(capturedSqls.isEmpty());
        String previewSql = capturedSqls.get(capturedSqls.size() - 1);
        assertTrue(previewSql.contains("_mig_seq_code"), previewSql);
        assertTrue(previewSql.contains("_mig_seq_val"), previewSql);
        assertTrue(previewSql.contains("_mig_seq_prefix"), previewSql);
        assertTrue(previewSql.contains("_mig_seq_len"), previewSql);
    }

    /**
     * [P3-01 回归] 区分统计 invalidValueRowCount / invalidLengthRowCount、准确提示文案，
     * 并验证前置脏行存在时仍能准确读取 200 条有效编码并正确上报 truncated = true。
     */
    @Test
    public void testP3_01_InvalidValueAndLengthCountsAndLeadingDirtyRowsTruncation() throws Exception {
        final String jdbcUrl = "jdbc:h2:mem:table_seq_p3_01_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1";
        try (Connection setupConn = DriverManager.getConnection(jdbcUrl, "sa", "");
             Statement st = setupConn.createStatement()) {
            st.execute("CREATE TABLE \"PUBLIC\".\"SYS_SEQ_STATS\" ("
                    + "\"SEQ_CODE\" VARCHAR(64) PRIMARY KEY, "
                    + "\"CUR_VAL\" VARCHAR(32), "
                    + "\"SEQ_LEN\" VARCHAR(16))");
            st.execute("INSERT INTO \"PUBLIC\".\"SYS_SEQ_STATS\" VALUES ('GOOD_1', '10', '6')");
            st.execute("INSERT INTO \"PUBLIC\".\"SYS_SEQ_STATS\" VALUES ('BAD_VAL', 'NOT_INT', '6')");
            st.execute("INSERT INTO \"PUBLIC\".\"SYS_SEQ_STATS\" VALUES ('BAD_LEN', '20', '99')");

            st.execute("CREATE TABLE \"PUBLIC\".\"SYS_SEQ_TRUNC\" ("
                    + "\"SEQ_CODE\" VARCHAR(64) PRIMARY KEY, "
                    + "\"CUR_VAL\" VARCHAR(32))");
            for (int i = 1; i <= 5; i++) {
                st.execute("INSERT INTO \"PUBLIC\".\"SYS_SEQ_TRUNC\" VALUES ('000_DIRTY_" + i + "', 'BAD_VAL')");
            }
            for (int i = 1; i <= 205; i++) {
                String code = String.format("001_VALID_%03d", i);
                st.execute("INSERT INTO \"PUBLIC\".\"SYS_SEQ_TRUNC\" VALUES ('" + code + "', '" + i + "')");
            }
        }

        ProjectService projectService = mock(ProjectService.class);
        MigProjectMapper projectMapper = mock(MigProjectMapper.class);
        DatasourceService datasourceService = mock(DatasourceService.class);
        DialectRegistry dialectRegistry = mock(DialectRegistry.class);

        MigProject project = new MigProject();
        project.setId(31L);
        project.setTargetDsId(310L);
        project.setTargetSchema("PUBLIC");
        when(projectService.getById(31L)).thenReturn(project);

        MigDatasource targetDs = createH2Datasource();
        targetDs.setId(310L);
        when(datasourceService.getEntityRaw(310L)).thenReturn(targetDs);
        when(dialectRegistry.get("H2")).thenReturn(new H2Dialect());

        TableSequenceService service = new TableSequenceService(
                projectService, projectMapper, datasourceService, createH2DsManager(jdbcUrl), dialectRegistry, OM);

        TableSequenceConfig statsCfg = createBasicSeqConfig("SYS_SEQ_STATS", TableSequenceConfig.MODE_LAST_USED);
        statsCfg.setLengthColumn("SEQ_LEN");
        TableSequenceConfig.TableSequencePreviewRes statsRes = service.previewEntries(31L, statsCfg);
        assertTrue(statsRes.isValid());
        assertEquals(1, statsRes.getEntries().size());
        assertEquals(2, statsRes.getInvalidRowCount());
        assertEquals(1, statsRes.getInvalidValueRowCount());
        assertEquals(1, statsRes.getInvalidLengthRowCount());
        assertTrue(statsRes.getMessage().contains("非整数或非法位数异常行"), statsRes.getMessage());

        // Leading 5 dirty rows followed by 205 valid rows -> MUST return 200 valid entries & truncated = true
        TableSequenceConfig truncCfg = createBasicSeqConfig("SYS_SEQ_TRUNC", TableSequenceConfig.MODE_LAST_USED);
        TableSequenceConfig.TableSequencePreviewRes truncRes = service.previewEntries(31L, truncCfg);
        assertTrue(truncRes.isValid());
        assertEquals(200, truncRes.getEntries().size());
        assertEquals(200, truncRes.getTotalCount());
        assertEquals(5, truncRes.getInvalidRowCount());
        assertEquals(5, truncRes.getInvalidValueRowCount());
        assertEquals(0, truncRes.getInvalidLengthRowCount());
        assertTrue(truncRes.isTruncated(), "Leading dirty rows must not hide truncation past 200 valid rows");
    }

    /**
     * [P3-02 回归] tableSeq('CODE', nil) 回退至序列表 lengthColumn（不再置为 0）；
     * Dry-Run（readOnly=true）遇到非法 lengthColumn 值时与正式跑批一致抛出中文 BizException。
     */
    @Test
    public void testP3_02_TableSeqNullWidthFallbackAndDryRunInvalidLengthThrows() throws Exception {
        final String jdbcUrl = "jdbc:h2:mem:table_seq_p3_02_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1";
        try (Connection setupConn = DriverManager.getConnection(jdbcUrl, "sa", "");
             Statement st = setupConn.createStatement()) {
            st.execute("CREATE TABLE \"PUBLIC\".\"SYS_SEQ_P302\" ("
                    + "\"SEQ_CODE\" VARCHAR(64) PRIMARY KEY, "
                    + "\"CUR_VAL\" BIGINT, "
                    + "\"SEQ_PREFIX\" VARCHAR(32), "
                    + "\"SEQ_LEN\" VARCHAR(16))");
            st.execute("INSERT INTO \"PUBLIC\".\"SYS_SEQ_P302\" VALUES ('ORDER_NO', 0, 'ORD', '6')");
            st.execute("INSERT INTO \"PUBLIC\".\"SYS_SEQ_P302\" VALUES ('BAD_LEN_STR', 1, 'ERR', 'abc')");
            st.execute("INSERT INTO \"PUBLIC\".\"SYS_SEQ_P302\" VALUES ('BAD_LEN_RANGE', 1, 'ERR', '65')");
        }

        TableSequenceConfig cfg = createBasicSeqConfig("SYS_SEQ_P302", TableSequenceConfig.MODE_LAST_USED);
        cfg.setPrefixColumn("SEQ_PREFIX");
        cfg.setLengthColumn("SEQ_LEN");

        DynamicDataSourceManager dsManager = createH2DsManager(jdbcUrl);
        MigDatasource targetDs = createH2Datasource();
        TableSequenceManager dryMgr = new TableSequenceManager(
                dsManager, targetDs, new H2Dialect(), "PUBLIC", cfg, true);
        TransformEngine engine = new TransformEngine(new SnowflakeIdGenerator(1L));

        List<Map<String, Object>> oneRow = Collections.singletonList(Collections.<String, Object>emptyMap());
        Map<String, Map<String, String>> noDicts = Collections.emptyMap();

        // 1) tableSeq('ORDER_NO', nil) falls back to table lengthColumn=6 -> ORD000001
        TransformEngine.ExprEvalItem nilWidthRes = engine.evalExpressionSandbox(
                "tableSeq('ORDER_NO', nil)", "EXPR", oneRow, noDicts, null, null, null, null, dryMgr).get(0);
        assertTrue(nilWidthRes.isOk(), nilWidthRes.getError());
        assertEquals("ORD000001", nilWidthRes.getValue());

        // 2) tableSeq('ORDER_NO', 0) explicitly overrides width to 0 -> ORD2
        TransformEngine.ExprEvalItem zeroWidthRes = engine.evalExpressionSandbox(
                "tableSeq('ORDER_NO', 0)", "EXPR", oneRow, noDicts, null, null, null, null, dryMgr).get(0);
        assertTrue(zeroWidthRes.isOk(), zeroWidthRes.getError());
        assertEquals("ORD2", zeroWidthRes.getValue());

        // 3) Dry-Run (readOnly=true) MUST throw BizException on invalid lengthColumn values (not silently fall back to 0)
        BizException strEx = assertThrows(BizException.class, () -> dryMgr.nextAllocation("BAD_LEN_STR"));
        assertTrue(strEx.getMessage().contains("编码位数"), strEx.getMessage());

        BizException rangeEx = assertThrows(BizException.class, () -> dryMgr.nextAllocation("BAD_LEN_RANGE"));
        assertTrue(rangeEx.getMessage().contains("0..64 之间的整数"), rangeEx.getMessage());
    }

    /**
     * [P3-10 回归] 多任务并行共享同一 TableSequenceManager 时，通过 JobScopedSequenceView 精确隔离各任务回写范围：
     * 任务 A 仅回写自身领用的静态/动态编码，绝不误提前回写并行兄弟任务 B 尚未提交的编码，且共享编码并发零撞号。
     */
    @Test
    public void testP3_10_JobScopedSequenceViewIsolatesParallelSyncAndZeroCollision() throws Exception {
        final String jdbcUrl = "jdbc:h2:mem:table_seq_p3_10_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1";
        try (Connection setupConn = DriverManager.getConnection(jdbcUrl, "sa", "");
             Statement st = setupConn.createStatement()) {
            st.execute("CREATE TABLE \"PUBLIC\".\"SYS_SEQ_SCOPE\" (\"SEQ_CODE\" VARCHAR(64) PRIMARY KEY, \"CUR_VAL\" BIGINT)");
            st.execute("INSERT INTO \"PUBLIC\".\"SYS_SEQ_SCOPE\" VALUES ('SEQ_A', 100)");
            st.execute("INSERT INTO \"PUBLIC\".\"SYS_SEQ_SCOPE\" VALUES ('DYN_A', 200)");
            st.execute("INSERT INTO \"PUBLIC\".\"SYS_SEQ_SCOPE\" VALUES ('SEQ_B', 300)");
            st.execute("INSERT INTO \"PUBLIC\".\"SYS_SEQ_SCOPE\" VALUES ('SHARED', 1000)");
        }

        TableSequenceConfig cfg = createBasicSeqConfig("SYS_SEQ_SCOPE", TableSequenceConfig.MODE_LAST_USED);
        TableSequenceManager sharedMgr = new TableSequenceManager(
                createH2DsManager(jdbcUrl), createH2Datasource(), new H2Dialect(), "PUBLIC", cfg, false);

        TableSequenceManager.JobScopedSequenceView viewA = sharedMgr.newJobScopedView(Collections.singleton("SEQ_A"));
        TableSequenceManager.JobScopedSequenceView viewB = sharedMgr.newJobScopedView(Collections.singleton("SEQ_B"));

        assertEquals(101L, viewA.nextId("SEQ_A"));
        assertEquals(201L, viewA.nextId("DYN_A"));
        assertEquals(301L, viewB.nextId("SEQ_B"));
        assertEquals(302L, viewB.nextId("SEQ_B"));

        // Shared code across Job A and Job B still draws from same AtomicLong cursor (zero collision)
        assertEquals(1001L, viewA.nextId("SHARED"));
        assertEquals(1002L, viewB.nextId("SHARED"));
        assertEquals(1003L, viewA.nextId("SHARED"));

        // Job A finishes first: sync ONLY viewA.snapshotUsedCodes() -> SEQ_A, DYN_A, SHARED updated; SEQ_B untouched!
        try (Connection syncConn = DriverManager.getConnection(jdbcUrl, "sa", "")) {
            List<TableSequenceManager.SyncItemResult> syncedA = sharedMgr.syncToTarget(syncConn, viewA.snapshotUsedCodes());
            assertEquals(3, syncedA.size());
        }
        assertEquals(101L, queryCurValFromTable(jdbcUrl, "SYS_SEQ_SCOPE", "SEQ_A"));
        assertEquals(201L, queryCurValFromTable(jdbcUrl, "SYS_SEQ_SCOPE", "DYN_A"));
        assertEquals(1003L, queryCurValFromTable(jdbcUrl, "SYS_SEQ_SCOPE", "SHARED"));
        assertEquals(300L, queryCurValFromTable(jdbcUrl, "SYS_SEQ_SCOPE", "SEQ_B"));

        // Job B finishes later: sync viewB.snapshotUsedCodes() -> SEQ_B updated to 302
        try (Connection syncConn = DriverManager.getConnection(jdbcUrl, "sa", "")) {
            List<TableSequenceManager.SyncItemResult> syncedB = sharedMgr.syncToTarget(syncConn, viewB.snapshotUsedCodes());
            assertEquals(2, syncedB.size());
        }
        assertEquals(302L, queryCurValFromTable(jdbcUrl, "SYS_SEQ_SCOPE", "SEQ_B"));
    }

    /**
     * [P1-05 回归] isNumericPkColumn 支持 TINYINT/SMALLINT 等整型；
     * MySqlDialect 与 OpenGaussDialect 的 syncAutoIncrementSequence 遇到字符串/UUID 主键安全跳过不抛异常。
     */
    @Test
    public void testP1_05_NumericPkColumnAndDialectStringPkSyncSkip() throws Exception {
        // 1) BatchOrchestrator.isNumericPkColumn covers TINYINT & SMALLINT & native types
        ColumnMeta tinyCol = new ColumnMeta();
        tinyCol.setName("ID_TINY");
        tinyCol.setCanonicalType(CanonicalType.TINYINT);
        ColumnMeta smallCol = new ColumnMeta();
        smallCol.setName("ID_SMALL");
        smallCol.setCanonicalType(CanonicalType.SMALLINT);
        ColumnMeta strCol = new ColumnMeta();
        strCol.setName("ID_STR");
        strCol.setCanonicalType(CanonicalType.STRING);
        ColumnMeta nativeSmall = new ColumnMeta();
        nativeSmall.setName("ID_NATIVE_SMALL");
        nativeSmall.setNativeType("SMALLINT UNSIGNED");
        ColumnMeta nativeSerial = new ColumnMeta();
        nativeSerial.setName("ID_SERIAL");
        nativeSerial.setNativeType("SERIAL");
        ColumnMeta nativeVarchar = new ColumnMeta();
        nativeVarchar.setName("ID_VARCHAR");
        nativeVarchar.setNativeType("VARCHAR(64)");

        List<ColumnMeta> cols = Arrays.asList(tinyCol, smallCol, strCol, nativeSmall, nativeSerial, nativeVarchar);
        assertTrue(BatchOrchestrator.isNumericPkColumn(cols, "ID_TINY"));
        assertTrue(BatchOrchestrator.isNumericPkColumn(cols, "ID_SMALL"));
        assertFalse(BatchOrchestrator.isNumericPkColumn(cols, "ID_STR"));
        assertTrue(BatchOrchestrator.isNumericPkColumn(cols, "ID_NATIVE_SMALL"));
        assertTrue(BatchOrchestrator.isNumericPkColumn(cols, "ID_SERIAL"));
        assertFalse(BatchOrchestrator.isNumericPkColumn(cols, "ID_VARCHAR"));

        // 2) MySqlDialect: string PK max ('ORD000001') safely skipped without ALTER TABLE or exception
        MySqlDialect mysql = new MySqlDialect();
        Connection mysqlConn = mock(Connection.class);
        Statement mysqlQuerySt = mock(Statement.class);
        ResultSet mysqlRs = mock(ResultSet.class);
        when(mysqlConn.createStatement()).thenReturn(mysqlQuerySt);
        when(mysqlQuerySt.executeQuery(anyString())).thenReturn(mysqlRs);
        when(mysqlRs.next()).thenReturn(true);
        when(mysqlRs.getObject(1)).thenReturn("ORD000001");

        assertDoesNotThrow(() -> mysql.lifecycleHook().syncAutoIncrementSequence(
                mysqlConn, "app_db", "t_order", "order_no", null));
        verify(mysqlQuerySt).executeQuery("SELECT MAX(`order_no`) FROM `app_db`.`t_order`");
        verify(mysqlQuerySt, never()).execute(anyString());

        // MySqlDialect: numeric PK max (100) still executes ALTER TABLE AUTO_INCREMENT = 101
        Connection mysqlNumConn = mock(Connection.class);
        Statement mysqlNumSt = mock(Statement.class);
        ResultSet mysqlNumRs = mock(ResultSet.class);
        when(mysqlNumConn.createStatement()).thenReturn(mysqlNumSt);
        when(mysqlNumConn.getAutoCommit()).thenReturn(true);
        when(mysqlNumSt.executeQuery(anyString())).thenReturn(mysqlNumRs);
        when(mysqlNumRs.next()).thenReturn(true);
        when(mysqlNumRs.getObject(1)).thenReturn(Long.valueOf(100L));

        mysql.lifecycleHook().syncAutoIncrementSequence(mysqlNumConn, "app_db", "t_num", "id", null);
        verify(mysqlNumSt).execute("ALTER TABLE `app_db`.`t_num` AUTO_INCREMENT = 101");

        // 3) OpenGaussDialect: string PK max (UUID) with explicitSeq safely skipped without COALESCE or setval
        OpenGaussDialect og = new OpenGaussDialect();
        Connection ogConn = mock(Connection.class);
        Statement ogQuerySt = mock(Statement.class);
        ResultSet ogRs = mock(ResultSet.class);
        when(ogConn.createStatement()).thenReturn(ogQuerySt);
        when(ogQuerySt.executeQuery(anyString())).thenReturn(ogRs);
        when(ogRs.next()).thenReturn(true);
        when(ogRs.getObject(1)).thenReturn("550e8400-e29b-41d4-a716-446655440000");

        assertDoesNotThrow(() -> og.lifecycleHook().syncAutoIncrementSequence(
                ogConn, "public", "t_order", "order_no", "seq_t_order"));
        verify(ogQuerySt).executeQuery("SELECT MAX(\"order_no\") FROM \"public\".\"t_order\"");
        verify(ogConn, never()).prepareStatement("SELECT setval(?, ?, false)");

        // OpenGaussDialect: numeric PK max (42) still executes setval('seq_t_num', 43, false)
        Connection ogNumConn = mock(Connection.class);
        Statement ogNumSt = mock(Statement.class);
        ResultSet ogNumRs = mock(ResultSet.class);
        PreparedStatement ogSetvalPs = mock(PreparedStatement.class);
        when(ogNumConn.createStatement()).thenReturn(ogNumSt);
        when(ogNumConn.getAutoCommit()).thenReturn(true);
        when(ogNumSt.executeQuery(anyString())).thenReturn(ogNumRs);
        when(ogNumRs.next()).thenReturn(true);
        when(ogNumRs.getObject(1)).thenReturn(Long.valueOf(42L));
        when(ogNumConn.prepareStatement("SELECT setval(?, ?, false)")).thenReturn(ogSetvalPs);

        og.lifecycleHook().syncAutoIncrementSequence(ogNumConn, "public", "t_num", "id", "seq_t_num");
        verify(ogSetvalPs).setString(1, "seq_t_num");
        verify(ogSetvalPs).setLong(2, 43L);
        verify(ogSetvalPs).executeQuery();
    }

    private DynamicDataSourceManager createH2DsManager(final String jdbcUrl) {
        return new DynamicDataSourceManager(null, null, null, null, null) {
            @Override
            public Connection getConnection(MigDatasource ds) {
                try {
                    return DriverManager.getConnection(jdbcUrl, "sa", "");
                } catch (Exception ex) {
                    throw new RuntimeException(ex);
                }
            }
        };
    }

    private MigDatasource createH2Datasource() {
        MigDatasource ds = new MigDatasource();
        ds.setId(1L);
        ds.setDbType("H2");
        return ds;
    }

    private TableSequenceConfig createBasicSeqConfig(String tableName, String valueMode) {
        TableSequenceConfig cfg = new TableSequenceConfig();
        cfg.setEnabled(true);
        cfg.setSchema("PUBLIC");
        cfg.setTableName(tableName);
        cfg.setCodeColumn("SEQ_CODE");
        cfg.setValueColumn("CUR_VAL");
        cfg.setValueMode(valueMode);
        cfg.setAutoSync(true);
        return cfg;
    }

    private long queryCurVal(String jdbcUrl, String code) throws Exception {
        return queryCurValFromTable(jdbcUrl, "SYS_SEQ_TABLE", code);
    }

    private long queryCurValFromTable(String jdbcUrl, String tableName, String code) throws Exception {
        try (Connection conn = DriverManager.getConnection(jdbcUrl, "sa", "");
             PreparedStatement ps = conn.prepareStatement("SELECT \"CUR_VAL\" FROM \"PUBLIC\".\"" + tableName + "\" WHERE \"SEQ_CODE\" = ?")) {
            ps.setString(1, code);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                return rs.getLong(1);
            }
        }
    }

    private String queryCurValString(String jdbcUrl, String tableName, String code) throws Exception {
        try (Connection conn = DriverManager.getConnection(jdbcUrl, "sa", "");
             PreparedStatement ps = conn.prepareStatement("SELECT \"CUR_VAL\" FROM \"PUBLIC\".\"" + tableName + "\" WHERE \"SEQ_CODE\" = ?")) {
            ps.setString(1, code);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                return rs.getString(1);
            }
        }
    }
}
