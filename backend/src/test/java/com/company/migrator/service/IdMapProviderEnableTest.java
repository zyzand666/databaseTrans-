package com.company.migrator.service;

import com.company.migrator.common.BizException;
import com.company.migrator.common.ErrorCode;
import com.company.migrator.common.Result;
import com.company.migrator.controller.MappingJobController;
import com.company.migrator.dto.dsl.MappingJobDsl;
import com.company.migrator.engine.DryRunExecutor;
import com.company.migrator.engine.SourceDataProfiler;
import com.company.migrator.entity.MigAuditLog;
import com.company.migrator.entity.MigDatasource;
import com.company.migrator.entity.MigMappingJob;
import com.company.migrator.entity.MigMappingSnapshot;
import com.company.migrator.entity.MigProject;
import com.company.migrator.mapper.MigAuditLogMapper;
import com.company.migrator.mcp.McpToolService;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest
public class IdMapProviderEnableTest {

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
    private MappingJobController mappingJobController;

    @Autowired
    private SourceDataProfiler sourceDataProfiler;

    @Autowired
    private DryRunExecutor dryRunExecutor;

    @Autowired
    private McpToolService mcpToolService;

    @Autowired
    private MigAuditLogMapper auditLogMapper;

    @Autowired
    private ObjectMapper objectMapper;

    private static class TestEnv {
        MigDatasource srcDs;
        MigDatasource tgtDs;
        MigProject proj1;
        MigProject proj2;
    }

    private TestEnv setupEnv(String tag) throws Exception {
        long ts = System.nanoTime();
        String srcUrl = "jdbc:h2:mem:idmap_src_" + tag + "_" + ts + ";DB_CLOSE_DELAY=-1;DATABASE_TO_UPPER=TRUE";
        String tgtUrl = "jdbc:h2:mem:idmap_tgt_" + tag + "_" + ts + ";DB_CLOSE_DELAY=-1;DATABASE_TO_UPPER=TRUE";

        try (Connection sc = DriverManager.getConnection(srcUrl, "sa", "");
             Statement st = sc.createStatement()) {
            st.execute("CREATE TABLE SRC_ORDER (ORDER_ID BIGINT PRIMARY KEY, BIZ_NO VARCHAR(64), STATUS VARCHAR(16), AMOUNT DECIMAL(12,2))");
            st.execute("CREATE TABLE SRC_EXT (ORDER_ID BIGINT PRIMARY KEY, TAG VARCHAR(32))");
            for (int i = 1; i <= 30; i++) {
                st.execute("INSERT INTO SRC_ORDER VALUES (" + i + ", 'BIZ-" + i + "', 'ACTIVE', " + (i * 10) + ")");
                st.execute("INSERT INTO SRC_EXT VALUES (" + i + ", 'TAG-" + i + "')");
            }
        }
        try (Connection tc = DriverManager.getConnection(tgtUrl, "sa", "");
             Statement st = tc.createStatement()) {
            st.execute("CREATE TABLE TGT_ORDER (ID BIGINT PRIMARY KEY, BIZ_NO VARCHAR(64), STATUS VARCHAR(16))");
            st.execute("CREATE TABLE TGT_ORDER_SUB (SUB_ID BIGINT PRIMARY KEY, ORDER_ID BIGINT, LABEL VARCHAR(64))");
            st.execute("CREATE TABLE TGT_FLAGS (VALID VARCHAR(8), PAID VARCHAR(8), VOID VARCHAR(8), NAME VARCHAR(64))");
        }

        DatasourceService.DatasourceUpsertReq sReq = new DatasourceService.DatasourceUpsertReq();
        sReq.setName("IDM_SRC_" + tag + "_" + ts);
        sReq.setRole("SOURCE");
        sReq.setDbType("H2");
        sReq.setJdbcUrl(srcUrl);
        sReq.setUsername("sa");
        sReq.setPassword("");
        sReq.setDefaultSchema("PUBLIC");
        MigDatasource srcDs = datasourceService.create(sReq);

        DatasourceService.DatasourceUpsertReq tReq = new DatasourceService.DatasourceUpsertReq();
        tReq.setName("IDM_TGT_" + tag + "_" + ts);
        tReq.setRole("TARGET");
        tReq.setDbType("H2");
        tReq.setJdbcUrl(tgtUrl);
        tReq.setUsername("sa");
        tReq.setPassword("");
        tReq.setDefaultSchema("PUBLIC");
        MigDatasource tgtDs = datasourceService.create(tReq);

        MigProject p1 = new MigProject();
        p1.setProjectCode("IDM_P1_" + tag + "_" + ts);
        p1.setName("主键对照测试项目1_" + tag + "_" + ts);
        p1.setSourceDsId(srcDs.getId());
        p1.setSourceSchema("PUBLIC");
        p1.setTargetDsId(tgtDs.getId());
        p1.setTargetSchema("PUBLIC");
        // Include unknown properties in globalConfigJson to verify P2-02 (DRY_RUN_OM FAIL_ON_UNKNOWN_PROPERTIES=false)
        p1.setGlobalConfigJson("{\"unknownLegacyFlag\":true,\"futureNested\":{\"a\":1}}");
        p1 = projectService.create(p1);

        MigProject p2 = new MigProject();
        p2.setProjectCode("IDM_P2_" + tag + "_" + ts);
        p2.setName("主键对照测试项目2_" + tag + "_" + ts);
        p2.setSourceDsId(srcDs.getId());
        p2.setSourceSchema("PUBLIC");
        p2.setTargetDsId(tgtDs.getId());
        p2.setTargetSchema("PUBLIC");
        p2 = projectService.create(p2);

        TestEnv env = new TestEnv();
        env.srcDs = datasourceService.getEntityRaw(srcDs.getId());
        env.tgtDs = datasourceService.getEntityRaw(tgtDs.getId());
        env.proj1 = p1;
        env.proj2 = p2;
        return env;
    }

    private MigMappingJob createJob(Long projectId, String code, String name, MappingJobDsl dsl) throws Exception {
        MigMappingJob job = new MigMappingJob();
        job.setProjectId(projectId);
        job.setJobCode(code);
        job.setJobName(name);
        job.setEnabled(1);
        job.setDslJson(objectMapper.writeValueAsString(dsl));
        return mappingJobService.save(job, "init");
    }

    private MappingJobDsl buildOrderDsl(String mode, String baseAlias, String pkExpr) {
        MappingJobDsl dsl = new MappingJobDsl();
        MappingJobDsl.SourceSpec src = new MappingJobDsl.SourceSpec();
        src.setMode(mode);
        MappingJobDsl.TableRef base = new MappingJobDsl.TableRef();
        base.setSchema("PUBLIC");
        base.setTable("SRC_ORDER");
        base.setAlias(baseAlias);
        base.setPkColumns(Collections.singletonList("ORDER_ID"));
        src.setBaseTable(base);
        if ("JOIN".equalsIgnoreCase(mode)) {
            MappingJobDsl.JoinSpec j = new MappingJobDsl.JoinSpec();
            j.setType("LEFT_JOIN");
            j.setSchema("PUBLIC");
            j.setTable("SRC_EXT");
            j.setAlias("e1");
            j.setOn("t0.ORDER_ID = e1.ORDER_ID");
            src.setJoins(Collections.singletonList(j));
        }
        dsl.setSource(src);

        MappingJobDsl.TargetTableSpec tgt = new MappingJobDsl.TargetTableSpec();
        tgt.setTargetId("tgt_order");
        tgt.setSchema("PUBLIC");
        tgt.setTable("TGT_ORDER");
        MappingJobDsl.FieldMappingSpec fmId = new MappingJobDsl.FieldMappingSpec();
        fmId.setTargetCol("ID");
        if (pkExpr != null) {
            fmId.setMode("EXPR");
            fmId.setExpr(pkExpr);
        } else {
            fmId.setMode("DIRECT");
            fmId.setSourceCol("t0.ORDER_ID");
        }
        MappingJobDsl.FieldMappingSpec fmBiz = new MappingJobDsl.FieldMappingSpec();
        fmBiz.setTargetCol("BIZ_NO");
        fmBiz.setMode("DIRECT");
        fmBiz.setSourceCol("t0.BIZ_NO");
        tgt.setFieldMappings(new ArrayList<MappingJobDsl.FieldMappingSpec>(Arrays.asList(fmId, fmBiz)));
        dsl.setTargets(new ArrayList<MappingJobDsl.TargetTableSpec>(Collections.singletonList(tgt)));
        return dsl;
    }

    @Test
    void testSecurityGuardsDomainValidationVersionProjectAndLookupSql() throws Exception {
        TestEnv env = setupEnv("sec");
        MigMappingJob job1 = createJob(env.proj1.getId(), "J_ORD_1", "订单主表1",
                buildOrderDsl("SINGLE", "t0", "snowflake()"));
        MigMappingJob job2 = createJob(env.proj1.getId(), "J_ORD_2", "订单主表2",
                buildOrderDsl("SINGLE", "t0", "snowflake()"));

        // 1. Wrong projectId rejected
        MappingJobService.EnableIdMappingReq wrongProj = new MappingJobService.EnableIdMappingReq();
        wrongProj.setProjectId(env.proj2.getId());
        BizException projEx = Assertions.assertThrows(BizException.class,
                () -> mappingJobService.enableJobIdMapping(job1.getId(), wrongProj));
        Assertions.assertEquals(ErrorCode.INVALID_PARAM, projEx.getCode());

        // 2. Stale expectedVersion rejected
        MappingJobService.EnableIdMappingReq staleVer = new MappingJobService.EnableIdMappingReq();
        staleVer.setProjectId(env.proj1.getId());
        staleVer.setExpectedVersion(999);
        BizException verEx = Assertions.assertThrows(BizException.class,
                () -> mappingJobService.enableJobIdMapping(job1.getId(), staleVer));
        Assertions.assertEquals(ErrorCode.INVALID_PARAM, verEx.getCode());

        // 3. Invalid domain with quote / injection rejected
        MappingJobService.EnableIdMappingReq badDomain = new MappingJobService.EnableIdMappingReq();
        badDomain.setDomain("MAP_ORD' OR '1'='1");
        BizException domEx = Assertions.assertThrows(BizException.class,
                () -> mappingJobService.enableJobIdMapping(job1.getId(), badDomain));
        Assertions.assertEquals(ErrorCode.INVALID_PARAM, domEx.getCode());

        // 4. Malicious lookup SQL in oldKeyExpr rejected
        MappingJobService.EnableIdMappingReq badOldExpr = new MappingJobService.EnableIdMappingReq();
        badOldExpr.setOldKeyExpr("sourceSql('DELETE FROM SRC_ORDER')");
        BizException exprEx = Assertions.assertThrows(BizException.class,
                () -> mappingJobService.enableJobIdMapping(job1.getId(), badOldExpr));
        Assertions.assertEquals(ErrorCode.DSL_INVALID, exprEx.getCode());

        // 5. Invalid Aviator syntax in oldKeyExpr rejected
        MappingJobService.EnableIdMappingReq synErr = new MappingJobService.EnableIdMappingReq();
        synErr.setOldKeyExpr("t0.ORDER_ID + ");
        BizException synEx = Assertions.assertThrows(BizException.class,
                () -> mappingJobService.enableJobIdMapping(job1.getId(), synErr));
        Assertions.assertEquals(ErrorCode.DSL_INVALID, synEx.getCode());

        // 6. Enable job1 with valid domain, then job2 trying same domain must fail
        MappingJobService.EnableIdMappingReq okReq = new MappingJobService.EnableIdMappingReq();
        okReq.setProjectId(env.proj1.getId());
        okReq.setExpectedVersion(job1.getVersion());
        okReq.setDomain("MAP_ORDER_CUSTOM");
        MappingJobService.IdMapProviderDto res1 = mappingJobService.enableJobIdMapping(job1.getId(), okReq);
        Assertions.assertTrue(res1.isIdMappingEnabled());
        Assertions.assertEquals("MAP_ORDER_CUSTOM", res1.getDomain());

        MappingJobService.EnableIdMappingReq conflictReq = new MappingJobService.EnableIdMappingReq();
        conflictReq.setDomain("map_order_custom"); // case-insensitive conflict across jobs
        BizException confEx = Assertions.assertThrows(BizException.class,
                () -> mappingJobService.enableJobIdMapping(job2.getId(), conflictReq));
        Assertions.assertEquals(ErrorCode.INVALID_PARAM, confEx.getCode());
    }

    @Test
    void testIdempotencyDisabledResidualDomainAndTargetTableSelection() throws Exception {
        TestEnv env = setupEnv("idem");

        // Job A: disabled residual template domain ENTITY_ID_MAP must NOT be reused
        MappingJobDsl dslA = buildOrderDsl("SINGLE", "t0", "snowflake()");
        MappingJobDsl.IdMappingOutputSpec residual = new MappingJobDsl.IdMappingOutputSpec();
        residual.setEnabled(false);
        residual.setDomain("ENTITY_ID_MAP");
        residual.setOldKeyExpr("");
        residual.setNewKeyExpr("$ctx.newUid");
        dslA.setIdMappingOutput(residual);
        MigMappingJob jobA = createJob(env.proj1.getId(), "J_RES_A", "残留模板任务A", dslA);

        MappingJobService.IdMapProviderDto enabledA = mappingJobService.enableJobIdMapping(jobA.getId(), null);
        Assertions.assertTrue(enabledA.isIdMappingEnabled());
        Assertions.assertEquals("MAP_TGT_ORDER", enabledA.getDomain());
        Assertions.assertNotEquals("ENTITY_ID_MAP", enabledA.getDomain());

        // Second disabled job on same target table should avoid MAP_TGT_ORDER -> MAP_TGT_ORDER_2
        MappingJobDsl dslB = buildOrderDsl("SINGLE", "t0", "snowflake()");
        MappingJobDsl.IdMappingOutputSpec residualB = new MappingJobDsl.IdMappingOutputSpec();
        residualB.setEnabled(false);
        residualB.setDomain("ENTITY_ID_MAP");
        dslB.setIdMappingOutput(residualB);
        MigMappingJob jobB = createJob(env.proj1.getId(), "J_RES_B", "残留模板任务B", dslB);

        MappingJobService.IdMapProviderDto enabledB = mappingJobService.enableJobIdMapping(jobB.getId(), null);
        Assertions.assertEquals("MAP_TGT_ORDER_2", enabledB.getDomain());

        // Idempotency: preserve custom business-key mapping, no version bump, no snapshot, no redundant audit
        MappingJobDsl customDsl = buildOrderDsl("SINGLE", "t0", "snowflake()");
        MappingJobDsl.IdMappingOutputSpec customOut = new MappingJobDsl.IdMappingOutputSpec();
        customOut.setEnabled(true);
        customOut.setDomain("MAP_BIZ_NO");
        customOut.setOldKeyExpr("t0.BIZ_NO");
        customOut.setNewKeyExpr("t0.BIZ_NO");
        customDsl.setIdMappingOutput(customOut);
        MigMappingJob customJob = createJob(env.proj1.getId(), "J_BIZ_KEY", "业务键任务", customDsl);

        int verBefore = customJob.getVersion();
        int snapsBefore = mappingJobService.listSnapshots(customJob.getId()).size();
        Long auditsBefore = auditLogMapper.selectCount(
                new LambdaQueryWrapper<MigAuditLog>()
                        .eq(MigAuditLog::getAction, "ENABLE_ID_MAPPING")
                        .eq(MigAuditLog::getResourceName, customJob.getJobCode()));

        Result<MappingJobService.IdMapProviderDto> idemResp =
                mappingJobController.enableJobIdMapping(customJob.getId(), new MappingJobService.EnableIdMappingReq());
        Assertions.assertEquals(0, idemResp.getCode());
        Assertions.assertEquals("MAP_BIZ_NO", idemResp.getData().getDomain());
        Assertions.assertEquals("t0.BIZ_NO", idemResp.getData().getOldKeyExpr());
        Assertions.assertEquals("t0.BIZ_NO", idemResp.getData().getNewKeyExpr());

        MigMappingJob afterIdem = mappingJobService.getById(customJob.getId());
        Assertions.assertEquals(Integer.valueOf(verBefore), afterIdem.getVersion());
        Assertions.assertEquals(snapsBefore, mappingJobService.listSnapshots(customJob.getId()).size());
        Long auditsAfter = auditLogMapper.selectCount(
                new LambdaQueryWrapper<MigAuditLog>()
                        .eq(MigAuditLog::getAction, "ENABLE_ID_MAPPING")
                        .eq(MigAuditLog::getResourceName, customJob.getJobCode()));
        Assertions.assertEquals(auditsBefore, auditsAfter);

        // Multi-target + null element defense + non-existent targetTable rejection + matched target DTO
        MappingJobDsl multiDsl = buildOrderDsl("SINGLE", "t0", "snowflake()");
        MappingJobDsl.TargetTableSpec tgt2 = new MappingJobDsl.TargetTableSpec();
        tgt2.setTargetId("tgt_sub");
        tgt2.setSchema("PUBLIC");
        tgt2.setTable("TGT_ORDER_SUB");
        MappingJobDsl.FieldMappingSpec subPk = new MappingJobDsl.FieldMappingSpec();
        subPk.setTargetCol("SUB_ID");
        subPk.setMode("EXPR");
        subPk.setExpr("uuid32()");
        tgt2.setFieldMappings(Collections.singletonList(subPk));
        List<MappingJobDsl.TargetTableSpec> targetsWithNull = new ArrayList<MappingJobDsl.TargetTableSpec>();
        targetsWithNull.add(null);
        targetsWithNull.add(multiDsl.getTargets().get(0));
        targetsWithNull.add(tgt2);
        multiDsl.setTargets(targetsWithNull);
        MigMappingJob multiJob = createJob(env.proj1.getId(), "J_MULTI", "多目标表任务", multiDsl);

        // Explicit missing targetTable must fail with 40001 instead of falling back to targets[0]
        MappingJobService.EnableIdMappingReq missingTarget = new MappingJobService.EnableIdMappingReq();
        missingTarget.setTargetTable("NO_SUCH_TABLE");
        BizException missEx = Assertions.assertThrows(BizException.class,
                () -> mappingJobService.enableJobIdMapping(multiJob.getId(), missingTarget));
        Assertions.assertEquals(ErrorCode.INVALID_PARAM, missEx.getCode());

        // Explicit second targetTable must be respected in both hoisting and returned DTO
        MappingJobService.EnableIdMappingReq secondTarget = new MappingJobService.EnableIdMappingReq();
        secondTarget.setTargetTable("TGT_ORDER_SUB");
        MappingJobService.IdMapProviderDto subRes = mappingJobService.enableJobIdMapping(multiJob.getId(), secondTarget);
        Assertions.assertEquals("TGT_ORDER_SUB", subRes.getPrimaryTargetTable());
        Assertions.assertEquals("SUB_ID", subRes.getTargetPkCol());
        Assertions.assertEquals("MAP_TGT_ORDER_SUB", subRes.getDomain());
        Assertions.assertTrue(subRes.getNewKeyExpr().startsWith("$ctx._pk_tgt_order_sub"));
    }

    @Test
    void testPkLocationCanAutoEnableJoinDefaultAliasAndSourcePkColStripping() throws Exception {
        TestEnv env = setupEnv("pk");

        // 1. VALID/PAID/VOID columns must NOT be misidentified as PK
        MappingJobDsl flagDsl = new MappingJobDsl();
        MappingJobDsl.SourceSpec src = new MappingJobDsl.SourceSpec();
        src.setMode("SINGLE");
        MappingJobDsl.TableRef base = new MappingJobDsl.TableRef();
        base.setSchema("PUBLIC");
        base.setTable("SRC_ORDER");
        base.setAlias("t0");
        src.setBaseTable(base);
        flagDsl.setSource(src);
        MappingJobDsl.TargetTableSpec tgtFlags = new MappingJobDsl.TargetTableSpec();
        tgtFlags.setTargetId("tgt_flags");
        tgtFlags.setTable("TGT_FLAGS");
        MappingJobDsl.FieldMappingSpec fmValid = new MappingJobDsl.FieldMappingSpec();
        fmValid.setTargetCol("VALID");
        fmValid.setMode("DIRECT");
        fmValid.setSourceCol("t0.STATUS");
        MappingJobDsl.FieldMappingSpec fmPaid = new MappingJobDsl.FieldMappingSpec();
        fmPaid.setTargetCol("PAID");
        fmPaid.setMode("DIRECT");
        fmPaid.setSourceCol("t0.STATUS");
        MappingJobDsl.FieldMappingSpec fmVoid = new MappingJobDsl.FieldMappingSpec();
        fmVoid.setTargetCol("VOID");
        fmVoid.setMode("CONST");
        fmVoid.setConstVal("N");
        tgtFlags.setFieldMappings(Arrays.asList(fmValid, fmPaid, fmVoid));
        flagDsl.setTargets(Collections.singletonList(tgtFlags));
        MigMappingJob flagJob = createJob(env.proj1.getId(), "J_FLAGS", "标志位表任务", flagDsl);

        // 2. CONST PK column -> canAutoEnable must be false
        MappingJobDsl constPkDsl = buildOrderDsl("SINGLE", "t0", null);
        MappingJobDsl.FieldMappingSpec constId = new MappingJobDsl.FieldMappingSpec();
        constId.setTargetCol("ID");
        constId.setMode("CONST");
        constId.setConstVal("FIXED");
        constPkDsl.getTargets().get(0).setFieldMappings(Collections.singletonList(constId));
        // Incomplete idMappingOutput (enabled=true but blank newKeyExpr) -> idMappingEnabled must be false
        MappingJobDsl.IdMappingOutputSpec incompleteOut = new MappingJobDsl.IdMappingOutputSpec();
        incompleteOut.setEnabled(true);
        incompleteOut.setDomain("MAP_INCOMPLETE");
        incompleteOut.setOldKeyExpr("t0.ORDER_ID");
        incompleteOut.setNewKeyExpr("");
        constPkDsl.setIdMappingOutput(incompleteOut);
        MigMappingJob constPkJob = createJob(env.proj1.getId(), "J_CONST_PK", "常量主键任务", constPkDsl);

        // 3. JOIN mode with blank baseTable.alias -> inferSourcePkExpr adds "t0." and sourcePkCols strips alias prefix
        MappingJobDsl joinDsl = buildOrderDsl("JOIN", "", "snowflake()");
        joinDsl.getSource().getBaseTable().setPkColumns(Collections.singletonList("t0.ORDER_ID"));
        MigMappingJob joinJob = createJob(env.proj1.getId(), "J_JOIN_NO_ALIAS", "关联无别名任务", joinDsl);

        List<MappingJobService.IdMapProviderDto> providers = mappingJobService.listIdMapProviders(env.proj1.getId());
        Map<Long, MappingJobService.IdMapProviderDto> byId = new LinkedHashMap<Long, MappingJobService.IdMapProviderDto>();
        for (MappingJobService.IdMapProviderDto p : providers) {
            byId.put(p.getJobId(), p);
        }

        MappingJobService.IdMapProviderDto flagDto = byId.get(flagJob.getId());
        Assertions.assertNotNull(flagDto);
        Assertions.assertNull(flagDto.getTargetPkCol());
        Assertions.assertFalse(flagDto.isCanAutoEnable());
        Assertions.assertThrows(BizException.class, () -> mappingJobService.enableJobIdMapping(flagJob.getId(), null));

        MappingJobService.IdMapProviderDto constDto = byId.get(constPkJob.getId());
        Assertions.assertNotNull(constDto);
        Assertions.assertEquals("ID", constDto.getTargetPkCol());
        Assertions.assertFalse(constDto.isCanAutoEnable());
        Assertions.assertFalse(constDto.isIdMappingEnabled());

        MappingJobService.IdMapProviderDto joinDto = byId.get(joinJob.getId());
        Assertions.assertNotNull(joinDto);
        Assertions.assertTrue(joinDto.isCanAutoEnable());
        Assertions.assertEquals(Collections.singletonList("ORDER_ID"), joinDto.getSourcePkCols());

        // Enable JOIN job with blank baseTable.alias and clean PK col (no prefix) -> oldKeyExpr gets "t0."
        joinDsl.getSource().getBaseTable().setPkColumns(Collections.singletonList("ORDER_ID"));
        joinJob.setDslJson(objectMapper.writeValueAsString(joinDsl));
        mappingJobService.save(joinJob, "clear prefix");
        MappingJobService.IdMapProviderDto joinEnabled = mappingJobService.enableJobIdMapping(joinJob.getId(), null);
        Assertions.assertEquals("t0.ORDER_ID", joinEnabled.getOldKeyExpr());
    }

    @Test
    void testAutoSaveBlocksMaliciousLookupSqlAndProfilerDryRunMcpGuards() throws Exception {
        TestEnv env = setupEnv("guard");

        // 1. P1-03: autoSave=true MUST still block non-SELECT targetSql/sourceSql
        MappingJobDsl evilDsl = buildOrderDsl("SINGLE", "t0", "targetSql('DELETE FROM TGT_ORDER')");
        MigMappingJob job = createJob(env.proj1.getId(), "J_AUTO", "自动保存安全校验",
                buildOrderDsl("SINGLE", "t0", "snowflake()"));
        job.setDslJson(objectMapper.writeValueAsString(evilDsl));
        BizException autoSaveEx = Assertions.assertThrows(BizException.class,
                () -> mappingJobService.save(job, "auto-save", true, false));
        Assertions.assertEquals(ErrorCode.DSL_INVALID, autoSaveEx.getCode());

        // 2. P1-03 + P3-03: previewSource rejects trailing semicolon with clear Chinese hint & allows valid query
        MappingJobController.PreviewSourceReq semiReq = new MappingJobController.PreviewSourceReq();
        semiReq.setProjectId(env.proj1.getId());
        MappingJobDsl.SourceSpec semiSrc = new MappingJobDsl.SourceSpec();
        semiSrc.setMode("CUSTOM_SQL");
        semiSrc.setCustomSql("SELECT ORDER_ID, BIZ_NO FROM SRC_ORDER;");
        semiReq.setSource(semiSrc);
        BizException previewSemiEx = Assertions.assertThrows(BizException.class,
                () -> mappingJobController.previewSource(semiReq));
        Assertions.assertTrue(previewSemiEx.getMessage().contains("分号"));

        // 3. P2-03: SourceDataProfiler caps sampled rows at safeLimit (20) on 30-row table with CUSTOM_SQL
        MappingJobDsl.SourceSpec profileSrc = new MappingJobDsl.SourceSpec();
        profileSrc.setMode("CUSTOM_SQL");
        profileSrc.setCustomSql("SELECT ORDER_ID, BIZ_NO, STATUS FROM SRC_ORDER -- trailing comment");
        SourceDataProfiler.SourceProfileResult prof = sourceDataProfiler.profile(env.proj1, env.srcDs, profileSrc, 20);
        Assertions.assertEquals(20, prof.getSampledRows());
        Assertions.assertTrue(prof.getColumns().containsKey("ORDER_ID"));

        // 4. P2-02 + P2-04: DryRun handles unknown properties in globalConfigJson & trailing '--' comment with sampleWhere
        MappingJobDsl customDryDsl = buildOrderDsl("CUSTOM_SQL", null, "snowflake()");
        customDryDsl.getSource().setCustomSql("SELECT ORDER_ID, BIZ_NO FROM SRC_ORDER -- trailing comment");
        customDryDsl.getTargets().get(0).getFieldMappings().get(1).setSourceCol("BIZ_NO");
        DryRunExecutor.DryRunResult dryRes = dryRunExecutor.execute(
                env.proj1, env.srcDs, env.tgtDs, customDryDsl,
                Collections.<String, Map<String, String>>emptyMap(), 5, false, "ORDER_ID <= 10", null);
        Assertions.assertEquals(5, dryRes.getSourceRows().size());
        Assertions.assertTrue(dryRes.getErrors().isEmpty());

        // 5. P3-03: MCP previewSource appends Chinese diagnostic hint for UNION column mismatch
        Map<String, Object> mcpArgs = new LinkedHashMap<String, Object>();
        mcpArgs.put("action", "previewSource");
        mcpArgs.put("projectId", String.valueOf(env.proj1.getId()));
        Map<String, Object> badUnionSrc = new LinkedHashMap<String, Object>();
        badUnionSrc.put("mode", "CUSTOM_SQL");
        badUnionSrc.put("customSql", "SELECT ORDER_ID FROM SRC_ORDER UNION ALL SELECT ORDER_ID, BIZ_NO FROM SRC_ORDER");
        mcpArgs.put("source", badUnionSrc);
        Map<String, Object> mcpRes = mcpToolService.executeTool(
                "mig_design_and_dryrun", mcpArgs, "TEST", "127.0.0.1", "full");
        Assertions.assertEquals(Boolean.FALSE, mcpRes.get("ok"));
        String mcpErr = String.valueOf(mcpRes.get("error"));
        Assertions.assertTrue(mcpErr.contains("UNION / UNION ALL"),
                "Expected UNION Chinese hint in MCP error, got: " + mcpErr);
    }

    @Test
    void testConcurrentEnableIdMappingLockPreventsLostUpdates() throws Exception {
        TestEnv env = setupEnv("conc");
        MigMappingJob job = createJob(env.proj1.getId(), "J_CONC", "并发锁测试任务",
                buildOrderDsl("SINGLE", "t0", "snowflake()"));
        final Long jobId = job.getId();
        final Long projId = env.proj1.getId();

        ExecutorService pool = Executors.newFixedThreadPool(4);
        final CountDownLatch start = new CountDownLatch(1);
        List<Future<MappingJobService.IdMapProviderDto>> futures = new ArrayList<Future<MappingJobService.IdMapProviderDto>>();
        try {
            for (int i = 0; i < 4; i++) {
                futures.add(pool.submit(new Callable<MappingJobService.IdMapProviderDto>() {
                    @Override
                    public MappingJobService.IdMapProviderDto call() throws Exception {
                        start.await(5, TimeUnit.SECONDS);
                        MappingJobService.EnableIdMappingReq req = new MappingJobService.EnableIdMappingReq();
                        req.setProjectId(projId);
                        return mappingJobService.enableJobIdMapping(jobId, req);
                    }
                }));
            }
            start.countDown();
            for (Future<MappingJobService.IdMapProviderDto> f : futures) {
                MappingJobService.IdMapProviderDto dto = f.get(15, TimeUnit.SECONDS);
                Assertions.assertTrue(dto.isIdMappingEnabled());
                Assertions.assertEquals("MAP_TGT_ORDER", dto.getDomain());
            }
        } finally {
            pool.shutdownNow();
        }
        // Only the first thread should have bumped version (from 1 to 2); the other 3 hit idempotent fast-path!
        MigMappingJob latest = mappingJobService.getById(jobId);
        Assertions.assertEquals(Integer.valueOf(2), latest.getVersion());
        List<MigMappingSnapshot> snaps = mappingJobService.listSnapshots(jobId);
        Assertions.assertEquals(2, snaps.size());
    }
}
