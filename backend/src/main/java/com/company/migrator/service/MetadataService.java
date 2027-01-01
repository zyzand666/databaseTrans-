package com.company.migrator.service;

import com.company.migrator.common.BizException;
import com.company.migrator.common.ErrorCode;
import com.company.migrator.datasource.DynamicDataSourceManager;
import com.company.migrator.entity.MigDatasource;
import com.company.migrator.entity.MigProject;
import com.company.migrator.mapper.MigProjectMapper;
import com.company.migrator.spi.DbDialect;
import com.company.migrator.spi.DialectRegistry;
import com.company.migrator.spi.impl.mysql.MySqlDialect;
import com.company.migrator.spi.impl.opengauss.OpenGaussDialect;
import com.company.migrator.spi.model.CanonicalType;
import com.company.migrator.spi.model.ColumnMeta;
import com.company.migrator.spi.model.TableMeta;
import com.company.migrator.spi.model.TableSummary;
import java.math.BigDecimal;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLNonTransientConnectionException;
import java.sql.SQLTimeoutException;
import java.sql.SQLTransientConnectionException;
import java.sql.Types;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import lombok.Data;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

@Service
public class MetadataService {
    private static final Logger log = LoggerFactory.getLogger(MetadataService.class);
    private static final long CACHE_TTL_MS = 900_000L; // 15 minutes TTL (explicit refresh buttons always bypass cache)
    private static final long NEGATIVE_CACHE_TTL_MS = 180_000L; // 3 minutes negative cache for absent tables in batch inspect
    private static final long UNREACHABLE_DS_TTL_MS = 30_000L; // 30 seconds negative cache for unreachable datasources
    private static final Object MISSING_TABLE_SENTINEL = new Object();
    private static final int MAX_CACHE_ENTRIES = 8000;
    private static final int IN_CLAUSE_CHUNK = 500;
    private static final int SCHEMA_FULL_SCAN_THRESHOLD = 50;
    static final Pattern PG_TYPE_MOD_PATTERN = Pattern.compile(
            "\\(\\s*(\\d+)(?:\\s*,\\s*(\\d+)|\\s+(CHAR|BYTE))?\\s*\\)",
            Pattern.CASE_INSENSITIVE);

    private enum BatchInspectOutcome {
        SUCCESS,
        CATALOG_FALLBACK,
        CONNECTION_FAILED
    }

    private static final class UnreachableDsEntry {
        final long expireAt;
        final String message;
        final LocalDateTime recordedLastTestTime;
        final LocalDateTime recordedUpdatedAt;

        UnreachableDsEntry(long expireAt, String message, LocalDateTime recordedLastTestTime, LocalDateTime recordedUpdatedAt) {
            this.expireAt = expireAt;
            this.message = message;
            this.recordedLastTestTime = recordedLastTestTime;
            this.recordedUpdatedAt = recordedUpdatedAt;
        }
    }

    private final DatasourceService datasourceService;
    private final MigProjectMapper projectMapper;
    private final DynamicDataSourceManager dsManager;
    private final DialectRegistry dialectRegistry;
    private final Map<String, CacheEntry<?>> cache = new ConcurrentHashMap<String, CacheEntry<?>>();
    private final Map<Long, UnreachableDsEntry> unreachableDsCache = new ConcurrentHashMap<Long, UnreachableDsEntry>();
    private final Map<String, Object> keyLocks = new ConcurrentHashMap<String, Object>();
    private final AtomicLong cacheEpoch = new AtomicLong(0L);

    @Autowired(required = false)
    @Qualifier("controlPlaneIoExecutor")
    private ExecutorService sharedIoExecutor;

    public MetadataService(DatasourceService datasourceService, MigProjectMapper projectMapper,
                           DynamicDataSourceManager dsManager, DialectRegistry dialectRegistry) {
        this.datasourceService = datasourceService;
        this.projectMapper = projectMapper;
        this.dsManager = dsManager;
        this.dialectRegistry = dialectRegistry;
    }

    public void clearUnreachableDsCache(Long dsId) {
        if (dsId != null) {
            unreachableDsCache.remove(dsId);
        }
    }

    private UnreachableDsEntry getActiveUnreachable(MigDatasource ds) {
        if (ds == null || ds.getId() == null) {
            return null;
        }
        UnreachableDsEntry entry = unreachableDsCache.get(ds.getId());
        if (entry == null) {
            return null;
        }
        if (entry.expireAt <= System.currentTimeMillis()) {
            unreachableDsCache.remove(ds.getId(), entry);
            return null;
        }
        boolean testedSuccessAfter = "SUCCESS".equalsIgnoreCase(ds.getLastTestStatus())
                && ds.getLastTestTime() != null
                && (entry.recordedLastTestTime == null || ds.getLastTestTime().isAfter(entry.recordedLastTestTime));
        boolean updatedAfter = ds.getUpdatedAt() != null
                && (entry.recordedUpdatedAt == null || ds.getUpdatedAt().isAfter(entry.recordedUpdatedAt));
        if (testedSuccessAfter || updatedAfter) {
            unreachableDsCache.remove(ds.getId(), entry);
            return null;
        }
        return entry;
    }

    private void markDatasourceUnreachable(MigDatasource ds, String reason) {
        if (ds == null || ds.getId() == null) {
            return;
        }
        String msg = reason != null ? reason.trim() : "数据源连接失败";
        if (msg.length() > 300) {
            msg = msg.substring(0, 300) + "...";
        }
        unreachableDsCache.put(ds.getId(), new UnreachableDsEntry(
                System.currentTimeMillis() + UNREACHABLE_DS_TTL_MS,
                msg,
                ds.getLastTestTime(),
                ds.getUpdatedAt()));
    }

    private static boolean isConnectionLevelFailure(Throwable t) {
        Throwable cur = t;
        int depth = 0;
        while (cur != null && depth++ < 12) {
            if (cur instanceof BizException && ((BizException) cur).getCode() == ErrorCode.DATASOURCE_CONN_ERR) {
                return true;
            }
            if (cur instanceof SQLTransientConnectionException
                    || cur instanceof SQLNonTransientConnectionException
                    || cur instanceof SQLTimeoutException
                    || cur instanceof ConnectException
                    || cur instanceof SocketTimeoutException
                    || cur instanceof UnknownHostException
                    || cur instanceof NoRouteToHostException
                    || cur instanceof SocketException) {
                return true;
            }
            if (cur instanceof SQLException) {
                String sqlState = ((SQLException) cur).getSQLState();
                if (sqlState != null && sqlState.startsWith("08")) {
                    return true;
                }
            }
            String cls = cur.getClass().getName();
            if (cls.contains("PoolInitializationException") || cls.contains("CommunicationsException")) {
                return true;
            }
            String msg = cur.getMessage();
            if (msg != null) {
                String lower = msg.toLowerCase(Locale.ROOT);
                if (lower.contains("connection is not available")
                        || lower.contains("timed out")
                        || lower.contains("timeout")
                        || lower.contains("connection refused")
                        || lower.contains("unreachable")
                        || lower.contains("failed to initialize pool")
                        || lower.contains("unable to connect")
                        || lower.contains("network adapter")
                        || lower.contains("communications link failure")
                        || lower.contains("connection reset")
                        || lower.contains("socket closed")
                        || lower.contains("no route to host")) {
                    return true;
                }
            }
            cur = cur.getCause();
        }
        return false;
    }

    public int evictDatasourceCache(Long dsId) {
        if (dsId == null) {
            return 0;
        }
        cacheEpoch.incrementAndGet();
        unreachableDsCache.remove(dsId);
        String prefix = dsId + "|";
        String token = "|" + dsId + "|";
        int evicted = 0;
        for (String k : new ArrayList<String>(cache.keySet())) {
            if (k.startsWith(prefix) || k.contains(token)) {
                if (cache.remove(k) != null) {
                    evicted++;
                }
            }
        }
        return evicted;
    }

    public int evictAllCaches() {
        cacheEpoch.incrementAndGet();
        unreachableDsCache.clear();
        int evicted = 0;
        for (String k : new ArrayList<String>(cache.keySet())) {
            if (cache.remove(k) != null) {
                evicted++;
            }
        }
        cache.clear();
        return evicted;
    }

    public List<String> listSchemas(Long dsId) {
        return listSchemas(dsId, false);
    }

    @SuppressWarnings("unchecked")
    public List<String> listSchemas(Long dsId, boolean forceRefresh) {
        String key = dsId + "|schemas";
        if (!forceRefresh) {
            CacheEntry<?> hit = getFresh(key);
            if (hit != null && hit.value instanceof List) {
                return (List<String>) hit.value;
            }
        }
        Object lock = acquireKeyLock(key);
        synchronized (lock) {
            if (!forceRefresh) {
                CacheEntry<?> hit = getFresh(key);
                if (hit != null && hit.value instanceof List) {
                    return (List<String>) hit.value;
                }
            }
            long startEpoch = cacheEpoch.get();
            MigDatasource ds = datasourceService.getEntityRaw(dsId);
            if (!forceRefresh) {
                UnreachableDsEntry unreach = getActiveUnreachable(ds);
                if (unreach != null) {
                    throw new BizException(ErrorCode.DATASOURCE_CONN_ERR, "获取 Schema 列表失败: " + unreach.message);
                }
            }
            DbDialect dialect = dialectRegistry.get(ds.getDbType());
            try (Connection conn = dsManager.getConnection(ds)) {
                clearUnreachableDsCache(dsId);
                List<String> res = dialect.metadataInspector().listSchemas(conn);
                putCacheIfFresh(key, res, System.currentTimeMillis() + CACHE_TTL_MS, startEpoch);
                return res;
            } catch (Exception e) {
                if (isConnectionLevelFailure(e)) {
                    markDatasourceUnreachable(ds, e.getMessage());
                }
                throw new BizException(ErrorCode.DATASOURCE_CONN_ERR, "获取 Schema 列表失败: " + e.getMessage(), e);
            }
        }
    }

    public List<TableSummary> listTables(Long dsId, String schema) {
        return listTables(dsId, schema, false);
    }

    /**
     * 只读缓存探测：绝不获取任何数据库连接，仅查内存缓存；命中返回表清单，未命中返回 null。
     */
    @SuppressWarnings("unchecked")
    public List<TableSummary> getCachedTablesIfPresent(Long dsId, String schema) {
        if (dsId == null) {
            return null;
        }
        String s = (schema != null && !schema.trim().isEmpty()) ? schema.trim() : "";
        String key = dsId + "|tables|" + s.toUpperCase();
        CacheEntry<?> hit = getFresh(key);
        if (hit != null && hit.value instanceof List) {
            return (List<TableSummary>) hit.value;
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    public List<TableSummary> listTables(Long dsId, String schema, boolean forceRefresh) {
        MigDatasource ds = datasourceService.getEntityRaw(dsId);
        DbDialect dialect = dialectRegistry.get(ds.getDbType());
        String s = resolveEffectiveSchema(schema, ds.getDefaultSchema());
        String key = dsId + "|tables|" + (s != null ? s.toUpperCase() : "");
        if (!forceRefresh) {
            CacheEntry<?> hit = getFresh(key);
            if (hit != null) {
                return (List<TableSummary>) hit.value;
            }
        }
        Object lock = acquireKeyLock(key);
        synchronized (lock) {
            if (!forceRefresh) {
                CacheEntry<?> hit = getFresh(key);
                if (hit != null) {
                    return (List<TableSummary>) hit.value;
                }
            }
            long startEpoch = cacheEpoch.get();
            if (!forceRefresh) {
                UnreachableDsEntry unreach = getActiveUnreachable(ds);
                if (unreach != null) {
                    throw new BizException(ErrorCode.DATASOURCE_CONN_ERR, "获取表清单失败: " + unreach.message);
                }
            }
            try (Connection conn = dsManager.getConnection(ds)) {
                clearUnreachableDsCache(dsId);
                List<TableSummary> res = dialect.metadataInspector().listTables(conn, s);
                putCacheIfFresh(key, res, System.currentTimeMillis() + CACHE_TTL_MS, startEpoch);
                return res;
            } catch (Exception e) {
                if (isConnectionLevelFailure(e)) {
                    markDatasourceUnreachable(ds, e.getMessage());
                }
                throw new BizException(ErrorCode.DATASOURCE_CONN_ERR, "获取表清单失败: " + e.getMessage(), e);
            }
        }
    }

    public TableMeta inspectTable(Long dsId, String schema, String table) {
        return inspectTable(dsId, schema, table, false);
    }

    public TableMeta inspectTable(Long dsId, String schema, String table, boolean forceRefresh) {
        MigDatasource ds = datasourceService.getEntityRaw(dsId);
        DbDialect dialect = dialectRegistry.get(ds.getDbType());
        String s = resolveEffectiveSchema(schema, ds.getDefaultSchema());
        String trimmedTable = table != null ? table.trim() : "";
        String key = dsId + "|table|" + (s != null ? s.toUpperCase() : "") + "|" + trimmedTable.toUpperCase();
        if (!forceRefresh) {
            CacheEntry<?> hit = getFresh(key);
            if (hit != null) {
                if (hit.value instanceof TableMeta) {
                    return (TableMeta) hit.value;
                }
                if (hit.value == MISSING_TABLE_SENTINEL) {
                    TableMeta empty = new TableMeta();
                    empty.setSchema(s);
                    empty.setTableName(trimmedTable);
                    return empty;
                }
            }
        }
        Object lock = acquireKeyLock(key);
        synchronized (lock) {
            if (!forceRefresh) {
                CacheEntry<?> hit = getFresh(key);
                if (hit != null && hit.value instanceof TableMeta) {
                    return (TableMeta) hit.value;
                }
            }
            if (!forceRefresh) {
                UnreachableDsEntry unreach = getActiveUnreachable(ds);
                if (unreach != null) {
                    throw new BizException(ErrorCode.DATASOURCE_CONN_ERR, "获取表结构失败: " + unreach.message);
                }
            }
            // Fast 2-3 RTT catalog path via inspectTablesBatch for supported dialects (avoids 5-6 JDBC metadata RTTs)
            String dbType = ds.getDbType() != null ? ds.getDbType().trim().toUpperCase() : "";
            boolean supportsFastCatalog = !trimmedTable.isEmpty() && (
                    "ORACLE".equals(dbType) || "DM8".equals(dbType) || "DM".equals(dbType) || "DAMENG".equals(dbType)
                            || "OPENGAUSS".equals(dbType) || "POSTGRESQL".equals(dbType) || "POSTGRES".equals(dbType)
                            || "PG".equals(dbType) || "GAUSSDB".equals(dbType)
                            || "MYSQL".equals(dbType) || "MARIADB".equals(dbType));
            if (supportsFastCatalog) {
                Map<String, TableMeta> batch = inspectTablesBatch(dsId, s, Collections.singletonList(trimmedTable), forceRefresh);
                TableMeta fastHit = batch.get(trimmedTable);
                if (fastHit != null && fastHit.getColumns() != null && !fastHit.getColumns().isEmpty()) {
                    return fastHit;
                }
                UnreachableDsEntry unreachAfterBatch = getActiveUnreachable(ds);
                if (unreachAfterBatch != null) {
                    throw new BizException(ErrorCode.DATASOURCE_CONN_ERR, "获取表结构失败: " + unreachAfterBatch.message);
                }
            }
            long startEpoch = cacheEpoch.get();
            try (Connection conn = dsManager.getConnection(ds)) {
                clearUnreachableDsCache(dsId);
                TableMeta res = dialect.metadataInspector().inspectTable(conn, s, table);
                putCacheIfFresh(key, res, System.currentTimeMillis() + CACHE_TTL_MS, startEpoch);
                return res;
            } catch (Exception e) {
                if (isConnectionLevelFailure(e)) {
                    markDatasourceUnreachable(ds, e.getMessage());
                }
                throw new BizException(ErrorCode.DATASOURCE_CONN_ERR, "获取表结构失败: " + e.getMessage(), e);
            }
        }
    }

    private Object acquireKeyLock(String key) {
        if (keyLocks.size() > MAX_CACHE_ENTRIES * 2) {
            keyLocks.clear();
        }
        return keyLocks.computeIfAbsent(key, k -> new Object());
    }

    /**
     * High-speed batch metadata inspection for N tables using 1-2 catalog queries per datasource
     * instead of N*6 sequential JDBC metadata round-trips. Populates the standard 3-minute TableMeta cache.
     */
    public Map<String, TableMeta> inspectTablesBatch(Long dsId, String schema, Collection<String> tableNames) {
        return inspectTablesBatch(dsId, schema, tableNames, false, false);
    }

    public Map<String, TableMeta> inspectTablesBatch(Long dsId, String schema, Collection<String> tableNames, boolean forceRefresh) {
        return inspectTablesBatch(dsId, schema, tableNames, forceRefresh, false);
    }

    public Map<String, TableMeta> inspectTablesBatch(Long dsId, String schema, Collection<String> tableNames,
                                                     boolean forceRefresh, boolean skipPerTableFallback) {
        Map<String, TableMeta> result = new LinkedHashMap<String, TableMeta>();
        if (dsId == null || tableNames == null || tableNames.isEmpty()) {
            return result;
        }
        MigDatasource ds = datasourceService.getEntityRaw(dsId);
        DbDialect dialect = dialectRegistry.get(ds.getDbType());
        String s = resolveEffectiveSchema(schema, ds.getDefaultSchema());
        String sUpper = s != null ? s.toUpperCase() : "";

        // Deduplicate requested names while remembering original requested keys
        Map<String, List<String>> upperToRequested = new LinkedHashMap<String, List<String>>();
        List<String> missing = new ArrayList<String>();
        for (String raw : tableNames) {
            if (raw == null || raw.trim().isEmpty()) continue;
            String trimmed = raw.trim();
            String u = trimmed.toUpperCase();
            String cacheKey = dsId + "|table|" + sUpper + "|" + u;
            if (!forceRefresh) {
                CacheEntry<?> hit = getFresh(cacheKey);
                if (hit != null) {
                    if (hit.value instanceof TableMeta) {
                        result.put(raw, (TableMeta) hit.value);
                    }
                    continue;
                }
            }
            List<String> reqList = upperToRequested.get(u);
            if (reqList == null) {
                reqList = new ArrayList<String>();
                upperToRequested.put(u, reqList);
                missing.add(trimmed);
            }
            reqList.add(raw);
        }

        if (missing.isEmpty()) {
            return result;
        }

        if (!forceRefresh) {
            UnreachableDsEntry unreach = getActiveUnreachable(ds);
            if (unreach != null) {
                log.debug("Fast-failing batch metadata inspect for unreachable datasource #{} ({} tables): {}",
                        dsId, missing.size(), unreach.message);
                return result;
            }
        }

        long startEpoch = cacheEpoch.get();
        Map<String, TableMeta> fetchedByUpper = new HashMap<String, TableMeta>();
        String dbType = ds.getDbType() != null ? ds.getDbType().trim().toUpperCase() : "";
        BatchInspectOutcome batchOutcome = BatchInspectOutcome.CATALOG_FALLBACK;

        if ("ORACLE".equals(dbType) || "DM8".equals(dbType) || "DM".equals(dbType) || "DAMENG".equals(dbType)) {
            batchOutcome = batchInspectOracleOrDm(ds, dialect, dbType, s, missing, fetchedByUpper);
        } else if ("OPENGAUSS".equals(dbType) || "POSTGRESQL".equals(dbType) || "POSTGRES".equals(dbType)
                || "PG".equals(dbType) || "GAUSSDB".equals(dbType)) {
            batchOutcome = batchInspectPgOrOpenGauss(ds, dialect, dbType, s, missing, fetchedByUpper);
        } else if ("MYSQL".equals(dbType) || "MARIADB".equals(dbType)) {
            batchOutcome = batchInspectMysql(ds, dialect, s, missing, fetchedByUpper);
        }

        if (batchOutcome == BatchInspectOutcome.CONNECTION_FAILED) {
            // Skip per-table fallback to avoid duplicate connection timeouts and avoid polluting MISSING_TABLE_SENTINEL
            return result;
        }
        boolean fastSucceeded = (batchOutcome == BatchInspectOutcome.SUCCESS);

        long expireAt = System.currentTimeMillis() + CACHE_TTL_MS;
        List<String> stillMissing = new ArrayList<String>();
        for (String tbl : missing) {
            String u = tbl.toUpperCase();
            TableMeta meta = fetchedByUpper.get(u);
            if (meta != null && meta.getColumns() != null && !meta.getColumns().isEmpty()) {
                String cacheKey = dsId + "|table|" + sUpper + "|" + u;
                putCacheIfFresh(cacheKey, meta, expireAt, startEpoch);
                for (String reqKey : upperToRequested.getOrDefault(u, Collections.singletonList(tbl))) {
                    result.put(reqKey, meta);
                }
            } else {
                stillMissing.add(tbl);
            }
        }

        // Fallback for H2 / Generic / small mixed-case misses.
        // When fast catalog batch query already succeeded and many tables are absent (e.g. uncreated targets or CTE aliases),
        // avoid triggering expensive per-table JDBC round-trip storms.
        if (!stillMissing.isEmpty()) {
            long negExpireAt = System.currentTimeMillis() + NEGATIVE_CACHE_TTL_MS;
            if (fastSucceeded && (skipPerTableFallback || stillMissing.size() > 5)) {
                log.debug("Fast batch catalog confirmed {} tables absent on {}, skipping per-table fallback (skipFlag={})",
                        stillMissing.size(), dbType, skipPerTableFallback);
                for (String tbl : stillMissing) {
                    putCacheIfFresh(dsId + "|table|" + sUpper + "|" + tbl.toUpperCase(), MISSING_TABLE_SENTINEL, negExpireAt, startEpoch);
                }
            } else {
                if (fastSucceeded) {
                    log.debug("Fast batch catalog missed {} tables on {}, falling back per-table", stillMissing.size(), dbType);
                }
                int poolSize = Math.min(6, Math.max(1, stillMissing.size()));
                if (poolSize == 1) {
                    String tbl = stillMissing.get(0);
                    String u = tbl.toUpperCase();
                    try (Connection conn = dsManager.getConnection(ds)) {
                        clearUnreachableDsCache(dsId);
                        TableMeta meta = dialect.metadataInspector().inspectTable(conn, s, tbl);
                        if (meta != null && meta.getColumns() != null && !meta.getColumns().isEmpty()) {
                            putCacheIfFresh(dsId + "|table|" + sUpper + "|" + u, meta, expireAt, startEpoch);
                            for (String reqKey : upperToRequested.getOrDefault(u, Collections.singletonList(tbl))) {
                                result.put(reqKey, meta);
                            }
                        } else {
                            putCacheIfFresh(dsId + "|table|" + sUpper + "|" + u, MISSING_TABLE_SENTINEL, negExpireAt, startEpoch);
                        }
                    } catch (Exception e) {
                        if (isConnectionLevelFailure(e)) {
                            markDatasourceUnreachable(ds, e.getMessage());
                        }
                    }
                } else {
                    boolean ownExec = (sharedIoExecutor == null);
                    ExecutorService exec = ownExec ? Executors.newFixedThreadPool(poolSize) : sharedIoExecutor;
                    Map<String, TableMeta> fallbackOut = new ConcurrentHashMap<String, TableMeta>();
                    final AtomicBoolean connFailed = new AtomicBoolean(false);
                    List<Future<?>> futures = new ArrayList<Future<?>>();
                    try {
                        for (final String tbl : stillMissing) {
                            futures.add(exec.submit(new Runnable() {
                                @Override
                                public void run() {
                                    if (connFailed.get()) {
                                        return;
                                    }
                                    try (Connection conn = dsManager.getConnection(ds)) {
                                        clearUnreachableDsCache(dsId);
                                        TableMeta meta = dialect.metadataInspector().inspectTable(conn, s, tbl);
                                        if (meta != null && meta.getColumns() != null && !meta.getColumns().isEmpty()) {
                                            fallbackOut.put(tbl.toUpperCase(), meta);
                                        }
                                    } catch (Exception e) {
                                        if (isConnectionLevelFailure(e)) {
                                            connFailed.set(true);
                                            markDatasourceUnreachable(ds, e.getMessage());
                                        }
                                    }
                                }
                            }));
                        }
                        for (Future<?> f : futures) {
                            try {
                                f.get();
                            } catch (Exception ignored) {
                            }
                        }
                    } finally {
                        if (ownExec) {
                            exec.shutdownNow();
                        }
                    }
                    for (String tbl : stillMissing) {
                        String u = tbl.toUpperCase();
                        TableMeta meta = fallbackOut.get(u);
                        if (meta != null) {
                            putCacheIfFresh(dsId + "|table|" + sUpper + "|" + u, meta, expireAt, startEpoch);
                            for (String reqKey : upperToRequested.getOrDefault(u, Collections.<String>emptyList())) {
                                result.put(reqKey, meta);
                            }
                        } else if (!connFailed.get()) {
                            putCacheIfFresh(dsId + "|table|" + sUpper + "|" + u, MISSING_TABLE_SENTINEL, negExpireAt, startEpoch);
                        }
                    }
                }
            }
        }
        return result;
    }

    private static String resolveEffectiveSchema(String explicitSchema, String defaultSchema) {
        if (explicitSchema != null && !explicitSchema.trim().isEmpty()) {
            return explicitSchema.trim();
        }
        if (defaultSchema != null && !defaultSchema.trim().isEmpty()) {
            return defaultSchema.trim();
        }
        return null;
    }

    private static String resolveUpperOwner(Connection conn, String schema) {
        if (schema != null && !schema.trim().isEmpty()) {
            return schema.trim().toUpperCase();
        }
        try {
            String cs = conn.getSchema();
            if (cs != null && !cs.trim().isEmpty()) {
                return cs.trim().toUpperCase();
            }
        } catch (Throwable ignored) {
        }
        try {
            String user = conn.getMetaData() != null ? conn.getMetaData().getUserName() : null;
            if (user != null && !user.trim().isEmpty()) {
                return user.trim().toUpperCase();
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static String resolveLoginUserUpper(Connection conn) {
        try {
            String user = conn.getMetaData() != null ? conn.getMetaData().getUserName() : null;
            if (user != null && !user.trim().isEmpty()) {
                return user.trim().toUpperCase();
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private BatchInspectOutcome batchInspectOracleOrDm(MigDatasource ds, DbDialect dialect, String dbType,
                                                       String schema, List<String> tables,
                                                       Map<String, TableMeta> outByUpper) {
        boolean isOracle = "ORACLE".equals(dbType);
        Connection acquired;
        try {
            acquired = dsManager.getConnection(ds);
            clearUnreachableDsCache(ds.getId());
        } catch (Exception e) {
            log.warn("Batch catalog connection failed for {} ({}): {}", dbType, schema, e.getMessage());
            markDatasourceUnreachable(ds, e.getMessage());
            return BatchInspectOutcome.CONNECTION_FAILED;
        }
        try (Connection conn = acquired) {
            String owner = resolveUpperOwner(conn, schema);
            if (owner == null || owner.isEmpty()) {
                return BatchInspectOutcome.CATALOG_FALLBACK;
            }
            String loginUser = resolveLoginUserUpper(conn);
            // Prefer USER_* views ONLY on Oracle (1 user = 1 schema; avoids cross-schema security checks and
            // runs 5-20x faster). On DM8 a single user can own multiple schemas, so USER_* returns tables from
            // ALL schemas owned by that user and would mix columns across same-named tables in sibling schemas.
            boolean preferUserViews = isOracle && loginUser != null && loginUser.equalsIgnoreCase(owner);

            if (tables.size() >= SCHEMA_FULL_SCAN_THRESHOLD) {
                Set<String> wantedUpper = toUpperSet(tables);
                int before = outByUpper.size();
                if (preferUserViews) {
                    runOracleOrDmBatchChunk(conn, dialect, isOracle, owner, true, null, wantedUpper, outByUpper);
                    if (outByUpper.size() == before) {
                        runOracleOrDmBatchChunk(conn, dialect, isOracle, owner, false, null, wantedUpper, outByUpper);
                    }
                } else {
                    runOracleOrDmBatchChunk(conn, dialect, isOracle, owner, false, null, wantedUpper, outByUpper);
                }
            } else {
                for (int start = 0; start < tables.size(); start += IN_CLAUSE_CHUNK) {
                    List<String> chunk = tables.subList(start, Math.min(tables.size(), start + IN_CLAUSE_CHUNK));
                    int before = outByUpper.size();
                    if (preferUserViews) {
                        runOracleOrDmBatchChunk(conn, dialect, isOracle, owner, true, chunk, null, outByUpper);
                        // Fallback to ALL_* if USER_* returned nothing (e.g. proxy user / synonym edge case)
                        if (outByUpper.size() == before) {
                            runOracleOrDmBatchChunk(conn, dialect, isOracle, owner, false, chunk, null, outByUpper);
                        }
                    } else {
                        runOracleOrDmBatchChunk(conn, dialect, isOracle, owner, false, chunk, null, outByUpper);
                    }
                }
            }
            return BatchInspectOutcome.SUCCESS;
        } catch (Exception e) {
            log.warn("Batch catalog inspect failed for {} ({}): {}", dbType, schema, e.getMessage());
            if (isConnectionLevelFailure(e)) {
                markDatasourceUnreachable(ds, e.getMessage());
                return BatchInspectOutcome.CONNECTION_FAILED;
            }
            return BatchInspectOutcome.CATALOG_FALLBACK;
        }
    }

    /**
     * Single-view catalog queries merged in Java (zero DBA_* views, zero dual-ALL_* view JOINs)
     * to avoid Oracle CBO nested-loop privilege-check storms while keeping minimum privilege footprint.
     * When chunk == null (large batch >= SCHEMA_FULL_SCAN_THRESHOLD), scans the schema in a single fixed SQL
     * and filters in Java via wantedUpper to avoid Oracle IN-list hard parses and INLIST ITERATOR overhead.
     */
    private void runOracleOrDmBatchChunk(Connection conn, DbDialect dialect, boolean isOracle,
                                         String owner, boolean useUserViews,
                                         List<String> chunk, Set<String> wantedUpper,
                                         Map<String, TableMeta> outByUpper) throws SQLException {
        boolean fullSchemaScan = (chunk == null);
        String placeholders = fullSchemaScan ? "" : buildPlaceholders(chunk.size());
        String prefix = useUserViews ? "user_" : "all_";
        String ownerOnlyWhere = useUserViews ? "" : "WHERE owner = ? ";
        String ownerAnd = useUserViews ? "" : "owner = ? AND ";
        String tableFilterClause = fullSchemaScan ? "" : ("table_name IN (" + placeholders + ") ");

        // 0. Batch table comments (single view, skip NULL comments)
        Map<String, String> tabCommentMap = new HashMap<String, String>();
        String tabSql = "SELECT table_name, comments FROM " + prefix + "tab_comments WHERE "
                + ownerAnd + (fullSchemaScan ? "" : (tableFilterClause + "AND ")) + "comments IS NOT NULL";
        try (PreparedStatement ps = conn.prepareStatement(tabSql)) {
            bindOwnerAndTables(ps, useUserViews ? null : owner, chunk);
            ps.setFetchSize(2000);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String tn = rs.getString(1);
                    if (tn == null) continue;
                    String tUpper = tn.toUpperCase();
                    if (wantedUpper != null && !wantedUpper.contains(tUpper)) continue;
                    String cm = trimNullable(rs.getString(2));
                    if (cm != null) {
                        tabCommentMap.put(tUpper, cm);
                    }
                }
            }
        } catch (SQLException ignored) {
        }

        // 1. Batch primary keys: split constraints & cons_columns into 2 indexed single-view lookups
        Map<String, List<String>> pkMap = new HashMap<String, List<String>>();
        try {
            Map<String, String> pkConsByTable = new HashMap<String, String>();
            String consSql = "SELECT table_name, constraint_name FROM " + prefix + "constraints WHERE "
                    + ownerAnd + "constraint_type = 'P'"
                    + (fullSchemaScan ? "" : (" AND " + tableFilterClause));
            try (PreparedStatement ps = conn.prepareStatement(consSql)) {
                bindOwnerAndTables(ps, useUserViews ? null : owner, chunk);
                ps.setFetchSize(2000);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String tn = rs.getString(1);
                        String cn = rs.getString(2);
                        if (tn == null || cn == null) continue;
                        String tUpper = tn.toUpperCase();
                        if (wantedUpper != null && !wantedUpper.contains(tUpper)) continue;
                        pkConsByTable.put(tUpper + "\u0000" + cn.toUpperCase(), tUpper);
                    }
                }
            }
            if (!pkConsByTable.isEmpty()) {
                // position IS NOT NULL skips all NOT NULL / CHECK constraints (eliminates ~80% noise rows)
                String consColSql = "SELECT table_name, constraint_name, column_name FROM " + prefix + "cons_columns WHERE "
                        + ownerAnd + (fullSchemaScan ? "" : (tableFilterClause + "AND ")) + "position IS NOT NULL "
                        + "ORDER BY table_name, position";
                try (PreparedStatement ps = conn.prepareStatement(consColSql)) {
                    bindOwnerAndTables(ps, useUserViews ? null : owner, chunk);
                    ps.setFetchSize(2000);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            String tn = rs.getString(1);
                            String consName = rs.getString(2);
                            String colName = rs.getString(3);
                            if (tn != null && consName != null && colName != null) {
                                String tUpper = tn.toUpperCase();
                                if (pkConsByTable.containsKey(tUpper + "\u0000" + consName.toUpperCase())) {
                                    pkMap.computeIfAbsent(tUpper, k -> new ArrayList<String>()).add(colName);
                                }
                            }
                        }
                    }
                }
            }
        } catch (SQLException ignored) {
        }

        // 2. Batch column comments (single view, skip NULL comments; avoids ALL_TAB_COLUMNS LEFT JOIN ALL_COL_COMMENTS).
        // Note: on DM8, ALL_COL_COMMENTS.OWNER is the database user who owns the schema rather than the schema name;
        // the actual schema name lives in ALL_COL_COMMENTS.SCHEMA_NAME (and native SYSCOLUMNCOMMENTS.SCHNAME).
        Map<String, String> colCommentMap = new HashMap<String, String>();
        if (isOracle) {
            String colCommentSql = "SELECT table_name, column_name, comments FROM " + prefix + "col_comments WHERE "
                    + ownerAnd + (fullSchemaScan ? "" : (tableFilterClause + "AND ")) + "comments IS NOT NULL";
            try (PreparedStatement ps = conn.prepareStatement(colCommentSql)) {
                bindOwnerAndTables(ps, useUserViews ? null : owner, chunk);
                ps.setFetchSize(2000);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String tn = rs.getString(1);
                        String cn = rs.getString(2);
                        if (tn == null || cn == null) continue;
                        String tUpper = tn.toUpperCase();
                        if (wantedUpper != null && !wantedUpper.contains(tUpper)) continue;
                        String cm = trimNullable(rs.getString(3));
                        if (cm != null) {
                            colCommentMap.put(tUpper + "\u0000" + cn.toUpperCase(), cm);
                        }
                    }
                }
            } catch (SQLException ignored) {
            }
        } else {
            boolean dmColCommentsLoaded = false;
            String dmColCommentSql = "SELECT table_name, column_name, comments FROM all_col_comments WHERE schema_name = ? AND "
                    + (fullSchemaScan ? "" : (tableFilterClause + "AND ")) + "comments IS NOT NULL";
            try (PreparedStatement ps = conn.prepareStatement(dmColCommentSql)) {
                bindOwnerAndTables(ps, owner, chunk);
                ps.setFetchSize(2000);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String tn = rs.getString(1);
                        String cn = rs.getString(2);
                        if (tn == null || cn == null) continue;
                        String tUpper = tn.toUpperCase();
                        if (wantedUpper != null && !wantedUpper.contains(tUpper)) continue;
                        String cm = trimNullable(rs.getString(3));
                        if (cm != null) {
                            colCommentMap.put(tUpper + "\u0000" + cn.toUpperCase(), cm);
                        }
                    }
                    dmColCommentsLoaded = true;
                }
            } catch (SQLException ignored) {
            }
            if (!dmColCommentsLoaded) {
                String sysTableFilter = fullSchemaScan ? "" : ("tvname IN (" + placeholders + ") AND ");
                String sysColCommentSql = "SELECT tvname, colname, comment$ FROM SYSCOLUMNCOMMENTS WHERE schname = ? AND "
                        + sysTableFilter + "comment$ IS NOT NULL";
                try (PreparedStatement ps = conn.prepareStatement(sysColCommentSql)) {
                    bindOwnerAndTables(ps, owner, chunk);
                    ps.setFetchSize(2000);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            String tn = rs.getString(1);
                            String cn = rs.getString(2);
                            if (tn == null || cn == null) continue;
                            String tUpper = tn.toUpperCase();
                            if (wantedUpper != null && !wantedUpper.contains(tUpper)) continue;
                            String cm = trimNullable(rs.getString(3));
                            if (cm != null) {
                                colCommentMap.put(tUpper + "\u0000" + cn.toUpperCase(), cm);
                            }
                        }
                    }
                } catch (SQLException ignored) {
                }
            }
        }

        // 2b. Batch DM8 IDENTITY columns via SYSCOLUMNS (INFO2 & 1 = 1), with safe fallback if restricted
        Set<String> dmIdentityCols = new HashSet<String>();
        if (!isOracle) {
            String dmIdTableFilter = fullSchemaScan ? "" : ("AND t.NAME IN (" + placeholders + ") ");
            String dmIdSql = "SELECT t.NAME, c.NAME FROM SYSCOLUMNS c "
                    + "JOIN SYSOBJECTS t ON c.ID = t.ID "
                    + "JOIN SYSOBJECTS s ON t.SCHID = s.ID "
                    + "WHERE s.TYPE$ = 'SCH' AND s.NAME = ? " + dmIdTableFilter
                    + "AND (c.INFO2 & 1) = 1";
            try (PreparedStatement ps = conn.prepareStatement(dmIdSql)) {
                bindOwnerAndTables(ps, owner, chunk);
                ps.setFetchSize(2000);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String tn = rs.getString(1);
                        String cn = rs.getString(2);
                        if (tn == null || cn == null) continue;
                        String tUpper = tn.toUpperCase();
                        if (wantedUpper != null && !wantedUpper.contains(tUpper)) continue;
                        dmIdentityCols.add(tUpper + "\u0000" + cn.toUpperCase());
                    }
                }
            } catch (SQLException ignored) {
            }
        }

        // 3. Batch columns (pure single-view query, ZERO view joins)
        String colWhere = fullSchemaScan
                ? ownerOnlyWhere
                : ("WHERE " + ownerAnd + tableFilterClause);
        String colSql = isOracle
                ? ("SELECT table_name, column_name, data_type, data_length, char_length, char_used, "
                + "data_precision, data_scale, nullable, data_default "
                + "FROM " + prefix + "tab_columns "
                + colWhere
                + "ORDER BY table_name, column_id")
                : ("SELECT table_name, column_name, data_type, data_length, data_precision, data_scale, "
                + "nullable, data_default "
                + "FROM " + prefix + "tab_columns "
                + colWhere
                + "ORDER BY table_name, column_id");

        try (PreparedStatement ps = conn.prepareStatement(colSql)) {
            bindOwnerAndTables(ps, useUserViews ? null : owner, chunk);
            ps.setFetchSize(2000);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String tn = rs.getString(1);
                    String cn = rs.getString(2);
                    if (tn == null || cn == null) continue;
                    String tUpper = tn.toUpperCase();
                    if (wantedUpper != null && !wantedUpper.contains(tUpper)) continue;
                    TableMeta meta = outByUpper.get(tUpper);
                    if (meta == null) {
                        meta = new TableMeta();
                        meta.setSchema(owner);
                        meta.setTableName(tn);
                        meta.setComment(tabCommentMap.get(tUpper));
                        List<String> pks = pkMap.get(tUpper);
                        if (pks != null) {
                            meta.getPrimaryKeys().addAll(pks);
                        }
                        outByUpper.put(tUpper, meta);
                    }
                    ColumnMeta col = new ColumnMeta();
                    col.setName(cn);
                    col.setNativeType(rs.getString(3));
                    int dataLen = rs.getInt(4);
                    col.setLength(dataLen);
                    if (isOracle) {
                        int charLen = rs.getInt(5);
                        col.setCharLength(charLen > 0 ? charLen : dataLen);
                        col.setCharUsed(rs.getString(6));
                        if (rs.getObject(7) != null) col.setPrecision(rs.getInt(7));
                        if (rs.getObject(8) != null) col.setScale(rs.getInt(8));
                        col.setNullable(!"N".equalsIgnoreCase(rs.getString(9)));
                        col.setDefaultValue(trimNullable(rs.getString(10)));
                    } else {
                        col.setCharLength(dataLen);
                        if (rs.getObject(5) != null) col.setPrecision(rs.getInt(5));
                        if (rs.getObject(6) != null) col.setScale(rs.getInt(6));
                        col.setNullable(!"N".equalsIgnoreCase(rs.getString(7)));
                        col.setDefaultValue(trimNullable(rs.getString(8)));
                        if (dmIdentityCols.contains(tUpper + "\u0000" + cn.toUpperCase())) {
                            col.setAutoIncrement(true);
                        }
                    }
                    col.setComment(colCommentMap.get(tUpper + "\u0000" + cn.toUpperCase()));
                    List<String> pks = pkMap.get(tUpper);
                    if (pks != null) {
                        for (String pk : pks) {
                            if (pk.equalsIgnoreCase(cn)) {
                                col.setPrimaryKey(true);
                                break;
                            }
                        }
                    }
                    populateJdbcAndCanonicalType(col, dialect, isOracle ? "ORACLE" : "DM8");
                    meta.getColumns().add(col);
                }
            }
        }
    }

    private static void bindOwnerAndTables(PreparedStatement ps, String ownerOrNull, List<String> chunk) throws SQLException {
        int idx = 1;
        if (ownerOrNull != null) {
            ps.setString(idx++, ownerOrNull);
        }
        if (chunk != null) {
            for (String t : chunk) {
                ps.setString(idx++, t.toUpperCase());
            }
        }
    }

    private static Set<String> toUpperSet(Collection<String> names) {
        Set<String> set = new HashSet<String>(names.size() * 2);
        for (String n : names) {
            if (n != null && !n.trim().isEmpty()) {
                set.add(n.trim().toUpperCase());
            }
        }
        return set;
    }

    private BatchInspectOutcome batchInspectPgOrOpenGauss(MigDatasource ds, DbDialect dialect,
                                                          String dbType, String schema, List<String> tables,
                                                          Map<String, TableMeta> outByUpper) {
        boolean isPurePostgreSql = "POSTGRESQL".equals(dbType) || "POSTGRES".equals(dbType) || "PG".equals(dbType);
        Connection acquired;
        try {
            acquired = dsManager.getConnection(ds);
            clearUnreachableDsCache(ds.getId());
        } catch (Exception e) {
            log.warn("Batch catalog connection failed for PG/openGauss ({}): {}", schema, e.getMessage());
            markDatasourceUnreachable(ds, e.getMessage());
            return BatchInspectOutcome.CONNECTION_FAILED;
        }
        try (Connection conn = acquired) {
            String targetSchema = (schema != null && !schema.trim().isEmpty())
                    ? schema.trim()
                    : (conn.getSchema() != null ? conn.getSchema().trim() : "public");
            String openGaussCompat = isPurePostgreSql ? null : probeOpenGaussCompatibility(conn);

            List<String> schemaCandidates = collectCaseVariants(Collections.singletonList(targetSchema));
            String schemaPlaceholders = buildPlaceholders(schemaCandidates.size());
            boolean fullSchemaScan = tables.size() >= SCHEMA_FULL_SCAN_THRESHOLD;
            Set<String> wantedUpper = fullSchemaScan ? toUpperSet(tables) : null;

            int step = fullSchemaScan ? tables.size() : IN_CLAUSE_CHUNK;
            for (int start = 0; start < tables.size(); start += step) {
                List<String> chunk = fullSchemaScan
                        ? null
                        : tables.subList(start, Math.min(tables.size(), start + IN_CLAUSE_CHUNK));
                List<String> tableCandidates = fullSchemaScan ? Collections.<String>emptyList() : collectCaseVariants(chunk);
                String tableClause = fullSchemaScan
                        ? "AND c.relkind IN ('r', 'p', 'v', 'm', 'f') "
                        : ("AND c.relname IN (" + buildPlaceholders(tableCandidates.size()) + ") ");

                // Order composite PK columns by exact ordinal position in con.conkey (compatible with PG 9.2.4 / openGauss)
                Map<String, List<String>> pkMap = new HashMap<String, List<String>>();
                Map<String, List<IndexColOrder>> pkOrdersByTable = new HashMap<String, List<IndexColOrder>>();
                String pkSql = "SELECT c.relname, a.attname, a.attnum, con.conkey::text "
                        + "FROM pg_class c "
                        + "JOIN pg_namespace n ON n.oid = c.relnamespace "
                        + "JOIN pg_constraint con ON con.conrelid = c.oid AND con.contype = 'p' "
                        + "JOIN pg_attribute a ON a.attrelid = c.oid AND a.attnum = ANY(con.conkey) "
                        + "WHERE n.nspname IN (" + schemaPlaceholders + ") " + tableClause
                        + "ORDER BY c.relname, a.attnum";
                try (PreparedStatement ps = conn.prepareStatement(pkSql)) {
                    bindPgCandidates(ps, schemaCandidates, tableCandidates);
                    ps.setFetchSize(2000);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            String tn = rs.getString(1);
                            String cn = rs.getString(2);
                            if (tn == null || cn == null) continue;
                            String tUpper = tn.toUpperCase();
                            if (wantedUpper != null && !wantedUpper.contains(tUpper)) continue;
                            int attnum = rs.getInt(3);
                            String conkeyText = rs.getString(4);
                            int ord = resolvePgIndkeyPosition(conkeyText, attnum);
                            pkOrdersByTable.computeIfAbsent(tUpper, k -> new ArrayList<IndexColOrder>())
                                    .add(new IndexColOrder(ord, cn, false));
                        }
                    }
                    for (Map.Entry<String, List<IndexColOrder>> e : pkOrdersByTable.entrySet()) {
                        e.getValue().sort(Comparator.comparingInt(o -> o.ordinal));
                        List<String> orderedPks = new ArrayList<String>(e.getValue().size());
                        for (IndexColOrder ico : e.getValue()) {
                            orderedPks.add(ico.columnName);
                        }
                        pkMap.put(e.getKey(), orderedPks);
                    }
                } catch (SQLException ignored) {
                    rollbackQuietlyIfNeeded(conn);
                }

                // Single-pass LEFT JOIN pg_description + pg_attrdef (replaces thousands of per-row col_description calls).
                // Automatically degrades to comment-free catalog query (preserving pg_attrdef defaults!) if pg_description is restricted.
                String colSqlWithDesc = "SELECT c.relname, a.attname, format_type(a.atttypid, a.atttypmod) AS full_type, "
                        + "t.typname, a.attnotnull, dc.description AS comments, dt.description AS tab_comment, "
                        + "pg_get_expr(ad.adbin, ad.adrelid) AS col_default "
                        + "FROM pg_class c "
                        + "JOIN pg_namespace n ON n.oid = c.relnamespace "
                        + "JOIN pg_attribute a ON a.attrelid = c.oid "
                        + "JOIN pg_type t ON t.oid = a.atttypid "
                        + "LEFT JOIN pg_attrdef ad ON ad.adrelid = c.oid AND ad.adnum = a.attnum "
                        + "LEFT JOIN pg_description dc ON dc.objoid = c.oid AND dc.objsubid = a.attnum AND dc.classoid = 'pg_class'::regclass "
                        + "LEFT JOIN pg_description dt ON dt.objoid = c.oid AND dt.objsubid = 0 AND dt.classoid = 'pg_class'::regclass "
                        + "WHERE n.nspname IN (" + schemaPlaceholders + ") " + tableClause
                        + "AND a.attnum > 0 AND NOT a.attisdropped "
                        + "ORDER BY c.relname, a.attnum";
                String colSqlNoDesc = "SELECT c.relname, a.attname, format_type(a.atttypid, a.atttypmod) AS full_type, "
                        + "t.typname, a.attnotnull, NULL AS comments, NULL AS tab_comment, "
                        + "pg_get_expr(ad.adbin, ad.adrelid) AS col_default "
                        + "FROM pg_class c "
                        + "JOIN pg_namespace n ON n.oid = c.relnamespace "
                        + "JOIN pg_attribute a ON a.attrelid = c.oid "
                        + "JOIN pg_type t ON t.oid = a.atttypid "
                        + "LEFT JOIN pg_attrdef ad ON ad.adrelid = c.oid AND ad.adnum = a.attnum "
                        + "WHERE n.nspname IN (" + schemaPlaceholders + ") " + tableClause
                        + "AND a.attnum > 0 AND NOT a.attisdropped "
                        + "ORDER BY c.relname, a.attnum";

                try {
                    readPgColumnBatch(conn, dialect, isPurePostgreSql, openGaussCompat, targetSchema, schemaCandidates, tableCandidates, colSqlWithDesc, pkMap, wantedUpper, outByUpper);
                } catch (SQLException descErr) {
                    if (isConnectionLevelFailure(descErr)) {
                        throw descErr;
                    }
                    rollbackQuietlyIfNeeded(conn);
                    log.debug("PG/openGauss pg_description join restricted ({}), falling back to comment-free catalog query", descErr.getMessage());
                    readPgColumnBatch(conn, dialect, isPurePostgreSql, openGaussCompat, targetSchema, schemaCandidates, tableCandidates, colSqlNoDesc, pkMap, wantedUpper, outByUpper);
                }
            }
            return BatchInspectOutcome.SUCCESS;
        } catch (Exception e) {
            log.warn("Batch catalog inspect failed for PG/openGauss ({}): {}", schema, e.getMessage());
            if (isConnectionLevelFailure(e)) {
                markDatasourceUnreachable(ds, e.getMessage());
                return BatchInspectOutcome.CONNECTION_FAILED;
            }
            return BatchInspectOutcome.CATALOG_FALLBACK;
        }
    }

    private static void rollbackQuietlyIfNeeded(Connection conn) {
        if (conn == null) {
            return;
        }
        try {
            if (!conn.getAutoCommit()) {
                conn.rollback();
            }
        } catch (SQLException ignored) {
        }
    }

    private static void bindPgCandidates(PreparedStatement ps, List<String> schemaCandidates, List<String> tableCandidates) throws SQLException {
        int pIdx = 1;
        for (String sc : schemaCandidates) {
            ps.setString(pIdx++, sc);
        }
        if (tableCandidates != null) {
            for (String tc : tableCandidates) {
                ps.setString(pIdx++, tc);
            }
        }
    }

    static void applyPgTypeMetadata(ColumnMeta col, String fullType, String typName) {
        String rawNative = (typName != null && !typName.trim().isEmpty())
                ? typName.trim()
                : (fullType != null ? fullType.trim() : "");
        String rawLower = rawNative.toLowerCase(Locale.ROOT);
        boolean isTemporalWithPrecision = "timestamp".equals(rawLower)
                || "timestamptz".equals(rawLower)
                || "time".equals(rawLower)
                || "timetz".equals(rawLower);

        String fullTrimmed = fullType != null ? fullType.trim() : null;
        if ("interval".equals(rawLower) && fullTrimmed != null) {
            String fullLower = fullTrimmed.toLowerCase(Locale.ROOT);
            if (fullLower.startsWith("interval ") || fullLower.startsWith("interval(")) {
                col.setNativeType(fullTrimmed);
                return;
            }
        }

        Matcher m = fullTrimmed != null ? PG_TYPE_MOD_PATTERN.matcher(fullTrimmed) : null;
        if (m != null && m.find()) {
            int first = Integer.parseInt(m.group(1));
            if (isTemporalWithPrecision) {
                col.setNativeType(rawNative + "(" + first + ")");
                col.setPrecision(first);
                col.setScale(first);
            } else {
                col.setNativeType(rawNative);
                col.setLength(first);
                col.setCharLength(first);
                col.setPrecision(first);
                if (m.group(2) != null) {
                    col.setScale(Integer.parseInt(m.group(2)));
                }
                if (m.group(3) != null) {
                    col.setCharUsed("CHAR".equalsIgnoreCase(m.group(3)) ? "C" : "B");
                }
            }
        } else {
            col.setNativeType(rawNative);
            // Match JDBC fallback path for unbounded PG varchar (character varying with no length modifier)
            if ("varchar".equals(rawLower)
                    || (fullTrimmed != null && fullTrimmed.equalsIgnoreCase("character varying"))) {
                col.setLength(Integer.MAX_VALUE);
                col.setCharLength(Integer.MAX_VALUE);
            }
        }
    }

    private static String probeOpenGaussCompatibility(Connection conn) {
        if (conn == null) {
            return null;
        }
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT datcompatibility FROM pg_database WHERE datname = current_database()");
             ResultSet rs = ps.executeQuery()) {
            if (rs.next()) {
                return trimNullable(rs.getString(1));
            }
        } catch (SQLException ignored) {
            rollbackQuietlyIfNeeded(conn);
        }
        try (PreparedStatement ps = conn.prepareStatement("SHOW sql_compatibility");
             ResultSet rs = ps.executeQuery()) {
            if (rs.next()) {
                return trimNullable(rs.getString(1));
            }
        } catch (SQLException ignored) {
            rollbackQuietlyIfNeeded(conn);
        }
        return null;
    }

    private void readPgColumnBatch(Connection conn, DbDialect dialect, boolean isPurePostgreSql, String openGaussCompat, String targetSchema,
                                   List<String> schemaCandidates, List<String> tableCandidates,
                                   String sql, Map<String, List<String>> pkMap,
                                   Set<String> wantedUpper,
                                   Map<String, TableMeta> outByUpper) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            bindPgCandidates(ps, schemaCandidates, tableCandidates);
            ps.setFetchSize(2000);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String tn = rs.getString(1);
                    String cn = rs.getString(2);
                    if (tn == null || cn == null) continue;
                    String tUpper = tn.toUpperCase();
                    if (wantedUpper != null && !wantedUpper.contains(tUpper)) continue;
                    TableMeta meta = outByUpper.get(tUpper);
                    if (meta == null) {
                        meta = new TableMeta();
                        meta.setSchema(targetSchema);
                        meta.setTableName(tn);
                        meta.setComment(trimNullable(rs.getString(7)));
                        List<String> pks = pkMap.get(tUpper);
                        if (pks != null) {
                            meta.getPrimaryKeys().addAll(pks);
                        }
                        outByUpper.put(tUpper, meta);
                    }
                    ColumnMeta col = new ColumnMeta();
                    col.setName(cn);
                    String fullType = rs.getString(3);
                    String typName = rs.getString(4);
                    applyPgTypeMetadata(col, fullType, typName);
                    if (!isPurePostgreSql && col.getCharUsed() == null) {
                        String resolvedCharUsed = OpenGaussDialect.resolveOpenGaussCharUsed(fullType, typName, openGaussCompat);
                        if (resolvedCharUsed != null) {
                            col.setCharUsed(resolvedCharUsed);
                        }
                    }
                    col.setNullable(!rs.getBoolean(5));
                    col.setComment(trimNullable(rs.getString(6)));
                    col.setDefaultValue(trimNullable(rs.getString(8)));
                    List<String> pks = pkMap.get(tUpper);
                    if (pks != null) {
                        for (String pk : pks) {
                            if (pk.equalsIgnoreCase(cn)) {
                                col.setPrimaryKey(true);
                                break;
                            }
                        }
                    }
                    populateJdbcAndCanonicalType(col, dialect, "POSTGRESQL");
                    // Pure PostgreSQL DATE has no time component (unlike openGauss A-mode DATE)
                    if (isPurePostgreSql && col.getJdbcType() == Types.DATE
                            && "date".equalsIgnoreCase(col.getNativeType())) {
                        col.setCanonicalType(CanonicalType.DATE);
                    }
                    meta.getColumns().add(col);
                }
            }
        }
    }

    private BatchInspectOutcome batchInspectMysql(MigDatasource ds, DbDialect dialect,
                                                  String schema, List<String> tables,
                                                  Map<String, TableMeta> outByUpper) {
        Connection acquired;
        try {
            acquired = dsManager.getConnection(ds);
            clearUnreachableDsCache(ds.getId());
        } catch (Exception e) {
            log.warn("Batch catalog connection failed for MySQL ({}): {}", schema, e.getMessage());
            markDatasourceUnreachable(ds, e.getMessage());
            return BatchInspectOutcome.CONNECTION_FAILED;
        }
        try (Connection conn = acquired) {
            String targetSchema = (schema != null && !schema.trim().isEmpty()) ? schema.trim() : conn.getCatalog();
            if (targetSchema == null || targetSchema.isEmpty()) {
                return BatchInspectOutcome.CATALOG_FALLBACK;
            }
            boolean isMariaDb = "MARIADB".equalsIgnoreCase(ds.getDbType());
            if (!isMariaDb) {
                try {
                    String prodVer = conn.getMetaData() != null ? conn.getMetaData().getDatabaseProductVersion() : null;
                    if (prodVer != null && prodVer.toLowerCase(Locale.ROOT).contains("mariadb")) {
                        isMariaDb = true;
                    }
                } catch (Throwable ignored) {
                }
            }

            boolean fullSchemaScan = tables.size() >= SCHEMA_FULL_SCAN_THRESHOLD;
            Set<String> wantedUpper = fullSchemaScan ? toUpperSet(tables) : null;
            int step = fullSchemaScan ? tables.size() : IN_CLAUSE_CHUNK;
            for (int start = 0; start < tables.size(); start += step) {
                List<String> chunk = fullSchemaScan
                        ? null
                        : tables.subList(start, Math.min(tables.size(), start + IN_CLAUSE_CHUNK));

                Map<String, String> tabCommentMap = new HashMap<String, String>();
                String tabSql = "SELECT table_name, table_comment FROM information_schema.TABLES "
                        + "WHERE table_schema = ?"
                        + (fullSchemaScan ? " " : (" AND table_name IN (" + buildPlaceholders(chunk.size()) + ") "))
                        + "AND table_comment IS NOT NULL AND table_comment <> ''";
                try (PreparedStatement ps = conn.prepareStatement(tabSql)) {
                    ps.setString(1, targetSchema);
                    if (chunk != null) {
                        for (int i = 0; i < chunk.size(); i++) {
                            ps.setString(i + 2, chunk.get(i));
                        }
                    }
                    ps.setFetchSize(2000);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            String tn = rs.getString(1);
                            if (tn == null) continue;
                            String tUpper = tn.toUpperCase();
                            if (wantedUpper != null && !wantedUpper.contains(tUpper)) continue;
                            String cm = trimNullable(rs.getString(2));
                            if (cm != null) {
                                tabCommentMap.put(tUpper, cm);
                            }
                        }
                    }
                } catch (SQLException ignored) {
                }

                String sql = "SELECT table_name, column_name, data_type, column_type, character_maximum_length, "
                        + "numeric_precision, numeric_scale, is_nullable, column_key, column_comment, column_default, extra "
                        + "FROM information_schema.COLUMNS "
                        + "WHERE table_schema = ?"
                        + (fullSchemaScan ? " " : (" AND table_name IN (" + buildPlaceholders(chunk.size()) + ") "))
                        + "ORDER BY table_name, ordinal_position";
                try (PreparedStatement ps = conn.prepareStatement(sql)) {
                    ps.setString(1, targetSchema);
                    if (chunk != null) {
                        for (int i = 0; i < chunk.size(); i++) {
                            ps.setString(i + 2, chunk.get(i));
                        }
                    }
                    ps.setFetchSize(2000);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            String tn = rs.getString(1);
                            String cn = rs.getString(2);
                            if (tn == null || cn == null) continue;
                            String tUpper = tn.toUpperCase();
                            if (wantedUpper != null && !wantedUpper.contains(tUpper)) continue;
                            TableMeta meta = outByUpper.get(tUpper);
                            if (meta == null) {
                                meta = new TableMeta();
                                meta.setSchema(targetSchema);
                                meta.setTableName(tn);
                                meta.setComment(tabCommentMap.get(tUpper));
                                outByUpper.put(tUpper, meta);
                            }
                            ColumnMeta col = new ColumnMeta();
                            col.setName(cn);
                            String dataType = rs.getString(3);
                            String colType = rs.getString(4);
                            col.setNativeType((colType != null && !colType.trim().isEmpty()) ? colType.trim() : dataType);
                            if (rs.getObject(5) != null) {
                                int len = (int) Math.min(Integer.MAX_VALUE, rs.getLong(5));
                                col.setLength(len);
                                col.setCharLength(len);
                            }
                            if (rs.getObject(6) != null) {
                                int prec = rs.getInt(6);
                                col.setPrecision(prec);
                                if (col.getLength() <= 0 && "bit".equalsIgnoreCase(dataType) && prec > 0) {
                                    col.setLength(prec);
                                }
                            }
                            if (rs.getObject(7) != null) col.setScale(rs.getInt(7));
                            col.setNullable(!"NO".equalsIgnoreCase(rs.getString(8)));
                            boolean isPk = "PRI".equalsIgnoreCase(rs.getString(9));
                            col.setPrimaryKey(isPk);
                            if (isPk) {
                                meta.getPrimaryKeys().add(cn);
                            }
                            col.setComment(trimNullable(rs.getString(10)));
                            String extra = rs.getString(12);
                            if (extra != null && extra.toLowerCase(Locale.ROOT).contains("auto_increment")) {
                                col.setAutoIncrement(true);
                            }
                            col.setDefaultValue(MySqlDialect.normalizeMysqlDefaultValue(
                                    rs.getString(11), dataType, extra, isMariaDb));
                            populateJdbcAndCanonicalType(col, dialect, "MYSQL");
                            meta.getColumns().add(col);
                        }
                    }
                }
            }
            return BatchInspectOutcome.SUCCESS;
        } catch (Exception e) {
            log.warn("Batch catalog inspect failed for MySQL ({}): {}", schema, e.getMessage());
            if (isConnectionLevelFailure(e)) {
                markDatasourceUnreachable(ds, e.getMessage());
                return BatchInspectOutcome.CONNECTION_FAILED;
            }
            return BatchInspectOutcome.CATALOG_FALLBACK;
        }
    }

    private static void populateJdbcAndCanonicalType(ColumnMeta col, DbDialect dialect, String dialectFamily) {
        int jdbcType = resolveJdbcTypeFromNative(col.getNativeType(), dialectFamily);
        if (jdbcType != 0) {
            col.setJdbcType(jdbcType);
        }
        CanonicalType ct = dialect.typeMapper().toCanonical(col);
        col.setCanonicalType(ct);
        if (col.getJdbcType() == 0) {
            col.setJdbcType(resolveJdbcTypeFromCanonical(ct));
        }
    }

    private static int resolveJdbcTypeFromNative(String nativeType, String dialectFamily) {
        if (nativeType == null || nativeType.trim().isEmpty()) {
            return 0;
        }
        String nt = nativeType.trim().toUpperCase(Locale.ROOT);
        // PG/openGauss array types (_int4, _text, _bytea, text[], etc.)
        if (nt.startsWith("_") || nt.endsWith("[]")) {
            return Types.ARRAY;
        }
        if ("MYSQL".equals(dialectFamily) && "TINYINT(1)".equals(nt)) {
            return Types.BIT;
        }
        int paren = nt.indexOf('(');
        String base = paren > 0 ? nt.substring(0, paren).trim() : nt;
        if (base.endsWith(" ZEROFILL")) {
            base = base.substring(0, base.length() - " ZEROFILL".length()).trim();
        }
        if (base.endsWith(" UNSIGNED")) {
            base = base.substring(0, base.length() - " UNSIGNED".length()).trim();
        }
        boolean isPg = "POSTGRESQL".equals(dialectFamily);

        if ("INTERVAL".equals(base) || base.startsWith("INTERVAL ")
                || "POINT".equals(base) || base.endsWith("RANGE")) {
            return Types.OTHER;
        }
        if ("TIMESTAMPTZ".equals(base) || (base.startsWith("TIMESTAMP") && nt.contains("TIME ZONE"))) {
            return Types.TIMESTAMP_WITH_TIMEZONE;
        }
        if (base.startsWith("TIMESTAMP") || "DATETIME".equals(base)) {
            return Types.TIMESTAMP;
        }
        if (base.startsWith("TIME") || "TIMETZ".equals(base)) {
            return Types.TIME;
        }
        if ("DATE".equals(base)) {
            return Types.DATE;
        }
        if ("BOOL".equals(base) || "BOOLEAN".equals(base)) {
            return Types.BOOLEAN;
        }
        if ("BIT".equals(base) || "VARBIT".equals(base) || "BIT VARYING".equals(base)) {
            return Types.BIT;
        }
        if ("TINYINT".equals(base) || "INT1".equals(base) || "BYTE".equals(base)) {
            return Types.TINYINT;
        }
        if ("SMALLINT".equals(base) || "INT2".equals(base) || "SMALLSERIAL".equals(base) || "YEAR".equals(base)) {
            return Types.SMALLINT;
        }
        if ("BIGINT".equals(base) || "INT8".equals(base) || "BIGSERIAL".equals(base)) {
            return Types.BIGINT;
        }
        if ("INT".equals(base) || "INTEGER".equals(base) || "INT4".equals(base) || "MEDIUMINT".equals(base)
                || "SERIAL".equals(base) || "PLS_INTEGER".equals(base) || "BINARY_INTEGER".equals(base)) {
            return Types.INTEGER;
        }
        if ("FLOAT4".equals(base) || "REAL".equals(base) || "BINARY_FLOAT".equals(base)) {
            return Types.REAL;
        }
        if ("FLOAT8".equals(base) || "DOUBLE".equals(base) || "DOUBLE PRECISION".equals(base) || "BINARY_DOUBLE".equals(base)) {
            return Types.DOUBLE;
        }
        if ("FLOAT".equals(base)) {
            return Types.FLOAT;
        }
        if ("NUMBER".equals(base) || "NUMERIC".equals(base) || "MONEY".equals(base)) {
            return Types.NUMERIC;
        }
        if ("DECIMAL".equals(base) || "DEC".equals(base) || "FIXED".equals(base)) {
            return Types.DECIMAL;
        }
        if ("LONG RAW".equals(base) || "LONGVARBINARY".equals(base)) {
            return Types.LONGVARBINARY;
        }
        if ("NCLOB".equals(base)) {
            return Types.NCLOB;
        }
        if ("CLOB".equals(base)) {
            return Types.CLOB;
        }
        if ("TEXT".equals(base)) {
            return isPg ? Types.VARCHAR : Types.LONGVARCHAR;
        }
        if ("TINYTEXT".equals(base) || "MEDIUMTEXT".equals(base) || "LONGTEXT".equals(base)
                || "LONGVARCHAR".equals(base) || "LONG".equals(base)) {
            return Types.LONGVARCHAR;
        }
        if ("BLOB".equals(base) || "TINYBLOB".equals(base) || "MEDIUMBLOB".equals(base) || "LONGBLOB".equals(base)
                || "BFILE".equals(base) || "IMAGE".equals(base)) {
            return Types.BLOB;
        }
        if ("BYTEA".equals(base)) {
            return Types.BINARY;
        }
        if ("VARBINARY".equals(base) || "RAW".equals(base)) {
            return Types.VARBINARY;
        }
        if ("BINARY".equals(base)) {
            return Types.BINARY;
        }
        if ("NVARCHAR".equals(base) || "NVARCHAR2".equals(base)) {
            return Types.NVARCHAR;
        }
        if ("NCHAR".equals(base)) {
            return Types.NCHAR;
        }
        if ("VARCHAR".equals(base) || "VARCHAR2".equals(base) || "CHARACTER VARYING".equals(base)
                || "NAME".equals(base) || "CITEXT".equals(base)) {
            return Types.VARCHAR;
        }
        if ("CHAR".equals(base) || "CHARACTER".equals(base) || "BPCHAR".equals(base)
                || "ENUM".equals(base) || "SET".equals(base)) {
            return Types.CHAR;
        }
        if ("UUID".equals(base) || "JSON".equals(base) || "JSONB".equals(base)
                || "XML".equals(base) || "INET".equals(base) || "CIDR".equals(base) || "MACADDR".equals(base)) {
            return isPg ? Types.OTHER : Types.VARCHAR;
        }
        return 0;
    }

    private static int resolveJdbcTypeFromCanonical(CanonicalType ct) {
        if (ct == null) {
            return Types.VARCHAR;
        }
        switch (ct) {
            case BOOLEAN: return Types.BOOLEAN;
            case TINYINT: return Types.TINYINT;
            case SMALLINT: return Types.SMALLINT;
            case INT: return Types.INTEGER;
            case BIGINT: return Types.BIGINT;
            case DECIMAL: return Types.NUMERIC;
            case FLOAT: return Types.FLOAT;
            case DOUBLE: return Types.DOUBLE;
            case DATE: return Types.DATE;
            case TIME: return Types.TIME;
            case TIMESTAMP:
            case TIMESTAMPTZ: return Types.TIMESTAMP;
            case BYTES: return Types.VARBINARY;
            case BLOB: return Types.BLOB;
            case TEXT: return Types.LONGVARCHAR;
            case STRING:
            default: return Types.VARCHAR;
        }
    }

    private static String buildPlaceholders(int count) {
        StringBuilder sb = new StringBuilder(count * 2);
        for (int i = 0; i < count; i++) {
            if (i > 0) sb.append(',');
            sb.append('?');
        }
        return sb.toString();
    }

    private static String trimNullable(String raw) {
        if (raw == null) return null;
        String t = raw.trim();
        return t.isEmpty() ? null : t;
    }

    private void putCacheIfFresh(String key, Object value, long expiresAtMs, long startEpoch) {
        if (cacheEpoch.get() != startEpoch) {
            return;
        }
        putCache(key, value, expiresAtMs);
    }

    private void putCache(String key, Object value, long expiresAtMs) {
        if (cache.size() >= MAX_CACHE_ENTRIES) {
            long now = System.currentTimeMillis();
            cache.entrySet().removeIf(e -> e.getValue().expiresAtMs <= now);
            if (cache.size() >= MAX_CACHE_ENTRIES) {
                // Evict oldest ~25% entries instead of wiping the entire warm cache
                List<Map.Entry<String, CacheEntry<?>>> entries = new ArrayList<Map.Entry<String, CacheEntry<?>>>(cache.entrySet());
                entries.sort(Comparator.comparingLong(e -> e.getValue().expiresAtMs));
                int toEvict = Math.max(1, entries.size() / 4);
                for (int i = 0; i < toEvict; i++) {
                    cache.remove(entries.get(i).getKey());
                }
            }
        }
        cache.put(key, new CacheEntry<Object>(value, expiresAtMs));
    }

    /**
     * Cached, high-speed batch secondary index inspection for N tables.
     * - Oracle / DM8: split single-view queries (prefers USER_* on own schema, ALL_* filters by table_owner), zero view JOINs or NOT EXISTS
     * - openGauss / PG: case-variant pg_index lookup with indisvalid filter
     * - MySQL: information_schema.STATISTICS batch query
     * - Large batches (>= SCHEMA_FULL_SCAN_THRESHOLD) use a single fixed schema scan filtered in Java
     * - Results (including empty lists) are cached under dsId|idx|... so evictDatasourceCache invalidates them automatically.
     */
    @SuppressWarnings("unchecked")
    public Map<String, List<SecondaryIndexMeta>> inspectSecondaryIndexesBatch(
            Long dsId, String schema, Collection<String> tableNames, boolean forceRefresh) {
        Map<String, List<SecondaryIndexMeta>> resultByUpper = new HashMap<String, List<SecondaryIndexMeta>>();
        if (dsId == null || tableNames == null || tableNames.isEmpty()) {
            return resultByUpper;
        }
        MigDatasource ds = datasourceService.getEntityRaw(dsId);
        String s = resolveEffectiveSchema(schema, ds.getDefaultSchema());
        String sUpper = s != null ? s.toUpperCase() : "";

        Set<String> seenUpper = new LinkedHashSet<String>();
        List<String> missing = new ArrayList<String>();
        for (String raw : tableNames) {
            if (raw == null || raw.trim().isEmpty()) continue;
            String clean = raw.trim();
            String u = clean.toUpperCase();
            if (!seenUpper.add(u)) continue;
            String cacheKey = dsId + "|idx|" + sUpper + "|" + u;
            if (!forceRefresh) {
                CacheEntry<?> hit = getFresh(cacheKey);
                if (hit != null && hit.value instanceof List) {
                    resultByUpper.put(u, (List<SecondaryIndexMeta>) hit.value);
                    continue;
                }
            }
            missing.add(clean);
        }

        if (missing.isEmpty()) {
            return resultByUpper;
        }

        if (!forceRefresh) {
            UnreachableDsEntry unreach = getActiveUnreachable(ds);
            if (unreach != null) {
                log.debug("Fast-failing batch index inspect for unreachable datasource #{} ({} tables): {}",
                        dsId, missing.size(), unreach.message);
                return resultByUpper;
            }
        }

        long startEpoch = cacheEpoch.get();
        String dbType = ds.getDbType() != null ? ds.getDbType().trim().toUpperCase() : "";
        Map<String, List<SecondaryIndexMeta>> fetchedByUpper = new HashMap<String, List<SecondaryIndexMeta>>();
        boolean batchOk = false;

        if ("ORACLE".equals(dbType) || "DM8".equals(dbType) || "DM".equals(dbType) || "DAMENG".equals(dbType)) {
            batchOk = batchInspectOracleOrDmIndexes(ds, dbType, s, missing, fetchedByUpper);
        } else if ("OPENGAUSS".equals(dbType) || "POSTGRESQL".equals(dbType) || "POSTGRES".equals(dbType)
                || "PG".equals(dbType) || "GAUSSDB".equals(dbType)) {
            batchOk = batchInspectPgOrOpenGaussIndexes(ds, s, missing, fetchedByUpper);
        } else if ("MYSQL".equals(dbType) || "MARIADB".equals(dbType)) {
            batchOk = batchInspectMysqlIndexes(ds, s, missing, fetchedByUpper);
        }

        if (!batchOk) {
            inspectSecondaryIndexesJdbcParallel(ds, dbType, s, missing, fetchedByUpper);
        }

        long expireAt = System.currentTimeMillis() + CACHE_TTL_MS;
        for (String tbl : missing) {
            String u = tbl.toUpperCase();
            List<SecondaryIndexMeta> list = fetchedByUpper.get(u);
            List<SecondaryIndexMeta> normalized = (list != null && !list.isEmpty())
                    ? Collections.unmodifiableList(list)
                    : Collections.<SecondaryIndexMeta>emptyList();
            putCacheIfFresh(dsId + "|idx|" + sUpper + "|" + u, normalized, expireAt, startEpoch);
            resultByUpper.put(u, normalized);
        }
        return resultByUpper;
    }

    private boolean batchInspectOracleOrDmIndexes(MigDatasource ds, String dbType, String schema,
                                                  List<String> tables,
                                                  Map<String, List<SecondaryIndexMeta>> outByUpper) {
        try (Connection conn = dsManager.getConnection(ds)) {
            String owner = resolveUpperOwner(conn, schema);
            if (owner == null || owner.isEmpty()) {
                return false;
            }
            String loginUser = resolveLoginUserUpper(conn);
            boolean preferUserViews = "ORACLE".equals(dbType) && loginUser != null && loginUser.equalsIgnoreCase(owner);

            boolean fullSchemaScan = tables.size() >= SCHEMA_FULL_SCAN_THRESHOLD;
            Set<String> wantedUpper = fullSchemaScan ? toUpperSet(tables) : null;

            if (fullSchemaScan) {
                boolean ranUser = false;
                if (preferUserViews) {
                    ranUser = runOracleOrDmIndexChunk(conn, owner, true, null, wantedUpper, outByUpper);
                }
                if (!ranUser) {
                    if (!runOracleOrDmIndexChunk(conn, owner, false, null, wantedUpper, outByUpper)) {
                        return false;
                    }
                }
            } else {
                for (int start = 0; start < tables.size(); start += IN_CLAUSE_CHUNK) {
                    List<String> chunk = tables.subList(start, Math.min(tables.size(), start + IN_CLAUSE_CHUNK));
                    boolean ranUser = false;
                    if (preferUserViews) {
                        ranUser = runOracleOrDmIndexChunk(conn, owner, true, chunk, null, outByUpper);
                    }
                    if (!ranUser) {
                        if (!runOracleOrDmIndexChunk(conn, owner, false, chunk, null, outByUpper)) {
                            return false;
                        }
                    }
                }
            }
            return true;
        } catch (Exception e) {
            log.warn("Batch index inspect failed for {} ({}): {}", dbType, schema, e.getMessage());
            return false;
        }
    }

    /**
     * Pure single-view Oracle / DM8 index queries merged in Java (zero multi-ALL_* view JOINs or NOT EXISTS):
     * 1) {prefix}constraints (constraint_type = 'P') -> exact PK constraint/index names
     * 2) {prefix}indexes (filtered by table_owner on ALL_*) -> index uniqueness & type
     * 3) {prefix}ind_columns (filtered by table_owner on ALL_*) -> ordered columns
     */
    private boolean runOracleOrDmIndexChunk(Connection conn, String owner, boolean useUserViews,
                                            List<String> chunk, Set<String> wantedUpper,
                                            Map<String, List<SecondaryIndexMeta>> outByUpper) {
        boolean fullSchemaScan = (chunk == null);
        String prefix = useUserViews ? "user_" : "all_";
        String ownerAnd = useUserViews ? "" : "owner = ? AND ";
        String tableOwnerWhere = useUserViews ? "" : "WHERE table_owner = ? ";
        String tableOwnerAnd = useUserViews ? "" : "table_owner = ? AND ";
        String tableInClause = fullSchemaScan ? "" : ("table_name IN (" + buildPlaceholders(chunk.size()) + ") ");

        // 1. Collect exact PK constraint_name / index_name pairs
        Set<String> pkIdxKeys = new HashSet<String>();
        String pkWithIdxSql = "SELECT table_name, constraint_name, index_name FROM " + prefix + "constraints WHERE "
                + ownerAnd + "constraint_type = 'P'" + (fullSchemaScan ? "" : (" AND " + tableInClause));
        try (PreparedStatement ps = conn.prepareStatement(pkWithIdxSql)) {
            bindOwnerAndTables(ps, useUserViews ? null : owner, chunk);
            ps.setFetchSize(2000);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String tn = rs.getString(1);
                    if (tn == null) continue;
                    String tUpper = tn.toUpperCase();
                    if (wantedUpper != null && !wantedUpper.contains(tUpper)) continue;
                    String cn = rs.getString(2);
                    String in = rs.getString(3);
                    if (cn != null) pkIdxKeys.add(tUpper + "\u0000" + cn.toUpperCase());
                    if (in != null) pkIdxKeys.add(tUpper + "\u0000" + in.toUpperCase());
                }
            }
        } catch (SQLException e) {
            // Fallback when a dialect variant omits index_name on *_constraints
            String pkFallbackSql = "SELECT table_name, constraint_name FROM " + prefix + "constraints WHERE "
                    + ownerAnd + "constraint_type = 'P'" + (fullSchemaScan ? "" : (" AND " + tableInClause));
            try (PreparedStatement ps = conn.prepareStatement(pkFallbackSql)) {
                bindOwnerAndTables(ps, useUserViews ? null : owner, chunk);
                ps.setFetchSize(2000);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String tn = rs.getString(1);
                        String cn = rs.getString(2);
                        if (tn == null || cn == null) continue;
                        String tUpper = tn.toUpperCase();
                        if (wantedUpper != null && !wantedUpper.contains(tUpper)) continue;
                        pkIdxKeys.add(tUpper + "\u0000" + cn.toUpperCase());
                    }
                }
            } catch (SQLException ignored) {
            }
        }

        // 2. Single-view query on *_indexes (filter by table_owner on ALL_INDEXES to never miss cross-owner indexes)
        Map<String, SecondaryIndexMeta> idxByCompositeKey = new LinkedHashMap<String, SecondaryIndexMeta>();
        Map<String, List<SecondaryIndexMeta>> byTable = new LinkedHashMap<String, List<SecondaryIndexMeta>>();
        String idxWhere = fullSchemaScan
                ? tableOwnerWhere
                : ("WHERE " + tableOwnerAnd + tableInClause);
        String idxSql = useUserViews
                ? ("SELECT table_name, index_name, uniqueness, index_type FROM user_indexes " + idxWhere + "ORDER BY table_name, index_name")
                : ("SELECT table_name, index_name, uniqueness, index_type, owner FROM all_indexes " + idxWhere + "ORDER BY table_name, index_name");
        try (PreparedStatement ps = conn.prepareStatement(idxSql)) {
            bindOwnerAndTables(ps, useUserViews ? null : owner, chunk);
            ps.setFetchSize(2000);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String tn = rs.getString(1);
                    String idxName = rs.getString(2);
                    if (tn == null || idxName == null) continue;
                    String tUpper = tn.toUpperCase();
                    if (wantedUpper != null && !wantedUpper.contains(tUpper)) continue;
                    String idxUpper = idxName.toUpperCase();
                    if (pkIdxKeys.contains(tUpper + "\u0000" + idxUpper)) continue;
                    String idxType = rs.getString(4);
                    if (idxType != null) {
                        String itUpper = idxType.toUpperCase();
                        if (itUpper.contains("LOB") || itUpper.contains("DOMAIN") || itUpper.contains("IOT - TOP")) {
                            continue;
                        }
                    }
                    boolean unique = "UNIQUE".equalsIgnoreCase(rs.getString(3));
                    String idxOwnerUpper = useUserViews ? owner : (rs.getString(5) != null ? rs.getString(5).toUpperCase() : owner);
                    String compositeKey = tUpper + "\u0000" + idxOwnerUpper + "\u0000" + idxUpper;
                    SecondaryIndexMeta meta = new SecondaryIndexMeta(idxName, unique);
                    idxByCompositeKey.put(compositeKey, meta);
                    // Also index without owner as fallback key if index_owner differs in DM8
                    idxByCompositeKey.putIfAbsent(tUpper + "\u0000\u0000" + idxUpper, meta);
                    byTable.computeIfAbsent(tUpper, k -> new ArrayList<SecondaryIndexMeta>()).add(meta);
                }
            }
        } catch (SQLException e) {
            log.debug("Single-view {}indexes query failed ({}): {}", prefix, owner, e.getMessage());
            return false;
        }

        if (idxByCompositeKey.isEmpty()) {
            return true;
        }

        // 3. Single-view query on *_ind_columns (including descend sort order)
        String colWhere = fullSchemaScan
                ? tableOwnerWhere
                : ("WHERE " + tableOwnerAnd + tableInClause);
        String colSql = useUserViews
                ? ("SELECT table_name, index_name, column_name, column_position, descend FROM user_ind_columns " + colWhere + "ORDER BY table_name, index_name, column_position")
                : ("SELECT table_name, index_name, column_name, column_position, descend, index_owner FROM all_ind_columns " + colWhere + "ORDER BY table_name, index_name, column_position");
        Map<SecondaryIndexMeta, List<IndexColOrder>> colOrders = new HashMap<SecondaryIndexMeta, List<IndexColOrder>>();
        boolean hasHiddenSysCols = false;
        try (PreparedStatement ps = conn.prepareStatement(colSql)) {
            bindOwnerAndTables(ps, useUserViews ? null : owner, chunk);
            ps.setFetchSize(2000);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String tn = rs.getString(1);
                    String idxName = rs.getString(2);
                    String colName = rs.getString(3);
                    if (tn == null || idxName == null || colName == null) continue;
                    String tUpper = tn.toUpperCase();
                    if (wantedUpper != null && !wantedUpper.contains(tUpper)) continue;
                    int pos = rs.getInt(4);
                    boolean desc = "DESC".equalsIgnoreCase(rs.getString(5));
                    String idxOwnerUpper = useUserViews ? owner : (rs.getString(6) != null ? rs.getString(6).toUpperCase() : owner);
                    String idxUpper = idxName.toUpperCase();
                    SecondaryIndexMeta meta = idxByCompositeKey.get(tUpper + "\u0000" + idxOwnerUpper + "\u0000" + idxUpper);
                    if (meta == null) {
                        meta = idxByCompositeKey.get(tUpper + "\u0000\u0000" + idxUpper);
                    }
                    if (meta != null) {
                        if (colName.toUpperCase().startsWith("SYS_NC") && colName.endsWith("$")) {
                            hasHiddenSysCols = true;
                        }
                        colOrders.computeIfAbsent(meta, k -> new ArrayList<IndexColOrder>())
                                .add(new IndexColOrder(pos, colName, desc));
                    }
                }
            }
        } catch (SQLException e) {
            log.debug("Single-view {}ind_columns query failed ({}): {}", prefix, owner, e.getMessage());
            return false;
        }

        // 3b. Only when hidden SYS_NC...$ columns exist (Oracle stores DESC index columns as hidden expressions),
        // load *_ind_expressions in a single view query to recover real column names for DESC indexes.
        Map<String, String> indExprByKey = new HashMap<String, String>();
        if (hasHiddenSysCols) {
            String exprSql = useUserViews
                    ? ("SELECT table_name, index_name, column_position, column_expression FROM user_ind_expressions " + colWhere)
                    : ("SELECT table_name, index_name, column_position, column_expression, index_owner FROM all_ind_expressions " + colWhere);
            try (PreparedStatement ps = conn.prepareStatement(exprSql)) {
                bindOwnerAndTables(ps, useUserViews ? null : owner, chunk);
                ps.setFetchSize(2000);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String tn = rs.getString(1);
                        String idxName = rs.getString(2);
                        int pos = rs.getInt(3);
                        String expr = trimNullable(rs.getString(4));
                        if (tn == null || idxName == null || expr == null) continue;
                        String tUpper = tn.toUpperCase();
                        if (wantedUpper != null && !wantedUpper.contains(tUpper)) continue;
                        String key = tUpper + "\u0000" + idxName.toUpperCase() + "\u0000" + pos;
                        indExprByKey.put(key, expr);
                    }
                }
            } catch (SQLException ignored) {
            }
        }

        for (Map.Entry<String, List<SecondaryIndexMeta>> te : byTable.entrySet()) {
            String tUpper = te.getKey();
            List<SecondaryIndexMeta> valid = new ArrayList<SecondaryIndexMeta>();
            for (SecondaryIndexMeta meta : te.getValue()) {
                List<IndexColOrder> orders = colOrders.get(meta);
                if (orders == null || orders.isEmpty()) continue;
                orders.sort(Comparator.comparingInt(o -> o.ordinal));
                boolean hasComplexExprCol = false;
                for (IndexColOrder ico : orders) {
                    String resolvedCol = ico.columnName;
                    // Oracle stores DESC index columns as virtual hidden columns (SYS_NC000xx$) with simple quoted column expression
                    if (resolvedCol.toUpperCase().startsWith("SYS_NC") && resolvedCol.endsWith("$")) {
                        String expr = indExprByKey.get(tUpper + "\u0000" + meta.getName().toUpperCase() + "\u0000" + ico.ordinal);
                        String simpleCol = extractSimpleOracleIndexColumn(expr);
                        if (simpleCol != null) {
                            resolvedCol = simpleCol;
                        } else {
                            hasComplexExprCol = true;
                            break;
                        }
                    }
                    meta.addColumn(resolvedCol, ico.desc);
                }
                if (!hasComplexExprCol && !meta.getColumns().isEmpty()) {
                    valid.add(meta);
                }
            }
            if (!valid.isEmpty()) {
                outByUpper.computeIfAbsent(tUpper, k -> new ArrayList<SecondaryIndexMeta>()).addAll(valid);
            }
        }
        return true;
    }

    private static String extractSimpleOracleIndexColumn(String expr) {
        if (expr == null) return null;
        String s = expr.trim();
        while (s.startsWith("(") && s.endsWith(")")) {
            s = s.substring(1, s.length() - 1).trim();
        }
        if (s.startsWith("\"") && s.endsWith("\"") && s.length() >= 2) {
            String inner = s.substring(1, s.length() - 1);
            if (!inner.contains("\"") && inner.matches("[A-Za-z0-9_$#]+")) {
                return inner;
            }
            return null;
        }
        if (s.matches("[A-Za-z][A-Za-z0-9_$#]*")) {
            return s;
        }
        return null;
    }

    private boolean batchInspectPgOrOpenGaussIndexes(MigDatasource ds, String schema,
                                                     List<String> tables,
                                                     Map<String, List<SecondaryIndexMeta>> outByUpper) {
        try (Connection conn = dsManager.getConnection(ds)) {
            String targetSchema = (schema != null && !schema.trim().isEmpty())
                    ? schema.trim()
                    : (conn.getSchema() != null ? conn.getSchema().trim() : "public");
            List<String> schemaCandidates = collectCaseVariants(Collections.singletonList(targetSchema));
            String schemaPlaceholders = buildPlaceholders(schemaCandidates.size());

            boolean fullSchemaScan = tables.size() >= SCHEMA_FULL_SCAN_THRESHOLD;
            Set<String> wantedUpper = fullSchemaScan ? toUpperSet(tables) : null;
            int step = fullSchemaScan ? tables.size() : IN_CLAUSE_CHUNK;

            for (int start = 0; start < tables.size(); start += step) {
                List<String> chunk = fullSchemaScan
                        ? null
                        : tables.subList(start, Math.min(tables.size(), start + IN_CLAUSE_CHUNK));
                List<String> tableCandidates = fullSchemaScan ? Collections.<String>emptyList() : collectCaseVariants(chunk);
                String tableClause = fullSchemaScan
                        ? "AND t.relkind IN ('r', 'p') "
                        : ("AND t.relname IN (" + buildPlaceholders(tableCandidates.size()) + ") ");

                // Exclude partial indexes (indpred IS NULL), expression indexes (indexprs IS NULL and no 0 in indkey),
                // and slice INCLUDE covering columns via indnkeyatts (PG 11+) with clean fallback for openGauss / PG 9.2.4.
                String sqlWithKeyAtts = "SELECT t.relname, i.relname, ix.indisunique, a.attname, a.attnum, "
                        + "ix.indkey::text, ix.indoption::text, ix.indnkeyatts "
                        + "FROM pg_index ix "
                        + "JOIN pg_class t ON t.oid = ix.indrelid "
                        + "JOIN pg_class i ON i.oid = ix.indexrelid "
                        + "JOIN pg_namespace n ON n.oid = t.relnamespace "
                        + "JOIN pg_attribute a ON a.attrelid = t.oid AND a.attnum = ANY(ix.indkey) "
                        + "WHERE n.nspname IN (" + schemaPlaceholders + ") " + tableClause
                        + "AND NOT ix.indisprimary AND ix.indisvalid "
                        + "AND ix.indpred IS NULL "
                        + "AND ix.indexprs IS NULL "
                        + "AND NOT (0 = ANY(ix.indkey::int2[])) "
                        + "ORDER BY t.relname, i.relname";
                String sqlLegacyPg = "SELECT t.relname, i.relname, ix.indisunique, a.attname, a.attnum, "
                        + "ix.indkey::text, ix.indoption::text, NULL AS indnkeyatts "
                        + "FROM pg_index ix "
                        + "JOIN pg_class t ON t.oid = ix.indrelid "
                        + "JOIN pg_class i ON i.oid = ix.indexrelid "
                        + "JOIN pg_namespace n ON n.oid = t.relnamespace "
                        + "JOIN pg_attribute a ON a.attrelid = t.oid AND a.attnum = ANY(ix.indkey) "
                        + "WHERE n.nspname IN (" + schemaPlaceholders + ") " + tableClause
                        + "AND NOT ix.indisprimary AND ix.indisvalid "
                        + "AND ix.indpred IS NULL "
                        + "AND ix.indexprs IS NULL "
                        + "ORDER BY t.relname, i.relname";

                Map<String, Map<String, List<IndexColOrder>>> tmpByTbl = new LinkedHashMap<String, Map<String, List<IndexColOrder>>>();
                Map<String, Map<String, Boolean>> uniqByTbl = new HashMap<String, Map<String, Boolean>>();
                Set<String> invalidIndexes = new HashSet<String>();
                try {
                    readPgIndexChunk(conn, schemaCandidates, tableCandidates, sqlWithKeyAtts,
                            wantedUpper, tmpByTbl, uniqByTbl, invalidIndexes);
                } catch (SQLException keyAttErr) {
                    if (isConnectionLevelFailure(keyAttErr)) {
                        throw keyAttErr;
                    }
                    rollbackQuietlyIfNeeded(conn);
                    tmpByTbl.clear();
                    uniqByTbl.clear();
                    invalidIndexes.clear();
                    log.debug("PG/openGauss indnkeyatts index query unavailable ({}), falling back to PG 9.x compatible query",
                            keyAttErr.getMessage());
                    readPgIndexChunk(conn, schemaCandidates, tableCandidates, sqlLegacyPg,
                            wantedUpper, tmpByTbl, uniqByTbl, invalidIndexes);
                }
                for (Map.Entry<String, Map<String, List<IndexColOrder>>> te : tmpByTbl.entrySet()) {
                    String tUpper = te.getKey();
                    Map<String, Boolean> uMap = uniqByTbl.get(tUpper);
                    List<SecondaryIndexMeta> list = outByUpper.computeIfAbsent(tUpper, k -> new ArrayList<SecondaryIndexMeta>());
                    for (Map.Entry<String, List<IndexColOrder>> ie : te.getValue().entrySet()) {
                        if (invalidIndexes.contains(tUpper + "\u0000" + ie.getKey())) {
                            continue;
                        }
                        ie.getValue().sort(Comparator.comparingInt(o -> o.ordinal));
                        SecondaryIndexMeta im = new SecondaryIndexMeta(ie.getKey(), uMap != null && Boolean.TRUE.equals(uMap.get(ie.getKey())));
                        for (IndexColOrder ico : ie.getValue()) {
                            im.addColumn(ico.columnName, ico.desc);
                        }
                        if (!im.getColumns().isEmpty()) {
                            list.add(im);
                        }
                    }
                }
            }
            return true;
        } catch (Exception e) {
            log.warn("Batch index inspect failed for PG/openGauss ({}): {}", schema, e.getMessage());
            return false;
        }
    }

    private void readPgIndexChunk(Connection conn, List<String> schemaCandidates, List<String> tableCandidates,
                                  String sql, Set<String> wantedUpper,
                                  Map<String, Map<String, List<IndexColOrder>>> tmpByTbl,
                                  Map<String, Map<String, Boolean>> uniqByTbl,
                                  Set<String> invalidIndexes) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            bindPgCandidates(ps, schemaCandidates, tableCandidates);
            ps.setFetchSize(2000);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String tbl = rs.getString(1);
                    String idxName = rs.getString(2);
                    boolean unique = rs.getBoolean(3);
                    String col = rs.getString(4);
                    int attnum = rs.getInt(5);
                    String indkeyText = rs.getString(6);
                    String indoptText = rs.getString(7);
                    Object keyAttsObj = rs.getObject(8);
                    int indnkeyatts = (keyAttsObj instanceof Number) ? ((Number) keyAttsObj).intValue() : 0;
                    if (tbl == null || idxName == null || col == null) continue;
                    String tUpper = tbl.toUpperCase();
                    if (wantedUpper != null && !wantedUpper.contains(tUpper)) continue;
                    // Defensive check: reject entire index if any expression slot (attnum=0) exists in indkey
                    if (pgIndkeyHasExpression(indkeyText)) {
                        invalidIndexes.add(tUpper + "\u0000" + idxName);
                        continue;
                    }
                    int ord = resolvePgIndkeyPosition(indkeyText, attnum);
                    if (ord < 0 || ord == Integer.MAX_VALUE) {
                        continue;
                    }
                    // PG 11+ INCLUDE (covering) columns sit at positions >= indnkeyatts and must NOT become key columns
                    if (indnkeyatts > 0 && ord >= indnkeyatts) {
                        continue;
                    }
                    boolean desc = resolvePgIndoptionDesc(indoptText, ord);
                    uniqByTbl.computeIfAbsent(tUpper, k -> new HashMap<String, Boolean>()).put(idxName, unique);
                    tmpByTbl.computeIfAbsent(tUpper, k -> new LinkedHashMap<String, List<IndexColOrder>>())
                            .computeIfAbsent(idxName, k -> new ArrayList<IndexColOrder>())
                            .add(new IndexColOrder(ord, col, desc));
                }
            }
        }
    }

    private boolean batchInspectMysqlIndexes(MigDatasource ds, String schema,
                                             List<String> tables,
                                             Map<String, List<SecondaryIndexMeta>> outByUpper) {
        try (Connection conn = dsManager.getConnection(ds)) {
            String targetSchema = (schema != null && !schema.trim().isEmpty()) ? schema.trim() : conn.getCatalog();
            if (targetSchema == null || targetSchema.isEmpty()) {
                return false;
            }
            boolean fullSchemaScan = tables.size() >= SCHEMA_FULL_SCAN_THRESHOLD;
            Set<String> wantedUpper = fullSchemaScan ? toUpperSet(tables) : null;
            int step = fullSchemaScan ? tables.size() : IN_CLAUSE_CHUNK;

            for (int start = 0; start < tables.size(); start += step) {
                List<String> chunk = fullSchemaScan
                        ? null
                        : tables.subList(start, Math.min(tables.size(), start + IN_CLAUSE_CHUNK));
                String sql = "SELECT table_name, index_name, non_unique, column_name, seq_in_index, index_type, collation "
                        + "FROM information_schema.STATISTICS "
                        + "WHERE table_schema = ?"
                        + (fullSchemaScan ? " " : (" AND table_name IN (" + buildPlaceholders(chunk.size()) + ") "))
                        + "AND index_name <> 'PRIMARY' "
                        + "ORDER BY table_name, index_name, seq_in_index";

                Map<String, Map<String, SecondaryIndexMeta>> tmpByTbl = new LinkedHashMap<String, Map<String, SecondaryIndexMeta>>();
                Set<String> invalidIndexes = new HashSet<String>();
                try (PreparedStatement ps = conn.prepareStatement(sql)) {
                    ps.setString(1, targetSchema);
                    if (chunk != null) {
                        for (int i = 0; i < chunk.size(); i++) {
                            ps.setString(i + 2, chunk.get(i));
                        }
                    }
                    ps.setFetchSize(2000);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            String tbl = rs.getString(1);
                            String idxName = rs.getString(2);
                            if (tbl == null || idxName == null) continue;
                            String tUpper = tbl.toUpperCase();
                            if (wantedUpper != null && !wantedUpper.contains(tUpper)) continue;
                            String idxKey = tUpper + "\u0000" + idxName;
                            String indexType = rs.getString(6);
                            // Skip non-B-tree indexes (FULLTEXT, SPATIAL, RTREE, etc.)
                            if (indexType != null && !indexType.trim().isEmpty()
                                    && !"BTREE".equalsIgnoreCase(indexType.trim())) {
                                invalidIndexes.add(idxKey);
                                continue;
                            }
                            String col = rs.getString(4);
                            // MySQL 8.0 functional index column has column_name IS NULL: drop ENTIRE index so prefix is never promoted to a broken UNIQUE index
                            if (col == null || col.trim().isEmpty()) {
                                invalidIndexes.add(idxKey);
                                continue;
                            }
                            if (invalidIndexes.contains(idxKey)) {
                                continue;
                            }
                            boolean unique = rs.getInt(3) == 0;
                            String collation = rs.getString(7);
                            boolean desc = collation != null && "D".equalsIgnoreCase(collation.trim());
                            Map<String, SecondaryIndexMeta> tblMap = tmpByTbl.computeIfAbsent(
                                    tUpper, k -> new LinkedHashMap<String, SecondaryIndexMeta>());
                            SecondaryIndexMeta im = tblMap.computeIfAbsent(idxName, k -> new SecondaryIndexMeta(idxName, unique));
                            im.addColumn(col, desc);
                        }
                    }
                }
                for (Map.Entry<String, Map<String, SecondaryIndexMeta>> te : tmpByTbl.entrySet()) {
                    String tUpper = te.getKey();
                    List<SecondaryIndexMeta> list = outByUpper.computeIfAbsent(tUpper, k -> new ArrayList<SecondaryIndexMeta>());
                    for (Map.Entry<String, SecondaryIndexMeta> ie : te.getValue().entrySet()) {
                        if (invalidIndexes.contains(tUpper + "\u0000" + ie.getKey())) {
                            continue;
                        }
                        if (!ie.getValue().getColumns().isEmpty()) {
                            list.add(ie.getValue());
                        }
                    }
                }
            }
            return true;
        } catch (Exception e) {
            log.warn("Batch index inspect failed for MySQL ({}): {}", schema, e.getMessage());
            return false;
        }
    }

    private void inspectSecondaryIndexesJdbcParallel(MigDatasource ds, String dbType, String schema,
                                                     List<String> tables,
                                                     Map<String, List<SecondaryIndexMeta>> outByUpper) {
        if (tables.size() == 1) {
            try (Connection conn = dsManager.getConnection(ds)) {
                List<SecondaryIndexMeta> list = inspectSingleTableIndexesJdbc(conn, dbType, schema, tables.get(0));
                if (!list.isEmpty()) {
                    outByUpper.put(tables.get(0).toUpperCase(), list);
                }
            } catch (Exception e) {
                log.debug("JDBC getIndexInfo fallback failed for {}: {}", tables.get(0), e.getMessage());
            }
            return;
        }
        int poolSize = Math.min(6, Math.max(1, tables.size()));
        boolean ownExec = (sharedIoExecutor == null);
        ExecutorService exec = ownExec ? Executors.newFixedThreadPool(poolSize) : sharedIoExecutor;
        Map<String, List<SecondaryIndexMeta>> concurrentOut = new ConcurrentHashMap<String, List<SecondaryIndexMeta>>();
        List<Future<?>> futures = new ArrayList<Future<?>>(tables.size());
        try {
            for (final String tbl : tables) {
                futures.add(exec.submit(new Runnable() {
                    @Override
                    public void run() {
                        try (Connection conn = dsManager.getConnection(ds)) {
                            List<SecondaryIndexMeta> list = inspectSingleTableIndexesJdbc(conn, dbType, schema, tbl);
                            if (!list.isEmpty()) {
                                concurrentOut.put(tbl.toUpperCase(), list);
                            }
                        } catch (Exception ignored) {
                        }
                    }
                }));
            }
            for (Future<?> f : futures) {
                try {
                    f.get();
                } catch (Exception ignored) {
                }
            }
        } finally {
            if (ownExec) {
                exec.shutdownNow();
            }
        }
        outByUpper.putAll(concurrentOut);
    }

    private List<SecondaryIndexMeta> inspectSingleTableIndexesJdbc(Connection conn, String dbType, String schema, String table) {
        List<SecondaryIndexMeta> list = new ArrayList<SecondaryIndexMeta>();
        try {
            DatabaseMetaData md = conn.getMetaData();
            String s = (schema != null && !schema.trim().isEmpty()) ? schema.trim() : null;
            String catalogArg = null;
            String schemaArg = s;
            String tableArg = table;
            if ("MYSQL".equals(dbType) || "MARIADB".equals(dbType)) {
                catalogArg = s != null ? s : conn.getCatalog();
                schemaArg = null;
            } else if ("ORACLE".equals(dbType) || "DM8".equals(dbType) || "DM".equals(dbType) || "DAMENG".equals(dbType)) {
                schemaArg = s != null ? s.toUpperCase() : null;
                tableArg = table != null ? table.toUpperCase() : null;
            }
            list = readJdbcIndexInfo(md, catalogArg, schemaArg, tableArg);
            if (list.isEmpty() && tableArg != null && !tableArg.equals(table)) {
                list = readJdbcIndexInfo(md, catalogArg, s, table);
            }
        } catch (Exception e) {
            log.debug("getIndexInfo skipped for {}.{}: {}", schema, table, e.getMessage());
        }
        return list;
    }

    private List<SecondaryIndexMeta> readJdbcIndexInfo(DatabaseMetaData md, String catalog, String schema, String table) throws SQLException {
        List<SecondaryIndexMeta> list = new ArrayList<SecondaryIndexMeta>();
        try (ResultSet rs = md.getIndexInfo(catalog, schema, table, false, true)) {
            Map<String, List<IndexColOrder>> tmp = new LinkedHashMap<String, List<IndexColOrder>>();
            Map<String, Boolean> uniqMap = new LinkedHashMap<String, Boolean>();
            Set<String> invalidIndexes = new HashSet<String>();
            while (rs.next()) {
                short type = rs.getShort("TYPE");
                if (type == DatabaseMetaData.tableIndexStatistic) continue;
                String idxName = rs.getString("INDEX_NAME");
                if (idxName == null) continue;
                String colName = rs.getString("COLUMN_NAME");
                if (colName == null || colName.trim().isEmpty()) {
                    invalidIndexes.add(idxName);
                    continue;
                }
                boolean nonUnique = rs.getBoolean("NON_UNIQUE");
                short ord = rs.getShort("ORDINAL_POSITION");
                boolean desc = "D".equalsIgnoreCase(rs.getString("ASC_OR_DESC"));
                uniqMap.put(idxName, !nonUnique);
                tmp.computeIfAbsent(idxName, k -> new ArrayList<IndexColOrder>())
                        .add(new IndexColOrder(ord, colName, desc));
            }
            for (Map.Entry<String, List<IndexColOrder>> e : tmp.entrySet()) {
                if (invalidIndexes.contains(e.getKey())) continue;
                e.getValue().sort(Comparator.comparingInt(o -> o.ordinal));
                SecondaryIndexMeta im = new SecondaryIndexMeta(e.getKey(), Boolean.TRUE.equals(uniqMap.get(e.getKey())));
                for (IndexColOrder ico : e.getValue()) {
                    im.addColumn(ico.columnName, ico.desc);
                }
                if (!im.getColumns().isEmpty()) {
                    list.add(im);
                }
            }
        }
        return list;
    }

    static List<Integer> parsePgIntList(String text) {
        if (text == null || text.trim().isEmpty()) {
            return Collections.emptyList();
        }
        String[] parts = text.trim().split("[^0-9-]+");
        List<Integer> nums = new ArrayList<Integer>(parts.length);
        for (String p : parts) {
            if (p.isEmpty()) continue;
            try {
                nums.add(Integer.parseInt(p));
            } catch (NumberFormatException ignored) {
            }
        }
        return nums;
    }

    static boolean pgIndkeyHasExpression(String indkeyText) {
        for (Integer v : parsePgIntList(indkeyText)) {
            if (v != null && v.intValue() == 0) {
                return true;
            }
        }
        return false;
    }

    static int resolvePgIndkeyPosition(String indkeyText, int attnum) {
        List<Integer> nums = parsePgIntList(indkeyText);
        if (nums.isEmpty()) {
            return attnum;
        }
        for (int i = 0; i < nums.size(); i++) {
            if (nums.get(i).intValue() == attnum) {
                return i;
            }
        }
        return Integer.MAX_VALUE;
    }

    static boolean resolvePgIndoptionDesc(String indoptText, int pos) {
        if (pos < 0) {
            return false;
        }
        List<Integer> nums = parsePgIntList(indoptText);
        if (pos >= nums.size()) {
            return false;
        }
        return (nums.get(pos).intValue() & 1) != 0;
    }

    private static class IndexColOrder {
        final int ordinal;
        final String columnName;
        final boolean desc;
        IndexColOrder(int ordinal, String columnName) {
            this(ordinal, columnName, false);
        }
        IndexColOrder(int ordinal, String columnName, boolean desc) {
            this.ordinal = ordinal;
            this.columnName = columnName;
            this.desc = desc;
        }
    }

    public static class SecondaryIndexMeta {
        private final String name;
        private final boolean unique;
        private final List<String> columns = new ArrayList<String>();
        private final List<Boolean> descFlags = new ArrayList<Boolean>();

        public SecondaryIndexMeta(String name, boolean unique) {
            this.name = name;
            this.unique = unique;
        }

        public String getName() {
            return name;
        }

        public boolean isUnique() {
            return unique;
        }

        public List<String> getColumns() {
            return columns;
        }

        public List<Boolean> getDescFlags() {
            return descFlags;
        }

        public void addColumn(String colName, boolean desc) {
            this.columns.add(colName);
            this.descFlags.add(desc);
        }

        public boolean isColumnDesc(int idx) {
            return idx >= 0 && idx < descFlags.size() && Boolean.TRUE.equals(descFlags.get(idx));
        }
    }

    /**
     * Cached sequence catalog inspection for Oracle / DM8 / openGauss / PostgreSQL / H2.
     * Uses BigDecimal for Oracle 28-digit min/max/last values to avoid 64-bit numeric overflow.
     * Normalizes lastNumber to the next-to-issue value across all dialects and propagates connection/SQL errors
     * without poisoning the cache with empty lists.
     */
    @SuppressWarnings("unchecked")
    public List<SequenceObjectMeta> listSequences(Long dsId, String schema, boolean forceRefresh) {
        if (dsId == null) {
            return Collections.emptyList();
        }
        MigDatasource ds = datasourceService.getEntityRaw(dsId);
        String s = resolveEffectiveSchema(schema, ds.getDefaultSchema());
        String sUpper = s != null ? s.toUpperCase() : "";
        String key = dsId + "|sequences|" + sUpper;
        if (!forceRefresh) {
            CacheEntry<?> hit = getFresh(key);
            if (hit != null && hit.value instanceof List) {
                return (List<SequenceObjectMeta>) hit.value;
            }
        }
        Object lock = acquireKeyLock(key);
        synchronized (lock) {
            if (!forceRefresh) {
                CacheEntry<?> hit = getFresh(key);
                if (hit != null && hit.value instanceof List) {
                    return (List<SequenceObjectMeta>) hit.value;
                }
            }
            long startEpoch = cacheEpoch.get();
            String dbType = ds.getDbType() != null ? ds.getDbType().trim().toUpperCase(Locale.ROOT) : "";
            boolean isOracleOrDm = "ORACLE".equals(dbType) || "DM8".equals(dbType)
                    || "DM".equals(dbType) || "DAMENG".equals(dbType);
            boolean isPgOrOpenGauss = "OPENGAUSS".equals(dbType) || "POSTGRESQL".equals(dbType)
                    || "POSTGRES".equals(dbType) || "PG".equals(dbType) || "GAUSSDB".equals(dbType);
            boolean isH2 = "H2".equals(dbType);
            if (!isOracleOrDm && !isPgOrOpenGauss && !isH2) {
                List<SequenceObjectMeta> empty = Collections.emptyList();
                putCacheIfFresh(key, empty, System.currentTimeMillis() + CACHE_TTL_MS, startEpoch);
                return empty;
            }
            if (!forceRefresh) {
                UnreachableDsEntry unreach = getActiveUnreachable(ds);
                if (unreach != null) {
                    throw new BizException(ErrorCode.DATASOURCE_CONN_ERR, "获取序列清单失败: " + unreach.message);
                }
            }
            List<SequenceObjectMeta> res;
            try (Connection conn = dsManager.getConnection(ds)) {
                clearUnreachableDsCache(dsId);
                if (isOracleOrDm) {
                    res = listOracleOrDmSequences(conn, s, "ORACLE".equals(dbType));
                } else if (isPgOrOpenGauss) {
                    res = listPgOrOpenGaussSequences(conn, s);
                } else {
                    res = listH2Sequences(conn, s);
                }
            } catch (BizException e) {
                throw e;
            } catch (Exception e) {
                log.warn("Failed to inspect sequences for dsId={} ({}): {}", dsId, dbType, e.getMessage());
                if (isConnectionLevelFailure(e)) {
                    markDatasourceUnreachable(ds, e.getMessage());
                }
                throw new BizException(ErrorCode.DATASOURCE_CONN_ERR, "获取序列清单失败: " + e.getMessage(), e);
            }
            List<SequenceObjectMeta> immutable = Collections.unmodifiableList(res);
            putCacheIfFresh(key, immutable, System.currentTimeMillis() + CACHE_TTL_MS, startEpoch);
            return immutable;
        }
    }

    private List<SequenceObjectMeta> listOracleOrDmSequences(Connection conn, String schema, boolean isOracle) throws SQLException {
        String owner = resolveUpperOwner(conn, schema);
        String loginUser = resolveLoginUserUpper(conn);
        boolean preferUserViews = isOracle && owner != null && loginUser != null && loginUser.equalsIgnoreCase(owner);

        SQLException lastErr = null;
        if (preferUserViews) {
            try {
                List<SequenceObjectMeta> userList = queryOracleOrDmSequences(conn, null, true);
                if (!userList.isEmpty()) {
                    return userList;
                }
            } catch (SQLException e) {
                if (isConnectionLevelFailure(e)) {
                    throw e;
                }
                lastErr = e;
            }
        }
        if (owner != null && !owner.isEmpty()) {
            try {
                return queryOracleOrDmSequences(conn, owner, false);
            } catch (SQLException e) {
                throw e;
            }
        }
        if (lastErr != null) {
            throw lastErr;
        }
        return new ArrayList<SequenceObjectMeta>();
    }

    private List<SequenceObjectMeta> queryOracleOrDmSequences(Connection conn, String owner, boolean useUserViews) throws SQLException {
        String sql = useUserViews
                ? "SELECT sequence_name, min_value, max_value, increment_by, cycle_flag, cache_size, last_number "
                + "FROM user_sequences ORDER BY sequence_name"
                : "SELECT sequence_name, min_value, max_value, increment_by, cycle_flag, cache_size, last_number "
                + "FROM all_sequences WHERE sequence_owner = ? ORDER BY sequence_name";
        List<SequenceObjectMeta> list = new ArrayList<SequenceObjectMeta>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            if (!useUserViews) {
                ps.setString(1, owner);
            }
            ps.setFetchSize(1000);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String name = rs.getString(1);
                    if (name == null || name.trim().isEmpty()) continue;
                    // Skip Oracle 12c+ internal identity-column sequences (ISEQ$$_*)
                    if (name.toUpperCase().startsWith("ISEQ$$_")) continue;
                    SequenceObjectMeta sm = new SequenceObjectMeta();
                    sm.setSequenceName(name.trim());
                    sm.setMinValue(rs.getBigDecimal(2));
                    sm.setMaxValue(rs.getBigDecimal(3));
                    sm.setIncrementBy(rs.getBigDecimal(4));
                    sm.setCycle("Y".equalsIgnoreCase(rs.getString(5)));
                    sm.setCacheSize(rs.getBigDecimal(6));
                    sm.setLastNumber(rs.getBigDecimal(7));
                    list.add(sm);
                }
            }
            return list;
        } catch (SQLException e) {
            log.debug("Query {}_sequences failed ({}): {}", useUserViews ? "user" : "all", owner, e.getMessage());
            throw e;
        }
    }

    static BigDecimal computePgNextSequenceNumber(BigDecimal lastValue, BigDecimal startValue,
                                                  BigDecimal incrementBy, boolean isCalled) {
        BigDecimal inc = (incrementBy != null && incrementBy.compareTo(BigDecimal.ZERO) != 0)
                ? incrementBy : BigDecimal.ONE;
        if (isCalled) {
            if (lastValue != null) {
                return lastValue.add(inc);
            }
            return startValue != null ? startValue : BigDecimal.ONE;
        }
        if (lastValue != null) {
            return lastValue;
        }
        return startValue != null ? startValue : BigDecimal.ONE;
    }

    private static String quotePgIdent(String ident) {
        return "\"" + ident.replace("\"", "\"\"") + "\"";
    }

    private List<SequenceObjectMeta> listPgOrOpenGaussSequences(Connection conn, String schema) throws SQLException {
        List<SequenceObjectMeta> list = new ArrayList<SequenceObjectMeta>();
        String targetSchema = (schema != null && !schema.trim().isEmpty())
                ? schema.trim()
                : "public";
        try {
            if (schema == null || schema.trim().isEmpty()) {
                String cs = conn.getSchema();
                if (cs != null && !cs.trim().isEmpty()) {
                    targetSchema = cs.trim();
                }
            }
        } catch (Throwable ignored) {
        }
        List<String> schemaCandidates = collectCaseVariants(Collections.singletonList(targetSchema));
        String placeholders = buildPlaceholders(schemaCandidates.size());

        // 1. Standard PG 10+ pg_sequences view (last_value IS NOT NULL means already called -> next is last_value + increment_by)
        String pgSeqSql = "SELECT sequencename, min_value, max_value, increment_by, cycle, cache_size, last_value, start_value "
                + "FROM pg_sequences WHERE schemaname IN (" + placeholders + ") ORDER BY sequencename";
        try (PreparedStatement ps = conn.prepareStatement(pgSeqSql)) {
            bindPgCandidates(ps, schemaCandidates, null);
            ps.setFetchSize(1000);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String name = rs.getString(1);
                    if (name == null || name.trim().isEmpty()) continue;
                    BigDecimal inc = rs.getBigDecimal(4);
                    BigDecimal lastVal = rs.getBigDecimal(7);
                    BigDecimal startVal = rs.getBigDecimal(8);
                    SequenceObjectMeta sm = new SequenceObjectMeta();
                    sm.setSequenceName(name.trim());
                    sm.setMinValue(rs.getBigDecimal(2));
                    sm.setMaxValue(rs.getBigDecimal(3));
                    sm.setIncrementBy(inc != null ? inc : BigDecimal.ONE);
                    sm.setCycle(rs.getBoolean(5));
                    sm.setCacheSize(rs.getBigDecimal(6));
                    sm.setLastNumber(computePgNextSequenceNumber(lastVal, startVal, inc, lastVal != null));
                    list.add(sm);
                }
            }
            return list;
        } catch (SQLException e) {
            if (isConnectionLevelFailure(e)) {
                throw e;
            }
            rollbackQuietlyIfNeeded(conn);
            log.debug("pg_sequences unavailable, falling back to openGauss/PG 9.x pg_class + sequence relation inspection: {}",
                    e.getMessage());
        }

        // 2. Real openGauss (PG 9.2.4 compat) / PG < 10 fallback: list from pg_class and inspect each sequence relation
        String fallbackSql = "SELECT n.nspname, c.relname, c.oid FROM pg_class c "
                + "JOIN pg_namespace n ON n.oid = c.relnamespace "
                + "WHERE n.nspname IN (" + placeholders + ") AND c.relkind = 'S' ORDER BY c.relname";
        List<Object[]> seqRefs = new ArrayList<Object[]>();
        try (PreparedStatement ps = conn.prepareStatement(fallbackSql)) {
            bindPgCandidates(ps, schemaCandidates, null);
            ps.setFetchSize(1000);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String actualSchema = rs.getString(1);
                    String name = rs.getString(2);
                    long oid = rs.getLong(3);
                    if (actualSchema == null || name == null || name.trim().isEmpty()) continue;
                    seqRefs.add(new Object[]{actualSchema, name.trim(), Long.valueOf(oid)});
                }
            }
        }
        for (Object[] ref : seqRefs) {
            String actualSchema = (String) ref[0];
            String seqName = (String) ref[1];
            long oid = ((Long) ref[2]).longValue();
            SequenceObjectMeta sm = inspectPgLegacySequence(conn, actualSchema, seqName, oid);
            list.add(sm);
        }
        return list;
    }

    private SequenceObjectMeta inspectPgLegacySequence(Connection conn, String actualSchema, String seqName, long oid) throws SQLException {
        SequenceObjectMeta sm = new SequenceObjectMeta();
        sm.setSequenceName(seqName);
        String qualified = quotePgIdent(actualSchema) + "." + quotePgIdent(seqName);
        String relSql = "SELECT last_value, start_value, increment_by, max_value, min_value, cache_value, is_cycled, is_called FROM " + qualified;
        try (PreparedStatement ps = conn.prepareStatement(relSql); ResultSet rs = ps.executeQuery()) {
            if (rs.next()) {
                BigDecimal lastVal = rs.getBigDecimal(1);
                BigDecimal startVal = rs.getBigDecimal(2);
                BigDecimal inc = rs.getBigDecimal(3);
                BigDecimal maxVal = rs.getBigDecimal(4);
                BigDecimal minVal = rs.getBigDecimal(5);
                BigDecimal cacheVal = rs.getBigDecimal(6);
                boolean cycle = rs.getBoolean(7);
                boolean isCalled = rs.getBoolean(8);
                sm.setIncrementBy(inc != null ? inc : BigDecimal.ONE);
                sm.setMaxValue(maxVal);
                sm.setMinValue(minVal);
                sm.setCacheSize(cacheVal);
                sm.setCycle(cycle);
                sm.setLastNumber(computePgNextSequenceNumber(lastVal, startVal, inc, isCalled));
                return sm;
            }
        } catch (SQLException relErr) {
            if (isConnectionLevelFailure(relErr)) {
                throw relErr;
            }
            rollbackQuietlyIfNeeded(conn);
            log.debug("Direct sequence relation inspection failed for {} ({}), trying pg_sequence_parameters",
                    qualified, relErr.getMessage());
        }

        // Secondary fallback: openGauss pg_sequence_parameters(oid)
        String paramSql = "SELECT start_value, minimum_value, maximum_value, increment, cycle_option FROM pg_sequence_parameters(?)";
        try (PreparedStatement ps = conn.prepareStatement(paramSql)) {
            ps.setLong(1, oid);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    BigDecimal startVal = rs.getBigDecimal(1);
                    sm.setMinValue(rs.getBigDecimal(2));
                    sm.setMaxValue(rs.getBigDecimal(3));
                    BigDecimal inc = rs.getBigDecimal(4);
                    sm.setIncrementBy(inc != null ? inc : BigDecimal.ONE);
                    sm.setCycle(rs.getBoolean(5));
                    sm.setLastNumber(startVal != null ? startVal : BigDecimal.ONE);
                    return sm;
                }
            }
        } catch (SQLException paramErr) {
            if (isConnectionLevelFailure(paramErr)) {
                throw paramErr;
            }
            rollbackQuietlyIfNeeded(conn);
        }

        sm.setIncrementBy(BigDecimal.ONE);
        sm.setLastNumber(BigDecimal.ONE);
        return sm;
    }

    private List<SequenceObjectMeta> listH2Sequences(Connection conn, String schema) throws SQLException {
        String targetSchema = (schema != null && !schema.trim().isEmpty()) ? schema.trim() : null;
        if (targetSchema == null) {
            try {
                targetSchema = conn.getSchema();
            } catch (Throwable ignored) {
            }
        }
        if (targetSchema == null || targetSchema.trim().isEmpty()) {
            targetSchema = "PUBLIC";
        }
        List<SequenceObjectMeta> list = new ArrayList<SequenceObjectMeta>();
        // H2 2.x INFORMATION_SCHEMA.SEQUENCES
        String h2V2Sql = "SELECT SEQUENCE_NAME, MINIMUM_VALUE, MAXIMUM_VALUE, INCREMENT, CYCLE_OPTION, CACHE, "
                + "COALESCE(BASE_VALUE, START_VALUE) "
                + "FROM INFORMATION_SCHEMA.SEQUENCES "
                + "WHERE UPPER(SEQUENCE_SCHEMA) = UPPER(?) ORDER BY SEQUENCE_NAME";
        try (PreparedStatement ps = conn.prepareStatement(h2V2Sql)) {
            ps.setString(1, targetSchema);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String name = rs.getString(1);
                    if (name == null || name.trim().isEmpty()) continue;
                    if (name.toUpperCase(Locale.ROOT).startsWith("SYSTEM_SEQUENCE_")) continue;
                    SequenceObjectMeta sm = new SequenceObjectMeta();
                    sm.setSequenceName(name.trim());
                    sm.setMinValue(rs.getBigDecimal(2));
                    sm.setMaxValue(rs.getBigDecimal(3));
                    BigDecimal inc = rs.getBigDecimal(4);
                    sm.setIncrementBy(inc != null ? inc : BigDecimal.ONE);
                    String cycleOpt = rs.getString(5);
                    sm.setCycle("YES".equalsIgnoreCase(cycleOpt) || "TRUE".equalsIgnoreCase(cycleOpt));
                    sm.setCacheSize(rs.getBigDecimal(6));
                    BigDecimal nextVal = rs.getBigDecimal(7);
                    sm.setLastNumber(nextVal != null ? nextVal : BigDecimal.ONE);
                    list.add(sm);
                }
            }
            return list;
        } catch (SQLException v2Err) {
            if (isConnectionLevelFailure(v2Err)) {
                throw v2Err;
            }
        }
        // Fallback for H2 1.4 INFORMATION_SCHEMA.SEQUENCES
        String h2V1Sql = "SELECT SEQUENCE_NAME, MIN_VALUE, MAX_VALUE, INCREMENT, IS_CYCLE, CACHE, CURRENT_VALUE "
                + "FROM INFORMATION_SCHEMA.SEQUENCES "
                + "WHERE UPPER(SEQUENCE_SCHEMA) = UPPER(?) ORDER BY SEQUENCE_NAME";
        try (PreparedStatement ps = conn.prepareStatement(h2V1Sql)) {
            ps.setString(1, targetSchema);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String name = rs.getString(1);
                    if (name == null || name.trim().isEmpty()) continue;
                    if (name.toUpperCase(Locale.ROOT).startsWith("SYSTEM_SEQUENCE_")) continue;
                    SequenceObjectMeta sm = new SequenceObjectMeta();
                    sm.setSequenceName(name.trim());
                    sm.setMinValue(rs.getBigDecimal(2));
                    sm.setMaxValue(rs.getBigDecimal(3));
                    BigDecimal inc = rs.getBigDecimal(4);
                    sm.setIncrementBy(inc != null ? inc : BigDecimal.ONE);
                    sm.setCycle(rs.getBoolean(5));
                    sm.setCacheSize(rs.getBigDecimal(6));
                    BigDecimal curVal = rs.getBigDecimal(7);
                    sm.setLastNumber(curVal != null ? curVal : BigDecimal.ONE);
                    list.add(sm);
                }
            }
        }
        return list;
    }

    @Data
    public static class SequenceObjectMeta {
        private String sequenceName;
        private BigDecimal minValue;
        private BigDecimal maxValue;
        private BigDecimal incrementBy;
        private boolean cycle;
        private BigDecimal cacheSize;
        private BigDecimal lastNumber;
    }

    private CacheEntry<?> getFresh(String key) {
        CacheEntry<?> entry = cache.get(key);
        if (entry != null && entry.expiresAtMs > System.currentTimeMillis()) {
            return entry;
        }
        if (entry != null) {
            cache.remove(key, entry);
        }
        return null;
    }

    private static class CacheEntry<T> {
        final T value;
        final long expiresAtMs;

        CacheEntry(T value, long expiresAtMs) {
            this.value = value;
            this.expiresAtMs = expiresAtMs;
        }
    }

    public PrecheckReport runProjectPrecheck(Long projectId) {
        return runProjectPrecheck(projectId, false);
    }

    public PrecheckReport runProjectPrecheck(Long projectId, boolean forceRefresh) {
        MigProject project = projectMapper.selectById(projectId);
        if (project == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "项目不存在");
        }
        String cacheKey = project.getSourceDsId() + "|" + project.getTargetDsId() + "|precheck|" + projectId
                + "|" + (project.getSourceSchema() != null ? project.getSourceSchema().toUpperCase() : "")
                + "|" + (project.getTargetSchema() != null ? project.getTargetSchema().toUpperCase() : "");
        if (!forceRefresh) {
            CacheEntry<?> hit = getFresh(cacheKey);
            if (hit != null && hit.value instanceof PrecheckReport) {
                return (PrecheckReport) hit.value;
            }
        }
        long startEpoch = cacheEpoch.get();
        PrecheckReport report = computeProjectPrecheck(project);
        putCacheIfFresh(cacheKey, report, System.currentTimeMillis() + CACHE_TTL_MS, startEpoch);
        return report;
    }

    private PrecheckReport computeProjectPrecheck(MigProject project) {
        PrecheckReport report = new PrecheckReport();
        MigDatasource srcDs = datasourceService.getEntityRaw(project.getSourceDsId());

        // Fetch source & target table lists in parallel via cached MetadataService
        List<TableSummary> srcTables;
        List<TableSummary> tgtTables;
        boolean ownExec = (sharedIoExecutor == null);
        ExecutorService exec = ownExec ? Executors.newFixedThreadPool(2) : sharedIoExecutor;
        try {
            Future<List<TableSummary>> fSrc = exec.submit(() -> listTables(project.getSourceDsId(), project.getSourceSchema(), false));
            Future<List<TableSummary>> fTgt = exec.submit(() -> listTables(project.getTargetDsId(), project.getTargetSchema(), false));
            srcTables = fSrc.get();
            tgtTables = fTgt.get();
        } catch (Exception e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            throw new BizException(ErrorCode.DATASOURCE_CONN_ERR, "预检失败: " + cause.getMessage(), cause);
        } finally {
            if (ownExec) {
                exec.shutdownNow();
            }
        }
        report.setSourceTableCount(srcTables.size());
        report.setTargetTableCount(tgtTables.size());

        // Fast batch catalog precheck for Oracle: scans ALL tables (even 2,000+) in 2 catalog queries
        if ("ORACLE".equalsIgnoreCase(srcDs.getDbType())) {
            try (Connection srcConn = dsManager.getConnection(srcDs)) {
                if (runOracleFastPrecheck(srcConn, project.getSourceSchema(), srcTables, report)) {
                    return report;
                }
            } catch (Exception e) {
                throw new BizException(ErrorCode.DATASOURCE_CONN_ERR, "预检失败: " + e.getMessage(), e);
            }
        }

        // Batch inspect ALL source tables (no 80-table cap, 2-3 catalog queries instead of N*6)
        List<String> allTableNames = new ArrayList<String>(srcTables.size());
        for (TableSummary ts : srcTables) {
            if (ts.getTableName() != null && !ts.getTableName().trim().isEmpty()) {
                allTableNames.add(ts.getTableName());
            }
        }
        Map<String, TableMeta> batchMetas = inspectTablesBatch(project.getSourceDsId(), project.getSourceSchema(), allTableNames);
        for (TableSummary ts : srcTables) {
            TableMeta tm = batchMetas.get(ts.getTableName());
            if (tm == null) continue;
            List<String> byteCols = new ArrayList<String>();
            for (ColumnMeta c : tm.getColumns()) {
                if (c.getCanonicalType() == CanonicalType.BLOB || c.getCanonicalType() == CanonicalType.TEXT) {
                    report.getRisks().add(new RiskItem("WARN", ts.getTableName(), c.getName(),
                            "包含大对象列 (" + c.getNativeType() + ")，引擎将自动降低微批大小或走流式写入"));
                }
                if ("B".equalsIgnoreCase(c.getCharUsed()) && c.getLength() > 0) {
                    byteCols.add(c.getName() + "(" + c.getLength() + ")");
                }
            }
            if (!byteCols.isEmpty()) {
                String preview = byteCols.size() <= 4 ? String.join(", ", byteCols)
                        : (String.join(", ", byteCols.subList(0, 4)) + " 等 " + byteCols.size() + " 列");
                report.getRisks().add(new RiskItem("WARN", ts.getTableName(), byteCols.size() + " 列",
                        "含 " + byteCols.size() + " 个按 BYTE 定义的字符列 (" + preview + ")，迁至 UTF-8 目标库建议放宽列宽（DDL 默认 1.5x）"));
            }
            if (tm.getPrimaryKeys().isEmpty()) {
                report.getRisks().add(new RiskItem("INFO", ts.getTableName(), "-",
                        "源表无主键，Oracle 优先走 ROWID 切片，其他库将降级单流读取"));
            }
        }
        return report;
    }

    private boolean runOracleFastPrecheck(Connection srcConn, String schema, List<TableSummary> srcTables, PrecheckReport report) {
        if (schema == null || schema.trim().isEmpty()) {
            return false;
        }
        String owner = schema.trim().toUpperCase();
        try {
            // 1. Query all PK tables in one shot
            java.util.Set<String> pkTables = new java.util.HashSet<String>();
            String pkSql = "SELECT DISTINCT table_name FROM all_constraints WHERE owner = ? AND constraint_type = 'P'";
            try (java.sql.PreparedStatement ps = srcConn.prepareStatement(pkSql)) {
                ps.setString(1, owner);
                ps.setFetchSize(2000);
                try (java.sql.ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        pkTables.add(rs.getString(1).toUpperCase());
                    }
                }
            }
            // 2. Query LOB columns and summarized BYTE VARCHAR counts per table in one shot
            java.util.Map<String, List<String>> byteColsByTable = new java.util.LinkedHashMap<String, List<String>>();
            String colSql = "SELECT table_name, column_name, data_type, data_length, char_used "
                    + "FROM all_tab_columns WHERE owner = ? "
                    + "AND (data_type IN ('CLOB', 'BLOB', 'NCLOB', 'LONG', 'LONG RAW') "
                    + "  OR (char_used = 'B' AND data_type LIKE '%CHAR%' AND data_length > 0)) "
                    + "ORDER BY table_name, column_id";
            try (java.sql.PreparedStatement ps = srcConn.prepareStatement(colSql)) {
                ps.setString(1, owner);
                ps.setFetchSize(2000);
                try (java.sql.ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String tbl = rs.getString(1);
                        String col = rs.getString(2);
                        String dt = rs.getString(3);
                        int len = rs.getInt(4);
                        String cu = rs.getString(5);
                        if (dt != null && (dt.contains("LOB") || dt.startsWith("LONG"))) {
                            report.getRisks().add(new RiskItem("WARN", tbl, col,
                                    "包含大对象列 (" + dt + ")，引擎将自动限制微批与队列深度防止 OOM"));
                        } else if ("B".equalsIgnoreCase(cu)) {
                            byteColsByTable.computeIfAbsent(tbl, k -> new ArrayList<String>())
                                    .add(col + "(" + len + ")");
                        }
                    }
                }
            }
            for (java.util.Map.Entry<String, List<String>> e : byteColsByTable.entrySet()) {
                List<String> cols = e.getValue();
                String preview = cols.size() <= 4 ? String.join(", ", cols)
                        : (String.join(", ", cols.subList(0, 4)) + " 等 " + cols.size() + " 列");
                report.getRisks().add(new RiskItem("WARN", e.getKey(), cols.size() + " 列",
                        "含 " + cols.size() + " 个按 BYTE 定义的字符列 (" + preview + ")，迁至 UTF-8 目标库建议放宽列宽（DDL 默认 1.5x）"));
            }
            for (TableSummary ts : srcTables) {
                if (ts.getTableName() != null && !pkTables.contains(ts.getTableName().toUpperCase())) {
                    report.getRisks().add(new RiskItem("INFO", ts.getTableName(), "-",
                            "源表无主键，Oracle 将自动使用 ROWID 切片并行读取"));
                }
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static List<String> collectCaseVariants(List<String> names) {
        LinkedHashSet<String> set = new LinkedHashSet<String>(names.size() * 2);
        for (String name : names) {
            if (name == null) continue;
            String trimmed = name.trim();
            if (trimmed.isEmpty()) continue;
            set.add(trimmed);
            set.add(trimmed.toLowerCase());
            set.add(trimmed.toUpperCase());
        }
        return new ArrayList<String>(set);
    }

    @Data
    public static class CacheRefreshResult {
        private Long datasourceId;
        private String datasourceName;
        private int evictedMetadataCount;
        private int evictedDerivedProjects;
        private String refreshedAt;
    }

    @Data
    public static class PrecheckReport {
        private int sourceTableCount;
        private int targetTableCount;
        private List<RiskItem> risks = new ArrayList<RiskItem>();
    }

    @Data
    public static class RiskItem {
        private String level;
        private String tableName;
        private String columnName;
        private String message;

        public RiskItem(String level, String tableName, String columnName, String message) {
            this.level = level;
            this.tableName = tableName;
            this.columnName = columnName;
            this.message = message;
        }
    }
}
