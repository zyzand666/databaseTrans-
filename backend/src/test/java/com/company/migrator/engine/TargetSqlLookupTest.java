package com.company.migrator.engine;

import com.company.migrator.common.SnowflakeIdGenerator;
import com.company.migrator.datasource.DynamicDataSourceManager;
import com.company.migrator.dto.dsl.MappingJobDsl;
import com.company.migrator.entity.MigDatasource;
import com.company.migrator.spi.impl.generic.H2Dialect;
import com.company.migrator.spi.model.CanonicalType;
import com.company.migrator.spi.model.ColumnMeta;
import com.company.migrator.spi.model.RowData;
import com.company.migrator.spi.model.RowSchema;
import com.company.migrator.spi.model.TargetRow;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.mockito.invocation.InvocationOnMock;
import org.mockito.stubbing.Answer;

class TargetSqlLookupTest {

    @Test
    void testTargetRowWithCtxReuseAndTargetSqlWithOrderByAndCache() throws Exception {
        final String url = "jdbc:h2:mem:target_sql_lookup_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1";
        try (Connection keepAlive = DriverManager.getConnection(url, "sa", "")) {
            try (Statement st = keepAlive.createStatement()) {
                st.execute("CREATE SCHEMA TMSDB_MOVE");
                st.execute("CREATE TABLE TMSDB_MOVE.LON_RATING_INFO ("
                        + "CLTNO VARCHAR(32), RATING_NBR VARCHAR(32), CREDIT_LEVEL VARCHAR(16), ENDDATE VARCHAR(16))");
                st.execute("INSERT INTO TMSDB_MOVE.LON_RATING_INFO VALUES ('C001', 'PJ250101000001', 'A',  '2025-01-01')");
                st.execute("INSERT INTO TMSDB_MOVE.LON_RATING_INFO VALUES ('C001', 'PJ261222000009', 'AA', '2026-12-22')");
                st.execute("INSERT INTO TMSDB_MOVE.LON_RATING_INFO VALUES ('C002', 'PJ260601000003', 'B',  '2026-06-01')");
            }

            final AtomicInteger connOpens = new AtomicInteger(0);
            DynamicDataSourceManager dsManager = Mockito.mock(DynamicDataSourceManager.class);
            Mockito.when(dsManager.getConnection(Mockito.any(MigDatasource.class))).thenAnswer(new Answer<Connection>() {
                @Override
                public Connection answer(InvocationOnMock invocation) throws Throwable {
                    connOpens.incrementAndGet();
                    return DriverManager.getConnection(url, "sa", "");
                }
            });

            MigDatasource tgtDs = new MigDatasource();
            tgtDs.setDbType("H2");
            TargetLookupCache cache = new TargetLookupCache(dsManager, tgtDs, new H2Dialect(), "TMSDB_MOVE");

            // Build DSL simulating user's exact scenario:
            // $ctx.rating = targetRow("SELECT RATING_NBR, CREDIT_LEVEL FROM TMSDB_MOVE.LON_RATING_INFO WHERE CLTNO = ? ORDER BY ENDDATE DESC", t0.CLTNO)
            // Target fields: RATING_NBR, CREDIT_LEVEL from $ctx.rating + SCALAR_LEVEL from targetSql
            MappingJobDsl dsl = new MappingJobDsl();
            MappingJobDsl.ContextVarSpec cv = new MappingJobDsl.ContextVarSpec();
            cv.setName("rating");
            cv.setExpr("targetRow(\"SELECT RATING_NBR, CREDIT_LEVEL FROM TMSDB_MOVE.LON_RATING_INFO WHERE CLTNO = ? ORDER BY ENDDATE DESC\", t0.CLTNO)");
            dsl.setContextVars(Collections.singletonList(cv));

            MappingJobDsl.TargetTableSpec tgt = new MappingJobDsl.TargetTableSpec();
            tgt.setTargetId("t1");
            tgt.setTable("NEW_APP");

            MappingJobDsl.FieldMappingSpec fm1 = new MappingJobDsl.FieldMappingSpec();
            fm1.setTargetCol("RATING_NBR");
            fm1.setMode("EXPR");
            fm1.setExpr("$ctx.rating != nil ? $ctx.rating.RATING_NBR : nil");

            MappingJobDsl.FieldMappingSpec fm2 = new MappingJobDsl.FieldMappingSpec();
            fm2.setTargetCol("CREDIT_LEVEL");
            fm2.setMode("EXPR");
            fm2.setExpr("$ctx.rating != nil ? $ctx.rating.credit_level : 'NONE'");

            MappingJobDsl.FieldMappingSpec fm3 = new MappingJobDsl.FieldMappingSpec();
            fm3.setTargetCol("DIRECT_SCALAR");
            fm3.setMode("EXPR");
            fm3.setExpr("targetSql(\"SELECT RATING_NBR FROM LON_RATING_INFO WHERE CLTNO = ? ORDER BY ENDDATE DESC\", t0.CLTNO)");

            tgt.setFieldMappings(Arrays.asList(fm1, fm2, fm3));
            dsl.setTargets(Collections.singletonList(tgt));

            List<ColumnMeta> tgtMetas = Arrays.asList(
                    colMeta("RATING_NBR"), colMeta("CREDIT_LEVEL"), colMeta("DIRECT_SCALAR"));
            Map<String, List<ColumnMeta>> tgtColMap = Collections.singletonMap("t1", tgtMetas);

            RowSchema schema = new RowSchema(
                    Collections.singletonList("t0.CLTNO"),
                    Collections.singletonList(CanonicalType.STRING));
            TransformEngine engine = new TransformEngine(new SnowflakeIdGenerator(1L));
            TransformEngine.PreparedTransformPlan plan = engine.preparePlan(schema, dsl, tgtColMap);
            TransformEngine.TransformContext ctx = new TransformEngine.TransformContext(
                    new SequenceBlockAllocator().newShardSequenceView(), null, null, cache);

            // Row 1: C001 -> must pick latest 2026-12-22 row (PJ261222000009, AA)
            RowData r1 = new RowData(1);
            r1.set(0, "C001");
            TransformEngine.TransformResult tr1 = engine.transformRow(r1, schema, dsl, tgtColMap, new H2Dialect().typeMapper(), ctx, plan);
            TargetRow out1 = tr1.getRowsByTarget().get("t1").get(0);
            Assertions.assertEquals("PJ261222000009", out1.getValues()[0]);
            Assertions.assertEquals("AA", out1.getValues()[1]);
            Assertions.assertEquals("PJ261222000009", out1.getValues()[2]);
            int opensAfterRow1 = connOpens.get();
            Assertions.assertEquals(2, opensAfterRow1); // 1 for targetRow + 1 for targetSql

            // Row 2: C001 again -> 100% cache hit, zero extra DB queries!
            RowData r2 = new RowData(1);
            r2.set(0, "C001");
            TransformEngine.TransformResult tr2 = engine.transformRow(r2, schema, dsl, tgtColMap, new H2Dialect().typeMapper(), ctx, plan);
            TargetRow out2 = tr2.getRowsByTarget().get("t1").get(0);
            Assertions.assertEquals("PJ261222000009", out2.getValues()[0]);
            Assertions.assertEquals("AA", out2.getValues()[1]);
            Assertions.assertEquals(opensAfterRow1, connOpens.get());

            // Row 3: C999 (not found) -> null & default 'NONE', also cached
            RowData r3 = new RowData(1);
            r3.set(0, "C999");
            TransformEngine.TransformResult tr3 = engine.transformRow(r3, schema, dsl, tgtColMap, new H2Dialect().typeMapper(), ctx, plan);
            TargetRow out3 = tr3.getRowsByTarget().get("t1").get(0);
            Assertions.assertNull(out3.getValues()[0]);
            Assertions.assertEquals("NONE", out3.getValues()[1]);
            Assertions.assertNull(out3.getValues()[2]);
        }
    }

    @Test
    void testRejectsNonReadOnlyTargetSql() {
        Assertions.assertThrows(Exception.class, () ->
                TargetLookupCache.validateReadOnlyTargetQuery("DELETE FROM LON_RATING_INFO WHERE CLTNO = ?"));
        Assertions.assertThrows(Exception.class, () ->
                TargetLookupCache.validateReadOnlyTargetQuery("SELECT 1 FROM DUAL; DROP TABLE T"));
        // Quoted identifier containing single-quote must NOT bypass writable CTE / DML detection
        Assertions.assertThrows(Exception.class, () ->
                TargetLookupCache.validateReadOnlyTargetQuery(
                        "WITH x AS (SELECT 1 AS \"a'\"), d AS (DELETE FROM LON_RATING_INFO RETURNING *) SELECT '1' AS \"b'\" FROM d"));
        // Oracle alternative quote syntax q'[...]' must be rejected
        Assertions.assertThrows(Exception.class, () ->
                TargetLookupCache.validateReadOnlyTargetQuery("SELECT q'[hello]' FROM DUAL"));
        Assertions.assertDoesNotThrow(() ->
                TargetLookupCache.validateReadOnlyTargetQuery(
                        "SELECT RATING_NBR, CREDIT_LEVEL FROM TMSDB_MOVE.LON_RATING_INFO WHERE CLTNO = ? ORDER BY TO_DATE(ENDDATE, 'yyyy-MM-dd') DESC"));
        Assertions.assertThrows(Exception.class, () ->
                TargetLookupCache.validateReadOnlyQuery("UPDATE OLD_SYS_PARAM SET VAL = '1'", "sourceSql/sourceRow"));
        // CR (\r) line-comment terminator must NOT hide trailing statements or DML
        Assertions.assertThrows(Exception.class, () ->
                TargetLookupCache.validateReadOnlyQuery("SELECT 1 -- hi\r; SELECT 2", true));
        Assertions.assertThrows(Exception.class, () ->
                TargetLookupCache.validateReadOnlyQuery("SELECT 1 -- hi\rDELETE FROM OLD_SYS_PARAM", true));
        Assertions.assertThrows(Exception.class, () ->
                SourceSqlBuilder.validateReadOnlyFragment("1=1 -- hi\r; SELECT 2", "whereClause"));
        Assertions.assertThrows(Exception.class, () ->
                SourceSqlBuilder.validateReadOnlyFragment("1=1 -- hi\rDELETE FROM T", "whereClause"));
        // Leading CR line-comment before read-only SELECT is allowed, before DELETE is blocked
        Assertions.assertDoesNotThrow(() ->
                TargetLookupCache.validateReadOnlyQuery("-- header\rSELECT 1 FROM DUAL", true));
        Assertions.assertThrows(Exception.class, () ->
                TargetLookupCache.validateReadOnlyQuery("-- header\rDELETE FROM T", true));
        // PostgreSQL FOR NO KEY UPDATE locking clause must be rejected
        Assertions.assertThrows(Exception.class, () ->
                TargetLookupCache.validateReadOnlyQuery("SELECT ID FROM T FOR NO KEY UPDATE", false));
        Assertions.assertThrows(Exception.class, () ->
                SourceSqlBuilder.validateReadOnlyFragment("SELECT ID FROM T FOR NO KEY UPDATE", "CUSTOM_SQL"));
    }

    @Test
    void testValidateLookupCallsAndExpressionEscapeBypassAndConcatenation() {
        TransformEngine engine = new TransformEngine(new SnowflakeIdGenerator(3L));

        // 1. Aviator LF / CR / unicode-CR / unicode-LF unescape bypasses MUST be caught statically
        Assertions.assertFalse(TransformEngine.validateLookupCallsInExpr(
                "sourceSql('SELECT 1 -- hi\\n; DELETE FROM T')").isEmpty());
        Assertions.assertFalse(TransformEngine.validateLookupCallsInExpr(
                "sourceSql('SELECT 1 -- hi\\r; DELETE FROM T')").isEmpty());
        Assertions.assertFalse(TransformEngine.validateLookupCallsInExpr(
                "sourceSql('SELECT 1 -- hi\\u000d; DELETE FROM T')").isEmpty());
        Assertions.assertFalse(TransformEngine.validateLookupCallsInExpr(
                "targetRow('SELECT 1 -- hi\\u000aDELETE FROM T')").isEmpty());

        // 2. Dynamic '+' concatenation, variable first arg, and #{...} interpolation MUST be blocked
        Assertions.assertFalse(TransformEngine.validateLookupCallsInExpr(
                "sourceSql('SELECT X FROM ' + t0.TBL)").isEmpty());
        Assertions.assertFalse(TransformEngine.validateLookupCallsInExpr(
                "targetRow(t0.SQL_COL)").isEmpty());
        Assertions.assertFalse(TransformEngine.validateLookupCallsInExpr(
                "sourceSql('SELECT #{t0.COL} FROM T')").isEmpty());

        // 3. Valid static read-only SQL (including escaped single quotes & Aviator ## comments) MUST pass
        Assertions.assertTrue(TransformEngine.validateLookupCallsInExpr(
                "sourceSql('SELECT PARAM_VAL FROM OLD_SYS_PARAM WHERE PARAM_CODE = \\'ORG_PREFIX\\'')").isEmpty());
        Assertions.assertTrue(TransformEngine.validateLookupCallsInExpr(
                "## sourceSql('DELETE FROM T')\n'safe_literal'").isEmpty());

        // 4. TransformEngine.validateExpression must reject DML, '+' concatenation, and escape bypasses
        TransformEngine.ExprValidationResult dmlRes = engine.validateExpression(
                "sourceSql('DELETE FROM OLD_SYS_PARAM WHERE ID = ?', t0.ID)", "expr");
        Assertions.assertFalse(dmlRes.isValid());
        TransformEngine.ExprValidationResult concatRes = engine.validateExpression(
                "targetSql('SELECT 1 FROM ' + t0.TBL)", "expr");
        Assertions.assertFalse(concatRes.isValid());
        TransformEngine.ExprValidationResult crBypassRes = engine.validateExpression(
                "sourceSql('SELECT 1 -- hi\\u000d; SELECT 2')", "expr");
        Assertions.assertFalse(crBypassRes.isValid());
        TransformEngine.ExprValidationResult validRes = engine.validateExpression(
                "sourceSql('SELECT PARAM_VAL FROM OLD_SYS_PARAM WHERE CODE = ?', t0.CODE)", "expr");
        Assertions.assertTrue(validRes.isValid());

        // 5. evalExpressionSandbox must reject unsafe lookup calls before execution
        List<TransformEngine.ExprEvalItem> blocked = engine.evalExpressionSandbox(
                "sourceSql('SELECT 1 -- hi\\r; DELETE FROM T')",
                "expr",
                Collections.singletonList(Collections.<String, Object>singletonMap("t0.ID", "1")),
                null);
        Assertions.assertEquals(1, blocked.size());
        Assertions.assertFalse(blocked.get(0).isOk());
        Assertions.assertNotNull(blocked.get(0).getError());

        // 6. preparePlan must reject unsafe lookup SQL in effective mappings (while still skipping empty-targetCol placeholders)
        MappingJobDsl badDsl = new MappingJobDsl();
        MappingJobDsl.TargetTableSpec tgt = new MappingJobDsl.TargetTableSpec();
        tgt.setTargetId("t1");
        tgt.setTable("NEW_TBL");
        MappingJobDsl.FieldMappingSpec badFm = new MappingJobDsl.FieldMappingSpec();
        badFm.setTargetCol("COL_A");
        badFm.setMode("EXPR");
        badFm.setExpr("targetSql('DELETE FROM NEW_TBL')");
        tgt.setFieldMappings(Collections.singletonList(badFm));
        badDsl.setTargets(Collections.singletonList(tgt));
        RowSchema schema = new RowSchema(Collections.singletonList("t0.ID"), Collections.singletonList(CanonicalType.STRING));
        Assertions.assertThrows(IllegalArgumentException.class, () ->
                engine.preparePlan(schema, badDsl, Collections.<String, List<ColumnMeta>>emptyMap()));
    }

    @Test
    void testQueryRowCaseInsensitiveWithoutDuplicateKeysAndSandboxMissingTableError() throws Exception {
        final String url = "jdbc:h2:mem:lookup_ci_and_err_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1";
        try (Connection keepAlive = DriverManager.getConnection(url, "sa", "")) {
            try (Statement st = keepAlive.createStatement()) {
                st.execute("CREATE SCHEMA TEST_SC");
                st.execute("CREATE TABLE TEST_SC.SAMPLE_STATS (CODE VARCHAR(32), CNT INT)");
                st.execute("INSERT INTO TEST_SC.SAMPLE_STATS VALUES ('A', 2)");
            }

            final AtomicInteger connOpens = new AtomicInteger(0);
            DynamicDataSourceManager dsManager = Mockito.mock(DynamicDataSourceManager.class);
            Mockito.when(dsManager.getConnection(Mockito.any(MigDatasource.class))).thenAnswer(new Answer<Connection>() {
                @Override
                public Connection answer(InvocationOnMock invocation) throws Throwable {
                    connOpens.incrementAndGet();
                    return DriverManager.getConnection(url, "sa", "");
                }
            });

            MigDatasource ds = new MigDatasource();
            ds.setDbType("H2");
            TargetLookupCache sourceCache = new TargetLookupCache(dsManager, ds, new H2Dialect(), "TEST_SC", "sourceSql/sourceRow");

            // 1. queryRow returns case-insensitive map with NO duplicate keys in keySet/entrySet/JSON
            Map<String, Object> row = sourceCache.queryRow(
                    "SELECT CODE, CNT FROM TEST_SC.SAMPLE_STATS WHERE CODE = ?", new Object[]{"A"});
            Assertions.assertNotNull(row);
            Assertions.assertEquals(2, row.size());
            Assertions.assertEquals(2, row.keySet().size());
            Assertions.assertEquals(2, row.entrySet().size());
            Assertions.assertEquals("A", row.get("CODE"));
            Assertions.assertEquals("A", row.get("code"));
            Assertions.assertEquals("A", row.get("Code"));
            Assertions.assertTrue(row.containsKey("cnt"));
            Assertions.assertTrue(row.containsKey("CNT"));
            Assertions.assertEquals(2, ((Number) row.get("cnt")).intValue());
            String json = new ObjectMapper().writeValueAsString(row);
            Assertions.assertEquals("{\"CODE\":\"A\",\"CNT\":2}", json);

            // 2. Sandbox evaluation with nonexistent table must return ok=false with clear error message
            //    and deterministic SQL error caching must prevent repeated DB opens across sample rows
            connOpens.set(0);
            TransformEngine engine = new TransformEngine(new SnowflakeIdGenerator(4L));
            List<Map<String, Object>> twoRows = Arrays.asList(
                    Collections.<String, Object>singletonMap("t0.ID", "1"),
                    Collections.<String, Object>singletonMap("t0.ID", "2")
            );
            List<TransformEngine.ExprEvalItem> sandboxItems = engine.evalExpressionSandbox(
                    "sourceSql('SELECT X FROM NO_SUCH_TABLE WHERE ID = ?', t0.ID)",
                    "expr",
                    twoRows,
                    null,
                    null,
                    null,
                    sourceCache,
                    null);
            Assertions.assertEquals(2, sandboxItems.size());
            Assertions.assertFalse(sandboxItems.get(0).isOk());
            Assertions.assertNotNull(sandboxItems.get(0).getError());
            Assertions.assertTrue(sandboxItems.get(0).getError().contains("sourceSql/sourceRow"));
            Assertions.assertFalse(sandboxItems.get(1).isOk());
            Assertions.assertNotNull(sandboxItems.get(1).getError());
            Assertions.assertEquals(1, connOpens.get(), "Deterministic SQL error must be cached to prevent query storm");

            // 3. Batch mode (failFast=false) keeps graceful null fallback and also hits cached error with 0 extra DB opens
            Assertions.assertNull(sourceCache.queryScalar("SELECT X FROM NO_SUCH_TABLE WHERE ID = ?", new Object[]{"3"}));
            Assertions.assertEquals(1, connOpens.get());
        }
    }

    @Test
    void testSourceRowAndSourceSqlAgainstSeparateSourceDbWithCacheAndSandbox() throws Exception {
        final String srcUrl = "jdbc:h2:mem:source_sql_lookup_src_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1";
        final String tgtUrl = "jdbc:h2:mem:source_sql_lookup_tgt_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1";
        try (Connection keepSrc = DriverManager.getConnection(srcUrl, "sa", "");
             Connection keepTgt = DriverManager.getConnection(tgtUrl, "sa", "")) {
            try (Statement st = keepSrc.createStatement()) {
                st.execute("CREATE SCHEMA OLD_DB");
                st.execute("CREATE TABLE OLD_DB.OLD_SYS_PARAM ("
                        + "PARAM_CODE VARCHAR(32), PARAM_VAL VARCHAR(64), UNIT VARCHAR(16))");
                st.execute("INSERT INTO OLD_DB.OLD_SYS_PARAM VALUES ('FX_USD', '7.25', 'CNY')");
                st.execute("INSERT INTO OLD_DB.OLD_SYS_PARAM VALUES ('ORG_PREFIX', 'HQ', 'TEXT')");
            }
            try (Statement st = keepTgt.createStatement()) {
                st.execute("CREATE SCHEMA NEW_DB");
                st.execute("CREATE TABLE NEW_DB.NEW_DICT (CODE VARCHAR(32), NAME VARCHAR(64))");
                st.execute("INSERT INTO NEW_DB.NEW_DICT VALUES ('A', 'ACTIVE')");
            }

            final AtomicInteger srcOpens = new AtomicInteger(0);
            final AtomicInteger tgtOpens = new AtomicInteger(0);
            MigDatasource srcDs = new MigDatasource();
            srcDs.setId(101L);
            srcDs.setDbType("H2");
            MigDatasource tgtDs = new MigDatasource();
            tgtDs.setId(202L);
            tgtDs.setDbType("H2");

            DynamicDataSourceManager dsManager = Mockito.mock(DynamicDataSourceManager.class);
            Mockito.when(dsManager.getConnection(Mockito.any(MigDatasource.class))).thenAnswer(new Answer<Connection>() {
                @Override
                public Connection answer(InvocationOnMock invocation) throws Throwable {
                    MigDatasource ds = invocation.getArgument(0);
                    if (ds != null && Long.valueOf(101L).equals(ds.getId())) {
                        srcOpens.incrementAndGet();
                        return DriverManager.getConnection(srcUrl, "sa", "");
                    }
                    tgtOpens.incrementAndGet();
                    return DriverManager.getConnection(tgtUrl, "sa", "");
                }
            });

            TargetLookupCache targetCache = new TargetLookupCache(dsManager, tgtDs, new H2Dialect(), "NEW_DB", "targetSql/targetRow");
            TargetLookupCache sourceCache = new TargetLookupCache(dsManager, srcDs, new H2Dialect(), "OLD_DB", "sourceSql/sourceRow");

            MappingJobDsl dsl = new MappingJobDsl();
            MappingJobDsl.ContextVarSpec cv = new MappingJobDsl.ContextVarSpec();
            cv.setName("fx");
            cv.setExpr("sourceRow(\"SELECT PARAM_VAL, UNIT FROM OLD_SYS_PARAM WHERE PARAM_CODE = ?\", 'FX_USD')");
            dsl.setContextVars(Collections.singletonList(cv));

            MappingJobDsl.TargetTableSpec tgt = new MappingJobDsl.TargetTableSpec();
            tgt.setTargetId("t1");
            tgt.setTable("NEW_BIZ");

            MappingJobDsl.FieldMappingSpec fm1 = new MappingJobDsl.FieldMappingSpec();
            fm1.setTargetCol("FX_RATE");
            fm1.setMode("EXPR");
            fm1.setExpr("$ctx.fx != nil ? $ctx.fx.PARAM_VAL : nil");

            MappingJobDsl.FieldMappingSpec fm2 = new MappingJobDsl.FieldMappingSpec();
            fm2.setTargetCol("FX_UNIT");
            fm2.setMode("EXPR");
            fm2.setExpr("$ctx.fx != nil ? $ctx.fx.unit : nil");

            MappingJobDsl.FieldMappingSpec fm3 = new MappingJobDsl.FieldMappingSpec();
            fm3.setTargetCol("PREFIX");
            fm3.setMode("EXPR");
            fm3.setExpr("sourceSql(\"SELECT PARAM_VAL FROM OLD_SYS_PARAM WHERE PARAM_CODE = 'ORG_PREFIX'\")");

            MappingJobDsl.FieldMappingSpec fm4 = new MappingJobDsl.FieldMappingSpec();
            fm4.setTargetCol("TGT_NAME");
            fm4.setMode("EXPR");
            fm4.setExpr("targetSql(\"SELECT NAME FROM NEW_DICT WHERE CODE = ?\", t0.ST)");

            tgt.setFieldMappings(Arrays.asList(fm1, fm2, fm3, fm4));
            dsl.setTargets(Collections.singletonList(tgt));

            List<ColumnMeta> tgtMetas = Arrays.asList(
                    colMeta("FX_RATE"), colMeta("FX_UNIT"), colMeta("PREFIX"), colMeta("TGT_NAME"));
            Map<String, List<ColumnMeta>> tgtColMap = Collections.singletonMap("t1", tgtMetas);

            RowSchema schema = new RowSchema(
                    Collections.singletonList("t0.ST"),
                    Collections.singletonList(CanonicalType.STRING));
            TransformEngine engine = new TransformEngine(new SnowflakeIdGenerator(2L));
            TransformEngine.PreparedTransformPlan plan = engine.preparePlan(schema, dsl, tgtColMap);
            TransformEngine.TransformContext ctx = new TransformEngine.TransformContext(
                    new SequenceBlockAllocator().newShardSequenceView(), null, null, targetCache, sourceCache);

            // Row 1: queries source DB twice (sourceRow + sourceSql) and target DB once (targetSql)
            RowData r1 = new RowData(1);
            r1.set(0, "A");
            TargetRow out1 = engine.transformRow(r1, schema, dsl, tgtColMap, new H2Dialect().typeMapper(), ctx, plan)
                    .getRowsByTarget().get("t1").get(0);
            Assertions.assertEquals("7.25", out1.getValues()[0]);
            Assertions.assertEquals("CNY", out1.getValues()[1]);
            Assertions.assertEquals("HQ", out1.getValues()[2]);
            Assertions.assertEquals("ACTIVE", out1.getValues()[3]);
            Assertions.assertEquals(2, srcOpens.get());
            Assertions.assertEquals(1, tgtOpens.get());

            // Row 2: 100% cache hit on both source & target lookups!
            RowData r2 = new RowData(1);
            r2.set(0, "A");
            TargetRow out2 = engine.transformRow(r2, schema, dsl, tgtColMap, new H2Dialect().typeMapper(), ctx, plan)
                    .getRowsByTarget().get("t1").get(0);
            Assertions.assertEquals("7.25", out2.getValues()[0]);
            Assertions.assertEquals("HQ", out2.getValues()[2]);
            Assertions.assertEquals(2, srcOpens.get());
            Assertions.assertEquals(1, tgtOpens.get());

            // Sandbox evaluation also resolves sourceSql & sourceRow against sourceCache
            List<TransformEngine.ExprEvalItem> evalRes = engine.evalExpressionSandbox(
                    "concat($ctx.fx.PARAM_VAL, '_', sourceSql(\"SELECT PARAM_VAL FROM OLD_SYS_PARAM WHERE PARAM_CODE = 'ORG_PREFIX'\"))",
                    "expr",
                    Collections.singletonList(Collections.<String, Object>singletonMap("t0.ST", "A")),
                    null,
                    Collections.singletonList(cv),
                    targetCache,
                    sourceCache,
                    null);
            Assertions.assertEquals(1, evalRes.size());
            Assertions.assertTrue(evalRes.get(0).isOk());
            Assertions.assertEquals("7.25_HQ", evalRes.get(0).getValue());
        }
    }

    private static ColumnMeta colMeta(String name) {
        ColumnMeta cm = new ColumnMeta();
        cm.setName(name);
        cm.setCanonicalType(CanonicalType.STRING);
        cm.setLength(64);
        cm.setNullable(true);
        return cm;
    }
}
