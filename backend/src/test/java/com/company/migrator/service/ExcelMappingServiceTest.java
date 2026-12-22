package com.company.migrator.service;

import com.company.migrator.common.BizException;
import com.company.migrator.dto.dsl.MappingJobDsl;
import com.company.migrator.entity.MigDatasource;
import com.company.migrator.entity.MigDictItem;
import com.company.migrator.entity.MigMappingJob;
import com.company.migrator.entity.MigProject;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest
public class ExcelMappingServiceTest {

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
    private DictService dictService;

    @Autowired
    private ExcelMappingService excelMappingService;

    @Autowired
    private ObjectMapper objectMapper;

    private static class TestEnv {
        MigProject srcProj;
        MigProject tgtProj;
        MigDatasource srcDs;
        MigDatasource tgtDs;
    }

    private TestEnv setupLiveH2Env(String tag) throws Exception {
        String srcUrl = "jdbc:h2:mem:xls_src_" + tag + "_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1;DATABASE_TO_UPPER=TRUE";
        String tgtUrl = "jdbc:h2:mem:xls_tgt_" + tag + "_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1;DATABASE_TO_UPPER=TRUE";

        try (Connection sc = DriverManager.getConnection(srcUrl, "sa", "");
             Statement st = sc.createStatement()) {
            st.execute("CREATE TABLE SRC_CUST (CUST_ID BIGINT PRIMARY KEY, CUST_NAME VARCHAR(100), ORG_ID BIGINT, STATUS_CD VARCHAR(10), TAGS VARCHAR(200), OLD_MEMO VARCHAR(100))");
            st.execute("COMMENT ON TABLE SRC_CUST IS '老客户主表'");
            st.execute("COMMENT ON COLUMN SRC_CUST.CUST_NAME IS '客户全称'");
            st.execute("INSERT INTO SRC_CUST VALUES (1, 'SENSITIVE_SECRET_ROW_DATA_999', 10, '1', 'VIP,GOLD', 'memo')");

            st.execute("CREATE TABLE SRC_ORG (ORG_ID BIGINT PRIMARY KEY, ORG_TITLE VARCHAR(80), CUST_NO VARCHAR(32))");
            st.execute("COMMENT ON TABLE SRC_ORG IS '老机构表'");
            st.execute("CREATE TABLE SRC_LOG_24 (ID BIGINT PRIMARY KEY, MSG VARCHAR(200), NOTE VARCHAR(100))");
            st.execute("CREATE TABLE SRC_LOG_25 (LOG_ID BIGINT PRIMARY KEY, MESSAGE VARCHAR(200), REMARK VARCHAR(100))");
        }

        try (Connection tc = DriverManager.getConnection(tgtUrl, "sa", "");
             Statement st = tc.createStatement()) {
            st.execute("CREATE TABLE TGT_CUST (ID BIGINT PRIMARY KEY, CUST_NAME VARCHAR(100) NOT NULL, DATA_SRC VARCHAR(32))");
            st.execute("COMMENT ON TABLE TGT_CUST IS '新客户主表'");
            st.execute("COMMENT ON COLUMN TGT_CUST.CUST_NAME IS '新客户名称'");

            st.execute("CREATE TABLE TGT_ORDER (ID BIGINT PRIMARY KEY, ORG_TITLE VARCHAR(80), STATUS_NEW VARCHAR(32), RATING_LVL VARCHAR(32))");
            st.execute("CREATE TABLE TGT_LOG (LOG_ID BIGINT PRIMARY KEY, CONTENT VARCHAR(200), SRC_YEAR VARCHAR(8), REMARK VARCHAR(100))");
            st.execute("CREATE TABLE TGT_CUST_MAIN (ID BIGINT PRIMARY KEY, CUST_NAME VARCHAR(100))");
            st.execute("CREATE TABLE TGT_CUST_TAG (TAG_ID BIGINT PRIMARY KEY, CUST_ID BIGINT, TAG_NAME VARCHAR(64))");
            st.execute("CREATE TABLE TGT_MN_A (ID BIGINT PRIMARY KEY, CUST_NAME VARCHAR(100))");
            st.execute("CREATE TABLE TGT_MN_B (ID BIGINT PRIMARY KEY, ORG_TITLE VARCHAR(80))");
        }

        DatasourceService.DatasourceUpsertReq srcReq = new DatasourceService.DatasourceUpsertReq();
        srcReq.setName("XLS_SRC_" + tag + "_" + System.nanoTime());
        srcReq.setRole("SOURCE");
        srcReq.setDbType("H2");
        srcReq.setJdbcUrl(srcUrl);
        srcReq.setUsername("sa");
        srcReq.setPassword("");
        srcReq.setDefaultSchema("PUBLIC");
        MigDatasource srcDs = datasourceService.create(srcReq);

        DatasourceService.DatasourceUpsertReq tgtReq = new DatasourceService.DatasourceUpsertReq();
        tgtReq.setName("XLS_TGT_" + tag + "_" + System.nanoTime());
        tgtReq.setRole("TARGET");
        tgtReq.setDbType("H2");
        tgtReq.setJdbcUrl(tgtUrl);
        tgtReq.setUsername("sa");
        tgtReq.setPassword("");
        tgtReq.setDefaultSchema("PUBLIC");
        MigDatasource tgtDs = datasourceService.create(tgtReq);

        MigProject p1 = new MigProject();
        p1.setProjectCode("XLS_P1_" + tag + "_" + System.nanoTime());
        p1.setName("Excel导出源项目_" + tag + "_" + System.nanoTime());
        p1.setSourceDsId(srcDs.getId());
        p1.setSourceSchema("PUBLIC");
        p1.setTargetDsId(tgtDs.getId());
        p1.setTargetSchema("PUBLIC");
        p1 = projectService.create(p1);

        MigProject p2 = new MigProject();
        p2.setProjectCode("XLS_P2_" + tag + "_" + System.nanoTime());
        p2.setName("Excel导入目标项目_" + tag + "_" + System.nanoTime());
        p2.setSourceDsId(srcDs.getId());
        p2.setSourceSchema("PUBLIC");
        p2.setTargetDsId(tgtDs.getId());
        p2.setTargetSchema("PUBLIC");
        p2 = projectService.create(p2);

        TestEnv env = new TestEnv();
        env.srcProj = p1;
        env.tgtProj = p2;
        env.srcDs = srcDs;
        env.tgtDs = tgtDs;
        return env;
    }

    @Test
    void testTemplateGenerationWithAndWithoutSamples() throws Exception {
        TestEnv env = setupLiveH2Env("TPL");

        // 1. With samples
        ExcelMappingService.ExcelBinaryResult withSamples =
                excelMappingService.generateTemplateWorkbook(env.srcProj.getId(), true);
        Assertions.assertNotNull(withSamples.getBytes());
        Assertions.assertTrue(withSamples.getBytes().length > 2000);
        Assertions.assertTrue(withSamples.getFileName().endsWith(".xlsx"));

        try (Workbook wb = new XSSFWorkbook(new ByteArrayInputStream(withSamples.getBytes()))) {
            Assertions.assertEquals(6, wb.getNumberOfSheets());
            Assertions.assertEquals(ExcelMappingService.SHEET_JOBS, wb.getSheetName(0));
            Assertions.assertEquals(ExcelMappingService.SHEET_FIELDS, wb.getSheetName(1));
            Assertions.assertEquals(ExcelMappingService.SHEET_SOURCES, wb.getSheetName(2));
            Assertions.assertEquals(ExcelMappingService.SHEET_RULES, wb.getSheetName(3));
            Assertions.assertEquals(ExcelMappingService.SHEET_DICTS, wb.getSheetName(4));
            Assertions.assertEquals(ExcelMappingService.SHEET_GUIDE, wb.getSheetName(5));

            // Zero merged cells in all 5 data sheets
            for (int i = 0; i < 5; i++) {
                Assertions.assertEquals(0, wb.getSheetAt(i).getNumMergedRegions(),
                        "Data sheet " + wb.getSheetName(i) + " must have zero merged cells");
            }

            // 4 sample jobs in Sheet 1
            Assertions.assertEquals(4, wb.getSheetAt(0).getLastRowNum());
            Assertions.assertTrue(wb.getSheetAt(1).getLastRowNum() >= 14);
            Assertions.assertTrue(wb.getSheetAt(2).getLastRowNum() >= 7);
            Assertions.assertTrue(wb.getSheetAt(3).getLastRowNum() >= 5);
            Assertions.assertEquals(3, wb.getSheetAt(4).getLastRowNum());
            Assertions.assertTrue(wb.getSheetAt(5).getLastRowNum() >= 15);
        }

        // 2. Without samples (blank)
        ExcelMappingService.ExcelBinaryResult blank =
                excelMappingService.generateTemplateWorkbook(env.srcProj.getId(), false);
        try (Workbook wb = new XSSFWorkbook(new ByteArrayInputStream(blank.getBytes()))) {
            Assertions.assertEquals(6, wb.getNumberOfSheets());
            for (int i = 0; i < 5; i++) {
                Assertions.assertEquals(0, wb.getSheetAt(i).getLastRowNum(),
                        "Blank template sheet " + wb.getSheetName(i) + " should only have header row");
            }
            Assertions.assertTrue(wb.getSheetAt(5).getLastRowNum() >= 15);
        }
    }

    @Test
    void testFullRoundTripForAllMappingTypes() throws Exception {
        TestEnv env = setupLiveH2Env("RT");

        // Seed dictionary in source project
        DictService.DictGroupVo dict = new DictService.DictGroupVo();
        dict.setProjectId(env.srcProj.getId());
        dict.setDictCode("RT_STATUS_DICT");
        dict.setDictName("回环状态字典_" + System.nanoTime());
        MigDictItem di1 = new MigDictItem();
        di1.setSourceVal("1");
        di1.setTargetVal("ACTIVE");
        MigDictItem di2 = new MigDictItem();
        di2.setSourceVal("0");
        di2.setTargetVal("INACTIVE");
        dict.setItems(Arrays.asList(di1, di2));
        dictService.saveGroup(dict);

        // Job 1: 1:1 SINGLE
        MappingJobDsl dsl1 = new MappingJobDsl();
        dsl1.getSource().setMode("SINGLE");
        MappingJobDsl.TableRef b1 = new MappingJobDsl.TableRef();
        b1.setAlias("t0");
        b1.setSchema("PUBLIC");
        b1.setTable("SRC_CUST");
        dsl1.getSource().setBaseTable(b1);
        dsl1.getSource().setWhereClause("t0.CUST_ID > 0");
        MappingJobDsl.TargetTableSpec t1 = new MappingJobDsl.TargetTableSpec();
        t1.setTargetId("tgt_1");
        t1.setSchema("PUBLIC");
        t1.setTable("TGT_CUST");
        t1.getWriteStrategy().setWriteMode("UPSERT");
        t1.getWriteStrategy().setPreCleanMode("NONE");
        t1.getFieldMappings().add(directFm("ID", "t0.CUST_ID", null, null, "ERROR"));
        t1.getFieldMappings().add(directFm("CUST_NAME", "t0.CUST_NAME", Arrays.asList("TRIM", "NULL_TO_DEFAULT"), "UNKNOWN", "TRUNCATE"));
        t1.getFieldMappings().add(constFm("DATA_SRC", "LEGACY_V1"));
        dsl1.setTargets(Collections.singletonList(t1));
        MigMappingJob job1 = saveJob(env.srcProj.getId(), "RT_1TO1", "回环1对1任务", dsl1, Collections.<String>emptyList());

        // Job 2: N:1 JOIN + $ctx targetRow + DICT
        MappingJobDsl dsl2 = new MappingJobDsl();
        dsl2.getSource().setMode("JOIN");
        MappingJobDsl.TableRef b2 = new MappingJobDsl.TableRef();
        b2.setAlias("t0");
        b2.setSchema("PUBLIC");
        b2.setTable("SRC_CUST");
        dsl2.getSource().setBaseTable(b2);
        MappingJobDsl.JoinSpec js2 = new MappingJobDsl.JoinSpec();
        js2.setType("LEFT_JOIN");
        js2.setAlias("t1");
        js2.setSchema("PUBLIC");
        js2.setTable("SRC_ORG");
        js2.setOn("t0.ORG_ID = t1.ORG_ID");
        dsl2.getSource().setJoins(Collections.singletonList(js2));
        MappingJobDsl.ContextVarSpec cv2 = new MappingJobDsl.ContextVarSpec();
        cv2.setName("rating");
        cv2.setExpr("targetRow('SELECT LEVEL_CODE FROM NEW_RATING WHERE NO = ?', t1.CUST_NO)");
        dsl2.setContextVars(Collections.singletonList(cv2));
        MappingJobDsl.TargetTableSpec t2 = new MappingJobDsl.TargetTableSpec();
        t2.setTargetId("tgt_1");
        t2.setSchema("PUBLIC");
        t2.setTable("TGT_ORDER");
        t2.getFieldMappings().add(directFm("ID", "t0.CUST_ID", null, null, "ERROR"));
        t2.getFieldMappings().add(directFm("ORG_TITLE", "t1.ORG_TITLE", Collections.singletonList("TRIM"), null, "ERROR"));
        MappingJobDsl.FieldMappingSpec dictFm = new MappingJobDsl.FieldMappingSpec();
        dictFm.setTargetCol("STATUS_NEW");
        dictFm.setMode("DICT");
        dictFm.setSourceCol("t0.STATUS_CD");
        dictFm.setDictCode("RT_STATUS_DICT");
        dictFm.setDefaultVal("INACTIVE");
        t2.getFieldMappings().add(dictFm);
        t2.getFieldMappings().add(exprFm("RATING_LVL", "$ctx.rating != nil ? $ctx.rating.LEVEL_CODE : 'NORMAL'"));
        dsl2.setTargets(Collections.singletonList(t2));
        MigMappingJob job2 = saveJob(env.srcProj.getId(), "RT_JOIN", "回环JOIN任务", dsl2, Collections.singletonList("RT_1TO1"));

        // Job 3: N:1 UNION with unionColumns (COLUMN / CONST / NULL + autoCast)
        MappingJobDsl dsl3 = new MappingJobDsl();
        dsl3.getSource().setMode("UNION");
        MappingJobDsl.UnionSourceSpec u1 = new MappingJobDsl.UnionSourceSpec();
        u1.setSchema("PUBLIC");
        u1.setTable("SRC_LOG_24");
        u1.setWhereClause("ID > 0");
        MappingJobDsl.UnionSourceSpec u2 = new MappingJobDsl.UnionSourceSpec();
        u2.setSchema("PUBLIC");
        u2.setTable("SRC_LOG_25");
        dsl3.getSource().setUnionSources(Arrays.asList(u1, u2));
        dsl3.getSource().setUnionColumns(Arrays.asList(
                unionCol("LOG_ID", "NUMBER", false, cell("COLUMN", "ID"), cell("COLUMN", "LOG_ID")),
                unionCol("MSG_TXT", "STRING", false, cell("COLUMN", "MSG"), cell("COLUMN", "MESSAGE")),
                unionCol("SRC_YEAR", "STRING", true, cell("CONST", "2024"), cell("CONST", "2025")),
                unionCol("EXT_NOTE", "STRING", false, cell("NULL", null), cell("COLUMN", "REMARK"))
        ));
        MappingJobDsl.TargetTableSpec t3 = new MappingJobDsl.TargetTableSpec();
        t3.setTargetId("tgt_1");
        t3.setSchema("PUBLIC");
        t3.setTable("TGT_LOG");
        t3.getFieldMappings().add(directFm("LOG_ID", "LOG_ID", null, null, "ERROR"));
        t3.getFieldMappings().add(directFm("CONTENT", "MSG_TXT", null, null, "ERROR"));
        t3.getFieldMappings().add(directFm("SRC_YEAR", "SRC_YEAR", null, null, "ERROR"));
        t3.getFieldMappings().add(directFm("REMARK", "EXT_NOTE", null, null, "ERROR"));
        dsl3.setTargets(Collections.singletonList(t3));
        MigMappingJob job3 = saveJob(env.srcProj.getId(), "RT_UNION", "回环UNION任务", dsl3, Collections.<String>emptyList());

        // Job 4: 1:N Split + routeCondition + rowExplode + ID_MAP_OUT + CTX_VAR
        MappingJobDsl dsl4 = new MappingJobDsl();
        dsl4.getSource().setMode("SINGLE");
        MappingJobDsl.TableRef b4 = new MappingJobDsl.TableRef();
        b4.setAlias("t0");
        b4.setSchema("PUBLIC");
        b4.setTable("SRC_CUST");
        dsl4.getSource().setBaseTable(b4);
        MappingJobDsl.ContextVarSpec cv4 = new MappingJobDsl.ContextVarSpec();
        cv4.setName("newId");
        cv4.setExpr("seqNext('TGT_CUST_MAIN')");
        dsl4.setContextVars(Collections.singletonList(cv4));
        MappingJobDsl.IdMappingOutputSpec idOut4 = new MappingJobDsl.IdMappingOutputSpec();
        idOut4.setEnabled(true);
        idOut4.setDomain("CUST_DOMAIN");
        idOut4.setOldKeyExpr("t0.CUST_ID");
        idOut4.setNewKeyExpr("$ctx.newId");
        dsl4.setIdMappingOutput(idOut4);

        MappingJobDsl.TargetTableSpec t4a = new MappingJobDsl.TargetTableSpec();
        t4a.setTargetId("tgt_1");
        t4a.setSchema("PUBLIC");
        t4a.setTable("TGT_CUST_MAIN");
        t4a.setRouteCondition("t0.STATUS_CD != '9'");
        t4a.getPkStrategy().setMode("EXPR");
        t4a.getPkStrategy().setPkColumn("ID");
        t4a.getWriteStrategy().setBatchSize(2000);
        t4a.getFieldMappings().add(exprFm("ID", "$ctx.newId"));
        t4a.getFieldMappings().add(directFm("CUST_NAME", "t0.CUST_NAME", null, null, "ERROR"));

        MappingJobDsl.TargetTableSpec t4b = new MappingJobDsl.TargetTableSpec();
        t4b.setTargetId("tgt_2");
        t4b.setSchema("PUBLIC");
        t4b.setTable("TGT_CUST_TAG");
        t4b.setRouteCondition("isNotBlank(t0.TAGS)");
        MappingJobDsl.RowExplodeSpec exp4 = new MappingJobDsl.RowExplodeSpec();
        exp4.setEnabled(true);
        exp4.setMode("SPLIT_STR");
        exp4.setSourceCols(Collections.singletonList("t0.TAGS"));
        exp4.setDelimiter(",");
        exp4.setItemAlias("tag");
        exp4.setSkipEmpty(true);
        t4b.setRowExplode(exp4);
        t4b.getFieldMappings().add(exprFm("TAG_ID", "snowflake()"));
        t4b.getFieldMappings().add(exprFm("CUST_ID", "$ctx.newId"));
        t4b.getFieldMappings().add(exprFm("TAG_NAME", "trim(tag)"));
        dsl4.setTargets(Arrays.asList(t4a, t4b));
        MigMappingJob job4 = saveJob(env.srcProj.getId(), "RT_1TON", "回环1对N拆表任务", dsl4, Collections.<String>emptyList());

        // Job 5: M:N (JOIN + 2 target tables)
        MappingJobDsl dsl5 = new MappingJobDsl();
        dsl5.getSource().setMode("JOIN");
        MappingJobDsl.TableRef b5 = new MappingJobDsl.TableRef();
        b5.setAlias("t0");
        b5.setSchema("PUBLIC");
        b5.setTable("SRC_CUST");
        dsl5.getSource().setBaseTable(b5);
        MappingJobDsl.JoinSpec js5 = new MappingJobDsl.JoinSpec();
        js5.setType("INNER_JOIN");
        js5.setAlias("t1");
        js5.setSchema("PUBLIC");
        js5.setTable("SRC_ORG");
        js5.setOn("t0.ORG_ID = t1.ORG_ID");
        dsl5.getSource().setJoins(Collections.singletonList(js5));
        MappingJobDsl.TargetTableSpec t5a = new MappingJobDsl.TargetTableSpec();
        t5a.setTargetId("tgt_1");
        t5a.setSchema("PUBLIC");
        t5a.setTable("TGT_MN_A");
        t5a.getFieldMappings().add(directFm("ID", "t0.CUST_ID", null, null, "ERROR"));
        t5a.getFieldMappings().add(directFm("CUST_NAME", "t0.CUST_NAME", null, null, "ERROR"));
        MappingJobDsl.TargetTableSpec t5b = new MappingJobDsl.TargetTableSpec();
        t5b.setTargetId("tgt_2");
        t5b.setSchema("PUBLIC");
        t5b.setTable("TGT_MN_B");
        t5b.getFieldMappings().add(directFm("ID", "t1.ORG_ID", null, null, "ERROR"));
        t5b.getFieldMappings().add(directFm("ORG_TITLE", "t1.ORG_TITLE", null, null, "ERROR"));
        dsl5.setTargets(Arrays.asList(t5a, t5b));
        MigMappingJob job5 = saveJob(env.srcProj.getId(), "RT_MTON", "回环M对N任务", dsl5, Collections.<String>emptyList());

        // Export all 5 jobs to .xlsx
        ExcelMappingService.ExcelBinaryResult exported = excelMappingService.exportJobsToExcel(
                env.srcProj.getId(),
                Arrays.asList(job1.getId(), job2.getId(), job3.getId(), job4.getId(), job5.getId()),
                true);
        Assertions.assertEquals(5, exported.getJobCount());

        // Also test single-job export
        ExcelMappingService.ExcelBinaryResult singleExport = excelMappingService.exportJobToExcel(job2.getId());
        Assertions.assertEquals(1, singleExport.getJobCount());

        // Preview exported workbook against tgtProj (live DB preflight!)
        MockMultipartFile upload = new MockMultipartFile(
                "file", exported.getFileName(),
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                exported.getBytes());
        ExcelMappingService.ExcelImportPreviewResult preview =
                excelMappingService.previewExcelImport(env.tgtProj.getId(), upload);

        Assertions.assertEquals(5, preview.getTotalJobs());
        Assertions.assertEquals(5, preview.getReadyJobs(), "All 5 round-trip jobs must be READY; issues=" + preview.getJobs());
        Assertions.assertEquals(0, preview.getErrorJobs());
        Assertions.assertEquals(1, preview.getParsedDictCount());
        Assertions.assertEquals("RT_STATUS_DICT", preview.getDicts().get(0).getDictCode());

        Map<String, ExcelMappingService.ExcelPreviewJobItem> byCode = new HashMap<String, ExcelMappingService.ExcelPreviewJobItem>();
        for (ExcelMappingService.ExcelPreviewJobItem ji : preview.getJobs()) {
            byCode.put(ji.getJobCode(), ji);
        }
        Assertions.assertEquals("ONE_TO_ONE", byCode.get("RT_1TO1").getMappingType());
        Assertions.assertEquals("N_TO_ONE", byCode.get("RT_JOIN").getMappingType());
        Assertions.assertEquals("N_TO_ONE", byCode.get("RT_UNION").getMappingType());
        Assertions.assertEquals("ONE_TO_N", byCode.get("RT_1TON").getMappingType());
        Assertions.assertEquals("M_TO_N", byCode.get("RT_MTON").getMappingType());

        // Commit into tgtProj
        ExcelMappingService.ExcelImportCommitReq commitReq = buildCommitReq(preview, "RENAME", true, true);
        ExcelMappingService.ExcelImportCommitResult commitRes =
                excelMappingService.commitExcelImport(env.tgtProj.getId(), commitReq);

        Assertions.assertEquals(5, commitRes.getCreatedCount());
        Assertions.assertEquals(0, commitRes.getDraftCount());
        Assertions.assertEquals(0, commitRes.getFailedCount());
        Assertions.assertEquals(1, commitRes.getImportedDictsCount());

        // Verify persisted DSL fidelity for UNION & 1:N explode/idMap/pkStrategy
        List<MigMappingJob> persisted = mappingJobService.listByProject(env.tgtProj.getId());
        Assertions.assertEquals(5, persisted.size());
        Map<String, MappingJobDsl> persistedDsls = new HashMap<String, MappingJobDsl>();
        for (MigMappingJob mj : persisted) {
            Assertions.assertEquals(1, mj.getEnabled().intValue());
            persistedDsls.put(mj.getJobCode(), mappingJobService.parseDsl(mj.getDslJson()));
        }

        MappingJobDsl pUnion = persistedDsls.get("RT_UNION");
        Assertions.assertEquals("UNION", pUnion.getSource().getMode());
        Assertions.assertEquals(2, pUnion.getSource().getUnionSources().size());
        Assertions.assertEquals(4, pUnion.getSource().getUnionColumns().size());
        Assertions.assertTrue(pUnion.getSource().getUnionColumns().get(2).isAutoCast());
        Assertions.assertEquals("CONST", pUnion.getSource().getUnionColumns().get(2).getCells().get(0).getKind());
        Assertions.assertEquals("2024", pUnion.getSource().getUnionColumns().get(2).getCells().get(0).getValue());
        Assertions.assertEquals("NULL", pUnion.getSource().getUnionColumns().get(3).getCells().get(0).getKind());

        MappingJobDsl p1ToN = persistedDsls.get("RT_1TON");
        Assertions.assertEquals(2, p1ToN.getTargets().size());
        Assertions.assertTrue(p1ToN.getIdMappingOutput().isEnabled());
        Assertions.assertEquals("CUST_DOMAIN", p1ToN.getIdMappingOutput().getDomain());
        Assertions.assertEquals("$ctx.newId", p1ToN.getIdMappingOutput().getNewKeyExpr());
        Assertions.assertEquals("EXPR", p1ToN.getTargets().get(0).getPkStrategy().getMode());
        Assertions.assertEquals("ID", p1ToN.getTargets().get(0).getPkStrategy().getPkColumn());
        Assertions.assertEquals(2000, p1ToN.getTargets().get(0).getWriteStrategy().getBatchSize());
        Assertions.assertTrue(p1ToN.getTargets().get(1).getRowExplode().isEnabled());
        Assertions.assertEquals("SPLIT_STR", p1ToN.getTargets().get(1).getRowExplode().getMode());
        Assertions.assertEquals("tag", p1ToN.getTargets().get(1).getRowExplode().getItemAlias());
    }

    @Test
    void testAutoHealingShorthandSkipAndDraftOnError() throws Exception {
        TestEnv env = setupLiveH2Env("HEAL");

        // Build a custom hand-crafted workbook exercising:
        // 1) Single-job shorthand (blank jobCode in Sheets 2/3, blank targetTable in Sheet 2)
        // 2) Lower-case table/column names auto-aligned to DB UPPERCASE
        // 3) JOIN bare column 'org_title' auto-prefixed to 't1.ORG_TITLE'
        // 4) SKIP / 忽略 row filtered out & counted in skippedFieldCount
        byte[] healBytes = buildCustomWorkbook(
                new String[][]{
                        {"HEAL_JOB", "自动修复测试任务", "JOIN", "src_cust", "t0", "", "", "tgt_order", "AUTO", "NONE", "", ""}
                },
                new String[][]{
                        {"", "", "id", "", "", "DIRECT", "t0.cust_id", "", "", "", "", "", "ERROR", "", ""},
                        {"", "", "org_title", "", "", "DIRECT", "org_title", "", "", "", "TRIM", "", "ERROR", "", ""},
                        {"", "", "status_new", "", "", "CONST", "", "", "OK", "", "", "", "ERROR", "", ""},
                        {"", "", "ignored_col", "", "", "忽略", "t0.old_memo", "", "", "", "", "", "ERROR", "", ""}
                },
                new String[][]{
                        {"", "JOIN", "src_org", "t1", "LEFT_JOIN", "t0.ORG_ID = t1.ORG_ID", ""}
                },
                new String[0][],
                new String[0][]
        );

        MockMultipartFile fHeal = new MockMultipartFile("file", "heal.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", healBytes);
        ExcelMappingService.ExcelImportPreviewResult preHeal =
                excelMappingService.previewExcelImport(env.srcProj.getId(), fHeal);

        Assertions.assertEquals(1, preHeal.getTotalJobs());
        Assertions.assertEquals(1, preHeal.getReadyJobs(), "Auto-healed job should be READY; issues=" + preHeal.getJobs().get(0).getIssues());
        ExcelMappingService.ExcelPreviewJobItem healed = preHeal.getJobs().get(0);
        Assertions.assertEquals(3, healed.getFieldCount());
        Assertions.assertEquals(1, healed.getSkippedFieldCount());
        Assertions.assertFalse(healed.getAutoFixes().isEmpty());
        Assertions.assertEquals("SRC_CUST", healed.getDsl().getSource().getBaseTable().getTable());
        Assertions.assertEquals("TGT_ORDER", healed.getDsl().getTargets().get(0).getTable());
        Assertions.assertEquals("t1.ORG_TITLE", healed.getDsl().getTargets().get(0).getFieldMappings().get(1).getSourceCol());

        // Now test invalid expression -> status=ERROR -> allowDraftOnError=false fails, allowDraftOnError=true saves as enabled=0 draft!
        byte[] badExprBytes = buildCustomWorkbook(
                new String[][]{
                        {"BAD_EXPR_JOB", "语法错误草稿任务", "SINGLE", "SRC_CUST", "t0", "", "", "TGT_CUST", "AUTO", "NONE", "", ""}
                },
                new String[][]{
                        {"BAD_EXPR_JOB", "TGT_CUST", "ID", "", "", "DIRECT", "t0.CUST_ID", "", "", "", "", "", "ERROR", "", ""},
                        {"BAD_EXPR_JOB", "TGT_CUST", "CUST_NAME", "", "", "EXPR", "", "", "concat(t0.CUST_NAME, ", "", "", "", "ERROR", "", ""}
                },
                new String[0][],
                new String[0][],
                new String[0][]
        );

        MockMultipartFile fBad = new MockMultipartFile("file", "bad.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", badExprBytes);
        ExcelMappingService.ExcelImportPreviewResult preBad =
                excelMappingService.previewExcelImport(env.srcProj.getId(), fBad);
        Assertions.assertEquals(1, preBad.getErrorJobs());
        Assertions.assertEquals("ERROR", preBad.getJobs().get(0).getStatus());
        Assertions.assertTrue(preBad.getJobs().get(0).getIssues().stream()
                .anyMatch(i -> "ERROR".equals(i.getSeverity()) && Integer.valueOf(3).equals(i.getRow())));

        // Commit with allowDraftOnError = false -> failedCount = 1
        ExcelMappingService.ExcelImportCommitResult failRes = excelMappingService.commitExcelImport(
                env.srcProj.getId(), buildCommitReq(preBad, "RENAME", true, false));
        Assertions.assertEquals(1, failRes.getFailedCount());
        Assertions.assertEquals(0, failRes.getDraftCount());
        Assertions.assertFalse(failRes.getErrors().isEmpty());

        // Commit with allowDraftOnError = true -> saved with enabled = 0!
        ExcelMappingService.ExcelImportCommitResult draftRes = excelMappingService.commitExcelImport(
                env.srcProj.getId(), buildCommitReq(preBad, "RENAME", true, true));
        Assertions.assertEquals(1, draftRes.getDraftCount());
        Assertions.assertEquals(0, draftRes.getFailedCount());
        Assertions.assertEquals(Collections.singletonList("BAD_EXPR_JOB"), draftRes.getDraftJobCodes());

        List<MigMappingJob> savedList = mappingJobService.listByProject(env.srcProj.getId());
        Assertions.assertEquals(1, savedList.size());
        Assertions.assertEquals(0, savedList.get(0).getEnabled().intValue());
    }

    @Test
    void testConflictStrategiesAndSheet5DictAutoImport() throws Exception {
        TestEnv env = setupLiveH2Env("CONF");

        byte[] bytes = buildCustomWorkbook(
                new String[][]{
                        {"CONF_A", "冲突任务A", "SINGLE", "SRC_CUST", "t0", "", "", "TGT_CUST", "AUTO", "NONE", "", ""},
                        {"CONF_B", "冲突任务B", "SINGLE", "SRC_CUST", "t0", "", "", "TGT_ORDER", "AUTO", "NONE", "CONF_A", ""}
                },
                new String[][]{
                        {"CONF_A", "TGT_CUST", "ID", "", "", "DIRECT", "t0.CUST_ID", "", "", "", "", "", "ERROR", "", ""},
                        {"CONF_A", "TGT_CUST", "CUST_NAME", "", "", "DIRECT", "t0.CUST_NAME", "", "", "", "", "", "ERROR", "", ""},
                        {"CONF_B", "TGT_ORDER", "ID", "", "", "DIRECT", "t0.CUST_ID", "", "", "", "", "", "ERROR", "", ""},
                        {"CONF_B", "TGT_ORDER", "STATUS_NEW", "", "", "DICT", "t0.STATUS_CD", "", "", "CONF_NEW_DICT", "", "", "ERROR", "", ""}
                },
                new String[0][],
                new String[0][],
                new String[][]{
                        {"CONF_NEW_DICT", "冲突测试字典_" + System.nanoTime(), "1", "ACTIVE", "正常"},
                        {"CONF_NEW_DICT", "", "0", "CLOSED", "关闭"}
                }
        );

        MockMultipartFile file = new MockMultipartFile("file", "conf.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", bytes);

        // 1. Fresh import -> creates 2 jobs + 1 dict
        ExcelMappingService.ExcelImportPreviewResult pre1 =
                excelMappingService.previewExcelImport(env.srcProj.getId(), file);
        Assertions.assertEquals(2, pre1.getReadyJobs());
        Assertions.assertEquals(1, pre1.getParsedDictCount());
        Assertions.assertFalse(pre1.getJobs().get(0).isConflict());

        ExcelMappingService.ExcelImportCommitResult res1 =
                excelMappingService.commitExcelImport(env.srcProj.getId(), buildCommitReq(pre1, "RENAME", true, true));
        Assertions.assertEquals(2, res1.getCreatedCount());
        Assertions.assertEquals(1, res1.getImportedDictsCount());

        // 2. Preview again -> detects conflicts on both jobs
        ExcelMappingService.ExcelImportPreviewResult pre2 =
                excelMappingService.previewExcelImport(env.srcProj.getId(), file);
        Assertions.assertTrue(pre2.getJobs().get(0).isConflict());
        Assertions.assertTrue(pre2.getJobs().get(1).isConflict());
        Assertions.assertEquals(2, pre2.getWarningJobs());

        // 3. Commit with SKIP -> skips both, does not duplicate dict
        ExcelMappingService.ExcelImportCommitResult resSkip =
                excelMappingService.commitExcelImport(env.srcProj.getId(), buildCommitReq(pre2, "SKIP", true, true));
        Assertions.assertEquals(2, resSkip.getSkippedCount());
        Assertions.assertEquals(0, resSkip.getCreatedCount());
        Assertions.assertEquals(0, resSkip.getImportedDictsCount());

        // 4. Commit with OVERWRITE -> overwrites both & bumps version to 2
        ExcelMappingService.ExcelImportCommitResult resOverwrite =
                excelMappingService.commitExcelImport(env.srcProj.getId(), buildCommitReq(pre2, "OVERWRITE", true, true));
        Assertions.assertEquals(2, resOverwrite.getOverwrittenCount());
        Assertions.assertEquals(0, resOverwrite.getCreatedCount());
        List<MigMappingJob> afterOverwrite = mappingJobService.listByProject(env.srcProj.getId());
        Assertions.assertEquals(2, afterOverwrite.size());
        for (MigMappingJob j : afterOverwrite) {
            Assertions.assertEquals(2, j.getVersion().intValue());
        }

        // 5. Commit with RENAME -> creates CONF_A_2 & CONF_B_2 with remapped dependsOn=[CONF_A_2]
        ExcelMappingService.ExcelImportCommitResult resRename =
                excelMappingService.commitExcelImport(env.srcProj.getId(), buildCommitReq(pre2, "RENAME", true, true));
        Assertions.assertEquals(2, resRename.getCreatedCount());
        Assertions.assertTrue(resRename.getCreatedJobCodes().contains("CONF_A_2"));
        Assertions.assertTrue(resRename.getCreatedJobCodes().contains("CONF_B_2"));
        List<MigMappingJob> all4 = mappingJobService.listByProject(env.srcProj.getId());
        Assertions.assertEquals(4, all4.size());
        MigMappingJob renamedB = null;
        for (MigMappingJob j : all4) {
            if ("CONF_B_2".equals(j.getJobCode())) {
                renamedB = j;
                break;
            }
        }
        Assertions.assertNotNull(renamedB);
        MappingJobDsl renamedBDsl = mappingJobService.parseDsl(renamedB.getDslJson());
        Assertions.assertEquals(Collections.singletonList("CONF_A_2"), renamedBDsl.getDependsOn());
    }

    @Test
    void testGenerateAiPromptKitWithLiveMetadataAndZeroRowData() throws Exception {
        TestEnv env = setupLiveH2Env("AIKIT");

        DictService.DictGroupVo dict = new DictService.DictGroupVo();
        dict.setProjectId(env.srcProj.getId());
        dict.setDictCode("AI_DICT_CERT");
        dict.setDictName("证件类型码表_" + System.nanoTime());
        MigDictItem item = new MigDictItem();
        item.setSourceVal("01");
        item.setTargetVal("ID_CARD");
        dict.setItems(Collections.singletonList(item));
        dictService.saveGroup(dict);

        ExcelMappingService.ExcelAiPromptKitReq req = new ExcelMappingService.ExcelAiPromptKitReq();
        req.setSourceTables(Arrays.asList("SRC_CUST", "SRC_ORG"));
        req.setTargetTables(Collections.singletonList("TGT_CUST"));
        req.setMappingScenario("N_TO_ONE_JOIN");
        req.setIncludeDicts(true);
        req.setExtraNotes("仅迁移启用状态客户，名称必须去空格");

        ExcelMappingService.ExcelAiPromptKitResult res =
                excelMappingService.generateAiPromptKit(env.srcProj.getId(), req);

        Assertions.assertEquals(2, res.getSourceTableCount());
        Assertions.assertEquals(1, res.getTargetTableCount());
        Assertions.assertTrue(res.getDictCount() >= 1);
        Assertions.assertTrue(res.getSuggestedFileName().endsWith(".md"));

        String md = res.getPromptMarkdown();
        Assertions.assertTrue(md.contains("SRC_CUST"));
        Assertions.assertTrue(md.contains("SRC_ORG"));
        Assertions.assertTrue(md.contains("TGT_CUST"));
        Assertions.assertTrue(md.contains("老客户主表"));
        Assertions.assertTrue(md.contains("客户全称"));
        Assertions.assertTrue(md.contains("AI_DICT_CERT"));
        Assertions.assertTrue(md.contains("targetRow"));
        Assertions.assertTrue(md.contains("targetSql"));
        Assertions.assertTrue(md.contains("seqNext"));
        Assertions.assertTrue(md.contains("idLookup"));
        Assertions.assertTrue(md.contains("$ctx"));
        Assertions.assertTrue(md.contains("openpyxl"));
        Assertions.assertTrue(md.contains("仅迁移启用状态客户"));

        // Verify ZERO business row data ever leaked into schema summary or prompt
        Assertions.assertFalse(md.contains("SENSITIVE_SECRET_ROW_DATA_999"));
        Assertions.assertFalse(res.getSchemaSummaryMarkdown().contains("SENSITIVE_SECRET_ROW_DATA_999"));
    }

    @Test
    void testReadOnlySqlSecurityValidationAndBlockingEvenWithAllowDraft() throws Exception {
        TestEnv env = setupLiveH2Env("SQLSEC");

        // 1) Malicious CUSTOM_SQL, WHERE, JOIN ON, and targetRow DML -> ALL flagged ERROR in preview
        //    AND blocked at commit EVEN WHEN allowDraftOnError=true!
        // 2) Legitimate SQL containing string literal 'DELETE' -> PASSES as READY!
        byte[] bytes = buildCustomWorkbook(
                new String[][]{
                        {"SEC_CUSTOM_BAD", "恶意CustomSQL", "CUSTOM_SQL", "", "t0", "", "SELECT * FROM SRC_CUST; DROP TABLE SRC_CUST", "TGT_CUST", "AUTO", "NONE", "", ""},
                        {"SEC_WHERE_BAD", "恶意WHERE", "SINGLE", "SRC_CUST", "t0", "1=1; DROP TABLE SRC_CUST", "", "TGT_CUST", "AUTO", "NONE", "", ""},
                        {"SEC_JOIN_BAD", "恶意JOIN_ON", "JOIN", "SRC_CUST", "t0", "", "", "TGT_ORDER", "AUTO", "NONE", "", ""},
                        {"SEC_TARGETROW_BAD", "恶意targetRow", "SINGLE", "SRC_CUST", "t0", "", "", "TGT_CUST", "AUTO", "NONE", "", ""},
                        {"SEC_LITERAL_OK", "合法字面量DELETE", "SINGLE", "SRC_CUST", "t0", "t0.STATUS_CD != 'DELETE'", "", "TGT_CUST", "AUTO", "NONE", "", ""}
                },
                new String[][]{
                        {"SEC_CUSTOM_BAD", "TGT_CUST", "ID", "", "", "DIRECT", "CUST_ID", "", "", "", "", "", "ERROR", "", ""},
                        {"SEC_WHERE_BAD", "TGT_CUST", "ID", "", "", "DIRECT", "t0.CUST_ID", "", "", "", "", "", "ERROR", "", ""},
                        {"SEC_JOIN_BAD", "TGT_ORDER", "ID", "", "", "DIRECT", "t0.CUST_ID", "", "", "", "", "", "ERROR", "", ""},
                        {"SEC_TARGETROW_BAD", "TGT_CUST", "ID", "", "", "DIRECT", "t0.CUST_ID", "", "", "", "", "", "ERROR", "", ""},
                        {"SEC_TARGETROW_BAD", "TGT_CUST", "CUST_NAME", "", "", "EXPR", "", "", "targetSql('DELETE FROM TGT_CUST WHERE ID = ?', t0.CUST_ID)", "", "", "", "ERROR", "", ""},
                        {"SEC_LITERAL_OK", "TGT_CUST", "ID", "", "", "DIRECT", "t0.CUST_ID", "", "", "", "", "", "ERROR", "", ""},
                        {"SEC_LITERAL_OK", "TGT_CUST", "CUST_NAME", "", "", "DIRECT", "t0.CUST_NAME", "", "", "", "", "", "ERROR", "", ""}
                },
                new String[][]{
                        {"SEC_JOIN_BAD", "JOIN", "SRC_ORG", "t1", "LEFT_JOIN", "t0.ORG_ID = t1.ORG_ID; DELETE FROM SRC_ORG", ""}
                },
                new String[][]{
                        {"SEC_TARGETROW_BAD", "CTX_VAR", "badRow", "targetRow('UPDATE TGT_CUST SET CUST_NAME = 1 WHERE ID = ?', t0.CUST_ID)", ""}
                },
                new String[0][]
        );

        MockMultipartFile file = new MockMultipartFile("file", "sec.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", bytes);
        ExcelMappingService.ExcelImportPreviewResult preview =
                excelMappingService.previewExcelImport(env.srcProj.getId(), file);

        Assertions.assertEquals(5, preview.getTotalJobs());
        Assertions.assertEquals(4, preview.getErrorJobs(), "All 4 malicious SQL jobs must be ERROR");
        Assertions.assertEquals(1, preview.getReadyJobs(), "Legitimate string literal 'DELETE' must be READY");

        // Commit ALL 5 with allowDraftOnError = true -> 4 malicious jobs MUST be hard-blocked (failedCount=4, draftCount=0),
        // while the 1 clean job succeeds (createdCount=1)!
        ExcelMappingService.ExcelImportCommitResult commitRes =
                excelMappingService.commitExcelImport(env.srcProj.getId(), buildCommitReq(preview, "RENAME", true, true));
        Assertions.assertEquals(1, commitRes.getCreatedCount());
        Assertions.assertEquals(0, commitRes.getDraftCount());
        Assertions.assertEquals(4, commitRes.getFailedCount());
        Assertions.assertTrue(commitRes.getCreatedJobCodes().contains("SEC_LITERAL_OK"));
    }

    @Test
    void testFileFormatAndZipBombSecurityGuards() throws Exception {
        TestEnv env = setupLiveH2Env("ZIPSEC");

        // 1) Reject .xlsm macro workbook
        MockMultipartFile xlsm = new MockMultipartFile("file", "macro.xlsm",
                "application/vnd.ms-excel.sheet.macroEnabled.12", new byte[]{0x50, 0x4B, 0x03, 0x04});
        Assertions.assertThrows(BizException.class, () -> excelMappingService.previewExcelImport(env.srcProj.getId(), xlsm));

        // 2) Reject plain text renamed .xlsx
        MockMultipartFile fake = new MockMultipartFile("file", "fake.xlsx",
                "application/octet-stream", "not a zip file".getBytes("UTF-8"));
        Assertions.assertThrows(BizException.class, () -> excelMappingService.previewExcelImport(env.srcProj.getId(), fake));

        // 3) Reject ZIP archive exceeding MAX_ZIP_ENTRIES (> 200 entries)
        ByteArrayOutputStream manyEntriesZip = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(manyEntriesZip)) {
            for (int i = 0; i < 205; i++) {
                zos.putNextEntry(new ZipEntry("entry_" + i + ".xml"));
                zos.write("<x/>".getBytes("UTF-8"));
                zos.closeEntry();
            }
        }
        MockMultipartFile bombEntries = new MockMultipartFile("file", "many_entries.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", manyEntriesZip.toByteArray());
        Assertions.assertThrows(BizException.class, () -> excelMappingService.previewExcelImport(env.srcProj.getId(), bombEntries));

        // 4) Reject high-inflation zip bomb (> 1MB of zeros compressed into a few KB)
        ByteArrayOutputStream zeroBomb = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(zeroBomb)) {
            zos.putNextEntry(new ZipEntry("xl/sheet1.xml"));
            byte[] chunk = new byte[65536];
            for (int i = 0; i < 32; i++) { // 2 MB of zeros -> compresses to ~2KB (< 0.01 inflate ratio)
                zos.write(chunk);
            }
            zos.closeEntry();
        }
        MockMultipartFile bombRatio = new MockMultipartFile("file", "bomb.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", zeroBomb.toByteArray());
        Assertions.assertThrows(BizException.class, () -> excelMappingService.previewExcelImport(env.srcProj.getId(), bombRatio));
    }

    @Test
    void testEscapingRoundTripLayoutPreservationGlobalDictAndCycles() throws Exception {
        TestEnv env = setupLiveH2Env("EDGE");

        // 1) Create a GLOBAL dict (projectId = null) and verify re-importing it from Excel does NOT duplicate it
        DictService.DictGroupVo globalDict = new DictService.DictGroupVo();
        globalDict.setProjectId(null);
        globalDict.setDictCode("GLOBAL_SHARED_STATUS");
        globalDict.setDictName("全局共享状态码_" + System.nanoTime());
        MigDictItem gItem = new MigDictItem();
        gItem.setSourceVal("1");
        gItem.setTargetVal("ON");
        globalDict.setItems(Collections.singletonList(gItem));
        dictService.saveGroup(globalDict);
        int dictsBefore = dictService.listGroups(env.tgtProj.getId()).size();

        // 2) Create a job with:
        //    - rowExplode delimiters containing ':', ';', and fullwidth '；'
        //    - UNION_COL CONST values containing '|' and '\'
        //    - saved uiLayoutJson coordinates
        MappingJobDsl dslExplode = new MappingJobDsl();
        dslExplode.getSource().setMode("SINGLE");
        MappingJobDsl.TableRef b = new MappingJobDsl.TableRef();
        b.setAlias("t0");
        b.setSchema("PUBLIC");
        b.setTable("SRC_CUST");
        dslExplode.getSource().setBaseTable(b);
        MappingJobDsl.TargetTableSpec tExp = new MappingJobDsl.TargetTableSpec();
        tExp.setTargetId("tgt_1");
        tExp.setSchema("PUBLIC");
        tExp.setTable("TGT_CUST_TAG");
        MappingJobDsl.RowExplodeSpec exp = new MappingJobDsl.RowExplodeSpec();
        exp.setEnabled(true);
        exp.setMode("SPLIT_STR");
        exp.setSourceCols(Collections.singletonList("t0.TAGS"));
        exp.setDelimiter(":;；%");
        exp.setItemAlias("tok");
        exp.setSkipEmpty(true);
        tExp.setRowExplode(exp);
        tExp.getFieldMappings().add(exprFm("TAG_ID", "snowflake()"));
        tExp.getFieldMappings().add(directFm("CUST_ID", "t0.CUST_ID", null, null, "ERROR"));
        MappingJobDsl.FieldMappingSpec dictFm = new MappingJobDsl.FieldMappingSpec();
        dictFm.setTargetCol("TAG_NAME");
        dictFm.setMode("DICT");
        dictFm.setSourceCol("t0.STATUS_CD");
        dictFm.setDictCode("GLOBAL_SHARED_STATUS");
        tExp.getFieldMappings().add(dictFm);
        dslExplode.setTargets(Collections.singletonList(tExp));

        MappingJobDsl dslUnionEsc = new MappingJobDsl();
        dslUnionEsc.getSource().setMode("UNION");
        MappingJobDsl.UnionSourceSpec u1 = new MappingJobDsl.UnionSourceSpec();
        u1.setSchema("PUBLIC");
        u1.setTable("SRC_LOG_24");
        MappingJobDsl.UnionSourceSpec u2 = new MappingJobDsl.UnionSourceSpec();
        u2.setSchema("PUBLIC");
        u2.setTable("SRC_LOG_25");
        dslUnionEsc.getSource().setUnionSources(Arrays.asList(u1, u2));
        dslUnionEsc.getSource().setUnionColumns(Arrays.asList(
                unionCol("LOG_ID", "NUMBER", false, cell("COLUMN", "id"), cell("COLUMN", "log_id")),
                unionCol("SRC_TAG", "STRING", false, cell("CONST", "A|B\\C"), cell("CONST", "D\\|E"))
        ));
        MappingJobDsl.TargetTableSpec tUn = new MappingJobDsl.TargetTableSpec();
        tUn.setTargetId("tgt_1");
        tUn.setSchema("PUBLIC");
        tUn.setTable("TGT_LOG");
        tUn.getFieldMappings().add(directFm("LOG_ID", "LOG_ID", null, null, "ERROR"));
        tUn.getFieldMappings().add(directFm("CONTENT", "SRC_TAG", null, null, "ERROR"));
        dslUnionEsc.setTargets(Collections.singletonList(tUn));

        MigMappingJob jExp = saveJob(env.srcProj.getId(), "EDGE_EXP", "拆行转义任务", dslExplode, Collections.<String>emptyList());
        MigMappingJob jUn = saveJob(env.srcProj.getId(), "EDGE_UNION", "UNION转义任务", dslUnionEsc, Collections.singletonList("edge_exp"));

        // Export & import into tgtProj
        ExcelMappingService.ExcelBinaryResult exported = excelMappingService.exportJobsToExcel(
                env.srcProj.getId(), Arrays.asList(jExp.getId(), jUn.getId()), true);
        MockMultipartFile upload = new MockMultipartFile("file", exported.getFileName(),
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", exported.getBytes());
        ExcelMappingService.ExcelImportPreviewResult pre =
                excelMappingService.previewExcelImport(env.tgtProj.getId(), upload);
        Assertions.assertEquals(2, pre.getReadyJobs(), "Both edge jobs must be READY; issues=" + pre.getJobs());

        // Commit into tgtProj: global dict MUST NOT be duplicated!
        ExcelMappingService.ExcelImportCommitResult c1 =
                excelMappingService.commitExcelImport(env.tgtProj.getId(), buildCommitReq(pre, "RENAME", true, true));
        Assertions.assertEquals(2, c1.getCreatedCount());
        Assertions.assertEquals(0, c1.getImportedDictsCount(), "Existing GLOBAL dict must not be duplicated");
        Assertions.assertEquals(dictsBefore, dictService.listGroups(env.tgtProj.getId()).size());

        // Verify escaped delimiter ':;；%' and escaped UNION CONST 'A|B\C' & 'D\|E' survived round-trip losslessly
        List<MigMappingJob> tgtJobs = mappingJobService.listByProject(env.tgtProj.getId());
        Map<String, MigMappingJob> tgtByCode = new HashMap<String, MigMappingJob>();
        for (MigMappingJob j : tgtJobs) tgtByCode.put(j.getJobCode(), j);

        MappingJobDsl pExp = mappingJobService.parseDsl(tgtByCode.get("EDGE_EXP").getDslJson());
        Assertions.assertEquals(":;；%", pExp.getTargets().get(0).getRowExplode().getDelimiter());

        MappingJobDsl pUn = mappingJobService.parseDsl(tgtByCode.get("EDGE_UNION").getDslJson());
        Assertions.assertEquals("A|B\\C", pUn.getSource().getUnionColumns().get(1).getCells().get(0).getValue());
        Assertions.assertEquals("D\\|E", pUn.getSource().getUnionColumns().get(1).getCells().get(1).getValue());
        // Live-DB column case alignment on UNION_COL cells ('id' -> 'ID', 'log_id' -> 'LOG_ID')
        Assertions.assertEquals("ID", pUn.getSource().getUnionColumns().get(0).getCells().get(0).getValue());
        Assertions.assertEquals("LOG_ID", pUn.getSource().getUnionColumns().get(0).getCells().get(1).getValue());

        // 3) Save custom DAG layout coordinates on EDGE_EXP, then OVERWRITE -> verify uiLayoutJson is PRESERVED!
        String savedLayout = "{\"x\":320,\"y\":180}";
        MappingJobService.BatchLayoutItem layoutItem = new MappingJobService.BatchLayoutItem();
        layoutItem.setId(tgtByCode.get("EDGE_EXP").getId());
        layoutItem.setUiLayoutJson(savedLayout);
        mappingJobService.batchUpdateLayout(env.tgtProj.getId(), Collections.singletonList(layoutItem));

        ExcelMappingService.ExcelImportCommitResult cOverwrite =
                excelMappingService.commitExcelImport(env.tgtProj.getId(), buildCommitReq(pre, "OVERWRITE", true, true));
        Assertions.assertEquals(2, cOverwrite.getOverwrittenCount());
        MigMappingJob afterOverwrite = mappingJobService.getById(tgtByCode.get("EDGE_EXP").getId());
        Assertions.assertEquals(savedLayout, afterOverwrite.getUiLayoutJson(), "OVERWRITE must preserve uiLayoutJson");

        // 4) Case-insensitive RENAME dependsOn remapping ('edge_exp' -> 'EDGE_EXP_2')
        ExcelMappingService.ExcelImportCommitResult cRename =
                excelMappingService.commitExcelImport(env.tgtProj.getId(), buildCommitReq(pre, "RENAME", true, true));
        Assertions.assertEquals(2, cRename.getCreatedCount());
        MigMappingJob renamedUnion = null;
        for (MigMappingJob j : mappingJobService.listByProject(env.tgtProj.getId())) {
            if ("EDGE_UNION_2".equals(j.getJobCode())) renamedUnion = j;
        }
        Assertions.assertNotNull(renamedUnion);
        MappingJobDsl renamedUnionDsl = mappingJobService.parseDsl(renamedUnion.getDslJson());
        Assertions.assertEquals(Collections.singletonList("EDGE_EXP_2"), renamedUnionDsl.getDependsOn());

        // 5) Preview cycle detection (CYC_A <-> CYC_B) + intentional whitespace CONST & large numeric formatting
        byte[] cycBytes = buildCustomWorkbook(
                new String[][]{
                        {"CYC_A", "循环A", "SINGLE", "SRC_CUST", "t0", "", "", "TGT_CUST", "AUTO", "NONE", "CYC_B", ""},
                        {"CYC_B", "循环B", "SINGLE", "SRC_CUST", "t0", "", "", "TGT_CUST", "AUTO", "NONE", "CYC_A", ""}
                },
                new String[][]{
                        {"CYC_A", "TGT_CUST", "ID", "", "", "DIRECT", "t0.CUST_ID", "", "", "", "", "", "ERROR", "", ""},
                        {"CYC_A", "TGT_CUST", "DATA_SRC", "", "", "CONST", "", "", " ", "", "", "", "ERROR", "", ""},
                        {"CYC_B", "TGT_CUST", "ID", "", "", "DIRECT", "t0.CUST_ID", "", "", "", "", "", "ERROR", "", ""}
                },
                new String[0][],
                new String[0][],
                new String[0][]
        );
        MockMultipartFile cycFile = new MockMultipartFile("file", "cyc.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", cycBytes);
        ExcelMappingService.ExcelImportPreviewResult cycPre =
                excelMappingService.previewExcelImport(env.srcProj.getId(), cycFile);
        Assertions.assertEquals(2, cycPre.getErrorJobs(), "Cyclic dependsOn must be flagged as ERROR in preview");
        Assertions.assertEquals(" ", cycPre.getJobs().get(0).getDsl().getTargets().get(0).getFieldMappings().get(1).getConstVal(),
                "Intentional single-space CONST must be preserved");
    }

    // ---- Helpers ----

    private MigMappingJob saveJob(Long projectId, String code, String name, MappingJobDsl dsl, List<String> deps) throws Exception {
        dsl.setJobCode(code);
        dsl.setJobName(name);
        dsl.setDependsOn(new ArrayList<String>(deps));
        MigMappingJob req = new MigMappingJob();
        req.setProjectId(projectId);
        req.setJobCode(code);
        req.setJobName(name);
        req.setEnabled(1);
        req.setDslJson(objectMapper.writeValueAsString(dsl));
        req.setDependsOnJson(objectMapper.writeValueAsString(deps));
        return mappingJobService.save(req, "test seed");
    }

    private static MappingJobDsl.FieldMappingSpec directFm(String tgt, String src, List<String> transforms,
                                                           String defVal, String exceed) {
        MappingJobDsl.FieldMappingSpec fm = new MappingJobDsl.FieldMappingSpec();
        fm.setTargetCol(tgt);
        fm.setMode("DIRECT");
        fm.setSourceCol(src);
        if (transforms != null) fm.setTransforms(new ArrayList<String>(transforms));
        fm.setDefaultVal(defVal);
        fm.setOnExceedLen(exceed);
        return fm;
    }

    private static MappingJobDsl.FieldMappingSpec constFm(String tgt, String val) {
        MappingJobDsl.FieldMappingSpec fm = new MappingJobDsl.FieldMappingSpec();
        fm.setTargetCol(tgt);
        fm.setMode("CONST");
        fm.setConstVal(val);
        return fm;
    }

    private static MappingJobDsl.FieldMappingSpec exprFm(String tgt, String expr) {
        MappingJobDsl.FieldMappingSpec fm = new MappingJobDsl.FieldMappingSpec();
        fm.setTargetCol(tgt);
        fm.setMode("EXPR");
        fm.setExpr(expr);
        return fm;
    }

    private static MappingJobDsl.UnionColumnSpec unionCol(String alias, String type, boolean autoCast,
                                                          MappingJobDsl.UnionCellSpec... cells) {
        MappingJobDsl.UnionColumnSpec uc = new MappingJobDsl.UnionColumnSpec();
        uc.setOutputAlias(alias);
        uc.setCanonicalType(type);
        uc.setAutoCast(autoCast);
        uc.setCells(Arrays.asList(cells));
        return uc;
    }

    private static MappingJobDsl.UnionCellSpec cell(String kind, String val) {
        MappingJobDsl.UnionCellSpec c = new MappingJobDsl.UnionCellSpec();
        c.setKind(kind);
        c.setValue(val);
        return c;
    }

    private static ExcelMappingService.ExcelImportCommitReq buildCommitReq(
            ExcelMappingService.ExcelImportPreviewResult preview,
            String conflictStrategy,
            boolean importDicts,
            boolean allowDraftOnError) {
        ExcelMappingService.ExcelImportCommitReq req = new ExcelMappingService.ExcelImportCommitReq();
        req.setConflictStrategy(conflictStrategy);
        req.setImportDicts(importDicts);
        req.setAllowDraftOnError(allowDraftOnError);
        req.setDicts(preview.getDicts());
        List<ExcelMappingService.ExcelCommitJobItem> items = new ArrayList<ExcelMappingService.ExcelCommitJobItem>();
        for (ExcelMappingService.ExcelPreviewJobItem pj : preview.getJobs()) {
            ExcelMappingService.ExcelCommitJobItem ci = new ExcelMappingService.ExcelCommitJobItem();
            ci.setJobCode(pj.getJobCode());
            ci.setJobName(pj.getJobName());
            ci.setDependsOn(pj.getDependsOn());
            ci.setDsl(pj.getDsl());
            ci.setHasErrors("ERROR".equalsIgnoreCase(pj.getStatus()));
            items.add(ci);
        }
        req.setJobs(items);
        return req;
    }

    private static byte[] buildCustomWorkbook(String[][] jobs, String[][] fields,
                                              String[][] sources, String[][] rules,
                                              String[][] dicts) throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook()) {
            writeSheet(wb, ExcelMappingService.SHEET_JOBS,
                    new String[]{"任务编号", "任务名称", "来源模式", "主源表", "主源表别名", "全局WHERE条件", "自定义SQL", "目标表清单", "写入模式", "清空目标表", "前置依赖任务", "备注/AI说明"},
                    jobs);
            writeSheet(wb, ExcelMappingService.SHEET_FIELDS,
                    new String[]{"任务编号", "目标表名", "目标字段名", "目标字段中文名", "目标字段类型", "映射方式", "来源字段", "来源字段中文名", "公式或常量值", "字典码表编码", "清洗规则", "默认值", "超长策略", "核对状态", "AI推理/业务说明"},
                    fields);
            writeSheet(wb, ExcelMappingService.SHEET_SOURCES,
                    new String[]{"任务编号", "配置类型", "表名", "别名或顺序", "关联方式", "ON条件或分支WHERE", "UNION列对齐映射"},
                    sources);
            writeSheet(wb, ExcelMappingService.SHEET_RULES,
                    new String[]{"任务编号", "规则类型", "作用对象", "主表达式/写入条件", "扩展配置"},
                    rules);
            writeSheet(wb, ExcelMappingService.SHEET_DICTS,
                    new String[]{"字典编码", "字典名称", "老库源值", "新库目标值", "说明"},
                    dicts);
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            wb.write(baos);
            return baos.toByteArray();
        }
    }

    private static void writeSheet(Workbook wb, String name, String[] headers, String[][] rows) {
        Sheet s = wb.createSheet(name);
        Row hr = s.createRow(0);
        for (int i = 0; i < headers.length; i++) {
            hr.createCell(i).setCellValue(headers[i]);
        }
        for (int r = 0; r < rows.length; r++) {
            Row row = s.createRow(r + 1);
            for (int c = 0; c < rows[r].length; c++) {
                row.createCell(c).setCellValue(rows[r][c] != null ? rows[r][c] : "");
            }
        }
    }
}
