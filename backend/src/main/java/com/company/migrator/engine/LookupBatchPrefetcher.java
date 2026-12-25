package com.company.migrator.engine;

import com.company.migrator.dto.dsl.MappingJobDsl;
import com.company.migrator.spi.model.CanonicalType;
import com.company.migrator.spi.model.RowData;
import com.company.migrator.spi.model.RowSchema;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import lombok.extern.slf4j.Slf4j;

/**
 * Static analyzer and runtime batch/preload coordinator for database lookup calls in MappingJobDsl:
 * - dbLookup('table', 'matchCol', srcCol, 'retCol'[, def])
 * - targetRow("SELECT ...", args...) / targetSql("SELECT ...", args...)
 * - sourceRow("SELECT ...", args...) / sourceSql("SELECT ...", args...)
 *
 * Capabilities:
 * 1. Fast DSL-level lookup detection (hasAnyLookups / hasTargetLookups / hasSourceLookups) for pool safety & progress tuning.
 * 2. Small-table full preload before shard dispatch (deduplicated & merged per table+key, skipping actively written target tables).
 * 3. Per-chunk IN (...) batch prefetching before transforming each RowData chunk (eliminating N+1 point queries).
 */
@Slf4j
public class LookupBatchPrefetcher {

    private static final Pattern SAFE_IDENT = Pattern.compile("^[A-Za-z0-9_$.]+$");
    private static final Pattern SAFE_SQL_IDENT = Pattern.compile("^[`\"A-Za-z0-9_$\u4e00-\u9fa5]+$");
    private static final Pattern SAFE_SQL_TABLE = Pattern.compile("^[`\"A-Za-z0-9_.$\u4e00-\u9fa5]+$");
    private static final Pattern SOURCE_COL_PATH = Pattern.compile("^[A-Za-z_\u4e00-\u9fa5][A-Za-z0-9_\u4e00-\u9fa5]*(?:\\.[A-Za-z_\u4e00-\u9fa5][A-Za-z0-9_\u4e00-\u9fa5]*)?$");
    private static final Pattern KEY_TRANSFORM_CALL = Pattern.compile("^(trim|upper|lower)\\s*\\((.+)\\)$");
    private static final Pattern INT_LITERAL = Pattern.compile("^[+-]?\\d+$");
    private static final Pattern DECIMAL_LITERAL = Pattern.compile("^[+-]?\\d+\\.\\d+[Mm]?$");
    private static final Pattern COMPLEX_SQL_KEYWORDS = Pattern.compile(
            "(?i)\\b(JOIN|UNION|INTERSECT|EXCEPT|MINUS|GROUP\\s+BY|HAVING|OR|LIKE|ILIKE|BETWEEN|IN|EXISTS|DISTINCT|CASE|LIMIT|FETCH|OFFSET|ROWNUM|WITH)\\b");
    private static final Pattern SIMPLE_SELECT_SQL = Pattern.compile(
            "(?is)^SELECT\\s+(.+?)\\s+FROM\\s+([`\"A-Za-z0-9_.$\u4e00-\u9fa5]+)(?:\\s+(?:AS\\s+)?(?!(?:WHERE|ORDER|GROUP|HAVING|LIMIT|FETCH|OFFSET|UNION|JOIN|LEFT|RIGHT|INNER|OUTER|FULL|CROSS|ON|SET|FOR)\\b)([A-Za-z_][A-Za-z0-9_]*))?(?:\\s+WHERE\\s+(.+?))?(?:\\s+ORDER\\s+BY\\s+([`\"A-Za-z0-9_.$\u4e00-\u9fa5]+)(?:\\s+(ASC|DESC))?)?\\s*;?\\s*$");
    private static final Set<String> RESERVED_TABLE_ALIASES = Collections.unmodifiableSet(new HashSet<String>(Arrays.asList(
            "WHERE", "ORDER", "GROUP", "HAVING", "LIMIT", "FETCH", "OFFSET", "UNION", "JOIN",
            "LEFT", "RIGHT", "INNER", "OUTER", "FULL", "CROSS", "ON", "SET", "FOR"
    )));

    private enum KeyTransform {
        NONE,
        TRIM,
        UPPER,
        LOWER
    }

    private static final class ParsedSourceKeyExpr {
        final String colRef;
        final KeyTransform transform;

        ParsedSourceKeyExpr(String colRef, KeyTransform transform) {
            this.colRef = colRef;
            this.transform = transform;
        }

        Object apply(Object val) {
            if (val == null) {
                return null;
            }
            switch (transform) {
                case TRIM:
                    return String.valueOf(val).trim();
                case UPPER:
                    return String.valueOf(val).toUpperCase(Locale.ROOT);
                case LOWER:
                    return String.valueOf(val).toLowerCase(Locale.ROOT);
                case NONE:
                default:
                    return val;
            }
        }
    }

    private static final class LookupCallOccurrence {
        final String fnName;
        final List<String> rawArgs;

        LookupCallOccurrence(String fnName, List<String> rawArgs) {
            this.fnName = fnName;
            this.rawArgs = rawArgs;
        }
    }

    private static final class LookupDescriptor {
        final boolean sourceSide;
        final boolean dbLookup;

        // Common table/schema metadata
        final String schema;
        final String table;
        final String rawFromTableSql;

        // dbLookup specific
        final String dbLookupTableArg;
        final String dbLookupMatchCol;
        final String dbLookupReturnCol;

        // SQL specific
        final String originalSql;
        final List<String> matchCols;
        final List<String> rawMatchColsSql;
        final List<String> selectCols;
        final List<String> rawSelectColsSql;
        final List<TargetLookupCache.ConstCondition> constConditions;
        final Object[] templateParams;
        final int[] matchParamIndices;
        final String orderByCol;
        final String rawOrderByColSql;
        final String orderDir;

        // Source column extraction (1 entry for single-key/dbLookup, 1..4 for composite preload)
        final List<ParsedSourceKeyExpr> sourceKeyExprs;
        final int singleSourceColIdx; // >= 0 when resolved against compile-time RowSchema

        // Pre-built BatchQuerySpec for single-key simple SQL
        final TargetLookupCache.BatchQuerySpec batchQuerySpec;

        volatile boolean preloaded;

        // Constructor for dbLookup
        LookupDescriptor(String tableArg,
                         String schema,
                         String table,
                         String matchCol,
                         String returnCol,
                         ParsedSourceKeyExpr keyExpr,
                         int resolvedColIdx) {
            this.sourceSide = false;
            this.dbLookup = true;
            this.schema = schema;
            this.table = table;
            this.rawFromTableSql = tableArg;
            this.dbLookupTableArg = tableArg;
            this.dbLookupMatchCol = matchCol;
            this.dbLookupReturnCol = returnCol;
            this.originalSql = null;
            this.matchCols = Collections.singletonList(matchCol);
            this.rawMatchColsSql = Collections.singletonList(matchCol);
            this.selectCols = Collections.singletonList(returnCol);
            this.rawSelectColsSql = Collections.singletonList(returnCol);
            this.constConditions = Collections.emptyList();
            this.templateParams = new Object[0];
            this.matchParamIndices = new int[0];
            this.orderByCol = null;
            this.rawOrderByColSql = null;
            this.orderDir = "ASC";
            this.sourceKeyExprs = Collections.singletonList(keyExpr);
            this.singleSourceColIdx = resolvedColIdx;
            this.batchQuerySpec = null;
        }

        // Constructor for simple SQL (targetRow/targetSql/sourceRow/sourceSql)
        LookupDescriptor(boolean sourceSide,
                         String originalSql,
                         String schema,
                         String table,
                         String rawFromTableSql,
                         List<String> matchCols,
                         List<String> rawMatchColsSql,
                         List<String> selectCols,
                         List<String> rawSelectColsSql,
                         List<TargetLookupCache.ConstCondition> constConditions,
                         Object[] templateParams,
                         int[] matchParamIndices,
                         String orderByCol,
                         String rawOrderByColSql,
                         String orderDir,
                         List<ParsedSourceKeyExpr> sourceKeyExprs,
                         int singleSourceColIdx) {
            this.sourceSide = sourceSide;
            this.dbLookup = false;
            this.schema = schema;
            this.table = table;
            this.rawFromTableSql = rawFromTableSql;
            this.dbLookupTableArg = null;
            this.dbLookupMatchCol = null;
            this.dbLookupReturnCol = null;
            this.originalSql = originalSql;
            this.matchCols = Collections.unmodifiableList(new ArrayList<String>(matchCols));
            this.rawMatchColsSql = Collections.unmodifiableList(new ArrayList<String>(rawMatchColsSql));
            this.selectCols = Collections.unmodifiableList(new ArrayList<String>(selectCols));
            this.rawSelectColsSql = Collections.unmodifiableList(new ArrayList<String>(rawSelectColsSql));
            this.constConditions = Collections.unmodifiableList(new ArrayList<TargetLookupCache.ConstCondition>(constConditions));
            this.templateParams = templateParams;
            this.matchParamIndices = matchParamIndices;
            this.orderByCol = orderByCol;
            this.rawOrderByColSql = rawOrderByColSql;
            this.orderDir = orderDir;
            this.sourceKeyExprs = Collections.unmodifiableList(new ArrayList<ParsedSourceKeyExpr>(sourceKeyExprs));
            this.singleSourceColIdx = singleSourceColIdx;
            if (matchCols.size() == 1 && matchParamIndices.length == 1) {
                this.batchQuerySpec = new TargetLookupCache.BatchQuerySpec(
                        originalSql,
                        schema,
                        table,
                        rawFromTableSql,
                        matchCols.get(0),
                        rawMatchColsSql.get(0),
                        selectCols,
                        rawSelectColsSql,
                        constConditions,
                        templateParams,
                        matchParamIndices[0],
                        orderByCol,
                        rawOrderByColSql,
                        orderDir);
            } else {
                this.batchQuerySpec = null;
            }
        }

        boolean isBatchable() {
            return dbLookup || batchQuerySpec != null;
        }
    }

    private final boolean hasTargetLookups;
    private final boolean hasSourceLookups;
    private final List<LookupDescriptor> descriptors;

    private LookupBatchPrefetcher(boolean hasTargetLookups,
                                  boolean hasSourceLookups,
                                  List<LookupDescriptor> descriptors) {
        this.hasTargetLookups = hasTargetLookups;
        this.hasSourceLookups = hasSourceLookups;
        this.descriptors = Collections.unmodifiableList(descriptors);
    }

    /**
     * Fast static check whether the DSL contains any target or source DB lookup function call.
     */
    public static boolean hasAnyLookups(MappingJobDsl dsl) {
        return hasTargetLookups(dsl) || hasSourceLookups(dsl);
    }

    /**
     * Fast static check whether the DSL contains any dbLookup / targetRow / targetSql call.
     */
    public static boolean hasTargetLookups(MappingJobDsl dsl) {
        for (String expr : collectDslExpressions(dsl)) {
            for (LookupCallOccurrence occ : scanLookupCalls(expr)) {
                if ("dbLookup".equals(occ.fnName) || "targetRow".equals(occ.fnName) || "targetSql".equals(occ.fnName)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Fast static check whether the DSL contains any sourceRow / sourceSql call.
     */
    public static boolean hasSourceLookups(MappingJobDsl dsl) {
        for (String expr : collectDslExpressions(dsl)) {
            for (LookupCallOccurrence occ : scanLookupCalls(expr)) {
                if ("sourceRow".equals(occ.fnName) || "sourceSql".equals(occ.fnName)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Compiles a prefetcher for a MappingJobDsl given a list of source column aliases (e.g. from CompiledSourceSql).
     */
    public static LookupBatchPrefetcher compile(MappingJobDsl dsl, List<String> sourceColumnAliases) {
        RowSchema schema = null;
        if (sourceColumnAliases != null && !sourceColumnAliases.isEmpty()) {
            List<CanonicalType> types = new ArrayList<CanonicalType>(sourceColumnAliases.size());
            for (int i = 0; i < sourceColumnAliases.size(); i++) {
                types.add(CanonicalType.STRING);
            }
            schema = new RowSchema(sourceColumnAliases, types);
        }
        return compile(dsl, schema);
    }

    /**
     * Compiles a prefetcher for a MappingJobDsl against the given source RowSchema (may be null for lazy resolution).
     */
    public static LookupBatchPrefetcher compile(MappingJobDsl dsl, RowSchema sourceSchema) {
        return compileExpressions(collectDslExpressions(dsl), sourceSchema);
    }

    /**
     * Compiles a prefetcher directly from a list of Aviator expressions (useful for expression sandbox evaluation).
     */
    public static LookupBatchPrefetcher compileExpressions(List<String> expressions, RowSchema sourceSchema) {
        if (expressions == null || expressions.isEmpty()) {
            return new LookupBatchPrefetcher(false, false, Collections.<LookupDescriptor>emptyList());
        }
        boolean foundTarget = false;
        boolean foundSource = false;
        List<LookupDescriptor> list = new ArrayList<LookupDescriptor>();
        Set<String> dedupKeys = new HashSet<String>();

        for (String expr : expressions) {
            if (expr == null || expr.trim().isEmpty()) {
                continue;
            }
            List<LookupCallOccurrence> calls = scanLookupCalls(expr);
            for (int i = 0; i < calls.size(); i++) {
                LookupCallOccurrence occ = calls.get(i);
                boolean isSource = "sourceRow".equals(occ.fnName) || "sourceSql".equals(occ.fnName);
                if (isSource) {
                    foundSource = true;
                } else {
                    foundTarget = true;
                }

                LookupDescriptor desc;
                if ("dbLookup".equals(occ.fnName)) {
                    desc = parseDbLookupDescriptor(occ.rawArgs, sourceSchema);
                } else {
                    desc = parseSqlLookupDescriptor(isSource, occ.rawArgs, sourceSchema);
                }
                if (desc != null) {
                    String dedupKey = buildDescriptorDedupKey(desc);
                    if (dedupKeys.add(dedupKey)) {
                        list.add(desc);
                    }
                }
            }
        }
        return new LookupBatchPrefetcher(foundTarget, foundSource, list);
    }

    public boolean hasAnyLookups() {
        return hasTargetLookups || hasSourceLookups;
    }

    public boolean hasTargetLookups() {
        return hasTargetLookups;
    }

    public boolean hasSourceLookups() {
        return hasSourceLookups;
    }

    public boolean hasBatchableLookups() {
        for (int i = 0; i < descriptors.size(); i++) {
            if (descriptors.get(i).isBatchable()) {
                return true;
            }
        }
        return false;
    }

    public int getDescriptorCount() {
        return descriptors.size();
    }

    /**
     * Attempts to preload small lookup tables (<= smallTableThreshold rows) into memory once before shard dispatch.
     * - Source lookup tables are always eligible (source DB is read-only).
     * - Target lookup tables are NEVER preloaded if present in activeWriteTargetTablesLower.
     * - Multiple descriptors targeting the same table/key/filter/order are deduplicated and their SELECT columns merged.
     */
    public void preloadSmallTables(TargetLookupCache targetCache,
                                   TargetLookupCache sourceCache,
                                   Set<String> activeWriteTargetTablesLower,
                                   int smallTableThreshold,
                                   AtomicBoolean cancelled) {
        if (smallTableThreshold <= 0 || descriptors.isEmpty()) {
            return;
        }
        if (cancelled != null && cancelled.get()) {
            return;
        }

        Set<String> activeWriteNormalized = normalizeTableNameSet(activeWriteTargetTablesLower);

        // Group descriptors by (side, dbLookupMode, effectiveSchemaLower, tableLower, matchColsLower, constCondsSig, orderBySig)
        Map<String, List<LookupDescriptor>> groups = new LinkedHashMap<String, List<LookupDescriptor>>();
        for (int i = 0; i < descriptors.size(); i++) {
            LookupDescriptor d = descriptors.get(i);
            if (d.preloaded) {
                continue;
            }
            TargetLookupCache cache = d.sourceSide ? sourceCache : targetCache;
            if (cache == null) {
                continue;
            }
            String effectiveSchema = (d.schema != null && !d.schema.trim().isEmpty())
                    ? d.schema.trim()
                    : (cache.getDefaultSchema() != null ? cache.getDefaultSchema().trim() : "");
            if (!d.sourceSide && isActivelyWrittenTarget(effectiveSchema, d.table, activeWriteNormalized)) {
                log.debug("Skipping small-table preload for actively written target table: {}", d.table);
                continue;
            }
            String groupKey = buildPreloadGroupKey(d, effectiveSchema);
            groups.computeIfAbsent(groupKey, k -> new ArrayList<LookupDescriptor>()).add(d);
        }

        for (List<LookupDescriptor> members : groups.values()) {
            if (cancelled != null && cancelled.get()) {
                break;
            }
            LookupDescriptor head = members.get(0);
            TargetLookupCache cache = head.sourceSide ? sourceCache : targetCache;
            if (cache == null) {
                continue;
            }
            TargetLookupCache.PreloadSpec preloadSpec = buildMergedPreloadSpec(members);
            boolean ok = cache.tryPreloadSmallTable(preloadSpec, smallTableThreshold);
            if (ok) {
                for (int i = 0; i < members.size(); i++) {
                    members.get(i).preloaded = true;
                }
            }
        }
    }

    /**
     * Batch-prefetches lookup values for a chunk of RowData BEFORE per-row transformation runs.
     * Automatically skips descriptors already satisfied by small-table full preload.
     */
    public void prefetchChunk(List<RowData> chunk,
                              RowSchema sourceSchema,
                              TargetLookupCache targetCache,
                              TargetLookupCache sourceCache,
                              int batchSize,
                              AtomicBoolean cancelled) {
        if (chunk == null || chunk.isEmpty() || descriptors.isEmpty()) {
            return;
        }
        if (cancelled != null && cancelled.get()) {
            return;
        }
        for (int dIdx = 0; dIdx < descriptors.size(); dIdx++) {
            if (cancelled != null && cancelled.get()) {
                break;
            }
            LookupDescriptor desc = descriptors.get(dIdx);
            if (desc.preloaded || !desc.isBatchable()) {
                continue;
            }
            TargetLookupCache cache = desc.sourceSide ? sourceCache : targetCache;
            if (cache == null) {
                continue;
            }
            ParsedSourceKeyExpr keyExpr = desc.sourceKeyExprs.get(0);
            int colIdx = resolveSourceColIdx(desc, keyExpr, sourceSchema);
            if (colIdx < 0) {
                continue;
            }
            List<Object> keys = new ArrayList<Object>(chunk.size());
            for (int r = 0; r < chunk.size(); r++) {
                RowData row = chunk.get(r);
                if (row == null) {
                    continue;
                }
                Object[] vals = row.getValues();
                if (vals == null || colIdx >= vals.length) {
                    continue;
                }
                Object raw = vals[colIdx];
                if (raw == null) {
                    continue;
                }
                Object transformed = keyExpr.apply(raw);
                if (transformed != null) {
                    keys.add(transformed);
                }
            }
            if (keys.isEmpty()) {
                continue;
            }
            if (desc.dbLookup) {
                cache.prefetchDbLookupBatch(desc.dbLookupTableArg, desc.dbLookupMatchCol, desc.dbLookupReturnCol, keys, batchSize);
            } else if (desc.batchQuerySpec != null) {
                cache.prefetchSimpleQueryBatch(desc.batchQuerySpec, keys, batchSize);
            }
        }
    }

    private static int resolveSourceColIdx(LookupDescriptor desc, ParsedSourceKeyExpr keyExpr, RowSchema runtimeSchema) {
        if (runtimeSchema != null) {
            Integer idx = runtimeSchema.indexOf(keyExpr.colRef);
            if (idx != null) {
                return idx.intValue();
            }
        }
        return desc.singleSourceColIdx;
    }

    private static List<String> collectDslExpressions(MappingJobDsl dsl) {
        if (dsl == null) {
            return Collections.emptyList();
        }
        List<String> exprs = new ArrayList<String>();
        if (dsl.getContextVars() != null) {
            for (MappingJobDsl.ContextVarSpec cv : dsl.getContextVars()) {
                if (cv != null && cv.getExpr() != null && !cv.getExpr().trim().isEmpty()) {
                    exprs.add(cv.getExpr());
                }
            }
        }
        if (dsl.getIdMappingOutput() != null && dsl.getIdMappingOutput().isEnabled()) {
            if (dsl.getIdMappingOutput().getOldKeyExpr() != null && !dsl.getIdMappingOutput().getOldKeyExpr().trim().isEmpty()) {
                exprs.add(dsl.getIdMappingOutput().getOldKeyExpr());
            }
            if (dsl.getIdMappingOutput().getNewKeyExpr() != null && !dsl.getIdMappingOutput().getNewKeyExpr().trim().isEmpty()) {
                exprs.add(dsl.getIdMappingOutput().getNewKeyExpr());
            }
        }
        if (dsl.getTargets() != null) {
            for (MappingJobDsl.TargetTableSpec ts : dsl.getTargets()) {
                if (ts == null) {
                    continue;
                }
                String rc = ts.getRouteCondition();
                if (rc != null && !rc.trim().isEmpty() && !"true".equalsIgnoreCase(rc.trim())) {
                    exprs.add(rc);
                }
                for (MappingJobDsl.FieldMappingSpec fm : MappingJobDsl.effectiveFieldMappings(ts)) {
                    if (fm != null && "EXPR".equalsIgnoreCase(fm.getMode())
                            && fm.getExpr() != null && !fm.getExpr().trim().isEmpty()) {
                        exprs.add(fm.getExpr());
                    }
                }
            }
        }
        return exprs;
    }

    private static LookupDescriptor parseDbLookupDescriptor(List<String> rawArgs, RowSchema sourceSchema) {
        if (rawArgs.size() != 4 && rawArgs.size() != 5) {
            return null;
        }
        String tableArg = unquoteAviatorString(rawArgs.get(0));
        String matchCol = unquoteAviatorString(rawArgs.get(1));
        String returnCol = unquoteAviatorString(rawArgs.get(3));
        if (tableArg == null || matchCol == null || returnCol == null) {
            return null;
        }
        tableArg = tableArg.trim();
        matchCol = matchCol.trim();
        returnCol = returnCol.trim();
        if (!SAFE_IDENT.matcher(tableArg).matches()
                || !SAFE_IDENT.matcher(matchCol).matches()
                || !SAFE_IDENT.matcher(returnCol).matches()) {
            return null;
        }
        ParsedSourceKeyExpr keyExpr = parseSourceKeyExpr(rawArgs.get(2));
        if (keyExpr == null) {
            return null;
        }
        int colIdx = -1;
        if (sourceSchema != null) {
            Integer idx = sourceSchema.indexOf(keyExpr.colRef);
            if (idx == null) {
                return null;
            }
            colIdx = idx.intValue();
        }
        String schema = null;
        String table = tableArg;
        int dot = tableArg.indexOf('.');
        if (dot > 0 && dot < tableArg.length() - 1) {
            schema = tableArg.substring(0, dot).trim();
            table = tableArg.substring(dot + 1).trim();
        }
        return new LookupDescriptor(tableArg, schema, table, matchCol, returnCol, keyExpr, colIdx);
    }

    private static LookupDescriptor parseSqlLookupDescriptor(boolean isSource,
                                                             List<String> rawArgs,
                                                             RowSchema sourceSchema) {
        if (rawArgs.isEmpty()) {
            return null;
        }
        String rawSql = unquoteAviatorString(rawArgs.get(0));
        if (rawSql == null) {
            return null;
        }
        String trimmedSql = rawSql.trim();
        if (trimmedSql.isEmpty()) {
            return null;
        }
        try {
            TargetLookupCache.validateReadOnlyQuery(trimmedSql, isSource);
        } catch (Exception ignored) {
            return null;
        }

        if (hasSqlCommentOutsideStrings(trimmedSql)) {
            return null;
        }
        String noStrSql = maskSqlStringLiterals(trimmedSql);
        if (COMPLEX_SQL_KEYWORDS.matcher(noStrSql).find()) {
            return null;
        }

        Matcher m = SIMPLE_SELECT_SQL.matcher(trimmedSql);
        if (!m.matches()) {
            return null;
        }

        String selectPart = m.group(1).trim();
        String rawFrom = m.group(2).trim();
        String tableAlias = m.group(3) != null ? m.group(3).trim() : null;
        String wherePart = m.group(4) != null ? m.group(4).trim() : null;
        String rawOrderBy = m.group(5) != null ? m.group(5).trim() : null;
        String orderDir = m.group(6) != null ? m.group(6).trim().toUpperCase(Locale.ROOT) : "ASC";

        if (tableAlias != null && RESERVED_TABLE_ALIASES.contains(tableAlias.toUpperCase(Locale.ROOT))) {
            return null;
        }
        if (!SAFE_SQL_TABLE.matcher(rawFrom).matches()) {
            return null;
        }
        if (wherePart == null || wherePart.isEmpty()) {
            return null;
        }
        // Reject parenthesized subqueries or function calls in WHERE
        if (hasParensOutsideSqlStrings(wherePart)) {
            return null;
        }

        // Parse SELECT list
        List<String> selectCols = new ArrayList<String>();
        List<String> rawSelectCols = new ArrayList<String>();
        if ("*".equals(selectPart) || (tableAlias != null && (tableAlias + ".*").equalsIgnoreCase(selectPart))) {
            selectCols.add("*");
            rawSelectCols.add("*");
        } else {
            String[] parts = selectPart.split(",");
            for (String p : parts) {
                String tok = stripAliasPrefix(p.trim(), tableAlias);
                if (!SAFE_SQL_IDENT.matcher(tok).matches()) {
                    return null;
                }
                selectCols.add(unquoteIdent(tok));
                rawSelectCols.add(tok);
            }
            if (selectCols.isEmpty()) {
                return null;
            }
        }

        // Parse FROM schema.table
        String cleanFrom = unquoteQualifiedTable(rawFrom);
        String schema = null;
        String table = cleanFrom;
        int dot = cleanFrom.indexOf('.');
        if (dot > 0 && dot < cleanFrom.length() - 1) {
            schema = cleanFrom.substring(0, dot).trim();
            table = cleanFrom.substring(dot + 1).trim();
        }

        // Parse ORDER BY column
        String orderByCol = null;
        String rawOrderByCol = null;
        if (rawOrderBy != null && !rawOrderBy.isEmpty()) {
            String strippedOrd = stripAliasPrefix(rawOrderBy, tableAlias);
            if (!SAFE_SQL_IDENT.matcher(strippedOrd).matches()) {
                return null;
            }
            orderByCol = unquoteIdent(strippedOrd);
            rawOrderByCol = strippedOrd;
        }

        // Parse WHERE predicates split by top-level AND
        List<String> clauses = splitWhereByAnd(wherePart);
        if (clauses.isEmpty()) {
            return null;
        }
        int boundArgCount = rawArgs.size() - 1;
        Object[] templateParams = new Object[boundArgCount];
        int paramIdx = 0;

        List<String> matchCols = new ArrayList<String>();
        List<String> rawMatchCols = new ArrayList<String>();
        List<ParsedSourceKeyExpr> sourceKeyExprs = new ArrayList<ParsedSourceKeyExpr>();
        List<Integer> matchParamIdxList = new ArrayList<Integer>();
        List<TargetLookupCache.ConstCondition> constConditions = new ArrayList<TargetLookupCache.ConstCondition>();

        for (int ci = 0; ci < clauses.size(); ci++) {
            String clause = clauses.get(ci).trim();
            String[] sides = splitSimpleEquality(clause);
            if (sides == null) {
                return null;
            }
            String lhs = sides[0].trim();
            String rhs = sides[1].trim();
            // Support either col = rhs OR rhs = col
            String colSide;
            String valSide;
            String lhsStripped = stripAliasPrefix(lhs, tableAlias);
            String rhsStripped = stripAliasPrefix(rhs, tableAlias);
            if (SAFE_SQL_IDENT.matcher(lhsStripped).matches() && !isSqlLiteral(lhs)) {
                colSide = lhsStripped;
                valSide = rhs;
            } else if (SAFE_SQL_IDENT.matcher(rhsStripped).matches() && !isSqlLiteral(rhs)) {
                colSide = rhsStripped;
                valSide = lhs;
            } else {
                return null;
            }
            String cleanCol = unquoteIdent(colSide);

            if ("?".equals(valSide)) {
                if (paramIdx >= boundArgCount) {
                    return null;
                }
                String aviatorArg = rawArgs.get(paramIdx + 1).trim();
                Object constVal = tryParseAviatorConstant(aviatorArg);
                if (constVal != null) {
                    templateParams[paramIdx] = constVal;
                    constConditions.add(new TargetLookupCache.ConstCondition(cleanCol, colSide, constVal));
                    paramIdx++;
                } else {
                    ParsedSourceKeyExpr keyExpr = parseSourceKeyExpr(aviatorArg);
                    if (keyExpr == null) {
                        return null;
                    }
                    templateParams[paramIdx] = null;
                    matchCols.add(cleanCol);
                    rawMatchCols.add(colSide);
                    sourceKeyExprs.add(keyExpr);
                    matchParamIdxList.add(Integer.valueOf(paramIdx));
                    paramIdx++;
                }
            } else {
                Object inlineConst = tryParseSqlLiteral(valSide);
                if (inlineConst == null) {
                    return null;
                }
                constConditions.add(new TargetLookupCache.ConstCondition(cleanCol, colSide, inlineConst));
            }
        }

        if (paramIdx != boundArgCount) {
            return null;
        }
        // Pure constant queries (0 dynamic columns) already hit L1 cache on row 1; cap composite preload keys to <= 4
        if (matchCols.isEmpty() || matchCols.size() > 4) {
            return null;
        }

        int singleColIdx = -1;
        if (sourceSchema != null) {
            for (int k = 0; k < sourceKeyExprs.size(); k++) {
                Integer idx = sourceSchema.indexOf(sourceKeyExprs.get(k).colRef);
                if (idx == null) {
                    return null;
                }
                if (k == 0) {
                    singleColIdx = idx.intValue();
                }
            }
        }

        int[] matchParamIndices = new int[matchParamIdxList.size()];
        for (int k = 0; k < matchParamIdxList.size(); k++) {
            matchParamIndices[k] = matchParamIdxList.get(k).intValue();
        }

        return new LookupDescriptor(
                isSource,
                trimmedSql,
                schema,
                table,
                rawFrom,
                matchCols,
                rawMatchCols,
                selectCols,
                rawSelectCols,
                constConditions,
                templateParams,
                matchParamIndices,
                orderByCol,
                rawOrderByCol,
                orderDir,
                sourceKeyExprs,
                singleColIdx);
    }

    private static TargetLookupCache.PreloadSpec buildMergedPreloadSpec(List<LookupDescriptor> members) {
        LookupDescriptor head = members.get(0);
        boolean allCols = false;
        LinkedHashMap<String, String> mergedCols = new LinkedHashMap<String, String>();
        for (int i = 0; i < members.size(); i++) {
            LookupDescriptor d = members.get(i);
            if (d.selectCols.size() == 1 && "*".equals(d.selectCols.get(0))) {
                allCols = true;
                break;
            }
            for (int c = 0; c < d.selectCols.size(); c++) {
                String clean = d.selectCols.get(c);
                String raw = d.rawSelectColsSql.get(c);
                String key = clean.toLowerCase(Locale.ROOT);
                if (!mergedCols.containsKey(key)) {
                    mergedCols.put(key, raw);
                }
            }
        }

        List<String> selectCols;
        List<String> rawSelectCols;
        if (allCols) {
            selectCols = Collections.singletonList("*");
            rawSelectCols = Collections.singletonList("*");
        } else {
            selectCols = new ArrayList<String>(mergedCols.size());
            rawSelectCols = new ArrayList<String>(mergedCols.size());
            for (Map.Entry<String, String> e : mergedCols.entrySet()) {
                selectCols.add(unquoteIdent(e.getValue()));
                rawSelectCols.add(e.getValue());
            }
        }

        List<TargetLookupCache.SqlPreloadBindingSpec> sqlBindings = new ArrayList<TargetLookupCache.SqlPreloadBindingSpec>();
        List<TargetLookupCache.DbLookupPreloadBindingSpec> dbBindings = new ArrayList<TargetLookupCache.DbLookupPreloadBindingSpec>();
        Set<String> seenSqlBindings = new HashSet<String>();
        Set<String> seenDbBindings = new HashSet<String>();
        for (int i = 0; i < members.size(); i++) {
            LookupDescriptor d = members.get(i);
            if (d.dbLookup) {
                String dbKey = (d.dbLookupTableArg + "|" + d.dbLookupMatchCol + "|" + d.dbLookupReturnCol)
                        .toLowerCase(Locale.ROOT);
                if (seenDbBindings.add(dbKey)) {
                    dbBindings.add(new TargetLookupCache.DbLookupPreloadBindingSpec(
                            d.dbLookupTableArg, d.dbLookupMatchCol, d.dbLookupReturnCol));
                }
            } else if (d.originalSql != null) {
                String sqlKey = d.originalSql + "|" + Arrays.toString(d.matchParamIndices)
                        + "|" + Arrays.toString(d.templateParams);
                if (seenSqlBindings.add(sqlKey)) {
                    sqlBindings.add(new TargetLookupCache.SqlPreloadBindingSpec(
                            d.originalSql, d.matchParamIndices, d.templateParams, d.selectCols));
                }
            }
        }

        return new TargetLookupCache.PreloadSpec(
                head.schema,
                head.table,
                head.rawFromTableSql,
                head.dbLookup,
                head.matchCols,
                head.rawMatchColsSql,
                selectCols,
                rawSelectCols,
                head.constConditions,
                head.orderByCol,
                head.rawOrderByColSql,
                head.orderDir,
                sqlBindings,
                dbBindings);
    }

    private static String buildPreloadGroupKey(LookupDescriptor d, String effectiveSchema) {
        StringBuilder sb = new StringBuilder(96);
        sb.append(d.sourceSide ? 'S' : 'T').append('|')
                .append(d.dbLookup ? 'D' : 'Q').append('|')
                .append(effectiveSchema.toLowerCase(Locale.ROOT)).append('|')
                .append(d.table.toLowerCase(Locale.ROOT)).append('|');
        for (int i = 0; i < d.matchCols.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(d.matchCols.get(i).toLowerCase(Locale.ROOT));
        }
        sb.append('|');
        if (!d.constConditions.isEmpty()) {
            List<String> parts = new ArrayList<String>(d.constConditions.size());
            for (TargetLookupCache.ConstCondition cc : d.constConditions) {
                parts.add(cc.getColumn().toLowerCase(Locale.ROOT) + "=" + String.valueOf(cc.getValue()));
            }
            Collections.sort(parts);
            for (int i = 0; i < parts.size(); i++) {
                if (i > 0) sb.append('&');
                sb.append(parts.get(i));
            }
        }
        sb.append('|');
        if (d.orderByCol != null && !d.orderByCol.isEmpty()) {
            sb.append(d.orderByCol.toLowerCase(Locale.ROOT)).append(':').append(d.orderDir);
        }
        return sb.toString();
    }

    private static String buildDescriptorDedupKey(LookupDescriptor d) {
        StringBuilder sb = new StringBuilder(128);
        sb.append(d.sourceSide ? "S|" : "T|").append(d.dbLookup ? "DB|" : "SQL|");
        if (d.dbLookup) {
            sb.append(d.dbLookupTableArg).append('|').append(d.dbLookupMatchCol).append('|').append(d.dbLookupReturnCol);
        } else {
            sb.append(d.originalSql);
            for (Object p : d.templateParams) {
                sb.append('\u0001').append(p);
            }
        }
        for (ParsedSourceKeyExpr k : d.sourceKeyExprs) {
            sb.append('|').append(k.colRef.toLowerCase(Locale.ROOT)).append(':').append(k.transform.name());
        }
        return sb.toString();
    }

    private static Set<String> normalizeTableNameSet(Set<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return Collections.emptySet();
        }
        Set<String> out = new HashSet<String>(raw.size() * 2);
        for (String s : raw) {
            if (s == null || s.trim().isEmpty()) {
                continue;
            }
            String clean = unquoteQualifiedTable(s.trim()).toLowerCase(Locale.ROOT);
            out.add(clean);
            int dot = clean.indexOf('.');
            if (dot > 0 && dot < clean.length() - 1) {
                out.add(clean.substring(dot + 1));
            }
        }
        return out;
    }

    private static boolean isActivelyWrittenTarget(String effectiveSchema, String table, Set<String> activeWriteNormalized) {
        if (activeWriteNormalized.isEmpty() || table == null) {
            return false;
        }
        String tLow = table.trim().toLowerCase(Locale.ROOT);
        if (activeWriteNormalized.contains(tLow)) {
            return true;
        }
        if (effectiveSchema != null && !effectiveSchema.trim().isEmpty()) {
            return activeWriteNormalized.contains(effectiveSchema.trim().toLowerCase(Locale.ROOT) + "." + tLow);
        }
        return false;
    }

    /**
     * Scans an Aviator expression for all dbLookup / targetRow / targetSql / sourceRow / sourceSql calls,
     * ignoring Aviator comments (## ...), string literals, and property accesses (obj.targetRow(...)).
     */
    private static List<LookupCallOccurrence> scanLookupCalls(String expr) {
        if (expr == null || expr.isEmpty()) {
            return Collections.emptyList();
        }
        // Quick substring pre-filter before character scan
        if (!expr.contains("dbLookup") && !expr.contains("targetRow") && !expr.contains("targetSql")
                && !expr.contains("sourceRow") && !expr.contains("sourceSql")) {
            return Collections.emptyList();
        }
        List<LookupCallOccurrence> out = new ArrayList<LookupCallOccurrence>(2);
        int len = expr.length();
        int i = 0;
        while (i < len) {
            char c = expr.charAt(i);
            if (c == '#' && i + 1 < len && expr.charAt(i + 1) == '#') {
                i += 2;
                while (i < len && expr.charAt(i) != '\n' && expr.charAt(i) != '\r') i++;
                continue;
            }
            if (c == '\'' || c == '"') {
                i = skipAviatorString(expr, i);
                continue;
            }
            if (Character.isLetter(c) || c == '_' || c == '$') {
                int start = i++;
                while (i < len && (Character.isLetterOrDigit(expr.charAt(i))
                        || expr.charAt(i) == '_' || expr.charAt(i) == '$')) {
                    i++;
                }
                String ident = expr.substring(start, i);
                if ("dbLookup".equals(ident) || "targetRow".equals(ident) || "targetSql".equals(ident)
                        || "sourceRow".equals(ident) || "sourceSql".equals(ident)) {
                    int prev = start - 1;
                    while (prev >= 0 && Character.isWhitespace(expr.charAt(prev))) prev--;
                    if (prev >= 0 && expr.charAt(prev) == '.') {
                        continue;
                    }
                    int p = skipAviatorWsAndComments(expr, i);
                    if (p < len && expr.charAt(p) == '(') {
                        int closeIdx = findMatchingCloseParen(expr, p);
                        if (closeIdx > p) {
                            String argBody = expr.substring(p + 1, closeIdx);
                            List<String> args = splitTopLevelArgs(argBody);
                            out.add(new LookupCallOccurrence(ident, args));
                            // Continue scanning inside args (in case of nested calls) by advancing past '('
                            i = p + 1;
                            continue;
                        }
                    }
                }
                continue;
            }
            i++;
        }
        return out;
    }

    private static int skipAviatorWsAndComments(String s, int pos) {
        int i = pos;
        int len = s.length();
        while (i < len) {
            char c = s.charAt(i);
            if (Character.isWhitespace(c)) {
                i++;
            } else if (c == '#' && i + 1 < len && s.charAt(i + 1) == '#') {
                i += 2;
                while (i < len && s.charAt(i) != '\n' && s.charAt(i) != '\r') i++;
            } else {
                break;
            }
        }
        return i;
    }

    private static int skipAviatorString(String s, int start) {
        char q = s.charAt(start);
        int i = start + 1;
        int len = s.length();
        while (i < len) {
            char c = s.charAt(i);
            if (c == '\\') {
                i += 2;
                continue;
            }
            if (c == q) {
                return i + 1;
            }
            i++;
        }
        return len;
    }

    private static int findMatchingCloseParen(String s, int openParenIdx) {
        int depth = 0;
        int len = s.length();
        int i = openParenIdx;
        while (i < len) {
            char c = s.charAt(i);
            if (c == '#' && i + 1 < len && s.charAt(i + 1) == '#') {
                i += 2;
                while (i < len && s.charAt(i) != '\n' && s.charAt(i) != '\r') i++;
                continue;
            }
            if (c == '\'' || c == '"') {
                i = skipAviatorString(s, i);
                continue;
            }
            if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
                if (depth == 0) {
                    return i;
                }
            }
            i++;
        }
        return -1;
    }

    private static List<String> splitTopLevelArgs(String body) {
        if (body == null || body.trim().isEmpty()) {
            return Collections.emptyList();
        }
        List<String> out = new ArrayList<String>();
        StringBuilder cur = new StringBuilder();
        int depth = 0;
        int len = body.length();
        int i = 0;
        while (i < len) {
            char c = body.charAt(i);
            if (c == '\'' || c == '"') {
                int end = skipAviatorString(body, i);
                cur.append(body, i, end);
                i = end;
                continue;
            }
            if (c == '(' || c == '[' || c == '{') {
                depth++;
                cur.append(c);
                i++;
                continue;
            }
            if (c == ')' || c == ']' || c == '}') {
                depth = Math.max(0, depth - 1);
                cur.append(c);
                i++;
                continue;
            }
            if (c == ',' && depth == 0) {
                out.add(cur.toString().trim());
                cur.setLength(0);
                i++;
                continue;
            }
            cur.append(c);
            i++;
        }
        if (cur.length() > 0 || !out.isEmpty()) {
            out.add(cur.toString().trim());
        }
        return out;
    }

    private static String unquoteAviatorString(String raw) {
        if (raw == null) {
            return null;
        }
        String s = raw.trim();
        if (s.length() < 2) {
            return null;
        }
        char q = s.charAt(0);
        if ((q != '\'' && q != '"') || s.charAt(s.length() - 1) != q) {
            return null;
        }
        StringBuilder sb = new StringBuilder(s.length() - 2);
        int i = 1;
        int end = s.length() - 1;
        while (i < end) {
            char c = s.charAt(i);
            if (c == '\\') {
                if (i + 1 >= end) {
                    return null;
                }
                char nxt = s.charAt(i + 1);
                switch (nxt) {
                    case 'n': sb.append('\n'); i += 2; break;
                    case 'r': sb.append('\r'); i += 2; break;
                    case 't': sb.append('\t'); i += 2; break;
                    case 'b': sb.append('\b'); i += 2; break;
                    case 'f': sb.append('\f'); i += 2; break;
                    case '\\': sb.append('\\'); i += 2; break;
                    case '\'': sb.append('\''); i += 2; break;
                    case '"': sb.append('"'); i += 2; break;
                    case 'u': {
                        if (i + 5 >= end) {
                            return null;
                        }
                        int cp = parseHex4(s, i + 2);
                        if (cp < 0) return null;
                        sb.append((char) cp);
                        i += 6;
                        break;
                    }
                    default:
                        sb.append(nxt);
                        i += 2;
                        break;
                }
                continue;
            }
            if (c == q) {
                return null; // Unescaped quote inside means concatenated expression like 'a' + 'b'
            }
            if (c == '#' && i + 1 < end && s.charAt(i + 1) == '{') {
                return null; // Reject #{...} interpolation
            }
            sb.append(c);
            i++;
        }
        return sb.toString();
    }

    private static int parseHex4(String s, int offset) {
        int val = 0;
        for (int k = 0; k < 4; k++) {
            int d = Character.digit(s.charAt(offset + k), 16);
            if (d < 0) return -1;
            val = (val << 4) | d;
        }
        return val;
    }

    private static ParsedSourceKeyExpr parseSourceKeyExpr(String raw) {
        if (raw == null) {
            return null;
        }
        String s = stripOuterParens(raw.trim());
        if (s.isEmpty() || s.startsWith("$") || "nil".equals(s) || "true".equals(s) || "false".equals(s)) {
            return null;
        }
        KeyTransform transform = KeyTransform.NONE;
        Matcher m = KEY_TRANSFORM_CALL.matcher(s);
        if (m.matches()) {
            String fn = m.group(1);
            String inner = stripOuterParens(m.group(2).trim());
            if ("trim".equals(fn)) transform = KeyTransform.TRIM;
            else if ("upper".equals(fn)) transform = KeyTransform.UPPER;
            else if ("lower".equals(fn)) transform = KeyTransform.LOWER;
            s = inner;
        }
        if (s.isEmpty() || s.startsWith("$") || "nil".equals(s) || "true".equals(s) || "false".equals(s)) {
            return null;
        }
        if (!SOURCE_COL_PATH.matcher(s).matches()) {
            return null;
        }
        return new ParsedSourceKeyExpr(s, transform);
    }

    private static Object tryParseAviatorConstant(String raw) {
        if (raw == null) {
            return null;
        }
        String s = raw.trim();
        if (s.isEmpty()) {
            return null;
        }
        String str = unquoteAviatorString(s);
        if (str != null) {
            return str;
        }
        if ("true".equals(s)) {
            return Boolean.TRUE;
        }
        if ("false".equals(s)) {
            return Boolean.FALSE;
        }
        if (INT_LITERAL.matcher(s).matches()) {
            try {
                return Long.valueOf(Long.parseLong(s));
            } catch (NumberFormatException ignored) {
                return new BigDecimal(s);
            }
        }
        if (DECIMAL_LITERAL.matcher(s).matches()) {
            if (s.endsWith("M") || s.endsWith("m")) {
                return new BigDecimal(s.substring(0, s.length() - 1));
            }
            try {
                return Double.valueOf(Double.parseDouble(s));
            } catch (NumberFormatException ignored) {
            }
        }
        return null;
    }

    private static Object tryParseSqlLiteral(String raw) {
        if (raw == null) {
            return null;
        }
        String s = raw.trim();
        if (s.length() >= 2 && s.startsWith("'") && s.endsWith("'")) {
            StringBuilder sb = new StringBuilder(s.length() - 2);
            for (int i = 1; i < s.length() - 1; i++) {
                char c = s.charAt(i);
                if (c == '\'') {
                    if (i + 1 < s.length() - 1 && s.charAt(i + 1) == '\'') {
                        sb.append('\'');
                        i++;
                    } else {
                        return null;
                    }
                } else {
                    sb.append(c);
                }
            }
            return sb.toString();
        }
        if (INT_LITERAL.matcher(s).matches()) {
            try {
                return Long.valueOf(Long.parseLong(s));
            } catch (NumberFormatException ignored) {
                return new BigDecimal(s);
            }
        }
        if (DECIMAL_LITERAL.matcher(s).matches() && !s.endsWith("M") && !s.endsWith("m")) {
            try {
                return new BigDecimal(s);
            } catch (NumberFormatException ignored) {
            }
        }
        return null;
    }

    private static boolean isSqlLiteral(String raw) {
        String s = raw.trim();
        return (s.length() >= 2 && s.startsWith("'") && s.endsWith("'"))
                || INT_LITERAL.matcher(s).matches()
                || DECIMAL_LITERAL.matcher(s).matches();
    }

    private static String stripOuterParens(String s) {
        String cur = s;
        while (cur.length() >= 2 && cur.charAt(0) == '(' && cur.charAt(cur.length() - 1) == ')') {
            int close = findMatchingCloseParen(cur, 0);
            if (close == cur.length() - 1) {
                cur = cur.substring(1, cur.length() - 1).trim();
            } else {
                break;
            }
        }
        return cur;
    }

    private static String stripAliasPrefix(String token, String tableAlias) {
        if (token == null) return "";
        int dot = token.indexOf('.');
        if (dot > 0 && dot < token.length() - 1) {
            String prefix = unquoteIdent(token.substring(0, dot));
            if (tableAlias != null && prefix.equalsIgnoreCase(tableAlias)) {
                return token.substring(dot + 1).trim();
            }
            return ""; // Unknown table prefix -> reject
        }
        return token;
    }

    private static String unquoteIdent(String raw) {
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

    private static String unquoteQualifiedTable(String raw) {
        int dot = raw.indexOf('.');
        if (dot > 0 && dot < raw.length() - 1) {
            return unquoteIdent(raw.substring(0, dot)) + "." + unquoteIdent(raw.substring(dot + 1));
        }
        return unquoteIdent(raw);
    }

    private static boolean hasSqlCommentOutsideStrings(String sql) {
        boolean inSingle = false;
        int len = sql.length();
        for (int i = 0; i < len; i++) {
            char c = sql.charAt(i);
            if (inSingle) {
                if (c == '\'') {
                    if (i + 1 < len && sql.charAt(i + 1) == '\'') i++;
                    else inSingle = false;
                }
                continue;
            }
            if (c == '\'') {
                inSingle = true;
            } else if (c == '-' && i + 1 < len && sql.charAt(i + 1) == '-') {
                return true;
            } else if (c == '/' && i + 1 < len && sql.charAt(i + 1) == '*') {
                return true;
            }
        }
        return false;
    }

    private static boolean hasParensOutsideSqlStrings(String sql) {
        boolean inSingle = false;
        int len = sql.length();
        for (int i = 0; i < len; i++) {
            char c = sql.charAt(i);
            if (inSingle) {
                if (c == '\'') {
                    if (i + 1 < len && sql.charAt(i + 1) == '\'') i++;
                    else inSingle = false;
                }
                continue;
            }
            if (c == '\'') {
                inSingle = true;
            } else if (c == '(' || c == ')') {
                return true;
            }
        }
        return false;
    }

    private static String maskSqlStringLiterals(String sql) {
        StringBuilder sb = new StringBuilder(sql.length());
        boolean inSingle = false;
        int len = sql.length();
        for (int i = 0; i < len; i++) {
            char c = sql.charAt(i);
            if (inSingle) {
                if (c == '\'') {
                    if (i + 1 < len && sql.charAt(i + 1) == '\'') {
                        i++;
                    } else {
                        inSingle = false;
                        sb.append("''");
                    }
                }
                continue;
            }
            if (c == '\'') {
                inSingle = true;
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static List<String> splitWhereByAnd(String wherePart) {
        List<String> out = new ArrayList<String>();
        boolean inSingle = false;
        int len = wherePart.length();
        int segStart = 0;
        for (int i = 0; i < len; i++) {
            char c = wherePart.charAt(i);
            if (inSingle) {
                if (c == '\'') {
                    if (i + 1 < len && wherePart.charAt(i + 1) == '\'') i++;
                    else inSingle = false;
                }
                continue;
            }
            if (c == '\'') {
                inSingle = true;
                continue;
            }
            if ((c == 'A' || c == 'a') && i + 2 < len
                    && (wherePart.charAt(i + 1) == 'N' || wherePart.charAt(i + 1) == 'n')
                    && (wherePart.charAt(i + 2) == 'D' || wherePart.charAt(i + 2) == 'd')) {
                boolean prevWs = i > 0 && Character.isWhitespace(wherePart.charAt(i - 1));
                boolean nextWs = i + 3 < len && Character.isWhitespace(wherePart.charAt(i + 3));
                if (prevWs && nextWs) {
                    String part = wherePart.substring(segStart, i).trim();
                    if (!part.isEmpty()) {
                        out.add(part);
                    }
                    segStart = i + 3;
                    i += 2;
                }
            }
        }
        String tail = wherePart.substring(segStart).trim();
        if (!tail.isEmpty()) {
            out.add(tail);
        }
        return out;
    }

    private static String[] splitSimpleEquality(String clause) {
        boolean inSingle = false;
        int eqPos = -1;
        int len = clause.length();
        for (int i = 0; i < len; i++) {
            char c = clause.charAt(i);
            if (inSingle) {
                if (c == '\'') {
                    if (i + 1 < len && clause.charAt(i + 1) == '\'') i++;
                    else inSingle = false;
                }
                continue;
            }
            if (c == '\'') {
                inSingle = true;
                continue;
            }
            if (c == '!' || c == '<' || c == '>') {
                return null; // Reject !=, <>, <=, >=, <, >
            }
            if (c == '=') {
                if (eqPos >= 0) {
                    return null; // Multiple '=' in one clause
                }
                eqPos = i;
            }
        }
        if (eqPos <= 0 || eqPos >= len - 1) {
            return null;
        }
        return new String[]{clause.substring(0, eqPos), clause.substring(eqPos + 1)};
    }
}
