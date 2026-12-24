package com.company.migrator.engine;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.company.migrator.common.BizException;
import com.company.migrator.common.Result;
import com.company.migrator.controller.MappingJobController;
import com.company.migrator.datasource.DynamicDataSourceManager;
import com.company.migrator.dto.MappingJobSummaryDto;
import com.company.migrator.dto.dsl.MappingJobDsl;
import com.company.migrator.entity.MigAuditLog;
import com.company.migrator.entity.MigDatasource;
import com.company.migrator.entity.MigExecBatch;
import com.company.migrator.entity.MigExecJobRun;
import com.company.migrator.entity.MigExecShard;
import com.company.migrator.entity.MigMappingJob;
import com.company.migrator.entity.MigProject;
import com.company.migrator.mapper.MigAuditLogMapper;
import com.company.migrator.mapper.MigExecBatchMapper;
import com.company.migrator.mapper.MigExecJobRunMapper;
import com.company.migrator.mapper.MigExecShardMapper;
import com.company.migrator.mcp.McpSemanticAnalyzer;
import com.company.migrator.service.DatasourceService;
import com.company.migrator.service.MappingJobService;
import com.company.migrator.service.ProjectService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Commit 33e87609 深度功能与边界测试套件：
 * 覆盖 Pre-SQL / Post-SQL 双阶段执行顺序、多目标表独立清洗、Dry-Run 与增量空跑护栏、
 * 断点续跑安全护栏、FAIL_JOB vs WARN_CONTINUE 与事务回滚、多分片并发仅执行一次、
 * 危险 SQL 拦截与告警、Controller 预检/试跑与审计日志落库、老 DSL 零回归，以及已识别缺陷的精准复现用例。
 */
@SpringBootTest
public class PreSqlGuardrailComprehensiveTest {

    private static final AtomicInteger ENV_SEQ = new AtomicInteger(1);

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
    private MappingJobController mappingJobController;

    @Autowired
    private PostSqlExecutor postSqlExecutor;

    @Autowired
    private McpSemanticAnalyzer mcpSemanticAnalyzer;

    @Autowired
    private DynamicDataSourceManager dsManager;

    @Autowired
    private MigExecJobRunMapper jobRunMapper;

    @Autowired
    private MigExecShardMapper shardMapper;

    @Autowired
    private MigExecBatchMapper batchMapper;

    @Autowired
    private MigAuditLogMapper auditLogMapper;

    @Autowired
    private ObjectMapper objectMapper;

    // ======================== Helpers ========================

    private static final class TestEnv {
        final String srcUrl;
        final String tgtUrl;
        final MigDatasource srcDs;
        final MigDatasource tgtDs;
        final MigProject project;

        TestEnv(String srcUrl, String tgtUrl, MigDatasource srcDs, MigDatasource tgtDs, MigProject project) {
            this.srcUrl = srcUrl;
            this.tgtUrl = tgtUrl;
            this.srcDs = srcDs;
            this.tgtDs = tgtDs;
            this.project = project;
        }
    }

    private TestEnv createIsolatedEnv(String tag) {
        int id = ENV_SEQ.getAndIncrement();
        String suffix = tag + "_" + id + "_" + System.nanoTime();
        String srcUrl = "jdbc:h2:mem:presql_src_" + suffix + ";DB_CLOSE_DELAY=-1;DATABASE_TO_UPPER=TRUE";
        String tgtUrl = "jdbc:h2:mem:presql_tgt_" + suffix + ";DB_CLOSE_DELAY=-1;DATABASE_TO_UPPER=TRUE";

        DatasourceService.DatasourceUpsertReq srcReq = new DatasourceService.DatasourceUpsertReq();
        srcReq.setName("SRC_" + suffix);
        srcReq.setRole("SOURCE");
        srcReq.setDbType("H2");
        srcReq.setJdbcUrl(srcUrl);
        srcReq.setUsername("sa");
        srcReq.setPassword("");
        srcReq.setDefaultSchema("PUBLIC");
        MigDatasource srcDs = datasourceService.create(srcReq);

        DatasourceService.DatasourceUpsertReq tgtReq = new DatasourceService.DatasourceUpsertReq();
        tgtReq.setName("TGT_" + suffix);
        tgtReq.setRole("TARGET");
        tgtReq.setDbType("H2");
        tgtReq.setJdbcUrl(tgtUrl);
        tgtReq.setUsername("sa");
        tgtReq.setPassword("");
        tgtReq.setDefaultSchema("PUBLIC");
        MigDatasource tgtDs = datasourceService.create(tgtReq);

        MigProject proj = new MigProject();
        proj.setProjectCode("PRJ_" + tag + "_" + id);
        proj.setName("PreSQL测试项目_" + tag + "_" + id);
        proj.setSourceDsId(srcDs.getId());
        proj.setSourceSchema("PUBLIC");
        proj.setTargetDsId(tgtDs.getId());
        proj.setTargetSchema("PUBLIC");
        proj = projectService.create(proj);

        return new TestEnv(srcUrl, tgtUrl, srcDs, tgtDs, proj);
    }

    private void execSql(String jdbcUrl, String... statements) throws Exception {
        try (Connection c = DriverManager.getConnection(jdbcUrl, "sa", "");
             Statement st = c.createStatement()) {
            for (String s : statements) {
                st.execute(s);
            }
        }
    }

    private long queryLong(String jdbcUrl, String sql) throws Exception {
        try (Connection c = DriverManager.getConnection(jdbcUrl, "sa", "");
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            Assertions.assertTrue(rs.next(), "Expected row for query: " + sql);
            return rs.getLong(1);
        }
    }

    private List<String> queryStringList(String jdbcUrl, String sql) throws Exception {
        List<String> out = new ArrayList<String>();
        try (Connection c = DriverManager.getConnection(jdbcUrl, "sa", "");
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                out.add(rs.getString(1));
            }
        }
        return out;
    }

    private MappingJobDsl buildSimpleDsl(String jobCode, String srcTable, String tgtTable,
                                         List<MappingJobDsl.PostSqlSpec> cleanSqls) {
        MappingJobDsl dsl = new MappingJobDsl();
        dsl.setJobCode(jobCode);
        dsl.setJobName(jobCode);

        MappingJobDsl.SourceSpec src = new MappingJobDsl.SourceSpec();
        src.setMode("SINGLE");
        MappingJobDsl.TableRef base = new MappingJobDsl.TableRef();
        base.setAlias("t0");
        base.setSchema("PUBLIC");
        base.setTable(srcTable);
        base.setPkColumns(Collections.singletonList("ID"));
        src.setBaseTable(base);
        dsl.setSource(src);

        MappingJobDsl.TargetTableSpec tgt = new MappingJobDsl.TargetTableSpec();
        tgt.setTargetId("tgt_" + tgtTable.toLowerCase());
        tgt.setSchema("PUBLIC");
        tgt.setTable(tgtTable);
        tgt.getPkStrategy().setMode("KEEP_SOURCE");
        tgt.getPkStrategy().setPkColumn("ID");
        tgt.getWriteStrategy().setWriteMode("JDBC_BATCH");
        tgt.getWriteStrategy().setPreCleanMode("NONE");
        tgt.setFieldMappings(Arrays.asList(
                directField("ID", "t0.ID"),
                directField("NAME", "t0.NAME"),
                directField("STATUS", "t0.STATUS")
        ));
        if (cleanSqls != null) {
            tgt.setPostSqls(new ArrayList<MappingJobDsl.PostSqlSpec>(cleanSqls));
        }
        dsl.setTargets(new ArrayList<MappingJobDsl.TargetTableSpec>(Collections.singletonList(tgt)));
        return dsl;
    }

    private MappingJobDsl.FieldMappingSpec directField(String targetCol, String sourceCol) {
        MappingJobDsl.FieldMappingSpec fm = new MappingJobDsl.FieldMappingSpec();
        fm.setTargetCol(targetCol);
        fm.setMode("DIRECT");
        fm.setSourceCol(sourceCol);
        return fm;
    }

    private MappingJobDsl.PostSqlSpec sqlStep(String id, String name, String phase, String sql,
                                              String onError, boolean runWhenZeroRows, boolean enabled) {
        MappingJobDsl.PostSqlSpec ps = new MappingJobDsl.PostSqlSpec();
        ps.setId(id);
        ps.setName(name);
        ps.setPhase(phase);
        ps.setSql(sql);
        ps.setOnError(onError);
        ps.setRunWhenZeroRows(runWhenZeroRows);
        ps.setEnabled(enabled);
        ps.setTimeoutSec(60);
        return ps;
    }

    private MigMappingJob saveJob(MigProject proj, MappingJobDsl dsl, String mappingType) throws Exception {
        MigMappingJob req = new MigMappingJob();
        req.setProjectId(proj.getId());
        req.setJobCode(dsl.getJobCode());
        req.setJobName(dsl.getJobName());
        req.setMappingType(mappingType != null ? mappingType : "1_TO_1");
        req.setEnabled(1);
        req.setDslJson(objectMapper.writeValueAsString(dsl));
        return mappingJobService.save(req, "init test job");
    }

    private MigExecJobRun getSoleJobRun(Long batchId) {
        List<MigExecJobRun> runs = jobRunMapper.selectList(
                new LambdaQueryWrapper<MigExecJobRun>().eq(MigExecJobRun::getBatchId, batchId));
        Assertions.assertEquals(1, runs.size());
        return runs.get(0);
    }

    private List<PostSqlExecutor.PostSqlExecItem> parseReport(MigExecJobRun jr) throws Exception {
        if (jr.getPostSqlReportJson() == null || jr.getPostSqlReportJson().trim().isEmpty()) {
            return Collections.emptyList();
        }
        PostSqlExecutor.PostSqlExecItem[] arr = objectMapper.readValue(
                jr.getPostSqlReportJson(), PostSqlExecutor.PostSqlExecItem[].class);
        return new ArrayList<PostSqlExecutor.PostSqlExecItem>(Arrays.asList(arr));
    }

    private List<MigAuditLog> waitForAuditLogs(Long projectId, String action, int minCount) throws Exception {
        long deadline = System.currentTimeMillis() + 5000L;
        while (System.currentTimeMillis() < deadline) {
            List<MigAuditLog> rows = auditLogMapper.selectList(
                    new LambdaQueryWrapper<MigAuditLog>()
                            .eq(MigAuditLog::getProjectId, projectId)
                            .eq(MigAuditLog::getAction, action)
                            .orderByAsc(MigAuditLog::getId));
            if (rows.size() >= minCount) {
                return rows;
            }
            Thread.sleep(50L);
        }
        return auditLogMapper.selectList(
                new LambdaQueryWrapper<MigAuditLog>()
                        .eq(MigAuditLog::getProjectId, projectId)
                        .eq(MigAuditLog::getAction, action)
                        .orderByAsc(MigAuditLog::getId));
    }

    // ======================== 1. Dual-Phase Ordering + TRUNCATE + Sequence Cursor ========================

    @Test
    void test01_preSqlBeforeWriteAndPostSqlAfterWriteWithTruncateAndSeqCursor() throws Exception {
        TestEnv env = createIsolatedEnv("order");
        execSql(env.srcUrl,
                "CREATE TABLE SRC_ORD (ID BIGINT PRIMARY KEY, NAME VARCHAR(64), STATUS VARCHAR(16))",
                "INSERT INTO SRC_ORD VALUES (1, '  Alice  ', 'NEW'), (2, '  Bob  ', 'NEW')");
        execSql(env.tgtUrl,
                "CREATE TABLE TGT_ORD (ID BIGINT PRIMARY KEY, NAME VARCHAR(64), STATUS VARCHAR(16))",
                "INSERT INTO TGT_ORD VALUES (999, 'OLD_WILL_BE_TRUNCATED', 'OLD')",
                "CREATE TABLE PHASE_TRACE (SEQ_ID BIGINT AUTO_INCREMENT PRIMARY KEY, TAG VARCHAR(64), ROW_CNT INT)");

        // 1. TRUNCATE empties TGT_ORD (removes 999)
        // 2. Pre-SQL #1 verifies TGT_ORD is empty (0 rows) and inserts a seed row ID=500 into TGT_ORD
        // 3. ALLOC_AUTO_INC inspects MAX(ID)=500 AFTER Pre-SQL -> allocates IDs 501, 502!
        // 4. Post-SQL trims migrated rows and logs final count (3 rows: seed 500 + migrated 501, 502)
        MappingJobDsl dsl = buildSimpleDsl("JOB_ORDER", "SRC_ORD", "TGT_ORD", Arrays.asList(
                sqlStep("pre-1", "记录截断后行数", "PRE",
                        "INSERT INTO PHASE_TRACE(TAG, ROW_CNT) SELECT 'PRE_1', COUNT(*) FROM ${targetSchema}.${targetTable}",
                        "FAIL_JOB", false, true),
                sqlStep("pre-2", "插入迁前种子行", "PRE",
                        "INSERT INTO ${targetTable} (ID, NAME, STATUS) VALUES (500, 'SEED', 'SEED')",
                        "FAIL_JOB", false, true),
                sqlStep("post-1", "迁后去空格清洗", "POST",
                        "UPDATE ${targetTable} SET NAME = TRIM(NAME), STATUS = 'CLEANED' WHERE STATUS = 'NEW'",
                        "FAIL_JOB", false, true),
                sqlStep("post-2", "记录迁后行数", "POST",
                        "INSERT INTO PHASE_TRACE(TAG, ROW_CNT) SELECT 'POST_2', COUNT(*) FROM ${targetTable}",
                        "FAIL_JOB", false, true)
        ));
        MappingJobDsl.TargetTableSpec tgt = dsl.getTargets().get(0);
        tgt.getWriteStrategy().setPreCleanMode("TRUNCATE");
        tgt.getPkStrategy().setMode("ALLOC_AUTO_INC");
        tgt.getPkStrategy().setPkColumn("ID");
        // For ALLOC_AUTO_INC, map ID via EXPR seqNext('TGT_ORD')
        tgt.getFieldMappings().get(0).setMode("EXPR");
        tgt.getFieldMappings().get(0).setSourceCol(null);
        tgt.getFieldMappings().get(0).setExpr("seqNext('TGT_ORD')");

        MigMappingJob job = saveJob(env.project, dsl, "1_TO_1");
        MigExecBatch batch = batchOrchestrator.startBatch(env.project.getId(), Collections.singletonList(job.getId()), false);

        Assertions.assertEquals("SUCCESS", batch.getStatus());
        MigExecJobRun jr = getSoleJobRun(batch.getId());
        Assertions.assertEquals("SUCCESS", jr.getPostSqlStatus());

        // Verify strict chronological execution: TRUNCATE -> PRE_1(0 rows) -> PRE_2(seed 500) -> WRITE(501,502) -> POST_1 -> POST_2(3 rows)
        List<String> trace = queryStringList(env.tgtUrl,
                "SELECT TAG || ':' || ROW_CNT FROM PHASE_TRACE ORDER BY SEQ_ID");
        Assertions.assertEquals(Arrays.asList("PRE_1:0", "POST_2:3"), trace);

        // Verify ALLOC_AUTO_INC picked up MAX(ID)=500 inserted by Pre-SQL!
        Assertions.assertEquals(3L, queryLong(env.tgtUrl, "SELECT COUNT(*) FROM TGT_ORD"));
        Assertions.assertEquals(502L, queryLong(env.tgtUrl, "SELECT MAX(ID) FROM TGT_ORD"));
        Assertions.assertEquals(2L, queryLong(env.tgtUrl,
                "SELECT COUNT(*) FROM TGT_ORD WHERE STATUS = 'CLEANED' AND NAME IN ('Alice', 'Bob')"));

        // Verify combined PRE + POST report items
        List<PostSqlExecutor.PostSqlExecItem> report = parseReport(jr);
        Assertions.assertEquals(4, report.size());
        Assertions.assertEquals("PRE", report.get(0).getPhase());
        Assertions.assertEquals("PRE", report.get(1).getPhase());
        Assertions.assertEquals("POST", report.get(2).getPhase());
        Assertions.assertEquals("POST", report.get(3).getPhase());
        Assertions.assertEquals(2L, report.get(2).getAffectedRows());
    }

    // ======================== 2. Multi-Target Independent Clean SQL (1:N) ========================

    @Test
    void test02_multiTargetIndependentPreAndPostCleanWithPerTargetZeroRowGuard() throws Exception {
        TestEnv env = createIsolatedEnv("multi_tgt");
        execSql(env.srcUrl,
                "CREATE TABLE SRC_M (ID BIGINT PRIMARY KEY, NAME VARCHAR(64), STATUS VARCHAR(16))",
                "INSERT INTO SRC_M VALUES (1, 'A', 'ACTIVE'), (2, 'B', 'ACTIVE')");
        execSql(env.tgtUrl,
                "CREATE TABLE TGT_MAIN (ID BIGINT PRIMARY KEY, NAME VARCHAR(64), STATUS VARCHAR(64))",
                "CREATE TABLE TGT_ZERO (ID BIGINT PRIMARY KEY, NAME VARCHAR(64), STATUS VARCHAR(64))",
                "INSERT INTO TGT_MAIN VALUES (90, 'STALE_MAIN', 'STALE')",
                "INSERT INTO TGT_ZERO VALUES (91, 'STALE_ZERO', 'STALE')",
                "CREATE TABLE CLEAN_LOG (SEQ_ID BIGINT AUTO_INCREMENT PRIMARY KEY, MSG VARCHAR(128))");

        MappingJobDsl dsl = buildSimpleDsl("JOB_MULTI", "SRC_M", "TGT_MAIN", Arrays.asList(
                sqlStep("m-pre", "清理主表历史", "PRE",
                        "DELETE FROM ${targetTable} WHERE STATUS = 'STALE'", "FAIL_JOB", false, true),
                sqlStep("m-post", "主表打标", "POST",
                        "UPDATE ${targetTable} SET STATUS = '${batchNo}' WHERE STATUS = 'ACTIVE'", "FAIL_JOB", false, true)
        ));

        MappingJobDsl.TargetTableSpec zeroTgt = new MappingJobDsl.TargetTableSpec();
        zeroTgt.setTargetId("tgt_zero");
        zeroTgt.setSchema("PUBLIC");
        zeroTgt.setTable("TGT_ZERO");
        zeroTgt.setRouteCondition("false"); // Intentionally routes 0 rows to TGT_ZERO
        zeroTgt.getPkStrategy().setMode("KEEP_SOURCE");
        zeroTgt.getPkStrategy().setPkColumn("ID");
        zeroTgt.getWriteStrategy().setWriteMode("JDBC_BATCH");
        zeroTgt.setFieldMappings(Arrays.asList(
                directField("ID", "t0.ID"),
                directField("NAME", "t0.NAME"),
                directField("STATUS", "t0.STATUS")
        ));
        zeroTgt.setPostSqls(Arrays.asList(
                sqlStep("z-pre", "清理从表历史", "PRE",
                        "DELETE FROM ${targetTable} WHERE STATUS = 'STALE'", "FAIL_JOB", false, true),
                sqlStep("z-post-skip", "从表默认0行跳过", "POST",
                        "INSERT INTO CLEAN_LOG(MSG) VALUES ('SHOULD_NOT_RUN_${targetTable}')", "FAIL_JOB", false, true),
                sqlStep("z-post-force", "从表强制0行执行", "POST",
                        "INSERT INTO CLEAN_LOG(MSG) VALUES ('FORCED_${targetTable}')", "FAIL_JOB", true, true)
        ));
        dsl.getTargets().add(zeroTgt);

        MigMappingJob job = saveJob(env.project, dsl, "1_TO_N");
        MigExecBatch batch = batchOrchestrator.startBatch(env.project.getId(), Collections.singletonList(job.getId()), false);

        Assertions.assertEquals("SUCCESS", batch.getStatus());
        // Both targets had their stale rows deleted by their independent Pre-SQLs
        Assertions.assertEquals(2L, queryLong(env.tgtUrl, "SELECT COUNT(*) FROM TGT_MAIN"));
        Assertions.assertEquals(0L, queryLong(env.tgtUrl, "SELECT COUNT(*) FROM TGT_MAIN WHERE STATUS = 'STALE'"));
        Assertions.assertEquals(2L, queryLong(env.tgtUrl,
                "SELECT COUNT(*) FROM TGT_MAIN WHERE STATUS = '" + batch.getBatchNo() + "'"));
        Assertions.assertEquals(0L, queryLong(env.tgtUrl, "SELECT COUNT(*) FROM TGT_ZERO"));

        // TGT_ZERO Post-SQL #1 skipped because TGT_ZERO received 0 rows, while #2 forced
        List<String> logs = queryStringList(env.tgtUrl, "SELECT MSG FROM CLEAN_LOG ORDER BY SEQ_ID");
        Assertions.assertEquals(Collections.singletonList("FORCED_TGT_ZERO"), logs);

        MigExecJobRun jr = getSoleJobRun(batch.getId());
        List<PostSqlExecutor.PostSqlExecItem> report = parseReport(jr);
        Assertions.assertEquals(5, report.size());
        Assertions.assertEquals("PRE", report.get(0).getPhase());
        Assertions.assertEquals("TGT_MAIN", report.get(0).getTargetTable());
        Assertions.assertEquals("PRE", report.get(1).getPhase());
        Assertions.assertEquals("TGT_ZERO", report.get(1).getTargetTable());
        Assertions.assertEquals("SUCCESS", report.get(2).getStatus()); // m-post
        Assertions.assertEquals("SKIPPED", report.get(3).getStatus()); // z-post-skip
        Assertions.assertEquals("SUCCESS", report.get(4).getStatus()); // z-post-force
    }

    // ======================== 3. Dry-Run Guardrail (Zero Side Effects) ========================

    @Test
    void test03_dryRunInMemoryAndSandboxWriteNeverExecutePreOrPostSql() throws Exception {
        TestEnv env = createIsolatedEnv("dryrun");
        execSql(env.srcUrl,
                "CREATE TABLE SRC_DRY (ID BIGINT PRIMARY KEY, NAME VARCHAR(64), STATUS VARCHAR(16))",
                "INSERT INTO SRC_DRY VALUES (10, 'Sample1', 'NEW'), (11, 'Sample2', 'NEW')");
        execSql(env.tgtUrl,
                "CREATE TABLE TGT_DRY (ID BIGINT PRIMARY KEY, NAME VARCHAR(64), STATUS VARCHAR(16))",
                "INSERT INTO TGT_DRY VALUES (1, 'PROTECTED_ROW', 'KEEP')");

        MappingJobDsl dsl = buildSimpleDsl("JOB_DRY", "SRC_DRY", "TGT_DRY", Arrays.asList(
                sqlStep("pre-del", "高危迁前清空", "PRE",
                        "DELETE FROM ${targetTable} WHERE ID > 0", "FAIL_JOB", true, true),
                sqlStep("post-upd", "迁后修改", "POST",
                        "UPDATE ${targetTable} SET NAME = 'MUTATED' WHERE ID > 0", "FAIL_JOB", true, true)
        ));
        MigMappingJob job = saveJob(env.project, dsl, "1_TO_1");

        // Mode A: standard in-memory dry-run
        DryRunExecutor.DryRunResult drMem = mappingJobService.dryRun(job.getId(), null, 10, false, null, null);
        Assertions.assertEquals(2, drMem.getSourceRows().size());
        Assertions.assertEquals(1L, queryLong(env.tgtUrl,
                "SELECT COUNT(*) FROM TGT_DRY WHERE ID = 1 AND NAME = 'PROTECTED_ROW'"));

        // Mode B: zero-commit target DB sandbox write dry-run
        DryRunExecutor.DryRunResult drSandbox = mappingJobService.dryRun(job.getId(), null, 10, true, null, null);
        Assertions.assertTrue(drSandbox.isSandboxWriteExecuted());
        Assertions.assertTrue(drSandbox.isSandboxRolledBack());
        Assertions.assertEquals(1L, queryLong(env.tgtUrl, "SELECT COUNT(*) FROM TGT_DRY"));
        Assertions.assertEquals(1L, queryLong(env.tgtUrl,
                "SELECT COUNT(*) FROM TGT_DRY WHERE ID = 1 AND NAME = 'PROTECTED_ROW'"));
    }

    // ======================== 4. Incremental Empty-Run Guardrail ========================

    @Test
    void test04_incrementalEmptyRunGuardSkipsDefaultPreSqlAndRunsForcedPreSql() throws Exception {
        TestEnv env = createIsolatedEnv("inc_empty");
        execSql(env.srcUrl,
                "CREATE TABLE SRC_INC (ID BIGINT PRIMARY KEY, NAME VARCHAR(64), STATUS VARCHAR(16))",
                "INSERT INTO SRC_INC VALUES (1, 'R1', 'OK'), (2, 'R2', 'OK')");
        execSql(env.tgtUrl,
                "CREATE TABLE TGT_INC (ID BIGINT PRIMARY KEY, NAME VARCHAR(64), STATUS VARCHAR(16))",
                "CREATE TABLE INC_MARK (SEQ_ID BIGINT AUTO_INCREMENT PRIMARY KEY, MARK VARCHAR(64))");

        MappingJobDsl dsl = buildSimpleDsl("JOB_INC", "SRC_INC", "TGT_INC", Arrays.asList(
                sqlStep("pre-guard", "默认空跑跳过", "PRE",
                        "INSERT INTO INC_MARK(MARK) VALUES ('PRE_DEFAULT')", "FAIL_JOB", false, true),
                sqlStep("pre-force", "空跑强制执行", "PRE",
                        "INSERT INTO INC_MARK(MARK) VALUES ('PRE_FORCED')", "FAIL_JOB", true, true),
                sqlStep("post-guard", "迁后默认跳过", "POST",
                        "INSERT INTO INC_MARK(MARK) VALUES ('POST_DEFAULT')", "FAIL_JOB", false, true),
                sqlStep("post-force", "迁后强制执行", "POST",
                        "INSERT INTO INC_MARK(MARK) VALUES ('POST_FORCED')", "FAIL_JOB", true, true)
        ));
        MappingJobDsl.IncrementalSpec inc = new MappingJobDsl.IncrementalSpec();
        inc.setEnabled(true);
        inc.setWatermarkColumn("ID");
        inc.setWatermarkType("NUMBER");
        dsl.getSource().setIncremental(inc);

        MigMappingJob job = saveJob(env.project, dsl, "1_TO_1");

        // Run 1: migrates 2 rows (watermark -> 2); all 4 clean SQLs run
        MigExecBatch b1 = batchOrchestrator.startBatch(env.project.getId(), Collections.singletonList(job.getId()), false);
        Assertions.assertEquals("SUCCESS", b1.getStatus());
        Assertions.assertEquals(4L, queryLong(env.tgtUrl, "SELECT COUNT(*) FROM INC_MARK"));

        // Clear marker table, run 2 with NO new data in source
        execSql(env.tgtUrl, "DELETE FROM INC_MARK");
        MigExecBatch b2 = batchOrchestrator.startBatch(env.project.getId(), Collections.singletonList(job.getId()), false);
        Assertions.assertEquals("SUCCESS", b2.getStatus());

        List<String> marks = queryStringList(env.tgtUrl, "SELECT MARK FROM INC_MARK ORDER BY SEQ_ID");
        Assertions.assertEquals(Arrays.asList("PRE_FORCED", "POST_FORCED"), marks);

        MigExecJobRun jr2 = getSoleJobRun(b2.getId());
        Assertions.assertEquals("SUCCESS", jr2.getPostSqlStatus());
        List<PostSqlExecutor.PostSqlExecItem> rep2 = parseReport(jr2);
        Assertions.assertEquals(4, rep2.size());
        Assertions.assertEquals("SKIPPED", rep2.get(0).getStatus());
        Assertions.assertTrue(rep2.get(0).getMessage().contains("无新数据"));
        Assertions.assertEquals("SUCCESS", rep2.get(1).getStatus());
        Assertions.assertEquals("SKIPPED", rep2.get(2).getStatus());
        Assertions.assertEquals("SUCCESS", rep2.get(3).getStatus());
    }

    // ======================== 5. Resume Guardrail: Skip Pre-SQL on Completed Shards / Prior PRE Success ========================

    @Test
    void test05_resumeGuardSkipsPreSqlWhenCompletedShardsExistOrPriorPreSucceeded() throws Exception {
        TestEnv env = createIsolatedEnv("resume_skip");
        execSql(env.srcUrl,
                "CREATE TABLE SRC_RES (ID BIGINT PRIMARY KEY, NAME VARCHAR(64), STATUS VARCHAR(16))",
                "INSERT INTO SRC_RES VALUES (1, 'U1', 'A'), (2, 'U2', 'A'), (3, 'U3', 'A')");
        execSql(env.tgtUrl,
                "CREATE TABLE TGT_RES (ID BIGINT PRIMARY KEY, NAME VARCHAR(64), STATUS VARCHAR(16))",
                "CREATE TABLE PRE_CNT (ID INT PRIMARY KEY, CNT INT)",
                "INSERT INTO PRE_CNT VALUES (1, 0)");

        // Pre-SQL increments PRE_CNT; Post-SQL updates LATE_TBL (which does not exist yet -> causes Run 1 FAILED)
        MappingJobDsl dsl = buildSimpleDsl("JOB_RES", "SRC_RES", "TGT_RES", Arrays.asList(
                sqlStep("pre-inc", "递增迁前计数器", "PRE",
                        "UPDATE PRE_CNT SET CNT = CNT + 1 WHERE ID = 1", "FAIL_JOB", false, true),
                sqlStep("post-late", "依赖晚建表的迁后SQL", "POST",
                        "UPDATE LATE_TBL SET V = 1 WHERE ID = 1", "FAIL_JOB", false, true)
        ));
        MigMappingJob job = saveJob(env.project, dsl, "1_TO_1");

        // Run 1: Pre-SQL runs (CNT=1), shards succeed (3 rows), Post-SQL FAILS
        MigExecBatch b1 = batchOrchestrator.startBatch(env.project.getId(), Collections.singletonList(job.getId()), false);
        Assertions.assertEquals("FAILED", b1.getStatus());
        Assertions.assertEquals(1L, queryLong(env.tgtUrl, "SELECT CNT FROM PRE_CNT WHERE ID = 1"));
        Assertions.assertEquals(3L, queryLong(env.tgtUrl, "SELECT COUNT(*) FROM TGT_RES"));

        // Fix target DB so Post-SQL succeeds, then RESUME
        execSql(env.tgtUrl,
                "CREATE TABLE LATE_TBL (ID INT PRIMARY KEY, V INT)",
                "INSERT INTO LATE_TBL VALUES (1, 0)");
        MigExecBatch resumed = batchOrchestrator.resumeBatch(b1.getId(), false);
        Assertions.assertEquals("SUCCESS", resumed.getStatus());

        // Pre-SQL MUST NOT have re-run (CNT must still be 1!)
        Assertions.assertEquals(1L, queryLong(env.tgtUrl, "SELECT CNT FROM PRE_CNT WHERE ID = 1"));
        Assertions.assertEquals(1L, queryLong(env.tgtUrl, "SELECT V FROM LATE_TBL WHERE ID = 1"));

        MigExecJobRun jr = getSoleJobRun(b1.getId());
        Assertions.assertEquals("SUCCESS", jr.getPostSqlStatus());
        List<PostSqlExecutor.PostSqlExecItem> rep = parseReport(jr);
        Assertions.assertEquals(2, rep.size());
        Assertions.assertEquals("PRE", rep.get(0).getPhase());
        Assertions.assertEquals("SUCCESS", rep.get(0).getStatus());
        Assertions.assertEquals("POST", rep.get(1).getPhase());
        Assertions.assertEquals("SUCCESS", rep.get(1).getStatus());

        // Part B: 0 completed shards + prior PRE SUCCESS (simulating shard failure right after Pre-SQL committed)
        List<MigExecShard> shards = shardMapper.selectList(
                new LambdaQueryWrapper<MigExecShard>().eq(MigExecShard::getJobRunId, jr.getId()));
        for (MigExecShard sh : shards) {
            sh.setStatus("FAILED");
            shardMapper.updateById(sh);
        }
        execSql(env.tgtUrl, "DELETE FROM TGT_RES");
        jr.setStatus("FAILED");
        jr.setPostSqlReportJson(objectMapper.writeValueAsString(Collections.singletonList(rep.get(0))));
        jobRunMapper.updateById(jr);
        b1.setStatus("FAILED");
        batchMapper.updateById(b1);

        MigExecBatch resumedNoCompletedShards = batchOrchestrator.resumeBatch(b1.getId(), false);
        Assertions.assertEquals("SUCCESS", resumedNoCompletedShards.getStatus());
        // Still 1: prior PRE=SUCCESS prevented duplicate Pre-SQL execution even with 0 completed shards!
        Assertions.assertEquals(1L, queryLong(env.tgtUrl, "SELECT CNT FROM PRE_CNT WHERE ID = 1"));
        Assertions.assertEquals(3L, queryLong(env.tgtUrl, "SELECT COUNT(*) FROM TGT_RES"));

        // Part C: Completed shards exist, but legacy empty postSqlReportJson -> skips Pre-SQL with explicit SKIPPED report item
        jr = getSoleJobRun(b1.getId());
        jobRunMapper.update(null, new LambdaUpdateWrapper<MigExecJobRun>()
                .eq(MigExecJobRun::getId, jr.getId())
                .set(MigExecJobRun::getStatus, "FAILED")
                .set(MigExecJobRun::getPostSqlStatus, null)
                .set(MigExecJobRun::getPostSqlReportJson, null));
        b1.setStatus("FAILED");
        batchMapper.updateById(b1);

        MigExecBatch resumedLegacy = batchOrchestrator.resumeBatch(b1.getId(), false);
        Assertions.assertEquals("SUCCESS", resumedLegacy.getStatus());
        Assertions.assertEquals(1L, queryLong(env.tgtUrl, "SELECT CNT FROM PRE_CNT WHERE ID = 1"));
        List<PostSqlExecutor.PostSqlExecItem> repLegacy = parseReport(getSoleJobRun(b1.getId()));
        Assertions.assertEquals(2, repLegacy.size());
        Assertions.assertEquals("PRE", repLegacy.get(0).getPhase());
        Assertions.assertEquals("SKIPPED", repLegacy.get(0).getStatus());
        Assertions.assertTrue(repLegacy.get(0).getMessage().contains("断点续跑"));
    }

    // ======================== 6. Resume Guardrail: Re-run Pre-SQL when Previous Pre-SQL Failed ========================

    @Test
    void test06_resumeReRunsPreSqlWhenPreviousPreSqlFailedAndNoShardsCompleted() throws Exception {
        TestEnv env = createIsolatedEnv("resume_rerun");
        execSql(env.srcUrl,
                "CREATE TABLE SRC_RR (ID BIGINT PRIMARY KEY, NAME VARCHAR(64), STATUS VARCHAR(16))",
                "INSERT INTO SRC_RR VALUES (1, 'X1', 'A'), (2, 'X2', 'A')");
        execSql(env.tgtUrl,
                "CREATE TABLE TGT_RR (ID BIGINT PRIMARY KEY, NAME VARCHAR(64), STATUS VARCHAR(16))");

        MappingJobDsl dsl = buildSimpleDsl("JOB_RR", "SRC_RR", "TGT_RR", Arrays.asList(
                sqlStep("pre-fail-first", "迁前更新依赖表", "PRE",
                        "UPDATE PRE_DEP_TBL SET FLAG = 1 WHERE ID = 1", "FAIL_JOB", false, true)
        ));
        MigMappingJob job = saveJob(env.project, dsl, "1_TO_1");

        // Run 1: Pre-SQL fails because PRE_DEP_TBL does not exist; 0 shards created, 0 rows written
        MigExecBatch b1 = batchOrchestrator.startBatch(env.project.getId(), Collections.singletonList(job.getId()), false);
        Assertions.assertEquals("FAILED", b1.getStatus());
        MigExecJobRun jr1 = getSoleJobRun(b1.getId());
        Assertions.assertEquals("FAILED", jr1.getStatus());
        Assertions.assertEquals("FAILED", jr1.getPostSqlStatus());
        Assertions.assertTrue(jr1.getErrorMsg().contains("迁前清洗 SQL"));
        Assertions.assertEquals(0L, queryLong(env.tgtUrl, "SELECT COUNT(*) FROM TGT_RR"));

        // Create missing table and resume
        execSql(env.tgtUrl,
                "CREATE TABLE PRE_DEP_TBL (ID INT PRIMARY KEY, FLAG INT)",
                "INSERT INTO PRE_DEP_TBL VALUES (1, 0)");
        MigExecBatch b2 = batchOrchestrator.resumeBatch(b1.getId(), false);
        Assertions.assertEquals("SUCCESS", b2.getStatus());
        Assertions.assertEquals(1L, queryLong(env.tgtUrl, "SELECT FLAG FROM PRE_DEP_TBL WHERE ID = 1"));
        Assertions.assertEquals(2L, queryLong(env.tgtUrl, "SELECT COUNT(*) FROM TGT_RR"));

        MigExecJobRun jr2 = getSoleJobRun(b1.getId());
        Assertions.assertEquals("SUCCESS", jr2.getPostSqlStatus());
        List<PostSqlExecutor.PostSqlExecItem> rep2 = parseReport(jr2);
        Assertions.assertEquals(1, rep2.size());
        Assertions.assertEquals("PRE", rep2.get(0).getPhase());
        Assertions.assertEquals("SUCCESS", rep2.get(0).getStatus());
    }

    // ======================== 7. FAIL_JOB vs WARN_CONTINUE & Transaction Rollback ========================

    @Test
    void test07_preSqlFailJobBlockingVsWarnContinueAndTransactionRollback() throws Exception {
        TestEnv env = createIsolatedEnv("onerror");
        execSql(env.srcUrl,
                "CREATE TABLE SRC_ERR (ID BIGINT PRIMARY KEY, NAME VARCHAR(64), STATUS VARCHAR(16))",
                "INSERT INTO SRC_ERR VALUES (1, 'A', 'OK'), (2, 'B', 'OK')");
        execSql(env.tgtUrl,
                "CREATE TABLE TGT_ERR (ID BIGINT PRIMARY KEY, NAME VARCHAR(64), STATUS VARCHAR(16))",
                "CREATE TABLE UNIQ_TBL (ID INT PRIMARY KEY, CODE VARCHAR(16) UNIQUE)",
                "INSERT INTO UNIQ_TBL VALUES (1, 'C1'), (2, 'C2')",
                "CREATE TABLE STEP_TRACE (TAG VARCHAR(32))");

        // Subtest A: FAIL_JOB stops subsequent Pre-SQL and stops shard writes; failing statement rolls back atomically
        MappingJobDsl dslFail = buildSimpleDsl("JOB_FAIL", "SRC_ERR", "TGT_ERR", Arrays.asList(
                sqlStep("pre-1", "步骤1正常", "PRE",
                        "INSERT INTO STEP_TRACE VALUES ('S1')", "FAIL_JOB", false, true),
                sqlStep("pre-2", "步骤2唯一冲突失败", "PRE",
                        "UPDATE UNIQ_TBL SET CODE = 'DUP' WHERE ID IN (1, 2)", "FAIL_JOB", false, true),
                sqlStep("pre-3", "步骤3不应执行", "PRE",
                        "INSERT INTO STEP_TRACE VALUES ('S3_SHOULD_NOT_RUN')", "FAIL_JOB", false, true)
        ));
        MigMappingJob jobFail = saveJob(env.project, dslFail, "1_TO_1");
        MigExecBatch bFail = batchOrchestrator.startBatch(env.project.getId(), Collections.singletonList(jobFail.getId()), false);
        Assertions.assertEquals("FAILED", bFail.getStatus());

        // Step 1 committed, Step 2 rolled back completely (both C1 and C2 preserved!), Step 3 not executed, 0 rows written to TGT_ERR
        Assertions.assertEquals(Collections.singletonList("S1"), queryStringList(env.tgtUrl, "SELECT TAG FROM STEP_TRACE"));
        Assertions.assertEquals(Arrays.asList("C1", "C2"), queryStringList(env.tgtUrl, "SELECT CODE FROM UNIQ_TBL ORDER BY ID"));
        Assertions.assertEquals(0L, queryLong(env.tgtUrl, "SELECT COUNT(*) FROM TGT_ERR"));
        MigExecJobRun jrFail = getSoleJobRun(bFail.getId());
        Assertions.assertEquals("FAILED", jrFail.getPostSqlStatus());
        Assertions.assertEquals(2, parseReport(jrFail).size());

        // Subtest B: WARN_CONTINUE logs WARN_FAILED and continues to next Pre-SQL, shard writes, and Post-SQL
        execSql(env.tgtUrl, "DELETE FROM STEP_TRACE");
        MappingJobDsl dslWarn = buildSimpleDsl("JOB_WARN", "SRC_ERR", "TGT_ERR", Arrays.asList(
                sqlStep("pre-w1", "容错失败步骤", "PRE",
                        "UPDATE NON_EXIST_TBL SET X = 1 WHERE ID = 1", "WARN_CONTINUE", false, true),
                sqlStep("pre-w2", "后续迁前步骤", "PRE",
                        "INSERT INTO STEP_TRACE VALUES ('PRE_AFTER_WARN')", "FAIL_JOB", false, true),
                sqlStep("post-w3", "迁后步骤", "POST",
                        "INSERT INTO STEP_TRACE VALUES ('POST_OK')", "FAIL_JOB", false, true)
        ));
        MigMappingJob jobWarn = saveJob(env.project, dslWarn, "1_TO_1");
        MigExecBatch bWarn = batchOrchestrator.startBatch(env.project.getId(), Collections.singletonList(jobWarn.getId()), false);
        Assertions.assertEquals("SUCCESS", bWarn.getStatus());
        Assertions.assertEquals(2L, queryLong(env.tgtUrl, "SELECT COUNT(*) FROM TGT_ERR"));
        Assertions.assertEquals(Arrays.asList("PRE_AFTER_WARN", "POST_OK"),
                queryStringList(env.tgtUrl, "SELECT TAG FROM STEP_TRACE"));

        MigExecJobRun jrWarn = getSoleJobRun(bWarn.getId());
        Assertions.assertEquals("PARTIAL_WARN", jrWarn.getPostSqlStatus());
        List<PostSqlExecutor.PostSqlExecItem> repWarn = parseReport(jrWarn);
        Assertions.assertEquals(3, repWarn.size());
        Assertions.assertEquals("WARN_FAILED", repWarn.get(0).getStatus());
        Assertions.assertEquals("SUCCESS", repWarn.get(1).getStatus());
        Assertions.assertEquals("SUCCESS", repWarn.get(2).getStatus());
    }

    // ======================== 8. Multi-Shard Concurrency: Pre-SQL Strictly Runs Once ========================

    @Test
    void test08_multiShardConcurrencyPreAndPostSqlStrictlyExecuteOnce() throws Exception {
        TestEnv env = createIsolatedEnv("shards");
        execSql(env.srcUrl,
                "CREATE TABLE SRC_BIG (ID BIGINT PRIMARY KEY, NAME VARCHAR(64), STATUS VARCHAR(16))");
        try (Connection c = DriverManager.getConnection(env.srcUrl, "sa", "");
             PreparedStatement ps = c.prepareStatement("INSERT INTO SRC_BIG VALUES (?, ?, ?)")) {
            for (int i = 1; i <= 2000; i++) {
                ps.setLong(1, i);
                ps.setString(2, "User_" + i);
                ps.setString(3, "RAW");
                ps.addBatch();
            }
            ps.executeBatch();
        }
        execSql(env.tgtUrl,
                "CREATE TABLE TGT_BIG (ID BIGINT PRIMARY KEY, NAME VARCHAR(64), STATUS VARCHAR(16))",
                "CREATE TABLE EXEC_AUDIT (SEQ_ID BIGINT AUTO_INCREMENT PRIMARY KEY, PHASE VARCHAR(16), BATCH_NO VARCHAR(64))");

        MappingJobDsl dsl = buildSimpleDsl("JOB_SHARDS", "SRC_BIG", "TGT_BIG", Arrays.asList(
                sqlStep("pre-once", "并发分片仅执行一次-迁前", "PRE",
                        "INSERT INTO EXEC_AUDIT(PHASE, BATCH_NO) VALUES ('PRE', '${batchNo}')",
                        "FAIL_JOB", false, true),
                sqlStep("post-once", "并发分片仅执行一次-迁后", "POST",
                        "INSERT INTO EXEC_AUDIT(PHASE, BATCH_NO) VALUES ('POST', '${batchNo}')",
                        "FAIL_JOB", false, true)
        ));
        dsl.getSource().getSplitConfig().setStrategy("PK_RANGE");
        dsl.getSource().getSplitConfig().setSplitColumn("ID");
        dsl.getSource().getSplitConfig().setShardCount(8);
        dsl.getRuntimePolicy().setParallelShards(8);

        MigMappingJob job = saveJob(env.project, dsl, "1_TO_1");
        MigExecBatch batch = batchOrchestrator.startBatch(env.project.getId(), Collections.singletonList(job.getId()), false);

        Assertions.assertEquals("SUCCESS", batch.getStatus());
        MigExecJobRun jr = getSoleJobRun(batch.getId());
        Assertions.assertTrue(jr.getTotalShards() >= 4, "Expected parallel multi-shard execution, got shards=" + jr.getTotalShards());
        Assertions.assertEquals(2000L, queryLong(env.tgtUrl, "SELECT COUNT(*) FROM TGT_BIG"));

        List<String> auditPhases = queryStringList(env.tgtUrl, "SELECT PHASE FROM EXEC_AUDIT ORDER BY SEQ_ID");
        Assertions.assertEquals(Arrays.asList("PRE", "POST"), auditPhases,
                "Under multi-shard concurrency, Pre-SQL and Post-SQL must each execute strictly once in order");
    }

    // ======================== 9. Dangerous SQL Blocking, Warnings & MCP Lint ========================

    @Test
    void test09_dangerousSqlSecurityMatrixAndMcpLint() {
        List<String> forbiddenSamples = Arrays.asList(
                "",
                "   -- only comment",
                "/* only block comment */",
                "DROP TABLE T_USER",
                "TRUNCATE TABLE T_USER",
                "ALTER TABLE T_USER ADD COLUMN x INT",
                "CREATE TABLE T_HACK (id INT)",
                "GRANT ALL ON T_USER TO PUBLIC",
                "REVOKE SELECT ON T_USER FROM PUBLIC",
                "SHUTDOWN",
                "COMMIT",
                "ROLLBACK",
                "CALL evil_proc()",
                "EXEC sp_executesql N'SELECT 1'",
                "EXECUTE sp_help",
                "BEGIN DELETE FROM T_USER; END",
                "DECLARE v INT; BEGIN NULL; END",
                "DO $$ BEGIN DELETE FROM T_USER; END $$",
                "SELECT * FROM T_USER",
                "WITH cte AS (SELECT 1) SELECT * FROM cte",
                "UPDATE T_USER SET a = 1 WHERE id = 1; DELETE FROM T_USER WHERE id = 2",
                "UPDATE T_USER SET a = 1 /* nested /* comment */ */ WHERE id = 1",
                "UPDATE T_USER SET a = 1 /*!50000 ; DROP TABLE T_USER */ WHERE id = 1",
                "UPDATE T_USER SET a = 1 /*M!100001 DROP TABLE T_USER */ WHERE id = 1",
                "UPDATE T_USER SET a = 1 # mysql line comment",
                "UPDATE T_USER SET a = $$DROP TABLE T_USER$$ WHERE id = 1",
                "UPDATE T_USER SET a = $tag$abc$tag$ WHERE id = 1",
                "UPDATE T_USER SET a = 'abc\\' ; DROP TABLE T_USER --' WHERE id = 1",
                "UPDATE T_USER SET a = q'[abc]' WHERE id = 1",
                "UPDATE T_USER SET a = nq'{abc}' WHERE id = 1",
                "INSERT INTO T_USER SELECT * FROM T_SRC INTO OUTFILE '/tmp/leak.csv'",
                "INSERT INTO T_USER SELECT * FROM T_SRC INTO DUMPFILE '/tmp/leak.bin'"
        );
        for (String sql : forbiddenSamples) {
            PostSqlExecutor.PostSqlValidateResult r = PostSqlExecutor.validateStatic(sql);
            Assertions.assertFalse(r.isValid(), "Dangerous/invalid SQL should be rejected: [" + sql + "]");
        }

        // CTE with inner WHERE must still warn when outer DELETE/UPDATE lacks top-level WHERE
        PostSqlExecutor.PostSqlValidateResult cteNoWhere = PostSqlExecutor.validateStatic(
                "WITH cte AS (SELECT id FROM T_USER WHERE flag = 1) DELETE FROM T_USER");
        Assertions.assertTrue(cteNoWhere.isValid());
        Assertions.assertEquals("WITH_DELETE", cteNoWhere.getStatementType());
        Assertions.assertTrue(cteNoWhere.getWarnings().contains(PostSqlExecutor.WARN_NO_WHERE));

        // Safe SQL with string literal containing dangerous keywords + trailing semicolon + trailing comment
        PostSqlExecutor.PostSqlValidateResult safeLiteral = PostSqlExecutor.validateStatic(
                "UPDATE T_USER SET remark = 'DROP TABLE; -- safe' WHERE id = 1; -- ok");
        Assertions.assertTrue(safeLiteral.isValid(), "Safe literal should pass: " + safeLiteral.getError());
        Assertions.assertTrue(safeLiteral.getWarnings().isEmpty());

        // MCP semantic lint distinguishes PRE vs POST in error & warning messages
        MappingJobDsl dsl = buildSimpleDsl("JOB_LINT", "SRC_L", "TGT_L", Arrays.asList(
                sqlStep("l1", "坏迁前", "PRE", "DROP TABLE TGT_L", "FAIL_JOB", false, true),
                sqlStep("l2", "全表迁前", "PRE", "DELETE FROM TGT_L", "FAIL_JOB", false, true),
                sqlStep("l3", "坏迁后", "POST", "SELECT * FROM TGT_L", "FAIL_JOB", false, true),
                sqlStep("l4", "禁用坏SQL", "PRE", "DROP TABLE TGT_L", "FAIL_JOB", false, false)
        ));
        MigProject dummyProj = new MigProject();
        dummyProj.setId(999999L);
        dummyProj.setTargetSchema("PUBLIC");

        Map<String, Object> report = mcpSemanticAnalyzer.lintDsl(dummyProj, dsl);
        @SuppressWarnings("unchecked")
        List<String> warnings = (List<String>) report.get("warnings");
        Assertions.assertTrue(warnings.stream().anyMatch(w -> w.contains("迁前清洗 SQL「坏迁前」") && w.contains("语法错误")));
        Assertions.assertTrue(warnings.stream().anyMatch(w -> w.contains("迁前清洗 SQL「全表迁前」告警") && w.contains(PostSqlExecutor.WARN_NO_WHERE)));
        Assertions.assertTrue(warnings.stream().anyMatch(w -> w.contains("迁后清洗 SQL「坏迁后」") && w.contains("语法错误")));
        Assertions.assertFalse(warnings.stream().anyMatch(w -> w.contains("禁用坏SQL")));
    }

    // ======================== 10. Controller Validate/Execute & Audit Log Persistence ========================

    @Test
    void test10_controllerValidateAndExecutePersistPhaseSpecificAuditLogs() throws Exception {
        TestEnv env = createIsolatedEnv("ctrl");
        execSql(env.tgtUrl,
                "CREATE TABLE TGT_CTRL (ID BIGINT PRIMARY KEY, STATUS VARCHAR(16))",
                "INSERT INTO TGT_CTRL VALUES (1, 'OLD'), (2, 'OLD'), (3, 'KEEP')");

        // 1. PRE validate success
        MappingJobController.ValidatePostSqlReq vPreOk = new MappingJobController.ValidatePostSqlReq();
        vPreOk.setProjectId(env.project.getId());
        vPreOk.setTargetSchema("PUBLIC");
        vPreOk.setTargetTable("TGT_CTRL");
        vPreOk.setPhase("PRE");
        vPreOk.setSql("DELETE FROM ${targetTable} WHERE STATUS = 'OLD';");
        Result<PostSqlExecutor.PostSqlValidateResult> vr1 = mappingJobController.validatePostSql(vPreOk);
        Assertions.assertTrue(vr1.getData().isValid());
        Assertions.assertTrue(vr1.getData().isExplainChecked());

        // 2. PRE validate failure (dangerous SQL)
        MappingJobController.ValidatePostSqlReq vPreFail = new MappingJobController.ValidatePostSqlReq();
        vPreFail.setProjectId(env.project.getId());
        vPreFail.setTargetSchema("PUBLIC");
        vPreFail.setTargetTable("TGT_CTRL");
        vPreFail.setPhase("PRE");
        vPreFail.setSql("TRUNCATE TABLE TGT_CTRL");
        Result<PostSqlExecutor.PostSqlValidateResult> vr2 = mappingJobController.validatePostSql(vPreFail);
        Assertions.assertFalse(vr2.getData().isValid());

        // 3. PRE execute once (commits deletion of 2 rows)
        MappingJobController.ExecutePostSqlReq ePreOk = new MappingJobController.ExecutePostSqlReq();
        ePreOk.setProjectId(env.project.getId());
        ePreOk.setTargetSchema("PUBLIC");
        ePreOk.setTargetTable("TGT_CTRL");
        ePreOk.setPhase("PRE");
        ePreOk.setName("迁前删旧");
        ePreOk.setSql("DELETE FROM ${targetTable} WHERE STATUS = 'OLD'");
        ePreOk.setTimeoutSec(30);
        Result<PostSqlExecutor.PostSqlRunResult> er1 = mappingJobController.executePostSqlOnce(ePreOk);
        Assertions.assertTrue(er1.getData().isSuccess());
        Assertions.assertEquals(2L, er1.getData().getAffectedRows());
        Assertions.assertEquals(1L, queryLong(env.tgtUrl, "SELECT COUNT(*) FROM TGT_CTRL"));

        // 4. POST execute once failure (bad column)
        MappingJobController.ExecutePostSqlReq ePostFail = new MappingJobController.ExecutePostSqlReq();
        ePostFail.setProjectId(env.project.getId());
        ePostFail.setTargetSchema("PUBLIC");
        ePostFail.setTargetTable("TGT_CTRL");
        ePostFail.setPhase("POST");
        ePostFail.setName("迁后错列");
        ePostFail.setSql("UPDATE ${targetTable} SET NO_SUCH_COL = 'X' WHERE ID = 3");
        Result<PostSqlExecutor.PostSqlRunResult> er2 = mappingJobController.executePostSqlOnce(ePostFail);
        Assertions.assertFalse(er2.getData().isSuccess());

        // Verify persisted audit logs in migzyz_audit_log
        List<MigAuditLog> valLogs = waitForAuditLogs(env.project.getId(), "POST_SQL_VALIDATE", 2);
        Assertions.assertEquals(2, valLogs.size());
        Assertions.assertEquals("SUCCESS", valLogs.get(0).getStatus());
        Assertions.assertTrue(valLogs.get(0).getDetailText().contains("迁前清洗 SQL预检通过"));
        Assertions.assertEquals("FAILED", valLogs.get(1).getStatus());
        Assertions.assertTrue(valLogs.get(1).getDetailText().contains("迁前清洗 SQL预检未通过"));

        List<MigAuditLog> execLogs = waitForAuditLogs(env.project.getId(), "POST_SQL_EXECUTE", 2);
        Assertions.assertEquals(2, execLogs.size());
        Assertions.assertEquals("SUCCESS", execLogs.get(0).getStatus());
        Assertions.assertTrue(execLogs.get(0).getDetailText().contains("单独试跑迁前清洗 SQL成功"));
        Assertions.assertTrue(execLogs.get(0).getDetailText().contains("影响 2 行"));
        Assertions.assertEquals("FAILED", execLogs.get(1).getStatus());
        Assertions.assertTrue(execLogs.get(1).getDetailText().contains("单独试跑迁后清洗 SQL失败"));
    }

    // ======================== 11. Legacy DSL Compatibility & Summary Pre/Post Counts ========================

    @Test
    void test11_legacyDslZeroRegressionAndPrePostSummaryCounts() throws Exception {
        TestEnv env = createIsolatedEnv("legacy");
        execSql(env.srcUrl,
                "CREATE TABLE SRC_LEG (ID BIGINT PRIMARY KEY, NAME VARCHAR(64), STATUS VARCHAR(16))",
                "INSERT INTO SRC_LEG VALUES (1, 'L1', 'OK')");
        execSql(env.tgtUrl,
                "CREATE TABLE TGT_LEG (ID BIGINT PRIMARY KEY, NAME VARCHAR(64), STATUS VARCHAR(16))");

        // Legacy DSL 1: no postSqls property at all
        String legacyNoPostSqlJson = "{"
                + "\"jobCode\":\"JOB_LEG_EMPTY\",\"jobName\":\"老DSL无清洗\","
                + "\"source\":{\"mode\":\"SINGLE\",\"baseTable\":{\"alias\":\"t0\",\"schema\":\"PUBLIC\",\"table\":\"SRC_LEG\",\"pkColumns\":[\"ID\"]}},"
                + "\"targets\":[{\"targetId\":\"t1\",\"schema\":\"PUBLIC\",\"table\":\"TGT_LEG\","
                + "\"fieldMappings\":[{\"targetCol\":\"ID\",\"mode\":\"DIRECT\",\"sourceCol\":\"t0.ID\"}]}]"
                + "}";
        MigMappingJob j1 = new MigMappingJob();
        j1.setProjectId(env.project.getId());
        j1.setJobCode("JOB_LEG_EMPTY");
        j1.setJobName("老DSL无清洗");
        j1.setMappingType("1_TO_1");
        j1.setEnabled(1);
        j1.setDslJson(legacyNoPostSqlJson);
        j1 = mappingJobService.save(j1, "legacy empty");

        // Legacy DSL 2: postSqls without phase field + explicit phase=null + mixed PRE/POST/disabled
        String legacyMixedJson = "{"
                + "\"jobCode\":\"JOB_LEG_MIX\",\"jobName\":\"混合双阶段\","
                + "\"source\":{\"mode\":\"SINGLE\",\"baseTable\":{\"alias\":\"t0\",\"schema\":\"PUBLIC\",\"table\":\"SRC_LEG\",\"pkColumns\":[\"ID\"]}},"
                + "\"targets\":[{\"targetId\":\"t1\",\"schema\":\"PUBLIC\",\"table\":\"TGT_LEG\","
                + "\"fieldMappings\":[{\"targetCol\":\"ID\",\"mode\":\"DIRECT\",\"sourceCol\":\"t0.ID\"}],"
                + "\"postSqls\":["
                + "{\"id\":\"s1\",\"name\":\"老后置无phase\",\"enabled\":true,\"sql\":\"UPDATE TGT_LEG SET STATUS='A' WHERE ID=1\"},"
                + "{\"id\":\"s2\",\"name\":\"nullPhase\",\"phase\":null,\"enabled\":true,\"sql\":\"UPDATE TGT_LEG SET STATUS='B' WHERE ID=1\"},"
                + "{\"id\":\"s3\",\"name\":\"迁前小写带空格\",\"phase\":\" pre \",\"enabled\":true,\"sql\":\"DELETE FROM TGT_LEG WHERE ID=-1\"},"
                + "{\"id\":\"s4\",\"name\":\"迁前禁用\",\"phase\":\"PRE\",\"enabled\":false,\"sql\":\"DROP TABLE TGT_LEG\"},"
                + "{\"id\":\"s5\",\"name\":\"迁后禁用\",\"phase\":\"POST\",\"enabled\":false,\"sql\":\"DROP TABLE TGT_LEG\"}"
                + "]}]"
                + "}";
        MigMappingJob j2 = new MigMappingJob();
        j2.setProjectId(env.project.getId());
        j2.setJobCode("JOB_LEG_MIX");
        j2.setJobName("混合双阶段");
        j2.setMappingType("1_TO_1");
        j2.setEnabled(1);
        j2.setDslJson(legacyMixedJson);
        j2 = mappingJobService.save(j2, "legacy mixed");

        List<MigMappingJob> summaries = mappingJobService.listSummaryByProject(env.project.getId());
        Assertions.assertEquals(2, summaries.size());
        MappingJobSummaryDto dto1 = (MappingJobSummaryDto) summaries.get(0);
        MappingJobSummaryDto dto2 = (MappingJobSummaryDto) summaries.get(1);
        Assertions.assertEquals(0, dto1.getPreSqlCount());
        Assertions.assertEquals(0, dto1.getPostSqlCount());
        Assertions.assertEquals(1, dto2.getPreSqlCount(), "Only 1 enabled PRE step expected");
        Assertions.assertEquals(2, dto2.getPostSqlCount(), "Missing phase and null phase must count as POST");

        // Legacy postSqlReportJson without phase field defaults to POST -> extractPreSqlItems returns empty
        PostSqlExecutor.PostSqlExecItem[] legacyReport = objectMapper.readValue(
                "[{\"id\":\"p1\",\"name\":\"old\",\"status\":\"SUCCESS\",\"affectedRows\":5}]",
                PostSqlExecutor.PostSqlExecItem[].class);
        Assertions.assertEquals("POST", legacyReport[0].getPhase());
        Assertions.assertTrue(BatchOrchestrator.extractPreSqlItems(Arrays.asList(legacyReport)).isEmpty());

        // Executing legacy job without postSqls runs smoothly
        MigExecBatch b = batchOrchestrator.startBatch(env.project.getId(), Collections.singletonList(j1.getId()), false);
        Assertions.assertEquals("SUCCESS", b.getStatus());
        Assertions.assertNull(getSoleJobRun(b.getId()).getPostSqlStatus());
    }

    // ======================== 12-16. Bug Reproducer Tests (Documented Audit Findings) ========================

    /**
     * [BUG P1-1] BatchOrchestrator.java:845
     * 增量空跑（noNewData=true）早退分支调用 executePreSqlsForJobRun 时硬编码 skipOnResume=false。
     * 当首次空跑 Pre-SQL(runWhenZeroRows=true) 已成功提交、Post-SQL 失败后点击续跑，
     * 续跑仍进入 noNewData 分支并重复执行已成功的 Pre-SQL！
     */
    @Test
    void test12_bugP1_incrementalNoNewDataResumeMustSkipAlreadySucceededPreSql() throws Exception {
        TestEnv env = createIsolatedEnv("bug_p1_inc_resume");
        execSql(env.srcUrl,
                "CREATE TABLE SRC_B1 (ID BIGINT PRIMARY KEY, NAME VARCHAR(64), STATUS VARCHAR(16))",
                "INSERT INTO SRC_B1 VALUES (1, 'R1', 'OK')");
        execSql(env.tgtUrl,
                "CREATE TABLE TGT_B1 (ID BIGINT PRIMARY KEY, NAME VARCHAR(64), STATUS VARCHAR(16))",
                "CREATE TABLE B1_CNT (ID INT PRIMARY KEY, CNT INT)",
                "INSERT INTO B1_CNT VALUES (1, 0)");

        // Step 1: advance watermark to 1 with a normal job run first
        MappingJobDsl dsl = buildSimpleDsl("JOB_B1", "SRC_B1", "TGT_B1", Arrays.asList(
                sqlStep("pre-b1", "空跑递增计数", "PRE",
                        "UPDATE B1_CNT SET CNT = CNT + 1 WHERE ID = 1", "FAIL_JOB", true, true),
                sqlStep("post-b1", "依赖晚建表", "POST",
                        "UPDATE B1_LATE SET V = 1 WHERE ID = 1", "FAIL_JOB", true, true)
        ));
        MappingJobDsl.IncrementalSpec inc = new MappingJobDsl.IncrementalSpec();
        inc.setEnabled(true);
        inc.setWatermarkColumn("ID");
        inc.setWatermarkType("NUMBER");
        inc.setInitialValue("1"); // Ensures Run 1 immediately enters noNewData=true!
        dsl.getSource().setIncremental(inc);

        MigMappingJob job = saveJob(env.project, dsl, "1_TO_1");

        // Run 1 (noNewData=true): Pre-SQL runs (CNT=1, SUCCESS), Post-SQL fails (B1_LATE missing)
        MigExecBatch b1 = batchOrchestrator.startBatch(env.project.getId(), Collections.singletonList(job.getId()), false);
        Assertions.assertEquals("FAILED", b1.getStatus());
        Assertions.assertEquals(1L, queryLong(env.tgtUrl, "SELECT CNT FROM B1_CNT WHERE ID = 1"));

        // Fix B1_LATE and RESUME while source still has no new data
        execSql(env.tgtUrl,
                "CREATE TABLE B1_LATE (ID INT PRIMARY KEY, V INT)",
                "INSERT INTO B1_LATE VALUES (1, 0)");
        MigExecBatch resumed = batchOrchestrator.resumeBatch(b1.getId(), false);
        Assertions.assertEquals("SUCCESS", resumed.getStatus());

        // Expected: Pre-SQL already succeeded in Run 1 -> CNT MUST remain 1 on resume (BUG: becomes 2!)
        Assertions.assertEquals(1L, queryLong(env.tgtUrl, "SELECT CNT FROM B1_CNT WHERE ID = 1"),
                "[BUG P1-1] 增量空跑路径续跑未跳过已成功的 Pre-SQL，导致非幂等 Pre-SQL 被重复执行");
    }

    /**
     * [BUG P1-2] BatchOrchestrator.java:2622-2636
     * shouldSkipPreSqlOnResume 仅检查是否存在 status=="FAILED"，把上次增量空跑的 status=="SKIPPED"
     * 误判为“已执行成功”。当上次空跑跳过了 Pre-SQL 且 Post-SQL 失败，续跑前源库到达新数据时，
     * 续跑进入真实迁移却永久跳过了从未执行过的 Pre-SQL！
     */
    @Test
    void test13_bugP1_resumeAfterIncrementalSkippedPreSqlMustExecuteWhenNewDataArrives() throws Exception {
        TestEnv env = createIsolatedEnv("bug_p1_skip_resume");
        execSql(env.srcUrl,
                "CREATE TABLE SRC_B2 (ID BIGINT PRIMARY KEY, NAME VARCHAR(64), STATUS VARCHAR(16))",
                "INSERT INTO SRC_B2 VALUES (1, 'OLD', 'OK')");
        execSql(env.tgtUrl,
                "CREATE TABLE TGT_B2 (ID BIGINT PRIMARY KEY, NAME VARCHAR(64), STATUS VARCHAR(16))",
                "CREATE TABLE B2_CNT (ID INT PRIMARY KEY, CNT INT)",
                "INSERT INTO B2_CNT VALUES (1, 0)");

        MappingJobDsl dsl = buildSimpleDsl("JOB_B2", "SRC_B2", "TGT_B2", Arrays.asList(
                sqlStep("pre-b2", "默认空跑跳过迁前SQL", "PRE",
                        "UPDATE B2_CNT SET CNT = CNT + 1 WHERE ID = 1", "FAIL_JOB", false, true),
                sqlStep("post-b2", "强制空跑迁后SQL", "POST",
                        "UPDATE B2_LATE SET V = 1 WHERE ID = 1", "FAIL_JOB", true, true)
        ));
        MappingJobDsl.IncrementalSpec inc = new MappingJobDsl.IncrementalSpec();
        inc.setEnabled(true);
        inc.setWatermarkColumn("ID");
        inc.setWatermarkType("NUMBER");
        inc.setInitialValue("1");
        dsl.getSource().setIncremental(inc);

        MigMappingJob job = saveJob(env.project, dsl, "1_TO_1");

        // Run 1: noNewData=true -> Pre-SQL SKIPPED (CNT=0), Post-SQL FAILS
        MigExecBatch b1 = batchOrchestrator.startBatch(env.project.getId(), Collections.singletonList(job.getId()), false);
        Assertions.assertEquals("FAILED", b1.getStatus());
        Assertions.assertEquals(0L, queryLong(env.tgtUrl, "SELECT CNT FROM B2_CNT WHERE ID = 1"));

        // Before Resume: NEW DATA arrives in source AND target B2_LATE is fixed!
        execSql(env.srcUrl, "INSERT INTO SRC_B2 VALUES (2, 'NEW_ROW', 'OK')");
        execSql(env.tgtUrl,
                "CREATE TABLE B2_LATE (ID INT PRIMARY KEY, V INT)",
                "INSERT INTO B2_LATE VALUES (1, 0)");

        MigExecBatch resumed = batchOrchestrator.resumeBatch(b1.getId(), false);
        Assertions.assertEquals("SUCCESS", resumed.getStatus());
        Assertions.assertEquals(1L, queryLong(env.tgtUrl, "SELECT COUNT(*) FROM TGT_B2 WHERE ID = 2"));

        // Expected: Since Pre-SQL was SKIPPED (never executed!) in Run 1 and Run 2 actually migrated new data,
        // Pre-SQL MUST execute now (CNT == 1). (BUG: CNT remains 0!)
        Assertions.assertEquals(1L, queryLong(env.tgtUrl, "SELECT CNT FROM B2_CNT WHERE ID = 1"),
                "[BUG P1-2] shouldSkipPreSqlOnResume 将上次 SKIPPED 误判为已成功，导致新数据到达续跑时 Pre-SQL 被永久跳过");
    }

    /**
     * [BUG P2-1] MappingJobController.java:909 & 939
     * Controller 使用 "PRE".equalsIgnoreCase(req.getPhase()) 未做 trim()，
     * 当传入 " pre " 时与 MappingJobDsl.normalizePostSqlPhase 行为不一致，审计日志误记为“迁后清洗 SQL”。
     */
    @Test
    void test14_bugP2_controllerPhaseWithWhitespaceShouldNormalizeToPreInAuditLog() throws Exception {
        TestEnv env = createIsolatedEnv("bug_p2_phase_trim");
        execSql(env.tgtUrl, "CREATE TABLE TGT_TRIM (ID BIGINT PRIMARY KEY, STATUS VARCHAR(16))");

        MappingJobController.ValidatePostSqlReq req = new MappingJobController.ValidatePostSqlReq();
        req.setProjectId(env.project.getId());
        req.setTargetSchema("PUBLIC");
        req.setTargetTable("TGT_TRIM");
        req.setPhase(" pre ");
        req.setSql("DELETE FROM ${targetTable} WHERE ID = -1");
        Result<PostSqlExecutor.PostSqlValidateResult> res = mappingJobController.validatePostSql(req);
        Assertions.assertTrue(res.getData().isValid());

        List<MigAuditLog> logs = waitForAuditLogs(env.project.getId(), "POST_SQL_VALIDATE", 1);
        Assertions.assertEquals(1, logs.size());
        Assertions.assertTrue(logs.get(0).getDetailText().contains("迁前清洗 SQL"),
                "[BUG P2-1] phase=\" pre \" 应与 normalizePostSqlPhase 一致记录为迁前清洗 SQL，实际: "
                        + logs.get(0).getDetailText());
    }

    /**
     * [BUG P2-2] PostSqlExecutor.java:536
     * executeOnConnection 取消路径仍硬编码“后置清洗 SQL”，Pre-SQL 取消时文案误导。
     */
    @Test
    void test15_bugP2_cancelledPreSqlErrorMessageShouldNotSayPostSql() throws Exception {
        TestEnv env = createIsolatedEnv("bug_p2_cancel_msg");
        execSql(env.tgtUrl, "CREATE TABLE TGT_CXL (ID BIGINT PRIMARY KEY, STATUS VARCHAR(16))");

        MappingJobDsl.PostSqlSpec preSpec = sqlStep("pre-cxl", "取消测试", "PRE",
                "DELETE FROM ${targetTable} WHERE ID = 1", "FAIL_JOB", false, true);
        AtomicBoolean cancelled = new AtomicBoolean(true);
        try (Connection c = DriverManager.getConnection(env.tgtUrl, "sa", "")) {
            PostSqlExecutor.PostSqlRunResult res = postSqlExecutor.executeInBatch(
                    c, "H2", "PUBLIC", "TGT_CXL", "B_CXL", preSpec, cancelled, null, null);
            Assertions.assertFalse(res.isSuccess());
            Assertions.assertFalse(res.getError().contains("后置清洗"),
                    "[BUG P2-2] Pre-SQL 取消提示不应硬编码为「后置清洗 SQL」，实际: " + res.getError());
        }
    }

    /**
     * [BUG P2-3] BatchOrchestrator.java:2236-2243
     * 仅配置 Post-SQL（无 Pre-SQL）的任务在 Post-SQL 失败后续跑，若续跑因分片失败未进入 Post-SQL 阶段，
     * 旧的 postSqlStatus=FAILED 与旧 postSqlReportJson 不会被清理。
     */
    @Test
    void test16_bugP2_postOnlyJobResumeShouldClearStalePostSqlStatusBeforeShardsFinish() throws Exception {
        TestEnv env = createIsolatedEnv("bug_p2_stale_post");
        execSql(env.srcUrl,
                "CREATE TABLE SRC_STALE (ID BIGINT PRIMARY KEY, NAME VARCHAR(64), STATUS VARCHAR(16))",
                "INSERT INTO SRC_STALE VALUES (1, 'A', 'OK'), (2, 'B', 'OK')");
        execSql(env.tgtUrl,
                "CREATE TABLE TGT_STALE (ID BIGINT PRIMARY KEY, NAME VARCHAR(64), STATUS VARCHAR(16))");

        // Post-SQL only job (no Pre-SQL)
        MappingJobDsl dsl = buildSimpleDsl("JOB_STALE", "SRC_STALE", "TGT_STALE", Arrays.asList(
                sqlStep("post-only", "仅迁后失败", "POST",
                        "UPDATE MISSING_TBL SET X = 1 WHERE ID = 1", "FAIL_JOB", false, true)
        ));
        dsl.getSource().getSplitConfig().setStrategy("PK_RANGE");
        dsl.getSource().getSplitConfig().setSplitColumn("ID");
        dsl.getSource().getSplitConfig().setShardCount(2);

        MigMappingJob job = saveJob(env.project, dsl, "1_TO_1");
        MigExecBatch b1 = batchOrchestrator.startBatch(env.project.getId(), Collections.singletonList(job.getId()), false);
        Assertions.assertEquals("FAILED", b1.getStatus());
        MigExecJobRun jr1 = getSoleJobRun(b1.getId());
        Assertions.assertEquals("FAILED", jr1.getPostSqlStatus());
        Assertions.assertNotNull(jr1.getPostSqlReportJson());

        // Mark shard 1 as FAILED (keep shard 0 SUCCESS -> hasCompletedShardsBeforeRun=true) and drop SRC_STALE so resume fails during shard execution before reaching Post-SQL
        List<MigExecShard> shards = shardMapper.selectList(
                new LambdaQueryWrapper<MigExecShard>().eq(MigExecShard::getJobRunId, jr1.getId())
                        .orderByAsc(MigExecShard::getShardIndex));
        Assertions.assertTrue(shards.size() >= 2, "Expected >=2 shards");
        shards.get(1).setStatus("FAILED");
        shardMapper.updateById(shards.get(1));
        execSql(env.srcUrl, "DROP TABLE SRC_STALE");

        MigExecBatch bResumed = batchOrchestrator.resumeBatch(b1.getId(), false);
        Assertions.assertEquals("FAILED", bResumed.getStatus());
        MigExecJobRun jrAfter = getSoleJobRun(b1.getId());

        // Expected: Stale Post-SQL failure status/report from Run 1 should be cleared when resuming before Post-SQL runs again
        Assertions.assertNull(jrAfter.getPostSqlStatus(),
                "[BUG P2-3] 仅配置 Post-SQL 的任务续跑未清空上一轮残留的 postSqlStatus=" + jrAfter.getPostSqlStatus());
    }

    /**
     * [BUG P2-4] BatchOrchestrator.java:2247-2375 & 2622-2636
     * 多条 Pre-SQL 部分失败（步骤 1 已 COMMIT、步骤 2 FAIL_JOB）后续跑，
     * 因 shouldSkipPreSqlOnResume 仅做整阶段二元判定，续跑会重跑已提交的步骤 1，导致非幂等步骤重复生效。
     */
    @Test
    void test17_bugP2_multiStepPreSqlPartialFailureResumeShouldNotReRunCommittedStep1() throws Exception {
        TestEnv env = createIsolatedEnv("bug_p2_partial_pre");
        execSql(env.srcUrl,
                "CREATE TABLE SRC_MP (ID BIGINT PRIMARY KEY, NAME VARCHAR(64), STATUS VARCHAR(16))",
                "INSERT INTO SRC_MP VALUES (1, 'A', 'OK')");
        execSql(env.tgtUrl,
                "CREATE TABLE TGT_MP (ID BIGINT PRIMARY KEY, NAME VARCHAR(64), STATUS VARCHAR(16))",
                "CREATE TABLE MP_CNT (ID INT PRIMARY KEY, CNT INT)",
                "INSERT INTO MP_CNT VALUES (1, 0)");

        MappingJobDsl dsl = buildSimpleDsl("JOB_MP", "SRC_MP", "TGT_MP", Arrays.asList(
                sqlStep("pre-s1", "迁前步骤1递增", "PRE",
                        "UPDATE MP_CNT SET CNT = CNT + 1 WHERE ID = 1", "FAIL_JOB", false, true),
                sqlStep("pre-s2", "迁前步骤2晚建表", "PRE",
                        "UPDATE MP_LATE SET V = 1 WHERE ID = 1", "FAIL_JOB", false, true)
        ));
        MigMappingJob job = saveJob(env.project, dsl, "1_TO_1");

        // Run 1: Step 1 commits (CNT=1), Step 2 fails (MP_LATE missing)
        MigExecBatch b1 = batchOrchestrator.startBatch(env.project.getId(), Collections.singletonList(job.getId()), false);
        Assertions.assertEquals("FAILED", b1.getStatus());
        Assertions.assertEquals(1L, queryLong(env.tgtUrl, "SELECT CNT FROM MP_CNT WHERE ID = 1"));

        // Fix MP_LATE and resume
        execSql(env.tgtUrl,
                "CREATE TABLE MP_LATE (ID INT PRIMARY KEY, V INT)",
                "INSERT INTO MP_LATE VALUES (1, 0)");
        MigExecBatch b2 = batchOrchestrator.resumeBatch(b1.getId(), false);
        Assertions.assertEquals("SUCCESS", b2.getStatus());

        // Expected: Step 1 already committed in Run 1 -> CNT should be 1, not 2
        Assertions.assertEquals(1L, queryLong(env.tgtUrl, "SELECT CNT FROM MP_CNT WHERE ID = 1"),
                "[BUG P2-4] 多条 Pre-SQL 部分失败续跑重复执行了已 COMMIT 的步骤 1");
    }

    /**
     * [BUG P2-5] PostSqlExecutor.java:836 vs SourceSqlBuilder.java:1066-1069
     * validateIdentifierPlaceholder 显式允许 '#'（兼容 Oracle/DM8 合法表名如 T_ORDER#1），
     * 但渲染后二次调用 validateStatic -> stripSqlLiteralsAndComments 无条件将所有 '#' 拦截为注释语法。
     */
    @Test
    void test18_bugP2_hashInTargetTableIdentifierPlaceholderConsistency() {
        String tpl = "DELETE FROM ${targetTable} WHERE ID = -1";
        String rendered = PostSqlExecutor.renderPlaceholders(tpl, "PUBLIC", "T_ORDER#1", "B001");
        Assertions.assertEquals("DELETE FROM T_ORDER#1 WHERE ID = -1", rendered);

        PostSqlExecutor.PostSqlValidateResult res = postSqlExecutor.validate(
                null, null, "PUBLIC", "T_ORDER#1", tpl);
        Assertions.assertTrue(res.isValid(),
                "[BUG P2-5] validateIdentifierPlaceholder 放行 '#' 但二次 validateStatic 拒绝: " + res.getError());
    }

    /**
     * [BUG P1-UI] 续跑恢复并收敛为 SUCCESS 后，数据库中的旧 errorMsg 必须被显式清零为 null，
     * 防止前端任务卡片残留上一轮的红色报错横幅。
     */
    @Test
    void test19_resumeSuccessMustClearStaleErrorMsgInDatabase() throws Exception {
        TestEnv env = createIsolatedEnv("clear_err_on_resume");
        execSql(env.srcUrl,
                "CREATE TABLE SRC_CLR (ID BIGINT PRIMARY KEY, NAME VARCHAR(64), STATUS VARCHAR(16))",
                "INSERT INTO SRC_CLR VALUES (1, 'A', 'OK')");
        execSql(env.tgtUrl,
                "CREATE TABLE TGT_CLR (ID BIGINT PRIMARY KEY, NAME VARCHAR(64), STATUS VARCHAR(16))");

        MappingJobDsl dsl = buildSimpleDsl("JOB_CLR", "SRC_CLR", "TGT_CLR", Arrays.asList(
                sqlStep("post-clr", "依赖晚建表", "POST",
                        "UPDATE CLR_LATE SET V = 1 WHERE ID = 1", "FAIL_JOB", false, true)
        ));
        MigMappingJob job = saveJob(env.project, dsl, "1_TO_1");

        MigExecBatch b1 = batchOrchestrator.startBatch(env.project.getId(), Collections.singletonList(job.getId()), false);
        Assertions.assertEquals("FAILED", b1.getStatus());
        MigExecJobRun jrFailed = getSoleJobRun(b1.getId());
        Assertions.assertNotNull(jrFailed.getErrorMsg());

        execSql(env.tgtUrl,
                "CREATE TABLE CLR_LATE (ID INT PRIMARY KEY, V INT)",
                "INSERT INTO CLR_LATE VALUES (1, 0)");
        MigExecBatch b2 = batchOrchestrator.resumeBatch(b1.getId(), false);
        Assertions.assertEquals("SUCCESS", b2.getStatus());

        MigExecJobRun jrSuccess = getSoleJobRun(b1.getId());
        Assertions.assertEquals("SUCCESS", jrSuccess.getStatus());
        Assertions.assertNull(jrSuccess.getErrorMsg(),
                "续跑收敛为 SUCCESS 后数据库中 errorMsg 必须清零为 null，实际: " + jrSuccess.getErrorMsg());
    }
}
