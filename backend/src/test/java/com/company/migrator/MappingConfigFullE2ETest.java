package com.company.migrator;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.company.migrator.common.BizException;
import com.company.migrator.common.ErrorCode;
import com.company.migrator.common.SnowflakeIdGenerator;
import com.company.migrator.config.MigratorProperties;
import com.company.migrator.config.WorkDirManager;
import com.company.migrator.datasource.DynamicDataSourceManager;
import com.company.migrator.dto.TableSequenceConfig;
import com.company.migrator.dto.dsl.MappingJobDsl;
import com.company.migrator.engine.BatchOrchestrator;
import com.company.migrator.engine.DryRunExecutor;
import com.company.migrator.engine.IdMapStore;
import com.company.migrator.engine.LookupBatchPrefetcher;
import com.company.migrator.engine.OffHeapLookupStore;
import com.company.migrator.engine.ShardPipelineWorker;
import com.company.migrator.engine.SourceSqlBuilder;
import com.company.migrator.engine.TargetLookupCache;
import com.company.migrator.engine.TransformEngine;
import com.company.migrator.entity.MigDatasource;
import com.company.migrator.entity.MigDictItem;
import com.company.migrator.entity.MigExecBatch;
import com.company.migrator.entity.MigExecJobRun;
import com.company.migrator.entity.MigExecShard;
import com.company.migrator.entity.MigMappingJob;
import com.company.migrator.entity.MigProject;
import com.company.migrator.mapper.MigExecJobRunMapper;
import com.company.migrator.mapper.MigExecShardMapper;
import com.company.migrator.service.BucketFingerprintVerifyService;
import com.company.migrator.service.DatasourceService;
import com.company.migrator.service.DictService;
import com.company.migrator.service.EngineTuningService;
import com.company.migrator.service.MappingJobService;
import com.company.migrator.service.ProjectService;
import com.company.migrator.service.RowXRayService;
import com.company.migrator.spi.DbDialect;
import com.company.migrator.spi.DialectRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.io.File;
import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.io.TempDir;
import org.mapdb.DB;
import org.mapdb.HTreeMap;
import org.mapdb.Serializer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Exhaustive full-stack backend functional E2E integration test suite covering:
 * - Scenario 1: Multi-Job Parent -> Child DAG with ALL SmartSourcePicker modes (uuid7_32, uuid7, tableSeq,
 *   PK-matched source LEFT JOIN pushdown, non-PK source lookup, single & composite target lookup with constConditions
 *   & ORDER BY & coalesce fallback, formulas, dict, const, string & numeric idLookup).
 * - Scenario 2: Sharded (PK_RANGE / AUTO, 4 parallel shards) + Source JOIN + sourceWhere + LEFT JOIN Pushdown
 *   with colliding column names (ID, STATUS, NAME) across base, join, and lookup tables.
 * - Scenario 3: 1:N Multi-Target Split (拆表路由) with shared $ctx variables (_pk_*, _lkp_*, _src_*) across chunks.
 * - Scenario 4: Row Explode (一拆多行) with UUIDv7 PK + target/source lookups + strict validation + DryRun + Batch.
 * - Scenario 5: Windows Low-Pool / Same-DS / L2 Off-Heap Spill / Crash-Orphan Cleanup & IdMapStore cross-slice reopen.
 * - Scenario 6: DryRunExecutor diagnostics + RowXRayService + BucketFingerprintVerifyService + EngineTuningService round-trip.
 */
@SpringBootTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
public class MappingConfigFullE2ETest {

    private static final Pattern UUID7_32_PATTERN =
            Pattern.compile("^[0-9a-f]{12}7[0-9a-f]{3}[89ab][0-9a-f]{15}$");
    private static final Pattern UUID7_36_PATTERN =
            Pattern.compile("^[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$");

    @TempDir
    static Path tempWorkDir;

    @DynamicPropertySource
    static void overrideProps(DynamicPropertyRegistry registry) {
        registry.add("migrator.work-dir", () -> tempWorkDir.toAbsolutePath().toString());
        registry.add("migrator.drivers-dir", () -> tempWorkDir.resolve("drivers").toAbsolutePath().toString());
    }

    @Autowired private DatasourceService datasourceService;
    @Autowired private ProjectService projectService;
    @Autowired private DictService dictService;
    @Autowired private MappingJobService mappingJobService;
    @Autowired private BatchOrchestrator batchOrchestrator;
    @Autowired private DryRunExecutor dryRunExecutor;
    @Autowired private RowXRayService rowXRayService;
    @Autowired private BucketFingerprintVerifyService bucketVerifyService;
    @Autowired private EngineTuningService engineTuningService;
    @Autowired private DynamicDataSourceManager dsManager;
    @Autowired private DialectRegistry dialectRegistry;
    @Autowired private WorkDirManager workDirManager;
    @Autowired private MigratorProperties properties;
    @Autowired private MigExecJobRunMapper jobRunMapper;
    @Autowired private MigExecShardMapper shardMapper;
    @Autowired private ObjectMapper objectMapper;

    // Shared state from Scenario 1 reused in Scenario 6 for DryRun + RowXRay verification
    private static Long s1ProjectId;
    private static Long s1ParentJobId;
    private static Long s1ChildJobId;
    private static String s1TgtUrl;

    // =========================================================================
    // Scenario 1 — Multi-Job Parent -> Child DAG with ALL SmartSourcePicker Modes
    // =========================================================================

    @Test
    @Order(1)
    void testScenario1_MultiJobParentChildDagAllSmartSourcePickerModes() throws Exception {
        String srcUrl = h2FileUrl("s1_src", true);
        String tgtUrl = h2FileUrl("s1_tgt", false);
        s1TgtUrl = tgtUrl;

        // 1. Seed real H2 source & target schemas
        try (Connection sc = DriverManager.getConnection(srcUrl, "sa", "");
             Statement st = sc.createStatement()) {
            st.execute("CREATE SCHEMA SRC_S1");
            st.execute("CREATE TABLE SRC_S1.OLD_DEPT ("
                    + "DEPT_ID BIGINT PRIMARY KEY, DEPT_NAME VARCHAR(64))");
            st.execute("CREATE TABLE SRC_S1.OLD_PARENT ("
                    + "OLD_ID BIGINT PRIMARY KEY, "
                    + "DEPT_OLD_ID BIGINT, "
                    + "RAW_NAME VARCHAR(64), "
                    + "CAT_CODE VARCHAR(32), "
                    + "REGION_CODE VARCHAR(32), "
                    + "BIZ_TYPE VARCHAR(32), "
                    + "TIER_CODE VARCHAR(16), "
                    + "STATUS_CD VARCHAR(8), "
                    + "AMOUNT DECIMAL(12,2))");
            st.execute("CREATE TABLE SRC_S1.OLD_PARENT_EXT ("
                    + "OLD_ID BIGINT PRIMARY KEY, "
                    + "EXT_TAG VARCHAR(64), "
                    + "EXT_NOTE VARCHAR(64))");
            st.execute("CREATE TABLE SRC_S1.OLD_CAT_REF ("
                    + "REC_ID BIGINT PRIMARY KEY, "
                    + "CAT_CODE VARCHAR(32), "
                    + "CAT_LABEL VARCHAR(64))");
            st.execute("CREATE TABLE SRC_S1.OLD_CHILD ("
                    + "CHILD_OLD_ID BIGINT PRIMARY KEY, "
                    + "PARENT_OLD_ID BIGINT, "
                    + "DEPT_OLD_ID BIGINT, "
                    + "ITEM_CODE VARCHAR(32), "
                    + "QTY INT)");
            st.execute("CREATE TABLE SRC_S1.OLD_ITEM_REF ("
                    + "ITEM_CODE VARCHAR(32) PRIMARY KEY, "
                    + "ITEM_TITLE VARCHAR(64))");

            try (PreparedStatement ps = sc.prepareStatement("INSERT INTO SRC_S1.OLD_DEPT VALUES (?, ?)")) {
                for (int d = 1; d <= 5; d++) {
                    ps.setLong(1, 500L + d);
                    ps.setString(2, "Dept_" + d);
                    ps.addBatch();
                }
                ps.executeBatch();
            }
            try (PreparedStatement ps = sc.prepareStatement("INSERT INTO SRC_S1.OLD_CAT_REF VALUES (?, ?, ?)")) {
                ps.setLong(1, 1L); ps.setString(2, "C1"); ps.setString(3, "Cat_Alpha"); ps.addBatch();
                ps.setLong(1, 2L); ps.setString(2, "C2"); ps.setString(3, "Cat_Beta"); ps.addBatch();
                ps.setLong(1, 3L); ps.setString(2, "C3"); ps.setString(3, "Cat_Gamma"); ps.addBatch();
                ps.executeBatch();
            }
            try (PreparedStatement ps = sc.prepareStatement("INSERT INTO SRC_S1.OLD_ITEM_REF VALUES (?, ?)")) {
                ps.setString(1, "ITM_A"); ps.setString(2, "Item_Alpha_Desc"); ps.addBatch();
                ps.setString(1, "ITM_B"); ps.setString(2, "Item_Beta_Desc"); ps.addBatch();
                ps.executeBatch();
            }

            try (PreparedStatement psP = sc.prepareStatement(
                    "INSERT INTO SRC_S1.OLD_PARENT VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)");
                 PreparedStatement psE = sc.prepareStatement(
                         "INSERT INTO SRC_S1.OLD_PARENT_EXT VALUES (?, ?, ?)")) {
                String[] cats = {"C1", "C2", "C3", "C_MISS"};
                String[] regs = {"REG_N", "REG_S", "REG_MISS"};
                String[] btypes = {"RETAIL", "CORP"};
                String[] tiers = {"GOLD", "SILVER", "BRONZE"};
                String[] stats = {"1", "2", "9"};
                for (int i = 1; i <= 60; i++) {
                    long oid = 1000L + i;
                    long deptId = 500L + ((i - 1) % 5) + 1;
                    psP.setLong(1, oid);
                    psP.setLong(2, deptId);
                    psP.setString(3, i % 10 == 0 ? null : ("  Parent_" + i + "  "));
                    psP.setString(4, cats[i % cats.length]);
                    psP.setString(5, " " + regs[i % regs.length] + " ");
                    psP.setString(6, btypes[i % btypes.length]);
                    psP.setString(7, tiers[i % tiers.length]);
                    psP.setString(8, stats[i % stats.length]);
                    psP.setBigDecimal(9, new BigDecimal(i * 10 + ".50"));
                    psP.addBatch();

                    if (i % 6 != 0) {
                        psE.setLong(1, oid);
                        psE.setString(2, "EXT_TAG_" + i);
                        psE.setString(3, i % 12 == 0 ? null : ("NOTE_" + i));
                        psE.addBatch();
                    }
                }
                psP.executeBatch();
                psE.executeBatch();
            }

            try (PreparedStatement psC = sc.prepareStatement(
                    "INSERT INTO SRC_S1.OLD_CHILD VALUES (?, ?, ?, ?, ?)")) {
                for (int c = 1; c <= 120; c++) {
                    long parentOldId = 1000L + ((c - 1) % 60) + 1;
                    long deptOldId = 500L + (((int) (parentOldId - 1001L)) % 5) + 1;
                    psC.setLong(1, 20000L + c);
                    psC.setLong(2, parentOldId);
                    psC.setLong(3, deptOldId);
                    psC.setString(4, c % 3 == 0 ? "ITM_MISS" : (c % 2 == 0 ? "ITM_A" : "ITM_B"));
                    psC.setInt(5, (c % 5) + 1);
                    psC.addBatch();
                }
                psC.executeBatch();
            }
        }

        try (Connection tc = DriverManager.getConnection(tgtUrl, "sa", "");
             Statement st = tc.createStatement()) {
            st.execute("CREATE SCHEMA tgt_s1");
            st.execute("CREATE TABLE tgt_s1.sys_seq_table ("
                    + "seq_code VARCHAR(64) PRIMARY KEY, cur_val BIGINT NOT NULL)");
            st.execute("INSERT INTO tgt_s1.sys_seq_table VALUES ('BIZ_PARENT', 1000)");

            st.execute("CREATE TABLE tgt_s1.dim_region ("
                    + "region_code VARCHAR(32) PRIMARY KEY, region_name VARCHAR(64))");
            st.execute("INSERT INTO tgt_s1.dim_region VALUES ('REG_N', 'North_Region')");
            st.execute("INSERT INTO tgt_s1.dim_region VALUES ('REG_S', 'South_Region')");

            st.execute("CREATE TABLE tgt_s1.dim_price_rule ("
                    + "biz_type VARCHAR(32), tier_code VARCHAR(16), status VARCHAR(16), "
                    + "ver_no INT, rule_name VARCHAR(64), discount_rate DECIMAL(6,2))");
            st.execute("INSERT INTO tgt_s1.dim_price_rule VALUES ('RETAIL', 'GOLD', 'ACTIVE', 1, 'R_GOLD_V1', 0.90)");
            st.execute("INSERT INTO tgt_s1.dim_price_rule VALUES ('RETAIL', 'GOLD', 'ACTIVE', 2, 'R_GOLD_V2', 0.85)");
            st.execute("INSERT INTO tgt_s1.dim_price_rule VALUES ('RETAIL', 'GOLD', 'INACTIVE', 9, 'R_GOLD_DEAD', 0.10)");
            st.execute("INSERT INTO tgt_s1.dim_price_rule VALUES ('CORP', 'SILVER', 'ACTIVE', 3, 'C_SILV_V3', 0.75)");
            st.execute("INSERT INTO tgt_s1.dim_price_rule VALUES ('CORP', 'SILVER', 'ACTIVE', 1, 'C_SILV_V1', 0.95)");

            st.execute("CREATE TABLE tgt_s1.tgt_dept ("
                    + "id BIGINT PRIMARY KEY, old_dept_id BIGINT, dept_name VARCHAR(64))");
            st.execute("CREATE TABLE tgt_s1.tgt_parent ("
                    + "id VARCHAR(32) PRIMARY KEY, "
                    + "old_id BIGINT, "
                    + "biz_code VARCHAR(32) NOT NULL, "
                    + "trace_uuid VARCHAR(36), "
                    + "clean_name VARCHAR(64), "
                    + "ext_tag VARCHAR(64), "
                    + "cat_label VARCHAR(64), "
                    + "region_name VARCHAR(64), "
                    + "rule_name VARCHAR(64), "
                    + "amount_cents BIGINT, "
                    + "status_name VARCHAR(32), "
                    + "source_sys VARCHAR(32))");
            st.execute("CREATE TABLE tgt_s1.tgt_child ("
                    + "id VARCHAR(36) PRIMARY KEY, "
                    + "child_old_id BIGINT, "
                    + "parent_id VARCHAR(32) NOT NULL, "
                    + "dept_id BIGINT NOT NULL, "
                    + "parent_biz_code VARCHAR(32), "
                    + "item_title VARCHAR(64), "
                    + "qty INT)");
        }

        // 2. Register datasources, dictionary, project (with TableSequenceConfig)
        MigDatasource srcDs = createDs("E2E_S1_SRC", "SOURCE", srcUrl, "SRC_S1");
        MigDatasource tgtDs = createDs("E2E_S1_TGT", "TARGET", tgtUrl, "tgt_s1");
        ensureDict("E2E_STATUS", new String[][]{{"1", "ENABLED"}, {"2", "PAUSED"}});

        TableSequenceConfig seqCfg = new TableSequenceConfig();
        seqCfg.setEnabled(true);
        seqCfg.setSchema("tgt_s1");
        seqCfg.setTableName("sys_seq_table");
        seqCfg.setCodeColumn("seq_code");
        seqCfg.setValueColumn("cur_val");
        seqCfg.setValueMode("LAST_USED");
        seqCfg.setAutoSync(true);

        MigProject project = createProject("E2E_PROJ_S1", "E2E Scenario 1 DAG",
                srcDs.getId(), "SRC_S1", tgtDs.getId(), "tgt_s1",
                TableSequenceConfig.mergeIntoGlobalConfigJson(null, seqCfg, objectMapper));
        s1ProjectId = project.getId();

        // 3. Job A: Dept parent (numeric Long idMappingOutput domain)
        MappingJobDsl deptDsl = new MappingJobDsl();
        deptDsl.setJobCode("S1_JOB_DEPT");
        deptDsl.setJobName("S1 Dept Parent (Numeric ID Map)");
        deptDsl.setSource(singleSource("t0", "SRC_S1", "OLD_DEPT", "DEPT_ID"));
        deptDsl.setContextVars(Collections.singletonList(ctxVar("_pk_dept", "seqNext('tgt_dept')")));
        deptDsl.setIdMappingOutput(idMapOut("S1_DEPT_NUM_MAP", "t0.DEPT_ID", "$ctx._pk_dept"));
        MappingJobDsl.TargetTableSpec deptTgt = targetSpec("t_dept", "tgt_s1", "tgt_dept", "ALLOC_AUTO_INC", "id");
        deptTgt.setFieldMappings(Arrays.asList(
                fmExpr("id", "$ctx._pk_dept"),
                fmDirect("old_dept_id", "t0.DEPT_ID"),
                fmDirect("dept_name", "t0.DEPT_NAME")
        ));
        deptDsl.setTargets(Collections.singletonList(deptTgt));
        saveAndStrictValidateJob(project.getId(), deptDsl, "SINGLE");

        // 4. Job B: Parent job with ALL SmartSourcePicker modes
        MappingJobDsl parentDsl = new MappingJobDsl();
        parentDsl.setJobCode("S1_JOB_PARENT");
        parentDsl.setJobName("S1 Parent All Modes");
        parentDsl.setSource(singleSource("t0", "SRC_S1", "OLD_PARENT", "OLD_ID"));
        parentDsl.getSource().getSplitConfig().setStrategy("SINGLE_STREAM");
        parentDsl.setContextVars(Arrays.asList(
                ctxVar("_pk_parent", "uuid7_32()"),
                ctxVar("_src_ext", "sourceRow(\"SELECT EXT_TAG, EXT_NOTE FROM SRC_S1.OLD_PARENT_EXT WHERE OLD_ID = ?\", t0.OLD_ID)"),
                ctxVar("_lkp_rule", "targetRow(\"SELECT rule_name, discount_rate FROM tgt_s1.dim_price_rule WHERE biz_type = ? AND tier_code = ? AND status = 'ACTIVE' ORDER BY ver_no DESC\", trim(t0.BIZ_TYPE), trim(t0.TIER_CODE))")
        ));
        parentDsl.setIdMappingOutput(idMapOut("S1_PARENT_UUID_MAP", "t0.OLD_ID", "$ctx._pk_parent"));
        MappingJobDsl.TargetTableSpec parentTgt = targetSpec("t_parent", "tgt_s1", "tgt_parent", "EXPR", "id");
        parentTgt.setFieldMappings(Arrays.asList(
                fmExpr("id", "$ctx._pk_parent"),
                fmDirect("old_id", "t0.OLD_ID"),
                fmExpr("biz_code", "concat('BP-', tableSeq('BIZ_PARENT', 6))"),
                fmExpr("trace_uuid", "uuid7()"),
                fmExpr("clean_name", "coalesce(trim(t0.RAW_NAME), 'UNNAMED')"),
                fmExpr("ext_tag", "$ctx._src_ext != nil ? $ctx._src_ext.EXT_TAG : 'NO_EXT'"),
                fmExpr("cat_label", "coalesce(sourceSql(\"SELECT CAT_LABEL FROM SRC_S1.OLD_CAT_REF WHERE CAT_CODE = ?\", t0.CAT_CODE), 'NO_CAT')"),
                fmExpr("region_name", "dbLookup('tgt_s1.dim_region', 'region_code', trim(t0.REGION_CODE), 'region_name', 'UNKNOWN_REG')"),
                fmExpr("rule_name", "coalesce($ctx._lkp_rule != nil ? $ctx._lkp_rule.rule_name : nil, 'DEFAULT_RULE')"),
                fmExpr("amount_cents", "long(t0.AMOUNT * 100)"),
                fmDict("status_name", "t0.STATUS_CD", "E2E_STATUS", "OTHER"),
                fmConst("source_sys", "LEGACY_V1")
        ));
        parentDsl.setTargets(Collections.singletonList(parentTgt));
        MigMappingJob savedParent = saveAndStrictValidateJob(project.getId(), parentDsl, "SINGLE");
        s1ParentJobId = savedParent.getId();

        // Reload & verify persistence
        MigMappingJob reloadedParent = mappingJobService.getById(savedParent.getId());
        MappingJobDsl reloadedParentDsl = objectMapper.readValue(reloadedParent.getDslJson(), MappingJobDsl.class);
        Assertions.assertEquals(12, reloadedParentDsl.getTargets().get(0).getFieldMappings().size());

        // Verify PK-matched source lookup pushes down to native LEFT JOIN while non-PK stays out of pushdown
        DbDialect srcDialect = dialectRegistry.get("H2");
        try (Connection sc = DriverManager.getConnection(srcUrl, "sa", "")) {
            SourceSqlBuilder.CompiledSourceSql compiled = SourceSqlBuilder.build(
                    reloadedParentDsl, "SRC_S1", sc, srcDialect.metadataInspector(), srcDialect.sqlQuoter(),
                    new TransformEngine(new SnowflakeIdGenerator(1L)), true, true);
            Assertions.assertEquals(1, compiled.getPushedSourceLookups().size(),
                    "PK-matched OLD_PARENT_EXT must push down to native SQL LEFT JOIN");
            Assertions.assertTrue(compiled.getSql().toUpperCase(Locale.ROOT).contains("LEFT JOIN"),
                    "Compiled SQL must include pushed LEFT JOIN");
            LookupBatchPrefetcher lbp = LookupBatchPrefetcher.compile(reloadedParentDsl, compiled.getColumnAliases());
            lbp.markPushedSourceLookups(compiled.getPushedSourceLookupKeys());
            Assertions.assertTrue(lbp.hasActiveSourceLookups(),
                    "Non-PK OLD_CAT_REF lookup must remain active for L1/Batch IN");
        }

        // Also prove 0 source lookup SQLs when job only has PK-matched source lookup
        MappingJobDsl pkOnlyDsl = objectMapper.readValue(objectMapper.writeValueAsString(parentDsl), MappingJobDsl.class);
        pkOnlyDsl.getTargets().get(0).getFieldMappings().removeIf(f -> "cat_label".equals(f.getTargetCol()));
        try (Connection sc = DriverManager.getConnection(srcUrl, "sa", "")) {
            SourceSqlBuilder.CompiledSourceSql compiledPkOnly = SourceSqlBuilder.build(
                    pkOnlyDsl, "SRC_S1", sc, srcDialect.metadataInspector(), srcDialect.sqlQuoter(),
                    new TransformEngine(new SnowflakeIdGenerator(1L)), true, true);
            Assertions.assertEquals(1, compiledPkOnly.getPushedSourceLookups().size());
            LookupBatchPrefetcher lbpPkOnly = LookupBatchPrefetcher.compile(pkOnlyDsl, compiledPkOnly.getColumnAliases());
            lbpPkOnly.markPushedSourceLookups(compiledPkOnly.getPushedSourceLookupKeys());
            Assertions.assertFalse(lbpPkOnly.hasActiveSourceLookups(),
                    "PK-only source lookup must leave ZERO active source lookups (0 lookup SQLs)");
        }

        // 5. Job C: Child job depending on BOTH Parent (string uuid7_32 domain) & Dept (numeric domain)
        MappingJobDsl childDsl = new MappingJobDsl();
        childDsl.setJobCode("S1_JOB_CHILD");
        childDsl.setJobName("S1 Child Dependent Job");
        childDsl.setDependsOn(Arrays.asList("S1_JOB_DEPT", "S1_JOB_PARENT"));
        childDsl.setSource(singleSource("t0", "SRC_S1", "OLD_CHILD", "CHILD_OLD_ID"));
        childDsl.getSource().getSplitConfig().setStrategy("SINGLE_STREAM");
        childDsl.setContextVars(Collections.singletonList(
                ctxVar("_parent_id", "idLookup('S1_PARENT_UUID_MAP', t0.PARENT_OLD_ID)")
        ));
        MappingJobDsl.TargetTableSpec childTgt = targetSpec("t_child", "tgt_s1", "tgt_child", "EXPR", "id");
        childTgt.setFieldMappings(Arrays.asList(
                fmExpr("id", "uuid7()"),
                fmDirect("child_old_id", "t0.CHILD_OLD_ID"),
                fmExpr("parent_id", "$ctx._parent_id"),
                fmExpr("dept_id", "idLookup('S1_DEPT_NUM_MAP', t0.DEPT_OLD_ID)"),
                fmExpr("parent_biz_code", "targetSql(\"SELECT biz_code FROM tgt_s1.tgt_parent WHERE id = ?\", $ctx._parent_id)"),
                fmExpr("item_title", "coalesce(sourceSql(\"SELECT ITEM_TITLE FROM SRC_S1.OLD_ITEM_REF WHERE ITEM_CODE = ?\", t0.ITEM_CODE), 'UNKNOWN_ITEM')"),
                fmDirect("qty", "t0.QTY")
        ));
        childDsl.setTargets(Collections.singletonList(childTgt));
        MigMappingJob savedChild = saveAndStrictValidateJob(project.getId(), childDsl, "SINGLE");
        s1ChildJobId = savedChild.getId();

        // 6. Execute full DAG batch synchronously
        MigExecBatch batch = batchOrchestrator.startBatch(project.getId(), null, false);
        Assertions.assertEquals("SUCCESS", batch.getStatus(), "Scenario 1 DAG batch must succeed");
        Assertions.assertEquals(3, batch.getFinishedJobs());
        Assertions.assertEquals(0L, batch.getTotalDirty().longValue(), "Scenario 1 must have 0 dirty rows");

        // 7. Exhaustively verify EVERY row & column in target tables
        Map<Long, String> parentIdByOldId = new HashMap<Long, String>();
        Map<String, String> parentBizCodeById = new HashMap<String, String>();
        Map<Long, Long> deptIdByOldId = new HashMap<Long, Long>();
        TreeSet<Integer> bizSeqNumbers = new TreeSet<Integer>();
        List<String> parentUuid7s = new ArrayList<String>();
        List<String> childUuid7s = new ArrayList<String>();

        try (Connection tc = DriverManager.getConnection(tgtUrl, "sa", "");
             Statement st = tc.createStatement()) {
            // Verify tableSeq synced to target
            try (ResultSet rs = st.executeQuery("SELECT cur_val FROM tgt_s1.sys_seq_table WHERE seq_code = 'BIZ_PARENT'")) {
                Assertions.assertTrue(rs.next());
                Assertions.assertEquals(1060L, rs.getLong(1), "tableSeq cur_val must auto-sync to 1060 (0 gaps)");
            }

            // Dept rows
            try (ResultSet rs = st.executeQuery("SELECT id, old_dept_id, dept_name FROM tgt_s1.tgt_dept")) {
                while (rs.next()) {
                    deptIdByOldId.put(rs.getLong("old_dept_id"), rs.getLong("id"));
                }
            }
            Assertions.assertEquals(5, deptIdByOldId.size());

            // Parent rows
            String[] cats = {"C1", "C2", "C3", "C_MISS"};
            String[] catLabels = {"Cat_Alpha", "Cat_Beta", "Cat_Gamma", "NO_CAT"};
            String[] regs = {"REG_N", "REG_S", "REG_MISS"};
            String[] regNames = {"North_Region", "South_Region", "UNKNOWN_REG"};
            String[] btypes = {"RETAIL", "CORP"};
            String[] tiers = {"GOLD", "SILVER", "BRONZE"};
            String[] statNames = {"ENABLED", "PAUSED", "OTHER"};

            try (ResultSet rs = st.executeQuery("SELECT * FROM tgt_s1.tgt_parent ORDER BY old_id")) {
                int count = 0;
                while (rs.next()) {
                    count++;
                    long oid = rs.getLong("old_id");
                    int i = (int) (oid - 1000L);
                    String id = rs.getString("id");
                    Assertions.assertTrue(UUID7_32_PATTERN.matcher(id).matches(),
                            "Parent PK must be valid 32-char RFC-9562 UUIDv7, got: " + id);
                    parentUuid7s.add(id);
                    parentIdByOldId.put(oid, id);

                    String bizCode = rs.getString("biz_code");
                    Assertions.assertTrue(bizCode.startsWith("BP-"));
                    bizSeqNumbers.add(Integer.parseInt(bizCode.substring(3)));
                    parentBizCodeById.put(id, bizCode);

                    String traceUuid = rs.getString("trace_uuid");
                    Assertions.assertTrue(UUID7_36_PATTERN.matcher(traceUuid).matches(),
                            "trace_uuid must be valid 36-char UUIDv7, got: " + traceUuid);

                    String expectedName = (i % 10 == 0) ? "UNNAMED" : ("Parent_" + i);
                    Assertions.assertEquals(expectedName, rs.getString("clean_name"), "Row " + i + " clean_name");

                    String expectedExt = (i % 6 != 0) ? ("EXT_TAG_" + i) : "NO_EXT";
                    Assertions.assertEquals(expectedExt, rs.getString("ext_tag"), "Row " + i + " ext_tag");

                    Assertions.assertEquals(catLabels[i % cats.length], rs.getString("cat_label"), "Row " + i + " cat_label");
                    Assertions.assertEquals(regNames[i % regs.length], rs.getString("region_name"), "Row " + i + " region_name");

                    String bt = btypes[i % btypes.length];
                    String tr = tiers[i % tiers.length];
                    String expectedRule = "DEFAULT_RULE";
                    if ("RETAIL".equals(bt) && "GOLD".equals(tr)) expectedRule = "R_GOLD_V2";
                    else if ("CORP".equals(bt) && "SILVER".equals(tr)) expectedRule = "C_SILV_V3";
                    Assertions.assertEquals(expectedRule, rs.getString("rule_name"), "Row " + i + " rule_name");

                    Assertions.assertEquals(i * 1000L + 50L, rs.getLong("amount_cents"), "Row " + i + " amount_cents");
                    Assertions.assertEquals(statNames[i % statNames.length], rs.getString("status_name"), "Row " + i + " status_name");
                    Assertions.assertEquals("LEGACY_V1", rs.getString("source_sys"), "Row " + i + " source_sys");
                }
                Assertions.assertEquals(60, count);
            }

            // Verify tableSeq zero gaps: exactly 1001..1060
            Assertions.assertEquals(60, bizSeqNumbers.size());
            Assertions.assertEquals(Integer.valueOf(1001), bizSeqNumbers.first());
            Assertions.assertEquals(Integer.valueOf(1060), bizSeqNumbers.last());

            // Verify parent UUIDv7 monotonicity (single stream order)
            assertStrictlyIncreasing(parentUuid7s, "Parent uuid7_32()");

            // Verify Child rows & 100% FK integrity
            try (ResultSet rs = st.executeQuery("SELECT * FROM tgt_s1.tgt_child ORDER BY child_old_id")) {
                int count = 0;
                while (rs.next()) {
                    count++;
                    long childOldId = rs.getLong("child_old_id");
                    int c = (int) (childOldId - 20000L);
                    long expectedParentOldId = 1000L + ((c - 1) % 60) + 1;
                    long expectedDeptOldId = 500L + (((int) (expectedParentOldId - 1001L)) % 5) + 1;

                    String cid = rs.getString("id");
                    Assertions.assertTrue(UUID7_36_PATTERN.matcher(cid).matches(),
                            "Child PK must be valid 36-char UUIDv7, got: " + cid);
                    childUuid7s.add(cid);

                    String actualParentId = rs.getString("parent_id");
                    Assertions.assertEquals(parentIdByOldId.get(expectedParentOldId), actualParentId,
                            "Child " + c + " parent_id FK must match parent's uuid7_32() PK");
                    Assertions.assertEquals(deptIdByOldId.get(expectedDeptOldId).longValue(), rs.getLong("dept_id"),
                            "Child " + c + " dept_id FK must match numeric dept PK");
                    Assertions.assertEquals(parentBizCodeById.get(actualParentId), rs.getString("parent_biz_code"),
                            "Child " + c + " targetSql lookup on freshly migrated parent must match");

                    String expectedTitle = (c % 3 == 0) ? "UNKNOWN_ITEM"
                            : (c % 2 == 0 ? "Item_Alpha_Desc" : "Item_Beta_Desc");
                    Assertions.assertEquals(expectedTitle, rs.getString("item_title"), "Child " + c + " item_title");
                    Assertions.assertEquals((c % 5) + 1, rs.getInt("qty"), "Child " + c + " qty");
                }
                Assertions.assertEquals(120, count);
            }
            assertStrictlyIncreasing(childUuid7s, "Child uuid7()");
        }
    }

    // =========================================================================
    // Scenario 2 — Sharded (PK_RANGE & AUTO, 4 parallel shards) + Source JOIN
    //              + sourceWhere + LEFT JOIN Pushdown with Colliding Columns
    // =========================================================================

    @Test
    @Order(2)
    void testScenario2_ShardedJoinSourceWherePushdownWithCollidingColumns() throws Exception {
        String srcUrl = h2FileUrl("s2_src", true);
        String tgtUrl = h2FileUrl("s2_tgt", false);

        try (Connection sc = DriverManager.getConnection(srcUrl, "sa", "");
             Statement st = sc.createStatement()) {
            st.execute("CREATE SCHEMA SRC_S2");
            // All 3 tables intentionally share colliding column names: ID, STATUS, NAME!
            st.execute("CREATE TABLE SRC_S2.BASE_ORDER ("
                    + "ID BIGINT PRIMARY KEY, STATUS VARCHAR(16), NAME VARCHAR(64), PROFILE_ID BIGINT, EXTRA_ID BIGINT)");
            st.execute("CREATE TABLE SRC_S2.JOIN_PROFILE ("
                    + "ID BIGINT PRIMARY KEY, STATUS VARCHAR(16), NAME VARCHAR(64))");
            st.execute("CREATE TABLE SRC_S2.LKP_EXTRA ("
                    + "ID BIGINT PRIMARY KEY, STATUS VARCHAR(16), NAME VARCHAR(64))");

            try (PreparedStatement psB = sc.prepareStatement("INSERT INTO SRC_S2.BASE_ORDER VALUES (?, ?, ?, ?, ?)");
                 PreparedStatement psJ = sc.prepareStatement("INSERT INTO SRC_S2.JOIN_PROFILE VALUES (?, ?, ?)");
                 PreparedStatement psL = sc.prepareStatement("INSERT INTO SRC_S2.LKP_EXTRA VALUES (?, ?, ?)")) {
                for (int i = 1; i <= 200; i++) {
                    String baseStatus = (i % 5 == 0) ? "DELETED" : "ACTIVE";
                    String joinStatus = (i % 4 == 0) ? "LOCKED" : "OPEN";
                    psB.setLong(1, i);
                    psB.setString(2, baseStatus);
                    psB.setString(3, "Base_" + i);
                    psB.setLong(4, i);
                    psB.setLong(5, i);
                    psB.addBatch();

                    psJ.setLong(1, i);
                    psJ.setString(2, joinStatus);
                    psJ.setString(3, "Profile_" + i);
                    psJ.addBatch();

                    if (i % 10 != 0) {
                        psL.setLong(1, i);
                        psL.setString(2, (i % 3 == 0) ? "INACTIVE" : "ACTIVE");
                        psL.setString(3, "Extra_" + i);
                        psL.addBatch();
                    }
                }
                psB.executeBatch();
                psJ.executeBatch();
                psL.executeBatch();
            }
        }

        try (Connection tc = DriverManager.getConnection(tgtUrl, "sa", "");
             Statement st = tc.createStatement()) {
            st.execute("CREATE SCHEMA tgt_s2");
            st.execute("CREATE TABLE tgt_s2.out_qualified ("
                    + "id BIGINT PRIMARY KEY, base_name VARCHAR(64), profile_name VARCHAR(64), extra_name VARCHAR(64))");
            st.execute("CREATE TABLE tgt_s2.out_unqualified ("
                    + "id BIGINT PRIMARY KEY, base_name VARCHAR(64), profile_name VARCHAR(64), extra_name VARCHAR(64))");
        }

        MigDatasource srcDs = createDs("E2E_S2_SRC", "SOURCE", srcUrl, "SRC_S2");
        MigDatasource tgtDs = createDs("E2E_S2_TGT", "TARGET", tgtUrl, "tgt_s2");
        MigProject project = createProject("E2E_PROJ_S2", "E2E Scenario 2 Sharded Pushdown",
                srcDs.getId(), "SRC_S2", tgtDs.getId(), "tgt_s2", null);

        // Case 2A: Qualified sourceWhere + PK_RANGE (4 parallel shards) -> pushdown activates cleanly, 0 lookup SQLs!
        MappingJobDsl dslQual = buildScenario2Dsl(
                "S2_JOB_QUALIFIED", "PK_RANGE", "t0.STATUS = 'ACTIVE' AND j1.STATUS = 'OPEN'", "out_qualified");
        MigMappingJob jobQual = saveAndStrictValidateJob(project.getId(), dslQual, "JOIN");

        // Verify pushdown compiled cleanly for qualified WHERE
        DbDialect srcDialect = dialectRegistry.get("H2");
        try (Connection sc = DriverManager.getConnection(srcUrl, "sa", "")) {
            SourceSqlBuilder.CompiledSourceSql compiledQual = SourceSqlBuilder.build(
                    dslQual, "SRC_S2", sc, srcDialect.metadataInspector(), srcDialect.sqlQuoter(),
                    new TransformEngine(new SnowflakeIdGenerator(1L)), true, true);
            Assertions.assertEquals(1, compiledQual.getPushedSourceLookups().size(),
                    "Qualified WHERE with JOIN must safely push down PK-matched 3rd source table lookup");
            LookupBatchPrefetcher lbpQual = LookupBatchPrefetcher.compile(dslQual, compiledQual.getColumnAliases());
            lbpQual.markPushedSourceLookups(compiledQual.getPushedSourceLookupKeys());
            Assertions.assertFalse(lbpQual.hasActiveSourceLookups(),
                    "Qualified case must execute 0 runtime source lookup SQLs");
        }

        // Case 2B: Unqualified WHERE (STATUS = 'ACTIVE') colliding with LKP_EXTRA.STATUS ->
        // pushdown guard must detect collision and safely fall back without Ambiguous column errors!
        // Use SINGLE mode with unqualified STATUS = 'ACTIVE' + AUTO sharding (4 parallel shards)
        MappingJobDsl dslUnqual = new MappingJobDsl();
        dslUnqual.setJobCode("S2_JOB_UNQUALIFIED");
        dslUnqual.setJobName("S2 Unqualified Where Guard Fallback");
        MappingJobDsl.SourceSpec srcU = singleSource("t0", "SRC_S2", "BASE_ORDER", "ID");
        srcU.setWhereClause("STATUS = 'ACTIVE'");
        srcU.getSplitConfig().setStrategy("AUTO");
        srcU.getSplitConfig().setSplitColumn("ID");
        srcU.getSplitConfig().setShardCount(4);
        dslUnqual.setSource(srcU);
        dslUnqual.getRuntimePolicy().setParallelShards(4);
        dslUnqual.setContextVars(Collections.singletonList(
                ctxVar("_src_extra", "sourceRow(\"SELECT NAME, STATUS FROM SRC_S2.LKP_EXTRA WHERE ID = ? AND STATUS = 'ACTIVE'\", t0.EXTRA_ID)")
        ));
        MappingJobDsl.TargetTableSpec tgtU = targetSpec("t_unqual", "tgt_s2", "out_unqualified", "KEEP_SOURCE", "id");
        tgtU.setFieldMappings(Arrays.asList(
                fmDirect("id", "t0.ID"),
                fmDirect("base_name", "t0.NAME"),
                fmConst("profile_name", "SINGLE_MODE"),
                fmExpr("extra_name", "coalesce($ctx._src_extra != nil ? $ctx._src_extra.NAME : nil, 'NO_EXTRA')")
        ));
        dslUnqual.setTargets(Collections.singletonList(tgtU));
        MigMappingJob jobUnqual = saveAndStrictValidateJob(project.getId(), dslUnqual, "SINGLE");

        // Verify guard skips pushdown when unqualified STATUS collides with LKP_EXTRA.STATUS
        try (Connection sc = DriverManager.getConnection(srcUrl, "sa", "")) {
            SourceSqlBuilder.CompiledSourceSql compiledUnqual = SourceSqlBuilder.build(
                    dslUnqual, "SRC_S2", sc, srcDialect.metadataInspector(), srcDialect.sqlQuoter(),
                    new TransformEngine(new SnowflakeIdGenerator(1L)), true, true);
            Assertions.assertTrue(compiledUnqual.getPushedSourceLookups().isEmpty(),
                    "Guard MUST skip pushdown when unqualified WHERE column STATUS collides with lookup table");
        }

        // Run BOTH jobs via real BatchOrchestrator with 4 parallel shards!
        MigExecBatch batch = batchOrchestrator.startBatch(project.getId(),
                Arrays.asList(jobQual.getId(), jobUnqual.getId()), false);
        Assertions.assertEquals("SUCCESS", batch.getStatus(), "Scenario 2 sharded batch must succeed with 0 SQL errors");
        Assertions.assertEquals(0L, batch.getTotalDirty().longValue());

        // Verify 4 shards were actually planned & executed for each job
        List<MigExecJobRun> jobRuns = jobRunMapper.selectList(
                new LambdaQueryWrapper<MigExecJobRun>().eq(MigExecJobRun::getBatchId, batch.getId()));
        Assertions.assertEquals(2, jobRuns.size());
        for (MigExecJobRun jr : jobRuns) {
            List<MigExecShard> shards = shardMapper.selectList(
                    new LambdaQueryWrapper<MigExecShard>().eq(MigExecShard::getJobRunId, jr.getId()));
            Assertions.assertEquals(4, shards.size(), "Job " + jr.getJobCode() + " must execute across 4 shards");
            for (MigExecShard sh : shards) {
                Assertions.assertEquals("SUCCESS", sh.getStatus());
                Assertions.assertEquals("PK_RANGE", sh.getSplitStrategy());
            }
        }

        // Verify exact row counts & column values for BOTH targets
        try (Connection tc = DriverManager.getConnection(tgtUrl, "sa", "");
             Statement st = tc.createStatement()) {
            // Case 2A: i in 1..200 where i%5!=0 AND i%4!=0 => 200 - 40 - 50 + 10 = 120 rows
            int qualCount = 0;
            try (ResultSet rs = st.executeQuery("SELECT * FROM tgt_s2.out_qualified ORDER BY id")) {
                while (rs.next()) {
                    qualCount++;
                    int id = rs.getInt("id");
                    Assertions.assertTrue(id % 5 != 0 && id % 4 != 0);
                    Assertions.assertEquals("Base_" + id, rs.getString("base_name"));
                    Assertions.assertEquals("Profile_" + id, rs.getString("profile_name"));
                    String expectedExtra = (id % 10 != 0 && id % 3 != 0) ? ("Extra_" + id) : "NO_EXTRA";
                    Assertions.assertEquals(expectedExtra, rs.getString("extra_name"), "Qualified row " + id);
                }
            }
            Assertions.assertEquals(120, qualCount);

            // Case 2B: i in 1..200 where i%5!=0 => 160 rows
            int unqualCount = 0;
            try (ResultSet rs = st.executeQuery("SELECT * FROM tgt_s2.out_unqualified ORDER BY id")) {
                while (rs.next()) {
                    unqualCount++;
                    int id = rs.getInt("id");
                    Assertions.assertTrue(id % 5 != 0);
                    Assertions.assertEquals("Base_" + id, rs.getString("base_name"));
                    String expectedExtra = (id % 10 != 0 && id % 3 != 0) ? ("Extra_" + id) : "NO_EXTRA";
                    Assertions.assertEquals(expectedExtra, rs.getString("extra_name"), "Unqualified row " + id);
                }
            }
            Assertions.assertEquals(160, unqualCount);
        }
    }

    // =========================================================================
    // Scenario 3 — 1:N Multi-Target Split (拆表路由) with Shared $ctx Variables
    // =========================================================================

    @Test
    @Order(3)
    void testScenario3_OneToNSplitWithSharedCtxVariablesZeroChunkLeakage() throws Exception {
        String srcUrl = h2FileUrl("s3_src", true);
        String tgtUrl = h2FileUrl("s3_tgt", false);

        try (Connection sc = DriverManager.getConnection(srcUrl, "sa", "");
             Statement st = sc.createStatement()) {
            st.execute("CREATE SCHEMA SRC_S3");
            st.execute("CREATE TABLE SRC_S3.OLD_MEMBER ("
                    + "MEM_ID BIGINT PRIMARY KEY, IS_ACTIVE INT, TIER VARCHAR(16), "
                    + "REGION_CODE VARCHAR(16), GRADE_CODE VARCHAR(16))");
            st.execute("CREATE TABLE SRC_S3.OLD_GRADE ("
                    + "GRADE_CODE VARCHAR(16) PRIMARY KEY, GRADE_LABEL VARCHAR(32), BONUS_PCT INT)");
            st.execute("INSERT INTO SRC_S3.OLD_GRADE VALUES ('G1', 'Gold_Grade', 15)");
            st.execute("INSERT INTO SRC_S3.OLD_GRADE VALUES ('G2', 'Silver_Grade', 5)");

            try (PreparedStatement ps = sc.prepareStatement("INSERT INTO SRC_S3.OLD_MEMBER VALUES (?, ?, ?, ?, ?)")) {
                // 120 rows spanning multiple chunks (batchSize=25) with alternating hits, misses, nulls, VIP, inactive
                for (int i = 1; i <= 120; i++) {
                    int active = (i % 6 == 0) ? 0 : 1; // 20 inactive -> skipped by BOTH targets
                    String tier = (i % 3 == 1) ? "VIP" : "STD";
                    String reg = (i % 4 == 0) ? null : (i % 2 == 0 ? "R_EAST" : "R_MISS");
                    String grade = (i % 5 == 0) ? null : (i % 2 == 1 ? "G1" : "G_MISS");
                    ps.setLong(1, i);
                    ps.setInt(2, active);
                    ps.setString(3, tier);
                    ps.setString(4, reg);
                    ps.setString(5, grade);
                    ps.addBatch();
                }
                ps.executeBatch();
            }
        }

        try (Connection tc = DriverManager.getConnection(tgtUrl, "sa", "");
             Statement st = tc.createStatement()) {
            st.execute("CREATE SCHEMA tgt_s3");
            st.execute("CREATE TABLE tgt_s3.dim_region ("
                    + "region_code VARCHAR(16) PRIMARY KEY, region_name VARCHAR(32))");
            st.execute("INSERT INTO tgt_s3.dim_region VALUES ('R_EAST', 'East_Zone')");

            st.execute("CREATE TABLE tgt_s3.tgt_split_main ("
                    + "id VARCHAR(32) PRIMARY KEY, old_mem_id BIGINT, region_name VARCHAR(32), grade_label VARCHAR(32))");
            st.execute("CREATE TABLE tgt_s3.tgt_split_vip ("
                    + "id VARCHAR(32) PRIMARY KEY, main_id VARCHAR(32) NOT NULL, old_mem_id BIGINT, "
                    + "region_name VARCHAR(32), grade_label VARCHAR(32))");
        }

        MigDatasource srcDs = createDs("E2E_S3_SRC", "SOURCE", srcUrl, "SRC_S3");
        MigDatasource tgtDs = createDs("E2E_S3_TGT", "TARGET", tgtUrl, "tgt_s3");
        MigProject project = createProject("E2E_PROJ_S3", "E2E Scenario 3 1:N Split",
                srcDs.getId(), "SRC_S3", tgtDs.getId(), "tgt_s3", null);

        MappingJobDsl dsl = new MappingJobDsl();
        dsl.setJobCode("S3_JOB_SPLIT");
        dsl.setJobName("S3 1:N Split Shared Ctx");
        dsl.setSource(singleSource("t0", "SRC_S3", "OLD_MEMBER", "MEM_ID"));
        dsl.getSource().getSplitConfig().setStrategy("SINGLE_STREAM");
        dsl.getRuntimePolicy().setFetchSize(25);
        dsl.setContextVars(Arrays.asList(
                ctxVar("_pk_main", "uuid7_32()"),
                ctxVar("_lkp_reg", "targetRow(\"SELECT region_name FROM tgt_s3.dim_region WHERE region_code = ?\", t0.REGION_CODE)"),
                ctxVar("_src_grd", "sourceRow(\"SELECT GRADE_LABEL, BONUS_PCT FROM SRC_S3.OLD_GRADE WHERE GRADE_CODE = ?\", t0.GRADE_CODE)")
        ));

        MappingJobDsl.TargetTableSpec tMain = targetSpec("t_main", "tgt_s3", "tgt_split_main", "EXPR", "id");
        tMain.getWriteStrategy().setBatchSize(25);
        tMain.setRouteCondition("t0.IS_ACTIVE == 1");
        tMain.setFieldMappings(Arrays.asList(
                fmExpr("id", "$ctx._pk_main"),
                fmDirect("old_mem_id", "t0.MEM_ID"),
                fmExpr("region_name", "$ctx._lkp_reg != nil ? $ctx._lkp_reg.region_name : nil"),
                fmExpr("grade_label", "$ctx._src_grd != nil ? $ctx._src_grd.GRADE_LABEL : nil")
        ));

        MappingJobDsl.TargetTableSpec tVip = targetSpec("t_vip", "tgt_s3", "tgt_split_vip", "EXPR", "id");
        tVip.getWriteStrategy().setBatchSize(25);
        tVip.setRouteCondition("t0.IS_ACTIVE == 1 && t0.TIER == 'VIP'");
        tVip.setFieldMappings(Arrays.asList(
                fmExpr("id", "uuid7_32()"),
                fmExpr("main_id", "$ctx._pk_main"),
                fmDirect("old_mem_id", "t0.MEM_ID"),
                fmExpr("region_name", "$ctx._lkp_reg != nil ? $ctx._lkp_reg.region_name : nil"),
                fmExpr("grade_label", "$ctx._src_grd != nil ? $ctx._src_grd.GRADE_LABEL : nil")
        ));
        dsl.setTargets(Arrays.asList(tMain, tVip));
        saveAndStrictValidateJob(project.getId(), dsl, "ONE_TO_N");

        MigExecBatch batch = batchOrchestrator.startBatch(project.getId(), null, false);
        Assertions.assertEquals("SUCCESS", batch.getStatus());
        Assertions.assertEquals(0L, batch.getTotalDirty().longValue());

        Map<Long, String[]> mainByOldId = new HashMap<Long, String[]>();
        try (Connection tc = DriverManager.getConnection(tgtUrl, "sa", "");
             Statement st = tc.createStatement()) {
            try (ResultSet rs = st.executeQuery("SELECT * FROM tgt_s3.tgt_split_main ORDER BY old_mem_id")) {
                while (rs.next()) {
                    long mid = rs.getLong("old_mem_id");
                    int i = (int) mid;
                    Assertions.assertTrue(i % 6 != 0, "Inactive row " + i + " must be skipped");
                    String pk = rs.getString("id");
                    Assertions.assertTrue(UUID7_32_PATTERN.matcher(pk).matches());
                    String reg = rs.getString("region_name");
                    String grd = rs.getString("grade_label");
                    String expReg = (i % 4 != 0 && i % 2 == 0) ? "East_Zone" : null;
                    String expGrd = (i % 5 != 0 && i % 2 == 1) ? "Gold_Grade" : null;
                    Assertions.assertEquals(expReg, reg, "Zero cross-row leakage on region_name for row " + i);
                    Assertions.assertEquals(expGrd, grd, "Zero cross-row leakage on grade_label for row " + i);
                    mainByOldId.put(mid, new String[]{pk, reg, grd});
                }
            }
            Assertions.assertEquals(100, mainByOldId.size(), "100 active rows routed to tgt_split_main");

            int vipCount = 0;
            try (ResultSet rs = st.executeQuery("SELECT * FROM tgt_s3.tgt_split_vip ORDER BY old_mem_id")) {
                while (rs.next()) {
                    vipCount++;
                    long mid = rs.getLong("old_mem_id");
                    int i = (int) mid;
                    Assertions.assertTrue(i % 6 != 0 && i % 3 == 1);
                    String[] mainRow = mainByOldId.get(mid);
                    Assertions.assertNotNull(mainRow);
                    Assertions.assertEquals(mainRow[0], rs.getString("main_id"),
                            "Shared $ctx._pk_main must be identical across split target tables for row " + i);
                    Assertions.assertEquals(mainRow[1], rs.getString("region_name"),
                            "Shared $ctx._lkp_reg must match across split tables for row " + i);
                    Assertions.assertEquals(mainRow[2], rs.getString("grade_label"),
                            "Shared $ctx._src_grd must match across split tables for row " + i);
                }
            }
            // i in 1..120 where i%3==1 (40 rows) and i%6!=0 (none of i%3==1 is divisible by 6) => 40 rows
            Assertions.assertEquals(40, vipCount, "40 VIP rows routed to tgt_split_vip");
        }
    }

    // =========================================================================
    // Scenario 4 — Row Explode (一拆多行) with UUIDv7 PK + Target & Source Lookups
    // =========================================================================

    @Test
    @Order(4)
    void testScenario4_RowExplodeWithUuid7PkAndLookups() throws Exception {
        String srcUrl = h2FileUrl("s4_src", true);
        String tgtUrl = h2FileUrl("s4_tgt", false);

        try (Connection sc = DriverManager.getConnection(srcUrl, "sa", "");
             Statement st = sc.createStatement()) {
            st.execute("CREATE SCHEMA SRC_S4");
            st.execute("CREATE TABLE SRC_S4.OLD_DOC ("
                    + "DOC_ID BIGINT PRIMARY KEY, TAG_LIST VARCHAR(128))");
            st.execute("CREATE TABLE SRC_S4.OLD_DOC_META ("
                    + "DOC_ID BIGINT PRIMARY KEY, AUTHOR VARCHAR(32))");

            st.execute("INSERT INTO SRC_S4.OLD_DOC VALUES (1, 'ALPHA,BETA,GAMMA')");
            st.execute("INSERT INTO SRC_S4.OLD_DOC VALUES (2, 'BETA,,DELTA')"); // empty middle skipped
            st.execute("INSERT INTO SRC_S4.OLD_DOC VALUES (3, 'ALPHA')");
            st.execute("INSERT INTO SRC_S4.OLD_DOC VALUES (4, '')"); // 0 exploded rows
            st.execute("INSERT INTO SRC_S4.OLD_DOC VALUES (5, 'GAMMA,UNKNOWN_TAG')");

            st.execute("INSERT INTO SRC_S4.OLD_DOC_META VALUES (1, 'Alice')");
            st.execute("INSERT INTO SRC_S4.OLD_DOC_META VALUES (2, 'Bob')");
            st.execute("INSERT INTO SRC_S4.OLD_DOC_META VALUES (3, 'Carol')");
            st.execute("INSERT INTO SRC_S4.OLD_DOC_META VALUES (5, 'Dave')");
        }

        try (Connection tc = DriverManager.getConnection(tgtUrl, "sa", "");
             Statement st = tc.createStatement()) {
            st.execute("CREATE SCHEMA tgt_s4");
            st.execute("CREATE TABLE tgt_s4.dim_tag ("
                    + "tag_code VARCHAR(32) PRIMARY KEY, tag_group VARCHAR(32))");
            st.execute("INSERT INTO tgt_s4.dim_tag VALUES ('ALPHA', 'GRP_1')");
            st.execute("INSERT INTO tgt_s4.dim_tag VALUES ('BETA', 'GRP_2')");
            st.execute("INSERT INTO tgt_s4.dim_tag VALUES ('GAMMA', 'GRP_3')");
            st.execute("INSERT INTO tgt_s4.dim_tag VALUES ('DELTA', 'GRP_4')");

            st.execute("CREATE TABLE tgt_s4.tgt_doc_tag ("
                    + "id VARCHAR(32) PRIMARY KEY, doc_id BIGINT NOT NULL, "
                    + "tag_code VARCHAR(32) NOT NULL, tag_group VARCHAR(32), author VARCHAR(32))");
        }

        MigDatasource srcDs = createDs("E2E_S4_SRC", "SOURCE", srcUrl, "SRC_S4");
        MigDatasource tgtDs = createDs("E2E_S4_TGT", "TARGET", tgtUrl, "tgt_s4");
        MigProject project = createProject("E2E_PROJ_S4", "E2E Scenario 4 Row Explode",
                srcDs.getId(), "SRC_S4", tgtDs.getId(), "tgt_s4", null);

        MappingJobDsl dsl = new MappingJobDsl();
        dsl.setJobCode("S4_JOB_EXPLODE");
        dsl.setJobName("S4 Row Explode UUIDv7");
        dsl.setSource(singleSource("t0", "SRC_S4", "OLD_DOC", "DOC_ID"));
        dsl.getSource().getSplitConfig().setStrategy("SINGLE_STREAM");

        MappingJobDsl.TargetTableSpec tgt = targetSpec("t_doc_tag", "tgt_s4", "tgt_doc_tag", "EXPR", "id");
        MappingJobDsl.RowExplodeSpec exp = new MappingJobDsl.RowExplodeSpec();
        exp.setEnabled(true);
        exp.setMode("SPLIT_STR");
        exp.setSourceCols(Collections.singletonList("t0.TAG_LIST"));
        exp.setDelimiter(",");
        exp.setItemAlias("tagItem");
        exp.setSkipEmpty(true);
        tgt.setRowExplode(exp);

        tgt.setFieldMappings(Arrays.asList(
                fmExpr("id", "uuid7_32()"),
                fmDirect("doc_id", "t0.DOC_ID"),
                fmExpr("tag_code", "tagItem"),
                fmExpr("tag_group", "dbLookup('tgt_s4.dim_tag', 'tag_code', tagItem, 'tag_group', 'OTHER_GRP')"),
                fmExpr("author", "coalesce(sourceSql(\"SELECT AUTHOR FROM SRC_S4.OLD_DOC_META WHERE DOC_ID = ?\", t0.DOC_ID), 'ANON')")
        ));
        dsl.setTargets(Collections.singletonList(tgt));

        // 1. Strict validation & save must accept uuid7_32() on row-explode target cleanly
        MigMappingJob saved = saveAndStrictValidateJob(project.getId(), dsl, "ONE_TO_N");

        // 2. DryRunExecutor must run cleanly with 0 errors and distinct valid uuid7_32() PKs
        DryRunExecutor.DryRunResult dry = mappingJobService.dryRun(saved.getId(), null, 10);
        Assertions.assertTrue(dry.getErrors().isEmpty(), "Row-explode DryRun must have 0 errors, got: " + dry.getErrors());
        DryRunExecutor.TargetPreview tp = dry.getTargets().get("t_doc_tag");
        Assertions.assertNotNull(tp);
        Assertions.assertEquals(8, tp.getPreviewRows().size(), "3 + 2 + 1 + 0 + 2 = 8 exploded rows");
        Set<String> dryPks = new HashSet<String>();
        for (Map<String, Object> pr : tp.getPreviewRows()) {
            String pk = String.valueOf(pr.get("id"));
            Assertions.assertTrue(UUID7_32_PATTERN.matcher(pk).matches(), "DryRun exploded PK invalid: " + pk);
            Assertions.assertTrue(dryPks.add(pk), "DryRun exploded PKs must be distinct");
        }

        // 3. Full BatchOrchestrator execution
        MigExecBatch batch = batchOrchestrator.startBatch(project.getId(), null, false);
        Assertions.assertEquals("SUCCESS", batch.getStatus());
        Assertions.assertEquals(0L, batch.getTotalDirty().longValue());

        List<String> persistedPks = new ArrayList<String>();
        Map<String, String[]> rowsByDocTag = new HashMap<String, String[]>();
        try (Connection tc = DriverManager.getConnection(tgtUrl, "sa", "");
             Statement st = tc.createStatement();
             ResultSet rs = st.executeQuery("SELECT id, doc_id, tag_code, tag_group, author FROM tgt_s4.tgt_doc_tag ORDER BY id")) {
            while (rs.next()) {
                String pk = rs.getString("id");
                Assertions.assertTrue(UUID7_32_PATTERN.matcher(pk).matches());
                persistedPks.add(pk);
                rowsByDocTag.put(rs.getLong("doc_id") + ":" + rs.getString("tag_code"),
                        new String[]{rs.getString("tag_group"), rs.getString("author")});
            }
        }
        Assertions.assertEquals(8, persistedPks.size());
        Assertions.assertEquals(8, new HashSet<String>(persistedPks).size(), "All 8 exploded PKs must be unique");
        assertStrictlyIncreasing(persistedPks, "Exploded uuid7_32() PKs");
        Assertions.assertArrayEquals(new String[]{"GRP_1", "Alice"}, rowsByDocTag.get("1:ALPHA"));
        Assertions.assertArrayEquals(new String[]{"GRP_2", "Alice"}, rowsByDocTag.get("1:BETA"));
        Assertions.assertArrayEquals(new String[]{"GRP_3", "Alice"}, rowsByDocTag.get("1:GAMMA"));
        Assertions.assertArrayEquals(new String[]{"GRP_2", "Bob"}, rowsByDocTag.get("2:BETA"));
        Assertions.assertArrayEquals(new String[]{"GRP_4", "Bob"}, rowsByDocTag.get("2:DELTA"));
        Assertions.assertArrayEquals(new String[]{"GRP_1", "Carol"}, rowsByDocTag.get("3:ALPHA"));
        Assertions.assertArrayEquals(new String[]{"GRP_3", "Dave"}, rowsByDocTag.get("5:GAMMA"));
        Assertions.assertArrayEquals(new String[]{"OTHER_GRP", "Dave"}, rowsByDocTag.get("5:UNKNOWN_TAG"));
    }

    // =========================================================================
    // Scenario 5 — Windows Low-Pool / Same-DS / L2 Off-Heap Spill / Crash-Orphan
    //              Cleanup & IdMapStore Cross-Slice Reopen + Windows Delete
    // =========================================================================

    @Test
    @Order(5)
    void testScenario5_WindowsLowPoolSameDsL2SpillOrphanCleanupAndCrossSliceIdMap() throws Exception {
        // Part 5A: Same-DS + tiny pool (maxPoolSize=10 via tuning + 8 via direct Hikari stress) +
        // 4 parallel shards + target lookup + source lookup + forced L2 off-heap spill + IdMapStore!
        String sharedUrl = h2FileUrl("s5_same_ds", false);
        try (Connection c = DriverManager.getConnection(sharedUrl, "sa", "");
             Statement st = c.createStatement()) {
            st.execute("CREATE SCHEMA s5");
            st.execute("CREATE TABLE s5.src_main (id BIGINT PRIMARY KEY, dim_key VARCHAR(32), src_ref_key VARCHAR(32))");
            st.execute("CREATE TABLE s5.dim_tgt_l2 (k VARCHAR(32) PRIMARY KEY, v VARCHAR(64))");
            st.execute("CREATE TABLE s5.dim_src_l2 (k VARCHAR(32) PRIMARY KEY, v VARCHAR(64))");
            st.execute("CREATE TABLE s5.tgt_out (id VARCHAR(32) PRIMARY KEY, old_id BIGINT, tgt_v VARCHAR(64), src_v VARCHAR(64))");

            try (PreparedStatement psM = c.prepareStatement("INSERT INTO s5.src_main VALUES (?, ?, ?)");
                 PreparedStatement psT = c.prepareStatement("INSERT INTO s5.dim_tgt_l2 VALUES (?, ?)");
                 PreparedStatement psS = c.prepareStatement("INSERT INTO s5.dim_src_l2 VALUES (?, ?)")) {
                for (int i = 1; i <= 300; i++) {
                    psT.setString(1, "TK_" + i); psT.setString(2, "TV_" + i); psT.addBatch();
                    psS.setString(1, "SK_" + i); psS.setString(2, "SV_" + i); psS.addBatch();
                }
                psT.executeBatch();
                psS.executeBatch();

                for (int i = 1; i <= 240; i++) {
                    psM.setLong(1, i);
                    psM.setString(2, "TK_" + i);
                    psM.setString(3, "SK_" + i);
                    psM.addBatch();
                }
                psM.executeBatch();
            }
        }

        // Temporarily set small pool & small L1 threshold (50) with L2 threshold (2000) so 300-row dims spill to L2 off-heap!
        int prevPool = properties.getMaxPoolSize();
        int prevL1 = properties.getLookupSmallTablePreloadThreshold();
        int prevL2 = properties.getLookupOffHeapPreloadThreshold();
        boolean prevPushdown = properties.isEnableSourceLookupJoinPushdown();
        try {
            properties.setMaxPoolSize(10); // smallest valid pool in DynamicDataSourceManager
            properties.setLookupSmallTablePreloadThreshold(50);
            properties.setLookupOffHeapPreloadThreshold(2000);
            properties.setEnableSourceLookupJoinPushdown(false); // ensure source dim also exercises L2 spill!
            dsManager.evictPoolsOnly();

            MigDatasource sameDs = createDs("E2E_S5_SAME_DS", "BOTH", sharedUrl, "s5");
            MigProject project = createProject("E2E_PROJ_S5", "E2E Scenario 5 Same-DS Low-Pool L2",
                    sameDs.getId(), "s5", sameDs.getId(), "s5", null);

            MappingJobDsl dsl = new MappingJobDsl();
            dsl.setJobCode("S5_JOB_SAME_DS");
            dsl.setJobName("S5 Same-DS Low-Pool L2 Spill");
            dsl.setSource(singleSource("t0", "s5", "src_main", "id"));
            dsl.getSource().getSplitConfig().setStrategy("PK_RANGE");
            dsl.getSource().getSplitConfig().setSplitColumn("id");
            dsl.getSource().getSplitConfig().setShardCount(4);
            dsl.getRuntimePolicy().setParallelShards(4);
            dsl.setContextVars(Collections.singletonList(ctxVar("_pk", "uuid7_32()")));
            dsl.setIdMappingOutput(idMapOut("S5_SAME_DS_MAP", "t0.id", "$ctx._pk"));

            MappingJobDsl.TargetTableSpec tgt = targetSpec("t_out", "s5", "tgt_out", "EXPR", "id");
            tgt.setFieldMappings(Arrays.asList(
                    fmExpr("id", "$ctx._pk"),
                    fmDirect("old_id", "t0.id"),
                    fmExpr("tgt_v", "targetSql(\"SELECT v FROM s5.dim_tgt_l2 WHERE k = ?\", t0.dim_key)"),
                    fmExpr("src_v", "sourceSql(\"SELECT v FROM s5.dim_src_l2 WHERE k = ?\", t0.src_ref_key)")
            ));
            dsl.setTargets(Collections.singletonList(tgt));
            saveAndStrictValidateJob(project.getId(), dsl, "SINGLE");

            // Execute with 30s timeout guard to prove zero deadlocks under same-DS low-pool + 4 shards + L2 + IdMapStore
            ExecutorService guard = Executors.newSingleThreadExecutor();
            try {
                Future<MigExecBatch> fut = guard.submit(() -> batchOrchestrator.startBatch(project.getId(), null, false));
                MigExecBatch batch = fut.get(30, TimeUnit.SECONDS);
                Assertions.assertEquals("SUCCESS", batch.getStatus(), "Same-DS low-pool L2 batch must complete cleanly");
                Assertions.assertEquals(0L, batch.getTotalDirty().longValue());
            } finally {
                guard.shutdownNow();
            }

            // Verify 240 rows exact
            try (Connection c = DriverManager.getConnection(sharedUrl, "sa", "");
                 Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery("SELECT old_id, tgt_v, src_v FROM s5.tgt_out ORDER BY old_id")) {
                int cnt = 0;
                while (rs.next()) {
                    cnt++;
                    long oid = rs.getLong("old_id");
                    Assertions.assertEquals("TV_" + oid, rs.getString("tgt_v"));
                    Assertions.assertEquals("SV_" + oid, rs.getString("src_v"));
                }
                Assertions.assertEquals(240, cnt);
            }

            // Verify ZERO leftover L2 temp .db files in <workDir>/tmp/ after completion
            Path tmpDir = workDirManager.getWorkDir().resolve("tmp");
            if (Files.exists(tmpDir)) {
                try (Stream<Path> s = Files.list(tmpDir)) {
                    List<Path> leftovers = new ArrayList<Path>();
                    s.forEach(p -> {
                        String fn = p.getFileName().toString().toLowerCase(Locale.ROOT);
                        if (fn.startsWith("lkp-") || fn.startsWith("lookup_l2_")) {
                            leftovers.add(p);
                        }
                    });
                    Assertions.assertTrue(leftovers.isEmpty(),
                            "Zero leftover L2 lookup .db files allowed in tmp/, found: " + leftovers);
                }
            }

            // Also test direct maxPoolSize=8 tiny HikariCP concurrent lookup stress (4 shards) with 0 connection leaks
            HikariConfig hc = new HikariConfig();
            hc.setJdbcUrl(sharedUrl);
            hc.setUsername("sa");
            hc.setPassword("");
            hc.setMaximumPoolSize(8);
            hc.setConnectionTimeout(5000L);
            try (HikariDataSource tinyPool = new HikariDataSource(hc)) {
                ExecutorService workers = Executors.newFixedThreadPool(4);
                try {
                    List<Future<Integer>> futs = new ArrayList<Future<Integer>>();
                    for (int s = 0; s < 4; s++) {
                        final int shard = s;
                        futs.add(workers.submit(new Callable<Integer>() {
                            @Override
                            public Integer call() throws Exception {
                                int hits = 0;
                                try (Connection conn = tinyPool.getConnection();
                                     PreparedStatement ps = conn.prepareStatement("SELECT v FROM s5.dim_tgt_l2 WHERE k = ?")) {
                                    for (int i = shard * 50 + 1; i <= (shard + 1) * 50; i++) {
                                        ps.setString(1, "TK_" + i);
                                        try (ResultSet rs = ps.executeQuery()) {
                                            if (rs.next() && ("TV_" + i).equals(rs.getString(1))) {
                                                hits++;
                                            }
                                        }
                                    }
                                }
                                return hits;
                            }
                        }));
                    }
                    int totalHits = 0;
                    for (Future<Integer> f : futs) {
                        totalHits += f.get(15, TimeUnit.SECONDS);
                    }
                    Assertions.assertEquals(200, totalHits);
                    Assertions.assertEquals(0, tinyPool.getHikariPoolMXBean().getActiveConnections(),
                            "Zero leaked connections on 8-conn tiny pool");
                } finally {
                    workers.shutdownNow();
                }
            }
        } finally {
            properties.setMaxPoolSize(prevPool);
            properties.setLookupSmallTablePreloadThreshold(prevL1);
            properties.setLookupOffHeapPreloadThreshold(prevL2);
            properties.setEnableSourceLookupJoinPushdown(prevPushdown);
            dsManager.evictPoolsOnly();
        }

        // Part 5B: WorkDirManager startup cleanup removes pre-seeded orphan tmp/lkp-stale-crash.db & lookup_l2_*.db
        // while strictly preserving idmap.db and unrelated files!
        Path tmpDir = workDirManager.getWorkDir().resolve("tmp");
        Files.createDirectories(tmpDir);
        Path orphanLkp = tmpDir.resolve("lkp-stale-crash.db");
        Path orphanLkpSidecar = tmpDir.resolve("lkp-stale-crash.db.p");
        Path orphanL2 = tmpDir.resolve("lookup_l2_deadbeef.db");
        Path unrelatedTmp = tmpDir.resolve("keep-me.txt");
        Files.write(orphanLkp, "stale".getBytes(StandardCharsets.UTF_8));
        Files.write(orphanLkpSidecar, "stale-p".getBytes(StandardCharsets.UTF_8));
        Files.write(orphanL2, "stale-l2".getBytes(StandardCharsets.UTF_8));
        Files.write(unrelatedTmp, "do-not-delete".getBytes(StandardCharsets.UTF_8));

        Path idmapDir = workDirManager.getIdMapDir("project_preserve_test");
        Files.createDirectories(idmapDir);
        Path preservedIdMap = idmapDir.resolve("idmap.db");
        Files.write(preservedIdMap, "precious-idmap".getBytes(StandardCharsets.UTF_8));

        int cleaned = workDirManager.cleanupOrphanTempFiles();
        Assertions.assertEquals(3, cleaned, "cleanupOrphanTempFiles must remove exactly the 3 seeded orphan lookup files");
        workDirManager.initDirectories();

        Assertions.assertFalse(Files.exists(orphanLkp),
                "WorkDirManager startup cleanup MUST delete orphan tmp/lkp-stale-crash.db");
        Assertions.assertFalse(Files.exists(orphanLkpSidecar),
                "WorkDirManager startup cleanup MUST delete orphan tmp/lkp-stale-crash.db.p");
        Assertions.assertFalse(Files.exists(orphanL2),
                "WorkDirManager startup cleanup MUST delete orphan tmp/lookup_l2_*.db");
        Assertions.assertTrue(Files.exists(unrelatedTmp),
                "WorkDirManager startup cleanup MUST NOT delete non-lookup files");
        Assertions.assertTrue(Files.exists(preservedIdMap),
                "WorkDirManager startup cleanup MUST preserve idmap.db");

        // Part 5C: Reopening IdMapStore across different slice shifts (4MB vs 16MB) + Windows delete!
        Path sliceTestDir = tempWorkDir.resolve("s5_slice_compat");
        Files.createDirectories(sliceTestDir);
        File dbFile = sliceTestDir.resolve("idmap.db").toFile();

        java.lang.reflect.Constructor<IdMapStore> sliceCtor =
                IdMapStore.class.getDeclaredConstructor(Path.class, int.class, int.class);
        sliceCtor.setAccessible(true);

        // Write 5,000 STRING + LONG entries with 4MB slices (sliceShift=22)
        try (IdMapStore store4m = sliceCtor.newInstance(sliceTestDir, 4096, 22)) {
            for (int i = 0; i < 5000; i++) {
                store4m.putValue("SLICE_STR", "OLD_" + i, "0194abcd000070008000" + String.format("%012d", i));
                store4m.put("SLICE_NUM", "OLD_" + i, 100000L + i);
            }
            store4m.flush();
        }

        // Reopen with 16MB slices (sliceShift=24) & verify every entry + append more
        try (IdMapStore store16m = sliceCtor.newInstance(sliceTestDir, 4096, 24)) {
            for (int i = 0; i < 5000; i++) {
                Assertions.assertEquals("0194abcd000070008000" + String.format("%012d", i),
                        store16m.getValue("SLICE_STR", "OLD_" + i));
                Assertions.assertEquals(Long.valueOf(100000L + i), store16m.get("SLICE_NUM", "OLD_" + i));
            }
            store16m.putValue("SLICE_STR", "OLD_EXTRA", "0194abcd000070008000999999999999");
            store16m.flush();
        }

        // Reopen with default constructor (heap-aware slice shift), write & close, then assert Windows NTFS delete succeeds!
        try (IdMapStore storeDefault = new IdMapStore(sliceTestDir)) {
            Assertions.assertEquals("0194abcd000070008000000000000042", storeDefault.getValue("SLICE_STR", "OLD_42"));
            Assertions.assertEquals("0194abcd000070008000999999999999", storeDefault.getValue("SLICE_STR", "OLD_EXTRA"));
            Assertions.assertEquals(Long.valueOf(100042L), storeDefault.get("SLICE_NUM", "OLD_42"));
            storeDefault.putValue("SLICE_STR", "OLD_IDMAP", "0194abcd000070008000888888888888");
            storeDefault.flush();
        }
        try (IdMapStore storeVerify = sliceCtor.newInstance(sliceTestDir, 4096, 22)) {
            Assertions.assertEquals("0194abcd000070008000888888888888", storeVerify.getValue("SLICE_STR", "OLD_IDMAP"));
        }
        Assertions.assertTrue(Files.deleteIfExists(dbFile.toPath()),
                "Windows NTFS file handle MUST be released on IdMapStore.close() so Files.deleteIfExists succeeds!");
    }

    // =========================================================================
    // Scenario 6 — DryRunExecutor Diagnostics + RowXRayService +
    //              BucketFingerprintVerifyService + EngineTuningService Round-Trip
    // =========================================================================

    @Test
    @Order(6)
    void testScenario6_DryRunDiagnosticsRowXRayBucketVerifyAndEngineTuningRoundTrip() throws Exception {
        Assertions.assertNotNull(s1ProjectId, "Scenario 1 must run first");
        Assertions.assertNotNull(s1ParentJobId, "Scenario 1 parent job must exist");

        // --- 6A: DryRunExecutor Diagnostics (L1 preload + composite Batch IN, no double-counting, valid uuid7_32) ---
        DryRunExecutor.DryRunResult dryRes = mappingJobService.dryRun(s1ParentJobId, null, 20);
        Assertions.assertTrue(dryRes.getErrors().isEmpty(), "DryRun on S1 parent must have 0 errors: " + dryRes.getErrors());
        DryRunExecutor.TargetPreview pPreview = dryRes.getTargets().get("t_parent");
        Assertions.assertNotNull(pPreview);
        Assertions.assertEquals(20, pPreview.getPreviewRows().size());
        for (Map<String, Object> row : pPreview.getPreviewRows()) {
            Assertions.assertTrue(UUID7_32_PATTERN.matcher(String.valueOf(row.get("id"))).matches(),
                    "DryRun preview id must be valid uuid7_32()");
            Assertions.assertTrue(UUID7_36_PATTERN.matcher(String.valueOf(row.get("trace_uuid"))).matches(),
                    "DryRun preview trace_uuid must be valid uuid7()");
        }
        Assertions.assertNotNull(dryRes.getLookupDiagnostics());
        Assertions.assertEquals(2, dryRes.getLookupDiagnostics().size(),
                "DryRun must report BOTH TARGET and SOURCE lookupDiagnostics");
        for (TargetLookupCache.LookupDiagnosticsSnapshot snap : dryRes.getLookupDiagnostics()) {
            Assertions.assertTrue(snap.getTotalRequests() > 0, "Side " + snap.getSide() + " must have lookup requests");
            Assertions.assertTrue(snap.getPreloadHits() <= snap.getTotalRequests(),
                    "No double-counting: preloadHits <= totalRequests for " + snap.getSide());
            Assertions.assertTrue(snap.getOffHeapPreloadHits() <= snap.getPreloadHits(),
                    "No double-counting: offHeapPreloadHits <= preloadHits for " + snap.getSide());
            Assertions.assertTrue(snap.getCacheHits() <= snap.getTotalRequests(),
                    "No double-counting: cacheHits <= totalRequests for " + snap.getSide());
            Assertions.assertEquals(0L, snap.getErrorCount(), "Zero lookup errors for " + snap.getSide());
            // Verify L1 preload or batch IN eliminated point queries
            Assertions.assertEquals(0L, snap.getPointSqlCount(),
                    "DryRun lookup prefetch/preload must yield 0 point queries for " + snap.getSide());
        }

        // --- 6B: RowXRayService traces Scenario 1 parent row (uuid7_32 PK + uuid7 col + target lookup + source lookup) ---
        RowXRayService.TraceRequest xReq = new RowXRayService.TraceRequest();
        xReq.setTargetTable("tgt_parent");
        xReq.setLookupBy("SOURCE_PK");
        xReq.setPkValue("1001");
        RowXRayService.RowXRayResult xRes = rowXRayService.trace(s1ProjectId, xReq);

        Assertions.assertTrue(xRes.isSourceFound(), "RowXRay must find source row 1001");
        Assertions.assertTrue(xRes.isTargetFound(), "RowXRay must find migrated target row 1001 via IdMapStore");
        Assertions.assertEquals("MATCH", xRes.getOverallStatus(),
                "RowXRay must report MATCH (uuid7/uuid7_32 must NOT cause false MISMATCH!). Fields: " + xRes.getFields());
        Assertions.assertEquals(0, xRes.getSummary().getMismatchCount());
        Assertions.assertEquals(0, xRes.getSummary().getEvalErrorCount());
        Assertions.assertTrue(xRes.getIdMapping().isHit(), "RowXRay must resolve string uuid7_32() PK from IdMapStore");

        RowXRayService.FieldTraceItem traceUuidField = findXRayField(xRes.getFields(), "trace_uuid");
        Assertions.assertNotNull(traceUuidField);
        Assertions.assertEquals("DYNAMIC_SEQ", traceUuidField.getStatus(),
                "Non-PK uuid7() column MUST be classified as DYNAMIC_SEQ (not MISMATCH)");
        Assertions.assertEquals("UUID", traceUuidField.getDynamicKind());

        RowXRayService.FieldTraceItem extTagField = findXRayField(xRes.getFields(), "ext_tag");
        Assertions.assertNotNull(extTagField);
        Assertions.assertEquals("MATCH", extTagField.getStatus());
        Assertions.assertEquals("EXT_TAG_1", extTagField.getActualValue());

        RowXRayService.FieldTraceItem regionField = findXRayField(xRes.getFields(), "region_name");
        Assertions.assertNotNull(regionField);
        Assertions.assertEquals("MATCH", regionField.getStatus());

        // --- 6C: BucketFingerprintVerifyService treats uuid7() & uuid7_32() as non-deterministic (0 false alarms!) ---
        String s6SrcUrl = h2FileUrl("s6_bv_src", true);
        String s6TgtUrl = h2FileUrl("s6_bv_tgt", false);
        try (Connection sc = DriverManager.getConnection(s6SrcUrl, "sa", "");
             Statement st = sc.createStatement()) {
            st.execute("CREATE SCHEMA SRC_S6");
            st.execute("CREATE TABLE SRC_S6.OLD_LEDGER ("
                    + "ID BIGINT PRIMARY KEY, TITLE VARCHAR(64), AMOUNT DECIMAL(12,2))");
            try (PreparedStatement ps = sc.prepareStatement("INSERT INTO SRC_S6.OLD_LEDGER VALUES (?, ?, ?)")) {
                for (int i = 1; i <= 80; i++) {
                    ps.setLong(1, 5000L + i);
                    ps.setString(2, "Ledger_" + i);
                    ps.setBigDecimal(3, new BigDecimal(i * 12 + ".34"));
                    ps.addBatch();
                }
                ps.executeBatch();
            }
        }
        try (Connection tc = DriverManager.getConnection(s6TgtUrl, "sa", "");
             Statement st = tc.createStatement()) {
            st.execute("CREATE SCHEMA tgt_s6");
            st.execute("CREATE TABLE tgt_s6.new_ledger ("
                    + "id BIGINT PRIMARY KEY, title VARCHAR(64), amount DECIMAL(12,2), "
                    + "gen_u7 VARCHAR(36), gen_u7_32 VARCHAR(32))");
        }
        MigDatasource s6SrcDs = createDs("E2E_S6_SRC", "SOURCE", s6SrcUrl, "SRC_S6");
        MigDatasource s6TgtDs = createDs("E2E_S6_TGT", "TARGET", s6TgtUrl, "tgt_s6");
        MigProject s6Project = createProject("E2E_PROJ_S6", "E2E Scenario 6 BucketVerify UUIDv7",
                s6SrcDs.getId(), "SRC_S6", s6TgtDs.getId(), "tgt_s6", null);

        MappingJobDsl bvDsl = new MappingJobDsl();
        bvDsl.setJobCode("S6_JOB_BV");
        bvDsl.setJobName("S6 BucketVerify UUIDv7 Non-Deterministic");
        bvDsl.setSource(singleSource("t0", "SRC_S6", "OLD_LEDGER", "ID"));
        MappingJobDsl.TargetTableSpec bvTgt = targetSpec("t_ledger", "tgt_s6", "new_ledger", "KEEP_SOURCE", "id");
        bvTgt.setFieldMappings(Arrays.asList(
                fmDirect("id", "t0.ID"),
                fmDirect("title", "t0.TITLE"),
                fmDirect("amount", "t0.AMOUNT"),
                fmExpr("gen_u7", "uuid7()"),
                fmExpr("gen_u7_32", "uuid7_32()")
        ));
        bvDsl.setTargets(Collections.singletonList(bvTgt));
        saveAndStrictValidateJob(s6Project.getId(), bvDsl, "SINGLE");

        MigExecBatch bvBatch = batchOrchestrator.startBatch(s6Project.getId(), null, false);
        Assertions.assertEquals("SUCCESS", bvBatch.getStatus());

        BucketFingerprintVerifyService.BucketVerifyReq bvReq = new BucketFingerprintVerifyService.BucketVerifyReq();
        bvReq.setBucketCount(8);
        BucketFingerprintVerifyService.BucketVerifyBatchResult bvRes =
                bucketVerifyService.runBucketVerify(bvBatch.getId(), bvReq);
        Assertions.assertTrue(bvRes.isAllPassed(),
                "BucketFingerprintVerifyService must PASS 100% with uuid7()/uuid7_32() columns (no false alarms)");
        Assertions.assertEquals(1, bvRes.getVerifiedTableCount());
        Assertions.assertEquals(0, bvRes.getMismatchBucketCount());

        // Also verify Merkle leaf bisect reports 0 diff rows (uuid7/uuid7_32 skipped as non-deterministic)
        BucketFingerprintVerifyService.BisectReq bisectReq = new BucketFingerprintVerifyService.BisectReq();
        bisectReq.setJobCode("S6_JOB_BV");
        bisectReq.setTargetTable("new_ledger");
        bisectReq.setMinPk("5001");
        bisectReq.setMaxPk("5080");
        bisectReq.setPkIsNumeric(Boolean.TRUE);
        BucketFingerprintVerifyService.BisectResult bisectRes =
                bucketVerifyService.bisectBucket(bvBatch.getId(), bisectReq);
        Assertions.assertEquals(0, bisectRes.getTotalDiffRows(),
                "Merkle bisect must treat uuid7()/uuid7_32() as non-deterministic with 0 false diffs");

        // --- 6D: EngineTuningService Round-Trip, Hardware Telemetry, Bounds Clamping & Clean Reset ---
        try {
            EngineTuningService.EngineTuningView initialView = engineTuningService.getTuningView();
            Assertions.assertTrue(initialView.getDetectedCpuCores() >= 1, "detectedCpuCores must be >= 1");
            Assertions.assertTrue(initialView.getDetectedJvmMaxHeapMb() > 0, "detectedJvmMaxHeapMb must be > 0");
            Assertions.assertNotNull(initialView.getDetectedOsName());
            Assertions.assertFalse(initialView.getDetectedOsName().trim().isEmpty(), "detectedOsName must be non-empty");
            Assertions.assertNotNull(initialView.getRecommended8c32gJvmArgs());
            Assertions.assertTrue(initialView.getRecommended8c32gJvmArgs().contains("-Xmx16g"));
            Assertions.assertNotNull(initialView.getRecommendedWindowsJvmArgs());
            Assertions.assertTrue(initialView.getRecommendedWindowsJvmArgs().contains("-Xmx4g"));

            EngineTuningService.EngineTuningPreset optimalPreset = findPreset(initialView, "PRODUCTION_OPTIMAL");
            EngineTuningService.EngineTuningPreset turboPreset = findPreset(initialView, "DEDICATED_8C32G_TURBO");
            Assertions.assertNotNull(optimalPreset, "PRODUCTION_OPTIMAL preset must exist");
            Assertions.assertNotNull(turboPreset, "DEDICATED_8C32G_TURBO preset must exist");

            // Switch PRODUCTION_OPTIMAL -> DEDICATED_8C32G_TURBO
            engineTuningService.updateTuning(optimalPreset.getConfig());
            engineTuningService.updateTuning(turboPreset.getConfig());
            Assertions.assertEquals(32, properties.getMaxConcurrentShards());
            Assertions.assertEquals(96, properties.getMaxPoolSize());
            Assertions.assertEquals(500_000, properties.getLookupSmallTablePreloadThreshold());
            Assertions.assertEquals(5_000_000, properties.getLookupOffHeapPreloadThreshold());
            Assertions.assertEquals(1_000_000, properties.getLookupCacheMaxEntries());

            // Mutate in-memory properties, then reload from disk to prove UTF-8 JSON persistence round-trip
            properties.setMaxConcurrentShards(4);
            properties.setLookupSmallTablePreloadThreshold(1234);
            engineTuningService.loadPersistedTuning();
            Assertions.assertEquals(32, properties.getMaxConcurrentShards());
            Assertions.assertEquals(500_000, properties.getLookupSmallTablePreloadThreshold());
            Assertions.assertEquals(5_000_000, properties.getLookupOffHeapPreloadThreshold());

            // Out-of-range values rejected by updateTuning validation
            EngineTuningService.EngineTuningConfig badCfg = objectMapper.readValue(
                    objectMapper.writeValueAsString(turboPreset.getConfig()),
                    EngineTuningService.EngineTuningConfig.class);
            badCfg.setMaxConcurrentShards(999);
            BizException ex = Assertions.assertThrows(BizException.class,
                    () -> engineTuningService.updateTuning(badCfg));
            Assertions.assertEquals(ErrorCode.INVALID_PARAM, ex.getCode());

            // Out-of-range values persisted on disk get safely clamped on loadPersistedTuning()
            Path tuningFile = workDirManager.getWorkDir().resolve("engine-tuning.json");
            String outOfRangeJson = "{"
                    + "\"maxConcurrentJobs\":99,"
                    + "\"maxConcurrentShards\":999,"
                    + "\"maxPoolSize\":500,"
                    + "\"lookupSmallTablePreloadThreshold\":99999999,"
                    + "\"lookupOffHeapPreloadThreshold\":99999999,"
                    + "\"lookupCacheMaxEntries\":99999999,"
                    + "\"lookupBatchSize\":9999,"
                    + "\"lookupCompositeBatchSize\":1,"
                    + "\"lookupPreloadMaxTimeMs\":99999999"
                    + "}";
            Files.write(tuningFile, outOfRangeJson.getBytes(StandardCharsets.UTF_8));
            engineTuningService.loadPersistedTuning();
            Assertions.assertEquals(16, properties.getMaxConcurrentJobs());
            Assertions.assertEquals(64, properties.getMaxConcurrentShards());
            Assertions.assertEquals(128, properties.getMaxPoolSize());
            Assertions.assertEquals(1_000_000, properties.getLookupSmallTablePreloadThreshold());
            Assertions.assertEquals(10_000_000, properties.getLookupOffHeapPreloadThreshold());
            Assertions.assertEquals(5_000_000, properties.getLookupCacheMaxEntries());
            Assertions.assertEquals(500, properties.getLookupBatchSize());
            Assertions.assertEquals(20, properties.getLookupCompositeBatchSize());
            Assertions.assertEquals(180_000L, properties.getLookupPreloadMaxTimeMs());

            // Revert cleanly
            engineTuningService.resetDefaults();
            Assertions.assertFalse(Files.exists(tuningFile), "resetDefaults must remove engine-tuning.json");
            Assertions.assertEquals(optimalPreset.getConfig().getMaxConcurrentShards(), properties.getMaxConcurrentShards());
            Assertions.assertEquals(optimalPreset.getConfig().getMaxPoolSize(), properties.getMaxPoolSize());
            Assertions.assertEquals(optimalPreset.getConfig().getLookupSmallTablePreloadThreshold(),
                    properties.getLookupSmallTablePreloadThreshold());
        } finally {
            engineTuningService.resetDefaults();
        }
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    private static String h2FileUrl(String dbName, boolean oracleMode) {
        Path p = tempWorkDir.resolve("e2e_dbs").resolve(dbName).toAbsolutePath();
        String base = "jdbc:h2:file:" + p.toString().replace("\\", "/");
        return oracleMode
                ? (base + ";MODE=Oracle;DATABASE_TO_UPPER=TRUE;AUTO_SERVER=FALSE")
                : (base + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;AUTO_SERVER=FALSE");
    }

    private MigDatasource createDs(String name, String role, String url, String schema) {
        DatasourceService.DatasourceUpsertReq req = new DatasourceService.DatasourceUpsertReq();
        req.setName(name);
        req.setRole(role);
        req.setDbType("H2");
        req.setHost("localhost");
        req.setPort(0);
        req.setDatabaseName(schema);
        req.setDefaultSchema(schema);
        req.setJdbcUrl(url);
        req.setDriverClass("org.h2.Driver");
        req.setUsername("sa");
        req.setPassword("");
        return datasourceService.create(req);
    }

    private MigProject createProject(String code, String name, Long srcDsId, String srcSchema,
                                     Long tgtDsId, String tgtSchema, String globalConfigJson) {
        MigProject p = new MigProject();
        p.setProjectCode(code);
        p.setName(name);
        p.setSourceDsId(srcDsId);
        p.setSourceSchema(srcSchema);
        p.setTargetDsId(tgtDsId);
        p.setTargetSchema(tgtSchema);
        p.setGlobalConfigJson(globalConfigJson);
        p.setStatus("READY");
        return projectService.create(p);
    }

    private void ensureDict(String dictCode, String[][] pairs) {
        DictService.DictGroupVo vo = new DictService.DictGroupVo();
        vo.setDictCode(dictCode);
        vo.setDictName("E2E_" + dictCode);
        List<MigDictItem> items = new ArrayList<MigDictItem>();
        for (String[] pair : pairs) {
            MigDictItem it = new MigDictItem();
            it.setSourceVal(pair[0]);
            it.setTargetVal(pair[1]);
            it.setRemark(pair[0] + "->" + pair[1]);
            items.add(it);
        }
        vo.setItems(items);
        dictService.saveGroup(vo);
    }

    private MigMappingJob saveAndStrictValidateJob(Long projectId, MappingJobDsl dsl, String mappingType) throws Exception {
        String dslJson = objectMapper.writeValueAsString(dsl);
        // Exercise strict DSL validation explicitly first
        mappingJobService.validateDsl(dslJson, true, projectId);

        MigMappingJob job = new MigMappingJob();
        job.setProjectId(projectId);
        job.setJobCode(dsl.getJobCode());
        job.setJobName(dsl.getJobName());
        job.setMappingType(mappingType);
        job.setEnabled(1);
        job.setDslJson(dslJson);
        job.setDependsOnJson(objectMapper.writeValueAsString(
                dsl.getDependsOn() != null ? dsl.getDependsOn() : Collections.emptyList()));
        MigMappingJob created = mappingJobService.save(job, "E2E create");

        // Save again with ID set (triggers strict validation inside save())
        created.setDslJson(dslJson);
        return mappingJobService.save(created, "E2E strict save");
    }

    private static MappingJobDsl buildScenario2Dsl(String jobCode, String splitStrategy,
                                                   String whereClause, String targetTable) {
        MappingJobDsl dsl = new MappingJobDsl();
        dsl.setJobCode(jobCode);
        dsl.setJobName(jobCode);

        MappingJobDsl.SourceSpec src = new MappingJobDsl.SourceSpec();
        src.setMode("JOIN");
        MappingJobDsl.TableRef base = new MappingJobDsl.TableRef();
        base.setAlias("t0");
        base.setSchema("SRC_S2");
        base.setTable("BASE_ORDER");
        base.setPkColumns(Collections.singletonList("ID"));
        src.setBaseTable(base);

        MappingJobDsl.JoinSpec join = new MappingJobDsl.JoinSpec();
        join.setType("INNER_JOIN");
        join.setAlias("j1");
        join.setSchema("SRC_S2");
        join.setTable("JOIN_PROFILE");
        join.setOn("t0.PROFILE_ID = j1.ID");
        src.setJoins(Collections.singletonList(join));
        src.setWhereClause(whereClause);
        src.getSplitConfig().setStrategy(splitStrategy);
        src.getSplitConfig().setSplitColumn("ID");
        src.getSplitConfig().setShardCount(4);
        dsl.setSource(src);
        dsl.getRuntimePolicy().setParallelShards(4);

        dsl.setContextVars(Collections.singletonList(
                ctxVar("_src_extra", "sourceRow(\"SELECT NAME, STATUS FROM SRC_S2.LKP_EXTRA WHERE ID = ? AND STATUS = 'ACTIVE'\", t0.EXTRA_ID)")
        ));

        MappingJobDsl.TargetTableSpec tgt = targetSpec("t_" + targetTable, "tgt_s2", targetTable, "KEEP_SOURCE", "id");
        tgt.setFieldMappings(Arrays.asList(
                fmDirect("id", "t0.ID"),
                fmDirect("base_name", "t0.NAME"),
                fmDirect("profile_name", "j1.NAME"),
                fmExpr("extra_name", "coalesce($ctx._src_extra != nil ? $ctx._src_extra.NAME : nil, 'NO_EXTRA')")
        ));
        dsl.setTargets(Collections.singletonList(tgt));
        return dsl;
    }

    private static MappingJobDsl.SourceSpec singleSource(String alias, String schema, String table, String pkCol) {
        MappingJobDsl.SourceSpec src = new MappingJobDsl.SourceSpec();
        src.setMode("SINGLE");
        MappingJobDsl.TableRef base = new MappingJobDsl.TableRef();
        base.setAlias(alias);
        base.setSchema(schema);
        base.setTable(table);
        base.setPkColumns(Collections.singletonList(pkCol));
        src.setBaseTable(base);
        return src;
    }

    private static MappingJobDsl.ContextVarSpec ctxVar(String name, String expr) {
        MappingJobDsl.ContextVarSpec cv = new MappingJobDsl.ContextVarSpec();
        cv.setName(name);
        cv.setExpr(expr);
        return cv;
    }

    private static MappingJobDsl.IdMappingOutputSpec idMapOut(String domain, String oldExpr, String newExpr) {
        MappingJobDsl.IdMappingOutputSpec spec = new MappingJobDsl.IdMappingOutputSpec();
        spec.setEnabled(true);
        spec.setDomain(domain);
        spec.setOldKeyExpr(oldExpr);
        spec.setNewKeyExpr(newExpr);
        return spec;
    }

    private static MappingJobDsl.TargetTableSpec targetSpec(String targetId, String schema, String table,
                                                            String pkMode, String pkCol) {
        MappingJobDsl.TargetTableSpec ts = new MappingJobDsl.TargetTableSpec();
        ts.setTargetId(targetId);
        ts.setSchema(schema);
        ts.setTable(table);
        ts.getPkStrategy().setMode(pkMode);
        ts.getPkStrategy().setPkColumn(pkCol);
        ts.getWriteStrategy().setPreCleanMode("TRUNCATE");
        return ts;
    }

    private static MappingJobDsl.FieldMappingSpec fmDirect(String targetCol, String sourceCol) {
        MappingJobDsl.FieldMappingSpec fm = new MappingJobDsl.FieldMappingSpec();
        fm.setTargetCol(targetCol);
        fm.setMode("DIRECT");
        fm.setSourceCol(sourceCol);
        return fm;
    }

    private static MappingJobDsl.FieldMappingSpec fmExpr(String targetCol, String expr) {
        MappingJobDsl.FieldMappingSpec fm = new MappingJobDsl.FieldMappingSpec();
        fm.setTargetCol(targetCol);
        fm.setMode("EXPR");
        fm.setExpr(expr);
        return fm;
    }

    private static MappingJobDsl.FieldMappingSpec fmDict(String targetCol, String sourceCol,
                                                         String dictCode, String defaultVal) {
        MappingJobDsl.FieldMappingSpec fm = new MappingJobDsl.FieldMappingSpec();
        fm.setTargetCol(targetCol);
        fm.setMode("DICT");
        fm.setSourceCol(sourceCol);
        fm.setDictCode(dictCode);
        fm.setDefaultVal(defaultVal);
        return fm;
    }

    private static MappingJobDsl.FieldMappingSpec fmConst(String targetCol, String constVal) {
        MappingJobDsl.FieldMappingSpec fm = new MappingJobDsl.FieldMappingSpec();
        fm.setTargetCol(targetCol);
        fm.setMode("CONST");
        fm.setConstVal(constVal);
        return fm;
    }

    private static void assertStrictlyIncreasing(List<String> values, String label) {
        Assertions.assertTrue(values.size() >= 2, label + " must have >= 2 entries");
        for (int i = 1; i < values.size(); i++) {
            Assertions.assertTrue(values.get(i).compareTo(values.get(i - 1)) > 0,
                    label + " must be strictly monotonic increasing at index " + i
                            + ": prev=" + values.get(i - 1) + ", cur=" + values.get(i));
        }
    }

    private static RowXRayService.FieldTraceItem findXRayField(
            List<RowXRayService.FieldTraceItem> fields, String col) {
        if (fields == null) return null;
        for (RowXRayService.FieldTraceItem f : fields) {
            if (f != null && col.equalsIgnoreCase(f.getTargetCol())) {
                return f;
            }
        }
        return null;
    }

    private static EngineTuningService.EngineTuningPreset findPreset(
            EngineTuningService.EngineTuningView view, String code) {
        if (view == null || view.getPresets() == null) return null;
        for (EngineTuningService.EngineTuningPreset p : view.getPresets()) {
            if (p != null && code.equals(p.getCode())) {
                return p;
            }
        }
        return null;
    }
}
