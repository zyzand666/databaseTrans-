package com.company.migrator;

import com.company.migrator.common.BizException;
import com.company.migrator.common.ErrorCode;
import com.company.migrator.common.SnowflakeIdGenerator;
import com.company.migrator.engine.BatchOrchestrator;
import com.company.migrator.engine.DryRunExecutor;
import com.company.migrator.engine.SequenceBlockAllocator;
import com.company.migrator.entity.MigDirtyRecord;
import com.company.migrator.entity.MigExecBatch;
import com.company.migrator.entity.MigMappingJob;
import com.company.migrator.entity.MigVerifyReport;
import com.company.migrator.service.DemoSandboxService;
import com.company.migrator.service.DirtyRecordService;
import com.company.migrator.service.MappingJobService;
import com.company.migrator.service.MetadataService;
import com.company.migrator.service.VerifyService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest
public class MigratorEndToEndTest {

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
    private MetadataService metadataService;

    @Autowired
    private MappingJobService mappingJobService;

    @Autowired
    private BatchOrchestrator batchOrchestrator;

    @Autowired
    private DirtyRecordService dirtyRecordService;

    @Autowired
    private VerifyService verifyService;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void testSequenceBlockAllocatorConcurrency() throws Exception {
        SequenceBlockAllocator allocator = new SequenceBlockAllocator();
        allocator.initTableCursor("t_user", 1000L);
        int threads = 8;
        int perThread = 5000;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<Future<List<Long>>> futures = new ArrayList<Future<List<Long>>>();
        for (int t = 0; t < threads; t++) {
            futures.add(pool.submit(new Callable<List<Long>>() {
                @Override
                public List<Long> call() {
                    SequenceBlockAllocator.ThreadLocalSequence seq = allocator.newShardSequenceView();
                    List<Long> ids = new ArrayList<Long>(perThread);
                    for (int i = 0; i < perThread; i++) {
                        ids.add(seq.nextId("t_user"));
                    }
                    return ids;
                }
            }));
        }
        Set<Long> all = new HashSet<Long>();
        for (Future<List<Long>> f : futures) {
            all.addAll(f.get());
        }
        pool.shutdown();
        Assertions.assertEquals(threads * perThread, all.size(), "All concurrent allocated IDs must be unique");
    }

    @Test
    void testDagCycleDetection() {
        MigMappingJob j1 = new MigMappingJob();
        j1.setJobCode("A");
        j1.setDependsOnJson("[\"B\"]");
        MigMappingJob j2 = new MigMappingJob();
        j2.setJobCode("B");
        j2.setDependsOnJson("[\"A\"]");
        BizException ex = Assertions.assertThrows(BizException.class,
                () -> batchOrchestrator.topologicalSort(Arrays.asList(j1, j2)));
        Assertions.assertEquals(ErrorCode.DAG_CYCLE_ERR, ex.getCode());
    }

    @Test
    @SuppressWarnings("unchecked")
    void testFullDemoSandboxLifecycle() throws Exception {
        // 1. Initialize Demo Sandbox (H2 Oracle-sim -> H2 openGauss-sim)
        DemoSandboxService.DemoInitResult init = demoSandboxService.initDemoSandbox();
        Assertions.assertNotNull(init.getProjectId());

        // 2. Project Precheck
        MetadataService.PrecheckReport precheck = metadataService.runProjectPrecheck(init.getProjectId());
        Assertions.assertEquals(3, precheck.getSourceTableCount());
        Assertions.assertEquals(4, precheck.getTargetTableCount());

        // 3. Dry-Run on M:N Customer Job
        List<MigMappingJob> jobs = mappingJobService.listByProject(init.getProjectId());
        Assertions.assertEquals(2, jobs.size());
        DryRunExecutor.DryRunResult dryRun = mappingJobService.dryRun(jobs.get(0).getId(), null, 20);
        Assertions.assertEquals(20, dryRun.getSourceRows().size());
        Assertions.assertTrue(dryRun.getTargets().containsKey("t_account"));
        Assertions.assertTrue(dryRun.getTargets().containsKey("t_profile"));
        Assertions.assertTrue(dryRun.getTargets().containsKey("t_tag"));

        // 4. Execute Full DAG Batch synchronously (M:N customer JOIN/split/explode + dependent order job using MapDB idLookup)
        MigExecBatch batch = batchOrchestrator.startBatch(init.getProjectId(), null, false);
        Assertions.assertEquals("SUCCESS", batch.getStatus());
        Assertions.assertEquals(2, batch.getFinishedJobs());
        Assertions.assertEquals(3L, batch.getTotalDirty(), "Expected exactly 3 injected oversized username dirty records");

        // 5. Inspect & Fix 1 Dirty Record Online
        List<MigDirtyRecord> dirtyList = dirtyRecordService.listByBatch(batch.getId(), null, "UNFIXED", null);
        Assertions.assertEquals(3, dirtyList.size());
        MigDirtyRecord firstDirty = dirtyList.get(0);
        Assertions.assertEquals("LENGTH_EXCEED", firstDirty.getErrorType());
        Map<String, Object> fields = objectMapper.readValue(firstDirty.getTransformedRowJson(), Map.class);
        Assertions.assertTrue(fields.containsKey("username"), "Partial transformed fields must be preserved");
        fields.put("username", "fixed_user_" + firstDirty.getSourcePk());
        MigDirtyRecord fixed = dirtyRecordService.fixAndRetry(firstDirty.getId(), fields);
        Assertions.assertEquals("FIXED_RETRY_OK", fixed.getFixStatus());

        // 6. Run Post-Migration Verification (L1 COUNT + L2 SUM/MIN_MAX + L3 SAMPLE) & HTML Export
        List<MigVerifyReport> reports = verifyService.runBatchVerify(batch.getId());
        long countChecks = reports.stream().filter(r -> "COUNT".equals(r.getVerifyType())).count();
        Assertions.assertEquals(4, countChecks, "Should produce 4 L1 COUNT reports");
        Assertions.assertTrue(reports.size() >= 4, "Should include L1/L2/L3 reports");
        for (MigVerifyReport r : reports) {
            Assertions.assertEquals(1, r.getPassed(), "Verification should pass for table " + r.getTargetTable() + " [" + r.getVerifyType() + "]");
        }
        String htmlReport = verifyService.exportHtmlReport(batch.getId());
        Assertions.assertTrue(htmlReport.contains("数据迁移验收报告") && htmlReport.contains(batch.getBatchNo()));
    }
}
