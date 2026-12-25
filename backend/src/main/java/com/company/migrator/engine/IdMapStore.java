package com.company.migrator.engine;

import java.io.File;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import org.mapdb.DB;
import org.mapdb.HTreeMap;
import org.mapdb.Serializer;

/**
 * Disk-backed pure-Java KV store (MapDB) for 10M+ cross-job old_id -> new_id mapping without blowing JVM heap.
 * Supports both numeric (Long) and non-numeric (String/UUID) target keys with:
 * - Per-domain value-kind metadata eliminating double-map reads and cross-map remove() overhead;
 * - Bounded write-through hot-key read cache for nanosecond repeated child lookups;
 * - Million-row Windows-safe MapDB preallocation and concurrency tuning.
 */
public class IdMapStore implements AutoCloseable {
    private static final String META_KINDS_MAP_NAME = "__idmap_meta_kinds";
    private static final long ONE_GB = 1024L * 1024L * 1024L;
    private static final long HEAP_TIER_MID_BYTES = 3L * ONE_GB;
    private static final long HEAP_TIER_SLICE_BYTES = 4L * ONE_GB;
    private static final long HEAP_TIER_ALLOC_BYTES = 6L * ONE_GB;
    private static final long HEAP_TIER_HIGH_BYTES = 8L * ONE_GB;
    private static final int READ_CACHE_CAP_SMALL_HEAP = 300_000;
    private static final int READ_CACHE_CAP_MID_HEAP = 1_000_000;
    private static final int READ_CACHE_CAP_HIGH_HEAP = 2_500_000;
    private static final char CACHE_KEY_SEP = '\u0001';

    private enum DomainKind {
        UNKNOWN,
        LONG,
        STRING,
        MIXED
    }

    private final DB db;
    private final HTreeMap<String, String> metaKinds;
    private final ConcurrentHashMap<String, DomainKind> domainKinds = new ConcurrentHashMap<String, DomainKind>();
    private final Object metaKindLock = new Object();
    private final Map<String, HTreeMap<String, Long>> domainMaps = new ConcurrentHashMap<String, HTreeMap<String, Long>>();
    private final Map<String, HTreeMap<String, String>> stringDomainMaps = new ConcurrentHashMap<String, HTreeMap<String, String>>();
    private final ConcurrentHashMap<String, Object> readCache;
    private final int readCacheCapacity;
    private final AtomicBoolean evicting = new AtomicBoolean(false);

    public IdMapStore(Path batchDir) {
        this(batchDir, resolveAutoReadCacheCapacity(Runtime.getRuntime().maxMemory()));
    }

    public IdMapStore(Path batchDir, int readCacheCapacity) {
        this(batchDir, readCacheCapacity, resolveSliceShift(Runtime.getRuntime().maxMemory()));
    }

    IdMapStore(Path batchDir, int readCacheCapacity, int sliceShift) {
        DB openedDb = null;
        try {
            Files.createDirectories(batchDir);
            File dbFile = batchDir.resolve("idmap.db").toFile();
            long maxHeapBytes = Runtime.getRuntime().maxMemory();
            long allocStartBytes = resolveAllocateStartSize(maxHeapBytes);
            long allocIncBytes = resolveAllocateIncrement(maxHeapBytes);
            // Use weak-reference JVM shutdown hook so abandoned instances never pin strong DB/mmap refs in MapDB's static map,
            // while live pooled IdMapStore instances are still flushed & closed cleanly on JVM shutdown.
            openedDb = Jdk8SafeMmapVolume.openDb(
                    dbFile, sliceShift, allocStartBytes, allocIncBytes, 32, false, true);
            this.db = openedDb;
            this.metaKinds = this.db.hashMap(META_KINDS_MAP_NAME, Serializer.STRING, Serializer.STRING)
                    .valueInline()
                    .createOrOpen();
            for (Map.Entry<String, String> entry : this.metaKinds.entrySet()) {
                if (entry.getKey() != null) {
                    DomainKind parsed = parseDomainKind(entry.getValue());
                    if (parsed != null) {
                        this.domainKinds.put(entry.getKey(), parsed);
                    }
                }
            }
            this.readCacheCapacity = Math.max(0, readCacheCapacity);
            this.readCache = new ConcurrentHashMap<String, Object>(
                    Math.min(4096, Math.max(64, this.readCacheCapacity)));
        } catch (Throwable e) {
            if (openedDb != null) {
                try {
                    if (!openedDb.isClosed()) {
                        openedDb.close();
                    }
                } catch (Throwable ignored) {
                }
            }
            if (e instanceof Error) {
                throw (Error) e;
            }
            throw new IllegalStateException("Failed to initialize MapDB IdMapStore at " + batchDir, e);
        }
    }

    static int resolveSliceShift(long maxHeapBytes) {
        return maxHeapBytes >= HEAP_TIER_SLICE_BYTES
                ? Jdk8SafeMmapVolume.DEFAULT_SLICE_SHIFT
                : Jdk8SafeMmapVolume.TEMP_LOOKUP_SLICE_SHIFT;
    }

    static int resolveAutoReadCacheCapacity(long maxHeapBytes) {
        if (maxHeapBytes >= HEAP_TIER_HIGH_BYTES) {
            return READ_CACHE_CAP_HIGH_HEAP;
        }
        if (maxHeapBytes >= HEAP_TIER_MID_BYTES) {
            return READ_CACHE_CAP_MID_HEAP;
        }
        return READ_CACHE_CAP_SMALL_HEAP;
    }

    static long resolveAllocateStartSize(long maxHeapBytes) {
        return maxHeapBytes >= HEAP_TIER_ALLOC_BYTES ? (8L * 1024L * 1024L) : (4L * 1024L * 1024L);
    }

    static long resolveAllocateIncrement(long maxHeapBytes) {
        return maxHeapBytes >= HEAP_TIER_ALLOC_BYTES ? (32L * 1024L * 1024L) : (16L * 1024L * 1024L);
    }

    private static String normalizeDomain(String domain) {
        return domain.trim().toUpperCase(Locale.ROOT);
    }

    private static DomainKind parseDomainKind(String raw) {
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        if ("LONG".equals(raw)) {
            return DomainKind.LONG;
        }
        if ("STRING".equals(raw)) {
            return DomainKind.STRING;
        }
        if ("MIXED".equals(raw)) {
            return DomainKind.MIXED;
        }
        return null;
    }

    private static String buildCacheKey(String normalizedDomain, String oldKey) {
        return new StringBuilder(normalizedDomain.length() + 1 + oldKey.length())
                .append(normalizedDomain)
                .append(CACHE_KEY_SEP)
                .append(oldKey)
                .toString();
    }

    private DomainKind resolveDomainKind(String dom) {
        DomainKind cached = domainKinds.get(dom);
        if (cached != null) {
            return cached;
        }
        synchronized (metaKindLock) {
            cached = domainKinds.get(dom);
            if (cached != null) {
                return cached;
            }
            String persisted = metaKinds.get(dom);
            DomainKind parsed = parseDomainKind(persisted);
            if (parsed != null) {
                domainKinds.put(dom, parsed);
                return parsed;
            }
            // Backward compatibility for pre-existing idmap.db files without __idmap_meta_kinds
            String numKey = "idmap_" + dom;
            String strKey = "idmap_str_" + dom;
            boolean hasLong = domainMaps.containsKey(numKey) || db.exists(numKey);
            boolean hasStr = stringDomainMaps.containsKey(strKey) || db.exists(strKey);
            DomainKind probed;
            if (hasLong && hasStr) {
                probed = DomainKind.MIXED;
            } else if (hasLong) {
                probed = DomainKind.LONG;
            } else if (hasStr) {
                probed = DomainKind.STRING;
            } else {
                probed = DomainKind.UNKNOWN;
            }
            domainKinds.put(dom, probed);
            if (probed != DomainKind.UNKNOWN) {
                metaKinds.put(dom, probed.name());
            }
            return probed;
        }
    }

    private DomainKind recordWriteKind(String dom, boolean isLongWrite) {
        DomainKind current = domainKinds.get(dom);
        if (current != null) {
            if (isLongWrite && current == DomainKind.LONG) {
                return DomainKind.LONG;
            }
            if (!isLongWrite && current == DomainKind.STRING) {
                return DomainKind.STRING;
            }
            if (current == DomainKind.MIXED) {
                return DomainKind.MIXED;
            }
        }
        synchronized (metaKindLock) {
            DomainKind cur = resolveDomainKind(dom);
            DomainKind next;
            if (isLongWrite) {
                next = (cur == DomainKind.UNKNOWN || cur == DomainKind.LONG) ? DomainKind.LONG : DomainKind.MIXED;
            } else {
                next = (cur == DomainKind.UNKNOWN || cur == DomainKind.STRING) ? DomainKind.STRING : DomainKind.MIXED;
            }
            if (next != cur) {
                metaKinds.put(dom, next.name());
                domainKinds.put(dom, next);
            }
            return next;
        }
    }

    private HTreeMap<String, Long> domainMapByNormalized(String dom) {
        String key = "idmap_" + dom;
        HTreeMap<String, Long> existing = domainMaps.get(key);
        if (existing != null) {
            return existing;
        }
        return domainMaps.computeIfAbsent(key,
                k -> db.hashMap(k, Serializer.STRING, Serializer.LONG).valueInline().createOrOpen());
    }

    private HTreeMap<String, String> stringDomainMapByNormalized(String dom) {
        String key = "idmap_str_" + dom;
        HTreeMap<String, String> existing = stringDomainMaps.get(key);
        if (existing != null) {
            return existing;
        }
        return stringDomainMaps.computeIfAbsent(key,
                k -> db.hashMap(k, Serializer.STRING, Serializer.STRING).valueInline().createOrOpen());
    }

    private HTreeMap<String, Long> findExistingDomainMapByNormalized(String dom) {
        String key = "idmap_" + dom;
        HTreeMap<String, Long> existing = domainMaps.get(key);
        if (existing != null) {
            return existing;
        }
        if (db.exists(key)) {
            return domainMaps.computeIfAbsent(key,
                k -> db.hashMap(k, Serializer.STRING, Serializer.LONG).valueInline().createOrOpen());
        }
        return null;
    }

    private HTreeMap<String, String> findExistingStringDomainMapByNormalized(String dom) {
        String key = "idmap_str_" + dom;
        HTreeMap<String, String> existing = stringDomainMaps.get(key);
        if (existing != null) {
            return existing;
        }
        if (db.exists(key)) {
            return stringDomainMaps.computeIfAbsent(key,
                k -> db.hashMap(k, Serializer.STRING, Serializer.STRING).valueInline().createOrOpen());
        }
        return null;
    }

    private void writeThroughReadCache(String dom, String oldKey, Object value) {
        if (readCacheCapacity <= 0 || value == null) {
            return;
        }
        String cacheKey = buildCacheKey(dom, oldKey);
        if (readCache.size() < readCacheCapacity) {
            readCache.put(cacheKey, value);
        } else {
            readCache.replace(cacheKey, value);
        }
    }

    private void putReadCacheOnMiss(String cacheKey, Object value) {
        if (readCacheCapacity <= 0 || value == null) {
            return;
        }
        if (readCache.size() >= readCacheCapacity) {
            evictReadCacheSlice();
        }
        readCache.put(cacheKey, value);
    }

    private void evictReadCacheSlice() {
        if (!evicting.compareAndSet(false, true)) {
            return;
        }
        try {
            if (readCache.size() < readCacheCapacity) {
                return;
            }
            int toRemove = Math.max(1, readCacheCapacity / 10);
            Iterator<String> it = readCache.keySet().iterator();
            while (it.hasNext() && toRemove-- > 0) {
                it.next();
                it.remove();
            }
        } finally {
            evicting.set(false);
        }
    }

    public void put(String domain, String oldKey, Long newId) {
        if (domain == null || oldKey == null || newId == null) {
            return;
        }
        String dom = normalizeDomain(domain);
        DomainKind kind = recordWriteKind(dom, true);
        domainMapByNormalized(dom).put(oldKey, newId);
        // Re-check domainKinds AFTER writing so concurrent LONG/STRING -> MIXED promotion never skips cleanup
        if (kind == DomainKind.MIXED || domainKinds.get(dom) == DomainKind.MIXED) {
            HTreeMap<String, String> strMap = findExistingStringDomainMapByNormalized(dom);
            if (strMap != null) {
                strMap.remove(oldKey);
            }
        }
        writeThroughReadCache(dom, oldKey, newId);
    }

    private void putStringValue(String dom, String oldKey, String strVal) {
        DomainKind kind = recordWriteKind(dom, false);
        stringDomainMapByNormalized(dom).put(oldKey, strVal);
        // Re-check domainKinds AFTER writing so concurrent LONG/STRING -> MIXED promotion never skips cleanup
        if (kind == DomainKind.MIXED || domainKinds.get(dom) == DomainKind.MIXED) {
            HTreeMap<String, Long> numMap = findExistingDomainMapByNormalized(dom);
            if (numMap != null) {
                numMap.remove(oldKey);
            }
        }
        writeThroughReadCache(dom, oldKey, strVal);
    }

    public void putValue(String domain, String oldKey, Object newKey) {
        if (domain == null || oldKey == null || newKey == null) {
            return;
        }
        if (newKey instanceof Byte || newKey instanceof Short || newKey instanceof Integer || newKey instanceof Long) {
            put(domain, oldKey, Long.valueOf(((Number) newKey).longValue()));
            return;
        }
        if (newKey instanceof BigDecimal) {
            BigDecimal bd = (BigDecimal) newKey;
            try {
                put(domain, oldKey, Long.valueOf(bd.stripTrailingZeros().longValueExact()));
                return;
            } catch (ArithmeticException ignored) {
                putStringValue(normalizeDomain(domain), oldKey, bd.toPlainString());
                return;
            }
        }
        putStringValue(normalizeDomain(domain), oldKey, String.valueOf(newKey));
    }

    public Long get(String domain, String oldKey) {
        Object val = getValue(domain, oldKey);
        if (val == null) {
            return null;
        }
        if (val instanceof Long) {
            return (Long) val;
        }
        if (val instanceof String) {
            try {
                return Long.valueOf(((String) val).trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    public Object getValue(String domain, String oldKey) {
        if (domain == null || oldKey == null) {
            return null;
        }
        String dom = normalizeDomain(domain);
        String cacheKey = readCacheCapacity > 0 ? buildCacheKey(dom, oldKey) : null;
        if (cacheKey != null) {
            Object cached = readCache.get(cacheKey);
            if (cached != null) {
                return cached;
            }
        }
        DomainKind kind = resolveDomainKind(dom);
        Object found = null;
        switch (kind) {
            case UNKNOWN:
                return null;
            case LONG: {
                HTreeMap<String, Long> numMap = findExistingDomainMapByNormalized(dom);
                if (numMap != null) {
                    found = numMap.get(oldKey);
                }
                break;
            }
            case STRING: {
                HTreeMap<String, String> strMap = findExistingStringDomainMapByNormalized(dom);
                if (strMap != null) {
                    found = strMap.get(oldKey);
                }
                break;
            }
            case MIXED:
            default: {
                HTreeMap<String, Long> numMap = findExistingDomainMapByNormalized(dom);
                if (numMap != null) {
                    found = numMap.get(oldKey);
                }
                if (found == null) {
                    HTreeMap<String, String> strMap = findExistingStringDomainMapByNormalized(dom);
                    if (strMap != null) {
                        found = strMap.get(oldKey);
                    }
                }
                break;
            }
        }
        if (found != null && cacheKey != null) {
            putReadCacheOnMiss(cacheKey, found);
        }
        return found;
    }

    /**
     * Bounded reverse lookup (newKey -> oldKey) for Row X-Ray diagnostics without adding write-path overhead.
     */
    public String findOldKeyByNewValue(String domain, String newKeyStr, int maxScanEntries) {
        if (domain == null || newKeyStr == null || newKeyStr.trim().isEmpty()) {
            return null;
        }
        String dom = normalizeDomain(domain);
        DomainKind kind = resolveDomainKind(dom);
        if (kind == DomainKind.UNKNOWN) {
            return null;
        }
        String target = newKeyStr.trim();
        int limit = maxScanEntries > 0 ? maxScanEntries : 200_000;
        int scanned = 0;
        if (kind == DomainKind.LONG || kind == DomainKind.MIXED) {
            HTreeMap<String, Long> map = findExistingDomainMapByNormalized(dom);
            if (map != null) {
                Long parsedLong = null;
                try {
                    parsedLong = Long.valueOf(target);
                } catch (NumberFormatException ignored) {
                }
                if (parsedLong != null) {
                    for (Map.Entry<String, Long> e : map.entrySet()) {
                        if (++scanned > limit) {
                            break;
                        }
                        if (parsedLong.equals(e.getValue())) {
                            return e.getKey();
                        }
                    }
                }
            }
        }
        if (kind == DomainKind.STRING || kind == DomainKind.MIXED) {
            HTreeMap<String, String> strMap = findExistingStringDomainMapByNormalized(dom);
            if (strMap != null) {
                for (Map.Entry<String, String> e : strMap.entrySet()) {
                    if (++scanned > limit) {
                        break;
                    }
                    if (target.equals(e.getValue())) {
                        return e.getKey();
                    }
                }
            }
        }
        return null;
    }

    /** Lists domain names currently persisted in this IdMapStore (upper-case). */
    public List<String> listDomains() {
        LinkedHashSet<String> domains = new LinkedHashSet<String>();
        for (String name : db.getAllNames()) {
            if (name == null) continue;
            if (name.startsWith("idmap_str_")) {
                domains.add(name.substring("idmap_str_".length()));
            } else if (name.startsWith("idmap_")) {
                domains.add(name.substring("idmap_".length()));
            }
        }
        return new ArrayList<String>(domains);
    }

    /** Returns the current persisted/probed domain kind ("LONG", "STRING", "MIXED", or "UNKNOWN"). */
    public String getDomainKind(String domain) {
        if (domain == null || domain.trim().isEmpty()) {
            return DomainKind.UNKNOWN.name();
        }
        return resolveDomainKind(normalizeDomain(domain)).name();
    }

    public int getReadCacheSize() {
        return readCache.size();
    }

    public int getReadCacheCapacity() {
        return readCacheCapacity;
    }

    public void flush() {
        db.commit();
    }

    @Override
    public void close() {
        readCache.clear();
        try {
            db.commit();
        } catch (Exception ignored) {
        }
        try {
            db.close();
        } catch (Exception ignored) {
        }
    }
}
