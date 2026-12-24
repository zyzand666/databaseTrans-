package com.company.migrator.spi.impl.mysql;

import com.company.migrator.spi.BulkWriter;
import com.company.migrator.spi.DbDialect;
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
import com.company.migrator.spi.model.SequenceMeta;
import com.company.migrator.spi.model.TableMeta;
import com.company.migrator.spi.model.TableSummary;
import com.company.migrator.spi.model.TargetWriteSpec;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Native MySQL / MariaDB Dialect:
 * - Backtick (`) identifier quoting, SELECT 1 health check, and LIMIT pagination
 * - information_schema metadata inspection with system schema filtering and table/column comments
 * - JDBC batch writes with ON DUPLICATE KEY UPDATE support for UPSERT and SKIP_DUPLICATE
 * - AUTO_INCREMENT watermark inspection and post-migration synchronization
 */
@Component
public class MySqlDialect implements DbDialect {
    private static final Logger log = LoggerFactory.getLogger(MySqlDialect.class);

    private static final Set<String> SYSTEM_SCHEMAS = Collections.unmodifiableSet(new HashSet<String>(Arrays.asList(
            "INFORMATION_SCHEMA", "MYSQL", "PERFORMANCE_SCHEMA", "SYS"
    )));

    private final SqlQuoter quoter = new GenericSqlQuoter("`", "SELECT 1");
    private final TypeMapper typeMapper = new MySqlTypeMapper();
    private final MetadataInspector inspector = new MySqlMetadataInspector(typeMapper, quoter);
    private final SplitStrategy splitStrategy = new GenericSplitStrategy(quoter);
    private final BulkWriter bulkWriter = new MySqlBulkWriter(quoter);
    private final LifecycleHook lifecycleHook = new MySqlLifecycleHook(quoter);

    @Override
    public String dbType() {
        return "MYSQL";
    }

    @Override
    public DialectDescriptor descriptor() {
        return new DialectDescriptor(
                "MYSQL",
                "MySQL / MariaDB (5.7 / 8.0)",
                3306,
                "com.mysql.cj.jdbc.Driver",
                "jdbc:mysql://{host}:{port}/{database}?useUnicode=true&characterEncoding=utf8&useSSL=false&allowPublicKeyRetrieval=true&rewriteBatchedStatements=true",
                false);
    }

    @Override public MetadataInspector metadataInspector() { return inspector; }
    @Override public TypeMapper typeMapper() { return typeMapper; }
    @Override public SqlQuoter sqlQuoter() { return quoter; }
    @Override public SplitStrategy splitStrategy() { return splitStrategy; }
    @Override public BulkWriter bulkWriter() { return bulkWriter; }
    @Override public LifecycleHook lifecycleHook() { return lifecycleHook; }

    /**
     * Normalize MySQL / MariaDB information_schema.COLUMNS.COLUMN_DEFAULT so empty strings ('') and spaces (' ')
     * are preserved (never destroyed by trimNullable) and non-expression string/date defaults on MySQL are cleanly quoted.
     */
    public static String normalizeMysqlDefaultValue(String rawDefault, String dataType, String extra, boolean isMariaDb) {
        if (rawDefault == null) {
            return null;
        }
        String trimmed = rawDefault.trim();
        if (isMariaDb) {
            if ("NULL".equalsIgnoreCase(trimmed)) {
                return null;
            }
            return rawDefault;
        }
        if (extra != null && extra.toUpperCase(Locale.ROOT).contains("DEFAULT_GENERATED")) {
            return trimmed.isEmpty() ? null : trimmed;
        }
        String dt = dataType != null ? dataType.trim().toLowerCase(Locale.ROOT) : "";
        int paren = dt.indexOf('(');
        if (paren > 0) {
            dt = dt.substring(0, paren).trim();
        }
        boolean isStringType = "char".equals(dt) || "varchar".equals(dt)
                || "tinytext".equals(dt) || "text".equals(dt) || "mediumtext".equals(dt) || "longtext".equals(dt)
                || "enum".equals(dt) || "set".equals(dt) || "json".equals(dt);
        if (isStringType) {
            return "'" + rawDefault.replace("'", "''") + "'";
        }
        boolean isTemporalType = "date".equals(dt) || "datetime".equals(dt)
                || "timestamp".equals(dt) || "time".equals(dt);
        if (isTemporalType) {
            String upper = trimmed.toUpperCase(Locale.ROOT);
            if (upper.startsWith("CURRENT_TIMESTAMP") || upper.startsWith("NOW(")
                    || upper.startsWith("LOCALTIME") || upper.startsWith("LOCALTIMESTAMP")
                    || upper.startsWith("CURRENT_DATE") || upper.startsWith("CURRENT_TIME")) {
                return trimmed;
            }
            if (trimmed.length() >= 2 && trimmed.startsWith("'") && trimmed.endsWith("'")) {
                return trimmed;
            }
            return "'" + rawDefault.replace("'", "''") + "'";
        }
        return trimmed.isEmpty() ? rawDefault : trimmed;
    }

    private static class MySqlTypeMapper extends GenericTypeMapper {
        @Override
        public CanonicalType toCanonical(ColumnMeta col) {
            if (col != null && col.getNativeType() != null) {
                String nt = col.getNativeType().trim().toUpperCase(Locale.ROOT);
                if ("TINYINT(1)".equals(nt)) {
                    return CanonicalType.BOOLEAN;
                }
                int paren = nt.indexOf('(');
                String base = paren > 0 ? nt.substring(0, paren).trim() : nt;
                if (base.endsWith(" ZEROFILL")) {
                    base = base.substring(0, base.length() - " ZEROFILL".length()).trim();
                }
                if (base.endsWith(" UNSIGNED")) {
                    base = base.substring(0, base.length() - " UNSIGNED".length()).trim();
                }
                if ("DATETIME".equals(base) || "TIMESTAMP".equals(base)) {
                    return CanonicalType.TIMESTAMP;
                }
                if ("TINYTEXT".equals(base) || "TEXT".equals(base) || "MEDIUMTEXT".equals(base)
                        || "LONGTEXT".equals(base) || "JSON".equals(base)) {
                    return CanonicalType.TEXT;
                }
                if ("TINYBLOB".equals(base) || "BLOB".equals(base) || "MEDIUMBLOB".equals(base)
                        || "LONGBLOB".equals(base)) {
                    return CanonicalType.BLOB;
                }
                if ("YEAR".equals(base)) {
                    return CanonicalType.INT;
                }
            }
            return super.toCanonical(col);
        }
    }

    private static class MySqlMetadataInspector extends GenericMetadataInspector {
        MySqlMetadataInspector(TypeMapper typeMapper, SqlQuoter quoter) {
            super(typeMapper, quoter);
        }

        private static String resolveDatabase(Connection conn, String schema) {
            if (schema != null && !schema.trim().isEmpty()) {
                return schema.trim();
            }
            try {
                String cat = conn.getCatalog();
                if (cat != null && !cat.trim().isEmpty()) {
                    return cat.trim();
                }
            } catch (SQLException ignored) {
            }
            try {
                String s = conn.getSchema();
                if (s != null && !s.trim().isEmpty()) {
                    return s.trim();
                }
            } catch (Throwable ignored) {
            }
            return null;
        }

        @Override
        public List<String> listSchemas(Connection conn) throws SQLException {
            List<String> list = new ArrayList<String>();
            String sql = "SELECT schema_name FROM information_schema.schemata ORDER BY schema_name";
            try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
                while (rs.next()) {
                    String s = rs.getString(1);
                    if (s != null && !SYSTEM_SCHEMAS.contains(s.trim().toUpperCase(Locale.ROOT))) {
                        list.add(s);
                    }
                }
                if (!list.isEmpty()) {
                    return list;
                }
            } catch (SQLException e) {
                log.debug("Fallback to generic listSchemas for MySQL: {}", e.getMessage());
            }
            List<String> all = super.listSchemas(conn);
            List<String> filtered = new ArrayList<String>();
            for (String s : all) {
                if (s != null && !SYSTEM_SCHEMAS.contains(s.trim().toUpperCase(Locale.ROOT))) {
                    filtered.add(s);
                }
            }
            return filtered.isEmpty() ? all : filtered;
        }

        @Override
        public List<TableSummary> listTables(Connection conn, String schema) throws SQLException {
            String targetSchema = resolveDatabase(conn, schema);
            if (targetSchema == null) {
                return super.listTables(conn, schema);
            }
            String exactSql = "SELECT table_schema, table_name, "
                    + "CASE table_type WHEN 'VIEW' THEN 'VIEW' ELSE 'TABLE' END, "
                    + "table_comment, table_rows "
                    + "FROM information_schema.tables "
                    + "WHERE table_schema = ? AND table_type IN ('BASE TABLE', 'VIEW') "
                    + "ORDER BY table_name";
            try {
                List<TableSummary> list = queryInfoSchemaTables(conn, exactSql, targetSchema);
                if (list.isEmpty()) {
                    String ciSql = "SELECT table_schema, table_name, "
                            + "CASE table_type WHEN 'VIEW' THEN 'VIEW' ELSE 'TABLE' END, "
                            + "table_comment, table_rows "
                            + "FROM information_schema.tables "
                            + "WHERE LOWER(table_schema) = LOWER(?) AND table_type IN ('BASE TABLE', 'VIEW') "
                            + "ORDER BY table_name";
                    list = queryInfoSchemaTables(conn, ciSql, targetSchema);
                }
                return list;
            } catch (SQLException e) {
                log.debug("Fallback to generic listTables for MySQL: {}", e.getMessage());
                return super.listTables(conn, targetSchema);
            }
        }

        private List<TableSummary> queryInfoSchemaTables(Connection conn, String sql, String schemaName) throws SQLException {
            List<TableSummary> list = new ArrayList<TableSummary>();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, schemaName);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        Long rows = rs.getObject(5) != null ? Long.valueOf(Math.max(0L, rs.getLong(5))) : null;
                        list.add(new TableSummary(rs.getString(1), rs.getString(2), rs.getString(3),
                                trimComment(rs.getString(4)), rows));
                    }
                }
            }
            return list;
        }

        @Override
        public TableMeta inspectTable(Connection conn, String schema, String table) throws SQLException {
            String targetSchema = resolveDatabase(conn, schema);
            TableMeta meta = super.inspectTable(conn, targetSchema, table);
            if (targetSchema == null || table == null) {
                return meta;
            }

            String tabSql = "SELECT table_comment FROM information_schema.tables WHERE table_schema = ? AND table_name = ?";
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

            String colSql = "SELECT column_name, data_type, column_type, character_maximum_length, "
                    + "numeric_precision, numeric_scale, column_comment, extra, column_default "
                    + "FROM information_schema.columns "
                    + "WHERE table_schema = ? AND table_name = ? "
                    + "ORDER BY ordinal_position";
            boolean isMariaDb = false;
            try {
                String pv = conn.getMetaData() != null ? conn.getMetaData().getDatabaseProductVersion() : null;
                isMariaDb = pv != null && pv.toLowerCase(Locale.ROOT).contains("mariadb");
            } catch (Throwable ignored) {
            }
            try (PreparedStatement ps = conn.prepareStatement(colSql)) {
                ps.setString(1, targetSchema);
                ps.setString(2, table);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String colName = rs.getString(1);
                        if (colName == null) {
                            continue;
                        }
                        ColumnMeta c = byName.get(colName.toLowerCase(Locale.ROOT));
                        if (c == null) {
                            continue;
                        }
                        String dataType = rs.getString(2);
                        String colType = rs.getString(3);
                        String chosenType = (colType != null && !colType.trim().isEmpty()) ? colType.trim() : dataType;
                        if (chosenType != null && !chosenType.trim().isEmpty()) {
                            c.setNativeType(chosenType.trim());
                        }
                        if (rs.getObject(4) != null) {
                            long charLen = rs.getLong(4);
                            int clamped = charLen > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) charLen;
                            if (clamped > 0) {
                                c.setLength(clamped);
                                c.setCharLength(clamped);
                            }
                        }
                        if (rs.getObject(5) != null) {
                            int prec = rs.getInt(5);
                            c.setPrecision(prec);
                            if (c.getLength() <= 0 && "bit".equalsIgnoreCase(dataType) && prec > 0) {
                                c.setLength(prec);
                            }
                        }
                        if (rs.getObject(6) != null) {
                            c.setScale(rs.getInt(6));
                        }
                        String cc = trimComment(rs.getString(7));
                        if (cc != null) {
                            c.setComment(cc);
                        }
                        String extra = rs.getString(8);
                        if (extra != null && extra.toLowerCase(Locale.ROOT).contains("auto_increment")) {
                            c.setAutoIncrement(true);
                        }
                        String rawDefault = rs.getString(9);
                        c.setDefaultValue(normalizeMysqlDefaultValue(rawDefault, dataType, extra, isMariaDb));
                        c.setCanonicalType(typeMapper.toCanonical(c));
                    }
                }
            } catch (SQLException ignored) {
            }
            return meta;
        }

        @Override
        public SequenceMeta inspectAutoIncrement(Connection conn, String schema, String table, String pkCol) throws SQLException {
            SequenceMeta base = super.inspectAutoIncrement(conn, schema, table, pkCol);
            String targetSchema = resolveDatabase(conn, schema);
            Long maxVal = base != null ? base.getMaxTableValue() : Long.valueOf(0L);
            Long curVal = maxVal;
            if (targetSchema != null && table != null) {
                String sql = "SELECT auto_increment FROM information_schema.tables WHERE table_schema = ? AND table_name = ?";
                try (PreparedStatement ps = conn.prepareStatement(sql)) {
                    ps.setString(1, targetSchema);
                    ps.setString(2, table);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next() && rs.getObject(1) != null) {
                            curVal = Long.valueOf(rs.getLong(1));
                        }
                    }
                } catch (SQLException ignored) {
                }
            }
            return new SequenceMeta(null, curVal, maxVal);
        }
    }

    private static class MySqlBulkWriter extends GenericJdbcBulkWriter {
        MySqlBulkWriter(SqlQuoter sqlQuoter) {
            super(sqlQuoter);
        }

        @Override
        public TableWriteSession openSession(Connection conn, TargetWriteSpec spec) throws SQLException {
            String mode = spec.getWriteMode() != null ? spec.getWriteMode().trim().toUpperCase(Locale.ROOT) : "AUTO";
            if ("UPSERT".equals(mode) || "SKIP_DUPLICATE".equals(mode)) {
                List<ColumnMeta> cols = spec.getTargetColumns();
                List<String> pks = resolvePkColumns(spec);
                if (cols != null && !cols.isEmpty() && !pks.isEmpty()) {
                    String sql = buildOnDuplicateKeySql(spec, cols, pks, "UPSERT".equals(mode), sqlQuoter);
                    return new JdbcBatchSession(conn, spec, sqlQuoter, sql);
                }
            }
            return super.openSession(conn, spec);
        }

        private static String buildOnDuplicateKeySql(TargetWriteSpec spec, List<ColumnMeta> cols,
                                                     List<String> pks, boolean updateOnConflict, SqlQuoter quoter) {
            StringBuilder colList = new StringBuilder();
            StringBuilder placeholders = new StringBuilder();
            for (int i = 0; i < cols.size(); i++) {
                if (i > 0) {
                    colList.append(", ");
                    placeholders.append(", ");
                }
                colList.append(quoter.quoteIdentifier(cols.get(i).getName()));
                placeholders.append("?");
            }
            Set<String> pkLower = new HashSet<String>();
            for (String pk : pks) {
                pkLower.add(pk.toLowerCase(Locale.ROOT));
            }
            StringBuilder updateClause = new StringBuilder();
            if (updateOnConflict) {
                for (ColumnMeta c : cols) {
                    if (!pkLower.contains(c.getName().toLowerCase(Locale.ROOT))) {
                        if (updateClause.length() > 0) {
                            updateClause.append(", ");
                        }
                        String qc = quoter.quoteIdentifier(c.getName());
                        updateClause.append(qc).append(" = VALUES(").append(qc).append(")");
                    }
                }
            }
            if (updateClause.length() == 0) {
                // No-op update on first PK column: skips duplicate keys without swallowing NOT NULL / truncation errors
                String qFirstPk = quoter.quoteIdentifier(pks.get(0));
                updateClause.append(qFirstPk).append(" = ").append(qFirstPk);
            }
            return "INSERT INTO " + quoter.qualifyTable(spec.getSchema(), spec.getTable())
                    + " (" + colList + ") VALUES (" + placeholders + ") ON DUPLICATE KEY UPDATE " + updateClause;
        }

        private static List<String> resolvePkColumns(TargetWriteSpec spec) {
            List<ColumnMeta> cols = spec.getTargetColumns();
            if (cols == null || cols.isEmpty()) {
                return Collections.emptyList();
            }
            Map<String, String> exactByLower = new HashMap<String, String>();
            for (ColumnMeta c : cols) {
                exactByLower.put(c.getName().toLowerCase(Locale.ROOT), c.getName());
            }
            List<String> pks = new ArrayList<String>();
            if (spec.getPkColumns() != null) {
                for (String pk : spec.getPkColumns()) {
                    if (pk != null && exactByLower.containsKey(pk.toLowerCase(Locale.ROOT))) {
                        String exact = exactByLower.get(pk.toLowerCase(Locale.ROOT));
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
    }

    private static class MySqlLifecycleHook extends GenericLifecycleHook {
        private final SqlQuoter quoter;

        MySqlLifecycleHook(SqlQuoter quoter) {
            this.quoter = quoter;
        }

        @Override
        public void syncAutoIncrementSequence(Connection conn, String schema, String table, String pkCol, String explicitSeqName)
                throws SQLException {
            if (pkCol == null || pkCol.trim().isEmpty()) {
                return;
            }
            String qualified = quoter.qualifyTable(schema, table);
            Long maxId = null;
            String maxSql = "SELECT MAX(" + quoter.quoteIdentifier(pkCol) + ") FROM " + qualified;
            try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(maxSql)) {
                if (rs.next()) {
                    Object raw = rs.getObject(1);
                    if (raw == null) {
                        log.debug("MySQL AUTO_INCREMENT sync skipped on {} (empty table or NULL PK max)", qualified);
                        return;
                    }
                    maxId = parseNumericMaxId(raw);
                    if (maxId == null) {
                        log.info("MySQL AUTO_INCREMENT sync skipped on {} (non-numeric PK max '{}')", qualified, raw);
                        return;
                    }
                }
            }
            if (maxId == null) {
                return;
            }
            long nextVal = maxId.longValue() >= Long.MAX_VALUE ? Long.MAX_VALUE : Math.max(1L, maxId.longValue() + 1L);
            try (Statement st = conn.createStatement()) {
                st.execute("ALTER TABLE " + qualified + " AUTO_INCREMENT = " + nextVal);
                if (!conn.getAutoCommit()) {
                    conn.commit();
                }
                log.info("Synchronized MySQL AUTO_INCREMENT on {} to {}", qualified, Long.valueOf(nextVal));
            } catch (SQLException e) {
                log.debug("MySQL AUTO_INCREMENT sync skipped on {}: {}", qualified, e.getMessage());
            }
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
            if (raw instanceof java.math.BigDecimal) {
                try {
                    return Long.valueOf(((java.math.BigDecimal) raw).longValueExact());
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
