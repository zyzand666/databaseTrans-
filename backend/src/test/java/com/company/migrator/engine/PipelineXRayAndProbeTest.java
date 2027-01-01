package com.company.migrator.engine;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.company.migrator.common.SnowflakeIdGenerator;
import com.company.migrator.config.MetaStoreSchemaInitializer;
import com.company.migrator.config.MigratorProperties;
import com.company.migrator.config.WorkDirManager;
import com.company.migrator.datasource.DynamicDataSourceManager;
import com.company.migrator.dto.dsl.MappingJobDsl;
import com.company.migrator.entity.MigDatasource;
import com.company.migrator.entity.MigExecBatch;
import com.company.migrator.entity.MigExecJobRun;
import com.company.migrator.entity.MigExecShard;
import com.company.migrator.entity.MigMappingJob;
import com.company.migrator.entity.MigProject;
import com.company.migrator.mapper.MigDatasourceMapper;
import com.company.migrator.mapper.MigDirtyRecordMapper;
import com.company.migrator.mapper.MigExecBatchMapper;
import com.company.migrator.mapper.MigExecJobRunMapper;
import com.company.migrator.mapper.MigExecShardMapper;
import com.company.migrator.mapper.MigJobWatermarkMapper;
import com.company.migrator.mapper.MigMappingJobMapper;
import com.company.migrator.mapper.MigProjectMapper;
import com.company.migrator.service.AuditLogService;
import com.company.migrator.service.DictService;
import com.company.migrator.service.MetadataService;
import com.company.migrator.service.PipelineProbeService;
import com.company.migrator.spi.DbDialect;
import com.company.migrator.spi.DialectRegistry;
import com.company.migrator.spi.impl.generic.H2Dialect;
import com.company.migrator.spi.model.ColumnMeta;
import com.company.migrator.spi.model.ShardSpec;
import com.company.migrator.spi.model.TableMeta;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;

/**
 * 方案 B（端到端流水线 5 段瓶颈 X 光机 & 10 秒链路极限探针）综合单测与 H2 集成测试。
 */
public class PipelineXRayAndProbeTest {

    private static final ObjectMapper OM = new ObjectMapper();

    // =========================================================================
    // 1. V8 增量建表脚本多方言生成 & V1 基线冻结校验 & H2 幂等升级
    // =========================================================================

    @Test
    void testV8IncrementalDdlAcrossDialectsAndV1Freeze() throws Exception {
        String[] dialects = new String[]{"DM8", "OPENGAUSS", "POSTGRESQL", "MYSQL", "ORACLE", "H2"};
        for (String dt : dialects) {
            String script = MetaStoreSchemaInitializer.generateFullDdlScript(dt, "MIG_TEST");
            int part2Idx = script.indexOf("PART 2:");
            Assertions.assertTrue(part2Idx > 0, "PART 2 missing for dialect " + dt);

            String part1 = script.substring(0, part2Idx);
            String part2 = script.substring(part2Idx);

            // V1 baseline freeze: profile_json MUST NOT appear in PART 1 CREATE TABLE statements
            Assertions.assertFalse(part1.toLowerCase().contains("profile_json"),
                    "V1 baseline must remain frozen and not contain profile_json for " + dt);

            // PART 2 V8 incremental migrations must add profile_json to both tables
            Assertions.assertTrue(part2.contains("增量版本 V8"), "V8 section missing for " + dt);
            Assertions.assertTrue(part2.toLowerCase().contains("migzyz_exec_job_run")
                    && part2.toLowerCase().contains("profile_json"),
                    "V8 job_run profile_json missing for " + dt);
            Assertions.assertTrue(part2.toLowerCase().contains("migzyz_exec_shard")
                    && part2.toLowerCase().contains("profile_json"),
                    "V8 shard profile_json missing for " + dt);

            if ("DM8".equals(dt) || "ORACLE".equals(dt)) {
                Assertions.assertTrue(part2.contains("ADD profile_json CLOB"), "Expected CLOB for " + dt);
            } else if ("MYSQL".equals(dt)) {
                Assertions.assertTrue(part2.contains("ADD COLUMN profile_json LONGTEXT"), "Expected LONGTEXT for MYSQL");
            } else if ("POSTGRESQL".equals(dt) || "H2".equals(dt)) {
                Assertions.assertTrue(part2.contains("ADD COLUMN IF NOT EXISTS profile_json TEXT"),
                        "Expected IF NOT EXISTS TEXT for " + dt);
            } else if ("OPENGAUSS".equals(dt)) {
                Assertions.assertTrue(part2.contains("ADD COLUMN profile_json TEXT"),
                        "Expected ADD COLUMN TEXT for OPENGAUSS");
            }
        }

        // Real H2 idempotent schema initialization (run twice)
        String h2Url = "jdbc:h2:mem:meta_v8_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1";
        try (Connection conn = DriverManager.getConnection(h2Url, "sa", "")) {
            MetaStoreSchemaInitializer.ensureSchema(conn, "H2", null);
            MetaStoreSchemaInitializer.ensureSchema(conn, "H2", null);

            try (Statement st = conn.createStatement()) {
                st.execute("SELECT profile_json FROM migzyz_exec_job_run WHERE 1=0");
                st.execute("SELECT profile_json FROM migzyz_exec_shard WHERE 1=0");
            }
        }
    }

    // =========================================================================
    // 2. 5 段耗时剖析与背压裁判逻辑 & 数据倾斜度校验
    // =========================================================================

    @Test
    void testBottleneckAnalyzerDiagnosisAndBackpressureReferee() {
        long ms = 1_000_000L;

        // Case A: SOURCE_READ bottleneck
        ShardPipelineWorker.ShardMetrics mRead = new ShardPipelineWorker.ShardMetrics();
        mRead.readNs.set(780 * ms);
        mRead.transformNs.set(100 * ms);
        mRead.writeExecNs.set(90 * ms);
        mRead.commitNs.set(30 * ms);
        mRead.readStarveNs.set(620 * ms);
        mRead.wallClockNs.set(850 * ms);
        PipelineBottleneckAnalyzer.PipelineProfileSummary pRead = PipelineBottleneckAnalyzer.fromShard(mRead);
        Assertions.assertEquals("SOURCE_READ", pRead.getPrimaryBottleneck());
        Assertions.assertEquals("源库读取瓶颈", pRead.getBottleneckLabel());
        assertPctsSumTo100(pRead);
        Assertions.assertFalse(pRead.getPrescriptions().isEmpty());

        // Case B: LOOKUP bottleneck
        ShardPipelineWorker.ShardMetrics mLookup = new ShardPipelineWorker.ShardMetrics();
        mLookup.readNs.set(100 * ms);
        mLookup.lookupNs.set(650 * ms);
        mLookup.transformNs.set(120 * ms);
        mLookup.writeExecNs.set(100 * ms);
        mLookup.commitNs.set(30 * ms);
        mLookup.wallClockNs.set(900 * ms);
        PipelineBottleneckAnalyzer.PipelineProfileSummary pLookup = PipelineBottleneckAnalyzer.fromShard(mLookup);
        Assertions.assertEquals("LOOKUP", pLookup.getPrimaryBottleneck());
        Assertions.assertEquals("跨库反查瓶颈", pLookup.getBottleneckLabel());
        assertPctsSumTo100(pLookup);

        // Case C: TRANSFORM bottleneck
        ShardPipelineWorker.ShardMetrics mTrans = new ShardPipelineWorker.ShardMetrics();
        mTrans.readNs.set(120 * ms);
        mTrans.transformNs.set(700 * ms);
        mTrans.writeExecNs.set(130 * ms);
        mTrans.commitNs.set(50 * ms);
        mTrans.wallClockNs.set(800 * ms);
        PipelineBottleneckAnalyzer.PipelineProfileSummary pTrans = PipelineBottleneckAnalyzer.fromShard(mTrans);
        Assertions.assertEquals("TRANSFORM", pTrans.getPrimaryBottleneck());
        Assertions.assertEquals("规则转换瓶颈", pTrans.getBottleneckLabel());
        assertPctsSumTo100(pTrans);

        // Case D: TARGET_WRITE bottleneck
        ShardPipelineWorker.ShardMetrics mWrite = new ShardPipelineWorker.ShardMetrics();
        mWrite.readNs.set(120 * ms);
        mWrite.transformNs.set(130 * ms);
        mWrite.writeExecNs.set(680 * ms);
        mWrite.commitNs.set(70 * ms);
        mWrite.writeBackpressureNs.set(520 * ms);
        mWrite.wallClockNs.set(820 * ms);
        PipelineBottleneckAnalyzer.PipelineProfileSummary pWrite = PipelineBottleneckAnalyzer.fromShard(mWrite);
        Assertions.assertEquals("TARGET_WRITE", pWrite.getPrimaryBottleneck());
        Assertions.assertEquals("目标写入瓶颈", pWrite.getBottleneckLabel());
        assertPctsSumTo100(pWrite);

        // Case E: TARGET_COMMIT bottleneck
        ShardPipelineWorker.ShardMetrics mCommit = new ShardPipelineWorker.ShardMetrics();
        mCommit.readNs.set(100 * ms);
        mCommit.transformNs.set(100 * ms);
        mCommit.writeExecNs.set(200 * ms);
        mCommit.commitNs.set(600 * ms);
        mCommit.wallClockNs.set(850 * ms);
        PipelineBottleneckAnalyzer.PipelineProfileSummary pCommit = PipelineBottleneckAnalyzer.fromShard(mCommit);
        Assertions.assertEquals("TARGET_COMMIT", pCommit.getPrimaryBottleneck());
        Assertions.assertEquals("事务提交瓶颈", pCommit.getBottleneckLabel());
        assertPctsSumTo100(pCommit);

        // Case F: BALANCED
        ShardPipelineWorker.ShardMetrics mBal = new ShardPipelineWorker.ShardMetrics();
        mBal.readNs.set(260 * ms);
        mBal.transformNs.set(250 * ms);
        mBal.writeExecNs.set(250 * ms);
        mBal.commitNs.set(240 * ms);
        mBal.wallClockNs.set(400 * ms);
        PipelineBottleneckAnalyzer.PipelineProfileSummary pBal = PipelineBottleneckAnalyzer.fromShard(mBal);
        Assertions.assertEquals("BALANCED", pBal.getPrimaryBottleneck());
        Assertions.assertEquals("流水线均衡", pBal.getBottleneckLabel());
        assertPctsSumTo100(pBal);

        // Case G: Backpressure referee overrides apparent read dominance when reader is heavily backpressured by writer
        ShardPipelineWorker.ShardMetrics mReferee = new ShardPipelineWorker.ShardMetrics();
        mReferee.readNs.set(450 * ms);
        mReferee.transformNs.set(150 * ms);
        mReferee.writeExecNs.set(320 * ms);
        mReferee.commitNs.set(80 * ms);
        mReferee.readStarveNs.set(10 * ms);
        mReferee.readerBackpressureNs.set(500 * ms);
        mReferee.writeBackpressureNs.set(300 * ms);
        mReferee.wallClockNs.set(950 * ms);
        PipelineBottleneckAnalyzer.PipelineProfileSummary pRef = PipelineBottleneckAnalyzer.fromShard(mReferee);
        Assertions.assertEquals("TARGET_WRITE", pRef.getPrimaryBottleneck());

        // Case H: Multi-shard aggregation & skewRatio detection (100ms vs 900ms -> avg 500ms -> skew 1.80)
        ShardPipelineWorker.ShardMetrics sFast = new ShardPipelineWorker.ShardMetrics();
        sFast.readNs.set(60 * ms);
        sFast.transformNs.set(20 * ms);
        sFast.writeExecNs.set(15 * ms);
        sFast.commitNs.set(5 * ms);
        sFast.wallClockNs.set(100 * ms);

        ShardPipelineWorker.ShardMetrics sSlow = new ShardPipelineWorker.ShardMetrics();
        sSlow.readNs.set(540 * ms);
        sSlow.transformNs.set(180 * ms);
        sSlow.writeExecNs.set(135 * ms);
        sSlow.commitNs.set(45 * ms);
        sSlow.wallClockNs.set(900 * ms);

        PipelineBottleneckAnalyzer.PipelineProfileSummary agg =
                PipelineBottleneckAnalyzer.aggregateShards(Arrays.asList(sFast, sSlow));
        Assertions.assertEquals(2, agg.getShardCount());
        Assertions.assertEquals(900L, agg.getWallClockMs());
        Assertions.assertNotNull(agg.getSkewRatio());
        Assertions.assertEquals(1.8, agg.getSkewRatio().doubleValue(), 0.01);
        Assertions.assertTrue(agg.getSummary().contains("倾斜"), "Summary should mention skew when skewRatio >= 1.8");

        PipelineBottleneckAnalyzer.PipelineProfileSummary aggFromSummaries =
                PipelineBottleneckAnalyzer.aggregateSummaries(Arrays.asList(
                        PipelineBottleneckAnalyzer.fromShard(sFast),
                        PipelineBottleneckAnalyzer.fromShard(sSlow)));
        Assertions.assertEquals(2, aggFromSummaries.getShardCount());
        Assertions.assertEquals(1.8, aggFromSummaries.getSkewRatio().doubleValue(), 0.01);
    }

    // =========================================================================
    // 3. 真实 H2 端到端分片执行 & BatchOrchestrator profileJson 落库校验
    // =========================================================================

    @Test
    void testEndToEndH2ShardAndBatchOrchestratorProfilePersistence(@TempDir Path tempDir) throws Exception {
        String dbName = "xray_e2e_" + UUID.randomUUID().toString().replace("-", "");
        String jdbcUrl = "jdbc:h2:mem:" + dbName + ";MODE=MYSQL;DB_CLOSE_DELAY=-1";
        int totalRows = 2_000;
        setupSourceAndTargetTables(jdbcUrl, totalRows);

        MappingJobDsl dsl = buildSimpleMappingDsl("SRC_ORDERS", "TGT_ORDERS");
        H2Dialect h2Dialect = new H2Dialect();

        // 3a. Direct ShardPipelineWorker run with async writer
        ExecutorService readerExec = Executors.newFixedThreadPool(2);
        ExecutorService writerExec = Executors.newFixedThreadPool(2);
        try (Connection srcConn = DriverManager.getConnection(jdbcUrl, "sa", "");
             Connection tgtConn = DriverManager.getConnection(jdbcUrl, "sa", "")) {
            SourceSqlBuilder.CompiledSourceSql compiled = SourceSqlBuilder.build(
                    dsl, "PUBLIC", srcConn, h2Dialect.metadataInspector(), h2Dialect.sqlQuoter(),
                    new TransformEngine(new SnowflakeIdGenerator(1L)), true, false);
            TableMeta tgtMeta = h2Dialect.metadataInspector().inspectTable(tgtConn, "PUBLIC", "TGT_ORDERS");
            Map<String, List<ColumnMeta>> tgtCols = Collections.singletonMap("t_orders", tgtMeta.getColumns());

            ShardSpec spec = new ShardSpec();
            spec.setShardIndex(0);
            spec.setStrategy("SINGLE_STREAM");

            ShardPipelineWorker worker = new ShardPipelineWorker();
            ShardPipelineWorker.PipelineOptions opts = new ShardPipelineWorker.PipelineOptions();
            opts.setEnableAsyncWriter(true);
            opts.setWriterExecutor(writerExec);
            opts.setCommitBatchCount(1);

            DirtyRecordSink dirtySink = new DirtyRecordSink(
                    1L, "B_TEST", 1L, 1L, 100, 0.5,
                    Mockito.mock(MigDirtyRecordMapper.class),
                    new WorkDirManager(new MigratorProperties()),
                    OM, Collections.<String, List<ColumnMeta>>emptyMap(),
                    new AtomicInteger(0), new AtomicLong(0L));

            TransformEngine.TransformContext tCtx = new TransformEngine.TransformContext(
                    new SequenceBlockAllocator().newShardSequenceView(),
                    Collections.<String, Map<String, String>>emptyMap(), null);

            ShardPipelineWorker.ShardMetrics m = worker.runShard(
                    srcConn, tgtConn, h2Dialect, h2Dialect, compiled, spec, dsl,
                    "PUBLIC", tgtCols, new TransformEngine(new SnowflakeIdGenerator(1L)),
                    tCtx, dirtySink, readerExec, new AtomicBoolean(false), new AtomicBoolean(false),
                    500, 8, new AtomicLong(0), new AtomicLong(0), new AtomicLong(0), opts);

            Assertions.assertEquals(totalRows, m.readRows.get());
            Assertions.assertEquals(totalRows, m.writeRows.get());
            Assertions.assertEquals(0L, m.dirtyRows.get());
            Assertions.assertTrue(m.readNs.get() > 0L, "readNs must be > 0");
            Assertions.assertTrue(m.transformNs.get() > 0L, "transformNs must be > 0");
            Assertions.assertTrue(m.writeExecNs.get() + m.commitNs.get() > 0L, "write+commit Ns must be > 0");
            Assertions.assertTrue(m.wallClockNs.get() > 0L, "wallClockNs must be > 0");

            PipelineBottleneckAnalyzer.PipelineProfileSummary summary = PipelineBottleneckAnalyzer.fromShard(m);
            assertPctsSumTo100(summary);
            Assertions.assertNotNull(summary.getPrimaryBottleneck());
            Assertions.assertNotNull(summary.getBottleneckLabel());
        } finally {
            readerExec.shutdownNow();
            writerExec.shutdownNow();
        }

        // 3b. Full BatchOrchestrator run verifying shard.profileJson & jobRun.profileJson persistence
        try (Connection c = DriverManager.getConnection(jdbcUrl, "sa", "");
             Statement st = c.createStatement()) {
            st.execute("TRUNCATE TABLE TGT_ORDERS");
        }
        verifyOrchestratorPersistsProfileJson(jdbcUrl, dsl, totalRows, tempDir);
    }

    private void verifyOrchestratorPersistsProfileJson(
            String jdbcUrl, MappingJobDsl dsl, int expectedRows, Path tempDir) throws Exception {
        MapperBuilderAssistant mba = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(mba, MigExecJobRun.class);
        TableInfoHelper.initTableInfo(mba, MigExecShard.class);
        TableInfoHelper.initTableInfo(mba, MigMappingJob.class);
        TableInfoHelper.initTableInfo(mba, MigExecBatch.class);
        MigProject project = new MigProject();
        project.setId(101L);
        project.setProjectCode("PRJ_XRAY");
        project.setName("XRay Test Project");
        project.setSourceDsId(201L);
        project.setSourceSchema("PUBLIC");
        project.setTargetDsId(202L);
        project.setTargetSchema("PUBLIC");

        MigDatasource srcDs = new MigDatasource();
        srcDs.setId(201L);
        srcDs.setName("H2_SRC");
        srcDs.setDbType("H2");
        srcDs.setJdbcUrl(jdbcUrl);

        MigDatasource tgtDs = new MigDatasource();
        tgtDs.setId(202L);
        tgtDs.setName("H2_TGT");
        tgtDs.setDbType("H2");
        tgtDs.setJdbcUrl(jdbcUrl);

        MigMappingJob job = new MigMappingJob();
        job.setId(301L);
        job.setProjectId(101L);
        job.setJobCode("JOB_XRAY_ORDERS");
        job.setJobName("Orders XRay Job");
        job.setMappingType("1:1");
        job.setEnabled(1);
        job.setDslJson(OM.writeValueAsString(dsl));

        MigProjectMapper projectMapper = Mockito.mock(MigProjectMapper.class);
        MigDatasourceMapper dsMapper = Mockito.mock(MigDatasourceMapper.class);
        MigMappingJobMapper jobMapper = Mockito.mock(MigMappingJobMapper.class);
        MigExecBatchMapper batchMapper = Mockito.mock(MigExecBatchMapper.class);
        MigExecJobRunMapper jobRunMapper = Mockito.mock(MigExecJobRunMapper.class);
        MigExecShardMapper shardMapper = Mockito.mock(MigExecShardMapper.class);
        MigDirtyRecordMapper dirtyMapper = Mockito.mock(MigDirtyRecordMapper.class);
        MigJobWatermarkMapper watermarkMapper = Mockito.mock(MigJobWatermarkMapper.class);
        DynamicDataSourceManager dsManager = Mockito.mock(DynamicDataSourceManager.class);
        DictService dictService = Mockito.mock(DictService.class);
        MetadataService metadataService = Mockito.mock(MetadataService.class);
        PostSqlExecutor postSqlExecutor = Mockito.mock(PostSqlExecutor.class);

        final Map<Long, MigExecBatch> batchStore = new LinkedHashMap<Long, MigExecBatch>();
        final Map<Long, MigExecJobRun> jobRunStore = new LinkedHashMap<Long, MigExecJobRun>();
        final Map<Long, MigExecShard> shardStore = new LinkedHashMap<Long, MigExecShard>();
        final AtomicLong idSeq = new AtomicLong(1000L);

        Mockito.when(projectMapper.selectById(101L)).thenReturn(project);
        Mockito.when(dsMapper.selectById(201L)).thenReturn(srcDs);
        Mockito.when(dsMapper.selectById(202L)).thenReturn(tgtDs);
        Mockito.when(jobMapper.selectList(ArgumentMatchers.any())).thenReturn(Collections.singletonList(job));
        Mockito.when(dictService.listDictCodesUpper(101L)).thenReturn(Collections.<String>emptySet());
        Mockito.when(dictService.listGroups(101L)).thenReturn(Collections.<DictService.DictGroupVo>emptyList());
        Mockito.when(dictService.loadProjectDicts(101L)).thenReturn(Collections.<String, Map<String, String>>emptyMap());
        Mockito.when(dsManager.getConfiguredDynamicMaxPoolSize()).thenReturn(20);
        Mockito.when(dsManager.getConnection(ArgumentMatchers.any(MigDatasource.class))).thenAnswer(inv ->
                DriverManager.getConnection(jdbcUrl, "sa", ""));

        Mockito.when(batchMapper.insert(ArgumentMatchers.any(MigExecBatch.class))).thenAnswer(inv -> {
            MigExecBatch b = inv.getArgument(0);
            if (b.getId() == null) b.setId(idSeq.incrementAndGet());
            batchStore.put(b.getId(), b);
            return 1;
        });
        Mockito.when(batchMapper.selectById(ArgumentMatchers.any())).thenAnswer(inv -> batchStore.get(inv.getArgument(0)));
        Mockito.when(batchMapper.updateById(ArgumentMatchers.any(MigExecBatch.class))).thenAnswer(inv -> {
            MigExecBatch b = inv.getArgument(0);
            batchStore.put(b.getId(), b);
            return 1;
        });

        Mockito.when(jobRunMapper.insert(ArgumentMatchers.any(MigExecJobRun.class))).thenAnswer(inv -> {
            MigExecJobRun jr = inv.getArgument(0);
            if (jr.getId() == null) jr.setId(idSeq.incrementAndGet());
            jobRunStore.put(jr.getId(), jr);
            return 1;
        });
        Mockito.when(jobRunMapper.updateById(ArgumentMatchers.any(MigExecJobRun.class))).thenAnswer(inv -> {
            MigExecJobRun jr = inv.getArgument(0);
            jobRunStore.put(jr.getId(), jr);
            return 1;
        });
        Mockito.when(jobRunMapper.selectList(ArgumentMatchers.any())).thenAnswer(inv ->
                new ArrayList<MigExecJobRun>(jobRunStore.values()));

        Mockito.when(shardMapper.insert(ArgumentMatchers.any(MigExecShard.class))).thenAnswer(inv -> {
            MigExecShard sh = inv.getArgument(0);
            if (sh.getId() == null) sh.setId(idSeq.incrementAndGet());
            shardStore.put(sh.getId(), sh);
            return 1;
        });
        Mockito.when(shardMapper.updateById(ArgumentMatchers.any(MigExecShard.class))).thenAnswer(inv -> {
            MigExecShard sh = inv.getArgument(0);
            shardStore.put(sh.getId(), sh);
            return 1;
        });
        Mockito.when(shardMapper.selectList(ArgumentMatchers.any())).thenAnswer(inv ->
                new ArrayList<MigExecShard>(shardStore.values()));

        H2Dialect h2Dialect = new H2Dialect();
        DialectRegistry registry = new DialectRegistry(Collections.<DbDialect>singletonList(h2Dialect));
        MigratorProperties props = new MigratorProperties();
        props.setWorkDir(tempDir.toAbsolutePath().toString());
        props.setEnableAsyncWriter(true);
        WorkDirManager workDirManager = new WorkDirManager(props);

        ExecutorService jobExec = Executors.newFixedThreadPool(2);
        ExecutorService taskExec = Executors.newFixedThreadPool(2);
        ExecutorService shardExec = Executors.newFixedThreadPool(2);
        ExecutorService readerExec = Executors.newFixedThreadPool(2);
        ExecutorService writerExec = Executors.newFixedThreadPool(2);
        try {
            BatchOrchestrator orchestrator = new BatchOrchestrator(
                    projectMapper, dsMapper, jobMapper, batchMapper, jobRunMapper, shardMapper,
                    dirtyMapper, watermarkMapper, dsManager, registry, dictService, metadataService,
                    workDirManager, props, OM, new SnowflakeIdGenerator(1L), postSqlExecutor,
                    jobExec, taskExec, shardExec, readerExec, writerExec);

            MigExecBatch batch = orchestrator.startBatch(101L, Collections.singletonList(301L), false);
            Assertions.assertEquals("SUCCESS", batch.getStatus());
            Assertions.assertEquals(expectedRows, batch.getTotalWrite().intValue());

            Assertions.assertFalse(shardStore.isEmpty());
            for (MigExecShard sh : shardStore.values()) {
                Assertions.assertEquals("SUCCESS", sh.getStatus());
                Assertions.assertNotNull(sh.getProfileJson(), "Shard profileJson must be persisted");
                PipelineBottleneckAnalyzer.PipelineProfileSummary sp =
                        OM.readValue(sh.getProfileJson(), PipelineBottleneckAnalyzer.PipelineProfileSummary.class);
                Assertions.assertEquals(1, sp.getShardCount());
                assertPctsSumTo100(sp);
            }

            Assertions.assertEquals(1, jobRunStore.size());
            MigExecJobRun jr = jobRunStore.values().iterator().next();
            Assertions.assertNotNull(jr.getProfileJson(), "JobRun profileJson must be persisted");
            PipelineBottleneckAnalyzer.PipelineProfileSummary jp =
                    OM.readValue(jr.getProfileJson(), PipelineBottleneckAnalyzer.PipelineProfileSummary.class);
            Assertions.assertEquals(shardStore.size(), jp.getShardCount());
            assertPctsSumTo100(jp);

            // LiveBatchMetrics also carries jobRunProfiles for completed batch
            BatchOrchestrator.LiveBatchMetrics live = orchestrator.getLiveMetrics(batch);
            Assertions.assertNotNull(live.getJobRunProfiles());
            Assertions.assertTrue(live.getJobRunProfiles().containsKey(String.valueOf(jr.getId())));
        } finally {
            jobExec.shutdownNow();
            taskExec.shutdownNow();
            shardExec.shutdownNow();
            readerExec.shutdownNow();
            writerExec.shutdownNow();
        }
    }

    // =========================================================================
    // 4. PipelineProbeService 3 阶段探针 + 目标表 100% 零落库回滚校验 + 冲突降级
    // =========================================================================

    @Test
    void testPipelineProbeThreePhasesZeroPersistenceAndConflictFallback() throws Exception {
        String dbName = "xray_probe_" + UUID.randomUUID().toString().replace("-", "");
        String jdbcUrl = "jdbc:h2:mem:" + dbName + ";MODE=MYSQL;DB_CLOSE_DELAY=-1";
        int totalRows = 1_500;
        setupSourceAndTargetTables(jdbcUrl, totalRows);

        MappingJobDsl dsl = buildSimpleMappingDsl("SRC_ORDERS", "TGT_ORDERS");

        MigProject project = new MigProject();
        project.setId(501L);
        project.setProjectCode("PRJ_PROBE");
        project.setName("Probe Project");
        project.setSourceDsId(601L);
        project.setSourceSchema("PUBLIC");
        project.setTargetDsId(602L);
        project.setTargetSchema("PUBLIC");

        MigDatasource srcDs = new MigDatasource();
        srcDs.setId(601L);
        srcDs.setDbType("H2");
        srcDs.setJdbcUrl(jdbcUrl);

        MigDatasource tgtDs = new MigDatasource();
        tgtDs.setId(602L);
        tgtDs.setDbType("H2");
        tgtDs.setJdbcUrl(jdbcUrl);

        MigMappingJob job = new MigMappingJob();
        job.setId(701L);
        job.setProjectId(501L);
        job.setJobCode("JOB_PROBE_ORDERS");
        job.setJobName("Orders Probe Job");
        job.setDeleted(0);
        job.setDslJson(OM.writeValueAsString(dsl));

        MigMappingJobMapper jobMapper = Mockito.mock(MigMappingJobMapper.class);
        MigProjectMapper projectMapper = Mockito.mock(MigProjectMapper.class);
        MigDatasourceMapper dsMapper = Mockito.mock(MigDatasourceMapper.class);
        DynamicDataSourceManager dsManager = Mockito.mock(DynamicDataSourceManager.class);
        MetadataService metadataService = Mockito.mock(MetadataService.class);
        DictService dictService = Mockito.mock(DictService.class);
        AuditLogService auditLogService = Mockito.mock(AuditLogService.class);

        Mockito.when(jobMapper.selectById(701L)).thenReturn(job);
        Mockito.when(projectMapper.selectById(501L)).thenReturn(project);
        Mockito.when(dsMapper.selectById(601L)).thenReturn(srcDs);
        Mockito.when(dsMapper.selectById(602L)).thenReturn(tgtDs);
        Mockito.when(dictService.loadProjectDicts(501L)).thenReturn(Collections.<String, Map<String, String>>emptyMap());
        Mockito.when(dsManager.getConnection(ArgumentMatchers.any(MigDatasource.class))).thenAnswer(inv ->
                DriverManager.getConnection(jdbcUrl, "sa", ""));

        H2Dialect h2Dialect = new H2Dialect();
        DialectRegistry registry = new DialectRegistry(Collections.<DbDialect>singletonList(h2Dialect));
        MigratorProperties props = new MigratorProperties();

        PipelineProbeService probeService = new PipelineProbeService(
                jobMapper, projectMapper, dsMapper, dsManager, registry,
                metadataService, dictService, auditLogService, props, OM, new SnowflakeIdGenerator(1L));

        // 4a. Happy path: 3 phases all OK, target table MUST still have 0 rows after probe!
        PipelineProbeService.PipelineProbeRequest req = new PipelineProbeService.PipelineProbeRequest();
        req.setSampleRows(5_000);
        req.setTestTargetWrite(Boolean.TRUE);
        req.setTargetWriteRows(1_500);

        PipelineProbeService.PipelineProbeResult res = probeService.probeJob(701L, req);
        Assertions.assertEquals(Long.valueOf(701L), res.getJobId());
        Assertions.assertEquals("JOB_PROBE_ORDERS", res.getJobCode());
        Assertions.assertEquals("OK", res.getSourceRead().getStatus());
        Assertions.assertEquals(totalRows, res.getSourceRead().getSampleRows());
        Assertions.assertTrue(res.getSourceRead().getRowsPerSec() > 0.0);
        Assertions.assertTrue(res.getSourceRead().getEstimatedMbPerSec() > 0.0);

        Assertions.assertEquals("OK", res.getTransform().getStatus());
        Assertions.assertEquals(totalRows, res.getTransform().getSampleRows());
        Assertions.assertTrue(res.getTransform().getRowsPerSec() > 0.0);
        Assertions.assertTrue(res.getTransform().isZeroAviatorFastPath());
        Assertions.assertFalse(res.getTransform().isHasLookups());

        Assertions.assertEquals("OK", res.getTargetWrite().getStatus());
        Assertions.assertEquals(totalRows, res.getTargetWrite().getSampleRows());
        Assertions.assertTrue(res.getTargetWrite().getRowsPerSec() > 0.0);
        Assertions.assertTrue(res.getTargetWrite().isRolledBack(), "Phase 3 MUST report rolledBack=true");

        Assertions.assertEquals(Long.valueOf(totalRows), res.getEstimatedSourceTotalRows());
        Assertions.assertNotNull(res.getBottleneckPhase());
        Assertions.assertNotNull(res.getDiagnosis());
        Assertions.assertFalse(res.getPrescriptions().isEmpty());
        Assertions.assertTrue(res.getRecommendedShards() != null && res.getRecommendedShards().intValue() >= 1);

        // Verify 100% zero-commit rollback on a fresh JDBC connection
        Assertions.assertEquals(0L, queryRowCount(jdbcUrl, "TGT_ORDERS"),
                "Target table MUST have 0 committed rows after pipeline probe rollback!");

        Mockito.verify(auditLogService, Mockito.times(1)).recordSuccess(
                ArgumentMatchers.eq("JOB"),
                ArgumentMatchers.eq("PIPELINE_PROBE"),
                ArgumentMatchers.eq("JOB_PROBE_ORDERS"),
                ArgumentMatchers.eq(501L),
                ArgumentMatchers.anyString());

        // 4b. Conflict fallback path: pre-insert ID=1 into target table to trigger PK unique violation
        try (Connection c = DriverManager.getConnection(jdbcUrl, "sa", "");
             Statement st = c.createStatement()) {
            st.execute("INSERT INTO TGT_ORDERS (ID, ORDER_NO, AMOUNT) VALUES (1, 'EXISTING', 99)");
        }
        Assertions.assertEquals(1L, queryRowCount(jdbcUrl, "TGT_ORDERS"));

        PipelineProbeService.PipelineProbeResult fallbackRes = probeService.probeJob(701L, req);
        Assertions.assertEquals("OK", fallbackRes.getSourceRead().getStatus());
        Assertions.assertEquals("OK", fallbackRes.getTransform().getStatus());
        Assertions.assertEquals("FALLBACK", fallbackRes.getTargetWrite().getStatus());
        Assertions.assertTrue(fallbackRes.getTargetWrite().isRolledBack());
        Assertions.assertEquals("RTT_ONLY_FALLBACK", fallbackRes.getTargetWrite().getWriteModeTested());
        Assertions.assertNotNull(fallbackRes.getTargetWrite().getMessage());
        Assertions.assertEquals(1L, queryRowCount(jdbcUrl, "TGT_ORDERS"),
                "Target table row count MUST remain unchanged (1) after fallback rollback!");
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    private static void setupSourceAndTargetTables(String jdbcUrl, int rows) throws Exception {
        try (Connection c = DriverManager.getConnection(jdbcUrl, "sa", "");
             Statement st = c.createStatement()) {
            st.execute("CREATE TABLE SRC_ORDERS (ID BIGINT PRIMARY KEY, ORDER_NO VARCHAR(64), AMOUNT BIGINT)");
            st.execute("CREATE TABLE TGT_ORDERS (ID BIGINT PRIMARY KEY, ORDER_NO VARCHAR(64), AMOUNT BIGINT)");
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO SRC_ORDERS (ID, ORDER_NO, AMOUNT) VALUES (?, ?, ?)")) {
                for (int i = 1; i <= rows; i++) {
                    ps.setLong(1, i);
                    ps.setString(2, "ORD_" + i);
                    ps.setLong(3, i * 10L);
                    ps.addBatch();
                    if (i % 500 == 0) {
                        ps.executeBatch();
                    }
                }
                ps.executeBatch();
            }
        }
    }

    private static long queryRowCount(String jdbcUrl, String table) throws Exception {
        try (Connection c = DriverManager.getConnection(jdbcUrl, "sa", "");
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + table)) {
            return rs.next() ? rs.getLong(1) : -1L;
        }
    }

    private static MappingJobDsl buildSimpleMappingDsl(String srcTable, String tgtTable) {
        MappingJobDsl dsl = new MappingJobDsl();
        MappingJobDsl.SourceSpec src = new MappingJobDsl.SourceSpec();
        src.setMode("SINGLE");
        MappingJobDsl.TableRef base = new MappingJobDsl.TableRef();
        base.setSchema("PUBLIC");
        base.setTable(srcTable);
        base.setAlias("t0");
        base.setPkColumns(Collections.singletonList("ID"));
        src.setBaseTable(base);
        MappingJobDsl.SplitConfigSpec splitCfg = new MappingJobDsl.SplitConfigSpec();
        splitCfg.setStrategy("SINGLE_STREAM");
        splitCfg.setShardCount(1);
        src.setSplitConfig(splitCfg);
        dsl.setSource(src);

        MappingJobDsl.TargetTableSpec target = new MappingJobDsl.TargetTableSpec();
        target.setTargetId("t_orders");
        target.setSchema("PUBLIC");
        target.setTable(tgtTable);
        MappingJobDsl.WriteStrategySpec ws = new MappingJobDsl.WriteStrategySpec();
        ws.setWriteMode("JDBC_BATCH");
        ws.setBatchSize(500);
        target.setWriteStrategy(ws);

        List<MappingJobDsl.FieldMappingSpec> fms = new ArrayList<MappingJobDsl.FieldMappingSpec>();
        fms.add(directMapping("t0.ID", "ID"));
        fms.add(directMapping("t0.ORDER_NO", "ORDER_NO"));
        fms.add(directMapping("t0.AMOUNT", "AMOUNT"));
        target.setFieldMappings(fms);

        dsl.setTargets(Collections.singletonList(target));
        return dsl;
    }

    private static MappingJobDsl.FieldMappingSpec directMapping(String sourceCol, String targetCol) {
        MappingJobDsl.FieldMappingSpec fm = new MappingJobDsl.FieldMappingSpec();
        fm.setSourceCol(sourceCol);
        fm.setTargetCol(targetCol);
        fm.setMode("DIRECT");
        return fm;
    }

    private static void assertPctsSumTo100(PipelineBottleneckAnalyzer.PipelineProfileSummary s) {
        double sum = s.getReadPct() + s.getLookupPct() + s.getTransformPct() + s.getWritePct() + s.getCommitPct();
        Assertions.assertEquals(100.0, sum, 0.2, "5 stage percentages should sum to ~100.0, got " + sum);
    }
}
