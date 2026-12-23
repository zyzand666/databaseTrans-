package com.company.migrator.service;

import com.company.migrator.common.BizException;
import com.company.migrator.common.ErrorCode;
import com.company.migrator.common.SnowflakeIdGenerator;
import com.company.migrator.dto.MappingJobSummaryDto;
import com.company.migrator.dto.dsl.MappingJobDsl;
import com.company.migrator.engine.BatchOrchestrator;
import com.company.migrator.engine.DryRunExecutor;
import com.company.migrator.engine.TransformEngine;
import com.company.migrator.entity.MigDatasource;
import com.company.migrator.entity.MigExecBatch;
import com.company.migrator.entity.MigMappingJob;
import com.company.migrator.entity.MigProject;
import com.company.migrator.entity.MigVerifyReport;
import com.company.migrator.mcp.McpSemanticAnalyzer;
import com.company.migrator.mcp.McpToolService;
import com.company.migrator.spi.model.CanonicalType;
import com.company.migrator.spi.model.ColumnMeta;
import com.company.migrator.spi.model.RowData;
import com.company.migrator.spi.model.RowSchema;
import com.company.migrator.spi.model.TargetRow;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Verifies full-pipeline support for pending-evaluation placeholder field mapping rows
 * (blank/whitespace/null targetCol):
 * 1. Strict DSL validation & versioned save + summary counts;
 * 2. Rejection when a target table has zero non-blank targetCol mappings;
 * 3. TransformEngine, DryRun (with zero-commit sandbox write), BatchOrchestrator end-to-end migration,
 *    VerifyService, and RowXRayService with placeholder rows interleaved at first, middle, and last positions;
 * 4. ExcelMappingService export -> preview -> strict commit round-trip fidelity.
 */
@SpringBootTest
public class PlaceholderFieldMappingTest {

    @TempDir
    static Path tempWorkDir;

    @DynamicPropertySource
    static void overrideProps(DynamicPropertyRegistry registry) {
        registry.add("migrator.work-dir", () -> tempWorkDir.toAbsolutePath().toString());
        registry.add("migrator.drivers-dir", () -> tempWorkDir.resolve("drivers").toAbsolutePath().toString());
    }

    @Autowired
    private DatasourceService datasourceService;

    @Autowired
    private ProjectService projectService;

    @Autowired
    private MappingJobService mappingJobService;

    private final TransformEngine transformEngine = new TransformEngine(new SnowflakeIdGenerator(1L));

    @Autowired
    private BatchOrchestrator batchOrchestrator;

    @Autowired
    private VerifyService verifyService;

    @Autowired
    private RowXRayService rowXRayService;

    @Autowired
    private ExcelMappingService excelMappingService;

    @Autowired
    private McpSemanticAnalyzer mcpSemanticAnalyzer;

    @Autowired
    private McpToolService mcpToolService;

    @Autowired
    private ObjectMapper objectMapper;

    private static class LiveEnv {
        String srcUrl;
        String tgtUrl;
        MigDatasource srcDs;
        MigDatasource tgtDs;
        MigProject srcProj;
        MigProject importProj;
    }

    private LiveEnv setupEnv(String tag) throws Exception {
        LiveEnv env = new LiveEnv();
        long ts = System.nanoTime();
        env.srcUrl = "jdbc:h2:mem:ph_src_" + tag + "_" + ts + ";DB_CLOSE_DELAY=-1;DATABASE_TO_UPPER=TRUE";
        env.tgtUrl = "jdbc:h2:mem:ph_tgt_" + tag + "_" + ts + ";DB_CLOSE_DELAY=-1;DATABASE_TO_UPPER=TRUE";

        try (Connection sc = DriverManager.getConnection(env.srcUrl, "sa", "");
             Statement st = sc.createStatement()) {
            st.execute("CREATE TABLE SRC_USER ("
                    + "USER_ID BIGINT PRIMARY KEY, "
                    + "USER_NAME VARCHAR(100), "
                    + "LEGACY_EXTRA_1 VARCHAR(100), "
                    + "AGE INT, "
                    + "LEGACY_EXTRA_2 VARCHAR(100), "
                    + "STATUS_CD VARCHAR(16))");
            st.execute("INSERT INTO SRC_USER VALUES (101, 'Alice', 'EXT_A1', 28, 'EXT_A2', '1')");
            st.execute("INSERT INTO SRC_USER VALUES (102, 'Bob',   'EXT_B1', 35, 'EXT_B2', '2')");
            st.execute("INSERT INTO SRC_USER VALUES (103, 'Carol', 'EXT_C1', 42, 'EXT_C2', '1')");
        }

        try (Connection tc = DriverManager.getConnection(env.tgtUrl, "sa", "");
             Statement st = tc.createStatement()) {
            st.execute("CREATE TABLE TGT_USER ("
                    + "ID BIGINT PRIMARY KEY, "
                    + "FULL_NAME VARCHAR(100) NOT NULL, "
                    + "AGE INT, "
                    + "STATUS_LABEL VARCHAR(32))");
        }

        DatasourceService.DatasourceUpsertReq sReq = new DatasourceService.DatasourceUpsertReq();
        sReq.setName("PH_SRC_" + tag + "_" + ts);
        sReq.setRole("SOURCE");
        sReq.setDbType("H2");
        sReq.setJdbcUrl(env.srcUrl);
        sReq.setUsername("sa");
        sReq.setPassword("");
        sReq.setDefaultSchema("PUBLIC");
        env.srcDs = datasourceService.create(sReq);

        DatasourceService.DatasourceUpsertReq tReq = new DatasourceService.DatasourceUpsertReq();
        tReq.setName("PH_TGT_" + tag + "_" + ts);
        tReq.setRole("TARGET");
        tReq.setDbType("H2");
        tReq.setJdbcUrl(env.tgtUrl);
        tReq.setUsername("sa");
        tReq.setPassword("");
        tReq.setDefaultSchema("PUBLIC");
        env.tgtDs = datasourceService.create(tReq);

        MigProject p1 = new MigProject();
        p1.setProjectCode("PH_P1_" + tag + "_" + ts);
        p1.setName("占位字段测试项目1_" + tag);
        p1.setSourceDsId(env.srcDs.getId());
        p1.setTargetDsId(env.tgtDs.getId());
        p1.setSourceSchema("PUBLIC");
        p1.setTargetSchema("PUBLIC");
        env.srcProj = projectService.create(p1);

        MigProject p2 = new MigProject();
        p2.setProjectCode("PH_P2_" + tag + "_" + ts);
        p2.setName("占位字段测试导入项目_" + tag);
        p2.setSourceDsId(env.srcDs.getId());
        p2.setTargetDsId(env.tgtDs.getId());
        p2.setSourceSchema("PUBLIC");
        p2.setTargetSchema("PUBLIC");
        env.importProj = projectService.create(p2);

        return env;
    }

    /**
     * Builds a DSL with 4 valid mapped columns and 4 placeholder rows (blank/null/whitespace targetCol)
     * interleaved at FIRST (idx 0), MIDDLE (idx 2, 4), and LAST (idx 7) positions.
     */
    private MappingJobDsl buildInterleavedPlaceholderDsl(String jobCode, String jobName) {
        MappingJobDsl dsl = new MappingJobDsl();
        dsl.setJobCode(jobCode);
        dsl.setJobName(jobName);

        MappingJobDsl.SourceSpec src = new MappingJobDsl.SourceSpec();
        src.setMode("SINGLE");
        MappingJobDsl.TableRef base = new MappingJobDsl.TableRef();
        base.setAlias("t0");
        base.setSchema("PUBLIC");
        base.setTable("SRC_USER");
        base.setPkColumns(Collections.singletonList("USER_ID"));
        src.setBaseTable(base);
        dsl.setSource(src);

        MappingJobDsl.TargetTableSpec tgt = new MappingJobDsl.TargetTableSpec();
        tgt.setTargetId("tgt_user");
        tgt.setSchema("PUBLIC");
        tgt.setTable("TGT_USER");
        tgt.getPkStrategy().setMode("KEEP_SOURCE");
        tgt.getPkStrategy().setPkColumn("ID");
        tgt.getWriteStrategy().setWriteMode("JDBC_BATCH");
        tgt.getWriteStrategy().setPreCleanMode("TRUNCATE");

        // Index 0 (FIRST): empty-string targetCol placeholder
        MappingJobDsl.FieldMappingSpec ph0 = new MappingJobDsl.FieldMappingSpec();
        ph0.setTargetCol("");
        ph0.setMode("DIRECT");
        ph0.setSourceCol("t0.LEGACY_EXTRA_1");
        ph0.setReviewStatus("PENDING");
        ph0.setRemark("新表暂缺此列，待评估是否新增字段");

        // Index 1 (valid): ID
        MappingJobDsl.FieldMappingSpec f1 = new MappingJobDsl.FieldMappingSpec();
        f1.setTargetCol("ID");
        f1.setMode("DIRECT");
        f1.setSourceCol("t0.USER_ID");

        // Index 2 (MIDDLE): null targetCol placeholder with intentionally incomplete EXPR to prove it is skipped
        MappingJobDsl.FieldMappingSpec ph2 = new MappingJobDsl.FieldMappingSpec();
        ph2.setTargetCol(null);
        ph2.setMode("EXPR");
        ph2.setExpr("unfinished_expr(((");
        ph2.setReviewStatus("PENDING");
        ph2.setRemark("中间占位：待评审计算口径");

        // Index 3 (valid): FULL_NAME
        MappingJobDsl.FieldMappingSpec f3 = new MappingJobDsl.FieldMappingSpec();
        f3.setTargetCol("FULL_NAME");
        f3.setMode("DIRECT");
        f3.setSourceCol("t0.USER_NAME");

        // Index 4 (MIDDLE): whitespace-only targetCol placeholder
        MappingJobDsl.FieldMappingSpec ph4 = new MappingJobDsl.FieldMappingSpec();
        ph4.setTargetCol("   ");
        ph4.setMode("DIRECT");
        ph4.setSourceCol("t0.LEGACY_EXTRA_2");
        ph4.setRemark("空白目标列占位说明");

        // Index 5 (valid): AGE
        MappingJobDsl.FieldMappingSpec f5 = new MappingJobDsl.FieldMappingSpec();
        f5.setTargetCol("AGE");
        f5.setMode("DIRECT");
        f5.setSourceCol("t0.AGE");

        // Index 6 (valid): STATUS_LABEL
        MappingJobDsl.FieldMappingSpec f6 = new MappingJobDsl.FieldMappingSpec();
        f6.setTargetCol("STATUS_LABEL");
        f6.setMode("CONST");
        f6.setConstVal("ACTIVE");

        // Index 7 (LAST): empty-string targetCol placeholder
        MappingJobDsl.FieldMappingSpec ph7 = new MappingJobDsl.FieldMappingSpec();
        ph7.setTargetCol("");
        ph7.setMode("DIRECT");
        ph7.setSourceCol("t0.STATUS_CD");
        ph7.setReviewStatus("PENDING");
        ph7.setRemark("末行占位：待确认状态码去向");

        tgt.setFieldMappings(new ArrayList<MappingJobDsl.FieldMappingSpec>(
                Arrays.asList(ph0, f1, ph2, f3, ph4, f5, f6, ph7)));
        dsl.setTargets(Collections.singletonList(tgt));
        return dsl;
    }

    @Test
    void testStrictValidationSaveAndSummaryStats() throws Exception {
        LiveEnv env = setupEnv("VALIDATE");
        MappingJobDsl dsl = buildInterleavedPlaceholderDsl("JOB_PH_VAL", "含占位行严格保存测试");

        // 1. Strict validation must PASS even with interleaved blank/null/whitespace targetCol rows
        Assertions.assertDoesNotThrow(() ->
                MappingJobService.validateDslStrict(dsl, transformEngine, Collections.<String>emptySet(), null));

        // 2. Non-draft strict save succeeds and normalizes review metadata on placeholder rows too
        MigMappingJob req = new MigMappingJob();
        req.setProjectId(env.srcProj.getId());
        req.setJobCode("JOB_PH_VAL");
        req.setJobName("含占位行严格保存测试");
        req.setEnabled(1);
        req.setDslJson(objectMapper.writeValueAsString(dsl));
        req.setDependsOnJson("[]");
        MigMappingJob saved = mappingJobService.save(req, "严格保存含占位行任务", false, false);
        Assertions.assertNotNull(saved.getId());

        // Reload and verify placeholder rows retained reviewStatus, remark, and remarkUpdatedAt
        MappingJobDsl reloaded = mappingJobService.parseDsl(mappingJobService.getById(saved.getId()).getDslJson());
        List<MappingJobDsl.FieldMappingSpec> allRows = reloaded.getTargets().get(0).getFieldMappings();
        Assertions.assertEquals(8, allRows.size());
        Assertions.assertEquals(4, MappingJobDsl.effectiveFieldMappings(reloaded.getTargets().get(0)).size());
        Assertions.assertEquals("PENDING", allRows.get(0).getReviewStatus());
        Assertions.assertEquals("新表暂缺此列，待评估是否新增字段", allRows.get(0).getRemark());
        Assertions.assertNotNull(allRows.get(0).getRemarkUpdatedAt());

        // 3. Summary stats: mappedFieldCount = 4 (effective only), pendingReviewFieldCount = 3, remarkedFieldCount = 4
        List<MigMappingJob> summaries = mappingJobService.listSummaryByProject(env.srcProj.getId());
        Assertions.assertEquals(1, summaries.size());
        MappingJobSummaryDto sum = (MappingJobSummaryDto) summaries.get(0);
        Assertions.assertEquals(Integer.valueOf(4), sum.getMappedFieldCount());
        Assertions.assertEquals(Integer.valueOf(3), sum.getPendingReviewFieldCount());
        Assertions.assertEquals(Integer.valueOf(4), sum.getRemarkedFieldCount());
        Assertions.assertEquals("READY", sum.getConfigStatus());

        // 4. Target table with ALL blank targetCol rows MUST be rejected by strict validation
        MappingJobDsl allBlankDsl = buildInterleavedPlaceholderDsl("JOB_ALL_BLANK", "全空目标列拒绝测试");
        MappingJobDsl.TargetTableSpec onlyBlankTarget = allBlankDsl.getTargets().get(0);
        List<MappingJobDsl.FieldMappingSpec> onlyPlaceholders = new ArrayList<MappingJobDsl.FieldMappingSpec>();
        onlyPlaceholders.add(onlyBlankTarget.getFieldMappings().get(0));
        onlyPlaceholders.add(onlyBlankTarget.getFieldMappings().get(4));
        onlyBlankTarget.setFieldMappings(onlyPlaceholders);

        BizException ex = Assertions.assertThrows(BizException.class, () ->
                MappingJobService.validateDslStrict(allBlankDsl, transformEngine, Collections.<String>emptySet(), null));
        Assertions.assertEquals(ErrorCode.DSL_INVALID, ex.getCode());
        Assertions.assertTrue(ex.getMessage().contains("至少需要配置 1 条已指定目标列的有效字段映射"),
                "Unexpected error message: " + ex.getMessage());

        // Draft save of all-blank job should report mappedFieldCount=0, configStatus=NEED_FIELDS, but keep review/remark counts
        MigMappingJob draftReq = new MigMappingJob();
        draftReq.setProjectId(env.srcProj.getId());
        draftReq.setJobCode("JOB_ALL_BLANK");
        draftReq.setJobName("全空目标列草稿");
        draftReq.setEnabled(0);
        draftReq.setDslJson(objectMapper.writeValueAsString(allBlankDsl));
        draftReq.setDependsOnJson("[]");
        mappingJobService.save(draftReq, "草稿保存", false, true);

        List<MigMappingJob> summaries2 = mappingJobService.listSummaryByProject(env.srcProj.getId());
        MappingJobSummaryDto blankSum = null;
        for (MigMappingJob j : summaries2) {
            if ("JOB_ALL_BLANK".equals(j.getJobCode())) {
                blankSum = (MappingJobSummaryDto) j;
            }
        }
        Assertions.assertNotNull(blankSum);
        Assertions.assertEquals(Integer.valueOf(0), blankSum.getMappedFieldCount());
        Assertions.assertEquals("NEED_FIELDS", blankSum.getConfigStatus());
        Assertions.assertEquals(Integer.valueOf(1), blankSum.getPendingReviewFieldCount());
        Assertions.assertEquals(Integer.valueOf(2), blankSum.getRemarkedFieldCount());
    }

    @Test
    void testTransformDryRunMigrationVerifyAndXRayWithInterleavedPlaceholders() throws Exception {
        LiveEnv env = setupEnv("E2E");
        MappingJobDsl dsl = buildInterleavedPlaceholderDsl("JOB_PH_E2E", "占位行全链路对齐测试");

        // 1. Direct TransformEngine unit check: output array length == 4 with exact column order
        RowSchema schema = new RowSchema(
                Arrays.asList("USER_ID", "USER_NAME", "LEGACY_EXTRA_1", "AGE", "LEGACY_EXTRA_2", "STATUS_CD"),
                Arrays.asList(CanonicalType.BIGINT, CanonicalType.STRING, CanonicalType.STRING, CanonicalType.INT, CanonicalType.STRING, CanonicalType.STRING));
        RowData rowData = new RowData(new Object[]{101L, "Alice", "EXT_A1", 28, "EXT_A2", "1"});
        rowData.setSourcePk("101");
        List<ColumnMeta> targetCols = Arrays.asList(
                colMeta("ID", CanonicalType.BIGINT, true),
                colMeta("FULL_NAME", CanonicalType.STRING, false),
                colMeta("AGE", CanonicalType.INT, false),
                colMeta("STATUS_LABEL", CanonicalType.STRING, false));
        Map<String, List<ColumnMeta>> tgtMetaMap = Collections.singletonMap("tgt_user", targetCols);
        TransformEngine.TransformContext tCtx = new TransformEngine.TransformContext(null, Collections.<String, Map<String, String>>emptyMap(), null);
        TransformEngine.PreparedTransformPlan plan = transformEngine.preparePlan(schema, dsl, tgtMetaMap, true);
        TransformEngine.TransformResult tr = transformEngine.transformRow(rowData, schema, dsl, tgtMetaMap, null, tCtx, plan);
        List<TargetRow> emitted = tr.getRowsByTarget().get("tgt_user");
        Assertions.assertNotNull(emitted);
        Assertions.assertEquals(1, emitted.size());
        Object[] vals = emitted.get(0).getValues();
        Assertions.assertEquals(4, vals.length, "TransformEngine must emit strictly 4 effective columns");
        Assertions.assertEquals(101L, vals[0]);
        Assertions.assertEquals("Alice", vals[1]);
        Assertions.assertEquals(28, vals[2]);
        Assertions.assertEquals("ACTIVE", vals[3]);

        // 2. Save job strictly
        MigMappingJob req = new MigMappingJob();
        req.setProjectId(env.srcProj.getId());
        req.setJobCode("JOB_PH_E2E");
        req.setJobName("占位行全链路对齐测试");
        req.setEnabled(1);
        req.setDslJson(objectMapper.writeValueAsString(dsl));
        req.setDependsOnJson("[]");
        MigMappingJob saved = mappingJobService.save(req, "保存全链路占位行测试任务", false, false);

        // 3. Dry-Run WITH Zero-Commit Sandbox Write (proves SQL columns & parameter bindings align 1:1!)
        DryRunExecutor.DryRunResult dryRun = mappingJobService.dryRun(saved.getId(), null, 10, true);
        Assertions.assertTrue(dryRun.getErrors().isEmpty(), "DryRun errors: " + dryRun.getErrors());
        Assertions.assertTrue(dryRun.isSandboxWriteExecuted());
        Assertions.assertEquals(3, dryRun.getSandboxWriteOkCount());
        Assertions.assertEquals(0, dryRun.getSandboxWriteFailCount());
        DryRunExecutor.TargetPreview tp = dryRun.getTargets().get("tgt_user");
        Assertions.assertNotNull(tp);
        Assertions.assertEquals(Arrays.asList("ID", "FULL_NAME", "AGE", "STATUS_LABEL"), tp.getColumns());
        Assertions.assertEquals(3, tp.getPreviewRows().size());
        Map<String, Object> firstPreview = tp.getPreviewRows().get(0);
        Assertions.assertEquals(101L, ((Number) firstPreview.get("ID")).longValue());
        Assertions.assertEquals("Alice", firstPreview.get("FULL_NAME"));
        Assertions.assertEquals(28, ((Number) firstPreview.get("AGE")).intValue());
        Assertions.assertEquals("ACTIVE", firstPreview.get("STATUS_LABEL"));

        // 4. Full End-to-End Migration via BatchOrchestrator + ShardPipelineWorker
        MigExecBatch batch = batchOrchestrator.startBatch(env.srcProj.getId(), null, false);
        Assertions.assertEquals("SUCCESS", batch.getStatus());
        Assertions.assertEquals(3L, batch.getTotalWrite());
        Assertions.assertEquals(0L, batch.getTotalDirty());

        // Verify actual rows persisted in target H2 table directly via JDBC
        Map<Long, String> persistedNames = new HashMap<Long, String>();
        Map<Long, Integer> persistedAges = new HashMap<Long, Integer>();
        Map<Long, String> persistedStatus = new HashMap<Long, String>();
        try (Connection tc = DriverManager.getConnection(env.tgtUrl, "sa", "");
             Statement st = tc.createStatement();
             ResultSet rs = st.executeQuery("SELECT ID, FULL_NAME, AGE, STATUS_LABEL FROM TGT_USER ORDER BY ID")) {
            while (rs.next()) {
                long id = rs.getLong("ID");
                persistedNames.put(id, rs.getString("FULL_NAME"));
                persistedAges.put(id, rs.getInt("AGE"));
                persistedStatus.put(id, rs.getString("STATUS_LABEL"));
            }
        }
        Assertions.assertEquals(3, persistedNames.size());
        Assertions.assertEquals("Alice", persistedNames.get(101L));
        Assertions.assertEquals(Integer.valueOf(28), persistedAges.get(101L));
        Assertions.assertEquals("ACTIVE", persistedStatus.get(101L));
        Assertions.assertEquals("Bob", persistedNames.get(102L));
        Assertions.assertEquals(Integer.valueOf(35), persistedAges.get(102L));
        Assertions.assertEquals("Carol", persistedNames.get(103L));
        Assertions.assertEquals(Integer.valueOf(42), persistedAges.get(103L));

        // 5. Post-Migration VerifyService (L1 COUNT + L2 SUM/MIN_MAX + L3 SAMPLE)
        List<MigVerifyReport> reports = verifyService.runBatchVerify(batch.getId());
        Assertions.assertFalse(reports.isEmpty());
        for (MigVerifyReport rep : reports) {
            Assertions.assertEquals(1, rep.getPassed(),
                    "Verify failed for " + rep.getVerifyType() + "/" + rep.getColumnName() + ": " + rep.getDiffVal());
        }

        // 6. RowXRayService single-row trace (even when row 0 of fieldMappings is blank targetCol)
        RowXRayService.XRayTargetsResult targetsResult = rowXRayService.listTargets(env.srcProj.getId());
        Assertions.assertEquals(1, targetsResult.getTargets().size());
        Assertions.assertEquals(4, targetsResult.getTargets().get(0).getFieldCount());

        RowXRayService.TraceRequest traceReq = new RowXRayService.TraceRequest();
        traceReq.setTargetTable("TGT_USER");
        traceReq.setLookupBy("SOURCE_PK");
        traceReq.setPkValue("102");
        RowXRayService.RowXRayResult traceRes = rowXRayService.trace(env.srcProj.getId(), traceReq);
        Assertions.assertTrue(traceRes.isSourceFound());
        Assertions.assertTrue(traceRes.isTargetFound());
        Assertions.assertEquals("MATCH", traceRes.getOverallStatus());
        Assertions.assertEquals(4, traceRes.getFields().size());
        Assertions.assertEquals(0, traceRes.getSummary().getMismatchCount());
        Assertions.assertEquals(4, traceRes.getSummary().getMatchCount());
    }

    @Test
    void testExcelExportAndImportRoundTripWithPlaceholderRows() throws Exception {
        LiveEnv env = setupEnv("EXCEL");
        MappingJobDsl dsl = buildInterleavedPlaceholderDsl("JOB_PH_XLS", "占位行Excel往返测试");

        // Replace the intentionally invalid EXPR placeholder with a clean DIRECT placeholder for Excel round-trip
        MappingJobDsl.FieldMappingSpec phMid = dsl.getTargets().get(0).getFieldMappings().get(2);
        phMid.setMode("DIRECT");
        phMid.setExpr(null);
        phMid.setSourceCol("t0.LEGACY_EXTRA_2");
        phMid.setReviewStatus("PENDING");
        phMid.setRemark("新表暂缺此列，待评估是否新增字段");

        MigMappingJob req = new MigMappingJob();
        req.setProjectId(env.srcProj.getId());
        req.setJobCode("JOB_PH_XLS");
        req.setJobName("占位行Excel往返测试");
        req.setEnabled(1);
        req.setDslJson(objectMapper.writeValueAsString(dsl));
        req.setDependsOnJson("[]");
        MigMappingJob saved = mappingJobService.save(req, "保存Excel往返测试任务", false, false);

        // 1. Export to Excel
        ExcelMappingService.ExcelBinaryResult exported = excelMappingService.exportJobToExcel(saved.getId());
        Assertions.assertEquals(1, exported.getJobCount());
        Assertions.assertTrue(exported.getBytes().length > 0);

        // 2. Preview import into importProj (must have ZERO blocking ERRORs, only gentle WARNs!)
        MockMultipartFile upload = new MockMultipartFile(
                "file", exported.getFileName(),
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                exported.getBytes());
        ExcelMappingService.ExcelImportPreviewResult preview =
                excelMappingService.previewExcelImport(env.importProj.getId(), upload);
        Assertions.assertEquals(1, preview.getTotalJobs());
        Assertions.assertEquals(1, preview.getWarningJobs(), "Preview issues: " + preview.getJobs().get(0).getIssues());
        Assertions.assertEquals(0, preview.getErrorJobs());
        ExcelMappingService.ExcelPreviewJobItem previewItem = preview.getJobs().get(0);
        Assertions.assertEquals("WARNING", previewItem.getStatus());
        Assertions.assertEquals(4, previewItem.getFieldCount(), "Effective mapped field count should be 4");
        long placeholderWarns = previewItem.getIssues().stream()
                .filter(i -> "WARN".equalsIgnoreCase(i.getSeverity())
                        && i.getMessage() != null && i.getMessage().contains("待评估占位行"))
                .count();
        Assertions.assertEquals(4L, placeholderWarns, "Should emit mild WARN for each placeholder row");

        // 3. Commit import with allowDraftOnError=false (strict mode!)
        ExcelMappingService.ExcelImportCommitReq commitReq = new ExcelMappingService.ExcelImportCommitReq();
        commitReq.setConflictStrategy("RENAME");
        commitReq.setImportDicts(true);
        commitReq.setAllowDraftOnError(false);
        commitReq.setHasReviewStatusCol(preview.getHasReviewStatusCol());
        commitReq.setHasRemarkCol(preview.getHasRemarkCol());
        commitReq.setDicts(preview.getDicts());
        List<ExcelMappingService.ExcelCommitJobItem> commitItems = new ArrayList<ExcelMappingService.ExcelCommitJobItem>();
        for (ExcelMappingService.ExcelPreviewJobItem pj : preview.getJobs()) {
            ExcelMappingService.ExcelCommitJobItem ci = new ExcelMappingService.ExcelCommitJobItem();
            ci.setJobCode(pj.getJobCode());
            ci.setJobName(pj.getJobName());
            ci.setDependsOn(pj.getDependsOn());
            ci.setDsl(pj.getDsl());
            ci.setHasErrors("ERROR".equalsIgnoreCase(pj.getStatus()));
            ci.setHasReviewStatusCol(pj.getHasReviewStatusCol());
            ci.setHasRemarkCol(pj.getHasRemarkCol());
            commitItems.add(ci);
        }
        commitReq.setJobs(commitItems);
        ExcelMappingService.ExcelImportCommitResult commitRes =
                excelMappingService.commitExcelImport(env.importProj.getId(), commitReq);
        Assertions.assertEquals(1, commitRes.getCreatedCount(), "Commit errors: " + commitRes.getErrors());
        Assertions.assertEquals(0, commitRes.getDraftCount());
        Assertions.assertEquals(0, commitRes.getFailedCount());

        // 4. Verify imported DSL preserves placeholder rows, reviewStatus, and remarks completely
        List<MigMappingJob> importedJobs = mappingJobService.listByProject(env.importProj.getId());
        Assertions.assertEquals(1, importedJobs.size());
        MappingJobDsl importedDsl = mappingJobService.parseDsl(importedJobs.get(0).getDslJson());
        List<MappingJobDsl.FieldMappingSpec> importedFms = importedDsl.getTargets().get(0).getFieldMappings();
        Assertions.assertEquals(8, importedFms.size());
        Assertions.assertEquals(4, MappingJobDsl.effectiveFieldMappings(importedDsl.getTargets().get(0)).size());

        MappingJobDsl.FieldMappingSpec importedPh0 = importedFms.get(0);
        Assertions.assertEquals("", importedPh0.getTargetCol());
        Assertions.assertEquals("t0.LEGACY_EXTRA_1", importedPh0.getSourceCol());
        Assertions.assertEquals("PENDING", importedPh0.getReviewStatus());
        Assertions.assertEquals("新表暂缺此列，待评估是否新增字段", importedPh0.getRemark());

        MappingJobDsl.FieldMappingSpec importedPh7 = importedFms.get(7);
        Assertions.assertEquals("", importedPh7.getTargetCol());
        Assertions.assertEquals("t0.STATUS_CD", importedPh7.getSourceCol());
        Assertions.assertEquals("PENDING", importedPh7.getReviewStatus());
        Assertions.assertEquals("末行占位：待确认状态码去向", importedPh7.getRemark());
    }

    @Test
    void testStrictValidationBlocksUnsafeLookupInContextRouteAndPlaceholderRows() {
        // 1) Placeholder row with write SQL in sourceSql(...) MUST be rejected by validateDslStrict
        MappingJobDsl phBad = buildInterleavedPlaceholderDsl("JOB_PH_BAD_LOOKUP", "占位行危险反查测试");
        phBad.getTargets().get(0).getFieldMappings().get(2)
                .setExpr("sourceSql('SELECT 1 -- hi\\n; DELETE FROM SRC_USER')");
        BizException phEx = Assertions.assertThrows(BizException.class, () ->
                MappingJobService.validateDslStrict(phBad, transformEngine, Collections.<String>emptySet(), null));
        Assertions.assertEquals(ErrorCode.DSL_INVALID, phEx.getCode());

        // 2) contextVars with dynamic concatenation in targetRow(...) MUST be rejected
        MappingJobDsl ctxBad = buildInterleavedPlaceholderDsl("JOB_CTX_BAD_LOOKUP", "上下文变量动态拼接测试");
        MappingJobDsl.ContextVarSpec cv = new MappingJobDsl.ContextVarSpec();
        cv.setName("badVar");
        cv.setExpr("targetRow('SELECT * FROM TGT_USER WHERE ID = ' + t0.USER_ID)");
        ctxBad.setContextVars(Collections.singletonList(cv));
        BizException ctxEx = Assertions.assertThrows(BizException.class, () ->
                MappingJobService.validateDslStrict(ctxBad, transformEngine, Collections.<String>emptySet(), null));
        Assertions.assertEquals(ErrorCode.DSL_INVALID, ctxEx.getCode());

        // 3) routeCondition with write SQL in sourceRow(...) MUST be rejected
        MappingJobDsl routeBad = buildInterleavedPlaceholderDsl("JOB_RC_BAD_LOOKUP", "路由条件危险反查测试");
        routeBad.getTargets().get(0).setRouteCondition("sourceSql('DROP TABLE SRC_USER') != nil");
        BizException rcEx = Assertions.assertThrows(BizException.class, () ->
                MappingJobService.validateDslStrict(routeBad, transformEngine, Collections.<String>emptySet(), null));
        Assertions.assertEquals(ErrorCode.DSL_INVALID, rcEx.getCode());
    }

    @Test
    void testCloneJobPreservesPlaceholderReviewMetadata() throws Exception {
        LiveEnv env = setupEnv("CLONE");
        MappingJobDsl dsl = buildInterleavedPlaceholderDsl("JOB_PH_CLONE_SRC", "克隆保留占位行备注源任务");
        // Set review metadata on a normal mapped column too
        MappingJobDsl.FieldMappingSpec normalName = dsl.getTargets().get(0).getFieldMappings().get(3);
        normalName.setReviewStatus("PENDING");
        normalName.setRemark("普通有效列备注-克隆不勾选保留时应清空");

        MigMappingJob req = new MigMappingJob();
        req.setProjectId(env.srcProj.getId());
        req.setJobCode("JOB_PH_CLONE_SRC");
        req.setJobName("克隆保留占位行备注源任务");
        req.setEnabled(1);
        req.setDslJson(objectMapper.writeValueAsString(dsl));
        req.setDependsOnJson("[]");
        MigMappingJob saved = mappingJobService.save(req, "初始化克隆源任务", false, false);

        MappingJobService.CloneJobReq cloneReq = new MappingJobService.CloneJobReq();
        cloneReq.setJobCode("JOB_PH_CLONE_DST");
        cloneReq.setJobName("克隆目标任务");
        cloneReq.setPreserveFieldReviews(Boolean.FALSE);
        MigMappingJob cloned = mappingJobService.cloneJob(saved.getId(), cloneReq);

        MappingJobDsl clonedDsl = mappingJobService.parseDsl(cloned.getDslJson());
        List<MappingJobDsl.FieldMappingSpec> clonedFms = clonedDsl.getTargets().get(0).getFieldMappings();
        Assertions.assertEquals(8, clonedFms.size());

        // Normal effective column had its review status & remark cleared
        Assertions.assertNull(clonedFms.get(3).getReviewStatus());
        Assertions.assertNull(clonedFms.get(3).getRemark());
        Assertions.assertNull(clonedFms.get(3).getRemarkUpdatedAt());

        // Placeholder rows RETAINED their reviewStatus & remark
        Assertions.assertEquals("PENDING", clonedFms.get(0).getReviewStatus());
        Assertions.assertEquals("新表暂缺此列，待评估是否新增字段", clonedFms.get(0).getRemark());
        Assertions.assertEquals("空白目标列占位说明", clonedFms.get(4).getRemark());
        Assertions.assertEquals("PENDING", clonedFms.get(7).getReviewStatus());
        Assertions.assertEquals("末行占位：待确认状态码去向", clonedFms.get(7).getRemark());
    }

    @Test
    @SuppressWarnings("unchecked")
    void testLintDslFlagsZeroValidColumnsAndUnsafeLookupSql() throws Exception {
        LiveEnv env = setupEnv("LINT");

        // 1) Target table with ONLY placeholder rows -> lintDsl must emit ERROR diagnostic for 0 valid columns
        MappingJobDsl allBlankDsl = buildInterleavedPlaceholderDsl("JOB_LINT_ZERO", "零有效列体检测试");
        MappingJobDsl.TargetTableSpec tgt0 = allBlankDsl.getTargets().get(0);
        tgt0.setFieldMappings(new ArrayList<MappingJobDsl.FieldMappingSpec>(
                Arrays.asList(tgt0.getFieldMappings().get(0), tgt0.getFieldMappings().get(4))));

        Map<String, Object> zeroReport = mcpSemanticAnalyzer.lintDsl(env.srcProj, allBlankDsl);
        List<String> zeroWarns = (List<String>) zeroReport.get("warnings");
        Assertions.assertNotNull(zeroWarns);
        Assertions.assertTrue(zeroWarns.stream().anyMatch(w ->
                        w.contains("TARGET_NO_VALID_MAPPINGS") && w.contains("缺失") && w.contains("TGT_USER")),
                "Expected TARGET_NO_VALID_MAPPINGS error in lintDsl warnings, got: " + zeroWarns);

        // 2) EXPR containing write SQL / escape bypass in sourceSql -> lintDsl must emit ERROR diagnostic ("语法错误")
        MappingJobDsl badLookupDsl = buildInterleavedPlaceholderDsl("JOB_LINT_LOOKUP", "反查安全体检测试");
        MappingJobDsl.FieldMappingSpec badExprCol = badLookupDsl.getTargets().get(0).getFieldMappings().get(6);
        badExprCol.setMode("EXPR");
        badExprCol.setConstVal(null);
        badExprCol.setExpr("sourceSql('SELECT 1 -- hi\\n; DELETE FROM SRC_USER')");

        Map<String, Object> lookupReport = mcpSemanticAnalyzer.lintDsl(env.srcProj, badLookupDsl);
        List<String> lookupWarns = (List<String>) lookupReport.get("warnings");
        Assertions.assertNotNull(lookupWarns);
        Assertions.assertTrue(lookupWarns.stream().anyMatch(w ->
                        w.contains("TGT_USER.STATUS_LABEL") && w.contains("语法错误")),
                "Expected lookup SQL security ERROR in lintDsl warnings, got: " + lookupWarns);
    }

    @Test
    @SuppressWarnings("unchecked")
    void testMcpUpsertFieldMappingsDetailAndSnapshotDiffWithPlaceholders() throws Exception {
        LiveEnv env = setupEnv("MCP_PH");

        // Build a clean v1 job with 4 effective columns and 0 placeholder rows (preCleanMode=NONE)
        MappingJobDsl v1Dsl = buildInterleavedPlaceholderDsl("JOB_MCP_PH", "MCP占位行全功能测试");
        MappingJobDsl.TargetTableSpec tgt = v1Dsl.getTargets().get(0);
        tgt.getWriteStrategy().setPreCleanMode("NONE");
        tgt.setFieldMappings(new ArrayList<MappingJobDsl.FieldMappingSpec>(MappingJobDsl.effectiveFieldMappings(tgt)));

        MigMappingJob req = new MigMappingJob();
        req.setProjectId(env.srcProj.getId());
        req.setJobCode("JOB_MCP_PH");
        req.setJobName("MCP占位行全功能测试");
        req.setEnabled(1);
        req.setDslJson(objectMapper.writeValueAsString(v1Dsl));
        req.setDependsOnJson("[]");
        MigMappingJob savedV1 = mappingJobService.save(req, "v1无占位行", false, false);
        Assertions.assertEquals(Integer.valueOf(1), savedV1.getVersion());

        // 1) [P1-4b] MCP upsertFieldMappings appends a blank-targetCol placeholder row (default reviewStatus="PENDING")
        Map<String, Object> phEntry = new HashMap<String, Object>();
        phEntry.put("targetCol", "");
        phEntry.put("mode", "DIRECT");
        phEntry.put("sourceCol", "t0.LEGACY_EXTRA_1");
        phEntry.put("remark", "MCP追加待评估占位行");

        Map<String, Object> patch = new HashMap<String, Object>();
        patch.put("upsertFieldMappings", Collections.singletonList(phEntry));

        Map<String, Object> updateArgs = new HashMap<String, Object>();
        updateArgs.put("jobId", String.valueOf(savedV1.getId()));
        updateArgs.put("patch", patch);
        updateArgs.put("changeNote", "v2追加占位行");

        Map<String, Object> updateRes = mcpToolService.executeTool(
                "mig_update_mapping_job", updateArgs, "TEST", "127.0.0.1", "full");
        Assertions.assertEquals(Boolean.TRUE, updateRes.get("ok"), "Update failed: " + updateRes);
        Map<String, Object> updateData = (Map<String, Object>) updateRes.get("data");
        Assertions.assertEquals(Integer.valueOf(2), updateData.get("version"));
        List<Map<String, Object>> updateTargets = (List<Map<String, Object>>) updateData.get("targets");
        Assertions.assertEquals(Integer.valueOf(4), updateTargets.get(0).get("fieldCount"));
        Assertions.assertEquals(Integer.valueOf(1), updateTargets.get(0).get("placeholderFieldCount"));

        MappingJobDsl v2Dsl = mappingJobService.parseDsl(mappingJobService.getById(savedV1.getId()).getDslJson());
        List<MappingJobDsl.FieldMappingSpec> v2Fms = v2Dsl.getTargets().get(0).getFieldMappings();
        Assertions.assertEquals(5, v2Fms.size());
        MappingJobDsl.FieldMappingSpec appendedPh = v2Fms.get(4);
        Assertions.assertEquals("", appendedPh.getTargetCol());
        Assertions.assertEquals("DIRECT", appendedPh.getMode());
        Assertions.assertEquals("t0.LEGACY_EXTRA_1", appendedPh.getSourceCol());
        Assertions.assertEquals("PENDING", appendedPh.getReviewStatus());
        Assertions.assertEquals("MCP追加待评估占位行", appendedPh.getRemark());

        // 2) [P2-BE-6] MCP detail with compactFields=true & nonDirectOnly=true keeps DIRECT placeholder row and outputs remark/reviewStatus
        Map<String, Object> detailArgs = new HashMap<String, Object>();
        detailArgs.put("action", "detail");
        detailArgs.put("jobId", String.valueOf(savedV1.getId()));
        detailArgs.put("compactFields", Boolean.TRUE);
        detailArgs.put("nonDirectOnly", Boolean.TRUE);
        Map<String, Object> detailRes = mcpToolService.executeTool(
                "mig_query_jobs", detailArgs, "TEST", "127.0.0.1", "full");
        Assertions.assertEquals(Boolean.TRUE, detailRes.get("ok"), "Detail failed: " + detailRes);
        Map<String, Object> detailData = (Map<String, Object>) detailRes.get("data");
        Map<String, Object> compactDsl = (Map<String, Object>) detailData.get("dsl");
        List<Map<String, Object>> detailTargets = (List<Map<String, Object>>) compactDsl.get("targets");
        Assertions.assertEquals(Integer.valueOf(4), detailTargets.get(0).get("fieldCount"));
        Assertions.assertEquals(Integer.valueOf(1), detailTargets.get(0).get("placeholderFieldCount"));
        List<Map<String, Object>> detailFms = (List<Map<String, Object>>) detailTargets.get(0).get("fieldMappings");
        Map<String, Object> returnedPh = null;
        for (Map<String, Object> fm : detailFms) {
            if ("".equals(fm.get("targetCol"))) {
                returnedPh = fm;
                break;
            }
        }
        Assertions.assertNotNull(returnedPh, "DIRECT placeholder row must NOT be hidden by nonDirectOnly=true; got=" + detailFms);
        Assertions.assertEquals("PENDING", returnedPh.get("reviewStatus"));
        Assertions.assertEquals("MCP追加待评估占位行", returnedPh.get("remark"));

        // 3) [P1-4a] MCP snapshotDiff detects ADD, MODIFY, and REMOVE of placeholder rows (never false identical=true)
        Map<String, Object> diff12Args = new HashMap<String, Object>();
        diff12Args.put("action", "snapshotDiff");
        diff12Args.put("jobId", String.valueOf(savedV1.getId()));
        diff12Args.put("fromVersion", Integer.valueOf(1));
        diff12Args.put("toVersion", Integer.valueOf(2));
        Map<String, Object> diff12Res = mcpToolService.executeTool(
                "mig_query_jobs", diff12Args, "TEST", "127.0.0.1", "full");
        Assertions.assertEquals(Boolean.TRUE, diff12Res.get("ok"));
        Map<String, Object> diff12 = (Map<String, Object>) ((Map<String, Object>) diff12Res.get("data")).get("diff");
        Assertions.assertEquals(Boolean.FALSE, diff12.get("identical"), "Adding a placeholder row must NOT be identical");
        List<Map<String, Object>> tc12 = (List<Map<String, Object>>) diff12.get("targetsChanged");
        Assertions.assertNotNull(tc12);
        List<Map<String, Object>> added12 = (List<Map<String, Object>>) tc12.get(0).get("addedFields");
        Assertions.assertNotNull(added12);
        Assertions.assertEquals(1, added12.size());
        Assertions.assertEquals("MCP追加待评估占位行", added12.get(0).get("remark"));
        Assertions.assertEquals("PENDING", added12.get(0).get("reviewStatus"));

        // Modify placeholder remark -> v3
        v2Dsl.getTargets().get(0).getFieldMappings().get(4).setRemark("MCP占位行备注已更新v3");
        MigMappingJob reqV3 = new MigMappingJob();
        reqV3.setId(savedV1.getId());
        reqV3.setProjectId(env.srcProj.getId());
        reqV3.setJobCode("JOB_MCP_PH");
        reqV3.setJobName("MCP占位行全功能测试");
        reqV3.setEnabled(1);
        reqV3.setDslJson(objectMapper.writeValueAsString(v2Dsl));
        reqV3.setDependsOnJson("[]");
        mappingJobService.save(reqV3, "v3修改占位行备注", false, false);

        Map<String, Object> diff23Args = new HashMap<String, Object>();
        diff23Args.put("action", "snapshotDiff");
        diff23Args.put("jobId", String.valueOf(savedV1.getId()));
        diff23Args.put("fromVersion", Integer.valueOf(2));
        diff23Args.put("toVersion", Integer.valueOf(3));
        Map<String, Object> diff23Res = mcpToolService.executeTool(
                "mig_query_jobs", diff23Args, "TEST", "127.0.0.1", "full");
        Assertions.assertEquals(Boolean.TRUE, diff23Res.get("ok"));
        Map<String, Object> diff23 = (Map<String, Object>) ((Map<String, Object>) diff23Res.get("data")).get("diff");
        Assertions.assertEquals(Boolean.FALSE, diff23.get("identical"), "Modifying placeholder remark must NOT be identical");
        List<Map<String, Object>> tc23 = (List<Map<String, Object>>) diff23.get("targetsChanged");
        List<Map<String, Object>> mod23 = (List<Map<String, Object>>) tc23.get(0).get("modifiedFields");
        Assertions.assertNotNull(mod23);
        Assertions.assertEquals(1, mod23.size());
        Assertions.assertEquals(Boolean.TRUE, mod23.get(0).get("placeholder"));

        // Remove placeholder row -> v4
        v2Dsl.getTargets().get(0).getFieldMappings().remove(4);
        MigMappingJob reqV4 = new MigMappingJob();
        reqV4.setId(savedV1.getId());
        reqV4.setProjectId(env.srcProj.getId());
        reqV4.setJobCode("JOB_MCP_PH");
        reqV4.setJobName("MCP占位行全功能测试");
        reqV4.setEnabled(1);
        reqV4.setDslJson(objectMapper.writeValueAsString(v2Dsl));
        reqV4.setDependsOnJson("[]");
        mappingJobService.save(reqV4, "v4删除占位行", false, false);

        Map<String, Object> diff34Args = new HashMap<String, Object>();
        diff34Args.put("action", "snapshotDiff");
        diff34Args.put("jobId", String.valueOf(savedV1.getId()));
        diff34Args.put("fromVersion", Integer.valueOf(3));
        diff34Args.put("toVersion", Integer.valueOf(4));
        Map<String, Object> diff34Res = mcpToolService.executeTool(
                "mig_query_jobs", diff34Args, "TEST", "127.0.0.1", "full");
        Assertions.assertEquals(Boolean.TRUE, diff34Res.get("ok"));
        Map<String, Object> diff34 = (Map<String, Object>) ((Map<String, Object>) diff34Res.get("data")).get("diff");
        Assertions.assertEquals(Boolean.FALSE, diff34.get("identical"), "Removing placeholder row must NOT be identical");
        List<Map<String, Object>> tc34 = (List<Map<String, Object>>) diff34.get("targetsChanged");
        List<Map<String, Object>> rem34 = (List<Map<String, Object>>) tc34.get(0).get("removedFields");
        Assertions.assertNotNull(rem34);
        Assertions.assertEquals(1, rem34.size());
        Assertions.assertEquals("MCP占位行备注已更新v3", rem34.get(0).get("remark"));
    }

    @Test
    void testCreateAndForceSaveAlsoBlockUnsafeLookupSql() throws Exception {
        LiveEnv env = setupEnv("CREATE_FORCE_LOOKUP_GUARD");
        MappingJobDsl badDsl = buildInterleavedPlaceholderDsl("JOB_CREATE_BAD_LOOKUP", "新建恶意反查拦截测试");
        badDsl.getTargets().get(0).getFieldMappings().get(1).setMode("EXPR");
        badDsl.getTargets().get(0).getFieldMappings().get(1).setExpr("sourceSql('SELECT 1 -- hi\\n; DELETE FROM SRC_USER')");

        // 1. POST /api/jobs (id == null) must block unsafe lookup SQL
        MigMappingJob createReq = new MigMappingJob();
        createReq.setProjectId(env.srcProj.getId());
        createReq.setJobCode("JOB_CREATE_BAD_LOOKUP");
        createReq.setJobName("新建恶意反查拦截测试");
        createReq.setEnabled(1);
        createReq.setDslJson(objectMapper.writeValueAsString(badDsl));
        createReq.setDependsOnJson("[]");
        BizException createEx = Assertions.assertThrows(BizException.class,
                () -> mappingJobService.save(createReq, "create", false, false));
        Assertions.assertTrue(createEx.getMessage().contains("安全校验未通过") || createEx.getMessage().contains("read-only"),
                "Create path must block unsafe sourceSql: " + createEx.getMessage());

        // 2. forceSave=true must also block unsafe lookup SQL
        BizException forceEx = Assertions.assertThrows(BizException.class,
                () -> mappingJobService.save(createReq, "forceSave", false, true));
        Assertions.assertTrue(forceEx.getMessage().contains("安全校验未通过") || forceEx.getMessage().contains("read-only"),
                "forceSave path must block unsafe sourceSql: " + forceEx.getMessage());
    }

    private static ColumnMeta colMeta(String name, CanonicalType type, boolean pk) {
        ColumnMeta cm = new ColumnMeta();
        cm.setName(name);
        cm.setCanonicalType(type);
        cm.setPrimaryKey(pk);
        cm.setNullable(!pk && !"FULL_NAME".equals(name));
        return cm;
    }
}
