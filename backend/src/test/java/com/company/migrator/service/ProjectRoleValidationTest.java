package com.company.migrator.service;

import com.company.migrator.common.BizException;
import com.company.migrator.common.Result;
import com.company.migrator.controller.SystemController;
import com.company.migrator.entity.MigDatasource;
import com.company.migrator.entity.MigProject;
import com.company.migrator.mapper.MigDatasourceMapper;
import com.company.migrator.mcp.McpToolDefinition;
import com.company.migrator.mcp.McpToolService;
import java.nio.file.Path;
import java.util.LinkedHashMap;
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
public class ProjectRoleValidationTest {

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
    private MigDatasourceMapper datasourceMapper;

    @Autowired
    private SystemController systemController;

    @Autowired
    private McpToolService mcpToolService;

    private DatasourceService.DatasourceUpsertReq buildDsReq(String name, String role, String jdbcUrl) {
        DatasourceService.DatasourceUpsertReq req = new DatasourceService.DatasourceUpsertReq();
        req.setName(name);
        req.setRole(role);
        req.setDbType("H2");
        req.setHost("localhost");
        req.setPort(0);
        req.setDatabaseName("PUBLIC");
        req.setDefaultSchema("PUBLIC");
        req.setJdbcUrl(jdbcUrl != null ? jdbcUrl : ("jdbc:h2:mem:role_test_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1"));
        req.setDriverClass("org.h2.Driver");
        req.setUsername("sa");
        req.setPassword("secret");
        return req;
    }

    private MigProject buildProjectReq(String code, String name, Long sourceDsId, Long targetDsId) {
        MigProject p = new MigProject();
        p.setProjectCode(code);
        p.setName(name);
        p.setSourceDsId(sourceDsId);
        p.setSourceSchema("SRC_SCH");
        p.setTargetDsId(targetDsId);
        p.setTargetSchema("TGT_SCH");
        return p;
    }

    @Test
    void testDatasourceRoleWhitelistNormalizationAndInvalidRejection() {
        Assertions.assertEquals("BOTH", DatasourceService.normalizeAndValidateRole(null));
        Assertions.assertEquals("BOTH", DatasourceService.normalizeAndValidateRole("   "));
        Assertions.assertEquals("SOURCE", DatasourceService.normalizeAndValidateRole(" source "));
        Assertions.assertEquals("TARGET", DatasourceService.normalizeAndValidateRole("TaRgEt"));
        Assertions.assertEquals("BOTH", DatasourceService.normalizeAndValidateRole("both"));

        BizException invalidEx = Assertions.assertThrows(BizException.class,
                () -> DatasourceService.normalizeAndValidateRole("READONLY"));
        Assertions.assertTrue(invalidEx.getMessage().contains("数据源用途仅支持 SOURCE、TARGET 或 BOTH"));

        // Creating via DatasourceService normalizes role and rejects invalid role
        MigDatasource dsDefault = datasourceService.create(buildDsReq("DS_NORM_BLANK_" + System.nanoTime(), "  ", null));
        Assertions.assertEquals("BOTH", dsDefault.getRole());

        MigDatasource dsLower = datasourceService.create(buildDsReq("DS_NORM_LOWER_" + System.nanoTime(), " source ", null));
        Assertions.assertEquals("SOURCE", dsLower.getRole());

        BizException createBadEx = Assertions.assertThrows(BizException.class,
                () -> datasourceService.create(buildDsReq("DS_NORM_BAD_" + System.nanoTime(), "ADMIN", null)));
        Assertions.assertTrue(createBadEx.getMessage().contains("SOURCE、TARGET 或 BOTH"));
    }

    @Test
    void testDatasourceRoleNarrowingBlockedByActiveProjectReferences() {
        MigDatasource bothSrc = datasourceService.create(buildDsReq("DS_NARROW_SRC_" + System.nanoTime(), "BOTH", null));
        MigDatasource bothTgt = datasourceService.create(buildDsReq("DS_NARROW_TGT_" + System.nanoTime(), "BOTH", null));

        String projName = "引用拦截测试项目_" + System.nanoTime();
        MigProject proj = projectService.create(buildProjectReq(
                "PRJ_NARROW_" + System.nanoTime(), projName, bothSrc.getId(), bothTgt.getId()));

        // Narrowing source-referenced BOTH -> TARGET must fail and mention project name
        DatasourceService.DatasourceUpsertReq toTarget = buildDsReq(bothSrc.getName(), "TARGET", null);
        BizException srcNarrowEx = Assertions.assertThrows(BizException.class,
                () -> datasourceService.update(bothSrc.getId(), toTarget));
        Assertions.assertTrue(srcNarrowEx.getMessage().contains(projName), srcNarrowEx.getMessage());
        Assertions.assertTrue(srcNarrowEx.getMessage().contains("来源库"), srcNarrowEx.getMessage());

        // Narrowing source-referenced BOTH -> SOURCE is allowed
        DatasourceService.DatasourceUpsertReq toSourceOk = buildDsReq(bothSrc.getName(), "SOURCE", null);
        MigDatasource updatedSrc = datasourceService.update(bothSrc.getId(), toSourceOk);
        Assertions.assertEquals("SOURCE", updatedSrc.getRole());

        // Widening SOURCE -> BOTH is always allowed
        DatasourceService.DatasourceUpsertReq backToBoth = buildDsReq(bothSrc.getName(), "BOTH", null);
        Assertions.assertEquals("BOTH", datasourceService.update(bothSrc.getId(), backToBoth).getRole());

        // Narrowing target-referenced BOTH -> SOURCE must fail and mention project name
        DatasourceService.DatasourceUpsertReq toSourceBad = buildDsReq(bothTgt.getName(), "SOURCE", null);
        BizException tgtNarrowEx = Assertions.assertThrows(BizException.class,
                () -> datasourceService.update(bothTgt.getId(), toSourceBad));
        Assertions.assertTrue(tgtNarrowEx.getMessage().contains(projName), tgtNarrowEx.getMessage());
        Assertions.assertTrue(tgtNarrowEx.getMessage().contains("目标库"), tgtNarrowEx.getMessage());

        // Narrowing target-referenced BOTH -> TARGET is allowed
        DatasourceService.DatasourceUpsertReq toTargetOk = buildDsReq(bothTgt.getName(), "TARGET", null);
        Assertions.assertEquals("TARGET", datasourceService.update(bothTgt.getId(), toTargetOk).getRole());

        // After soft-deleting the project, narrowing bothSrc -> TARGET is allowed (only active projects block)
        projectService.delete(proj.getId());
        MigDatasource narrowedAfterDelete = datasourceService.update(bothSrc.getId(), toTarget);
        Assertions.assertEquals("TARGET", narrowedAfterDelete.getRole());
    }

    @Test
    void testProjectCreateUpdateRoleMatrixAndFailClosedDefaultAndLegacyExemption() {
        MigDatasource srcOnly = datasourceService.create(buildDsReq("DS_MAT_SRC_" + System.nanoTime(), "SOURCE", null));
        MigDatasource tgtOnly = datasourceService.create(buildDsReq("DS_MAT_TGT_" + System.nanoTime(), "TARGET", null));
        MigDatasource tgtOnly2 = datasourceService.create(buildDsReq("DS_MAT_TGT2_" + System.nanoTime(), "TARGET", null));
        MigDatasource bothDs = datasourceService.create(buildDsReq("DS_MAT_BOTH_" + System.nanoTime(), "BOTH", null));

        // 1. Default create(req) is fail-closed: nonexistent datasource ID rejected
        BizException missingEx = Assertions.assertThrows(BizException.class, () ->
                projectService.create(buildProjectReq("PRJ_MISS_" + System.nanoTime(), "不存在源库_" + System.nanoTime(),
                        99999991L, tgtOnly.getId())));
        Assertions.assertTrue(missingEx.getMessage().contains("源数据源不存在"), missingEx.getMessage());

        // 2. Valid combinations: SOURCE->TARGET, BOTH->BOTH, SOURCE->BOTH, BOTH->TARGET
        MigProject p1 = projectService.create(buildProjectReq("PRJ_M1_" + System.nanoTime(), "矩阵1_" + System.nanoTime(), srcOnly.getId(), tgtOnly.getId()));
        MigProject p2 = projectService.create(buildProjectReq("PRJ_M2_" + System.nanoTime(), "矩阵2_" + System.nanoTime(), bothDs.getId(), bothDs.getId()));
        MigProject p3 = projectService.create(buildProjectReq("PRJ_M3_" + System.nanoTime(), "矩阵3_" + System.nanoTime(), srcOnly.getId(), bothDs.getId()));
        MigProject p4 = projectService.create(buildProjectReq("PRJ_M4_" + System.nanoTime(), "矩阵4_" + System.nanoTime(), bothDs.getId(), tgtOnly.getId()));
        Assertions.assertNotNull(p1.getId());
        Assertions.assertNotNull(p2.getId());
        Assertions.assertNotNull(p3.getId());
        Assertions.assertNotNull(p4.getId());

        // 3. Invalid combinations rejected: TARGET as source, SOURCE as target
        BizException tgtAsSrc = Assertions.assertThrows(BizException.class, () ->
                projectService.create(buildProjectReq("PRJ_BAD_S_" + System.nanoTime(), "错配源_" + System.nanoTime(), tgtOnly.getId(), tgtOnly.getId())));
        Assertions.assertTrue(tgtAsSrc.getMessage().contains("不能作为来源库"), tgtAsSrc.getMessage());

        BizException srcAsTgt = Assertions.assertThrows(BizException.class, () ->
                projectService.create(buildProjectReq("PRJ_BAD_T_" + System.nanoTime(), "错配目标_" + System.nanoTime(), srcOnly.getId(), srcOnly.getId())));
        Assertions.assertTrue(srcAsTgt.getMessage().contains("不能作为目标库"), srcAsTgt.getMessage());

        // 4. Strict whitelist rejects corrupted/illegal role value stored in DB
        MigDatasource corruptDs = datasourceService.create(buildDsReq("DS_CORRUPT_" + System.nanoTime(), "BOTH", null));
        MigDatasource rawCorrupt = datasourceMapper.selectById(corruptDs.getId());
        rawCorrupt.setRole("ILLEGAL_ROLE");
        datasourceMapper.updateById(rawCorrupt);

        BizException corruptAsSrc = Assertions.assertThrows(BizException.class, () ->
                projectService.create(buildProjectReq("PRJ_COR_S_" + System.nanoTime(), "脏角色源_" + System.nanoTime(), corruptDs.getId(), tgtOnly.getId())));
        Assertions.assertTrue(corruptAsSrc.getMessage().contains("数据源用途"), corruptAsSrc.getMessage());

        BizException corruptAsTgt = Assertions.assertThrows(BizException.class, () ->
                projectService.create(buildProjectReq("PRJ_COR_T_" + System.nanoTime(), "脏角色目标_" + System.nanoTime(), srcOnly.getId(), corruptDs.getId())));
        Assertions.assertTrue(corruptAsTgt.getMessage().contains("数据源用途"), corruptAsTgt.getMessage());

        // 5. Legacy project edit exemption: created bypassing validation (simulating legacy data)
        MigProject legacyProj = projectService.create(
                buildProjectReq("PRJ_LEG_" + System.nanoTime(), "存量旧项目_" + System.nanoTime(), tgtOnly.getId(), srcOnly.getId()),
                false);

        // Editing name/remark while keeping unchanged legacy sourceDsId/targetDsId succeeds (default update is fail-closed=true, exemption applies)
        MigProject editSameDs = new MigProject();
        editSameDs.setName(legacyProj.getName() + "_已改名");
        editSameDs.setRemark("仅修改备注");
        MigProject updatedLegacy = projectService.update(legacyProj.getId(), editSameDs);
        Assertions.assertEquals("仅修改备注", updatedLegacy.getRemark());

        // Changing sourceDsId to a DIFFERENT TARGET-only datasource is rejected even on legacy project
        MigProject editNewBadDs = new MigProject();
        editNewBadDs.setName(updatedLegacy.getName());
        editNewBadDs.setSourceDsId(tgtOnly2.getId());
        BizException changeBadEx = Assertions.assertThrows(BizException.class,
                () -> projectService.update(legacyProj.getId(), editNewBadDs));
        Assertions.assertTrue(changeBadEx.getMessage().contains("不能作为来源库"), changeBadEx.getMessage());
    }

    @Test
    void testCloneProjectEnforcesDatasourceRoleWithoutLegacyExemption() {
        MigDatasource srcOnly = datasourceService.create(buildDsReq("DS_CLONE_SRC_" + System.nanoTime(), "SOURCE", null));
        MigDatasource tgtOnly = datasourceService.create(buildDsReq("DS_CLONE_TGT_" + System.nanoTime(), "TARGET", null));

        // Legacy project with invalid role pair (TARGET as source, SOURCE as target)
        MigProject legacyProj = projectService.create(
                buildProjectReq("PRJ_CLONE_LEG_" + System.nanoTime(), "存量待克隆_" + System.nanoTime(), tgtOnly.getId(), srcOnly.getId()),
                false);

        // Cloning without overriding datasources MUST fail (no exemption inherited)
        ProjectService.CloneProjectReq badClone = new ProjectService.CloneProjectReq();
        badClone.setProjectCode("PRJ_CLONE_BAD_" + System.nanoTime());
        badClone.setProjectName("非法克隆批次_" + System.nanoTime());
        BizException cloneFailEx = Assertions.assertThrows(BizException.class,
                () -> projectService.cloneProject(legacyProj.getId(), badClone));
        Assertions.assertTrue(cloneFailEx.getMessage().contains("不能作为来源库"), cloneFailEx.getMessage());

        // Cloning with valid overridden sourceDsId and targetDsId succeeds
        ProjectService.CloneProjectReq goodClone = new ProjectService.CloneProjectReq();
        goodClone.setProjectCode("PRJ_CLONE_OK_" + System.nanoTime());
        goodClone.setProjectName("修正后克隆批次_" + System.nanoTime());
        goodClone.setSourceDsId(srcOnly.getId());
        goodClone.setTargetDsId(tgtOnly.getId());
        MigProject cloned = projectService.cloneProject(legacyProj.getId(), goodClone);
        Assertions.assertNotNull(cloned.getId());
        Assertions.assertEquals(srcOnly.getId(), cloned.getSourceDsId());
        Assertions.assertEquals(tgtOnly.getId(), cloned.getTargetDsId());
    }

    @Test
    void testRestoreProjectValidatesDatasourceExistenceAndRole() {
        MigDatasource dsSrc = datasourceService.create(buildDsReq("DS_RST_SRC_" + System.nanoTime(), "BOTH", null));
        MigDatasource dsTgt = datasourceService.create(buildDsReq("DS_RST_TGT_" + System.nanoTime(), "BOTH", null));

        MigProject proj = projectService.create(buildProjectReq(
                "PRJ_RST_" + System.nanoTime(), "回收站恢复测试_" + System.nanoTime(), dsSrc.getId(), dsTgt.getId()));

        // Soft-delete then immediately restore while datasources are valid -> succeeds
        projectService.delete(proj.getId());
        MigProject restored1 = projectService.restore(proj.getId());
        Assertions.assertEquals(proj.getId(), restored1.getId());

        // Soft-delete -> narrow sourceDs to TARGET -> restore MUST fail with role error
        projectService.delete(proj.getId());
        datasourceService.update(dsSrc.getId(), buildDsReq(dsSrc.getName(), "TARGET", null));
        BizException srcRoleEx = Assertions.assertThrows(BizException.class,
                () -> projectService.restore(proj.getId()));
        Assertions.assertTrue(srcRoleEx.getMessage().contains("无法恢复迁移批次"), srcRoleEx.getMessage());
        Assertions.assertTrue(srcRoleEx.getMessage().contains("不能作为来源库"), srcRoleEx.getMessage());

        // Widen sourceDs back to BOTH, narrow targetDs to SOURCE -> restore MUST fail with target role error
        datasourceService.update(dsSrc.getId(), buildDsReq(dsSrc.getName(), "BOTH", null));
        datasourceService.update(dsTgt.getId(), buildDsReq(dsTgt.getName(), "SOURCE", null));
        BizException tgtRoleEx = Assertions.assertThrows(BizException.class,
                () -> projectService.restore(proj.getId()));
        Assertions.assertTrue(tgtRoleEx.getMessage().contains("无法恢复迁移批次"), tgtRoleEx.getMessage());
        Assertions.assertTrue(tgtRoleEx.getMessage().contains("不能作为目标库"), tgtRoleEx.getMessage());

        // Delete targetDs (allowed because project is soft-deleted) -> restore MUST fail with deleted error
        datasourceService.delete(dsTgt.getId());
        BizException deletedDsEx = Assertions.assertThrows(BizException.class,
                () -> projectService.restore(proj.getId()));
        Assertions.assertTrue(deletedDsEx.getMessage().contains("目标数据源不存在或已被删除"), deletedDsEx.getMessage());
    }

    @Test
    void testResolveJdbcUrlForSaveRestoresInlinePasswordSegments() {
        // 1. Exact masked match preserves original
        String mysqlOrig = "jdbc:mysql://10.0.0.1:3306/db1?user=root&password=P@ss$word\\1&useSSL=false";
        String mysqlMasked = DatasourceService.maskJdbcUrl(mysqlOrig);
        Assertions.assertEquals("jdbc:mysql://10.0.0.1:3306/db1?user=root&password=******&useSSL=false", mysqlMasked);
        Assertions.assertEquals(mysqlOrig, DatasourceService.resolveJdbcUrlForSave(mysqlMasked, mysqlOrig));

        // 2. Host/port/db edited while keeping password=****** -> restores real password with $ and \ safely
        String mysqlEdited = "jdbc:mysql://10.0.0.2:3307/db2?user=root&password=******&useSSL=false";
        Assertions.assertEquals(
                "jdbc:mysql://10.0.0.2:3307/db2?user=root&password=P@ss$word\\1&useSSL=false",
                DatasourceService.resolveJdbcUrlForSave(mysqlEdited, mysqlOrig));

        // 3. Semicolon pwd=****** (case-insensitive) restored when host changed
        String sqlServerOrig = "jdbc:sqlserver://10.0.0.1:1433;databaseName=olddb;pwd=Sec$Ret99;encrypt=false";
        String sqlServerEdited = "jdbc:sqlserver://10.0.0.9:1433;databaseName=newdb;PWD=******;encrypt=false";
        Assertions.assertEquals(
                "jdbc:sqlserver://10.0.0.9:1433;databaseName=newdb;PWD=Sec$Ret99;encrypt=false",
                DatasourceService.resolveJdbcUrlForSave(sqlServerEdited, sqlServerOrig));

        // 4. passwd=****** restored when schema changed
        String dmOrig = "jdbc:dm://10.0.0.1:5236/OLD_SCH?user=SYSDBA&passwd=DmSecret123";
        String dmEdited = "jdbc:dm://10.0.0.2:5236/NEW_SCH?user=SYSDBA&passwd=******";
        Assertions.assertEquals(
                "jdbc:dm://10.0.0.2:5236/NEW_SCH?user=SYSDBA&passwd=DmSecret123",
                DatasourceService.resolveJdbcUrlForSave(dmEdited, dmOrig));

        // 5. URI userinfo ://user:******@ restored when host/port changed
        String pgOrig = "jdbc:postgresql://alice:Pg$Pass1@10.0.0.1:5432/db_a";
        String pgEdited = "jdbc:postgresql://alice:******@10.0.0.2:5433/db_b";
        Assertions.assertEquals(
                "jdbc:postgresql://alice:Pg$Pass1@10.0.0.2:5433/db_b",
                DatasourceService.resolveJdbcUrlForSave(pgEdited, pgOrig));

        // 6. Oracle user/******@ restored when host/service changed
        String oraOrig = "jdbc:oracle:thin:scott/Tiger$88@//10.0.0.1:1521/orcl";
        String oraEdited = "jdbc:oracle:thin:scott/******@//10.0.0.2:1522/orclpdb";
        Assertions.assertEquals(
                "jdbc:oracle:thin:scott/Tiger$88@//10.0.0.2:1522/orclpdb",
                DatasourceService.resolveJdbcUrlForSave(oraEdited, oraOrig));

        // 7. Explicitly typing a new password does NOT revert to old password
        String mysqlNewPwd = "jdbc:mysql://10.0.0.2:3307/db2?user=root&password=BrandNewPwd&useSSL=false";
        Assertions.assertEquals(mysqlNewPwd, DatasourceService.resolveJdbcUrlForSave(mysqlNewPwd, mysqlOrig));

        // 8. End-to-end DatasourceService.update persists restored password in DB
        MigDatasource created = datasourceService.create(
                buildDsReq("DS_INLINE_PWD_" + System.nanoTime(), "BOTH", mysqlOrig));
        Assertions.assertTrue(created.getJdbcUrl().contains("password=******"));
        DatasourceService.DatasourceUpsertReq editReq = buildDsReq(created.getName(), "BOTH", mysqlEdited);
        editReq.setPassword("******");
        datasourceService.update(created.getId(), editReq);
        MigDatasource persisted = datasourceService.getEntityRaw(created.getId());
        Assertions.assertEquals(
                "jdbc:mysql://10.0.0.2:3307/db2?user=root&password=P@ss$word\\1&useSSL=false",
                persisted.getJdbcUrl());
    }

    @Test
    void testSystemControllerCountsCacheInvalidatedOnWrites() {
        // Warm cache
        Map<String, Object> before = getSystemInfoData();
        long dsBefore = ((Number) before.get("datasourceCount")).longValue();
        long projBefore = ((Number) before.get("projectCount")).longValue();

        // Create datasource -> immediately visible without waiting 15s TTL
        MigDatasource ds1 = datasourceService.create(buildDsReq("DS_KPI_1_" + System.nanoTime(), "SOURCE", null));
        MigDatasource ds2 = datasourceService.create(buildDsReq("DS_KPI_2_" + System.nanoTime(), "TARGET", null));
        Map<String, Object> afterDsCreate = getSystemInfoData();
        Assertions.assertEquals(dsBefore + 2, ((Number) afterDsCreate.get("datasourceCount")).longValue());

        // Create project -> immediately visible
        MigProject p1 = projectService.create(buildProjectReq(
                "PRJ_KPI_1_" + System.nanoTime(), "KPI测试项目_" + System.nanoTime(), ds1.getId(), ds2.getId()));
        Map<String, Object> afterProjCreate = getSystemInfoData();
        Assertions.assertEquals(projBefore + 1, ((Number) afterProjCreate.get("projectCount")).longValue());

        // Clone project -> immediately visible
        ProjectService.CloneProjectReq cloneReq = new ProjectService.CloneProjectReq();
        cloneReq.setProjectCode("PRJ_KPI_CLONE_" + System.nanoTime());
        cloneReq.setProjectName("KPI克隆项目_" + System.nanoTime());
        MigProject p2 = projectService.cloneProject(p1.getId(), cloneReq);
        Map<String, Object> afterClone = getSystemInfoData();
        Assertions.assertEquals(projBefore + 2, ((Number) afterClone.get("projectCount")).longValue());

        // Soft-delete project -> immediately decremented
        projectService.delete(p2.getId());
        Map<String, Object> afterDelete = getSystemInfoData();
        Assertions.assertEquals(projBefore + 1, ((Number) afterDelete.get("projectCount")).longValue());

        // Restore project -> immediately incremented
        projectService.restore(p2.getId());
        Map<String, Object> afterRestore = getSystemInfoData();
        Assertions.assertEquals(projBefore + 2, ((Number) afterRestore.get("projectCount")).longValue());

        // Delete both projects + purge -> immediately decremented, then delete datasources -> immediately decremented
        projectService.delete(p2.getId());
        projectService.purgeDeletedProject(p2.getId());
        projectService.delete(p1.getId());
        projectService.purgeDeletedProject(p1.getId());
        Map<String, Object> afterPurge = getSystemInfoData();
        Assertions.assertEquals(projBefore, ((Number) afterPurge.get("projectCount")).longValue());

        datasourceService.delete(ds1.getId());
        datasourceService.delete(ds2.getId());
        Map<String, Object> afterDsDelete = getSystemInfoData();
        Assertions.assertEquals(dsBefore, ((Number) afterDsDelete.get("datasourceCount")).longValue());
    }

    @Test
    @SuppressWarnings("unchecked")
    void testMcpUpsertProjectSchemaAndRoleAutoRecoveryHint() {
        // 1. Verify schema and description clearly document SOURCE/BOTH and TARGET/BOTH constraints
        McpToolDefinition def = mcpToolService.findDefinition("mig_upsert_project");
        Assertions.assertNotNull(def);
        Assertions.assertTrue(def.getDescription().contains("SOURCE") && def.getDescription().contains("TARGET")
                && def.getDescription().contains("BOTH"), def.getDescription());
        Map<String, Object> props = (Map<String, Object>) def.getInputSchema().get("properties");
        Map<String, Object> srcProp = (Map<String, Object>) props.get("sourceDsId");
        Map<String, Object> tgtProp = (Map<String, Object>) props.get("targetDsId");
        Assertions.assertTrue(String.valueOf(srcProp.get("description")).contains("SOURCE"));
        Assertions.assertTrue(String.valueOf(srcProp.get("description")).contains("BOTH"));
        Assertions.assertTrue(String.valueOf(tgtProp.get("description")).contains("TARGET"));
        Assertions.assertTrue(String.valueOf(tgtProp.get("description")).contains("BOTH"));

        // 2. Execute mig_upsert_project with TARGET datasource as sourceDsId -> recoveryHint includes availableDatasources with role
        MigDatasource tgtOnly = datasourceService.create(buildDsReq("DS_MCP_TGT_" + System.nanoTime(), "TARGET", null));
        Map<String, Object> args = new LinkedHashMap<String, Object>();
        args.put("name", "MCP角色错配测试_" + System.nanoTime());
        args.put("sourceDsId", String.valueOf(tgtOnly.getId()));
        args.put("sourceSchema", "SRC_SCH");
        args.put("targetDsId", String.valueOf(tgtOnly.getId()));
        args.put("targetSchema", "TGT_SCH");

        Map<String, Object> resp = mcpToolService.executeTool("mig_upsert_project", args, "TEST", "127.0.0.1", "full");
        Assertions.assertEquals(Boolean.FALSE, resp.get("ok"));
        Assertions.assertTrue(String.valueOf(resp.get("error")).contains("不能作为来源库"), String.valueOf(resp.get("error")));

        Map<String, Object> hint = (Map<String, Object>) resp.get("recoveryHint");
        Assertions.assertNotNull(hint, "Expected recoveryHint on datasource role validation failure");
        List<Map<String, Object>> candidates = (List<Map<String, Object>>) hint.get("availableDatasources");
        Assertions.assertNotNull(candidates);
        Assertions.assertFalse(candidates.isEmpty());
        boolean foundWithRole = false;
        for (Map<String, Object> item : candidates) {
            if (String.valueOf(tgtOnly.getId()).equals(item.get("id"))) {
                Assertions.assertEquals("TARGET", item.get("role"));
                foundWithRole = true;
            }
        }
        Assertions.assertTrue(foundWithRole, "Expected candidate datasource with role=TARGET in recoveryHint");
    }

    private Map<String, Object> getSystemInfoData() {
        Result<Map<String, Object>> res = systemController.systemInfo(true);
        Assertions.assertNotNull(res);
        Assertions.assertNotNull(res.getData());
        return res.getData();
    }
}
