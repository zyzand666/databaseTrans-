package com.company.migrator;

import com.company.migrator.datasource.DynamicDataSourceManager;
import com.company.migrator.entity.MigDatasource;
import com.company.migrator.entity.MigMappingJob;
import com.company.migrator.entity.MigProject;
import com.company.migrator.service.CoverageAuditService;
import com.company.migrator.service.CoverageAuditService.ColumnCoverageDetail;
import com.company.migrator.service.CoverageAuditService.IgnoreTablesReq;
import com.company.migrator.service.CoverageAuditService.SourceColumnCoverageItem;
import com.company.migrator.service.CoverageAuditService.TableCoverageReport;
import com.company.migrator.service.DatasourceService;
import com.company.migrator.service.DemoSandboxService;
import com.company.migrator.service.MappingJobService;
import com.company.migrator.service.ProjectService;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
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
public class CoverageAuditServiceTest {

    @TempDir
    static Path tempWorkDir;

    @DynamicPropertySource
    static void overrideProps(DynamicPropertyRegistry registry) {
        registry.add("migrator.work-dir", () -> tempWorkDir.toAbsolutePath().toString());
        registry.add("migrator.drivers-dir", () -> tempWorkDir.resolve("drivers").toAbsolutePath().toString());
    }

    @Autowired
    private DemoSandboxService demoSandboxService;

    @Autowired
    private CoverageAuditService coverageAuditService;

    @Autowired
    private MappingJobService mappingJobService;

    @Autowired
    private ProjectService projectService;

    @Autowired
    private DatasourceService datasourceService;

    @Autowired
    private DynamicDataSourceManager dsManager;

    @Test
    void testTableAndColumnCoverageOnDemoSandbox() {
        DemoSandboxService.DemoInitResult init = demoSandboxService.initDemoSandbox();
        Long projectId = init.getProjectId();

        // 1. Table-level coverage should detect base + JOIN tables (OLD_CUSTOMER, OLD_CUSTOMER_EXT, OLD_ORDER)
        TableCoverageReport report = coverageAuditService.getTableCoverage(projectId);
        Assertions.assertEquals(3, report.getTotalSourceTables());
        Assertions.assertEquals(3, report.getMappedCount(), "JOIN table OLD_CUSTOMER_EXT must also count as MAPPED");
        Assertions.assertEquals(0, report.getUnmappedCount());
        Assertions.assertEquals(100.0, report.getEffectiveCoveragePct(), 0.01);

        // 2. Column-level lineage analysis on OLD_CUSTOMER (used in JOIN + 1:N + DICT + EXPR + ID_MAP)
        ColumnCoverageDetail custCols = coverageAuditService.getColumnCoverage(projectId, "OLD_CUSTOMER");
        Assertions.assertTrue(custCols.getTotalColumns() >= 5);
        Assertions.assertTrue(custCols.getMappedColumns() >= 4,
                "Expected >=4 mapped columns on OLD_CUSTOMER, got " + custCols.getMappedColumns());
        boolean sawDictOrExpr = false;
        for (SourceColumnCoverageItem c : custCols.getColumns()) {
            if (c.getUsages() != null && c.getUsages().stream()
                    .anyMatch(u -> "DICT".equals(u.getUsageType()) || "EXPR".equals(u.getUsageType())
                            || "ID_MAP".equals(u.getUsageType()) || "DIRECT".equals(u.getUsageType()))) {
                sawDictOrExpr = true;
            }
        }
        Assertions.assertTrue(sawDictOrExpr, "Should detect DICT/EXPR/ID_MAP/DIRECT usages on OLD_CUSTOMER");

        // 3. Column-level lineage analysis on JOIN child table OLD_CUSTOMER_EXT (includes rowExplode!)
        ColumnCoverageDetail extCols = coverageAuditService.getColumnCoverage(projectId, "OLD_CUSTOMER_EXT");
        Assertions.assertTrue(extCols.getMatchedJobCount() >= 1);
        Assertions.assertTrue(extCols.getMappedColumns() >= 1,
                "Columns from JOIN child table OLD_CUSTOMER_EXT should be detected as MAPPED");

        // 4. Ignore & restore persistence round-trip
        IgnoreTablesReq markReq = new IgnoreTablesReq();
        markReq.setTables(Collections.singletonList("DUMMY_UNMAPPED_BAK"));
        markReq.setIgnored(true);
        markReq.setReason("单元测试临时忽略");
        Assertions.assertEquals(1, coverageAuditService.updateIgnoredTables(projectId, markReq));

        IgnoreTablesReq restoreReq = new IgnoreTablesReq();
        restoreReq.setTables(Collections.singletonList("DUMMY_UNMAPPED_BAK"));
        restoreReq.setIgnored(false);
        Assertions.assertEquals(1, coverageAuditService.updateIgnoredTables(projectId, restoreReq));

        // 5. CSV export includes BOM and source table rows
        String csv = coverageAuditService.exportCoverageCsv(projectId);
        Assertions.assertTrue(csv.startsWith("\uFEFF"));
        Assertions.assertTrue(csv.contains("OLD_CUSTOMER"));
        Assertions.assertTrue(csv.contains("OLD_CUSTOMER_EXT"));
        Assertions.assertTrue(csv.contains("OLD_ORDER"));

        // 6. Disabling the job for OLD_ORDER must mark its columns DISABLED_ONLY (not MAPPED!)
        List<MigMappingJob> allJobs = mappingJobService.listByProject(projectId);
        MigMappingJob orderJob = allJobs.stream()
                .filter(j -> j.getDslJson() != null && j.getDslJson().contains("OLD_ORDER"))
                .findFirst().orElseThrow(AssertionError::new);
        orderJob.setEnabled(0);
        mappingJobService.save(orderJob, "测试停用", true);

        TableCoverageReport afterDisable = coverageAuditService.getTableCoverage(projectId);
        Assertions.assertEquals(1, afterDisable.getDisabledOnlyCount());
        ColumnCoverageDetail disabledCols = coverageAuditService.getColumnCoverage(projectId, "OLD_ORDER");
        Assertions.assertEquals(0, disabledCols.getMappedColumns(),
                "Disabled job must NOT count columns as MAPPED");
        Assertions.assertTrue(disabledCols.getDisabledOnlyColumns() > 0,
                "Disabled job columns should be classified as DISABLED_ONLY");

        // Re-enable to keep sandbox clean
        orderJob.setEnabled(1);
        mappingJobService.save(orderJob, "恢复启用", true);

        // 7. Live schema drift & force-refresh test on source/target H2 DBs
        MigProject proj = projectService.getById(projectId);
        MigDatasource srcDs = datasourceService.getEntityRaw(proj.getSourceDsId());
        MigDatasource tgtDs = datasourceService.getEntityRaw(proj.getTargetDsId());
        String srcSchema = proj.getSourceSchema();
        String tgtSchema = proj.getTargetSchema();
        try (Connection sc = dsManager.getConnection(srcDs); Statement st = sc.createStatement()) {
            st.execute("CREATE TABLE " + srcSchema + ".OLD_DRIFT_ADDED (ID INT PRIMARY KEY, VAL VARCHAR(32))");
            st.execute("ALTER TABLE " + srcSchema + ".OLD_ORDER ADD COLUMN EXTRA_UNMAPPED_COL VARCHAR(64)");
        } catch (Exception e) {
            throw new RuntimeException(e);
        }

        // Cached call still sees old 3 tables; forceRefresh=true immediately detects new 4th table!
        TableCoverageReport cachedRep = coverageAuditService.getTableCoverage(projectId, false);
        Assertions.assertEquals(3, cachedRep.getTotalSourceTables());
        TableCoverageReport refreshedRep = coverageAuditService.getTableCoverage(projectId, true);
        Assertions.assertEquals(4, refreshedRep.getTotalSourceTables());
        Assertions.assertTrue(refreshedRep.getTables().stream()
                .anyMatch(t -> "OLD_DRIFT_ADDED".equalsIgnoreCase(t.getTableName()) && "UNMAPPED".equals(t.getStatus())));

        // Force-refresh column audit detects newly added source column AND dropped target table!
        try (Connection tc = dsManager.getConnection(tgtDs); Statement st = tc.createStatement()) {
            st.execute("DROP TABLE " + tgtSchema + ".biz_order");
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        ColumnCoverageDetail driftCols = coverageAuditService.getColumnCoverage(projectId, "OLD_ORDER", true);
        Assertions.assertTrue(driftCols.getColumns().stream()
                .anyMatch(c -> "EXTRA_UNMAPPED_COL".equalsIgnoreCase(c.getColumnName()) && "UNMAPPED".equals(c.getStatus())),
                "Force-refresh must detect newly added source column");
        Assertions.assertFalse(driftCols.getMissingTargets().isEmpty(),
                "Dropped target table biz_order must be reported in missingTargets");

        // Dropping source table OLD_ORDER must trigger missingSourceTables alert on force-refresh
        try (Connection sc = dsManager.getConnection(srcDs); Statement st = sc.createStatement()) {
            st.execute("DROP TABLE " + srcSchema + ".OLD_ORDER");
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        TableCoverageReport afterDropSrc = coverageAuditService.getTableCoverage(projectId, true);
        Assertions.assertTrue(afterDropSrc.getMissingSourceTables().stream()
                .anyMatch(m -> "OLD_ORDER".equalsIgnoreCase(m.getTableName())),
                "Dropped source table OLD_ORDER must be flagged in missingSourceTables");
    }
}
