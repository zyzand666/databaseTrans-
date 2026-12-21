package com.company.migrator.engine;

import com.company.migrator.dto.dsl.MappingJobDsl;
import com.company.migrator.spi.impl.generic.GenericSqlQuoter;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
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
    void testFormatCustomSqlErrorHintForOra00918AndOra00942() {
        String hint918 = SourceSqlBuilder.formatCustomSqlErrorHint(
                new RuntimeException("ORA-00918: 未明确定义列"), "HZYH");
        Assertions.assertTrue(hint918.contains("ORA-00918"));
        Assertions.assertTrue(hint918.contains("AS 别名"));

        String hint942 = SourceSqlBuilder.formatCustomSqlErrorHint(
                new RuntimeException("ORA-00942: 表或视图不存在"), "HZYH");
        Assertions.assertTrue(hint942.contains("ORA-00942"));
        Assertions.assertTrue(hint942.contains("HZYH"));
    }
}
