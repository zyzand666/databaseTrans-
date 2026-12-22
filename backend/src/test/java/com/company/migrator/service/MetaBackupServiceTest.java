package com.company.migrator.service;

import com.company.migrator.config.HotSwappableControlDataSource;
import com.company.migrator.config.MetaStoreConfig;
import com.company.migrator.config.MetaStoreSchemaInitializer;
import com.company.migrator.config.MigratorProperties;
import com.company.migrator.config.WorkDirManager;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Collections;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

class MetaBackupServiceTest {

    @TempDir
    Path tempDir;

    private MetaBackupService createService(HikariDataSource pool, AuditLogService auditLog) {
        MetaStoreConfig cfg = new MetaStoreConfig();
        cfg.setStorageType("EMBEDDED_H2");
        cfg.setDbType("H2");
        cfg.setJdbcUrl(pool.getJdbcUrl());
        HotSwappableControlDataSource controlDs = new HotSwappableControlDataSource(pool, cfg);

        MigratorProperties props = new MigratorProperties();
        props.setWorkDir(tempDir.toAbsolutePath().toString());
        props.setDriversDir(tempDir.resolve("drivers").toAbsolutePath().toString());
        WorkDirManager workDirManager = new WorkDirManager(props);
        workDirManager.initDirectories();

        MetaBackupService service = new MetaBackupService(
                controlDs,
                workDirManager,
                null,
                new ObjectMapper(),
                auditLog,
                null
        );
        // Load config without triggering background startup timer interference in fast unit tests
        MetaBackupService.BackupConfig bCfg = new MetaBackupService.BackupConfig();
        bCfg.setEnabled(false);
        bCfg.setMaxRetainCount(5);
        bCfg.setIntervalMinutes(30);
        bCfg.setBackupOnChange(false);
        service.updateConfig(bCfg);
        return service;
    }

    private HikariDataSource createMemoryH2Pool(String name) throws Exception {
        HikariConfig hc = new HikariConfig();
        hc.setJdbcUrl("jdbc:h2:mem:" + name + "_" + System.nanoTime() + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        hc.setDriverClassName("org.h2.Driver");
        hc.setUsername("sa");
        hc.setPassword("");
        hc.setMaximumPoolSize(4);
        HikariDataSource ds = new HikariDataSource(hc);
        try (Connection conn = ds.getConnection()) {
            MetaStoreSchemaInitializer.ensureSchema(conn, "H2", null);
        }
        return ds;
    }

    private void seedCoreRows(Connection conn) throws Exception {
        try (Statement st = conn.createStatement()) {
            st.execute("INSERT INTO migzyz_datasource (id, name, role, db_type, jdbc_url, username, password_enc, deleted) "
                    + "VALUES (1, '老库Oracle', 'SOURCE', 'ORACLE', 'jdbc:oracle:thin:@//127.0.0.1:1521/orcl', 'src', 'enc1', 0)");
            st.execute("INSERT INTO migzyz_datasource (id, name, role, db_type, jdbc_url, username, password_enc, deleted) "
                    + "VALUES (2, '新库DM8', 'TARGET', 'DM8', 'jdbc:dm://127.0.0.1:5236', 'tgt', 'enc2', 0)");
            st.execute("INSERT INTO migzyz_project (id, project_code, name, source_ds_id, source_schema, target_ds_id, target_schema, status, deleted) "
                    + "VALUES (10, 'PRJ_CORE', '核心迁移项目', 1, 'OLD_SCH', 2, 'NEW_SCH', 'ACTIVE', 0)");
            st.execute("INSERT INTO migzyz_dict_group (id, project_id, dict_code, dict_name, deleted) "
                    + "VALUES (20, 10, 'CUST_STATUS', '客户状态字典', 0)");
            st.execute("INSERT INTO migzyz_dict_item (id, group_id, source_val, target_val) "
                    + "VALUES (21, 20, 'A', '1')");
            st.execute("INSERT INTO migzyz_mapping_job (id, project_id, job_code, job_name, mapping_type, dsl_json, version, deleted) "
                    + "VALUES (101, 10, 'JOB_CUST', '客户主表映射', 'ONE_TO_ONE', '{\"source\":{\"mode\":\"SINGLE\"},\"targets\":[{\"table\":\"T_CUST\"}]}', 2, 0)");
            st.execute("INSERT INTO migzyz_mapping_job (id, project_id, job_code, job_name, mapping_type, dsl_json, version, deleted) "
                    + "VALUES (102, 10, 'JOB_ACCT', '账户表映射', 'M_TO_N', '{\"source\":{\"mode\":\"JOIN\"},\"targets\":[{\"table\":\"T_ACCT\"}]}', 1, 0)");
            st.execute("INSERT INTO migzyz_mapping_snapshot (id, job_id, version, dsl_json, change_note) "
                    + "VALUES (201, 101, 1, '{\"v\":1}', '初版快照')");
            st.execute("INSERT INTO migzyz_exec_batch (id, batch_no, project_id, trigger_type, status, total_jobs, finished_jobs) "
                    + "VALUES (301, 'B20261222001', 10, 'FULL', 'SUCCESS', 2, 2)");
            st.execute("INSERT INTO migzyz_exec_job_run (id, batch_id, job_id, job_code, dsl_snapshot_json, status, read_rows, write_rows) "
                    + "VALUES (401, 301, 101, 'JOB_CUST', '{}', 'SUCCESS', 1000, 1000)");
        }
    }

    @Test
    void testDeduplicationRollingRetentionAndFullRestoreAfterDrop() throws Exception {
        AuditLogService auditLog = Mockito.mock(AuditLogService.class);
        try (HikariDataSource pool = createMemoryH2Pool("backup_full")) {
            try (Connection conn = pool.getConnection()) {
                seedCoreRows(conn);
            }
            MetaBackupService svc = createService(pool, auditLog);
            try {
                // 1. First backup succeeds
                MetaBackupService.BackupTriggerResult r1 = svc.createBackup("SCHEDULED", "定时备份1", false);
                Assertions.assertTrue(r1.isCreated());
                Assertions.assertFalse(r1.isSkipped());
                Assertions.assertEquals(10, r1.getSummary().getTotalRows());
                Assertions.assertEquals(2, r1.getSummary().getMappingJobCount());
                Assertions.assertEquals(1, r1.getSummary().getBatchCount());

                // 2. Identical content non-forced backup is skipped
                MetaBackupService.BackupTriggerResult rSkip = svc.createBackup("SCHEDULED", "无变更检查", false);
                Assertions.assertFalse(rSkip.isCreated());
                Assertions.assertTrue(rSkip.isSkipped());

                // 3. Rolling retention (maxRetainCount = 5): force 6 more backups -> only 5 retained
                for (int i = 0; i < 6; i++) {
                    svc.createBackup("MANUAL", "强制备份#" + i, true);
                }
                MetaBackupService.BackupOverviewVo overview = svc.getOverview();
                Assertions.assertEquals(5, overview.getBackupCount());
                String latestBackupId = overview.getBackups().get(0).getBackupId();

                // 4. Inspect backup detail
                MetaBackupService.BackupDetailVo detail = svc.inspectBackup(latestBackupId);
                Assertions.assertEquals(1, detail.getProjects().size());
                Assertions.assertEquals(2, detail.getProjects().get(0).getJobCount());
                Assertions.assertEquals(1, detail.getProjects().get(0).getBatchCount());

                // 5. Simulate catastrophic DB wipe of all core tables
                try (Connection conn = pool.getConnection(); Statement st = conn.createStatement()) {
                    for (String tbl : MetaBackupService.CORE_TABLES) {
                        st.execute("DELETE FROM " + tbl);
                    }
                }
                Assertions.assertEquals(0L, queryCount(pool, "migzyz_mapping_job"));
                Assertions.assertEquals(0L, queryCount(pool, "migzyz_exec_batch"));

                // 6. Full restore brings all 9 core tables back intact
                MetaBackupService.RestoreReq fullReq = new MetaBackupService.RestoreReq();
                fullReq.setMode("FULL");
                MetaBackupService.RestoreResult rr = svc.restoreBackup(latestBackupId, fullReq);
                Assertions.assertEquals(10L, rr.getTotalRestoredRows());
                Assertions.assertNotNull(rr.getPreRestoreBackupId());
                Assertions.assertEquals(2L, queryCount(pool, "migzyz_mapping_job"));
                Assertions.assertEquals(1L, queryCount(pool, "migzyz_exec_batch"));
                Assertions.assertEquals(1L, queryCount(pool, "migzyz_mapping_snapshot"));

                // 7. Download plain JSON & upload back as imported backup
                MetaBackupService.DownloadPayload dl = svc.downloadBackup(latestBackupId, true);
                Assertions.assertTrue(dl.getFileName().endsWith(".json"));
                MetaBackupService.BackupRecordVo uploaded = svc.uploadBackup("offline_copy.json", dl.getBytes());
                Assertions.assertEquals("IMPORTED", uploaded.getTrigger());
                Assertions.assertEquals(10, uploaded.getSummary().getTotalRows());
                Assertions.assertTrue(Files.exists(svc.resolveBackupDir(svc.getOverview().getConfig())
                        .resolve(uploaded.getFileName())));
            } finally {
                svc.shutdown();
            }
        }
    }

    @Test
    void testSelectiveSingleJobRestorePreservesOtherConcurrentEdits() throws Exception {
        AuditLogService auditLog = Mockito.mock(AuditLogService.class);
        try (HikariDataSource pool = createMemoryH2Pool("backup_selective")) {
            try (Connection conn = pool.getConnection()) {
                seedCoreRows(conn);
            }
            MetaBackupService svc = createService(pool, auditLog);
            try {
                MetaBackupService.BackupTriggerResult snap = svc.createBackup("MANUAL", "基线", true);

                // Delete JOB_CUST (id=101) and modify JOB_ACCT (id=102)
                try (Connection conn = pool.getConnection(); Statement st = conn.createStatement()) {
                    st.execute("DELETE FROM migzyz_mapping_job WHERE id = 101");
                    st.execute("DELETE FROM migzyz_mapping_snapshot WHERE job_id = 101");
                    st.execute("UPDATE migzyz_mapping_job SET job_name = '账户表映射_同事刚改', version = 9 WHERE id = 102");
                }

                // Selectively restore ONLY job 101
                MetaBackupService.RestoreReq req = new MetaBackupService.RestoreReq();
                req.setMode("SELECTIVE");
                req.setJobIds(Collections.singletonList(101L));
                req.setIncludeSnapshots(true);
                req.setIncludeBatches(false);

                MetaBackupService.RestoreResult rr = svc.restoreBackup(snap.getBackupId(), req);
                Assertions.assertEquals("SELECTIVE", rr.getMode());
                Assertions.assertEquals(1L, rr.getTableCounts().get("MIGZYZ_MAPPING_JOB").longValue());
                Assertions.assertEquals(1L, rr.getTableCounts().get("MIGZYZ_MAPPING_SNAPSHOT").longValue());

                // Verify job 101 is back AND job 102 keeps colleague's edit!
                Assertions.assertEquals("客户主表映射", queryJobName(pool, 101L));
                Assertions.assertEquals("账户表映射_同事刚改", queryJobName(pool, 102L));
                Assertions.assertEquals(1L, queryCount(pool, "migzyz_mapping_snapshot"));

                // Also test selective restore when another row holds the same (project_id, job_code) with a DIFFERENT id
                try (Connection conn = pool.getConnection(); Statement st = conn.createStatement()) {
                    st.execute("DELETE FROM migzyz_mapping_job WHERE id = 101");
                    st.execute("INSERT INTO migzyz_mapping_job (id, project_id, job_code, job_name, mapping_type, dsl_json, version, deleted) "
                            + "VALUES (999, 10, 'JOB_CUST', '新建同名任务', 'ONE_TO_ONE', '{}', 1, 0)");
                }
                MetaBackupService.RestoreResult rrConflict = svc.restoreBackup(snap.getBackupId(), req);
                Assertions.assertEquals(1L, rrConflict.getTableCounts().get("MIGZYZ_MAPPING_JOB").longValue());
                Assertions.assertEquals("客户主表映射", queryJobName(pool, 101L));
                Assertions.assertNull(queryJobName(pool, 999L));

                // Reject non-prefixed arbitrary file download/delete and unsafe workDir root as backupDir
                Assertions.assertThrows(Exception.class, () -> svc.downloadBackup("meta-store", true));
                MetaBackupService.BackupConfig badCfg = new MetaBackupService.BackupConfig();
                badCfg.setBackupDir(tempDir.toAbsolutePath().toString());
                Assertions.assertThrows(Exception.class, () -> svc.updateConfig(badCfg));
            } finally {
                svc.shutdown();
            }
        }
    }

    private long queryCount(HikariDataSource pool, String table) throws Exception {
        try (Connection c = pool.getConnection();
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + table)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private String queryJobName(HikariDataSource pool, long id) throws Exception {
        try (Connection c = pool.getConnection();
             PreparedStatement ps = c.prepareStatement("SELECT job_name FROM migzyz_mapping_job WHERE id = ?")) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }
}
