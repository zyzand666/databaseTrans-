package com.company.migrator.service;

import com.company.migrator.dto.dsl.MappingJobDsl;
import com.company.migrator.entity.MigMappingJob;
import com.company.migrator.entity.MigProject;
import com.company.migrator.spi.model.ColumnMeta;
import com.company.migrator.spi.model.TableMeta;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.annotation.PreDestroy;
import lombok.Data;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Project-level full-chain table & column lineage analysis service (X-Ray).
 * Performance-engineered for large intranet projects:
 * 1. Lightweight job-summary fingerprint cache (avoids reading CLOB dsl_json & remote DB on repeat opens);
 * 2. Eliminates redundant full-schema listTables scans (table comments come directly from batch catalog queries);
 * 3. Parallel source + target metadata inspection with 4s fast-timeout graceful degradation (never blocks UI);
 * 4. Payload trimming for ultra-wide tables (always retains all mapped, PK, and required-gap columns).
 */
@Service
public class LineageService {
    private static final Logger log = LoggerFactory.getLogger(LineageService.class);

    private static final long GRAPH_CACHE_TTL_MS = 600_000L; // 10 minutes (fingerprint-validated on every call)
    private static final int MAX_CACHE_PROJECTS = 64;
    private static final long METADATA_FAST_TIMEOUT_MS = 5_000L; // 5s balanced timeout so slow intranet DBs finish metadata without hanging UI
    private static final int MAX_UNMAPPED_PREVIEW_COLS_PER_TABLE = 30;

    private static final Pattern QUOTED_LITERAL_PATTERN =
            Pattern.compile("'([^'\\\\]|\\\\.|'')*'|\"([^\"\\\\]|\\\\.|\"\")*\"");
    private static final Pattern CTX_VAR_PATTERN = Pattern.compile("\\$ctx\\.([A-Za-z_][A-Za-z0-9_]*)");
    private static final Pattern TGT_VAR_PATTERN =
            Pattern.compile("\\$tgt\\.([A-Za-z_\\u4e00-\\u9fa5][A-Za-z0-9_\\u4e00-\\u9fa5]*)");
    private static final Pattern QUALIFIED_COL_PATTERN =
            Pattern.compile("(?<![A-Za-z0-9_$])([A-Za-z_][A-Za-z0-9_]*)\\.([A-Za-z_][A-Za-z0-9_]*)");
    private static final Pattern BARE_IDENT_PATTERN =
            Pattern.compile("(?<![.$A-Za-z0-9_])([A-Za-z_][A-Za-z0-9_]*)(?!\\s*\\()\\b");
    private static final Pattern ID_LOOKUP_PATTERN =
            Pattern.compile("\\bidLookup\\s*\\(\\s*['\"]([^'\"]+)['\"]");
    private static final Pattern TARGET_LOOKUP_PATTERN =
            Pattern.compile("\\b(?:dbLookup|targetLookup)\\s*\\(\\s*['\"]([^'\"]+)['\"]");
    private static final Pattern DICT_FUNC_PATTERN =
            Pattern.compile("\\bdict(?:OrDefault)?\\s*\\(\\s*['\"]([^'\"]+)['\"]");
    private static final Pattern SQL_BLOCK_COMMENT = Pattern.compile("/\\*.*?\\*/", Pattern.DOTALL);
    private static final Pattern SQL_LINE_COMMENT = Pattern.compile("--[^\\r\\n]*");
    private static final Pattern SQL_TABLE_CLAUSE_PATTERN = Pattern.compile(
            "(?is)\\b(?:FROM|JOIN)\\s+((?:(?!\\b(?:WHERE|ON|GROUP|ORDER|HAVING|UNION|INTERSECT|EXCEPT|LIMIT|FETCH|OFFSET|LEFT|RIGHT|INNER|OUTER|FULL|CROSS|JOIN|SET|INTO|VALUES)\\b)[^;)])+)");
    private static final Pattern SQL_TABLE_IDENT_PATTERN = Pattern.compile(
            "^\\s*(?:[`\"\\[]?[A-Za-z_][A-Za-z0-9_$]*[`\"\\]]?\\s*\\.\\s*)?[`\"\\[]?([A-Za-z_][A-Za-z0-9_$]*)[`\"\\]]?");

    private static final Set<String> EXPR_KEYWORDS = new HashSet<String>(Arrays.asList(
            "true", "false", "null", "nil", "if", "else", "elsif", "for", "in", "while", "return",
            "let", "fn", "lambda", "end", "and", "or", "not", "new", "try", "catch", "finally",
            "throw", "break", "continue", "seq", "math", "string", "str", "date", "json"
    ));

    private final ProjectService projectService;
    private final MappingJobService mappingJobService;
    private final MetadataService metadataService;
    private final ObjectMapper objectMapper;

    private final ConcurrentHashMap<Long, CachedLineageEntry> graphCache =
            new ConcurrentHashMap<Long, CachedLineageEntry>();

    private final ExecutorService metaExecutor = Executors.newFixedThreadPool(4, new ThreadFactory() {
        private final AtomicInteger seq = new AtomicInteger(1);

        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "lineage-meta-" + seq.getAndIncrement());
            t.setDaemon(true);
            return t;
        }
    });

    public LineageService(ProjectService projectService,
                          MappingJobService mappingJobService,
                          MetadataService metadataService,
                          ObjectMapper objectMapper) {
        this.projectService = projectService;
        this.mappingJobService = mappingJobService;
        this.metadataService = metadataService;
        this.objectMapper = objectMapper;
    }

    @PreDestroy
    public void shutdown() {
        metaExecutor.shutdownNow();
    }

    public boolean evictProjectCache(Long projectId) {
        if (projectId == null) {
            return false;
        }
        return graphCache.remove(projectId) != null;
    }

    public Set<Long> evictAllProjectIds() {
        Set<Long> evicted = new HashSet<Long>();
        for (Long pid : new ArrayList<Long>(graphCache.keySet())) {
            if (graphCache.remove(pid) != null) {
                evicted.add(pid);
            }
        }
        graphCache.clear();
        return evicted;
    }

    public int evictAllCaches() {
        return evictAllProjectIds().size();
    }

    public ProjectLineageGraph buildProjectLineage(Long projectId, boolean forceRefresh) {
        long startNs = System.nanoTime();
        MigProject project = projectService.getById(projectId);

        // 1. Ultra-lightweight scalar query (only id, job_code, enabled, version, updated_at —
        //    no dsl_json CLOB, no enrichJobSummaries, no latest-run queries, no DSL deserialization)
        List<MigMappingJob> fingerprintRows = mappingJobService.listJobFingerprintRows(projectId);
        String fingerprint = buildFingerprint(project, fingerprintRows);

        // Fast empty-project exit (0 remote DB queries, < 5ms)
        if (fingerprintRows.isEmpty()) {
            ProjectLineageGraph empty = buildEmptyGraph(project);
            empty.setElapsedMs(elapsedMs(startNs));
            empty.setFromCache(false);
            return empty;
        }

        // Cache hit check (skip CLOB loading + DSL parsing + remote DB completely!)
        if (!forceRefresh) {
            CachedLineageEntry cached = graphCache.get(projectId);
            if (cached != null
                    && cached.expireAt > System.currentTimeMillis()
                    && fingerprint.equals(cached.fingerprint)) {
                ProjectLineageGraph hit = cached.graph;
                hit.setFromCache(true);
                hit.setElapsedMs(elapsedMs(startNs));
                return hit;
            }
        }

        // 2. Load full job rows with DSL
        List<MigMappingJob> jobs = mappingJobService.listByProject(projectId);

        List<ParsedJob> parsedJobs = new ArrayList<ParsedJob>(jobs.size());
        Map<String, Set<String>> neededSourceTablesBySchema = new LinkedHashMap<String, Set<String>>();
        Map<String, Set<String>> neededTargetTablesBySchema = new LinkedHashMap<String, Set<String>>();

        for (MigMappingJob job : jobs) {
            MappingJobDsl dsl = parseDslQuietly(job.getDslJson());
            List<String> dependsOn = resolveDependsOn(job, dsl);
            ParsedJob pj = new ParsedJob();
            pj.job = job;
            pj.dsl = dsl;
            pj.dependsOn = dependsOn;
            parsedJobs.add(pj);

            if (dsl != null && dsl.getSource() != null) {
                MappingJobDsl.SourceSpec src = dsl.getSource();
                if (src.getBaseTable() != null && notBlank(src.getBaseTable().getTable())) {
                    String sc = resolveSchema(src.getBaseTable().getSchema(), project.getSourceSchema());
                    addSchemaTable(neededSourceTablesBySchema, sc, src.getBaseTable().getTable().trim());
                }
                if (src.getJoins() != null) {
                    for (MappingJobDsl.JoinSpec j : src.getJoins()) {
                        if (j != null && notBlank(j.getTable())) {
                            String sc = resolveSchema(j.getSchema(), project.getSourceSchema());
                            addSchemaTable(neededSourceTablesBySchema, sc, j.getTable().trim());
                        }
                    }
                }
                if (src.getUnionSources() != null) {
                    for (MappingJobDsl.UnionSourceSpec u : src.getUnionSources()) {
                        if (u != null && notBlank(u.getTable())) {
                            String sc = resolveSchema(u.getSchema(), project.getSourceSchema());
                            addSchemaTable(neededSourceTablesBySchema, sc, u.getTable().trim());
                        }
                    }
                }
                if ("CUSTOM_SQL".equalsIgnoreCase(src.getMode()) && notBlank(src.getCustomSql())) {
                    for (String st : extractTablesFromSql(src.getCustomSql())) {
                        addSchemaTable(neededSourceTablesBySchema, project.getSourceSchema(), st);
                    }
                }
            }
            if (dsl != null && dsl.getContextVars() != null) {
                for (MappingJobDsl.ContextVarSpec cv : dsl.getContextVars()) {
                    if (cv != null && notBlank(cv.getExpr())) {
                        for (String st : extractSourceLookupTablesFromExpr(cv.getExpr())) {
                            addSchemaTable(neededSourceTablesBySchema, project.getSourceSchema(), st);
                        }
                    }
                }
            }
            if (dsl != null && dsl.getTargets() != null) {
                for (MappingJobDsl.TargetTableSpec t : dsl.getTargets()) {
                    if (t != null && notBlank(t.getTable())) {
                        String sc = resolveSchema(t.getSchema(), project.getTargetSchema());
                        addSchemaTable(neededTargetTablesBySchema, sc, t.getTable().trim());
                    }
                    if (t != null && notBlank(t.getRouteCondition())) {
                        for (String st : extractSourceLookupTablesFromExpr(t.getRouteCondition())) {
                            addSchemaTable(neededSourceTablesBySchema, project.getSourceSchema(), st);
                        }
                    }
                    if (t != null && t.getFieldMappings() != null) {
                        for (MappingJobDsl.FieldMappingSpec fm : t.getFieldMappings()) {
                            if (fm != null && notBlank(fm.getExpr())) {
                                for (String st : extractSourceLookupTablesFromExpr(fm.getExpr())) {
                                    addSchemaTable(neededSourceTablesBySchema, project.getSourceSchema(), st);
                                }
                            }
                        }
                    }
                }
            }
        }

        // 3. Parallel source + target batch metadata inspection with fast timeout fallback
        //    (No redundant full-schema listTables() scan; table comments come directly from batch catalog queries!)
        MetaFetchOutcome metaOutcome = fetchSourceAndTargetMetaParallel(
                project, neededSourceTablesBySchema, neededTargetTablesBySchema, forceRefresh);
        Map<String, TableMeta> srcMetaByLower = metaOutcome.srcMeta;
        Map<String, TableMeta> tgtMetaByLower = metaOutcome.tgtMeta;

        // Build lookup indices for cross-job relationships
        Map<String, MigMappingJob> jobByCodeLower = new HashMap<String, MigMappingJob>();
        Map<String, List<MigMappingJob>> idDomainProducers = new HashMap<String, List<MigMappingJob>>();
        Map<String, List<MigMappingJob>> targetTableProducers = new HashMap<String, List<MigMappingJob>>();

        for (ParsedJob pj : parsedJobs) {
            if (notBlank(pj.job.getJobCode())) {
                jobByCodeLower.put(pj.job.getJobCode().trim().toLowerCase(), pj.job);
            }
            if (pj.dsl != null && pj.dsl.getIdMappingOutput() != null
                    && pj.dsl.getIdMappingOutput().isEnabled()
                    && notBlank(pj.dsl.getIdMappingOutput().getDomain())) {
                String domainKey = pj.dsl.getIdMappingOutput().getDomain().trim().toLowerCase();
                idDomainProducers.computeIfAbsent(domainKey, k -> new ArrayList<MigMappingJob>()).add(pj.job);
            }
            if (pj.dsl != null && pj.dsl.getTargets() != null) {
                for (MappingJobDsl.TargetTableSpec t : pj.dsl.getTargets()) {
                    if (t != null && notBlank(t.getTable())) {
                        String tblClean = t.getTable().trim();
                        String tblKey = tblClean.toLowerCase();
                        targetTableProducers.computeIfAbsent(tblKey, k -> new ArrayList<MigMappingJob>()).add(pj.job);
                        String sc = resolveSchema(t.getSchema(), project.getTargetSchema());
                        if (notBlank(sc)) {
                            String qualifiedKey = sc.toLowerCase() + "." + tblKey;
                            targetTableProducers.computeIfAbsent(qualifiedKey, k -> new ArrayList<MigMappingJob>()).add(pj.job);
                        }
                    }
                }
            }
        }

        // Accumulators
        Map<String, TableAccumulator> srcTableAcc = new LinkedHashMap<String, TableAccumulator>();
        Map<String, TableAccumulator> tgtTableAcc = new LinkedHashMap<String, TableAccumulator>();
        List<LineageJobNode> jobNodes = new ArrayList<LineageJobNode>();
        List<LineageFieldEdge> fieldEdges = new ArrayList<LineageFieldEdge>();
        List<LineageCrossJobLink> crossJobLinks = new ArrayList<LineageCrossJobLink>();
        Set<String> crossLinkDedup = new HashSet<String>();
        Set<String> allDictCodes = new LinkedHashSet<String>();
        Set<String> allIdDomains = new LinkedHashSet<String>();
        int exprFieldCount = 0;
        int edgeSeq = 1;

        for (ParsedJob pj : parsedJobs) {
            MigMappingJob job = pj.job;
            MappingJobDsl dsl = pj.dsl;
            String jobIdStr = job.getId() != null ? String.valueOf(job.getId()) : "";

            LineageJobNode jNode = new LineageJobNode();
            jNode.setJobId(jobIdStr);
            jNode.setJobCode(job.getJobCode());
            jNode.setJobName(job.getJobName());
            jNode.setMappingType(job.getMappingType());
            jNode.setEnabled(job.getEnabled() != null && job.getEnabled() == 1);
            jNode.setDependsOn(pj.dependsOn);
            jNode.setSourceMode(dsl != null && dsl.getSource() != null && notBlank(dsl.getSource().getMode())
                    ? dsl.getSource().getMode() : "SINGLE");

            Set<String> jobSrcTables = new LinkedHashSet<String>();
            Set<String> jobTgtTables = new LinkedHashSet<String>();
            Set<String> jobDictCodes = new LinkedHashSet<String>();

            Map<String, String> aliasToTable = new LinkedHashMap<String, String>();
            Map<String, String> bareColToTable = new LinkedHashMap<String, String>();
            Map<String, List<SourceColRef>> unionAliasToSources = new LinkedHashMap<String, List<SourceColRef>>();
            String primarySourceTable = null;

            if (dsl != null && dsl.getSource() != null) {
                MappingJobDsl.SourceSpec src = dsl.getSource();
                String mode = notBlank(src.getMode()) ? src.getMode().trim().toUpperCase() : "SINGLE";
                jNode.setHasCustomSql("CUSTOM_SQL".equals(mode));

                if (src.getBaseTable() != null && notBlank(src.getBaseTable().getTable())) {
                    primarySourceTable = formatTableNodeName(src.getBaseTable().getSchema(), project.getSourceSchema(), src.getBaseTable().getTable().trim());
                    jobSrcTables.add(primarySourceTable);
                    String alias = notBlank(src.getBaseTable().getAlias())
                            ? src.getBaseTable().getAlias().trim().toLowerCase() : "t0";
                    aliasToTable.put(alias, primarySourceTable);
                    aliasToTable.put(src.getBaseTable().getTable().trim().toLowerCase(), primarySourceTable);
                    aliasToTable.put(primarySourceTable.toLowerCase(), primarySourceTable);
                    registerTableColumns(resolveSchema(src.getBaseTable().getSchema(), project.getSourceSchema()),
                            primarySourceTable, srcMetaByLower, bareColToTable);
                }

                if (src.getJoins() != null) {
                    int jIdx = 1;
                    for (MappingJobDsl.JoinSpec j : src.getJoins()) {
                        if (j == null || !notBlank(j.getTable())) {
                            jIdx++;
                            continue;
                        }
                        String tbl = formatTableNodeName(j.getSchema(), project.getSourceSchema(), j.getTable().trim());
                        jobSrcTables.add(tbl);
                        String alias = notBlank(j.getAlias()) ? j.getAlias().trim().toLowerCase() : ("t" + jIdx);
                        aliasToTable.put(alias, tbl);
                        aliasToTable.put(j.getTable().trim().toLowerCase(), tbl);
                        aliasToTable.put(tbl.toLowerCase(), tbl);
                        registerTableColumns(resolveSchema(j.getSchema(), project.getSourceSchema()),
                                tbl, srcMetaByLower, bareColToTable);
                        jIdx++;
                    }
                }

                if ("UNION".equals(mode) && src.getUnionSources() != null) {
                    List<MappingJobDsl.UnionSourceSpec> uList = src.getUnionSources();
                    for (MappingJobDsl.UnionSourceSpec u : uList) {
                        if (u != null && notBlank(u.getTable())) {
                            String tbl = formatTableNodeName(u.getSchema(), project.getSourceSchema(), u.getTable().trim());
                            jobSrcTables.add(tbl);
                            if (primarySourceTable == null) {
                                primarySourceTable = tbl;
                            }
                            registerTableColumns(resolveSchema(u.getSchema(), project.getSourceSchema()),
                                    tbl, srcMetaByLower, bareColToTable);
                        }
                    }
                    if (src.getUnionColumns() != null) {
                        for (MappingJobDsl.UnionColumnSpec uc : src.getUnionColumns()) {
                            if (uc == null || !notBlank(uc.getOutputAlias())) continue;
                            List<SourceColRef> refs = new ArrayList<SourceColRef>();
                            List<MappingJobDsl.UnionCellSpec> cells = uc.getCells();
                            if (cells != null) {
                                for (int ci = 0; ci < cells.size() && ci < uList.size(); ci++) {
                                    MappingJobDsl.UnionCellSpec cell = cells.get(ci);
                                    MappingJobDsl.UnionSourceSpec us = uList.get(ci);
                                    if (cell != null && us != null && notBlank(us.getTable())
                                            && "COLUMN".equalsIgnoreCase(cell.getKind())
                                            && notBlank(cell.getValue())) {
                                        String uTbl = formatTableNodeName(us.getSchema(), project.getSourceSchema(), us.getTable().trim());
                                        refs.add(new SourceColRef(uTbl, cell.getValue().trim()));
                                    }
                                }
                            }
                            if (!refs.isEmpty()) {
                                unionAliasToSources.put(uc.getOutputAlias().trim().toLowerCase(), refs);
                            }
                        }
                    }
                }

                if ("CUSTOM_SQL".equals(mode) && notBlank(src.getCustomSql())) {
                    List<String> sqlTables = extractTablesFromSql(src.getCustomSql());
                    for (String st : sqlTables) {
                        jobSrcTables.add(st);
                        if (primarySourceTable == null) {
                            primarySourceTable = st;
                        }
                        registerTableColumns(project.getSourceSchema(), st, srcMetaByLower, bareColToTable);
                    }
                }
            }

            for (String st : jobSrcTables) {
                TableAccumulator acc = ensureTableAcc(srcTableAcc, project.getSourceSchema(), st, srcMetaByLower);
                acc.jobIds.add(jobIdStr);
            }

            Map<String, String> ctxVarExprs = new LinkedHashMap<String, String>();
            if (dsl != null && dsl.getContextVars() != null) {
                for (MappingJobDsl.ContextVarSpec cv : dsl.getContextVars()) {
                    if (cv != null && notBlank(cv.getName()) && notBlank(cv.getExpr())) {
                        ctxVarExprs.put(cv.getName().trim().toLowerCase(), cv.getExpr().trim());
                    }
                }
            }

            if (dsl != null && dsl.getIdMappingOutput() != null
                    && dsl.getIdMappingOutput().isEnabled()
                    && notBlank(dsl.getIdMappingOutput().getDomain())) {
                String domain = dsl.getIdMappingOutput().getDomain().trim();
                jNode.setIdMapDomain(domain);
                allIdDomains.add(domain);
            }

            for (String depCode : pj.dependsOn) {
                if (!notBlank(depCode)) continue;
                MigMappingJob upstream = jobByCodeLower.get(depCode.trim().toLowerCase());
                if (upstream != null && !upstream.getId().equals(job.getId())) {
                    addCrossLink(crossJobLinks, crossLinkDedup, upstream, job, "DEPENDS_ON", "前置依赖");
                }
            }

            Map<String, Set<String>> ctxVarTargetLookupTables = new LinkedHashMap<String, Set<String>>();
            Map<String, Set<String>> ctxVarSourceLookupTables = new LinkedHashMap<String, Set<String>>();
            for (Map.Entry<String, String> cvEntry : ctxVarExprs.entrySet()) {
                Set<String> cvTgtLookups = new LinkedHashSet<String>();
                Set<String> cvSrcLookups = new LinkedHashSet<String>();
                collectExpressionCrossLinks(cvEntry.getValue(), job, idDomainProducers, targetTableProducers,
                        crossJobLinks, crossLinkDedup, jobDictCodes, allDictCodes, allIdDomains,
                        null, cvTgtLookups, cvSrcLookups);
                if (!cvTgtLookups.isEmpty()) {
                    ctxVarTargetLookupTables.put(cvEntry.getKey(), cvTgtLookups);
                }
                if (!cvSrcLookups.isEmpty()) {
                    ctxVarSourceLookupTables.put(cvEntry.getKey(), cvSrcLookups);
                    for (String st : cvSrcLookups) {
                        jobSrcTables.add(st);
                        TableAccumulator acc = ensureTableAcc(srcTableAcc, project.getSourceSchema(), st, srcMetaByLower);
                        acc.jobIds.add(jobIdStr);
                    }
                }
            }

            int jobFieldCount = 0;
            boolean hasRouteCond = false;
            boolean hasRowExplode = false;

            if (dsl != null && dsl.getTargets() != null) {
                for (MappingJobDsl.TargetTableSpec tgt : dsl.getTargets()) {
                    if (tgt == null || !notBlank(tgt.getTable())) continue;
                    String tgtSchema = resolveSchema(tgt.getSchema(), project.getTargetSchema());
                    String tgtTable = formatTableNodeName(tgt.getSchema(), project.getTargetSchema(), tgt.getTable().trim());
                    jobTgtTables.add(tgtTable);
                    TableAccumulator tgtAcc = ensureTableAcc(tgtTableAcc, tgtSchema, tgtTable, tgtMetaByLower);
                    tgtAcc.jobIds.add(jobIdStr);

                    String routeCond = tgt.getRouteCondition() != null ? tgt.getRouteCondition().trim() : "";
                    boolean condActive = notBlank(routeCond) && !"true".equalsIgnoreCase(routeCond);
                    if (condActive) {
                        hasRouteCond = true;
                        Set<String> rcSrcLookups = new LinkedHashSet<String>();
                        collectExpressionCrossLinks(routeCond, job, idDomainProducers, targetTableProducers,
                                crossJobLinks, crossLinkDedup, jobDictCodes, allDictCodes, allIdDomains,
                                null, null, rcSrcLookups);
                        for (String st : rcSrcLookups) {
                            jobSrcTables.add(st);
                            TableAccumulator acc = ensureTableAcc(srcTableAcc, project.getSourceSchema(), st, srcMetaByLower);
                            acc.jobIds.add(jobIdStr);
                        }
                    }

                    boolean explodeEnabled = tgt.getRowExplode() != null && tgt.getRowExplode().isEnabled();
                    if (explodeEnabled) {
                        hasRowExplode = true;
                    }
                    String explodeAlias = (explodeEnabled && notBlank(tgt.getRowExplode().getItemAlias()))
                            ? tgt.getRowExplode().getItemAlias().trim() : "item";
                    List<SourceColRef> explodeSourceRefs = new ArrayList<SourceColRef>();
                    if (explodeEnabled && tgt.getRowExplode().getSourceCols() != null) {
                        for (String esc : tgt.getRowExplode().getSourceCols()) {
                            if (notBlank(esc)) {
                                explodeSourceRefs.addAll(resolveSourceColRefs(
                                        esc.trim(), primarySourceTable, aliasToTable, bareColToTable, unionAliasToSources));
                            }
                        }
                    }

                    List<MappingJobDsl.FieldMappingSpec> fms = tgt.getFieldMappings();
                    if (fms == null) continue;
                    Map<String, String> mappedTargetColCanonical = new HashMap<String, String>();
                    for (MappingJobDsl.FieldMappingSpec fmScan : fms) {
                        if (fmScan != null && notBlank(fmScan.getTargetCol())) {
                            String tc = fmScan.getTargetCol().trim();
                            mappedTargetColCanonical.putIfAbsent(tc.toLowerCase(), tc);
                        }
                    }
                    for (MappingJobDsl.FieldMappingSpec fm : fms) {
                        if (fm == null || !notBlank(fm.getTargetCol())) continue;
                        jobFieldCount++;
                        String targetCol = fm.getTargetCol().trim();
                        tgtAcc.ensureColumn(targetCol).mappedCount++;

                        String mode = notBlank(fm.getMode()) ? fm.getMode().trim().toUpperCase() : "DIRECT";
                        if ("TRANSFORM".equals(mode)) {
                            mode = "DIRECT";
                        }

                        if ("CONST".equals(mode)) {
                            LineageFieldEdge edge = buildBaseEdge(edgeSeq++, job, tgt, tgtTable, targetCol, fm, mode,
                                    condActive ? routeCond : null, explodeEnabled);
                            edge.setSourceTable("__CONST__");
                            edge.setSourceCol(fm.getConstVal() != null ? fm.getConstVal() : "");
                            edge.setReferenceKind("CONST");
                            fieldEdges.add(edge);
                            continue;
                        }

                        if ("DICT".equals(mode)) {
                            if (notBlank(fm.getDictCode())) {
                                jobDictCodes.add(fm.getDictCode().trim());
                                allDictCodes.add(fm.getDictCode().trim());
                            }
                            List<SourceColRef> refs = resolveSourceColRefs(
                                    fm.getSourceCol(), primarySourceTable, aliasToTable, bareColToTable, unionAliasToSources);
                            if (refs.isEmpty()) {
                                LineageFieldEdge edge = buildBaseEdge(edgeSeq++, job, tgt, tgtTable, targetCol, fm, mode,
                                        condActive ? routeCond : null, explodeEnabled);
                                edge.setSourceTable(primarySourceTable != null ? primarySourceTable : "__SOURCE__");
                                edge.setSourceCol(notBlank(fm.getSourceCol()) ? fm.getSourceCol().trim() : "(未指定)");
                                edge.setReferenceKind("DICT");
                                fieldEdges.add(edge);
                            } else {
                                for (SourceColRef ref : refs) {
                                    TableAccumulator sAcc = ensureTableAcc(srcTableAcc, project.getSourceSchema(), ref.table, srcMetaByLower);
                                    sAcc.jobIds.add(jobIdStr);
                                    sAcc.ensureColumn(ref.column).mappedCount++;
                                    LineageFieldEdge edge = buildBaseEdge(edgeSeq++, job, tgt, tgtTable, targetCol, fm, mode,
                                            condActive ? routeCond : null, explodeEnabled);
                                    edge.setSourceTable(ref.table);
                                    edge.setSourceCol(ref.column);
                                    edge.setReferenceKind("DICT");
                                    fieldEdges.add(edge);
                                }
                            }
                            continue;
                        }

                        if ("EXPR".equals(mode)) {
                            exprFieldCount++;
                            String expr = fm.getExpr() != null ? fm.getExpr().trim() : "";
                            Set<String> exprIdDomains = new LinkedHashSet<String>();
                            Set<String> exprLookupTables = new LinkedHashSet<String>();
                            Set<String> exprSourceLookupTables = new LinkedHashSet<String>();
                            collectExpressionCrossLinks(expr, job, idDomainProducers, targetTableProducers,
                                    crossJobLinks, crossLinkDedup, jobDictCodes, allDictCodes, allIdDomains,
                                    exprIdDomains, exprLookupTables, exprSourceLookupTables);
                            for (String st : exprSourceLookupTables) {
                                jobSrcTables.add(st);
                                TableAccumulator acc = ensureTableAcc(srcTableAcc, project.getSourceSchema(), st, srcMetaByLower);
                                acc.jobIds.add(jobIdStr);
                            }
                            // Propagate lookup tables from referenced $ctx variables
                            String exprNoQuotes = QUOTED_LITERAL_PATTERN.matcher(expr).replaceAll(" ");
                            Matcher exprCtxM = CTX_VAR_PATTERN.matcher(exprNoQuotes);
                            while (exprCtxM.find()) {
                                String cvKey = exprCtxM.group(1).toLowerCase();
                                Set<String> cvTgt = ctxVarTargetLookupTables.get(cvKey);
                                if (cvTgt != null) {
                                    exprLookupTables.addAll(cvTgt);
                                }
                                Set<String> cvSrc = ctxVarSourceLookupTables.get(cvKey);
                                if (cvSrc != null) {
                                    exprSourceLookupTables.addAll(cvSrc);
                                }
                            }

                            // Extract intra-target-table $tgt.<COL> derivation references
                            Map<String, String> referencedTgtColsByLower = new LinkedHashMap<String, String>();
                            Matcher exprTgtM = TGT_VAR_PATTERN.matcher(exprNoQuotes);
                            while (exprTgtM.find()) {
                                String rawRefCol = exprTgtM.group(1);
                                if (!notBlank(rawRefCol)) continue;
                                String refLow = rawRefCol.trim().toLowerCase();
                                if (!referencedTgtColsByLower.containsKey(refLow)) {
                                    String canonical = mappedTargetColCanonical.get(refLow);
                                    if (canonical == null) {
                                        LineageColumnNode existingNode = tgtAcc.columnsByLower.get(refLow);
                                        canonical = (existingNode != null && notBlank(existingNode.getName()))
                                                ? existingNode.getName() : rawRefCol.trim();
                                    }
                                    referencedTgtColsByLower.put(refLow, canonical);
                                }
                            }

                            LinkedHashMap<String, TracedSourceRef> traced = new LinkedHashMap<String, TracedSourceRef>();
                            traceExpressionSources(expr, primarySourceTable, aliasToTable, bareColToTable,
                                    unionAliasToSources, ctxVarExprs, explodeEnabled, explodeAlias, explodeSourceRefs,
                                    "EXPR", new HashSet<String>(), traced);

                            for (String refTgtCol : referencedTgtColsByLower.values()) {
                                tgtAcc.ensureColumn(refTgtCol).mappedCount++;
                                LineageFieldEdge deriveEdge = buildBaseEdge(edgeSeq++, job, tgt, tgtTable, targetCol, fm, mode,
                                        condActive ? routeCond : null, explodeEnabled);
                                deriveEdge.setSourceTable(tgtTable);
                                deriveEdge.setSourceCol(refTgtCol);
                                deriveEdge.setReferenceKind("TARGET_DERIVE");
                                if (!exprIdDomains.isEmpty()) {
                                    deriveEdge.setIdMapDomain(exprIdDomains.iterator().next());
                                }
                                fieldEdges.add(deriveEdge);
                            }

                            if (traced.isEmpty()) {
                                if (exprIdDomains.isEmpty() && !exprSourceLookupTables.isEmpty()) {
                                    for (String srcLookupTbl : exprSourceLookupTables) {
                                        TableAccumulator sAcc = ensureTableAcc(srcTableAcc, project.getSourceSchema(), srcLookupTbl, srcMetaByLower);
                                        sAcc.jobIds.add(jobIdStr);
                                        LineageFieldEdge edge = buildBaseEdge(edgeSeq++, job, tgt, tgtTable, targetCol, fm, mode,
                                                condActive ? routeCond : null, explodeEnabled);
                                        edge.setSourceTable(srcLookupTbl);
                                        edge.setSourceCol("(sourceSql)");
                                        edge.setReferenceKind("SOURCE_LOOKUP");
                                        fieldEdges.add(edge);
                                    }
                                } else if (referencedTgtColsByLower.isEmpty()) {
                                    LineageFieldEdge edge = buildBaseEdge(edgeSeq++, job, tgt, tgtTable, targetCol, fm, mode,
                                            condActive ? routeCond : null, explodeEnabled);
                                    edge.setSourceTable("__RULE__");
                                    edge.setSourceCol(!exprIdDomains.isEmpty()
                                            ? ("idLookup:" + exprIdDomains.iterator().next())
                                            : !exprLookupTables.isEmpty()
                                                    ? ("dbLookup:" + exprLookupTables.iterator().next())
                                                    : "EXPR");
                                    edge.setReferenceKind(!exprIdDomains.isEmpty()
                                            ? "ID_LOOKUP"
                                            : !exprLookupTables.isEmpty() ? "TARGET_LOOKUP" : "EXPR");
                                    if (!exprIdDomains.isEmpty()) {
                                        edge.setIdMapDomain(exprIdDomains.iterator().next());
                                    }
                                    fieldEdges.add(edge);
                                }
                            } else {
                                for (TracedSourceRef tref : traced.values()) {
                                    TableAccumulator sAcc = ensureTableAcc(srcTableAcc, project.getSourceSchema(), tref.table, srcMetaByLower);
                                    sAcc.jobIds.add(jobIdStr);
                                    sAcc.ensureColumn(tref.column).mappedCount++;
                                    LineageFieldEdge edge = buildBaseEdge(edgeSeq++, job, tgt, tgtTable, targetCol, fm, mode,
                                            condActive ? routeCond : null, explodeEnabled);
                                    edge.setSourceTable(tref.table);
                                    edge.setSourceCol(tref.column);
                                    edge.setReferenceKind(!exprIdDomains.isEmpty() ? "ID_LOOKUP" : tref.kind);
                                    if (!exprIdDomains.isEmpty()) {
                                        edge.setIdMapDomain(exprIdDomains.iterator().next());
                                    }
                                    fieldEdges.add(edge);
                                }
                            }
                            continue;
                        }

                        List<SourceColRef> refs = resolveSourceColRefs(
                                fm.getSourceCol(), primarySourceTable, aliasToTable, bareColToTable, unionAliasToSources);
                        if (refs.isEmpty()) {
                            LineageFieldEdge edge = buildBaseEdge(edgeSeq++, job, tgt, tgtTable, targetCol, fm, "DIRECT",
                                    condActive ? routeCond : null, explodeEnabled);
                            edge.setSourceTable(primarySourceTable != null ? primarySourceTable : "__SOURCE__");
                            edge.setSourceCol(notBlank(fm.getSourceCol()) ? fm.getSourceCol().trim() : "(未指定)");
                            edge.setReferenceKind("DIRECT");
                            fieldEdges.add(edge);
                        } else {
                            for (SourceColRef ref : refs) {
                                TableAccumulator sAcc = ensureTableAcc(srcTableAcc, project.getSourceSchema(), ref.table, srcMetaByLower);
                                sAcc.jobIds.add(jobIdStr);
                                sAcc.ensureColumn(ref.column).mappedCount++;
                                LineageFieldEdge edge = buildBaseEdge(edgeSeq++, job, tgt, tgtTable, targetCol, fm, "DIRECT",
                                        condActive ? routeCond : null, explodeEnabled);
                                edge.setSourceTable(ref.table);
                                edge.setSourceCol(ref.column);
                                edge.setReferenceKind(
                                        fm.getTransforms() != null && !fm.getTransforms().isEmpty() ? "TRANSFORM" : "DIRECT");
                                fieldEdges.add(edge);
                            }
                        }
                    }
                }
            }

            jNode.setSourceTables(new ArrayList<String>(jobSrcTables));
            jNode.setTargetTables(new ArrayList<String>(jobTgtTables));
            jNode.setDictCodes(new ArrayList<String>(jobDictCodes));
            jNode.setFieldCount(jobFieldCount);
            jNode.setHasRouteCondition(hasRouteCond);
            jNode.setHasRowExplode(hasRowExplode);
            jobNodes.add(jNode);
        }

        // Convert accumulators to DTOs with smart column payload trimming for wide tables
        boolean trimWideTables = (srcTableAcc.size() + tgtTableAcc.size()) > 12;
        List<LineageTableNode> sourceTableNodes = new ArrayList<LineageTableNode>(srcTableAcc.size());
        for (TableAccumulator acc : srcTableAcc.values()) {
            sourceTableNodes.add(acc.toNode(false, trimWideTables));
        }
        int totalUnmappedRequired = 0;
        List<LineageTableNode> targetTableNodes = new ArrayList<LineageTableNode>(tgtTableAcc.size());
        for (TableAccumulator acc : tgtTableAcc.values()) {
            LineageTableNode tn = acc.toNode(true, trimWideTables);
            totalUnmappedRequired += tn.getUnmappedRequiredCount();
            targetTableNodes.add(tn);
        }

        int enabledJobs = 0;
        for (LineageJobNode jn : jobNodes) {
            if (jn.isEnabled()) enabledJobs++;
        }

        LineageSummary summary = new LineageSummary();
        summary.setSourceTableCount(sourceTableNodes.size());
        summary.setTargetTableCount(targetTableNodes.size());
        summary.setJobCount(jobNodes.size());
        summary.setEnabledJobCount(enabledJobs);
        summary.setFieldEdgeCount(fieldEdges.size());
        summary.setCrossJobLinkCount(crossJobLinks.size());
        summary.setDictUsageCount(allDictCodes.size());
        summary.setExprCount(exprFieldCount);
        summary.setIdMapDomainCount(allIdDomains.size());
        summary.setUnmappedRequiredTargetCols(totalUnmappedRequired);

        ProjectLineageGraph graph = new ProjectLineageGraph();
        graph.setProjectId(String.valueOf(project.getId()));
        graph.setProjectName(project.getName());
        graph.setSourceSchema(project.getSourceSchema());
        graph.setTargetSchema(project.getTargetSchema());
        graph.setSummary(summary);
        graph.setSourceTables(sourceTableNodes);
        graph.setTargetTables(targetTableNodes);
        graph.setJobs(jobNodes);
        graph.setFieldEdges(fieldEdges);
        graph.setCrossJobLinks(crossJobLinks);
        graph.setMetadataDegraded(metaOutcome.degraded);
        graph.setMetadataNotice(metaOutcome.notice);
        graph.setFromCache(false);
        graph.setElapsedMs(elapsedMs(startNs));

        // Cache only when metadata was NOT degraded (so next click can pick up warmed MetadataService cache!)
        if (!metaOutcome.degraded) {
            if (graphCache.size() >= MAX_CACHE_PROJECTS) {
                graphCache.clear();
            }
            graphCache.put(projectId, new CachedLineageEntry(
                    fingerprint, graph, System.currentTimeMillis() + GRAPH_CACHE_TTL_MS));
        }

        return graph;
    }

    private MetaFetchOutcome fetchSourceAndTargetMetaParallel(
            final MigProject project,
            final Map<String, Set<String>> neededSourceTablesBySchema,
            final Map<String, Set<String>> neededTargetTablesBySchema,
            final boolean forceRefresh) {
        MetaFetchOutcome outcome = new MetaFetchOutcome();
        if (neededSourceTablesBySchema.isEmpty() && neededTargetTablesBySchema.isEmpty()) {
            return outcome;
        }

        Future<Map<String, TableMeta>> srcFuture = null;
        Future<Map<String, TableMeta>> tgtFuture = null;

        if (!neededSourceTablesBySchema.isEmpty() && project.getSourceDsId() != null) {
            srcFuture = metaExecutor.submit(new Callable<Map<String, TableMeta>>() {
                @Override
                public Map<String, TableMeta> call() {
                    return inspectSchemaTablesSafe(project.getSourceDsId(), neededSourceTablesBySchema, forceRefresh);
                }
            });
        }
        if (!neededTargetTablesBySchema.isEmpty() && project.getTargetDsId() != null) {
            tgtFuture = metaExecutor.submit(new Callable<Map<String, TableMeta>>() {
                @Override
                public Map<String, TableMeta> call() {
                    return inspectSchemaTablesSafe(project.getTargetDsId(), neededTargetTablesBySchema, forceRefresh);
                }
            });
        }

        long deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(METADATA_FAST_TIMEOUT_MS);
        boolean srcTimedOut = false;
        boolean tgtTimedOut = false;

        if (srcFuture != null) {
            long remMs = Math.max(50L, TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime()));
            try {
                outcome.srcMeta = srcFuture.get(remMs, TimeUnit.MILLISECONDS);
            } catch (TimeoutException te) {
                srcTimedOut = true;
                log.warn("Lineage source metadata exceeded {}ms timeout for project {}, degrading to DSL-only for fast render",
                        METADATA_FAST_TIMEOUT_MS, project.getId());
            } catch (Exception e) {
                log.warn("Lineage source metadata future failed: {}", e.getMessage());
            }
        }

        if (tgtFuture != null) {
            long remMs = Math.max(50L, TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime()));
            try {
                outcome.tgtMeta = tgtFuture.get(remMs, TimeUnit.MILLISECONDS);
            } catch (TimeoutException te) {
                tgtTimedOut = true;
                log.warn("Lineage target metadata exceeded {}ms timeout for project {}, degrading to DSL-only for fast render",
                        METADATA_FAST_TIMEOUT_MS, project.getId());
            } catch (Exception e) {
                log.warn("Lineage target metadata future failed: {}", e.getMessage());
            }
        }

        if (srcTimedOut || tgtTimedOut) {
            outcome.degraded = true;
            String which = (srcTimedOut && tgtTimedOut) ? "源库和目标库" : (srcTimedOut ? "源库" : "目标库");
            outcome.notice = which + "元数据查询超过 " + (METADATA_FAST_TIMEOUT_MS / 1000)
                    + " 秒，已优先基于映射配置秒开血缘（后台仍在预热缓存，稍后将自动补齐注释与必填缺口）";
        }
        return outcome;
    }

    private ProjectLineageGraph buildEmptyGraph(MigProject project) {
        ProjectLineageGraph g = new ProjectLineageGraph();
        g.setProjectId(String.valueOf(project.getId()));
        g.setProjectName(project.getName());
        g.setSourceSchema(project.getSourceSchema());
        g.setTargetSchema(project.getTargetSchema());
        g.setSummary(new LineageSummary());
        g.setSourceTables(Collections.<LineageTableNode>emptyList());
        g.setTargetTables(Collections.<LineageTableNode>emptyList());
        g.setJobs(Collections.<LineageJobNode>emptyList());
        g.setFieldEdges(Collections.<LineageFieldEdge>emptyList());
        g.setCrossJobLinks(Collections.<LineageCrossJobLink>emptyList());
        return g;
    }

    private String buildFingerprint(MigProject project, List<MigMappingJob> summaries) {
        StringBuilder sb = new StringBuilder(summaries.size() * 40 + 64);
        sb.append(project.getSourceDsId()).append('|').append(project.getSourceSchema())
                .append('|').append(project.getTargetDsId()).append('|').append(project.getTargetSchema())
                .append('|').append(summaries.size());
        for (MigMappingJob j : summaries) {
            sb.append(';').append(j.getId())
                    .append(':').append(j.getJobCode())
                    .append(':').append(j.getVersion())
                    .append(':').append(j.getEnabled())
                    .append(':').append(j.getUpdatedAt());
        }
        return sb.toString();
    }

    private static long elapsedMs(long startNs) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
    }

    private void traceExpressionSources(
            String expr,
            String primarySourceTable,
            Map<String, String> aliasToTable,
            Map<String, String> bareColToTable,
            Map<String, List<SourceColRef>> unionAliasToSources,
            Map<String, String> ctxVarExprs,
            boolean explodeEnabled,
            String explodeAlias,
            List<SourceColRef> explodeSourceRefs,
            String defaultKind,
            Set<String> visitedCtxVars,
            LinkedHashMap<String, TracedSourceRef> out) {
        if (!notBlank(expr)) return;
        String stripped = QUOTED_LITERAL_PATTERN.matcher(expr).replaceAll(" ");
        stripped = TGT_VAR_PATTERN.matcher(stripped).replaceAll(" ");

        Matcher ctxMatcher = CTX_VAR_PATTERN.matcher(stripped);
        while (ctxMatcher.find()) {
            String varName = ctxMatcher.group(1).toLowerCase();
            if (visitedCtxVars.add(varName)) {
                String cvExpr = ctxVarExprs.get(varName);
                if (notBlank(cvExpr)) {
                    traceExpressionSources(cvExpr, primarySourceTable, aliasToTable, bareColToTable,
                            unionAliasToSources, ctxVarExprs, explodeEnabled, explodeAlias, explodeSourceRefs,
                            "CTX_VAR", visitedCtxVars, out);
                }
            }
        }

        if (explodeEnabled && !explodeSourceRefs.isEmpty()) {
            Pattern itemPat = Pattern.compile("(?<![A-Za-z0-9_])\\$?" + Pattern.quote(explodeAlias) + "\\b");
            if (itemPat.matcher(stripped).find() || stripped.contains("$item")) {
                for (SourceColRef ref : explodeSourceRefs) {
                    putTraced(out, ref.table, ref.column, "EXPLODE");
                }
            }
        }

        Matcher qualMatcher = QUALIFIED_COL_PATTERN.matcher(stripped);
        while (qualMatcher.find()) {
            String alias = qualMatcher.group(1);
            String col = qualMatcher.group(2);
            if ("$ctx".equalsIgnoreCase(alias) || "ctx".equalsIgnoreCase(alias)
                    || "$tgt".equalsIgnoreCase(alias)) continue;
            String tbl = aliasToTable.get(alias.toLowerCase());
            if (tbl != null) {
                putTraced(out, tbl, col, defaultKind);
            }
        }

        Matcher bareMatcher = BARE_IDENT_PATTERN.matcher(stripped);
        while (bareMatcher.find()) {
            String ident = bareMatcher.group(1);
            String lower = ident.toLowerCase();
            if (EXPR_KEYWORDS.contains(lower) || aliasToTable.containsKey(lower)) continue;
            if (unionAliasToSources.containsKey(lower)) {
                for (SourceColRef ref : unionAliasToSources.get(lower)) {
                    putTraced(out, ref.table, ref.column, defaultKind);
                }
                continue;
            }
            String matchedTbl = bareColToTable.get(lower);
            if (matchedTbl != null) {
                putTraced(out, matchedTbl, ident, defaultKind);
            }
        }
    }

    private void putTraced(LinkedHashMap<String, TracedSourceRef> out, String table, String column, String kind) {
        if (!notBlank(table) || !notBlank(column)) return;
        String key = table.toLowerCase() + "." + column.toLowerCase();
        if (!out.containsKey(key)) {
            out.put(key, new TracedSourceRef(table, column, kind));
        }
    }

    private List<SourceColRef> resolveSourceColRefs(
            String rawSourceCol,
            String primarySourceTable,
            Map<String, String> aliasToTable,
            Map<String, String> bareColToTable,
            Map<String, List<SourceColRef>> unionAliasToSources) {
        if (!notBlank(rawSourceCol)) return Collections.emptyList();
        String sc = rawSourceCol.trim();
        int dotIdx = sc.indexOf('.');
        if (dotIdx > 0 && dotIdx < sc.length() - 1) {
            String alias = sc.substring(0, dotIdx).trim();
            String col = sc.substring(dotIdx + 1).trim();
            String tbl = aliasToTable.get(alias.toLowerCase());
            if (tbl == null) {
                tbl = primarySourceTable != null ? primarySourceTable : alias;
            }
            return Collections.singletonList(new SourceColRef(tbl, col));
        }
        List<SourceColRef> unionRefs = unionAliasToSources.get(sc.toLowerCase());
        if (unionRefs != null && !unionRefs.isEmpty()) {
            return unionRefs;
        }
        String tbl = bareColToTable.get(sc.toLowerCase());
        if (tbl == null) {
            tbl = primarySourceTable;
        }
        if (tbl == null) return Collections.emptyList();
        return Collections.singletonList(new SourceColRef(tbl, sc));
    }

    private void collectExpressionCrossLinks(
            String expr,
            MigMappingJob currentJob,
            Map<String, List<MigMappingJob>> idDomainProducers,
            Map<String, List<MigMappingJob>> targetTableProducers,
            List<LineageCrossJobLink> crossJobLinks,
            Set<String> crossLinkDedup,
            Set<String> jobDictCodes,
            Set<String> allDictCodes,
            Set<String> allIdDomains) {
        collectExpressionCrossLinks(expr, currentJob, idDomainProducers, targetTableProducers,
                crossJobLinks, crossLinkDedup, jobDictCodes, allDictCodes, allIdDomains, null, null, null);
    }

    private void collectExpressionCrossLinks(
            String expr,
            MigMappingJob currentJob,
            Map<String, List<MigMappingJob>> idDomainProducers,
            Map<String, List<MigMappingJob>> targetTableProducers,
            List<LineageCrossJobLink> crossJobLinks,
            Set<String> crossLinkDedup,
            Set<String> jobDictCodes,
            Set<String> allDictCodes,
            Set<String> allIdDomains,
            Set<String> foundIdDomains,
            Set<String> foundLookupTables,
            Set<String> foundSourceLookupTables) {
        if (!notBlank(expr)) return;

        Matcher idMatcher = ID_LOOKUP_PATTERN.matcher(expr);
        while (idMatcher.find()) {
            String domain = idMatcher.group(1).trim();
            if (!notBlank(domain)) continue;
            allIdDomains.add(domain);
            if (foundIdDomains != null) foundIdDomains.add(domain);
            List<MigMappingJob> producers = idDomainProducers.get(domain.toLowerCase());
            if (producers != null) {
                for (MigMappingJob prod : producers) {
                    if (!prod.getId().equals(currentJob.getId())) {
                        addCrossLink(crossJobLinks, crossLinkDedup, prod, currentJob, "ID_MAP", "idLookup:" + domain);
                    }
                }
            }
        }

        Matcher tgtMatcher = TARGET_LOOKUP_PATTERN.matcher(expr);
        while (tgtMatcher.find()) {
            String tbl = tgtMatcher.group(1).trim();
            if (!notBlank(tbl)) continue;
            if (foundLookupTables != null) foundLookupTables.add(tbl);
            addTargetLookupCrossLinks(tbl, "dbLookup", currentJob, targetTableProducers, crossJobLinks, crossLinkDedup);
        }

        List<LookupSqlRef> lookupSqlRefs = extractLookupSqlCalls(expr);
        for (LookupSqlRef ref : lookupSqlRefs) {
            List<String> sqlTables = extractTablesFromSql(ref.sql);
            for (String tbl : sqlTables) {
                if (!notBlank(tbl) || "DUAL".equalsIgnoreCase(tbl)) continue;
                if (ref.sourceSide) {
                    if (foundSourceLookupTables != null) foundSourceLookupTables.add(tbl);
                } else {
                    if (foundLookupTables != null) foundLookupTables.add(tbl);
                    addTargetLookupCrossLinks(tbl, ref.funcName, currentJob, targetTableProducers, crossJobLinks, crossLinkDedup);
                }
            }
        }

        Matcher dictMatcher = DICT_FUNC_PATTERN.matcher(expr);
        while (dictMatcher.find()) {
            String code = dictMatcher.group(1).trim();
            if (notBlank(code)) {
                jobDictCodes.add(code);
                allDictCodes.add(code);
            }
        }
    }

    private void addTargetLookupCrossLinks(
            String tbl,
            String funcPrefix,
            MigMappingJob currentJob,
            Map<String, List<MigMappingJob>> targetTableProducers,
            List<LineageCrossJobLink> crossJobLinks,
            Set<String> crossLinkDedup) {
        String tblLower = tbl.toLowerCase();
        List<MigMappingJob> producers = targetTableProducers.get(tblLower);
        if (producers == null && tblLower.contains(".")) {
            producers = targetTableProducers.get(tblLower.substring(tblLower.lastIndexOf('.') + 1));
        }
        if (producers != null) {
            for (MigMappingJob prod : producers) {
                if (!prod.getId().equals(currentJob.getId())) {
                    addCrossLink(crossJobLinks, crossLinkDedup, prod, currentJob, "TARGET_LOOKUP", funcPrefix + ":" + tbl);
                }
            }
        }
    }

    private List<String> extractSourceLookupTablesFromExpr(String expr) {
        List<LookupSqlRef> refs = extractLookupSqlCalls(expr);
        if (refs.isEmpty()) {
            return Collections.emptyList();
        }
        Set<String> tables = new LinkedHashSet<String>();
        for (LookupSqlRef ref : refs) {
            if (!ref.sourceSide) continue;
            for (String tbl : extractTablesFromSql(ref.sql)) {
                if (notBlank(tbl) && !"DUAL".equalsIgnoreCase(tbl)) {
                    tables.add(tbl);
                }
            }
        }
        return tables.isEmpty() ? Collections.<String>emptyList() : new ArrayList<String>(tables);
    }

    private static final class LookupSqlRef {
        final String funcName;
        final boolean sourceSide;
        final String sql;

        LookupSqlRef(String funcName, boolean sourceSide, String sql) {
            this.funcName = funcName;
            this.sourceSide = sourceSide;
            this.sql = sql;
        }
    }

    private static List<LookupSqlRef> extractLookupSqlCalls(String expr) {
        if (!notBlank(expr)) {
            return Collections.emptyList();
        }
        List<LookupSqlRef> out = new ArrayList<LookupSqlRef>();
        int len = expr.length();
        int i = 0;
        while (i < len) {
            char ch = expr.charAt(i);
            if (ch == '#' && i + 1 < len && expr.charAt(i + 1) == '#') {
                i += 2;
                while (i < len && expr.charAt(i) != '\n' && expr.charAt(i) != '\r') i++;
                continue;
            }
            if (ch == '\'' || ch == '"') {
                char q = ch;
                i++;
                while (i < len) {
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
            if (Character.isLetter(ch) || ch == '_' || ch == '$') {
                int start = i;
                i++;
                while (i < len && (Character.isLetterOrDigit(expr.charAt(i))
                        || expr.charAt(i) == '_' || expr.charAt(i) == '$')) {
                    i++;
                }
                String ident = expr.substring(start, i);
                if ("sourceSql".equals(ident) || "sourceRow".equals(ident)
                        || "targetSql".equals(ident) || "targetRow".equals(ident)) {
                    int p = i;
                    while (p < len && Character.isWhitespace(expr.charAt(p))) p++;
                    if (p < len && expr.charAt(p) == '(') {
                        int argStart = p + 1;
                        while (argStart < len && Character.isWhitespace(expr.charAt(argStart))) argStart++;
                        if (argStart < len && (expr.charAt(argStart) == '\'' || expr.charAt(argStart) == '"')) {
                            char q = expr.charAt(argStart);
                            StringBuilder sb = new StringBuilder();
                            int cur = argStart + 1;
                            boolean closed = false;
                            while (cur < len) {
                                char sc = expr.charAt(cur);
                                if (sc == '\\' && cur + 1 < len) {
                                    char nx = expr.charAt(cur + 1);
                                    if (nx == 'n') sb.append('\n');
                                    else if (nx == 'r') sb.append('\r');
                                    else if (nx == 't') sb.append('\t');
                                    else sb.append(nx);
                                    cur += 2;
                                    continue;
                                }
                                if (sc == q) {
                                    closed = true;
                                    cur++;
                                    break;
                                }
                                sb.append(sc);
                                cur++;
                            }
                            if (closed && notBlank(sb.toString())) {
                                boolean isSrc = "sourceSql".equals(ident) || "sourceRow".equals(ident);
                                out.add(new LookupSqlRef(ident, isSrc, sb.toString()));
                            }
                            i = cur;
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

    private void addCrossLink(List<LineageCrossJobLink> list,
                              Set<String> dedup,
                              MigMappingJob fromJob,
                              MigMappingJob toJob,
                              String kind,
                              String detail) {
        String key = fromJob.getId() + "->" + toJob.getId() + "|" + kind + "|" + (detail != null ? detail : "");
        if (!dedup.add(key)) return;
        LineageCrossJobLink link = new LineageCrossJobLink();
        link.setFromJobId(String.valueOf(fromJob.getId()));
        link.setFromJobCode(fromJob.getJobCode());
        link.setFromJobName(fromJob.getJobName());
        link.setToJobId(String.valueOf(toJob.getId()));
        link.setToJobCode(toJob.getJobCode());
        link.setToJobName(toJob.getJobName());
        link.setKind(kind);
        link.setDetail(detail);
        list.add(link);
    }

    private LineageFieldEdge buildBaseEdge(int seq,
                                           MigMappingJob job,
                                           MappingJobDsl.TargetTableSpec tgt,
                                           String tgtTable,
                                           String targetCol,
                                           MappingJobDsl.FieldMappingSpec fm,
                                           String mode,
                                           String routeCond,
                                           boolean explodeEnabled) {
        LineageFieldEdge edge = new LineageFieldEdge();
        edge.setId("le_" + seq);
        edge.setJobId(String.valueOf(job.getId()));
        edge.setJobCode(job.getJobCode());
        edge.setJobName(job.getJobName());
        edge.setEnabled(job.getEnabled() != null && job.getEnabled() == 1);
        edge.setTargetId(tgt.getTargetId());
        edge.setTargetTable(tgtTable);
        edge.setTargetCol(targetCol);
        edge.setMode(mode);
        edge.setExpr(fm.getExpr());
        edge.setDictCode(fm.getDictCode());
        edge.setConstVal(fm.getConstVal());
        edge.setDefaultVal(fm.getDefaultVal());
        edge.setOnExceedLen(fm.getOnExceedLen());
        edge.setTransforms(fm.getTransforms() != null ? new ArrayList<String>(fm.getTransforms()) : Collections.<String>emptyList());
        edge.setRouteCondition(routeCond);
        edge.setExplodeEnabled(explodeEnabled);
        return edge;
    }

    private static String resolveSchema(String explicitSchema, String defaultSchema) {
        if (notBlank(explicitSchema)) return explicitSchema.trim();
        return notBlank(defaultSchema) ? defaultSchema.trim() : null;
    }

    private static void addSchemaTable(Map<String, Set<String>> map, String schema, String table) {
        if (!notBlank(table)) return;
        String cleanTable = table.trim();
        String effSchema = schema;
        int dot = cleanTable.indexOf('.');
        if (dot > 0 && dot < cleanTable.length() - 1) {
            effSchema = cleanTable.substring(0, dot).trim();
            cleanTable = cleanTable.substring(dot + 1).trim();
        }
        String sKey = notBlank(effSchema) ? effSchema.trim() : "";
        map.computeIfAbsent(sKey, k -> new LinkedHashSet<String>()).add(cleanTable);
    }

    private static String formatTableNodeName(String explicitSchema, String defaultSchema, String table) {
        if (!notBlank(table)) return "";
        String t = table.trim();
        if (t.contains(".")) return t;
        if (notBlank(explicitSchema) && (!notBlank(defaultSchema) || !explicitSchema.trim().equalsIgnoreCase(defaultSchema.trim()))) {
            return explicitSchema.trim() + "." + t;
        }
        return t;
    }

    private static String schemaTableAccKey(String schema, String tableName) {
        String t = tableName.trim().toLowerCase();
        if (t.contains(".")) {
            return t;
        }
        return notBlank(schema) ? (schema.trim().toLowerCase() + "." + t) : t;
    }

    private void registerTableColumns(String schema,
                                      String tableName,
                                      Map<String, TableMeta> metaByKey,
                                      Map<String, String> bareColToTable) {
        if (!notBlank(tableName)) return;
        String key = schemaTableAccKey(schema, tableName);
        TableMeta meta = metaByKey.get(key);
        if (meta == null) {
            meta = metaByKey.get(tableName.trim().toLowerCase());
        }
        if (meta == null || meta.getColumns() == null) return;
        for (ColumnMeta c : meta.getColumns()) {
            if (c != null && notBlank(c.getName())) {
                String lower = c.getName().trim().toLowerCase();
                if (!bareColToTable.containsKey(lower)) {
                    bareColToTable.put(lower, tableName);
                }
            }
        }
    }

    private TableAccumulator ensureTableAcc(Map<String, TableAccumulator> map,
                                            String schema,
                                            String tableName,
                                            Map<String, TableMeta> metaByKey) {
        String key = schemaTableAccKey(schema, tableName);
        TableAccumulator acc = map.get(key);
        if (acc != null) return acc;

        acc = new TableAccumulator();
        TableMeta meta = metaByKey.get(key);
        if (meta == null) {
            meta = metaByKey.get(tableName.trim().toLowerCase());
        }
        if (tableName.contains(".")) {
            acc.tableName = tableName;
        } else {
            acc.tableName = meta != null && notBlank(meta.getTableName()) ? meta.getTableName() : tableName;
        }
        acc.comment = meta != null ? meta.getComment() : null;
        if (meta != null && meta.getColumns() != null) {
            for (ColumnMeta cm : meta.getColumns()) {
                if (cm == null || !notBlank(cm.getName())) continue;
                LineageColumnNode cn = acc.ensureColumn(cm.getName());
                cn.setComment(cm.getComment());
                cn.setNativeType(formatType(cm));
                cn.setCanonicalType(cm.getCanonicalType() != null ? cm.getCanonicalType().name() : null);
                cn.setPrimaryKey(cm.isPrimaryKey());
                cn.setNullable(cm.isNullable());
                cn.setAutoIncrement(cm.isAutoIncrement());
                cn.setDefaultValue(cm.getDefaultValue());
            }
        }
        map.put(key, acc);
        return acc;
    }

    private String formatType(ColumnMeta cm) {
        if (!notBlank(cm.getNativeType())) return "";
        String base = cm.getNativeType();
        if (base.contains("(")) return base;
        if (cm.getPrecision() > 0 && cm.getScale() > 0) {
            return base + "(" + cm.getPrecision() + "," + cm.getScale() + ")";
        }
        if (cm.getLength() > 0) {
            return base + "(" + cm.getLength() + ")";
        }
        return base;
    }

    private Map<String, TableMeta> inspectSchemaTablesSafe(Long dsId, Map<String, Set<String>> tablesBySchema, boolean forceRefresh) {
        Map<String, TableMeta> out = new HashMap<String, TableMeta>();
        if (dsId == null || tablesBySchema == null || tablesBySchema.isEmpty()) return out;
        for (Map.Entry<String, Set<String>> entry : tablesBySchema.entrySet()) {
            String sc = notBlank(entry.getKey()) ? entry.getKey().trim() : null;
            Set<String> tbls = entry.getValue();
            if (tbls == null || tbls.isEmpty()) continue;
            Map<String, TableMeta> part = inspectTablesSafe(dsId, sc, tbls, forceRefresh);
            for (Map.Entry<String, TableMeta> pe : part.entrySet()) {
                if (pe.getValue() == null) continue;
                String tblLow = pe.getKey().toLowerCase();
                if (notBlank(sc)) {
                    out.put(sc.toLowerCase() + "." + tblLow, pe.getValue());
                }
                out.putIfAbsent(tblLow, pe.getValue());
            }
        }
        return out;
    }

    private Map<String, TableMeta> inspectTablesSafe(Long dsId, String schema, Collection<String> tables, boolean forceRefresh) {
        Map<String, TableMeta> out = new HashMap<String, TableMeta>();
        if (dsId == null || tables == null || tables.isEmpty()) return out;
        try {
            Map<String, TableMeta> raw = metadataService.inspectTablesBatch(dsId, schema, tables, forceRefresh, true);
            if (raw != null) {
                for (Map.Entry<String, TableMeta> e : raw.entrySet()) {
                    if (e.getValue() != null) {
                        out.put(e.getKey().toLowerCase(), e.getValue());
                        if (notBlank(e.getValue().getTableName())) {
                            out.put(e.getValue().getTableName().toLowerCase(), e.getValue());
                        }
                    }
                }
            }
        } catch (Exception e) {
            log.warn("Lineage metadata inspect degraded for dsId={}, schema={}: {}", dsId, schema, e.getMessage());
        }
        return out;
    }

    private List<String> extractTablesFromSql(String sql) {
        List<String> tables = new ArrayList<String>();
        if (!notBlank(sql)) return tables;
        String cleaned = SQL_BLOCK_COMMENT.matcher(sql).replaceAll(" ");
        cleaned = SQL_LINE_COMMENT.matcher(cleaned).replaceAll(" ");
        cleaned = QUOTED_LITERAL_PATTERN.matcher(cleaned).replaceAll("''");
        Matcher clauseMatcher = SQL_TABLE_CLAUSE_PATTERN.matcher(cleaned);
        while (clauseMatcher.find()) {
            String clause = clauseMatcher.group(1);
            if (!notBlank(clause)) continue;
            String[] parts = clause.split(",");
            for (String p : parts) {
                String trimmed = p.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("(")) continue;
                Matcher m = SQL_TABLE_IDENT_PATTERN.matcher(trimmed);
                if (m.find()) {
                    String tbl = m.group(1);
                    if (notBlank(tbl) && !tables.contains(tbl)) {
                        tables.add(tbl);
                    }
                }
            }
        }
        return tables;
    }

    private MappingJobDsl parseDslQuietly(String raw) {
        if (!notBlank(raw)) return null;
        try {
            return objectMapper.readValue(raw, MappingJobDsl.class);
        } catch (Exception e) {
            log.warn("Failed to parse job DSL in lineage analysis: {}", e.getMessage());
            return null;
        }
    }

    private List<String> resolveDependsOn(MigMappingJob job, MappingJobDsl dsl) {
        Set<String> deps = new LinkedHashSet<String>();
        if (dsl != null && dsl.getDependsOn() != null) {
            for (String d : dsl.getDependsOn()) {
                if (notBlank(d)) deps.add(d.trim());
            }
        }
        if (notBlank(job.getDependsOnJson())) {
            try {
                List<String> list = objectMapper.readValue(job.getDependsOnJson(), new TypeReference<List<String>>() {});
                if (list != null) {
                    for (String d : list) {
                        if (notBlank(d)) deps.add(d.trim());
                    }
                }
            } catch (Exception ignored) {
            }
        }
        return new ArrayList<String>(deps);
    }

    private static boolean notBlank(String s) {
        return s != null && !s.trim().isEmpty();
    }

    private static class CachedLineageEntry {
        final String fingerprint;
        final ProjectLineageGraph graph;
        final long expireAt;

        CachedLineageEntry(String fingerprint, ProjectLineageGraph graph, long expireAt) {
            this.fingerprint = fingerprint;
            this.graph = graph;
            this.expireAt = expireAt;
        }
    }

    private static class MetaFetchOutcome {
        Map<String, TableMeta> srcMeta = new HashMap<String, TableMeta>();
        Map<String, TableMeta> tgtMeta = new HashMap<String, TableMeta>();
        boolean degraded = false;
        String notice = null;
    }

    private static class ParsedJob {
        MigMappingJob job;
        MappingJobDsl dsl;
        List<String> dependsOn;
    }

    private static class SourceColRef {
        final String table;
        final String column;

        SourceColRef(String table, String column) {
            this.table = table;
            this.column = column;
        }
    }

    private static class TracedSourceRef {
        final String table;
        final String column;
        final String kind;

        TracedSourceRef(String table, String column, String kind) {
            this.table = table;
            this.column = column;
            this.kind = kind;
        }
    }

    private static class TableAccumulator {
        String tableName;
        String comment;
        Set<String> jobIds = new LinkedHashSet<String>();
        Map<String, LineageColumnNode> columnsByLower = new LinkedHashMap<String, LineageColumnNode>();

        LineageColumnNode ensureColumn(String name) {
            String key = name.toLowerCase();
            LineageColumnNode node = columnsByLower.get(key);
            if (node == null) {
                node = new LineageColumnNode();
                node.setName(name);
                node.setNullable(true);
                columnsByLower.put(key, node);
            }
            return node;
        }

        LineageTableNode toNode(boolean isTarget, boolean trimWideTables) {
            LineageTableNode tn = new LineageTableNode();
            tn.setTableName(tableName);
            tn.setComment(comment);
            tn.setJobIds(new ArrayList<String>(jobIds));
            Collection<LineageColumnNode> allCols = columnsByLower.values();
            int mappedCols = 0;
            int unmappedRequired = 0;
            List<LineageColumnNode> kept = new ArrayList<LineageColumnNode>(
                    trimWideTables ? Math.min(allCols.size(), 64) : allCols.size());
            int unmappedPreviewKept = 0;

            for (LineageColumnNode c : allCols) {
                boolean isMapped = c.getMappedCount() > 0;
                boolean isReqGap = isTarget && !isMapped && !c.isNullable()
                        && !c.isAutoIncrement() && !notBlank(c.getDefaultValue());
                if (isMapped) {
                    mappedCols++;
                    kept.add(c);
                } else if (isReqGap) {
                    unmappedRequired++;
                    kept.add(c);
                } else if (!trimWideTables || c.isPrimaryKey() || unmappedPreviewKept < MAX_UNMAPPED_PREVIEW_COLS_PER_TABLE) {
                    kept.add(c);
                    unmappedPreviewKept++;
                }
            }
            tn.setColumns(kept);
            tn.setMappedColumnCount(mappedCols);
            tn.setTotalColumnCount(allCols.size());
            tn.setUnmappedRequiredCount(unmappedRequired);
            return tn;
        }
    }

    @Data
    public static class ProjectLineageGraph {
        private String projectId;
        private String projectName;
        private String sourceSchema;
        private String targetSchema;
        private LineageSummary summary;
        private List<LineageTableNode> sourceTables;
        private List<LineageTableNode> targetTables;
        private List<LineageJobNode> jobs;
        private List<LineageFieldEdge> fieldEdges;
        private List<LineageCrossJobLink> crossJobLinks;
        private boolean metadataDegraded;
        private String metadataNotice;
        private boolean fromCache;
        private long elapsedMs;
    }

    @Data
    public static class LineageSummary {
        private int sourceTableCount;
        private int targetTableCount;
        private int jobCount;
        private int enabledJobCount;
        private int fieldEdgeCount;
        private int crossJobLinkCount;
        private int dictUsageCount;
        private int exprCount;
        private int idMapDomainCount;
        private int unmappedRequiredTargetCols;
    }

    @Data
    public static class LineageTableNode {
        private String tableName;
        private String comment;
        private List<String> jobIds;
        private List<LineageColumnNode> columns;
        private int mappedColumnCount;
        private int totalColumnCount;
        private int unmappedRequiredCount;
    }

    @Data
    public static class LineageColumnNode {
        private String name;
        private String comment;
        private String nativeType;
        private String canonicalType;
        private boolean primaryKey;
        private boolean nullable;
        private boolean autoIncrement;
        private String defaultValue;
        private int mappedCount;
    }

    @Data
    public static class LineageJobNode {
        private String jobId;
        private String jobCode;
        private String jobName;
        private String mappingType;
        private String sourceMode;
        private boolean enabled;
        private List<String> dependsOn;
        private List<String> sourceTables;
        private List<String> targetTables;
        private String idMapDomain;
        private List<String> dictCodes;
        private int fieldCount;
        private boolean hasRouteCondition;
        private boolean hasRowExplode;
        private boolean hasCustomSql;
    }

    @Data
    public static class LineageFieldEdge {
        private String id;
        private String jobId;
        private String jobCode;
        private String jobName;
        private boolean enabled;
        private String targetId;
        private String sourceTable;
        private String sourceCol;
        private String targetTable;
        private String targetCol;
        private String mode;
        private String referenceKind;
        private String expr;
        private String dictCode;
        private String constVal;
        private String defaultVal;
        private String onExceedLen;
        private List<String> transforms;
        private String routeCondition;
        private boolean explodeEnabled;
        private String idMapDomain;
    }

    @Data
    public static class LineageCrossJobLink {
        private String fromJobId;
        private String fromJobCode;
        private String fromJobName;
        private String toJobId;
        private String toJobCode;
        private String toJobName;
        private String kind; // DEPENDS_ON / ID_MAP / TARGET_LOOKUP
        private String detail;
    }
}
