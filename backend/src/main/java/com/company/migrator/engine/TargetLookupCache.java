package com.company.migrator.engine;

import com.company.migrator.common.BizException;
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
import java.util.AbstractMap;
import java.util.Base64;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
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
    private static final Pattern READONLY_SELECT_START = Pattern.compile("(?is)^(?:\\s|/\\*[\\s\\S]*?\\*/|--[^\\r\\n]*(?:\\r\\n|\\r|\\n))*(SELECT|WITH)\\b");
    private static final String SQL_ERROR_CACHE_PREFIX = "ERR_SQL|";

    private static final class CachedQueryError {
        final String message;

        CachedQueryError(String message) {
            this.message = message;
        }
    }

    /**
     * Immutable case-insensitive row map whose entrySet()/keySet()/values() preserve ONLY the original
     * SELECT column labels in exact projection order (eliminating duplicate upper/lower JSON keys while
     * still allowing cross-dialect case-insensitive lookup via get()/containsKey()).
     */
    static final class CaseInsensitiveRowMap extends AbstractMap<String, Object> {
        private final Map<String, Object> canonical;
        private final Map<String, String> lowerToCanonical;

        CaseInsensitiveRowMap(LinkedHashMap<String, Object> orderedEntries) {
            this.canonical = Collections.unmodifiableMap(orderedEntries);
            Map<String, String> index = new HashMap<String, String>(orderedEntries.size() * 2);
            for (String key : orderedEntries.keySet()) {
                if (key != null) {
                    String lower = key.toLowerCase(Locale.ROOT);
                    if (!index.containsKey(lower)) {
                        index.put(lower, key);
                    }
                }
            }
            this.lowerToCanonical = index;
        }

        @Override
        public Object get(Object key) {
            if (!(key instanceof String)) {
                return null;
            }
            String k = (String) key;
            if (canonical.containsKey(k)) {
                return canonical.get(k);
            }
            String mapped = lowerToCanonical.get(k.toLowerCase(Locale.ROOT));
            return mapped != null ? canonical.get(mapped) : null;
        }

        @Override
        public boolean containsKey(Object key) {
            if (!(key instanceof String)) {
                return false;
            }
            String k = (String) key;
            return canonical.containsKey(k) || lowerToCanonical.containsKey(k.toLowerCase(Locale.ROOT));
        }

        @Override
        public int size() {
            return canonical.size();
        }

        @Override
        public boolean isEmpty() {
            return canonical.isEmpty();
        }

        @Override
        public Set<String> keySet() {
            return canonical.keySet();
        }

        @Override
        public Collection<Object> values() {
            return canonical.values();
        }

        @Override
        public Set<Entry<String, Object>> entrySet() {
            return canonical.entrySet();
        }
    }

    private final DynamicDataSourceManager dsManager;
    private final MigDatasource targetDs;
    private final DbDialect targetDialect;
    private final String defaultSchema;
    private final String queryLabel;
    private final boolean failFastOnQueryError;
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
        this(dsManager, targetDs, targetDialect, defaultSchema, "targetSql/targetRow", false);
    }

    public TargetLookupCache(DynamicDataSourceManager dsManager,
                             MigDatasource targetDs,
                             DbDialect targetDialect,
                             String defaultSchema,
                             String queryLabel) {
        this(dsManager, targetDs, targetDialect, defaultSchema, queryLabel, false);
    }

    public TargetLookupCache(DynamicDataSourceManager dsManager,
                             MigDatasource targetDs,
                             DbDialect targetDialect,
                             String defaultSchema,
                             String queryLabel,
                             boolean failFastOnQueryError) {
        this.dsManager = dsManager;
        this.targetDs = targetDs;
        this.targetDialect = targetDialect;
        this.defaultSchema = defaultSchema;
        this.queryLabel = (queryLabel != null && !queryLabel.trim().isEmpty())
                ? queryLabel.trim() : "targetSql/targetRow";
        this.failFastOnQueryError = failFastOnQueryError;
    }

    public boolean isFailFastOnQueryError() {
        return failFastOnQueryError;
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
                    found = readCellSafely(rs, 1, Types.OTHER, queryLabel);
                }
            }
        } catch (Exception e) {
            String detail = formatSqlErrorMessage(e);
            log.warn("dbLookup 查询失败 [sql={}, key={}]: {}", sql, keyVal, detail);
            if (failFastOnQueryError) {
                throw new IllegalStateException("dbLookup 查询失败: " + detail, e);
            }
            return null;
        }

        cache.put(cacheKey, found != null ? found : NULL_SENTINEL);
        return found;
    }

    @Override
    public Object queryScalar(String sql, Object[] params) {
        return queryScalar(sql, params, false);
    }

    @Override
    public Object queryScalar(String sql, Object[] params, boolean failFast) {
        Map<String, Object> row = queryRow(sql, params, failFast);
        if (row == null || row.isEmpty()) {
            return null;
        }
        return row.values().iterator().next();
    }

    @Override
    public Map<String, Object> queryRow(String sql, Object[] params) {
        return queryRow(sql, params, false);
    }

    @Override
    @SuppressWarnings("unchecked")
    public Map<String, Object> queryRow(String sql, Object[] params, boolean failFast) {
        if (sql == null || sql.trim().isEmpty()) {
            return null;
        }
        String trimmedSql = sql.trim();
        validateReadOnlyQuery(trimmedSql, queryLabel);
        boolean effectiveFailFast = this.failFastOnQueryError || failFast;

        String sqlErrCacheKey = SQL_ERROR_CACHE_PREFIX + trimmedSql;
        Object cachedSqlErr = cache.get(sqlErrCacheKey);
        if (cachedSqlErr instanceof CachedQueryError) {
            if (effectiveFailFast) {
                throw new IllegalStateException(queryLabel + " 查询失败: " + ((CachedQueryError) cachedSqlErr).message);
            }
            return null;
        }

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
                            LinkedHashMap<String, Object> orderedEntries = new LinkedHashMap<String, Object>(colCount * 2);
                            for (int i = 1; i <= colCount; i++) {
                                String label = rsmd.getColumnLabel(i);
                                if (label == null || label.trim().isEmpty()) {
                                    label = rsmd.getColumnName(i);
                                }
                                if (label == null || label.trim().isEmpty()) {
                                    label = "COL_" + i;
                                }
                                String cleanLabel = label.trim();
                                Object val = readCellSafely(rs, i, rsmd.getColumnType(i), queryLabel);
                                orderedEntries.put(cleanLabel, val);
                            }
                            foundRow = new CaseInsensitiveRowMap(orderedEntries);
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
        } catch (BizException be) {
            throw be;
        } catch (Exception e) {
            String detail = formatSqlErrorMessage(e);
            log.warn("{} 查询失败 [sql={}]: {}", queryLabel, trimmedSql, detail);
            if (isDeterministicQueryError(e)) {
                cache.put(sqlErrCacheKey, new CachedQueryError(detail));
            }
            if (effectiveFailFast) {
                throw new IllegalStateException(queryLabel + " 查询失败: " + detail, e);
            }
            return null;
        }

        cache.put(cacheKey, foundRow != null ? foundRow : NULL_SENTINEL);
        return foundRow;
    }

    private static String formatSqlErrorMessage(Throwable e) {
        if (e == null) {
            return "未知数据库查询异常";
        }
        Throwable target = e;
        Throwable cur = e;
        while (cur != null) {
            if (cur instanceof SQLException) {
                target = cur;
                break;
            }
            cur = cur.getCause();
        }
        String msg = target.getMessage();
        if (msg == null || msg.trim().isEmpty()) {
            return target.getClass().getSimpleName();
        }
        String clean = msg.replace('\r', ' ').replace('\n', ' ').trim();
        return clean.length() > 240 ? clean.substring(0, 240) + "..." : clean;
    }

    private static boolean isDeterministicQueryError(Throwable e) {
        Throwable cur = e;
        while (cur != null) {
            if (cur instanceof SQLException) {
                String sqlState = ((SQLException) cur).getSQLState();
                if (sqlState != null && sqlState.startsWith("42")) {
                    return true;
                }
            }
            String msg = cur.getMessage();
            if (msg != null) {
                String low = msg.toLowerCase(Locale.ROOT);
                if (low.contains("ora-00942") || low.contains("ora-00904")
                        || low.contains("ora-00933") || low.contains("ora-00936")
                        || low.contains("ora-00900") || low.contains("ora-00907")
                        || low.contains("not found") || low.contains("does not exist")
                        || low.contains("doesn't exist") || low.contains("unknown column")
                        || low.contains("syntax error") || low.contains("invalid identifier")
                        || low.contains("表或视图不存在") || low.contains("语法错误")
                        || low.contains("无效的标识符") || low.contains("对象不存在")) {
                    return true;
                }
            }
            cur = cur.getCause();
        }
        return false;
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

    public static void validateReadOnlyQuery(String sql, boolean isSource) {
        validateReadOnlyQuery(sql, isSource ? "sourceSql/sourceRow" : "targetSql/targetRow");
    }

    public static void validateReadOnlyQuery(String sql, String label) {
        String tag = (label != null && !label.trim().isEmpty()) ? label.trim() : "targetSql/targetRow";
        if (sql == null || sql.trim().isEmpty()) {
            throw new IllegalArgumentException(tag + " SQL 语句不能为空");
        }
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

    private static Object readCellSafely(ResultSet rs, int index, int jdbcType, String queryLabel) throws SQLException {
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
                throw new SQLException("读取 " + queryLabel + " CLOB 字段失败: " + ioEx.getMessage(), ioEx);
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
