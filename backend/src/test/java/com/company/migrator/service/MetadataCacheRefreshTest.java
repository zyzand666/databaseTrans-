package com.company.migrator.service;

import com.company.migrator.common.Result;
import com.company.migrator.controller.DatasourceController;
import com.company.migrator.entity.MigDatasource;
import com.company.migrator.entity.MigProject;
import com.company.migrator.spi.model.TableMeta;
import com.company.migrator.spi.model.TableSummary;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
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
public class MetadataCacheRefreshTest {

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
    private MetadataService metadataService;

    @Autowired
    private MappingJobService mappingJobService;

    @Autowired
    private LineageService lineageService;

    @Autowired
    private ImplicitFkDiscoveryService implicitFkDiscoveryService;

    @Autowired
    private DatasourceController datasourceController;

    @Test
    void testEvictDatasourceCacheAndAllCaches() throws Exception {
        String srcUrl = "jdbc:h2:mem:cache_src_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1;DATABASE_TO_UPPER=TRUE";
        String tgtUrl = "jdbc:h2:mem:cache_tgt_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1;DATABASE_TO_UPPER=TRUE";

        try (Connection sc = DriverManager.getConnection(srcUrl, "sa", "");
             Statement st = sc.createStatement()) {
            st.execute("CREATE TABLE T_EXISTING (ID BIGINT PRIMARY KEY, CODE VARCHAR(32))");
            st.execute("CREATE INDEX IDX_T_EXISTING_CODE ON T_EXISTING(CODE)");
        }
        try (Connection tc = DriverManager.getConnection(tgtUrl, "sa", "");
             Statement st = tc.createStatement()) {
            st.execute("CREATE TABLE T_EXISTING (ID BIGINT PRIMARY KEY, CODE VARCHAR(32))");
        }

        MigDatasource srcDs = createH2Ds("CACHE_SRC_" + System.nanoTime(), "SOURCE", srcUrl);
        MigDatasource tgtDs = createH2Ds("CACHE_TGT_" + System.nanoTime(), "TARGET", tgtUrl);

        MigProject proj = new MigProject();
        proj.setProjectCode("CACHE_PROJ_" + System.nanoTime());
        proj.setName("缓存清理测试项目");
        proj.setSourceDsId(srcDs.getId());
        proj.setSourceSchema("PUBLIC");
        proj.setTargetDsId(tgtDs.getId());
        proj.setTargetSchema("PUBLIC");
        proj = projectService.create(proj);

        // Clean slate before warming
        metadataService.evictAllCaches();

        // Warm ALL cache types for srcDs:
        // 1. schemas
        List<String> schemas = metadataService.listSchemas(srcDs.getId(), false);
        Assertions.assertFalse(schemas.isEmpty());
        // 2. tables
        List<TableSummary> tablesBefore = metadataService.listTables(srcDs.getId(), "PUBLIC", false);
        Assertions.assertEquals(1, tablesBefore.size());
        // 3. existing table
        TableMeta existingMeta = metadataService.inspectTable(srcDs.getId(), "PUBLIC", "T_EXISTING", false);
        Assertions.assertEquals(2, existingMeta.getColumns().size());
        // 4. absent table -> populates MISSING_TABLE_SENTINEL negative cache
        Map<String, TableMeta> absentBatch = metadataService.inspectTablesBatch(
                srcDs.getId(), "PUBLIC", Collections.singletonList("T_LATER_CREATED"), false);
        Assertions.assertTrue(absentBatch.isEmpty());
        // 5. secondary indexes
        Map<String, List<MetadataService.SecondaryIndexMeta>> idxMap = metadataService.inspectSecondaryIndexesBatch(
                srcDs.getId(), "PUBLIC", Collections.singletonList("T_EXISTING"), false);
        Assertions.assertNotNull(idxMap);
        // 6. sequences
        List<MetadataService.SequenceObjectMeta> seqs = metadataService.listSequences(srcDs.getId(), "PUBLIC", false);
        Assertions.assertNotNull(seqs);
        // 7. precheck (key = srcDsId|tgtDsId|precheck|...)
        MetadataService.PrecheckReport precheck = metadataService.runProjectPrecheck(proj.getId(), false);
        Assertions.assertEquals(1, precheck.getSourceTableCount());

        // Now create a brand-new table in H2 source DB
        try (Connection sc = DriverManager.getConnection(srcUrl, "sa", "");
             Statement st = sc.createStatement()) {
            st.execute("CREATE TABLE T_LATER_CREATED (ID BIGINT PRIMARY KEY, LABEL VARCHAR(64))");
        }

        // Before eviction: cached tables list AND MISSING_TABLE_SENTINEL hide the new table
        Assertions.assertEquals(1, metadataService.listTables(srcDs.getId(), "PUBLIC", false).size());
        TableMeta negativeCached = metadataService.inspectTable(srcDs.getId(), "PUBLIC", "T_LATER_CREATED", false);
        Assertions.assertTrue(negativeCached.getColumns() == null || negativeCached.getColumns().isEmpty(),
                "Expected negative cache sentinel before eviction");

        // Evict srcDs cache -> must clear schemas, tables, table (+ negative sentinel), idx, sequences, precheck
        int evictedSrc = metadataService.evictDatasourceCache(srcDs.getId());
        Assertions.assertTrue(evictedSrc >= 7, "Expected >= 7 evicted entries for srcDs, got: " + evictedSrc);

        // Immediately after eviction, newly created table must be visible in listTables, inspectTable, and precheck
        List<TableSummary> tablesAfter = metadataService.listTables(srcDs.getId(), "PUBLIC", false);
        Assertions.assertEquals(2, tablesAfter.size());
        TableMeta freshMeta = metadataService.inspectTable(srcDs.getId(), "PUBLIC", "T_LATER_CREATED", false);
        Assertions.assertEquals(2, freshMeta.getColumns().size());

        MetadataService.PrecheckReport precheckAfter = metadataService.runProjectPrecheck(proj.getId(), false);
        Assertions.assertEquals(2, precheckAfter.getSourceTableCount());

        // Verify evictDatasourceCache(tgtDsId) also removes precheck entry matching "|tgtDsId|"
        int evictedTgt = metadataService.evictDatasourceCache(tgtDs.getId());
        Assertions.assertTrue(evictedTgt >= 1, "Expected tgtDs eviction to remove target & precheck entries");

        // Verify evictAllCaches clears everything and returns exact count
        int evictedAll = metadataService.evictAllCaches();
        Assertions.assertTrue(evictedAll >= 2, "Expected remaining srcDs entries to be evicted by evictAllCaches");
        Assertions.assertEquals(0, metadataService.evictAllCaches());
    }

    @Test
    void testDatasourceControllerRefreshEndpointsAndDerivedCaches() throws Exception {
        String srcUrl = "jdbc:h2:mem:ctrl_src_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1;DATABASE_TO_UPPER=TRUE";
        String tgtUrl = "jdbc:h2:mem:ctrl_tgt_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1;DATABASE_TO_UPPER=TRUE";

        try (Connection sc = DriverManager.getConnection(srcUrl, "sa", "");
             Statement st = sc.createStatement()) {
            st.execute("CREATE TABLE T_USERS (ID BIGINT PRIMARY KEY, NAME VARCHAR(50))");
        }
        try (Connection tc = DriverManager.getConnection(tgtUrl, "sa", "");
             Statement st = tc.createStatement()) {
            st.execute("CREATE TABLE T_USERS (ID BIGINT PRIMARY KEY, NAME VARCHAR(50))");
        }

        MigDatasource srcDs = createH2Ds("CTRL_SRC_" + System.nanoTime(), "SOURCE", srcUrl);
        MigDatasource tgtDs = createH2Ds("CTRL_TGT_" + System.nanoTime(), "TARGET", tgtUrl);

        MigProject proj = new MigProject();
        proj.setProjectCode("CTRL_PROJ_" + System.nanoTime());
        proj.setName("控制器缓存刷新测试");
        proj.setSourceDsId(srcDs.getId());
        proj.setSourceSchema("PUBLIC");
        proj.setTargetDsId(tgtDs.getId());
        proj.setTargetSchema("PUBLIC");
        proj = projectService.create(proj);

        // Generate 1 job so lineage graph is non-empty and cacheable
        MappingJobService.BatchGenerateItem item = new MappingJobService.BatchGenerateItem();
        item.setSourceTable("T_USERS");
        item.setTargetTable("T_USERS");
        MappingJobService.BatchGenerateReq genReq = new MappingJobService.BatchGenerateReq();
        genReq.setItems(Collections.singletonList(item));
        mappingJobService.batchGenerate(proj.getId(), genReq);

        // Warm metadata + lineage + implicit FK caches
        metadataService.listTables(srcDs.getId(), "PUBLIC", false);
        LineageService.ProjectLineageGraph g1 = lineageService.buildProjectLineage(proj.getId(), false);
        Assertions.assertFalse(g1.isFromCache());
        LineageService.ProjectLineageGraph g2 = lineageService.buildProjectLineage(proj.getId(), false);
        Assertions.assertTrue(g2.isFromCache(), "Second lineage call should hit graphCache");

        ImplicitFkDiscoveryService.DiscoverRequest fkReq = new ImplicitFkDiscoveryService.DiscoverRequest();
        fkReq.setOnlyMappedTables(Boolean.TRUE);
        ImplicitFkDiscoveryService.DiscoverResponse fk1 = implicitFkDiscoveryService.discover(proj.getId(), fkReq);
        Assertions.assertFalse(fk1.isFromCache());
        ImplicitFkDiscoveryService.DiscoverResponse fk2 = implicitFkDiscoveryService.discover(proj.getId(), fkReq);
        Assertions.assertTrue(fk2.isFromCache(), "Second FK discovery call should hit discoverCache");

        // Call POST /api/datasources/{id}/refresh-cache
        Result<MetadataService.CacheRefreshResult> singleRes = datasourceController.refreshCache(srcDs.getId());
        Assertions.assertEquals(0, singleRes.getCode());
        Assertions.assertNotNull(singleRes.getData());
        Assertions.assertEquals(srcDs.getId(), singleRes.getData().getDatasourceId());
        Assertions.assertEquals(srcDs.getName(), singleRes.getData().getDatasourceName());
        Assertions.assertTrue(singleRes.getData().getEvictedMetadataCount() > 0);
        Assertions.assertEquals(1, singleRes.getData().getEvictedDerivedProjects());
        Assertions.assertNotNull(singleRes.getData().getRefreshedAt());
        Assertions.assertTrue(singleRes.getData().getRefreshedAt().matches("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}"));

        // Lineage & FK caches must be invalidated now (fromCache == false)
        LineageService.ProjectLineageGraph g3 = lineageService.buildProjectLineage(proj.getId(), false);
        Assertions.assertFalse(g3.isFromCache(), "Lineage cache should have been evicted");
        ImplicitFkDiscoveryService.DiscoverResponse fk3 = implicitFkDiscoveryService.discover(proj.getId(), fkReq);
        Assertions.assertFalse(fk3.isFromCache(), "Implicit FK cache should have been evicted");

        // Re-warm and call POST /api/datasources/refresh-cache-all
        // Even with BOTH lineage and multiple FK cache entries on the same project, distinct project count must be 1
        ImplicitFkDiscoveryService.DiscoverRequest fkReqAll = new ImplicitFkDiscoveryService.DiscoverRequest();
        fkReqAll.setOnlyMappedTables(Boolean.FALSE);
        implicitFkDiscoveryService.discover(proj.getId(), fkReqAll);
        metadataService.listTables(srcDs.getId(), "PUBLIC", false);
        Result<MetadataService.CacheRefreshResult> allRes = datasourceController.refreshCacheAll();
        Assertions.assertEquals(0, allRes.getCode());
        Assertions.assertNotNull(allRes.getData());
        Assertions.assertNull(allRes.getData().getDatasourceId());
        Assertions.assertEquals("全部数据源", allRes.getData().getDatasourceName());
        Assertions.assertTrue(allRes.getData().getEvictedMetadataCount() > 0);
        Assertions.assertEquals(1, allRes.getData().getEvictedDerivedProjects(),
                "Distinct evicted project count must deduplicate lineage + multiple FK entries for the same project");
        Assertions.assertNotNull(allRes.getData().getRefreshedAt());
    }

    private MigDatasource createH2Ds(String name, String role, String url) {
        DatasourceService.DatasourceUpsertReq req = new DatasourceService.DatasourceUpsertReq();
        req.setName(name);
        req.setRole(role);
        req.setDbType("H2");
        req.setJdbcUrl(url);
        req.setUsername("sa");
        req.setPassword("");
        req.setDefaultSchema("PUBLIC");
        return datasourceService.create(req);
    }
}
