package com.company.migrator.spi;

import com.company.migrator.spi.model.TargetWriteSpec;
import java.sql.Connection;
import java.sql.SQLException;

public interface BulkWriter {
    TableWriteSession openSession(Connection conn, TargetWriteSpec spec) throws SQLException;
}
