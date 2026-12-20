package com.company.migrator.service;

import com.company.migrator.dto.dsl.MappingJobDsl;
import com.company.migrator.entity.MigDatasource;
import com.company.migrator.entity.MigMappingJob;
import com.company.migrator.entity.MigProject;
import com.company.migrator.service.ImplicitFkDiscoveryService.ApplyDepsRequest;
import com.company.migrator.service.ImplicitFkDiscoveryService.ApplyDepsResponse;
import com.company.migrator.service.ImplicitFkDiscoveryService.DepEdgeInput;
import com.company.migrator.service.ImplicitFkDiscoveryService.DiscoverRequest;
import com.company.migrator.service.ImplicitFkDiscoveryService.DiscoverResponse;
import com.company.migrator.service.ImplicitFkDiscoveryService.ImplicitFkRelation;
import com.company.migrator.service.ImplicitFkDiscoveryService.OrphanSampleRow;
import com.company.migrator.service.ImplicitFkDiscoveryService.OrphanScanRequest;
import com.company.migrator.service.ImplicitFkDiscoveryService.OrphanScanResponse;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest
public class ImplicitFkDiscoveryServiceTest {

    @TempDir
    static Path tempWorkDir;

    @DynamicPropertySource
    static void overrideProps(DynamicPropertyRegistry registry) {
        registry.add("migrator.work-dir", () -> tempWorkDir.toAbsolutePath().toString());
        registry.add("migrator.drivers-dir", () -> tempWorkDir.resolve("drivers").toAbsolutePath().toString());
    }

    @Autowired
    private ImplicitFkDiscoveryService implicitFkDiscoveryService;

    @Autowired
    private DatasourceService datasourceService;

    @Autowired
    private ProjectService projectService;

    @Autowired
    private MappingJobService mappingJobService;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void testTwoPhaseDiscoveryOrphanRadarApplyDepsAndCache() throws Exception {
        String schema = "LEGACY_FK";
        String srcUrl = "jdbc:h2:file:" + tempWorkDir.resolve("implicit_fk_src").toAbsolutePath().toString().replace("\\", "/")
                + ";MODE=Oracle;DATABASE_TO_UPPER=TRUE;AUTO_SERVER=FALSE";
        String tgtUrl = "jdbc:h2:file:" + tempWorkDir.resolve("implicit_fk_tgt").toAbsolutePath().toString().replace("\\", "/")
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;AUTO_SERVER=FALSE";

        // 1. Seed real H2 source DB with 3 tables WITHOUT any physical foreign keys + 2 intentional orphan records
        try (Connection conn = DriverManager.getConnection(srcUrl, "sa", "");
             Statement st = conn.createStatement()) {
            st.execute("CREATE SCHEMA IF NOT EXISTS " + schema);
            st.execute("CREATE TABLE " + schema + ".T_DEPT ("
                    + "ID BIGINT PRIMARY KEY, "
                    + "DEPT_NAME VARCHAR(64)"
                    + ")");
            st.execute("CREATE TABLE " + schema + ".T_USER ("
                    + "ID BIGINT PRIMARY KEY, "
                    + "USER_NAME VARCHAR(64), "
                    + "DEPT_ID BIGINT"
                    + ")");
            st.execute("CREATE TABLE " + schema + ".T_ORDER ("
                    + "ID BIGINT PRIMARY KEY, "
                    + "ORDER_NO VARCHAR(64), "
                    + "USER_ID BIGINT, "
                    + "AMOUNT DECIMAL(12, 2)"
                    + ")");

            // Insert 5 departments
            for (int d = 1; d <= 5; d++) {
                st.execute("INSERT INTO " + schema + ".T_DEPT (ID, DEPT_NAME) VALUES (" + d + ", '部门_" + d + "')");
            }

            // Insert 10 valid users + 2 orphan users (DEPT_ID = 998, 999 not in T_DEPT)
            for (int u = 1; u <= 10; u++) {
                int deptId = ((u - 1) % 5) + 1;
                st.execute("INSERT INTO " + schema + ".T_USER (ID, USER_NAME, DEPT_ID) VALUES ("
                        + u + ", '用户_" + u + "', " + deptId + ")");
            }
            st.execute("INSERT INTO " + schema + ".T_USER (ID, USER_NAME, DEPT_ID) VALUES (101, '孤儿用户A', 998)");
            st.execute("INSERT INTO " + schema + ".T_USER (ID, USER_NAME, DEPT_ID) VALUES (102, '孤儿用户B', 999)");

            // Insert 20 orders referencing valid users 1..10
            for (int o = 1; o <= 20; o++) {
                int userId = ((o - 1) % 10) + 1;
                st.execute("INSERT INTO " + schema + ".T_ORDER (ID, ORDER_NO, USER_ID, AMOUNT) VALUES ("
                        + o + ", 'ORD_" + o + "', " + userId + ", " + (o * 100) + ".00)");
            }
        }

        try (Connection conn = DriverManager.getConnection(tgtUrl, "sa", "");
             Statement st = conn.createStatement()) {
            st.execute("CREATE SCHEMA IF NOT EXISTS modern_fk");
        }

        // 2. Register datasources, project, and 3 unlinked mapping jobs
        DatasourceService.DatasourceUpsertReq srcReq = new DatasourceService.DatasourceUpsertReq();
        srcReq.setName("测试源库-隐式外键");
        srcReq.setRole("SOURCE");
        srcReq.setDbType("H2");
        srcReq.setDefaultSchema(schema);
        srcReq.setJdbcUrl(srcUrl);
        srcReq.setUsername("sa");
        srcReq.setPassword("");
        MigDatasource srcDs = datasourceService.create(srcReq);

        DatasourceService.DatasourceUpsertReq tgtReq = new DatasourceService.DatasourceUpsertReq();
        tgtReq.setName("测试目标库-隐式外键");
        tgtReq.setRole("TARGET");
        tgtReq.setDbType("H2");
        tgtReq.setDefaultSchema("modern_fk");
        tgtReq.setJdbcUrl(tgtUrl);
        tgtReq.setUsername("sa");
        tgtReq.setPassword("");
        MigDatasource tgtDs = datasourceService.create(tgtReq);

        MigProject projReq = new MigProject();
        projReq.setProjectCode("PRJ_IMPLICIT_FK_TEST");
        projReq.setName("隐式外键与孤儿数据测试项目");
        projReq.setSourceDsId(srcDs.getId());
        projReq.setSourceSchema(schema);
        projReq.setTargetDsId(tgtDs.getId());
        projReq.setTargetSchema("modern_fk");
        MigProject project = projectService.create(projReq);
        Long projectId = project.getId();

        createSimpleJob(projectId, "JOB_DEPT", "部门表迁移", schema, "T_DEPT", "modern_fk", "new_dept");
        createSimpleJob(projectId, "JOB_USER", "用户表迁移", schema, "T_USER", "modern_fk", "new_user");
        createSimpleJob(projectId, "JOB_ORDER", "订单表迁移", schema, "T_ORDER", "modern_fk", "new_order");

        // 3. Test Phase 1 + Phase 2 implicit FK discovery
        DiscoverRequest discReq = new DiscoverRequest();
        discReq.setSampleSize(300);
        discReq.setMinConfidence(0.55);
        discReq.setOnlyMappedTables(true);
        discReq.setForceRefresh(true);

        DiscoverResponse resp = implicitFkDiscoveryService.discover(projectId, discReq);
        Assertions.assertNotNull(resp);
        Assertions.assertFalse(resp.isFromCache());
        Assertions.assertEquals(3, resp.getTotalTablesScanned());
        Assertions.assertTrue(resp.getSamplingQueryCount() <= 3,
                "Each involved table must be sampled at most once, got " + resp.getSamplingQueryCount());

        ImplicitFkRelation userDept = findRelation(resp.getRelations(), "T_USER", "DEPT_ID", "T_DEPT", "ID");
        ImplicitFkRelation orderUser = findRelation(resp.getRelations(), "T_ORDER", "USER_ID", "T_USER", "ID");

        Assertions.assertNotNull(userDept, "Must discover T_USER.DEPT_ID -> T_DEPT.ID");
        Assertions.assertNotNull(orderUser, "Must discover T_ORDER.USER_ID -> T_USER.ID");

        Assertions.assertFalse(userDept.isPhysicalFk());
        Assertions.assertTrue(userDept.getConfidence() >= 0.70, "Expected confidence >= 0.70, got " + userDept.getConfidence());
        Assertions.assertEquals(2, userDept.getOrphanSampleCount(), "Should detect 2 distinct orphan DEPT_ID keys");
        Assertions.assertTrue(userDept.getOrphanRatio() > 0.0);
        Assertions.assertEquals("JOB_USER", userDept.getChildJobCode());
        Assertions.assertEquals("JOB_DEPT", userDept.getParentJobCode());
        Assertions.assertFalse(userDept.isAlreadyInDag());
        Assertions.assertTrue(userDept.isCanApplyDep());
        Assertions.assertNotNull(userDept.getRecommendedIdLookupExpr());
        Assertions.assertTrue(userDept.getRecommendedIdLookupExpr().contains("DEPT_ID"));

        Assertions.assertFalse(orderUser.isPhysicalFk());
        Assertions.assertEquals(1.0, orderUser.getInclusionRatio(), 0.0001);
        Assertions.assertEquals(0, orderUser.getOrphanSampleCount());
        Assertions.assertEquals("JOB_ORDER", orderUser.getChildJobCode());
        Assertions.assertEquals("JOB_USER", orderUser.getParentJobCode());
        Assertions.assertTrue(orderUser.isCanApplyDep());

        // 4. Test Orphan Radar precision on T_USER.DEPT_ID -> T_DEPT.ID (2 orphans) and T_ORDER.USER_ID -> T_USER.ID (0 orphans)
        OrphanScanRequest orphanReq = new OrphanScanRequest();
        orphanReq.setChildTable("T_USER");
        orphanReq.setChildColumn("DEPT_ID");
        orphanReq.setParentTable("T_DEPT");
        orphanReq.setParentColumn("ID");
        orphanReq.setSampleLimit(50);

        OrphanScanResponse orphanResp = implicitFkDiscoveryService.scanOrphans(projectId, orphanReq);
        Assertions.assertEquals(2L, orphanResp.getOrphanRowCount());
        Assertions.assertEquals(2L, orphanResp.getDistinctOrphanKeyCount());
        Assertions.assertTrue(orphanResp.isCountExact());
        Assertions.assertEquals(2, orphanResp.getSamples().size());

        Set<String> orphanFkVals = new HashSet<String>();
        Set<String> orphanPkVals = new HashSet<String>();
        for (OrphanSampleRow row : orphanResp.getSamples()) {
            orphanFkVals.add(row.getFkValue());
            if (row.getPrimaryKeys() != null && row.getPrimaryKeys().get("ID") != null) {
                orphanPkVals.add(row.getPrimaryKeys().get("ID"));
            }
        }
        Assertions.assertTrue(orphanFkVals.contains("998") && orphanFkVals.contains("999"),
                "Orphan FK values must include 998 and 999, got " + orphanFkVals);
        Assertions.assertTrue(orphanPkVals.contains("101") && orphanPkVals.contains("102"),
                "Orphan primary keys must include 101 and 102, got " + orphanPkVals);

        OrphanScanRequest cleanOrphanReq = new OrphanScanRequest();
        cleanOrphanReq.setChildTable("T_ORDER");
        cleanOrphanReq.setChildColumn("USER_ID");
        cleanOrphanReq.setParentTable("T_USER");
        cleanOrphanReq.setParentColumn("ID");
        OrphanScanResponse cleanOrphanResp = implicitFkDiscoveryService.scanOrphans(projectId, cleanOrphanReq);
        Assertions.assertEquals(0L, cleanOrphanResp.getOrphanRowCount());
        Assertions.assertTrue(cleanOrphanResp.getSamples().isEmpty());

        // 5. Test applyDependencies: apply valid edges, verify persistence + idempotency + cycle rejection
        ApplyDepsRequest applyReq = new ApplyDepsRequest();
        applyReq.setEdges(Arrays.asList(
                depEdge("JOB_USER", "JOB_DEPT"),
                depEdge("JOB_ORDER", "JOB_USER")
        ));
        ApplyDepsResponse applyResp = implicitFkDiscoveryService.applyDependencies(projectId, applyReq);
        Assertions.assertEquals(2, applyResp.getAppliedCount());
        Assertions.assertEquals(0, applyResp.getSkippedCount());
        Assertions.assertEquals(0, applyResp.getRejectedCount());

        // Verify persisted dependsOnJson on jobs
        List<MigMappingJob> persistedJobs = mappingJobService.listByProject(projectId);
        MigMappingJob userJob = findJobByCode(persistedJobs, "JOB_USER");
        MigMappingJob orderJob = findJobByCode(persistedJobs, "JOB_ORDER");
        Assertions.assertNotNull(userJob);
        Assertions.assertNotNull(orderJob);
        Assertions.assertTrue(userJob.getDependsOnJson() != null && userJob.getDependsOnJson().contains("JOB_DEPT"));
        Assertions.assertTrue(orderJob.getDependsOnJson() != null && orderJob.getDependsOnJson().contains("JOB_USER"));

        // Verify idempotency on repeated apply
        ApplyDepsResponse idempotentResp = implicitFkDiscoveryService.applyDependencies(projectId, applyReq);
        Assertions.assertEquals(0, idempotentResp.getAppliedCount());
        Assertions.assertEquals(2, idempotentResp.getSkippedCount());
        Assertions.assertEquals(0, idempotentResp.getRejectedCount());

        // Verify DAG cycle detection rejects JOB_DEPT -> JOB_ORDER (forms 3-node cycle) and self-loop JOB_USER -> JOB_USER
        ApplyDepsRequest cycleReq = new ApplyDepsRequest();
        cycleReq.setEdges(Arrays.asList(
                depEdge("JOB_DEPT", "JOB_ORDER"),
                depEdge("JOB_USER", "JOB_USER")
        ));
        ApplyDepsResponse cycleResp = implicitFkDiscoveryService.applyDependencies(projectId, cycleReq);
        Assertions.assertEquals(0, cycleResp.getAppliedCount());
        Assertions.assertEquals(2, cycleResp.getRejectedCount());
        Assertions.assertTrue(cycleResp.getRejected().get(0).getReason().contains("环"),
                "Cycle rejection must provide clear reason, got: " + cycleResp.getRejected().get(0).getReason());

        // 6. Test in-memory fingerprint cache (< 50ms hit) and forceRefresh bypass
        DiscoverRequest cacheReq = new DiscoverRequest();
        cacheReq.setSampleSize(300);
        cacheReq.setMinConfidence(0.55);
        cacheReq.setOnlyMappedTables(true);
        cacheReq.setForceRefresh(false);

        DiscoverResponse warm = implicitFkDiscoveryService.discover(projectId, cacheReq);
        Assertions.assertFalse(warm.isFromCache());
        ImplicitFkRelation userDeptAfterApply = findRelation(warm.getRelations(), "T_USER", "DEPT_ID", "T_DEPT", "ID");
        Assertions.assertNotNull(userDeptAfterApply);
        Assertions.assertTrue(userDeptAfterApply.isAlreadyInDag(), "After applyDeps, relation must reflect alreadyInDag=true");
        Assertions.assertFalse(userDeptAfterApply.isCanApplyDep());

        long cacheStart = System.currentTimeMillis();
        DiscoverResponse cachedHit = implicitFkDiscoveryService.discover(projectId, cacheReq);
        long cacheWallMs = System.currentTimeMillis() - cacheStart;
        Assertions.assertTrue(cachedHit.isFromCache(), "Second call with same signature must hit memory cache");
        Assertions.assertTrue(cacheWallMs < 50L && cachedHit.getElapsedMs() < 50L,
                "Cache hit must return in < 50ms, wall=" + cacheWallMs + "ms, reported=" + cachedHit.getElapsedMs() + "ms");

        cacheReq.setForceRefresh(true);
        DiscoverResponse forced = implicitFkDiscoveryService.discover(projectId, cacheReq);
        Assertions.assertFalse(forced.isFromCache(), "forceRefresh=true must bypass cache");
    }

    private void createSimpleJob(Long projectId, String jobCode, String jobName,
                                 String srcSchema, String srcTable,
                                 String tgtSchema, String tgtTable) throws Exception {
        MappingJobDsl dsl = new MappingJobDsl();
        dsl.setJobCode(jobCode);
        dsl.setJobName(jobName);
        dsl.setDependsOn(new ArrayList<String>());

        MappingJobDsl.SourceSpec src = new MappingJobDsl.SourceSpec();
        src.setMode("SINGLE");
        MappingJobDsl.TableRef base = new MappingJobDsl.TableRef();
        base.setAlias("t0");
        base.setSchema(srcSchema);
        base.setTable(srcTable);
        base.setPkColumns(Collections.singletonList("ID"));
        src.setBaseTable(base);
        dsl.setSource(src);

        MappingJobDsl.TargetTableSpec tgt = new MappingJobDsl.TargetTableSpec();
        tgt.setTargetId("t_main");
        tgt.setSchema(tgtSchema);
        tgt.setTable(tgtTable);
        MappingJobDsl.FieldMappingSpec fm = new MappingJobDsl.FieldMappingSpec();
        fm.setTargetCol("id");
        fm.setMode("DIRECT");
        fm.setSourceCol("ID");
        tgt.setFieldMappings(Collections.singletonList(fm));
        dsl.setTargets(Collections.singletonList(tgt));

        MigMappingJob job = new MigMappingJob();
        job.setProjectId(projectId);
        job.setJobCode(jobCode);
        job.setJobName(jobName);
        job.setEnabled(1);
        job.setDependsOnJson("[]");
        job.setDslJson(objectMapper.writeValueAsString(dsl));
        mappingJobService.save(job, "单测初始化任务", false, true);
    }

    private static DepEdgeInput depEdge(String childJobCode, String parentJobCode) {
        DepEdgeInput e = new DepEdgeInput();
        e.setChildJobCode(childJobCode);
        e.setParentJobCode(parentJobCode);
        return e;
    }

    private static ImplicitFkRelation findRelation(List<ImplicitFkRelation> list,
                                                   String childTable, String childCol,
                                                   String parentTable, String parentCol) {
        if (list == null) return null;
        for (ImplicitFkRelation r : list) {
            if (childTable.equalsIgnoreCase(r.getChildTable())
                    && childCol.equalsIgnoreCase(r.getChildColumn())
                    && parentTable.equalsIgnoreCase(r.getParentTable())
                    && parentCol.equalsIgnoreCase(r.getParentColumn())) {
                return r;
            }
        }
        return null;
    }

    private static MigMappingJob findJobByCode(List<MigMappingJob> jobs, String code) {
        for (MigMappingJob j : jobs) {
            if (code.equalsIgnoreCase(j.getJobCode())) {
                return j;
            }
        }
        return null;
    }
}
