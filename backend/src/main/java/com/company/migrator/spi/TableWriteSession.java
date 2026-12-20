package com.company.migrator.spi;

import com.company.migrator.spi.model.TargetRow;
import com.company.migrator.spi.model.WriteBatchResult;
import java.sql.SQLException;
import java.util.List;

public interface TableWriteSession extends AutoCloseable {
    WriteBatchResult writeBatch(List<TargetRow> rows, DirtyRowHandler dirtyHandler) throws SQLException;
    @Override
    void close() throws SQLException;
}
