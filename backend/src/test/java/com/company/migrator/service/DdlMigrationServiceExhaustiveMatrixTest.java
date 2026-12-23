package com.company.migrator.service;

import com.company.migrator.common.BizException;
import com.company.migrator.spi.SqlQuoter;
import com.company.migrator.spi.impl.dm.Dm8Dialect;
import com.company.migrator.spi.impl.generic.H2Dialect;
import com.company.migrator.spi.impl.mysql.MySqlDialect;
import com.company.migrator.spi.impl.opengauss.OpenGaussDialect;
import com.company.migrator.spi.impl.oracle.OracleDialect;
import com.company.migrator.spi.model.CanonicalType;
import com.company.migrator.spi.model.ColumnMeta;
import com.company.migrator.spi.model.TableMeta;
import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * Exhaustive 6x6 dialect matrix, PG/GaussDB default cast edge cases, homogeneous passthrough,
 * BPCHAR/CHAR/NCHAR fidelity, index/comment/sequence edge cases, and real in-memory H2
 * (MODE=PostgreSQL and MODE=Oracle) SQL execution verification for {@link DdlMigrationService}.
 */
public class DdlMigrationServiceExhaustiveMatrixTest {

    private static final String[] ALL_DIALECTS = new String[]{
            "ORACLE", "DM8", "OPENGAUSS", "POSTGRESQL", "MYSQL", "H2"
    };

    private final OracleDialect oracle = new OracleDialect();
    private final Dm8Dialect dm8 = new Dm8Dialect();
    private final OpenGaussDialect opengauss = new OpenGaussDialect();
    private final MySqlDialect mysql = new MySqlDialect();
    private final H2Dialect h2 = new H2Dialect();

    // Instance with null dependencies solely for invoking private stateless buildCommentDdls via reflection
    private final DdlMigrationService serviceStub = new DdlMigrationService(
            null, null, null, null, null, null, null, null);

    private SqlQuoter quoterFor(String dbType) {
        String u = DdlMigrationService.normalizeDbType(dbType);
        if ("ORACLE".equals(u)) return oracle.sqlQuoter();
        if ("DM8".equals(u)) return dm8.sqlQuoter();
        if ("MYSQL".equals(u)) return mysql.sqlQuoter();
        if ("H2".equals(u)) return h2.sqlQuoter();
        return opengauss.sqlQuoter();
    }

    private static String defaultCasePolicy(String dbType) {
        String u = DdlMigrationService.normalizeDbType(dbType);
        return ("DM8".equals(u) || "ORACLE".equals(u)) ? "UPPER" : "LOWER";
    }

    private static ColumnMeta col(String name, String nativeType, CanonicalType ct,
                                  int length, int charLength, int precision, int scale,
                                  boolean nullable, String defaultValue, String comment) {
        ColumnMeta c = new ColumnMeta();
        c.setName(name);
        c.setNativeType(nativeType);
        c.setCanonicalType(ct);
        c.setLength(length);
        c.setCharLength(charLength);
        c.setPrecision(precision);
        c.setScale(scale);
        c.setNullable(nullable);
        c.setDefaultValue(defaultValue);
        c.setComment(comment);
        return c;
    }

    private static ColumnMeta simpleCol(String name, String nativeType, CanonicalType ct, int len) {
        return col(name, nativeType, ct, len, len, 0, 0, true, null, null);
    }

    private static ColumnMeta defaultCol(String name, String defaultValue) {
        ColumnMeta c = new ColumnMeta();
        c.setName(name);
        c.setDefaultValue(defaultValue);
        return c;
    }

    @SuppressWarnings("unchecked")
    private List<String> invokeBuildCommentDdls(String qualifiedTgt, TableMeta meta,
                                                String tgtDbType, SqlQuoter quoter, String casePolicy) {
        try {
            Method m = DdlMigrationService.class.getDeclaredMethod(
                    "buildCommentDdls", String.class, TableMeta.class, String.class, SqlQuoter.class, String.class);
            m.setAccessible(true);
            return (List<String>) m.invoke(serviceStub, qualifiedTgt, meta, tgtDbType, quoter, casePolicy);
        } catch (Exception e) {
            throw new RuntimeException("Failed to invoke buildCommentDdls", e);
        }
    }

    private static TableMeta buildRichAllTypesTable() {
        TableMeta t = new TableMeta();
        t.setSchema("src_sch");
        t.setTableName("all_types_tbl");
        t.setComment("Comprehensive test table: user's 数据表");
        t.getColumns().addAll(Arrays.asList(
                col("id", "bigint", CanonicalType.BIGINT, 0, 0, 19, 0, false, null, "Primary Key ID"),
                col("c_int", "integer", CanonicalType.INT, 0, 0, 10, 0, false, "0", "Int column"),
                col("c_small", "smallint", CanonicalType.SMALLINT, 0, 0, 5, 0, true, "1", null),
                col("c_tiny", "tinyint", CanonicalType.TINYINT, 0, 0, 3, 0, true, "0", null),
                col("c_dec", "numeric", CanonicalType.DECIMAL, 0, 0, 18, 2, false, "0.00", "Amount"),
                col("c_num_unbounded", "number", CanonicalType.DECIMAL, 0, 0, 0, 0, true, null, null),
                col("c_num_neg_scale", "number", CanonicalType.DECIMAL, 0, 0, 10, -2, true, null, null),
                col("c_num_star_scale", "number", CanonicalType.DECIMAL, 0, 0, 0, 4, true, null, null),
                col("c_float", "real", CanonicalType.FLOAT, 0, 0, 0, 0, true, null, null),
                col("c_double", "double precision", CanonicalType.DOUBLE, 0, 0, 0, 0, true, null, null),
                col("c_bool", "boolean", CanonicalType.BOOLEAN, 0, 0, 0, 0, false, "true", "Active flag"),
                col("c_char", "bpchar", CanonicalType.STRING, 8, 8, 0, 0, false, "'USD'", "Currency"),
                col("c_varchar", "varchar", CanonicalType.STRING, 100, 100, 0, 0, true, "'N/A'", "Name's value"),
                col("c_wide_idx", "varchar", CanonicalType.STRING, 3500, 3500, 0, 0, true, null, "Indexed wide string"),
                col("c_wide_plain", "varchar", CanonicalType.STRING, 3500, 3500, 0, 0, true, null, "Plain wide string"),
                col("c_text", "text", CanonicalType.TEXT, 0, 0, 0, 0, true, null, "Long text"),
                col("c_blob", "bytea", CanonicalType.BLOB, 0, 0, 0, 0, true, null, "Binary payload"),
                col("c_varbin", "varbinary", CanonicalType.BYTES, 64, 0, 0, 0, true, null, null),
                col("c_date", "date", CanonicalType.DATE, 0, 0, 0, 0, true, "'2025-01-01'::date", null),
                col("c_time", "time", CanonicalType.TIME, 0, 0, 0, 0, true, "'12:30:00'::time", null),
                col("c_ts", "timestamp", CanonicalType.TIMESTAMP, 0, 0, 0, 0, false, "CURRENT_TIMESTAMP", null),
                col("c_tstz", "timestamp(6) with time zone", CanonicalType.TIMESTAMPTZ, 0, 0, 0, 0, true, null, null),
                col("c_uuid", "uuid", CanonicalType.STRING, 36, 36, 0, 0, true, null, null),
                col("c_json", "json", CanonicalType.TEXT, 0, 0, 0, 0, true, null, null),
                col("c_jsonb", "jsonb", CanonicalType.TEXT, 0, 0, 0, 0, true, null, null),
                col("c_iv_ym", "interval year to month", CanonicalType.STRING, 0, 0, 0, 0, true, null, null),
                col("c_iv_ds", "interval day to second", CanonicalType.STRING, 0, 0, 0, 0, true, null, null)
        ));
        t.getPrimaryKeys().addAll(Arrays.asList("id", "c_int"));
        return t;
    }

    // =========================================================================
    // 1. FULL 6x6 DIALECT CONVERSION MATRIX
    // =========================================================================
    @Nested
    @DisplayName("1. Full 6x6 Dialect Conversion Matrix")
    class FullSixBySixMatrixTests {

        @Test
        void testAll36DialectPairsTableDdlGenerationAndValidation() {
            TableMeta table = buildRichAllTypesTable();
            Set<String> keyOrIdx = new HashSet<String>(Arrays.asList("id", "c_int", "c_wide_idx"));

            for (String src : ALL_DIALECTS) {
                for (String tgt : ALL_DIALECTS) {
                    SqlQuoter quoter = quoterFor(tgt);
                    String casePolicy = defaultCasePolicy(tgt);
                    String tgtSchema = "tgt_sch";
                    String tgtTable = "UPPER".equals(casePolicy) ? "ALL_TYPES_TBL" : "all_types_tbl";
                    String qualified = quoter.qualifyTable(tgtSchema, tgtTable);

                    List<String> warnings = new ArrayList<String>();
                    String ddl = DdlMigrationService.buildCreateTableDdl(
                            qualified, tgtSchema, "", table, src, tgt, quoter, 1.5, casePolicy, true, keyOrIdx, warnings);

                    String pair = src + " -> " + tgt;
                    Assertions.assertFalse(ddl.isEmpty(), "Empty DDL for " + pair);
                    Assertions.assertTrue(ddl.startsWith("CREATE TABLE " + qualified + " (\n"),
                            "Header mismatch for " + pair + ":\n" + ddl);

                    // Must pass whitelist validation
                    String norm = DdlMigrationService.validateAndNormalizeDdlSql(ddl);
                    Assertions.assertTrue(norm.startsWith("CREATE TABLE "), "Whitelist failed for " + pair);

                    // Quoting verification
                    if ("MYSQL".equals(tgt)) {
                        Assertions.assertTrue(ddl.contains("`tgt_sch`.`all_types_tbl`"), pair);
                        Assertions.assertTrue(ddl.contains("`id` BIGINT NOT NULL COMMENT 'Primary Key ID'"), pair + "\n" + ddl);
                        Assertions.assertTrue(ddl.contains("COMMENT='Comprehensive test table: user''s 数据表'"), pair + "\n" + ddl);
                        Assertions.assertTrue(ddl.contains("PRIMARY KEY (`id`, `c_int`)"), pair);
                    } else if ("ORACLE".equals(tgt) || "DM8".equals(tgt)) {
                        Assertions.assertTrue(ddl.contains("\"TGT_SCH\".\"ALL_TYPES_TBL\""), pair);
                        Assertions.assertTrue(ddl.contains("PRIMARY KEY (\"ID\", \"C_INT\")"), pair);
                        Assertions.assertFalse(ddl.contains(" COMMENT '"), "Non-MySQL must not inline COMMENT: " + pair);
                    } else {
                        Assertions.assertTrue(ddl.contains("\"tgt_sch\".\"all_types_tbl\""), pair);
                        Assertions.assertTrue(ddl.contains("PRIMARY KEY (\"id\", \"c_int\")"), pair);
                        Assertions.assertFalse(ddl.contains(" COMMENT '"), "Non-MySQL must not inline COMMENT: " + pair);
                    }

                    // Indexed wide VARCHAR (3500 * 1.5 = 5250) must NEVER become CLOB/TEXT on any target
                    String wideIdxColName = "UPPER".equals(casePolicy) ? "C_WIDE_IDX" : "c_wide_idx";
                    String wideIdxQuoted = quoter.quoteIdentifier(wideIdxColName);
                    int idxLineStart = ddl.indexOf(wideIdxQuoted);
                    int idxLineEnd = ddl.indexOf('\n', idxLineStart);
                    String wideIdxLine = ddl.substring(idxLineStart, idxLineEnd);
                    Assertions.assertFalse(wideIdxLine.contains("CLOB") || wideIdxLine.contains("TEXT"),
                            "Indexed wide column must not become CLOB/TEXT for " + pair + ": " + wideIdxLine);

                    // Target-specific type spot checks
                    if ("ORACLE".equals(tgt)) {
                        Assertions.assertTrue(ddl.contains("\"ID\" NUMBER(19) NOT NULL"), pair + "\n" + ddl);
                        Assertions.assertTrue(ddl.contains("\"C_BOOL\" NUMBER(1) DEFAULT 1 NOT NULL"), pair + "\n" + ddl);
                        Assertions.assertTrue(ddl.contains("\"C_TIME\" VARCHAR2(16) DEFAULT '12:30:00'"), pair + "\n" + ddl);
                        Assertions.assertTrue(ddl.contains("\"C_JSONB\" CLOB"), pair + "\n" + ddl);
                        Assertions.assertTrue(ddl.contains("\"C_UUID\" VARCHAR2(36)"), pair + "\n" + ddl);
                    } else if ("DM8".equals(tgt)) {
                        Assertions.assertTrue(ddl.contains("\"ID\" BIGINT NOT NULL"), pair + "\n" + ddl);
                        Assertions.assertTrue(ddl.contains("\"C_BOOL\" BIT DEFAULT 1 NOT NULL"), pair + "\n" + ddl);
                        Assertions.assertTrue(ddl.contains("\"C_JSONB\" CLOB"), pair + "\n" + ddl);
                        Assertions.assertTrue(ddl.contains("\"C_UUID\" VARCHAR2(36)"), pair + "\n" + ddl);
                    } else if ("MYSQL".equals(tgt)) {
                        Assertions.assertTrue(ddl.contains("`c_bool` TINYINT(1) DEFAULT TRUE NOT NULL"), pair + "\n" + ddl);
                        Assertions.assertTrue(ddl.contains("`c_blob` LONGBLOB"), pair + "\n" + ddl);
                        Assertions.assertTrue(ddl.contains("`c_varbin` VARBINARY(64)"), pair + "\n" + ddl);
                        Assertions.assertTrue(ddl.contains("`c_jsonb` JSON"), pair + "\n" + ddl);
                        Assertions.assertTrue(ddl.contains("`c_iv_ym` VARCHAR(64)"), pair + "\n" + ddl);
                    } else if ("OPENGAUSS".equals(tgt) || "POSTGRESQL".equals(tgt)) {
                        Assertions.assertTrue(ddl.contains("\"c_bool\" BOOLEAN DEFAULT TRUE NOT NULL"), pair + "\n" + ddl);
                        Assertions.assertTrue(ddl.contains("\"c_jsonb\" JSONB"), pair + "\n" + ddl);
                        Assertions.assertTrue(ddl.contains("\"c_json\" JSON"), pair + "\n" + ddl);
                        Assertions.assertTrue(ddl.contains("\"c_uuid\" UUID"), pair + "\n" + ddl);
                        Assertions.assertTrue(ddl.contains("\"c_tiny\" SMALLINT"), pair + "\n" + ddl);
                    } else if ("H2".equals(tgt)) {
                        Assertions.assertTrue(ddl.contains("\"c_bool\" BOOLEAN DEFAULT TRUE NOT NULL"), pair + "\n" + ddl);
                        Assertions.assertTrue(ddl.contains("\"c_jsonb\" TEXT"), pair + "\n" + ddl);
                        Assertions.assertTrue(ddl.contains("\"c_uuid\" VARCHAR(36)"), pair + "\n" + ddl);
                    }

                    // Comments check across all 36 pairs
                    List<String> comments = invokeBuildCommentDdls(qualified, table, tgt, quoter, casePolicy);
                    if ("MYSQL".equals(tgt) || "H2".equals(tgt)) {
                        Assertions.assertTrue(comments.isEmpty(), "Expected no COMMENT ON for " + pair);
                    } else {
                        Assertions.assertTrue(comments.size() >= 6, "Expected table+column COMMENT ON for " + pair);
                        for (String cSql : comments) {
                            Assertions.assertTrue(
                                    DdlMigrationService.validateAndNormalizeDdlSql(cSql).startsWith("COMMENT ON "),
                                    "Comment whitelist failed for " + pair + ": " + cSql);
                        }
                    }
                }
            }
        }

        @Test
        void testBarePgIntervalAndPointTypeMappingBug() {
            // PostgreSQL pg_type.typname for interval columns is literally "interval" (without trailing space).
            // Because line 1806 checks nt.startsWith("INTERVAL ") (trailing space!) and line 1848 checks nt.contains("INT"),
            // bare "interval" AND "point" both match nt.contains("INT") and get misclassified as NUMERIC/NUMBER/DECIMAL!
            ColumnMeta pgInterval = col("duration", "interval", CanonicalType.STRING, 0, 0, 0, 0, true, null, null);
            String pgToPg = DdlMigrationService.mapColumnType(pgInterval, "POSTGRESQL", "POSTGRESQL", 1.5, false);
            String ogToOg = DdlMigrationService.mapColumnType(pgInterval, "OPENGAUSS", "OPENGAUSS", 1.5, false);
            String pgToOracle = DdlMigrationService.mapColumnType(pgInterval, "POSTGRESQL", "ORACLE", 1.5, false);
            String pgToMysql = DdlMigrationService.mapColumnType(pgInterval, "POSTGRESQL", "MYSQL", 1.5, false);

            Assertions.assertEquals("INTERVAL", pgToPg,
                    "Bare PG 'interval' nativeType must map to INTERVAL on POSTGRESQL (currently hits nt.contains(\"INT\") -> NUMERIC!)");
            Assertions.assertEquals("INTERVAL", ogToOg,
                    "Bare PG 'interval' nativeType must map to INTERVAL on OPENGAUSS");
            Assertions.assertEquals("VARCHAR(64)", pgToMysql,
                    "Bare PG 'interval' nativeType must map to VARCHAR(64) on MYSQL");
            Assertions.assertNotEquals("NUMBER", pgToOracle,
                    "Bare PG 'interval' must NEVER map to NUMBER on ORACLE");
        }

        @Test
        void testPgPointTypeMisclassifiedAsNumericDueToContainsInt() {
            // PostgreSQL geometric type "point" contains substring "INT" -> hits nt.contains("INT")!
            ColumnMeta pgPoint = col("loc", "point", CanonicalType.STRING, 64, 64, 0, 0, true, null, null);
            String mappedPg = DdlMigrationService.mapColumnType(pgPoint, "POSTGRESQL", "POSTGRESQL", 1.5, false);
            String mappedOracle = DdlMigrationService.mapColumnType(pgPoint, "POSTGRESQL", "ORACLE", 1.5, false);
            Assertions.assertFalse("NUMERIC".equals(mappedPg) || "NUMBER".equals(mappedOracle),
                    "PG 'point' must NOT be misclassified as numeric via nt.contains(\"INT\")! Actual PG="
                            + mappedPg + ", ORACLE=" + mappedOracle);
        }

        @Test
        void testDateColumnPreservationInHomogeneousPgAndDm8() {
            // PG DATE column migrating PG -> PG or OPENGAUSS -> OPENGAUSS
            ColumnMeta pgDate = col("birth_date", "date", CanonicalType.DATE, 0, 0, 0, 0, true, null, null);
            String pgToPg = DdlMigrationService.mapColumnType(pgDate, "POSTGRESQL", "POSTGRESQL", 1.5, false);
            // Oracle DATE carries time, so Oracle->PG maps DATE->TIMESTAMP;
            // but PG DATE -> PG DATE should ideally stay DATE (let's verify actual vs expected!)
            Assertions.assertEquals("DATE", pgToPg,
                    "Homogeneous PG->PG DATE column should remain DATE instead of widening to TIMESTAMP");
        }

        @Test
        void testSchemaQualificationCasePoliciesAndEmptySchema() {
            TableMeta t = new TableMeta();
            t.setTableName("Mixed_Table");
            t.getColumns().add(simpleCol("Mixed_Col", "varchar", CanonicalType.STRING, 20));
            t.getPrimaryKeys().add("Mixed_Col");

            for (String policy : Arrays.asList("UPPER", "LOWER", "PRESERVE")) {
                for (String tgt : ALL_DIALECTS) {
                    SqlQuoter q = quoterFor(tgt);
                    String tblName = "UPPER".equals(policy) ? "MIXED_TABLE"
                            : ("LOWER".equals(policy) ? "mixed_table" : "Mixed_Table");
                    // Empty schema -> no dot
                    String unqualified = q.qualifyTable("", tblName);
                    Assertions.assertFalse(unqualified.contains("."), "Empty schema must not have dot: " + unqualified);
                    String ddl = DdlMigrationService.buildCreateTableDdl(
                            unqualified, "", "", t, "ORACLE", tgt, q, 1.0, policy, false,
                            Collections.singleton("mixed_col"), new ArrayList<String>());
                    Assertions.assertTrue(DdlMigrationService.validateAndNormalizeDdlSql(ddl).startsWith("CREATE TABLE "));
                    String expectedCol = "UPPER".equals(policy) ? "MIXED_COL"
                            : ("LOWER".equals(policy) ? "mixed_col" : "Mixed_Col");
                    Assertions.assertTrue(ddl.contains(q.quoteIdentifier(expectedCol)),
                            "Expected column " + expectedCol + " for " + tgt + "/" + policy + ":\n" + ddl);
                }
            }
        }

        @Test
        void testDialectAliasNormalization() {
            Assertions.assertEquals("DM8", DdlMigrationService.normalizeDbType("DM"));
            Assertions.assertEquals("DM8", DdlMigrationService.normalizeDbType("dameng"));
            Assertions.assertEquals("DM8", DdlMigrationService.normalizeDbType("DM8"));
            Assertions.assertEquals("POSTGRESQL", DdlMigrationService.normalizeDbType("pg"));
            Assertions.assertEquals("POSTGRESQL", DdlMigrationService.normalizeDbType("postgres"));
            Assertions.assertEquals("POSTGRESQL", DdlMigrationService.normalizeDbType("PostgreSQL"));
            Assertions.assertEquals("OPENGAUSS", DdlMigrationService.normalizeDbType("gaussdb"));
            Assertions.assertEquals("OPENGAUSS", DdlMigrationService.normalizeDbType("openGauss"));
            Assertions.assertEquals("MYSQL", DdlMigrationService.normalizeDbType("mariadb"));
            Assertions.assertEquals("ORACLE", DdlMigrationService.normalizeDbType("oracle"));
            Assertions.assertEquals("H2", DdlMigrationService.normalizeDbType("h2"));
        }
    }

    // =========================================================================
    // 2. GAUSSDB / PG DEFAULT VALUE CAST EDGE CASES
    // =========================================================================
    @Nested
    @DisplayName("2. GaussDB/PG Default Value Cast Edge Cases")
    class PgDefaultCastEdgeCasesTests {

        @Test
        void testSimpleChainedAndParenthesizedCasts() {
            List<String> w = new ArrayList<String>();
            // Simple casts
            Assertions.assertEquals("'abc'", DdlMigrationService.formatColumnDefault(
                    defaultCol("c", "'abc'::varchar"), "t", "", "POSTGRESQL", "DM8", dm8.sqlQuoter(), "UPPER", w));
            Assertions.assertEquals("'abc'", DdlMigrationService.formatColumnDefault(
                    defaultCol("c", "'abc'::character varying(20)"), "t", "", "POSTGRESQL", "ORACLE", oracle.sqlQuoter(), "UPPER", w));
            // Chained casts
            Assertions.assertEquals("1", DdlMigrationService.formatColumnDefault(
                    defaultCol("c", "'1'::text::integer"), "t", "", "POSTGRESQL", "DM8", dm8.sqlQuoter(), "UPPER", w));
            Assertions.assertEquals("1", DdlMigrationService.formatColumnDefault(
                    defaultCol("c", "('1'::text)::integer"), "t", "", "POSTGRESQL", "ORACLE", oracle.sqlQuoter(), "UPPER", w));
            Assertions.assertEquals("'abc'", DdlMigrationService.formatColumnDefault(
                    defaultCol("c", "'abc'::bpchar::character varying(20)::text"), "t", "", "OPENGAUSS", "MYSQL", mysql.sqlQuoter(), "LOWER", w));
            Assertions.assertEquals("DATE '2020-01-01'", DdlMigrationService.formatColumnDefault(
                    defaultCol("c", "'2020-01-01'::text::date"), "t", "", "POSTGRESQL", "DM8", dm8.sqlQuoter(), "UPPER", w));
            // Parenthesized casts
            Assertions.assertEquals("'abc'", DdlMigrationService.formatColumnDefault(
                    defaultCol("c", "('abc')::varchar"), "t", "", "POSTGRESQL", "POSTGRESQL", opengauss.sqlQuoter(), "LOWER", w));
            Assertions.assertEquals("'abc'", DdlMigrationService.formatColumnDefault(
                    defaultCol("c", "(('abc'))::character varying(32)"), "t", "", "OPENGAUSS", "ORACLE", oracle.sqlQuoter(), "UPPER", w));
            Assertions.assertEquals("0", DdlMigrationService.formatColumnDefault(
                    defaultCol("c", "((0))::numeric"), "t", "", "OPENGAUSS", "MYSQL", mysql.sqlQuoter(), "LOWER", w));
            Assertions.assertTrue(w.isEmpty(), "Unexpected warnings: " + w);
        }

        @Test
        void testMultiWordTypesPgCatalogAndQuotedTypeNames() {
            List<String> w = new ArrayList<String>();
            // Multi-word types
            Assertions.assertEquals("'hello'", DdlMigrationService.formatColumnDefault(
                    defaultCol("c", "'hello'::character varying"), "t", "", "POSTGRESQL", "ORACLE", oracle.sqlQuoter(), "UPPER", w));
            Assertions.assertEquals("'hello'", DdlMigrationService.formatColumnDefault(
                    defaultCol("c", "'hello'::national character varying(50)"), "t", "", "POSTGRESQL", "ORACLE", oracle.sqlQuoter(), "UPPER", w));
            Assertions.assertEquals("'hi'", DdlMigrationService.formatColumnDefault(
                    defaultCol("c", "'hi'::national char(5)"), "t", "", "POSTGRESQL", "DM8", dm8.sqlQuoter(), "UPPER", w));
            Assertions.assertEquals("1.5", DdlMigrationService.formatColumnDefault(
                    defaultCol("c", "1.5::double precision"), "t", "", "POSTGRESQL", "MYSQL", mysql.sqlQuoter(), "LOWER", w));
            Assertions.assertEquals("TIMESTAMP '2020-01-01 12:30:00'", DdlMigrationService.formatColumnDefault(
                    defaultCol("c", "'2020-01-01 12:30:00'::timestamp without time zone"), "t", "", "POSTGRESQL", "DM8", dm8.sqlQuoter(), "UPPER", w));
            Assertions.assertEquals("'2020-01-01 12:30:00+08:00'::timestamp with time zone", DdlMigrationService.formatColumnDefault(
                    defaultCol("c", "'2020-01-01 12:30:00+08:00'::timestamp with time zone"), "t", "", "POSTGRESQL", "POSTGRESQL", opengauss.sqlQuoter(), "LOWER", w));
            Assertions.assertEquals("TIMESTAMP '2020-01-01 12:30:00+08:00'", DdlMigrationService.formatColumnDefault(
                    defaultCol("c", "'2020-01-01 12:30:00+08:00'::timestamp with time zone"), "t", "", "POSTGRESQL", "ORACLE", oracle.sqlQuoter(), "UPPER", w));
            Assertions.assertEquals("TIME '12:30:00'", DdlMigrationService.formatColumnDefault(
                    defaultCol("c", "'12:30:00'::time without time zone"), "t", "", "POSTGRESQL", "POSTGRESQL", opengauss.sqlQuoter(), "LOWER", w));
            Assertions.assertEquals("'12:30:00'", DdlMigrationService.formatColumnDefault(
                    defaultCol("c", "'12:30:00'::time without time zone"), "t", "", "POSTGRESQL", "ORACLE", oracle.sqlQuoter(), "UPPER", w));
            Assertions.assertEquals("'1 day'::interval", DdlMigrationService.formatColumnDefault(
                    defaultCol("c", "'1 day'::interval"), "t", "", "POSTGRESQL", "POSTGRESQL", opengauss.sqlQuoter(), "LOWER", w));
            Assertions.assertEquals("'1 year'::interval year to month", DdlMigrationService.formatColumnDefault(
                    defaultCol("c", "'1 year'::interval year to month"), "t", "", "POSTGRESQL", "POSTGRESQL", opengauss.sqlQuoter(), "LOWER", w));

            // pg_catalog. prefix & quoted type names
            Assertions.assertEquals("'abc'", DdlMigrationService.formatColumnDefault(
                    defaultCol("c", "'abc'::pg_catalog.varchar"), "t", "", "POSTGRESQL", "DM8", dm8.sqlQuoter(), "UPPER", w));
            Assertions.assertEquals("'abc'", DdlMigrationService.formatColumnDefault(
                    defaultCol("c", "'abc'::pg_catalog.character varying(32)"), "t", "", "POSTGRESQL", "ORACLE", oracle.sqlQuoter(), "UPPER", w));
            Assertions.assertEquals("'abc'", DdlMigrationService.formatColumnDefault(
                    defaultCol("c", "'abc'::pg_catalog.\"varchar\""), "t", "", "POSTGRESQL", "DM8", dm8.sqlQuoter(), "UPPER", w));
            Assertions.assertEquals("'abc'", DdlMigrationService.formatColumnDefault(
                    defaultCol("c", "'abc'::\"character varying\"(20)"), "t", "", "POSTGRESQL", "DM8", dm8.sqlQuoter(), "UPPER", w));
            Assertions.assertEquals("TIMESTAMP '2020-01-01 00:00:00'", DdlMigrationService.formatColumnDefault(
                    defaultCol("c", "'2020-01-01 00:00:00'::\"timestamp without time zone\""), "t", "", "POSTGRESQL", "DM8", dm8.sqlQuoter(), "UPPER", w));
            Assertions.assertEquals("0", DdlMigrationService.formatColumnDefault(
                    defaultCol("c", "0::\"int4\""), "t", "", "POSTGRESQL", "DM8", dm8.sqlQuoter(), "UPPER", w));
            Assertions.assertNull(DdlMigrationService.formatColumnDefault(
                    defaultCol("c", "NULL::pg_catalog.\"bpchar\""), "t", "", "POSTGRESQL", "DM8", dm8.sqlQuoter(), "UPPER", w));
            Assertions.assertTrue(w.isEmpty(), "Unexpected warnings: " + w);

            // Heterogeneous interval must warn and skip
            List<String> ivWarn = new ArrayList<String>();
            Assertions.assertNull(DdlMigrationService.formatColumnDefault(
                    defaultCol("c", "'1 day'::interval"), "t", "", "POSTGRESQL", "MYSQL", mysql.sqlQuoter(), "LOWER", ivWarn));
            Assertions.assertEquals(1, ivWarn.size());

            // BIT VARYING cast: heterogeneous should warn rather than silently stripping to plain string, OR homogeneous preserve
            List<String> bvWarn = new ArrayList<String>();
            String bvHomo = DdlMigrationService.formatColumnDefault(
                    defaultCol("c", "'1010'::bit varying(8)"), "t", "", "POSTGRESQL", "POSTGRESQL", opengauss.sqlQuoter(), "LOWER", bvWarn);
            Assertions.assertEquals("'1010'", bvHomo);
            Assertions.assertTrue(bvWarn.isEmpty());
        }

        @Test
        void testArrayLiteralsAndColonsInStringsAndEscapedQuotes() {
            // Array literals: homogeneous passthrough, heterogeneous skip+warn
            List<String> arrExprs = Arrays.asList(
                    "ARRAY['a','b']::text[]",
                    "'{}'::int[]",
                    "'{1,2,3}'::integer[]",
                    "'{a,b}'::character varying(10)[]"
            );
            for (String expr : arrExprs) {
                List<String> homoW = new ArrayList<String>();
                Assertions.assertEquals(expr, DdlMigrationService.formatColumnDefault(
                        defaultCol("arr", expr), "t", "", "POSTGRESQL", "POSTGRESQL", opengauss.sqlQuoter(), "LOWER", homoW),
                        "Homogeneous array literal should pass through: " + expr);
                Assertions.assertTrue(homoW.isEmpty());

                for (String heteroTgt : Arrays.asList("ORACLE", "DM8", "MYSQL", "H2")) {
                    List<String> heteroW = new ArrayList<String>();
                    Assertions.assertNull(DdlMigrationService.formatColumnDefault(
                            defaultCol("arr", expr), "t", "", "POSTGRESQL", heteroTgt, quoterFor(heteroTgt), "UPPER", heteroW),
                            "Heterogeneous array literal should be skipped for " + heteroTgt + ": " + expr);
                    Assertions.assertEquals(1, heteroW.size(), "Expected 1 warning for " + heteroTgt + ": " + expr);
                }
            }

            // :: inside string literals and escaped quotes ''
            List<String> strW = new ArrayList<String>();
            Assertions.assertEquals("'a::b'", DdlMigrationService.formatColumnDefault(
                    defaultCol("s1", "'a::b'::varchar(20)"), "t", "", "POSTGRESQL", "ORACLE", oracle.sqlQuoter(), "UPPER", strW));
            Assertions.assertEquals("'http://host:8080/a::b::c'", DdlMigrationService.formatColumnDefault(
                    defaultCol("s2", "'http://host:8080/a::b::c'::text"), "t", "", "OPENGAUSS", "DM8", dm8.sqlQuoter(), "UPPER", strW));
            Assertions.assertEquals("'it''s::fine'", DdlMigrationService.formatColumnDefault(
                    defaultCol("s3", "'it''s::fine'::text"), "t", "", "POSTGRESQL", "MYSQL", mysql.sqlQuoter(), "LOWER", strW));
            Assertions.assertEquals("'foo''::''bar'", DdlMigrationService.formatColumnDefault(
                    defaultCol("s4", "'foo''::''bar'::character varying(50)"), "t", "", "GAUSSDB", "GAUSSDB", opengauss.sqlQuoter(), "LOWER", strW));
            Assertions.assertEquals("'''::'''", DdlMigrationService.formatColumnDefault(
                    defaultCol("s5", "'''::'''::varchar"), "t", "", "POSTGRESQL", "H2", h2.sqlQuoter(), "LOWER", strW));
            Assertions.assertTrue(strW.isEmpty(), "Unexpected warnings: " + strW);
        }

        @Test
        void testDollarQuotedStringsHandling() {
            // Dollar-quoted strings are blocked for safety (SQL injection / $$ block guard)
            List<String> w1 = new ArrayList<String>();
            String r1 = DdlMigrationService.formatColumnDefault(
                    defaultCol("d1", "$$a::b$$::text"), "t", "", "POSTGRESQL", "POSTGRESQL", opengauss.sqlQuoter(), "LOWER", w1);
            Assertions.assertNull(r1, "$$ dollar-quoted default must be blocked by safety guard");
            Assertions.assertEquals(1, w1.size());

            List<String> w2 = new ArrayList<String>();
            String r2 = DdlMigrationService.formatColumnDefault(
                    defaultCol("d2", "$q$x::y$q$::varchar"), "t", "", "POSTGRESQL", "POSTGRESQL", opengauss.sqlQuoter(), "LOWER", w2);
            Assertions.assertNull(r2, "$tag$ dollar-quoted default must be blocked by safety guard");
            Assertions.assertEquals(1, w2.size());

            // Also check validateAndNormalizeDdlSql rejects tagged dollar quotes $q$...$q$ even WITHOUT a semicolon!
            Assertions.assertThrows(BizException.class, () ->
                    DdlMigrationService.validateAndNormalizeDdlSql("CREATE TABLE t (c TEXT DEFAULT $q$abc$q$)"),
                    "validateAndNormalizeDdlSql should reject tagged dollar-quoting $tag$ just like $$ even without semicolon");
        }

        @Test
        void testNegativeSignedAndScientificNumbers() {
            List<String> w = new ArrayList<String>();
            Assertions.assertEquals("-42", DdlMigrationService.formatColumnDefault(
                    defaultCol("n1", "(-42)::bigint"), "t", "", "POSTGRESQL", "DM8", dm8.sqlQuoter(), "UPPER", w));
            Assertions.assertEquals("-3.14", DdlMigrationService.formatColumnDefault(
                    defaultCol("n2", "(-3.14)::numeric(10,2)"), "t", "", "POSTGRESQL", "ORACLE", oracle.sqlQuoter(), "UPPER", w));
            Assertions.assertEquals("-42", DdlMigrationService.formatColumnDefault(
                    defaultCol("n3", "-42::bigint"), "t", "", "POSTGRESQL", "MYSQL", mysql.sqlQuoter(), "LOWER", w));
            Assertions.assertEquals("+42", DdlMigrationService.formatColumnDefault(
                    defaultCol("n4", "(+42)::integer"), "t", "", "POSTGRESQL", "POSTGRESQL", opengauss.sqlQuoter(), "LOWER", w));
            Assertions.assertEquals("-42", DdlMigrationService.formatColumnDefault(
                    defaultCol("n5", "'-42'::bigint"), "t", "", "POSTGRESQL", "ORACLE", oracle.sqlQuoter(), "UPPER", w));
            Assertions.assertEquals("-3.14", DdlMigrationService.formatColumnDefault(
                    defaultCol("n6", "'-3.14'::numeric(10,2)"), "t", "", "POSTGRESQL", "MYSQL", mysql.sqlQuoter(), "LOWER", w));
            Assertions.assertTrue(w.isEmpty(), "Unexpected warnings: " + w);

            // Scientific notation & space after unary sign edge cases
            List<String> sciW = new ArrayList<String>();
            String sciRes = DdlMigrationService.formatColumnDefault(
                    defaultCol("n7", "1.5e-3::double precision"), "t", "", "POSTGRESQL", "ORACLE", oracle.sqlQuoter(), "UPPER", sciW);
            Assertions.assertEquals("1.5e-3", sciRes,
                    "Scientific notation numeric literal 1.5e-3::double precision should be stripped cleanly without warning");
            Assertions.assertTrue(sciW.isEmpty(), "Unexpected warnings for scientific notation: " + sciW);
        }

        @Test
        void testNullAndEmptyStringDefaultsAcrossDialects() {
            // NULL::varchar silently omitted everywhere
            for (String tgt : ALL_DIALECTS) {
                List<String> w = new ArrayList<String>();
                Assertions.assertNull(DdlMigrationService.formatColumnDefault(
                        defaultCol("c", "NULL::varchar"), "t", "", "POSTGRESQL", tgt, quoterFor(tgt), defaultCasePolicy(tgt), w));
                Assertions.assertTrue(w.isEmpty());
            }

            // ''::varchar: PG/openGauss/MySQL/H2 keep ''
            for (String tgt : Arrays.asList("POSTGRESQL", "OPENGAUSS", "MYSQL", "H2")) {
                List<String> w = new ArrayList<String>();
                Assertions.assertEquals("''", DdlMigrationService.formatColumnDefault(
                        defaultCol("c", "''::varchar"), "t", "", "POSTGRESQL", tgt, quoterFor(tgt), defaultCasePolicy(tgt), w));
                Assertions.assertTrue(w.isEmpty());
            }

            // ''::varchar on NOT NULL column migrating to ORACLE:
            // In Oracle, '' is treated as NULL; emitting DEFAULT '' NOT NULL causes ORA-01400 on insert, so a warning must be emitted!
            ColumnMeta notNullEmpty = col("c_nn", "varchar", CanonicalType.STRING, 20, 20, 0, 0, false, "''::varchar", null);
            List<String> oraW = new ArrayList<String>();
            String oraEmpty = DdlMigrationService.formatColumnDefault(
                    notNullEmpty, "TGT", "", "POSTGRESQL", "ORACLE", oracle.sqlQuoter(), "UPPER", oraW);
            Assertions.assertEquals("''", oraEmpty, "Emits '' on Oracle with explicit risk warning");
            Assertions.assertEquals(1, oraW.size(), "Oracle DEFAULT '' on NOT NULL column must emit risk warning");
        }

        @Test
        void testNextvalEdgeCasesAcrossDialects() {
            // 1. Standard nextval('seq_1'::regclass) and nextval('sch."Seq_1"'::regclass)
            ColumnMeta seq1 = defaultCol("id", "nextval('seq_1'::regclass)");
            ColumnMeta seqQuoted = defaultCol("id", "nextval('sch.\"Seq_1\"'::regclass)");

            for (String tgt : ALL_DIALECTS) {
                List<String> w = new ArrayList<String>();
                String r1 = DdlMigrationService.formatColumnDefault(
                        seq1, "tgt_sch", "", "POSTGRESQL", tgt, quoterFor(tgt), defaultCasePolicy(tgt), w);
                String r2 = DdlMigrationService.formatColumnDefault(
                        seqQuoted, "tgt_sch", "", "POSTGRESQL", tgt, quoterFor(tgt), "PRESERVE", w);
                if ("MYSQL".equals(tgt)) {
                    Assertions.assertNull(r1);
                    Assertions.assertNull(r2);
                    Assertions.assertEquals(2, w.size());
                } else if ("ORACLE".equals(tgt) || "DM8".equals(tgt)) {
                    Assertions.assertEquals("\"TGT_SCH\".\"SEQ_1\".NEXTVAL", r1, tgt);
                    Assertions.assertEquals("\"TGT_SCH\".\"Seq_1\".NEXTVAL", r2, tgt);
                    Assertions.assertTrue(w.isEmpty());
                } else {
                    Assertions.assertEquals("nextval('\"tgt_sch\".\"seq_1\"')", r1, tgt);
                    Assertions.assertEquals("nextval('\"tgt_sch\".\"Seq_1\"')", r2, tgt);
                    Assertions.assertTrue(w.isEmpty());
                }
            }

            // 2. PG/openGauss variant: nextval(('seq_1'::text)::regclass)
            List<String> wTextCast = new ArrayList<String>();
            String rTextCast = DdlMigrationService.formatColumnDefault(
                    defaultCol("id", "nextval(('seq_1'::text)::regclass)"),
                    "TGT", "", "OPENGAUSS", "DM8", dm8.sqlQuoter(), "UPPER", wTextCast);
            Assertions.assertEquals("\"TGT\".\"SEQ_1\".NEXTVAL", rTextCast,
                    "PG/openGauss nextval(('seq_1'::text)::regclass) should be recognized and rewritten for DM8");
        }

        @Test
        void testPgCatalogQualifiedNextval() {
            List<String> wPgCat = new ArrayList<String>();
            String rPgCat = DdlMigrationService.formatColumnDefault(
                    defaultCol("id", "pg_catalog.nextval('seq_1'::regclass)"),
                    "TGT", "", "POSTGRESQL", "DM8", dm8.sqlQuoter(), "UPPER", wPgCat);
            Assertions.assertEquals("\"TGT\".\"SEQ_1\".NEXTVAL", rPgCat,
                    "pg_catalog.nextval('seq_1'::regclass) should be recognized and rewritten for DM8");
        }

        @Test
        void testAnsiCastDefaultOnHeterogeneousTarget() {
            List<String> castW = new ArrayList<String>();
            String castHetero = DdlMigrationService.formatColumnDefault(
                    defaultCol("c", "CAST('x' AS VARCHAR(10))"), "TGT", "", "POSTGRESQL", "DM8", dm8.sqlQuoter(), "UPPER", castW);
            Assertions.assertEquals("'x'", castHetero,
                    "Standard SQL CAST('x' AS VARCHAR(10)) should unwrap to 'x' on heterogeneous target instead of skipping");
        }

        @Test
        void testCurrentDateDefaultOnMysqlTarget() {
            // CURRENT_DATE on MySQL: mapColumnType maps DATE -> DATE, so DEFAULT CURRENT_TIMESTAMP is illegal in MySQL (Error 1067)!
            List<String> cdMysqlW = new ArrayList<String>();
            String cdMysql = DdlMigrationService.formatColumnDefault(
                    col("d", "date", CanonicalType.DATE, 0, 0, 0, 0, true, "CURRENT_DATE", null),
                    "tgt", "", "POSTGRESQL", "MYSQL", mysql.sqlQuoter(), "LOWER", cdMysqlW);
            Assertions.assertNotEquals("CURRENT_TIMESTAMP", cdMysql,
                    "MySQL DATE column cannot have DEFAULT CURRENT_TIMESTAMP (MySQL error 1067 Invalid default value)");
        }

        @Test
        void testToDateDefaultOnMysqlTarget() {
            // TO_DATE('2020-01-01', 'YYYY-MM-DD') on MySQL: MySQL has NO TO_DATE() function!
            List<String> toDateMysqlW = new ArrayList<String>();
            String toDateMysql = DdlMigrationService.formatColumnDefault(
                    defaultCol("d", "TO_DATE('2020-01-01', 'YYYY-MM-DD')"),
                    "tgt", "", "ORACLE", "MYSQL", mysql.sqlQuoter(), "LOWER", toDateMysqlW);
            Assertions.assertFalse(toDateMysql != null && toDateMysql.toUpperCase().startsWith("TO_DATE("),
                    "MySQL does not support TO_DATE() in DEFAULT clause; actual: " + toDateMysql);
        }

        @Test
        void testUserDefaultOnMysqlTarget() {
            // USER / CURRENT_USER on MySQL: MySQL rejects bare DEFAULT CURRENT_USER without parens
            List<String> userMysqlW = new ArrayList<String>();
            String userMysql = DdlMigrationService.formatColumnDefault(
                    defaultCol("u", "USER"), "tgt", "", "ORACLE", "MYSQL", mysql.sqlQuoter(), "LOWER", userMysqlW);
            Assertions.assertNotEquals("CURRENT_USER", userMysql,
                    "MySQL rejects bare DEFAULT CURRENT_USER on VARCHAR columns");
        }

        @Test
        void testJsonbUuidAndComplexExpressions() {
            // jsonb '{}'::jsonb
            List<String> jbPgW = new ArrayList<String>();
            Assertions.assertEquals("'{}'", DdlMigrationService.formatColumnDefault(
                    defaultCol("j", "'{}'::jsonb"), "tgt", "", "POSTGRESQL", "POSTGRESQL", opengauss.sqlQuoter(), "LOWER", jbPgW));
            Assertions.assertTrue(jbPgW.isEmpty());

            // gen_random_uuid() & COALESCE(NULL, 'a'::varchar)
            List<String> pgHomoW = new ArrayList<String>();
            Assertions.assertEquals("gen_random_uuid()", DdlMigrationService.formatColumnDefault(
                    defaultCol("u", "gen_random_uuid()"), "tgt", "", "POSTGRESQL", "POSTGRESQL", opengauss.sqlQuoter(), "LOWER", pgHomoW));
            Assertions.assertEquals("COALESCE(NULL, 'a'::varchar)", DdlMigrationService.formatColumnDefault(
                    defaultCol("c", "COALESCE(NULL, 'a'::varchar)"), "tgt", "", "POSTGRESQL", "POSTGRESQL", opengauss.sqlQuoter(), "LOWER", pgHomoW));
            Assertions.assertTrue(pgHomoW.isEmpty());

            List<String> pgHeteroW = new ArrayList<String>();
            Assertions.assertNull(DdlMigrationService.formatColumnDefault(
                    defaultCol("u", "gen_random_uuid()"), "TGT", "", "POSTGRESQL", "ORACLE", oracle.sqlQuoter(), "UPPER", pgHeteroW));
            Assertions.assertNull(DdlMigrationService.formatColumnDefault(
                    defaultCol("c", "COALESCE(NULL, 'a'::varchar)"), "TGT", "", "POSTGRESQL", "DM8", dm8.sqlQuoter(), "UPPER", pgHeteroW));
            Assertions.assertEquals(2, pgHeteroW.size());
        }
    }

    // =========================================================================
    // 3. HOMOGENEOUS PASSTHROUGH MATRIX
    // =========================================================================
    @Nested
    @DisplayName("3. Homogeneous Passthrough Matrix")
    class HomogeneousPassthroughTests {

        @Test
        void testPgAndOpenGaussHomogeneousAndCrossSibling() {
            // PG -> PG
            List<String> w1 = new ArrayList<String>();
            Assertions.assertEquals("gen_random_uuid()", DdlMigrationService.formatColumnDefault(
                    defaultCol("id", "gen_random_uuid()"), "public", "", "POSTGRESQL", "POSTGRESQL", opengauss.sqlQuoter(), "LOWER", w1));
            Assertions.assertTrue(w1.isEmpty());

            // openGauss -> openGauss
            List<String> w2 = new ArrayList<String>();
            Assertions.assertEquals("sys_guid()", DdlMigrationService.formatColumnDefault(
                    defaultCol("id", "sys_guid()"), "public", "", "OPENGAUSS", "OPENGAUSS", opengauss.sqlQuoter(), "LOWER", w2));
            Assertions.assertTrue(w2.isEmpty());

            // openGauss -> PG: sys_guid() blocked
            List<String> w3 = new ArrayList<String>();
            Assertions.assertNull(DdlMigrationService.formatColumnDefault(
                    defaultCol("id", "sys_guid()"), "public", "", "OPENGAUSS", "POSTGRESQL", opengauss.sqlQuoter(), "LOWER", w3));
            Assertions.assertEquals(1, w3.size());

            // PG -> openGauss: standard PG expression passes through
            List<String> w4 = new ArrayList<String>();
            Assertions.assertEquals("btrim('abc'::text)", DdlMigrationService.formatColumnDefault(
                    defaultCol("c", "btrim('abc'::text)"), "public", "", "POSTGRESQL", "OPENGAUSS", opengauss.sqlQuoter(), "LOWER", w4));
            Assertions.assertTrue(w4.isEmpty());
        }

        @Test
        void testOracleToOracleHomogeneousDefaults() {
            List<String> w = new ArrayList<String>();
            Assertions.assertEquals("SYSDATE", DdlMigrationService.formatColumnDefault(
                    defaultCol("d", "SYSDATE"), "SCH", "", "ORACLE", "ORACLE", oracle.sqlQuoter(), "UPPER", w));
            Assertions.assertEquals("SYS_GUID()", DdlMigrationService.formatColumnDefault(
                    defaultCol("g", "SYS_GUID()"), "SCH", "", "ORACLE", "ORACLE", oracle.sqlQuoter(), "UPPER", w));
            Assertions.assertEquals("CURRENT_TIMESTAMP", DdlMigrationService.formatColumnDefault(
                    defaultCol("t", "SYSTIMESTAMP"), "SCH", "", "ORACLE", "ORACLE", oracle.sqlQuoter(), "UPPER", w));
            Assertions.assertTrue(w.isEmpty());

            // Oracle-native safe default expression in Oracle -> Oracle homogeneous migration
            List<String> wNative = new ArrayList<String>();
            String rawToHex = DdlMigrationService.formatColumnDefault(
                    defaultCol("g2", "RAWTOHEX(SYS_GUID())"), "SCH", "", "ORACLE", "ORACLE", oracle.sqlQuoter(), "UPPER", wNative);
            Assertions.assertEquals("RAWTOHEX(SYS_GUID())", rawToHex,
                    "Oracle -> Oracle homogeneous migration should pass through safe native default RAWTOHEX(SYS_GUID())");
        }

        @Test
        void testDm8ToDm8HomogeneousDefaults() {
            List<String> w = new ArrayList<String>();
            Assertions.assertEquals("SYSDATE", DdlMigrationService.formatColumnDefault(
                    defaultCol("d", "SYSDATE"), "SCH", "", "DM8", "DM8", dm8.sqlQuoter(), "UPPER", w));
            Assertions.assertEquals("SYS_GUID()", DdlMigrationService.formatColumnDefault(
                    defaultCol("g", "SYS_GUID()"), "SCH", "", "DM8", "DM8", dm8.sqlQuoter(), "UPPER", w));
            Assertions.assertTrue(w.isEmpty());

            List<String> wNative = new ArrayList<String>();
            String newId = DdlMigrationService.formatColumnDefault(
                    defaultCol("g2", "NEWID()"), "SCH", "", "DM8", "DM8", dm8.sqlQuoter(), "UPPER", wNative);
            Assertions.assertEquals("NEWID()", newId,
                    "DM8 -> DM8 homogeneous migration should pass through safe native default NEWID()");
        }

        @Test
        void testMysqlToMysqlHomogeneousDefaults() {
            List<String> w = new ArrayList<String>();
            Assertions.assertEquals("CURRENT_TIMESTAMP", DdlMigrationService.formatColumnDefault(
                    defaultCol("ts", "CURRENT_TIMESTAMP"), "app", "", "MYSQL", "MYSQL", mysql.sqlQuoter(), "LOWER", w));
            Assertions.assertTrue(w.isEmpty());

            // MySQL BIT(1) default b'1' / b'0'
            List<String> wBit = new ArrayList<String>();
            String bitDef = DdlMigrationService.formatColumnDefault(
                    col("flag", "bit", CanonicalType.BOOLEAN, 1, 0, 0, 0, false, "b'1'", null),
                    "app", "", "MYSQL", "MYSQL", mysql.sqlQuoter(), "LOWER", wBit);
            Assertions.assertNotNull(bitDef,
                    "MySQL -> MySQL BIT(1) default b'1' should not be dropped with warning");
        }

        @Test
        void testH2ToH2HomogeneousDefaults() {
            List<String> w = new ArrayList<String>();
            Assertions.assertEquals("CURRENT_TIMESTAMP", DdlMigrationService.formatColumnDefault(
                    defaultCol("ts", "CURRENT_TIMESTAMP"), "public", "", "H2", "H2", h2.sqlQuoter(), "LOWER", w));
            Assertions.assertEquals("TRUE", DdlMigrationService.formatColumnDefault(
                    defaultCol("b", "true"), "public", "", "H2", "H2", h2.sqlQuoter(), "LOWER", w));
            Assertions.assertTrue(w.isEmpty());

            List<String> wUuid = new ArrayList<String>();
            String uuidDef = DdlMigrationService.formatColumnDefault(
                    defaultCol("u", "RANDOM_UUID()"), "public", "", "H2", "H2", h2.sqlQuoter(), "LOWER", wUuid);
            Assertions.assertEquals("RANDOM_UUID()", uuidDef,
                    "H2 -> H2 homogeneous migration should pass through safe native default RANDOM_UUID()");
        }
    }

    // =========================================================================
    // 4. BPCHAR / CHAR / NCHAR FIXED-LENGTH FIDELITY MATRIX
    // =========================================================================
    @Nested
    @DisplayName("4. BPCHAR / CHAR / NCHAR Fixed-Length Fidelity")
    class FixedCharFidelityTests {

        @Test
        void testBpcharCharNcharAcrossAll36PairsWithLengthZeroVsPositive() {
            // Test cases: {nativeType, length, charLength, charUsed, expectedLenIfExtracted}
            Object[][] variants = new Object[][]{
                    {"bpchar", 0, 0, null, 0},
                    {"bpchar", Integer.MAX_VALUE, Integer.MAX_VALUE, null, 0},
                    {"bpchar(1)", 0, 0, null, 1},
                    {"bpchar(1)", 1, 1, null, 1},
                    {"bpchar(10)", 0, 0, null, 10},
                    {"bpchar(10)", 10, 10, null, 10},
                    {"bpchar(255)", 0, 0, null, 255},
                    {"bpchar(255)", 255, 255, null, 255},
                    {"bpchar(2000)", 0, 0, null, 2000},
                    {"bpchar(2000)", 2000, 2000, null, 2000},
                    {"bpchar(4000)", 0, 0, null, 4000},
                    {"bpchar(4000)", 4000, 4000, null, 4000},
                    {"character(16)", 0, 0, null, 16},
                    {"character(16)", 16, 16, null, 16},
                    {"char(8 byte)", 0, 0, "B", 8},
                    {"char(8 byte)", 8, 8, "B", 8},
                    {"char(8 char)", 0, 0, "C", 8},
                    {"char(8 char)", 8, 8, "C", 8},
                    {"nchar(10)", 0, 0, "C", 10},
                    {"nchar(10)", 10, 10, "C", 10}
            };

            List<String> lengthExtractionFailures = new ArrayList<String>();

            for (String src : ALL_DIALECTS) {
                for (String tgt : ALL_DIALECTS) {
                    boolean srcPg = "OPENGAUSS".equals(src) || "POSTGRESQL".equals(src);
                    boolean tgtPg = "OPENGAUSS".equals(tgt) || "POSTGRESQL".equals(tgt);

                    for (Object[] v : variants) {
                        String nt = (String) v[0];
                        int len = (Integer) v[1];
                        int charLen = (Integer) v[2];
                        String charUsed = (String) v[3];
                        int expectedLen = (Integer) v[4];

                        ColumnMeta c = col("c_fix", nt, CanonicalType.STRING, len, charLen, 0, 0, true, null, null);
                        c.setCharUsed(charUsed);

                        String mapped = DdlMigrationService.mapColumnType(c, src, tgt, 1.0, false);
                        Assertions.assertNotNull(mapped);
                        Assertions.assertFalse(mapped.trim().isEmpty());

                        // 1. PG-like -> PG-like fixed-length CHAR fidelity
                        if (srcPg && tgtPg && !nt.startsWith("nchar")) {
                            if (expectedLen == 0) {
                                Assertions.assertEquals("BPCHAR", mapped, src + "->" + tgt + " " + nt);
                            } else {
                                Assertions.assertEquals("CHAR(" + expectedLen + ")", mapped, src + "->" + tgt + " " + nt);
                            }
                        }

                        // 2. When nativeType embeds explicit length like bpchar(10) / char(8 byte) / nchar(10)
                        //    and ColumnMeta.length == 0, mapColumnType should NOT silently fall back to 255!
                        if (len == 0 && charLen == 0 && expectedLen > 0 && expectedLen != 255) {
                            if (mapped.equals("VARCHAR(255)") || mapped.equals("VARCHAR2(255)") || mapped.equals("VARCHAR2(510)")) {
                                lengthExtractionFailures.add(String.format(
                                        "%s->%s nativeType='%s' (len=0,charLen=0) mapped to '%s' (fell back to default 255 instead of %d)",
                                        src, tgt, nt, mapped, expectedLen));
                            }
                        }
                    }
                }
            }

            Assertions.assertTrue(lengthExtractionFailures.isEmpty(),
                    "mapColumnType ignored embedded length in nativeType when length/charLength=0 ("
                            + lengthExtractionFailures.size() + " cases, first 5):\n"
                            + String.join("\n", lengthExtractionFailures.subList(0, Math.min(5, lengthExtractionFailures.size()))));
        }

        @Test
        void testNcharFixedLengthFidelityOnPgToPg() {
            // PG/openGauss supports NCHAR(n) as alias for CHAR(n)
            ColumnMeta nchar10 = col("c_nc", "nchar(10)", CanonicalType.STRING, 10, 10, 0, 0, true, null, null);
            String pgToPg = DdlMigrationService.mapColumnType(nchar10, "POSTGRESQL", "POSTGRESQL", 1.5, false);
            Assertions.assertEquals("CHAR(10)", pgToPg,
                    "Homogeneous PG->PG nchar(10) should preserve fixed-length CHAR(10) rather than scaling to VARCHAR(15)");
        }

        @Test
        void testBpchar4000OverflowAndIndexedCapAcrossTargets() {
            ColumnMeta bp4000 = col("c4000", "bpchar", CanonicalType.STRING, 4000, 4000, 0, 0, true, null, null);
            // Non-indexed with scale 1.5 (6000)
            Assertions.assertEquals("CLOB", DdlMigrationService.mapColumnType(bp4000, "POSTGRESQL", "ORACLE", 1.5, false));
            Assertions.assertEquals("VARCHAR2(4000)", DdlMigrationService.mapColumnType(bp4000, "POSTGRESQL", "ORACLE", 1.5, true));
            Assertions.assertEquals("VARCHAR2(6000)", DdlMigrationService.mapColumnType(bp4000, "POSTGRESQL", "DM8", 1.5, false));
            Assertions.assertEquals("TEXT", DdlMigrationService.mapColumnType(bp4000, "POSTGRESQL", "MYSQL", 1.5, false));
            Assertions.assertEquals("VARCHAR(768)", DdlMigrationService.mapColumnType(bp4000, "POSTGRESQL", "MYSQL", 1.5, true));
            Assertions.assertEquals("CHAR(4000)", DdlMigrationService.mapColumnType(bp4000, "POSTGRESQL", "OPENGAUSS", 1.5, false));
            Assertions.assertEquals("VARCHAR(6000)", DdlMigrationService.mapColumnType(bp4000, "POSTGRESQL", "H2", 1.5, false));
        }
    }

    // =========================================================================
    // 5. INDEXES, COMMENTS, AND SEQUENCES EDGE CASES
    // =========================================================================
    @Nested
    @DisplayName("5. Indexes, Comments & Sequences Edge Cases")
    class IndexCommentSequenceEdgeCasesTests {

        @Test
        void testIndexSingleCompositeUniqueDescLongNamesAndSpecialChars() {
            MetadataService.SecondaryIndexMeta single = new MetadataService.SecondaryIndexMeta("idx_single", false);
            single.addColumn("c_int", false);

            MetadataService.SecondaryIndexMeta compositeDesc = new MetadataService.SecondaryIndexMeta("idx_comp_desc", true);
            compositeDesc.addColumn("c_char", false);
            compositeDesc.addColumn("c_ts", true);

            // Two >63-char indexes sharing the exact same first 55 chars -> must not collide!
            String prefix55 = "idx_very_long_business_account_transaction_history_part";
            MetadataService.SecondaryIndexMeta long1 = new MetadataService.SecondaryIndexMeta(prefix55 + "_alpha_001", false);
            long1.addColumn("c_int", false);
            MetadataService.SecondaryIndexMeta long2 = new MetadataService.SecondaryIndexMeta(prefix55 + "_beta_002", false);
            long2.addColumn("c_char", false);

            // Special chars ($ and #)
            MetadataService.SecondaryIndexMeta special = new MetadataService.SecondaryIndexMeta("idx$special#1", false);
            special.addColumn("c_int", false);

            List<MetadataService.SecondaryIndexMeta> list = Arrays.asList(single, compositeDesc, long1, long2, special);

            for (String tgt : ALL_DIALECTS) {
                SqlQuoter q = quoterFor(tgt);
                String cp = defaultCasePolicy(tgt);
                List<String> ddls = DdlMigrationService.buildIndexDdls("tgt_sch", "orders", "mig_", list, tgt, q, cp);
                Assertions.assertEquals(5, ddls.size(), tgt);
                for (String sql : ddls) {
                    String norm = DdlMigrationService.validateAndNormalizeDdlSql(sql);
                    Assertions.assertTrue(norm.startsWith("CREATE INDEX ") || norm.startsWith("CREATE UNIQUE INDEX "),
                            "Whitelist rejected index DDL on " + tgt + ": " + sql);
                }
                // Composite unique DESC check
                Assertions.assertTrue(ddls.get(1).contains("CREATE UNIQUE INDEX "), tgt);
                Assertions.assertTrue(ddls.get(1).contains(" DESC)"), tgt + ": " + ddls.get(1));

                // Long names must be truncated to <= 60 chars and be distinct
                Assertions.assertNotEquals(ddls.get(2), ddls.get(3), "Long index collision on " + tgt);

                // Schema qualification rules
                if ("ORACLE".equals(tgt) || "DM8".equals(tgt)) {
                    Assertions.assertTrue(ddls.get(0).contains("\"TGT_SCH\".\"MIG_IDX_SINGLE\""), tgt + ": " + ddls.get(0));
                } else if ("H2".equals(tgt)) {
                    Assertions.assertTrue(ddls.get(0).startsWith("CREATE INDEX \"tgt_sch\".\"mig_idx_single\" ON \"tgt_sch\".\"orders\""), ddls.get(0));
                } else if ("MYSQL".equals(tgt)) {
                    Assertions.assertTrue(ddls.get(0).startsWith("CREATE INDEX `mig_idx_single` ON `tgt_sch`.`orders`"), ddls.get(0));
                } else {
                    Assertions.assertTrue(ddls.get(0).startsWith("CREATE INDEX \"mig_idx_single\" ON \"tgt_sch\".\"orders\""), ddls.get(0));
                }
            }
        }

        @Test
        void testChineseIndexNameExceedingPg63ByteLimit() {
            // 25 Chinese chars = 25 Java chars (< 60), but 75 UTF-8 bytes (> 63 byte PG/openGauss NAMEDATALEN!)
            String cnIdx1 = "索引_交易流水明细归档表按业务日期状态查询条件一甲";
            String cnIdx2 = "索引_交易流水明细归档表按业务日期状态查询条件一乙";
            Assertions.assertTrue(cnIdx1.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 63);

            MetadataService.SecondaryIndexMeta i1 = new MetadataService.SecondaryIndexMeta(cnIdx1, false);
            i1.addColumn("c1", false);
            MetadataService.SecondaryIndexMeta i2 = new MetadataService.SecondaryIndexMeta(cnIdx2, false);
            i2.addColumn("c2", false);

            List<String> ddls = DdlMigrationService.buildIndexDdls(
                    "public", "t1", "", Arrays.asList(i1, i2), "POSTGRESQL", opengauss.sqlQuoter(), "LOWER");
            // Extract quoted index name from CREATE INDEX "<name>" ON ...
            String name1 = ddls.get(0).substring(ddls.get(0).indexOf('"') + 1, ddls.get(0).indexOf('"', ddls.get(0).indexOf('"') + 1));
            int utf8Bytes = name1.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
            Assertions.assertTrue(utf8Bytes <= 63,
                    "PG/openGauss index name exceeds 63 UTF-8 bytes (" + utf8Bytes + " bytes): " + name1);
        }

        @Test
        void testFilterOutPkIndexesPreservesDm8NonPkIndex3355() {
            MetadataService.SecondaryIndexMeta pkByName = new MetadataService.SecondaryIndexMeta("PRIMARY", true);
            pkByName.addColumn("id", false);
            MetadataService.SecondaryIndexMeta pkByCols = new MetadataService.SecondaryIndexMeta("uk_same_as_pk", true);
            pkByCols.addColumn("ID", false);
            MetadataService.SecondaryIndexMeta nonUniqueOnPk = new MetadataService.SecondaryIndexMeta("idx_nonuniq_pk", false);
            nonUniqueOnPk.addColumn("id", false);
            MetadataService.SecondaryIndexMeta dm8Secondary = new MetadataService.SecondaryIndexMeta("INDEX33555432", true);
            dm8Secondary.addColumn("email", false);

            List<MetadataService.SecondaryIndexMeta> filtered = DdlMigrationService.filterOutPkIndexes(
                    Arrays.asList(pkByName, pkByCols, nonUniqueOnPk, dm8Secondary),
                    Collections.singleton("id"));
            Assertions.assertEquals(2, filtered.size());
            Assertions.assertEquals("idx_nonuniq_pk", filtered.get(0).getName());
            Assertions.assertEquals("INDEX33555432", filtered.get(1).getName());
        }

        @Test
        void testCommentsQuotesChineseNewlinesNullEmptyAndMysqlBackslash() {
            TableMeta t = new TableMeta();
            t.setTableName("t_comment");
            t.setComment("主表 '引号'\n第二行; -- /* $$");
            t.getColumns().addAll(Arrays.asList(
                    col("c1", "varchar", CanonicalType.STRING, 50, 50, 0, 0, true, null, "列注释 'O''Brien' 中文\n换行"),
                    col("c2", "varchar", CanonicalType.STRING, 50, 50, 0, 0, true, null, null),
                    col("c3", "varchar", CanonicalType.STRING, 50, 50, 0, 0, true, null, "   "),
                    col("c4", "varchar", CanonicalType.STRING, 50, 50, 0, 0, true, null, "Windows path C:\\data\\")
            ));

            // Oracle / DM8 / PG / openGauss COMMENT ON
            for (String tgt : Arrays.asList("ORACLE", "DM8", "OPENGAUSS", "POSTGRESQL")) {
                SqlQuoter q = quoterFor(tgt);
                String cp = defaultCasePolicy(tgt);
                String qual = q.qualifyTable("sch", "UPPER".equals(cp) ? "T_COMMENT" : "t_comment");
                List<String> comments = invokeBuildCommentDdls(qual, t, tgt, q, cp);
                Assertions.assertEquals(3, comments.size(), "Null & whitespace comments must be skipped on " + tgt);
                Assertions.assertTrue(comments.get(0).contains("''引号''"), comments.get(0));
                for (String cSql : comments) {
                    Assertions.assertTrue(DdlMigrationService.validateAndNormalizeDdlSql(cSql).startsWith("COMMENT ON "),
                            "Whitelist failed on " + tgt + ": " + cSql);
                }
            }

            // MySQL inline comment with trailing backslash: C:\data\ -> COMMENT 'Windows path C:\data\' breaks MySQL parser!
            String mysqlDdl = DdlMigrationService.buildCreateTableDdl(
                    mysql.sqlQuoter().qualifyTable("sch", "t_comment"),
                    "sch", "", t, "ORACLE", "MYSQL", mysql.sqlQuoter(), 1.0, "LOWER", true,
                    Collections.<String>emptySet(), new ArrayList<String>());
            Assertions.assertTrue(mysqlDdl.contains("COMMENT 'Windows path C:\\\\data\\\\'"),
                    "MySQL inline comment must escape backslashes so trailing '\\' does not escape the closing quote! Actual:\n" + mysqlDdl);
        }

        @Test
        void testSequenceOracleHugeMaxNegativeIncrementClampingCacheCycle() {
            // 1. Oracle 28-digit MAXVALUE = 9999999999999999999999999999
            MetadataService.SequenceObjectMeta oraHuge = new MetadataService.SequenceObjectMeta();
            oraHuge.setSequenceName("SEQ_ORDER_ID");
            oraHuge.setIncrementBy(BigDecimal.ONE);
            oraHuge.setMinValue(BigDecimal.ONE);
            oraHuge.setMaxValue(new BigDecimal("9999999999999999999999999999"));
            oraHuge.setLastNumber(new BigDecimal("1000"));
            oraHuge.setCacheSize(BigDecimal.valueOf(20));
            oraHuge.setCycle(false);

            String dmSeq = DdlMigrationService.buildCreateSequenceDdl("\"SCH\".\"SEQ_ORDER_ID\"", oraHuge, "DM8", 500);
            Assertions.assertEquals(
                    "CREATE SEQUENCE \"SCH\".\"SEQ_ORDER_ID\" INCREMENT BY 1 START WITH 1500 MINVALUE 1 NOMAXVALUE CACHE 20 NOCYCLE",
                    dmSeq);
            Assertions.assertTrue(DdlMigrationService.validateAndNormalizeDdlSql(dmSeq).startsWith("CREATE SEQUENCE "));

            String pgSeq = DdlMigrationService.buildCreateSequenceDdl("\"sch\".\"seq_order_id\"", oraHuge, "POSTGRESQL", 500);
            Assertions.assertEquals(
                    "CREATE SEQUENCE \"sch\".\"seq_order_id\" INCREMENT BY 1 START WITH 1500 MINVALUE 1 NO MAXVALUE CACHE 20 NO CYCLE",
                    pgSeq);
            Assertions.assertTrue(DdlMigrationService.validateAndNormalizeDdlSql(pgSeq).startsWith("CREATE SEQUENCE "));

            // 2. Negative increment with bounds + CYCLE + CACHE 0
            MetadataService.SequenceObjectMeta descSeq = new MetadataService.SequenceObjectMeta();
            descSeq.setSequenceName("SEQ_DESC");
            descSeq.setIncrementBy(BigDecimal.valueOf(-5));
            descSeq.setMinValue(new BigDecimal("-9999999999999999999999999999"));
            descSeq.setMaxValue(BigDecimal.valueOf(10000));
            descSeq.setLastNumber(BigDecimal.valueOf(500));
            descSeq.setCacheSize(BigDecimal.ZERO);
            descSeq.setCycle(true);

            String dmDesc = DdlMigrationService.buildCreateSequenceDdl("\"SCH\".\"SEQ_DESC\"", descSeq, "ORACLE", 0);
            Assertions.assertEquals(
                    "CREATE SEQUENCE \"SCH\".\"SEQ_DESC\" INCREMENT BY -5 START WITH 500 MINVALUE -9223372036854775807 MAXVALUE 10000 NOCACHE CYCLE",
                    dmDesc);
            String pgDesc = DdlMigrationService.buildCreateSequenceDdl("\"sch\".\"seq_desc\"", descSeq, "OPENGAUSS", 0);
            Assertions.assertEquals(
                    "CREATE SEQUENCE \"sch\".\"seq_desc\" INCREMENT BY -5 START WITH 500 MINVALUE -9223372036854775807 MAXVALUE 10000 CACHE 1 CYCLE",
                    pgDesc);

            // 3. Huge lastNumber > Long.MAX_VALUE clamped to Long.MAX_VALUE
            MetadataService.SequenceObjectMeta hugeLast = new MetadataService.SequenceObjectMeta();
            hugeLast.setSequenceName("SEQ_HUGE_LAST");
            hugeLast.setIncrementBy(BigDecimal.ONE);
            hugeLast.setLastNumber(new BigDecimal("99999999999999999999999999"));
            String pgHugeLast = DdlMigrationService.buildCreateSequenceDdl("\"sch\".\"seq_huge_last\"", hugeLast, "POSTGRESQL", 10);
            Assertions.assertTrue(pgHugeLast.contains("START WITH " + Long.MAX_VALUE), pgHugeLast);

            // 4. Huge cacheSize > Long.MAX_VALUE (BigDecimal.longValue() truncation overflow check!)
            MetadataService.SequenceObjectMeta hugeCache = new MetadataService.SequenceObjectMeta();
            hugeCache.setSequenceName("SEQ_HUGE_CACHE");
            hugeCache.setIncrementBy(BigDecimal.ONE);
            hugeCache.setLastNumber(BigDecimal.ONE);
            // 2^64 - 1 = 18446744073709551615 -> longValue() overflows to -1L!
            hugeCache.setCacheSize(new BigDecimal("18446744073709551615"));
            String pgHugeCache = DdlMigrationService.buildCreateSequenceDdl("\"sch\".\"seq_huge_cache\"", hugeCache, "POSTGRESQL", 0);
            // Also 2^63 + 5 = 9223372036854775813 -> longValue() is negative; 2^64 + 100 -> wraps to 100!
            hugeCache.setCacheSize(new BigDecimal("18446744073709551716")); // 2^64 + 100
            String pgWrapCache = DdlMigrationService.buildCreateSequenceDdl("\"sch\".\"seq_huge_cache\"", hugeCache, "POSTGRESQL", 0);
            Assertions.assertFalse(pgWrapCache.contains("CACHE 100 "),
                    "cacheSize exceeding Long.MAX_VALUE should clamp safely instead of wrapping modulo 2^64! Actual: " + pgWrapCache);
        }
    }

    // =========================================================================
    // 6. REAL IN-MEMORY H2 EXECUTION TESTS (MODE=PostgreSQL AND MODE=Oracle)
    // =========================================================================
    @Nested
    @DisplayName("6. Real In-Memory H2 Execution Tests (MODE=PostgreSQL & MODE=Oracle)")
    class RealH2ExecutionTests {

        @Test
        void testExecuteGeneratedDdlOnRealH2PostgresqlMode() throws Exception {
            String url = "jdbc:h2:mem:ddl_exec_pg_" + System.nanoTime() + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE";
            try (Connection conn = DriverManager.getConnection(url, "sa", "");
                 Statement st = conn.createStatement()) {

                st.execute("CREATE SCHEMA \"tgt_sch\"");

                // 1. Sequence DDL (Oracle huge maxValue -> PG/H2)
                MetadataService.SequenceObjectMeta seqMeta = new MetadataService.SequenceObjectMeta();
                seqMeta.setSequenceName("seq_acct_id");
                seqMeta.setIncrementBy(BigDecimal.ONE);
                seqMeta.setMinValue(BigDecimal.ONE);
                seqMeta.setMaxValue(new BigDecimal("9999999999999999999999999999"));
                seqMeta.setLastNumber(BigDecimal.valueOf(100));
                seqMeta.setCacheSize(BigDecimal.valueOf(20));
                seqMeta.setCycle(false);

                String seqDdl = DdlMigrationService.buildCreateSequenceDdl(
                        opengauss.sqlQuoter().qualifyTable("tgt_sch", "seq_acct_id"), seqMeta, "POSTGRESQL", 10);
                DdlMigrationService.validateAndNormalizeDdlSql(seqDdl);
                st.execute(seqDdl);

                // 2. Descending Sequence DDL with minValue/maxValue
                MetadataService.SequenceObjectMeta descSeqMeta = new MetadataService.SequenceObjectMeta();
                descSeqMeta.setSequenceName("seq_desc_ok");
                descSeqMeta.setIncrementBy(BigDecimal.valueOf(-1));
                descSeqMeta.setMinValue(BigDecimal.ONE);
                descSeqMeta.setMaxValue(BigDecimal.valueOf(1000));
                descSeqMeta.setLastNumber(BigDecimal.valueOf(500));
                descSeqMeta.setCacheSize(BigDecimal.ONE);
                descSeqMeta.setCycle(false);
                String descSeqDdl = DdlMigrationService.buildCreateSequenceDdl(
                        opengauss.sqlQuoter().qualifyTable("tgt_sch", "seq_desc_ok"), descSeqMeta, "POSTGRESQL", 0);
                st.execute(descSeqDdl);

                // 3. Comprehensive Table DDL (PG/GaussDB -> POSTGRESQL target, executed in H2 MODE=PostgreSQL)
                TableMeta table = new TableMeta();
                table.setSchema("src_sch");
                table.setTableName("acct_exec");
                table.setComment("Account table '测试'");
                table.getColumns().addAll(Arrays.asList(
                        col("id", "int8", CanonicalType.BIGINT, 0, 0, 19, 0, false, "nextval('src_sch.seq_acct_id'::regclass)", "PK"),
                        col("ccy_nbr", "bpchar", CanonicalType.STRING, 3, 3, 0, 0, false, "NULL::bpchar", "Currency"),
                        col("act_name", "character varying", CanonicalType.STRING, 128, 128, 0, 0, false, "' '::character varying", "Name"),
                        col("tag", "varchar", CanonicalType.STRING, 64, 64, 0, 0, true, "'a::b''c'::character varying", "Tag"),
                        col("neg_cnt", "int4", CanonicalType.INT, 0, 0, 10, 0, false, "(-42)::integer", null),
                        col("amt", "numeric", CanonicalType.DECIMAL, 0, 0, 18, 2, false, "(-3.14)::numeric(10,2)", null),
                        col("active", "bool", CanonicalType.BOOLEAN, 0, 0, 0, 0, false, "true::boolean", null),
                        col("biz_date", "date", CanonicalType.DATE, 0, 0, 0, 0, true, "'2025-05-01'::date", null),
                        col("biz_time", "time", CanonicalType.TIME, 0, 0, 0, 0, true, "'08:30:00'::time without time zone", null),
                        col("created_at", "timestamp", CanonicalType.TIMESTAMP, 0, 0, 0, 0, false, "pg_systimestamp()", null),
                        col("updated_tz", "timestamp(6) with time zone", CanonicalType.TIMESTAMPTZ, 0, 0, 0, 0, true, null, null),
                        col("raw_bin", "bytea", CanonicalType.BLOB, 0, 0, 0, 0, true, null, null),
                        col("memo", "text", CanonicalType.TEXT, 0, 0, 0, 0, true, "''::text", null),
                        col("tiny_n", "tinyint", CanonicalType.TINYINT, 0, 0, 3, 0, true, "1", null),
                        col("small_n", "smallint", CanonicalType.SMALLINT, 0, 0, 5, 0, true, "2", null),
                        col("flt_n", "real", CanonicalType.FLOAT, 0, 0, 0, 0, true, "1.5", null),
                        col("dbl_n", "double precision", CanonicalType.DOUBLE, 0, 0, 0, 0, true, "2.5::double precision", null),
                        col("uid", "uuid", CanonicalType.STRING, 36, 36, 0, 0, true, null, null),
                        col("iv_ym", "interval year to month", CanonicalType.STRING, 0, 0, 0, 0, true, null, null),
                        col("iv_ds", "interval day to second", CanonicalType.STRING, 0, 0, 0, 0, true, null, null)
                ));
                table.getPrimaryKeys().add("id");

                List<String> warnings = new ArrayList<String>();
                String qualified = opengauss.sqlQuoter().qualifyTable("tgt_sch", "acct_exec");
                String createTableDdl = DdlMigrationService.buildCreateTableDdl(
                        qualified, "tgt_sch", "", table, "OPENGAUSS", "POSTGRESQL",
                        opengauss.sqlQuoter(), 1.5, "LOWER", true, Collections.singleton("id"), warnings);

                Assertions.assertTrue(warnings.isEmpty(), "Unexpected warnings: " + warnings);
                DdlMigrationService.validateAndNormalizeDdlSql(createTableDdl);
                st.execute(createTableDdl);

                // 4. Execute COMMENT ON DDLs on H2
                List<String> comments = invokeBuildCommentDdls(qualified, table, "POSTGRESQL", opengauss.sqlQuoter(), "LOWER");
                Assertions.assertFalse(comments.isEmpty());
                for (String cSql : comments) {
                    st.execute(cSql);
                }

                // 5. Execute CREATE INDEX DDLs (single, composite unique DESC, long >60-char name)
                MetadataService.SecondaryIndexMeta idx1 = new MetadataService.SecondaryIndexMeta("idx_acct_ccy", false);
                idx1.addColumn("ccy_nbr", false);
                MetadataService.SecondaryIndexMeta idx2 = new MetadataService.SecondaryIndexMeta("uk_acct_name_ts", true);
                idx2.addColumn("act_name", false);
                idx2.addColumn("created_at", true);
                MetadataService.SecondaryIndexMeta idxLong = new MetadataService.SecondaryIndexMeta(
                        "idx_extremely_long_secondary_index_name_exceeding_sixty_characters_check_001", false);
                idxLong.addColumn("neg_cnt", false);

                List<String> idxDdls = DdlMigrationService.buildIndexDdls(
                        "tgt_sch", "acct_exec", "", Arrays.asList(idx1, idx2, idxLong),
                        "POSTGRESQL", opengauss.sqlQuoter(), "LOWER");
                for (String iSql : idxDdls) {
                    DdlMigrationService.validateAndNormalizeDdlSql(iSql);
                    st.execute(iSql);
                }

                // 6. Actually INSERT relying on generated defaults & sequence nextval, then verify values!
                st.execute("INSERT INTO \"tgt_sch\".\"acct_exec\" (\"ccy_nbr\") VALUES ('USD')");
                try (ResultSet rs = st.executeQuery(
                        "SELECT \"id\", \"ccy_nbr\", \"act_name\", \"tag\", \"neg_cnt\", \"amt\", \"active\", \"memo\" "
                                + "FROM \"tgt_sch\".\"acct_exec\"")) {
                    Assertions.assertTrue(rs.next());
                    Assertions.assertEquals(110L, rs.getLong(1));
                    Assertions.assertEquals("USD", rs.getString(2));
                    Assertions.assertEquals(" ", rs.getString(3));
                    Assertions.assertEquals("a::b'c", rs.getString(4));
                    Assertions.assertEquals(-42, rs.getInt(5));
                    Assertions.assertEquals(0, new BigDecimal("-3.14").compareTo(rs.getBigDecimal(6)));
                    Assertions.assertTrue(rs.getBoolean(7));
                    Assertions.assertEquals("", rs.getString(8));
                }
            }
        }

        @Test
        void testExecuteDescendingSequenceWithNoMaxvalueOnRealH2PostgresqlMode() throws Exception {
            // Real bug probe: descending sequence (incrementBy = -1) with maxValue = null (or Oracle huge max)
            // and lastNumber = 1 -> buildCreateSequenceDdl generates:
            //   CREATE SEQUENCE ... INCREMENT BY -1 START WITH 1 NO MINVALUE NO MAXVALUE ...
            // In PostgreSQL / H2, default MAXVALUE for descending sequence with NO MAXVALUE is -1,
            // so START WITH 1 > MAXVALUE (-1) FAILS at execution time!
            String url = "jdbc:h2:mem:ddl_exec_pg_desc_" + System.nanoTime() + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE";
            try (Connection conn = DriverManager.getConnection(url, "sa", "");
                 Statement st = conn.createStatement()) {
                st.execute("CREATE SCHEMA \"tgt_sch\"");

                MetadataService.SequenceObjectMeta descNoMax = new MetadataService.SequenceObjectMeta();
                descNoMax.setSequenceName("seq_desc_nomax");
                descNoMax.setIncrementBy(BigDecimal.valueOf(-1));
                descNoMax.setMinValue(null);
                descNoMax.setMaxValue(new BigDecimal("9999999999999999999999999999"));
                descNoMax.setLastNumber(BigDecimal.valueOf(100));
                descNoMax.setCacheSize(BigDecimal.ONE);
                descNoMax.setCycle(false);

                String seqDdl = DdlMigrationService.buildCreateSequenceDdl(
                        opengauss.sqlQuoter().qualifyTable("tgt_sch", "seq_desc_nomax"), descNoMax, "POSTGRESQL", 0);
                // Execute against real H2 PostgreSQL mode!
                st.execute(seqDdl);
            }
        }

        @Test
        void testExecuteGeneratedDdlOnRealH2OracleMode() throws Exception {
            String url = "jdbc:h2:mem:ddl_exec_ora_" + System.nanoTime() + ";MODE=Oracle";
            try (Connection conn = DriverManager.getConnection(url, "sa", "");
                 Statement st = conn.createStatement()) {

                st.execute("CREATE SCHEMA \"TGT_SCH\"");

                // 1. Sequence DDL for ORACLE target
                MetadataService.SequenceObjectMeta seqMeta = new MetadataService.SequenceObjectMeta();
                seqMeta.setSequenceName("SEQ_ORA_ID");
                seqMeta.setIncrementBy(BigDecimal.ONE);
                seqMeta.setMinValue(BigDecimal.ONE);
                seqMeta.setMaxValue(new BigDecimal("9999999999999999999999999999"));
                seqMeta.setLastNumber(BigDecimal.valueOf(200));
                seqMeta.setCacheSize(BigDecimal.valueOf(20));
                seqMeta.setCycle(false);

                String seqDdl = DdlMigrationService.buildCreateSequenceDdl(
                        oracle.sqlQuoter().qualifyTable("tgt_sch", "SEQ_ORA_ID"), seqMeta, "ORACLE", 0);
                DdlMigrationService.validateAndNormalizeDdlSql(seqDdl);
                st.execute(seqDdl);

                // 2. Table DDL (PG/openGauss -> ORACLE target, executed in H2 MODE=Oracle)
                TableMeta table = new TableMeta();
                table.setSchema("src_sch");
                table.setTableName("ora_exec_tbl");
                table.setComment("Oracle mode table '中文'");
                table.getColumns().addAll(Arrays.asList(
                        col("id", "int8", CanonicalType.BIGINT, 0, 0, 19, 0, false, "nextval('src_sch.seq_ora_id'::regclass)", "PK"),
                        col("code", "bpchar", CanonicalType.STRING, 8, 8, 0, 0, false, "'USD'::bpchar", "Code"),
                        col("name", "varchar", CanonicalType.STRING, 64, 64, 0, 0, false, "'it''s::ok'::character varying", "Name"),
                        col("flag", "bool", CanonicalType.BOOLEAN, 0, 0, 0, 0, false, "true::boolean", "Flag"),
                        col("cnt", "int4", CanonicalType.INT, 0, 0, 10, 0, false, "(-7)::integer", null),
                        col("amt", "numeric", CanonicalType.DECIMAL, 0, 0, 18, 2, false, "0.00::numeric(18,2)", null),
                        col("biz_date", "date", CanonicalType.DATE, 0, 0, 0, 0, true, "'2025-05-01'::date", null),
                        col("biz_time", "time", CanonicalType.TIME, 0, 0, 0, 0, true, "'09:15:00'::time", null),
                        col("created_at", "timestamp", CanonicalType.TIMESTAMP, 0, 0, 0, 0, false, "sysdate::timestamp", null),
                        col("updated_tz", "timestamp(6) with time zone", CanonicalType.TIMESTAMPTZ, 0, 0, 0, 0, true, null, null),
                        col("flt_v", "binary_float", CanonicalType.FLOAT, 0, 0, 0, 0, true, null, null),
                        col("dbl_v", "binary_double", CanonicalType.DOUBLE, 0, 0, 0, 0, true, null, null),
                        col("payload", "clob", CanonicalType.TEXT, 0, 0, 0, 0, true, null, null),
                        col("raw_data", "blob", CanonicalType.BLOB, 0, 0, 0, 0, true, null, null),
                        col("uid", "uuid", CanonicalType.STRING, 36, 36, 0, 0, true, null, null)
                ));
                table.getPrimaryKeys().add("id");

                List<String> warnings = new ArrayList<String>();
                String qualified = oracle.sqlQuoter().qualifyTable("tgt_sch", "ORA_EXEC_TBL");
                String createTableDdl = DdlMigrationService.buildCreateTableDdl(
                        qualified, "tgt_sch", "", table, "OPENGAUSS", "ORACLE",
                        oracle.sqlQuoter(), 1.5, "UPPER", true, Collections.singleton("id"), warnings);

                Assertions.assertTrue(warnings.isEmpty(), "Unexpected warnings: " + warnings);
                DdlMigrationService.validateAndNormalizeDdlSql(createTableDdl);
                st.execute(createTableDdl);

                // 3. Execute COMMENT ON DDLs on H2 Oracle mode
                List<String> comments = invokeBuildCommentDdls(qualified, table, "ORACLE", oracle.sqlQuoter(), "UPPER");
                for (String cSql : comments) {
                    st.execute(cSql);
                }

                // 4. Execute CREATE INDEX DDLs on H2 Oracle mode
                MetadataService.SecondaryIndexMeta idx1 = new MetadataService.SecondaryIndexMeta("IDX_ORA_CODE", false);
                idx1.addColumn("code", false);
                MetadataService.SecondaryIndexMeta idx2 = new MetadataService.SecondaryIndexMeta("UK_ORA_NAME_CNT", true);
                idx2.addColumn("name", false);
                idx2.addColumn("cnt", true);
                List<String> idxDdls = DdlMigrationService.buildIndexDdls(
                        "tgt_sch", "ORA_EXEC_TBL", "", Arrays.asList(idx1, idx2),
                        "ORACLE", oracle.sqlQuoter(), "UPPER");
                for (String iSql : idxDdls) {
                    DdlMigrationService.validateAndNormalizeDdlSql(iSql);
                    st.execute(iSql);
                }

                // 5. INSERT relying on defaults + .NEXTVAL sequence
                st.execute("INSERT INTO \"TGT_SCH\".\"ORA_EXEC_TBL\" (\"PAYLOAD\") VALUES ('hello oracle mode')");
                try (ResultSet rs = st.executeQuery(
                        "SELECT \"ID\", \"CODE\", \"NAME\", \"FLAG\", \"CNT\", \"AMT\", \"BIZ_TIME\" "
                                + "FROM \"TGT_SCH\".\"ORA_EXEC_TBL\"")) {
                    Assertions.assertTrue(rs.next());
                    Assertions.assertEquals(200L, rs.getLong(1));
                    Assertions.assertEquals("USD", rs.getString(2));
                    Assertions.assertEquals("it's::ok", rs.getString(3));
                    Assertions.assertEquals(1, rs.getInt(4));
                    Assertions.assertEquals(-7, rs.getInt(5));
                    Assertions.assertEquals(0, BigDecimal.ZERO.compareTo(rs.getBigDecimal(6)));
                    Assertions.assertEquals("09:15:00", rs.getString(7));
                }
            }
        }

        @Test
        void testExecuteH2TargetDdlOnH2PostgresqlMode() throws Exception {
            // H2Dialect's own default URL uses MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE.
            // Executing H2 target DDL generated by DdlMigrationService on real H2 MODE=PostgreSQL!
            TableMeta table = buildRichAllTypesTable();
            Set<String> keyOrIdx = new HashSet<String>(Arrays.asList("id", "c_int", "c_wide_idx"));
            String url = "jdbc:h2:mem:ddl_h2_pg_" + System.nanoTime() + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE";
            try (Connection conn = DriverManager.getConnection(url, "sa", "");
                 Statement st = conn.createStatement()) {
                st.execute("CREATE SCHEMA \"tgt_sch\"");
                List<String> warnings = new ArrayList<String>();
                String qual = h2.sqlQuoter().qualifyTable("tgt_sch", "all_types_tbl");
                String ddl = DdlMigrationService.buildCreateTableDdl(
                        qual, "tgt_sch", "", table, "POSTGRESQL", "H2",
                        h2.sqlQuoter(), 1.5, "LOWER", true, keyOrIdx, warnings);
                DdlMigrationService.validateAndNormalizeDdlSql(ddl);
                st.execute(ddl);
            }
        }

        @Test
        void testExecuteH2TargetDdlOnH2OracleMode() throws Exception {
            TableMeta table = buildRichAllTypesTable();
            Set<String> keyOrIdx = new HashSet<String>(Arrays.asList("id", "c_int", "c_wide_idx"));
            String url = "jdbc:h2:mem:ddl_h2_ora_" + System.nanoTime() + ";MODE=Oracle";
            try (Connection conn = DriverManager.getConnection(url, "sa", "");
                 Statement st = conn.createStatement()) {
                st.execute("CREATE SCHEMA \"tgt_sch\"");
                List<String> warnings = new ArrayList<String>();
                String qual = h2.sqlQuoter().qualifyTable("tgt_sch", "all_types_tbl");
                String ddl = DdlMigrationService.buildCreateTableDdl(
                        qual, "tgt_sch", "", table, "POSTGRESQL", "H2",
                        h2.sqlQuoter(), 1.5, "LOWER", true, keyOrIdx, warnings);
                DdlMigrationService.validateAndNormalizeDdlSql(ddl);
                st.execute(ddl);
            }
        }

        @Test
        void testExecuteH2TargetDdlOnDefaultRegularH2Mode() throws Exception {
            // Regular H2 mode (no compatibility mode): verify whether H2 target DDL runs cleanly!
            TableMeta table = buildRichAllTypesTable();
            Set<String> keyOrIdx = new HashSet<String>(Arrays.asList("id", "c_int", "c_wide_idx"));
            String url = "jdbc:h2:mem:ddl_h2_reg_" + System.nanoTime();
            try (Connection conn = DriverManager.getConnection(url, "sa", "");
                 Statement st = conn.createStatement()) {
                st.execute("CREATE SCHEMA \"tgt_sch\"");
                List<String> warnings = new ArrayList<String>();
                String qual = h2.sqlQuoter().qualifyTable("tgt_sch", "all_types_tbl");
                String ddl = DdlMigrationService.buildCreateTableDdl(
                        qual, "tgt_sch", "", table, "POSTGRESQL", "H2",
                        h2.sqlQuoter(), 1.5, "LOWER", true, keyOrIdx, warnings);
                DdlMigrationService.validateAndNormalizeDdlSql(ddl);
                st.execute(ddl);
            }
        }
        @Test
        void testExecuteMysqlTargetDdlOnH2MysqlMode() throws Exception {
            // Sanity check: execute generated MySQL DDL on H2 MODE=MySQL
            TableMeta t = new TableMeta();
            t.setSchema("app_db");
            t.setTableName("orders_my");
            t.setComment("MySQL order table 'ok'");
            t.getColumns().addAll(Arrays.asList(
                    col("id", "bigint", CanonicalType.BIGINT, 0, 0, 19, 0, false, null, "ID"),
                    col("code", "bpchar", CanonicalType.STRING, 8, 8, 0, 0, false, "'CNY'::bpchar", "Code"),
                    col("name", "varchar", CanonicalType.STRING, 64, 64, 0, 0, false, "'a::b'::character varying", "Name"),
                    col("amt", "numeric", CanonicalType.DECIMAL, 0, 0, 18, 2, false, "0.00::numeric(18,2)", null),
                    col("active", "bool", CanonicalType.BOOLEAN, 0, 0, 0, 0, false, "true::boolean", null),
                    col("biz_date", "date", CanonicalType.DATE, 0, 0, 0, 0, true, "'2025-05-01'::date", null),
                    col("created_at", "timestamp", CanonicalType.TIMESTAMP, 0, 0, 0, 0, false, "now()", null),
                    col("payload", "text", CanonicalType.TEXT, 0, 0, 0, 0, true, null, null),
                    col("raw_bin", "varbinary", CanonicalType.BYTES, 32, 0, 0, 0, true, null, null),
                    col("meta_json", "jsonb", CanonicalType.TEXT, 0, 0, 0, 0, true, null, null)
            ));
            t.getPrimaryKeys().add("id");

            String url = "jdbc:h2:mem:ddl_h2_mysql_" + System.nanoTime() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE";
            try (Connection conn = DriverManager.getConnection(url, "sa", "");
                 Statement st = conn.createStatement()) {
                st.execute("CREATE SCHEMA `app_db`");
                List<String> warnings = new ArrayList<String>();
                String qual = mysql.sqlQuoter().qualifyTable("app_db", "orders_my");
                String ddl = DdlMigrationService.buildCreateTableDdl(
                        qual, "app_db", "", t, "POSTGRESQL", "MYSQL",
                        mysql.sqlQuoter(), 1.5, "LOWER", true, Collections.singleton("id"), warnings);
                Assertions.assertTrue(warnings.isEmpty(), "Warnings: " + warnings);
                DdlMigrationService.validateAndNormalizeDdlSql(ddl);
                st.execute(ddl);

                // Secondary index on MySQL
                MetadataService.SecondaryIndexMeta idx = new MetadataService.SecondaryIndexMeta("idx_my_code", false);
                idx.addColumn("code", false);
                List<String> idxDdls = DdlMigrationService.buildIndexDdls(
                        "app_db", "orders_my", "", Collections.singletonList(idx), "MYSQL", mysql.sqlQuoter(), "LOWER");
                for (String iSql : idxDdls) {
                    st.execute(iSql);
                }

                st.execute("INSERT INTO `app_db`.`orders_my` (`id`) VALUES (1)");
                try (ResultSet rs = st.executeQuery("SELECT `code`, `name`, `active` FROM `app_db`.`orders_my` WHERE `id` = 1")) {
                    Assertions.assertTrue(rs.next());
                    Assertions.assertEquals("CNY", rs.getString(1));
                    Assertions.assertEquals("a::b", rs.getString(2));
                    Assertions.assertEquals(1, rs.getInt(3));
                }
            }
        }
    }
}
