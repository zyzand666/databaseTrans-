package com.company.migrator.engine;

import com.company.migrator.common.BizException;
import com.company.migrator.datasource.DynamicDataSourceManager;
import com.company.migrator.entity.MigDatasource;
import com.company.migrator.spi.DbDialect;
import com.company.migrator.spi.impl.generic.GenericTypeMapper;
import com.company.migrator.spi.model.CanonicalType;
import com.company.migrator.spi.model.ColumnMeta;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.io.IOException;
import java.io.Reader;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.nio.file.Path;
import java.sql.Blob;
import java.sql.Clob;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLNonTransientConnectionException;
import java.sql.SQLRecoverableException;
import java.sql.SQLTimeoutException;
import java.sql.SQLTransientException;
import java.sql.Statement;
import java.sql.Time;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;

/**
 * High-concurrency, RTT-minimal database lookup cache and batch/preload acceleration engine, backing Aviator functions:
 * - dbLookup(table, lookupCol, keyVal, returnCol[, defaultVal])
 * - targetSql(readOnlySql, param1, ...)  — parameterized read-only target query returning scalar (row 1 col 1)
 * - targetRow(readOnlySql, param1, ...)  — parameterized read-only target query returning row 1 Map
 * - sourceSql(readOnlySql, param1, ...)  — parameterized read-only source query returning scalar (row 1 col 1)
 * - sourceRow(readOnlySql, param1, ...)  — parameterized read-only source query returning row 1 Map
 *
 * Key optimizations:
 * 1. Zero per-query setReadOnly()/getSchema()/applySessionSchema() RTTs (pool schema probed lazily once).
 * 2. Safe dialect Top-1 pushdown via SqlQuoter.wrapLimit(..., 1) with transparent fallback on exotic SQL.
 * 3. Lock-free ConcurrentHashMap bounded cache + Single-Flight deduplication + concurrency Semaphore + cancel hooks.
 * 4. Optional ColumnMeta-aware parameter type coercion preventing index-disabling implicit conversions.
 * 5. Chunked IN (...) batch prefetch & small-table full memory preload with full diagnostics telemetry.
 */
@Slf4j
public class TargetLookupCache implements TransformEngine.TargetLookupProvider, AutoCloseable {
    private static final Object NULL_SENTINEL = new Object();
    private static final String PARAM_NULL_MARKER = "\u0000NULL";
    private static final String SCHEMA_NONE_SENTINEL = "\u0000NONE";
    private static final String SCHEMA_DRIFTED_SENTINEL = "\u0000DRIFTED";
    private static final int DEFAULT_MAX_CACHE_ENTRIES = 200_000;
    private static final long ONE_GB_BYTES = 1024L * 1024L * 1024L;
    private static final long LOW_HEAP_GUARD_BYTES = 3L * ONE_GB_BYTES;
    private static final long HIGH_HEAP_NO_CAP_BYTES = 8L * ONE_GB_BYTES;
    private static final int LOW_HEAP_MAX_L1_PRELOAD = 50_000;
    private static final int MID_HEAP_MAX_L1_PRELOAD = 200_000;
    private static final int LOW_HEAP_MAX_CACHE_ENTRIES = 200_000;
    private static final int MID_HEAP_MAX_CACHE_ENTRIES = 500_000;
    private static final int DEFAULT_QUERY_TIMEOUT_SEC = 15;
    private static final long DEFAULT_SLOW_QUERY_THRESHOLD_MS = 500L;
    private static final int DEFAULT_BATCH_SIZE = 300;
    private static final int MAX_BATCH_SIZE = 500;
    private static final int DEFAULT_COMPOSITE_BATCH_SIZE = 150;
    private static final int COMPOSITE_OR_FALLBACK_BATCH_SIZE = 50;
    private static final long DEFAULT_PRELOAD_MAX_TIME_MS = 25_000L;
    private static final int SEEN_FILTER_LONGS = 65_536; // 512 KB = 4,194,304 bits
    private static final int SEEN_FILTER_BIT_MASK = (SEEN_FILTER_LONGS * 64) - 1;
    private static final long SEEN_FILTER_RESET_THRESHOLD = 1_500_000L;
    private static final int MAX_SQL_ANALYSIS_CACHE = 4096;
    private static final String KEY_COL_ALIAS = "MIG_LKP_KEY_X";
    private static final String KEY_COL_PREFIX = "MIG_LKP_KEY_";
    private static final String RN_COL_ALIAS = "MIG_LKP_RN_X";
    private static final String ORD_COL_ALIAS = "MIG_LKP_ORD_X";
    private static final String COMPOSITE_KEY_SEP = "\u0002";

    private static final Pattern SAFE_IDENT = Pattern.compile("^[A-Za-z0-9_$.]+$");
    private static final Pattern RESTORABLE_SCHEMA_PATTERN = Pattern.compile("^[A-Za-z_][A-Za-z0-9_$]{0,63}$");
    private static final Pattern URL_SCHEMA_PARAM = Pattern.compile("(?i)(?:[?&;])(?:currentSchema|schema)=([^&;]+)");
    private static final Pattern READONLY_SELECT_START = Pattern.compile(
            "(?is)^(?:\\s|/\\*[\\s\\S]*?\\*/|--[^\\r\\n]*(?:\\r\\n|\\r|\\n))*(SELECT|WITH)\\b");
    private static final Pattern SIMPLE_FROM_TABLE = Pattern.compile(
            "(?is)\\bFROM\\s+([`\"A-Za-z0-9_$.]+)");
    private static final Pattern SQL_JOIN_KEYWORD = Pattern.compile("(?i)\\bJOIN\\b");
    private static final Pattern SIMPLE_EQ_PARAM = Pattern.compile(
            "(?is)(?:([`\"A-Za-z0-9_]+)\\.)?([`\"A-Za-z0-9_]+)\\s*=\\s*\\?");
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
            Map<String, String> index = new HashMap<String, String>(Math.max(4, orderedEntries.size() * 2));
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

    /**
     * Constant equality predicate attached to a batchable or preloadable lookup query.
     */
    public static final class ConstCondition {
        private final String column;
        private final String rawColumnSql;
        private final Object value;

        public ConstCondition(String column, Object value) {
            this(column, column, value);
        }

        public ConstCondition(String column, String rawColumnSql, Object value) {
            this.column = column;
            this.rawColumnSql = (rawColumnSql != null && !rawColumnSql.trim().isEmpty()) ? rawColumnSql.trim() : column;
            this.value = value;
        }

        public String getColumn() { return column; }
        public String getRawColumnSql() { return rawColumnSql; }
        public Object getValue() { return value; }
    }

    /**
     * Specification for chunked IN (...) or composite tuple IN ((?, ?), ...) batch prefetching
     * of simple targetRow/targetSql/sourceRow/sourceSql queries.
     */
    public static final class BatchQuerySpec {
        private final String originalSql;
        private final String schema;
        private final String table;
        private final String rawFromTableSql;
        private final String matchCol;
        private final String rawMatchColSql;
        private final List<String> matchCols;
        private final List<String> rawMatchColsSql;
        private final List<String> selectCols;
        private final List<String> rawSelectColsSql;
        private final List<ConstCondition> constConditions;
        private final Object[] templateParams;
        private final int matchParamIndex;
        private final int[] matchParamIndices;
        private final String orderByCol;
        private final String rawOrderByColSql;
        private final String orderDir;

        public BatchQuerySpec(String originalSql,
                              String schema,
                              String table,
                              String rawFromTableSql,
                              String matchCol,
                              String rawMatchColSql,
                              List<String> selectCols,
                              List<String> rawSelectColsSql,
                              List<ConstCondition> constConditions,
                              Object[] templateParams,
                              int matchParamIndex,
                              String orderByCol,
                              String rawOrderByColSql,
                              String orderDir) {
            this(originalSql,
                    schema,
                    table,
                    rawFromTableSql,
                    Collections.singletonList(matchCol),
                    Collections.singletonList(
                            (rawMatchColSql != null && !rawMatchColSql.trim().isEmpty()) ? rawMatchColSql.trim() : matchCol),
                    selectCols,
                    rawSelectColsSql,
                    constConditions,
                    templateParams,
                    new int[]{matchParamIndex},
                    orderByCol,
                    rawOrderByColSql,
                    orderDir);
        }

        public BatchQuerySpec(String originalSql,
                              String schema,
                              String table,
                              String rawFromTableSql,
                              List<String> matchCols,
                              List<String> rawMatchColsSql,
                              List<String> selectCols,
                              List<String> rawSelectColsSql,
                              List<ConstCondition> constConditions,
                              Object[] templateParams,
                              int[] matchParamIndices,
                              String orderByCol,
                              String rawOrderByColSql,
                              String orderDir) {
            this.originalSql = originalSql != null ? originalSql.trim() : "";
            this.schema = schema;
            this.table = table;
            this.rawFromTableSql = (rawFromTableSql != null && !rawFromTableSql.trim().isEmpty())
                    ? rawFromTableSql.trim()
                    : (schema != null && !schema.trim().isEmpty() ? schema.trim() + "." + table : table);
            this.matchCols = matchCols != null
                    ? Collections.unmodifiableList(new ArrayList<String>(matchCols))
                    : Collections.<String>emptyList();
            List<String> cleanedRawMatchCols = new ArrayList<String>(this.matchCols.size());
            for (int i = 0; i < this.matchCols.size(); i++) {
                String raw = (rawMatchColsSql != null && i < rawMatchColsSql.size()) ? rawMatchColsSql.get(i) : null;
                cleanedRawMatchCols.add((raw != null && !raw.trim().isEmpty()) ? raw.trim() : this.matchCols.get(i));
            }
            this.rawMatchColsSql = Collections.unmodifiableList(cleanedRawMatchCols);
            this.matchCol = !this.matchCols.isEmpty() ? this.matchCols.get(0) : null;
            this.rawMatchColSql = !this.rawMatchColsSql.isEmpty() ? this.rawMatchColsSql.get(0) : this.matchCol;
            this.selectCols = selectCols != null
                    ? Collections.unmodifiableList(new ArrayList<String>(selectCols))
                    : Collections.singletonList("*");
            this.rawSelectColsSql = rawSelectColsSql != null && !rawSelectColsSql.isEmpty()
                    ? Collections.unmodifiableList(new ArrayList<String>(rawSelectColsSql))
                    : this.selectCols;
            this.constConditions = constConditions != null
                    ? Collections.unmodifiableList(new ArrayList<ConstCondition>(constConditions))
                    : Collections.<ConstCondition>emptyList();
            this.templateParams = templateParams != null ? templateParams.clone() : new Object[0];
            this.matchParamIndices = matchParamIndices != null ? matchParamIndices.clone() : new int[0];
            this.matchParamIndex = this.matchParamIndices.length > 0 ? this.matchParamIndices[0] : -1;
            this.orderByCol = orderByCol;
            this.rawOrderByColSql = (rawOrderByColSql != null && !rawOrderByColSql.trim().isEmpty())
                    ? rawOrderByColSql.trim() : orderByCol;
            this.orderDir = (orderDir != null && "DESC".equalsIgnoreCase(orderDir.trim())) ? "DESC" : "ASC";
        }

        public String getOriginalSql() { return originalSql; }
        public String getSchema() { return schema; }
        public String getTable() { return table; }
        public String getRawFromTableSql() { return rawFromTableSql; }
        public String getMatchCol() { return matchCol; }
        public String getRawMatchColSql() { return rawMatchColSql; }
        public List<String> getMatchCols() { return matchCols; }
        public List<String> getRawMatchColsSql() { return rawMatchColsSql; }
        public List<String> getSelectCols() { return selectCols; }
        public List<String> getRawSelectColsSql() { return rawSelectColsSql; }
        public List<ConstCondition> getConstConditions() { return constConditions; }
        public Object[] getTemplateParams() { return templateParams; }
        public int getMatchParamIndex() { return matchParamIndex; }
        public int[] getMatchParamIndices() { return matchParamIndices.clone(); }
        public boolean isComposite() { return matchCols.size() > 1; }
        public String getOrderByCol() { return orderByCol; }
        public String getRawOrderByColSql() { return rawOrderByColSql; }
        public String getOrderDir() { return orderDir; }

        public String getTableForMeta() {
            return (schema != null && !schema.trim().isEmpty()) ? (schema.trim() + "." + table) : table;
        }
    }

    /**
     * Binding describing a SQL query (targetRow/targetSql/sourceRow/sourceSql) satisfied by a preloaded table.
     */
    public static final class SqlPreloadBindingSpec {
        private final String originalSql;
        private final int[] matchParamIndices;
        private final Object[] templateParams;
        private final List<String> selectCols;

        public SqlPreloadBindingSpec(String originalSql,
                                     int[] matchParamIndices,
                                     Object[] templateParams,
                                     List<String> selectCols) {
            this.originalSql = originalSql != null ? originalSql.trim() : "";
            this.matchParamIndices = matchParamIndices != null ? matchParamIndices.clone() : new int[0];
            this.templateParams = templateParams != null ? templateParams.clone() : new Object[0];
            this.selectCols = selectCols != null
                    ? Collections.unmodifiableList(new ArrayList<String>(selectCols))
                    : Collections.singletonList("*");
        }

        public String getOriginalSql() { return originalSql; }
        public int[] getMatchParamIndices() { return matchParamIndices; }
        public Object[] getTemplateParams() { return templateParams; }
        public List<String> getSelectCols() { return selectCols; }
    }

    /**
     * Binding describing a dbLookup(tableArg, matchCol, ..., returnCol) call satisfied by a preloaded table.
     */
    public static final class DbLookupPreloadBindingSpec {
        private final String tableArg;
        private final String matchCol;
        private final String returnCol;

        public DbLookupPreloadBindingSpec(String tableArg, String matchCol, String returnCol) {
            this.tableArg = tableArg != null ? tableArg.trim() : "";
            this.matchCol = matchCol != null ? matchCol.trim() : "";
            this.returnCol = returnCol != null ? returnCol.trim() : "";
        }

        public String getTableArg() { return tableArg; }
        public String getMatchCol() { return matchCol; }
        public String getReturnCol() { return returnCol; }
    }

    /**
     * Specification for full small-table preloading into memory.
     */
    public static final class PreloadSpec {
        private final String schema;
        private final String table;
        private final String rawFromTableSql;
        private final boolean quoteIdentifiers;
        private final List<String> matchCols;
        private final List<String> rawMatchColsSql;
        private final List<String> selectCols;
        private final List<String> rawSelectColsSql;
        private final List<ConstCondition> constConditions;
        private final String orderByCol;
        private final String rawOrderByColSql;
        private final String orderDir;
        private final List<SqlPreloadBindingSpec> sqlBindings;
        private final List<DbLookupPreloadBindingSpec> dbLookupBindings;

        public PreloadSpec(String schema,
                           String table,
                           String rawFromTableSql,
                           boolean quoteIdentifiers,
                           List<String> matchCols,
                           List<String> rawMatchColsSql,
                           List<String> selectCols,
                           List<String> rawSelectColsSql,
                           List<ConstCondition> constConditions,
                           String orderByCol,
                           String rawOrderByColSql,
                           String orderDir,
                           List<SqlPreloadBindingSpec> sqlBindings,
                           List<DbLookupPreloadBindingSpec> dbLookupBindings) {
            this.schema = schema;
            this.table = table;
            this.rawFromTableSql = rawFromTableSql;
            this.quoteIdentifiers = quoteIdentifiers;
            this.matchCols = matchCols != null
                    ? Collections.unmodifiableList(new ArrayList<String>(matchCols))
                    : Collections.<String>emptyList();
            this.rawMatchColsSql = (rawMatchColsSql != null && !rawMatchColsSql.isEmpty())
                    ? Collections.unmodifiableList(new ArrayList<String>(rawMatchColsSql))
                    : this.matchCols;
            this.selectCols = selectCols != null
                    ? Collections.unmodifiableList(new ArrayList<String>(selectCols))
                    : Collections.singletonList("*");
            this.rawSelectColsSql = (rawSelectColsSql != null && !rawSelectColsSql.isEmpty())
                    ? Collections.unmodifiableList(new ArrayList<String>(rawSelectColsSql))
                    : this.selectCols;
            this.constConditions = constConditions != null
                    ? Collections.unmodifiableList(new ArrayList<ConstCondition>(constConditions))
                    : Collections.<ConstCondition>emptyList();
            this.orderByCol = orderByCol;
            this.rawOrderByColSql = (rawOrderByColSql != null && !rawOrderByColSql.trim().isEmpty())
                    ? rawOrderByColSql.trim() : orderByCol;
            this.orderDir = (orderDir != null && "DESC".equalsIgnoreCase(orderDir.trim())) ? "DESC" : "ASC";
            this.sqlBindings = sqlBindings != null
                    ? Collections.unmodifiableList(new ArrayList<SqlPreloadBindingSpec>(sqlBindings))
                    : Collections.<SqlPreloadBindingSpec>emptyList();
            this.dbLookupBindings = dbLookupBindings != null
                    ? Collections.unmodifiableList(new ArrayList<DbLookupPreloadBindingSpec>(dbLookupBindings))
                    : Collections.<DbLookupPreloadBindingSpec>emptyList();
        }

        public String getSchema() { return schema; }
        public String getTable() { return table; }
        public String getRawFromTableSql() { return rawFromTableSql; }
        public boolean isQuoteIdentifiers() { return quoteIdentifiers; }
        public List<String> getMatchCols() { return matchCols; }
        public List<String> getRawMatchColsSql() { return rawMatchColsSql; }
        public List<String> getSelectCols() { return selectCols; }
        public List<String> getRawSelectColsSql() { return rawSelectColsSql; }
        public List<ConstCondition> getConstConditions() { return constConditions; }
        public String getOrderByCol() { return orderByCol; }
        public String getRawOrderByColSql() { return rawOrderByColSql; }
        public String getOrderDir() { return orderDir; }
        public List<SqlPreloadBindingSpec> getSqlBindings() { return sqlBindings; }
        public List<DbLookupPreloadBindingSpec> getDbLookupBindings() { return dbLookupBindings; }

        public String getDisplayName() {
            return (schema != null && !schema.trim().isEmpty()) ? (schema.trim() + "." + table) : table;
        }
    }

    /**
     * Serializable diagnostics snapshot aligned with frontend LookupDiagnosticsItem contract.
     */
    @Data
    public static class LookupDiagnosticsSnapshot {
        private String side;
        private long totalRequests;
        private long cacheHits;
        private long preloadHits;
        @JsonInclude(JsonInclude.Include.NON_DEFAULT)
        private long offHeapPreloadHits;
        private long batchSqlCount;
        private long batchPrefetchedKeys;
        private long pointSqlCount;
        private List<String> preloadedTables = new ArrayList<String>();
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        private List<String> offHeapPreloadedTables = new ArrayList<String>();
        private double avgQueryMs;
        private long maxQueryMs;
        private long totalQueryMs;
        private long slowQueryCount;
        private long errorCount;
        private List<String> warnings = new ArrayList<String>();

        /**
         * Concise one-line Chinese summary suitable for BatchOrchestrator INFO logs.
         */
        public String formatSummary() {
            String sideLabel = "SOURCE".equalsIgnoreCase(side) ? "查老库" : "查新库";
            long totalHits = cacheHits + preloadHits;
            double hitRate = totalRequests > 0 ? (totalHits * 100.0) / totalRequests : 0.0;
            StringBuilder sb = new StringBuilder(160);
            sb.append('[').append(sideLabel).append("统计] ")
                    .append("请求=").append(totalRequests)
                    .append(", 预热命中=").append(preloadHits);
            if (offHeapPreloadHits > 0L || (offHeapPreloadedTables != null && !offHeapPreloadedTables.isEmpty())) {
                sb.append("(含L2堆外=").append(offHeapPreloadHits).append(')');
            }
            sb.append(", 缓存命中=").append(cacheHits)
                    .append(String.format(Locale.ROOT, " (总命中率=%.1f%%)", hitRate))
                    .append(", 批量IN=").append(batchSqlCount).append("次(").append(batchPrefetchedKeys).append("键)")
                    .append(", 单点SQL=").append(pointSqlCount).append("次")
                    .append(", 平均耗时=").append(avgQueryMs).append("ms")
                    .append(", 最长=").append(maxQueryMs).append("ms")
                    .append(", 慢查询=").append(slowQueryCount).append("次")
                    .append(", 异常=").append(errorCount).append("次");
            if (preloadedTables != null && !preloadedTables.isEmpty()) {
                sb.append(", 已预热表=").append(preloadedTables);
            }
            if (offHeapPreloadedTables != null && !offHeapPreloadedTables.isEmpty()) {
                sb.append(", L2堆外预热表=").append(offHeapPreloadedTables);
            }
            if (warnings != null && !warnings.isEmpty()) {
                sb.append(", 诊断提示=").append(warnings);
            }
            return sb.toString();
        }
    }

    private interface PreloadedLookupTable {
        boolean hasColumn(String colName);
        CaseInsensitiveRowMap lookupSingle(Object rawKey);
        CaseInsensitiveRowMap lookupComposite(Object[] rawKeys);
        boolean isOffHeap();
        long distinctKeyCount();
    }

    private static final class OffHeapPreloadedTable implements PreloadedLookupTable {
        private final OffHeapLookupStore store;

        OffHeapPreloadedTable(OffHeapLookupStore store) {
            this.store = store;
        }

        @Override
        public boolean hasColumn(String colName) {
            return store.hasColumn(colName);
        }

        @Override
        public CaseInsensitiveRowMap lookupSingle(Object rawKey) {
            return store.lookupSingle(rawKey);
        }

        @Override
        public CaseInsensitiveRowMap lookupComposite(Object[] rawKeys) {
            return store.lookupComposite(rawKeys);
        }

        @Override
        public boolean isOffHeap() {
            return true;
        }

        @Override
        public long distinctKeyCount() {
            return store.getDistinctKeyCount();
        }
    }

    private static final class PreloadedRowTable implements PreloadedLookupTable {
        final Map<String, CaseInsensitiveRowMap> byExactKey;
        final Map<String, CaseInsensitiveRowMap> byRtrimKey;
        final Map<String, CaseInsensitiveRowMap> byNumericKey;
        final Map<String, CaseInsensitiveRowMap> byTemporalKey;
        final Map<String, CaseInsensitiveRowMap> byLowerKey;
        final boolean[] keyPartNumeric;
        final boolean[] keyPartTemporal;
        final boolean caseInsensitiveFallback;
        final boolean allColumns;
        final Set<String> availableColsLower;

        PreloadedRowTable(Map<String, CaseInsensitiveRowMap> byExactKey,
                          Map<String, CaseInsensitiveRowMap> byRtrimKey,
                          Map<String, CaseInsensitiveRowMap> byNumericKey,
                          Map<String, CaseInsensitiveRowMap> byTemporalKey,
                          Map<String, CaseInsensitiveRowMap> byLowerKey,
                          boolean[] keyPartNumeric,
                          boolean[] keyPartTemporal,
                          boolean caseInsensitiveFallback,
                          boolean allColumns,
                          Set<String> availableColsLower) {
            this.byExactKey = byExactKey;
            this.byRtrimKey = byRtrimKey;
            this.byNumericKey = byNumericKey;
            this.byTemporalKey = byTemporalKey;
            this.byLowerKey = byLowerKey;
            this.keyPartNumeric = keyPartNumeric != null ? keyPartNumeric : new boolean[0];
            this.keyPartTemporal = keyPartTemporal != null ? keyPartTemporal : new boolean[0];
            this.caseInsensitiveFallback = caseInsensitiveFallback;
            this.allColumns = allColumns;
            this.availableColsLower = availableColsLower;
        }

        @Override
        public boolean hasColumn(String colName) {
            if (allColumns) {
                return true;
            }
            return colName != null && availableColsLower.contains(colName.trim().toLowerCase(Locale.ROOT));
        }

        @Override
        public boolean isOffHeap() {
            return false;
        }

        @Override
        public long distinctKeyCount() {
            return byExactKey.size();
        }

        @Override
        public CaseInsensitiveRowMap lookupSingle(Object rawKey) {
            if (rawKey == null || byExactKey.isEmpty()) {
                return null;
            }
            // On MySQL CI, byLowerKey holds the true CI-merged ORDER BY / first-wins row across case variants
            if (caseInsensitiveFallback && rawKey instanceof String && !byLowerKey.isEmpty()) {
                String low = rtrim((String) rawKey).toLowerCase(Locale.ROOT);
                CaseInsensitiveRowMap ciRow = byLowerKey.get(low);
                if (ciRow != null) {
                    return ciRow;
                }
            }
            String exact = canonicalSingleKey(rawKey);
            CaseInsensitiveRowMap row = byExactKey.get(exact);
            if (row != null) {
                return row;
            }
            if (rawKey instanceof String) {
                String rt = rtrim((String) rawKey);
                if (!rt.equals(exact)) {
                    row = byExactKey.get(rt);
                    if (row != null) return row;
                }
                row = byRtrimKey.get(rt);
                if (row != null) return row;
                String num = tryCanonicalNumericString((String) rawKey);
                if (num != null) {
                    row = byNumericKey.get(num);
                    if (row != null) return row;
                }
                String tm = tryCanonicalTemporalString((String) rawKey);
                if (tm != null) {
                    row = byTemporalKey.get(tm);
                    if (row != null) return row;
                }
                if (caseInsensitiveFallback && !byLowerKey.isEmpty()) {
                    row = byLowerKey.get(rt.toLowerCase(Locale.ROOT));
                    if (row != null) return row;
                }
            } else if (rawKey instanceof Number) {
                row = byNumericKey.get(exact);
                if (row != null) return row;
                row = byRtrimKey.get(exact);
                if (row != null) return row;
            } else if (isTemporalValue(rawKey)) {
                row = byTemporalKey.get(exact);
                if (row != null) return row;
            }
            return null;
        }

        @Override
        public CaseInsensitiveRowMap lookupComposite(Object[] rawKeys) {
            if (rawKeys == null || rawKeys.length == 0 || byExactKey.isEmpty()) {
                return null;
            }
            if (rawKeys.length == 1) {
                return lookupSingle(rawKeys[0]);
            }
            if (caseInsensitiveFallback && !byLowerKey.isEmpty()) {
                String alignedLower = buildAlignedCompositeKey(rawKeys, keyPartNumeric, keyPartTemporal, true);
                if (alignedLower != null) {
                    CaseInsensitiveRowMap ciRow = byLowerKey.get(alignedLower);
                    if (ciRow != null) {
                        return ciRow;
                    }
                }
            }
            String exact = buildCompositeKey(rawKeys, false, false);
            if (exact == null) {
                return null;
            }
            CaseInsensitiveRowMap row = byExactKey.get(exact);
            if (row != null) {
                return row;
            }
            String aligned = buildAlignedCompositeKey(rawKeys, keyPartNumeric, keyPartTemporal, false);
            if (aligned != null) {
                row = byExactKey.get(aligned);
                if (row != null) return row;
                row = byRtrimKey.get(aligned);
                if (row != null) return row;
            }
            String trimmed = buildCompositeKey(rawKeys, true, false);
            if (trimmed != null && !trimmed.equals(aligned)) {
                row = byRtrimKey.get(trimmed);
                if (row != null) return row;
            }
            if (caseInsensitiveFallback && !byLowerKey.isEmpty()) {
                String lower = buildCompositeKey(rawKeys, true, true);
                if (lower != null) {
                    row = byLowerKey.get(lower);
                    if (row != null) return row;
                }
            }
            return null;
        }
    }

    private static final class PreloadedSqlBinding {
        final PreloadedLookupTable table;
        final int[] matchParamIndices;
        final Object[] templateParams;
        final boolean[] isMatchSlot;
        final List<String> selectCols;
        final boolean fullProjection;

        PreloadedSqlBinding(PreloadedLookupTable table, SqlPreloadBindingSpec spec) {
            this.table = table;
            this.matchParamIndices = spec.getMatchParamIndices();
            this.templateParams = spec.getTemplateParams();
            this.isMatchSlot = new boolean[templateParams.length];
            for (int idx : matchParamIndices) {
                if (idx >= 0 && idx < isMatchSlot.length) {
                    isMatchSlot[idx] = true;
                }
            }
            this.selectCols = spec.getSelectCols();
            this.fullProjection = this.selectCols.isEmpty() || "*".equals(this.selectCols.get(0));
        }

        boolean matchesConstParams(Object[] params) {
            int pLen = params != null ? params.length : 0;
            if (pLen != templateParams.length) {
                return false;
            }
            for (int i = 0; i < templateParams.length; i++) {
                if (isMatchSlot[i]) {
                    continue;
                }
                if (!constValuesEqual(templateParams[i], params[i])) {
                    return false;
                }
            }
            return true;
        }

        CaseInsensitiveRowMap projectRow(CaseInsensitiveRowMap row) {
            if (row == null) {
                return null;
            }
            if (fullProjection || row.size() == selectCols.size()) {
                boolean exactOrder = true;
                if (!fullProjection) {
                    int idx = 0;
                    for (String k : row.keySet()) {
                        if (!k.equalsIgnoreCase(selectCols.get(idx++))) {
                            exactOrder = false;
                            break;
                        }
                    }
                }
                if (exactOrder) {
                    return row;
                }
            }
            LinkedHashMap<String, Object> projected = new LinkedHashMap<String, Object>(selectCols.size() * 2);
            for (String col : selectCols) {
                // Preserve original DB casing when present in row
                String matchedKey = col;
                for (String rk : row.keySet()) {
                    if (rk.equalsIgnoreCase(col)) {
                        matchedKey = rk;
                        break;
                    }
                }
                projected.put(matchedKey, row.get(col));
            }
            return new CaseInsensitiveRowMap(projected);
        }
    }

    private static final class PendingKey {
        final Object rawKey;
        final String cacheKey;
        boolean matched;

        PendingKey(Object rawKey, String cacheKey) {
            this.rawKey = rawKey;
            this.cacheKey = cacheKey;
        }
    }

    private static final class PendingTuple {
        final Object[] rawKeys;
        final String cacheKey;
        boolean matched;

        PendingTuple(Object[] rawKeys, String cacheKey) {
            this.rawKeys = rawKeys;
            this.cacheKey = cacheKey;
        }
    }

    private static final class PreloadLoadOutcome {
        final PreloadedLookupTable table;
        final int scannedRows;

        PreloadLoadOutcome(PreloadedLookupTable table, int scannedRows) {
            this.table = table;
            this.scannedRows = scannedRows;
        }
    }

    private static final class SqlParamHint {
        final String tableName;
        final String[] paramCols;

        SqlParamHint(String tableName, String[] paramCols) {
            this.tableName = tableName;
            this.paramCols = paramCols;
        }
    }

    private final DynamicDataSourceManager dsManager;
    private final MigDatasource targetDs;
    private final DbDialect targetDialect;
    private final String defaultSchema;
    private final String queryLabel;
    private final String side;
    private final boolean failFastOnQueryError;
    private final boolean mysqlCaseInsensitive;
    private final String immutableUrlSchema;

    private final ConcurrentHashMap<String, Object> cache = new ConcurrentHashMap<String, Object>(4096);
    private final ConcurrentHashMap<String, CompletableFuture<Object>> inFlight = new ConcurrentHashMap<String, CompletableFuture<Object>>(256);
    private final AtomicBoolean evicting = new AtomicBoolean(false);

    private final Set<String> nonWrappableSqls = Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());
    private final Set<String> nonBatchableSqls = Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());
    private final Set<String> tupleInUnsupportedSqls = Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());
    private final ConcurrentHashMap<String, Boolean> sqlNeedsSchemaCache = new ConcurrentHashMap<String, Boolean>();
    private final ConcurrentHashMap<String, Boolean> sqlHasLimitCache = new ConcurrentHashMap<String, Boolean>();
    private final ConcurrentHashMap<String, SqlParamHint> sqlParamHintCache = new ConcurrentHashMap<String, SqlParamHint>();

    private final ConcurrentHashMap<String, CopyOnWriteArrayList<PreloadedSqlBinding>> preloadedBySql =
            new ConcurrentHashMap<String, CopyOnWriteArrayList<PreloadedSqlBinding>>();
    private final ConcurrentHashMap<String, PreloadedLookupTable> preloadedByDbLookup =
            new ConcurrentHashMap<String, PreloadedLookupTable>();
    private final Set<String> preloadedTableLabels = Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());
    private final Set<String> offHeapPreloadedTableLabels = Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());
    private final CopyOnWriteArrayList<OffHeapLookupStore> offHeapStores = new CopyOnWriteArrayList<OffHeapLookupStore>();

    // GC-friendly two-tier cache: per-thread chunk slot + lock-free 2-hit bloom admission filter for shared hot cache
    private final ThreadLocal<HashMap<String, Object>> chunkSlot = new ThreadLocal<HashMap<String, Object>>();
    private volatile AtomicLongArray seenFilter;
    private final AtomicLong seenFilterInserts = new AtomicLong(0L);
    private final AtomicBoolean seenFilterResetting = new AtomicBoolean(false);

    private volatile String cachedConnDefaultSchema;
    private volatile AtomicBoolean cancelled;
    private volatile Consumer<Statement> registerStmt;
    private volatile Consumer<Statement> unregisterStmt;
    private volatile Semaphore queryPermits;
    private volatile int maxCacheEntries = DEFAULT_MAX_CACHE_ENTRIES;
    private volatile int queryTimeoutSec = DEFAULT_QUERY_TIMEOUT_SEC;
    private volatile long slowQueryThresholdMs = DEFAULT_SLOW_QUERY_THRESHOLD_MS;
    private volatile BiFunction<String, String, ColumnMeta> columnMetaResolver;

    // Diagnostics counters
    private final AtomicLong totalRequests = new AtomicLong(0L);
    private final AtomicLong cacheHits = new AtomicLong(0L);
    private final AtomicLong preloadHits = new AtomicLong(0L);
    private final AtomicLong offHeapPreloadHits = new AtomicLong(0L);
    private final AtomicLong batchSqlCount = new AtomicLong(0L);
    private final AtomicLong batchPrefetchedKeys = new AtomicLong(0L);
    private final AtomicLong pointSqlCount = new AtomicLong(0L);
    private final AtomicLong totalQueryMs = new AtomicLong(0L);
    private final AtomicLong totalDbExecutions = new AtomicLong(0L);
    private final AtomicLong maxQueryMs = new AtomicLong(0L);
    private final AtomicLong slowQueryCount = new AtomicLong(0L);
    private final AtomicLong errorCount = new AtomicLong(0L);
    private volatile String lastErrorSummary;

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
        this.side = this.queryLabel.toLowerCase(Locale.ROOT).contains("source") ? "SOURCE" : "TARGET";
        this.failFastOnQueryError = failFastOnQueryError;
        String dbType = targetDs != null && targetDs.getDbType() != null
                ? targetDs.getDbType().trim().toUpperCase(Locale.ROOT)
                : (targetDialect != null && targetDialect.dbType() != null
                        ? targetDialect.dbType().trim().toUpperCase(Locale.ROOT) : "");
        this.mysqlCaseInsensitive = "MYSQL".equals(dbType) || "MARIADB".equals(dbType);
        this.immutableUrlSchema = parseImmutableUrlSchema(targetDs);
    }

    /**
     * Configures runtime cancellation, active statement hooks, concurrency semaphore, cache limit, timeout, and slow-query threshold.
     * All parameters are optional/nullable; non-positive numeric limits keep safe defaults (or unlimited permits when <= 0).
     */
    public TargetLookupCache configureRuntime(AtomicBoolean cancelled,
                                              Consumer<Statement> registerStmt,
                                              Consumer<Statement> unregisterStmt,
                                              int maxConcurrentQueries,
                                              int maxCacheEntries,
                                              int queryTimeoutSec,
                                              long slowQueryThresholdMs) {
        this.cancelled = cancelled;
        this.registerStmt = registerStmt;
        this.unregisterStmt = unregisterStmt;
        this.queryPermits = maxConcurrentQueries > 0 ? new Semaphore(maxConcurrentQueries) : null;
        if (maxCacheEntries > 0) {
            long maxHeapBytes = Runtime.getRuntime().maxMemory();
            int clamped = clampCacheMaxEntriesForHeap(maxCacheEntries, maxHeapBytes);
            if (clamped < maxCacheEntries) {
                log.warn("[低堆内存保护] 当前 JVM 最大堆仅 {}MB，已将 {} 热点缓存上限从 {} 自动收敛至 {}，防止 Windows/小堆环境 OOM（>=8GB 堆不限流）",
                        maxHeapBytes / (1024L * 1024L), queryLabel, maxCacheEntries, clamped);
            }
            this.maxCacheEntries = clamped;
        }
        if (queryTimeoutSec > 0) {
            this.queryTimeoutSec = queryTimeoutSec;
        }
        if (slowQueryThresholdMs > 0L) {
            this.slowQueryThresholdMs = slowQueryThresholdMs;
        }
        return this;
    }

    /**
     * Heap-proportional guard for L1 in-memory lookup preload threshold:
     * - >= 8GB max heap (e.g. 8C32G dedicated server): zero cap (runs full 500k+ L1);
     * - 3GB..8GB heap: cap at 200,000 rows;
     * - < 3GB heap (e.g. Windows desktop default 1-2GB): cap at 50,000 rows so excess spills smoothly to L2 MapDB.
     */
    static int clampL1PreloadThresholdForHeap(int requested, long maxHeapBytes) {
        if (requested <= 0) {
            return 0;
        }
        if (maxHeapBytes >= HIGH_HEAP_NO_CAP_BYTES) {
            return requested;
        }
        if (maxHeapBytes >= LOW_HEAP_GUARD_BYTES) {
            return Math.min(requested, MID_HEAP_MAX_L1_PRELOAD);
        }
        return Math.min(requested, LOW_HEAP_MAX_L1_PRELOAD);
    }

    /**
     * Heap-proportional guard for in-memory lookup cache max entries:
     * - >= 8GB max heap: zero cap (runs full 1M+ cache);
     * - 3GB..8GB heap: cap at 500,000 entries;
     * - < 3GB heap: cap at 200,000 entries to prevent OOM on Windows PCs accidentally importing 8C32G presets.
     */
    static int clampCacheMaxEntriesForHeap(int requested, long maxHeapBytes) {
        if (requested <= 0) {
            return requested;
        }
        if (maxHeapBytes >= HIGH_HEAP_NO_CAP_BYTES) {
            return requested;
        }
        if (maxHeapBytes >= LOW_HEAP_GUARD_BYTES) {
            return Math.min(requested, MID_HEAP_MAX_CACHE_ENTRIES);
        }
        return Math.min(requested, LOW_HEAP_MAX_CACHE_ENTRIES);
    }

    int getEffectiveMaxCacheEntries() {
        return this.maxCacheEntries;
    }

    /**
     * Registers a ColumnMeta resolver (tableName, colName) -> ColumnMeta for index-safe parameter type coercion.
     */
    public TargetLookupCache setColumnMetaResolver(BiFunction<String, String, ColumnMeta> resolver) {
        this.columnMetaResolver = resolver;
        return this;
    }

    public boolean isFailFastOnQueryError() {
        return failFastOnQueryError;
    }

    public String getDefaultSchema() {
        return defaultSchema;
    }

    public String getSide() {
        return side;
    }

    /**
     * Activates (or resets) the per-thread chunk prefetch slot for the current shard / DryRun thread.
     * Results prefetched while a chunk scope is active reside in this thread-local slot (zero contention,
     * zero Old-Gen leak) and only genuinely repeated keys are promoted into the shared hot cache once warm.
     */
    public void beginChunkPrefetchScope() {
        HashMap<String, Object> existing = chunkSlot.get();
        if (existing == null || existing.size() > 8192) {
            chunkSlot.set(new HashMap<String, Object>(512));
        } else {
            existing.clear();
        }
    }

    /**
     * Clears and removes the per-thread chunk prefetch slot cleanly (must be invoked in finally blocks
     * so pooled shard threads never retain chunk references).
     */
    public void clearChunkPrefetchScope() {
        HashMap<String, Object> existing = chunkSlot.get();
        if (existing != null) {
            existing.clear();
            chunkSlot.remove();
        }
    }

    /**
     * Idempotently closes and deletes all temporary L2 MapDB off-heap preload stores owned by this cache.
     */
    @Override
    public void close() {
        clearChunkPrefetchScope();
        if (!offHeapStores.isEmpty()) {
            List<OffHeapLookupStore> snapshot = new ArrayList<OffHeapLookupStore>(offHeapStores);
            offHeapStores.clear();
            for (int i = 0; i < snapshot.size(); i++) {
                OffHeapLookupStore store = snapshot.get(i);
                if (store != null) {
                    try {
                        store.close();
                    } catch (Throwable e) {
                        log.debug("{} 关闭 L2 堆外预热存储异常已忽略: {}", queryLabel, e.getMessage());
                    }
                }
            }
        }
    }

    /**
     * Returns an immutable diagnostics snapshot for UI display and BatchOrchestrator summary logs.
     */
    public LookupDiagnosticsSnapshot snapshotDiagnostics() {
        LookupDiagnosticsSnapshot snap = new LookupDiagnosticsSnapshot();
        snap.setSide(side);
        long reqs = totalRequests.get();
        long cHits = cacheHits.get();
        long pHits = preloadHits.get();
        long l2Hits = offHeapPreloadHits.get();
        long bSql = batchSqlCount.get();
        long bKeys = batchPrefetchedKeys.get();
        long ptSql = pointSqlCount.get();
        long totMs = totalQueryMs.get();
        long execs = totalDbExecutions.get();
        long maxMs = maxQueryMs.get();
        long slowCnt = slowQueryCount.get();
        long errCnt = errorCount.get();

        double avgMs = execs > 0L ? Math.round((totMs * 10.0d) / execs) / 10.0d : 0.0d;
        List<String> preloadedList = new ArrayList<String>(preloadedTableLabels);
        Collections.sort(preloadedList);
        List<String> offHeapList = new ArrayList<String>(offHeapPreloadedTableLabels);
        Collections.sort(offHeapList);

        snap.setTotalRequests(reqs);
        snap.setCacheHits(cHits);
        snap.setPreloadHits(pHits);
        snap.setOffHeapPreloadHits(l2Hits);
        snap.setBatchSqlCount(bSql);
        snap.setBatchPrefetchedKeys(bKeys);
        snap.setPointSqlCount(ptSql);
        snap.setPreloadedTables(preloadedList);
        snap.setOffHeapPreloadedTables(offHeapList);
        snap.setAvgQueryMs(avgMs);
        snap.setMaxQueryMs(maxMs);
        snap.setTotalQueryMs(totMs);
        snap.setSlowQueryCount(slowCnt);
        snap.setErrorCount(errCnt);

        List<String> warnings = new ArrayList<String>();
        String sideLabel = "SOURCE".equals(side) ? "查老库表" : "查新库表";
        if (avgMs >= slowQueryThresholdMs || slowCnt > 0L) {
            String extraHint = "TARGET".equals(side)
                    ? "建议检查匹配列索引或是否存在写入锁等待"
                    : "建议检查匹配列索引，或改用顶部「多表合并 (JOIN)」执行数据库原生关联";
            warnings.add(sideLabel + "平均耗时 " + formatMs(avgMs) + "ms（慢查询 " + slowCnt
                    + " 次，最长 " + maxMs + "ms），" + extraHint);
        }
        if (errCnt > 0L) {
            String errDetail = lastErrorSummary != null && !lastErrorSummary.isEmpty()
                    ? "（" + lastErrorSummary + "）" : "";
            warnings.add(sideLabel + "发生 " + errCnt + " 次查询异常" + errDetail);
        }
        if (ptSql >= 50L && bSql == 0L && preloadedList.isEmpty()) {
            warnings.add(sideLabel + "共触发 " + ptSql
                    + " 次单点查询（未能自动批量预取），复杂自定义 SQL 建议为条件列建立索引并精简返回字段");
        }
        snap.setWarnings(warnings);
        return snap;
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

        totalRequests.incrementAndGet();

        // 1. Check small/medium-table full preload first (L1 JVM heap or L2 MapDB off-heap, 0 DB queries!)
        PreloadedLookupTable preloaded = findPreloadedDbLookup(t, lc);
        if (preloaded != null && preloaded.hasColumn(rc)) {
            preloadHits.incrementAndGet();
            if (preloaded.isOffHeap()) {
                offHeapPreloadHits.incrementAndGet();
            }
            CaseInsensitiveRowMap row = preloaded.lookupSingle(keyVal);
            return row != null ? row.get(rc) : null;
        }

        // 2. Check per-thread chunk slot (zero lock!) then shared L1 hot cache
        String cacheKey = buildDbLookupCacheKey(t, lc, rc, keyVal);
        HashMap<String, Object> slot = chunkSlot.get();
        if (slot != null) {
            Object slotHit = slot.get(cacheKey);
            if (slotHit != null) {
                cacheHits.incrementAndGet();
                return slotHit == NULL_SENTINEL ? null : slotHit;
            }
        }
        Object cached = cache.get(cacheKey);
        if (cached != null) {
            cacheHits.incrementAndGet();
            return cached == NULL_SENTINEL ? null : cached;
        }

        if (isCancelled()) {
            return null;
        }

        // 3. Single-Flight deduplication for cold keys
        CompletableFuture<Object> myFuture = new CompletableFuture<Object>();
        CompletableFuture<Object> existing = inFlight.putIfAbsent(cacheKey, myFuture);
        if (existing != null) {
            cacheHits.incrementAndGet();
            return awaitInFlight(existing, failFastOnQueryError);
        }

        try {
            Object recheck = cache.get(cacheKey);
            if (recheck != null) {
                cacheHits.incrementAndGet();
                myFuture.complete(recheck);
                return recheck == NULL_SENTINEL ? null : recheck;
            }

            String qualifiedTable = qualifyDbLookupTable(t);
            String baseSql = "SELECT " + targetDialect.sqlQuoter().quoteIdentifier(rc)
                    + " FROM " + qualifiedTable
                    + " WHERE " + targetDialect.sqlQuoter().quoteIdentifier(lc) + " = ?";
            String execSql = (targetDialect != null && targetDialect.sqlQuoter() != null)
                    ? targetDialect.sqlQuoter().wrapLimit(baseSql, 1)
                    : baseSql;

            ColumnMeta keyColMeta = resolveColumnMeta(t, lc);
            Object found = null;
            Semaphore sem = this.queryPermits;
            boolean acquired = false;
            try {
                if (!acquirePermit(sem)) {
                    myFuture.complete(NULL_SENTINEL);
                    return null;
                }
                acquired = (sem != null);
                long startNs = System.nanoTime();
                pointSqlCount.incrementAndGet();
                try (Connection conn = dsManager.getConnection(targetDs);
                     PreparedStatement ps = conn.prepareStatement(execSql)) {
                    registerActiveStatement(ps);
                    try {
                        bindParam(ps, 1, keyVal, keyColMeta);
                        try { ps.setMaxRows(1); } catch (Throwable ignored) {}
                        try { ps.setFetchSize(1); } catch (Throwable ignored) {}
                        try { ps.setQueryTimeout(queryTimeoutSec); } catch (Throwable ignored) {}
                        try (ResultSet rs = ps.executeQuery()) {
                            if (rs.next()) {
                                ResultSetMetaData rsmd = rs.getMetaData();
                                int colType = (rsmd != null && rsmd.getColumnCount() >= 1) ? rsmd.getColumnType(1) : Types.OTHER;
                                found = readCellSafely(rs, 1, colType, queryLabel);
                            }
                        }
                    } finally {
                        unregisterActiveStatement(ps);
                    }
                } finally {
                    recordDbTiming((System.nanoTime() - startNs) / 1_000_000L);
                }
            } catch (Exception e) {
                if (isCancelled()) {
                    myFuture.complete(NULL_SENTINEL);
                    return null;
                }
                String detail = formatSqlErrorMessage(e);
                errorCount.incrementAndGet();
                lastErrorSummary = detail;
                log.warn("dbLookup 查询失败 [sql={}, key={}]: {}", execSql, keyVal, detail);
                if (failFastOnQueryError) {
                    IllegalStateException ise = new IllegalStateException("dbLookup 查询失败: " + detail, e);
                    myFuture.completeExceptionally(ise);
                    throw ise;
                }
                myFuture.complete(NULL_SENTINEL);
                return null;
            } finally {
                if (acquired) {
                    sem.release();
                }
            }

            Object toStore = found != null ? found : NULL_SENTINEL;
            putPrefetched(cacheKey, toStore);
            myFuture.complete(toStore);
            return found;
        } finally {
            inFlight.remove(cacheKey, myFuture);
            if (!myFuture.isDone()) {
                myFuture.complete(NULL_SENTINEL);
            }
        }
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

        totalRequests.incrementAndGet();

        // 1. Check preloaded small/medium-table index first (L1 JVM heap or L2 MapDB off-heap, 0 DB queries!)
        CopyOnWriteArrayList<PreloadedSqlBinding> preloadedList = preloadedBySql.get(trimmedSql);
        if (preloadedList != null) {
            for (int i = 0; i < preloadedList.size(); i++) {
                PreloadedSqlBinding binding = preloadedList.get(i);
                if (binding.matchesConstParams(params)) {
                    preloadHits.incrementAndGet();
                    if (binding.table.isOffHeap()) {
                        offHeapPreloadHits.incrementAndGet();
                    }
                    int[] idxs = binding.matchParamIndices;
                    Object[] keys = new Object[idxs.length];
                    for (int k = 0; k < idxs.length; k++) {
                        Object kv = (params != null && idxs[k] < params.length) ? params[idxs[k]] : null;
                        if (kv == null) {
                            return null;
                        }
                        keys[k] = kv;
                    }
                    CaseInsensitiveRowMap found = binding.table.lookupComposite(keys);
                    return binding.projectRow(found);
                }
            }
        }

        // 2. Check cached deterministic SQL error
        String sqlErrCacheKey = SQL_ERROR_CACHE_PREFIX + trimmedSql;
        Object cachedSqlErr = cache.get(sqlErrCacheKey);
        if (cachedSqlErr instanceof CachedQueryError) {
            cacheHits.incrementAndGet();
            if (effectiveFailFast) {
                throw new IllegalStateException(queryLabel + " 查询失败: " + ((CachedQueryError) cachedSqlErr).message);
            }
            return null;
        }

        // 3. Check per-thread chunk slot (zero lock!) then shared L1 hot cache
        String cacheKey = buildSqlCacheKey(trimmedSql, params);
        HashMap<String, Object> slot = chunkSlot.get();
        if (slot != null) {
            Object slotHit = slot.get(cacheKey);
            if (slotHit != null) {
                cacheHits.incrementAndGet();
                return slotHit == NULL_SENTINEL ? null : (Map<String, Object>) slotHit;
            }
        }
        Object cached = cache.get(cacheKey);
        if (cached != null) {
            cacheHits.incrementAndGet();
            return cached == NULL_SENTINEL ? null : (Map<String, Object>) cached;
        }

        if (isCancelled()) {
            return null;
        }

        // 4. Single-Flight deduplication for concurrent cold misses
        CompletableFuture<Object> myFuture = new CompletableFuture<Object>();
        CompletableFuture<Object> existing = inFlight.putIfAbsent(cacheKey, myFuture);
        if (existing != null) {
            cacheHits.incrementAndGet();
            Object res = awaitInFlight(existing, effectiveFailFast);
            return res == null || res == NULL_SENTINEL ? null : (Map<String, Object>) res;
        }

        try {
            Object recheck = cache.get(cacheKey);
            if (recheck != null) {
                cacheHits.incrementAndGet();
                myFuture.complete(recheck);
                return recheck == NULL_SENTINEL ? null : (Map<String, Object>) recheck;
            }

            Semaphore sem = this.queryPermits;
            boolean acquired = false;
            Map<String, Object> foundRow = null;
            try {
                if (!acquirePermit(sem)) {
                    myFuture.complete(NULL_SENTINEL);
                    return null;
                }
                acquired = (sem != null);
                long startNs = System.nanoTime();
                pointSqlCount.incrementAndGet();
                try {
                    foundRow = executePointQueryRow(trimmedSql, params);
                } finally {
                    recordDbTiming((System.nanoTime() - startNs) / 1_000_000L);
                }
            } catch (IllegalArgumentException iae) {
                myFuture.completeExceptionally(iae);
                throw iae;
            } catch (BizException be) {
                myFuture.completeExceptionally(be);
                throw be;
            } catch (Exception e) {
                if (isCancelled()) {
                    myFuture.complete(NULL_SENTINEL);
                    return null;
                }
                String detail = formatSqlErrorMessage(e);
                errorCount.incrementAndGet();
                lastErrorSummary = detail;
                log.warn("{} 查询失败 [sql={}]: {}", queryLabel, trimmedSql, detail);
                if (isDeterministicQueryError(e)) {
                    putBounded(sqlErrCacheKey, new CachedQueryError(detail));
                }
                if (effectiveFailFast) {
                    IllegalStateException ise = new IllegalStateException(queryLabel + " 查询失败: " + detail, e);
                    myFuture.completeExceptionally(ise);
                    throw ise;
                }
                myFuture.complete(NULL_SENTINEL);
                return null;
            } finally {
                if (acquired) {
                    sem.release();
                }
            }

            Object toStore = foundRow != null ? foundRow : NULL_SENTINEL;
            putPrefetched(cacheKey, toStore);
            myFuture.complete(toStore);
            return foundRow;
        } finally {
            inFlight.remove(cacheKey, myFuture);
            if (!myFuture.isDone()) {
                myFuture.complete(NULL_SENTINEL);
            }
        }
    }

    private Map<String, Object> executePointQueryRow(String trimmedSql, Object[] params) throws Exception {
        boolean needSchemaSwitch = needsSessionSchemaCached(trimmedSql);
        boolean canWrap = targetDialect != null && targetDialect.sqlQuoter() != null
                && !nonWrappableSqls.contains(trimmedSql)
                && !hasTopLevelLimitOrCteCached(trimmedSql);
        String wrappedSql = canWrap ? targetDialect.sqlQuoter().wrapLimit(trimmedSql, 1) : trimmedSql;
        ColumnMeta[] paramColMetas = resolvePointQueryParamMetas(trimmedSql, params);

        try (Connection conn = dsManager.getConnection(targetDs)) {
            String dbType = targetDs != null ? targetDs.getDbType() : null;
            String origSchemaToRestore = null;
            try {
                if (needSchemaSwitch) {
                    origSchemaToRestore = switchSessionSchemaIfNeeded(conn, dbType);
                }
                try {
                    return runPreparedSingleRow(conn, wrappedSql, params, paramColMetas);
                } catch (SQLException firstEx) {
                    // Drift self-healing: if fast path skipped switching and pooled conn drifted onto another schema,
                    // switch now, invalidate cached schema, and retry once on the same connection.
                    if (needSchemaSwitch && origSchemaToRestore == null && !isCancelled() && isMissingTableError(firstEx)) {
                        String driftedOrig = healDriftedConnectionSchema(conn, dbType);
                        if (driftedOrig != null) {
                            origSchemaToRestore = SCHEMA_NONE_SENTINEL.equals(driftedOrig) ? null : driftedOrig;
                            try {
                                return runPreparedSingleRow(conn, wrappedSql, params, paramColMetas);
                            } catch (SQLException retryEx) {
                                if (canWrap && !isCancelled() && !isMissingTableOrColumnError(retryEx)
                                        && isPermanentSyntaxOrFeatureError(retryEx)) {
                                    nonWrappableSqls.add(trimmedSql);
                                    return runPreparedSingleRow(conn, trimmedSql, params, paramColMetas);
                                }
                                throw retryEx;
                            }
                        }
                    }
                    if (canWrap && !isCancelled() && !isMissingTableOrColumnError(firstEx)
                            && isPermanentSyntaxOrFeatureError(firstEx)) {
                        nonWrappableSqls.add(trimmedSql);
                        log.debug("{} Top-1 wrapLimit fallback to original SQL [reason={}]: {}",
                                queryLabel, formatSqlErrorMessage(firstEx), trimmedSql);
                        return runPreparedSingleRow(conn, trimmedSql, params, paramColMetas);
                    }
                    throw firstEx;
                }
            } finally {
                if (origSchemaToRestore != null) {
                    try {
                        SourceSqlBuilder.applySessionSchema(conn, dbType, origSchemaToRestore);
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
    }

    private Map<String, Object> runPreparedSingleRow(Connection conn,
                                                     String sqlToRun,
                                                     Object[] params,
                                                     ColumnMeta[] paramColMetas) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sqlToRun)) {
            registerActiveStatement(ps);
            try {
                try { ps.setQueryTimeout(queryTimeoutSec); } catch (Throwable ignored) {}
                try { ps.setMaxRows(1); } catch (Throwable ignored) {}
                try { ps.setFetchSize(1); } catch (Throwable ignored) {}
                if (params != null) {
                    for (int i = 0; i < params.length; i++) {
                        ColumnMeta cm = (paramColMetas != null && i < paramColMetas.length) ? paramColMetas[i] : null;
                        bindParam(ps, i + 1, params[i], cm);
                    }
                }
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        return readRowAsCaseInsensitiveMap(rs, 1, rs.getMetaData().getColumnCount(), queryLabel);
                    }
                }
            } finally {
                unregisterActiveStatement(ps);
            }
        }
        return null;
    }

    /**
     * Chunked IN (...) batch prefetch for dbLookup(table, lookupCol, keyVal, returnCol).
     * Filters out null & already-cached keys, fetches in safe chunks (<= 500), populates cache including negative hits.
     *
     * @return number of uncached keys prefetched from DB
     */
    public int prefetchDbLookupBatch(String table,
                                     String lookupCol,
                                     String returnCol,
                                     Collection<Object> rawKeys,
                                     int batchSize) {
        if (table == null || lookupCol == null || returnCol == null || rawKeys == null || rawKeys.isEmpty()) {
            return 0;
        }
        if (isCancelled()) {
            return 0;
        }
        String t = table.trim();
        String lc = lookupCol.trim();
        String rc = returnCol.trim();
        if (!SAFE_IDENT.matcher(t).matches() || !SAFE_IDENT.matcher(lc).matches() || !SAFE_IDENT.matcher(rc).matches()) {
            return 0;
        }
        PreloadedLookupTable preloaded = findPreloadedDbLookup(t, lc);
        if (preloaded != null && preloaded.hasColumn(rc)) {
            return 0;
        }
        String batchGuardKey = "DBLOOKUP|" + t + "|" + lc + "|" + rc;
        if (nonBatchableSqls.contains(batchGuardKey)) {
            return 0;
        }

        // Deduplicate & filter already-cached keys while preserving rawKey -> exact cacheKey mapping
        HashMap<String, Object> slot = chunkSlot.get();
        Map<String, PendingKey> uniquePending = new LinkedHashMap<String, PendingKey>();
        for (Object keyVal : rawKeys) {
            if (keyVal == null) {
                continue;
            }
            String cacheKey = buildDbLookupCacheKey(t, lc, rc, keyVal);
            if (uniquePending.containsKey(cacheKey)
                    || (slot != null && slot.containsKey(cacheKey))
                    || cache.containsKey(cacheKey)) {
                continue;
            }
            uniquePending.put(cacheKey, new PendingKey(keyVal, cacheKey));
        }
        if (uniquePending.isEmpty()) {
            return 0;
        }

        int effectiveBatchSize = clampBatchSize(batchSize);
        List<PendingKey> allPending = new ArrayList<PendingKey>(uniquePending.values());
        String qualifiedTable = qualifyDbLookupTable(t);
        String qLc = targetDialect.sqlQuoter().quoteIdentifier(lc);
        String qRc = targetDialect.sqlQuoter().quoteIdentifier(rc);
        ColumnMeta keyColMeta = resolveColumnMeta(t, lc);

        int totalPrefetched = 0;
        for (int offset = 0; offset < allPending.size(); offset += effectiveBatchSize) {
            if (isCancelled() || nonBatchableSqls.contains(batchGuardKey)) {
                break;
            }
            int end = Math.min(allPending.size(), offset + effectiveBatchSize);
            List<PendingKey> sub = allPending.subList(offset, end);
            totalPrefetched += executeDbLookupBatchChunk(batchGuardKey, qualifiedTable, qLc, qRc, keyColMeta, sub);
        }
        return totalPrefetched;
    }

    private int executeDbLookupBatchChunk(String batchGuardKey,
                                          String qualifiedTable,
                                          String quotedLookupCol,
                                          String quotedReturnCol,
                                          ColumnMeta keyColMeta,
                                          List<PendingKey> chunk) {
        if (chunk.isEmpty() || isCancelled()) {
            return 0;
        }
        StringBuilder sql = new StringBuilder(96 + chunk.size() * 2);
        sql.append("SELECT ").append(quotedLookupCol).append(", ").append(quotedReturnCol)
                .append(" FROM ").append(qualifiedTable)
                .append(" WHERE ").append(quotedLookupCol).append(" IN (");
        for (int i = 0; i < chunk.size(); i++) {
            if (i > 0) sql.append(',');
            sql.append('?');
        }
        sql.append(')');

        KeyMatchIndex matchIndex = new KeyMatchIndex(chunk, mysqlCaseInsensitive);
        Semaphore sem = this.queryPermits;
        boolean acquired = false;
        try {
            if (!acquirePermit(sem)) {
                return 0;
            }
            acquired = (sem != null);
            long startNs = System.nanoTime();
            try (Connection conn = dsManager.getConnection(targetDs);
                 PreparedStatement ps = conn.prepareStatement(sql.toString())) {
                registerActiveStatement(ps);
                try {
                    try { ps.setQueryTimeout(queryTimeoutSec); } catch (Throwable ignored) {}
                    try { ps.setFetchSize(Math.min(1000, Math.max(50, chunk.size()))); } catch (Throwable ignored) {}
                    for (int i = 0; i < chunk.size(); i++) {
                        bindParam(ps, i + 1, chunk.get(i).rawKey, keyColMeta);
                    }
                    try (ResultSet rs = ps.executeQuery()) {
                        ResultSetMetaData rsmd = rs.getMetaData();
                        int keyType = (rsmd != null && rsmd.getColumnCount() >= 1) ? rsmd.getColumnType(1) : Types.OTHER;
                        int valType = (rsmd != null && rsmd.getColumnCount() >= 2) ? rsmd.getColumnType(2) : Types.OTHER;
                        while (rs.next()) {
                            if (isCancelled()) {
                                return 0;
                            }
                            Object dbKey = readCellSafely(rs, 1, keyType, queryLabel);
                            if (dbKey == null) {
                                continue;
                            }
                            List<PendingKey> matchedList = matchIndex.match(dbKey);
                            if (matchedList != null && !matchedList.isEmpty()) {
                                Object val = readCellSafely(rs, 2, valType, queryLabel);
                                Object toStore = val != null ? val : NULL_SENTINEL;
                                for (int m = 0; m < matchedList.size(); m++) {
                                    PendingKey pk = matchedList.get(m);
                                    if (!pk.matched) {
                                        pk.matched = true;
                                        putPrefetched(pk.cacheKey, toStore);
                                    }
                                }
                            }
                        }
                    }
                } finally {
                    unregisterActiveStatement(ps);
                }
            } finally {
                recordDbTiming((System.nanoTime() - startNs) / 1_000_000L);
            }
            batchSqlCount.incrementAndGet();
            batchPrefetchedKeys.addAndGet(chunk.size());
            // Negative cache all unmatched keys in this chunk
            for (int i = 0; i < chunk.size(); i++) {
                PendingKey pk = chunk.get(i);
                if (!pk.matched) {
                    putPrefetched(pk.cacheKey, NULL_SENTINEL);
                }
            }
            return chunk.size();
        } catch (Exception e) {
            if (!isCancelled()) {
                if (isPermanentSyntaxOrFeatureError(e) || isMissingTableOrColumnError(e)) {
                    nonBatchableSqls.add(batchGuardKey);
                }
                log.debug("dbLookup batch IN prefetch fallback to point query [table={}]: {}",
                        qualifiedTable, formatSqlErrorMessage(e));
            }
            return 0;
        } finally {
            if (acquired) {
                sem.release();
            }
        }
    }

    /**
     * Negative-caches a pure-equality lookup call whose match key(s) contain null inside the active
     * thread-local chunk slot so queryRow() short-circuits to null with zero wasted "WHERE col = NULL" DB round-trips.
     */
    void cacheNullQueryKeyMiss(BatchQuerySpec spec, Object[] partialMatchTuple) {
        if (spec == null || partialMatchTuple == null) {
            return;
        }
        HashMap<String, Object> slot = chunkSlot.get();
        if (slot == null) {
            return;
        }
        String trimmedSql = spec.getOriginalSql();
        if (trimmedSql.isEmpty()) {
            return;
        }
        Object[] template = spec.getTemplateParams();
        int[] matchIdxs = spec.getMatchParamIndices();
        if (matchIdxs.length == 0 || matchIdxs.length != partialMatchTuple.length) {
            return;
        }
        Object[] scratch = template.clone();
        boolean hasNull = false;
        for (int k = 0; k < matchIdxs.length; k++) {
            int idx = matchIdxs[k];
            if (idx < 0 || idx >= scratch.length) {
                return;
            }
            if (partialMatchTuple[k] == null) {
                hasNull = true;
            }
            scratch[idx] = partialMatchTuple[k];
        }
        if (!hasNull) {
            return;
        }
        String cacheKey = buildSqlCacheKey(trimmedSql, scratch);
        slot.put(cacheKey, NULL_SENTINEL);
    }

    /**
     * Chunked IN (...) batch prefetch for simple single-key targetRow/targetSql/sourceRow/sourceSql queries.
     * Supports optional constant equality predicates and optional ORDER BY (using ROW_NUMBER() window Top-1 pushdown).
     * Automatically falls back cleanly (marking SQL non-batchable) if an exotic dialect rejects the batch SQL.
     *
     * @return number of uncached keys prefetched from DB
     */
    public int prefetchSimpleQueryBatch(BatchQuerySpec spec, Collection<Object> rawKeys, int batchSize) {
        if (spec == null || rawKeys == null || rawKeys.isEmpty() || isCancelled()) {
            return 0;
        }
        String trimmedSql = spec.getOriginalSql();
        if (trimmedSql.isEmpty() || nonBatchableSqls.contains(trimmedSql)) {
            return 0;
        }
        if (cache.get(SQL_ERROR_CACHE_PREFIX + trimmedSql) instanceof CachedQueryError) {
            return 0;
        }
        // Skip if already satisfied by small-table preload
        CopyOnWriteArrayList<PreloadedSqlBinding> preloadedList = preloadedBySql.get(trimmedSql);
        if (preloadedList != null) {
            for (int i = 0; i < preloadedList.size(); i++) {
                if (preloadedList.get(i).matchesConstParams(spec.getTemplateParams())) {
                    return 0;
                }
            }
        }

        // Deduplicate & filter already-cached keys while computing byte-identical SQL cache keys
        Object[] template = spec.getTemplateParams();
        int matchIdx = spec.getMatchParamIndex();
        if (matchIdx < 0 || matchIdx >= template.length) {
            return 0;
        }

        HashMap<String, Object> slot = chunkSlot.get();
        Map<String, PendingKey> uniquePending = new LinkedHashMap<String, PendingKey>();
        Object[] scratchParams = template.clone();
        for (Object keyVal : rawKeys) {
            if (keyVal == null) {
                continue;
            }
            scratchParams[matchIdx] = keyVal;
            String cacheKey = buildSqlCacheKey(trimmedSql, scratchParams);
            if (uniquePending.containsKey(cacheKey)
                    || (slot != null && slot.containsKey(cacheKey))
                    || cache.containsKey(cacheKey)) {
                continue;
            }
            uniquePending.put(cacheKey, new PendingKey(keyVal, cacheKey));
        }
        if (uniquePending.isEmpty()) {
            return 0;
        }

        int effectiveBatchSize = clampBatchSize(batchSize);
        List<PendingKey> allPending = new ArrayList<PendingKey>(uniquePending.values());
        String tableForMeta = spec.getTableForMeta();
        ColumnMeta matchColMeta = resolveColumnMeta(tableForMeta, spec.getMatchCol());
        List<ConstCondition> constConds = spec.getConstConditions();
        ColumnMeta[] constMetas = new ColumnMeta[constConds.size()];
        for (int i = 0; i < constConds.size(); i++) {
            constMetas[i] = resolveColumnMeta(tableForMeta, constConds.get(i).getColumn());
        }

        int totalPrefetched = 0;
        for (int offset = 0; offset < allPending.size(); offset += effectiveBatchSize) {
            if (isCancelled() || nonBatchableSqls.contains(trimmedSql)) {
                break;
            }
            int end = Math.min(allPending.size(), offset + effectiveBatchSize);
            List<PendingKey> sub = allPending.subList(offset, end);
            totalPrefetched += executeSimpleQueryBatchChunk(spec, matchColMeta, constMetas, sub);
        }
        return totalPrefetched;
    }

    private int executeSimpleQueryBatchChunk(BatchQuerySpec spec,
                                             ColumnMeta matchColMeta,
                                             ColumnMeta[] constMetas,
                                             List<PendingKey> chunk) {
        if (chunk.isEmpty() || isCancelled()) {
            return 0;
        }
        String trimmedSql = spec.getOriginalSql();
        boolean hasOrderBy = spec.getOrderByCol() != null && !spec.getOrderByCol().trim().isEmpty();
        String batchSql = buildSimpleBatchSql(spec, chunk.size(), hasOrderBy);
        boolean needSchemaSwitch = needsSessionSchemaCached(trimmedSql);
        KeyMatchIndex matchIndex = new KeyMatchIndex(chunk, mysqlCaseInsensitive);

        Semaphore sem = this.queryPermits;
        boolean acquired = false;
        try {
            if (!acquirePermit(sem)) {
                return 0;
            }
            acquired = (sem != null);
            long startNs = System.nanoTime();
            boolean cancelledMidQuery = false;
            try (Connection conn = dsManager.getConnection(targetDs)) {
                String dbType = targetDs != null ? targetDs.getDbType() : null;
                String origSchemaToRestore = null;
                try {
                    if (needSchemaSwitch) {
                        origSchemaToRestore = switchSessionSchemaIfNeeded(conn, dbType);
                    }
                    try {
                        cancelledMidQuery = runSimpleBatchStatement(
                                conn, batchSql, spec, matchColMeta, constMetas, chunk, hasOrderBy, matchIndex);
                    } catch (SQLException firstEx) {
                        if (needSchemaSwitch && origSchemaToRestore == null && !isCancelled() && isMissingTableError(firstEx)) {
                            String driftedOrig = healDriftedConnectionSchema(conn, dbType);
                            if (driftedOrig != null) {
                                origSchemaToRestore = SCHEMA_NONE_SENTINEL.equals(driftedOrig) ? null : driftedOrig;
                                cancelledMidQuery = runSimpleBatchStatement(
                                        conn, batchSql, spec, matchColMeta, constMetas, chunk, hasOrderBy, matchIndex);
                            } else {
                                throw firstEx;
                            }
                        } else {
                            throw firstEx;
                        }
                    }
                } finally {
                    if (origSchemaToRestore != null) {
                        try {
                            SourceSqlBuilder.applySessionSchema(conn, dbType, origSchemaToRestore);
                        } catch (Throwable ignored) {
                        }
                    }
                }
            } finally {
                recordDbTiming((System.nanoTime() - startNs) / 1_000_000L);
            }

            if (cancelledMidQuery || isCancelled()) {
                return 0;
            }
            batchSqlCount.incrementAndGet();
            batchPrefetchedKeys.addAndGet(chunk.size());
            // Negative-cache all keys in this chunk that had no DB match
            for (int i = 0; i < chunk.size(); i++) {
                PendingKey pk = chunk.get(i);
                if (!pk.matched) {
                    putPrefetched(pk.cacheKey, NULL_SENTINEL);
                }
            }
            return chunk.size();
        } catch (Exception e) {
            if (!isCancelled()) {
                String detail = formatSqlErrorMessage(e);
                if (isMissingTableError(e)) {
                    nonBatchableSqls.add(trimmedSql);
                    errorCount.incrementAndGet();
                    lastErrorSummary = detail;
                    putBounded(SQL_ERROR_CACHE_PREFIX + trimmedSql, new CachedQueryError(detail));
                } else if (isPermanentSyntaxOrFeatureError(e)) {
                    nonBatchableSqls.add(trimmedSql);
                }
                log.debug("{} 批量 IN 预取自动回退至单点查询 [table={}, reason={}]: {}",
                        queryLabel, spec.getRawFromTableSql(), detail, trimmedSql);
            }
            return 0;
        } finally {
            if (acquired) {
                sem.release();
            }
        }
    }

    private boolean runSimpleBatchStatement(Connection conn,
                                            String batchSql,
                                            BatchQuerySpec spec,
                                            ColumnMeta matchColMeta,
                                            ColumnMeta[] constMetas,
                                            List<PendingKey> chunk,
                                            boolean hasOrderBy,
                                            KeyMatchIndex matchIndex) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(batchSql)) {
            registerActiveStatement(ps);
            try {
                try { ps.setQueryTimeout(queryTimeoutSec); } catch (Throwable ignored) {}
                try { ps.setFetchSize(Math.min(1000, Math.max(50, chunk.size()))); } catch (Throwable ignored) {}
                int pIdx = 1;
                for (int i = 0; i < chunk.size(); i++) {
                    bindParam(ps, pIdx++, chunk.get(i).rawKey, matchColMeta);
                }
                List<ConstCondition> constConds = spec.getConstConditions();
                for (int i = 0; i < constConds.size(); i++) {
                    bindParam(ps, pIdx++, constConds.get(i).getValue(), constMetas[i]);
                }
                try (ResultSet rs = ps.executeQuery()) {
                    ResultSetMetaData rsmd = rs.getMetaData();
                    int colCount = rsmd.getColumnCount();
                    int projEnd = hasOrderBy ? colCount - 1 : colCount;
                    while (rs.next()) {
                        if (isCancelled()) {
                            return true;
                        }
                        Object dbKey = readCellSafely(rs, 1, rsmd.getColumnType(1), queryLabel);
                        if (dbKey == null) {
                            continue;
                        }
                        List<PendingKey> matchedList = matchIndex.match(dbKey);
                        if (matchedList != null && !matchedList.isEmpty()) {
                            boolean anyUnmatched = false;
                            for (int m = 0; m < matchedList.size(); m++) {
                                if (!matchedList.get(m).matched) {
                                    anyUnmatched = true;
                                    break;
                                }
                            }
                            if (!anyUnmatched) {
                                continue;
                            }
                            CaseInsensitiveRowMap rowMap = readRowAsCaseInsensitiveMap(rs, 2, projEnd, queryLabel);
                            for (int m = 0; m < matchedList.size(); m++) {
                                PendingKey pk = matchedList.get(m);
                                if (!pk.matched) {
                                    pk.matched = true;
                                    putPrefetched(pk.cacheKey, rowMap);
                                }
                            }
                        }
                    }
                }
            } finally {
                unregisterActiveStatement(ps);
            }
        }
        return false;
    }

    private static String buildSimpleBatchSql(BatchQuerySpec spec, int keyCount, boolean hasOrderBy) {
        StringBuilder proj = new StringBuilder();
        List<String> rawSelect = spec.getRawSelectColsSql();
        if (rawSelect.size() == 1 && "*".equals(rawSelect.get(0))) {
            proj.append("mig_t.*");
        } else {
            for (int i = 0; i < rawSelect.size(); i++) {
                if (i > 0) proj.append(", ");
                proj.append("mig_t.").append(rawSelect.get(i));
            }
        }

        StringBuilder where = new StringBuilder(64 + keyCount * 2);
        where.append("mig_t.").append(spec.getRawMatchColSql()).append(" IN (");
        for (int i = 0; i < keyCount; i++) {
            if (i > 0) where.append(',');
            where.append('?');
        }
        where.append(')');
        for (ConstCondition cc : spec.getConstConditions()) {
            where.append(" AND mig_t.").append(cc.getRawColumnSql()).append(" = ?");
        }

        if (!hasOrderBy) {
            return "SELECT mig_t." + spec.getRawMatchColSql() + " AS " + KEY_COL_ALIAS + ", " + proj
                    + " FROM " + spec.getRawFromTableSql() + " mig_t WHERE " + where;
        }
        return "SELECT * FROM (SELECT mig_t." + spec.getRawMatchColSql() + " AS " + KEY_COL_ALIAS + ", " + proj
                + ", ROW_NUMBER() OVER (PARTITION BY mig_t." + spec.getRawMatchColSql()
                + " ORDER BY mig_t." + spec.getRawOrderByColSql() + " " + spec.getOrderDir() + ") AS " + RN_COL_ALIAS
                + " FROM " + spec.getRawFromTableSql() + " mig_t WHERE " + where
                + ") mig_w WHERE mig_w." + RN_COL_ALIAS + " = 1";
    }

    /**
     * Chunked composite tuple IN ((?, ?), ...) batch prefetch for multi-column (2..4 key cols)
     * targetRow/targetSql/sourceRow/sourceSql queries.
     * Transparently falls back to ((col0 = ? AND col1 = ?) OR ...) sub-chunks if an older dialect
     * rejects row-value tuple IN syntax, before ever marking a query non-batchable.
     *
     * @return number of uncached key tuples prefetched from DB
     */
    public int prefetchCompositeQueryBatch(BatchQuerySpec spec,
                                           List<Object[]> rawKeyTuples,
                                           int compositeBatchSize) {
        if (spec == null || rawKeyTuples == null || rawKeyTuples.isEmpty() || isCancelled()) {
            return 0;
        }
        List<String> matchCols = spec.getMatchCols();
        int keyCount = matchCols.size();
        if (keyCount == 1) {
            List<Object> singleKeys = new ArrayList<Object>(rawKeyTuples.size());
            for (int i = 0; i < rawKeyTuples.size(); i++) {
                Object[] t = rawKeyTuples.get(i);
                if (t != null && t.length >= 1 && t[0] != null) {
                    singleKeys.add(t[0]);
                }
            }
            return prefetchSimpleQueryBatch(spec, singleKeys, compositeBatchSize > 0 ? compositeBatchSize : DEFAULT_BATCH_SIZE);
        }
        if (keyCount < 2 || keyCount > 4) {
            return 0;
        }
        String trimmedSql = spec.getOriginalSql();
        if (trimmedSql.isEmpty() || nonBatchableSqls.contains(trimmedSql)) {
            return 0;
        }
        if (cache.get(SQL_ERROR_CACHE_PREFIX + trimmedSql) instanceof CachedQueryError) {
            return 0;
        }
        // Skip if already satisfied by small/medium-table preload
        CopyOnWriteArrayList<PreloadedSqlBinding> preloadedList = preloadedBySql.get(trimmedSql);
        if (preloadedList != null) {
            for (int i = 0; i < preloadedList.size(); i++) {
                if (preloadedList.get(i).matchesConstParams(spec.getTemplateParams())) {
                    return 0;
                }
            }
        }

        Object[] template = spec.getTemplateParams();
        int[] matchIdxs = spec.getMatchParamIndices();
        if (matchIdxs.length != keyCount) {
            return 0;
        }
        for (int k = 0; k < keyCount; k++) {
            if (matchIdxs[k] < 0 || matchIdxs[k] >= template.length) {
                return 0;
            }
        }

        // Deduplicate & filter already-cached tuples while computing byte-identical SQL cache keys
        HashMap<String, Object> slot = chunkSlot.get();
        Map<String, PendingTuple> uniquePending = new LinkedHashMap<String, PendingTuple>();
        Object[] scratchParams = template.clone();
        for (int i = 0; i < rawKeyTuples.size(); i++) {
            Object[] tuple = rawKeyTuples.get(i);
            if (tuple == null || tuple.length != keyCount) {
                continue;
            }
            boolean anyNull = false;
            for (int k = 0; k < keyCount; k++) {
                if (tuple[k] == null) {
                    anyNull = true;
                    break;
                }
                scratchParams[matchIdxs[k]] = tuple[k];
            }
            if (anyNull) {
                continue;
            }
            String cacheKey = buildSqlCacheKey(trimmedSql, scratchParams);
            if (uniquePending.containsKey(cacheKey)
                    || (slot != null && slot.containsKey(cacheKey))
                    || cache.containsKey(cacheKey)) {
                continue;
            }
            uniquePending.put(cacheKey, new PendingTuple(tuple.clone(), cacheKey));
        }
        if (uniquePending.isEmpty()) {
            return 0;
        }

        int safeCap = Math.max(10, 900 / keyCount);
        int cfgBatch = compositeBatchSize > 0 ? compositeBatchSize : DEFAULT_COMPOSITE_BATCH_SIZE;
        int effectiveBatchSize = Math.min(cfgBatch, safeCap);

        List<PendingTuple> allPending = new ArrayList<PendingTuple>(uniquePending.values());
        String tableForMeta = spec.getTableForMeta();
        ColumnMeta[] matchColMetas = new ColumnMeta[keyCount];
        for (int k = 0; k < keyCount; k++) {
            matchColMetas[k] = resolveColumnMeta(tableForMeta, matchCols.get(k));
        }
        List<ConstCondition> constConds = spec.getConstConditions();
        ColumnMeta[] constMetas = new ColumnMeta[constConds.size()];
        for (int i = 0; i < constConds.size(); i++) {
            constMetas[i] = resolveColumnMeta(tableForMeta, constConds.get(i).getColumn());
        }

        int totalPrefetched = 0;
        for (int offset = 0; offset < allPending.size(); offset += effectiveBatchSize) {
            if (isCancelled() || nonBatchableSqls.contains(trimmedSql)) {
                break;
            }
            int end = Math.min(allPending.size(), offset + effectiveBatchSize);
            List<PendingTuple> sub = allPending.subList(offset, end);
            totalPrefetched += executeCompositeQueryBatchChunk(spec, matchColMetas, constMetas, sub);
        }
        return totalPrefetched;
    }

    private int executeCompositeQueryBatchChunk(BatchQuerySpec spec,
                                                ColumnMeta[] matchColMetas,
                                                ColumnMeta[] constMetas,
                                                List<PendingTuple> chunk) {
        if (chunk.isEmpty() || isCancelled()) {
            return 0;
        }
        String trimmedSql = spec.getOriginalSql();
        if (tupleInUnsupportedSqls.contains(trimmedSql)) {
            return executeCompositeOrFallbackChunks(spec, matchColMetas, constMetas, chunk);
        }

        boolean hasOrderBy = spec.getOrderByCol() != null && !spec.getOrderByCol().trim().isEmpty();
        String batchSql = buildCompositeBatchSql(spec, chunk.size(), hasOrderBy, false);
        try {
            return runCompositeBatchChunkWithSql(spec, batchSql, matchColMetas, constMetas, chunk, hasOrderBy);
        } catch (Exception e) {
            if (isCancelled()) {
                return 0;
            }
            String detail = formatSqlErrorMessage(e);
            if (isMissingTableError(e)) {
                nonBatchableSqls.add(trimmedSql);
                errorCount.incrementAndGet();
                lastErrorSummary = detail;
                putBounded(SQL_ERROR_CACHE_PREFIX + trimmedSql, new CachedQueryError(detail));
                return 0;
            }
            if (!isMissingTableOrColumnError(e) && isPermanentSyntaxOrFeatureError(e)) {
                tupleInUnsupportedSqls.add(trimmedSql);
                log.debug("{} 组合键元组 IN 语法不兼容，自动切换 OR 分块回退 [table={}, reason={}]: {}",
                        queryLabel, spec.getRawFromTableSql(), detail, trimmedSql);
                // Reset matched flags before retrying via OR-disjunction fallback
                for (int i = 0; i < chunk.size(); i++) {
                    chunk.get(i).matched = false;
                }
                return executeCompositeOrFallbackChunks(spec, matchColMetas, constMetas, chunk);
            }
            if (isMissingTableOrColumnError(e)) {
                nonBatchableSqls.add(trimmedSql);
            }
            log.debug("{} 组合键批量预取回退单点查询 [table={}, reason={}]: {}",
                    queryLabel, spec.getRawFromTableSql(), detail, trimmedSql);
            return 0;
        }
    }

    private int executeCompositeOrFallbackChunks(BatchQuerySpec spec,
                                                 ColumnMeta[] matchColMetas,
                                                 ColumnMeta[] constMetas,
                                                 List<PendingTuple> chunk) {
        String trimmedSql = spec.getOriginalSql();
        boolean hasOrderBy = spec.getOrderByCol() != null && !spec.getOrderByCol().trim().isEmpty();
        int total = 0;
        for (int off = 0; off < chunk.size(); off += COMPOSITE_OR_FALLBACK_BATCH_SIZE) {
            if (isCancelled() || nonBatchableSqls.contains(trimmedSql)) {
                break;
            }
            int end = Math.min(chunk.size(), off + COMPOSITE_OR_FALLBACK_BATCH_SIZE);
            List<PendingTuple> sub = chunk.subList(off, end);
            String orSql = buildCompositeBatchSql(spec, sub.size(), hasOrderBy, true);
            try {
                total += runCompositeBatchChunkWithSql(spec, orSql, matchColMetas, constMetas, sub, hasOrderBy);
            } catch (Exception e) {
                if (!isCancelled()) {
                    String detail = formatSqlErrorMessage(e);
                    if (isMissingTableError(e)) {
                        nonBatchableSqls.add(trimmedSql);
                        errorCount.incrementAndGet();
                        lastErrorSummary = detail;
                        putBounded(SQL_ERROR_CACHE_PREFIX + trimmedSql, new CachedQueryError(detail));
                    } else if (isPermanentSyntaxOrFeatureError(e) || isMissingTableOrColumnError(e)) {
                        nonBatchableSqls.add(trimmedSql);
                    }
                    log.debug("{} 组合键 OR 分块回退失败，降级单点查询 [table={}, reason={}]: {}",
                            queryLabel, spec.getRawFromTableSql(), detail, trimmedSql);
                }
                break;
            }
        }
        return total;
    }

    private int runCompositeBatchChunkWithSql(BatchQuerySpec spec,
                                              String batchSql,
                                              ColumnMeta[] matchColMetas,
                                              ColumnMeta[] constMetas,
                                              List<PendingTuple> chunk,
                                              boolean hasOrderBy) throws Exception {
        String trimmedSql = spec.getOriginalSql();
        boolean needSchemaSwitch = needsSessionSchemaCached(trimmedSql);
        CompositeKeyMatchIndex matchIndex = new CompositeKeyMatchIndex(
                chunk, spec.getMatchCols().size(), mysqlCaseInsensitive);

        Semaphore sem = this.queryPermits;
        boolean acquired = false;
        try {
            if (!acquirePermit(sem)) {
                return 0;
            }
            acquired = (sem != null);
            long startNs = System.nanoTime();
            boolean cancelledMidQuery = false;
            try (Connection conn = dsManager.getConnection(targetDs)) {
                String dbType = targetDs != null ? targetDs.getDbType() : null;
                String origSchemaToRestore = null;
                try {
                    if (needSchemaSwitch) {
                        origSchemaToRestore = switchSessionSchemaIfNeeded(conn, dbType);
                    }
                    try {
                        cancelledMidQuery = runCompositeBatchStatement(
                                conn, batchSql, spec, matchColMetas, constMetas, chunk, hasOrderBy, matchIndex);
                    } catch (SQLException firstEx) {
                        if (needSchemaSwitch && origSchemaToRestore == null && !isCancelled() && isMissingTableError(firstEx)) {
                            String driftedOrig = healDriftedConnectionSchema(conn, dbType);
                            if (driftedOrig != null) {
                                origSchemaToRestore = SCHEMA_NONE_SENTINEL.equals(driftedOrig) ? null : driftedOrig;
                                cancelledMidQuery = runCompositeBatchStatement(
                                        conn, batchSql, spec, matchColMetas, constMetas, chunk, hasOrderBy, matchIndex);
                            } else {
                                throw firstEx;
                            }
                        } else {
                            throw firstEx;
                        }
                    }
                } finally {
                    if (origSchemaToRestore != null) {
                        try {
                            SourceSqlBuilder.applySessionSchema(conn, dbType, origSchemaToRestore);
                        } catch (Throwable ignored) {
                        }
                    }
                }
            } finally {
                recordDbTiming((System.nanoTime() - startNs) / 1_000_000L);
            }

            if (cancelledMidQuery || isCancelled()) {
                return 0;
            }
            batchSqlCount.incrementAndGet();
            batchPrefetchedKeys.addAndGet(chunk.size());
            // Negative-cache all unmatched tuples in this chunk
            for (int i = 0; i < chunk.size(); i++) {
                PendingTuple pt = chunk.get(i);
                if (!pt.matched) {
                    putPrefetched(pt.cacheKey, NULL_SENTINEL);
                }
            }
            return chunk.size();
        } finally {
            if (acquired) {
                sem.release();
            }
        }
    }

    private boolean runCompositeBatchStatement(Connection conn,
                                               String batchSql,
                                               BatchQuerySpec spec,
                                               ColumnMeta[] matchColMetas,
                                               ColumnMeta[] constMetas,
                                               List<PendingTuple> chunk,
                                               boolean hasOrderBy,
                                               CompositeKeyMatchIndex matchIndex) throws SQLException {
        int keyCount = spec.getMatchCols().size();
        try (PreparedStatement ps = conn.prepareStatement(batchSql)) {
            registerActiveStatement(ps);
            try {
                try { ps.setQueryTimeout(queryTimeoutSec); } catch (Throwable ignored) {}
                try { ps.setFetchSize(Math.min(1000, Math.max(50, chunk.size()))); } catch (Throwable ignored) {}
                int pIdx = 1;
                for (int i = 0; i < chunk.size(); i++) {
                    Object[] tuple = chunk.get(i).rawKeys;
                    for (int k = 0; k < keyCount; k++) {
                        bindParam(ps, pIdx++, tuple[k], matchColMetas[k]);
                    }
                }
                List<ConstCondition> constConds = spec.getConstConditions();
                for (int i = 0; i < constConds.size(); i++) {
                    bindParam(ps, pIdx++, constConds.get(i).getValue(), constMetas[i]);
                }
                Object[] dbKeys = new Object[keyCount];
                try (ResultSet rs = ps.executeQuery()) {
                    ResultSetMetaData rsmd = rs.getMetaData();
                    int colCount = rsmd.getColumnCount();
                    int projStart = keyCount + 1;
                    int projEnd = hasOrderBy ? colCount - 1 : colCount;
                    int[] keyColTypes = new int[keyCount];
                    for (int k = 0; k < keyCount; k++) {
                        keyColTypes[k] = rsmd.getColumnType(k + 1);
                    }
                    while (rs.next()) {
                        if (isCancelled()) {
                            return true;
                        }
                        boolean anyKeyNull = false;
                        for (int k = 0; k < keyCount; k++) {
                            Object kv = readCellSafely(rs, k + 1, keyColTypes[k], queryLabel);
                            if (kv == null) {
                                anyKeyNull = true;
                                break;
                            }
                            dbKeys[k] = kv;
                        }
                        if (anyKeyNull) {
                            continue;
                        }
                        List<PendingTuple> matchedList = matchIndex.match(dbKeys);
                        if (matchedList != null && !matchedList.isEmpty()) {
                            boolean anyUnmatched = false;
                            for (int m = 0; m < matchedList.size(); m++) {
                                if (!matchedList.get(m).matched) {
                                    anyUnmatched = true;
                                    break;
                                }
                            }
                            if (!anyUnmatched) {
                                continue;
                            }
                            CaseInsensitiveRowMap rowMap = readRowAsCaseInsensitiveMap(rs, projStart, projEnd, queryLabel);
                            for (int m = 0; m < matchedList.size(); m++) {
                                PendingTuple pt = matchedList.get(m);
                                if (!pt.matched) {
                                    pt.matched = true;
                                    putPrefetched(pt.cacheKey, rowMap);
                                }
                            }
                        }
                    }
                }
            } finally {
                unregisterActiveStatement(ps);
            }
        }
        return false;
    }

    private static String buildCompositeBatchSql(BatchQuerySpec spec,
                                                 int tupleCount,
                                                 boolean hasOrderBy,
                                                 boolean useOrDisjunction) {
        List<String> rawMatchCols = spec.getRawMatchColsSql();
        int keyCount = rawMatchCols.size();

        StringBuilder keySelect = new StringBuilder(keyCount * 32);
        StringBuilder partitionBy = new StringBuilder(keyCount * 20);
        for (int k = 0; k < keyCount; k++) {
            if (k > 0) {
                keySelect.append(", ");
                partitionBy.append(", ");
            }
            keySelect.append("mig_t.").append(rawMatchCols.get(k)).append(" AS ").append(KEY_COL_PREFIX).append(k);
            partitionBy.append("mig_t.").append(rawMatchCols.get(k));
        }

        StringBuilder proj = new StringBuilder();
        List<String> rawSelect = spec.getRawSelectColsSql();
        if (rawSelect.size() == 1 && "*".equals(rawSelect.get(0))) {
            proj.append("mig_t.*");
        } else {
            for (int i = 0; i < rawSelect.size(); i++) {
                if (i > 0) proj.append(", ");
                proj.append("mig_t.").append(rawSelect.get(i));
            }
        }

        StringBuilder where = new StringBuilder(96 + tupleCount * keyCount * 6);
        if (!useOrDisjunction) {
            where.append('(');
            for (int k = 0; k < keyCount; k++) {
                if (k > 0) where.append(", ");
                where.append("mig_t.").append(rawMatchCols.get(k));
            }
            where.append(") IN (");
            for (int i = 0; i < tupleCount; i++) {
                if (i > 0) where.append(", ");
                where.append('(');
                for (int k = 0; k < keyCount; k++) {
                    if (k > 0) where.append(", ");
                    where.append('?');
                }
                where.append(')');
            }
            where.append(')');
        } else {
            where.append('(');
            for (int i = 0; i < tupleCount; i++) {
                if (i > 0) where.append(" OR ");
                where.append('(');
                for (int k = 0; k < keyCount; k++) {
                    if (k > 0) where.append(" AND ");
                    where.append("mig_t.").append(rawMatchCols.get(k)).append(" = ?");
                }
                where.append(')');
            }
            where.append(')');
        }

        for (ConstCondition cc : spec.getConstConditions()) {
            where.append(" AND mig_t.").append(cc.getRawColumnSql()).append(" = ?");
        }

        if (!hasOrderBy) {
            return "SELECT " + keySelect + ", " + proj
                    + " FROM " + spec.getRawFromTableSql() + " mig_t WHERE " + where;
        }
        return "SELECT * FROM (SELECT " + keySelect + ", " + proj
                + ", ROW_NUMBER() OVER (PARTITION BY " + partitionBy
                + " ORDER BY mig_t." + spec.getRawOrderByColSql() + " " + spec.getOrderDir() + ") AS " + RN_COL_ALIAS
                + " FROM " + spec.getRawFromTableSql() + " mig_t WHERE " + where
                + ") mig_w WHERE mig_w." + RN_COL_ALIAS + " = 1";
    }

    /**
     * Streams a small lookup table in a single pass into an immutable L1 JVM memory map (L2 spill disabled).
     * Backward-compatible 2-arg overload delegating to the adaptive single-pass L1 -> L2 preload engine.
     *
     * @return true if preloaded into memory; false if disabled, exceeds threshold, cancelled, or failed cleanly
     */
    public boolean tryPreloadSmallTable(PreloadSpec spec, int maxRowsThreshold) {
        return tryPreloadSmallTable(spec, maxRowsThreshold, 0, DEFAULT_PRELOAD_MAX_TIME_MS, null);
    }

    /**
     * Single-pass adaptive L1 (JVM HashMap) -> L2 (MapDB off-heap spill) small/medium table preload.
     *
     * Behavior:
     * - Streams the lookup table in ONE SINGLE PASS (no separate COUNT probe scan!) with fetchSize=2000
     *   and maxRows = max(l1Threshold, l2OffHeapThreshold) + 1.
     * - Rows 1..l1Threshold are populated directly in fast L1 JVM HashMaps. If the table finishes at <= l1Threshold,
     *   no off-heap file is ever created.
     * - On row l1Threshold + 1 (when l2OffHeapThreshold > l1Threshold and offHeapTempDir != null), flushes L1 rows
     *   into a temporary OffHeapLookupStore, discards L1 maps to free JVM heap immediately, and streams the remaining
     *   rows directly off-heap.
     * - If row count exceeds effectiveMax, wall-clock exceeds maxPreloadTimeMs, or cancelled becomes true,
     *   cancels the PreparedStatement, closes & deletes any temporary L2 store, and returns false cleanly so the job
     *   proceeds with Batch IN prefetch.
     *
     * @return true if preloaded (L1 or L2); false if disabled, exceeded cap/time, cancelled, or failed cleanly
     */
    public boolean tryPreloadSmallTable(PreloadSpec spec,
                                        int l1Threshold,
                                        int l2OffHeapThreshold,
                                        long maxPreloadTimeMs,
                                        Path offHeapTempDir) {
        if (spec == null || isCancelled()) {
            return false;
        }
        if (spec.getMatchCols().isEmpty()) {
            return false;
        }
        if (spec.getSqlBindings().isEmpty() && spec.getDbLookupBindings().isEmpty()) {
            return false;
        }
        int requestedL1 = Math.max(0, l1Threshold);
        long maxHeapBytes = Runtime.getRuntime().maxMemory();
        int effectiveL1 = clampL1PreloadThresholdForHeap(requestedL1, maxHeapBytes);
        if (effectiveL1 < requestedL1) {
            log.warn("[低堆内存保护] 当前 JVM 最大堆仅 {}MB，已将 {} [{}] L1 内存预热阈值从 {} 自动收敛至 {}（超出部分将平滑溢出至 L2 堆外 MapDB，防止 OOM；>=8GB 堆不限流）",
                    maxHeapBytes / (1024L * 1024L), queryLabel, spec.getDisplayName(), requestedL1, effectiveL1);
        }
        boolean allowL2 = l2OffHeapThreshold > 0 && offHeapTempDir != null && l2OffHeapThreshold > effectiveL1;
        int effectiveMax = allowL2 ? l2OffHeapThreshold : effectiveL1;
        if (effectiveMax <= 0) {
            return false;
        }
        long effectiveMaxTimeMs = maxPreloadTimeMs > 0L ? maxPreloadTimeMs : DEFAULT_PRELOAD_MAX_TIME_MS;

        String fromSql = resolvePreloadFromSql(spec);
        boolean needSchemaSwitch = !spec.isQuoteIdentifiers() && needsSessionSchemaCached("SELECT 1 FROM " + fromSql);
        List<ConstCondition> constConds = spec.getConstConditions();
        String tableForMeta = spec.getDisplayName();
        ColumnMeta[] constMetas = new ColumnMeta[constConds.size()];
        for (int i = 0; i < constConds.size(); i++) {
            constMetas[i] = resolveColumnMeta(tableForMeta, constConds.get(i).getColumn());
        }

        StringBuilder constWhere = new StringBuilder();
        if (!constConds.isEmpty()) {
            constWhere.append(" WHERE ");
            for (int i = 0; i < constConds.size(); i++) {
                if (i > 0) constWhere.append(" AND ");
                String colTok = spec.isQuoteIdentifiers()
                        ? targetDialect.sqlQuoter().quoteIdentifier(constConds.get(i).getColumn())
                        : constConds.get(i).getRawColumnSql();
                constWhere.append("mig_t.").append(colTok).append(" = ?");
            }
        }

        String baseSql = buildPreloadSelectSql(spec, fromSql, constWhere.toString());
        int maxRowsLimit = (int) Math.min((long) Integer.MAX_VALUE, (long) effectiveMax + 1L);
        String limitedSql = (targetDialect != null && targetDialect.sqlQuoter() != null)
                ? targetDialect.sqlQuoter().wrapLimit(baseSql, maxRowsLimit)
                : baseSql;

        Semaphore sem = this.queryPermits;
        boolean acquired = false;
        try {
            if (!acquirePermit(sem)) {
                return false;
            }
            acquired = (sem != null);
            long wallStartNs = System.nanoTime();
            long deadlineNs = wallStartNs + effectiveMaxTimeMs * 1_000_000L;

            try (Connection conn = dsManager.getConnection(targetDs)) {
                String dbType = targetDs != null ? targetDs.getDbType() : null;
                String origSchemaToRestore = null;
                try {
                    if (needSchemaSwitch) {
                        origSchemaToRestore = switchSessionSchemaIfNeeded(conn, dbType);
                    }

                    PreloadLoadOutcome outcome;
                    try {
                        outcome = executeSinglePassPreloadWithWrapFallback(
                                conn, spec, limitedSql, baseSql, constConds, constMetas,
                                effectiveL1, effectiveMax, allowL2, maxRowsLimit,
                                effectiveMaxTimeMs, deadlineNs, offHeapTempDir);
                    } catch (SQLException firstEx) {
                        if (needSchemaSwitch && origSchemaToRestore == null && !isCancelled() && isMissingTableError(firstEx)) {
                            String driftedOrig = healDriftedConnectionSchema(conn, dbType);
                            if (driftedOrig != null) {
                                origSchemaToRestore = SCHEMA_NONE_SENTINEL.equals(driftedOrig) ? null : driftedOrig;
                                outcome = executeSinglePassPreloadWithWrapFallback(
                                        conn, spec, limitedSql, baseSql, constConds, constMetas,
                                        effectiveL1, effectiveMax, allowL2, maxRowsLimit,
                                        effectiveMaxTimeMs, deadlineNs, offHeapTempDir);
                            } else {
                                throw firstEx;
                            }
                        } else {
                            throw firstEx;
                        }
                    }

                    if (outcome == null || outcome.table == null || isCancelled()) {
                        return false;
                    }

                    registerPreloadedBindings(spec, outcome.table);
                    preloadedTableLabels.add(spec.getDisplayName());
                    long elapsedMs = Math.max(0L, (System.nanoTime() - wallStartNs) / 1_000_000L);
                    if (outcome.table.isOffHeap()) {
                        offHeapPreloadedTableLabels.add(spec.getDisplayName());
                        log.info("{} 中表 L2 堆外预热完成 [table={}, rows={}, distinctKeys={}, elapsedMs={}ms]",
                                queryLabel, spec.getDisplayName(), outcome.scannedRows,
                                outcome.table.distinctKeyCount(), elapsedMs);
                    } else {
                        log.info("{} 小表 L1 内存预热完成 [table={}, rows={}, distinctKeys={}, elapsedMs={}ms]",
                                queryLabel, spec.getDisplayName(), outcome.scannedRows,
                                outcome.table.distinctKeyCount(), elapsedMs);
                    }
                    return true;
                } finally {
                    if (origSchemaToRestore != null) {
                        try {
                            SourceSqlBuilder.applySessionSchema(conn, dbType, origSchemaToRestore);
                        } catch (Throwable ignored) {
                        }
                    }
                }
            }
        } catch (Exception e) {
            if (!isCancelled()) {
                log.debug("{} 表预热跳过，将使用批量 IN 预取 [table={}, reason={}]",
                        queryLabel, spec.getDisplayName(), formatSqlErrorMessage(e));
            }
            return false;
        } finally {
            if (acquired) {
                sem.release();
            }
        }
    }

    private PreloadLoadOutcome executeSinglePassPreloadWithWrapFallback(Connection conn,
                                                                        PreloadSpec spec,
                                                                        String limitedSql,
                                                                        String baseSql,
                                                                        List<ConstCondition> constConds,
                                                                        ColumnMeta[] constMetas,
                                                                        int effectiveL1,
                                                                        int effectiveMax,
                                                                        boolean allowL2,
                                                                        int maxRowsLimit,
                                                                        long effectiveMaxTimeMs,
                                                                        long deadlineNs,
                                                                        Path offHeapTempDir) throws SQLException {
        try {
            return streamSinglePassPreload(conn, spec, limitedSql, constConds, constMetas,
                    effectiveL1, effectiveMax, allowL2, maxRowsLimit, effectiveMaxTimeMs, deadlineNs, offHeapTempDir);
        } catch (SQLException ex) {
            if (!limitedSql.equals(baseSql) && !isCancelled()
                    && !isMissingTableOrColumnError(ex) && isPermanentSyntaxOrFeatureError(ex)) {
                return streamSinglePassPreload(conn, spec, baseSql, constConds, constMetas,
                        effectiveL1, effectiveMax, allowL2, maxRowsLimit, effectiveMaxTimeMs, deadlineNs, offHeapTempDir);
            }
            throw ex;
        }
    }

    private String buildPreloadSelectSql(PreloadSpec spec, String fromSql, String constWhere) {
        int keyCount = spec.getMatchCols().size();
        boolean hasOrderBy = spec.getOrderByCol() != null && !spec.getOrderByCol().trim().isEmpty();
        StringBuilder sql = new StringBuilder(128);
        sql.append("SELECT ");
        for (int i = 0; i < keyCount; i++) {
            if (i > 0) sql.append(", ");
            String keyTok = spec.isQuoteIdentifiers()
                    ? targetDialect.sqlQuoter().quoteIdentifier(spec.getMatchCols().get(i))
                    : spec.getRawMatchColsSql().get(i);
            sql.append("mig_t.").append(keyTok).append(" AS ").append(KEY_COL_PREFIX).append(i);
        }

        List<String> selCols = spec.getSelectCols();
        boolean allCols = selCols.size() == 1 && "*".equals(selCols.get(0));
        if (allCols) {
            sql.append(", mig_t.*");
        } else {
            List<String> rawSel = spec.getRawSelectColsSql();
            for (int i = 0; i < selCols.size(); i++) {
                String colTok = spec.isQuoteIdentifiers()
                        ? targetDialect.sqlQuoter().quoteIdentifier(selCols.get(i))
                        : rawSel.get(i);
                sql.append(", mig_t.").append(colTok);
            }
        }
        if (hasOrderBy) {
            String ordTok = spec.isQuoteIdentifiers()
                    ? targetDialect.sqlQuoter().quoteIdentifier(spec.getOrderByCol())
                    : spec.getRawOrderByColSql();
            sql.append(", mig_t.").append(ordTok).append(" AS ").append(ORD_COL_ALIAS);
        }
        sql.append(" FROM ").append(fromSql).append(" mig_t").append(constWhere);
        return sql.toString();
    }

    private PreloadLoadOutcome streamSinglePassPreload(Connection conn,
                                                       PreloadSpec spec,
                                                       String sqlToRun,
                                                       List<ConstCondition> constConds,
                                                       ColumnMeta[] constMetas,
                                                       int effectiveL1,
                                                       int effectiveMax,
                                                       boolean allowL2,
                                                       int maxRowsLimit,
                                                       long effectiveMaxTimeMs,
                                                       long deadlineNs,
                                                       Path offHeapTempDir) throws SQLException {
        int keyCount = spec.getMatchCols().size();
        boolean hasOrderBy = spec.getOrderByCol() != null && !spec.getOrderByCol().trim().isEmpty();
        boolean orderDesc = "DESC".equalsIgnoreCase(spec.getOrderDir());
        List<String> selCols = spec.getSelectCols();
        boolean allCols = selCols.size() == 1 && "*".equals(selCols.get(0));
        Set<String> availCols = new HashSet<String>();
        if (!allCols) {
            for (String c : selCols) {
                availCols.add(c.trim().toLowerCase(Locale.ROOT));
            }
        }
        Set<String> unmodAvailCols = Collections.unmodifiableSet(availCols);

        int initCap = Math.max(16, Math.min(2048, effectiveL1 > 0 ? effectiveL1 : 16));
        Map<String, CaseInsensitiveRowMap> byExact = new HashMap<String, CaseInsensitiveRowMap>(initCap);
        Map<String, CaseInsensitiveRowMap> byRtrim = new HashMap<String, CaseInsensitiveRowMap>();
        Map<String, CaseInsensitiveRowMap> byNumeric = new HashMap<String, CaseInsensitiveRowMap>();
        Map<String, CaseInsensitiveRowMap> byTemporal = new HashMap<String, CaseInsensitiveRowMap>();
        Map<String, CaseInsensitiveRowMap> byLower = mysqlCaseInsensitive
                ? new HashMap<String, CaseInsensitiveRowMap>(initCap) : Collections.<String, CaseInsensitiveRowMap>emptyMap();
        Map<String, Object> bestOrdExact = hasOrderBy ? new HashMap<String, Object>(initCap) : null;
        Map<String, Object> bestOrdRtrim = hasOrderBy ? new HashMap<String, Object>() : null;
        Map<String, Object> bestOrdNumeric = hasOrderBy ? new HashMap<String, Object>() : null;
        Map<String, Object> bestOrdTemporal = hasOrderBy ? new HashMap<String, Object>() : null;
        Map<String, Object> bestOrdLower = (hasOrderBy && mysqlCaseInsensitive) ? new HashMap<String, Object>(initCap) : null;
        boolean[] keyPartNumeric = new boolean[keyCount];
        boolean[] keyPartTemporal = new boolean[keyCount];
        boolean l1HadRtrimDiff = false;

        OffHeapLookupStore l2Store = null;
        boolean l2Committed = false;
        long startNs = System.nanoTime();
        int rowCount = 0;

        try (PreparedStatement ps = conn.prepareStatement(sqlToRun)) {
            registerActiveStatement(ps);
            try {
                int timeoutSec = Math.max(queryTimeoutSec, (int) Math.min(300L, (effectiveMaxTimeMs / 1000L) + 10L));
                try { ps.setQueryTimeout(timeoutSec); } catch (Throwable ignored) {}
                try { ps.setFetchSize(Math.min(2000, maxRowsLimit)); } catch (Throwable ignored) {}
                try { ps.setMaxRows(maxRowsLimit); } catch (Throwable ignored) {}
                bindConstParams(ps, 1, constConds, constMetas);

                Object[] keyScratch = new Object[keyCount];
                try (ResultSet rs = ps.executeQuery()) {
                    ResultSetMetaData rsmd = rs.getMetaData();
                    int totalCols = rsmd.getColumnCount();
                    int projStart = keyCount + 1;
                    int projEnd = hasOrderBy ? totalCols - 1 : totalCols;
                    int ordColIdx = hasOrderBy ? totalCols : -1;
                    int[] keyColTypes = new int[keyCount];
                    for (int k = 0; k < keyCount; k++) {
                        keyColTypes[k] = rsmd.getColumnType(k + 1);
                    }
                    int ordColType = hasOrderBy ? rsmd.getColumnType(ordColIdx) : Types.OTHER;

                    while (rs.next()) {
                        rowCount++;
                        if ((rowCount & 255) == 0) {
                            if (isCancelled() || System.nanoTime() > deadlineNs) {
                                cancelQuietly(ps);
                                log.debug("{} 表预热触发时间上限或取消，回退至批量 IN [table={}, scannedRows={}]",
                                        queryLabel, spec.getDisplayName(), rowCount);
                                return null;
                            }
                        }
                        if (rowCount > effectiveMax) {
                            cancelQuietly(ps);
                            return null;
                        }

                        // Adaptive spill: L1 JVM HashMap -> L2 MapDB off-heap store once rowCount crosses effectiveL1
                        if (l2Store == null && rowCount > effectiveL1) {
                            if (!allowL2) {
                                cancelQuietly(ps);
                                return null;
                            }
                            l2Store = new OffHeapLookupStore(
                                    offHeapTempDir, keyCount, hasOrderBy, orderDesc,
                                    mysqlCaseInsensitive, allCols, unmodAvailCols);
                            if (byExact != null && !byExact.isEmpty()) {
                                l2Store.importFromL1(
                                        byExact, byRtrim, byNumeric, byTemporal, byLower,
                                        bestOrdExact, bestOrdRtrim, bestOrdNumeric, bestOrdTemporal, bestOrdLower,
                                        keyPartNumeric, keyPartTemporal, l1HadRtrimDiff);
                            }
                            // Immediately release L1 heap maps for GC
                            byExact = null;
                            byRtrim = null;
                            byNumeric = null;
                            byTemporal = null;
                            byLower = null;
                            bestOrdExact = null;
                            bestOrdRtrim = null;
                            bestOrdNumeric = null;
                            bestOrdTemporal = null;
                            bestOrdLower = null;
                            log.info("{} 预热行数超过 L1 阈值({})，平滑溢出至 L2 堆外 MapDB 哈希索引 [table={}]",
                                    queryLabel, effectiveL1, spec.getDisplayName());
                        }

                        boolean anyKeyNull = false;
                        for (int k = 0; k < keyCount; k++) {
                            Object kv = readCellSafely(rs, k + 1, keyColTypes[k], queryLabel);
                            if (kv == null) {
                                anyKeyNull = true;
                                break;
                            }
                            if (kv instanceof Number) {
                                keyPartNumeric[k] = true;
                            } else if (isTemporalValue(kv)) {
                                keyPartTemporal[k] = true;
                            }
                            keyScratch[k] = kv;
                        }
                        if (anyKeyNull) {
                            continue;
                        }

                        Object ordVal = hasOrderBy ? readCellSafely(rs, ordColIdx, ordColType, queryLabel) : null;

                        if (l2Store != null) {
                            OffHeapLookupStore.PutPlan putPlan = l2Store.planPut(keyScratch, ordVal);
                            if (putPlan == null) {
                                continue;
                            }
                            CaseInsensitiveRowMap rowMap = readRowAsCaseInsensitiveMap(rs, projStart, projEnd, queryLabel);
                            l2Store.applyPut(putPlan, rowMap, ordVal);
                            continue;
                        }

                        String exactKey = (keyCount == 1)
                                ? canonicalSingleKey(keyScratch[0])
                                : buildCompositeKey(keyScratch, false, false);
                        if (exactKey == null) {
                            continue;
                        }

                        boolean winsExact = shouldReplacePreloadEntry(byExact, bestOrdExact, exactKey, ordVal, hasOrderBy, orderDesc);

                        String rtKey = null;
                        String lowKey = null;
                        String numKey = null;
                        String tmKey = null;
                        if (keyCount == 1) {
                            Object k0 = keyScratch[0];
                            if (k0 instanceof String) {
                                rtKey = rtrim((String) k0);
                                if (!rtKey.equals(exactKey)) {
                                    l1HadRtrimDiff = true;
                                }
                                if (mysqlCaseInsensitive) {
                                    lowKey = rtKey.toLowerCase(Locale.ROOT);
                                }
                            } else if (k0 instanceof Number) {
                                numKey = exactKey;
                            } else if (isTemporalValue(k0)) {
                                tmKey = exactKey;
                            }
                        } else {
                            rtKey = buildCompositeKey(keyScratch, true, false);
                            if (rtKey != null && !rtKey.equals(exactKey)) {
                                l1HadRtrimDiff = true;
                            }
                            if (mysqlCaseInsensitive) {
                                lowKey = buildCompositeKey(keyScratch, true, true);
                            }
                        }

                        boolean winsRtrim = rtKey != null && shouldReplacePreloadEntry(byRtrim, bestOrdRtrim, rtKey, ordVal, hasOrderBy, orderDesc);
                        boolean winsLower = lowKey != null && shouldReplacePreloadEntry(byLower, bestOrdLower, lowKey, ordVal, hasOrderBy, orderDesc);
                        boolean winsNum = numKey != null && shouldReplacePreloadEntry(byNumeric, bestOrdNumeric, numKey, ordVal, hasOrderBy, orderDesc);
                        boolean winsTm = tmKey != null && shouldReplacePreloadEntry(byTemporal, bestOrdTemporal, tmKey, ordVal, hasOrderBy, orderDesc);

                        if (!winsExact && !winsRtrim && !winsLower && !winsNum && !winsTm) {
                            continue;
                        }

                        CaseInsensitiveRowMap rowMap = readRowAsCaseInsensitiveMap(rs, projStart, projEnd, queryLabel);
                        if (winsExact) {
                            byExact.put(exactKey, rowMap);
                            if (hasOrderBy) bestOrdExact.put(exactKey, ordVal);
                        }
                        if (winsRtrim) {
                            byRtrim.put(rtKey, rowMap);
                            if (hasOrderBy) bestOrdRtrim.put(rtKey, ordVal);
                        }
                        if (winsLower) {
                            byLower.put(lowKey, rowMap);
                            if (hasOrderBy) bestOrdLower.put(lowKey, ordVal);
                        }
                        if (winsNum) {
                            byNumeric.put(numKey, rowMap);
                            if (hasOrderBy) bestOrdNumeric.put(numKey, ordVal);
                        }
                        if (winsTm) {
                            byTemporal.put(tmKey, rowMap);
                            if (hasOrderBy) bestOrdTemporal.put(tmKey, ordVal);
                        }
                    }
                }
            } finally {
                unregisterActiveStatement(ps);
            }

            if (isCancelled()) {
                return null;
            }
            if (l2Store != null) {
                l2Store.finishLoading();
                offHeapStores.add(l2Store);
                l2Committed = true;
                return new PreloadLoadOutcome(new OffHeapPreloadedTable(l2Store), rowCount);
            }

            PreloadedRowTable l1Table = new PreloadedRowTable(
                    byExact.isEmpty() ? Collections.<String, CaseInsensitiveRowMap>emptyMap() : Collections.unmodifiableMap(byExact),
                    byRtrim.isEmpty() ? Collections.<String, CaseInsensitiveRowMap>emptyMap() : Collections.unmodifiableMap(byRtrim),
                    byNumeric.isEmpty() ? Collections.<String, CaseInsensitiveRowMap>emptyMap() : Collections.unmodifiableMap(byNumeric),
                    byTemporal.isEmpty() ? Collections.<String, CaseInsensitiveRowMap>emptyMap() : Collections.unmodifiableMap(byTemporal),
                    byLower.isEmpty() ? Collections.<String, CaseInsensitiveRowMap>emptyMap() : Collections.unmodifiableMap(byLower),
                    keyPartNumeric,
                    keyPartTemporal,
                    mysqlCaseInsensitive,
                    allCols,
                    unmodAvailCols);
            return new PreloadLoadOutcome(l1Table, rowCount);
        } finally {
            recordDbTiming((System.nanoTime() - startNs) / 1_000_000L);
            if (l2Store != null && !l2Committed) {
                try {
                    l2Store.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static void cancelQuietly(Statement st) {
        if (st != null) {
            try {
                st.cancel();
            } catch (Throwable ignored) {
            }
        }
    }

    private static boolean shouldReplacePreloadEntry(Map<String, CaseInsensitiveRowMap> map,
                                                     Map<String, Object> bestOrdMap,
                                                     String key,
                                                     Object ordVal,
                                                     boolean hasOrderBy,
                                                     boolean orderDesc) {
        if (!map.containsKey(key)) {
            return true;
        }
        if (!hasOrderBy) {
            return false;
        }
        return isBetterOrderValue(ordVal, bestOrdMap.get(key), orderDesc);
    }

    private void registerPreloadedBindings(PreloadSpec spec, PreloadedLookupTable table) {
        for (SqlPreloadBindingSpec b : spec.getSqlBindings()) {
            if (b.getOriginalSql().isEmpty()) {
                continue;
            }
            CopyOnWriteArrayList<PreloadedSqlBinding> list = preloadedBySql.computeIfAbsent(
                    b.getOriginalSql(), k -> new CopyOnWriteArrayList<PreloadedSqlBinding>());
            list.add(new PreloadedSqlBinding(table, b));
        }
        for (DbLookupPreloadBindingSpec b : spec.getDbLookupBindings()) {
            if (b.getTableArg().isEmpty() || b.getMatchCol().isEmpty()) {
                continue;
            }
            String key = b.getTableArg().toLowerCase(Locale.ROOT) + "|" + b.getMatchCol().toLowerCase(Locale.ROOT);
            preloadedByDbLookup.put(key, table);
            int dot = b.getTableArg().indexOf('.');
            if (dot > 0 && dot < b.getTableArg().length() - 1) {
                String sc = b.getTableArg().substring(0, dot);
                String tb = b.getTableArg().substring(dot + 1);
                if (defaultSchema != null && sc.equalsIgnoreCase(defaultSchema.trim())) {
                    preloadedByDbLookup.put(tb.toLowerCase(Locale.ROOT) + "|" + b.getMatchCol().toLowerCase(Locale.ROOT), table);
                }
            } else if (defaultSchema != null && !defaultSchema.trim().isEmpty()) {
                String qualKey = (defaultSchema.trim() + "." + b.getTableArg()).toLowerCase(Locale.ROOT)
                        + "|" + b.getMatchCol().toLowerCase(Locale.ROOT);
                preloadedByDbLookup.put(qualKey, table);
            }
        }
    }

    private PreloadedLookupTable findPreloadedDbLookup(String tableArg, String lookupCol) {
        if (preloadedByDbLookup.isEmpty()) {
            return null;
        }
        return preloadedByDbLookup.get(tableArg.toLowerCase(Locale.ROOT) + "|" + lookupCol.toLowerCase(Locale.ROOT));
    }

    private String resolvePreloadFromSql(PreloadSpec spec) {
        if (!spec.isQuoteIdentifiers() && spec.getRawFromTableSql() != null && !spec.getRawFromTableSql().trim().isEmpty()) {
            return spec.getRawFromTableSql().trim();
        }
        String sc = (spec.getSchema() != null && !spec.getSchema().trim().isEmpty())
                ? spec.getSchema().trim() : defaultSchema;
        return targetDialect.sqlQuoter().qualifyTable(sc, spec.getTable());
    }

    private String qualifyDbLookupTable(String t) {
        int dot = t.indexOf('.');
        if (dot > 0 && dot < t.length() - 1) {
            return targetDialect.sqlQuoter().qualifyTable(t.substring(0, dot), t.substring(dot + 1));
        }
        return targetDialect.sqlQuoter().qualifyTable(defaultSchema, t);
    }

    private String switchSessionSchemaIfNeeded(Connection conn, String dbType) {
        if (defaultSchema == null || defaultSchema.trim().isEmpty()) {
            return null;
        }
        String targetSc = defaultSchema.trim();
        String poolSchema = this.cachedConnDefaultSchema;

        // Fast path 1: immutable JDBC URL explicitly targets defaultSchema and no drift detected
        if (immutableUrlSchema != null && immutableUrlSchema.equalsIgnoreCase(targetSc)
                && !SCHEMA_DRIFTED_SENTINEL.equals(poolSchema)) {
            return null;
        }

        // Fast path 2: lazily probe pool default schema once (ignoring non-restorable PG "$user")
        if (poolSchema == null) {
            String probed = safeGetSchema(conn);
            poolSchema = isRestorableSchemaName(probed) ? probed : SCHEMA_NONE_SENTINEL;
            this.cachedConnDefaultSchema = poolSchema;
        }
        if (!SCHEMA_NONE_SENTINEL.equals(poolSchema) && !SCHEMA_DRIFTED_SENTINEL.equals(poolSchema)
                && poolSchema.equalsIgnoreCase(targetSc)) {
            return null;
        }

        // Drift-aware or mismatch path: verify actual connection schema if drift occurred, switch & return safe restore name
        if (SCHEMA_DRIFTED_SENTINEL.equals(poolSchema)) {
            String currentSc = safeGetSchema(conn);
            if (isRestorableSchemaName(currentSc) && currentSc.equalsIgnoreCase(targetSc)) {
                return null;
            }
            SourceSqlBuilder.applySessionSchema(conn, dbType, targetSc);
            return isRestorableSchemaName(currentSc) ? currentSc : null;
        }

        SourceSqlBuilder.applySessionSchema(conn, dbType, targetSc);
        return SCHEMA_NONE_SENTINEL.equals(poolSchema) ? null : poolSchema;
    }

    /**
     * Self-heals a pooled connection that drifted onto a non-default schema (e.g. from a prior CUSTOM_SQL shard).
     * Returns the original schema to restore in finally (or SCHEMA_NONE_SENTINEL if switched with no restorable orig),
     * or null if connection was already on defaultSchema (meaning the table truly does not exist).
     */
    private String healDriftedConnectionSchema(Connection conn, String dbType) {
        if (defaultSchema == null || defaultSchema.trim().isEmpty() || conn == null) {
            return null;
        }
        String targetSc = defaultSchema.trim();
        String actualSc = safeGetSchema(conn);
        if (isRestorableSchemaName(actualSc) && actualSc.equalsIgnoreCase(targetSc)) {
            return null;
        }
        this.cachedConnDefaultSchema = SCHEMA_DRIFTED_SENTINEL;
        SourceSqlBuilder.applySessionSchema(conn, dbType, targetSc);
        return isRestorableSchemaName(actualSc) ? actualSc : SCHEMA_NONE_SENTINEL;
    }

    private static boolean isRestorableSchemaName(String schema) {
        if (schema == null) {
            return false;
        }
        String t = schema.trim();
        if (t.isEmpty() || t.startsWith("$")) {
            return false;
        }
        return RESTORABLE_SCHEMA_PATTERN.matcher(t).matches();
    }

    private static String parseImmutableUrlSchema(MigDatasource ds) {
        if (ds == null || ds.getJdbcUrl() == null || ds.getJdbcUrl().trim().isEmpty()) {
            return null;
        }
        Matcher m = URL_SCHEMA_PARAM.matcher(ds.getJdbcUrl().trim());
        if (m.find()) {
            String raw = m.group(1).trim();
            int comma = raw.indexOf(',');
            if (comma > 0) {
                raw = raw.substring(0, comma).trim();
            }
            if (isRestorableSchemaName(raw)) {
                return raw;
            }
        }
        return null;
    }

    private boolean needsSessionSchemaCached(String sql) {
        if (defaultSchema == null || defaultSchema.trim().isEmpty()) {
            return false;
        }
        Boolean cached = sqlNeedsSchemaCache.get(sql);
        if (cached != null) {
            return cached.booleanValue();
        }
        boolean result = analyzeNeedsSessionSchema(sql);
        if (sqlNeedsSchemaCache.size() < MAX_SQL_ANALYSIS_CACHE) {
            sqlNeedsSchemaCache.putIfAbsent(sql, Boolean.valueOf(result));
        }
        return result;
    }

    private boolean hasTopLevelLimitOrCteCached(String sql) {
        Boolean cached = sqlHasLimitCache.get(sql);
        if (cached != null) {
            return cached.booleanValue();
        }
        boolean result = analyzeHasTopLevelLimitOrCte(sql);
        if (sqlHasLimitCache.size() < MAX_SQL_ANALYSIS_CACHE) {
            sqlHasLimitCache.putIfAbsent(sql, Boolean.valueOf(result));
        }
        return result;
    }

    private ColumnMeta[] resolvePointQueryParamMetas(String trimmedSql, Object[] params) {
        if (columnMetaResolver == null || params == null || params.length == 0) {
            return null;
        }
        SqlParamHint hint = sqlParamHintCache.get(trimmedSql);
        if (hint == null) {
            hint = extractSimpleSqlParamHints(trimmedSql);
            if (sqlParamHintCache.size() < MAX_SQL_ANALYSIS_CACHE) {
                sqlParamHintCache.putIfAbsent(trimmedSql, hint);
            }
        }
        if (hint.tableName == null || hint.paramCols.length != params.length) {
            return null;
        }
        ColumnMeta[] metas = new ColumnMeta[params.length];
        for (int i = 0; i < params.length; i++) {
            if (hint.paramCols[i] != null) {
                metas[i] = resolveColumnMeta(hint.tableName, hint.paramCols[i]);
            }
        }
        return metas;
    }

    private ColumnMeta resolveColumnMeta(String tableName, String colName) {
        BiFunction<String, String, ColumnMeta> resolver = this.columnMetaResolver;
        if (resolver == null || tableName == null || colName == null) {
            return null;
        }
        try {
            ColumnMeta cm = resolver.apply(tableName, colName);
            if (cm != null) {
                return cm;
            }
            int dot = tableName.indexOf('.');
            if (dot > 0 && dot < tableName.length() - 1) {
                return resolver.apply(tableName.substring(dot + 1), colName);
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static SqlParamHint extractSimpleSqlParamHints(String sql) {
        String stripped = stripSqlLiteralsAndComments(sql);
        // Skip multi-table JOIN queries so column metadata is never resolved against the wrong table alias
        if (SQL_JOIN_KEYWORD.matcher(stripped).find() || hasCommaSeparatedFromTables(stripped)) {
            return new SqlParamHint(null, new String[0]);
        }
        Matcher fm = SIMPLE_FROM_TABLE.matcher(stripped);
        if (!fm.find()) {
            return new SqlParamHint(null, new String[0]);
        }
        String table = unquoteQualifiedSqlTable(fm.group(1));
        int qCount = 0;
        for (int i = 0; i < stripped.length(); i++) {
            if (stripped.charAt(i) == '?') qCount++;
        }
        if (qCount == 0) {
            return new SqlParamHint(table, new String[0]);
        }
        List<String> cols = new ArrayList<String>(qCount);
        Matcher pm = SIMPLE_EQ_PARAM.matcher(stripped);
        while (pm.find()) {
            cols.add(unquoteSqlIdent(pm.group(2)));
        }
        if (cols.size() != qCount) {
            return new SqlParamHint(null, new String[0]);
        }
        return new SqlParamHint(table, cols.toArray(new String[0]));
    }

    private static boolean hasCommaSeparatedFromTables(String strippedSql) {
        List<String> tokens = tokenizeSimpleSql(strippedSql);
        boolean inFrom = false;
        int depth = 0;
        for (int i = 0; i < tokens.size(); i++) {
            String tok = tokens.get(i);
            if ("(".equals(tok)) {
                depth++;
                continue;
            }
            if (")".equals(tok)) {
                depth = Math.max(0, depth - 1);
                continue;
            }
            if (depth != 0) {
                continue;
            }
            if ("FROM".equalsIgnoreCase(tok)) {
                inFrom = true;
                continue;
            }
            if (inFrom) {
                if (",".equals(tok)) {
                    return true;
                }
                if (isSqlClauseKeyword(tok)) {
                    inFrom = false;
                }
            }
        }
        return false;
    }

    private static String unquoteQualifiedSqlTable(String raw) {
        if (raw == null) return "";
        String t = raw.trim();
        // Split on '.' outside quotes so "HR"."T_DEPT" -> HR.T_DEPT
        int dotPos = -1;
        char quote = 0;
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if (quote != 0) {
                if (c == quote) quote = 0;
            } else if (c == '"' || c == '`') {
                quote = c;
            } else if (c == '.') {
                dotPos = i;
                break;
            }
        }
        if (dotPos > 0 && dotPos < t.length() - 1) {
            return unquoteSqlIdent(t.substring(0, dotPos)) + "." + unquoteSqlIdent(t.substring(dotPos + 1));
        }
        return unquoteSqlIdent(t);
    }

    private void putPrefetched(String key, Object value) {
        HashMap<String, Object> slot = chunkSlot.get();
        if (slot != null) {
            slot.put(key, value);
            int limit = this.maxCacheEntries;
            int halfLimit = limit > 0 ? Math.max(1, limit / 2) : Integer.MAX_VALUE;
            if (cache.size() < halfLimit) {
                putBounded(key, value);
            } else if (cache.containsKey(key) || recordAndCheckSeen(key)) {
                putBounded(key, value);
            }
            return;
        }
        putBounded(key, value);
    }

    private AtomicLongArray getOrCreateSeenFilter() {
        AtomicLongArray f = this.seenFilter;
        if (f != null) {
            return f;
        }
        synchronized (this) {
            f = this.seenFilter;
            if (f == null) {
                f = new AtomicLongArray(SEEN_FILTER_LONGS);
                this.seenFilter = f;
            }
            return f;
        }
    }

    private boolean recordAndCheckSeen(String key) {
        AtomicLongArray filter = getOrCreateSeenFilter();
        int h1 = mixHash(key.hashCode());
        int h2 = mixHash(h1 ^ 0x9e3779b9);
        boolean seen1 = testAndSetBit(filter, h1 & SEEN_FILTER_BIT_MASK);
        boolean seen2 = testAndSetBit(filter, h2 & SEEN_FILTER_BIT_MASK);
        if (seen1 && seen2) {
            return true;
        }
        if (seenFilterInserts.incrementAndGet() > SEEN_FILTER_RESET_THRESHOLD
                && seenFilterResetting.compareAndSet(false, true)) {
            try {
                this.seenFilter = new AtomicLongArray(SEEN_FILTER_LONGS);
                seenFilterInserts.set(0L);
            } finally {
                seenFilterResetting.set(false);
            }
        }
        return false;
    }

    private static boolean testAndSetBit(AtomicLongArray arr, int bitIndex) {
        int wordIdx = bitIndex >>> 6;
        long mask = 1L << (bitIndex & 63);
        long cur = arr.get(wordIdx);
        if ((cur & mask) != 0L) {
            return true;
        }
        while (!arr.compareAndSet(wordIdx, cur, cur | mask)) {
            cur = arr.get(wordIdx);
            if ((cur & mask) != 0L) {
                return true;
            }
        }
        return false;
    }

    private static int mixHash(int h) {
        h ^= (h >>> 16);
        h *= 0x85ebca6b;
        h ^= (h >>> 13);
        h *= 0xc2b2ae35;
        h ^= (h >>> 16);
        return h;
    }

    private void putBounded(String key, Object value) {
        cache.put(key, value);
        int limit = this.maxCacheEntries;
        if (limit > 0 && cache.size() > limit) {
            evictIfNeeded(limit);
        }
    }

    private void evictIfNeeded(int limit) {
        if (!evicting.compareAndSet(false, true)) {
            return;
        }
        try {
            int current = cache.size();
            if (current <= limit) {
                return;
            }
            int toRemove = Math.max(1, (current - limit) + (limit / 5));
            Iterator<Map.Entry<String, Object>> it = cache.entrySet().iterator();
            while (it.hasNext() && toRemove > 0) {
                Map.Entry<String, Object> entry = it.next();
                if (entry.getKey().startsWith(SQL_ERROR_CACHE_PREFIX)) {
                    continue;
                }
                it.remove();
                toRemove--;
            }
        } finally {
            evicting.set(false);
        }
    }

    private Object awaitInFlight(CompletableFuture<Object> future, boolean failFast) {
        while (true) {
            if (isCancelled()) {
                return null;
            }
            try {
                Object val = future.get(200L, TimeUnit.MILLISECONDS);
                return val == NULL_SENTINEL ? null : val;
            } catch (TimeoutException te) {
                // Re-check cancelled flag and continue waiting
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return null;
            } catch (ExecutionException ee) {
                Throwable cause = ee.getCause();
                if (cause instanceof IllegalArgumentException) {
                    throw (IllegalArgumentException) cause;
                }
                if (cause instanceof BizException) {
                    throw (BizException) cause;
                }
                if (failFast && cause instanceof RuntimeException) {
                    throw (RuntimeException) cause;
                }
                return null;
            }
        }
    }

    private boolean acquirePermit(Semaphore sem) {
        if (isCancelled()) {
            return false;
        }
        if (sem == null) {
            return true;
        }
        while (true) {
            if (isCancelled()) {
                return false;
            }
            try {
                if (sem.tryAcquire(200L, TimeUnit.MILLISECONDS)) {
                    return true;
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
    }

    private boolean isCancelled() {
        AtomicBoolean flag = this.cancelled;
        return (flag != null && flag.get()) || Thread.currentThread().isInterrupted();
    }

    private void registerActiveStatement(Statement st) {
        Consumer<Statement> reg = this.registerStmt;
        if (reg != null && st != null) {
            try {
                reg.accept(st);
            } catch (Throwable ignored) {
            }
        }
    }

    private void unregisterActiveStatement(Statement st) {
        Consumer<Statement> unreg = this.unregisterStmt;
        if (unreg != null && st != null) {
            try {
                unreg.accept(st);
            } catch (Throwable ignored) {
            }
        }
    }

    private void recordDbTiming(long elapsedMs) {
        long ms = Math.max(0L, elapsedMs);
        totalDbExecutions.incrementAndGet();
        totalQueryMs.addAndGet(ms);
        long prevMax;
        do {
            prevMax = maxQueryMs.get();
            if (ms <= prevMax) {
                break;
            }
        } while (!maxQueryMs.compareAndSet(prevMax, ms));
        if (ms >= slowQueryThresholdMs) {
            slowQueryCount.incrementAndGet();
        }
    }

    private static int clampBatchSize(int batchSize) {
        if (batchSize <= 0) {
            return DEFAULT_BATCH_SIZE;
        }
        return Math.min(batchSize, MAX_BATCH_SIZE);
    }

    private static void bindConstParams(PreparedStatement ps,
                                        int startIndex,
                                        List<ConstCondition> constConds,
                                        ColumnMeta[] constMetas) throws SQLException {
        for (int i = 0; i < constConds.size(); i++) {
            ColumnMeta cm = (constMetas != null && i < constMetas.length) ? constMetas[i] : null;
            bindParam(ps, startIndex + i, constConds.get(i).getValue(), cm);
        }
    }

    /**
     * Coerces parameter value to match target ColumnMeta type when known, preventing index-disabling implicit DB casts.
     */
    private static void bindParam(PreparedStatement ps, int index, Object rawVal, ColumnMeta colMeta) throws SQLException {
        if (rawVal == null) {
            try {
                if (colMeta != null && colMeta.getJdbcType() != 0) {
                    ps.setNull(index, colMeta.getJdbcType());
                    return;
                }
                ps.setObject(index, null);
            } catch (SQLException nullEx) {
                ps.setNull(index, Types.NULL);
            }
            return;
        }

        if (colMeta != null) {
            CanonicalType ct = resolveCanonicalType(colMeta);
            if (ct != null) {
                switch (ct) {
                    case STRING:
                    case TEXT: {
                        if (rawVal instanceof String) {
                            ps.setString(index, (String) rawVal);
                            return;
                        }
                        if (rawVal instanceof BigDecimal) {
                            BigDecimal bd = ((BigDecimal) rawVal).stripTrailingZeros();
                            String s = bd.scale() <= 0 ? bd.toBigInteger().toString() : bd.toPlainString();
                            ps.setString(index, s);
                            return;
                        }
                        if (rawVal instanceof Number || rawVal instanceof Boolean) {
                            ps.setString(index, String.valueOf(rawVal));
                            return;
                        }
                        break;
                    }
                    case TINYINT:
                    case SMALLINT:
                    case INT: {
                        if (rawVal instanceof Integer || rawVal instanceof Short || rawVal instanceof Byte) {
                            ps.setInt(index, ((Number) rawVal).intValue());
                            return;
                        }
                        if (rawVal instanceof Long) {
                            long lv = ((Long) rawVal).longValue();
                            if (lv >= Integer.MIN_VALUE && lv <= Integer.MAX_VALUE) {
                                ps.setInt(index, (int) lv);
                            } else {
                                ps.setLong(index, lv);
                            }
                            return;
                        }
                        if (rawVal instanceof BigDecimal) {
                            try {
                                ps.setInt(index, ((BigDecimal) rawVal).intValueExact());
                            } catch (ArithmeticException ex) {
                                ps.setBigDecimal(index, (BigDecimal) rawVal);
                            }
                            return;
                        }
                        if (rawVal instanceof String) {
                            String s = ((String) rawVal).trim();
                            if (!s.isEmpty()) {
                                try {
                                    ps.setInt(index, Integer.parseInt(s));
                                    return;
                                } catch (NumberFormatException ignored) {
                                    try {
                                        BigDecimal bd = new BigDecimal(s);
                                        try {
                                            ps.setInt(index, bd.intValueExact());
                                        } catch (ArithmeticException ae) {
                                            ps.setBigDecimal(index, bd);
                                        }
                                        return;
                                    } catch (NumberFormatException ignored2) {
                                    }
                                }
                            }
                        }
                        break;
                    }
                    case BIGINT: {
                        if (rawVal instanceof Long || rawVal instanceof Integer || rawVal instanceof Short || rawVal instanceof Byte) {
                            ps.setLong(index, ((Number) rawVal).longValue());
                            return;
                        }
                        if (rawVal instanceof BigDecimal) {
                            try {
                                ps.setLong(index, ((BigDecimal) rawVal).longValueExact());
                            } catch (ArithmeticException ex) {
                                ps.setBigDecimal(index, (BigDecimal) rawVal);
                            }
                            return;
                        }
                        if (rawVal instanceof String) {
                            String s = ((String) rawVal).trim();
                            if (!s.isEmpty()) {
                                try {
                                    ps.setLong(index, Long.parseLong(s));
                                    return;
                                } catch (NumberFormatException ignored) {
                                    try {
                                        BigDecimal bd = new BigDecimal(s);
                                        try {
                                            ps.setLong(index, bd.longValueExact());
                                        } catch (ArithmeticException ae) {
                                            ps.setBigDecimal(index, bd);
                                        }
                                        return;
                                    } catch (NumberFormatException ignored2) {
                                    }
                                }
                            }
                        }
                        break;
                    }
                    case DECIMAL: {
                        if (rawVal instanceof BigDecimal) {
                            ps.setBigDecimal(index, (BigDecimal) rawVal);
                            return;
                        }
                        if (rawVal instanceof Long || rawVal instanceof Integer || rawVal instanceof Short || rawVal instanceof Byte) {
                            ps.setBigDecimal(index, BigDecimal.valueOf(((Number) rawVal).longValue()));
                            return;
                        }
                        if (rawVal instanceof Number) {
                            try {
                                ps.setBigDecimal(index, new BigDecimal(String.valueOf(rawVal)));
                                return;
                            } catch (NumberFormatException ignored) {
                            }
                        }
                        if (rawVal instanceof String) {
                            String s = ((String) rawVal).trim();
                            if (!s.isEmpty()) {
                                try {
                                    ps.setBigDecimal(index, new BigDecimal(s));
                                    return;
                                } catch (NumberFormatException ignored) {
                                }
                            }
                        }
                        break;
                    }
                    case FLOAT:
                    case DOUBLE: {
                        if (rawVal instanceof Number) {
                            ps.setDouble(index, ((Number) rawVal).doubleValue());
                            return;
                        }
                        if (rawVal instanceof String) {
                            String s = ((String) rawVal).trim();
                            if (!s.isEmpty()) {
                                try {
                                    ps.setDouble(index, Double.parseDouble(s));
                                    return;
                                } catch (NumberFormatException ignored) {
                                }
                            }
                        }
                        break;
                    }
                    case BOOLEAN: {
                        if (rawVal instanceof Boolean) {
                            ps.setBoolean(index, ((Boolean) rawVal).booleanValue());
                            return;
                        }
                        if (rawVal instanceof String) {
                            String s = ((String) rawVal).trim().toLowerCase(Locale.ROOT);
                            if ("true".equals(s) || "1".equals(s)) {
                                ps.setBoolean(index, true);
                                return;
                            }
                            if ("false".equals(s) || "0".equals(s)) {
                                ps.setBoolean(index, false);
                                return;
                            }
                        }
                        break;
                    }
                    case DATE: {
                        if (rawVal instanceof Date) {
                            ps.setDate(index, (Date) rawVal);
                            return;
                        }
                        if (rawVal instanceof LocalDate) {
                            ps.setDate(index, Date.valueOf((LocalDate) rawVal));
                            return;
                        }
                        if (rawVal instanceof LocalDateTime) {
                            ps.setTimestamp(index, Timestamp.valueOf((LocalDateTime) rawVal));
                            return;
                        }
                        if (rawVal instanceof String) {
                            try {
                                LocalDateTime ldt = GenericTypeMapper.parseLocalDateTime(rawVal, null);
                                if (ldt != null) {
                                    ps.setTimestamp(index, Timestamp.valueOf(ldt));
                                    return;
                                }
                            } catch (Exception ignored) {
                            }
                        }
                        break;
                    }
                    case TIMESTAMP:
                    case TIMESTAMPTZ: {
                        if (rawVal instanceof Timestamp) {
                            ps.setTimestamp(index, (Timestamp) rawVal);
                            return;
                        }
                        if (rawVal instanceof LocalDateTime) {
                            ps.setTimestamp(index, Timestamp.valueOf((LocalDateTime) rawVal));
                            return;
                        }
                        if (rawVal instanceof LocalDate) {
                            ps.setTimestamp(index, Timestamp.valueOf(((LocalDate) rawVal).atStartOfDay()));
                            return;
                        }
                        if (rawVal instanceof java.util.Date) {
                            ps.setTimestamp(index, new Timestamp(((java.util.Date) rawVal).getTime()));
                            return;
                        }
                        if (rawVal instanceof String) {
                            try {
                                LocalDateTime ldt = GenericTypeMapper.parseLocalDateTime(rawVal, null);
                                if (ldt != null) {
                                    ps.setTimestamp(index, Timestamp.valueOf(ldt));
                                    return;
                                }
                            } catch (Exception ignored) {
                            }
                        }
                        break;
                    }
                    default:
                        break;
                }
            }
        }

        // Default JDBC-safe binding (handles java.time on older Oracle/DM8 drivers)
        if (rawVal instanceof LocalDateTime) {
            ps.setTimestamp(index, Timestamp.valueOf((LocalDateTime) rawVal));
        } else if (rawVal instanceof LocalDate) {
            ps.setDate(index, Date.valueOf((LocalDate) rawVal));
        } else if (rawVal instanceof LocalTime) {
            ps.setTime(index, Time.valueOf((LocalTime) rawVal));
        } else {
            ps.setObject(index, rawVal);
        }
    }

    private static CanonicalType resolveCanonicalType(ColumnMeta col) {
        if (col == null) {
            return null;
        }
        if (col.getCanonicalType() != null) {
            return col.getCanonicalType();
        }
        String nt = col.getNativeType() != null ? col.getNativeType().trim().toUpperCase(Locale.ROOT) : "";
        if (nt.isEmpty()) {
            return null;
        }
        if (nt.contains("CHAR") || nt.contains("CLOB") || nt.contains("TEXT") || "STRING".equals(nt)) {
            return CanonicalType.STRING;
        }
        if (nt.contains("BIGINT") || "INT8".equals(nt)) {
            return CanonicalType.BIGINT;
        }
        if (nt.contains("INT")) {
            return CanonicalType.INT;
        }
        if (nt.contains("DEC") || nt.contains("NUM") || nt.contains("MONEY")) {
            return CanonicalType.DECIMAL;
        }
        if (nt.contains("DOUBLE") || nt.contains("FLOAT") || nt.contains("REAL")) {
            return CanonicalType.DOUBLE;
        }
        if (nt.contains("TIMESTAMP") || "DATETIME".equals(nt)) {
            return CanonicalType.TIMESTAMP;
        }
        if ("DATE".equals(nt)) {
            return CanonicalType.DATE;
        }
        if (nt.contains("BOOL") || "BIT".equals(nt)) {
            return CanonicalType.BOOLEAN;
        }
        return null;
    }

    private static CaseInsensitiveRowMap readRowAsCaseInsensitiveMap(ResultSet rs,
                                                                     int startColIdx,
                                                                     int endColIdx,
                                                                     String queryLabel) throws SQLException {
        ResultSetMetaData rsmd = rs.getMetaData();
        int count = Math.max(0, endColIdx - startColIdx + 1);
        LinkedHashMap<String, Object> orderedEntries = new LinkedHashMap<String, Object>(Math.max(4, count * 2));
        for (int i = startColIdx; i <= endColIdx; i++) {
            String label = rsmd.getColumnLabel(i);
            if (label == null || label.trim().isEmpty()) {
                label = rsmd.getColumnName(i);
            }
            if (label == null || label.trim().isEmpty()) {
                label = "COL_" + i;
            }
            String cleanLabel = label.trim();
            if (cleanLabel.equalsIgnoreCase(KEY_COL_ALIAS)
                    || cleanLabel.equalsIgnoreCase(RN_COL_ALIAS)
                    || cleanLabel.equalsIgnoreCase(ORD_COL_ALIAS)
                    || cleanLabel.toUpperCase(Locale.ROOT).startsWith(KEY_COL_PREFIX)) {
                continue;
            }
            Object val = readCellSafely(rs, i, rsmd.getColumnType(i), queryLabel);
            orderedEntries.put(cleanLabel, val);
        }
        return new CaseInsensitiveRowMap(orderedEntries);
    }

    private static final class KeyMatchIndex {
        private final Map<String, List<PendingKey>> byExact = new HashMap<String, List<PendingKey>>();
        private final Map<String, List<PendingKey>> byRtrim = new HashMap<String, List<PendingKey>>();
        private final Map<String, List<PendingKey>> byNumeric = new HashMap<String, List<PendingKey>>();
        private final Map<String, List<PendingKey>> byNumericRawOnly = new HashMap<String, List<PendingKey>>();
        private final Map<String, List<PendingKey>> byTemporal = new HashMap<String, List<PendingKey>>();
        private final Map<String, List<PendingKey>> byLower;
        private final boolean caseInsensitiveFallback;

        KeyMatchIndex(List<PendingKey> keys, boolean caseInsensitiveFallback) {
            this.caseInsensitiveFallback = caseInsensitiveFallback;
            this.byLower = caseInsensitiveFallback ? new HashMap<String, List<PendingKey>>() : null;
            for (int i = 0; i < keys.size(); i++) {
                PendingKey pk = keys.get(i);
                Object rk = pk.rawKey;
                String exact = canonicalSingleKey(rk);
                addToMap(byExact, exact, pk);
                if (rk instanceof String) {
                    String s = (String) rk;
                    String rt = rtrim(s);
                    addToMap(byRtrim, rt, pk);
                    String num = tryCanonicalNumericString(s);
                    if (num != null) {
                        addToMap(byNumeric, num, pk);
                    }
                    String tm = tryCanonicalTemporalString(s);
                    if (tm != null) {
                        addToMap(byTemporal, tm, pk);
                    }
                    if (caseInsensitiveFallback) {
                        addToMap(byLower, rt.toLowerCase(Locale.ROOT), pk);
                    }
                } else if (rk instanceof Number) {
                    addToMap(byNumeric, exact, pk);
                    addToMap(byNumericRawOnly, exact, pk);
                    addToMap(byRtrim, exact, pk);
                } else if (isTemporalValue(rk)) {
                    addToMap(byTemporal, exact, pk);
                }
            }
        }

        List<PendingKey> match(Object dbKey) {
            if (dbKey == null) {
                return null;
            }
            String exact = canonicalSingleKey(dbKey);
            List<PendingKey> primary = byExact.get(exact);

            if (dbKey instanceof Number) {
                // Union: byExact ∪ byNumeric ∪ byRtrim so equivalent siblings ("1", "01", " 1", 1L) all receive the row
                List<PendingKey> acc = primary;
                acc = unionKeys(acc, byNumeric.get(exact));
                acc = unionKeys(acc, byRtrim.get(exact));
                return acc;
            }
            if (dbKey instanceof String) {
                // Union: byExact ∪ byRtrim ∪ (mysqlCI ? byLower : empty) ∪ Number-only byNumericRawOnly
                // Never assigns String("01")'s row to String("001")!
                String s = (String) dbKey;
                String rt = rtrim(s);
                List<PendingKey> acc = primary;
                acc = unionKeys(acc, byRtrim.get(rt));
                if (caseInsensitiveFallback && byLower != null) {
                    acc = unionKeys(acc, byLower.get(rt.toLowerCase(Locale.ROOT)));
                }
                String num = tryCanonicalNumericString(s);
                if (num != null) {
                    acc = unionKeys(acc, byNumericRawOnly.get(num));
                }
                return acc;
            }
            if (isTemporalValue(dbKey)) {
                // Union: byExact ∪ byTemporal (matches Timestamp/Date/LocalDate/LocalDateTime and temporal strings)
                return unionKeys(primary, byTemporal.get(exact));
            }
            return primary;
        }

        private static List<PendingKey> unionKeys(List<PendingKey> acc, List<PendingKey> extra) {
            if (extra == null || extra.isEmpty()) {
                return acc;
            }
            if (acc == null || acc.isEmpty()) {
                return extra;
            }
            // Fast path: check if every element in extra is already present in acc (avoid copying!)
            boolean allPresent = true;
            for (int i = 0; i < extra.size(); i++) {
                if (!containsRef(acc, extra.get(i))) {
                    allPresent = false;
                    break;
                }
            }
            if (allPresent) {
                return acc;
            }
            List<PendingKey> merged = new ArrayList<PendingKey>(acc.size() + extra.size());
            merged.addAll(acc);
            for (int i = 0; i < extra.size(); i++) {
                PendingKey pk = extra.get(i);
                if (!containsRef(merged, pk)) {
                    merged.add(pk);
                }
            }
            return merged;
        }

        private static boolean containsRef(List<PendingKey> list, PendingKey target) {
            for (int i = 0; i < list.size(); i++) {
                if (list.get(i) == target) {
                    return true;
                }
            }
            return false;
        }

        private static void addToMap(Map<String, List<PendingKey>> map, String k, PendingKey pk) {
            List<PendingKey> list = map.get(k);
            if (list == null) {
                list = new ArrayList<PendingKey>(2);
                map.put(k, list);
            }
            list.add(pk);
        }
    }

    private static final class CompositeKeyMatchIndex {
        private final int keyCount;
        private final int pivotCol;
        private final boolean caseInsensitiveFallback;
        private final Map<String, List<PendingTuple>> byExact = new HashMap<String, List<PendingTuple>>();
        private final Map<String, List<PendingTuple>> byRtrim = new HashMap<String, List<PendingTuple>>();
        private final Map<String, List<PendingTuple>> byNumeric = new HashMap<String, List<PendingTuple>>();
        private final Map<String, List<PendingTuple>> byNumericRawOnly = new HashMap<String, List<PendingTuple>>();
        private final Map<String, List<PendingTuple>> byTemporal = new HashMap<String, List<PendingTuple>>();
        private final Map<String, List<PendingTuple>> byLower;

        CompositeKeyMatchIndex(List<PendingTuple> tuples, int keyCount, boolean caseInsensitiveFallback) {
            this.keyCount = keyCount;
            this.caseInsensitiveFallback = caseInsensitiveFallback;
            this.byLower = caseInsensitiveFallback ? new HashMap<String, List<PendingTuple>>() : null;

            // Choose highest-cardinality column as pivot for O(1) candidate lookup
            int bestCol = 0;
            int bestDistinct = -1;
            Set<String> seen = new HashSet<String>(Math.max(16, tuples.size() * 2));
            for (int c = 0; c < keyCount; c++) {
                seen.clear();
                for (int i = 0; i < tuples.size(); i++) {
                    seen.add(canonicalSingleKey(tuples.get(i).rawKeys[c]));
                }
                if (seen.size() > bestDistinct) {
                    bestDistinct = seen.size();
                    bestCol = c;
                    if (bestDistinct == tuples.size()) {
                        break;
                    }
                }
            }
            this.pivotCol = bestCol;

            for (int i = 0; i < tuples.size(); i++) {
                PendingTuple pt = tuples.get(i);
                Object rk = pt.rawKeys[pivotCol];
                String exact = canonicalSingleKey(rk);
                addTupleToMap(byExact, exact, pt);
                if (rk instanceof String) {
                    String s = (String) rk;
                    String rt = rtrim(s);
                    addTupleToMap(byRtrim, rt, pt);
                    String num = tryCanonicalNumericString(s);
                    if (num != null) {
                        addTupleToMap(byNumeric, num, pt);
                    }
                    String tm = tryCanonicalTemporalString(s);
                    if (tm != null) {
                        addTupleToMap(byTemporal, tm, pt);
                    }
                    if (caseInsensitiveFallback) {
                        addTupleToMap(byLower, rt.toLowerCase(Locale.ROOT), pt);
                    }
                } else if (rk instanceof Number) {
                    addTupleToMap(byNumeric, exact, pt);
                    addTupleToMap(byNumericRawOnly, exact, pt);
                    addTupleToMap(byRtrim, exact, pt);
                } else if (isTemporalValue(rk)) {
                    addTupleToMap(byTemporal, exact, pt);
                }
            }
        }

        List<PendingTuple> match(Object[] dbKeys) {
            if (dbKeys == null || dbKeys.length != keyCount) {
                return null;
            }
            List<PendingTuple> candidates = matchPivot(dbKeys[pivotCol]);
            if (candidates == null || candidates.isEmpty()) {
                return null;
            }
            if (candidates.size() == 1) {
                PendingTuple only = candidates.get(0);
                return otherColumnsMatch(dbKeys, only.rawKeys) ? candidates : null;
            }
            List<PendingTuple> matched = null;
            for (int i = 0; i < candidates.size(); i++) {
                PendingTuple pt = candidates.get(i);
                if (otherColumnsMatch(dbKeys, pt.rawKeys)) {
                    if (matched == null) {
                        matched = new ArrayList<PendingTuple>(2);
                    }
                    matched.add(pt);
                }
            }
            return matched;
        }

        private boolean otherColumnsMatch(Object[] dbKeys, Object[] pendingKeys) {
            for (int c = 0; c < keyCount; c++) {
                if (c == pivotCol) {
                    continue;
                }
                if (!singleValueMatches(dbKeys[c], pendingKeys[c], caseInsensitiveFallback)) {
                    return false;
                }
            }
            return true;
        }

        private List<PendingTuple> matchPivot(Object dbKey) {
            if (dbKey == null) {
                return null;
            }
            String exact = canonicalSingleKey(dbKey);
            List<PendingTuple> primary = byExact.get(exact);
            if (dbKey instanceof Number) {
                List<PendingTuple> acc = primary;
                acc = unionTuples(acc, byNumeric.get(exact));
                acc = unionTuples(acc, byRtrim.get(exact));
                return acc;
            }
            if (dbKey instanceof String) {
                String s = (String) dbKey;
                String rt = rtrim(s);
                List<PendingTuple> acc = primary;
                acc = unionTuples(acc, byRtrim.get(rt));
                if (caseInsensitiveFallback && byLower != null) {
                    acc = unionTuples(acc, byLower.get(rt.toLowerCase(Locale.ROOT)));
                }
                String num = tryCanonicalNumericString(s);
                if (num != null) {
                    acc = unionTuples(acc, byNumericRawOnly.get(num));
                }
                return acc;
            }
            if (isTemporalValue(dbKey)) {
                return unionTuples(primary, byTemporal.get(exact));
            }
            return primary;
        }

        private static List<PendingTuple> unionTuples(List<PendingTuple> acc, List<PendingTuple> extra) {
            if (extra == null || extra.isEmpty()) {
                return acc;
            }
            if (acc == null || acc.isEmpty()) {
                return extra;
            }
            boolean allPresent = true;
            for (int i = 0; i < extra.size(); i++) {
                if (!containsTupleRef(acc, extra.get(i))) {
                    allPresent = false;
                    break;
                }
            }
            if (allPresent) {
                return acc;
            }
            List<PendingTuple> merged = new ArrayList<PendingTuple>(acc.size() + extra.size());
            merged.addAll(acc);
            for (int i = 0; i < extra.size(); i++) {
                PendingTuple pt = extra.get(i);
                if (!containsTupleRef(merged, pt)) {
                    merged.add(pt);
                }
            }
            return merged;
        }

        private static boolean containsTupleRef(List<PendingTuple> list, PendingTuple target) {
            for (int i = 0; i < list.size(); i++) {
                if (list.get(i) == target) {
                    return true;
                }
            }
            return false;
        }

        private static void addTupleToMap(Map<String, List<PendingTuple>> map, String k, PendingTuple pt) {
            List<PendingTuple> list = map.get(k);
            if (list == null) {
                list = new ArrayList<PendingTuple>(2);
                map.put(k, list);
            }
            list.add(pt);
        }

        private static boolean singleValueMatches(Object dbVal, Object pendingVal, boolean ci) {
            if (dbVal == null || pendingVal == null) {
                return false;
            }
            if (dbVal instanceof Number) {
                String dbCanon = canonicalSingleKey(dbVal);
                if (pendingVal instanceof Number) {
                    return dbCanon.equals(canonicalSingleKey(pendingVal));
                }
                if (pendingVal instanceof String) {
                    String ps = (String) pendingVal;
                    if (dbCanon.equals(ps) || dbCanon.equals(rtrim(ps))) {
                        return true;
                    }
                    String pNum = tryCanonicalNumericString(ps);
                    return pNum != null && dbCanon.equals(pNum);
                }
                return dbCanon.equals(canonicalSingleKey(pendingVal));
            }
            if (dbVal instanceof String) {
                String ds = (String) dbVal;
                String drt = rtrim(ds);
                if (pendingVal instanceof String) {
                    String ps = (String) pendingVal;
                    if (ds.equals(ps)) {
                        return true;
                    }
                    String prt = rtrim(ps);
                    if (drt.equals(prt)) {
                        return true;
                    }
                    return ci && drt.equalsIgnoreCase(prt);
                }
                if (pendingVal instanceof Number) {
                    String dNum = tryCanonicalNumericString(ds);
                    return dNum != null && dNum.equals(canonicalSingleKey(pendingVal));
                }
                return drt.equals(rtrim(canonicalSingleKey(pendingVal)));
            }
            if (isTemporalValue(dbVal)) {
                String dbCanon = canonicalSingleKey(dbVal);
                if (isTemporalValue(pendingVal)) {
                    return dbCanon.equals(canonicalSingleKey(pendingVal));
                }
                if (pendingVal instanceof String) {
                    String pTm = tryCanonicalTemporalString((String) pendingVal);
                    return pTm != null && dbCanon.equals(pTm);
                }
                return dbCanon.equals(canonicalSingleKey(pendingVal));
            }
            return canonicalSingleKey(dbVal).equals(canonicalSingleKey(pendingVal));
        }
    }

    static boolean isTemporalValue(Object v) {
        return v instanceof Timestamp || v instanceof Date || v instanceof Time
                || v instanceof java.util.Date
                || v instanceof LocalDateTime || v instanceof LocalDate || v instanceof LocalTime;
    }

    private static LocalDateTime toLocalDateTimeOrNull(Object v) {
        if (v instanceof LocalDateTime) {
            return (LocalDateTime) v;
        }
        if (v instanceof LocalDate) {
            return ((LocalDate) v).atStartOfDay();
        }
        if (v instanceof Timestamp) {
            return ((Timestamp) v).toLocalDateTime();
        }
        if (v instanceof Date) {
            return ((Date) v).toLocalDate().atStartOfDay();
        }
        if (v instanceof java.util.Date && !(v instanceof Time)) {
            return new Timestamp(((java.util.Date) v).getTime()).toLocalDateTime();
        }
        return null;
    }

    private static String formatCanonicalLocalDateTime(LocalDateTime ldt) {
        StringBuilder sb = new StringBuilder(32);
        sb.append("TM:");
        appendZeroPadded(sb, ldt.getYear(), 4);
        sb.append('-');
        appendZeroPadded(sb, ldt.getMonthValue(), 2);
        sb.append('-');
        appendZeroPadded(sb, ldt.getDayOfMonth(), 2);
        sb.append(' ');
        appendZeroPadded(sb, ldt.getHour(), 2);
        sb.append(':');
        appendZeroPadded(sb, ldt.getMinute(), 2);
        sb.append(':');
        appendZeroPadded(sb, ldt.getSecond(), 2);
        int nano = ldt.getNano();
        if (nano != 0) {
            sb.append('.');
            String frac = String.format(Locale.ROOT, "%09d", Integer.valueOf(nano));
            int end = frac.length();
            while (end > 1 && frac.charAt(end - 1) == '0') {
                end--;
            }
            sb.append(frac, 0, end);
        }
        return sb.toString();
    }

    private static String formatCanonicalLocalTime(LocalTime lt) {
        StringBuilder sb = new StringBuilder(20);
        sb.append("TIME:");
        appendZeroPadded(sb, lt.getHour(), 2);
        sb.append(':');
        appendZeroPadded(sb, lt.getMinute(), 2);
        sb.append(':');
        appendZeroPadded(sb, lt.getSecond(), 2);
        int nano = lt.getNano();
        if (nano != 0) {
            sb.append('.');
            String frac = String.format(Locale.ROOT, "%09d", Integer.valueOf(nano));
            int end = frac.length();
            while (end > 1 && frac.charAt(end - 1) == '0') {
                end--;
            }
            sb.append(frac, 0, end);
        }
        return sb.toString();
    }

    private static void appendZeroPadded(StringBuilder sb, int value, int width) {
        String s = Integer.toString(value);
        for (int i = s.length(); i < width; i++) {
            sb.append('0');
        }
        sb.append(s);
    }

    static String canonicalSingleKey(Object v) {
        if (v == null) {
            return "";
        }
        if (v instanceof String) {
            return (String) v;
        }
        if (v instanceof Long || v instanceof Integer || v instanceof Short || v instanceof Byte || v instanceof BigInteger) {
            return v.toString();
        }
        if (v instanceof BigDecimal) {
            BigDecimal bd = (BigDecimal) v;
            if (bd.compareTo(BigDecimal.ZERO) == 0) {
                return "0";
            }
            BigDecimal stripped = bd.stripTrailingZeros();
            return stripped.scale() <= 0 ? stripped.toBigInteger().toString() : stripped.toPlainString();
        }
        if (v instanceof Double || v instanceof Float) {
            double d = ((Number) v).doubleValue();
            if (!Double.isNaN(d) && !Double.isInfinite(d)) {
                BigDecimal bd = BigDecimal.valueOf(d).stripTrailingZeros();
                return bd.compareTo(BigDecimal.ZERO) == 0 ? "0" : bd.toPlainString();
            }
        }
        LocalDateTime ldt = toLocalDateTimeOrNull(v);
        if (ldt != null) {
            return formatCanonicalLocalDateTime(ldt);
        }
        if (v instanceof LocalTime) {
            return formatCanonicalLocalTime((LocalTime) v);
        }
        if (v instanceof Time) {
            return formatCanonicalLocalTime(((Time) v).toLocalTime());
        }
        return String.valueOf(v);
    }

    static String buildCompositeKey(Object[] keys, boolean trimStrings, boolean lowerStrings) {
        StringBuilder sb = new StringBuilder(keys.length * 16);
        for (int i = 0; i < keys.length; i++) {
            if (keys[i] == null) {
                return null;
            }
            if (i > 0) {
                sb.append(COMPOSITE_KEY_SEP);
            }
            String part = canonicalSingleKey(keys[i]);
            if (trimStrings && keys[i] instanceof String) {
                part = rtrim(part);
            }
            if (lowerStrings) {
                part = part.toLowerCase(Locale.ROOT);
            }
            sb.append(part);
        }
        return sb.toString();
    }

    static String buildAlignedCompositeKey(Object[] keys,
                                           boolean[] keyPartNumeric,
                                           boolean[] keyPartTemporal,
                                           boolean lowerStrings) {
        StringBuilder sb = new StringBuilder(keys.length * 16);
        for (int i = 0; i < keys.length; i++) {
            Object k = keys[i];
            if (k == null) {
                return null;
            }
            if (i > 0) {
                sb.append(COMPOSITE_KEY_SEP);
            }
            String part;
            if (k instanceof String) {
                String s = (String) k;
                if (i < keyPartNumeric.length && keyPartNumeric[i]) {
                    String num = tryCanonicalNumericString(s);
                    part = num != null ? num : rtrim(s);
                } else if (i < keyPartTemporal.length && keyPartTemporal[i]) {
                    String tm = tryCanonicalTemporalString(s);
                    part = tm != null ? tm : rtrim(s);
                } else {
                    part = rtrim(s);
                }
            } else {
                part = canonicalSingleKey(k);
            }
            if (lowerStrings) {
                part = part.toLowerCase(Locale.ROOT);
            }
            sb.append(part);
        }
        return sb.toString();
    }

    static String rtrim(String s) {
        int end = s.length();
        while (end > 0 && s.charAt(end - 1) <= ' ') {
            end--;
        }
        return end == s.length() ? s : s.substring(0, end);
    }

    static String tryCanonicalNumericString(String s) {
        if (s == null) {
            return null;
        }
        String t = s.trim();
        if (t.isEmpty() || t.length() > 64) {
            return null;
        }
        char c0 = t.charAt(0);
        if (!((c0 >= '0' && c0 <= '9') || c0 == '-' || c0 == '+')) {
            return null;
        }
        try {
            BigDecimal bd = new BigDecimal(t);
            if (bd.compareTo(BigDecimal.ZERO) == 0) {
                return "0";
            }
            BigDecimal stripped = bd.stripTrailingZeros();
            return stripped.scale() <= 0 ? stripped.toBigInteger().toString() : stripped.toPlainString();
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    static String tryCanonicalTemporalString(String s) {
        if (s == null) {
            return null;
        }
        String t = s.trim();
        if (t.length() < 8 || t.length() > 35) {
            return null;
        }
        char c0 = t.charAt(0);
        if (c0 < '0' || c0 > '9') {
            return null;
        }
        if (t.charAt(4) != '-' && t.charAt(4) != '/') {
            return null;
        }
        try {
            LocalDateTime ldt = GenericTypeMapper.parseLocalDateTime(t, null);
            return ldt != null ? formatCanonicalLocalDateTime(ldt) : null;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static boolean constValuesEqual(Object expected, Object actual) {
        if (expected == actual) {
            return true;
        }
        if (expected == null || actual == null) {
            return false;
        }
        if (expected instanceof Number && actual instanceof Number) {
            return canonicalSingleKey(expected).equals(canonicalSingleKey(actual));
        }
        return expected.equals(actual) || String.valueOf(expected).equals(String.valueOf(actual));
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    static boolean isBetterOrderValue(Object newOrd, Object curOrd, boolean desc) {
        if (newOrd == null) {
            return false;
        }
        if (curOrd == null) {
            return true;
        }
        int cmp;
        LocalDateTime ldt1 = toLocalDateTimeOrNull(newOrd);
        LocalDateTime ldt2 = toLocalDateTimeOrNull(curOrd);
        if (newOrd instanceof Number && curOrd instanceof Number) {
            BigDecimal b1 = toComparableBigDecimal((Number) newOrd);
            BigDecimal b2 = toComparableBigDecimal((Number) curOrd);
            cmp = b1.compareTo(b2);
        } else if (ldt1 != null && ldt2 != null) {
            cmp = ldt1.compareTo(ldt2);
        } else if (newOrd.getClass() == curOrd.getClass() && newOrd instanceof Comparable) {
            cmp = ((Comparable) newOrd).compareTo(curOrd);
        } else {
            cmp = String.valueOf(newOrd).compareTo(String.valueOf(curOrd));
        }
        return desc ? (cmp > 0) : (cmp < 0);
    }

    private static BigDecimal toComparableBigDecimal(Number n) {
        if (n instanceof BigDecimal) {
            return (BigDecimal) n;
        }
        if (n instanceof BigInteger) {
            return new BigDecimal((BigInteger) n);
        }
        if (n instanceof Long || n instanceof Integer || n instanceof Short || n instanceof Byte) {
            return BigDecimal.valueOf(n.longValue());
        }
        return new BigDecimal(String.valueOf(n));
    }

    /**
     * Scans SQL outside string literals and comments to determine if any table reference lacks a schema qualifier.
     */
    static boolean analyzeNeedsSessionSchema(String sql) {
        if (sql == null || sql.isEmpty()) {
            return false;
        }
        List<String> tokens = tokenizeSimpleSql(sql);
        if (tokens.isEmpty()) {
            return false;
        }
        // Collect CTE names if WITH clause exists
        Set<String> cteNames = new HashSet<String>();
        if ("WITH".equalsIgnoreCase(tokens.get(0))) {
            int depth = 0;
            for (int i = 1; i < tokens.size(); i++) {
                String tok = tokens.get(i);
                if ("(".equals(tok)) {
                    depth++;
                } else if (")".equals(tok)) {
                    depth = Math.max(0, depth - 1);
                } else if (depth == 0) {
                    if ("SELECT".equalsIgnoreCase(tok)) {
                        break;
                    }
                    if (i + 1 < tokens.size() && "AS".equalsIgnoreCase(tokens.get(i + 1))) {
                        cteNames.add(unquoteSqlIdent(tok).toLowerCase(Locale.ROOT));
                    }
                }
            }
        }

        boolean expectingTable = false;
        for (int i = 0; i < tokens.size(); i++) {
            String tok = tokens.get(i);
            if ("FROM".equalsIgnoreCase(tok) || "JOIN".equalsIgnoreCase(tok)) {
                expectingTable = true;
                continue;
            }
            if (!expectingTable) {
                continue;
            }
            if ("(".equals(tok)) {
                expectingTable = false;
                continue;
            }
            if ("LATERAL".equalsIgnoreCase(tok) || "ONLY".equalsIgnoreCase(tok)) {
                continue;
            }
            // Identifier token representing table or schema
            if (isSqlIdentToken(tok)) {
                if (i + 2 < tokens.size() && ".".equals(tokens.get(i + 1)) && isSqlIdentToken(tokens.get(i + 2))) {
                    // Schema-qualified: schema.table
                    i += 2;
                } else {
                    String clean = unquoteSqlIdent(tok);
                    if (!"DUAL".equalsIgnoreCase(clean) && !cteNames.contains(clean.toLowerCase(Locale.ROOT))) {
                        return true;
                    }
                }
                // Check for optional alias and comma-separated FROM tables (FROM t1 a, t2 b)
                int next = i + 1;
                if (next < tokens.size() && "AS".equalsIgnoreCase(tokens.get(next))) {
                    next += 2;
                } else if (next < tokens.size() && isSqlIdentToken(tokens.get(next)) && !isSqlClauseKeyword(tokens.get(next))) {
                    next += 1;
                }
                if (next < tokens.size() && ",".equals(tokens.get(next))) {
                    i = next;
                    expectingTable = true;
                } else {
                    expectingTable = false;
                }
            } else {
                expectingTable = false;
            }
        }
        return false;
    }

    /**
     * Checks if SQL starts with a CTE (WITH) or already includes a top-level LIMIT / FETCH / ROWNUM / TOP clause.
     */
    static boolean analyzeHasTopLevelLimitOrCte(String sql) {
        List<String> tokens = tokenizeSimpleSql(sql);
        if (tokens.isEmpty()) {
            return true;
        }
        if ("WITH".equalsIgnoreCase(tokens.get(0))) {
            return true;
        }
        int depth = 0;
        for (int i = 0; i < tokens.size(); i++) {
            String tok = tokens.get(i);
            if ("(".equals(tok)) {
                depth++;
                continue;
            }
            if (")".equals(tok)) {
                depth = Math.max(0, depth - 1);
                continue;
            }
            if (depth != 0) {
                continue;
            }
            if ("LIMIT".equalsIgnoreCase(tok) || "ROWNUM".equalsIgnoreCase(tok)) {
                return true;
            }
            if ("FETCH".equalsIgnoreCase(tok) && i + 1 < tokens.size()) {
                String nxt = tokens.get(i + 1);
                if ("FIRST".equalsIgnoreCase(nxt) || "NEXT".equalsIgnoreCase(nxt)) {
                    return true;
                }
            }
            if ("TOP".equalsIgnoreCase(tok) && i > 0) {
                String prev = tokens.get(i - 1);
                if ("SELECT".equalsIgnoreCase(prev) || "DISTINCT".equalsIgnoreCase(prev)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static List<String> tokenizeSimpleSql(String sql) {
        List<String> out = new ArrayList<String>(32);
        int len = sql.length();
        int i = 0;
        while (i < len) {
            char c = sql.charAt(i);
            if (Character.isWhitespace(c)) {
                i++;
                continue;
            }
            if (c == '-' && i + 1 < len && sql.charAt(i + 1) == '-') {
                i += 2;
                while (i < len && sql.charAt(i) != '\n' && sql.charAt(i) != '\r') i++;
                continue;
            }
            if (c == '/' && i + 1 < len && sql.charAt(i + 1) == '*') {
                i += 2;
                while (i + 1 < len && !(sql.charAt(i) == '*' && sql.charAt(i + 1) == '/')) i++;
                i = Math.min(len, i + 2);
                continue;
            }
            if (c == '\'') {
                i++;
                while (i < len) {
                    if (sql.charAt(i) == '\'') {
                        if (i + 1 < len && sql.charAt(i + 1) == '\'') {
                            i += 2;
                            continue;
                        }
                        i++;
                        break;
                    }
                    i++;
                }
                out.add("''");
                continue;
            }
            if (c == '"' || c == '`') {
                char q = c;
                int start = i++;
                while (i < len) {
                    if (sql.charAt(i) == q) {
                        if (i + 1 < len && sql.charAt(i + 1) == q) {
                            i += 2;
                            continue;
                        }
                        i++;
                        break;
                    }
                    i++;
                }
                out.add(sql.substring(start, i));
                continue;
            }
            if (c == '(' || c == ')' || c == ',' || c == '.' || c == '*') {
                out.add(String.valueOf(c));
                i++;
                continue;
            }
            if (Character.isLetterOrDigit(c) || c == '_' || c == '$') {
                int start = i++;
                while (i < len && (Character.isLetterOrDigit(sql.charAt(i)) || sql.charAt(i) == '_' || sql.charAt(i) == '$')) {
                    i++;
                }
                out.add(sql.substring(start, i));
                continue;
            }
            out.add(String.valueOf(c));
            i++;
        }
        return out;
    }

    private static String stripSqlLiteralsAndComments(String sql) {
        StringBuilder sb = new StringBuilder(sql.length());
        int len = sql.length();
        int i = 0;
        while (i < len) {
            char c = sql.charAt(i);
            if (c == '-' && i + 1 < len && sql.charAt(i + 1) == '-') {
                i += 2;
                while (i < len && sql.charAt(i) != '\n' && sql.charAt(i) != '\r') i++;
                sb.append(' ');
                continue;
            }
            if (c == '/' && i + 1 < len && sql.charAt(i + 1) == '*') {
                i += 2;
                while (i + 1 < len && !(sql.charAt(i) == '*' && sql.charAt(i + 1) == '/')) i++;
                i = Math.min(len, i + 2);
                sb.append(' ');
                continue;
            }
            if (c == '\'') {
                i++;
                while (i < len) {
                    if (sql.charAt(i) == '\'') {
                        if (i + 1 < len && sql.charAt(i + 1) == '\'') {
                            i += 2;
                            continue;
                        }
                        i++;
                        break;
                    }
                    i++;
                }
                sb.append(" '' ");
                continue;
            }
            sb.append(c);
            i++;
        }
        return sb.toString();
    }

    private static boolean isSqlIdentToken(String tok) {
        if (tok == null || tok.isEmpty()) {
            return false;
        }
        char c0 = tok.charAt(0);
        return c0 == '"' || c0 == '`' || Character.isLetter(c0) || c0 == '_';
    }

    private static boolean isSqlClauseKeyword(String tok) {
        if (tok == null) return false;
        String u = tok.toUpperCase(Locale.ROOT);
        return "WHERE".equals(u) || "JOIN".equals(u) || "LEFT".equals(u) || "RIGHT".equals(u)
                || "INNER".equals(u) || "OUTER".equals(u) || "FULL".equals(u) || "CROSS".equals(u)
                || "ON".equals(u) || "GROUP".equals(u) || "ORDER".equals(u) || "HAVING".equals(u)
                || "UNION".equals(u) || "LIMIT".equals(u) || "FETCH".equals(u) || "OFFSET".equals(u)
                || "SET".equals(u) || "FOR".equals(u);
    }

    private static String unquoteSqlIdent(String raw) {
        if (raw == null) return "";
        String t = raw.trim();
        if (t.length() >= 2) {
            char first = t.charAt(0);
            char last = t.charAt(t.length() - 1);
            if ((first == '"' && last == '"') || (first == '`' && last == '`')) {
                String q = String.valueOf(first);
                return t.substring(1, t.length() - 1).replace(q + q, q);
            }
        }
        return t;
    }

    private static String formatMs(double ms) {
        if (ms == Math.floor(ms)) {
            return String.valueOf((long) ms);
        }
        return String.format(Locale.ROOT, "%.1f", ms);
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

    private static boolean isMissingTableError(Throwable e) {
        Throwable cur = e;
        while (cur != null) {
            String msg = cur.getMessage();
            if (msg != null) {
                String low = msg.toLowerCase(Locale.ROOT);
                if (low.contains("ora-00942")
                        || low.contains("table") && (low.contains("not found") || low.contains("does not exist") || low.contains("doesn't exist"))
                        || low.contains("relation") && low.contains("does not exist")
                        || low.contains("表或视图不存在") || low.contains("无效的表或视图名")) {
                    return true;
                }
            }
            cur = cur.getCause();
        }
        return false;
    }

    private static boolean isTransientOrConnectionError(Throwable e) {
        Throwable cur = e;
        while (cur != null) {
            if (cur instanceof SQLTimeoutException
                    || cur instanceof SQLTransientException
                    || cur instanceof SQLRecoverableException
                    || cur instanceof SQLNonTransientConnectionException
                    || cur instanceof SocketTimeoutException
                    || cur instanceof ConnectException
                    || cur instanceof TimeoutException
                    || cur instanceof InterruptedException) {
                return true;
            }
            if (cur instanceof SQLException) {
                String state = ((SQLException) cur).getSQLState();
                if (state != null && (state.startsWith("08") || state.startsWith("40") || state.startsWith("57") || state.startsWith("HYT"))) {
                    return true;
                }
            }
            String msg = cur.getMessage();
            if (msg != null) {
                String low = msg.toLowerCase(Locale.ROOT);
                if (low.contains("timeout") || low.contains("timed out") || low.contains("connection is not available")
                        || low.contains("connection closed") || low.contains("connection reset")
                        || low.contains("broken pipe") || low.contains("ora-01013") || low.contains("cancel")
                        || low.contains("lock wait") || low.contains("deadlock") || low.contains("超时")) {
                    return true;
                }
            }
            cur = cur.getCause();
        }
        return false;
    }

    /**
     * Returns true ONLY for non-transient SQL syntax / unsupported-feature / ambiguous-column errors
     * where permanently downgrading wrapLimit or batch IN SQL is warranted.
     */
    private static boolean isPermanentSyntaxOrFeatureError(Throwable e) {
        if (e == null || isTransientOrConnectionError(e)) {
            return false;
        }
        Throwable cur = e;
        while (cur != null) {
            if (cur instanceof SQLException) {
                String sqlState = ((SQLException) cur).getSQLState();
                if (sqlState != null && (sqlState.startsWith("42") || sqlState.startsWith("0A") || sqlState.startsWith("37"))) {
                    return true;
                }
            }
            String msg = cur.getMessage();
            if (msg != null) {
                String low = msg.toLowerCase(Locale.ROOT);
                if (low.contains("syntax error") || low.contains("ora-00900") || low.contains("ora-00904")
                        || low.contains("ora-00907") || low.contains("ora-00911") || low.contains("ora-00918")
                        || low.contains("ora-00923") || low.contains("ora-00933") || low.contains("ora-00936")
                        || low.contains("duplicate column") || low.contains("ambiguous")
                        || low.contains("row_number") || low.contains("window function")
                        || low.contains("not supported") || low.contains("unsupported")
                        || low.contains("语法错误") || low.contains("不支持")
                        || low.contains("列名重复") || low.contains("未明确定义列")) {
                    return true;
                }
            }
            cur = cur.getCause();
        }
        return false;
    }

    private static boolean isMissingTableOrColumnError(Throwable e) {
        if (isMissingTableError(e)) {
            return true;
        }
        Throwable cur = e;
        while (cur != null) {
            String msg = cur.getMessage();
            if (msg != null) {
                String low = msg.toLowerCase(Locale.ROOT);
                if (low.contains("ora-00904") || low.contains("unknown column")
                        || (low.contains("column") && (low.contains("not found") || low.contains("does not exist")))
                        || low.contains("无效的标识符") || low.contains("对象不存在")) {
                    return true;
                }
            }
            cur = cur.getCause();
        }
        return false;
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

    static String buildDbLookupCacheKey(String table, String lookupCol, String returnCol, Object keyVal) {
        return "TBL|" + table + "|" + lookupCol + "|" + returnCol + "|" + keyVal;
    }

    static String buildSqlCacheKey(String sql, Object[] params) {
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
                } else if (p instanceof Long || p instanceof Integer || p instanceof Short || p instanceof Byte) {
                    sb.append("INT:").append(((Number) p).longValue());
                } else if (p instanceof BigDecimal) {
                    sb.append("DEC:").append(canonicalSingleKey(p));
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
            return rs.getTimestamp(index);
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
