package com.company.migrator.service;

import com.company.migrator.common.SnowflakeIdGenerator;
import com.company.migrator.datasource.DynamicDataSourceManager;
import com.company.migrator.dto.dsl.MappingJobDsl;
import com.company.migrator.engine.PostSqlExecutor;
import com.company.migrator.engine.SequenceBlockAllocator;
import com.company.migrator.engine.TransformEngine;
import com.company.migrator.spi.impl.generic.GenericTypeMapper;
import com.company.migrator.spi.model.CanonicalType;
import com.company.migrator.spi.model.ColumnMeta;
import com.company.migrator.spi.model.RowData;
import com.company.migrator.spi.model.RowSchema;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

/**
 * Verifies backend fixes for:
 * 1) [P0-2] Built-in Aviator isTruthy(x) truthiness contract, multi-statement if-block route guards,
 *    static validation, and variable extraction (never treating isTruthy or let-locals as source columns).
 * 2) [P1-10] MappingJobService.locatePrimaryPkField & looksLikePkGenerator recognizing route-guarded PKs
 *    (ternary and if-block forms).
 * 3) [Perf & Security] PostSqlExecutor.BatchSession schema reuse & double-semicolon blocking.
 */
class RouteGuardAndTruthyContractTest {

    @Test
    void testIsTruthyBuiltInTruthinessContract() {
        TransformEngine engine = new TransformEngine(new SnowflakeIdGenerator(1));

        // Falsy values
        Assertions.assertEquals(Boolean.FALSE, evalTruthy(engine, null));
        Assertions.assertEquals(Boolean.FALSE, evalTruthy(engine, Boolean.FALSE));
        Assertions.assertEquals(Boolean.FALSE, evalTruthy(engine, 0));
        Assertions.assertEquals(Boolean.FALSE, evalTruthy(engine, 0L));
        Assertions.assertEquals(Boolean.FALSE, evalTruthy(engine, 0.0d));
        Assertions.assertEquals(Boolean.FALSE, evalTruthy(engine, Double.NaN));
        Assertions.assertEquals(Boolean.FALSE, evalTruthy(engine, BigDecimal.ZERO));
        Assertions.assertEquals(Boolean.FALSE, evalTruthy(engine, new BigDecimal("0.00")));
        Assertions.assertEquals(Boolean.FALSE, evalTruthy(engine, ""));
        Assertions.assertEquals(Boolean.FALSE, evalTruthy(engine, "   "));
        Assertions.assertEquals(Boolean.FALSE, evalTruthy(engine, "0"));
        Assertions.assertEquals(Boolean.FALSE, evalTruthy(engine, " 0 "));
        Assertions.assertEquals(Boolean.FALSE, evalTruthy(engine, "false"));
        Assertions.assertEquals(Boolean.FALSE, evalTruthy(engine, "FALSE"));
        Assertions.assertEquals(Boolean.FALSE, evalTruthy(engine, " False "));

        // Truthy values
        Assertions.assertEquals(Boolean.TRUE, evalTruthy(engine, Boolean.TRUE));
        Assertions.assertEquals(Boolean.TRUE, evalTruthy(engine, 1));
        Assertions.assertEquals(Boolean.TRUE, evalTruthy(engine, -1));
        Assertions.assertEquals(Boolean.TRUE, evalTruthy(engine, 42L));
        Assertions.assertEquals(Boolean.TRUE, evalTruthy(engine, 0.5d));
        Assertions.assertEquals(Boolean.TRUE, evalTruthy(engine, new BigDecimal("0.01")));
        Assertions.assertEquals(Boolean.TRUE, evalTruthy(engine, "1"));
        Assertions.assertEquals(Boolean.TRUE, evalTruthy(engine, "true"));
        Assertions.assertEquals(Boolean.TRUE, evalTruthy(engine, "Y"));
        Assertions.assertEquals(Boolean.TRUE, evalTruthy(engine, "active"));
    }

    private static Object evalTruthy(TransformEngine engine, Object val) {
        Map<String, Object> env = new HashMap<String, Object>();
        env.put("V", val);
        return engine.evalExpr("isTruthy(V)", env);
    }

    @Test
    void testNonBooleanRouteGuardAndMultiStmtIfGuardExecutionAndVariableExtraction() {
        TransformEngine engine = new TransformEngine(new SnowflakeIdGenerator(2));

        // 1. Non-boolean ternary guard: IS_ACTIVE is Integer 1 / 0 / null
        String ternaryExpr = "isTruthy(IS_ACTIVE) ? (tableSeq('ORD')) : nil";
        TransformEngine.ExprValidationResult tv = engine.validateExpression(ternaryExpr, "expr");
        Assertions.assertTrue(tv.isValid(), "Validation failed: " + tv.getMessage());
        List<String> tVars = engine.extractExpressionVariables(ternaryExpr);
        Assertions.assertNotNull(tVars);
        Assertions.assertTrue(tVars.contains("IS_ACTIVE"));
        Assertions.assertFalse(tVars.contains("isTruthy"), "isTruthy must not be extracted as a column variable");
        Assertions.assertFalse(tVars.contains("tableSeq"), "tableSeq must not be extracted as a column variable");

        // 2. Multi-statement if-block guard
        String multiStmtExpr = "if (isTruthy(STATUS == '1')) { let x = AMT + 1; concat(x, '-', tableSeq('ORD')) } else { nil }";
        TransformEngine.ExprValidationResult mv = engine.validateExpression(multiStmtExpr, "expr");
        Assertions.assertTrue(mv.isValid(), "Multi-statement validation failed: " + mv.getMessage());
        List<String> mVars = engine.extractExpressionVariables(multiStmtExpr);
        Assertions.assertNotNull(mVars);
        Assertions.assertTrue(mVars.contains("STATUS"));
        Assertions.assertTrue(mVars.contains("AMT"));
        Assertions.assertFalse(mVars.contains("isTruthy"));
        Assertions.assertFalse(mVars.contains("concat"));
        Assertions.assertFalse(mVars.contains("tableSeq"));
        Assertions.assertFalse(mVars.contains("x"), "Local let variable x must not be extracted as a source column");

        // 3. End-to-end transformRow verification: zero sequence skips for inactive rows
        RowSchema schema = new RowSchema(
                Arrays.asList("IS_ACTIVE", "STATUS", "AMT"),
                Arrays.asList(CanonicalType.INT, CanonicalType.STRING, CanonicalType.INT));
        MappingJobDsl dsl = new MappingJobDsl();

        MappingJobDsl.ContextVarSpec cv1 = new MappingJobDsl.ContextVarSpec();
        cv1.setName("_pk_t_order");
        cv1.setExpr(ternaryExpr);

        MappingJobDsl.ContextVarSpec cv2 = new MappingJobDsl.ContextVarSpec();
        cv2.setName("_share_code");
        cv2.setExpr(multiStmtExpr);
        dsl.setContextVars(Arrays.asList(cv1, cv2));

        MappingJobDsl.TargetTableSpec tgt1 = new MappingJobDsl.TargetTableSpec();
        tgt1.setTargetId("t1");
        tgt1.setTable("T_ORDER");
        tgt1.setRouteCondition("IS_ACTIVE");
        MappingJobDsl.FieldMappingSpec fId = new MappingJobDsl.FieldMappingSpec();
        fId.setTargetCol("ID");
        fId.setMode("EXPR");
        fId.setExpr("$ctx._pk_t_order");
        tgt1.setFieldMappings(Collections.singletonList(fId));

        MappingJobDsl.TargetTableSpec tgt2 = new MappingJobDsl.TargetTableSpec();
        tgt2.setTargetId("t2");
        tgt2.setTable("T_CODE");
        tgt2.setRouteCondition("STATUS == '1'");
        MappingJobDsl.FieldMappingSpec fCode = new MappingJobDsl.FieldMappingSpec();
        fCode.setTargetCol("CODE");
        fCode.setMode("EXPR");
        fCode.setExpr("$ctx._share_code");
        tgt2.setFieldMappings(Collections.singletonList(fCode));

        dsl.setTargets(Arrays.asList(tgt1, tgt2));

        AtomicLong seqCounter = new AtomicLong(0);
        TransformEngine.TableSequenceProvider seqProvider = code -> seqCounter.incrementAndGet();
        SequenceBlockAllocator alloc = new SequenceBlockAllocator();
        TransformEngine.TransformContext ctx = new TransformEngine.TransformContext(
                alloc.newShardSequenceView(), null, null, null, null, seqProvider);

        Map<String, List<ColumnMeta>> colMetas = Collections.emptyMap();
        TransformEngine.PreparedTransformPlan plan = engine.preparePlan(schema, dsl, colMetas, false);

        // Row 1: IS_ACTIVE=1 (truthy), STATUS='0' (falsy) -> only _pk_t_order consumes seq #1
        TransformEngine.TransformResult r1 = engine.transformRow(
                new RowData(new Object[]{1, "0", 10}), schema, dsl, colMetas, new GenericTypeMapper(), ctx, plan);
        Assertions.assertEquals(1, r1.getRowsByTarget().get("t1").size());
        Assertions.assertEquals(1L, r1.getRowsByTarget().get("t1").get(0).getValues()[0]);
        Assertions.assertNull(r1.getRowsByTarget().get("t2"));

        // Row 2: IS_ACTIVE=0 (falsy), STATUS='0' (falsy) -> neither consumes sequence!
        TransformEngine.TransformResult r2 = engine.transformRow(
                new RowData(new Object[]{0, "0", 20}), schema, dsl, colMetas, new GenericTypeMapper(), ctx, plan);
        Assertions.assertNull(r2.getRowsByTarget().get("t1"));
        Assertions.assertNull(r2.getRowsByTarget().get("t2"));
        Assertions.assertEquals(1L, seqCounter.get(), "Skipped row must not consume any sequence number");

        // Row 3: IS_ACTIVE=null (falsy), STATUS='1' (truthy) -> only _share_code consumes seq #2
        TransformEngine.TransformResult r3 = engine.transformRow(
                new RowData(new Object[]{null, "1", 99}), schema, dsl, colMetas, new GenericTypeMapper(), ctx, plan);
        Assertions.assertNull(r3.getRowsByTarget().get("t1"));
        Assertions.assertEquals(1, r3.getRowsByTarget().get("t2").size());
        Assertions.assertEquals("100-2", r3.getRowsByTarget().get("t2").get(0).getValues()[0]);
        Assertions.assertEquals(2L, seqCounter.get());
    }

    @Test
    void testLocatePrimaryPkFieldRecognizesRouteGuardedPkGenerators() {
        // Direct & wrapped positive checks
        Assertions.assertTrue(MappingJobService.looksLikePkGenerator("tableSeq('ORD')"));
        Assertions.assertTrue(MappingJobService.looksLikePkGenerator("seqNext('t_order')"));
        Assertions.assertTrue(MappingJobService.looksLikePkGenerator("snowflake()"));
        Assertions.assertTrue(MappingJobService.looksLikePkGenerator("uuid()"));
        Assertions.assertTrue(MappingJobService.looksLikePkGenerator("uuid32()"));
        Assertions.assertTrue(MappingJobService.looksLikePkGenerator("(STATUS == '1') ? (tableSeq('ORD')) : nil"));
        Assertions.assertTrue(MappingJobService.looksLikePkGenerator("isTruthy(IS_ACTIVE) ? (seqNext('t_order')) : nil"));
        Assertions.assertTrue(MappingJobService.looksLikePkGenerator("(A == 'x?y:z') ? (snowflake()) : nil"));
        Assertions.assertTrue(MappingJobService.looksLikePkGenerator("if (isTruthy(STATUS == '1')) { tableSeq('ORD', 8) } else { nil }"));
        Assertions.assertTrue(MappingJobService.looksLikePkGenerator("if (isTruthy(IS_ACTIVE)) { let x = 1; uuid32() } else { nil }"));
        Assertions.assertTrue(MappingJobService.looksLikePkGenerator("if (isTruthy(IS_ACTIVE)) { return uuid(); } else { nil; }"));

        // Negative checks: non-PK expressions
        Assertions.assertFalse(MappingJobService.looksLikePkGenerator("concat('demo tableSeq(', OLD_ID, ')')"));
        Assertions.assertFalse(MappingJobService.looksLikePkGenerator("if (isTruthy(STATUS == '1')) { let x = AMT + 1; concat(x, OLD_ID) } else { nil }"));
        Assertions.assertFalse(MappingJobService.looksLikePkGenerator("STATUS == '1' ? OLD_ID : nil"));

        // locatePrimaryPkField finds non-standard PK column name (e.g., BIZ_KEY) via $ctx route-guarded expression
        MappingJobDsl.ContextVarSpec cvTernary = new MappingJobDsl.ContextVarSpec();
        cvTernary.setName("_pk_t_order");
        cvTernary.setExpr("isTruthy(IS_ACTIVE) ? (tableSeq('ORD')) : nil");

        MappingJobDsl.ContextVarSpec cvIf = new MappingJobDsl.ContextVarSpec();
        cvIf.setName("_pk_t_item");
        cvIf.setExpr("if (isTruthy(STATUS == '1')) { seqNext('t_item') } else { nil }");

        MappingJobDsl.TargetTableSpec tgtTernary = new MappingJobDsl.TargetTableSpec();
        tgtTernary.setTable("T_ORDER");
        MappingJobDsl.FieldMappingSpec nameCol = new MappingJobDsl.FieldMappingSpec();
        nameCol.setTargetCol("CUST_NAME");
        nameCol.setMode("DIRECT");
        nameCol.setSourceCol("t0.NAME");
        MappingJobDsl.FieldMappingSpec bizKeyCol = new MappingJobDsl.FieldMappingSpec();
        bizKeyCol.setTargetCol("BIZ_KEY");
        bizKeyCol.setMode("EXPR");
        bizKeyCol.setExpr("$ctx._pk_t_order");
        tgtTernary.setFieldMappings(Arrays.asList(nameCol, bizKeyCol));

        MappingJobDsl.FieldMappingSpec found1 = MappingJobService.locatePrimaryPkField(
                tgtTernary, Arrays.asList(cvTernary, cvIf));
        Assertions.assertNotNull(found1);
        Assertions.assertEquals("BIZ_KEY", found1.getTargetCol());

        MappingJobDsl.TargetTableSpec tgtIf = new MappingJobDsl.TargetTableSpec();
        tgtIf.setTable("T_ITEM");
        MappingJobDsl.FieldMappingSpec itemKeyCol = new MappingJobDsl.FieldMappingSpec();
        itemKeyCol.setTargetCol("ITEM_NO");
        itemKeyCol.setMode("EXPR");
        itemKeyCol.setExpr("$ctx._pk_t_item");
        tgtIf.setFieldMappings(Arrays.asList(nameCol, itemKeyCol));

        MappingJobDsl.FieldMappingSpec found2 = MappingJobService.locatePrimaryPkField(
                tgtIf, Arrays.asList(cvTernary, cvIf));
        Assertions.assertNotNull(found2);
        Assertions.assertEquals("ITEM_NO", found2.getTargetCol());
    }

    @Test
    void testPostSqlBatchSessionReuseAndDoubleSemicolonRejection() throws Exception {
        PostSqlExecutor executor = new PostSqlExecutor(Mockito.mock(DynamicDataSourceManager.class));

        // Double trailing semicolon must still be rejected by validate() & executeInBatch()
        PostSqlExecutor.PostSqlValidateResult doubleSemi = executor.validate(
                null, null, "PUBLIC", "T_TEST", "DELETE FROM ${targetTable} WHERE ID = 1;;");
        Assertions.assertFalse(doubleSemi.isValid(), "Double semicolon must be rejected");

        // BatchSession executes multiple steps across schemas and restores original schema + autoCommit
        String url = "jdbc:h2:mem:batch_sess_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1";
        try (Connection conn = DriverManager.getConnection(url, "sa", "");
             Statement st = conn.createStatement()) {
            st.execute("CREATE SCHEMA SCH_A");
            st.execute("CREATE TABLE SCH_A.T_LOG (ID INT PRIMARY KEY, VAL VARCHAR(32))");
            st.execute("INSERT INTO SCH_A.T_LOG VALUES (1, 'INIT'), (2, 'INIT')");

            String origSchema = conn.getSchema();
            boolean origAutoCommit = conn.getAutoCommit();

            MappingJobDsl.PostSqlSpec s1 = new MappingJobDsl.PostSqlSpec();
            s1.setId("s1");
            s1.setPhase("PRE");
            s1.setSql("UPDATE ${targetTable} SET VAL = 'STEP1' WHERE ID = 1;");

            MappingJobDsl.PostSqlSpec s2 = new MappingJobDsl.PostSqlSpec();
            s2.setId("s2");
            s2.setPhase("PRE");
            s2.setSql("UPDATE ${targetTable} SET VAL = 'STEP2' WHERE ID = 2");

            AtomicBoolean cancelled = new AtomicBoolean(false);
            try (PostSqlExecutor.BatchSession session = executor.openBatchSession(conn, "H2")) {
                PostSqlExecutor.PostSqlRunResult r1 = executor.executeInBatch(
                        session, "SCH_A", "T_LOG", "B1", s1, cancelled, null, null);
                Assertions.assertTrue(r1.isSuccess(), r1.getError());
                Assertions.assertEquals(1L, r1.getAffectedRows());

                PostSqlExecutor.PostSqlRunResult r2 = executor.executeInBatch(
                        session, "SCH_A", "T_LOG", "B1", s2, cancelled, null, null);
                Assertions.assertTrue(r2.isSuccess(), r2.getError());
                Assertions.assertEquals(1L, r2.getAffectedRows());
            }

            Assertions.assertEquals(origSchema, conn.getSchema(), "Original schema must be restored");
            Assertions.assertEquals(origAutoCommit, conn.getAutoCommit(), "Original autoCommit must be restored");

            try (ResultSet rs = st.executeQuery("SELECT VAL FROM SCH_A.T_LOG ORDER BY ID")) {
                Assertions.assertTrue(rs.next());
                Assertions.assertEquals("STEP1", rs.getString(1));
                Assertions.assertTrue(rs.next());
                Assertions.assertEquals("STEP2", rs.getString(1));
            }
        }
    }
}
