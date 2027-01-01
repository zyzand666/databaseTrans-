package com.company.migrator.spi.impl.opengauss;

import com.company.migrator.spi.BulkWriter;
import com.company.migrator.spi.DbDialect;
import com.company.migrator.spi.DirtyRowHandler;
import com.company.migrator.spi.LifecycleHook;
import com.company.migrator.spi.MetadataInspector;
import com.company.migrator.spi.SplitStrategy;
import com.company.migrator.spi.SqlQuoter;
import com.company.migrator.spi.TableWriteSession;
import com.company.migrator.spi.TypeMapper;
import com.company.migrator.spi.impl.generic.GenericJdbcBulkWriter;
import com.company.migrator.spi.impl.generic.GenericLifecycleHook;
import com.company.migrator.spi.impl.generic.GenericMetadataInspector;
import com.company.migrator.spi.impl.generic.GenericSplitStrategy;
import com.company.migrator.spi.impl.generic.GenericSqlQuoter;
import com.company.migrator.spi.impl.generic.GenericTypeMapper;
import com.company.migrator.spi.model.CanonicalType;
import com.company.migrator.spi.model.ColumnMeta;
import com.company.migrator.spi.model.ConvertOptions;
import com.company.migrator.spi.model.DialectDescriptor;
import com.company.migrator.spi.model.SequenceMeta;
import com.company.migrator.spi.model.TableMeta;
import com.company.migrator.spi.model.TableSummary;
import com.company.migrator.spi.model.TargetRow;
import com.company.migrator.spi.model.TargetWriteSpec;
import com.company.migrator.spi.model.WriteBatchResult;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Time;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * openGauss (A-mode / Oracle compatibility mode) Dialect with high-speed CopyManager + recursive Bisect dirty isolation.
 */
@Component
public class OpenGaussDialect implements DbDialect {
    private static final Logger log = LoggerFactory.getLogger(OpenGaussDialect.class);

    private static final Set<String> SYSTEM_SCHEMAS = Collections.unmodifiableSet(new HashSet<String>(Arrays.asList(
            "PG_CATALOG", "INFORMATION_SCHEMA", "CSTORE", "DBE_PERF", "DBE_PLDEBUGGER",
            "DBE_PLDEVELOPER", "DBE_SQL_UTIL", "PKG_SERVICE", "SNAPSHOT", "BLOCKCHAIN",
            "DB4AI", "SQLADVISOR", "PG_TOAST"
    )));

    private final SqlQuoter quoter = new GenericSqlQuoter("\"", "SELECT 1");
    private final TypeMapper typeMapper = new OpenGaussTypeMapper();
    private final MetadataInspector inspector = new OpenGaussMetadataInspector(typeMapper, quoter);
    private final SplitStrategy splitStrategy = new GenericSplitStrategy(quoter);
    private final BulkWriter bulkWriter = new OpenGaussCopyBulkWriter(quoter);
    private final LifecycleHook lifecycleHook = new OpenGaussLifecycleHook(quoter);

    @Override
    public String dbType() {
        return "OPENGAUSS";
    }

    @Override
    public DialectDescriptor descriptor() {
        return new DialectDescriptor(
                "OPENGAUSS",
                "openGauss / GaussDB (默认目标库)",
                5432,
                "org.opengauss.Driver",
                "jdbc:opengauss://{host}:{port}/{database}?currentSchema={schema}",
                true);
    }

    @Override public MetadataInspector metadataInspector() { return inspector; }
    @Override public TypeMapper typeMapper() { return typeMapper; }
    @Override public SqlQuoter sqlQuoter() { return quoter; }
    @Override public SplitStrategy splitStrategy() { return splitStrategy; }
    @Override public BulkWriter bulkWriter() { return bulkWriter; }
    @Override public LifecycleHook lifecycleHook() { return lifecycleHook; }

    /**
     * openGauss A-mode (Oracle compatibility mode) TypeMapper:
     * treats DATE columns as Timestamp-compatible so HH:mm:ss is never truncated on read or write.
     */
    private static class OpenGaussTypeMapper extends GenericTypeMapper {
        private static boolean isDateColumn(ColumnMeta col) {
            if (col == null) {
                return false;
            }
            if (col.getJdbcType() == Types.DATE || col.getCanonicalType() == CanonicalType.DATE) {
                return true;
            }
            String nt = col.getNativeType() != null ? col.getNativeType().trim().toUpperCase(Locale.ROOT) : "";
            return "DATE".equals(nt);
        }

        private static boolean isTimestampTzColumn(ColumnMeta col) {
            if (col == null) {
                return false;
            }
            if (col.getJdbcType() == Types.TIMESTAMP_WITH_TIMEZONE || col.getCanonicalType() == CanonicalType.TIMESTAMPTZ) {
                return true;
            }
            String nt = col.getNativeType() != null ? col.getNativeType().trim().toUpperCase(Locale.ROOT) : "";
            return nt.startsWith("TIMESTAMPTZ") || (nt.startsWith("TIMESTAMP") && nt.contains("TIME ZONE"));
        }

        private static boolean isDateOrTimestampColumn(ColumnMeta col) {
            if (col == null) {
                return false;
            }
            if (isDateColumn(col) || isTimestampTzColumn(col)) {
                return true;
            }
            String nt = col.getNativeType() != null ? col.getNativeType().trim().toUpperCase(Locale.ROOT) : "";
            return nt.startsWith("TIMESTAMP");
        }

        @Override
        public CanonicalType toCanonical(ColumnMeta col) {
            if (col != null) {
                if (isTimestampTzColumn(col)) {
                    return CanonicalType.TIMESTAMPTZ;
                }
                if (isDateOrTimestampColumn(col)) {
                    return CanonicalType.TIMESTAMP;
                }
            }
            return super.toCanonical(col);
        }

        @Override
        public Object readValue(ResultSet rs, int colIndex, ColumnMeta meta) throws SQLException {
            if (meta != null && isDateOrTimestampColumn(meta)) {
                try {
                    return rs.getTimestamp(colIndex);
                } catch (SQLException ignored) {
                    return super.readValue(rs, colIndex, meta);
                }
            }
            Object raw = super.readValue(rs, colIndex, meta);
            if (raw instanceof Date) {
                try {
                    Timestamp ts = rs.getTimestamp(colIndex);
                    if (ts != null) {
                        return ts;
                    }
                } catch (SQLException ignored) {
                }
            }
            return raw;
        }

        @Override
        public Object convertForTarget(Object value, ColumnMeta targetCol, ConvertOptions options) {
            if (value == null || targetCol == null) {
                return super.convertForTarget(value, targetCol, options);
            }
            if (isDateColumn(targetCol)) {
                ColumnMeta tsCol = new ColumnMeta();
                tsCol.setName(targetCol.getName());
                tsCol.setNativeType(targetCol.getNativeType());
                tsCol.setJdbcType(Types.TIMESTAMP);
                tsCol.setCanonicalType(CanonicalType.TIMESTAMP);
                tsCol.setLength(targetCol.getLength());
                tsCol.setCharLength(targetCol.getCharLength());
                tsCol.setCharUsed(targetCol.getCharUsed());
                tsCol.setPrecision(targetCol.getPrecision());
                tsCol.setScale(targetCol.getScale());
                tsCol.setNullable(targetCol.isNullable());
                return super.convertForTarget(value, tsCol, options);
            }
            return super.convertForTarget(value, targetCol, options);
        }

        @Override
        protected boolean usesByteLength(ColumnMeta targetCol) {
            if (targetCol == null) {
                return false;
            }
            String nt = targetCol.getNativeType() != null ? targetCol.getNativeType().toUpperCase(Locale.ROOT) : "";
            if (!nt.contains("CHAR") || nt.contains("CLOB") || nt.contains("TEXT")
                    || nt.startsWith("NCHAR") || nt.startsWith("NVARCHAR")) {
                return false;
            }
            // openGauss A-compatible (Oracle-compatible) databases enforce UTF-8 byte length on VARCHAR/VARCHAR2/CHAR/BPCHAR
            // unless explicitly declared with CHAR semantics (charUsed = "C").
            return "B".equalsIgnoreCase(targetCol.getCharUsed());
        }
    }

    public static String resolveOpenGaussCharUsed(String formattedType, String typeName, String dbCompatibility) {
        String ft = formattedType != null ? formattedType.trim().toLowerCase(Locale.ROOT) : "";
        String tn = typeName != null ? typeName.trim().toLowerCase(Locale.ROOT) : "";
        boolean isCharSized = tn.contains("char") || ft.contains("character");
        if (!isCharSized || tn.contains("clob") || tn.equals("text")) {
            return null;
        }
        if (tn.startsWith("nvarchar") || tn.startsWith("nchar") || ft.contains(" char)")) {
            return "C";
        }
        if (ft.contains(" byte)")) {
            return "B";
        }
        String compat = dbCompatibility != null ? dbCompatibility.trim().toUpperCase(Locale.ROOT) : "";
        return "A".equals(compat) ? "B" : "C";
    }

    private static class OpenGaussMetadataInspector extends GenericMetadataInspector {
        OpenGaussMetadataInspector(TypeMapper typeMapper, SqlQuoter quoter) {
            super(typeMapper, quoter);
        }

        @Override
        public List<String> listSchemas(Connection conn) throws SQLException {
            List<String> all = super.listSchemas(conn);
            List<String> filtered = new ArrayList<String>();
            for (String s : all) {
                if (s == null) continue;
                String u = s.trim().toUpperCase();
                if (!SYSTEM_SCHEMAS.contains(u) && !u.startsWith("PG_TEMP_") && !u.startsWith("PG_TOAST_")) {
                    filtered.add(s);
                }
            }
            return filtered.isEmpty() ? all : filtered;
        }

        @Override
        public List<TableSummary> listTables(Connection conn, String schema) throws SQLException {
            String targetSchema = (schema != null && !schema.trim().isEmpty()) ? schema.trim() : conn.getSchema();
            // Prefer pg_stat_all_tables.n_live_tup (updated continuously on INSERT/COPY/DELETE/TRUNCATE)
            // over pg_class.reltuples (which stays 0/-1/stale until ANALYZE/VACUUM runs).
            String liveSql = "SELECT n.nspname, c.relname, CASE c.relkind WHEN 'v' THEN 'VIEW' ELSE 'TABLE' END, "
                    + "obj_description(c.oid, 'pg_class'), "
                    + "CASE "
                    + "  WHEN c.relkind = 'v' THEN NULL "
                    + "  WHEN s.relid IS NOT NULL AND ("
                    + "    COALESCE(s.n_live_tup, 0) > 0 "
                    + "    OR COALESCE(s.n_tup_ins, 0) > 0 "
                    + "    OR COALESCE(s.n_tup_del, 0) > 0 "
                    + "    OR s.last_analyze IS NOT NULL "
                    + "    OR s.last_autoanalyze IS NOT NULL "
                    + "    OR s.last_vacuum IS NOT NULL"
                    + "  ) THEN GREATEST(0, COALESCE(s.n_live_tup, 0))::bigint "
                    + "  WHEN c.reltuples >= 0 THEN c.reltuples::bigint "
                    + "  ELSE GREATEST(0, COALESCE(s.n_live_tup, 0))::bigint "
                    + "END "
                    + "FROM pg_class c "
                    + "JOIN pg_namespace n ON n.oid = c.relnamespace "
                    + "LEFT JOIN pg_stat_all_tables s ON s.relid = c.oid "
                    + "WHERE n.nspname = ? AND c.relkind IN ('r', 'p', 'v') "
                    + "ORDER BY c.relname";
            String fallbackSql = "SELECT n.nspname, c.relname, CASE c.relkind WHEN 'v' THEN 'VIEW' ELSE 'TABLE' END, "
                    + "obj_description(c.oid, 'pg_class'), "
                    + "CASE WHEN c.relkind = 'v' THEN NULL ELSE GREATEST(0, c.reltuples)::bigint END "
                    + "FROM pg_class c "
                    + "JOIN pg_namespace n ON n.oid = c.relnamespace "
                    + "WHERE n.nspname = ? AND c.relkind IN ('r', 'p', 'v') "
                    + "ORDER BY c.relname";
            try {
                return queryPgClassTablesWithLowerFallback(conn, liveSql, targetSchema);
            } catch (SQLException liveEx) {
                log.debug("openGauss pg_stat_all_tables listTables fallback to pg_class.reltuples: {}", liveEx.getMessage());
            }
            try {
                return queryPgClassTablesWithLowerFallback(conn, fallbackSql, targetSchema);
            } catch (SQLException e) {
                log.debug("Fallback to generic listTables for openGauss: {}", e.getMessage());
                List<TableSummary> fallbackList = super.listTables(conn, targetSchema);
                if (fallbackList.isEmpty() && targetSchema != null) {
                    String lowerSchema = targetSchema.toLowerCase(Locale.ROOT);
                    if (!lowerSchema.equals(targetSchema)) {
                        fallbackList = super.listTables(conn, lowerSchema);
                    }
                }
                return fallbackList;
            }
        }

        private List<TableSummary> queryPgClassTablesWithLowerFallback(Connection conn, String sql, String targetSchema) throws SQLException {
            List<TableSummary> list = queryPgClassTables(conn, sql, targetSchema);
            if (list.isEmpty() && targetSchema != null) {
                String lowerSchema = targetSchema.toLowerCase(Locale.ROOT);
                if (!lowerSchema.equals(targetSchema)) {
                    list = queryPgClassTables(conn, sql, lowerSchema);
                }
            }
            return list;
        }

        private List<TableSummary> queryPgClassTables(Connection conn, String sql, String schemaName) throws SQLException {
            List<TableSummary> list = new ArrayList<TableSummary>();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, schemaName);
                ps.setFetchSize(2000);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        Long rows = rs.getObject(5) != null ? Math.max(0L, rs.getLong(5)) : null;
                        list.add(new TableSummary(rs.getString(1), rs.getString(2), rs.getString(3),
                                trimComment(rs.getString(4)), rows));
                    }
                }
            }
            return list;
        }

        @Override
        public TableMeta inspectTable(Connection conn, String schema, String table) throws SQLException {
            String targetSchema = (schema != null && !schema.trim().isEmpty()) ? schema.trim() : conn.getSchema();
            TableMeta meta = super.inspectTable(conn, targetSchema, table);
            if (meta.getColumns().isEmpty() && targetSchema != null) {
                String lowerSchema = targetSchema.toLowerCase(Locale.ROOT);
                if (!lowerSchema.equals(targetSchema)) {
                    TableMeta lowerMeta = super.inspectTable(conn, lowerSchema, table);
                    if (!lowerMeta.getColumns().isEmpty()) {
                        meta = lowerMeta;
                        targetSchema = lowerSchema;
                    }
                }
            }

            String tabSql = "SELECT obj_description(c.oid, 'pg_class') "
                    + "FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace "
                    + "WHERE n.nspname = ? AND c.relname = ?";
            try (PreparedStatement ps = conn.prepareStatement(tabSql)) {
                ps.setString(1, targetSchema);
                ps.setString(2, table);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        String tc = trimComment(rs.getString(1));
                        if (tc != null) {
                            meta.setComment(tc);
                        }
                    }
                }
            } catch (SQLException ignored) {
            }

            Map<String, ColumnMeta> byName = new HashMap<String, ColumnMeta>();
            for (ColumnMeta c : meta.getColumns()) {
                byName.put(c.getName().toLowerCase(Locale.ROOT), c);
            }
            String effectiveTable = (meta.getTableName() != null && !meta.getTableName().trim().isEmpty())
                    ? meta.getTableName().trim() : table;
            enrichColumnsFromPgCatalog(conn, targetSchema, effectiveTable, byName);
            return meta;
        }

        private void enrichColumnsFromPgCatalog(Connection conn,
                                                String targetSchema,
                                                String tableName,
                                                Map<String, ColumnMeta> byName) {
            if (byName.isEmpty()) {
                return;
            }
            String enrichedSql = "SELECT a.attname, col_description(c.oid, a.attnum), "
                    + "format_type(a.atttypid, a.atttypmod), t.typname, d.datcompatibility "
                    + "FROM pg_class c "
                    + "JOIN pg_namespace n ON n.oid = c.relnamespace "
                    + "JOIN pg_attribute a ON a.attrelid = c.oid "
                    + "JOIN pg_type t ON t.oid = a.atttypid "
                    + "LEFT JOIN pg_database d ON d.datname = current_database() "
                    + "WHERE n.nspname = ? AND c.relname = ? AND a.attnum > 0 AND NOT a.attisdropped";
            try {
                int matched = runEnrichedColumnQuery(conn, enrichedSql, targetSchema, tableName, byName);
                if (matched == 0 && tableName != null) {
                    String lowerTable = tableName.toLowerCase(Locale.ROOT);
                    if (!lowerTable.equals(tableName)) {
                        runEnrichedColumnQuery(conn, enrichedSql, targetSchema, lowerTable, byName);
                    }
                }
                return;
            } catch (SQLException ignored) {
                // Fall back to lightweight comment-only query if pg_database/format_type is restricted
            }

            String fallbackSql = "SELECT a.attname, col_description(c.oid, a.attnum) "
                    + "FROM pg_class c "
                    + "JOIN pg_namespace n ON n.oid = c.relnamespace "
                    + "JOIN pg_attribute a ON a.attrelid = c.oid "
                    + "WHERE n.nspname = ? AND c.relname = ? AND a.attnum > 0 AND NOT a.attisdropped";
            try (PreparedStatement ps = conn.prepareStatement(fallbackSql)) {
                ps.setString(1, targetSchema);
                ps.setString(2, tableName);
                ps.setFetchSize(500);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        ColumnMeta col = byName.get(rs.getString(1).toLowerCase(Locale.ROOT));
                        String cc = trimComment(rs.getString(2));
                        if (col != null && cc != null) {
                            col.setComment(cc);
                        }
                    }
                }
            } catch (SQLException ignored) {
            }
        }

        private int runEnrichedColumnQuery(Connection conn,
                                           String sql,
                                           String targetSchema,
                                           String tableName,
                                           Map<String, ColumnMeta> byName) throws SQLException {
            int matched = 0;
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, targetSchema);
                ps.setString(2, tableName);
                ps.setFetchSize(500);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String attName = rs.getString(1);
                        if (attName == null) {
                            continue;
                        }
                        ColumnMeta col = byName.get(attName.toLowerCase(Locale.ROOT));
                        if (col == null) {
                            continue;
                        }
                        matched++;
                        String cc = trimComment(rs.getString(2));
                        if (cc != null) {
                            col.setComment(cc);
                        }
                        String charUsed = OpenGaussDialect.resolveOpenGaussCharUsed(rs.getString(3), rs.getString(4), rs.getString(5));
                        if (charUsed != null) {
                            col.setCharUsed(charUsed);
                        }
                    }
                }
            }
            return matched;
        }

        @Override
        public SequenceMeta inspectAutoIncrement(Connection conn, String schema, String table, String pkCol) throws SQLException {
            SequenceMeta base = super.inspectAutoIncrement(conn, schema, table, pkCol);
            if (pkCol == null || pkCol.trim().isEmpty()) {
                return base;
            }
            String qualified = sqlQuoter.qualifyTable(schema, table);
            String seqName = null;
            for (String colCandidate : new String[]{pkCol.trim(), pkCol.trim().toLowerCase()}) {
                try (PreparedStatement ps = conn.prepareStatement("SELECT pg_get_serial_sequence(?, ?)")) {
                    ps.setString(1, qualified);
                    ps.setString(2, colCandidate);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            seqName = rs.getString(1);
                        }
                    }
                } catch (SQLException ignored) {
                }
                if (seqName != null && !seqName.trim().isEmpty()) {
                    break;
                }
            }
            Long seqVal = base != null ? base.getMaxTableValue() : 0L;
            if (seqName != null && !seqName.trim().isEmpty()) {
                try (Statement st = conn.createStatement();
                     ResultSet rs = st.executeQuery("SELECT last_value FROM " + seqName)) {
                    if (rs.next()) {
                        seqVal = rs.getLong(1);
                    }
                } catch (SQLException ignored) {
                }
            }
            return new SequenceMeta(seqName, seqVal, base != null ? base.getMaxTableValue() : 0L);
        }
    }

    private static class OpenGaussCopyBulkWriter implements BulkWriter {
        private final SqlQuoter quoter;

        OpenGaussCopyBulkWriter(SqlQuoter quoter) {
            this.quoter = quoter;
        }

        @Override
        public TableWriteSession openSession(Connection conn, TargetWriteSpec spec) throws SQLException {
            if (spec.isAsyncCommit()) {
                tryEnableAsyncCommit(conn);
            }
            String mode = spec.getWriteMode() != null ? spec.getWriteMode().trim().toUpperCase() : "AUTO";
            if ("UPSERT".equals(mode) || "SKIP_DUPLICATE".equals(mode)) {
                return new OpenGaussUpsertSession(conn, spec, quoter, "UPSERT".equals(mode));
            }
            boolean forceJdbc = "JDBC_BATCH".equals(mode);
            if (!forceJdbc && supportsCopyProtocol(conn)) {
                return new CopyWithBisectSession(conn, spec, quoter);
            }
            return new GenericJdbcBulkWriter.JdbcBatchSession(conn, spec, quoter);
        }

        private static boolean supportsCopyProtocol(Connection conn) {
            try {
                return conn.isWrapperFor(org.opengauss.core.BaseConnection.class)
                        || conn.isWrapperFor(org.postgresql.core.BaseConnection.class);
            } catch (Throwable ignored) {
                return false;
            }
        }

        private static void tryEnableAsyncCommit(Connection conn) {
            try (Statement st = conn.createStatement()) {
                st.execute("SET synchronous_commit = off");
                if (!conn.getAutoCommit()) {
                    conn.commit();
                }
            } catch (SQLException e) {
                log.debug("Session SET synchronous_commit = off skipped (restricted environment): {}", e.getMessage());
                try {
                    if (!conn.getAutoCommit()) {
                        conn.rollback();
                    }
                } catch (SQLException ignored) {
                }
            }
        }
    }

    /**
     * Reusable zero-intermediate-String UTF-8 CSV encoder for streaming CopyIn (including BYTEA \x hex support).
     */
    public static final class ReusableUtf8CopyBuffer {
        static final byte DELIM = 0x1f;
        static final byte QUOTE = 0x1e;
        private static final byte[] HEX_DIGITS = "0123456789abcdef".getBytes();
        private static final byte[] LONG_MIN_BYTES = "-9223372036854775808".getBytes();

        public interface ByteChunkFlusher {
            void flush(byte[] data, int len) throws SQLException;
        }

        private final byte[] buf;
        private final byte[] numScratch = new byte[24];
        private int pos = 0;

        public ReusableUtf8CopyBuffer() {
            this(262144); // 256 KB streaming chunk
        }

        public ReusableUtf8CopyBuffer(int capacity) {
            this.buf = new byte[Math.max(1024, capacity)];
        }

        public void writeRows(List<TargetRow> rows, ByteChunkFlusher flusher) throws SQLException {
            this.pos = 0;
            for (int r = 0; r < rows.size(); r++) {
                Object[] vals = rows.get(r).getValues();
                for (int i = 0; i < vals.length; i++) {
                    if (i > 0) {
                        writeByte(DELIM, flusher);
                    }
                    appendField(vals[i], flusher);
                }
                writeByte((byte) '\n', flusher);
            }
            flushBuffer(flusher);
        }

        private void flushBuffer(ByteChunkFlusher flusher) throws SQLException {
            if (pos > 0) {
                flusher.flush(buf, pos);
                pos = 0;
            }
        }

        private void ensureSpace(int needed, ByteChunkFlusher flusher) throws SQLException {
            if (pos + needed > buf.length) {
                flushBuffer(flusher);
            }
        }

        private void writeByte(byte b, ByteChunkFlusher flusher) throws SQLException {
            if (pos >= buf.length) {
                flushBuffer(flusher);
            }
            buf[pos++] = b;
        }

        private void appendField(Object val, ByteChunkFlusher flusher) throws SQLException {
            if (val == null) {
                ensureSpace(2, flusher);
                buf[pos++] = '\\';
                buf[pos++] = 'N';
                return;
            }
            if (val instanceof Integer) {
                writeLong(((Integer) val).longValue(), flusher);
                return;
            }
            if (val instanceof Long) {
                writeLong(((Long) val).longValue(), flusher);
                return;
            }
            if (val instanceof Boolean) {
                writeByte(((Boolean) val).booleanValue() ? (byte) 't' : (byte) 'f', flusher);
                return;
            }
            if (val instanceof byte[]) {
                writeByteaHex((byte[]) val, flusher);
                return;
            }
            if (val instanceof LocalDateTime) {
                writeLocalDateTime((LocalDateTime) val, flusher);
                return;
            }
            if (val instanceof Timestamp) {
                writeLocalDateTime(((Timestamp) val).toLocalDateTime(), flusher);
                return;
            }
            String s;
            if (val instanceof BigDecimal) {
                s = ((BigDecimal) val).toPlainString();
            } else {
                s = String.valueOf(val);
            }
            writeCsvString(s, flusher);
        }

        private void writeLong(long v, ByteChunkFlusher flusher) throws SQLException {
            if (v == Long.MIN_VALUE) {
                ensureSpace(LONG_MIN_BYTES.length, flusher);
                System.arraycopy(LONG_MIN_BYTES, 0, buf, pos, LONG_MIN_BYTES.length);
                pos += LONG_MIN_BYTES.length;
                return;
            }
            ensureSpace(21, flusher);
            if (v < 0L) {
                buf[pos++] = '-';
                v = -v;
            }
            int idx = numScratch.length;
            do {
                long q = v / 10L;
                numScratch[--idx] = (byte) ('0' + (v - q * 10L));
                v = q;
            } while (v != 0L);
            int len = numScratch.length - idx;
            System.arraycopy(numScratch, idx, buf, pos, len);
            pos += len;
        }

        private void writeLocalDateTime(LocalDateTime ldt, ByteChunkFlusher flusher) throws SQLException {
            ensureSpace(28, flusher);
            int year = ldt.getYear();
            if (year < 0 || year > 9999) {
                writeCsvString(ldt.toString(), flusher);
                return;
            }
            writeDigits4(year);
            buf[pos++] = '-';
            writeDigits2(ldt.getMonthValue());
            buf[pos++] = '-';
            writeDigits2(ldt.getDayOfMonth());
            buf[pos++] = ' ';
            writeDigits2(ldt.getHour());
            buf[pos++] = ':';
            writeDigits2(ldt.getMinute());
            buf[pos++] = ':';
            writeDigits2(ldt.getSecond());
            int nano = ldt.getNano();
            if (nano != 0) {
                buf[pos++] = '.';
                int micro = nano / 1000;
                writeDigits6(micro);
            }
        }

        private void writeDigits2(int v) {
            buf[pos++] = (byte) ('0' + (v / 10));
            buf[pos++] = (byte) ('0' + (v % 10));
        }

        private void writeDigits4(int v) {
            buf[pos++] = (byte) ('0' + (v / 1000));
            buf[pos++] = (byte) ('0' + ((v / 100) % 10));
            buf[pos++] = (byte) ('0' + ((v / 10) % 10));
            buf[pos++] = (byte) ('0' + (v % 10));
        }

        private void writeDigits6(int v) {
            buf[pos++] = (byte) ('0' + (v / 100000));
            buf[pos++] = (byte) ('0' + ((v / 10000) % 10));
            buf[pos++] = (byte) ('0' + ((v / 1000) % 10));
            buf[pos++] = (byte) ('0' + ((v / 100) % 10));
            buf[pos++] = (byte) ('0' + ((v / 10) % 10));
            buf[pos++] = (byte) ('0' + (v % 10));
        }

        private void writeByteaHex(byte[] bytes, ByteChunkFlusher flusher) throws SQLException {
            ensureSpace(2, flusher);
            buf[pos++] = '\\';
            buf[pos++] = 'x';
            for (int i = 0; i < bytes.length; i++) {
                if (pos + 2 > buf.length) {
                    flushBuffer(flusher);
                }
                int b = bytes[i] & 0xFF;
                buf[pos++] = HEX_DIGITS[b >>> 4];
                buf[pos++] = HEX_DIGITS[b & 0x0F];
            }
        }

        private void writeCsvString(String s, ByteChunkFlusher flusher) throws SQLException {
            int len = s.length();
            boolean needsQuote = false;
            int nonNulLen = 0;
            char firstNonNul = 0;
            char secondNonNul = 0;
            for (int i = 0; i < len; i++) {
                char ch = s.charAt(i);
                if (ch == '\0') {
                    continue;
                }
                if (nonNulLen == 0) firstNonNul = ch;
                else if (nonNulLen == 1) secondNonNul = ch;
                nonNulLen++;
                if (ch == DELIM || ch == QUOTE || ch == '\n' || ch == '\r') {
                    needsQuote = true;
                }
            }
            if (nonNulLen == 2 && firstNonNul == '\\' && secondNonNul == 'N') {
                needsQuote = true;
            }
            if (needsQuote) {
                writeByte(QUOTE, flusher);
            }
            for (int i = 0; i < len; i++) {
                char ch = s.charAt(i);
                if (ch == '\0') {
                    continue;
                }
                if (ch < 0x80) {
                    if (needsQuote && ch == QUOTE) {
                        ensureSpace(2, flusher);
                        buf[pos++] = QUOTE;
                        buf[pos++] = QUOTE;
                    } else {
                        if (pos >= buf.length) {
                            flushBuffer(flusher);
                        }
                        buf[pos++] = (byte) ch;
                    }
                } else if (ch < 0x800) {
                    ensureSpace(2, flusher);
                    buf[pos++] = (byte) (0xC0 | (ch >> 6));
                    buf[pos++] = (byte) (0x80 | (ch & 0x3F));
                } else if (Character.isHighSurrogate(ch) && i + 1 < len && Character.isLowSurrogate(s.charAt(i + 1))) {
                    int cp = Character.toCodePoint(ch, s.charAt(++i));
                    ensureSpace(4, flusher);
                    buf[pos++] = (byte) (0xF0 | (cp >> 18));
                    buf[pos++] = (byte) (0x80 | ((cp >> 12) & 0x3F));
                    buf[pos++] = (byte) (0x80 | ((cp >> 6) & 0x3F));
                    buf[pos++] = (byte) (0x80 | (cp & 0x3F));
                } else {
                    ensureSpace(3, flusher);
                    buf[pos++] = (byte) (0xE0 | (ch >> 12));
                    buf[pos++] = (byte) (0x80 | ((ch >> 6) & 0x3F));
                    buf[pos++] = (byte) (0x80 | (ch & 0x3F));
                }
            }
            if (needsQuote) {
                writeByte(QUOTE, flusher);
            }
        }
    }

    private static void streamCopyIn(org.opengauss.copy.CopyManager ogCopyMgr,
                                     org.postgresql.copy.CopyManager pgCopyMgr,
                                     String copySql,
                                     ReusableUtf8CopyBuffer copyBuf,
                                     List<TargetRow> rows) throws SQLException {
        if (ogCopyMgr != null) {
            org.opengauss.copy.CopyIn cp = ogCopyMgr.copyIn(copySql);
            try {
                copyBuf.writeRows(rows, new ReusableUtf8CopyBuffer.ByteChunkFlusher() {
                    @Override
                    public void flush(byte[] data, int len) throws SQLException {
                        cp.writeToCopy(data, 0, len);
                    }
                });
                cp.endCopy();
            } catch (Throwable t) {
                try {
                    if (cp.isActive()) {
                        cp.cancelCopy();
                    }
                } catch (Throwable ignored) {
                }
                if (t instanceof SQLException) {
                    throw (SQLException) t;
                }
                throw new SQLException("openGauss streaming CopyIn failed: " + t.getMessage(), t);
            }
        } else {
            org.postgresql.copy.CopyIn cp = pgCopyMgr.copyIn(copySql);
            try {
                copyBuf.writeRows(rows, new ReusableUtf8CopyBuffer.ByteChunkFlusher() {
                    @Override
                    public void flush(byte[] data, int len) throws SQLException {
                        cp.writeToCopy(data, 0, len);
                    }
                });
                cp.endCopy();
            } catch (Throwable t) {
                try {
                    if (cp.isActive()) {
                        cp.cancelCopy();
                    }
                } catch (Throwable ignored) {
                }
                if (t instanceof SQLException) {
                    throw (SQLException) t;
                }
                throw new SQLException("PostgreSQL streaming CopyIn failed: " + t.getMessage(), t);
            }
        }
    }

    /**
     * Dual-track high-speed UPSERT / SKIP_DUPLICATE session for openGauss & PostgreSQL:
     * - Track A (preferred): Session-private pg_temp TEMP TABLE + streaming CopyIn + set-based INSERT ON DUPLICATE KEY/CONFLICT
     * - Track B (pure-DML fallback when TEMP privilege is revoked): Multi-VALUES batch INSERT ON DUPLICATE KEY/CONFLICT
     * - Fallback on dirty rows: recursive JDBC bisect + SAVEPOINT isolation (0 dirty rows lost)
     */
    private static class OpenGaussUpsertSession extends GenericJdbcBulkWriter.JdbcBatchSession {
        private static final AtomicLong TEMP_TBL_SEQ = new AtomicLong(1L);

        private final Connection conn;
        private final TargetWriteSpec spec;
        private final SqlQuoter quoter;
        private final boolean updateOnConflict;
        private final boolean openGaussNative;
        private final List<String> pkCols;
        private final int[] pkColIndexes;
        private final org.opengauss.copy.CopyManager ogCopyMgr;
        private final org.postgresql.copy.CopyManager pgCopyMgr;
        private final ReusableUtf8CopyBuffer copyBuf;
        private final int multiValChunkSize;

        private boolean tempTableProbed = false;
        private boolean tempTableAvailable = false;
        private String tempTableName;
        private String tempCopySql;
        private String tempMergeSql;
        private PreparedStatement reusableMultiValPs;

        OpenGaussUpsertSession(Connection conn, TargetWriteSpec spec, SqlQuoter quoter, boolean updateOnConflict)
                throws SQLException {
            super(conn, spec, quoter, buildConflictSql(conn, spec, quoter, updateOnConflict, 1));
            this.conn = conn;
            this.spec = spec;
            this.quoter = quoter;
            this.updateOnConflict = updateOnConflict;
            this.openGaussNative = isOpenGaussProtocol(conn);
            this.pkCols = resolvePkColumns(spec);
            this.pkColIndexes = resolvePkIndexes(spec.getTargetColumns(), this.pkCols);
            int colCount = spec.getTargetColumns() != null ? Math.max(1, spec.getTargetColumns().size()) : 1;
            this.multiValChunkSize = Math.min(150, Math.max(1, 2000 / colCount));

            org.opengauss.copy.CopyManager ogMgr = null;
            org.postgresql.copy.CopyManager pgMgr = null;
            if (spec.isEnableStagingUpsert()) {
                try {
                    if (conn.isWrapperFor(org.opengauss.core.BaseConnection.class)) {
                        ogMgr = new org.opengauss.copy.CopyManager(conn.unwrap(org.opengauss.core.BaseConnection.class));
                    } else if (conn.isWrapperFor(org.postgresql.core.BaseConnection.class)) {
                        pgMgr = new org.postgresql.copy.CopyManager(conn.unwrap(org.postgresql.core.BaseConnection.class));
                    }
                } catch (Throwable ignored) {
                }
            }
            this.ogCopyMgr = ogMgr;
            this.pgCopyMgr = pgMgr;
            this.copyBuf = (ogMgr != null || pgMgr != null) ? new ReusableUtf8CopyBuffer() : null;
        }

        @Override
        public WriteBatchResult writeBatch(List<TargetRow> rows, DirtyRowHandler dirtyHandler) throws SQLException {
            if (rows == null || rows.isEmpty()) {
                return new WriteBatchResult(0, 0);
            }
            if (dirtyHandler != null && dirtyHandler.shouldStop()) {
                return new WriteBatchResult(0, 0);
            }
            if (spec.isEnableStagingUpsert() && !pkCols.isEmpty() && rows.size() >= 8) {
                // Track A: pg_temp TEMP TABLE + streaming CopyIn
                if ((ogCopyMgr != null || pgCopyMgr != null) && ensureTempTableIfAllowed()) {
                    WriteBatchResult res = tryTempTableCopyMerge(rows);
                    if (res != null) {
                        return res;
                    }
                }
                // Track B: Pure-DML Multi-VALUES INSERT ON DUPLICATE KEY / ON CONFLICT (zero TEMP privilege needed)
                if (!tempTableAvailable && multiValChunkSize >= 4 && pkColIndexes.length > 0) {
                    WriteBatchResult res = tryMultiValuesUpsert(rows);
                    if (res != null) {
                        return res;
                    }
                }
            }
            return super.writeBatch(rows, dirtyHandler);
        }

        private boolean ensureTempTableIfAllowed() {
            if (tempTableProbed) {
                return tempTableAvailable;
            }
            tempTableProbed = true;
            String tbl = "_mig_stg_" + TEMP_TBL_SEQ.getAndIncrement();
            String colList = buildQuotedColList(spec.getTargetColumns(), quoter);
            String qualifiedTarget = quoter.qualifyTable(spec.getSchema(), spec.getTable());
            String createSql = "CREATE TEMP TABLE " + quoter.quoteIdentifier(tbl)
                    + " AS SELECT " + colList + " FROM " + qualifiedTarget + " WHERE 1 = 0";
            try (Statement st = conn.createStatement()) {
                st.execute(createSql);
                conn.commit();
                this.tempTableName = tbl;
                this.tempCopySql = "COPY " + quoter.quoteIdentifier(tbl) + " (" + colList
                        + ") FROM STDIN WITH (FORMAT csv, NULL '\\N', DELIMITER E'\\x1f', QUOTE E'\\x1e', ESCAPE E'\\x1e')";
                this.tempMergeSql = buildTempMergeSql(tbl, qualifiedTarget, colList);
                this.tempTableAvailable = true;
                return true;
            } catch (SQLException e) {
                try {
                    conn.rollback();
                } catch (SQLException ignored) {
                }
                log.debug("openGauss TEMP TABLE staging unavailable (likely REVOKE TEMP); switching to pure-DML multi-VALUES: {}",
                        e.getMessage());
                this.tempTableAvailable = false;
                return false;
            }
        }

        private String buildTempMergeSql(String tempTbl, String qualifiedTarget, String colList) {
            String qTemp = quoter.quoteIdentifier(tempTbl);
            String conflictSuffix = buildConflictClause(spec.getTargetColumns(), pkCols, quoter, updateOnConflict, openGaussNative);
            if (!updateOnConflict) {
                return "INSERT INTO " + qualifiedTarget + " (" + colList + ") SELECT " + colList
                        + " FROM " + qTemp + conflictSuffix;
            }
            StringBuilder pkList = new StringBuilder();
            for (int i = 0; i < pkCols.size(); i++) {
                if (i > 0) pkList.append(", ");
                pkList.append(quoter.quoteIdentifier(pkCols.get(i)));
            }
            // Deduplicate within temp batch (last inserted row wins) to prevent intra-batch duplicate key conflict errors
            return "INSERT INTO " + qualifiedTarget + " (" + colList + ") "
                    + "SELECT " + colList + " FROM ("
                    + "SELECT " + colList + ", ROW_NUMBER() OVER (PARTITION BY " + pkList + " ORDER BY ctid DESC) AS \"_mig_rn\" "
                    + "FROM " + qTemp + ") \"_mig_d\" WHERE \"_mig_rn\" = 1" + conflictSuffix;
        }

        private WriteBatchResult tryTempTableCopyMerge(List<TargetRow> rows) {
            try {
                try (Statement st = conn.createStatement()) {
                    st.execute("TRUNCATE TABLE " + quoter.quoteIdentifier(tempTableName));
                }
                streamCopyIn(ogCopyMgr, pgCopyMgr, tempCopySql, copyBuf, rows);
                try (Statement st = conn.createStatement()) {
                    st.execute(tempMergeSql);
                }
                long c0 = System.nanoTime();
                conn.commit();
                long commitNs = Math.max(0L, System.nanoTime() - c0);
                return new WriteBatchResult(rows.size(), 0, commitNs);
            } catch (SQLException ex) {
                try {
                    conn.rollback();
                } catch (SQLException ignored) {
                }
                log.debug("openGauss TEMP TABLE COPY+MERGE fallback to JDBC bisect: {}", ex.getMessage());
                return null;
            }
        }

        private WriteBatchResult tryMultiValuesUpsert(List<TargetRow> rows) {
            List<TargetRow> deduped = deduplicateByPk(rows, updateOnConflict);
            int colCount = spec.getTargetColumns().size();
            try {
                int idx = 0;
                int total = deduped.size();
                while (idx + multiValChunkSize <= total) {
                    if (reusableMultiValPs == null || reusableMultiValPs.isClosed()) {
                        String sql = buildConflictSql(conn, spec, quoter, updateOnConflict, multiValChunkSize);
                        reusableMultiValPs = conn.prepareStatement(sql);
                    }
                    for (int r = 0; r < multiValChunkSize; r++) {
                        bindRowAtOffset(reusableMultiValPs, deduped.get(idx + r), r * colCount);
                    }
                    reusableMultiValPs.executeUpdate();
                    idx += multiValChunkSize;
                }
                int rem = total - idx;
                if (rem > 0) {
                    String remSql = buildConflictSql(conn, spec, quoter, updateOnConflict, rem);
                    try (PreparedStatement ps = conn.prepareStatement(remSql)) {
                        for (int r = 0; r < rem; r++) {
                            bindRowAtOffset(ps, deduped.get(idx + r), r * colCount);
                        }
                        ps.executeUpdate();
                    }
                }
                long c0 = System.nanoTime();
                conn.commit();
                long commitNs = Math.max(0L, System.nanoTime() - c0);
                return new WriteBatchResult(rows.size(), 0, commitNs);
            } catch (SQLException ex) {
                closeMultiValStatementQuietly();
                try {
                    conn.rollback();
                } catch (SQLException ignored) {
                }
                log.debug("openGauss multi-VALUES upsert fallback to JDBC bisect: {}", ex.getMessage());
                return null;
            }
        }

        private List<TargetRow> deduplicateByPk(List<TargetRow> rows, boolean lastWins) {
            LinkedHashMap<String, TargetRow> dedup = new LinkedHashMap<String, TargetRow>(rows.size() * 2);
            List<TargetRow> nullPkRows = null;
            for (int i = 0; i < rows.size(); i++) {
                TargetRow r = rows.get(i);
                String key = buildPkKey(r);
                if (key == null) {
                    if (nullPkRows == null) nullPkRows = new ArrayList<TargetRow>();
                    nullPkRows.add(r);
                } else if (lastWins || !dedup.containsKey(key)) {
                    dedup.put(key, r);
                }
            }
            List<TargetRow> out = new ArrayList<TargetRow>(dedup.size() + (nullPkRows != null ? nullPkRows.size() : 0));
            out.addAll(dedup.values());
            if (nullPkRows != null) out.addAll(nullPkRows);
            return out;
        }

        private String buildPkKey(TargetRow r) {
            Object[] vals = r.getValues();
            if (pkColIndexes.length == 1) {
                Object v = vals[pkColIndexes[0]];
                return v != null ? normalizePkKey(v) : null;
            }
            StringBuilder sb = new StringBuilder(32);
            for (int i = 0; i < pkColIndexes.length; i++) {
                Object v = vals[pkColIndexes[i]];
                if (v == null) return null;
                if (i > 0) sb.append('\u001f');
                sb.append(normalizePkKey(v));
            }
            return sb.toString();
        }

        private static String normalizePkKey(Object val) {
            if (val instanceof BigDecimal) {
                BigDecimal bd = ((BigDecimal) val).stripTrailingZeros();
                return bd.compareTo(BigDecimal.ZERO) == 0 ? "0" : bd.toPlainString();
            }
            return String.valueOf(val);
        }

        private void bindRowAtOffset(PreparedStatement ps, TargetRow row, int offset) throws SQLException {
            Object[] vals = row.getValues();
            List<ColumnMeta> cols = spec.getTargetColumns();
            for (int i = 0; i < vals.length; i++) {
                int p = offset + i + 1;
                Object v = vals[i];
                if (v == null) {
                    ColumnMeta cm = (cols != null && i < cols.size()) ? cols.get(i) : null;
                    int jdbcType = GenericJdbcBulkWriter.JdbcBatchSession.resolveJdbcNullType(cm);
                    ps.setNull(p, jdbcType);
                } else if (v instanceof LocalDateTime) {
                    ps.setTimestamp(p, Timestamp.valueOf((LocalDateTime) v));
                } else if (v instanceof LocalDate) {
                    ps.setDate(p, Date.valueOf((LocalDate) v));
                } else if (v instanceof LocalTime) {
                    ps.setTime(p, Time.valueOf((LocalTime) v));
                } else {
                    ps.setObject(p, v);
                }
            }
        }

        private void closeMultiValStatementQuietly() {
            if (reusableMultiValPs != null) {
                try { reusableMultiValPs.close(); } catch (SQLException ignored) {}
                reusableMultiValPs = null;
            }
        }

        @Override
        public void close() throws SQLException {
            closeMultiValStatementQuietly();
            if (tempTableAvailable && tempTableName != null) {
                try (Statement st = conn.createStatement()) {
                    st.execute("DROP TABLE IF EXISTS " + quoter.quoteIdentifier(tempTableName));
                    if (!conn.getAutoCommit()) {
                        conn.commit();
                    }
                } catch (SQLException ignored) {
                }
                tempTableAvailable = false;
            }
            super.close();
        }

        private static boolean isOpenGaussProtocol(Connection conn) {
            try {
                if (conn.isWrapperFor(org.opengauss.core.BaseConnection.class)) {
                    return true;
                }
            } catch (Throwable ignored) {
            }
            try {
                String url = conn.getMetaData().getURL();
                if (url != null && url.toLowerCase().startsWith("jdbc:opengauss:")) {
                    return true;
                }
                String ver = conn.getMetaData().getDatabaseProductVersion();
                if (ver != null && ver.toLowerCase().contains("opengauss")) {
                    return true;
                }
            } catch (Throwable ignored) {
            }
            return false;
        }

        private static String buildQuotedColList(List<ColumnMeta> list, SqlQuoter quoter) {
            StringBuilder cols = new StringBuilder();
            for (int i = 0; i < list.size(); i++) {
                if (i > 0) cols.append(", ");
                cols.append(quoter.quoteIdentifier(list.get(i).getName()));
            }
            return cols.toString();
        }

        private static String buildConflictSql(Connection conn, TargetWriteSpec spec, SqlQuoter quoter,
                                               boolean updateOnConflict, int rowCount) {
            List<ColumnMeta> list = spec.getTargetColumns();
            String cols = buildQuotedColList(list, quoter);
            StringBuilder rowTuple = new StringBuilder(list.size() * 3 + 2);
            rowTuple.append('(');
            for (int i = 0; i < list.size(); i++) {
                if (i > 0) rowTuple.append(", ");
                rowTuple.append('?');
            }
            rowTuple.append(')');
            String tupleStr = rowTuple.toString();
            StringBuilder valuesBody = new StringBuilder(rowCount * (tupleStr.length() + 2));
            for (int r = 0; r < rowCount; r++) {
                if (r > 0) valuesBody.append(", ");
                valuesBody.append(tupleStr);
            }
            String baseInsert = "INSERT INTO " + quoter.qualifyTable(spec.getSchema(), spec.getTable())
                    + " (" + cols + ") VALUES " + valuesBody;

            List<String> pks = resolvePkColumns(spec);
            if (pks.isEmpty()) {
                return baseInsert;
            }
            return baseInsert + buildConflictClause(list, pks, quoter, updateOnConflict, isOpenGaussProtocol(conn));
        }

        private static String buildConflictClause(List<ColumnMeta> list, List<String> pks, SqlQuoter quoter,
                                                  boolean updateOnConflict, boolean openGaussNative) {
            Set<String> pkLower = new HashSet<String>();
            StringBuilder pkList = new StringBuilder();
            for (int i = 0; i < pks.size(); i++) {
                if (i > 0) pkList.append(", ");
                pkList.append(quoter.quoteIdentifier(pks.get(i)));
                pkLower.add(pks.get(i).toLowerCase());
            }
            if (!updateOnConflict) {
                return openGaussNative
                        ? " ON DUPLICATE KEY UPDATE NOTHING"
                        : (" ON CONFLICT (" + pkList + ") DO NOTHING");
            }
            StringBuilder updates = new StringBuilder();
            for (ColumnMeta c : list) {
                if (!pkLower.contains(c.getName().toLowerCase())) {
                    if (updates.length() > 0) updates.append(", ");
                    String qc = quoter.quoteIdentifier(c.getName());
                    updates.append(qc).append(" = EXCLUDED.").append(qc);
                }
            }
            if (updates.length() == 0) {
                return openGaussNative
                        ? " ON DUPLICATE KEY UPDATE NOTHING"
                        : (" ON CONFLICT (" + pkList + ") DO NOTHING");
            }
            return openGaussNative
                    ? (" ON DUPLICATE KEY UPDATE " + updates)
                    : (" ON CONFLICT (" + pkList + ") DO UPDATE SET " + updates);
        }

        private static List<String> resolvePkColumns(TargetWriteSpec spec) {
            List<ColumnMeta> cols = spec.getTargetColumns();
            Map<String, String> exactByLower = new HashMap<String, String>();
            for (ColumnMeta c : cols) {
                exactByLower.put(c.getName().toLowerCase(), c.getName());
            }
            List<String> pks = new ArrayList<String>();
            if (spec.getPkColumns() != null) {
                for (String pk : spec.getPkColumns()) {
                    if (pk != null && exactByLower.containsKey(pk.toLowerCase())) {
                        String exact = exactByLower.get(pk.toLowerCase());
                        if (!pks.contains(exact)) pks.add(exact);
                    }
                }
            }
            if (pks.isEmpty()) {
                for (ColumnMeta c : cols) {
                    if (c.isPrimaryKey()) pks.add(c.getName());
                }
            }
            return pks;
        }

        private static int[] resolvePkIndexes(List<ColumnMeta> cols, List<String> pks) {
            if (cols == null || pks == null || pks.isEmpty()) {
                return new int[0];
            }
            Map<String, Integer> idxByLower = new HashMap<String, Integer>();
            for (int i = 0; i < cols.size(); i++) {
                idxByLower.put(cols.get(i).getName().toLowerCase(), i);
            }
            int[] arr = new int[pks.size()];
            for (int i = 0; i < pks.size(); i++) {
                Integer idx = idxByLower.get(pks.get(i).toLowerCase());
                if (idx == null) return new int[0];
                arr[i] = idx.intValue();
            }
            return arr;
        }
    }

    /**
     * High-throughput streaming CopyIn session supporting both org.opengauss.Driver and org.postgresql.Driver,
     * with reusable UTF-8 buffer (zero large intermediate byte[] allocations), native BYTEA hex support,
     * and automatic recursive bisect fallback for dirty row isolation.
     */
    private static class CopyWithBisectSession implements TableWriteSession {
        private static final int BISECT_LEAF_THRESHOLD = 1;

        private final Connection conn;
        private final org.opengauss.copy.CopyManager ogCopyMgr;
        private final org.postgresql.copy.CopyManager pgCopyMgr;
        private final TargetWriteSpec spec;
        private final String copySql;
        private final ReusableUtf8CopyBuffer copyBuf = new ReusableUtf8CopyBuffer();
        private final GenericJdbcBulkWriter.JdbcBatchSession fallbackJdbc;

        CopyWithBisectSession(Connection conn, TargetWriteSpec spec, SqlQuoter quoter) throws SQLException {
            this.conn = conn;
            if (conn.isWrapperFor(org.opengauss.core.BaseConnection.class)) {
                this.ogCopyMgr = new org.opengauss.copy.CopyManager(conn.unwrap(org.opengauss.core.BaseConnection.class));
                this.pgCopyMgr = null;
            } else {
                this.ogCopyMgr = null;
                this.pgCopyMgr = new org.postgresql.copy.CopyManager(conn.unwrap(org.postgresql.core.BaseConnection.class));
            }
            this.spec = spec;
            if (conn.getAutoCommit()) {
                conn.setAutoCommit(false);
            }
            this.copySql = buildCopySql(spec, quoter);
            this.fallbackJdbc = new GenericJdbcBulkWriter.JdbcBatchSession(conn, spec, quoter);
        }

        private String buildCopySql(TargetWriteSpec spec, SqlQuoter quoter) {
            StringBuilder cols = new StringBuilder();
            List<ColumnMeta> list = spec.getTargetColumns();
            for (int i = 0; i < list.size(); i++) {
                if (i > 0) cols.append(", ");
                cols.append(quoter.quoteIdentifier(list.get(i).getName()));
            }
            return "COPY " + quoter.qualifyTable(spec.getSchema(), spec.getTable())
                    + " (" + cols + ") FROM STDIN WITH (FORMAT csv, NULL '\\N', DELIMITER E'\\x1f', QUOTE E'\\x1e', ESCAPE E'\\x1e')";
        }

        @Override
        public WriteBatchResult writeBatch(List<TargetRow> rows, DirtyRowHandler dirtyHandler) throws SQLException {
            if (rows == null || rows.isEmpty()) {
                return new WriteBatchResult(0, 0);
            }
            return copyOrBisect(rows, dirtyHandler);
        }

        private WriteBatchResult copyOrBisect(List<TargetRow> rows, DirtyRowHandler dirtyHandler) throws SQLException {
            if (rows.isEmpty() || (dirtyHandler != null && dirtyHandler.shouldStop())) {
                return new WriteBatchResult(0, 0);
            }
            try {
                streamCopyIn(ogCopyMgr, pgCopyMgr, copySql, copyBuf, rows);
                long c0 = System.nanoTime();
                conn.commit();
                long commitNs = Math.max(0L, System.nanoTime() - c0);
                return new WriteBatchResult(rows.size(), 0, commitNs);
            } catch (Exception ex) {
                try {
                    conn.rollback();
                } catch (SQLException ignored) {
                }
                if (dirtyHandler != null && dirtyHandler.shouldStop()) {
                    return new WriteBatchResult(0, 0);
                }
                if (rows.size() <= BISECT_LEAF_THRESHOLD) {
                    if (rows.size() == 1) {
                        // Single failing row: report COPY error directly without extra JDBC SAVEPOINT round-trips
                        SQLException sqlEx = ex instanceof SQLException ? (SQLException) ex : new SQLException(ex);
                        String errType = GenericJdbcBulkWriter.JdbcBatchSession.classifySqlError(sqlEx);
                        if (dirtyHandler != null) {
                            dirtyHandler.onDirtyRow(spec.getTable(), rows.get(0), "WRITE", errType, sqlEx.getMessage());
                        }
                        return new WriteBatchResult(0, 1);
                    }
                    return fallbackJdbc.fallbackRowByRow(rows, dirtyHandler);
                }
                int mid = rows.size() / 2;
                WriteBatchResult left = copyOrBisect(rows.subList(0, mid), dirtyHandler);
                if (dirtyHandler != null && dirtyHandler.shouldStop()) {
                    return left;
                }
                WriteBatchResult right = copyOrBisect(rows.subList(mid, rows.size()), dirtyHandler);
                return new WriteBatchResult(
                        left.getWrittenCount() + right.getWrittenCount(),
                        left.getDirtyCount() + right.getDirtyCount(),
                        left.getCommitNanos() + right.getCommitNanos());
            }
        }

        @Override
        public void close() throws SQLException {
            fallbackJdbc.close();
        }
    }

    private static class OpenGaussLifecycleHook extends GenericLifecycleHook {
        private final SqlQuoter quoter;

        OpenGaussLifecycleHook(SqlQuoter quoter) {
            this.quoter = quoter;
        }

        @Override
        public void syncAutoIncrementSequence(Connection conn, String schema, String table, String pkCol, String explicitSeqName)
                throws SQLException {
            if (pkCol == null || pkCol.trim().isEmpty()) {
                return;
            }
            String seqName = explicitSeqName;
            if (seqName == null || seqName.trim().isEmpty()) {
                String qualified = (schema != null && !schema.trim().isEmpty())
                        ? schema.trim() + "." + table.trim() : table.trim();
                try (PreparedStatement ps = conn.prepareStatement("SELECT pg_get_serial_sequence(?, ?)")) {
                    ps.setString(1, qualified);
                    ps.setString(2, pkCol.trim().toLowerCase());
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            seqName = rs.getString(1);
                        }
                    }
                }
            }
            if (seqName == null || seqName.trim().isEmpty()) {
                return;
            }
            Long maxId = null;
            String qualifiedTable = quoter.qualifyTable(schema, table);
            String maxSql = "SELECT MAX(" + quoter.quoteIdentifier(pkCol) + ") FROM " + qualifiedTable;
            try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(maxSql)) {
                if (rs.next()) {
                    Object raw = rs.getObject(1);
                    if (raw == null) {
                        log.debug("openGauss sequence sync skipped on {} (empty table or NULL PK max)", qualifiedTable);
                        return;
                    }
                    maxId = parseNumericMaxId(raw);
                    if (maxId == null) {
                        log.info("openGauss sequence sync skipped on {} (non-numeric PK max '{}')", qualifiedTable, raw);
                        return;
                    }
                }
            }
            if (maxId == null) {
                return;
            }
            long nextVal = maxId.longValue() >= Long.MAX_VALUE ? Long.MAX_VALUE : Math.max(1L, maxId.longValue() + 1L);
            try (PreparedStatement ps = conn.prepareStatement("SELECT setval(?, ?, false)")) {
                ps.setString(1, seqName);
                ps.setLong(2, nextVal);
                ps.executeQuery();
            }
            if (!conn.getAutoCommit()) {
                conn.commit();
            }
            log.info("Synchronized openGauss sequence [{}] to {}", seqName, Long.valueOf(nextVal));
        }

        private static Long parseNumericMaxId(Object raw) {
            if (raw == null) {
                return null;
            }
            if (raw instanceof Byte || raw instanceof Short || raw instanceof Integer || raw instanceof Long) {
                return Long.valueOf(((Number) raw).longValue());
            }
            if (raw instanceof java.math.BigInteger) {
                try {
                    return Long.valueOf(((java.math.BigInteger) raw).longValueExact());
                } catch (ArithmeticException ex) {
                    return null;
                }
            }
            if (raw instanceof BigDecimal) {
                try {
                    return Long.valueOf(((BigDecimal) raw).longValueExact());
                } catch (ArithmeticException ex) {
                    return null;
                }
            }
            String s = String.valueOf(raw).trim();
            if (s.isEmpty()) {
                return null;
            }
            try {
                return Long.valueOf(Long.parseLong(s));
            } catch (NumberFormatException nonNumeric) {
                return null;
            }
        }
    }
}
