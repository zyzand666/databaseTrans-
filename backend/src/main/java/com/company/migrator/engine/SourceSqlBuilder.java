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
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
    private static final Pattern SAFE_ALIAS_PATTERN = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]{0,30}$");
    private static final Pattern SAFE_SCHEMA_PATTERN = Pattern.compile("^[A-Za-z_][A-Za-z0-9_$]{0,63}$");
    private static final Pattern FORBIDDEN_SQL = Pattern.compile(
            "(?is)\\b(INSERT|UPDATE|DELETE|DROP|ALTER|TRUNCATE|GRANT|REVOKE|MERGE|EXEC|EXECUTE|CALL|CREATE|COPY|DO|PREPARE)\\b"
            + "|\\bFOR\\s+UPDATE\\b"
            + "|\\bINTO\\s+(?:OUTFILE|DUMPFILE)\\b"
            + "|\\bSELECT\\b[\\s\\S]*?\\bINTO\\b");

    public static class CompiledSourceSql {
        private final String sql;
        private final List<String> columnAliases;
        private final List<ColumnMeta> columnMetas;
        private final List<String> pkColumnAliases;
        private final Map<String, String> physicalAliasMap;

        public CompiledSourceSql(String sql, List<String> columnAliases,
                                 List<ColumnMeta> columnMetas, List<String> pkColumnAliases) {
            this(sql, columnAliases, columnMetas, pkColumnAliases, Collections.<String, String>emptyMap());
        }

        public CompiledSourceSql(String sql, List<String> columnAliases,
                                 List<ColumnMeta> columnMetas, List<String> pkColumnAliases,
                                 Map<String, String> physicalAliasMap) {
            this.sql = sql;
            this.columnAliases = columnAliases;
            this.columnMetas = columnMetas;
            this.pkColumnAliases = pkColumnAliases;
            this.physicalAliasMap = physicalAliasMap != null
                    ? Collections.unmodifiableMap(new LinkedHashMap<String, String>(physicalAliasMap))
                    : Collections.<String, String>emptyMap();
        }

        public String getSql() { return sql; }
        public List<String> getColumnAliases() { return columnAliases; }
        public List<ColumnMeta> getColumnMetas() { return columnMetas; }
        public List<String> getPkColumnAliases() { return pkColumnAliases; }
        public Map<String, String> getPhysicalAliasMap() { return physicalAliasMap; }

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
        return buildInternal(source, null, defaultSchema, conn, inspector, quoter, null, false);
    }

    public static CompiledSourceSql build(MappingJobDsl dsl, String defaultSchema,
                                          Connection conn, MetadataInspector inspector, SqlQuoter quoter,
                                          TransformEngine transformEngine, boolean enableColumnPruning) throws SQLException {
        if (dsl == null || dsl.getSource() == null) {
            throw new BizException(ErrorCode.DSL_INVALID, "dsl.source is required");
        }
        return buildInternal(dsl.getSource(), dsl, defaultSchema, conn, inspector, quoter, transformEngine, enableColumnPruning);
    }

    private static CompiledSourceSql buildInternal(MappingJobDsl.SourceSpec source, MappingJobDsl dsl,
                                                   String defaultSchema, Connection conn,
                                                   MetadataInspector inspector, SqlQuoter quoter,
                                                   TransformEngine transformEngine, boolean enableColumnPruning) throws SQLException {
        String mode = source.getMode() != null ? source.getMode().toUpperCase() : "SINGLE";
        if ("CUSTOM_SQL".equals(mode)) {
            String custom = source.getCustomSql();
            if (custom == null || custom.trim().isEmpty()) {
                throw new BizException(ErrorCode.DSL_INVALID, "CUSTOM_SQL mode requires source.customSql");
            }
            validateReadOnlySql(custom, "CUSTOM_SQL", "CUSTOM_SQL must be a single read-only SELECT statement");
            applySessionSchema(conn, null, defaultSchema);
            return new CompiledSourceSql(custom.trim(), new ArrayList<String>(), new ArrayList<ColumnMeta>(), new ArrayList<String>());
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
                if (u.getWhereClause() != null && !u.getWhereClause().trim().isEmpty()) {
                    validateReadOnlyFragment(u.getWhereClause(), "unionSources[].whereClause");
                    sb.append(" WHERE ").append(u.getWhereClause().trim());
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
                validatedJoinAliases.add(jAlias);
                knownAliases.add(jAlias.toLowerCase());
            }
        }

        ColumnPruningPlan pruning = (enableColumnPruning && dsl != null && dsl.getTargets() != null && !dsl.getTargets().isEmpty())
                ? analyzeRequiredColumns(dsl, knownAliases, transformEngine) : null;
        Set<String> explicitBasePks = new HashSet<String>();
        if (base.getPkColumns() != null) {
            for (String pk : base.getPkColumns()) {
                if (pk != null && !pk.trim().isEmpty()) {
                    explicitBasePks.add(pk.trim().toLowerCase());
                }
            }
        }

        StringBuilder selectCols = new StringBuilder();
        List<String> aliases = new ArrayList<String>();
        List<ColumnMeta> metas = new ArrayList<ColumnMeta>();
        List<String> pkAliases = new ArrayList<String>();
        Map<String, String> physicalAliasMap = new LinkedHashMap<String, String>();
        int totalCandidateCols = baseMeta.getColumns().size();

        for (ColumnMeta cm : baseMeta.getColumns()) {
            boolean isPk = cm.isPrimaryKey() || explicitBasePks.contains(cm.getName().toLowerCase());
            if (pruning != null && !isPk && !pruning.isRequired(baseAlias, cm.getName())) {
                continue;
            }
            if (selectCols.length() > 0) selectCols.append(", ");
            String aliasCol = baseAlias + "." + cm.getName();
            String physicalAlias = resolveProjectionPhysicalAlias(aliasCol, aliases.size(), oracleSource);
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
                totalCandidateCols += jMeta.getColumns().size();
                for (ColumnMeta cm : jMeta.getColumns()) {
                    if (pruning != null && !pruning.isRequired(jAlias, cm.getName())) {
                        continue;
                    }
                    if (selectCols.length() > 0) selectCols.append(", ");
                    String aliasCol = jAlias + "." + cm.getName();
                    String physicalAlias = resolveProjectionPhysicalAlias(aliasCol, aliases.size(), oracleSource);
                    selectCols.append(jAlias).append(".").append(quoter.quoteIdentifier(cm.getName()))
                            .append(" AS ").append(quoter.quoteIdentifier(physicalAlias));
                    aliases.add(aliasCol);
                    physicalAliasMap.put(aliasCol, physicalAlias);
                    metas.add(cm);
                }
                String joinKw = "LEFT JOIN";
                if ("INNER_JOIN".equalsIgnoreCase(j.getType())) joinKw = "INNER JOIN";
                else if ("RIGHT_JOIN".equalsIgnoreCase(j.getType())) joinKw = "RIGHT JOIN";
                validateReadOnlyFragment(j.getOn(), "joins[].on");
                fromClause.append(" ").append(joinKw).append(" ")
                        .append(quoter.qualifyTable(jSchema, j.getTable())).append(" ").append(jAlias)
                        .append(" ON ").append(j.getOn());
            }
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
            String physicalAlias = resolveProjectionPhysicalAlias(aliasCol, aliases.size(), oracleSource);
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

        StringBuilder sql = new StringBuilder("SELECT ").append(selectCols).append(fromClause);
        if (source.getWhereClause() != null && !source.getWhereClause().trim().isEmpty()) {
            validateReadOnlyFragment(source.getWhereClause(), "source.whereClause");
            sql.append(" WHERE ").append(source.getWhereClause().trim());
        }
        return new CompiledSourceSql(sql.toString(), aliases, metas, pkAliases, physicalAliasMap);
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
            if (ts.getFieldMappings() != null) {
                for (MappingJobDsl.FieldMappingSpec fm : ts.getFieldMappings()) {
                    if (fm == null) {
                        continue;
                    }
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
            if (u.getWhereClause() != null && !u.getWhereClause().trim().isEmpty()) {
                validateReadOnlyFragment(u.getWhereClause(), "unionSources[].whereClause");
                sb.append(" WHERE ").append(u.getWhereClause().trim());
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
        if (logicalAlias == null) {
            return "c_" + colIndex;
        }
        // Only shorten when the identifier exceeds the 30-byte Oracle 11g hard limit
        if (logicalAlias.getBytes(StandardCharsets.UTF_8).length > MAX_SAFE_ALIAS_BYTES) {
            return "c_" + colIndex;
        }
        return logicalAlias;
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
        validateReadOnlySql(fragment, fieldName,
                fieldName + " must be a read-only SQL expression without semicolons or DDL/DML keywords");
    }

    private static void validateReadOnlySql(String sql, String fieldName, String errorMsg) {
        if (sql == null || sql.trim().isEmpty()) {
            return;
        }
        String stripped = stripSqlLiteralsAndComments(sql, fieldName);
        if (stripped.contains(";") || FORBIDDEN_SQL.matcher(stripped).find()) {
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
                throw new BizException(ErrorCode.DSL_INVALID,
                        fieldName + " does not allow '#' line comment syntax");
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
                while (i < len && sql.charAt(i) != '\n') {
                    i++;
                }
                out.append(' ');
                continue;
            }
            if (c == '/' && i + 1 < len && sql.charAt(i + 1) == '*') {
                if (i + 2 < len && sql.charAt(i + 2) == '!') {
                    throw new BizException(ErrorCode.DSL_INVALID,
                            fieldName + " does not allow MySQL conditional comments (/*! ... */)");
                }
                i += 2;
                boolean closed = false;
                while (i + 1 < len) {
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
        String raw = ex != null && ex.getMessage() != null ? ex.getMessage().trim() : "未知 SQL 执行异常";
        String lower = raw.toLowerCase();
        if (lower.contains("ora-00918")
                || lower.contains("column ambiguously defined")
                || lower.contains("未明确定义列")
                || lower.contains("specified more than once")
                || lower.contains("duplicate column")) {
            return raw + "（提示：自定义 SQL 输出存在重名列，如多表 JOIN 使用 SELECT * 导致同名字段冲突；请显式指定列名并为重名列起不同 AS 别名，例如 SELECT fs.*, fb.COL_X AS FB_COL_X ...）";
        }
        if (lower.contains("ora-00942") || lower.contains("表或视图不存在") || lower.contains("table or view does not exist")) {
            String sc = (sourceSchema != null && !sourceSchema.trim().isEmpty()) ? sourceSchema.trim() : "默认 Schema";
            return raw + "（提示：系统已自动按项目来源 Schema「" + sc + "」解析无前缀表名；请确认表名拼写、登录账号对该表的查询权限，跨 Schema 表请显式写 SCHEMA.表名）";
        }
        return raw;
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
