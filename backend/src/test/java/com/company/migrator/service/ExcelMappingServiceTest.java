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
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DataFormat;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.util.CellRangeAddress;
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

        // 4) Reject high-inflation zip bomb (> 10MB of zeros compressed into ~12KB -> inflate ratio ~0.001 < 0.002)
        ByteArrayOutputStream zeroBomb = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(zeroBomb)) {
            zos.putNextEntry(new ZipEntry("xl/sheet1.xml"));
            byte[] chunk = new byte[65536];
            for (int i = 0; i < 192; i++) { // 12 MB of zeros -> compresses to ~12KB (< 0.002 inflate ratio & > 10MB)
                zos.write(chunk);
            }
            zos.closeEntry();
        }
        MockMultipartFile bombRatio = new MockMultipartFile("file", "bomb.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", zeroBomb.toByteArray());
        Assertions.assertThrows(BizException.class, () -> excelMappingService.previewExcelImport(env.srcProj.getId(), bombRatio));

        // 5) Accept realistic large 5000-row repetitive .xlsx (high compression ratio, < 10MB entry)
        List<String[]> fieldRows = new ArrayList<String[]>(5000);
        fieldRows.add(new String[]{"LARGE_JOB", "TGT_CUST", "ID", "", "", "DIRECT", "t0.CUST_ID", "", "", "", "", "", "ERROR", "已确认", "大表重复备注内容测试数据规范说明"});
        fieldRows.add(new String[]{"LARGE_JOB", "TGT_CUST", "CUST_NAME", "", "", "DIRECT", "t0.CUST_NAME", "", "", "", "TRIM", "", "ERROR", "已确认", "大表重复备注内容测试数据规范说明"});
        for (int i = 0; i < 4998; i++) {
            fieldRows.add(new String[]{"LARGE_JOB", "TGT_CUST", "SKIP_COL_" + i, "重复字段中文说明", "VARCHAR(128)",
                    "SKIP", "t0.OLD_MEMO", "重复老字段说明", "", "", "TRIM", "", "ERROR", "已确认",
                    "大表 5000 行高重复中文备注内容测试：该字段本期不迁移仅用于评审留痕与高压缩比回归校验"});
        }
        byte[] large5kBytes = buildCustomWorkbook(
                new String[][]{
                        {"LARGE_JOB", "五千行大表高重复回归任务", "SINGLE", "SRC_CUST", "t0", "", "", "TGT_CUST", "AUTO", "NONE", "", ""}
                },
                fieldRows.toArray(new String[fieldRows.size()][]),
                new String[0][],
                new String[0][],
                new String[0][]
        );
        MockMultipartFile large5kFile = new MockMultipartFile("file", "large_5000_rows.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", large5kBytes);
        ExcelMappingService.ExcelImportPreviewResult largePre =
                excelMappingService.previewExcelImport(env.srcProj.getId(), large5kFile);
        Assertions.assertEquals(1, largePre.getTotalJobs());
        Assertions.assertEquals(1, largePre.getReadyJobs(), "5000-row repetitive workbook must pass; issues=" + largePre.getJobs());
        Assertions.assertEquals(4998, largePre.getJobs().get(0).getSkippedFieldCount());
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

    @Test
    void testMergedCellsAndFormulaCellsStrictlyBlocked() throws Exception {
        TestEnv env = setupLiveH2Env("MRG_FRM");

        // 1) Merged cells in Sheet 2 -> globalIssues ERROR with sheet + coordinate A2:A3, job marked ERROR (not READY)
        byte[] mergedBytes;
        try (XSSFWorkbook wb = new XSSFWorkbook()) {
            writeSheet(wb, ExcelMappingService.SHEET_JOBS,
                    new String[]{"任务编号", "任务名称", "来源模式", "主源表", "主源表别名", "全局WHERE条件", "自定义SQL", "目标表清单", "写入模式", "清空目标表", "前置依赖任务", "备注/AI说明"},
                    new String[][]{{"MRG_JOB", "合并单元格任务", "SINGLE", "SRC_CUST", "t0", "", "", "TGT_CUST", "AUTO", "NONE", "", ""}});
            writeSheet(wb, ExcelMappingService.SHEET_FIELDS,
                    new String[]{"任务编号", "目标表名", "目标字段名", "目标字段中文名", "目标字段类型", "映射方式", "来源字段", "来源字段中文名", "公式或常量值", "字典码表编码", "清洗规则", "默认值", "超长策略", "核对状态", "AI推理/业务说明"},
                    new String[][]{
                            {"MRG_JOB", "TGT_CUST", "ID", "", "", "DIRECT", "t0.CUST_ID", "", "", "", "", "", "ERROR", "", ""},
                            {"MRG_JOB", "TGT_CUST", "CUST_NAME", "", "", "DIRECT", "t0.CUST_NAME", "", "", "", "", "", "ERROR", "", ""}
                    });
            wb.getSheet(ExcelMappingService.SHEET_FIELDS).addMergedRegion(new CellRangeAddress(1, 2, 0, 0)); // A2:A3
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            wb.write(baos);
            mergedBytes = baos.toByteArray();
        }
        ExcelMappingService.ExcelImportPreviewResult mrgPre = excelMappingService.previewExcelImport(
                env.srcProj.getId(),
                new MockMultipartFile("file", "merged.xlsx",
                        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", mergedBytes));
        Assertions.assertEquals(0, mrgPre.getReadyJobs(), "Merged cells must block READY");
        Assertions.assertEquals(1, mrgPre.getErrorJobs());
        Assertions.assertTrue(mrgPre.getGlobalIssues().stream().anyMatch(
                i -> "ERROR".equals(i.getSeverity())
                        && ExcelMappingService.SHEET_FIELDS.equals(i.getSheet())
                        && i.getMessage() != null && i.getMessage().contains("A2:A3")),
                "globalIssues must record exact sheet & A2:A3 coordinate: " + mrgPre.getGlobalIssues());

        // 2) Formula cell in Sheet 2 -> strict ERROR with exact sheet + row + col, NOT silently reading cached '0'/''
        byte[] formulaBytes;
        try (XSSFWorkbook wb = new XSSFWorkbook()) {
            writeSheet(wb, ExcelMappingService.SHEET_JOBS,
                    new String[]{"任务编号", "任务名称", "来源模式", "主源表", "主源表别名", "全局WHERE条件", "自定义SQL", "目标表清单", "写入模式", "清空目标表", "前置依赖任务", "备注/AI说明"},
                    new String[][]{{"FRM_JOB", "公式单元格任务", "SINGLE", "SRC_CUST", "t0", "", "", "TGT_CUST", "AUTO", "NONE", "", ""}});
            writeSheet(wb, ExcelMappingService.SHEET_FIELDS,
                    new String[]{"任务编号", "目标表名", "目标字段名", "目标字段中文名", "目标字段类型", "映射方式", "来源字段", "来源字段中文名", "公式或常量值", "字典码表编码", "清洗规则", "默认值", "超长策略", "核对状态", "AI推理/业务说明"},
                    new String[][]{
                            {"FRM_JOB", "TGT_CUST", "ID", "", "", "DIRECT", "t0.CUST_ID", "", "", "", "", "", "ERROR", "", ""},
                            {"FRM_JOB", "TGT_CUST", "DATA_SRC", "", "", "CONST", "", "", "OK", "", "", "", "ERROR", "", ""}
                    });
            // Replace row 3 col 8 ("公式或常量值") with an Excel formula cell
            Cell formulaCell = wb.getSheet(ExcelMappingService.SHEET_FIELDS).getRow(2).getCell(8);
            formulaCell.setCellFormula("CONCATENATE(\"A\",\"B\")");
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            wb.write(baos);
            formulaBytes = baos.toByteArray();
        }
        ExcelMappingService.ExcelImportPreviewResult frmPre = excelMappingService.previewExcelImport(
                env.srcProj.getId(),
                new MockMultipartFile("file", "formula.xlsx",
                        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", formulaBytes));
        Assertions.assertEquals(0, frmPre.getReadyJobs(), "Formula cell must block READY");
        Assertions.assertEquals(1, frmPre.getErrorJobs());
        Assertions.assertTrue(frmPre.getJobs().get(0).getIssues().stream().anyMatch(
                i -> "ERROR".equals(i.getSeverity())
                        && ExcelMappingService.SHEET_FIELDS.equals(i.getSheet())
                        && Integer.valueOf(3).equals(i.getRow())
                        && "公式或常量值".equals(i.getColumn())),
                "Formula error must pinpoint Sheet 2 row 3 col '公式或常量值': " + frmPre.getJobs().get(0).getIssues());
    }

    @Test
    void testZeroJoinAndEmptyIdMapOutLosslessRoundTrip() throws Exception {
        TestEnv env = setupLiveH2Env("ZJOIN");

        // 1) Seed a degenerate JOIN job (0 joins) + enabled ID_MAP_OUT with empty expressions
        MappingJobDsl dsl = new MappingJobDsl();
        dsl.getSource().setMode("JOIN");
        MappingJobDsl.TableRef base = new MappingJobDsl.TableRef();
        base.setAlias("t0");
        base.setSchema("PUBLIC");
        base.setTable("SRC_CUST");
        dsl.getSource().setBaseTable(base);
        dsl.getSource().setJoins(new ArrayList<MappingJobDsl.JoinSpec>());
        MappingJobDsl.IdMappingOutputSpec emptyIdMap = new MappingJobDsl.IdMappingOutputSpec();
        emptyIdMap.setEnabled(true);
        emptyIdMap.setDomain("EMPTY_DOM");
        emptyIdMap.setOldKeyExpr("");
        emptyIdMap.setNewKeyExpr("");
        dsl.setIdMappingOutput(emptyIdMap);

        MappingJobDsl.TargetTableSpec ts = new MappingJobDsl.TargetTableSpec();
        ts.setTargetId("tgt_1");
        ts.setSchema("PUBLIC");
        ts.setTable("TGT_CUST");
        ts.getFieldMappings().add(directFm("ID", "t0.CUST_ID", null, null, "ERROR"));
        ts.getFieldMappings().add(directFm("CUST_NAME", "t0.CUST_NAME", null, null, "ERROR"));
        dsl.setTargets(Collections.singletonList(ts));

        MigMappingJob saved = saveJob(env.srcProj.getId(), "ZERO_JOIN_JOB", "零JOIN空IDMAP任务", dsl, Collections.<String>emptyList());
        ExcelMappingService.ExcelBinaryResult exported = excelMappingService.exportJobToExcel(saved.getId());
        Assertions.assertEquals("ZERO_JOIN_JOB", exported.getJobCode());
        Assertions.assertEquals(env.srcProj.getId(), exported.getProjectId());

        // Re-import exported workbook -> must be READY (normalized to SINGLE, no illegal empty ID_MAP_OUT)
        ExcelMappingService.ExcelImportPreviewResult preExported = excelMappingService.previewExcelImport(
                env.tgtProj.getId(),
                new MockMultipartFile("file", exported.getFileName(),
                        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", exported.getBytes()));
        Assertions.assertEquals(1, preExported.getReadyJobs(), "Exported 0-JOIN / empty ID_MAP_OUT must round-trip READY; issues=" + preExported.getJobs());
        Assertions.assertEquals("SINGLE", preExported.getJobs().get(0).getSourceMode());

        // 2) Hand-crafted Excel with mode=JOIN, baseTable=SRC_CUST, 0 rows in Sheet 3 -> auto-fixed to SINGLE & READY
        byte[] rawZeroJoin = buildCustomWorkbook(
                new String[][]{
                        {"MANUAL_ZJOIN", "手工零JOIN任务", "JOIN", "SRC_CUST", "t0", "", "", "TGT_CUST", "AUTO", "NONE", "", ""}
                },
                new String[][]{
                        {"MANUAL_ZJOIN", "TGT_CUST", "ID", "", "", "DIRECT", "t0.CUST_ID", "", "", "", "", "", "ERROR", "", ""},
                        {"MANUAL_ZJOIN", "TGT_CUST", "CUST_NAME", "", "", "DIRECT", "t0.CUST_NAME", "", "", "", "", "", "ERROR", "", ""}
                },
                new String[0][],
                new String[0][],
                new String[0][]
        );
        ExcelMappingService.ExcelImportPreviewResult preManual = excelMappingService.previewExcelImport(
                env.tgtProj.getId(),
                new MockMultipartFile("file", "manual_zjoin.xlsx",
                        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", rawZeroJoin));
        Assertions.assertEquals(1, preManual.getReadyJobs(), "Hand-crafted 0-JOIN with baseTable must autoFix to SINGLE; issues=" + preManual.getJobs());
        Assertions.assertEquals("SINGLE", preManual.getJobs().get(0).getSourceMode());
        Assertions.assertFalse(preManual.getJobs().get(0).getAutoFixes().isEmpty());
    }

    @Test
    void testDictCrossProjectIdorPrevention() throws Exception {
        TestEnv env = setupLiveH2Env("IDOR");

        byte[] cleanBytes = buildCustomWorkbook(
                new String[][]{
                        {"IDOR_JOB", "IDOR防注入测试", "SINGLE", "SRC_CUST", "t0", "", "", "TGT_CUST", "AUTO", "NONE", "", ""}
                },
                new String[][]{
                        {"IDOR_JOB", "TGT_CUST", "ID", "", "", "DIRECT", "t0.CUST_ID", "", "", "", "", "", "ERROR", "", ""},
                        {"IDOR_JOB", "TGT_CUST", "CUST_NAME", "", "", "DIRECT", "t0.CUST_NAME", "", "", "", "", "", "ERROR", "", ""}
                },
                new String[0][],
                new String[0][],
                new String[0][]
        );
        ExcelMappingService.ExcelImportPreviewResult pre = excelMappingService.previewExcelImport(
                env.srcProj.getId(),
                new MockMultipartFile("file", "idor.xlsx",
                        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", cleanBytes));

        // Forge a DictGroupVo claiming another project's projectId (tgtProj) and a forged id
        DictService.DictGroupVo forgedDict = new DictService.DictGroupVo();
        forgedDict.setId(99999999L);
        forgedDict.setProjectId(env.tgtProj.getId());
        forgedDict.setDictCode("FORGED_IDOR_DICT");
        forgedDict.setDictName("伪造跨项目字典_" + System.nanoTime());
        MigDictItem item = new MigDictItem();
        item.setSourceVal("1");
        item.setTargetVal("HACKED");
        forgedDict.setItems(Collections.singletonList(item));

        ExcelMappingService.ExcelImportCommitReq req = buildCommitReq(pre, "RENAME", true, false);
        req.setDicts(Collections.singletonList(forgedDict));

        ExcelMappingService.ExcelImportCommitResult commitRes =
                excelMappingService.commitExcelImport(env.srcProj.getId(), req);
        Assertions.assertEquals(1, commitRes.getCreatedCount());
        Assertions.assertEquals(1, commitRes.getImportedDictsCount());

        // Dict MUST belong ONLY to env.srcProj, NEVER injected into env.tgtProj!
        List<DictService.DictGroupVo> srcDicts = dictService.listGroups(env.srcProj.getId());
        List<DictService.DictGroupVo> tgtDicts = dictService.listGroups(env.tgtProj.getId());
        Assertions.assertTrue(srcDicts.stream().anyMatch(
                g -> "FORGED_IDOR_DICT".equals(g.getDictCode()) && env.srcProj.getId().equals(g.getProjectId())),
                "Sanitized dict must be created under current projectId");
        Assertions.assertFalse(tgtDicts.stream().anyMatch(
                g -> "FORGED_IDOR_DICT".equals(g.getDictCode())),
                "Forged projectId must NEVER inject dict into another project");
    }

    @Test
    void testTargetLookupBypassBlockedAndCustomSqlDeleteLiteralPasses() throws Exception {
        TestEnv env = setupLiveH2Env("BYPASS");

        byte[] bytes = buildCustomWorkbook(
                new String[][]{
                        {"BYP_PLUS", "加号拼接绕过", "SINGLE", "SRC_CUST", "t0", "", "", "TGT_CUST", "AUTO", "NONE", "", ""},
                        {"BYP_CONCAT", "concat函数绕过", "SINGLE", "SRC_CUST", "t0", "", "", "TGT_CUST", "AUTO", "NONE", "", ""},
                        {"BYP_VAR", "变量首参绕过", "SINGLE", "SRC_CUST", "t0", "", "", "TGT_CUST", "AUTO", "NONE", "", ""},
                        {"BYP_PAREN", "括号表达式绕过", "SINGLE", "SRC_CUST", "t0", "", "", "TGT_CUST", "AUTO", "NONE", "", ""},
                        {"OK_STR_MENTION", "字符串字面量内提及targetRow", "SINGLE", "SRC_CUST", "t0", "", "", "TGT_CUST", "AUTO", "NONE", "", ""},
                        {"OK_CUSTOM_DEL_LIT", "CustomSQL含DELETE字面量", "CUSTOM_SQL", "", "t0", "",
                                "SELECT CUST_ID, CUST_NAME FROM SRC_CUST WHERE STATUS_CD <> 'DELETE'", "TGT_CUST", "AUTO", "NONE", "", ""}
                },
                new String[][]{
                        {"BYP_PLUS", "TGT_CUST", "ID", "", "", "DIRECT", "t0.CUST_ID", "", "", "", "", "", "ERROR", "", ""},
                        {"BYP_PLUS", "TGT_CUST", "CUST_NAME", "", "", "EXPR", "", "", "targetSql('DELETE ' + 'FROM TGT_CUST')", "", "", "", "ERROR", "", ""},
                        {"BYP_CONCAT", "TGT_CUST", "ID", "", "", "DIRECT", "t0.CUST_ID", "", "", "", "", "", "ERROR", "", ""},
                        {"BYP_CONCAT", "TGT_CUST", "CUST_NAME", "", "", "EXPR", "", "", "targetRow(concat('DELETE ', 'FROM TGT_CUST'))", "", "", "", "ERROR", "", ""},
                        {"BYP_VAR", "TGT_CUST", "ID", "", "", "DIRECT", "t0.CUST_ID", "", "", "", "", "", "ERROR", "", ""},
                        {"BYP_VAR", "TGT_CUST", "CUST_NAME", "", "", "EXPR", "", "", "targetSql(t0.CUST_NAME)", "", "", "", "ERROR", "", ""},
                        {"BYP_PAREN", "TGT_CUST", "ID", "", "", "DIRECT", "t0.CUST_ID", "", "", "", "", "", "ERROR", "", ""},
                        {"BYP_PAREN", "TGT_CUST", "CUST_NAME", "", "", "EXPR", "", "", "targetRow(('SELECT 1 FROM DUAL'))", "", "", "", "ERROR", "", ""},
                        {"OK_STR_MENTION", "TGT_CUST", "ID", "", "", "DIRECT", "t0.CUST_ID", "", "", "", "", "", "ERROR", "", ""},
                        {"OK_STR_MENTION", "TGT_CUST", "CUST_NAME", "", "", "EXPR", "", "", "concat('hint: targetRow(x)', t0.CUST_NAME)", "", "", "", "ERROR", "", ""},
                        {"OK_CUSTOM_DEL_LIT", "TGT_CUST", "ID", "", "", "DIRECT", "CUST_ID", "", "", "", "", "", "ERROR", "", ""},
                        {"OK_CUSTOM_DEL_LIT", "TGT_CUST", "CUST_NAME", "", "", "DIRECT", "CUST_NAME", "", "", "", "", "", "ERROR", "", ""}
                },
                new String[0][],
                new String[0][],
                new String[0][]
        );

        ExcelMappingService.ExcelImportPreviewResult pre = excelMappingService.previewExcelImport(
                env.srcProj.getId(),
                new MockMultipartFile("file", "bypass.xlsx",
                        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", bytes));
        Assertions.assertEquals(4, pre.getErrorJobs(), "All 4 targetRow/targetSql bypass attempts must be ERROR");
        Assertions.assertEquals(2, pre.getReadyJobs(), "String literal mention & CUSTOM_SQL 'DELETE' literal must be READY; jobs=" + pre.getJobs());

        // Commit ALL 6 with allowDraftOnError=true: 4 bypasses hard-blocked (0 drafts), 2 clean jobs created!
        ExcelMappingService.ExcelImportCommitResult commitRes =
                excelMappingService.commitExcelImport(env.srcProj.getId(), buildCommitReq(pre, "RENAME", true, true));
        Assertions.assertEquals(4, commitRes.getFailedCount(), "All 4 bypasses must be hard-blocked even with allowDraftOnError=true");
        Assertions.assertEquals(0, commitRes.getDraftCount(), "Security bypasses must NEVER be saved as drafts");
        Assertions.assertEquals(2, commitRes.getCreatedCount(), "Clean jobs including CUSTOM_SQL 'DELETE' literal must commit cleanly; errors=" + commitRes.getErrors());
        Assertions.assertTrue(commitRes.getCreatedJobCodes().contains("OK_CUSTOM_DEL_LIT"));
        Assertions.assertTrue(commitRes.getCreatedJobCodes().contains("OK_STR_MENTION"));
    }

    @Test
    void testSourceLookupBypassBlocked() throws Exception {
        TestEnv env = setupLiveH2Env("SRC_BYP");

        byte[] bytes = buildCustomWorkbook(
                new String[][]{
                        {"SRC_BAD_DML", "sourceSql非法写操作", "SINGLE", "SRC_CUST", "t0", "", "", "TGT_CUST", "AUTO", "NONE", "", ""},
                        {"SRC_BAD_VAR", "sourceRow非常量首参", "SINGLE", "SRC_CUST", "t0", "", "", "TGT_CUST", "AUTO", "NONE", "", ""},
                        {"SRC_OK", "sourceSql合法只读", "SINGLE", "SRC_CUST", "t0", "", "", "TGT_CUST", "AUTO", "NONE", "", ""}
                },
                new String[][]{
                        {"SRC_BAD_DML", "TGT_CUST", "ID", "", "", "DIRECT", "t0.CUST_ID", "", "", "", "", "", "ERROR", "", ""},
                        {"SRC_BAD_DML", "TGT_CUST", "CUST_NAME", "", "", "EXPR", "", "", "sourceSql('DELETE FROM SRC_CUST WHERE CUST_ID = ?', t0.CUST_ID)", "", "", "", "ERROR", "", ""},
                        {"SRC_BAD_VAR", "TGT_CUST", "ID", "", "", "DIRECT", "t0.CUST_ID", "", "", "", "", "", "ERROR", "", ""},
                        {"SRC_BAD_VAR", "TGT_CUST", "CUST_NAME", "", "", "EXPR", "", "", "sourceRow(t0.CUST_NAME)", "", "", "", "ERROR", "", ""},
                        {"SRC_OK", "TGT_CUST", "ID", "", "", "DIRECT", "t0.CUST_ID", "", "", "", "", "", "ERROR", "", ""},
                        {"SRC_OK", "TGT_CUST", "CUST_NAME", "", "", "EXPR", "", "", "sourceSql('SELECT CUST_NAME FROM SRC_CUST WHERE CUST_ID = ?', t0.CUST_ID)", "", "", "", "ERROR", "", ""}
                },
                new String[0][],
                new String[0][],
                new String[0][]
        );

        ExcelMappingService.ExcelImportPreviewResult pre = excelMappingService.previewExcelImport(
                env.srcProj.getId(),
                new MockMultipartFile("file", "src_bypass.xlsx",
                        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", bytes));
        Assertions.assertEquals(2, pre.getErrorJobs(), "Both unsafe sourceSql/sourceRow usages must be ERROR");
        Assertions.assertEquals(1, pre.getReadyJobs(), "Valid read-only sourceSql must be READY");
    }

    @Test
    void testOverwritePreservesEngineConfigAndTableSchemas() throws Exception {
        TestEnv env = setupLiveH2Env("OVW_CFG");

        // Seed existing job with custom splitConfig, incremental, runtimePolicy, and custom table-level schemas
        MappingJobDsl oldDsl = new MappingJobDsl();
        oldDsl.getSource().setMode("SINGLE");
        MappingJobDsl.TableRef base = new MappingJobDsl.TableRef();
        base.setAlias("t0");
        base.setSchema("CUSTOM_SRC_SCHEMA");
        base.setTable("SRC_CUST");
        oldDsl.getSource().setBaseTable(base);
        oldDsl.getSource().getSplitConfig().setStrategy("PK_RANGE");
        oldDsl.getSource().getSplitConfig().setSplitColumn("CUST_ID");
        oldDsl.getSource().getSplitConfig().setShardCount(8);
        MappingJobDsl.IncrementalSpec inc = new MappingJobDsl.IncrementalSpec();
        inc.setEnabled(true);
        inc.setWatermarkColumn("CUST_ID");
        inc.setWatermarkType("NUMBER");
        inc.setInitialValue("100");
        oldDsl.getSource().setIncremental(inc);
        oldDsl.getRuntimePolicy().setParallelShards(6);
        oldDsl.getRuntimePolicy().setFetchSize(4000);
        oldDsl.getRuntimePolicy().setMaxDirtyRows(500);

        MappingJobDsl.TargetTableSpec tgt = new MappingJobDsl.TargetTableSpec();
        tgt.setTargetId("tgt_1");
        tgt.setSchema("CUSTOM_TGT_SCHEMA");
        tgt.setTable("TGT_CUST");
        tgt.getFieldMappings().add(directFm("ID", "t0.CUST_ID", null, null, "ERROR"));
        tgt.getFieldMappings().add(directFm("CUST_NAME", "t0.CUST_NAME", null, null, "ERROR"));
        oldDsl.setTargets(Collections.singletonList(tgt));

        MigMappingJob existing = saveJob(env.srcProj.getId(), "OVW_JOB", "引擎配置保留任务", oldDsl, Collections.<String>emptyList());

        // Upload an Excel modifying field mapping (adding DATA_SRC CONST) and OVERWRITE
        byte[] xlsBytes = buildCustomWorkbook(
                new String[][]{
                        {"OVW_JOB", "引擎配置保留任务", "SINGLE", "SRC_CUST", "t0", "", "", "TGT_CUST", "AUTO", "NONE", "", ""}
                },
                new String[][]{
                        {"OVW_JOB", "TGT_CUST", "ID", "", "", "DIRECT", "t0.CUST_ID", "", "", "", "", "", "ERROR", "", ""},
                        {"OVW_JOB", "TGT_CUST", "CUST_NAME", "", "", "DIRECT", "t0.CUST_NAME", "", "", "", "TRIM", "", "ERROR", "", ""},
                        {"OVW_JOB", "TGT_CUST", "DATA_SRC", "", "", "CONST", "", "", "FROM_EXCEL", "", "", "", "ERROR", "", ""}
                },
                new String[0][],
                new String[0][],
                new String[0][]
        );
        ExcelMappingService.ExcelImportPreviewResult pre = excelMappingService.previewExcelImport(
                env.srcProj.getId(),
                new MockMultipartFile("file", "ovw.xlsx",
                        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", xlsBytes));
        ExcelMappingService.ExcelImportCommitResult res = excelMappingService.commitExcelImport(
                env.srcProj.getId(), buildCommitReq(pre, "OVERWRITE", true, false));
        Assertions.assertEquals(1, res.getOverwrittenCount());
        Assertions.assertEquals(0, res.getFailedCount());

        MigMappingJob reloaded = mappingJobService.getById(existing.getId());
        MappingJobDsl merged = mappingJobService.parseDsl(reloaded.getDslJson());
        // Verify new Excel mapping took effect
        Assertions.assertEquals(3, merged.getTargets().get(0).getFieldMappings().size());
        // Verify engine configs & custom table-level schemas were preserved!
        Assertions.assertEquals("PK_RANGE", merged.getSource().getSplitConfig().getStrategy());
        Assertions.assertEquals(8, merged.getSource().getSplitConfig().getShardCount());
        Assertions.assertNotNull(merged.getSource().getIncremental());
        Assertions.assertTrue(merged.getSource().getIncremental().isEnabled());
        Assertions.assertEquals("CUST_ID", merged.getSource().getIncremental().getWatermarkColumn());
        Assertions.assertEquals(6, merged.getRuntimePolicy().getParallelShards());
        Assertions.assertEquals(4000, merged.getRuntimePolicy().getFetchSize());
        Assertions.assertEquals(500, merged.getRuntimePolicy().getMaxDirtyRows());
        Assertions.assertEquals("CUSTOM_SRC_SCHEMA", merged.getSource().getBaseTable().getSchema());
        Assertions.assertEquals("CUSTOM_TGT_SCHEMA", merged.getTargets().get(0).getSchema());
    }

    @Test
    void testBatchDagCycleBlockedBeforeWriteAndLegalDependencyReversalSucceeds() throws Exception {
        TestEnv env = setupLiveH2Env("DAG_REV");

        // 1) Batch commit introducing a cycle (CYC_1 <-> CYC_2) alongside clean job OK_3:
        //    CYC_1 & CYC_2 MUST be rejected BEFORE DB write (zero dirty half-committed cyclic tasks), while OK_3 succeeds!
        byte[] cycBatch = buildCustomWorkbook(
                new String[][]{
                        {"BATCH_CYC_1", "批环任务1", "SINGLE", "SRC_CUST", "t0", "", "", "TGT_CUST", "AUTO", "NONE", "BATCH_CYC_2", ""},
                        {"BATCH_CYC_2", "批环任务2", "SINGLE", "SRC_CUST", "t0", "", "", "TGT_ORDER", "AUTO", "NONE", "BATCH_CYC_1", ""},
                        {"BATCH_OK_3", "批正常任务3", "SINGLE", "SRC_CUST", "t0", "", "", "TGT_CUST_MAIN", "AUTO", "NONE", "", ""}
                },
                new String[][]{
                        {"BATCH_CYC_1", "TGT_CUST", "ID", "", "", "DIRECT", "t0.CUST_ID", "", "", "", "", "", "ERROR", "", ""},
                        {"BATCH_CYC_2", "TGT_ORDER", "ID", "", "", "DIRECT", "t0.CUST_ID", "", "", "", "", "", "ERROR", "", ""},
                        {"BATCH_OK_3", "TGT_CUST_MAIN", "ID", "", "", "DIRECT", "t0.CUST_ID", "", "", "", "", "", "ERROR", "", ""}
                },
                new String[0][],
                new String[0][],
                new String[0][]
        );
        ExcelMappingService.ExcelImportPreviewResult cycPre = excelMappingService.previewExcelImport(
                env.srcProj.getId(),
                new MockMultipartFile("file", "batch_cyc.xlsx",
                        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", cycBatch));
        // Even if caller flips hasErrors=false and tries to commit directly, commit-time global DFS must intercept before DB write!
        ExcelMappingService.ExcelImportCommitReq cycReq = buildCommitReq(cycPre, "RENAME", true, true);
        for (ExcelMappingService.ExcelCommitJobItem ci : cycReq.getJobs()) {
            ci.setHasErrors(Boolean.FALSE);
        }
        ExcelMappingService.ExcelImportCommitResult cycCommit =
                excelMappingService.commitExcelImport(env.srcProj.getId(), cycReq);
        Assertions.assertEquals(1, cycCommit.getCreatedCount());
        Assertions.assertEquals(2, cycCommit.getFailedCount());
        Assertions.assertTrue(cycCommit.getErrors().stream().anyMatch(e -> e.contains("DAG_CYCLE_ERR")));
        List<MigMappingJob> afterCyc = mappingJobService.listByProject(env.srcProj.getId());
        Assertions.assertEquals(1, afterCyc.size(), "Neither cyclic job may be half-committed into DB");
        Assertions.assertEquals("BATCH_OK_3", afterCyc.get(0).getJobCode());

        // 2) Legal OVERWRITE dependency reversal: existing DB has REV_B -> REV_A;
        //    Excel OVERWRITE (ordered REV_A first, REV_B second) reverses to REV_A -> REV_B, REV_B -> []!
        byte[] initialOrder = buildCustomWorkbook(
                new String[][]{
                        {"REV_A", "反转任务A", "SINGLE", "SRC_CUST", "t0", "", "", "TGT_CUST", "AUTO", "NONE", "", ""},
                        {"REV_B", "反转任务B", "SINGLE", "SRC_CUST", "t0", "", "", "TGT_ORDER", "AUTO", "NONE", "REV_A", ""}
                },
                new String[][]{
                        {"REV_A", "TGT_CUST", "ID", "", "", "DIRECT", "t0.CUST_ID", "", "", "", "", "", "ERROR", "", ""},
                        {"REV_B", "TGT_ORDER", "ID", "", "", "DIRECT", "t0.CUST_ID", "", "", "", "", "", "ERROR", "", ""}
                },
                new String[0][],
                new String[0][],
                new String[0][]
        );
        ExcelMappingService.ExcelImportPreviewResult initPre = excelMappingService.previewExcelImport(
                env.tgtProj.getId(),
                new MockMultipartFile("file", "init_rev.xlsx",
                        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", initialOrder));
        ExcelMappingService.ExcelImportCommitResult initCommit =
                excelMappingService.commitExcelImport(env.tgtProj.getId(), buildCommitReq(initPre, "RENAME", true, false));
        Assertions.assertEquals(2, initCommit.getCreatedCount());

        byte[] reversedOrder = buildCustomWorkbook(
                new String[][]{
                        {"REV_A", "反转任务A", "SINGLE", "SRC_CUST", "t0", "", "", "TGT_CUST", "AUTO", "NONE", "REV_B", ""},
                        {"REV_B", "反转任务B", "SINGLE", "SRC_CUST", "t0", "", "", "TGT_ORDER", "AUTO", "NONE", "", ""}
                },
                new String[][]{
                        {"REV_A", "TGT_CUST", "ID", "", "", "DIRECT", "t0.CUST_ID", "", "", "", "", "", "ERROR", "", ""},
                        {"REV_B", "TGT_ORDER", "ID", "", "", "DIRECT", "t0.CUST_ID", "", "", "", "", "", "ERROR", "", ""}
                },
                new String[0][],
                new String[0][],
                new String[0][]
        );
        ExcelMappingService.ExcelImportPreviewResult revPre = excelMappingService.previewExcelImport(
                env.tgtProj.getId(),
                new MockMultipartFile("file", "reversed.xlsx",
                        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", reversedOrder));
        ExcelMappingService.ExcelImportCommitResult revCommit =
                excelMappingService.commitExcelImport(env.tgtProj.getId(), buildCommitReq(revPre, "OVERWRITE", true, false));
        Assertions.assertEquals(2, revCommit.getOverwrittenCount(), "Legal dependency reversal OVERWRITE must succeed; errors=" + revCommit.getErrors());
        Assertions.assertEquals(0, revCommit.getFailedCount());

        Map<String, MigMappingJob> revSaved = new HashMap<String, MigMappingJob>();
        for (MigMappingJob j : mappingJobService.listByProject(env.tgtProj.getId())) {
            revSaved.put(j.getJobCode(), j);
        }
        Assertions.assertEquals(Collections.singletonList("REV_B"),
                mappingJobService.parseDsl(revSaved.get("REV_A").getDslJson()).getDependsOn());
        Assertions.assertTrue(mappingJobService.parseDsl(revSaved.get("REV_B").getDslJson()).getDependsOn().isEmpty());
        Assertions.assertEquals(2, revSaved.get("REV_A").getVersion().intValue());
        Assertions.assertEquals(2, revSaved.get("REV_B").getVersion().intValue());
    }

    @Test
    void testP2HardeningQuotePrefixCellLimitLeadingZeroTransformsUnionPkExplodePromptCap() throws Exception {
        TestEnv env = setupLiveH2Env("P2HARD");

        // 1) Formula-injection defense via quotePrefix + lossless round-trip
        MappingJobDsl dslQuote = new MappingJobDsl();
        dslQuote.getSource().setMode("SINGLE");
        MappingJobDsl.TableRef bq = new MappingJobDsl.TableRef();
        bq.setAlias("t0");
        bq.setSchema("PUBLIC");
        bq.setTable("SRC_CUST");
        dslQuote.getSource().setBaseTable(bq);
        MappingJobDsl.TargetTableSpec tq = new MappingJobDsl.TargetTableSpec();
        tq.setTargetId("tgt_1");
        tq.setSchema("PUBLIC");
        tq.setTable("TGT_CUST");
        tq.getFieldMappings().add(directFm("ID", "t0.CUST_ID", null, null, "ERROR"));
        tq.getFieldMappings().add(constFm("CUST_NAME", "=SUM(A1:A2)"));
        tq.getFieldMappings().add(constFm("DATA_SRC", "+86-100"));
        dslQuote.setTargets(Collections.singletonList(tq));
        MigMappingJob qJob = saveJob(env.srcProj.getId(), "QUOTE_JOB", "防公式注入任务", dslQuote, Collections.<String>emptyList());

        ExcelMappingService.ExcelBinaryResult qExport = excelMappingService.exportJobToExcel(qJob.getId());
        try (Workbook wb = new XSSFWorkbook(new ByteArrayInputStream(qExport.getBytes()))) {
            Sheet sf = wb.getSheet(ExcelMappingService.SHEET_FIELDS);
            Cell eqCell = sf.getRow(2).getCell(8);
            Cell plusCell = sf.getRow(3).getCell(8);
            Assertions.assertEquals(CellType.STRING, eqCell.getCellType());
            Assertions.assertEquals("=SUM(A1:A2)", eqCell.getStringCellValue());
            Assertions.assertTrue(eqCell.getCellStyle().getQuotePrefixed(), "Cell starting with '=' must set quotePrefix=true");
            Assertions.assertTrue(plusCell.getCellStyle().getQuotePrefixed(), "Cell starting with '+' must set quotePrefix=true");
        }
        ExcelMappingService.ExcelImportPreviewResult qPre = excelMappingService.previewExcelImport(
                env.tgtProj.getId(),
                new MockMultipartFile("file", qExport.getFileName(),
                        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", qExport.getBytes()));
        Assertions.assertEquals(1, qPre.getReadyJobs());
        Assertions.assertEquals("=SUM(A1:A2)",
                qPre.getJobs().get(0).getDsl().getTargets().get(0).getFieldMappings().get(1).getConstVal());
        Assertions.assertEquals("+86-100",
                qPre.getJobs().get(0).getDsl().getTargets().get(0).getFieldMappings().get(2).getConstVal());

        // 2) Export single cell > 32,767 chars -> clear BizException advising native JSON export
        StringBuilder huge = new StringBuilder(33000);
        for (int i = 0; i < 33000; i++) huge.append('X');
        MappingJobDsl dslHuge = new MappingJobDsl();
        dslHuge.getSource().setMode("SINGLE");
        dslHuge.getSource().setBaseTable(bq);
        MappingJobDsl.TargetTableSpec th = new MappingJobDsl.TargetTableSpec();
        th.setTargetId("tgt_1");
        th.setSchema("PUBLIC");
        th.setTable("TGT_CUST");
        th.getFieldMappings().add(directFm("ID", "t0.CUST_ID", null, null, "ERROR"));
        th.getFieldMappings().add(constFm("CUST_NAME", huge.toString()));
        dslHuge.setTargets(Collections.singletonList(th));
        MigMappingJob hugeJob = saveJob(env.srcProj.getId(), "HUGE_CELL_JOB", "超长单元格任务", dslHuge, Collections.<String>emptyList());
        BizException hugeEx = Assertions.assertThrows(BizException.class,
                () -> excelMappingService.exportJobToExcel(hugeJob.getId()));
        Assertions.assertTrue(hugeEx.getMessage().contains("32767") && hugeEx.getMessage().contains("JSON"));

        // 3) Leading zeros preserved for custom-formatted numeric cells (e.g. "00" -> "01")
        byte[] leadZeroBytes;
        try (XSSFWorkbook wb = new XSSFWorkbook()) {
            writeSheet(wb, ExcelMappingService.SHEET_JOBS,
                    new String[]{"任务编号", "任务名称", "来源模式", "主源表", "主源表别名", "全局WHERE条件", "自定义SQL", "目标表清单", "写入模式", "清空目标表", "前置依赖任务", "备注/AI说明"},
                    new String[][]{{"LZ_JOB", "前导零测试", "SINGLE", "SRC_CUST", "t0", "", "", "TGT_CUST", "AUTO", "NONE", "", ""}});
            writeSheet(wb, ExcelMappingService.SHEET_FIELDS,
                    new String[]{"任务编号", "目标表名", "目标字段名", "目标字段中文名", "目标字段类型", "映射方式", "来源字段", "来源字段中文名", "公式或常量值", "字典码表编码", "清洗规则", "默认值", "超长策略", "核对状态", "AI推理/业务说明"},
                    new String[][]{{"LZ_JOB", "TGT_CUST", "ID", "", "", "DIRECT", "t0.CUST_ID", "", "", "", "", "", "ERROR", "", ""}});
            writeSheet(wb, ExcelMappingService.SHEET_DICTS,
                    new String[]{"字典编码", "字典名称", "老库源值", "新库目标值", "说明"},
                    new String[][]{{"LZ_DICT", "前导零字典", "", "ID_CARD", "身份证"}});
            CellStyle zeroPadStyle = wb.createCellStyle();
            DataFormat df = wb.createDataFormat();
            zeroPadStyle.setDataFormat(df.getFormat("00"));
            Cell numCell = wb.getSheet(ExcelMappingService.SHEET_DICTS).getRow(1).createCell(2, CellType.NUMERIC);
            numCell.setCellValue(1);
            numCell.setCellStyle(zeroPadStyle);
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            wb.write(baos);
            leadZeroBytes = baos.toByteArray();
        }
        ExcelMappingService.ExcelImportPreviewResult lzPre = excelMappingService.previewExcelImport(
                env.srcProj.getId(),
                new MockMultipartFile("file", "lz.xlsx",
                        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", leadZeroBytes));
        Assertions.assertEquals(1, lzPre.getParsedDictCount());
        Assertions.assertEquals("01", lzPre.getDicts().get(0).getItems().get(0).getSourceVal(),
                "Custom '00' formatted numeric 1 must preserve leading zero '01'");

        // 4) Parameterized transforms: lowercase normalized + invalid params -> ERROR;
        //    UNION missing UNION_COL -> ERROR; SINGLE bad alias -> ERROR;
        //    TARGET_RULE pkCol casing aligned; rowExplode.sourceCols JOIN bare col auto-prefixed!
        byte[] p2ValidationBytes = buildCustomWorkbook(
                new String[][]{
                        {"TR_BAD", "非法清洗器任务", "SINGLE", "SRC_CUST", "t0", "", "", "TGT_CUST", "AUTO", "NONE", "", ""},
                        {"TR_GOOD", "小写清洗器与PK和炸裂对齐", "JOIN", "SRC_CUST", "t0", "", "", "TGT_CUST_TAG", "AUTO", "NONE", "", ""},
                        {"UNION_NO_COL", "缺UNION_COL任务", "UNION", "", "t0", "", "", "TGT_LOG", "AUTO", "NONE", "", ""},
                        {"BAD_SINGLE_ALIAS", "非法单表别名", "SINGLE", "SRC_CUST", "1bad;drop", "", "", "TGT_CUST", "AUTO", "NONE", "", ""}
                },
                new String[][]{
                        {"TR_BAD", "TGT_CUST", "ID", "", "", "DIRECT", "t0.CUST_ID", "", "", "", "TO_DECIMAL(abc),FORMAT_DATE(invalid[pat)", "", "ERROR", "", ""},
                        {"TR_GOOD", "TGT_CUST_TAG", "tag_id", "", "", "DIRECT", "t0.CUST_ID", "", "", "", "trim,to_decimal(2)", "", "ERROR", "", ""},
                        {"TR_GOOD", "TGT_CUST_TAG", "cust_id", "", "", "DIRECT", "t0.CUST_ID", "", "", "", "", "", "ERROR", "", ""},
                        {"TR_GOOD", "TGT_CUST_TAG", "tag_name", "", "", "EXPR", "", "", "trim(tag)", "", "", "", "ERROR", "", ""},
                        {"UNION_NO_COL", "TGT_LOG", "LOG_ID", "", "", "DIRECT", "ID", "", "", "", "", "", "ERROR", "", ""},
                        {"BAD_SINGLE_ALIAS", "TGT_CUST", "ID", "", "", "DIRECT", "CUST_ID", "", "", "", "", "", "ERROR", "", ""}
                },
                new String[][]{
                        {"TR_GOOD", "JOIN", "SRC_ORG", "t1", "LEFT_JOIN", "t0.ORG_ID = t1.ORG_ID", ""},
                        {"UNION_NO_COL", "UNION_TABLE", "SRC_LOG_24", "1", "", "", ""},
                        {"UNION_NO_COL", "UNION_TABLE", "SRC_LOG_25", "2", "", "", ""}
                },
                new String[][]{
                        {"TR_GOOD", "TARGET_RULE", "TGT_CUST_TAG", "", "pkCol=tag_id; explode=SPLIT_STR:tags:,:tag:true"}
                },
                new String[0][]
        );
        ExcelMappingService.ExcelImportPreviewResult p2Pre = excelMappingService.previewExcelImport(
                env.srcProj.getId(),
                new MockMultipartFile("file", "p2_val.xlsx",
                        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", p2ValidationBytes));
        Map<String, ExcelMappingService.ExcelPreviewJobItem> p2ByCode = new HashMap<String, ExcelMappingService.ExcelPreviewJobItem>();
        for (ExcelMappingService.ExcelPreviewJobItem ji : p2Pre.getJobs()) p2ByCode.put(ji.getJobCode(), ji);

        Assertions.assertEquals("ERROR", p2ByCode.get("TR_BAD").getStatus(), "Invalid TO_DECIMAL/FORMAT_DATE args must be ERROR");
        Assertions.assertEquals("ERROR", p2ByCode.get("UNION_NO_COL").getStatus(), "UNION without UNION_COL must be ERROR");
        Assertions.assertEquals("ERROR", p2ByCode.get("BAD_SINGLE_ALIAS").getStatus(), "SINGLE with invalid alias must be ERROR");
        Assertions.assertEquals("READY", p2ByCode.get("TR_GOOD").getStatus(), "TR_GOOD must auto-heal to READY; issues=" + p2ByCode.get("TR_GOOD").getIssues());
        Assertions.assertEquals(Arrays.asList("TRIM", "TO_DECIMAL(2)"),
                p2ByCode.get("TR_GOOD").getDsl().getTargets().get(0).getFieldMappings().get(0).getTransforms());
        Assertions.assertEquals("TAG_ID",
                p2ByCode.get("TR_GOOD").getDsl().getTargets().get(0).getPkStrategy().getPkColumn());
        Assertions.assertEquals(Collections.singletonList("t0.TAGS"),
                p2ByCode.get("TR_GOOD").getDsl().getTargets().get(0).getRowExplode().getSourceCols());

        // 5) generateAiPromptKit safety cap (> 150 tables -> truncated with notice)
        List<String> manyTables = new ArrayList<String>(160);
        for (int i = 0; i < 160; i++) {
            manyTables.add("MOCK_TBL_" + i);
        }
        ExcelMappingService.ExcelAiPromptKitReq capReq = new ExcelMappingService.ExcelAiPromptKitReq();
        capReq.setSourceTables(manyTables);
        capReq.setTargetTables(Collections.singletonList("TGT_CUST"));
        capReq.setIncludeDicts(false);
        ExcelMappingService.ExcelAiPromptKitResult capRes =
                excelMappingService.generateAiPromptKit(env.srcProj.getId(), capReq);
        Assertions.assertEquals(150, capRes.getSourceTableCount());
        Assertions.assertTrue(capRes.getPromptMarkdown().contains("安全截断说明"));
    }

    @Test
    void testExcelReviewStatusWarnSurrogateTruncationAndLegacyOverwritePreserve() throws Exception {
        TestEnv env = setupLiveH2Env("REV_FIX");

        // 1) [P1-BE-4] + [P2-BE-5] Invalid reviewStatus & >500-char Emoji remark produce WARN and safe truncation
        StringBuilder emojiRemark = new StringBuilder();
        for (int i = 0; i < 499; i++) {
            emojiRemark.append('注');
        }
        emojiRemark.append("\uD83D\uDE00"); // Emoji straddling index 499..500
        emojiRemark.append("溢出尾部");

        byte[] warnWorkbook = buildCustomWorkbook(
                new String[][]{
                        {"JOB_WARN_REV", "审阅告警测试", "SINGLE", "SRC_CUST", "t0", "", "", "TGT_CUST", "AUTO", "NONE", "", ""}
                },
                new String[][]{
                        {"JOB_WARN_REV", "TGT_CUST", "ID", "", "", "DIRECT", "t0.CUST_ID", "", "", "", "", "", "ERROR", "未知状态XYZ", emojiRemark.toString()},
                        {"JOB_WARN_REV", "TGT_CUST", "CUST_NAME", "", "", "DIRECT", "t0.CUST_NAME", "", "", "", "", "", "ERROR", "待核对", "普通说明"}
                },
                new String[0][],
                new String[0][],
                new String[0][]
        );

        ExcelMappingService.ExcelImportPreviewResult warnPreview = excelMappingService.previewExcelImport(
                env.srcProj.getId(),
                new MockMultipartFile("file", "warn_review.xlsx",
                        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", warnWorkbook));
        Assertions.assertEquals(1, warnPreview.getTotalJobs());
        Assertions.assertEquals(Boolean.TRUE, warnPreview.getHasReviewStatusCol());
        Assertions.assertEquals(Boolean.TRUE, warnPreview.getHasRemarkCol());

        ExcelMappingService.ExcelPreviewJobItem warnItem = warnPreview.getJobs().get(0);
        Assertions.assertEquals("WARNING", warnItem.getStatus());
        boolean hasStatusWarn = false;
        boolean hasRemarkTruncWarn = false;
        for (ExcelMappingService.ExcelImportIssue iss : warnItem.getIssues()) {
            if ("WARN".equals(iss.getSeverity()) && "核对状态".equals(iss.getColumn())
                    && iss.getMessage().contains("未知状态XYZ")) {
                hasStatusWarn = true;
            }
            if ("WARN".equals(iss.getSeverity()) && "业务说明".equals(iss.getColumn())
                    && iss.getMessage().contains("超过 500 字符")) {
                hasRemarkTruncWarn = true;
            }
        }
        Assertions.assertTrue(hasStatusWarn, "Expected WARN for invalid reviewStatus; issues=" + warnItem.getIssues());
        Assertions.assertTrue(hasRemarkTruncWarn, "Expected WARN for >500-char remark; issues=" + warnItem.getIssues());

        MappingJobDsl.FieldMappingSpec parsedIdFm = warnItem.getDsl().getTargets().get(0).getFieldMappings().get(0);
        Assertions.assertEquals("CONFIRMED", parsedIdFm.getReviewStatus());
        Assertions.assertNotNull(parsedIdFm.getRemark());
        Assertions.assertEquals(499, parsedIdFm.getRemark().length());
        Assertions.assertFalse(Character.isHighSurrogate(parsedIdFm.getRemark().charAt(498)));
        MappingJobDsl.FieldMappingSpec parsedNameFm = warnItem.getDsl().getTargets().get(0).getFieldMappings().get(1);
        Assertions.assertEquals("PENDING", parsedNameFm.getReviewStatus());

        // 2) [P2-BE-6] Legacy 13-column Excel (missing reviewStatus & remark headers) in OVERWRITE mode preserves existing review metadata
        MappingJobDsl seedDsl = new MappingJobDsl();
        seedDsl.getSource().setMode("SINGLE");
        MappingJobDsl.TableRef base = new MappingJobDsl.TableRef();
        base.setAlias("t0");
        base.setSchema("PUBLIC");
        base.setTable("SRC_CUST");
        seedDsl.getSource().setBaseTable(base);
        MappingJobDsl.TargetTableSpec tgt = new MappingJobDsl.TargetTableSpec();
        tgt.setTargetId("tgt_1");
        tgt.setSchema("PUBLIC");
        tgt.setTable("TGT_CUST");
        MappingJobDsl.FieldMappingSpec fId = directFm("ID", "t0.CUST_ID", null, null, "ERROR");
        fId.setReviewStatus("PENDING");
        fId.setRemark("老版本保留批注-ID");
        fId.setRemarkUpdatedAt("2026-12-20T10:00:00+08:00");
        MappingJobDsl.FieldMappingSpec fName = directFm("CUST_NAME", "t0.CUST_NAME", null, null, "ERROR");
        fName.setReviewStatus("AI_DRAFT");
        fName.setRemark("AI草稿说明-NAME");
        fName.setRemarkUpdatedAt("2026-12-20T10:05:00+08:00");
        tgt.setFieldMappings(Arrays.asList(fId, fName));
        seedDsl.setTargets(Collections.singletonList(tgt));
        MigMappingJob seeded = saveJob(env.tgtProj.getId(), "LEGACY_OW_JOB", "旧模板覆盖保留测试", seedDsl, Collections.<String>emptyList());

        // Build legacy 13-column Excel (WITHOUT "核对状态" or "AI推理/业务说明" columns!)
        byte[] legacy13ColBytes;
        try (XSSFWorkbook wb = new XSSFWorkbook()) {
            writeSheet(wb, ExcelMappingService.SHEET_JOBS,
                    new String[]{"任务编号", "任务名称", "来源模式", "主源表", "主源表别名", "全局WHERE条件", "自定义SQL", "目标表清单", "写入模式", "清空目标表", "前置依赖任务", "备注/AI说明"},
                    new String[][]{
                            {"LEGACY_OW_JOB", "旧模板覆盖保留测试", "SINGLE", "SRC_CUST", "t0", "", "", "TGT_CUST", "AUTO", "NONE", "", ""}
                    });
            writeSheet(wb, ExcelMappingService.SHEET_FIELDS,
                    new String[]{"任务编号", "目标表名", "目标字段名", "目标字段中文名", "目标字段类型", "映射方式", "来源字段", "来源字段中文名", "公式或常量值", "字典码表编码", "清洗规则", "默认值", "超长策略"},
                    new String[][]{
                            {"LEGACY_OW_JOB", "TGT_CUST", "ID", "", "", "DIRECT", "t0.CUST_ID", "", "", "", "", "", "ERROR"},
                            {"LEGACY_OW_JOB", "TGT_CUST", "CUST_NAME", "", "", "DIRECT", "t0.CUST_NAME", "", "", "", "TRIM", "", "ERROR"}
                    });
            writeSheet(wb, ExcelMappingService.SHEET_SOURCES,
                    new String[]{"任务编号", "配置类型", "表名", "别名或顺序", "关联方式", "ON条件或分支WHERE", "UNION列对齐映射"},
                    new String[0][]);
            writeSheet(wb, ExcelMappingService.SHEET_RULES,
                    new String[]{"任务编号", "规则类型", "作用对象", "主表达式/写入条件", "扩展配置"},
                    new String[0][]);
            writeSheet(wb, ExcelMappingService.SHEET_DICTS,
                    new String[]{"字典编码", "字典名称", "老库源值", "新库目标值", "说明"},
                    new String[0][]);
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            wb.write(baos);
            legacy13ColBytes = baos.toByteArray();
        }

        ExcelMappingService.ExcelImportPreviewResult legacyPreview = excelMappingService.previewExcelImport(
                env.tgtProj.getId(),
                new MockMultipartFile("file", "legacy_13col.xlsx",
                        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", legacy13ColBytes));
        Assertions.assertEquals(Boolean.FALSE, legacyPreview.getHasReviewStatusCol());
        Assertions.assertEquals(Boolean.FALSE, legacyPreview.getHasRemarkCol());
        Assertions.assertEquals(Boolean.FALSE, legacyPreview.getJobs().get(0).getHasReviewStatusCol());
        Assertions.assertEquals(Boolean.FALSE, legacyPreview.getJobs().get(0).getHasRemarkCol());

        ExcelMappingService.ExcelImportCommitReq owReq = buildCommitReq(legacyPreview, "OVERWRITE", false, false);
        ExcelMappingService.ExcelImportCommitResult owRes = excelMappingService.commitExcelImport(env.tgtProj.getId(), owReq);
        Assertions.assertEquals(1, owRes.getOverwrittenCount());

        MappingJobDsl afterLegacyOw = mappingJobService.parseDsl(mappingJobService.getById(seeded.getId()).getDslJson());
        MappingJobDsl.FieldMappingSpec afterId = afterLegacyOw.getTargets().get(0).getFieldMappings().get(0);
        MappingJobDsl.FieldMappingSpec afterName = afterLegacyOw.getTargets().get(0).getFieldMappings().get(1);
        Assertions.assertEquals("PENDING", afterId.getReviewStatus());
        Assertions.assertEquals("老版本保留批注-ID", afterId.getRemark());
        Assertions.assertEquals("2026-12-20T10:00:00+08:00", afterId.getRemarkUpdatedAt());
        Assertions.assertEquals("AI_DRAFT", afterName.getReviewStatus());
        Assertions.assertEquals("AI草稿说明-NAME", afterName.getRemark());
        Assertions.assertEquals(Collections.singletonList("TRIM"), afterName.getTransforms());

        // 3) Modern 15-column Excel with explicit empty review columns DOES clear existing review metadata on OVERWRITE
        byte[] modernClearBytes = buildCustomWorkbook(
                new String[][]{
                        {"LEGACY_OW_JOB", "旧模板覆盖保留测试", "SINGLE", "SRC_CUST", "t0", "", "", "TGT_CUST", "AUTO", "NONE", "", ""}
                },
                new String[][]{
                        {"LEGACY_OW_JOB", "TGT_CUST", "ID", "", "", "DIRECT", "t0.CUST_ID", "", "", "", "", "", "ERROR", "已确认", ""},
                        {"LEGACY_OW_JOB", "TGT_CUST", "CUST_NAME", "", "", "DIRECT", "t0.CUST_NAME", "", "", "", "TRIM", "", "ERROR", "已确认", ""}
                },
                new String[0][],
                new String[0][],
                new String[0][]
        );
        ExcelMappingService.ExcelImportPreviewResult modernPreview = excelMappingService.previewExcelImport(
                env.tgtProj.getId(),
                new MockMultipartFile("file", "modern_clear.xlsx",
                        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", modernClearBytes));
        Assertions.assertEquals(Boolean.TRUE, modernPreview.getHasReviewStatusCol());
        Assertions.assertEquals(Boolean.TRUE, modernPreview.getHasRemarkCol());
        ExcelMappingService.ExcelImportCommitResult modernOwRes =
                excelMappingService.commitExcelImport(env.tgtProj.getId(), buildCommitReq(modernPreview, "OVERWRITE", false, false));
        Assertions.assertEquals(1, modernOwRes.getOverwrittenCount());
        MappingJobDsl afterModernOw = mappingJobService.parseDsl(mappingJobService.getById(seeded.getId()).getDslJson());
        Assertions.assertEquals("CONFIRMED", afterModernOw.getTargets().get(0).getFieldMappings().get(0).getReviewStatus());
        Assertions.assertNull(afterModernOw.getTargets().get(0).getFieldMappings().get(0).getRemark());
        Assertions.assertNull(afterModernOw.getTargets().get(0).getFieldMappings().get(0).getRemarkUpdatedAt());
    }

    @Test
    void testLookupEscapeBypassPlaceholderGateConsistencyAndLegacyPlaceholderOverwrite() throws Exception {
        TestEnv env = setupLiveH2Env("PH_SEC");

        // 1) [P1-2] Aviator \n escape inside comment + dynamic '+' concatenation must be blocked in BOTH preview & commit
        // 2) [P1-3] Blank-targetCol placeholder row containing write SQL must be ERROR in BOTH preview & commit (100% gate parity)
        byte[] secBytes = buildCustomWorkbook(
                new String[][]{
                        {"ESC_BYPASS_JOB", "反转义注释绕过测试", "SINGLE", "SRC_CUST", "t0", "", "", "TGT_CUST", "AUTO", "NONE", "", ""},
                        {"DYN_CONCAT_JOB", "动态拼接反查拦截", "SINGLE", "SRC_CUST", "t0", "", "", "TGT_CUST", "AUTO", "NONE", "", ""},
                        {"PH_WRITE_SQL_JOB", "占位行含写SQL门禁一致", "SINGLE", "SRC_CUST", "t0", "", "", "TGT_CUST", "AUTO", "NONE", "", ""}
                },
                new String[][]{
                        {"ESC_BYPASS_JOB", "TGT_CUST", "ID", "", "", "DIRECT", "t0.CUST_ID", "", "", "", "", "", "ERROR", "", ""},
                        {"ESC_BYPASS_JOB", "TGT_CUST", "CUST_NAME", "", "", "EXPR", "", "", "sourceSql('SELECT 1 -- hi\\n; DELETE FROM TGT_CUST')", "", "", "", "ERROR", "", ""},
                        {"DYN_CONCAT_JOB", "TGT_CUST", "ID", "", "", "DIRECT", "t0.CUST_ID", "", "", "", "", "", "ERROR", "", ""},
                        {"DYN_CONCAT_JOB", "TGT_CUST", "CUST_NAME", "", "", "EXPR", "", "", "sourceSql('SELECT CUST_NAME FROM SRC_CUST WHERE CUST_ID = ' + t0.CUST_ID)", "", "", "", "ERROR", "", ""},
                        {"PH_WRITE_SQL_JOB", "TGT_CUST", "ID", "", "", "DIRECT", "t0.CUST_ID", "", "", "", "", "", "ERROR", "", ""},
                        {"PH_WRITE_SQL_JOB", "TGT_CUST", "", "", "", "EXPR", "", "", "targetSql('DELETE FROM TGT_CUST WHERE ID = ?', t0.CUST_ID)", "", "", "", "ERROR", "待核对", "占位行夹带写SQL"}
                },
                new String[0][],
                new String[0][],
                new String[0][]
        );

        MockMultipartFile secFile = new MockMultipartFile("file", "ph_sec.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", secBytes);
        ExcelMappingService.ExcelImportPreviewResult secPre =
                excelMappingService.previewExcelImport(env.srcProj.getId(), secFile);
        Assertions.assertEquals(3, secPre.getTotalJobs());
        Assertions.assertEquals(3, secPre.getErrorJobs(),
                "Escape bypass, dynamic concat, and placeholder write SQL must ALL be ERROR in preview; jobs=" + secPre.getJobs());
        for (ExcelMappingService.ExcelPreviewJobItem ji : secPre.getJobs()) {
            Assertions.assertEquals("ERROR", ji.getStatus(), "Expected ERROR status for " + ji.getJobCode() + ", issues=" + ji.getIssues());
        }

        // Commit even with allowDraftOnError=true -> ALL 3 must be hard-blocked!
        ExcelMappingService.ExcelImportCommitResult secCommit =
                excelMappingService.commitExcelImport(env.srcProj.getId(), buildCommitReq(secPre, "RENAME", false, true));
        Assertions.assertEquals(0, secCommit.getCreatedCount());
        Assertions.assertEquals(0, secCommit.getDraftCount());
        Assertions.assertEquals(3, secCommit.getFailedCount());

        // 3) [P2-BE-7b] Legacy 13-column Excel OVERWRITE preserves existing placeholder row remark & reviewStatus
        MappingJobDsl seedDsl = new MappingJobDsl();
        seedDsl.getSource().setMode("SINGLE");
        MappingJobDsl.TableRef base = new MappingJobDsl.TableRef();
        base.setAlias("t0");
        base.setSchema("PUBLIC");
        base.setTable("SRC_CUST");
        seedDsl.getSource().setBaseTable(base);
        MappingJobDsl.TargetTableSpec tgt = new MappingJobDsl.TargetTableSpec();
        tgt.setTargetId("tgt_1");
        tgt.setSchema("PUBLIC");
        tgt.setTable("TGT_CUST");
        MappingJobDsl.FieldMappingSpec fId = directFm("ID", "t0.CUST_ID", null, null, "ERROR");
        MappingJobDsl.FieldMappingSpec fName = directFm("CUST_NAME", "t0.CUST_NAME", null, null, "ERROR");
        MappingJobDsl.FieldMappingSpec phOld = new MappingJobDsl.FieldMappingSpec();
        phOld.setTargetCol("");
        phOld.setMode("DIRECT");
        phOld.setSourceCol("t0.OLD_MEMO");
        phOld.setReviewStatus("PENDING");
        phOld.setRemark("存量占位行批注-老模板覆盖须保留");
        phOld.setRemarkUpdatedAt("2026-12-21T09:30:00+08:00");
        tgt.setFieldMappings(Arrays.asList(fId, fName, phOld));
        seedDsl.setTargets(Collections.singletonList(tgt));
        MigMappingJob seeded = saveJob(env.tgtProj.getId(), "LEGACY_PH_OW", "旧模板占位行覆盖保留测试", seedDsl, Collections.<String>emptyList());

        byte[] legacy13ColBytes;
        try (XSSFWorkbook wb = new XSSFWorkbook()) {
            writeSheet(wb, ExcelMappingService.SHEET_JOBS,
                    new String[]{"任务编号", "任务名称", "来源模式", "主源表", "主源表别名", "全局WHERE条件", "自定义SQL", "目标表清单", "写入模式", "清空目标表", "前置依赖任务", "备注/AI说明"},
                    new String[][]{
                            {"LEGACY_PH_OW", "旧模板占位行覆盖保留测试", "SINGLE", "SRC_CUST", "t0", "", "", "TGT_CUST", "AUTO", "NONE", "", ""}
                    });
            writeSheet(wb, ExcelMappingService.SHEET_FIELDS,
                    new String[]{"任务编号", "目标表名", "目标字段名", "目标字段中文名", "目标字段类型", "映射方式", "来源字段", "来源字段中文名", "公式或常量值", "字典码表编码", "清洗规则", "默认值", "超长策略"},
                    new String[][]{
                            {"LEGACY_PH_OW", "TGT_CUST", "ID", "", "", "DIRECT", "t0.CUST_ID", "", "", "", "", "", "ERROR"},
                            {"LEGACY_PH_OW", "TGT_CUST", "CUST_NAME", "", "", "DIRECT", "t0.CUST_NAME", "", "", "", "TRIM", "", "ERROR"},
                            {"LEGACY_PH_OW", "TGT_CUST", "", "", "", "DIRECT", "t0.OLD_MEMO", "", "", "", "", "", "ERROR"}
                    });
            writeSheet(wb, ExcelMappingService.SHEET_SOURCES,
                    new String[]{"任务编号", "配置类型", "表名", "别名或顺序", "关联方式", "ON条件或分支WHERE", "UNION列对齐映射"},
                    new String[0][]);
            writeSheet(wb, ExcelMappingService.SHEET_RULES,
                    new String[]{"任务编号", "规则类型", "作用对象", "主表达式/写入条件", "扩展配置"},
                    new String[0][]);
            writeSheet(wb, ExcelMappingService.SHEET_DICTS,
                    new String[]{"字典编码", "字典名称", "老库源值", "新库目标值", "说明"},
                    new String[0][]);
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            wb.write(baos);
            legacy13ColBytes = baos.toByteArray();
        }

        ExcelMappingService.ExcelImportPreviewResult legacyPreview = excelMappingService.previewExcelImport(
                env.tgtProj.getId(),
                new MockMultipartFile("file", "legacy_ph_13col.xlsx",
                        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", legacy13ColBytes));
        Assertions.assertEquals(Boolean.FALSE, legacyPreview.getHasReviewStatusCol());
        Assertions.assertEquals(Boolean.FALSE, legacyPreview.getHasRemarkCol());
        Assertions.assertEquals(0, legacyPreview.getErrorJobs());

        ExcelMappingService.ExcelImportCommitResult owRes = excelMappingService.commitExcelImport(
                env.tgtProj.getId(), buildCommitReq(legacyPreview, "OVERWRITE", false, false));
        Assertions.assertEquals(1, owRes.getOverwrittenCount(), "Overwrite errors: " + owRes.getErrors());

        MappingJobDsl afterOw = mappingJobService.parseDsl(mappingJobService.getById(seeded.getId()).getDslJson());
        List<MappingJobDsl.FieldMappingSpec> afterFms = afterOw.getTargets().get(0).getFieldMappings();
        Assertions.assertEquals(3, afterFms.size());
        MappingJobDsl.FieldMappingSpec afterPh = afterFms.get(2);
        Assertions.assertFalse(MappingJobDsl.hasTargetCol(afterPh));
        Assertions.assertEquals("t0.OLD_MEMO", afterPh.getSourceCol());
        Assertions.assertEquals("PENDING", afterPh.getReviewStatus());
        Assertions.assertEquals("存量占位行批注-老模板覆盖须保留", afterPh.getRemark());
        Assertions.assertEquals("2026-12-21T09:30:00+08:00", afterPh.getRemarkUpdatedAt());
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
        req.setHasReviewStatusCol(preview.getHasReviewStatusCol());
        req.setHasRemarkCol(preview.getHasRemarkCol());
        req.setDicts(preview.getDicts());
        List<ExcelMappingService.ExcelCommitJobItem> items = new ArrayList<ExcelMappingService.ExcelCommitJobItem>();
        for (ExcelMappingService.ExcelPreviewJobItem pj : preview.getJobs()) {
            ExcelMappingService.ExcelCommitJobItem ci = new ExcelMappingService.ExcelCommitJobItem();
            ci.setJobCode(pj.getJobCode());
            ci.setJobName(pj.getJobName());
            ci.setDependsOn(pj.getDependsOn());
            ci.setDsl(pj.getDsl());
            ci.setHasErrors("ERROR".equalsIgnoreCase(pj.getStatus()));
            ci.setHasReviewStatusCol(pj.getHasReviewStatusCol());
            ci.setHasRemarkCol(pj.getHasRemarkCol());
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
