package com.company.migrator.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.company.migrator.common.BizException;
import com.company.migrator.common.ErrorCode;
import com.company.migrator.config.HotSwappableControlDataSource;
import com.company.migrator.config.MetaStoreConfig;
import com.company.migrator.dto.dsl.MappingJobDsl;
import com.company.migrator.entity.MigDictGroup;
import com.company.migrator.entity.MigDictItem;
import com.company.migrator.entity.MigMappingJob;
import com.company.migrator.entity.MigProject;
import com.company.migrator.mapper.MigDictGroupMapper;
import com.company.migrator.mapper.MigDictItemMapper;
import com.company.migrator.mapper.MigMappingJobMapper;
import com.company.migrator.mapper.MigProjectMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import lombok.Data;
import org.apache.ibatis.session.ExecutorType;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Service
public class DictService {
    private static final long DICT_CACHE_TTL_MS = 60_000L;
    private static final int IN_CLAUSE_CHUNK = 500;
    private static final Pattern DICT_EXPR_CALL_PATTERN =
            Pattern.compile("\\bdict(?:OrDefault)?\\s*\\(\\s*['\"]([^'\"]+)['\"]");

    private final MigDictGroupMapper groupMapper;
    private final MigDictItemMapper itemMapper;
    private final SqlSessionFactory sqlSessionFactory;
    private final AtomicLong cacheEpoch = new AtomicLong(0L);
    private final Map<String, DictCacheEntry> projectDictCache = new ConcurrentHashMap<String, DictCacheEntry>();
    private final Map<String, CachedDictGroups> dictGroupsCache = new ConcurrentHashMap<String, CachedDictGroups>();
    private final Map<String, CachedDictCodes> dictCodesCache = new ConcurrentHashMap<String, CachedDictCodes>();

    @Autowired(required = false)
    private MigMappingJobMapper mappingJobMapper;

    @Autowired(required = false)
    private MigProjectMapper projectMapper;

    @Autowired(required = false)
    private ObjectMapper objectMapper;

    @Autowired(required = false)
    private HotSwappableControlDataSource controlDs;

    private String buildCacheKey(String suffix) {
        MetaStoreConfig ms = controlDs != null ? controlDs.getCurrentConfig() : null;
        if (ms == null) {
            return "H2||" + suffix;
        }
        String url = ms.getJdbcUrl() != null ? ms.getJdbcUrl() : "";
        String schema = ms.getSchema() != null ? ms.getSchema() : "";
        return url + "|" + schema + "|" + suffix;
    }

    private static class DictCacheEntry {
        final Map<String, Map<String, String>> data;
        final long expiresAt;
        final long epoch;

        DictCacheEntry(Map<String, Map<String, String>> data, long expiresAt, long epoch) {
            this.data = data;
            this.expiresAt = expiresAt;
            this.epoch = epoch;
        }
    }

    private static class CachedDictGroups {
        final List<DictGroupVo> groups;
        final long expiresAt;
        final long epoch;

        CachedDictGroups(List<DictGroupVo> groups, long expiresAt, long epoch) {
            this.groups = groups;
            this.expiresAt = expiresAt;
            this.epoch = epoch;
        }
    }

    private static class CachedDictCodes {
        final Set<String> codesUpper;
        final long expiresAt;
        final long epoch;

        CachedDictCodes(Set<String> codesUpper, long expiresAt, long epoch) {
            this.codesUpper = codesUpper;
            this.expiresAt = expiresAt;
            this.epoch = epoch;
        }
    }

    private void clearAllCachesNow() {
        cacheEpoch.incrementAndGet();
        projectDictCache.clear();
        dictGroupsCache.clear();
        dictCodesCache.clear();
    }

    public void evictDictCache() {
        clearAllCachesNow();
        if (TransactionSynchronizationManager.isSynchronizationActive()
                && TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    clearAllCachesNow();
                }
            });
        }
    }

    public DictService(MigDictGroupMapper groupMapper, MigDictItemMapper itemMapper,
                       SqlSessionFactory sqlSessionFactory) {
        this.groupMapper = groupMapper;
        this.itemMapper = itemMapper;
        this.sqlSessionFactory = sqlSessionFactory;
    }

    public List<DictGroupVo> listGroups(Long projectId) {
        String key = buildCacheKey(projectId == null ? "ALL" : String.valueOf(projectId));
        long now = System.currentTimeMillis();
        long startEpoch = cacheEpoch.get();
        CachedDictGroups cached = dictGroupsCache.get(key);
        if (cached != null && cached.epoch == startEpoch && cached.expiresAt > now) {
            return copyGroupVos(cached.groups);
        }

        LambdaQueryWrapper<MigDictGroup> qw = new LambdaQueryWrapper<MigDictGroup>()
                .orderByDesc(MigDictGroup::getUpdatedAt)
                .orderByDesc(MigDictGroup::getId);
        if (projectId != null) {
            qw.and(w -> w.isNull(MigDictGroup::getProjectId).or().eq(MigDictGroup::getProjectId, projectId));
        }
        List<MigDictGroup> groups = groupMapper.selectList(qw);
        List<DictGroupVo> assembled = assembleGroupVos(groups);
        if (cacheEpoch.get() == startEpoch) {
            long expiresAt = System.currentTimeMillis() + DICT_CACHE_TTL_MS;
            List<DictGroupVo> frozen = Collections.unmodifiableList(copyGroupVos(assembled));
            if (dictGroupsCache.size() > 256) {
                dictGroupsCache.clear();
            }
            dictGroupsCache.put(key, new CachedDictGroups(frozen, expiresAt, startEpoch));

            Set<String> codes = new HashSet<String>();
            for (DictGroupVo vo : assembled) {
                if (vo.getDictCode() != null && !vo.getDictCode().trim().isEmpty()) {
                    codes.add(vo.getDictCode().trim().toUpperCase());
                }
            }
            if (dictCodesCache.size() > 256) {
                dictCodesCache.clear();
            }
            dictCodesCache.put(key, new CachedDictCodes(Collections.unmodifiableSet(codes), expiresAt, startEpoch));
        }
        return assembled;
    }

    private static List<DictGroupVo> copyGroupVos(List<DictGroupVo> src) {
        if (src == null || src.isEmpty()) {
            return new ArrayList<DictGroupVo>();
        }
        List<DictGroupVo> out = new ArrayList<DictGroupVo>(src.size());
        for (DictGroupVo g : src) {
            if (g == null) {
                continue;
            }
            DictGroupVo copy = new DictGroupVo();
            copy.setId(g.getId());
            copy.setProjectId(g.getProjectId());
            copy.setDictCode(g.getDictCode());
            copy.setDictName(g.getDictName());
            copy.setRemark(g.getRemark());
            List<MigDictItem> srcItems = g.getItems();
            if (srcItems != null && !srcItems.isEmpty()) {
                List<MigDictItem> itemsCopy = new ArrayList<MigDictItem>(srcItems.size());
                for (MigDictItem it : srcItems) {
                    if (it == null) {
                        continue;
                    }
                    MigDictItem ic = new MigDictItem();
                    ic.setId(it.getId());
                    ic.setGroupId(it.getGroupId());
                    ic.setSourceVal(it.getSourceVal());
                    ic.setTargetVal(it.getTargetVal());
                    ic.setSortOrder(it.getSortOrder());
                    ic.setRemark(it.getRemark());
                    itemsCopy.add(ic);
                }
                copy.setItems(itemsCopy);
            } else {
                copy.setItems(new ArrayList<MigDictItem>());
            }
            out.add(copy);
        }
        return out;
    }

    public DictPageResult pageGroups(Long projectId, String keyword, int page, int pageSize) {
        return pageGroups(projectId, keyword, null, page, pageSize);
    }

    public DictPageResult pageGroups(Long projectId, String keyword, String scope, int page, int pageSize) {
        int safePage = Math.max(1, page);
        int safeSize = Math.min(100, Math.max(1, pageSize));
        LambdaQueryWrapper<MigDictGroup> qw = new LambdaQueryWrapper<MigDictGroup>();
        String normScope = scope != null ? scope.trim().toUpperCase() : "";
        if ("GLOBAL".equals(normScope)) {
            qw.isNull(MigDictGroup::getProjectId);
        } else if ("PROJECT".equals(normScope)) {
            if (projectId != null) {
                qw.eq(MigDictGroup::getProjectId, projectId);
            } else {
                qw.isNotNull(MigDictGroup::getProjectId);
            }
        } else if (projectId != null) {
            qw.and(w -> w.isNull(MigDictGroup::getProjectId).or().eq(MigDictGroup::getProjectId, projectId));
        }
        if (keyword != null && !keyword.trim().isEmpty()) {
            String kw = keyword.trim();
            qw.and(w -> w.like(MigDictGroup::getDictName, kw)
                    .or().like(MigDictGroup::getDictCode, kw)
                    .or().like(MigDictGroup::getRemark, kw));
        }
        qw.orderByDesc(MigDictGroup::getUpdatedAt).orderByDesc(MigDictGroup::getId);

        Page<MigDictGroup> mpPage = groupMapper.selectPage(new Page<MigDictGroup>(safePage, safeSize), qw);
        DictPageResult res = new DictPageResult();
        res.setRecords(assembleGroupVos(mpPage.getRecords()));
        res.setTotal(mpPage.getTotal());
        res.setPage(safePage);
        res.setPageSize(safeSize);
        return res;
    }

    private List<DictGroupVo> assembleGroupVos(List<MigDictGroup> groups) {
        List<DictGroupVo> vos = new ArrayList<DictGroupVo>();
        if (groups == null || groups.isEmpty()) {
            return vos;
        }
        List<Long> groupIds = new ArrayList<Long>(groups.size());
        for (MigDictGroup g : groups) {
            groupIds.add(g.getId());
        }
        List<MigDictItem> allItems = new ArrayList<MigDictItem>();
        for (int i = 0; i < groupIds.size(); i += IN_CLAUSE_CHUNK) {
            List<Long> chunk = groupIds.subList(i, Math.min(groupIds.size(), i + IN_CLAUSE_CHUNK));
            List<MigDictItem> part = itemMapper.selectList(
                    new LambdaQueryWrapper<MigDictItem>()
                            .in(MigDictItem::getGroupId, chunk)
                            .orderByAsc(MigDictItem::getSortOrder)
                            .orderByAsc(MigDictItem::getId));
            if (part != null) {
                allItems.addAll(part);
            }
        }
        Map<Long, List<MigDictItem>> itemMap = new HashMap<Long, List<MigDictItem>>();
        for (MigDictItem it : allItems) {
            itemMap.computeIfAbsent(it.getGroupId(), k -> new ArrayList<MigDictItem>()).add(it);
        }
        for (MigDictGroup g : groups) {
            DictGroupVo vo = new DictGroupVo();
            vo.setId(g.getId());
            vo.setProjectId(g.getProjectId());
            vo.setDictCode(g.getDictCode());
            vo.setDictName(g.getDictName());
            vo.setRemark(g.getRemark());
            vo.setItems(itemMap.getOrDefault(g.getId(), new ArrayList<MigDictItem>()));
            vos.add(vo);
        }
        return vos;
    }

    /** Lightweight projection of existing dict codes (upper-cased) without loading migzyz_dict_item rows. */
    public Set<String> listDictCodesUpper(Long projectId) {
        String key = buildCacheKey(projectId == null ? "ALL" : String.valueOf(projectId));
        long now = System.currentTimeMillis();
        long startEpoch = cacheEpoch.get();
        CachedDictCodes cachedCodes = dictCodesCache.get(key);
        if (cachedCodes != null && cachedCodes.epoch == startEpoch && cachedCodes.expiresAt > now) {
            return new HashSet<String>(cachedCodes.codesUpper);
        }
        CachedDictGroups cachedGroups = dictGroupsCache.get(key);
        if (cachedGroups != null && cachedGroups.epoch == startEpoch && cachedGroups.expiresAt > now) {
            Set<String> derived = new HashSet<String>();
            for (DictGroupVo g : cachedGroups.groups) {
                if (g != null && g.getDictCode() != null && !g.getDictCode().trim().isEmpty()) {
                    derived.add(g.getDictCode().trim().toUpperCase());
                }
            }
            if (cacheEpoch.get() == startEpoch) {
                if (dictCodesCache.size() > 256) {
                    dictCodesCache.clear();
                }
                dictCodesCache.put(key, new CachedDictCodes(
                        Collections.unmodifiableSet(derived), cachedGroups.expiresAt, startEpoch));
            }
            return new HashSet<String>(derived);
        }

        LambdaQueryWrapper<MigDictGroup> qw = new LambdaQueryWrapper<MigDictGroup>()
                .select(MigDictGroup::getDictCode);
        if (projectId != null) {
            qw.and(w -> w.isNull(MigDictGroup::getProjectId).or().eq(MigDictGroup::getProjectId, projectId));
        }
        List<MigDictGroup> rows = groupMapper.selectList(qw);
        Set<String> codes = new HashSet<String>();
        for (MigDictGroup g : rows) {
            if (g.getDictCode() != null && !g.getDictCode().trim().isEmpty()) {
                codes.add(g.getDictCode().trim().toUpperCase());
            }
        }
        if (cacheEpoch.get() == startEpoch) {
            if (dictCodesCache.size() > 256) {
                dictCodesCache.clear();
            }
            dictCodesCache.put(key, new CachedDictCodes(
                    Collections.unmodifiableSet(new HashSet<String>(codes)),
                    System.currentTimeMillis() + DICT_CACHE_TTL_MS,
                    startEpoch));
        }
        return codes;
    }

    /** Lightweight projection of existing dict names (lower-cased) without loading migzyz_dict_item rows. */
    public Set<String> listAllDictNamesLower() {
        List<MigDictGroup> rows = groupMapper.selectList(
                new LambdaQueryWrapper<MigDictGroup>().select(MigDictGroup::getDictName));
        Set<String> names = new HashSet<String>();
        for (MigDictGroup g : rows) {
            if (g.getDictName() != null && !g.getDictName().trim().isEmpty()) {
                names.add(g.getDictName().trim().toLowerCase());
            }
        }
        return names;
    }

    public DictGroupVo saveGroup(DictGroupVo req) {
        return saveGroupInternal(req, false, null);
    }

    private DictGroupVo saveGroupInternal(DictGroupVo req, boolean skipNameDupCheck, MigDictGroup preloadedExisting) {
        String normalizedName;
        if (skipNameDupCheck) {
            normalizedName = req.getDictName() != null ? req.getDictName().trim() : "";
            if (normalizedName.isEmpty()) {
                throw new BizException(ErrorCode.INVALID_PARAM, "字典名称不能为空");
            }
        } else {
            normalizedName = normalizeAndCheckName(req.getDictName(), req.getId());
        }
        boolean isUpdate = req.getId() != null;
        MigDictGroup g;
        LocalDateTime now = LocalDateTime.now();
        if (isUpdate) {
            g = preloadedExisting != null ? preloadedExisting : groupMapper.selectById(req.getId());
            if (g == null) {
                throw new BizException(ErrorCode.NOT_FOUND, "字典分组不存在: " + req.getId());
            }
            if (req.getDictCode() != null && !req.getDictCode().trim().isEmpty()) {
                g.setDictCode(req.getDictCode().trim());
            }
            g.setDictName(normalizedName);
            g.setProjectId(req.getProjectId());
            g.setRemark(req.getRemark());
            g.setUpdatedAt(now);
        } else {
            g = new MigDictGroup();
            g.setId(IdWorker.getId());
            g.setProjectId(req.getProjectId());
            String code = (req.getDictCode() != null && !req.getDictCode().trim().isEmpty())
                    ? req.getDictCode().trim()
                    : "DICT_" + System.currentTimeMillis() + "_"
                            + UUID.randomUUID().toString().substring(0, 4).toUpperCase();
            g.setDictCode(code);
            g.setDictName(normalizedName);
            g.setRemark(req.getRemark());
            g.setCreatedAt(now);
            g.setUpdatedAt(now);
            g.setDeleted(0);
        }

        // Single JDBC batch transaction for group write + old-item delete + batch item inserts (flush every 100)
        try (SqlSession batchSession = sqlSessionFactory.openSession(ExecutorType.BATCH, false)) {
            try {
                MigDictGroupMapper batchGroupMapper = batchSession.getMapper(MigDictGroupMapper.class);
                MigDictItemMapper batchItemMapper = batchSession.getMapper(MigDictItemMapper.class);
                if (isUpdate) {
                    batchGroupMapper.updateById(g);
                    batchItemMapper.delete(new LambdaQueryWrapper<MigDictItem>().eq(MigDictItem::getGroupId, g.getId()));
                } else {
                    batchGroupMapper.insert(g);
                }
                batchSession.flushStatements();

                if (req.getItems() != null && !req.getItems().isEmpty()) {
                    int order = 0;
                    for (MigDictItem it : req.getItems()) {
                        it.setId(IdWorker.getId());
                        it.setGroupId(g.getId());
                        it.setSortOrder(order++);
                        batchItemMapper.insert(it);
                        if (order % 100 == 0) {
                            batchSession.flushStatements();
                        }
                    }
                    batchSession.flushStatements();
                }
                batchSession.commit();
            } catch (Exception e) {
                batchSession.rollback();
                throw new BizException(ErrorCode.ENGINE_ERR, "保存字典分组失败: " + e.getMessage(), e);
            }
        }

        evictDictCache();
        req.setId(g.getId());
        req.setDictCode(g.getDictCode());
        req.setDictName(g.getDictName());
        return req;
    }

    private String normalizeAndCheckName(String rawName, Long excludeId) {
        String name = rawName != null ? rawName.trim() : "";
        if (name.isEmpty()) {
            throw new BizException(ErrorCode.INVALID_PARAM, "字典名称不能为空");
        }
        LambdaQueryWrapper<MigDictGroup> qw = new LambdaQueryWrapper<MigDictGroup>()
                .apply("LOWER(dict_name) = {0}", name.toLowerCase());
        if (excludeId != null) {
            qw.ne(MigDictGroup::getId, excludeId);
        }
        Long dupCount = groupMapper.selectCount(qw);
        if (dupCount != null && dupCount > 0) {
            throw new BizException(ErrorCode.INVALID_PARAM, "字典名称「" + name + "」已存在，请更换其他名称");
        }
        return name;
    }

    @Transactional
    public void deleteGroup(Long id) {
        itemMapper.delete(new LambdaQueryWrapper<MigDictItem>().eq(MigDictItem::getGroupId, id));
        groupMapper.deleteById(id);
        evictDictCache();
    }

    /** Loads merged dicts (global + project override) for ETL runtime lookup with short TTL write-invalidated cache. */
    public Map<String, Map<String, String>> loadProjectDicts(Long projectId) {
        String key = buildCacheKey(projectId == null ? "GLOBAL" : String.valueOf(projectId));
        long now = System.currentTimeMillis();
        long startEpoch = cacheEpoch.get();
        DictCacheEntry cached = projectDictCache.get(key);
        if (cached != null && cached.epoch == startEpoch && cached.expiresAt > now) {
            return cached.data;
        }
        Map<String, Map<String, String>> result = new HashMap<String, Map<String, String>>();
        List<DictGroupVo> groups = listGroups(projectId);
        // Apply global first, then project-specific override
        for (DictGroupVo g : groups) {
            if (g.getProjectId() == null) {
                putDict(result, g);
            }
        }
        for (DictGroupVo g : groups) {
            if (g.getProjectId() != null) {
                putDict(result, g);
            }
        }
        Map<String, Map<String, String>> unmodifiable = java.util.Collections.unmodifiableMap(result);
        if (cacheEpoch.get() == startEpoch) {
            if (projectDictCache.size() > 256) {
                projectDictCache.clear();
            }
            projectDictCache.put(key, new DictCacheEntry(unmodifiable, System.currentTimeMillis() + DICT_CACHE_TTL_MS, startEpoch));
        }
        return unmodifiable;
    }

    private void putDict(Map<String, Map<String, String>> result, DictGroupVo g) {
        Map<String, String> map = new LinkedHashMap<String, String>();
        if (g.getItems() != null) {
            for (MigDictItem it : g.getItems()) {
                map.put(it.getSourceVal(), it.getTargetVal());
            }
        }
        if (g.getDictCode() != null && !g.getDictCode().isEmpty()) {
            result.put(g.getDictCode(), map);
        }
        if (g.getDictName() != null && !g.getDictName().isEmpty() && !result.containsKey(g.getDictName())) {
            result.put(g.getDictName(), map);
        }
    }

    @Data
    public static class DictGroupVo {
        private Long id;
        private Long projectId;
        private String dictCode;
        private String dictName;
        private String remark;
        private List<MigDictItem> items = new ArrayList<MigDictItem>();
    }

    @Data
    public static class DictPageResult {
        private List<DictGroupVo> records = new ArrayList<DictGroupVo>();
        private long total;
        private int page;
        private int pageSize;
    }

    /**
     * Scans active mapping jobs to find all jobs referencing this dictionary group (by dictCode or dictName).
     */
    public DictReferenceResult findReferences(Long dictId) {
        MigDictGroup g = groupMapper.selectById(dictId);
        if (g == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "字典分组不存在: " + dictId);
        }
        String targetCode = g.getDictCode() != null ? g.getDictCode().trim() : "";
        String targetName = g.getDictName() != null ? g.getDictName().trim() : "";
        DictReferenceResult res = new DictReferenceResult();
        res.setDictCode(targetCode);
        if (mappingJobMapper == null || targetCode.isEmpty()) {
            return res;
        }

        LambdaQueryWrapper<MigMappingJob> qw = new LambdaQueryWrapper<MigMappingJob>()
                .select(MigMappingJob::getId, MigMappingJob::getProjectId,
                        MigMappingJob::getJobCode, MigMappingJob::getJobName, MigMappingJob::getDslJson);
        if (g.getProjectId() != null) {
            qw.eq(MigMappingJob::getProjectId, g.getProjectId());
        }
        List<MigMappingJob> jobs = mappingJobMapper.selectList(qw);
        ObjectMapper om = this.objectMapper != null ? this.objectMapper : new ObjectMapper();

        List<MigMappingJob> matched = new ArrayList<MigMappingJob>();
        Set<Long> matchedProjectIds = new LinkedHashSet<Long>();
        String codeLower = targetCode.toLowerCase();
        String nameLower = targetName.toLowerCase();

        for (MigMappingJob j : jobs) {
            if (j == null || j.getDslJson() == null || j.getDslJson().isEmpty()) continue;
            String dslLow = j.getDslJson().toLowerCase();
            if (!dslLow.contains(codeLower) && (nameLower.isEmpty() || !dslLow.contains(nameLower))) {
                continue;
            }
            if (dslReferencesDict(j.getDslJson(), targetCode, targetName, om)) {
                matched.add(j);
                if (j.getProjectId() != null) {
                    matchedProjectIds.add(j.getProjectId());
                }
            }
        }

        Map<Long, String> projectNames = new HashMap<Long, String>();
        if (projectMapper != null && !matchedProjectIds.isEmpty()) {
            List<MigProject> projects = projectMapper.selectBatchIds(matchedProjectIds);
            if (projects != null) {
                for (MigProject p : projects) {
                    if (p != null && p.getId() != null) {
                        projectNames.put(p.getId(), p.getName());
                    }
                }
            }
        }

        for (MigMappingJob mj : matched) {
            DictJobReference ref = new DictJobReference();
            ref.setJobId(mj.getId());
            ref.setProjectId(mj.getProjectId());
            ref.setProjectName(mj.getProjectId() != null ? projectNames.get(mj.getProjectId()) : null);
            ref.setJobCode(mj.getJobCode());
            ref.setJobName(mj.getJobName());
            res.getJobs().add(ref);
        }
        res.setCount(res.getJobs().size());
        return res;
    }

    private static boolean dslReferencesDict(String dslJson, String dictCode, String dictName, ObjectMapper om) {
        try {
            MappingJobDsl dsl = om.readValue(dslJson, MappingJobDsl.class);
            if (dsl == null) return false;
            Set<String> refs = new HashSet<String>();
            if (dsl.getContextVars() != null) {
                for (MappingJobDsl.ContextVarSpec cv : dsl.getContextVars()) {
                    if (cv != null) collectDictExprRefs(cv.getExpr(), refs);
                }
            }
            if (dsl.getIdMappingOutput() != null && dsl.getIdMappingOutput().isEnabled()) {
                collectDictExprRefs(dsl.getIdMappingOutput().getOldKeyExpr(), refs);
                collectDictExprRefs(dsl.getIdMappingOutput().getNewKeyExpr(), refs);
            }
            if (dsl.getTargets() != null) {
                for (MappingJobDsl.TargetTableSpec t : dsl.getTargets()) {
                    if (t == null) continue;
                    collectDictExprRefs(t.getRouteCondition(), refs);
                    if (t.getFieldMappings() != null) {
                        for (MappingJobDsl.FieldMappingSpec fm : t.getFieldMappings()) {
                            if (fm == null) continue;
                            if (fm.getDictCode() != null && !fm.getDictCode().trim().isEmpty()) {
                                refs.add(fm.getDictCode().trim().toLowerCase());
                            }
                            collectDictExprRefs(fm.getExpr(), refs);
                        }
                    }
                }
            }
            if (refs.contains(dictCode.toLowerCase())) {
                return true;
            }
            return dictName != null && !dictName.isEmpty() && refs.contains(dictName.toLowerCase());
        } catch (Exception ignored) {
            return false;
        }
    }

    private static void collectDictExprRefs(String expr, Set<String> outLower) {
        if (expr == null || expr.trim().isEmpty()) return;
        Matcher m = DICT_EXPR_CALL_PATTERN.matcher(expr);
        while (m.find()) {
            String key = m.group(1);
            if (key != null && !key.trim().isEmpty()) {
                outLower.add(key.trim().toLowerCase());
            }
        }
    }

    /**
     * Exports dictionary groups (global + optional projectId) as a portable JSON bundle.
     */
    public Map<String, Object> exportDicts(Long projectId) {
        List<DictGroupVo> groups = listGroups(projectId);
        List<DictGroupVo> portable = new ArrayList<DictGroupVo>(groups.size());
        for (DictGroupVo g : groups) {
            DictGroupVo clean = new DictGroupVo();
            clean.setProjectId(g.getProjectId());
            clean.setDictCode(g.getDictCode());
            clean.setDictName(g.getDictName());
            clean.setRemark(g.getRemark());
            List<MigDictItem> items = new ArrayList<MigDictItem>();
            if (g.getItems() != null) {
                int order = 0;
                for (MigDictItem it : g.getItems()) {
                    if (it == null) continue;
                    MigDictItem ci = new MigDictItem();
                    ci.setSourceVal(it.getSourceVal());
                    ci.setTargetVal(it.getTargetVal());
                    ci.setSortOrder(order++);
                    ci.setRemark(it.getRemark());
                    items.add(ci);
                }
            }
            clean.setItems(items);
            portable.add(clean);
        }
        Map<String, Object> bundle = new LinkedHashMap<String, Object>();
        bundle.put("exportVersion", "1.0");
        bundle.put("exportedAt", LocalDateTime.now().toString());
        bundle.put("projectId", projectId);
        bundle.put("count", portable.size());
        bundle.put("dicts", portable);
        return bundle;
    }

    /**
     * Imports a list of dictionary groups with optional overwrite semantics, returning { imported, updated, skipped }.
     */
    @Transactional
    public DictImportResult importDicts(List<DictGroupVo> dicts, boolean overwrite, Long defaultProjectId) {
        DictImportResult res = new DictImportResult();
        if (dicts == null || dicts.isEmpty()) {
            return res;
        }
        List<MigDictGroup> allExisting = groupMapper.selectList(new LambdaQueryWrapper<MigDictGroup>());
        Map<String, MigDictGroup> existingByScopeAndCode = new HashMap<String, MigDictGroup>();
        Set<String> usedNamesLower = new HashSet<String>();
        for (MigDictGroup eg : allExisting) {
            if (eg == null) continue;
            if (eg.getDictName() != null) {
                usedNamesLower.add(eg.getDictName().trim().toLowerCase());
            }
            if (eg.getDictCode() != null) {
                String scopeKey = (eg.getProjectId() != null ? String.valueOf(eg.getProjectId()) : "GLOBAL")
                        + "|" + eg.getDictCode().trim().toUpperCase();
                existingByScopeAndCode.put(scopeKey, eg);
            }
        }

        for (DictGroupVo vo : dicts) {
            if (vo == null) {
                res.setSkipped(res.getSkipped() + 1);
                continue;
            }
            String code = vo.getDictCode() != null ? vo.getDictCode().trim() : "";
            String name = vo.getDictName() != null ? vo.getDictName().trim() : code;
            if (code.isEmpty() || name.isEmpty()) {
                res.setSkipped(res.getSkipped() + 1);
                continue;
            }
            Long targetProjectId = vo.getProjectId() != null ? vo.getProjectId() : defaultProjectId;
            String scopeKey = (targetProjectId != null ? String.valueOf(targetProjectId) : "GLOBAL")
                    + "|" + code.toUpperCase();
            MigDictGroup match = existingByScopeAndCode.get(scopeKey);
            if (match != null) {
                if (!overwrite) {
                    res.setSkipped(res.getSkipped() + 1);
                    continue;
                }
                String finalName = name;
                String oldNameLow = match.getDictName() != null ? match.getDictName().trim().toLowerCase() : "";
                if (!finalName.toLowerCase().equals(oldNameLow) && usedNamesLower.contains(finalName.toLowerCase())) {
                    finalName = match.getDictName();
                } else {
                    if (!oldNameLow.isEmpty()) usedNamesLower.remove(oldNameLow);
                    usedNamesLower.add(finalName.toLowerCase());
                }
                DictGroupVo upd = new DictGroupVo();
                upd.setId(match.getId());
                upd.setProjectId(match.getProjectId());
                upd.setDictCode(match.getDictCode());
                upd.setDictName(finalName);
                upd.setRemark(vo.getRemark() != null ? vo.getRemark() : match.getRemark());
                upd.setItems(vo.getItems() != null ? vo.getItems() : Collections.<MigDictItem>emptyList());
                saveGroupInternal(upd, true, match);
                res.setUpdated(res.getUpdated() + 1);
            } else {
                String finalName = name;
                int suf = 2;
                while (usedNamesLower.contains(finalName.toLowerCase())) {
                    finalName = name + " (" + (suf++) + ")";
                }
                usedNamesLower.add(finalName.toLowerCase());
                DictGroupVo create = new DictGroupVo();
                create.setId(null);
                create.setProjectId(targetProjectId);
                create.setDictCode(code);
                create.setDictName(finalName);
                create.setRemark(vo.getRemark());
                create.setItems(vo.getItems() != null ? vo.getItems() : Collections.<MigDictItem>emptyList());
                DictGroupVo saved = saveGroupInternal(create, true, null);
                MigDictGroup inserted = new MigDictGroup();
                inserted.setId(saved.getId());
                inserted.setProjectId(saved.getProjectId());
                inserted.setDictCode(saved.getDictCode());
                inserted.setDictName(saved.getDictName());
                existingByScopeAndCode.put(scopeKey, inserted);
                res.setImported(res.getImported() + 1);
            }
        }
        if (res.getImported() > 0 || res.getUpdated() > 0) {
            evictDictCache();
        }
        return res;
    }

    @Data
    public static class DictJobReference {
        private Long jobId;
        private Long projectId;
        private String projectName;
        private String jobCode;
        private String jobName;
    }

    @Data
    public static class DictReferenceResult {
        private String dictCode;
        private int count;
        private List<DictJobReference> jobs = new ArrayList<DictJobReference>();
    }

    @Data
    public static class DictImportResult {
        private int imported;
        private int updated;
        private int skipped;
    }
}
