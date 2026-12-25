package com.company.migrator.engine;

import com.company.migrator.common.SnowflakeIdGenerator;
import com.company.migrator.config.MigratorProperties;
import com.company.migrator.config.WorkDirManager;
import com.company.migrator.datasource.DynamicDataSourceManager;
import com.company.migrator.dto.TableSequenceConfig;
import com.company.migrator.dto.dsl.MappingJobDsl;
import com.company.migrator.entity.MigDatasource;
import com.company.migrator.entity.MigProject;
import com.company.migrator.service.EngineTuningService;
import com.company.migrator.service.MetadataService;
import com.company.migrator.spi.DbDialect;
import com.company.migrator.spi.DialectRegistry;
import com.company.migrator.spi.impl.generic.GenericTypeMapper;
import com.company.migrator.spi.impl.generic.H2Dialect;
import com.company.migrator.spi.model.CanonicalType;
import com.company.migrator.spi.model.ColumnMeta;
import com.company.migrator.spi.model.RowData;
import com.company.migrator.spi.model.RowSchema;
import com.company.migrator.spi.model.ShardSpec;
import com.company.migrator.spi.model.TableMeta;
import com.company.migrator.spi.model.TargetRow;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.io.TempDir;
import org.mapdb.DB;
import org.mapdb.DBMaker;
import org.mapdb.HTreeMap;
import org.mapdb.Serializer;
import org.mockito.Mockito;

/**
 * Permanent Million-Row Engine Optimization & Functional Stress Suite covering all Round-2 optimizations:
 * 1. IdMapStore scale (100k Long + 100k String + 500k hot reads), DomainKind promotion/coherence, reopen & legacy compatibility
 * 2. TableSequenceManager zero-gap concurrent 200k allocation, RFC-9562 UUIDv7, Zero-Aviator fast paths & 1M-row CPU benchmark
 * 3. L1 -> L2 Off-Heap MapDB spill preload (single-pass, concurrent reads, cleanup, overflow & time-cap abort safety)
 * 4. Composite multi-column tuple Batch IN (2-col & 3-col), SQLState 42000 OR fallback, and GC-friendly two-tier chunk slot
 * 5. PK-verified Source-Lookup LEFT JOIN pushdown (2,000-row ShardPipelineWorker happy path + all negative guards + DryRunExecutor)
 * 6. EngineTuningService DEDICATED_8C32G_TURBO preset, hardware telemetry & legacy engine-tuning.json compatibility
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
public class MillionRowEngineOptimizationTest {

    private static final Pattern UUID7_36_PATTERN =
            Pattern.compile("^[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$");
    private static final Pattern UUID7_32_PATTERN =
            Pattern.compile("^[0-9a-f]{12}7[0-9a-f]{3}[89ab][0-9a-f]{15}$");
    private static final Pattern UUID4_36_PATTERN =
            Pattern.compile("^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$");
    private static final Pattern UUID4_32_PATTERN =
            Pattern.compile("^[0-9a-f]{12}4[0-9a-f]{3}[89ab][0-9a-f]{15}$");

    // =========================================================================
    // 1. IdMapStore Scale, Domain-Kind Optimization & Legacy Compatibility
    // =========================================================================

    @Test
    @Order(1)
    void test1a_IdMapStoreScaleThroughputAndDomainKind(@TempDir Path tempDir) {
        final int countPerDomain = 100_000;
        final int fkRatio = 5; // 500,000 hot repeated reads (5:1 FK ratio)
        final String[] expectedStrings = new String[countPerDomain];
        for (int i = 0; i < countPerDomain; i++) {
            expectedStrings[i] = "ORD_" + TransformEngine.fastUuid7Compact();
        }

        try (IdMapStore store = new IdMapStore(tempDir.resolve("scale_bench"), 300_000)) {
            // Write 100,000 Long mappings
            long t0 = System.nanoTime();
            for (int i = 0; i < countPerDomain; i++) {
                store.put("LONG_CUST", "C_" + i, Long.valueOf(10_000_000L + i));
            }
            long longWriteNs = System.nanoTime() - t0;

            // Write 100,000 String (UUIDv7/prefixed) mappings
            long t1 = System.nanoTime();
            for (int i = 0; i < countPerDomain; i++) {
                store.putValue("STR_ORDER", "O_" + i, expectedStrings[i]);
            }
            store.flush();
            long strWriteNs = System.nanoTime() - t1;

            Assertions.assertEquals("LONG", store.getDomainKind("LONG_CUST"));
            Assertions.assertEquals("LONG", store.getDomainKind("long_cust"));
            Assertions.assertEquals("STRING", store.getDomainKind("STR_ORDER"));
            Assertions.assertEquals("STRING", store.getDomainKind("str_order"));

            // 500,000 hot repeated reads on LONG_CUST (5:1 FK ratio over 100,000 keys)
            long r0 = System.nanoTime();
            for (int round = 0; round < fkRatio; round++) {
                for (int i = 0; i < countPerDomain; i++) {
                    Object val = store.getValue("LONG_CUST", "C_" + i);
                    if (!(val instanceof Long) || ((Long) val).longValue() != (10_000_000L + i)) {
                        Assertions.fail("LONG_CUST mismatch at round=" + round + ", i=" + i + ", got=" + val);
                    }
                }
            }
            long longReadNs = System.nanoTime() - r0;

            // 500,000 hot repeated reads on STR_ORDER (5:1 FK ratio over 100,000 keys)
            long r1 = System.nanoTime();
            for (int round = 0; round < fkRatio; round++) {
                for (int i = 0; i < countPerDomain; i++) {
                    Object val = store.getValue("STR_ORDER", "O_" + i);
                    if (!expectedStrings[i].equals(val)) {
                        Assertions.fail("STR_ORDER mismatch at round=" + round + ", i=" + i + ", got=" + val);
                    }
                }
            }
            long strReadNs = System.nanoTime() - r1;

            // Missing keys return null
            Assertions.assertNull(store.getValue("LONG_CUST", "NO_SUCH_KEY"));
            Assertions.assertNull(store.getValue("STR_ORDER", "NO_SUCH_KEY"));
            Assertions.assertNull(store.getValue("NON_EXISTENT_DOM", "C_0"));

            double longWriteMs = longWriteNs / 1_000_000.0;
            double strWriteMs = strWriteNs / 1_000_000.0;
            double longReadMs = longReadNs / 1_000_000.0;
            double strReadMs = strReadNs / 1_000_000.0;
            double longWriteRps = countPerDomain * 1_000_000_000.0 / Math.max(1L, longWriteNs);
            double strWriteRps = countPerDomain * 1_000_000_000.0 / Math.max(1L, strWriteNs);
            double longReadRps = (countPerDomain * (double) fkRatio) * 1_000_000_000.0 / Math.max(1L, longReadNs);
            double strReadRps = (countPerDomain * (double) fkRatio) * 1_000_000_000.0 / Math.max(1L, strReadNs);

            System.out.printf(Locale.ROOT,
                    "[BENCH-1 IdMapStore] Write 100k LONG: %.1fms (%.0f rows/s) | Write 100k STRING: %.1fms (%.0f rows/s) | "
                            + "Hot Read 500k LONG (5:1): %.1fms (%.0f rows/s) | Hot Read 500k STRING (5:1): %.1fms (%.0f rows/s) | cacheSize=%d%n",
                    longWriteMs, longWriteRps, strWriteMs, strWriteRps,
                    longReadMs, longReadRps, strReadMs, strReadRps, store.getReadCacheSize());
        }
    }

    @Test
    @Order(2)
    void test1b_IdMapStoreMixedTypePromotionCoherenceReopenAndListDomains(@TempDir Path tempDir) throws Exception {
        Path storeDir = tempDir.resolve("mixed_reopen");
        try (IdMapStore store = new IdMapStore(storeDir, 1024)) {
            // Start FLEX_DOM as LONG
            store.put("FLEX_DOM", "K1", Long.valueOf(101L));
            store.putValue("FLEX_DOM", "K2", Integer.valueOf(202));
            store.putValue("FLEX_DOM", "K_DEC_INT", new BigDecimal("303.00"));
            Assertions.assertEquals("LONG", store.getDomainKind("FLEX_DOM"));
            Assertions.assertEquals(Long.valueOf(101L), store.getValue("FLEX_DOM", "K1"));
            Assertions.assertEquals(Long.valueOf(202L), store.getValue("FLEX_DOM", "K2"));
            Assertions.assertEquals(Long.valueOf(303L), store.getValue("FLEX_DOM", "K_DEC_INT"));

            // Add a String value -> promotes to MIXED
            store.putValue("FLEX_DOM", "K3", "UUID-003");
            Assertions.assertEquals("MIXED", store.getDomainKind("FLEX_DOM"));
            Assertions.assertEquals(Long.valueOf(101L), store.getValue("FLEX_DOM", "K1"));
            Assertions.assertEquals("UUID-003", store.getValue("FLEX_DOM", "K3"));

            // Overwrite existing Long key -> String (must update readCache & delete stale Long map entry)
            store.putValue("FLEX_DOM", "K1", "PROMOTED_STR_101");
            Assertions.assertEquals("PROMOTED_STR_101", store.getValue("FLEX_DOM", "K1"));
            Assertions.assertNull(store.get("FLEX_DOM", "K1"), "Non-numeric overwritten String must return null from get()");

            // Overwrite existing String key -> Long (must update readCache & delete stale String map entry)
            store.put("FLEX_DOM", "K3", Long.valueOf(9003L));
            Assertions.assertEquals(Long.valueOf(9003L), store.getValue("FLEX_DOM", "K3"));
            Assertions.assertEquals(Long.valueOf(9003L), store.get("FLEX_DOM", "K3"));

            // Flip K1 again to another Long and K2 to a String to stress repeated cross-map flips
            store.put("FLEX_DOM", "K1", Long.valueOf(777L));
            store.putValue("FLEX_DOM", "K2", "STR_202_V2");
            Assertions.assertEquals(Long.valueOf(777L), store.getValue("FLEX_DOM", "K1"));
            Assertions.assertEquals("STR_202_V2", store.getValue("FLEX_DOM", "K2"));

            // Pure LONG & pure STRING sibling domains
            store.put("PURE_NUM", "N1", Long.valueOf(42L));
            store.putValue("PURE_STR", "S1", "STR_ALPHA");
            Assertions.assertEquals("LONG", store.getDomainKind("PURE_NUM"));
            Assertions.assertEquals("STRING", store.getDomainKind("PURE_STR"));

            List<String> domainsBeforeClose = store.listDomains();
            Assertions.assertEquals(
                    new HashSet<String>(Arrays.asList("FLEX_DOM", "PURE_NUM", "PURE_STR")),
                    new HashSet<String>(domainsBeforeClose));
            for (String d : domainsBeforeClose) {
                Assertions.assertFalse(d.toLowerCase(Locale.ROOT).contains("meta_kinds"),
                        "listDomains() leaked internal metadata map: " + d);
            }
            store.flush();
        }

        // Reopen from disk with empty readCache -> verifies durable persistence + cross-map cleanup
        try (IdMapStore reopened = new IdMapStore(storeDir, 1024)) {
            Assertions.assertEquals(0, reopened.getReadCacheSize());
            Assertions.assertEquals("MIXED", reopened.getDomainKind("FLEX_DOM"));
            Assertions.assertEquals("LONG", reopened.getDomainKind("PURE_NUM"));
            Assertions.assertEquals("STRING", reopened.getDomainKind("PURE_STR"));

            Assertions.assertEquals(Long.valueOf(777L), reopened.getValue("FLEX_DOM", "K1"));
            Assertions.assertEquals("STR_202_V2", reopened.getValue("FLEX_DOM", "K2"));
            Assertions.assertEquals(Long.valueOf(9003L), reopened.getValue("FLEX_DOM", "K3"));
            Assertions.assertEquals(Long.valueOf(303L), reopened.getValue("FLEX_DOM", "K_DEC_INT"));
            Assertions.assertEquals(Long.valueOf(42L), reopened.getValue("PURE_NUM", "N1"));
            Assertions.assertEquals("STR_ALPHA", reopened.getValue("PURE_STR", "S1"));

            // Reverse lookup check
            Assertions.assertEquals("K1", reopened.findOldKeyByNewValue("FLEX_DOM", "777", 10_000));
            Assertions.assertEquals("K2", reopened.findOldKeyByNewValue("FLEX_DOM", "STR_202_V2", 10_000));
            Assertions.assertEquals("N1", reopened.findOldKeyByNewValue("PURE_NUM", "42", 10_000));
            Assertions.assertEquals("S1", reopened.findOldKeyByNewValue("PURE_STR", "STR_ALPHA", 10_000));

            List<String> domainsAfterReopen = reopened.listDomains();
            Assertions.assertEquals(
                    new HashSet<String>(Arrays.asList("FLEX_DOM", "PURE_NUM", "PURE_STR")),
                    new HashSet<String>(domainsAfterReopen));
            for (String d : domainsAfterReopen) {
                Assertions.assertFalse(d.toLowerCase(Locale.ROOT).contains("meta_kinds"),
                        "listDomains() after reopen leaked internal metadata map: " + d);
            }

            // Also stress concurrent LONG + STRING promotion on a fresh domain ("CONC_MIX")
            ExecutorService mixPool = Executors.newFixedThreadPool(4);
            CyclicBarrier mixBarrier = new CyclicBarrier(4);
            List<Future<?>> mixFutures = new ArrayList<Future<?>>(4);
            try {
                for (int t = 0; t < 4; t++) {
                    final int tid = t;
                    mixFutures.add(mixPool.submit(new Callable<Void>() {
                        @Override
                        public Void call() throws Exception {
                            mixBarrier.await();
                            for (int i = 0; i < 500; i++) {
                                if (tid % 2 == 0) {
                                    reopened.put("CONC_MIX", "LONG_" + tid + "_" + i, Long.valueOf(tid * 1000L + i));
                                } else {
                                    reopened.putValue("CONC_MIX", "STR_" + tid + "_" + i, "VAL_" + tid + "_" + i);
                                }
                            }
                            return null;
                        }
                    }));
                }
                for (Future<?> f : mixFutures) {
                    f.get(30, TimeUnit.SECONDS);
                }
            } finally {
                mixPool.shutdownNow();
            }
            Assertions.assertEquals("MIXED", reopened.getDomainKind("CONC_MIX"));
            for (int i = 0; i < 500; i++) {
                Assertions.assertEquals(Long.valueOf(i), reopened.getValue("CONC_MIX", "LONG_0_" + i));
                Assertions.assertEquals("VAL_1_" + i, reopened.getValue("CONC_MIX", "STR_1_" + i));
                Assertions.assertEquals(Long.valueOf(2000L + i), reopened.getValue("CONC_MIX", "LONG_2_" + i));
                Assertions.assertEquals("VAL_3_" + i, reopened.getValue("CONC_MIX", "STR_3_" + i));
            }
            reopened.flush();
        }
    }

    @Test
    @Order(3)
    void test1c_IdMapStoreLegacyMapDbCompatibility(@TempDir Path tempDir) throws Exception {
        Path legacyDir = tempDir.resolve("legacy_db");
        Files.createDirectories(legacyDir);
        File dbFile = legacyDir.resolve("idmap.db").toFile();

        // Construct a legacy MapDB file directly using ONLY old idmap_* and idmap_str_* maps (NO __idmap_meta_kinds)
        DB rawDb = DBMaker.fileDB(dbFile)
                .fileMmapEnableIfSupported()
                .fileMmapPreclearDisable()
                .make();
        try {
            HTreeMap<String, Long> oldLong = rawDb
                    .hashMap("idmap_OLD_LONG", Serializer.STRING, Serializer.LONG)
                    .valueInline()
                    .createOrOpen();
            HTreeMap<String, String> oldStr = rawDb
                    .hashMap("idmap_str_OLD_STR", Serializer.STRING, Serializer.STRING)
                    .valueInline()
                    .createOrOpen();
            HTreeMap<String, Long> oldBothNum = rawDb
                    .hashMap("idmap_OLD_BOTH", Serializer.STRING, Serializer.LONG)
                    .valueInline()
                    .createOrOpen();
            HTreeMap<String, String> oldBothStr = rawDb
                    .hashMap("idmap_str_OLD_BOTH", Serializer.STRING, Serializer.STRING)
                    .valueInline()
                    .createOrOpen();

            for (int i = 0; i < 500; i++) {
                oldLong.put("OL_" + i, Long.valueOf(50_000L + i));
                oldStr.put("OS_" + i, "LEGACY_VAL_" + i);
            }
            oldBothNum.put("BN_1", Long.valueOf(888L));
            oldBothStr.put("BS_1", "LEGACY_MIXED_STR");

            Assertions.assertFalse(rawDb.exists("__idmap_meta_kinds"),
                    "Legacy fixture must NOT contain __idmap_meta_kinds");
            rawDb.commit();
        } finally {
            rawDb.close();
        }

        // Open with new IdMapStore and verify 100% backward compatibility
        try (IdMapStore store = new IdMapStore(legacyDir)) {
            Assertions.assertEquals("LONG", store.getDomainKind("OLD_LONG"));
            Assertions.assertEquals("STRING", store.getDomainKind("OLD_STR"));
            Assertions.assertEquals("MIXED", store.getDomainKind("OLD_BOTH"));

            for (int i = 0; i < 500; i++) {
                Assertions.assertEquals(Long.valueOf(50_000L + i), store.getValue("OLD_LONG", "OL_" + i));
                Assertions.assertEquals("LEGACY_VAL_" + i, store.getValue("OLD_STR", "OS_" + i));
            }
            Assertions.assertEquals(Long.valueOf(888L), store.getValue("OLD_BOTH", "BN_1"));
            Assertions.assertEquals("LEGACY_MIXED_STR", store.getValue("OLD_BOTH", "BS_1"));

            List<String> domains = store.listDomains();
            Assertions.assertEquals(
                    new HashSet<String>(Arrays.asList("OLD_LONG", "OLD_STR", "OLD_BOTH")),
                    new HashSet<String>(domains));
            Assertions.assertFalse(domains.contains("__idmap_meta_kinds"));
        }
    }

    // =========================================================================
    // 2. TableSequenceManager & TransformEngine Zero-Aviator Fast Paths + UUIDv7
    // =========================================================================

    @Test
    @Order(4)
    void test2a_TableSequenceManagerZeroGapConcurrent200k() throws Exception {
        final String url = uniqueH2Url("table_seq_200k");
        final long baseVal = 10_000L;
        final int threads = 8;
        final int perThread = 25_000;
        final int totalIds = threads * perThread; // 200,000 IDs

        try (Connection keep = DriverManager.getConnection(url, "sa", "")) {
            try (Statement st = keep.createStatement()) {
                st.execute("CREATE TABLE \"PUBLIC\".\"SYS_SEQ_200K\" ("
                        + "\"SEQ_CODE\" VARCHAR(64) PRIMARY KEY, \"CUR_VAL\" BIGINT)");
                st.execute("INSERT INTO \"PUBLIC\".\"SYS_SEQ_200K\" VALUES ('MILLION_ORD', " + baseVal + ")");
            }

            DynamicDataSourceManager dsManager = mockSingleH2DsManager(url, null);
            MigDatasource targetDs = h2Datasource(101L);
            TableSequenceConfig cfg = new TableSequenceConfig();
            cfg.setEnabled(true);
            cfg.setSchema("PUBLIC");
            cfg.setTableName("SYS_SEQ_200K");
            cfg.setCodeColumn("SEQ_CODE");
            cfg.setValueColumn("CUR_VAL");
            cfg.setValueMode(TableSequenceConfig.MODE_LAST_USED);
            cfg.setAutoSync(true);

            final TableSequenceManager mgr = new TableSequenceManager(
                    dsManager, targetDs, new H2Dialect(), "PUBLIC", cfg, false);
            final TableSequenceManager.JobScopedSequenceView scopedView =
                    mgr.newJobScopedView(Collections.singleton("MILLION_ORD"));

            ExecutorService pool = Executors.newFixedThreadPool(threads);
            final CyclicBarrier barrier = new CyclicBarrier(threads);
            List<Future<long[]>> futures = new ArrayList<Future<long[]>>(threads);

            long startNs = System.nanoTime();
            try {
                for (int t = 0; t < threads; t++) {
                    final boolean useScoped = (t % 2 == 0);
                    futures.add(pool.submit(new Callable<long[]>() {
                        @Override
                        public long[] call() throws Exception {
                            long[] out = new long[perThread];
                            barrier.await();
                            for (int i = 0; i < perThread; i++) {
                                out[i] = useScoped ? scopedView.nextId("MILLION_ORD") : mgr.nextId("MILLION_ORD");
                            }
                            return out;
                        }
                    }));
                }

                boolean[] seen = new boolean[totalIds];
                int seenCount = 0;
                for (Future<long[]> f : futures) {
                    long[] arr = f.get(30, TimeUnit.SECONDS);
                    for (int i = 0; i < arr.length; i++) {
                        long id = arr[i];
                        long offset = id - (baseVal + 1L);
                        if (offset < 0 || offset >= totalIds) {
                            Assertions.fail("ID out of contiguous range [" + (baseVal + 1) + ".." + (baseVal + totalIds) + "]: " + id);
                        }
                        int idx = (int) offset;
                        if (seen[idx]) {
                            Assertions.fail("Duplicate ID detected: " + id);
                        }
                        seen[idx] = true;
                        seenCount++;
                    }
                }
                long elapsedNs = System.nanoTime() - startNs;

                Assertions.assertEquals(totalIds, seenCount);
                for (int i = 0; i < totalIds; i++) {
                    if (!seen[i]) {
                        Assertions.fail("Gap detected at expected ID " + (baseVal + 1L + i));
                    }
                }
                Assertions.assertEquals(Long.valueOf((long) totalIds), mgr.snapshotIssuedCounts().get("MILLION_ORD"));

                try (Connection syncConn = DriverManager.getConnection(url, "sa", "")) {
                    List<TableSequenceManager.SyncItemResult> synced =
                            mgr.syncToTarget(syncConn, scopedView.snapshotUsedCodes());
                    Assertions.assertEquals(1, synced.size());
                    TableSequenceManager.SyncItemResult item = synced.get(0);
                    Assertions.assertEquals("MILLION_ORD", item.getCode());
                    Assertions.assertEquals(baseVal, item.getInitialValue());
                    Assertions.assertEquals((long) totalIds, item.getIssuedCount());
                    Assertions.assertEquals(baseVal + totalIds, item.getSyncedValue());
                    Assertions.assertEquals(1, item.getUpdatedRows());
                }

                try (Statement st = keep.createStatement();
                     ResultSet rs = st.executeQuery("SELECT \"CUR_VAL\" FROM \"PUBLIC\".\"SYS_SEQ_200K\" WHERE \"SEQ_CODE\" = 'MILLION_ORD'")) {
                    Assertions.assertTrue(rs.next());
                    Assertions.assertEquals(baseVal + totalIds, rs.getLong(1));
                }

                double elapsedMs = elapsedNs / 1_000_000.0;
                double rps = totalIds * 1_000_000_000.0 / Math.max(1L, elapsedNs);
                System.out.printf(Locale.ROOT,
                        "[BENCH-2a TableSequenceManager] 8 threads x 25k = 200,000 IDs: %.1fms (%.0f IDs/s), 0 gaps, synced=%d%n",
                        elapsedMs, rps, baseVal + totalIds);

                // Audit regression: concurrent multi-code cold JobScopedSequenceView must NEVER suffer torn fastCode/fastState pairing
                try (Statement st = keep.createStatement()) {
                    st.execute("INSERT INTO \"PUBLIC\".\"SYS_SEQ_200K\" VALUES ('MULTI_A', 1000)");
                    st.execute("INSERT INTO \"PUBLIC\".\"SYS_SEQ_200K\" VALUES ('MULTI_B', 20000)");
                    st.execute("INSERT INTO \"PUBLIC\".\"SYS_SEQ_200K\" VALUES ('MULTI_C', 300000)");
                }
                final TableSequenceManager multiMgr = new TableSequenceManager(
                        dsManager, targetDs, new H2Dialect(), "PUBLIC", cfg, false);
                final TableSequenceManager.JobScopedSequenceView coldView =
                        multiMgr.newJobScopedView(Arrays.asList("MULTI_A", "MULTI_B", "MULTI_C"));
                final String[] multiCodes = new String[]{"MULTI_A", "MULTI_B", "MULTI_C"};
                final long[] multiBases = new long[]{1000L, 20000L, 300000L};
                ExecutorService multiPool = Executors.newFixedThreadPool(6);
                final CyclicBarrier multiBarrier = new CyclicBarrier(6);
                List<Future<Void>> multiFutures = new ArrayList<Future<Void>>(6);
                try {
                    for (int t = 0; t < 6; t++) {
                        final int codeIdx = t % 3;
                        multiFutures.add(multiPool.submit(new Callable<Void>() {
                            @Override
                            public Void call() throws Exception {
                                multiBarrier.await();
                                for (int i = 0; i < 500; i++) {
                                    long val = coldView.nextId(multiCodes[codeIdx]);
                                    long minExpected = multiBases[codeIdx] + 1L;
                                    long maxExpected = multiBases[codeIdx] + 1000L;
                                    if (val < minExpected || val > maxExpected) {
                                        Assertions.fail("Cross-code contamination on " + multiCodes[codeIdx]
                                                + ": got " + val + ", expected in [" + minExpected + ".." + maxExpected + "]");
                                    }
                                }
                                return null;
                            }
                        }));
                    }
                    for (Future<Void> f : multiFutures) {
                        f.get(30, TimeUnit.SECONDS);
                    }
                } finally {
                    multiPool.shutdownNow();
                }
                Assertions.assertEquals(Long.valueOf(1000L), multiMgr.snapshotIssuedCounts().get("MULTI_A"));
                Assertions.assertEquals(Long.valueOf(1000L), multiMgr.snapshotIssuedCounts().get("MULTI_B"));
                Assertions.assertEquals(Long.valueOf(1000L), multiMgr.snapshotIssuedCounts().get("MULTI_C"));
            } finally {
                pool.shutdownNow();
                shutdownH2(keep);
            }
        }
    }

    @Test
    @Order(5)
    void test2b_Rfc9562Uuid7AndUuid7CompactConcurrentMonotonicity() throws Exception {
        final int threads = 4;
        final int perThread = 12_500; // 4 x 12,500 = 50,000 UUIDv7s each
        final int total = threads * perThread;

        ExecutorService pool = Executors.newFixedThreadPool(threads);
        final CyclicBarrier barrier = new CyclicBarrier(threads);
        try {
            // 1) 50,000 uuid7() (36-char) across 4 threads
            long t0 = System.nanoTime();
            List<Future<String[]>> f36 = new ArrayList<Future<String[]>>(threads);
            for (int t = 0; t < threads; t++) {
                f36.add(pool.submit(new Callable<String[]>() {
                    @Override
                    public String[] call() throws Exception {
                        String[] arr = new String[perThread];
                        barrier.await();
                        for (int i = 0; i < perThread; i++) {
                            arr[i] = TransformEngine.fastUuid7();
                        }
                        return arr;
                    }
                }));
            }
            Set<String> unique36 = new HashSet<String>(total * 2);
            for (Future<String[]> f : f36) {
                String[] arr = f.get(30, TimeUnit.SECONDS);
                String prev = null;
                for (int i = 0; i < arr.length; i++) {
                    String u = arr[i];
                    Assertions.assertEquals(36, u.length());
                    Assertions.assertTrue(UUID7_36_PATTERN.matcher(u).matches(), "Invalid RFC-9562 uuid7: " + u);
                    Assertions.assertEquals('7', u.charAt(14), "Version nibble must be 7: " + u);
                    char varChar = u.charAt(19);
                    Assertions.assertTrue(varChar == '8' || varChar == '9' || varChar == 'a' || varChar == 'b',
                            "Variant nibble must be 8/9/a/b: " + u);
                    if (prev != null) {
                        Assertions.assertTrue(u.compareTo(prev) >= 0,
                                "Per-thread uuid7() violated monotonicity: prev=" + prev + ", cur=" + u);
                    }
                    prev = u;
                    unique36.add(u);
                }
            }
            long ns36 = System.nanoTime() - t0;
            Assertions.assertEquals(total, unique36.size(), "Expected 100% uniqueness across 50,000 uuid7()");

            // 2) 50,000 uuid7_32() (32-char) across 4 threads
            long t1 = System.nanoTime();
            List<Future<String[]>> f32 = new ArrayList<Future<String[]>>(threads);
            for (int t = 0; t < threads; t++) {
                f32.add(pool.submit(new Callable<String[]>() {
                    @Override
                    public String[] call() throws Exception {
                        String[] arr = new String[perThread];
                        barrier.await();
                        for (int i = 0; i < perThread; i++) {
                            arr[i] = TransformEngine.fastUuid7Compact();
                        }
                        return arr;
                    }
                }));
            }
            Set<String> unique32 = new HashSet<String>(total * 2);
            for (Future<String[]> f : f32) {
                String[] arr = f.get(30, TimeUnit.SECONDS);
                String prev = null;
                for (int i = 0; i < arr.length; i++) {
                    String u = arr[i];
                    Assertions.assertEquals(32, u.length());
                    Assertions.assertTrue(UUID7_32_PATTERN.matcher(u).matches(), "Invalid RFC-9562 uuid7_32: " + u);
                    Assertions.assertEquals('7', u.charAt(12), "Version nibble must be 7: " + u);
                    char varChar = u.charAt(16);
                    Assertions.assertTrue(varChar == '8' || varChar == '9' || varChar == 'a' || varChar == 'b',
                            "Variant nibble must be 8/9/a/b: " + u);
                    if (prev != null) {
                        Assertions.assertTrue(u.compareTo(prev) >= 0,
                                "Per-thread uuid7_32() violated monotonicity: prev=" + prev + ", cur=" + u);
                    }
                    prev = u;
                    unique32.add(u);
                }
            }
            long ns32 = System.nanoTime() - t1;
            Assertions.assertEquals(total, unique32.size(), "Expected 100% uniqueness across 50,000 uuid7_32()");

            System.out.printf(Locale.ROOT,
                    "[BENCH-2b UUIDv7] 50k uuid7() (4 threads): %.1fms (%.0f/s) | 50k uuid7_32() (4 threads): %.1fms (%.0f/s) | 100%% unique & monotonic%n",
                    ns36 / 1_000_000.0, total * 1_000_000_000.0 / Math.max(1L, ns36),
                    ns32 / 1_000_000.0, total * 1_000_000_000.0 / Math.max(1L, ns32));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @Order(6)
    void test2c_ZeroAviatorFastPathsCorrectnessAndOneMillionRowBenchmark(@TempDir Path tempDir) {
        TransformEngine engine = new TransformEngine(new SnowflakeIdGenerator(2L));
        GenericTypeMapper typeMapper = new GenericTypeMapper();

        try (IdMapStore idMapStore = new IdMapStore(tempDir.resolve("fastpath_idmap"), 200_000)) {
            idMapStore.put("PARENT_DOM", "P_001", Long.valueOf(9001L));
            idMapStore.putValue("PARENT_DOM", "P_STR", "NEW_PARENT_STR");
            idMapStore.putValue("PARENT_DOM", "P_EMPTY", "");

            final AtomicLong seqNumCounter = new AtomicLong(0L);
            final AtomicLong seqFmtCounter = new AtomicLong(0L);
            TransformEngine.TableSequenceProvider seqProvider = new TransformEngine.TableSequenceProvider() {
                @Override
                public long nextId(String seqCode) {
                    return nextAllocation(seqCode).getValue();
                }

                @Override
                public TransformEngine.TableSequenceAllocation nextAllocation(String seqCode) {
                    if ("SEQ_FMT".equals(seqCode)) {
                        return new TransformEngine.TableSequenceAllocation(seqFmtCounter.incrementAndGet(), "ORD", 6);
                    }
                    return new TransformEngine.TableSequenceAllocation(seqNumCounter.incrementAndGet(), "", 0);
                }
            };

            // --- Part A: Exhaustive Zero-Aviator Fast Path Correctness ---
            RowSchema fastSchema = new RowSchema(
                    Arrays.asList("t0.OLD_ID", "t0.RAW_NAME", "t0.ROW_MAP"),
                    Arrays.asList(CanonicalType.STRING, CanonicalType.STRING, CanonicalType.STRING));

            MappingJobDsl fastDsl = new MappingJobDsl();
            MappingJobDsl.ContextVarSpec cvSeq = new MappingJobDsl.ContextVarSpec();
            cvSeq.setName("seq1");
            cvSeq.setExpr("tableSeq('SEQ_NUM')");
            MappingJobDsl.ContextVarSpec cvRow = new MappingJobDsl.ContextVarSpec();
            cvRow.setName("lkp");
            cvRow.setExpr("t0.ROW_MAP"); // COL_REF fast path -> keeps usesAviatorEnv() == false!
            fastDsl.setContextVars(Arrays.asList(cvSeq, cvRow));

            MappingJobDsl.TargetTableSpec tgt = new MappingJobDsl.TargetTableSpec();
            tgt.setTargetId("t_fast");
            tgt.setTable("FAST_OUT");
            tgt.setFieldMappings(Arrays.asList(
                    exprField("F_SEQ_1ARG", "$ctx.seq1"),
                    exprField("F_SEQ_FMT_1ARG", "tableSeq('SEQ_FMT')"),
                    exprField("F_SEQ_2ARG", "tableSeq('SEQ_NUM', 8)"),
                    exprField("F_ID_TRIM", "idLookup('PARENT_DOM', trim(t0.OLD_ID))"),
                    exprField("F_ID_COALESCE", "coalesce(idLookup('PARENT_DOM', trim(t0.OLD_ID)), 'DEF_ID')"),
                    exprField("F_ID_IFNULL", "ifNull(idLookup('PARENT_DOM', trim(t0.OLD_ID)), 'IFNULL_ID')"),
                    exprField("F_CTX_TERNARY", "$ctx.lkp != nil ? $ctx.lkp.VAL : 'ROW_IS_NIL'"),
                    exprField("F_CTX_COALESCE", "coalesce($ctx.lkp.VAL, 'COALESCE_DEF')"),
                    exprField("F_CTX_COALESCE_TERN", "coalesce($ctx.lkp != nil ? $ctx.lkp.VAL : nil, 'COALESCE_TERN_DEF')"),
                    exprField("F_CTX_IFNULL", "ifNull($ctx.lkp.VAL, 'IFNULL_DEF')"),
                    exprField("F_TRIM_COL", "trim(t0.RAW_NAME)"),
                    exprField("F_UUID7", "uuid7()"),
                    exprField("F_UUID7_32", "uuid7_32()"),
                    exprField("F_UUID4", "uuid()"),
                    exprField("F_UUID4_32", "uuid32()")
            ));
            fastDsl.setTargets(Collections.singletonList(tgt));

            TransformEngine.PreparedTransformPlan fastPlan = engine.preparePlan(fastSchema, fastDsl, null, false);
            Assertions.assertFalse(fastPlan.usesAviatorEnv(),
                    "ALL new fast paths (TABLE_SEQ, ID_LOOKUP, CTX_PROP, TRIM_COL, UUID7/UUID7_32/UUID/UUID32) MUST stay zero-Aviator!");

            TransformEngine.TransformContext ctx = new TransformEngine.TransformContext(
                    null, null, idMapStore, null, null, seqProvider);

            // Row 1: Hit parent + Hit row map with non-null VAL
            Map<String, Object> hitMap = new LinkedHashMap<String, Object>();
            hitMap.put("VAL", "HIT_VAL");
            TargetRow out1 = engine.transformRow(
                    new RowData(new Object[]{"  P_001  ", "  Alice  ", hitMap}),
                    fastSchema, fastDsl, null, typeMapper, ctx, fastPlan).getRowsByTarget().get("t_fast").get(0);
            Assertions.assertEquals(Long.valueOf(1L), out1.getValues()[0]);
            Assertions.assertEquals("ORD000001", out1.getValues()[1]);
            Assertions.assertEquals("00000002", out1.getValues()[2]);
            Assertions.assertEquals(Long.valueOf(9001L), out1.getValues()[3]);
            Assertions.assertEquals(Long.valueOf(9001L), out1.getValues()[4]);
            Assertions.assertEquals(Long.valueOf(9001L), out1.getValues()[5]);
            Assertions.assertEquals("HIT_VAL", out1.getValues()[6]);
            Assertions.assertEquals("HIT_VAL", out1.getValues()[7]);
            Assertions.assertEquals("HIT_VAL", out1.getValues()[8]);
            Assertions.assertEquals("HIT_VAL", out1.getValues()[9]);
            Assertions.assertEquals("Alice", out1.getValues()[10]);
            Assertions.assertTrue(UUID7_36_PATTERN.matcher((String) out1.getValues()[11]).matches());
            Assertions.assertTrue(UUID7_32_PATTERN.matcher((String) out1.getValues()[12]).matches());
            Assertions.assertTrue(UUID4_36_PATTERN.matcher((String) out1.getValues()[13]).matches());
            Assertions.assertTrue(UUID4_32_PATTERN.matcher((String) out1.getValues()[14]).matches());

            // Row 2: Hit row map where column value is NULL (critical difference between ternary != nil vs coalesce!)
            Map<String, Object> nullColMap = new LinkedHashMap<String, Object>();
            nullColMap.put("VAL", null);
            TargetRow out2 = engine.transformRow(
                    new RowData(new Object[]{" P_EMPTY ", null, nullColMap}),
                    fastSchema, fastDsl, null, typeMapper, ctx, fastPlan).getRowsByTarget().get("t_fast").get(0);
            Assertions.assertEquals("", out2.getValues()[3]);
            Assertions.assertEquals("DEF_ID", out2.getValues()[4], "coalesce must treat empty string as empty");
            Assertions.assertEquals("", out2.getValues()[5], "ifNull must keep non-null empty string");
            Assertions.assertNull(out2.getValues()[6],
                    "$ctx.lkp != nil ? $ctx.lkp.VAL : 'ROW_IS_NIL' MUST return null when row exists and VAL is NULL!");
            Assertions.assertEquals("COALESCE_DEF", out2.getValues()[7],
                    "coalesce($ctx.lkp.VAL, 'COALESCE_DEF') MUST return default when VAL is NULL!");
            Assertions.assertEquals("COALESCE_TERN_DEF", out2.getValues()[8]);
            Assertions.assertEquals("IFNULL_DEF", out2.getValues()[9]);
            Assertions.assertNull(out2.getValues()[10]);

            // Row 3: Row map is null (missed lookup) AND parent ID missed
            TargetRow out3 = engine.transformRow(
                    new RowData(new Object[]{"MISS_KEY", "  Bob ", null}),
                    fastSchema, fastDsl, null, typeMapper, ctx, fastPlan).getRowsByTarget().get("t_fast").get(0);
            Assertions.assertNull(out3.getValues()[3]);
            Assertions.assertEquals("DEF_ID", out3.getValues()[4]);
            Assertions.assertEquals("IFNULL_ID", out3.getValues()[5]);
            Assertions.assertEquals("ROW_IS_NIL", out3.getValues()[6],
                    "$ctx.lkp != nil ? $ctx.lkp.VAL : 'ROW_IS_NIL' MUST return 'ROW_IS_NIL' when row is null!");
            Assertions.assertEquals("COALESCE_DEF", out3.getValues()[7]);
            Assertions.assertEquals("COALESCE_TERN_DEF", out3.getValues()[8]);
            Assertions.assertEquals("IFNULL_DEF", out3.getValues()[9]);
            Assertions.assertEquals("Bob", out3.getValues()[10]);

            // Cross-verify Row 2 & Row 3 CTX_PROP expressions against real AviatorScript (100% parity!)
            MappingJobDsl.ContextVarSpec avCv = new MappingJobDsl.ContextVarSpec();
            avCv.setName("lkp");
            avCv.setExpr("t0.ROW_MAP");
            List<Map<String, Object>> avRows = Arrays.asList(
                    Collections.<String, Object>singletonMap("t0.ROW_MAP", nullColMap),
                    Collections.<String, Object>singletonMap("t0.ROW_MAP", null));
            List<TransformEngine.ExprEvalItem> avTern = engine.evalExpressionSandbox(
                    "$ctx.lkp != nil ? $ctx.lkp.VAL : 'ROW_IS_NIL'", "EXPR", avRows, null, Collections.singletonList(avCv));
            List<TransformEngine.ExprEvalItem> avCoalTern = engine.evalExpressionSandbox(
                    "coalesce($ctx.lkp != nil ? $ctx.lkp.VAL : nil, 'COALESCE_TERN_DEF')", "EXPR", avRows, null, Collections.singletonList(avCv));
            List<TransformEngine.ExprEvalItem> avCoalDirect = engine.evalExpressionSandbox(
                    "coalesce($ctx.lkp.VAL, 'COALESCE_DEF')", "EXPR", avRows, null, Collections.singletonList(avCv));
            Assertions.assertTrue(avTern.get(0).isOk());
            Assertions.assertNull(avTern.get(0).getValue());
            Assertions.assertTrue(avTern.get(1).isOk());
            Assertions.assertEquals("ROW_IS_NIL", avTern.get(1).getValue());
            Assertions.assertTrue(avCoalTern.get(0).isOk());
            Assertions.assertEquals("COALESCE_TERN_DEF", avCoalTern.get(0).getValue());
            Assertions.assertTrue(avCoalTern.get(1).isOk());
            Assertions.assertEquals("COALESCE_TERN_DEF", avCoalTern.get(1).getValue());
            Assertions.assertTrue(avCoalDirect.get(0).isOk());
            Assertions.assertEquals("COALESCE_DEF", avCoalDirect.get(0).getValue());
            // Note: raw AviatorScript fails on bare $ctx.lkp.VAL when $ctx.lkp is null; CTX_PROP fast path safely returns COALESCE_DEF!
            Assertions.assertFalse(avCoalDirect.get(1).isOk());

            // --- Part B: 1,000,000-Row Zero-Aviator CPU Throughput Benchmark ---
            for (int i = 0; i < 10_000; i++) {
                idMapStore.put("BENCH_DOM", "PK_" + i, Long.valueOf(500_000L + i));
            }
            idMapStore.flush();

            RowSchema benchSchema = new RowSchema(
                    Arrays.asList("t0.OLD_PARENT", "t0.RAW_NAME", "t0.META"),
                    Arrays.asList(CanonicalType.STRING, CanonicalType.STRING, CanonicalType.STRING));

            MappingJobDsl benchDsl = new MappingJobDsl();
            MappingJobDsl.ContextVarSpec bCvId = new MappingJobDsl.ContextVarSpec();
            bCvId.setName("newId");
            bCvId.setExpr("tableSeq('BENCH_1M')");
            MappingJobDsl.ContextVarSpec bCvMeta = new MappingJobDsl.ContextVarSpec();
            bCvMeta.setName("meta");
            bCvMeta.setExpr("t0.META");
            benchDsl.setContextVars(Arrays.asList(bCvId, bCvMeta));

            MappingJobDsl.TargetTableSpec bTgt = new MappingJobDsl.TargetTableSpec();
            bTgt.setTargetId("t_1m");
            bTgt.setTable("OUT_1M");
            bTgt.setFieldMappings(Arrays.asList(
                    exprField("ID", "$ctx.newId"),
                    exprField("PARENT_ID", "coalesce(idLookup('BENCH_DOM', trim(t0.OLD_PARENT)), -1)"),
                    exprField("TRACE_ID", "uuid7_32()"),
                    exprField("META_TAG", "$ctx.meta != nil ? $ctx.meta.TAG : 'NONE'"),
                    exprField("CLEAN_NAME", "trim(t0.RAW_NAME)")
            ));
            benchDsl.setTargets(Collections.singletonList(bTgt));

            TransformEngine.PreparedTransformPlan benchPlan = engine.preparePlan(benchSchema, benchDsl, null, false);
            Assertions.assertFalse(benchPlan.usesAviatorEnv(), "1M-row benchmark plan MUST be zero-Aviator!");
            TransformEngine.ReusableRowEnv reusableEnv = benchPlan.newReusableEnv();

            final int ringSize = 1024;
            final RowData[] rowRing = new RowData[ringSize];
            Map<String, Object> metaHit = Collections.<String, Object>singletonMap("TAG", "ACTIVE_TAG");
            for (int i = 0; i < ringSize; i++) {
                rowRing[i] = new RowData(new Object[]{
                        " PK_" + (i % 10_000) + " ",
                        "  Customer_" + i + " ",
                        (i % 10 == 0) ? null : metaHit
                });
            }

            final long[] sinkCounter = new long[1];
            final TargetRow[] lastRowHolder = new TargetRow[1];
            TransformEngine.TargetRowSink countingSink = new TransformEngine.TargetRowSink() {
                @Override
                public void accept(String targetKey, TargetRow row) {
                    sinkCounter[0]++;
                    lastRowHolder[0] = row;
                }
            };

            // Warmup 50,000 rows for JIT compilation
            for (int i = 0; i < 50_000; i++) {
                engine.transformRowInto(rowRing[i & (ringSize - 1)], benchSchema, benchDsl, null,
                        typeMapper, ctx, benchPlan, reusableEnv, countingSink);
            }
            sinkCounter[0] = 0L;

            final int million = 1_000_000;
            long startNs = System.nanoTime();
            for (int i = 0; i < million; i++) {
                engine.transformRowInto(rowRing[i & (ringSize - 1)], benchSchema, benchDsl, null,
                        typeMapper, ctx, benchPlan, reusableEnv, countingSink);
            }
            long elapsedNs = System.nanoTime() - startNs;
            double elapsedMs = elapsedNs / 1_000_000.0;
            double rowsPerSec = million * 1_000_000_000.0 / Math.max(1L, elapsedNs);

            Assertions.assertEquals(million, sinkCounter[0]);
            Assertions.assertNotNull(lastRowHolder[0]);
            Assertions.assertTrue(lastRowHolder[0].getValues()[0] instanceof Long);
            Assertions.assertTrue(lastRowHolder[0].getValues()[1] instanceof Long);
            Assertions.assertTrue(UUID7_32_PATTERN.matcher((String) lastRowHolder[0].getValues()[2]).matches());

            System.out.printf(Locale.ROOT,
                    "[BENCH-2c TransformEngine 1M Zero-Aviator] 1,000,000 rows in %.1fms (%.0f rows/s) | usesAviatorEnv=%s%n",
                    elapsedMs, rowsPerSec, benchPlan.usesAviatorEnv());
            Assertions.assertTrue(elapsedMs < 3000.0,
                    String.format(Locale.ROOT, "1,000,000-row Zero-Aviator transform must finish in < 3000ms, took %.1fms", elapsedMs));
        }
    }

    // =========================================================================
    // 3. L1 -> L2 Off-Heap MapDB Spill Preload (OffHeapLookupStore & TargetLookupCache)
    // =========================================================================

    @Test
    @Order(7)
    void test3a_L1ToL2OffHeapSpillSinglePassConcurrentReadsAndCleanup(@TempDir Path tempDir) throws Exception {
        final String url = uniqueH2Url("l2_offheap_12k");
        final int distinctKeys = 6_000; // 6,000 keys x 2 versions = 12,000 rows!
        final Path offHeapDir = tempDir.resolve("l2_spill_tmp");
        Files.createDirectories(offHeapDir);

        try (Connection keep = DriverManager.getConnection(url, "sa", "")) {
            try (Statement st = keep.createStatement()) {
                st.execute("CREATE SCHEMA L2_SC");
                st.execute("CREATE TABLE L2_SC.DIM_PRODUCT ("
                        + "PROD_CODE VARCHAR(32), VER_NO INT, PROD_NAME VARCHAR(128), "
                        + "PRICE DECIMAL(14,2), EFF_TIME TIMESTAMP)");
            }
            keep.setAutoCommit(false);
            Timestamp baseTs = Timestamp.valueOf("2026-06-15 10:20:30");
            try (PreparedStatement ps = keep.prepareStatement("INSERT INTO L2_SC.DIM_PRODUCT VALUES (?, ?, ?, ?, ?)")) {
                // Insert all VER=1 first (rows 1..6000 -> crosses L1=3000 mid-way), then VER=2 (rows 6001..12000)
                for (int k = 1; k <= distinctKeys; k++) {
                    ps.setString(1, "PRD_" + k);
                    ps.setInt(2, 1);
                    ps.setString(3, "旧版商品_" + k);
                    ps.setBigDecimal(4, new BigDecimal(k + ".10"));
                    ps.setTimestamp(5, new Timestamp(baseTs.getTime() - 86_400_000L));
                    ps.addBatch();
                    if (k % 2000 == 0) ps.executeBatch();
                }
                ps.executeBatch();
                for (int k = 1; k <= distinctKeys; k++) {
                    ps.setString(1, "PRD_" + k);
                    ps.setInt(2, 2);
                    ps.setString(3, "核心商品中文_" + k);
                    ps.setBigDecimal(4, new BigDecimal(k + ".88"));
                    ps.setTimestamp(5, new Timestamp(baseTs.getTime() + k * 1000L));
                    ps.addBatch();
                    if (k % 2000 == 0) ps.executeBatch();
                }
                ps.executeBatch();
            }
            keep.commit();
            keep.setAutoCommit(true);

            final AtomicInteger dbQueryCount = new AtomicInteger(0);
            DynamicDataSourceManager dsManager = mockSingleH2DsManager(url, dbQueryCount);
            MigDatasource tgtDs = h2Datasource(301L);
            H2Dialect dialect = new H2Dialect();

            String lkpSql = "SELECT PROD_NAME, PRICE, EFF_TIME, VER_NO FROM L2_SC.DIM_PRODUCT WHERE PROD_CODE = ? ORDER BY VER_NO DESC";
            MappingJobDsl dsl = new MappingJobDsl();
            MappingJobDsl.ContextVarSpec cv = new MappingJobDsl.ContextVarSpec();
            cv.setName("prd");
            cv.setExpr("targetRow(\"" + lkpSql + "\", t0.PROD_CODE)");
            dsl.setContextVars(Collections.singletonList(cv));
            MappingJobDsl.TargetTableSpec tgt = new MappingJobDsl.TargetTableSpec();
            tgt.setTargetId("t1");
            tgt.setTable("OUT_PRD");
            tgt.setFieldMappings(Collections.singletonList(
                    exprField("PROD_NAME", "$ctx.prd != nil ? $ctx.prd.PROD_NAME : nil")));
            dsl.setTargets(Collections.singletonList(tgt));

            RowSchema schema = new RowSchema(
                    Collections.singletonList("t0.PROD_CODE"),
                    Collections.singletonList(CanonicalType.STRING));

            TargetLookupCache cache = new TargetLookupCache(dsManager, tgtDs, dialect, "L2_SC", "targetSql/targetRow");
            try {
                LookupBatchPrefetcher prefetcher = LookupBatchPrefetcher.compile(dsl, schema);
                long preloadStartNs = System.nanoTime();
                prefetcher.preloadSmallTables(
                        cache, null, Collections.<String>emptySet(),
                        3_000, 20_000, 15_000L, offHeapDir, new AtomicBoolean(false));
                long preloadNs = System.nanoTime() - preloadStartNs;

                int queriesAfterPreload = dbQueryCount.get();
                Assertions.assertEquals(1, queriesAfterPreload,
                        "Single-pass L1->L2 spill MUST execute strictly 1 DB query (no separate COUNT scan!)");

                TargetLookupCache.LookupDiagnosticsSnapshot preSnap = cache.snapshotDiagnostics();
                Assertions.assertTrue(preSnap.getPreloadedTables().contains("L2_SC.DIM_PRODUCT"));
                Assertions.assertTrue(preSnap.getOffHeapPreloadedTables().contains("L2_SC.DIM_PRODUCT"));
                Assertions.assertTrue(countDbFiles(offHeapDir) >= 1,
                        "Expected temporary L2 .db file to exist in offHeapDir while cache is active");

                // 8 concurrent reader threads reading 50,000 rows (hits + missing keys)
                final int readerThreads = 8;
                final int readsPerThread = 6_250; // 8 x 6,250 = 50,000 total reads
                ExecutorService pool = Executors.newFixedThreadPool(readerThreads);
                final CyclicBarrier barrier = new CyclicBarrier(readerThreads);
                List<Future<Integer>> futures = new ArrayList<Future<Integer>>(readerThreads);

                long readStartNs = System.nanoTime();
                try {
                    for (int t = 0; t < readerThreads; t++) {
                        final int threadId = t;
                        futures.add(pool.submit(new Callable<Integer>() {
                            @Override
                            public Integer call() throws Exception {
                                barrier.await();
                                int verified = 0;
                                for (int i = 0; i < readsPerThread; i++) {
                                    int globalIdx = threadId * readsPerThread + i;
                                    if (globalIdx % 10 == 0) {
                                        // Missing key -> null with 0 DB queries
                                        Map<String, Object> miss = cache.queryRow(lkpSql, new Object[]{"MISS_" + globalIdx});
                                        if (miss != null) {
                                            Assertions.fail("Expected null for missing key MISS_" + globalIdx);
                                        }
                                    } else {
                                        int k = (globalIdx % distinctKeys) + 1;
                                        Map<String, Object> hit = cache.queryRow(lkpSql, new Object[]{"PRD_" + k});
                                        if (hit == null) {
                                            Assertions.fail("Expected hit for PRD_" + k);
                                        }
                                        Assertions.assertEquals("核心商品中文_" + k, hit.get("PROD_NAME"));
                                        Assertions.assertEquals(0, new BigDecimal(k + ".88").compareTo((BigDecimal) hit.get("PRICE")));
                                        Assertions.assertEquals(new Timestamp(baseTs.getTime() + k * 1000L), hit.get("EFF_TIME"));
                                        Assertions.assertEquals(2, ((Number) hit.get("VER_NO")).intValue());
                                    }
                                    verified++;
                                }
                                return Integer.valueOf(verified);
                            }
                        }));
                    }
                    int totalVerified = 0;
                    for (Future<Integer> f : futures) {
                        totalVerified += f.get(30, TimeUnit.SECONDS).intValue();
                    }
                    Assertions.assertEquals(50_000, totalVerified);
                } finally {
                    pool.shutdownNow();
                }
                long readNs = System.nanoTime() - readStartNs;

                // Zero DB queries during all 50,000 concurrent reads (including missing keys)
                Assertions.assertEquals(queriesAfterPreload, dbQueryCount.get(),
                        "0 DB queries allowed during L2 off-heap preload reads (hits + missing keys)");

                TargetLookupCache.LookupDiagnosticsSnapshot snap = cache.snapshotDiagnostics();
                Assertions.assertEquals(50_000L, snap.getTotalRequests());
                Assertions.assertEquals(50_000L, snap.getPreloadHits());
                Assertions.assertEquals(50_000L, snap.getOffHeapPreloadHits(),
                        "offHeapPreloadHits must equal 50,000 (subset of preloadHits, zero double counting)");
                Assertions.assertEquals(0L, snap.getCacheHits());
                Assertions.assertEquals(0L, snap.getPointSqlCount());
                Assertions.assertEquals(0L, snap.getBatchSqlCount());
                Assertions.assertTrue(snap.formatSummary().contains("含L2堆外=50000"));

                System.out.printf(Locale.ROOT,
                        "[BENCH-3a L1->L2 OffHeap Spill] Preload 12k rows (1 SQL): %.1fms | 8-thread 50k reads: %.1fms (%.0f rows/s)%n",
                        preloadNs / 1_000_000.0, readNs / 1_000_000.0,
                        50_000 * 1_000_000_000.0 / Math.max(1L, readNs));

                // Also verify OffHeapLookupStore directly with numeric, temporal & composite keys
                Path directDir = tempDir.resolve("l2_direct");
                try (OffHeapLookupStore directStore = new OffHeapLookupStore(
                        directDir, 1, false, false, false, true, Collections.<String>emptySet())) {
                    LinkedHashMap<String, Object> numRow = new LinkedHashMap<String, Object>();
                    numRow.put("NAME", "数值键中文");
                    numRow.put("DT", LocalDate.of(2026, 6, 15));
                    numRow.put("LDT", LocalDateTime.of(2026, 6, 15, 12, 34, 56));
                    directStore.putRow(Long.valueOf(42L), new TargetLookupCache.CaseInsensitiveRowMap(numRow), null);
                    directStore.finishLoading();
                    TargetLookupCache.CaseInsensitiveRowMap got = directStore.lookupSingle("42");
                    Assertions.assertNotNull(got);
                    Assertions.assertEquals("数值键中文", got.get("NAME"));
                    Assertions.assertEquals(LocalDate.of(2026, 6, 15), got.get("DT"));
                    Assertions.assertEquals(LocalDateTime.of(2026, 6, 15, 12, 34, 56), got.get("LDT"));
                }
                Assertions.assertEquals(0L, countDbFiles(directDir), "Direct OffHeapLookupStore must leave 0 temp .db files");
            } finally {
                cache.close();
            }

            // CRITICAL: 0 leftover temp .db files after cache.close()
            Assertions.assertEquals(0L, countDbFiles(offHeapDir),
                    "cache.close() MUST delete all temporary L2 .db files with 0 leaks!");
            shutdownH2(keep);
        }
    }

    @Test
    @Order(8)
    void test3b_L2OffHeapPreloadOverflowAndTimeCapAbortSafety(@TempDir Path tempDir) throws Exception {
        final String url = uniqueH2Url("l2_abort_12k");
        final int totalRows = 12_000;
        final Path overflowDir = tempDir.resolve("l2_overflow_dir");
        final Path timeCapDir = tempDir.resolve("l2_timecap_dir");
        Files.createDirectories(overflowDir);
        Files.createDirectories(timeCapDir);

        try (Connection keep = DriverManager.getConnection(url, "sa", "")) {
            try (Statement st = keep.createStatement()) {
                st.execute("CREATE SCHEMA AB_SC");
                st.execute("CREATE TABLE AB_SC.BIG_DIM (CODE VARCHAR(32) PRIMARY KEY, VAL VARCHAR(64))");
            }
            keep.setAutoCommit(false);
            try (PreparedStatement ps = keep.prepareStatement("INSERT INTO AB_SC.BIG_DIM VALUES (?, ?)")) {
                for (int i = 1; i <= totalRows; i++) {
                    ps.setString(1, "K_" + i);
                    ps.setString(2, "V_" + i);
                    ps.addBatch();
                    if (i % 2000 == 0) ps.executeBatch();
                }
                ps.executeBatch();
            }
            keep.commit();
            keep.setAutoCommit(true);

            String sql = "SELECT VAL FROM AB_SC.BIG_DIM WHERE CODE = ?";
            TargetLookupCache.PreloadSpec preloadSpec = new TargetLookupCache.PreloadSpec(
                    "AB_SC", "BIG_DIM", "AB_SC.BIG_DIM", false,
                    Collections.singletonList("CODE"), Collections.singletonList("CODE"),
                    Collections.singletonList("VAL"), Collections.singletonList("VAL"),
                    Collections.<TargetLookupCache.ConstCondition>emptyList(),
                    null, null, "ASC",
                    Collections.singletonList(new TargetLookupCache.SqlPreloadBindingSpec(
                            sql, new int[]{0}, new Object[]{null}, Collections.singletonList("VAL"))),
                    Collections.<TargetLookupCache.DbLookupPreloadBindingSpec>emptyList());

            H2Dialect dialect = new H2Dialect();
            MigDatasource ds = h2Datasource(302L);

            // --- Case A: Overflow abort (l1=3,000, l2=5,000 on 12,000-row table) ---
            DynamicDataSourceManager dsManager = mockSingleH2DsManager(url, null);
            try (TargetLookupCache cache = new TargetLookupCache(dsManager, ds, dialect, "AB_SC", "targetSql/targetRow")) {
                boolean preloaded = cache.tryPreloadSmallTable(preloadSpec, 3_000, 5_000, 15_000L, overflowDir);
                Assertions.assertFalse(preloaded, "12k table with l2Threshold=5000 MUST abort and return false");
                Assertions.assertEquals(0L, countDbFiles(overflowDir),
                        "Overflow abort MUST immediately delete temp .db file (0 leaks!)");
                Assertions.assertTrue(cache.snapshotDiagnostics().getPreloadedTables().isEmpty());
                Assertions.assertTrue(cache.snapshotDiagnostics().getOffHeapPreloadedTables().isEmpty());

                // Verify job seamlessly falls back to Batch IN
                MappingJobDsl dsl = new MappingJobDsl();
                MappingJobDsl.TargetTableSpec tgt = new MappingJobDsl.TargetTableSpec();
                tgt.setTargetId("t1");
                tgt.setTable("OUT_FB");
                tgt.setFieldMappings(Collections.singletonList(
                        exprField("VAL", "targetSql(\"" + sql + "\", t0.CODE)")));
                dsl.setTargets(Collections.singletonList(tgt));

                RowSchema schema = new RowSchema(
                        Collections.singletonList("t0.CODE"),
                        Collections.singletonList(CanonicalType.STRING));
                LookupBatchPrefetcher prefetcher = LookupBatchPrefetcher.compile(dsl, schema);
                prefetcher.preloadSmallTables(cache, null, Collections.<String>emptySet(),
                        3_000, 5_000, 15_000L, overflowDir, new AtomicBoolean(false));
                Assertions.assertEquals(0L, countDbFiles(overflowDir));

                List<RowData> chunk = Arrays.asList(row("K_1"), row("K_6000"), row("K_12000"), row("K_MISSING"));
                prefetcher.prefetchChunk(chunk, schema, cache, null, 300, 150, new AtomicBoolean(false));

                Assertions.assertEquals("V_1", cache.queryScalar(sql, new Object[]{"K_1"}));
                Assertions.assertEquals("V_6000", cache.queryScalar(sql, new Object[]{"K_6000"}));
                Assertions.assertEquals("V_12000", cache.queryScalar(sql, new Object[]{"K_12000"}));
                Assertions.assertNull(cache.queryScalar(sql, new Object[]{"K_MISSING"}));

                TargetLookupCache.LookupDiagnosticsSnapshot snap = cache.snapshotDiagnostics();
                Assertions.assertEquals(1L, snap.getBatchSqlCount(), "Fallback must run Batch IN cleanly");
                Assertions.assertEquals(0L, snap.getPointSqlCount(), "Fallback Batch IN must incur 0 point SQLs");
            }

            // --- Case B: Deterministic Time-Cap Abort AFTER L1->L2 spill ---
            DynamicDataSourceManager slowDsManager = mockSlowRsH2DsManager(url, 3_500, 15L);
            try (TargetLookupCache cache = new TargetLookupCache(slowDsManager, ds, dialect, "AB_SC", "targetSql/targetRow")) {
                boolean preloaded = cache.tryPreloadSmallTable(preloadSpec, 2_000, 20_000, 5L, timeCapDir);
                Assertions.assertFalse(preloaded, "Preload exceeding maxPreloadTimeMs MUST abort and return false");
                Assertions.assertEquals(0L, countDbFiles(timeCapDir),
                        "Time-cap abort after L1->L2 spill MUST delete temp .db file (0 leaks!)");
            }

            shutdownH2(keep);
        }
    }

    // =========================================================================
    // 4. Composite Multi-Column Tuple Batch IN (2-col & 3-col) + OR Fallback + Chunk Slot
    // =========================================================================

    @Test
    @Order(9)
    void test4a_CompositeTupleBatchIn2ColAnd3ColWithConstOrderByZeroContamination() throws Exception {
        final String url = uniqueH2Url("composite_2col_3col");
        try (Connection keep = DriverManager.getConnection(url, "sa", "")) {
            try (Statement st = keep.createStatement()) {
                st.execute("CREATE SCHEMA COMP_SC");
                st.execute("CREATE TABLE COMP_SC.DIM_2COL ("
                        + "ORG_ID VARCHAR(16), BIZ_NO VARCHAR(32), STATUS VARCHAR(8), VER INT, VAL VARCHAR(64))");
                st.execute("CREATE TABLE COMP_SC.DIM_3COL ("
                        + "TENANT_ID INT, ORG_ID VARCHAR(16), BIZ_NO VARCHAR(32), STATUS VARCHAR(8), VER INT, LABEL VARCHAR(64))");
            }
            keep.setAutoCommit(false);
            try (PreparedStatement ps2 = keep.prepareStatement("INSERT INTO COMP_SC.DIM_2COL VALUES (?, ?, ?, ?, ?)");
                 PreparedStatement ps3 = keep.prepareStatement("INSERT INTO COMP_SC.DIM_3COL VALUES (?, ?, ?, ?, ?, ?)")) {
                // 10 orgs x 50 biz = 500 valid combinations; each has VER=1, VER=2 (STATUS='A') + decoy VER=99 (STATUS='I')
                for (int o = 0; o < 10; o++) {
                    String org = "ORG_" + o;
                    for (int b = 0; b < 50; b++) {
                        String biz = "BIZ_" + b;
                        int tenant = (o % 3) + 1;
                        // 2-col table
                        ps2.setString(1, org); ps2.setString(2, biz); ps2.setString(3, "A"); ps2.setInt(4, 1); ps2.setString(5, "OLD2_" + o + "_" + b); ps2.addBatch();
                        ps2.setString(1, org); ps2.setString(2, biz); ps2.setString(3, "A"); ps2.setInt(4, 2); ps2.setString(5, "WIN2_" + o + "_" + b); ps2.addBatch();
                        ps2.setString(1, org); ps2.setString(2, biz); ps2.setString(3, "I"); ps2.setInt(4, 99); ps2.setString(5, "INACTIVE_" + o + "_" + b); ps2.addBatch();

                        // 3-col table (also add cross-tenant decoy with same ORG_ID & BIZ_NO to prove zero cross-key contamination!)
                        ps3.setInt(1, tenant); ps3.setString(2, org); ps3.setString(3, biz); ps3.setString(4, "A"); ps3.setInt(5, 1); ps3.setString(6, "OLD3_" + tenant + "_" + o + "_" + b); ps3.addBatch();
                        ps3.setInt(1, tenant); ps3.setString(2, org); ps3.setString(3, biz); ps3.setString(4, "A"); ps3.setInt(5, 2); ps3.setString(6, "WIN3_" + tenant + "_" + o + "_" + b); ps3.addBatch();
                        ps3.setInt(1, tenant + 10); ps3.setString(2, org); ps3.setString(3, biz); ps3.setString(4, "A"); ps3.setInt(5, 99); ps3.setString(6, "WRONG_TENANT_" + o + "_" + b); ps3.addBatch();
                    }
                }
                // Cross-key decoy for missing combinations: ORG_0 has BIZ_999 (NOT ORG_1), and ORG_1 has BIZ_888 (NOT ORG_0)
                ps2.setString(1, "ORG_0"); ps2.setString(2, "BIZ_999"); ps2.setString(3, "A"); ps2.setInt(4, 5); ps2.setString(5, "DECOY_0_999"); ps2.addBatch();
                ps2.setString(1, "ORG_1"); ps2.setString(2, "BIZ_888"); ps2.setString(3, "A"); ps2.setInt(4, 5); ps2.setString(5, "DECOY_1_888"); ps2.addBatch();
                ps2.executeBatch();
                ps3.executeBatch();
            }
            keep.commit();
            keep.setAutoCommit(true);

            DynamicDataSourceManager dsManager = mockSingleH2DsManager(url, null);
            MigDatasource ds = h2Datasource(401L);
            H2Dialect dialect = new H2Dialect();

            String sql2 = "SELECT VAL, VER FROM COMP_SC.DIM_2COL WHERE ORG_ID = ? AND BIZ_NO = ? AND STATUS = 'A' ORDER BY VER DESC";
            String sql3 = "SELECT LABEL, VER FROM COMP_SC.DIM_3COL WHERE TENANT_ID = ? AND ORG_ID = ? AND BIZ_NO = ? AND STATUS = 'A' ORDER BY VER DESC";

            MappingJobDsl dsl = new MappingJobDsl();
            MappingJobDsl.ContextVarSpec cv2 = new MappingJobDsl.ContextVarSpec();
            cv2.setName("r2");
            cv2.setExpr("targetRow(\"" + sql2 + "\", t0.ORG_ID, t0.BIZ_NO)");
            MappingJobDsl.ContextVarSpec cv3 = new MappingJobDsl.ContextVarSpec();
            cv3.setName("r3");
            cv3.setExpr("sourceRow(\"" + sql3 + "\", t0.TENANT_ID, t0.ORG_ID, t0.BIZ_NO)");
            dsl.setContextVars(Arrays.asList(cv2, cv3));

            MappingJobDsl.TargetTableSpec tgt = new MappingJobDsl.TargetTableSpec();
            tgt.setTargetId("t1");
            tgt.setTable("OUT_COMP");
            tgt.setFieldMappings(Arrays.asList(
                    exprField("VAL2", "$ctx.r2 != nil ? $ctx.r2.VAL : nil"),
                    exprField("VER2", "$ctx.r2 != nil ? $ctx.r2.VER : nil"),
                    exprField("LBL3", "$ctx.r3 != nil ? $ctx.r3.LABEL : nil"),
                    exprField("VER3", "$ctx.r3 != nil ? $ctx.r3.VER : nil")
            ));
            dsl.setTargets(Collections.singletonList(tgt));

            RowSchema schema = new RowSchema(
                    Arrays.asList("t0.TENANT_ID", "t0.ORG_ID", "t0.BIZ_NO"),
                    Arrays.asList(CanonicalType.INT, CanonicalType.STRING, CanonicalType.STRING));

            // 600 unique tuples: 500 hits + 100 missing/cross-contamination decoys -> ceil(600/150) = 4 batches EACH!
            List<RowData> rows = new ArrayList<RowData>(600);
            for (int o = 0; o < 10; o++) {
                for (int b = 0; b < 50; b++) {
                    rows.add(row(Integer.valueOf((o % 3) + 1), "ORG_" + o, "BIZ_" + b));
                }
            }
            // Add cross-key decoy misses: (ORG_1, BIZ_999) and (ORG_0, BIZ_888) MUST return null (no cross-contamination!)
            rows.add(row(Integer.valueOf(2), "ORG_1", "BIZ_999"));
            rows.add(row(Integer.valueOf(1), "ORG_0", "BIZ_888"));
            for (int m = 2; m < 100; m++) {
                // Wrong tenant for existing (ORG_0, BIZ_0) or completely missing biz
                rows.add(row(Integer.valueOf(99), "ORG_" + (m % 10), "MISS_BIZ_" + m));
            }
            Assertions.assertEquals(600, rows.size());

            try (TargetLookupCache cache2 = new TargetLookupCache(dsManager, ds, dialect, "COMP_SC", "targetSql/targetRow");
                 TargetLookupCache cache3 = new TargetLookupCache(dsManager, ds, dialect, "COMP_SC", "sourceSql/sourceRow")) {

                LookupBatchPrefetcher prefetcher = LookupBatchPrefetcher.compile(dsl, schema);
                // Preload explicitly disabled (l1=0, l2=0)
                prefetcher.preloadSmallTables(cache2, cache3, Collections.<String>emptySet(),
                        0, 0, 15_000L, null, new AtomicBoolean(false));
                Assertions.assertTrue(cache2.snapshotDiagnostics().getPreloadedTables().isEmpty());
                Assertions.assertTrue(cache3.snapshotDiagnostics().getPreloadedTables().isEmpty());

                prefetcher.prefetchChunk(rows, schema, cache2, cache3, 300, 150, new AtomicBoolean(false));

                TransformEngine engine = new TransformEngine(new SnowflakeIdGenerator(4L));
                TransformEngine.PreparedTransformPlan plan = engine.preparePlan(schema, dsl, null, false);
                TransformEngine.TransformContext ctx = new TransformEngine.TransformContext(
                        null, null, null, cache2, cache3);

                for (int i = 0; i < rows.size(); i++) {
                    TargetRow out = engine.transformRow(rows.get(i), schema, dsl, null, dialect.typeMapper(), ctx, plan)
                            .getRowsByTarget().get("t1").get(0);
                    if (i < 500) {
                        int o = i / 50;
                        int b = i % 50;
                        int tenant = (o % 3) + 1;
                        Assertions.assertEquals("WIN2_" + o + "_" + b, out.getValues()[0], "2-col Top-1 mismatch at row " + i);
                        Assertions.assertEquals(2, ((Number) out.getValues()[1]).intValue());
                        Assertions.assertEquals("WIN3_" + tenant + "_" + o + "_" + b, out.getValues()[2], "3-col Top-1 mismatch at row " + i);
                        Assertions.assertEquals(2, ((Number) out.getValues()[3]).intValue());
                    } else {
                        Assertions.assertNull(out.getValues()[0], "2-col cross-key/missing row " + i + " MUST be null");
                        Assertions.assertNull(out.getValues()[2], "3-col cross-key/missing row " + i + " MUST be null");
                    }
                }

                TargetLookupCache.LookupDiagnosticsSnapshot snap2 = cache2.snapshotDiagnostics();
                TargetLookupCache.LookupDiagnosticsSnapshot snap3 = cache3.snapshotDiagnostics();
                Assertions.assertEquals(4L, snap2.getBatchSqlCount(), "2-col 600 keys / 150 must execute 4 batch SQLs");
                Assertions.assertEquals(0L, snap2.getPointSqlCount(), "2-col must execute 0 point SQLs");
                Assertions.assertEquals(600L, snap2.getBatchPrefetchedKeys());

                Assertions.assertEquals(4L, snap3.getBatchSqlCount(), "3-col 600 keys / 150 must execute 4 batch SQLs");
                Assertions.assertEquals(0L, snap3.getPointSqlCount(), "3-col must execute 0 point SQLs");
                Assertions.assertEquals(600L, snap3.getBatchPrefetchedKeys());
            }
            shutdownH2(keep);
        }
    }

    @Test
    @Order(10)
    void test4b_CompositeTupleInSyntaxError42000OrFallback() throws Exception {
        final String url = uniqueH2Url("composite_or_fallback");
        try (Connection keep = DriverManager.getConnection(url, "sa", "")) {
            try (Statement st = keep.createStatement()) {
                st.execute("CREATE SCHEMA OR_SC");
                st.execute("CREATE TABLE OR_SC.PAIR_DIM ("
                        + "ORG_ID VARCHAR(16), BIZ_NO VARCHAR(32), STATUS VARCHAR(8), VER INT, VAL VARCHAR(64))");
            }
            keep.setAutoCommit(false);
            try (PreparedStatement ps = keep.prepareStatement("INSERT INTO OR_SC.PAIR_DIM VALUES (?, ?, ?, ?, ?)")) {
                for (int i = 1; i <= 150; i++) {
                    String org = "O_" + (i % 5);
                    String biz = "B_" + i;
                    ps.setString(1, org); ps.setString(2, biz); ps.setString(3, "A"); ps.setInt(4, 1); ps.setString(5, "OLD_" + i); ps.addBatch();
                    ps.setString(1, org); ps.setString(2, biz); ps.setString(3, "A"); ps.setInt(4, 3); ps.setString(5, "TOP_" + i); ps.addBatch();
                }
                ps.executeBatch();
            }
            keep.commit();
            keep.setAutoCommit(true);

            final AtomicInteger tupleInRejectCount = new AtomicInteger(0);
            final AtomicInteger orFallbackCount = new AtomicInteger(0);

            DynamicDataSourceManager dsManager = Mockito.mock(DynamicDataSourceManager.class);
            Mockito.when(dsManager.getConnection(Mockito.any(MigDatasource.class))).thenAnswer(inv -> {
                Connection real = DriverManager.getConnection(url, "sa", "");
                return (Connection) Proxy.newProxyInstance(
                        Connection.class.getClassLoader(),
                        new Class<?>[]{Connection.class},
                        new InvocationHandler() {
                            @Override
                            public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
                                if ("prepareStatement".equals(method.getName()) && args != null && args.length > 0 && args[0] instanceof String) {
                                    String sqlArg = (String) args[0];
                                    if (sqlArg.contains(") IN ((")) {
                                        tupleInRejectCount.incrementAndGet();
                                        throw new SQLException("Simulated syntax error: row-value tuple IN unsupported", "42000", 1064);
                                    }
                                    if (sqlArg.contains(" OR (")) {
                                        orFallbackCount.incrementAndGet();
                                    }
                                }
                                try {
                                    return method.invoke(real, args);
                                } catch (InvocationTargetException ite) {
                                    throw ite.getTargetException();
                                }
                            }
                        });
            });

            MigDatasource ds = h2Datasource(402L);
            H2Dialect dialect = new H2Dialect();
            String sql = "SELECT VAL, VER FROM OR_SC.PAIR_DIM WHERE ORG_ID = ? AND BIZ_NO = ? AND STATUS = 'A' ORDER BY VER DESC";

            MappingJobDsl dsl = new MappingJobDsl();
            MappingJobDsl.ContextVarSpec cv = new MappingJobDsl.ContextVarSpec();
            cv.setName("p");
            cv.setExpr("targetRow(\"" + sql + "\", t0.ORG_ID, t0.BIZ_NO)");
            dsl.setContextVars(Collections.singletonList(cv));
            MappingJobDsl.TargetTableSpec tgt = new MappingJobDsl.TargetTableSpec();
            tgt.setTargetId("t1");
            tgt.setTable("OUT_OR");
            tgt.setFieldMappings(Collections.singletonList(exprField("VAL", "$ctx.p != nil ? $ctx.p.VAL : nil")));
            dsl.setTargets(Collections.singletonList(tgt));

            RowSchema schema = new RowSchema(
                    Arrays.asList("t0.ORG_ID", "t0.BIZ_NO"),
                    Arrays.asList(CanonicalType.STRING, CanonicalType.STRING));

            try (TargetLookupCache cache = new TargetLookupCache(dsManager, ds, dialect, "OR_SC", "targetSql/targetRow")) {
                LookupBatchPrefetcher prefetcher = LookupBatchPrefetcher.compile(dsl, schema);

                // Chunk 1: 110 hit tuples + 10 missing tuples = 120 tuples (splits into 50 + 50 + 20 OR sub-chunks)
                List<RowData> chunk1 = new ArrayList<RowData>(120);
                for (int i = 1; i <= 110; i++) {
                    chunk1.add(row("O_" + (i % 5), "B_" + i));
                }
                for (int m = 1; m <= 10; m++) {
                    chunk1.add(row("O_0", "MISS_" + m));
                }
                prefetcher.prefetchChunk(chunk1, schema, cache, null, 300, 150, new AtomicBoolean(false));

                for (int i = 1; i <= 110; i++) {
                    Map<String, Object> r = cache.queryRow(sql, new Object[]{"O_" + (i % 5), "B_" + i});
                    Assertions.assertNotNull(r);
                    Assertions.assertEquals("TOP_" + i, r.get("VAL"));
                    Assertions.assertEquals(3, ((Number) r.get("VER")).intValue());
                }
                for (int m = 1; m <= 10; m++) {
                    Assertions.assertNull(cache.queryRow(sql, new Object[]{"O_0", "MISS_" + m}));
                }

                // Chunk 2: 30 more tuples -> MUST go straight to OR fallback without re-triggering tuple IN error
                List<RowData> chunk2 = new ArrayList<RowData>(30);
                for (int i = 111; i <= 140; i++) {
                    chunk2.add(row("O_" + (i % 5), "B_" + i));
                }
                prefetcher.prefetchChunk(chunk2, schema, cache, null, 300, 150, new AtomicBoolean(false));
                for (int i = 111; i <= 140; i++) {
                    Map<String, Object> r = cache.queryRow(sql, new Object[]{"O_" + (i % 5), "B_" + i});
                    Assertions.assertNotNull(r);
                    Assertions.assertEquals("TOP_" + i, r.get("VAL"));
                }

                Assertions.assertEquals(1, tupleInRejectCount.get(),
                        "SQLState 42000 rejection must be remembered so chunk 2 skips tuple-IN directly");
                Assertions.assertEquals(4, orFallbackCount.get(),
                        "Chunk 1 (3 OR sub-chunks) + Chunk 2 (1 OR sub-chunk) = 4 OR-fallback queries");
                Assertions.assertEquals(0L, cache.snapshotDiagnostics().getPointSqlCount(),
                        "OR fallback must completely prevent point query downgrade");
            }
            shutdownH2(keep);
        }
    }

    @Test
    @Order(11)
    @SuppressWarnings("unchecked")
    void test4c_GcFriendlyTwoTierCacheAntiThrashingAndChunkSlotRelease() throws Exception {
        final String url = uniqueH2Url("two_tier_chunk_slot");
        final int numChunks = 20;
        final int coldPerChunk = 200; // 20 x 200 = 4,000 unique cold keys
        final int hotCount = 20;
        final int maxCacheEntries = 500;

        try (Connection keep = DriverManager.getConnection(url, "sa", "")) {
            try (Statement st = keep.createStatement()) {
                st.execute("CREATE SCHEMA GC_SC");
                st.execute("CREATE TABLE GC_SC.BIG_KV (K VARCHAR(32) PRIMARY KEY, V VARCHAR(64))");
            }
            keep.setAutoCommit(false);
            try (PreparedStatement ps = keep.prepareStatement("INSERT INTO GC_SC.BIG_KV VALUES (?, ?)")) {
                for (int h = 1; h <= hotCount; h++) {
                    ps.setString(1, "HOT_" + h);
                    ps.setString(2, "HOT_VAL_" + h);
                    ps.addBatch();
                }
                for (int c = 0; c < numChunks * coldPerChunk; c++) {
                    ps.setString(1, "COLD_" + c);
                    ps.setString(2, "COLD_VAL_" + c);
                    ps.addBatch();
                    if (c % 1000 == 0) ps.executeBatch();
                }
                ps.executeBatch();
            }
            keep.commit();
            keep.setAutoCommit(true);

            DynamicDataSourceManager dsManager = mockSingleH2DsManager(url, null);
            MigDatasource ds = h2Datasource(403L);
            H2Dialect dialect = new H2Dialect();
            String sql = "SELECT V FROM GC_SC.BIG_KV WHERE K = ?";

            MappingJobDsl dsl = new MappingJobDsl();
            MappingJobDsl.TargetTableSpec tgt = new MappingJobDsl.TargetTableSpec();
            tgt.setTargetId("t1");
            tgt.setTable("OUT_GC");
            tgt.setFieldMappings(Collections.singletonList(exprField("V", "targetSql(\"" + sql + "\", t0.K)")));
            dsl.setTargets(Collections.singletonList(tgt));

            RowSchema schema = new RowSchema(
                    Collections.singletonList("t0.K"),
                    Collections.singletonList(CanonicalType.STRING));

            Field cacheField = TargetLookupCache.class.getDeclaredField("cache");
            cacheField.setAccessible(true);
            Field chunkSlotField = TargetLookupCache.class.getDeclaredField("chunkSlot");
            chunkSlotField.setAccessible(true);

            try (TargetLookupCache cache = new TargetLookupCache(dsManager, ds, dialect, "GC_SC", "targetSql/targetRow")
                    .configureRuntime(null, null, null, 0, maxCacheEntries, 15, 500L)) {
                ConcurrentHashMap<String, Object> sharedCache = (ConcurrentHashMap<String, Object>) cacheField.get(cache);
                ThreadLocal<HashMap<String, Object>> chunkSlotTl = (ThreadLocal<HashMap<String, Object>>) chunkSlotField.get(cache);
                LookupBatchPrefetcher prefetcher = LookupBatchPrefetcher.compile(dsl, schema);

                // Run 20 chunks x (200 unique cold keys + 20 hot repeated keys)
                for (int ch = 0; ch < numChunks; ch++) {
                    List<RowData> chunk = new ArrayList<RowData>(coldPerChunk + hotCount);
                    for (int h = 1; h <= hotCount; h++) {
                        chunk.add(row("HOT_" + h));
                    }
                    int base = ch * coldPerChunk;
                    for (int c = 0; c < coldPerChunk; c++) {
                        chunk.add(row("COLD_" + (base + c)));
                    }

                    cache.beginChunkPrefetchScope();
                    try {
                        Assertions.assertNotNull(chunkSlotTl.get(), "chunkSlot must be active inside scope");
                        prefetcher.prefetchChunk(chunk, schema, cache, null, 300, 150, new AtomicBoolean(false));

                        for (int h = 1; h <= hotCount; h++) {
                            Assertions.assertEquals("HOT_VAL_" + h, cache.queryScalar(sql, new Object[]{"HOT_" + h}));
                        }
                        for (int c = 0; c < coldPerChunk; c++) {
                            Assertions.assertEquals("COLD_VAL_" + (base + c),
                                    cache.queryScalar(sql, new Object[]{"COLD_" + (base + c)}));
                        }
                        // Shared cache MUST remain bounded <= maxCacheEntries (no unbounded bloat!)
                        Assertions.assertTrue(sharedCache.size() <= maxCacheEntries,
                                "Shared cache bloated beyond maxCacheEntries (" + maxCacheEntries + "): " + sharedCache.size());
                    } finally {
                        cache.clearChunkPrefetchScope();
                    }
                    Assertions.assertNull(chunkSlotTl.get(),
                            "clearChunkPrefetchScope() MUST completely release thread's chunkSlot!");
                }

                // Verify ALL 20 hot keys survived inside shared cache without eviction!
                int survivingHotKeys = 0;
                for (int h = 1; h <= hotCount; h++) {
                    String cacheKey = TargetLookupCache.buildSqlCacheKey(sql, new Object[]{"HOT_" + h});
                    if (sharedCache.containsKey(cacheKey)) {
                        survivingHotKeys++;
                    }
                }
                Assertions.assertEquals(hotCount, survivingHotKeys,
                        "All 20 hot keys must remain resident in shared cache without being evicted by 4,000 cold keys!");

                TargetLookupCache.LookupDiagnosticsSnapshot snap = cache.snapshotDiagnostics();
                Assertions.assertEquals(0L, snap.getPointSqlCount(), "Zero point SQLs across all 20 chunks");
                // Only 4,000 cold keys + 20 hot keys on chunk 1 = 4,020 prefetched keys (0 re-fetches of hot keys in chunks 2..20!)
                Assertions.assertEquals((long) (numChunks * coldPerChunk + hotCount), snap.getBatchPrefetchedKeys(),
                        "20 hot keys must only be fetched ONCE in chunk 1 and never re-fetched across chunks 2..20");
                Assertions.assertTrue(sharedCache.size() <= maxCacheEntries);

                System.out.printf(Locale.ROOT,
                        "[BENCH-4c Two-Tier ChunkSlot] 20 chunks x (200 cold + 20 hot) = 4,400 lookups | sharedCacheSize=%d/%d | survivingHot=%d/%d | batchPrefetchedKeys=%d%n",
                        sharedCache.size(), maxCacheEntries, survivingHotKeys, hotCount, snap.getBatchPrefetchedKeys());
            }
            shutdownH2(keep);
        }
    }

    // =========================================================================
    // 5. PK-Verified Source-Lookup LEFT JOIN Pushdown (Happy Path + All Negative Guards + DryRun)
    // =========================================================================

    @Test
    @Order(12)
    void test5a_PkVerifiedSourceLookupLeftJoinPushdownHappyPath2000Rows() throws Exception {
        final String srcUrl = uniqueH2Url("pushdown_src_2k");
        final String tgtUrl = uniqueH2Url("pushdown_tgt_2k");
        final int totalRows = 2_000;

        try (Connection srcConn = DriverManager.getConnection(srcUrl, "sa", "");
             Connection tgtConn = DriverManager.getConnection(tgtUrl, "sa", "")) {
            // Setup source tables: base table + single-PK lookup table + composite-PK lookup table
            try (Statement st = srcConn.createStatement()) {
                st.execute("CREATE SCHEMA SRC_PD");
                st.execute("CREATE TABLE SRC_PD.OLD_ORDERS ("
                        + "ID BIGINT PRIMARY KEY, CUST_ID BIGINT, ORG_CODE VARCHAR(16), BIZ_NO VARCHAR(32), AMOUNT DECIMAL(12,2))");
                st.execute("CREATE TABLE SRC_PD.OLD_CUSTOMERS ("
                        + "CUST_ID BIGINT PRIMARY KEY, CUST_NAME VARCHAR(64), VIP_LEVEL VARCHAR(16), TENANT_STATUS VARCHAR(8))");
                st.execute("CREATE TABLE SRC_PD.OLD_COMP_DIM ("
                        + "ORG_CODE VARCHAR(16), BIZ_NO VARCHAR(32), DIM_LABEL VARCHAR(64), PRIMARY KEY (ORG_CODE, BIZ_NO))");
            }
            srcConn.setAutoCommit(false);
            try (PreparedStatement psCust = srcConn.prepareStatement("INSERT INTO SRC_PD.OLD_CUSTOMERS VALUES (?, ?, ?, ?)");
                 PreparedStatement psComp = srcConn.prepareStatement("INSERT INTO SRC_PD.OLD_COMP_DIM VALUES (?, ?, ?)");
                 PreparedStatement psOrd = srcConn.prepareStatement("INSERT INTO SRC_PD.OLD_ORDERS VALUES (?, ?, ?, ?, ?)")) {
                // Customers 1..400:
                // - 1..200: active with non-null VIP_LEVEL
                // - 201..300: active with NULL VIP_LEVEL (tests hit-row-with-NULL-column!)
                // - 301..400: TENANT_STATUS = 'I' (filtered out by constCondition!)
                for (int c = 1; c <= 400; c++) {
                    psCust.setLong(1, c);
                    psCust.setString(2, "客户_" + c);
                    if (c <= 200) {
                        psCust.setString(3, "VIP_" + (c % 5));
                        psCust.setString(4, "A");
                    } else if (c <= 300) {
                        psCust.setNull(3, java.sql.Types.VARCHAR);
                        psCust.setString(4, "A");
                    } else {
                        psCust.setString(3, "INACTIVE_VIP");
                        psCust.setString(4, "I");
                    }
                    psCust.addBatch();
                }
                psCust.executeBatch();

                // Composite PK dim: (ORG_0..ORG_4, BIZ_0..BIZ_19) = 100 entries; BIZ_19 has NULL DIM_LABEL
                for (int o = 0; o < 5; o++) {
                    for (int b = 0; b < 20; b++) {
                        psComp.setString(1, "ORG_" + o);
                        psComp.setString(2, "BIZ_" + b);
                        if (b == 19) {
                            psComp.setNull(3, java.sql.Types.VARCHAR);
                        } else {
                            psComp.setString(3, "DIM_" + o + "_" + b);
                        }
                        psComp.addBatch();
                    }
                }
                psComp.executeBatch();

                // 2,000 source orders covering every single hit / NULL-col / const-filtered / miss / NULL-key case
                for (int id = 1; id <= totalRows; id++) {
                    psOrd.setLong(1, id);
                    int mod = id % 5;
                    if (mod == 1) {
                        psOrd.setLong(2, ((id % 200) + 1)); // active with VIP
                    } else if (mod == 2) {
                        psOrd.setLong(2, 201 + (id % 100)); // active with NULL VIP
                    } else if (mod == 3) {
                        psOrd.setLong(2, 301 + (id % 100)); // inactive (constCondition miss)
                    } else if (mod == 4) {
                        psOrd.setLong(2, 99_000L + id);     // missing customer PK
                    } else {
                        psOrd.setNull(2, java.sql.Types.BIGINT); // NULL CUST_ID on source row
                    }
                    int o = id % 5;
                    int b = id % 25; // 0..19 exist (19 has NULL label), 20..24 miss!
                    psOrd.setString(3, "ORG_" + o);
                    psOrd.setString(4, "BIZ_" + b);
                    psOrd.setBigDecimal(5, new BigDecimal(id + ".50"));
                    psOrd.addBatch();
                    if (id % 500 == 0) psOrd.executeBatch();
                }
                psOrd.executeBatch();
            }
            srcConn.commit();
            srcConn.setAutoCommit(true);

            try (Statement st = tgtConn.createStatement()) {
                st.execute("CREATE SCHEMA TGT_PD");
                st.execute("CREATE TABLE TGT_PD.NEW_ORDERS ("
                        + "ID BIGINT PRIMARY KEY, CUST_NAME VARCHAR(64), VIP_TERNARY VARCHAR(32), "
                        + "VIP_COALESCE VARCHAR(32), SCALAR_CUST_NAME VARCHAR(64), COMP_LABEL VARCHAR(64))");
            }

            MappingJobDsl dsl = buildPushdownHappyPathDsl();
            DbDialect h2 = new H2Dialect();
            TransformEngine engine = new TransformEngine(new SnowflakeIdGenerator(5L));

            // 1) Compile with enableColumnPruning=true, enableSourceLookupJoinPushdown=true
            SourceSqlBuilder.CompiledSourceSql compiled = SourceSqlBuilder.build(
                    dsl, "SRC_PD", srcConn, h2.metadataInspector(), h2.sqlQuoter(), engine, true, true);

            Assertions.assertEquals(3, compiled.getPushedSourceLookups().size(),
                    "All 3 source lookups (cust sourceRow + comp sourceRow + cust sourceSql) MUST push down!");
            Assertions.assertTrue(compiled.getSql().contains("LEFT JOIN"),
                    "Compiled SQL must contain native LEFT JOIN: " + compiled.getSql());
            // Verify join deduplication: sourceRow and sourceSql on OLD_CUSTOMERS share 1 LEFT JOIN (__mslj0), comp gets __mslj1
            Assertions.assertTrue(compiled.getSql().contains("__mslj0"));
            Assertions.assertTrue(compiled.getSql().contains("__mslj1"));
            Assertions.assertFalse(compiled.getSql().contains("__mslj2"),
                    "Identical table+ON sourceRow & sourceSql must share a single deduplicated LEFT JOIN!");

            LookupBatchPrefetcher prefetcher = LookupBatchPrefetcher.compile(dsl, compiled.getColumnAliases());
            prefetcher.markPushedSourceLookups(compiled.getPushedSourceLookupKeys());
            Assertions.assertFalse(prefetcher.hasActiveSourceLookups(),
                    "All pushed source lookups must be marked inactive for prefetcher");

            // 2) Run full ShardPipelineWorker with a real sourceLookupCache attached to verify ZERO lookup queries!
            DynamicDataSourceManager srcDsMgr = mockSingleH2DsManager(srcUrl, null);
            MigDatasource srcDs = h2Datasource(501L);
            List<ColumnMeta> tgtCols = h2.metadataInspector().inspectTable(tgtConn, "TGT_PD", "NEW_ORDERS").getColumns();
            Map<String, List<ColumnMeta>> tgtColMap = Collections.singletonMap("t1", tgtCols);

            ExecutorService readerPool = Executors.newFixedThreadPool(2);
            try (TargetLookupCache sourceLookupCache = new TargetLookupCache(srcDsMgr, srcDs, h2, "SRC_PD", "sourceSql/sourceRow")) {
                TransformEngine.TransformContext tCtx = new TransformEngine.TransformContext(
                        null, null, null, null, sourceLookupCache);
                ShardSpec shardSpec = new ShardSpec();
                shardSpec.setShardIndex(0);
                shardSpec.setStrategy("SINGLE_STREAM");

                ShardPipelineWorker.PipelineOptions opts = new ShardPipelineWorker.PipelineOptions();
                opts.setLookupPrefetcher(prefetcher);

                ShardPipelineWorker worker = new ShardPipelineWorker();
                long startNs = System.nanoTime();
                ShardPipelineWorker.ShardMetrics metrics = worker.runShard(
                        srcConn, tgtConn, h2, h2, compiled, shardSpec, dsl, "TGT_PD", tgtColMap,
                        engine, tCtx, newNoOpDirtySink(Collections.singletonMap("NEW_ORDERS", tgtCols)),
                        readerPool, new AtomicBoolean(false), new AtomicBoolean(false),
                        500, 8, new AtomicLong(), new AtomicLong(), new AtomicLong(), opts);
                long elapsedNs = System.nanoTime() - startNs;

                Assertions.assertEquals(totalRows, metrics.readRows.get());
                Assertions.assertEquals(totalRows, metrics.writeRows.get());
                Assertions.assertEquals(0L, metrics.dirtyRows.get());

                // CRITICAL ASSERTION: ZERO lookup queries executed!
                TargetLookupCache.LookupDiagnosticsSnapshot srcSnap = sourceLookupCache.snapshotDiagnostics();
                Assertions.assertEquals(0L, srcSnap.getTotalRequests(),
                        "Pushed LEFT JOIN must bypass sourceLookupCache completely (0 totalRequests!)");
                Assertions.assertEquals(0L, srcSnap.getPointSqlCount());
                Assertions.assertEquals(0L, srcSnap.getBatchSqlCount());
                Assertions.assertEquals(0L, srcSnap.getPreloadHits());

                // Verify EVERY SINGLE ONE of the 2,000 target rows in TGT_PD.NEW_ORDERS!
                int verifiedRows = 0;
                try (Statement st = tgtConn.createStatement();
                     ResultSet rs = st.executeQuery(
                             "SELECT ID, CUST_NAME, VIP_TERNARY, VIP_COALESCE, SCALAR_CUST_NAME, COMP_LABEL FROM TGT_PD.NEW_ORDERS ORDER BY ID")) {
                    while (rs.next()) {
                        int id = rs.getInt(1);
                        String custName = rs.getString(2);
                        String vipTernary = rs.getString(3);
                        String vipCoalesce = rs.getString(4);
                        String scalarName = rs.getString(5);
                        String compLabel = rs.getString(6);

                        int mod = id % 5;
                        if (mod == 1) {
                            int c = (id % 200) + 1;
                            Assertions.assertEquals("客户_" + c, custName, "Row " + id);
                            Assertions.assertEquals("VIP_" + (c % 5), vipTernary, "Row " + id);
                            Assertions.assertEquals("VIP_" + (c % 5), vipCoalesce, "Row " + id);
                            Assertions.assertEquals("客户_" + c, scalarName, "Row " + id);
                        } else if (mod == 2) {
                            // Hit row with NULL VIP_LEVEL column: ternary MUST be null, coalesce MUST be 'DEF_VIP'!
                            int c = 201 + (id % 100);
                            Assertions.assertEquals("客户_" + c, custName, "Row " + id);
                            Assertions.assertNull(vipTernary,
                                    "Row " + id + ": hit row with NULL column MUST produce null on ($ctx.cust != nil ? $ctx.cust.VIP_LEVEL : 'NO_CUST')");
                            Assertions.assertEquals("DEF_VIP", vipCoalesce, "Row " + id);
                            Assertions.assertEquals("客户_" + c, scalarName, "Row " + id);
                        } else {
                            // constCondition miss (mod==3), missing PK (mod==4), or NULL source CUST_ID (mod==0)
                            Assertions.assertEquals("NO_CUST", custName, "Row " + id);
                            Assertions.assertEquals("NO_CUST", vipTernary, "Row " + id);
                            Assertions.assertEquals("DEF_VIP", vipCoalesce, "Row " + id);
                            Assertions.assertEquals("SCALAR_MISS", scalarName, "Row " + id);
                        }

                        int o = id % 5;
                        int b = id % 25;
                        if (b < 19) {
                            Assertions.assertEquals("DIM_" + o + "_" + b, compLabel, "Row " + id);
                        } else if (b == 19) {
                            // Composite PK hit row with NULL DIM_LABEL -> ternary ($ctx.comp != nil ? $ctx.comp.DIM_LABEL : 'NO_COMP') MUST be null!
                            Assertions.assertNull(compLabel, "Row " + id + ": hit composite row with NULL column must yield null");
                        } else {
                            Assertions.assertEquals("NO_COMP", compLabel, "Row " + id);
                        }
                        verifiedRows++;
                    }
                }
                Assertions.assertEquals(totalRows, verifiedRows);

                System.out.printf(Locale.ROOT,
                        "[BENCH-5a Source-Lookup LEFT JOIN Pushdown] 2,000 rows via ShardPipelineWorker: %.1fms (%.0f rows/s) | sourceLookupRequests=%d%n",
                        elapsedNs / 1_000_000.0, totalRows * 1_000_000_000.0 / Math.max(1L, elapsedNs),
                        srcSnap.getTotalRequests());
            } finally {
                readerPool.shutdownNow();
            }

            shutdownH2(srcConn);
            shutdownH2(tgtConn);
        }
    }

    @Test
    @Order(13)
    void test5b_SourceLookupLeftJoinPushdownAllNegativeSafetyGuardsAndDryRun() throws Exception {
        final String srcUrl = uniqueH2Url("pushdown_guards_src");
        final String tgtUrl = uniqueH2Url("pushdown_guards_tgt");

        try (Connection srcConn = DriverManager.getConnection(srcUrl, "sa", "");
             Connection tgtConn = DriverManager.getConnection(tgtUrl, "sa", "")) {
            try (Statement st = srcConn.createStatement()) {
                st.execute("CREATE SCHEMA SRC_PD");
                st.execute("CREATE TABLE SRC_PD.OLD_ORDERS ("
                        + "ID BIGINT PRIMARY KEY, CUST_ID BIGINT, ORG_CODE VARCHAR(16), BIZ_NO VARCHAR(32), AMOUNT DECIMAL(12,2))");
                st.execute("CREATE TABLE SRC_PD.OLD_CUSTOMERS ("
                        + "CUST_ID BIGINT PRIMARY KEY, CUST_NAME VARCHAR(64), VIP_LEVEL VARCHAR(16), TENANT_STATUS VARCHAR(8))");
                st.execute("CREATE TABLE SRC_PD.OLD_COMP_DIM ("
                        + "ORG_CODE VARCHAR(16), BIZ_NO VARCHAR(32), DIM_LABEL VARCHAR(64), PRIMARY KEY (ORG_CODE, BIZ_NO))");
                st.execute("CREATE TABLE SRC_PD.OLD_NON_PK ("
                        + "ROW_ID BIGINT PRIMARY KEY, BIZ_CODE VARCHAR(32), TITLE VARCHAR(64))");
                st.execute("CREATE TABLE SRC_PD.OLD_STR_PK ("
                        + "CUST_ID VARCHAR(32) PRIMARY KEY, CUST_NAME VARCHAR(64))");

                st.execute("INSERT INTO SRC_PD.OLD_CUSTOMERS VALUES (1, '客户_1', 'GOLD', 'A')");
                st.execute("INSERT INTO SRC_PD.OLD_COMP_DIM VALUES ('ORG_1', 'BIZ_1', 'DIM_1_1')");
                st.execute("INSERT INTO SRC_PD.OLD_NON_PK VALUES (10, 'BIZ_1', 'NonPkTitle')");
                st.execute("INSERT INTO SRC_PD.OLD_STR_PK VALUES ('1', 'StrPkCust')");
                st.execute("INSERT INTO SRC_PD.OLD_ORDERS VALUES (100, 1, 'ORG_1', 'BIZ_1', 99.50)");
            }
            try (Statement st = tgtConn.createStatement()) {
                st.execute("CREATE SCHEMA TGT_PD");
                st.execute("CREATE TABLE TGT_PD.NEW_ORDERS ("
                        + "ID BIGINT PRIMARY KEY, CUST_NAME VARCHAR(64), VIP_TERNARY VARCHAR(32), "
                        + "VIP_COALESCE VARCHAR(32), SCALAR_CUST_NAME VARCHAR(64), COMP_LABEL VARCHAR(64))");
            }

            DbDialect h2 = new H2Dialect();
            TransformEngine engine = new TransformEngine(new SnowflakeIdGenerator(6L));

            // Guard 1a: Non-PK match column -> MUST NOT push down
            MappingJobDsl nonPkDsl = buildSimpleSourceLookupDsl(
                    "sourceSql(\"SELECT TITLE FROM SRC_PD.OLD_NON_PK WHERE BIZ_CODE = ?\", t0.BIZ_NO)", null);
            SourceSqlBuilder.CompiledSourceSql nonPkCompiled = SourceSqlBuilder.build(
                    nonPkDsl, "SRC_PD", srcConn, h2.metadataInspector(), h2.sqlQuoter(), engine, true, true);
            Assertions.assertTrue(nonPkCompiled.getPushedSourceLookups().isEmpty(),
                    "Guard 1a FAILED: Non-PK match column MUST NOT push down!");
            Assertions.assertFalse(nonPkCompiled.getSql().contains("__mslj"));

            // Guard 1b: Partial composite PK (matching only 1 of 2 PK columns) -> MUST NOT push down
            MappingJobDsl partialPkDsl = buildSimpleSourceLookupDsl(
                    "sourceSql(\"SELECT DIM_LABEL FROM SRC_PD.OLD_COMP_DIM WHERE ORG_CODE = ?\", t0.ORG_CODE)", null);
            SourceSqlBuilder.CompiledSourceSql partialPkCompiled = SourceSqlBuilder.build(
                    partialPkDsl, "SRC_PD", srcConn, h2.metadataInspector(), h2.sqlQuoter(), engine, true, true);
            Assertions.assertTrue(partialPkCompiled.getPushedSourceLookups().isEmpty(),
                    "Guard 1b FAILED: Partial composite PK MUST NOT push down!");

            // Guard 2: Cross-type (BIGINT vs VARCHAR) match column -> MUST NOT push down
            MappingJobDsl crossTypeDsl = buildSimpleSourceLookupDsl(
                    "sourceSql(\"SELECT CUST_NAME FROM SRC_PD.OLD_STR_PK WHERE CUST_ID = ?\", t0.CUST_ID)", null);
            SourceSqlBuilder.CompiledSourceSql crossTypeCompiled = SourceSqlBuilder.build(
                    crossTypeDsl, "SRC_PD", srcConn, h2.metadataInspector(), h2.sqlQuoter(), engine, true, true);
            Assertions.assertTrue(crossTypeCompiled.getPushedSourceLookups().isEmpty(),
                    "Guard 2 FAILED: Cross-type BIGINT vs VARCHAR match column MUST NOT push down!");

            // Guard 3: ORDER BY present -> MUST NOT push down
            MappingJobDsl orderByDsl = buildSimpleSourceLookupDsl(
                    "sourceSql(\"SELECT CUST_NAME FROM SRC_PD.OLD_CUSTOMERS WHERE CUST_ID = ? ORDER BY CUST_ID DESC\", t0.CUST_ID)", null);
            SourceSqlBuilder.CompiledSourceSql orderByCompiled = SourceSqlBuilder.build(
                    orderByDsl, "SRC_PD", srcConn, h2.metadataInspector(), h2.sqlQuoter(), engine, true, true);
            Assertions.assertTrue(orderByCompiled.getPushedSourceLookups().isEmpty(),
                    "Guard 3 FAILED: Lookup with ORDER BY MUST NOT push down!");

            // Guard 4: Unqualified WHERE column colliding with lookup table column (ORA-00918 guard) -> MUST NOT push down
            MappingJobDsl collidingWhereDsl = buildSimpleSourceLookupDsl(
                    "sourceSql(\"SELECT CUST_NAME FROM SRC_PD.OLD_CUSTOMERS WHERE CUST_ID = ?\", t0.CUST_ID)",
                    "CUST_ID > 0");
            SourceSqlBuilder.CompiledSourceSql collidingWhereCompiled = SourceSqlBuilder.build(
                    collidingWhereDsl, "SRC_PD", srcConn, h2.metadataInspector(), h2.sqlQuoter(), engine, true, true);
            Assertions.assertTrue(collidingWhereCompiled.getPushedSourceLookups().isEmpty(),
                    "Guard 4 FAILED: Unqualified WHERE column colliding with lookup table column MUST NOT push down!");
            // Positive control: qualified t0.CUST_ID > 0 DOES push down safely!
            MappingJobDsl qualifiedWhereDsl = buildSimpleSourceLookupDsl(
                    "sourceSql(\"SELECT CUST_NAME FROM SRC_PD.OLD_CUSTOMERS WHERE CUST_ID = ?\", t0.CUST_ID)",
                    "t0.CUST_ID > 0");
            SourceSqlBuilder.CompiledSourceSql qualifiedWhereCompiled = SourceSqlBuilder.build(
                    qualifiedWhereDsl, "SRC_PD", srcConn, h2.metadataInspector(), h2.sqlQuoter(), engine, true, true);
            Assertions.assertEquals(1, qualifiedWhereCompiled.getPushedSourceLookups().size(),
                    "Qualified WHERE t0.CUST_ID > 0 should safely allow pushdown");

            // Guard 5: DryRunExecutor (enableSourceLookupJoinPushdown = false) -> sampleSql & sourceColumns remain untouched!
            MigDatasource srcDs = h2Datasource(511L);
            MigDatasource tgtDs = h2Datasource(512L);
            MigProject project = new MigProject();
            project.setId(55L);
            project.setSourceDsId(511L);
            project.setTargetDsId(512L);
            project.setSourceSchema("SRC_PD");
            project.setTargetSchema("TGT_PD");

            DynamicDataSourceManager dsManager = Mockito.mock(DynamicDataSourceManager.class);
            Mockito.when(dsManager.getConfiguredDynamicMaxPoolSize()).thenReturn(20);
            Mockito.when(dsManager.getConnection(Mockito.any(MigDatasource.class))).thenAnswer(inv -> {
                MigDatasource d = inv.getArgument(0);
                if (d != null && Long.valueOf(511L).equals(d.getId())) {
                    return DriverManager.getConnection(srcUrl, "sa", "");
                }
                return DriverManager.getConnection(tgtUrl, "sa", "");
            });

            DialectRegistry dialectRegistry = Mockito.mock(DialectRegistry.class);
            Mockito.when(dialectRegistry.get("H2")).thenReturn(h2);

            MetadataService metadataService = Mockito.mock(MetadataService.class);
            TableMeta srcOrdersMeta = h2.metadataInspector().inspectTable(srcConn, "SRC_PD", "OLD_ORDERS");
            TableMeta tgtOrdersMeta = h2.metadataInspector().inspectTable(tgtConn, "TGT_PD", "NEW_ORDERS");
            Mockito.when(metadataService.inspectTable(Mockito.eq(511L), Mockito.any(), Mockito.eq("OLD_ORDERS")))
                    .thenReturn(srcOrdersMeta);
            Mockito.when(metadataService.inspectTable(Mockito.eq(512L), Mockito.any(), Mockito.eq("NEW_ORDERS")))
                    .thenReturn(tgtOrdersMeta);

            DryRunExecutor dryRunExecutor = new DryRunExecutor(
                    dsManager, dialectRegistry, metadataService, new SnowflakeIdGenerator(7L));
            MappingJobDsl happyDsl = buildPushdownHappyPathDsl();

            DryRunExecutor.DryRunResult dryRes = dryRunExecutor.execute(
                    project, srcDs, tgtDs, happyDsl, Collections.<String, Map<String, String>>emptyMap(), 10);

            Assertions.assertNotNull(dryRes.getSampleSql());
            Assertions.assertFalse(dryRes.getSampleSql().contains("__mslj"),
                    "DryRunExecutor sampleSql MUST NOT inject pushed __mslj LEFT JOIN: " + dryRes.getSampleSql());
            Assertions.assertFalse(dryRes.getSampleSql().toUpperCase(Locale.ROOT).contains("LEFT JOIN"),
                    "DryRunExecutor sampleSql MUST remain untouched without LEFT JOIN: " + dryRes.getSampleSql());
            for (String srcCol : dryRes.getSourceColumns()) {
                Assertions.assertFalse(srcCol.contains("__mslj"),
                        "DryRunExecutor sourceColumns MUST remain untouched, found: " + srcCol);
            }
            Assertions.assertTrue(dryRes.getErrors().isEmpty(), "DryRun errors: " + dryRes.getErrors());
            DryRunExecutor.TargetPreview tp = dryRes.getTargets().get("t1");
            Assertions.assertNotNull(tp);
            Assertions.assertEquals(1, tp.getPreviewRows().size());
            Map<String, Object> previewRow = tp.getPreviewRows().get(0);
            Assertions.assertEquals("客户_1", previewRow.get("CUST_NAME"));
            Assertions.assertEquals("GOLD", previewRow.get("VIP_TERNARY"));
            Assertions.assertEquals("DIM_1_1", previewRow.get("COMP_LABEL"));
            Assertions.assertFalse(dryRes.getLookupDiagnostics().isEmpty(),
                    "DryRunExecutor should still execute source lookup via cache & emit lookupDiagnostics");

            shutdownH2(srcConn);
            shutdownH2(tgtConn);
        }
    }

    @Test
    @Order(15)
    void test5c_SourceLookupPushdownAlignedExpressionShapesRegression() throws Exception {
        final String srcUrl = uniqueH2Url("pushdown_shapes_src");
        try (Connection srcConn = DriverManager.getConnection(srcUrl, "sa", "")) {
            try (Statement st = srcConn.createStatement()) {
                st.execute("CREATE SCHEMA SHP_SC");
                st.execute("CREATE TABLE SHP_SC.ORD (ID BIGINT PRIMARY KEY, CUST_ID BIGINT)");
                st.execute("CREATE TABLE SHP_SC.CUST (CUST_ID BIGINT PRIMARY KEY, NAME VARCHAR(64), TAG VARCHAR(32))");
                st.execute("INSERT INTO SHP_SC.CUST VALUES (1, 'Alice', 'GOLD')");
                st.execute("INSERT INTO SHP_SC.CUST VALUES (2, 'Bob', '   ')");
                st.execute("INSERT INTO SHP_SC.CUST VALUES (3, 'Carol', '')");
                st.execute("INSERT INTO SHP_SC.CUST VALUES (4, 'Dave', NULL)");
                st.execute("INSERT INTO SHP_SC.ORD VALUES (101, 1), (102, 2), (103, 3), (104, 4), (105, 999), (106, NULL)");
            }

            DbDialect h2 = new H2Dialect();
            TransformEngine engine = new TransformEngine(new SnowflakeIdGenerator(8L));

            // All 4 aligned pushdown shapes (A, B with == nil, C with ifBlank/COALESCE, D with outer ternary + coalesce)
            MappingJobDsl dsl = new MappingJobDsl();
            MappingJobDsl.SourceSpec src = new MappingJobDsl.SourceSpec();
            src.setMode("SINGLE");
            MappingJobDsl.TableRef base = new MappingJobDsl.TableRef();
            base.setAlias("t0");
            base.setSchema("SHP_SC");
            base.setTable("ORD");
            src.setBaseTable(base);
            dsl.setSource(src);

            MappingJobDsl.ContextVarSpec cvEqNil = new MappingJobDsl.ContextVarSpec();
            cvEqNil.setName("cEq");
            cvEqNil.setExpr("t0.CUST_ID == nil ? nil : sourceRow(\"SELECT NAME, TAG FROM SHP_SC.CUST WHERE CUST_ID = ?\", t0.CUST_ID)");
            dsl.setContextVars(Collections.singletonList(cvEqNil));

            MappingJobDsl.TargetTableSpec tgt = new MappingJobDsl.TargetTableSpec();
            tgt.setTargetId("t1");
            tgt.setTable("OUT_SHP");
            tgt.setFieldMappings(Arrays.asList(
                    directField("ID", "t0.ID"),
                    exprField("EQ_NIL_NAME", "$ctx.cEq != nil ? $ctx.cEq.NAME : 'NO_ROW'"),
                    exprField("IFBLANK_TAG", "ifBlank(sourceSql(\"SELECT TAG FROM SHP_SC.CUST WHERE CUST_ID = ?\", t0.CUST_ID), 'BLANK_DEF')"),
                    exprField("OUTER_NEQ_COAL", "t0.CUST_ID != nil ? COALESCE(sourceSql(\"SELECT TAG FROM SHP_SC.CUST WHERE CUST_ID = ?\", t0.CUST_ID), 'COAL_DEF') : 'COAL_DEF'"),
                    exprField("OUTER_EQ_IFNULL", "t0.CUST_ID == nil ? 'NULL_DEF' : ifNull(sourceSql(\"SELECT TAG FROM SHP_SC.CUST WHERE CUST_ID = ?\", t0.CUST_ID), 'NULL_DEF')")
            ));
            dsl.setTargets(Collections.singletonList(tgt));

            SourceSqlBuilder.CompiledSourceSql compiled = SourceSqlBuilder.build(
                    dsl, "SHP_SC", srcConn, h2.metadataInspector(), h2.sqlQuoter(), engine, true, true);
            Assertions.assertEquals(2, compiled.getPushedSourceLookups().size(),
                    "Both sourceRow and sourceSql (deduplicated across 3 scalar refs) must push down cleanly");

            LookupBatchPrefetcher prefetcher = LookupBatchPrefetcher.compile(dsl, compiled.getColumnAliases());
            prefetcher.markPushedSourceLookups(compiled.getPushedSourceLookupKeys());
            Assertions.assertFalse(prefetcher.hasActiveSourceLookups());

            List<CanonicalType> types = new ArrayList<CanonicalType>();
            for (ColumnMeta cm : compiled.getColumnMetas()) {
                types.add(cm != null ? cm.getCanonicalType() : CanonicalType.STRING);
            }
            RowSchema rowSchema = new RowSchema(compiled.getColumnAliases(), types);
            TransformEngine.PreparedTransformPlan plan = engine.preparePlan(
                    rowSchema, dsl, null, false, compiled.getPushedSourceLookups());
            Assertions.assertFalse(plan.usesAviatorEnv(),
                    "All aligned pushdown shapes (== nil, ifBlank, outer-ternary+COALESCE/ifNull) MUST compile zero-Aviator with 0 silent N+1 fallback!");

            // Execute compiled SQL and transform all 6 rows with a live sourceLookupCache verifying 0 requests!
            DynamicDataSourceManager srcDsMgr = mockSingleH2DsManager(srcUrl, null);
            MigDatasource srcDs = h2Datasource(520L);
            try (TargetLookupCache sourceLookupCache = new TargetLookupCache(srcDsMgr, srcDs, h2, "SHP_SC", "sourceSql/sourceRow")) {
                TransformEngine.TransformContext tCtx = new TransformEngine.TransformContext(
                        null, null, null, null, sourceLookupCache);
                Map<Long, Object[]> outById = new LinkedHashMap<Long, Object[]>();
                try (Statement st = srcConn.createStatement();
                     ResultSet rs = st.executeQuery(compiled.getSql() + " ORDER BY t0.ID")) {
                    int colCount = compiled.getColumnAliases().size();
                    while (rs.next()) {
                        RowData r = new RowData(colCount);
                        for (int i = 1; i <= colCount; i++) {
                            r.set(i - 1, h2.typeMapper().readValue(rs, i, compiled.getColumnMetas().get(i - 1)));
                        }
                        TargetRow tr = engine.transformRow(r, rowSchema, dsl, null, h2.typeMapper(), tCtx, plan)
                                .getRowsByTarget().get("t1").get(0);
                        outById.put(((Number) tr.getValues()[0]).longValue(), tr.getValues());
                    }
                }
                Assertions.assertEquals(0L, sourceLookupCache.snapshotDiagnostics().getTotalRequests(),
                        "0 lookup queries allowed for all aligned pushdown shapes!");
                Assertions.assertEquals(6, outById.size());

                // ID=101 (CUST=1: Alice, 'GOLD')
                Assertions.assertEquals("Alice", outById.get(101L)[1]);
                Assertions.assertEquals("GOLD", outById.get(101L)[2]);
                Assertions.assertEquals("GOLD", outById.get(101L)[3]);
                Assertions.assertEquals("GOLD", outById.get(101L)[4]);

                // ID=102 (CUST=2: Bob, '   ' whitespace) -> ifBlank replaces '   ', COALESCE/ifNull preserve '   '
                Assertions.assertEquals("Bob", outById.get(102L)[1]);
                Assertions.assertEquals("BLANK_DEF", outById.get(102L)[2]);
                Assertions.assertEquals("   ", outById.get(102L)[3]);
                Assertions.assertEquals("   ", outById.get(102L)[4]);

                // ID=103 (CUST=3: Carol, '') -> ifBlank & COALESCE replace '', ifNull preserves ''
                Assertions.assertEquals("Carol", outById.get(103L)[1]);
                Assertions.assertEquals("BLANK_DEF", outById.get(103L)[2]);
                Assertions.assertEquals("COAL_DEF", outById.get(103L)[3]);
                Assertions.assertEquals("", outById.get(103L)[4]);

                // ID=104 (CUST=4: Dave, NULL) -> all 3 fallbacks trigger
                Assertions.assertEquals("Dave", outById.get(104L)[1]);
                Assertions.assertEquals("BLANK_DEF", outById.get(104L)[2]);
                Assertions.assertEquals("COAL_DEF", outById.get(104L)[3]);
                Assertions.assertEquals("NULL_DEF", outById.get(104L)[4]);

                // ID=105 (CUST=999 miss) & ID=106 (CUST=NULL)
                for (long missId : new long[]{105L, 106L}) {
                    Assertions.assertEquals("NO_ROW", outById.get(missId)[1]);
                    Assertions.assertEquals("BLANK_DEF", outById.get(missId)[2]);
                    Assertions.assertEquals("COAL_DEF", outById.get(missId)[3]);
                    Assertions.assertEquals("NULL_DEF", outById.get(missId)[4]);
                }
            }

            // Negative alignment check: mismatched ternary literal ('A' vs 'B') MUST NOT push down
            MappingJobDsl mismatchDsl = new MappingJobDsl();
            mismatchDsl.setSource(src);
            MappingJobDsl.TargetTableSpec mTgt = new MappingJobDsl.TargetTableSpec();
            mTgt.setTargetId("t1");
            mTgt.setTable("OUT_M");
            mTgt.setFieldMappings(Arrays.asList(
                    directField("ID", "t0.ID"),
                    exprField("MISMATCH", "t0.CUST_ID != nil ? coalesce(sourceSql(\"SELECT TAG FROM SHP_SC.CUST WHERE CUST_ID = ?\", t0.CUST_ID), 'A') : 'B'")
            ));
            mismatchDsl.setTargets(Collections.singletonList(mTgt));
            SourceSqlBuilder.CompiledSourceSql mismatchCompiled = SourceSqlBuilder.build(
                    mismatchDsl, "SHP_SC", srcConn, h2.metadataInspector(), h2.sqlQuoter(), engine, true, true);
            Assertions.assertTrue(mismatchCompiled.getPushedSourceLookups().isEmpty(),
                    "Mismatched outer ternary default ('B') vs inner coalesce default ('A') MUST NOT push down");

            shutdownH2(srcConn);
        }
    }

    // =========================================================================
    // 6. EngineTuningService 8C32G Preset & Legacy Config Compatibility
    // =========================================================================

    @Test
    @Order(14)
    void test6_EngineTuningService8c32gPresetAndLegacyConfigCompatibility(@TempDir Path tempDir) throws Exception {
        ObjectMapper om = new ObjectMapper();
        DynamicDataSourceManager dsManager = Mockito.mock(DynamicDataSourceManager.class);
        BatchOrchestrator orchestrator = Mockito.mock(BatchOrchestrator.class);
        Mockito.when(orchestrator.hasActiveBatches()).thenReturn(false);

        ExecutorService jobExec = newResizablePool(4, 8);
        ExecutorService taskExec = newResizablePool(4, 8);
        ExecutorService shardExec = newResizablePool(16, 32);
        ExecutorService readerExec = newResizablePool(16, 32);
        ExecutorService writerExec = newResizablePool(16, 32);
        try {
            // 1) Verify DEDICATED_8C32G_TURBO preset & hardware telemetry
            MigratorProperties props1 = new MigratorProperties();
            props1.setWorkDir(tempDir.toAbsolutePath().toString());
            WorkDirManager wdm1 = new WorkDirManager(props1);
            EngineTuningService svc1 = new EngineTuningService(
                    props1, wdm1, om, dsManager, orchestrator,
                    jobExec, taskExec, shardExec, readerExec, writerExec);

            EngineTuningService.EngineTuningView view = svc1.getTuningView();
            Assertions.assertTrue(view.getDetectedCpuCores() > 0, "detectedCpuCores must be > 0");
            Assertions.assertTrue(view.getDetectedJvmMaxHeapMb() > 0, "detectedJvmMaxHeapMb must be > 0");
            Assertions.assertNotNull(view.getRecommended8c32gJvmArgs());
            Assertions.assertTrue(view.getRecommended8c32gJvmArgs().contains("-Xmx16g"),
                    "recommended8c32gJvmArgs must contain -Xmx16g: " + view.getRecommended8c32gJvmArgs());

            EngineTuningService.EngineTuningPreset turbo = null;
            for (EngineTuningService.EngineTuningPreset p : view.getPresets()) {
                if ("DEDICATED_8C32G_TURBO".equals(p.getCode())) {
                    turbo = p;
                    break;
                }
            }
            Assertions.assertNotNull(turbo, "DEDICATED_8C32G_TURBO preset MUST exist");
            EngineTuningService.EngineTuningConfig tc = turbo.getConfig();
            Assertions.assertEquals(8, tc.getMaxConcurrentJobs());
            Assertions.assertEquals(32, tc.getMaxConcurrentShards());
            Assertions.assertEquals(12, tc.getSshMaxConcurrentShards());
            Assertions.assertEquals(8, tc.getMaxAutoShards());
            Assertions.assertEquals(8, tc.getDefaultParallelShards());
            Assertions.assertEquals(5000, tc.getDefaultFetchSize());
            Assertions.assertEquals(10000, tc.getDefaultBatchSize());
            Assertions.assertEquals(4, tc.getDefaultCommitBatchCount());
            Assertions.assertEquals(32, tc.getDefaultQueueCapacity());
            Assertions.assertEquals(96, tc.getMaxPoolSize());
            Assertions.assertEquals(500_000, tc.getLookupSmallTablePreloadThreshold());
            Assertions.assertEquals(5_000_000, tc.getLookupOffHeapPreloadThreshold());
            Assertions.assertEquals(1_000_000, tc.getLookupCacheMaxEntries());
            Assertions.assertEquals(500, tc.getLookupBatchSize());
            Assertions.assertEquals(200, tc.getLookupCompositeBatchSize());
            Assertions.assertEquals(60_000L, tc.getLookupPreloadMaxTimeMs());
            Assertions.assertTrue(tc.isEnableSourceLookupJoinPushdown());

            // 2) Legacy engine-tuning.json missing ALL 7 new Round-2 lookup fields -> preserves optimal defaults!
            Path legacyJsonPath = tempDir.resolve("engine-tuning.json");
            String legacyJson = "{\n"
                    + "  \"maxConcurrentJobs\": 5,\n"
                    + "  \"maxConcurrentShards\": 20,\n"
                    + "  \"sshMaxConcurrentShards\": 7,\n"
                    + "  \"maxAutoShards\": 6,\n"
                    + "  \"defaultParallelShards\": 4,\n"
                    + "  \"defaultFetchSize\": 2500,\n"
                    + "  \"defaultBatchSize\": 6000,\n"
                    + "  \"defaultCommitBatchCount\": 3,\n"
                    + "  \"defaultQueueCapacity\": 16,\n"
                    + "  \"enableAsyncWriter\": true,\n"
                    + "  \"enableColumnPruning\": true,\n"
                    + "  \"opengaussAsyncCommit\": true,\n"
                    + "  \"enableStagingUpsert\": true,\n"
                    + "  \"enableClientNotNullPrecheck\": true,\n"
                    + "  \"defaultMaxDirtyRows\": 10000,\n"
                    + "  \"defaultMaxDirtyRatio\": 0.05,\n"
                    + "  \"maxPoolSize\": 50,\n"
                    + "  \"connectionTimeoutMs\": 15000,\n"
                    + "  \"sshConnectionTimeoutMs\": 45000,\n"
                    + "  \"sshMinimumIdle\": 4,\n"
                    + "  \"oracleReadTimeoutMs\": 300000\n"
                    + "}";
            Files.write(legacyJsonPath, legacyJson.getBytes(StandardCharsets.UTF_8));

            MigratorProperties props2 = new MigratorProperties();
            props2.setWorkDir(tempDir.toAbsolutePath().toString());
            WorkDirManager wdm2 = new WorkDirManager(props2);
            EngineTuningService svc2 = new EngineTuningService(
                    props2, wdm2, om, dsManager, orchestrator,
                    jobExec, taskExec, shardExec, readerExec, writerExec);
            svc2.loadPersistedTuning();

            // Old overrides loaded
            Assertions.assertEquals(5, props2.getMaxConcurrentJobs());
            Assertions.assertEquals(20, props2.getMaxConcurrentShards());
            Assertions.assertEquals(50, props2.getMaxPoolSize());
            // All 7 missing new fields preserved at optimal defaults
            Assertions.assertEquals(50_000, props2.getLookupSmallTablePreloadThreshold());
            Assertions.assertEquals(1_500_000, props2.getLookupOffHeapPreloadThreshold());
            Assertions.assertEquals(200_000, props2.getLookupCacheMaxEntries());
            Assertions.assertEquals(300, props2.getLookupBatchSize());
            Assertions.assertEquals(150, props2.getLookupCompositeBatchSize());
            Assertions.assertEquals(25_000L, props2.getLookupPreloadMaxTimeMs());
            Assertions.assertTrue(props2.isEnableSourceLookupJoinPushdown());

            // 3) Saving intentional 0 for L1/L2 + false for enableSourceLookupJoinPushdown round-trips cleanly!
            EngineTuningService.EngineTuningConfig disableCfg = EngineTuningService.buildOptimalDefaults();
            disableCfg.setLookupSmallTablePreloadThreshold(0);
            disableCfg.setLookupOffHeapPreloadThreshold(0);
            disableCfg.setEnableSourceLookupJoinPushdown(false);
            svc2.updateTuning(disableCfg);

            MigratorProperties props3 = new MigratorProperties();
            props3.setWorkDir(tempDir.toAbsolutePath().toString());
            WorkDirManager wdm3 = new WorkDirManager(props3);
            EngineTuningService svc3 = new EngineTuningService(
                    props3, wdm3, om, dsManager, orchestrator,
                    jobExec, taskExec, shardExec, readerExec, writerExec);
            svc3.loadPersistedTuning();

            Assertions.assertEquals(0, props3.getLookupSmallTablePreloadThreshold(),
                    "Intentional L1=0 must NOT be overwritten on reload");
            Assertions.assertEquals(0, props3.getLookupOffHeapPreloadThreshold(),
                    "Intentional L2=0 must NOT be overwritten on reload");
            Assertions.assertFalse(props3.isEnableSourceLookupJoinPushdown(),
                    "Intentional enableSourceLookupJoinPushdown=false must NOT be overwritten on reload");

            // 4) Applying turbo preset resizes pools & resetDefaults cleans file
            svc3.updateTuning(tc);
            Assertions.assertEquals(32, ((ThreadPoolExecutor) shardExec).getCorePoolSize());
            Assertions.assertEquals(96, props3.getMaxPoolSize());
            svc3.resetDefaults();
            Assertions.assertFalse(Files.exists(legacyJsonPath));
            Assertions.assertEquals(16, props3.getMaxConcurrentShards());
            Assertions.assertEquals(50_000, props3.getLookupSmallTablePreloadThreshold());
            Assertions.assertEquals(1_500_000, props3.getLookupOffHeapPreloadThreshold());
            Assertions.assertTrue(props3.isEnableSourceLookupJoinPushdown());
        } finally {
            jobExec.shutdownNow();
            taskExec.shutdownNow();
            shardExec.shutdownNow();
            readerExec.shutdownNow();
            writerExec.shutdownNow();
        }
    }

    // =========================================================================
    // Helper Fixtures & Utilities
    // =========================================================================

    private static String uniqueH2Url(String prefix) {
        return "jdbc:h2:mem:mqa_" + prefix + "_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1";
    }

    private static void shutdownH2(Connection conn) {
        if (conn == null) return;
        try (Statement st = conn.createStatement()) {
            st.execute("SHUTDOWN");
        } catch (Throwable ignored) {
        }
    }

    private static MigDatasource h2Datasource(long id) {
        MigDatasource ds = new MigDatasource();
        ds.setId(id);
        ds.setDbType("H2");
        return ds;
    }

    private static DynamicDataSourceManager mockSingleH2DsManager(final String jdbcUrl, final AtomicInteger queryCounter) throws Exception {
        DynamicDataSourceManager dsManager = Mockito.mock(DynamicDataSourceManager.class);
        Mockito.when(dsManager.getConnection(Mockito.any(MigDatasource.class))).thenAnswer(inv -> {
            Connection real = DriverManager.getConnection(jdbcUrl, "sa", "");
            if (queryCounter == null) {
                return real;
            }
            return wrapConnectionQueryCounter(real, queryCounter);
        });
        return dsManager;
    }

    private static Connection wrapConnectionQueryCounter(final Connection real, final AtomicInteger queryCounter) {
        return (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[]{Connection.class},
                new InvocationHandler() {
                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
                        try {
                            Object ret = method.invoke(real, args);
                            if (ret instanceof PreparedStatement) {
                                final PreparedStatement ps = (PreparedStatement) ret;
                                return Proxy.newProxyInstance(
                                        PreparedStatement.class.getClassLoader(),
                                        new Class<?>[]{PreparedStatement.class},
                                        new InvocationHandler() {
                                            @Override
                                            public Object invoke(Object p, Method m, Object[] a) throws Throwable {
                                                if ("executeQuery".equals(m.getName())) {
                                                    queryCounter.incrementAndGet();
                                                }
                                                try {
                                                    return m.invoke(ps, a);
                                                } catch (InvocationTargetException ite) {
                                                    throw ite.getTargetException();
                                                }
                                            }
                                        });
                            }
                            return ret;
                        } catch (InvocationTargetException ite) {
                            throw ite.getTargetException();
                        }
                    }
                });
    }

    private static DynamicDataSourceManager mockSlowRsH2DsManager(final String jdbcUrl,
                                                                  final int sleepAtRow,
                                                                  final long sleepMs) throws Exception {
        DynamicDataSourceManager dsManager = Mockito.mock(DynamicDataSourceManager.class);
        Mockito.when(dsManager.getConnection(Mockito.any(MigDatasource.class))).thenAnswer(inv -> {
            final Connection real = DriverManager.getConnection(jdbcUrl, "sa", "");
            return Proxy.newProxyInstance(
                    Connection.class.getClassLoader(),
                    new Class<?>[]{Connection.class},
                    new InvocationHandler() {
                        @Override
                        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
                            try {
                                Object ret = method.invoke(real, args);
                                if (ret instanceof PreparedStatement) {
                                    final PreparedStatement ps = (PreparedStatement) ret;
                                    return Proxy.newProxyInstance(
                                            PreparedStatement.class.getClassLoader(),
                                            new Class<?>[]{PreparedStatement.class},
                                            new InvocationHandler() {
                                                @Override
                                                public Object invoke(Object p, Method m, Object[] a) throws Throwable {
                                                    try {
                                                        Object r = m.invoke(ps, a);
                                                        if ("executeQuery".equals(m.getName()) && r instanceof ResultSet) {
                                                            final ResultSet rs = (ResultSet) r;
                                                            final int[] rowNum = new int[1];
                                                            return Proxy.newProxyInstance(
                                                                    ResultSet.class.getClassLoader(),
                                                                    new Class<?>[]{ResultSet.class},
                                                                    new InvocationHandler() {
                                                                        @Override
                                                                        public Object invoke(Object rp, Method rm, Object[] ra) throws Throwable {
                                                                            if ("next".equals(rm.getName())) {
                                                                                rowNum[0]++;
                                                                                if (rowNum[0] == sleepAtRow) {
                                                                                    Thread.sleep(sleepMs);
                                                                                }
                                                                            }
                                                                            try {
                                                                                return rm.invoke(rs, ra);
                                                                            } catch (InvocationTargetException ite) {
                                                                                throw ite.getTargetException();
                                                                            }
                                                                        }
                                                                    });
                                                        }
                                                        return r;
                                                    } catch (InvocationTargetException ite) {
                                                        throw ite.getTargetException();
                                                    }
                                                }
                                            });
                                }
                                return ret;
                            } catch (InvocationTargetException ite) {
                                throw ite.getTargetException();
                            }
                        }
                    });
        });
        return dsManager;
    }

    private static long countDbFiles(Path dir) throws Exception {
        if (dir == null || !Files.exists(dir)) {
            return 0L;
        }
        try (Stream<Path> s = Files.list(dir)) {
            return s.filter(p -> {
                String name = p.getFileName().toString().toLowerCase(Locale.ROOT);
                return name.endsWith(".db") || name.contains(".db.");
            }).count();
        }
    }

    private static MappingJobDsl buildPushdownHappyPathDsl() {
        MappingJobDsl dsl = new MappingJobDsl();
        MappingJobDsl.SourceSpec src = new MappingJobDsl.SourceSpec();
        src.setMode("SINGLE");
        MappingJobDsl.TableRef base = new MappingJobDsl.TableRef();
        base.setAlias("t0");
        base.setSchema("SRC_PD");
        base.setTable("OLD_ORDERS");
        src.setBaseTable(base);
        dsl.setSource(src);

        MappingJobDsl.ContextVarSpec cvCust = new MappingJobDsl.ContextVarSpec();
        cvCust.setName("cust");
        cvCust.setExpr("t0.CUST_ID != nil ? sourceRow(\"SELECT CUST_NAME, VIP_LEVEL FROM SRC_PD.OLD_CUSTOMERS WHERE CUST_ID = ? AND TENANT_STATUS = 'A'\", t0.CUST_ID) : nil");

        MappingJobDsl.ContextVarSpec cvComp = new MappingJobDsl.ContextVarSpec();
        cvComp.setName("comp");
        cvComp.setExpr("sourceRow(\"SELECT DIM_LABEL FROM SRC_PD.OLD_COMP_DIM WHERE ORG_CODE = ? AND BIZ_NO = ?\", t0.ORG_CODE, t0.BIZ_NO)");
        dsl.setContextVars(Arrays.asList(cvCust, cvComp));

        MappingJobDsl.TargetTableSpec tgt = new MappingJobDsl.TargetTableSpec();
        tgt.setTargetId("t1");
        tgt.setSchema("TGT_PD");
        tgt.setTable("NEW_ORDERS");
        tgt.getWriteStrategy().setBatchSize(500);
        tgt.setFieldMappings(Arrays.asList(
                directField("ID", "t0.ID"),
                exprField("CUST_NAME", "$ctx.cust != nil ? $ctx.cust.CUST_NAME : 'NO_CUST'"),
                exprField("VIP_TERNARY", "$ctx.cust != nil ? $ctx.cust.VIP_LEVEL : 'NO_CUST'"),
                exprField("VIP_COALESCE", "coalesce($ctx.cust != nil ? $ctx.cust.VIP_LEVEL : nil, 'DEF_VIP')"),
                exprField("SCALAR_CUST_NAME", "coalesce(sourceSql(\"SELECT CUST_NAME FROM SRC_PD.OLD_CUSTOMERS WHERE CUST_ID = ? AND TENANT_STATUS = 'A'\", t0.CUST_ID), 'SCALAR_MISS')"),
                exprField("COMP_LABEL", "$ctx.comp != nil ? $ctx.comp.DIM_LABEL : 'NO_COMP'")
        ));
        dsl.setTargets(Collections.singletonList(tgt));
        return dsl;
    }

    private static MappingJobDsl buildSimpleSourceLookupDsl(String expr, String whereClause) {
        MappingJobDsl dsl = new MappingJobDsl();
        MappingJobDsl.SourceSpec src = new MappingJobDsl.SourceSpec();
        src.setMode("SINGLE");
        MappingJobDsl.TableRef base = new MappingJobDsl.TableRef();
        base.setAlias("t0");
        base.setSchema("SRC_PD");
        base.setTable("OLD_ORDERS");
        src.setBaseTable(base);
        src.setWhereClause(whereClause);
        dsl.setSource(src);

        MappingJobDsl.TargetTableSpec tgt = new MappingJobDsl.TargetTableSpec();
        tgt.setTargetId("t1");
        tgt.setSchema("TGT_PD");
        tgt.setTable("NEW_ORDERS");
        tgt.setFieldMappings(Arrays.asList(
                directField("ID", "t0.ID"),
                exprField("CUST_NAME", expr)
        ));
        dsl.setTargets(Collections.singletonList(tgt));
        return dsl;
    }

    private static DirtyRecordSink newNoOpDirtySink(Map<String, List<ColumnMeta>> colsByTable) {
        return new DirtyRecordSink(
                1L, "MQA_BATCH", 1L, 1L, 1000, 0.1,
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

    private static RowData row(Object... values) {
        RowData r = new RowData(values.length);
        for (int i = 0; i < values.length; i++) {
            r.set(i, values[i]);
        }
        return r;
    }

    private static ThreadPoolExecutor newResizablePool(int core, int max) {
        return new ThreadPoolExecutor(core, max, 60L, TimeUnit.SECONDS, new LinkedBlockingQueue<Runnable>());
    }
}
