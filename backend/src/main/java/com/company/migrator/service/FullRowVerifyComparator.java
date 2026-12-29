package com.company.migrator.service;

import com.company.migrator.dto.dsl.MappingJobDsl;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Date;
import java.sql.Time;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import lombok.Data;

/**
 * 全量逐行全字段精校比对器：
 * - 负责非确定性列自动识别（含 $ctx / $tgt 传递闭包）
 * - 负责跨异构库字段值标准化与容差比对（数值容差 / 时间毫秒尾零 / Oracle 空串等价 NULL / 二进制）
 * - 负责单主键与联合主键有序比较（对齐 SQL ORDER BY）
 * - 负责 MULTISET_HASH 的规范化 128-bit SHA-256 行哈希计算
 */
public final class FullRowVerifyComparator {

    public static final BigDecimal DEFAULT_NUMERIC_TOLERANCE = new BigDecimal("0.0001");
    private static final DateTimeFormatter DT_SEC_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter TIME_SEC_FMT = DateTimeFormatter.ofPattern("HH:mm:ss");
    private static final char[] HEX_CHARS = "0123456789abcdef".toCharArray();
    private static final Pattern CTX_REF_PATTERN = Pattern.compile("\\$ctx\\.([A-Za-z_\\u4e00-\\u9fa5][A-Za-z0-9_\\u4e00-\\u9fa5]*)");
    private static final Pattern TGT_REF_PATTERN = Pattern.compile("\\$tgt\\.([A-Za-z_\\u4e00-\\u9fa5][A-Za-z0-9_\\u4e00-\\u9fa5]*)");
    private static final Pattern TS_STR_PATTERN = Pattern.compile("^(\\d{4}-\\d{2}-\\d{2})[ T](\\d{2}:\\d{2}:\\d{2})(?:\\.(\\d+))?$");
    private static final Pattern LEADING_ZERO_INT_PATTERN = Pattern.compile("^[+-]?0\\d+$");
    private static final Pattern NUMERIC_STR_PATTERN = Pattern.compile("^[+-]?(?:\\d+(?:\\.\\d+)?|\\.\\d+)$");

    private FullRowVerifyComparator() {
    }

    @Data
    public static class CompareOptions {
        private boolean ignoreNonDeterministic = true;
        private BigDecimal numericTolerance = DEFAULT_NUMERIC_TOLERANCE;
        private boolean ignoreTimestampTrailingZeros = true;

        public CompareOptions() {
        }

        public CompareOptions(boolean ignoreNonDeterministic,
                              BigDecimal numericTolerance,
                              boolean ignoreTimestampTrailingZeros) {
            this.ignoreNonDeterministic = ignoreNonDeterministic;
            this.numericTolerance = numericTolerance != null ? numericTolerance : DEFAULT_NUMERIC_TOLERANCE;
            this.ignoreTimestampTrailingZeros = ignoreTimestampTrailingZeros;
        }
    }

    @Data
    public static class FieldDiff {
        private String col;
        private String expected;
        private String actual;
        private String mappingMode;

        public FieldDiff() {
        }

        public FieldDiff(String col, String expected, String actual, String mappingMode) {
            this.col = col;
            this.expected = expected;
            this.actual = actual;
            this.mappingMode = mappingMode;
        }
    }

    /**
     * 判断表达式是否包含非确定性函数（now/uuid/sysdate/seqNext/tableSeq/snowflake/rand 等）。
     */
    public static boolean isNonDeterministicExpr(String expr) {
        if (expr == null || expr.trim().isEmpty()) {
            return false;
        }
        String low = expr.toLowerCase(Locale.ROOT);
        return low.contains("now(")
                || low.contains("sysdate")
                || low.contains("current_timestamp")
                || low.contains("uuid(")
                || low.contains("uuid32(")
                || low.contains("uuid7(")
                || low.contains("uuid7_32(")
                || low.contains("snowflake(")
                || low.contains("seqnext(")
                || low.contains("tableseq(")
                || low.contains("timestamp(")
                || low.contains("rand(")
                || low.contains("random(");
    }

    /**
     * 识别目标表中因非确定性表达式（含 $ctx / $tgt 传递依赖）而需跳过的列清单。
     *
     * @param substitutedCtxVar 可选：当某 $ctx 变量已被 IdMapStore 反查替代为确定性值时，排除其非确定性标记
     */
    public static List<String> detectNonDeterministicCols(MappingJobDsl dsl,
                                                          MappingJobDsl.TargetTableSpec ts,
                                                          String substitutedCtxVar) {
        if (ts == null) {
            return new ArrayList<String>();
        }
        Set<String> nonDetCtxVars = new HashSet<String>();
        if (dsl != null && dsl.getContextVars() != null) {
            for (MappingJobDsl.ContextVarSpec cv : dsl.getContextVars()) {
                if (cv == null || cv.getName() == null || cv.getName().trim().isEmpty()) {
                    continue;
                }
                String name = cv.getName().trim();
                if (substitutedCtxVar != null && substitutedCtxVar.equals(name)) {
                    continue;
                }
                if (isNonDeterministicExpr(cv.getExpr())) {
                    nonDetCtxVars.add(name);
                }
            }
            // Propagate ctx -> ctx dependencies
            boolean changed = true;
            int guard = 0;
            while (changed && guard++ < 16) {
                changed = false;
                for (MappingJobDsl.ContextVarSpec cv : dsl.getContextVars()) {
                    if (cv == null || cv.getName() == null || cv.getExpr() == null) {
                        continue;
                    }
                    String name = cv.getName().trim();
                    if (nonDetCtxVars.contains(name) || (substitutedCtxVar != null && substitutedCtxVar.equals(name))) {
                        continue;
                    }
                    if (referencesAnyCtxVar(cv.getExpr(), nonDetCtxVars)) {
                        nonDetCtxVars.add(name);
                        changed = true;
                    }
                }
            }
        }

        List<MappingJobDsl.FieldMappingSpec> mappings = MappingJobDsl.effectiveFieldMappings(ts);
        Set<String> nonDetColsLower = new LinkedHashSet<String>();
        for (MappingJobDsl.FieldMappingSpec fm : mappings) {
            String col = fm.getTargetCol().trim();
            String mode = fm.getMode() != null ? fm.getMode().trim().toUpperCase(Locale.ROOT) : "DIRECT";
            if ("EXPR".equals(mode) && fm.getExpr() != null) {
                if (isNonDeterministicExpr(fm.getExpr()) || referencesAnyCtxVar(fm.getExpr(), nonDetCtxVars)) {
                    nonDetColsLower.add(col.toLowerCase(Locale.ROOT));
                }
            }
        }

        // Propagate $tgt.COL dependencies
        boolean changed = true;
        int guard = 0;
        while (changed && guard++ < 16) {
            changed = false;
            for (MappingJobDsl.FieldMappingSpec fm : mappings) {
                String col = fm.getTargetCol().trim();
                String low = col.toLowerCase(Locale.ROOT);
                if (nonDetColsLower.contains(low)) {
                    continue;
                }
                if (fm.getExpr() != null && referencesAnyTgtCol(fm.getExpr(), nonDetColsLower)) {
                    nonDetColsLower.add(low);
                    changed = true;
                }
            }
        }

        List<String> ordered = new ArrayList<String>();
        for (MappingJobDsl.FieldMappingSpec fm : mappings) {
            String col = fm.getTargetCol().trim();
            if (nonDetColsLower.contains(col.toLowerCase(Locale.ROOT))) {
                ordered.add(col);
            }
        }
        return ordered;
    }

    private static boolean referencesAnyCtxVar(String expr, Set<String> nonDetCtxVars) {
        if (expr == null || nonDetCtxVars.isEmpty() || !expr.contains("$ctx.")) {
            return false;
        }
        Matcher m = CTX_REF_PATTERN.matcher(expr);
        while (m.find()) {
            if (nonDetCtxVars.contains(m.group(1))) {
                return true;
            }
        }
        return false;
    }

    private static boolean referencesAnyTgtCol(String expr, Set<String> nonDetColsLower) {
        if (expr == null || nonDetColsLower.isEmpty() || !expr.contains("$tgt.")) {
            return false;
        }
        Matcher m = TGT_REF_PATTERN.matcher(expr);
        while (m.find()) {
            if (nonDetColsLower.contains(m.group(1).toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    /**
     * 逐字段比对期望值数组与目标实际值数组，返回全部不一致字段明细。
     */
    public static List<FieldDiff> compareRowFields(Object[] expectedValues,
                                                   Object[] actualValues,
                                                   String[] colNames,
                                                   String[] mappingModes,
                                                   boolean[] skipFlags,
                                                   CompareOptions options) {
        CompareOptions opts = options != null ? options : new CompareOptions();
        List<FieldDiff> diffs = null;
        int len = colNames.length;
        for (int i = 0; i < len; i++) {
            if (skipFlags != null && i < skipFlags.length && skipFlags[i]) {
                continue;
            }
            Object ev = (expectedValues != null && i < expectedValues.length) ? expectedValues[i] : null;
            Object av = (actualValues != null && i < actualValues.length) ? actualValues[i] : null;
            if (!valuesEqual(ev, av, opts)) {
                if (diffs == null) {
                    diffs = new ArrayList<FieldDiff>(4);
                }
                String mode = (mappingModes != null && i < mappingModes.length) ? mappingModes[i] : "DIRECT";
                diffs.add(new FieldDiff(
                        colNames[i],
                        formatDisplayValue(ev, opts),
                        formatDisplayValue(av, opts),
                        mode));
            }
        }
        return diffs != null ? diffs : java.util.Collections.<FieldDiff>emptyList();
    }

    /**
     * 判断两个异构数据库单元格值在当前比对口径下是否等价。
     */
    public static boolean valuesEqual(Object expected, Object actual, CompareOptions opts) {
        if (expected == actual) {
            return true;
        }
        CompareOptions eff = opts != null ? opts : new CompareOptions();
        boolean expEmpty = isNullOrEmpty(expected);
        boolean actEmpty = isNullOrEmpty(actual);
        if (expEmpty && actEmpty) {
            return true;
        }
        if (expEmpty || actEmpty) {
            return false;
        }

        // Binary values
        if (expected instanceof byte[] && actual instanceof byte[]) {
            return Arrays.equals((byte[]) expected, (byte[]) actual);
        }

        // Boolean comparison (handles Boolean vs 1/0/"true"/"false")
        if (expected instanceof Boolean || actual instanceof Boolean) {
            Boolean eb = toBooleanOrNull(expected);
            Boolean ab = toBooleanOrNull(actual);
            if (eb != null && ab != null) {
                return eb.booleanValue() == ab.booleanValue();
            }
        }

        // Numeric comparison
        BigDecimal ed = toBigDecimalIfNumeric(expected);
        BigDecimal ad = toBigDecimalIfNumeric(actual);
        if (ed != null && ad != null) {
            return decimalsEqual(ed, ad, eff.getNumericTolerance());
        }

        // Normalized string comparison (also covers Timestamp / LocalDateTime / Date / byte[] hex)
        String es = normalizeForCompare(expected, eff);
        String as = normalizeForCompare(actual, eff);
        if (es == null && as == null) {
            return true;
        }
        if (es == null || as == null) {
            return false;
        }
        if (es.equals(as)) {
            return true;
        }
        // Fallback numeric compare for numeric string representations (avoid treating leading-zero codes like "001" as numbers)
        if (isComparableNumericString(es) && isComparableNumericString(as)) {
            try {
                return decimalsEqual(new BigDecimal(es), new BigDecimal(as), eff.getNumericTolerance());
            } catch (Exception ignored) {
            }
        }
        return false;
    }

    private static boolean decimalsEqual(BigDecimal a, BigDecimal b, BigDecimal tolerance) {
        if (tolerance == null || tolerance.compareTo(BigDecimal.ZERO) <= 0) {
            return a.compareTo(b) == 0;
        }
        return a.subtract(b).abs().compareTo(tolerance) <= 0;
    }

    private static boolean isNullOrEmpty(Object v) {
        if (v == null) {
            return true;
        }
        if (v instanceof CharSequence) {
            return ((CharSequence) v).toString().trim().isEmpty();
        }
        return false;
    }

    private static Boolean toBooleanOrNull(Object v) {
        if (v instanceof Boolean) {
            return (Boolean) v;
        }
        if (v instanceof Number) {
            long lv = ((Number) v).longValue();
            if (lv == 1L) return Boolean.TRUE;
            if (lv == 0L) return Boolean.FALSE;
            return null;
        }
        if (v instanceof String) {
            String s = ((String) v).trim().toLowerCase(Locale.ROOT);
            if ("true".equals(s) || "1".equals(s) || "y".equals(s) || "t".equals(s)) return Boolean.TRUE;
            if ("false".equals(s) || "0".equals(s) || "n".equals(s) || "f".equals(s)) return Boolean.FALSE;
        }
        return null;
    }

    private static BigDecimal toBigDecimalIfNumeric(Object v) {
        if (v instanceof BigDecimal) {
            return (BigDecimal) v;
        }
        if (v instanceof BigInteger) {
            return new BigDecimal((BigInteger) v);
        }
        if (v instanceof Byte || v instanceof Short || v instanceof Integer || v instanceof Long) {
            return BigDecimal.valueOf(((Number) v).longValue());
        }
        if (v instanceof Float || v instanceof Double) {
            double d = ((Number) v).doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d)) {
                return null;
            }
            return BigDecimal.valueOf(d);
        }
        return null;
    }

    private static boolean isComparableNumericString(String s) {
        if (s == null || s.isEmpty() || s.length() > 64) {
            return false;
        }
        if (LEADING_ZERO_INT_PATTERN.matcher(s).matches()) {
            return false;
        }
        return NUMERIC_STR_PATTERN.matcher(s).matches();
    }

    public static String normalizeForCompare(Object v, CompareOptions opts) {
        if (v == null) {
            return null;
        }
        boolean ignoreTsTrailing = (opts == null) || opts.isIgnoreTimestampTrailingZeros();
        if (v instanceof byte[]) {
            return bytesToHex((byte[]) v);
        }
        if (v instanceof BigDecimal) {
            return fmtDecimal((BigDecimal) v);
        }
        if (v instanceof BigInteger) {
            return ((BigInteger) v).toString();
        }
        if (v instanceof Byte || v instanceof Short || v instanceof Integer || v instanceof Long) {
            return String.valueOf(((Number) v).longValue());
        }
        if (v instanceof Float || v instanceof Double) {
            double d = ((Number) v).doubleValue();
            if (!Double.isNaN(d) && !Double.isInfinite(d)) {
                return fmtDecimal(BigDecimal.valueOf(d));
            }
            return String.valueOf(v);
        }
        if (v instanceof Timestamp) {
            return formatLocalDateTime(((Timestamp) v).toLocalDateTime(), ignoreTsTrailing);
        }
        if (v instanceof LocalDateTime) {
            return formatLocalDateTime((LocalDateTime) v, ignoreTsTrailing);
        }
        if (v instanceof Date) {
            return ((Date) v).toLocalDate().toString();
        }
        if (v instanceof LocalDate) {
            return ((LocalDate) v).toString();
        }
        if (v instanceof Time) {
            return ((Time) v).toLocalTime().format(TIME_SEC_FMT);
        }
        if (v instanceof LocalTime) {
            return ((LocalTime) v).format(TIME_SEC_FMT);
        }
        if (v instanceof java.util.Date) {
            return formatLocalDateTime(new Timestamp(((java.util.Date) v).getTime()).toLocalDateTime(), ignoreTsTrailing);
        }
        String s = String.valueOf(v).trim();
        if (s.isEmpty()) {
            return null;
        }
        return normalizeTimestampString(s, ignoreTsTrailing);
    }

    public static String formatDisplayValue(Object v, CompareOptions opts) {
        String norm = normalizeForCompare(v, opts);
        if (norm == null) {
            return null;
        }
        return norm.length() > 500 ? norm.substring(0, 500) + "...(truncated)" : norm;
    }

    private static String formatLocalDateTime(LocalDateTime ldt, boolean ignoreTrailingZeros) {
        String base = ldt.format(DT_SEC_FMT);
        int nanos = ldt.getNano();
        if (ignoreTrailingZeros) {
            if (nanos == 0) {
                return base;
            }
            String frac = String.format("%09d", Integer.valueOf(nanos));
            int end = frac.length();
            while (end > 0 && frac.charAt(end - 1) == '0') {
                end--;
            }
            return end == 0 ? base : (base + "." + frac.substring(0, end));
        }
        int millis = nanos / 1_000_000;
        if (nanos % 1_000_000 == 0) {
            return base + "." + String.format("%03d", Integer.valueOf(millis));
        }
        return base + "." + String.format("%09d", Integer.valueOf(nanos));
    }

    private static String normalizeTimestampString(String s, boolean ignoreTrailingZeros) {
        if (s.length() < 19 || s.length() > 32) {
            return s;
        }
        Matcher m = TS_STR_PATTERN.matcher(s);
        if (!m.matches()) {
            return s;
        }
        String base = m.group(1) + " " + m.group(2);
        String frac = m.group(3);
        if (ignoreTrailingZeros) {
            if (frac == null || frac.isEmpty()) {
                return base;
            }
            int end = frac.length();
            while (end > 0 && frac.charAt(end - 1) == '0') {
                end--;
            }
            return end == 0 ? base : (base + "." + frac.substring(0, end));
        }
        if (frac == null || frac.isEmpty()) {
            return base + ".000";
        }
        if (frac.length() < 3) {
            StringBuilder pad = new StringBuilder(frac);
            while (pad.length() < 3) {
                pad.append('0');
            }
            return base + "." + pad.toString();
        }
        return base + "." + frac;
    }

    /**
     * 计算规范化行内容的 128-bit SHA-256 十六进制指纹（32位小写十六进制字符），用于 MULTISET_HASH 频次对账。
     */
    public static String computeRowHash128(Object[] values,
                                           String[] colNamesLower,
                                           boolean[] skipFlags,
                                           CompareOptions opts) {
        CompareOptions eff = opts != null ? opts : new CompareOptions();
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            int len = colNamesLower.length;
            for (int i = 0; i < len; i++) {
                if (skipFlags != null && i < skipFlags.length && skipFlags[i]) {
                    continue;
                }
                md.update(colNamesLower[i].getBytes(StandardCharsets.UTF_8));
                md.update((byte) '=');
                Object v = (values != null && i < values.length) ? values[i] : null;
                String norm = normalizeForHash(v, eff);
                if (norm != null) {
                    md.update(norm.getBytes(StandardCharsets.UTF_8));
                } else {
                    md.update((byte) 0);
                }
                md.update((byte) 0x1F);
            }
            byte[] digest = md.digest();
            char[] hex = new char[32];
            for (int i = 0; i < 16; i++) {
                int b = digest[i] & 0xFF;
                hex[i * 2] = HEX_CHARS[b >>> 4];
                hex[i * 2 + 1] = HEX_CHARS[b & 0x0F];
            }
            return new String(hex);
        } catch (Exception ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private static String normalizeForHash(Object v, CompareOptions opts) {
        if (isNullOrEmpty(v)) {
            return null;
        }
        BigDecimal bd = toBigDecimalIfNumeric(v);
        if (bd != null) {
            return fmtDecimal(bd);
        }
        String norm = normalizeForCompare(v, opts);
        if (norm == null) {
            return null;
        }
        if (isComparableNumericString(norm)) {
            try {
                return fmtDecimal(new BigDecimal(norm));
            } catch (Exception ignored) {
            }
        }
        return norm;
    }

    /**
     * 单主键值比较（支持数值型与字符串型）。
     */
    public static int compareSinglePk(String a, String b, boolean numeric) {
        if (a == null && b == null) return 0;
        if (a == null) return -1;
        if (b == null) return 1;
        if (numeric) {
            BigDecimal da = tryBigDecimal(a);
            BigDecimal db = tryBigDecimal(b);
            if (da != null && db != null) {
                return da.compareTo(db);
            }
        }
        return a.compareTo(b);
    }

    /**
     * 联合主键值元组比较（按列顺序逐列比较，对齐 SQL ORDER BY pk1, pk2, ...）。
     */
    public static int compareCompositePk(String[] a, String[] b, boolean[] numericFlags) {
        if (a == null && b == null) return 0;
        if (a == null) return -1;
        if (b == null) return 1;
        int n = Math.min(a.length, b.length);
        for (int i = 0; i < n; i++) {
            boolean isNum = numericFlags != null && i < numericFlags.length && numericFlags[i];
            int cmp = compareSinglePk(a[i], b[i], isNum);
            if (cmp != 0) {
                return cmp;
            }
        }
        return Integer.compare(a.length, b.length);
    }

    public static String formatCompositePk(String[] parts) {
        if (parts == null || parts.length == 0) {
            return "";
        }
        if (parts.length == 1) {
            return parts[0] != null ? parts[0] : "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) sb.append('|');
            sb.append(parts[i] != null ? parts[i] : "");
        }
        return sb.toString();
    }

    public static String formatPkValue(Object v, boolean numeric) {
        if (v == null) {
            return null;
        }
        if (numeric) {
            if (v instanceof BigInteger) return ((BigInteger) v).toString();
            if (v instanceof BigDecimal) {
                BigDecimal bd = ((BigDecimal) v).stripTrailingZeros();
                return bd.scale() <= 0 ? bd.toBigInteger().toString() : bd.toPlainString();
            }
            if (v instanceof Byte || v instanceof Short || v instanceof Integer || v instanceof Long) {
                return String.valueOf(((Number) v).longValue());
            }
            BigDecimal bd = tryBigDecimal(String.valueOf(v));
            if (bd != null) {
                BigDecimal stripped = bd.stripTrailingZeros();
                return stripped.scale() <= 0 ? stripped.toBigInteger().toString() : stripped.toPlainString();
            }
        }
        return String.valueOf(v);
    }

    public static String fmtDecimal(BigDecimal d) {
        if (d == null) {
            return "0";
        }
        if (d.compareTo(BigDecimal.ZERO) == 0) {
            return "0";
        }
        BigDecimal stripped = d.stripTrailingZeros();
        return stripped.scale() < 0 ? stripped.setScale(0).toPlainString() : stripped.toPlainString();
    }

    private static BigDecimal tryBigDecimal(String s) {
        if (s == null) return null;
        String t = s.trim();
        if (t.isEmpty()) return null;
        try {
            return new BigDecimal(t);
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String bytesToHex(byte[] bytes) {
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int b = bytes[i] & 0xFF;
            out[i * 2] = HEX_CHARS[b >>> 4];
            out[i * 2 + 1] = HEX_CHARS[b & 0x0F];
        }
        return new String(out);
    }
}
