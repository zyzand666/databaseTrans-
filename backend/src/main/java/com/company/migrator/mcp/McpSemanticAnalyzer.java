package com.company.migrator.mcp;

import com.company.migrator.common.BizException;
import com.company.migrator.datasource.DynamicDataSourceManager;
import com.company.migrator.dto.TableSequenceConfig;
import com.company.migrator.dto.dsl.MappingJobDsl;
import com.company.migrator.engine.PostSqlExecutor;
import com.company.migrator.engine.SourceSqlBuilder;
import com.company.migrator.engine.TransformEngine;
import com.company.migrator.entity.MigDatasource;
import com.company.migrator.entity.MigProject;
import com.company.migrator.service.DatasourceService;
import com.company.migrator.service.DictService;
import com.company.migrator.service.MappingJobService;
import com.company.migrator.service.MetadataService;
import com.company.migrator.spi.DbDialect;
import com.company.migrator.spi.DialectRegistry;
import com.company.migrator.spi.SqlQuoter;
import com.company.migrator.spi.model.ColumnMeta;
import com.company.migrator.spi.model.TableMeta;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigInteger;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * MCP 语义级静态体检器（Schema-Aware Linter）与只读列值分布画像引擎（Column Profiler）。
 * <p>
 * 专为 128k 上下文大模型服务：
 * <ul>
 *   <li>在落库前基于缓存元数据、字典表与项目 ID 映射域提前拦截 80% 隐性配置缺陷；</li>
 *   <li>通过带采样上限与 10s 超时的只读采样，让 AI 看懂真实枚举值、空值率、最大长度与日期格式。</li>
 * </ul>
 */
@Component
public class McpSemanticAnalyzer {
    private static final int MAX_LINT_WARNINGS = 30;
    private static final int MAX_PROFILE_COLS = 12;
    private static final int MAX_PROFILE_SAMPLE_ROWS = 20_000;
    private static final int PROFILE_QUERY_TIMEOUT_SEC = 10;
    private static final int TOP_VALUES_LIMIT = 10;
    private static final int MAX_VALUE_PREVIEW_LEN = 120;
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private static final Pattern CTX_REF_PATTERN = Pattern.compile("\\$ctx\\.([A-Za-z_][A-Za-z0-9_]*)");
    private static final Pattern ID_LOOKUP_PATTERN = Pattern.compile("idLookup\\s*\\(\\s*['\"]([^'\"]+)['\"]");
    private static final Pattern DICT_FUNC_PATTERN = Pattern.compile("dict\\s*\\(\\s*['\"]([^'\"]+)['\"]");
    private static final Pattern NUMERIC_LITERAL_PATTERN = Pattern.compile("^[+-]?\\d+(?:\\.\\d+)?$");
    private static final BigInteger MAX_TABLE_SEQ_PAD_WIDTH = BigInteger.valueOf(64L);
    private static final Pattern DATE_DASH = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}$");
    private static final Pattern DATE_COMPACT = Pattern.compile("^\\d{8}$");
    private static final Pattern DATE_SLASH = Pattern.compile("^\\d{4}/\\d{2}/\\d{2}$");
    private static final Pattern DATETIME_DASH = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}[ T]\\d{2}:\\d{2}:\\d{2}(\\.\\d+)?$");
    private static final Pattern DATETIME_COMPACT = Pattern.compile("^\\d{14}$");

    private static final Set<String> NULL_SAFE_TRANSFORMS = new HashSet<String>(Arrays.asList(
            "NULL_TO_DEFAULT", "NULL_TO_SPACE", "NULL_TO_ZERO", "NULL_TO_EMPTY"
    ));

    private final MetadataService metadataService;
    private final DictService dictService;
    private final MappingJobService mappingJobService;
    private final DatasourceService datasourceService;
    private final DynamicDataSourceManager dsManager;
    private final DialectRegistry dialectRegistry;

    public McpSemanticAnalyzer(
            MetadataService metadataService,
            DictService dictService,
            MappingJobService mappingJobService,
            DatasourceService datasourceService,
            DynamicDataSourceManager dsManager,
            DialectRegistry dialectRegistry
    ) {
        this.metadataService = metadataService;
        this.dictService = dictService;
        this.mappingJobService = mappingJobService;
        this.datasourceService = datasourceService;
        this.dsManager = dsManager;
        this.dialectRegistry = dialectRegistry;
    }

    /**
     * 安全探测 CUSTOM_SQL 的输出列元数据（只读连接 + wrapLimit(1) + 10s 超时），
     * 供 autoFillRemainingFields 与语义级体检复用。
     */
    public List<ColumnMeta> probeCustomSqlColumns(MigProject project, MappingJobDsl.SourceSpec sourceSpec) throws Exception {
        if (project == null || sourceSpec == null || isBlank(sourceSpec.getCustomSql())) {
            return Collections.emptyList();
        }
        MigDatasource srcDs = datasourceService.getEntityRaw(project.getSourceDsId());
        DbDialect srcDialect = dialectRegistry.get(srcDs.getDbType());
        List<ColumnMeta> cols = new ArrayList<ColumnMeta>();
        try (Connection conn = dsManager.getConnection(srcDs)) {
            SourceSqlBuilder.applySessionSchema(conn, srcDs.getDbType(), project.getSourceSchema());
            boolean origRo = false;
            try { origRo = conn.isReadOnly(); conn.setReadOnly(true); } catch (Throwable ignored) {}
            try {
                SourceSqlBuilder.CompiledSourceSql compiled = SourceSqlBuilder.build(
                        sourceSpec, project.getSourceSchema(), conn,
                        srcDialect.metadataInspector(), srcDialect.sqlQuoter());
                String probeSql = srcDialect.sqlQuoter().wrapLimit(compiled.getSql(), 1);
                try {
                    probeColumnsFromSql(conn, probeSql, compiled, cols);
                } catch (Exception firstEx) {
                    if (SourceSqlBuilder.shouldFallbackUnwrappedCustomSql(firstEx, compiled.getSql())) {
                        cols.clear();
                        probeColumnsFromSql(conn, compiled.getSql(), compiled, cols);
                    } else {
                        throw firstEx;
                    }
                }
            } finally {
                try { conn.setReadOnly(origRo); } catch (Throwable ignored) {}
            }
        }
        return cols;
    }

    private static void probeColumnsFromSql(Connection conn, String sql,
                                            SourceSqlBuilder.CompiledSourceSql compiled,
                                            List<ColumnMeta> cols) throws Exception {
        try (Statement st = conn.createStatement()) {
            try { st.setQueryTimeout(PROFILE_QUERY_TIMEOUT_SEC); } catch (Throwable ignored) {}
            try { st.setMaxRows(1); } catch (Throwable ignored) {}
            try { st.setFetchSize(1); } catch (Throwable ignored) {}
            try (ResultSet rs = st.executeQuery(sql)) {
                ResultSetMetaData rsmd = rs.getMetaData();
                int count = rsmd.getColumnCount();
                List<String> uniqueLabels = SourceSqlBuilder.extractUniqueColumnLabels(rsmd, compiled.getColumnAliases());
                for (int i = 1; i <= count; i++) {
                    String label = uniqueLabels.get(i - 1);
                    if (isBlank(label)) continue;
                    ColumnMeta cm = new ColumnMeta();
                    cm.setName(label.trim());
                    cm.setNativeType(rsmd.getColumnTypeName(i));
                    cm.setCanonicalType(mapJdbcToCanonical(rsmd.getColumnType(i)));
                    int prec = rsmd.getPrecision(i);
                    int disp = rsmd.getColumnDisplaySize(i);
                    cm.setLength(prec > 0 ? prec : Math.max(0, disp));
                    cm.setPrecision(Math.max(0, prec));
                    cm.setScale(Math.max(0, rsmd.getScale(i)));
                    cm.setNullable(rsmd.isNullable(i) != ResultSetMetaData.columnNoNulls);
                    if (i <= compiled.getColumnMetas().size() && compiled.getColumnMetas().get(i - 1) != null
                            && !isBlank(compiled.getColumnMetas().get(i - 1).getComment())) {
                        cm.setComment(compiled.getColumnMetas().get(i - 1).getComment());
                    }
                    cols.add(cm);
                }
            }
        }
    }

    private static com.company.migrator.spi.model.CanonicalType mapJdbcToCanonical(int jdbcType) {
        switch (jdbcType) {
            case Types.BIGINT:
            case Types.INTEGER:
            case Types.SMALLINT:
            case Types.TINYINT:
            case Types.NUMERIC:
            case Types.DECIMAL:
            case Types.FLOAT:
            case Types.DOUBLE:
            case Types.REAL:
                return com.company.migrator.spi.model.CanonicalType.DECIMAL;
            case Types.DATE:
                return com.company.migrator.spi.model.CanonicalType.DATE;
            case Types.TIME:
            case Types.TIMESTAMP:
            case Types.TIMESTAMP_WITH_TIMEZONE:
                return com.company.migrator.spi.model.CanonicalType.TIMESTAMP;
            case Types.BOOLEAN:
            case Types.BIT:
                return com.company.migrator.spi.model.CanonicalType.BOOLEAN;
            case Types.BINARY:
            case Types.VARBINARY:
            case Types.LONGVARBINARY:
            case Types.BLOB:
                return com.company.migrator.spi.model.CanonicalType.BLOB;
            case Types.CLOB:
            case Types.NCLOB:
            case Types.LONGVARCHAR:
            case Types.LONGNVARCHAR:
                return com.company.migrator.spi.model.CanonicalType.TEXT;
            default:
                return com.company.migrator.spi.model.CanonicalType.STRING;
        }
    }

    /** 检测 DSL 中勾选了高危 preCleanMode=TRUNCATE 的目标表列表。 */
    public List<String> detectTruncateTargets(MappingJobDsl dsl) {
        if (dsl == null || dsl.getTargets() == null) {
            return Collections.emptyList();
        }
        List<String> hits = new ArrayList<String>();
        for (MappingJobDsl.TargetTableSpec t : dsl.getTargets()) {
            if (t != null && t.getWriteStrategy() != null
                    && "TRUNCATE".equalsIgnoreCase(safeStr(t.getWriteStrategy().getPreCleanMode()))) {
                hits.add(!isBlank(t.getTable()) ? t.getTable().trim() : safeStr(t.getTargetId()));
            }
        }
        return hits;
    }

    /**
     * 批量体检场景下的项目级只读预加载上下文（线程安全，供并发 lintDsl 复用，避免重复查询字典表/ID 映射域/解析序列表配置）。
     */
    public static final class PreloadedLintContext {
        private final Set<String> availableDictCodesUpper;
        private final Set<String> availableIdDomainsUpper;
        private final TableSequenceConfig tableSeqCfg;

        public PreloadedLintContext(Set<String> availableDictCodesUpper,
                                    Set<String> availableIdDomainsUpper,
                                    TableSequenceConfig tableSeqCfg) {
            this.availableDictCodesUpper = availableDictCodesUpper != null
                    ? Collections.unmodifiableSet(new HashSet<String>(availableDictCodesUpper))
                    : null;
            this.availableIdDomainsUpper = availableIdDomainsUpper != null
                    ? Collections.unmodifiableSet(new HashSet<String>(availableIdDomainsUpper))
                    : null;
            this.tableSeqCfg = tableSeqCfg;
        }

        public Set<String> getAvailableDictCodesUpper() {
            return availableDictCodesUpper;
        }

        public Set<String> getAvailableIdDomainsUpper() {
            return availableIdDomainsUpper;
        }

        public TableSequenceConfig getTableSeqCfg() {
            return tableSeqCfg;
        }
    }

    /**
     * 基于缓存元数据、字典表与项目 ID 映射域执行 Schema-Aware 静态语义体检（零额外重查询）。
     */
    public Map<String, Object> lintDsl(MigProject project, MappingJobDsl dsl) {
        return lintDsl(project, dsl, null);
    }

    /**
     * 支持复用预加载上下文（字典码表、ID 映射域、业务序列表配置）的静态语义体检，线程安全，适合并发批量体检。
     */
    public Map<String, Object> lintDsl(MigProject project, MappingJobDsl dsl, PreloadedLintContext preloaded) {
        Map<String, Object> report = new LinkedHashMap<String, Object>();
        List<String> allWarnings = new ArrayList<String>();
        List<String> missingTargetTables = new ArrayList<String>();
        if (project == null || dsl == null) {
            report.put("warningCount", Integer.valueOf(0));
            report.put("totalWarningCount", Integer.valueOf(0));
            report.put("truncated", Boolean.FALSE);
            report.put("warnings", allWarnings);
            return report;
        }
        List<String> warnings = allWarnings;

        String srcMode = dsl.getSource() != null && !isBlank(dsl.getSource().getMode())
                ? dsl.getSource().getMode().trim().toUpperCase(Locale.ROOT) : "SINGLE";

        // 1. 收集源表列元数据
        Map<String, ColumnMeta> srcColByQualifiedLower = new LinkedHashMap<String, ColumnMeta>();
        Map<String, String> bareColToQualified = new HashMap<String, String>();
        Set<String> unionOutputColsLower = new HashSet<String>();
        collectSourceMetadata(project, dsl, srcMode, srcColByQualifiedLower, bareColToQualified, unionOutputColsLower, warnings);

        // 2. 收集项目/全局字典与项目 ID 映射域（优先复用预加载只读集合，零重复查库）
        Set<String> availableDictCodesUpper;
        if (preloaded != null && preloaded.getAvailableDictCodesUpper() != null) {
            availableDictCodesUpper = preloaded.getAvailableDictCodesUpper();
        } else {
            Set<String> loadedDicts = new HashSet<String>();
            try {
                loadedDicts.addAll(dictService.listDictCodesUpper(project.getId()));
            } catch (Exception ignored) {
            }
            availableDictCodesUpper = loadedDicts;
        }

        Set<String> availableIdDomainsUpper;
        if (preloaded != null && preloaded.getAvailableIdDomainsUpper() != null) {
            Set<String> baseDomains = preloaded.getAvailableIdDomainsUpper();
            if (dsl.getIdMappingOutput() != null && dsl.getIdMappingOutput().isEnabled()
                    && !isBlank(dsl.getIdMappingOutput().getDomain())) {
                String ownDom = dsl.getIdMappingOutput().getDomain().trim().toUpperCase(Locale.ROOT);
                if (baseDomains.contains(ownDom)) {
                    availableIdDomainsUpper = baseDomains;
                } else {
                    Set<String> extended = new HashSet<String>(baseDomains);
                    extended.add(ownDom);
                    availableIdDomainsUpper = extended;
                }
            } else {
                availableIdDomainsUpper = baseDomains;
            }
        } else {
            Set<String> loadedDomains = new HashSet<String>();
            try {
                for (String dom : mappingJobService.listIdMappingDomains(project.getId())) {
                    if (!isBlank(dom)) loadedDomains.add(dom.trim().toUpperCase(Locale.ROOT));
                }
            } catch (Exception ignored) {
            }
            if (dsl.getIdMappingOutput() != null && dsl.getIdMappingOutput().isEnabled()
                    && !isBlank(dsl.getIdMappingOutput().getDomain())) {
                loadedDomains.add(dsl.getIdMappingOutput().getDomain().trim().toUpperCase(Locale.ROOT));
            }
            availableIdDomainsUpper = loadedDomains;
        }

        // 2.5 解析项目业务序列表配置（供 tableSeq(...) 静态校验，优先复用预加载解析结果）
        TableSequenceConfig tableSeqCfg = preloaded != null
                ? preloaded.getTableSeqCfg()
                : TableSequenceConfig.fromGlobalConfigJson(project.getGlobalConfigJson(), OBJECT_MAPPER);
        boolean tableSeqReady = isTableSeqConfiguredAndEnabled(tableSeqCfg);

        // 3. 收集已声明的 $ctx 变量
        Set<String> declaredCtxVars = new HashSet<String>();
        if (dsl.getContextVars() != null) {
            for (MappingJobDsl.ContextVarSpec cv : dsl.getContextVars()) {
                if (cv != null && !isBlank(cv.getName())) {
                    declaredCtxVars.add(cv.getName().trim().toLowerCase(Locale.ROOT));
                }
            }
        }
        if (dsl.getContextVars() != null) {
            for (MappingJobDsl.ContextVarSpec cv : dsl.getContextVars()) {
                if (cv != null && !isBlank(cv.getExpr())) {
                    checkExprReferences("contextVars.$ctx." + cv.getName(), cv.getExpr(),
                            declaredCtxVars, availableDictCodesUpper, availableIdDomainsUpper,
                            tableSeqReady, dsl, warnings);
                }
            }
        }
        if (dsl.getIdMappingOutput() != null && dsl.getIdMappingOutput().isEnabled()) {
            checkExprReferences("idMappingOutput.oldKeyExpr", dsl.getIdMappingOutput().getOldKeyExpr(),
                    declaredCtxVars, availableDictCodesUpper, availableIdDomainsUpper,
                    tableSeqReady, dsl, warnings);
            checkExprReferences("idMappingOutput.newKeyExpr", dsl.getIdMappingOutput().getNewKeyExpr(),
                    declaredCtxVars, availableDictCodesUpper, availableIdDomainsUpper,
                    tableSeqReady, dsl, warnings);
        }

        // 3.5 同表目标字段派生 ($tgt.<COL>) 作用域、缺失列、自引用与循环依赖校验
        TransformEngine.TargetDependencyResult dslTargetDepResult = TransformEngine.validateDslTargetDependencies(dsl);
        if (dslTargetDepResult != null && !dslTargetDepResult.isValid()) {
            for (TransformEngine.TargetDependencyIssue depIssue : dslTargetDepResult.getIssues()) {
                if (depIssue != null && !isBlank(depIssue.getMessage())) {
                    addWarn(warnings, depIssue.getMessage());
                }
            }
        }

        // 4. 批量拉取目标表元数据并逐表体检
        Map<String, TableMeta> targetMetaByKey = loadTargetTableMetas(project, dsl);
        if (dsl.getTargets() != null) {
            for (MappingJobDsl.TargetTableSpec tgt : dsl.getTargets()) {
                if (tgt == null || isBlank(tgt.getTable())) continue;
                String tSchema = !isBlank(tgt.getSchema()) ? tgt.getSchema().trim() : safeStr(project.getTargetSchema());
                String tTable = tgt.getTable().trim();
                TableMeta tm = targetMetaByKey.get(metaKey(tSchema, tTable));

                if (!isBlank(tgt.getRouteCondition())) {
                    checkExprReferences(tTable + ".routeCondition", tgt.getRouteCondition(),
                            declaredCtxVars, availableDictCodesUpper, availableIdDomainsUpper,
                            tableSeqReady, dsl, warnings);
                }

                boolean hasValidTargetCol = false;
                if (tgt.getFieldMappings() != null) {
                    for (int fIdx = 0; fIdx < tgt.getFieldMappings().size(); fIdx++) {
                        MappingJobDsl.FieldMappingSpec fm = tgt.getFieldMappings().get(fIdx);
                        if (fm == null) continue;
                        if (!MappingJobDsl.hasTargetCol(fm)) {
                            if (!isBlank(fm.getExpr())) {
                                checkLookupCallsInExpr(tTable + ".placeholder#" + (fIdx + 1), fm.getExpr(), warnings);
                                checkTableSeqCallsInExpr(tTable + ".placeholder#" + (fIdx + 1), fm.getExpr(), tableSeqReady, warnings);
                            }
                            continue;
                        }
                        hasValidTargetCol = true;
                    }
                }
                if (!hasValidTargetCol) {
                    addWarn(warnings, "目标表 [" + tTable + "] 缺失有效字段映射（TARGET_NO_VALID_MAPPINGS）：至少需要配置 1 条已指定目标列的有效字段映射");
                }

                if (tm == null || tm.getColumns() == null || tm.getColumns().isEmpty()) {
                    missingTargetTables.add(tTable);
                    addWarn(warnings, "目标表 [" + tTable + "] 在目标库中不存在（或无可用列），请先用 previewDdl 生成建表 SQL 或核对表名");
                    if (tgt.getFieldMappings() != null) {
                        for (MappingJobDsl.FieldMappingSpec fm : tgt.getFieldMappings()) {
                            if (!MappingJobDsl.hasTargetCol(fm)) continue;
                            String tColRaw = fm.getTargetCol().trim();
                            String fMode = !isBlank(fm.getMode()) ? fm.getMode().trim().toUpperCase(Locale.ROOT) : "DIRECT";
                            if ("EXPR".equals(fMode) && !isBlank(fm.getExpr())) {
                                checkExprReferences(tTable + "." + tColRaw, fm.getExpr(),
                                        declaredCtxVars, availableDictCodesUpper, availableIdDomainsUpper,
                                        tableSeqReady, dsl, warnings);
                            } else if (!isBlank(fm.getExpr())) {
                                checkLookupCallsInExpr(tTable + "." + tColRaw, fm.getExpr(), warnings);
                                checkTableSeqCallsInExpr(tTable + "." + tColRaw, fm.getExpr(), tableSeqReady, warnings);
                            }
                        }
                    }
                    continue;
                }

                Map<String, ColumnMeta> tgtColsLower = new LinkedHashMap<String, ColumnMeta>();
                for (ColumnMeta cm : tm.getColumns()) {
                    if (cm != null && !isBlank(cm.getName())) {
                        tgtColsLower.put(cm.getName().trim().toLowerCase(Locale.ROOT), cm);
                    }
                }

                Set<String> mappedTgtColsLower = new HashSet<String>();
                boolean allocAutoInc = tgt.getPkStrategy() != null
                        && "ALLOC_AUTO_INC".equalsIgnoreCase(safeStr(tgt.getPkStrategy().getMode()));

                if (tgt.getFieldMappings() != null) {
                    for (MappingJobDsl.FieldMappingSpec fm : tgt.getFieldMappings()) {
                        if (fm == null || isBlank(fm.getTargetCol())) continue;
                        String tColRaw = fm.getTargetCol().trim();
                        String tColLow = tColRaw.toLowerCase(Locale.ROOT);
                        mappedTgtColsLower.add(tColLow);

                        ColumnMeta tgtMeta = tgtColsLower.get(tColLow);
                        if (tgtMeta == null) {
                            addWarn(warnings, "目标表 [" + tTable + "] 中不存在列 [" + tColRaw + "]，请核对大小写或真实表结构");
                        }

                        String fMode = !isBlank(fm.getMode()) ? fm.getMode().trim().toUpperCase(Locale.ROOT) : "DIRECT";
                        if ("DIRECT".equals(fMode) || "TRANSFORM".equals(fMode) || "DICT".equals(fMode)) {
                            String sColRaw = safeStr(fm.getSourceCol());
                            ColumnMeta srcMeta = checkAndResolveSourceCol(
                                    tTable, tColRaw, sColRaw, srcMode,
                                    srcColByQualifiedLower, bareColToQualified, unionOutputColsLower, warnings);
                            if (srcMeta != null && tgtMeta != null) {
                                // 非空约束检查
                                if (!tgtMeta.isNullable() && !tgtMeta.isPrimaryKey() && srcMeta.isNullable()
                                        && !hasNullSafeTransform(fm.getTransforms()) && isBlank(fm.getDefaultVal())) {
                                    addWarn(warnings, "目标列 [" + tTable + "." + tColRaw
                                            + "] 为 NOT NULL 但源列 [" + sColRaw + "] 允许为空，建议添加 transforms=[\"NULL_TO_DEFAULT\"]");
                                }
                                // 字符长度截断风险检查
                                if (!"TRUNCATE".equalsIgnoreCase(safeStr(fm.getOnExceedLen()))
                                        && srcMeta.getLength() > 0 && tgtMeta.getLength() > 0) {
                                    boolean isCharLike = isCharType(srcMeta) && isCharType(tgtMeta);
                                    if (isCharLike) {
                                        int effectiveSrcLen = "B".equalsIgnoreCase(srcMeta.getCharUsed())
                                                ? (int) Math.ceil(srcMeta.getLength() * 1.5)
                                                : srcMeta.getLength();
                                        if (srcMeta.getLength() > tgtMeta.getLength()) {
                                            addWarn(warnings, "长度超限风险：源列 [" + sColRaw + "(" + srcMeta.getLength()
                                                    + ")] > 目标列 [" + tTable + "." + tColRaw + "(" + tgtMeta.getLength()
                                                    + ")] 且 onExceedLen=ERROR，建议确认是否改为 TRUNCATE 或扩宽目标列");
                                        } else if (effectiveSrcLen > tgtMeta.getLength() && "B".equalsIgnoreCase(srcMeta.getCharUsed())) {
                                            addWarn(warnings, "UTF-8 字节膨胀风险：源列 [" + sColRaw + "(" + srcMeta.getLength()
                                                    + " BYTE)] 迁至目标列 [" + tTable + "." + tColRaw + "(" + tgtMeta.getLength()
                                                    + ")] 可能超长，建议关注或配 onExceedLen=TRUNCATE");
                                        }
                                    }
                                }
                            }
                        }

                        if ("DICT".equals(fMode) && !isBlank(fm.getDictCode())) {
                            if (!availableDictCodesUpper.isEmpty()
                                    && !availableDictCodesUpper.contains(fm.getDictCode().trim().toUpperCase(Locale.ROOT))) {
                                addWarn(warnings, "目标列 [" + tTable + "." + tColRaw + "] 引用了不存在的字典码表 ["
                                        + fm.getDictCode() + "]，请先用 mig_upsert_dict 创建");
                            }
                        }

                        if ("EXPR".equals(fMode) && !isBlank(fm.getExpr())) {
                            checkExprReferences(tTable + "." + tColRaw, fm.getExpr(),
                                    declaredCtxVars, availableDictCodesUpper, availableIdDomainsUpper,
                                    tableSeqReady, dsl, warnings);
                        } else if (!isBlank(fm.getExpr())) {
                            checkLookupCallsInExpr(tTable + "." + tColRaw, fm.getExpr(), warnings);
                            checkTableSeqCallsInExpr(tTable + "." + tColRaw, fm.getExpr(), tableSeqReady, warnings);
                        }
                    }
                }

                // 检查目标表漏映射的 NOT NULL 必填列
                List<String> unmappedRequired = new ArrayList<String>();
                for (ColumnMeta cm : tm.getColumns()) {
                    if (cm == null || isBlank(cm.getName()) || cm.isNullable()) continue;
                    if (cm.isPrimaryKey() && allocAutoInc) continue;
                    if (!mappedTgtColsLower.contains(cm.getName().trim().toLowerCase(Locale.ROOT))) {
                        unmappedRequired.add(cm.getName());
                    }
                }
                if (!unmappedRequired.isEmpty()) {
                    String preview = unmappedRequired.size() <= 6
                            ? String.join(", ", unmappedRequired)
                            : (String.join(", ", unmappedRequired.subList(0, 6)) + " 等 " + unmappedRequired.size() + " 列");
                    addWarn(warnings, "目标表 [" + tTable + "] 存在未映射的 NOT NULL 必填列: " + preview
                            + "（如无数据库默认值，执行时可能触发非空约束入脏表）");
                }
            }
        }

        List<String> truncates = detectTruncateTargets(dsl);
        if (!truncates.isEmpty()) {
            addWarn(warnings, "高危提醒：配置中包含 preCleanMode=TRUNCATE 的目标表 " + truncates + "，执行迁移时将清空目标表数据");
        }

        // 5. 静态校验所有目标表上启用的迁前/迁后清洗 SQL（错误阻断 + 无 WHERE 告警）
        if (dsl.getTargets() != null) {
            for (MappingJobDsl.TargetTableSpec tgt : dsl.getTargets()) {
                if (tgt == null || tgt.getPostSqls() == null || tgt.getPostSqls().isEmpty()) {
                    continue;
                }
                String tSchema = !isBlank(tgt.getSchema()) ? tgt.getSchema().trim() : safeStr(project.getTargetSchema());
                String tTable = !isBlank(tgt.getTable()) ? tgt.getTable().trim() : safeStr(tgt.getTargetId());
                for (int pIdx = 0; pIdx < tgt.getPostSqls().size(); pIdx++) {
                    MappingJobDsl.PostSqlSpec ps = tgt.getPostSqls().get(pIdx);
                    if (ps == null || !ps.isEnabled()) {
                        continue;
                    }
                    String phaseLabel = "PRE".equals(MappingJobDsl.normalizePostSqlPhase(ps.getPhase()))
                            ? "迁前清洗 SQL" : "迁后清洗 SQL";
                    String stepLabel = !isBlank(ps.getName()) ? ps.getName().trim() : ("#" + (pIdx + 1));
                    PostSqlExecutor.PostSqlValidateResult pvr = PostSqlExecutor.validateStatic(ps.getSql());
                    if (!pvr.isValid()) {
                        addWarn(warnings, "目标表 [" + tTable + "] " + phaseLabel + "「" + stepLabel
                                + "」语法错误/安全校验未通过：" + pvr.getError());
                        continue;
                    }
                    List<String> mergedWarnings = new ArrayList<String>(pvr.getWarnings());
                    try {
                        String rendered = PostSqlExecutor.renderPlaceholders(ps.getSql(), tSchema, tTable, "LINT_BATCH");
                        PostSqlExecutor.PostSqlValidateResult afterRender = PostSqlExecutor.validateStatic(rendered);
                        if (!afterRender.isValid()) {
                            addWarn(warnings, "目标表 [" + tTable + "] " + phaseLabel + "「" + stepLabel
                                    + "」语法错误/占位符渲染后校验未通过：" + afterRender.getError());
                            continue;
                        }
                        for (String w : afterRender.getWarnings()) {
                            if (w != null && !w.isEmpty() && !mergedWarnings.contains(w)) {
                                mergedWarnings.add(w);
                            }
                        }
                    } catch (BizException ex) {
                        addWarn(warnings, "目标表 [" + tTable + "] " + phaseLabel + "「" + stepLabel
                                + "」语法错误/占位符校验未通过：" + ex.getMessage());
                        continue;
                    }
                    for (String w : mergedWarnings) {
                        addWarn(warnings, "目标表 [" + tTable + "] " + phaseLabel + "「" + stepLabel + "」告警：" + w);
                    }
                }
            }
        }

        int totalWarningCount = warnings.size();
        boolean truncated = totalWarningCount > MAX_LINT_WARNINGS;
        List<String> cappedWarnings = truncated
                ? new ArrayList<String>(warnings.subList(0, MAX_LINT_WARNINGS))
                : warnings;
        report.put("warningCount", Integer.valueOf(cappedWarnings.size()));
        report.put("totalWarningCount", Integer.valueOf(totalWarningCount));
        report.put("truncated", Boolean.valueOf(truncated));
        if (!missingTargetTables.isEmpty()) {
            report.put("missingTargetTables", missingTargetTables);
        }
        report.put("warnings", cappedWarnings);
        return report;
    }

    /**
     * 只读采样列值分布画像（带 LIMIT 采样上限 + 10s 查询超时，绝不写库、绝不全表扫大表）。
     */
    public Map<String, Object> profileColumns(
            MigProject project,
            String side,
            String table,
            List<String> requestedColumns,
            int sampleLimit
    ) throws Exception {
        boolean useTarget = "target".equalsIgnoreCase(side);
        Long dsId = useTarget ? project.getTargetDsId() : project.getSourceDsId();
        String schema = useTarget ? project.getTargetSchema() : project.getSourceSchema();
        MigDatasource ds = datasourceService.getEntityRaw(dsId);
        DbDialect dialect = dialectRegistry.get(ds.getDbType());
        SqlQuoter quoter = dialect.sqlQuoter();

        TableMeta tm = metadataService.inspectTable(dsId, schema, table, false);
        if (tm == null || tm.getColumns() == null || tm.getColumns().isEmpty()) {
            throw new McpToolService.McpToolRecoveryException("TABLE_NOT_FOUND",
                    (useTarget ? "目标库" : "源库") + "中未找到表: " + table, null);
        }

        Map<String, ColumnMeta> colMetaMap = new LinkedHashMap<String, ColumnMeta>();
        for (ColumnMeta c : tm.getColumns()) {
            if (c != null && !isBlank(c.getName())) {
                colMetaMap.put(c.getName().trim().toLowerCase(Locale.ROOT), c);
            }
        }

        List<ColumnMeta> targetCols = new ArrayList<ColumnMeta>();
        List<String> missingCols = new ArrayList<String>();
        if (requestedColumns != null && !requestedColumns.isEmpty()) {
            Set<String> seen = new HashSet<String>();
            for (String rc : requestedColumns) {
                if (isBlank(rc)) continue;
                String clean = stripAlias(rc.trim());
                String low = clean.toLowerCase(Locale.ROOT);
                if (!seen.add(low)) continue;
                ColumnMeta cm = colMetaMap.get(low);
                if (cm == null) {
                    missingCols.add(rc.trim());
                } else if (targetCols.size() < MAX_PROFILE_COLS) {
                    targetCols.add(cm);
                }
            }
        } else {
            // 未指定列时，自动挑选前 MAX_PROFILE_COLS 个非大对象列进行画像
            for (ColumnMeta c : tm.getColumns()) {
                if (targetCols.size() >= MAX_PROFILE_COLS) break;
                String nt = safeStr(c.getNativeType()).toUpperCase(Locale.ROOT);
                if (nt.contains("BLOB") || nt.contains("CLOB") || nt.contains("BYTEA") || nt.contains("BINARY")) {
                    continue;
                }
                targetCols.add(c);
            }
        }

        if (targetCols.isEmpty()) {
            throw new McpToolService.McpToolRecoveryException("COLUMN_NOT_FOUND",
                    "未找到可画像的有效列" + (missingCols.isEmpty() ? "" : ("（不存在的列: " + missingCols + "）")), null);
        }

        int safeLimit = Math.max(10, Math.min(sampleLimit, MAX_PROFILE_SAMPLE_ROWS));
        StringBuilder sb = new StringBuilder("SELECT ");
        for (int i = 0; i < targetCols.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(quoter.quoteIdentifier(targetCols.get(i).getName()));
        }
        sb.append(" FROM ").append(quoter.qualifyTable(schema, tm.getTableName()));
        String sql = quoter.wrapLimit(sb.toString(), safeLimit);

        List<ColProfileAcc> accs = new ArrayList<ColProfileAcc>(targetCols.size());
        for (ColumnMeta cm : targetCols) {
            accs.add(new ColProfileAcc(cm));
        }

        int sampledRows = 0;
        try (Connection conn = dsManager.getConnection(ds)) {
            boolean origRo = false;
            try {
                origRo = conn.isReadOnly();
                conn.setReadOnly(true);
            } catch (Throwable ignored) {
            }
            try (Statement st = conn.createStatement()) {
                try { st.setQueryTimeout(PROFILE_QUERY_TIMEOUT_SEC); } catch (Throwable ignored) {}
                try { st.setMaxRows(safeLimit); } catch (Throwable ignored) {}
                try { st.setFetchSize(Math.min(1000, safeLimit)); } catch (Throwable ignored) {}
                try (ResultSet rs = st.executeQuery(sql)) {
                    while (rs.next() && sampledRows < safeLimit) {
                        sampledRows++;
                        for (int i = 0; i < targetCols.size(); i++) {
                            Object val = dialect.typeMapper().readValue(rs, i + 1, targetCols.get(i));
                            accs.get(i).accept(val);
                        }
                    }
                }
            } finally {
                try { conn.setReadOnly(origRo); } catch (Throwable ignored) {}
            }
        }

        List<Map<String, Object>> profiles = new ArrayList<Map<String, Object>>(accs.size());
        for (ColProfileAcc acc : accs) {
            profiles.add(acc.toView(sampledRows));
        }

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("side", useTarget ? "target" : "source");
        out.put("schema", schema);
        out.put("table", tm.getTableName());
        out.put("sampledRows", Integer.valueOf(sampledRows));
        out.put("sampleLimit", Integer.valueOf(safeLimit));
        out.put("profiledColumnCount", Integer.valueOf(profiles.size()));
        if (!missingCols.isEmpty()) {
            out.put("notFoundColumns", missingCols);
        }
        out.put("columns", profiles);
        return out;
    }

    // ==================== 内部辅助 ====================

    private void collectSourceMetadata(
            MigProject project,
            MappingJobDsl dsl,
            String srcMode,
            Map<String, ColumnMeta> srcColByQualifiedLower,
            Map<String, String> bareColToQualified,
            Set<String> unionOutputColsLower,
            List<String> warnings
    ) {
        if (dsl.getSource() == null) return;
        try {
            if ("SINGLE".equals(srcMode) || "JOIN".equals(srcMode)) {
                Map<String, List<String>> tablesBySchema = new LinkedHashMap<String, List<String>>();
                List<AliasTableRef> refs = new ArrayList<AliasTableRef>();
                if (dsl.getSource().getBaseTable() != null && !isBlank(dsl.getSource().getBaseTable().getTable())) {
                    MappingJobDsl.TableRef b = dsl.getSource().getBaseTable();
                    String sc = !isBlank(b.getSchema()) ? b.getSchema().trim() : safeStr(project.getSourceSchema());
                    String al = !isBlank(b.getAlias()) ? b.getAlias().trim() : "t0";
                    refs.add(new AliasTableRef(al, sc, b.getTable().trim()));
                    tablesBySchema.computeIfAbsent(sc, k -> new ArrayList<String>()).add(b.getTable().trim());
                }
                if ("JOIN".equals(srcMode) && dsl.getSource().getJoins() != null) {
                    int idx = 1;
                    for (MappingJobDsl.JoinSpec j : dsl.getSource().getJoins()) {
                        if (j == null || isBlank(j.getTable())) continue;
                        String sc = !isBlank(j.getSchema()) ? j.getSchema().trim() : safeStr(project.getSourceSchema());
                        String al = !isBlank(j.getAlias()) ? j.getAlias().trim() : ("j" + idx);
                        refs.add(new AliasTableRef(al, sc, j.getTable().trim()));
                        tablesBySchema.computeIfAbsent(sc, k -> new ArrayList<String>()).add(j.getTable().trim());
                        idx++;
                    }
                }
                Map<String, TableMeta> metaByKey = new HashMap<String, TableMeta>();
                for (Map.Entry<String, List<String>> e : tablesBySchema.entrySet()) {
                    Map<String, TableMeta> bm = metadataService.inspectTablesBatch(
                            project.getSourceDsId(), e.getKey().isEmpty() ? null : e.getKey(), e.getValue(), false);
                    for (Map.Entry<String, TableMeta> me : bm.entrySet()) {
                        if (me.getKey() != null && me.getValue() != null) {
                            metaByKey.put(metaKey(e.getKey(), me.getKey()), me.getValue());
                        }
                    }
                }
                for (AliasTableRef ref : refs) {
                    TableMeta tm = metaByKey.get(metaKey(ref.schema, ref.table));
                    if (tm == null || tm.getColumns() == null || tm.getColumns().isEmpty()) {
                        addWarn(warnings, "源表 [" + ref.table + "] 在源库中不存在（或无可用列），请核对表名");
                        continue;
                    }
                    for (ColumnMeta cm : tm.getColumns()) {
                        if (cm == null || isBlank(cm.getName())) continue;
                        String qual = ref.alias + "." + cm.getName().trim();
                        srcColByQualifiedLower.put(qual.toLowerCase(Locale.ROOT), cm);
                        String bareLow = cm.getName().trim().toLowerCase(Locale.ROOT);
                        if (!bareColToQualified.containsKey(bareLow)) {
                            bareColToQualified.put(bareLow, qual);
                        }
                    }
                }
            } else if ("UNION".equals(srcMode)) {
                if (dsl.getSource().getUnionColumns() != null && !dsl.getSource().getUnionColumns().isEmpty()) {
                    for (MappingJobDsl.UnionColumnSpec uc : dsl.getSource().getUnionColumns()) {
                        if (uc != null && !isBlank(uc.getOutputAlias())) {
                            unionOutputColsLower.add(uc.getOutputAlias().trim().toLowerCase(Locale.ROOT));
                        }
                    }
                } else if (dsl.getSource().getUnionSources() != null && !dsl.getSource().getUnionSources().isEmpty()) {
                    MappingJobDsl.UnionSourceSpec first = dsl.getSource().getUnionSources().get(0);
                    if (first != null && !isBlank(first.getTable())) {
                        String sc = !isBlank(first.getSchema()) ? first.getSchema().trim() : safeStr(project.getSourceSchema());
                        TableMeta tm = metadataService.inspectTable(project.getSourceDsId(), sc.isEmpty() ? null : sc, first.getTable().trim(), false);
                        if (tm != null && tm.getColumns() != null) {
                            for (ColumnMeta cm : tm.getColumns()) {
                                if (cm != null && !isBlank(cm.getName())) {
                                    unionOutputColsLower.add(cm.getName().trim().toLowerCase(Locale.ROOT));
                                }
                            }
                        }
                    }
                }
            } else if ("CUSTOM_SQL".equals(srcMode) && !isBlank(dsl.getSource().getCustomSql())) {
                try {
                    List<ColumnMeta> probed = probeCustomSqlColumns(project, dsl.getSource());
                    for (ColumnMeta cm : probed) {
                        if (cm != null && !isBlank(cm.getName())) {
                            String low = cm.getName().trim().toLowerCase(Locale.ROOT);
                            unionOutputColsLower.add(low);
                            srcColByQualifiedLower.put(low, cm);
                        }
                    }
                } catch (Exception ex) {
                    String errMsg = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
                    addWarn(warnings, "CUSTOM_SQL 源库探测执行失败，请检查 SQL 语法、表名或方言函数: " + errMsg);
                }
            }
        } catch (Exception ignored) {
        }
    }

    private ColumnMeta checkAndResolveSourceCol(
            String targetTable,
            String targetCol,
            String sourceColRaw,
            String srcMode,
            Map<String, ColumnMeta> srcColByQualifiedLower,
            Map<String, String> bareColToQualified,
            Set<String> unionOutputColsLower,
            List<String> warnings
    ) {
        if (isBlank(sourceColRaw)) return null;
        String low = sourceColRaw.toLowerCase(Locale.ROOT);
        if ("UNION".equals(srcMode) || "CUSTOM_SQL".equals(srcMode)) {
            if (sourceColRaw.contains(".")) {
                addWarn(warnings, "目标列 [" + targetTable + "." + targetCol + "] 的 sourceCol=[" + sourceColRaw
                        + "] 在 " + srcMode + " 模式下不应带表别名前缀，应直接写纯列名/输出别名 [" + stripAlias(sourceColRaw) + "]");
                return srcColByQualifiedLower.get(stripAlias(sourceColRaw).toLowerCase(Locale.ROOT));
            } else if (!unionOutputColsLower.isEmpty() && !unionOutputColsLower.contains(low)) {
                addWarn(warnings, "目标列 [" + targetTable + "." + targetCol + "] 引用的 " + srcMode
                        + " 输出列 [" + sourceColRaw + "] 不存在（可用输出列: " + previewColSet(unionOutputColsLower) + "）");
                return null;
            }
            return srcColByQualifiedLower.get(low);
        }
        if ("SINGLE".equals(srcMode) || "JOIN".equals(srcMode)) {
            if (srcColByQualifiedLower.isEmpty()) return null;
            ColumnMeta found = srcColByQualifiedLower.get(low);
            if (found != null) return found;
            if (!sourceColRaw.contains(".")) {
                String suggested = bareColToQualified.get(low);
                if (suggested != null) {
                    addWarn(warnings, "目标列 [" + targetTable + "." + targetCol + "] 的 sourceCol=[" + sourceColRaw
                            + "] 缺少表别名前缀，建议写为 [" + suggested + "]");
                    return srcColByQualifiedLower.get(suggested.toLowerCase(Locale.ROOT));
                }
            }
            addWarn(warnings, "目标列 [" + targetTable + "." + targetCol + "] 引用的源列 [" + sourceColRaw + "] 在源表结构中不存在");
        }
        return null;
    }

    private void checkExprReferences(
            String location,
            String expr,
            Set<String> declaredCtxVars,
            Set<String> availableDictCodesUpper,
            Set<String> availableIdDomainsUpper,
            boolean tableSeqReady,
            MappingJobDsl dsl,
            List<String> warnings
    ) {
        if (isBlank(expr)) return;
        checkLookupCallsInExpr(location, expr, warnings);
        checkTableSeqCallsInExpr(location, expr, tableSeqReady, warnings);
        Matcher ctxM = CTX_REF_PATTERN.matcher(expr);
        while (ctxM.find()) {
            String varName = ctxM.group(1);
            if (!declaredCtxVars.contains(varName.toLowerCase(Locale.ROOT))) {
                addWarn(warnings, "[" + location + "] 引用了未在 contextVars 中声明的临时变量 $ctx." + varName);
            }
        }
        Matcher dictM = DICT_FUNC_PATTERN.matcher(expr);
        while (dictM.find()) {
            String code = dictM.group(1);
            if (!availableDictCodesUpper.isEmpty() && !availableDictCodesUpper.contains(code.trim().toUpperCase(Locale.ROOT))) {
                addWarn(warnings, "[" + location + "] dict('" + code + "', ...) 引用的字典码表不存在，请先创建");
            }
        }
        Matcher idM = ID_LOOKUP_PATTERN.matcher(expr);
        while (idM.find()) {
            String dom = idM.group(1);
            if (!availableIdDomainsUpper.contains(dom.trim().toUpperCase(Locale.ROOT))) {
                addWarn(warnings, "[" + location + "] idLookup('" + dom + "', ...) 引用的映射域在项目中尚未定义（请先在父任务开启 idMappingOutput）");
            }
            if (dsl.getDependsOn() == null || dsl.getDependsOn().isEmpty()) {
                addWarn(warnings, "[" + location + "] 使用了 idLookup('" + dom + "', ...) 但任务未配置 dependsOn 前置父任务，执行时可能查不到新旧主键映射");
            }
        }
    }

    private static boolean isTableSeqConfiguredAndEnabled(TableSequenceConfig cfg) {
        return cfg != null && cfg.isEnabled()
                && !isBlank(cfg.getTableName())
                && !isBlank(cfg.getCodeColumn())
                && !isBlank(cfg.getValueColumn());
    }

    private void checkTableSeqCallsInExpr(String location, String expr, boolean tableSeqReady, List<String> warnings) {
        if (isBlank(expr) || !expr.contains("tableSeq")) {
            return;
        }
        int len = expr.length();
        boolean inSingle = false;
        boolean inDouble = false;
        boolean foundAnyCall = false;
        final String fnName = "tableSeq";
        final int fnLen = fnName.length();

        for (int i = 0; i < len; i++) {
            char ch = expr.charAt(i);
            if (inSingle) {
                if (ch == '\\' && i + 1 < len) {
                    i++;
                } else if (ch == '\'') {
                    inSingle = false;
                }
                continue;
            }
            if (inDouble) {
                if (ch == '\\' && i + 1 < len) {
                    i++;
                } else if (ch == '"') {
                    inDouble = false;
                }
                continue;
            }
            if (ch == '\'') {
                inSingle = true;
                continue;
            }
            if (ch == '"') {
                inDouble = true;
                continue;
            }
            if (ch == 't' && i + fnLen <= len && expr.startsWith(fnName, i)) {
                boolean prevOk = (i == 0) || !isIdentChar(expr.charAt(i - 1));
                int afterName = i + fnLen;
                boolean nextOk = (afterName < len) && !isIdentChar(expr.charAt(afterName));
                if (!prevOk || !nextOk) {
                    continue;
                }
                int p = afterName;
                while (p < len && Character.isWhitespace(expr.charAt(p))) {
                    p++;
                }
                if (p >= len || expr.charAt(p) != '(') {
                    continue;
                }
                foundAnyCall = true;
                int closeIdx = findMatchingCloseParen(expr, p);
                if (closeIdx < 0) {
                    addWarn(warnings, "[" + location + "] tableSeq(...) 调用缺少右括号，请检查表达式语法错误");
                    i = p;
                    continue;
                }
                String argsRaw = expr.substring(p + 1, closeIdx);
                List<String> args = splitTopLevelArgs(argsRaw);
                if (args.isEmpty()) {
                    addWarn(warnings, "[" + location + "] tableSeq(...) 缺少必填的序列编码参数（用法: tableSeq('CODE') 或 tableSeq('CODE', 补零宽度)）");
                } else {
                    String arg1 = args.get(0).trim();
                    if (arg1.isEmpty()) {
                        addWarn(warnings, "[" + location + "] tableSeq(...) 第 1 参数序列编码不能为空");
                    } else if (isQuotedLiteral(arg1)) {
                        String innerCode = unquoteLiteral(arg1).trim();
                        if (innerCode.isEmpty()) {
                            addWarn(warnings, "[" + location + "] tableSeq('') 序列编码参数不能为空字符串");
                        }
                    }
                    if (args.size() > 2) {
                        addWarn(warnings, "[" + location + "] tableSeq(...) 参数数量非法（仅支持 1 或 2 个参数，当前为 " + args.size() + " 个）");
                    } else if (args.size() == 2) {
                        validateTableSeqWidthArg(location, args.get(1).trim(), warnings);
                    }
                }
                i = p;
            }
        }

        if (foundAnyCall && !tableSeqReady) {
            addWarn(warnings, "[" + location + "] 表达式调用了 tableSeq(...)，但当前项目尚未启用并配置「业务序列表」，请先在项目工作台点击「业务序列表」完成配置");
        }
    }

    private void validateTableSeqWidthArg(String location, String arg2, List<String> warnings) {
        if (arg2.isEmpty()) {
            addWarn(warnings, "[" + location + "] tableSeq(...) 第 2 参数补零宽度不能为空（有效范围 0..64）");
            return;
        }
        String candidate = arg2;
        boolean quoted = isQuotedLiteral(arg2);
        if (quoted) {
            candidate = unquoteLiteral(arg2).trim();
            if (candidate.isEmpty() || !NUMERIC_LITERAL_PATTERN.matcher(candidate).matches()) {
                addWarn(warnings, "[" + location + "] tableSeq(...) 第 2 参数补零宽度 [" + arg2 + "] 非法，必须是 0..64 之间的整数");
                return;
            }
        } else if (!NUMERIC_LITERAL_PATTERN.matcher(candidate).matches()) {
            // 动态表达式参数（如 $ctx.padWidth 或列名），静态阶段放行
            return;
        }
        if (candidate.indexOf('.') >= 0) {
            addWarn(warnings, "[" + location + "] tableSeq(...) 第 2 参数补零宽度 [" + arg2 + "] 非法，必须是 0..64 之间的整数（不支持小数）");
            return;
        }
        try {
            BigInteger val = new BigInteger(candidate);
            if (val.compareTo(BigInteger.ZERO) < 0 || val.compareTo(MAX_TABLE_SEQ_PAD_WIDTH) > 0) {
                addWarn(warnings, "[" + location + "] tableSeq(...) 第 2 参数补零宽度 [" + arg2 + "] 超出合法范围（仅支持 0..64 之间的整数）");
            }
        } catch (NumberFormatException ex) {
            addWarn(warnings, "[" + location + "] tableSeq(...) 第 2 参数补零宽度 [" + arg2 + "] 非法，必须是 0..64 之间的整数");
        }
    }

    private static boolean isIdentChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '$';
    }

    private static boolean isQuotedLiteral(String s) {
        return s.length() >= 2
                && ((s.charAt(0) == '\'' && s.charAt(s.length() - 1) == '\'')
                || (s.charAt(0) == '"' && s.charAt(s.length() - 1) == '"'));
    }

    private static String unquoteLiteral(String s) {
        return s.substring(1, s.length() - 1);
    }

    private static int findMatchingCloseParen(String expr, int openIdx) {
        int depth = 0;
        boolean inSingle = false;
        boolean inDouble = false;
        for (int i = openIdx; i < expr.length(); i++) {
            char ch = expr.charAt(i);
            if (inSingle) {
                if (ch == '\\' && i + 1 < expr.length()) {
                    i++;
                } else if (ch == '\'') {
                    inSingle = false;
                }
                continue;
            }
            if (inDouble) {
                if (ch == '\\' && i + 1 < expr.length()) {
                    i++;
                } else if (ch == '"') {
                    inDouble = false;
                }
                continue;
            }
            if (ch == '\'') {
                inSingle = true;
            } else if (ch == '"') {
                inDouble = true;
            } else if (ch == '(') {
                depth++;
            } else if (ch == ')') {
                depth--;
                if (depth == 0) {
                    return i;
                }
            }
        }
        return -1;
    }

    private static List<String> splitTopLevelArgs(String raw) {
        List<String> args = new ArrayList<String>();
        if (raw == null || raw.trim().isEmpty()) {
            return args;
        }
        int depth = 0;
        boolean inSingle = false;
        boolean inDouble = false;
        int start = 0;
        for (int i = 0; i < raw.length(); i++) {
            char ch = raw.charAt(i);
            if (inSingle) {
                if (ch == '\\' && i + 1 < raw.length()) {
                    i++;
                } else if (ch == '\'') {
                    inSingle = false;
                }
                continue;
            }
            if (inDouble) {
                if (ch == '\\' && i + 1 < raw.length()) {
                    i++;
                } else if (ch == '"') {
                    inDouble = false;
                }
                continue;
            }
            if (ch == '\'') {
                inSingle = true;
            } else if (ch == '"') {
                inDouble = true;
            } else if (ch == '(' || ch == '[' || ch == '{') {
                depth++;
            } else if (ch == ')' || ch == ']' || ch == '}') {
                if (depth > 0) depth--;
            } else if (ch == ',' && depth == 0) {
                args.add(raw.substring(start, i));
                start = i + 1;
            }
        }
        args.add(raw.substring(start));
        return args;
    }

    private void checkLookupCallsInExpr(String location, String expr, List<String> warnings) {
        if (isBlank(expr)) return;
        List<String> lookupErrs = TransformEngine.validateLookupCallsInExpr(expr);
        if (lookupErrs != null) {
            for (String err : lookupErrs) {
                if (!isBlank(err)) {
                    addWarn(warnings, "[" + location + "] 语法错误/安全校验未通过：" + err);
                }
            }
        }
    }

    private Map<String, TableMeta> loadTargetTableMetas(MigProject project, MappingJobDsl dsl) {
        Map<String, TableMeta> result = new HashMap<String, TableMeta>();
        if (dsl.getTargets() == null || dsl.getTargets().isEmpty()) return result;
        Map<String, List<String>> bySchema = new LinkedHashMap<String, List<String>>();
        for (MappingJobDsl.TargetTableSpec t : dsl.getTargets()) {
            if (t == null || isBlank(t.getTable())) continue;
            String sc = !isBlank(t.getSchema()) ? t.getSchema().trim() : safeStr(project.getTargetSchema());
            bySchema.computeIfAbsent(sc, k -> new ArrayList<String>()).add(t.getTable().trim());
        }
        for (Map.Entry<String, List<String>> e : bySchema.entrySet()) {
            try {
                Map<String, TableMeta> bm = metadataService.inspectTablesBatch(
                        project.getTargetDsId(), e.getKey().isEmpty() ? null : e.getKey(), e.getValue(), false);
                for (Map.Entry<String, TableMeta> me : bm.entrySet()) {
                    if (me.getKey() != null && me.getValue() != null) {
                        result.put(metaKey(e.getKey(), me.getKey()), me.getValue());
                    }
                }
            } catch (Exception ignored) {
            }
        }
        return result;
    }

    private static boolean hasNullSafeTransform(List<String> transforms) {
        if (transforms == null) return false;
        for (String t : transforms) {
            if (t != null && NULL_SAFE_TRANSFORMS.contains(t.trim().toUpperCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    private static boolean isCharType(ColumnMeta cm) {
        String nt = safeStr(cm.getNativeType()).toUpperCase(Locale.ROOT);
        return nt.contains("CHAR") || nt.contains("VARCHAR") || nt.contains("STRING");
    }

    private static void addWarn(List<String> warnings, String msg) {
        if (warnings.size() < 500 && !warnings.contains(msg)) {
            warnings.add(msg);
        }
    }

    private static String metaKey(String schema, String table) {
        return (schema == null ? "" : schema.trim().toUpperCase(Locale.ROOT)) + "|"
                + (table == null ? "" : table.trim().toUpperCase(Locale.ROOT));
    }

    private static String stripAlias(String col) {
        int dot = col.lastIndexOf('.');
        return dot >= 0 ? col.substring(dot + 1) : col;
    }

    private static String previewColSet(Set<String> cols) {
        List<String> list = new ArrayList<String>(cols);
        if (list.size() <= 10) return String.join(", ", list);
        return String.join(", ", list.subList(0, 10)) + " 等 " + list.size() + " 列";
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    private static String safeStr(Object o) {
        return o == null ? "" : String.valueOf(o).trim();
    }

    private static class AliasTableRef {
        final String alias;
        final String schema;
        final String table;
        AliasTableRef(String alias, String schema, String table) {
            this.alias = alias;
            this.schema = schema;
            this.table = table;
        }
    }

    private static class ColProfileAcc {
        private static final int MAX_TRACKED_DISTINCT = 5000;
        final ColumnMeta meta;
        int nullCount = 0;
        int emptyCount = 0;
        int minLen = Integer.MAX_VALUE;
        int maxLen = 0;
        boolean distinctCapped = false;
        final Map<String, Integer> freq = new HashMap<String, Integer>();
        final Set<String> dateFormats = new LinkedHashSet<String>();

        ColProfileAcc(ColumnMeta meta) {
            this.meta = meta;
        }

        void accept(Object val) {
            if (val == null) {
                nullCount++;
                return;
            }
            String s = String.valueOf(val);
            if (s.isEmpty()) {
                emptyCount++;
            }
            int len = s.length();
            if (len < minLen) minLen = len;
            if (len > maxLen) maxLen = len;

            String trimmed = s.trim();
            if (!trimmed.isEmpty() && dateFormats.size() < 3) {
                if (DATE_DASH.matcher(trimmed).matches()) dateFormats.add("yyyy-MM-dd");
                else if (DATE_COMPACT.matcher(trimmed).matches()) dateFormats.add("yyyyMMdd");
                else if (DATE_SLASH.matcher(trimmed).matches()) dateFormats.add("yyyy/MM/dd");
                else if (DATETIME_DASH.matcher(trimmed).matches()) dateFormats.add("yyyy-MM-dd HH:mm:ss");
                else if (DATETIME_COMPACT.matcher(trimmed).matches()) dateFormats.add("yyyyMMddHHmmss");
            }

            String key = len > MAX_VALUE_PREVIEW_LEN ? (s.substring(0, MAX_VALUE_PREVIEW_LEN) + "...") : s;
            Integer cur = freq.get(key);
            if (cur != null) {
                freq.put(key, Integer.valueOf(cur.intValue() + 1));
            } else if (freq.size() < MAX_TRACKED_DISTINCT) {
                freq.put(key, Integer.valueOf(1));
            } else {
                distinctCapped = true;
            }
        }

        Map<String, Object> toView(int totalRows) {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("col", meta.getName());
            m.put("type", meta.getNativeType());
            if (!meta.isNullable()) m.put("nn", Boolean.TRUE);
            m.put("nullCount", Integer.valueOf(nullCount));
            m.put("nullRate", totalRows > 0 ? Double.valueOf(Math.round(nullCount * 10000.0 / totalRows) / 100.0) : Double.valueOf(0.0));
            if (emptyCount > 0) m.put("emptyCount", Integer.valueOf(emptyCount));
            m.put("distinctCount", distinctCapped ? (MAX_TRACKED_DISTINCT + "+") : Integer.valueOf(freq.size()));
            if (maxLen > 0 || minLen < Integer.MAX_VALUE) {
                m.put("minLen", Integer.valueOf(minLen == Integer.MAX_VALUE ? 0 : minLen));
                m.put("maxLen", Integer.valueOf(maxLen));
            }
            if (!dateFormats.isEmpty()) {
                m.put("detectedDateFormats", new ArrayList<String>(dateFormats));
            }
            List<Map.Entry<String, Integer>> sorted = new ArrayList<Map.Entry<String, Integer>>(freq.entrySet());
            Collections.sort(sorted, new Comparator<Map.Entry<String, Integer>>() {
                @Override
                public int compare(Map.Entry<String, Integer> a, Map.Entry<String, Integer> b) {
                    return b.getValue().compareTo(a.getValue());
                }
            });
            List<Map<String, Object>> top = new ArrayList<Map<String, Object>>();
            int cap = Math.min(TOP_VALUES_LIMIT, sorted.size());
            int nonNull = Math.max(1, totalRows - nullCount);
            for (int i = 0; i < cap; i++) {
                Map.Entry<String, Integer> e = sorted.get(i);
                Map<String, Object> tv = new LinkedHashMap<String, Object>();
                tv.put("val", e.getKey());
                tv.put("cnt", e.getValue());
                tv.put("pct", Double.valueOf(Math.round(e.getValue().intValue() * 1000.0 / nonNull) / 10.0));
                top.add(tv);
            }
            m.put("topValues", top);
            return m;
        }
    }
}
