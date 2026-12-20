package com.company.migrator.engine;

import com.company.migrator.datasource.DynamicDataSourceManager;
import com.company.migrator.entity.MigDatasource;
import com.company.migrator.spi.DbDialect;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;
import lombok.extern.slf4j.Slf4j;

/**
 * 线程安全的目标库维表实时反查 LRU 缓存，支撑 Aviator 表达式函数 dbLookup(table, lookupCol, keyVal, returnCol).
 */
@Slf4j
public class TargetLookupCache implements TransformEngine.TargetLookupProvider {
    private static final Object NULL_SENTINEL = new Object();
    private static final int MAX_CACHE_ENTRIES = 50_000;
    private static final Pattern SAFE_IDENT = Pattern.compile("^[A-Za-z0-9_$.]+$");

    private final DynamicDataSourceManager dsManager;
    private final MigDatasource targetDs;
    private final DbDialect targetDialect;
    private final String defaultSchema;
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
        this.dsManager = dsManager;
        this.targetDs = targetDs;
        this.targetDialect = targetDialect;
        this.defaultSchema = defaultSchema;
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
        String cacheKey = t + "|" + lc + "|" + rc + "|" + keyVal;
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
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    found = rs.getObject(1);
                }
            }
        } catch (Exception e) {
            log.warn("dbLookup 查询失败 [sql={}, key={}]: {}", sql, keyVal, e.getMessage());
            return null;
        }

        cache.put(cacheKey, found != null ? found : NULL_SENTINEL);
        return found;
    }
}
