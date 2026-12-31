package com.company.migrator;

import com.company.migrator.common.SnowflakeIdGenerator;
import com.company.migrator.dto.dsl.MappingJobDsl;
import com.company.migrator.engine.TransformEngine;
import com.company.migrator.spi.impl.dm.Dm8Dialect;
import com.company.migrator.spi.impl.generic.GenericTypeMapper;
import com.company.migrator.spi.impl.oracle.OracleDialect;
import com.company.migrator.spi.model.CanonicalType;
import com.company.migrator.spi.model.ColumnMeta;
import com.company.migrator.spi.model.ConvertOptions;
import com.company.migrator.spi.model.RowData;
import com.company.migrator.spi.model.RowSchema;
import com.company.migrator.spi.model.TargetRow;
import java.math.BigDecimal;
import java.sql.Date;
import java.sql.Time;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

public class TypeMapperAndTransformTest {

    private static ColumnMeta col(String name, CanonicalType type, String nativeType, int length) {
        ColumnMeta c = new ColumnMeta();
        c.setName(name);
        c.setCanonicalType(type);
        c.setNativeType(nativeType);
        c.setLength(length);
        return c;
    }

    private static ColumnMeta nullableCol(String name, CanonicalType type, String nativeType, int length) {
        ColumnMeta c = col(name, type, nativeType, length);
        c.setNullable(true);
        return c;
    }

    @Test
    void testTolerantDateAndTimeParsing() {
        GenericTypeMapper mapper = new GenericTypeMapper();
        ConvertOptions opt = new ConvertOptions();

        ColumnMeta dateCol = col("ACT_DATE", CanonicalType.DATE, "DATE", 0);
        Assertions.assertEquals(Date.valueOf("2026-12-16"), mapper.convertForTarget("2026-12-16", dateCol, opt));
        Assertions.assertEquals(Date.valueOf("2026-12-16"), mapper.convertForTarget("20261216", dateCol, opt));
        Assertions.assertEquals(Date.valueOf("2026-12-16"), mapper.convertForTarget("2026/12/16", dateCol, opt));
        Assertions.assertEquals(Date.valueOf("2026-12-16"), mapper.convertForTarget("2026.12.16", dateCol, opt));
        Assertions.assertEquals(Date.valueOf("2026-01-05"), mapper.convertForTarget("2026-1-5", dateCol, opt));
        Assertions.assertEquals(Date.valueOf("2026-12-16"), mapper.convertForTarget("20261216183045", dateCol, opt));
        Assertions.assertEquals(Date.valueOf("2026-12-16"), mapper.convertForTarget("2026-12-16T18:30:45+08:00", dateCol, opt));
        Assertions.assertEquals(Date.valueOf("2026-12-16"), mapper.convertForTarget("2026-12-16T18:30:45.123Z", dateCol, opt));
        Assertions.assertNull(mapper.convertForTarget("", dateCol, opt));
        Assertions.assertNull(mapper.convertForTarget("   ", dateCol, opt));
        IllegalArgumentException badDateEx = Assertions.assertThrows(IllegalArgumentException.class,
                () -> mapper.convertForTarget("not-a-date", dateCol, opt));
        Assertions.assertTrue(badDateEx.getMessage().contains("ACT_DATE"));
        Assertions.assertTrue(badDateEx.getMessage().contains("not-a-date"));

        ColumnMeta tsCol = col("CREATE_TIME", CanonicalType.TIMESTAMP, "TIMESTAMP", 0);
        Assertions.assertEquals(
                Timestamp.valueOf(LocalDateTime.of(2026, 12, 16, 18, 30, 45)),
                mapper.convertForTarget("20261216183045", tsCol, opt));
        Assertions.assertEquals(
                Timestamp.valueOf(LocalDateTime.of(2026, 12, 16, 18, 30, 45, 123_000_000)),
                mapper.convertForTarget("20261216183045123", tsCol, opt));
        Assertions.assertEquals(
                Timestamp.valueOf(LocalDateTime.of(2026, 12, 16, 18, 30, 45)),
                mapper.convertForTarget("2026/12/16 18:30:45", tsCol, opt));
        Assertions.assertEquals(
                Timestamp.valueOf(LocalDateTime.of(2026, 1, 5, 9, 5, 0)),
                mapper.convertForTarget("2026-1-5 9:5", tsCol, opt));
        Assertions.assertEquals(
                Timestamp.valueOf(LocalDateTime.of(2026, 12, 16, 0, 0, 0)),
                mapper.convertForTarget("20261216", tsCol, opt));
        Assertions.assertNull(mapper.convertForTarget("", tsCol, opt));
        Assertions.assertThrows(IllegalArgumentException.class,
                () -> mapper.convertForTarget("bad-ts", tsCol, opt));

        ColumnMeta timeCol = col("ACT_TIME", CanonicalType.TIME, "TIME", 0);
        Assertions.assertEquals(Time.valueOf(LocalTime.of(18, 30, 45)), mapper.convertForTarget("183045", timeCol, opt));
        Assertions.assertEquals(Time.valueOf(LocalTime.of(9, 5, 0)), mapper.convertForTarget("9:5", timeCol, opt));
        Assertions.assertEquals(Time.valueOf(LocalTime.of(18, 30, 45)), mapper.convertForTarget("2026-12-16 18:30:45", timeCol, opt));
        Assertions.assertNull(mapper.convertForTarget("  ", timeCol, opt));
        Assertions.assertThrows(IllegalArgumentException.class,
                () -> mapper.convertForTarget("99:99:99", timeCol, opt));
    }

    @Test
    void testNumbersBooleansAndOverflowChecks() {
        GenericTypeMapper mapper = new GenericTypeMapper();
        ConvertOptions opt = new ConvertOptions();

        ColumnMeta tinyCol = col("TINY_C", CanonicalType.TINYINT, "TINYINT", 0);
        Assertions.assertEquals(127, mapper.convertForTarget("127", tinyCol, opt));
        Assertions.assertNull(mapper.convertForTarget("", tinyCol, opt));
        Assertions.assertThrows(IllegalArgumentException.class, () -> mapper.convertForTarget(128, tinyCol, opt));

        ColumnMeta smallCol = col("SMALL_C", CanonicalType.SMALLINT, "SMALLINT", 0);
        Assertions.assertEquals(32767, mapper.convertForTarget("32,767", smallCol, opt));
        Assertions.assertThrows(IllegalArgumentException.class, () -> mapper.convertForTarget(40000, smallCol, opt));

        ColumnMeta intCol = col("CNT", CanonicalType.INT, "INT", 0);
        Assertions.assertNull(mapper.convertForTarget("  ", intCol, opt));
        Assertions.assertEquals(1234, mapper.convertForTarget("1,234", intCol, opt));
        Assertions.assertEquals(100, mapper.convertForTarget("100.00", intCol, opt));
        Assertions.assertEquals(100, mapper.convertForTarget(new BigDecimal("100.00"), intCol, opt));
        Assertions.assertThrows(IllegalArgumentException.class,
                () -> mapper.convertForTarget(3000000000L, intCol, opt));
        Assertions.assertThrows(IllegalArgumentException.class,
                () -> mapper.convertForTarget(new BigDecimal("100.5"), intCol, opt));

        ColumnMeta bigCol = col("BIG_C", CanonicalType.BIGINT, "BIGINT", 0);
        Assertions.assertEquals(1234567L, mapper.convertForTarget("1,234,567.00", bigCol, opt));
        Assertions.assertNull(mapper.convertForTarget("", bigCol, opt));

        ColumnMeta decCol = col("AMT", CanonicalType.DECIMAL, "DECIMAL", 0);
        Assertions.assertNull(mapper.convertForTarget("   ", decCol, opt));
        Assertions.assertEquals(new BigDecimal("12345.67"), mapper.convertForTarget("12,345.67", decCol, opt));
        Assertions.assertThrows(IllegalArgumentException.class,
                () -> mapper.convertForTarget(Double.NaN, decCol, opt));

        ColumnMeta dblCol = col("RATE", CanonicalType.DOUBLE, "DOUBLE", 0);
        Assertions.assertNull(mapper.convertForTarget("", dblCol, opt));
        Assertions.assertEquals(1234.5d, mapper.convertForTarget("1,234.5", dblCol, opt));

        ColumnMeta boolCol = col("IS_VALID", CanonicalType.BOOLEAN, "BOOLEAN", 0);
        Assertions.assertEquals(Boolean.TRUE, mapper.convertForTarget("是", boolCol, opt));
        Assertions.assertEquals(Boolean.TRUE, mapper.convertForTarget("T", boolCol, opt));
        Assertions.assertEquals(Boolean.TRUE, mapper.convertForTarget("ON", boolCol, opt));
        Assertions.assertEquals(Boolean.TRUE, mapper.convertForTarget("YES", boolCol, opt));
        Assertions.assertEquals(Boolean.FALSE, mapper.convertForTarget("否", boolCol, opt));
        Assertions.assertEquals(Boolean.FALSE, mapper.convertForTarget("F", boolCol, opt));
        Assertions.assertEquals(Boolean.FALSE, mapper.convertForTarget("OFF", boolCol, opt));
        Assertions.assertEquals(Boolean.FALSE, mapper.convertForTarget("0", boolCol, opt));
        Assertions.assertNull(mapper.convertForTarget("", boolCol, opt));
        IllegalArgumentException boolEx = Assertions.assertThrows(IllegalArgumentException.class,
                () -> mapper.convertForTarget("未知", boolCol, opt));
        Assertions.assertTrue(boolEx.getMessage().contains("未知"));

        ColumnMeta strCol = col("AMT_STR", CanonicalType.STRING, "VARCHAR", 32);
        Assertions.assertEquals("123456789", mapper.convertForTarget(1.23456789E8, strCol, opt));
        Assertions.assertEquals("2026-12-16", mapper.convertForTarget(LocalDate.of(2026, 12, 16), strCol, opt));
    }

    @Test
    void testOracleAndDm8ByteLengthAndPreviewMessage() {
        OracleDialect oracle = new OracleDialect();
        Dm8Dialect dm8 = new Dm8Dialect();
        ConvertOptions errOpt = new ConvertOptions();
        errOpt.setOnExceedLen("ERROR");
        ConvertOptions truncOpt = new ConvertOptions();
        truncOpt.setOnExceedLen("TRUNCATE");

        ColumnMeta dmVarchar10 = col("ACT_DATE", CanonicalType.STRING, "VARCHAR2", 10);
        IllegalArgumentException ex = Assertions.assertThrows(IllegalArgumentException.class,
                () -> dm8.typeMapper().convertForTarget(LocalDateTime.of(2026, 12, 16, 0, 0, 0), dmVarchar10, errOpt));
        Assertions.assertTrue(ex.getMessage().contains("exceeds column ACT_DATE(10 BYTE)"));
        Assertions.assertTrue(ex.getMessage().contains("2026-12-16 00:00:00"));
        Assertions.assertEquals("2026-12-16",
                dm8.typeMapper().convertForTarget(LocalDateTime.of(2026, 12, 16, 0, 0, 0), dmVarchar10, truncOpt));

        // Long string preview truncation and control char escaping
        String longVal = "line1\r\nline2_01234567890123456789012345678901234567890123456789";
        IllegalArgumentException longEx = Assertions.assertThrows(IllegalArgumentException.class,
                () -> dm8.typeMapper().convertForTarget(longVal, dmVarchar10, errOpt));
        Assertions.assertTrue(longEx.getMessage().contains("\\r\\n"));
        Assertions.assertTrue(longEx.getMessage().contains("...\""));

        // Oracle BYTE semantics: 3 bytes per Chinese char -> "你好世界" = 12 bytes > 6 BYTE
        ColumnMeta oraByte = col("NAME", CanonicalType.STRING, "VARCHAR2", 6);
        oraByte.setCharUsed("B");
        oraByte.setCharLength(6);
        Assertions.assertThrows(IllegalArgumentException.class,
                () -> oracle.typeMapper().convertForTarget("你好世界", oraByte, errOpt));
        Assertions.assertEquals("你好", oracle.typeMapper().convertForTarget("你好世界", oraByte, truncOpt));

        // Oracle CHAR semantics: 6 CHAR -> "你好世界测试" = 6 chars fits, 7 chars fails / truncates to 6 chars
        ColumnMeta oraChar = col("NAME_C", CanonicalType.STRING, "VARCHAR2", 18);
        oraChar.setCharUsed("C");
        oraChar.setCharLength(6);
        Assertions.assertEquals("你好世界测试", oracle.typeMapper().convertForTarget("你好世界测试", oraChar, errOpt));
        Assertions.assertThrows(IllegalArgumentException.class,
                () -> oracle.typeMapper().convertForTarget("你好世界测试多", oraChar, errOpt));
        Assertions.assertEquals("你好世界测试", oracle.typeMapper().convertForTarget("你好世界测试多", oraChar, truncOpt));

        // Oracle NVARCHAR2 always uses CHAR semantics
        ColumnMeta oraNvarchar = col("N_NAME", CanonicalType.STRING, "NVARCHAR2", 6);
        oraNvarchar.setCharLength(6);
        Assertions.assertEquals("你好世界测试", oracle.typeMapper().convertForTarget("你好世界测试", oraNvarchar, errOpt));
    }

    @Test
    void testTransformEngineNullToDefaultFormatDateAndAllNewTransforms() {
        TransformEngine engine = new TransformEngine(new SnowflakeIdGenerator(1));
        Dm8Dialect dm8 = new Dm8Dialect();

        RowSchema schema = new RowSchema(
                Arrays.asList(
                        "ACT_DATE", "REMARK", "AMOUNT", "IS_OK", "CREATE_DT", "PURE_DATE", "PURE_TIME",
                        "STATUS_CHAR", "RAW_NUM", "ZERO_STR", "TXT_NL", "NULL_SPACE", "NULL_ZERO",
                        "STR_DATE", "EXPLICIT_DEF", "BLOB_COL"),
                Arrays.asList(
                        CanonicalType.TIMESTAMP, CanonicalType.STRING, CanonicalType.STRING,
                        CanonicalType.BOOLEAN, CanonicalType.TIMESTAMP, CanonicalType.DATE, CanonicalType.TIME,
                        CanonicalType.STRING, CanonicalType.STRING, CanonicalType.STRING, CanonicalType.STRING,
                        CanonicalType.STRING, CanonicalType.STRING, CanonicalType.STRING, CanonicalType.STRING,
                        CanonicalType.BLOB));
        RowData row = new RowData(new Object[]{
                LocalDateTime.of(2026, 12, 16, 18, 42, 23),
                "   ",
                "",
                null,
                null,
                null,
                null,
                "A   ",
                "100.00",
                "0.00",
                "hello\r\nworld\n!",
                "",
                "   ",
                "20261216",
                null,
                null
        });
        row.setSourcePk("1");

        MappingJobDsl dsl = new MappingJobDsl();
        MappingJobDsl.TargetTableSpec tgt = new MappingJobDsl.TargetTableSpec();
        tgt.setTargetId("t1");
        tgt.setTable("ACK_FLOW");

        MappingJobDsl.FieldMappingSpec fmDate = new MappingJobDsl.FieldMappingSpec();
        fmDate.setTargetCol("ACT_DATE");
        fmDate.setMode("DIRECT");
        fmDate.setSourceCol("ACT_DATE");
        fmDate.setTransforms(Arrays.asList("FORMAT_DATE(yyyy-MM-dd)", "NULL_TO_DEFAULT"));

        // Put NULL_TO_DEFAULT before TRIM deliberately to verify order-independence
        MappingJobDsl.FieldMappingSpec fmRemark = new MappingJobDsl.FieldMappingSpec();
        fmRemark.setTargetCol("REMARK");
        fmRemark.setMode("DIRECT");
        fmRemark.setSourceCol("REMARK");
        fmRemark.setTransforms(Arrays.asList("NULL_TO_DEFAULT", "TRIM"));

        MappingJobDsl.FieldMappingSpec fmAmount = new MappingJobDsl.FieldMappingSpec();
        fmAmount.setTargetCol("AMOUNT");
        fmAmount.setMode("DIRECT");
        fmAmount.setSourceCol("AMOUNT");
        fmAmount.setTransforms(Collections.singletonList("NULL_TO_DEFAULT"));

        MappingJobDsl.FieldMappingSpec fmBool = new MappingJobDsl.FieldMappingSpec();
        fmBool.setTargetCol("IS_OK");
        fmBool.setMode("DIRECT");
        fmBool.setSourceCol("IS_OK");
        fmBool.setTransforms(Collections.singletonList("NULL_TO_DEFAULT"));

        MappingJobDsl.FieldMappingSpec fmCreateDt = new MappingJobDsl.FieldMappingSpec();
        fmCreateDt.setTargetCol("CREATE_DT");
        fmCreateDt.setMode("DIRECT");
        fmCreateDt.setSourceCol("CREATE_DT");
        fmCreateDt.setTransforms(Collections.singletonList("NULL_TO_DEFAULT"));

        MappingJobDsl.FieldMappingSpec fmPureDate = new MappingJobDsl.FieldMappingSpec();
        fmPureDate.setTargetCol("PURE_DATE");
        fmPureDate.setMode("DIRECT");
        fmPureDate.setSourceCol("PURE_DATE");
        fmPureDate.setTransforms(Collections.singletonList("NULL_TO_DEFAULT"));

        MappingJobDsl.FieldMappingSpec fmPureTime = new MappingJobDsl.FieldMappingSpec();
        fmPureTime.setTargetCol("PURE_TIME");
        fmPureTime.setMode("DIRECT");
        fmPureTime.setSourceCol("PURE_TIME");
        fmPureTime.setTransforms(Collections.singletonList("NULL_TO_DEFAULT"));

        MappingJobDsl.FieldMappingSpec fmDict = new MappingJobDsl.FieldMappingSpec();
        fmDict.setTargetCol("STATUS_NAME");
        fmDict.setMode("DICT");
        fmDict.setSourceCol("STATUS_CHAR");
        fmDict.setDictCode("FLOW_STATUS");

        MappingJobDsl.FieldMappingSpec fmStripZero = new MappingJobDsl.FieldMappingSpec();
        fmStripZero.setTargetCol("RAW_NUM_STR");
        fmStripZero.setMode("DIRECT");
        fmStripZero.setSourceCol("RAW_NUM");
        fmStripZero.setTransforms(Collections.singletonList("STRIP_TRAILING_ZERO"));

        MappingJobDsl.FieldMappingSpec fmZeroToNull = new MappingJobDsl.FieldMappingSpec();
        fmZeroToNull.setTargetCol("ZERO_OUT");
        fmZeroToNull.setMode("DIRECT");
        fmZeroToNull.setSourceCol("ZERO_STR");
        fmZeroToNull.setTransforms(Collections.singletonList("ZERO_TO_NULL"));

        MappingJobDsl.FieldMappingSpec fmNl = new MappingJobDsl.FieldMappingSpec();
        fmNl.setTargetCol("TXT_CLEAN");
        fmNl.setMode("DIRECT");
        fmNl.setSourceCol("TXT_NL");
        fmNl.setTransforms(Collections.singletonList("REMOVE_NEWLINE"));

        MappingJobDsl.FieldMappingSpec fmNullSpace = new MappingJobDsl.FieldMappingSpec();
        fmNullSpace.setTargetCol("SPACE_COL");
        fmNullSpace.setMode("DIRECT");
        fmNullSpace.setSourceCol("NULL_SPACE");
        fmNullSpace.setTransforms(Collections.singletonList("NULL_TO_SPACE"));

        MappingJobDsl.FieldMappingSpec fmNullZero = new MappingJobDsl.FieldMappingSpec();
        fmNullZero.setTargetCol("ZERO_COL");
        fmNullZero.setMode("DIRECT");
        fmNullZero.setSourceCol("NULL_ZERO");
        fmNullZero.setTransforms(Collections.singletonList("NULL_TO_ZERO"));

        MappingJobDsl.FieldMappingSpec fmStrDateFmt = new MappingJobDsl.FieldMappingSpec();
        fmStrDateFmt.setTargetCol("STR_DATE_OUT");
        fmStrDateFmt.setMode("DIRECT");
        fmStrDateFmt.setSourceCol("STR_DATE");
        fmStrDateFmt.setTransforms(Collections.singletonList("FORMAT_DATE(yyyy-MM-dd)"));

        // Explicit defaultVal takes priority over NULL_TO_DEFAULT
        MappingJobDsl.FieldMappingSpec fmExplicitDef = new MappingJobDsl.FieldMappingSpec();
        fmExplicitDef.setTargetCol("EXPLICIT_OUT");
        fmExplicitDef.setMode("DIRECT");
        fmExplicitDef.setSourceCol("EXPLICIT_DEF");
        fmExplicitDef.setDefaultVal("CUSTOM");
        fmExplicitDef.setTransforms(Collections.singletonList("NULL_TO_DEFAULT"));

        MappingJobDsl.FieldMappingSpec fmBlob = new MappingJobDsl.FieldMappingSpec();
        fmBlob.setTargetCol("BLOB_OUT");
        fmBlob.setMode("DIRECT");
        fmBlob.setSourceCol("BLOB_COL");
        fmBlob.setTransforms(Collections.singletonList("NULL_TO_DEFAULT"));

        MappingJobDsl.FieldMappingSpec fmExpr = new MappingJobDsl.FieldMappingSpec();
        fmExpr.setTargetCol("EXPR_DATE");
        fmExpr.setMode("EXPR");
        fmExpr.setExpr("formatDate(parseDate('2026年12月16日', 'yyyy年MM月dd日'), 'yyyy/MM/dd')");

        MappingJobDsl.FieldMappingSpec fmDictExpr = new MappingJobDsl.FieldMappingSpec();
        fmDictExpr.setTargetCol("EXPR_DICT");
        fmDictExpr.setMode("EXPR");
        fmDictExpr.setExpr("dict('FLOW_STATUS', STATUS_CHAR)");

        tgt.setFieldMappings(Arrays.asList(
                fmDate, fmRemark, fmAmount, fmBool, fmCreateDt, fmPureDate, fmPureTime,
                fmDict, fmStripZero, fmZeroToNull, fmNl, fmNullSpace, fmNullZero,
                fmStrDateFmt, fmExplicitDef, fmBlob, fmExpr, fmDictExpr));
        dsl.setTargets(Collections.singletonList(tgt));

        List<ColumnMeta> targetCols = Arrays.asList(
                col("ACT_DATE", CanonicalType.STRING, "VARCHAR2", 10),
                col("REMARK", CanonicalType.STRING, "VARCHAR2", 20),
                col("AMOUNT", CanonicalType.DECIMAL, "NUMBER", 0),
                col("IS_OK", CanonicalType.BOOLEAN, "BIT", 0),
                col("CREATE_DT", CanonicalType.TIMESTAMP, "TIMESTAMP", 0),
                col("PURE_DATE", CanonicalType.DATE, "DATE", 0),
                col("PURE_TIME", CanonicalType.TIME, "TIME", 0),
                col("STATUS_NAME", CanonicalType.STRING, "VARCHAR2", 20),
                col("RAW_NUM_STR", CanonicalType.STRING, "VARCHAR2", 10),
                nullableCol("ZERO_OUT", CanonicalType.DECIMAL, "NUMBER", 0),
                col("TXT_CLEAN", CanonicalType.STRING, "VARCHAR2", 20),
                col("SPACE_COL", CanonicalType.STRING, "VARCHAR2", 10),
                col("ZERO_COL", CanonicalType.INT, "INT", 0),
                col("STR_DATE_OUT", CanonicalType.STRING, "VARCHAR2", 10),
                col("EXPLICIT_OUT", CanonicalType.STRING, "VARCHAR2", 20),
                col("BLOB_OUT", CanonicalType.BLOB, "BLOB", 0),
                col("EXPR_DATE", CanonicalType.STRING, "VARCHAR2", 10),
                col("EXPR_DICT", CanonicalType.STRING, "VARCHAR2", 20));
        Map<String, List<ColumnMeta>> colMap = Collections.singletonMap("t1", targetCols);

        Map<String, Map<String, String>> dicts = new HashMap<String, Map<String, String>>();
        dicts.put("FLOW_STATUS", Collections.singletonMap("A", "已审核"));
        TransformEngine.TransformContext ctx = new TransformEngine.TransformContext(null, dicts, null);

        TransformEngine.TransformResult res = engine.transformRow(row, schema, dsl, colMap, dm8.typeMapper(), ctx);
        TargetRow out = res.getRowsByTarget().get("t1").get(0);
        Object[] vals = out.getValues();

        Assertions.assertEquals("2026-12-16", vals[0]);
        Assertions.assertEquals(" ", vals[1]);
        Assertions.assertEquals(BigDecimal.ZERO, vals[2]);
        Assertions.assertEquals(Boolean.FALSE, vals[3]);
        Assertions.assertEquals(Timestamp.valueOf(LocalDateTime.of(1970, 1, 1, 0, 0, 0)), vals[4]);
        Assertions.assertEquals(Date.valueOf(LocalDate.of(1970, 1, 1)), vals[5]);
        Assertions.assertEquals(Time.valueOf(LocalTime.of(0, 0, 0)), vals[6]);
        Assertions.assertEquals("已审核", vals[7]);
        Assertions.assertEquals("100", vals[8]);
        Assertions.assertNull(vals[9]);
        Assertions.assertEquals("helloworld!", vals[10]);
        Assertions.assertEquals(" ", vals[11]);
        Assertions.assertEquals(0, vals[12]);
        Assertions.assertEquals("2026-12-16", vals[13]);
        Assertions.assertEquals("CUSTOM", vals[14]);
        Assertions.assertArrayEquals(new byte[0], (byte[]) vals[15]);
        Assertions.assertEquals("2026/12/16", vals[16]);
        Assertions.assertEquals("已审核", vals[17]);
    }

    @Test
    void testExtendedAviatorFunctions() {
        TransformEngine engine = new TransformEngine(new SnowflakeIdGenerator(1));
        Map<String, Object> row = new HashMap<String, Object>();
        row.put("STATUS", 1);
        row.put("BLANK_STR", "   ");
        row.put("EMPTY_STR", "");
        row.put("NULL_VAL", null);
        row.put("PHONE", "13812345678");
        row.put("TAGS", "alpha|beta|gamma");
        row.put("AMT", "1,234.567");
        row.put("FEN", 12345);
        row.put("DT", "2026-06-15 10:20:30");
        row.put("DT2", "2026-06-10 10:20:30");
        row.put("EXT_JSON", "{\"user\":{\"name\":\"张三\",\"age\":28},\"items\":[{\"code\":\"A01\"},{\"code\":\"B02\"}]}");

        List<Map<String, Object>> rows = Collections.singletonList(row);

        // Branch & null safety
        Assertions.assertEquals("启用", evalOne(engine, "decode(STATUS, '1', '启用', '0', '停用', '未知')", rows));
        Assertions.assertEquals("未知", evalOne(engine, "decode(NULL_VAL, '1', '启用', '未知')", rows));
        Assertions.assertEquals("YES", evalOne(engine, "ifElse(STATUS == 1, 'YES', 'NO')", rows));
        Assertions.assertEquals("", evalOne(engine, "ifNull(EMPTY_STR, 'fallback')", rows));
        Assertions.assertEquals("fallback", evalOne(engine, "ifNull(NULL_VAL, 'fallback')", rows));
        Assertions.assertEquals("fallback", evalOne(engine, "ifBlank(BLANK_STR, 'fallback')", rows));
        Assertions.assertEquals("true", evalOne(engine, "isBlank(BLANK_STR)", rows));
        Assertions.assertEquals("false", evalOne(engine, "isNotBlank(NULL_VAL)", rows));
        Assertions.assertEquals("true", evalOne(engine, "isNotBlank(PHONE)", rows));

        // String, masking, hashing
        Assertions.assertEquals("138", evalOne(engine, "left(PHONE, 3)", rows));
        Assertions.assertEquals("5678", evalOne(engine, "right(PHONE, 4)", rows));
        Assertions.assertEquals("1234", evalOne(engine, "substr(PHONE, 3, 4)", rows));
        Assertions.assertEquals("5678", evalOne(engine, "substr(PHONE, -4)", rows));
        Assertions.assertNull(evalOne(engine, "substr(NULL_VAL, 0, 3)", rows));
        Assertions.assertEquals("00001", evalOne(engine, "lpad(STATUS, 5, '0')", rows));
        Assertions.assertEquals("1----", evalOne(engine, "rpad(STATUS, 5, '-')", rows));
        Assertions.assertEquals("alpha,beta,gamma", evalOne(engine, "replace(TAGS, '|', ',')", rows));
        Assertions.assertEquals("beta", evalOne(engine, "splitGet(TAGS, '|', 1)", rows));
        Assertions.assertEquals("gamma", evalOne(engine, "splitGet(TAGS, '|', -1)", rows));
        Assertions.assertEquals("DEF", evalOne(engine, "splitGet(TAGS, '|', 9, 'DEF')", rows));
        Assertions.assertEquals("11", evalOne(engine, "length(PHONE)", rows));
        Assertions.assertEquals("0", evalOne(engine, "length(NULL_VAL)", rows));
        Assertions.assertEquals("138****5678", evalOne(engine, "mask(PHONE, 3, 4)", rows));
        Assertions.assertEquals("138####5678", evalOne(engine, "mask(PHONE, 3, 4, '#')", rows));
        Assertions.assertEquals("900150983cd24fb0d6963f7d28e17f72", evalOne(engine, "md5('abc')", rows));
        Assertions.assertEquals(64, evalOne(engine, "sha256('abc')", rows).length());

        // Numbers & currency
        Assertions.assertEquals("1234.57", evalOne(engine, "round(AMT, 2)", rows));
        Assertions.assertEquals("1235", evalOne(engine, "toInt(AMT)", rows));
        Assertions.assertEquals("99", evalOne(engine, "toInt(BLANK_STR, 99)", rows));
        Assertions.assertEquals("1234.567", evalOne(engine, "toDecimal(AMT)", rows));
        Assertions.assertEquals("123457", evalOne(engine, "yuanToFen(AMT)", rows));
        Assertions.assertEquals("123.45", evalOne(engine, "fenToYuan(FEN)", rows));
        Assertions.assertNull(evalOne(engine, "yuanToFen(NULL_VAL)", rows));

        // Dates & timestamps
        Assertions.assertNotNull(evalOne(engine, "today()", rows));
        Assertions.assertNotNull(evalOne(engine, "timestamp()", rows));
        Assertions.assertEquals("2026-06-20", evalOne(engine, "formatDate(dateAdd(DT, 5, 'DAY'), 'yyyy-MM-dd')", rows));
        Assertions.assertEquals("2026-05-15", evalOne(engine, "formatDate(dateAdd(DT, -1, 'MONTH'), 'yyyy-MM-dd')", rows));
        Assertions.assertEquals("5", evalOne(engine, "dateDiff(DT, DT2, 'DAY')", rows));
        Assertions.assertEquals("2026", evalOne(engine, "year(DT)", rows));
        Assertions.assertEquals("6", evalOne(engine, "month(DT)", rows));
        Assertions.assertEquals("15", evalOne(engine, "day(DT)", rows));
        Assertions.assertEquals("2026-06-15 10:20:30",
                evalOne(engine, "formatDate(fromTimestamp(timestamp(DT)), 'yyyy-MM-dd HH:mm:ss')", rows));

        // JSON extraction
        Assertions.assertEquals("张三", evalOne(engine, "jsonGet(EXT_JSON, 'user.name')", rows));
        Assertions.assertEquals("28", evalOne(engine, "jsonGet(EXT_JSON, '$.user.age')", rows));
        Assertions.assertEquals("B02", evalOne(engine, "jsonGet(EXT_JSON, 'items[1].code')", rows));
        Assertions.assertEquals("NONE", evalOne(engine, "jsonGet(EXT_JSON, 'items[9].code', 'NONE')", rows));
        Assertions.assertNull(evalOne(engine, "jsonGet(NULL_VAL, 'user.name')", rows));
    }

    @Test
    void testOpenGaussByteLengthSemanticsTruncateAndError() {
        com.company.migrator.spi.impl.opengauss.OpenGaussDialect dialect =
                new com.company.migrator.spi.impl.opengauss.OpenGaussDialect();
        String longChinese = "超长异常驾驶员姓名_故意超目标列24字符上限用于脏数据演练_108";

        // 1. openGauss A-compatible database (charUsed = 'B'): varchar(24) enforces 24 UTF-8 bytes (= 8 Chinese chars)
        ColumnMeta byteCol = new ColumnMeta();
        byteCol.setName("driver_name");
        byteCol.setNativeType("varchar");
        byteCol.setCanonicalType(CanonicalType.STRING);
        byteCol.setLength(24);
        byteCol.setCharLength(24);
        byteCol.setCharUsed("B");

        ConvertOptions truncOpt = new ConvertOptions();
        truncOpt.setOnExceedLen("TRUNCATE");
        Object truncated = dialect.typeMapper().convertForTarget(longChinese, byteCol, truncOpt);
        Assertions.assertEquals("超长异常驾驶员姓", truncated);
        Assertions.assertTrue(
                String.valueOf(truncated).getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= 24);

        ConvertOptions errOpt = new ConvertOptions();
        errOpt.setOnExceedLen("ERROR");
        com.company.migrator.spi.impl.generic.GenericTypeMapper.DataConvertException ex =
                Assertions.assertThrows(
                        com.company.migrator.spi.impl.generic.GenericTypeMapper.DataConvertException.class,
                        () -> dialect.typeMapper().convertForTarget("超长异常驾驶员姓名", byteCol, errOpt));
        Assertions.assertTrue(ex.getMessage().contains("24 BYTE"), "Unexpected error: " + ex.getMessage());

        // 2. openGauss PG-compatible / CHAR semantic column (charUsed = 'C'): varchar(24) enforces 24 characters
        ColumnMeta charCol = new ColumnMeta();
        charCol.setName("driver_name");
        charCol.setNativeType("varchar");
        charCol.setCanonicalType(CanonicalType.STRING);
        charCol.setLength(24);
        charCol.setCharLength(24);
        charCol.setCharUsed("C");

        Object charTruncated = dialect.typeMapper().convertForTarget(longChinese, charCol, truncOpt);
        Assertions.assertEquals(24, String.valueOf(charTruncated).length());
    }

    private static String evalOne(TransformEngine engine, String expr, List<Map<String, Object>> rows) {
        List<TransformEngine.ExprEvalItem> res = engine.evalExpressionSandbox(expr, "expr", rows, null);
        Assertions.assertEquals(1, res.size(), "Expected 1 eval item for: " + expr);
        Assertions.assertTrue(res.get(0).isOk(), "Eval failed for " + expr + ": " + res.get(0).getError());
        return res.get(0).getValue();
    }
}
