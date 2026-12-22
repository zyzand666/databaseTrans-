package com.company.migrator.controller;

import com.company.migrator.common.BizException;
import com.company.migrator.common.ErrorCode;
import com.company.migrator.common.Result;
import com.company.migrator.datasource.DynamicDataSourceManager;
import com.company.migrator.entity.MigDatasource;
import com.company.migrator.service.AuditLogService;
import com.company.migrator.service.DatasourceService;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest
public class ConnectionPoolMonitorTest {

    @TempDir
    static Path tempWorkDir;

    @DynamicPropertySource
    static void overrideProps(DynamicPropertyRegistry registry) {
        registry.add("migrator.work-dir", () -> tempWorkDir.toAbsolutePath().toString());
        registry.add("migrator.drivers-dir", () -> tempWorkDir.resolve("drivers").toAbsolutePath().toString());
    }

    @Autowired
    private SystemController systemController;

    @Autowired
    private DatasourceService datasourceService;

    @Autowired
    private DynamicDataSourceManager dynamicDataSourceManager;

    @Autowired
    private AuditLogService auditLogService;

    private DatasourceService.DatasourceUpsertReq buildH2Req(String name, String role) {
        DatasourceService.DatasourceUpsertReq req = new DatasourceService.DatasourceUpsertReq();
        req.setName(name);
        req.setRole(role);
        req.setDbType("H2");
        req.setHost("localhost");
        req.setPort(0);
        req.setDatabaseName("PUBLIC");
        req.setDefaultSchema("PUBLIC");
        req.setJdbcUrl("jdbc:h2:mem:pool_mon_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
        req.setDriverClass("org.h2.Driver");
        req.setUsername("sa");
        req.setPassword("");
        return req;
    }

    @Test
    public void extractPoolStatsTracksActiveIdleAwaitingAndClosedStates() throws Exception {
        DynamicDataSourceManager.PoolRuntimeStats nullStats =
                DynamicDataSourceManager.extractPoolStats(100L, null, true, false);
        Assertions.assertFalse(nullStats.isInitialized());
        Assertions.assertTrue(nullStats.isSshEnabled());
        Assertions.assertFalse(nullStats.isSshAlive());

        HikariConfig cfg = new HikariConfig();
        cfg.setPoolName("UnitTest-TinyPool");
        cfg.setJdbcUrl("jdbc:h2:mem:tiny_pool_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
        cfg.setDriverClassName("org.h2.Driver");
        cfg.setUsername("sa");
        cfg.setPassword("");
        cfg.setMaximumPoolSize(2);
        cfg.setMinimumIdle(2);
        cfg.setConnectionTimeout(5000L);

        HikariDataSource pool = new HikariDataSource(cfg);
        CountDownLatch waiterStarted = new CountDownLatch(1);
        CountDownLatch waiterAcquired = new CountDownLatch(1);
        AtomicReference<Throwable> waiterError = new AtomicReference<Throwable>();
        Thread waiter = null;

        try (Connection c1 = pool.getConnection(); Connection c2 = pool.getConnection()) {
            DynamicDataSourceManager.PoolRuntimeStats busyStats =
                    DynamicDataSourceManager.extractPoolStats(1L, pool, true, true);
            Assertions.assertTrue(busyStats.isInitialized());
            Assertions.assertEquals("UnitTest-TinyPool", busyStats.getPoolName());
            Assertions.assertEquals(2, busyStats.getActiveConnections());
            Assertions.assertEquals(0, busyStats.getIdleConnections());
            Assertions.assertEquals(2, busyStats.getTotalConnections());
            Assertions.assertEquals(2, busyStats.getMaxPoolSize());
            Assertions.assertTrue(busyStats.isSshEnabled());
            Assertions.assertTrue(busyStats.isSshAlive());

            // 3rd thread blocks awaiting a connection from the saturated pool
            waiter = new Thread(() -> {
                waiterStarted.countDown();
                try (Connection c3 = pool.getConnection()) {
                    Assertions.assertNotNull(c3);
                    waiterAcquired.countDown();
                } catch (Throwable t) {
                    waiterError.set(t);
                }
            }, "pool-await-test");
            waiter.start();
            Assertions.assertTrue(waiterStarted.await(2, TimeUnit.SECONDS));

            // Poll briefly until Hikari MXBean reflects threadsAwaitingConnection == 1
            int observedWaiting = 0;
            long deadline = System.currentTimeMillis() + 3000L;
            while (System.currentTimeMillis() < deadline) {
                observedWaiting = DynamicDataSourceManager
                        .extractPoolStats(1L, pool, false, false)
                        .getThreadsAwaitingConnection();
                if (observedWaiting >= 1) {
                    break;
                }
                Thread.sleep(25L);
            }
            Assertions.assertEquals(1, observedWaiting, "Expected 1 thread awaiting saturated pool");
        } finally {
            if (waiter != null) {
                Assertions.assertTrue(waiterAcquired.await(3, TimeUnit.SECONDS),
                        "Blocked waiter should acquire connection once held connections close");
                waiter.join(2000L);
                Assertions.assertNull(waiterError.get(), "Waiter thread should not fail");
            }
        }

        // After all connections returned, active == 0 & awaiting == 0
        DynamicDataSourceManager.PoolRuntimeStats idleStats =
                DynamicDataSourceManager.extractPoolStats(1L, pool, false, false);
        Assertions.assertEquals(0, idleStats.getActiveConnections());
        Assertions.assertEquals(0, idleStats.getThreadsAwaitingConnection());
        Assertions.assertTrue(idleStats.getIdleConnections() >= 1);

        // After pool closed, initialized == false
        pool.close();
        DynamicDataSourceManager.PoolRuntimeStats closedStats =
                DynamicDataSourceManager.extractPoolStats(1L, pool, false, false);
        Assertions.assertFalse(closedStats.isInitialized());
        Assertions.assertEquals(0, closedStats.getActiveConnections());
    }

    @Test
    @SuppressWarnings("unchecked")
    public void systemPoolsSnapshotSortingSummaryEvictionAndDeleteCleanup() throws Exception {
        MigDatasource dsStandby = datasourceService.create(buildH2Req("监控测试-待机库", "SOURCE"));
        MigDatasource dsLow = datasourceService.create(buildH2Req("监控测试-低活跃库", "TARGET"));
        MigDatasource dsHigh = datasourceService.create(buildH2Req("监控测试-高活跃库", "BOTH"));

        // SSH-enabled standby datasource (should report sshEnabled=true, sshAlive=false without opening tunnel)
        DatasourceService.DatasourceUpsertReq sshReq = buildH2Req("监控测试-SSH待机库", "SOURCE");
        sshReq.setExtParamsJson("{\"sshEnabled\":true,\"sshHost\":\"10.0.0.1\",\"sshPort\":22,\"sshUser\":\"ops\",\"sshRemoteHost\":\"127.0.0.1\",\"sshRemotePort\":5432}");
        MigDatasource dsSsh = datasourceService.create(sshReq);

        try {
            // Initialize dsLow (0 active after close) and dsHigh (2 active held open)
            try (Connection c = dynamicDataSourceManager.getConnection(datasourceService.getEntityRaw(dsLow.getId()))) {
                Assertions.assertNotNull(c);
            }

            try (Connection h1 = dynamicDataSourceManager.getConnection(datasourceService.getEntityRaw(dsHigh.getId()));
                 Connection h2 = dynamicDataSourceManager.getConnection(datasourceService.getEntityRaw(dsHigh.getId()))) {

                Result<Map<String, Object>> poolsRes = systemController.getConnectionPools();
                Assertions.assertEquals(0, poolsRes.getCode());
                Map<String, Object> snap = poolsRes.getData();
                Map<String, Object> summary = (Map<String, Object>) snap.get("summary");
                List<Map<String, Object>> dsItems = (List<Map<String, Object>>) snap.get("datasources");

                // Sorting: initialized + higher active first -> dsHigh before dsLow before standby items
                int idxHigh = findDsIndex(dsItems, dsHigh.getId());
                int idxLow = findDsIndex(dsItems, dsLow.getId());
                int idxStandby = findDsIndex(dsItems, dsStandby.getId());
                int idxSsh = findDsIndex(dsItems, dsSsh.getId());

                Assertions.assertTrue(idxHigh >= 0 && idxLow >= 0 && idxStandby >= 0 && idxSsh >= 0);
                Assertions.assertTrue(idxHigh < idxLow, "Higher active pool must sort before lower active pool");
                Assertions.assertTrue(idxLow < idxStandby, "Initialized pool must sort before standby pool");

                Map<String, Object> highItem = dsItems.get(idxHigh);
                Assertions.assertEquals(Boolean.TRUE, highItem.get("initialized"));
                Assertions.assertEquals(2, ((Number) highItem.get("activeConnections")).intValue());

                Map<String, Object> sshItem = dsItems.get(idxSsh);
                Assertions.assertEquals(Boolean.FALSE, sshItem.get("initialized"));
                Assertions.assertEquals(Boolean.TRUE, sshItem.get("sshEnabled"));
                Assertions.assertEquals(Boolean.FALSE, sshItem.get("sshAlive"));

                // Cross-check /api/system/info poolSummary matches /api/system/pools summary
                Map<String, Object> sysInfo = systemController.systemInfo(false).getData();
                Map<String, Object> infoPoolSummary = (Map<String, Object>) sysInfo.get("poolSummary");
                Assertions.assertEquals(summary.get("poolCount"), infoPoolSummary.get("poolCount"));
                Assertions.assertEquals(summary.get("dynamicPoolCount"), infoPoolSummary.get("dynamicPoolCount"));
                Assertions.assertEquals(summary.get("maxPoolSize"), infoPoolSummary.get("maxPoolSize"));
                Assertions.assertTrue(((Number) infoPoolSummary.get("activeConnections")).intValue() >= 2);
            }

            // Manual eviction + audit log check
            Result<Map<String, Object>> evictRes = systemController.evictConnectionPool(dsHigh.getId());
            Assertions.assertEquals(0, evictRes.getCode());
            List<Map<String, Object>> afterEvictList = (List<Map<String, Object>>) evictRes.getData().get("datasources");
            Map<String, Object> evictedHigh = afterEvictList.get(findDsIndex(afterEvictList, dsHigh.getId()));
            Assertions.assertEquals(Boolean.FALSE, evictedHigh.get("initialized"));
            Assertions.assertEquals(0, ((Number) evictedHigh.get("totalConnections")).intValue());

            List<String> sysActions = auditLogService.listDistinctActions("SYSTEM");
            Assertions.assertTrue(sysActions.contains("EVICT_POOL"), "EVICT_POOL must appear in SYSTEM audit actions");

            // Evicting non-existent datasource throws NOT_FOUND
            BizException notFound = Assertions.assertThrows(BizException.class,
                    () -> systemController.evictConnectionPool(999999999999L));
            Assertions.assertEquals(ErrorCode.NOT_FOUND, notFound.getCode());

            // Deleting dsLow while active must evict its pool and keep /info and /pools consistent
            datasourceService.delete(dsLow.getId());
            dsLow = null;
            Map<String, Object> snapAfterDel = systemController.getConnectionPools().getData();
            Map<String, Object> infoAfterDel = systemController.systemInfo(false).getData();
            Map<String, Object> sumPools = (Map<String, Object>) snapAfterDel.get("summary");
            Map<String, Object> sumInfo = (Map<String, Object>) infoAfterDel.get("poolSummary");
            Assertions.assertEquals(sumPools.get("poolCount"), sumInfo.get("poolCount"));
            Assertions.assertEquals(sumPools.get("dynamicPoolCount"), sumInfo.get("dynamicPoolCount"));
        } finally {
            if (dsStandby != null) datasourceService.delete(dsStandby.getId());
            if (dsLow != null) datasourceService.delete(dsLow.getId());
            if (dsHigh != null) datasourceService.delete(dsHigh.getId());
            if (dsSsh != null) datasourceService.delete(dsSsh.getId());
        }
    }

    private static int findDsIndex(List<Map<String, Object>> items, Long dsId) {
        String target = String.valueOf(dsId);
        for (int i = 0; i < items.size(); i++) {
            if (target.equals(String.valueOf(items.get(i).get("datasourceId")))) {
                return i;
            }
        }
        return -1;
    }
}
