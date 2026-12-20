package com.company.migrator.service;

import com.company.migrator.datasource.DynamicDataSourceManager;
import com.company.migrator.engine.BatchOrchestrator;
import com.company.migrator.entity.MigDatasource;
import com.company.migrator.entity.MigExecBatch;
import com.company.migrator.entity.MigProject;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * End-to-end integration test for O(1) Bucket Fingerprint Verification + Merkle Bisect + Surgical Repair.
 */
@SpringBootTest
public class BucketFingerprintVerifyServiceTest {

    @TempDir
    static Path tempWorkDir;

    @DynamicPropertySource
    static void overrideProps(DynamicPropertyRegistry registry) {
        registry.add("migrator.work-dir", () -> tempWorkDir.toAbsolutePath().toString());
        registry.add("migrator.drivers-dir", () -> tempWorkDir.resolve("drivers").toAbsolutePath().toString());
    }

    @Autowired
    private DemoSandboxService demoSandboxService;

    @Autowired
    private BatchOrchestrator batchOrchestrator;

    @Autowired
    private ProjectService projectService;

    @Autowired
    private DatasourceService datasourceService;

    @Autowired
    private DynamicDataSourceManager dsManager;

    @Autowired
    private BucketFingerprintVerifyService bucketVerifyService;

    @Test
    void testBucketVerifyMerkleBisectAndPrecisionRepair() throws Exception {
        // 1. Initialize Demo Sandbox & execute full real migration batch (OLD_ORDER -> modern.biz_order, 350 rows)
        DemoSandboxService.DemoInitResult init = demoSandboxService.initDemoSandbox();
        Assertions.assertNotNull(init.getProjectId());

        MigExecBatch batch = batchOrchestrator.startBatch(init.getProjectId(), null, false);
        Assertions.assertEquals("SUCCESS", batch.getStatus());

        // 2. Baseline bucket fingerprint verify before tampering: biz_order must be 100% PASS (all 16 buckets green)
        BucketFingerprintVerifyService.BucketVerifyReq baseReq = new BucketFingerprintVerifyService.BucketVerifyReq();
        baseReq.setBucketCount(16);
        BucketFingerprintVerifyService.BucketVerifyBatchResult baseRes =
                bucketVerifyService.runBucketVerify(batch.getId(), baseReq);

        Assertions.assertTrue(baseRes.isAllPassed(), "Baseline bucket verify should pass 100%");
        Assertions.assertEquals(1, baseRes.getVerifiedTableCount(), "biz_order should be verified");
        Assertions.assertEquals(0, baseRes.getMismatchBucketCount(), "Zero mismatch buckets before tampering");
        Assertions.assertTrue(baseRes.getSkippedTableCount() >= 3, "Auto-inc M:N tables should be cleanly skipped");

        BucketFingerprintVerifyService.TableBucketVerifyResult orderBase = findTableResult(baseRes, "biz_order");
        Assertions.assertNotNull(orderBase);
        Assertions.assertEquals("PASS", orderBase.getStatus());
        Assertions.assertEquals(16, orderBase.getBuckets().size());
        Assertions.assertEquals(350L, orderBase.getSourceTotalRows());
        Assertions.assertEquals(350L, orderBase.getTargetTotalRows());
        Assertions.assertEquals("SINGLE_SCAN_GROUP_BY", orderBase.getExecutionMode());

        // 3. Deliberately corrupt target H2 table modern.biz_order in 3 distinct buckets:
        //    - PK 900010: DELETE (MISSING_IN_TARGET)
        //    - PK 900120: Tamper amount (+88.50) (VALUE_MISMATCH)
        //    - PK 900310: Tamper order_no ('TAMPERED_ORD_310_EXT') (VALUE_MISMATCH)
        MigProject project = projectService.getById(init.getProjectId());
        MigDatasource tgtDs = datasourceService.getEntityRaw(project.getTargetDsId());
        try (Connection tgtConn = dsManager.getConnection(tgtDs);
             Statement st = tgtConn.createStatement()) {
            int deleted = st.executeUpdate("DELETE FROM modern.biz_order WHERE id = 900010");
            int updAmt = st.executeUpdate("UPDATE modern.biz_order SET amount = amount + 88.50 WHERE id = 900120");
            int updNo = st.executeUpdate("UPDATE modern.biz_order SET order_no = 'TAMPERED_ORD_310_EXT' WHERE id = 900310");
            Assertions.assertEquals(1, deleted);
            Assertions.assertEquals(1, updAmt);
            Assertions.assertEquals(1, updNo);
            if (!tgtConn.getAutoCommit()) {
                tgtConn.commit();
            }
        }

        // 4. Re-run bucket verify: exactly 3 buckets should turn RED (MISMATCH), remaining 13 buckets GREEN (MATCH)
        BucketFingerprintVerifyService.BucketVerifyReq verifyReq = new BucketFingerprintVerifyService.BucketVerifyReq();
        verifyReq.setTargetTable("biz_order");
        verifyReq.setBucketCount(16);
        BucketFingerprintVerifyService.BucketVerifyBatchResult corruptRes =
                bucketVerifyService.runBucketVerify(batch.getId(), verifyReq);

        Assertions.assertFalse(corruptRes.isAllPassed());
        Assertions.assertEquals(3, corruptRes.getMismatchBucketCount(), "Exactly 3 buckets should be marked MISMATCH");

        BucketFingerprintVerifyService.TableBucketVerifyResult orderCorrupt = findTableResult(corruptRes, "biz_order");
        Assertions.assertNotNull(orderCorrupt);
        Assertions.assertEquals("MISMATCH", orderCorrupt.getStatus());
        Assertions.assertEquals(350L, orderCorrupt.getSourceTotalRows());
        Assertions.assertEquals(349L, orderCorrupt.getTargetTotalRows());
        Assertions.assertEquals(13, orderCorrupt.getMatchedBucketCount());
        Assertions.assertEquals(3, orderCorrupt.getMismatchBucketCount());

        // 5. Merkle bisect each red bucket to pinpoint the exact 3 diff rows & field diffs
        Map<String, BucketFingerprintVerifyService.DiffRowItem> diffsByPk =
                new HashMap<String, BucketFingerprintVerifyService.DiffRowItem>();
        for (BucketFingerprintVerifyService.BucketFingerprintItem b : orderCorrupt.getBuckets()) {
            if (!"MISMATCH".equals(b.getStatus())) {
                continue;
            }
            BucketFingerprintVerifyService.BisectReq bReq = new BucketFingerprintVerifyService.BisectReq();
            bReq.setJobCode(orderCorrupt.getJobCode());
            bReq.setTargetTable("biz_order");
            bReq.setMinPk(b.getMinPk());
            bReq.setMaxPk(b.getMaxPk());
            bReq.setPkIsNumeric(Boolean.TRUE);
            bReq.setMaxDiffRows(100);

            BucketFingerprintVerifyService.BisectResult bRes = bucketVerifyService.bisectBucket(batch.getId(), bReq);
            Assertions.assertTrue(bRes.getTotalSteps() >= 1);
            Assertions.assertEquals(1, bRes.getDiffRows().size(),
                    "Each corrupted bucket should pinpoint exactly 1 diff row");
            for (BucketFingerprintVerifyService.DiffRowItem row : bRes.getDiffRows()) {
                diffsByPk.put(row.getPkValue(), row);
            }
        }

        Assertions.assertEquals(3, diffsByPk.size());
        Assertions.assertEquals("MISSING_IN_TARGET", diffsByPk.get("900010").getDiffType());
        Assertions.assertNotNull(diffsByPk.get("900010").getSourceExpected());
        Assertions.assertNull(diffsByPk.get("900010").getTargetActual());

        BucketFingerprintVerifyService.DiffRowItem amtDiff = diffsByPk.get("900120");
        Assertions.assertNotNull(amtDiff);
        Assertions.assertEquals("VALUE_MISMATCH", amtDiff.getDiffType());
        Assertions.assertTrue(hasColumnDiff(amtDiff, "amount"), "Should detect exact diff on amount column");

        BucketFingerprintVerifyService.DiffRowItem noDiff = diffsByPk.get("900310");
        Assertions.assertNotNull(noDiff);
        Assertions.assertEquals("VALUE_MISMATCH", noDiff.getDiffType());
        Assertions.assertTrue(hasColumnDiff(noDiff, "order_no"), "Should detect exact diff on order_no column");
        Assertions.assertEquals("TAMPERED_ORD_310_EXT", findColumnDiff(noDiff, "order_no").getActual());

        // 5b. Also test full-range multi-depth Merkle bisect [900001, 900350] (> 200 rows -> must SPLIT recursively)
        BucketFingerprintVerifyService.BisectReq wideReq = new BucketFingerprintVerifyService.BisectReq();
        wideReq.setJobCode(orderCorrupt.getJobCode());
        wideReq.setTargetTable("biz_order");
        wideReq.setMinPk("900001");
        wideReq.setMaxPk("900350");
        wideReq.setPkIsNumeric(Boolean.TRUE);
        wideReq.setMaxDiffRows(100);
        BucketFingerprintVerifyService.BisectResult wideRes = bucketVerifyService.bisectBucket(batch.getId(), wideReq);
        Assertions.assertTrue(wideRes.getMaxDepthReached() >= 1, "Wide range > 200 rows must trigger Merkle SPLIT");
        Assertions.assertEquals(3, wideRes.getTotalDiffRows(), "Wide Merkle bisect must find all 3 diff rows");
        Assertions.assertEquals(1, wideRes.getMissingCount());
        Assertions.assertEquals(2, wideRes.getValueMismatchCount());

        // 6. Execute one-click surgical repair for all 3 diff PKs
        BucketFingerprintVerifyService.BucketRepairReq repairReq = new BucketFingerprintVerifyService.BucketRepairReq();
        repairReq.setJobCode(orderCorrupt.getJobCode());
        repairReq.setTargetTable("biz_order");
        repairReq.setPkValues(new ArrayList<String>(Arrays.asList("900010", "900120", "900310")));

        BucketFingerprintVerifyService.BucketRepairResult repairRes =
                bucketVerifyService.repairDiffRows(batch.getId(), repairReq);
        Assertions.assertEquals(3, repairRes.getRequestedCount());
        Assertions.assertEquals(3, repairRes.getSourceFoundCount());
        Assertions.assertEquals(3, repairRes.getRepairedCount());
        Assertions.assertEquals(0, repairRes.getFailedCount());

        // 7. Re-run bucket fingerprint verify: ALL 16 buckets must turn 100% GREEN (PASS)
        BucketFingerprintVerifyService.BucketVerifyBatchResult afterRes =
                bucketVerifyService.runBucketVerify(batch.getId(), verifyReq);
        Assertions.assertTrue(afterRes.isAllPassed(), "All buckets must pass 100% after precision repair");
        Assertions.assertEquals(0, afterRes.getMismatchBucketCount());
        BucketFingerprintVerifyService.TableBucketVerifyResult orderAfter = findTableResult(afterRes, "biz_order");
        Assertions.assertNotNull(orderAfter);
        Assertions.assertEquals("PASS", orderAfter.getStatus());
        Assertions.assertEquals(16, orderAfter.getMatchedBucketCount());
        Assertions.assertEquals(350L, orderAfter.getSourceTotalRows());
        Assertions.assertEquals(350L, orderAfter.getTargetTotalRows());

        // 7b. Double-check full-range bisect after repair finds 0 diff rows (including transformed user_id & channel!)
        BucketFingerprintVerifyService.BisectResult afterBisect = bucketVerifyService.bisectBucket(batch.getId(), wideReq);
        Assertions.assertEquals(0, afterBisect.getTotalDiffRows(), "Zero diff rows should remain after repair");
    }

    private BucketFingerprintVerifyService.TableBucketVerifyResult findTableResult(
            BucketFingerprintVerifyService.BucketVerifyBatchResult res, String table) {
        if (res == null || res.getTables() == null) return null;
        for (BucketFingerprintVerifyService.TableBucketVerifyResult t : res.getTables()) {
            if (t != null && table.equalsIgnoreCase(t.getTargetTable())) {
                return t;
            }
        }
        return null;
    }

    private boolean hasColumnDiff(BucketFingerprintVerifyService.DiffRowItem row, String col) {
        return findColumnDiff(row, col) != null;
    }

    private BucketFingerprintVerifyService.ColumnDiffItem findColumnDiff(
            BucketFingerprintVerifyService.DiffRowItem row, String col) {
        if (row == null || row.getDiffColumns() == null) return null;
        for (BucketFingerprintVerifyService.ColumnDiffItem c : row.getDiffColumns()) {
            if (c != null && col.equalsIgnoreCase(c.getCol())) {
                return c;
            }
        }
        return null;
    }
}
