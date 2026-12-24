package com.company.migrator.spi.impl.generic;

import com.company.migrator.spi.LifecycleHook;
import com.company.migrator.spi.SqlQuoter;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

public class GenericLifecycleHook implements LifecycleHook {

    @Override
    public void syncAutoIncrementSequence(Connection conn, String schema, String table, String pkCol, String explicitSeqName)
            throws SQLException {
        // Generic H2 identity sync fallback if applicable
        if (pkCol == null || pkCol.trim().isEmpty()) {
            return;
        }
        String product = conn.getMetaData().getDatabaseProductName();
        if (product != null && product.toUpperCase().contains("H2")) {
            GenericSqlQuoter q = new GenericSqlQuoter("\"", "SELECT 1");
            String qualified = q.qualifyTable(schema, table);
            long maxId = 0L;
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery("SELECT MAX(" + q.quoteIdentifier(pkCol) + ") FROM " + qualified)) {
                if (rs.next()) {
                    Object raw = rs.getObject(1);
                    if (raw == null) {
                        return;
                    }
                    if (raw instanceof Number) {
                        maxId = ((Number) raw).longValue();
                    } else {
                        String s = String.valueOf(raw).trim();
                        if (s.isEmpty()) {
                            return;
                        }
                        try {
                            maxId = Long.parseLong(s);
                        } catch (NumberFormatException nonNumeric) {
                            // Non-numeric primary key (e.g. prefixed string code 'ORD000001'): no auto-increment sequence to sync
                            return;
                        }
                    }
                }
            }
            try (Statement st = conn.createStatement()) {
                st.execute("ALTER TABLE " + qualified + " ALTER COLUMN " + q.quoteIdentifier(pkCol)
                        + " RESTART WITH " + (maxId + 1));
            } catch (SQLException ignored) {
                // Column may not be identity
            }
        }
    }

    @Override
    public void truncateTable(Connection conn, String schema, String table, SqlQuoter quoter) throws SQLException {
        String qualified = quoter.qualifyTable(schema, table);
        try (Statement st = conn.createStatement()) {
            st.execute("TRUNCATE TABLE " + qualified);
            if (!conn.getAutoCommit()) {
                conn.commit();
            }
        } catch (SQLException e) {
            // Fallback to DELETE if TRUNCATE restricted by FK
            try (Statement st = conn.createStatement()) {
                st.execute("DELETE FROM " + qualified);
                if (!conn.getAutoCommit()) {
                    conn.commit();
                }
            }
        }
    }
}
