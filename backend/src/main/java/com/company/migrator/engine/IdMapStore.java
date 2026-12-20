package com.company.migrator.engine;

import java.io.File;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.mapdb.DB;
import org.mapdb.DBMaker;
import org.mapdb.HTreeMap;
import org.mapdb.Serializer;

/**
 * Disk-backed pure-Java KV store (MapDB) for 10M+ cross-job old_id -> new_id mapping without blowing JVM heap.
 * Supports both numeric (Long) and non-numeric (String/UUID) target keys.
 */
public class IdMapStore implements AutoCloseable {
    private final DB db;
    private final Map<String, HTreeMap<String, Long>> domainMaps = new ConcurrentHashMap<String, HTreeMap<String, Long>>();
    private final Map<String, HTreeMap<String, String>> stringDomainMaps = new ConcurrentHashMap<String, HTreeMap<String, String>>();

    public IdMapStore(Path batchDir) {
        try {
            Files.createDirectories(batchDir);
            File dbFile = batchDir.resolve("idmap.db").toFile();
            this.db = DBMaker.fileDB(dbFile)
                    .fileMmapEnableIfSupported()
                    .concurrencyScale(16)
                    .closeOnJvmShutdown()
                    .make();
        } catch (Exception e) {
            throw new IllegalStateException("Failed to initialize MapDB IdMapStore at " + batchDir, e);
        }
    }

    private HTreeMap<String, Long> domainMap(String domain) {
        String key = "idmap_" + domain.trim().toUpperCase();
        return domainMaps.computeIfAbsent(key, k -> db.hashMap(k, Serializer.STRING, Serializer.LONG).createOrOpen());
    }

    private HTreeMap<String, String> stringDomainMap(String domain) {
        String key = "idmap_str_" + domain.trim().toUpperCase();
        return stringDomainMaps.computeIfAbsent(key, k -> db.hashMap(k, Serializer.STRING, Serializer.STRING).createOrOpen());
    }

    private HTreeMap<String, String> findExistingStringDomainMap(String domain) {
        String key = "idmap_str_" + domain.trim().toUpperCase();
        HTreeMap<String, String> existing = stringDomainMaps.get(key);
        if (existing != null) {
            return existing;
        }
        if (db.exists(key)) {
            return stringDomainMaps.computeIfAbsent(key, k -> db.hashMap(k, Serializer.STRING, Serializer.STRING).createOrOpen());
        }
        return null;
    }

    public void put(String domain, String oldKey, Long newId) {
        if (domain == null || oldKey == null || newId == null) {
            return;
        }
        domainMap(domain).put(oldKey, newId);
        HTreeMap<String, String> strMap = findExistingStringDomainMap(domain);
        if (strMap != null) {
            strMap.remove(oldKey);
        }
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
                stringDomainMap(domain).put(oldKey, bd.toPlainString());
                domainMap(domain).remove(oldKey);
                return;
            }
        }
        stringDomainMap(domain).put(oldKey, String.valueOf(newKey));
        String numKey = "idmap_" + domain.trim().toUpperCase();
        HTreeMap<String, Long> numMap = domainMaps.get(numKey);
        if (numMap != null) {
            numMap.remove(oldKey);
        } else if (db.exists(numKey)) {
            domainMap(domain).remove(oldKey);
        }
    }

    public Long get(String domain, String oldKey) {
        if (domain == null || oldKey == null) {
            return null;
        }
        Long num = domainMap(domain).get(oldKey);
        if (num != null) {
            return num;
        }
        HTreeMap<String, String> strMap = findExistingStringDomainMap(domain);
        if (strMap != null) {
            String s = strMap.get(oldKey);
            if (s != null) {
                try {
                    return Long.valueOf(s.trim());
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return null;
    }

    public Object getValue(String domain, String oldKey) {
        if (domain == null || oldKey == null) {
            return null;
        }
        Long num = domainMap(domain).get(oldKey);
        if (num != null) {
            return num;
        }
        HTreeMap<String, String> strMap = findExistingStringDomainMap(domain);
        return strMap != null ? strMap.get(oldKey) : null;
    }

    /**
     * Bounded reverse lookup (newKey -> oldKey) for Row X-Ray diagnostics without adding write-path overhead.
     */
    public String findOldKeyByNewValue(String domain, String newKeyStr, int maxScanEntries) {
        if (domain == null || newKeyStr == null || newKeyStr.trim().isEmpty()) {
            return null;
        }
        String target = newKeyStr.trim();
        int limit = maxScanEntries > 0 ? maxScanEntries : 200_000;
        String numKey = "idmap_" + domain.trim().toUpperCase();
        int scanned = 0;
        if (domainMaps.containsKey(numKey) || db.exists(numKey)) {
            Long parsedLong = null;
            try {
                parsedLong = Long.valueOf(target);
            } catch (NumberFormatException ignored) {
            }
            if (parsedLong != null) {
                HTreeMap<String, Long> map = domainMap(domain);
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
        HTreeMap<String, String> strMap = findExistingStringDomainMap(domain);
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
        return null;
    }

    /** Lists domain names currently persisted in this IdMapStore (upper-case). */
    public java.util.List<String> listDomains() {
        java.util.LinkedHashSet<String> domains = new java.util.LinkedHashSet<String>();
        for (String name : db.getAllNames()) {
            if (name == null) continue;
            if (name.startsWith("idmap_str_")) {
                domains.add(name.substring("idmap_str_".length()));
            } else if (name.startsWith("idmap_")) {
                domains.add(name.substring("idmap_".length()));
            }
        }
        return new java.util.ArrayList<String>(domains);
    }

    public void flush() {
        db.commit();
    }

    @Override
    public void close() {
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
