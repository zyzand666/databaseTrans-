package com.company.migrator.engine;

import com.company.migrator.common.SnowflakeIdGenerator;
import com.company.migrator.dto.dsl.MappingJobDsl;
import com.company.migrator.spi.TypeMapper;
import com.company.migrator.spi.impl.dm.Dm8Dialect;
import com.company.migrator.spi.model.CanonicalType;
import com.company.migrator.spi.model.ColumnMeta;
import com.company.migrator.spi.model.RowData;
import com.company.migrator.spi.model.RowSchema;
import com.company.migrator.spi.model.TargetRow;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Verifies:
 * 1) Runtime transform errors carry exact location (field / $ctx / routeCondition / idMap),
 *    humanized Chinese root-cause diagnostics, formula snippet, and failedColumn metadata.
 * 2) Static expression validator catches accidental single '=' and bare literals in boolean ops
 *    while allowing legitimate Aviator expressions (including multi-statement let declarations).
 */
public class TransformErrorDiagnosticsTest {

    private TransformEngine newEngine() {
        return new TransformEngine(new SnowflakeIdGenerator(7));
    }

    @Test
    void testFieldExprNotBooleanErrorIncludesColumnDiagnosisAndFormula() {
        TransformEngine engine = newEngine();
        RowSchema schema = new RowSchema(
                Arrays.asList("ID", "STATUS"),
                Arrays.asList(CanonicalType.BIGINT, CanonicalType.INT));

        MappingJobDsl dsl = new MappingJobDsl();
        MappingJobDsl.TargetTableSpec tgt = new MappingJobDsl.TargetTableSpec();
        tgt.setTargetId("t1");
        tgt.setTable("LON_LIMIT_USE_INFO");

        MappingJobDsl.FieldMappingSpec fmId = new MappingJobDsl.FieldMappingSpec();
        fmId.setTargetCol("ID");
        fmId.setMode("DIRECT");
        fmId.setSourceCol("ID");

        // Bare literal on right of '||' -> evaluates to <Long, 3> at runtime in boolean position
        MappingJobDsl.FieldMappingSpec fmBal = new MappingJobDsl.FieldMappingSpec();
        fmBal.setTargetCol("BUS_BAL");
        fmBal.setMode("EXPR");
        fmBal.setExpr("STATUS == 1 || 3 ? 0 : 100");

        // Second failing field on the same row to verify extra-count note without hiding root cause
        MappingJobDsl.FieldMappingSpec fmOther = new MappingJobDsl.FieldMappingSpec();
        fmOther.setTargetCol("OTHER_FLAG");
        fmOther.setMode("EXPR");
        fmOther.setExpr("(STATUS = 3) ? 0 : 100");

        tgt.setFieldMappings(Arrays.asList(fmId, fmBal, fmOther));
        dsl.setTargets(Collections.singletonList(tgt));

        TransformEngine.PreparedTransformPlan plan = engine.preparePlan(schema, dsl, Collections.emptyMap(), false);
        RowData row = new RowData(new Object[]{2591L, 2});
        TransformEngine.TransformContext ctx = new TransformEngine.TransformContext(null, null, null);

        TransformEngine.TransformRowException ex = Assertions.assertThrows(
                TransformEngine.TransformRowException.class,
                () -> engine.transformRow(row, schema, dsl, Collections.emptyMap(), null, ctx, plan));

        Assertions.assertEquals("LON_LIMIT_USE_INFO", ex.getTargetTable());
        Assertions.assertEquals("TRANSFORM_ERR", ex.getErrorType());
        Assertions.assertEquals("BUS_BAL", ex.getFailedColumn());
        String msg = ex.getMessage();
        Assertions.assertTrue(msg.startsWith("[字段 BUS_BAL] 表达式求值失败："), "Actual: " + msg);
        Assertions.assertTrue(msg.contains("<Long, 3>"), "Actual: " + msg);
        Assertions.assertTrue(msg.contains("非布尔值"), "Actual: " + msg);
        Assertions.assertTrue(msg.contains("｜公式：STATUS == 1 || 3 ? 0 : 100"), "Actual: " + msg);
        Assertions.assertTrue(msg.contains("另有 1 个字段同时报错"), "Actual: " + msg);

        // Compile-time constant-folding error (STATUS = 3 ? 0 : 100) also pinpoints column + diagnosis
        fmBal.setExpr("STATUS = 3 ? 0 : 100");
        IllegalArgumentException compileEx = Assertions.assertThrows(
                IllegalArgumentException.class,
                () -> engine.preparePlan(schema, dsl, Collections.emptyMap(), false));
        Assertions.assertTrue(compileEx.getMessage().startsWith("[字段 BUS_BAL] 表达式编译失败："),
                "Actual: " + compileEx.getMessage());
        Assertions.assertTrue(compileEx.getMessage().contains("<Long, 3>"),
                "Actual: " + compileEx.getMessage());
        Assertions.assertTrue(compileEx.getMessage().contains("｜公式：STATUS = 3 ? 0 : 100"),
                "Actual: " + compileEx.getMessage());
    }

    @Test
    void testContextVarAndRouteConditionErrorsIncludeExactLocation() {
        TransformEngine engine = newEngine();
        RowSchema schema = new RowSchema(
                Arrays.asList("ID", "STATUS"),
                Arrays.asList(CanonicalType.BIGINT, CanonicalType.INT));

        // 1) Context variable failure
        MappingJobDsl ctxDsl = new MappingJobDsl();
        MappingJobDsl.ContextVarSpec cv = new MappingJobDsl.ContextVarSpec();
        cv.setName("targetRec");
        cv.setExpr("STATUS == 1 || 3");
        ctxDsl.setContextVars(Collections.singletonList(cv));

        MappingJobDsl.TargetTableSpec tgt1 = new MappingJobDsl.TargetTableSpec();
        tgt1.setTargetId("t1");
        tgt1.setTable("LON_LIMIT_USE_INFO");
        MappingJobDsl.FieldMappingSpec fm1 = new MappingJobDsl.FieldMappingSpec();
        fm1.setTargetCol("ID");
        fm1.setMode("DIRECT");
        fm1.setSourceCol("ID");
        tgt1.setFieldMappings(Collections.singletonList(fm1));
        ctxDsl.setTargets(Collections.singletonList(tgt1));

        TransformEngine.PreparedTransformPlan ctxPlan = engine.preparePlan(schema, ctxDsl, Collections.emptyMap(), false);
        RowData row = new RowData(new Object[]{100L, 2});
        TransformEngine.TransformContext ctx = new TransformEngine.TransformContext(null, null, null);
        TransformEngine.TransformRowException ctxEx = Assertions.assertThrows(
                TransformEngine.TransformRowException.class,
                () -> engine.transformRow(row, schema, ctxDsl, Collections.emptyMap(), null, ctx, ctxPlan));
        Assertions.assertNull(ctxEx.getFailedColumn());
        Assertions.assertTrue(ctxEx.getMessage().startsWith("[上下文变量 $ctx.targetRec] 表达式求值失败："),
                "Actual: " + ctxEx.getMessage());
        Assertions.assertTrue(ctxEx.getMessage().contains("｜公式：STATUS == 1 || 3"),
                "Actual: " + ctxEx.getMessage());

        // 2) Route condition failure
        MappingJobDsl routeDsl = new MappingJobDsl();
        MappingJobDsl.TargetTableSpec tgt2 = new MappingJobDsl.TargetTableSpec();
        tgt2.setTargetId("t2");
        tgt2.setTable("LON_LIMIT_USE_INFO");
        tgt2.setRouteCondition("STATUS == 1 || 3");
        tgt2.setFieldMappings(Collections.singletonList(fm1));
        routeDsl.setTargets(Collections.singletonList(tgt2));

        TransformEngine.PreparedTransformPlan routePlan = engine.preparePlan(schema, routeDsl, Collections.emptyMap(), false);
        TransformEngine.TransformRowException routeEx = Assertions.assertThrows(
                TransformEngine.TransformRowException.class,
                () -> engine.transformRow(row, schema, routeDsl, Collections.emptyMap(), null, ctx, routePlan));
        Assertions.assertTrue(routeEx.getMessage().startsWith("[表 LON_LIMIT_USE_INFO 路由条件] 表达式求值失败："),
                "Actual: " + routeEx.getMessage());
        Assertions.assertTrue(routeEx.getMessage().contains("｜公式：STATUS == 1 || 3"),
                "Actual: " + routeEx.getMessage());
    }

    @Test
    void testTypeConversionLengthExceedPreservesErrorTypeAndColumn() {
        TransformEngine engine = newEngine();
        RowSchema schema = new RowSchema(
                Collections.singletonList("NAME"),
                Collections.singletonList(CanonicalType.STRING));

        MappingJobDsl dsl = new MappingJobDsl();
        MappingJobDsl.TargetTableSpec tgt = new MappingJobDsl.TargetTableSpec();
        tgt.setTargetId("t1");
        tgt.setTable("T_USER");
        MappingJobDsl.FieldMappingSpec fm = new MappingJobDsl.FieldMappingSpec();
        fm.setTargetCol("ACT_DATE");
        fm.setMode("DIRECT");
        fm.setSourceCol("NAME");
        fm.setOnExceedLen("ERROR");
        tgt.setFieldMappings(Collections.singletonList(fm));
        dsl.setTargets(Collections.singletonList(tgt));

        ColumnMeta colMeta = new ColumnMeta();
        colMeta.setName("ACT_DATE");
        colMeta.setNativeType("VARCHAR2");
        colMeta.setCanonicalType(CanonicalType.STRING);
        colMeta.setLength(10);
        Map<String, List<ColumnMeta>> metas = Collections.singletonMap("t1", Collections.singletonList(colMeta));

        TransformEngine.PreparedTransformPlan plan = engine.preparePlan(schema, dsl, metas, false);
        RowData row = new RowData(new Object[]{"2026-12-28 11:00:00"});
        TypeMapper dmMapper = new Dm8Dialect().typeMapper();
        TransformEngine.TransformContext ctx = new TransformEngine.TransformContext(null, null, null);

        TransformEngine.TransformRowException ex = Assertions.assertThrows(
                TransformEngine.TransformRowException.class,
                () -> engine.transformRow(row, schema, dsl, metas, dmMapper, ctx, plan));

        Assertions.assertEquals("LENGTH_EXCEED", ex.getErrorType());
        Assertions.assertEquals("ACT_DATE", ex.getFailedColumn());
        Assertions.assertTrue(ex.getMessage().startsWith("[字段 ACT_DATE -> VARCHAR2] 类型转换失败："),
                "Actual: " + ex.getMessage());
        Assertions.assertTrue(ex.getMessage().contains("exceeds column ACT_DATE(10 BYTE)"),
                "Actual: " + ex.getMessage());
    }

    @Test
    void testStaticValidatorCatchesSingleAssignAndBareBooleanLiteralsWithoutFalsePositives() {
        TransformEngine engine = newEngine();

        // Must REJECT: accidental single '=' in field expr
        Assertions.assertFalse(engine.validateExpression("$ctx.targetRec.CONTRACT_STATUS = 3 ? 0 : 100", "expr").isValid());
        Assertions.assertFalse(engine.validateExpression("($ctx.targetRec.CONTRACT_STATUS = 3) ? 0 : 100", "expr").isValid());
        Assertions.assertFalse(engine.validateExpression("STATUS = '3' ? 'Y' : 'N'", "expr").isValid());
        Assertions.assertFalse(engine.validateExpression("if (STATUS = 3) { 0 } else { 1 }", "expr").isValid());
        Assertions.assertFalse(engine.validateExpression("STATUS = 3", "condition").isValid());

        // Must REJECT: bare literal on either side of || / && or as ternary/if/while condition
        Assertions.assertFalse(engine.validateExpression("STATUS == 2 || 3 ? 0 : 1", "expr").isValid());
        Assertions.assertFalse(engine.validateExpression("STATUS == '2' || '3'", "expr").isValid());
        Assertions.assertFalse(engine.validateExpression("STATUS != 0 && 1", "expr").isValid());
        Assertions.assertFalse(engine.validateExpression("3 || STATUS == 2", "expr").isValid());
        Assertions.assertFalse(engine.validateExpression("STATUS == 2 || (3)", "expr").isValid());
        Assertions.assertFalse(engine.validateExpression("STATUS == 2 || -(1)", "expr").isValid());
        Assertions.assertFalse(engine.validateExpression("STATUS == 1 || 0x3", "expr").isValid());
        Assertions.assertFalse(engine.validateExpression("STATUS == 1 || nil", "expr").isValid());
        Assertions.assertFalse(engine.validateExpression("nil ? 'A' : 'B'", "expr").isValid());
        Assertions.assertFalse(engine.validateExpression("3 ? 'A' : 'B'", "expr").isValid());
        Assertions.assertFalse(engine.validateExpression("'abc' ? 1 : 0", "expr").isValid());
        Assertions.assertFalse(engine.validateExpression("if (3) { 'a' } else { 'b' }", "expr").isValid());
        Assertions.assertFalse(engine.validateExpression("if (STATUS == 1) { 1 } elsif (3) { 2 } else { 3 }", "expr").isValid());
        Assertions.assertFalse(engine.validateExpression("while (1) { break; }", "expr").isValid());
        Assertions.assertFalse(engine.validateExpression("let v = 1; return 3 ? 'a' : 'b';", "expr").isValid());

        // Must REJECT: let var reassigned inside if / ternary / boolean op conditions
        Assertions.assertFalse(engine.validateExpression("let x = 0; if (x = 3) { 1 } else { 2 }", "expr").isValid());
        Assertions.assertFalse(engine.validateExpression("let x = 0; (x = 3) ? 1 : 2", "expr").isValid());
        Assertions.assertFalse(engine.validateExpression("let x = 0; ((x = 3)) ? 1 : 2", "expr").isValid());
        Assertions.assertFalse(engine.validateExpression("let x = 0; STATUS == 1 || (x = 3)", "expr").isValid());
        Assertions.assertFalse(engine.validateExpression("let x = 0; !(x = 3)", "expr").isValid());

        // Must ALLOW: valid expressions (including regex literals in any expression position, let in condition, nil compare)
        Assertions.assertTrue(engine.validateExpression("$ctx.targetRec.CONTRACT_STATUS == 3 ? 0 : 100", "expr").isValid());
        Assertions.assertTrue(engine.validateExpression("STATUS == 2 || STATUS == 3 ? 0 : 1", "expr").isValid());
        Assertions.assertTrue(engine.validateExpression("STATUS == 2 || 3 == STATUS ? 0 : 1", "expr").isValid());
        Assertions.assertTrue(engine.validateExpression("STATUS == 2 || 1 + 2 == STATUS", "expr").isValid());
        Assertions.assertTrue(engine.validateExpression("STATUS == nil || STATUS != nil", "expr").isValid());
        Assertions.assertTrue(engine.validateExpression("inList(STATUS, 2, 3) ? 0 : 1", "expr").isValid());
        Assertions.assertTrue(engine.validateExpression("decode($tgt.BUS_BAL, '0', '3', '2')", "expr").isValid());
        Assertions.assertTrue(engine.validateExpression("true || false", "expr").isValid());
        Assertions.assertTrue(engine.validateExpression("if (isTruthy(STATUS == '1')) { let x = AMT + 1; concat(x, '-', 'A') } else { nil }", "expr").isValid());
        Assertions.assertTrue(engine.validateExpression("let x = 0; if (STATUS == 1) { x = AMT == 2 ? 10 : 20; } x", "expr").isValid());
        Assertions.assertTrue(engine.validateExpression("let s = trim(NAME); s == 'a=b' || s == 'c'", "condition").isValid());
        Assertions.assertTrue(engine.validateExpression("NAME =~ /^[A-Z0-9=]+$/ ? 'OK' : 'NO'", "expr").isValid());
        Assertions.assertTrue(engine.validateExpression("let p = /a=b/; NAME =~ p", "expr").isValid());
        Assertions.assertTrue(engine.validateExpression("let r = STATUS == 1 ? /a=b/ : /c=d/; NAME =~ r", "expr").isValid());
        Assertions.assertTrue(engine.validateExpression("NAME =~ (/a=b/)", "expr").isValid());
        Assertions.assertTrue(engine.validateExpression("concat('a = 3', '-', STATUS)", "expr").isValid());
        Assertions.assertTrue(engine.validateExpression("targetSql('SELECT AMT FROM LON_CONTRACT WHERE ID = ?', t0.ID)", "expr").isValid());

        // Humanize null JavaType boolean error cleanly
        String nilJavaTypeMsg = TransformEngine.humanizeTransformError(
                new RuntimeException("<JavaType, NAME, null, null> is not a boolean value"));
        Assertions.assertTrue(nilJavaTypeMsg.contains("空值"), "Actual: " + nilJavaTypeMsg);
        Assertions.assertTrue(nilJavaTypeMsg.contains("isTruthy"), "Actual: " + nilJavaTypeMsg);
    }
}
