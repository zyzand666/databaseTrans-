package com.company.migrator.service;

import com.company.migrator.datasource.DynamicDataSourceManager;
import com.company.migrator.engine.BatchOrchestrator;
import com.company.migrator.entity.MigDatasource;
import com.company.migrator.entity.MigExecBatch;
import com.company.migrator.entity.MigProject;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest
public class RowXRayServiceTest {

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
    private RowXRayService rowXRayService;

    @Autowired
    private ProjectService projectService;

    @Autowired
    private DatasourceService datasourceService;

    @Autowired
    private DynamicDataSourceManager dsManager;

    @Test
    void testValueNormalizationHelper() {
        Assertions.assertTrue(RowXRayService.valuesNormalizedEqual(new BigDecimal("100.00"), Integer.valueOf(100), null));
        Assertions.assertTrue(RowXRayService.valuesNormalizedEqual(new BigDecimal("100.50"), new BigDecimal("100.5"), null));
        Assertions.assertTrue(RowXRayService.valuesNormalizedEqual(
                Timestamp.valueOf("2026-05-01 12:30:00"),
                LocalDateTime.of(2026, 5, 1, 12, 30, 0),
                null));
        Assertions.assertFalse(RowXRayService.valuesNormalizedEqual("ACTIVE", "FROZEN", null));
        Assertions.assertFalse(RowXRayService.valuesNormalizedEqual("ACTIVE", null, null));
        Assertions.assertTrue(RowXRayService.valuesNormalizedEqual(null, null, null));
    }

    @Test
    void testRowXRayFullLifecycle() throws Exception {
        // 1. Initialize Demo Sandbox & execute full migration batch synchronously
        DemoSandboxService.DemoInitResult init = demoSandboxService.initDemoSandbox();
        Long projectId = init.getProjectId();
        MigExecBatch batch = batchOrchestrator.startBatch(projectId, null, false);
        Assertions.assertEquals("SUCCESS", batch.getStatus());

        // 2. Verify /targets metadata discovery
        RowXRayService.XRayTargetsResult targetsResult = rowXRayService.listTargets(projectId);
        Assertions.assertNotNull(targetsResult);
        Assertions.assertEquals(4, targetsResult.getTargets().size(), "Demo sandbox should expose 4 target tables");
        Assertions.assertTrue(targetsResult.isIdMapAvailable(), "IdMapStore should be available after migration");
        Assertions.assertTrue(targetsResult.getIdMapDomains().contains("CUST_ID_MAP"));
        Assertions.assertFalse(targetsResult.getRecentBatches().isEmpty());

        // 3. Forward SOURCE_PK trace on sys_user_account (CUST_ID = 10005 has NUL char + TRIM/STRIP_NUL + DICT)
        RowXRayService.TraceRequest reqCust5 = new RowXRayService.TraceRequest();
        reqCust5.setTargetTable("sys_user_account");
        reqCust5.setLookupBy("SOURCE_PK");
        reqCust5.setPkValue("10005");
        RowXRayService.RowXRayResult resCust5 = rowXRayService.trace(projectId, reqCust5);

        Assertions.assertTrue(resCust5.isSourceFound());
        Assertions.assertTrue(resCust5.isTargetFound());
        Assertions.assertEquals("MATCH", resCust5.getOverallStatus());
        Assertions.assertEquals(0, resCust5.getSummary().getMismatchCount());
        Assertions.assertNotNull(resCust5.getIdMapping());
        Assertions.assertTrue(resCust5.getIdMapping().isHit());
        Assertions.assertEquals("CUST_ID_MAP", resCust5.getIdMapping().getDomain());
        Assertions.assertEquals("10005", resCust5.getIdMapping().getOldKey());
        Assertions.assertNotNull(resCust5.getTargetPkValue());

        RowXRayService.FieldTraceItem displayNameField = findField(resCust5.getFields(), "display_name");
        Assertions.assertNotNull(displayNameField);
        Assertions.assertEquals("MATCH", displayNameField.getStatus());
        Assertions.assertEquals("客户_5异常空字符测试", displayNameField.getExpectedValue());
        Assertions.assertEquals("客户_5异常空字符测试", displayNameField.getActualValue());
        Assertions.assertTrue(hasStepContaining(displayNameField.getTransformSteps(), "STRIP_NUL"),
                "Expected STRIP_NUL step in transformSteps");
        Assertions.assertTrue(hasStepContaining(displayNameField.getTransformSteps(), "TRIM"),
                "Expected TRIM step in transformSteps");

        RowXRayService.FieldTraceItem statusField = findField(resCust5.getFields(), "status");
        Assertions.assertNotNull(statusField);
        Assertions.assertEquals("DICT", statusField.getMode());
        Assertions.assertEquals("CUST_STATUS", statusField.getDictCode());
        Assertions.assertEquals(Boolean.TRUE, statusField.getDictHit());
        Assertions.assertEquals("MATCH", statusField.getStatus());
        Assertions.assertEquals("ACTIVE", statusField.getExpectedValue());
        Assertions.assertEquals("ACTIVE", statusField.getActualValue());

        RowXRayService.FieldTraceItem idField = findField(resCust5.getFields(), "id");
        Assertions.assertNotNull(idField);
        Assertions.assertEquals("MATCH", idField.getStatus());
        Assertions.assertEquals(resCust5.getIdMapping().getNewKey(), idField.getActualValue());

        RowXRayService.FieldTraceItem migratedAtField = findField(resCust5.getFields(), "migrated_at");
        Assertions.assertNotNull(migratedAtField);
        Assertions.assertEquals("DYNAMIC_SEQ", migratedAtField.getStatus());

        // 4. Forward SOURCE_PK trace on biz_order (KEEP_SOURCE + cross-job idLookup + DICT + DECIMAL)
        RowXRayService.TraceRequest reqOrd = new RowXRayService.TraceRequest();
        reqOrd.setTargetTable("biz_order");
        reqOrd.setLookupBy("SOURCE_PK");
        reqOrd.setPkValue("900001");
        RowXRayService.RowXRayResult resOrd = rowXRayService.trace(projectId, reqOrd);
        Assertions.assertTrue(resOrd.isSourceFound());
        Assertions.assertTrue(resOrd.isTargetFound());
        Assertions.assertEquals("MATCH", resOrd.getOverallStatus());
        Assertions.assertEquals(6, resOrd.getSummary().getMatchCount());
        Assertions.assertEquals(0, resOrd.getSummary().getMismatchCount());

        // 5. Reverse TARGET_PK trace on sys_user_account
        RowXRayService.TraceRequest reqRevAccount = new RowXRayService.TraceRequest();
        reqRevAccount.setTargetTable("sys_user_account");
        reqRevAccount.setLookupBy("TARGET_PK");
        reqRevAccount.setPkValue(resCust5.getTargetPkValue());
        RowXRayService.RowXRayResult resRevAccount = rowXRayService.trace(projectId, reqRevAccount);
        Assertions.assertTrue(resRevAccount.isTargetFound());
        Assertions.assertTrue(resRevAccount.isSourceFound());
        Assertions.assertEquals("10005", resRevAccount.getSourcePkValue());
        Assertions.assertEquals("MATCH", resRevAccount.getOverallStatus());

        // 6. Reverse TARGET_PK trace on sys_user_profile (exercises MapDB IdMapStore.findOldKeyByNewValue)
        MigProject project = projectService.getById(projectId);
        MigDatasource targetDs = datasourceService.getEntityRaw(project.getTargetDsId());
        String profilePk = null;
        String expectedAccountNewIdFor10001 = null;
        try (Connection conn = dsManager.getConnection(targetDs)) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT id FROM modern.sys_user_account WHERE legacy_cust_id = ?")) {
                ps.setLong(1, 10001L);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        expectedAccountNewIdFor10001 = String.valueOf(rs.getLong(1));
                    }
                }
            }
            Assertions.assertNotNull(expectedAccountNewIdFor10001);
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT id FROM modern.sys_user_profile WHERE user_id = ?")) {
                ps.setLong(1, Long.parseLong(expectedAccountNewIdFor10001));
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        profilePk = String.valueOf(rs.getLong(1));
                    }
                }
            }
        }
        Assertions.assertNotNull(profilePk, "Profile row for CUST_ID 10001 should exist");

        RowXRayService.TraceRequest reqRevProfile = new RowXRayService.TraceRequest();
        reqRevProfile.setTargetTable("sys_user_profile");
        reqRevProfile.setLookupBy("TARGET_PK");
        reqRevProfile.setPkValue(profilePk);
        RowXRayService.RowXRayResult resRevProfile = rowXRayService.trace(projectId, reqRevProfile);
        Assertions.assertTrue(resRevProfile.isTargetFound());
        Assertions.assertTrue(resRevProfile.isSourceFound());
        Assertions.assertEquals("ID_MAP_REVERSE", resRevProfile.getPkResolutionMode());
        Assertions.assertEquals("10001", resRevProfile.getSourcePkValue());
        Assertions.assertTrue(resRevProfile.getIdMapping().isHit());
        Assertions.assertEquals("MATCH", resRevProfile.getOverallStatus());

        // 7. Dirty record correlation (CUST_ID = 10017 had oversized login_name)
        RowXRayService.TraceRequest reqDirty = new RowXRayService.TraceRequest();
        reqDirty.setTargetTable("sys_user_account");
        reqDirty.setLookupBy("SOURCE_PK");
        reqDirty.setPkValue("10017");
        RowXRayService.RowXRayResult resDirty = rowXRayService.trace(projectId, reqDirty);
        Assertions.assertTrue(resDirty.isSourceFound());
        Assertions.assertFalse(resDirty.isTargetFound());
        Assertions.assertFalse(resDirty.getDirtyRecords().isEmpty(), "Dirty history must be correlated for CUST_ID 10017");
        Assertions.assertEquals("LENGTH_EXCEED", resDirty.getDirtyRecords().get(0).getErrorType());
        RowXRayService.FieldTraceItem usernameDirtyField = findField(resDirty.getFields(), "username");
        Assertions.assertNotNull(usernameDirtyField);
        Assertions.assertNotNull(usernameDirtyField.getEvalError(), "Length violation should be flagged on username");

        // 8. Source WHERE clause filtering detection (CUST_ID = 10050 has IS_DELETED = '1')
        RowXRayService.TraceRequest reqFiltered = new RowXRayService.TraceRequest();
        reqFiltered.setTargetTable("sys_user_account");
        reqFiltered.setLookupBy("SOURCE_PK");
        reqFiltered.setPkValue("10050");
        RowXRayService.RowXRayResult resFiltered = rowXRayService.trace(projectId, reqFiltered);
        Assertions.assertTrue(resFiltered.isSourceFound());
        Assertions.assertTrue(resFiltered.isSourceWhereFiltered());
        Assertions.assertFalse(resFiltered.isTargetFound());
        Assertions.assertEquals("ROUTE_SKIPPED", resFiltered.getOverallStatus());

        // 9. Tamper target DB column & verify field-level MISMATCH diff
        try (Connection conn = dsManager.getConnection(targetDs);
             PreparedStatement ps = conn.prepareStatement(
                     "UPDATE modern.sys_user_account SET display_name = ?, status = ? WHERE legacy_cust_id = ?")) {
            ps.setString(1, "TAMPERED_BY_XRAY_TEST");
            ps.setString(2, "CLOSED");
            ps.setLong(3, 10001L);
            int updated = ps.executeUpdate();
            Assertions.assertEquals(1, updated);
        }

        RowXRayService.TraceRequest reqTampered = new RowXRayService.TraceRequest();
        reqTampered.setTargetTable("sys_user_account");
        reqTampered.setLookupBy("SOURCE_PK");
        reqTampered.setPkValue("10001");
        RowXRayService.RowXRayResult resTampered = rowXRayService.trace(projectId, reqTampered);
        Assertions.assertEquals("MISMATCH", resTampered.getOverallStatus());
        Assertions.assertEquals(2, resTampered.getSummary().getMismatchCount());

        RowXRayService.FieldTraceItem tamperedName = findField(resTampered.getFields(), "display_name");
        Assertions.assertNotNull(tamperedName);
        Assertions.assertEquals("MISMATCH", tamperedName.getStatus());
        Assertions.assertEquals("客户_1", tamperedName.getExpectedValue());
        Assertions.assertEquals("TAMPERED_BY_XRAY_TEST", tamperedName.getActualValue());
        Assertions.assertNotNull(tamperedName.getDiffNote());

        RowXRayService.FieldTraceItem tamperedStatus = findField(resTampered.getFields(), "status");
        Assertions.assertNotNull(tamperedStatus);
        Assertions.assertEquals("MISMATCH", tamperedStatus.getStatus());
        Assertions.assertEquals("CLOSED", tamperedStatus.getActualValue());

        RowXRayService.FieldTraceItem intactUser = findField(resTampered.getFields(), "username");
        Assertions.assertNotNull(intactUser);
        Assertions.assertEquals("MATCH", intactUser.getStatus());

        // 10. Non-existent primary keys gracefully return MISSING without throwing 500
        RowXRayService.TraceRequest reqMissingSrc = new RowXRayService.TraceRequest();
        reqMissingSrc.setTargetTable("sys_user_account");
        reqMissingSrc.setLookupBy("SOURCE_PK");
        reqMissingSrc.setPkValue("999999999");
        RowXRayService.RowXRayResult resMissingSrc = rowXRayService.trace(projectId, reqMissingSrc);
        Assertions.assertFalse(resMissingSrc.isSourceFound());
        Assertions.assertFalse(resMissingSrc.isTargetFound());
        Assertions.assertEquals("BOTH_MISSING", resMissingSrc.getOverallStatus());
        for (RowXRayService.FieldTraceItem f : resMissingSrc.getFields()) {
            Assertions.assertEquals("SOURCE_MISSING", f.getStatus());
        }

        RowXRayService.TraceRequest reqMissingTgt = new RowXRayService.TraceRequest();
        reqMissingTgt.setTargetTable("biz_order");
        reqMissingTgt.setLookupBy("TARGET_PK");
        reqMissingTgt.setPkValue("999999999");
        RowXRayService.RowXRayResult resMissingTgt = rowXRayService.trace(projectId, reqMissingTgt);
        Assertions.assertFalse(resMissingTgt.isTargetFound());
        Assertions.assertFalse(resMissingTgt.isSourceFound());
        Assertions.assertEquals("BOTH_MISSING", resMissingTgt.getOverallStatus());
    }

    private static RowXRayService.FieldTraceItem findField(List<RowXRayService.FieldTraceItem> fields, String targetCol) {
        if (fields == null) return null;
        for (RowXRayService.FieldTraceItem f : fields) {
            if (f != null && targetCol.equalsIgnoreCase(f.getTargetCol())) {
                return f;
            }
        }
        return null;
    }

    private static boolean hasStepContaining(List<RowXRayService.TransformStep> steps, String token) {
        if (steps == null) return false;
        for (RowXRayService.TransformStep s : steps) {
            if (s != null && s.getOp() != null && s.getOp().toUpperCase().contains(token.toUpperCase())) {
                return true;
            }
        }
        return false;
    }
}
