package com.company.migrator;

import com.company.migrator.dto.dsl.MappingJobDsl;
import com.company.migrator.entity.MigDictItem;
import com.company.migrator.entity.MigMappingJob;
import com.company.migrator.entity.MigMappingSnapshot;
import com.company.migrator.entity.MigProject;
import com.company.migrator.service.DictService;
import com.company.migrator.service.MappingJobService;
import com.company.migrator.service.ProjectService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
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
public class MappingJobPortabilityTest {

    @TempDir
    static Path tempWorkDir;

    @DynamicPropertySource
    static void overrideProps(DynamicPropertyRegistry registry) {
        registry.add("migrator.work-dir", () -> tempWorkDir.toAbsolutePath().toString());
        registry.add("migrator.drivers-dir", () -> tempWorkDir.resolve("drivers").toAbsolutePath().toString());
    }

    @Autowired
    private ProjectService projectService;

    @Autowired
    private MappingJobService mappingJobService;

    @Autowired
    private DictService dictService;

    @Autowired
    private ObjectMapper objectMapper;

    private MigProject createTestProject(String code, String name, String srcSchema, String tgtSchema) {
        MigProject p = new MigProject();
        p.setProjectCode(code);
        p.setName(name);
        p.setSourceDsId(1L);
        p.setSourceSchema(srcSchema);
        p.setTargetDsId(2L);
        p.setTargetSchema(tgtSchema);
        return projectService.create(p, false);
    }

    private MigMappingJob createJob(Long projectId, String code, String name, String srcSchema,
                                    String srcTable, String tgtSchema, String tgtTable,
                                    String dictCode, String exprDictCode, List<String> dependsOn) throws Exception {
        MappingJobDsl dsl = new MappingJobDsl();
        dsl.setJobCode(code);
        dsl.setJobName(name);
        dsl.setDependsOn(dependsOn != null ? new ArrayList<String>(dependsOn) : new ArrayList<String>());

        MappingJobDsl.SourceSpec src = new MappingJobDsl.SourceSpec();
        src.setMode("SINGLE");
        MappingJobDsl.TableRef base = new MappingJobDsl.TableRef();
        base.setAlias("s");
        base.setSchema(srcSchema);
        base.setTable(srcTable);
        src.setBaseTable(base);
        dsl.setSource(src);

        MappingJobDsl.TargetTableSpec tgt = new MappingJobDsl.TargetTableSpec();
        tgt.setTargetId("t_1");
        tgt.setSchema(tgtSchema);
        tgt.setTable(tgtTable);
        List<MappingJobDsl.FieldMappingSpec> fms = new ArrayList<MappingJobDsl.FieldMappingSpec>();

        MappingJobDsl.FieldMappingSpec f1 = new MappingJobDsl.FieldMappingSpec();
        f1.setTargetCol("ID");
        f1.setMode("DIRECT");
        f1.setSourceCol("ID");
        fms.add(f1);

        if (dictCode != null) {
            MappingJobDsl.FieldMappingSpec f2 = new MappingJobDsl.FieldMappingSpec();
            f2.setTargetCol("STATUS");
            f2.setMode("DICT");
            f2.setSourceCol("OLD_STATUS");
            f2.setDictCode(dictCode);
            fms.add(f2);
        }
        if (exprDictCode != null) {
            MappingJobDsl.FieldMappingSpec f3 = new MappingJobDsl.FieldMappingSpec();
            f3.setTargetCol("REGION_LABEL");
            f3.setMode("EXPR");
            f3.setExpr("dict('" + exprDictCode + "', REGION_CODE, 'OTHER')");
            fms.add(f3);
        }
        tgt.setFieldMappings(fms);
        dsl.setTargets(Collections.singletonList(tgt));

        MigMappingJob req = new MigMappingJob();
        req.setProjectId(projectId);
        req.setJobCode(code);
        req.setJobName(name);
        req.setEnabled(1);
        req.setDslJson(objectMapper.writeValueAsString(dsl));
        req.setDependsOnJson(objectMapper.writeValueAsString(dsl.getDependsOn()));
        return mappingJobService.save(req, "test init");
    }

    private void createDict(Long projectId, String code, String name, String srcVal, String tgtVal) {
        DictService.DictGroupVo vo = new DictService.DictGroupVo();
        vo.setProjectId(projectId);
        vo.setDictCode(code);
        vo.setDictName(name);
        MigDictItem item = new MigDictItem();
        item.setSourceVal(srcVal);
        item.setTargetVal(tgtVal);
        vo.setItems(Collections.singletonList(item));
        dictService.saveGroup(vo);
    }

    @Test
    @SuppressWarnings("unchecked")
    void testSingleAndBatchJobExportAndImportStrategies() throws Exception {
        MigProject srcProj = createTestProject("PRJ_EXP_SRC", "导出源批次", "OLD_SCH", "NEW_SCH_A");
        MigProject tgtProj = createTestProject("PRJ_EXP_TGT", "导入目标批次", "TARGET_OLD_SCH", "TARGET_NEW_SCH");

        createDict(srcProj.getId(), "DICT_STATUS_A", "状态字典A", "1", "ACTIVE");
        createDict(srcProj.getId(), "DICT_REGION_A", "区域字典A", "BJ", "北京");
        createDict(srcProj.getId(), "DICT_UNRELATED", "无关字典", "X", "Y");

        MigMappingJob jobA = createJob(srcProj.getId(), "JOB_CUST", "客户表迁移",
                "OLD_SCH", "T_CUST", "NEW_SCH_A", "CUST_NEW",
                "DICT_STATUS_A", "DICT_REGION_A", Collections.<String>emptyList());
        MigMappingJob jobB = createJob(srcProj.getId(), "JOB_ORD", "订单表迁移",
                "OLD_SCH", "T_ORD", "NEW_SCH_A", "ORD_NEW",
                null, null, Collections.singletonList("JOB_CUST"));
        MigMappingJob jobC = createJob(srcProj.getId(), "JOB_LOG", "日志表迁移",
                "OLD_SCH", "T_LOG", "NEW_SCH_A", "LOG_NEW",
                null, null, Collections.<String>emptyList());

        // 1. Single job export bundles ONLY its referenced dicts (fieldMapping.dictCode + dict() in expr)
        Map<String, Object> singleBundle = mappingJobService.exportJob(jobA.getId());
        Assertions.assertEquals("SINGLE_JOB", singleBundle.get("exportScope"));
        List<Map<String, Object>> singleJobs = (List<Map<String, Object>>) singleBundle.get("jobs");
        Assertions.assertEquals(1, singleJobs.size());
        Assertions.assertEquals("JOB_CUST", singleJobs.get(0).get("jobCode"));

        List<DictService.DictGroupVo> bundledDicts =
                (List<DictService.DictGroupVo>) singleBundle.get("dicts");
        Assertions.assertEquals(2, bundledDicts.size());
        List<String> dictCodes = new ArrayList<String>();
        for (DictService.DictGroupVo d : bundledDicts) {
            dictCodes.add(d.getDictCode());
        }
        Assertions.assertTrue(dictCodes.contains("DICT_STATUS_A"));
        Assertions.assertTrue(dictCodes.contains("DICT_REGION_A"));
        Assertions.assertFalse(dictCodes.contains("DICT_UNRELATED"));

        // 2. Selected batch export (2 jobs: jobA + jobB)
        Map<String, Object> multiBundle = mappingJobService.exportJobs(
                srcProj.getId(), Arrays.asList(jobA.getId(), jobB.getId()), true);
        Assertions.assertEquals("SELECTED_JOBS", multiBundle.get("exportScope"));
        Assertions.assertEquals(2, ((List<?>) multiBundle.get("jobs")).size());

        // 3. Import into target project (fresh) -> rewrites schemas & imports missing dicts
        MappingJobService.ImportJobsReq importReq1 = new MappingJobService.ImportJobsReq();
        importReq1.setPayload(multiBundle);
        importReq1.setConflictStrategy("RENAME");
        importReq1.setRewriteSchema(true);
        importReq1.setImportDicts(true);

        MappingJobService.ImportJobsResult res1 = mappingJobService.importJobs(tgtProj.getId(), importReq1);
        Assertions.assertEquals(2, res1.getCreatedCount());
        Assertions.assertEquals(0, res1.getOverwrittenCount());
        Assertions.assertEquals(0, res1.getSkippedCount());
        Assertions.assertEquals(0, res1.getImportedDictsCount()); // Dict names are global-unique so existing names in srcProj are skipped cleanly

        MigMappingJob importedA = mappingJobService.getById(res1.getItems().get(0).getFinalJobId());
        MappingJobDsl importedADsl = objectMapper.readValue(importedA.getDslJson(), MappingJobDsl.class);
        Assertions.assertEquals("TARGET_OLD_SCH", importedADsl.getSource().getBaseTable().getSchema());
        Assertions.assertEquals("TARGET_NEW_SCH", importedADsl.getTargets().get(0).getSchema());

        // 4. Re-import same bundle with RENAME -> auto deduplicates code/name AND remaps intra-batch dependsOn!
        MappingJobService.ImportJobsResult resRename = mappingJobService.importJobs(tgtProj.getId(), importReq1);
        Assertions.assertEquals(2, resRename.getCreatedCount());
        String renamedCodeA = resRename.getItems().get(0).getFinalJobCode();
        Assertions.assertEquals("JOB_CUST_2", renamedCodeA);
        MigMappingJob renamedB = mappingJobService.getById(resRename.getItems().get(1).getFinalJobId());
        MappingJobDsl renamedBDsl = objectMapper.readValue(renamedB.getDslJson(), MappingJobDsl.class);
        Assertions.assertEquals(Collections.singletonList("JOB_CUST_2"), renamedBDsl.getDependsOn());

        // 5. Re-import with SKIP -> skips existing conflicts
        MappingJobService.ImportJobsReq skipReq = new MappingJobService.ImportJobsReq();
        skipReq.setPayload(multiBundle);
        skipReq.setConflictStrategy("SKIP");
        MappingJobService.ImportJobsResult resSkip = mappingJobService.importJobs(tgtProj.getId(), skipReq);
        Assertions.assertEquals(0, resSkip.getCreatedCount());
        Assertions.assertEquals(2, resSkip.getSkippedCount());

        // 6. Re-import with OVERWRITE + selectedIndices=[0] -> overwrites only JOB_CUST, bumps version & creates snapshot
        MappingJobService.ImportJobsReq overwriteReq = new MappingJobService.ImportJobsReq();
        overwriteReq.setPayload(multiBundle);
        overwriteReq.setConflictStrategy("OVERWRITE");
        overwriteReq.setSelectedIndices(Collections.singletonList(0));
        MappingJobService.ImportJobsResult resOverwrite = mappingJobService.importJobs(tgtProj.getId(), overwriteReq);
        Assertions.assertEquals(1, resOverwrite.getOverwrittenCount());
        Assertions.assertEquals(0, resOverwrite.getCreatedCount());
        MigMappingJob overwrittenA = mappingJobService.getById(importedA.getId());
        Assertions.assertEquals(2, overwrittenA.getVersion());
        List<MigMappingSnapshot> snaps = mappingJobService.listSnapshots(importedA.getId());
        Assertions.assertEquals(2, snaps.size());

        // 7. Export all 3 jobs and selectively import only jobC (index 2) into tgtProj
        Map<String, Object> threeBundle = mappingJobService.exportJobs(
                srcProj.getId(), Arrays.asList(jobA.getId(), jobB.getId(), jobC.getId()), true);
        MappingJobService.ImportJobsReq selectiveReq = new MappingJobService.ImportJobsReq();
        selectiveReq.setPayload(threeBundle);
        selectiveReq.setSelectedIndices(Collections.singletonList(2));
        MappingJobService.ImportJobsResult resSel = mappingJobService.importJobs(tgtProj.getId(), selectiveReq);
        Assertions.assertEquals(3, resSel.getTotalInFile());
        Assertions.assertEquals(1, resSel.getCreatedCount());
        Assertions.assertEquals("JOB_LOG", resSel.getItems().get(0).getFinalJobCode());

        // 8. Bare DSL JSON import works cleanly too
        Map<String, Object> bareDslMap = objectMapper.convertValue(importedADsl, Map.class);
        bareDslMap.put("jobCode", "JOB_BARE_DSL");
        bareDslMap.put("jobName", "裸DSL任务");
        MappingJobService.ImportJobsReq bareReq = new MappingJobService.ImportJobsReq();
        bareReq.setPayload(bareDslMap);
        MappingJobService.ImportJobsResult resBare = mappingJobService.importJobs(tgtProj.getId(), bareReq);
        Assertions.assertEquals(1, resBare.getCreatedCount());
        Assertions.assertEquals("JOB_BARE_DSL", resBare.getItems().get(0).getFinalJobCode());
    }
}
