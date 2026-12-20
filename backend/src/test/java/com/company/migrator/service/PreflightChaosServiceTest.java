package com.company.migrator.service;

import com.company.migrator.datasource.DynamicDataSourceManager;
import com.company.migrator.entity.MigDatasource;
import com.company.migrator.entity.MigMappingJob;
import com.company.migrator.spi.DialectRegistry;
import com.company.migrator.spi.SqlQuoter;
import com.company.migrator.spi.model.CanonicalType;
import com.company.migrator.spi.model.ColumnMeta;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest
public class PreflightChaosServiceTest {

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
    private PreflightChaosService preflightChaosService;

    @Autowired
    private DatasourceService datasourceService;

    @Autowired
    private MetadataService metadataService;

    @Autowired
    private MappingJobService mappingJobService;

    @Autowired
    private DynamicDataSourceManager dsManager;

    @Autowired
    private DialectRegistry dialectRegistry;

    @Test
    void testChaosScanQuickFixesAndRescanClearance() throws Exception {
        // 1. Initialize Demo Sandbox (H2 Oracle-sim -> H2 openGauss-sim)
        DemoSandboxService.DemoInitResult init = demoSandboxService.initDemoSandbox();
        Long projectId = init.getProjectId();
        Assertions.assertNotNull(projectId);
        metadataService.evictDatasourceCache(init.getSourceDsId());
        metadataService.evictDatasourceCache(init.getTargetDsId());

        MigDatasource srcDs = datasourceService.getEntityRaw(init.getSourceDsId());
        MigDatasource tgtDs = datasourceService.getEntityRaw(init.getTargetDsId());

        // 2. Inject real-world chaos edge cases into source H2 tables:
        //    - Multi-byte Chinese value (15 chars <= 32, 45 UTF-8 bytes > 32) on CHAR-semantic H2 target sys_user_profile.city VARCHAR(32)
        //      must NOT falsely trigger HIGH BYTE_LENGTH_OVERFLOW (P2-14 fix)
        //    - NUL_BYTE_DETECTED: \u0000 embedded in OLD_CUSTOMER_EXT.CITY (no STRIP_NUL configured on city)
        //    - CHAR_LENGTH_OVERFLOW: OLD_CUSTOMER.LOGIN_NAME already has 50-char rows > target sys_user_account.username VARCHAR(24)
        //    - NOT_NULL_VIOLATION: NULL in OLD_ORDER.ORDER_NO -> target biz_order.order_no VARCHAR(64) NOT NULL
        //    - TRAILING_SPACE_RISK: leading/trailing spaces in OLD_ORDER.ORDER_NO -> target biz_order.order_no (no TRIM)
        //    - NUMERIC_PRECISION_OVERFLOW: shrink target biz_order.amount to DECIMAL(6,2) while source has amounts >= 10000.00 (5 int digits > 4 allowed)
        try (Connection srcConn = dsManager.getConnection(srcDs)) {
            try (PreparedStatement ps = srcConn.prepareStatement(
                    "INSERT INTO LEGACY.OLD_CUSTOMER_EXT (CUST_ID, ID_CARD, MOBILE, CITY) VALUES (?, ?, ?, ?)")) {
                // 15 Chinese characters = 45 UTF-8 bytes > target VARCHAR(32)
                ps.setLong(1, 99001L);
                ps.setString(2, "110101199001019901");
                ps.setString(3, "13800139901");
                ps.setString(4, "北京市朝阳区望京街道国际商业中心区");
                ps.executeUpdate();

                // NUL byte inside string column without STRIP_NUL
                ps.setLong(1, 99002L);
                ps.setString(2, "110101199001019902");
                ps.setString(3, "13800139902");
                ps.setString(4, "杭州\u0000西湖区");
                ps.executeUpdate();
            }
            try (PreparedStatement ps = srcConn.prepareStatement(
                    "INSERT INTO LEGACY.OLD_ORDER (ORDER_ID, CUST_ID, ORDER_NO, CHANNEL_CODE, AMOUNT, ORDER_TIME) "
                            + "VALUES (?, ?, ?, ?, ?, CURRENT_TIMESTAMP)")) {
                // Row with NULL in NOT NULL target column order_no
                ps.setLong(1, 999001L);
                ps.setLong(2, 10001L);
                ps.setNull(3, java.sql.Types.VARCHAR);
                ps.setString(4, "1");
                ps.setBigDecimal(5, new java.math.BigDecimal("12800.50"));
                ps.executeUpdate();

                // Row with leading/trailing spaces in order_no
                ps.setLong(1, 999002L);
                ps.setLong(2, 10002L);
                ps.setString(3, "  ORD_TRAILING_SPACE_01  ");
                ps.setString(4, "2");
                ps.setBigDecimal(5, new java.math.BigDecimal("256.00"));
                ps.executeUpdate();
            }
        }

        try (Connection tgtConn = dsManager.getConnection(tgtDs);
             Statement st = tgtConn.createStatement()) {
            st.execute("ALTER TABLE \"modern\".\"biz_order\" ALTER COLUMN \"amount\" SET DATA TYPE DECIMAL(6,2)");
        }
        metadataService.evictDatasourceCache(tgtDs.getId());

        // 3. Run FAST_SAMPLE chaos scan
        PreflightChaosService.ChaosScanReq fastReq = new PreflightChaosService.ChaosScanReq();
        fastReq.setMode(PreflightChaosService.MODE_FAST_SAMPLE);
        fastReq.setSampleLimit(5000);
        PreflightChaosService.ChaosScanReport fastReport = preflightChaosService.runChaosScan(projectId, fastReq);

        Assertions.assertEquals(PreflightChaosService.MODE_FAST_SAMPLE, fastReport.getScanMode());
        Assertions.assertTrue(fastReport.getScannedTables() >= 3, "Should scan all 3 source tables");
        Assertions.assertTrue(fastReport.getScannedColumns() >= 8, "Should scan mapped columns");
        Assertions.assertTrue(fastReport.getExecutedSqlBatches() >= 3, "Should execute merged batches");
        Assertions.assertTrue(fastReport.getHighRiskCount() >= 3, "Should catch multiple HIGH risks");

        Set<String> fastRiskTypes = extractRiskTypes(fastReport);
        Assertions.assertFalse(fastRiskTypes.contains(PreflightChaosService.RISK_BYTE_LENGTH_OVERFLOW),
                "CHAR-semantic H2 target must not falsely report BYTE_LENGTH_OVERFLOW, got: " + fastRiskTypes);
        Assertions.assertTrue(fastRiskTypes.contains(PreflightChaosService.RISK_CHAR_LENGTH_OVERFLOW),
                "FAST_SAMPLE must detect CHAR_LENGTH_OVERFLOW, got: " + fastRiskTypes);
        Assertions.assertTrue(fastRiskTypes.contains(PreflightChaosService.RISK_NUL_BYTE_DETECTED),
                "FAST_SAMPLE must detect NUL_BYTE_DETECTED, got: " + fastRiskTypes);
        Assertions.assertTrue(fastRiskTypes.contains(PreflightChaosService.RISK_NOT_NULL_VIOLATION),
                "FAST_SAMPLE must detect NOT_NULL_VIOLATION, got: " + fastRiskTypes);
        Assertions.assertTrue(fastRiskTypes.contains(PreflightChaosService.RISK_TRAILING_SPACE_RISK),
                "FAST_SAMPLE must detect TRAILING_SPACE_RISK, got: " + fastRiskTypes);
        Assertions.assertTrue(fastRiskTypes.contains(PreflightChaosService.RISK_NUMERIC_PRECISION_OVERFLOW),
                "FAST_SAMPLE must detect NUMERIC_PRECISION_OVERFLOW, got: " + fastRiskTypes);

        // 4. Run FULL_SCAN chaos scan
        PreflightChaosService.ChaosScanReq fullReq = new PreflightChaosService.ChaosScanReq();
        fullReq.setMode(PreflightChaosService.MODE_FULL_SCAN);
        PreflightChaosService.ChaosScanReport fullReport = preflightChaosService.runChaosScan(projectId, fullReq);

        Assertions.assertEquals(PreflightChaosService.MODE_FULL_SCAN, fullReport.getScanMode());
        Set<String> fullRiskTypes = extractRiskTypes(fullReport);
        Assertions.assertFalse(fullRiskTypes.contains(PreflightChaosService.RISK_BYTE_LENGTH_OVERFLOW));
        Assertions.assertTrue(fullRiskTypes.contains(PreflightChaosService.RISK_CHAR_LENGTH_OVERFLOW));
        Assertions.assertTrue(fullRiskTypes.contains(PreflightChaosService.RISK_NUL_BYTE_DETECTED));
        Assertions.assertTrue(fullRiskTypes.contains(PreflightChaosService.RISK_NOT_NULL_VIOLATION));
        Assertions.assertTrue(fullRiskTypes.contains(PreflightChaosService.RISK_TRAILING_SPACE_RISK));
        Assertions.assertTrue(fullRiskTypes.contains(PreflightChaosService.RISK_NUMERIC_PRECISION_OVERFLOW));

        // Record pre-fix versions to verify rollbackable snapshot bump
        Map<Long, Integer> preVersions = new HashMap<Long, Integer>();
        for (MigMappingJob j : mappingJobService.listByProject(projectId)) {
            preVersions.put(j.getId(), j.getVersion());
        }

        // 5. Apply quick fixes for all rule-fixable risks (SET_TRUNCATE, ADD_STRIP_NUL, ADD_TRIM, ADD_NULL_DEFAULT)
        PreflightChaosService.ApplyFixesReq fixReq = new PreflightChaosService.ApplyFixesReq();
        for (PreflightChaosService.ChaosRiskItem risk : fullReport.getRisks()) {
            if (risk.getSuggestedAction() != null && !risk.getSuggestedAction().isEmpty()) {
                PreflightChaosService.QuickFixItem f = new PreflightChaosService.QuickFixItem();
                f.setJobId(risk.getJobId());
                f.setTargetTable(risk.getTargetTable());
                f.setTargetColumn(risk.getTargetColumn());
                f.setAction(risk.getSuggestedAction());
                fixReq.getFixes().add(f);
            }
        }
        Assertions.assertTrue(fixReq.getFixes().size() >= 4, "Should have at least 4 quick fixes to apply");

        PreflightChaosService.ApplyFixesResult fixResult = preflightChaosService.applyQuickFixes(projectId, fixReq);
        Assertions.assertTrue(fixResult.getUpdatedJobs() >= 1);
        Assertions.assertTrue(fixResult.getAppliedFixes() >= 4);
        Assertions.assertTrue(fixResult.getErrors().isEmpty(), "Quick fixes should produce no errors");

        // Verify snapshot version incremented
        for (PreflightChaosService.JobFixOutcome jo : fixResult.getJobOutcomes()) {
            Integer oldVer = preVersions.get(jo.getJobId());
            Assertions.assertNotNull(oldVer);
            Assertions.assertTrue(jo.getNewVersion() > oldVer, "Job snapshot version must increment for rollback");
        }

        // Verify idempotency: re-applying exact same fixes should apply 0 new changes
        PreflightChaosService.ApplyFixesResult idempotentRes = preflightChaosService.applyQuickFixes(projectId, fixReq);
        Assertions.assertEquals(0, idempotentRes.getAppliedFixes(), "Repeated quick-fix call must be idempotent");
        Assertions.assertEquals(0, idempotentRes.getUpdatedJobs(), "Idempotent call must not create redundant versions");

        // 6. Execute widen DDL for NUMERIC_PRECISION_OVERFLOW on target DB as well
        List<PreflightChaosService.WidenDdlItemReq> numWidenItems = new ArrayList<PreflightChaosService.WidenDdlItemReq>();
        for (PreflightChaosService.ChaosRiskItem risk : fullReport.getRisks()) {
            if (PreflightChaosService.RISK_NUMERIC_PRECISION_OVERFLOW.equals(risk.getRiskType())) {
                PreflightChaosService.WidenDdlItemReq wi = new PreflightChaosService.WidenDdlItemReq();
                wi.setTargetSchema(risk.getTargetSchema());
                wi.setTargetTable(risk.getTargetTable());
                wi.setTargetColumn(risk.getTargetColumn());
                wi.setRecommendedPrecision(risk.getRecommendedPrecision());
                wi.setRecommendedScale(risk.getRecommendedScale());
                wi.setCanonicalType(risk.getCanonicalType());
                numWidenItems.add(wi);
            }
        }
        PreflightChaosService.WidenDdlReq numDdlReq = new PreflightChaosService.WidenDdlReq();
        numDdlReq.setItems(numWidenItems);
        PreflightChaosService.WidenDdlReport numDdlReport = preflightChaosService.generateWidenDdl(projectId, numDdlReq);
        Assertions.assertEquals(1, numDdlReport.getStatementCount());
        try (Connection tgtConn = dsManager.getConnection(tgtDs);
             Statement st = tgtConn.createStatement()) {
            for (PreflightChaosService.WidenDdlStatement stmt : numDdlReport.getStatements()) {
                String sql = stmt.getAlterSql().replaceAll(";\\s*$", "");
                st.execute(sql);
            }
        }
        metadataService.evictDatasourceCache(tgtDs.getId());

        // 7. Re-run FULL_SCAN: all risks must now be cleared to ZERO!
        PreflightChaosService.ChaosScanReport afterReport = preflightChaosService.runChaosScan(projectId, fullReq);
        Assertions.assertEquals(0, afterReport.getTotalRisks(),
                "All risks should be cleared after quick-fixes + numeric widen DDL, remaining: " + afterReport.getRisks());
    }

    @Test
    void testGenerateWidenDdlAndTierRoundingAcrossDialects() throws Exception {
        // Verify 1.25x canonical tier rounding: 16/32/64/128/256/512/1024/2000/4000
        Assertions.assertEquals(16, PreflightChaosService.roundUpSafeLength(10));
        Assertions.assertEquals(32, PreflightChaosService.roundUpSafeLength(25));
        Assertions.assertEquals(64, PreflightChaosService.roundUpSafeLength(45));
        Assertions.assertEquals(128, PreflightChaosService.roundUpSafeLength(100));
        Assertions.assertEquals(256, PreflightChaosService.roundUpSafeLength(180));
        Assertions.assertEquals(512, PreflightChaosService.roundUpSafeLength(380));
        Assertions.assertEquals(1024, PreflightChaosService.roundUpSafeLength(700));
        Assertions.assertEquals(2000, PreflightChaosService.roundUpSafeLength(1400));
        Assertions.assertEquals(4000, PreflightChaosService.roundUpSafeLength(3000));
        Assertions.assertTrue(PreflightChaosService.roundUpSafeLength(3500) > 4000);

        PreflightChaosService.WidenDdlItemReq item = new PreflightChaosService.WidenDdlItemReq();
        item.setTargetTable("sys_user_account");
        item.setTargetColumn("username");
        item.setRecommendedLength(45); // non-tier raw length -> ceil(45 * 1.25) = 57 -> tier 64
        item.setCanonicalType("STRING");

        ColumnMeta notNullCol = new ColumnMeta();
        notNullCol.setName("username");
        notNullCol.setNativeType("VARCHAR");
        notNullCol.setCanonicalType(CanonicalType.STRING);
        notNullCol.setLength(24);
        notNullCol.setNullable(false);

        // DM8
        SqlQuoter dmQuoter = dialectRegistry.get("DM8").sqlQuoter();
        PreflightChaosService.WidenDdlStatement dmStmt = PreflightChaosService.buildWidenAlterSql(
                "DM8", dmQuoter, "MIG_NEW", item, notNullCol);
        Assertions.assertEquals(64, dmStmt.getRecommendedLength());
        Assertions.assertTrue(dmStmt.getAlterSql().startsWith("ALTER TABLE ") && dmStmt.getAlterSql().contains("MODIFY (")
                && dmStmt.getAlterSql().contains("VARCHAR2(64)"), "DM8 SQL: " + dmStmt.getAlterSql());

        // ORACLE
        SqlQuoter oraQuoter = dialectRegistry.get("ORACLE").sqlQuoter();
        PreflightChaosService.WidenDdlStatement oraStmt = PreflightChaosService.buildWidenAlterSql(
                "ORACLE", oraQuoter, "MIG_NEW", item, notNullCol);
        Assertions.assertTrue(oraStmt.getAlterSql().contains("MODIFY (") && oraStmt.getAlterSql().contains("VARCHAR2(64 CHAR)"),
                "Oracle SQL: " + oraStmt.getAlterSql());

        // DM8 >4000 (<=8188) stays VARCHAR2, while >8188 & Oracle >4000 emit safe 4-step CLOB migration script
        PreflightChaosService.WidenDdlItemReq dmMidItem = new PreflightChaosService.WidenDdlItemReq();
        dmMidItem.setTargetTable("NEW_HOLIDAY");
        dmMidItem.setTargetColumn("LONG_COL");
        dmMidItem.setRecommendedLength(4500);
        dmMidItem.setCanonicalType("STRING");
        PreflightChaosService.WidenDdlStatement dmMidStmt = PreflightChaosService.buildWidenAlterSql(
                "DM8", dmQuoter, "MIG_NEW", dmMidItem, notNullCol);
        Assertions.assertTrue(dmMidStmt.getAlterSql().contains("VARCHAR2(") && !dmMidStmt.getAlterSql().contains("MODIFY (\"LONG_COL\" CLOB)"),
                "DM8 <=8188 should stay VARCHAR2: " + dmMidStmt.getAlterSql());

        PreflightChaosService.WidenDdlItemReq oraClobItem = new PreflightChaosService.WidenDdlItemReq();
        oraClobItem.setTargetTable("NEW_HOLIDAY");
        oraClobItem.setTargetColumn("LONG_COL");
        oraClobItem.setRecommendedLength(4500);
        oraClobItem.setCanonicalType("STRING");
        PreflightChaosService.WidenDdlStatement oraClobStmt = PreflightChaosService.buildWidenAlterSql(
                "ORACLE", oraQuoter, "MIG_NEW", oraClobItem, notNullCol);
        Assertions.assertTrue(oraClobStmt.getAlterSql().contains("RENAME COLUMN") && !oraClobStmt.getAlterSql().contains("MODIFY (\"LONG_COL\" CLOB)"),
                "Oracle >4000 must emit safe 4-step CLOB script: " + oraClobStmt.getAlterSql());

        // OPENGAUSS / POSTGRESQL
        SqlQuoter ogQuoter = dialectRegistry.get("OPENGAUSS").sqlQuoter();
        PreflightChaosService.WidenDdlStatement ogStmt = PreflightChaosService.buildWidenAlterSql(
                "OPENGAUSS", ogQuoter, "modern", item, notNullCol);
        Assertions.assertTrue(ogStmt.getAlterSql().contains("ALTER COLUMN ") && ogStmt.getAlterSql().contains("TYPE VARCHAR(64)"),
                "openGauss SQL: " + ogStmt.getAlterSql());

        // MYSQL
        SqlQuoter genericQuoter = dialectRegistry.get("GENERIC").sqlQuoter();
        PreflightChaosService.WidenDdlStatement mysqlStmt = PreflightChaosService.buildWidenAlterSql(
                "MYSQL", genericQuoter, "modern", item, notNullCol);
        Assertions.assertTrue(mysqlStmt.getAlterSql().contains("MODIFY COLUMN ")
                && mysqlStmt.getAlterSql().contains("VARCHAR(64) NOT NULL"),
                "MySQL SQL: " + mysqlStmt.getAlterSql());

        // H2 + live execution test against sandbox target H2 DB
        DemoSandboxService.DemoInitResult init = demoSandboxService.initDemoSandbox();
        PreflightChaosService.WidenDdlReq ddlReq = new PreflightChaosService.WidenDdlReq();
        ddlReq.setItems(Collections.singletonList(item));
        PreflightChaosService.WidenDdlReport report = preflightChaosService.generateWidenDdl(init.getProjectId(), ddlReq);
        Assertions.assertEquals("H2", report.getTargetDialect());
        Assertions.assertEquals(1, report.getStatementCount());
        String h2Sql = report.getStatements().get(0).getAlterSql();
        Assertions.assertTrue(h2Sql.contains("ALTER COLUMN") && h2Sql.contains("SET DATA TYPE VARCHAR(64)"),
                "H2 SQL: " + h2Sql);

        MigDatasource tgtDs = datasourceService.getEntityRaw(init.getTargetDsId());
        try (Connection conn = dsManager.getConnection(tgtDs);
             Statement st = conn.createStatement()) {
            st.execute(h2Sql.replaceAll(";\\s*$", ""));
        }
    }

    private static Set<String> extractRiskTypes(PreflightChaosService.ChaosScanReport report) {
        Set<String> types = new HashSet<String>();
        if (report != null && report.getRisks() != null) {
            for (PreflightChaosService.ChaosRiskItem item : report.getRisks()) {
                types.add(item.getRiskType());
            }
        }
        return types;
    }
}
