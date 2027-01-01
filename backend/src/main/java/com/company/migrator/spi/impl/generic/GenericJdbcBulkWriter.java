package com.company.migrator.spi.impl.generic;

import com.company.migrator.spi.BulkWriter;
import com.company.migrator.spi.DirtyRowHandler;
import com.company.migrator.spi.SqlQuoter;
import com.company.migrator.spi.TableWriteSession;
import com.company.migrator.spi.model.CanonicalType;
import com.company.migrator.spi.model.ColumnMeta;
import com.company.migrator.spi.model.TargetRow;
import com.company.migrator.spi.model.TargetWriteSpec;
import com.company.migrator.spi.model.WriteBatchResult;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Time;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;

/**
 * Standard JDBC batch writer with recursive bisect + SAVEPOINT fallback to isolate dirty records quickly.
 */
public class GenericJdbcBulkWriter implements BulkWriter {
    protected final SqlQuoter sqlQuoter;

    public GenericJdbcBulkWriter(SqlQuoter sqlQuoter) {
        this.sqlQuoter = sqlQuoter;
    }

    @Override
    public TableWriteSession openSession(Connection conn, TargetWriteSpec spec) throws SQLException {
        return new JdbcBatchSession(conn, spec, sqlQuoter);
    }

    public static class JdbcBatchSession implements TableWriteSession {
        private static final int BISECT_LEAF_THRESHOLD = 16;
        private static final int FALLBACK_COMMIT_INTERVAL = 50;

        private final Connection conn;
        private final TargetWriteSpec spec;
        private final String insertSql;
        private PreparedStatement reusablePs;

        public JdbcBatchSession(Connection conn, TargetWriteSpec spec, SqlQuoter quoter) throws SQLException {
            this(conn, spec, quoter, buildInsertSql(spec, quoter));
        }

        public JdbcBatchSession(Connection conn, TargetWriteSpec spec, SqlQuoter quoter, String customSql) throws SQLException {
            this.conn = conn;
            this.spec = spec;
            this.insertSql = customSql;
            if (conn.getAutoCommit()) {
                conn.setAutoCommit(false);
            }
        }

        private PreparedStatement getOrPrepareStatement() throws SQLException {
            if (reusablePs == null || reusablePs.isClosed()) {
                reusablePs = conn.prepareStatement(insertSql);
            }
            return reusablePs;
        }

        private void closeReusableStatementQuietly() {
            if (reusablePs != null) {
                try {
                    reusablePs.close();
                } catch (SQLException ignored) {
                }
                reusablePs = null;
            }
        }

        private static String buildInsertSql(TargetWriteSpec spec, SqlQuoter quoter) {
            StringBuilder cols = new StringBuilder();
            StringBuilder placeholders = new StringBuilder();
            List<ColumnMeta> list = spec.getTargetColumns();
            for (int i = 0; i < list.size(); i++) {
                if (i > 0) {
                    cols.append(", ");
                    placeholders.append(", ");
                }
                cols.append(quoter.quoteIdentifier(list.get(i).getName()));
                placeholders.append("?");
            }
            return "INSERT INTO " + quoter.qualifyTable(spec.getSchema(), spec.getTable())
                    + " (" + cols + ") VALUES (" + placeholders + ")";
        }

        @Override
        public WriteBatchResult writeBatch(List<TargetRow> rows, DirtyRowHandler dirtyHandler) throws SQLException {
            if (rows == null || rows.isEmpty()) {
                return new WriteBatchResult(0, 0);
            }
            if (dirtyHandler != null && dirtyHandler.shouldStop()) {
                return new WriteBatchResult(0, 0);
            }
            return writeOrBisect(rows, dirtyHandler);
        }

        private WriteBatchResult writeOrBisect(List<TargetRow> rows, DirtyRowHandler dirtyHandler) throws SQLException {
            if (rows.isEmpty() || (dirtyHandler != null && dirtyHandler.shouldStop())) {
                return new WriteBatchResult(0, 0);
            }
            int subBatchSize = Math.max(1, spec.getBatchSize());
            try {
                PreparedStatement ps = getOrPrepareStatement();
                int pending = 0;
                for (int i = 0; i < rows.size(); i++) {
                    bindRow(ps, rows.get(i));
                    ps.addBatch();
                    if (++pending >= subBatchSize) {
                        ps.executeBatch();
                        pending = 0;
                    }
                }
                if (pending > 0) {
                    ps.executeBatch();
                }
                long commitStartNs = System.nanoTime();
                conn.commit();
                long commitNs = Math.max(0L, System.nanoTime() - commitStartNs);
                return new WriteBatchResult(rows.size(), 0, commitNs);
            } catch (SQLException batchEx) {
                closeReusableStatementQuietly();
                try {
                    conn.rollback();
                } catch (SQLException ignored) {
                }
                if (rows.size() <= BISECT_LEAF_THRESHOLD) {
                    return fallbackRowByRow(rows, dirtyHandler);
                }
                int mid = rows.size() / 2;
                WriteBatchResult left = writeOrBisect(rows.subList(0, mid), dirtyHandler);
                if (dirtyHandler != null && dirtyHandler.shouldStop()) {
                    return left;
                }
                WriteBatchResult right = writeOrBisect(rows.subList(mid, rows.size()), dirtyHandler);
                return new WriteBatchResult(
                        left.getWrittenCount() + right.getWrittenCount(),
                        left.getDirtyCount() + right.getDirtyCount(),
                        left.getCommitNanos() + right.getCommitNanos());
            }
        }

        public WriteBatchResult fallbackRowByRow(List<TargetRow> rows, DirtyRowHandler dirtyHandler) throws SQLException {
            int ok = 0;
            int dirty = 0;
            int txOps = 0;
            long commitNs = 0L;
            boolean skipDuplicate = "SKIP_DUPLICATE".equalsIgnoreCase(spec.getWriteMode());
            try (PreparedStatement ps = conn.prepareStatement(insertSql)) {
                for (TargetRow row : rows) {
                    if (dirtyHandler != null && dirtyHandler.shouldStop()) {
                        break;
                    }
                    Savepoint sp = null;
                    try {
                        sp = conn.setSavepoint();
                        bindRow(ps, row);
                        ps.executeUpdate();
                        ok++;
                        if (sp != null) {
                            try {
                                conn.releaseSavepoint(sp);
                            } catch (SQLException ignored) {
                            }
                        }
                    } catch (SQLException rowEx) {
                        if (sp != null) {
                            try {
                                conn.rollback(sp);
                            } catch (SQLException ignored) {
                            }
                            try {
                                conn.releaseSavepoint(sp);
                            } catch (SQLException ignored) {
                            }
                        }
                        String errType = classifySqlError(rowEx);
                        if (skipDuplicate && "UNIQUE_CONFLICT".equals(errType)) {
                            continue;
                        }
                        dirty++;
                        if (dirtyHandler != null) {
                            dirtyHandler.onDirtyRow(spec.getTable(), row, "WRITE",
                                    errType, rowEx.getMessage());
                        }
                    }
                    if (++txOps >= FALLBACK_COMMIT_INTERVAL) {
                        long c0 = System.nanoTime();
                        conn.commit();
                        commitNs += Math.max(0L, System.nanoTime() - c0);
                        txOps = 0;
                    }
                }
                long c0 = System.nanoTime();
                conn.commit();
                commitNs += Math.max(0L, System.nanoTime() - c0);
            }
            return new WriteBatchResult(ok, dirty, commitNs);
        }

        private void bindRow(PreparedStatement ps, TargetRow row) throws SQLException {
            Object[] vals = row.getValues();
            List<ColumnMeta> cols = spec.getTargetColumns();
            for (int i = 0; i < vals.length; i++) {
                Object v = vals[i];
                if (v == null) {
                    ColumnMeta cm = (cols != null && i < cols.size()) ? cols.get(i) : null;
                    ps.setNull(i + 1, resolveJdbcNullType(cm));
                } else if (v instanceof LocalDateTime) {
                    ps.setTimestamp(i + 1, Timestamp.valueOf((LocalDateTime) v));
                } else if (v instanceof LocalDate) {
                    ps.setDate(i + 1, Date.valueOf((LocalDate) v));
                } else if (v instanceof LocalTime) {
                    ps.setTime(i + 1, Time.valueOf((LocalTime) v));
                } else {
                    ps.setObject(i + 1, v);
                }
            }
        }

        public static int resolveJdbcNullType(ColumnMeta cm) {
            if (cm == null) {
                return Types.VARCHAR;
            }
            if (cm.getJdbcType() != 0) {
                return cm.getJdbcType();
            }
            CanonicalType ct = cm.getCanonicalType();
            if (ct == null) {
                return Types.VARCHAR;
            }
            switch (ct) {
                case BOOLEAN: return Types.BOOLEAN;
                case TINYINT:
                case SMALLINT:
                case INT: return Types.INTEGER;
                case BIGINT: return Types.BIGINT;
                case DECIMAL: return Types.NUMERIC;
                case FLOAT:
                case DOUBLE: return Types.DOUBLE;
                case DATE: return Types.DATE;
                case TIME: return Types.TIME;
                case TIMESTAMP:
                case TIMESTAMPTZ: return Types.TIMESTAMP;
                case BYTES:
                case BLOB: return Types.BINARY;
                default: return Types.VARCHAR;
            }
        }

        public static String classifySqlError(SQLException ex) {
            String state = ex.getSQLState() != null ? ex.getSQLState() : "";
            String msg = ex.getMessage() != null ? ex.getMessage().toLowerCase() : "";
            if (state.startsWith("23505") || msg.contains("unique") || msg.contains("duplicate")) {
                return "UNIQUE_CONFLICT";
            }
            if (state.startsWith("23502") || msg.contains("not null") || msg.contains("null value")) {
                return "NOT_NULL";
            }
            if (state.startsWith("22001") || msg.contains("too long") || msg.contains("value too large")) {
                return "LENGTH_EXCEED";
            }
            return "SQL_ERR_" + state;
        }

        @Override
        public void close() throws SQLException {
            closeReusableStatementQuietly();
            // Connection lifecycle is managed by ShardPipelineWorker
        }
    }
}
