package com.company.migrator.engine;

import com.company.migrator.common.SnowflakeIdGenerator;
import com.company.migrator.datasource.DynamicDataSourceManager;
import com.company.migrator.dto.dsl.MappingJobDsl;
import com.company.migrator.entity.MigDatasource;
import com.company.migrator.entity.MigMappingJob;
import com.company.migrator.entity.MigProject;
import com.company.migrator.mcp.McpSemanticAnalyzer;
import com.company.migrator.service.DatasourceService;
import com.company.migrator.service.DictService;
import com.company.migrator.service.LineageService;
import com.company.migrator.service.MappingJobService;
import com.company.migrator.service.MetadataService;
import com.company.migrator.service.ProjectService;
import com.company.migrator.spi.DialectRegistry;
import com.company.migrator.spi.impl.generic.GenericTypeMapper;
import com.company.migrator.spi.impl.generic.H2Dialect;
import com.company.migrator.spi.model.CanonicalType;
import com.company.migrator.spi.model.ColumnMeta;
import com.company.migrator.spi.model.RowData;
import com.company.migrator.spi.model.RowSchema;
import com.company.migrator.spi.model.TableMeta;
import com.company.migrator.spi.model.TargetRow;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.mockito.Mockito;
import org.mockito.invocation.InvocationOnMock;
import org.mockito.stubbing.Answer;

/**
 * Exhaustive QA &amp; Million-Row Performance Verification Suite for Same-Table Target Field Derivation ({@code $tgt.<COL>}).
 *
 * Covers:
 * 1. All 4 zero-Aviator compiled fast paths ({@code TGT_COL_REF}, {@code TGT_DICT}, {@code TGT_DECODE} (&lt;=4 &amp; &gt;4),
 *    {@code TGT_RULE_CHAIN} with all 12 visual operators &amp; all output producer kinds) + white-box {@code needsAviatorEnv == false}.
 * 2. Complex Aviator {@code $tgt.} fallback via zero-allocation {@code TargetRowView}, case-insensitivity, and zero cross-row leakage.
 * 3. Out-of-order declaration &amp; multi-level DAG Kahn topological sort with declaration-order-aligned {@code TargetRow.getValues()}.
 * 4. {@code RowExplode} ({@code SPLIT_STR} &amp; {@code COLUMNS}) combined with {@code $tgt.}.
 * 5. {@code routeCondition} combined with {@code $tgt.} (skipped target does not consume sequences or evaluate {@code $tgt.}).
 * 6. Validation &amp; fail-fast error handling across {@code TransformEngine}, {@code DryRunExecutor}, and {@code McpSemanticAnalyzer}.
 * 7. {@code SourceSqlBuilder} column pruning with {@code $tgt.} (no {@code SELECT *} fallback, no bogus {@code $tgt} projection).
 * 8. {@code LookupBatchPrefetcher} + real H2 JDBC E2E ({@code targetSql}/{@code sourceSql}/{@code dbLookup} keyed by {@code $tgt.A}),
 *    verifying pushdown skip, zero-DB-query small-table full preload, and non-preloaded 50k LRU cache fallback.
 * 9. {@code DryRunExecutor.execute} + {@code evalExpressionSandbox(..., targetRows)} + {@code LineageService} ({@code TARGET_DERIVE} edges).
 * 10. 1,000,000-row performance benchmark comparing baseline 5-col DIRECT vs zero-Aviator fast-path {@code $tgt} vs Aviator {@code TargetRowView}.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
public class TargetFieldDerivationAndPerfTest {

    // =========================================================================
    // 1. Zero-Aviator Fast Paths & White-Box Verification
    // =========================================================================

    @Test
    @Order(1)
    void test1a_FastPath_TgtColRef_TransformsDefaultTypeMapperAndFallbacks() throws Exception {
        TransformEngine engine = new TransformEngine(new SnowflakeIdGenerator(1L));
        GenericTypeMapper typeMapper = new GenericTypeMapper();

        RowSchema schema = new RowSchema(
                Arrays.asList("t0.RAW_PHONE", "t0.RAW_AMT", "t0.RAW_TAG"),
                Arrays.asList(CanonicalType.STRING, CanonicalType.STRING, CanonicalType.STRING));

        MappingJobDsl dsl = new MappingJobDsl();
        MappingJobDsl.TargetTableSpec tgt = new MappingJobDsl.TargetTableSpec();
        tgt.setTargetId("t1");
        tgt.setTable("TGT_CUST");

        MappingJobDsl.FieldMappingSpec fmA = directField("A_PHONE", "t0.RAW_PHONE");
        MappingJobDsl.FieldMappingSpec fmB = exprField("B_MASKED_PHONE", "$tgt.A_PHONE");
        fmB.setTransforms(Arrays.asList("TRIM", "MASK_PHONE"));
        fmB.setDefaultVal("NO_PHONE");

        MappingJobDsl.FieldMappingSpec fmTagBase = directField("TAG_BASE", "t0.RAW_TAG");
        MappingJobDsl.FieldMappingSpec fmTagUpper = exprField("TAG_UPPER", "$tgt.TAG_BASE");
        fmTagUpper.setTransforms(Arrays.asList("TRIM", "UPPER", "EMPTY_TO_NULL"));
        fmTagUpper.setDefaultVal("FALLBACK_TAG");

        MappingJobDsl.FieldMappingSpec fmAmtBase = directField("AMT_STR", "t0.RAW_AMT");
        MappingJobDsl.FieldMappingSpec fmAmtDec = exprField("AMT_DEC", "$tgt.AMT_STR");
        fmAmtDec.setTransforms(Arrays.asList("TRIM", "TO_DECIMAL:2"));
        MappingJobDsl.FieldMappingSpec fmAmtStrict = exprField("AMT_STRICT", "$tgt.AMT_STR");
        fmAmtStrict.setTransforms(Collections.singletonList("TRIM"));

        MappingJobDsl.FieldMappingSpec fmCoalesce = exprField("FB_COALESCE", "coalesce($tgt.TAG_BASE, 'DEF_C')");
        MappingJobDsl.FieldMappingSpec fmIfNull = exprField("FB_IFNULL", "ifNull($tgt.TAG_BASE, 'DEF_N')");
        MappingJobDsl.FieldMappingSpec fmIfBlank = exprField("FB_IFBLANK", "ifBlank($tgt.TAG_BASE, 'DEF_B')");

        tgt.setFieldMappings(Arrays.asList(
                fmA, fmB, fmTagBase, fmTagUpper, fmAmtBase, fmAmtDec, fmAmtStrict, fmCoalesce, fmIfNull, fmIfBlank));
        dsl.setTargets(Collections.singletonList(tgt));

        List<ColumnMeta> colMetas = Arrays.asList(
                colMeta("A_PHONE", CanonicalType.STRING, 32, 0, 0, true),
                colMeta("B_MASKED_PHONE", CanonicalType.STRING, 32, 0, 0, true),
                colMeta("TAG_BASE", CanonicalType.STRING, 32, 0, 0, true),
                colMeta("TAG_UPPER", CanonicalType.STRING, 32, 0, 0, true),
                colMeta("AMT_STR", CanonicalType.STRING, 32, 0, 0, true),
                colMeta("AMT_DEC", CanonicalType.DECIMAL, 0, 12, 2, true),
                colMeta("AMT_STRICT", CanonicalType.DECIMAL, 0, 12, 2, true),
                colMeta("FB_COALESCE", CanonicalType.STRING, 32, 0, 0, true),
                colMeta("FB_IFNULL", CanonicalType.STRING, 32, 0, 0, true),
                colMeta("FB_IFBLANK", CanonicalType.STRING, 32, 0, 0, true));
        Map<String, List<ColumnMeta>> colMetaMap = Collections.singletonMap("t1", colMetas);

        TransformEngine.PreparedTransformPlan plan = engine.preparePlan(schema, dsl, colMetaMap, false);

        // White-box verification: zero Aviator env, all derived fields compiled as TGT_COL_REF
        Assertions.assertFalse(plan.needsAviatorEnv, "TGT_COL_REF fast paths must keep needsAviatorEnv == false");
        Assertions.assertFalse(plan.usesAviatorEnv());
        Assertions.assertFalse(getTargetUsesTargetRowInAviator(plan, 0));
        Assertions.assertEquals("TGT_COL_REF", getFieldExprKindName(plan, 0, 1));
        Assertions.assertEquals("TGT_COL_REF", getFieldExprKindName(plan, 0, 3));
        Assertions.assertEquals("TGT_COL_REF", getFieldExprKindName(plan, 0, 5));
        Assertions.assertEquals("TGT_COL_REF", getFieldExprKindName(plan, 0, 6));
        Assertions.assertEquals("TGT_COL_REF", getFieldExprKindName(plan, 0, 7));
        Assertions.assertEquals("TGT_COL_REF", getFieldExprKindName(plan, 0, 8));
        Assertions.assertEquals("TGT_COL_REF", getFieldExprKindName(plan, 0, 9));

        TransformEngine.TransformContext ctx = new TransformEngine.TransformContext(null, null, null);

        // Row 1: normal values -> TRIM + MASK_PHONE, TRIM + UPPER, TypeMapper DECIMAL(12,2) conversion
        TargetRow r1 = engine.transformRow(
                new RowData(new Object[]{"  13812345678  ", " 123.45 ", "  vip_gold  "}),
                schema, dsl, colMetaMap, typeMapper, ctx, plan).getRowsByTarget().get("t1").get(0);
        Assertions.assertEquals("  13812345678  ", r1.getValues()[0]);
        Assertions.assertEquals("138****5678", r1.getValues()[1]);
        Assertions.assertEquals("  vip_gold  ", r1.getValues()[2]);
        Assertions.assertEquals("VIP_GOLD", r1.getValues()[3]);
        Assertions.assertEquals(0, new BigDecimal("123.45").compareTo((BigDecimal) r1.getValues()[5]));
        Assertions.assertEquals(0, new BigDecimal("123.45").compareTo((BigDecimal) r1.getValues()[6]));
        Assertions.assertEquals("  vip_gold  ", r1.getValues()[7]);
        Assertions.assertEquals("  vip_gold  ", r1.getValues()[8]);
        Assertions.assertEquals("  vip_gold  ", r1.getValues()[9]);

        // Verify strict TypeMapper scale enforcement runs after TGT_COL_REF
        Assertions.assertThrows(TransformEngine.TransformRowException.class, () -> engine.transformRow(
                new RowData(new Object[]{"13812345678", " 123.456 ", "ok"}),
                schema, dsl, colMetaMap, typeMapper, ctx, plan));

        // Row 2: empty string "" -> coalesce treats "" as empty, ifNull keeps "", ifBlank treats "" as blank, EMPTY_TO_NULL -> defaultVal
        TargetRow r2 = engine.transformRow(
                new RowData(new Object[]{null, "0", ""}),
                schema, dsl, colMetaMap, typeMapper, ctx, plan).getRowsByTarget().get("t1").get(0);
        Assertions.assertEquals("NO_PHONE", r2.getValues()[1], "defaultVal applies when $tgt.A_PHONE is null");
        Assertions.assertEquals("FALLBACK_TAG", r2.getValues()[3], "defaultVal re-applies after EMPTY_TO_NULL");
        Assertions.assertEquals("DEF_C", r2.getValues()[7], "coalesce treats empty string as empty");
        Assertions.assertEquals("", r2.getValues()[8], "ifNull preserves non-null empty string");
        Assertions.assertEquals("DEF_B", r2.getValues()[9], "ifBlank treats empty string as blank");

        // Row 3: whitespace-only "   " -> coalesce/ifNull keep "   ", ifBlank replaces with DEF_B
        TargetRow r3 = engine.transformRow(
                new RowData(new Object[]{"13900001111", null, "   "}),
                schema, dsl, colMetaMap, typeMapper, ctx, plan).getRowsByTarget().get("t1").get(0);
        Assertions.assertEquals("FALLBACK_TAG", r3.getValues()[3]);
        Assertions.assertEquals("   ", r3.getValues()[7]);
        Assertions.assertEquals("   ", r3.getValues()[8]);
        Assertions.assertEquals("DEF_B", r3.getValues()[9]);

        // Row 4: null tag -> all three fallbacks return default
        TargetRow r4 = engine.transformRow(
                new RowData(new Object[]{null, null, null}),
                schema, dsl, colMetaMap, typeMapper, ctx, plan).getRowsByTarget().get("t1").get(0);
        Assertions.assertEquals("DEF_C", r4.getValues()[7]);
        Assertions.assertEquals("DEF_N", r4.getValues()[8]);
        Assertions.assertEquals("DEF_B", r4.getValues()[9]);
    }

    @Test
    @Order(2)
    void test1b_FastPath_TgtDict_WithAndWithoutDefaults() throws Exception {
        TransformEngine engine = new TransformEngine(new SnowflakeIdGenerator(2L));
        GenericTypeMapper typeMapper = new GenericTypeMapper();

        RowSchema schema = new RowSchema(
                Arrays.asList("t0.RAW_STATUS", "t0.SRC_FALLBACK"),
                Arrays.asList(CanonicalType.STRING, CanonicalType.STRING));

        MappingJobDsl dsl = new MappingJobDsl();
        MappingJobDsl.TargetTableSpec tgt = new MappingJobDsl.TargetTableSpec();
        tgt.setTargetId("t1");
        tgt.setTable("TGT_ORD");

        MappingJobDsl.FieldMappingSpec fmA = directField("STATUS_CLEAN", "t0.RAW_STATUS");
        fmA.setTransforms(Arrays.asList("TRIM", "UPPER"));

        MappingJobDsl.FieldMappingSpec fmNoDef = exprField("LBL_NO_DEF", "dict('ORD_STATUS', $tgt.STATUS_CLEAN)");
        MappingJobDsl.FieldMappingSpec fmLitDef = exprField("LBL_LIT_DEF", "dict('ORD_STATUS', $tgt.STATUS_CLEAN, 'UNKNOWN')");
        MappingJobDsl.FieldMappingSpec fmTgtDef = exprField("LBL_KEEP_TGT", "dict('ORD_STATUS', $tgt.STATUS_CLEAN, $tgt.STATUS_CLEAN)");
        MappingJobDsl.FieldMappingSpec fmSrcDef = exprField("LBL_SRC_DEF", "dict('ORD_STATUS', $tgt.STATUS_CLEAN, t0.SRC_FALLBACK)");

        tgt.setFieldMappings(Arrays.asList(fmA, fmNoDef, fmLitDef, fmTgtDef, fmSrcDef));
        dsl.setTargets(Collections.singletonList(tgt));

        TransformEngine.PreparedTransformPlan plan = engine.preparePlan(schema, dsl, null, false);
        Assertions.assertFalse(plan.needsAviatorEnv, "TGT_DICT fast paths must keep needsAviatorEnv == false");
        Assertions.assertEquals("TGT_DICT", getFieldExprKindName(plan, 0, 1));
        Assertions.assertEquals("TGT_DICT", getFieldExprKindName(plan, 0, 2));
        Assertions.assertEquals("TGT_DICT", getFieldExprKindName(plan, 0, 3));
        Assertions.assertEquals("TGT_DICT", getFieldExprKindName(plan, 0, 4));

        Map<String, String> ordDict = new HashMap<String, String>();
        ordDict.put("PAID", "已支付");
        ordDict.put("CANCEL", "已取消");
        Map<String, Map<String, String>> dicts = Collections.singletonMap("ORD_STATUS", ordDict);
        TransformEngine.TransformContext ctx = new TransformEngine.TransformContext(null, dicts, null);

        // Hit after TRIM + UPPER
        TargetRow r1 = engine.transformRow(
                new RowData(new Object[]{"  paid ", "SRC_FB"}),
                schema, dsl, null, typeMapper, ctx, plan).getRowsByTarget().get("t1").get(0);
        Assertions.assertEquals("PAID", r1.getValues()[0]);
        Assertions.assertEquals("已支付", r1.getValues()[1]);
        Assertions.assertEquals("已支付", r1.getValues()[2]);
        Assertions.assertEquals("已支付", r1.getValues()[3]);
        Assertions.assertEquals("已支付", r1.getValues()[4]);

        // Miss
        TargetRow r2 = engine.transformRow(
                new RowData(new Object[]{" pending ", "SRC_FB_2"}),
                schema, dsl, null, typeMapper, ctx, plan).getRowsByTarget().get("t1").get(0);
        Assertions.assertEquals("PENDING", r2.getValues()[0]);
        Assertions.assertNull(r2.getValues()[1]);
        Assertions.assertEquals("UNKNOWN", r2.getValues()[2]);
        Assertions.assertEquals("PENDING", r2.getValues()[3]);
        Assertions.assertEquals("SRC_FB_2", r2.getValues()[4]);

        // Null input
        TargetRow r3 = engine.transformRow(
                new RowData(new Object[]{null, "SRC_FB_3"}),
                schema, dsl, null, typeMapper, ctx, plan).getRowsByTarget().get("t1").get(0);
        Assertions.assertNull(r3.getValues()[0]);
        Assertions.assertNull(r3.getValues()[1]);
        Assertions.assertEquals("UNKNOWN", r3.getValues()[2]);
        Assertions.assertNull(r3.getValues()[3]);
        Assertions.assertEquals("SRC_FB_3", r3.getValues()[4]);
    }

    @Test
    @Order(3)
    void test1c_FastPath_TgtDecode_SmallAndLarge_ParityEdgeCasesAndOutputs() throws Exception {
        TransformEngine engine = new TransformEngine(new SnowflakeIdGenerator(3L));
        GenericTypeMapper typeMapper = new GenericTypeMapper();

        RowSchema schema = new RowSchema(
                Arrays.asList("t0.VAL_IN", "t0.SRC_LABEL", "t0.OTHER_IN"),
                Arrays.asList(CanonicalType.STRING, CanonicalType.STRING, CanonicalType.STRING));

        MappingJobDsl dsl = new MappingJobDsl();
        MappingJobDsl.TargetTableSpec tgt = new MappingJobDsl.TargetTableSpec();
        tgt.setTargetId("t1");
        tgt.setTable("TGT_DEC");

        // <= 4 branches (flat array): leading-zero distinction ('01' != '1'), numeric key, nil match key, dynamic outputs
        String decSmallExpr = "decode($tgt.A, '01', 'ZERO_ONE', '1', 'STR_ONE', 2, $tgt.OTHER, nil, t0.SRC_LABEL, $tgt.A)";
        // > 4 branches (10 branches -> O(1) HashMap): string + numeric + leading-zero + nil key + literal fallback
        String decLargeExpr = "decode($tgt.A, "
                + "'01', 'L_ZERO_ONE', "
                + "'1', 'L_STR_ONE', "
                + "2, 'L_NUM_TWO', "
                + "3, $tgt.OTHER, "
                + "'K4', t0.SRC_LABEL, "
                + "'K5', 'V5', "
                + "'K6', 'V6', "
                + "'K7', 'V7', "
                + "'K8', 'V8', "
                + "nil, 'L_NIL_MATCH', "
                + "'L_FALLBACK')";
        // > 4 branches WITHOUT nil key and WITHOUT else -> null on nil/miss
        String decLargeNoNilExpr = "decode($tgt.A, 'A', '1', 'B', '2', 'C', '3', 'D', '4', 'E', '5')";
        // Priority check (>4 branches): numeric 1 declared BEFORE string '01' -> '01' matches 1 (valuesEqualTolerant parity!)
        String decPrioNumFirst = "decode($tgt.A, 1, 'NUM_FIRST', '01', 'STR_SECOND', 'X3', '3', 'X4', '4', 'X5', '5', 'DEF')";
        // Priority check (>4 branches): string '01' declared BEFORE numeric 1 -> '01' matches '01'
        String decPrioStrFirst = "decode($tgt.A, '01', 'STR_FIRST', 1, 'NUM_SECOND', 'X3', '3', 'X4', '4', 'X5', '5', 'DEF')";

        tgt.setFieldMappings(Arrays.asList(
                directField("A", "t0.VAL_IN"),
                directField("OTHER", "t0.OTHER_IN"),
                exprField("DEC_SMALL", decSmallExpr),
                exprField("DEC_LARGE", decLargeExpr),
                exprField("DEC_LARGE_NONIL", decLargeNoNilExpr),
                exprField("DEC_PRIO_NUM_FIRST", decPrioNumFirst),
                exprField("DEC_PRIO_STR_FIRST", decPrioStrFirst)
        ));
        dsl.setTargets(Collections.singletonList(tgt));

        TransformEngine.PreparedTransformPlan plan = engine.preparePlan(schema, dsl, null, false);
        Assertions.assertFalse(plan.needsAviatorEnv, "All TGT_DECODE expressions must keep needsAviatorEnv == false");
        Assertions.assertEquals("TGT_DECODE", getFieldExprKindName(plan, 0, 2));
        Assertions.assertEquals("TGT_DECODE", getFieldExprKindName(plan, 0, 3));
        Assertions.assertEquals("TGT_DECODE", getFieldExprKindName(plan, 0, 4));
        Assertions.assertEquals("TGT_DECODE", getFieldExprKindName(plan, 0, 5));
        Assertions.assertEquals("TGT_DECODE", getFieldExprKindName(plan, 0, 6));
        Assertions.assertFalse(getDecodeUseHash(plan, 0, 2), "<= 4 branches must use flat array (useHash == false)");
        Assertions.assertTrue(getDecodeUseHash(plan, 0, 3), "> 4 branches (10) must use O(1) HashMap (useHash == true)");

        // Cross-check parity with pure AviatorScript on every test input!
        Object[][] testInputs = new Object[][]{
                {"01", "SRC_LBL", "OTH_VAL"},
                {"1", "SRC_LBL", "OTH_VAL"},
                {Integer.valueOf(1), "SRC_LBL", "OTH_VAL"},
                {new BigDecimal("1.00"), "SRC_LBL", "OTH_VAL"},
                {Integer.valueOf(2), "SRC_LBL", "OTH_VAL"},
                {"2", "SRC_LBL", "OTH_VAL"},
                {new BigDecimal("2.00"), "SRC_LBL", "OTH_VAL"},
                {new BigDecimal("3.0"), "SRC_LBL", "OTH_VAL"},
                {"K4", "SRC_LBL", "OTH_VAL"},
                {"K8", "SRC_LBL", "OTH_VAL"},
                {null, "SRC_LBL", "OTH_VAL"},
                {"UNMATCHED", "SRC_LBL", "OTH_VAL"},
                {"E", "SRC_LBL", "OTH_VAL"}
        };

        TransformEngine.TransformContext ctx = new TransformEngine.TransformContext(null, null, null);
        String[] exprs = new String[]{decSmallExpr, decLargeExpr, decLargeNoNilExpr, decPrioNumFirst, decPrioStrFirst};

        for (int r = 0; r < testInputs.length; r++) {
            Object[] in = testInputs[r];
            TargetRow out = engine.transformRow(new RowData(in), schema, dsl, null, typeMapper, ctx, plan)
                    .getRowsByTarget().get("t1").get(0);

            // Cross-verify against Aviator sandbox with $tgt map
            Map<String, Object> srcMap = new LinkedHashMap<String, Object>();
            srcMap.put("t0.VAL_IN", in[0]);
            srcMap.put("t0.SRC_LABEL", in[1]);
            srcMap.put("t0.OTHER_IN", in[2]);
            Map<String, Object> tgtMap = new LinkedHashMap<String, Object>();
            tgtMap.put("A", in[0]);
            tgtMap.put("OTHER", in[2]);
            for (int eIdx = 0; eIdx < exprs.length; eIdx++) {
                TransformEngine.ExprEvalItem avItem = engine.evalExpressionSandbox(
                        exprs[eIdx], "expr",
                        Collections.singletonList(srcMap), null, null, null, null, null, null,
                        Collections.singletonList(tgtMap)).get(0);
                Assertions.assertTrue(avItem.isOk(), "Aviator eval failed for " + exprs[eIdx] + ": " + avItem.getError());
                Object fastVal = out.getValues()[2 + eIdx];
                String fastStr = fastVal == null ? null : String.valueOf(fastVal);
                Assertions.assertEquals(avItem.getValue(), fastStr,
                        "Fast-path TGT_DECODE diverged from Aviator at row=" + r + " input=" + in[0] + " exprIdx=" + eIdx);
            }
        }

        // Spot-check critical business expectations explicitly
        TargetRow rZeroOne = engine.transformRow(new RowData(testInputs[0]), schema, dsl, null, typeMapper, ctx, plan)
                .getRowsByTarget().get("t1").get(0);
        Assertions.assertEquals("ZERO_ONE", rZeroOne.getValues()[2], "'01' must stay distinct from '1'");
        Assertions.assertEquals("L_ZERO_ONE", rZeroOne.getValues()[3], "'01' must stay distinct from '1' in HashMap path");
        Assertions.assertEquals("NUM_FIRST", rZeroOne.getValues()[5], "Declaration order: numeric 1 before '01'");
        Assertions.assertEquals("STR_FIRST", rZeroOne.getValues()[6], "Declaration order: string '01' before 1");

        TargetRow rStrOne = engine.transformRow(new RowData(testInputs[1]), schema, dsl, null, typeMapper, ctx, plan)
                .getRowsByTarget().get("t1").get(0);
        Assertions.assertEquals("STR_ONE", rStrOne.getValues()[2]);
        Assertions.assertEquals("L_STR_ONE", rStrOne.getValues()[3]);

        TargetRow rDecTwo = engine.transformRow(new RowData(testInputs[6]), schema, dsl, null, typeMapper, ctx, plan)
                .getRowsByTarget().get("t1").get(0);
        Assertions.assertEquals("OTH_VAL", rDecTwo.getValues()[2], "2.00 == 2 matches $tgt.OTHER producer");
        Assertions.assertEquals("L_NUM_TWO", rDecTwo.getValues()[3], "2.00 == 2 matches in HashMap path");

        TargetRow rNil = engine.transformRow(new RowData(testInputs[10]), schema, dsl, null, typeMapper, ctx, plan)
                .getRowsByTarget().get("t1").get(0);
        Assertions.assertEquals("SRC_LBL", rNil.getValues()[2], "nil matches explicit nil branch -> t0.SRC_LABEL");
        Assertions.assertEquals("L_NIL_MATCH", rNil.getValues()[3], "nil matches explicit nil branch in HashMap path");
        Assertions.assertNull(rNil.getValues()[4], "nil with no nil branch and no else -> null");

        TargetRow rUnmatched = engine.transformRow(new RowData(testInputs[11]), schema, dsl, null, typeMapper, ctx, plan)
                .getRowsByTarget().get("t1").get(0);
        Assertions.assertEquals("UNMATCHED", rUnmatched.getValues()[2], "keep-value fallback $tgt.A");
        Assertions.assertEquals("L_FALLBACK", rUnmatched.getValues()[3], "literal fallback");
    }

    @Test
    @Order(4)
    void test1d_FastPath_TgtRuleChain_All12OperatorsNullSafetyAndAllOutputProducers() throws Exception {
        TransformEngine engine = new TransformEngine(new SnowflakeIdGenerator(4L));
        GenericTypeMapper typeMapper = new GenericTypeMapper();

        RowSchema schema = new RowSchema(
                Arrays.asList("t0.STR_IN", "t0.NUM_IN", "t0.SRC_NOTE", "t0.OTHER_IN"),
                Arrays.asList(CanonicalType.STRING, CanonicalType.STRING, CanonicalType.STRING, CanonicalType.STRING));

        MappingJobDsl dsl = new MappingJobDsl();
        MappingJobDsl.ContextVarSpec cv = new MappingJobDsl.ContextVarSpec();
        cv.setName("batchTag");
        cv.setExpr("trim(t0.SRC_NOTE)"); // zero-Aviator TRIM_COL
        dsl.setContextVars(Collections.singletonList(cv));

        // Exact frontend-emitted visual rule chain expressions covering ALL 12 operators:
        // 1) IS_BLANK, IS_NOT_BLANK, EQ (str), CONTAINS, STARTS_WITH, ENDS_WITH, IN (<=4 & >4)
        //    + output producers: CONST, nil, $tgt.A, t0.SRC_NOTE, $tgt.OTHER, $ctx.batchTag
        String strRulesExpr = ""
                + "isBlank($tgt.A) ? 'WAS_BLANK' : ("
                + "($tgt.A != nil && str($tgt.A) == 'EXACT') ? 'HIT_EQ' : ("
                + "inList($tgt.A, 'I1', 'I2', 'I3') ? $tgt.OTHER : ("
                + "inList($tgt.A, 'H1', 'H2', 'H3', 'H4', 'H5', 'H6') ? t0.SRC_NOTE : ("
                + "($tgt.A != nil && string.startsWith(str($tgt.A), 'PRE_')) ? $ctx.batchTag : ("
                + "($tgt.A != nil && string.endsWith(str($tgt.A), '_SUF')) ? $tgt.A : ("
                + "($tgt.A != nil && string.contains(str($tgt.A), 'MID')) ? nil : ("
                + "isNotBlank($tgt.A) ? 'HIT_NOT_BLANK' : 'NEVER')))))))";

        // 2) NEQ (str) with frontend's exact `($tgt.A == nil || str($tgt.A) != 'KEEP')` + numeric NEQ
        String neqStrExpr = "($tgt.A == nil || str($tgt.A) != 'KEEP') ? 'NOT_KEEP' : 'IS_KEEP'";
        String neqNumExpr = "($tgt.N == nil || toDecimal($tgt.N) != 100) ? 'NOT_100' : 'IS_100'";

        // 3) Numeric EQ, GT, GTE, LT, LTE, IN (numeric) — exact frontend `($tgt.N != nil && toDecimal($tgt.N) <op> lit)`
        String numRulesExpr = ""
                + "($tgt.N != nil && toDecimal($tgt.N) == 0) ? 'ZERO' : ("
                + "($tgt.N != nil && toDecimal($tgt.N) > 1000) ? 'GT_1000' : ("
                + "($tgt.N != nil && toDecimal($tgt.N) >= 500) ? 'GTE_500' : ("
                + "($tgt.N != nil && toDecimal($tgt.N) < 10) ? 'LT_10' : ("
                + "($tgt.N != nil && toDecimal($tgt.N) <= 50) ? 'LTE_50' : ("
                + "inList($tgt.N, 100, 200, 300) ? 999 : 'MID_RANGE')))))";

        // 4) Individual NULL-safety check on every single operator with null input
        String nullSafetyChain = ""
                + "($tgt.A != nil && str($tgt.A) == 'X') ? 'E1' : ("
                + "($tgt.A != nil && string.contains(str($tgt.A), 'X')) ? 'E2' : ("
                + "($tgt.A != nil && string.startsWith(str($tgt.A), 'X')) ? 'E3' : ("
                + "($tgt.A != nil && string.endsWith(str($tgt.A), 'X')) ? 'E4' : ("
                + "inList($tgt.A, 'X', 'Y') ? 'E5' : ("
                + "($tgt.N != nil && toDecimal($tgt.N) > 0) ? 'E6' : ("
                + "($tgt.N != nil && toDecimal($tgt.N) >= 0) ? 'E7' : ("
                + "($tgt.N != nil && toDecimal($tgt.N) < 0) ? 'E8' : ("
                + "($tgt.N != nil && toDecimal($tgt.N) <= 0) ? 'E9' : ("
                + "isNotBlank($tgt.A) ? 'E10' : 'ALL_NULL_SAFE')))))))))";

        // Also test inList with explicit nil match candidate in TGT_RULE_CHAIN (both <=4 and >4 candidates)
        String inListNilExpr = "inList($tgt.A, nil, 'X') ? 'HIT_NIL_OR_X' : 'MISS'";
        String inListNilHashExpr = "inList($tgt.A, 'A1', 'A2', 'A3', 'A4', nil, 'A6') ? 'HIT_HASH_NIL' : 'MISS'";

        MappingJobDsl.TargetTableSpec tgt = new MappingJobDsl.TargetTableSpec();
        tgt.setTargetId("t1");
        tgt.setTable("TGT_RULES");
        tgt.setFieldMappings(Arrays.asList(
                directField("A", "t0.STR_IN"),
                directField("N", "t0.NUM_IN"),
                directField("OTHER", "t0.OTHER_IN"),
                exprField("R_STR", strRulesExpr),
                exprField("R_NEQ_STR", neqStrExpr),
                exprField("R_NEQ_NUM", neqNumExpr),
                exprField("R_NUM", numRulesExpr),
                exprField("R_NULL_SAFE", nullSafetyChain),
                exprField("R_IN_NIL_SMALL", inListNilExpr),
                exprField("R_IN_NIL_HASH", inListNilHashExpr)
        ));
        dsl.setTargets(Collections.singletonList(tgt));

        TransformEngine.PreparedTransformPlan plan = engine.preparePlan(schema, dsl, null, false);
        Assertions.assertFalse(plan.needsAviatorEnv,
                "All 12 visual operators + CONST/nil/$tgt/srcCol/$ctx producers MUST stay zero-Aviator!");
        Assertions.assertEquals("TGT_RULE_CHAIN", getFieldExprKindName(plan, 0, 3));
        Assertions.assertEquals("TGT_RULE_CHAIN", getFieldExprKindName(plan, 0, 4));
        Assertions.assertEquals("TGT_RULE_CHAIN", getFieldExprKindName(plan, 0, 5));
        Assertions.assertEquals("TGT_RULE_CHAIN", getFieldExprKindName(plan, 0, 6));
        Assertions.assertEquals("TGT_RULE_CHAIN", getFieldExprKindName(plan, 0, 7));
        Assertions.assertEquals("TGT_RULE_CHAIN", getFieldExprKindName(plan, 0, 8));
        Assertions.assertEquals("TGT_RULE_CHAIN", getFieldExprKindName(plan, 0, 9));

        TransformEngine.TransformContext ctx = new TransformEngine.TransformContext(null, null, null);
        String[] ruleExprs = new String[]{
                strRulesExpr, neqStrExpr, neqNumExpr, numRulesExpr, nullSafetyChain, inListNilExpr, inListNilHashExpr
        };

        Object[][] testRows = new Object[][]{
                {null, null, "  NOTE_0  ", "OTH_0"},           // all NULL
                {"   ", "0", "  NOTE_1  ", "OTH_1"},           // blank + 0
                {"EXACT", "1000.01", "  NOTE_2 ", "OTH_2"},    // EQ + GT
                {"I2", "500", "  NOTE_3 ", "OTH_3"},           // IN(<=4) -> $tgt.OTHER + GTE
                {"H5", "9.99", "  NOTE_4 ", "OTH_4"},          // IN(>4) -> t0.SRC_NOTE + LT
                {"PRE_ABC", "50", "  TAG_5 ", "OTH_5"},        // STARTS_WITH -> $ctx.batchTag + LTE
                {"XYZ_SUF", "200.00", " NOTE_6 ", "OTH_6"},    // ENDS_WITH -> $tgt.A + IN(numeric)
                {"HAS_MID_X", "100", " NOTE_7 ", "OTH_7"},     // CONTAINS -> nil + NEQ_NUM false
                {"KEEP", "350", " NOTE_8 ", "OTH_8"},          // IS_NOT_BLANK + NEQ_STR false + MID_RANGE
                {"PLAIN", "NOT_A_NUM", " NOTE_9 ", "OTH_9"}    // non-numeric string in numeric ops -> zero NPE!
        };

        for (int r = 0; r < testRows.length; r++) {
            Object[] in = testRows[r];
            TargetRow out = engine.transformRow(new RowData(in), schema, dsl, null, typeMapper, ctx, plan)
                    .getRowsByTarget().get("t1").get(0);

            // Cross-verify EVERY row & EVERY rule chain against real AviatorScript!
            Map<String, Object> srcMap = new LinkedHashMap<String, Object>();
            srcMap.put("t0.STR_IN", in[0]);
            srcMap.put("t0.NUM_IN", in[1]);
            srcMap.put("t0.SRC_NOTE", in[2]);
            srcMap.put("t0.OTHER_IN", in[3]);
            Map<String, Object> tgtMap = new LinkedHashMap<String, Object>();
            tgtMap.put("A", in[0]);
            tgtMap.put("N", in[1]);
            tgtMap.put("OTHER", in[3]);
            for (int eIdx = 0; eIdx < ruleExprs.length; eIdx++) {
                // Note: On non-null non-numeric string ("NOT_A_NUM"), Aviator evaluates `toDecimal("NOT_A_NUM") < 10`
                // as `nil < 10 == true` (AviatorNil quirk), whereas TGT_RULE_CHAIN & inlineSampleEval safely return false.
                if (r == 9 && (eIdx == 3 || eIdx == 4)) {
                    Assertions.assertEquals(eIdx == 3 ? "MID_RANGE" : "E10", out.getValues()[3 + eIdx]);
                    continue;
                }
                TransformEngine.ExprEvalItem avItem = engine.evalExpressionSandbox(
                        ruleExprs[eIdx], "expr",
                        Collections.singletonList(srcMap), null, dsl.getContextVars(),
                        null, null, null, null, Collections.singletonList(tgtMap)).get(0);
                Assertions.assertTrue(avItem.isOk(),
                        "Aviator eval failed for ruleIdx=" + eIdx + " row=" + r + ": " + avItem.getError());
                Object fastVal = out.getValues()[3 + eIdx];
                String fastStr = fastVal == null ? null : String.valueOf(fastVal);
                Assertions.assertEquals(avItem.getValue(), fastStr,
                        "TGT_RULE_CHAIN diverged from Aviator at row=" + r + " ruleIdx=" + eIdx);
            }
        }

        // Verify exact assertions on key rows
        TargetRow outNull = engine.transformRow(new RowData(testRows[0]), schema, dsl, null, typeMapper, ctx, plan)
                .getRowsByTarget().get("t1").get(0);
        Assertions.assertEquals("WAS_BLANK", outNull.getValues()[3]);
        Assertions.assertEquals("NOT_KEEP", outNull.getValues()[4]);
        Assertions.assertEquals("NOT_100", outNull.getValues()[5]);
        Assertions.assertEquals("MID_RANGE", outNull.getValues()[6]);
        Assertions.assertEquals("ALL_NULL_SAFE", outNull.getValues()[7]);
        Assertions.assertEquals("HIT_NIL_OR_X", outNull.getValues()[8], "inList(nil, nil, 'X') must match nil");
        Assertions.assertEquals("HIT_HASH_NIL", outNull.getValues()[9], "hash inList(nil, ..., nil, ...) must match nil");

        TargetRow outInAndCtx = engine.transformRow(new RowData(testRows[5]), schema, dsl, null, typeMapper, ctx, plan)
                .getRowsByTarget().get("t1").get(0);
        Assertions.assertEquals("TAG_5", outInAndCtx.getValues()[3], "STARTS_WITH output from $ctx.batchTag");
        Assertions.assertEquals("LTE_50", outInAndCtx.getValues()[6]);

        TargetRow outMidNil = engine.transformRow(new RowData(testRows[7]), schema, dsl, null, typeMapper, ctx, plan)
                .getRowsByTarget().get("t1").get(0);
        Assertions.assertNull(outMidNil.getValues()[3], "CONTAINS branch returns explicit nil");
        Assertions.assertEquals("IS_100", outMidNil.getValues()[5]);

        // Also test complex per-branch Aviator expression fallback inside TGT_RULE_CHAIN
        MappingJobDsl hybridDsl = new MappingJobDsl();
        MappingJobDsl.TargetTableSpec hybridTgt = new MappingJobDsl.TargetTableSpec();
        hybridTgt.setTargetId("t_hyb");
        hybridTgt.setTable("TGT_HYB");
        hybridTgt.setFieldMappings(Arrays.asList(
                directField("A", "t0.STR_IN"),
                exprField("HYB_OUT",
                        "isBlank($tgt.A) ? 'EMPTY' : (($tgt.A != nil && string.startsWith(str($tgt.A), 'VIP')) ? concat($tgt.A, '_', trim(t0.SRC_NOTE)) : $tgt.A)")
        ));
        hybridDsl.setTargets(Collections.singletonList(hybridTgt));
        TransformEngine.PreparedTransformPlan hybPlan = engine.preparePlan(schema, hybridDsl, null, false);
        Assertions.assertEquals("TGT_RULE_CHAIN", getFieldExprKindName(hybPlan, 0, 1));
        Assertions.assertTrue(hybPlan.needsAviatorEnv, "Per-branch Aviator expression output requires Aviator env");
        Assertions.assertTrue(getTargetUsesTargetRowInAviator(hybPlan, 0),
                "Per-branch Aviator expression referencing $tgt.A must bind TargetRowView");

        TargetRow hybHit = engine.transformRow(
                new RowData(new Object[]{"VIP99", null, " GOLD ", null}),
                schema, hybridDsl, null, typeMapper, ctx, hybPlan).getRowsByTarget().get("t_hyb").get(0);
        Assertions.assertEquals("VIP99_GOLD", hybHit.getValues()[1]);

        TargetRow hybFastBranch = engine.transformRow(
                new RowData(new Object[]{"STD01", null, " NORM ", null}),
                schema, hybridDsl, null, typeMapper, ctx, hybPlan).getRowsByTarget().get("t_hyb").get(0);
        Assertions.assertEquals("STD01", hybFastBranch.getValues()[1]);
    }

    // =========================================================================
    // 2. Complex Aviator $tgt. Fallback (TargetRowView) & Zero Cross-Row Leakage
    // =========================================================================

    @Test
    @Order(5)
    void test2_ComplexAviatorTargetRowView_CaseInsensitiveAndZeroCrossRowLeakage() throws Exception {
        TransformEngine engine = new TransformEngine(new SnowflakeIdGenerator(5L));
        GenericTypeMapper typeMapper = new GenericTypeMapper();

        RowSchema schema = new RowSchema(
                Arrays.asList("t0.CODE", "t0.AMT", "t0.RATE", "t0.SUFFIX"),
                Arrays.asList(CanonicalType.STRING, CanonicalType.DECIMAL, CanonicalType.DECIMAL, CanonicalType.STRING));

        MappingJobDsl dsl = new MappingJobDsl();

        MappingJobDsl.TargetTableSpec t1 = new MappingJobDsl.TargetTableSpec();
        t1.setTargetId("t1");
        t1.setTable("TGT_CALC");
        MappingJobDsl.FieldMappingSpec fmA = directField("A", "t0.CODE");
        fmA.setTransforms(Arrays.asList("TRIM", "UPPER"));
        t1.setFieldMappings(Arrays.asList(
                fmA,
                directField("AMT", "t0.AMT"),
                directField("RATE", "t0.RATE"),
                directField("C", "t0.SUFFIX"),
                // Mixed case $tgt.amt / $tgt.Rate / $tgt.a / $tgt.c
                exprField("CALC_TOTAL", "$tgt.amt != nil && $tgt.Rate != nil ? round($tgt.AMT * $tgt.rate, 2) : nil"),
                exprField("LABEL", "concat($tgt.a, '-', $tgt.c, '=', $tgt.CALC_TOTAL)")
        ));

        // Second target table without $tgt. verifies TargetRowView does NOT leak across targets!
        MappingJobDsl.TargetTableSpec t2 = new MappingJobDsl.TargetTableSpec();
        t2.setTargetId("t2");
        t2.setTable("TGT_PLAIN");
        t2.setFieldMappings(Collections.singletonList(directField("PLAIN_CODE", "t0.CODE")));

        dsl.setTargets(Arrays.asList(t1, t2));

        TransformEngine.PreparedTransformPlan plan = engine.preparePlan(schema, dsl, null, false);
        Assertions.assertTrue(plan.needsAviatorEnv);
        Assertions.assertTrue(getTargetUsesTargetRowInAviator(plan, 0));
        Assertions.assertFalse(getTargetUsesTargetRowInAviator(plan, 1));

        TransformEngine.ReusableRowEnv reusedEnv = plan.newReusableEnv();
        Assertions.assertNotNull(reusedEnv);
        TransformEngine.TransformContext ctx = new TransformEngine.TransformContext(null, null, null);

        Object[][] rows = new Object[][]{
                {"  ord1 ", new BigDecimal("100.25"), new BigDecimal("0.075"), "CNY"},
                {"  ord2 ", null, new BigDecimal("0.10"), "USD"},
                {null, new BigDecimal("50"), new BigDecimal("0.20"), null},
                {"  ord4 ", new BigDecimal("200"), new BigDecimal("1.5"), "EUR"}
        };

        List<TargetRow> emittedT1 = new ArrayList<TargetRow>();
        for (int i = 0; i < rows.length; i++) {
            final List<TargetRow> rowBucket = new ArrayList<TargetRow>();
            engine.transformRowInto(
                    new RowData(rows[i]), schema, dsl, null, typeMapper, ctx, plan, reusedEnv,
                    new TransformEngine.TargetRowSink() {
                        @Override
                        public void accept(String targetKey, TargetRow row) {
                            if ("t1".equals(targetKey)) {
                                rowBucket.add(row);
                            }
                        }
                    });
            // After transformRowInto, TargetRowView MUST be cleared (no stale row reference!)
            Assertions.assertNull(reusedEnv.get("$tgt"), "reusedEnv $tgt must be cleared after buildTargetRow");
            Assertions.assertFalse(reusedEnv.containsKey("$tgt"));
            emittedT1.add(rowBucket.get(0));
        }

        // Row 0
        Assertions.assertEquals("ORD1", emittedT1.get(0).getValues()[0]);
        Assertions.assertEquals(0, new BigDecimal("7.52").compareTo((BigDecimal) emittedT1.get(0).getValues()[4]));
        Assertions.assertEquals("ORD1-CNY=7.52", emittedT1.get(0).getValues()[5]);

        // Row 1: AMT is null -> MUST NOT inherit Row 0's AMT or CALC_TOTAL!
        Assertions.assertEquals("ORD2", emittedT1.get(1).getValues()[0]);
        Assertions.assertNull(emittedT1.get(1).getValues()[4], "No cross-row leakage for null AMT");
        Assertions.assertEquals("ORD2-USD=", emittedT1.get(1).getValues()[5]);

        // Row 2: A and C are null -> MUST NOT inherit Row 1's A or C!
        Assertions.assertNull(emittedT1.get(2).getValues()[0]);
        Assertions.assertEquals(0, new BigDecimal("10.00").compareTo((BigDecimal) emittedT1.get(2).getValues()[4]));
        Assertions.assertEquals("-=10.00", emittedT1.get(2).getValues()[5]);

        // Row 3
        Assertions.assertEquals("ORD4", emittedT1.get(3).getValues()[0]);
        Assertions.assertEquals(0, new BigDecimal("300.00").compareTo((BigDecimal) emittedT1.get(3).getValues()[4]));
        Assertions.assertEquals("ORD4-EUR=300.00", emittedT1.get(3).getValues()[5]);
    }

    // =========================================================================
    // 3. Out-of-Order Declaration & Multi-Level DAG Topological Sort
    // =========================================================================

    @Test
    @Order(6)
    void test3_OutOfOrderDeclarationAndMultiLevelDagTopologicalSort() throws Exception {
        TransformEngine engine = new TransformEngine(new SnowflakeIdGenerator(6L));
        GenericTypeMapper typeMapper = new GenericTypeMapper();

        RowSchema schema = new RowSchema(
                Arrays.asList("t0.RAW_CODE", "t0.INDEP"),
                Arrays.asList(CanonicalType.STRING, CanonicalType.STRING));

        // Declare columns in reverse order: [D, E(indep), C, B, A]
        // D -> $tgt.C, C -> $tgt.B, B -> $tgt.A, A -> t0.RAW_CODE + TRIM + UPPER
        MappingJobDsl dsl = new MappingJobDsl();
        MappingJobDsl.TargetTableSpec tgt = new MappingJobDsl.TargetTableSpec();
        tgt.setTargetId("t1");
        tgt.setTable("TGT_DAG");

        MappingJobDsl.FieldMappingSpec fmD = exprField("D", "decode($tgt.C, 'TIER_GOLD', 'P0', 'P9')");
        MappingJobDsl.FieldMappingSpec fmE = directField("E", "t0.INDEP");
        MappingJobDsl.FieldMappingSpec fmC = exprField("C", "($tgt.B != nil && str($tgt.B) == 'GOLD') ? 'TIER_GOLD' : 'TIER_STD'");
        MappingJobDsl.FieldMappingSpec fmB = exprField("B", "dict('LEVEL_MAP', $tgt.A, 'STD')");
        MappingJobDsl.FieldMappingSpec fmA = directField("A", "t0.RAW_CODE");
        fmA.setTransforms(Arrays.asList("TRIM", "UPPER"));

        tgt.setFieldMappings(Arrays.asList(fmD, fmE, fmC, fmB, fmA));
        dsl.setTargets(Collections.singletonList(tgt));

        TransformEngine.TargetDependencyResult depRes = TransformEngine.validateTargetDependencies(tgt);
        Assertions.assertTrue(depRes.isValid());
        Assertions.assertTrue(depRes.hasDependencies());
        // Declaration indices: D=0, E=1, C=2, B=3, A=4
        // Independent nodes with inDegree 0: E(1) and A(4); min-heap pops E(1) then A(4), then B(3), C(2), D(0)!
        Assertions.assertArrayEquals(new int[]{1, 4, 3, 2, 0}, depRes.getEvalOrder(),
                "Kahn min-heap must preserve declaration order for independent nodes and evaluate A->B->C->D");

        TransformEngine.PreparedTransformPlan plan = engine.preparePlan(schema, dsl, null, false);
        Assertions.assertFalse(plan.needsAviatorEnv, "Entire reverse-ordered 4-level DAG must stay zero-Aviator!");
        Assertions.assertArrayEquals(new int[]{1, 4, 3, 2, 0}, getTargetEvalOrder(plan, 0));

        Map<String, Map<String, String>> dicts = Collections.singletonMap(
                "LEVEL_MAP", Collections.singletonMap("VIP", "GOLD"));
        TransformEngine.TransformContext ctx = new TransformEngine.TransformContext(null, dicts, null);

        TargetRow out = engine.transformRow(
                new RowData(new Object[]{"  vip  ", "IND_VAL"}),
                schema, dsl, null, typeMapper, ctx, plan).getRowsByTarget().get("t1").get(0);

        // Values array MUST remain strictly aligned with [D, E, C, B, A] declaration order!
        Assertions.assertEquals(5, out.getValues().length);
        Assertions.assertEquals("P0", out.getValues()[0], "slot 0 = D");
        Assertions.assertEquals("IND_VAL", out.getValues()[1], "slot 1 = E");
        Assertions.assertEquals("TIER_GOLD", out.getValues()[2], "slot 2 = C");
        Assertions.assertEquals("GOLD", out.getValues()[3], "slot 3 = B");
        Assertions.assertEquals("VIP", out.getValues()[4], "slot 4 = A");

        // Also verify zero-overhead evalOrder == null when NO $tgt. deps exist
        MappingJobDsl.TargetTableSpec noDepTgt = new MappingJobDsl.TargetTableSpec();
        noDepTgt.setTargetId("t_plain");
        noDepTgt.setTable("TGT_NO_DEP");
        noDepTgt.setFieldMappings(Arrays.asList(
                directField("X", "t0.RAW_CODE"),
                directField("Y", "t0.INDEP")));
        TransformEngine.TargetDependencyResult noDepRes = TransformEngine.validateTargetDependencies(noDepTgt);
        Assertions.assertTrue(noDepRes.isValid());
        Assertions.assertFalse(noDepRes.hasDependencies());
        Assertions.assertNull(noDepRes.getEvalOrder(), "evalOrder must be null when no $tgt. dependencies exist");
    }

    // =========================================================================
    // 4. RowExplode + $tgt.
    // =========================================================================

    @Test
    @Order(7)
    void test4_RowExplodeWithTargetFieldDerivation() {
        TransformEngine engine = new TransformEngine(new SnowflakeIdGenerator(7L));
        GenericTypeMapper typeMapper = new GenericTypeMapper();

        RowSchema schema = new RowSchema(
                Arrays.asList("t0.ORDER_ID", "t0.TAGS", "t0.P1", "t0.P2"),
                Arrays.asList(CanonicalType.STRING, CanonicalType.STRING, CanonicalType.STRING, CanonicalType.STRING));

        // 4a. SPLIT_STR explode
        MappingJobDsl dsl = new MappingJobDsl();
        MappingJobDsl.TargetTableSpec tSplit = new MappingJobDsl.TargetTableSpec();
        tSplit.setTargetId("t_split");
        tSplit.setTable("TGT_ORDER_TAG");
        MappingJobDsl.RowExplodeSpec expSplit = new MappingJobDsl.RowExplodeSpec();
        expSplit.setEnabled(true);
        expSplit.setMode("SPLIT_STR");
        expSplit.setSourceCols(Collections.singletonList("t0.TAGS"));
        expSplit.setDelimiter(",");
        expSplit.setItemAlias("item");
        expSplit.setSkipEmpty(true);
        tSplit.setRowExplode(expSplit);
        tSplit.setFieldMappings(Arrays.asList(
                directField("ORDER_ID", "t0.ORDER_ID"),
                exprField("TAG_CODE", "upper(trim(item))"),
                exprField("TAG_NAME", "decode($tgt.TAG_CODE, 'VIP', '高净值', 'NEW', '新客', '普通')"),
                exprField("TAG_FULL", "concat($tgt.ORDER_ID, '#', $explodeIdx, ':', $tgt.TAG_CODE, '=', $tgt.TAG_NAME)")
        ));

        // 4b. COLUMNS explode
        MappingJobDsl.TargetTableSpec tCols = new MappingJobDsl.TargetTableSpec();
        tCols.setTargetId("t_cols");
        tCols.setTable("TGT_PHONES");
        MappingJobDsl.RowExplodeSpec expCols = new MappingJobDsl.RowExplodeSpec();
        expCols.setEnabled(true);
        expCols.setMode("COLUMNS");
        expCols.setSourceCols(Arrays.asList("t0.P1", "t0.P2"));
        expCols.setItemAlias("phone");
        expCols.setSkipEmpty(true);
        tCols.setRowExplode(expCols);
        tCols.setFieldMappings(Arrays.asList(
                exprField("PHONE_CLEAN", "trim(phone)"),
                exprField("PHONE_MASKED", "$tgt.PHONE_CLEAN")
        ));
        tCols.getFieldMappings().get(1).setTransforms(Collections.singletonList("MASK_PHONE"));

        dsl.setTargets(Arrays.asList(tSplit, tCols));

        TransformEngine.PreparedTransformPlan plan = engine.preparePlan(schema, dsl, null, false);
        TransformEngine.TransformContext ctx = new TransformEngine.TransformContext(null, null, null);

        TransformEngine.TransformResult tr = engine.transformRow(
                new RowData(new Object[]{"O100", " vip , , new , std ", " 13800001111 ", " 13900002222 "}),
                schema, dsl, null, typeMapper, ctx, plan);

        List<TargetRow> splitRows = tr.getRowsByTarget().get("t_split");
        Assertions.assertEquals(3, splitRows.size());
        Assertions.assertEquals("VIP", splitRows.get(0).getValues()[1]);
        Assertions.assertEquals("高净值", splitRows.get(0).getValues()[2]);
        Assertions.assertEquals("O100#0:VIP=高净值", splitRows.get(0).getValues()[3]);

        Assertions.assertEquals("NEW", splitRows.get(1).getValues()[1]);
        Assertions.assertEquals("新客", splitRows.get(1).getValues()[2]);
        Assertions.assertEquals("O100#1:NEW=新客", splitRows.get(1).getValues()[3]);

        Assertions.assertEquals("STD", splitRows.get(2).getValues()[1]);
        Assertions.assertEquals("普通", splitRows.get(2).getValues()[2]);
        Assertions.assertEquals("O100#2:STD=普通", splitRows.get(2).getValues()[3]);

        List<TargetRow> phoneRows = tr.getRowsByTarget().get("t_cols");
        Assertions.assertEquals(2, phoneRows.size());
        Assertions.assertEquals("13800001111", phoneRows.get(0).getValues()[0]);
        Assertions.assertEquals("138****1111", phoneRows.get(0).getValues()[1]);
        Assertions.assertEquals("13900002222", phoneRows.get(1).getValues()[0]);
        Assertions.assertEquals("139****2222", phoneRows.get(1).getValues()[1]);
    }

    // =========================================================================
    // 5. routeCondition + $tgt. (Skipped target consumes ZERO sequences)
    // =========================================================================

    @Test
    @Order(8)
    void test5_RouteConditionWithTargetDerivationDoesNotConsumeSkippedSequence() {
        TransformEngine engine = new TransformEngine(new SnowflakeIdGenerator(8L));
        GenericTypeMapper typeMapper = new GenericTypeMapper();

        RowSchema schema = new RowSchema(
                Arrays.asList("t0.FLAG", "t0.CODE"),
                Arrays.asList(CanonicalType.STRING, CanonicalType.STRING));

        final AtomicLong seqCounter = new AtomicLong(0L);
        TransformEngine.TableSequenceProvider seqProvider = new TransformEngine.TableSequenceProvider() {
            @Override
            public long nextId(String seqCode) {
                return nextAllocation(seqCode).getValue();
            }

            @Override
            public TransformEngine.TableSequenceAllocation nextAllocation(String seqCode) {
                return new TransformEngine.TableSequenceAllocation(seqCounter.incrementAndGet(), "NO", 4);
            }
        };

        MappingJobDsl dsl = new MappingJobDsl();

        MappingJobDsl.TargetTableSpec tYes = new MappingJobDsl.TargetTableSpec();
        tYes.setTargetId("t_yes");
        tYes.setTable("TGT_YES");
        tYes.setRouteCondition("t0.FLAG == 'YES'");
        tYes.setFieldMappings(Arrays.asList(
                exprField("B_DERIVED", "$tgt.A_SEQ"),
                exprField("A_SEQ", "tableSeq('ROUTE_SEQ')")
        ));

        MappingJobDsl.TargetTableSpec tNo = new MappingJobDsl.TargetTableSpec();
        tNo.setTargetId("t_no");
        tNo.setTable("TGT_NO");
        tNo.setRouteCondition("t0.FLAG == 'NO'");
        tNo.setFieldMappings(Arrays.asList(
                directField("A_CODE", "t0.CODE"),
                exprField("B_CAT", "decode($tgt.A_CODE, 'X', 'CAT_X', 'CAT_OTHER')")
        ));

        dsl.setTargets(Arrays.asList(tYes, tNo));
        TransformEngine.PreparedTransformPlan plan = engine.preparePlan(schema, dsl, null, false);
        TransformEngine.TransformContext ctx = new TransformEngine.TransformContext(
                null, null, null, null, null, seqProvider);

        // Row 1: FLAG = 'NO' -> t_yes skipped, sequence NOT consumed (0!), t_no computes cleanly
        TransformEngine.TransformResult r1 = engine.transformRow(
                new RowData(new Object[]{"NO", "X"}), schema, dsl, null, typeMapper, ctx, plan);
        Assertions.assertEquals(0L, seqCounter.get(), "Skipped target must NOT consume tableSeq!");
        Assertions.assertEquals(1, r1.getSkippedByTarget().get("t_yes").intValue());
        Assertions.assertNull(r1.getRowsByTarget().get("t_yes"));
        TargetRow noRow = r1.getRowsByTarget().get("t_no").get(0);
        Assertions.assertEquals("X", noRow.getValues()[0]);
        Assertions.assertEquals("CAT_X", noRow.getValues()[1]);

        // Row 2: FLAG = 'YES' -> t_yes consumes sequence #1 and derives B_DERIVED = A_SEQ
        TransformEngine.TransformResult r2 = engine.transformRow(
                new RowData(new Object[]{"YES", "Y"}), schema, dsl, null, typeMapper, ctx, plan);
        Assertions.assertEquals(1L, seqCounter.get(), "Matched target consumes exactly 1 sequence");
        Assertions.assertEquals(1, r2.getSkippedByTarget().get("t_no").intValue());
        TargetRow yesRow = r2.getRowsByTarget().get("t_yes").get(0);
        Assertions.assertEquals("NO0001", yesRow.getValues()[0]);
        Assertions.assertEquals("NO0001", yesRow.getValues()[1]);
    }

    // =========================================================================
    // 6. Validation & Fail-Fast Error Handling (TransformEngine + DryRunExecutor + McpSemanticAnalyzer)
    // =========================================================================

    @Test
    @Order(9)
    void test6_ValidationAndFailFastAcrossEngineDryRunAndMcpLinter() throws Exception {
        TransformEngine engine = new TransformEngine(new SnowflakeIdGenerator(9L));
        RowSchema schema = new RowSchema(
                Collections.singletonList("t0.ID"),
                Collections.singletonList(CanonicalType.STRING));

        // 6a. Self-reference: A -> $tgt.A
        MappingJobDsl selfRefDsl = singleTargetDsl("TGT_ERR", Arrays.asList(
                exprField("A", "concat($tgt.A, '_x')")));
        assertValidationFailure(engine, schema, selfRefDsl, TransformEngine.TargetDependencyIssue.CODE_SELF_REF);

        // 6b. 2-node cycle: A -> $tgt.B, B -> $tgt.A
        MappingJobDsl cycle2Dsl = singleTargetDsl("TGT_ERR", Arrays.asList(
                exprField("A", "$tgt.B"),
                exprField("B", "$tgt.A")));
        TransformEngine.TargetDependencyResult c2Res =
                assertValidationFailure(engine, schema, cycle2Dsl, TransformEngine.TargetDependencyIssue.CODE_CYCLE);
        List<String> c2Path = c2Res.getIssues().get(0).getCyclePath();
        Assertions.assertTrue(c2Path.contains("A") && c2Path.contains("B"), "2-node cycle path must contain A & B: " + c2Path);

        // 6c. 3-node cycle: A -> $tgt.B, B -> $tgt.C, C -> $tgt.A
        MappingJobDsl cycle3Dsl = singleTargetDsl("TGT_ERR", Arrays.asList(
                exprField("A", "$tgt.B"),
                exprField("B", "$tgt.C"),
                exprField("C", "$tgt.A")));
        TransformEngine.TargetDependencyResult c3Res =
                assertValidationFailure(engine, schema, cycle3Dsl, TransformEngine.TargetDependencyIssue.CODE_CYCLE);
        List<String> c3Path = c3Res.getIssues().get(0).getCyclePath();
        Assertions.assertTrue(c3Path.contains("A") && c3Path.contains("B") && c3Path.contains("C"),
                "3-node cycle path must contain A, B & C: " + c3Path);

        // 6d. Missing/unmapped target column: $tgt.NO_SUCH_COL
        MappingJobDsl missingColDsl = singleTargetDsl("TGT_ERR", Arrays.asList(
                directField("A", "t0.ID"),
                exprField("B", "$tgt.NO_SUCH_COL")));
        assertValidationFailure(engine, schema, missingColDsl, TransformEngine.TargetDependencyIssue.CODE_MISSING_COL);

        // 6e. Invalid scope: contextVars, routeCondition, idMappingOutput (oldKeyExpr & newKeyExpr)
        MappingJobDsl badCtxDsl = singleTargetDsl("TGT_ERR", Collections.singletonList(directField("A", "t0.ID")));
        MappingJobDsl.ContextVarSpec badCv = new MappingJobDsl.ContextVarSpec();
        badCv.setName("v1");
        badCv.setExpr("$tgt.A");
        badCtxDsl.setContextVars(Collections.singletonList(badCv));
        assertValidationFailure(engine, schema, badCtxDsl, TransformEngine.TargetDependencyIssue.CODE_INVALID_SCOPE);

        MappingJobDsl badRouteDsl = singleTargetDsl("TGT_ERR", Collections.singletonList(directField("A", "t0.ID")));
        badRouteDsl.getTargets().get(0).setRouteCondition("$tgt.A == '1'");
        assertValidationFailure(engine, schema, badRouteDsl, TransformEngine.TargetDependencyIssue.CODE_INVALID_SCOPE);

        MappingJobDsl badIdMapDsl = singleTargetDsl("TGT_ERR", Collections.singletonList(directField("A", "t0.ID")));
        MappingJobDsl.IdMappingOutputSpec idOut = new MappingJobDsl.IdMappingOutputSpec();
        idOut.setEnabled(true);
        idOut.setDomain("DOM_X");
        idOut.setOldKeyExpr("$tgt.A");
        idOut.setNewKeyExpr("$tgt.A");
        badIdMapDsl.setIdMappingOutput(idOut);
        TransformEngine.TargetDependencyResult idRes =
                assertValidationFailure(engine, schema, badIdMapDsl, TransformEngine.TargetDependencyIssue.CODE_INVALID_SCOPE);
        Assertions.assertEquals(2, idRes.getIssues().size(), "Both oldKeyExpr and newKeyExpr must be flagged");

        // 6f. String literal / Aviator comment containing '$tgt.NO_SUCH_COL' must NOT false-positive,
        //     while #{...} interpolation MUST be detected!
        Assertions.assertTrue(TransformEngine.extractTargetColRefs("'$tgt.NO_SUCH_COL'").isEmpty());
        Assertions.assertTrue(TransformEngine.extractTargetColRefs("## $tgt.NO_SUCH_COL\n'ok'").isEmpty());
        Assertions.assertEquals(Collections.singletonList("NO_SUCH_COL"),
                TransformEngine.extractTargetColRefs("\"prefix_#{$tgt.NO_SUCH_COL}\""));

        // 6g. DryRunExecutor structured RowError reporting (rowIndex == -1, source == "TARGET_DEP")
        H2Dialect h2 = new H2Dialect();
        DialectRegistry dialectRegistry = Mockito.mock(DialectRegistry.class);
        Mockito.when(dialectRegistry.get("H2")).thenReturn(h2);
        DynamicDataSourceManager dsManager = Mockito.mock(DynamicDataSourceManager.class);
        MetadataService metadataService = Mockito.mock(MetadataService.class);

        TableMeta tgtMeta = new TableMeta();
        tgtMeta.setTableName("TGT_ERR");
        tgtMeta.setColumns(Arrays.asList(
                colMeta("A", CanonicalType.STRING, 64, 0, 0, true),
                colMeta("B", CanonicalType.STRING, 64, 0, 0, true),
                colMeta("C", CanonicalType.STRING, 64, 0, 0, true)));
        Mockito.when(metadataService.inspectTable(Mockito.eq(2L), Mockito.any(), Mockito.eq("TGT_ERR")))
                .thenReturn(tgtMeta);

        DryRunExecutor dryRunExecutor = new DryRunExecutor(
                dsManager, dialectRegistry, metadataService, new SnowflakeIdGenerator(91L));
        MigProject project = new MigProject();
        project.setId(100L);
        project.setSourceDsId(1L);
        project.setTargetDsId(2L);
        project.setSourceSchema("PUBLIC");
        project.setTargetSchema("PUBLIC");
        MigDatasource srcDs = h2Datasource(1L);
        MigDatasource tgtDs = h2Datasource(2L);

        List<Map<String, Object>> sampleRows = Collections.singletonList(
                Collections.<String, Object>singletonMap("t0.ID", "1001"));

        DryRunExecutor.DryRunResult drCycle = dryRunExecutor.execute(
                project, srcDs, tgtDs, cycle3Dsl, Collections.<String, Map<String, String>>emptyMap(),
                5, false, null, sampleRows);
        Assertions.assertFalse(drCycle.getErrors().isEmpty(), "DryRunExecutor must report 3-node cycle as RowError");
        DryRunExecutor.RowError cycleErr = drCycle.getErrors().get(0);
        Assertions.assertEquals(-1, cycleErr.getRowIndex());
        Assertions.assertEquals("TARGET_DEP", cycleErr.getSource());
        Assertions.assertEquals("t1", cycleErr.getTargetId());
        Assertions.assertTrue(cycleErr.getMessage().contains("循环引用"), "Cycle error msg: " + cycleErr.getMessage());

        DryRunExecutor.DryRunResult drMissing = dryRunExecutor.execute(
                project, srcDs, tgtDs, missingColDsl, Collections.<String, Map<String, String>>emptyMap(),
                5, false, null, sampleRows);
        Assertions.assertFalse(drMissing.getErrors().isEmpty());
        DryRunExecutor.RowError missErr = drMissing.getErrors().get(0);
        Assertions.assertEquals(-1, missErr.getRowIndex());
        Assertions.assertEquals("TARGET_DEP", missErr.getSource());
        Assertions.assertEquals("B", missErr.getColumnName());
        Assertions.assertTrue(missErr.getMessage().contains("NO_SUCH_COL"));

        // 6h. McpSemanticAnalyzer.lintDsl reports cycle/missing/scope errors AND zero false warnings on valid $tgt DSL
        DictService dictService = Mockito.mock(DictService.class);
        Mockito.when(dictService.listDictCodesUpper(100L)).thenReturn(Collections.singleton("STATUS_DICT"));
        MappingJobService jobService = Mockito.mock(MappingJobService.class);
        Mockito.when(jobService.listIdMappingDomains(100L)).thenReturn(Collections.<String>emptyList());
        DatasourceService dsService = Mockito.mock(DatasourceService.class);

        TableMeta srcMeta = new TableMeta();
        srcMeta.setTableName("SRC_ERR");
        srcMeta.setColumns(Collections.singletonList(colMeta("ID", CanonicalType.STRING, 64, 0, 0, true)));
        Mockito.when(metadataService.inspectTablesBatch(Mockito.eq(1L), Mockito.any(), Mockito.anyCollection()))
                .thenReturn(Collections.singletonMap("SRC_ERR", srcMeta));
        Mockito.when(metadataService.inspectTablesBatch(Mockito.eq(2L), Mockito.any(), Mockito.anyCollection()))
                .thenReturn(Collections.singletonMap("TGT_ERR", tgtMeta));
        Mockito.when(metadataService.inspectTablesBatch(Mockito.eq(1L), Mockito.any(), Mockito.anyCollection(), Mockito.anyBoolean()))
                .thenReturn(Collections.singletonMap("SRC_ERR", srcMeta));
        Mockito.when(metadataService.inspectTablesBatch(Mockito.eq(2L), Mockito.any(), Mockito.anyCollection(), Mockito.anyBoolean()))
                .thenReturn(Collections.singletonMap("TGT_ERR", tgtMeta));
        Mockito.when(metadataService.inspectTable(Mockito.eq(1L), Mockito.any(), Mockito.eq("SRC_ERR"), Mockito.anyBoolean()))
                .thenReturn(srcMeta);
        Mockito.when(metadataService.inspectTable(Mockito.eq(2L), Mockito.any(), Mockito.eq("TGT_ERR"), Mockito.anyBoolean()))
                .thenReturn(tgtMeta);

        McpSemanticAnalyzer analyzer = new McpSemanticAnalyzer(
                metadataService, dictService, jobService, dsService, dsManager, dialectRegistry);

        attachSingleSource(cycle3Dsl, "SRC_ERR");
        Map<String, Object> cycleLint = analyzer.lintDsl(project, cycle3Dsl);
        @SuppressWarnings("unchecked")
        List<String> cycleWarns = (List<String>) cycleLint.get("warnings");
        Assertions.assertTrue(cycleWarns.stream().anyMatch(w -> w.contains("循环引用")),
                "lintDsl must flag cycle: " + cycleWarns);

        attachSingleSource(missingColDsl, "SRC_ERR");
        Map<String, Object> missLint = analyzer.lintDsl(project, missingColDsl);
        @SuppressWarnings("unchecked")
        List<String> missWarns = (List<String>) missLint.get("warnings");
        Assertions.assertTrue(missWarns.stream().anyMatch(w -> w.contains("NO_SUCH_COL")),
                "lintDsl must flag missing $tgt col: " + missWarns);

        attachSingleSource(badCtxDsl, "SRC_ERR");
        Map<String, Object> scopeLint = analyzer.lintDsl(project, badCtxDsl);
        @SuppressWarnings("unchecked")
        List<String> scopeWarns = (List<String>) scopeLint.get("warnings");
        Assertions.assertTrue(scopeWarns.stream().anyMatch(w -> w.contains("禁止引用 $tgt.")),
                "lintDsl must flag invalid $tgt scope: " + scopeWarns);

        // Valid $tgt DSL -> ZERO false warnings!
        MappingJobDsl validDsl = singleTargetDsl("TGT_ERR", Arrays.asList(
                directField("A", "t0.ID"),
                exprField("B", "dict('STATUS_DICT', $tgt.A, 'DEF')"),
                exprField("C", "decode($tgt.B, 'DEF', 'X', $tgt.A)")));
        attachSingleSource(validDsl, "SRC_ERR");
        Map<String, Object> validLint = analyzer.lintDsl(project, validDsl);
        @SuppressWarnings("unchecked")
        List<String> validWarns = (List<String>) validLint.get("warnings");
        Assertions.assertTrue(validWarns.isEmpty(),
                "Valid $tgt. DSL must produce ZERO lint warnings, got: " + validWarns);
    }

    // =========================================================================
    // 7. SourceSqlBuilder Column Pruning with $tgt.
    // =========================================================================

    @Test
    @Order(10)
    void test7_SourceSqlBuilderColumnPruningIgnoresTargetRefs() throws Exception {
        final String url = uniqueH2Url("tgt_prune");
        H2Dialect h2 = new H2Dialect();
        TransformEngine engine = new TransformEngine(new SnowflakeIdGenerator(10L));

        try (Connection conn = DriverManager.getConnection(url, "sa", "")) {
            try (Statement st = conn.createStatement()) {
                st.execute("CREATE TABLE SRC_WIDE ("
                        + "ID INT PRIMARY KEY, CODE VARCHAR(32), NAME VARCHAR(64), "
                        + "EXTRA_1 VARCHAR(64), EXTRA_2 VARCHAR(64), EXTRA_3 VARCHAR(64), EXTRA_4 VARCHAR(64))");
                st.execute("INSERT INTO SRC_WIDE VALUES (1, 'c1', 'Alice', 'e1', 'e2', 'e3', 'e4')");
            }

            MappingJobDsl dsl = new MappingJobDsl();
            attachSingleSource(dsl, "SRC_WIDE");
            MappingJobDsl.TargetTableSpec tgt = new MappingJobDsl.TargetTableSpec();
            tgt.setTargetId("t1");
            tgt.setTable("TGT_WIDE");
            MappingJobDsl.FieldMappingSpec fmCode = directField("A", "t0.CODE");
            fmCode.setTransforms(Arrays.asList("TRIM", "UPPER"));
            tgt.setFieldMappings(Arrays.asList(
                    directField("ID", "t0.ID"),
                    fmCode,
                    exprField("B", "$tgt.A"),
                    exprField("C", "decode($tgt.A, 'C1', 'ONE', 'OTHER')"),
                    exprField("D", "($tgt.A != nil && string.contains(str($tgt.A), 'C')) ? concat($tgt.A, '-', $tgt.C) : nil")
            ));
            dsl.setTargets(Collections.singletonList(tgt));

            SourceSqlBuilder.CompiledSourceSql compiled = SourceSqlBuilder.build(
                    dsl, "PUBLIC", conn, h2.metadataInspector(), h2.sqlQuoter(), engine, true);

            String sql = compiled.getSql();
            Assertions.assertFalse(sql.contains("*"), "Column pruning must NOT fall back to SELECT *: " + sql);
            Assertions.assertFalse(sql.toLowerCase(Locale.ROOT).contains("$tgt"),
                    "SQL projection must NEVER contain $tgt: " + sql);
            Assertions.assertEquals(2, compiled.getColumnAliases().size(),
                    "Only ID and CODE should be projected, got: " + compiled.getColumnAliases());
            Assertions.assertTrue(compiled.getColumnAliases().contains("t0.ID"));
            Assertions.assertTrue(compiled.getColumnAliases().contains("t0.CODE"));
            Assertions.assertFalse(sql.contains("EXTRA_1"), "Unused column EXTRA_1 must be pruned: " + sql);
            Assertions.assertFalse(sql.contains("NAME"), "Unused column NAME must be pruned: " + sql);

            // Verify generated SQL executes cleanly against H2
            try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
                Assertions.assertTrue(rs.next());
                Assertions.assertEquals(1, rs.getInt(1));
                Assertions.assertEquals("c1", rs.getString(2));
            }
        }
    }

    // =========================================================================
    // 8. LookupBatchPrefetcher + Real H2 JDBC E2E (Preload 0-Query + Pushdown Skip + LRU Fallback)
    // =========================================================================

    @Test
    @Order(11)
    void test8_LookupBatchPrefetcherAndH2E2E_PreloadZeroDbQueriesAndLruFallback() throws Exception {
        final String tgtUrl = uniqueH2Url("tgt_lkp_e2e");
        final String srcUrl = uniqueH2Url("src_lkp_e2e");
        H2Dialect h2 = new H2Dialect();

        try (Connection keepTgt = DriverManager.getConnection(tgtUrl, "sa", "");
             Connection keepSrc = DriverManager.getConnection(srcUrl, "sa", "")) {
            try (Statement st = keepTgt.createStatement()) {
                st.execute("CREATE SCHEMA TGT_SC");
                st.execute("CREATE TABLE TGT_SC.DIM_REGION (REG_CODE VARCHAR(32) PRIMARY KEY, REG_NAME VARCHAR(64))");
                st.execute("INSERT INTO TGT_SC.DIM_REGION VALUES ('NORTH', '华北区')");
                st.execute("INSERT INTO TGT_SC.DIM_REGION VALUES ('SOUTH', '华南区')");
                st.execute("INSERT INTO TGT_SC.DIM_REGION VALUES ('EAST',  '华东区')");
            }
            try (Statement st = keepSrc.createStatement()) {
                st.execute("CREATE SCHEMA SRC_SC");
                st.execute("CREATE TABLE SRC_SC.DIM_SRC (SRC_CODE VARCHAR(32) PRIMARY KEY, SRC_NAME VARCHAR(64))");
                st.execute("INSERT INTO SRC_SC.DIM_SRC VALUES ('NORTH', '老华北')");
                st.execute("INSERT INTO SRC_SC.DIM_SRC VALUES ('SOUTH', '老华南')");
                st.execute("INSERT INTO SRC_SC.DIM_SRC VALUES ('EAST',  '老华东')");
            }

            final AtomicInteger tgtConnOpens = new AtomicInteger(0);
            final AtomicInteger srcConnOpens = new AtomicInteger(0);
            MigDatasource srcDs = h2Datasource(11L);
            MigDatasource tgtDs = h2Datasource(22L);

            DynamicDataSourceManager dsManager = Mockito.mock(DynamicDataSourceManager.class);
            Mockito.when(dsManager.getConnection(Mockito.any(MigDatasource.class))).thenAnswer(new Answer<Connection>() {
                @Override
                public Connection answer(InvocationOnMock inv) throws Throwable {
                    MigDatasource arg = inv.getArgument(0);
                    if (arg != null && Long.valueOf(11L).equals(arg.getId())) {
                        srcConnOpens.incrementAndGet();
                        return DriverManager.getConnection(srcUrl, "sa", "");
                    }
                    tgtConnOpens.incrementAndGet();
                    return DriverManager.getConnection(tgtUrl, "sa", "");
                }
            });

            MappingJobDsl dsl = new MappingJobDsl();
            MappingJobDsl.TargetTableSpec tgt = new MappingJobDsl.TargetTableSpec();
            tgt.setTargetId("t1");
            tgt.setTable("TGT_FACT");
            MappingJobDsl.FieldMappingSpec fmA = directField("A_CODE", "t0.RAW_REG");
            fmA.setTransforms(Arrays.asList("TRIM", "UPPER"));
            tgt.setFieldMappings(Arrays.asList(
                    fmA,
                    exprField("TGT_SQL_NAME",
                            "targetSql(\"SELECT REG_NAME FROM TGT_SC.DIM_REGION WHERE REG_CODE = ?\", $tgt.A_CODE)"),
                    exprField("DB_LKP_NAME",
                            "dbLookup('TGT_SC.DIM_REGION', 'REG_CODE', $tgt.A_CODE, 'REG_NAME', 'NO_REGION')"),
                    exprField("SRC_SQL_NAME",
                            "sourceSql(\"SELECT SRC_NAME FROM SRC_SC.DIM_SRC WHERE SRC_CODE = ?\", $tgt.A_CODE)")
            ));
            dsl.setTargets(Collections.singletonList(tgt));

            RowSchema schema = new RowSchema(
                    Collections.singletonList("t0.RAW_REG"),
                    Collections.singletonList(CanonicalType.STRING));

            // 8a. Static lookup detection & pushdown guard
            Assertions.assertTrue(LookupBatchPrefetcher.hasAnyLookups(dsl));
            Assertions.assertTrue(LookupBatchPrefetcher.hasTargetLookups(dsl));
            Assertions.assertTrue(LookupBatchPrefetcher.hasSourceLookups(dsl));
            Assertions.assertTrue(LookupBatchPrefetcher.extractPushableSourceLookups(dsl).isEmpty(),
                    "extractPushableSourceLookups MUST skip $tgt.-keyed sourceSql (no broken SQL pushdown!)");

            LookupBatchPrefetcher prefetcher = LookupBatchPrefetcher.compile(dsl, schema);
            Assertions.assertTrue(prefetcher.hasAnyLookups());
            Assertions.assertTrue(prefetcher.hasTargetLookups());
            Assertions.assertTrue(prefetcher.hasSourceLookups());
            Assertions.assertFalse(prefetcher.hasBatchableLookups(),
                    "Pure $tgt.-keyed lookups must not attempt pre-transform chunk IN-prefetch");
            Assertions.assertEquals(3, prefetcher.getDescriptorCount(),
                    "All 3 $tgt.-keyed lookup descriptors must be compiled for small-table preload");

            // 8b. Small-table full preload -> 0 DB queries at runtime!
            TargetLookupCache preloadedTgtCache = new TargetLookupCache(dsManager, tgtDs, h2, "TGT_SC", "targetSql/targetRow");
            TargetLookupCache preloadedSrcCache = new TargetLookupCache(dsManager, srcDs, h2, "SRC_SC", "sourceSql/sourceRow");
            try {
                prefetcher.preloadSmallTables(
                        preloadedTgtCache, preloadedSrcCache,
                        Collections.<String>singleton("TGT_FACT"), 1000, new AtomicBoolean(false));

                Assertions.assertTrue(tgtConnOpens.get() > 0, "Preload must load target dimension table once");
                Assertions.assertTrue(srcConnOpens.get() > 0, "Preload must load source dimension table once");
                // Reset counters AFTER preload to prove ZERO runtime DB queries!
                tgtConnOpens.set(0);
                srcConnOpens.set(0);

                TransformEngine engine = new TransformEngine(new SnowflakeIdGenerator(11L));
                TransformEngine.PreparedTransformPlan plan = engine.preparePlan(schema, dsl, null, false);
                TransformEngine.TransformContext ctx = new TransformEngine.TransformContext(
                        null, null, null, preloadedTgtCache, preloadedSrcCache);

                String[] inputs = new String[]{
                        " north ", "SOUTH", "east ", "NORTH", "MISS_KEY", null, "  south  ", "EAST"
                };
                String[][] expected = new String[][]{
                        {"NORTH", "华北区", "华北区", "老华北"},
                        {"SOUTH", "华南区", "华南区", "老华南"},
                        {"EAST",  "华东区", "华东区", "老华东"},
                        {"NORTH", "华北区", "华北区", "老华北"},
                        {"MISS_KEY", null, "NO_REGION", null},
                        {null, null, "NO_REGION", null},
                        {"SOUTH", "华南区", "华南区", "老华南"},
                        {"EAST",  "华东区", "华东区", "老华东"}
                };

                for (int i = 0; i < inputs.length; i++) {
                    TargetRow out = engine.transformRow(new RowData(new Object[]{inputs[i]}),
                            schema, dsl, null, h2.typeMapper(), ctx, plan).getRowsByTarget().get("t1").get(0);
                    Assertions.assertEquals(expected[i][0], out.getValues()[0], "Row " + i + " A_CODE");
                    Assertions.assertEquals(expected[i][1], out.getValues()[1], "Row " + i + " TGT_SQL_NAME");
                    Assertions.assertEquals(expected[i][2], out.getValues()[2], "Row " + i + " DB_LKP_NAME");
                    Assertions.assertEquals(expected[i][3], out.getValues()[3], "Row " + i + " SRC_SQL_NAME");
                }

                Assertions.assertEquals(0, tgtConnOpens.get(),
                        "Preloaded $tgt.-keyed targetSql & dbLookup MUST execute 0 DB queries at runtime!");
                Assertions.assertEquals(0, srcConnOpens.get(),
                        "Preloaded $tgt.-keyed sourceSql MUST execute 0 DB queries at runtime!");

                TargetLookupCache.LookupDiagnosticsSnapshot tgtSnap = preloadedTgtCache.snapshotDiagnostics();
                TargetLookupCache.LookupDiagnosticsSnapshot srcSnap = preloadedSrcCache.snapshotDiagnostics();
                Assertions.assertEquals(0L, tgtSnap.getPointSqlCount());
                Assertions.assertEquals(0L, srcSnap.getPointSqlCount());
                Assertions.assertTrue(tgtSnap.getPreloadHits() >= 14L, "Expected preload hits on target cache: " + tgtSnap.getPreloadHits());
                Assertions.assertTrue(srcSnap.getPreloadHits() >= 7L, "Expected preload hits on source cache: " + srcSnap.getPreloadHits());
                Assertions.assertTrue(tgtSnap.getPreloadedTables().size() >= 1);
                Assertions.assertTrue(srcSnap.getPreloadedTables().size() >= 1);
            } finally {
                preloadedTgtCache.close();
                preloadedSrcCache.close();
            }

            // 8c. Non-preloaded fallback via TargetLookupCache 50k LRU cache with $tgt.A
            tgtConnOpens.set(0);
            srcConnOpens.set(0);
            TargetLookupCache lruTgtCache = new TargetLookupCache(dsManager, tgtDs, h2, "TGT_SC", "targetSql/targetRow");
            TargetLookupCache lruSrcCache = new TargetLookupCache(dsManager, srcDs, h2, "SRC_SC", "sourceSql/sourceRow");
            try {
                TransformEngine engine = new TransformEngine(new SnowflakeIdGenerator(12L));
                TransformEngine.PreparedTransformPlan plan = engine.preparePlan(schema, dsl, null, false);
                TransformEngine.TransformContext ctx = new TransformEngine.TransformContext(
                        null, null, null, lruTgtCache, lruSrcCache);

                // 6 rows with only 2 distinct non-null keys ('NORTH', 'MISS_X') -> LRU must absorb all repeat lookups!
                String[] lruInputs = new String[]{"north", " NORTH ", "NORTH", "miss_x", "MISS_X", null};
                for (int i = 0; i < lruInputs.length; i++) {
                    TargetRow out = engine.transformRow(new RowData(new Object[]{lruInputs[i]}),
                            schema, dsl, null, h2.typeMapper(), ctx, plan).getRowsByTarget().get("t1").get(0);
                    if (i < 3) {
                        Assertions.assertEquals("华北区", out.getValues()[1]);
                        Assertions.assertEquals("华北区", out.getValues()[2]);
                        Assertions.assertEquals("老华北", out.getValues()[3]);
                    } else {
                        Assertions.assertNull(out.getValues()[1]);
                        Assertions.assertEquals("NO_REGION", out.getValues()[2]);
                        Assertions.assertNull(out.getValues()[3]);
                    }
                }
                // targetSql has 2 distinct non-null keys + 1 null key (cached); dbLookup skips null & has 2 distinct keys -> <= 5 point queries across 18 calls
                TargetLookupCache.LookupDiagnosticsSnapshot lruTgtSnap = lruTgtCache.snapshotDiagnostics();
                TargetLookupCache.LookupDiagnosticsSnapshot lruSrcSnap = lruSrcCache.snapshotDiagnostics();
                Assertions.assertTrue(lruTgtSnap.getCacheHits() >= 6L,
                        "Repeated $tgt.A keys must hit LRU cache: hits=" + lruTgtSnap.getCacheHits());
                Assertions.assertTrue(lruSrcSnap.getCacheHits() >= 3L,
                        "Repeated $tgt.A keys must hit source LRU cache: hits=" + lruSrcSnap.getCacheHits());
                Assertions.assertTrue(lruTgtSnap.getPointSqlCount() <= 5L,
                        "LRU cache must cap point queries to distinct keys, got: " + lruTgtSnap.getPointSqlCount());
                Assertions.assertTrue(lruSrcSnap.getPointSqlCount() <= 3L,
                        "LRU cache must cap source point queries to distinct keys, got: " + lruSrcSnap.getPointSqlCount());
            } finally {
                lruTgtCache.close();
                lruSrcCache.close();
            }
        }
    }

    // =========================================================================
    // 9. DryRunExecutor.execute + evalExpressionSandbox(..., targetRows) + LineageService
    // =========================================================================

    @Test
    @Order(12)
    void test9_DryRunExecute_SandboxWithTargetRows_AndLineageService() throws Exception {
        final String url = uniqueH2Url("dryrun_sandbox_tgt");
        H2Dialect h2 = new H2Dialect();

        try (Connection keep = DriverManager.getConnection(url, "sa", "")) {
            try (Statement st = keep.createStatement()) {
                st.execute("CREATE SCHEMA PUBLIC_TEST");
                st.execute("CREATE TABLE PUBLIC_TEST.DIM_DEPT (CODE VARCHAR(32) PRIMARY KEY, NAME VARCHAR(64))");
                st.execute("INSERT INTO PUBLIC_TEST.DIM_DEPT VALUES ('D01', '研发部')");
                st.execute("INSERT INTO PUBLIC_TEST.DIM_DEPT VALUES ('D02', '风控部')");
            }

            DynamicDataSourceManager dsManager = Mockito.mock(DynamicDataSourceManager.class);
            Mockito.when(dsManager.getConnection(Mockito.any(MigDatasource.class))).thenAnswer(new Answer<Connection>() {
                @Override
                public Connection answer(InvocationOnMock inv) throws Throwable {
                    return DriverManager.getConnection(url, "sa", "");
                }
            });
            DialectRegistry dialectRegistry = Mockito.mock(DialectRegistry.class);
            Mockito.when(dialectRegistry.get("H2")).thenReturn(h2);

            MetadataService metadataService = Mockito.mock(MetadataService.class);
            TableMeta tgtMeta = new TableMeta();
            tgtMeta.setTableName("TGT_EMP");
            tgtMeta.setColumns(Arrays.asList(
                    colMeta("DEPT_NAME", CanonicalType.STRING, 64, 0, 0, true),
                    colMeta("DEPT_LABEL", CanonicalType.STRING, 64, 0, 0, true),
                    colMeta("DEPT_CODE", CanonicalType.STRING, 32, 0, 0, true)));
            Mockito.when(metadataService.inspectTable(Mockito.eq(2L), Mockito.any(), Mockito.eq("TGT_EMP")))
                    .thenReturn(tgtMeta);

            DryRunExecutor dryRunExecutor = new DryRunExecutor(
                    dsManager, dialectRegistry, metadataService, new SnowflakeIdGenerator(13L));

            MigProject project = new MigProject();
            project.setId(500L);
            project.setName("P_TGT_DERIVE");
            project.setSourceDsId(1L);
            project.setTargetDsId(2L);
            project.setSourceSchema("PUBLIC_TEST");
            project.setTargetSchema("PUBLIC_TEST");
            MigDatasource srcDs = h2Datasource(1L);
            MigDatasource tgtDs = h2Datasource(2L);

            // 9a. DryRunExecutor.execute with out-of-order $tgt. + targetSql($tgt.DEPT_CODE)
            MappingJobDsl dsl = new MappingJobDsl();
            attachSingleSource(dsl, "SRC_EMP");
            MappingJobDsl.TargetTableSpec tgt = new MappingJobDsl.TargetTableSpec();
            tgt.setTargetId("t1");
            tgt.setTable("TGT_EMP");
            MappingJobDsl.FieldMappingSpec fmCode = directField("DEPT_CODE", "t0.RAW_DEPT");
            fmCode.setTransforms(Arrays.asList("TRIM", "UPPER"));
            tgt.setFieldMappings(Arrays.asList(
                    exprField("DEPT_NAME", "targetSql(\"SELECT NAME FROM PUBLIC_TEST.DIM_DEPT WHERE CODE = ?\", $tgt.DEPT_CODE)"),
                    exprField("DEPT_LABEL", "concat($tgt.DEPT_CODE, ':', coalesce($tgt.DEPT_NAME, '未知'))"),
                    fmCode
            ));
            dsl.setTargets(Collections.singletonList(tgt));

            List<Map<String, Object>> customRows = Arrays.asList(
                    Collections.<String, Object>singletonMap("t0.RAW_DEPT", " d01 "),
                    Collections.<String, Object>singletonMap("t0.RAW_DEPT", " d99 ")
            );
            DryRunExecutor.DryRunResult dr = dryRunExecutor.execute(
                    project, srcDs, tgtDs, dsl, Collections.<String, Map<String, String>>emptyMap(),
                    10, false, null, customRows);
            Assertions.assertTrue(dr.getErrors().isEmpty(), "DryRun must succeed with 0 errors: " + dr.getErrors());
            List<Map<String, Object>> preview = dr.getTargets().get("t1").getPreviewRows();
            Assertions.assertEquals(2, preview.size());
            Assertions.assertEquals("D01", preview.get(0).get("DEPT_CODE"));
            Assertions.assertEquals("研发部", preview.get(0).get("DEPT_NAME"));
            Assertions.assertEquals("D01:研发部", preview.get(0).get("DEPT_LABEL"));
            Assertions.assertEquals("D99", preview.get(1).get("DEPT_CODE"));
            Assertions.assertNull(preview.get(1).get("DEPT_NAME"));
            Assertions.assertEquals("D99:未知", preview.get(1).get("DEPT_LABEL"));

            // 9b. DryRunExecutor.evalExpressionSandbox(..., targetRows) including case-insensitive $tgt + targetSql($tgt.DEPT_CODE)
            List<Map<String, Object>> sRows = Arrays.asList(
                    Collections.<String, Object>singletonMap("t0.PREFIX", "P1"),
                    Collections.<String, Object>singletonMap("t0.PREFIX", "P2"));
            List<Map<String, Object>> tRows = Arrays.asList(
                    mapOf("DEPT_CODE", "D01", "AMT", new BigDecimal("100"), "RATE", new BigDecimal("0.15")),
                    mapOf("DEPT_CODE", "D02", "AMT", new BigDecimal("250"), "RATE", new BigDecimal("0.20")));

            List<TransformEngine.ExprEvalItem> mathItems = dryRunExecutor.evalExpressionSandbox(
                    project, srcDs, tgtDs,
                    "concat(t0.PREFIX, '/', $tgt.dept_code, '=', round($tgt.amt * $tgt.RATE, 2))",
                    "expr", sRows, null, null, tRows);
            Assertions.assertEquals(2, mathItems.size());
            Assertions.assertTrue(mathItems.get(0).isOk());
            Assertions.assertEquals("P1/D01=15.00", mathItems.get(0).getValue());
            Assertions.assertTrue(mathItems.get(1).isOk());
            Assertions.assertEquals("P2/D02=50.00", mathItems.get(1).getValue());

            List<TransformEngine.ExprEvalItem> lkpItems = dryRunExecutor.evalExpressionSandbox(
                    project, srcDs, tgtDs,
                    "targetSql(\"SELECT NAME FROM PUBLIC_TEST.DIM_DEPT WHERE CODE = ?\", $tgt.DEPT_CODE)",
                    "expr", sRows, null, null, tRows);
            Assertions.assertEquals(2, lkpItems.size());
            Assertions.assertTrue(lkpItems.get(0).isOk(), "Sandbox targetSql($tgt.DEPT_CODE) error: " + lkpItems.get(0).getError());
            Assertions.assertEquals("研发部", lkpItems.get(0).getValue());
            Assertions.assertTrue(lkpItems.get(1).isOk());
            Assertions.assertEquals("风控部", lkpItems.get(1).getValue());

            // 9c. LineageService: verify intra-target TARGET_DERIVE edges and zero bogus $tgt source alias
            ProjectService projectService = Mockito.mock(ProjectService.class);
            MappingJobService jobService = Mockito.mock(MappingJobService.class);
            MetadataService lineageMetaSvc = Mockito.mock(MetadataService.class);
            Mockito.when(projectService.getById(500L)).thenReturn(project);

            MappingJobDsl lineageDsl = new MappingJobDsl();
            attachSingleSource(lineageDsl, "SRC_ORDER");
            MappingJobDsl.TargetTableSpec lt = new MappingJobDsl.TargetTableSpec();
            lt.setTargetId("t1");
            lt.setTable("TGT_ORDER");
            lt.setFieldMappings(Arrays.asList(
                    directField("A", "t0.RAW_CODE"),
                    exprField("B", "decode($tgt.A, '1', 'YES', 'NO')"),
                    exprField("C", "concat(t0.PREFIX, '-', $tgt.B)")
            ));
            lineageDsl.setTargets(Collections.singletonList(lt));

            ObjectMapper om = new ObjectMapper();
            MigMappingJob job = new MigMappingJob();
            job.setId(900L);
            job.setProjectId(500L);
            job.setJobCode("JOB_TGT_DERIVE");
            job.setJobName("Target Derive Job");
            job.setEnabled(1);
            job.setVersion(1);
            job.setDslJson(om.writeValueAsString(lineageDsl));

            Mockito.when(jobService.listJobFingerprintRows(500L)).thenReturn(Collections.singletonList(job));
            Mockito.when(jobService.listByProject(500L)).thenReturn(Collections.singletonList(job));

            LineageService lineageService = new LineageService(projectService, jobService, lineageMetaSvc, om);
            try {
                LineageService.ProjectLineageGraph graph = lineageService.buildProjectLineage(500L, true);
                List<LineageService.LineageFieldEdge> edges = graph.getFieldEdges();

                boolean hasAToB = false;
                boolean hasBToC = false;
                boolean hasSrcPrefixToC = false;
                for (LineageService.LineageFieldEdge e : edges) {
                    Assertions.assertFalse("$tgt".equalsIgnoreCase(e.getSourceTable()),
                            "Lineage MUST NOT emit bogus $tgt source table!");
                    Assertions.assertFalse("__RULE__".equals(e.getSourceTable()),
                            "Pure $tgt derivation must emit TARGET_DERIVE instead of __RULE__");
                    if ("TARGET_DERIVE".equals(e.getReferenceKind())
                            && "TGT_ORDER".equals(e.getSourceTable()) && "A".equals(e.getSourceCol())
                            && "TGT_ORDER".equals(e.getTargetTable()) && "B".equals(e.getTargetCol())) {
                        hasAToB = true;
                    }
                    if ("TARGET_DERIVE".equals(e.getReferenceKind())
                            && "TGT_ORDER".equals(e.getSourceTable()) && "B".equals(e.getSourceCol())
                            && "TGT_ORDER".equals(e.getTargetTable()) && "C".equals(e.getTargetCol())) {
                        hasBToC = true;
                    }
                    if ("SRC_ORDER".equals(e.getSourceTable()) && "PREFIX".equals(e.getSourceCol())
                            && "TGT_ORDER".equals(e.getTargetTable()) && "C".equals(e.getTargetCol())) {
                        hasSrcPrefixToC = true;
                    }
                }
                Assertions.assertTrue(hasAToB, "Missing TARGET_DERIVE edge TGT_ORDER.A -> TGT_ORDER.B; edges=" + edges);
                Assertions.assertTrue(hasBToC, "Missing TARGET_DERIVE edge TGT_ORDER.B -> TGT_ORDER.C; edges=" + edges);
                Assertions.assertTrue(hasSrcPrefixToC, "Missing hybrid source edge SRC_ORDER.PREFIX -> TGT_ORDER.C");
                for (LineageService.LineageTableNode sn : graph.getSourceTables()) {
                    Assertions.assertFalse("$tgt".equalsIgnoreCase(sn.getTableName()),
                            "Source tables must not include $tgt!");
                }
            } finally {
                lineageService.shutdown();
            }
        }
    }

    // =========================================================================
    // 10. MILLION-ROW PERFORMANCE BENCHMARK (1,000,000 rows)
    // =========================================================================

    @Test
    @Order(13)
    void test10_MillionRowPerformanceBenchmark() {
        final int WARMUP_ROWS = 100_000;
        final int BENCH_ROWS = 1_000_000;
        final int POOL_SIZE = 16;

        TransformEngine engine = new TransformEngine(new SnowflakeIdGenerator(100L));
        GenericTypeMapper typeMapper = new GenericTypeMapper();

        Map<String, String> statusDict = new HashMap<String, String>();
        statusDict.put("C1", "NEW");
        statusDict.put("C2", "ACTIVE");
        statusDict.put("C3", "SUSPENDED");
        statusDict.put("C4", "CLOSED");
        statusDict.put("C5", "VIP_A");
        statusDict.put("C6", "VIP_B");
        statusDict.put("C7", "ARCHIVED");
        statusDict.put("C8", "PENDING");
        TransformEngine.TransformContext ctx = new TransformEngine.TransformContext(
                null, Collections.singletonMap("STATUS_DICT", statusDict), null);

        // --- Workload A: Baseline 5 DIRECT columns (no $tgt.) ---
        RowSchema baseSchema = new RowSchema(
                Arrays.asList("t0.C1", "t0.C2", "t0.C3", "t0.C4", "t0.C5"),
                Arrays.asList(CanonicalType.STRING, CanonicalType.STRING, CanonicalType.STRING,
                        CanonicalType.STRING, CanonicalType.STRING));
        MappingJobDsl baseDsl = singleTargetDsl("T_BASE", Arrays.asList(
                directField("F1", "t0.C1"),
                directField("F2", "t0.C2"),
                directField("F3", "t0.C3"),
                directField("F4", "t0.C4"),
                directField("F5", "t0.C5")));
        TransformEngine.PreparedTransformPlan basePlan = engine.preparePlan(baseSchema, baseDsl, null, false);
        Assertions.assertFalse(basePlan.needsAviatorEnv);

        RowData[] basePool = new RowData[POOL_SIZE];
        for (int i = 0; i < POOL_SIZE; i++) {
            basePool[i] = new RowData(new Object[]{"C" + ((i % 8) + 1), "V2_" + i, "V3_" + i, "V4_" + i, "V5_" + i});
        }

        // --- Workload B: Fast-path $tgt (1 cleaned col A + 4 simultaneous derived cols: TGT_COL_REF, TGT_DICT, 8-branch TGT_DECODE, multi-branch TGT_RULE_CHAIN) ---
        RowSchema fastSchema = new RowSchema(
                Collections.singletonList("t0.RAW_A"),
                Collections.singletonList(CanonicalType.STRING));
        MappingJobDsl.FieldMappingSpec fmA = directField("A", "t0.RAW_A");
        fmA.setTransforms(Arrays.asList("TRIM", "UPPER"));

        String fastDecode8 = "decode($tgt.A, "
                + "'C1', 'D1', 'C2', 'D2', 'C3', 'D3', 'C4', 'D4', "
                + "'C5', 'D5', 'C6', 'D6', 'C7', 'D7', 'C8', 'D8', 'D_OTHER')";
        String fastRuleChain = ""
                + "isBlank($tgt.A) ? 'BLANK' : ("
                + "inList($tgt.A, 'C1', 'C2', 'C3', 'C4', 'C5') ? 'CORE_IN' : ("
                + "($tgt.A != nil && string.contains(str($tgt.A), 'VIP')) ? 'VIP_CONTAINS' : ("
                + "($tgt.A != nil && toDecimal($tgt.A) >= 500) ? 'HIGH_NUM' : 'OTHER_RULE')))";

        MappingJobDsl fastDsl = singleTargetDsl("T_FAST_TGT", Arrays.asList(
                fmA,
                exprField("B_REF", "ifBlank($tgt.A, 'NONE')"),
                exprField("C_DICT", "dict('STATUS_DICT', $tgt.A, 'OTHER')"),
                exprField("D_DEC8", fastDecode8),
                exprField("E_RULE", fastRuleChain)));
        TransformEngine.PreparedTransformPlan fastPlan = engine.preparePlan(fastSchema, fastDsl, null, false);
        Assertions.assertFalse(fastPlan.needsAviatorEnv,
                "1M-row fast-path $tgt workload MUST have needsAviatorEnv == false!");
        Assertions.assertFalse(fastPlan.usesAviatorEnv());

        String[] rawInputs = new String[]{
                " c1 ", "c2", " C3 ", "c4", "c5", "c6", "c7", "c8",
                " vip_01 ", " 650 ", " 120 ", "   ", null, "C1", "C5", "999"
        };
        RowData[] fastPool = new RowData[POOL_SIZE];
        for (int i = 0; i < POOL_SIZE; i++) {
            fastPool[i] = new RowData(new Object[]{rawInputs[i]});
        }

        // Pre-verify 100% output accuracy on ALL 16 input patterns before timing
        Object[][] fastExpected = new Object[][]{
                {"C1", "C1", "NEW", "D1", "CORE_IN"},
                {"C2", "C2", "ACTIVE", "D2", "CORE_IN"},
                {"C3", "C3", "SUSPENDED", "D3", "CORE_IN"},
                {"C4", "C4", "CLOSED", "D4", "CORE_IN"},
                {"C5", "C5", "VIP_A", "D5", "CORE_IN"},
                {"C6", "C6", "VIP_B", "D6", "OTHER_RULE"},
                {"C7", "C7", "ARCHIVED", "D7", "OTHER_RULE"},
                {"C8", "C8", "PENDING", "D8", "OTHER_RULE"},
                {"VIP_01", "VIP_01", "OTHER", "D_OTHER", "VIP_CONTAINS"},
                {"650", "650", "OTHER", "D_OTHER", "HIGH_NUM"},
                {"120", "120", "OTHER", "D_OTHER", "OTHER_RULE"},
                {"", "NONE", "OTHER", "D_OTHER", "BLANK"},
                {null, "NONE", "OTHER", "D_OTHER", "BLANK"},
                {"C1", "C1", "NEW", "D1", "CORE_IN"},
                {"C5", "C5", "VIP_A", "D5", "CORE_IN"},
                {"999", "999", "OTHER", "D_OTHER", "HIGH_NUM"}
        };
        for (int i = 0; i < POOL_SIZE; i++) {
            TargetRow check = engine.transformRow(fastPool[i], fastSchema, fastDsl, null, typeMapper, ctx, fastPlan)
                    .getRowsByTarget().get("t1").get(0);
            Assertions.assertArrayEquals(fastExpected[i], check.getValues(), "Fast-path mismatch at pattern " + i);
        }

        // --- Workload C: Complex Aviator $tgt. (TargetRowView) ---
        RowSchema avSchema = new RowSchema(
                Arrays.asList("t0.CODE", "t0.AMT", "t0.RATE"),
                Arrays.asList(CanonicalType.STRING, CanonicalType.DECIMAL, CanonicalType.DECIMAL));
        MappingJobDsl.FieldMappingSpec fmAvCode = directField("CODE", "t0.CODE");
        fmAvCode.setTransforms(Collections.singletonList("TRIM"));
        MappingJobDsl avDsl = singleTargetDsl("T_AV_TGT", Arrays.asList(
                fmAvCode,
                directField("AMT", "t0.AMT"),
                directField("RATE", "t0.RATE"),
                exprField("TOTAL", "round($tgt.AMT * $tgt.RATE, 2)"),
                exprField("LABEL", "concat($tgt.CODE, '-', $tgt.TOTAL)")));
        TransformEngine.PreparedTransformPlan avPlan = engine.preparePlan(avSchema, avDsl, null, false);
        Assertions.assertTrue(avPlan.needsAviatorEnv);

        RowData[] avPool = new RowData[POOL_SIZE];
        BigDecimal[] expectedTotals = new BigDecimal[POOL_SIZE];
        String[] expectedLabels = new String[POOL_SIZE];
        for (int i = 0; i < POOL_SIZE; i++) {
            BigDecimal amt = BigDecimal.valueOf(100L + i * 10L);
            BigDecimal rate = new BigDecimal("0.125");
            avPool[i] = new RowData(new Object[]{" P" + i + " ", amt, rate});
            expectedTotals[i] = amt.multiply(rate).setScale(2, java.math.RoundingMode.HALF_UP);
            expectedLabels[i] = "P" + i + "-" + expectedTotals[i].toPlainString();
        }

        // Execute benchmarks (warm-up + timed 1,000,000 rows)
        BenchMetrics baseMetrics = runBench(engine, baseSchema, baseDsl, typeMapper, ctx, basePlan, basePool,
                WARMUP_ROWS, BENCH_ROWS, null);
        BenchMetrics fastMetrics = runBench(engine, fastSchema, fastDsl, typeMapper, ctx, fastPlan, fastPool,
                WARMUP_ROWS, BENCH_ROWS, (idx, vals) -> {
                    int p = idx & (POOL_SIZE - 1);
                    if (!Arrays.equals(fastExpected[p], vals)) {
                        Assertions.fail("Sampled accuracy failure at row=" + idx);
                    }
                });
        BenchMetrics avMetrics = runBench(engine, avSchema, avDsl, typeMapper, ctx, avPlan, avPool,
                WARMUP_ROWS, BENCH_ROWS, (idx, vals) -> {
                    int p = idx & (POOL_SIZE - 1);
                    if (!expectedLabels[p].equals(vals[4])) {
                        Assertions.fail("Aviator sampled accuracy failure at row=" + idx + ": got " + vals[4]);
                    }
                });

        System.out.printf(Locale.ROOT,
                "[BENCH-10A Baseline 5-DIRECT]     1,000,000 rows: %.1f ms | %,.0f rows/s | youngDelta=%+.2f MB | retainedDelta=%+.2f MB | needsAviatorEnv=%s%n",
                baseMetrics.elapsedMs, baseMetrics.rowsPerSec, baseMetrics.heapDeltaMb, baseMetrics.retainedDeltaMb, basePlan.needsAviatorEnv);
        System.out.printf(Locale.ROOT,
                "[BENCH-10B FastPath $tgt 5-cols]  1,000,000 rows: %.1f ms | %,.0f rows/s | youngDelta=%+.2f MB | retainedDelta=%+.2f MB | needsAviatorEnv=%s%n",
                fastMetrics.elapsedMs, fastMetrics.rowsPerSec, fastMetrics.heapDeltaMb, fastMetrics.retainedDeltaMb, fastPlan.needsAviatorEnv);
        System.out.printf(Locale.ROOT,
                "[BENCH-10C Aviator TargetRowView] 1,000,000 rows: %.1f ms | %,.0f rows/s | youngDelta=%+.2f MB | retainedDelta=%+.2f MB | needsAviatorEnv=%s%n",
                avMetrics.elapsedMs, avMetrics.rowsPerSec, avMetrics.heapDeltaMb, avMetrics.retainedDeltaMb, avPlan.needsAviatorEnv);

        Assertions.assertTrue(fastMetrics.rowsPerSec > 500_000.0,
                "Fast-path $tgt throughput unexpectedly low: " + fastMetrics.rowsPerSec + " rows/s");
        Assertions.assertTrue(fastMetrics.rowsPerSec > avMetrics.rowsPerSec * 2.0,
                "Zero-Aviator fast-path $tgt must significantly outperform Aviator TargetRowView!");
    }

    // =========================================================================
    // Helpers & White-Box Reflection Utilities
    // =========================================================================

    @FunctionalInterface
    private interface SampleVerifier {
        void verify(int rowIdx, Object[] values);
    }

    private static final class BenchMetrics {
        final double elapsedMs;
        final double rowsPerSec;
        final double heapDeltaMb;
        final double retainedDeltaMb;

        BenchMetrics(double elapsedMs, double rowsPerSec, double heapDeltaMb, double retainedDeltaMb) {
            this.elapsedMs = elapsedMs;
            this.rowsPerSec = rowsPerSec;
            this.heapDeltaMb = heapDeltaMb;
            this.retainedDeltaMb = retainedDeltaMb;
        }
    }

    private static BenchMetrics runBench(TransformEngine engine,
                                         RowSchema schema,
                                         MappingJobDsl dsl,
                                         GenericTypeMapper typeMapper,
                                         TransformEngine.TransformContext ctx,
                                         TransformEngine.PreparedTransformPlan plan,
                                         RowData[] pool,
                                         int warmupRows,
                                         int benchRows,
                                         SampleVerifier verifier) {
        final int mask = pool.length - 1;
        TransformEngine.ReusableRowEnv env = plan.newReusableEnv();
        final int[] curIdx = new int[1];
        final long[] checksum = new long[1];

        TransformEngine.TargetRowSink sink = new TransformEngine.TargetRowSink() {
            @Override
            public void accept(String targetKey, TargetRow row) {
                Object[] vals = row.getValues();
                checksum[0] += vals.length;
                if (vals[vals.length - 1] != null) {
                    checksum[0] += vals[vals.length - 1].hashCode() & 0xFF;
                }
                if (verifier != null && (curIdx[0] & 0xFFFF) == 0) {
                    verifier.verify(curIdx[0], vals);
                }
            }
        };

        for (int i = 0; i < warmupRows; i++) {
            curIdx[0] = i;
            engine.transformRowInto(pool[i & mask], schema, dsl, null, typeMapper, ctx, plan, env, sink);
        }

        Runtime rt = Runtime.getRuntime();
        System.gc();
        long heapBefore = rt.totalMemory() - rt.freeMemory();
        long t0 = System.nanoTime();
        for (int i = 0; i < benchRows; i++) {
            curIdx[0] = i;
            engine.transformRowInto(pool[i & mask], schema, dsl, null, typeMapper, ctx, plan, env, sink);
        }
        long elapsedNs = System.nanoTime() - t0;
        long heapAfter = rt.totalMemory() - rt.freeMemory();
        System.gc();
        long heapAfterGc = rt.totalMemory() - rt.freeMemory();

        Assertions.assertTrue(checksum[0] > 0L, "Bench checksum must be positive");
        double elapsedMs = elapsedNs / 1_000_000.0;
        double rps = benchRows * 1_000_000_000.0 / Math.max(1L, elapsedNs);
        double heapDeltaMb = (heapAfter - heapBefore) / (1024.0 * 1024.0);
        double retainedDeltaMb = (heapAfterGc - heapBefore) / (1024.0 * 1024.0);
        return new BenchMetrics(elapsedMs, rps, heapDeltaMb, retainedDeltaMb);
    }

    private static TransformEngine.TargetDependencyResult assertValidationFailure(
            TransformEngine engine, RowSchema schema, MappingJobDsl dsl, String expectedCode) {
        TransformEngine.TargetDependencyResult res = TransformEngine.validateDslTargetDependencies(dsl);
        Assertions.assertFalse(res.isValid(), "Expected validation failure for " + expectedCode);
        boolean matched = false;
        for (TransformEngine.TargetDependencyIssue issue : res.getIssues()) {
            if (expectedCode.equals(issue.getCode())) {
                matched = true;
                break;
            }
        }
        Assertions.assertTrue(matched, "Expected issue code " + expectedCode + ", got: " + res.getErrors());
        Assertions.assertThrows(IllegalArgumentException.class,
                () -> engine.preparePlan(schema, dsl, null, false),
                "preparePlan must reject invalid $tgt DSL (" + expectedCode + ")");
        return res;
    }

    private static MappingJobDsl singleTargetDsl(String tableName, List<MappingJobDsl.FieldMappingSpec> fields) {
        MappingJobDsl dsl = new MappingJobDsl();
        MappingJobDsl.TargetTableSpec tgt = new MappingJobDsl.TargetTableSpec();
        tgt.setTargetId("t1");
        tgt.setTable(tableName);
        tgt.setFieldMappings(fields);
        dsl.setTargets(Collections.singletonList(tgt));
        return dsl;
    }

    private static void attachSingleSource(MappingJobDsl dsl, String tableName) {
        MappingJobDsl.SourceSpec src = new MappingJobDsl.SourceSpec();
        src.setMode("SINGLE");
        MappingJobDsl.TableRef base = new MappingJobDsl.TableRef();
        base.setTable(tableName);
        base.setAlias("t0");
        src.setBaseTable(base);
        dsl.setSource(src);
    }

    private static MappingJobDsl.FieldMappingSpec directField(String targetCol, String sourceCol) {
        MappingJobDsl.FieldMappingSpec fm = new MappingJobDsl.FieldMappingSpec();
        fm.setTargetCol(targetCol);
        fm.setMode("DIRECT");
        fm.setSourceCol(sourceCol);
        return fm;
    }

    private static MappingJobDsl.FieldMappingSpec exprField(String targetCol, String expr) {
        MappingJobDsl.FieldMappingSpec fm = new MappingJobDsl.FieldMappingSpec();
        fm.setTargetCol(targetCol);
        fm.setMode("EXPR");
        fm.setExpr(expr);
        return fm;
    }

    private static ColumnMeta colMeta(String name, CanonicalType type, int len, int prec, int scale, boolean nullable) {
        ColumnMeta cm = new ColumnMeta();
        cm.setName(name);
        cm.setCanonicalType(type);
        cm.setLength(len);
        cm.setPrecision(prec);
        cm.setScale(scale);
        cm.setNullable(nullable);
        return cm;
    }

    private static MigDatasource h2Datasource(Long id) {
        MigDatasource ds = new MigDatasource();
        ds.setId(id);
        ds.setDbType("H2");
        return ds;
    }

    private static String uniqueH2Url(String prefix) {
        return "jdbc:h2:mem:" + prefix + "_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1";
    }

    private static Map<String, Object> mapOf(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            m.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return m;
    }

    // --- White-box reflection helpers for private compiled plan internals ---

    private static Object getFieldValue(Object target, String fieldName) throws Exception {
        Field f = target.getClass().getDeclaredField(fieldName);
        f.setAccessible(true);
        return f.get(target);
    }

    private static String getFieldExprKindName(TransformEngine.PreparedTransformPlan plan,
                                               int targetIdx, int fieldIdx) throws Exception {
        Object tPlan = Array.get(plan.targets, targetIdx);
        Object fields = getFieldValue(tPlan, "fields");
        Object fp = Array.get(fields, fieldIdx);
        Object ce = getFieldValue(fp, "expr");
        Object kind = getFieldValue(ce, "kind");
        return ((Enum<?>) kind).name();
    }

    private static boolean getDecodeUseHash(TransformEngine.PreparedTransformPlan plan,
                                            int targetIdx, int fieldIdx) throws Exception {
        Object tPlan = Array.get(plan.targets, targetIdx);
        Object fields = getFieldValue(tPlan, "fields");
        Object fp = Array.get(fields, fieldIdx);
        Object ce = getFieldValue(fp, "expr");
        Object dec = getFieldValue(ce, "tgtDecode");
        return ((Boolean) getFieldValue(dec, "useHash")).booleanValue();
    }

    private static int[] getTargetEvalOrder(TransformEngine.PreparedTransformPlan plan, int targetIdx) throws Exception {
        Object tPlan = Array.get(plan.targets, targetIdx);
        return (int[]) getFieldValue(tPlan, "evalOrder");
    }

    private static boolean getTargetUsesTargetRowInAviator(TransformEngine.PreparedTransformPlan plan,
                                                           int targetIdx) throws Exception {
        Object tPlan = Array.get(plan.targets, targetIdx);
        return ((Boolean) getFieldValue(tPlan, "usesTargetRowInAviator")).booleanValue();
    }
}
