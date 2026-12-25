package com.company.migrator.engine;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInput;
import java.io.DataInputStream;
import java.io.DataOutput;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Date;
import java.sql.Time;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.extern.slf4j.Slf4j;
import org.mapdb.DB;
import org.mapdb.HTreeMap;
import org.mapdb.Serializer;

/**
 * Job-scoped temporary MapDB off-heap L2 hash index for medium lookup tables (e.g. 50K–1.5M rows)
 * that spill beyond the L1 JVM heap threshold.
 *
 * Key design properties:
 * 1. Compact binary row serialization (shared column-label schema mode + inline fallback) preserving
 *    exact column label order and common Java/JDBC types without Java ObjectOutputStream bloat.
 * 2. Exact parity with TargetLookupCache L1 matching semantics (single & 2..4 composite keys,
 *    exact / rtrim / numeric / temporal / MySQL CI, plus ORDER BY winner tracking during load).
 * 3. Companion off-heap bestOrderMap is cleared & dropped in finishLoading() so runtime reads are
 *    pure thread-safe O(1) single-map lookups with zero JVM heap retention.
 * 4. Always cleans up temporary .db and sidecar (.db.p / .db.t / .db.wal.0) files on close().
 */
@Slf4j
public class OffHeapLookupStore implements AutoCloseable {

    private static final byte SCHEMA_SHARED = 1;
    private static final byte SCHEMA_INLINE = 2;

    private static final byte TAG_NULL = 0;
    private static final byte TAG_STRING = 1;
    private static final byte TAG_LONG = 2;
    private static final byte TAG_INT = 3;
    private static final byte TAG_SHORT = 4;
    private static final byte TAG_BYTE = 5;
    private static final byte TAG_BIG_DECIMAL = 6;
    private static final byte TAG_BIG_INTEGER = 7;
    private static final byte TAG_DOUBLE = 8;
    private static final byte TAG_FLOAT = 9;
    private static final byte TAG_BOOLEAN = 10;
    private static final byte TAG_TIMESTAMP = 11;
    private static final byte TAG_SQL_DATE = 12;
    private static final byte TAG_SQL_TIME = 13;
    private static final byte TAG_UTIL_DATE = 14;
    private static final byte TAG_LOCAL_DATE = 15;
    private static final byte TAG_LOCAL_DATE_TIME = 16;
    private static final byte TAG_LOCAL_TIME = 17;
    private static final byte TAG_BYTES = 18;
    private static final byte TAG_FALLBACK_STRING = 19;

    static final class PutPlan {
        final String primaryKey;
        final boolean writePrimary;
        final boolean primaryIsNew;
        final String rtrimKey;
        final boolean writeRtrim;
        final String lowerKey;
        final boolean writeLower;

        PutPlan(String primaryKey, boolean writePrimary, boolean primaryIsNew,
                String rtrimKey, boolean writeRtrim,
                String lowerKey, boolean writeLower) {
            this.primaryKey = primaryKey;
            this.writePrimary = writePrimary;
            this.primaryIsNew = primaryIsNew;
            this.rtrimKey = rtrimKey;
            this.writeRtrim = writeRtrim;
            this.lowerKey = lowerKey;
            this.writeLower = writeLower;
        }
    }

    private final Path dbFilePath;
    private final DB db;
    private final HTreeMap<String, byte[]> dataMap;
    private HTreeMap<String, byte[]> bestOrderMap;

    private final int keyCount;
    private final boolean hasOrderBy;
    private final boolean orderDesc;
    private final boolean caseInsensitiveFallback;
    private final boolean allColumns;
    private final Set<String> availableColsLower;

    private final boolean[] keyPartNumeric;
    private final boolean[] keyPartTemporal;
    private boolean hasStringKeys;
    private boolean hasNumericKeys;
    private boolean hasTemporalKeys;
    private boolean hasOtherKeys;
    private boolean hasRtrimKeys;
    private boolean hasLowerKeys;
    private long distinctKeyCount;
    private String[] sharedColumnLabels;

    private volatile boolean loadingFinished;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    public OffHeapLookupStore(Path tempDir,
                              int keyCount,
                              boolean hasOrderBy,
                              boolean orderDesc,
                              boolean caseInsensitiveFallback,
                              boolean allColumns,
                              Set<String> availableColsLower) {
        if (tempDir == null) {
            throw new IllegalArgumentException("offHeapTempDir must not be null");
        }
        if (keyCount < 1 || keyCount > 4) {
            throw new IllegalArgumentException("keyCount must be in 1..4, got " + keyCount);
        }
        this.keyCount = keyCount;
        this.hasOrderBy = hasOrderBy;
        this.orderDesc = orderDesc;
        this.caseInsensitiveFallback = caseInsensitiveFallback;
        this.allColumns = allColumns;
        this.availableColsLower = availableColsLower != null
                ? Collections.unmodifiableSet(new HashSet<String>(availableColsLower))
                : Collections.<String>emptySet();
        this.keyPartNumeric = new boolean[keyCount];
        this.keyPartTemporal = new boolean[keyCount];

        try {
            Files.createDirectories(tempDir);
            String fileName = "lookup_l2_" + UUID.randomUUID().toString().replace("-", "") + ".db";
            this.dbFilePath = tempDir.resolve(fileName);
            File dbFile = this.dbFilePath.toFile();
            this.db = openMapDb(dbFile);
            this.dataMap = this.db.hashMap("lkp_data", Serializer.STRING, Serializer.BYTE_ARRAY).create();
            this.bestOrderMap = hasOrderBy
                    ? this.db.hashMap("lkp_ord", Serializer.STRING, Serializer.BYTE_ARRAY).create()
                    : null;
        } catch (Throwable e) {
            closeQuietlyOnInitFailure();
            if (e instanceof Error) {
                throw (Error) e;
            }
            throw new IllegalStateException("Failed to initialize OffHeapLookupStore in " + tempDir, e);
        }
    }

    private static DB openMapDb(File dbFile) {
        return Jdk8SafeMmapVolume.openDb(
                dbFile,
                Jdk8SafeMmapVolume.TEMP_LOOKUP_SLICE_SHIFT,
                2L * 1024L * 1024L,
                8L * 1024L * 1024L,
                16,
                true,
                true);
    }

    private void closeQuietlyOnInitFailure() {
        try {
            if (this.db != null && !this.db.isClosed()) {
                this.db.close();
            }
        } catch (Throwable ignored) {
        }
        deleteDbFilesQuietly();
    }

    public boolean hasColumn(String colName) {
        if (allColumns) {
            return true;
        }
        return colName != null && availableColsLower.contains(colName.trim().toLowerCase(Locale.ROOT));
    }

    public long getDistinctKeyCount() {
        return distinctKeyCount;
    }

    public Path getDbFilePath() {
        return dbFilePath;
    }

    public boolean isClosed() {
        return closed.get();
    }

    public boolean isLoadingFinished() {
        return loadingFinished;
    }

    /**
     * Evaluates whether a row with rawKeys/orderVal would update at least one index bucket,
     * allowing the streaming preload loop to skip reading & serializing row projection columns on losing rows.
     */
    PutPlan planPut(Object[] rawKeys, Object orderVal) {
        if (closed.get() || rawKeys == null || rawKeys.length != keyCount) {
            return null;
        }
        String primaryKey;
        String rtrimKey = null;
        String lowerKey = null;

        if (keyCount == 1) {
            Object k0 = rawKeys[0];
            if (k0 == null) {
                return null;
            }
            if (k0 instanceof Number) {
                keyPartNumeric[0] = true;
                hasNumericKeys = true;
                primaryKey = "N" + TargetLookupCache.canonicalSingleKey(k0);
            } else if (TargetLookupCache.isTemporalValue(k0)) {
                keyPartTemporal[0] = true;
                hasTemporalKeys = true;
                primaryKey = "T" + TargetLookupCache.canonicalSingleKey(k0);
            } else if (k0 instanceof String) {
                hasStringKeys = true;
                String exact = (String) k0;
                String rt = TargetLookupCache.rtrim(exact);
                primaryKey = "E" + exact;
                if (!rt.equals(exact) || (hasRtrimKeys && dataMap.containsKey("R" + rt))) {
                    rtrimKey = "R" + rt;
                }
                if (caseInsensitiveFallback) {
                    lowerKey = "L" + rt.toLowerCase(Locale.ROOT);
                }
            } else {
                hasOtherKeys = true;
                primaryKey = "E" + TargetLookupCache.canonicalSingleKey(k0);
            }
        } else {
            for (int k = 0; k < keyCount; k++) {
                Object kv = rawKeys[k];
                if (kv == null) {
                    return null;
                }
                if (kv instanceof Number) {
                    keyPartNumeric[k] = true;
                } else if (TargetLookupCache.isTemporalValue(kv)) {
                    keyPartTemporal[k] = true;
                }
            }
            String exact = TargetLookupCache.buildCompositeKey(rawKeys, false, false);
            if (exact == null) {
                return null;
            }
            primaryKey = "E" + exact;
            String rt = TargetLookupCache.buildCompositeKey(rawKeys, true, false);
            if (rt != null && (!rt.equals(exact) || (hasRtrimKeys && dataMap.containsKey("R" + rt)))) {
                rtrimKey = "R" + rt;
            }
            if (caseInsensitiveFallback) {
                String low = TargetLookupCache.buildCompositeKey(rawKeys, true, true);
                if (low != null) {
                    lowerKey = "L" + low;
                }
            }
        }

        boolean primaryExists = dataMap.containsKey(primaryKey);
        boolean writePrimary = !primaryExists || (hasOrderBy && beatsExistingOrder(primaryKey, orderVal));
        boolean writeRtrim = false;
        if (rtrimKey != null) {
            boolean rtrimExists = dataMap.containsKey(rtrimKey);
            if (!rtrimExists) {
                // If an exact key for the trimmed form already exists from an earlier row:
                // - Without ORDER BY, exact key won first; avoid overriding via R bucket.
                // - With ORDER BY, write R bucket only if orderVal beats exact key's order.
                String counterpartExact = "E" + rtrimKey.substring(1);
                if (!counterpartExact.equals(primaryKey) && dataMap.containsKey(counterpartExact)) {
                    writeRtrim = hasOrderBy && beatsExistingOrder(counterpartExact, orderVal);
                } else {
                    writeRtrim = true;
                }
            } else {
                writeRtrim = hasOrderBy && beatsExistingOrder(rtrimKey, orderVal);
            }
        }
        boolean writeLower = false;
        if (lowerKey != null) {
            boolean lowerExists = dataMap.containsKey(lowerKey);
            writeLower = !lowerExists || (hasOrderBy && beatsExistingOrder(lowerKey, orderVal));
        }

        if (!writePrimary && !writeRtrim && !writeLower) {
            return null;
        }
        return new PutPlan(primaryKey, writePrimary, !primaryExists, rtrimKey, writeRtrim, lowerKey, writeLower);
    }

    void applyPut(PutPlan plan, TargetLookupCache.CaseInsensitiveRowMap row, Object orderVal) {
        if (plan == null || row == null || closed.get()) {
            return;
        }
        byte[] rowBytes = serializeRowCompact(row);
        byte[] ordBytes = hasOrderBy ? serializeSingleValue(orderVal) : null;
        if (plan.writePrimary) {
            dataMap.put(plan.primaryKey, rowBytes);
            if (hasOrderBy && bestOrderMap != null) {
                bestOrderMap.put(plan.primaryKey, ordBytes);
            }
            if (plan.primaryIsNew) {
                distinctKeyCount++;
            }
        }
        if (plan.writeRtrim && plan.rtrimKey != null) {
            dataMap.put(plan.rtrimKey, rowBytes);
            if (hasOrderBy && bestOrderMap != null) {
                bestOrderMap.put(plan.rtrimKey, ordBytes);
            }
            hasRtrimKeys = true;
        }
        if (plan.writeLower && plan.lowerKey != null) {
            dataMap.put(plan.lowerKey, rowBytes);
            if (hasOrderBy && bestOrderMap != null) {
                bestOrderMap.put(plan.lowerKey, ordBytes);
            }
            hasLowerKeys = true;
        }
    }

    /**
     * Public convenience method to insert a single-key row during loading phase.
     */
    public void putRow(Object rawKey, TargetLookupCache.CaseInsensitiveRowMap row, Object orderVal) {
        putRow(new Object[]{rawKey}, row, orderVal);
    }

    /**
     * Public convenience method to insert a single-key or composite-key row during loading phase.
     */
    public void putRow(Object[] rawKeys, TargetLookupCache.CaseInsensitiveRowMap row, Object orderVal) {
        PutPlan plan = planPut(rawKeys, orderVal);
        if (plan != null) {
            applyPut(plan, row, orderVal);
        }
    }

    /**
     * Fast bulk spill from L1 JVM HashMaps into this off-heap MapDB store when row count crosses l1Threshold.
     */
    void importFromL1(Map<String, TargetLookupCache.CaseInsensitiveRowMap> byExact,
                      Map<String, TargetLookupCache.CaseInsensitiveRowMap> byRtrim,
                      Map<String, TargetLookupCache.CaseInsensitiveRowMap> byNumeric,
                      Map<String, TargetLookupCache.CaseInsensitiveRowMap> byTemporal,
                      Map<String, TargetLookupCache.CaseInsensitiveRowMap> byLower,
                      Map<String, Object> bestOrdExact,
                      Map<String, Object> bestOrdRtrim,
                      Map<String, Object> bestOrdNumeric,
                      Map<String, Object> bestOrdTemporal,
                      Map<String, Object> bestOrdLower,
                      boolean[] l1KeyPartNumeric,
                      boolean[] l1KeyPartTemporal,
                      boolean l1HadRtrimDiff) {
        if (closed.get()) {
            return;
        }
        if (l1KeyPartNumeric != null) {
            int n = Math.min(keyPartNumeric.length, l1KeyPartNumeric.length);
            for (int i = 0; i < n; i++) {
                keyPartNumeric[i] |= l1KeyPartNumeric[i];
            }
        }
        if (l1KeyPartTemporal != null) {
            int n = Math.min(keyPartTemporal.length, l1KeyPartTemporal.length);
            for (int i = 0; i < n; i++) {
                keyPartTemporal[i] |= l1KeyPartTemporal[i];
            }
        }

        if (keyCount == 1) {
            if (byNumeric != null && !byNumeric.isEmpty()) {
                hasNumericKeys = true;
                for (Map.Entry<String, TargetLookupCache.CaseInsensitiveRowMap> e : byNumeric.entrySet()) {
                    String mk = "N" + e.getKey();
                    dataMap.put(mk, serializeRowCompact(e.getValue()));
                    if (hasOrderBy && bestOrderMap != null && bestOrdNumeric != null) {
                        bestOrderMap.put(mk, serializeSingleValue(bestOrdNumeric.get(e.getKey())));
                    }
                    distinctKeyCount++;
                }
            }
            if (byTemporal != null && !byTemporal.isEmpty()) {
                hasTemporalKeys = true;
                for (Map.Entry<String, TargetLookupCache.CaseInsensitiveRowMap> e : byTemporal.entrySet()) {
                    String mk = "T" + e.getKey();
                    dataMap.put(mk, serializeRowCompact(e.getValue()));
                    if (hasOrderBy && bestOrderMap != null && bestOrdTemporal != null) {
                        bestOrderMap.put(mk, serializeSingleValue(bestOrdTemporal.get(e.getKey())));
                    }
                    distinctKeyCount++;
                }
            }
            if (byExact != null && !byExact.isEmpty()) {
                for (Map.Entry<String, TargetLookupCache.CaseInsensitiveRowMap> e : byExact.entrySet()) {
                    String k = e.getKey();
                    if ((byNumeric != null && byNumeric.containsKey(k))
                            || (byTemporal != null && byTemporal.containsKey(k))) {
                        continue;
                    }
                    hasStringKeys = true;
                    String mk = "E" + k;
                    dataMap.put(mk, serializeRowCompact(e.getValue()));
                    if (hasOrderBy && bestOrderMap != null && bestOrdExact != null) {
                        bestOrderMap.put(mk, serializeSingleValue(bestOrdExact.get(k)));
                    }
                    distinctKeyCount++;
                }
            }
            if (l1HadRtrimDiff && byRtrim != null && !byRtrim.isEmpty()) {
                for (Map.Entry<String, TargetLookupCache.CaseInsensitiveRowMap> e : byRtrim.entrySet()) {
                    String k = e.getKey();
                    if ((byNumeric != null && byNumeric.containsKey(k))
                            || (byTemporal != null && byTemporal.containsKey(k))) {
                        continue;
                    }
                    TargetLookupCache.CaseInsensitiveRowMap exactRow = byExact != null ? byExact.get(k) : null;
                    if (exactRow == null || exactRow != e.getValue()) {
                        hasRtrimKeys = true;
                        String mk = "R" + k;
                        dataMap.put(mk, serializeRowCompact(e.getValue()));
                        if (hasOrderBy && bestOrderMap != null && bestOrdRtrim != null) {
                            bestOrderMap.put(mk, serializeSingleValue(bestOrdRtrim.get(k)));
                        }
                    }
                }
            }
            if (caseInsensitiveFallback && byLower != null && !byLower.isEmpty()) {
                hasLowerKeys = true;
                for (Map.Entry<String, TargetLookupCache.CaseInsensitiveRowMap> e : byLower.entrySet()) {
                    String mk = "L" + e.getKey();
                    dataMap.put(mk, serializeRowCompact(e.getValue()));
                    if (hasOrderBy && bestOrderMap != null && bestOrdLower != null) {
                        bestOrderMap.put(mk, serializeSingleValue(bestOrdLower.get(e.getKey())));
                    }
                }
            }
        } else {
            if (byExact != null && !byExact.isEmpty()) {
                for (Map.Entry<String, TargetLookupCache.CaseInsensitiveRowMap> e : byExact.entrySet()) {
                    String mk = "E" + e.getKey();
                    dataMap.put(mk, serializeRowCompact(e.getValue()));
                    if (hasOrderBy && bestOrderMap != null && bestOrdExact != null) {
                        bestOrderMap.put(mk, serializeSingleValue(bestOrdExact.get(e.getKey())));
                    }
                    distinctKeyCount++;
                }
            }
            if (l1HadRtrimDiff && byRtrim != null && !byRtrim.isEmpty()) {
                for (Map.Entry<String, TargetLookupCache.CaseInsensitiveRowMap> e : byRtrim.entrySet()) {
                    String k = e.getKey();
                    TargetLookupCache.CaseInsensitiveRowMap exactRow = byExact != null ? byExact.get(k) : null;
                    if (exactRow == null || exactRow != e.getValue()) {
                        hasRtrimKeys = true;
                        String mk = "R" + k;
                        dataMap.put(mk, serializeRowCompact(e.getValue()));
                        if (hasOrderBy && bestOrderMap != null && bestOrdRtrim != null) {
                            bestOrderMap.put(mk, serializeSingleValue(bestOrdRtrim.get(k)));
                        }
                    }
                }
            }
            if (caseInsensitiveFallback && byLower != null && !byLower.isEmpty()) {
                hasLowerKeys = true;
                for (Map.Entry<String, TargetLookupCache.CaseInsensitiveRowMap> e : byLower.entrySet()) {
                    String mk = "L" + e.getKey();
                    dataMap.put(mk, serializeRowCompact(e.getValue()));
                    if (hasOrderBy && bestOrderMap != null && bestOrdLower != null) {
                        bestOrderMap.put(mk, serializeSingleValue(bestOrdLower.get(e.getKey())));
                    }
                }
            }
        }
    }

    /**
     * Completes loading: clears & drops the companion ORDER BY winner map and establishes
     * a happens-before memory barrier for concurrent multi-shard reads.
     */
    public void finishLoading() {
        if (closed.get()) {
            return;
        }
        HTreeMap<String, byte[]> ordMap = this.bestOrderMap;
        if (ordMap != null) {
            try {
                ordMap.clear();
            } catch (Throwable ignored) {
            }
            this.bestOrderMap = null;
        }
        this.loadingFinished = true;
    }

    /**
     * Thread-safe single-key lookup after finishLoading().
     */
    public TargetLookupCache.CaseInsensitiveRowMap lookupSingle(Object rawKey) {
        // Volatile acquire read establishes JMM happens-before with finishLoading() for metadata fields
        boolean finished = this.loadingFinished;
        if (rawKey == null || closed.get() || (finished && distinctKeyCount == 0L)) {
            return null;
        }
        try {
            if (caseInsensitiveFallback && rawKey instanceof String && hasLowerKeys) {
                String low = TargetLookupCache.rtrim((String) rawKey).toLowerCase(Locale.ROOT);
                byte[] ciBytes = dataMap.get("L" + low);
                if (ciBytes != null) {
                    return deserializeRowCompact(ciBytes);
                }
            }
            String exact = TargetLookupCache.canonicalSingleKey(rawKey);
            if (rawKey instanceof Number) {
                if (hasNumericKeys) {
                    byte[] b = dataMap.get("N" + exact);
                    if (b != null) return deserializeRowCompact(b);
                }
                if (hasStringKeys || hasOtherKeys) {
                    byte[] b = dataMap.get("E" + exact);
                    if (b != null) return deserializeRowCompact(b);
                }
                if (hasRtrimKeys) {
                    byte[] b = dataMap.get("R" + exact);
                    if (b != null) return deserializeRowCompact(b);
                }
                return null;
            }
            if (TargetLookupCache.isTemporalValue(rawKey)) {
                if (hasTemporalKeys) {
                    byte[] b = dataMap.get("T" + exact);
                    if (b != null) return deserializeRowCompact(b);
                }
                if (hasOtherKeys || hasStringKeys) {
                    byte[] b = dataMap.get("E" + exact);
                    if (b != null) return deserializeRowCompact(b);
                }
                return null;
            }
            if (rawKey instanceof String) {
                String s = (String) rawKey;
                if (hasStringKeys || hasOtherKeys) {
                    byte[] b = dataMap.get("E" + exact);
                    if (b != null) return deserializeRowCompact(b);
                    String rt = TargetLookupCache.rtrim(s);
                    if (!rt.equals(exact)) {
                        b = dataMap.get("E" + rt);
                        if (b != null) return deserializeRowCompact(b);
                    }
                    if (hasRtrimKeys) {
                        b = dataMap.get("R" + rt);
                        if (b != null) return deserializeRowCompact(b);
                    }
                }
                if (hasNumericKeys) {
                    String num = TargetLookupCache.tryCanonicalNumericString(s);
                    if (num != null) {
                        byte[] b = dataMap.get("N" + num);
                        if (b != null) return deserializeRowCompact(b);
                    }
                }
                if (hasTemporalKeys) {
                    String tm = TargetLookupCache.tryCanonicalTemporalString(s);
                    if (tm != null) {
                        byte[] b = dataMap.get("T" + tm);
                        if (b != null) return deserializeRowCompact(b);
                    }
                }
                if (caseInsensitiveFallback && hasLowerKeys) {
                    String rt = TargetLookupCache.rtrim(s);
                    byte[] b = dataMap.get("L" + rt.toLowerCase(Locale.ROOT));
                    if (b != null) return deserializeRowCompact(b);
                }
                return null;
            }
            byte[] b = dataMap.get("E" + exact);
            return b != null ? deserializeRowCompact(b) : null;
        } catch (RuntimeException e) {
            if (closed.get()) {
                return null;
            }
            throw e;
        }
    }

    /**
     * Thread-safe composite-key (or 1-key) lookup after finishLoading().
     */
    public TargetLookupCache.CaseInsensitiveRowMap lookupComposite(Object[] rawKeys) {
        // Volatile acquire read establishes JMM happens-before with finishLoading() for metadata fields
        boolean finished = this.loadingFinished;
        if (rawKeys == null || rawKeys.length == 0 || closed.get() || (finished && distinctKeyCount == 0L)) {
            return null;
        }
        if (rawKeys.length == 1) {
            return lookupSingle(rawKeys[0]);
        }
        try {
            if (caseInsensitiveFallback && hasLowerKeys) {
                String alignedLower = TargetLookupCache.buildAlignedCompositeKey(
                        rawKeys, keyPartNumeric, keyPartTemporal, true);
                if (alignedLower != null) {
                    byte[] ciBytes = dataMap.get("L" + alignedLower);
                    if (ciBytes != null) {
                        return deserializeRowCompact(ciBytes);
                    }
                }
            }
            String exact = TargetLookupCache.buildCompositeKey(rawKeys, false, false);
            if (exact == null) {
                return null;
            }
            byte[] b = dataMap.get("E" + exact);
            if (b != null) {
                return deserializeRowCompact(b);
            }
            String aligned = TargetLookupCache.buildAlignedCompositeKey(
                    rawKeys, keyPartNumeric, keyPartTemporal, false);
            if (aligned != null) {
                if (!aligned.equals(exact)) {
                    b = dataMap.get("E" + aligned);
                    if (b != null) return deserializeRowCompact(b);
                }
                if (hasRtrimKeys) {
                    b = dataMap.get("R" + aligned);
                    if (b != null) return deserializeRowCompact(b);
                }
            }
            if (hasRtrimKeys) {
                String trimmed = TargetLookupCache.buildCompositeKey(rawKeys, true, false);
                if (trimmed != null && !trimmed.equals(aligned)) {
                    b = dataMap.get("R" + trimmed);
                    if (b != null) return deserializeRowCompact(b);
                }
            }
            if (caseInsensitiveFallback && hasLowerKeys) {
                String lower = TargetLookupCache.buildCompositeKey(rawKeys, true, true);
                if (lower != null) {
                    b = dataMap.get("L" + lower);
                    if (b != null) return deserializeRowCompact(b);
                }
            }
            return null;
        } catch (RuntimeException e) {
            if (closed.get()) {
                return null;
            }
            throw e;
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        try {
            HTreeMap<String, byte[]> ordMap = this.bestOrderMap;
            this.bestOrderMap = null;
            if (ordMap != null && !ordMap.isClosed()) {
                try {
                    ordMap.close();
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            if (this.db != null && !this.db.isClosed()) {
                this.db.close();
            }
        } catch (Throwable e) {
            log.debug("Closing OffHeapLookupStore DB encountered minor error [file={}]: {}",
                    dbFilePath, e.getMessage());
        }
        deleteDbFilesQuietly();
    }

    private void deleteDbFilesQuietly() {
        if (dbFilePath == null) {
            return;
        }
        String base = dbFilePath.toString();
        String[] candidates = new String[]{base, base + ".p", base + ".t", base + ".wal.0"};
        for (String pathStr : candidates) {
            File f = new File(pathStr);
            if (!f.exists()) {
                continue;
            }
            try {
                if (!Files.deleteIfExists(f.toPath())) {
                    f.deleteOnExit();
                }
            } catch (Exception e) {
                f.deleteOnExit();
            }
        }
        Path parent = dbFilePath.getParent();
        Path namePath = dbFilePath.getFileName();
        if (parent != null && namePath != null && Files.isDirectory(parent)) {
            String prefix = namePath.toString() + ".";
            try (java.nio.file.DirectoryStream<Path> ds = Files.newDirectoryStream(parent)) {
                for (Path p : ds) {
                    Path fn = p.getFileName();
                    if (fn != null && fn.toString().startsWith(prefix) && Files.isRegularFile(p)) {
                        try {
                            if (!Files.deleteIfExists(p)) {
                                p.toFile().deleteOnExit();
                            }
                        } catch (Exception ignored) {
                            p.toFile().deleteOnExit();
                        }
                    }
                }
            } catch (Exception ignored) {
            }
        }
    }

    private boolean beatsExistingOrder(String mapKey, Object newOrderVal) {
        if (bestOrderMap == null) {
            return false;
        }
        byte[] curBytes = bestOrderMap.get(mapKey);
        Object curOrd = curBytes != null ? deserializeSingleValue(curBytes) : null;
        return TargetLookupCache.isBetterOrderValue(newOrderVal, curOrd, orderDesc);
    }

    // =========================================================================
    // Compact Binary Row & Value Serialization (10x smaller/faster than OOS)
    // =========================================================================

    private byte[] serializeRowCompact(Map<String, Object> row) {
        try {
            if (sharedColumnLabels == null && !row.isEmpty()) {
                sharedColumnLabels = row.keySet().toArray(new String[row.size()]);
            }
            String[] labels = this.sharedColumnLabels;
            boolean matchesShared = labels != null && row.size() == labels.length;
            if (matchesShared) {
                int idx = 0;
                for (String k : row.keySet()) {
                    if (!labels[idx++].equals(k)) {
                        matchesShared = false;
                        break;
                    }
                }
            }

            ByteArrayOutputStream baos = new ByteArrayOutputStream(Math.max(32, row.size() * 20));
            DataOutputStream dos = new DataOutputStream(baos);
            if (matchesShared) {
                dos.writeByte(SCHEMA_SHARED);
                for (Object val : row.values()) {
                    writeValue(dos, val);
                }
            } else {
                dos.writeByte(SCHEMA_INLINE);
                dos.writeInt(row.size());
                for (Map.Entry<String, Object> e : row.entrySet()) {
                    writeString(dos, e.getKey() != null ? e.getKey() : "");
                    writeValue(dos, e.getValue());
                }
            }
            dos.flush();
            return baos.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException("Failed to serialize lookup row for OffHeapLookupStore", e);
        }
    }

    private TargetLookupCache.CaseInsensitiveRowMap deserializeRowCompact(byte[] bytes) {
        try {
            DataInputStream dis = new DataInputStream(new ByteArrayInputStream(bytes));
            byte mode = dis.readByte();
            LinkedHashMap<String, Object> map;
            if (mode == SCHEMA_SHARED) {
                String[] labels = this.sharedColumnLabels;
                int len = labels != null ? labels.length : 0;
                map = new LinkedHashMap<String, Object>(Math.max(4, len * 2));
                for (int i = 0; i < len; i++) {
                    map.put(labels[i], readValue(dis));
                }
            } else if (mode == SCHEMA_INLINE) {
                int count = dis.readInt();
                map = new LinkedHashMap<String, Object>(Math.max(4, count * 2));
                for (int i = 0; i < count; i++) {
                    String label = readString(dis);
                    Object val = readValue(dis);
                    map.put(label, val);
                }
            } else {
                throw new IOException("Unknown OffHeapLookupStore row encoding mode: " + mode);
            }
            return new TargetLookupCache.CaseInsensitiveRowMap(map);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to deserialize lookup row from OffHeapLookupStore", e);
        }
    }

    /**
     * Standalone self-describing binary serializer for LinkedHashMap rows (useful for tests & diagnostics).
     */
    public static byte[] serializeRow(Map<String, Object> row) {
        try {
            int sz = row != null ? row.size() : 0;
            ByteArrayOutputStream baos = new ByteArrayOutputStream(Math.max(32, sz * 24));
            DataOutputStream dos = new DataOutputStream(baos);
            dos.writeByte(SCHEMA_INLINE);
            dos.writeInt(sz);
            if (row != null) {
                for (Map.Entry<String, Object> e : row.entrySet()) {
                    writeString(dos, e.getKey() != null ? e.getKey() : "");
                    writeValue(dos, e.getValue());
                }
            }
            dos.flush();
            return baos.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException("Failed to serialize row", e);
        }
    }

    /**
     * Standalone self-describing binary deserializer returning LinkedHashMap with exact column label order & types.
     */
    public static LinkedHashMap<String, Object> deserializeRow(byte[] bytes) {
        try {
            DataInputStream dis = new DataInputStream(new ByteArrayInputStream(bytes));
            byte mode = dis.readByte();
            if (mode != SCHEMA_INLINE) {
                throw new IOException("Expected inline schema header (2), got " + mode);
            }
            int count = dis.readInt();
            LinkedHashMap<String, Object> map = new LinkedHashMap<String, Object>(Math.max(4, count * 2));
            for (int i = 0; i < count; i++) {
                String label = readString(dis);
                Object val = readValue(dis);
                map.put(label, val);
            }
            return map;
        } catch (IOException e) {
            throw new IllegalStateException("Failed to deserialize row", e);
        }
    }

    private static byte[] serializeSingleValue(Object val) {
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream(24);
            DataOutputStream dos = new DataOutputStream(baos);
            writeValue(dos, val);
            dos.flush();
            return baos.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException("Failed to serialize order value", e);
        }
    }

    private static Object deserializeSingleValue(byte[] bytes) {
        try {
            return readValue(new DataInputStream(new ByteArrayInputStream(bytes)));
        } catch (IOException e) {
            throw new IllegalStateException("Failed to deserialize order value", e);
        }
    }

    private static void writeString(DataOutput out, String s) throws IOException {
        byte[] utf8 = s.getBytes(StandardCharsets.UTF_8);
        out.writeInt(utf8.length);
        out.write(utf8);
    }

    private static String readString(DataInput in) throws IOException {
        int len = in.readInt();
        if (len <= 0) {
            return "";
        }
        byte[] utf8 = new byte[len];
        in.readFully(utf8);
        return new String(utf8, StandardCharsets.UTF_8);
    }

    private static void writeValue(DataOutput out, Object val) throws IOException {
        if (val == null) {
            out.writeByte(TAG_NULL);
        } else if (val instanceof String) {
            out.writeByte(TAG_STRING);
            writeString(out, (String) val);
        } else if (val instanceof Long) {
            out.writeByte(TAG_LONG);
            out.writeLong(((Long) val).longValue());
        } else if (val instanceof Integer) {
            out.writeByte(TAG_INT);
            out.writeInt(((Integer) val).intValue());
        } else if (val instanceof BigDecimal) {
            BigDecimal bd = (BigDecimal) val;
            byte[] unscaled = bd.unscaledValue().toByteArray();
            out.writeByte(TAG_BIG_DECIMAL);
            out.writeInt(bd.scale());
            out.writeInt(unscaled.length);
            out.write(unscaled);
        } else if (val instanceof Double) {
            out.writeByte(TAG_DOUBLE);
            out.writeDouble(((Double) val).doubleValue());
        } else if (val instanceof Float) {
            out.writeByte(TAG_FLOAT);
            out.writeFloat(((Float) val).floatValue());
        } else if (val instanceof Boolean) {
            out.writeByte(TAG_BOOLEAN);
            out.writeBoolean(((Boolean) val).booleanValue());
        } else if (val instanceof Timestamp) {
            Timestamp ts = (Timestamp) val;
            out.writeByte(TAG_TIMESTAMP);
            out.writeLong(ts.getTime());
            out.writeInt(ts.getNanos());
        } else if (val instanceof Date) {
            out.writeByte(TAG_SQL_DATE);
            out.writeLong(((Date) val).getTime());
        } else if (val instanceof Time) {
            out.writeByte(TAG_SQL_TIME);
            out.writeLong(((Time) val).getTime());
        } else if (val instanceof LocalDate) {
            LocalDate ld = (LocalDate) val;
            out.writeByte(TAG_LOCAL_DATE);
            out.writeInt(ld.getYear());
            out.writeByte(ld.getMonthValue());
            out.writeByte(ld.getDayOfMonth());
        } else if (val instanceof LocalDateTime) {
            LocalDateTime ldt = (LocalDateTime) val;
            out.writeByte(TAG_LOCAL_DATE_TIME);
            out.writeInt(ldt.getYear());
            out.writeByte(ldt.getMonthValue());
            out.writeByte(ldt.getDayOfMonth());
            out.writeByte(ldt.getHour());
            out.writeByte(ldt.getMinute());
            out.writeByte(ldt.getSecond());
            out.writeInt(ldt.getNano());
        } else if (val instanceof LocalTime) {
            LocalTime lt = (LocalTime) val;
            out.writeByte(TAG_LOCAL_TIME);
            out.writeByte(lt.getHour());
            out.writeByte(lt.getMinute());
            out.writeByte(lt.getSecond());
            out.writeInt(lt.getNano());
        } else if (val instanceof byte[]) {
            byte[] b = (byte[]) val;
            out.writeByte(TAG_BYTES);
            out.writeInt(b.length);
            out.write(b);
        } else if (val instanceof Short) {
            out.writeByte(TAG_SHORT);
            out.writeShort(((Short) val).shortValue());
        } else if (val instanceof Byte) {
            out.writeByte(TAG_BYTE);
            out.writeByte(((Byte) val).byteValue());
        } else if (val instanceof BigInteger) {
            byte[] b = ((BigInteger) val).toByteArray();
            out.writeByte(TAG_BIG_INTEGER);
            out.writeInt(b.length);
            out.write(b);
        } else if (val instanceof java.util.Date) {
            out.writeByte(TAG_UTIL_DATE);
            out.writeLong(((java.util.Date) val).getTime());
        } else {
            out.writeByte(TAG_FALLBACK_STRING);
            writeString(out, String.valueOf(val));
        }
    }

    private static Object readValue(DataInput in) throws IOException {
        byte tag = in.readByte();
        switch (tag) {
            case TAG_NULL:
                return null;
            case TAG_STRING:
            case TAG_FALLBACK_STRING:
                return readString(in);
            case TAG_LONG:
                return Long.valueOf(in.readLong());
            case TAG_INT:
                return Integer.valueOf(in.readInt());
            case TAG_SHORT:
                return Short.valueOf(in.readShort());
            case TAG_BYTE:
                return Byte.valueOf(in.readByte());
            case TAG_BIG_DECIMAL: {
                int scale = in.readInt();
                int len = in.readInt();
                byte[] unscaled = new byte[len];
                in.readFully(unscaled);
                return new BigDecimal(new BigInteger(unscaled), scale);
            }
            case TAG_BIG_INTEGER: {
                int len = in.readInt();
                byte[] b = new byte[len];
                in.readFully(b);
                return new BigInteger(b);
            }
            case TAG_DOUBLE:
                return Double.valueOf(in.readDouble());
            case TAG_FLOAT:
                return Float.valueOf(in.readFloat());
            case TAG_BOOLEAN:
                return Boolean.valueOf(in.readBoolean());
            case TAG_TIMESTAMP: {
                long time = in.readLong();
                int nanos = in.readInt();
                Timestamp ts = new Timestamp(time);
                ts.setNanos(nanos);
                return ts;
            }
            case TAG_SQL_DATE:
                return new Date(in.readLong());
            case TAG_SQL_TIME:
                return new Time(in.readLong());
            case TAG_UTIL_DATE:
                return new java.util.Date(in.readLong());
            case TAG_LOCAL_DATE:
                return LocalDate.of(in.readInt(), in.readByte(), in.readByte());
            case TAG_LOCAL_DATE_TIME:
                return LocalDateTime.of(
                        in.readInt(), in.readByte(), in.readByte(),
                        in.readByte(), in.readByte(), in.readByte(), in.readInt());
            case TAG_LOCAL_TIME:
                return LocalTime.of(in.readByte(), in.readByte(), in.readByte(), in.readInt());
            case TAG_BYTES: {
                int len = in.readInt();
                byte[] b = new byte[len];
                in.readFully(b);
                return b;
            }
            default:
                throw new IOException("Unknown OffHeapLookupStore value tag: " + tag);
        }
    }
}
