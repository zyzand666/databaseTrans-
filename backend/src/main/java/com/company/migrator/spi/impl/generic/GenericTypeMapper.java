package com.company.migrator.spi.impl.generic;

import com.company.migrator.spi.TypeMapper;
import com.company.migrator.spi.model.CanonicalType;
import com.company.migrator.spi.model.ColumnMeta;
import com.company.migrator.spi.model.ConvertOptions;
import java.io.Reader;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.sql.Blob;
import java.sql.Clob;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Time;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.temporal.ChronoField;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class GenericTypeMapper implements TypeMapper {

    /**
     * Typed conversion/validation error (extends IllegalArgumentException for backwards compatibility).
     */
    public static class DataConvertException extends IllegalArgumentException {
        public DataConvertException(String message) {
            super(message);
        }

        public DataConvertException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private static final DateTimeFormatter ISO_DT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter ISO_D = DateTimeFormatter.ofPattern("yyyy-MM-dd");
    private static final DateTimeFormatter COMPACT_D = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final DateTimeFormatter COMPACT_DT14 = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");
    private static final DateTimeFormatter COMPACT_DT17 = new DateTimeFormatterBuilder()
            .appendPattern("yyyyMMddHHmmss")
            .appendValue(ChronoField.MILLI_OF_SECOND, 3)
            .toFormatter();
    private static final DateTimeFormatter COMPACT_T6 = DateTimeFormatter.ofPattern("HHmmss");
    private static final DateTimeFormatter FLEX_DATE = DateTimeFormatter.ofPattern("yyyy-M-d");
    private static final DateTimeFormatter FLEX_DATETIME = new DateTimeFormatterBuilder()
            .appendPattern("yyyy-M-d H:m:s")
            .optionalStart()
            .appendFraction(ChronoField.NANO_OF_SECOND, 1, 9, true)
            .optionalEnd()
            .toFormatter();
    private static final DateTimeFormatter FLEX_DATETIME_HM = DateTimeFormatter.ofPattern("yyyy-M-d H:m");
    private static final DateTimeFormatter FLEX_TIME = new DateTimeFormatterBuilder()
            .appendPattern("H:m:s")
            .optionalStart()
            .appendFraction(ChronoField.NANO_OF_SECOND, 1, 9, true)
            .optionalEnd()
            .toFormatter();
    private static final DateTimeFormatter FLEX_TIME_HM = DateTimeFormatter.ofPattern("H:m");
    private static final Pattern THOUSANDS_NUMBER = Pattern.compile("^[+-]?\\d{1,3}(,\\d{3})+(\\.\\d+)?$");
    private static final Pattern TZ_TIME_SUFFIX = Pattern.compile("(?:[Zz]|[+-]\\d{2}(?::?\\d{2})?(?:\\[[^\\]]+\\])?)$");
    private static final Pattern COMPACT_OFFSET_SUFFIX = Pattern.compile("([+-]\\d{2})(\\d{2})(\\[[^\\]]+\\])?$");
    private static final Pattern HOUR_ONLY_OFFSET_SUFFIX = Pattern.compile("([+-]\\d{2})(\\[[^\\]]+\\])?$");
    private static final Pattern SPACE_BEFORE_OFFSET = Pattern.compile("\\s+([+-]\\d{2}(?::?\\d{2})?(?:\\[[^\\]]+\\])?|[Zz])$");
    private static final DateTimeFormatter FLEX_OFFSET_DATETIME = new DateTimeFormatterBuilder()
            .appendPattern("yyyy-M-d")
            .appendLiteral('T')
            .appendPattern("H:m")
            .optionalStart().appendPattern(":s").optionalEnd()
            .optionalStart().appendFraction(ChronoField.NANO_OF_SECOND, 1, 9, true).optionalEnd()
            .appendOffsetId()
            .toFormatter();

    @Override
    public CanonicalType toCanonical(ColumnMeta col) {
        if (col == null) {
            return CanonicalType.STRING;
        }
        int t = col.getJdbcType();
        String nativeUpper = col.getNativeType() != null ? col.getNativeType().trim().toUpperCase() : "";
        // Array types (_int4, _text, _bytea, text[], etc.) must not fall into scalar LOB/BYTES branches
        if (t == Types.ARRAY || nativeUpper.startsWith("_") || nativeUpper.endsWith("[]")) {
            return CanonicalType.STRING;
        }
        // TIMESTAMP WITH TIME ZONE / TIMESTAMPTZ (must NOT swallow TIME WITH TIME ZONE / TIMETZ)
        if (t == Types.TIMESTAMP_WITH_TIMEZONE
                || nativeUpper.startsWith("TIMESTAMPTZ")
                || (nativeUpper.startsWith("TIMESTAMP") && nativeUpper.contains("TIME ZONE"))) {
            return CanonicalType.TIMESTAMPTZ;
        }
        if (nativeUpper.contains("CLOB") || nativeUpper.equals("TEXT") || nativeUpper.contains("LONGTEXT")) {
            return CanonicalType.TEXT;
        }
        if (nativeUpper.contains("BLOB") || nativeUpper.contains("BYTEA") || nativeUpper.contains("LONG RAW")) {
            return CanonicalType.BLOB;
        }
        if ("RAW".equals(nativeUpper) || nativeUpper.startsWith("RAW(")) {
            return CanonicalType.BYTES;
        }
        switch (t) {
            case Types.BOOLEAN:
                return CanonicalType.BOOLEAN;
            case Types.BIT:
                if (nativeUpper.startsWith("VARBIT") || nativeUpper.contains("BIT VARYING")
                        || col.getLength() > 1 || col.getPrecision() > 1) {
                    return CanonicalType.STRING;
                }
                return CanonicalType.BOOLEAN;
            case Types.TINYINT:
                return CanonicalType.TINYINT;
            case Types.SMALLINT:
                return CanonicalType.SMALLINT;
            case Types.INTEGER:
                return CanonicalType.INT;
            case Types.BIGINT:
                return CanonicalType.BIGINT;
            case Types.NUMERIC:
            case Types.DECIMAL:
                if (col.getScale() == 0 && col.getPrecision() > 0 && col.getPrecision() <= 9) {
                    return CanonicalType.INT;
                }
                if (col.getScale() == 0 && col.getPrecision() > 9 && col.getPrecision() <= 18) {
                    return CanonicalType.BIGINT;
                }
                return CanonicalType.DECIMAL;
            case Types.FLOAT:
            case Types.REAL:
                return CanonicalType.FLOAT;
            case Types.DOUBLE:
                return CanonicalType.DOUBLE;
            case Types.DATE:
                return CanonicalType.DATE;
            case Types.TIME:
                return CanonicalType.TIME;
            case Types.TIMESTAMP:
                return CanonicalType.TIMESTAMP;
            case Types.TIMESTAMP_WITH_TIMEZONE:
                return CanonicalType.TIMESTAMPTZ;
            case Types.BINARY:
            case Types.VARBINARY:
            case Types.LONGVARBINARY:
                return CanonicalType.BYTES;
            case Types.BLOB:
                return CanonicalType.BLOB;
            case Types.CLOB:
            case Types.NCLOB:
            case Types.LONGVARCHAR:
            case Types.LONGNVARCHAR:
                return CanonicalType.TEXT;
            default:
                return CanonicalType.STRING;
        }
    }

    @Override
    public Object readValue(ResultSet rs, int colIndex, ColumnMeta meta) throws SQLException {
        Object raw = rs.getObject(colIndex);
        if (raw == null) {
            return null;
        }
        if (raw instanceof Clob) {
            return readClob((Clob) raw);
        }
        if (raw instanceof Blob) {
            Blob b = (Blob) raw;
            try {
                long len = b.length();
                return len == 0 ? new byte[0] : b.getBytes(1L, (int) Math.min(len, Integer.MAX_VALUE));
            } finally {
                try {
                    b.free();
                } catch (Throwable ignored) {
                }
            }
        }
        if (raw instanceof Timestamp || raw instanceof Date || raw instanceof Time) {
            return raw;
        }
        return raw;
    }

    protected String readClob(Clob clob) throws SQLException {
        if (clob == null) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        try (Reader reader = clob.getCharacterStream()) {
            char[] buf = new char[4096];
            int n;
            while ((n = reader.read(buf)) != -1) {
                sb.append(buf, 0, n);
            }
        } catch (Exception e) {
            throw new SQLException("Failed to read CLOB", e);
        } finally {
            try {
                clob.free();
            } catch (Throwable ignored) {
            }
        }
        return sb.toString();
    }

    @Override
    public Object convertForTarget(Object value, ColumnMeta targetCol, ConvertOptions options) {
        if (value == null) {
            return null;
        }
        ConvertOptions opt = options != null ? options : new ConvertOptions();
        CanonicalType targetType = targetCol.getCanonicalType() != null
                ? targetCol.getCanonicalType() : toCanonical(targetCol);

        if (value instanceof String) {
            String s = (String) value;
            if (opt.isStripNul() && s.indexOf('\0') >= 0) {
                s = s.replace("\0", "");
            }
            value = s;
        }

        switch (targetType) {
            case BOOLEAN: {
                if (value instanceof Boolean) return value;
                if (value instanceof Number) return ((Number) value).intValue() != 0;
                String bs = String.valueOf(value).trim().toLowerCase();
                if (bs.isEmpty()) return null;
                if ("1".equals(bs) || "true".equals(bs) || "t".equals(bs)
                        || "y".equals(bs) || "yes".equals(bs) || "on".equals(bs) || "是".equals(bs)) {
                    return Boolean.TRUE;
                }
                if ("0".equals(bs) || "false".equals(bs) || "f".equals(bs)
                        || "n".equals(bs) || "no".equals(bs) || "off".equals(bs) || "否".equals(bs)) {
                    return Boolean.FALSE;
                }
                throw new DataConvertException("Cannot convert value to BOOLEAN for column "
                        + targetCol.getName() + ", value=" + valuePreview(value));
            }
            case TINYINT: {
                Long lv = convertIntegral(value, targetCol, Byte.MIN_VALUE, Byte.MAX_VALUE, "TINYINT");
                return lv != null ? Integer.valueOf(lv.intValue()) : null;
            }
            case SMALLINT: {
                Long lv = convertIntegral(value, targetCol, Short.MIN_VALUE, Short.MAX_VALUE, "SMALLINT");
                return lv != null ? Integer.valueOf(lv.intValue()) : null;
            }
            case INT: {
                if (value instanceof Integer) return value;
                Long lv = convertIntegral(value, targetCol, Integer.MIN_VALUE, Integer.MAX_VALUE, "INT");
                return lv != null ? Integer.valueOf(lv.intValue()) : null;
            }
            case BIGINT:
                if (value instanceof Long) return value;
                return convertIntegral(value, targetCol, Long.MIN_VALUE, Long.MAX_VALUE, "BIGINT");
            case DECIMAL: {
                BigDecimal bd;
                if (value instanceof BigDecimal) {
                    bd = (BigDecimal) value;
                } else if (value instanceof Number) {
                    if (value instanceof Double) {
                        double d = ((Double) value).doubleValue();
                        if (Double.isNaN(d) || Double.isInfinite(d)) {
                            throw new DataConvertException("Invalid non-finite DECIMAL for column "
                                    + targetCol.getName() + ", value=" + valuePreview(value));
                        }
                        bd = BigDecimal.valueOf(d);
                    } else if (value instanceof Float) {
                        float f = ((Float) value).floatValue();
                        if (Float.isNaN(f) || Float.isInfinite(f)) {
                            throw new DataConvertException("Invalid non-finite DECIMAL for column "
                                    + targetCol.getName() + ", value=" + valuePreview(value));
                        }
                        bd = BigDecimal.valueOf((double) f);
                    } else {
                        bd = new BigDecimal(value.toString());
                    }
                } else {
                    bd = parseBigDecimalOrThrow(String.valueOf(value), targetCol, "DECIMAL");
                }
                return validateDecimalBounds(bd, targetCol, opt);
            }
            case FLOAT: {
                if (value instanceof Float) return value;
                if (value instanceof Number) return Float.valueOf(((Number) value).floatValue());
                BigDecimal bd = parseBigDecimalOrThrow(String.valueOf(value), targetCol, "FLOAT");
                return bd != null ? Float.valueOf(bd.floatValue()) : null;
            }
            case DOUBLE: {
                if (value instanceof Double) return value;
                if (value instanceof Number) return Double.valueOf(((Number) value).doubleValue());
                BigDecimal bd = parseBigDecimalOrThrow(String.valueOf(value), targetCol, "DOUBLE");
                return bd != null ? Double.valueOf(bd.doubleValue()) : null;
            }
            case DATE: {
                if (value instanceof Date) return value;
                LocalDate ld = parseLocalDate(value, targetCol.getName());
                return ld != null ? Date.valueOf(ld) : null;
            }
            case TIME: {
                if (value instanceof Time) return value;
                LocalTime lt = parseLocalTime(value, targetCol.getName());
                return lt != null ? Time.valueOf(lt) : null;
            }
            case TIMESTAMP:
            case TIMESTAMPTZ: {
                if (value instanceof Timestamp) return value;
                if (value instanceof Instant) return Timestamp.from((Instant) value);
                if (value instanceof OffsetDateTime) return Timestamp.from(((OffsetDateTime) value).toInstant());
                if (value instanceof ZonedDateTime) return Timestamp.from(((ZonedDateTime) value).toInstant());
                if (value instanceof CharSequence) {
                    String s = value.toString().trim();
                    if (s.isEmpty()) return null;
                    Instant inst = tryParseOffsetInstant(s);
                    if (inst != null) {
                        return Timestamp.from(inst);
                    }
                }
                LocalDateTime ldt = parseLocalDateTime(value, targetCol.getName());
                return ldt != null ? Timestamp.valueOf(ldt) : null;
            }
            case BYTES:
            case BLOB:
                if (value instanceof byte[]) return value;
                return String.valueOf(value).getBytes(StandardCharsets.UTF_8);
            case STRING:
            case TEXT:
            default:
                String str;
                if (value instanceof BigDecimal) {
                    str = ((BigDecimal) value).toPlainString();
                } else if (value instanceof Double) {
                    double d = ((Double) value).doubleValue();
                    str = (Double.isNaN(d) || Double.isInfinite(d))
                            ? String.valueOf(d) : BigDecimal.valueOf(d).toPlainString();
                } else if (value instanceof Float) {
                    float f = ((Float) value).floatValue();
                    str = (Float.isNaN(f) || Float.isInfinite(f))
                            ? String.valueOf(f) : BigDecimal.valueOf((double) f).toPlainString();
                } else if (value instanceof OffsetDateTime) {
                    str = ((OffsetDateTime) value).atZoneSameInstant(ZoneId.systemDefault()).toLocalDateTime().format(ISO_DT);
                } else if (value instanceof ZonedDateTime) {
                    str = ((ZonedDateTime) value).withZoneSameInstant(ZoneId.systemDefault()).toLocalDateTime().format(ISO_DT);
                } else if (value instanceof Instant) {
                    str = LocalDateTime.ofInstant((Instant) value, ZoneId.systemDefault()).format(ISO_DT);
                } else if (value instanceof LocalDateTime) {
                    str = ((LocalDateTime) value).format(ISO_DT);
                } else if (value instanceof Timestamp) {
                    str = ((Timestamp) value).toLocalDateTime().format(ISO_DT);
                } else if (value instanceof LocalDate) {
                    str = ((LocalDate) value).format(ISO_D);
                } else if (value instanceof Date) {
                    str = ((Date) value).toLocalDate().format(ISO_D);
                } else {
                    str = String.valueOf(value);
                }
                if (targetType == CanonicalType.STRING && targetCol.getLength() > 0) {
                    if (usesByteLength(targetCol)) {
                        int maxBytes = targetCol.getLength();
                        int utf8Bytes = utf8ByteLength(str);
                        if (utf8Bytes > maxBytes) {
                            if ("TRUNCATE".equalsIgnoreCase(opt.getOnExceedLen())) {
                                str = truncateUtf8Bytes(str, maxBytes);
                            } else {
                                throw new DataConvertException("Value UTF-8 byte length " + utf8Bytes
                                        + " exceeds column " + targetCol.getName() + "(" + maxBytes + " BYTE), value="
                                        + valuePreview(str));
                            }
                        }
                    } else {
                        int maxChars = targetCol.getCharLength() > 0 ? targetCol.getCharLength() : targetCol.getLength();
                        if (str.length() > maxChars) {
                            if ("TRUNCATE".equalsIgnoreCase(opt.getOnExceedLen())) {
                                str = str.substring(0, maxChars);
                            } else {
                                throw new DataConvertException("Value length " + str.length()
                                        + " exceeds column " + targetCol.getName() + "(" + maxChars + "), value="
                                        + valuePreview(str));
                            }
                        }
                    }
                }
                return str;
        }
    }

    public static BigDecimal parseBigDecimal(String raw) {
        if (raw == null) {
            return null;
        }
        String s = raw.trim();
        if (s.isEmpty()) {
            return null;
        }
        if (s.indexOf(',') >= 0 && THOUSANDS_NUMBER.matcher(s).matches()) {
            s = s.replace(",", "");
        }
        return new BigDecimal(s);
    }

    private static BigDecimal validateDecimalBounds(BigDecimal bd, ColumnMeta targetCol, ConvertOptions opt) {
        if (bd == null || targetCol == null) {
            return bd;
        }
        int precision = targetCol.getPrecision();
        int scale = targetCol.getScale();
        // Skip validation when precision/scale is unspecified or PG unbounded numeric sentinel (131089)
        if (precision <= 0 || precision > 1000 || scale < 0) {
            return bd;
        }
        if (bd.compareTo(BigDecimal.ZERO) == 0) {
            return bd.scale() > scale ? BigDecimal.ZERO.setScale(scale, RoundingMode.UNNECESSARY) : bd;
        }
        BigDecimal normalized = bd.stripTrailingZeros();
        if (normalized.scale() > scale) {
            if (opt != null && "TRUNCATE".equalsIgnoreCase(opt.getOnExceedLen())) {
                bd = bd.setScale(scale, RoundingMode.HALF_UP);
                if (bd.compareTo(BigDecimal.ZERO) == 0) {
                    return bd;
                }
                normalized = bd.stripTrailingZeros();
            } else {
                throw new DataConvertException("DECIMAL scale " + normalized.scale()
                        + " exceeds column " + targetCol.getName() + "(" + precision + "," + scale
                        + "), value=" + valuePreview(bd));
            }
        } else if (bd.scale() > scale) {
            bd = bd.setScale(scale, RoundingMode.UNNECESSARY);
        }
        int intDigits = normalized.precision() - normalized.scale();
        int maxIntDigits = precision - scale;
        if (intDigits > maxIntDigits) {
            throw new DataConvertException("DECIMAL value overflows column " + targetCol.getName()
                    + "(" + precision + "," + scale + "), value=" + valuePreview(bd));
        }
        return bd;
    }

    private static BigDecimal parseBigDecimalOrThrow(String raw, ColumnMeta targetCol, String typeLabel) {
        try {
            return parseBigDecimal(raw);
        } catch (NumberFormatException ex) {
            throw new DataConvertException("Cannot parse " + typeLabel + " for column "
                    + targetCol.getName() + ", value=" + valuePreview(raw), ex);
        }
    }

    private static Long convertIntegral(Object value, ColumnMeta targetCol, long min, long max, String typeLabel) {
        long lv;
        if (value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long) {
            lv = ((Number) value).longValue();
        } else if (value instanceof BigDecimal) {
            try {
                lv = ((BigDecimal) value).stripTrailingZeros().longValueExact();
            } catch (ArithmeticException ex) {
                throw new DataConvertException("Value cannot fit exact " + typeLabel + " for column "
                        + targetCol.getName() + ", value=" + valuePreview(value), ex);
            }
        } else if (value instanceof Number) {
            double d = ((Number) value).doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d)) {
                throw new DataConvertException("Invalid non-finite " + typeLabel + " for column "
                        + targetCol.getName() + ", value=" + valuePreview(value));
            }
            try {
                lv = BigDecimal.valueOf(d).stripTrailingZeros().longValueExact();
            } catch (ArithmeticException ex) {
                throw new DataConvertException("Value cannot fit exact " + typeLabel + " for column "
                        + targetCol.getName() + ", value=" + valuePreview(value), ex);
            }
        } else {
            BigDecimal bd = parseBigDecimalOrThrow(String.valueOf(value), targetCol, typeLabel);
            if (bd == null) {
                return null;
            }
            try {
                lv = bd.stripTrailingZeros().longValueExact();
            } catch (ArithmeticException ex) {
                throw new DataConvertException("Value cannot fit exact " + typeLabel + " for column "
                        + targetCol.getName() + ", value=" + valuePreview(value), ex);
            }
        }
        if (lv < min || lv > max) {
            throw new DataConvertException("Numeric value " + lv + " overflows " + typeLabel
                    + " [" + min + ", " + max + "] for column " + targetCol.getName());
        }
        return Long.valueOf(lv);
    }

    public static LocalDate parseLocalDate(Object value, String colName) {
        if (value == null) return null;
        if (value instanceof LocalDate) return (LocalDate) value;
        if (value instanceof LocalDateTime) return ((LocalDateTime) value).toLocalDate();
        if (value instanceof OffsetDateTime) return ((OffsetDateTime) value).atZoneSameInstant(ZoneId.systemDefault()).toLocalDate();
        if (value instanceof ZonedDateTime) return ((ZonedDateTime) value).withZoneSameInstant(ZoneId.systemDefault()).toLocalDate();
        if (value instanceof Instant) return LocalDateTime.ofInstant((Instant) value, ZoneId.systemDefault()).toLocalDate();
        if (value instanceof Date) return ((Date) value).toLocalDate();
        if (value instanceof Timestamp) return ((Timestamp) value).toLocalDateTime().toLocalDate();
        if (value instanceof java.util.Date) {
            return new Timestamp(((java.util.Date) value).getTime()).toLocalDateTime().toLocalDate();
        }
        String s = String.valueOf(value).trim();
        if (s.isEmpty()) return null;
        LocalDate parsed = tryParseDateString(s);
        if (parsed != null) return parsed;
        LocalDate offsetDate = tryParseOffsetLocalDate(s);
        if (offsetDate != null) return offsetDate;
        LocalDateTime dt = tryParseDateTimeString(s);
        if (dt != null) return dt.toLocalDate();
        throw new DataConvertException("Cannot parse DATE"
                + (colName != null ? " for column " + colName : "") + ", value=" + valuePreview(value));
    }

    public static LocalDateTime parseLocalDateTime(Object value, String colName) {
        if (value == null) return null;
        if (value instanceof LocalDateTime) return (LocalDateTime) value;
        if (value instanceof OffsetDateTime) return ((OffsetDateTime) value).atZoneSameInstant(ZoneId.systemDefault()).toLocalDateTime();
        if (value instanceof ZonedDateTime) return ((ZonedDateTime) value).withZoneSameInstant(ZoneId.systemDefault()).toLocalDateTime();
        if (value instanceof Instant) return LocalDateTime.ofInstant((Instant) value, ZoneId.systemDefault());
        if (value instanceof Timestamp) return ((Timestamp) value).toLocalDateTime();
        if (value instanceof LocalDate) return ((LocalDate) value).atStartOfDay();
        if (value instanceof Date) return ((Date) value).toLocalDate().atStartOfDay();
        if (value instanceof java.util.Date) {
            return new Timestamp(((java.util.Date) value).getTime()).toLocalDateTime();
        }
        String s = String.valueOf(value).trim();
        if (s.isEmpty()) return null;
        LocalDateTime dt = tryParseDateTimeString(s);
        if (dt != null) return dt;
        LocalDate d = tryParseDateString(s);
        if (d != null) return d.atStartOfDay();
        throw new DataConvertException("Cannot parse TIMESTAMP"
                + (colName != null ? " for column " + colName : "") + ", value=" + valuePreview(value));
    }

    public static LocalTime parseLocalTime(Object value, String colName) {
        if (value == null) return null;
        if (value instanceof LocalTime) return (LocalTime) value;
        if (value instanceof Time) return ((Time) value).toLocalTime();
        if (value instanceof LocalDateTime) return ((LocalDateTime) value).toLocalTime();
        if (value instanceof OffsetDateTime) return ((OffsetDateTime) value).atZoneSameInstant(ZoneId.systemDefault()).toLocalTime();
        if (value instanceof ZonedDateTime) return ((ZonedDateTime) value).withZoneSameInstant(ZoneId.systemDefault()).toLocalTime();
        if (value instanceof Instant) return LocalDateTime.ofInstant((Instant) value, ZoneId.systemDefault()).toLocalTime();
        if (value instanceof Timestamp) return ((Timestamp) value).toLocalDateTime().toLocalTime();
        String s = String.valueOf(value).trim();
        if (s.isEmpty()) return null;
        LocalTime t = tryParseTimeString(s);
        if (t != null) return t;
        LocalDateTime dt = tryParseDateTimeString(s);
        if (dt != null) return dt.toLocalTime();
        throw new DataConvertException("Cannot parse TIME"
                + (colName != null ? " for column " + colName : "") + ", value=" + valuePreview(value));
    }

    private static LocalDate tryParseDateString(String raw) {
        if (raw.length() == 8 && isAllDigits(raw)) {
            try {
                return LocalDate.parse(raw, COMPACT_D);
            } catch (Exception ignored) {
            }
        }
        String norm = raw.replace('/', '-').replace('.', '-');
        if (norm.indexOf(' ') < 0 && norm.indexOf('T') < 0 && norm.indexOf('t') < 0) {
            try {
                return LocalDate.parse(norm, FLEX_DATE);
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    private static LocalDate tryParseOffsetLocalDate(String raw) {
        if (raw == null || raw.length() < 11) {
            return null;
        }
        int sepIdx = -1;
        for (int i = 0; i < raw.length(); i++) {
            char ch = raw.charAt(i);
            if (ch == 'T' || ch == 't' || ch == ' ') {
                sepIdx = i;
                break;
            }
        }
        if (sepIdx <= 0 || sepIdx >= raw.length() - 1) {
            return null;
        }
        String timePart = raw.substring(sepIdx + 1).trim();
        if (timePart.indexOf(':') < 0 || !TZ_TIME_SUFFIX.matcher(timePart).find()) {
            return null;
        }
        String datePart = raw.substring(0, sepIdx).replace('/', '-').replace('.', '-');
        try {
            return LocalDate.parse(datePart, FLEX_DATE);
        } catch (Exception ignored) {
            return null;
        }
    }

    private static Instant tryParseOffsetInstant(String raw) {
        if (raw == null || raw.length() < 11) {
            return null;
        }
        int sepIdx = -1;
        for (int i = 0; i < raw.length(); i++) {
            char ch = raw.charAt(i);
            if (ch == 'T' || ch == 't' || ch == ' ') {
                sepIdx = i;
                break;
            }
        }
        if (sepIdx <= 0 || sepIdx >= raw.length() - 1) {
            return null;
        }
        String datePart = raw.substring(0, sepIdx).replace('/', '-').replace('.', '-');
        String timePart = raw.substring(sepIdx + 1).trim();
        if (timePart.indexOf(':') < 0 || !TZ_TIME_SUFFIX.matcher(timePart).find()) {
            return null;
        }
        // Normalize optional space before offset, lowercase z -> Z, +0800 -> +08:00, +08 -> +08:00
        timePart = SPACE_BEFORE_OFFSET.matcher(timePart).replaceFirst("$1");
        if (timePart.endsWith("z")) {
            timePart = timePart.substring(0, timePart.length() - 1) + "Z";
        } else {
            Matcher mCompact = COMPACT_OFFSET_SUFFIX.matcher(timePart);
            if (mCompact.find()) {
                String zone = mCompact.group(3) != null ? mCompact.group(3) : "";
                timePart = timePart.substring(0, mCompact.start()) + mCompact.group(1) + ":" + mCompact.group(2) + zone;
            } else {
                Matcher mHourOnly = HOUR_ONLY_OFFSET_SUFFIX.matcher(timePart);
                if (mHourOnly.find()) {
                    String zone = mHourOnly.group(2) != null ? mHourOnly.group(2) : "";
                    timePart = timePart.substring(0, mHourOnly.start()) + mHourOnly.group(1) + ":00" + zone;
                }
            }
        }
        String iso = datePart + "T" + timePart;
        if (iso.indexOf('[') >= 0) {
            try {
                return ZonedDateTime.parse(iso).toInstant();
            } catch (Exception ignored) {
            }
        }
        try {
            return OffsetDateTime.parse(iso).toInstant();
        } catch (Exception ignored) {
        }
        try {
            return OffsetDateTime.parse(iso, FLEX_OFFSET_DATETIME).toInstant();
        } catch (Exception ignored) {
        }
        return null;
    }

    private static LocalDateTime tryParseDateTimeString(String raw) {
        if (raw.length() == 14 && isAllDigits(raw)) {
            try {
                return LocalDateTime.parse(raw, COMPACT_DT14);
            } catch (Exception ignored) {
            }
        }
        if (raw.length() == 17 && isAllDigits(raw)) {
            try {
                return LocalDateTime.parse(raw, COMPACT_DT17);
            } catch (Exception ignored) {
            }
        }
        // Preserve timezone semantics instead of stripping Z / +08:00 suffixes
        Instant offsetInstant = tryParseOffsetInstant(raw);
        if (offsetInstant != null) {
            return LocalDateTime.ofInstant(offsetInstant, ZoneId.systemDefault());
        }
        String norm = raw.replace('T', ' ').replace('t', ' ').trim();
        int sp = norm.indexOf(' ');
        if (sp > 0) {
            String datePart = norm.substring(0, sp).replace('/', '-').replace('.', '-');
            String timePart = norm.substring(sp + 1).trim();
            String combined = datePart + " " + timePart;
            try {
                return LocalDateTime.parse(combined, FLEX_DATETIME);
            } catch (Exception ignored) {
            }
            try {
                return LocalDateTime.parse(combined, FLEX_DATETIME_HM);
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    private static LocalTime tryParseTimeString(String raw) {
        if (raw.length() == 6 && isAllDigits(raw)) {
            try {
                return LocalTime.parse(raw, COMPACT_T6);
            } catch (Exception ignored) {
            }
        }
        try {
            return LocalTime.parse(raw, FLEX_TIME);
        } catch (Exception ignored) {
        }
        try {
            return LocalTime.parse(raw, FLEX_TIME_HM);
        } catch (Exception ignored) {
        }
        return null;
    }

    private static boolean isAllDigits(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        return !s.isEmpty();
    }

    public static String valuePreview(Object val) {
        if (val == null) return "null";
        String s = String.valueOf(val)
                .replace("\r", "\\r")
                .replace("\n", "\\n")
                .replace("\t", "\\t")
                .replace("\0", "\\0");
        if (s.length() > 40) {
            s = s.substring(0, 40) + "...";
        }
        return "\"" + s + "\"";
    }

    /**
     * Subclasses (e.g. DM8 / Oracle) override to enforce UTF-8 byte-length checks on BYTE-semantic VARCHAR columns.
     */
    protected boolean usesByteLength(ColumnMeta targetCol) {
        return false;
    }

    public static int utf8ByteLength(String s) {
        int bytes = 0;
        int len = s.length();
        for (int i = 0; i < len; i++) {
            char c = s.charAt(i);
            if (c <= 0x7F) {
                bytes += 1;
            } else if (c <= 0x7FF) {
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

    public static String truncateUtf8Bytes(String s, int maxBytes) {
        if (s == null || maxBytes <= 0) {
            return "";
        }
        int bytes = 0;
        int len = s.length();
        for (int i = 0; i < len; i++) {
            char c = s.charAt(i);
            int charBytes;
            int step = 1;
            if (c <= 0x7F) {
                charBytes = 1;
            } else if (c <= 0x7FF) {
                charBytes = 2;
            } else if (Character.isHighSurrogate(c) && i + 1 < len && Character.isLowSurrogate(s.charAt(i + 1))) {
                charBytes = 4;
                step = 2;
            } else {
                charBytes = 3;
            }
            if (bytes + charBytes > maxBytes) {
                return s.substring(0, i);
            }
            bytes += charBytes;
            if (step == 2) {
                i++;
            }
        }
        return s;
    }
}
