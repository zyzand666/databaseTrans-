package com.company.migrator.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.company.migrator.common.Result;
import com.company.migrator.config.HotSwappableControlDataSource;
import com.company.migrator.config.JacksonConfig;
import com.company.migrator.config.MetaStoreConfig;
import com.company.migrator.engine.BatchOrchestrator;
import com.company.migrator.entity.MigBusinessModule;
import com.company.migrator.entity.MigDatasource;
import com.company.migrator.entity.MigDirtyRecord;
import com.company.migrator.entity.MigExecBatch;
import com.company.migrator.entity.MigFullVerifyRun;
import com.company.migrator.entity.MigMappingJob;
import com.company.migrator.entity.MigProject;
import com.company.migrator.entity.MigVerifyReport;
import com.company.migrator.mapper.MigBusinessModuleMapper;
import com.company.migrator.mapper.MigDatasourceMapper;
import com.company.migrator.mapper.MigDirtyRecordMapper;
import com.company.migrator.mapper.MigExecBatchMapper;
import com.company.migrator.mapper.MigFullVerifyRunMapper;
import com.company.migrator.mapper.MigMappingJobMapper;
import com.company.migrator.mapper.MigProjectMapper;
import com.company.migrator.mapper.MigVerifyReportMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;

public class OverviewControllerTest {

    private MigBusinessModuleMapper moduleMapper;
    private MigProjectMapper projectMapper;
    private MigDatasourceMapper datasourceMapper;
    private MigMappingJobMapper jobMapper;
    private MigExecBatchMapper batchMapper;
    private MigDirtyRecordMapper dirtyMapper;
    private MigVerifyReportMapper verifyReportMapper;
    private MigFullVerifyRunMapper fullVerifyRunMapper;
    private BatchOrchestrator orchestrator;
    private HotSwappableControlDataSource controlDs;
    private ObjectMapper objectMapper;
    private OverviewController controller;

    @BeforeAll
    static void initMybatisPlusMetadata() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, MigBusinessModule.class);
        TableInfoHelper.initTableInfo(assistant, MigProject.class);
        TableInfoHelper.initTableInfo(assistant, MigDatasource.class);
        TableInfoHelper.initTableInfo(assistant, MigMappingJob.class);
        TableInfoHelper.initTableInfo(assistant, MigExecBatch.class);
        TableInfoHelper.initTableInfo(assistant, MigDirtyRecord.class);
        TableInfoHelper.initTableInfo(assistant, MigVerifyReport.class);
        TableInfoHelper.initTableInfo(assistant, MigFullVerifyRun.class);
    }

    @BeforeEach
    void setUp() {
        moduleMapper = mock(MigBusinessModuleMapper.class);
        projectMapper = mock(MigProjectMapper.class);
        datasourceMapper = mock(MigDatasourceMapper.class);
        jobMapper = mock(MigMappingJobMapper.class);
        batchMapper = mock(MigExecBatchMapper.class);
        dirtyMapper = mock(MigDirtyRecordMapper.class);
        verifyReportMapper = mock(MigVerifyReportMapper.class);
        fullVerifyRunMapper = mock(MigFullVerifyRunMapper.class);
        orchestrator = mock(BatchOrchestrator.class);
        controlDs = mock(HotSwappableControlDataSource.class);
        objectMapper = new ObjectMapper();

        MetaStoreConfig ms = new MetaStoreConfig();
        ms.setJdbcUrl("jdbc:h2:mem:overview_test");
        ms.setSchema("PUBLIC");
        when(controlDs.getCurrentConfig()).thenReturn(ms);

        when(moduleMapper.selectList(any())).thenReturn(Collections.<MigBusinessModule>emptyList());
        when(datasourceMapper.selectList(any())).thenReturn(Collections.<MigDatasource>emptyList());
        when(jobMapper.selectMaps(any())).thenReturn(Collections.<Map<String, Object>>emptyList());
        when(jobMapper.selectList(any())).thenReturn(Collections.<MigMappingJob>emptyList());
        when(batchMapper.selectMaps(any())).thenReturn(Collections.<Map<String, Object>>emptyList());
        when(batchMapper.selectList(any())).thenReturn(Collections.<MigExecBatch>emptyList());
        when(dirtyMapper.selectMaps(any())).thenReturn(Collections.<Map<String, Object>>emptyList());
        when(verifyReportMapper.selectMaps(any())).thenReturn(Collections.<Map<String, Object>>emptyList());
        when(fullVerifyRunMapper.selectMaps(any())).thenReturn(Collections.<Map<String, Object>>emptyList());
        when(fullVerifyRunMapper.selectList(any())).thenReturn(Collections.<MigFullVerifyRun>emptyList());

        controller = new OverviewController(
                moduleMapper,
                projectMapper,
                datasourceMapper,
                jobMapper,
                batchMapper,
                dirtyMapper,
                verifyReportMapper,
                fullVerifyRunMapper,
                orchestrator,
                controlDs,
                objectMapper);
    }

    // -------------------------------------------------------------------------
    // P0-1 & P3-3: resolveBatchVerifyStatus handles "DIFF" and uses live status
    // -------------------------------------------------------------------------
    @Test
    void resolveBatchVerifyStatusHandlesDiffAndLiveStatus() {
        MigExecBatch run = new MigExecBatch();
        run.setId(100L);
        run.setStatus("SUCCESS");

        Map<Long, int[]> vrMap = new HashMap<Long, int[]>();
        vrMap.put(100L, new int[]{3, 3}); // sample verify passed, must NOT mask full-verify DIFF

        MigFullVerifyRun fvDiff = new MigFullVerifyRun();
        fvDiff.setId(501L);
        fvDiff.setBatchId(100L);
        fvDiff.setStatus("DIFF");
        assertEquals("DIFF", OverviewController.resolveBatchVerifyStatus(run, "SUCCESS", vrMap, fvDiff));

        MigFullVerifyRun fvFailed = new MigFullVerifyRun();
        fvFailed.setId(502L);
        fvFailed.setBatchId(100L);
        fvFailed.setStatus("FAILED");
        assertEquals("DIFF", OverviewController.resolveBatchVerifyStatus(run, "SUCCESS", vrMap, fvFailed));

        MigFullVerifyRun fvPassedZeroDiff = new MigFullVerifyRun();
        fvPassedZeroDiff.setId(503L);
        fvPassedZeroDiff.setBatchId(100L);
        fvPassedZeroDiff.setStatus("PASSED");
        fvPassedZeroDiff.setDiffRows(0L);
        fvPassedZeroDiff.setTableDiff(0);
        fvPassedZeroDiff.setTableFailed(0);
        assertEquals("PASSED", OverviewController.resolveBatchVerifyStatus(run, "SUCCESS", vrMap, fvPassedZeroDiff));

        MigFullVerifyRun fvCompletedWithDiff = new MigFullVerifyRun();
        fvCompletedWithDiff.setId(504L);
        fvCompletedWithDiff.setBatchId(100L);
        fvCompletedWithDiff.setStatus("COMPLETED");
        fvCompletedWithDiff.setDiffRows(4L);
        assertEquals("DIFF", OverviewController.resolveBatchVerifyStatus(run, "SUCCESS", vrMap, fvCompletedWithDiff));

        // Mismatched batchId or null batchId must NOT match
        MigFullVerifyRun fvOtherBatch = new MigFullVerifyRun();
        fvOtherBatch.setId(505L);
        fvOtherBatch.setBatchId(999L);
        fvOtherBatch.setStatus("DIFF");
        assertEquals("PASSED", OverviewController.resolveBatchVerifyStatus(run, "SUCCESS", vrMap, fvOtherBatch));

        MigFullVerifyRun fvNullBatch = new MigFullVerifyRun();
        fvNullBatch.setId(506L);
        fvNullBatch.setBatchId(null);
        fvNullBatch.setStatus("PASSED");
        assertEquals("UNVERIFIED", OverviewController.resolveBatchVerifyStatus(run, "SUCCESS", Collections.<Long, int[]>emptyMap(), fvNullBatch));

        // P3-3: live status overrides stale DB snapshot status
        MigExecBatch staleRunningRun = new MigExecBatch();
        staleRunningRun.setId(100L);
        staleRunningRun.setStatus("RUNNING");
        assertEquals("DIFF", OverviewController.resolveBatchVerifyStatus(staleRunningRun, "SUCCESS", vrMap, fvDiff));
        assertEquals("UNVERIFIED", OverviewController.resolveBatchVerifyStatus(run, "RUNNING", vrMap, fvPassedZeroDiff));
    }

    // -------------------------------------------------------------------------
    // P1-1: Null-safe unboxing of LiveBatchMetrics
    // -------------------------------------------------------------------------
    @Test
    void batchesProgressHandlesNullFieldsInLiveBatchMetrics() {
        MigProject p = buildProject(1L, "P1", "Batch 1", null, 10L, "SRC", 20L, "TGT");
        when(projectMapper.selectList(any())).thenReturn(Collections.singletonList(p));
        when(jobMapper.selectMaps(any())).thenReturn(Collections.singletonList(jobStatRow(1L, 4, 4, 1, null)));

        MigExecBatch run = buildBatch(101L, 1L, "RUNNING", 4, 2, 1000L, 900L, 5L);
        when(batchMapper.selectMaps(any())).thenReturn(Collections.singletonList(batchAggRow(1L, 1, 101L)));
        when(batchMapper.selectList(any())).thenReturn(Collections.singletonList(run));

        // LiveBatchMetrics with ALL boxed numeric fields null
        BatchOrchestrator.LiveBatchMetrics live = new BatchOrchestrator.LiveBatchMetrics();
        live.setBatchId(101L);
        live.setStatus("RUNNING");
        live.setTotalJobs(null);
        live.setFinishedJobs(null);
        live.setTotalRead(null);
        live.setTotalWrite(null);
        live.setTotalDirty(null);
        live.setCurrentTps(321.5);
        when(orchestrator.getLiveMetrics(run)).thenReturn(live);

        Result<OverviewController.OverviewProgressPayload> res = controller.batchesProgress(true);
        assertEquals(0, res.getCode());
        OverviewController.BatchProgressItem item = res.getData().getItems().get(0);
        assertEquals("RUNNING", item.getStatus());
        assertEquals(4, item.getRunTotalJobs());
        assertEquals(2, item.getRunFinishedJobs());
        assertEquals(1000L, item.getReadRows());
        assertEquals(900L, item.getWriteRows());
        assertEquals(5L, item.getDirtyRows());
        assertEquals(321.5, item.getCurrentTps(), 0.001);
        assertEquals(50, item.getProgressPct());
    }

    // -------------------------------------------------------------------------
    // P1-2: Full verify queried by batch_id + terminal statuses only
    // -------------------------------------------------------------------------
    @Test
    @SuppressWarnings("unchecked")
    void fullVerifyQueryScopedByBatchIdAndTerminalStatuses() {
        MigProject p = buildProject(1L, "P1", "Batch 1", null, 10L, "SRC", 20L, "TGT");
        when(projectMapper.selectList(any())).thenReturn(Collections.singletonList(p));
        when(jobMapper.selectMaps(any())).thenReturn(Collections.singletonList(jobStatRow(1L, 2, 2, 1, null)));

        MigExecBatch run = buildBatch(202L, 1L, "RUNNING", 2, 2, 500L, 500L, 0L);
        when(batchMapper.selectMaps(any())).thenReturn(Collections.singletonList(batchAggRow(1L, 2, 202L)));
        when(batchMapper.selectList(any())).thenReturn(Collections.singletonList(run));

        // Live metrics say SUCCESS even though DB snapshot still says RUNNING
        BatchOrchestrator.LiveBatchMetrics live = new BatchOrchestrator.LiveBatchMetrics();
        live.setStatus("SUCCESS");
        live.setTotalJobs(2);
        live.setFinishedJobs(2);
        when(orchestrator.getLiveMetrics(run)).thenReturn(live);

        Map<String, Object> fvAggRow = new HashMap<String, Object>();
        fvAggRow.put("batch_id", 202L);
        fvAggRow.put("latest_id", 701L);
        when(fullVerifyRunMapper.selectMaps(any())).thenReturn(Collections.singletonList(fvAggRow));

        MigFullVerifyRun fvRun = new MigFullVerifyRun();
        fvRun.setId(701L);
        fvRun.setProjectId(1L);
        fvRun.setBatchId(202L);
        fvRun.setStatus("DIFF");
        fvRun.setDiffRows(12L);
        when(fullVerifyRunMapper.selectList(any())).thenReturn(Collections.singletonList(fvRun));

        Result<OverviewController.OverviewProgressPayload> res = controller.batchesProgress(true);
        OverviewController.OverviewProgressPayload payload = res.getData();
        assertEquals("DIFF", payload.getItems().get(0).getVerifyStatus());
        assertEquals(1, payload.getSummary().getDiffVerifyBatches());
        assertEquals(0, payload.getSummary().getVerifiedBatches());

        ArgumentCaptor<Wrapper<MigFullVerifyRun>> captor = ArgumentCaptor.forClass(Wrapper.class);
        verify(fullVerifyRunMapper).selectMaps(captor.capture());
        QueryWrapper<MigFullVerifyRun> qw = (QueryWrapper<MigFullVerifyRun>) captor.getValue();
        String selectSql = qw.getSqlSelect();
        String customSql = qw.getCustomSqlSegment();
        assertTrue(selectSql != null && selectSql.contains("batch_id"), "Expected batch_id in SELECT: " + selectSql);
        assertTrue(customSql != null && customSql.toLowerCase().contains("batch_id")
                        && customSql.toLowerCase().contains("status")
                        && customSql.toLowerCase().contains("group by"),
                "Expected batch_id + status filter + GROUP BY batch_id, got: " + customSql);
        Map<String, Object> params = qw.getParamNameValuePairs();
        assertTrue(params.values().contains(202L), "Expected latestRunId 202 in IN clause");
        assertTrue(params.values().contains("DIFF"), "Expected terminal status DIFF in IN clause");
        assertTrue(params.values().contains("PASSED"), "Expected terminal status PASSED in IN clause");
        assertFalse(params.values().contains("RUNNING"), "Non-terminal RUNNING must NOT be queried");
    }

    // -------------------------------------------------------------------------
    // P1-3 & P3-2: 0-enabled-job no leakage, rounding cap at 99, SELECTED run
    // -------------------------------------------------------------------------
    @Test
    void progressPreventsZeroEnabledLeakageAndCapsRoundingAt99() {
        MigProject pZeroEnabled = buildProject(1L, "P1", "Zero Enabled Historical", null, 10L, "SRC", 20L, "TGT");
        MigProject pNearDone = buildProject(2L, "P2", "Near Done 199/200", null, 10L, "SRC", 20L, "TGT");
        when(projectMapper.selectList(any())).thenReturn(Arrays.asList(pZeroEnabled, pNearDone));
        when(jobMapper.selectMaps(any())).thenReturn(Arrays.asList(
                jobStatRow(1L, 5, 0, 5, null),
                jobStatRow(2L, 200, 200, 200, null)
        ));

        MigExecBatch run1 = buildBatch(101L, 1L, "SUCCESS", 5, 5, 100L, 100L, 0L);
        MigExecBatch run2 = buildBatch(102L, 2L, "RUNNING", 200, 199, 999L, 999L, 0L);
        when(batchMapper.selectMaps(any())).thenReturn(Arrays.asList(
                batchAggRow(1L, 1, 101L),
                batchAggRow(2L, 1, 102L)
        ));
        when(batchMapper.selectList(any())).thenReturn(Arrays.asList(run1, run2));

        Result<OverviewController.OverviewProgressPayload> res = controller.batchesProgress(true);
        OverviewController.OverviewSummary summary = res.getData().getSummary();
        // Project 1 has 0 enabled jobs -> must contribute 0 (NOT 5!) to completedJobs
        assertEquals(200, summary.getTotalEnabledJobs());
        assertEquals(199, summary.getCompletedJobs());
        // 199/200 = 99.5% -> must cap at 99, NEVER round up to 100!
        assertEquals(99, summary.getOverallProgressPct());

        OverviewController.BatchProgressItem itemNearDone = findItem(res.getData().getItems(), 2L);
        assertEquals(99, itemNearDone.getProgressPct());

        OverviewController.BatchProgressItem itemZero = findItem(res.getData().getItems(), 1L);
        assertEquals(100, itemZero.getProgressPct());
    }

    @Test
    void progressAlignsSelectedPartialSuccessRunWithEnabledJobs() {
        MigProject pSelected = buildProject(1L, "P1", "Selected Run", null, 10L, "SRC", 20L, "TGT");
        when(projectMapper.selectList(any())).thenReturn(Collections.singletonList(pSelected));
        when(jobMapper.selectMaps(any())).thenReturn(Collections.singletonList(jobStatRow(1L, 10, 10, 10, null)));

        MigExecBatch selectedRun = buildBatch(101L, 1L, "SUCCESS", 3, 3, 300L, 300L, 0L);
        selectedRun.setTriggerType("SELECTED");
        when(batchMapper.selectMaps(any())).thenReturn(Collections.singletonList(batchAggRow(1L, 1, 101L)));
        when(batchMapper.selectList(any())).thenReturn(Collections.singletonList(selectedRun));

        Result<OverviewController.OverviewProgressPayload> res = controller.batchesProgress(true);
        OverviewController.OverviewSummary summary = res.getData().getSummary();
        OverviewController.BatchProgressItem item = res.getData().getItems().get(0);

        assertEquals(3, summary.getCompletedJobs());
        assertEquals(10, summary.getTotalEnabledJobs());
        assertEquals(30, summary.getOverallProgressPct());
        assertEquals(30, item.getProgressPct());
    }

    // -------------------------------------------------------------------------
    // P1-4, P2-6, P2-7: Lock-free invalidation, epoch guard, schema fingerprint, pruning
    // -------------------------------------------------------------------------
    @Test
    void invalidateCacheIsLockFreeAndPreventsStaleInFlightOverwrite() throws Exception {
        MigProject p1 = buildProject(1L, "P1", "Before", null, 10L, "SRC", 20L, "TGT");
        MigProject p2 = buildProject(1L, "P1", "After", null, 10L, "SRC", 20L, "TGT");

        CountDownLatch inFlightStarted = new CountDownLatch(1);
        CountDownLatch releaseInFlight = new CountDownLatch(1);
        AtomicInteger selectCount = new AtomicInteger(0);

        when(projectMapper.selectList(any())).thenAnswer(inv -> {
            int n = selectCount.incrementAndGet();
            if (n == 1) {
                inFlightStarted.countDown();
                releaseInFlight.await(5, TimeUnit.SECONDS);
                return Collections.singletonList(p1);
            }
            return Collections.singletonList(p2);
        });

        AtomicReference<Result<OverviewController.OverviewProgressPayload>> firstRes =
                new AtomicReference<Result<OverviewController.OverviewProgressPayload>>();
        Thread loader = new Thread(() -> firstRes.set(controller.batchesProgress(false)), "overview-loader");
        loader.start();

        assertTrue(inFlightStarted.await(3, TimeUnit.SECONDS), "Loader should enter DB query");

        // Call invalidateCache() on another thread while loader holds overviewCacheLock
        AtomicBoolean invalidated = new AtomicBoolean(false);
        Thread writer = new Thread(() -> {
            controller.invalidateCache();
            invalidated.set(true);
        }, "overview-writer");
        writer.start();
        writer.join(1000L);
        assertTrue(invalidated.get(), "invalidateCache() must NOT block on overviewCacheLock");

        releaseInFlight.countDown();
        loader.join(3000L);
        assertNotNull(firstRes.get());
        assertEquals("Before", firstRes.get().getData().getItems().get(0).getProjectName());

        // Subsequent non-refresh read MUST NOT receive the stale in-flight snapshot ("Before")
        Result<OverviewController.OverviewProgressPayload> secondRes = controller.batchesProgress(false);
        assertEquals("After", secondRes.getData().getItems().get(0).getProjectName());
        assertEquals(2, selectCount.get());
    }

    @Test
    void assetSummaryCacheClearsOnInvalidateRefreshesOnSchemaChangeAndPrunesDeletedProjects() {
        MigProject p1 = buildProject(1L, "P1", "Proj 1", null, 10L, "SCHEMA_A", 20L, "TGT_A");
        MigProject p2 = buildProject(2L, "P2", "Proj 2", null, 10L, "SCHEMA_A", 20L, "TGT_A");

        MigMappingJob job1 = buildJob(11L, 1L, "ONE_TO_ONE", 1,
                "{\"source\":{\"mode\":\"SINGLE\",\"baseTable\":{\"table\":\"users\"}},"
                        + "\"targets\":[{\"table\":\"t_users\",\"fieldMappings\":[]}]}",
                null);
        MigMappingJob job2 = buildJob(12L, 2L, "ONE_TO_ONE", 1,
                "{\"source\":{\"mode\":\"SINGLE\",\"baseTable\":{\"table\":\"orders\"}},"
                        + "\"targets\":[{\"table\":\"t_orders\",\"fieldMappings\":[]}]}",
                null);

        Timestamp ts = Timestamp.valueOf("2026-01-01 10:00:00");
        when(projectMapper.selectList(any())).thenReturn(Arrays.asList(p1, p2));
        when(jobMapper.selectMaps(any())).thenReturn(Arrays.asList(
                jobStatRow(1L, 1, 1, 1, ts),
                jobStatRow(2L, 1, 1, 1, ts)
        ));
        when(jobMapper.selectList(any())).thenReturn(Arrays.asList(job1, job2));

        // 1st load populates assetSummaryCache for both projects
        controller.batchesProgress(true);
        assertEquals(2, controller.getAssetSummaryCacheSize());
        verify(jobMapper, times(1)).selectList(any());

        // 2nd load with identical fingerprint hits assetSummaryCache (no extra CLOB selectList)
        controller.batchesProgress(true);
        verify(jobMapper, times(1)).selectList(any());

        // Schema change on Project 1 must bust fingerprint even with identical job stats
        p1.setSourceSchema("SCHEMA_B");
        controller.batchesProgress(true);
        verify(jobMapper, times(2)).selectList(any());

        // Deleting Project 2 prunes orphan cache entry on next load
        when(projectMapper.selectList(any())).thenReturn(Collections.singletonList(p1));
        when(jobMapper.selectMaps(any())).thenReturn(Collections.singletonList(jobStatRow(1L, 1, 1, 1, ts)));
        controller.batchesProgress(true);
        assertEquals(1, controller.getAssetSummaryCacheSize());

        // invalidateCache() clears assetSummaryCache immediately
        controller.invalidateCache();
        assertEquals(0, controller.getAssetSummaryCacheSize());
        controller.batchesProgress(false);
        verify(jobMapper, times(3)).selectList(any());
    }

    @Test
    void normalizeTimestampFingerprintSupportsJavaSqlDateLocalDateTimeAndOracleLikeObject() {
        LocalDateTime ldt = LocalDateTime.of(2026, 6, 15, 12, 30, 45);
        long expectedMillis = ldt.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
        Timestamp ts = new Timestamp(expectedMillis);
        Date date = new Date(expectedMillis);
        Object oracleLike = new Object() {
            @SuppressWarnings("unused")
            public Timestamp timestampValue() {
                return ts;
            }

            @Override
            public String toString() {
                return "oracle.sql.TIMESTAMP@deadbeef";
            }
        };

        String expectedStr = String.valueOf(expectedMillis);
        assertEquals(expectedStr, OverviewController.normalizeTimestampFingerprint(ts));
        assertEquals(expectedStr, OverviewController.normalizeTimestampFingerprint(date));
        assertEquals(expectedStr, OverviewController.normalizeTimestampFingerprint(ldt));
        assertEquals(expectedStr, OverviewController.normalizeTimestampFingerprint(oracleLike));
        assertEquals("", OverviewController.normalizeTimestampFingerprint(null));
    }

    // -------------------------------------------------------------------------
    // P1-6: Small Long IDs always serialize as JSON strings
    // -------------------------------------------------------------------------
    @Test
    void smallLongIdsSerializeAsJsonStringsWithJacksonConfig() throws Exception {
        Jackson2ObjectMapperBuilder builder = new Jackson2ObjectMapperBuilder();
        new JacksonConfig().safeLongSerializerCustomizer().customize(builder);
        ObjectMapper configuredMapper = builder.build();

        OverviewController.OverviewModuleMeta meta = new OverviewController.OverviewModuleMeta();
        meta.setId(7L);
        meta.setName("Core");
        meta.setMappedSourceTables(3);
        meta.setMappedTargetTables(2);

        OverviewController.BatchProgressItem item1 = new OverviewController.BatchProgressItem();
        item1.setProjectId(42L);
        item1.setModuleId(7L);
        item1.setLatestRunId(1001L);
        item1.setTotalJobs(5);
        item1.setReadRows(999L);

        OverviewController.BatchProgressItem item2 = new OverviewController.BatchProgressItem();
        item2.setProjectId(43L);
        item2.setModuleId(null);
        item2.setLatestRunId(null);

        OverviewController.OverviewProgressPayload payload = new OverviewController.OverviewProgressPayload();
        payload.setModules(Collections.singletonList(meta));
        payload.setItems(Arrays.asList(item1, item2));

        String json = configuredMapper.writeValueAsString(payload);
        JsonNode root = configuredMapper.readTree(json);

        JsonNode modNode = root.path("modules").get(0);
        assertTrue(modNode.path("id").isTextual(), "module.id must be JSON string: " + json);
        assertEquals("7", modNode.path("id").asText());
        assertEquals(3, modNode.path("mappedSourceTables").asInt());
        assertEquals(2, modNode.path("mappedTargetTables").asInt());

        JsonNode it1 = root.path("items").get(0);
        assertTrue(it1.path("projectId").isTextual(), "projectId must be JSON string");
        assertTrue(it1.path("moduleId").isTextual(), "moduleId must be JSON string");
        assertTrue(it1.path("latestRunId").isTextual(), "latestRunId must be JSON string");
        assertEquals("42", it1.path("projectId").asText());
        assertEquals("7", it1.path("moduleId").asText());
        assertEquals("1001", it1.path("latestRunId").asText());
        // Non-ID metrics remain numbers
        assertTrue(it1.path("totalJobs").isNumber());
        assertTrue(it1.path("readRows").isNumber());

        JsonNode it2 = root.path("items").get(1);
        assertTrue(it2.path("projectId").isTextual());
        assertTrue(it2.path("moduleId").isNull());
        assertTrue(it2.path("latestRunId").isNull());
    }

    // -------------------------------------------------------------------------
    // P2-1: pendingReviewFields counts PENDING/AI_DRAFT even when targetCol is blank
    // -------------------------------------------------------------------------
    @Test
    void pendingReviewFieldsIncludesBlankTargetColRows() {
        MigProject p = buildProject(1L, "P1", "Review Test", null, 10L, "SRC", 20L, "TGT");
        String dsl = "{\"source\":{\"mode\":\"SINGLE\",\"baseTable\":{\"table\":\"src_t\"}},"
                + "\"targets\":[{\"table\":\"tgt_t\",\"fieldMappings\":["
                + "{\"targetCol\":\"COL_A\",\"reviewStatus\":\"CONFIRMED\"},"
                + "{\"targetCol\":\"COL_B\",\"reviewStatus\":\"PENDING\"},"
                + "{\"targetCol\":\"\",\"reviewStatus\":\"AI_DRAFT\"},"
                + "{\"targetCol\":\"   \",\"reviewStatus\":\"PENDING\"}"
                + "]}]}";
        MigMappingJob job = buildJob(11L, 1L, "ONE_TO_ONE", 1, dsl, null);

        when(projectMapper.selectList(any())).thenReturn(Collections.singletonList(p));
        when(jobMapper.selectMaps(any())).thenReturn(Collections.singletonList(jobStatRow(1L, 1, 1, 1, null)));
        when(jobMapper.selectList(any())).thenReturn(Collections.singletonList(job));

        Result<OverviewController.OverviewProgressPayload> res = controller.batchesProgress(true);
        OverviewController.BatchProgressItem item = res.getData().getItems().get(0);
        assertEquals(2, item.getTotalFields(), "Only non-blank targetCol rows count as mapped fields");
        assertEquals(3, item.getPendingReviewFields(), "Blank targetCol PENDING/AI_DRAFT rows must also be counted");
        assertEquals(3, res.getData().getSummary().getPendingReviewFields());
    }

    // -------------------------------------------------------------------------
    // P2-2: Global & per-module deduplicated table counts + quote stripping + dsId namespacing
    // -------------------------------------------------------------------------
    @Test
    void deduplicatesTablesPerModuleAndNamespacesByDatasourceId() {
        MigBusinessModule m1 = buildModule(100L, "M1", "Domain A");
        MigBusinessModule m2 = buildModule(200L, "M2", "Domain B");

        // Module 1: P1 and P2 share sourceDsId=10 (public.users) and targetDsId=20 (dbo.t_users), with quotes & case differences
        MigProject p1 = buildProject(1L, "P1", "P1", 100L, 10L, "\"PUBLIC\"", 20L, "[DBO]");
        MigProject p2 = buildProject(2L, "P2", "P2", 100L, 10L, "public", 20L, "dbo");
        // Module 2: P3 uses DIFFERENT datasources (99 / 88) with the same schema.table names
        MigProject p3 = buildProject(3L, "P3", "P3", 200L, 99L, "public", 88L, "dbo");

        MigMappingJob j1 = buildJob(11L, 1L, "N_TO_ONE", 1,
                "{\"source\":{\"mode\":\"JOIN\",\"baseTable\":{\"schema\":\"`PUBLIC`\",\"table\":\"users\"},"
                        + "\"joins\":[{\"table\":\"orders\"}]},"
                        + "\"targets\":[{\"table\":\"t_users\",\"fieldMappings\":[]}]}",
                null);
        MigMappingJob j2 = buildJob(12L, 2L, "M_TO_N", 1,
                "{\"source\":{\"mode\":\"JOIN\",\"baseTable\":{\"table\":\"users\"},"
                        + "\"joins\":[{\"table\":\"items\"}]},"
                        + "\"targets\":[{\"table\":\"t_users\",\"fieldMappings\":[]},{\"table\":\"t_items\",\"fieldMappings\":[]}]}",
                null);
        MigMappingJob j3 = buildJob(13L, 3L, "ONE_TO_ONE", 1,
                "{\"source\":{\"mode\":\"SINGLE\",\"baseTable\":{\"table\":\"users\"}},"
                        + "\"targets\":[{\"table\":\"t_users\",\"fieldMappings\":[]}]}",
                null);

        when(moduleMapper.selectList(any())).thenReturn(Arrays.asList(m1, m2));
        when(projectMapper.selectList(any())).thenReturn(Arrays.asList(p1, p2, p3));
        when(jobMapper.selectMaps(any())).thenReturn(Arrays.asList(
                jobStatRow(1L, 1, 1, 1, null),
                jobStatRow(2L, 1, 1, 1, null),
                jobStatRow(3L, 1, 1, 1, null)
        ));
        when(jobMapper.selectList(any())).thenReturn(Arrays.asList(j1, j2, j3));

        Result<OverviewController.OverviewProgressPayload> res = controller.batchesProgress(true);
        OverviewController.OverviewProgressPayload payload = res.getData();

        // Module 1 deduplicated: {10:public.users, 10:public.orders, 10:public.items} = 3; {20:dbo.t_users, 20:dbo.t_items} = 2
        OverviewController.OverviewModuleMeta meta1 = findModule(payload.getModules(), 100L);
        assertEquals(3, meta1.getMappedSourceTables());
        assertEquals(2, meta1.getMappedTargetTables());

        // Module 2: {99:public.users} = 1; {88:dbo.t_users} = 1
        OverviewController.OverviewModuleMeta meta2 = findModule(payload.getModules(), 200L);
        assertEquals(1, meta2.getMappedSourceTables());
        assertEquals(1, meta2.getMappedTargetTables());

        // Global summary: dsId-namespaced so 10:public.users and 99:public.users do NOT collapse -> 4 source, 3 target
        assertEquals(4, payload.getSummary().getTotalMappedSourceTables());
        assertEquals(3, payload.getSummary().getTotalMappedTargetTables());
    }

    // -------------------------------------------------------------------------
    // P2-3: Harden extractSqlSourceTables
    // -------------------------------------------------------------------------
    @Test
    void extractSqlSourceTablesHandlesCommentsStringsQuotedPairsExtractTrimAndRecursiveCte() {
        String sql = "-- SELECT * FROM fake_line_comment_tbl\n"
                + "/* block comment\n"
                + "   JOIN fake_block_comment_tbl */\n"
                + "WITH RECURSIVE org_tree (id, parent_id) AS (\n"
                + "    SELECT id, parent_id FROM \"HR\".\"ORG_UNITS\"\n"
                + "    UNION ALL\n"
                + "    SELECT c.id, c.parent_id FROM \"HR\".\"ORG_UNITS\" c JOIN org_tree p ON c.parent_id = p.id\n"
                + "), active_orders(order_id) AS (\n"
                + "    SELECT id FROM [dbo].[orders]\n"
                + ")\n"
                + "SELECT\n"
                + "    'it''s from fake_literal_tbl' AS note,\n"
                + "    EXTRACT(YEAR FROM o.created_at) AS yr,\n"
                + "    TRIM(BOTH ' ' FROM c.customer_name) AS cname,\n"
                + "    SUBSTRING(c.code FROM 1 FOR 3) AS code_prefix\n"
                + "FROM org_tree t\n"
                + "JOIN active_orders o ON o.order_id = t.id\n"
                + "JOIN `sales`.`customers` c ON c.id = o.order_id\n"
                + "LEFT JOIN (SELECT id FROM inner_audit) ia ON ia.id = o.order_id\n"
                + "CROSS JOIN dual";

        Set<String> tables = new LinkedHashSet<String>();
        OverviewController.extractSqlSourceTables(sql, "\"DEFAULT_SCH\"", tables);

        Set<String> expected = new LinkedHashSet<String>(Arrays.asList(
                "hr.org_units",
                "dbo.orders",
                "sales.customers",
                "default_sch.inner_audit"
        ));
        assertEquals(expected, tables);
    }

    // -------------------------------------------------------------------------
    // P2-4, P2-5, P2-patternSet: dependsOnJson, enabled=1 filter, per-job pattern tagging
    // -------------------------------------------------------------------------
    @Test
    @SuppressWarnings("unchecked")
    void dependsOnJsonEnabledFilterAndPerJobPatternTagging() {
        assertFalse(controller.hasNonEmptyDependsOn(null));
        assertFalse(controller.hasNonEmptyDependsOn(""));
        assertFalse(controller.hasNonEmptyDependsOn("[]"));
        assertFalse(controller.hasNonEmptyDependsOn("[ ]"));
        assertFalse(controller.hasNonEmptyDependsOn("[null]"));
        assertFalse(controller.hasNonEmptyDependsOn("[\"\"]"));
        assertFalse(controller.hasNonEmptyDependsOn("[\"   \"]"));
        assertFalse(controller.hasNonEmptyDependsOn("{}"));
        assertTrue(controller.hasNonEmptyDependsOn("[\"JOB_A\"]"));
        assertTrue(controller.hasNonEmptyDependsOn("[101]"));

        MigProject p = buildProject(1L, "P1", "Patterns", null, 10L, "SRC", 20L, "TGT");
        // Job 1 is M:N -> must NOT suppress N:1 from Job 2 or 1:N from Job 3!
        MigMappingJob jMn = buildJob(11L, 1L, "M_TO_N", 1,
                "{\"source\":{\"mode\":\"SINGLE\",\"baseTable\":{\"table\":\"t1\"}},"
                        + "\"targets\":[{\"table\":\"d1\",\"fieldMappings\":[]}]}",
                "[ ]"); // whitespace array must NOT add DAG
        MigMappingJob jJoin = buildJob(12L, 1L, "", 1,
                "{\"source\":{\"mode\":\"JOIN\",\"baseTable\":{\"table\":\"t2\"},"
                        + "\"joins\":[{\"table\":\"t3\"}]},"
                        + "\"targets\":[{\"table\":\"d2\",\"fieldMappings\":[]}]}",
                "[null]"); // null element must NOT add DAG
        MigMappingJob jMultiTgt = buildJob(13L, 1L, "", 1,
                "{\"source\":{\"mode\":\"SINGLE\",\"baseTable\":{\"table\":\"t4\"}},"
                        + "\"targets\":[{\"table\":\"d3\",\"fieldMappings\":[]},{\"table\":\"d4\",\"fieldMappings\":[]}]}",
                null);
        // Disabled & null-enabled jobs must be ignored even if returned
        MigMappingJob jDisabled = buildJob(14L, 1L, "ONE_TO_ONE", 0,
                "{\"source\":{\"mode\":\"CUSTOM_SQL\",\"customSql\":\"SELECT * FROM disabled_tbl\"},\"targets\":[]}",
                "[\"JOB_DEP\"]");
        MigMappingJob jNullEnabled = buildJob(15L, 1L, "ONE_TO_ONE", null,
                "{\"source\":{\"mode\":\"CUSTOM_SQL\",\"customSql\":\"SELECT * FROM null_enabled_tbl\"},\"targets\":[]}",
                "[\"JOB_DEP\"]");

        when(projectMapper.selectList(any())).thenReturn(Collections.singletonList(p));
        when(jobMapper.selectMaps(any())).thenReturn(Collections.singletonList(jobStatRow(1L, 5, 3, 5, null)));
        when(jobMapper.selectList(any())).thenReturn(Arrays.asList(jMn, jJoin, jMultiTgt, jDisabled, jNullEnabled));

        Result<OverviewController.OverviewProgressPayload> res = controller.batchesProgress(true);
        OverviewController.BatchProgressItem item = res.getData().getItems().get(0);

        assertTrue(item.getPatterns().contains("M:N"), "Expected M:N in " + item.getPatterns());
        assertTrue(item.getPatterns().contains("N:1"), "Earlier M:N job must NOT suppress N:1 from JOIN job: " + item.getPatterns());
        assertTrue(item.getPatterns().contains("1:N"), "Earlier M:N job must NOT suppress 1:N from multi-target job: " + item.getPatterns());
        assertFalse(item.getPatterns().contains("DAG"), "Whitespace/null dependsOnJson or disabled jobs must NOT add DAG");
        assertFalse(item.getPatterns().contains("SQL"), "Disabled/null-enabled SQL jobs must be ignored");
        assertEquals(4, item.getMappedSourceTables());

        // Verify LambdaQueryWrapper filters enabled = 1 at SQL level
        ArgumentCaptor<Wrapper<MigMappingJob>> jobWrapperCaptor = ArgumentCaptor.forClass(Wrapper.class);
        verify(jobMapper).selectList(jobWrapperCaptor.capture());
        LambdaQueryWrapper<MigMappingJob> lqw = (LambdaQueryWrapper<MigMappingJob>) jobWrapperCaptor.getValue();
        String sqlSegment = lqw.getCustomSqlSegment();
        assertTrue(sqlSegment != null && sqlSegment.toLowerCase().contains("enabled"),
                "Expected enabled = 1 filter in jobMapper.selectList wrapper: " + sqlSegment);
        assertTrue(lqw.getParamNameValuePairs().values().contains(1),
                "Expected parameter value 1 for enabled filter");
    }

    // -------------------------------------------------------------------------
    // P3-1 & P3-3: Normalized arch keys + null project guard
    // -------------------------------------------------------------------------
    @Test
    void normalizesArchitectureKeysAndGuardsNullProjects() {
        MigDatasource ds1 = new MigDatasource();
        ds1.setId(10L);
        ds1.setName("Oracle-A");
        ds1.setDbType("ORACLE");

        MigDatasource ds2 = new MigDatasource();
        ds2.setId(11L);
        ds2.setName("Oracle-B");
        ds2.setDbType(" oracle ");

        MigDatasource dsTgt = new MigDatasource();
        dsTgt.setId(20L);
        dsTgt.setName("PG-Main");
        dsTgt.setDbType("POSTGRESQL");

        MigProject nullIdProj = new MigProject();
        nullIdProj.setId(null);

        MigProject p1 = buildProject(1L, "P1", "Batch 1", null, 10L, "HR", 20L, "public");
        MigProject p2 = buildProject(2L, "P2", "Batch 2", null, 11L, " hr ", 20L, " PUBLIC ");

        when(datasourceMapper.selectList(any())).thenReturn(Arrays.asList(ds1, ds2, dsTgt));
        when(projectMapper.selectList(any())).thenReturn(Arrays.asList(null, nullIdProj, p1, p2));

        Result<OverviewController.OverviewProgressPayload> res = controller.batchesProgress(true);
        OverviewController.OverviewSummary summary = res.getData().getSummary();

        assertEquals(2, summary.getTotalBatches());
        assertEquals(1, summary.getDistinctSourceSchemaCount(), "Case/whitespace variants of ORACLE|HR must collapse");
        assertEquals(1, summary.getDistinctTargetSchemaCount(), "Case/whitespace variants of POSTGRESQL|PUBLIC must collapse");
        assertEquals("ORACLE", summary.getPrimarySourceDbType());
        assertEquals("HR", summary.getPrimarySourceSchema());
        assertNull(res.getData().getItems().get(0).getModuleId());
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------
    private static MigBusinessModule buildModule(Long id, String code, String name) {
        MigBusinessModule m = new MigBusinessModule();
        m.setId(id);
        m.setModuleCode(code);
        m.setName(name);
        m.setSortOrder(0);
        return m;
    }

    private static MigProject buildProject(Long id, String code, String name, Long moduleId,
                                           Long srcDsId, String srcSchema, Long tgtDsId, String tgtSchema) {
        MigProject p = new MigProject();
        p.setId(id);
        p.setProjectCode(code);
        p.setName(name);
        p.setModuleId(moduleId);
        p.setSourceDsId(srcDsId);
        p.setSourceSchema(srcSchema);
        p.setTargetDsId(tgtDsId);
        p.setTargetSchema(tgtSchema);
        p.setUpdatedAt(LocalDateTime.now());
        return p;
    }

    private static MigMappingJob buildJob(Long id, Long projectId, String mappingType, Integer enabled,
                                          String dslJson, String dependsOnJson) {
        MigMappingJob j = new MigMappingJob();
        j.setId(id);
        j.setProjectId(projectId);
        j.setMappingType(mappingType);
        j.setEnabled(enabled);
        j.setDslJson(dslJson);
        j.setDependsOnJson(dependsOnJson);
        return j;
    }

    private static MigExecBatch buildBatch(Long id, Long projectId, String status,
                                           Integer totalJobs, Integer finishedJobs,
                                           Long readRows, Long writeRows, Long dirtyRows) {
        MigExecBatch b = new MigExecBatch();
        b.setId(id);
        b.setProjectId(projectId);
        b.setBatchNo("B-" + id);
        b.setStatus(status);
        b.setTotalJobs(totalJobs);
        b.setFinishedJobs(finishedJobs);
        b.setTotalRead(readRows);
        b.setTotalWrite(writeRows);
        b.setTotalDirty(dirtyRows);
        b.setCreatedAt(LocalDateTime.now());
        return b;
    }

    private static Map<String, Object> jobStatRow(Long pid, int totalCnt, int enabledCnt, long verSum, Object maxUpd) {
        Map<String, Object> m = new HashMap<String, Object>();
        m.put("project_id", pid);
        m.put("total_cnt", totalCnt);
        m.put("enabled_cnt", enabledCnt);
        m.put("ver_sum", verSum);
        m.put("max_upd", maxUpd);
        return m;
    }

    private static Map<String, Object> batchAggRow(Long pid, int runCnt, Long latestId) {
        Map<String, Object> m = new HashMap<String, Object>();
        m.put("project_id", pid);
        m.put("run_cnt", runCnt);
        m.put("latest_id", latestId);
        return m;
    }

    private static OverviewController.BatchProgressItem findItem(List<OverviewController.BatchProgressItem> items, Long pid) {
        for (OverviewController.BatchProgressItem it : items) {
            if (pid.equals(it.getProjectId())) {
                return it;
            }
        }
        throw new AssertionError("BatchProgressItem not found for projectId=" + pid);
    }

    private static OverviewController.OverviewModuleMeta findModule(List<OverviewController.OverviewModuleMeta> mods, Long mid) {
        for (OverviewController.OverviewModuleMeta m : mods) {
            if (mid.equals(m.getId())) {
                return m;
            }
        }
        throw new AssertionError("OverviewModuleMeta not found for moduleId=" + mid);
    }
}
