package com.company.migrator.spi;

import com.company.migrator.spi.model.SequenceMeta;
import com.company.migrator.spi.model.TableMeta;
import com.company.migrator.spi.model.TableSummary;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;

public interface MetadataInspector {
    List<String> listSchemas(Connection conn) throws SQLException;
    List<TableSummary> listTables(Connection conn, String schema) throws SQLException;
    TableMeta inspectTable(Connection conn, String schema, String table) throws SQLException;
    SequenceMeta inspectAutoIncrement(Connection conn, String schema, String table, String pkCol) throws SQLException;
}
