package com.company.migrator.service;

import com.company.migrator.dto.MappingJobSummaryDto;
import com.company.migrator.dto.dsl.MappingJobDsl;
import com.company.migrator.entity.MigDatasource;
import com.company.migrator.entity.MigMappingJob;
import com.company.migrator.entity.MigMappingSnapshot;
import com.company.migrator.entity.MigProject;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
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
public class BatchGenerateSkeletonAndStatusTest {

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
    private ObjectMapper objectMapper;

    @Test
    void testBatchGenerateSkeletonsConfigStatusAndPreviewRefresh() throws Exception {
        String srcUrl = "jdbc:h2:mem:skel_src_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1;DATABASE_TO_UPPER=TRUE";
        String tgtUrl = "jdbc:h2:mem:skel_tgt_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1;DATABASE_TO_UPPER=TRUE";

        try (Connection sc = DriverManager.getConnection(srcUrl, "sa", "");
             Statement st = sc.createStatement()) {
            st.execute("CREATE TABLE SRC_MATCHED (ID BIGINT PRIMARY KEY, USER_NAME VARCHAR(50), STATUS VARCHAR(10))");
            st.execute("CREATE TABLE SRC_ZERO_MATCH (QX_ALPHA_1 BIGINT PRIMARY KEY, QY_BETA_2 VARCHAR(50))");
            st.execute("CREATE TABLE SRC_NO_TARGET (ORPHAN_PK BIGINT PRIMARY KEY, RAW_PAYLOAD VARCHAR(100))");
        }

        try (Connection tc = DriverManager.getConnection(tgtUrl, "sa", "");
             Statement st = tc.createStatement()) {
            st.execute("CREATE TABLE SRC_MATCHED (ID BIGINT PRIMARY KEY, USER_NAME VARCHAR(50) NOT NULL, STATUS VARCHAR(10))");
            st.execute("CREATE TABLE TGT_UNRELATED (ZZ_GAMMA_9 BIGINT PRIMARY KEY, WW_OMEGA_8 VARCHAR(50))");
        }

        DatasourceService.DatasourceUpsertReq srcReq = new DatasourceService.DatasourceUpsertReq();
        srcReq.setName("SKEL_SRC");
        srcReq.setRole("SOURCE");
        srcReq.setDbType("H2");
        srcReq.setJdbcUrl(srcUrl);
        srcReq.setUsername("sa");
        srcReq.setPassword("");
        srcReq.setDefaultSchema("PUBLIC");
        MigDatasource srcDs = datasourceService.create(srcReq);

        DatasourceService.DatasourceUpsertReq tgtReq = new DatasourceService.DatasourceUpsertReq();
        tgtReq.setName("SKEL_TGT");
        tgtReq.setRole("TARGET");
        tgtReq.setDbType("H2");
        tgtReq.setJdbcUrl(tgtUrl);
        tgtReq.setUsername("sa");
        tgtReq.setPassword("");
        tgtReq.setDefaultSchema("PUBLIC");
        MigDatasource tgtDs = datasourceService.create(tgtReq);

        MigProject proj = new MigProject();
        proj.setProjectCode("SKEL_PROJ_" + System.nanoTime());
        proj.setName("批量生成骨架任务测试");
        proj.setSourceDsId(srcDs.getId());
        proj.setSourceSchema("PUBLIC");
        proj.setTargetDsId(tgtDs.getId());
        proj.setTargetSchema("PUBLIC");
        proj = projectService.create(proj);

        // Warm batchPreview cache before generation
        MappingJobService.BatchPreviewResult previewBefore = mappingJobService.batchPreview(proj.getId());
        Assertions.assertEquals(3, previewBefore.getItems().size());
        for (MappingJobService.BatchPreviewItem pi : previewBefore.getItems()) {
            Assertions.assertFalse(pi.isAlreadyMapped(), "Before generation table should not be mapped: " + pi.getSourceTable());
        }

        // Batch generate with 5 items: (a) matched (with padded whitespace), (b) 0-column match, (c) blank target, (d) blank source (skipped), (e) null element (skipped)
        List<MappingJobService.BatchGenerateItem> items = new ArrayList<MappingJobService.BatchGenerateItem>();

        MappingJobService.BatchGenerateItem iMatched = new MappingJobService.BatchGenerateItem();
        iMatched.setSourceTable("  SRC_MATCHED  ");
        iMatched.setTargetTable("  SRC_MATCHED  ");
        items.add(iMatched);

        MappingJobService.BatchGenerateItem iZero = new MappingJobService.BatchGenerateItem();
        iZero.setSourceTable("SRC_ZERO_MATCH");
        iZero.setTargetTable("TGT_UNRELATED");
        items.add(iZero);

        MappingJobService.BatchGenerateItem iNoTarget = new MappingJobService.BatchGenerateItem();
        iNoTarget.setSourceTable("SRC_NO_TARGET");
        iNoTarget.setTargetTable("");
        items.add(iNoTarget);

        MappingJobService.BatchGenerateItem iBlankSrc = new MappingJobService.BatchGenerateItem();
        iBlankSrc.setSourceTable("   ");
        iBlankSrc.setTargetTable("SRC_MATCHED");
        items.add(iBlankSrc);

        items.add(null);

        MappingJobService.BatchGenerateReq req = new MappingJobService.BatchGenerateReq();
        req.setItems(items);
        req.setWriteMode("JDBC_BATCH");
        req.setPreCleanMode("NONE");
        req.setBatchSize(2000);

        MappingJobService.BatchGenerateResult genRes = mappingJobService.batchGenerate(proj.getId(), req);
        Assertions.assertEquals(3, genRes.getCreatedCount());
        Assertions.assertEquals(2, genRes.getSkippedCount());
        Assertions.assertEquals(0, genRes.getFailedCount());
        Assertions.assertEquals(1, genRes.getEmptyFieldCount());
        Assertions.assertEquals(1, genRes.getNoTargetCount());
        Assertions.assertTrue(genRes.getErrors().isEmpty(), "Expected no errors, got: " + genRes.getErrors());
        Assertions.assertEquals(3, genRes.getCreatedJobCodes().size());
        Assertions.assertTrue(genRes.getWarnings().stream().anyMatch(w -> w.contains("无自动匹配字段（0 列）")));
        Assertions.assertTrue(genRes.getWarnings().stream().anyMatch(w -> w.contains("未指定目标表")));

        // Verify summary DTOs (configStatus + mappedFieldCount + enabled)
        List<MigMappingJob> summaries = mappingJobService.listSummaryByProject(proj.getId());
        Assertions.assertEquals(3, summaries.size());

        Map<String, MappingJobSummaryDto> bySource = new HashMap<String, MappingJobSummaryDto>();
        for (MigMappingJob row : summaries) {
            Assertions.assertTrue(row instanceof MappingJobSummaryDto);
            MappingJobSummaryDto dto = (MappingJobSummaryDto) row;
            bySource.put(dto.getSourceSummary(), dto);
        }

        // (a) Matched job -> READY, enabled=1, mappedFieldCount=3
        MappingJobSummaryDto readyDto = bySource.get("SRC_MATCHED");
        Assertions.assertNotNull(readyDto);
        Assertions.assertEquals(1, readyDto.getEnabled().intValue());
        Assertions.assertEquals("READY", readyDto.getConfigStatus());
        Assertions.assertEquals(3, readyDto.getMappedFieldCount().intValue());
        Assertions.assertEquals(1, readyDto.getTargetTables().size());
        Assertions.assertEquals("SRC_MATCHED", readyDto.getTargetTables().get(0));

        // (b) 0-match job -> NEED_FIELDS, enabled=0, mappedFieldCount=0, fieldMappings=[]
        MappingJobSummaryDto zeroDto = bySource.get("SRC_ZERO_MATCH");
        Assertions.assertNotNull(zeroDto);
        Assertions.assertEquals(0, zeroDto.getEnabled().intValue());
        Assertions.assertEquals("NEED_FIELDS", zeroDto.getConfigStatus());
        Assertions.assertEquals(0, zeroDto.getMappedFieldCount().intValue());
        Assertions.assertEquals("SRC_ZERO_MATCH → TGT_UNRELATED", zeroDto.getJobName());
        Assertions.assertEquals(1, zeroDto.getTargetTables().size());
        Assertions.assertEquals("TGT_UNRELATED", zeroDto.getTargetTables().get(0));

        MigMappingJob zeroFull = mappingJobService.getById(zeroDto.getId());
        MappingJobDsl zeroDsl = objectMapper.readValue(zeroFull.getDslJson(), MappingJobDsl.class);
        Assertions.assertEquals(1, zeroDsl.getTargets().size());
        Assertions.assertEquals("TGT_UNRELATED", zeroDsl.getTargets().get(0).getTable());
        Assertions.assertTrue(zeroDsl.getTargets().get(0).getFieldMappings().isEmpty());
        List<MigMappingSnapshot> zeroSnaps = mappingJobService.listSnapshots(zeroDto.getId());
        Assertions.assertEquals(1, zeroSnaps.size());
        Assertions.assertEquals("整库批量生成骨架（0 个自动匹配字段，待手工配置映射）", zeroSnaps.get(0).getChangeNote());

        // (c) Blank target job -> NEED_TARGET, enabled=0, targets[0].table="", jobName ends with （待选目标表）
        MappingJobSummaryDto noTargetDto = bySource.get("SRC_NO_TARGET");
        Assertions.assertNotNull(noTargetDto);
        Assertions.assertEquals(0, noTargetDto.getEnabled().intValue());
        Assertions.assertEquals("NEED_TARGET", noTargetDto.getConfigStatus());
        Assertions.assertEquals(0, noTargetDto.getMappedFieldCount().intValue());
        Assertions.assertTrue(noTargetDto.getJobName().endsWith("（待选目标表）"),
                "Expected jobName ending with （待选目标表）, got: " + noTargetDto.getJobName());
        Assertions.assertTrue(noTargetDto.getTargetTables().isEmpty());

        MigMappingJob noTargetFull = mappingJobService.getById(noTargetDto.getId());
        MappingJobDsl noTargetDsl = objectMapper.readValue(noTargetFull.getDslJson(), MappingJobDsl.class);
        Assertions.assertEquals(1, noTargetDsl.getTargets().size());
        Assertions.assertEquals("", noTargetDsl.getTargets().get(0).getTable());
        Assertions.assertTrue(noTargetDsl.getTargets().get(0).getFieldMappings().isEmpty());
        List<MigMappingSnapshot> noTargetSnaps = mappingJobService.listSnapshots(noTargetDto.getId());
        Assertions.assertEquals(1, noTargetSnaps.size());
        Assertions.assertEquals("整库批量生成骨架（未指定目标表，待手工选择目标表与字段）", noTargetSnaps.get(0).getChangeNote());

        // Verify pageByProject also carries configStatus & mappedFieldCount
        MappingJobService.JobPageResult pageRes = mappingJobService.pageByProject(proj.getId(), null, null, null, 1, 20);
        Assertions.assertEquals(3L, pageRes.getTotal());
        Assertions.assertEquals(1L, pageRes.getEnabledAll());
        for (MigMappingJob r : pageRes.getRecords()) {
            MappingJobSummaryDto dto = (MappingJobSummaryDto) r;
            Assertions.assertNotNull(dto.getConfigStatus());
            Assertions.assertNotNull(dto.getMappedFieldCount());
        }

        // Verify subsequent batchPreview marks all 3 source tables as alreadyMapped=true
        MappingJobService.BatchPreviewResult previewAfter = mappingJobService.batchPreview(proj.getId());
        Assertions.assertEquals(3, previewAfter.getItems().size());
        for (MappingJobService.BatchPreviewItem pi : previewAfter.getItems()) {
            Assertions.assertTrue(pi.isAlreadyMapped(),
                    "Expected source table " + pi.getSourceTable() + " to be marked alreadyMapped=true");
        }

        // Verify batchPreview(projectId, true) evicts cache and sees newly created table immediately
        try (Connection sc = DriverManager.getConnection(srcUrl, "sa", "");
             Statement st = sc.createStatement()) {
            st.execute("CREATE TABLE SRC_NEWLY_ADDED (ID BIGINT PRIMARY KEY, TITLE VARCHAR(40))");
        }

        MappingJobService.BatchPreviewResult cachedPreview = mappingJobService.batchPreview(proj.getId(), false);
        Assertions.assertEquals(3, cachedPreview.getItems().size(), "Cached preview should not yet see new table");

        MappingJobService.BatchPreviewResult refreshedPreview = mappingJobService.batchPreview(proj.getId(), true);
        Assertions.assertEquals(4, refreshedPreview.getItems().size(), "Force-refreshed preview must see new table");
        MappingJobService.BatchPreviewItem newItem = refreshedPreview.getItems().stream()
                .filter(x -> "SRC_NEWLY_ADDED".equalsIgnoreCase(x.getSourceTable()))
                .findFirst().orElse(null);
        Assertions.assertNotNull(newItem);
        Assertions.assertFalse(newItem.isAlreadyMapped());
    }
}
