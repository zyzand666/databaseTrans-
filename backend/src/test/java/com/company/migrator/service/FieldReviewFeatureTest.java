package com.company.migrator.service;

import com.company.migrator.common.BizException;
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
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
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

        // 2. scope=pending -> only PENDING + AI_DRAFT (4 items from job1)
        MappingJobService.ProjectFieldReviewResponse pendingResp =
                mappingJobService.listProjectFieldReviews(env.proj1.getId(), "pending");
        Assertions.assertEquals(4, pendingResp.getItems().size());
        Assertions.assertEquals(1, pendingResp.getTotalJobCount());
        Assertions.assertEquals(2, pendingResp.getTotalPendingCount());
        Assertions.assertEquals(2, pendingResp.getTotalAiDraftCount());

        // 3. scope=remarked -> only non-blank remark (4 items across 2 jobs)
        MappingJobService.ProjectFieldReviewResponse remarkedResp =
                mappingJobService.listProjectFieldReviews(env.proj1.getId(), "remarked");
        Assertions.assertEquals(4, remarkedResp.getItems().size());
        Assertions.assertEquals(2, remarkedResp.getTotalJobCount());

        // 4. Resolve in-place on job1:
        //    - FULL_NAME (targetIdx=0): mark CONFIRMED with keepExistingRemark=true -> remark preserved!
        //    - EXT_TAG (by targetTable="tgt_user_ext", no targetIdx): mark CONFIRMED with new remark (>500 chars -> capped at 500)
        //    - MEMO (targetIdx=0): update remark to whitespace -> cleared to null, keep PENDING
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
        Assertions.assertEquals(3, resolveRes.getUpdatedCount());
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
        Assertions.assertTrue(snaps.get(0).getChangeNote().contains("3"));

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

        // 5. Export review checklist .xlsx via controller
        ResponseEntity<byte[]> respAll = mappingJobController.exportProjectFieldReviews(env.proj1.getId(), "all");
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

        ResponseEntity<byte[]> respPending = mappingJobController.exportProjectFieldReviews(env.proj1.getId(), "pending");
        try (Workbook wb = new XSSFWorkbook(new ByteArrayInputStream(respPending.getBody()))) {
            Sheet sheet = wb.getSheetAt(0);
            Assertions.assertEquals(2, sheet.getLastRowNum());
            Assertions.assertEquals("AI待核", sheet.getRow(1).getCell(6).getStringCellValue());
            Assertions.assertEquals("待确认", sheet.getRow(2).getCell(6).getStringCellValue());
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
