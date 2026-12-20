package com.company.migrator;

import com.company.migrator.common.BizException;
import com.company.migrator.dto.dsl.MappingJobDsl;
import com.company.migrator.engine.BatchOrchestrator;
import com.company.migrator.engine.DryRunExecutor;
import com.company.migrator.engine.SourceSqlBuilder;
import com.company.migrator.engine.TransformEngine;
import com.company.migrator.engine.UnionColumnAligner;
import com.company.migrator.entity.MigDatasource;
import com.company.migrator.entity.MigExecBatch;
import com.company.migrator.entity.MigMappingJob;
import com.company.migrator.entity.MigProject;
import com.company.migrator.service.DatasourceService;
import com.company.migrator.service.MappingJobService;
import com.company.migrator.service.ProjectService;
import com.company.migrator.spi.impl.generic.H2Dialect;
import com.company.migrator.spi.model.CanonicalType;
import com.company.migrator.spi.model.ColumnMeta;
import com.company.migrator.common.SnowflakeIdGenerator;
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
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest
public class UnionColumnAlignTest {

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
    private BatchOrchestrator batchOrchestrator;

    @Autowired
    private ObjectMapper objectMapper;

    private static ColumnMeta col(String name, CanonicalType ct, String nativeType, boolean nullable, String comment) {
        ColumnMeta c = new ColumnMeta();
        c.setName(name);
        c.setCanonicalType(ct);
        c.setNativeType(nativeType);
        c.setNullable(nullable);
        c.setComment(comment);
        return c;
    }

    @Test
    void testSmartAlignTwoBillTablesWithTarget() {
        UnionColumnAligner aligner = new UnionColumnAligner();

        UnionColumnAligner.SourceTableInput te = new UnionColumnAligner.SourceTableInput();
        te.setTableName("te_bill_info");
        te.setColumns(Arrays.asList(
                col("bill_id", CanonicalType.BIGINT, "BIGINT", false, "票据主键ID"),
                col("te_bill_no", CanonicalType.STRING, "VARCHAR2(64)", false, "电子票据编号"),
                col("org_code", CanonicalType.STRING, "VARCHAR2(32)", false, "执收单位编码"),
                col("payer_name", CanonicalType.STRING, "VARCHAR2(128)", true, "缴款人名称"),
                col("elec_amt", CanonicalType.DECIMAL, "DECIMAL(18,2)", false, "电子票据总金额"),
                col("issue_dt", CanonicalType.DATE, "DATE", true, "开票日期"),
                col("bill_status", CanonicalType.STRING, "VARCHAR2(16)", true, "票据状态"),
                col("e_pdf_url", CanonicalType.STRING, "VARCHAR2(256)", true, "电子票PDF下载地址"),
                col("create_time", CanonicalType.TIMESTAMP, "TIMESTAMP", true, "创建时间"),
                col("sign_cert_sn", CanonicalType.STRING, "VARCHAR2(64)", true, "CA签名证书序列号(旧版冗余)"),
                col("push_sms_flag", CanonicalType.STRING, "CHAR(1)", true, "短信推送标记(已废弃)")
        ));

        UnionColumnAligner.SourceTableInput tp = new UnionColumnAligner.SourceTableInput();
        tp.setTableName("tp_bill_info");
        tp.setColumns(Arrays.asList(
                col("bill_id", CanonicalType.BIGINT, "BIGINT", false, "票据主键ID"),
                col("tp_bill_no", CanonicalType.STRING, "VARCHAR2(64)", false, "纸质票据编号"),
                col("org_code", CanonicalType.STRING, "VARCHAR2(32)", false, "执收单位编码"),
                col("payer_name", CanonicalType.STRING, "VARCHAR2(128)", true, "缴款人名称"),
                col("total_amount", CanonicalType.DECIMAL, "DECIMAL(18,2)", false, "票面总金额"),
                col("print_date", CanonicalType.DATE, "DATE", true, "纸票开票日期"),
                col("status", CanonicalType.INT, "NUMBER(2)", true, "状态码"),
                col("paper_batch_no", CanonicalType.STRING, "VARCHAR2(32)", true, "纸票领购批次号"),
                col("create_time", CanonicalType.TIMESTAMP, "TIMESTAMP", true, "创建时间"),
                col("warehouse_shelf", CanonicalType.STRING, "VARCHAR2(32)", true, "库房货架号")
        ));

        List<ColumnMeta> targetCols = Arrays.asList(
                col("bill_id", CanonicalType.BIGINT, "BIGINT", false, "统一票据ID"),
                col("bill_no", CanonicalType.STRING, "VARCHAR(64)", false, "统一票据号"),
                col("bill_channel", CanonicalType.STRING, "VARCHAR(16)", false, "票据来源渠道"),
                col("org_code", CanonicalType.STRING, "VARCHAR(32)", false, "执收单位编码"),
                col("payer_name", CanonicalType.STRING, "VARCHAR(128)", true, "缴款人姓名"),
                col("bill_amount", CanonicalType.DECIMAL, "DECIMAL(18,2)", false, "票据金额"),
                col("bill_date", CanonicalType.DATE, "DATE", true, "开票日期"),
                col("bill_status", CanonicalType.STRING, "VARCHAR(16)", true, "票据状态"),
                col("e_pdf_url", CanonicalType.STRING, "VARCHAR(256)", true, "电子票版式文件URL"),
                col("paper_batch_no", CanonicalType.STRING, "VARCHAR(32)", true, "纸票批次号"),
                col("created_at", CanonicalType.TIMESTAMP, "TIMESTAMP", true, "创建时间")
        );

        UnionColumnAligner.UnionAlignRequest req = new UnionColumnAligner.UnionAlignRequest();
        req.setTables(Arrays.asList(te, tp));
        req.setTargetTableName("new_all_bill");
        req.setTargetColumns(targetCols);

        UnionColumnAligner.UnionAlignResult res = aligner.align(req);
        Map<String, UnionColumnAligner.UnionAlignRow> byAlias = new HashMap<String, UnionColumnAligner.UnionAlignRow>();
        for (UnionColumnAligner.UnionAlignRow r : res.getRows()) {
            byAlias.put(r.getOutputAlias().toLowerCase(), r);
        }

        // 1. Prefix-stripped fuzzy match: te_bill_no <-> tp_bill_no -> bill_no
        UnionColumnAligner.UnionAlignRow billNo = byAlias.get("bill_no");
        Assertions.assertNotNull(billNo, "te_bill_no and tp_bill_no should align as bill_no");
        Assertions.assertEquals("te_bill_no", billNo.getCells().get(0).getValue());
        Assertions.assertEquals("tp_bill_no", billNo.getCells().get(1).getValue());
        Assertions.assertTrue(billNo.isIncluded());
        Assertions.assertTrue(billNo.isTargetRequired());
        Assertions.assertEquals("fuzzy", billNo.getMatchKind());

        // 2. Synonym + comment match: elec_amt <-> total_amount -> bill_amount
        UnionColumnAligner.UnionAlignRow billAmt = byAlias.get("bill_amount");
        Assertions.assertNotNull(billAmt, "elec_amt and total_amount should align as bill_amount");
        Assertions.assertEquals("elec_amt", billAmt.getCells().get(0).getValue());
        Assertions.assertEquals("total_amount", billAmt.getCells().get(1).getValue());
        Assertions.assertTrue(billAmt.isIncluded());

        // 3. Type conflict: bill_status (STRING) <-> status (INT)
        UnionColumnAligner.UnionAlignRow billStatus = byAlias.get("bill_status");
        Assertions.assertNotNull(billStatus, "bill_status and status should align");
        Assertions.assertTrue(billStatus.isHasTypeConflict());
        Assertions.assertTrue(billStatus.isAutoCast());
        Assertions.assertEquals("conflict", billStatus.getMatchKind());
        Assertions.assertEquals("STRING", billStatus.getCanonicalType());

        // 4. Partial target-needed columns: e_pdf_url (te only) and paper_batch_no (tp only)
        UnionColumnAligner.UnionAlignRow pdfUrl = byAlias.get("e_pdf_url");
        Assertions.assertNotNull(pdfUrl);
        Assertions.assertEquals("COLUMN", pdfUrl.getCells().get(0).getKind());
        Assertions.assertEquals("NULL", pdfUrl.getCells().get(1).getKind());
        Assertions.assertTrue(pdfUrl.isIncluded());
        Assertions.assertEquals("partial", pdfUrl.getMatchKind());

        UnionColumnAligner.UnionAlignRow batchNo = byAlias.get("paper_batch_no");
        Assertions.assertNotNull(batchNo);
        Assertions.assertEquals("NULL", batchNo.getCells().get(0).getKind());
        Assertions.assertEquals("COLUMN", batchNo.getCells().get(1).getKind());
        Assertions.assertTrue(batchNo.isIncluded());

        // 5. Extra legacy columns not in target -> unchecked by default
        UnionColumnAligner.UnionAlignRow certSn = byAlias.get("sign_cert_sn");
        Assertions.assertNotNull(certSn);
        Assertions.assertFalse(certSn.isIncluded());
        Assertions.assertNull(certSn.getTargetCol());

        UnionColumnAligner.UnionAlignRow shelf = byAlias.get("warehouse_shelf");
        Assertions.assertNotNull(shelf);
        Assertions.assertFalse(shelf.isIncluded());

        // 6. Target uncovered NOT NULL origin column hint
        Assertions.assertTrue(res.getMissingRequiredTargetCols().contains("bill_channel"));
        Assertions.assertEquals("bill_channel", res.getSuggestedOriginCol());
    }

    @Test
    void testSmartAlignThreeTablesCrossShare() {
        UnionColumnAligner aligner = new UnionColumnAligner();

        UnionColumnAligner.SourceTableInput t1 = new UnionColumnAligner.SourceTableInput();
        t1.setTableName("te_bill");
        t1.setColumns(Arrays.asList(
                col("id", CanonicalType.BIGINT, "BIGINT", false, "主键"),
                col("e_url", CanonicalType.STRING, "VARCHAR(200)", true, "电子地址")
        ));

        UnionColumnAligner.SourceTableInput t2 = new UnionColumnAligner.SourceTableInput();
        t2.setTableName("tp_bill");
        t2.setColumns(Arrays.asList(
                col("id", CanonicalType.BIGINT, "BIGINT", false, "主键"),
                col("batch_no", CanonicalType.STRING, "VARCHAR(32)", true, "批次号")
        ));

        UnionColumnAligner.SourceTableInput t3 = new UnionColumnAligner.SourceTableInput();
        t3.setTableName("tm_bill");
        t3.setColumns(Arrays.asList(
                col("id", CanonicalType.BIGINT, "BIGINT", false, "主键"),
                col("batch_no", CanonicalType.STRING, "VARCHAR(32)", true, "批次号")
        ));

        UnionColumnAligner.UnionAlignRequest req = new UnionColumnAligner.UnionAlignRequest();
        req.setTables(Arrays.asList(t1, t2, t3));

        UnionColumnAligner.UnionAlignResult res = aligner.align(req);
        // Without target table, all rows default to included=true
        for (UnionColumnAligner.UnionAlignRow r : res.getRows()) {
            Assertions.assertTrue(r.isIncluded());
            Assertions.assertEquals(3, r.getCells().size());
        }

        // t2.batch_no and t3.batch_no should cluster together with t1=NULL!
        UnionColumnAligner.UnionAlignRow batchRow = null;
        for (UnionColumnAligner.UnionAlignRow r : res.getRows()) {
            if ("batch_no".equalsIgnoreCase(r.getOutputAlias())) {
                batchRow = r;
            }
        }
        Assertions.assertNotNull(batchRow);
        Assertions.assertEquals("NULL", batchRow.getCells().get(0).getKind());
        Assertions.assertEquals("COLUMN", batchRow.getCells().get(1).getKind());
        Assertions.assertEquals("COLUMN", batchRow.getCells().get(2).getKind());
        Assertions.assertEquals("batch_no", batchRow.getCells().get(1).getValue());
        Assertions.assertEquals("batch_no", batchRow.getCells().get(2).getValue());
    }

    @Test
    void testAlignedUnionSqlBuilderAndEndToEndMigration() throws Exception {
        String dbUrl = "jdbc:h2:mem:union_e2e_test;MODE=PostgreSQL;DATABASE_TO_UPPER=FALSE;DB_CLOSE_DELAY=-1";
        try (Connection conn = DriverManager.getConnection(dbUrl, "sa", "");
             Statement st = conn.createStatement()) {
            st.execute("DROP TABLE IF EXISTS new_all_bill");
            st.execute("DROP TABLE IF EXISTS te_bill_info");
            st.execute("DROP TABLE IF EXISTS tp_bill_info");

            st.execute("CREATE TABLE te_bill_info ("
                    + "bill_id BIGINT PRIMARY KEY, "
                    + "te_bill_no VARCHAR(64) NOT NULL, "
                    + "elec_amt DECIMAL(18,2) NOT NULL, "
                    + "bill_status VARCHAR(16), "
                    + "e_pdf_url VARCHAR(256), "
                    + "sign_cert_sn VARCHAR(64))");

            st.execute("CREATE TABLE tp_bill_info ("
                    + "bill_id BIGINT PRIMARY KEY, "
                    + "tp_bill_no VARCHAR(64) NOT NULL, "
                    + "total_amount DECIMAL(18,2) NOT NULL, "
                    + "status INT, "
                    + "paper_batch_no VARCHAR(32), "
                    + "warehouse_shelf VARCHAR(32))");

            st.execute("CREATE TABLE new_all_bill ("
                    + "bill_id BIGINT PRIMARY KEY, "
                    + "bill_no VARCHAR(64) NOT NULL, "
                    + "bill_channel VARCHAR(32) NOT NULL, "
                    + "bill_amount DECIMAL(18,2) NOT NULL, "
                    + "bill_status VARCHAR(16), "
                    + "e_pdf_url VARCHAR(256), "
                    + "paper_batch_no VARCHAR(32))");

            st.execute("INSERT INTO te_bill_info VALUES (101, 'E-2026-001', 120.50, 'PAID', 'https://pdf/1.pdf', 'CERT-1')");
            st.execute("INSERT INTO te_bill_info VALUES (102, 'E-2026-002', 88.00, 'VOID', 'https://pdf/2.pdf', 'CERT-2')");
            st.execute("INSERT INTO te_bill_info VALUES (103, 'E-2026-003', 300.00, 'PAID', 'https://pdf/3.pdf', 'CERT-3')");

            st.execute("INSERT INTO tp_bill_info VALUES (201, 'P-2026-001', 450.00, 1, 'BATCH-A1', 'SHELF-9')");
            st.execute("INSERT INTO tp_bill_info VALUES (202, 'P-2026-002', 99.90, 2, 'BATCH-A2', 'SHELF-8')");
        }

        // Register H2 source & target datasources and project
        DatasourceService.DatasourceUpsertReq dsReq = new DatasourceService.DatasourceUpsertReq();
        dsReq.setName("UnionTestH2");
        dsReq.setRole("BOTH");
        dsReq.setDbType("H2");
        dsReq.setJdbcUrl(dbUrl);
        dsReq.setUsername("sa");
        dsReq.setPassword("");
        dsReq.setDefaultSchema("PUBLIC");
        MigDatasource ds = datasourceService.create(dsReq);

        MigProject proj = new MigProject();
        proj.setProjectCode("PRJ_UNION_E2E");
        proj.setName("纵向合并测试项目");
        proj.setSourceDsId(ds.getId());
        proj.setSourceSchema("PUBLIC");
        proj.setTargetDsId(ds.getId());
        proj.setTargetSchema("PUBLIC");
        proj = projectService.create(proj);

        // Build aligned UNION DSL
        MappingJobDsl dsl = new MappingJobDsl();
        dsl.setJobCode("JOB_UNION_BILL");
        dsl.setJobName("电子票与纸质票纵向合并");
        dsl.getSource().setMode("UNION");

        MappingJobDsl.UnionSourceSpec u1 = new MappingJobDsl.UnionSourceSpec();
        u1.setSchema("PUBLIC");
        u1.setTable("te_bill_info");
        MappingJobDsl.UnionSourceSpec u2 = new MappingJobDsl.UnionSourceSpec();
        u2.setSchema("PUBLIC");
        u2.setTable("tp_bill_info");
        dsl.getSource().setUnionSources(Arrays.asList(u1, u2));

        List<MappingJobDsl.UnionColumnSpec> uCols = new ArrayList<MappingJobDsl.UnionColumnSpec>();
        uCols.add(makeUnionCol("bill_id", "NUMBER", false, cell("COLUMN", "bill_id"), cell("COLUMN", "bill_id")));
        uCols.add(makeUnionCol("bill_no", "STRING", false, cell("COLUMN", "te_bill_no"), cell("COLUMN", "tp_bill_no")));
        uCols.add(makeUnionCol("bill_channel", "STRING", false, cell("CONST", "ELECTRONIC"), cell("CONST", "PAPER'S")));
        uCols.add(makeUnionCol("bill_amount", "NUMBER", false, cell("COLUMN", "elec_amt"), cell("COLUMN", "total_amount")));
        uCols.add(makeUnionCol("bill_status", "STRING", true, cell("COLUMN", "bill_status"), cell("COLUMN", "status")));
        uCols.add(makeUnionCol("e_pdf_url", "STRING", false, cell("COLUMN", "e_pdf_url"), cell("NULL", "")));
        uCols.add(makeUnionCol("paper_batch_no", "STRING", false, cell("NULL", ""), cell("COLUMN", "paper_batch_no")));
        dsl.getSource().setUnionColumns(uCols);

        MappingJobDsl.TargetTableSpec tgt = new MappingJobDsl.TargetTableSpec();
        tgt.setTargetId("t1");
        tgt.setSchema("PUBLIC");
        tgt.setTable("new_all_bill");
        tgt.getWriteStrategy().setPreCleanMode("TRUNCATE");
        tgt.setFieldMappings(Arrays.asList(
                directMap("bill_id", "bill_id"),
                directMap("bill_no", "bill_no"),
                directMap("bill_channel", "bill_channel"),
                directMap("bill_amount", "bill_amount"),
                directMap("bill_status", "bill_status"),
                directMap("e_pdf_url", "e_pdf_url"),
                directMap("paper_batch_no", "paper_batch_no")
        ));
        dsl.setTargets(Collections.singletonList(tgt));

        // 1. Verify SourceSqlBuilder compiles safely with autoCast, NULL CAST, and escaped single quotes in CONST
        H2Dialect h2Dialect = new H2Dialect();
        try (Connection conn = DriverManager.getConnection(dbUrl, "sa", "")) {
            SourceSqlBuilder.CompiledSourceSql compiled = SourceSqlBuilder.build(
                    dsl.getSource(), "PUBLIC", conn, h2Dialect.metadataInspector(), h2Dialect.sqlQuoter());
            Assertions.assertEquals(7, compiled.getColumnAliases().size());
            Assertions.assertTrue(compiled.getSql().contains("CAST(\"status\" AS VARCHAR(4000))"));
            Assertions.assertTrue(compiled.getSql().contains("CAST(NULL AS VARCHAR(4000))"));
            Assertions.assertTrue(compiled.getSql().contains("'PAPER''S'"));
        }

        // 2. Save job + Dry-Run verification
        MigMappingJob job = new MigMappingJob();
        job.setProjectId(proj.getId());
        job.setJobCode("JOB_UNION_BILL");
        job.setJobName("电子票与纸质票纵向合并");
        job.setDslJson(objectMapper.writeValueAsString(dsl));
        job = mappingJobService.save(job, "test union align");
        Assertions.assertEquals("N_TO_ONE", job.getMappingType());

        DryRunExecutor.DryRunResult dryRun = mappingJobService.dryRun(job.getId(), null, 20);
        Assertions.assertEquals(5, dryRun.getSourceRows().size());
        Assertions.assertTrue(dryRun.getErrors().isEmpty(), "DryRun should have 0 errors: " + dryRun.getErrors());
        Assertions.assertEquals(5, dryRun.getTargets().get("t1").getPreviewRows().size());

        // 3. Full Batch Execution into new_all_bill (synchronous)
        MigExecBatch batch = batchOrchestrator.startBatch(proj.getId(), Collections.singletonList(job.getId()), false);
        Assertions.assertEquals("SUCCESS", batch.getStatus());
        Assertions.assertEquals(5L, batch.getTotalRead());
        Assertions.assertEquals(5L, batch.getTotalWrite());
        Assertions.assertEquals(0L, batch.getTotalDirty());

        // 4. Assert actual rows persisted in new_all_bill
        try (Connection conn = DriverManager.getConnection(dbUrl, "sa", "");
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT bill_id, bill_no, bill_channel, bill_status, e_pdf_url, paper_batch_no FROM new_all_bill ORDER BY bill_id")) {
            List<String> actualRows = new ArrayList<String>();
            while (rs.next()) {
                actualRows.add(rs.getLong(1) + "|" + rs.getString(2) + "|" + rs.getString(3)
                        + "|" + rs.getString(4) + "|" + rs.getString(5) + "|" + rs.getString(6));
            }
            Assertions.assertEquals(5, actualRows.size());
            Assertions.assertEquals("101|E-2026-001|ELECTRONIC|PAID|https://pdf/1.pdf|null", actualRows.get(0));
            Assertions.assertEquals("201|P-2026-001|PAPER'S|1|null|BATCH-A1", actualRows.get(3));
            Assertions.assertEquals("202|P-2026-002|PAPER'S|2|null|BATCH-A2", actualRows.get(4));
        }

        // 5. Verify strict validation catches duplicate alias
        MappingJobDsl badDsl = objectMapper.readValue(objectMapper.writeValueAsString(dsl), MappingJobDsl.class);
        badDsl.getSource().getUnionColumns().get(1).setOutputAlias("bill_id");
        TransformEngine validator = new TransformEngine(new SnowflakeIdGenerator(9L));
        Assertions.assertThrows(BizException.class, () -> MappingJobService.validateDslStrict(badDsl, validator));
    }

    private static MappingJobDsl.UnionColumnSpec makeUnionCol(
            String alias, String canonicalType, boolean autoCast, MappingJobDsl.UnionCellSpec... cells) {
        MappingJobDsl.UnionColumnSpec uc = new MappingJobDsl.UnionColumnSpec();
        uc.setOutputAlias(alias);
        uc.setCanonicalType(canonicalType);
        uc.setAutoCast(autoCast);
        uc.setCells(Arrays.asList(cells));
        return uc;
    }

    private static MappingJobDsl.UnionCellSpec cell(String kind, String value) {
        MappingJobDsl.UnionCellSpec c = new MappingJobDsl.UnionCellSpec();
        c.setKind(kind);
        c.setValue(value);
        return c;
    }

    private static MappingJobDsl.FieldMappingSpec directMap(String targetCol, String sourceCol) {
        MappingJobDsl.FieldMappingSpec fm = new MappingJobDsl.FieldMappingSpec();
        fm.setTargetCol(targetCol);
        fm.setMode("DIRECT");
        fm.setSourceCol(sourceCol);
        return fm;
    }
}
