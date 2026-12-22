package com.company.migrator.service;

import com.company.migrator.common.BizException;
import com.company.migrator.common.ErrorCode;
import com.company.migrator.datasource.DynamicDataSourceManager;
import com.company.migrator.dto.dsl.MappingJobDsl;
import com.company.migrator.entity.MigDatasource;
import com.company.migrator.entity.MigMappingJob;
import com.company.migrator.entity.MigProject;
import com.company.migrator.spi.DbDialect;
import com.company.migrator.spi.DialectRegistry;
import com.company.migrator.spi.SqlQuoter;
import com.company.migrator.spi.TypeMapper;
import com.company.migrator.spi.model.CanonicalType;
import com.company.migrator.spi.model.ColumnMeta;
import com.company.migrator.spi.model.TableMeta;
import com.company.migrator.spi.model.TableSummary;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import lombok.Data;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

/**
 * High-performance two-phase Implicit Foreign Key Discovery & Orphan Data Radar engine.
 *
 * <p>Phase 1 performs zero-DB-I/O in-memory candidate recall and pruning based on metadata,
 * naming patterns, abbreviation matching, comment semantics, and canonical type compatibility.
 * Phase 2 samples each involved source table AT MOST ONCE in parallel via controlPlaneIoExecutor
 * and verifies any uncached values with batched IN lookups to compute exact sample inclusion
 * and orphan ratios.</p>
 */
@Service
public class ImplicitFkDiscoveryService {
    private static final Logger log = LoggerFactory.getLogger(ImplicitFkDiscoveryService.class);

    private static final long CACHE_TTL_MS = 5 * 60 * 1000L; // 5 minutes
    private static final int MAX_CACHE_ENTRIES = 128;
    private static final int DEFAULT_SAMPLE_SIZE = 300;
    private static final int MIN_SAMPLE_SIZE = 50;
    private static final int MAX_SAMPLE_SIZE = 1000;
    private static final double DEFAULT_MIN_CONFIDENCE = 0.55;
    private static final int MAX_TABLES_FULL_SCAN = 250;
    private static final int MAX_PARENTS_PER_CHILD_COL = 3;
    private static final int MAX_CANDIDATES_PER_CHILD_TABLE = 15;
    private static final int MAX_TOTAL_CANDIDATES = 120;
    private static final int IN_BATCH_SIZE = 200;
    private static final int SAMPLE_QUERY_TIMEOUT_SEC = 10;
    private static final int IN_QUERY_TIMEOUT_SEC = 8;
    private static final int ORPHAN_QUERY_TIMEOUT_SEC = 15;
    private static final int ORPHAN_COUNT_CAP = 100000;
    private static final int MAX_CONCURRENT_SAMPLING = 6;
    private static final int JDBC_META_FALLBACK_TABLE_CAP = 80;

    private static final String[] TABLE_PREFIXES = new String[]{
            "T_", "TB_", "TBL_", "SYS_", "OLD_", "BIZ_", "MIG_", "ODS_", "DWD_", "DIM_",
            "BASE_", "CORE_", "APP_", "PUB_", "TMP_", "HIS_", "LOG_", "M_", "C_"
    };

    private static final String[] KEY_SUFFIXES = new String[]{
            "_UUID", "_GUID", "_CODE", "_ID", "_NO", "_NUM", "_KEY", "_UID", "_PK", "_FK", "_REF"
    };

    private static final Set<String> GENERIC_KEY_NAMES = new HashSet<String>(Arrays.asList(
            "ID", "UUID", "GUID", "CODE", "NO", "KEY", "PK", "SEQ", "UID"
    ));

    private static final Set<String> EXCLUDED_CHILD_COL_NAMES = new HashSet<String>(Arrays.asList(
            "CREATED_AT", "CREATE_TIME", "UPDATED_AT", "UPDATE_TIME", "DELETED", "DEL_FLAG",
            "IS_DELETED", "VERSION", "SORT", "SORT_ORDER", "ORDER_NUM", "STATUS", "STATE",
            "ENABLED", "DISABLED", "REMARK", "MEMO", "NOTE", "DESCRIPTION", "DESC",
            "CREATED_BY_NAME", "UPDATED_BY_NAME"
    ));

    private static final Set<String> COMMENT_STOP_WORDS = new HashSet<String>(Arrays.asList(
            "表", "信息", "数据", "记录", "明细", "列表", "管理", "系统", "基础", "主表", "子表",
            "字段", "编号", "标识", "主键", "外键", "所属", "关联", "对应", "名称", "类型", "状态",
            "table", "info", "data", "record", "detail", "list", "id", "code", "no", "key", "fk", "pk"
    ));

    private static final Map<String, String> ABBREV_CANONICAL = buildAbbrevMap();
    private static final Pattern CN_TOKEN_PATTERN = Pattern.compile("[\\u4e00-\\u9fa5]{2,6}");
    private static final Pattern EN_TOKEN_PATTERN = Pattern.compile("[A-Za-z][A-Za-z0-9]{1,}");

    private final ProjectService projectService;
    private final DatasourceService datasourceService;
    private final MetadataService metadataService;
    private final MappingJobService mappingJobService;
    private final DynamicDataSourceManager dsManager;
    private final DialectRegistry dialectRegistry;
    private final AuditLogService auditLogService;
    private final ObjectMapper objectMapper;

    private final Map<String, CacheEntry> discoverCache = new ConcurrentHashMap<String, CacheEntry>();

    @Autowired(required = false)
    @Qualifier("controlPlaneIoExecutor")
    private ExecutorService sharedIoExecutor;

    public ImplicitFkDiscoveryService(ProjectService projectService,
                                      DatasourceService datasourceService,
                                      MetadataService metadataService,
                                      MappingJobService mappingJobService,
                                      DynamicDataSourceManager dsManager,
                                      DialectRegistry dialectRegistry,
                                      AuditLogService auditLogService,
                                      ObjectMapper objectMapper) {
        this.projectService = projectService;
        this.datasourceService = datasourceService;
        this.metadataService = metadataService;
        this.mappingJobService = mappingJobService;
        this.dsManager = dsManager;
        this.dialectRegistry = dialectRegistry;
        this.auditLogService = auditLogService;
        this.objectMapper = objectMapper;
    }

    private static Map<String, String> buildAbbrevMap() {
        Map<String, String> m = new HashMap<String, String>();
        putAbbrev(m, "DEPT", "DEPARTMENT");
        putAbbrev(m, "CUST", "CUSTOMER");
        putAbbrev(m, "ORG", "ORGANIZATION");
        putAbbrev(m, "EMP", "EMPLOYEE");
        putAbbrev(m, "PROD", "PRODUCT");
        putAbbrev(m, "CAT", "CATEGORY");
        putAbbrev(m, "CATE", "CATEGORY");
        putAbbrev(m, "ACC", "ACCOUNT");
        putAbbrev(m, "ACCT", "ACCOUNT");
        putAbbrev(m, "DOC", "DOCUMENT");
        putAbbrev(m, "PROJ", "PROJECT");
        putAbbrev(m, "PRJ", "PROJECT");
        putAbbrev(m, "DICT", "DICTIONARY");
        putAbbrev(m, "MSG", "MESSAGE");
        putAbbrev(m, "CFG", "CONFIG");
        putAbbrev(m, "CONF", "CONFIG");
        putAbbrev(m, "INV", "INVOICE");
        putAbbrev(m, "SUPP", "SUPPLIER");
        putAbbrev(m, "MERCH", "MERCHANT");
        putAbbrev(m, "USR", "USER");
        putAbbrev(m, "ORD", "ORDER");
        putAbbrev(m, "COMP", "COMPANY");
        putAbbrev(m, "CORP", "COMPANY");
        putAbbrev(m, "ADDR", "ADDRESS");
        putAbbrev(m, "REC", "RECORD");
        putAbbrev(m, "TXN", "TRANSACTION");
        putAbbrev(m, "GRP", "GROUP");
        putAbbrev(m, "MGR", "MANAGER");
        putAbbrev(m, "AUTH", "AUTHORITY");
        putAbbrev(m, "PERM", "PERMISSION");
        putAbbrev(m, "REG", "REGION");
        putAbbrev(m, "PROV", "PROVINCE");
        putAbbrev(m, "MCH", "MERCHANT");
        putAbbrev(m, "WARE", "WAREHOUSE");
        putAbbrev(m, "WH", "WAREHOUSE");
        putAbbrev(m, "SKU", "SKU");
        putAbbrev(m, "SPU", "SPU");
        return Collections.unmodifiableMap(m);
    }

    private static void putAbbrev(Map<String, String> m, String shortForm, String fullForm) {
        m.put(shortForm, fullForm);
        m.put(fullForm, fullForm);
    }

    public int evictProjectCache(Long projectId) {
        if (projectId == null) {
            return 0;
        }
        int evicted = 0;
        String prefix = projectId + "|";
        for (String key : new ArrayList<String>(discoverCache.keySet())) {
            if (key.startsWith(prefix) && discoverCache.remove(key) != null) {
                evicted++;
            }
        }
        return evicted;
    }

    public Set<Long> evictAllProjectIds() {
        Set<Long> evicted = new HashSet<Long>();
        for (String key : new ArrayList<String>(discoverCache.keySet())) {
            if (discoverCache.remove(key) != null && key != null) {
                int sep = key.indexOf('|');
                if (sep > 0) {
                    try {
                        evicted.add(Long.valueOf(key.substring(0, sep)));
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
        }
        discoverCache.clear();
        return evicted;
    }

    public int evictAllCaches() {
        int evicted = 0;
        for (String key : new ArrayList<String>(discoverCache.keySet())) {
            if (discoverCache.remove(key) != null) {
                evicted++;
            }
        }
        discoverCache.clear();
        return evicted;
    }

    /**
     * Two-phase implicit foreign key discovery with 5-minute fingerprint caching.
     */
    public DiscoverResponse discover(Long projectId, DiscoverRequest req) {
        long t0 = System.currentTimeMillis();
        MigProject project = projectService.getById(projectId);
        if (project.getSourceDsId() == null) {
            throw new BizException(ErrorCode.INVALID_PARAM, "当前项目尚未配置源数据源");
        }

        int sampleSize = clampInt(req != null && req.getSampleSize() != null ? req.getSampleSize() : DEFAULT_SAMPLE_SIZE,
                MIN_SAMPLE_SIZE, MAX_SAMPLE_SIZE);
        double minConfidence = clampDouble(req != null && req.getMinConfidence() != null ? req.getMinConfidence() : DEFAULT_MIN_CONFIDENCE,
                0.10, 0.99);
        boolean onlyMappedTables = req == null || req.getOnlyMappedTables() == null || req.getOnlyMappedTables().booleanValue();
        boolean forceRefresh = req != null && Boolean.TRUE.equals(req.getForceRefresh());

        MigDatasource sourceDs = datasourceService.getEntityRaw(project.getSourceDsId());
        String effectiveSchema = resolveEffectiveSchema(project.getSourceSchema(), sourceDs.getDefaultSchema());
        List<MigMappingJob> jobs = mappingJobService.listByProject(projectId);

        String cacheKey = buildCacheKey(projectId, sourceDs.getId(), effectiveSchema, jobs,
                sampleSize, minConfidence, onlyMappedTables);
        if (!forceRefresh) {
            CacheEntry hit = discoverCache.get(cacheKey);
            if (hit != null && hit.expiresAt > System.currentTimeMillis()) {
                return copyForCacheHit(hit.response, System.currentTimeMillis() - t0);
            }
        }

        ProjectJobIndex jobIndex = buildProjectJobIndex(jobs);

        // Determine candidate tables to inspect
        List<String> targetTableNames = new ArrayList<String>();
        boolean tableListTruncated = false;
        if (onlyMappedTables) {
            targetTableNames.addAll(jobIndex.mappedTableOriginalNames.values());
        } else {
            List<TableSummary> allTables = metadataService.listTables(sourceDs.getId(), effectiveSchema, forceRefresh);
            // Prioritize mapped tables first, then tables with estimatedRows > 0
            List<TableSummary> sorted = new ArrayList<TableSummary>(allTables);
            Collections.sort(sorted, new Comparator<TableSummary>() {
                @Override
                public int compare(TableSummary a, TableSummary b) {
                    boolean aMapped = a.getTableName() != null && jobIndex.tableToJobs.containsKey(a.getTableName().trim().toUpperCase(Locale.ROOT));
                    boolean bMapped = b.getTableName() != null && jobIndex.tableToJobs.containsKey(b.getTableName().trim().toUpperCase(Locale.ROOT));
                    if (aMapped != bMapped) {
                        return aMapped ? -1 : 1;
                    }
                    long aRows = a.getEstimatedRows() != null ? a.getEstimatedRows().longValue() : -1L;
                    long bRows = b.getEstimatedRows() != null ? b.getEstimatedRows().longValue() : -1L;
                    int cmp = Long.compare(bRows, aRows);
                    if (cmp != 0) {
                        return cmp;
                    }
                    String an = a.getTableName() != null ? a.getTableName() : "";
                    String bn = b.getTableName() != null ? b.getTableName() : "";
                    return an.compareToIgnoreCase(bn);
                }
            });
            for (TableSummary ts : sorted) {
                if (ts == null || isBlank(ts.getTableName())) {
                    continue;
                }
                if (targetTableNames.size() >= MAX_TABLES_FULL_SCAN) {
                    tableListTruncated = true;
                    break;
                }
                targetTableNames.add(ts.getTableName().trim());
            }
        }

        DiscoverResponse resp = new DiscoverResponse();
        resp.setProjectId(projectId);
        resp.setSourceSchema(effectiveSchema);
        resp.setSourceDbType(sourceDs.getDbType());
        resp.setOnlyMappedTables(onlyMappedTables);
        resp.setSampleSize(sampleSize);
        resp.setMinConfidence(minConfidence);
        resp.setFromCache(false);
        resp.setTableListTruncated(tableListTruncated);

        if (targetTableNames.isEmpty()) {
            resp.setTotalTablesScanned(0);
            resp.setElapsedMs(System.currentTimeMillis() - t0);
            putDiscoverCache(cacheKey, resp);
            return resp;
        }

        // Batch inspect metadata in 1-2 catalog RTTs
        Map<String, TableMeta> rawBatch = metadataService.inspectTablesBatch(
                sourceDs.getId(), effectiveSchema, targetTableNames, forceRefresh);
        Map<String, TableMeta> metaByUpper = new LinkedHashMap<String, TableMeta>();
        for (TableMeta tm : rawBatch.values()) {
            if (tm != null && !isBlank(tm.getTableName()) && tm.getColumns() != null && !tm.getColumns().isEmpty()) {
                metaByUpper.put(tm.getTableName().trim().toUpperCase(Locale.ROOT), tm);
            }
        }
        resp.setTotalTablesScanned(metaByUpper.size());

        if (metaByUpper.isEmpty()) {
            resp.setElapsedMs(System.currentTimeMillis() - t0);
            putDiscoverCache(cacheKey, resp);
            return resp;
        }

        // Detect existing physical FKs cleanly (single JDBC connection, fast best-effort)
        Set<String> physicalFkKeys = loadPhysicalForeignKeys(sourceDs, effectiveSchema, metaByUpper);

        // ============================================================
        // PHASE 1: Pure In-Memory 0-DB-I/O Candidate Recall & Pruning
        // ============================================================
        List<CandidatePair> phase1Candidates = recallCandidatesPhase1(metaByUpper, physicalFkKeys);
        resp.setPhase1CandidateCount(phase1Candidates.size());

        if (phase1Candidates.isEmpty()) {
            resp.setElapsedMs(System.currentTimeMillis() - t0);
            putDiscoverCache(cacheKey, resp);
            return resp;
        }

        // ============================================================
        // PHASE 2: Concurrent Single-Pass Sampling (1 query per table)
        //          + Batched IN Verification for unexhausted parents
        // ============================================================
        DbDialect dialect = dialectRegistry.get(sourceDs.getDbType());
        Map<String, Set<String>> requiredColsByTable = new LinkedHashMap<String, Set<String>>();
        for (CandidatePair cp : phase1Candidates) {
            addRequiredCol(requiredColsByTable, cp.childTableUpper, cp.childCol.getName());
            addRequiredCol(requiredColsByTable, cp.parentTableUpper, cp.parentCol.getName());
        }

        AtomicInteger samplingQueryCounter = new AtomicInteger(0);
        Map<String, TableSampleData> tableSamples = sampleTablesConcurrently(
                sourceDs, dialect, effectiveSchema, metaByUpper, requiredColsByTable, sampleSize, samplingQueryCounter);

        resp.setTablesSampledCount(requiredColsByTable.size());
        resp.setSamplingQueryCount(samplingQueryCounter.get());

        // Identify all missed child values needing batched IN verification on unexhausted parent tables
        Map<String, ParentLookupTask> parentLookups = new LinkedHashMap<String, ParentLookupTask>();
        for (CandidatePair cp : phase1Candidates) {
            TableSampleData childData = tableSamples.get(cp.childTableUpper);
            TableSampleData parentData = tableSamples.get(cp.parentTableUpper);
            if (childData == null || parentData == null) {
                continue;
            }
            ColumnSampleData childColSample = childData.columns.get(cp.childCol.getName().toUpperCase(Locale.ROOT));
            ColumnSampleData parentColSample = parentData.columns.get(cp.parentCol.getName().toUpperCase(Locale.ROOT));
            if (childColSample == null || childColSample.normToRaw.isEmpty()) {
                continue;
            }
            if (parentData.exhausted) {
                continue; // Parent table was completely read in Phase 2 single-pass; no IN query needed!
            }
            Set<String> parentKeys = parentColSample != null ? parentColSample.normToRaw.keySet() : Collections.<String>emptySet();
            List<String> missed = new ArrayList<String>();
            for (String childKey : childColSample.normToRaw.keySet()) {
                if (!parentKeys.contains(childKey)) {
                    missed.add(childKey);
                }
            }
            if (!missed.isEmpty()) {
                String pKey = cp.parentTableUpper + "\u0000" + cp.parentCol.getName().toUpperCase(Locale.ROOT);
                ParentLookupTask task = parentLookups.get(pKey);
                if (task == null) {
                    task = new ParentLookupTask(cp.parentMeta, cp.parentCol);
                    parentLookups.put(pKey, task);
                }
                for (String mk : missed) {
                    if (!task.probeNormToRaw.containsKey(mk)) {
                        task.probeNormToRaw.put(mk, childColSample.normToRaw.get(mk));
                    }
                }
            }
        }

        AtomicInteger inQueryCounter = new AtomicInteger(0);
        Map<String, Set<String>> verifiedParentHits = executeBatchedParentLookups(
                sourceDs, dialect, effectiveSchema, parentLookups, inQueryCounter);
        resp.setInVerificationQueryCount(inQueryCounter.get());

        // Score, filter, resolve conflicts per (childTable, childCol), and link with project DAG
        List<ImplicitFkRelation> rawRelations = new ArrayList<ImplicitFkRelation>();
        for (CandidatePair cp : phase1Candidates) {
            TableSampleData childData = tableSamples.get(cp.childTableUpper);
            TableSampleData parentData = tableSamples.get(cp.parentTableUpper);
            ColumnSampleData childColSample = childData != null
                    ? childData.columns.get(cp.childCol.getName().toUpperCase(Locale.ROOT)) : null;
            ColumnSampleData parentColSample = parentData != null
                    ? parentData.columns.get(cp.parentCol.getName().toUpperCase(Locale.ROOT)) : null;

            int childDistinct = childColSample != null ? childColSample.normToRaw.size() : 0;
            int parentDistinct = parentColSample != null ? parentColSample.normToRaw.size() : 0;

            if (childDistinct == 0 && !cp.physicalFk) {
                continue;
            }

            Set<String> parentKeys = parentColSample != null
                    ? parentColSample.normToRaw.keySet() : Collections.<String>emptySet();
            String pLookupKey = cp.parentTableUpper + "\u0000" + cp.parentCol.getName().toUpperCase(Locale.ROOT);
            Set<String> extraHits = verifiedParentHits.get(pLookupKey);

            int matched = 0;
            List<String> orphanPreview = new ArrayList<String>();
            if (childColSample != null) {
                for (String ck : childColSample.normToRaw.keySet()) {
                    if (parentKeys.contains(ck) || (extraHits != null && extraHits.contains(ck))) {
                        matched++;
                    } else if (orphanPreview.size() < 5) {
                        orphanPreview.add(ck);
                    }
                }
            }

            int orphanSampleCnt = Math.max(0, childDistinct - matched);
            double inclusionRatio = childDistinct > 0 ? round4((double) matched / childDistinct) : (cp.physicalFk ? 1.0 : 0.0);
            double orphanRatio = childDistinct > 0 ? round4(1.0 - inclusionRatio) : 0.0;

            // Guard against trivial 1-value flag coincidence when naming signal is weak
            double effectiveNaming = cp.namingScore;
            if (!cp.physicalFk && childDistinct == 1 && parentDistinct <= 2 && effectiveNaming < 0.70) {
                effectiveNaming = effectiveNaming * 0.6;
            }

            double confidence = round4(0.45 * effectiveNaming + 0.55 * inclusionRatio);
            if (cp.physicalFk && childDistinct == 0) {
                confidence = round4(Math.max(0.90, effectiveNaming));
            }
            if (!cp.physicalFk && (confidence < minConfidence || inclusionRatio <= 0.0)) {
                continue;
            }

            ImplicitFkRelation rel = new ImplicitFkRelation();
            rel.setRelationKey(cp.childMeta.getTableName() + "." + cp.childCol.getName()
                    + "->" + cp.parentMeta.getTableName() + "." + cp.parentCol.getName());
            rel.setChildTable(cp.childMeta.getTableName());
            rel.setChildTableComment(cp.childMeta.getComment());
            rel.setChildColumn(cp.childCol.getName());
            rel.setChildColumnComment(cp.childCol.getComment());
            rel.setChildCanonicalType(cp.childCol.getCanonicalType() != null ? cp.childCol.getCanonicalType().name() : "");
            rel.setParentTable(cp.parentMeta.getTableName());
            rel.setParentTableComment(cp.parentMeta.getComment());
            rel.setParentColumn(cp.parentCol.getName());
            rel.setParentColumnComment(cp.parentCol.getComment());
            rel.setParentCanonicalType(cp.parentCol.getCanonicalType() != null ? cp.parentCol.getCanonicalType().name() : "");
            rel.setParentPrimaryKey(cp.parentCol.isPrimaryKey());
            rel.setPhysicalFk(cp.physicalFk);
            rel.setSelfReference(cp.childTableUpper.equals(cp.parentTableUpper));
            rel.setNamingScore(round4(cp.namingScore));
            rel.setInclusionRatio(inclusionRatio);
            rel.setOrphanRatio(orphanRatio);
            rel.setConfidence(confidence);
            rel.setSampleChildDistinct(childDistinct);
            rel.setSampleParentDistinct(parentDistinct);
            rel.setMatchedSampleCount(matched);
            rel.setOrphanSampleCount(orphanSampleCnt);
            rel.setSampleOrphanValues(orphanPreview);
            rel.setMatchReason(cp.matchReason);

            attachJobAndDagMetadata(rel, jobIndex);
            rawRelations.add(rel);
        }

        // Keep the best parent per (childTable, childColumn) unless another physical FK also exists
        List<ImplicitFkRelation> deduped = deduplicateBestParentPerChildColumn(rawRelations);

        // Suppress reverse 1:0..1 master->extension false-positive noise (e.g. OLD_CUSTOMER -> OLD_CUSTOMER_EXT)
        deduped = disambiguateSymmetricMasterExtensionPairs(deduped, metaByUpper, sampleSize);

        // Final presentation order: actionable DAG deps first, then confidence DESC, then childTable ASC
        Collections.sort(deduped, new Comparator<ImplicitFkRelation>() {
            @Override
            public int compare(ImplicitFkRelation a, ImplicitFkRelation b) {
                int c = Double.compare(b.getConfidence(), a.getConfidence());
                if (c != 0) return c;
                c = Double.compare(b.getInclusionRatio(), a.getInclusionRatio());
                if (c != 0) return c;
                c = safeStr(a.getChildTable()).compareToIgnoreCase(safeStr(b.getChildTable()));
                if (c != 0) return c;
                return safeStr(a.getChildColumn()).compareToIgnoreCase(safeStr(b.getChildColumn()));
            }
        });

        int actionableCount = 0;
        int alreadyInDagCount = 0;
        int orphanRiskCount = 0;
        int physicalFkCount = 0;
        Set<String> uniqueActionableEdges = new HashSet<String>();
        for (ImplicitFkRelation rel : deduped) {
            if (rel.isPhysicalFk()) {
                physicalFkCount++;
            }
            if (rel.getOrphanSampleCount() > 0) {
                orphanRiskCount++;
            }
            if (rel.isAlreadyInDag()) {
                alreadyInDagCount++;
            }
            if (rel.isCanApplyDep() && rel.getChildJobCode() != null && rel.getParentJobCode() != null) {
                if (uniqueActionableEdges.add(rel.getChildJobCode() + "->" + rel.getParentJobCode())) {
                    actionableCount++;
                }
            }
        }

        resp.setRelations(deduped);
        resp.setDiscoveredCount(deduped.size());
        resp.setActionableDepCount(actionableCount);
        resp.setAlreadyInDagCount(alreadyInDagCount);
        resp.setOrphanRiskCount(orphanRiskCount);
        resp.setPhysicalFkCount(physicalFkCount);
        resp.setElapsedMs(System.currentTimeMillis() - t0);

        putDiscoverCache(cacheKey, resp);
        return resp;
    }

    /**
     * Idempotently applies recommended parent dependencies onto mapping jobs with strict DAG cycle rejection.
     */
    public ApplyDepsResponse applyDependencies(Long projectId, ApplyDepsRequest req) {
        projectService.getById(projectId);
        List<DepEdgeInput> edges = (req != null && req.getEdges() != null)
                ? req.getEdges() : Collections.<DepEdgeInput>emptyList();

        List<MigMappingJob> allJobs = mappingJobService.listByProject(projectId);
        Map<String, MigMappingJob> byExactCode = new LinkedHashMap<String, MigMappingJob>();
        Map<String, MigMappingJob> byUpperCode = new HashMap<String, MigMappingJob>();
        Map<String, LinkedHashSet<String>> depsGraph = new LinkedHashMap<String, LinkedHashSet<String>>();

        for (MigMappingJob j : allJobs) {
            if (j == null || isBlank(j.getJobCode())) {
                continue;
            }
            String code = j.getJobCode().trim();
            byExactCode.put(code, j);
            byUpperCode.put(code.toUpperCase(Locale.ROOT), j);
            depsGraph.put(code, new LinkedHashSet<String>(parseDependsOnList(j.getDependsOnJson())));
        }

        ApplyDepsResponse resp = new ApplyDepsResponse();
        Set<String> modifiedChildCodes = new LinkedHashSet<String>();
        Set<String> seenInputPairs = new HashSet<String>();

        for (DepEdgeInput edge : edges) {
            if (edge == null || isBlank(edge.getChildJobCode()) || isBlank(edge.getParentJobCode())) {
                resp.getRejected().add(edgeResult(
                        edge != null ? edge.getChildJobCode() : null,
                        edge != null ? edge.getParentJobCode() : null,
                        null, null, "REJECTED", "子任务编码或父任务编码不能为空"));
                continue;
            }
            MigMappingJob childJob = resolveJob(edge.getChildJobCode().trim(), byExactCode, byUpperCode);
            MigMappingJob parentJob = resolveJob(edge.getParentJobCode().trim(), byExactCode, byUpperCode);
            if (childJob == null) {
                resp.getRejected().add(edgeResult(edge.getChildJobCode(), edge.getParentJobCode(),
                        null, parentJob != null ? parentJob.getJobName() : null,
                        "REJECTED", "子任务不存在于当前项目：" + edge.getChildJobCode()));
                continue;
            }
            if (parentJob == null) {
                resp.getRejected().add(edgeResult(childJob.getJobCode(), edge.getParentJobCode(),
                        childJob.getJobName(), null,
                        "REJECTED", "父任务不存在于当前项目：" + edge.getParentJobCode()));
                continue;
            }

            String childCode = childJob.getJobCode().trim();
            String parentCode = parentJob.getJobCode().trim();
            String pairKey = childCode + "\u0000" + parentCode;
            if (!seenInputPairs.add(pairKey)) {
                continue;
            }

            if (childCode.equals(parentCode)) {
                resp.getRejected().add(edgeResult(childCode, parentCode,
                        childJob.getJobName(), parentJob.getJobName(),
                        "REJECTED", "检测到自环依赖（任务不能依赖自身）：" + childCode));
                continue;
            }

            LinkedHashSet<String> curDeps = depsGraph.get(childCode);
            if (curDeps.contains(parentCode)) {
                resp.getSkipped().add(edgeResult(childCode, parentCode,
                        childJob.getJobName(), parentJob.getJobName(),
                        "SKIPPED", "该依赖关系已存在（幂等跳过）"));
                continue;
            }

            // Cycle detection: adding (child depends on parent) creates a cycle iff parent can already reach child
            List<String> cyclePath = findDependencyPath(depsGraph, parentCode, childCode);
            if (cyclePath != null) {
                StringBuilder pathDesc = new StringBuilder();
                pathDesc.append(childCode).append(" -> ");
                for (int i = 0; i < cyclePath.size(); i++) {
                    if (i > 0) pathDesc.append(" -> ");
                    pathDesc.append(cyclePath.get(i));
                }
                resp.getRejected().add(edgeResult(childCode, parentCode,
                        childJob.getJobName(), parentJob.getJobName(),
                        "REJECTED", "拒绝形成 DAG 环路依赖：" + pathDesc.toString()));
                continue;
            }

            curDeps.add(parentCode);
            modifiedChildCodes.add(childCode);
            resp.getApplied().add(edgeResult(childCode, parentCode,
                    childJob.getJobName(), parentJob.getJobName(),
                    "APPLIED", "已成功追加前置依赖"));
        }

        // Persist modified mapping jobs via MappingJobService (keeps DSL + dependsOnJson + snapshots in sync)
        if (!modifiedChildCodes.isEmpty()) {
            for (String childCode : modifiedChildCodes) {
                MigMappingJob job = byExactCode.get(childCode);
                LinkedHashSet<String> updatedDeps = depsGraph.get(childCode);
                try {
                    String depsJson = objectMapper.writeValueAsString(new ArrayList<String>(updatedDeps));
                    MigMappingJob patch = new MigMappingJob();
                    patch.setId(job.getId());
                    patch.setProjectId(projectId);
                    patch.setJobCode(job.getJobCode());
                    patch.setJobName(job.getJobName());
                    patch.setEnabled(job.getEnabled());
                    patch.setUiLayoutJson(job.getUiLayoutJson());
                    patch.setDependsOnJson(depsJson);
                    mappingJobService.save(patch, "隐式外键推荐自动补全 DAG 依赖", false, true);
                } catch (BizException be) {
                    throw be;
                } catch (Exception e) {
                    throw new BizException(ErrorCode.ENGINE_ERR,
                            "更新任务 [" + childCode + "] 依赖失败: " + e.getMessage(), e);
                }
            }
            evictProjectCache(projectId);
            auditLogService.recordSuccess(
                    "PROJECT",
                    "APPLY_IMPLICIT_FK_DEPS",
                    "project#" + projectId,
                    projectId,
                    "隐式外键自动补全 DAG 依赖：成功应用 " + resp.getApplied().size()
                            + " 条，幂等跳过 " + resp.getSkipped().size()
                            + " 条，环路/无效拦截 " + resp.getRejected().size() + " 条");
        }

        resp.setAppliedCount(resp.getApplied().size());
        resp.setSkippedCount(resp.getSkipped().size());
        resp.setRejectedCount(resp.getRejected().size());
        return resp;
    }

    /**
     * Scans exact orphan records on the legacy source database using a single efficient
     * LEFT JOIN ... WHERE p.col IS NULL query with wrapLimit & queryTimeout=15s.
     */
    public OrphanScanResponse scanOrphans(Long projectId, OrphanScanRequest req) {
        long t0 = System.currentTimeMillis();
        if (req == null || isBlank(req.getChildTable()) || isBlank(req.getChildColumn())
                || isBlank(req.getParentTable()) || isBlank(req.getParentColumn())) {
            throw new BizException(ErrorCode.INVALID_PARAM, "孤儿扫描参数不完整（需提供子表、子列、父表、父列）");
        }

        int sampleLimit = clampInt(req.getSampleLimit() != null ? req.getSampleLimit() : 50, 1, 200);
        MigProject project = projectService.getById(projectId);
        if (project.getSourceDsId() == null) {
            throw new BizException(ErrorCode.INVALID_PARAM, "当前项目尚未配置源数据源");
        }
        MigDatasource sourceDs = datasourceService.getEntityRaw(project.getSourceDsId());
        String effectiveSchema = resolveEffectiveSchema(project.getSourceSchema(), sourceDs.getDefaultSchema());
        DbDialect dialect = dialectRegistry.get(sourceDs.getDbType());
        SqlQuoter quoter = dialect.sqlQuoter();
        TypeMapper typeMapper = dialect.typeMapper();

        // Validate table & column names strictly against real inspected metadata (prevents SQL injection)
        List<String> reqTables = Arrays.asList(req.getChildTable().trim(), req.getParentTable().trim());
        Map<String, TableMeta> metaMap = metadataService.inspectTablesBatch(sourceDs.getId(), effectiveSchema, reqTables, false);
        TableMeta childMeta = findTableMeta(metaMap, req.getChildTable().trim());
        TableMeta parentMeta = findTableMeta(metaMap, req.getParentTable().trim());
        if (childMeta == null || childMeta.getColumns() == null || childMeta.getColumns().isEmpty()) {
            throw new BizException(ErrorCode.INVALID_PARAM, "源库中未找到子表：" + req.getChildTable());
        }
        if (parentMeta == null || parentMeta.getColumns() == null || parentMeta.getColumns().isEmpty()) {
            throw new BizException(ErrorCode.INVALID_PARAM, "源库中未找到父表：" + req.getParentTable());
        }
        ColumnMeta childCol = findColumnMeta(childMeta, req.getChildColumn().trim());
        ColumnMeta parentCol = findColumnMeta(parentMeta, req.getParentColumn().trim());
        if (childCol == null) {
            throw new BizException(ErrorCode.INVALID_PARAM,
                    "子表 " + childMeta.getTableName() + " 中未找到列：" + req.getChildColumn());
        }
        if (parentCol == null) {
            throw new BizException(ErrorCode.INVALID_PARAM,
                    "父表 " + parentMeta.getTableName() + " 中未找到列：" + req.getParentColumn());
        }

        // Select up to 2 primary key columns of child table for pinpoint orphan row identification
        List<ColumnMeta> pkCols = resolveChildPkColumns(childMeta, childCol);
        List<String> pkColNames = new ArrayList<String>(pkCols.size());
        for (ColumnMeta pk : pkCols) {
            pkColNames.add(pk.getName());
        }

        String childQual = quoter.qualifyTable(effectiveSchema, childMeta.getTableName());
        String parentQual = quoter.qualifyTable(effectiveSchema, parentMeta.getTableName());
        String childColQ = quoter.quoteIdentifier(childCol.getName());
        String parentColQ = quoter.quoteIdentifier(parentCol.getName());

        StringBuilder selectCols = new StringBuilder();
        selectCols.append("c.").append(childColQ).append(" AS orphan_fk_val");
        for (int i = 0; i < pkCols.size(); i++) {
            selectCols.append(", c.").append(quoter.quoteIdentifier(pkCols.get(i).getName()))
                    .append(" AS pk_").append(i);
        }

        String srcDbType = normalizeDbType(sourceDs.getDbType());
        TypeCompatibility typeCompat = evaluateTypeCompatibility(childCol, parentCol);
        boolean needCrossTypeCast = typeCompat == TypeCompatibility.LOOSE_CROSS_FAMILY
                && ("OPENGAUSS".equals(srcDbType) || "POSTGRESQL".equals(srcDbType));
        String leftJoinExpr = needCrossTypeCast
                ? ("CAST(c." + childColQ + " AS VARCHAR)") : ("c." + childColQ);
        String rightJoinExpr = needCrossTypeCast
                ? ("CAST(p." + parentColQ + " AS VARCHAR)") : ("p." + parentColQ);

        String joinAndWhere = " FROM " + childQual + " c LEFT JOIN " + parentQual + " p ON "
                + leftJoinExpr + " = " + rightJoinExpr
                + " WHERE c." + childColQ + " IS NOT NULL AND p." + parentColQ + " IS NULL";
        String sampleBaseSql = "SELECT " + selectCols.toString() + joinAndWhere;
        String wrappedSampleSql = quoter.wrapLimit(sampleBaseSql, sampleLimit);

        OrphanScanResponse resp = new OrphanScanResponse();
        resp.setChildTable(childMeta.getTableName());
        resp.setChildColumn(childCol.getName());
        resp.setParentTable(parentMeta.getTableName());
        resp.setParentColumn(parentCol.getName());
        resp.setSampleLimit(sampleLimit);
        resp.setPrimaryKeyColumns(pkColNames);
        resp.setSampleSql(wrappedSampleSql);
        resp.setEstimatedChildRows(childMeta.getEstimatedRows());

        List<OrphanSampleRow> samples = new ArrayList<OrphanSampleRow>();
        Set<String> distinctKeysInSample = new LinkedHashSet<String>();

        try (Connection conn = dsManager.getConnection(sourceDs)) {
            try (Statement st = conn.createStatement()) {
                try { st.setQueryTimeout(ORPHAN_QUERY_TIMEOUT_SEC); } catch (Throwable ignored) {}
                try { st.setFetchSize(Math.min(200, sampleLimit)); } catch (Throwable ignored) {}
                try (ResultSet rs = st.executeQuery(wrappedSampleSql)) {
                    while (rs.next()) {
                        Object fkObj = readColumnSafe(typeMapper, rs, 1, childCol);
                        String fkStr = normalizeValueKey(fkObj);
                        if (fkStr == null) {
                            fkStr = fkObj != null ? String.valueOf(fkObj) : "";
                        }
                        distinctKeysInSample.add(fkStr);

                        Map<String, String> pkMap = new LinkedHashMap<String, String>();
                        for (int i = 0; i < pkCols.size(); i++) {
                            Object pkVal = readColumnSafe(typeMapper, rs, 2 + i, pkCols.get(i));
                            pkMap.put(pkCols.get(i).getName(), formatDisplayValue(pkVal));
                        }
                        OrphanSampleRow row = new OrphanSampleRow();
                        row.setFkValue(fkStr);
                        row.setPrimaryKeys(pkMap);
                        samples.add(row);
                    }
                }
            }

            if (samples.size() < sampleLimit) {
                // Sample query already captured 100% of orphan rows -> zero extra DB round-trips!
                resp.setOrphanRowCount(samples.size());
                resp.setDistinctOrphanKeyCount(distinctKeysInSample.size());
                resp.setCountExact(true);
                resp.setCountCapped(false);
            } else {
                // Bounded anti-join count capped at ORPHAN_COUNT_CAP + 1 so billion-row tables never stall
                String boundedInner = quoter.wrapLimit("SELECT c." + childColQ + " AS orphan_fk_val" + joinAndWhere,
                        ORPHAN_COUNT_CAP + 1);
                String countSql = "SELECT COUNT(*) AS cnt, COUNT(DISTINCT orphan_fk_val) AS dist_cnt FROM ("
                        + boundedInner + ") v_orphan_cnt";
                try (Statement st2 = conn.createStatement()) {
                    try { st2.setQueryTimeout(ORPHAN_QUERY_TIMEOUT_SEC); } catch (Throwable ignored) {}
                    try (ResultSet rs2 = st2.executeQuery(countSql)) {
                        if (rs2.next()) {
                            long cnt = rs2.getLong(1);
                            long distCnt = rs2.getLong(2);
                            if (cnt > ORPHAN_COUNT_CAP) {
                                resp.setOrphanRowCount(ORPHAN_COUNT_CAP);
                                resp.setDistinctOrphanKeyCount(distCnt);
                                resp.setCountExact(false);
                                resp.setCountCapped(true);
                            } else {
                                resp.setOrphanRowCount(cnt);
                                resp.setDistinctOrphanKeyCount(distCnt);
                                resp.setCountExact(true);
                                resp.setCountCapped(false);
                            }
                        }
                    }
                } catch (Exception countEx) {
                    log.debug("Bounded orphan count degraded to sample floor for {}.{} -> {}.{}: {}",
                            childMeta.getTableName(), childCol.getName(),
                            parentMeta.getTableName(), parentCol.getName(), countEx.getMessage());
                    resp.setOrphanRowCount(samples.size());
                    resp.setDistinctOrphanKeyCount(distinctKeysInSample.size());
                    resp.setCountExact(false);
                    resp.setCountCapped(true);
                }
            }
        } catch (BizException be) {
            throw be;
        } catch (Exception e) {
            throw new BizException(ErrorCode.DATASOURCE_CONN_ERR, "孤儿数据扫描失败: " + e.getMessage(), e);
        }

        resp.setSamples(samples);
        resp.setElapsedMs(System.currentTimeMillis() - t0);
        return resp;
    }

    // =========================================================================
    // Phase 1: Pure In-Memory Candidate Recall & Scoring
    // =========================================================================

    private List<CandidatePair> recallCandidatesPhase1(Map<String, TableMeta> metaByUpper,
                                                       Set<String> physicalFkKeys) {
        // Precompute table profiles (stems, tokens, comment tokens, candidate parent keys)
        Map<String, TableProfile> profiles = new LinkedHashMap<String, TableProfile>();
        for (Map.Entry<String, TableMeta> entry : metaByUpper.entrySet()) {
            profiles.put(entry.getKey(), buildTableProfile(entry.getKey(), entry.getValue()));
        }

        List<CandidatePair> allCandidates = new ArrayList<CandidatePair>();

        for (TableProfile childProf : profiles.values()) {
            List<CandidatePair> tableCandidates = new ArrayList<CandidatePair>();

            for (ColumnMeta childCol : childProf.meta.getColumns()) {
                if (childCol == null || isBlank(childCol.getName())) {
                    continue;
                }
                String childColUpper = childCol.getName().trim().toUpperCase(Locale.ROOT);
                if (!isEligibleFkType(childCol.getCanonicalType())) {
                    continue;
                }
                if (EXCLUDED_CHILD_COL_NAMES.contains(childColUpper)) {
                    continue;
                }

                List<CandidatePair> colCandidates = new ArrayList<CandidatePair>();
                for (TableProfile parentProf : profiles.values()) {
                    boolean isSelfTable = childProf.tableUpper.equals(parentProf.tableUpper);
                    for (ParentKeyCandidate pkc : parentProf.parentKeys) {
                        ColumnMeta parentCol = pkc.col;
                        String parentColUpper = parentCol.getName().trim().toUpperCase(Locale.ROOT);

                        // Exclude self-table PK pointing to itself
                        if (isSelfTable && childColUpper.equals(parentColUpper)) {
                            continue;
                        }
                        // For self-table, only consider explicit parent-like columns (PARENT_ID, PID, SUPER_ID, etc.)
                        if (isSelfTable && !isSelfReferenceColumnName(childColUpper)) {
                            continue;
                        }

                        String fkKey = childProf.tableUpper + "|" + childColUpper + "->"
                                + parentProf.tableUpper + "|" + parentColUpper;
                        boolean isPhysicalFk = physicalFkKeys.contains(fkKey);

                        TypeCompatibility typeCompat = evaluateTypeCompatibility(childCol, parentCol);
                        if (typeCompat == TypeCompatibility.INCOMPATIBLE && !isPhysicalFk) {
                            continue;
                        }

                        NamingScoreResult ns = scoreNamingAndSemantics(
                                childProf, childCol, childColUpper, parentProf, pkc, isSelfTable);
                        double score = ns.score;
                        String reason = ns.reason;

                        if (typeCompat == TypeCompatibility.LOOSE_CROSS_FAMILY) {
                            if (score < 0.72 && !isPhysicalFk) {
                                continue;
                            }
                            score = Math.max(0.0, score - 0.10);
                            reason = reason + "（跨类型兼容）";
                        }

                        if (isPhysicalFk) {
                            score = Math.max(score, 0.92);
                            reason = isBlank(reason) ? "数据库物理外键约束" : ("物理外键 + " + reason);
                        }

                        if (score >= 0.38 || isPhysicalFk) {
                            CandidatePair pair = new CandidatePair();
                            pair.childTableUpper = childProf.tableUpper;
                            pair.childMeta = childProf.meta;
                            pair.childCol = childCol;
                            pair.parentTableUpper = parentProf.tableUpper;
                            pair.parentMeta = parentProf.meta;
                            pair.parentCol = parentCol;
                            pair.namingScore = Math.min(1.0, score);
                            pair.physicalFk = isPhysicalFk;
                            pair.matchReason = reason;
                            colCandidates.add(pair);
                        }
                    }
                }

                // Prune per child column to top K parents
                if (colCandidates.size() > MAX_PARENTS_PER_CHILD_COL) {
                    sortCandidatesDesc(colCandidates);
                    colCandidates = new ArrayList<CandidatePair>(colCandidates.subList(0, MAX_PARENTS_PER_CHILD_COL));
                }
                tableCandidates.addAll(colCandidates);
            }

            // Prune per child table
            if (tableCandidates.size() > MAX_CANDIDATES_PER_CHILD_TABLE) {
                sortCandidatesDesc(tableCandidates);
                tableCandidates = new ArrayList<CandidatePair>(tableCandidates.subList(0, MAX_CANDIDATES_PER_CHILD_TABLE));
            }
            allCandidates.addAll(tableCandidates);
        }

        // Global cap to prevent N^2 blowup on huge schemas
        sortCandidatesDesc(allCandidates);
        if (allCandidates.size() > MAX_TOTAL_CANDIDATES) {
            return new ArrayList<CandidatePair>(allCandidates.subList(0, MAX_TOTAL_CANDIDATES));
        }
        return allCandidates;
    }

    private TableProfile buildTableProfile(String tableUpper, TableMeta meta) {
        TableProfile prof = new TableProfile();
        prof.tableUpper = tableUpper;
        prof.meta = meta;
        prof.strippedName = stripTablePrefixes(tableUpper);
        prof.singularName = singularize(prof.strippedName);
        prof.tokens = splitTokens(prof.strippedName);
        prof.canonicalStem = canonicalizeStem(prof.singularName);
        prof.commentTokens = extractCommentTokens(meta.getComment());

        Set<String> pkSetUpper = new HashSet<String>();
        if (meta.getPrimaryKeys() != null) {
            for (String pk : meta.getPrimaryKeys()) {
                if (!isBlank(pk)) {
                    pkSetUpper.add(pk.trim().toUpperCase(Locale.ROOT));
                }
            }
        }

        List<ColumnMeta> explicitPks = new ArrayList<ColumnMeta>();
        for (ColumnMeta c : meta.getColumns()) {
            if (c == null || isBlank(c.getName())) continue;
            String cu = c.getName().trim().toUpperCase(Locale.ROOT);
            if ((c.isPrimaryKey() || pkSetUpper.contains(cu)) && isEligibleFkType(c.getCanonicalType())) {
                explicitPks.add(c);
            }
        }

        Set<String> addedParentCols = new HashSet<String>();
        if (explicitPks.size() == 1) {
            ColumnMeta pk = explicitPks.get(0);
            prof.parentKeys.add(new ParentKeyCandidate(pk, 1.0, true));
            addedParentCols.add(pk.getName().trim().toUpperCase(Locale.ROOT));
        } else if (explicitPks.size() > 1) {
            // Composite PK: still allow individual PK columns that look like entity keys
            for (ColumnMeta pk : explicitPks) {
                prof.parentKeys.add(new ParentKeyCandidate(pk, 0.88, true));
                addedParentCols.add(pk.getName().trim().toUpperCase(Locale.ROOT));
            }
        }

        // Also identify surrogate / business key columns (ID, <ENTITY>_ID, <ENTITY>_CODE, <ENTITY>_NO, CODE)
        for (ColumnMeta c : meta.getColumns()) {
            if (c == null || isBlank(c.getName()) || !isEligibleFkType(c.getCanonicalType())) {
                continue;
            }
            String cu = c.getName().trim().toUpperCase(Locale.ROOT);
            if (addedParentCols.contains(cu)) {
                continue;
            }
            if ("ID".equals(cu) || "UUID".equals(cu)) {
                if (explicitPks.isEmpty()) {
                    prof.parentKeys.add(new ParentKeyCandidate(c, 0.90, false));
                    addedParentCols.add(cu);
                }
            } else if (matchesTableOwnKey(cu, prof)) {
                double priority = explicitPks.isEmpty() ? 0.90 : 0.80;
                prof.parentKeys.add(new ParentKeyCandidate(c, priority, false));
                addedParentCols.add(cu);
            } else if (explicitPks.isEmpty() && ("CODE".equals(cu) || "NO".equals(cu))) {
                prof.parentKeys.add(new ParentKeyCandidate(c, 0.78, false));
                addedParentCols.add(cu);
            }
        }

        return prof;
    }

    private boolean matchesTableOwnKey(String colUpper, TableProfile prof) {
        String keyStem = stripKeySuffix(colUpper);
        if (keyStem == null || keyStem.isEmpty()) {
            return false;
        }
        String normKey = canonicalizeStem(singularize(keyStem));
        if (normKey.equals(prof.canonicalStem) || keyStem.equals(prof.strippedName) || keyStem.equals(prof.singularName)) {
            return true;
        }
        if (keyStem.length() >= 3 && (prof.singularName.startsWith(keyStem) || prof.canonicalStem.startsWith(normKey))) {
            return true;
        }
        if (!prof.tokens.isEmpty() && prof.tokens.get(prof.tokens.size() - 1).equals(singularize(keyStem))) {
            return true;
        }
        return false;
    }

    private NamingScoreResult scoreNamingAndSemantics(TableProfile childProf,
                                                      ColumnMeta childCol,
                                                      String childColUpper,
                                                      TableProfile parentProf,
                                                      ParentKeyCandidate pkc,
                                                      boolean isSelfTable) {
        String parentColUpper = pkc.col.getName().trim().toUpperCase(Locale.ROOT);

        if (isSelfTable) {
            if (pkc.isExplicitPk || "ID".equals(parentColUpper)) {
                return new NamingScoreResult(0.86, "同表父子层级自引用字段 (" + childColUpper + " -> " + parentColUpper + ")");
            }
            return new NamingScoreResult(0.0, "");
        }

        // Never match bare generic ID -> ID or CODE -> CODE across arbitrary tables
        if (GENERIC_KEY_NAMES.contains(childColUpper)) {
            return new NamingScoreResult(0.0, "");
        }

        double bestScore = 0.0;
        String bestReason = "";

        String childKeyStem = stripKeySuffix(childColUpper);
        String childKeySuffix = extractKeySuffix(childColUpper);
        String parentKeySuffix = extractKeySuffix(parentColUpper);
        boolean suffixCompatible = isKeySuffixCompatible(childKeySuffix, parentColUpper, parentKeySuffix);

        // Signal 1: Exact identical non-generic column name (e.g. CUST_ID -> OLD_CUSTOMER.CUST_ID, DEPT_CODE -> T_DEPT.DEPT_CODE)
        if (childColUpper.equals(parentColUpper) && childKeyStem != null) {
            double s = pkc.isExplicitPk ? 0.94 : 0.84;
            if (stemMatchesTable(childKeyStem, parentProf) > 0.7) {
                s = Math.min(0.98, s + 0.04);
            }
            if (s > bestScore) {
                bestScore = s;
                bestReason = "同名主键/业务键精确命中 (" + childColUpper + ")";
            }
        }

        // Signal 2: Child column entity stem matches parent table name / tokens / abbreviation
        if (childKeyStem != null && suffixCompatible) {
            double stemMatch = stemMatchesTable(childKeyStem, parentProf);
            if (stemMatch > 0.0) {
                double s = stemMatch * (pkc.isExplicitPk ? 1.0 : 0.90);
                if (s > bestScore) {
                    bestScore = s;
                    bestReason = "外键命名模式匹配 (" + childColUpper + " -> " + parentProf.meta.getTableName() + "." + pkc.col.getName() + ")";
                }
            }
        }

        // Signal 3: Comment semantic overlap (recalls cryptic column names & boosts confidence)
        Set<String> childCommentTokens = extractCommentTokens(childCol.getComment());
        if (!childCommentTokens.isEmpty()) {
            Set<String> parentSemantics = new HashSet<String>(parentProf.commentTokens);
            parentSemantics.addAll(extractCommentTokens(pkc.col.getComment()));
            int overlap = 0;
            String hitToken = null;
            for (String ct : childCommentTokens) {
                if (parentSemantics.contains(ct)) {
                    overlap++;
                    if (hitToken == null) hitToken = ct;
                }
            }
            if (overlap > 0) {
                if (bestScore > 0.0) {
                    bestScore = Math.min(1.0, bestScore + Math.min(0.10, overlap * 0.05));
                    bestReason = bestReason + " + 注释语义「" + hitToken + "」吻合";
                } else if (childKeyStem != null || pkc.isExplicitPk) {
                    double commentScore = Math.min(0.76, 0.52 + overlap * 0.12) * (pkc.isExplicitPk ? 1.0 : 0.88);
                    if (commentScore > bestScore) {
                        bestScore = commentScore;
                        bestReason = "字段/表注释语义「" + hitToken + "」命中";
                    }
                }
            }
        }

        // Slight priority weighting for explicit PK parents
        if (bestScore > 0.0 && pkc.priority < 1.0) {
            bestScore = bestScore * (0.90 + 0.10 * pkc.priority);
        }

        return new NamingScoreResult(Math.min(1.0, bestScore), bestReason);
    }

    private double stemMatchesTable(String rawChildStem, TableProfile parentProf) {
        if (isBlank(rawChildStem)) {
            return 0.0;
        }
        String childSingular = singularize(rawChildStem);
        String childCanon = canonicalizeStem(childSingular);

        // Exact stripped name or singular match (e.g. DEPT -> T_DEPT, USER -> T_USERS)
        if (rawChildStem.equals(parentProf.strippedName)
                || childSingular.equals(parentProf.singularName)
                || childCanon.equals(parentProf.canonicalStem)) {
            return 0.95;
        }

        // Exact match on full raw table name (e.g. T_DEPT_ID -> T_DEPT)
        if (rawChildStem.equals(parentProf.tableUpper)) {
            return 0.94;
        }

        // Abbreviation / prefix match (e.g. CUST_ID -> OLD_CUSTOMER, ORG_ID -> T_ORGANIZATION)
        if (childSingular.length() >= 3 && parentProf.singularName.startsWith(childSingular)) {
            return 0.88;
        }
        if (parentProf.singularName.length() >= 3 && childSingular.startsWith(parentProf.singularName)) {
            return 0.82;
        }

        // Qualifier + entity suffix match (e.g. BUYER_USER_ID -> T_USER, MAIN_DEPT_ID -> T_DEPT)
        List<String> childTokens = splitTokens(rawChildStem);
        if (childTokens.size() >= 2) {
            String lastTok = singularize(childTokens.get(childTokens.size() - 1));
            String lastCanon = canonicalizeStem(lastTok);
            if (lastTok.equals(parentProf.singularName) || lastCanon.equals(parentProf.canonicalStem)) {
                return 0.86;
            }
            if (childTokens.size() >= 2) {
                String lastTwo = singularize(childTokens.get(childTokens.size() - 2) + "_" + childTokens.get(childTokens.size() - 1));
                if (lastTwo.equals(parentProf.singularName) || canonicalizeStem(lastTwo).equals(parentProf.canonicalStem)) {
                    return 0.90;
                }
            }
            if (lastTok.length() >= 3 && parentProf.singularName.startsWith(lastTok)) {
                return 0.80;
            }
        }

        // Multi-token parent table match (e.g. USER_ID -> T_SYS_USER_INFO where parent ends with USER or contains token)
        if (parentProf.tokens.size() >= 2) {
            String parentLast = singularize(parentProf.tokens.get(parentProf.tokens.size() - 1));
            String parentFirst = singularize(parentProf.tokens.get(0));
            if (childSingular.equals(parentLast) || childCanon.equals(canonicalizeStem(parentLast))) {
                return 0.78;
            }
            if (childSingular.equals(parentFirst) && ("INFO".equals(parentLast) || "MAIN".equals(parentLast)
                    || "BASE".equals(parentLast) || "MASTER".equals(parentLast) || "DATA".equals(parentLast))) {
                return 0.85;
            }
        }

        return 0.0;
    }

    private static boolean isKeySuffixCompatible(String childKeySuffix, String parentColUpper, String parentKeySuffix) {
        if (childKeySuffix == null) {
            return false;
        }
        if ("ID".equals(parentColUpper) || "UUID".equals(parentColUpper)) {
            return "_ID".equals(childKeySuffix) || "_UID".equals(childKeySuffix)
                    || "_UUID".equals(childKeySuffix) || "_GUID".equals(childKeySuffix)
                    || "_FK".equals(childKeySuffix) || "_PK".equals(childKeySuffix)
                    || "_KEY".equals(childKeySuffix) || "_REF".equals(childKeySuffix);
        }
        if ("CODE".equals(parentColUpper)) {
            return "_CODE".equals(childKeySuffix) || "_NO".equals(childKeySuffix);
        }
        if ("NO".equals(parentColUpper)) {
            return "_NO".equals(childKeySuffix) || "_NUM".equals(childKeySuffix) || "_CODE".equals(childKeySuffix);
        }
        if (parentKeySuffix != null) {
            if (childKeySuffix.equals(parentKeySuffix)) {
                return true;
            }
            if (("_ID".equals(childKeySuffix) || "_UID".equals(childKeySuffix) || "_FK".equals(childKeySuffix))
                    && ("_ID".equals(parentKeySuffix) || "_PK".equals(parentKeySuffix) || "_UID".equals(parentKeySuffix))) {
                return true;
            }
            if (("_CODE".equals(childKeySuffix) || "_NO".equals(childKeySuffix))
                    && ("_CODE".equals(parentKeySuffix) || "_NO".equals(parentKeySuffix))) {
                return true;
            }
        }
        return false;
    }

    private static boolean isSelfReferenceColumnName(String colUpper) {
        return "PARENT_ID".equals(colUpper) || "PID".equals(colUpper) || "P_ID".equals(colUpper)
                || "PARENT_CODE".equals(colUpper) || "SUPER_ID".equals(colUpper)
                || "UP_ID".equals(colUpper) || "FATHER_ID".equals(colUpper)
                || colUpper.endsWith("_PARENT_ID");
    }

    private static boolean isEligibleFkType(CanonicalType ct) {
        if (ct == null) {
            return true; // fallback when unknown
        }
        return ct == CanonicalType.INT || ct == CanonicalType.BIGINT
                || ct == CanonicalType.SMALLINT || ct == CanonicalType.TINYINT
                || ct == CanonicalType.DECIMAL || ct == CanonicalType.STRING;
    }

    private static TypeCompatibility evaluateTypeCompatibility(ColumnMeta childCol, ColumnMeta parentCol) {
        CanonicalType c = childCol.getCanonicalType();
        CanonicalType p = parentCol.getCanonicalType();
        if (c == null || p == null) {
            return TypeCompatibility.EXACT;
        }
        if (c == CanonicalType.DECIMAL && childCol.getScale() > 0) {
            return TypeCompatibility.INCOMPATIBLE;
        }
        if (p == CanonicalType.DECIMAL && parentCol.getScale() > 0) {
            return TypeCompatibility.INCOMPATIBLE;
        }
        boolean cNum = isIntegralNumeric(c);
        boolean pNum = isIntegralNumeric(p);
        if (cNum && pNum) {
            return TypeCompatibility.EXACT;
        }
        if (c == CanonicalType.STRING && p == CanonicalType.STRING) {
            return TypeCompatibility.EXACT;
        }
        if ((cNum && p == CanonicalType.STRING) || (c == CanonicalType.STRING && pNum)) {
            return TypeCompatibility.LOOSE_CROSS_FAMILY;
        }
        return TypeCompatibility.INCOMPATIBLE;
    }

    private static boolean isIntegralNumeric(CanonicalType ct) {
        return ct == CanonicalType.TINYINT || ct == CanonicalType.SMALLINT
                || ct == CanonicalType.INT || ct == CanonicalType.BIGINT
                || ct == CanonicalType.DECIMAL;
    }

    // =========================================================================
    // Phase 2: Concurrent Single-Pass Per-Table Sampling & Batched IN Lookup
    // =========================================================================

    private Map<String, TableSampleData> sampleTablesConcurrently(final MigDatasource sourceDs,
                                                                  final DbDialect dialect,
                                                                  final String effectiveSchema,
                                                                  final Map<String, TableMeta> metaByUpper,
                                                                  final Map<String, Set<String>> requiredColsByTable,
                                                                  final int sampleSize,
                                                                  final AtomicInteger queryCounter) {
        final Map<String, TableSampleData> out = new ConcurrentHashMap<String, TableSampleData>();
        if (requiredColsByTable.isEmpty()) {
            return out;
        }

        final int rowCap = Math.min(Math.max(sampleSize * 5, 500), 5000);
        final Semaphore concurrencyGate = new Semaphore(MAX_CONCURRENT_SAMPLING);
        int poolSize = Math.min(MAX_CONCURRENT_SAMPLING, Math.max(1, requiredColsByTable.size()));
        boolean ownExec = (sharedIoExecutor == null);
        ExecutorService exec = ownExec ? Executors.newFixedThreadPool(poolSize) : sharedIoExecutor;
        List<Future<?>> futures = new ArrayList<Future<?>>(requiredColsByTable.size());

        try {
            for (final Map.Entry<String, Set<String>> entry : requiredColsByTable.entrySet()) {
                final String tableUpper = entry.getKey();
                final TableMeta meta = metaByUpper.get(tableUpper);
                if (meta == null) {
                    continue;
                }
                final List<ColumnMeta> colsToSample = resolveColumnsByName(meta, entry.getValue());
                if (colsToSample.isEmpty()) {
                    continue;
                }

                try {
                    concurrencyGate.acquire();
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    log.warn("Implicit FK table sampling interrupted while acquiring concurrency permit");
                    break;
                }
                try {
                    futures.add(exec.submit(new Runnable() {
                        @Override
                        public void run() {
                            try {
                                TableSampleData sample = sampleSingleTableOnce(
                                        sourceDs, dialect, effectiveSchema, meta, colsToSample, sampleSize, rowCap, queryCounter);
                                if (sample != null) {
                                    out.put(tableUpper, sample);
                                }
                            } finally {
                                concurrencyGate.release();
                            }
                        }
                    }));
                } catch (RuntimeException submitEx) {
                    concurrencyGate.release();
                    log.warn("Implicit FK table sampling submit failed for {}: {}", tableUpper, submitEx.getMessage());
                }
            }

            for (Future<?> f : futures) {
                try {
                    f.get(30, TimeUnit.SECONDS);
                } catch (Exception e) {
                    log.warn("Implicit FK table sampling task error: {}", e.getMessage());
                }
            }
        } finally {
            if (ownExec) {
                exec.shutdownNow();
            }
        }
        return out;
    }

    /**
     * Executes AT MOST ONE read-only SELECT against a source table, streaming up to rowCap rows
     * with COUNT STOPKEY-friendly wrapLimit and deduplicating all involved columns in Java.
     */
    private TableSampleData sampleSingleTableOnce(MigDatasource sourceDs,
                                                  DbDialect dialect,
                                                  String effectiveSchema,
                                                  TableMeta meta,
                                                  List<ColumnMeta> cols,
                                                  int distinctLimit,
                                                  int rowCap,
                                                  AtomicInteger queryCounter) {
        SqlQuoter quoter = dialect.sqlQuoter();
        TypeMapper typeMapper = dialect.typeMapper();
        String qualTable = quoter.qualifyTable(effectiveSchema, meta.getTableName());

        StringBuilder sb = new StringBuilder();
        sb.append("SELECT ");
        for (int i = 0; i < cols.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(quoter.quoteIdentifier(cols.get(i).getName())).append(" AS c_").append(i);
        }
        sb.append(" FROM ").append(qualTable);
        if (cols.size() == 1) {
            sb.append(" WHERE ").append(quoter.quoteIdentifier(cols.get(0).getName())).append(" IS NOT NULL");
        }

        String sql = quoter.wrapLimit(sb.toString(), rowCap);
        TableSampleData result = new TableSampleData();
        List<ColumnSampleData> colAccs = new ArrayList<ColumnSampleData>(cols.size());
        for (ColumnMeta c : cols) {
            ColumnSampleData csd = new ColumnSampleData();
            colAccs.add(csd);
            result.columns.put(c.getName().trim().toUpperCase(Locale.ROOT), csd);
        }

        queryCounter.incrementAndGet();
        try (Connection conn = dsManager.getConnection(sourceDs);
             Statement st = conn.createStatement()) {
            try { st.setQueryTimeout(SAMPLE_QUERY_TIMEOUT_SEC); } catch (Throwable ignored) {}
            try { st.setFetchSize(Math.min(500, rowCap)); } catch (Throwable ignored) {}
            try (ResultSet rs = st.executeQuery(sql)) {
                int rowsRead = 0;
                int fullCols = 0;
                while (rs.next()) {
                    rowsRead++;
                    for (int i = 0; i < cols.size(); i++) {
                        ColumnSampleData acc = colAccs.get(i);
                        if (acc.normToRaw.size() >= distinctLimit) {
                            continue;
                        }
                        Object val = readColumnSafe(typeMapper, rs, i + 1, cols.get(i));
                        String key = normalizeValueKey(val);
                        if (key != null && !acc.normToRaw.containsKey(key)) {
                            acc.normToRaw.put(key, val);
                            if (acc.normToRaw.size() >= distinctLimit) {
                                fullCols++;
                            }
                        }
                    }
                    if (fullCols >= cols.size()) {
                        // All columns already reached distinctLimit; stop streaming early (table not exhausted)
                        result.exhausted = false;
                        return result;
                    }
                }
                result.exhausted = (rowsRead < rowCap);
            }
        } catch (Exception e) {
            log.warn("Implicit FK sampling failed on table {}: {}", meta.getTableName(), e.getMessage());
            result.exhausted = false;
        }
        return result;
    }

    /**
     * Executes batched IN lookups (max 200 keys per batch, queryTimeout=8s) against large unexhausted
     * parent tables to compute exact sample inclusion & orphan ratios.
     */
    private Map<String, Set<String>> executeBatchedParentLookups(final MigDatasource sourceDs,
                                                                 final DbDialect dialect,
                                                                 final String effectiveSchema,
                                                                 final Map<String, ParentLookupTask> lookupTasks,
                                                                 final AtomicInteger inQueryCounter) {
        final Map<String, Set<String>> hitsByParentKey = new ConcurrentHashMap<String, Set<String>>();
        if (lookupTasks.isEmpty()) {
            return hitsByParentKey;
        }

        final Semaphore concurrencyGate = new Semaphore(MAX_CONCURRENT_SAMPLING);
        int poolSize = Math.min(MAX_CONCURRENT_SAMPLING, Math.max(1, lookupTasks.size()));
        boolean ownExec = (sharedIoExecutor == null);
        ExecutorService exec = ownExec ? Executors.newFixedThreadPool(poolSize) : sharedIoExecutor;
        List<Future<?>> futures = new ArrayList<Future<?>>(lookupTasks.size());

        try {
            for (final Map.Entry<String, ParentLookupTask> entry : lookupTasks.entrySet()) {
                final String pKey = entry.getKey();
                final ParentLookupTask task = entry.getValue();
                try {
                    concurrencyGate.acquire();
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    log.warn("Implicit FK IN verification interrupted while acquiring concurrency permit");
                    break;
                }
                try {
                    futures.add(exec.submit(new Runnable() {
                        @Override
                        public void run() {
                            try {
                                Set<String> matched = verifyParentValuesInBatches(
                                        sourceDs, dialect, effectiveSchema, task, inQueryCounter);
                                hitsByParentKey.put(pKey, matched);
                            } finally {
                                concurrencyGate.release();
                            }
                        }
                    }));
                } catch (RuntimeException submitEx) {
                    concurrencyGate.release();
                    log.warn("Implicit FK IN verification submit failed for {}: {}", pKey, submitEx.getMessage());
                }
            }
            for (Future<?> f : futures) {
                try {
                    f.get(30, TimeUnit.SECONDS);
                } catch (Exception e) {
                    log.warn("Implicit FK IN verification task error: {}", e.getMessage());
                }
            }
        } finally {
            if (ownExec) {
                exec.shutdownNow();
            }
        }
        return hitsByParentKey;
    }

    private Set<String> verifyParentValuesInBatches(MigDatasource sourceDs,
                                                    DbDialect dialect,
                                                    String effectiveSchema,
                                                    ParentLookupTask task,
                                                    AtomicInteger inQueryCounter) {
        Set<String> matchedKeys = new HashSet<String>();
        List<Object> bindValues = new ArrayList<Object>(task.probeNormToRaw.size());
        CanonicalType targetType = task.parentCol.getCanonicalType();
        for (Map.Entry<String, Object> e : task.probeNormToRaw.entrySet()) {
            Object typed = coerceForBinding(e.getKey(), e.getValue(), targetType);
            if (typed != null) {
                bindValues.add(typed);
            }
        }
        if (bindValues.isEmpty()) {
            return matchedKeys;
        }

        SqlQuoter quoter = dialect.sqlQuoter();
        TypeMapper typeMapper = dialect.typeMapper();
        String qualTable = quoter.qualifyTable(effectiveSchema, task.parentMeta.getTableName());
        String colQ = quoter.quoteIdentifier(task.parentCol.getName());

        try (Connection conn = dsManager.getConnection(sourceDs)) {
            for (int start = 0; start < bindValues.size(); start += IN_BATCH_SIZE) {
                List<Object> chunk = bindValues.subList(start, Math.min(bindValues.size(), start + IN_BATCH_SIZE));
                String sql = "SELECT DISTINCT " + colQ + " FROM " + qualTable
                        + " WHERE " + colQ + " IN (" + buildPlaceholders(chunk.size()) + ")";
                inQueryCounter.incrementAndGet();
                try (PreparedStatement ps = conn.prepareStatement(sql)) {
                    try { ps.setQueryTimeout(IN_QUERY_TIMEOUT_SEC); } catch (Throwable ignored) {}
                    for (int i = 0; i < chunk.size(); i++) {
                        ps.setObject(i + 1, chunk.get(i));
                    }
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            Object val = readColumnSafe(typeMapper, rs, 1, task.parentCol);
                            String norm = normalizeValueKey(val);
                            if (norm != null) {
                                matchedKeys.add(norm);
                            }
                        }
                    }
                } catch (Exception batchEx) {
                    log.debug("Parent IN lookup batch failed on {}.{}: {}",
                            task.parentMeta.getTableName(), task.parentCol.getName(), batchEx.getMessage());
                }
            }
        } catch (Exception e) {
            log.warn("Parent IN verification failed on {}.{}: {}",
                    task.parentMeta.getTableName(), task.parentCol.getName(), e.getMessage());
        }
        return matchedKeys;
    }

    private Set<String> loadPhysicalForeignKeys(MigDatasource sourceDs,
                                                String effectiveSchema,
                                                Map<String, TableMeta> metaByUpper) {
        Set<String> result = new HashSet<String>();
        if (metaByUpper.isEmpty()) {
            return result;
        }
        String dbType = normalizeDbType(sourceDs.getDbType());
        try (Connection conn = dsManager.getConnection(sourceDs)) {
            boolean batchLoaded = false;
            if ("ORACLE".equals(dbType) || "DM8".equals(dbType)) {
                batchLoaded = loadOracleOrDmPhysicalFks(conn, effectiveSchema, metaByUpper, result);
            } else if ("OPENGAUSS".equals(dbType) || "POSTGRESQL".equals(dbType)) {
                batchLoaded = loadPgOrOpenGaussPhysicalFks(conn, effectiveSchema, metaByUpper, result);
            } else if ("MYSQL".equals(dbType)) {
                batchLoaded = loadMysqlPhysicalFks(conn, effectiveSchema, metaByUpper, result);
            }
            if (!batchLoaded) {
                if ("H2".equals(dbType) || metaByUpper.size() <= JDBC_META_FALLBACK_TABLE_CAP) {
                    loadPhysicalForeignKeysViaJdbcMeta(conn, effectiveSchema, metaByUpper, result);
                }
            }
        } catch (Throwable ignored) {
        }
        return result;
    }

    /**
     * Single-view batch catalog lookup for Oracle & DM8 physical FKs (no N+1 getImportedKeys, no 80-table cap).
     */
    private boolean loadOracleOrDmPhysicalFks(Connection conn,
                                              String effectiveSchema,
                                              Map<String, TableMeta> metaByUpper,
                                              Set<String> out) {
        String owner = resolveUpperOwner(conn, effectiveSchema);
        if (isBlank(owner)) {
            return false;
        }
        String loginUser = resolveLoginUserUpper(conn);
        boolean useUserViews = loginUser != null && loginUser.equalsIgnoreCase(owner);
        String fkSql = useUserViews
                ? "SELECT constraint_name, table_name, r_owner, r_constraint_name "
                + "FROM user_constraints WHERE constraint_type = 'R'"
                : "SELECT constraint_name, table_name, r_owner, r_constraint_name "
                + "FROM all_constraints WHERE owner = ? AND constraint_type = 'R'";

        List<OracleFkConstraint> fkList = new ArrayList<OracleFkConstraint>();
        Set<String> neededOwners = new LinkedHashSet<String>();
        Set<String> neededConsNames = new HashSet<String>();
        try (PreparedStatement ps = conn.prepareStatement(fkSql)) {
            if (!useUserViews) {
                ps.setString(1, owner);
            }
            try { ps.setQueryTimeout(SAMPLE_QUERY_TIMEOUT_SEC); } catch (Throwable ignored) {}
            try { ps.setFetchSize(2000); } catch (Throwable ignored) {}
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String consName = trimToNull(rs.getString(1));
                    String tblName = trimToNull(rs.getString(2));
                    String rOwner = trimToNull(rs.getString(3));
                    String rConsName = trimToNull(rs.getString(4));
                    if (consName == null || tblName == null || rConsName == null) {
                        continue;
                    }
                    String tblUpper = tblName.toUpperCase(Locale.ROOT);
                    if (!metaByUpper.containsKey(tblUpper)) {
                        continue;
                    }
                    String fkOwnerUpper = owner.toUpperCase(Locale.ROOT);
                    String rOwnerUpper = rOwner != null ? rOwner.toUpperCase(Locale.ROOT) : fkOwnerUpper;
                    String fkConsUpper = consName.toUpperCase(Locale.ROOT);
                    String rConsUpper = rConsName.toUpperCase(Locale.ROOT);
                    fkList.add(new OracleFkConstraint(fkOwnerUpper, fkConsUpper, tblUpper, rOwnerUpper, rConsUpper));
                    neededOwners.add(fkOwnerUpper);
                    neededOwners.add(rOwnerUpper);
                    neededConsNames.add(fkConsUpper);
                    neededConsNames.add(rConsUpper);
                }
            }
        } catch (Exception e) {
            log.debug("Batch Oracle/DM8 constraints FK query failed (owner={}): {}", owner, e.getMessage());
            return false;
        }

        if (fkList.isEmpty()) {
            return true;
        }

        boolean allOwnSchema = useUserViews && neededOwners.size() == 1
                && neededOwners.contains(owner.toUpperCase(Locale.ROOT));
        Map<String, Map<Integer, ConsColRef>> colsByConsKey = new HashMap<String, Map<Integer, ConsColRef>>();
        if (allOwnSchema) {
            String colSql = "SELECT constraint_name, table_name, column_name, position "
                    + "FROM user_cons_columns WHERE position IS NOT NULL";
            try (PreparedStatement ps = conn.prepareStatement(colSql)) {
                try { ps.setQueryTimeout(SAMPLE_QUERY_TIMEOUT_SEC); } catch (Throwable ignored) {}
                try { ps.setFetchSize(2000); } catch (Throwable ignored) {}
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String cn = trimToNull(rs.getString(1));
                        String tn = trimToNull(rs.getString(2));
                        String col = trimToNull(rs.getString(3));
                        int pos = rs.getInt(4);
                        if (cn == null || tn == null || col == null || rs.wasNull()) {
                            continue;
                        }
                        String cnUpper = cn.toUpperCase(Locale.ROOT);
                        if (!neededConsNames.contains(cnUpper)) {
                            continue;
                        }
                        String key = owner.toUpperCase(Locale.ROOT) + "\u0000" + cnUpper;
                        Map<Integer, ConsColRef> posMap = colsByConsKey.get(key);
                        if (posMap == null) {
                            posMap = new HashMap<Integer, ConsColRef>();
                            colsByConsKey.put(key, posMap);
                        }
                        posMap.put(Integer.valueOf(pos),
                                new ConsColRef(tn.toUpperCase(Locale.ROOT), col.toUpperCase(Locale.ROOT)));
                    }
                }
            } catch (Exception e) {
                log.debug("Batch Oracle/DM8 user_cons_columns FK query failed (owner={}): {}", owner, e.getMessage());
                return false;
            }
        } else {
            List<String> ownerList = new ArrayList<String>(neededOwners);
            String colSql = "SELECT owner, constraint_name, table_name, column_name, position "
                    + "FROM all_cons_columns WHERE owner IN (" + buildPlaceholders(ownerList.size())
                    + ") AND position IS NOT NULL";
            try (PreparedStatement ps = conn.prepareStatement(colSql)) {
                for (int i = 0; i < ownerList.size(); i++) {
                    ps.setString(i + 1, ownerList.get(i));
                }
                try { ps.setQueryTimeout(SAMPLE_QUERY_TIMEOUT_SEC); } catch (Throwable ignored) {}
                try { ps.setFetchSize(2000); } catch (Throwable ignored) {}
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String ow = trimToNull(rs.getString(1));
                        String cn = trimToNull(rs.getString(2));
                        String tn = trimToNull(rs.getString(3));
                        String col = trimToNull(rs.getString(4));
                        int pos = rs.getInt(5);
                        if (ow == null || cn == null || tn == null || col == null || rs.wasNull()) {
                            continue;
                        }
                        String cnUpper = cn.toUpperCase(Locale.ROOT);
                        if (!neededConsNames.contains(cnUpper)) {
                            continue;
                        }
                        String key = ow.toUpperCase(Locale.ROOT) + "\u0000" + cnUpper;
                        Map<Integer, ConsColRef> posMap = colsByConsKey.get(key);
                        if (posMap == null) {
                            posMap = new HashMap<Integer, ConsColRef>();
                            colsByConsKey.put(key, posMap);
                        }
                        posMap.put(Integer.valueOf(pos),
                                new ConsColRef(tn.toUpperCase(Locale.ROOT), col.toUpperCase(Locale.ROOT)));
                    }
                }
            } catch (Exception e) {
                log.debug("Batch Oracle/DM8 all_cons_columns FK query failed (owner={}): {}", owner, e.getMessage());
                return false;
            }
        }

        for (OracleFkConstraint fk : fkList) {
            Map<Integer, ConsColRef> fkCols = colsByConsKey.get(fk.fkOwner + "\u0000" + fk.fkConsName);
            Map<Integer, ConsColRef> pkCols = colsByConsKey.get(fk.rOwner + "\u0000" + fk.rConsName);
            if (fkCols == null || pkCols == null) {
                continue;
            }
            for (Map.Entry<Integer, ConsColRef> entry : fkCols.entrySet()) {
                ConsColRef fkCol = entry.getValue();
                ConsColRef pkCol = pkCols.get(entry.getKey());
                if (fkCol != null && pkCol != null) {
                    out.add(fkCol.tableUpper + "|" + fkCol.colUpper + "->" + pkCol.tableUpper + "|" + pkCol.colUpper);
                }
            }
        }
        return true;
    }

    /**
     * Single-query pg_constraint catalog lookup for PostgreSQL & openGauss (PG 9.2+ compatible, no WITH ORDINALITY).
     */
    private boolean loadPgOrOpenGaussPhysicalFks(Connection conn,
                                                 String effectiveSchema,
                                                 Map<String, TableMeta> metaByUpper,
                                                 Set<String> out) {
        String targetSchema = !isBlank(effectiveSchema) ? effectiveSchema.trim() : null;
        if (isBlank(targetSchema)) {
            try {
                targetSchema = conn.getSchema();
            } catch (Throwable ignored) {
            }
        }
        if (isBlank(targetSchema)) {
            targetSchema = "public";
        }
        List<String> schemaCandidates = collectCaseVariants(targetSchema);
        String sql = "SELECT fk.fk_table, a_fk.attname AS fk_col, fk.pk_table, a_pk.attname AS pk_col "
                + "FROM ("
                + "  SELECT sub.conrelid, sub.confrelid, sub.fk_table, sub.pk_table, "
                + "         sub.conkey[sub.idx] AS fk_attnum, sub.confkey[sub.idx] AS pk_attnum "
                + "  FROM ("
                + "    SELECT con.conrelid, con.confrelid, c.relname AS fk_table, p.relname AS pk_table, "
                + "           con.conkey, con.confkey, generate_subscripts(con.conkey, 1) AS idx "
                + "    FROM pg_constraint con "
                + "    JOIN pg_class c ON c.oid = con.conrelid "
                + "    JOIN pg_namespace nc ON nc.oid = c.relnamespace "
                + "    JOIN pg_class p ON p.oid = con.confrelid "
                + "    WHERE con.contype = 'f' AND nc.nspname IN (" + buildPlaceholders(schemaCandidates.size()) + ")"
                + "  ) sub"
                + ") fk "
                + "JOIN pg_attribute a_fk ON a_fk.attrelid = fk.conrelid AND a_fk.attnum = fk.fk_attnum "
                + "JOIN pg_attribute a_pk ON a_pk.attrelid = fk.confrelid AND a_pk.attnum = fk.pk_attnum";

        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < schemaCandidates.size(); i++) {
                ps.setString(i + 1, schemaCandidates.get(i));
            }
            try { ps.setQueryTimeout(SAMPLE_QUERY_TIMEOUT_SEC); } catch (Throwable ignored) {}
            try { ps.setFetchSize(2000); } catch (Throwable ignored) {}
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String fkTable = trimToNull(rs.getString(1));
                    String fkCol = trimToNull(rs.getString(2));
                    String pkTable = trimToNull(rs.getString(3));
                    String pkCol = trimToNull(rs.getString(4));
                    if (fkTable != null && fkCol != null && pkTable != null && pkCol != null) {
                        String fkTableUpper = fkTable.toUpperCase(Locale.ROOT);
                        if (!metaByUpper.containsKey(fkTableUpper)) {
                            continue;
                        }
                        out.add(fkTableUpper + "|" + fkCol.toUpperCase(Locale.ROOT) + "->"
                                + pkTable.toUpperCase(Locale.ROOT) + "|" + pkCol.toUpperCase(Locale.ROOT));
                    }
                }
            }
            return true;
        } catch (Exception e) {
            log.debug("Batch PG/openGauss pg_constraint FK query failed (schema={}): {}", targetSchema, e.getMessage());
            return false;
        }
    }

    /**
     * Single-query information_schema.KEY_COLUMN_USAGE lookup for MySQL / MariaDB.
     */
    private boolean loadMysqlPhysicalFks(Connection conn,
                                         String effectiveSchema,
                                         Map<String, TableMeta> metaByUpper,
                                         Set<String> out) {
        String targetSchema = !isBlank(effectiveSchema) ? effectiveSchema.trim() : null;
        if (isBlank(targetSchema)) {
            try {
                targetSchema = conn.getCatalog();
            } catch (Throwable ignored) {
            }
        }
        if (isBlank(targetSchema)) {
            return false;
        }
        String sql = "SELECT table_name, column_name, referenced_table_name, referenced_column_name "
                + "FROM information_schema.KEY_COLUMN_USAGE "
                + "WHERE table_schema = ? AND referenced_table_name IS NOT NULL AND referenced_column_name IS NOT NULL";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, targetSchema);
            try { ps.setQueryTimeout(SAMPLE_QUERY_TIMEOUT_SEC); } catch (Throwable ignored) {}
            try { ps.setFetchSize(2000); } catch (Throwable ignored) {}
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String fkTable = trimToNull(rs.getString(1));
                    String fkCol = trimToNull(rs.getString(2));
                    String pkTable = trimToNull(rs.getString(3));
                    String pkCol = trimToNull(rs.getString(4));
                    if (fkTable != null && fkCol != null && pkTable != null && pkCol != null) {
                        String fkTableUpper = fkTable.toUpperCase(Locale.ROOT);
                        if (!metaByUpper.containsKey(fkTableUpper)) {
                            continue;
                        }
                        out.add(fkTableUpper + "|" + fkCol.toUpperCase(Locale.ROOT) + "->"
                                + pkTable.toUpperCase(Locale.ROOT) + "|" + pkCol.toUpperCase(Locale.ROOT));
                    }
                }
            }
            return true;
        } catch (Exception e) {
            log.debug("Batch MySQL KEY_COLUMN_USAGE FK query failed (schema={}): {}", targetSchema, e.getMessage());
            return false;
        }
    }

    private void loadPhysicalForeignKeysViaJdbcMeta(Connection conn,
                                                    String effectiveSchema,
                                                    Map<String, TableMeta> metaByUpper,
                                                    Set<String> result) {
        try {
            DatabaseMetaData dmd = conn.getMetaData();
            String catalog = null;
            try {
                catalog = conn.getCatalog();
            } catch (Throwable ignored) {
            }
            for (TableMeta tm : metaByUpper.values()) {
                String schemaToQuery = !isBlank(tm.getSchema()) ? tm.getSchema() : effectiveSchema;
                try (ResultSet rs = dmd.getImportedKeys(catalog, schemaToQuery, tm.getTableName())) {
                    while (rs.next()) {
                        String fkTable = rs.getString("FKTABLE_NAME");
                        String fkCol = rs.getString("FKCOLUMN_NAME");
                        String pkTable = rs.getString("PKTABLE_NAME");
                        String pkCol = rs.getString("PKCOLUMN_NAME");
                        if (!isBlank(fkTable) && !isBlank(fkCol) && !isBlank(pkTable) && !isBlank(pkCol)) {
                            String key = fkTable.trim().toUpperCase(Locale.ROOT) + "|"
                                    + fkCol.trim().toUpperCase(Locale.ROOT) + "->"
                                    + pkTable.trim().toUpperCase(Locale.ROOT) + "|"
                                    + pkCol.trim().toUpperCase(Locale.ROOT);
                            result.add(key);
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
    }

    // =========================================================================
    // Project Job / DAG Association & Cycle Detection
    // =========================================================================

    private ProjectJobIndex buildProjectJobIndex(List<MigMappingJob> jobs) {
        ProjectJobIndex idx = new ProjectJobIndex();
        if (jobs == null) {
            return idx;
        }
        for (MigMappingJob j : jobs) {
            if (j == null || isBlank(j.getJobCode())) {
                continue;
            }
            String code = j.getJobCode().trim();
            idx.depsGraph.put(code, new LinkedHashSet<String>(parseDependsOnList(j.getDependsOnJson())));
            if (isBlank(j.getDslJson())) {
                continue;
            }
            try {
                MappingJobDsl dsl = objectMapper.readValue(j.getDslJson(), MappingJobDsl.class);
                if (dsl == null) {
                    continue;
                }
                if (dsl.getIdMappingOutput() != null && dsl.getIdMappingOutput().isEnabled()
                        && !isBlank(dsl.getIdMappingOutput().getDomain())) {
                    idx.jobIdDomains.put(code, dsl.getIdMappingOutput().getDomain().trim());
                }
                if (dsl.getSource() != null) {
                    MappingJobDsl.SourceSpec src = dsl.getSource();
                    if (src.getBaseTable() != null && !isBlank(src.getBaseTable().getTable())) {
                        registerTableJob(idx, src.getBaseTable().getTable().trim(), j, true);
                    }
                    if (src.getJoins() != null) {
                        for (MappingJobDsl.JoinSpec js : src.getJoins()) {
                            if (js != null && !isBlank(js.getTable())) {
                                registerTableJob(idx, js.getTable().trim(), j, false);
                            }
                        }
                    }
                    if (src.getUnionSources() != null) {
                        for (MappingJobDsl.UnionSourceSpec us : src.getUnionSources()) {
                            if (us != null && !isBlank(us.getTable())) {
                                registerTableJob(idx, us.getTable().trim(), j, false);
                            }
                        }
                    }
                }
            } catch (Exception ignored) {
            }
        }
        return idx;
    }

    private void registerTableJob(ProjectJobIndex idx, String tableName, MigMappingJob job, boolean isBaseTable) {
        String upper = tableName.toUpperCase(Locale.ROOT);
        if (!idx.mappedTableOriginalNames.containsKey(upper)) {
            idx.mappedTableOriginalNames.put(upper, tableName);
        }
        List<JobBinding> list = idx.tableToJobs.get(upper);
        if (list == null) {
            list = new ArrayList<JobBinding>();
            idx.tableToJobs.put(upper, list);
        }
        for (JobBinding existing : list) {
            if (existing.job.getId() != null && existing.job.getId().equals(job.getId())) {
                if (isBaseTable) {
                    existing.isBaseTable = true;
                }
                return;
            }
        }
        list.add(new JobBinding(job, isBaseTable));
    }

    private void attachJobAndDagMetadata(ImplicitFkRelation rel, ProjectJobIndex jobIndex) {
        MigMappingJob childJob = pickPrimaryJobForTable(jobIndex, rel.getChildTable());
        MigMappingJob parentJob = pickPrimaryJobForTable(jobIndex, rel.getParentTable());

        if (childJob != null) {
            rel.setChildJobId(childJob.getId());
            rel.setChildJobCode(childJob.getJobCode());
            rel.setChildJobName(childJob.getJobName());
        }
        if (parentJob != null) {
            rel.setParentJobId(parentJob.getId());
            rel.setParentJobCode(parentJob.getJobCode());
            rel.setParentJobName(parentJob.getJobName());
        }

        boolean sameJob = childJob != null && parentJob != null
                && safeStr(childJob.getJobCode()).equals(safeStr(parentJob.getJobCode()));
        if (childJob != null && parentJob != null && !sameJob && !rel.isSelfReference()) {
            String childCode = childJob.getJobCode().trim();
            String parentCode = parentJob.getJobCode().trim();
            Set<String> curDeps = jobIndex.depsGraph.get(childCode);
            boolean already = curDeps != null && curDeps.contains(parentCode);
            rel.setAlreadyInDag(already);
            if (!already) {
                boolean cycle = findDependencyPath(jobIndex.depsGraph, parentCode, childCode) != null;
                rel.setWouldCreateCycle(cycle);
                rel.setCanApplyDep(!cycle);
            } else {
                rel.setWouldCreateCycle(false);
                rel.setCanApplyDep(false);
            }
        } else {
            rel.setAlreadyInDag(false);
            rel.setWouldCreateCycle(false);
            rel.setCanApplyDep(false);
        }

        // Build recommended idLookup expression
        String domain = null;
        if (parentJob != null && !isBlank(parentJob.getJobCode())) {
            domain = jobIndex.jobIdDomains.get(parentJob.getJobCode().trim());
        }
        if (isBlank(domain)) {
            domain = stripTablePrefixes(rel.getParentTable().trim().toUpperCase(Locale.ROOT));
        }
        rel.setRecommendedIdLookupExpr("idLookup('" + domain + "', " + rel.getChildColumn() + ")");
    }

    private MigMappingJob pickPrimaryJobForTable(ProjectJobIndex jobIndex, String tableName) {
        if (isBlank(tableName)) {
            return null;
        }
        List<JobBinding> bindings = jobIndex.tableToJobs.get(tableName.trim().toUpperCase(Locale.ROOT));
        if (bindings == null || bindings.isEmpty()) {
            return null;
        }
        // Prefer enabled + baseTable job
        JobBinding best = bindings.get(0);
        for (int i = 1; i < bindings.size(); i++) {
            JobBinding cur = bindings.get(i);
            int curScore = (cur.isBaseTable ? 2 : 0) + (cur.job.getEnabled() != null && cur.job.getEnabled() == 1 ? 1 : 0);
            int bestScore = (best.isBaseTable ? 2 : 0) + (best.job.getEnabled() != null && best.job.getEnabled() == 1 ? 1 : 0);
            if (curScore > bestScore) {
                best = cur;
            }
        }
        return best.job;
    }

    /**
     * BFS on dependency graph (node -> its dependencies) to check whether startCode directly or
     * transitively depends on targetCode. Returns the chain [startCode, ..., targetCode] if reachable, else null.
     */
    private static List<String> findDependencyPath(Map<String, LinkedHashSet<String>> depsGraph,
                                                   String startCode,
                                                   String targetCode) {
        if (startCode == null || targetCode == null) {
            return null;
        }
        if (startCode.equals(targetCode)) {
            return Collections.singletonList(startCode);
        }
        Deque<String> queue = new ArrayDeque<String>();
        Map<String, String> prev = new HashMap<String, String>();
        Set<String> visited = new HashSet<String>();
        queue.add(startCode);
        visited.add(startCode);

        while (!queue.isEmpty()) {
            String cur = queue.poll();
            Set<String> nexts = depsGraph.get(cur);
            if (nexts == null || nexts.isEmpty()) {
                continue;
            }
            for (String dep : nexts) {
                if (targetCode.equals(dep)) {
                    List<String> path = new ArrayList<String>();
                    path.add(targetCode);
                    String walk = cur;
                    while (walk != null) {
                        path.add(walk);
                        walk = prev.get(walk);
                    }
                    Collections.reverse(path);
                    return path;
                }
                if (visited.add(dep)) {
                    prev.put(dep, cur);
                    queue.add(dep);
                }
            }
        }
        return null;
    }

    private List<ImplicitFkRelation> deduplicateBestParentPerChildColumn(List<ImplicitFkRelation> relations) {
        Map<String, List<ImplicitFkRelation>> grouped = new LinkedHashMap<String, List<ImplicitFkRelation>>();
        for (ImplicitFkRelation rel : relations) {
            String key = rel.getChildTable().toUpperCase(Locale.ROOT) + "|" + rel.getChildColumn().toUpperCase(Locale.ROOT);
            List<ImplicitFkRelation> list = grouped.get(key);
            if (list == null) {
                list = new ArrayList<ImplicitFkRelation>();
                grouped.put(key, list);
            }
            list.add(rel);
        }

        List<ImplicitFkRelation> out = new ArrayList<ImplicitFkRelation>();
        for (List<ImplicitFkRelation> list : grouped.values()) {
            Collections.sort(list, new Comparator<ImplicitFkRelation>() {
                @Override
                public int compare(ImplicitFkRelation a, ImplicitFkRelation b) {
                    if (a.isPhysicalFk() != b.isPhysicalFk()) return a.isPhysicalFk() ? -1 : 1;
                    if (a.isParentPrimaryKey() != b.isParentPrimaryKey()) return a.isParentPrimaryKey() ? -1 : 1;
                    int c = Double.compare(b.getConfidence(), a.getConfidence());
                    if (c != 0) return c;
                    return Double.compare(b.getNamingScore(), a.getNamingScore());
                }
            });
            ImplicitFkRelation top = list.get(0);
            out.add(top);
            // Retain additional physical FKs if composite/multi-target exists
            for (int i = 1; i < list.size(); i++) {
                if (list.get(i).isPhysicalFk()) {
                    out.add(list.get(i));
                }
            }
        }
        return out;
    }

    /**
     * Disambiguates symmetric reverse pairs (A.k -> B.k and B.k -> A.k) typical of 1:0..1 master/extension tables.
     * Suppresses the lower-inclusion reverse false positive (e.g. OLD_CUSTOMER -> OLD_CUSTOMER_EXT) so master rows
     * without optional extension records are not falsely flagged as orphan-key risks.
     */
    private List<ImplicitFkRelation> disambiguateSymmetricMasterExtensionPairs(List<ImplicitFkRelation> relations,
                                                                               Map<String, TableMeta> metaByUpper,
                                                                               int sampleSize) {
        if (relations == null || relations.size() < 2) {
            return relations;
        }
        Map<String, ImplicitFkRelation> byDirectedKey = new HashMap<String, ImplicitFkRelation>(relations.size() * 2);
        for (ImplicitFkRelation rel : relations) {
            if (rel == null || rel.isSelfReference()) {
                continue;
            }
            byDirectedKey.put(directedEdgeKey(rel), rel);
        }

        Set<String> suppressedKeys = new HashSet<String>();
        for (ImplicitFkRelation relA : relations) {
            if (relA == null || relA.isSelfReference()) {
                continue;
            }
            String keyA = directedEdgeKey(relA);
            if (suppressedKeys.contains(keyA)) {
                continue;
            }
            String revKey = reverseDirectedEdgeKey(relA);
            ImplicitFkRelation relB = byDirectedKey.get(revKey);
            if (relB == null || relB == relA) {
                continue;
            }
            // Never suppress declared physical foreign keys
            if (relA.isPhysicalFk() || relB.isPhysicalFk()) {
                continue;
            }

            double incA = relA.getInclusionRatio();
            double incB = relB.getInclusionRatio();
            TableMeta metaA = metaByUpper.get(safeStr(relA.getChildTable()).trim().toUpperCase(Locale.ROOT));
            TableMeta metaB = metaByUpper.get(safeStr(relB.getChildTable()).trim().toUpperCase(Locale.ROOT));
            long rowsA = resolveTableCardinalityHint(metaA, relA.getSampleChildDistinct(), sampleSize);
            long rowsB = resolveTableCardinalityHint(metaB, relB.getSampleChildDistinct(), sampleSize);

            boolean aDominatesB = (incA >= 0.99 && (incA - incB) >= 0.05)
                    || (incA > incB + 0.0001 && rowsA > 0L && rowsB > 0L && rowsA <= (long) Math.floor(rowsB * 0.95));
            boolean bDominatesA = (incB >= 0.99 && (incB - incA) >= 0.05)
                    || (incB > incA + 0.0001 && rowsA > 0L && rowsB > 0L && rowsB <= (long) Math.floor(rowsA * 0.95));

            if (aDominatesB && !bDominatesA) {
                suppressedKeys.add(revKey);
            } else if (bDominatesA && !aDominatesB) {
                suppressedKeys.add(keyA);
            }
        }

        if (suppressedKeys.isEmpty()) {
            return relations;
        }
        List<ImplicitFkRelation> filtered = new ArrayList<ImplicitFkRelation>(relations.size() - suppressedKeys.size());
        for (ImplicitFkRelation rel : relations) {
            if (rel == null) {
                continue;
            }
            if (!rel.isSelfReference() && suppressedKeys.contains(directedEdgeKey(rel))) {
                continue;
            }
            filtered.add(rel);
        }
        return filtered;
    }

    private static String directedEdgeKey(ImplicitFkRelation rel) {
        return safeStr(rel.getChildTable()).trim().toUpperCase(Locale.ROOT) + "|"
                + safeStr(rel.getChildColumn()).trim().toUpperCase(Locale.ROOT) + "->"
                + safeStr(rel.getParentTable()).trim().toUpperCase(Locale.ROOT) + "|"
                + safeStr(rel.getParentColumn()).trim().toUpperCase(Locale.ROOT);
    }

    private static String reverseDirectedEdgeKey(ImplicitFkRelation rel) {
        return safeStr(rel.getParentTable()).trim().toUpperCase(Locale.ROOT) + "|"
                + safeStr(rel.getParentColumn()).trim().toUpperCase(Locale.ROOT) + "->"
                + safeStr(rel.getChildTable()).trim().toUpperCase(Locale.ROOT) + "|"
                + safeStr(rel.getChildColumn()).trim().toUpperCase(Locale.ROOT);
    }

    private static long resolveTableCardinalityHint(TableMeta meta, int sampleDistinct, int sampleSize) {
        if (sampleDistinct > 0 && sampleDistinct < sampleSize) {
            return sampleDistinct;
        }
        if (meta != null && meta.getEstimatedRows() != null && meta.getEstimatedRows().longValue() > 0L) {
            return meta.getEstimatedRows().longValue();
        }
        return sampleDistinct;
    }

    // =========================================================================
    // Helper Utilities
    // =========================================================================

    private String buildCacheKey(Long projectId, Long sourceDsId, String schema, List<MigMappingJob> jobs,
                                 int sampleSize, double minConfidence, boolean onlyMappedTables) {
        StringBuilder sb = new StringBuilder();
        sb.append(projectId).append('|')
                .append(sourceDsId).append('|')
                .append(schema != null ? schema.toUpperCase(Locale.ROOT) : "").append('|')
                .append(sampleSize).append('|')
                .append(Math.round(minConfidence * 1000)).append('|')
                .append(onlyMappedTables ? '1' : '0').append('|');
        if (jobs != null) {
            sb.append(jobs.size()).append(':');
            long hash = 17L;
            for (MigMappingJob j : jobs) {
                if (j == null) continue;
                hash = hash * 31L + (j.getId() != null ? j.getId().longValue() : 0L);
                hash = hash * 31L + (j.getVersion() != null ? j.getVersion().intValue() : 0);
                hash = hash * 31L + (j.getEnabled() != null ? j.getEnabled().intValue() : 0);
                hash = hash * 31L + safeStr(j.getJobCode()).hashCode();
                hash = hash * 31L + safeStr(j.getDependsOnJson()).hashCode();
            }
            sb.append(hash);
        }
        return sb.toString();
    }

    private void putDiscoverCache(String key, DiscoverResponse resp) {
        if (discoverCache.size() >= MAX_CACHE_ENTRIES) {
            discoverCache.clear();
        }
        discoverCache.put(key, new CacheEntry(resp, System.currentTimeMillis() + CACHE_TTL_MS));
    }

    private DiscoverResponse copyForCacheHit(DiscoverResponse src, long elapsedMs) {
        DiscoverResponse copy = new DiscoverResponse();
        copy.setProjectId(src.getProjectId());
        copy.setSourceSchema(src.getSourceSchema());
        copy.setSourceDbType(src.getSourceDbType());
        copy.setOnlyMappedTables(src.isOnlyMappedTables());
        copy.setSampleSize(src.getSampleSize());
        copy.setMinConfidence(src.getMinConfidence());
        copy.setFromCache(true);
        copy.setTableListTruncated(src.isTableListTruncated());
        copy.setTotalTablesScanned(src.getTotalTablesScanned());
        copy.setPhase1CandidateCount(src.getPhase1CandidateCount());
        copy.setTablesSampledCount(src.getTablesSampledCount());
        copy.setSamplingQueryCount(src.getSamplingQueryCount());
        copy.setInVerificationQueryCount(src.getInVerificationQueryCount());
        copy.setDiscoveredCount(src.getDiscoveredCount());
        copy.setActionableDepCount(src.getActionableDepCount());
        copy.setAlreadyInDagCount(src.getAlreadyInDagCount());
        copy.setOrphanRiskCount(src.getOrphanRiskCount());
        copy.setPhysicalFkCount(src.getPhysicalFkCount());
        copy.setElapsedMs(elapsedMs);
        copy.setRelations(src.getRelations());
        return copy;
    }

    private List<String> parseDependsOnList(String json) {
        if (isBlank(json)) {
            return Collections.emptyList();
        }
        try {
            List<String> list = objectMapper.readValue(json, new TypeReference<List<String>>() {});
            if (list == null) {
                return Collections.emptyList();
            }
            List<String> clean = new ArrayList<String>(list.size());
            for (String item : list) {
                if (!isBlank(item)) {
                    clean.add(item.trim());
                }
            }
            return clean;
        } catch (Exception e) {
            return Collections.emptyList();
        }
    }

    private static MigMappingJob resolveJob(String code,
                                            Map<String, MigMappingJob> byExactCode,
                                            Map<String, MigMappingJob> byUpperCode) {
        MigMappingJob exact = byExactCode.get(code);
        return exact != null ? exact : byUpperCode.get(code.toUpperCase(Locale.ROOT));
    }

    private static AppliedEdgeResult edgeResult(String childCode, String parentCode,
                                                String childName, String parentName,
                                                String status, String reason) {
        AppliedEdgeResult r = new AppliedEdgeResult();
        r.setChildJobCode(childCode);
        r.setParentJobCode(parentCode);
        r.setChildJobName(childName);
        r.setParentJobName(parentName);
        r.setStatus(status);
        r.setReason(reason);
        return r;
    }

    private static List<ColumnMeta> resolveChildPkColumns(TableMeta childMeta, ColumnMeta childCol) {
        List<ColumnMeta> pkCols = new ArrayList<ColumnMeta>();
        Set<String> seen = new HashSet<String>();
        if (childMeta.getPrimaryKeys() != null) {
            for (String pkName : childMeta.getPrimaryKeys()) {
                ColumnMeta cm = findColumnMeta(childMeta, pkName);
                if (cm != null && seen.add(cm.getName().toUpperCase(Locale.ROOT))) {
                    pkCols.add(cm);
                    if (pkCols.size() >= 2) {
                        return pkCols;
                    }
                }
            }
        }
        if (pkCols.isEmpty()) {
            for (ColumnMeta cm : childMeta.getColumns()) {
                if (cm != null && cm.isPrimaryKey() && seen.add(cm.getName().toUpperCase(Locale.ROOT))) {
                    pkCols.add(cm);
                    if (pkCols.size() >= 2) {
                        return pkCols;
                    }
                }
            }
        }
        if (pkCols.isEmpty()) {
            // Fallback to first non-FK identifier column if table has no explicit PK
            for (ColumnMeta cm : childMeta.getColumns()) {
                if (cm != null && !cm.getName().equalsIgnoreCase(childCol.getName())
                        && isEligibleFkType(cm.getCanonicalType())) {
                    pkCols.add(cm);
                    break;
                }
            }
        }
        return pkCols;
    }

    private static TableMeta findTableMeta(Map<String, TableMeta> metaMap, String tableName) {
        if (metaMap == null || isBlank(tableName)) {
            return null;
        }
        TableMeta direct = metaMap.get(tableName);
        if (direct != null) {
            return direct;
        }
        for (Map.Entry<String, TableMeta> e : metaMap.entrySet()) {
            if (e.getKey() != null && e.getKey().equalsIgnoreCase(tableName)) {
                return e.getValue();
            }
            if (e.getValue() != null && e.getValue().getTableName() != null
                    && e.getValue().getTableName().equalsIgnoreCase(tableName)) {
                return e.getValue();
            }
        }
        return null;
    }

    private static ColumnMeta findColumnMeta(TableMeta meta, String colName) {
        if (meta == null || meta.getColumns() == null || isBlank(colName)) {
            return null;
        }
        for (ColumnMeta cm : meta.getColumns()) {
            if (cm != null && cm.getName() != null && cm.getName().equalsIgnoreCase(colName)) {
                return cm;
            }
        }
        return null;
    }

    private static List<ColumnMeta> resolveColumnsByName(TableMeta meta, Set<String> colNames) {
        List<ColumnMeta> cols = new ArrayList<ColumnMeta>(colNames.size());
        Set<String> seen = new HashSet<String>();
        for (String name : colNames) {
            ColumnMeta cm = findColumnMeta(meta, name);
            if (cm != null && seen.add(cm.getName().trim().toUpperCase(Locale.ROOT))) {
                cols.add(cm);
            }
        }
        return cols;
    }

    private static void addRequiredCol(Map<String, Set<String>> map, String tableUpper, String colName) {
        Set<String> cols = map.get(tableUpper);
        if (cols == null) {
            cols = new LinkedHashSet<String>();
            map.put(tableUpper, cols);
        }
        cols.add(colName);
    }

    private static Object readColumnSafe(TypeMapper typeMapper, ResultSet rs, int index, ColumnMeta meta) {
        try {
            if (typeMapper != null && meta != null) {
                return typeMapper.readValue(rs, index, meta);
            }
            return rs.getObject(index);
        } catch (Throwable t) {
            try {
                return rs.getObject(index);
            } catch (Throwable ignored) {
                return null;
            }
        }
    }

    private static String normalizeValueKey(Object val) {
        if (val == null) {
            return null;
        }
        if (val instanceof BigDecimal) {
            BigDecimal bd = ((BigDecimal) val).stripTrailingZeros();
            return bd.toPlainString();
        }
        if (val instanceof Integer || val instanceof Long || val instanceof Short || val instanceof Byte) {
            return String.valueOf(((Number) val).longValue());
        }
        if (val instanceof Number) {
            double d = ((Number) val).doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d)) {
                return null;
            }
            if (d == Math.rint(d) && Math.abs(d) < 9e15) {
                return String.valueOf((long) d);
            }
            return BigDecimal.valueOf(d).stripTrailingZeros().toPlainString();
        }
        String s = String.valueOf(val).trim();
        return s.isEmpty() ? null : s;
    }

    private static String formatDisplayValue(Object val) {
        if (val == null) {
            return "NULL";
        }
        String norm = normalizeValueKey(val);
        return norm != null ? norm : String.valueOf(val);
    }

    private static Object coerceForBinding(String normKey, Object rawVal, CanonicalType targetType) {
        if (normKey == null) {
            return null;
        }
        if (targetType == null) {
            return rawVal != null ? rawVal : normKey;
        }
        if (targetType == CanonicalType.STRING) {
            return normKey;
        }
        if (targetType == CanonicalType.TINYINT || targetType == CanonicalType.SMALLINT || targetType == CanonicalType.INT) {
            try {
                long lv = Long.parseLong(normKey);
                if (lv >= Integer.MIN_VALUE && lv <= Integer.MAX_VALUE) {
                    return Integer.valueOf((int) lv);
                }
                return Long.valueOf(lv);
            } catch (Exception e) {
                return null;
            }
        }
        if (targetType == CanonicalType.BIGINT) {
            try {
                return Long.valueOf(Long.parseLong(normKey));
            } catch (Exception e) {
                return null;
            }
        }
        if (targetType == CanonicalType.DECIMAL) {
            try {
                return new BigDecimal(normKey);
            } catch (Exception e) {
                return null;
            }
        }
        return rawVal != null ? rawVal : normKey;
    }

    private static String stripTablePrefixes(String tableUpper) {
        String s = tableUpper != null ? tableUpper.trim().toUpperCase(Locale.ROOT) : "";
        boolean stripped = true;
        while (stripped) {
            stripped = false;
            for (String p : TABLE_PREFIXES) {
                if (s.startsWith(p) && s.length() > p.length() + 1) {
                    s = s.substring(p.length());
                    stripped = true;
                    break;
                }
            }
        }
        return s;
    }

    private static String extractKeySuffix(String colUpper) {
        for (String suf : KEY_SUFFIXES) {
            if (colUpper.endsWith(suf) && colUpper.length() > suf.length()) {
                return suf;
            }
        }
        return null;
    }

    private static String stripKeySuffix(String colUpper) {
        String suf = extractKeySuffix(colUpper);
        if (suf == null) {
            return null;
        }
        String stem = colUpper.substring(0, colUpper.length() - suf.length());
        if (stem.startsWith("FK_") && stem.length() > 3) {
            stem = stem.substring(3);
        } else if (stem.startsWith("REF_") && stem.length() > 4) {
            stem = stem.substring(4);
        }
        return stem;
    }

    private static String singularize(String s) {
        if (s == null || s.length() <= 3) {
            return s != null ? s : "";
        }
        if (s.endsWith("IES") && s.length() > 4) {
            return s.substring(0, s.length() - 3) + "Y";
        }
        if ((s.endsWith("SES") || s.endsWith("XES") || s.endsWith("CHES") || s.endsWith("SHES")) && s.length() > 4) {
            return s.substring(0, s.length() - 2);
        }
        if (s.endsWith("S") && !s.endsWith("SS") && !s.endsWith("US") && !s.endsWith("IS")) {
            return s.substring(0, s.length() - 1);
        }
        return s;
    }

    private static String canonicalizeStem(String stem) {
        if (stem == null) {
            return "";
        }
        String hit = ABBREV_CANONICAL.get(stem);
        return hit != null ? hit : stem;
    }

    private static List<String> splitTokens(String upperName) {
        List<String> out = new ArrayList<String>();
        if (isBlank(upperName)) {
            return out;
        }
        String[] parts = upperName.split("_+");
        for (String p : parts) {
            if (!p.isEmpty()) {
                out.add(p);
            }
        }
        return out;
    }

    private static Set<String> extractCommentTokens(String comment) {
        Set<String> tokens = new HashSet<String>();
        if (isBlank(comment)) {
            return tokens;
        }
        Matcher cnMatcher = CN_TOKEN_PATTERN.matcher(comment);
        while (cnMatcher.find()) {
            String tok = cnMatcher.group();
            // Extract both full phrase and 2-char domain roots (e.g., "所属部门信息" -> "部门")
            addIfMeaningfulCommentToken(tokens, tok);
            if (tok.length() > 2) {
                for (int i = 0; i <= tok.length() - 2; i++) {
                    addIfMeaningfulCommentToken(tokens, tok.substring(i, i + 2));
                }
            }
        }
        Matcher enMatcher = EN_TOKEN_PATTERN.matcher(comment);
        while (enMatcher.find()) {
            String tok = enMatcher.group().toLowerCase(Locale.ROOT);
            if (tok.length() >= 3 && !COMMENT_STOP_WORDS.contains(tok)) {
                tokens.add(tok);
            }
        }
        return tokens;
    }

    private static void addIfMeaningfulCommentToken(Set<String> tokens, String tok) {
        if (tok != null && tok.length() >= 2 && !COMMENT_STOP_WORDS.contains(tok)) {
            tokens.add(tok);
        }
    }

    private static void sortCandidatesDesc(List<CandidatePair> list) {
        Collections.sort(list, new Comparator<CandidatePair>() {
            @Override
            public int compare(CandidatePair a, CandidatePair b) {
                if (a.physicalFk != b.physicalFk) {
                    return a.physicalFk ? -1 : 1;
                }
                int c = Double.compare(b.namingScore, a.namingScore);
                if (c != 0) return c;
                return a.childTableUpper.compareTo(b.childTableUpper);
            }
        });
    }

    private static String buildPlaceholders(int count) {
        StringBuilder sb = new StringBuilder(count * 2);
        for (int i = 0; i < count; i++) {
            if (i > 0) sb.append(',');
            sb.append('?');
        }
        return sb.toString();
    }

    private static String resolveEffectiveSchema(String explicitSchema, String defaultSchema) {
        if (!isBlank(explicitSchema)) {
            return explicitSchema.trim();
        }
        if (!isBlank(defaultSchema)) {
            return defaultSchema.trim();
        }
        return null;
    }

    private static String normalizeDbType(String raw) {
        if (isBlank(raw)) return "GENERIC";
        String up = raw.trim().toUpperCase(Locale.ROOT);
        if ("DM".equals(up) || "DAMENG".equals(up) || "DM8".equals(up)) return "DM8";
        if ("GAUSSDB".equals(up) || "OPENGAUSS".equals(up)) return "OPENGAUSS";
        if ("PG".equals(up) || "POSTGRES".equals(up) || "POSTGRESQL".equals(up)) return "POSTGRESQL";
        if ("MARIADB".equals(up) || "MYSQL".equals(up)) return "MYSQL";
        if ("ORACLE".equals(up)) return "ORACLE";
        if ("H2".equals(up)) return "H2";
        return up;
    }

    private static String resolveUpperOwner(Connection conn, String schema) {
        if (!isBlank(schema)) {
            return schema.trim().toUpperCase(Locale.ROOT);
        }
        try {
            String cs = conn.getSchema();
            if (!isBlank(cs)) {
                return cs.trim().toUpperCase(Locale.ROOT);
            }
        } catch (Throwable ignored) {
        }
        return resolveLoginUserUpper(conn);
    }

    private static String resolveLoginUserUpper(Connection conn) {
        try {
            String user = conn.getMetaData() != null ? conn.getMetaData().getUserName() : null;
            if (!isBlank(user)) {
                return user.trim().toUpperCase(Locale.ROOT);
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static List<String> collectCaseVariants(String name) {
        Set<String> variants = new LinkedHashSet<String>();
        if (!isBlank(name)) {
            String trimmed = name.trim();
            variants.add(trimmed);
            variants.add(trimmed.toLowerCase(Locale.ROOT));
            variants.add(trimmed.toUpperCase(Locale.ROOT));
        }
        return new ArrayList<String>(variants);
    }

    private static String trimToNull(String s) {
        if (s == null) {
            return null;
        }
        String t = s.trim();
        return t.isEmpty() ? null : t;
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    private static String safeStr(String s) {
        return s != null ? s : "";
    }

    private static int clampInt(int val, int min, int max) {
        return Math.max(min, Math.min(max, val));
    }

    private static double clampDouble(double val, double min, double max) {
        return Math.max(min, Math.min(max, val));
    }

    private static double round4(double v) {
        return Math.round(v * 10000.0) / 10000.0;
    }

    // =========================================================================
    // Internal Helper Structures
    // =========================================================================

    private enum TypeCompatibility {
        EXACT,
        LOOSE_CROSS_FAMILY,
        INCOMPATIBLE
    }

    private static final class CacheEntry {
        final DiscoverResponse response;
        final long expiresAt;

        CacheEntry(DiscoverResponse response, long expiresAt) {
            this.response = response;
            this.expiresAt = expiresAt;
        }
    }

    private static final class TableProfile {
        String tableUpper;
        TableMeta meta;
        String strippedName;
        String singularName;
        String canonicalStem;
        List<String> tokens = new ArrayList<String>();
        Set<String> commentTokens = new HashSet<String>();
        List<ParentKeyCandidate> parentKeys = new ArrayList<ParentKeyCandidate>();
    }

    private static final class ParentKeyCandidate {
        final ColumnMeta col;
        final double priority;
        final boolean isExplicitPk;

        ParentKeyCandidate(ColumnMeta col, double priority, boolean isExplicitPk) {
            this.col = col;
            this.priority = priority;
            this.isExplicitPk = isExplicitPk;
        }
    }

    private static final class NamingScoreResult {
        final double score;
        final String reason;

        NamingScoreResult(double score, String reason) {
            this.score = score;
            this.reason = reason;
        }
    }

    private static final class CandidatePair {
        String childTableUpper;
        TableMeta childMeta;
        ColumnMeta childCol;
        String parentTableUpper;
        TableMeta parentMeta;
        ColumnMeta parentCol;
        double namingScore;
        boolean physicalFk;
        String matchReason;
    }

    private static final class TableSampleData {
        final Map<String, ColumnSampleData> columns = new HashMap<String, ColumnSampleData>();
        boolean exhausted;
    }

    private static final class ColumnSampleData {
        final Map<String, Object> normToRaw = new LinkedHashMap<String, Object>();
    }

    private static final class ParentLookupTask {
        final TableMeta parentMeta;
        final ColumnMeta parentCol;
        final Map<String, Object> probeNormToRaw = new LinkedHashMap<String, Object>();

        ParentLookupTask(TableMeta parentMeta, ColumnMeta parentCol) {
            this.parentMeta = parentMeta;
            this.parentCol = parentCol;
        }
    }

    private static final class ProjectJobIndex {
        final Map<String, String> mappedTableOriginalNames = new LinkedHashMap<String, String>();
        final Map<String, List<JobBinding>> tableToJobs = new HashMap<String, List<JobBinding>>();
        final Map<String, LinkedHashSet<String>> depsGraph = new HashMap<String, LinkedHashSet<String>>();
        final Map<String, String> jobIdDomains = new HashMap<String, String>();
    }

    private static final class JobBinding {
        final MigMappingJob job;
        boolean isBaseTable;

        JobBinding(MigMappingJob job, boolean isBaseTable) {
            this.job = job;
            this.isBaseTable = isBaseTable;
        }
    }

    private static final class OracleFkConstraint {
        final String fkOwner;
        final String fkConsName;
        final String fkTableUpper;
        final String rOwner;
        final String rConsName;

        OracleFkConstraint(String fkOwner, String fkConsName, String fkTableUpper, String rOwner, String rConsName) {
            this.fkOwner = fkOwner;
            this.fkConsName = fkConsName;
            this.fkTableUpper = fkTableUpper;
            this.rOwner = rOwner;
            this.rConsName = rConsName;
        }
    }

    private static final class ConsColRef {
        final String tableUpper;
        final String colUpper;

        ConsColRef(String tableUpper, String colUpper) {
            this.tableUpper = tableUpper;
            this.colUpper = colUpper;
        }
    }

    // =========================================================================
    // Public Request / Response DTOs
    // =========================================================================

    @Data
    public static class DiscoverRequest {
        private Integer sampleSize;
        private Double minConfidence;
        private Boolean onlyMappedTables;
        private Boolean forceRefresh;
    }

    @Data
    public static class DiscoverResponse {
        private Long projectId;
        private String sourceSchema;
        private String sourceDbType;
        private boolean onlyMappedTables;
        private int sampleSize;
        private double minConfidence;
        private boolean fromCache;
        private boolean tableListTruncated;
        private int totalTablesScanned;
        private int phase1CandidateCount;
        private int tablesSampledCount;
        private int samplingQueryCount;
        private int inVerificationQueryCount;
        private int discoveredCount;
        private int actionableDepCount;
        private int alreadyInDagCount;
        private int orphanRiskCount;
        private int physicalFkCount;
        private long elapsedMs;
        private List<ImplicitFkRelation> relations = new ArrayList<ImplicitFkRelation>();
    }

    @Data
    public static class ImplicitFkRelation {
        private String relationKey;
        private String childTable;
        private String childTableComment;
        private String childColumn;
        private String childColumnComment;
        private String childCanonicalType;
        private String parentTable;
        private String parentTableComment;
        private String parentColumn;
        private String parentColumnComment;
        private String parentCanonicalType;
        private boolean parentPrimaryKey;
        private boolean physicalFk;
        private boolean selfReference;
        private double namingScore;
        private double inclusionRatio;
        private double orphanRatio;
        private double confidence;
        private int sampleChildDistinct;
        private int sampleParentDistinct;
        private int matchedSampleCount;
        private int orphanSampleCount;
        private List<String> sampleOrphanValues = new ArrayList<String>();
        private String matchReason;
        private Long childJobId;
        private String childJobCode;
        private String childJobName;
        private Long parentJobId;
        private String parentJobCode;
        private String parentJobName;
        private boolean alreadyInDag;
        private boolean wouldCreateCycle;
        private boolean canApplyDep;
        private String recommendedIdLookupExpr;
    }

    @Data
    public static class ApplyDepsRequest {
        private List<DepEdgeInput> edges = new ArrayList<DepEdgeInput>();
    }

    @Data
    public static class DepEdgeInput {
        private String childJobCode;
        private String parentJobCode;
    }

    @Data
    public static class ApplyDepsResponse {
        private int appliedCount;
        private int skippedCount;
        private int rejectedCount;
        private List<AppliedEdgeResult> applied = new ArrayList<AppliedEdgeResult>();
        private List<AppliedEdgeResult> skipped = new ArrayList<AppliedEdgeResult>();
        private List<AppliedEdgeResult> rejected = new ArrayList<AppliedEdgeResult>();
    }

    @Data
    public static class AppliedEdgeResult {
        private String childJobCode;
        private String parentJobCode;
        private String childJobName;
        private String parentJobName;
        private String status; // APPLIED / SKIPPED / REJECTED
        private String reason;
    }

    @Data
    public static class OrphanScanRequest {
        private String childTable;
        private String childColumn;
        private String parentTable;
        private String parentColumn;
        private Integer sampleLimit;
    }

    @Data
    public static class OrphanScanResponse {
        private String childTable;
        private String childColumn;
        private String parentTable;
        private String parentColumn;
        private int sampleLimit;
        private long orphanRowCount;
        private long distinctOrphanKeyCount;
        private boolean countExact;
        private boolean countCapped;
        private Long estimatedChildRows;
        private List<String> primaryKeyColumns = new ArrayList<String>();
        private List<OrphanSampleRow> samples = new ArrayList<OrphanSampleRow>();
        private String sampleSql;
        private long elapsedMs;
    }

    @Data
    public static class OrphanSampleRow {
        private String fkValue;
        private Map<String, String> primaryKeys = new LinkedHashMap<String, String>();
    }
}
