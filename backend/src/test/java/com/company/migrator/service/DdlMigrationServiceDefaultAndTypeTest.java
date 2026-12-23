package com.company.migrator.service;

import com.company.migrator.common.BizException;
import com.company.migrator.spi.SqlQuoter;
import com.company.migrator.spi.impl.dm.Dm8Dialect;
import com.company.migrator.spi.impl.mysql.MySqlDialect;
import com.company.migrator.spi.impl.opengauss.OpenGaussDialect;
import com.company.migrator.spi.impl.oracle.OracleDialect;
import com.company.migrator.spi.model.CanonicalType;
import com.company.migrator.spi.model.ColumnMeta;
import com.company.migrator.spi.model.TableMeta;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

public class DdlMigrationServiceDefaultAndTypeTest {

    private final OpenGaussDialect og = new OpenGaussDialect();
    private final Dm8Dialect dm8 = new Dm8Dialect();
    private final OracleDialect oracle = new OracleDialect();
    private final MySqlDialect mysql = new MySqlDialect();

    private static ColumnMeta col(String name, String nativeType, CanonicalType canonicalType,
                                  int length, int charLength, boolean nullable, String defaultValue) {
        ColumnMeta c = new ColumnMeta();
        c.setName(name);
        c.setNativeType(nativeType);
        c.setCanonicalType(canonicalType);
        c.setLength(length);
        c.setCharLength(charLength);
        c.setNullable(nullable);
        c.setDefaultValue(defaultValue);
        return c;
    }

    private SqlQuoter quoterFor(String dbType) {
        if ("DM8".equalsIgnoreCase(dbType)) {
            return dm8.sqlQuoter();
        }
        if ("ORACLE".equalsIgnoreCase(dbType)) {
            return oracle.sqlQuoter();
        }
        if ("MYSQL".equalsIgnoreCase(dbType)) {
            return mysql.sqlQuoter();
        }
        return og.sqlQuoter();
    }

    private static ColumnMeta defaultCol(String name, String defaultValue) {
        ColumnMeta c = new ColumnMeta();
        c.setName(name);
        c.setDefaultValue(defaultValue);
        return c;
    }

    @Test
    void testUserRealWorldGaussDbColumnsEndToEnd() {
        // Real case 1: "ccy_nbr" BPCHAR(3) DEFAULT NULL::bpchar NOT NULL
        // MetadataService.readPgColumnBatch produces nativeType="bpchar", length=3, charLength=3,
        // jdbcType=Types.CHAR, canonicalType=STRING, nullable=false, defaultValue="NULL::bpchar"
        ColumnMeta ccyNbr = col("ccy_nbr", "bpchar", CanonicalType.STRING, 3, 3, false, "NULL::bpchar");
        ccyNbr.setJdbcType(Types.CHAR);
        ccyNbr.setPrecision(3);

        // Real case 2: "act_name" VARCHAR(128) DEFAULT ' '::character varying NOT NULL
        // MetadataService.readPgColumnBatch produces nativeType="varchar", length=128, charLength=128,
        // jdbcType=Types.VARCHAR, canonicalType=STRING, nullable=false, defaultValue="' '::character varying"
        ColumnMeta actName = col("act_name", "varchar", CanonicalType.STRING, 128, 128, false, "' '::character varying");
        actName.setJdbcType(Types.VARCHAR);
        actName.setPrecision(128);

        TableMeta table = new TableMeta();
        table.setSchema("src_sch");
        table.setTableName("acct_info");
        table.getColumns().addAll(Arrays.asList(ccyNbr, actName));
        table.getPrimaryKeys().add("ccy_nbr");

        List<String> warnings = new ArrayList<String>();
        String qualifiedTgt = og.sqlQuoter().qualifyTable("tgt_sch", "acct_info");
        String ddl = DdlMigrationService.buildCreateTableDdl(
                qualifiedTgt, "tgt_sch", "", table,
                "GAUSSDB", "GAUSSDB", og.sqlQuoter(), 1.5, "LOWER", true,
                new HashSet<String>(Collections.singletonList("ccy_nbr")), warnings);

        Assertions.assertTrue(warnings.isEmpty(), "Expected no warnings, got: " + warnings);
        // ccy_nbr -> CHAR(3) NOT NULL without DEFAULT
        Assertions.assertTrue(ddl.contains("\"ccy_nbr\" CHAR(3) NOT NULL,"), "Actual DDL:\n" + ddl);
        Assertions.assertFalse(ddl.contains("NULL::bpchar"), "Actual DDL:\n" + ddl);
        // act_name -> VARCHAR(192) DEFAULT ' ' NOT NULL
        Assertions.assertTrue(ddl.contains("\"act_name\" VARCHAR(192) DEFAULT ' ' NOT NULL,"), "Actual DDL:\n" + ddl);
        // Must pass DDL execution whitelist validation
        String normalized = DdlMigrationService.validateAndNormalizeDdlSql(ddl);
        Assertions.assertTrue(normalized.startsWith("CREATE TABLE "));
    }

    @Test
    void testNullCastVariantsSilentlyOmittedInHomogeneousAndHeterogeneous() {
        List<String> nullExprs = Arrays.asList(
                "NULL",
                "null",
                "NULL::character varying",
                "NULL::character varying(128)",
                "NULL::bpchar",
                "NULL::bpchar(3)",
                "NULL::numeric(10,2)",
                "NULL::timestamp without time zone",
                "NULL::timestamp(6) with time zone",
                "((NULL)::bpchar)",
                "((null)::pg_catalog.bpchar)",
                "((null)::pg_catalog.character varying)",
                "NULL::pg_catalog.timestamp without time zone",
                "NULL::bpchar(3 char)",
                "Null::text[]"
        );

        String[][] dbPairs = new String[][]{
                {"GAUSSDB", "GAUSSDB"},
                {"OPENGAUSS", "OPENGAUSS"},
                {"POSTGRESQL", "POSTGRESQL"},
                {"OPENGAUSS", "DM8"},
                {"OPENGAUSS", "MYSQL"},
                {"OPENGAUSS", "ORACLE"}
        };

        for (String[] pair : dbPairs) {
            String srcDb = pair[0];
            String tgtDb = pair[1];
            SqlQuoter quoter = quoterFor(tgtDb);
            String casePolicy = ("DM8".equals(tgtDb) || "ORACLE".equals(tgtDb)) ? "UPPER" : "LOWER";
            for (String expr : nullExprs) {
                List<String> warnings = new ArrayList<String>();
                String res = DdlMigrationService.formatColumnDefault(
                        defaultCol("c_null", expr), "tgt_sch", "", srcDb, tgtDb, quoter, casePolicy, warnings);
                Assertions.assertNull(res, "Expected null for " + expr + " (" + srcDb + "->" + tgtDb + ")");
                Assertions.assertTrue(warnings.isEmpty(),
                        "Expected empty warnings for " + expr + " (" + srcDb + "->" + tgtDb + "), got: " + warnings);
            }
        }
    }

    @Test
    void testPgTypeCastStrippingAndLiterals() {
        List<String> warnings = new ArrayList<String>();

        // String literals containing ::, escaped quotes '', spaces, empty string, nested parens & chained casts
        Assertions.assertEquals("'a::b'",
                DdlMigrationService.formatColumnDefault(defaultCol("c1", "'a::b'::character varying"),
                        "tgt", "", "OPENGAUSS", "OPENGAUSS", og.sqlQuoter(), "LOWER", warnings));
        Assertions.assertEquals("'it''s::ok'",
                DdlMigrationService.formatColumnDefault(defaultCol("c2", "'it''s::ok'::character varying"),
                        "tgt", "", "OPENGAUSS", "DM8", dm8.sqlQuoter(), "UPPER", warnings));
        Assertions.assertEquals("' '",
                DdlMigrationService.formatColumnDefault(defaultCol("c3", "' '::character varying"),
                        "tgt", "", "GAUSSDB", "GAUSSDB", og.sqlQuoter(), "LOWER", warnings));
        Assertions.assertEquals("''",
                DdlMigrationService.formatColumnDefault(defaultCol("c4", "''::bpchar"),
                        "tgt", "", "OPENGAUSS", "OPENGAUSS", og.sqlQuoter(), "LOWER", warnings));
        Assertions.assertEquals("'N'",
                DdlMigrationService.formatColumnDefault(defaultCol("c5", "('N'::bpchar)"),
                        "tgt", "", "OPENGAUSS", "DM8", dm8.sqlQuoter(), "UPPER", warnings));
        Assertions.assertEquals("'X'",
                DdlMigrationService.formatColumnDefault(defaultCol("c6", "(('X'::bpchar)::character varying)"),
                        "tgt", "", "OPENGAUSS", "DM8", dm8.sqlQuoter(), "UPPER", warnings));
        Assertions.assertEquals("'abc'",
                DdlMigrationService.formatColumnDefault(defaultCol("c7", "'abc'::varchar2(10 byte)"),
                        "tgt", "", "GAUSSDB", "GAUSSDB", og.sqlQuoter(), "LOWER", warnings));
        Assertions.assertEquals("'x'",
                DdlMigrationService.formatColumnDefault(defaultCol("c8", "'x'::character(3 char)"),
                        "tgt", "", "OPENGAUSS", "DM8", dm8.sqlQuoter(), "UPPER", warnings));

        // Numeric casts
        Assertions.assertEquals("0",
                DdlMigrationService.formatColumnDefault(defaultCol("n1", "0::numeric"),
                        "tgt", "", "OPENGAUSS", "DM8", dm8.sqlQuoter(), "UPPER", warnings));
        Assertions.assertEquals("-1",
                DdlMigrationService.formatColumnDefault(defaultCol("n2", "(-1)::integer"),
                        "tgt", "", "OPENGAUSS", "OPENGAUSS", og.sqlQuoter(), "LOWER", warnings));
        Assertions.assertEquals("0.00",
                DdlMigrationService.formatColumnDefault(defaultCol("n3", "0.00::numeric(18,2)"),
                        "tgt", "", "OPENGAUSS", "MYSQL", mysql.sqlQuoter(), "LOWER", warnings));
        Assertions.assertEquals("0",
                DdlMigrationService.formatColumnDefault(defaultCol("n4", "'0'::numeric"),
                        "tgt", "", "OPENGAUSS", "DM8", dm8.sqlQuoter(), "UPPER", warnings));

        // Boolean casts
        Assertions.assertEquals("TRUE",
                DdlMigrationService.formatColumnDefault(defaultCol("b1", "true::boolean"),
                        "tgt", "", "OPENGAUSS", "OPENGAUSS", og.sqlQuoter(), "LOWER", warnings));
        Assertions.assertEquals("1",
                DdlMigrationService.formatColumnDefault(defaultCol("b2", "true::boolean"),
                        "tgt", "", "OPENGAUSS", "DM8", dm8.sqlQuoter(), "UPPER", warnings));
        Assertions.assertEquals("1",
                DdlMigrationService.formatColumnDefault(defaultCol("b3", "true::boolean"),
                        "tgt", "", "OPENGAUSS", "ORACLE", oracle.sqlQuoter(), "UPPER", warnings));
        Assertions.assertEquals("FALSE",
                DdlMigrationService.formatColumnDefault(defaultCol("b4", "false::bool"),
                        "tgt", "", "OPENGAUSS", "OPENGAUSS", og.sqlQuoter(), "LOWER", warnings));
        Assertions.assertEquals("0",
                DdlMigrationService.formatColumnDefault(defaultCol("b5", "false::bool"),
                        "tgt", "", "OPENGAUSS", "DM8", dm8.sqlQuoter(), "UPPER", warnings));
        Assertions.assertEquals("TRUE",
                DdlMigrationService.formatColumnDefault(defaultCol("b6", "('t'::boolean)"),
                        "tgt", "", "OPENGAUSS", "OPENGAUSS", og.sqlQuoter(), "LOWER", warnings));
        Assertions.assertEquals("0",
                DdlMigrationService.formatColumnDefault(defaultCol("b7", "('f'::bool)"),
                        "tgt", "", "OPENGAUSS", "DM8", dm8.sqlQuoter(), "UPPER", warnings));
        Assertions.assertEquals("TRUE",
                DdlMigrationService.formatColumnDefault(defaultCol("b8", "'t'::pg_catalog.bool"),
                        "tgt", "", "OPENGAUSS", "OPENGAUSS", og.sqlQuoter(), "LOWER", warnings));
        Assertions.assertEquals("1",
                DdlMigrationService.formatColumnDefault(defaultCol("b9", "'t'::pg_catalog.bool"),
                        "tgt", "", "OPENGAUSS", "DM8", dm8.sqlQuoter(), "UPPER", warnings));

        // Date / timestamp literals & functions
        Assertions.assertEquals("DATE '2020-01-01'",
                DdlMigrationService.formatColumnDefault(defaultCol("d1", "'2020-01-01'::date"),
                        "tgt", "", "OPENGAUSS", "OPENGAUSS", og.sqlQuoter(), "LOWER", warnings));
        Assertions.assertEquals("DATE '2020-01-01'",
                DdlMigrationService.formatColumnDefault(defaultCol("d2", "'2020-01-01'::date"),
                        "tgt", "", "OPENGAUSS", "DM8", dm8.sqlQuoter(), "UPPER", warnings));
        Assertions.assertEquals("'2020-01-01'",
                DdlMigrationService.formatColumnDefault(defaultCol("d3", "'2020-01-01'::date"),
                        "tgt", "", "OPENGAUSS", "MYSQL", mysql.sqlQuoter(), "LOWER", warnings));
        Assertions.assertEquals("TIMESTAMP '1970-01-01 00:00:00'",
                DdlMigrationService.formatColumnDefault(defaultCol("d4", "'1970-01-01 00:00:00'::timestamp without time zone"),
                        "tgt", "", "OPENGAUSS", "OPENGAUSS", og.sqlQuoter(), "LOWER", warnings));
        Assertions.assertEquals("'1970-01-01 00:00:00'",
                DdlMigrationService.formatColumnDefault(defaultCol("d5", "'1970-01-01 00:00:00'::timestamp without time zone"),
                        "tgt", "", "OPENGAUSS", "MYSQL", mysql.sqlQuoter(), "LOWER", warnings));
        Assertions.assertEquals("TIME '12:30:00'",
                DdlMigrationService.formatColumnDefault(defaultCol("d6", "'12:30:00'::time(6) without time zone"),
                        "tgt", "", "OPENGAUSS", "OPENGAUSS", og.sqlQuoter(), "LOWER", warnings));

        Assertions.assertEquals("CURRENT_TIMESTAMP",
                DdlMigrationService.formatColumnDefault(defaultCol("t1", "pg_systimestamp()"),
                        "tgt", "", "GAUSSDB", "GAUSSDB", og.sqlQuoter(), "LOWER", warnings));
        Assertions.assertEquals("CURRENT_TIMESTAMP",
                DdlMigrationService.formatColumnDefault(defaultCol("t2", "pg_systimestamp()"),
                        "tgt", "", "GAUSSDB", "DM8", dm8.sqlQuoter(), "UPPER", warnings));
        Assertions.assertEquals("CURRENT_TIMESTAMP",
                DdlMigrationService.formatColumnDefault(defaultCol("t3", "clock_timestamp()"),
                        "tgt", "", "OPENGAUSS", "OPENGAUSS", og.sqlQuoter(), "LOWER", warnings));
        Assertions.assertEquals("CURRENT_TIMESTAMP",
                DdlMigrationService.formatColumnDefault(defaultCol("t4", "statement_timestamp()"),
                        "tgt", "", "OPENGAUSS", "DM8", dm8.sqlQuoter(), "UPPER", warnings));
        Assertions.assertEquals("CURRENT_TIMESTAMP",
                DdlMigrationService.formatColumnDefault(defaultCol("t5", "transaction_timestamp()"),
                        "tgt", "", "OPENGAUSS", "MYSQL", mysql.sqlQuoter(), "LOWER", warnings));
        Assertions.assertEquals("CURRENT_TIMESTAMP",
                DdlMigrationService.formatColumnDefault(defaultCol("t6", "sysdate::timestamp"),
                        "tgt", "", "GAUSSDB", "GAUSSDB", og.sqlQuoter(), "LOWER", warnings));
        Assertions.assertEquals("SYSDATE",
                DdlMigrationService.formatColumnDefault(defaultCol("t7", "sysdate::timestamp"),
                        "tgt", "", "GAUSSDB", "DM8", dm8.sqlQuoter(), "UPPER", warnings));
        Assertions.assertEquals("SYSDATE",
                DdlMigrationService.formatColumnDefault(defaultCol("t8", "sysdate::timestamp"),
                        "tgt", "", "GAUSSDB", "ORACLE", oracle.sqlQuoter(), "UPPER", warnings));

        Assertions.assertTrue(warnings.isEmpty(), "Expected no warnings, got: " + warnings);

        // stripOuterPgTypeCasts must preserve inner casts in binary expressions and function calls
        Assertions.assertEquals("'a'::text || 'b'::text",
                DdlMigrationService.stripOuterPgTypeCasts("'a'::text || 'b'::text"));
        Assertions.assertEquals("btrim('abc'::text)",
                DdlMigrationService.stripOuterPgTypeCasts("(btrim('abc'::text))::character varying"));
    }

    @Test
    void testNextvalRewriteInHomogeneousAndHeterogeneous() {
        ColumnMeta seqCol = defaultCol("id", "nextval('src_schema.seq_id'::regclass)");
        ColumnMeta quotedSeqCol = defaultCol("id2", "nextval('\"SRC_SCHEMA\".\"SEQ_ORDER\"'::pg_catalog.regclass)");

        // Homogeneous OPENGAUSS -> OPENGAUSS with schema, prefix, LOWER
        List<String> w1 = new ArrayList<String>();
        Assertions.assertEquals("nextval('\"tgt_schema\".\"mig_seq_id\"')",
                DdlMigrationService.formatColumnDefault(seqCol, "tgt_schema", "mig_", "OPENGAUSS", "OPENGAUSS",
                        og.sqlQuoter(), "LOWER", w1));
        Assertions.assertEquals("nextval('\"TGT_SCHEMA\".\"MIG_SEQ_ORDER\"')",
                DdlMigrationService.formatColumnDefault(quotedSeqCol, "TGT_SCHEMA", "MIG_", "GAUSSDB", "GAUSSDB",
                        og.sqlQuoter(), "UPPER", w1));
        Assertions.assertTrue(w1.isEmpty());

        // Homogeneous PRESERVE case policy
        Assertions.assertEquals("nextval('\"tgt_schema\".\"Pre_seq_id\"')",
                DdlMigrationService.formatColumnDefault(seqCol, "tgt_schema", "Pre_", "OPENGAUSS", "OPENGAUSS",
                        og.sqlQuoter(), "PRESERVE", w1));
        Assertions.assertTrue(w1.isEmpty());

        // Heterogeneous OPENGAUSS -> DM8 / ORACLE
        List<String> w2 = new ArrayList<String>();
        Assertions.assertEquals("\"TGT_SCHEMA\".\"MIG_SEQ_ID\".NEXTVAL",
                DdlMigrationService.formatColumnDefault(seqCol, "tgt_schema", "mig_", "OPENGAUSS", "DM8",
                        dm8.sqlQuoter(), "UPPER", w2));
        Assertions.assertEquals("\"TGT_SCHEMA\".\"MIG_SEQ_ID\".NEXTVAL",
                DdlMigrationService.formatColumnDefault(seqCol, "tgt_schema", "mig_", "OPENGAUSS", "ORACLE",
                        oracle.sqlQuoter(), "UPPER", w2));
        Assertions.assertTrue(w2.isEmpty());

        // Heterogeneous OPENGAUSS -> MYSQL (unsupported -> null + warning)
        List<String> w3 = new ArrayList<String>();
        Assertions.assertNull(DdlMigrationService.formatColumnDefault(seqCol, "tgt_schema", "mig_", "OPENGAUSS", "MYSQL",
                mysql.sqlQuoter(), "LOWER", w3));
        Assertions.assertEquals(1, w3.size());
    }

    @Test
    void testHomogeneousNativeExpressionPassthroughAndInjectionBlocking() {
        // Safe homogeneous expressions pass through verbatim with zero warnings
        List<String> safeExprs = Arrays.asList(
                "sys_guid()",
                "gen_random_uuid()",
                "btrim('abc'::text)",
                "'{a,b}'::text[]",
                "array['x','y']::text[]",
                "'a'::text || 'b'::text",
                "to_char(now(), 'YYYYMMDD')",
                "'12:30:00+08:00'::time(6) with time zone",
                "'12:30:00+08:00'::timetz",
                "'1 day'::pg_catalog.interval",
                "'\\x01'::pg_catalog.bytea"
        );

        for (String expr : safeExprs) {
            List<String> warnings = new ArrayList<String>();
            String resOg = DdlMigrationService.formatColumnDefault(
                    defaultCol("c_expr", expr), "tgt", "", "OPENGAUSS", "OPENGAUSS", og.sqlQuoter(), "LOWER", warnings);
            Assertions.assertEquals(expr, resOg, "Expected verbatim passthrough for " + expr);
            Assertions.assertTrue(warnings.isEmpty(), "Expected no warning for " + expr + ", got: " + warnings);

            String resGauss = DdlMigrationService.formatColumnDefault(
                    defaultCol("c_expr", expr), "tgt", "", "GAUSSDB", "GAUSSDB", og.sqlQuoter(), "LOWER", warnings);
            Assertions.assertEquals(expr, resGauss, "Expected verbatim passthrough on GAUSSDB->GAUSSDB for " + expr);
            Assertions.assertTrue(warnings.isEmpty());
        }

        // Cross-engine PG family: sys_guid() is openGauss/GaussDB specific, NOT standard PostgreSQL -> skip + warn
        List<String> crossPgWarnings = new ArrayList<String>();
        Assertions.assertNull(DdlMigrationService.formatColumnDefault(
                defaultCol("c_guid", "sys_guid()"), "tgt", "", "OPENGAUSS", "POSTGRESQL", og.sqlQuoter(), "LOWER", crossPgWarnings));
        Assertions.assertEquals(1, crossPgWarnings.size());

        // Dangerous / injection payloads must be blocked even in homogeneous mode
        List<String> dangerousExprs = Arrays.asList(
                "btrim('a'); DROP TABLE users",
                "btrim('a') -- inline comment",
                "btrim('a') /* block comment */",
                "$$evil_dollar$$",
                "$tag$evil_tagged_dollar$tag$",
                "btrim('a')\0",
                "btrim('\0a')",
                "btrim('a')\nDROP TABLE users",
                "btrim('a'), injected_col INT",
                "\"my'func\"()",
                "btrim('unclosed)",
                "btrim('a'"
        );

        for (String bad : dangerousExprs) {
            Assertions.assertFalse(DdlMigrationService.isSafeHomogeneousDefault(bad),
                    "isSafeHomogeneousDefault must reject: " + bad);
            List<String> warnings = new ArrayList<String>();
            String res = DdlMigrationService.formatColumnDefault(
                    defaultCol("c_bad", bad), "tgt", "", "GAUSSDB", "GAUSSDB", og.sqlQuoter(), "LOWER", warnings);
            Assertions.assertNull(res, "Dangerous expression must be rejected: " + bad);
            Assertions.assertEquals(1, warnings.size(), "Dangerous expression must record warning: " + bad);
        }
    }

    @Test
    void testHeterogeneousProprietaryExpressionsSkippedWithWarning() {
        List<String> proprietaryExprs = Arrays.asList(
                "btrim('abc'::text)",
                "'{a,b}'::text[]",
                "gen_random_uuid()",
                "array['a','b']::text[]",
                "'12:30:00+08:00'::time(6) with time zone",
                "'1 day'::pg_catalog.interval",
                "'\\x01'::pg_catalog.bytea"
        );

        for (String expr : proprietaryExprs) {
            List<String> dmWarnings = new ArrayList<String>();
            Assertions.assertNull(DdlMigrationService.formatColumnDefault(
                    defaultCol("c_prop", expr), "TGT", "", "OPENGAUSS", "DM8", dm8.sqlQuoter(), "UPPER", dmWarnings));
            Assertions.assertEquals(1, dmWarnings.size(), "Expected DM8 warning for " + expr);

            List<String> mysqlWarnings = new ArrayList<String>();
            Assertions.assertNull(DdlMigrationService.formatColumnDefault(
                    defaultCol("c_prop", expr), "tgt", "", "OPENGAUSS", "MYSQL", mysql.sqlQuoter(), "LOWER", mysqlWarnings));
            Assertions.assertEquals(1, mysqlWarnings.size(), "Expected MySQL warning for " + expr);
        }

        // sys_guid(): supported on DM8, skipped with warning on MySQL
        List<String> dmGuidWarn = new ArrayList<String>();
        Assertions.assertEquals("SYS_GUID()", DdlMigrationService.formatColumnDefault(
                defaultCol("c_guid", "sys_guid()"), "TGT", "", "OPENGAUSS", "DM8", dm8.sqlQuoter(), "UPPER", dmGuidWarn));
        Assertions.assertTrue(dmGuidWarn.isEmpty());

        List<String> mysqlGuidWarn = new ArrayList<String>();
        Assertions.assertNull(DdlMigrationService.formatColumnDefault(
                defaultCol("c_guid", "sys_guid()"), "tgt", "", "OPENGAUSS", "MYSQL", mysql.sqlQuoter(), "LOWER", mysqlGuidWarn));
        Assertions.assertEquals(1, mysqlGuidWarn.size());

        // Backward-compatible 7-arg overload (srcDbType unknown -> heterogeneous safe mode)
        List<String> compatWarn = new ArrayList<String>();
        Assertions.assertNull(DdlMigrationService.formatColumnDefault(
                defaultCol("c_btrim", "btrim('abc'::text)"), "tgt", "", "OPENGAUSS", og.sqlQuoter(), "LOWER", compatWarn));
        Assertions.assertEquals(1, compatWarn.size());
    }

    @Test
    void testFixedCharAndVarcharTypeMappingHomogeneousVsHeterogeneous() {
        ColumnMeta bpchar3 = col("ccy_nbr", "bpchar", CanonicalType.STRING, 3, 3, false, null);
        ColumnMeta char10 = col("code10", "char", CanonicalType.STRING, 10, 10, true, null);
        ColumnMeta character6 = col("code6", "character(6)", CanonicalType.STRING, 0, 0, true, null);
        ColumnMeta unboundedBpchar = col("raw_bp", "bpchar", CanonicalType.STRING, 0, 0, true, null);
        ColumnMeta jdbcMaxBpchar = col("jdbc_bp", "bpchar", CanonicalType.STRING, Integer.MAX_VALUE, Integer.MAX_VALUE, true, null);
        ColumnMeta charVarying128 = col("act_name", "character varying", CanonicalType.STRING, 128, 128, false, null);
        ColumnMeta charVaryingParen = col("act_name2", "character varying(128)", CanonicalType.STRING, 128, 128, false, null);

        // Homogeneous OPENGAUSS -> OPENGAUSS & GAUSSDB -> GAUSSDB (varcharScale = 1.5)
        Assertions.assertEquals("CHAR(3)", DdlMigrationService.mapColumnType(bpchar3, "OPENGAUSS", "OPENGAUSS", 1.5, false));
        Assertions.assertEquals("CHAR(3)", DdlMigrationService.mapColumnType(bpchar3, "GAUSSDB", "GAUSSDB", 1.5, false));
        Assertions.assertEquals("CHAR(10)", DdlMigrationService.mapColumnType(char10, "OPENGAUSS", "OPENGAUSS", 1.5, false));
        Assertions.assertEquals("CHAR(6)", DdlMigrationService.mapColumnType(character6, "OPENGAUSS", "OPENGAUSS", 1.5, false));
        Assertions.assertEquals("BPCHAR", DdlMigrationService.mapColumnType(unboundedBpchar, "OPENGAUSS", "OPENGAUSS", 1.5, false));
        Assertions.assertEquals("BPCHAR", DdlMigrationService.mapColumnType(jdbcMaxBpchar, "OPENGAUSS", "OPENGAUSS", 1.5, false));

        // CHARACTER VARYING must NEVER be misclassified as fixed-length CHAR
        Assertions.assertEquals("VARCHAR(192)", DdlMigrationService.mapColumnType(charVarying128, "OPENGAUSS", "OPENGAUSS", 1.5, false));
        Assertions.assertEquals("VARCHAR(128)", DdlMigrationService.mapColumnType(charVarying128, "OPENGAUSS", "OPENGAUSS", 1.0, false));
        Assertions.assertEquals("VARCHAR(192)", DdlMigrationService.mapColumnType(charVaryingParen, "GAUSSDB", "GAUSSDB", 1.5, false));

        // Heterogeneous OPENGAUSS -> DM8 keeps existing scaled VARCHAR2 behavior
        Assertions.assertEquals("VARCHAR2(5)", DdlMigrationService.mapColumnType(bpchar3, "OPENGAUSS", "DM8", 1.5, false));
        Assertions.assertEquals("VARCHAR2(15)", DdlMigrationService.mapColumnType(char10, "OPENGAUSS", "DM8", 1.5, false));
        Assertions.assertEquals("VARCHAR2(192)", DdlMigrationService.mapColumnType(charVarying128, "OPENGAUSS", "DM8", 1.5, false));

        // Backward-compatible 4-arg overload (srcDbType=null) keeps existing VARCHAR behavior
        Assertions.assertEquals("VARCHAR(5)", DdlMigrationService.mapColumnType(bpchar3, "OPENGAUSS", 1.5, false));
    }

    @Test
    void testFullCreateTableDdlPassesWhitelistValidation() {
        TableMeta table = new TableMeta();
        table.setSchema("src_schema");
        table.setTableName("t_comprehensive");
        table.getColumns().addAll(Arrays.asList(
                col("id", "int8", CanonicalType.BIGINT, 0, 0, false, "nextval('src_schema.seq_id'::regclass)"),
                col("ccy_nbr", "bpchar", CanonicalType.STRING, 3, 3, false, "NULL::bpchar"),
                col("act_name", "character varying", CanonicalType.STRING, 128, 128, false, "' '::character varying"),
                col("tag_str", "varchar", CanonicalType.STRING, 64, 64, true, "'a::b'::character varying"),
                col("amt", "numeric", CanonicalType.DECIMAL, 18, 0, false, "0.00::numeric(18,2)"),
                col("active_flag", "bool", CanonicalType.BOOLEAN, 0, 0, false, "true::boolean"),
                col("biz_date", "date", CanonicalType.DATE, 0, 0, true, "'2020-01-01'::date"),
                col("created_at", "timestamp", CanonicalType.TIMESTAMP, 0, 0, false, "pg_systimestamp()"),
                col("guid_col", "varchar", CanonicalType.STRING, 36, 36, false, "sys_guid()"),
                col("trimmed_col", "text", CanonicalType.TEXT, 0, 0, true, "btrim('abc'::text)"),
                col("arr_col", "text", CanonicalType.TEXT, 0, 0, true, "'{a,b}'::text[]"),
                col("evil_col", "varchar", CanonicalType.STRING, 32, 32, true, "btrim('x'); DROP TABLE t")
        ));
        table.getColumns().get(4).setPrecision(18);
        table.getColumns().get(4).setScale(2);
        table.getPrimaryKeys().add("id");

        Set<String> pkSet = new HashSet<String>(Collections.singletonList("id"));

        // 1. Homogeneous GAUSSDB -> GAUSSDB
        List<String> homoWarnings = new ArrayList<String>();
        String homoDdl = DdlMigrationService.buildCreateTableDdl(
                og.sqlQuoter().qualifyTable("tgt_schema", "mig_t_comprehensive"),
                "tgt_schema", "mig_", table, "GAUSSDB", "GAUSSDB", og.sqlQuoter(),
                1.5, "LOWER", true, pkSet, homoWarnings);

        // Only evil_col should produce a warning
        Assertions.assertEquals(1, homoWarnings.size(), "Warnings: " + homoWarnings);
        Assertions.assertTrue(homoWarnings.get(0).contains("evil_col"));
        Assertions.assertTrue(homoDdl.contains("\"id\" BIGINT DEFAULT nextval('\"tgt_schema\".\"mig_seq_id\"') NOT NULL"));
        Assertions.assertTrue(homoDdl.contains("\"ccy_nbr\" CHAR(3) NOT NULL"));
        Assertions.assertTrue(homoDdl.contains("\"act_name\" VARCHAR(192) DEFAULT ' ' NOT NULL"));
        Assertions.assertTrue(homoDdl.contains("\"tag_str\" VARCHAR(96) DEFAULT 'a::b'"));
        Assertions.assertTrue(homoDdl.contains("\"amt\" NUMERIC(18,2) DEFAULT 0.00 NOT NULL"));
        Assertions.assertTrue(homoDdl.contains("\"active_flag\" BOOLEAN DEFAULT TRUE NOT NULL"));
        Assertions.assertTrue(homoDdl.contains("\"biz_date\" TIMESTAMP DEFAULT DATE '2020-01-01'"));
        Assertions.assertTrue(homoDdl.contains("\"created_at\" TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL"));
        Assertions.assertTrue(homoDdl.contains("\"guid_col\" VARCHAR(54) DEFAULT sys_guid() NOT NULL"));
        Assertions.assertTrue(homoDdl.contains("\"trimmed_col\" TEXT DEFAULT btrim('abc'::text)"));
        Assertions.assertTrue(homoDdl.contains("\"arr_col\" TEXT DEFAULT '{a,b}'::text[]"));
        Assertions.assertFalse(homoDdl.contains("DROP TABLE"));

        String normHomo = DdlMigrationService.validateAndNormalizeDdlSql(homoDdl);
        Assertions.assertTrue(normHomo.startsWith("CREATE TABLE "));

        // 2. Heterogeneous OPENGAUSS -> DM8
        List<String> heteroWarnings = new ArrayList<String>();
        String heteroDdl = DdlMigrationService.buildCreateTableDdl(
                dm8.sqlQuoter().qualifyTable("TGT_SCHEMA", "MIG_T_COMPREHENSIVE"),
                "TGT_SCHEMA", "MIG_", table, "OPENGAUSS", "DM8", dm8.sqlQuoter(),
                1.5, "UPPER", true, pkSet, heteroWarnings);

        // trimmed_col, arr_col, evil_col should be skipped with warnings (3 warnings)
        Assertions.assertEquals(3, heteroWarnings.size(), "Warnings: " + heteroWarnings);
        Assertions.assertTrue(heteroDdl.contains("\"ID\" BIGINT DEFAULT \"TGT_SCHEMA\".\"MIG_SEQ_ID\".NEXTVAL NOT NULL"));
        Assertions.assertTrue(heteroDdl.contains("\"CCY_NBR\" VARCHAR2(5) NOT NULL"));
        Assertions.assertTrue(heteroDdl.contains("\"ACT_NAME\" VARCHAR2(192) DEFAULT ' ' NOT NULL"));
        Assertions.assertTrue(heteroDdl.contains("\"ACTIVE_FLAG\" BIT DEFAULT 1 NOT NULL"));
        Assertions.assertTrue(heteroDdl.contains("\"GUID_COL\" VARCHAR2(54) DEFAULT SYS_GUID() NOT NULL"));

        String normHetero = DdlMigrationService.validateAndNormalizeDdlSql(heteroDdl);
        Assertions.assertTrue(normHetero.startsWith("CREATE TABLE "));

        // Confirm whitelist itself still blocks multi-statement SQL injection
        Assertions.assertThrows(BizException.class, () ->
                DdlMigrationService.validateAndNormalizeDdlSql(homoDdl + "; DROP TABLE evil"));
    }
}
