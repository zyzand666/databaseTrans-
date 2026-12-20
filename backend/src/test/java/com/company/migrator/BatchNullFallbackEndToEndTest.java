package com.company.migrator;

import com.company.migrator.dto.dsl.MappingJobDsl;
import com.company.migrator.engine.BatchOrchestrator;
import com.company.migrator.engine.DryRunExecutor;
import com.company.migrator.entity.MigDatasource;
import com.company.migrator.entity.MigExecBatch;
import com.company.migrator.entity.MigMappingJob;
import com.company.migrator.entity.MigProject;
import com.company.migrator.service.DatasourceService;
import com.company.migrator.service.MappingJobService;
import com.company.migrator.service.ProjectService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Date;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest
public class BatchNullFallbackEndToEndTest {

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

    @Test
    void testBatchGenerateDefaultNullFallbackAndRealNotNullMigration() throws Exception {
        String srcUrl = "jdbc:h2:mem:nf_src_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1;DATABASE_TO_UPPER=TRUE";
        String tgtUrl = "jdbc:h2:mem:nf_tgt_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1;DATABASE_TO_UPPER=TRUE";

        try (Connection sc = DriverManager.getConnection(srcUrl, "sa", "");
             Statement st = sc.createStatement()) {
            st.execute("CREATE TABLE ACK_FLOW ("
                    + "ID BIGINT PRIMARY KEY, "
                    + "ACT_DATE TIMESTAMP, "
                    + "REMARK VARCHAR(50), "
                    + "AMOUNT VARCHAR(20), "
                    + "CNT VARCHAR(20), "
                    + "BIZ_DATE VARCHAR(20), "
                    + "IS_ACTIVE VARCHAR(10))");
            // Row 1: timestamp to VARCHAR(10) + null remark + thousands/decimal/compact date/Chinese bool
            st.execute("INSERT INTO ACK_FLOW VALUES (1, TIMESTAMP '2026-12-16 18:42:23', NULL, '1,234.50', '100.00', '20261216', '是')");
            // Row 2: ALL non-PK fields null or empty/whitespace
            st.execute("INSERT INTO ACK_FLOW VALUES (2, NULL, '', '   ', '', '', NULL)");
            // Row 3: slash date + Chinese false
            st.execute("INSERT INTO ACK_FLOW VALUES (3, TIMESTAMP '2026-01-05 09:05:00', '正常备注', NULL, NULL, '2026/01/05', '否')");
        }

        try (Connection tc = DriverManager.getConnection(tgtUrl, "sa", "");
             Statement st = tc.createStatement()) {
            st.execute("CREATE TABLE ACK_FLOW ("
                    + "ID BIGINT PRIMARY KEY, "
                    + "ACT_DATE VARCHAR(10) NOT NULL, "
                    + "REMARK VARCHAR(50) NOT NULL, "
                    + "AMOUNT DECIMAL(12,2) NOT NULL, "
                    + "CNT INT NOT NULL, "
                    + "BIZ_DATE DATE NOT NULL, "
                    + "IS_ACTIVE BOOLEAN NOT NULL)");
        }

        DatasourceService.DatasourceUpsertReq srcReq = new DatasourceService.DatasourceUpsertReq();
        srcReq.setName("NF_SRC");
        srcReq.setRole("SOURCE");
        srcReq.setDbType("H2");
        srcReq.setJdbcUrl(srcUrl);
        srcReq.setUsername("sa");
        srcReq.setPassword("");
        srcReq.setDefaultSchema("PUBLIC");
        MigDatasource srcDs = datasourceService.create(srcReq);

        DatasourceService.DatasourceUpsertReq tgtReq = new DatasourceService.DatasourceUpsertReq();
        tgtReq.setName("NF_TGT");
        tgtReq.setRole("TARGET");
        tgtReq.setDbType("H2");
        tgtReq.setJdbcUrl(tgtUrl);
        tgtReq.setUsername("sa");
        tgtReq.setPassword("");
        tgtReq.setDefaultSchema("PUBLIC");
        MigDatasource tgtDs = datasourceService.create(tgtReq);

        MigProject proj = new MigProject();
        proj.setProjectCode("NF_TEST");
        proj.setName("非空兜底端到端测试");
        proj.setSourceDsId(srcDs.getId());
        proj.setSourceSchema("PUBLIC");
        proj.setTargetDsId(tgtDs.getId());
        proj.setTargetSchema("PUBLIC");
        proj = projectService.create(proj);

        // 1. Batch generate with defaultNullFallback = true (default)
        MappingJobService.BatchGenerateItem item = new MappingJobService.BatchGenerateItem();
        item.setSourceTable("ACK_FLOW");
        item.setTargetTable("ACK_FLOW");
        MappingJobService.BatchGenerateReq req = new MappingJobService.BatchGenerateReq();
        req.setItems(Collections.singletonList(item));
        req.setWriteMode("JDBC_BATCH");
        req.setPreCleanMode("NONE");
        Assertions.assertEquals(Boolean.TRUE, req.getDefaultNullFallback());

        MappingJobService.BatchGenerateResult genRes = mappingJobService.batchGenerate(proj.getId(), req);
        Assertions.assertEquals(1, genRes.getCreatedCount());
        Assertions.assertEquals(0, genRes.getFailedCount());

        List<MigMappingJob> jobs = mappingJobService.listByProject(proj.getId());
        Assertions.assertEquals(1, jobs.size());
        MigMappingJob job = mappingJobService.getById(jobs.get(0).getId());
        MappingJobDsl dsl = objectMapper.readValue(job.getDslJson(), MappingJobDsl.class);

        // Verify PK has NO NULL_TO_DEFAULT, while all 6 non-PK NOT NULL columns HAVE NULL_TO_DEFAULT
        int nullFallbackCount = 0;
        for (MappingJobDsl.FieldMappingSpec fm : dsl.getTargets().get(0).getFieldMappings()) {
            if ("ID".equalsIgnoreCase(fm.getTargetCol())) {
                Assertions.assertFalse(fm.getTransforms().contains("NULL_TO_DEFAULT"),
                        "Primary key column should NOT get NULL_TO_DEFAULT");
            } else {
                Assertions.assertTrue(fm.getTransforms().contains("NULL_TO_DEFAULT"),
                        "NOT NULL non-PK column " + fm.getTargetCol() + " should get NULL_TO_DEFAULT");
                nullFallbackCount++;
            }
            if ("ACT_DATE".equalsIgnoreCase(fm.getTargetCol())) {
                fm.getTransforms().add("FORMAT_DATE(yyyy-MM-dd)");
            }
        }
        Assertions.assertEquals(6, nullFallbackCount);

        // Persist updated DSL
        job.setDslJson(objectMapper.writeValueAsString(dsl));
        mappingJobService.save(job, "add FORMAT_DATE");

        // 2. Dry-Run check: must transform all 3 rows with 0 errors
        DryRunExecutor.DryRunResult dry = mappingJobService.dryRun(job.getId(), null, 10);
        Assertions.assertEquals(3, dry.getSourceRows().size());
        Assertions.assertTrue(dry.getErrors() == null || dry.getErrors().isEmpty(),
                "Expected 0 dry-run errors but got: " + dry.getErrors());

        // 3. Real synchronous batch execution -> target table where every column is NOT NULL
        MigExecBatch batch = batchOrchestrator.startBatch(proj.getId(), Collections.singletonList(job.getId()), false);
        Assertions.assertEquals("SUCCESS", batch.getStatus());
        Assertions.assertEquals(0L, batch.getTotalDirty().longValue());

        // 4. Verify exact rows landed in target H2 table
        try (Connection tc = DriverManager.getConnection(tgtUrl, "sa", "");
             Statement st = tc.createStatement();
             ResultSet rs = st.executeQuery("SELECT ID, ACT_DATE, REMARK, AMOUNT, CNT, BIZ_DATE, IS_ACTIVE FROM ACK_FLOW ORDER BY ID")) {
            Assertions.assertTrue(rs.next());
            Assertions.assertEquals(1L, rs.getLong(1));
            Assertions.assertEquals("2026-12-16", rs.getString(2));
            Assertions.assertEquals(" ", rs.getString(3));
            Assertions.assertEquals(0, new BigDecimal("1234.50").compareTo(rs.getBigDecimal(4)));
            Assertions.assertEquals(100, rs.getInt(5));
            Assertions.assertEquals(Date.valueOf("2026-12-16"), rs.getDate(6));
            Assertions.assertTrue(rs.getBoolean(7));

            Assertions.assertTrue(rs.next());
            Assertions.assertEquals(2L, rs.getLong(1));
            Assertions.assertEquals(" ", rs.getString(2));
            Assertions.assertEquals(" ", rs.getString(3));
            Assertions.assertEquals(0, BigDecimal.ZERO.compareTo(rs.getBigDecimal(4)));
            Assertions.assertEquals(0, rs.getInt(5));
            Assertions.assertEquals(Date.valueOf("1970-01-01"), rs.getDate(6));
            Assertions.assertFalse(rs.getBoolean(7));

            Assertions.assertTrue(rs.next());
            Assertions.assertEquals(3L, rs.getLong(1));
            Assertions.assertEquals("2026-01-05", rs.getString(2));
            Assertions.assertEquals("正常备注", rs.getString(3));
            Assertions.assertEquals(0, BigDecimal.ZERO.compareTo(rs.getBigDecimal(4)));
            Assertions.assertEquals(0, rs.getInt(5));
            Assertions.assertEquals(Date.valueOf("2026-01-05"), rs.getDate(6));
            Assertions.assertFalse(rs.getBoolean(7));

            Assertions.assertFalse(rs.next());
        }

        // 5. Verify defaultNullFallback = false does NOT attach NULL_TO_DEFAULT
        MappingJobService.BatchGenerateReq reqOff = new MappingJobService.BatchGenerateReq();
        MappingJobService.BatchGenerateItem item2 = new MappingJobService.BatchGenerateItem();
        item2.setSourceTable("ACK_FLOW");
        item2.setTargetTable("ACK_FLOW");
        item2.setJobName("ACK_FLOW_NO_FALLBACK");
        reqOff.setItems(Collections.singletonList(item2));
        reqOff.setDefaultNullFallback(Boolean.FALSE);
        MappingJobService.BatchGenerateResult genOff = mappingJobService.batchGenerate(proj.getId(), reqOff);
        Assertions.assertEquals(1, genOff.getCreatedCount());
        List<MigMappingJob> allJobs = mappingJobService.listByProject(proj.getId());
        MigMappingJob jobOff = null;
        for (MigMappingJob j : allJobs) {
            if ("ACK_FLOW_NO_FALLBACK".equals(j.getJobName())) {
                jobOff = mappingJobService.getById(j.getId());
            }
        }
        Assertions.assertNotNull(jobOff);
        MappingJobDsl dslOff = objectMapper.readValue(jobOff.getDslJson(), MappingJobDsl.class);
        for (MappingJobDsl.FieldMappingSpec fm : dslOff.getTargets().get(0).getFieldMappings()) {
            Assertions.assertFalse(fm.getTransforms().contains("NULL_TO_DEFAULT"));
        }
    }
}
