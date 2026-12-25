package com.company.migrator.engine;

import com.company.migrator.common.BizException;
import com.company.migrator.common.ErrorCode;
import com.company.migrator.dto.dsl.MappingJobDsl;
import com.company.migrator.spi.MetadataInspector;
import com.company.migrator.spi.SqlQuoter;
import com.company.migrator.spi.model.CanonicalType;
import com.company.migrator.spi.model.ColumnMeta;
import com.company.migrator.spi.model.TableMeta;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Compiles MappingJobDsl.SourceSpec into safe SELECT SQL with qualified column aliases
 * and optional projection pushdown (column pruning).
 */
public class SourceSqlBuilder {
    private static final Logger log = LoggerFactory.getLogger(SourceSqlBuilder.class);
    private static final int MAX_SAFE_ALIAS_BYTES = 30;
    private static final int MAX_PUSHED_SOURCE_LOOKUP_COLS = 64;
    private static final int MAX_PUSHED_SOURCE_JOINS = 16;
    private static final String PUSHED_JOIN_ALIAS_PREFIX = "__mslj";
    private static final Pattern SAFE_ALIAS_PATTERN = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]{0,30}$");
    private static final Pattern SAFE_SCHEMA_PATTERN = Pattern.compile("^[A-Za-z_][A-Za-z0-9_$]{0,63}$");
    private static final Pattern SAFE_PLAIN_NUMERIC_LITERAL = Pattern.compile("^[+-]?\\d+(?:\\.\\d+)?$");
    private static final Pattern FORBIDDEN_SQL = Pattern.compile(
            "(?is)\\b(INSERT|UPDATE|DELETE|DROP|ALTER|TRUNCATE|GRANT|REVOKE|MERGE|EXEC|EXECUTE|CALL|CREATE|COPY|DO|PREPARE)\\b"
            + "|\\bFOR\\s+(?:NO\\s+KEY\\s+)?UPDATE\\b"
            + "|\\bINTO\\s+(?:OUTFILE|DUMPFILE)\\b"
            + "|\\bSELECT\\b[\\s\\S]*?\\bINTO\\b");
    private static final Pattern LEADING_ON_PATTERN = Pattern.compile("(?i)^ON(?:\\s+|(?=\\())");
    private static final Pattern LEADING_WHERE_PATTERN = Pattern.compile("(?i)^WHERE(?:\\s+|(?=\\())");
    private static final Pattern LEADING_SELECT_OR_WITH_PATTERN = Pattern.compile("(?is)^[\\s(]*(SELECT|WITH)\\b");
    private static final Set<String> SQL_CLAUSE_STOP_KEYWORDS = Collections.unmodifiableSet(new HashSet<String>(Arrays.asList(
            "ON", "WHERE", "LEFT", "RIGHT", "INNER", "OUTER", "FULL", "CROSS", "NATURAL", "JOIN",
            "USING", "GROUP", "ORDER", "HAVING", "LIMIT", "FETCH", "OFFSET", "UNION", "INTERSECT",
            "MINUS", "EXCEPT", "START", "CONNECT", "FOR", "WINDOW", "QUALIFY", "SET", "INTO", "AS"
    )));
    private static final Set<String> SQL_EXPR_KEYWORDS = Collections.unmodifiableSet(new HashSet<String>(Arrays.asList(
            "SELECT", "FROM", "WHERE", "AND", "OR", "NOT", "IN", "IS", "NULL", "TRUE", "FALSE",
            "BETWEEN", "LIKE", "ILIKE", "ESCAPE", "EXISTS", "CASE", "WHEN", "THEN", "ELSE", "END",
            "CAST", "AS", "ON", "JOIN", "LEFT", "RIGHT", "INNER", "OUTER", "FULL", "CROSS",
            "SYSDATE", "SYSTIMESTAMP", "CURRENT_DATE", "CURRENT_TIMESTAMP", "CURRENT_TIME", "USER", "ROWNUM", "DUAL"
    )));

    public static class CompiledSourceSql {
        private final String sql;
        private final List<String> columnAliases;
        private final List<ColumnMeta> columnMetas;
        private final List<String> pkColumnAliases;
        private final Map<String, String> physicalAliasMap;
        private final List<String> disambiguatedColumns;
        private final List<TransformEngine.PushedSourceLookupSpec> pushedSourceLookups;
        private final Set<String> pushedSourceLookupKeys;

        public CompiledSourceSql(String sql, List<String> columnAliases,
                                 List<ColumnMeta> columnMetas, List<String> pkColumnAliases) {
            this(sql, columnAliases, columnMetas, pkColumnAliases,
                    Collections.<String, String>emptyMap(), Collections.<String>emptyList(),
                    Collections.<TransformEngine.PushedSourceLookupSpec>emptyList(), Collections.<String>emptySet());
        }

        public CompiledSourceSql(String sql, List<String> columnAliases,
                                 List<ColumnMeta> columnMetas, List<String> pkColumnAliases,
                                 Map<String, String> physicalAliasMap) {
            this(sql, columnAliases, columnMetas, pkColumnAliases, physicalAliasMap,
                    Collections.<String>emptyList(),
                    Collections.<TransformEngine.PushedSourceLookupSpec>emptyList(), Collections.<String>emptySet());
        }

        public CompiledSourceSql(String sql, List<String> columnAliases,
                                 List<ColumnMeta> columnMetas, List<String> pkColumnAliases,
                                 Map<String, String> physicalAliasMap,
                                 List<String> disambiguatedColumns) {
            this(sql, columnAliases, columnMetas, pkColumnAliases, physicalAliasMap, disambiguatedColumns,
                    Collections.<TransformEngine.PushedSourceLookupSpec>emptyList(), Collections.<String>emptySet());
        }

        public CompiledSourceSql(String sql, List<String> columnAliases,
                                 List<ColumnMeta> columnMetas, List<String> pkColumnAliases,
                                 Map<String, String> physicalAliasMap,
                                 List<String> disambiguatedColumns,
                                 List<TransformEngine.PushedSourceLookupSpec> pushedSourceLookups,
                                 Set<String> pushedSourceLookupKeys) {
            this.sql = sql;
            this.columnAliases = columnAliases;
            this.columnMetas = columnMetas;
            this.pkColumnAliases = pkColumnAliases;
            this.physicalAliasMap = physicalAliasMap != null
                    ? Collections.unmodifiableMap(new LinkedHashMap<String, String>(physicalAliasMap))
                    : Collections.<String, String>emptyMap();
            this.disambiguatedColumns = disambiguatedColumns != null
                    ? Collections.unmodifiableList(new ArrayList<String>(disambiguatedColumns))
                    : Collections.<String>emptyList();
            this.pushedSourceLookups = pushedSourceLookups != null && !pushedSourceLookups.isEmpty()
                    ? Collections.unmodifiableList(new ArrayList<TransformEngine.PushedSourceLookupSpec>(pushedSourceLookups))
                    : Collections.<TransformEngine.PushedSourceLookupSpec>emptyList();
            this.pushedSourceLookupKeys = pushedSourceLookupKeys != null && !pushedSourceLookupKeys.isEmpty()
                    ? Collections.unmodifiableSet(new LinkedHashSet<String>(pushedSourceLookupKeys))
                    : Collections.<String>emptySet();
        }

        public String getSql() { return sql; }
        public List<String> getColumnAliases() { return columnAliases; }
        public List<ColumnMeta> getColumnMetas() { return columnMetas; }
        public List<String> getPkColumnAliases() { return pkColumnAliases; }
        public Map<String, String> getPhysicalAliasMap() { return physicalAliasMap; }
        public List<String> getDisambiguatedColumns() { return disambiguatedColumns; }
        public List<TransformEngine.PushedSourceLookupSpec> getPushedSourceLookups() { return pushedSourceLookups; }
        public Set<String> getPushedSourceLookupKeys() { return pushedSourceLookupKeys; }

        /**
         * Resolves logical column alias (e.g. "t0.VERY_LONG_ORACLE_COLUMN_NAME") to its physical SQL alias
         * (e.g. "c_0" when shortened for Oracle 11g 30-byte identifier limits), or returns logicalAlias unchanged.
         */
        public String resolvePhysicalAlias(String logicalAlias) {
            if (logicalAlias == null) {
                return null;
            }
            String exact = physicalAliasMap.get(logicalAlias);
            if (exact != null) {
                return exact;
            }
            for (Map.Entry<String, String> e : physicalAliasMap.entrySet()) {
                if (e.getKey() != null && e.getKey().equalsIgnoreCase(logicalAlias)) {
                    return e.getValue();
                }
            }
            return logicalAlias;
        }
    }

    public static CompiledSourceSql build(MappingJobDsl.SourceSpec source, String defaultSchema,
                                          Connection conn, MetadataInspector inspector, SqlQuoter quoter) throws SQLException {
        return buildInternal(source, null, defaultSchema, conn, inspector, quoter, null, false, false);
    }

    public static CompiledSourceSql build(MappingJobDsl dsl, String defaultSchema,
                                          Connection conn, MetadataInspector inspector, SqlQuoter quoter,
                                          TransformEngine transformEngine, boolean enableColumnPruning) throws SQLException {
        return build(dsl, defaultSchema, conn, inspector, quoter, transformEngine, enableColumnPruning, false);
    }

    public static CompiledSourceSql build(MappingJobDsl dsl, String defaultSchema,
                                          Connection conn, MetadataInspector inspector, SqlQuoter quoter,
                                          TransformEngine transformEngine, boolean enableColumnPruning,
                                          boolean enableSourceLookupJoinPushdown) throws SQLException {
        if (dsl == null || dsl.getSource() == null) {
            throw new BizException(ErrorCode.DSL_INVALID, "dsl.source is required");
        }
        return buildInternal(dsl.getSource(), dsl, defaultSchema, conn, inspector, quoter,
                transformEngine, enableColumnPruning, enableSourceLookupJoinPushdown);
    }

    private static CompiledSourceSql buildInternal(MappingJobDsl.SourceSpec source, MappingJobDsl dsl,
                                                   String defaultSchema, Connection conn,
                                                   MetadataInspector inspector, SqlQuoter quoter,
                                                   TransformEngine transformEngine, boolean enableColumnPruning,
                                                   boolean enableSourceLookupJoinPushdown) throws SQLException {
        String mode = source.getMode() != null ? source.getMode().toUpperCase() : "SINGLE";
        if ("CUSTOM_SQL".equals(mode)) {
            String custom = source.getCustomSql();
            if (custom == null || custom.trim().isEmpty()) {
                throw new BizException(ErrorCode.DSL_INVALID, "CUSTOM_SQL mode requires source.customSql");
            }
            validateReadOnlySql(custom, "CUSTOM_SQL", "CUSTOM_SQL must be a single read-only SELECT statement");
            applySessionSchema(conn, null, defaultSchema);
            return disambiguateCustomSql(custom.trim(), defaultSchema, conn, inspector, quoter);
        }

        if ("UNION".equals(mode)) {
            List<MappingJobDsl.UnionSourceSpec> unions = source.getUnionSources();
            if (unions == null || unions.isEmpty()) {
                throw new BizException(ErrorCode.DSL_INVALID, "UNION mode requires source.unionSources");
            }
            List<MappingJobDsl.UnionColumnSpec> unionCols = source.getUnionColumns();
            if (unionCols != null && !unionCols.isEmpty()) {
                return buildAlignedUnion(unions, unionCols, defaultSchema, conn, inspector, quoter);
            }
            StringBuilder sb = new StringBuilder();
            List<String> aliases = new ArrayList<String>();
            List<ColumnMeta> metas = new ArrayList<ColumnMeta>();
            for (int i = 0; i < unions.size(); i++) {
                MappingJobDsl.UnionSourceSpec u = unions.get(i);
                String sc = resolveSchema(u.getSchema(), defaultSchema);
                TableMeta tm = inspector.inspectTable(conn, sc, u.getTable());
                if (i > 0) sb.append(" UNION ALL ");
                sb.append("SELECT ");
                List<String> cols = u.getSelectColumns();
                if (cols == null || cols.isEmpty()) {
                    for (int c = 0; c < tm.getColumns().size(); c++) {
                        ColumnMeta cm = tm.getColumns().get(c);
                        if (c > 0) sb.append(", ");
                        sb.append(quoter.quoteIdentifier(cm.getName()));
                        if (i == 0) {
                            aliases.add(cm.getName());
                            metas.add(cm);
                        }
                    }
                } else {
                    for (int c = 0; c < cols.size(); c++) {
                        if (c > 0) sb.append(", ");
                        sb.append(quoter.quoteIdentifier(cols.get(c)));
                        if (i == 0) {
                            aliases.add(cols.get(c));
                            metas.add(findCol(tm, cols.get(c)));
                        }
                    }
                }
                sb.append(" FROM ").append(quoter.qualifyTable(sc, u.getTable()));
                String unionWhere = normalizeWhereFragment(u.getWhereClause());
                if (!unionWhere.isEmpty()) {
                    validateReadOnlyFragment(unionWhere, "unionSources[].whereClause");
                    sb.append(" WHERE ").append(unionWhere);
                }
            }
            return new CompiledSourceSql(sb.toString(), aliases, metas, new ArrayList<String>());
        }

        // SINGLE or JOIN
        MappingJobDsl.TableRef base = source.getBaseTable();
        if (base == null || base.getTable() == null || base.getTable().trim().isEmpty()) {
            throw new BizException(ErrorCode.DSL_INVALID, "source.baseTable.table is required");
        }
        String baseSchema = resolveSchema(base.getSchema(), defaultSchema);
        String baseAlias = validateSafeAlias(
                (base.getAlias() != null && !base.getAlias().trim().isEmpty()) ? base.getAlias().trim() : "t0",
                "source.baseTable.alias");
        TableMeta baseMeta = inspector.inspectTable(conn, baseSchema, base.getTable());
        boolean oracleSource = isOracleSource(conn, quoter);

        Set<String> knownAliases = new HashSet<String>();
        knownAliases.add(baseAlias.toLowerCase());
        List<String> validatedJoinAliases = new ArrayList<String>();
        if ("JOIN".equals(mode) && source.getJoins() != null) {
            int jIdx = 1;
            for (MappingJobDsl.JoinSpec j : source.getJoins()) {
                String jAlias = validateSafeAlias(
                        (j.getAlias() != null && !j.getAlias().trim().isEmpty()) ? j.getAlias().trim() : ("t" + jIdx++),
                        "source.joins[].alias");
                if (!knownAliases.add(jAlias.toLowerCase())) {
                    throw new BizException(ErrorCode.DSL_INVALID,
                            "关联表别名「" + jAlias + "」与主表或其他关联表重复，请修改为唯一别名");
                }
                validatedJoinAliases.add(jAlias);
            }
        }

        ColumnPruningPlan pruning = (enableColumnPruning && dsl != null && dsl.getTargets() != null && !dsl.getTargets().isEmpty())
                ? analyzeRequiredColumns(dsl, knownAliases, transformEngine) : null;
        List<LookupBatchPrefetcher.PushableSourceLookupCandidate> pushableCandidates =
                (enableSourceLookupJoinPushdown && dsl != null && inspector != null && conn != null)
                        ? LookupBatchPrefetcher.extractPushableSourceLookups(dsl)
                        : Collections.<LookupBatchPrefetcher.PushableSourceLookupCandidate>emptyList();
        if (pruning != null && !pushableCandidates.isEmpty()) {
            // Retain base/join key columns referenced by pushdown ON clauses and TransformEngine nil-guards
            for (LookupBatchPrefetcher.PushableSourceLookupCandidate cand : pushableCandidates) {
                if (cand != null && cand.getSourceColRefs() != null) {
                    for (String colRef : cand.getSourceColRefs()) {
                        pruning.addColRef(colRef, knownAliases);
                    }
                }
            }
        }
        Set<String> explicitBasePks = new HashSet<String>();
        if (base.getPkColumns() != null) {
            for (String pk : base.getPkColumns()) {
                if (pk != null && !pk.trim().isEmpty()) {
                    explicitBasePks.add(pk.trim().toLowerCase());
                }
            }
        }

        List<SourceTableBinding> sourceTableBindings = new ArrayList<SourceTableBinding>();
        Map<String, SourceTableBinding> sourceBindingsByAliasLower = new LinkedHashMap<String, SourceTableBinding>();
        SourceTableBinding baseBinding = new SourceTableBinding(baseAlias, baseMeta);
        sourceTableBindings.add(baseBinding);
        sourceBindingsByAliasLower.put(baseAlias.toLowerCase(Locale.ROOT), baseBinding);

        StringBuilder selectCols = new StringBuilder();
        List<String> aliases = new ArrayList<String>();
        List<ColumnMeta> metas = new ArrayList<ColumnMeta>();
        List<String> pkAliases = new ArrayList<String>();
        Map<String, String> physicalAliasMap = new LinkedHashMap<String, String>();
        Set<String> usedPhysicalAliasesLower = new HashSet<String>();
        List<String> joinOnFragments = new ArrayList<String>();
        int totalCandidateCols = baseMeta.getColumns().size();

        for (ColumnMeta cm : baseMeta.getColumns()) {
            boolean isPk = cm.isPrimaryKey() || explicitBasePks.contains(cm.getName().toLowerCase());
            if (pruning != null && !isPk && !pruning.isRequired(baseAlias, cm.getName())) {
                continue;
            }
            if (selectCols.length() > 0) selectCols.append(", ");
            String aliasCol = baseAlias + "." + cm.getName();
            String physicalAlias = resolveProjectionPhysicalAlias(aliasCol, aliases.size(), oracleSource, usedPhysicalAliasesLower);
            selectCols.append(baseAlias).append(".").append(quoter.quoteIdentifier(cm.getName()))
                    .append(" AS ").append(quoter.quoteIdentifier(physicalAlias));
            aliases.add(aliasCol);
            physicalAliasMap.put(aliasCol, physicalAlias);
            metas.add(cm);
            if (cm.isPrimaryKey()) {
                pkAliases.add(aliasCol);
            }
        }

        StringBuilder fromClause = new StringBuilder();
        fromClause.append(" FROM ").append(quoter.qualifyTable(baseSchema, base.getTable())).append(" ").append(baseAlias);

        if ("JOIN".equals(mode) && source.getJoins() != null) {
            for (int ji = 0; ji < source.getJoins().size(); ji++) {
                MappingJobDsl.JoinSpec j = source.getJoins().get(ji);
                String jSchema = resolveSchema(j.getSchema(), defaultSchema);
                String jAlias = validatedJoinAliases.get(ji);
                TableMeta jMeta = inspector.inspectTable(conn, jSchema, j.getTable());
                SourceTableBinding joinBinding = new SourceTableBinding(jAlias, jMeta);
                sourceTableBindings.add(joinBinding);
                sourceBindingsByAliasLower.put(jAlias.toLowerCase(Locale.ROOT), joinBinding);
                totalCandidateCols += jMeta.getColumns().size();
                for (ColumnMeta cm : jMeta.getColumns()) {
                    if (pruning != null && !pruning.isRequired(jAlias, cm.getName())) {
                        continue;
                    }
                    if (selectCols.length() > 0) selectCols.append(", ");
                    String aliasCol = jAlias + "." + cm.getName();
                    String physicalAlias = resolveProjectionPhysicalAlias(aliasCol, aliases.size(), oracleSource, usedPhysicalAliasesLower);
                    selectCols.append(jAlias).append(".").append(quoter.quoteIdentifier(cm.getName()))
                            .append(" AS ").append(quoter.quoteIdentifier(physicalAlias));
                    aliases.add(aliasCol);
                    physicalAliasMap.put(aliasCol, physicalAlias);
                    metas.add(cm);
                }
                String joinKw = "LEFT JOIN";
                if ("INNER_JOIN".equalsIgnoreCase(j.getType())) joinKw = "INNER JOIN";
                else if ("RIGHT_JOIN".equalsIgnoreCase(j.getType())) joinKw = "RIGHT JOIN";
                String normalizedOn = normalizeJoinOnFragment(j.getOn());
                if (normalizedOn.isEmpty()) {
                    throw new BizException(ErrorCode.DSL_INVALID,
                            "第 " + (ji + 1) + " 张关联表（" + j.getTable() + " / " + jAlias + "）缺少 ON 关联条件");
                }
                validateReadOnlyFragment(normalizedOn, "joins[].on");
                joinOnFragments.add(normalizedOn);
                fromClause.append(" ").append(joinKw).append(" ")
                        .append(quoter.qualifyTable(jSchema, j.getTable())).append(" ").append(jAlias)
                        .append(" ON ").append(normalizedOn);
            }
        }

        String normalizedWhere = normalizeWhereFragment(source.getWhereClause());
        if (!normalizedWhere.isEmpty()) {
            validateReadOnlyFragment(normalizedWhere, "source.whereClause");
        }

        // Guard: if all mappings are CONST and base table has no PK, keep 1 non-LOB column so SELECT is valid
        if (aliases.isEmpty() && !baseMeta.getColumns().isEmpty()) {
            ColumnMeta pick = baseMeta.getColumns().get(0);
            for (ColumnMeta cm : baseMeta.getColumns()) {
                if (cm.getCanonicalType() != CanonicalType.BLOB
                        && cm.getCanonicalType() != CanonicalType.TEXT
                        && cm.getCanonicalType() != CanonicalType.BYTES) {
                    pick = cm;
                    break;
                }
            }
            String aliasCol = baseAlias + "." + pick.getName();
            String physicalAlias = resolveProjectionPhysicalAlias(aliasCol, aliases.size(), oracleSource, usedPhysicalAliasesLower);
            selectCols.append(baseAlias).append(".").append(quoter.quoteIdentifier(pick.getName()))
                    .append(" AS ").append(quoter.quoteIdentifier(physicalAlias));
            aliases.add(aliasCol);
            physicalAliasMap.put(aliasCol, physicalAlias);
            metas.add(pick);
        }

        if (pruning != null && aliases.size() < totalCandidateCols) {
            log.info("Projection pushdown on {}.{}: pruned source columns {} -> {}",
                    baseSchema, base.getTable(), totalCandidateCols, aliases.size());
        }

        // Safe PK-verified, type-compatible Source-Lookup LEFT JOIN pushdown (batch execution path only)
        List<TransformEngine.PushedSourceLookupSpec> pushedSourceLookups = Collections.emptyList();
        Set<String> pushedSourceLookupKeys = Collections.emptySet();
        if (!pushableCandidates.isEmpty()) {
            PushdownAccum pushResult = applySourceLookupJoinPushdown(
                    pushableCandidates, defaultSchema, conn, inspector, quoter, oracleSource,
                    knownAliases, sourceTableBindings, sourceBindingsByAliasLower,
                    normalizedWhere, joinOnFragments,
                    selectCols, fromClause, aliases, metas, physicalAliasMap, usedPhysicalAliasesLower);
            pushedSourceLookups = pushResult.specs;
            pushedSourceLookupKeys = pushResult.keys;
            if (!pushedSourceLookups.isEmpty()) {
                log.info("Source-lookup LEFT JOIN pushdown on {}.{}: pushed {} lookup(s) into {} native LEFT JOIN(s)",
                        baseSchema, base.getTable(), pushedSourceLookups.size(), pushResult.joinCount);
            }
        }

        StringBuilder sql = new StringBuilder("SELECT ").append(selectCols).append(fromClause);
        if (!normalizedWhere.isEmpty()) {
            sql.append(" WHERE ").append(normalizedWhere);
        }
        return new CompiledSourceSql(sql.toString(), aliases, metas, pkAliases, physicalAliasMap,
                Collections.<String>emptyList(), pushedSourceLookups, pushedSourceLookupKeys);
    }

    private static final class SourceTableBinding {
        final String alias;
        final TableMeta meta;
        final Map<String, ColumnMeta> colsByLower;

        SourceTableBinding(String alias, TableMeta meta) {
            this.alias = alias;
            this.meta = meta;
            Map<String, ColumnMeta> map = new LinkedHashMap<String, ColumnMeta>();
            if (meta != null && meta.getColumns() != null) {
                for (ColumnMeta cm : meta.getColumns()) {
                    if (cm != null && cm.getName() != null) {
                        map.putIfAbsent(cm.getName().trim().toLowerCase(Locale.ROOT), cm);
                    }
                }
            }
            this.colsByLower = map;
        }
    }

    private static final class ResolvedSourceCol {
        final String tableAlias;
        final ColumnMeta colMeta;

        ResolvedSourceCol(String tableAlias, ColumnMeta colMeta) {
            this.tableAlias = tableAlias;
            this.colMeta = colMeta;
        }
    }

    private static final class SelectedLookupCol {
        final String outputLabel;
        final ColumnMeta colMeta;

        SelectedLookupCol(String outputLabel, ColumnMeta colMeta) {
            this.outputLabel = outputLabel;
            this.colMeta = colMeta;
        }
    }

    private static final class PushedJoinSlot {
        final String joinAlias;
        final Map<String, String> projectedAliasByColLower = new HashMap<String, String>();

        PushedJoinSlot(String joinAlias) {
            this.joinAlias = joinAlias;
        }
    }

    private static final class PushdownAccum {
        final List<TransformEngine.PushedSourceLookupSpec> specs = new ArrayList<TransformEngine.PushedSourceLookupSpec>();
        final Set<String> keys = new LinkedHashSet<String>();
        int joinCount = 0;
    }

    private static PushdownAccum applySourceLookupJoinPushdown(
            List<LookupBatchPrefetcher.PushableSourceLookupCandidate> candidates,
            String defaultSchema,
            Connection conn,
            MetadataInspector inspector,
            SqlQuoter quoter,
            boolean oracleSource,
            Set<String> knownAliases,
            List<SourceTableBinding> sourceTableBindings,
            Map<String, SourceTableBinding> sourceBindingsByAliasLower,
            String normalizedWhere,
            List<String> joinOnFragments,
            StringBuilder selectCols,
            StringBuilder fromClause,
            List<String> aliases,
            List<ColumnMeta> metas,
            Map<String, String> physicalAliasMap,
            Set<String> usedPhysicalAliasesLower) {
        PushdownAccum accum = new PushdownAccum();
        if (candidates == null || candidates.isEmpty()) {
            return accum;
        }
        Set<String> unqualifiedWhereAndOnCols = collectUnqualifiedSqlIdentifiers(normalizedWhere, joinOnFragments);
        Map<String, TableMeta> lkpMetaCache = new HashMap<String, TableMeta>();
        Map<String, PushedJoinSlot> joinsBySignature = new HashMap<String, PushedJoinSlot>();
        int nextAliasSeq = 0;

        for (LookupBatchPrefetcher.PushableSourceLookupCandidate cand : candidates) {
            if (cand == null || cand.getPushKey() == null || cand.getPushKey().trim().isEmpty()) {
                continue;
            }
            String rawTable = cand.getTable() != null ? cand.getTable().trim() : "";
            List<String> matchCols = cand.getMatchCols();
            List<String> sourceColRefs = cand.getSourceColRefs();
            List<String> reqSelectCols = cand.getSelectCols();

            // Invariant 1: 1..4 distinct equality matchCols, matching sourceColRefs, non-empty table & selectCols
            if (rawTable.isEmpty() || matchCols == null || sourceColRefs == null || reqSelectCols == null
                    || matchCols.isEmpty() || matchCols.size() > 4
                    || matchCols.size() != sourceColRefs.size() || reqSelectCols.isEmpty()) {
                continue;
            }
            Set<String> matchColsLower = new LinkedHashSet<String>();
            boolean validMatchNames = true;
            for (String mc : matchCols) {
                if (mc == null || mc.trim().isEmpty() || !matchColsLower.add(mc.trim().toLowerCase(Locale.ROOT))) {
                    validMatchNames = false;
                    break;
                }
            }
            if (!validMatchNames) {
                continue;
            }

            // Invariant 2: Every sourceColRef resolves unambiguously to baseTable or a declared joins[] table
            int keyCount = matchCols.size();
            ResolvedSourceCol[] resolvedSrcCols = new ResolvedSourceCol[keyCount];
            boolean allSrcResolved = true;
            for (int k = 0; k < keyCount; k++) {
                ResolvedSourceCol rsc = resolveSourceColRefUnambiguous(
                        sourceColRefs.get(k), sourceTableBindings, sourceBindingsByAliasLower);
                if (rsc == null) {
                    allSrcResolved = false;
                    break;
                }
                resolvedSrcCols[k] = rsc;
            }
            if (!allSrcResolved) {
                continue;
            }

            // Invariant 3: Inspect lookup table safely (any metadata error -> skip pushdown, fall back to L1/L2/Batch)
            String resolvedLkpSchema = resolveSchema(cand.getSchema(), defaultSchema);
            TableMeta lkpMeta = inspectLookupTableSafe(conn, inspector, resolvedLkpSchema, rawTable, lkpMetaCache);
            if (lkpMeta == null || lkpMeta.getColumns() == null || lkpMeta.getColumns().isEmpty()) {
                continue;
            }
            String actualLkpTable = (lkpMeta.getTableName() != null && !lkpMeta.getTableName().trim().isEmpty())
                    ? lkpMeta.getTableName().trim() : rawTable;
            Map<String, ColumnMeta> lkpColsByLower = new LinkedHashMap<String, ColumnMeta>(lkpMeta.getColumns().size() * 2);
            for (ColumnMeta cm : lkpMeta.getColumns()) {
                if (cm != null && cm.getName() != null && !cm.getName().trim().isEmpty()) {
                    lkpColsByLower.putIfAbsent(cm.getName().trim().toLowerCase(Locale.ROOT), cm);
                }
            }

            // Safety guard: never introduce ORA-00918 / ambiguous column errors for unqualified WHERE or joins[].on refs
            if (!unqualifiedWhereAndOnCols.isEmpty()) {
                boolean collides = false;
                for (String lkpColLow : lkpColsByLower.keySet()) {
                    if (unqualifiedWhereAndOnCols.contains(lkpColLow)) {
                        collides = true;
                        break;
                    }
                }
                if (collides) {
                    log.debug("Skipping source-lookup pushdown on {}.{}: column collides with unqualified WHERE/ON identifier",
                            resolvedLkpSchema, actualLkpTable);
                    continue;
                }
            }

            // Invariant 4: Mathematically duplicate-free — lkpMeta PK set is non-empty and EXACTLY equals matchCols set
            List<String> lkpPks = lkpMeta.getPrimaryKeys();
            if (lkpPks == null || lkpPks.isEmpty()) {
                continue;
            }
            Set<String> pkColsLower = new LinkedHashSet<String>();
            ColumnMeta firstPkColMeta = null;
            for (String pk : lkpPks) {
                if (pk != null && !pk.trim().isEmpty()) {
                    String pkLow = pk.trim().toLowerCase(Locale.ROOT);
                    pkColsLower.add(pkLow);
                    if (firstPkColMeta == null) {
                        firstPkColMeta = lkpColsByLower.get(pkLow);
                    }
                }
            }
            if (pkColsLower.isEmpty() || firstPkColMeta == null
                    || pkColsLower.size() != matchColsLower.size()
                    || !pkColsLower.equals(matchColsLower)) {
                continue;
            }

            // Invariant 5: Cross-dialect type safety on every join key pair AND safe literals on constConditions
            ColumnMeta[] lkpMatchColMetas = new ColumnMeta[keyCount];
            boolean allTypesCompatible = true;
            for (int k = 0; k < keyCount; k++) {
                ColumnMeta lkpColMeta = lkpColsByLower.get(matchCols.get(k).trim().toLowerCase(Locale.ROOT));
                if (lkpColMeta == null || !areJoinColumnTypesCompatible(resolvedSrcCols[k].colMeta, lkpColMeta)) {
                    allTypesCompatible = false;
                    break;
                }
                lkpMatchColMetas[k] = lkpColMeta;
            }
            if (!allTypesCompatible) {
                continue;
            }

            List<TargetLookupCache.ConstCondition> constConds = cand.getConstConditions();
            List<ColumnMeta> constColMetas = new ArrayList<ColumnMeta>();
            List<String> constLiterals = new ArrayList<String>();
            boolean allConstsSafe = true;
            if (constConds != null) {
                for (TargetLookupCache.ConstCondition cc : constConds) {
                    if (cc == null || cc.getColumn() == null || cc.getColumn().trim().isEmpty()) {
                        allConstsSafe = false;
                        break;
                    }
                    ColumnMeta ccMeta = lkpColsByLower.get(cc.getColumn().trim().toLowerCase(Locale.ROOT));
                    String safeLit = ccMeta != null ? formatSafePushdownConstLiteral(cc.getValue(), ccMeta) : null;
                    if (safeLit == null) {
                        allConstsSafe = false;
                        break;
                    }
                    constColMetas.add(ccMeta);
                    constLiterals.add(safeLit);
                }
            }
            if (!allConstsSafe) {
                continue;
            }

            // Invariant 6: All requested selectCols (or * expanded <= 64 cols) exist on lkpMeta
            List<SelectedLookupCol> selectedCols = new ArrayList<SelectedLookupCol>();
            if (reqSelectCols.size() == 1 && "*".equals(reqSelectCols.get(0))) {
                if (lkpMeta.getColumns().size() > MAX_PUSHED_SOURCE_LOOKUP_COLS) {
                    continue;
                }
                for (ColumnMeta cm : lkpMeta.getColumns()) {
                    if (cm != null && cm.getName() != null && !cm.getName().trim().isEmpty()) {
                        selectedCols.add(new SelectedLookupCol(cm.getName().trim(), cm));
                    }
                }
            } else {
                if (reqSelectCols.size() > MAX_PUSHED_SOURCE_LOOKUP_COLS) {
                    continue;
                }
                boolean allSelectExist = true;
                for (String selCol : reqSelectCols) {
                    if (selCol == null || selCol.trim().isEmpty()) {
                        allSelectExist = false;
                        break;
                    }
                    String trimmedSel = selCol.trim();
                    ColumnMeta cm = lkpColsByLower.get(trimmedSel.toLowerCase(Locale.ROOT));
                    if (cm == null) {
                        allSelectExist = false;
                        break;
                    }
                    selectedCols.add(new SelectedLookupCol(trimmedSel, cm));
                }
                if (!allSelectExist) {
                    continue;
                }
            }
            if (selectedCols.isEmpty()) {
                continue;
            }

            // Deduplicate identical LEFT JOINs across multiple lookups hitting the same table + ON predicate
            String joinSig = buildPushedJoinSignature(
                    resolvedLkpSchema, actualLkpTable, resolvedSrcCols, lkpMatchColMetas, constColMetas, constLiterals);
            PushedJoinSlot slot = joinsBySignature.get(joinSig);
            if (slot == null) {
                if (accum.joinCount >= MAX_PUSHED_SOURCE_JOINS) {
                    continue;
                }
                String lkpAlias;
                do {
                    lkpAlias = PUSHED_JOIN_ALIAS_PREFIX + (nextAliasSeq++);
                } while (!knownAliases.add(lkpAlias.toLowerCase(Locale.ROOT)));

                fromClause.append(" LEFT JOIN ")
                        .append(quoter.qualifyTable(resolvedLkpSchema, actualLkpTable))
                        .append(" ").append(lkpAlias).append(" ON ");
                for (int k = 0; k < keyCount; k++) {
                    if (k > 0) {
                        fromClause.append(" AND ");
                    }
                    fromClause.append(resolvedSrcCols[k].tableAlias).append(".")
                            .append(quoter.quoteIdentifier(resolvedSrcCols[k].colMeta.getName()))
                            .append(" = ")
                            .append(lkpAlias).append(".")
                            .append(quoter.quoteIdentifier(lkpMatchColMetas[k].getName()));
                }
                for (int ci = 0; ci < constColMetas.size(); ci++) {
                    fromClause.append(" AND ")
                            .append(lkpAlias).append(".")
                            .append(quoter.quoteIdentifier(constColMetas.get(ci).getName()))
                            .append(" = ").append(constLiterals.get(ci));
                }

                slot = new PushedJoinSlot(lkpAlias);
                joinsBySignature.put(joinSig, slot);
                accum.joinCount++;
            }

            // Project ONLY needed columns + first PK column as presenceCheckAlias (Oracle 30-byte safe physical alias)
            LinkedHashMap<String, String> outputColToSourceAlias = new LinkedHashMap<String, String>(selectedCols.size() * 2);
            for (SelectedLookupCol sc : selectedCols) {
                String logicalAlias = ensurePushedColumnProjected(
                        slot, sc.colMeta, quoter, oracleSource,
                        selectCols, aliases, metas, physicalAliasMap, usedPhysicalAliasesLower);
                if (!outputColToSourceAlias.containsKey(sc.outputLabel)) {
                    outputColToSourceAlias.put(sc.outputLabel, logicalAlias);
                }
            }
            String presenceCheckAlias = ensurePushedColumnProjected(
                    slot, firstPkColMeta, quoter, oracleSource,
                    selectCols, aliases, metas, physicalAliasMap, usedPhysicalAliasesLower);

            accum.specs.add(new TransformEngine.PushedSourceLookupSpec(
                    cand.isRowMode(),
                    cand.getOriginalSql(),
                    cand.getRawArgExprs(),
                    outputColToSourceAlias,
                    presenceCheckAlias));
            accum.keys.add(cand.getPushKey());
        }
        return accum;
    }

    private static String ensurePushedColumnProjected(
            PushedJoinSlot slot,
            ColumnMeta colMeta,
            SqlQuoter quoter,
            boolean oracleSource,
            StringBuilder selectCols,
            List<String> aliases,
            List<ColumnMeta> metas,
            Map<String, String> physicalAliasMap,
            Set<String> usedPhysicalAliasesLower) {
        String colLow = colMeta.getName().trim().toLowerCase(Locale.ROOT);
        String existing = slot.projectedAliasByColLower.get(colLow);
        if (existing != null) {
            return existing;
        }
        String logicalAlias = slot.joinAlias + "." + colMeta.getName();
        String physicalAlias = resolveProjectionPhysicalAlias(
                logicalAlias, aliases.size(), oracleSource, usedPhysicalAliasesLower);
        if (selectCols.length() > 0) {
            selectCols.append(", ");
        }
        selectCols.append(slot.joinAlias).append(".").append(quoter.quoteIdentifier(colMeta.getName()))
                .append(" AS ").append(quoter.quoteIdentifier(physicalAlias));
        aliases.add(logicalAlias);
        physicalAliasMap.put(logicalAlias, physicalAlias);
        metas.add(colMeta);
        slot.projectedAliasByColLower.put(colLow, logicalAlias);
        return logicalAlias;
    }

    private static ResolvedSourceCol resolveSourceColRefUnambiguous(
            String rawRef,
            List<SourceTableBinding> bindings,
            Map<String, SourceTableBinding> bindingsByAliasLower) {
        if (rawRef == null) {
            return null;
        }
        String ref = rawRef.trim();
        if (ref.isEmpty()) {
            return null;
        }
        int dot = ref.indexOf('.');
        if (dot > 0 && dot < ref.length() - 1) {
            String aliasLow = ref.substring(0, dot).trim().toLowerCase(Locale.ROOT);
            String colLow = ref.substring(dot + 1).trim().toLowerCase(Locale.ROOT);
            SourceTableBinding binding = bindingsByAliasLower.get(aliasLow);
            if (binding == null) {
                return null;
            }
            ColumnMeta cm = binding.colsByLower.get(colLow);
            return cm != null ? new ResolvedSourceCol(binding.alias, cm) : null;
        }
        String colLow = ref.toLowerCase(Locale.ROOT);
        ResolvedSourceCol found = null;
        for (SourceTableBinding b : bindings) {
            ColumnMeta cm = b.colsByLower.get(colLow);
            if (cm != null) {
                if (found != null) {
                    // Ambiguous unqualified column across multiple tables -> skip pushdown
                    return null;
                }
                found = new ResolvedSourceCol(b.alias, cm);
            }
        }
        return found;
    }

    private static TableMeta inspectLookupTableSafe(
            Connection conn,
            MetadataInspector inspector,
            String resolvedSchema,
            String rawTable,
            Map<String, TableMeta> cache) {
        String cacheKey = (resolvedSchema != null ? resolvedSchema.trim().toLowerCase(Locale.ROOT) : "")
                + "|" + rawTable.toLowerCase(Locale.ROOT);
        if (cache.containsKey(cacheKey)) {
            return cache.get(cacheKey);
        }
        TableMeta result = null;
        try {
            TableMeta tm = inspector.inspectTable(conn, resolvedSchema, rawTable);
            if (tm != null && tm.getColumns() != null && !tm.getColumns().isEmpty()) {
                result = tm;
            } else {
                String upper = rawTable.toUpperCase(Locale.ROOT);
                if (!upper.equals(rawTable)) {
                    TableMeta upMeta = inspector.inspectTable(conn, resolvedSchema, upper);
                    if (upMeta != null && upMeta.getColumns() != null && !upMeta.getColumns().isEmpty()) {
                        result = upMeta;
                    }
                }
                if (result == null) {
                    String lower = rawTable.toLowerCase(Locale.ROOT);
                    if (!lower.equals(rawTable) && !lower.equals(upper)) {
                        TableMeta lowMeta = inspector.inspectTable(conn, resolvedSchema, lower);
                        if (lowMeta != null && lowMeta.getColumns() != null && !lowMeta.getColumns().isEmpty()) {
                            result = lowMeta;
                        }
                    }
                }
            }
        } catch (Throwable ex) {
            log.debug("Source-lookup pushdown metadata inspection skipped for {}.{}: {}",
                    resolvedSchema, rawTable, ex.getMessage());
            result = null;
        }
        cache.put(cacheKey, result);
        return result;
    }

    private static boolean areJoinColumnTypesCompatible(ColumnMeta srcCol, ColumnMeta lkpCol) {
        if (srcCol == null || lkpCol == null) {
            return false;
        }
        CanonicalType srcType = srcCol.getCanonicalType();
        CanonicalType lkpType = lkpCol.getCanonicalType();
        if (srcType == null || lkpType == null) {
            return false;
        }
        if (isExactNumericJoinType(srcType) && isExactNumericJoinType(lkpType)) {
            return true;
        }
        if (isSafeStringJoinColumn(srcCol) && isSafeStringJoinColumn(lkpCol)) {
            return isUuidNativeType(srcCol.getNativeType()) == isUuidNativeType(lkpCol.getNativeType());
        }
        return false;
    }

    private static boolean isExactNumericJoinType(CanonicalType ct) {
        return ct == CanonicalType.TINYINT
                || ct == CanonicalType.SMALLINT
                || ct == CanonicalType.INT
                || ct == CanonicalType.BIGINT
                || ct == CanonicalType.DECIMAL;
    }

    private static boolean isNumericConstTargetType(CanonicalType ct) {
        return isExactNumericJoinType(ct) || ct == CanonicalType.FLOAT || ct == CanonicalType.DOUBLE;
    }

    private static boolean isSafeStringJoinColumn(ColumnMeta col) {
        if (col == null || col.getCanonicalType() != CanonicalType.STRING) {
            return false;
        }
        String nt = col.getNativeType() != null ? col.getNativeType().trim().toUpperCase(Locale.ROOT) : "";
        if (nt.contains("CLOB") || nt.contains("LONG") || nt.contains("XML")
                || nt.contains("JSON") || nt.contains("INET") || nt.contains("CIDR")
                || nt.contains("MACADDR") || nt.contains("BLOB") || nt.contains("BINARY")
                || nt.contains("RAW") || nt.contains("BYTEA")) {
            return false;
        }
        return true;
    }

    private static boolean isUuidNativeType(String nativeType) {
        if (nativeType == null) {
            return false;
        }
        String up = nativeType.trim().toUpperCase(Locale.ROOT);
        return up.contains("UUID") || up.contains("UNIQUEIDENTIFIER");
    }

    private static String formatSafePushdownConstLiteral(Object val, ColumnMeta lkpColMeta) {
        if (val == null || lkpColMeta == null || lkpColMeta.getCanonicalType() == null) {
            return null;
        }
        if (val instanceof String) {
            if (!isSafeStringJoinColumn(lkpColMeta) || isUuidNativeType(lkpColMeta.getNativeType())) {
                return null;
            }
            String s = (String) val;
            if (s.indexOf('\0') >= 0 || s.indexOf('\\') >= 0 || s.indexOf('\r') >= 0 || s.indexOf('\n') >= 0) {
                return null;
            }
            return "'" + s.replace("'", "''") + "'";
        }
        if (val instanceof Number) {
            if (!isNumericConstTargetType(lkpColMeta.getCanonicalType())) {
                return null;
            }
            String numStr;
            if (val instanceof java.math.BigDecimal) {
                numStr = ((java.math.BigDecimal) val).toPlainString();
            } else if (val instanceof Byte || val instanceof Short || val instanceof Integer
                    || val instanceof Long || val instanceof java.math.BigInteger) {
                numStr = val.toString();
            } else if (val instanceof Double || val instanceof Float) {
                double d = ((Number) val).doubleValue();
                if (Double.isNaN(d) || Double.isInfinite(d)) {
                    return null;
                }
                numStr = java.math.BigDecimal.valueOf(d).stripTrailingZeros().toPlainString();
            } else {
                return null;
            }
            return SAFE_PLAIN_NUMERIC_LITERAL.matcher(numStr).matches() ? numStr : null;
        }
        return null;
    }

    private static String buildPushedJoinSignature(
            String resolvedLkpSchema,
            String actualLkpTable,
            ResolvedSourceCol[] srcCols,
            ColumnMeta[] lkpMatchCols,
            List<ColumnMeta> constColMetas,
            List<String> constLiterals) {
        List<String> onParts = new ArrayList<String>(srcCols.length);
        for (int k = 0; k < srcCols.length; k++) {
            onParts.add(srcCols[k].tableAlias.toLowerCase(Locale.ROOT) + "."
                    + srcCols[k].colMeta.getName().toLowerCase(Locale.ROOT) + "="
                    + lkpMatchCols[k].getName().toLowerCase(Locale.ROOT));
        }
        Collections.sort(onParts);
        List<String> constParts = new ArrayList<String>(constColMetas.size());
        for (int i = 0; i < constColMetas.size(); i++) {
            constParts.add(constColMetas.get(i).getName().toLowerCase(Locale.ROOT) + "=" + constLiterals.get(i));
        }
        Collections.sort(constParts);
        StringBuilder sb = new StringBuilder(128);
        sb.append(resolvedLkpSchema != null ? resolvedLkpSchema.trim().toLowerCase(Locale.ROOT) : "")
                .append('|').append(actualLkpTable.toLowerCase(Locale.ROOT))
                .append('|').append(onParts)
                .append('|').append(constParts);
        return sb.toString();
    }

    private static Set<String> collectUnqualifiedSqlIdentifiers(String normalizedWhere, List<String> joinOnFragments) {
        Set<String> out = new HashSet<String>();
        collectUnqualifiedSqlIdentifiersInto(normalizedWhere, out);
        if (joinOnFragments != null) {
            for (String on : joinOnFragments) {
                collectUnqualifiedSqlIdentifiersInto(on, out);
            }
        }
        return out;
    }

    private static void collectUnqualifiedSqlIdentifiersInto(String fragment, Set<String> out) {
        if (fragment == null || fragment.trim().isEmpty()) {
            return;
        }
        List<SqlToken> tokens = tokenizeSql(fragment);
        int n = tokens.size();
        for (int i = 0; i < n; i++) {
            SqlToken tk = tokens.get(i);
            if (tk.symbol) {
                continue;
            }
            if (tk.quoted && tk.text.startsWith("'")) {
                continue;
            }
            if (!tk.quoted && !tk.text.isEmpty() && Character.isDigit(tk.text.charAt(0))) {
                continue;
            }
            if (i > 0 && tokens.get(i - 1).symbol && ".".equals(tokens.get(i - 1).text)) {
                continue;
            }
            if (i + 1 < n && tokens.get(i + 1).symbol
                    && (".".equals(tokens.get(i + 1).text) || "(".equals(tokens.get(i + 1).text))) {
                continue;
            }
            if (!tk.quoted && (SQL_EXPR_KEYWORDS.contains(tk.upper) || SQL_CLAUSE_STOP_KEYWORDS.contains(tk.upper))) {
                continue;
            }
            String unq = unquoteIdent(tk.text).trim();
            if (!unq.isEmpty()) {
                out.add(unq.toLowerCase(Locale.ROOT));
            }
        }
    }

    private static final class ColumnPruningPlan {
        boolean fallbackAll = false;
        final Set<String> keepAllForAliases = new HashSet<String>();
        final Set<String> qualifiedRequired = new HashSet<String>();
        final Set<String> unqualifiedRequired = new HashSet<String>();

        boolean isRequired(String alias, String colName) {
            if (fallbackAll) {
                return true;
            }
            String a = alias != null ? alias.toLowerCase() : "";
            String c = colName != null ? colName.toLowerCase() : "";
            if (keepAllForAliases.contains(a)) {
                return true;
            }
            return qualifiedRequired.contains(a + "." + c) || unqualifiedRequired.contains(c);
        }

        void addColRef(String ref, Set<String> knownAliases) {
            if (ref == null) {
                return;
            }
            String r = ref.trim();
            if (r.isEmpty()) {
                return;
            }
            int dot = r.indexOf('.');
            if (dot > 0 && dot < r.length() - 1) {
                String prefix = r.substring(0, dot).trim().toLowerCase();
                String col = r.substring(dot + 1).trim().toLowerCase();
                if (!prefix.startsWith("$")) {
                    qualifiedRequired.add(prefix + "." + col);
                }
            } else {
                String lower = r.toLowerCase();
                if (knownAliases.contains(lower)) {
                    keepAllForAliases.add(lower);
                } else if (!lower.startsWith("$")) {
                    unqualifiedRequired.add(lower);
                }
            }
        }
    }

    private static ColumnPruningPlan analyzeRequiredColumns(MappingJobDsl dsl,
                                                            Set<String> knownAliases,
                                                            TransformEngine transformEngine) {
        ColumnPruningPlan plan = new ColumnPruningPlan();
        Set<String> ignoredVars = new HashSet<String>();
        ignoredVars.add("nil");
        ignoredVars.add("true");
        ignoredVars.add("false");
        ignoredVars.add("$ctx");
        ignoredVars.add("$explodeidx");
        ignoredVars.add("$explodecol");

        for (MappingJobDsl.TargetTableSpec ts : dsl.getTargets()) {
            if (ts.getRowExplode() != null && ts.getRowExplode().isEnabled()) {
                String itemAlias = ts.getRowExplode().getItemAlias();
                ignoredVars.add(itemAlias != null && !itemAlias.trim().isEmpty() ? itemAlias.trim().toLowerCase() : "item");
                if (ts.getRowExplode().getSourceCols() != null) {
                    for (String col : ts.getRowExplode().getSourceCols()) {
                        plan.addColRef(col, knownAliases);
                    }
                }
            }
        }

        if (dsl.getContextVars() != null) {
            for (MappingJobDsl.ContextVarSpec cv : dsl.getContextVars()) {
                if (cv != null && !collectExprVars(cv.getExpr(), transformEngine, knownAliases, ignoredVars, plan)) {
                    plan.fallbackAll = true;
                    return plan;
                }
            }
        }
        if (dsl.getIdMappingOutput() != null && dsl.getIdMappingOutput().isEnabled()) {
            if (!collectExprVars(dsl.getIdMappingOutput().getOldKeyExpr(), transformEngine, knownAliases, ignoredVars, plan)
                    || !collectExprVars(dsl.getIdMappingOutput().getNewKeyExpr(), transformEngine, knownAliases, ignoredVars, plan)) {
                plan.fallbackAll = true;
                return plan;
            }
        }
        for (MappingJobDsl.TargetTableSpec ts : dsl.getTargets()) {
            String rc = ts.getRouteCondition();
            if (rc != null && !rc.trim().isEmpty() && !"true".equalsIgnoreCase(rc.trim())) {
                if (!collectExprVars(rc, transformEngine, knownAliases, ignoredVars, plan)) {
                    plan.fallbackAll = true;
                    return plan;
                }
            }
            for (MappingJobDsl.FieldMappingSpec fm : MappingJobDsl.effectiveFieldMappings(ts)) {
                String m = fm.getMode() != null ? fm.getMode().trim().toUpperCase() : "DIRECT";
                if ("EXPR".equals(m)) {
                    if (!collectExprVars(fm.getExpr(), transformEngine, knownAliases, ignoredVars, plan)) {
                        plan.fallbackAll = true;
                        return plan;
                    }
                } else if (!"CONST".equals(m) && fm.getSourceCol() != null && !fm.getSourceCol().trim().isEmpty()) {
                    plan.addColRef(fm.getSourceCol(), knownAliases);
                }
            }
        }
        return plan;
    }

    private static boolean collectExprVars(String expr, TransformEngine transformEngine,
                                           Set<String> knownAliases, Set<String> ignoredVars,
                                           ColumnPruningPlan plan) {
        if (expr == null || expr.trim().isEmpty()) {
            return true;
        }
        if (transformEngine == null) {
            return false;
        }
        List<String> vars = transformEngine.extractExpressionVariables(expr);
        if (vars == null) {
            return false;
        }
        for (String v : vars) {
            if (v == null || v.trim().isEmpty()) {
                continue;
            }
            String trimmed = v.trim();
            String lower = trimmed.toLowerCase();
            if (ignoredVars.contains(lower) || lower.startsWith("$ctx.") || lower.startsWith("__")) {
                continue;
            }
            int dot = trimmed.indexOf('.');
            if (dot > 0) {
                String root = trimmed.substring(0, dot).toLowerCase();
                if (ignoredVars.contains(root)) {
                    continue;
                }
                // Handle nested property access like t0.COL.length -> keep t0.COL
                int secondDot = trimmed.indexOf('.', dot + 1);
                String normalized = secondDot > 0 ? trimmed.substring(0, secondDot) : trimmed;
                plan.addColRef(normalized, knownAliases);
            } else {
                plan.addColRef(trimmed, knownAliases);
            }
        }
        return true;
    }

    private static CompiledSourceSql buildAlignedUnion(
            List<MappingJobDsl.UnionSourceSpec> unions,
            List<MappingJobDsl.UnionColumnSpec> unionCols,
            String defaultSchema,
            Connection conn,
            MetadataInspector inspector,
            SqlQuoter quoter) throws SQLException {
        // Validate output aliases first
        Set<String> seenAliases = new HashSet<String>();
        for (int c = 0; c < unionCols.size(); c++) {
            MappingJobDsl.UnionColumnSpec uc = unionCols.get(c);
            String alias = uc.getOutputAlias() != null ? uc.getOutputAlias().trim() : "";
            if (alias.isEmpty()) {
                throw new BizException(ErrorCode.DSL_INVALID, "纵向合并第 " + (c + 1) + " 个对齐字段的输出列名不能为空");
            }
            if (!seenAliases.add(alias.toLowerCase())) {
                throw new BizException(ErrorCode.DSL_INVALID, "纵向合并输出列名「" + alias + "」重复，请修改为唯一名称");
            }
        }

        // Inspect all union source tables once
        List<TableMeta> tableMetas = new ArrayList<TableMeta>(unions.size());
        List<String> resolvedSchemas = new ArrayList<String>(unions.size());
        for (MappingJobDsl.UnionSourceSpec u : unions) {
            if (u.getTable() == null || u.getTable().trim().isEmpty()) {
                throw new BizException(ErrorCode.DSL_INVALID, "纵向合并源表名不能为空");
            }
            String sc = resolveSchema(u.getSchema(), defaultSchema);
            resolvedSchemas.add(sc);
            tableMetas.add(inspector.inspectTable(conn, sc, u.getTable()));
        }

        String dbProduct = detectDbProduct(conn);
        boolean oracleSource = isOracleSource(conn, quoter);

        // Pre-compute unified type group and output ColumnMeta for each aligned column
        List<String> aliases = new ArrayList<String>(unionCols.size());
        List<ColumnMeta> metas = new ArrayList<ColumnMeta>(unionCols.size());
        Map<String, String> physicalAliasMap = new LinkedHashMap<String, String>(unionCols.size());
        List<String> unifiedTypeGroups = new ArrayList<String>(unionCols.size());
        List<ColumnMeta> representativeMetas = new ArrayList<ColumnMeta>(unionCols.size());

        for (int c = 0; c < unionCols.size(); c++) {
            MappingJobDsl.UnionColumnSpec uc = unionCols.get(c);
            String alias = uc.getOutputAlias().trim();
            aliases.add(alias);
            physicalAliasMap.put(alias, resolveProjectionPhysicalAlias(alias, c, oracleSource));

            ColumnMeta firstPhysicalMeta = null;
            Set<String> observedGroups = new HashSet<String>();
            boolean hasConstCell = false;

            List<MappingJobDsl.UnionCellSpec> cells = uc.getCells();
            for (int i = 0; i < unions.size(); i++) {
                MappingJobDsl.UnionCellSpec cell = (cells != null && i < cells.size()) ? cells.get(i) : null;
                String kind = resolveCellKind(cell);
                if ("COLUMN".equals(kind) && cell != null && cell.getValue() != null && !cell.getValue().trim().isEmpty()) {
                    ColumnMeta cm = findColOrNull(tableMetas.get(i), cell.getValue().trim());
                    if (cm != null) {
                        if (firstPhysicalMeta == null) {
                            firstPhysicalMeta = cm;
                        }
                        observedGroups.add(normalizeTypeGroup(cm));
                    }
                } else if ("CONST".equals(kind)) {
                    hasConstCell = true;
                }
            }

            String unifiedGroup;
            if (uc.isAutoCast() && observedGroups.size() > 1) {
                unifiedGroup = "STRING";
            } else if (hasConstCell && observedGroups.isEmpty()) {
                unifiedGroup = "STRING";
            } else if (uc.getCanonicalType() != null && !uc.getCanonicalType().trim().isEmpty()) {
                unifiedGroup = normalizeGroupName(uc.getCanonicalType());
            } else if (observedGroups.size() == 1) {
                unifiedGroup = observedGroups.iterator().next();
            } else {
                unifiedGroup = "STRING";
            }
            unifiedTypeGroups.add(unifiedGroup);
            representativeMetas.add(firstPhysicalMeta);

            ColumnMeta outMeta = new ColumnMeta();
            outMeta.setName(alias);
            if (firstPhysicalMeta != null && !uc.isAutoCast()) {
                outMeta.setNativeType(firstPhysicalMeta.getNativeType());
                outMeta.setCanonicalType(firstPhysicalMeta.getCanonicalType() != null
                        ? firstPhysicalMeta.getCanonicalType() : groupToCanonicalType(unifiedGroup));
                outMeta.setLength(firstPhysicalMeta.getLength());
                outMeta.setPrecision(firstPhysicalMeta.getPrecision());
                outMeta.setScale(firstPhysicalMeta.getScale());
                outMeta.setNullable(true);
                outMeta.setComment(firstPhysicalMeta.getComment());
            } else {
                outMeta.setCanonicalType(groupToCanonicalType(unifiedGroup));
                outMeta.setNativeType(sqlCastType(unifiedGroup, dbProduct));
                outMeta.setLength("STRING".equals(unifiedGroup) ? 4000 : 0);
                outMeta.setNullable(true);
                if (firstPhysicalMeta != null) {
                    outMeta.setComment(firstPhysicalMeta.getComment());
                }
            }
            metas.add(outMeta);
        }

        // Compile each UNION ALL branch
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < unions.size(); i++) {
            MappingJobDsl.UnionSourceSpec u = unions.get(i);
            TableMeta tm = tableMetas.get(i);
            if (i > 0) {
                sb.append(" UNION ALL ");
            }
            sb.append("SELECT ");
            for (int c = 0; c < unionCols.size(); c++) {
                if (c > 0) {
                    sb.append(", ");
                }
                MappingJobDsl.UnionColumnSpec uc = unionCols.get(c);
                String alias = uc.getOutputAlias().trim();
                String physicalAlias = physicalAliasMap.get(alias);
                String quotedAlias = quoter.quoteIdentifier(physicalAlias != null ? physicalAlias : alias);
                String unifiedGroup = unifiedTypeGroups.get(c);
                ColumnMeta repMeta = representativeMetas.get(c);
                List<MappingJobDsl.UnionCellSpec> cells = uc.getCells();
                MappingJobDsl.UnionCellSpec cell = (cells != null && i < cells.size()) ? cells.get(i) : null;
                String kind = resolveCellKind(cell);

                if ("COLUMN".equals(kind)) {
                    String colName = cell != null && cell.getValue() != null ? cell.getValue().trim() : "";
                    if (colName.isEmpty()) {
                        sb.append(buildNullExpr(unifiedGroup, repMeta, uc.isAutoCast(), dbProduct)).append(" AS ").append(quotedAlias);
                    } else {
                        ColumnMeta cm = findColOrNull(tm, colName);
                        String quotedCol = quoter.quoteIdentifier(colName);
                        boolean needCast = uc.isAutoCast()
                                && cm != null
                                && !unifiedGroup.equals(normalizeTypeGroup(cm));
                        if (needCast) {
                            sb.append("CAST(").append(quotedCol).append(" AS ")
                                    .append(sqlCastType(unifiedGroup, dbProduct)).append(") AS ").append(quotedAlias);
                        } else {
                            sb.append(quotedCol).append(" AS ").append(quotedAlias);
                        }
                    }
                } else if ("CONST".equals(kind)) {
                    String val = cell != null && cell.getValue() != null ? cell.getValue() : "";
                    if ("NUMBER".equals(unifiedGroup) && !uc.isAutoCast() && isNumericLiteral(val)) {
                        sb.append(val.trim()).append(" AS ").append(quotedAlias);
                    } else {
                        String escaped = val.replace("'", "''");
                        if (isPostgresLike(dbProduct)) {
                            sb.append("CAST('").append(escaped).append("' AS VARCHAR) AS ").append(quotedAlias);
                        } else {
                            sb.append("'").append(escaped).append("' AS ").append(quotedAlias);
                        }
                    }
                } else {
                    sb.append(buildNullExpr(unifiedGroup, repMeta, uc.isAutoCast(), dbProduct)).append(" AS ").append(quotedAlias);
                }
            }
            sb.append(" FROM ").append(quoter.qualifyTable(resolvedSchemas.get(i), u.getTable()));
            String alignedUnionWhere = normalizeWhereFragment(u.getWhereClause());
            if (!alignedUnionWhere.isEmpty()) {
                validateReadOnlyFragment(alignedUnionWhere, "unionSources[].whereClause");
                sb.append(" WHERE ").append(alignedUnionWhere);
            }
        }
        return new CompiledSourceSql(sb.toString(), aliases, metas, new ArrayList<String>(), physicalAliasMap);
    }

    public static String validateSafeAlias(String alias, String fieldName) {
        if (alias == null || !SAFE_ALIAS_PATTERN.matcher(alias).matches()) {
            throw new BizException(ErrorCode.INVALID_PARAM,
                    fieldName + " contains illegal table alias (only [A-Za-z_][A-Za-z0-9_]{0,30} allowed): " + alias);
        }
        return alias;
    }

    private static String resolveProjectionPhysicalAlias(String logicalAlias, int colIndex, boolean isOracle) {
        return resolveProjectionPhysicalAlias(logicalAlias, colIndex, isOracle, null);
    }

    private static String resolveProjectionPhysicalAlias(String logicalAlias, int colIndex, boolean isOracle, Set<String> usedLower) {
        String candidate;
        if (logicalAlias == null || logicalAlias.getBytes(StandardCharsets.UTF_8).length > MAX_SAFE_ALIAS_BYTES) {
            candidate = "c_" + colIndex;
        } else {
            candidate = logicalAlias;
        }
        if (usedLower != null) {
            String key = candidate.toLowerCase(Locale.ROOT);
            if (!usedLower.add(key)) {
                int seq = colIndex;
                do {
                    candidate = "c_" + (seq++);
                } while (!usedLower.add(candidate.toLowerCase(Locale.ROOT)));
            }
        }
        return candidate;
    }

    public static String normalizeJoinOnFragment(String rawOn) {
        if (rawOn == null) {
            return "";
        }
        String s = rawOn.trim();
        Matcher m = LEADING_ON_PATTERN.matcher(s);
        if (m.find()) {
            s = s.substring(m.end()).trim();
        }
        return s;
    }

    public static String normalizeWhereFragment(String rawWhere) {
        if (rawWhere == null) {
            return "";
        }
        String s = rawWhere.trim();
        Matcher m = LEADING_WHERE_PATTERN.matcher(s);
        if (m.find()) {
            s = s.substring(m.end()).trim();
        }
        return s;
    }

    public static boolean isDuplicateColumnError(Throwable ex) {
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<Throwable, Boolean>());
        Throwable cur = ex;
        int depth = 0;
        while (cur != null && depth < 6 && visited.add(cur)) {
            String msg = cur.getMessage();
            if (msg != null) {
                String lower = msg.toLowerCase(Locale.ROOT);
                if (lower.contains("ora-00918")
                        || lower.contains("column ambiguously defined")
                        || lower.contains("ambiguous column")
                        || lower.contains("未明确定义列")
                        || lower.contains("列定义不明确")
                        || lower.contains("不明确的列")
                        || lower.contains("有歧义")
                        || lower.contains("specified more than once")
                        || lower.contains("duplicate column")
                        || lower.contains("is ambiguous")) {
                    return true;
                }
            }
            cur = cur.getCause();
            depth++;
        }
        return false;
    }

    /**
     * Returns true when a {@code wrapLimit}-wrapped CUSTOM_SQL preview/probe/dry-run query failed
     * with a wrapper-sensitive error (duplicate column ORA-00918, or Oracle/DM8/dialect CTE/UNION
     * subquery-wrapping issues such as ORA-01789 / ORA-32034 / ORA-32033 / ORA-00907 / DM8 -2007),
     * so the caller can safely retry the un-wrapped read-only SQL bounded by JDBC {@code setMaxRows(limit)} and timeout.
     */
    public static boolean shouldFallbackUnwrappedCustomSql(Throwable ex, String rawSql) {
        if (isDuplicateColumnError(ex)) {
            return true;
        }
        if (rawSql == null || rawSql.trim().isEmpty()) {
            return false;
        }
        if (!startsWithWithClause(rawSql) && !containsTopLevelSetOp(rawSql)) {
            return false;
        }
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<Throwable, Boolean>());
        Throwable cur = ex;
        int depth = 0;
        while (cur != null && depth < 6 && visited.add(cur)) {
            String msg = cur.getMessage();
            if (msg != null) {
                String lower = msg.toLowerCase(Locale.ROOT);
                if (lower.contains("ora-01789")
                        || lower.contains("query block has incorrect number of result columns")
                        || lower.contains("查询块具有不正确的结果列数")
                        || lower.contains("ora-32033")
                        || lower.contains("ora-32034")
                        || lower.contains("ora-32035")
                        || lower.contains("ora-32039")
                        || lower.contains("unsupported use of with clause")
                        || lower.contains("ora-00907")
                        || lower.contains("ora-00933")
                        || lower.contains("ora-01790")
                        || lower.contains("[-2007]")
                        || lower.contains("[-2207]")
                        || lower.contains("[-2106]")
                        || lower.contains("语法分析出错")
                        || lower.contains("列数不匹配")
                        || lower.contains("column count does not match")
                        || lower.contains("with子句")
                        || lower.contains("with 子句")) {
                    return true;
                }
            }
            cur = cur.getCause();
            depth++;
        }
        return false;
    }

    /**
     * Strips matched outermost wrapping parentheses around the entire token stream
     * (e.g., {@code ((WITH cte AS (...) SELECT * FROM cte))} or {@code ((SELECT 1 UNION ALL SELECT 2))}),
     * without stripping separate parenthesized branches like {@code (SELECT 1) UNION ALL (SELECT 2)}.
     * Returns {@code int[]{lo, hi, topDepth}} (inclusive indices) or null when empty.
     */
    private static int[] unwrapOuterParenRange(List<SqlToken> tokens) {
        if (tokens == null || tokens.isEmpty()) {
            return null;
        }
        int lo = 0;
        int hi = tokens.size() - 1;
        int topDepth = 0;
        while (lo < hi) {
            SqlToken first = tokens.get(lo);
            SqlToken last = tokens.get(hi);
            if (!(first.symbol && "(".equals(first.text) && last.symbol && ")".equals(last.text)
                    && first.depth == last.depth)) {
                break;
            }
            int outerDepth = first.depth;
            boolean wrapsEntireSlice = true;
            for (int k = lo + 1; k < hi; k++) {
                if (tokens.get(k).depth <= outerDepth) {
                    wrapsEntireSlice = false;
                    break;
                }
            }
            if (!wrapsEntireSlice) {
                break;
            }
            lo++;
            hi--;
            topDepth = outerDepth + 1;
        }
        if (lo > hi) {
            return null;
        }
        return new int[]{lo, hi, topDepth};
    }

    private static boolean startsWithWithClause(String rawSql) {
        try {
            List<SqlToken> tokens = tokenizeSql(rawSql);
            int[] range = unwrapOuterParenRange(tokens);
            if (range == null) {
                return false;
            }
            SqlToken head = tokens.get(range[0]);
            return !head.quoted && "WITH".equals(head.upper);
        } catch (Throwable ignored) {
            String stripped = rawSql.trim();
            while (stripped.startsWith("(") && stripped.endsWith(")") && stripped.length() >= 2) {
                stripped = stripped.substring(1, stripped.length() - 1).trim();
            }
            return stripped.toUpperCase(Locale.ROOT).startsWith("WITH");
        }
    }

    private static boolean containsTopLevelSetOp(String rawSql) {
        try {
            List<SqlToken> tokens = tokenizeSql(rawSql);
            int[] range = unwrapOuterParenRange(tokens);
            if (range == null) {
                return false;
            }
            int lo = range[0];
            int hi = range[1];
            int topDepth = range[2];
            for (int i = lo; i <= hi; i++) {
                SqlToken tk = tokens.get(i);
                if (tk.depth == topDepth && !tk.quoted
                        && ("UNION".equals(tk.upper) || "INTERSECT".equals(tk.upper)
                                || "MINUS".equals(tk.upper) || "EXCEPT".equals(tk.upper))) {
                    return true;
                }
            }
            return false;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Extracts unique column labels from ResultSetMetaData when executing un-wrapped CUSTOM_SQL queries
     * that return duplicate column names across JOINed tables.
     */
    public static List<String> extractUniqueColumnLabels(ResultSetMetaData rsmd, List<String> compiledAliases) throws SQLException {
        int colCount = rsmd.getColumnCount();
        List<String> rawNames = new ArrayList<String>(colCount);
        List<String> tableNames = new ArrayList<String>(colCount);
        Map<String, Integer> freq = new HashMap<String, Integer>();
        for (int i = 1; i <= colCount; i++) {
            String name = (compiledAliases != null && i <= compiledAliases.size() && compiledAliases.get(i - 1) != null
                    && !compiledAliases.get(i - 1).trim().isEmpty())
                    ? compiledAliases.get(i - 1).trim()
                    : rsmd.getColumnLabel(i);
            if (name == null || name.trim().isEmpty()) {
                name = rsmd.getColumnName(i);
            }
            if (name == null || name.trim().isEmpty()) {
                name = "COL_" + i;
            }
            name = name.trim();
            rawNames.add(name);
            String tbl = "";
            try {
                String t = rsmd.getTableName(i);
                if (t != null && !t.trim().isEmpty()) {
                    tbl = t.trim();
                }
            } catch (Throwable ignored) {
            }
            tableNames.add(tbl);
            String k = name.toLowerCase(Locale.ROOT);
            Integer c = freq.get(k);
            freq.put(k, c == null ? 1 : c + 1);
        }

        // Pre-reserve all existing bare names so disambiguated names never collide with later original columns
        Set<String> reservedLower = new HashSet<String>();
        for (String rn : rawNames) {
            reservedLower.add(rn.toLowerCase(Locale.ROOT));
        }

        List<String> unique = new ArrayList<String>(colCount);
        Set<String> emittedLower = new HashSet<String>();
        for (int i = 0; i < colCount; i++) {
            String base = rawNames.get(i);
            String lower = base.toLowerCase(Locale.ROOT);
            if (emittedLower.add(lower)) {
                unique.add(base);
                continue;
            }
            String tbl = tableNames.get(i);
            String candidate = (!tbl.isEmpty() ? (tbl + "_" + base) : (base + "_2"));
            if (reservedLower.contains(candidate.toLowerCase(Locale.ROOT))
                    || emittedLower.contains(candidate.toLowerCase(Locale.ROOT))) {
                int seq = 2;
                String prefix = !tbl.isEmpty() ? (tbl + "_" + base) : base;
                do {
                    candidate = prefix + "_" + (seq++);
                } while (reservedLower.contains(candidate.toLowerCase(Locale.ROOT))
                        || emittedLower.contains(candidate.toLowerCase(Locale.ROOT)));
            }
            emittedLower.add(candidate.toLowerCase(Locale.ROOT));
            reservedLower.add(candidate.toLowerCase(Locale.ROOT));
            unique.add(candidate);
        }
        return unique;
    }

    private static boolean isOracleSource(Connection conn, SqlQuoter quoter) {
        String dbProduct = detectDbProduct(conn);
        if (dbProduct.contains("oracle")) {
            return true;
        }
        if (quoter != null) {
            String cls = quoter.getClass().getName();
            if (cls.contains("OracleSqlQuoter") || cls.toLowerCase().contains("oracle")) {
                return true;
            }
        }
        return false;
    }

    public static void validateReadOnlyFragment(String fragment, String fieldName) {
        validateReadOnlyCore(fragment, fieldName,
                fieldName + " must be a read-only SQL expression without semicolons or DDL/DML keywords",
                false);
    }

    /**
     * Validates that a complete SQL query (e.g., CUSTOM_SQL) is a single read-only SELECT / WITH statement:
     * strips literals & comments, rejects DDL/DML blacklist and semicolons (with clear Chinese hint),
     * and enforces a strict SELECT / WITH leading-keyword whitelist (allowing leading whitespace, comments, and '(').
     */
    public static void validateReadOnlySql(String sql, String fieldName, String errorMsg) {
        validateReadOnlyCore(sql, fieldName, errorMsg, true);
    }

    private static void validateReadOnlyCore(String sql, String fieldName, String errorMsg, boolean requireSelectOrWith) {
        if (sql == null || sql.trim().isEmpty()) {
            return;
        }
        String stripped = stripSqlLiteralsAndComments(sql, fieldName);
        if (FORBIDDEN_SQL.matcher(stripped).find()) {
            throw new BizException(ErrorCode.DSL_INVALID, errorMsg);
        }
        if (stripped.contains(";")) {
            if (requireSelectOrWith || "CUSTOM_SQL".equalsIgnoreCase(fieldName)) {
                throw new BizException(ErrorCode.DSL_INVALID,
                        "自定义 SQL 仅支持单条只读 SELECT 查询，请去除末尾分号「;」或多余语句");
            }
            throw new BizException(ErrorCode.DSL_INVALID, errorMsg);
        }
        if (requireSelectOrWith && !LEADING_SELECT_OR_WITH_PATTERN.matcher(stripped).find()) {
            throw new BizException(ErrorCode.DSL_INVALID, errorMsg);
        }
    }

    /**
     * Strips single-quoted SQL string literals ('...' with '' escapes), -- line comments,
     * and /* block comments * / so legitimate string literals like WHERE action = 'UPDATE'
     * are not falsely flagged while real DDL/DML injection outside literals is still caught.
     * Actively rejects cross-dialect parser differential constructs: MySQL conditional comments (/*!),
     * '#' line comments, backslash-escaped quotes (\') inside literals, and PostgreSQL dollar quotes ($$ / $tag$).
     */
    static String stripSqlLiteralsAndComments(String sql, String fieldName) {
        int len = sql.length();
        StringBuilder out = new StringBuilder(len);
        int i = 0;
        while (i < len) {
            char c = sql.charAt(i);
            // Reject Oracle alternative quote syntax q'[...]' / Q'{...}' / nq'[...]' / NQ'{...}' to prevent parser differentials
            if ((c == 'q' || c == 'Q') && i + 1 < len && sql.charAt(i + 1) == '\'') {
                boolean standaloneQ = (i == 0 || !isSqlIdentPart(sql.charAt(i - 1)));
                boolean prefixedNq = (i >= 1 && (sql.charAt(i - 1) == 'n' || sql.charAt(i - 1) == 'N')
                        && (i == 1 || !isSqlIdentPart(sql.charAt(i - 2))));
                if (standaloneQ || prefixedNq) {
                    throw new BizException(ErrorCode.DSL_INVALID,
                            fieldName + " does not allow Oracle alternative quote syntax (q'...' / nq'...')");
                }
            }
            // Parse double-quoted and backtick-quoted identifiers properly so single quotes inside "a'" never hide DML
            if (c == '"' || c == '`') {
                char q = c;
                i++;
                boolean closed = false;
                while (i < len) {
                    if (sql.charAt(i) == q) {
                        if (i + 1 < len && sql.charAt(i + 1) == q) {
                            i += 2;
                            continue;
                        }
                        closed = true;
                        i++;
                        break;
                    }
                    i++;
                }
                if (!closed) {
                    throw new BizException(ErrorCode.DSL_INVALID, fieldName + " contains an unclosed quoted identifier");
                }
                out.append(" \"\" ");
                continue;
            }
            if (c == '\'') {
                i++;
                boolean closed = false;
                while (i < len) {
                    char ch = sql.charAt(i);
                    if (ch == '\\') {
                        if (i + 1 < len && sql.charAt(i + 1) == '\\') {
                            i += 2;
                            continue;
                        }
                        if (i + 1 < len && sql.charAt(i + 1) == '\'') {
                            throw new BizException(ErrorCode.DSL_INVALID,
                                    fieldName + " does not allow backslash-escaped quotes (\\') in SQL literals");
                        }
                        i++;
                        continue;
                    }
                    if (ch == '\'') {
                        if (i + 1 < len && sql.charAt(i + 1) == '\'') {
                            i += 2;
                            continue;
                        }
                        closed = true;
                        i++;
                        break;
                    }
                    i++;
                }
                if (!closed) {
                    throw new BizException(ErrorCode.DSL_INVALID, fieldName + " contains an unclosed SQL string literal");
                }
                out.append(" '' ");
                continue;
            }
            if (c == '#') {
                if (!isHashInsideIdentifier(sql, i)) {
                    throw new BizException(ErrorCode.DSL_INVALID,
                            fieldName + " does not allow '#' line comment syntax");
                }
                out.append(c);
                i++;
                continue;
            }
            if (c == '$') {
                if (i + 1 < len && sql.charAt(i + 1) == '$') {
                    throw new BizException(ErrorCode.DSL_INVALID,
                            fieldName + " does not allow dollar-quoted SQL syntax ($$)");
                }
                boolean prevIsIdent = i > 0 && isSqlIdentPart(sql.charAt(i - 1));
                if (!prevIsIdent && i + 1 < len && isDollarTagStart(sql.charAt(i + 1))) {
                    int p = i + 2;
                    while (p < len && isDollarTagPart(sql.charAt(p))) {
                        p++;
                    }
                    if (p < len && sql.charAt(p) == '$') {
                        throw new BizException(ErrorCode.DSL_INVALID,
                                fieldName + " does not allow dollar-quoted SQL syntax ($tag$)");
                    }
                }
            }
            if (c == '-' && i + 1 < len && sql.charAt(i + 1) == '-') {
                i += 2;
                while (i < len && sql.charAt(i) != '\n' && sql.charAt(i) != '\r') {
                    i++;
                }
                out.append(' ');
                continue;
            }
            if (c == '/' && i + 1 < len && sql.charAt(i + 1) == '*') {
                if (i + 2 < len) {
                    char c2 = sql.charAt(i + 2);
                    if (c2 == '!' || ((c2 == 'M' || c2 == 'm') && i + 3 < len && sql.charAt(i + 3) == '!')) {
                        throw new BizException(ErrorCode.DSL_INVALID,
                                fieldName + " does not allow MySQL/MariaDB conditional comments (/*! or /*M! ... */)");
                    }
                }
                i += 2;
                boolean closed = false;
                while (i + 1 < len) {
                    if (sql.charAt(i) == '/' && sql.charAt(i + 1) == '*') {
                        throw new BizException(ErrorCode.INVALID_PARAM,
                                "安全拦截：禁止在 SQL 中使用嵌套块注释 /* ... /* ... */");
                    }
                    if (sql.charAt(i) == '*' && sql.charAt(i + 1) == '/') {
                        closed = true;
                        i += 2;
                        break;
                    }
                    i++;
                }
                if (!closed) {
                    throw new BizException(ErrorCode.DSL_INVALID, fieldName + " contains an unclosed SQL block comment");
                }
                out.append(' ');
                continue;
            }
            out.append(c);
            i++;
        }
        return out.toString();
    }

    private static boolean isSqlIdentPart(char c) {
        return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_';
    }

    private static boolean isHashInsideIdentifier(String sql, int hashIdx) {
        int len = sql.length();
        if (hashIdx <= 0 || hashIdx + 1 >= len) {
            return false;
        }
        char prev = sql.charAt(hashIdx - 1);
        char next = sql.charAt(hashIdx + 1);
        if (!isSqlIdentPart(prev) || !isSqlIdentPart(next)) {
            return false;
        }
        int p = hashIdx - 1;
        while (p > 0) {
            char ch = sql.charAt(p - 1);
            if (isSqlIdentPart(ch) || ch == '$' || ch == '#') {
                p--;
            } else {
                break;
            }
        }
        return isDollarTagStart(sql.charAt(p));
    }

    private static boolean isDollarTagStart(char c) {
        return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || c == '_';
    }

    private static boolean isDollarTagPart(char c) {
        return isDollarTagStart(c) || (c >= '0' && c <= '9');
    }

    private static String resolveCellKind(MappingJobDsl.UnionCellSpec cell) {
        if (cell == null || cell.getKind() == null || cell.getKind().trim().isEmpty()) {
            return "NULL";
        }
        String k = cell.getKind().trim().toUpperCase();
        if ("COLUMN".equals(k) || "CONST".equals(k) || "NULL".equals(k)) {
            return k;
        }
        return "NULL";
    }

    private static String detectDbProduct(Connection conn) {
        if (conn == null) {
            return "";
        }
        try {
            DatabaseMetaData md = conn.getMetaData();
            return md != null && md.getDatabaseProductName() != null
                    ? md.getDatabaseProductName().toLowerCase() : "";
        } catch (Exception ignored) {
            return "";
        }
    }

    private static boolean isOracleOrDm(String dbProduct) {
        return dbProduct.contains("oracle") || dbProduct.contains("dm") || dbProduct.contains("dameng");
    }

    private static boolean isMysqlLike(String dbProduct) {
        return dbProduct.contains("mysql") || dbProduct.contains("mariadb");
    }

    private static boolean isPostgresLike(String dbProduct) {
        return dbProduct.contains("postgres") || dbProduct.contains("opengauss") || dbProduct.contains("kingbase");
    }

    private static String buildNullExpr(String unifiedGroup, ColumnMeta repMeta, boolean autoCast, String dbProduct) {
        if (isMysqlLike(dbProduct)) {
            return "NULL";
        }
        if (!autoCast && repMeta != null) {
            String nativeUp = repMeta.getNativeType() != null ? repMeta.getNativeType().toUpperCase() : "";
            CanonicalType ct = repMeta.getCanonicalType();
            if (isOracleOrDm(dbProduct)) {
                if (nativeUp.contains("NCLOB")) {
                    return "TO_NCLOB(NULL)";
                }
                if (nativeUp.contains("CLOB") || ct == CanonicalType.TEXT) {
                    return "TO_CLOB(NULL)";
                }
                if (nativeUp.contains("BLOB") || ct == CanonicalType.BLOB) {
                    return "TO_BLOB(NULL)";
                }
                if (nativeUp.equals("DATE") || ct == CanonicalType.DATE) {
                    return "CAST(NULL AS DATE)";
                }
                if (nativeUp.contains("NCHAR") || nativeUp.contains("NVARCHAR")) {
                    return "CAST(NULL AS NVARCHAR2(2000))";
                }
            } else {
                if (ct == CanonicalType.DATE) {
                    return "CAST(NULL AS DATE)";
                }
                if (ct == CanonicalType.TEXT && isPostgresLike(dbProduct)) {
                    return "CAST(NULL AS TEXT)";
                }
            }
        }
        return "CAST(NULL AS " + sqlCastType(unifiedGroup, dbProduct) + ")";
    }

    private static String sqlCastType(String unifiedGroup, String dbProduct) {
        String grp = unifiedGroup != null ? unifiedGroup.toUpperCase() : "STRING";
        if (isOracleOrDm(dbProduct)) {
            if ("NUMBER".equals(grp)) return "NUMBER";
            if ("DATE".equals(grp)) return "TIMESTAMP";
            if ("BOOLEAN".equals(grp)) return "NUMBER(1)";
            if ("BINARY".equals(grp)) return "RAW(2000)";
            return "VARCHAR2(4000)";
        }
        if (isMysqlLike(dbProduct)) {
            if ("NUMBER".equals(grp)) return "DECIMAL(38,6)";
            if ("DATE".equals(grp)) return "DATETIME";
            if ("BOOLEAN".equals(grp)) return "SIGNED";
            return "CHAR(1024)";
        }
        if (isPostgresLike(dbProduct)) {
            if ("NUMBER".equals(grp)) return "NUMERIC";
            if ("DATE".equals(grp)) return "TIMESTAMP";
            if ("BOOLEAN".equals(grp)) return "BOOLEAN";
            if ("BINARY".equals(grp)) return "BYTEA";
            return "VARCHAR";
        }
        // H2 / Generic ANSI SQL
        if ("NUMBER".equals(grp)) return "DECIMAL(38,6)";
        if ("DATE".equals(grp)) return "TIMESTAMP";
        if ("BOOLEAN".equals(grp)) return "BOOLEAN";
        if ("BINARY".equals(grp)) return "VARBINARY(2000)";
        return "VARCHAR(4000)";
    }

    private static String normalizeTypeGroup(ColumnMeta cm) {
        if (cm == null) return "STRING";
        if (cm.getCanonicalType() != null) {
            return normalizeGroupName(cm.getCanonicalType().name());
        }
        return normalizeGroupName(cm.getNativeType());
    }

    private static String normalizeGroupName(String typeName) {
        String c = typeName != null ? typeName.toUpperCase() : "";
        if (c.contains("INT") || c.contains("DECIMAL") || c.contains("NUMERIC") || c.contains("NUMBER")
                || c.contains("FLOAT") || c.contains("DOUBLE") || c.contains("REAL") || c.contains("MONEY")) {
            return "NUMBER";
        }
        if (c.contains("DATE") || c.contains("TIME")) {
            return "DATE";
        }
        if (c.contains("BOOL") || c.contains("BIT")) {
            return "BOOLEAN";
        }
        if (c.contains("BLOB") || c.contains("BYTE") || c.contains("BINARY") || c.contains("RAW")) {
            return "BINARY";
        }
        return "STRING";
    }

    private static CanonicalType groupToCanonicalType(String grp) {
        if ("NUMBER".equals(grp)) return CanonicalType.DECIMAL;
        if ("DATE".equals(grp)) return CanonicalType.TIMESTAMP;
        if ("BOOLEAN".equals(grp)) return CanonicalType.BOOLEAN;
        if ("BINARY".equals(grp)) return CanonicalType.BYTES;
        return CanonicalType.STRING;
    }

    private static boolean isNumericLiteral(String val) {
        if (val == null) return false;
        return val.trim().matches("^[+-]?\\d+(\\.\\d+)?$");
    }

    private static String resolveSchema(String schema, String defaultSchema) {
        if (schema != null && !schema.trim().isEmpty()) {
            return schema.trim();
        }
        return defaultSchema;
    }

    private static ColumnMeta findColOrNull(TableMeta tm, String colName) {
        if (tm == null || tm.getColumns() == null || colName == null) {
            return null;
        }
        for (ColumnMeta c : tm.getColumns()) {
            if (c.getName().equalsIgnoreCase(colName)) {
                return c;
            }
        }
        return null;
    }

    /**
     * Switches the JDBC session's default schema to the project's configured source schema before executing
     * CUSTOM_SQL so unqualified table references (e.g. {@code FROM FB_CONTRACTS}) resolve against the project
     * schema even when the JDBC login user (e.g. Oracle {@code sys as sysdba}) owns a different default schema.
     * Explicit {@code OTHER_SCHEMA.TABLE} references inside the SQL continue to work unaffected.
     */
    public static void applySessionSchema(Connection conn, String dbType, String schema) {
        if (conn == null || schema == null) {
            return;
        }
        String trimmed = schema.trim();
        if (trimmed.length() >= 2 && trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
            trimmed = trimmed.substring(1, trimmed.length() - 1).trim();
        }
        if (trimmed.isEmpty() || !SAFE_SCHEMA_PATTERN.matcher(trimmed).matches()) {
            return;
        }
        String dialect = detectSessionDialect(conn, dbType);
        if (dialect == null) {
            return;
        }
        try (Statement st = conn.createStatement()) {
            if ("ORACLE".equals(dialect)) {
                st.execute("ALTER SESSION SET CURRENT_SCHEMA = \"" + trimmed.toUpperCase() + "\"");
            } else if ("DM8".equals(dialect)) {
                st.execute("SET SCHEMA \"" + trimmed.toUpperCase() + "\"");
            } else if ("OPENGAUSS".equals(dialect) || "POSTGRESQL".equals(dialect)) {
                st.execute("SET search_path TO \"" + trimmed + "\", public");
            } else if ("MYSQL".equals(dialect)) {
                st.execute("USE `" + trimmed + "`");
            } else if ("H2".equals(dialect)) {
                try {
                    st.execute("SET SCHEMA \"" + trimmed + "\"");
                } catch (SQLException first) {
                    if (!trimmed.equals(trimmed.toUpperCase())) {
                        st.execute("SET SCHEMA \"" + trimmed.toUpperCase() + "\"");
                    } else {
                        throw first;
                    }
                }
            }
        } catch (SQLException e) {
            log.debug("Apply session schema skipped for {} (schema={}): {}", dialect, trimmed, e.getMessage());
        }
    }

    private static String detectSessionDialect(Connection conn, String explicitDbType) {
        if (explicitDbType != null && !explicitDbType.trim().isEmpty()) {
            String t = explicitDbType.trim().toUpperCase();
            if (t.contains("ORACLE")) return "ORACLE";
            if ("DM8".equals(t) || "DM".equals(t) || t.contains("DAMENG")) return "DM8";
            if (t.contains("OPENGAUSS") || t.contains("GAUSS")) return "OPENGAUSS";
            if (t.contains("POSTGRES") || "PG".equals(t)) return "POSTGRESQL";
            if (t.contains("MYSQL") || t.contains("MARIADB")) return "MYSQL";
            if ("H2".equals(t)) return "H2";
        }
        try {
            DatabaseMetaData md = conn.getMetaData();
            if (md != null) {
                String prod = md.getDatabaseProductName() != null ? md.getDatabaseProductName().toLowerCase() : "";
                String url = md.getURL() != null ? md.getURL().toLowerCase() : "";
                if (url.startsWith("jdbc:oracle:") || prod.contains("oracle")) return "ORACLE";
                if (url.startsWith("jdbc:dm:") || prod.contains("dm ") || prod.contains("dameng")) return "DM8";
                if (url.startsWith("jdbc:opengauss:") || prod.contains("opengauss")) return "OPENGAUSS";
                if (url.startsWith("jdbc:postgresql:") || prod.contains("postgres")) return "POSTGRESQL";
                if (url.startsWith("jdbc:mysql:") || url.startsWith("jdbc:mariadb:")
                        || prod.contains("mysql") || prod.contains("mariadb")) return "MYSQL";
                if (url.startsWith("jdbc:h2:") || prod.contains("h2")) return "H2";
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /**
     * Appends actionable Chinese guidance for common CUSTOM_SQL execution errors (e.g., ORA-00918 duplicate
     * columns from JOIN + SELECT *, or ORA-00942 table/view not found across schemas).
     */
    public static String formatCustomSqlErrorHint(Throwable ex, String sourceSchema) {
        return formatSourceSqlErrorHint(ex, null, sourceSchema, null, null);
    }

    /**
     * Appends actionable Chinese guidance for common JOIN / CUSTOM_SQL execution errors
     * (e.g., ORA-00918 ambiguous columns in JOIN ON/WHERE or duplicate output columns in CUSTOM_SQL,
     * or ORA-00942 table/view not found across schemas).
     */
    private static String collectCauseChainMessages(Throwable ex) {
        if (ex == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<Throwable, Boolean>());
        Throwable cur = ex;
        int depth = 0;
        while (cur != null && depth < 6 && visited.add(cur)) {
            String msg = cur.getMessage();
            if (msg != null && !msg.trim().isEmpty()) {
                if (sb.length() > 0) {
                    sb.append(" | ");
                }
                sb.append(msg.trim());
            }
            cur = cur.getCause();
            depth++;
        }
        return sb.toString();
    }

    public static String formatSourceSqlErrorHint(Throwable ex,
                                                  MappingJobDsl.SourceSpec source,
                                                  String sourceSchema,
                                                  Connection conn,
                                                  MetadataInspector inspector) {
        String aggregated = collectCauseChainMessages(ex);
        String raw = (ex != null && ex.getMessage() != null && !ex.getMessage().trim().isEmpty())
                ? ex.getMessage().trim()
                : (!aggregated.isEmpty() ? aggregated : "未知 SQL 执行异常");
        String lower = (!aggregated.isEmpty() ? aggregated : raw).toLowerCase(Locale.ROOT);
        if (lower.contains("ora-00918")
                || lower.contains("column ambiguously defined")
                || lower.contains("ambiguous column")
                || lower.contains("未明确定义列")
                || lower.contains("列定义不明确")
                || lower.contains("不明确的列")
                || lower.contains("有歧义")
                || lower.contains("specified more than once")
                || lower.contains("duplicate column")
                || lower.contains("is ambiguous")) {
            if (source != null && "JOIN".equalsIgnoreCase(source.getMode())) {
                String joinDiag = diagnoseAmbiguousJoinColumns(source, sourceSchema, conn, inspector);
                if (!joinDiag.isEmpty()) {
                    return raw + "（提示：" + joinDiag + "）";
                }
                return raw + "（提示：多表关联的 ON 或 WHERE 条件中存在未加表别名的同名字段，请给同名列加上表别名区分，例如 t0.STATUS = '1' 或 j1.STATUS = '1'）";
            }
            return raw + "（提示：自定义 SQL 输出存在重名列，如多表 JOIN 使用 SELECT * 导致同名字段冲突；请显式指定列名并为重名列起不同 AS 别名，例如 SELECT fs.*, fb.COL_X AS FB_COL_X ...）";
        }
        if (lower.contains("ora-01789")
                || lower.contains("query block has incorrect number of result columns")
                || lower.contains("查询块具有不正确的结果列数")
                || lower.contains("column count does not match")
                || lower.contains("each union query must have the same number of columns")
                || lower.contains("same number of columns")
                || lower.contains("different number of columns")
                || lower.contains("列数不匹配")
                || lower.contains("column count")) {
            return raw + "（提示：UNION / UNION ALL 上下查询块的列数不一致；若某分支使用了 SELECT * / t.* 而另一分支手写了固定列清单（如 FROM DUAL），请核对表当前实际可见列数是否与另一分支完全一致，建议将 SELECT * 改为显式列名清单）";
        }
        if (lower.contains("ora-00942") || lower.contains("表或视图不存在") || lower.contains("table or view does not exist")) {
            String sc = (sourceSchema != null && !sourceSchema.trim().isEmpty()) ? sourceSchema.trim() : "默认 Schema";
            return raw + "（提示：系统已自动按项目来源 Schema「" + sc + "」解析无前缀表名；请确认表名拼写、登录账号对该表的查询权限，跨 Schema 表请显式写 SCHEMA.表名）";
        }
        return raw;
    }

    private static String diagnoseAmbiguousJoinColumns(MappingJobDsl.SourceSpec source,
                                                       String defaultSchema,
                                                       Connection conn,
                                                       MetadataInspector inspector) {
        if (source == null || source.getBaseTable() == null || inspector == null || conn == null) {
            return "";
        }
        try {
            Map<String, List<String>> colToAliases = new LinkedHashMap<String, List<String>>();
            String baseAlias = (source.getBaseTable().getAlias() != null && !source.getBaseTable().getAlias().trim().isEmpty())
                    ? source.getBaseTable().getAlias().trim() : "t0";
            String baseSchema = resolveSchema(source.getBaseTable().getSchema(), defaultSchema);
            TableMeta baseMeta = inspector.inspectTable(conn, baseSchema, source.getBaseTable().getTable());
            if (baseMeta != null && baseMeta.getColumns() != null) {
                for (ColumnMeta cm : baseMeta.getColumns()) {
                    colToAliases.computeIfAbsent(cm.getName().toLowerCase(Locale.ROOT), k -> new ArrayList<String>()).add(baseAlias);
                }
            }
            if (source.getJoins() != null) {
                int idx = 1;
                for (MappingJobDsl.JoinSpec j : source.getJoins()) {
                    if (j == null || j.getTable() == null || j.getTable().trim().isEmpty()) continue;
                    String ja = (j.getAlias() != null && !j.getAlias().trim().isEmpty()) ? j.getAlias().trim() : ("t" + idx++);
                    String js = resolveSchema(j.getSchema(), defaultSchema);
                    TableMeta jm = inspector.inspectTable(conn, js, j.getTable());
                    if (jm != null && jm.getColumns() != null) {
                        for (ColumnMeta cm : jm.getColumns()) {
                            colToAliases.computeIfAbsent(cm.getName().toLowerCase(Locale.ROOT), k -> new ArrayList<String>()).add(ja);
                        }
                    }
                }
            }
            StringBuilder combined = new StringBuilder();
            if (source.getJoins() != null) {
                for (MappingJobDsl.JoinSpec j : source.getJoins()) {
                    if (j != null && j.getOn() != null) {
                        combined.append(' ').append(j.getOn());
                    }
                }
            }
            if (source.getWhereClause() != null) {
                combined.append(' ').append(source.getWhereClause());
            }
            String stripped = stripSqlLiteralsAndComments(combined.toString(), "join_diag");
            Set<String> ambiguousHits = new LinkedHashSet<String>();
            Pattern identPat = Pattern.compile("(?<![A-Za-z0-9_$.])([A-Za-z_][A-Za-z0-9_]*)(?!\\s*\\()(?![A-Za-z0-9_$.])");
            Matcher m = identPat.matcher(stripped);
            while (m.find()) {
                String tok = m.group(1);
                String up = tok.toUpperCase(Locale.ROOT);
                if (SQL_EXPR_KEYWORDS.contains(up)) continue;
                List<String> owners = colToAliases.get(tok.toLowerCase(Locale.ROOT));
                if (owners != null && owners.size() >= 2) {
                    ambiguousHits.add(tok + "（存在于 " + String.join("/", owners) + "）");
                }
            }
            if (!ambiguousHits.isEmpty()) {
                return "多表关联的 ON / WHERE 条件中存在未加表别名的同名列：" + String.join("、", ambiguousHits)
                        + "，请加上表别名区分（例如 " + baseAlias + ".列名）";
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    // ==================== CUSTOM_SQL Auto-Disambiguation for Multi-Table JOINs ====================

    private static final class SqlToken {
        final String text;
        final String upper;
        final int start;
        final int end;
        final int depth;
        final boolean quoted;
        final boolean symbol;

        SqlToken(String text, int start, int end, int depth, boolean quoted, boolean symbol) {
            this.text = text;
            this.upper = quoted ? text : text.toUpperCase(Locale.ROOT);
            this.start = start;
            this.end = end;
            this.depth = depth;
            this.quoted = quoted;
            this.symbol = symbol;
        }
    }

    private static final class CustomTableBinding {
        final String schema;
        final String table;
        final String aliasRaw;     // raw token as written in SQL (e.g. fs or "fs")
        final String aliasLogical; // unquoted alias for matching & naming (e.g. fs)
        final boolean subquery;

        CustomTableBinding(String schema, String table, String aliasRaw, String aliasLogical, boolean subquery) {
            this.schema = schema;
            this.table = table;
            this.aliasRaw = aliasRaw;
            this.aliasLogical = aliasLogical;
            this.subquery = subquery;
        }
    }

    private static final class ExpandedProjCol {
        final String exprSql;        // SQL expression without final AS alias (or original full item when unchanged)
        final String originalItem;   // original projection text if from explicit item
        final String bareOutName;    // unquoted output column name
        final String tableQualifier; // preferred table alias prefix for disambiguation (e.g. fb)
        final boolean fromStar;
        final boolean hasExplicitAlias;
        final ColumnMeta meta;

        ExpandedProjCol(String exprSql, String originalItem, String bareOutName, String tableQualifier,
                        boolean fromStar, boolean hasExplicitAlias, ColumnMeta meta) {
            this.exprSql = exprSql;
            this.originalItem = originalItem;
            this.bareOutName = bareOutName;
            this.tableQualifier = tableQualifier;
            this.fromStar = fromStar;
            this.hasExplicitAlias = hasExplicitAlias;
            this.meta = meta;
        }
    }

    /**
     * Automatically detects duplicate output columns in top-level CUSTOM_SQL multi-table JOIN queries
     * (such as {@code SELECT * FROM A a LEFT JOIN B b ON ...}, {@code SELECT a.*, b.* FROM ...},
     * or {@code SELECT a.ID, b.ID FROM ...}) and rewrites the top-level SELECT list with explicit,
     * unique column aliases (e.g., {@code b."ID" AS "b_ID"}) so preview/probe/dry-run/execution
     * never fail with ORA-00918 / duplicate column errors.
     * Queries without duplicate columns, CTEs, set operations, or unresolvable subqueries are left untouched.
     */
    static CompiledSourceSql disambiguateCustomSql(String rawSql, String defaultSchema,
                                                   Connection conn, MetadataInspector inspector,
                                                   SqlQuoter quoter) {
        CompiledSourceSql fallback = new CompiledSourceSql(
                rawSql, new ArrayList<String>(), new ArrayList<ColumnMeta>(), new ArrayList<String>());
        if (rawSql == null || rawSql.trim().isEmpty() || quoter == null) {
            return fallback;
        }
        try {
            List<SqlToken> tokens = tokenizeSql(rawSql);
            if (tokens.isEmpty()) {
                return fallback;
            }
            // Only rewrite simple top-level SELECT ... FROM ... (skip WITH CTEs and top-level UNION/INTERSECT/MINUS/EXCEPT)
            if (!"SELECT".equals(tokens.get(0).upper) || tokens.get(0).quoted) {
                return fallback;
            }
            int fromIdx = -1;
            for (int i = 1; i < tokens.size(); i++) {
                SqlToken tk = tokens.get(i);
                if (tk.depth == 0 && !tk.quoted) {
                    if ("UNION".equals(tk.upper) || "INTERSECT".equals(tk.upper)
                            || "MINUS".equals(tk.upper) || "EXCEPT".equals(tk.upper)) {
                        return fallback;
                    }
                    if ("FROM".equals(tk.upper) && fromIdx < 0) {
                        fromIdx = i;
                    }
                }
            }
            if (fromIdx <= 1) {
                return fallback;
            }

            int projStartTok = 1;
            // Preserve SELECT DISTINCT / ALL / TOP N
            while (projStartTok < fromIdx && tokens.get(projStartTok).depth == 0 && !tokens.get(projStartTok).quoted) {
                String u = tokens.get(projStartTok).upper;
                if ("DISTINCT".equals(u) || "ALL".equals(u) || "UNIQUE".equals(u)) {
                    projStartTok++;
                } else {
                    break;
                }
            }
            if (projStartTok >= fromIdx) {
                return fallback;
            }

            // Split top-level projection items by depth-0 commas
            List<List<SqlToken>> projItems = new ArrayList<List<SqlToken>>();
            List<SqlToken> cur = new ArrayList<SqlToken>();
            for (int i = projStartTok; i < fromIdx; i++) {
                SqlToken tk = tokens.get(i);
                if (tk.depth == 0 && tk.symbol && ",".equals(tk.text)) {
                    if (!cur.isEmpty()) {
                        projItems.add(cur);
                        cur = new ArrayList<SqlToken>();
                    }
                } else {
                    cur.add(tk);
                }
            }
            if (!cur.isEmpty()) {
                projItems.add(cur);
            }
            if (projItems.isEmpty()) {
                return fallback;
            }

            // Bail out cleanly if FROM clause uses JOIN ... USING (...) to avoid ORA-25154
            for (int i = fromIdx + 1; i < tokens.size(); i++) {
                SqlToken tk = tokens.get(i);
                if (tk.depth == 0 && !tk.quoted) {
                    if ("WHERE".equals(tk.upper) || "GROUP".equals(tk.upper) || "ORDER".equals(tk.upper)) {
                        break;
                    }
                    if ("USING".equals(tk.upper)) {
                        return fallback;
                    }
                }
            }

            // Parse FROM ... JOIN ... table bindings
            List<CustomTableBinding> bindings = parseFromBindings(tokens, fromIdx + 1);
            if (bindings.isEmpty()) {
                return fallback;
            }

            boolean hasAnyStar = false;
            for (List<SqlToken> item : projItems) {
                if (isBareStar(item) || isQualifiedStar(item)) {
                    hasAnyStar = true;
                    break;
                }
            }
            // Fast path: single-table SELECT * needs no disambiguation
            if (hasAnyStar && bindings.size() <= 1 && projItems.size() == 1) {
                return fallback;
            }

            // Load metadata lazily only for tables whose columns need star expansion
            Map<String, TableMeta> metaByBindingKey = new HashMap<String, TableMeta>();
            List<ExpandedProjCol> expanded = new ArrayList<ExpandedProjCol>();

            for (List<SqlToken> item : projItems) {
                if (isBareStar(item)) {
                    if (inspector == null || conn == null) {
                        return fallback;
                    }
                    for (CustomTableBinding b : bindings) {
                        if (b.subquery || b.table == null || b.table.isEmpty()) {
                            return fallback;
                        }
                        TableMeta tm = loadBindingTableMeta(b, defaultSchema, conn, inspector, metaByBindingKey);
                        if (tm == null || tm.getColumns() == null || tm.getColumns().isEmpty()) {
                            return fallback;
                        }
                        String refPrefix = b.aliasRaw != null && !b.aliasRaw.isEmpty()
                                ? b.aliasRaw : quoter.quoteIdentifier(b.table);
                        String logicalPrefix = b.aliasLogical != null && !b.aliasLogical.isEmpty()
                                ? b.aliasLogical : b.table;
                        for (ColumnMeta cm : tm.getColumns()) {
                            String colExpr = refPrefix + "." + quoter.quoteIdentifier(cm.getName());
                            expanded.add(new ExpandedProjCol(colExpr, null, cm.getName(), logicalPrefix, true, false, cm));
                        }
                    }
                } else if (isQualifiedStar(item)) {
                    if (inspector == null || conn == null) {
                        return fallback;
                    }
                    String refPrefix;
                    String qualUnquoted;
                    String schemaFilter = null;
                    if (item.size() == 5) {
                        schemaFilter = unquoteIdent(item.get(0).text);
                        qualUnquoted = unquoteIdent(item.get(2).text);
                        refPrefix = item.get(0).text + "." + item.get(2).text;
                    } else {
                        qualUnquoted = unquoteIdent(item.get(0).text);
                        refPrefix = item.get(0).text;
                    }
                    CustomTableBinding matched = findBindingByQualifier(bindings, qualUnquoted, schemaFilter);
                    if (matched == null || matched.subquery || matched.table == null || matched.table.isEmpty()) {
                        return fallback;
                    }
                    TableMeta tm = loadBindingTableMeta(matched, defaultSchema, conn, inspector, metaByBindingKey);
                    if (tm == null || tm.getColumns() == null || tm.getColumns().isEmpty()) {
                        return fallback;
                    }
                    String logicalPrefix = matched.aliasLogical != null && !matched.aliasLogical.isEmpty()
                            ? matched.aliasLogical : qualUnquoted;
                    for (ColumnMeta cm : tm.getColumns()) {
                        String colExpr = refPrefix + "." + quoter.quoteIdentifier(cm.getName());
                        expanded.add(new ExpandedProjCol(colExpr, null, cm.getName(), logicalPrefix, true, false, cm));
                    }
                } else {
                    ExpandedProjCol parsedItem = parseExplicitProjectionItem(rawSql, item);
                    if (parsedItem == null) {
                        return fallback;
                    }
                    expanded.add(parsedItem);
                }
            }

            if (expanded.isEmpty()) {
                return fallback;
            }

            // Check if any duplicate output column names exist (case-insensitive)
            Map<String, Integer> freqLower = new HashMap<String, Integer>();
            for (ExpandedProjCol col : expanded) {
                if (col.bareOutName != null && !col.bareOutName.isEmpty()) {
                    String k = col.bareOutName.toLowerCase(Locale.ROOT);
                    Integer prev = freqLower.get(k);
                    freqLower.put(k, prev == null ? 1 : prev + 1);
                }
            }
            boolean hasDuplicate = false;
            for (Integer cnt : freqLower.values()) {
                if (cnt != null && cnt > 1) {
                    hasDuplicate = true;
                    break;
                }
            }
            if (!hasDuplicate) {
                return fallback;
            }

            // Rewrite projection list with unique, readable aliases for duplicate columns
            StringBuilder projBuf = new StringBuilder();
            List<String> outAliases = new ArrayList<String>(expanded.size());
            List<ColumnMeta> outMetas = new ArrayList<ColumnMeta>(expanded.size());
            List<String> renamedHints = new ArrayList<String>();
            Set<String> usedOutLower = new HashSet<String>();
            // Pre-reserve ALL existing bare column names so generated aliases never steal any column's original name
            for (ExpandedProjCol col : expanded) {
                if (col.bareOutName != null && !col.bareOutName.isEmpty()) {
                    usedOutLower.add(col.bareOutName.toLowerCase(Locale.ROOT));
                }
            }

            Set<String> emittedLower = new HashSet<String>();
            for (int i = 0; i < expanded.size(); i++) {
                ExpandedProjCol col = expanded.get(i);
                if (i > 0) {
                    projBuf.append(", ");
                }
                String baseName = (col.bareOutName != null && !col.bareOutName.isEmpty()) ? col.bareOutName : ("COL_" + (i + 1));
                String baseLower = baseName.toLowerCase(Locale.ROOT);
                Integer cnt = freqLower.get(baseLower);
                boolean isDup = cnt != null && cnt > 1;

                if (!isDup) {
                    emittedLower.add(baseLower);
                    if (col.fromStar) {
                        projBuf.append(col.exprSql).append(" AS ").append(quoter.quoteIdentifier(baseName));
                    } else {
                        projBuf.append(col.originalItem);
                    }
                    outAliases.add(baseName);
                    outMetas.add(cloneMetaWithName(col.meta, baseName));
                } else if (!emittedLower.contains(baseLower)) {
                    // First occurrence of a duplicate column keeps its original name for backward compatibility
                    emittedLower.add(baseLower);
                    usedOutLower.add(baseLower);
                    if (col.fromStar) {
                        projBuf.append(col.exprSql).append(" AS ").append(quoter.quoteIdentifier(baseName));
                    } else {
                        projBuf.append(col.originalItem);
                    }
                    outAliases.add(baseName);
                    outMetas.add(cloneMetaWithName(col.meta, baseName));
                } else {
                    // Subsequent duplicate occurrence gets table-alias-prefixed unique alias (e.g. fb_ID)
                    String uniqueAlias = buildUniqueDisambiguatedAlias(col.tableQualifier, baseName, usedOutLower);
                    emittedLower.add(uniqueAlias.toLowerCase(Locale.ROOT));
                    usedOutLower.add(uniqueAlias.toLowerCase(Locale.ROOT));
                    projBuf.append(col.exprSql).append(" AS ").append(quoter.quoteIdentifier(uniqueAlias));
                    outAliases.add(uniqueAlias);
                    outMetas.add(cloneMetaWithName(col.meta, uniqueAlias));
                    String srcLabel = (col.tableQualifier != null && !col.tableQualifier.isEmpty())
                            ? (col.tableQualifier + "." + baseName) : baseName;
                    renamedHints.add(srcLabel + " → " + uniqueAlias);
                }
            }

            int replaceStart = tokens.get(projStartTok).start;
            int replaceEnd = tokens.get(fromIdx - 1).end;
            String rewrittenSql = rawSql.substring(0, replaceStart) + projBuf.toString() + rawSql.substring(replaceEnd);
            log.info("Auto-disambiguated {} duplicate column(s) in CUSTOM_SQL JOIN: {}", renamedHints.size(), renamedHints);
            return new CompiledSourceSql(rewrittenSql, outAliases, outMetas, new ArrayList<String>(),
                    Collections.<String, String>emptyMap(), renamedHints);
        } catch (Throwable ex) {
            log.debug("CUSTOM_SQL auto-disambiguation skipped, keeping original SQL: {}", ex.getMessage());
            return fallback;
        }
    }

    private static ColumnMeta cloneMetaWithName(ColumnMeta src, String name) {
        if (src == null) {
            return null;
        }
        ColumnMeta cm = new ColumnMeta();
        cm.setName(name);
        cm.setNativeType(src.getNativeType());
        cm.setCanonicalType(src.getCanonicalType());
        cm.setLength(src.getLength());
        cm.setPrecision(src.getPrecision());
        cm.setScale(src.getScale());
        cm.setNullable(src.isNullable());
        cm.setPrimaryKey(src.isPrimaryKey());
        cm.setAutoIncrement(src.isAutoIncrement());
        cm.setComment(src.getComment());
        cm.setDefaultValue(src.getDefaultValue());
        return cm;
    }

    private static String buildUniqueDisambiguatedAlias(String qualifier, String baseName, Set<String> usedLower) {
        String cleanQual = qualifier != null ? qualifier.replaceAll("[^A-Za-z0-9_]", "") : "";
        String candidateBase = !cleanQual.isEmpty() ? (cleanQual + "_" + baseName) : baseName;
        String candidate = clampAliasToMaxBytes(candidateBase, "");
        if (!usedLower.contains(candidate.toLowerCase(Locale.ROOT))) {
            return candidate;
        }
        int seq = 2;
        while (true) {
            String suffix = "_" + (seq++);
            String next = clampAliasToMaxBytes(candidateBase, suffix);
            if (!usedLower.contains(next.toLowerCase(Locale.ROOT))) {
                return next;
            }
        }
    }

    private static String clampAliasToMaxBytes(String base, String suffix) {
        String full = base + suffix;
        if (full.getBytes(StandardCharsets.UTF_8).length <= MAX_SAFE_ALIAS_BYTES) {
            return full;
        }
        int suffixBytes = suffix.getBytes(StandardCharsets.UTF_8).length;
        int maxBaseBytes = Math.max(1, MAX_SAFE_ALIAS_BYTES - suffixBytes);
        StringBuilder sb = new StringBuilder();
        int used = 0;
        for (int i = 0; i < base.length(); i++) {
            char c = base.charAt(i);
            int cb = String.valueOf(c).getBytes(StandardCharsets.UTF_8).length;
            if (used + cb > maxBaseBytes) {
                break;
            }
            sb.append(c);
            used += cb;
        }
        return sb.toString() + suffix;
    }

    private static TableMeta loadBindingTableMeta(CustomTableBinding b, String defaultSchema,
                                                  Connection conn, MetadataInspector inspector,
                                                  Map<String, TableMeta> cache) throws SQLException {
        String sc = resolveSchema(b.schema, defaultSchema);
        String key = (sc != null ? sc.toLowerCase(Locale.ROOT) : "") + "::" + b.table.toLowerCase(Locale.ROOT);
        if (cache.containsKey(key)) {
            return cache.get(key);
        }
        TableMeta tm = inspector.inspectTable(conn, sc, b.table);
        if ((tm == null || tm.getColumns() == null || tm.getColumns().isEmpty()) && !b.table.equals(b.table.toUpperCase(Locale.ROOT))) {
            TableMeta upper = inspector.inspectTable(conn, sc, b.table.toUpperCase(Locale.ROOT));
            if (upper != null && upper.getColumns() != null && !upper.getColumns().isEmpty()) {
                tm = upper;
            }
        }
        cache.put(key, tm);
        return tm;
    }

    private static CustomTableBinding findBindingByQualifier(List<CustomTableBinding> bindings, String qual, String schemaFilter) {
        if (qual == null || qual.isEmpty()) {
            return null;
        }
        if (schemaFilter != null && !schemaFilter.isEmpty()) {
            for (CustomTableBinding b : bindings) {
                if (b.schema != null && b.schema.equalsIgnoreCase(schemaFilter)
                        && b.table != null && b.table.equalsIgnoreCase(qual)) {
                    return b;
                }
            }
        }
        for (CustomTableBinding b : bindings) {
            if (b.aliasLogical != null && b.aliasLogical.equalsIgnoreCase(qual)) {
                return b;
            }
        }
        for (CustomTableBinding b : bindings) {
            if (b.table != null && b.table.equalsIgnoreCase(qual)) {
                return b;
            }
        }
        return null;
    }

    private static boolean isBareStar(List<SqlToken> item) {
        return item.size() == 1 && item.get(0).symbol && "*".equals(item.get(0).text);
    }

    private static boolean isQualifiedStar(List<SqlToken> item) {
        if (item.size() == 3) {
            return !item.get(0).symbol
                    && item.get(1).symbol && ".".equals(item.get(1).text)
                    && item.get(2).symbol && "*".equals(item.get(2).text);
        }
        if (item.size() == 5) {
            return !item.get(0).symbol
                    && item.get(1).symbol && ".".equals(item.get(1).text)
                    && !item.get(2).symbol
                    && item.get(3).symbol && ".".equals(item.get(3).text)
                    && item.get(4).symbol && "*".equals(item.get(4).text);
        }
        return false;
    }

    private static final Set<String> NON_IMPLICIT_ALIAS_WORDS = Collections.unmodifiableSet(new HashSet<String>(Arrays.asList(
            "END", "DAY", "DAYS", "HOUR", "HOURS", "MINUTE", "MINUTES", "SECOND", "SECONDS",
            "MONTH", "MONTHS", "YEAR", "YEARS", "ZONE", "TIME", "NULL", "TRUE", "FALSE"
    )));

    private static ExpandedProjCol parseExplicitProjectionItem(String rawSql, List<SqlToken> item) {
        if (item.isEmpty()) {
            return null;
        }
        int itemStart = item.get(0).start;
        int itemEnd = item.get(item.size() - 1).end;
        String origText = rawSql.substring(itemStart, itemEnd).trim();

        // Detect explicit "AS alias" at depth 0
        int n = item.size();
        if (n >= 3 && item.get(n - 2).depth == 0 && !item.get(n - 2).quoted && "AS".equals(item.get(n - 2).upper)
                && !item.get(n - 1).symbol) {
            String alias = unquoteIdent(item.get(n - 1).text);
            String exprPart = rawSql.substring(itemStart, item.get(n - 3).end).trim();
            String qual = extractLeadingQualifier(item.subList(0, n - 2));
            return new ExpandedProjCol(exprPart, origText, alias, qual, false, true, null);
        }
        // Detect implicit trailing alias without AS: e.g. "a.ID my_id" or "NVL(a.X, 0) my_x"
        SqlToken lastTok = item.get(n - 1);
        boolean lastIsStringLiteral = lastTok.quoted && lastTok.text.startsWith("'");
        if (n >= 2 && lastTok.depth == 0 && !lastTok.symbol && !lastIsStringLiteral
                && !SQL_CLAUSE_STOP_KEYWORDS.contains(lastTok.upper)
                && !NON_IMPLICIT_ALIAS_WORDS.contains(lastTok.upper)) {
            SqlToken prev = item.get(n - 2);
            boolean prevIsDotOrOp = prev.symbol && (".".equals(prev.text) || "+".equals(prev.text)
                    || "-".equals(prev.text) || "*".equals(prev.text) || "/".equals(prev.text)
                    || "||".equals(prev.text));
            if (!prevIsDotOrOp && (!prev.symbol || ")".equals(prev.text))) {
                // Only treat as implicit alias if prev is not a keyword like DISTINCT / CASE / ELSE / NOT
                if (prev.quoted || ")".equals(prev.text) || !SQL_EXPR_KEYWORDS.contains(prev.upper)) {
                    String alias = unquoteIdent(lastTok.text);
                    String exprPart = rawSql.substring(itemStart, prev.end).trim();
                    String qual = extractLeadingQualifier(item.subList(0, n - 1));
                    return new ExpandedProjCol(exprPart, origText, alias, qual, false, true, null);
                }
            }
        }
        // Simple column reference: "schema.tbl.COL", "alias.COL", or "COL"
        if (n == 5 && !item.get(0).symbol && item.get(1).symbol && ".".equals(item.get(1).text)
                && !item.get(2).symbol && item.get(3).symbol && ".".equals(item.get(3).text) && !item.get(4).symbol) {
            String qual = unquoteIdent(item.get(2).text);
            String col = unquoteIdent(item.get(4).text);
            return new ExpandedProjCol(origText, origText, col, qual, false, false, null);
        }
        if (n == 3 && !item.get(0).symbol && item.get(1).symbol && ".".equals(item.get(1).text) && !item.get(2).symbol) {
            String qual = unquoteIdent(item.get(0).text);
            String col = unquoteIdent(item.get(2).text);
            return new ExpandedProjCol(origText, origText, col, qual, false, false, null);
        }
        if (n == 1 && !item.get(0).symbol) {
            String col = unquoteIdent(item.get(0).text);
            return new ExpandedProjCol(origText, origText, col, "", false, false, null);
        }
        // Complex unnamed expression (e.g. COALESCE(...)): preserve as-is without forcing rename
        return new ExpandedProjCol(origText, origText, "", "", false, false, null);
    }

    private static String extractLeadingQualifier(List<SqlToken> exprTokens) {
        if (exprTokens.size() == 3 && !exprTokens.get(0).symbol
                && exprTokens.get(1).symbol && ".".equals(exprTokens.get(1).text)
                && !exprTokens.get(2).symbol) {
            return unquoteIdent(exprTokens.get(0).text);
        }
        return "";
    }

    private static List<CustomTableBinding> parseFromBindings(List<SqlToken> tokens, int startIdx) {
        List<CustomTableBinding> list = new ArrayList<CustomTableBinding>();
        int i = startIdx;
        int n = tokens.size();
        boolean expectingTable = true;
        while (i < n) {
            SqlToken tk = tokens.get(i);
            if (tk.depth == 0 && !tk.quoted) {
                if ("WHERE".equals(tk.upper) || "GROUP".equals(tk.upper) || "HAVING".equals(tk.upper)
                        || "ORDER".equals(tk.upper) || "LIMIT".equals(tk.upper) || "FETCH".equals(tk.upper)
                        || "OFFSET".equals(tk.upper) || "START".equals(tk.upper) || "CONNECT".equals(tk.upper)
                        || "FOR".equals(tk.upper) || "UNION".equals(tk.upper) || "INTERSECT".equals(tk.upper)
                        || "MINUS".equals(tk.upper) || "EXCEPT".equals(tk.upper)) {
                    break;
                }
                if ("JOIN".equals(tk.upper)) {
                    expectingTable = true;
                    i++;
                    continue;
                }
                if (tk.symbol && ",".equals(tk.text)) {
                    expectingTable = true;
                    i++;
                    continue;
                }
            }
            if (!expectingTable) {
                i++;
                continue;
            }
            // Expect a table reference or subquery at depth 0
            if (tk.depth == 0 && tk.symbol && "(".equals(tk.text)) {
                // Skip subquery (...)
                int subEnd = i + 1;
                while (subEnd < n && !(tokens.get(subEnd).depth == 0 && tokens.get(subEnd).symbol && ")".equals(tokens.get(subEnd).text))) {
                    subEnd++;
                }
                i = subEnd + 1;
                String aliasRaw = "";
                String aliasLogical = "";
                if (i < n && tokens.get(i).depth == 0 && !tokens.get(i).quoted && "AS".equals(tokens.get(i).upper)) {
                    i++;
                }
                if (i < n && tokens.get(i).depth == 0 && !tokens.get(i).symbol && !SQL_CLAUSE_STOP_KEYWORDS.contains(tokens.get(i).upper)) {
                    aliasRaw = tokens.get(i).text;
                    aliasLogical = unquoteIdent(aliasRaw);
                    i++;
                }
                list.add(new CustomTableBinding(null, null, aliasRaw, aliasLogical, true));
                expectingTable = false;
                continue;
            }
            if (tk.depth == 0 && !tk.symbol && !SQL_CLAUSE_STOP_KEYWORDS.contains(tk.upper)) {
                String part1 = unquoteIdent(tk.text);
                String schema = null;
                String table = part1;
                String tableRaw = tk.text;
                i++;
                if (i + 1 < n && tokens.get(i).depth == 0 && tokens.get(i).symbol && ".".equals(tokens.get(i).text)
                        && !tokens.get(i + 1).symbol) {
                    schema = part1;
                    table = unquoteIdent(tokens.get(i + 1).text);
                    tableRaw = tokens.get(i + 1).text;
                    i += 2;
                }
                String aliasRaw = tableRaw;
                String aliasLogical = table;
                if (i < n && tokens.get(i).depth == 0 && !tokens.get(i).quoted && "AS".equals(tokens.get(i).upper)) {
                    i++;
                    if (i < n && tokens.get(i).depth == 0 && !tokens.get(i).symbol) {
                        aliasRaw = tokens.get(i).text;
                        aliasLogical = unquoteIdent(aliasRaw);
                        i++;
                    }
                } else if (i < n && tokens.get(i).depth == 0 && !tokens.get(i).symbol
                        && (tokens.get(i).quoted || !SQL_CLAUSE_STOP_KEYWORDS.contains(tokens.get(i).upper))) {
                    aliasRaw = tokens.get(i).text;
                    aliasLogical = unquoteIdent(aliasRaw);
                    i++;
                }
                list.add(new CustomTableBinding(schema, table, aliasRaw, aliasLogical, false));
                expectingTable = false;
                continue;
            }
            i++;
        }
        return list;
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

    private static List<SqlToken> tokenizeSql(String sql) {
        List<SqlToken> out = new ArrayList<SqlToken>();
        int len = sql.length();
        int i = 0;
        int depth = 0;
        while (i < len) {
            char c = sql.charAt(i);
            if (Character.isWhitespace(c)) {
                i++;
                continue;
            }
            // Line comment --
            if (c == '-' && i + 1 < len && sql.charAt(i + 1) == '-') {
                i += 2;
                while (i < len && sql.charAt(i) != '\n' && sql.charAt(i) != '\r') i++;
                continue;
            }
            // Block comment /* ... */
            if (c == '/' && i + 1 < len && sql.charAt(i + 1) == '*') {
                i += 2;
                while (i + 1 < len && !(sql.charAt(i) == '*' && sql.charAt(i + 1) == '/')) i++;
                i = Math.min(len, i + 2);
                continue;
            }
            // Single-quoted string literal
            if (c == '\'') {
                int start = i++;
                while (i < len) {
                    if (sql.charAt(i) == '\'') {
                        if (i + 1 < len && sql.charAt(i + 1) == '\'') {
                            i += 2;
                            continue;
                        }
                        i++;
                        break;
                    }
                    i++;
                }
                out.add(new SqlToken(sql.substring(start, i), start, i, depth, true, false));
                continue;
            }
            // Double-quoted or backtick identifier
            if (c == '"' || c == '`') {
                char q = c;
                int start = i++;
                while (i < len) {
                    if (sql.charAt(i) == q) {
                        if (i + 1 < len && sql.charAt(i + 1) == q) {
                            i += 2;
                            continue;
                        }
                        i++;
                        break;
                    }
                    i++;
                }
                out.add(new SqlToken(sql.substring(start, i), start, i, depth, true, false));
                continue;
            }
            if (c == '(') {
                out.add(new SqlToken("(", i, i + 1, depth, false, true));
                depth++;
                i++;
                continue;
            }
            if (c == ')') {
                depth = Math.max(0, depth - 1);
                out.add(new SqlToken(")", i, i + 1, depth, false, true));
                i++;
                continue;
            }
            if (c == ',' || c == '.' || c == '*') {
                out.add(new SqlToken(String.valueOf(c), i, i + 1, depth, false, true));
                i++;
                continue;
            }
            if (c == '|' && i + 1 < len && sql.charAt(i + 1) == '|') {
                out.add(new SqlToken("||", i, i + 2, depth, false, true));
                i += 2;
                continue;
            }
            if (Character.isLetter(c) || c == '_' || Character.isDigit(c) || c == '$') {
                int start = i++;
                while (i < len && (Character.isLetterOrDigit(sql.charAt(i)) || sql.charAt(i) == '_' || sql.charAt(i) == '$')) {
                    i++;
                }
                out.add(new SqlToken(sql.substring(start, i), start, i, depth, false, false));
                continue;
            }
            out.add(new SqlToken(String.valueOf(c), i, i + 1, depth, false, true));
            i++;
        }
        return out;
    }

    private static ColumnMeta findCol(TableMeta tm, String colName) {
        ColumnMeta found = findColOrNull(tm, colName);
        if (found != null) {
            return found;
        }
        ColumnMeta fallback = new ColumnMeta();
        fallback.setName(colName);
        return fallback;
    }
}
