package com.company.migrator.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.company.migrator.common.BizException;
import com.company.migrator.config.MetaStoreSchemaInitializer;
import com.company.migrator.controller.FullRowVerifyController;
import com.company.migrator.datasource.DynamicDataSourceManager;
import com.company.migrator.dto.dsl.MappingJobDsl;
import com.company.migrator.engine.BatchOrchestrator;
import com.company.migrator.entity.MigAuditLog;
import com.company.migrator.entity.MigDatasource;
import com.company.migrator.entity.MigExecBatch;
import com.company.migrator.entity.MigFullVerifyDiff;
import com.company.migrator.entity.MigFullVerifyRun;
import com.company.migrator.entity.MigFullVerifyTable;
import com.company.migrator.entity.MigMappingJob;
import com.company.migrator.entity.MigProject;
import com.company.migrator.mapper.MigAuditLogMapper;
import com.company.migrator.mapper.MigFullVerifyDiffMapper;
import com.company.migrator.mapper.MigFullVerifyRunMapper;
import com.company.migrator.mapper.MigFullVerifyTableMapper;
import com.company.migrator.spi.DbDialect;
import com.company.migrator.spi.DialectRegistry;
import com.company.migrator.spi.model.CanonicalType;
import com.company.migrator.spi.model.ColumnMeta;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Date;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * Comprehensive test suite for 40M-scale Async Full-Row Streaming Verification:
 * - V6 multi-dialect DDL generation & idempotent ensureSchema
 * - SORT_MERGE_PK (single PK sharded streaming merge) + safe targeted repair skipping EXTRA_IN_TARGET
 * - SORT_MERGE_COMPOSITE_PK (composite PK streaming merge)
 * - IDMAP_LOOKUP (IdMapStore batch point lookup)
 * - MULTISET_HASH (no-PK / explode / conditional route with off-heap MapDB cleanup)
 * - Global single-instance mutex with operator name resolution
 * - Migration-priority L1 block & L2 PAUSED_FOR_MIGRATION auto-pause + zero-duplicate auto-resume
 * - Startup recovery of interrupted runs & UTF-8 BOM CSV export
 */
@SpringBootTest
public class FullRowVerifyServiceTest {

    @TempDir
    static Path tempWorkDir;

    @DynamicPropertySource
    static void overrideProps(DynamicPropertyRegistry registry) {
        registry.add("migrator.work-dir", () -> tempWorkDir.toAbsolutePath().toString());
        registry.add("migrator.drivers-dir", () -> tempWorkDir.resolve("drivers").toAbsolutePath().toString());
    }

    @Autowired
    private DemoSandboxService demoSandboxService;

    @SpyBean
    private BatchOrchestrator batchOrchestrator;

    @Autowired
    private ProjectService projectService;

    @Autowired
    private DatasourceService datasourceService;

    @Autowired
    private MappingJobService mappingJobService;

    @Autowired
    private DynamicDataSourceManager dsManager;

    @Autowired
    private FullRowVerifyService fullRowVerifyService;

    @Autowired
    private FullRowVerifyController fullRowVerifyController;

    @Autowired
    private DialectRegistry dialectRegistry;

    @Autowired
    private MigFullVerifyRunMapper runMapper;

    @Autowired
    private MigFullVerifyTableMapper tableMapper;

    @Autowired
    private MigFullVerifyDiffMapper diffMapper;

    @Autowired
    private MigAuditLogMapper auditLogMapper;

    @Autowired
    @Qualifier("fullRowVerifyExecutor")
    private ExecutorService fullRowVerifyExecutor;

    @Autowired
    private ObjectMapper objectMapper;

    @AfterEach
    void cleanupAfterEach() {
        Mockito.reset(batchOrchestrator);
        RequestContextHolder.resetRequestAttributes();
        fullRowVerifyService.setPausePollIntervalMs(1500L);
        fullRowVerifyService.setQuantileShardThreshold(50_000L);
    }

    @Test
    void testV6MultiDialectDdlAndIdempotency() throws Exception {
        String[] dialects = new String[] { "DM8", "OPENGAUSS", "POSTGRESQL", "MYSQL", "ORACLE", "H2" };
        for (String dt : dialects) {
            String ddl = MetaStoreSchemaInitializer.generateFullDdlScript(dt, "MIG_CTRL");
            Assertions.assertTrue(ddl.contains("PART 1: V1 基线全量建表脚本"), dt + " should keep PART 1");
            Assertions.assertTrue(ddl.contains("PART 2: V2+ 增量结构演进脚本"), dt + " should include PART 2");
            Assertions.assertTrue(ddl.contains("增量版本 V6"), dt + " should include V6 section");

            String upper = ddl.toUpperCase();
            Assertions.assertTrue(upper.contains("MIGZYZ_FULL_VERIFY_RUN"), dt + " missing run table");
            Assertions.assertTrue(upper.contains("MIGZYZ_FULL_VERIFY_TABLE"), dt + " missing table_run table");
            Assertions.assertTrue(upper.contains("MIGZYZ_FULL_VERIFY_DIFF"), dt + " missing diff table");
            Assertions.assertTrue(upper.contains("IDX_MIGZYZ_FV_RUN_BATCH"), dt + " missing run index");
            Assertions.assertTrue(upper.contains("IDX_MIGZYZ_FV_TBL_RUN"), dt + " missing table index");
            Assertions.assertTrue(upper.contains("IDX_MIGZYZ_FV_DIFF_RUN_TBL"), dt + " missing diff run/tbl index");
            Assertions.assertTrue(upper.contains("IDX_MIGZYZ_FV_DIFF_TBL_TYPE"), dt + " missing diff tbl/type index");
        }

        // Verify V1 baseline table count remains frozen at 15
        Assertions.assertEquals(15, MetaStoreSchemaInitializer.TABLES.size());

        // Verify H2 idempotent execution preserves existing V6 data
        String memUrl = "jdbc:h2:mem:v6_idempotent_test_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1";
        try (Connection conn = DriverManager.getConnection(memUrl, "sa", "")) {
            int firstCreated = MetaStoreSchemaInitializer.ensureSchema(conn, "H2", null);
            Assertions.assertEquals(MetaStoreSchemaInitializer.allManagedTables().size(), firstCreated,
                    "All V1 baseline + incremental CREATE_TABLE tables should be created on empty DB");

            try (Statement st = conn.createStatement()) {
                st.executeUpdate("INSERT INTO migzyz_full_verify_run "
                        + "(id, project_id, batch_id, batch_no, scope_mode, status, yield_on_migration) "
                        + "VALUES (10001, 1, 2, 'B_TEST', 'ALL', 'PASSED', 'PAUSE')");
            }

            int secondCreated = MetaStoreSchemaInitializer.ensureSchema(conn, "H2", null);
            Assertions.assertEquals(0, secondCreated, "Second ensureSchema must be 100% idempotent");

            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM migzyz_full_verify_run WHERE id = 10001")) {
                Assertions.assertTrue(rs.next());
                Assertions.assertEquals(1L, rs.getLong(1), "Existing V6 row must be preserved");
            }
        }
    }

    @Test
    void testSinglePkIdMapMultisetSafeRepairAndCsvExport() throws Exception {
        DemoSandboxService.DemoInitResult init = demoSandboxService.initDemoSandbox();
        MigExecBatch batch = batchOrchestrator.startBatch(init.getProjectId(), null, false);
        Assertions.assertEquals("SUCCESS", batch.getStatus());

        // 1. Verify candidate discovery detects all strategies accurately
        List<FullRowVerifyService.FullVerifyCandidate> candidates = fullRowVerifyService.listCandidates(batch.getId());
        Assertions.assertTrue(candidates.size() >= 4, "Should discover all 4 demo target tables");
        Assertions.assertEquals(FullRowVerifyService.STRATEGY_SORT_MERGE_PK, findCandidate(candidates, "biz_order").getStrategy());
        Assertions.assertEquals(FullRowVerifyService.STRATEGY_IDMAP_LOOKUP, findCandidate(candidates, "sys_user_account").getStrategy());
        Assertions.assertEquals(FullRowVerifyService.STRATEGY_MULTISET_HASH, findCandidate(candidates, "sys_user_profile").getStrategy());
        Assertions.assertEquals(FullRowVerifyService.STRATEGY_MULTISET_HASH, findCandidate(candidates, "sys_user_tag").getStrategy());
        Assertions.assertTrue(findCandidate(candidates, "sys_user_account").getNonDeterministicCols().contains("migrated_at"));

        // 2. Run full verification across ALL 4 tables
        //    Note: DemoSandbox deliberately seeds 3 oversized dirty rows in OLD_CUSTOMER -> sys_user_account has 196 src vs 193 tgt (3 MISSING),
        //    while biz_order (SORT_MERGE_PK), sys_user_profile (MULTISET_HASH), sys_user_tag (MULTISET_HASH) must all PASS 100%!
        FullRowVerifyService.FullVerifyStartReq allReq = new FullRowVerifyService.FullVerifyStartReq();
        allReq.setParallelTables(2);
        allReq.setShardsPerTable(4);
        FullRowVerifyService.FullVerifyRunDetail started = fullRowVerifyService.startFullVerify(batch.getId(), allReq);
        FullRowVerifyService.FullVerifyRunDetail allDone = awaitRunFinished(batch.getId(), started.getId(), 30000L);

        Assertions.assertEquals(0, allDone.getTableFailed(), "No table should fail: " + allDone);
        Assertions.assertEquals(FullRowVerifyService.STATUS_PASSED, findTableDetail(allDone, "biz_order").getStatus());
        Assertions.assertEquals(FullRowVerifyService.STATUS_PASSED, findTableDetail(allDone, "sys_user_profile").getStatus());
        Assertions.assertEquals(FullRowVerifyService.STATUS_PASSED, findTableDetail(allDone, "sys_user_tag").getStatus());
        FullRowVerifyService.FullVerifyTableDetail userAcc = findTableDetail(allDone, "sys_user_account");
        Assertions.assertNotNull(userAcc);
        Assertions.assertEquals(FullRowVerifyService.STRATEGY_IDMAP_LOOKUP, userAcc.getStrategy());
        Assertions.assertEquals(196L, userAcc.getSourceRows());
        Assertions.assertEquals(193L, userAcc.getTargetRows());
        Assertions.assertEquals(3L, userAcc.getMissingRows(), "Exactly 3 dirty-isolated source rows missing in sys_user_account");
        Assertions.assertEquals(0L, userAcc.getMismatchRows(), "All 193 migrated rows must match 100%");
        Assertions.assertEquals(0L, userAcc.getExtraRows(), "No extra rows in sys_user_account");
        Assertions.assertEquals(0, countLeftoverFullVerifyMapDbFiles(), "All temporary MapDB files must be deleted");

        // 3. Corrupt modern.biz_order with MISSING + MISMATCH + EXTRA
        MigProject project = projectService.getById(init.getProjectId());
        MigDatasource tgtDs = datasourceService.getEntityRaw(project.getTargetDsId());
        try (Connection tgtConn = dsManager.getConnection(tgtDs);
             Statement st = tgtConn.createStatement()) {
            Assertions.assertEquals(1, st.executeUpdate("DELETE FROM modern.biz_order WHERE id = 900010"));
            Assertions.assertEquals(1, st.executeUpdate("UPDATE modern.biz_order SET amount = amount + 99.25, channel = 'WRONG' WHERE id = 900120"));
            Assertions.assertEquals(1, st.executeUpdate(
                    "INSERT INTO modern.biz_order (id, user_id, order_no, channel, amount, created_at) "
                            + "VALUES (999999, 1, 'EXTRA_ORD_999', 'WEB', 12.34, CURRENT_TIMESTAMP)"));
            if (!tgtConn.getAutoCommit()) tgtConn.commit();
        }

        // 4. Re-run single-PK full verify on biz_order
        FullRowVerifyService.FullVerifyStartReq orderReq = new FullRowVerifyService.FullVerifyStartReq();
        orderReq.setTargetTables(Collections.singletonList("biz_order"));
        orderReq.setShardsPerTable(4);
        FullRowVerifyService.FullVerifyRunDetail orderStart = fullRowVerifyService.startFullVerify(batch.getId(), orderReq);
        FullRowVerifyService.FullVerifyRunDetail orderDone = awaitRunFinished(batch.getId(), orderStart.getId(), 20000L);

        Assertions.assertEquals(FullRowVerifyService.STATUS_DIFF, orderDone.getStatus());
        Assertions.assertEquals(1, orderDone.getTables().size());
        FullRowVerifyService.FullVerifyTableDetail tbl = orderDone.getTables().get(0);
        Assertions.assertEquals(FullRowVerifyService.STRATEGY_SORT_MERGE_PK, tbl.getStrategy());
        Assertions.assertEquals(1L, tbl.getMissingRows());
        Assertions.assertEquals(1L, tbl.getMismatchRows());
        Assertions.assertEquals(1L, tbl.getExtraRows());
        Assertions.assertEquals(3L, tbl.getDiffRows());

        FullRowVerifyService.FullVerifyDiffPage diffPage = fullRowVerifyService.pageDiffs(
                batch.getId(), orderDone.getId(), tbl.getId(), null, null, 1, 20);
        Assertions.assertEquals(3L, diffPage.getTotal());

        // 5. Verify UTF-8 BOM CSV export
        ByteArrayOutputStream csvOut = new ByteArrayOutputStream();
        fullRowVerifyService.exportCsv(batch.getId(), orderDone.getId(), tbl.getId(), csvOut);
        byte[] csvBytes = csvOut.toByteArray();
        Assertions.assertTrue(csvBytes.length > 3);
        Assertions.assertEquals((byte) 0xEF, csvBytes[0]);
        Assertions.assertEquals((byte) 0xBB, csvBytes[1]);
        Assertions.assertEquals((byte) 0xBF, csvBytes[2]);
        String csvText = new String(csvBytes, 3, csvBytes.length - 3, StandardCharsets.UTF_8);
        Assertions.assertTrue(csvText.contains("900010"));
        Assertions.assertTrue(csvText.contains("900120"));
        Assertions.assertTrue(csvText.contains("999999"));

        // 6. Execute safe targeted repair passing ALL 3 diff IDs (including EXTRA_IN_TARGET!)
        List<Long> allDiffIds = new ArrayList<Long>();
        for (FullRowVerifyService.FullVerifyDiffItem item : diffPage.getRecords()) {
            allDiffIds.add(item.getId());
        }
        FullRowVerifyService.FullVerifyRepairReq repairReq = new FullRowVerifyService.FullVerifyRepairReq();
        repairReq.setDiffIds(allDiffIds);
        FullRowVerifyService.FullVerifyRepairResult repairRes =
                fullRowVerifyService.repairDiffs(batch.getId(), orderDone.getId(), tbl.getId(), repairReq);

        Assertions.assertEquals(3, repairRes.getRequestedCount());
        Assertions.assertEquals(2, repairRes.getRepairedCount(), "MISSING + MISMATCH should be repaired");
        Assertions.assertEquals(0, repairRes.getFailedCount());
        Assertions.assertEquals(1, repairRes.getSkippedExtraCount(), "EXTRA_IN_TARGET must be skipped safely");

        // Confirm EXTRA row (999999) was NEVER deleted!
        try (Connection tgtConn = dsManager.getConnection(tgtDs);
             Statement st = tgtConn.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM modern.biz_order WHERE id = 999999")) {
            Assertions.assertTrue(rs.next());
            Assertions.assertEquals(1L, rs.getLong(1), "Safe repair MUST NEVER delete EXTRA_IN_TARGET rows");
        }

        // Verify fixStatus updated in migzyz_full_verify_diff
        FullRowVerifyService.FullVerifyDiffPage afterRepairPage = fullRowVerifyService.pageDiffs(
                batch.getId(), orderDone.getId(), tbl.getId(), null, null, 1, 20);
        int fixedCnt = 0;
        int unfixedExtraCnt = 0;
        for (FullRowVerifyService.FullVerifyDiffItem item : afterRepairPage.getRecords()) {
            if ("FIXED".equals(item.getFixStatus())) fixedCnt++;
            if (FullRowVerifyService.DIFF_EXTRA.equals(item.getDiffType()) && "UNFIXED".equals(item.getFixStatus())) {
                unfixedExtraCnt++;
            }
        }
        Assertions.assertEquals(2, fixedCnt);
        Assertions.assertEquals(1, unfixedExtraCnt);

        // Clean up extra row and confirm biz_order passes 100% again
        try (Connection tgtConn = dsManager.getConnection(tgtDs);
             Statement st = tgtConn.createStatement()) {
            st.executeUpdate("DELETE FROM modern.biz_order WHERE id = 999999");
            if (!tgtConn.getAutoCommit()) tgtConn.commit();
        }
        FullRowVerifyService.FullVerifyRunDetail verifyAgain = awaitRunFinished(
                batch.getId(), fullRowVerifyService.startFullVerify(batch.getId(), orderReq).getId(), 20000L);
        Assertions.assertEquals(FullRowVerifyService.STATUS_PASSED, verifyAgain.getStatus());
        Assertions.assertEquals(0L, verifyAgain.getDiffRows());
    }

    @Test
    void testCompositePkAndNoPkMultisetHashVerification() throws Exception {
        DemoSandboxService.DemoInitResult init = demoSandboxService.initDemoSandbox();
        MigProject project = projectService.getById(init.getProjectId());
        MigDatasource srcDs = datasourceService.getEntityRaw(project.getSourceDsId());
        MigDatasource tgtDs = datasourceService.getEntityRaw(project.getTargetDsId());

        // Create composite-PK table & no-PK table in source and target DBs
        try (Connection srcConn = dsManager.getConnection(srcDs);
             Statement st = srcConn.createStatement()) {
            st.execute("DROP TABLE IF EXISTS LEGACY.COMP_ITEM");
            st.execute("CREATE TABLE LEGACY.COMP_ITEM ("
                    + "TENANT_ID BIGINT NOT NULL, ITEM_CODE VARCHAR(32) NOT NULL, "
                    + "ITEM_NAME VARCHAR(64), PRICE DECIMAL(12,2), "
                    + "PRIMARY KEY (TENANT_ID, ITEM_CODE))");
            st.execute("DROP TABLE IF EXISTS LEGACY.NOPK_EVENT");
            st.execute("CREATE TABLE LEGACY.NOPK_EVENT ("
                    + "EVENT_TYPE VARCHAR(32), PAYLOAD VARCHAR(64), AMOUNT DECIMAL(12,2))");
            try (PreparedStatement ps = srcConn.prepareStatement(
                    "INSERT INTO LEGACY.COMP_ITEM (TENANT_ID, ITEM_CODE, ITEM_NAME, PRICE) VALUES (?, ?, ?, ?)")) {
                for (int t = 1; t <= 3; t++) {
                    for (int i = 1; i <= 10; i++) {
                        ps.setLong(1, t);
                        ps.setString(2, String.format("CODE_%02d", Integer.valueOf(i)));
                        ps.setString(3, "Item-" + t + "-" + i);
                        ps.setBigDecimal(4, new BigDecimal(t * 100 + i).setScale(2));
                        ps.addBatch();
                    }
                }
                ps.executeBatch();
            }
            try (PreparedStatement ps = srcConn.prepareStatement(
                    "INSERT INTO LEGACY.NOPK_EVENT (EVENT_TYPE, PAYLOAD, AMOUNT) VALUES (?, ?, ?)")) {
                for (int i = 1; i <= 20; i++) {
                    ps.setString(1, "EVT_" + (i % 4));
                    ps.setString(2, "P_" + i);
                    ps.setBigDecimal(3, new BigDecimal(i * 10).setScale(2));
                    ps.addBatch();
                }
                ps.executeBatch();
            }
            if (!srcConn.getAutoCommit()) srcConn.commit();
        }

        try (Connection tgtConn = dsManager.getConnection(tgtDs);
             Statement st = tgtConn.createStatement()) {
            st.execute("DROP TABLE IF EXISTS modern.comp_item");
            st.execute("CREATE TABLE modern.comp_item ("
                    + "tenant_id BIGINT NOT NULL, item_code VARCHAR(32) NOT NULL, "
                    + "item_name VARCHAR(64), price DECIMAL(12,2), "
                    + "PRIMARY KEY (tenant_id, item_code))");
            st.execute("DROP TABLE IF EXISTS modern.nopk_event");
            st.execute("CREATE TABLE modern.nopk_event ("
                    + "event_type VARCHAR(32), payload VARCHAR(64), amount DECIMAL(12,2))");
            if (!tgtConn.getAutoCommit()) tgtConn.commit();
        }

        MigMappingJob compJob = upsertSimpleDirectJob(project.getId(), "JOB_COMP_ITEM", "联合主键测试表",
                "LEGACY", "COMP_ITEM", Arrays.asList("TENANT_ID", "ITEM_CODE"),
                "modern", "comp_item",
                new String[][] {
                        { "tenant_id", "TENANT_ID" },
                        { "item_code", "ITEM_CODE" },
                        { "item_name", "ITEM_NAME" },
                        { "price", "PRICE" }
                });
        MigMappingJob noPkJob = upsertSimpleDirectJob(project.getId(), "JOB_NOPK_EVENT", "无主键事件测试表",
                "LEGACY", "NOPK_EVENT", Collections.<String>emptyList(),
                "modern", "nopk_event",
                new String[][] {
                        { "event_type", "EVENT_TYPE" },
                        { "payload", "PAYLOAD" },
                        { "amount", "AMOUNT" }
                });

        try {
            MigExecBatch batch = batchOrchestrator.startBatch(
                    project.getId(), Arrays.asList(compJob.getId(), noPkJob.getId()), false);
            Assertions.assertEquals("SUCCESS", batch.getStatus());

            // Verify candidate strategies
            List<FullRowVerifyService.FullVerifyCandidate> cands = fullRowVerifyService.listCandidates(batch.getId());
            Assertions.assertEquals(FullRowVerifyService.STRATEGY_SORT_MERGE_COMPOSITE_PK,
                    findCandidate(cands, "comp_item").getStrategy());
            Assertions.assertEquals(FullRowVerifyService.STRATEGY_MULTISET_HASH,
                    findCandidate(cands, "nopk_event").getStrategy());

            // Baseline must PASS 100%
            FullRowVerifyService.FullVerifyRunDetail baseDone = awaitRunFinished(
                    batch.getId(), fullRowVerifyService.startFullVerify(batch.getId(), new FullRowVerifyService.FullVerifyStartReq()).getId(), 20000L);
            Assertions.assertEquals(FullRowVerifyService.STATUS_PASSED, baseDone.getStatus());
            Assertions.assertEquals(0L, baseDone.getDiffRows());

            // Tamper both tables
            try (Connection tgtConn = dsManager.getConnection(tgtDs);
                 Statement st = tgtConn.createStatement()) {
                // Composite PK: 1 missing, 1 mismatch, 1 extra
                Assertions.assertEquals(1, st.executeUpdate(
                        "DELETE FROM modern.comp_item WHERE tenant_id = 1 AND item_code = 'CODE_02'"));
                Assertions.assertEquals(1, st.executeUpdate(
                        "UPDATE modern.comp_item SET price = 8888.88 WHERE tenant_id = 2 AND item_code = 'CODE_05'"));
                Assertions.assertEquals(1, st.executeUpdate(
                        "INSERT INTO modern.comp_item (tenant_id, item_code, item_name, price) VALUES (9, 'CODE_99', 'Ghost', 1.00)"));

                // No-PK table: 1 missing, 1 extra
                Assertions.assertEquals(1, st.executeUpdate(
                        "DELETE FROM modern.nopk_event WHERE payload = 'P_3'"));
                Assertions.assertEquals(1, st.executeUpdate(
                        "INSERT INTO modern.nopk_event (event_type, payload, amount) VALUES ('EVT_X', 'EXTRA_P', 777.00)"));
                if (!tgtConn.getAutoCommit()) tgtConn.commit();
            }

            FullRowVerifyService.FullVerifyRunDetail diffDone = awaitRunFinished(
                    batch.getId(), fullRowVerifyService.startFullVerify(batch.getId(), new FullRowVerifyService.FullVerifyStartReq()).getId(), 20000L);
            Assertions.assertEquals(FullRowVerifyService.STATUS_DIFF, diffDone.getStatus());

            FullRowVerifyService.FullVerifyTableDetail compTbl = findTableDetail(diffDone, "comp_item");
            Assertions.assertNotNull(compTbl);
            Assertions.assertEquals(1L, compTbl.getMissingRows());
            Assertions.assertEquals(1L, compTbl.getMismatchRows());
            Assertions.assertEquals(1L, compTbl.getExtraRows());

            FullRowVerifyService.FullVerifyTableDetail noPkTbl = findTableDetail(diffDone, "nopk_event");
            Assertions.assertNotNull(noPkTbl);
            Assertions.assertEquals(1L, noPkTbl.getMissingRows());
            Assertions.assertEquals(1L, noPkTbl.getExtraRows());
            Assertions.assertEquals(0, countLeftoverFullVerifyMapDbFiles(), "MapDB file must be cleaned up after MULTISET_HASH");
        } finally {
            mappingJobService.delete(compJob.getId());
            mappingJobService.delete(noPkJob.getId());
        }
    }

    @Test
    void testGlobalSingleInstanceLockAndMigrationYieldPauseResume() throws Exception {
        DemoSandboxService.DemoInitResult init = demoSandboxService.initDemoSandbox();
        MigExecBatch batch = batchOrchestrator.startBatch(init.getProjectId(), null, false);
        Assertions.assertEquals("SUCCESS", batch.getStatus());

        // 1. L1 guard: same project migrating must reject startFullVerify immediately
        Mockito.doReturn(true).when(batchOrchestrator).isProjectMigrating(init.getProjectId());
        BizException l1Ex = Assertions.assertThrows(BizException.class, () -> {
            FullRowVerifyService.FullVerifyStartReq req = new FullRowVerifyService.FullVerifyStartReq();
            req.setTargetTables(Collections.singletonList("biz_order"));
            fullRowVerifyService.startFullVerify(batch.getId(), req);
        });
        Assertions.assertTrue(l1Ex.getMessage().contains("正在执行迁移"), "L1 block message: " + l1Ex.getMessage());
        Mockito.doCallRealMethod().when(batchOrchestrator).isProjectMigrating(init.getProjectId());

        // 2. Simulate operator IP 99.6.147.81 (苏鑫哲 in AuditOperatorDirectoryService)
        MockHttpServletRequest mockReq = new MockHttpServletRequest();
        mockReq.setRemoteAddr("99.6.147.81");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(mockReq));

        // 3. Configure mid-stream migration trigger (L2 PAUSED_FOR_MIGRATION)
        fullRowVerifyService.setPausePollIntervalMs(50L);
        final AtomicBoolean migrationActive = new AtomicBoolean(false);
        final AtomicInteger pollCalls = new AtomicInteger(0);
        Mockito.doAnswer(inv -> {
            int n = pollCalls.incrementAndGet();
            if (n == 3) {
                // Trigger active migration right in the middle of streaming cursor!
                migrationActive.set(true);
            }
            return Integer.valueOf(migrationActive.get() ? 1 : 0);
        }).when(batchOrchestrator).getActiveBatchCount();
        Mockito.doAnswer(inv -> migrationActive.get()
                ? Collections.singletonList("B_MIG_YIELD_999")
                : Collections.<String>emptyList()
        ).when(batchOrchestrator).getActiveBatchNumbers();

        FullRowVerifyService.FullVerifyStartReq req = new FullRowVerifyService.FullVerifyStartReq();
        req.setTargetTables(Collections.singletonList("biz_order"));
        req.setShardsPerTable(1); // single shard ensures mid-stream cursor check hits at row 100
        req.setYieldOnMigration(FullRowVerifyService.YIELD_PAUSE);

        FullRowVerifyService.FullVerifyRunDetail started = fullRowVerifyService.startFullVerify(batch.getId(), req);

        // Wait until the active run enters PAUSED_FOR_MIGRATION
        FullRowVerifyService.ActiveFullVerifySummary pausedActive = null;
        long deadline = System.currentTimeMillis() + 10000L;
        while (System.currentTimeMillis() < deadline) {
            FullRowVerifyService.ActiveFullVerifySummary cur = fullRowVerifyService.getActiveSummary();
            if (cur != null && FullRowVerifyService.STATUS_PAUSED_FOR_MIGRATION.equals(cur.getStatus())) {
                pausedActive = cur;
                break;
            }
            Thread.sleep(30L);
        }
        Assertions.assertNotNull(pausedActive, "Full verify run must automatically enter PAUSED_FOR_MIGRATION");
        Assertions.assertEquals("苏鑫哲", pausedActive.getOperatorName());
        Assertions.assertEquals("99.6.147.81", pausedActive.getClientIp());
        Assertions.assertNotNull(pausedActive.getPauseReason());
        Assertions.assertTrue(pausedActive.getPauseReason().contains("B_MIG_YIELD_999"),
                "Pause reason must report active migration batchNo: " + pausedActive.getPauseReason());

        // 4. While paused & holding the global lock, a second colleague trying to start MUST be rejected with operator name!
        BizException lockEx = Assertions.assertThrows(BizException.class, () -> {
            fullRowVerifyService.startFullVerify(batch.getId(), req);
        });
        String msg = lockEx.getMessage();
        Assertions.assertTrue(msg.contains("苏鑫哲"), "Busy error must include operator name: " + msg);
        Assertions.assertTrue(msg.contains("99.6.147.81"), "Busy error must include client IP: " + msg);
        Assertions.assertTrue(msg.contains(batch.getBatchNo()), "Busy error must include batchNo: " + msg);
        Assertions.assertTrue(msg.contains("%"), "Busy error must include progress %: " + msg);
        Assertions.assertTrue(msg.contains("已运行"), "Busy error must include elapsed duration: " + msg);

        // 5. Wait ~120ms while paused, then finish migration -> full verify must auto-resume & finish PASSED with ZERO duplicates!
        Thread.sleep(120L);
        migrationActive.set(false);

        FullRowVerifyService.FullVerifyRunDetail finished = awaitRunFinished(batch.getId(), started.getId(), 15000L);
        Assertions.assertEquals(FullRowVerifyService.STATUS_PASSED, finished.getStatus());
        Assertions.assertTrue(finished.getPauseCount() >= 1, "pauseCount must be >= 1");
        Assertions.assertTrue(finished.getPausedDurationMs() > 0L, "pausedDurationMs must be recorded");
        Assertions.assertEquals(350L, finished.getCheckedRows(),
                "Resuming from lastCheckedPk must produce exact 350 checkedRows with zero duplicates");
        Assertions.assertEquals(0L, finished.getDiffRows());
        Assertions.assertNull(fullRowVerifyService.getActiveSummary(), "Global lock must be released after finish");
    }

    @Test
    void testStartupRecoveryMarksDanglingRunsInterrupted() {
        MigFullVerifyRun danglingRun = new MigFullVerifyRun();
        danglingRun.setProjectId(1L);
        danglingRun.setBatchId(1L);
        danglingRun.setBatchNo("B_DANGLING_TEST");
        danglingRun.setScopeMode("ALL");
        danglingRun.setStatus(FullRowVerifyService.STATUS_PAUSED_FOR_MIGRATION);
        danglingRun.setYieldOnMigration(FullRowVerifyService.YIELD_PAUSE);
        danglingRun.setPauseCount(1);
        danglingRun.setPausedDurationMs(500L);
        danglingRun.setTableTotal(1);
        danglingRun.setTableDone(0);
        danglingRun.setTablePassed(0);
        danglingRun.setTableDiff(0);
        danglingRun.setTableFailed(0);
        danglingRun.setTotalSourceRows(0L);
        danglingRun.setTotalTargetRows(0L);
        danglingRun.setCheckedRows(0L);
        danglingRun.setDiffRows(0L);
        danglingRun.setCreatedAt(LocalDateTime.now());
        runMapper.insert(danglingRun);

        MigFullVerifyTable danglingTbl = new MigFullVerifyTable();
        danglingTbl.setRunId(danglingRun.getId());
        danglingTbl.setBatchId(1L);
        danglingTbl.setTargetTable("dummy_tbl");
        danglingTbl.setStrategy(FullRowVerifyService.STRATEGY_SORT_MERGE_PK);
        danglingTbl.setStatus(FullRowVerifyService.STATUS_PAUSED_FOR_MIGRATION);
        danglingTbl.setShardTotal(1);
        danglingTbl.setShardDone(0);
        danglingTbl.setSourceRows(0L);
        danglingTbl.setTargetRows(0L);
        danglingTbl.setCheckedRows(0L);
        danglingTbl.setMissingRows(0L);
        danglingTbl.setExtraRows(0L);
        danglingTbl.setMismatchRows(0L);
        danglingTbl.setStoredDiffCount(0);
        danglingTbl.setElapsedMs(0L);
        tableMapper.insert(danglingTbl);

        fullRowVerifyService.recoverInterruptedRunsOnStartup();

        MigFullVerifyRun reloadedRun = runMapper.selectById(danglingRun.getId());
        MigFullVerifyTable reloadedTbl = tableMapper.selectById(danglingTbl.getId());
        Assertions.assertEquals(FullRowVerifyService.STATUS_INTERRUPTED, reloadedRun.getStatus());
        Assertions.assertNotNull(reloadedRun.getEndTime());
        Assertions.assertEquals(FullRowVerifyService.STATUS_INTERRUPTED, reloadedTbl.getStatus());
    }

    @Test
    void testDm8DateVsOpenGaussMidnightTimestampAndBooleanHashAndNonDetExpr() {
        FullRowVerifyComparator.CompareOptions opts = new FullRowVerifyComparator.CompareOptions();

        // [P0-DATE] DM8/Oracle DATE (00:00:00.0 Timestamp / String / LocalDateTime) <-> openGauss/PG DATE (YYYY-MM-DD)
        Timestamp midnightTs = Timestamp.valueOf("2025-05-01 00:00:00");
        Date pgDate = Date.valueOf("2025-05-01");
        Assertions.assertTrue(FullRowVerifyComparator.valuesEqual(midnightTs, pgDate, opts));
        Assertions.assertTrue(FullRowVerifyComparator.valuesEqual(pgDate, midnightTs, opts));
        Assertions.assertTrue(FullRowVerifyComparator.valuesEqual("2025-05-01 00:00:00", pgDate, opts));
        Assertions.assertTrue(FullRowVerifyComparator.valuesEqual("2025-05-01 00:00:00.000000", "2025-05-01", opts));
        Assertions.assertTrue(FullRowVerifyComparator.valuesEqual(LocalDateTime.of(2025, 5, 1, 0, 0, 0), LocalDate.of(2025, 5, 1), opts));

        // Non-zero nanos or non-midnight time MUST NOT match DATE
        Timestamp nonZeroNanos = Timestamp.valueOf("2025-05-01 00:00:00.001");
        Timestamp daytimeTs = Timestamp.valueOf("2025-05-01 08:30:00");
        Assertions.assertFalse(FullRowVerifyComparator.valuesEqual(nonZeroNanos, pgDate, opts));
        Assertions.assertFalse(FullRowVerifyComparator.valuesEqual(daytimeTs, pgDate, opts));
        Assertions.assertFalse(FullRowVerifyComparator.valuesEqual(midnightTs, Date.valueOf("2025-05-02"), opts));

        // [P0-DATE] + [P1-PERF-HOTLOOP] normalizeForHash & computeRowHash128 align midnight Timestamp <-> DATE & Boolean <-> NUMBER(1)
        String[] cols = new String[] { "biz_date", "is_active", "is_deleted", "amount" };
        byte[][] colsUtf8 = new byte[cols.length][];
        for (int i = 0; i < cols.length; i++) {
            colsUtf8[i] = cols[i].getBytes(StandardCharsets.UTF_8);
        }
        boolean[] skip = new boolean[] { false, false, false, false };
        Object[] dmRow = new Object[] { midnightTs, Integer.valueOf(1), new BigDecimal("0.00"), new BigDecimal("123.40") };
        Object[] ogRow = new Object[] { pgDate, Boolean.TRUE, Boolean.FALSE, new BigDecimal("123.4") };
        String hDm = FullRowVerifyComparator.computeRowHash128(dmRow, cols, skip, opts);
        String hOg = FullRowVerifyComparator.computeRowHash128(ogRow, colsUtf8, skip, opts);
        Assertions.assertEquals(hDm, hOg, "DM8 midnight Timestamp + NUMBER(1) must hash identically to openGauss DATE + Boolean");

        // [P1-PERF-HOTLOOP] isNonDeterministicExpr word-boundary regex: to_timestamp must NOT be misclassified
        Assertions.assertFalse(FullRowVerifyComparator.isNonDeterministicExpr("to_timestamp(t0.crt_time, 'yyyy-MM-dd HH:mm:ss')"));
        Assertions.assertFalse(FullRowVerifyComparator.isNonDeterministicExpr("TO_TIMESTAMP('2025-01-01 00:00:00')"));
        Assertions.assertFalse(FullRowVerifyComparator.isNonDeterministicExpr("brand(t0.code)"));
        Assertions.assertFalse(FullRowVerifyComparator.isNonDeterministicExpr("t0.uuid_str"));
        Assertions.assertTrue(FullRowVerifyComparator.isNonDeterministicExpr("now()"));
        Assertions.assertTrue(FullRowVerifyComparator.isNonDeterministicExpr("SYSDATE"));
        Assertions.assertTrue(FullRowVerifyComparator.isNonDeterministicExpr("current_timestamp"));
        Assertions.assertTrue(FullRowVerifyComparator.isNonDeterministicExpr("current_date"));
        Assertions.assertTrue(FullRowVerifyComparator.isNonDeterministicExpr("uuid()"));
        Assertions.assertTrue(FullRowVerifyComparator.isNonDeterministicExpr("guid()"));
        Assertions.assertTrue(FullRowVerifyComparator.isNonDeterministicExpr("seqNext('SEQ_A')"));
        Assertions.assertTrue(FullRowVerifyComparator.isNonDeterministicExpr("snowflake()"));
        Assertions.assertTrue(FullRowVerifyComparator.isNonDeterministicExpr("rand()"));

        // [P1-PERF-HOTLOOP] $tgt propagation MUST only apply to EXPR mode mappings
        MappingJobDsl dsl = new MappingJobDsl();
        MappingJobDsl.TargetTableSpec ts = new MappingJobDsl.TargetTableSpec();
        ts.setTable("t_demo");
        MappingJobDsl.FieldMappingSpec fNonDet = new MappingJobDsl.FieldMappingSpec();
        fNonDet.setTargetCol("migrated_at");
        fNonDet.setMode("EXPR");
        fNonDet.setExpr("now()");
        MappingJobDsl.FieldMappingSpec fExprRef = new MappingJobDsl.FieldMappingSpec();
        fExprRef.setTargetCol("derived_ts");
        fExprRef.setMode("EXPR");
        fExprRef.setExpr("str($tgt.migrated_at)");
        MappingJobDsl.FieldMappingSpec fDirectStaleExpr = new MappingJobDsl.FieldMappingSpec();
        fDirectStaleExpr.setTargetCol("plain_col");
        fDirectStaleExpr.setMode("DIRECT");
        fDirectStaleExpr.setSourceCol("t0.plain_col");
        fDirectStaleExpr.setExpr("$tgt.migrated_at"); // stale UI expr on a DIRECT mapping
        MappingJobDsl.FieldMappingSpec fToTs = new MappingJobDsl.FieldMappingSpec();
        fToTs.setTargetCol("parsed_ts");
        fToTs.setMode("EXPR");
        fToTs.setExpr("to_timestamp(t0.raw_ts, 'yyyy-MM-dd HH:mm:ss')");
        ts.setFieldMappings(Arrays.asList(fNonDet, fExprRef, fDirectStaleExpr, fToTs));
        List<String> nonDetCols = FullRowVerifyComparator.detectNonDeterministicCols(dsl, ts, null);
        Assertions.assertTrue(nonDetCols.contains("migrated_at"));
        Assertions.assertTrue(nonDetCols.contains("derived_ts"));
        Assertions.assertFalse(nonDetCols.contains("plain_col"), "DIRECT mapping with stale expr must not be skipped");
        Assertions.assertFalse(nonDetCols.contains("parsed_ts"), "to_timestamp() expression must not be skipped");
    }

    @Test
    void testCollationSqlTuplePrefixCompositePkEscapingCsvFormulaAndThreadPool() {
        // [P0-COLLATION] PG/openGauss COLLATE "C", MySQL COLLATE utf8mb4_bin, numeric & DM8/Oracle unchanged
        DbDialect pgDialect = dialectRegistry.get("POSTGRESQL");
        DbDialect ogDialect = dialectRegistry.get("OPENGAUSS");
        DbDialect mysqlDialect = dialectRegistry.get("MYSQL");
        DbDialect dmDialect = dialectRegistry.get("DM8");

        Assertions.assertEquals("\"code\" COLLATE \"C\"", FullRowVerifyService.formatPkColExpr("\"code\"", false, pgDialect));
        Assertions.assertEquals("\"code\" COLLATE \"C\"", FullRowVerifyService.formatPkColExpr("\"code\"", false, ogDialect));
        Assertions.assertEquals("`code` COLLATE utf8mb4_bin", FullRowVerifyService.formatPkColExpr("`code`", false, mysqlDialect));
        Assertions.assertEquals("\"id\"", FullRowVerifyService.formatPkColExpr("\"id\"", true, pgDialect));
        Assertions.assertEquals("\"CODE\"", FullRowVerifyService.formatPkColExpr("\"CODE\"", false, dmDialect));

        // [P1-CACHE-BATCH-SHARD-CSV] buildTupleGtPredicate leading-column range prefix c0 >= ? AND (...)
        ColumnMeta c0 = new ColumnMeta();
        c0.setName("tenant_id");
        c0.setCanonicalType(CanonicalType.BIGINT);
        ColumnMeta c1 = new ColumnMeta();
        c1.setName("item_code");
        c1.setCanonicalType(CanonicalType.STRING);
        List<Object> binds = new ArrayList<Object>();
        String pred = FullRowVerifyService.buildTupleGtPredicate(
                Arrays.asList("\"tenant_id\"", "\"item_code\" COLLATE \"C\""),
                new String[] { "10", "A_01" },
                new boolean[] { true, false },
                Arrays.asList(c0, c1),
                binds);
        Assertions.assertTrue(pred.startsWith("(\"tenant_id\" >= ? AND ("), "Leading range prefix missing: " + pred);
        Assertions.assertTrue(pred.contains("\"item_code\" COLLATE \"C\" > ?"), "Collation missing in tuple predicate: " + pred);
        Assertions.assertEquals(4, binds.size());
        Assertions.assertEquals(Long.valueOf(10L), binds.get(0));
        Assertions.assertEquals("A_01", binds.get(3));

        // [P1-REPAIR] Composite PK safe escaping for values containing '|' and '\' + legacy fallback
        String[] tricky = new String[] { "T|1", "A\\|B\\C" };
        String encoded = FullRowVerifyComparator.formatCompositePk(tricky);
        Assertions.assertArrayEquals(tricky, FullRowVerifyComparator.parseCompositePk(encoded, 2));
        Assertions.assertArrayEquals(new String[] { "1", "CODE_02" }, FullRowVerifyComparator.parseCompositePk("1|CODE_02", 2));

        // [P1-CACHE-BATCH-SHARD-CSV] CSV Excel formula injection protection
        Assertions.assertEquals("'=SUM(A1:A10)", FullRowVerifyService.csvCell("=SUM(A1:A10)"));
        Assertions.assertEquals("'+1+1", FullRowVerifyService.csvCell("+1+1"));
        Assertions.assertEquals("'@cmd|' /C calc'!A0", FullRowVerifyService.csvCell("@cmd|' /C calc'!A0"));
        Assertions.assertEquals("'\t=1+1", FullRowVerifyService.csvCell("\t=1+1"));
        Assertions.assertEquals("\"'\r=1+1\"", FullRowVerifyService.csvCell("\r=1+1"));
        Assertions.assertEquals("'-2+3", FullRowVerifyService.csvCell("-2+3"));
        Assertions.assertEquals("-123", FullRowVerifyService.csvCell("-123"));
        Assertions.assertEquals("-123.45", FullRowVerifyService.csvCell("-123.45"));
        Assertions.assertEquals("\"a,b\"", FullRowVerifyService.csvCell("a,b"));

        // [P1-CACHE-BATCH-SHARD-CSV] Controller exportCsv validates batchId/runId/tableRunId BEFORE returning streaming ResponseEntity
        Assertions.assertThrows(BizException.class, () -> fullRowVerifyController.exportCsv(99999999L, 88888888L, null));

        // [P0-THREADPOOL] fullRowVerifyExecutor corePoolSize=16, maxPoolSize=16, allowCoreThreadTimeOut=true
        Assertions.assertTrue(fullRowVerifyExecutor instanceof ThreadPoolExecutor);
        ThreadPoolExecutor tpe = (ThreadPoolExecutor) fullRowVerifyExecutor;
        Assertions.assertEquals(16, tpe.getCorePoolSize());
        Assertions.assertEquals(16, tpe.getMaximumPoolSize());
        Assertions.assertTrue(tpe.allowsCoreThreadTimeOut());

        // [P1-CACHE-BATCH-SHARD-CSV] Quantile split points produce non-overlapping, gap-free shards for skewed numeric & string PKs
        Assertions.assertEquals(4,
                FullRowVerifyService.buildShardsFromSplitPoints("1", "100000000", Arrays.asList("100", "200", "300"), true).size());
        Assertions.assertEquals(3,
                FullRowVerifyService.buildShardsFromSplitPoints("A000", "Z999", Arrays.asList("M500", "G200", "M500"), false).size());
    }

    @Test
    void testMultisetHash50kRowsThroughputAndYieldResumeSafety() throws Exception {
        DemoSandboxService.DemoInitResult init = demoSandboxService.initDemoSandbox();
        MigProject project = projectService.getById(init.getProjectId());
        MigDatasource srcDs = datasourceService.getEntityRaw(project.getSourceDsId());
        MigDatasource tgtDs = datasourceService.getEntityRaw(project.getTargetDsId());

        final int rowCount = 50_000;
        try (Connection srcConn = dsManager.getConnection(srcDs);
             Connection tgtConn = dsManager.getConnection(tgtDs);
             Statement srcSt = srcConn.createStatement();
             Statement tgtSt = tgtConn.createStatement()) {
            srcSt.execute("DROP TABLE IF EXISTS LEGACY.PERF_NOPK_50K");
            srcSt.execute("CREATE TABLE LEGACY.PERF_NOPK_50K (K VARCHAR(24), V1 VARCHAR(32), AMT DECIMAL(12,2))");
            tgtSt.execute("DROP TABLE IF EXISTS modern.perf_nopk_50k");
            tgtSt.execute("CREATE TABLE modern.perf_nopk_50k (k VARCHAR(24), v1 VARCHAR(32), amt DECIMAL(12,2))");

            boolean sAuto = srcConn.getAutoCommit();
            boolean tAuto = tgtConn.getAutoCommit();
            srcConn.setAutoCommit(false);
            tgtConn.setAutoCommit(false);
            try (PreparedStatement sps = srcConn.prepareStatement("INSERT INTO LEGACY.PERF_NOPK_50K (K, V1, AMT) VALUES (?, ?, ?)");
                 PreparedStatement tps = tgtConn.prepareStatement("INSERT INTO modern.perf_nopk_50k (k, v1, amt) VALUES (?, ?, ?)")) {
                for (int i = 1; i <= rowCount; i++) {
                    String k = "K" + i;
                    String v = "VAL_" + (i % 1000);
                    BigDecimal amt = BigDecimal.valueOf(i * 100L, 2);
                    sps.setString(1, k);
                    sps.setString(2, v);
                    sps.setBigDecimal(3, amt);
                    sps.addBatch();
                    tps.setString(1, k);
                    tps.setString(2, v);
                    tps.setBigDecimal(3, amt);
                    tps.addBatch();
                    if ((i % 2000) == 0) {
                        sps.executeBatch();
                        tps.executeBatch();
                    }
                }
                sps.executeBatch();
                tps.executeBatch();
                srcConn.commit();
                tgtConn.commit();
            } finally {
                srcConn.setAutoCommit(sAuto);
                tgtConn.setAutoCommit(tAuto);
            }
        }

        MigMappingJob job50k = upsertSimpleDirectJob(project.getId(), "JOB_PERF_NOPK_50K", "5万行无主键吞吐测试",
                "LEGACY", "PERF_NOPK_50K", Collections.<String>emptyList(),
                "modern", "perf_nopk_50k",
                new String[][] {
                        { "k", "K" },
                        { "v1", "V1" },
                        { "amt", "AMT" }
                });

        try {
            MigExecBatch batch = batchOrchestrator.startBatch(
                    project.getId(), Collections.singletonList(job50k.getId()), false);
            Assertions.assertEquals("SUCCESS", batch.getStatus());

            // 1. [P0-MAPDB-515X] Throughput benchmark on 50,000 rows MUST exceed 20,000 rows/s
            FullRowVerifyService.FullVerifyStartReq req = new FullRowVerifyService.FullVerifyStartReq();
            req.setTargetTables(Collections.singletonList("perf_nopk_50k"));
            long t0 = System.nanoTime();
            FullRowVerifyService.FullVerifyRunDetail started = fullRowVerifyService.startFullVerify(batch.getId(), req);
            FullRowVerifyService.FullVerifyRunDetail done = awaitRunFinished(batch.getId(), started.getId(), 30_000L);
            long wallMs = Math.max(1L, (System.nanoTime() - t0) / 1_000_000L);

            Assertions.assertEquals(FullRowVerifyService.STATUS_PASSED, done.getStatus());
            Assertions.assertEquals((long) rowCount, done.getCheckedRows());
            Assertions.assertEquals(0L, done.getDiffRows());
            Assertions.assertEquals(0, countLeftoverFullVerifyMapDbFiles());
            FullRowVerifyService.FullVerifyTableDetail tbl = done.getTables().get(0);
            long tblMs = Math.max(1L, tbl.getElapsedMs());
            double throughput = (rowCount * 1000.0) / Math.min(wallMs, tblMs);
            Assertions.assertTrue(throughput > 20_000.0,
                    String.format("Expected MULTISET_HASH throughput > 20,000 rows/s on 50k rows, actual=%.1f rows/s (tblMs=%d, wallMs=%d)",
                            Double.valueOf(throughput), Long.valueOf(tblMs), Long.valueOf(wallMs)));

            // 2. [P0-UNORDERED-RESUME] Trigger YieldForMigrationException mid-stream in MULTISET_HASH -> clean reset & zero false diffs
            fullRowVerifyService.setPausePollIntervalMs(30L);
            final AtomicBoolean migActive = new AtomicBoolean(false);
            final AtomicInteger polls = new AtomicInteger(0);
            Mockito.doAnswer(inv -> {
                int c = polls.incrementAndGet();
                if (c == 15) {
                    migActive.set(true);
                } else if (c >= 18) {
                    migActive.set(false);
                }
                return Integer.valueOf(migActive.get() ? 1 : 0);
            }).when(batchOrchestrator).getActiveBatchCount();
            Mockito.doAnswer(inv -> migActive.get()
                    ? Collections.singletonList("B_MULTISET_YIELD")
                    : Collections.<String>emptyList()
            ).when(batchOrchestrator).getActiveBatchNumbers();

            FullRowVerifyService.FullVerifyRunDetail yieldStart = fullRowVerifyService.startFullVerify(batch.getId(), req);
            FullRowVerifyService.FullVerifyRunDetail yieldDone = awaitRunFinished(batch.getId(), yieldStart.getId(), 30_000L);
            Assertions.assertEquals(FullRowVerifyService.STATUS_PASSED, yieldDone.getStatus());
            Assertions.assertTrue(yieldDone.getPauseCount() >= 1, "MULTISET_HASH must have paused at least once");
            Assertions.assertEquals((long) rowCount, yieldDone.getTables().get(0).getSourceRows());
            Assertions.assertEquals((long) rowCount, yieldDone.getTables().get(0).getTargetRows());
            Assertions.assertEquals((long) rowCount, yieldDone.getCheckedRows());
            Assertions.assertEquals(0L, yieldDone.getDiffRows(), "Clean reset on unordered yield must yield zero false diffs");
        } finally {
            mappingJobService.delete(job50k.getId());
        }
    }

    @Test
    void testCancelDuringPausedForMigrationWakesInMilliseconds() throws Exception {
        DemoSandboxService.DemoInitResult init = demoSandboxService.initDemoSandbox();
        MigExecBatch batch = batchOrchestrator.startBatch(init.getProjectId(), null, false);
        Assertions.assertEquals("SUCCESS", batch.getStatus());

        // Set a huge poll interval (15s) to PROVE pauseLock.wait/notifyAll wakes immediately instead of Thread.sleep!
        fullRowVerifyService.setPausePollIntervalMs(15_000L);
        final AtomicBoolean migActive = new AtomicBoolean(false);
        final AtomicInteger polls = new AtomicInteger(0);
        Mockito.doAnswer(inv -> {
            if (polls.incrementAndGet() >= 2) {
                migActive.set(true);
            }
            return Integer.valueOf(migActive.get() ? 1 : 0);
        }).when(batchOrchestrator).getActiveBatchCount();
        Mockito.doAnswer(inv -> migActive.get()
                ? Collections.singletonList("B_LONG_MIG")
                : Collections.<String>emptyList()
        ).when(batchOrchestrator).getActiveBatchNumbers();

        FullRowVerifyService.FullVerifyStartReq req = new FullRowVerifyService.FullVerifyStartReq();
        req.setTargetTables(Collections.singletonList("biz_order"));
        req.setShardsPerTable(1);
        FullRowVerifyService.FullVerifyRunDetail started = fullRowVerifyService.startFullVerify(batch.getId(), req);

        long waitDeadline = System.currentTimeMillis() + 5000L;
        while (System.currentTimeMillis() < waitDeadline) {
            FullRowVerifyService.ActiveFullVerifySummary active = fullRowVerifyService.getActiveSummary();
            if (active != null && FullRowVerifyService.STATUS_PAUSED_FOR_MIGRATION.equals(active.getStatus())) {
                break;
            }
            Thread.sleep(20L);
        }
        Assertions.assertNotNull(fullRowVerifyService.getActiveSummary());
        Assertions.assertEquals(FullRowVerifyService.STATUS_PAUSED_FOR_MIGRATION,
                fullRowVerifyService.getActiveSummary().getStatus());

        // Cancel while paused -> MUST respond immediately with CANCELLED and release lock in < 300ms!
        long cancelStartNs = System.nanoTime();
        FullRowVerifyService.FullVerifyRunDetail cancelResp = fullRowVerifyService.cancelRun(batch.getId(), started.getId());
        Assertions.assertEquals(FullRowVerifyService.STATUS_CANCELLED, cancelResp.getStatus(),
                "cancelRun must immediately return STATUS_CANCELLED");

        while (fullRowVerifyService.getActiveSummary() != null
                && ((System.nanoTime() - cancelStartNs) / 1_000_000L) < 2000L) {
            Thread.sleep(5L);
        }
        long cancelTotalMs = (System.nanoTime() - cancelStartNs) / 1_000_000L;
        Assertions.assertNull(fullRowVerifyService.getActiveSummary(), "Global lock must be released promptly after cancel");
        Assertions.assertTrue(cancelTotalMs < 300L,
                "Cancel wakeup during PAUSED_FOR_MIGRATION must complete in < 300ms, actual=" + cancelTotalMs + "ms");
        Assertions.assertEquals(FullRowVerifyService.STATUS_CANCELLED,
                fullRowVerifyService.getRunDetail(batch.getId(), started.getId()).getStatus());
    }

    @Test
    void testRepairAllFixableNotStarvedByOver2000ExtrasAndNoDuplicateAudit() throws Exception {
        DemoSandboxService.DemoInitResult init = demoSandboxService.initDemoSandbox();
        MigExecBatch batch = batchOrchestrator.startBatch(init.getProjectId(), null, false);
        Assertions.assertEquals("SUCCESS", batch.getStatus());

        MigProject project = projectService.getById(init.getProjectId());
        MigDatasource tgtDs = datasourceService.getEntityRaw(project.getTargetDsId());
        try (Connection tgtConn = dsManager.getConnection(tgtDs);
             Statement st = tgtConn.createStatement()) {
            Assertions.assertEquals(1, st.executeUpdate("DELETE FROM modern.biz_order WHERE id = 900010"));
            Assertions.assertEquals(1, st.executeUpdate("UPDATE modern.biz_order SET channel = 'CORRUPT' WHERE id = 900020"));
            if (!tgtConn.getAutoCommit()) tgtConn.commit();
        }

        // Run verify to create run/tableRun
        FullRowVerifyService.FullVerifyStartReq req = new FullRowVerifyService.FullVerifyStartReq();
        req.setTargetTables(Collections.singletonList("biz_order"));
        FullRowVerifyService.FullVerifyRunDetail done = awaitRunFinished(
                batch.getId(), fullRowVerifyService.startFullVerify(batch.getId(), req).getId(), 20_000L);
        Long runId = done.getId();
        Long tableRunId = done.getTables().get(0).getId();

        // Wipe and re-seed diffs with 2,050 EXTRA_IN_TARGET rows FIRST (lower IDs), followed by the 2 real fixable diffs!
        diffMapper.delete(new LambdaQueryWrapper<MigFullVerifyDiff>()
                .eq(MigFullVerifyDiff::getRunId, runId)
                .eq(MigFullVerifyDiff::getTableRunId, tableRunId));
        LocalDateTime now = LocalDateTime.now();
        for (int i = 1; i <= 2050; i++) {
            MigFullVerifyDiff extra = new MigFullVerifyDiff();
            extra.setRunId(runId);
            extra.setTableRunId(tableRunId);
            extra.setBatchId(batch.getId());
            extra.setTargetTable("biz_order");
            extra.setPkValue(String.valueOf(8000000 + i));
            extra.setDiffType(FullRowVerifyService.DIFF_EXTRA);
            extra.setDiffColsCount(0);
            extra.setDiffFieldsJson("[]");
            extra.setFixStatus("UNFIXED");
            extra.setCreatedAt(now);
            diffMapper.insert(extra);
        }
        MigFullVerifyDiff missing = new MigFullVerifyDiff();
        missing.setRunId(runId);
        missing.setTableRunId(tableRunId);
        missing.setBatchId(batch.getId());
        missing.setTargetTable("biz_order");
        missing.setPkValue("900010");
        missing.setDiffType(FullRowVerifyService.DIFF_MISSING);
        missing.setDiffColsCount(0);
        missing.setDiffFieldsJson("[]");
        missing.setFixStatus("UNFIXED");
        missing.setCreatedAt(now);
        diffMapper.insert(missing);

        MigFullVerifyDiff mismatch = new MigFullVerifyDiff();
        mismatch.setRunId(runId);
        mismatch.setTableRunId(tableRunId);
        mismatch.setBatchId(batch.getId());
        mismatch.setTargetTable("biz_order");
        mismatch.setPkValue("900020");
        mismatch.setDiffType(FullRowVerifyService.DIFF_MISMATCH);
        mismatch.setDiffColsCount(1);
        mismatch.setDiffFieldsJson("[]");
        mismatch.setFixStatus("UNFIXED");
        mismatch.setCreatedAt(now);
        diffMapper.insert(mismatch);

        long bucketAuditBefore = auditLogMapper.selectCount(
                new LambdaQueryWrapper<MigAuditLog>().eq(MigAuditLog::getAction, "BUCKET_REPAIR"));
        long fullAuditBefore = auditLogMapper.selectCount(
                new LambdaQueryWrapper<MigAuditLog>().eq(MigAuditLog::getAction, "FULL_VERIFY_REPAIR"));

        FullRowVerifyService.FullVerifyRepairReq repairAllReq = new FullRowVerifyService.FullVerifyRepairReq();
        repairAllReq.setRepairAllFixable(Boolean.TRUE);
        FullRowVerifyService.FullVerifyRepairResult res =
                fullRowVerifyService.repairDiffs(batch.getId(), runId, tableRunId, repairAllReq);

        Assertions.assertEquals(2, res.getRepairedCount(),
                "repairAllFixable=true MUST NOT be starved by >2000 EXTRA_IN_TARGET rows");
        Assertions.assertEquals(0, res.getFailedCount());

        long bucketAuditAfter = auditLogMapper.selectCount(
                new LambdaQueryWrapper<MigAuditLog>().eq(MigAuditLog::getAction, "BUCKET_REPAIR"));
        long fullAuditAfter = auditLogMapper.selectCount(
                new LambdaQueryWrapper<MigAuditLog>().eq(MigAuditLog::getAction, "FULL_VERIFY_REPAIR"));
        Assertions.assertEquals(bucketAuditBefore, bucketAuditAfter,
                "Full-verify single-PK repair MUST NOT emit a duplicate BUCKET_REPAIR audit record");
        Assertions.assertEquals(fullAuditBefore + 1L, fullAuditAfter,
                "Full-verify single-PK repair must emit exactly one FULL_VERIFY_REPAIR audit record");

        // Confirm target table passes 100% after repair
        FullRowVerifyService.FullVerifyRunDetail verified = awaitRunFinished(
                batch.getId(), fullRowVerifyService.startFullVerify(batch.getId(), req).getId(), 20_000L);
        Assertions.assertEquals(FullRowVerifyService.STATUS_PASSED, verified.getStatus());
        Assertions.assertEquals(0L, verified.getDiffRows());
    }

    // =========================================================================
    // Test Helpers
    // =========================================================================

    private FullRowVerifyService.FullVerifyRunDetail awaitRunFinished(Long batchId, Long runId, long timeoutMs)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            FullRowVerifyService.FullVerifyRunDetail detail = fullRowVerifyService.getRunDetail(batchId, runId);
            String st = detail.getStatus();
            if (!FullRowVerifyService.STATUS_RUNNING.equals(st)
                    && !FullRowVerifyService.STATUS_PAUSED_FOR_MIGRATION.equals(st)
                    && !FullRowVerifyService.STATUS_PENDING.equals(st)) {
                return detail;
            }
            Thread.sleep(50L);
        }
        Assertions.fail("Timed out waiting for full verify run#" + runId + " to finish");
        return null;
    }

    private FullRowVerifyService.FullVerifyCandidate findCandidate(
            List<FullRowVerifyService.FullVerifyCandidate> list, String targetTable) {
        for (FullRowVerifyService.FullVerifyCandidate c : list) {
            if (targetTable.equalsIgnoreCase(c.getTargetTable())) {
                return c;
            }
        }
        Assertions.fail("Candidate not found for table: " + targetTable);
        return null;
    }

    private FullRowVerifyService.FullVerifyTableDetail findTableDetail(
            FullRowVerifyService.FullVerifyRunDetail detail, String targetTable) {
        for (FullRowVerifyService.FullVerifyTableDetail t : detail.getTables()) {
            if (targetTable.equalsIgnoreCase(t.getTargetTable())) {
                return t;
            }
        }
        return null;
    }

    private int countLeftoverFullVerifyMapDbFiles() throws Exception {
        Path tmp = tempWorkDir.resolve("tmp");
        if (!Files.isDirectory(tmp)) {
            return 0;
        }
        int cnt = 0;
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(tmp)) {
            for (Path p : ds) {
                Path fn = p.getFileName();
                if (fn != null && fn.toString().toLowerCase().startsWith("fullverify_")) {
                    cnt++;
                }
            }
        }
        return cnt;
    }

    private MigMappingJob upsertSimpleDirectJob(Long projectId, String jobCode, String jobName,
                                                String srcSchema, String srcTable, List<String> srcPks,
                                                String tgtSchema, String tgtTable, String[][] colPairs) throws Exception {
        List<MigMappingJob> existing = mappingJobService.listByProject(projectId);
        for (MigMappingJob j : existing) {
            if (jobCode.equalsIgnoreCase(j.getJobCode())) {
                return j;
            }
        }

        MappingJobDsl dsl = new MappingJobDsl();
        dsl.setJobCode(jobCode);
        dsl.setJobName(jobName);
        MappingJobDsl.SourceSpec src = new MappingJobDsl.SourceSpec();
        src.setMode("SINGLE");
        MappingJobDsl.TableRef base = new MappingJobDsl.TableRef();
        base.setAlias("t0");
        base.setSchema(srcSchema);
        base.setTable(srcTable);
        base.setPkColumns(new ArrayList<String>(srcPks));
        src.setBaseTable(base);
        src.getSplitConfig().setStrategy("SINGLE_STREAM");
        dsl.setSource(src);

        MappingJobDsl.TargetTableSpec ts = new MappingJobDsl.TargetTableSpec();
        ts.setTargetId("tgt_" + tgtTable);
        ts.setSchema(tgtSchema);
        ts.setTable(tgtTable);
        ts.getPkStrategy().setMode("KEEP_SOURCE");
        if (srcPks.size() == 1) {
            ts.getPkStrategy().setPkColumn(colPairs[0][0]);
        }
        ts.getWriteStrategy().setPreCleanMode("TRUNCATE");
        List<MappingJobDsl.FieldMappingSpec> fms = new ArrayList<MappingJobDsl.FieldMappingSpec>();
        for (String[] pair : colPairs) {
            MappingJobDsl.FieldMappingSpec fm = new MappingJobDsl.FieldMappingSpec();
            fm.setTargetCol(pair[0]);
            fm.setMode("DIRECT");
            fm.setSourceCol("t0." + pair[1]);
            fms.add(fm);
        }
        ts.setFieldMappings(fms);
        dsl.setTargets(Collections.singletonList(ts));

        MigMappingJob job = new MigMappingJob();
        job.setProjectId(projectId);
        job.setJobCode(jobCode);
        job.setJobName(jobName);
        job.setMappingType("ONE_TO_ONE");
        job.setEnabled(1);
        job.setDslJson(objectMapper.writeValueAsString(dsl));
        job.setDependsOnJson("[]");
        return mappingJobService.save(job, "测试任务");
    }
}
