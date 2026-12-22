package com.company.migrator.service;

import com.company.migrator.common.BizException;
import com.company.migrator.common.ErrorCode;
import com.company.migrator.common.Result;
import com.company.migrator.controller.MappingJobController;
import com.company.migrator.dto.MappingJobSummaryDto;
import com.company.migrator.dto.dsl.MappingJobDsl;
import com.company.migrator.entity.MigDatasource;
import com.company.migrator.entity.MigDictItem;
import com.company.migrator.entity.MigMappingJob;
import com.company.migrator.entity.MigMappingSnapshot;
import com.company.migrator.entity.MigProject;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayInputStream;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest
public class FieldReviewFeatureTest {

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

    @Autowired
    private MappingJobController mappingJobController;

    @Autowired
    private ExcelMappingService excelMappingService;

    @Autowired
    private DictService dictService;

    @Autowired
    private ObjectMapper objectMapper;

    private static class TestEnv {
        MigProject proj1;
        MigProject proj2;
    }

    private TestEnv setupEnv(String tag) throws Exception {
        String srcUrl = "jdbc:h2:mem:fr_src_" + tag + "_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1;DATABASE_TO_UPPER=TRUE";
        String tgtUrl = "jdbc:h2:mem:fr_tgt_" + tag + "_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1;DATABASE_TO_UPPER=TRUE";

        try (Connection sc = DriverManager.getConnection(srcUrl, "sa", "");
             Statement st = sc.createStatement()) {
            st.execute("CREATE TABLE SRC_USER (USER_ID BIGINT PRIMARY KEY, USER_NAME VARCHAR(100), STATUS_CD VARCHAR(10), NOTE VARCHAR(200))");
        }
        try (Connection tc = DriverManager.getConnection(tgtUrl, "sa", "");
             Statement st = tc.createStatement()) {
            st.execute("CREATE TABLE TGT_USER (ID BIGINT PRIMARY KEY, FULL_NAME VARCHAR(100), STATUS VARCHAR(32), SRC_SYS VARCHAR(32), MEMO VARCHAR(200))");
            st.execute("CREATE TABLE TGT_USER_EXT (USER_ID BIGINT PRIMARY KEY, EXT_TAG VARCHAR(64))");
        }

        DatasourceService.DatasourceUpsertReq srcReq = new DatasourceService.DatasourceUpsertReq();
        srcReq.setName("FR_SRC_" + tag + "_" + System.nanoTime());
        srcReq.setRole("SOURCE");
        srcReq.setDbType("H2");
        srcReq.setJdbcUrl(srcUrl);
        srcReq.setUsername("sa");
        srcReq.setPassword("");
        srcReq.setDefaultSchema("PUBLIC");
        MigDatasource srcDs = datasourceService.create(srcReq);

        DatasourceService.DatasourceUpsertReq tgtReq = new DatasourceService.DatasourceUpsertReq();
        tgtReq.setName("FR_TGT_" + tag + "_" + System.nanoTime());
        tgtReq.setRole("TARGET");
        tgtReq.setDbType("H2");
        tgtReq.setJdbcUrl(tgtUrl);
        tgtReq.setUsername("sa");
        tgtReq.setPassword("");
        tgtReq.setDefaultSchema("PUBLIC");
        MigDatasource tgtDs = datasourceService.create(tgtReq);

        MigProject p1 = new MigProject();
        p1.setProjectCode("FR_P1_" + tag + "_" + System.nanoTime());
        p1.setName("审阅测试源项目_" + tag + "_" + System.nanoTime());
        p1.setSourceDsId(srcDs.getId());
        p1.setSourceSchema("PUBLIC");
        p1.setTargetDsId(tgtDs.getId());
        p1.setTargetSchema("PUBLIC");
        p1 = projectService.create(p1);

        MigProject p2 = new MigProject();
        p2.setProjectCode("FR_P2_" + tag + "_" + System.nanoTime());
        p2.setName("审阅测试目标项目_" + tag + "_" + System.nanoTime());
        p2.setSourceDsId(srcDs.getId());
        p2.setSourceSchema("PUBLIC");
        p2.setTargetDsId(tgtDs.getId());
        p2.setTargetSchema("PUBLIC");
        p2 = projectService.create(p2);

        DictService.DictGroupVo dict = new DictService.DictGroupVo();
        dict.setProjectId(p1.getId());
        dict.setDictCode("USER_STATUS");
        dict.setDictName("用户状态字典_" + System.nanoTime());
        MigDictItem item = new MigDictItem();
        item.setSourceVal("1");
        item.setTargetVal("ACTIVE");
        dict.setItems(Collections.singletonList(item));
        dictService.saveGroup(dict);

        TestEnv env = new TestEnv();
        env.proj1 = p1;
        env.proj2 = p2;
        return env;
    }

    @Test
    void testDslBackwardCompatibilityAndSummaryCounts() throws Exception {
        // 1. Legacy JSON without reviewStatus/remark/remarkUpdatedAt must deserialize cleanly
        String legacyJson = "{"
                + "\"jobCode\":\"LEGACY_1\","
                + "\"jobName\":\"老版本任务\","
                + "\"source\":{\"mode\":\"SINGLE\",\"baseTable\":{\"alias\":\"t0\",\"schema\":\"PUBLIC\",\"table\":\"SRC_USER\"}},"
                + "\"targets\":[{\"targetId\":\"tgt_1\",\"schema\":\"PUBLIC\",\"table\":\"TGT_USER\","
                + "\"fieldMappings\":[{\"targetCol\":\"ID\",\"mode\":\"DIRECT\",\"sourceCol\":\"t0.USER_ID\"}]}]"
                + "}";
        MappingJobDsl legacyDsl = objectMapper.readValue(legacyJson, MappingJobDsl.class);
        MappingJobDsl.FieldMappingSpec legacyFm = legacyDsl.getTargets().get(0).getFieldMappings().get(0);
        Assertions.assertNull(legacyFm.getReviewStatus());
        Assertions.assertNull(legacyFm.getRemark());
        Assertions.assertNull(legacyFm.getRemarkUpdatedAt());
        Assertions.assertEquals("CONFIRMED", MappingJobService.normalizeFieldReviewStatus(legacyFm.getReviewStatus()));

        MappingJobSummaryDto legacyDto = new MappingJobSummaryDto();
        mappingJobService.populateDslSummaryFields(legacyDto, legacyDsl);
        Assertions.assertEquals(Integer.valueOf(0), legacyDto.getPendingReviewFieldCount());
        Assertions.assertEquals(Integer.valueOf(0), legacyDto.getRemarkedFieldCount());

        // 2. New DSL with mixed statuses across multiple targets
        MappingJobDsl dsl = buildSampleDsl();
        String json = objectMapper.writeValueAsString(dsl);
        MappingJobDsl roundTripped = objectMapper.readValue(json, MappingJobDsl.class);
        Assertions.assertEquals("PENDING", roundTripped.getTargets().get(0).getFieldMappings().get(1).getReviewStatus());
        Assertions.assertEquals("需业务确认是否拼接姓氏", roundTripped.getTargets().get(0).getFieldMappings().get(1).getRemark());
        Assertions.assertEquals("AI_DRAFT", roundTripped.getTargets().get(0).getFieldMappings().get(2).getReviewStatus());

        MappingJobSummaryDto dto = new MappingJobSummaryDto();
        mappingJobService.populateDslSummaryFields(dto, roundTripped);
        // Target 0: ID (null, no remark), FULL_NAME (PENDING + remark), STATUS (AI_DRAFT + remark),
        //           SRC_SYS (CONFIRMED + remark), MEMO (PENDING, blank remark)
        // Target 1: USER_ID (CONFIRMED, no remark), EXT_TAG (AI_DRAFT, no remark)
        // Pending/AI_DRAFT = 4 (FULL_NAME, STATUS, MEMO, EXT_TAG), Remarked = 3 (FULL_NAME, STATUS, SRC_SYS)
        Assertions.assertEquals(Integer.valueOf(7), dto.getMappedFieldCount());
        Assertions.assertEquals(Integer.valueOf(4), dto.getPendingReviewFieldCount());
        Assertions.assertEquals(Integer.valueOf(3), dto.getRemarkedFieldCount());
    }

    @Test
    void testProjectFieldReviewsAggregationResolveAndExcelExport() throws Exception {
        TestEnv env = setupEnv("AGG");

        MigMappingJob job1 = saveJob(env.proj1.getId(), "JOB_USER_MAIN", "用户主表迁移", buildSampleDsl());

        // Second job with 1 confirmed+remarked field only
        MappingJobDsl dsl2 = new MappingJobDsl();
        dsl2.getSource().setMode("SINGLE");
        MappingJobDsl.TableRef b2 = new MappingJobDsl.TableRef();
        b2.setAlias("t0");
        b2.setSchema("PUBLIC");
        b2.setTable("SRC_USER");
        dsl2.getSource().setBaseTable(b2);
        MappingJobDsl.TargetTableSpec t2 = new MappingJobDsl.TargetTableSpec();
        t2.setTargetId("tgt_1");
        t2.setSchema("PUBLIC");
        t2.setTable("TGT_USER");
        MappingJobDsl.FieldMappingSpec fmFormulaRemark = new MappingJobDsl.FieldMappingSpec();
        fmFormulaRemark.setTargetCol("MEMO");
        fmFormulaRemark.setMode("EXPR");
        fmFormulaRemark.setExpr("trim(t0.NOTE)");
        fmFormulaRemark.setReviewStatus("CONFIRMED");
        fmFormulaRemark.setRemark("=SUM(A1:A2) 历史口径已核对");
        fmFormulaRemark.setRemarkUpdatedAt("2026-12-22T09:00:00+08:00");
        t2.getFieldMappings().add(fmFormulaRemark);
        dsl2.setTargets(Collections.singletonList(t2));
        MigMappingJob job2 = saveJob(env.proj1.getId(), "JOB_USER_MEMO", "用户备注补充", dsl2);

        // Verify summary DTO counts from listSummaryByProject (via parsedProjectDslCache)
        List<MigMappingJob> summaries = mappingJobService.listSummaryByProject(env.proj1.getId());
        Assertions.assertEquals(2, summaries.size());
        MappingJobSummaryDto s1 = (MappingJobSummaryDto) summaries.get(0);
        MappingJobSummaryDto s2 = (MappingJobSummaryDto) summaries.get(1);
        Assertions.assertEquals(Integer.valueOf(4), s1.getPendingReviewFieldCount());
        Assertions.assertEquals(Integer.valueOf(3), s1.getRemarkedFieldCount());
        Assertions.assertEquals(Integer.valueOf(0), s2.getPendingReviewFieldCount());
        Assertions.assertEquals(Integer.valueOf(1), s2.getRemarkedFieldCount());

        // 1. scope=all -> 5 items from job1 + 1 item from job2 = 6 items across 2 jobs
        MappingJobService.ProjectFieldReviewResponse allResp =
                mappingJobService.listProjectFieldReviews(env.proj1.getId(), "all");
        Assertions.assertEquals(2, allResp.getTotalPendingCount());
        Assertions.assertEquals(2, allResp.getTotalAiDraftCount());
        Assertions.assertEquals(4, allResp.getTotalRemarkedCount());
        Assertions.assertEquals(2, allResp.getTotalJobCount());
        Assertions.assertEquals(6, allResp.getItems().size());
        // Check job ordering (job1 before job2) and sourceSummary formats
        Assertions.assertEquals(job1.getId(), allResp.getItems().get(0).getJobId());
        Assertions.assertEquals("t0.USER_NAME", allResp.getItems().get(0).getSourceSummary());
        Assertions.assertEquals("t0.STATUS_CD -> 字典:USER_STATUS", allResp.getItems().get(1).getSourceSummary());
        Assertions.assertEquals("常量:LEGACY", allResp.getItems().get(2).getSourceSummary());
        Assertions.assertEquals("trim(t0.NOTE)", allResp.getItems().get(5).getSourceSummary());

        // 2. scope=pending -> only PENDING (2 items from job1: FULL_NAME, MEMO)
        MappingJobService.ProjectFieldReviewResponse pendingResp =
                mappingJobService.listProjectFieldReviews(env.proj1.getId(), "pending");
        Assertions.assertEquals(2, pendingResp.getItems().size());
        Assertions.assertEquals(1, pendingResp.getTotalJobCount());
        Assertions.assertEquals(2, pendingResp.getTotalPendingCount());
        Assertions.assertEquals(2, pendingResp.getTotalAiDraftCount());
        for (MappingJobService.ProjectFieldReviewItem item : pendingResp.getItems()) {
            Assertions.assertEquals("PENDING", item.getReviewStatus());
        }

        // 2b. scope=ai_draft -> only AI_DRAFT (2 items from job1: STATUS, EXT_TAG)
        MappingJobService.ProjectFieldReviewResponse aiDraftResp =
                mappingJobService.listProjectFieldReviews(env.proj1.getId(), "ai_draft");
        Assertions.assertEquals(2, aiDraftResp.getItems().size());
        for (MappingJobService.ProjectFieldReviewItem item : aiDraftResp.getItems()) {
            Assertions.assertEquals("AI_DRAFT", item.getReviewStatus());
        }

        // 3. scope=remarked -> only non-blank remark (4 items across 2 jobs)
        MappingJobService.ProjectFieldReviewResponse remarkedResp =
                mappingJobService.listProjectFieldReviews(env.proj1.getId(), "remarked");
        Assertions.assertEquals(4, remarkedResp.getItems().size());
        Assertions.assertEquals(2, remarkedResp.getTotalJobCount());

        // 4. Resolve in-place on job1:
        //    - FULL_NAME (targetIdx=0): mark CONFIRMED with keepExistingRemark=true -> remark preserved!
        //    - EXT_TAG (by targetTable="tgt_user_ext", no targetIdx): mark CONFIRMED with new remark (>500 chars -> capped at 500)
        //    - MEMO (targetIdx=0): already PENDING + null remark (blank remark normalized on save) -> idempotent no-op!
        StringBuilder longRemark = new StringBuilder();
        for (int i = 0; i < 520; i++) {
            longRemark.append('注');
        }
        MappingJobService.FieldReviewResolveItemReq r1 = new MappingJobService.FieldReviewResolveItemReq();
        r1.setTargetIdx(0);
        r1.setTargetTable("TGT_USER");
        r1.setTargetCol("full_name");
        r1.setReviewStatus("CONFIRMED");
        r1.setRemark("SHOULD_BE_IGNORED");
        r1.setKeepExistingRemark(Boolean.TRUE);

        MappingJobService.FieldReviewResolveItemReq r2 = new MappingJobService.FieldReviewResolveItemReq();
        r2.setTargetTable("tgt_user_ext");
        r2.setTargetCol("EXT_TAG");
        r2.setReviewStatus("CONFIRMED");
        r2.setRemark(longRemark.toString());
        r2.setKeepExistingRemark(Boolean.FALSE);

        MappingJobService.FieldReviewResolveItemReq r3 = new MappingJobService.FieldReviewResolveItemReq();
        r3.setTargetIdx(0);
        r3.setTargetCol("MEMO");
        r3.setReviewStatus("PENDING");
        r3.setRemark("   ");
        r3.setKeepExistingRemark(Boolean.FALSE);

        int oldVersion = job1.getVersion();
        MappingJobService.FieldReviewResolveResult resolveRes =
                mappingJobService.resolveJobFieldReviews(job1.getId(), Arrays.asList(r1, r2, r3));
        Assertions.assertEquals(job1.getId(), resolveRes.getJobId());
        // r3 made no actual change (already PENDING + null remark after save normalization), so updatedCount == 2
        Assertions.assertEquals(2, resolveRes.getUpdatedCount());
        Assertions.assertEquals(2, resolveRes.getPendingReviewFieldCount()); // STATUS(AI_DRAFT) + MEMO(PENDING)
        Assertions.assertEquals(4, resolveRes.getRemarkedFieldCount()); // FULL_NAME + STATUS + SRC_SYS + EXT_TAG
        Assertions.assertEquals(oldVersion + 1, resolveRes.getVersion());

        // Verify persisted DSL & snapshot trail
        MigMappingJob reloadedJob1 = mappingJobService.getById(job1.getId());
        MappingJobDsl reloadedDsl = mappingJobService.parseDsl(reloadedJob1.getDslJson());
        MappingJobDsl.FieldMappingSpec fmFullName = reloadedDsl.getTargets().get(0).getFieldMappings().get(1);
        Assertions.assertEquals("CONFIRMED", fmFullName.getReviewStatus());
        Assertions.assertEquals("需业务确认是否拼接姓氏", fmFullName.getRemark());
        Assertions.assertNotNull(fmFullName.getRemarkUpdatedAt());

        MappingJobDsl.FieldMappingSpec fmExtTag = reloadedDsl.getTargets().get(1).getFieldMappings().get(1);
        Assertions.assertEquals("CONFIRMED", fmExtTag.getReviewStatus());
        Assertions.assertNotNull(fmExtTag.getRemark());
        Assertions.assertEquals(500, fmExtTag.getRemark().length());

        MappingJobDsl.FieldMappingSpec fmMemo = reloadedDsl.getTargets().get(0).getFieldMappings().get(4);
        Assertions.assertEquals("PENDING", fmMemo.getReviewStatus());
        Assertions.assertNull(fmMemo.getRemark());

        List<MigMappingSnapshot> snaps = mappingJobService.listSnapshots(job1.getId());
        Assertions.assertTrue(snaps.size() >= 2);
        Assertions.assertEquals(oldVersion + 1, snaps.get(0).getVersion().intValue());
        Assertions.assertTrue(snaps.get(0).getChangeNote().contains("字段审阅更新"));
        Assertions.assertTrue(snaps.get(0).getChangeNote().contains("2"));

        // Verify cache invalidation: listSummaryByProject immediately reflects updated counts
        List<MigMappingJob> updatedSummaries = mappingJobService.listSummaryByProject(env.proj1.getId());
        MappingJobSummaryDto s1After = (MappingJobSummaryDto) updatedSummaries.get(0);
        Assertions.assertEquals(Integer.valueOf(2), s1After.getPendingReviewFieldCount());
        Assertions.assertEquals(Integer.valueOf(4), s1After.getRemarkedFieldCount());

        // Verify invalid reviewStatus rejected
        MappingJobService.FieldReviewResolveItemReq badReq = new MappingJobService.FieldReviewResolveItemReq();
        badReq.setTargetIdx(0);
        badReq.setTargetCol("ID");
        badReq.setReviewStatus("INVALID_STATUS");
        Assertions.assertThrows(BizException.class,
                () -> mappingJobService.resolveJobFieldReviews(job1.getId(), Collections.singletonList(badReq)));

        // 5. Export review checklist .xlsx via controller (all / pending / ai_draft / jobId / keyword)
        ResponseEntity<byte[]> respAll = mappingJobController.exportProjectFieldReviews(env.proj1.getId(), "all", null, null);
        Assertions.assertEquals(200, respAll.getStatusCodeValue());
        Assertions.assertNotNull(respAll.getBody());
        Assertions.assertTrue(respAll.getBody().length > 1000);
        String cd = respAll.getHeaders().getFirst(HttpHeaders.CONTENT_DISPOSITION);
        Assertions.assertNotNull(cd);
        Assertions.assertTrue(cd.contains("filename*="));
        Assertions.assertTrue(cd.contains(".xlsx"));

        try (Workbook wb = new XSSFWorkbook(new ByteArrayInputStream(respAll.getBody()))) {
            Sheet sheet = wb.getSheet("字段审阅评审清单");
            Assertions.assertNotNull(sheet);
            Row header = sheet.getRow(0);
            Assertions.assertEquals("任务编号", header.getCell(0).getStringCellValue());
            Assertions.assertEquals("任务名称", header.getCell(1).getStringCellValue());
            Assertions.assertEquals("目标表", header.getCell(2).getStringCellValue());
            Assertions.assertEquals("目标字段", header.getCell(3).getStringCellValue());
            Assertions.assertEquals("映射方式", header.getCell(4).getStringCellValue());
            Assertions.assertEquals("映射规则简览", header.getCell(5).getStringCellValue());
            Assertions.assertEquals("审阅状态", header.getCell(6).getStringCellValue());
            Assertions.assertEquals("批注/疑点说明", header.getCell(7).getStringCellValue());
            Assertions.assertEquals("最近更新时间", header.getCell(8).getStringCellValue());
            Assertions.assertEquals("确认结论(评审填写)", header.getCell(9).getStringCellValue());

            // 6 items total after resolve (job1: FULL_NAME, STATUS, SRC_SYS, MEMO, EXT_TAG; job2: MEMO)
            Assertions.assertEquals(6, sheet.getLastRowNum());
            // Verify formula-triggering remark on last row has quotePrefix enabled
            Row lastRow = sheet.getRow(6);
            Assertions.assertEquals("=SUM(A1:A2) 历史口径已核对", lastRow.getCell(7).getStringCellValue());
            Assertions.assertTrue(lastRow.getCell(7).getCellStyle().getQuotePrefixed());
            Assertions.assertEquals("", lastRow.getCell(9).getStringCellValue());
        }

        ResponseEntity<byte[]> respPending = mappingJobController.exportProjectFieldReviews(env.proj1.getId(), "pending", null, null);
        try (Workbook wb = new XSSFWorkbook(new ByteArrayInputStream(respPending.getBody()))) {
            Sheet sheet = wb.getSheetAt(0);
            Assertions.assertEquals(1, sheet.getLastRowNum());
            Assertions.assertEquals("待确认", sheet.getRow(1).getCell(6).getStringCellValue());
            Assertions.assertEquals("MEMO", sheet.getRow(1).getCell(3).getStringCellValue());
        }

        ResponseEntity<byte[]> respAiDraft = mappingJobController.exportProjectFieldReviews(env.proj1.getId(), "ai_draft", null, null);
        try (Workbook wb = new XSSFWorkbook(new ByteArrayInputStream(respAiDraft.getBody()))) {
            Sheet sheet = wb.getSheetAt(0);
            Assertions.assertEquals(1, sheet.getLastRowNum());
            Assertions.assertEquals("AI待核", sheet.getRow(1).getCell(6).getStringCellValue());
            Assertions.assertEquals("STATUS", sheet.getRow(1).getCell(3).getStringCellValue());
        }

        // Export filtered by jobId and keyword
        ResponseEntity<byte[]> respFiltered = mappingJobController.exportProjectFieldReviews(
                env.proj1.getId(), "all", job2.getId(), "历史口径");
        try (Workbook wb = new XSSFWorkbook(new ByteArrayInputStream(respFiltered.getBody()))) {
            Sheet sheet = wb.getSheetAt(0);
            Assertions.assertEquals(1, sheet.getLastRowNum());
            Assertions.assertEquals("JOB_USER_MEMO", sheet.getRow(1).getCell(0).getStringCellValue());
        }
    }

    @Test
    void testExcelSixSheetBidirectionalLosslessReviewStatusAndRemark() throws Exception {
        TestEnv env = setupEnv("XLS_RT");

        MappingJobDsl srcDsl = buildSampleDsl();
        // Keep single target for clean live-DB preflight against TGT_USER
        srcDsl.setTargets(Collections.singletonList(srcDsl.getTargets().get(0)));
        MigMappingJob srcJob = saveJob(env.proj1.getId(), "XLS_REV_JOB", "Excel审阅回环任务", srcDsl);

        // 1. Export 6-sheet Excel
        ExcelMappingService.ExcelBinaryResult exported = excelMappingService.exportJobToExcel(srcJob.getId());
        Assertions.assertNotNull(exported.getBytes());

        // Inspect Sheet 2 columns 14 (index 13) & 15 (index 14)
        try (Workbook wb = new XSSFWorkbook(new ByteArrayInputStream(exported.getBytes()))) {
            Sheet sFields = wb.getSheet(ExcelMappingService.SHEET_FIELDS);
            Assertions.assertNotNull(sFields);
            Assertions.assertEquals(5, sFields.getLastRowNum());

            // Row 1: ID (null -> 已确认, "")
            Assertions.assertEquals("已确认", sFields.getRow(1).getCell(13).getStringCellValue());
            Assertions.assertEquals("", sFields.getRow(1).getCell(14).getStringCellValue());
            // Row 2: FULL_NAME (PENDING -> 待确认, remark)
            Assertions.assertEquals("待确认", sFields.getRow(2).getCell(13).getStringCellValue());
            Assertions.assertEquals("需业务确认是否拼接姓氏", sFields.getRow(2).getCell(14).getStringCellValue());
            // Row 3: STATUS (AI_DRAFT -> AI生成, remark)
            Assertions.assertEquals("AI生成", sFields.getRow(3).getCell(13).getStringCellValue());
            Assertions.assertEquals("AI 推断复用 USER_STATUS 字典", sFields.getRow(3).getCell(14).getStringCellValue());
            // Row 4: SRC_SYS (CONFIRMED -> 已确认, remark)
            Assertions.assertEquals("已确认", sFields.getRow(4).getCell(13).getStringCellValue());
            Assertions.assertEquals("老库统一标识", sFields.getRow(4).getCell(14).getStringCellValue());
            // Row 5: MEMO (PENDING -> 待确认, "")
            Assertions.assertEquals("待确认", sFields.getRow(5).getCell(13).getStringCellValue());
            Assertions.assertEquals("", sFields.getRow(5).getCell(14).getStringCellValue());
        }

        // 2. Re-import exported workbook into proj2 via preview + commit
        MockMultipartFile upload = new MockMultipartFile(
                "file", exported.getFileName(),
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                exported.getBytes());
        ExcelMappingService.ExcelImportPreviewResult preview =
                excelMappingService.previewExcelImport(env.proj2.getId(), upload);
        Assertions.assertEquals(1, preview.getTotalJobs());
        Assertions.assertEquals(1, preview.getReadyJobs(), "Preview issues=" + preview.getJobs().get(0).getIssues());

        ExcelMappingService.ExcelImportCommitReq commitReq = new ExcelMappingService.ExcelImportCommitReq();
        commitReq.setConflictStrategy("RENAME");
        commitReq.setImportDicts(Boolean.TRUE);
        commitReq.setAllowDraftOnError(Boolean.FALSE);
        commitReq.setDicts(preview.getDicts());
        ExcelMappingService.ExcelCommitJobItem ci = new ExcelMappingService.ExcelCommitJobItem();
        ci.setJobCode(preview.getJobs().get(0).getJobCode());
        ci.setJobName(preview.getJobs().get(0).getJobName());
        ci.setDependsOn(preview.getJobs().get(0).getDependsOn());
        ci.setDsl(preview.getJobs().get(0).getDsl());
        ci.setHasErrors(Boolean.FALSE);
        commitReq.setJobs(Collections.singletonList(ci));

        ExcelMappingService.ExcelImportCommitResult commitRes =
                excelMappingService.commitExcelImport(env.proj2.getId(), commitReq);
        Assertions.assertEquals(1, commitRes.getCreatedCount());

        // 3. Verify persisted DSL in proj2 preserved all reviewStatus & remark values losslessly
        List<MigMappingJob> importedJobs = mappingJobService.listByProject(env.proj2.getId());
        Assertions.assertEquals(1, importedJobs.size());
        MappingJobDsl importedDsl = mappingJobService.parseDsl(importedJobs.get(0).getDslJson());
        Map<String, MappingJobDsl.FieldMappingSpec> byCol = new HashMap<String, MappingJobDsl.FieldMappingSpec>();
        for (MappingJobDsl.FieldMappingSpec fm : importedDsl.getTargets().get(0).getFieldMappings()) {
            byCol.put(fm.getTargetCol(), fm);
        }

        Assertions.assertEquals("CONFIRMED", byCol.get("ID").getReviewStatus());
        Assertions.assertNull(byCol.get("ID").getRemark());

        Assertions.assertEquals("PENDING", byCol.get("FULL_NAME").getReviewStatus());
        Assertions.assertEquals("需业务确认是否拼接姓氏", byCol.get("FULL_NAME").getRemark());
        Assertions.assertNotNull(byCol.get("FULL_NAME").getRemarkUpdatedAt());

        Assertions.assertEquals("AI_DRAFT", byCol.get("STATUS").getReviewStatus());
        Assertions.assertEquals("AI 推断复用 USER_STATUS 字典", byCol.get("STATUS").getRemark());
        Assertions.assertNotNull(byCol.get("STATUS").getRemarkUpdatedAt());

        Assertions.assertEquals("CONFIRMED", byCol.get("SRC_SYS").getReviewStatus());
        Assertions.assertEquals("老库统一标识", byCol.get("SRC_SYS").getRemark());
        Assertions.assertNotNull(byCol.get("SRC_SYS").getRemarkUpdatedAt());

        Assertions.assertEquals("PENDING", byCol.get("MEMO").getReviewStatus());
        Assertions.assertNull(byCol.get("MEMO").getRemark());
        Assertions.assertNotNull(byCol.get("MEMO").getRemarkUpdatedAt());

        // Also verify project-level review summary on proj2
        MappingJobService.ProjectFieldReviewResponse proj2Reviews =
                mappingJobService.listProjectFieldReviews(env.proj2.getId(), "all");
        Assertions.assertEquals(2, proj2Reviews.getTotalPendingCount());
        Assertions.assertEquals(1, proj2Reviews.getTotalAiDraftCount());
        Assertions.assertEquals(3, proj2Reviews.getTotalRemarkedCount());
        Assertions.assertEquals(4, proj2Reviews.getItems().size());
    }

    @Test
    void testTargetMismatchNoFallbackDefaultKeepRemarkIdempotencyAndRowIdx() throws Exception {
        TestEnv env = setupEnv("P1_LOCATE");
        MigMappingJob job = saveJob(env.proj1.getId(), "JOB_LOCATE", "定位与幂等测试", buildSampleDsl());
        int ver0 = job.getVersion();

        // [P1-BE-1] targetTable mismatch must NOT fall back to byIdx!
        MappingJobService.FieldReviewResolveItemReq mismatchReq = new MappingJobService.FieldReviewResolveItemReq();
        mismatchReq.setTargetIdx(0);
        mismatchReq.setTargetTable("NON_EXISTENT_TABLE");
        mismatchReq.setTargetCol("FULL_NAME");
        mismatchReq.setReviewStatus("CONFIRMED");
        MappingJobService.FieldReviewResolveResult mismatchRes =
                mappingJobService.resolveJobFieldReviews(job.getId(), Collections.singletonList(mismatchReq));
        Assertions.assertEquals(0, mismatchRes.getUpdatedCount());
        Assertions.assertEquals(ver0, mismatchRes.getVersion());
        MappingJobDsl afterMismatch = mappingJobService.parseDsl(mappingJobService.getById(job.getId()).getDslJson());
        Assertions.assertEquals("PENDING", afterMismatch.getTargets().get(0).getFieldMappings().get(1).getReviewStatus());
        Assertions.assertEquals("需业务确认是否拼接姓氏", afterMismatch.getTargets().get(0).getFieldMappings().get(1).getRemark());

        // [P1-BE-1] Reordered targetTable (targetIdx=0 but table="TGT_USER_EXT" at idx=1) still resolves by table name
        MappingJobService.FieldReviewResolveItemReq reorderedReq = new MappingJobService.FieldReviewResolveItemReq();
        reorderedReq.setTargetIdx(0);
        reorderedReq.setTargetTable("TGT_USER_EXT");
        reorderedReq.setTargetCol("EXT_TAG");
        reorderedReq.setReviewStatus("CONFIRMED");
        MappingJobService.FieldReviewResolveResult reorderedRes =
                mappingJobService.resolveJobFieldReviews(job.getId(), Collections.singletonList(reorderedReq));
        Assertions.assertEquals(1, reorderedRes.getUpdatedCount());
        Assertions.assertEquals(ver0 + 1, reorderedRes.getVersion());
        MappingJobDsl afterReordered = mappingJobService.parseDsl(mappingJobService.getById(job.getId()).getDslJson());
        Assertions.assertEquals("CONFIRMED", afterReordered.getTargets().get(1).getFieldMappings().get(1).getReviewStatus());
        Assertions.assertNull(afterReordered.getTargets().get(1).getFieldMappings().get(1).getRemarkUpdatedAt());

        // [P1-BE-2] Default keepExistingRemark == null && remark == null preserves existing remark!
        MappingJobService.FieldReviewResolveItemReq keepDefaultReq = new MappingJobService.FieldReviewResolveItemReq();
        keepDefaultReq.setTargetIdx(0);
        keepDefaultReq.setTargetTable("TGT_USER");
        keepDefaultReq.setTargetCol("FULL_NAME");
        keepDefaultReq.setReviewStatus("CONFIRMED");
        // both keepExistingRemark and remark left null
        MappingJobService.FieldReviewResolveResult keepDefaultRes =
                mappingJobService.resolveJobFieldReviews(job.getId(), Collections.singletonList(keepDefaultReq));
        Assertions.assertEquals(1, keepDefaultRes.getUpdatedCount());
        int verAfterKeep = keepDefaultRes.getVersion();
        MappingJobDsl afterKeep = mappingJobService.parseDsl(mappingJobService.getById(job.getId()).getDslJson());
        Assertions.assertEquals("CONFIRMED", afterKeep.getTargets().get(0).getFieldMappings().get(1).getReviewStatus());
        Assertions.assertEquals("需业务确认是否拼接姓氏", afterKeep.getTargets().get(0).getFieldMappings().get(1).getRemark());

        // [P2-BE-2] Re-submitting identical resolve is an idempotent no-op: updatedCount==0, no version bump, no extra snapshot
        int snapCountBefore = mappingJobService.listSnapshots(job.getId()).size();
        MappingJobService.FieldReviewResolveResult noopRes =
                mappingJobService.resolveJobFieldReviews(job.getId(), Collections.singletonList(keepDefaultReq));
        Assertions.assertEquals(0, noopRes.getUpdatedCount());
        Assertions.assertEquals(verAfterKeep, noopRes.getVersion());
        Assertions.assertEquals(snapCountBefore, mappingJobService.listSnapshots(job.getId()).size());

        // [P1-BE-2] Explicit remark="" with keepExistingRemark==null clears remark and clears stale timestamp (since CONFIRMED)
        MappingJobService.FieldReviewResolveItemReq clearByEmptyReq = new MappingJobService.FieldReviewResolveItemReq();
        clearByEmptyReq.setTargetIdx(0);
        clearByEmptyReq.setTargetTable("TGT_USER");
        clearByEmptyReq.setTargetCol("FULL_NAME");
        clearByEmptyReq.setRemark("");
        MappingJobService.FieldReviewResolveResult clearRes =
                mappingJobService.resolveJobFieldReviews(job.getId(), Collections.singletonList(clearByEmptyReq));
        Assertions.assertEquals(1, clearRes.getUpdatedCount());
        MappingJobDsl afterClear = mappingJobService.parseDsl(mappingJobService.getById(job.getId()).getDslJson());
        Assertions.assertNull(afterClear.getTargets().get(0).getFieldMappings().get(1).getRemark());
        Assertions.assertNull(afterClear.getTargets().get(0).getFieldMappings().get(1).getRemarkUpdatedAt());

        // [P2-BE-4] rowIdx precise targeting for blank targetCol draft rows and duplicate targetCol rows
        MappingJobDsl draftDsl = buildSampleDsl();
        List<MappingJobDsl.FieldMappingSpec> fms = new ArrayList<MappingJobDsl.FieldMappingSpec>(
                draftDsl.getTargets().get(0).getFieldMappings());
        MappingJobDsl.FieldMappingSpec blankRow1 = new MappingJobDsl.FieldMappingSpec();
        blankRow1.setTargetCol("");
        blankRow1.setMode("DIRECT");
        blankRow1.setSourceCol("t0.NOTE");
        blankRow1.setReviewStatus("PENDING");
        blankRow1.setRemark("草稿空列1");

        MappingJobDsl.FieldMappingSpec blankRow2 = new MappingJobDsl.FieldMappingSpec();
        blankRow2.setTargetCol("");
        blankRow2.setMode("DIRECT");
        blankRow2.setSourceCol("t0.NOTE");
        blankRow2.setReviewStatus("PENDING");
        blankRow2.setRemark("草稿空列2");

        MappingJobDsl.FieldMappingSpec dupMemoRow = new MappingJobDsl.FieldMappingSpec();
        dupMemoRow.setTargetCol("MEMO");
        dupMemoRow.setMode("DIRECT");
        dupMemoRow.setSourceCol("t0.NOTE");
        dupMemoRow.setReviewStatus("PENDING");
        dupMemoRow.setRemark("重复列第2行");

        fms.add(blankRow1); // rowIdx = 5
        fms.add(blankRow2); // rowIdx = 6
        fms.add(dupMemoRow); // rowIdx = 7
        draftDsl.getTargets().get(0).setFieldMappings(fms);
        draftDsl.setTargets(Collections.singletonList(draftDsl.getTargets().get(0)));

        MigMappingJob draftReq = new MigMappingJob();
        draftReq.setProjectId(env.proj1.getId());
        draftReq.setJobCode("JOB_DRAFT_ROWIDX");
        draftReq.setJobName("草稿行精确定位任务");
        draftReq.setEnabled(0);
        draftReq.setDslJson(objectMapper.writeValueAsString(draftDsl));
        draftReq.setDependsOnJson("[]");
        MigMappingJob draftJob = mappingJobService.save(draftReq, "保存草稿", false, true);

        // Confirm ONLY blankRow1 (rowIdx=5, targetCol="") and dupMemoRow (rowIdx=7, targetCol="MEMO")
        MappingJobService.FieldReviewResolveItemReq resolveBlank1 = new MappingJobService.FieldReviewResolveItemReq();
        resolveBlank1.setTargetIdx(0);
        resolveBlank1.setTargetTable("TGT_USER");
        resolveBlank1.setRowIdx(5);
        resolveBlank1.setTargetCol("");
        resolveBlank1.setReviewStatus("CONFIRMED");

        MappingJobService.FieldReviewResolveItemReq resolveDupMemo = new MappingJobService.FieldReviewResolveItemReq();
        resolveDupMemo.setTargetIdx(0);
        resolveDupMemo.setTargetTable("TGT_USER");
        resolveDupMemo.setRowIdx(7);
        resolveDupMemo.setTargetCol("MEMO");
        resolveDupMemo.setReviewStatus("CONFIRMED");

        MappingJobService.FieldReviewResolveResult rowIdxRes = mappingJobService.resolveJobFieldReviews(
                draftJob.getId(), Arrays.asList(resolveBlank1, resolveDupMemo));
        Assertions.assertEquals(2, rowIdxRes.getUpdatedCount());

        MappingJobDsl reloadedDraft = mappingJobService.parseDsl(mappingJobService.getById(draftJob.getId()).getDslJson());
        List<MappingJobDsl.FieldMappingSpec> reloadedFms = reloadedDraft.getTargets().get(0).getFieldMappings();
        Assertions.assertEquals("PENDING", reloadedFms.get(4).getReviewStatus(), "First MEMO row must remain PENDING");
        Assertions.assertEquals("CONFIRMED", reloadedFms.get(5).getReviewStatus(), "blankRow1 must be CONFIRMED");
        Assertions.assertEquals("草稿空列1", reloadedFms.get(5).getRemark(), "blankRow1 remark must be preserved");
        Assertions.assertEquals("PENDING", reloadedFms.get(6).getReviewStatus(), "blankRow2 must remain PENDING");
        Assertions.assertEquals("CONFIRMED", reloadedFms.get(7).getReviewStatus(), "Second MEMO row must be CONFIRMED");
    }

    @Test
    void testIdorEmptyBodyExpectedVersionConcurrencyAndCloneAndIncludeDsl() throws Exception {
        TestEnv env = setupEnv("P1_SEC");
        MigMappingJob job = saveJob(env.proj1.getId(), "JOB_SEC", "权限与并发测试", buildSampleDsl());

        // [P1-BE-5] Null / empty request body throws unified BizException(INVALID_PARAM)
        BizException nullBodyEx = Assertions.assertThrows(BizException.class,
                () -> mappingJobController.resolveJobFieldReviews(job.getId(), null));
        Assertions.assertEquals(ErrorCode.INVALID_PARAM, nullBodyEx.getCode());

        MappingJobController.FieldReviewResolveReq emptyItemsReq = new MappingJobController.FieldReviewResolveReq();
        BizException emptyItemsEx = Assertions.assertThrows(BizException.class,
                () -> mappingJobController.resolveJobFieldReviews(job.getId(), emptyItemsReq));
        Assertions.assertEquals(ErrorCode.INVALID_PARAM, emptyItemsEx.getCode());

        // [P1-BE-5] Cross-project IDOR rejected with NOT_FOUND
        MappingJobService.FieldReviewResolveItemReq item = new MappingJobService.FieldReviewResolveItemReq();
        item.setTargetIdx(0);
        item.setTargetTable("TGT_USER");
        item.setTargetCol("FULL_NAME");
        item.setReviewStatus("CONFIRMED");

        MappingJobController.FieldReviewResolveReq idorReq = new MappingJobController.FieldReviewResolveReq();
        idorReq.setProjectId(env.proj2.getId()); // wrong project!
        idorReq.setItems(Collections.singletonList(item));
        BizException idorEx = Assertions.assertThrows(BizException.class,
                () -> mappingJobController.resolveJobFieldReviews(job.getId(), idorReq));
        Assertions.assertEquals(ErrorCode.NOT_FOUND, idorEx.getCode());

        // [P1-BE-6] Stale expectedVersion rejected
        MappingJobController.FieldReviewResolveReq staleVerReq = new MappingJobController.FieldReviewResolveReq();
        staleVerReq.setProjectId(env.proj1.getId());
        staleVerReq.setExpectedVersion(999);
        staleVerReq.setItems(Collections.singletonList(item));
        BizException staleEx = Assertions.assertThrows(BizException.class,
                () -> mappingJobController.resolveJobFieldReviews(job.getId(), staleVerReq));
        Assertions.assertEquals(ErrorCode.INVALID_PARAM, staleEx.getCode());
        Assertions.assertTrue(staleEx.getMessage().contains("请刷新后重试"));

        // [P1-BE-6] Concurrent resolve calls on two distinct fields must NOT lose updates or duplicate snapshot versions
        int startVer = mappingJobService.getById(job.getId()).getVersion();
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Callable<MappingJobService.FieldReviewResolveResult> task1 = () -> {
                MappingJobService.FieldReviewResolveItemReq req1 = new MappingJobService.FieldReviewResolveItemReq();
                req1.setTargetIdx(0);
                req1.setTargetTable("TGT_USER");
                req1.setTargetCol("FULL_NAME");
                req1.setReviewStatus("CONFIRMED");
                ready.countDown();
                go.await(5, TimeUnit.SECONDS);
                return mappingJobService.resolveJobFieldReviews(job.getId(), Collections.singletonList(req1), env.proj1.getId(), null);
            };
            Callable<MappingJobService.FieldReviewResolveResult> task2 = () -> {
                MappingJobService.FieldReviewResolveItemReq req2 = new MappingJobService.FieldReviewResolveItemReq();
                req2.setTargetIdx(0);
                req2.setTargetTable("TGT_USER");
                req2.setTargetCol("STATUS");
                req2.setReviewStatus("CONFIRMED");
                ready.countDown();
                go.await(5, TimeUnit.SECONDS);
                return mappingJobService.resolveJobFieldReviews(job.getId(), Collections.singletonList(req2), env.proj1.getId(), null);
            };
            Future<MappingJobService.FieldReviewResolveResult> f1 = pool.submit(task1);
            Future<MappingJobService.FieldReviewResolveResult> f2 = pool.submit(task2);
            Assertions.assertTrue(ready.await(5, TimeUnit.SECONDS));
            go.countDown();
            MappingJobService.FieldReviewResolveResult res1 = f1.get(15, TimeUnit.SECONDS);
            MappingJobService.FieldReviewResolveResult res2 = f2.get(15, TimeUnit.SECONDS);
            Assertions.assertEquals(1, res1.getUpdatedCount());
            Assertions.assertEquals(1, res2.getUpdatedCount());
            Assertions.assertNotEquals(res1.getVersion(), res2.getVersion(), "Concurrent resolves must not produce duplicate versions");
        } finally {
            pool.shutdownNow();
        }

        MigMappingJob afterConcurrent = mappingJobService.getById(job.getId());
        Assertions.assertEquals(startVer + 2, afterConcurrent.getVersion().intValue());
        MappingJobDsl concurrentDsl = mappingJobService.parseDsl(afterConcurrent.getDslJson());
        Assertions.assertEquals("CONFIRMED", concurrentDsl.getTargets().get(0).getFieldMappings().get(1).getReviewStatus());
        Assertions.assertEquals("CONFIRMED", concurrentDsl.getTargets().get(0).getFieldMappings().get(2).getReviewStatus());
        List<MigMappingSnapshot> snaps = mappingJobService.listSnapshots(job.getId());
        Set<Integer> snapVersions = new HashSet<Integer>();
        for (MigMappingSnapshot s : snaps) {
            Assertions.assertTrue(snapVersions.add(s.getVersion()), "Duplicate snapshot version detected: " + s.getVersion());
        }

        // [P2-BE-1] GET /api/projects/{projectId}/jobs?includeDsl=true populates pendingReviewFieldCount & remarkedFieldCount
        Result<List<MigMappingJob>> fullListRes = mappingJobController.listByProject(env.proj1.getId(), true);
        Assertions.assertNotNull(fullListRes.getData());
        Assertions.assertEquals(1, fullListRes.getData().size());
        MigMappingJob firstFull = fullListRes.getData().get(0);
        Assertions.assertTrue(firstFull instanceof MappingJobSummaryDto);
        MappingJobSummaryDto fullDto = (MappingJobSummaryDto) firstFull;
        Assertions.assertNotNull(fullDto.getDslJson());
        Assertions.assertEquals(Integer.valueOf(2), fullDto.getPendingReviewFieldCount()); // MEMO + EXT_TAG
        Assertions.assertEquals(Integer.valueOf(3), fullDto.getRemarkedFieldCount()); // FULL_NAME + STATUS + SRC_SYS

        // [P2-BE-3] cloneJob clears all review fields by default; preserves when preserveFieldReviews=true
        MigMappingJob clonedDefault = mappingJobService.cloneJob(job.getId(), null);
        MappingJobDsl clonedDefaultDsl = mappingJobService.parseDsl(clonedDefault.getDslJson());
        for (MappingJobDsl.TargetTableSpec ts : clonedDefaultDsl.getTargets()) {
            for (MappingJobDsl.FieldMappingSpec fm : ts.getFieldMappings()) {
                Assertions.assertNull(fm.getReviewStatus());
                Assertions.assertNull(fm.getRemark());
                Assertions.assertNull(fm.getRemarkUpdatedAt());
            }
        }
        MappingJobService.CloneJobReq preserveReq = new MappingJobService.CloneJobReq();
        preserveReq.setJobCode("JOB_SEC_KEEP");
        preserveReq.setJobName("保留审阅克隆任务");
        preserveReq.setPreserveFieldReviews(Boolean.TRUE);
        MigMappingJob clonedPreserve = mappingJobService.cloneJob(job.getId(), preserveReq);
        MappingJobDsl clonedPreserveDsl = mappingJobService.parseDsl(clonedPreserve.getDslJson());
        Assertions.assertEquals("PENDING", clonedPreserveDsl.getTargets().get(0).getFieldMappings().get(4).getReviewStatus());
        Assertions.assertEquals("需业务确认是否拼接姓氏", clonedPreserveDsl.getTargets().get(0).getFieldMappings().get(1).getRemark());
    }

    @Test
    void testSaveImportNormalizationSurrogateTruncationExportSafetyAndConsistency() throws Exception {
        TestEnv env = setupEnv("P1_NORM");

        // [P2-BE-5] Direct UTF-16 surrogate-pair safe truncation test
        StringBuilder emojiBoundary = new StringBuilder();
        for (int i = 0; i < 499; i++) {
            emojiBoundary.append('a');
        }
        emojiBoundary.append("\uD83D\uDE00"); // 2 UTF-16 code units at indices 499, 500
        emojiBoundary.append("tail");
        String truncated = MappingJobService.truncateSafeUtf16(emojiBoundary.toString(), 500);
        Assertions.assertEquals(499, truncated.length());
        Assertions.assertFalse(Character.isHighSurrogate(truncated.charAt(truncated.length() - 1)));

        // [P2-BE-7] Unified aliases in parseExplicitFieldReviewStatus
        Assertions.assertEquals("PENDING", MappingJobService.parseExplicitFieldReviewStatus("待核对"));
        Assertions.assertEquals("PENDING", MappingJobService.parseExplicitFieldReviewStatus("待核"));
        Assertions.assertEquals("AI_DRAFT", MappingJobService.parseExplicitFieldReviewStatus("AI草稿"));
        Assertions.assertEquals("AI_DRAFT", MappingJobService.parseExplicitFieldReviewStatus("AI生成"));
        Assertions.assertEquals("AI_DRAFT", MappingJobService.parseExplicitFieldReviewStatus("AI待核"));
        Assertions.assertEquals("CONFIRMED", MappingJobService.parseExplicitFieldReviewStatus("确认"));

        // [P1-BE-3] save() rejects invalid reviewStatus
        MappingJobDsl badDsl = buildSampleDsl();
        badDsl.getTargets().get(0).getFieldMappings().get(0).setReviewStatus("INVALID_ENUM");
        Assertions.assertThrows(BizException.class, () -> saveJob(env.proj1.getId(), "JOB_BAD_ST", "非法状态任务", badDsl));

        // [P1-BE-3] save() normalizes aliases, trims blank remark, safe-truncates Emoji, fills/clears remarkUpdatedAt
        MappingJobDsl normDsl = buildSampleDsl();
        // f1: CONFIRMED + null remark + stale timestamp -> stale timestamp MUST be cleared!
        MappingJobDsl.FieldMappingSpec f1 = normDsl.getTargets().get(0).getFieldMappings().get(0);
        f1.setReviewStatus("确认");
        f1.setRemark("   ");
        f1.setRemarkUpdatedAt("2025-01-01T00:00:00+08:00");
        // f2: Chinese alias "待核对" + emoji-boundary >500 remark + null timestamp -> normalized + truncated + auto timestamp!
        MappingJobDsl.FieldMappingSpec f2 = normDsl.getTargets().get(0).getFieldMappings().get(1);
        f2.setReviewStatus("待核对");
        f2.setRemark(emojiBoundary.toString());
        f2.setRemarkUpdatedAt(null);
        // f3: Chinese alias "AI草稿" + multiline formula-injection remark with leading space/newline
        MappingJobDsl.FieldMappingSpec f3 = normDsl.getTargets().get(0).getFieldMappings().get(2);
        f3.setReviewStatus("AI草稿");
        f3.setRemark("\n  =HYPERLINK(\"http://evil\")\n第一行说明\n第二行说明\n第三行说明");
        f3.setRemarkUpdatedAt(null);

        MigMappingJob savedNorm = saveJob(env.proj1.getId(), "JOB_NORM", "规范化测试任务", normDsl);
        MappingJobDsl persistedNorm = mappingJobService.parseDsl(savedNorm.getDslJson());
        MappingJobDsl.FieldMappingSpec pf1 = persistedNorm.getTargets().get(0).getFieldMappings().get(0);
        MappingJobDsl.FieldMappingSpec pf2 = persistedNorm.getTargets().get(0).getFieldMappings().get(1);
        MappingJobDsl.FieldMappingSpec pf3 = persistedNorm.getTargets().get(0).getFieldMappings().get(2);

        Assertions.assertEquals("CONFIRMED", pf1.getReviewStatus());
        Assertions.assertNull(pf1.getRemark());
        Assertions.assertNull(pf1.getRemarkUpdatedAt(), "Stale timestamp must be cleared when CONFIRMED + null remark");

        Assertions.assertEquals("PENDING", pf2.getReviewStatus());
        Assertions.assertEquals(499, pf2.getRemark().length());
        Assertions.assertFalse(Character.isHighSurrogate(pf2.getRemark().charAt(498)));
        Assertions.assertNotNull(pf2.getRemarkUpdatedAt());

        Assertions.assertEquals("AI_DRAFT", pf3.getReviewStatus());
        Assertions.assertNotNull(pf3.getRemarkUpdatedAt());

        // [P1-BE-3] importJobs() rejects invalid reviewStatus and normalizes valid ones
        Map<String, Object> badPayload = new LinkedHashMap<String, Object>();
        Map<String, Object> badJobMap = new LinkedHashMap<String, Object>();
        badJobMap.put("jobCode", "IMP_BAD");
        badJobMap.put("jobName", "导入非法状态");
        badJobMap.put("dslJson", objectMapper.writeValueAsString(badDsl));
        badPayload.put("jobs", Collections.singletonList(badJobMap));
        MappingJobService.ImportJobsReq badImpReq = new MappingJobService.ImportJobsReq();
        badImpReq.setPayload(badPayload);
        Assertions.assertThrows(BizException.class, () -> mappingJobService.importJobs(env.proj2.getId(), badImpReq));

        Map<String, Object> goodPayload = new LinkedHashMap<String, Object>();
        Map<String, Object> goodJobMap = new LinkedHashMap<String, Object>();
        goodJobMap.put("jobCode", "IMP_GOOD");
        goodJobMap.put("jobName", "导入规范化任务");
        goodJobMap.put("dslJson", objectMapper.writeValueAsString(normDsl));
        goodPayload.put("jobs", Collections.singletonList(goodJobMap));
        MappingJobService.ImportJobsReq goodImpReq = new MappingJobService.ImportJobsReq();
        goodImpReq.setPayload(goodPayload);
        MappingJobService.ImportJobsResult impRes = mappingJobService.importJobs(env.proj2.getId(), goodImpReq);
        Assertions.assertEquals(1, impRes.getCreatedCount());
        MappingJobDsl importedDsl = mappingJobService.parseDsl(
                mappingJobService.getById(impRes.getItems().get(0).getFinalJobId()).getDslJson());
        Assertions.assertEquals("PENDING", importedDsl.getTargets().get(0).getFieldMappings().get(1).getReviewStatus());
        Assertions.assertEquals(499, importedDsl.getTargets().get(0).getFieldMappings().get(1).getRemark().length());
        Assertions.assertNull(importedDsl.getTargets().get(0).getFieldMappings().get(0).getRemarkUpdatedAt());

        // [P2-BE-7] listProjectFieldReviews validates projectId existence (404 NOT_FOUND)
        BizException missingProjEx = Assertions.assertThrows(BizException.class,
                () -> mappingJobService.listProjectFieldReviews(999999999999L, "all"));
        Assertions.assertEquals(ErrorCode.NOT_FOUND, missingProjEx.getCode());

        // [P2-BE-7] Export dynamic row height & formula trigger defense (leading whitespace/newline + '=')
        MappingJobService.FieldReviewExportBinary expBin =
                mappingJobService.exportProjectFieldReviewsExcel(env.proj1.getId(), "all", savedNorm.getId(), null);
        try (Workbook wb = new XSSFWorkbook(new ByteArrayInputStream(expBin.getBytes()))) {
            Sheet sheet = wb.getSheetAt(0);
            boolean foundMultiline = false;
            for (int r = 1; r <= sheet.getLastRowNum(); r++) {
                Row row = sheet.getRow(r);
                String col = row.getCell(3).getStringCellValue();
                if ("STATUS".equals(col)) {
                    foundMultiline = true;
                    Assertions.assertTrue(row.getCell(7).getCellStyle().getQuotePrefixed(),
                            "Leading whitespace + '=' remark must be quotePrefixed");
                    Assertions.assertTrue(row.getHeightInPoints() > 24f,
                            "Multi-line remark must dynamically increase row height, got=" + row.getHeightInPoints());
                    Assertions.assertTrue(row.getHeightInPoints() <= 180f);
                }
            }
            Assertions.assertTrue(foundMultiline);
        }

        // [P1-BE-3] Export 32,767-char cell safety fallback (never throws POI 500 even if a field exceeds 32,767 chars)
        MappingJobDsl hugeDsl = buildSampleDsl();
        StringBuilder hugeTargetTable = new StringBuilder();
        for (int i = 0; i < 33000; i++) {
            hugeTargetTable.append('T');
        }
        hugeDsl.getTargets().get(0).setTable(hugeTargetTable.toString());
        hugeDsl.setTargets(Collections.singletonList(hugeDsl.getTargets().get(0)));
        MigMappingJob hugeReq = new MigMappingJob();
        hugeReq.setProjectId(env.proj1.getId());
        hugeReq.setJobCode("JOB_HUGE_CELL");
        hugeReq.setJobName("超长单元格安全兜底测试");
        hugeReq.setEnabled(0);
        hugeReq.setDslJson(objectMapper.writeValueAsString(hugeDsl));
        hugeReq.setDependsOnJson("[]");
        MigMappingJob hugeJob = mappingJobService.save(hugeReq, "超长单元格测试", false, true);

        MappingJobService.FieldReviewExportBinary hugeExp =
                mappingJobService.exportProjectFieldReviewsExcel(env.proj1.getId(), "all", hugeJob.getId(), null);
        Assertions.assertTrue(hugeExp.getBytes().length > 500);
        try (Workbook wb = new XSSFWorkbook(new ByteArrayInputStream(hugeExp.getBytes()))) {
            Sheet sheet = wb.getSheetAt(0);
            Assertions.assertTrue(sheet.getLastRowNum() >= 1);
            Assertions.assertEquals(32767, sheet.getRow(1).getCell(2).getStringCellValue().length());
        }
    }

    private MappingJobDsl buildSampleDsl() {
        MappingJobDsl dsl = new MappingJobDsl();
        dsl.getSource().setMode("SINGLE");
        MappingJobDsl.TableRef base = new MappingJobDsl.TableRef();
        base.setAlias("t0");
        base.setSchema("PUBLIC");
        base.setTable("SRC_USER");
        dsl.getSource().setBaseTable(base);

        MappingJobDsl.TargetTableSpec t0 = new MappingJobDsl.TargetTableSpec();
        t0.setTargetId("tgt_1");
        t0.setSchema("PUBLIC");
        t0.setTable("TGT_USER");

        MappingJobDsl.FieldMappingSpec f1 = new MappingJobDsl.FieldMappingSpec();
        f1.setTargetCol("ID");
        f1.setMode("DIRECT");
        f1.setSourceCol("t0.USER_ID");

        MappingJobDsl.FieldMappingSpec f2 = new MappingJobDsl.FieldMappingSpec();
        f2.setTargetCol("FULL_NAME");
        f2.setMode("DIRECT");
        f2.setSourceCol("t0.USER_NAME");
        f2.setReviewStatus("PENDING");
        f2.setRemark("需业务确认是否拼接姓氏");
        f2.setRemarkUpdatedAt("2026-12-22T08:00:00+08:00");

        MappingJobDsl.FieldMappingSpec f3 = new MappingJobDsl.FieldMappingSpec();
        f3.setTargetCol("STATUS");
        f3.setMode("DICT");
        f3.setSourceCol("t0.STATUS_CD");
        f3.setDictCode("USER_STATUS");
        f3.setReviewStatus("AI_DRAFT");
        f3.setRemark("AI 推断复用 USER_STATUS 字典");
        f3.setRemarkUpdatedAt("2026-12-22T08:05:00+08:00");

        MappingJobDsl.FieldMappingSpec f4 = new MappingJobDsl.FieldMappingSpec();
        f4.setTargetCol("SRC_SYS");
        f4.setMode("CONST");
        f4.setConstVal("LEGACY");
        f4.setReviewStatus("CONFIRMED");
        f4.setRemark("老库统一标识");
        f4.setRemarkUpdatedAt("2026-12-22T08:10:00+08:00");

        MappingJobDsl.FieldMappingSpec f5 = new MappingJobDsl.FieldMappingSpec();
        f5.setTargetCol("MEMO");
        f5.setMode("DIRECT");
        f5.setSourceCol("t0.NOTE");
        f5.setReviewStatus("PENDING");
        f5.setRemark("   ");

        t0.setFieldMappings(Arrays.asList(f1, f2, f3, f4, f5));

        MappingJobDsl.TargetTableSpec t1 = new MappingJobDsl.TargetTableSpec();
        t1.setTargetId("tgt_2");
        t1.setSchema("PUBLIC");
        t1.setTable("TGT_USER_EXT");

        MappingJobDsl.FieldMappingSpec e1 = new MappingJobDsl.FieldMappingSpec();
        e1.setTargetCol("USER_ID");
        e1.setMode("DIRECT");
        e1.setSourceCol("t0.USER_ID");
        e1.setReviewStatus("CONFIRMED");

        MappingJobDsl.FieldMappingSpec e2 = new MappingJobDsl.FieldMappingSpec();
        e2.setTargetCol("EXT_TAG");
        e2.setMode("CONST");
        e2.setConstVal("VIP");
        e2.setReviewStatus("AI_DRAFT");

        t1.setFieldMappings(Arrays.asList(e1, e2));

        dsl.setTargets(Arrays.asList(t0, t1));
        return dsl;
    }

    private MigMappingJob saveJob(Long projectId, String code, String name, MappingJobDsl dsl) throws Exception {
        MigMappingJob req = new MigMappingJob();
        req.setProjectId(projectId);
        req.setJobCode(code);
        req.setJobName(name);
        req.setEnabled(1);
        req.setDslJson(objectMapper.writeValueAsString(dsl));
        req.setDependsOnJson("[]");
        return mappingJobService.save(req, "测试初始化");
    }
}
