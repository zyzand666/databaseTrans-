package com.company.migrator.engine;

import com.company.migrator.common.BizException;
import com.company.migrator.datasource.DynamicDataSourceManager;
import com.company.migrator.dto.dsl.MappingJobDsl;
import com.company.migrator.entity.MigDatasource;
import com.company.migrator.entity.MigProject;
import com.company.migrator.mapper.MigAuditLogMapper;
import com.company.migrator.mcp.McpSemanticAnalyzer;
import com.company.migrator.service.AuditLogService;
import com.company.migrator.service.DatasourceService;
import com.company.migrator.service.DictService;
import com.company.migrator.service.MappingJobService;
import com.company.migrator.service.MetaBackupService;
import com.company.migrator.service.MetadataService;
import com.company.migrator.spi.DialectRegistry;
import com.company.migrator.spi.impl.generic.H2Dialect;
import java.lang.reflect.Field;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.ObjectProvider;

class PostSqlExecutorTest {

    // ======================== P0-1: Nested block comments ========================

    @Test
    void testP0_nestedBlockCommentRejectedEverywhere() {
        String nestedPayload = "/* outer /* inner */ DROP TABLE t_secret; */ UPDATE t SET a = 1 WHERE id = 1";
        BizException ex1 = Assertions.assertThrows(BizException.class,
                () -> SourceSqlBuilder.stripSqlLiteralsAndComments(nestedPayload, "SQL"));
        Assertions.assertTrue(ex1.getMessage().contains("嵌套块注释"));

        PostSqlExecutor.PostSqlValidateResult vr = PostSqlExecutor.validateStatic(nestedPayload);
        Assertions.assertFalse(vr.isValid());
        Assertions.assertTrue(vr.getError().contains("嵌套块注释"));

        BizException ex2 = Assertions.assertThrows(BizException.class,
                () -> PostSqlExecutor.stripTrailingSemicolon(nestedPayload));
        Assertions.assertTrue(ex2.getMessage().contains("嵌套块注释"));

        // Nested comment inside an otherwise normal UPDATE must also be rejected
        PostSqlExecutor.PostSqlValidateResult vr2 = PostSqlExecutor.validateStatic(
                "UPDATE t SET a = 1 /* c1 /* c2 */ */ WHERE id = 1");
        Assertions.assertFalse(vr2.isValid());
        Assertions.assertTrue(vr2.getError().contains("嵌套块注释"));

        // Unclosed block comment rejected in both validateStatic & stripTrailingSemicolon
        PostSqlExecutor.PostSqlValidateResult unclosed = PostSqlExecutor.validateStatic(
                "UPDATE t SET a = 1 /* unclosed");
        Assertions.assertFalse(unclosed.isValid());
        Assertions.assertThrows(BizException.class,
                () -> PostSqlExecutor.stripTrailingSemicolon("UPDATE t SET a = 1 /* unclosed"));

        // Adjacent non-nested block comments must still pass
        PostSqlExecutor.PostSqlValidateResult adjacent = PostSqlExecutor.validateStatic(
                "/* head */ UPDATE t /* mid */ SET a = 1 WHERE id = 1 /* tail */;");
        Assertions.assertTrue(adjacent.isValid());
        Assertions.assertEquals("UPDATE", adjacent.getStatementType());
    }

    // ======================== P1-1: DM8 vs Oracle EXPLAIN ========================

    @Test
    void testP1_dm8ExplainUsesExplainNotExplainPlanFor() {
        String sql = "UPDATE t_order SET status = 'DONE' WHERE id = 1";
        Assertions.assertEquals("EXPLAIN " + sql, PostSqlExecutor.buildExplainSql("DM8", "UPDATE", sql));
        Assertions.assertEquals("EXPLAIN " + sql, PostSqlExecutor.buildExplainSql("DM", "DELETE", sql));
        Assertions.assertEquals("EXPLAIN " + sql, PostSqlExecutor.buildExplainSql("DAMENG", "UPDATE", sql));

        Assertions.assertEquals("EXPLAIN PLAN FOR " + sql, PostSqlExecutor.buildExplainSql("ORACLE", "UPDATE", sql));
        Assertions.assertEquals("EXPLAIN " + sql, PostSqlExecutor.buildExplainSql("POSTGRESQL", "UPDATE", sql));
        Assertions.assertEquals("EXPLAIN " + sql, PostSqlExecutor.buildExplainSql("OPENGAUSS", "UPDATE", sql));
        Assertions.assertEquals("EXPLAIN " + sql, PostSqlExecutor.buildExplainSql("H2", "UPDATE", sql));
        Assertions.assertEquals("EXPLAIN " + sql, PostSqlExecutor.buildExplainSql("MYSQL", "UPDATE", sql));
        Assertions.assertNull(PostSqlExecutor.buildExplainSql("MYSQL", "MERGE", sql));
    }

    // ======================== P1-2: MariaDB conditional comments ========================

    @Test
    void testP1_mariadbAndMysqlConditionalCommentsRejected() {
        PostSqlExecutor.PostSqlValidateResult r1 = PostSqlExecutor.validateStatic(
                "UPDATE t SET a = 1 /*M!100001 ; DROP TABLE t */ WHERE id = 1");
        Assertions.assertFalse(r1.isValid());

        PostSqlExecutor.PostSqlValidateResult r2 = PostSqlExecutor.validateStatic(
                "UPDATE t SET a = 1 /*m! DROP TABLE t */ WHERE id = 1");
        Assertions.assertFalse(r2.isValid());

        PostSqlExecutor.PostSqlValidateResult r3 = PostSqlExecutor.validateStatic(
                "UPDATE t SET a = 1 /*!50000 DROP TABLE t */ WHERE id = 1");
        Assertions.assertFalse(r3.isValid());
    }

    // ======================== P1-3: Oracle nq'[...]' alternative quotes ========================

    @Test
    void testP1_oracleAlternativeQuotesQAndNqRejected() {
        PostSqlExecutor.PostSqlValidateResult rNqLower = PostSqlExecutor.validateStatic(
                "UPDATE t SET memo = nq'[abc'; DROP TABLE t; --]' WHERE id = 1");
        Assertions.assertFalse(rNqLower.isValid());

        PostSqlExecutor.PostSqlValidateResult rNqUpper = PostSqlExecutor.validateStatic(
                "UPDATE t SET memo = NQ'{abc}' WHERE id = 1");
        Assertions.assertFalse(rNqUpper.isValid());

        PostSqlExecutor.PostSqlValidateResult rQ = PostSqlExecutor.validateStatic(
                "UPDATE t SET memo = q'[abc]' WHERE id = 1");
        Assertions.assertFalse(rQ.isValid());

        // Start-of-string nq'...' also rejected by stripSqlLiteralsAndComments
        Assertions.assertThrows(BizException.class,
                () -> SourceSqlBuilder.stripSqlLiteralsAndComments("nq'[abc]'", "expr"));

        // Normal Oracle N'...' national string literal and identifier ending with nq must pass
        PostSqlExecutor.PostSqlValidateResult rNormalN = PostSqlExecutor.validateStatic(
                "UPDATE t SET memo = N'中文清洗', col_nq = 'ok' WHERE id = 1");
        Assertions.assertTrue(rNormalN.isValid());
    }

    // ======================== P1-4: Placeholder injection, WARN_NO_WHERE merge & empty schema quotes ========================

    @Test
    void testP1_placeholderInjectionRejectedAndEmptySchemaQuotesCleaned() {
        String tpl = "UPDATE ${targetSchema}.${targetTable} SET status = 'OK' WHERE batch_no = '${batchNo}'";

        Assertions.assertThrows(BizException.class,
                () -> PostSqlExecutor.renderPlaceholders(tpl, "PUBLIC", "T_USER SET role=1 --", "B001"));
        Assertions.assertThrows(BizException.class,
                () -> PostSqlExecutor.renderPlaceholders(tpl, "PUBLIC /*", "T_USER", "B001"));
        Assertions.assertThrows(BizException.class,
                () -> PostSqlExecutor.renderPlaceholders(tpl, "PUBLIC", "T_USER; DROP TABLE x", "B001"));
        Assertions.assertThrows(BizException.class,
                () -> PostSqlExecutor.renderPlaceholders(tpl, "PUBLIC\".", "T_USER", "B001"));

        // validate() must also gracefully reject injected placeholder without throwing unhandled exception
        PostSqlExecutor executor = new PostSqlExecutor(Mockito.mock(DynamicDataSourceManager.class));
        PostSqlExecutor.PostSqlValidateResult injRes = executor.validate(
                null, null, "PUBLIC", "T_USER SET flag=1 --", tpl);
        Assertions.assertFalse(injRes.isValid());
        Assertions.assertNotNull(injRes.getError());

        // Empty targetSchema cleans bare and quoted schema prefixes cleanly
        Assertions.assertEquals(
                "UPDATE \"T_USER\" SET a = 1 WHERE id = 1",
                PostSqlExecutor.renderPlaceholders("UPDATE \"${targetSchema}\".\"${targetTable}\" SET a = 1 WHERE id = 1;", "", "T_USER", "B1"));
        Assertions.assertEquals(
                "UPDATE `T_USER` SET a = 1 WHERE id = 1",
                PostSqlExecutor.renderPlaceholders("UPDATE `${targetSchema}`.`${targetTable}` SET a = 1 WHERE id = 1;", "   ", "T_USER", "B1"));
        Assertions.assertEquals(
                "UPDATE [T_USER] SET a = 1 WHERE id = 1",
                PostSqlExecutor.renderPlaceholders("UPDATE [${targetSchema}].[${targetTable}] SET a = 1 WHERE id = 1;", null, "T_USER", "B1"));
        Assertions.assertEquals(
                "UPDATE T_USER SET a = 1 WHERE id = 1",
                PostSqlExecutor.renderPlaceholders("UPDATE ${targetSchema}.${targetTable} SET a = 1 WHERE id = 1;", "", "T_USER", "B1"));

        // WARN_NO_WHERE preserved and not duplicated in validate()
        PostSqlExecutor.PostSqlValidateResult noWhereRes = executor.validate(
                null, null, "PUBLIC", "T_USER", "UPDATE ${targetSchema}.${targetTable} SET flag = 1");
        Assertions.assertTrue(noWhereRes.isValid());
        Assertions.assertEquals(1, noWhereRes.getWarnings().size());
        Assertions.assertEquals(PostSqlExecutor.WARN_NO_WHERE, noWhereRes.getWarnings().get(0));
    }

    // ======================== P1-5: TRUNCATE(x, d) & qualified column names ========================

    @Test
    void testP1_truncateFunctionAndQualifiedColumnsAllowedWhileDdlStillBlocked() {
        PostSqlExecutor.PostSqlValidateResult ok1 = PostSqlExecutor.validateStatic(
                "UPDATE t_acct t SET amt = TRUNCATE(t.amt, 2), c1 = t.commit, c2 = t.grant, c3 = t.call WHERE t.id > 0");
        Assertions.assertTrue(ok1.isValid(), "Unexpected error: " + ok1.getError());
        Assertions.assertTrue(ok1.getWarnings().isEmpty());

        // Whitespace between TRUNCATE and '(' or around '.'
        PostSqlExecutor.PostSqlValidateResult ok2 = PostSqlExecutor.validateStatic(
                "UPDATE t_acct t SET amt = TRUNCATE (1.234, 1), c1 = t . commit WHERE t.id = 1");
        Assertions.assertTrue(ok2.isValid(), "Unexpected error: " + ok2.getError());

        // Real DDL / proc calls still strictly blocked
        Assertions.assertFalse(PostSqlExecutor.validateStatic("TRUNCATE TABLE t_acct").isValid());
        Assertions.assertFalse(PostSqlExecutor.validateStatic(
                "UPDATE t_acct SET a = 1 WHERE EXISTS (TRUNCATE TABLE t_acct)").isValid());
        Assertions.assertFalse(PostSqlExecutor.validateStatic("CALL my_proc()").isValid());
        Assertions.assertFalse(PostSqlExecutor.validateStatic("DROP TABLE t_acct").isValid());
    }

    // ======================== Multi-statement, WITH...SELECT & Whitelist/Blacklist ========================

    @Test
    void testStaticValidationRulesAndWithCte() {
        // Multi-statement rejected
        Assertions.assertFalse(PostSqlExecutor.validateStatic(
                "UPDATE t SET a = 1 WHERE id = 1; DELETE FROM t WHERE id = 2").isValid());

        // WITH ... SELECT rejected
        PostSqlExecutor.PostSqlValidateResult withSel = PostSqlExecutor.validateStatic(
                "WITH cte AS (SELECT id FROM t) SELECT * FROM cte");
        Assertions.assertFalse(withSel.isValid());
        Assertions.assertTrue(withSel.getError().contains("SELECT"));

        // WITH ... DELETE allowed
        PostSqlExecutor.PostSqlValidateResult withDel = PostSqlExecutor.validateStatic(
                "WITH cte AS (SELECT id FROM t WHERE flag = 0) DELETE FROM t WHERE id IN (SELECT id FROM cte)");
        Assertions.assertTrue(withDel.isValid());
        Assertions.assertEquals("WITH_DELETE", withDel.getStatementType());
        Assertions.assertTrue(withDel.getWarnings().isEmpty());

        // Pure SELECT / INTO OUTFILE / COMMIT rejected
        Assertions.assertFalse(PostSqlExecutor.validateStatic("SELECT * FROM t").isValid());
        Assertions.assertFalse(PostSqlExecutor.validateStatic("INSERT INTO t SELECT * FROM s INTO OUTFILE '/tmp/a'").isValid());
        Assertions.assertFalse(PostSqlExecutor.validateStatic("COMMIT").isValid());
        Assertions.assertFalse(PostSqlExecutor.validateStatic("BEGIN UPDATE t SET a = 1; END").isValid());

        // MERGE & ANALYZE allowed
        Assertions.assertTrue(PostSqlExecutor.validateStatic(
                "MERGE INTO t USING s ON (t.id = s.id) WHEN MATCHED THEN UPDATE SET t.v = s.v").isValid());
        PostSqlExecutor.PostSqlValidateResult analyze = PostSqlExecutor.validateStatic("ANALYZE TABLE t");
        Assertions.assertTrue(analyze.isValid());
        Assertions.assertEquals("ANALYZE", analyze.getStatementType());
    }

    // ======================== Real H2 Connection: validate() & executeOnce() ========================

    @Test
    void testRealH2ValidateExplainAndExecuteOnceWithSchemaRestore() throws Exception {
        final String url = "jdbc:h2:mem:post_sql_h2_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1";
        try (Connection setupConn = DriverManager.getConnection(url, "sa", "");
             Statement st = setupConn.createStatement()) {
            st.execute("CREATE SCHEMA BIZ_TGT");
            st.execute("CREATE TABLE BIZ_TGT.T_CLEAN (ID INT PRIMARY KEY, NAME VARCHAR(64), STATUS VARCHAR(16))");
            st.execute("INSERT INTO BIZ_TGT.T_CLEAN VALUES (1, '  Alice  ', 'RAW'), (2, '  Bob  ', 'RAW'), (3, 'Keep', 'DONE')");
        }

        DynamicDataSourceManager dsManager = Mockito.mock(DynamicDataSourceManager.class);
        Mockito.when(dsManager.getConnection(Mockito.any(MigDatasource.class)))
                .thenAnswer(inv -> DriverManager.getConnection(url, "sa", ""));

        MigDatasource ds = new MigDatasource();
        ds.setId(99L);
        ds.setDbType("H2");
        H2Dialect h2Dialect = new H2Dialect();
        PostSqlExecutor executor = new PostSqlExecutor(dsManager);

        // 1. Live EXPLAIN validate passes on valid UPDATE
        PostSqlExecutor.PostSqlValidateResult vrOk = executor.validate(
                ds, h2Dialect, "BIZ_TGT", "T_CLEAN",
                "UPDATE ${targetSchema}.${targetTable} SET NAME = TRIM(NAME), STATUS = 'CLEAN' WHERE STATUS = 'RAW';");
        Assertions.assertTrue(vrOk.isValid(), "validate error: " + vrOk.getError());
        Assertions.assertTrue(vrOk.isExplainChecked());
        Assertions.assertNull(vrOk.getExplainError());
        Assertions.assertEquals("UPDATE", vrOk.getStatementType());
        Assertions.assertFalse(vrOk.getRenderedSql().endsWith(";"));

        // 2. Live EXPLAIN validate rejects non-existent column
        PostSqlExecutor.PostSqlValidateResult vrBadCol = executor.validate(
                ds, h2Dialect, "BIZ_TGT", "T_CLEAN",
                "UPDATE ${targetSchema}.${targetTable} SET NON_EXISTENT_COL = 1 WHERE ID = 1");
        Assertions.assertFalse(vrBadCol.isValid());
        Assertions.assertTrue(vrBadCol.isExplainChecked());
        Assertions.assertNotNull(vrBadCol.getExplainError());

        // 3. executeOnce commits updates and returns exact affectedRows
        PostSqlExecutor.PostSqlRunResult runOk = executor.executeOnce(
                ds, h2Dialect, "BIZ_TGT", "T_CLEAN", "Trim & Clean",
                "UPDATE T_CLEAN SET NAME = TRIM(NAME), STATUS = 'CLEAN' WHERE STATUS = 'RAW';", 60);
        Assertions.assertTrue(runOk.isSuccess(), "executeOnce error: " + runOk.getError());
        Assertions.assertEquals(2L, runOk.getAffectedRows());

        // Verify persisted data in H2
        try (Connection verifyConn = DriverManager.getConnection(url, "sa", "");
             Statement st = verifyConn.createStatement();
             ResultSet rs = st.executeQuery("SELECT NAME, STATUS FROM BIZ_TGT.T_CLEAN WHERE ID = 1")) {
            Assertions.assertTrue(rs.next());
            Assertions.assertEquals("Alice", rs.getString(1));
            Assertions.assertEquals("CLEAN", rs.getString(2));
        }

        // 4. executeOnce error rolls back cleanly
        PostSqlExecutor.PostSqlRunResult runFail = executor.executeOnce(
                ds, h2Dialect, "BIZ_TGT", "T_CLEAN", "Bad SQL",
                "UPDATE T_CLEAN SET BAD_COL = 'X' WHERE ID = 1", 60);
        Assertions.assertFalse(runFail.isSuccess());
        Assertions.assertNotNull(runFail.getError());
    }

    // ======================== P2-3: RETURNING ResultSet row counting & timeout clamping ========================

    @Test
    void testP2_returningResultSetCountsAffectedRowsAndClampsTimeout() throws Exception {
        Connection mockConn = Mockito.mock(Connection.class);
        DatabaseMetaData mockMeta = Mockito.mock(DatabaseMetaData.class);
        Statement mockStmt = Mockito.mock(Statement.class);
        ResultSet mockRs = Mockito.mock(ResultSet.class);

        Mockito.when(mockConn.getAutoCommit()).thenReturn(true);
        Mockito.when(mockConn.getMetaData()).thenReturn(mockMeta);
        Mockito.when(mockMeta.getDatabaseProductName()).thenReturn("PostgreSQL");
        Mockito.when(mockMeta.getURL()).thenReturn("jdbc:postgresql://127.0.0.1:5432/test");
        Mockito.when(mockConn.createStatement()).thenReturn(mockStmt);

        // Simulate PG/openGauss UPDATE ... RETURNING *: execute() returns true, ResultSet has 3 rows, then no more results
        AtomicInteger rsCursor = new AtomicInteger(0);
        Mockito.when(mockRs.next()).thenAnswer(inv -> rsCursor.incrementAndGet() <= 3);
        Mockito.when(mockStmt.execute(Mockito.anyString())).thenReturn(true);
        Mockito.when(mockStmt.getResultSet()).thenReturn(mockRs);
        Mockito.when(mockStmt.getMoreResults()).thenReturn(false);
        Mockito.when(mockStmt.getLargeUpdateCount()).thenReturn(-1L);

        MappingJobDsl.PostSqlSpec spec = new MappingJobDsl.PostSqlSpec();
        spec.setId("step-ret");
        spec.setName("PG Returning");
        spec.setEnabled(true);
        spec.setTimeoutSec(999999); // exceeds MAX_TIMEOUT_SEC (86400)
        spec.setSql("UPDATE t_orders SET status = 'CLEAN' WHERE status = 'RAW' RETURNING id");

        PostSqlExecutor executor = new PostSqlExecutor(Mockito.mock(DynamicDataSourceManager.class));
        PostSqlExecutor.PostSqlRunResult res = executor.executeInBatch(
                mockConn, "POSTGRESQL", "public", "t_orders", "B20261223", spec, null, null, null);

        Assertions.assertTrue(res.isSuccess(), "Unexpected error: " + res.getError());
        Assertions.assertEquals(3L, res.getAffectedRows());
        // Verify timeout was clamped to 86400
        Mockito.verify(mockStmt).setQueryTimeout(86400);
        Mockito.verify(mockConn).commit();
    }

    // ======================== P2-1: 1:N Per-target write count resolution ========================

    @Test
    void testP2_perTargetWriteRowResolutionForOneToN() {
        Map<String, Long> counts = new HashMap<String, Long>();
        counts.put(BatchOrchestrator.targetWriteKey("PUBLIC", "T_MAIN"), 120L);
        counts.put(BatchOrchestrator.targetWriteKey("PUBLIC", "T_EXT"), 0L);

        // T_MAIN wrote 120 rows, T_EXT wrote 0 rows while job total is 120
        Assertions.assertEquals(120L, BatchOrchestrator.resolveTargetWrittenRows("PUBLIC", "T_MAIN", counts, 120L));
        Assertions.assertEquals(0L, BatchOrchestrator.resolveTargetWrittenRows("PUBLIC", "T_EXT", counts, 120L));
        // Unrecorded table falls back to job-level total write count
        Assertions.assertEquals(120L, BatchOrchestrator.resolveTargetWrittenRows("PUBLIC", "T_FALLBACK", counts, 120L));
        Assertions.assertEquals(120L, BatchOrchestrator.resolveTargetWrittenRows("PUBLIC", "T_EXT", null, 120L));
    }

    // ======================== P2-2: MappingJobService & McpSemanticAnalyzer Post-SQL checks ========================

    @Test
    void testP2_mappingJobServiceAndLintDslValidatePostSqls() {
        MappingJobDsl dsl = new MappingJobDsl();
        MappingJobDsl.SourceSpec src = new MappingJobDsl.SourceSpec();
        src.setMode("SINGLE");
        dsl.setSource(src);

        MappingJobDsl.TargetTableSpec tgt = new MappingJobDsl.TargetTableSpec();
        tgt.setTable("T_ORDERS");

        MappingJobDsl.PostSqlSpec badEnabled = new MappingJobDsl.PostSqlSpec();
        badEnabled.setName("危险删表");
        badEnabled.setEnabled(true);
        badEnabled.setSql("DROP TABLE T_ORDERS");

        MappingJobDsl.PostSqlSpec noWhereEnabled = new MappingJobDsl.PostSqlSpec();
        noWhereEnabled.setName("全表清洗");
        noWhereEnabled.setEnabled(true);
        noWhereEnabled.setSql("UPDATE T_ORDERS SET status = 'OK'");

        MappingJobDsl.PostSqlSpec badDisabled = new MappingJobDsl.PostSqlSpec();
        badDisabled.setName("已禁用步骤");
        badDisabled.setEnabled(false);
        badDisabled.setSql("DROP TABLE T_ORDERS");

        tgt.setPostSqls(Arrays.asList(badEnabled, noWhereEnabled, badDisabled));
        dsl.setTargets(Collections.singletonList(tgt));

        // 1. MappingJobService.validatePostSqlsStatic rejects invalid enabled Post-SQL
        BizException ex = Assertions.assertThrows(BizException.class,
                () -> MappingJobService.validatePostSqlsStatic(dsl));
        Assertions.assertTrue(ex.getMessage().contains("危险删表"));

        // 2. When invalid step is disabled, validatePostSqlsStatic passes
        badEnabled.setEnabled(false);
        Assertions.assertDoesNotThrow(() -> MappingJobService.validatePostSqlsStatic(dsl));

        // 3. McpSemanticAnalyzer.lintDsl catches both invalid Post-SQL error and WARN_NO_WHERE
        badEnabled.setEnabled(true);
        McpSemanticAnalyzer analyzer = new McpSemanticAnalyzer(
                Mockito.mock(MetadataService.class),
                Mockito.mock(DictService.class),
                Mockito.mock(MappingJobService.class),
                Mockito.mock(DatasourceService.class),
                Mockito.mock(DynamicDataSourceManager.class),
                Mockito.mock(DialectRegistry.class));
        MigProject proj = new MigProject();
        proj.setId(1L);
        proj.setTargetSchema("PUBLIC");

        Map<String, Object> report = analyzer.lintDsl(proj, dsl);
        @SuppressWarnings("unchecked")
        List<String> warnings = (List<String>) report.get("warnings");
        Assertions.assertNotNull(warnings);
        Assertions.assertTrue(warnings.stream().anyMatch(w -> w.contains("危险删表") && w.contains("语法错误")),
                "Expected lint error for invalid Post-SQL, got: " + warnings);
        Assertions.assertTrue(warnings.stream().anyMatch(w -> w.contains("全表清洗") && w.contains(PostSqlExecutor.WARN_NO_WHERE)),
                "Expected lint warning for missing WHERE, got: " + warnings);
        Assertions.assertFalse(warnings.stream().anyMatch(w -> w.contains("已禁用步骤")),
                "Disabled Post-SQL should not trigger lint issues");
    }

    // ======================== P2-3: AuditLogService skips backup trigger on POST_SQL_VALIDATE ========================

    @Test
    void testP2_auditLogServiceSkipsBackupNotificationForPostSqlValidate() throws Exception {
        MigAuditLogMapper mapper = Mockito.mock(MigAuditLogMapper.class);
        MetaBackupService backupSvc = Mockito.mock(MetaBackupService.class);
        @SuppressWarnings("unchecked")
        ObjectProvider<MetaBackupService> provider = Mockito.mock(ObjectProvider.class);
        Mockito.when(provider.getIfAvailable()).thenReturn(backupSvc);

        AuditLogService auditSvc = new AuditLogService(mapper);
        try {
            Field f = AuditLogService.class.getDeclaredField("metaBackupServiceProvider");
            f.setAccessible(true);
            f.set(auditSvc, provider);

            // Read-only pre-check POST_SQL_VALIDATE must NOT notify backup service
            auditSvc.recordSuccess("JOB", "POST_SQL_VALIDATE", "T_ORDERS", 1L, "预检通过");
            Mockito.verify(backupSvc, Mockito.never()).notifyConfigChanged(Mockito.anyString());

            // Real state-changing action must still notify backup service
            auditSvc.recordSuccess("JOB", "POST_SQL_EXECUTE", "T_ORDERS", 1L, "试跑成功");
            Mockito.verify(backupSvc, Mockito.times(1)).notifyConfigChanged(Mockito.contains("POST_SQL_EXECUTE"));
        } finally {
            auditSvc.shutdown();
        }
    }

    // ======================== Pre-SQL & Post-SQL phase normalization, resume guard & overall status ========================

    @Test
    void testPrePostPhaseNormalizationAndResumeSkipGuard() {
        Assertions.assertEquals("POST", MappingJobDsl.normalizePostSqlPhase(null));
        Assertions.assertEquals("POST", MappingJobDsl.normalizePostSqlPhase(""));
        Assertions.assertEquals("POST", MappingJobDsl.normalizePostSqlPhase("POST"));
        Assertions.assertEquals("POST", MappingJobDsl.normalizePostSqlPhase("unknown"));
        Assertions.assertEquals("PRE", MappingJobDsl.normalizePostSqlPhase("PRE"));
        Assertions.assertEquals("PRE", MappingJobDsl.normalizePostSqlPhase(" pre "));

        PostSqlExecutor.PostSqlExecItem preOk = new PostSqlExecutor.PostSqlExecItem();
        preOk.setPhase("PRE");
        preOk.setStatus("SUCCESS");

        PostSqlExecutor.PostSqlExecItem preFail = new PostSqlExecutor.PostSqlExecItem();
        preFail.setPhase("PRE");
        preFail.setStatus("FAILED");

        PostSqlExecutor.PostSqlExecItem postOk = new PostSqlExecutor.PostSqlExecItem();
        postOk.setPhase("POST");
        postOk.setStatus("SUCCESS");

        PostSqlExecutor.PostSqlExecItem postWarn = new PostSqlExecutor.PostSqlExecItem();
        postWarn.setPhase("POST");
        postWarn.setStatus("WARN_FAILED");

        // extractPreSqlItems filters only PRE items
        List<PostSqlExecutor.PostSqlExecItem> onlyPre = BatchOrchestrator.extractPreSqlItems(
                Arrays.asList(preOk, postOk, preFail));
        Assertions.assertEquals(2, onlyPre.size());

        // Resume skip guard: skip when completed shards exist OR previous PRE succeeded without failures
        Assertions.assertTrue(BatchOrchestrator.shouldSkipPreSqlOnResume(Collections.<PostSqlExecutor.PostSqlExecItem>emptyList(), true));
        Assertions.assertTrue(BatchOrchestrator.shouldSkipPreSqlOnResume(Collections.singletonList(preOk), false));
        // Must NOT skip when previous PRE failed and no shards completed
        Assertions.assertFalse(BatchOrchestrator.shouldSkipPreSqlOnResume(Arrays.asList(preOk, preFail), false));
        Assertions.assertFalse(BatchOrchestrator.shouldSkipPreSqlOnResume(Collections.<PostSqlExecutor.PostSqlExecItem>emptyList(), false));

        // Combined overall status across PRE + POST items
        Assertions.assertEquals("SUCCESS", BatchOrchestrator.computeCleanSqlOverallStatus(Arrays.asList(preOk, postOk), false));
        Assertions.assertEquals("PARTIAL_WARN", BatchOrchestrator.computeCleanSqlOverallStatus(Arrays.asList(preOk, postWarn), false));
        Assertions.assertEquals("FAILED", BatchOrchestrator.computeCleanSqlOverallStatus(Arrays.asList(preFail, postOk), false));
        Assertions.assertEquals("FAILED", BatchOrchestrator.computeCleanSqlOverallStatus(Arrays.asList(preOk), true));

        // Validation message distinguishes PRE vs POST
        MappingJobDsl dsl = new MappingJobDsl();
        MappingJobDsl.TargetTableSpec tgt = new MappingJobDsl.TargetTableSpec();
        tgt.setTable("T_ORDERS");
        MappingJobDsl.PostSqlSpec badPre = new MappingJobDsl.PostSqlSpec();
        badPre.setName("清理老数据");
        badPre.setPhase("PRE");
        badPre.setEnabled(true);
        badPre.setSql("TRUNCATE TABLE T_ORDERS");
        tgt.setPostSqls(Collections.singletonList(badPre));
        dsl.setTargets(Collections.singletonList(tgt));

        BizException preEx = Assertions.assertThrows(BizException.class,
                () -> MappingJobService.validatePostSqlsStatic(dsl));
        Assertions.assertTrue(preEx.getMessage().contains("迁前清洗 SQL"), "Unexpected msg: " + preEx.getMessage());
    }
}
