package com.company.migrator.engine;

import static org.junit.jupiter.api.Assertions.*;

import com.company.migrator.common.BizException;
import com.company.migrator.common.SnowflakeIdGenerator;
import com.company.migrator.datasource.DynamicDataSourceManager;
import com.company.migrator.dto.TableSequenceConfig;
import com.company.migrator.dto.dsl.MappingJobDsl;
import com.company.migrator.entity.MigDatasource;
import com.company.migrator.spi.DbDialect;
import com.company.migrator.spi.impl.generic.H2Dialect;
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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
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

    private long queryCurVal(String jdbcUrl, String code) throws Exception {
        try (Connection conn = DriverManager.getConnection(jdbcUrl, "sa", "");
             PreparedStatement ps = conn.prepareStatement("SELECT \"CUR_VAL\" FROM \"PUBLIC\".\"SYS_SEQ_TABLE\" WHERE \"SEQ_CODE\" = ?")) {
            ps.setString(1, code);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                return rs.getLong(1);
            }
        }
    }
}
