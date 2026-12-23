package com.company.migrator.engine;

import com.company.migrator.datasource.DynamicDataSourceManager;
import com.company.migrator.entity.MigDatasource;
import com.company.migrator.spi.DbDialect;
import java.io.IOException;
import java.io.Reader;
import java.sql.Blob;
import java.sql.Clob;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import lombok.extern.slf4j.Slf4j;

/**
 * 线程安全的数据库实时反查 LRU 缓存，支撑 Aviator 表达式函数：
 * - dbLookup(table, lookupCol, keyVal, returnCol[, defaultVal])
 * - targetSql(readOnlySql, param1, ...)  — 参数化只读查询目标库并返回第 1 行第 1 列标量值
 * - targetRow(readOnlySql, param1, ...)  — 参数化只读查询目标库并返回第 1 行 Map（支持多列一次取回 + $ctx 复用）
 * - sourceSql(readOnlySql, param1, ...)  — 参数化只读查询源库（老库）并返回第 1 行第 1 列标量值
 * - sourceRow(readOnlySql, param1, ...)  — 参数化只读查询源库（老库）并返回第 1 行 Map（支持多列一次取回 + $ctx 复用）
 */
@Slf4j
public class TargetLookupCache implements TransformEngine.TargetLookupProvider {
    private static final Object NULL_SENTINEL = new Object();
    private static final String PARAM_NULL_MARKER = "\u0000NULL";
    private static final int MAX_CACHE_ENTRIES = 50_000;
    private static final int QUERY_TIMEOUT_SEC = 10;
    private static final Pattern SAFE_IDENT = Pattern.compile("^[A-Za-z0-9_$.]+$");
    private static final Pattern READONLY_SELECT_START = Pattern.compile("(?is)^(?:\\s|/\\*[\\s\\S]*?\\*/|--[^\\n]*\\n)*(SELECT|WITH)\\b");

    private final DynamicDataSourceManager dsManager;
    private final MigDatasource targetDs;
    private final DbDialect targetDialect;
    private final String defaultSchema;
    private final String queryLabel;
    private final Map<String, Object> cache = Collections.synchronizedMap(
            new LinkedHashMap<String, Object>(1024, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Object> eldest) {
                    return size() > MAX_CACHE_ENTRIES;
                }
            });

    public TargetLookupCache(DynamicDataSourceManager dsManager,
                             MigDatasource targetDs,
                             DbDialect targetDialect,
                             String defaultSchema) {
        this(dsManager, targetDs, targetDialect, defaultSchema, "targetSql/targetRow");
    }

    public TargetLookupCache(DynamicDataSourceManager dsManager,
                             MigDatasource targetDs,
                             DbDialect targetDialect,
                             String defaultSchema,
                             String queryLabel) {
        this.dsManager = dsManager;
        this.targetDs = targetDs;
        this.targetDialect = targetDialect;
        this.defaultSchema = defaultSchema;
        this.queryLabel = (queryLabel != null && !queryLabel.trim().isEmpty())
                ? queryLabel.trim() : "targetSql/targetRow";
    }

    @Override
    public Object lookup(String table, String lookupCol, Object keyVal, String returnCol) {
        if (table == null || lookupCol == null || returnCol == null || keyVal == null) {
            return null;
        }
        String t = table.trim();
        String lc = lookupCol.trim();
        String rc = returnCol.trim();
        if (!SAFE_IDENT.matcher(t).matches() || !SAFE_IDENT.matcher(lc).matches() || !SAFE_IDENT.matcher(rc).matches()) {
            throw new IllegalArgumentException("dbLookup 参数含非法标识符: " + t + "." + lc);
        }
        String cacheKey = "TBL|" + t + "|" + lc + "|" + rc + "|" + keyVal;
        Object cached = cache.get(cacheKey);
        if (cached != null) {
            return cached == NULL_SENTINEL ? null : cached;
        }

        String qualifiedTable;
        int dot = t.indexOf('.');
        if (dot > 0 && dot < t.length() - 1) {
            qualifiedTable = targetDialect.sqlQuoter().qualifyTable(t.substring(0, dot), t.substring(dot + 1));
        } else {
            qualifiedTable = targetDialect.sqlQuoter().qualifyTable(defaultSchema, t);
        }
        String sql = "SELECT " + targetDialect.sqlQuoter().quoteIdentifier(rc)
                + " FROM " + qualifiedTable
                + " WHERE " + targetDialect.sqlQuoter().quoteIdentifier(lc) + " = ?";

        Object found = null;
        try (Connection conn = dsManager.getConnection(targetDs);
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, keyVal);
            ps.setMaxRows(1);
            try { ps.setQueryTimeout(QUERY_TIMEOUT_SEC); } catch (Throwable ignored) {}
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    found = readCellSafely(rs, 1);
                }
            }
        } catch (Exception e) {
            log.warn("dbLookup 查询失败 [sql={}, key={}]: {}", sql, keyVal, e.getMessage());
            return null;
        }

        cache.put(cacheKey, found != null ? found : NULL_SENTINEL);
        return found;
    }

    @Override
    public Object queryScalar(String sql, Object[] params) {
        Map<String, Object> row = queryRow(sql, params);
        if (row == null || row.isEmpty()) {
            return null;
        }
        return row.values().iterator().next();
    }

    @Override
    @SuppressWarnings("unchecked")
    public Map<String, Object> queryRow(String sql, Object[] params) {
        if (sql == null || sql.trim().isEmpty()) {
            return null;
        }
        String trimmedSql = sql.trim();
        validateReadOnlyQuery(trimmedSql, queryLabel);

        String cacheKey = buildSqlCacheKey(trimmedSql, params);
        Object cached = cache.get(cacheKey);
        if (cached != null) {
            return cached == NULL_SENTINEL ? null : (Map<String, Object>) cached;
        }

        Map<String, Object> foundRow = null;
        try (Connection conn = dsManager.getConnection(targetDs)) {
            boolean origReadOnly = false;
            boolean readOnlyChanged = false;
            String origSchema = null;
            boolean schemaChanged = false;
            String dbType = targetDs != null ? targetDs.getDbType() : null;
            try {
                try {
                    origReadOnly = conn.isReadOnly();
                    if (!origReadOnly) {
                        conn.setReadOnly(true);
                        readOnlyChanged = true;
                    }
                } catch (Throwable ignored) {
                }
                if (defaultSchema != null && !defaultSchema.trim().isEmpty()) {
                    origSchema = safeGetSchema(conn);
                    if (origSchema == null || !origSchema.equalsIgnoreCase(defaultSchema.trim())) {
                        SourceSqlBuilder.applySessionSchema(conn, dbType, defaultSchema);
                        schemaChanged = true;
                    }
                }
                try (PreparedStatement ps = conn.prepareStatement(trimmedSql)) {
                    try { ps.setQueryTimeout(QUERY_TIMEOUT_SEC); } catch (Throwable ignored) {}
                    try { ps.setMaxRows(1); } catch (Throwable ignored) {}
                    try { ps.setFetchSize(1); } catch (Throwable ignored) {}
                    if (params != null) {
                        for (int i = 0; i < params.length; i++) {
                            Object p = params[i];
                            if (p == null) {
                                try {
                                    ps.setObject(i + 1, null);
                                } catch (SQLException nullEx) {
                                    ps.setNull(i + 1, Types.NULL);
                                }
                            } else {
                                ps.setObject(i + 1, p);
                            }
                        }
                    }
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            ResultSetMetaData rsmd = rs.getMetaData();
                            int colCount = rsmd.getColumnCount();
                            Map<String, Object> rowMap = new LinkedHashMap<String, Object>(colCount * 3);
                            // First pass: preserve exact column order so row.values().iterator().next() is always column 1
                            String[] labels = new String[colCount];
                            Object[] values = new Object[colCount];
                            for (int i = 1; i <= colCount; i++) {
                                String label = rsmd.getColumnLabel(i);
                                if (label == null || label.trim().isEmpty()) {
                                    label = rsmd.getColumnName(i);
                                }
                                if (label == null || label.trim().isEmpty()) {
                                    label = "COL_" + i;
                                }
                                labels[i - 1] = label.trim();
                                values[i - 1] = readCellSafely(rs, i, rsmd.getColumnType(i));
                                rowMap.put(labels[i - 1], values[i - 1]);
                            }
                            // Second pass: add UPPER and lower case aliases for cross-dialect convenience
                            for (int i = 0; i < colCount; i++) {
                                String up = labels[i].toUpperCase(Locale.ROOT);
                                String low = labels[i].toLowerCase(Locale.ROOT);
                                if (!rowMap.containsKey(up)) {
                                    rowMap.put(up, values[i]);
                                }
                                if (!rowMap.containsKey(low)) {
                                    rowMap.put(low, values[i]);
                                }
                            }
                            foundRow = Collections.unmodifiableMap(rowMap);
                        }
                    }
                }
            } finally {
                if (schemaChanged && origSchema != null && !origSchema.trim().isEmpty()) {
                    try {
                        SourceSqlBuilder.applySessionSchema(conn, dbType, origSchema);
                    } catch (Throwable ignored) {
                    }
                }
                if (readOnlyChanged) {
                    try {
                        conn.setReadOnly(origReadOnly);
                    } catch (Throwable ignored) {
                    }
                }
            }
        } catch (IllegalArgumentException iae) {
            throw iae;
        } catch (Exception e) {
            log.warn("{} 查询失败 [sql={}]: {}", queryLabel, trimmedSql, e.getMessage());
            return null;
        }

        cache.put(cacheKey, foundRow != null ? foundRow : NULL_SENTINEL);
        return foundRow;
    }

    private static String safeGetSchema(Connection conn) {
        if (conn == null) return null;
        try {
            String sc = conn.getSchema();
            if (sc != null && !sc.trim().isEmpty()) return sc.trim();
        } catch (Throwable ignored) {
        }
        try {
            String cat = conn.getCatalog();
            if (cat != null && !cat.trim().isEmpty()) return cat.trim();
        } catch (Throwable ignored) {
        }
        return null;
    }

    static void validateReadOnlyTargetQuery(String sql) {
        validateReadOnlyQuery(sql, "targetSql/targetRow");
    }

    static void validateReadOnlyQuery(String sql, String label) {
        String tag = (label != null && !label.trim().isEmpty()) ? label.trim() : "targetSql/targetRow";
        SourceSqlBuilder.validateReadOnlyFragment(sql, tag);
        if (!READONLY_SELECT_START.matcher(sql).find()) {
            throw new IllegalArgumentException(tag + " 仅允许执行只读 SELECT / WITH 查询语句");
        }
    }

    private static String buildSqlCacheKey(String sql, Object[] params) {
        StringBuilder sb = new StringBuilder(sql.length() + 48);
        sb.append("SQL|").append(sql).append('|');
        if (params != null && params.length > 0) {
            sb.append(params.length);
            for (Object p : params) {
                sb.append('\u0001');
                if (p == null) {
                    sb.append(PARAM_NULL_MARKER);
                } else if (p instanceof byte[]) {
                    sb.append("B64:").append(Base64.getEncoder().encodeToString((byte[]) p));
                } else {
                    sb.append(p.getClass().getSimpleName()).append(':').append(p);
                }
            }
        } else {
            sb.append('0');
        }
        return sb.toString();
    }

    private static Object readCellSafely(ResultSet rs, int index) throws SQLException {
        return readCellSafely(rs, index, Types.OTHER);
    }

    private static Object readCellSafely(ResultSet rs, int index, int jdbcType) throws SQLException {
        if (jdbcType == Types.TIMESTAMP || jdbcType == Types.TIMESTAMP_WITH_TIMEZONE) {
            Timestamp ts = rs.getTimestamp(index);
            return ts;
        }
        if (jdbcType == Types.DATE) {
            Timestamp ts = rs.getTimestamp(index);
            return ts != null ? ts : rs.getDate(index);
        }
        Object val = rs.getObject(index);
        if (val == null) {
            return null;
        }
        if (val instanceof Clob) {
            Clob clob = (Clob) val;
            try (Reader r = clob.getCharacterStream()) {
                if (r == null) return null;
                StringBuilder sb = new StringBuilder();
                char[] buf = new char[2048];
                int n;
                while ((n = r.read(buf)) >= 0) {
                    sb.append(buf, 0, n);
                }
                return sb.toString();
            } catch (IOException ioEx) {
                throw new SQLException("读取目标库 CLOB 字段失败: " + ioEx.getMessage(), ioEx);
            }
        }
        if (val instanceof Blob) {
            Blob blob = (Blob) val;
            long len = blob.length();
            if (len <= 0L) return new byte[0];
            return blob.getBytes(1L, (int) Math.min(len, 1024L * 1024L));
        }
        String clsName = val.getClass().getName();
        if (clsName.startsWith("oracle.sql.TIMESTAMP") || clsName.startsWith("oracle.sql.TIMESTAMPTZ")) {
            try {
                Timestamp ts = rs.getTimestamp(index);
                if (ts != null) return ts;
            } catch (Throwable ignored) {
            }
        }
        if (clsName.startsWith("oracle.sql.ROWID") || clsName.contains("PGobject")) {
            return rs.getString(index);
        }
        return val;
    }
}
