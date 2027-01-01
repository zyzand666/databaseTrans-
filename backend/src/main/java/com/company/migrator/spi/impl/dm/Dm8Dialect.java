package com.company.migrator.spi.impl.dm;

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
import com.company.migrator.spi.model.DialectDescriptor;
import com.company.migrator.spi.model.TableMeta;
import com.company.migrator.spi.model.TableSummary;
import com.company.migrator.spi.model.TargetRow;
import com.company.migrator.spi.model.TargetWriteSpec;
import com.company.migrator.spi.model.WriteBatchResult;
import java.math.BigDecimal;
import java.sql.Blob;
import java.sql.Clob;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Statement;
import java.sql.Time;
import java.sql.Timestamp;
import java.sql.Types;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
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
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Dameng DM8 built-in Dialect:
 * - Built-in DmJdbcDriver8.jar bundled in Fat JAR (dm.jdbc.driver.DmDriver)
 * - Automatic SET IDENTITY_INSERT ON/OFF when writing explicit IDs into IDENTITY tables
 * - DM8 IDENTITY / SEQUENCE watermark sync after migration
 * - System schema filtering, Oracle-compatible ROWNUM pagination, and DM8 type/error mapping
 */
@Component
public class Dm8Dialect implements DbDialect {
    private static final Logger log = LoggerFactory.getLogger(Dm8Dialect.class);

    private static final Set<String> SYSTEM_SCHEMAS = Collections.unmodifiableSet(new HashSet<String>(Arrays.asList(
            "SYS", "SYSAUDITOR", "SYSSSO", "CTISYS", "SYSGEO", "SYSGEO2", "SYSJOB", "SYSMAN", "INFORMATION_SCHEMA"
    )));

    private final SqlQuoter quoter = new Dm8SqlQuoter();
    private final TypeMapper typeMapper = new Dm8TypeMapper();
    private final MetadataInspector inspector = new Dm8MetadataInspector(typeMapper, quoter);
    private final SplitStrategy splitStrategy = new GenericSplitStrategy(quoter);
    private final BulkWriter bulkWriter = new Dm8BulkWriter(quoter);
    private final LifecycleHook lifecycleHook = new Dm8LifecycleHook(quoter);

    @Override
    public String dbType() {
        return "DM8";
    }

    @Override
    public DialectDescriptor descriptor() {
        return new DialectDescriptor(
                "DM8",
                "达梦数据库 DM8 (默认目标库)",
                5236,
                "dm.jdbc.driver.DmDriver",
                "jdbc:dm://{host}:{port}?schema={database}",
                true);
    }

    @Override public MetadataInspector metadataInspector() { return inspector; }
    @Override public TypeMapper typeMapper() { return typeMapper; }
    @Override public SqlQuoter sqlQuoter() { return quoter; }
    @Override public SplitStrategy splitStrategy() { return splitStrategy; }
    @Override public BulkWriter bulkWriter() { return bulkWriter; }
    @Override public LifecycleHook lifecycleHook() { return lifecycleHook; }

    private static class Dm8SqlQuoter extends GenericSqlQuoter {
        Dm8SqlQuoter() {
            super("\"", "SELECT 1 FROM DUAL");
        }

        @Override
        public String qualifyTable(String schema, String table) {
            if (schema == null || schema.trim().isEmpty()) {
                return quoteIdentifier(table);
            }
            String s = schema.trim();
            // DM8 schema names follow Oracle convention (uppercase unless explicitly double-quoted).
            if (!(s.startsWith("\"") && s.endsWith("\""))) {
                s = s.toUpperCase();
            }
            return quoteIdentifier(s) + "." + quoteIdentifier(table);
        }

        @Override
        public String wrapLimit(String baseSql, int limit) {
            return "SELECT * FROM (" + baseSql + "\n) _mig_sub WHERE ROWNUM <= " + Math.max(1, limit);
        }
    }

    private static class Dm8TypeMapper extends GenericTypeMapper {
        @Override
        public CanonicalType toCanonical(ColumnMeta col) {
            if (col != null && col.getNativeType() != null) {
                String nt = col.getNativeType().trim().toUpperCase();
                if (nt.startsWith("TIMESTAMPTZ") || (nt.startsWith("TIMESTAMP") && nt.contains("TIME ZONE"))) {
                    return CanonicalType.TIMESTAMPTZ;
                }
                if ("DATE".equals(nt) || nt.startsWith("TIMESTAMP") || "DATETIME".equals(nt)) {
                    return CanonicalType.TIMESTAMP;
                }
                if ("BINARY_FLOAT".equals(nt) || "REAL".equals(nt)) {
                    return CanonicalType.FLOAT;
                }
                if ("FLOAT".equals(nt) || nt.startsWith("FLOAT(")
                        || "DOUBLE".equals(nt) || "DOUBLE PRECISION".equals(nt) || "BINARY_DOUBLE".equals(nt)) {
                    // DM8 FLOAT is 64-bit IEEE double precision; never downgrade to 32-bit REAL
                    return CanonicalType.DOUBLE;
                }
                if (nt.startsWith("NUMBER") || nt.startsWith("DEC") || nt.startsWith("NUMERIC")) {
                    if (col.getScale() == 0 && col.getPrecision() > 0 && col.getPrecision() <= 9) {
                        return CanonicalType.INT;
                    }
                    if (col.getScale() == 0 && col.getPrecision() > 9 && col.getPrecision() <= 18) {
                        return CanonicalType.BIGINT;
                    }
                    return CanonicalType.DECIMAL;
                }
                if (nt.contains("CLOB") || "TEXT".equals(nt) || "LONGVARCHAR".equals(nt)) {
                    return CanonicalType.TEXT;
                }
                if (nt.contains("BLOB") || "IMAGE".equals(nt) || "LONGVARBINARY".equals(nt)) {
                    return CanonicalType.BLOB;
                }
                if ("BIT".equals(nt) || "BOOL".equals(nt) || "BOOLEAN".equals(nt)) {
                    return CanonicalType.BOOLEAN;
                }
            }
            return super.toCanonical(col);
        }

        @Override
        public Object readValue(ResultSet rs, int colIndex, ColumnMeta meta) throws SQLException {
            if (meta != null && meta.getNativeType() != null) {
                String nt = meta.getNativeType().toUpperCase();
                if ("DATE".equals(nt) || nt.startsWith("TIMESTAMP") || "DATETIME".equals(nt)) {
                    return rs.getTimestamp(colIndex);
                }
                if (nt.startsWith("NUMBER") || nt.startsWith("DEC") || nt.startsWith("NUMERIC")) {
                    if (meta.getScale() == 0 && meta.getPrecision() > 0 && meta.getPrecision() <= 9) {
                        int iv = rs.getInt(colIndex);
                        return rs.wasNull() ? null : Integer.valueOf(iv);
                    }
                    if (meta.getScale() == 0 && meta.getPrecision() > 9 && meta.getPrecision() <= 18) {
                        long lv = rs.getLong(colIndex);
                        return rs.wasNull() ? null : Long.valueOf(lv);
                    }
                    return rs.getBigDecimal(colIndex);
                }
                if (nt.contains("CLOB") || "TEXT".equals(nt)) {
                    Clob clob = rs.getClob(colIndex);
                    if (clob == null) return null;
                    try {
                        long len = clob.length();
                        return len == 0 ? "" : clob.getSubString(1, (int) Math.min(len, Integer.MAX_VALUE));
                    } finally {
                        try {
                            clob.free();
                        } catch (Throwable ignored) {
                        }
                    }
                }
                if (nt.contains("BLOB") || "IMAGE".equals(nt)) {
                    Blob blob = rs.getBlob(colIndex);
                    if (blob == null) return null;
                    try {
                        long len = blob.length();
                        return len == 0 ? new byte[0] : blob.getBytes(1, (int) Math.min(len, Integer.MAX_VALUE));
                    } finally {
                        try {
                            blob.free();
                        } catch (Throwable ignored) {
                        }
                    }
                }
            }
            return super.readValue(rs, colIndex, meta);
        }

        @Override
        protected boolean usesByteLength(ColumnMeta targetCol) {
            if (targetCol == null) {
                return false;
            }
            String nt = targetCol.getNativeType() != null ? targetCol.getNativeType().toUpperCase() : "";
            // DM8 VARCHAR / VARCHAR2 / CHAR default to UTF-8 BYTE length semantics unless explicitly CHAR-sized
            if (nt.contains("CHAR") && !nt.contains("CLOB")) {
                return targetCol.getCharLength() <= 0 || targetCol.getCharLength() == targetCol.getLength();
            }
            return false;
        }
    }

    private static class Dm8MetadataInspector extends GenericMetadataInspector {
        Dm8MetadataInspector(TypeMapper typeMapper, SqlQuoter quoter) {
            super(typeMapper, quoter);
        }

        @Override
        public List<String> listSchemas(Connection conn) throws SQLException {
            List<String> all = super.listSchemas(conn);
            List<String> filtered = new ArrayList<String>();
            for (String s : all) {
                if (s != null && !SYSTEM_SCHEMAS.contains(s.trim().toUpperCase())) {
                    filtered.add(s);
                }
            }
            return filtered.isEmpty() ? all : filtered;
        }

        @Override
        public List<TableSummary> listTables(Connection conn, String schema) throws SQLException {
            String owner = (schema != null && !schema.trim().isEmpty()) ? schema.trim().toUpperCase() : conn.getSchema();
            // DM8 native TABLE_ROWCOUNT(owner, table_name) reads live segment row counts in O(1)
            // without requiring DBMS_STATS.GATHER_TABLE_STATS (ALL_TABLES.NUM_ROWS is NULL/stale until stats are gathered).
            String liveSql = "SELECT t.owner, t.table_name, c.comments, TABLE_ROWCOUNT(t.owner, t.table_name) "
                    + "FROM all_tables t "
                    + "LEFT JOIN all_tab_comments c ON t.owner = c.owner AND t.table_name = c.table_name "
                    + "WHERE t.owner = ? ORDER BY t.table_name";
            try {
                return queryDmTables(conn, liveSql, owner);
            } catch (SQLException liveEx) {
                log.debug("DM8 TABLE_ROWCOUNT listTables fallback to num_rows: {}", liveEx.getMessage());
            }
            String statsSql = "SELECT t.owner, t.table_name, c.comments, t.num_rows "
                    + "FROM all_tables t "
                    + "LEFT JOIN all_tab_comments c ON t.owner = c.owner AND t.table_name = c.table_name "
                    + "WHERE t.owner = ? ORDER BY t.table_name";
            try {
                return queryDmTables(conn, statsSql, owner);
            } catch (SQLException e) {
                log.debug("Fallback to generic listTables for DM8: {}", e.getMessage());
                return super.listTables(conn, owner);
            }
        }

        private List<TableSummary> queryDmTables(Connection conn, String sql, String owner) throws SQLException {
            List<TableSummary> list = new ArrayList<TableSummary>();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, owner);
                ps.setFetchSize(2000);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        Long rows = rs.getObject(4) != null ? Long.valueOf(Math.max(0L, rs.getLong(4))) : null;
                        list.add(new TableSummary(rs.getString(1), rs.getString(2), "TABLE",
                                trimComment(rs.getString(3)), rows));
                    }
                }
            }
            return list;
        }

        @Override
        public TableMeta inspectTable(Connection conn, String schema, String table) throws SQLException {
            String owner = (schema != null && !schema.trim().isEmpty()) ? schema.trim().toUpperCase() : conn.getSchema();
            String tbl = table.trim();
            TableMeta meta = super.inspectTable(conn, owner, tbl);

            // Load DM8 table comment from ALL_TAB_COMMENTS
            String tabCommentSql = "SELECT comments FROM all_tab_comments WHERE owner = ? AND table_name = ?";
            try (PreparedStatement ps = conn.prepareStatement(tabCommentSql)) {
                ps.setString(1, owner);
                ps.setString(2, tbl);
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
                byName.put(c.getName().toUpperCase(), c);
            }

            // Enrich length / precision / scale from ALL_TAB_COLUMNS and column comments from ALL_COL_COMMENTS.
            // Note: on DM8, ALL_COL_COMMENTS.OWNER is the DB user owning the schema, while ALL_COL_COMMENTS.SCHEMA_NAME
            // holds the actual schema name (fallback to native SYSCOLUMNCOMMENTS.SCHNAME if needed).
            boolean enrichedWithComments = false;
            String colSql = "SELECT t.column_name, t.data_type, t.data_length, t.data_precision, t.data_scale, c.comments "
                    + "FROM all_tab_columns t "
                    + "LEFT JOIN all_col_comments c ON c.schema_name = t.owner AND c.table_name = t.table_name AND c.column_name = t.column_name "
                    + "WHERE t.owner = ? AND t.table_name = ?";
            try (PreparedStatement ps = conn.prepareStatement(colSql)) {
                ps.setString(1, owner);
                ps.setString(2, tbl);
                ps.setFetchSize(500);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        ColumnMeta c = byName.get(rs.getString(1).toUpperCase());
                        if (c != null) {
                            c.setNativeType(rs.getString(2));
                            c.setLength(rs.getInt(3));
                            c.setPrecision(rs.getObject(4) != null ? rs.getInt(4) : 0);
                            c.setScale(rs.getObject(5) != null ? rs.getInt(5) : 0);
                            String cc = trimComment(rs.getString(6));
                            if (cc != null) {
                                c.setComment(cc);
                            }
                            c.setCanonicalType(typeMapper.toCanonical(c));
                        }
                    }
                    enrichedWithComments = true;
                }
            } catch (SQLException ignored) {
            }
            if (!enrichedWithComments) {
                String fallbackColSql = "SELECT column_name, data_type, data_length, data_precision, data_scale "
                        + "FROM all_tab_columns WHERE owner = ? AND table_name = ?";
                try (PreparedStatement ps = conn.prepareStatement(fallbackColSql)) {
                    ps.setString(1, owner);
                    ps.setString(2, tbl);
                    ps.setFetchSize(500);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            ColumnMeta c = byName.get(rs.getString(1).toUpperCase());
                            if (c != null) {
                                c.setNativeType(rs.getString(2));
                                c.setLength(rs.getInt(3));
                                c.setPrecision(rs.getObject(4) != null ? rs.getInt(4) : 0);
                                c.setScale(rs.getObject(5) != null ? rs.getInt(5) : 0);
                                c.setCanonicalType(typeMapper.toCanonical(c));
                            }
                        }
                    }
                } catch (SQLException ignored) {
                }
                String sysColCommentSql = "SELECT colname, comment$ FROM SYSCOLUMNCOMMENTS "
                        + "WHERE schname = ? AND tvname = ? AND comment$ IS NOT NULL";
                try (PreparedStatement ps = conn.prepareStatement(sysColCommentSql)) {
                    ps.setString(1, owner);
                    ps.setString(2, tbl);
                    ps.setFetchSize(500);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            String colName = rs.getString(1);
                            if (colName == null) continue;
                            ColumnMeta c = byName.get(colName.toUpperCase());
                            String cc = trimComment(rs.getString(2));
                            if (c != null && cc != null) {
                                c.setComment(cc);
                            }
                        }
                    }
                } catch (SQLException ignored) {
                }
            }

            // Detect DM8 IDENTITY columns via SYSCOLUMNS (INFO2 & 1 = 1)
            String idSql = "SELECT c.NAME FROM SYSCOLUMNS c "
                    + "JOIN SYSOBJECTS t ON c.ID = t.ID "
                    + "JOIN SYSOBJECTS s ON t.SCHID = s.ID "
                    + "WHERE s.TYPE$ = 'SCH' AND s.NAME = ? AND t.NAME = ? AND (c.INFO2 & 1) = 1";
            try (PreparedStatement ps = conn.prepareStatement(idSql)) {
                ps.setString(1, owner);
                ps.setString(2, tbl);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        ColumnMeta c = byName.get(rs.getString(1).toUpperCase());
                        if (c != null) {
                            c.setAutoIncrement(true);
                        }
                    }
                }
            } catch (SQLException ignored) {
            }

            return meta;
        }
    }

    /**
     * DM8 JDBC Batch writer with automatic SET IDENTITY_INSERT ON/OFF, java.time binding compatibility,
     * and row-level SAVEPOINT dirty isolation.
     */
    private static class Dm8BulkWriter implements BulkWriter {
        private final SqlQuoter quoter;

        Dm8BulkWriter(SqlQuoter quoter) {
            this.quoter = quoter;
        }

        @Override
        public TableWriteSession openSession(Connection conn, TargetWriteSpec spec) throws SQLException {
            return new Dm8BatchSession(conn, spec, quoter);
        }
    }

    private static class Dm8BatchSession implements TableWriteSession {
        private static final int BISECT_LEAF_THRESHOLD = 16;
        private static final int SKIP_PRECHECK_CHUNK = 500;

        private final Connection conn;
        private final TargetWriteSpec spec;
        private final SqlQuoter quoter;
        private final String writeMode;
        private final String plainInsertSql;
        private final String insertSql;
        private final String qualifiedTable;
        private final List<String> pkCols;
        private final int[] pkColIndexes;
        private final boolean hasIdentityCol;
        private final boolean singleTargetSession;
        private final int multiMergeChunkSize;
        private boolean identityInsertEnabled = false;
        private boolean multiMergeDisabled = false;
        private PreparedStatement reusablePs;
        private PreparedStatement reusablePlainInsertPs;
        private PreparedStatement reusableMultiMergePs;

        Dm8BatchSession(Connection conn, TargetWriteSpec spec, SqlQuoter quoter) throws SQLException {
            this.conn = conn;
            this.spec = spec;
            this.quoter = quoter;
            this.writeMode = spec.getWriteMode() != null ? spec.getWriteMode().trim().toUpperCase() : "AUTO";
            this.qualifiedTable = quoter.qualifyTable(spec.getSchema(), spec.getTable());
            this.pkCols = resolvePkColumns(spec);
            this.pkColIndexes = resolvePkIndexes(spec.getTargetColumns(), this.pkCols);
            this.plainInsertSql = buildPlainInsertSql(spec, quoter);
            this.insertSql = buildInsertSql(spec, quoter);
            this.singleTargetSession = spec.isSingleTargetSession();
            int colCount = spec.getTargetColumns() != null ? Math.max(1, spec.getTargetColumns().size()) : 1;
            this.multiMergeChunkSize = Math.min(80, Math.max(1, 1800 / colCount));
            boolean idCol = false;
            if (spec.getTargetColumns() != null) {
                for (ColumnMeta c : spec.getTargetColumns()) {
                    if (c.isAutoIncrement()) {
                        idCol = true;
                        break;
                    }
                }
            }
            this.hasIdentityCol = idCol;
            if (conn.getAutoCommit()) {
                conn.setAutoCommit(false);
            }
        }

        private String buildPlainInsertSql(TargetWriteSpec spec, SqlQuoter quoter) {
            List<ColumnMeta> list = spec.getTargetColumns();
            StringBuilder cols = new StringBuilder();
            StringBuilder placeholders = new StringBuilder();
            for (int i = 0; i < list.size(); i++) {
                if (i > 0) {
                    cols.append(", ");
                    placeholders.append(", ");
                }
                cols.append(quoter.quoteIdentifier(list.get(i).getName()));
                placeholders.append("?");
            }
            return "INSERT INTO " + qualifiedTable + " (" + cols + ") VALUES (" + placeholders + ")";
        }

        private String buildInsertSql(TargetWriteSpec spec, SqlQuoter quoter) {
            List<ColumnMeta> list = spec.getTargetColumns();
            if (("UPSERT".equals(writeMode) || "SKIP_DUPLICATE".equals(writeMode)) && !pkCols.isEmpty()) {
                return buildMultiRowMergeSql(list, pkCols, "UPSERT".equals(writeMode), 1, quoter);
            }
            return plainInsertSql;
        }

        private List<String> resolvePkColumns(TargetWriteSpec spec) {
            List<ColumnMeta> cols = spec.getTargetColumns();
            Set<String> targetColLower = new HashSet<String>();
            Map<String, String> exactNameByLower = new HashMap<String, String>();
            for (ColumnMeta c : cols) {
                targetColLower.add(c.getName().toLowerCase());
                exactNameByLower.put(c.getName().toLowerCase(), c.getName());
            }
            List<String> pks = new ArrayList<String>();
            if (spec.getPkColumns() != null) {
                for (String pk : spec.getPkColumns()) {
                    if (pk != null && targetColLower.contains(pk.toLowerCase())) {
                        String exact = exactNameByLower.get(pk.toLowerCase());
                        if (!pks.contains(exact)) {
                            pks.add(exact);
                        }
                    }
                }
            }
            if (pks.isEmpty()) {
                for (ColumnMeta c : cols) {
                    if (c.isPrimaryKey()) {
                        pks.add(c.getName());
                    }
                }
            }
            return pks;
        }

        private int[] resolvePkIndexes(List<ColumnMeta> cols, List<String> pks) {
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
                if (idx == null) {
                    return new int[0];
                }
                arr[i] = idx.intValue();
            }
            return arr;
        }

        private String buildMultiRowMergeSql(List<ColumnMeta> list, List<String> pks,
                                             boolean updateOnMatch, int rowCount, SqlQuoter quoter) {
            Set<String> pkLower = new HashSet<String>();
            for (String pk : pks) {
                pkLower.add(pk.toLowerCase());
            }
            StringBuilder firstSelect = new StringBuilder();
            StringBuilder nextSelect = new StringBuilder();
            StringBuilder insertCols = new StringBuilder();
            StringBuilder insertVals = new StringBuilder();
            StringBuilder updateSets = new StringBuilder();
            for (int i = 0; i < list.size(); i++) {
                String qCol = quoter.quoteIdentifier(list.get(i).getName());
                if (i > 0) {
                    firstSelect.append(", ");
                    nextSelect.append(", ");
                    insertCols.append(", ");
                    insertVals.append(", ");
                }
                firstSelect.append("? AS ").append(qCol);
                nextSelect.append("?");
                insertCols.append(qCol);
                insertVals.append("\"_s\".").append(qCol);
                if (!pkLower.contains(list.get(i).getName().toLowerCase())) {
                    if (updateSets.length() > 0) {
                        updateSets.append(", ");
                    }
                    updateSets.append("\"_t\".").append(qCol).append(" = \"_s\".").append(qCol);
                }
            }
            StringBuilder usingBody = new StringBuilder(rowCount * (nextSelect.length() + 30));
            usingBody.append("SELECT ").append(firstSelect).append(" FROM DUAL");
            for (int r = 1; r < rowCount; r++) {
                usingBody.append(" UNION ALL SELECT ").append(nextSelect).append(" FROM DUAL");
            }
            StringBuilder onClause = new StringBuilder();
            for (int i = 0; i < pks.size(); i++) {
                if (i > 0) {
                    onClause.append(" AND ");
                }
                String qPk = quoter.quoteIdentifier(pks.get(i));
                onClause.append("\"_t\".").append(qPk).append(" = \"_s\".").append(qPk);
            }
            StringBuilder sql = new StringBuilder();
            sql.append("MERGE INTO ").append(qualifiedTable).append(" \"_t\" ")
                    .append("USING (").append(usingBody).append(") \"_s\" ")
                    .append("ON (").append(onClause).append(") ");
            if (updateOnMatch && updateSets.length() > 0) {
                sql.append("WHEN MATCHED THEN UPDATE SET ").append(updateSets).append(" ");
            }
            sql.append("WHEN NOT MATCHED THEN INSERT (").append(insertCols)
                    .append(") VALUES (").append(insertVals).append(")");
            return sql.toString();
        }

        private PreparedStatement getOrPrepareStatement() throws SQLException {
            if (reusablePs == null || reusablePs.isClosed()) {
                reusablePs = conn.prepareStatement(insertSql);
            }
            return reusablePs;
        }

        private PreparedStatement getOrPreparePlainInsertStatement() throws SQLException {
            if (reusablePlainInsertPs == null || reusablePlainInsertPs.isClosed()) {
                reusablePlainInsertPs = conn.prepareStatement(plainInsertSql);
            }
            return reusablePlainInsertPs;
        }

        private PreparedStatement getOrPrepareMultiMergeStatement() throws SQLException {
            if (reusableMultiMergePs == null || reusableMultiMergePs.isClosed()) {
                String sql = buildMultiRowMergeSql(spec.getTargetColumns(), pkCols, true, multiMergeChunkSize, quoter);
                reusableMultiMergePs = conn.prepareStatement(sql);
            }
            return reusableMultiMergePs;
        }

        private void closeStatementsQuietly() {
            if (reusablePs != null) {
                try { reusablePs.close(); } catch (SQLException ignored) {}
                reusablePs = null;
            }
            if (reusablePlainInsertPs != null) {
                try { reusablePlainInsertPs.close(); } catch (SQLException ignored) {}
                reusablePlainInsertPs = null;
            }
            if (reusableMultiMergePs != null) {
                try { reusableMultiMergePs.close(); } catch (SQLException ignored) {}
                reusableMultiMergePs = null;
            }
        }

        private void enableIdentityInsertIfNeeded() {
            if (!hasIdentityCol || identityInsertEnabled) {
                return;
            }
            try (Statement st = conn.createStatement()) {
                st.execute("SET IDENTITY_INSERT " + qualifiedTable + " ON");
                identityInsertEnabled = true;
                log.debug("Enabled DM8 SET IDENTITY_INSERT ON for {}", qualifiedTable);
            } catch (SQLException e) {
                log.debug("DM8 SET IDENTITY_INSERT ON skipped for {}: {}", qualifiedTable, e.getMessage());
            }
        }

        private void disableIdentityInsertIfEnabled() {
            if (!identityInsertEnabled) {
                return;
            }
            try (Statement st = conn.createStatement()) {
                st.execute("SET IDENTITY_INSERT " + qualifiedTable + " OFF");
            } catch (SQLException ignored) {
            }
            identityInsertEnabled = false;
        }

        @Override
        public WriteBatchResult writeBatch(List<TargetRow> rows, DirtyRowHandler dirtyHandler) throws SQLException {
            if (rows == null || rows.isEmpty()) {
                return new WriteBatchResult(0, 0);
            }
            if (dirtyHandler != null && dirtyHandler.shouldStop()) {
                return new WriteBatchResult(0, 0);
            }
            enableIdentityInsertIfNeeded();
            try {
                // Pure-DML fast path for SKIP_DUPLICATE (SELECT IN pre-check + fast INSERT batch, zero DDL required)
                if ("SKIP_DUPLICATE".equals(writeMode) && spec.isEnableStagingUpsert()
                        && pkColIndexes.length == 1 && rows.size() >= 8) {
                    WriteBatchResult fast = trySkipDuplicatePreCheckInsert(rows);
                    if (fast != null) {
                        return fast;
                    }
                }
                // Pure-DML fast path for UPSERT (multi-row UNION ALL MERGE, zero DDL required)
                if ("UPSERT".equals(writeMode) && spec.isEnableStagingUpsert() && !multiMergeDisabled
                        && pkColIndexes.length > 0 && multiMergeChunkSize >= 4 && rows.size() >= 4) {
                    WriteBatchResult fast = tryMultiRowMergeUpsert(rows);
                    if (fast != null) {
                        return fast;
                    }
                }
                return writeOrBisect(rows, dirtyHandler);
            } finally {
                // Only toggle OFF per batch when 1:N multi-target jobs share 1 connection;
                // for 1:1 jobs keep IDENTITY_INSERT ON until session close() to save 2 RTTs/batch.
                if (!singleTargetSession) {
                    disableIdentityInsertIfEnabled();
                }
            }
        }

        private WriteBatchResult trySkipDuplicatePreCheckInsert(List<TargetRow> rows) {
            int pkIdx = pkColIndexes[0];
            String qPk = quoter.quoteIdentifier(pkCols.get(0));
            try {
                Set<String> seenInBatch = new HashSet<String>(rows.size() * 2);
                List<TargetRow> toInsert = new ArrayList<TargetRow>(rows.size());
                for (int offset = 0; offset < rows.size(); offset += SKIP_PRECHECK_CHUNK) {
                    int end = Math.min(rows.size(), offset + SKIP_PRECHECK_CHUNK);
                    List<Object> probeKeys = new ArrayList<Object>(end - offset);
                    for (int i = offset; i < end; i++) {
                        Object pkVal = rows.get(i).getValues()[pkIdx];
                        if (pkVal != null) {
                            probeKeys.add(pkVal);
                        }
                    }
                    Set<String> existingKeys = Collections.emptySet();
                    if (!probeKeys.isEmpty()) {
                        existingKeys = queryExistingSinglePks(qPk, probeKeys);
                    }
                    for (int i = offset; i < end; i++) {
                        TargetRow r = rows.get(i);
                        Object pkVal = r.getValues()[pkIdx];
                        if (pkVal == null) {
                            toInsert.add(r);
                        } else {
                            String norm = normalizePkKey(pkVal);
                            if (!existingKeys.contains(norm) && seenInBatch.add(norm)) {
                                toInsert.add(r);
                            }
                        }
                    }
                }
                if (!toInsert.isEmpty()) {
                    PreparedStatement ps = getOrPreparePlainInsertStatement();
                    int subBatchSize = Math.max(1, spec.getBatchSize());
                    int pending = 0;
                    for (int i = 0; i < toInsert.size(); i++) {
                        bindRow(ps, toInsert.get(i), 0);
                        ps.addBatch();
                        if (++pending >= subBatchSize) {
                            ps.executeBatch();
                            pending = 0;
                        }
                    }
                    if (pending > 0) {
                        ps.executeBatch();
                    }
                }
                long c0 = System.nanoTime();
                conn.commit();
                long commitNs = Math.max(0L, System.nanoTime() - c0);
                return new WriteBatchResult(rows.size(), 0, commitNs);
            } catch (SQLException ex) {
                closeStatementsQuietly();
                try {
                    conn.rollback();
                } catch (SQLException ignored) {
                }
                log.debug("DM8 SKIP_DUPLICATE pre-check insert fallback to MERGE bisect: {}", ex.getMessage());
                return null;
            }
        }

        private Set<String> queryExistingSinglePks(String quotedPk, List<Object> keys) throws SQLException {
            StringBuilder sql = new StringBuilder(64 + keys.size() * 2);
            sql.append("SELECT ").append(quotedPk).append(" FROM ").append(qualifiedTable)
                    .append(" WHERE ").append(quotedPk).append(" IN (");
            for (int i = 0; i < keys.size(); i++) {
                if (i > 0) sql.append(',');
                sql.append('?');
            }
            sql.append(')');
            Set<String> existing = new HashSet<String>(keys.size() * 2);
            try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
                for (int i = 0; i < keys.size(); i++) {
                    Object k = keys.get(i);
                    if (k instanceof LocalDateTime) {
                        ps.setTimestamp(i + 1, Timestamp.valueOf((LocalDateTime) k));
                    } else if (k instanceof LocalDate) {
                        ps.setDate(i + 1, Date.valueOf((LocalDate) k));
                    } else {
                        ps.setObject(i + 1, k);
                    }
                }
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        Object v = rs.getObject(1);
                        if (v != null) {
                            existing.add(normalizePkKey(v));
                        }
                    }
                }
            }
            return existing;
        }

        private WriteBatchResult tryMultiRowMergeUpsert(List<TargetRow> rows) {
            // Deduplicate within batch by PK (last row wins) so DM8 never hits ORA-30926 unstable row set
            List<TargetRow> deduped = deduplicateByPkLastWins(rows);
            int colCount = spec.getTargetColumns().size();
            try {
                int idx = 0;
                int total = deduped.size();
                while (idx + multiMergeChunkSize <= total) {
                    PreparedStatement ps = getOrPrepareMultiMergeStatement();
                    for (int r = 0; r < multiMergeChunkSize; r++) {
                        bindRow(ps, deduped.get(idx + r), r * colCount);
                    }
                    ps.executeUpdate();
                    idx += multiMergeChunkSize;
                }
                int rem = total - idx;
                if (rem > 0) {
                    if (rem == 1) {
                        PreparedStatement ps = getOrPrepareStatement();
                        bindRow(ps, deduped.get(idx), 0);
                        ps.executeUpdate();
                    } else {
                        String remSql = buildMultiRowMergeSql(spec.getTargetColumns(), pkCols, true, rem, quoter);
                        try (PreparedStatement ps = conn.prepareStatement(remSql)) {
                            for (int r = 0; r < rem; r++) {
                                bindRow(ps, deduped.get(idx + r), r * colCount);
                            }
                            ps.executeUpdate();
                        }
                    }
                }
                long c0 = System.nanoTime();
                conn.commit();
                long commitNs = Math.max(0L, System.nanoTime() - c0);
                return new WriteBatchResult(rows.size(), 0, commitNs);
            } catch (SQLException ex) {
                closeStatementsQuietly();
                try {
                    conn.rollback();
                } catch (SQLException ignored) {
                }
                log.debug("DM8 multi-row MERGE fallback to single-row bisect: {}", ex.getMessage());
                return null;
            }
        }

        private List<TargetRow> deduplicateByPkLastWins(List<TargetRow> rows) {
            LinkedHashMap<String, TargetRow> dedup = new LinkedHashMap<String, TargetRow>(rows.size() * 2);
            List<TargetRow> nullPkRows = null;
            for (int i = 0; i < rows.size(); i++) {
                TargetRow r = rows.get(i);
                String key = buildCompositePkKey(r);
                if (key == null) {
                    if (nullPkRows == null) nullPkRows = new ArrayList<TargetRow>();
                    nullPkRows.add(r);
                } else {
                    dedup.put(key, r);
                }
            }
            List<TargetRow> out = new ArrayList<TargetRow>(dedup.size() + (nullPkRows != null ? nullPkRows.size() : 0));
            out.addAll(dedup.values());
            if (nullPkRows != null) {
                out.addAll(nullPkRows);
            }
            return out;
        }

        private String buildCompositePkKey(TargetRow r) {
            Object[] vals = r.getValues();
            if (pkColIndexes.length == 1) {
                Object v = vals[pkColIndexes[0]];
                return v != null ? normalizePkKey(v) : null;
            }
            StringBuilder sb = new StringBuilder(32);
            for (int i = 0; i < pkColIndexes.length; i++) {
                Object v = vals[pkColIndexes[i]];
                if (v == null) {
                    return null;
                }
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

        private WriteBatchResult writeOrBisect(List<TargetRow> rows, DirtyRowHandler dirtyHandler) throws SQLException {
            if (rows.isEmpty() || (dirtyHandler != null && dirtyHandler.shouldStop())) {
                return new WriteBatchResult(0, 0);
            }
            int subBatchSize = Math.max(1, spec.getBatchSize());
            try {
                PreparedStatement ps = getOrPrepareStatement();
                int pending = 0;
                for (int i = 0; i < rows.size(); i++) {
                    bindRow(ps, rows.get(i), 0);
                    ps.addBatch();
                    if (++pending >= subBatchSize) {
                        ps.executeBatch();
                        pending = 0;
                    }
                }
                if (pending > 0) {
                    ps.executeBatch();
                }
                long c0 = System.nanoTime();
                conn.commit();
                long commitNs = Math.max(0L, System.nanoTime() - c0);
                return new WriteBatchResult(rows.size(), 0, commitNs);
            } catch (SQLException batchEx) {
                closeStatementsQuietly();
                try {
                    conn.rollback();
                } catch (SQLException ignored) {
                }
                if (dirtyHandler != null && dirtyHandler.shouldStop()) {
                    return new WriteBatchResult(0, 0);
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

        private WriteBatchResult fallbackRowByRow(List<TargetRow> rows, DirtyRowHandler dirtyHandler) throws SQLException {
            int ok = 0;
            int dirty = 0;
            int txOps = 0;
            long commitNs = 0L;
            final int commitInterval = 100; // Keep well below DM8 512 savepoints/tx hard limit
            final boolean skipDuplicate = "SKIP_DUPLICATE".equals(writeMode);
            try (PreparedStatement ps = conn.prepareStatement(insertSql)) {
                for (TargetRow row : rows) {
                    if (dirtyHandler != null && dirtyHandler.shouldStop()) {
                        break;
                    }
                    Savepoint sp = null;
                    try {
                        sp = conn.setSavepoint();
                        bindRow(ps, row, 0);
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
                        }
                        String errType = classifyDmError(rowEx);
                        if (skipDuplicate && "UNIQUE_CONFLICT".equals(errType)) {
                            continue;
                        }
                        dirty++;
                        if (dirtyHandler != null) {
                            dirtyHandler.onDirtyRow(spec.getTable(), row, "WRITE",
                                    errType, rowEx.getMessage());
                        }
                    }
                    if (++txOps >= commitInterval) {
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

        private void bindRow(PreparedStatement ps, TargetRow row, int paramOffset) throws SQLException {
            Object[] vals = row.getValues();
            List<ColumnMeta> cols = spec.getTargetColumns();
            for (int i = 0; i < vals.length; i++) {
                int pIdx = paramOffset + i + 1;
                Object v = vals[i];
                if (v == null) {
                    ColumnMeta cm = (cols != null && i < cols.size()) ? cols.get(i) : null;
                    int jdbcType = GenericJdbcBulkWriter.JdbcBatchSession.resolveJdbcNullType(cm);
                    ps.setNull(pIdx, jdbcType);
                } else if (v instanceof LocalDateTime) {
                    ps.setTimestamp(pIdx, Timestamp.valueOf((LocalDateTime) v));
                } else if (v instanceof LocalDate) {
                    ps.setDate(pIdx, Date.valueOf((LocalDate) v));
                } else if (v instanceof LocalTime) {
                    ps.setTime(pIdx, Time.valueOf((LocalTime) v));
                } else {
                    ps.setObject(pIdx, v);
                }
            }
        }

        private static String classifyDmError(SQLException ex) {
            String msg = ex.getMessage() != null ? ex.getMessage() : "";
            String lower = msg.toLowerCase();
            if (msg.contains("唯一性约束") || lower.contains("unique") || lower.contains("duplicate")) {
                return "UNIQUE_CONFLICT";
            }
            if (msg.contains("非空") || msg.contains("NULL值") || lower.contains("not null")) {
                return "NOT_NULL";
            }
            if (msg.contains("字符串截断") || msg.contains("长度超出") || msg.contains("数据太长") || lower.contains("too long")) {
                return "LENGTH_EXCEED";
            }
            return GenericJdbcBulkWriter.JdbcBatchSession.classifySqlError(ex);
        }

        @Override
        public void close() throws SQLException {
            closeStatementsQuietly();
            disableIdentityInsertIfEnabled();
        }
    }

    private static class Dm8LifecycleHook extends GenericLifecycleHook {
        private static final Pattern NEXTVAL_SEQ_PATTERN =
                Pattern.compile("(?i)([A-Za-z0-9_\"\\.]+)\\s*\\.\\s*NEXTVAL");
        private final SqlQuoter quoter;

        Dm8LifecycleHook(SqlQuoter quoter) {
            this.quoter = quoter;
        }

        @Override
        public void syncAutoIncrementSequence(Connection conn, String schema, String table, String pkCol, String explicitSeqName)
                throws SQLException {
            if (pkCol == null || pkCol.trim().isEmpty()) {
                return;
            }
            String qualified = quoter.qualifyTable(schema, table);
            long maxId = 0L;
            String maxSql = "SELECT MAX(" + quoter.quoteIdentifier(pkCol) + ") FROM " + qualified;
            try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(maxSql)) {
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
                            return;
                        }
                    }
                }
            }
            if (maxId <= 0L) {
                return;
            }
            long nextVal = maxId + 1L;

            // 1. Explicit DM8 Sequence sync OR auto-detected DEFAULT <seq>.NEXTVAL on pkCol
            String resolvedSeqName = (explicitSeqName != null && !explicitSeqName.trim().isEmpty())
                    ? explicitSeqName.trim()
                    : detectDefaultSequenceName(conn, schema, table, pkCol);
            if (resolvedSeqName != null && !resolvedSeqName.isEmpty()) {
                syncSequenceToNextVal(conn, schema, resolvedSeqName, nextVal);
                return;
            }

            // 2. DM8 IDENTITY column check:
            // DM8 SET IDENTITY_INSERT ON automatically advances IDENTITY seed to MAX(inserted_id) + increment.
            // Verify current seed via IDENT_CURRENT for observability (DM8 does not support ALTER TABLE MODIFY IDENTITY).
            String owner = (schema != null && !schema.trim().isEmpty()) ? schema.trim().toUpperCase() : conn.getSchema();
            boolean isIdentity = false;
            String idCheckSql = "SELECT 1 FROM SYSCOLUMNS c "
                    + "JOIN SYSOBJECTS t ON c.ID = t.ID "
                    + "JOIN SYSOBJECTS s ON t.SCHID = s.ID "
                    + "WHERE s.TYPE$ = 'SCH' AND UPPER(s.NAME) = ? AND UPPER(t.NAME) = ? AND UPPER(c.NAME) = ? AND (c.INFO2 & 1) = 1";
            try (PreparedStatement ps = conn.prepareStatement(idCheckSql)) {
                ps.setString(1, owner != null ? owner.toUpperCase() : "");
                ps.setString(2, table.trim().toUpperCase());
                ps.setString(3, pkCol.trim().toUpperCase());
                try (ResultSet rs = ps.executeQuery()) {
                    isIdentity = rs.next();
                }
            } catch (SQLException ignored) {
            }
            if (!isIdentity) {
                return;
            }

            String identArg = (schema != null && !schema.trim().isEmpty())
                    ? schema.trim() + "." + table.trim()
                    : table.trim();
            try (PreparedStatement ps = conn.prepareStatement("SELECT IDENT_CURRENT(?)")) {
                ps.setString(1, identArg);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        long currentIdent = rs.getLong(1);
                        if (currentIdent >= maxId) {
                            log.info("Verified DM8 IDENTITY column [{}.{}] current seed={} >= maxId={}",
                                    qualified, pkCol, currentIdent, maxId);
                        } else {
                            log.warn("DM8 IDENTITY column [{}.{}] current seed={} < maxId={}; check IDENTITY_INSERT execution",
                                    qualified, pkCol, currentIdent, maxId);
                        }
                    }
                }
            } catch (SQLException e) {
                log.debug("IDENT_CURRENT check skipped for [{}]: {}", identArg, e.getMessage());
            }
        }

        private String detectDefaultSequenceName(Connection conn, String schema, String table, String pkCol) {
            String owner = null;
            try {
                owner = (schema != null && !schema.trim().isEmpty()) ? schema.trim().toUpperCase() : conn.getSchema();
            } catch (SQLException ignored) {
            }
            String sql = "SELECT DATA_DEFAULT FROM ALL_TAB_COLUMNS WHERE UPPER(OWNER) = ? AND UPPER(TABLE_NAME) = ? AND UPPER(COLUMN_NAME) = ?";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, owner != null ? owner.toUpperCase() : "");
                ps.setString(2, table.trim().toUpperCase());
                ps.setString(3, pkCol.trim().toUpperCase());
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        String defVal = rs.getString(1);
                        if (defVal != null && !defVal.trim().isEmpty()) {
                            Matcher m = NEXTVAL_SEQ_PATTERN.matcher(defVal);
                            if (m.find()) {
                                return m.group(1).replace("\"", "").trim();
                            }
                        }
                    }
                }
            } catch (SQLException e) {
                log.debug("DM8 default sequence inspect skipped for [{}.{}]: {}", table, pkCol, e.getMessage());
            }
            return null;
        }

        private void syncSequenceToNextVal(Connection conn, String schema, String seqName, long nextVal) {
            String seqRef = seqName.contains(".")
                    ? seqName.trim()
                    : quoter.qualifyTable(schema, seqName.trim());
            try (Statement st = conn.createStatement()) {
                long curVal = 0L;
                try (ResultSet rs = st.executeQuery("SELECT " + seqRef + ".NEXTVAL FROM DUAL")) {
                    if (rs.next()) {
                        curVal = rs.getLong(1);
                    }
                }
                long delta = nextVal - curVal - 1L;
                if (delta > 0L) {
                    st.execute("ALTER SEQUENCE " + seqRef + " INCREMENT BY " + delta);
                    try (ResultSet rs = st.executeQuery("SELECT " + seqRef + ".NEXTVAL FROM DUAL")) {
                        rs.next();
                    } finally {
                        st.execute("ALTER SEQUENCE " + seqRef + " INCREMENT BY 1");
                    }
                }
                if (!conn.getAutoCommit()) {
                    conn.commit();
                }
                log.info("Synchronized DM8 sequence [{}] next value to {}", seqRef, nextVal);
            } catch (SQLException e) {
                log.warn("Failed to sync DM8 sequence [{}]: {}", seqRef, e.getMessage());
            }
        }
    }
}
