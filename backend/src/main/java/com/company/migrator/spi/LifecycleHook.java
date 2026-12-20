package com.company.migrator.spi;

import java.sql.Connection;
import java.sql.SQLException;

public interface LifecycleHook {
    void syncAutoIncrementSequence(Connection conn, String schema, String table, String pkCol, String explicitSeqName)
            throws SQLException;
    void truncateTable(Connection conn, String schema, String table, SqlQuoter quoter) throws SQLException;
}
