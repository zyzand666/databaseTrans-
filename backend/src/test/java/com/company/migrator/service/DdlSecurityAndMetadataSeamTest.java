package com.company.migrator.service;

import com.company.migrator.common.BizException;
import com.company.migrator.common.ErrorCode;
import com.company.migrator.datasource.DynamicDataSourceManager;
import com.company.migrator.entity.MigDatasource;
import com.company.migrator.entity.MigDdlHistory;
import com.company.migrator.entity.MigProject;
import com.company.migrator.mapper.MigDdlHistoryMapper;
import com.company.migrator.mapper.MigProjectMapper;
import com.company.migrator.spi.DialectRegistry;
import com.company.migrator.spi.SqlQuoter;
import com.company.migrator.spi.impl.dm.Dm8Dialect;
import com.company.migrator.spi.impl.generic.GenericTypeMapper;
import com.company.migrator.spi.impl.generic.H2Dialect;
import com.company.migrator.spi.impl.mysql.MySqlDialect;
import com.company.migrator.spi.impl.opengauss.OpenGaussDialect;
import com.company.migrator.spi.impl.oracle.OracleDialect;
import com.company.migrator.spi.model.CanonicalType;
import com.company.migrator.spi.model.ColumnMeta;
import com.company.migrator.spi.model.TableMeta;
import com.company.migrator.spi.model.TableSummary;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.ibatis.session.ExecutorType;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

/**
 * Comprehensive regression test suite covering all P0, P1, and P2 DDL conversion,
 * SQL lexer security, metadata-to-dialect seam, sequence/index edge cases, and API validations.
 */
public class DdlSecurityAndMetadataSeamTest {

    private final OracleDialect oracle = new OracleDialect();
    private final Dm8Dialect dm8 = new Dm8Dialect();
    private final OpenGaussDialect opengauss = new OpenGaussDialect();
    private final MySqlDialect mysql = new MySqlDialect();
    private final H2Dialect h2 = new H2Dialect();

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

    private static ColumnMeta defaultCol(String name, String defaultValue) {
        ColumnMeta c = new ColumnMeta();
        c.setName(name);
        c.setDefaultValue(defaultValue);
        return c;
    }

    // =========================================================================
    // P0-1 & P1-3: SQL LEXER SECURITY & WHITELIST HARDENING
    // =========================================================================
    @Nested
    @DisplayName("P0-1 & P1-3: SQL Lexer Security & Whitelist")
    class SqlLexerSecurityTests {

        @Test
        void testRejectsAllMultiStatementSmugglingVectors() {
            List<String> attacks = Arrays.asList(
                    // Double-quoted identifier containing single quote to desync naive lexer
                    "CREATE TABLE \"modern\".\"t1\" (\"col'\" INT); DROP TABLE \"modern\".\"victim\" -- '",
                    // Backtick identifier containing single quote
                    "CREATE TABLE `app`.`t1` (`idx'` INT); DROP TABLE `app`.`victim` -- '",
                    // MySQL / PG backslash-escaped quote smuggling (including odd-backslash before '' R1.04)
                    "CREATE TABLE t1 (c VARCHAR(20) DEFAULT 'a\\'); DROP TABLE t2 -- ')",
                    "CREATE TABLE t1 (c TEXT DEFAULT E'a\\'); DROP TABLE t2 -- ')",
                    "CREATE INDEX zz_idx ON \"modern\".\"t1\" (id) WHERE x = '\\''); DROP TABLE \"modern\".\"t2\" -- '",
                    // MySQL '#' line-comment smuggling (R1.12)
                    "CREATE TABLE \"modern\".\"t1\" (id INT) # '\n; DROP TABLE \"modern\".\"t2\" -- '",
                    // Nested block comments
                    "CREATE TABLE t1 (id INT) /* outer /* inner */ still comment */; DROP TABLE t2",
                    "/* /* nested */ */ CREATE TABLE t1 (id INT)",
                    // Unclosed block comment
                    "CREATE TABLE t1 (id INT) /* unclosed comment",
                    // MySQL conditional execution comment
                    "CREATE TABLE t1 (id INT) /*!50000 ; DROP TABLE t2 */",
                    // Dollar-quoted strings (unnamed $$ and named $tag$)
                    "CREATE TABLE t1 (c TEXT DEFAULT $$abc$$)",
                    "CREATE TABLE t1 (c TEXT DEFAULT $q$abc$q$)",
                    "CREATE TABLE t1 (c TEXT DEFAULT $tag_1$a; DROP TABLE t2$tag_1$)",
                    // Plain multi-statement smuggling
                    "CREATE TABLE t1 (id INT); DROP TABLE t2",
                    "CREATE TABLE t1 (id INT)\n; DELETE FROM t2",
                    "CREATE INDEX idx_1 ON t1 (id); TRUNCATE TABLE t2",
                    // Null byte injection
                    "CREATE TABLE t1 (id INT)\0",
                    // P1-3: CTAS and destructive / chained ALTER TABLE
                    "CREATE TABLE t2 AS SELECT * FROM t1",
                    "CREATE TABLE \"sch\".\"t2\" AS WITH cte AS (SELECT 1) SELECT * FROM cte",
                    "CREATE TABLE t2 AS VALUES (1, 2)",
                    "ALTER TABLE t1 ADD COLUMN x INT, DROP COLUMN y",
                    "ALTER TABLE t1 DROP COLUMN y",
                    "ALTER TABLE t1 RENAME TO t2",
                    "ALTER TABLE t1 ADD COLUMN x INT, RENAME COLUMN a TO b",
                    // Disallowed statement heads
                    "DROP TABLE t1",
                    "TRUNCATE TABLE t1",
                    "DELETE FROM t1",
                    "INSERT INTO t1 VALUES (1)"
            );

            for (String payload : attacks) {
                BizException ex = Assertions.assertThrows(BizException.class,
                        () -> DdlMigrationService.validateAndNormalizeDdlSql(payload),
                        "Security lexer MUST reject payload: " + payload);
                Assertions.assertEquals(ErrorCode.INVALID_PARAM, ex.getCode(), "Payload: " + payload);
            }
        }

        @Test
        void testValidDdlWithQuotedIdentifiersEscapedQuotesAndCommentsPasses() {
            List<String> validSqls = Arrays.asList(
                    "CREATE TABLE \"sch\".\"t\"\"1\" (\"col'name\" INT, \"semi;col\" VARCHAR(20) DEFAULT 'a;b''c')",
                    "CREATE TABLE `db`.`t``1` (`col'name` INT COMMENT 'it''s; -- /* $$ ok')",
                    "COMMENT ON COLUMN \"sch\".\"t1\".\"c1\" IS 'hello; -- /* $$ ''world'''",
                    "CREATE TABLE \"sch\".\"t1\" (\"id\" INT); -- trailing line comment",
                    "CREATE TABLE \"sch\".\"t1\" (\"id\" INT) /* trailing simple block comment */ ;",
                    "CREATE UNIQUE INDEX \"sch\".\"idx_1\" ON \"sch\".\"t1\" (\"id\" DESC)",
                    "CREATE SEQUENCE \"sch\".\"seq_1\" INCREMENT BY 1 START WITH 10 MINVALUE 1 NO MAXVALUE CACHE 20 NO CYCLE",
                    "ALTER TABLE \"sch\".\"t1\" ADD COLUMN \"extra_col\" VARCHAR(64) DEFAULT 'x''y'",
                    // Oracle unquoted identifier containing '#' must still pass cleanly
                    "CREATE TABLE t (col#1 INT)"
            );

            for (String sql : validSqls) {
                String norm = DdlMigrationService.validateAndNormalizeDdlSql(sql);
                Assertions.assertNotNull(norm, "Valid DDL should pass: " + sql);
                Assertions.assertFalse(norm.isEmpty());
            }
        }
    }

    // =========================================================================
    // P0-2 & P0-3: PG TYPES (INTERVAL/POINT/ARRAYS/BIT/VARBIT) & H2 TINYINT
    // =========================================================================
    @Nested
    @DisplayName("P0-2 & P0-3: PG Complex Types & H2 TINYINT")
    class PgTypesAndH2TinyintTests {

        @Test
        void testPgIntervalPointArraysBitAndVarbitAcrossTargets() {
            // 1. Bare interval
            ColumnMeta intervalCol = col("dur", "interval", CanonicalType.STRING, 0, 0, 0, 0, true, null, null);
            Assertions.assertEquals("INTERVAL", DdlMigrationService.mapColumnType(intervalCol, "POSTGRESQL", "POSTGRESQL", 1.5, false));
            Assertions.assertEquals("INTERVAL", DdlMigrationService.mapColumnType(intervalCol, "OPENGAUSS", "OPENGAUSS", 1.5, false));
            Assertions.assertEquals("VARCHAR(64)", DdlMigrationService.mapColumnType(intervalCol, "POSTGRESQL", "MYSQL", 1.5, false));
            Assertions.assertFalse("NUMBER".equals(DdlMigrationService.mapColumnType(intervalCol, "POSTGRESQL", "ORACLE", 1.5, false)));
            Assertions.assertFalse("NUMBER".equals(DdlMigrationService.mapColumnType(intervalCol, "POSTGRESQL", "DM8", 1.5, false)));

            // 2. Point geometric type (must never hit integer/numeric)
            ColumnMeta pointCol = col("loc", "point", CanonicalType.STRING, 0, 0, 0, 0, true, null, null);
            Assertions.assertEquals("POINT", DdlMigrationService.mapColumnType(pointCol, "POSTGRESQL", "POSTGRESQL", 1.5, false));
            for (String tgt : Arrays.asList("ORACLE", "DM8", "MYSQL", "H2")) {
                String mapped = DdlMigrationService.mapColumnType(pointCol, "POSTGRESQL", tgt, 1.5, false);
                Assertions.assertFalse(mapped.contains("NUM") || mapped.contains("INT") || mapped.contains("DEC"),
                        "point must not map to numeric on " + tgt + ", actual: " + mapped);
            }

            // 3. PG array types: _int4, _text, _bytea
            ColumnMeta arrInt = col("a_int", "_int4", CanonicalType.STRING, 0, 0, 0, 0, true, "'{1,2}'::integer[]", null);
            ColumnMeta arrText = col("a_txt", "_text", CanonicalType.STRING, 0, 0, 0, 0, true, "ARRAY['a']::text[]", null);
            ColumnMeta arrBytea = col("a_bin", "_bytea", CanonicalType.STRING, 0, 0, 0, 0, true, null, null);

            Assertions.assertEquals("INTEGER[]", DdlMigrationService.mapColumnType(arrInt, "POSTGRESQL", "POSTGRESQL", 1.5, false));
            Assertions.assertEquals("TEXT[]", DdlMigrationService.mapColumnType(arrText, "OPENGAUSS", "OPENGAUSS", 1.5, false));
            Assertions.assertEquals("BYTEA[]", DdlMigrationService.mapColumnType(arrBytea, "POSTGRESQL", "POSTGRESQL", 1.5, false));

            Assertions.assertEquals("CLOB", DdlMigrationService.mapColumnType(arrInt, "POSTGRESQL", "ORACLE", 1.5, false));
            Assertions.assertEquals("CLOB", DdlMigrationService.mapColumnType(arrText, "POSTGRESQL", "DM8", 1.5, false));
            Assertions.assertEquals("LONGTEXT", DdlMigrationService.mapColumnType(arrBytea, "POSTGRESQL", "MYSQL", 1.5, false));
            Assertions.assertEquals("TEXT", DdlMigrationService.mapColumnType(arrInt, "POSTGRESQL", "H2", 1.5, false));

            // Array default skipped with warning on heterogeneous target
            List<String> arrWarn = new ArrayList<String>();
            Assertions.assertNull(DdlMigrationService.formatColumnDefault(
                    arrInt, "TGT", "", "POSTGRESQL", "DM8", dm8.sqlQuoter(), "UPPER", arrWarn));
            Assertions.assertEquals(1, arrWarn.size());

            // 4. Multi-bit BIT(8) and VARBIT(16) vs BIT(1)
            ColumnMeta bit1 = col("b1", "bit", CanonicalType.BOOLEAN, 1, 1, 0, 0, true, "B'1'::\"bit\"", null);
            ColumnMeta bit8 = col("b8", "bit", CanonicalType.STRING, 8, 8, 0, 0, true, "B'10101010'::\"bit\"", null);
            ColumnMeta varbit16 = col("vb16", "varbit", CanonicalType.STRING, 16, 16, 0, 0, true, "B'1010'::bit varying", null);

            Assertions.assertEquals("BOOLEAN", DdlMigrationService.mapColumnType(bit1, "POSTGRESQL", "POSTGRESQL", 1.5, false));
            Assertions.assertEquals("BIT(8)", DdlMigrationService.mapColumnType(bit8, "POSTGRESQL", "POSTGRESQL", 1.5, false));
            Assertions.assertEquals("VARBIT(16)", DdlMigrationService.mapColumnType(varbit16, "OPENGAUSS", "OPENGAUSS", 1.5, false));
            Assertions.assertNotEquals("BOOLEAN", DdlMigrationService.mapColumnType(bit8, "POSTGRESQL", "H2", 1.5, false));
            Assertions.assertNotEquals("BIT", DdlMigrationService.mapColumnType(bit8, "POSTGRESQL", "DM8", 1.5, false));
            Assertions.assertNotEquals("NUMBER(1)", DdlMigrationService.mapColumnType(bit8, "POSTGRESQL", "ORACLE", 1.5, false));

            // Multi-bit default skipped on heterogeneous target
            List<String> bitWarn = new ArrayList<String>();
            Assertions.assertNull(DdlMigrationService.formatColumnDefault(
                    bit8, "TGT", "", "POSTGRESQL", "ORACLE", oracle.sqlQuoter(), "UPPER", bitWarn));
            Assertions.assertEquals(1, bitWarn.size());

            // GenericTypeMapper check on PG arrays, multi-bit, timetz
            GenericTypeMapper gtm = new GenericTypeMapper();
            Assertions.assertEquals(CanonicalType.STRING, gtm.toCanonical(arrBytea));
            Assertions.assertEquals(CanonicalType.STRING, gtm.toCanonical(arrInt));
            Assertions.assertEquals(CanonicalType.STRING, gtm.toCanonical(bit8));
            Assertions.assertEquals(CanonicalType.STRING, gtm.toCanonical(varbit16));
        }

        @Test
        void testH2TinyintMapsToSmallintAndExecutesOnRealH2PostgresqlMode() throws Exception {
            ColumnMeta tiny = col("flag_tiny", "tinyint", CanonicalType.TINYINT, 0, 0, 3, 0, false, "1", null);
            Assertions.assertEquals("SMALLINT", DdlMigrationService.mapColumnType(tiny, "POSTGRESQL", "H2", 1.5, false));
            Assertions.assertEquals("SMALLINT", DdlMigrationService.mapColumnType(tiny, "MYSQL", "H2", 1.5, false));

            TableMeta t = new TableMeta();
            t.setTableName("t_h2_tiny");
            t.getColumns().add(tiny);
            String ddl = DdlMigrationService.buildCreateTableDdl(
                    h2.sqlQuoter().qualifyTable("s1", "t_h2_tiny"),
                    "s1", "", t, "POSTGRESQL", "H2", h2.sqlQuoter(), 1.5, "LOWER", true,
                    Collections.<String>emptySet(), new ArrayList<String>());
            Assertions.assertTrue(ddl.contains("\"flag_tiny\" SMALLINT DEFAULT 1 NOT NULL"), ddl);

            String url = "jdbc:h2:mem:p03_tiny_" + System.nanoTime() + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE";
            try (Connection conn = DriverManager.getConnection(url, "sa", "");
                 Statement st = conn.createStatement()) {
                st.execute("CREATE SCHEMA \"s1\"");
                st.execute(ddl);
                st.execute("INSERT INTO \"s1\".\"t_h2_tiny\" DEFAULT VALUES");
            }
        }
    }

    // =========================================================================
    // P0-4 & P1-9 & P2-7: INDEX FILTERING, MYSQL DESC, UTF-8 TRUNCATION & ORDER
    // =========================================================================
    @Nested
    @DisplayName("P0-4, P1-9 & P2-7: Indexes Metadata & DDL")
    class IndexMetadataAndDdlTests {

        @Test
        void testPgIndexHelperParsingExpressionDetectionAndDescOption() {
            // Both space-separated and brace-wrapped formats (leading delimiter '{')
            Assertions.assertEquals(Arrays.asList(2, 5, 0), MetadataService.parsePgIntList("{2,5,0}"));
            Assertions.assertEquals(Arrays.asList(2, 5), MetadataService.parsePgIntList("2 5"));
            Assertions.assertTrue(MetadataService.pgIndkeyHasExpression("{2,0}"));
            Assertions.assertTrue(MetadataService.pgIndkeyHasExpression("0 3"));
            Assertions.assertFalse(MetadataService.pgIndkeyHasExpression("{2,5}"));

            // Ordinal alignment with leading delimiter
            Assertions.assertEquals(0, MetadataService.resolvePgIndkeyPosition("{2,5}", 2));
            Assertions.assertEquals(1, MetadataService.resolvePgIndkeyPosition("{2,5}", 5));
            Assertions.assertEquals(Integer.MAX_VALUE, MetadataService.resolvePgIndkeyPosition("{2,5}", 9));

            // DESC flag bit (bit 0 = 1)
            Assertions.assertFalse(MetadataService.resolvePgIndoptionDesc("{0,1}", 0));
            Assertions.assertTrue(MetadataService.resolvePgIndoptionDesc("{0,1}", 1));
            Assertions.assertTrue(MetadataService.resolvePgIndoptionDesc("0 3", 1));
            Assertions.assertFalse(MetadataService.resolvePgIndoptionDesc("0 2", 1));
        }

        @Test
        void testMysqlIndexBatchInspectionFiltersFulltextAndFunctionalIndexesAndPreservesDesc() throws Exception {
            DatasourceService dsService = Mockito.mock(DatasourceService.class);
            DynamicDataSourceManager dsManager = Mockito.mock(DynamicDataSourceManager.class);
            DialectRegistry dialectRegistry = new DialectRegistry(Arrays.asList(oracle, dm8, opengauss, mysql, h2));
            MetadataService metadataService = new MetadataService(
                    dsService, Mockito.mock(MigProjectMapper.class), dsManager, dialectRegistry);

            MigDatasource myDs = new MigDatasource();
            myDs.setId(99L);
            myDs.setDbType("MYSQL");
            Mockito.when(dsService.getEntityRaw(99L)).thenReturn(myDs);

            Connection conn = Mockito.mock(Connection.class);
            PreparedStatement ps = Mockito.mock(PreparedStatement.class);
            ResultSet rs = Mockito.mock(ResultSet.class);
            Mockito.when(dsManager.getConnection(myDs)).thenReturn(conn);
            Mockito.when(conn.prepareStatement(Mockito.anyString())).thenReturn(ps);
            Mockito.when(ps.executeQuery()).thenReturn(rs);

            // Simulate 4 indexes on table "users":
            // 1. ft_bio (FULLTEXT) -> must be skipped
            // 2. sp_geo (SPATIAL) -> must be skipped
            // 3. uk_func (UNIQUE on tenant_id + expression column_name=NULL) -> ENTIRE index must be dropped!
            // 4. idx_valid (BTREE on status ASC, created_at DESC) -> must be kept with DESC on col 2!
            Object[][] rows = new Object[][]{
                    {"users", "ft_bio", 1, "bio", 1, "FULLTEXT", "A"},
                    {"users", "sp_geo", 1, "geo", 1, "SPATIAL", "A"},
                    {"users", "uk_func", 0, "tenant_id", 1, "BTREE", "A"},
                    {"users", "uk_func", 0, null, 2, "BTREE", "A"},
                    {"users", "idx_valid", 1, "status", 1, "BTREE", "A"},
                    {"users", "idx_valid", 1, "created_at", 2, "BTREE", "D"}
            };
            final int[] cursor = new int[]{-1};
            Mockito.when(rs.next()).thenAnswer(inv -> {
                cursor[0]++;
                return cursor[0] < rows.length;
            });
            Mockito.when(rs.getString(1)).thenAnswer(inv -> (String) rows[cursor[0]][0]);
            Mockito.when(rs.getString(2)).thenAnswer(inv -> (String) rows[cursor[0]][1]);
            Mockito.when(rs.getInt(3)).thenAnswer(inv -> (Integer) rows[cursor[0]][2]);
            Mockito.when(rs.getString(4)).thenAnswer(inv -> (String) rows[cursor[0]][3]);
            Mockito.when(rs.getString(6)).thenAnswer(inv -> (String) rows[cursor[0]][5]);
            Mockito.when(rs.getString(7)).thenAnswer(inv -> (String) rows[cursor[0]][6]);

            Map<String, List<MetadataService.SecondaryIndexMeta>> idxMap = metadataService.inspectSecondaryIndexesBatch(
                    99L, "app_db", Collections.singletonList("users"), true);
            List<MetadataService.SecondaryIndexMeta> list = idxMap.get("USERS");
            Assertions.assertNotNull(list);
            Assertions.assertEquals(1, list.size(), "FULLTEXT, SPATIAL, and partial-null functional index must all be dropped");
            MetadataService.SecondaryIndexMeta valid = list.get(0);
            Assertions.assertEquals("idx_valid", valid.getName());
            Assertions.assertEquals(Arrays.asList("status", "created_at"), valid.getColumns());
            Assertions.assertFalse(valid.isColumnDesc(0));
            Assertions.assertTrue(valid.isColumnDesc(1), "MySQL COLLATION='D' must set desc=true");
        }

        @Test
        void testUtf8ByteIndexTruncationForOracle30AndPg63BytesAndMysqlDisambiguation() {
            String cn1 = "索引_交易流水明细归档表按业务日期状态查询条件一甲";
            String cn2 = "索引_交易流水明细归档表按业务日期状态查询条件一乙";

            String ora1 = DdlMigrationService.truncateIdentifierByUtf8Bytes(cn1, "T1:" + cn1, 30, "UPPER");
            String ora2 = DdlMigrationService.truncateIdentifierByUtf8Bytes(cn2, "T1:" + cn2, 30, "UPPER");
            Assertions.assertTrue(ora1.getBytes(StandardCharsets.UTF_8).length <= 30, "Oracle <= 30 bytes: " + ora1);
            Assertions.assertTrue(ora2.getBytes(StandardCharsets.UTF_8).length <= 30, "Oracle <= 30 bytes: " + ora2);
            Assertions.assertNotEquals(ora1, ora2);

            String pg1 = DdlMigrationService.truncateIdentifierByUtf8Bytes(cn1, "t1:" + cn1, 63, "LOWER");
            String pg2 = DdlMigrationService.truncateIdentifierByUtf8Bytes(cn2, "t1:" + cn2, 63, "LOWER");
            Assertions.assertTrue(pg1.getBytes(StandardCharsets.UTF_8).length <= 63, "PG <= 63 bytes: " + pg1);
            Assertions.assertTrue(pg2.getBytes(StandardCharsets.UTF_8).length <= 63, "PG <= 63 bytes: " + pg2);
            Assertions.assertNotEquals(pg1, pg2);

            // MySQL source same index name across two tables disambiguated on schema-scoped PG target
            MetadataService.SecondaryIndexMeta shared = new MetadataService.SecondaryIndexMeta("idx_status", false);
            shared.addColumn("status", false);
            List<String> ddlA = DdlMigrationService.buildIndexDdls(
                    "public", "orders", "", Collections.singletonList(shared), "MYSQL", "POSTGRESQL", opengauss.sqlQuoter(), "LOWER");
            List<String> ddlB = DdlMigrationService.buildIndexDdls(
                    "public", "payments", "", Collections.singletonList(shared), "MYSQL", "POSTGRESQL", opengauss.sqlQuoter(), "LOWER");
            Assertions.assertTrue(ddlA.get(0).contains("\"orders_idx_status\""), ddlA.get(0));
            Assertions.assertTrue(ddlB.get(0).contains("\"payments_idx_status\""), ddlB.get(0));
        }

        @Test
        void testH2SchemaQualifiedIndexExecutesOnRealH2() throws Exception {
            MetadataService.SecondaryIndexMeta idx = new MetadataService.SecondaryIndexMeta("idx_h2_code", true);
            idx.addColumn("code", true);
            List<String> ddls = DdlMigrationService.buildIndexDdls(
                    "biz_sch", "t_items", "", Collections.singletonList(idx), "H2", h2.sqlQuoter(), "LOWER");
            Assertions.assertEquals("CREATE UNIQUE INDEX \"biz_sch\".\"idx_h2_code\" ON \"biz_sch\".\"t_items\" (\"code\" DESC)", ddls.get(0));

            String url = "jdbc:h2:mem:p19_h2_idx_" + System.nanoTime() + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE";
            try (Connection conn = DriverManager.getConnection(url, "sa", "");
                 Statement st = conn.createStatement()) {
                st.execute("CREATE SCHEMA \"biz_sch\"");
                st.execute("CREATE TABLE \"biz_sch\".\"t_items\" (\"id\" BIGINT PRIMARY KEY, \"code\" VARCHAR(32))");
                st.execute(ddls.get(0));
            }
        }

        @Test
        void testFilterOutPkIndexesPreservesOrderForCompositeKeys() {
            MetadataService.SecondaryIndexMeta sameOrder = new MetadataService.SecondaryIndexMeta("uk_ab", true);
            sameOrder.addColumn("a", false);
            sameOrder.addColumn("b", false);

            MetadataService.SecondaryIndexMeta reversedOrder = new MetadataService.SecondaryIndexMeta("uk_ba", true);
            reversedOrder.addColumn("b", false);
            reversedOrder.addColumn("a", false);

            // Ordered List overload
            List<MetadataService.SecondaryIndexMeta> resList = DdlMigrationService.filterOutPkIndexes(
                    Arrays.asList(sameOrder, reversedOrder), Arrays.asList("a", "b"));
            Assertions.assertEquals(1, resList.size(), "UNIQUE (b, a) must be preserved when PK is (a, b)");
            Assertions.assertEquals("uk_ba", resList.get(0).getName());

            // LinkedHashSet preserves order too
            Set<String> orderedSet = new LinkedHashSet<String>(Arrays.asList("a", "b"));
            List<MetadataService.SecondaryIndexMeta> resSet = DdlMigrationService.filterOutPkIndexes(
                    Arrays.asList(sameOrder, reversedOrder), orderedSet);
            Assertions.assertEquals(1, resSet.size());
            Assertions.assertEquals("uk_ba", resSet.get(0).getName());
        }
    }

    // =========================================================================
    // P0-5 & P0-6: MYSQL SOURCE/TARGET & ORACLE RAW/DATE/FLOAT
    // =========================================================================
    @Nested
    @DisplayName("P0-5 & P0-6: MySQL Source/Target & Oracle RAW/DATE/FLOAT")
    class MysqlAndOracleTypeSeamTests {

        @Test
        void testMysqlSourceDefaultNormalizationAndConversion() {
            // MySqlDialect.normalizeMysqlDefaultValue
            Assertions.assertEquals("'ACTIVE'", MySqlDialect.normalizeMysqlDefaultValue("ACTIVE", "varchar", "", false));
            Assertions.assertEquals("'001'", MySqlDialect.normalizeMysqlDefaultValue("001", "varchar", "", false));
            Assertions.assertEquals("''", MySqlDialect.normalizeMysqlDefaultValue("", "varchar", "", false));
            Assertions.assertEquals("' '", MySqlDialect.normalizeMysqlDefaultValue(" ", "char", "", false));
            Assertions.assertEquals("'NULL'", MySqlDialect.normalizeMysqlDefaultValue("NULL", "varchar", "", false));
            Assertions.assertNull(MySqlDialect.normalizeMysqlDefaultValue("NULL", "varchar", "", true));
            Assertions.assertEquals("CURRENT_TIMESTAMP", MySqlDialect.normalizeMysqlDefaultValue("CURRENT_TIMESTAMP", "datetime", "", false));
            Assertions.assertEquals("'2025-01-01'", MySqlDialect.normalizeMysqlDefaultValue("2025-01-01", "date", "", false));
            Assertions.assertEquals("(uuid())", MySqlDialect.normalizeMysqlDefaultValue("(uuid())", "varchar", "DEFAULT_GENERATED", false));

            // DdlMigrationService.formatColumnDefault with raw unquoted MySQL defaults
            List<String> w = new ArrayList<String>();
            ColumnMeta activeCol = col("status", "varchar", CanonicalType.STRING, 20, 20, 0, 0, false, "ACTIVE", null);
            ColumnMeta codeCol = col("code", "varchar", CanonicalType.STRING, 10, 10, 0, 0, false, "001", null);
            ColumnMeta emptyCol = col("empty_s", "varchar", CanonicalType.STRING, 10, 10, 0, 0, true, "", null);
            ColumnMeta spaceCol = col("space_s", "char", CanonicalType.STRING, 1, 1, 0, 0, false, " ", null);
            ColumnMeta bitCol = col("is_ok", "bit", CanonicalType.BOOLEAN, 1, 0, 0, 0, false, "b'1'", null);

            Assertions.assertEquals("'ACTIVE'", DdlMigrationService.formatColumnDefault(
                    activeCol, "public", "", "MYSQL", "POSTGRESQL", opengauss.sqlQuoter(), "LOWER", w));
            Assertions.assertEquals("'001'", DdlMigrationService.formatColumnDefault(
                    codeCol, "public", "", "MYSQL", "POSTGRESQL", opengauss.sqlQuoter(), "LOWER", w));
            Assertions.assertEquals("''", DdlMigrationService.formatColumnDefault(
                    emptyCol, "public", "", "MYSQL", "POSTGRESQL", opengauss.sqlQuoter(), "LOWER", w));
            Assertions.assertEquals("' '", DdlMigrationService.formatColumnDefault(
                    spaceCol, "public", "", "MYSQL", "POSTGRESQL", opengauss.sqlQuoter(), "LOWER", w));
            Assertions.assertEquals("TRUE", DdlMigrationService.formatColumnDefault(
                    bitCol, "public", "", "MYSQL", "POSTGRESQL", opengauss.sqlQuoter(), "LOWER", w));
            Assertions.assertEquals("1", DdlMigrationService.formatColumnDefault(
                    bitCol, "TGT", "", "MYSQL", "ORACLE", oracle.sqlQuoter(), "UPPER", w));
            Assertions.assertTrue(w.isEmpty(), "Unexpected warnings: " + w);
        }

        @Test
        void testMysqlTargetGuardsForCommentsTextJsonDefaultsAndSequences() {
            // 1. Backslash escape in MySQL inline COMMENT + TEXT/JSON default skipping + DATE CURRENT_TIMESTAMP skipping
            TableMeta t = new TableMeta();
            t.setTableName("my_guard_tbl");
            t.setComment("Dir C:\\backup\\prod\\");
            t.getColumns().addAll(Arrays.asList(
                    col("id", "bigint", CanonicalType.BIGINT, 0, 0, 19, 0, false, null, "Path D:\\logs\\"),
                    col("d_col", "date", CanonicalType.DATE, 0, 0, 0, 0, true, "CURRENT_TIMESTAMP", null),
                    col("txt_col", "text", CanonicalType.TEXT, 0, 0, 0, 0, true, "'hello'", null),
                    col("json_col", "jsonb", CanonicalType.TEXT, 0, 0, 0, 0, true, "'{}'::jsonb", null)
            ));
            t.getPrimaryKeys().add("id");

            List<String> warnings = new ArrayList<String>();
            String ddl = DdlMigrationService.buildCreateTableDdl(
                    mysql.sqlQuoter().qualifyTable("app", "my_guard_tbl"),
                    "app", "", t, "POSTGRESQL", "MYSQL", mysql.sqlQuoter(), 1.5, "LOWER", true,
                    Collections.singleton("id"), warnings);

            Assertions.assertTrue(ddl.contains("COMMENT 'Path D:\\\\logs\\\\'"), ddl);
            Assertions.assertTrue(ddl.contains("COMMENT='Dir C:\\\\backup\\\\prod\\\\'"), ddl);
            Assertions.assertFalse(ddl.contains("`d_col` DATE DEFAULT CURRENT_TIMESTAMP"), ddl);
            Assertions.assertFalse(ddl.contains("`txt_col` LONGTEXT DEFAULT"), ddl);
            Assertions.assertFalse(ddl.contains("`json_col` JSON DEFAULT"), ddl);
            Assertions.assertEquals(3, warnings.size(), "Expected warnings for DATE CURRENT_TIMESTAMP, TEXT default, JSON default: " + warnings);

            // 2. MySQL target rejects CREATE SEQUENCE cleanly
            MetadataService.SequenceObjectMeta seq = new MetadataService.SequenceObjectMeta();
            seq.setSequenceName("seq_1");
            seq.setIncrementBy(BigDecimal.ONE);
            seq.setLastNumber(BigDecimal.ONE);
            BizException seqEx = Assertions.assertThrows(BizException.class,
                    () -> DdlMigrationService.buildCreateSequenceDdl("`app`.`seq_1`", seq, "MYSQL", 0));
            Assertions.assertEquals(ErrorCode.INVALID_PARAM, seqEx.getCode());
        }

        @Test
        void testOracleRawDateAndFloatToMysqlAndOtherTargets() {
            // Oracle RAW(16) -> MySQL VARBINARY(16) (both with CanonicalType.BYTES and legacy CanonicalType.BLOB)
            ColumnMeta rawBytes = col("guid_raw", "RAW", CanonicalType.BYTES, 16, 0, 0, 0, false, null, null);
            ColumnMeta rawLegacyBlob = col("guid_raw2", "RAW(16)", CanonicalType.BLOB, 16, 0, 0, 0, false, null, null);
            Assertions.assertEquals(CanonicalType.BYTES, oracle.typeMapper().toCanonical(rawBytes));
            Assertions.assertEquals("VARBINARY(16)", DdlMigrationService.mapColumnType(rawBytes, "ORACLE", "MYSQL", 1.5, true));
            Assertions.assertEquals("VARBINARY(16)", DdlMigrationService.mapColumnType(rawLegacyBlob, "ORACLE", "MYSQL", 1.5, true));

            // Oracle LONG RAW stays BLOB
            ColumnMeta longRaw = col("old_bin", "LONG RAW", CanonicalType.BLOB, 0, 0, 0, 0, true, null, null);
            Assertions.assertEquals(CanonicalType.BLOB, oracle.typeMapper().toCanonical(longRaw));

            // Oracle DATE (carries time) -> MySQL DATETIME
            ColumnMeta oraDate = col("created_dt", "DATE", CanonicalType.TIMESTAMP, 0, 0, 0, 0, true, null, null);
            Assertions.assertEquals("DATETIME", DdlMigrationService.mapColumnType(oraDate, "ORACLE", "MYSQL", 1.5, false));

            // Oracle FLOAT(126) & DM8 FLOAT -> DOUBLE PRECISION / DOUBLE (not 32-bit REAL!)
            ColumnMeta oraFloat126 = col("rate", "FLOAT", CanonicalType.FLOAT, 0, 0, 126, 0, true, null, null);
            ColumnMeta dmFloat = col("ratio", "FLOAT", CanonicalType.FLOAT, 0, 0, 53, 0, true, null, null);
            Assertions.assertEquals(CanonicalType.DOUBLE, oracle.typeMapper().toCanonical(oraFloat126));
            Assertions.assertEquals(CanonicalType.DOUBLE, dm8.typeMapper().toCanonical(dmFloat));
            Assertions.assertEquals("DOUBLE PRECISION", DdlMigrationService.mapColumnType(oraFloat126, "ORACLE", "POSTGRESQL", 1.5, false));
            Assertions.assertEquals("DOUBLE", DdlMigrationService.mapColumnType(oraFloat126, "ORACLE", "MYSQL", 1.5, false));
            Assertions.assertEquals("DOUBLE PRECISION", DdlMigrationService.mapColumnType(dmFloat, "DM8", "OPENGAUSS", 1.5, false));
        }
    }

    // =========================================================================
    // P1-1, P1-4, P1-5, P1-6, P1-7, P1-8, P1-10: METADATA, CASTS, SEQUENCES, CHAR
    // =========================================================================
    @Nested
    @DisplayName("P1: PG Metadata, Unbounded Numeric, Casts, Timestamps, Sequences & CHAR Semantics")
    class P1DetailedCoverageTests {

        @Test
        void testP14PgTypeModPatternAndApplyPgTypeMetadata() {
            // character(3 char)
            ColumnMeta cChar = new ColumnMeta();
            MetadataService.applyPgTypeMetadata(cChar, "character(3 char)", "bpchar");
            Assertions.assertEquals("bpchar", cChar.getNativeType());
            Assertions.assertEquals(3, cChar.getLength());
            Assertions.assertEquals(3, cChar.getCharLength());
            Assertions.assertEquals("C", cChar.getCharUsed());

            // character varying(1000 byte)
            ColumnMeta cVarchar = new ColumnMeta();
            MetadataService.applyPgTypeMetadata(cVarchar, "character varying(1000 byte)", "varchar");
            Assertions.assertEquals("varchar", cVarchar.getNativeType());
            Assertions.assertEquals(1000, cVarchar.getLength());
            Assertions.assertEquals("B", cVarchar.getCharUsed());

            // Unbounded character varying -> Integer.MAX_VALUE -> TEXT/CLOB/LONGTEXT (never VARCHAR(383)!)
            ColumnMeta cUnbounded = new ColumnMeta();
            cUnbounded.setCanonicalType(CanonicalType.STRING);
            MetadataService.applyPgTypeMetadata(cUnbounded, "character varying", "varchar");
            Assertions.assertEquals(Integer.MAX_VALUE, cUnbounded.getLength());
            Assertions.assertEquals("TEXT", DdlMigrationService.mapColumnType(cUnbounded, "POSTGRESQL", "POSTGRESQL", 1.5, false));
            Assertions.assertEquals("CLOB", DdlMigrationService.mapColumnType(cUnbounded, "OPENGAUSS", "DM8", 1.5, false));
            Assertions.assertEquals("LONGTEXT", DdlMigrationService.mapColumnType(cUnbounded, "POSTGRESQL", "MYSQL", 1.5, false));

            // timestamp(6) & timestamptz(6) preserve precision
            ColumnMeta cTs = new ColumnMeta();
            MetadataService.applyPgTypeMetadata(cTs, "timestamp(6) without time zone", "timestamp");
            Assertions.assertEquals("timestamp(6)", cTs.getNativeType());
            Assertions.assertEquals(6, cTs.getScale());

            ColumnMeta cTstz = new ColumnMeta();
            MetadataService.applyPgTypeMetadata(cTstz, "timestamp(6) with time zone", "timestamptz");
            Assertions.assertEquals("timestamptz(6)", cTstz.getNativeType());
            Assertions.assertEquals(6, cTstz.getScale());
        }

        @Test
        void testP15UnboundedNumericSentinelsNotTruncatedTo38Zero() {
            ColumnMeta pgSentinel = col("n1", "numeric", CanonicalType.DECIMAL, 0, 0, 131089, 0, true, null, null);
            ColumnMeta h2Sentinel = col("n2", "numeric", CanonicalType.DECIMAL, 0, 0, 100000, 0, true, null, null);
            ColumnMeta oraNeg127 = col("n3", "number", CanonicalType.DECIMAL, 0, 0, 0, -127, true, null, null);

            for (ColumnMeta cm : Arrays.asList(pgSentinel, h2Sentinel, oraNeg127)) {
                Assertions.assertEquals("NUMERIC", DdlMigrationService.mapColumnType(cm, "POSTGRESQL", "POSTGRESQL", 1.5, false));
                Assertions.assertEquals("NUMBER", DdlMigrationService.mapColumnType(cm, "POSTGRESQL", "ORACLE", 1.5, false));
                Assertions.assertEquals("NUMBER", DdlMigrationService.mapColumnType(cm, "POSTGRESQL", "DM8", 1.5, false));
                Assertions.assertNotEquals("NUMERIC(38,0)", DdlMigrationService.mapColumnType(cm, "POSTGRESQL", "POSTGRESQL", 1.5, false));
            }
        }

        @Test
        void testP16TimestamptzShortOffsetZQuotedTypesAndCrossEngineGuard() {
            List<String> w = new ArrayList<String>();
            // +08 and Z offsets
            Assertions.assertEquals("TIMESTAMP '2025-01-01 12:00:00+08:00'",
                    DdlMigrationService.formatColumnDefault(
                            defaultCol("ts1", "'2025-01-01 12:00:00+08'::timestamptz"),
                            "TGT", "", "OPENGAUSS", "ORACLE", oracle.sqlQuoter(), "UPPER", w));
            Assertions.assertEquals("TIMESTAMP '2025-01-01 12:00:00+00:00'",
                    DdlMigrationService.formatColumnDefault(
                            defaultCol("ts2", "'2025-01-01 12:00:00Z'::timestamp with time zone"),
                            "TGT", "", "POSTGRESQL", "DM8", dm8.sqlQuoter(), "UPPER", w));
            Assertions.assertEquals("TIMESTAMP '2025-01-01 12:00:00+08:00'",
                    DdlMigrationService.formatColumnDefault(
                            defaultCol("ts3", "'2025-01-01 12:00:00+08'::timestamptz (6)"),
                            "TGT", "", "OPENGAUSS", "DM8", dm8.sqlQuoter(), "UPPER", w));
            // MySQL DATETIME has no timezone -> timestamptz default safely skipped with warning
            List<String> mysqlTzW = new ArrayList<String>();
            Assertions.assertNull(
                    DdlMigrationService.formatColumnDefault(
                            defaultCol("ts3_my", "'2025-01-01 12:00:00+08'::timestamptz (6)"),
                            "tgt", "", "OPENGAUSS", "MYSQL", mysql.sqlQuoter(), "LOWER", mysqlTzW));
            Assertions.assertEquals(1, mysqlTzW.size());

            // Quoted type with precision '0'::"numeric"(18,2)
            Assertions.assertEquals("0",
                    DdlMigrationService.formatColumnDefault(
                            defaultCol("amt", "'0'::\"numeric\"(18,2)"),
                            "TGT", "", "POSTGRESQL", "ORACLE", oracle.sqlQuoter(), "UPPER", w));
            Assertions.assertTrue(w.isEmpty(), "Unexpected warnings: " + w);

            // Spaced array type text[ ] -> heterogeneous must skip with warning (not strip to plain string!)
            List<String> arrW = new ArrayList<String>();
            Assertions.assertNull(DdlMigrationService.formatColumnDefault(
                    defaultCol("tags", "'{a,b}'::text[ ]"),
                    "TGT", "", "POSTGRESQL", "DM8", dm8.sqlQuoter(), "UPPER", arrW));
            Assertions.assertEquals(1, arrW.size());

            // Cross-engine OPENGAUSS -> POSTGRESQL blocks GaussDB-specific expressions (nvl, empty_clob, sys_guid)
            for (String gaussOnly : Arrays.asList("nvl('a', 'b')", "empty_clob()", "sys_guid()")) {
                List<String> crossW = new ArrayList<String>();
                Assertions.assertNull(DdlMigrationService.formatColumnDefault(
                        defaultCol("c_og", gaussOnly), "public", "", "OPENGAUSS", "POSTGRESQL", opengauss.sqlQuoter(), "LOWER", crossW),
                        "OPENGAUSS->POSTGRESQL must block GaussDB-only default: " + gaussOnly);
                Assertions.assertEquals(1, crossW.size());
            }
        }

        @Test
        void testP17TimeWithTimeZoneAndTimestampPrecisionPreservation() {
            // TIME WITH TIME ZONE stays time (NEVER TIMESTAMP WITH TIME ZONE!)
            ColumnMeta timetz = col("t_tz", "time(6) with time zone", CanonicalType.TIME, 0, 0, 6, 6, true, null, null);
            Assertions.assertEquals("TIME(6) WITH TIME ZONE", DdlMigrationService.mapColumnType(timetz, "POSTGRESQL", "POSTGRESQL", 1.5, false));
            Assertions.assertEquals("TIME(6) WITH TIME ZONE", DdlMigrationService.mapColumnType(timetz, "POSTGRESQL", "DM8", 1.5, false));
            Assertions.assertEquals("VARCHAR2(24)", DdlMigrationService.mapColumnType(timetz, "POSTGRESQL", "ORACLE", 1.5, false));
            Assertions.assertEquals("TIME(6)", DdlMigrationService.mapColumnType(timetz, "POSTGRESQL", "MYSQL", 1.5, false));

            // TIMESTAMP(6) preserves (6) across dialects
            ColumnMeta ts6 = col("ts6", "timestamp(6)", CanonicalType.TIMESTAMP, 0, 0, 6, 6, true, null, null);
            Assertions.assertEquals("TIMESTAMP(6)", DdlMigrationService.mapColumnType(ts6, "POSTGRESQL", "POSTGRESQL", 1.5, false));
            Assertions.assertEquals("TIMESTAMP(6)", DdlMigrationService.mapColumnType(ts6, "POSTGRESQL", "ORACLE", 1.5, false));
            Assertions.assertEquals("TIMESTAMP(6)", DdlMigrationService.mapColumnType(ts6, "POSTGRESQL", "DM8", 1.5, false));
            Assertions.assertEquals("DATETIME(6)", DdlMigrationService.mapColumnType(ts6, "POSTGRESQL", "MYSQL", 1.5, false));
            Assertions.assertEquals("TIMESTAMP(6)", DdlMigrationService.mapColumnType(ts6, "POSTGRESQL", "H2", 1.5, false));
        }

        @Test
        void testP11AndP18SequenceNextNumberAndBoundsConflictPrevention() {
            // P1-1: computePgNextSequenceNumber
            Assertions.assertEquals(BigDecimal.valueOf(10000365L),
                    MetadataService.computePgNextSequenceNumber(BigDecimal.valueOf(10000364L), BigDecimal.ONE, BigDecimal.ONE, true));
            Assertions.assertEquals(BigDecimal.valueOf(495L),
                    MetadataService.computePgNextSequenceNumber(BigDecimal.valueOf(500L), BigDecimal.valueOf(1000L), BigDecimal.valueOf(-5L), true));
            Assertions.assertEquals(BigDecimal.valueOf(100L),
                    MetadataService.computePgNextSequenceNumber(BigDecimal.valueOf(100L), BigDecimal.valueOf(100L), BigDecimal.ONE, false));
            Assertions.assertEquals(BigDecimal.valueOf(50L),
                    MetadataService.computePgNextSequenceNumber(null, BigDecimal.valueOf(50L), BigDecimal.ONE, false));

            // P1-8: Ascending with negative startVal & clamped minValue -> explicit MINVALUE (no ORA-04006)
            MetadataService.SequenceObjectMeta negStartAsc = new MetadataService.SequenceObjectMeta();
            negStartAsc.setSequenceName("SEQ_NEG_ASC");
            negStartAsc.setIncrementBy(BigDecimal.ONE);
            negStartAsc.setMinValue(new BigDecimal("-9999999999999999999999999999"));
            negStartAsc.setMaxValue(new BigDecimal("9999999999999999999999999999"));
            negStartAsc.setLastNumber(BigDecimal.valueOf(-50));
            negStartAsc.setCacheSize(BigDecimal.valueOf(10));
            negStartAsc.setCycle(false);

            String oraNegAsc = DdlMigrationService.buildCreateSequenceDdl("\"S\".\"SEQ_NEG_ASC\"", negStartAsc, "ORACLE", 0);
            Assertions.assertTrue(oraNegAsc.contains("MINVALUE -9223372036854775807"), oraNegAsc);
            Assertions.assertFalse(oraNegAsc.contains("NOMINVALUE"), oraNegAsc);

            // P1-8: Ascending CYCLE with huge Oracle maxValue -> explicit MAXVALUE (no ORA-04015)
            MetadataService.SequenceObjectMeta cycleAsc = new MetadataService.SequenceObjectMeta();
            cycleAsc.setSequenceName("SEQ_CYC_ASC");
            cycleAsc.setIncrementBy(BigDecimal.ONE);
            cycleAsc.setMinValue(BigDecimal.ONE);
            cycleAsc.setMaxValue(new BigDecimal("9999999999999999999999999999"));
            cycleAsc.setLastNumber(BigDecimal.TEN);
            cycleAsc.setCacheSize(new BigDecimal("18446744073709551716")); // 2^64 + 100
            cycleAsc.setCycle(true);

            String dmCycle = DdlMigrationService.buildCreateSequenceDdl("\"S\".\"SEQ_CYC_ASC\"", cycleAsc, "DM8", 0);
            Assertions.assertTrue(dmCycle.contains("MAXVALUE 9223372036854775807"), dmCycle);
            Assertions.assertTrue(dmCycle.contains("CACHE " + Integer.MAX_VALUE), dmCycle);
            Assertions.assertTrue(dmCycle.endsWith("CYCLE"), dmCycle);
        }

        @Test
        void testP110OracleVarchar2CharSemanticsToDm83xSafe() {
            ColumnMeta oraChar10 = col("cn_name", "VARCHAR2", CanonicalType.STRING, 10, 10, 0, 0, true, null, null);
            oraChar10.setCharUsed("C");
            Assertions.assertEquals("VARCHAR2(30)", DdlMigrationService.mapColumnType(oraChar10, "ORACLE", "DM8", 1.5, false));
            Assertions.assertEquals("VARCHAR2(30)", DdlMigrationService.mapColumnType(oraChar10, "ORACLE", "ORACLE", 1.5, false));
        }

        @Test
        void testP114ListSequencesSupportsH2AndThrowsWithoutPoisoningCacheOnError() throws Exception {
            DatasourceService dsService = Mockito.mock(DatasourceService.class);
            DynamicDataSourceManager dsManager = Mockito.mock(DynamicDataSourceManager.class);
            DialectRegistry dialectRegistry = new DialectRegistry(Arrays.asList(oracle, dm8, opengauss, mysql, h2));
            MetadataService metadataService = new MetadataService(
                    dsService, Mockito.mock(MigProjectMapper.class), dsManager, dialectRegistry);

            // 1. Real H2 sequence discovery skips SYSTEM_SEQUENCE_*
            String h2Url = "jdbc:h2:mem:p114_seq_" + System.nanoTime() + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE";
            try (Connection setup = DriverManager.getConnection(h2Url, "sa", "");
                 Statement st = setup.createStatement()) {
                st.execute("CREATE SCHEMA \"app\"");
                st.execute("CREATE SEQUENCE \"app\".\"seq_biz_01\" START WITH 100 INCREMENT BY 2");
                st.execute("CREATE TABLE \"app\".\"t_id\" (\"id\" BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY)");

                MigDatasource h2Ds = new MigDatasource();
                h2Ds.setId(501L);
                h2Ds.setDbType("H2");
                Mockito.when(dsService.getEntityRaw(501L)).thenReturn(h2Ds);
                Mockito.when(dsManager.getConnection(h2Ds)).thenAnswer(inv -> DriverManager.getConnection(h2Url, "sa", ""));

                List<MetadataService.SequenceObjectMeta> seqs = metadataService.listSequences(501L, "app", true);
                Assertions.assertEquals(1, seqs.size(), "Expected only user sequence, got: " + seqs);
                Assertions.assertEquals("seq_biz_01", seqs.get(0).getSequenceName());
            }

            // 2. Offline DB throws BizException(DATASOURCE_CONN_ERR) and does NOT cache []
            MigDatasource brokenDs = new MigDatasource();
            brokenDs.setId(502L);
            brokenDs.setDbType("POSTGRESQL");
            Mockito.when(dsService.getEntityRaw(502L)).thenReturn(brokenDs);
            Mockito.when(dsManager.getConnection(brokenDs)).thenThrow(new SQLException("Connection refused"));

            BizException ex = Assertions.assertThrows(BizException.class,
                    () -> metadataService.listSequences(502L, "public", true));
            Assertions.assertEquals(ErrorCode.DATASOURCE_CONN_ERR, ex.getCode());
        }
    }

    // =========================================================================
    // P1-2 & P2-2 & P2-4: SERVICE API VALIDATION, DROP MATCH & COMMENT BATCHING
    // =========================================================================
    @Nested
    @DisplayName("P1-2, P2-2 & P2-4: Service API Validation, Drop Guard & Comment Consistency")
    class ServiceApiValidationAndExecutionTests {

        private DdlMigrationService buildService(ProjectService projectService,
                                                 DatasourceService datasourceService,
                                                 MetadataService metadataService,
                                                 DynamicDataSourceManager dsManager,
                                                 MigDdlHistoryMapper historyMapper,
                                                 AuditLogService auditLogService) {
            DialectRegistry registry = new DialectRegistry(Arrays.asList(oracle, dm8, opengauss, mysql, h2));
            SqlSessionFactory sqlSessionFactory = Mockito.mock(SqlSessionFactory.class);
            SqlSession batchSession = Mockito.mock(SqlSession.class);
            Mockito.when(sqlSessionFactory.openSession(ExecutorType.BATCH, false)).thenReturn(batchSession);
            Mockito.when(batchSession.getMapper(MigDdlHistoryMapper.class)).thenReturn(historyMapper);
            return new DdlMigrationService(
                    projectService, datasourceService, metadataService,
                    dsManager, registry, historyMapper, auditLogService, sqlSessionFactory);
        }

        @Test
        void testListHistory404PreviewBlank400AndDedupSourceTables() {
            ProjectService projectService = Mockito.mock(ProjectService.class);
            DatasourceService datasourceService = Mockito.mock(DatasourceService.class);
            MetadataService metadataService = Mockito.mock(MetadataService.class);
            DynamicDataSourceManager dsManager = Mockito.mock(DynamicDataSourceManager.class);
            MigDdlHistoryMapper historyMapper = Mockito.mock(MigDdlHistoryMapper.class);
            AuditLogService auditLogService = Mockito.mock(AuditLogService.class);

            DdlMigrationService svc = buildService(projectService, datasourceService, metadataService, dsManager, historyMapper, auditLogService);

            // 1. listHistory on non-existent project -> 40401
            Mockito.when(projectService.getById(9999L))
                    .thenThrow(new BizException(ErrorCode.NOT_FOUND, "项目不存在"));
            BizException notFound = Assertions.assertThrows(BizException.class, () -> svc.listHistory(9999L));
            Assertions.assertEquals(ErrorCode.NOT_FOUND, notFound.getCode());

            // 2. preview with blank sourceTables -> 40001
            DdlMigrationService.DdlPreviewReq blankReq = new DdlMigrationService.DdlPreviewReq();
            blankReq.setSourceTables(Arrays.asList("", "   ", null));
            BizException blankEx = Assertions.assertThrows(BizException.class, () -> svc.preview(1L, blankReq));
            Assertions.assertEquals(ErrorCode.INVALID_PARAM, blankEx.getCode());

            // 3. preview deduplicates sourceTables preserving order
            MigProject proj = new MigProject();
            proj.setId(1L);
            proj.setSourceDsId(10L);
            proj.setTargetDsId(20L);
            proj.setSourceSchema("src");
            proj.setTargetSchema("tgt");
            MigDatasource srcDs = new MigDatasource();
            srcDs.setId(10L);
            srcDs.setDbType("POSTGRESQL");
            MigDatasource tgtDs = new MigDatasource();
            tgtDs.setId(20L);
            tgtDs.setDbType("POSTGRESQL");

            Mockito.when(projectService.getById(1L)).thenReturn(proj);
            Mockito.when(datasourceService.getEntityRaw(10L)).thenReturn(srcDs);
            Mockito.when(datasourceService.getEntityRaw(20L)).thenReturn(tgtDs);
            Mockito.when(metadataService.listTables(20L, "tgt", false)).thenReturn(Collections.<TableSummary>emptyList());

            TableMeta tA = new TableMeta();
            tA.setTableName("t_a");
            tA.getColumns().add(col("id", "int8", CanonicalType.BIGINT, 0, 0, 19, 0, false, null, null));
            TableMeta tB = new TableMeta();
            tB.setTableName("t_b");
            tB.getColumns().add(col("id", "int8", CanonicalType.BIGINT, 0, 0, 19, 0, false, null, null));

            Map<String, TableMeta> metaMap = new LinkedHashMap<String, TableMeta>();
            metaMap.put("T_A", tA);
            metaMap.put("T_B", tB);
            Mockito.when(metadataService.inspectTablesBatch(Mockito.eq(10L), Mockito.eq("src"), Mockito.anyList(), Mockito.eq(false)))
                    .thenReturn(metaMap);
            Mockito.when(metadataService.inspectSecondaryIndexesBatch(Mockito.eq(10L), Mockito.eq("src"), Mockito.anyList(), Mockito.eq(false)))
                    .thenReturn(Collections.<String, List<MetadataService.SecondaryIndexMeta>>emptyMap());

            DdlMigrationService.DdlPreviewReq dupReq = new DdlMigrationService.DdlPreviewReq();
            dupReq.setSourceTables(Arrays.asList("t_a", "T_A", " t_b ", "t_a"));
            List<DdlMigrationService.DdlTablePreview> previews = svc.preview(1L, dupReq);
            Assertions.assertEquals(2, previews.size(), "Duplicate sourceTables must be deduplicated");
            Assertions.assertEquals("t_a", previews.get(0).getSourceTable());
            Assertions.assertEquals("t_b", previews.get(1).getSourceTable());
        }

        @Test
        void testExecuteDropIfExistsMismatchRejectedAndCommentBatchCountConsistent() throws Exception {
            ProjectService projectService = Mockito.mock(ProjectService.class);
            DatasourceService datasourceService = Mockito.mock(DatasourceService.class);
            MetadataService metadataService = Mockito.mock(MetadataService.class);
            DynamicDataSourceManager dsManager = Mockito.mock(DynamicDataSourceManager.class);
            MigDdlHistoryMapper historyMapper = Mockito.mock(MigDdlHistoryMapper.class);
            AuditLogService auditLogService = Mockito.mock(AuditLogService.class);

            DdlMigrationService svc = buildService(projectService, datasourceService, metadataService, dsManager, historyMapper, auditLogService);

            MigProject proj = new MigProject();
            proj.setId(2L);
            proj.setSourceDsId(10L);
            proj.setTargetDsId(20L);
            proj.setTargetSchema("tgt_s");
            MigDatasource tgtDs = new MigDatasource();
            tgtDs.setId(20L);
            tgtDs.setDbType("POSTGRESQL");

            Mockito.when(projectService.getById(2L)).thenReturn(proj);
            Mockito.when(datasourceService.getEntityRaw(20L)).thenReturn(tgtDs);

            // 1. P1-2: dropIfExists=true with mismatched targetTable -> 40001
            DdlMigrationService.DdlExecuteItem mismatch = new DdlMigrationService.DdlExecuteItem();
            mismatch.setSourceTable("t_src");
            mismatch.setTargetTable("t_wrong");
            mismatch.setSqls(Collections.singletonList("CREATE TABLE \"tgt_s\".\"t_actual\" (\"id\" BIGINT)"));

            DdlMigrationService.DdlExecuteReq dropReq = new DdlMigrationService.DdlExecuteReq();
            dropReq.setDdlType("CREATE_TABLE");
            dropReq.setDropIfExists(true);
            dropReq.setItems(Collections.singletonList(mismatch));

            BizException mismatchEx = Assertions.assertThrows(BizException.class, () -> svc.execute(2L, dropReq));
            Assertions.assertEquals(ErrorCode.INVALID_PARAM, mismatchEx.getCode());

            // 2. P2-4: execute with empty/blank SQLs -> 40001
            DdlMigrationService.DdlExecuteItem emptyItem = new DdlMigrationService.DdlExecuteItem();
            emptyItem.setSourceTable("t_src");
            emptyItem.setTargetTable("t_actual");
            emptyItem.setSqls(Arrays.asList("", "   "));
            DdlMigrationService.DdlExecuteReq emptyReq = new DdlMigrationService.DdlExecuteReq();
            emptyReq.setDdlType("ALL");
            emptyReq.setItems(Collections.singletonList(emptyItem));
            BizException emptyEx = Assertions.assertThrows(BizException.class, () -> svc.execute(2L, emptyReq));
            Assertions.assertEquals(ErrorCode.INVALID_PARAM, emptyEx.getCode());

            // 3. P2-2: 1 CREATE TABLE + 3 COMMENT ON on real H2 (MODE=PostgreSQL) -> succeeded=4, details=4, history=4!
            String h2Url = "jdbc:h2:mem:p22_comment_" + System.nanoTime() + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE";
            try (Connection setup = DriverManager.getConnection(h2Url, "sa", "");
                 Statement st = setup.createStatement()) {
                st.execute("CREATE SCHEMA \"tgt_s\"");

                Mockito.when(dsManager.getConnection(tgtDs))
                        .thenAnswer(inv -> DriverManager.getConnection(h2Url, "sa", ""));
                List<MigDdlHistory> savedHistories = new ArrayList<MigDdlHistory>();
                Mockito.when(historyMapper.insert(Mockito.any(MigDdlHistory.class))).thenAnswer(inv -> {
                    savedHistories.add(inv.getArgument(0));
                    return 1;
                });

                DdlMigrationService.DdlExecuteItem okItem = new DdlMigrationService.DdlExecuteItem();
                okItem.setSourceTable("t_comm");
                okItem.setTargetTable("t_comm");
                okItem.setSqls(Arrays.asList(
                        "CREATE TABLE \"tgt_s\".\"t_comm\" (\"id\" BIGINT PRIMARY KEY, \"c1\" VARCHAR(20), \"c2\" VARCHAR(20))",
                        "COMMENT ON TABLE \"tgt_s\".\"t_comm\" IS 'table comment'",
                        "COMMENT ON COLUMN \"tgt_s\".\"t_comm\".\"c1\" IS 'col 1 comment'",
                        "COMMENT ON COLUMN \"tgt_s\".\"t_comm\".\"c2\" IS 'col 2 comment'"
                ));

                DdlMigrationService.DdlExecuteReq okReq = new DdlMigrationService.DdlExecuteReq();
                okReq.setDdlType("ALL");
                okReq.setDropIfExists(true);
                okReq.setItems(Collections.singletonList(okItem));

                DdlMigrationService.DdlExecuteResult res = svc.execute(2L, okReq);
                Assertions.assertEquals(0, res.getFailed(), "Expected 0 failures: " + res.getDetails());
                Assertions.assertEquals(4, res.getSucceeded(), "Expected 1 table + 3 comments = 4 succeeded");
                Assertions.assertEquals(4, res.getDetails().size(), "Details count must match succeeded count");
                // Histories include 1 DROP_TABLE + 1 CREATE_TABLE + 3 COMMENT = 5
                Assertions.assertEquals(5, savedHistories.size(), "Expected DROP_TABLE + CREATE_TABLE + 3 COMMENT histories");
                Assertions.assertEquals("DROP_TABLE", savedHistories.get(0).getDdlType());
                Assertions.assertEquals("CREATE_TABLE", savedHistories.get(1).getDdlType());
                Assertions.assertEquals("COMMENT", savedHistories.get(2).getDdlType());
                Assertions.assertEquals("COMMENT", savedHistories.get(3).getDdlType());
                Assertions.assertEquals("COMMENT", savedHistories.get(4).getDdlType());
            }
        }
    }
}
