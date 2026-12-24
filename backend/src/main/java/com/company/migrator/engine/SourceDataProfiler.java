package com.company.migrator.engine;

import com.company.migrator.datasource.DynamicDataSourceManager;
import com.company.migrator.dto.dsl.MappingJobDsl;
import com.company.migrator.entity.MigDatasource;
import com.company.migrator.entity.MigProject;
import com.company.migrator.service.MetadataService;
import com.company.migrator.spi.DbDialect;
import com.company.migrator.spi.DialectRegistry;
import com.company.migrator.spi.MetadataInspector;
import com.company.migrator.spi.model.ColumnMeta;
import com.company.migrator.spi.model.SequenceMeta;
import com.company.migrator.spi.model.TableMeta;
import com.company.migrator.spi.model.TableSummary;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import lombok.Data;
import org.springframework.stereotype.Component;

/**
 * Lightweight streaming source data profiler (read-only, capped Top-N sample).
 * Detects real UTF-8 byte lengths, null ratios, NUL/newline/padding anomalies, mixed date formats,
 * and low-cardinality enum candidates for one-click dictionary generation.
 */
@Component
public class SourceDataProfiler {

    private static final int MAX_TRACKED_DISTINCT = 500;
    private static final int TOP_VALUES_LIMIT = 20;

    private static final Pattern DATE_DASH = Pattern.compile("^\\d{4}-\\d{1,2}-\\d{1,2}(?:[ T]\\d{2}:\\d{2}:\\d{2}(?:\\.\\d+)?)?$");
    private static final Pattern DATE_SLASH = Pattern.compile("^\\d{4}/\\d{1,2}/\\d{1,2}(?:\\s\\d{2}:\\d{2}:\\d{2})?$");
    private static final Pattern DATE_COMPACT8 = Pattern.compile("^\\d{8}$");
    private static final Pattern DATE_COMPACT14 = Pattern.compile("^\\d{14}$");
    private static final Pattern PAT_PHONE = Pattern.compile("^1[3-9]\\d{9}$");
    private static final Pattern PAT_IDCARD = Pattern.compile("^(?:\\d{15}|\\d{17}[0-9Xx])$");
    private static final Pattern PAT_EMAIL = Pattern.compile("^[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$");
    private static final Pattern PAT_SCI = Pattern.compile("^[+-]?\\d+(?:\\.\\d+)?[Ee][+-]?\\d+$");

    private final DynamicDataSourceManager dsManager;
    private final DialectRegistry dialectRegistry;
    private final MetadataService metadataService;

    public SourceDataProfiler(DynamicDataSourceManager dsManager,
                              DialectRegistry dialectRegistry,
                              MetadataService metadataService) {
        this.dsManager = dsManager;
        this.dialectRegistry = dialectRegistry;
        this.metadataService = metadataService;
    }

    public SourceProfileResult profile(MigProject project,
                                       MigDatasource sourceDs,
                                       MappingJobDsl.SourceSpec sourceSpec,
                                       int sampleSize) throws Exception {
        long t0 = System.currentTimeMillis();
        int safeLimit = Math.min(Math.max(20, sampleSize), 2000);
        DbDialect srcDialect = dialectRegistry.get(sourceDs.getDbType());
        MetadataInspector cachedInspector = buildCachedInspector(
                sourceDs.getId(), project.getSourceSchema(), srcDialect.metadataInspector());

        SourceProfileResult result = new SourceProfileResult();
        try (Connection conn = dsManager.getConnection(sourceDs)) {
            SourceSqlBuilder.CompiledSourceSql compiled = SourceSqlBuilder.build(
                    sourceSpec, project.getSourceSchema(), conn, cachedInspector, srcDialect.sqlQuoter());
            String sampleSql = srcDialect.sqlQuoter().wrapLimit(compiled.getSql(), safeLimit);
            result.setSampleSql(sampleSql);

            boolean origReadOnly = false;
            boolean readOnlyChanged = false;
            try {
                origReadOnly = conn.isReadOnly();
                if (!origReadOnly) {
                    conn.setReadOnly(true);
                    readOnlyChanged = true;
                }
            } catch (Throwable ignored) {
            }
            try {
                boolean isCustomSql = sourceSpec != null && "CUSTOM_SQL".equalsIgnoreCase(sourceSpec.getMode());
                try {
                    executeProfileQuery(conn, sampleSql, safeLimit, compiled, srcDialect, result);
                } catch (Exception firstEx) {
                    if (isCustomSql && SourceSqlBuilder.shouldFallbackUnwrappedCustomSql(firstEx, compiled.getSql())) {
                        result.getColumns().clear();
                        result.getColumnList().clear();
                        result.setSampledRows(0);
                        sampleSql = compiled.getSql();
                        result.setSampleSql(sampleSql);
                        executeProfileQuery(conn, sampleSql, safeLimit, compiled, srcDialect, result);
                    } else {
                        throw firstEx;
                    }
                }
            } finally {
                if (readOnlyChanged) {
                    try {
                        conn.setReadOnly(origReadOnly);
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
        result.setElapsedMs(System.currentTimeMillis() - t0);
        return result;
    }

    private void executeProfileQuery(Connection conn,
                                     String sampleSql,
                                     int safeLimit,
                                     SourceSqlBuilder.CompiledSourceSql compiled,
                                     DbDialect srcDialect,
                                     SourceProfileResult result) throws SQLException {
        try (Statement st = conn.createStatement()) {
            try { st.setQueryTimeout(15); } catch (Throwable ignored) {}
            try { st.setMaxRows(safeLimit); } catch (Throwable ignored) {}
            try { st.setFetchSize(Math.min(500, safeLimit)); } catch (Throwable ignored) {}

            try (ResultSet rs = st.executeQuery(sampleSql)) {
                ResultSetMetaData rsmd = rs.getMetaData();
                int colCount = rsmd.getColumnCount();
                List<String> colNames = SourceSqlBuilder.extractUniqueColumnLabels(rsmd, compiled.getColumnAliases());
                List<ColAccumulator> accs = new ArrayList<ColAccumulator>(colCount);
                for (int i = 1; i <= colCount; i++) {
                    String colName = i <= colNames.size() ? colNames.get(i - 1) : rsmd.getColumnLabel(i);
                    ColumnMeta cm = i <= compiled.getColumnMetas().size()
                            ? compiled.getColumnMetas().get(i - 1)
                            : null;
                    accs.add(new ColAccumulator(colName, cm));
                }

                int rowCount = 0;
                while (rowCount < safeLimit && rs.next()) {
                    rowCount++;
                    for (int i = 1; i <= colCount; i++) {
                        ColAccumulator acc = accs.get(i - 1);
                        if (acc.skipBinaryLob) {
                            // Skip reading multi-MB BLOB/BINARY payloads during lightweight profiling
                            Object probe = rs.getObject(i);
                            acc.acceptBinaryPresence(probe != null);
                            continue;
                        }
                        Object val = srcDialect.typeMapper().readValue(rs, i, acc.meta);
                        acc.accept(val);
                    }
                }

                result.setSampledRows(rowCount);
                for (ColAccumulator acc : accs) {
                    ColumnProfile cp = acc.toProfile(rowCount);
                    result.getColumns().put(cp.getColName(), cp);
                    result.getColumnList().add(cp);
                }
            }
        }
    }

    private MetadataInspector buildCachedInspector(final Long dsId,
                                                   final String defaultSchema,
                                                   final MetadataInspector delegate) {
        return new MetadataInspector() {
            @Override
            public List<String> listSchemas(Connection conn) throws SQLException {
                return delegate.listSchemas(conn);
            }

            @Override
            public List<TableSummary> listTables(Connection conn, String schema) throws SQLException {
                return delegate.listTables(conn, schema);
            }

            @Override
            public TableMeta inspectTable(Connection conn, String schema, String table) throws SQLException {
                if (dsId != null && table != null) {
                    try {
                        String sc = (schema != null && !schema.trim().isEmpty()) ? schema.trim() : defaultSchema;
                        return metadataService.inspectTable(dsId, sc, table);
                    } catch (Exception ignored) {
                    }
                }
                return delegate.inspectTable(conn, schema, table);
            }

            @Override
            public SequenceMeta inspectAutoIncrement(Connection conn, String schema, String table, String pkCol) throws SQLException {
                return delegate.inspectAutoIncrement(conn, schema, table, pkCol);
            }
        };
    }

    private static class ColAccumulator {
        final String colName;
        final ColumnMeta meta;
        final boolean skipBinaryLob;
        int nonNullCount = 0;
        int nullCount = 0;
        int emptyStringCount = 0;
        int maxCharLen = 0;
        int maxUtf8Bytes = 0;
        boolean hasNulChar = false;
        boolean hasNewline = false;
        boolean hasLeadingOrTrailingSpace = false;
        boolean distinctCapped = false;
        int phoneHits = 0;
        int idCardHits = 0;
        int emailHits = 0;
        int fullWidthSpaceHits = 0;
        int sciNotationHits = 0;
        final Map<String, Integer> freq = new HashMap<String, Integer>();
        final Set<String> observedDateStyles = new HashSet<String>();

        ColAccumulator(String colName, ColumnMeta meta) {
            this.colName = colName;
            this.meta = meta;
            this.skipBinaryLob = (meta != null && meta.getCanonicalType() == com.company.migrator.spi.model.CanonicalType.BLOB);
        }

        void acceptBinaryPresence(boolean present) {
            if (!present) {
                nullCount++;
            } else {
                nonNullCount++;
            }
        }

        void accept(Object val) {
            if (val == null) {
                nullCount++;
                return;
            }
            nonNullCount++;
            String s = String.valueOf(val);
            int len = s.length();
            if (len == 0) {
                emptyStringCount++;
            } else {
                if (len > maxCharLen) {
                    maxCharLen = len;
                }
                int utf8Len = computeUtf8ByteLength(s);
                if (utf8Len > maxUtf8Bytes) {
                    maxUtf8Bytes = utf8Len;
                }
                int scanLimit = Math.min(len, 4096);
                if (!hasNulChar && indexOfBounded(s, '\0', scanLimit) >= 0) {
                    hasNulChar = true;
                }
                if (!hasNewline && (indexOfBounded(s, '\n', scanLimit) >= 0 || indexOfBounded(s, '\r', scanLimit) >= 0)) {
                    hasNewline = true;
                }
                if (!hasLeadingOrTrailingSpace && val instanceof CharSequence && (s.charAt(0) == ' ' || s.charAt(len - 1) == ' ')) {
                    hasLeadingOrTrailingSpace = true;
                }
                if (val instanceof CharSequence && len <= 64) {
                    if (s.indexOf('\u3000') >= 0) {
                        fullWidthSpaceHits++;
                    }
                    String trimmed = s.trim();
                    int tLen = trimmed.length();
                    if (tLen == 11 && PAT_PHONE.matcher(trimmed).matches()) {
                        phoneHits++;
                    } else if ((tLen == 15 || tLen == 18) && PAT_IDCARD.matcher(trimmed).matches()) {
                        idCardHits++;
                    } else if (tLen >= 5 && tLen <= 64 && trimmed.indexOf('@') > 0 && PAT_EMAIL.matcher(trimmed).matches()) {
                        emailHits++;
                    } else if (tLen <= 32 && (trimmed.indexOf('E') > 0 || trimmed.indexOf('e') > 0) && PAT_SCI.matcher(trimmed).matches()) {
                        sciNotationHits++;
                    }
                }
                if (val instanceof CharSequence && len <= 30 && observedDateStyles.size() < 4) {
                    String trimmed = s.trim();
                    if (DATE_DASH.matcher(trimmed).matches()) {
                        observedDateStyles.add("DASH");
                    } else if (DATE_SLASH.matcher(trimmed).matches()) {
                        observedDateStyles.add("SLASH");
                    } else if (DATE_COMPACT8.matcher(trimmed).matches()) {
                        observedDateStyles.add("COMPACT8");
                    } else if (DATE_COMPACT14.matcher(trimmed).matches()) {
                        observedDateStyles.add("COMPACT14");
                    }
                }
            }

            if (len <= 120) {
                String key = (val instanceof CharSequence) ? s.trim() : s;
                Integer cnt = freq.get(key);
                if (cnt != null) {
                    freq.put(key, cnt + 1);
                } else if (freq.size() < MAX_TRACKED_DISTINCT) {
                    freq.put(key, 1);
                } else {
                    distinctCapped = true;
                }
            } else {
                distinctCapped = true;
            }
        }

        ColumnProfile toProfile(int totalRows) {
            ColumnProfile cp = new ColumnProfile();
            cp.setColName(colName);
            cp.setTotalRows(totalRows);
            cp.setNonNullCount(nonNullCount);
            cp.setNullCount(nullCount);
            cp.setNullRatio(totalRows > 0 ? Math.round((nullCount * 10000.0) / totalRows) / 10000.0 : 0.0);
            cp.setEmptyStringCount(emptyStringCount);
            cp.setMaxCharLen(maxCharLen);
            cp.setMaxUtf8Bytes(maxUtf8Bytes);
            cp.setHasNulChar(hasNulChar);
            cp.setHasNewline(hasNewline);
            cp.setHasLeadingOrTrailingSpace(hasLeadingOrTrailingSpace);
            cp.setHasMixedDateFormats(observedDateStyles.size() > 1);
            cp.setDistinctCount(freq.size());
            cp.setDistinctCapped(distinctCapped);

            // Top values
            List<Map.Entry<String, Integer>> entries = new ArrayList<Map.Entry<String, Integer>>(freq.entrySet());
            Collections.sort(entries, new Comparator<Map.Entry<String, Integer>>() {
                @Override
                public int compare(Map.Entry<String, Integer> a, Map.Entry<String, Integer> b) {
                    int c = Integer.compare(b.getValue(), a.getValue());
                    return c != 0 ? c : a.getKey().compareTo(b.getKey());
                }
            });
            int lim = Math.min(TOP_VALUES_LIMIT, entries.size());
            for (int i = 0; i < lim; i++) {
                Map.Entry<String, Integer> e = entries.get(i);
                ValueFreq vf = new ValueFreq();
                vf.setValue(e.getKey());
                vf.setCount(e.getValue());
                vf.setRatio(nonNullCount > 0 ? Math.round((e.getValue() * 10000.0) / nonNullCount) / 10000.0 : 0.0);
                cp.getTopValues().add(vf);
            }

            // Dict candidate heuristic: low cardinality discrete values (2..20 distinct, <= 40 chars, not PK)
            boolean isPk = meta != null && meta.isPrimaryKey();
            boolean isDictCandidate = !isPk
                    && !distinctCapped
                    && nonNullCount >= 2
                    && freq.size() >= 1
                    && freq.size() <= 20
                    && maxCharLen <= 40
                    && (nonNullCount >= freq.size() * 2 || freq.size() <= 8);
            cp.setDictCandidate(isDictCandidate);

            // Suggested cleaning transforms
            Set<String> suggested = new LinkedHashSet<String>();
            if (hasNulChar) {
                suggested.add("STRIP_NUL");
            }
            if (hasLeadingOrTrailingSpace) {
                suggested.add("TRIM");
            }
            if (hasNewline && maxCharLen <= 200) {
                suggested.add("REMOVE_NEWLINE");
            }
            if (observedDateStyles.size() > 1) {
                suggested.add("FORMAT_DATE(yyyy-MM-dd)");
            }

            // Sensitive & dirty pattern sniffing (zero extra DB I/O)
            List<SensitivePatternHit> patterns = new ArrayList<SensitivePatternHit>();
            if (nonNullCount > 0) {
                double phoneRatio = (double) phoneHits / nonNullCount;
                if (phoneHits >= 2 && phoneRatio >= 0.30) {
                    SensitivePatternHit hit = new SensitivePatternHit();
                    hit.setKind("PHONE");
                    hit.setLabel("手机号");
                    hit.setMatchCount(phoneHits);
                    hit.setRatio(Math.round(phoneRatio * 10000.0) / 10000.0);
                    hit.setSuggestedTransform("MASK_PHONE");
                    patterns.add(hit);
                    if (phoneRatio >= 0.50) suggested.add("MASK_PHONE");
                }
                double idRatio = (double) idCardHits / nonNullCount;
                if (idCardHits >= 2 && idRatio >= 0.30) {
                    SensitivePatternHit hit = new SensitivePatternHit();
                    hit.setKind("IDCARD");
                    hit.setLabel("身份证号");
                    hit.setMatchCount(idCardHits);
                    hit.setRatio(Math.round(idRatio * 10000.0) / 10000.0);
                    hit.setSuggestedTransform("MASK_IDCARD");
                    patterns.add(hit);
                    if (idRatio >= 0.50) suggested.add("MASK_IDCARD");
                }
                double emailRatio = (double) emailHits / nonNullCount;
                if (emailHits >= 2 && emailRatio >= 0.30) {
                    SensitivePatternHit hit = new SensitivePatternHit();
                    hit.setKind("EMAIL");
                    hit.setLabel("电子邮箱");
                    hit.setMatchCount(emailHits);
                    hit.setRatio(Math.round(emailRatio * 10000.0) / 10000.0);
                    patterns.add(hit);
                }
                if (fullWidthSpaceHits >= 1) {
                    SensitivePatternHit hit = new SensitivePatternHit();
                    hit.setKind("FULLWIDTH_SPACE");
                    hit.setLabel("全角空格");
                    hit.setMatchCount(fullWidthSpaceHits);
                    hit.setRatio(Math.round(((double) fullWidthSpaceHits / nonNullCount) * 10000.0) / 10000.0);
                    hit.setSuggestedTransform("TRIM");
                    patterns.add(hit);
                    suggested.add("TRIM");
                }
                if (sciNotationHits >= 1) {
                    SensitivePatternHit hit = new SensitivePatternHit();
                    hit.setKind("SCI_NOTATION");
                    hit.setLabel("科学计数法串");
                    hit.setMatchCount(sciNotationHits);
                    hit.setRatio(Math.round(((double) sciNotationHits / nonNullCount) * 10000.0) / 10000.0);
                    hit.setSuggestedTransform("TO_DECIMAL");
                    patterns.add(hit);
                }
            }
            cp.setSensitivePatterns(patterns);
            cp.setSuggestedTransforms(new ArrayList<String>(suggested));
            return cp;
        }

        private static int computeUtf8ByteLength(String s) {
            int bytes = 0;
            int len = s.length();
            for (int i = 0; i < len; i++) {
                char c = s.charAt(i);
                if (c < 0x80) {
                    bytes += 1;
                } else if (c < 0x800) {
                    bytes += 2;
                } else if (Character.isHighSurrogate(c) && i + 1 < len && Character.isLowSurrogate(s.charAt(i + 1))) {
                    bytes += 4;
                    i++;
                } else {
                    bytes += 3;
                }
            }
            return bytes;
        }

        private static int indexOfBounded(String s, char target, int limit) {
            for (int i = 0; i < limit; i++) {
                if (s.charAt(i) == target) {
                    return i;
                }
            }
            return -1;
        }
    }

    @Data
    public static class SourceProfileResult {
        private String sampleSql;
        private int sampledRows;
        private long elapsedMs;
        private Map<String, ColumnProfile> columns = new LinkedHashMap<String, ColumnProfile>();
        private List<ColumnProfile> columnList = new ArrayList<ColumnProfile>();
    }

    @Data
    public static class ColumnProfile {
        private String colName;
        private int totalRows;
        private int nonNullCount;
        private int nullCount;
        private double nullRatio;
        private int emptyStringCount;
        private int maxCharLen;
        private int maxUtf8Bytes;
        private boolean hasNulChar;
        private boolean hasNewline;
        private boolean hasLeadingOrTrailingSpace;
        private boolean hasMixedDateFormats;
        private int distinctCount;
        private boolean distinctCapped;
        private boolean dictCandidate;
        private List<ValueFreq> topValues = new ArrayList<ValueFreq>();
        private List<String> suggestedTransforms = new ArrayList<String>();
        private List<SensitivePatternHit> sensitivePatterns = new ArrayList<SensitivePatternHit>();
    }

    @Data
    public static class SensitivePatternHit {
        private String kind;
        private String label;
        private int matchCount;
        private double ratio;
        private String suggestedTransform;
    }

    @Data
    public static class ValueFreq {
        private String value;
        private int count;
        private double ratio;
    }
}
