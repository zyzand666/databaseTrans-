package com.company.migrator.service;

import com.company.migrator.common.Result;
import com.company.migrator.config.MetaStoreSchemaInitializer;
import com.company.migrator.controller.OverviewController;
import com.company.migrator.entity.MigBusinessModule;
import com.company.migrator.entity.MigDatasource;
import com.company.migrator.entity.MigProject;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Arrays;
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
public class BusinessModuleServiceTest {

    @TempDir
    static Path tempWorkDir;

    @DynamicPropertySource
    static void overrideProps(DynamicPropertyRegistry registry) {
        registry.add("migrator.work-dir", () -> tempWorkDir.toAbsolutePath().toString());
        registry.add("migrator.drivers-dir", () -> tempWorkDir.resolve("drivers").toAbsolutePath().toString());
    }

    @Autowired
    private BusinessModuleService businessModuleService;

    @Autowired
    private DatasourceService datasourceService;

    @Autowired
    private ProjectService projectService;

    @Autowired
    private OverviewController overviewController;

    private DatasourceService.DatasourceUpsertReq buildDsReq(String name, String role) {
        DatasourceService.DatasourceUpsertReq req = new DatasourceService.DatasourceUpsertReq();
        req.setName(name);
        req.setRole(role);
        req.setDbType("H2");
        req.setHost("localhost");
        req.setPort(0);
        req.setDatabaseName("PUBLIC");
        req.setDefaultSchema("PUBLIC");
        req.setJdbcUrl("jdbc:h2:mem:mod_ds_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
        req.setDriverClass("org.h2.Driver");
        req.setUsername("sa");
        req.setPassword("secret");
        return req;
    }

    @Test
    void testV7MultiDialectDdlAndIdempotency() throws Exception {
        String[] dialects = new String[]{"DM8", "OPENGAUSS", "POSTGRESQL", "MYSQL", "ORACLE", "H2"};
        for (String dt : dialects) {
            String ddl = MetaStoreSchemaInitializer.generateFullDdlScript(dt, "MIG_CTRL");
            Assertions.assertTrue(ddl.contains("增量版本 V7"), dt + " should include V7 section");
            String upper = ddl.toUpperCase();
            Assertions.assertTrue(upper.contains("MIGZYZ_BUSINESS_MODULE"), dt + " missing migzyz_business_module");
            Assertions.assertTrue(upper.contains("UK_MIGZYZ_MODULE_CODE"), dt + " missing uk_migzyz_module_code");
            Assertions.assertTrue(upper.contains("IDX_MIGZYZ_MODULE_DEL_SORT"), dt + " missing idx_migzyz_module_del_sort");
            Assertions.assertTrue(upper.contains("MODULE_ID"), dt + " missing module_id column");
            Assertions.assertTrue(upper.contains("SORT_ORDER"), dt + " missing sort_order column");
            Assertions.assertTrue(upper.contains("IDX_MIGZYZ_PRJ_MOD_SORT"), dt + " missing idx_migzyz_prj_mod_sort");
        }

        Assertions.assertEquals(15, MetaStoreSchemaInitializer.TABLES.size());
        Assertions.assertEquals(19, MetaStoreSchemaInitializer.allManagedTables().size());

        String memUrl = "jdbc:h2:mem:v7_idempotent_test_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1";
        try (Connection conn = DriverManager.getConnection(memUrl, "sa", "")) {
            int first = MetaStoreSchemaInitializer.ensureSchema(conn, "H2", null);
            Assertions.assertEquals(19, first);
            try (Statement st = conn.createStatement()) {
                st.executeUpdate("INSERT INTO migzyz_business_module (id, module_code, name, color_tone, sort_order) "
                        + "VALUES (70001, 'MOD_CREDIT', '信贷核心', 'indigo', 1)");
            }
            int second = MetaStoreSchemaInitializer.ensureSchema(conn, "H2", null);
            Assertions.assertEquals(0, second);
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM migzyz_business_module WHERE id = 70001")) {
                Assertions.assertTrue(rs.next());
                Assertions.assertEquals(1L, rs.getLong(1));
            }
        }
    }

    @Test
    void testModuleCrudProjectGroupingOrderingCloneMoveAndOverview() {
        MigDatasource srcDs = datasourceService.create(buildDsReq("DS_MOD_SRC_" + System.nanoTime(), "SOURCE"));
        MigDatasource tgtDs = datasourceService.create(buildDsReq("DS_MOD_TGT_" + System.nanoTime(), "TARGET"));

        // 1. Create two modules (auto code + explicit lowercase code normalized to uppercase)
        MigBusinessModule req1 = new MigBusinessModule();
        req1.setName("信贷核心模块_" + System.nanoTime());
        req1.setModuleCode("mod_credit_" + System.nanoTime() % 100000);
        req1.setOwner("信贷组");
        req1.setDefaultSourceDsId(srcDs.getId());
        req1.setDefaultSourceSchema("OLD_CREDIT");
        req1.setDefaultTargetDsId(tgtDs.getId());
        req1.setDefaultTargetSchema("NEW_CREDIT");
        MigBusinessModule m1 = businessModuleService.create(req1);
        Assertions.assertEquals(req1.getModuleCode().toUpperCase(), m1.getModuleCode());
        Assertions.assertEquals("indigo", m1.getColorTone());
        Assertions.assertTrue(m1.getSortOrder() >= 1);

        MigBusinessModule req2 = new MigBusinessModule();
        req2.setName("财务核算模块_" + System.nanoTime());
        req2.setColorTone("green");
        MigBusinessModule m2 = businessModuleService.create(req2);
        Assertions.assertTrue(m2.getModuleCode().startsWith("MOD_"));
        Assertions.assertTrue(m2.getSortOrder() > m1.getSortOrder());

        // 2. Update module allowing clearing default datasource/schema
        MigBusinessModule upd1 = new MigBusinessModule();
        upd1.setName(m1.getName());
        upd1.setModuleCode(m1.getModuleCode());
        upd1.setOwner("信贷核心组");
        upd1.setColorTone("blue");
        upd1.setDefaultSourceDsId(null);
        upd1.setDefaultSourceSchema(null);
        upd1.setDefaultTargetDsId(tgtDs.getId());
        upd1.setDefaultTargetSchema("NEW_CREDIT_V2");
        MigBusinessModule m1After = businessModuleService.update(m1.getId(), upd1);
        Assertions.assertNull(m1After.getDefaultSourceDsId());
        Assertions.assertNull(m1After.getDefaultSourceSchema());
        Assertions.assertEquals(tgtDs.getId(), m1After.getDefaultTargetDsId());
        Assertions.assertEquals("blue", m1After.getColorTone());

        // 3. Create 2 batches inside m1 (auto-increment sortOrder = 1, 2) + 1 ungrouped batch
        MigProject p1Req = new MigProject();
        p1Req.setName("信贷第一批_" + System.nanoTime());
        p1Req.setModuleId(m1.getId());
        p1Req.setSourceDsId(srcDs.getId());
        p1Req.setSourceSchema("SRC1");
        p1Req.setTargetDsId(tgtDs.getId());
        p1Req.setTargetSchema("TGT1");
        MigProject p1 = projectService.create(p1Req);
        Assertions.assertEquals(Integer.valueOf(1), p1.getSortOrder());

        MigProject p2Req = new MigProject();
        p2Req.setName("信贷第二批_" + System.nanoTime());
        p2Req.setModuleId(m1.getId());
        p2Req.setSourceDsId(srcDs.getId());
        p2Req.setSourceSchema("SRC2");
        p2Req.setTargetDsId(tgtDs.getId());
        p2Req.setTargetSchema("TGT2");
        MigProject p2 = projectService.create(p2Req);
        Assertions.assertEquals(Integer.valueOf(2), p2.getSortOrder());

        MigProject puReq = new MigProject();
        puReq.setName("未分组批次_" + System.nanoTime());
        puReq.setSourceDsId(srcDs.getId());
        puReq.setSourceSchema("SRCU");
        puReq.setTargetDsId(tgtDs.getId());
        puReq.setTargetSchema("TGTU");
        MigProject pu = projectService.create(puReq);
        Assertions.assertNull(pu.getModuleId());

        // 4. Verify ordinary update with moduleId == null preserves existing moduleId
        MigProject renameOnly = new MigProject();
        renameOnly.setName(p1.getName() + "_RENAME");
        MigProject p1Renamed = projectService.update(p1.getId(), renameOnly);
        Assertions.assertEquals(m1.getId(), p1Renamed.getModuleId());

        // 5. Clone inherits moduleId and gets sortOrder = 3
        ProjectService.CloneProjectReq cloneReq = new ProjectService.CloneProjectReq();
        cloneReq.setProjectCode("PRJ_CLONE_MOD_" + System.nanoTime() % 100000);
        cloneReq.setProjectName("信贷第三批克隆_" + System.nanoTime());
        MigProject p3 = projectService.cloneProject(p1.getId(), cloneReq);
        Assertions.assertEquals(m1.getId(), p3.getModuleId());
        Assertions.assertEquals(Integer.valueOf(3), p3.getSortOrder());

        // 6. Filter by moduleId -> sorted by sortOrder ASC (p1, p2, p3)
        ProjectService.ProjectPageResult modPage = projectService.pageProjects(null, null, null, m1.getId(), null, 1, 20);
        Assertions.assertEquals(3L, modPage.getTotal());
        Assertions.assertEquals(p1.getId(), modPage.getRecords().get(0).getId());
        Assertions.assertEquals(p2.getId(), modPage.getRecords().get(1).getId());
        Assertions.assertEquals(p3.getId(), modPage.getRecords().get(2).getId());

        // 7. Reorder projects inside m1 -> (p3, p1, p2)
        projectService.reorderProjects(m1.getId(), Arrays.asList(p3.getId(), p1.getId(), p2.getId()));
        ProjectService.ProjectPageResult modPageReordered = projectService.pageProjects(null, null, null, m1.getId(), null, 1, 20);
        Assertions.assertEquals(p3.getId(), modPageReordered.getRecords().get(0).getId());
        Assertions.assertEquals(p1.getId(), modPageReordered.getRecords().get(1).getId());
        Assertions.assertEquals(p2.getId(), modPageReordered.getRecords().get(2).getId());

        // 8. Filter ungrouped=true
        ProjectService.ProjectPageResult ungroupedPage = projectService.pageProjects(null, null, null, null, Boolean.TRUE, 1, 50);
        boolean foundPu = false;
        for (MigProject rec : ungroupedPage.getRecords()) {
            Assertions.assertNull(rec.getModuleId());
            if (pu.getId().equals(rec.getId())) {
                foundPu = true;
            }
        }
        Assertions.assertTrue(foundPu);

        // 9. Batch move p3 and pu into m2
        int moved = projectService.batchMoveModule(Arrays.asList(p3.getId(), pu.getId()), m2.getId());
        Assertions.assertEquals(2, moved);
        ProjectService.ProjectPageResult m2Page = projectService.pageProjects(null, null, null, m2.getId(), null, 1, 20);
        Assertions.assertEquals(2L, m2Page.getTotal());
        Assertions.assertEquals(p3.getId(), m2Page.getRecords().get(0).getId());
        Assertions.assertEquals(pu.getId(), m2Page.getRecords().get(1).getId());

        // 10. Reorder modules (m2 before m1) & verify listModules aggregation + overview payload
        businessModuleService.reorder(Arrays.asList(m2.getId(), m1.getId()));
        List<BusinessModuleService.BusinessModuleVo> modList = businessModuleService.listModules();
        int idxM1 = -1;
        int idxM2 = -1;
        BusinessModuleService.BusinessModuleVo m1Vo = null;
        for (int i = 0; i < modList.size(); i++) {
            if (m1.getId().equals(modList.get(i).getId())) {
                idxM1 = i;
                m1Vo = modList.get(i);
            }
            if (m2.getId().equals(modList.get(i).getId())) {
                idxM2 = i;
            }
        }
        Assertions.assertTrue(idxM2 >= 0 && idxM1 > idxM2, "m2 should be ordered before m1");
        Assertions.assertNotNull(m1Vo);
        Assertions.assertEquals(2, m1Vo.getBatchCount());
        Assertions.assertEquals(tgtDs.getName(), m1Vo.getDefaultTargetDsName());

        Result<OverviewController.OverviewProgressPayload> ovRes = overviewController.batchesProgress(false);
        Assertions.assertNotNull(ovRes.getData());
        Assertions.assertTrue(ovRes.getData().getSummary().getTotalModules() >= 2);
        Assertions.assertNotNull(ovRes.getData().getModules());
        boolean foundP1WithMod = false;
        for (OverviewController.BatchProgressItem item : ovRes.getData().getItems()) {
            if (p1.getId().equals(item.getProjectId())) {
                Assertions.assertEquals(m1.getId(), item.getModuleId());
                Assertions.assertEquals(m1.getName(), item.getModuleName());
                Assertions.assertEquals("blue", item.getModuleColorTone());
                foundP1WithMod = true;
            }
        }
        Assertions.assertTrue(foundP1WithMod);

        // 11. Delete m1 -> detaches p1 & p2 into ungrouped WITHOUT deleting them!
        businessModuleService.delete(m1.getId());
        MigProject p1AfterDel = projectService.getById(p1.getId());
        MigProject p2AfterDel = projectService.getById(p2.getId());
        Assertions.assertNull(p1AfterDel.getModuleId());
        Assertions.assertNull(p2AfterDel.getModuleId());

        // Move p3 to ungrouped via batchMoveModule(targetModuleId = null)
        int ungroupedMoved = projectService.batchMoveModule(Collections.singletonList(p3.getId()), null);
        Assertions.assertEquals(1, ungroupedMoved);
        Assertions.assertNull(projectService.getById(p3.getId()).getModuleId());
    }
}
