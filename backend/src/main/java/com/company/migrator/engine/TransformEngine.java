package com.company.migrator.engine;

import com.company.migrator.common.SnowflakeIdGenerator;
import com.company.migrator.dto.dsl.MappingJobDsl;
import com.company.migrator.spi.TypeMapper;
import com.company.migrator.spi.impl.generic.GenericTypeMapper;
import com.company.migrator.spi.model.CanonicalType;
import com.company.migrator.spi.model.ColumnMeta;
import com.company.migrator.spi.model.ConvertOptions;
import com.company.migrator.spi.model.RowData;
import com.company.migrator.spi.model.RowSchema;
import com.company.migrator.spi.model.TargetRow;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.googlecode.aviator.AviatorEvaluator;
import com.googlecode.aviator.AviatorEvaluatorInstance;
import com.googlecode.aviator.Expression;
import com.googlecode.aviator.Feature;
import com.googlecode.aviator.Options;
import com.googlecode.aviator.runtime.function.AbstractFunction;
import com.googlecode.aviator.runtime.function.AbstractVariadicFunction;
import com.googlecode.aviator.runtime.function.FunctionUtils;
import com.googlecode.aviator.runtime.type.AviatorBoolean;
import com.googlecode.aviator.runtime.type.AviatorDecimal;
import com.googlecode.aviator.runtime.type.AviatorLong;
import com.googlecode.aviator.runtime.type.AviatorNil;
import com.googlecode.aviator.runtime.type.AviatorObject;
import com.googlecode.aviator.runtime.type.AviatorRuntimeJavaType;
import com.googlecode.aviator.runtime.type.AviatorString;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Date;
import java.sql.Time;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * High-performance M:N row transformation engine powered by compiled AviatorScript expressions + built-in transforms.
 */
public class TransformEngine {

    private static final DateTimeFormatter DEFAULT_DT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final ObjectMapper JSON_MAPPER = new ObjectMapper();
    private static final char[] HEX_CHARS = "0123456789abcdef".toCharArray();
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);
    private static final Pattern PARAM_FUNC = Pattern.compile("^([A-Z0-9_]+)\\((.*)\\)$");
    private static final Pattern SQL_IS_NULL_PATTERN = Pattern.compile("(?i)\\bIS\\s+(NOT\\s+)?NULL\\b");
    private static final Pattern SQL_LOGIC_OP_PATTERN = Pattern.compile("(?i)\\b(AND|OR)\\b");
    private static final Pattern NOT_BOOLEAN_ERROR_PATTERN = Pattern.compile("(<[^>]+>)\\s+is not a boolean value", Pattern.CASE_INSENSITIVE);
    private static final Pattern COULD_NOT_OP_ERROR_PATTERN = Pattern.compile("Could not\\s+(?:compare|add|sub|mul|div|mod|neg|not|bit\\w*)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern FUNC_NOT_FOUND_ERROR_PATTERN = Pattern.compile("(?:Function not found|No such function)[:\\s]+([^\\s,;]+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern MULTI_WHITESPACE_PATTERN = Pattern.compile("\\s+");
    private static final Pattern FAST_CTX_VAR = Pattern.compile("^\\$ctx\\.([A-Za-z_\\u4e00-\\u9fa5][A-Za-z0-9_\\u4e00-\\u9fa5]*)$");
    private static final Pattern FAST_TGT_VAR = Pattern.compile("^\\$tgt\\.([A-Za-z_\\u4e00-\\u9fa5][A-Za-z0-9_\\u4e00-\\u9fa5]*)$");
    private static final Pattern FAST_CTX_PROP_DIRECT = Pattern.compile(
            "^\\$ctx\\.([A-Za-z_\\u4e00-\\u9fa5][A-Za-z0-9_\\u4e00-\\u9fa5]*)(?:\\.([A-Za-z_\\u4e00-\\u9fa5][A-Za-z0-9_\\u4e00-\\u9fa5]*))?$");
    private static final Pattern FAST_COL_REF = Pattern.compile(
            "^[A-Za-z_\\u4e00-\\u9fa5][A-Za-z0-9_\\u4e00-\\u9fa5]*(?:\\.[A-Za-z_\\u4e00-\\u9fa5][A-Za-z0-9_\\u4e00-\\u9fa5]*)?$");
    private static final Pattern INT_LITERAL_PATTERN = Pattern.compile("^[+-]?\\d+$");
    private static final Pattern DECIMAL_LITERAL_PATTERN = Pattern.compile("^[+-]?\\d+\\.\\d+$");
    private static final Pattern BIGDECIMAL_LITERAL_PATTERN = Pattern.compile("^[+-]?\\d+(?:\\.\\d+)?[Mm]$");
    private static final Pattern PAD_WIDTH_LITERAL_PATTERN = Pattern.compile("^\\d{1,2}$");

    private static final ThreadLocal<long[]> UUID7_STATE = new ThreadLocal<long[]>() {
        @Override
        protected long[] initialValue() {
            return new long[]{0L, 0L};
        }
    };

    private static final int MAX_EXPR_CACHE_SIZE = 4096;
    private static final int MAX_DATE_FMT_CACHE_SIZE = 4096;
    private static final int MAX_VALIDATION_CACHE_SIZE = 4096;
    private static final Pattern PG_DEFAULT_CAST_PATTERN = Pattern.compile("::[A-Za-z0-9_\\s\"()\\[\\]]+$");
    private static final Pattern NUMERIC_DEFAULT_PATTERN = Pattern.compile("^[+-]?\\d+(?:\\.\\d+)?$");

    private final AviatorEvaluatorInstance aviator;
    private final ConcurrentHashMap<String, Expression> exprCache = new ConcurrentHashMap<String, Expression>();
    private final ConcurrentHashMap<String, DateTimeFormatter> dateFmtCache = new ConcurrentHashMap<String, DateTimeFormatter>();
    private final ConcurrentHashMap<String, CachedExprValidation> validationCache = new ConcurrentHashMap<String, CachedExprValidation>();
    private final SnowflakeIdGenerator snowflake;

    private static final class CachedExprValidation {
        final String errorMessage;
        final List<String> variables;

        CachedExprValidation(String errorMessage, List<String> variables) {
            this.errorMessage = errorMessage;
            this.variables = variables;
        }
    }

    private static final int MAX_AVIATOR_LOOP_COUNT = 10_000;
    private static final Set<Class<?>> AVIATOR_ALLOWED_CLASSES = Collections.unmodifiableSet(
            new HashSet<Class<?>>(Arrays.<Class<?>>asList(
                    String.class,
                    BigDecimal.class,
                    BigInteger.class,
                    Integer.class,
                    Long.class,
                    Double.class,
                    Float.class,
                    Short.class,
                    Byte.class,
                    Boolean.class,
                    Number.class,
                    Math.class,
                    List.class,
                    Map.class,
                    java.util.Date.class,
                    Date.class,
                    Timestamp.class,
                    Time.class,
                    LocalDate.class,
                    LocalDateTime.class,
                    LocalTime.class
            )));

    public TransformEngine(SnowflakeIdGenerator snowflake) {
        this.snowflake = snowflake;
        this.aviator = AviatorEvaluator.newInstance();
        configureAviatorSandbox(this.aviator);
        registerBuiltInFunctions();
    }

    /**
     * Hardens AviatorScript against RCE / reflection / module loading / infinite-loop DoS while preserving
     * safe data transformation capabilities (arithmetic, logic, regex, if/let/fn/lambda, loops <= 10k, built-ins).
     */
    private static void configureAviatorSandbox(AviatorEvaluatorInstance engine) {
        engine.setOption(Options.FEATURE_SET, Feature.asSet(
                Feature.Assignment,
                Feature.Return,
                Feature.If,
                Feature.ForLoop,
                Feature.WhileLoop,
                Feature.Let,
                Feature.LexicalScope,
                Feature.Lambda,
                Feature.Fn,
                Feature.ExceptionHandle,
                Feature.StringInterpolation
        ));
        engine.setOption(Options.ALLOWED_CLASS_SET, AVIATOR_ALLOWED_CLASSES);
        engine.setOption(Options.MAX_LOOP_COUNT, MAX_AVIATOR_LOOP_COUNT);
    }

    private void registerBuiltInFunctions() {
        aviator.addFunction(new AbstractFunction() {
            @Override public String getName() { return "snowflake"; }
            @Override public AviatorObject call(Map<String, Object> env) {
                return AviatorLong.valueOf(snowflake.nextId());
            }
        });
        aviator.addFunction(new AbstractFunction() {
            @Override public String getName() { return "uuid"; }
            @Override public AviatorObject call(Map<String, Object> env) {
                return new AviatorString(fastUuid4());
            }
        });
        aviator.addFunction(new AbstractFunction() {
            @Override public String getName() { return "uuid32"; }
            @Override public AviatorObject call(Map<String, Object> env) {
                return new AviatorString(fastUuid4Compact());
            }
        });
        aviator.addFunction(new AbstractFunction() {
            @Override public String getName() { return "uuid7"; }
            @Override public AviatorObject call(Map<String, Object> env) {
                return new AviatorString(fastUuid7());
            }
        });
        aviator.addFunction(new AbstractFunction() {
            @Override public String getName() { return "uuid7_32"; }
            @Override public AviatorObject call(Map<String, Object> env) {
                return new AviatorString(fastUuid7Compact());
            }
        });
        aviator.addFunction(new AbstractFunction() {
            @Override public String getName() { return "now"; }
            @Override public AviatorObject call(Map<String, Object> env) {
                return AviatorRuntimeJavaType.valueOf(LocalDateTime.now());
            }
        });
        aviator.addFunction(new AbstractFunction() {
            @Override public String getName() { return "seqNext"; }
            @Override public AviatorObject call(Map<String, Object> env, AviatorObject arg1) {
                String table = FunctionUtils.getStringValue(arg1, env);
                SequenceBlockAllocator.ThreadLocalSequence seq =
                        (SequenceBlockAllocator.ThreadLocalSequence) env.get("__seq");
                if (seq == null) {
                    throw new IllegalStateException("Sequence allocator not initialized in runtime context");
                }
                return AviatorLong.valueOf(seq.nextId(table));
            }
        });
        aviator.addFunction(new AbstractFunction() {
            @Override public String getName() { return "tableSeq"; }
            @Override public AviatorObject call(Map<String, Object> env, AviatorObject arg1) {
                String code = FunctionUtils.getStringValue(arg1, env);
                TableSequenceAllocation alloc = allocateTableSeq(env, code);
                if (alloc.hasFormatting()) {
                    return new AviatorString(formatTableSeqValue(alloc.getPrefix(), alloc.getValue(), alloc.getPadWidth()));
                }
                return AviatorLong.valueOf(alloc.getValue());
            }
            @Override public AviatorObject call(Map<String, Object> env, AviatorObject arg1, AviatorObject arg2) {
                Object wObj = arg2.getValue(env);
                if (wObj == null) {
                    return call(env, arg1);
                }
                String code = FunctionUtils.getStringValue(arg1, env);
                int width = parseTableSeqPadWidth(wObj);
                TableSequenceAllocation alloc = allocateTableSeq(env, code);
                return new AviatorString(formatTableSeqValue(alloc.getPrefix(), alloc.getValue(), width));
            }
            private TableSequenceAllocation allocateTableSeq(Map<String, Object> env, String code) {
                TableSequenceProvider provider = (TableSequenceProvider) env.get("__tableSeq");
                if (provider == null) {
                    throw new IllegalStateException("业务序列表发号器未初始化，请先在项目工作台配置「业务序列表」");
                }
                return provider.nextAllocation(code);
            }
        });
        aviator.addFunction(new AbstractFunction() {
            @Override public String getName() { return "dict"; }
            @Override public AviatorObject call(Map<String, Object> env, AviatorObject arg1, AviatorObject arg2) {
                return lookupDict(env, FunctionUtils.getStringValue(arg1, env), arg2.getValue(env), null);
            }
            @Override public AviatorObject call(Map<String, Object> env, AviatorObject arg1, AviatorObject arg2, AviatorObject arg3) {
                return lookupDict(env, FunctionUtils.getStringValue(arg1, env), arg2.getValue(env), arg3.getValue(env));
            }
            @SuppressWarnings("unchecked")
            private AviatorObject lookupDict(Map<String, Object> env, String code, Object srcVal, Object defVal) {
                Map<String, Map<String, String>> dicts = (Map<String, Map<String, String>>) env.get("__dicts");
                if (dicts != null && srcVal != null) {
                    Map<String, String> items = dicts.get(code);
                    if (items != null) {
                        String key = String.valueOf(srcVal);
                        String mapped = items.get(key);
                        if (mapped == null) {
                            String trimmed = key.trim();
                            if (!trimmed.equals(key)) {
                                mapped = items.get(trimmed);
                            }
                        }
                        if (mapped != null) {
                            return new AviatorString(mapped);
                        }
                    }
                }
                return defVal != null ? AviatorRuntimeJavaType.valueOf(defVal) : AviatorNil.NIL;
            }
        });
        aviator.addFunction(new AbstractFunction() {
            @Override public String getName() { return "idLookup"; }
            @Override public AviatorObject call(Map<String, Object> env, AviatorObject arg1, AviatorObject arg2) {
                String domain = FunctionUtils.getStringValue(arg1, env);
                Object oldKey = arg2.getValue(env);
                if (oldKey == null) {
                    return AviatorNil.NIL;
                }
                IdMapStore store = (IdMapStore) env.get("__idMapStore");
                if (store == null) {
                    return AviatorNil.NIL;
                }
                Object newVal = store.getValue(domain, String.valueOf(oldKey));
                return wrapAviatorValue(newVal);
            }
        });
        aviator.addFunction(new AbstractVariadicFunction() {
            @Override public String getName() { return "concat"; }
            @Override public AviatorObject variadicCall(Map<String, Object> env, AviatorObject... args) {
                StringBuilder sb = new StringBuilder();
                for (AviatorObject a : args) {
                    Object v = a.getValue(env);
                    if (v != null) sb.append(v);
                }
                return new AviatorString(sb.toString());
            }
        });
        aviator.addFunction(new AbstractVariadicFunction() {
            @Override public String getName() { return "coalesce"; }
            @Override public AviatorObject variadicCall(Map<String, Object> env, AviatorObject... args) {
                for (AviatorObject a : args) {
                    Object v = a.getValue(env);
                    if (v != null && !"".equals(v)) {
                        return AviatorRuntimeJavaType.valueOf(v);
                    }
                }
                return AviatorNil.NIL;
            }
        });
        aviator.addFunction(new AbstractFunction() {
            @Override public String getName() { return "regexReplace"; }
            @Override public AviatorObject call(Map<String, Object> env, AviatorObject a1, AviatorObject a2, AviatorObject a3) {
                Object v = a1.getValue(env);
                if (v == null) return AviatorNil.NIL;
                return new AviatorString(String.valueOf(v).replaceAll(
                        FunctionUtils.getStringValue(a2, env), FunctionUtils.getStringValue(a3, env)));
            }
        });
        aviator.addFunction(new AbstractFunction() {
            @Override public String getName() { return "dbLookup"; }
            @Override public AviatorObject call(Map<String, Object> env,
                                                AviatorObject a1, AviatorObject a2, AviatorObject a3, AviatorObject a4) {
                return execDbLookup(env, a1, a2, a3, a4, null);
            }
            @Override public AviatorObject call(Map<String, Object> env,
                                                AviatorObject a1, AviatorObject a2, AviatorObject a3,
                                                AviatorObject a4, AviatorObject a5) {
                return execDbLookup(env, a1, a2, a3, a4, a5.getValue(env));
            }
            private AviatorObject execDbLookup(Map<String, Object> env,
                                               AviatorObject a1, AviatorObject a2, AviatorObject a3,
                                               AviatorObject a4, Object defVal) {
                Object keyVal = a3.getValue(env);
                TargetLookupProvider provider = (TargetLookupProvider) env.get("__targetLookup");
                if (provider != null && keyVal != null) {
                    Object res = provider.lookup(
                            FunctionUtils.getStringValue(a1, env),
                            FunctionUtils.getStringValue(a2, env),
                            keyVal,
                            FunctionUtils.getStringValue(a4, env));
                    if (res != null) {
                        return AviatorRuntimeJavaType.valueOf(res);
                    }
                }
                return defVal != null ? AviatorRuntimeJavaType.valueOf(defVal) : AviatorNil.NIL;
            }
        });
        aviator.addFunction(new AbstractVariadicFunction() {
            @Override public String getName() { return "targetSql"; }
            @Override public AviatorObject variadicCall(Map<String, Object> env, AviatorObject... args) {
                if (args == null || args.length == 0) {
                    return AviatorNil.NIL;
                }
                TargetLookupProvider provider = (TargetLookupProvider) env.get("__targetLookup");
                if (provider == null) {
                    return AviatorNil.NIL;
                }
                String sql = FunctionUtils.getStringValue(args[0], env);
                if (sql == null || sql.trim().isEmpty()) {
                    return AviatorNil.NIL;
                }
                Object[] params = new Object[Math.max(0, args.length - 1)];
                for (int i = 1; i < args.length; i++) {
                    params[i - 1] = args[i].getValue(env);
                }
                boolean failFast = Boolean.TRUE.equals(env.get("__lookupFailFast"));
                Object res = failFast ? provider.queryScalar(sql, params, true) : provider.queryScalar(sql, params);
                return wrapAviatorValue(res);
            }
        });
        aviator.addFunction(new AbstractVariadicFunction() {
            @Override public String getName() { return "targetRow"; }
            @Override public AviatorObject variadicCall(Map<String, Object> env, AviatorObject... args) {
                if (args == null || args.length == 0) {
                    return AviatorNil.NIL;
                }
                TargetLookupProvider provider = (TargetLookupProvider) env.get("__targetLookup");
                if (provider == null) {
                    return AviatorNil.NIL;
                }
                String sql = FunctionUtils.getStringValue(args[0], env);
                if (sql == null || sql.trim().isEmpty()) {
                    return AviatorNil.NIL;
                }
                Object[] params = new Object[Math.max(0, args.length - 1)];
                for (int i = 1; i < args.length; i++) {
                    params[i - 1] = args[i].getValue(env);
                }
                boolean failFast = Boolean.TRUE.equals(env.get("__lookupFailFast"));
                Map<String, Object> row = failFast ? provider.queryRow(sql, params, true) : provider.queryRow(sql, params);
                return row != null ? AviatorRuntimeJavaType.valueOf(row) : AviatorNil.NIL;
            }
        });
        aviator.addFunction(new AbstractVariadicFunction() {
            @Override public String getName() { return "sourceSql"; }
            @Override public AviatorObject variadicCall(Map<String, Object> env, AviatorObject... args) {
                if (args == null || args.length == 0) {
                    return AviatorNil.NIL;
                }
                TargetLookupProvider provider = (TargetLookupProvider) env.get("__sourceLookup");
                if (provider == null) {
                    return AviatorNil.NIL;
                }
                String sql = FunctionUtils.getStringValue(args[0], env);
                if (sql == null || sql.trim().isEmpty()) {
                    return AviatorNil.NIL;
                }
                Object[] params = new Object[Math.max(0, args.length - 1)];
                for (int i = 1; i < args.length; i++) {
                    params[i - 1] = args[i].getValue(env);
                }
                boolean failFast = Boolean.TRUE.equals(env.get("__lookupFailFast"));
                Object res = failFast ? provider.queryScalar(sql, params, true) : provider.queryScalar(sql, params);
                return wrapAviatorValue(res);
            }
        });
        aviator.addFunction(new AbstractVariadicFunction() {
            @Override public String getName() { return "sourceRow"; }
            @Override public AviatorObject variadicCall(Map<String, Object> env, AviatorObject... args) {
                if (args == null || args.length == 0) {
                    return AviatorNil.NIL;
                }
                TargetLookupProvider provider = (TargetLookupProvider) env.get("__sourceLookup");
                if (provider == null) {
                    return AviatorNil.NIL;
                }
                String sql = FunctionUtils.getStringValue(args[0], env);
                if (sql == null || sql.trim().isEmpty()) {
                    return AviatorNil.NIL;
                }
                Object[] params = new Object[Math.max(0, args.length - 1)];
                for (int i = 1; i < args.length; i++) {
                    params[i - 1] = args[i].getValue(env);
                }
                boolean failFast = Boolean.TRUE.equals(env.get("__lookupFailFast"));
                Map<String, Object> row = failFast ? provider.queryRow(sql, params, true) : provider.queryRow(sql, params);
                return row != null ? AviatorRuntimeJavaType.valueOf(row) : AviatorNil.NIL;
            }
        });
        aviator.addFunction(new AbstractFunction() {
            @Override public String getName() { return "trim"; }
            @Override public AviatorObject call(Map<String, Object> env, AviatorObject a1) {
                Object v = a1.getValue(env);
                return v == null ? AviatorNil.NIL : new AviatorString(String.valueOf(v).trim());
            }
        });
        aviator.addFunction(new AbstractFunction() {
            @Override public String getName() { return "upper"; }
            @Override public AviatorObject call(Map<String, Object> env, AviatorObject a1) {
                Object v = a1.getValue(env);
                return v == null ? AviatorNil.NIL : new AviatorString(String.valueOf(v).toUpperCase());
            }
        });
        aviator.addFunction(new AbstractFunction() {
            @Override public String getName() { return "lower"; }
            @Override public AviatorObject call(Map<String, Object> env, AviatorObject a1) {
                Object v = a1.getValue(env);
                return v == null ? AviatorNil.NIL : new AviatorString(String.valueOf(v).toLowerCase());
            }
        });
        aviator.addFunction(new AbstractFunction() {
            @Override public String getName() { return "formatDate"; }
            @Override public AviatorObject call(Map<String, Object> env, AviatorObject a1) {
                Object v = a1.getValue(env);
                Object formatted = formatTemporalValue(v, null);
                return formatted != null ? new AviatorString(String.valueOf(formatted)) : AviatorNil.NIL;
            }
            @Override public AviatorObject call(Map<String, Object> env, AviatorObject a1, AviatorObject a2) {
                Object v = a1.getValue(env);
                String pattern = FunctionUtils.getStringValue(a2, env);
                Object formatted = formatTemporalValue(v, pattern);
                return formatted != null ? new AviatorString(String.valueOf(formatted)) : AviatorNil.NIL;
            }
        });
        aviator.addFunction(new AbstractFunction() {
            @Override public String getName() { return "parseDate"; }
            @Override public AviatorObject call(Map<String, Object> env, AviatorObject a1) {
                Object v = a1.getValue(env);
                LocalDateTime parsed = GenericTypeMapper.parseLocalDateTime(v, null);
                return parsed != null ? AviatorRuntimeJavaType.valueOf(parsed) : AviatorNil.NIL;
            }
            @Override public AviatorObject call(Map<String, Object> env, AviatorObject a1, AviatorObject a2) {
                Object v = a1.getValue(env);
                if (v == null) return AviatorNil.NIL;
                String s = String.valueOf(v).trim();
                if (s.isEmpty()) return AviatorNil.NIL;
                String pattern = FunctionUtils.getStringValue(a2, env);
                if (pattern == null || pattern.trim().isEmpty()) {
                    LocalDateTime parsed = GenericTypeMapper.parseLocalDateTime(s, null);
                    return parsed != null ? AviatorRuntimeJavaType.valueOf(parsed) : AviatorNil.NIL;
                }
                DateTimeFormatter fmt = getOrCompileDateFmt(pattern.trim());
                try {
                    return AviatorRuntimeJavaType.valueOf(LocalDateTime.parse(s, fmt));
                } catch (Exception ignored) {
                    try {
                        return AviatorRuntimeJavaType.valueOf(LocalDate.parse(s, fmt).atStartOfDay());
                    } catch (Exception ignored2) {
                        return AviatorRuntimeJavaType.valueOf(LocalTime.parse(s, fmt));
                    }
                }
            }
        });

        // --- Branching & Null-Safety ---
        aviator.addFunction(new AbstractVariadicFunction() {
            @Override public String getName() { return "inList"; }
            @Override public AviatorObject variadicCall(Map<String, Object> env, AviatorObject... args) {
                if (args == null || args.length < 2) {
                    return AviatorBoolean.FALSE;
                }
                Object val = args[0].getValue(env);
                for (int i = 1; i < args.length; i++) {
                    Object cand = args[i].getValue(env);
                    if (valuesEqualTolerant(val, cand)) {
                        return AviatorBoolean.TRUE;
                    }
                }
                return AviatorBoolean.FALSE;
            }
        });
        aviator.addFunction(new AbstractVariadicFunction() {
            @Override public String getName() { return "decode"; }
            @Override public AviatorObject variadicCall(Map<String, Object> env, AviatorObject... args) {
                if (args == null || args.length < 3) {
                    return AviatorNil.NIL;
                }
                Object target = args[0].getValue(env);
                for (int i = 1; i + 1 < args.length; i += 2) {
                    Object key = args[i].getValue(env);
                    if (valuesEqualTolerant(target, key)) {
                        return wrapAviatorValue(args[i + 1].getValue(env));
                    }
                }
                if (args.length % 2 == 0) {
                    return wrapAviatorValue(args[args.length - 1].getValue(env));
                }
                return AviatorNil.NIL;
            }
        });
        aviator.addFunction(new AbstractFunction() {
            @Override public String getName() { return "ifElse"; }
            @Override public AviatorObject call(Map<String, Object> env, AviatorObject cond, AviatorObject thenVal, AviatorObject elseVal) {
                boolean truthy = isTruthyValue(cond.getValue(env));
                return wrapAviatorValue(truthy ? thenVal.getValue(env) : elseVal.getValue(env));
            }
        });
        aviator.addFunction(new AbstractFunction() {
            @Override public String getName() { return "ifNull"; }
            @Override public AviatorObject call(Map<String, Object> env, AviatorObject a1, AviatorObject a2) {
                Object v = a1.getValue(env);
                return v != null ? wrapAviatorValue(v) : wrapAviatorValue(a2.getValue(env));
            }
        });
        aviator.addFunction(new AbstractFunction() {
            @Override public String getName() { return "ifBlank"; }
            @Override public AviatorObject call(Map<String, Object> env, AviatorObject a1, AviatorObject a2) {
                Object v = a1.getValue(env);
                return !isBlankValue(v) ? wrapAviatorValue(v) : wrapAviatorValue(a2.getValue(env));
            }
        });
        aviator.addFunction(new AbstractFunction() {
            @Override public String getName() { return "isBlank"; }
            @Override public AviatorObject call(Map<String, Object> env, AviatorObject a1) {
                return AviatorBoolean.valueOf(isBlankValue(a1.getValue(env)));
            }
        });
        aviator.addFunction(new AbstractFunction() {
            @Override public String getName() { return "isNotBlank"; }
            @Override public AviatorObject call(Map<String, Object> env, AviatorObject a1) {
                return AviatorBoolean.valueOf(!isBlankValue(a1.getValue(env)));
            }
        });
        aviator.addFunction(new AbstractFunction() {
            @Override public String getName() { return "isTruthy"; }
            @Override public AviatorObject call(Map<String, Object> env, AviatorObject a1) {
                return AviatorBoolean.valueOf(isTruthyValue(a1.getValue(env)));
            }
        });

        // --- Null-Safe String Utilities & Masking / Hashing ---
        aviator.addFunction(new AbstractFunction() {
            @Override public String getName() { return "substr"; }
            @Override public AviatorObject call(Map<String, Object> env, AviatorObject a1, AviatorObject a2) {
                return execSubstr(a1.getValue(env), a2.getValue(env), null);
            }
            @Override public AviatorObject call(Map<String, Object> env, AviatorObject a1, AviatorObject a2, AviatorObject a3) {
                return execSubstr(a1.getValue(env), a2.getValue(env), a3.getValue(env));
            }
            private AviatorObject execSubstr(Object v, Object startObj, Object lenObj) {
                if (v == null) return AviatorNil.NIL;
                String s = String.valueOf(v);
                int total = s.length();
                int start = toIntClamped(startObj, 0);
                if (start < 0) {
                    start = Math.max(0, total + start);
                }
                if (start >= total) {
                    return new AviatorString("");
                }
                if (lenObj == null) {
                    return new AviatorString(s.substring(start));
                }
                int len = toIntClamped(lenObj, 0);
                if (len <= 0) {
                    return new AviatorString("");
                }
                int end = Math.min(total, start + len);
                return new AviatorString(s.substring(start, end));
            }
        });
        aviator.addFunction(new AbstractFunction() {
            @Override public String getName() { return "left"; }
            @Override public AviatorObject call(Map<String, Object> env, AviatorObject a1, AviatorObject a2) {
                Object v = a1.getValue(env);
                if (v == null) return AviatorNil.NIL;
                String s = String.valueOf(v);
                int n = toIntClamped(a2.getValue(env), 0);
                if (n <= 0) return new AviatorString("");
                return new AviatorString(n >= s.length() ? s : s.substring(0, n));
            }
        });
        aviator.addFunction(new AbstractFunction() {
            @Override public String getName() { return "right"; }
            @Override public AviatorObject call(Map<String, Object> env, AviatorObject a1, AviatorObject a2) {
                Object v = a1.getValue(env);
                if (v == null) return AviatorNil.NIL;
                String s = String.valueOf(v);
                int n = toIntClamped(a2.getValue(env), 0);
                if (n <= 0) return new AviatorString("");
                return new AviatorString(n >= s.length() ? s : s.substring(s.length() - n));
            }
        });
        aviator.addFunction(new AbstractFunction() {
            @Override public String getName() { return "lpad"; }
            @Override public AviatorObject call(Map<String, Object> env, AviatorObject a1, AviatorObject a2) {
                return execPad(a1.getValue(env), a2.getValue(env), " ", true);
            }
            @Override public AviatorObject call(Map<String, Object> env, AviatorObject a1, AviatorObject a2, AviatorObject a3) {
                return execPad(a1.getValue(env), a2.getValue(env), a3.getValue(env), true);
            }
        });
        aviator.addFunction(new AbstractFunction() {
            @Override public String getName() { return "rpad"; }
            @Override public AviatorObject call(Map<String, Object> env, AviatorObject a1, AviatorObject a2) {
                return execPad(a1.getValue(env), a2.getValue(env), " ", false);
            }
            @Override public AviatorObject call(Map<String, Object> env, AviatorObject a1, AviatorObject a2, AviatorObject a3) {
                return execPad(a1.getValue(env), a2.getValue(env), a3.getValue(env), false);
            }
        });
        aviator.addFunction(new AbstractFunction() {
            @Override public String getName() { return "replace"; }
            @Override public AviatorObject call(Map<String, Object> env, AviatorObject a1, AviatorObject a2, AviatorObject a3) {
                Object v = a1.getValue(env);
                if (v == null) return AviatorNil.NIL;
                Object target = a2.getValue(env);
                Object repl = a3.getValue(env);
                if (target == null) return new AviatorString(String.valueOf(v));
                return new AviatorString(String.valueOf(v).replace(String.valueOf(target), repl == null ? "" : String.valueOf(repl)));
            }
        });
        aviator.addFunction(new AbstractFunction() {
            @Override public String getName() { return "splitGet"; }
            @Override public AviatorObject call(Map<String, Object> env, AviatorObject a1, AviatorObject a2, AviatorObject a3) {
                return execSplitGet(a1.getValue(env), a2.getValue(env), a3.getValue(env), null);
            }
            @Override public AviatorObject call(Map<String, Object> env, AviatorObject a1, AviatorObject a2, AviatorObject a3, AviatorObject a4) {
                return execSplitGet(a1.getValue(env), a2.getValue(env), a3.getValue(env), a4.getValue(env));
            }
            private AviatorObject execSplitGet(Object v, Object sepObj, Object idxObj, Object defVal) {
                if (v == null) return wrapAviatorValue(defVal);
                String s = String.valueOf(v);
                if (s.isEmpty()) return wrapAviatorValue(defVal);
                String sep = sepObj == null ? "," : String.valueOf(sepObj);
                List<String> parts = splitLiteral(s, sep);
                int idx = toIntClamped(idxObj, 0);
                if (idx < 0) {
                    idx = parts.size() + idx;
                }
                if (idx < 0 || idx >= parts.size()) {
                    return wrapAviatorValue(defVal);
                }
                return new AviatorString(parts.get(idx));
            }
        });
        aviator.addFunction(new AbstractFunction() {
            @Override public String getName() { return "length"; }
            @Override public AviatorObject call(Map<String, Object> env, AviatorObject a1) {
                Object v = a1.getValue(env);
                return AviatorLong.valueOf(v == null ? 0L : String.valueOf(v).length());
            }
        });
        aviator.addFunction(new AbstractFunction() {
            @Override public String getName() { return "mask"; }
            @Override public AviatorObject call(Map<String, Object> env, AviatorObject a1, AviatorObject a2, AviatorObject a3) {
                return execMask(a1.getValue(env), a2.getValue(env), a3.getValue(env), "*");
            }
            @Override public AviatorObject call(Map<String, Object> env, AviatorObject a1, AviatorObject a2, AviatorObject a3, AviatorObject a4) {
                return execMask(a1.getValue(env), a2.getValue(env), a3.getValue(env), a4.getValue(env));
            }
            private AviatorObject execMask(Object v, Object headObj, Object tailObj, Object maskObj) {
                if (v == null) return AviatorNil.NIL;
                String s = String.valueOf(v);
                int len = s.length();
                if (len == 0) return new AviatorString("");
                int head = Math.max(0, toIntClamped(headObj, 0));
                int tail = Math.max(0, toIntClamped(tailObj, 0));
                String mc = (maskObj == null || String.valueOf(maskObj).isEmpty()) ? "*" : String.valueOf(maskObj).substring(0, 1);
                if (head + tail >= len) {
                    if (len <= 1) return new AviatorString(mc);
                    StringBuilder sb = new StringBuilder(len);
                    sb.append(s.charAt(0));
                    for (int i = 1; i < len; i++) sb.append(mc);
                    return new AviatorString(sb.toString());
                }
                int masked = len - head - tail;
                StringBuilder sb = new StringBuilder(len);
                sb.append(s, 0, head);
                for (int i = 0; i < masked; i++) sb.append(mc);
                sb.append(s, len - tail, len);
                return new AviatorString(sb.toString());
            }
        });
        aviator.addFunction(new AbstractFunction() {
            @Override public String getName() { return "md5"; }
            @Override public AviatorObject call(Map<String, Object> env, AviatorObject a1) {
                Object v = a1.getValue(env);
                return v == null ? AviatorNil.NIL : new AviatorString(digestHex("MD5", String.valueOf(v)));
            }
        });
        aviator.addFunction(new AbstractFunction() {
            @Override public String getName() { return "sha256"; }
            @Override public AviatorObject call(Map<String, Object> env, AviatorObject a1) {
                Object v = a1.getValue(env);
                return v == null ? AviatorNil.NIL : new AviatorString(digestHex("SHA-256", String.valueOf(v)));
            }
        });

        // --- Numbers & Currency ---
        aviator.addFunction(new AbstractFunction() {
            @Override public String getName() { return "round"; }
            @Override public AviatorObject call(Map<String, Object> env, AviatorObject a1) {
                BigDecimal bd = toBigDecimalSafe(a1.getValue(env));
                return bd == null ? AviatorNil.NIL : AviatorDecimal.valueOf(bd.setScale(0, RoundingMode.HALF_UP));
            }
            @Override public AviatorObject call(Map<String, Object> env, AviatorObject a1, AviatorObject a2) {
                BigDecimal bd = toBigDecimalSafe(a1.getValue(env));
                if (bd == null) return AviatorNil.NIL;
                int scale = toIntClamped(a2.getValue(env), 0);
                return AviatorDecimal.valueOf(bd.setScale(scale, RoundingMode.HALF_UP));
            }
        });
        aviator.addFunction(new AbstractFunction() {
            @Override public String getName() { return "toInt"; }
            @Override public AviatorObject call(Map<String, Object> env, AviatorObject a1) {
                BigDecimal bd = toBigDecimalSafe(a1.getValue(env));
                return bd == null ? AviatorNil.NIL : AviatorLong.valueOf(toIntExactRounded(bd, "toInt"));
            }
            @Override public AviatorObject call(Map<String, Object> env, AviatorObject a1, AviatorObject a2) {
                BigDecimal bd = toBigDecimalSafe(a1.getValue(env));
                return bd == null ? wrapAviatorValue(a2.getValue(env)) : AviatorLong.valueOf(toIntExactRounded(bd, "toInt"));
            }
        });
        aviator.addFunction(new AbstractFunction() {
            @Override public String getName() { return "toLong"; }
            @Override public AviatorObject call(Map<String, Object> env, AviatorObject a1) {
                BigDecimal bd = toBigDecimalSafe(a1.getValue(env));
                return bd == null ? AviatorNil.NIL : AviatorLong.valueOf(toLongExactRounded(bd, "toLong"));
            }
            @Override public AviatorObject call(Map<String, Object> env, AviatorObject a1, AviatorObject a2) {
                BigDecimal bd = toBigDecimalSafe(a1.getValue(env));
                return bd == null ? wrapAviatorValue(a2.getValue(env)) : AviatorLong.valueOf(toLongExactRounded(bd, "toLong"));
            }
        });
        aviator.addFunction(new AbstractFunction() {
            @Override public String getName() { return "toDecimal"; }
            @Override public AviatorObject call(Map<String, Object> env, AviatorObject a1) {
                BigDecimal bd = toBigDecimalSafe(a1.getValue(env));
                return bd == null ? AviatorNil.NIL : AviatorDecimal.valueOf(bd);
            }
            @Override public AviatorObject call(Map<String, Object> env, AviatorObject a1, AviatorObject a2) {
                BigDecimal bd = toBigDecimalSafe(a1.getValue(env));
                return bd == null ? wrapAviatorValue(a2.getValue(env)) : AviatorDecimal.valueOf(bd);
            }
        });
        aviator.addFunction(new AbstractFunction() {
            @Override public String getName() { return "yuanToFen"; }
            @Override public AviatorObject call(Map<String, Object> env, AviatorObject a1) {
                BigDecimal bd = toBigDecimalSafe(a1.getValue(env));
                return bd == null ? AviatorNil.NIL : AviatorLong.valueOf(toLongExactRounded(bd.multiply(HUNDRED), "yuanToFen"));
            }
        });
        aviator.addFunction(new AbstractFunction() {
            @Override public String getName() { return "fenToYuan"; }
            @Override public AviatorObject call(Map<String, Object> env, AviatorObject a1) {
                BigDecimal bd = toBigDecimalSafe(a1.getValue(env));
                return bd == null ? AviatorNil.NIL : AviatorDecimal.valueOf(bd.divide(HUNDRED, 2, RoundingMode.HALF_UP));
            }
        });

        // --- Date & Time Calculations ---
        aviator.addFunction(new AbstractFunction() {
            @Override public String getName() { return "today"; }
            @Override public AviatorObject call(Map<String, Object> env) {
                return AviatorRuntimeJavaType.valueOf(LocalDate.now());
            }
        });
        aviator.addFunction(new AbstractFunction() {
            @Override public String getName() { return "timestamp"; }
            @Override public AviatorObject call(Map<String, Object> env) {
                return AviatorLong.valueOf(System.currentTimeMillis());
            }
            @Override public AviatorObject call(Map<String, Object> env, AviatorObject a1) {
                LocalDateTime ldt = toLocalDateTimeSafe(a1.getValue(env));
                if (ldt == null) return AviatorNil.NIL;
                return AviatorLong.valueOf(ldt.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli());
            }
        });
        aviator.addFunction(new AbstractFunction() {
            @Override public String getName() { return "fromTimestamp"; }
            @Override public AviatorObject call(Map<String, Object> env, AviatorObject a1) {
                BigDecimal bd = toBigDecimalSafe(a1.getValue(env));
                if (bd == null) return AviatorNil.NIL;
                long raw = bd.longValue();
                long millis = Math.abs(raw) < 100_000_000_000L ? raw * 1000L : raw;
                LocalDateTime ldt = Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()).toLocalDateTime();
                return AviatorRuntimeJavaType.valueOf(ldt);
            }
        });
        aviator.addFunction(new AbstractFunction() {
            @Override public String getName() { return "dateAdd"; }
            @Override public AviatorObject call(Map<String, Object> env, AviatorObject a1, AviatorObject a2, AviatorObject a3) {
                LocalDateTime ldt = toLocalDateTimeSafe(a1.getValue(env));
                if (ldt == null) return AviatorNil.NIL;
                BigDecimal amtBd = toBigDecimalSafe(a2.getValue(env));
                if (amtBd == null) return AviatorRuntimeJavaType.valueOf(ldt);
                long amount = amtBd.longValue();
                ChronoUnit unit = resolveChronoUnit(a3.getValue(env));
                return AviatorRuntimeJavaType.valueOf(ldt.plus(amount, unit));
            }
        });
        aviator.addFunction(new AbstractFunction() {
            @Override public String getName() { return "dateDiff"; }
            @Override public AviatorObject call(Map<String, Object> env, AviatorObject a1, AviatorObject a2, AviatorObject a3) {
                LocalDateTime dt1 = toLocalDateTimeSafe(a1.getValue(env));
                LocalDateTime dt2 = toLocalDateTimeSafe(a2.getValue(env));
                if (dt1 == null || dt2 == null) return AviatorNil.NIL;
                ChronoUnit unit = resolveChronoUnit(a3.getValue(env));
                return AviatorLong.valueOf(unit.between(dt2, dt1));
            }
        });
        aviator.addFunction(new AbstractFunction() {
            @Override public String getName() { return "year"; }
            @Override public AviatorObject call(Map<String, Object> env, AviatorObject a1) {
                LocalDateTime ldt = toLocalDateTimeSafe(a1.getValue(env));
                return ldt == null ? AviatorNil.NIL : AviatorLong.valueOf(ldt.getYear());
            }
        });
        aviator.addFunction(new AbstractFunction() {
            @Override public String getName() { return "month"; }
            @Override public AviatorObject call(Map<String, Object> env, AviatorObject a1) {
                LocalDateTime ldt = toLocalDateTimeSafe(a1.getValue(env));
                return ldt == null ? AviatorNil.NIL : AviatorLong.valueOf(ldt.getMonthValue());
            }
        });
        aviator.addFunction(new AbstractFunction() {
            @Override public String getName() { return "day"; }
            @Override public AviatorObject call(Map<String, Object> env, AviatorObject a1) {
                LocalDateTime ldt = toLocalDateTimeSafe(a1.getValue(env));
                return ldt == null ? AviatorNil.NIL : AviatorLong.valueOf(ldt.getDayOfMonth());
            }
        });

        // --- JSON Extraction ---
        aviator.addFunction(new AbstractFunction() {
            @Override public String getName() { return "jsonGet"; }
            @Override public AviatorObject call(Map<String, Object> env, AviatorObject a1, AviatorObject a2) {
                return execJsonGet(a1.getValue(env), a2.getValue(env), null);
            }
            @Override public AviatorObject call(Map<String, Object> env, AviatorObject a1, AviatorObject a2, AviatorObject a3) {
                return execJsonGet(a1.getValue(env), a2.getValue(env), a3.getValue(env));
            }
        });
    }

    private static int parseTableSeqPadWidth(Object wObj) {
        if (wObj == null) {
            return 0;
        }
        long widthLong;
        if (wObj instanceof Byte || wObj instanceof Short || wObj instanceof Integer || wObj instanceof Long) {
            widthLong = ((Number) wObj).longValue();
        } else if (wObj instanceof BigInteger) {
            BigInteger bi = (BigInteger) wObj;
            if (bi.compareTo(BigInteger.ZERO) < 0 || bi.compareTo(BigInteger.valueOf(64L)) > 0) {
                throw new IllegalArgumentException("tableSeq 补零宽度必须是 0..64 之间的整数，当前为: " + wObj);
            }
            return bi.intValue();
        } else if (wObj instanceof BigDecimal) {
            try {
                widthLong = ((BigDecimal) wObj).longValueExact();
            } catch (ArithmeticException ex) {
                throw new IllegalArgumentException("tableSeq 补零宽度必须是 0..64 之间的整数，当前为: " + wObj);
            }
        } else if (wObj instanceof Double || wObj instanceof Float) {
            double d = ((Number) wObj).doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d) || Math.rint(d) != d) {
                throw new IllegalArgumentException("tableSeq 补零宽度必须是 0..64 之间的整数，当前为: " + wObj);
            }
            try {
                widthLong = BigDecimal.valueOf(d).longValueExact();
            } catch (ArithmeticException ex) {
                throw new IllegalArgumentException("tableSeq 补零宽度必须是 0..64 之间的整数，当前为: " + wObj);
            }
        } else if (wObj instanceof String) {
            String s = ((String) wObj).trim();
            if (s.isEmpty()) {
                throw new IllegalArgumentException("tableSeq 补零宽度必须是 0..64 之间的整数，当前为: " + wObj);
            }
            try {
                widthLong = Long.parseLong(s);
            } catch (NumberFormatException ex) {
                throw new IllegalArgumentException("tableSeq 补零宽度必须是 0..64 之间的整数，当前为: " + wObj);
            }
        } else {
            throw new IllegalArgumentException("tableSeq 补零宽度必须是 0..64 之间的整数，当前为: " + wObj);
        }
        if (widthLong < 0L || widthLong > 64L) {
            throw new IllegalArgumentException("tableSeq 补零宽度必须是 0..64 之间的整数，当前为: " + wObj);
        }
        return (int) widthLong;
    }

    private static String formatTableSeqValue(String prefix, long val, int width) {
        return com.company.migrator.dto.TableSequenceConfig.formatSequenceValue(prefix, val, width);
    }

    private static AviatorObject wrapAviatorValue(Object val) {
        if (val == null) return AviatorNil.NIL;
        if (val instanceof String) return new AviatorString((String) val);
        if (val instanceof Long || val instanceof Integer || val instanceof Short || val instanceof Byte) {
            return AviatorLong.valueOf(((Number) val).longValue());
        }
        if (val instanceof BigDecimal) return AviatorDecimal.valueOf((BigDecimal) val);
        if (val instanceof Boolean) return AviatorBoolean.valueOf((Boolean) val);
        return AviatorRuntimeJavaType.valueOf(val);
    }

    private static boolean isBlankValue(Object v) {
        return v == null || String.valueOf(v).trim().isEmpty();
    }

    private static boolean isTruthyValue(Object v) {
        if (v == null) return false;
        if (v instanceof Boolean) return (Boolean) v;
        if (v instanceof BigDecimal) return ((BigDecimal) v).compareTo(BigDecimal.ZERO) != 0;
        if (v instanceof Number) {
            double d = ((Number) v).doubleValue();
            return !Double.isNaN(d) && d != 0.0d;
        }
        String s = String.valueOf(v).trim();
        return !s.isEmpty() && !"false".equalsIgnoreCase(s) && !"0".equals(s);
    }

    private static boolean valuesEqualTolerant(Object a, Object b) {
        if (a == b) return true;
        if (a == null || b == null) return false;
        if (a.equals(b)) return true;
        if (a instanceof Number || b instanceof Number) {
            BigDecimal ba = toBigDecimalSafe(a);
            BigDecimal bb = toBigDecimalSafe(b);
            if (ba != null && bb != null) {
                return ba.compareTo(bb) == 0;
            }
        }
        return String.valueOf(a).equals(String.valueOf(b));
    }

    private static int toIntClamped(Object obj, int fallback) {
        BigDecimal bd = toBigDecimalSafe(obj);
        return bd == null ? fallback : bd.intValue();
    }

    private static BigDecimal toBigDecimalSafe(Object v) {
        if (v == null) return null;
        if (v instanceof BigDecimal) return (BigDecimal) v;
        if (v instanceof Long || v instanceof Integer || v instanceof Short || v instanceof Byte) {
            return BigDecimal.valueOf(((Number) v).longValue());
        }
        if (v instanceof BigInteger) {
            return new BigDecimal((BigInteger) v);
        }
        if (v instanceof Number) {
            double d = ((Number) v).doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d)) return null;
            return BigDecimal.valueOf(d);
        }
        if (v instanceof String) {
            return toBigDecimalFast((String) v);
        }
        return toBigDecimalFast(String.valueOf(v));
    }

    private static BigDecimal toBigDecimalFast(String raw) {
        if (raw == null) return null;
        int len = raw.length();
        int start = 0;
        while (start < len && raw.charAt(start) <= ' ') start++;
        int end = len;
        while (end > start && raw.charAt(end - 1) <= ' ') end--;
        if (start >= end) return null;
        boolean hasDigit = false;
        boolean hasComma = false;
        boolean hasDot = false;
        boolean hasExp = false;
        int i = start;
        char first = raw.charAt(i);
        if (first == '+' || first == '-') {
            i++;
            if (i >= end) return null;
        }
        while (i < end) {
            char c = raw.charAt(i);
            if (c >= '0' && c <= '9') {
                hasDigit = true;
                i++;
            } else if (c == ',') {
                if (hasDot || hasExp) return null;
                hasComma = true;
                i++;
            } else if (c == '.') {
                if (hasDot || hasExp) return null;
                hasDot = true;
                i++;
            } else if (c == 'e' || c == 'E') {
                if (!hasDigit || hasExp) return null;
                hasExp = true;
                i++;
                if (i < end && (raw.charAt(i) == '+' || raw.charAt(i) == '-')) {
                    i++;
                }
                if (i >= end) return null;
                boolean expDigit = false;
                while (i < end) {
                    char ec = raw.charAt(i);
                    if (ec >= '0' && ec <= '9') {
                        expDigit = true;
                        i++;
                    } else {
                        return null;
                    }
                }
                if (!expDigit) return null;
            } else {
                return null;
            }
        }
        if (!hasDigit) return null;
        String slice = (start == 0 && end == len) ? raw : raw.substring(start, end);
        if (hasComma) {
            slice = slice.replace(",", "");
        }
        try {
            return new BigDecimal(slice);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static String canonicalNumKey(BigDecimal bd) {
        if (bd.compareTo(BigDecimal.ZERO) == 0) {
            return "0";
        }
        BigDecimal stripped = bd.stripTrailingZeros();
        int sc = stripped.scale();
        return (sc >= -50 && sc <= 50) ? stripped.toPlainString() : stripped.toString();
    }

    private static AviatorObject execPad(Object v, Object lenObj, Object padObj, boolean leftPad) {
        if (v == null) return AviatorNil.NIL;
        String s = String.valueOf(v);
        int targetLen = toIntClamped(lenObj, s.length());
        if (targetLen <= s.length()) {
            return new AviatorString(s);
        }
        String pad = (padObj == null || String.valueOf(padObj).isEmpty()) ? " " : String.valueOf(padObj);
        int needed = targetLen - s.length();
        StringBuilder padBuf = new StringBuilder(needed);
        while (padBuf.length() < needed) {
            padBuf.append(pad);
        }
        if (padBuf.length() > needed) {
            padBuf.setLength(needed);
        }
        return new AviatorString(leftPad ? padBuf.append(s).toString() : s + padBuf.toString());
    }

    private static List<String> splitLiteral(String s, String sep) {
        List<String> out = new ArrayList<String>();
        if (sep == null || sep.isEmpty()) {
            out.add(s);
            return out;
        }
        int from = 0;
        int idx;
        while ((idx = s.indexOf(sep, from)) >= 0) {
            out.add(s.substring(from, idx));
            from = idx + sep.length();
        }
        out.add(s.substring(from));
        return out;
    }

    private static String digestHex(String algorithm, String input) {
        try {
            MessageDigest md = MessageDigest.getInstance(algorithm);
            byte[] bytes = md.digest(input.getBytes(StandardCharsets.UTF_8));
            char[] hex = new char[bytes.length * 2];
            for (int i = 0; i < bytes.length; i++) {
                int b = bytes[i] & 0xFF;
                hex[i * 2] = HEX_CHARS[b >>> 4];
                hex[i * 2 + 1] = HEX_CHARS[b & 0x0F];
            }
            return new String(hex);
        } catch (Exception e) {
            throw new IllegalStateException("Digest algorithm unavailable: " + algorithm, e);
        }
    }

    private static LocalDateTime toLocalDateTimeSafe(Object v) {
        if (v == null) return null;
        if (v instanceof LocalDateTime) return (LocalDateTime) v;
        if (v instanceof LocalDate) return ((LocalDate) v).atStartOfDay();
        if (v instanceof Timestamp) return ((Timestamp) v).toLocalDateTime();
        if (v instanceof Date) return ((Date) v).toLocalDate().atStartOfDay();
        if (v instanceof java.util.Date) {
            return Instant.ofEpochMilli(((java.util.Date) v).getTime()).atZone(ZoneId.systemDefault()).toLocalDateTime();
        }
        if (v instanceof String && ((String) v).trim().isEmpty()) {
            return null;
        }
        try {
            return GenericTypeMapper.parseLocalDateTime(v, null);
        } catch (Exception ignored) {
            return null;
        }
    }

    private static ChronoUnit resolveChronoUnit(Object unitObj) {
        if (unitObj == null) return ChronoUnit.DAYS;
        String u = String.valueOf(unitObj).trim().toUpperCase();
        switch (u) {
            case "Y":
            case "YEAR":
            case "YEARS":
                return ChronoUnit.YEARS;
            case "M":
            case "MON":
            case "MONTH":
            case "MONTHS":
                return ChronoUnit.MONTHS;
            case "W":
            case "WEEK":
            case "WEEKS":
                return ChronoUnit.WEEKS;
            case "H":
            case "HOUR":
            case "HOURS":
                return ChronoUnit.HOURS;
            case "MI":
            case "MIN":
            case "MINUTE":
            case "MINUTES":
                return ChronoUnit.MINUTES;
            case "S":
            case "SEC":
            case "SECOND":
            case "SECONDS":
                return ChronoUnit.SECONDS;
            case "D":
            case "DAY":
            case "DAYS":
            default:
                return ChronoUnit.DAYS;
        }
    }

    private static AviatorObject execJsonGet(Object jsonObj, Object pathObj, Object defVal) {
        if (jsonObj == null || pathObj == null) return wrapAviatorValue(defVal);
        String jsonStr = String.valueOf(jsonObj).trim();
        String rawPath = String.valueOf(pathObj).trim();
        if (jsonStr.isEmpty() || rawPath.isEmpty()) return wrapAviatorValue(defVal);
        if (rawPath.startsWith("$.")) {
            rawPath = rawPath.substring(2);
        } else if (rawPath.startsWith("$")) {
            rawPath = rawPath.substring(1);
        }
        try {
            JsonNode cur = JSON_MAPPER.readTree(jsonStr);
            if (cur == null || cur.isNull()) return wrapAviatorValue(defVal);
            int len = rawPath.length();
            int i = 0;
            while (i < len && cur != null && !cur.isMissingNode() && !cur.isNull()) {
                char ch = rawPath.charAt(i);
                if (ch == '.') {
                    i++;
                    continue;
                }
                if (ch == '[') {
                    int close = rawPath.indexOf(']', i + 1);
                    if (close < 0) return wrapAviatorValue(defVal);
                    String idxStr = rawPath.substring(i + 1, close).trim();
                    if ((idxStr.startsWith("'") && idxStr.endsWith("'")) || (idxStr.startsWith("\"") && idxStr.endsWith("\""))) {
                        cur = cur.get(idxStr.substring(1, idxStr.length() - 1));
                    } else {
                        cur = cur.get(Integer.parseInt(idxStr));
                    }
                    i = close + 1;
                    continue;
                }
                int start = i;
                while (i < len && rawPath.charAt(i) != '.' && rawPath.charAt(i) != '[') {
                    i++;
                }
                String seg = rawPath.substring(start, i);
                if (cur.isArray()) {
                    cur = cur.get(Integer.parseInt(seg));
                } else {
                    cur = cur.get(seg);
                }
            }
            if (cur == null || cur.isMissingNode() || cur.isNull()) {
                return wrapAviatorValue(defVal);
            }
            if (cur.isTextual()) return new AviatorString(cur.asText());
            if (cur.isIntegralNumber()) return AviatorLong.valueOf(cur.longValue());
            if (cur.isFloatingPointNumber()) return AviatorDecimal.valueOf(cur.decimalValue());
            if (cur.isBoolean()) return AviatorBoolean.valueOf(cur.booleanValue());
            return new AviatorString(cur.toString());
        } catch (Exception ignored) {
            return wrapAviatorValue(defVal);
        }
    }

    /**
     * Generates an RFC-4122 UUIDv4 (36-char lowercase with hyphens) using lock-free ThreadLocalRandom.
     */
    public static String fastUuid4() {
        ThreadLocalRandom rng = ThreadLocalRandom.current();
        long msb = (rng.nextLong() & 0xFFFFFFFFFFFF0FFFL) | 0x0000000000004000L;
        long lsb = (rng.nextLong() & 0x3FFFFFFFFFFFFFFFL) | 0x8000000000000000L;
        return formatUuid36(msb, lsb);
    }

    /**
     * Generates a 32-char compact RFC-4122 UUIDv4 (lowercase, without hyphens) using lock-free ThreadLocalRandom.
     */
    public static String fastUuid4Compact() {
        ThreadLocalRandom rng = ThreadLocalRandom.current();
        long msb = (rng.nextLong() & 0xFFFFFFFFFFFF0FFFL) | 0x0000000000004000L;
        long lsb = (rng.nextLong() & 0x3FFFFFFFFFFFFFFFL) | 0x8000000000000000L;
        return formatUuid32(msb, lsb);
    }

    /**
     * Generates an RFC-9562 time-ordered UUIDv7 (36-char lowercase with hyphens):
     * 48-bit Unix epoch ms + 4-bit version (7) + 12-bit monotonic sub-ms counter + 2-bit variant (2) + 62-bit random.
     */
    public static String fastUuid7() {
        ThreadLocalRandom rng = ThreadLocalRandom.current();
        long msb = nextUuid7Msb(rng);
        long lsb = (rng.nextLong() & 0x3FFFFFFFFFFFFFFFL) | 0x8000000000000000L;
        return formatUuid36(msb, lsb);
    }

    /**
     * Generates a 32-char compact RFC-9562 time-ordered UUIDv7 (lowercase, without hyphens).
     */
    public static String fastUuid7Compact() {
        ThreadLocalRandom rng = ThreadLocalRandom.current();
        long msb = nextUuid7Msb(rng);
        long lsb = (rng.nextLong() & 0x3FFFFFFFFFFFFFFFL) | 0x8000000000000000L;
        return formatUuid32(msb, lsb);
    }

    private static long nextUuid7Msb(ThreadLocalRandom rng) {
        long[] st = UUID7_STATE.get();
        long nowMs = System.currentTimeMillis();
        long lastTs = st[0];
        long seq = st[1];
        if (nowMs > lastTs) {
            lastTs = nowMs;
            seq = rng.nextInt(1024);
        } else {
            seq++;
            if (seq > 0x0FFFL) {
                lastTs++;
                seq = 0L;
            }
        }
        st[0] = lastTs;
        st[1] = seq;
        return ((lastTs & 0xFFFFFFFFFFFFL) << 16) | 0x7000L | (seq & 0x0FFFL);
    }

    private static void writeHex(char[] buf, int offset, long val, int digits) {
        for (int i = digits - 1; i >= 0; i--) {
            buf[offset + i] = HEX_CHARS[(int) (val & 0xFL)];
            val >>>= 4;
        }
    }

    private static String formatUuid36(long msb, long lsb) {
        char[] buf = new char[36];
        writeHex(buf, 0, msb >>> 32, 8);
        buf[8] = '-';
        writeHex(buf, 9, msb >>> 16, 4);
        buf[13] = '-';
        writeHex(buf, 14, msb, 4);
        buf[18] = '-';
        writeHex(buf, 19, lsb >>> 48, 4);
        buf[23] = '-';
        writeHex(buf, 24, lsb, 12);
        return new String(buf);
    }

    private static String formatUuid32(long msb, long lsb) {
        char[] buf = new char[32];
        writeHex(buf, 0, msb, 16);
        writeHex(buf, 16, lsb, 16);
        return new String(buf);
    }

    /**
     * Immutable descriptor for a sourceRow(...) / sourceSql(...) lookup pushed down into the
     * source query as a native SQL LEFT JOIN by SourceSqlBuilder.
     */
    public static final class PushedSourceLookupSpec {
        private final String expressionKey;
        private final boolean rowMode;
        private final String trimmedSql;
        private final List<String> trimmedArgExprs;
        private final Map<String, String> outputColToSourceAlias;
        private final String presenceCheckAlias;

        public PushedSourceLookupSpec(boolean rowMode,
                                      String trimmedSql,
                                      List<String> trimmedArgExprs,
                                      LinkedHashMap<String, String> outputColToSourceAlias,
                                      String presenceCheckAlias) {
            this(null, rowMode, trimmedSql, trimmedArgExprs, outputColToSourceAlias, presenceCheckAlias);
        }

        public PushedSourceLookupSpec(String expressionKey,
                                      boolean rowMode,
                                      String trimmedSql,
                                      List<String> trimmedArgExprs,
                                      LinkedHashMap<String, String> outputColToSourceAlias,
                                      String presenceCheckAlias) {
            this.expressionKey = (expressionKey != null && !expressionKey.trim().isEmpty())
                    ? expressionKey.trim() : null;
            this.rowMode = rowMode;
            this.trimmedSql = trimmedSql != null ? trimmedSql.trim() : "";
            if (trimmedArgExprs != null && !trimmedArgExprs.isEmpty()) {
                List<String> copy = new ArrayList<String>(trimmedArgExprs.size());
                for (String a : trimmedArgExprs) {
                    copy.add(a != null ? a.trim() : "");
                }
                this.trimmedArgExprs = Collections.unmodifiableList(copy);
            } else {
                this.trimmedArgExprs = Collections.emptyList();
            }
            if (outputColToSourceAlias != null && !outputColToSourceAlias.isEmpty()) {
                this.outputColToSourceAlias = Collections.unmodifiableMap(
                        new LinkedHashMap<String, String>(outputColToSourceAlias));
            } else {
                this.outputColToSourceAlias = Collections.emptyMap();
            }
            this.presenceCheckAlias = presenceCheckAlias != null ? presenceCheckAlias.trim() : "";
        }

        public String getExpressionKey() { return expressionKey; }
        public boolean isRowMode() { return rowMode; }
        public String getTrimmedSql() { return trimmedSql; }
        public List<String> getTrimmedArgExprs() { return trimmedArgExprs; }
        public Map<String, String> getOutputColToSourceAlias() { return outputColToSourceAlias; }
        public String getPresenceCheckAlias() { return presenceCheckAlias; }
    }

    public interface TargetRowSink {
        void accept(String targetKey, TargetRow row);
        default void onSkipped(String targetKey) {}
    }

    /**
     * Single validation issue discovered while checking same-table target column derivation ($tgt.&lt;COL&gt;).
     */
    public static final class TargetDependencyIssue {
        public static final String CODE_MISSING_COL = "TARGET_DERIVE_MISSING_COL";
        public static final String CODE_SELF_REF = "TARGET_DERIVE_SELF_REF";
        public static final String CODE_CYCLE = "TARGET_DERIVE_CYCLE";
        public static final String CODE_INVALID_SCOPE = "TARGET_REF_INVALID_SCOPE";

        private final String code;
        private final String targetTable;
        private final String targetCol;
        private final String referencedCol;
        private final List<String> cyclePath;
        private final String message;

        public TargetDependencyIssue(String code,
                                     String targetTable,
                                     String targetCol,
                                     String referencedCol,
                                     List<String> cyclePath,
                                     String message) {
            this.code = code;
            this.targetTable = targetTable;
            this.targetCol = targetCol;
            this.referencedCol = referencedCol;
            this.cyclePath = (cyclePath != null && !cyclePath.isEmpty())
                    ? Collections.unmodifiableList(new ArrayList<String>(cyclePath))
                    : Collections.<String>emptyList();
            this.message = message;
        }

        public String getCode() { return code; }
        public String getTargetTable() { return targetTable; }
        public String getTargetCol() { return targetCol; }
        public String getReferencedCol() { return referencedCol; }
        public List<String> getCyclePath() { return cyclePath; }
        public String getMessage() { return message; }
    }

    /**
     * Validation &amp; topological ordering result for same-table target column derivation ($tgt.&lt;COL&gt;).
     * When {@code hasDependencies} is false, {@code evalOrder} is {@code null} (zero overhead on existing jobs).
     */
    public static final class TargetDependencyResult {
        private final boolean valid;
        private final boolean hasDependencies;
        private final int[] evalOrder;
        private final List<TargetDependencyIssue> issues;
        private final List<String> errors;

        public TargetDependencyResult(boolean valid,
                                      boolean hasDependencies,
                                      int[] evalOrder,
                                      List<TargetDependencyIssue> issues) {
            this.valid = valid;
            this.hasDependencies = hasDependencies;
            this.evalOrder = evalOrder;
            if (issues != null && !issues.isEmpty()) {
                this.issues = Collections.unmodifiableList(new ArrayList<TargetDependencyIssue>(issues));
                List<String> msgs = new ArrayList<String>(issues.size());
                for (int i = 0; i < issues.size(); i++) {
                    msgs.add(issues.get(i).getMessage());
                }
                this.errors = Collections.unmodifiableList(msgs);
            } else {
                this.issues = Collections.emptyList();
                this.errors = Collections.emptyList();
            }
        }

        public boolean isValid() { return valid; }
        public boolean hasDependencies() { return hasDependencies; }
        public int[] getEvalOrder() { return evalOrder; }
        public List<TargetDependencyIssue> getIssues() { return issues; }
        public List<String> getErrors() { return errors; }
        public String getFirstError() { return errors.isEmpty() ? null : errors.get(0); }
    }

    /**
     * Extracts all unique target column names referenced via {@code $tgt.<COL>} in an Aviator expression,
     * ignoring comments and plain string literals while still inspecting {@code #{...}} string interpolations.
     */
    public static List<String> extractTargetColRefs(String expr) {
        if (expr == null || expr.isEmpty() || expr.indexOf("$tgt") < 0) {
            return Collections.emptyList();
        }
        List<String> cols = new ArrayList<String>(4);
        Set<String> seenLower = new HashSet<String>(8);
        boolean[] sawAny = new boolean[1];
        scanTargetRefs(expr, 0, expr.length(), seenLower, cols, sawAny);
        return cols.isEmpty() ? Collections.<String>emptyList() : cols;
    }

    /**
     * Returns true if the expression contains any {@code $tgt.<COL>} or standalone {@code $tgt} reference
     * outside comments and plain string literals.
     */
    public static boolean containsTargetRef(String expr) {
        if (expr == null || expr.isEmpty() || expr.indexOf("$tgt") < 0) {
            return false;
        }
        boolean[] sawAny = new boolean[1];
        scanTargetRefs(expr, 0, expr.length(), null, null, sawAny);
        return sawAny[0];
    }

    private static boolean isTargetIdentStart(char c) {
        return (c >= 'A' && c <= 'Z')
                || (c >= 'a' && c <= 'z')
                || c == '_'
                || (c >= '\u4e00' && c <= '\u9fa5');
    }

    private static boolean isTargetIdentPart(char c) {
        return isTargetIdentStart(c) || (c >= '0' && c <= '9');
    }

    private static boolean isAviatorIdentChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '$';
    }

    private static void scanTargetRefs(String expr, int start, int end,
                                       Set<String> seenLower, List<String> outCols, boolean[] sawAny) {
        int i = start;
        while (i < end) {
            char c = expr.charAt(i);
            if (c == '#' && i + 1 < end && expr.charAt(i + 1) == '#') {
                i += 2;
                while (i < end && expr.charAt(i) != '\n' && expr.charAt(i) != '\r') {
                    i++;
                }
                continue;
            }
            if (c == '\'' || c == '"') {
                char quote = c;
                i++;
                while (i < end) {
                    char sc = expr.charAt(i);
                    if (sc == '\\') {
                        i += 2;
                        continue;
                    }
                    if (sc == '#' && i + 1 < end && expr.charAt(i + 1) == '{') {
                        int interpStart = i + 2;
                        int interpEnd = findInterpolationEnd(expr, interpStart, end);
                        scanTargetRefs(expr, interpStart, interpEnd, seenLower, outCols, sawAny);
                        if (outCols == null && sawAny[0]) {
                            return;
                        }
                        i = interpEnd < end ? interpEnd + 1 : end;
                        continue;
                    }
                    if (sc == quote) {
                        i++;
                        break;
                    }
                    i++;
                }
                continue;
            }
            if (c == '$' && i + 3 < end
                    && expr.charAt(i + 1) == 't'
                    && expr.charAt(i + 2) == 'g'
                    && expr.charAt(i + 3) == 't') {
                boolean boundaryBefore = (i == start)
                        || (!isAviatorIdentChar(expr.charAt(i - 1)) && expr.charAt(i - 1) != '.');
                if (boundaryBefore) {
                    int after = i + 4;
                    if (after < end && expr.charAt(after) == '.') {
                        int colStart = after + 1;
                        if (colStart < end && isTargetIdentStart(expr.charAt(colStart))) {
                            int colEnd = colStart + 1;
                            while (colEnd < end && isTargetIdentPart(expr.charAt(colEnd))) {
                                colEnd++;
                            }
                            sawAny[0] = true;
                            if (outCols != null) {
                                String col = expr.substring(colStart, colEnd);
                                String lower = col.toLowerCase(Locale.ROOT);
                                if (seenLower.add(lower)) {
                                    outCols.add(col);
                                }
                            } else {
                                return;
                            }
                            i = colEnd;
                            continue;
                        }
                    } else if (after == end || !isAviatorIdentChar(expr.charAt(after))) {
                        sawAny[0] = true;
                        if (outCols == null) {
                            return;
                        }
                        i = after;
                        continue;
                    }
                }
            }
            i++;
        }
    }

    private static int findInterpolationEnd(String expr, int start, int limit) {
        int depth = 1;
        int i = start;
        while (i < limit) {
            char c = expr.charAt(i);
            if (c == '\'' || c == '"') {
                char q = c;
                i++;
                while (i < limit) {
                    char sc = expr.charAt(i);
                    if (sc == '\\') {
                        i += 2;
                        continue;
                    }
                    if (sc == q) {
                        i++;
                        break;
                    }
                    i++;
                }
                continue;
            }
            if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
                if (depth == 0) {
                    return i;
                }
            }
            i++;
        }
        return limit;
    }

    /**
     * Validates same-table target column derivation ({@code $tgt.<COL>}) for a single {@link MappingJobDsl.TargetTableSpec}
     * and computes a declaration-order-preserving topological {@code evalOrder} via Kahn's algorithm.
     * Shared single source of truth for {@link #preparePlan}, {@code MappingJobService}, and {@code McpSemanticAnalyzer}.
     */
    public static TargetDependencyResult validateTargetDependencies(MappingJobDsl.TargetTableSpec ts) {
        if (ts == null) {
            return new TargetDependencyResult(true, false, null, Collections.<TargetDependencyIssue>emptyList());
        }
        String tableLabel = (ts.getTable() != null && !ts.getTable().trim().isEmpty())
                ? ts.getTable().trim()
                : (ts.getTargetId() != null ? ts.getTargetId().trim() : "target");
        List<TargetDependencyIssue> issues = new ArrayList<TargetDependencyIssue>();

        String rc = ts.getRouteCondition();
        if (rc != null && !rc.trim().isEmpty() && containsTargetRef(rc)) {
            issues.add(new TargetDependencyIssue(
                    TargetDependencyIssue.CODE_INVALID_SCOPE,
                    tableLabel,
                    null,
                    null,
                    null,
                    "目标表 [" + tableLabel + "] 的路由条件 routeCondition 中禁止引用 $tgt.：$tgt. 仅可在目标表字段映射公式中引用同表目标字段"));
        }

        List<MappingJobDsl.FieldMappingSpec> mappings = MappingJobDsl.effectiveFieldMappings(ts);
        int mSize = mappings.size();
        if (mSize == 0) {
            return new TargetDependencyResult(issues.isEmpty(), false, null, issues);
        }

        String[] colNames = new String[mSize];
        Map<String, Integer> colIndexByLower = new HashMap<String, Integer>(Math.max(8, mSize * 2));
        for (int i = 0; i < mSize; i++) {
            String name = mappings.get(i).getTargetCol().trim();
            colNames[i] = name;
            String low = name.toLowerCase(Locale.ROOT);
            if (!colIndexByLower.containsKey(low)) {
                colIndexByLower.put(low, Integer.valueOf(i));
            }
        }

        @SuppressWarnings("unchecked")
        List<Integer>[] dependents = new List[mSize]; // depIdx -> list of consumer indices
        @SuppressWarnings("unchecked")
        List<Integer>[] dependencies = new List[mSize]; // consumer -> list of depIdx (for cycle path reporting)
        int[] inDegree = new int[mSize];
        boolean hasDeps = false;

        for (int i = 0; i < mSize; i++) {
            MappingJobDsl.FieldMappingSpec fm = mappings.get(i);
            if (!"EXPR".equalsIgnoreCase(fm.getMode())) {
                continue;
            }
            String expr = fm.getExpr();
            if (expr == null || expr.trim().isEmpty() || expr.indexOf("$tgt") < 0) {
                continue;
            }
            List<String> refs = extractTargetColRefs(expr);
            if (refs.isEmpty()) {
                continue;
            }
            Set<Integer> addedDepsForField = new HashSet<Integer>(refs.size() * 2);
            for (int r = 0; r < refs.size(); r++) {
                String refCol = refs.get(r);
                Integer depIdxObj = colIndexByLower.get(refCol.toLowerCase(Locale.ROOT));
                if (depIdxObj == null) {
                    issues.add(new TargetDependencyIssue(
                            TargetDependencyIssue.CODE_MISSING_COL,
                            tableLabel,
                            colNames[i],
                            refCol,
                            null,
                            "目标表 [" + tableLabel + "] 字段 [" + colNames[i] + "] 引用了不存在或未映射的目标字段 [$tgt." + refCol + "]"));
                    continue;
                }
                int depIdx = depIdxObj.intValue();
                if (depIdx == i || colNames[i].equalsIgnoreCase(refCol)) {
                    issues.add(new TargetDependencyIssue(
                            TargetDependencyIssue.CODE_SELF_REF,
                            tableLabel,
                            colNames[i],
                            refCol,
                            Arrays.asList(colNames[i], colNames[i]),
                            "目标表 [" + tableLabel + "] 字段 [" + colNames[i] + "] 存在自引用 [$tgt." + refCol + "]，禁止引用自身"));
                    continue;
                }
                if (addedDepsForField.add(depIdxObj)) {
                    hasDeps = true;
                    if (dependents[depIdx] == null) {
                        dependents[depIdx] = new ArrayList<Integer>(2);
                    }
                    dependents[depIdx].add(Integer.valueOf(i));
                    if (dependencies[i] == null) {
                        dependencies[i] = new ArrayList<Integer>(2);
                    }
                    dependencies[i].add(depIdxObj);
                    inDegree[i]++;
                }
            }
        }

        if (!hasDeps) {
            return new TargetDependencyResult(issues.isEmpty(), false, null, issues);
        }

        // Kahn's topological sort using min-heap to preserve declaration order for independent columns
        PriorityQueue<Integer> ready = new PriorityQueue<Integer>(mSize);
        for (int i = 0; i < mSize; i++) {
            if (inDegree[i] == 0) {
                ready.add(Integer.valueOf(i));
            }
        }
        int[] evalOrder = new int[mSize];
        int pos = 0;
        while (!ready.isEmpty()) {
            int u = ready.poll().intValue();
            evalOrder[pos++] = u;
            List<Integer> outs = dependents[u];
            if (outs != null) {
                for (int k = 0; k < outs.size(); k++) {
                    int v = outs.get(k).intValue();
                    inDegree[v]--;
                    if (inDegree[v] == 0) {
                        ready.add(Integer.valueOf(v));
                    }
                }
            }
        }

        if (pos < mSize) {
            // Detect and report exact cycle path(s) in dependency direction (A -> B -> A)
            int[] state = new int[mSize]; // 0 = unvisited, 1 = on-stack, 2 = done
            int[] stackPos = new int[mSize];
            Arrays.fill(stackPos, -1);
            List<Integer> stack = new ArrayList<Integer>(mSize);
            for (int start = 0; start < mSize; start++) {
                if (inDegree[start] > 0 && state[start] == 0) {
                    findTargetDependencyCyclesDfs(start, dependencies, inDegree, state, stackPos, stack,
                            colNames, tableLabel, issues);
                }
            }
            return new TargetDependencyResult(false, true, null, issues);
        }

        boolean valid = issues.isEmpty();
        return new TargetDependencyResult(valid, true, valid ? evalOrder : null, issues);
    }

    private static void findTargetDependencyCyclesDfs(int u,
                                                      List<Integer>[] dependencies,
                                                      int[] inDegree,
                                                      int[] state,
                                                      int[] stackPos,
                                                      List<Integer> stack,
                                                      String[] colNames,
                                                      String tableLabel,
                                                      List<TargetDependencyIssue> issues) {
        state[u] = 1;
        stackPos[u] = stack.size();
        stack.add(Integer.valueOf(u));
        List<Integer> deps = dependencies[u];
        if (deps != null) {
            for (int k = 0; k < deps.size(); k++) {
                int v = deps.get(k).intValue();
                if (inDegree[v] <= 0) {
                    continue;
                }
                if (state[v] == 1) {
                    int from = stackPos[v];
                    List<String> cyclePath = new ArrayList<String>(stack.size() - from + 1);
                    StringBuilder pathStr = new StringBuilder();
                    for (int s = from; s < stack.size(); s++) {
                        String cName = colNames[stack.get(s).intValue()];
                        cyclePath.add(cName);
                        if (pathStr.length() > 0) pathStr.append(" → ");
                        pathStr.append(cName);
                    }
                    String closedName = colNames[v];
                    cyclePath.add(closedName);
                    pathStr.append(" → ").append(closedName);
                    issues.add(new TargetDependencyIssue(
                            TargetDependencyIssue.CODE_CYCLE,
                            tableLabel,
                            cyclePath.get(0),
                            null,
                            cyclePath,
                            "目标表 [" + tableLabel + "] 目标字段存在循环引用：" + pathStr.toString()));
                } else if (state[v] == 0) {
                    findTargetDependencyCyclesDfs(v, dependencies, inDegree, state, stackPos, stack,
                            colNames, tableLabel, issues);
                }
            }
        }
        stack.remove(stack.size() - 1);
        stackPos[u] = -1;
        state[u] = 2;
    }

    /**
     * Validates {@code $tgt.<COL>} usage across the entire {@link MappingJobDsl}, including forbidden scopes
     * ({@code contextVars}, {@code idMappingOutput}, {@code routeCondition}) and per-target field DAGs.
     */
    public static TargetDependencyResult validateDslTargetDependencies(MappingJobDsl dsl) {
        if (dsl == null) {
            return new TargetDependencyResult(true, false, null, Collections.<TargetDependencyIssue>emptyList());
        }
        List<TargetDependencyIssue> allIssues = new ArrayList<TargetDependencyIssue>();
        boolean anyHasDeps = false;

        if (dsl.getContextVars() != null) {
            for (MappingJobDsl.ContextVarSpec cv : dsl.getContextVars()) {
                if (cv != null && cv.getExpr() != null && containsTargetRef(cv.getExpr())) {
                    String cvName = cv.getName() != null ? cv.getName().trim() : "";
                    allIssues.add(new TargetDependencyIssue(
                            TargetDependencyIssue.CODE_INVALID_SCOPE,
                            "contextVars",
                            cvName,
                            null,
                            null,
                            "上下文变量 [$ctx." + cvName + "] 中禁止引用 $tgt.：$tgt. 仅可在目标表字段映射公式中引用同表目标字段"));
                }
            }
        }
        MappingJobDsl.IdMappingOutputSpec idOut = dsl.getIdMappingOutput();
        if (idOut != null && idOut.isEnabled()) {
            if (containsTargetRef(idOut.getOldKeyExpr())) {
                allIssues.add(new TargetDependencyIssue(
                        TargetDependencyIssue.CODE_INVALID_SCOPE,
                        "idMappingOutput",
                        "oldKeyExpr",
                        null,
                        null,
                        "跨表 ID 映射 oldKeyExpr 中禁止引用 $tgt.：$tgt. 仅可在目标表字段映射公式中引用同表目标字段"));
            }
            if (containsTargetRef(idOut.getNewKeyExpr())) {
                allIssues.add(new TargetDependencyIssue(
                        TargetDependencyIssue.CODE_INVALID_SCOPE,
                        "idMappingOutput",
                        "newKeyExpr",
                        null,
                        null,
                        "跨表 ID 映射 newKeyExpr 中禁止引用 $tgt.：$tgt. 仅可在目标表字段映射公式中引用同表目标字段"));
            }
        }
        if (dsl.getTargets() != null) {
            for (MappingJobDsl.TargetTableSpec ts : dsl.getTargets()) {
                TargetDependencyResult tr = validateTargetDependencies(ts);
                if (tr.hasDependencies()) {
                    anyHasDeps = true;
                }
                if (!tr.getIssues().isEmpty()) {
                    allIssues.addAll(tr.getIssues());
                }
            }
        }
        return new TargetDependencyResult(allIssues.isEmpty(), anyHasDeps, null, allIssues);
    }

    private enum FieldMode {
        DIRECT, CONST, DICT, EXPR
    }

    private enum FastExprKind {
        NONE,
        SNOWFLAKE,
        UUID,
        UUID32,
        UUID7,
        UUID7_32,
        NOW,
        SEQ_NEXT,
        TABLE_SEQ,
        ID_LOOKUP,
        TRIM_COL,
        CTX_VAR,
        CTX_PROP,
        COL_REF,
        PUSHED_JOIN_ROW,
        PUSHED_JOIN_SCALAR,
        PUSHED_JOIN_PROP,
        TGT_COL_REF,
        TGT_DICT,
        TGT_DECODE,
        TGT_RULE_CHAIN,
        AVIATOR
    }

    private enum ValueProducerKind {
        CONST,
        TGT_COL,
        SRC_COL,
        CTX_VAR,
        AVIATOR_EXPR
    }

    private static final class CompiledValueProducer {
        final ValueProducerKind kind;
        final Object constVal;
        final int slot;
        final Expression aviatorExpr;
        final boolean usesTargetRowInAviator;

        private CompiledValueProducer(ValueProducerKind kind,
                                      Object constVal,
                                      int slot,
                                      Expression aviatorExpr,
                                      boolean usesTargetRowInAviator) {
            this.kind = kind;
            this.constVal = constVal;
            this.slot = slot;
            this.aviatorExpr = aviatorExpr;
            this.usesTargetRowInAviator = usesTargetRowInAviator;
        }

        static CompiledValueProducer constant(Object val) {
            return new CompiledValueProducer(ValueProducerKind.CONST, val, -1, null, false);
        }

        static CompiledValueProducer tgtCol(int tgtSlot) {
            return new CompiledValueProducer(ValueProducerKind.TGT_COL, null, tgtSlot, null, false);
        }

        static CompiledValueProducer srcCol(int srcIdx) {
            return new CompiledValueProducer(ValueProducerKind.SRC_COL, null, srcIdx, null, false);
        }

        static CompiledValueProducer ctxVar(int ctxSlot) {
            return new CompiledValueProducer(ValueProducerKind.CTX_VAR, null, ctxSlot, null, false);
        }

        static CompiledValueProducer aviator(Expression expr, boolean usesTargetRow) {
            return new CompiledValueProducer(ValueProducerKind.AVIATOR_EXPR, null, -1, expr, usesTargetRow);
        }

        Object eval(RowData row, Object[] targetValues, ReusableRowEnv env) {
            switch (kind) {
                case CONST:
                    return constVal;
                case TGT_COL:
                    return (targetValues != null && slot >= 0 && slot < targetValues.length) ? targetValues[slot] : null;
                case SRC_COL:
                    return (row != null && slot >= 0) ? row.get(slot) : null;
                case CTX_VAR:
                    return env != null ? env.getCtxSlot(slot) : null;
                case AVIATOR_EXPR:
                default:
                    return aviatorExpr != null ? aviatorExpr.execute(env) : null;
            }
        }
    }

    /**
     * Pre-compiled value set matching {@link #valuesEqualTolerant(Object, Object)} semantics with
     * flat arrays for &lt;= 4 items and O(1) pre-hashed sets for &gt; 4 items.
     */
    private static final class CompiledTolerantSet {
        final boolean useHash;
        final boolean hasNull;
        final boolean hasNumericKey;

        // Flat array path (<= 4 candidates)
        final String[] strKeys;
        final BigDecimal[] numKeys;
        final boolean[] keyIsNum;

        // Hash set path (> 4 candidates)
        final Set<String> exactStrSet;
        final Set<String> numericOnlySet;
        final Set<String> anyNumericSet;

        CompiledTolerantSet(List<Object> candidates) {
            int n = candidates.size();
            boolean sawNull = false;
            boolean sawNum = false;
            for (int i = 0; i < n; i++) {
                Object c = candidates.get(i);
                if (c == null) {
                    sawNull = true;
                } else if (c instanceof Number) {
                    sawNum = true;
                }
            }
            this.hasNull = sawNull;
            this.hasNumericKey = sawNum;
            if (n <= 4) {
                this.useHash = false;
                this.strKeys = new String[n];
                this.numKeys = new BigDecimal[n];
                this.keyIsNum = new boolean[n];
                for (int i = 0; i < n; i++) {
                    Object c = candidates.get(i);
                    if (c == null) continue;
                    this.strKeys[i] = String.valueOf(c);
                    this.keyIsNum[i] = (c instanceof Number);
                    this.numKeys[i] = toBigDecimalSafe(c);
                }
                this.exactStrSet = null;
                this.numericOnlySet = null;
                this.anyNumericSet = null;
            } else {
                this.useHash = true;
                this.strKeys = null;
                this.numKeys = null;
                this.keyIsNum = null;
                Set<String> exact = new HashSet<String>(n * 2);
                Set<String> numOnly = sawNum ? new HashSet<String>(n * 2) : Collections.<String>emptySet();
                Set<String> anyNum = new HashSet<String>(n * 2);
                for (int i = 0; i < n; i++) {
                    Object c = candidates.get(i);
                    if (c == null) continue;
                    exact.add(String.valueOf(c));
                    BigDecimal bd = toBigDecimalSafe(c);
                    if (bd != null) {
                        String ck = canonicalNumKey(bd);
                        anyNum.add(ck);
                        if (c instanceof Number) {
                            numOnly.add(ck);
                        }
                    }
                }
                this.exactStrSet = exact;
                this.numericOnlySet = numOnly;
                this.anyNumericSet = anyNum;
            }
        }

        boolean contains(Object val) {
            if (val == null) {
                return hasNull;
            }
            if (!useHash) {
                if (val instanceof Number) {
                    BigDecimal valBd = toBigDecimalSafe(val);
                    if (valBd != null) {
                        for (int i = 0; i < numKeys.length; i++) {
                            if (numKeys[i] != null && valBd.compareTo(numKeys[i]) == 0) {
                                return true;
                            }
                        }
                        return false;
                    }
                    String s = String.valueOf(val);
                    for (int i = 0; i < strKeys.length; i++) {
                        if (strKeys[i] != null && s.equals(strKeys[i])) {
                            return true;
                        }
                    }
                    return false;
                }
                String s = (val instanceof String) ? (String) val : String.valueOf(val);
                for (int i = 0; i < strKeys.length; i++) {
                    if (strKeys[i] != null && s.equals(strKeys[i])) {
                        return true;
                    }
                }
                if (hasNumericKey) {
                    BigDecimal valBd = toBigDecimalFast(s);
                    if (valBd != null) {
                        for (int i = 0; i < numKeys.length; i++) {
                            if (keyIsNum[i] && numKeys[i] != null && valBd.compareTo(numKeys[i]) == 0) {
                                return true;
                            }
                        }
                    }
                }
                return false;
            }
            if (val instanceof Number) {
                BigDecimal valBd = toBigDecimalSafe(val);
                if (valBd != null) {
                    return anyNumericSet.contains(canonicalNumKey(valBd));
                }
                return exactStrSet.contains(String.valueOf(val));
            }
            String s = (val instanceof String) ? (String) val : String.valueOf(val);
            if (exactStrSet.contains(s)) {
                return true;
            }
            if (hasNumericKey) {
                BigDecimal valBd = toBigDecimalFast(s);
                if (valBd != null && numericOnlySet.contains(canonicalNumKey(valBd))) {
                    return true;
                }
            }
            return false;
        }
    }

    /**
     * Zero-Aviator compiled form of {@code decode($tgt.<COL>, k1, v1, ..., [elseVal])}.
     * Uses flat cache-friendly arrays for &lt;= 4 branches and O(1) pre-hashed maps for &gt; 4 branches,
     * preserving 100% parity with {@link #valuesEqualTolerant(Object, Object)} and declaration priority.
     */
    private static final class CompiledTargetDecode {
        final int tgtColSlot;
        final boolean useHash;
        final int nullBranchIdx;
        final boolean hasNumericBranchKeys;
        final CompiledValueProducer[] outputs;
        final CompiledValueProducer elseProducer;

        // Flat array path (<= 4 branches)
        final Object[] matchKeys;
        final String[] matchKeysStr;
        final BigDecimal[] matchKeysNum;
        final boolean[] matchKeyIsNum;

        // Pre-hashed O(1) lookup path (> 4 branches)
        final Map<String, Integer> exactStrMap;
        final Map<String, Integer> numericOnlyKeyMap;
        final Map<String, Integer> anyNumericKeyMap;

        CompiledTargetDecode(int tgtColSlot,
                             Object[] keys,
                             CompiledValueProducer[] outputs,
                             CompiledValueProducer elseProducer) {
            this.tgtColSlot = tgtColSlot;
            this.outputs = outputs;
            this.elseProducer = elseProducer;
            int n = keys.length;
            int firstNull = -1;
            boolean sawNum = false;
            for (int i = 0; i < n; i++) {
                if (keys[i] == null) {
                    if (firstNull < 0) firstNull = i;
                } else if (keys[i] instanceof Number) {
                    sawNum = true;
                }
            }
            this.nullBranchIdx = firstNull;
            this.hasNumericBranchKeys = sawNum;
            if (n <= 4) {
                this.useHash = false;
                this.matchKeys = keys;
                this.matchKeysStr = new String[n];
                this.matchKeysNum = new BigDecimal[n];
                this.matchKeyIsNum = new boolean[n];
                for (int i = 0; i < n; i++) {
                    Object k = keys[i];
                    if (k == null) continue;
                    this.matchKeysStr[i] = String.valueOf(k);
                    this.matchKeyIsNum[i] = (k instanceof Number);
                    this.matchKeysNum[i] = toBigDecimalSafe(k);
                }
                this.exactStrMap = null;
                this.numericOnlyKeyMap = null;
                this.anyNumericKeyMap = null;
            } else {
                this.useHash = true;
                this.matchKeys = null;
                this.matchKeysStr = null;
                this.matchKeysNum = null;
                this.matchKeyIsNum = null;
                Map<String, Integer> exact = new HashMap<String, Integer>(n * 2);
                Map<String, Integer> numOnly = sawNum ? new HashMap<String, Integer>(n * 2) : Collections.<String, Integer>emptyMap();
                Map<String, Integer> anyNum = new HashMap<String, Integer>(n * 2);
                for (int i = 0; i < n; i++) {
                    Object k = keys[i];
                    if (k == null) continue;
                    Integer idxBox = Integer.valueOf(i);
                    String ks = String.valueOf(k);
                    if (!exact.containsKey(ks)) {
                        exact.put(ks, idxBox);
                    }
                    BigDecimal bd = toBigDecimalSafe(k);
                    if (bd != null) {
                        String ck = canonicalNumKey(bd);
                        if (!anyNum.containsKey(ck)) {
                            anyNum.put(ck, idxBox);
                        }
                        if (k instanceof Number && !numOnly.containsKey(ck)) {
                            numOnly.put(ck, idxBox);
                        }
                    }
                }
                this.exactStrMap = exact;
                this.numericOnlyKeyMap = numOnly;
                this.anyNumericKeyMap = anyNum;
            }
        }

        Object eval(RowData row, Object[] targetValues, ReusableRowEnv env) {
            Object val = (targetValues != null && tgtColSlot >= 0 && tgtColSlot < targetValues.length)
                    ? targetValues[tgtColSlot] : null;
            if (val == null) {
                if (nullBranchIdx >= 0) {
                    return outputs[nullBranchIdx].eval(row, targetValues, env);
                }
                return elseProducer != null ? elseProducer.eval(row, targetValues, env) : null;
            }
            if (!useHash) {
                if (val instanceof Number) {
                    BigDecimal valBd = toBigDecimalSafe(val);
                    if (valBd != null) {
                        for (int i = 0; i < matchKeysNum.length; i++) {
                            if (matchKeysNum[i] != null && valBd.compareTo(matchKeysNum[i]) == 0) {
                                return outputs[i].eval(row, targetValues, env);
                            }
                        }
                    } else {
                        String valStr = String.valueOf(val);
                        for (int i = 0; i < matchKeysStr.length; i++) {
                            if (matchKeysStr[i] != null && valStr.equals(matchKeysStr[i])) {
                                return outputs[i].eval(row, targetValues, env);
                            }
                        }
                    }
                } else {
                    String valStr = (val instanceof String) ? (String) val : String.valueOf(val);
                    BigDecimal valBd = null;
                    boolean parsedBd = false;
                    for (int i = 0; i < matchKeys.length; i++) {
                        if (matchKeys[i] == null) continue;
                        if (matchKeysStr[i] != null && valStr.equals(matchKeysStr[i])) {
                            return outputs[i].eval(row, targetValues, env);
                        }
                        if (matchKeyIsNum[i] && matchKeysNum[i] != null) {
                            if (!parsedBd) {
                                valBd = toBigDecimalFast(valStr);
                                parsedBd = true;
                            }
                            if (valBd != null && valBd.compareTo(matchKeysNum[i]) == 0) {
                                return outputs[i].eval(row, targetValues, env);
                            }
                        }
                    }
                }
                return elseProducer != null ? elseProducer.eval(row, targetValues, env) : null;
            }

            // O(1) pre-hashed path (> 4 branches)
            if (val instanceof Number) {
                BigDecimal valBd = toBigDecimalSafe(val);
                Integer hit = (valBd != null)
                        ? anyNumericKeyMap.get(canonicalNumKey(valBd))
                        : exactStrMap.get(String.valueOf(val));
                if (hit != null) {
                    return outputs[hit.intValue()].eval(row, targetValues, env);
                }
                return elseProducer != null ? elseProducer.eval(row, targetValues, env) : null;
            }
            String valStr = (val instanceof String) ? (String) val : String.valueOf(val);
            Integer strIdx = exactStrMap.get(valStr);
            Integer bestIdx = strIdx;
            if (hasNumericBranchKeys) {
                BigDecimal valBd = toBigDecimalFast(valStr);
                if (valBd != null) {
                    Integer numIdx = numericOnlyKeyMap.get(canonicalNumKey(valBd));
                    if (numIdx != null && (bestIdx == null || numIdx.intValue() < bestIdx.intValue())) {
                        bestIdx = numIdx;
                    }
                }
            }
            if (bestIdx != null) {
                return outputs[bestIdx.intValue()].eval(row, targetValues, env);
            }
            return elseProducer != null ? elseProducer.eval(row, targetValues, env) : null;
        }
    }

    private enum RuleCondKind {
        IS_BLANK,
        IS_NOT_BLANK,
        IN_LIST,
        EQ_NIL,
        NEQ_NIL,
        STR_EQ,
        STR_NEQ,
        RAW_EQ,
        RAW_NEQ,
        DEC_EQ,
        DEC_NEQ,
        DEC_GT,
        DEC_GTE,
        DEC_LT,
        DEC_LTE,
        STR_CONTAINS,
        STR_STARTS_WITH,
        STR_ENDS_WITH
    }

    private static final byte RULE_NULL_FALSE = 0;
    private static final byte RULE_NULL_TRUE = 1;
    private static final byte RULE_NULL_AS_STR = 2;
    private static final byte RULE_NULL_FALSE_DECIMAL = 3;

    private static final class CompiledRuleBranch {
        final int tgtColSlot;
        final RuleCondKind condKind;
        final String strConst;
        final Object rawConst;
        final BigDecimal numConst;
        final CompiledTolerantSet tolerantSet;
        final byte nullBehavior;
        final CompiledValueProducer output;

        CompiledRuleBranch(int tgtColSlot,
                           RuleCondKind condKind,
                           String strConst,
                           Object rawConst,
                           BigDecimal numConst,
                           CompiledTolerantSet tolerantSet,
                           byte nullBehavior,
                           CompiledValueProducer output) {
            this.tgtColSlot = tgtColSlot;
            this.condKind = condKind;
            this.strConst = strConst;
            this.rawConst = rawConst;
            this.numConst = numConst;
            this.tolerantSet = tolerantSet;
            this.nullBehavior = nullBehavior;
            this.output = output;
        }

        boolean matches(Object[] targetValues) {
            Object val = (targetValues != null && tgtColSlot >= 0 && tgtColSlot < targetValues.length)
                    ? targetValues[tgtColSlot] : null;
            switch (condKind) {
                case IS_BLANK:
                    return isBlankValue(val);
                case IS_NOT_BLANK:
                    return !isBlankValue(val);
                case IN_LIST:
                    return tolerantSet.contains(val);
                case EQ_NIL:
                    return val == null;
                case NEQ_NIL:
                    return val != null;
                case STR_EQ: {
                    if (val == null) {
                        return nullBehavior == RULE_NULL_AS_STR && "null".equals(strConst);
                    }
                    String s = (val instanceof String) ? (String) val : String.valueOf(val);
                    return s.equals(strConst);
                }
                case STR_NEQ: {
                    if (val == null) {
                        if (nullBehavior == RULE_NULL_TRUE) return true;
                        if (nullBehavior == RULE_NULL_FALSE) return false;
                        return !"null".equals(strConst);
                    }
                    String s = (val instanceof String) ? (String) val : String.valueOf(val);
                    return !s.equals(strConst);
                }
                case RAW_EQ:
                    return aviatorStrictEquals(val, rawConst, numConst);
                case RAW_NEQ:
                    if (val == null) {
                        return nullBehavior != RULE_NULL_FALSE && rawConst != null;
                    }
                    return !aviatorStrictEquals(val, rawConst, numConst);
                case DEC_EQ: {
                    if (val == null) return false;
                    BigDecimal bd = toBigDecimalSafe(val);
                    return bd != null && bd.compareTo(numConst) == 0;
                }
                case DEC_NEQ: {
                    if (val == null) {
                        return nullBehavior == RULE_NULL_TRUE;
                    }
                    BigDecimal bd = toBigDecimalSafe(val);
                    if (bd == null) {
                        return nullBehavior != RULE_NULL_FALSE_DECIMAL;
                    }
                    return bd.compareTo(numConst) != 0;
                }
                case DEC_GT: {
                    if (val == null) return false;
                    BigDecimal bd = toBigDecimalSafe(val);
                    return bd != null && bd.compareTo(numConst) > 0;
                }
                case DEC_GTE: {
                    if (val == null) return false;
                    BigDecimal bd = toBigDecimalSafe(val);
                    return bd != null && bd.compareTo(numConst) >= 0;
                }
                case DEC_LT: {
                    if (val == null) return false;
                    BigDecimal bd = toBigDecimalSafe(val);
                    return bd != null && bd.compareTo(numConst) < 0;
                }
                case DEC_LTE: {
                    if (val == null) return false;
                    BigDecimal bd = toBigDecimalSafe(val);
                    return bd != null && bd.compareTo(numConst) <= 0;
                }
                case STR_CONTAINS: {
                    if (val == null) {
                        return nullBehavior == RULE_NULL_AS_STR && "null".contains(strConst);
                    }
                    String s = (val instanceof String) ? (String) val : String.valueOf(val);
                    return s.contains(strConst);
                }
                case STR_STARTS_WITH: {
                    if (val == null) {
                        return nullBehavior == RULE_NULL_AS_STR && "null".startsWith(strConst);
                    }
                    String s = (val instanceof String) ? (String) val : String.valueOf(val);
                    return s.startsWith(strConst);
                }
                case STR_ENDS_WITH: {
                    if (val == null) {
                        return nullBehavior == RULE_NULL_AS_STR && "null".endsWith(strConst);
                    }
                    String s = (val instanceof String) ? (String) val : String.valueOf(val);
                    return s.endsWith(strConst);
                }
                default:
                    return false;
            }
        }
    }

    private static boolean aviatorStrictEquals(Object val, Object lit, BigDecimal litNum) {
        if (val == lit) return true;
        if (val == null || lit == null) return false;
        if (lit instanceof String) {
            return (val instanceof String) && lit.equals(val);
        }
        if (lit instanceof Number) {
            if (!(val instanceof Number)) return false;
            BigDecimal vbd = toBigDecimalSafe(val);
            return vbd != null && litNum != null && vbd.compareTo(litNum) == 0;
        }
        if (lit instanceof Boolean) {
            return (val instanceof Boolean) && lit.equals(val);
        }
        return lit.equals(val);
    }

    /**
     * Zero-Aviator compiled form of nested ternary chains testing {@code $tgt.<COL>} conditions.
     */
    private static final class CompiledTargetRuleChain {
        final CompiledRuleBranch[] branches;
        final CompiledValueProducer elseProducer;
        final boolean usesAviator;
        final boolean usesTargetRowInAviator;

        CompiledTargetRuleChain(CompiledRuleBranch[] branches, CompiledValueProducer elseProducer) {
            this.branches = branches;
            this.elseProducer = elseProducer;
            boolean anyAviator = false;
            boolean anyTgtInAviator = false;
            for (int i = 0; i < branches.length; i++) {
                CompiledValueProducer p = branches[i].output;
                if (p != null && p.kind == ValueProducerKind.AVIATOR_EXPR) {
                    anyAviator = true;
                    if (p.usesTargetRowInAviator) {
                        anyTgtInAviator = true;
                    }
                }
            }
            if (elseProducer != null && elseProducer.kind == ValueProducerKind.AVIATOR_EXPR) {
                anyAviator = true;
                if (elseProducer.usesTargetRowInAviator) {
                    anyTgtInAviator = true;
                }
            }
            this.usesAviator = anyAviator;
            this.usesTargetRowInAviator = anyTgtInAviator;
        }

        Object eval(RowData row, Object[] targetValues, ReusableRowEnv env) {
            for (int i = 0; i < branches.length; i++) {
                if (branches[i].matches(targetValues)) {
                    return branches[i].output.eval(row, targetValues, env);
                }
            }
            return elseProducer != null ? elseProducer.eval(row, targetValues, env) : null;
        }
    }

    private enum FallbackMode {
        NONE,
        TERNARY_NIL,
        COALESCE,
        IF_NULL,
        IF_BLANK
    }

    private static final class PushedLookupKey {
        final boolean rowMode;
        final String trimmedSql;
        final List<String> normalizedArgs;

        PushedLookupKey(boolean rowMode, String trimmedSql, List<String> normalizedArgs) {
            this.rowMode = rowMode;
            this.trimmedSql = trimmedSql;
            this.normalizedArgs = normalizedArgs;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof PushedLookupKey)) return false;
            PushedLookupKey other = (PushedLookupKey) o;
            return rowMode == other.rowMode
                    && trimmedSql.equals(other.trimmedSql)
                    && normalizedArgs.equals(other.normalizedArgs);
        }

        @Override
        public int hashCode() {
            int h = rowMode ? 1231 : 1237;
            h = 31 * h + trimmedSql.hashCode();
            h = 31 * h + normalizedArgs.hashCode();
            return h;
        }
    }

    private static final class ResolvedPushedLookup {
        final boolean rowMode;
        final int presenceColIdx;
        final String[] outputColNames;
        final int[] outputColIndices;
        final Map<String, Integer> colLowerToSourceIdx;
        final int scalarColIdx;
        final int[] defaultGuardColIndices;

        ResolvedPushedLookup(boolean rowMode,
                             int presenceColIdx,
                             String[] outputColNames,
                             int[] outputColIndices,
                             Map<String, Integer> colLowerToSourceIdx,
                             int scalarColIdx,
                             int[] defaultGuardColIndices) {
            this.rowMode = rowMode;
            this.presenceColIdx = presenceColIdx;
            this.outputColNames = outputColNames;
            this.outputColIndices = outputColIndices;
            this.colLowerToSourceIdx = colLowerToSourceIdx;
            this.scalarColIdx = scalarColIdx;
            this.defaultGuardColIndices = defaultGuardColIndices;
        }

        ResolvedPushedLookup withGuardCols(int[] guardCols) {
            return new ResolvedPushedLookup(rowMode, presenceColIdx, outputColNames, outputColIndices,
                    colLowerToSourceIdx, scalarColIdx, guardCols);
        }
    }

    private static final class CompiledExpr {
        final FastExprKind kind;
        final String arg1;
        final String propCol;
        final int sourceColIdx;
        final int ctxVarSlot;
        final int tgtColSlot;
        final boolean hasPadWidth;
        final int padWidth;
        final boolean trimArg;
        final FallbackMode fallbackMode;
        final Object defaultVal;
        final CompiledValueProducer defaultProducer;
        final ResolvedPushedLookup pushedLookup;
        final int[] guardColIndices;
        final CompiledTargetDecode tgtDecode;
        final CompiledTargetRuleChain tgtRuleChain;
        final Expression aviatorExpr;
        final boolean usesTargetRowInAviator;
        final String rawExpr;

        CompiledExpr(FastExprKind kind, String arg1, int sourceColIdx, int ctxVarSlot, Expression aviatorExpr) {
            this(kind, arg1, null, sourceColIdx, ctxVarSlot, -1, false, 0, false,
                    FallbackMode.NONE, null, null, null, null, null, null, aviatorExpr, false, null);
        }

        CompiledExpr(FastExprKind kind,
                     String arg1,
                     String propCol,
                     int sourceColIdx,
                     int ctxVarSlot,
                     boolean hasPadWidth,
                     int padWidth,
                     boolean trimArg,
                     FallbackMode fallbackMode,
                     Object defaultVal,
                     ResolvedPushedLookup pushedLookup,
                     int[] guardColIndices,
                     Expression aviatorExpr,
                     String rawExpr) {
            this(kind, arg1, propCol, sourceColIdx, ctxVarSlot, -1, hasPadWidth, padWidth, trimArg,
                    fallbackMode, defaultVal, null, pushedLookup, guardColIndices, null, null, aviatorExpr, false, rawExpr);
        }

        CompiledExpr(FastExprKind kind,
                     String arg1,
                     String propCol,
                     int sourceColIdx,
                     int ctxVarSlot,
                     int tgtColSlot,
                     boolean hasPadWidth,
                     int padWidth,
                     boolean trimArg,
                     FallbackMode fallbackMode,
                     Object defaultVal,
                     CompiledValueProducer defaultProducer,
                     ResolvedPushedLookup pushedLookup,
                     int[] guardColIndices,
                     CompiledTargetDecode tgtDecode,
                     CompiledTargetRuleChain tgtRuleChain,
                     Expression aviatorExpr,
                     boolean usesTargetRowInAviator,
                     String rawExpr) {
            this.kind = kind;
            this.arg1 = arg1;
            this.propCol = propCol;
            this.sourceColIdx = sourceColIdx;
            this.ctxVarSlot = ctxVarSlot;
            this.tgtColSlot = tgtColSlot;
            this.hasPadWidth = hasPadWidth;
            this.padWidth = padWidth;
            this.trimArg = trimArg;
            this.fallbackMode = fallbackMode != null ? fallbackMode : FallbackMode.NONE;
            this.defaultVal = defaultVal;
            this.defaultProducer = defaultProducer;
            this.pushedLookup = pushedLookup;
            this.guardColIndices = guardColIndices;
            this.tgtDecode = tgtDecode;
            this.tgtRuleChain = tgtRuleChain;
            this.aviatorExpr = aviatorExpr;
            this.usesTargetRowInAviator = usesTargetRowInAviator;
            this.rawExpr = rawExpr;
        }

        boolean needsAviatorEnv() {
            return kind == FastExprKind.AVIATOR
                    || (kind == FastExprKind.TGT_RULE_CHAIN && tgtRuleChain != null && tgtRuleChain.usesAviator);
        }

        boolean usesTargetRowInAviator() {
            return usesTargetRowInAviator
                    || (kind == FastExprKind.TGT_RULE_CHAIN && tgtRuleChain != null && tgtRuleChain.usesTargetRowInAviator);
        }
    }

    private enum TransformKind {
        TRIM, UPPER, LOWER, STRIP_NUL, REMOVE_NEWLINE, EMPTY_TO_NULL,
        MASK_PHONE, MASK_IDCARD, TO_INT, TO_LONG, TO_DECIMAL,
        YUAN_TO_FEN, FEN_TO_YUAN, STRIP_TRAILING_ZERO, ZERO_TO_NULL, FORMAT_DATE,
        NULL_TO_EMPTY, NULL_TO_SPACE, NULL_TO_ZERO, NULL_TO_DEFAULT, NOOP
    }

    private static final class CompiledTransformOp {
        final TransformKind kind;
        final boolean hasScaleArg;
        final int scaleArg;
        final DateTimeFormatter dateFmt;

        CompiledTransformOp(TransformKind kind, boolean hasScaleArg, int scaleArg, DateTimeFormatter dateFmt) {
            this.kind = kind;
            this.hasScaleArg = hasScaleArg;
            this.scaleArg = scaleArg;
            this.dateFmt = dateFmt;
        }
    }

    private static final class CompiledContextVar {
        final String name;
        final String rawExpr;
        final CompiledExpr expr;
        boolean skipEval;

        CompiledContextVar(String name, String rawExpr, CompiledExpr expr) {
            this.name = name;
            this.rawExpr = rawExpr;
            this.expr = expr;
        }
    }

    private static final class CompiledFieldPlan {
        final String targetCol;
        final String rawExpr;
        final FieldMode mode;
        final int sourceColIdx;
        final String sourceCol;
        final String constVal;
        final String dictCode;
        final String defaultVal;
        final boolean hasDefaultVal;
        final CompiledExpr expr;
        final CompiledTransformOp[] normalOps;
        final CompiledTransformOp[] fallbackOps;
        final ColumnMeta targetColMeta;
        final ConvertOptions convertOptions;

        CompiledFieldPlan(String targetCol, String rawExpr, FieldMode mode, int sourceColIdx, String sourceCol,
                          String constVal, String dictCode, String defaultVal, CompiledExpr expr,
                          CompiledTransformOp[] normalOps, CompiledTransformOp[] fallbackOps,
                          ColumnMeta targetColMeta, ConvertOptions convertOptions) {
            String resolvedCol = (targetCol != null && !targetCol.isEmpty())
                    ? targetCol
                    : (targetColMeta != null && targetColMeta.getName() != null ? targetColMeta.getName() : "");
            this.targetCol = resolvedCol;
            this.rawExpr = rawExpr;
            this.mode = mode;
            this.sourceColIdx = sourceColIdx;
            this.sourceCol = sourceCol;
            this.constVal = constVal;
            this.dictCode = dictCode;
            this.defaultVal = defaultVal;
            this.hasDefaultVal = defaultVal != null && !defaultVal.isEmpty();
            this.expr = expr;
            this.normalOps = normalOps;
            this.fallbackOps = fallbackOps;
            this.targetColMeta = targetColMeta;
            this.convertOptions = convertOptions;
        }
    }

    private static final class CompiledTargetPlan {
        final String targetKey;
        final String tableName;
        final String rawRouteCondition;
        final CompiledExpr routeCondition;
        final MappingJobDsl.RowExplodeSpec rowExplode;
        final boolean explodeEnabled;
        final String explodeItemAlias;
        final CompiledFieldPlan[] fields;
        final int[] evalOrder;
        final Map<String, Integer> targetColIndex;
        final boolean usesTargetRowInAviator;
        final boolean enableClientNotNullPrecheck;

        CompiledTargetPlan(String targetKey, String tableName, String rawRouteCondition, CompiledExpr routeCondition,
                           MappingJobDsl.RowExplodeSpec rowExplode, CompiledFieldPlan[] fields,
                           int[] evalOrder, Map<String, Integer> targetColIndex, boolean usesTargetRowInAviator,
                           boolean enableClientNotNullPrecheck) {
            this.targetKey = targetKey;
            this.tableName = tableName;
            this.rawRouteCondition = rawRouteCondition;
            this.routeCondition = routeCondition;
            this.rowExplode = rowExplode;
            this.explodeEnabled = rowExplode != null && rowExplode.isEnabled();
            String alias = this.explodeEnabled ? rowExplode.getItemAlias() : null;
            this.explodeItemAlias = (alias != null && !alias.isEmpty()) ? alias : "item";
            this.fields = fields;
            this.evalOrder = evalOrder;
            this.targetColIndex = targetColIndex;
            this.usesTargetRowInAviator = usesTargetRowInAviator;
            this.enableClientNotNullPrecheck = enableClientNotNullPrecheck;
        }
    }

    private static final class EnvLayout {
        final Map<String, Integer> rootColIndex;
        final Map<String, Map<String, Integer>> aliasColIndexes;

        EnvLayout(RowSchema schema) {
            Map<String, Integer> root = new HashMap<String, Integer>(schema != null ? schema.size() * 4 : 16);
            Map<String, Map<String, Integer>> aliases = new HashMap<String, Map<String, Integer>>();
            if (schema != null) {
                for (int i = 0; i < schema.size(); i++) {
                    String fullName = schema.getColumnNames().get(i);
                    int dot = fullName.indexOf('.');
                    if (dot > 0 && dot < fullName.length() - 1) {
                        String alias = fullName.substring(0, dot);
                        String col = fullName.substring(dot + 1);
                        Map<String, Integer> bucket = aliases.computeIfAbsent(alias, k -> new HashMap<String, Integer>());
                        bucket.put(col, i);
                        bucket.put(col.toUpperCase(), i);
                        bucket.put(col.toLowerCase(), i);
                        if (!root.containsKey(col)) root.put(col, i);
                        if (!root.containsKey(col.toUpperCase())) root.put(col.toUpperCase(), i);
                        if (!root.containsKey(col.toLowerCase())) root.put(col.toLowerCase(), i);
                    } else {
                        root.put(fullName, i);
                        root.put(fullName.toUpperCase(), i);
                        root.put(fullName.toLowerCase(), i);
                    }
                }
            }
            this.rootColIndex = root;
            this.aliasColIndexes = aliases;
        }
    }

    /**
     * Zero-allocation per-row Aviator environment map reused across rows within a single worker thread.
     */
    public static final class ReusableRowEnv extends AbstractMap<String, Object> {
        private final EnvLayout layout;
        private final boolean populateAviatorMap;
        private final Map<String, Map<String, Object>> aliasViews;
        private final Map<String, Object> ctxVars;
        private final Object[] ctxSlots;
        private final TargetRowView targetRowView = new TargetRowView();
        private Map<String, Integer> currentTargetColIndex;
        private Object[] currentTargetValues;
        private Map<String, Object> extras;
        private RowData currentRow;
        private TransformContext currentCtx;
        private String explodeAlias;
        private Object explodeItem;
        private Integer explodeIdx;
        private String explodeCol;

        ReusableRowEnv(EnvLayout layout, int ctxSlotCount) {
            this.layout = layout;
            this.populateAviatorMap = (layout != null);
            this.ctxVars = this.populateAviatorMap
                    ? new LinkedHashMap<String, Object>()
                    : Collections.<String, Object>emptyMap();
            this.ctxSlots = ctxSlotCount > 0 ? new Object[ctxSlotCount] : null;
            if (layout != null && !layout.aliasColIndexes.isEmpty()) {
                Map<String, Map<String, Object>> views = new HashMap<String, Map<String, Object>>(layout.aliasColIndexes.size() * 2);
                for (Map.Entry<String, Map<String, Integer>> e : layout.aliasColIndexes.entrySet()) {
                    views.put(e.getKey(), new AliasRowView(e.getValue()));
                }
                this.aliasViews = views;
            } else {
                this.aliasViews = Collections.emptyMap();
            }
        }

        void reset(RowData row, TransformContext ctx) {
            this.currentRow = row;
            this.currentCtx = ctx;
            this.currentTargetColIndex = null;
            this.currentTargetValues = null;
            if (this.ctxSlots != null) {
                Arrays.fill(this.ctxSlots, null);
            }
            if (this.populateAviatorMap) {
                if (!this.ctxVars.isEmpty()) {
                    this.ctxVars.clear();
                }
                if (this.extras != null && !this.extras.isEmpty()) {
                    this.extras.clear();
                }
                this.explodeAlias = null;
                this.explodeItem = null;
                this.explodeIdx = null;
                this.explodeCol = null;
            }
        }

        void bindTargetRow(Map<String, Integer> targetColIndex, Object[] targetValues) {
            this.currentTargetColIndex = targetColIndex;
            this.currentTargetValues = targetValues;
        }

        void clearTargetRow() {
            this.currentTargetColIndex = null;
            this.currentTargetValues = null;
        }

        void setExplodeItem(String alias, Object item) {
            this.explodeAlias = alias;
            this.explodeItem = item;
            this.explodeIdx = null;
            this.explodeCol = null;
        }

        void setExplodeItem(String alias, Object item, int idx, String sourceCol) {
            this.explodeAlias = alias;
            this.explodeItem = item;
            this.explodeIdx = Integer.valueOf(idx);
            this.explodeCol = sourceCol;
        }

        void clearExplodeItem() {
            this.explodeAlias = null;
            this.explodeItem = null;
            this.explodeIdx = null;
            this.explodeCol = null;
        }

        void putCtxVar(int slot, String name, Object val) {
            if (ctxSlots != null && slot >= 0 && slot < ctxSlots.length) {
                ctxSlots[slot] = val;
            }
            if (populateAviatorMap) {
                ctxVars.put(name, val);
            }
        }

        Object getCtxSlot(int slot) {
            return (ctxSlots != null && slot >= 0 && slot < ctxSlots.length) ? ctxSlots[slot] : null;
        }

        @Override
        public Object get(Object key) {
            if (!(key instanceof String)) {
                return null;
            }
            String k = (String) key;
            if ("$ctx".equals(k)) return ctxVars;
            if ("$tgt".equals(k)) return currentTargetValues != null ? targetRowView : null;
            if ("$explodeIdx".equals(k)) return explodeIdx;
            if ("$explodeCol".equals(k)) return explodeCol;
            if (explodeAlias != null && explodeAlias.equals(k)) return explodeItem;
            if (extras != null && extras.containsKey(k)) return extras.get(k);
            if ("__seq".equals(k)) return currentCtx != null ? currentCtx.getSequenceView() : null;
            if ("__tableSeq".equals(k)) return currentCtx != null ? currentCtx.getTableSequenceProvider() : null;
            if ("__dicts".equals(k)) return currentCtx != null ? currentCtx.getDicts() : null;
            if ("__idMapStore".equals(k)) return currentCtx != null ? currentCtx.getIdMapStore() : null;
            if ("__targetLookup".equals(k)) return currentCtx != null ? currentCtx.getTargetLookup() : null;
            if ("__sourceLookup".equals(k)) return currentCtx != null ? currentCtx.getSourceLookup() : null;
            Map<String, Object> aliasView = aliasViews.get(k);
            if (aliasView != null) {
                return aliasView;
            }
            if (layout != null && currentRow != null) {
                Integer idx = layout.rootColIndex.get(k);
                if (idx != null) {
                    return currentRow.get(idx.intValue());
                }
            }
            return null;
        }

        @Override
        public boolean containsKey(Object key) {
            if (!(key instanceof String)) {
                return false;
            }
            String k = (String) key;
            if ("$ctx".equals(k) || "__seq".equals(k) || "__tableSeq".equals(k) || "__dicts".equals(k)
                    || "__idMapStore".equals(k) || "__targetLookup".equals(k)
                    || "__sourceLookup".equals(k)) {
                return true;
            }
            if ("$tgt".equals(k)) return currentTargetValues != null;
            if ("$explodeIdx".equals(k)) return explodeIdx != null;
            if ("$explodeCol".equals(k)) return explodeCol != null;
            if (explodeAlias != null && explodeAlias.equals(k)) return true;
            if (extras != null && extras.containsKey(k)) return true;
            if (aliasViews.containsKey(k)) return true;
            return layout != null && layout.rootColIndex.containsKey(k);
        }

        @Override
        public Object put(String key, Object value) {
            if (explodeAlias != null && explodeAlias.equals(key)) {
                Object prev = explodeItem;
                explodeItem = value;
                return prev;
            }
            if (extras == null) {
                extras = new HashMap<String, Object>(4);
            }
            return extras.put(key, value);
        }

        @Override
        public Set<Entry<String, Object>> entrySet() {
            Map<String, Object> snapshot = new LinkedHashMap<String, Object>();
            if (layout != null && currentRow != null) {
                for (Map.Entry<String, Integer> e : layout.rootColIndex.entrySet()) {
                    snapshot.put(e.getKey(), currentRow.get(e.getValue().intValue()));
                }
            }
            snapshot.putAll(aliasViews);
            snapshot.put("$ctx", ctxVars);
            if (currentTargetValues != null) snapshot.put("$tgt", targetRowView);
            if (explodeAlias != null) snapshot.put(explodeAlias, explodeItem);
            if (explodeIdx != null) snapshot.put("$explodeIdx", explodeIdx);
            if (explodeCol != null) snapshot.put("$explodeCol", explodeCol);
            if (extras != null) snapshot.putAll(extras);
            return snapshot.entrySet();
        }

        private final class AliasRowView extends AbstractMap<String, Object> {
            private final Map<String, Integer> colIndex;

            AliasRowView(Map<String, Integer> colIndex) {
                this.colIndex = colIndex;
            }

            @Override
            public Object get(Object key) {
                if (currentRow == null) return null;
                Integer idx = colIndex.get(key);
                return idx != null ? currentRow.get(idx.intValue()) : null;
            }

            @Override
            public boolean containsKey(Object key) {
                return colIndex.containsKey(key);
            }

            @Override
            public Set<Entry<String, Object>> entrySet() {
                Map<String, Object> m = new LinkedHashMap<String, Object>();
                if (currentRow != null) {
                    for (Map.Entry<String, Integer> e : colIndex.entrySet()) {
                        m.put(e.getKey(), currentRow.get(e.getValue().intValue()));
                    }
                }
                return m.entrySet();
            }
        }

        private final class TargetRowView extends AbstractMap<String, Object> {
            @Override
            public Object get(Object key) {
                if (currentTargetValues == null || currentTargetColIndex == null || !(key instanceof String)) {
                    return null;
                }
                String k = (String) key;
                Integer idx = currentTargetColIndex.get(k);
                if (idx == null) {
                    idx = currentTargetColIndex.get(k.toLowerCase(Locale.ROOT));
                }
                if (idx == null) {
                    return null;
                }
                int i = idx.intValue();
                return (i >= 0 && i < currentTargetValues.length) ? currentTargetValues[i] : null;
            }

            @Override
            public boolean containsKey(Object key) {
                if (currentTargetColIndex == null || !(key instanceof String)) {
                    return false;
                }
                String k = (String) key;
                return currentTargetColIndex.containsKey(k)
                        || currentTargetColIndex.containsKey(k.toLowerCase(Locale.ROOT));
            }

            @Override
            public Set<Entry<String, Object>> entrySet() {
                Map<String, Object> m = new LinkedHashMap<String, Object>();
                if (currentTargetValues != null && currentTargetColIndex != null) {
                    for (Map.Entry<String, Integer> e : currentTargetColIndex.entrySet()) {
                        int idx = e.getValue().intValue();
                        if (idx >= 0 && idx < currentTargetValues.length) {
                            m.put(e.getKey(), currentTargetValues[idx]);
                        }
                    }
                }
                return m.entrySet();
            }
        }
    }

    public static final class PreparedTransformPlan {
        final boolean needsAviatorEnv;
        final boolean hasActiveContextVars;
        final boolean stripNul;
        final CompiledContextVar[] contextVars;
        final boolean idMapEnabled;
        final String idMapDomain;
        final String rawIdMapOldKeyExpr;
        final String rawIdMapNewKeyExpr;
        final CompiledExpr idMapOldKeyExpr;
        final CompiledExpr idMapNewKeyExpr;
        final CompiledTargetPlan[] targets;
        final EnvLayout envLayout;

        PreparedTransformPlan(boolean needsAviatorEnv, boolean hasActiveContextVars, boolean stripNul,
                              CompiledContextVar[] contextVars,
                              boolean idMapEnabled, String idMapDomain,
                              String rawIdMapOldKeyExpr, String rawIdMapNewKeyExpr,
                              CompiledExpr idMapOldKeyExpr, CompiledExpr idMapNewKeyExpr,
                              CompiledTargetPlan[] targets, EnvLayout envLayout) {
            this.needsAviatorEnv = needsAviatorEnv;
            this.hasActiveContextVars = hasActiveContextVars;
            this.stripNul = stripNul;
            this.contextVars = contextVars;
            this.idMapEnabled = idMapEnabled;
            this.idMapDomain = idMapDomain;
            this.rawIdMapOldKeyExpr = rawIdMapOldKeyExpr;
            this.rawIdMapNewKeyExpr = rawIdMapNewKeyExpr;
            this.idMapOldKeyExpr = idMapOldKeyExpr;
            this.idMapNewKeyExpr = idMapNewKeyExpr;
            this.targets = targets;
            this.envLayout = envLayout;
        }

        public ReusableRowEnv newReusableEnv() {
            if (!needsAviatorEnv && !hasActiveContextVars) {
                return null;
            }
            return new ReusableRowEnv(needsAviatorEnv ? envLayout : null, contextVars.length);
        }

        public boolean usesAviatorEnv() {
            return needsAviatorEnv;
        }
    }

    public PreparedTransformPlan preparePlan(
            RowSchema sourceSchema,
            MappingJobDsl dsl,
            Map<String, List<ColumnMeta>> targetColMetasByTargetId) {
        return preparePlan(sourceSchema, dsl, targetColMetasByTargetId, true, null);
    }

    public PreparedTransformPlan preparePlan(
            RowSchema sourceSchema,
            MappingJobDsl dsl,
            Map<String, List<ColumnMeta>> targetColMetasByTargetId,
            boolean enableClientNotNullPrecheck) {
        return preparePlan(sourceSchema, dsl, targetColMetasByTargetId, enableClientNotNullPrecheck, null);
    }

    public PreparedTransformPlan preparePlan(
            RowSchema sourceSchema,
            MappingJobDsl dsl,
            Map<String, List<ColumnMeta>> targetColMetasByTargetId,
            boolean enableClientNotNullPrecheck,
            List<PushedSourceLookupSpec> pushedSourceLookups) {
        boolean stripNul = dsl.getRuntimePolicy() == null || dsl.getRuntimePolicy().isStripNul();
        boolean needsAviatorEnv = false;

        Map<PushedLookupKey, ResolvedPushedLookup> pushedIndex = null;
        Map<String, ResolvedPushedLookup> pushedByExprKey = null;
        if (pushedSourceLookups != null && !pushedSourceLookups.isEmpty() && sourceSchema != null) {
            pushedIndex = new HashMap<PushedLookupKey, ResolvedPushedLookup>(pushedSourceLookups.size() * 2);
            pushedByExprKey = new HashMap<String, ResolvedPushedLookup>(pushedSourceLookups.size() * 2);
            for (PushedSourceLookupSpec spec : pushedSourceLookups) {
                ResolvedPushedLookup resolved = resolvePushedLookupSpec(spec, sourceSchema);
                if (resolved == null) {
                    continue;
                }
                if (spec.getTrimmedSql() != null && !spec.getTrimmedSql().isEmpty()) {
                    PushedLookupKey key = new PushedLookupKey(
                            spec.isRowMode(),
                            spec.getTrimmedSql(),
                            normalizePushedArgs(spec.getTrimmedArgExprs()));
                    pushedIndex.put(key, resolved);
                }
                if (spec.getExpressionKey() != null && !spec.getExpressionKey().isEmpty()) {
                    pushedByExprKey.put(spec.getExpressionKey(), resolved);
                }
            }
        }

        Map<String, Integer> ctxVarSlots = new HashMap<String, Integer>();
        Map<Integer, ResolvedPushedLookup> pushedRowByCtxSlot = new HashMap<Integer, ResolvedPushedLookup>();
        List<MappingJobDsl.ContextVarSpec> rawCtxVars = dsl.getContextVars();
        CompiledContextVar[] compiledCtxVars;
        if (rawCtxVars != null && !rawCtxVars.isEmpty()) {
            compiledCtxVars = new CompiledContextVar[rawCtxVars.size()];
            for (int i = 0; i < rawCtxVars.size(); i++) {
                MappingJobDsl.ContextVarSpec cv = rawCtxVars.get(i);
                if (cv.getExpr() != null && containsTargetRef(cv.getExpr())) {
                    throw new IllegalArgumentException(
                            "上下文变量 [$ctx." + cv.getName() + "] 中禁止引用 $tgt.：$tgt. 仅可在目标表字段映射公式中引用同表目标字段");
                }
                CompiledExpr ce;
                try {
                    ce = compileExprFast(cv.getExpr(), sourceSchema, ctxVarSlots,
                            pushedRowByCtxSlot, pushedIndex, pushedByExprKey, null);
                } catch (RuntimeException ex) {
                    throw new IllegalArgumentException(
                            "[上下文变量 $ctx." + cv.getName() + "] 表达式编译失败："
                                    + humanizeTransformError(ex) + formatExprSnippet(cv.getExpr()), ex);
                }
                if (ce.needsAviatorEnv()) {
                    needsAviatorEnv = true;
                }
                if (ce.kind == FastExprKind.PUSHED_JOIN_ROW && ce.pushedLookup != null) {
                    pushedRowByCtxSlot.put(Integer.valueOf(i), ce.pushedLookup.withGuardCols(ce.guardColIndices));
                }
                ctxVarSlots.put(cv.getName(), i);
                compiledCtxVars[i] = new CompiledContextVar(cv.getName(), cv.getExpr(), ce);
            }
        } else {
            compiledCtxVars = new CompiledContextVar[0];
        }

        MappingJobDsl.IdMappingOutputSpec idOut = dsl.getIdMappingOutput();
        boolean idMapEnabled = idOut != null && idOut.isEnabled();
        String idMapDomain = idMapEnabled ? idOut.getDomain() : null;
        String rawIdOldExpr = idMapEnabled ? idOut.getOldKeyExpr() : null;
        String rawIdNewExpr = idMapEnabled ? idOut.getNewKeyExpr() : null;
        CompiledExpr idOldExpr = null;
        CompiledExpr idNewExpr = null;
        if (idMapEnabled) {
            if (containsTargetRef(idOut.getOldKeyExpr()) || containsTargetRef(idOut.getNewKeyExpr())) {
                throw new IllegalArgumentException(
                        "跨表 ID 映射配置中禁止引用 $tgt.：$tgt. 仅可在目标表字段映射公式中引用同表目标字段");
            }
            try {
                idOldExpr = compileExprFast(idOut.getOldKeyExpr(), sourceSchema, ctxVarSlots,
                        pushedRowByCtxSlot, pushedIndex, pushedByExprKey, null);
            } catch (RuntimeException ex) {
                throw new IllegalArgumentException(
                        "[ID映射键 oldKey] 表达式编译失败："
                                + humanizeTransformError(ex) + formatExprSnippet(idOut.getOldKeyExpr()), ex);
            }
            try {
                idNewExpr = compileExprFast(idOut.getNewKeyExpr(), sourceSchema, ctxVarSlots,
                        pushedRowByCtxSlot, pushedIndex, pushedByExprKey, null);
            } catch (RuntimeException ex) {
                throw new IllegalArgumentException(
                        "[ID映射键 newKey] 表达式编译失败："
                                + humanizeTransformError(ex) + formatExprSnippet(idOut.getNewKeyExpr()), ex);
            }
            if (idOldExpr.needsAviatorEnv() || idNewExpr.needsAviatorEnv()) {
                needsAviatorEnv = true;
            }
        }

        List<MappingJobDsl.TargetTableSpec> rawTargets = dsl.getTargets();
        CompiledTargetPlan[] compiledTargets = new CompiledTargetPlan[rawTargets.size()];
        for (int t = 0; t < rawTargets.size(); t++) {
            MappingJobDsl.TargetTableSpec tSpec = rawTargets.get(t);
            TargetDependencyResult depResult = validateTargetDependencies(tSpec);
            if (!depResult.isValid()) {
                throw new IllegalArgumentException(depResult.getFirstError());
            }

            String targetKey = tSpec.getTargetId() != null ? tSpec.getTargetId() : tSpec.getTable();
            String rc = tSpec.getRouteCondition();
            CompiledExpr routeExpr = null;
            if (rc != null && !rc.trim().isEmpty() && !"true".equalsIgnoreCase(rc.trim())) {
                try {
                    routeExpr = compileExprFast(rc, sourceSchema, ctxVarSlots,
                            pushedRowByCtxSlot, pushedIndex, pushedByExprKey, null);
                } catch (RuntimeException ex) {
                    throw new IllegalArgumentException(
                            "[表 " + tSpec.getTable() + " 路由条件] 表达式编译失败："
                                    + humanizeTransformError(ex) + formatExprSnippet(rc), ex);
                }
                if (routeExpr.needsAviatorEnv()) {
                    needsAviatorEnv = true;
                }
            }
            if (tSpec.getRowExplode() != null && tSpec.getRowExplode().isEnabled()) {
                needsAviatorEnv = true;
            }

            List<ColumnMeta> targetCols = targetColMetasByTargetId != null ? targetColMetasByTargetId.get(targetKey) : null;
            Map<String, ColumnMeta> colMetaMap = new HashMap<String, ColumnMeta>();
            if (targetCols != null) {
                for (ColumnMeta c : targetCols) {
                    colMetaMap.put(c.getName().toLowerCase(), c);
                }
            }
            List<MappingJobDsl.FieldMappingSpec> mappings = MappingJobDsl.effectiveFieldMappings(tSpec);
            Map<String, Integer> tgtColSlotsLower = depResult.hasDependencies()
                    ? new HashMap<String, Integer>(Math.max(8, mappings.size() * 2))
                    : null;
            if (tgtColSlotsLower != null) {
                for (int i = 0; i < mappings.size(); i++) {
                    String colLower = mappings.get(i).getTargetCol().trim().toLowerCase(Locale.ROOT);
                    if (!tgtColSlotsLower.containsKey(colLower)) {
                        tgtColSlotsLower.put(colLower, Integer.valueOf(i));
                    }
                }
            }

            boolean targetUsesTargetRowInAviator = false;
            CompiledFieldPlan[] fieldPlans = new CompiledFieldPlan[mappings.size()];
            for (int i = 0; i < mappings.size(); i++) {
                MappingJobDsl.FieldMappingSpec fm = mappings.get(i);
                String modeStr = fm.getMode() != null ? fm.getMode().toUpperCase() : "DIRECT";
                FieldMode mode;
                if ("CONST".equals(modeStr)) mode = FieldMode.CONST;
                else if ("EXPR".equals(modeStr)) mode = FieldMode.EXPR;
                else if ("DICT".equals(modeStr)) mode = FieldMode.DICT;
                else mode = FieldMode.DIRECT;

                CompiledExpr compiledExpr = null;
                if (mode == FieldMode.EXPR) {
                    try {
                        compiledExpr = compileExprFast(fm.getExpr(), sourceSchema, ctxVarSlots,
                                pushedRowByCtxSlot, pushedIndex, pushedByExprKey, tgtColSlotsLower);
                    } catch (RuntimeException ex) {
                        String colLabel = fm.getTargetCol() != null ? fm.getTargetCol().trim() : ("#" + i);
                        throw new IllegalArgumentException(
                                "[字段 " + colLabel + "] 表达式编译失败："
                                        + humanizeTransformError(ex) + formatExprSnippet(fm.getExpr()), ex);
                    }
                    if (compiledExpr.needsAviatorEnv()) {
                        needsAviatorEnv = true;
                    }
                    if (compiledExpr.usesTargetRowInAviator()) {
                        targetUsesTargetRowInAviator = true;
                        needsAviatorEnv = true;
                    }
                }
                ColumnMeta cm = colMetaMap.get(fm.getTargetCol().trim().toLowerCase());
                ConvertOptions opt = new ConvertOptions();
                opt.setStripNul(stripNul);
                opt.setOnExceedLen(fm.getOnExceedLen());
                Integer idx = (sourceSchema != null && fm.getSourceCol() != null)
                        ? sourceSchema.indexOf(fm.getSourceCol()) : null;

                List<CompiledTransformOp> normals = new ArrayList<CompiledTransformOp>(2);
                List<CompiledTransformOp> fallbacks = new ArrayList<CompiledTransformOp>(1);
                if (fm.getTransforms() != null && !fm.getTransforms().isEmpty()) {
                    for (String tr : fm.getTransforms()) {
                        CompiledTransformOp op = compileTransformOp(tr);
                        if (op.kind == TransformKind.NOOP) continue;
                        if (op.kind == TransformKind.NULL_TO_DEFAULT
                                || op.kind == TransformKind.NULL_TO_SPACE
                                || op.kind == TransformKind.NULL_TO_ZERO
                                || op.kind == TransformKind.NULL_TO_EMPTY) {
                            fallbacks.add(op);
                        } else {
                            normals.add(op);
                        }
                    }
                }
                fieldPlans[i] = new CompiledFieldPlan(
                        fm.getTargetCol() != null ? fm.getTargetCol().trim() : "",
                        fm.getExpr(),
                        mode,
                        idx != null ? idx.intValue() : -1,
                        fm.getSourceCol(),
                        fm.getConstVal(),
                        fm.getDictCode(),
                        fm.getDefaultVal(),
                        compiledExpr,
                        normals.isEmpty() ? null : normals.toArray(new CompiledTransformOp[normals.size()]),
                        fallbacks.isEmpty() ? null : fallbacks.toArray(new CompiledTransformOp[fallbacks.size()]),
                        cm,
                        opt);
            }

            Map<String, Integer> targetColIndex = null;
            if (targetUsesTargetRowInAviator) {
                targetColIndex = new HashMap<String, Integer>(Math.max(8, mappings.size() * 4));
                for (int i = 0; i < mappings.size(); i++) {
                    String colName = mappings.get(i).getTargetCol().trim();
                    Integer slotBox = Integer.valueOf(i);
                    if (!targetColIndex.containsKey(colName)) targetColIndex.put(colName, slotBox);
                    String up = colName.toUpperCase(Locale.ROOT);
                    if (!targetColIndex.containsKey(up)) targetColIndex.put(up, slotBox);
                    String low = colName.toLowerCase(Locale.ROOT);
                    if (!targetColIndex.containsKey(low)) targetColIndex.put(low, slotBox);
                }
            }

            compiledTargets[t] = new CompiledTargetPlan(targetKey, tSpec.getTable(), rc, routeExpr,
                    tSpec.getRowExplode(), fieldPlans,
                    depResult.getEvalOrder(), targetColIndex, targetUsesTargetRowInAviator,
                    enableClientNotNullPrecheck);
        }

        // Skip materializing CaseInsensitiveRowMap for pure read-only PUSHED_JOIN_ROW contextVars
        // when no Aviator expression and no remaining CTX_VAR/CTX_PROP expression reads that slot.
        if (!needsAviatorEnv && compiledCtxVars.length > 0 && !pushedRowByCtxSlot.isEmpty()) {
            boolean[] slotReferenced = new boolean[compiledCtxVars.length];
            for (int i = 0; i < compiledCtxVars.length; i++) {
                markCtxSlotRef(compiledCtxVars[i].expr, slotReferenced);
            }
            markCtxSlotRef(idOldExpr, slotReferenced);
            markCtxSlotRef(idNewExpr, slotReferenced);
            for (int t = 0; t < compiledTargets.length; t++) {
                markCtxSlotRef(compiledTargets[t].routeCondition, slotReferenced);
                CompiledFieldPlan[] fps = compiledTargets[t].fields;
                for (int f = 0; f < fps.length; f++) {
                    markCtxSlotRef(fps[f].expr, slotReferenced);
                }
            }
            for (int i = 0; i < compiledCtxVars.length; i++) {
                if (compiledCtxVars[i].expr != null
                        && compiledCtxVars[i].expr.kind == FastExprKind.PUSHED_JOIN_ROW
                        && !slotReferenced[i]) {
                    compiledCtxVars[i].skipEval = true;
                }
            }
        }

        boolean hasActiveContextVars = false;
        for (int i = 0; i < compiledCtxVars.length; i++) {
            if (!compiledCtxVars[i].skipEval) {
                hasActiveContextVars = true;
                break;
            }
        }

        EnvLayout envLayout = needsAviatorEnv ? new EnvLayout(sourceSchema) : null;
        return new PreparedTransformPlan(needsAviatorEnv, hasActiveContextVars, stripNul, compiledCtxVars,
                idMapEnabled, idMapDomain, rawIdOldExpr, rawIdNewExpr, idOldExpr, idNewExpr, compiledTargets, envLayout);
    }

    private static void markCtxSlotRef(CompiledExpr ce, boolean[] slotReferenced) {
        if (ce == null) {
            return;
        }
        if ((ce.kind == FastExprKind.CTX_VAR || ce.kind == FastExprKind.CTX_PROP)
                && ce.ctxVarSlot >= 0 && ce.ctxVarSlot < slotReferenced.length) {
            slotReferenced[ce.ctxVarSlot] = true;
        }
        markProducerCtxSlotRef(ce.defaultProducer, slotReferenced);
        if (ce.tgtDecode != null) {
            if (ce.tgtDecode.outputs != null) {
                for (int i = 0; i < ce.tgtDecode.outputs.length; i++) {
                    markProducerCtxSlotRef(ce.tgtDecode.outputs[i], slotReferenced);
                }
            }
            markProducerCtxSlotRef(ce.tgtDecode.elseProducer, slotReferenced);
        }
        if (ce.tgtRuleChain != null) {
            if (ce.tgtRuleChain.branches != null) {
                for (int i = 0; i < ce.tgtRuleChain.branches.length; i++) {
                    markProducerCtxSlotRef(ce.tgtRuleChain.branches[i].output, slotReferenced);
                }
            }
            markProducerCtxSlotRef(ce.tgtRuleChain.elseProducer, slotReferenced);
        }
    }

    private static void markProducerCtxSlotRef(CompiledValueProducer p, boolean[] slotReferenced) {
        if (p != null && p.kind == ValueProducerKind.CTX_VAR
                && p.slot >= 0 && p.slot < slotReferenced.length) {
            slotReferenced[p.slot] = true;
        }
    }

    private static ResolvedPushedLookup resolvePushedLookupSpec(PushedSourceLookupSpec spec, RowSchema schema) {
        if (spec == null || schema == null) {
            return null;
        }
        String presenceAlias = spec.getPresenceCheckAlias();
        if (presenceAlias == null || presenceAlias.isEmpty()) {
            return null;
        }
        Integer presenceIdx = schema.indexOf(presenceAlias);
        if (presenceIdx == null) {
            return null;
        }
        Map<String, String> outMap = spec.getOutputColToSourceAlias();
        if (outMap == null || outMap.isEmpty()) {
            return null;
        }
        int size = outMap.size();
        String[] outNames = new String[size];
        int[] outIndices = new int[size];
        Map<String, Integer> colLowerToIdx = new HashMap<String, Integer>(Math.max(4, size * 2));
        int pos = 0;
        for (Map.Entry<String, String> e : outMap.entrySet()) {
            String outCol = e.getKey();
            String logicalAlias = e.getValue();
            if (outCol == null || logicalAlias == null) {
                return null;
            }
            Integer colIdx = schema.indexOf(logicalAlias);
            if (colIdx == null) {
                return null;
            }
            outNames[pos] = outCol;
            outIndices[pos] = colIdx.intValue();
            String low = outCol.toLowerCase(Locale.ROOT);
            if (!colLowerToIdx.containsKey(low)) {
                colLowerToIdx.put(low, colIdx);
            }
            pos++;
        }
        return new ResolvedPushedLookup(
                spec.isRowMode(),
                presenceIdx.intValue(),
                outNames,
                outIndices,
                colLowerToIdx,
                outIndices[0],
                null);
    }

    private CompiledExpr compileExprFast(String expr,
                                         RowSchema schema,
                                         Map<String, Integer> ctxVarSlots,
                                         Map<Integer, ResolvedPushedLookup> pushedRowByCtxSlot,
                                         Map<PushedLookupKey, ResolvedPushedLookup> pushedIndex,
                                         Map<String, ResolvedPushedLookup> pushedByExprKey,
                                         Map<String, Integer> tgtColSlotsLower) {
        if (expr == null || expr.trim().isEmpty()) {
            return new CompiledExpr(FastExprKind.NONE, null, -1, -1, null);
        }
        String trimmed = expr.trim();
        if ("snowflake()".equals(trimmed)) {
            return new CompiledExpr(FastExprKind.SNOWFLAKE, null, -1, -1, null);
        }
        if ("uuid()".equals(trimmed)) {
            return new CompiledExpr(FastExprKind.UUID, null, -1, -1, null);
        }
        if ("uuid32()".equals(trimmed)) {
            return new CompiledExpr(FastExprKind.UUID32, null, -1, -1, null);
        }
        if ("uuid7()".equals(trimmed)) {
            return new CompiledExpr(FastExprKind.UUID7, null, -1, -1, null);
        }
        if ("uuid7_32()".equals(trimmed)) {
            return new CompiledExpr(FastExprKind.UUID7_32, null, -1, -1, null);
        }
        if ("now()".equals(trimmed)) {
            return new CompiledExpr(FastExprKind.NOW, null, -1, -1, null);
        }
        // seqNext('table')
        CompiledExpr seqNext = tryCompileSeqNext(trimmed);
        if (seqNext != null) {
            return seqNext;
        }
        // tableSeq('CODE') / tableSeq('CODE', width) / tableSeq('CODE', nil)
        CompiledExpr tableSeq = tryCompileTableSeq(trimmed);
        if (tableSeq != null) {
            return tableSeq;
        }
        // Zero-Aviator fast paths for same-table target field derivation ($tgt.<COL>)
        if (tgtColSlotsLower != null && !tgtColSlotsLower.isEmpty() && trimmed.contains("$tgt.")) {
            CompiledExpr tgtRef = tryCompileTgtColRef(trimmed, tgtColSlotsLower);
            if (tgtRef != null) {
                return tgtRef;
            }
            CompiledExpr tgtDict = tryCompileTgtDict(trimmed, schema, ctxVarSlots, tgtColSlotsLower);
            if (tgtDict != null) {
                return tgtDict;
            }
            CompiledExpr tgtDecode = tryCompileTgtDecode(trimmed, schema, ctxVarSlots, tgtColSlotsLower);
            if (tgtDecode != null) {
                return tgtDecode;
            }
            CompiledExpr tgtRuleChain = tryCompileTgtRuleChain(trimmed, schema, ctxVarSlots, tgtColSlotsLower);
            if (tgtRuleChain != null) {
                return tgtRuleChain;
            }
        }
        // Direct $ctx.var
        Matcher ctxM = FAST_CTX_VAR.matcher(trimmed);
        if (ctxM.matches()) {
            Integer slot = ctxVarSlots.get(ctxM.group(1));
            if (slot != null) {
                return new CompiledExpr(FastExprKind.CTX_VAR, ctxM.group(1), -1, slot.intValue(), null);
            }
        }
        // $ctx.var.COL, ternary $ctx.var != nil ? ..., coalesce($ctx.var[.COL], def), ifNull(...)
        CompiledExpr ctxProp = tryCompileCtxProp(trimmed, ctxVarSlots, pushedRowByCtxSlot);
        if (ctxProp != null) {
            return ctxProp;
        }
        if (schema != null) {
            // idLookup('DOM', col), idLookup('DOM', trim(col)), coalesce/ifNull(idLookup(...), def)
            CompiledExpr idLkp = tryCompileIdLookup(trimmed, schema);
            if (idLkp != null) {
                return idLkp;
            }
            // trim(col)
            CompiledExpr trimCol = tryCompileTrimCol(trimmed, schema);
            if (trimCol != null) {
                return trimCol;
            }
            // Pushed sourceRow(...) / sourceSql(...) with optional nil-guard & coalesce/ifNull wrapper
            if ((pushedIndex != null && !pushedIndex.isEmpty())
                    || (pushedByExprKey != null && !pushedByExprKey.isEmpty())) {
                CompiledExpr pushed = tryCompilePushedSourceLookup(trimmed, schema, pushedIndex, pushedByExprKey);
                if (pushed != null) {
                    return pushed;
                }
            }
            // Direct column reference: col or t0.col
            if (FAST_COL_REF.matcher(trimmed).matches()
                    && !"true".equals(trimmed) && !"false".equals(trimmed) && !"nil".equals(trimmed)) {
                Integer colIdx = schema.indexOf(trimmed);
                if (colIdx != null) {
                    return new CompiledExpr(FastExprKind.COL_REF, trimmed, colIdx.intValue(), -1, null);
                }
            }
        }
        Expression compiled = getOrCompileExpr(trimmed);
        boolean usesTgt = containsTargetRef(trimmed);
        return new CompiledExpr(FastExprKind.AVIATOR, trimmed, null, -1, -1, -1,
                false, 0, false, FallbackMode.NONE, null, null, null, null, null, null,
                compiled, usesTgt, null);
    }

    private static Integer resolveTgtColSlot(String raw, Map<String, Integer> tgtColSlotsLower) {
        if (raw == null || tgtColSlotsLower == null) return null;
        String s = stripBalancedOuterParens(raw);
        Matcher m = FAST_TGT_VAR.matcher(s);
        if (!m.matches()) return null;
        return tgtColSlotsLower.get(m.group(1).toLowerCase(Locale.ROOT));
    }

    private CompiledValueProducer compileValueProducer(String raw,
                                                       RowSchema schema,
                                                       Map<String, Integer> ctxVarSlots,
                                                       Map<String, Integer> tgtColSlotsLower,
                                                       boolean allowAviatorFallback) {
        if (raw == null) return null;
        String s = stripBalancedOuterParens(raw);
        if (s.isEmpty()) return null;

        ParsedLiteral lit = parseStaticLiteral(s);
        if (lit != null) {
            return CompiledValueProducer.constant(lit.value);
        }
        if (tgtColSlotsLower != null && s.startsWith("$tgt.")) {
            Matcher tm = FAST_TGT_VAR.matcher(s);
            if (tm.matches()) {
                Integer slot = tgtColSlotsLower.get(tm.group(1).toLowerCase(Locale.ROOT));
                if (slot != null) {
                    return CompiledValueProducer.tgtCol(slot.intValue());
                }
            }
        }
        if (ctxVarSlots != null && s.startsWith("$ctx.")) {
            Matcher cm = FAST_CTX_VAR.matcher(s);
            if (cm.matches()) {
                Integer slot = ctxVarSlots.get(cm.group(1));
                if (slot != null) {
                    return CompiledValueProducer.ctxVar(slot.intValue());
                }
            }
        }
        if (schema != null && FAST_COL_REF.matcher(s).matches()
                && !"true".equals(s) && !"false".equals(s) && !"nil".equals(s)) {
            Integer colIdx = schema.indexOf(s);
            if (colIdx != null) {
                return CompiledValueProducer.srcCol(colIdx.intValue());
            }
        }
        if (!allowAviatorFallback) {
            return null;
        }
        Expression compiled = getOrCompileExpr(s);
        return CompiledValueProducer.aviator(compiled, containsTargetRef(s));
    }

    private static CompiledExpr tryCompileTgtColRef(String trimmed, Map<String, Integer> tgtColSlotsLower) {
        String inner = stripBalancedOuterParens(trimmed);
        FallbackMode fbMode = FallbackMode.NONE;
        Object defaultVal = null;

        FallbackMode outerFb = matchFallbackFnName(inner);
        if (outerFb != FallbackMode.NONE) {
            ParsedCall outer = parseTopLevelCall(inner);
            if (outer != null && outer.args.size() == 2 && matchFallbackFnName(outer.fnName) == outerFb) {
                ParsedLiteral lit = parseStaticLiteral(outer.args.get(1));
                if (lit == null) {
                    return null;
                }
                fbMode = outerFb;
                defaultVal = lit.value;
                inner = stripBalancedOuterParens(outer.args.get(0));
            }
        }

        Integer slot = resolveTgtColSlot(inner, tgtColSlotsLower);
        if (slot == null) {
            return null;
        }
        return new CompiledExpr(FastExprKind.TGT_COL_REF, inner, null, -1, -1, slot.intValue(),
                false, 0, false, fbMode, defaultVal, null, null, null, null, null, null, false, null);
    }

    private CompiledExpr tryCompileTgtDict(String trimmed,
                                           RowSchema schema,
                                           Map<String, Integer> ctxVarSlots,
                                           Map<String, Integer> tgtColSlotsLower) {
        String inner = stripBalancedOuterParens(trimmed);
        if (!inner.startsWith("dict")) return null;
        ParsedCall call = parseTopLevelCall(inner);
        if (call == null || !"dict".equals(call.fnName) || (call.args.size() != 2 && call.args.size() != 3)) {
            return null;
        }
        String dictCode = parseStaticQuotedString(call.args.get(0));
        if (dictCode == null) {
            return null;
        }
        Integer slot = resolveTgtColSlot(call.args.get(1), tgtColSlotsLower);
        if (slot == null) {
            return null;
        }
        CompiledValueProducer defProducer = null;
        if (call.args.size() == 3) {
            defProducer = compileValueProducer(call.args.get(2), schema, ctxVarSlots, tgtColSlotsLower, false);
            if (defProducer == null) {
                return null;
            }
        }
        return new CompiledExpr(FastExprKind.TGT_DICT, dictCode, null, -1, -1, slot.intValue(),
                false, 0, false, FallbackMode.NONE, null, defProducer, null, null, null, null, null, false, null);
    }

    private CompiledExpr tryCompileTgtDecode(String trimmed,
                                             RowSchema schema,
                                             Map<String, Integer> ctxVarSlots,
                                             Map<String, Integer> tgtColSlotsLower) {
        String inner = stripBalancedOuterParens(trimmed);
        if (!inner.startsWith("decode")) return null;
        ParsedCall call = parseTopLevelCall(inner);
        if (call == null || !"decode".equals(call.fnName) || call.args.size() < 3) {
            return null;
        }
        Integer slot = resolveTgtColSlot(call.args.get(0), tgtColSlotsLower);
        if (slot == null) {
            return null;
        }
        int argCount = call.args.size();
        int pairCount = (argCount - 1) / 2;
        boolean hasElse = (argCount % 2 == 0);
        Object[] keys = new Object[pairCount];
        CompiledValueProducer[] outputs = new CompiledValueProducer[pairCount];
        for (int i = 0; i < pairCount; i++) {
            ParsedLiteral keyLit = parseStaticLiteral(stripBalancedOuterParens(call.args.get(1 + i * 2)));
            if (keyLit == null) {
                return null;
            }
            CompiledValueProducer outProd = compileValueProducer(
                    call.args.get(2 + i * 2), schema, ctxVarSlots, tgtColSlotsLower, false);
            if (outProd == null) {
                return null;
            }
            keys[i] = keyLit.value;
            outputs[i] = outProd;
        }
        CompiledValueProducer elseProducer = null;
        if (hasElse) {
            elseProducer = compileValueProducer(
                    call.args.get(argCount - 1), schema, ctxVarSlots, tgtColSlotsLower, false);
            if (elseProducer == null) {
                return null;
            }
        }
        CompiledTargetDecode decoded = new CompiledTargetDecode(slot.intValue(), keys, outputs, elseProducer);
        return new CompiledExpr(FastExprKind.TGT_DECODE, null, null, -1, -1, slot.intValue(),
                false, 0, false, FallbackMode.NONE, null, null, null, null, decoded, null, null, false, null);
    }

    private static final class ParsedRuleCond {
        final int tgtColSlot;
        final RuleCondKind kind;
        final String strConst;
        final Object rawConst;
        final BigDecimal numConst;
        final CompiledTolerantSet tolerantSet;
        final byte nullBehavior;

        ParsedRuleCond(int tgtColSlot, RuleCondKind kind, String strConst, Object rawConst,
                       BigDecimal numConst, CompiledTolerantSet tolerantSet, byte nullBehavior) {
            this.tgtColSlot = tgtColSlot;
            this.kind = kind;
            this.strConst = strConst;
            this.rawConst = rawConst;
            this.numConst = numConst;
            this.tolerantSet = tolerantSet;
            this.nullBehavior = nullBehavior;
        }
    }

    private CompiledExpr tryCompileTgtRuleChain(String trimmed,
                                                RowSchema schema,
                                                Map<String, Integer> ctxVarSlots,
                                                Map<String, Integer> tgtColSlotsLower) {
        if (trimmed.indexOf('?') < 0 || trimmed.indexOf(':') < 0) {
            return null;
        }
        List<ParsedRuleCond> conds = new ArrayList<ParsedRuleCond>(4);
        List<String> outputExprs = new ArrayList<String>(4);
        String cur = stripBalancedOuterParens(trimmed);
        while (true) {
            ParsedTernary tern = splitTopLevelTernary(cur);
            if (tern == null) {
                break;
            }
            ParsedRuleCond cond = tryCompileTgtRuleCondition(tern.cond, tgtColSlotsLower);
            if (cond == null) {
                return null;
            }
            conds.add(cond);
            outputExprs.add(tern.whenTrue);
            cur = stripBalancedOuterParens(tern.whenFalse);
        }
        if (conds.isEmpty()) {
            return null;
        }
        // Compile outputs only after ALL branch conditions succeeded
        CompiledRuleBranch[] branches = new CompiledRuleBranch[conds.size()];
        for (int i = 0; i < conds.size(); i++) {
            CompiledValueProducer outProd = compileValueProducer(
                    outputExprs.get(i), schema, ctxVarSlots, tgtColSlotsLower, true);
            if (outProd == null) {
                return null;
            }
            ParsedRuleCond c = conds.get(i);
            branches[i] = new CompiledRuleBranch(
                    c.tgtColSlot, c.kind, c.strConst, c.rawConst, c.numConst, c.tolerantSet, c.nullBehavior, outProd);
        }
        CompiledValueProducer elseProducer = compileValueProducer(cur, schema, ctxVarSlots, tgtColSlotsLower, true);
        if (elseProducer == null) {
            return null;
        }
        CompiledTargetRuleChain chain = new CompiledTargetRuleChain(branches, elseProducer);
        return new CompiledExpr(FastExprKind.TGT_RULE_CHAIN, null, null, -1, -1, -1,
                false, 0, false, FallbackMode.NONE, null, null, null, null, null, chain,
                null, chain.usesTargetRowInAviator, null);
    }

    private static final int GUARD_NONE = 0;
    private static final int GUARD_NOT_NIL = 1;
    private static final int GUARD_EQ_NIL = 2;

    private static final class ParsedNilGuard {
        final String colName;
        final boolean isDecimal;

        ParsedNilGuard(String colName, boolean isDecimal) {
            this.colName = colName;
            this.isDecimal = isDecimal;
        }
    }

    private static ParsedRuleCond tryCompileTgtRuleCondition(String rawCond, Map<String, Integer> tgtColSlotsLower) {
        if (rawCond == null) return null;
        String s = stripBalancedOuterParens(rawCond);
        if (s.isEmpty() || !s.contains("$tgt.")) {
            return null;
        }
        // Pattern 1: ($tgt.A != nil && <subCond>) or (toDecimal($tgt.A) != nil && <subCond>)
        String[] andParts = splitTopLevelBinaryOp(s, "&&");
        if (andParts != null) {
            ParsedNilGuard guard = parseTgtNilCheck(andParts[0], true);
            if (guard == null) {
                return null;
            }
            return parseSingleTgtRulePredicate(andParts[1], tgtColSlotsLower,
                    guard.colName.toLowerCase(Locale.ROOT), GUARD_NOT_NIL, guard.isDecimal);
        }
        // Pattern 2: ($tgt.A == nil || <subCond>) or (toDecimal($tgt.A) == nil || <subCond>)
        String[] orParts = splitTopLevelBinaryOp(s, "||");
        if (orParts != null) {
            ParsedNilGuard guard = parseTgtNilCheck(orParts[0], false);
            if (guard == null) {
                return null;
            }
            return parseSingleTgtRulePredicate(orParts[1], tgtColSlotsLower,
                    guard.colName.toLowerCase(Locale.ROOT), GUARD_EQ_NIL, guard.isDecimal);
        }
        // Pattern 3: unguarded single predicate
        return parseSingleTgtRulePredicate(s, tgtColSlotsLower, null, GUARD_NONE, false);
    }

    private static ParsedRuleCond parseSingleTgtRulePredicate(String rawPred,
                                                              Map<String, Integer> tgtColSlotsLower,
                                                              String guardColLower,
                                                              int guardMode,
                                                              boolean guardIsDecimal) {
        String s = stripBalancedOuterParens(rawPred);
        if (s.isEmpty()) return null;

        // 1. Function call predicates: isBlank, isNotBlank, inList, string.contains/startsWith/endsWith
        ParsedCall fnCall = parseRuleFunctionCall(s);
        if (fnCall != null) {
            if (guardIsDecimal) {
                return null;
            }
            String fn = fnCall.fnName;
            if (guardMode == GUARD_NONE && ("isBlank".equals(fn) || "isNotBlank".equals(fn)) && fnCall.args.size() == 1) {
                Integer slot = resolveTgtColSlot(fnCall.args.get(0), tgtColSlotsLower);
                if (slot == null) return null;
                return new ParsedRuleCond(slot.intValue(),
                        "isBlank".equals(fn) ? RuleCondKind.IS_BLANK : RuleCondKind.IS_NOT_BLANK,
                        null, null, null, null, RULE_NULL_FALSE);
            }
            if ((guardMode == GUARD_NONE || guardMode == GUARD_NOT_NIL)
                    && "inList".equals(fn) && fnCall.args.size() >= 2) {
                String arg0 = stripBalancedOuterParens(fnCall.args.get(0));
                Matcher tm = FAST_TGT_VAR.matcher(arg0);
                if (!tm.matches()) return null;
                String colLower = tm.group(1).toLowerCase(Locale.ROOT);
                if (guardColLower != null && !guardColLower.equals(colLower)) return null;
                Integer slot = tgtColSlotsLower.get(colLower);
                if (slot == null) return null;
                List<Object> cands = new ArrayList<Object>(fnCall.args.size() - 1);
                for (int i = 1; i < fnCall.args.size(); i++) {
                    ParsedLiteral lit = parseStaticLiteral(stripBalancedOuterParens(fnCall.args.get(i)));
                    if (lit == null) return null;
                    cands.add(lit.value);
                }
                CompiledTolerantSet set = new CompiledTolerantSet(cands);
                if (guardMode == GUARD_NOT_NIL && set.hasNull) {
                    return null;
                }
                return new ParsedRuleCond(slot.intValue(), RuleCondKind.IN_LIST,
                        null, null, null, set, RULE_NULL_FALSE);
            }
            if ((guardMode == GUARD_NONE || guardMode == GUARD_NOT_NIL)
                    && ("string.contains".equals(fn) || "string.startsWith".equals(fn) || "string.endsWith".equals(fn))
                    && fnCall.args.size() == 2) {
                String arg0 = stripBalancedOuterParens(fnCall.args.get(0));
                String subStr = parseStaticQuotedString(stripBalancedOuterParens(fnCall.args.get(1)));
                if (subStr == null) return null;
                boolean hasStrWrap = false;
                String colExpr = arg0;
                ParsedCall strWrap = parseTopLevelCall(arg0);
                if (strWrap != null && "str".equals(strWrap.fnName) && strWrap.args.size() == 1) {
                    hasStrWrap = true;
                    colExpr = stripBalancedOuterParens(strWrap.args.get(0));
                }
                Matcher tm = FAST_TGT_VAR.matcher(colExpr);
                if (!tm.matches()) return null;
                String colLower = tm.group(1).toLowerCase(Locale.ROOT);
                if (guardColLower != null && !guardColLower.equals(colLower)) return null;
                Integer slot = tgtColSlotsLower.get(colLower);
                if (slot == null) return null;
                RuleCondKind kind = "string.contains".equals(fn)
                        ? RuleCondKind.STR_CONTAINS
                        : ("string.startsWith".equals(fn) ? RuleCondKind.STR_STARTS_WITH : RuleCondKind.STR_ENDS_WITH);
                byte nullBeh = (guardMode == GUARD_NOT_NIL || !hasStrWrap) ? RULE_NULL_FALSE : RULE_NULL_AS_STR;
                return new ParsedRuleCond(slot.intValue(), kind, subStr, null, null, null, nullBeh);
            }
            return null;
        }

        // 2. Binary comparison predicates: ==, !=, >, >=, <, <=
        ParsedComparison cmp = splitTopLevelComparison(s);
        if (cmp == null) {
            return null;
        }
        String lhs = stripBalancedOuterParens(cmp.left);
        String rhs = stripBalancedOuterParens(cmp.right);
        String op = cmp.op;

        // Normalize so target operand is on the left (allow reversed literal <op> $tgt.A)
        boolean lhsHasTgt = lhs.contains("$tgt.");
        boolean rhsHasTgt = rhs.contains("$tgt.");
        if (lhsHasTgt == rhsHasTgt) {
            return null;
        }
        if (rhsHasTgt) {
            String tmp = lhs;
            lhs = rhs;
            rhs = tmp;
            op = flipComparisonOp(op);
        }

        // Identify wrapper on lhs: bare $tgt.A, str($tgt.A), or toDecimal($tgt.A)
        int lhsWrapper = 0; // 0 = raw, 1 = str(), 2 = toDecimal()
        String colExpr = lhs;
        ParsedCall lhsCall = parseTopLevelCall(lhs);
        if (lhsCall != null && lhsCall.args.size() == 1) {
            if ("str".equals(lhsCall.fnName)) {
                lhsWrapper = 1;
                colExpr = stripBalancedOuterParens(lhsCall.args.get(0));
            } else if ("toDecimal".equals(lhsCall.fnName)) {
                lhsWrapper = 2;
                colExpr = stripBalancedOuterParens(lhsCall.args.get(0));
            } else {
                return null;
            }
        }
        Matcher tm = FAST_TGT_VAR.matcher(colExpr);
        if (!tm.matches()) {
            return null;
        }
        String colLower = tm.group(1).toLowerCase(Locale.ROOT);
        if (guardColLower != null && !guardColLower.equals(colLower)) {
            return null;
        }
        Integer slot = tgtColSlotsLower.get(colLower);
        if (slot == null) {
            return null;
        }

        ParsedLiteral rhsLit = parseStaticLiteral(rhs);
        if (rhsLit == null) {
            return null;
        }

        // Handle == nil / != nil on raw $tgt.A
        if (rhsLit.value == null) {
            if (guardMode != GUARD_NONE || lhsWrapper != 0) {
                return null;
            }
            if ("==".equals(op)) {
                return new ParsedRuleCond(slot.intValue(), RuleCondKind.EQ_NIL, null, null, null, null, RULE_NULL_TRUE);
            }
            if ("!=".equals(op)) {
                return new ParsedRuleCond(slot.intValue(), RuleCondKind.NEQ_NIL, null, null, null, null, RULE_NULL_FALSE);
            }
            return null;
        }

        // Under GUARD_EQ_NIL ($tgt.A == nil || ...), only != comparisons are valid
        if (guardMode == GUARD_EQ_NIL && !"!".equals(op.substring(0, 1))) {
            return null;
        }

        if ("==".equals(op) || "!=".equals(op)) {
            boolean isEq = "==".equals(op);
            if (lhsWrapper == 1) { // str($tgt.A) == / != 'lit'
                if (guardIsDecimal || !(rhsLit.value instanceof String)) {
                    return null;
                }
                byte nullBeh;
                if (guardMode == GUARD_NOT_NIL) nullBeh = RULE_NULL_FALSE;
                else if (guardMode == GUARD_EQ_NIL) nullBeh = RULE_NULL_TRUE;
                else nullBeh = RULE_NULL_AS_STR;
                return new ParsedRuleCond(slot.intValue(), isEq ? RuleCondKind.STR_EQ : RuleCondKind.STR_NEQ,
                        (String) rhsLit.value, null, null, null, nullBeh);
            }
            if (lhsWrapper == 2) { // toDecimal($tgt.A) == / != num
                if (!(rhsLit.value instanceof Number)) {
                    return null;
                }
                BigDecimal numBd = toBigDecimalSafe(rhsLit.value);
                if (numBd == null) return null;
                byte nullBeh;
                if (guardMode == GUARD_NOT_NIL) {
                    nullBeh = guardIsDecimal ? RULE_NULL_FALSE_DECIMAL : RULE_NULL_FALSE;
                } else {
                    nullBeh = RULE_NULL_TRUE;
                }
                return new ParsedRuleCond(slot.intValue(), isEq ? RuleCondKind.DEC_EQ : RuleCondKind.DEC_NEQ,
                        null, null, numBd, null, nullBeh);
            }
            // raw $tgt.A == / != lit
            if (guardIsDecimal) {
                return null;
            }
            BigDecimal numBd = (rhsLit.value instanceof Number) ? toBigDecimalSafe(rhsLit.value) : null;
            byte nullBeh = (guardMode == GUARD_NOT_NIL) ? RULE_NULL_FALSE : RULE_NULL_TRUE;
            return new ParsedRuleCond(slot.intValue(), isEq ? RuleCondKind.RAW_EQ : RuleCondKind.RAW_NEQ,
                    null, rhsLit.value, numBd, null, nullBeh);
        }

        // Numeric ordering: >, >=, <, <= on toDecimal($tgt.A) or bare $tgt.A
        if (lhsWrapper == 1 || !(rhsLit.value instanceof Number)) {
            return null;
        }
        BigDecimal threshold = toBigDecimalSafe(rhsLit.value);
        if (threshold == null) {
            return null;
        }
        RuleCondKind ordKind;
        if (">".equals(op)) ordKind = RuleCondKind.DEC_GT;
        else if (">=".equals(op)) ordKind = RuleCondKind.DEC_GTE;
        else if ("<".equals(op)) ordKind = RuleCondKind.DEC_LT;
        else if ("<=".equals(op)) ordKind = RuleCondKind.DEC_LTE;
        else return null;
        return new ParsedRuleCond(slot.intValue(), ordKind, null, null, threshold, null, RULE_NULL_FALSE);
    }

    private static ParsedNilGuard parseTgtNilCheck(String rawClause, boolean expectNotNil) {
        if (rawClause == null) return null;
        ParsedComparison cmp = splitTopLevelComparison(stripBalancedOuterParens(rawClause));
        if (cmp == null) return null;
        if (expectNotNil && !"!=".equals(cmp.op)) return null;
        if (!expectNotNil && !"==".equals(cmp.op)) return null;
        String left = stripBalancedOuterParens(cmp.left);
        String right = stripBalancedOuterParens(cmp.right);
        String candidate = null;
        if ("nil".equals(right)) {
            candidate = left;
        } else if ("nil".equals(left)) {
            candidate = right;
        } else {
            return null;
        }
        Matcher m = FAST_TGT_VAR.matcher(candidate);
        if (m.matches()) {
            return new ParsedNilGuard(m.group(1), false);
        }
        ParsedCall call = parseTopLevelCall(candidate);
        if (call != null && "toDecimal".equals(call.fnName) && call.args.size() == 1) {
            String inner = stripBalancedOuterParens(call.args.get(0));
            Matcher tm = FAST_TGT_VAR.matcher(inner);
            if (tm.matches()) {
                return new ParsedNilGuard(tm.group(1), true);
            }
        }
        return null;
    }

    private static String flipComparisonOp(String op) {
        if (">".equals(op)) return "<";
        if (">=".equals(op)) return "<=";
        if ("<".equals(op)) return ">";
        if ("<=".equals(op)) return ">=";
        return op;
    }

    private static final class ParsedComparison {
        final String left;
        final String op;
        final String right;

        ParsedComparison(String left, String op, String right) {
            this.left = left;
            this.op = op;
            this.right = right;
        }
    }

    private static String[] splitTopLevelBinaryOp(String s, String op) {
        int len = s.length();
        int opLen = op.length();
        char op0 = op.charAt(0);
        char op1 = op.charAt(1);
        int depth = 0;
        char quote = 0;
        boolean escaped = false;
        int foundPos = -1;
        for (int i = 0; i < len; i++) {
            char ch = s.charAt(i);
            if (quote != 0) {
                if (escaped) escaped = false;
                else if (ch == '\\') escaped = true;
                else if (ch == quote) quote = 0;
                continue;
            }
            if (ch == '\'' || ch == '"') {
                quote = ch;
                continue;
            }
            if (ch == '(' || ch == '[' || ch == '{') {
                depth++;
            } else if (ch == ')' || ch == ']' || ch == '}') {
                depth--;
                if (depth < 0) return null;
            } else if (depth == 0 && i + opLen <= len && ch == op0 && s.charAt(i + 1) == op1) {
                if (foundPos >= 0) {
                    return null; // More than one top-level occurrence
                }
                foundPos = i;
                i++;
            }
        }
        if (foundPos <= 0 || foundPos + opLen >= len || depth != 0 || quote != 0) {
            return null;
        }
        return new String[]{s.substring(0, foundPos).trim(), s.substring(foundPos + opLen).trim()};
    }

    private static ParsedComparison splitTopLevelComparison(String s) {
        int len = s.length();
        int depth = 0;
        char quote = 0;
        boolean escaped = false;
        int opStart = -1;
        int opEnd = -1;
        String foundOp = null;
        for (int i = 0; i < len; i++) {
            char ch = s.charAt(i);
            if (quote != 0) {
                if (escaped) escaped = false;
                else if (ch == '\\') escaped = true;
                else if (ch == quote) quote = 0;
                continue;
            }
            if (ch == '\'' || ch == '"') {
                quote = ch;
                continue;
            }
            if (ch == '(' || ch == '[' || ch == '{') {
                depth++;
            } else if (ch == ')' || ch == ']' || ch == '}') {
                depth--;
                if (depth < 0) return null;
            } else if (depth == 0) {
                if ((ch == '&' && i + 1 < len && s.charAt(i + 1) == '&')
                        || (ch == '|' && i + 1 < len && s.charAt(i + 1) == '|')) {
                    return null;
                }
                String op = null;
                int advance = 0;
                if (ch == '=') {
                    if (i + 1 < len && s.charAt(i + 1) == '=') {
                        op = "==";
                        advance = 2;
                    } else {
                        return null; // Reject single '=' or '=~'
                    }
                } else if (ch == '!') {
                    if (i + 1 < len && s.charAt(i + 1) == '=') {
                        op = "!=";
                        advance = 2;
                    } else {
                        return null;
                    }
                } else if (ch == '>') {
                    if (i + 1 < len && s.charAt(i + 1) == '=') {
                        op = ">=";
                        advance = 2;
                    } else {
                        op = ">";
                        advance = 1;
                    }
                } else if (ch == '<') {
                    if (i + 1 < len && s.charAt(i + 1) == '=') {
                        op = "<=";
                        advance = 2;
                    } else {
                        op = "<";
                        advance = 1;
                    }
                }
                if (op != null) {
                    if (foundOp != null) {
                        return null; // Multiple comparison ops
                    }
                    foundOp = op;
                    opStart = i;
                    opEnd = i + advance;
                    if (advance == 2) i++;
                }
            }
        }
        if (foundOp == null || opStart <= 0 || opEnd >= len || depth != 0 || quote != 0) {
            return null;
        }
        return new ParsedComparison(s.substring(0, opStart).trim(), foundOp, s.substring(opEnd).trim());
    }

    private static ParsedCall parseRuleFunctionCall(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        int len = s.length();
        if (len < 3 || s.charAt(len - 1) != ')') {
            return null;
        }
        int i = 0;
        char first = s.charAt(0);
        if (!(Character.isLetter(first) || first == '_')) {
            return null;
        }
        i++;
        while (i < len) {
            char ch = s.charAt(i);
            if (Character.isLetterOrDigit(ch) || ch == '_' || ch == '.') {
                i++;
            } else {
                break;
            }
        }
        String fnName = s.substring(0, i);
        if (fnName.endsWith(".")) {
            return null;
        }
        while (i < len && Character.isWhitespace(s.charAt(i))) {
            i++;
        }
        if (i >= len || s.charAt(i) != '(') {
            return null;
        }
        int openIdx = i;
        int depth = 0;
        char quote = 0;
        boolean escaped = false;
        for (int p = openIdx; p < len; p++) {
            char ch = s.charAt(p);
            if (quote != 0) {
                if (escaped) escaped = false;
                else if (ch == '\\') escaped = true;
                else if (ch == quote) quote = 0;
                continue;
            }
            if (ch == '\'' || ch == '"') {
                quote = ch;
                continue;
            }
            if (ch == '(') {
                depth++;
            } else if (ch == ')') {
                depth--;
                if (depth == 0 && p != len - 1) {
                    return null;
                }
            }
        }
        if (depth != 0 || quote != 0) {
            return null;
        }
        String inner = s.substring(openIdx + 1, len - 1).trim();
        if (inner.isEmpty()) {
            return new ParsedCall(fnName, Collections.<String>emptyList());
        }
        List<String> args = splitTopLevelArgs(inner);
        return args != null ? new ParsedCall(fnName, args) : null;
    }

    private static final class ParsedCall {
        final String fnName;
        final List<String> args;

        ParsedCall(String fnName, List<String> args) {
            this.fnName = fnName;
            this.args = args;
        }
    }

    private static final class ParsedTernary {
        final String cond;
        final String whenTrue;
        final String whenFalse;

        ParsedTernary(String cond, String whenTrue, String whenFalse) {
            this.cond = cond;
            this.whenTrue = whenTrue;
            this.whenFalse = whenFalse;
        }
    }

    private static final class ParsedLiteral {
        final Object value;

        ParsedLiteral(Object value) {
            this.value = value;
        }
    }

    private static ParsedCall parseTopLevelCall(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        int len = s.length();
        if (len < 3 || s.charAt(len - 1) != ')') {
            return null;
        }
        int i = 0;
        char first = s.charAt(0);
        if (!(Character.isLetter(first) || first == '_')) {
            return null;
        }
        i++;
        while (i < len) {
            char ch = s.charAt(i);
            if (Character.isLetterOrDigit(ch) || ch == '_') {
                i++;
            } else {
                break;
            }
        }
        String fnName = s.substring(0, i);
        while (i < len && Character.isWhitespace(s.charAt(i))) {
            i++;
        }
        if (i >= len || s.charAt(i) != '(') {
            return null;
        }
        int openIdx = i;
        int depth = 0;
        char quote = 0;
        boolean escaped = false;
        for (int p = openIdx; p < len; p++) {
            char ch = s.charAt(p);
            if (quote != 0) {
                if (escaped) {
                    escaped = false;
                } else if (ch == '\\') {
                    escaped = true;
                } else if (ch == quote) {
                    quote = 0;
                }
                continue;
            }
            if (ch == '\'' || ch == '"') {
                quote = ch;
                continue;
            }
            if (ch == '(') {
                depth++;
            } else if (ch == ')') {
                depth--;
                if (depth == 0 && p != len - 1) {
                    return null;
                }
            }
        }
        if (depth != 0 || quote != 0) {
            return null;
        }
        String inner = s.substring(openIdx + 1, len - 1).trim();
        if (inner.isEmpty()) {
            return new ParsedCall(fnName, Collections.<String>emptyList());
        }
        List<String> args = splitTopLevelArgs(inner);
        return args != null ? new ParsedCall(fnName, args) : null;
    }

    private static List<String> splitTopLevelArgs(String inner) {
        List<String> args = new ArrayList<String>(4);
        int len = inner.length();
        int start = 0;
        int depth = 0;
        char quote = 0;
        boolean escaped = false;
        for (int i = 0; i < len; i++) {
            char ch = inner.charAt(i);
            if (quote != 0) {
                if (escaped) {
                    escaped = false;
                } else if (ch == '\\') {
                    escaped = true;
                } else if (ch == quote) {
                    quote = 0;
                }
                continue;
            }
            if (ch == '\'' || ch == '"') {
                quote = ch;
                continue;
            }
            if (ch == '(' || ch == '[' || ch == '{') {
                depth++;
            } else if (ch == ')' || ch == ']' || ch == '}') {
                depth--;
                if (depth < 0) {
                    return null;
                }
            } else if (ch == ',' && depth == 0) {
                args.add(inner.substring(start, i).trim());
                start = i + 1;
            }
        }
        if (depth != 0 || quote != 0) {
            return null;
        }
        args.add(inner.substring(start).trim());
        return args;
    }

    private static ParsedTernary splitTopLevelTernary(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        int len = s.length();
        int depth = 0;
        char quote = 0;
        boolean escaped = false;
        int qIdx = -1;
        int nestedTernary = 0;
        int colonIdx = -1;
        for (int i = 0; i < len; i++) {
            char ch = s.charAt(i);
            if (quote != 0) {
                if (escaped) {
                    escaped = false;
                } else if (ch == '\\') {
                    escaped = true;
                } else if (ch == quote) {
                    quote = 0;
                }
                continue;
            }
            if (ch == '\'' || ch == '"') {
                quote = ch;
                continue;
            }
            if (ch == '(' || ch == '[' || ch == '{') {
                depth++;
                continue;
            }
            if (ch == ')' || ch == ']' || ch == '}') {
                depth--;
                if (depth < 0) return null;
                continue;
            }
            if (depth == 0) {
                if (ch == '?') {
                    if (qIdx == -1) {
                        qIdx = i;
                    } else {
                        nestedTernary++;
                    }
                } else if (ch == ':' && qIdx != -1) {
                    if (nestedTernary == 0) {
                        colonIdx = i;
                        break;
                    }
                    nestedTernary--;
                }
            }
        }
        if (qIdx <= 0 || colonIdx <= qIdx || depth != 0 || quote != 0) {
            return null;
        }
        return new ParsedTernary(
                s.substring(0, qIdx).trim(),
                s.substring(qIdx + 1, colonIdx).trim(),
                s.substring(colonIdx + 1).trim());
    }

    private static String parseStaticQuotedString(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        int len = s.length();
        if (len < 2) return null;
        char quote = s.charAt(0);
        if ((quote != '\'' && quote != '"') || s.charAt(len - 1) != quote) {
            return null;
        }
        StringBuilder sb = new StringBuilder(len - 2);
        int cur = 1;
        boolean closed = false;
        while (cur < len) {
            char ch = s.charAt(cur);
            if (ch == '\\') {
                if (cur + 1 >= len) {
                    return null;
                }
                char next = s.charAt(cur + 1);
                switch (next) {
                    case 'n': sb.append('\n'); cur += 2; break;
                    case 'r': sb.append('\r'); cur += 2; break;
                    case 't': sb.append('\t'); cur += 2; break;
                    case 'b': sb.append('\b'); cur += 2; break;
                    case 'f': sb.append('\f'); cur += 2; break;
                    case '\\': sb.append('\\'); cur += 2; break;
                    case '\'': sb.append('\''); cur += 2; break;
                    case '"': sb.append('"'); cur += 2; break;
                    case '#': sb.append('#'); cur += 2; break;
                    case 'u': {
                        if (cur + 5 >= len) {
                            return null;
                        }
                        int cp = parseHex4(s, cur + 2);
                        if (cp < 0) {
                            return null;
                        }
                        sb.append((char) cp);
                        cur += 6;
                        break;
                    }
                    default:
                        sb.append(next);
                        cur += 2;
                        break;
                }
                continue;
            }
            if (ch == quote) {
                closed = (cur == len - 1);
                break;
            }
            // Abort on unescaped Aviator string interpolation #{...}
            if (ch == '#' && cur + 1 < len && s.charAt(cur + 1) == '{') {
                return null;
            }
            sb.append(ch);
            cur++;
        }
        return closed ? sb.toString() : null;
    }

    private static ParsedLiteral parseStaticLiteral(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        if (s.isEmpty()) return null;
        if ("nil".equals(s)) {
            return new ParsedLiteral(null);
        }
        if ("true".equals(s)) {
            return new ParsedLiteral(Boolean.TRUE);
        }
        if ("false".equals(s)) {
            return new ParsedLiteral(Boolean.FALSE);
        }
        char first = s.charAt(0);
        if (first == '\'' || first == '"') {
            String unquoted = parseStaticQuotedString(s);
            return unquoted != null ? new ParsedLiteral(unquoted) : null;
        }
        if (INT_LITERAL_PATTERN.matcher(s).matches()) {
            try {
                return new ParsedLiteral(Long.valueOf(Long.parseLong(s)));
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        if (DECIMAL_LITERAL_PATTERN.matcher(s).matches()) {
            try {
                double d = Double.parseDouble(s);
                if (!Double.isNaN(d) && !Double.isInfinite(d)) {
                    return new ParsedLiteral(Double.valueOf(d));
                }
            } catch (NumberFormatException ignored) {
            }
            return null;
        }
        if (BIGDECIMAL_LITERAL_PATTERN.matcher(s).matches()) {
            try {
                return new ParsedLiteral(new BigDecimal(s.substring(0, s.length() - 1)));
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static List<String> normalizePushedArgs(List<String> rawArgs) {
        if (rawArgs == null || rawArgs.isEmpty()) {
            return Collections.emptyList();
        }
        List<String> out = new ArrayList<String>(rawArgs.size());
        for (String a : rawArgs) {
            out.add(normalizePushedArg(a));
        }
        return out;
    }

    private static String normalizePushedArg(String rawArg) {
        if (rawArg == null) {
            return "E:";
        }
        String s = rawArg.trim();
        if (s.length() >= 2 && (s.charAt(0) == '\'' || s.charAt(0) == '"')) {
            String unquoted = parseStaticQuotedString(s);
            if (unquoted != null) {
                return "S:" + unquoted;
            }
        }
        return "E:" + MULTI_WHITESPACE_PATTERN.matcher(s).replaceAll(" ").toLowerCase(Locale.ROOT);
    }

    private static CompiledExpr tryCompileSeqNext(String trimmed) {
        if (!trimmed.startsWith("seqNext")) return null;
        ParsedCall call = parseTopLevelCall(trimmed);
        if (call == null || !"seqNext".equals(call.fnName) || call.args.size() != 1) {
            return null;
        }
        String table = parseStaticQuotedString(call.args.get(0));
        if (table == null) {
            return null;
        }
        return new CompiledExpr(FastExprKind.SEQ_NEXT, table, -1, -1, null);
    }

    private static CompiledExpr tryCompileTableSeq(String trimmed) {
        if (!trimmed.startsWith("tableSeq")) return null;
        ParsedCall call = parseTopLevelCall(trimmed);
        if (call == null || !"tableSeq".equals(call.fnName)
                || call.args.isEmpty() || call.args.size() > 2) {
            return null;
        }
        String code = parseStaticQuotedString(call.args.get(0));
        if (code == null) {
            return null;
        }
        boolean hasPadWidth = false;
        int padWidth = 0;
        if (call.args.size() == 2) {
            String wArg = call.args.get(1).trim();
            if (!"nil".equals(wArg)) {
                if (!PAD_WIDTH_LITERAL_PATTERN.matcher(wArg).matches()) {
                    return null;
                }
                int w = Integer.parseInt(wArg);
                if (w < 0 || w > 64) {
                    return null;
                }
                hasPadWidth = true;
                padWidth = w;
            }
        }
        return new CompiledExpr(FastExprKind.TABLE_SEQ, code, null, -1, -1,
                hasPadWidth, padWidth, false, FallbackMode.NONE, null, null, null, null, null);
    }

    private static CompiledExpr tryCompileTrimCol(String trimmed, RowSchema schema) {
        if (!trimmed.startsWith("trim")) return null;
        ParsedCall call = parseTopLevelCall(trimmed);
        if (call == null || !"trim".equals(call.fnName) || call.args.size() != 1) {
            return null;
        }
        String colArg = call.args.get(0).trim();
        if (!FAST_COL_REF.matcher(colArg).matches()
                || "true".equals(colArg) || "false".equals(colArg) || "nil".equals(colArg)) {
            return null;
        }
        Integer colIdx = schema.indexOf(colArg);
        if (colIdx == null) {
            return null;
        }
        return new CompiledExpr(FastExprKind.TRIM_COL, colArg, colIdx.intValue(), -1, null);
    }

    private static CompiledExpr tryCompileIdLookup(String trimmed, RowSchema schema) {
        if (!trimmed.contains("idLookup")) return null;
        FallbackMode fbMode = FallbackMode.NONE;
        Object defaultVal = null;
        String inner = stripBalancedOuterParens(trimmed);

        FallbackMode outerFb = matchFallbackFnName(inner);
        if (outerFb != FallbackMode.NONE) {
            ParsedCall outer = parseTopLevelCall(inner);
            if (outer != null && outer.args.size() == 2
                    && matchFallbackFnName(outer.fnName) == outerFb) {
                ParsedLiteral lit = parseStaticLiteral(outer.args.get(1));
                if (lit == null) {
                    return null;
                }
                fbMode = outerFb;
                defaultVal = lit.value;
                inner = stripBalancedOuterParens(outer.args.get(0));
            }
        }

        if (!inner.startsWith("idLookup")) return null;
        ParsedCall call = parseTopLevelCall(inner);
        if (call == null || !"idLookup".equals(call.fnName) || call.args.size() != 2) {
            return null;
        }
        String domain = parseStaticQuotedString(call.args.get(0));
        if (domain == null) {
            return null;
        }
        String keyArg = call.args.get(1).trim();
        boolean trimArg = false;
        if (keyArg.startsWith("trim")) {
            ParsedCall trimCall = parseTopLevelCall(keyArg);
            if (trimCall != null && "trim".equals(trimCall.fnName) && trimCall.args.size() == 1) {
                keyArg = trimCall.args.get(0).trim();
                trimArg = true;
            }
        }
        if (!FAST_COL_REF.matcher(keyArg).matches()
                || "true".equals(keyArg) || "false".equals(keyArg) || "nil".equals(keyArg)) {
            return null;
        }
        Integer colIdx = schema.indexOf(keyArg);
        if (colIdx == null) {
            return null;
        }
        return new CompiledExpr(FastExprKind.ID_LOOKUP, domain, null, colIdx.intValue(), -1,
                false, 0, trimArg, fbMode, defaultVal, null, null, null, null);
    }

    private static CompiledExpr tryCompileCtxProp(String trimmed,
                                                  Map<String, Integer> ctxVarSlots,
                                                  Map<Integer, ResolvedPushedLookup> pushedRowByCtxSlot) {
        if (ctxVarSlots == null || ctxVarSlots.isEmpty() || !trimmed.contains("$ctx.")) {
            return null;
        }
        FallbackMode fbMode = FallbackMode.NONE;
        Object defaultVal = null;
        String inner = stripBalancedOuterParens(trimmed);

        FallbackMode outerFb = matchFallbackFnName(inner);
        if (outerFb != FallbackMode.NONE) {
            ParsedCall outer = parseTopLevelCall(inner);
            if (outer != null && outer.args.size() == 2
                    && matchFallbackFnName(outer.fnName) == outerFb) {
                ParsedLiteral lit = parseStaticLiteral(outer.args.get(1));
                if (lit == null) {
                    return null;
                }
                fbMode = outerFb;
                defaultVal = lit.value;
                inner = stripBalancedOuterParens(outer.args.get(0));
            }
        }

        String varName = null;
        String propCol = null;

        Matcher directM = FAST_CTX_PROP_DIRECT.matcher(inner);
        if (directM.matches()) {
            varName = directM.group(1);
            propCol = directM.group(2);
            // Bare $ctx.var without fallback is already handled by FAST_CTX_VAR above
            if (propCol == null && fbMode == FallbackMode.NONE) {
                return null;
            }
        } else {
            ParsedTernary tern = splitTopLevelTernary(inner);
            if (tern == null) {
                return null;
            }
            String condVar = extractCtxNilCheckVar(tern.cond, true);
            boolean isNotNilCheck = (condVar != null);
            if (!isNotNilCheck) {
                condVar = extractCtxNilCheckVar(tern.cond, false);
            }
            if (condVar == null) {
                return null;
            }
            String accessSide = isNotNilCheck ? tern.whenTrue : tern.whenFalse;
            String fallbackSide = isNotNilCheck ? tern.whenFalse : tern.whenTrue;
            Matcher accM = FAST_CTX_PROP_DIRECT.matcher(accessSide);
            if (!accM.matches() || !condVar.equals(accM.group(1))) {
                return null;
            }
            ParsedLiteral ternLit = parseStaticLiteral(fallbackSide);
            if (ternLit == null) {
                return null;
            }
            // If wrapped inside coalesce/ifNull, only unwrap ternary whose fallback is literally nil
            if (fbMode != FallbackMode.NONE) {
                if (ternLit.value != null) {
                    return null;
                }
            } else {
                fbMode = FallbackMode.TERNARY_NIL;
                defaultVal = ternLit.value;
            }
            varName = accM.group(1);
            propCol = accM.group(2);
        }

        Integer slot = ctxVarSlots.get(varName);
        if (slot == null) {
            return null;
        }
        if (propCol != null && pushedRowByCtxSlot != null) {
            ResolvedPushedLookup pushed = pushedRowByCtxSlot.get(slot);
            if (pushed != null) {
                Integer propColIdx = pushed.colLowerToSourceIdx.get(propCol.toLowerCase(Locale.ROOT));
                if (propColIdx != null) {
                    return new CompiledExpr(FastExprKind.PUSHED_JOIN_PROP, varName, propCol,
                            propColIdx.intValue(), slot.intValue(), false, 0, false,
                            fbMode, defaultVal, pushed, pushed.defaultGuardColIndices, null, null);
                }
            }
        }
        return new CompiledExpr(FastExprKind.CTX_PROP, varName, propCol, -1, slot.intValue(),
                false, 0, false, fbMode, defaultVal, null, null, null, trimmed);
    }

    private static String extractCtxNilCheckVar(String cond, boolean expectNotNil) {
        if (cond == null) return null;
        String cleanCond = stripBalancedOuterParens(cond);
        String op = expectNotNil ? "!=" : "==";
        int idx = cleanCond.indexOf(op);
        if (idx <= 0 || cleanCond.indexOf(op, idx + 2) >= 0) {
            return null;
        }
        String left = cleanCond.substring(0, idx).trim();
        String right = cleanCond.substring(idx + 2).trim();
        String candidate = null;
        if ("nil".equals(right)) {
            candidate = left;
        } else if ("nil".equals(left)) {
            candidate = right;
        } else {
            return null;
        }
        Matcher m = FAST_CTX_VAR.matcher(candidate);
        return m.matches() ? m.group(1) : null;
    }

    private static FallbackMode matchFallbackFnName(String exprOrFn) {
        return matchFallbackFnName(exprOrFn, false);
    }

    private static FallbackMode matchFallbackFnName(String exprOrFn, boolean ignoreCase) {
        if (exprOrFn == null) return FallbackMode.NONE;
        String check = ignoreCase ? exprOrFn.toLowerCase(Locale.ROOT) : exprOrFn;
        if (check.equals("coalesce") || (check.startsWith("coalesce") && check.length() > 8
                && !Character.isJavaIdentifierPart(check.charAt(8)))) {
            return FallbackMode.COALESCE;
        }
        String ifNullKey = ignoreCase ? "ifnull" : "ifNull";
        if (check.equals(ifNullKey) || (check.startsWith(ifNullKey) && check.length() > 6
                && !Character.isJavaIdentifierPart(check.charAt(6)))) {
            return FallbackMode.IF_NULL;
        }
        String ifBlankKey = ignoreCase ? "ifblank" : "ifBlank";
        if (check.equals(ifBlankKey) || (check.startsWith(ifBlankKey) && check.length() > 7
                && !Character.isJavaIdentifierPart(check.charAt(7)))) {
            return FallbackMode.IF_BLANK;
        }
        return FallbackMode.NONE;
    }

    private static CompiledExpr tryCompilePushedSourceLookup(String trimmed,
                                                             RowSchema schema,
                                                             Map<PushedLookupKey, ResolvedPushedLookup> pushedIndex,
                                                             Map<String, ResolvedPushedLookup> pushedByExprKey) {
        if (!trimmed.contains("sourceRow") && !trimmed.contains("sourceSql")) {
            return null;
        }
        // Preserve static lookup security checks on all sourceRow/sourceSql expressions
        if (!validateLookupCallsInExpr(trimmed).isEmpty()) {
            return null;
        }

        if (pushedByExprKey != null) {
            ResolvedPushedLookup exactKeyHit = pushedByExprKey.get(trimmed);
            if (exactKeyHit != null) {
                if (exactKeyHit.rowMode) {
                    return new CompiledExpr(FastExprKind.PUSHED_JOIN_ROW, null, null, -1, -1,
                            false, 0, false, FallbackMode.NONE, null, exactKeyHit, null, null, null);
                }
                return new CompiledExpr(FastExprKind.PUSHED_JOIN_SCALAR, null, null, exactKeyHit.scalarColIdx, -1,
                        false, 0, false, FallbackMode.NONE, null, exactKeyHit, null, null, null);
            }
        }

        FallbackMode fbMode = FallbackMode.NONE;
        Object defaultVal = null;
        int[] guardColIndices = null;
        String cur = stripBalancedOuterParens(trimmed);

        // Step 1: Optional outer fallback wrapper (Shape C): fb(<inner>, <staticLit>)
        ParsedCall outerCall = parseTopLevelCall(cur);
        if (outerCall != null) {
            FallbackMode outerFb = matchFallbackFnName(outerCall.fnName, true);
            if (outerFb != FallbackMode.NONE) {
                if (outerCall.args.size() != 2) {
                    return null;
                }
                ParsedLiteral lit = parseStaticLiteral(stripBalancedOuterParens(outerCall.args.get(1)));
                if (lit == null) {
                    return null;
                }
                fbMode = outerFb;
                defaultVal = lit.value;
                cur = stripBalancedOuterParens(outerCall.args.get(0));
            }
        }

        // Step 2: Optional single nil-guard ternary (Shapes B, C-inner, D)
        ParsedTernary tern = splitTopLevelTernary(cur);
        if (tern != null) {
            String thenPart = stripBalancedOuterParens(tern.whenTrue);
            String elsePart = stripBalancedOuterParens(tern.whenFalse);

            String callBranch;
            String fallbackBranch;
            int[] notNilIndices = parseNilGuardColumns(tern.cond, schema);
            if (notNilIndices != null) {
                guardColIndices = notNilIndices;
                callBranch = thenPart;
                fallbackBranch = elsePart;
            } else {
                int[] eqNilIndices = parseEqNilGuardColumns(tern.cond, schema);
                if (eqNilIndices == null) {
                    return null;
                }
                guardColIndices = eqNilIndices;
                callBranch = elsePart;
                fallbackBranch = thenPart;
            }

            if ("nil".equals(fallbackBranch)) {
                cur = callBranch;
            } else if (fbMode == FallbackMode.NONE) {
                // Shape D: outer nil-guard ternary wrapping inner fb(sourceSql(...), sameLit)
                ParsedLiteral ternLit = parseStaticLiteral(fallbackBranch);
                if (ternLit == null) {
                    return null;
                }
                ParsedCall innerFb = parseTopLevelCall(callBranch);
                if (innerFb == null || innerFb.args.size() != 2) {
                    return null;
                }
                FallbackMode innerFbMode = matchFallbackFnName(innerFb.fnName, true);
                if (innerFbMode == FallbackMode.NONE) {
                    return null;
                }
                ParsedLiteral innerLit = parseStaticLiteral(stripBalancedOuterParens(innerFb.args.get(1)));
                if (innerLit == null || !literalsSemanticallyEqual(ternLit.value, innerLit.value)) {
                    return null;
                }
                fbMode = innerFbMode;
                defaultVal = innerLit.value;
                cur = stripBalancedOuterParens(innerFb.args.get(0));
            } else {
                return null;
            }
        }

        // Step 3: Exact top-level sourceRow(...) or sourceSql(...) call
        ParsedCall call = parseTopLevelCall(cur);
        if (call == null || call.args.isEmpty()) {
            return null;
        }
        boolean rowMode;
        if ("sourceRow".equals(call.fnName)) {
            rowMode = true;
        } else if ("sourceSql".equals(call.fnName)) {
            rowMode = false;
        } else {
            return null;
        }
        if (rowMode && fbMode != FallbackMode.NONE) {
            return null;
        }
        String sql = parseStaticQuotedString(call.args.get(0));
        if (sql == null) {
            return null;
        }
        List<String> rawCallArgs = call.args.size() > 1
                ? call.args.subList(1, call.args.size())
                : Collections.<String>emptyList();

        ResolvedPushedLookup resolved = null;
        if (pushedIndex != null) {
            PushedLookupKey lookupKey = new PushedLookupKey(rowMode, sql.trim(), normalizePushedArgs(rawCallArgs));
            resolved = pushedIndex.get(lookupKey);
        }
        if (resolved == null && pushedByExprKey != null) {
            resolved = pushedByExprKey.get(cur.trim());
        }
        if (resolved == null || resolved.rowMode != rowMode) {
            return null;
        }
        if (rowMode) {
            return new CompiledExpr(FastExprKind.PUSHED_JOIN_ROW, null, null, -1, -1,
                    false, 0, false, FallbackMode.NONE, null, resolved, guardColIndices, null, null);
        }
        return new CompiledExpr(FastExprKind.PUSHED_JOIN_SCALAR, null, null, resolved.scalarColIdx, -1,
                false, 0, false, fbMode, defaultVal, resolved, guardColIndices, null, null);
    }

    private static boolean literalsSemanticallyEqual(Object a, Object b) {
        if (a == b) return true;
        if (a == null || b == null) return false;
        return a.equals(b);
    }

    private static int[] parseEqNilGuardColumns(String cond, RowSchema schema) {
        if (cond == null || cond.trim().isEmpty() || schema == null) {
            return null;
        }
        String cleanCond = stripBalancedOuterParens(cond);
        String[] parts = cleanCond.split("\\|\\|");
        int[] indices = new int[parts.length];
        for (int i = 0; i < parts.length; i++) {
            String clause = stripBalancedOuterParens(parts[i]);
            int eq = clause.indexOf("==");
            if (eq <= 0 || clause.indexOf("==", eq + 2) >= 0) {
                return null;
            }
            String left = clause.substring(0, eq).trim();
            String right = clause.substring(eq + 2).trim();
            String colRef;
            if ("nil".equals(right)) {
                colRef = left;
            } else if ("nil".equals(left)) {
                colRef = right;
            } else {
                return null;
            }
            if (!FAST_COL_REF.matcher(colRef).matches()) {
                return null;
            }
            Integer idx = schema.indexOf(colRef);
            if (idx == null) {
                return null;
            }
            indices[i] = idx.intValue();
        }
        return indices;
    }

    private static int[] parseNilGuardColumns(String cond, RowSchema schema) {
        if (cond == null || cond.trim().isEmpty() || schema == null) {
            return null;
        }
        String cleanCond = stripBalancedOuterParens(cond);
        String[] parts = cleanCond.split("&&");
        int[] indices = new int[parts.length];
        for (int i = 0; i < parts.length; i++) {
            String clause = stripBalancedOuterParens(parts[i]);
            int neq = clause.indexOf("!=");
            if (neq <= 0 || clause.indexOf("!=", neq + 2) >= 0) {
                return null;
            }
            String left = clause.substring(0, neq).trim();
            String right = clause.substring(neq + 2).trim();
            String colRef;
            if ("nil".equals(right)) {
                colRef = left;
            } else if ("nil".equals(left)) {
                colRef = right;
            } else {
                return null;
            }
            if (!FAST_COL_REF.matcher(colRef).matches()) {
                return null;
            }
            Integer idx = schema.indexOf(colRef);
            if (idx == null) {
                return null;
            }
            indices[i] = idx.intValue();
        }
        return indices;
    }

    private static String stripBalancedOuterParens(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        while (s.length() >= 2 && s.charAt(0) == '(' && s.charAt(s.length() - 1) == ')') {
            int depth = 0;
            char quote = 0;
            boolean escaped = false;
            boolean wrapsWhole = true;
            for (int i = 0; i < s.length(); i++) {
                char ch = s.charAt(i);
                if (quote != 0) {
                    if (escaped) {
                        escaped = false;
                    } else if (ch == '\\') {
                        escaped = true;
                    } else if (ch == quote) {
                        quote = 0;
                    }
                    continue;
                }
                if (ch == '\'' || ch == '"') {
                    quote = ch;
                    continue;
                }
                if (ch == '(') {
                    depth++;
                } else if (ch == ')') {
                    depth--;
                    if (depth == 0 && i < s.length() - 1) {
                        wrapsWhole = false;
                        break;
                    }
                }
            }
            if (wrapsWhole && depth == 0 && quote == 0) {
                s = s.substring(1, s.length() - 1).trim();
            } else {
                break;
            }
        }
        return s;
    }

    private CompiledTransformOp compileTransformOp(String spec) {
        if (spec == null || spec.trim().isEmpty()) {
            return new CompiledTransformOp(TransformKind.NOOP, false, 0, null);
        }
        String trimmed = spec.trim();
        String fnName = trimmed.toUpperCase();
        String arg = null;
        Matcher m = PARAM_FUNC.matcher(trimmed);
        if (m.matches()) {
            fnName = m.group(1).toUpperCase();
            arg = m.group(2).trim();
        }
        switch (fnName) {
            case "NULL_TO_EMPTY": return new CompiledTransformOp(TransformKind.NULL_TO_EMPTY, false, 0, null);
            case "NULL_TO_SPACE": return new CompiledTransformOp(TransformKind.NULL_TO_SPACE, false, 0, null);
            case "NULL_TO_ZERO": return new CompiledTransformOp(TransformKind.NULL_TO_ZERO, false, 0, null);
            case "NULL_TO_DEFAULT": return new CompiledTransformOp(TransformKind.NULL_TO_DEFAULT, false, 0, null);
            case "TRIM": return new CompiledTransformOp(TransformKind.TRIM, false, 0, null);
            case "UPPER": return new CompiledTransformOp(TransformKind.UPPER, false, 0, null);
            case "LOWER": return new CompiledTransformOp(TransformKind.LOWER, false, 0, null);
            case "STRIP_NUL": return new CompiledTransformOp(TransformKind.STRIP_NUL, false, 0, null);
            case "REMOVE_NEWLINE": return new CompiledTransformOp(TransformKind.REMOVE_NEWLINE, false, 0, null);
            case "EMPTY_TO_NULL": return new CompiledTransformOp(TransformKind.EMPTY_TO_NULL, false, 0, null);
            case "MASK_PHONE": return new CompiledTransformOp(TransformKind.MASK_PHONE, false, 0, null);
            case "MASK_IDCARD": return new CompiledTransformOp(TransformKind.MASK_IDCARD, false, 0, null);
            case "TO_INT": return new CompiledTransformOp(TransformKind.TO_INT, false, 0, null);
            case "TO_LONG": return new CompiledTransformOp(TransformKind.TO_LONG, false, 0, null);
            case "TO_DECIMAL": {
                boolean hasScale = arg != null && !arg.isEmpty();
                int scale = hasScale ? Integer.parseInt(arg) : 0;
                return new CompiledTransformOp(TransformKind.TO_DECIMAL, hasScale, scale, null);
            }
            case "YUAN_TO_FEN": return new CompiledTransformOp(TransformKind.YUAN_TO_FEN, false, 0, null);
            case "FEN_TO_YUAN": return new CompiledTransformOp(TransformKind.FEN_TO_YUAN, false, 0, null);
            case "STRIP_TRAILING_ZERO": return new CompiledTransformOp(TransformKind.STRIP_TRAILING_ZERO, false, 0, null);
            case "ZERO_TO_NULL": return new CompiledTransformOp(TransformKind.ZERO_TO_NULL, false, 0, null);
            case "FORMAT_DATE": {
                DateTimeFormatter fmt = (arg != null && !arg.isEmpty())
                        ? getOrCompileDateFmt(arg) : DEFAULT_DT;
                return new CompiledTransformOp(TransformKind.FORMAT_DATE, false, 0, fmt);
            }
            default:
                return new CompiledTransformOp(TransformKind.NOOP, false, 0, null);
        }
    }

    public TransformResult transformRow(
            RowData sourceRow,
            RowSchema sourceSchema,
            MappingJobDsl dsl,
            Map<String, List<ColumnMeta>> targetColMetasByTargetId,
            TypeMapper targetTypeMapper,
            TransformContext runtimeCtx) {
        return transformRow(sourceRow, sourceSchema, dsl, targetColMetasByTargetId, targetTypeMapper, runtimeCtx, null);
    }

    public TransformResult transformRow(
            RowData sourceRow,
            RowSchema sourceSchema,
            MappingJobDsl dsl,
            Map<String, List<ColumnMeta>> targetColMetasByTargetId,
            TypeMapper targetTypeMapper,
            TransformContext runtimeCtx,
            PreparedTransformPlan plan) {
        final TransformResult result = new TransformResult();
        transformRowInto(sourceRow, sourceSchema, dsl, targetColMetasByTargetId, targetTypeMapper,
                runtimeCtx, plan, null, new TargetRowSink() {
                    @Override
                    public void accept(String targetKey, TargetRow row) {
                        result.addTargetRow(targetKey, row);
                    }
                    @Override
                    public void onSkipped(String targetKey) {
                        result.incrementSkipped(targetKey);
                    }
                });
        return result;
    }

    public void transformRowInto(
            RowData sourceRow,
            RowSchema sourceSchema,
            MappingJobDsl dsl,
            Map<String, List<ColumnMeta>> targetColMetasByTargetId,
            TypeMapper targetTypeMapper,
            TransformContext runtimeCtx,
            PreparedTransformPlan plan,
            ReusableRowEnv reusableEnv,
            TargetRowSink sink) {

        PreparedTransformPlan activePlan = plan != null
                ? plan : preparePlan(sourceSchema, dsl, targetColMetasByTargetId);

        ReusableRowEnv env = reusableEnv;
        if (activePlan.needsAviatorEnv || activePlan.hasActiveContextVars) {
            if (env == null) {
                env = activePlan.newReusableEnv();
            }
            env.reset(sourceRow, runtimeCtx);

            // 1. Evaluate row-level contextVars (e.g. $ctx.newUserId = seqNext('sys_user_account'))
            for (int i = 0; i < activePlan.contextVars.length; i++) {
                CompiledContextVar cv = activePlan.contextVars[i];
                if (cv.skipEval) {
                    continue;
                }
                Object val;
                try {
                    val = evalCompiledExpr(cv.expr, sourceRow, env, runtimeCtx, null);
                } catch (RuntimeException ex) {
                    String firstTargetTable = activePlan.targets.length > 0 ? activePlan.targets[0].tableName : "UNKNOWN";
                    String msg = "[上下文变量 $ctx." + cv.name + "] 表达式求值失败："
                            + humanizeTransformError(ex) + formatExprSnippet(cv.rawExpr);
                    throw new TransformRowException(firstTargetTable, null, "TRANSFORM_ERR", msg, null, ex);
                }
                env.putCtxVar(i, cv.name, val);
            }
        }

        // 2. Record cross-job old_id -> new_id mapping if configured (supports Long and String/UUID new keys)
        if (activePlan.idMapEnabled && runtimeCtx.getIdMapStore() != null) {
            Object oldKey;
            try {
                oldKey = evalCompiledExpr(activePlan.idMapOldKeyExpr, sourceRow, env, runtimeCtx, null);
            } catch (RuntimeException ex) {
                String firstTargetTable = activePlan.targets.length > 0 ? activePlan.targets[0].tableName : "UNKNOWN";
                String msg = "[ID映射键 oldKey] 表达式求值失败："
                        + humanizeTransformError(ex) + formatExprSnippet(activePlan.rawIdMapOldKeyExpr);
                throw new TransformRowException(firstTargetTable, null, "TRANSFORM_ERR", msg, null, ex);
            }
            Object newKey;
            try {
                newKey = evalCompiledExpr(activePlan.idMapNewKeyExpr, sourceRow, env, runtimeCtx, null);
            } catch (RuntimeException ex) {
                String firstTargetTable = activePlan.targets.length > 0 ? activePlan.targets[0].tableName : "UNKNOWN";
                String msg = "[ID映射键 newKey] 表达式求值失败："
                        + humanizeTransformError(ex) + formatExprSnippet(activePlan.rawIdMapNewKeyExpr);
                throw new TransformRowException(firstTargetTable, null, "TRANSFORM_ERR", msg, null, ex);
            }
            if (oldKey != null && newKey != null) {
                runtimeCtx.getIdMapStore().putValue(activePlan.idMapDomain, String.valueOf(oldKey), newKey);
            }
        }

        boolean stripNul = activePlan.stripNul;

        // 3. Emit rows for each configured target table (1:1 or 1:N or M:N)
        for (int t = 0; t < activePlan.targets.length; t++) {
            CompiledTargetPlan tPlan = activePlan.targets[t];
            if (tPlan.routeCondition != null) {
                Object cond;
                try {
                    cond = evalCompiledExpr(tPlan.routeCondition, sourceRow, env, runtimeCtx, null);
                } catch (RuntimeException ex) {
                    String msg = "[表 " + tPlan.tableName + " 路由条件] 表达式求值失败："
                            + humanizeTransformError(ex) + formatExprSnippet(tPlan.rawRouteCondition);
                    throw new TransformRowException(tPlan.tableName, null, "TRANSFORM_ERR", msg, null, ex);
                }
                if (!isTruthyValue(cond)) {
                    sink.onSkipped(tPlan.targetKey);
                    continue;
                }
            }

            if (!tPlan.explodeEnabled) {
                TargetRow emitted = buildTargetRow(tPlan, sourceRow, sourceSchema, env, runtimeCtx, stripNul, targetTypeMapper);
                sink.accept(tPlan.targetKey, emitted);
            } else {
                List<ExplodedEntry> explodedItems = resolveExplodedItems(tPlan.rowExplode, sourceRow, sourceSchema);
                if (explodedItems.isEmpty()) {
                    sink.onSkipped(tPlan.targetKey);
                } else {
                    for (int eIdx = 0; eIdx < explodedItems.size(); eIdx++) {
                        ExplodedEntry entry = explodedItems.get(eIdx);
                        if (env != null) {
                            env.setExplodeItem(tPlan.explodeItemAlias, entry.value, eIdx, entry.sourceCol);
                        }
                        TargetRow emitted = buildTargetRow(tPlan, sourceRow, sourceSchema, env, runtimeCtx, stripNul, targetTypeMapper);
                        sink.accept(tPlan.targetKey, emitted);
                    }
                    if (env != null) {
                        env.clearExplodeItem();
                    }
                }
            }
        }
    }

    private TargetRow buildTargetRow(CompiledTargetPlan tPlan, RowData sourceRow, RowSchema sourceSchema,
                                     ReusableRowEnv env, TransformContext runtimeCtx, boolean stripNul,
                                     TypeMapper targetTypeMapper) {
        CompiledFieldPlan[] fields = tPlan.fields;
        int mSize = fields.length;
        Object[] values = new Object[mSize];
        int[] order = tPlan.evalOrder;
        boolean boundTargetRow = tPlan.usesTargetRowInAviator && env != null;
        if (boundTargetRow) {
            env.bindTargetRow(tPlan.targetColIndex, values);
        }
        RuntimeException firstColError = null;
        String firstErrType = null;
        String firstFailedCol = null;
        String firstErrMsg = null;
        int extraColErrors = 0;
        try {
            for (int step = 0; step < mSize; step++) {
                int i = (order != null) ? order[step] : step;
                CompiledFieldPlan fp = fields[i];
                Object rawVal = null;
                boolean inTypeConvert = false;
                try {
                    rawVal = resolveCompiledField(fp, sourceRow, sourceSchema, env, runtimeCtx, stripNul, targetTypeMapper, values);
                    if (fp.targetColMeta != null && targetTypeMapper != null) {
                        inTypeConvert = true;
                        rawVal = targetTypeMapper.convertForTarget(rawVal, fp.targetColMeta, fp.convertOptions);
                    }
                    if (rawVal == null && tPlan.enableClientNotNullPrecheck && fp.targetColMeta != null
                            && !fp.targetColMeta.isNullable()
                            && !fp.targetColMeta.isAutoIncrement()
                            && (fp.targetColMeta.getDefaultValue() == null || fp.targetColMeta.getDefaultValue().trim().isEmpty())) {
                        if (firstColError == null) {
                            firstColError = new IllegalArgumentException(
                                    "Target column [" + fp.targetColMeta.getName() + "] is NOT NULL (client pre-check)");
                            firstErrType = "NOT_NULL";
                            firstFailedCol = fp.targetColMeta.getName();
                            firstErrMsg = "[字段 " + fp.targetColMeta.getName() + "] 非空校验失败：" + firstColError.getMessage();
                        } else {
                            extraColErrors++;
                        }
                    }
                    values[i] = rawVal;
                } catch (RuntimeException colEx) {
                    values[i] = rawVal;
                    if (firstColError == null) {
                        String colName = !fp.targetCol.isEmpty() ? fp.targetCol : ("#" + i);
                        firstColError = colEx;
                        firstFailedCol = colName;
                        if (inTypeConvert) {
                            String typeLabel = (fp.targetColMeta != null && fp.targetColMeta.getNativeType() != null
                                    && !fp.targetColMeta.getNativeType().isEmpty())
                                    ? (" -> " + fp.targetColMeta.getNativeType()) : "";
                            firstErrMsg = "[字段 " + colName + typeLabel + "] 类型转换失败：" + humanizeTransformError(colEx);
                        } else if (fp.mode == FieldMode.EXPR) {
                            firstErrMsg = "[字段 " + colName + "] 表达式求值失败："
                                    + humanizeTransformError(colEx) + formatExprSnippet(fp.rawExpr);
                        } else {
                            firstErrMsg = "[字段 " + colName + "] 字段转换失败：" + humanizeTransformError(colEx);
                        }
                    } else {
                        extraColErrors++;
                    }
                }
            }
        } finally {
            if (boundTargetRow) {
                env.clearTargetRow();
            }
        }
        if (firstColError != null) {
            String rawOrig = firstColError.getMessage() != null ? firstColError.getMessage() : firstColError.toString();
            String finalMsg = firstErrMsg != null ? firstErrMsg : rawOrig;
            if (extraColErrors > 0) {
                finalMsg = finalMsg + "（本行另有 " + extraColErrors + " 个字段同时报错）";
            }
            String errType = firstErrType != null
                    ? firstErrType
                    : (rawOrig.toLowerCase(Locale.ROOT).contains("exceeds column") ? "LENGTH_EXCEED" : "TRANSFORM_ERR");
            throw new TransformRowException(tPlan.tableName, values, errType, finalMsg, firstFailedCol, firstColError);
        }
        // Lazy sourcePk & sourceRowSnapshot: only materialize if this row hits a write error
        return new TargetRow(sourceRow.getSourcePk(), sourceRow, sourceSchema, values);
    }

    private Object evalCompiledExpr(CompiledExpr ce, RowData row, ReusableRowEnv env, TransformContext ctx, Object[] targetValues) {
        if (ce == null) {
            return null;
        }
        switch (ce.kind) {
            case NONE: return null;
            case SNOWFLAKE: return Long.valueOf(snowflake.nextId());
            case UUID: return fastUuid4();
            case UUID32: return fastUuid4Compact();
            case UUID7: return fastUuid7();
            case UUID7_32: return fastUuid7Compact();
            case NOW: return LocalDateTime.now();
            case SEQ_NEXT: {
                SequenceBlockAllocator.ThreadLocalSequence seq = ctx != null ? ctx.getSequenceView() : null;
                if (seq == null) {
                    throw new IllegalStateException("Sequence allocator not initialized in runtime context");
                }
                return Long.valueOf(seq.nextId(ce.arg1));
            }
            case TABLE_SEQ: {
                TableSequenceProvider provider = ctx != null ? ctx.getTableSequenceProvider() : null;
                if (provider == null) {
                    throw new IllegalStateException("业务序列表发号器未初始化，请先在项目工作台配置「业务序列表」");
                }
                TableSequenceAllocation alloc = provider.nextAllocation(ce.arg1);
                if (ce.hasPadWidth) {
                    return formatTableSeqValue(alloc.getPrefix(), alloc.getValue(), ce.padWidth);
                }
                if (alloc.hasFormatting()) {
                    return formatTableSeqValue(alloc.getPrefix(), alloc.getValue(), alloc.getPadWidth());
                }
                return Long.valueOf(alloc.getValue());
            }
            case CTX_VAR:
                return env != null ? env.getCtxSlot(ce.ctxVarSlot) : null;
            case CTX_PROP: {
                Object ctxVal = env != null ? env.getCtxSlot(ce.ctxVarSlot) : null;
                if (ce.propCol == null) {
                    return applyFallback(ctxVal, ce.fallbackMode, ce.defaultVal);
                }
                if (ctxVal == null) {
                    return applyNullContainerFallback(ce.fallbackMode, ce.defaultVal);
                }
                if (ctxVal instanceof Map) {
                    Object propVal = ((Map<?, ?>) ctxVal).get(ce.propCol);
                    return applyPropertyFallback(propVal, ce.fallbackMode, ce.defaultVal);
                }
                // Rare non-Map $ctx bean property access: fall back cleanly to Aviator
                if (ce.rawExpr != null) {
                    Map<String, Object> miniEnv = Collections.<String, Object>singletonMap(
                            "$ctx", Collections.<String, Object>singletonMap(ce.arg1, ctxVal));
                    return getOrCompileExpr(ce.rawExpr).execute(miniEnv);
                }
                return null;
            }
            case COL_REF:
                return ce.sourceColIdx >= 0 ? row.get(ce.sourceColIdx) : null;
            case TRIM_COL: {
                Object v = ce.sourceColIdx >= 0 ? row.get(ce.sourceColIdx) : null;
                return v == null ? null : String.valueOf(v).trim();
            }
            case ID_LOOKUP: {
                Object found = null;
                if (ctx != null && ctx.getIdMapStore() != null && ce.sourceColIdx >= 0) {
                    Object oldKey = row.get(ce.sourceColIdx);
                    if (oldKey != null) {
                        String keyStr = String.valueOf(oldKey);
                        if (ce.trimArg) {
                            keyStr = keyStr.trim();
                        }
                        found = ctx.getIdMapStore().getValue(ce.arg1, keyStr);
                    }
                }
                return applyFallback(found, ce.fallbackMode, ce.defaultVal);
            }
            case PUSHED_JOIN_ROW: {
                ResolvedPushedLookup pushed = ce.pushedLookup;
                if (!isPushedJoinMatched(row, pushed.presenceColIdx, ce.guardColIndices)) {
                    return null;
                }
                String[] names = pushed.outputColNames;
                int[] indices = pushed.outputColIndices;
                LinkedHashMap<String, Object> map = new LinkedHashMap<String, Object>(Math.max(4, names.length * 2));
                for (int i = 0; i < names.length; i++) {
                    map.put(names[i], row.get(indices[i]));
                }
                return new TargetLookupCache.CaseInsensitiveRowMap(map);
            }
            case PUSHED_JOIN_SCALAR: {
                ResolvedPushedLookup pushed = ce.pushedLookup;
                Object val = isPushedJoinMatched(row, pushed.presenceColIdx, ce.guardColIndices)
                        ? row.get(ce.sourceColIdx)
                        : null;
                return applyFallback(val, ce.fallbackMode, ce.defaultVal);
            }
            case PUSHED_JOIN_PROP: {
                ResolvedPushedLookup pushed = ce.pushedLookup;
                if (!isPushedJoinMatched(row, pushed.presenceColIdx, ce.guardColIndices)) {
                    return applyNullContainerFallback(ce.fallbackMode, ce.defaultVal);
                }
                Object propVal = ce.sourceColIdx >= 0 ? row.get(ce.sourceColIdx) : null;
                return applyPropertyFallback(propVal, ce.fallbackMode, ce.defaultVal);
            }
            case TGT_COL_REF: {
                Object val = (targetValues != null && ce.tgtColSlot >= 0 && ce.tgtColSlot < targetValues.length)
                        ? targetValues[ce.tgtColSlot] : null;
                return applyFallback(val, ce.fallbackMode, ce.defaultVal);
            }
            case TGT_DICT: {
                Object srcVal = (targetValues != null && ce.tgtColSlot >= 0 && ce.tgtColSlot < targetValues.length)
                        ? targetValues[ce.tgtColSlot] : null;
                if (ctx != null && srcVal != null) {
                    String mapped = ctx.lookupDict(ce.arg1, String.valueOf(srcVal), null);
                    if (mapped != null) {
                        return mapped;
                    }
                }
                return ce.defaultProducer != null ? ce.defaultProducer.eval(row, targetValues, env) : null;
            }
            case TGT_DECODE:
                return ce.tgtDecode != null ? ce.tgtDecode.eval(row, targetValues, env) : null;
            case TGT_RULE_CHAIN:
                return ce.tgtRuleChain != null ? ce.tgtRuleChain.eval(row, targetValues, env) : null;
            case AVIATOR:
            default:
                return ce.aviatorExpr != null ? ce.aviatorExpr.execute(env) : null;
        }
    }

    private static boolean isPushedJoinMatched(RowData row, int presenceColIdx, int[] guardColIndices) {
        if (guardColIndices != null) {
            for (int i = 0; i < guardColIndices.length; i++) {
                if (row.get(guardColIndices[i]) == null) {
                    return false;
                }
            }
        }
        return row.get(presenceColIdx) != null;
    }

    private static Object applyFallback(Object val, FallbackMode mode, Object defaultVal) {
        switch (mode) {
            case TERNARY_NIL:
            case IF_NULL:
                return val != null ? val : defaultVal;
            case IF_BLANK:
                return !isBlankValue(val) ? val : defaultVal;
            case COALESCE:
                if (val != null && !"".equals(val)) {
                    return val;
                }
                return (defaultVal != null && !"".equals(defaultVal)) ? defaultVal : null;
            case NONE:
            default:
                return val;
        }
    }

    private static Object applyNullContainerFallback(FallbackMode mode, Object defaultVal) {
        switch (mode) {
            case TERNARY_NIL:
            case IF_NULL:
            case IF_BLANK:
                return defaultVal;
            case COALESCE:
                return (defaultVal != null && !"".equals(defaultVal)) ? defaultVal : null;
            case NONE:
            default:
                return null;
        }
    }

    private static Object applyPropertyFallback(Object propVal, FallbackMode mode, Object defaultVal) {
        switch (mode) {
            case IF_NULL:
                return propVal != null ? propVal : defaultVal;
            case IF_BLANK:
                return !isBlankValue(propVal) ? propVal : defaultVal;
            case COALESCE:
                if (propVal != null && !"".equals(propVal)) {
                    return propVal;
                }
                return (defaultVal != null && !"".equals(defaultVal)) ? defaultVal : null;
            case TERNARY_NIL:
            case NONE:
            default:
                return propVal;
        }
    }

    private static final class ExplodedEntry {
        final Object value;
        final String sourceCol;

        ExplodedEntry(Object value, String sourceCol) {
            this.value = value;
            this.sourceCol = sourceCol;
        }
    }

    private List<ExplodedEntry> resolveExplodedItems(MappingJobDsl.RowExplodeSpec explode, RowData row, RowSchema schema) {
        if (explode == null || !explode.isEnabled()) {
            return Collections.singletonList(new ExplodedEntry(null, null));
        }
        List<ExplodedEntry> items = new ArrayList<ExplodedEntry>();
        if ("SPLIT_STR".equalsIgnoreCase(explode.getMode())) {
            if (explode.getSourceCols() != null && !explode.getSourceCols().isEmpty()) {
                Object val = getSourceVal(explode.getSourceCols().get(0), row, schema);
                if (val != null) {
                    String delim = explode.getDelimiter() != null ? explode.getDelimiter() : ",";
                    for (String part : String.valueOf(val).split(Pattern.quote(delim))) {
                        String trimmed = part.trim();
                        if (!explode.isSkipEmpty() || !trimmed.isEmpty()) {
                            items.add(new ExplodedEntry(trimmed, null));
                        }
                    }
                }
            }
        } else {
            // COLUMNS mode: e.g. [u.MOBILE_1, u.MOBILE_2]
            if (explode.getSourceCols() != null) {
                for (String col : explode.getSourceCols()) {
                    Object val = getSourceVal(col, row, schema);
                    boolean empty = val == null || String.valueOf(val).trim().isEmpty();
                    if (!explode.isSkipEmpty() || !empty) {
                        items.add(new ExplodedEntry(val, col));
                    }
                }
            }
        }
        return items;
    }

    private Object resolveCompiledField(CompiledFieldPlan fp, RowData row, RowSchema schema,
                                        ReusableRowEnv env, TransformContext ctx, boolean stripNul,
                                        TypeMapper targetTypeMapper, Object[] targetValues) {
        Object val;
        switch (fp.mode) {
            case CONST:
                val = fp.constVal;
                break;
            case EXPR:
                val = evalCompiledExpr(fp.expr, row, env, ctx, targetValues);
                break;
            case DICT: {
                Object src = fp.sourceColIdx >= 0 ? row.get(fp.sourceColIdx) : getSourceVal(fp.sourceCol, row, schema);
                val = ctx.lookupDict(fp.dictCode, src != null ? String.valueOf(src) : null, fp.defaultVal);
                break;
            }
            case DIRECT:
            default:
                val = fp.sourceColIdx >= 0 ? row.get(fp.sourceColIdx) : getSourceVal(fp.sourceCol, row, schema);
                break;
        }

        if (val == null && fp.hasDefaultVal) {
            val = fp.defaultVal;
        }
        if (val instanceof String && stripNul) {
            String s = (String) val;
            if (s.indexOf('\0') >= 0) {
                val = s.replace("\0", "");
            }
        }
        if (fp.normalOps != null) {
            for (int i = 0; i < fp.normalOps.length; i++) {
                val = applyCompiledTransform(fp.normalOps[i], val, fp.targetColMeta, fp.defaultVal, targetTypeMapper);
            }
        }
        // Re-apply defaultVal if normalOps (e.g. EMPTY_TO_NULL / ZERO_TO_NULL) turned the value into null
        if (val == null && fp.hasDefaultVal) {
            val = fp.defaultVal;
        }
        if (fp.fallbackOps != null) {
            for (int i = 0; i < fp.fallbackOps.length; i++) {
                val = applyCompiledTransform(fp.fallbackOps[i], val, fp.targetColMeta, fp.defaultVal, targetTypeMapper);
            }
        }
        return val;
    }

    private Object applyCompiledTransform(CompiledTransformOp op, Object val, ColumnMeta targetCol,
                                          String fieldDefaultVal, TypeMapper targetTypeMapper) {
        switch (op.kind) {
            case NULL_TO_EMPTY:
                return val == null ? "" : val;
            case NULL_TO_SPACE:
                return (val == null || (val instanceof String && ((String) val).isEmpty())) ? " " : val;
            case NULL_TO_ZERO:
                return (val == null || (val instanceof String && ((String) val).trim().isEmpty())) ? Integer.valueOf(0) : val;
            case NULL_TO_DEFAULT:
                return applyNullToDefault(val, targetCol, fieldDefaultVal, targetTypeMapper);
            default:
                break;
        }
        if (val == null) {
            return null;
        }
        switch (op.kind) {
            case TRIM: return String.valueOf(val).trim();
            case UPPER: return String.valueOf(val).toUpperCase();
            case LOWER: return String.valueOf(val).toLowerCase();
            case STRIP_NUL: return String.valueOf(val).replace("\0", "");
            case REMOVE_NEWLINE:
                return String.valueOf(val).replace("\r\n", "").replace("\n", "").replace("\r", "");
            case EMPTY_TO_NULL: return String.valueOf(val).trim().isEmpty() ? null : val;
            case MASK_PHONE: return maskPhone(String.valueOf(val));
            case MASK_IDCARD: return maskIdCard(String.valueOf(val));
            case TO_INT: {
                BigDecimal bd = GenericTypeMapper.parseBigDecimal(String.valueOf(val));
                return bd != null ? Integer.valueOf(toIntExactRounded(bd, "TO_INT")) : null;
            }
            case TO_LONG: {
                BigDecimal bd = GenericTypeMapper.parseBigDecimal(String.valueOf(val));
                return bd != null ? Long.valueOf(toLongExactRounded(bd, "TO_LONG")) : null;
            }
            case TO_DECIMAL: {
                BigDecimal bd = GenericTypeMapper.parseBigDecimal(String.valueOf(val));
                if (bd == null) return null;
                return op.hasScaleArg ? bd.setScale(op.scaleArg, RoundingMode.HALF_UP) : bd;
            }
            case YUAN_TO_FEN: {
                BigDecimal bd = GenericTypeMapper.parseBigDecimal(String.valueOf(val));
                return bd != null ? Long.valueOf(toLongExactRounded(bd.multiply(HUNDRED), "YUAN_TO_FEN")) : null;
            }
            case FEN_TO_YUAN: {
                BigDecimal bd = GenericTypeMapper.parseBigDecimal(String.valueOf(val));
                return bd != null ? bd.divide(HUNDRED, 2, RoundingMode.HALF_UP) : null;
            }
            case STRIP_TRAILING_ZERO: {
                if (val instanceof BigDecimal) {
                    BigDecimal stripped = ((BigDecimal) val).stripTrailingZeros();
                    return stripped.compareTo(BigDecimal.ZERO) == 0 ? "0" : stripped.toPlainString();
                }
                if (val instanceof Double || val instanceof Float) {
                    double d = ((Number) val).doubleValue();
                    if (Double.isNaN(d) || Double.isInfinite(d)) return String.valueOf(val);
                    BigDecimal stripped = BigDecimal.valueOf(d).stripTrailingZeros();
                    return stripped.compareTo(BigDecimal.ZERO) == 0 ? "0" : stripped.toPlainString();
                }
                String s = String.valueOf(val).trim();
                if (s.isEmpty()) return val;
                try {
                    BigDecimal bd = GenericTypeMapper.parseBigDecimal(s);
                    if (bd != null) {
                        BigDecimal stripped = bd.stripTrailingZeros();
                        return stripped.compareTo(BigDecimal.ZERO) == 0 ? "0" : stripped.toPlainString();
                    }
                } catch (NumberFormatException ignored) {
                }
                return val;
            }
            case ZERO_TO_NULL: {
                if (val instanceof Number) {
                    if (val instanceof BigDecimal) {
                        return ((BigDecimal) val).compareTo(BigDecimal.ZERO) == 0 ? null : val;
                    }
                    return ((Number) val).doubleValue() == 0.0d ? null : val;
                }
                String s = String.valueOf(val).trim();
                if (s.isEmpty()) return val;
                try {
                    BigDecimal bd = GenericTypeMapper.parseBigDecimal(s);
                    if (bd != null && bd.compareTo(BigDecimal.ZERO) == 0) {
                        return null;
                    }
                } catch (NumberFormatException ignored) {
                }
                return val;
            }
            case FORMAT_DATE:
                return formatTemporalWithFormatter(val, op.dateFmt);
            default:
                return val;
        }
    }

    private Object formatTemporalValue(Object val, String pattern) {
        DateTimeFormatter fmt = (pattern != null && !pattern.trim().isEmpty())
                ? getOrCompileDateFmt(pattern.trim())
                : DEFAULT_DT;
        return formatTemporalWithFormatter(val, fmt);
    }

    private Object formatTemporalWithFormatter(Object val, DateTimeFormatter fmt) {
        if (val == null) return null;
        if (val instanceof String && ((String) val).trim().isEmpty()) {
            return null;
        }
        DateTimeFormatter effectiveFmt = fmt != null ? fmt : DEFAULT_DT;
        if (val instanceof LocalDateTime) {
            return ((LocalDateTime) val).format(effectiveFmt);
        }
        if (val instanceof Timestamp) {
            return ((Timestamp) val).toLocalDateTime().format(effectiveFmt);
        }
        if (val instanceof LocalDate) {
            LocalDate ld = (LocalDate) val;
            try {
                return ld.format(effectiveFmt);
            } catch (Exception ignored) {
                return ld.atStartOfDay().format(effectiveFmt);
            }
        }
        if (val instanceof Date) {
            LocalDate ld = ((Date) val).toLocalDate();
            try {
                return ld.format(effectiveFmt);
            } catch (Exception ignored) {
                return ld.atStartOfDay().format(effectiveFmt);
            }
        }
        if (val instanceof LocalTime) {
            return ((LocalTime) val).format(effectiveFmt);
        }
        if (val instanceof Time) {
            return ((Time) val).toLocalTime().format(effectiveFmt);
        }
        if (val instanceof java.util.Date) {
            return new Timestamp(((java.util.Date) val).getTime()).toLocalDateTime().format(effectiveFmt);
        }
        try {
            LocalDateTime parsed = GenericTypeMapper.parseLocalDateTime(val, null);
            if (parsed != null) {
                return parsed.format(effectiveFmt);
            }
        } catch (Exception ignored) {
            try {
                LocalTime parsedTime = GenericTypeMapper.parseLocalTime(val, null);
                if (parsedTime != null) {
                    return parsedTime.format(effectiveFmt);
                }
            } catch (Exception ignored2) {
            }
        }
        return String.valueOf(val);
    }

    private static int toIntExactRounded(BigDecimal bd, String opName) {
        try {
            return bd.setScale(0, RoundingMode.HALF_UP).intValueExact();
        } catch (ArithmeticException ex) {
            throw new IllegalArgumentException(opName + " integer overflow, value=" + bd.toPlainString(), ex);
        }
    }

    private static long toLongExactRounded(BigDecimal bd, String opName) {
        try {
            return bd.setScale(0, RoundingMode.HALF_UP).longValueExact();
        } catch (ArithmeticException ex) {
            throw new IllegalArgumentException(opName + " long overflow, value=" + bd.toPlainString(), ex);
        }
    }

    private static Object applyNullToDefault(Object val, ColumnMeta targetCol,
                                             String fieldDefaultVal, TypeMapper targetTypeMapper) {
        CanonicalType ct = resolveCanonicalType(targetCol);
        boolean emptyStringIsNull = treatsEmptyStringAsNull(targetTypeMapper, targetCol);
        boolean isEmpty;
        if (val == null) {
            isEmpty = true;
        } else if (val instanceof String) {
            String s = (String) val;
            if (ct == CanonicalType.STRING || ct == CanonicalType.TEXT) {
                isEmpty = s.isEmpty();
            } else {
                isEmpty = s.trim().isEmpty();
            }
        } else {
            isEmpty = false;
        }
        if (!isEmpty) {
            return val;
        }
        // 1. Prefer explicit field-level defaultVal (when non-null; avoid empty string on Oracle/DM)
        if (fieldDefaultVal != null) {
            if (!fieldDefaultVal.isEmpty()) {
                return fieldDefaultVal;
            }
            if (!emptyStringIsNull && (ct == CanonicalType.STRING || ct == CanonicalType.TEXT)) {
                return "";
            }
        }
        // 2. Prefer target column's database default value when it is a safe literal/current-time expression
        if (targetCol != null && targetCol.getDefaultValue() != null) {
            Object dbDef = parseDbDefaultValue(targetCol.getDefaultValue(), ct, emptyStringIsNull);
            if (dbDef != null) {
                return dbDef;
            }
        }
        // 3. Fall back to type-safe default (only inject " " on Oracle/DM where "" == NULL)
        switch (ct) {
            case TINYINT:
            case SMALLINT:
            case INT:
                return Integer.valueOf(0);
            case BIGINT:
                return Long.valueOf(0L);
            case DECIMAL:
                return BigDecimal.ZERO;
            case FLOAT:
                return Float.valueOf(0.0f);
            case DOUBLE:
                return Double.valueOf(0.0d);
            case BOOLEAN:
                return Boolean.FALSE;
            case DATE:
                return LocalDate.of(1970, 1, 1);
            case TIME:
                return LocalTime.of(0, 0, 0);
            case TIMESTAMP:
            case TIMESTAMPTZ:
                return LocalDateTime.of(1970, 1, 1, 0, 0, 0);
            case BYTES:
            case BLOB:
                return new byte[0];
            case STRING:
            case TEXT:
            default:
                return " ";
        }
    }

    private static boolean treatsEmptyStringAsNull(TypeMapper targetTypeMapper, ColumnMeta targetCol) {
        if (targetTypeMapper != null) {
            String cls = targetTypeMapper.getClass().getName().toLowerCase();
            if (cls.contains("oracle") || cls.contains(".dm.") || cls.contains("dm8")) {
                return true;
            }
        }
        if (targetCol != null && targetCol.getNativeType() != null) {
            String nt = targetCol.getNativeType().toUpperCase();
            if (nt.startsWith("VARCHAR2") || nt.startsWith("NVARCHAR2")) {
                return true;
            }
        }
        return false;
    }

    private static Object parseDbDefaultValue(String rawDefault, CanonicalType ct, boolean emptyStringIsNull) {
        if (rawDefault == null) {
            return null;
        }
        String s = rawDefault.trim();
        if (s.isEmpty() || "NULL".equalsIgnoreCase(s)) {
            return null;
        }
        // Strip balanced outer wrapping parentheses like (0) or ('N/A')
        while (hasBalancedOuterParens(s)) {
            String inner = s.substring(1, s.length() - 1).trim();
            if (inner.isEmpty()) {
                return null;
            }
            s = inner;
        }
        // Strip PostgreSQL / openGauss ::type cast suffix (e.g. 'active'::character varying)
        s = PG_DEFAULT_CAST_PATTERN.matcher(s).replaceFirst("").trim();
        if (s.isEmpty() || "NULL".equalsIgnoreCase(s)) {
            return null;
        }
        // Single-quoted SQL string literal
        if (s.length() >= 2 && s.startsWith("'") && s.endsWith("'")) {
            String unquoted = s.substring(1, s.length() - 1).replace("''", "'");
            if (unquoted.isEmpty() && emptyStringIsNull) {
                return null;
            }
            return unquoted;
        }
        String upper = s.toUpperCase();
        if ("CURRENT_TIMESTAMP".equals(upper) || "NOW()".equals(upper) || "SYSDATE".equals(upper)
                || "SYSTIMESTAMP".equals(upper) || "LOCALTIMESTAMP".equals(upper) || "GETDATE()".equals(upper)) {
            if (ct == CanonicalType.DATE) return LocalDate.now();
            if (ct == CanonicalType.TIME) return LocalTime.now();
            if (ct == CanonicalType.TIMESTAMP || ct == CanonicalType.TIMESTAMPTZ) return LocalDateTime.now();
            return null;
        }
        if ("CURRENT_DATE".equals(upper) || "CURDATE()".equals(upper)) {
            if (ct == CanonicalType.DATE) return LocalDate.now();
            if (ct == CanonicalType.TIMESTAMP || ct == CanonicalType.TIMESTAMPTZ) return LocalDate.now().atStartOfDay();
            return null;
        }
        if ("TRUE".equals(upper) || "B'1'".equals(upper)) {
            return ct == CanonicalType.BOOLEAN ? Boolean.TRUE : s;
        }
        if ("FALSE".equals(upper) || "B'0'".equals(upper)) {
            return ct == CanonicalType.BOOLEAN ? Boolean.FALSE : s;
        }
        if (NUMERIC_DEFAULT_PATTERN.matcher(s).matches()) {
            return s;
        }
        return null;
    }

    private static boolean hasBalancedOuterParens(String s) {
        if (s == null || s.length() < 2 || s.charAt(0) != '(' || s.charAt(s.length() - 1) != ')') {
            return false;
        }
        int depth = 0;
        boolean inQuote = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (inQuote) {
                if (c == '\'') {
                    if (i + 1 < s.length() && s.charAt(i + 1) == '\'') {
                        i++;
                    } else {
                        inQuote = false;
                    }
                }
            } else if (c == '\'') {
                inQuote = true;
            } else if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
                if (depth == 0 && i < s.length() - 1) {
                    return false;
                }
            }
        }
        return depth == 0 && !inQuote;
    }

    private static CanonicalType resolveCanonicalType(ColumnMeta targetCol) {
        if (targetCol == null) {
            return CanonicalType.STRING;
        }
        if (targetCol.getCanonicalType() != null) {
            return targetCol.getCanonicalType();
        }
        String nt = targetCol.getNativeType() != null ? targetCol.getNativeType().toUpperCase() : "";
        if (nt.contains("TIMESTAMP") || "DATETIME".equals(nt)) return CanonicalType.TIMESTAMP;
        if ("DATE".equals(nt)) return CanonicalType.DATE;
        if ("TIME".equals(nt)) return CanonicalType.TIME;
        if (nt.contains("BOOL") || "BIT".equals(nt)) return CanonicalType.BOOLEAN;
        if (nt.contains("BIGINT") || "INT8".equals(nt)) return CanonicalType.BIGINT;
        if (nt.contains("INT")) return CanonicalType.INT;
        if (nt.contains("DEC") || nt.contains("NUM") || nt.contains("MONEY")) return CanonicalType.DECIMAL;
        if (nt.contains("DOUBLE") || nt.contains("FLOAT") || nt.contains("REAL")) return CanonicalType.DOUBLE;
        if (nt.contains("BLOB") || nt.contains("BYTEA") || nt.contains("BINARY") || nt.contains("RAW")) {
            return CanonicalType.BLOB;
        }
        if (nt.contains("CLOB") || nt.contains("TEXT")) return CanonicalType.TEXT;
        return CanonicalType.STRING;
    }

    private String maskPhone(String s) {
        String t = s.trim();
        if (t.length() == 11) {
            return t.substring(0, 3) + "****" + t.substring(7);
        }
        return t;
    }

    private String maskIdCard(String s) {
        String t = s.trim();
        if (t.length() >= 15) {
            return t.substring(0, 6) + "********" + t.substring(t.length() - 4);
        }
        return t;
    }

    private Object getSourceVal(String sourceCol, RowData row, RowSchema schema) {
        Integer idx = schema.indexOf(sourceCol);
        return idx != null ? row.get(idx) : null;
    }

    private Map<String, Object> buildEnv(RowData row, RowSchema schema, TransformContext ctx) {
        Map<String, Object> env = new HashMap<String, Object>();
        Map<String, Map<String, Object>> aliasBuckets = new HashMap<String, Map<String, Object>>();
        for (int i = 0; i < schema.size(); i++) {
            String fullName = schema.getColumnNames().get(i);
            Object val = row.get(i);
            int dot = fullName.indexOf('.');
            if (dot > 0 && dot < fullName.length() - 1) {
                String alias = fullName.substring(0, dot);
                String col = fullName.substring(dot + 1);
                Map<String, Object> bucket = aliasBuckets.computeIfAbsent(alias, k -> new HashMap<String, Object>());
                bucket.put(col, val);
                bucket.put(col.toUpperCase(), val);
                bucket.put(col.toLowerCase(), val);
                if (!env.containsKey(col)) {
                    env.put(col, val);
                }
                if (!env.containsKey(col.toUpperCase())) {
                    env.put(col.toUpperCase(), val);
                }
                if (!env.containsKey(col.toLowerCase())) {
                    env.put(col.toLowerCase(), val);
                }
            } else {
                env.put(fullName, val);
                env.put(fullName.toUpperCase(), val);
                env.put(fullName.toLowerCase(), val);
            }
        }
        env.putAll(aliasBuckets);
        env.put("__seq", ctx.getSequenceView());
        env.put("__tableSeq", ctx.getTableSequenceProvider());
        env.put("__dicts", ctx.getDicts());
        env.put("__idMapStore", ctx.getIdMapStore());
        env.put("__targetLookup", ctx.getTargetLookup());
        env.put("__sourceLookup", ctx.getSourceLookup());
        return env;
    }

    private static final Set<String> FORBIDDEN_INTERNAL_VARS = Collections.unmodifiableSet(
            new HashSet<String>(Arrays.asList(
                    "__instance__", "__env__", "__exp__", "__args__",
                    "__seq", "__tableseq", "__dicts", "__idmapstore", "__targetlookup", "__sourcelookup", "__lookupfailfast"
            )));
    private static final Pattern FORBIDDEN_REFLECTION_PROP = Pattern.compile(
            "(?i)(?:^|\\.)(?:classloader|protectiondomain|declaredmethods|declaredfields)(?:\\.|$)");

    /**
     * Statically validates every targetSql / targetRow / sourceSql / sourceRow invocation in an Aviator expression.
     * Enforces:
     * 1. First argument must be a standalone static string literal ('...' or "..."), forbidding dynamic concatenation,
     *    variables, function calls, parenthesized expressions, and Aviator #{...} interpolation;
     * 2. Properly unescapes Aviator/Java string escape sequences (\n, \r, \t, \b, \f, \\, \', \", unicode) so
     *    static auditing sees the exact SQL string that Aviator will pass to JDBC at runtime;
     * 3. Validates the unescaped SQL through TargetLookupCache.validateReadOnlyQuery(sql, isSource).
     *
     * @return list of Chinese error messages (empty list if valid)
     */
    public static List<String> validateLookupCallsInExpr(String expr) {
        if (expr == null || expr.trim().isEmpty()) {
            return Collections.emptyList();
        }
        List<String> violations = new ArrayList<String>();
        int len = expr.length();
        int i = 0;
        while (i < len) {
            char ch = expr.charAt(i);
            // Skip Aviator single-line comments (## ... up to CR/LF)
            if (ch == '#' && i + 1 < len && expr.charAt(i + 1) == '#') {
                i = skipAviatorLineComment(expr, i);
                continue;
            }
            // Skip top-level string literals
            if (ch == '\'' || ch == '"') {
                i = skipAviatorStringLiteral(expr, i);
                continue;
            }
            if (Character.isLetter(ch) || ch == '_' || ch == '$') {
                int start = i;
                i++;
                while (i < len && (Character.isLetterOrDigit(expr.charAt(i))
                        || expr.charAt(i) == '_' || expr.charAt(i) == '$')) {
                    i++;
                }
                String ident = expr.substring(start, i);
                if ("targetSql".equals(ident) || "targetRow".equals(ident)
                        || "sourceSql".equals(ident) || "sourceRow".equals(ident)) {
                    // Ignore property access like obj.sourceSql(...)
                    int prev = start - 1;
                    while (prev >= 0 && Character.isWhitespace(expr.charAt(prev))) {
                        prev--;
                    }
                    if (prev >= 0 && expr.charAt(prev) == '.') {
                        continue;
                    }
                    int p = skipWsAndComments(expr, i);
                    if (p < len && expr.charAt(p) == '(') {
                        boolean isSource = "sourceSql".equals(ident) || "sourceRow".equals(ident);
                        int argStart = skipWsAndComments(expr, p + 1);
                        if (argStart >= len) {
                            violations.add(ident + " 安全校验未通过：首参必须是唯一独立的静态只读 SELECT 字符串字面量");
                            i = p + 1;
                            continue;
                        }
                        char quote = expr.charAt(argStart);
                        if (quote != '\'' && quote != '"') {
                            violations.add(ident + " 安全校验未通过：首参必须是唯一独立的静态只读 SQL 字符串字面量（禁止传入变量、concat(...) 等函数或括号表达式）");
                            i = p + 1;
                            continue;
                        }
                        StringBuilder sqlBuf = new StringBuilder();
                        int cur = argStart + 1;
                        boolean closed = false;
                        boolean hasInterpolation = false;
                        boolean invalidUnicodeEscape = false;
                        while (cur < len) {
                            char sc = expr.charAt(cur);
                            if (sc == '\\') {
                                if (cur + 1 >= len) {
                                    break;
                                }
                                char next = expr.charAt(cur + 1);
                                switch (next) {
                                    case 'n':
                                        sqlBuf.append('\n');
                                        cur += 2;
                                        break;
                                    case 'r':
                                        sqlBuf.append('\r');
                                        cur += 2;
                                        break;
                                    case 't':
                                        sqlBuf.append('\t');
                                        cur += 2;
                                        break;
                                    case 'b':
                                        sqlBuf.append('\b');
                                        cur += 2;
                                        break;
                                    case 'f':
                                        sqlBuf.append('\f');
                                        cur += 2;
                                        break;
                                    case '\\':
                                        sqlBuf.append('\\');
                                        cur += 2;
                                        break;
                                    case '\'':
                                        sqlBuf.append('\'');
                                        cur += 2;
                                        break;
                                    case '"':
                                        sqlBuf.append('"');
                                        cur += 2;
                                        break;
                                    case 'u': {
                                        if (cur + 5 < len) {
                                            int codePoint = parseHex4(expr, cur + 2);
                                            if (codePoint >= 0) {
                                                sqlBuf.append((char) codePoint);
                                                cur += 6;
                                            } else {
                                                invalidUnicodeEscape = true;
                                                cur += 2;
                                            }
                                        } else {
                                            invalidUnicodeEscape = true;
                                            cur += 2;
                                        }
                                        break;
                                    }
                                    default:
                                        sqlBuf.append(next);
                                        cur += 2;
                                        break;
                                }
                                continue;
                            }
                            if (sc == quote) {
                                closed = true;
                                cur++;
                                break;
                            }
                            if (sc == '#' && cur + 1 < len && expr.charAt(cur + 1) == '{') {
                                hasInterpolation = true;
                            }
                            sqlBuf.append(sc);
                            cur++;
                        }
                        if (!closed) {
                            violations.add(ident + " 安全校验未通过：SQL 字符串字面量未闭合");
                            i = len;
                            continue;
                        }
                        if (invalidUnicodeEscape) {
                            violations.add(ident + " 安全校验未通过：SQL 字符串包含非法 \\uXXXX Unicode 转义序列");
                            i = cur;
                            continue;
                        }
                        if (hasInterpolation) {
                            violations.add(ident + " 安全校验未通过：禁止在 SQL 字符串中使用 #{...} 动态插值，请改用 ? 占位符传参");
                            i = cur;
                            continue;
                        }
                        int afterQuote = skipWsAndComments(expr, cur);
                        if (afterQuote >= len || (expr.charAt(afterQuote) != ',' && expr.charAt(afterQuote) != ')')) {
                            violations.add(ident + " 安全校验未通过：首参必须是唯一独立的静态字符串字面量，禁止使用 + 拼接或其他复合表达式");
                            i = cur;
                            continue;
                        }
                        String unescapedSql = sqlBuf.toString();
                        try {
                            TargetLookupCache.validateReadOnlyQuery(unescapedSql, isSource);
                        } catch (Exception ex) {
                            String msg = ex.getMessage() != null ? ex.getMessage() : "仅允许执行只读 SELECT / WITH 查询语句";
                            violations.add(ident + " 安全校验未通过：" + msg);
                        }
                        i = afterQuote;
                        continue;
                    }
                }
                continue;
            }
            i++;
        }
        return violations;
    }

    private static int skipAviatorLineComment(String expr, int start) {
        int i = start + 2;
        int len = expr.length();
        while (i < len && expr.charAt(i) != '\n' && expr.charAt(i) != '\r') {
            i++;
        }
        return i;
    }

    private static int skipWsAndComments(String expr, int start) {
        int i = start;
        int len = expr.length();
        while (i < len) {
            char c = expr.charAt(i);
            if (Character.isWhitespace(c)) {
                i++;
                continue;
            }
            if (c == '#' && i + 1 < len && expr.charAt(i + 1) == '#') {
                i = skipAviatorLineComment(expr, i);
                continue;
            }
            break;
        }
        return i;
    }

    private static int skipAviatorStringLiteral(String expr, int start) {
        char quote = expr.charAt(start);
        int i = start + 1;
        int len = expr.length();
        while (i < len) {
            char c = expr.charAt(i);
            if (c == '\\') {
                i += 2;
                continue;
            }
            if (c == quote) {
                return i + 1;
            }
            i++;
        }
        return len;
    }

    private static int parseHex4(String s, int offset) {
        int val = 0;
        for (int k = 0; k < 4; k++) {
            int d = Character.digit(s.charAt(offset + k), 16);
            if (d < 0) {
                return -1;
            }
            val = (val << 4) | d;
        }
        return val;
    }

    private static void assertSafeCompiledExpression(Expression compiled) {
        if (compiled == null) {
            return;
        }
        List<String> vars = compiled.getVariableFullNames();
        if (vars == null || vars.isEmpty()) {
            return;
        }
        for (String v : vars) {
            if (v == null || v.isEmpty()) {
                continue;
            }
            int dot = v.indexOf('.');
            String root = (dot > 0 ? v.substring(0, dot) : v).toLowerCase(java.util.Locale.ROOT);
            if (FORBIDDEN_INTERNAL_VARS.contains(root) || root.startsWith("__")) {
                throw new SecurityException("Expression references forbidden internal variable: " + v);
            }
            if (FORBIDDEN_REFLECTION_PROP.matcher(v).find()) {
                throw new SecurityException("Expression references forbidden reflection property: " + v);
            }
        }
    }

    private Expression getOrCompileExpr(String expr) {
        Expression cached = exprCache.get(expr);
        if (cached != null) {
            return cached;
        }
        Expression compiled = aviator.compile(expr, true);
        assertSafeCompiledExpression(compiled);
        List<String> lookupErrors = validateLookupCallsInExpr(expr);
        if (!lookupErrors.isEmpty()) {
            throw new IllegalArgumentException(lookupErrors.get(0));
        }
        if (exprCache.size() >= MAX_EXPR_CACHE_SIZE) {
            synchronized (exprCache) {
                if (exprCache.size() >= MAX_EXPR_CACHE_SIZE) {
                    int toRemove = MAX_EXPR_CACHE_SIZE / 4;
                    Iterator<String> it = exprCache.keySet().iterator();
                    while (it.hasNext() && toRemove-- > 0) {
                        it.next();
                        it.remove();
                    }
                }
            }
        }
        Expression existing = exprCache.putIfAbsent(expr, compiled);
        return existing != null ? existing : compiled;
    }

    private DateTimeFormatter getOrCompileDateFmt(String pattern) {
        DateTimeFormatter cached = dateFmtCache.get(pattern);
        if (cached != null) {
            return cached;
        }
        DateTimeFormatter compiled = DateTimeFormatter.ofPattern(pattern);
        if (dateFmtCache.size() >= MAX_DATE_FMT_CACHE_SIZE) {
            synchronized (dateFmtCache) {
                if (dateFmtCache.size() >= MAX_DATE_FMT_CACHE_SIZE) {
                    int toRemove = MAX_DATE_FMT_CACHE_SIZE / 4;
                    Iterator<String> it = dateFmtCache.keySet().iterator();
                    while (it.hasNext() && toRemove-- > 0) {
                        it.next();
                        it.remove();
                    }
                }
            }
        }
        DateTimeFormatter existing = dateFmtCache.putIfAbsent(pattern, compiled);
        return existing != null ? existing : compiled;
    }

    private boolean evalCondition(String expr, Map<String, Object> env) {
        if (expr == null || expr.trim().isEmpty() || "true".equalsIgnoreCase(expr.trim())) {
            return true;
        }
        Object res = evalExpr(expr, env);
        return isTruthyValue(res);
    }

    public Object evalExpr(String expr, Map<String, Object> env) {
        if (expr == null || expr.trim().isEmpty()) {
            return null;
        }
        Expression compiled = getOrCompileExpr(expr);
        return compiled.execute(env);
    }

    /**
     * Extracts variable full names referenced by an Aviator expression for safe SQL column pruning.
     * Returns null when the expression cannot be statically analyzed (caller should fall back to full columns).
     */
    public List<String> extractExpressionVariables(String expr) {
        if (expr == null || expr.trim().isEmpty()) {
            return Collections.emptyList();
        }
        try {
            Expression compiled = getOrCompileExpr(expr.trim());
            List<String> vars = compiled.getVariableFullNames();
            return vars != null ? vars : Collections.<String>emptyList();
        } catch (Exception ex) {
            return null;
        }
    }

    public ExprValidationResult validateExpression(String expr, String mode) {
        if (expr == null || expr.trim().isEmpty()) {
            ExprValidationResult res = new ExprValidationResult();
            res.setValid(true);
            res.setSeverity("ok");
            return res;
        }
        String trimmed = expr.trim();
        boolean isCondition = "condition".equalsIgnoreCase(mode);
        String cacheKey = (isCondition ? "C\u0000" : "E\u0000") + trimmed;

        CachedExprValidation cached = validationCache.get(cacheKey);
        if (cached != null) {
            return toExprValidationResult(cached);
        }

        CachedExprValidation computed = computeExprValidation(trimmed, isCondition);
        if (validationCache.size() >= MAX_VALIDATION_CACHE_SIZE) {
            synchronized (validationCache) {
                if (validationCache.size() >= MAX_VALIDATION_CACHE_SIZE) {
                    int toRemove = MAX_VALIDATION_CACHE_SIZE / 4;
                    Iterator<String> it = validationCache.keySet().iterator();
                    while (it.hasNext() && toRemove-- > 0) {
                        it.next();
                        it.remove();
                    }
                }
            }
        }
        validationCache.putIfAbsent(cacheKey, computed);
        return toExprValidationResult(computed);
    }

    private CachedExprValidation computeExprValidation(String trimmed, boolean isCondition) {
        String scrubbed = stripQuotedStrings(trimmed);

        if (SQL_IS_NULL_PATTERN.matcher(scrubbed).find()) {
            return new CachedExprValidation(
                    "Aviator 表达式不支持 SQL 的 IS [NOT] NULL，请改用 != nil 或 == nil",
                    Collections.<String>emptyList());
        }
        if (SQL_LOGIC_OP_PATTERN.matcher(scrubbed).find()) {
            return new CachedExprValidation(
                    "逻辑运算符请使用 &&（且）和 ||（或），而非 SQL 的 AND / OR",
                    Collections.<String>emptyList());
        }

        try {
            Expression compiled = aviator.compile(trimmed, false);
            assertSafeCompiledExpression(compiled);
            List<String> lookupErrors = validateLookupCallsInExpr(trimmed);
            if (!lookupErrors.isEmpty()) {
                return new CachedExprValidation(lookupErrors.get(0), Collections.<String>emptyList());
            }
            String suspiciousErr = detectSuspiciousBooleanOrAssignError(trimmed, isCondition);
            if (suspiciousErr != null) {
                return new CachedExprValidation(suspiciousErr, Collections.<String>emptyList());
            }
            List<String> vars = compiled.getVariableFullNames();
            List<String> copy = (vars != null && !vars.isEmpty())
                    ? Collections.unmodifiableList(new ArrayList<String>(vars))
                    : Collections.<String>emptyList();
            return new CachedExprValidation("", copy);
        } catch (Exception ex) {
            String suspicious = detectSuspiciousBooleanOrAssignError(trimmed, isCondition);
            if (suspicious != null) {
                return new CachedExprValidation(suspicious, Collections.<String>emptyList());
            }
            String msg = humanizeTransformError(ex);
            if (msg == null || msg.isEmpty()) {
                msg = "表达式语法错误";
            }
            return new CachedExprValidation("语法错误：" + msg, Collections.<String>emptyList());
        }
    }

    private static ExprValidationResult toExprValidationResult(CachedExprValidation cached) {
        ExprValidationResult res = new ExprValidationResult();
        if (cached.errorMessage == null || cached.errorMessage.isEmpty()) {
            res.setValid(true);
            res.setSeverity("ok");
            if (cached.variables != null && !cached.variables.isEmpty()) {
                res.setVariables(new ArrayList<String>(cached.variables));
            }
        } else {
            res.setValid(false);
            res.setSeverity("error");
            res.setMessage(cached.errorMessage);
        }
        return res;
    }

    /**
     * Evaluates an Aviator expression against a small list of sample rows in memory (sandbox playground).
     * Never writes to any database; returns stringified outputs or per-row error messages.
     */
    public List<ExprEvalItem> evalExpressionSandbox(String expr,
                                                    String mode,
                                                    List<Map<String, Object>> sampleRows,
                                                    Map<String, Map<String, String>> dicts) {
        return evalExpressionSandbox(expr, mode, sampleRows, dicts, null);
    }

    public List<ExprEvalItem> evalExpressionSandbox(String expr,
                                                    String mode,
                                                    List<Map<String, Object>> sampleRows,
                                                    Map<String, Map<String, String>> dicts,
                                                    List<MappingJobDsl.ContextVarSpec> contextVars) {
        return evalExpressionSandbox(expr, mode, sampleRows, dicts, contextVars, null, null);
    }

    public List<ExprEvalItem> evalExpressionSandbox(String expr,
                                                    String mode,
                                                    List<Map<String, Object>> sampleRows,
                                                    Map<String, Map<String, String>> dicts,
                                                    List<MappingJobDsl.ContextVarSpec> contextVars,
                                                    TargetLookupProvider targetLookup,
                                                    IdMapStore idMapStore) {
        return evalExpressionSandbox(expr, mode, sampleRows, dicts, contextVars, targetLookup, null, idMapStore);
    }

    public List<ExprEvalItem> evalExpressionSandbox(String expr,
                                                    String mode,
                                                    List<Map<String, Object>> sampleRows,
                                                    Map<String, Map<String, String>> dicts,
                                                    List<MappingJobDsl.ContextVarSpec> contextVars,
                                                    TargetLookupProvider targetLookup,
                                                    TargetLookupProvider sourceLookup,
                                                    IdMapStore idMapStore) {
        return evalExpressionSandbox(expr, mode, sampleRows, dicts, contextVars, targetLookup, sourceLookup, idMapStore, null);
    }

    public List<ExprEvalItem> evalExpressionSandbox(String expr,
                                                    String mode,
                                                    List<Map<String, Object>> sampleRows,
                                                    Map<String, Map<String, String>> dicts,
                                                    List<MappingJobDsl.ContextVarSpec> contextVars,
                                                    TargetLookupProvider targetLookup,
                                                    TargetLookupProvider sourceLookup,
                                                    IdMapStore idMapStore,
                                                    TableSequenceProvider tableSequenceProvider) {
        return evalExpressionSandbox(expr, mode, sampleRows, dicts, contextVars,
                targetLookup, sourceLookup, idMapStore, tableSequenceProvider, null);
    }

    public List<ExprEvalItem> evalExpressionSandbox(String expr,
                                                    String mode,
                                                    List<Map<String, Object>> sampleRows,
                                                    Map<String, Map<String, String>> dicts,
                                                    List<MappingJobDsl.ContextVarSpec> contextVars,
                                                    TargetLookupProvider targetLookup,
                                                    TargetLookupProvider sourceLookup,
                                                    IdMapStore idMapStore,
                                                    TableSequenceProvider tableSequenceProvider,
                                                    List<Map<String, Object>> targetRows) {
        List<ExprEvalItem> out = new ArrayList<ExprEvalItem>();
        String trimmed = expr != null ? expr.trim() : "";
        if (trimmed.isEmpty()) {
            return out;
        }
        Expression compiled;
        try {
            compiled = aviator.compile(trimmed, true);
            assertSafeCompiledExpression(compiled);
            List<String> lookupErrors = validateLookupCallsInExpr(trimmed);
            if (!lookupErrors.isEmpty()) {
                ExprEvalItem err = new ExprEvalItem();
                err.setOk(false);
                err.setError(lookupErrors.get(0));
                out.add(err);
                return out;
            }
        } catch (Exception ex) {
            ExprEvalItem err = new ExprEvalItem();
            err.setOk(false);
            err.setError("编译失败：" + humanizeTransformError(ex));
            out.add(err);
            return out;
        }
        List<String> ctxVarNames = new ArrayList<String>();
        List<Expression> ctxVarCompiled = new ArrayList<Expression>();
        Map<String, String> ctxCompileErrors = new LinkedHashMap<String, String>();
        if (contextVars != null) {
            for (MappingJobDsl.ContextVarSpec cv : contextVars) {
                if (cv == null || cv.getName() == null || cv.getName().trim().isEmpty()
                        || cv.getExpr() == null || cv.getExpr().trim().isEmpty()) {
                    continue;
                }
                String cvName = cv.getName().trim();
                String cvExpr = cv.getExpr().trim();
                try {
                    Expression ce = aviator.compile(cvExpr, true);
                    assertSafeCompiledExpression(ce);
                    List<String> cvLookupErrors = validateLookupCallsInExpr(cvExpr);
                    if (!cvLookupErrors.isEmpty()) {
                        ctxCompileErrors.put(cvName, cvLookupErrors.get(0));
                        continue;
                    }
                    ctxVarNames.add(cvName);
                    ctxVarCompiled.add(ce);
                } catch (Exception ex) {
                    ctxCompileErrors.put(cvName, "编译失败：" + humanizeTransformError(ex));
                }
            }
        }
        SequenceBlockAllocator mockSeq = new SequenceBlockAllocator();
        SequenceBlockAllocator.ThreadLocalSequence seqView = mockSeq.newShardSequenceView();
        int rowCount = (sampleRows != null && !sampleRows.isEmpty())
                ? sampleRows.size()
                : ((targetRows != null && !targetRows.isEmpty()) ? targetRows.size() : 1);
        int limit = Math.min(rowCount, 10);
        for (int i = 0; i < limit; i++) {
            Map<String, Object> rawRow = (sampleRows != null && i < sampleRows.size())
                    ? sampleRows.get(i) : Collections.<String, Object>emptyMap();
            Map<String, Object> env = new HashMap<String, Object>();
            if (rawRow != null) {
                for (Map.Entry<String, Object> e : rawRow.entrySet()) {
                    if (e.getKey() == null) continue;
                    String k = e.getKey();
                    if (k.startsWith("__")) continue;
                    env.put(k, e.getValue());
                    env.put(k.toUpperCase(), e.getValue());
                    env.put(k.toLowerCase(), e.getValue());
                    int dot = k.indexOf('.');
                    if (dot > 0 && dot < k.length() - 1) {
                        String alias = k.substring(0, dot);
                        String col = k.substring(dot + 1);
                        env.putIfAbsent(col, e.getValue());
                        env.putIfAbsent(col.toUpperCase(), e.getValue());
                        env.putIfAbsent(col.toLowerCase(), e.getValue());
                        @SuppressWarnings("unchecked")
                        Map<String, Object> aliasMap = (Map<String, Object>) env.computeIfAbsent(
                                alias, a -> new HashMap<String, Object>());
                        aliasMap.put(col, e.getValue());
                        aliasMap.put(col.toUpperCase(), e.getValue());
                        aliasMap.put(col.toLowerCase(), e.getValue());
                    }
                }
            }
            env.put("__seq", seqView);
            if (tableSequenceProvider != null) {
                env.put("__tableSeq", tableSequenceProvider);
            }
            env.put("__dicts", dicts != null ? dicts : Collections.<String, Map<String, String>>emptyMap());
            env.put("__lookupFailFast", Boolean.TRUE);
            if (targetLookup != null) {
                env.put("__targetLookup", targetLookup);
            }
            if (sourceLookup != null) {
                env.put("__sourceLookup", sourceLookup);
            }
            if (idMapStore != null) {
                env.put("__idMapStore", idMapStore);
            }
            Map<String, Object> ctxMap = new LinkedHashMap<String, Object>();
            Map<String, String> rowCtxErrors = new LinkedHashMap<String, String>(ctxCompileErrors);
            env.put("$ctx", ctxMap);
            for (int cIdx = 0; cIdx < ctxVarNames.size(); cIdx++) {
                String cName = ctxVarNames.get(cIdx);
                try {
                    Object cvVal = ctxVarCompiled.get(cIdx).execute(env);
                    ctxMap.put(cName, cvVal);
                } catch (Exception ex) {
                    ctxMap.put(cName, null);
                    rowCtxErrors.put(cName, humanizeTransformError(ex));
                }
            }
            Map<String, Object> rawTargetRow = (targetRows != null && i < targetRows.size())
                    ? targetRows.get(i) : null;
            if (rawTargetRow != null && !rawTargetRow.isEmpty()) {
                LinkedHashMap<String, Object> orderedTarget = new LinkedHashMap<String, Object>(Math.max(4, rawTargetRow.size() * 2));
                for (Map.Entry<String, Object> te : rawTargetRow.entrySet()) {
                    if (te.getKey() != null && !te.getKey().startsWith("__")) {
                        orderedTarget.put(te.getKey(), te.getValue());
                    }
                }
                env.put("$tgt", new TargetLookupCache.CaseInsensitiveRowMap(orderedTarget));
            } else {
                env.put("$tgt", Collections.<String, Object>emptyMap());
            }

            ExprEvalItem item = new ExprEvalItem();
            if (!ctxMap.isEmpty()) {
                Map<String, String> strCtx = new LinkedHashMap<String, String>();
                for (Map.Entry<String, Object> ce : ctxMap.entrySet()) {
                    strCtx.put(ce.getKey(), ce.getValue() == null ? null : String.valueOf(ce.getValue()));
                }
                item.setCtxValues(strCtx);
            }
            if (!rowCtxErrors.isEmpty()) {
                item.setCtxErrors(rowCtxErrors);
            }
            try {
                Object val = compiled.execute(env);
                item.setOk(true);
                if ("condition".equalsIgnoreCase(mode)) {
                    boolean truthy = isTruthyValue(val);
                    item.setValue(truthy ? "true（命中写入）" : "false（跳过）");
                } else {
                    item.setValue(val == null ? null : String.valueOf(val));
                }
            } catch (Exception ex) {
                item.setOk(false);
                item.setError(humanizeTransformError(ex));
            }
            out.add(item);
        }
        return out;
    }

    public static class ExprEvalItem {
        private boolean ok;
        private String value;
        private String error;
        private Map<String, String> ctxValues;
        private Map<String, String> ctxErrors;

        public boolean isOk() { return ok; }
        public void setOk(boolean ok) { this.ok = ok; }
        public String getValue() { return value; }
        public void setValue(String value) { this.value = value; }
        public String getError() { return error; }
        public void setError(String error) { this.error = error; }
        public Map<String, String> getCtxValues() { return ctxValues; }
        public void setCtxValues(Map<String, String> ctxValues) { this.ctxValues = ctxValues; }
        public Map<String, String> getCtxErrors() { return ctxErrors; }
        public void setCtxErrors(Map<String, String> ctxErrors) { this.ctxErrors = ctxErrors; }
    }

    private static String stripQuotedStrings(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        char quote = 0;
        boolean escaped = false;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (quote != 0) {
                if (escaped) {
                    escaped = false;
                } else if (ch == '\\') {
                    escaped = true;
                } else if (ch == quote) {
                    quote = 0;
                    sb.append("''");
                }
            } else {
                if (ch == '\'' || ch == '"') {
                    quote = ch;
                } else {
                    sb.append(ch);
                }
            }
        }
        return sb.toString();
    }

    public static class ExprValidationResult {
        private boolean valid = true;
        private String severity = "ok";
        private String message = "";
        private List<String> variables = new ArrayList<String>();

        public boolean isValid() { return valid; }
        public void setValid(boolean valid) { this.valid = valid; }
        public String getSeverity() { return severity; }
        public void setSeverity(String severity) { this.severity = severity; }
        public String getMessage() { return message; }
        public void setMessage(String message) { this.message = message; }
        public List<String> getVariables() { return variables; }
        public void setVariables(List<String> variables) { this.variables = variables; }
    }

    public interface TargetLookupProvider {
        Object lookup(String table, String lookupCol, Object keyVal, String returnCol);

        default Object queryScalar(String sql, Object[] params) {
            Map<String, Object> row = queryRow(sql, params);
            if (row == null || row.isEmpty()) {
                return null;
            }
            return row.values().iterator().next();
        }

        default Object queryScalar(String sql, Object[] params, boolean failFast) {
            return queryScalar(sql, params);
        }

        default Map<String, Object> queryRow(String sql, Object[] params) {
            return null;
        }

        default Map<String, Object> queryRow(String sql, Object[] params, boolean failFast) {
            return queryRow(sql, params);
        }
    }

    public static final class TableSequenceAllocation {
        private final long value;
        private final String prefix;
        private final int padWidth;

        public TableSequenceAllocation(long value, String prefix, int padWidth) {
            this.value = value;
            this.prefix = prefix == null ? "" : prefix;
            this.padWidth = Math.max(0, padWidth);
        }

        public long getValue() { return value; }
        public String getPrefix() { return prefix; }
        public int getPadWidth() { return padWidth; }
        public boolean hasFormatting() { return !prefix.isEmpty() || padWidth > 0; }
    }

    public interface TableSequenceProvider {
        long nextId(String seqCode);

        default TableSequenceAllocation nextAllocation(String seqCode) {
            return new TableSequenceAllocation(nextId(seqCode), "", 0);
        }
    }

    public static class TransformContext {
        private final SequenceBlockAllocator.ThreadLocalSequence sequenceView;
        private final Map<String, Map<String, String>> dicts;
        private final IdMapStore idMapStore;
        private final TargetLookupProvider targetLookup;
        private final TargetLookupProvider sourceLookup;
        private final TableSequenceProvider tableSequenceProvider;

        public TransformContext(SequenceBlockAllocator.ThreadLocalSequence sequenceView,
                                Map<String, Map<String, String>> dicts,
                                IdMapStore idMapStore) {
            this(sequenceView, dicts, idMapStore, null, null, null);
        }

        public TransformContext(SequenceBlockAllocator.ThreadLocalSequence sequenceView,
                                Map<String, Map<String, String>> dicts,
                                IdMapStore idMapStore,
                                TargetLookupProvider targetLookup) {
            this(sequenceView, dicts, idMapStore, targetLookup, null, null);
        }

        public TransformContext(SequenceBlockAllocator.ThreadLocalSequence sequenceView,
                                Map<String, Map<String, String>> dicts,
                                IdMapStore idMapStore,
                                TargetLookupProvider targetLookup,
                                TargetLookupProvider sourceLookup) {
            this(sequenceView, dicts, idMapStore, targetLookup, sourceLookup, null);
        }

        public TransformContext(SequenceBlockAllocator.ThreadLocalSequence sequenceView,
                                Map<String, Map<String, String>> dicts,
                                IdMapStore idMapStore,
                                TargetLookupProvider targetLookup,
                                TargetLookupProvider sourceLookup,
                                TableSequenceProvider tableSequenceProvider) {
            this.sequenceView = sequenceView;
            this.dicts = dicts != null ? dicts : Collections.<String, Map<String, String>>emptyMap();
            this.idMapStore = idMapStore;
            this.targetLookup = targetLookup;
            this.sourceLookup = sourceLookup;
            this.tableSequenceProvider = tableSequenceProvider;
        }

        public SequenceBlockAllocator.ThreadLocalSequence getSequenceView() { return sequenceView; }
        public Map<String, Map<String, String>> getDicts() { return dicts; }
        public IdMapStore getIdMapStore() { return idMapStore; }
        public TargetLookupProvider getTargetLookup() { return targetLookup; }
        public TargetLookupProvider getSourceLookup() { return sourceLookup; }
        public TableSequenceProvider getTableSequenceProvider() { return tableSequenceProvider; }

        public String lookupDict(String dictCode, String srcVal, String defaultVal) {
            if (dictCode != null && srcVal != null) {
                Map<String, String> items = dicts.get(dictCode);
                if (items != null) {
                    if (items.containsKey(srcVal)) {
                        return items.get(srcVal);
                    }
                    String trimmed = srcVal.trim();
                    if (!trimmed.equals(srcVal) && items.containsKey(trimmed)) {
                        return items.get(trimmed);
                    }
                }
            }
            return defaultVal;
        }
    }

    public static class TransformResult {
        private final Map<String, List<TargetRow>> rowsByTarget = new LinkedHashMap<String, List<TargetRow>>();
        private final Map<String, Integer> skippedByTarget = new LinkedHashMap<String, Integer>();

        public void addTargetRow(String targetKey, TargetRow row) {
            rowsByTarget.computeIfAbsent(targetKey, k -> new ArrayList<TargetRow>()).add(row);
        }

        public void incrementSkipped(String targetKey) {
            Integer prev = skippedByTarget.get(targetKey);
            skippedByTarget.put(targetKey, prev == null ? 1 : prev + 1);
        }

        public Map<String, List<TargetRow>> getRowsByTarget() { return rowsByTarget; }
        public Map<String, Integer> getSkippedByTarget() { return skippedByTarget; }
    }

    /**
     * Translates raw Aviator / Java runtime exceptions into actionable Chinese diagnostics
     * while preserving the underlying cause message for engineering triage.
     */
    static String humanizeTransformError(Throwable ex) {
        if (ex == null) {
            return "未知转换异常";
        }
        // Unwrap Aviator CompileExpressionErrorException / ExecutionException wrappers to inspect root cause
        Throwable target = ex;
        int depth = 0;
        while (target.getCause() != null && target.getCause() != target && depth < 6) {
            String clsName = target.getClass().getSimpleName();
            if ("CompileExpressionErrorException".equals(clsName) || "ExecutionException".equals(clsName)) {
                target = target.getCause();
                depth++;
            } else {
                break;
            }
        }
        String raw = target.getMessage();
        if (raw == null || raw.trim().isEmpty()) {
            raw = target.getClass().getSimpleName();
        } else {
            raw = MULTI_WHITESPACE_PATTERN.matcher(raw).replaceAll(" ").trim();
        }

        Matcher notBool = NOT_BOOLEAN_ERROR_PATTERN.matcher(raw);
        if (notBool.find()) {
            String valDesc = notBool.group(1);
            if (valDesc.startsWith("<Nil") || valDesc.endsWith(", null, null>")) {
                return "条件位得到空值 " + valDesc
                        + "（Aviator 要求布尔条件，不能为 nil；请先判空如 x != nil 或用 isTruthy(...) 包装）";
            }
            return "条件位得到非布尔值 " + valDesc
                    + "（常见原因：把 == 写成了单等号 =、||/&& 右侧漏写字段名如 x == 2 || 3，或三元/if 条件表达式未返回 true/false）";
        }
        if (COULD_NOT_OP_ERROR_PATTERN.matcher(raw).find()) {
            return "运算符两侧类型不兼容或含空值 nil（建议先用 ifNull/toDecimal/str 统一类型）— 原始错误: " + raw;
        }
        Matcher fnNotFound = FUNC_NOT_FOUND_ERROR_PATTERN.matcher(raw);
        if (fnNotFound.find()) {
            return "函数 " + fnNotFound.group(1) + " 未定义（注意函数名区分大小写，不支持未注册的 SQL 函数）— 原始错误: " + raw;
        }
        if (target instanceof NullPointerException || raw.contains("NullPointerException")) {
            return "空指针异常（引用的列或 $ctx 变量为 nil，建议先判空或使用 ifNull）— 原始错误: " + raw;
        }
        String low = raw.toLowerCase(Locale.ROOT);
        if (target instanceof ArithmeticException || low.contains("/ by zero") || low.contains("division by zero")
                || low.contains("non-terminating decimal")) {
            return "算术运算异常（如除数为 0 或小数除不尽）— 原始错误: " + raw;
        }
        return raw;
    }

    private static String formatExprSnippet(String rawExpr) {
        if (rawExpr == null) {
            return "";
        }
        String clean = MULTI_WHITESPACE_PATTERN.matcher(rawExpr).replaceAll(" ").trim();
        if (clean.isEmpty()) {
            return "";
        }
        if (clean.length() > 160) {
            clean = clean.substring(0, 157) + "...";
        }
        return "｜公式：" + clean;
    }

    private enum ExprTokKind {
        IDENT, NUMBER, STRING, OP, PUNCT
    }

    private static final class ExprTok {
        final ExprTokKind kind;
        final String text;

        ExprTok(ExprTokKind kind, String text) {
            this.kind = kind;
            this.text = text;
        }
    }

    private static List<ExprTok> tokenizeAviatorExpr(String expr) {
        List<ExprTok> tokens = new ArrayList<ExprTok>();
        int n = expr.length();
        int i = 0;
        while (i < n) {
            char c = expr.charAt(i);
            if (Character.isWhitespace(c)) {
                i++;
                continue;
            }
            // Aviator single-line comment ## ...
            if (c == '#' && i + 1 < n && expr.charAt(i + 1) == '#') {
                i = skipAviatorLineComment(expr, i);
                continue;
            }
            // String literal '...' or "..."
            if (c == '\'' || c == '"') {
                int end = skipAviatorStringLiteral(expr, i);
                tokens.add(new ExprTok(ExprTokKind.STRING, expr.substring(i, Math.min(end, n))));
                i = end;
                continue;
            }
            // Regex literal /.../ (only when '/' cannot be division, i.e., after =~ or start/operator/open-paren)
            if (c == '/' && isRegexStartContext(tokens)) {
                int j = i + 1;
                boolean closed = false;
                while (j < n) {
                    char rc = expr.charAt(j);
                    if (rc == '\\' && j + 1 < n) {
                        j += 2;
                        continue;
                    }
                    if (rc == '/') {
                        j++;
                        closed = true;
                        break;
                    }
                    if (rc == '\n' || rc == '\r') {
                        break;
                    }
                    j++;
                }
                if (closed) {
                    tokens.add(new ExprTok(ExprTokKind.STRING, expr.substring(i, j)));
                    i = j;
                    continue;
                }
            }
            // Number literal (supports decimal, hex 0x..., scientific notation, Aviator suffixes M/N/L/D)
            if (Character.isDigit(c)) {
                int j = i + 1;
                if (c == '0' && j < n && (expr.charAt(j) == 'x' || expr.charAt(j) == 'X')) {
                    j++;
                    while (j < n && (Character.isDigit(expr.charAt(j))
                            || (expr.charAt(j) >= 'a' && expr.charAt(j) <= 'f')
                            || (expr.charAt(j) >= 'A' && expr.charAt(j) <= 'F')
                            || expr.charAt(j) == '_')) {
                        j++;
                    }
                } else {
                    boolean seenDot = false;
                    while (j < n) {
                        char nc = expr.charAt(j);
                        if (Character.isDigit(nc) || nc == '_') {
                            j++;
                        } else if (nc == '.' && !seenDot && j + 1 < n && Character.isDigit(expr.charAt(j + 1))) {
                            seenDot = true;
                            j++;
                        } else {
                            break;
                        }
                    }
                    if (j < n && (expr.charAt(j) == 'e' || expr.charAt(j) == 'E')) {
                        int ej = j + 1;
                        if (ej < n && (expr.charAt(ej) == '+' || expr.charAt(ej) == '-')) ej++;
                        if (ej < n && Character.isDigit(expr.charAt(ej))) {
                            while (ej < n && Character.isDigit(expr.charAt(ej))) ej++;
                            j = ej;
                        }
                    }
                }
                if (j < n && (expr.charAt(j) == 'M' || expr.charAt(j) == 'm'
                        || expr.charAt(j) == 'N' || expr.charAt(j) == 'n'
                        || expr.charAt(j) == 'L' || expr.charAt(j) == 'l'
                        || expr.charAt(j) == 'D' || expr.charAt(j) == 'd')) {
                    j++;
                }
                tokens.add(new ExprTok(ExprTokKind.NUMBER, expr.substring(i, j)));
                i = j;
                continue;
            }
            // Identifier (supports $, _, Unicode Chinese, alphanumeric)
            if (c == '$' || c == '_' || Character.isLetter(c)) {
                int j = i + 1;
                while (j < n) {
                    char ic = expr.charAt(j);
                    if (ic == '_' || ic == '$' || Character.isLetterOrDigit(ic)) {
                        j++;
                    } else {
                        break;
                    }
                }
                tokens.add(new ExprTok(ExprTokKind.IDENT, expr.substring(i, j)));
                i = j;
                continue;
            }
            // Multi-char operators
            if (i + 1 < n) {
                char c2 = expr.charAt(i + 1);
                if (i + 2 < n && c == '>' && c2 == '>' && expr.charAt(i + 2) == '>') {
                    tokens.add(new ExprTok(ExprTokKind.OP, ">>>"));
                    i += 3;
                    continue;
                }
                String two = "" + c + c2;
                if ("==".equals(two) || "!=".equals(two) || ">=".equals(two) || "<=".equals(two)
                        || "=~".equals(two) || "&&".equals(two) || "||".equals(two)
                        || "+=".equals(two) || "-=".equals(two) || "*=".equals(two) || "/=".equals(two)
                        || "%=".equals(two) || "<<".equals(two) || ">>".equals(two) || "**".equals(two)
                        || "->".equals(two)) {
                    tokens.add(new ExprTok(ExprTokKind.OP, two));
                    i += 2;
                    continue;
                }
            }
            // Punctuation vs single-char operator
            if (c == '(' || c == ')' || c == '[' || c == ']' || c == '{' || c == '}'
                    || c == ',' || c == ';' || c == '.' || c == '?' || c == ':') {
                tokens.add(new ExprTok(ExprTokKind.PUNCT, String.valueOf(c)));
            } else {
                tokens.add(new ExprTok(ExprTokKind.OP, String.valueOf(c)));
            }
            i++;
        }
        return tokens;
    }

    private static boolean isRegexStartContext(List<ExprTok> tokens) {
        if (tokens.isEmpty()) return true;
        ExprTok prev = tokens.get(tokens.size() - 1);
        if (prev.kind == ExprTokKind.OP) {
            return true;
        }
        if (prev.kind == ExprTokKind.PUNCT) {
            String t = prev.text;
            return "(".equals(t) || ",".equals(t) || "?".equals(t) || ":".equals(t)
                    || ";".equals(t) || "{".equals(t) || "[".equals(t);
        }
        if (prev.kind == ExprTokKind.IDENT) {
            return "return".equals(prev.text);
        }
        return false;
    }

    private static boolean isNonBoolBareLiteralTok(ExprTok tok) {
        return tok.kind == ExprTokKind.NUMBER
                || tok.kind == ExprTokKind.STRING
                || (tok.kind == ExprTokKind.IDENT && "nil".equals(tok.text));
    }

    private static boolean isRightBoundaryAfterBoolLiteral(List<ExprTok> tokens, int idx) {
        if (idx >= tokens.size()) return true;
        String t = tokens.get(idx).text;
        return ")".equals(t) || "&&".equals(t) || "||".equals(t) || "?".equals(t)
                || ":".equals(t) || ",".equals(t) || ";".equals(t) || "}".equals(t);
    }

    private static boolean isLeftBoundaryBeforeBoolLiteral(List<ExprTok> tokens, int idx) {
        if (idx < 0) return true;
        ExprTok tok = tokens.get(idx);
        String t = tok.text;
        return "(".equals(t) || "&&".equals(t) || "||".equals(t) || "?".equals(t)
                || ":".equals(t) || ",".equals(t) || ";".equals(t) || "{".equals(t)
                || "!".equals(t) || "=".equals(t)
                || (tok.kind == ExprTokKind.IDENT && "return".equals(t));
    }

    /**
     * Checks if tokens starting at {@code start} (moving right) represent a bare number/string/nil literal
     * (optionally parenthesized or with unary +/-) immediately followed by a boolean-expression boundary.
     */
    private static String matchBareLiteralRight(List<ExprTok> tokens, int start) {
        int n = tokens.size();
        int i = start;
        int openParens = 0;
        String sign = "";
        while (i < n && "(".equals(tokens.get(i).text)) {
            openParens++;
            i++;
        }
        if (i >= n) return null;
        if (tokens.get(i).kind == ExprTokKind.OP && ("+".equals(tokens.get(i).text) || "-".equals(tokens.get(i).text))) {
            sign = tokens.get(i).text;
            i++;
            while (i < n && "(".equals(tokens.get(i).text)) {
                openParens++;
                i++;
            }
            if (i >= n || tokens.get(i).kind != ExprTokKind.NUMBER) {
                return null;
            }
        }
        ExprTok tok = tokens.get(i);
        if (!isNonBoolBareLiteralTok(tok)) {
            return null;
        }
        String litText = sign + tok.text;
        i++;
        for (int p = 0; p < openParens; p++) {
            if (i >= n || !")".equals(tokens.get(i).text)) {
                return null;
            }
            i++;
        }
        return isRightBoundaryAfterBoolLiteral(tokens, i) ? litText : null;
    }

    /**
     * Checks if tokens ending at {@code end} (moving left) represent a bare number/string/nil literal
     * (optionally parenthesized or with unary +/-) immediately preceded by a boolean-expression boundary.
     */
    private static String matchBareLiteralLeft(List<ExprTok> tokens, int end) {
        int i = end;
        int closeParens = 0;
        while (i >= 0 && ")".equals(tokens.get(i).text)) {
            closeParens++;
            i--;
        }
        if (i < 0) return null;
        ExprTok tok = tokens.get(i);
        if (!isNonBoolBareLiteralTok(tok)) {
            return null;
        }
        String litText = tok.text;
        i--;
        if (tok.kind == ExprTokKind.NUMBER && i >= 0 && tokens.get(i).kind == ExprTokKind.OP
                && ("+".equals(tokens.get(i).text) || "-".equals(tokens.get(i).text))) {
            if (i == 0 || isLeftBoundaryBeforeBoolLiteral(tokens, i - 1)) {
                litText = tokens.get(i).text + litText;
                i--;
            } else {
                return null;
            }
        }
        for (int p = 0; p < closeParens; p++) {
            if (i < 0 || !"(".equals(tokens.get(i).text)) {
                return null;
            }
            i--;
        }
        if (tok.kind == ExprTokKind.NUMBER && i >= 0 && tokens.get(i).kind == ExprTokKind.OP
                && ("+".equals(tokens.get(i).text) || "-".equals(tokens.get(i).text))) {
            if (i == 0 || isLeftBoundaryBeforeBoolLiteral(tokens, i - 1)) {
                litText = tokens.get(i).text + litText;
                i--;
            } else {
                return null;
            }
        }
        return isLeftBoundaryBeforeBoolLiteral(tokens, i) ? litText : null;
    }

    /**
     * Detects whether token index {@code eqIdx} sits inside an {@code if (...)} / {@code elsif (...)} / {@code while (...)}
     * condition, or directly participates in a boolean/ternary condition (e.g. {@code ((x = 3)) ? ...},
     * {@code a == 1 || (x = 3)}, {@code !(x = 3)}).
     */
    private static boolean isAssignInsideBooleanContext(List<ExprTok> tokens, int eqIdx) {
        // 1. Check if inside if (...) / elsif (...) / while (...) header parens
        int depth = 0;
        int outerOpenParen = -1;
        for (int j = eqIdx - 1; j >= 0; j--) {
            String t = tokens.get(j).text;
            if (")".equals(t)) {
                depth++;
            } else if ("(".equals(t)) {
                if (depth == 0) {
                    outerOpenParen = j;
                    if (j > 0 && tokens.get(j - 1).kind == ExprTokKind.IDENT) {
                        String kw = tokens.get(j - 1).text;
                        if ("if".equals(kw) || "elsif".equals(kw) || "while".equals(kw)) {
                            return true;
                        }
                    }
                    // Continue scanning outer parens in case of if ((x = 3))
                } else {
                    depth--;
                }
            }
        }
        // 2. Check if wrapped in one or more (...) immediately followed by '?', '&&', or '||'
        int rDepth = 0;
        for (int j = eqIdx + 1; j < tokens.size(); j++) {
            String t = tokens.get(j).text;
            if ("(".equals(t) || "[".equals(t) || "{".equals(t)) {
                rDepth++;
            } else if (")".equals(t) || "]".equals(t) || "}".equals(t)) {
                if (rDepth == 0) {
                    if (")".equals(t)) {
                        int k = j + 1;
                        while (k < tokens.size() && ")".equals(tokens.get(k).text)) {
                            k++;
                        }
                        if (k < tokens.size()) {
                            String after = tokens.get(k).text;
                            if ("?".equals(after) || "&&".equals(after) || "||".equals(after)) {
                                return true;
                            }
                        }
                    }
                    break;
                }
                rDepth--;
            } else if (rDepth == 0 && (";".equals(t) || ",".equals(t))) {
                break;
            }
        }
        // 3. Check left side before LHS variable (and any wrapping '(') for '&&' / '||' / '!'
        int lhsStart = eqIdx - 1;
        while (lhsStart >= 0 && (tokens.get(lhsStart).kind == ExprTokKind.IDENT
                || ".".equals(tokens.get(lhsStart).text)
                || "(".equals(tokens.get(lhsStart).text))) {
            lhsStart--;
        }
        if (lhsStart >= 0) {
            String before = tokens.get(lhsStart).text;
            if ("&&".equals(before) || "||".equals(before) || "!".equals(before)) {
                return true;
            }
        }
        if (outerOpenParen > 0) {
            String beforeOuter = tokens.get(outerOpenParen - 1).text;
            if ("&&".equals(beforeOuter) || "||".equals(beforeOuter) || "!".equals(beforeOuter)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Statically detects high-frequency Aviator pitfalls that compile cleanly but fail at runtime
     * with {@code <Type, Val> is not a boolean value}:
     * 1) Accidental single '=' assignment instead of '==' (allowing valid {@code let x = ...} local variables)
     * 2) Bare number/string/nil literals directly combined with '&&' / '||' (e.g. {@code x == 2 || 3})
     * 3) Bare number/string/nil literals used directly as ternary '?' or if/elsif/while condition
     */
    static String detectSuspiciousBooleanOrAssignError(String rawExpr, boolean isCondition) {
        if (rawExpr == null || rawExpr.isEmpty()) {
            return null;
        }
        List<ExprTok> tokens = tokenizeAviatorExpr(rawExpr);
        if (tokens.isEmpty()) {
            return null;
        }

        // Collect all local variables explicitly declared via `let <name>`
        Set<String> letVars = new HashSet<String>();
        for (int i = 0; i + 1 < tokens.size(); i++) {
            if (tokens.get(i).kind == ExprTokKind.IDENT && "let".equals(tokens.get(i).text)
                    && tokens.get(i + 1).kind == ExprTokKind.IDENT) {
                letVars.add(tokens.get(i + 1).text);
            }
        }

        for (int i = 0; i < tokens.size(); i++) {
            ExprTok tok = tokens.get(i);
            // 1. Standalone '=' check
            if (tok.kind == ExprTokKind.OP && "=".equals(tok.text)) {
                boolean isLetDecl = (i >= 2
                        && tokens.get(i - 2).kind == ExprTokKind.IDENT && "let".equals(tokens.get(i - 2).text)
                        && tokens.get(i - 1).kind == ExprTokKind.IDENT);
                if (isLetDecl) {
                    continue;
                }
                if (isCondition) {
                    return "条件判断相等请使用 ==（双等号），单个 = 为赋值运算会导致条件判断异常或报 is not a boolean value";
                }
                boolean isLetReassign = (i >= 1
                        && tokens.get(i - 1).kind == ExprTokKind.IDENT
                        && letVars.contains(tokens.get(i - 1).text)
                        && !(i >= 2 && ".".equals(tokens.get(i - 2).text)));
                if (isLetReassign && !isAssignInsideBooleanContext(tokens, i)) {
                    continue;
                }
                return "检测到单等号 =（赋值运算），判断相等请使用 ==（双等号）；若需声明局部变量请使用 let 变量 = ...";
            }

            // 2. Bare literal directly on either side of '&&' / '||'
            if (tok.kind == ExprTokKind.OP && ("&&".equals(tok.text) || "||".equals(tok.text))) {
                String rightLit = matchBareLiteralRight(tokens, i + 1);
                if (rightLit != null) {
                    return "逻辑运算符 " + tok.text + " 两侧必须为布尔表达式，不能直接写字面量 " + rightLit
                            + "（例如 x == 2 || 3 应改为 x == 2 || x == 3 或 inList(x, 2, 3)）";
                }
                String leftLit = matchBareLiteralLeft(tokens, i - 1);
                if (leftLit != null) {
                    return "逻辑运算符 " + tok.text + " 两侧必须为布尔表达式，不能直接写字面量 " + leftLit
                            + "（例如 x == 2 || 3 应改为 x == 2 || x == 3 或 inList(x, 2, 3)）";
                }
            }

            // 3. Bare literal directly as ternary '?' condition
            if (tok.kind == ExprTokKind.PUNCT && "?".equals(tok.text)) {
                String condLit = matchBareLiteralLeft(tokens, i - 1);
                if (condLit != null) {
                    return "三元表达式 ? 左侧条件必须为布尔表达式，不能直接写字面量 " + condLit;
                }
            }

            // 4. Bare literal directly inside if (...) / elsif (...) / while (...) condition
            if (tok.kind == ExprTokKind.IDENT
                    && ("if".equals(tok.text) || "elsif".equals(tok.text) || "while".equals(tok.text))
                    && i + 1 < tokens.size() && "(".equals(tokens.get(i + 1).text)) {
                int condStart = i + 2;
                int pDepth = 1;
                int condEnd = -1;
                for (int k = condStart; k < tokens.size(); k++) {
                    String kt = tokens.get(k).text;
                    if ("(".equals(kt)) pDepth++;
                    else if (")".equals(kt)) {
                        pDepth--;
                        if (pDepth == 0) {
                            condEnd = k - 1;
                            break;
                        }
                    }
                }
                if (condEnd >= condStart) {
                    String condLit = matchBareLiteralRight(tokens, condStart);
                    if (condLit != null) {
                        // Confirm the bare literal spans the entire (...) condition
                        int checkEnd = condEnd;
                        while (checkEnd >= condStart && ")".equals(tokens.get(checkEnd).text)) checkEnd--;
                        String condLitLeft = matchBareLiteralLeft(tokens, condEnd);
                        if (condLitLeft != null && condLit.equals(condLitLeft)) {
                            return tok.text + " (...) 条件必须为布尔表达式，不能直接写字面量 " + condLit;
                        }
                    }
                }
            }
        }
        return null;
    }

    public static class TransformRowException extends RuntimeException {
        private final String targetTable;
        private final Object[] partialValues;
        private final String errorType;
        private final String failedColumn;

        public TransformRowException(String targetTable, Object[] partialValues, String errorType, String message, Throwable cause) {
            this(targetTable, partialValues, errorType, message, null, cause);
        }

        public TransformRowException(String targetTable, Object[] partialValues, String errorType,
                                     String message, String failedColumn, Throwable cause) {
            super(message, cause);
            this.targetTable = targetTable;
            this.partialValues = partialValues;
            this.errorType = errorType;
            this.failedColumn = failedColumn;
        }

        public String getTargetTable() { return targetTable; }
        public Object[] getPartialValues() { return partialValues; }
        public String getErrorType() { return errorType; }
        public String getFailedColumn() { return failedColumn; }
    }
}
