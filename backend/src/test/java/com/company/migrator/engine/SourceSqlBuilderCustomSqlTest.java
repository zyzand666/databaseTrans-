package com.company.migrator.engine;

import com.company.migrator.dto.dsl.MappingJobDsl;
import com.company.migrator.spi.impl.generic.GenericSqlQuoter;
import com.company.migrator.spi.impl.generic.H2Dialect;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

class SourceSqlBuilderCustomSqlTest {

    @Test
    void testCustomSqlAutoSwitchesSessionSchemaForUnqualifiedTables() throws Exception {
        String url = "jdbc:h2:mem:custom_sql_schema_test_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1";
        try (Connection conn = DriverManager.getConnection(url, "sa", "")) {
            try (Statement st = conn.createStatement()) {
                st.execute("CREATE SCHEMA HZYH");
                st.execute("CREATE TABLE HZYH.FB_CONTRACTS (BID VARCHAR(32), CONTRACT_NO VARCHAR(64))");
                st.execute("CREATE TABLE HZYH.FB_BUSINESS (BID VARCHAR(32), BIZ_NAME VARCHAR(64))");
                st.execute("INSERT INTO HZYH.FB_CONTRACTS VALUES ('B001', 'CT-2026-001')");
                st.execute("INSERT INTO HZYH.FB_BUSINESS VALUES ('B001', '流动资金贷款')");
            }

            // Default session schema is PUBLIC; unqualified query must resolve via project sourceSchema=HZYH
            MappingJobDsl.SourceSpec spec = new MappingJobDsl.SourceSpec();
            spec.setMode("CUSTOM_SQL");
            spec.setCustomSql("SELECT fs.BID, fs.CONTRACT_NO, fb.BIZ_NAME FROM FB_CONTRACTS fs LEFT JOIN FB_BUSINESS fb ON fs.BID = fb.BID");

            SourceSqlBuilder.CompiledSourceSql compiled = SourceSqlBuilder.build(
                    spec, "HZYH", conn, null, new GenericSqlQuoter("\"", "SELECT 1"));

            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery(compiled.getSql())) {
                Assertions.assertTrue(rs.next());
                Assertions.assertEquals("B001", rs.getString("BID"));
                Assertions.assertEquals("CT-2026-001", rs.getString("CONTRACT_NO"));
                Assertions.assertEquals("流动资金贷款", rs.getString("BIZ_NAME"));
            }
        }
    }

    @Test
    void testCustomSqlLeftJoinSelectStarAutoDisambiguatesDuplicateColumns() throws Exception {
        String url = "jdbc:h2:mem:custom_sql_disambig_test_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1";
        H2Dialect h2 = new H2Dialect();
        try (Connection conn = DriverManager.getConnection(url, "sa", "")) {
            try (Statement st = conn.createStatement()) {
                st.execute("CREATE SCHEMA HZYH");
                st.execute("CREATE TABLE HZYH.FB_CONTRACTS (BID VARCHAR(32), STATUS VARCHAR(16), CONTRACT_NO VARCHAR(64))");
                st.execute("CREATE TABLE HZYH.FB_BUSINESS (BID VARCHAR(32), STATUS VARCHAR(16), BIZ_NAME VARCHAR(64))");
                st.execute("INSERT INTO HZYH.FB_CONTRACTS VALUES ('B001', 'A', 'CT-2026-001')");
                st.execute("INSERT INTO HZYH.FB_BUSINESS VALUES ('B001', 'B', '流动资金贷款')");
            }

            // 1. SELECT * with LEFT JOIN & duplicate BID/STATUS columns
            MappingJobDsl.SourceSpec specStar = new MappingJobDsl.SourceSpec();
            specStar.setMode("CUSTOM_SQL");
            specStar.setCustomSql("SELECT * FROM FB_CONTRACTS fs LEFT JOIN FB_BUSINESS fb ON fs.BID = fb.BID");

            SourceSqlBuilder.CompiledSourceSql compiledStar = SourceSqlBuilder.build(
                    specStar, "HZYH", conn, h2.metadataInspector(), h2.sqlQuoter());
            Assertions.assertFalse(compiledStar.getDisambiguatedColumns().isEmpty());
            Assertions.assertTrue(compiledStar.getColumnAliases().contains("BID"));
            Assertions.assertTrue(compiledStar.getColumnAliases().contains("fb_BID"));
            Assertions.assertTrue(compiledStar.getColumnAliases().contains("STATUS"));
            Assertions.assertTrue(compiledStar.getColumnAliases().contains("fb_STATUS"));

            // Must execute cleanly even when wrapped in subquery via wrapLimit (no duplicate column error)
            String wrapped = h2.sqlQuoter().wrapLimit(compiledStar.getSql(), 10);
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery(wrapped)) {
                Assertions.assertTrue(rs.next());
                Assertions.assertEquals("B001", rs.getString("BID"));
                Assertions.assertEquals("A", rs.getString("STATUS"));
                Assertions.assertEquals("B001", rs.getString("fb_BID"));
                Assertions.assertEquals("B", rs.getString("fb_STATUS"));
                Assertions.assertEquals("流动资金贷款", rs.getString("BIZ_NAME"));
            }

            // 2. Explicit duplicate columns without aliases: SELECT fs.BID, fb.BID, fs.STATUS, fb.STATUS
            MappingJobDsl.SourceSpec specExplicit = new MappingJobDsl.SourceSpec();
            specExplicit.setMode("CUSTOM_SQL");
            specExplicit.setCustomSql("SELECT fs.BID, fb.BID, fs.STATUS, fb.STATUS FROM FB_CONTRACTS fs LEFT JOIN FB_BUSINESS fb ON fs.BID = fb.BID");
            SourceSqlBuilder.CompiledSourceSql compiledExp = SourceSqlBuilder.build(
                    specExplicit, "HZYH", conn, h2.metadataInspector(), h2.sqlQuoter());
            String wrappedExp = h2.sqlQuoter().wrapLimit(compiledExp.getSql(), 10);
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery(wrappedExp)) {
                ResultSetMetaData rsmd = rs.getMetaData();
                List<String> labels = SourceSqlBuilder.extractUniqueColumnLabels(rsmd, compiledExp.getColumnAliases());
                Assertions.assertEquals(4, labels.size());
                Assertions.assertEquals("BID", labels.get(0));
                Assertions.assertEquals("fb_BID", labels.get(1));
                Assertions.assertEquals("STATUS", labels.get(2));
                Assertions.assertEquals("fb_STATUS", labels.get(3));
            }
        }
    }

    @Test
    void testJoinModeMultiConditionOnAndLeadingKeywordNormalization() throws Exception {
        String url = "jdbc:h2:mem:join_multi_on_test_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1";
        H2Dialect h2 = new H2Dialect();
        try (Connection conn = DriverManager.getConnection(url, "sa", "")) {
            try (Statement st = conn.createStatement()) {
                st.execute("CREATE TABLE T_MAIN (ID INT PRIMARY KEY, STATUS VARCHAR(8), NAME VARCHAR(32))");
                st.execute("CREATE TABLE T_EXT (ID INT PRIMARY KEY, MAIN_ID INT, STATUS VARCHAR(8), TAG VARCHAR(32))");
                st.execute("INSERT INTO T_MAIN VALUES (1, '1', 'Alice'), (2, '0', 'Bob')");
                st.execute("INSERT INTO T_EXT VALUES (10, 1, '1', 'VIP'), (11, 1, '0', 'OLD')");
            }

            MappingJobDsl.SourceSpec spec = new MappingJobDsl.SourceSpec();
            spec.setMode("JOIN");
            MappingJobDsl.TableRef base = new MappingJobDsl.TableRef();
            base.setSchema("PUBLIC");
            base.setTable("T_MAIN");
            base.setAlias("t0");
            spec.setBaseTable(base);

            MappingJobDsl.JoinSpec join = new MappingJobDsl.JoinSpec();
            join.setType("LEFT_JOIN");
            join.setSchema("PUBLIC");
            join.setTable("T_EXT");
            join.setAlias("j1");
            // Multi-condition ON with parentheses and accidental leading "ON "
            join.setOn("ON (t0.ID = j1.MAIN_ID AND j1.STATUS = '1')");
            spec.setJoins(Collections.singletonList(join));
            // Accidental leading "WHERE "
            spec.setWhereClause("WHERE t0.STATUS = '1'");

            SourceSqlBuilder.CompiledSourceSql compiled = SourceSqlBuilder.build(
                    spec, "PUBLIC", conn, h2.metadataInspector(), h2.sqlQuoter());
            Assertions.assertFalse(compiled.getSql().toUpperCase().contains("ON ON"));
            Assertions.assertFalse(compiled.getSql().toUpperCase().contains("WHERE WHERE"));

            String previewSql = h2.sqlQuoter().wrapLimit(compiled.getSql(), 10);
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery(previewSql)) {
                Assertions.assertTrue(rs.next());
                Assertions.assertEquals("Alice", rs.getString("t0.NAME"));
                Assertions.assertEquals("VIP", rs.getString("j1.TAG"));
                Assertions.assertFalse(rs.next());
            }

            // Diagnose ambiguous column in JOIN ON when alias is omitted (both Oracle ORA-00918 and H2 Ambiguous column name)
            join.setOn("t0.ID = j1.MAIN_ID AND STATUS = '1'");
            String diag = SourceSqlBuilder.formatSourceSqlErrorHint(
                    new RuntimeException("ORA-00918: 未明确定义列"), spec, "PUBLIC", conn, h2.metadataInspector());
            Assertions.assertTrue(diag.contains("STATUS"));
            Assertions.assertTrue(diag.contains("t0/j1"));

            String diagH2 = SourceSqlBuilder.formatSourceSqlErrorHint(
                    new RuntimeException("Ambiguous column name \"STATUS\" [90059-214]"), spec, "PUBLIC", conn, h2.metadataInspector());
            Assertions.assertTrue(diagH2.contains("STATUS"));
            Assertions.assertTrue(diagH2.contains("t0/j1"));
            Assertions.assertTrue(SourceSqlBuilder.isDuplicateColumnError(new RuntimeException("Ambiguous column name \"CUST_ID\"")));
        }
    }

    @Test
    void testFormatCustomSqlErrorHintForOra00918AndOra00942() {
        String hint918 = SourceSqlBuilder.formatCustomSqlErrorHint(
                new RuntimeException("ORA-00918: 未明确定义列"), "HZYH");
        Assertions.assertTrue(hint918.contains("ORA-00918"));
        Assertions.assertTrue(hint918.contains("AS 别名"));

        String hint942 = SourceSqlBuilder.formatCustomSqlErrorHint(
                new RuntimeException("ORA-00942: 表或视图不存在"), "HZYH");
        Assertions.assertTrue(hint942.contains("ORA-00942"));
        Assertions.assertTrue(hint942.contains("HZYH"));

        String hint1789 = SourceSqlBuilder.formatCustomSqlErrorHint(
                new RuntimeException("ORA-01789: query block has incorrect number of result columns"), "NSTCSA");
        Assertions.assertTrue(hint1789.contains("ORA-01789"));
        Assertions.assertTrue(hint1789.contains("UNION ALL"));
    }

    @Test
    void testWithCteAndTrailingCommentWrapLimitAndFallbackDetection() throws Exception {
        String url = "jdbc:h2:mem:custom_sql_cte_test_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1";
        H2Dialect h2 = new H2Dialect();
        try (Connection conn = DriverManager.getConnection(url, "sa", "")) {
            try (Statement st = conn.createStatement()) {
                st.execute("CREATE TABLE T_NODE (ID INT, PARENT_ID INT, NAME VARCHAR(32))");
                st.execute("INSERT INTO T_NODE VALUES (1, 0, 'ROOT'), (2, 1, 'CHILD')");
            }
            String cteSql = "WITH base AS (SELECT ID, PARENT_ID, NAME FROM T_NODE),\n"
                    + "all_rows AS (SELECT * FROM base UNION ALL SELECT 0, 0, 'VIRTUAL' FROM T_NODE WHERE ID = 1)\n"
                    + "SELECT * FROM all_rows -- trailing comment";

            MappingJobDsl.SourceSpec spec = new MappingJobDsl.SourceSpec();
            spec.setMode("CUSTOM_SQL");
            spec.setCustomSql(cteSql);
            SourceSqlBuilder.CompiledSourceSql compiled = SourceSqlBuilder.build(
                    spec, "PUBLIC", conn, h2.metadataInspector(), h2.sqlQuoter());
            Assertions.assertEquals(cteSql, compiled.getSql());

            // wrapLimit must insert newline before closing ')' so trailing '--' comment never swallows it
            String wrapped = h2.sqlQuoter().wrapLimit(compiled.getSql(), 10);
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery(wrapped)) {
                int cnt = 0;
                while (rs.next()) cnt++;
                Assertions.assertEquals(3, cnt);
            }

            Assertions.assertTrue(SourceSqlBuilder.shouldFallbackUnwrappedCustomSql(
                    new RuntimeException("ORA-01789: query block has incorrect number of result columns"), cteSql));
            Assertions.assertTrue(SourceSqlBuilder.shouldFallbackUnwrappedCustomSql(
                    new RuntimeException("ORA-32034: unsupported use of WITH clause"), cteSql));
            Assertions.assertFalse(SourceSqlBuilder.shouldFallbackUnwrappedCustomSql(
                    new RuntimeException("ORA-01789: query block has incorrect number of result columns"),
                    "SELECT ID, NAME FROM T_NODE"));
            Assertions.assertTrue(SourceSqlBuilder.shouldFallbackUnwrappedCustomSql(
                    new RuntimeException("ORA-00918: column ambiguously defined"),
                    "SELECT * FROM A JOIN B ON A.ID = B.ID"));
        }
    }

    @Test
    void testValidateReadOnlySqlWhitelistSemicolonAndComments() {
        // Leading whitespace, single-line/block comments, and outer parentheses before SELECT/WITH are allowed
        Assertions.assertDoesNotThrow(() -> SourceSqlBuilder.validateReadOnlySql(
                "  /* header comment */\n-- line comment\n (( SELECT 1 FROM DUAL ))",
                "CUSTOM_SQL", "err"));
        Assertions.assertDoesNotThrow(() -> SourceSqlBuilder.validateReadOnlySql(
                "-- cte header\n(WITH c AS (SELECT 1 AS X FROM DUAL) SELECT X FROM c)",
                "CUSTOM_SQL", "err"));

        // Non-SELECT / non-WITH statements must be blocked by whitelist even if not in DML/DDL blacklist
        Assertions.assertThrows(com.company.migrator.common.BizException.class, () ->
                SourceSqlBuilder.validateReadOnlySql("SHOW TABLES", "CUSTOM_SQL", "only select"));
        Assertions.assertThrows(com.company.migrator.common.BizException.class, () ->
                SourceSqlBuilder.validateReadOnlySql("VALUES (1, 2)", "CUSTOM_SQL", "only select"));
        Assertions.assertThrows(com.company.migrator.common.BizException.class, () ->
                SourceSqlBuilder.validateReadOnlySql("EXPLAIN SELECT 1", "CUSTOM_SQL", "only select"));
        Assertions.assertThrows(com.company.migrator.common.BizException.class, () ->
                SourceSqlBuilder.validateReadOnlySql("SET SCHEMA PUBLIC", "CUSTOM_SQL", "only select"));

        // Trailing semicolon must produce a clear Chinese hint
        com.company.migrator.common.BizException semiEx = Assertions.assertThrows(
                com.company.migrator.common.BizException.class,
                () -> SourceSqlBuilder.validateReadOnlySql("SELECT 1 FROM DUAL;", "CUSTOM_SQL", "only select"));
        Assertions.assertTrue(semiEx.getMessage().contains("分号"));
        Assertions.assertTrue(semiEx.getMessage().contains("SELECT"));

        // Blacklist still blocks DDL/DML and locking clauses
        Assertions.assertThrows(com.company.migrator.common.BizException.class, () ->
                SourceSqlBuilder.validateReadOnlySql("DELETE FROM T", "CUSTOM_SQL", "only select"));
        Assertions.assertThrows(com.company.migrator.common.BizException.class, () ->
                SourceSqlBuilder.validateReadOnlySql("SELECT * FROM T FOR UPDATE", "CUSTOM_SQL", "only select"));

        // Fragment validation still allows WHERE/ON expressions without leading SELECT/WITH
        Assertions.assertDoesNotThrow(() ->
                SourceSqlBuilder.validateReadOnlyFragment("t0.STATUS = '1' AND t0.DEL_FLAG = 0", "source.whereClause"));
    }

    @Test
    void testFormatSourceSqlErrorHintCauseChainAndMultiDialectUnion() {
        // Nested cause chain extraction (depth <= 6)
        Exception root = new java.sql.SQLException("Column count does not match; SQL statement: SELECT 1 UNION ALL SELECT 1, 2");
        Exception mid = new IllegalStateException("wrapper layer", root);
        Exception outer = new RuntimeException("outer failure", mid);
        String h2Hint = SourceSqlBuilder.formatSourceSqlErrorHint(outer, null, "PUBLIC", null, null);
        Assertions.assertTrue(h2Hint.contains("UNION / UNION ALL"));

        // PostgreSQL / openGauss
        String pgHint = SourceSqlBuilder.formatCustomSqlErrorHint(
                new RuntimeException("ERROR: each UNION query must have the same number of columns"), "public");
        Assertions.assertTrue(pgHint.contains("UNION / UNION ALL"));

        // MySQL
        String mysqlHint = SourceSqlBuilder.formatCustomSqlErrorHint(
                new RuntimeException("The used SELECT statements have a different number of columns"), "testdb");
        Assertions.assertTrue(mysqlHint.contains("UNION / UNION ALL"));

        // DM8 Chinese & English column count mismatch
        String dmHintZh = SourceSqlBuilder.formatCustomSqlErrorHint(
                new RuntimeException("[-2207]: 集合运算列数不匹配"), "SYSDBA");
        Assertions.assertTrue(dmHintZh.contains("UNION / UNION ALL"));
        String dmHintEn = SourceSqlBuilder.formatCustomSqlErrorHint(
                new RuntimeException("DM error: column count mismatch"), "SYSDBA");
        Assertions.assertTrue(dmHintEn.contains("UNION / UNION ALL"));

        // Cyclic cause chain must terminate safely without infinite loop
        RuntimeException a = new RuntimeException("wrapper A");
        RuntimeException b = new RuntimeException("ORA-00942: table or view does not exist", a);
        a.initCause(b);
        String cyclicHint = SourceSqlBuilder.formatCustomSqlErrorHint(a, "HZYH");
        Assertions.assertTrue(cyclicHint.contains("HZYH"));
    }

    @Test
    void testShouldFallbackUnwrappedCustomSqlOuterParensAndDm8Errors() {
        // Outer parenthesized CTE & UNION must unwrap outer parens before detection
        String wrappedCte = "((WITH cte AS (SELECT ID FROM T_NODE) SELECT * FROM cte))";
        Assertions.assertTrue(SourceSqlBuilder.shouldFallbackUnwrappedCustomSql(
                new RuntimeException("ORA-32034: unsupported use of WITH clause"), wrappedCte));
        Assertions.assertTrue(SourceSqlBuilder.shouldFallbackUnwrappedCustomSql(
                new RuntimeException("[-2007]: 第1行附近出现错误: 语法分析出错"), wrappedCte));
        Assertions.assertTrue(SourceSqlBuilder.shouldFallbackUnwrappedCustomSql(
                new RuntimeException("不支持的 WITH 子句嵌套"), wrappedCte));

        String wrappedUnion = "((SELECT ID FROM A UNION ALL SELECT ID FROM B))";
        Assertions.assertTrue(SourceSqlBuilder.shouldFallbackUnwrappedCustomSql(
                new RuntimeException("[-2207]: 集合运算列数不匹配"), wrappedUnion));
        Assertions.assertTrue(SourceSqlBuilder.shouldFallbackUnwrappedCustomSql(
                new RuntimeException("ORA-01789: query block has incorrect number of result columns"), wrappedUnion));

        // Branch-parenthesized UNION must NOT over-strip across separate branches
        String branchUnion = "(SELECT ID FROM A) UNION ALL (SELECT ID FROM B)";
        Assertions.assertTrue(SourceSqlBuilder.shouldFallbackUnwrappedCustomSql(
                new RuntimeException("ORA-01789: query block has incorrect number of result columns"), branchUnion));

        // Simple SELECT without CTE/UNION must NOT trigger DM8 syntax fallback
        Assertions.assertFalse(SourceSqlBuilder.shouldFallbackUnwrappedCustomSql(
                new RuntimeException("[-2007]: 第1行附近出现错误: 语法分析出错"),
                "SELECT ID FROM T_NODE"));
    }
}
