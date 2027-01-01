package com.company.migrator.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.company.migrator.common.BizException;
import com.company.migrator.common.ErrorCode;
import com.company.migrator.config.HotSwappableControlDataSource;
import com.company.migrator.controller.OverviewController;
import com.company.migrator.controller.SystemController;
import com.company.migrator.entity.MigBusinessModule;
import com.company.migrator.entity.MigDatasource;
import com.company.migrator.entity.MigDictGroup;
import com.company.migrator.entity.MigDictItem;
import com.company.migrator.entity.MigMappingJob;
import com.company.migrator.entity.MigMappingSnapshot;
import com.company.migrator.entity.MigProject;
import com.company.migrator.mapper.MigBusinessModuleMapper;
import com.company.migrator.mapper.MigDatasourceMapper;
import com.company.migrator.mapper.MigDictGroupMapper;
import com.company.migrator.mapper.MigDictItemMapper;
import com.company.migrator.mapper.MigMappingJobMapper;
import com.company.migrator.mapper.MigMappingSnapshotMapper;
import com.company.migrator.mapper.MigProjectMapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.LocalDateTime;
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
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.apache.ibatis.session.ExecutorType;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Slf4j
@Service
public class ProjectService {
    private static final int IN_CLAUSE_CHUNK_SIZE = 500;
    private static final List<String> STATUS_GROUP_ACTIVE = Collections.unmodifiableList(
            Arrays.asList("RUNNING", "ACTIVE", "READY", "DRAFT"));
    private static final List<String> STATUS_GROUP_DONE = Collections.unmodifiableList(
            Arrays.asList("COMPLETED", "DONE", "SUCCESS"));
    private static final List<String> STATUS_GROUP_FAILED = Collections.unmodifiableList(
            Arrays.asList("FAILED", "ERROR", "PARTIAL_FAIL", "FUSED", "PAUSED"));
    private static final List<String> STATUS_GROUP_RUNNING = Collections.unmodifiableList(
            Arrays.asList("RUNNING", "PENDING", "ACTIVE"));
    private static final List<String> STATUS_GROUP_NOT_STARTED = Collections.unmodifiableList(
            Arrays.asList("READY", "DRAFT", "NOT_STARTED", "CANCELLED"));

    private final MigProjectMapper projectMapper;
    private final MigBusinessModuleMapper businessModuleMapper;
    private final MigMappingJobMapper jobMapper;
    private final MigDatasourceMapper datasourceMapper;
    private final DictService dictService;
    private final SqlSessionFactory sqlSessionFactory;
    private final HotSwappableControlDataSource controlDs;
    private final ObjectMapper objectMapper;
    private final ObjectProvider<SystemController> systemControllerProvider;
    private final ObjectProvider<OverviewController> overviewControllerProvider;
    private final ObjectProvider<BusinessModuleService> businessModuleServiceProvider;

    public ProjectService(MigProjectMapper projectMapper,
                          MigBusinessModuleMapper businessModuleMapper,
                          MigMappingJobMapper jobMapper,
                          MigDatasourceMapper datasourceMapper, DictService dictService,
                          SqlSessionFactory sqlSessionFactory, HotSwappableControlDataSource controlDs,
                          ObjectMapper objectMapper,
                          ObjectProvider<SystemController> systemControllerProvider,
                          ObjectProvider<OverviewController> overviewControllerProvider,
                          ObjectProvider<BusinessModuleService> businessModuleServiceProvider) {
        this.projectMapper = projectMapper;
        this.businessModuleMapper = businessModuleMapper;
        this.jobMapper = jobMapper;
        this.datasourceMapper = datasourceMapper;
        this.dictService = dictService;
        this.sqlSessionFactory = sqlSessionFactory;
        this.controlDs = controlDs;
        this.objectMapper = objectMapper;
        this.systemControllerProvider = systemControllerProvider;
        this.overviewControllerProvider = overviewControllerProvider;
        this.businessModuleServiceProvider = businessModuleServiceProvider;
    }

    public List<MigProject> listAll() {
        return projectMapper.selectList(
                new LambdaQueryWrapper<MigProject>()
                        .select(MigProject.class, info -> !"global_config_json".equalsIgnoreCase(info.getColumn()))
                        .orderByDesc(MigProject::getUpdatedAt, MigProject::getId));
    }

    public ProjectPageResult pageProjects(String keyword, int page, int pageSize) {
        return pageProjects(keyword, null, null, null, null, page, pageSize);
    }

    public ProjectPageResult pageProjects(String keyword, String status, int page, int pageSize) {
        return pageProjects(keyword, status, null, null, null, page, pageSize);
    }

    public ProjectPageResult pageProjects(String keyword, String status, String statusGroup, int page, int pageSize) {
        return pageProjects(keyword, status, statusGroup, null, null, page, pageSize);
    }

    public ProjectPageResult pageProjects(String keyword, String status, String statusGroup,
                                          Long moduleId, Boolean ungrouped, int page, int pageSize) {
        int safePage = Math.max(1, page);
        int safeSize = Math.min(100, Math.max(1, pageSize));
        LambdaQueryWrapper<MigProject> qw = new LambdaQueryWrapper<MigProject>()
                .select(MigProject.class, info -> !"global_config_json".equalsIgnoreCase(info.getColumn()));
        if (Boolean.TRUE.equals(ungrouped)) {
            qw.isNull(MigProject::getModuleId);
        } else if (moduleId != null) {
            qw.eq(MigProject::getModuleId, moduleId);
        }
        if (status != null && !status.trim().isEmpty()) {
            qw.eq(MigProject::getStatus, status.trim().toUpperCase());
        }
        applyStatusGroupFilter(qw, statusGroup);
        if (keyword != null && !keyword.trim().isEmpty()) {
            String kw = keyword.trim();
            qw.and(w -> w.like(MigProject::getName, kw)
                    .or().like(MigProject::getProjectCode, kw)
                    .or().like(MigProject::getSourceSchema, kw)
                    .or().like(MigProject::getTargetSchema, kw)
                    .or().like(MigProject::getRemark, kw));
        }
        if (!Boolean.TRUE.equals(ungrouped) && moduleId != null) {
            qw.orderByAsc(MigProject::getSortOrder, MigProject::getCreatedAt, MigProject::getId);
        } else {
            qw.orderByDesc(MigProject::getUpdatedAt, MigProject::getId);
        }

        Page<MigProject> p = projectMapper.selectPage(new Page<MigProject>(safePage, safeSize), qw);
        ProjectPageResult res = new ProjectPageResult();
        res.setRecords(p.getRecords());
        res.setTotal(p.getTotal());
        res.setPage(safePage);
        res.setPageSize(safeSize);
        return res;
    }

    private static void applyStatusGroupFilter(LambdaQueryWrapper<MigProject> qw, String statusGroup) {
        if (statusGroup == null || statusGroup.trim().isEmpty()) {
            return;
        }
        String group = statusGroup.trim().toUpperCase();
        if ("ALL".equals(group)) {
            return;
        }
        if ("ACTIVE".equals(group)) {
            qw.in(MigProject::getStatus, STATUS_GROUP_ACTIVE);
        } else if ("DONE".equals(group) || "COMPLETED".equals(group) || "SUCCESS".equals(group)) {
            qw.in(MigProject::getStatus, STATUS_GROUP_DONE);
        } else if ("FAILED".equals(group) || "WARNING".equals(group) || "ERROR".equals(group)) {
            qw.in(MigProject::getStatus, STATUS_GROUP_FAILED);
        } else if ("RUNNING".equals(group)) {
            qw.in(MigProject::getStatus, STATUS_GROUP_RUNNING);
        } else if ("NOT_STARTED".equals(group)) {
            qw.in(MigProject::getStatus, STATUS_GROUP_NOT_STARTED);
        } else {
            qw.eq(MigProject::getStatus, group);
        }
    }

    @Data
    public static class ProjectPageResult {
        private List<MigProject> records;
        private long total;
        private int page;
        private int pageSize;
    }

    public MigProject getById(Long id) {
        MigProject p = projectMapper.selectById(id);
        if (p == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "迁移项目不存在: " + id);
        }
        return p;
    }

    public MigProject create(MigProject req) {
        return create(req, true);
    }

    public MigProject create(MigProject req, boolean verifyDatasources) {
        if (req == null) {
            throw new BizException(ErrorCode.INVALID_PARAM, "迁移批次参数不能为空");
        }
        req.setId(null);
        String name = normalizeAndCheckName(req.getName(), null);
        req.setName(name);
        validateRequiredEndpointFields(
                req.getSourceDsId(), req.getTargetDsId(),
                null, null,
                req.getSourceSchema(), req.getTargetSchema(),
                verifyDatasources);
        if (req.getModuleId() != null) {
            ensureModuleExists(req.getModuleId());
            if (req.getSortOrder() == null || req.getSortOrder().intValue() <= 0) {
                req.setSortOrder(nextSortOrderInModule(req.getModuleId()));
            }
        } else if (req.getSortOrder() == null || req.getSortOrder().intValue() < 0) {
            req.setSortOrder(0);
        }
        if (req.getProjectCode() == null || req.getProjectCode().trim().isEmpty()) {
            req.setProjectCode("PRJ_" + System.currentTimeMillis() + "_"
                    + UUID.randomUUID().toString().substring(0, 4).toUpperCase());
        } else {
            req.setProjectCode(normalizeAndCheckCode(req.getProjectCode(), null));
        }
        if (req.getStatus() == null || req.getStatus().isEmpty()) {
            req.setStatus("READY");
        }
        req.setSourceSchema(trimToNull(req.getSourceSchema()));
        req.setTargetSchema(trimToNull(req.getTargetSchema()));
        req.setCreatedAt(LocalDateTime.now());
        req.setUpdatedAt(LocalDateTime.now());
        projectMapper.insert(req);
        invalidateSystemCountsCache();
        return req;
    }

    @Transactional
    public MigProject update(Long id, MigProject req) {
        return update(id, req, true);
    }

    @Transactional
    public MigProject update(Long id, MigProject req, boolean verifyDatasources) {
        if (req == null) {
            throw new BizException(ErrorCode.INVALID_PARAM, "迁移批次参数不能为空");
        }
        MigProject existing = getById(id);
        String oldSourceSchema = trimToNull(existing.getSourceSchema());
        String oldTargetSchema = trimToNull(existing.getTargetSchema());
        if (req.getSourceSchema() != null && trimToNull(req.getSourceSchema()) == null) {
            throw new BizException(ErrorCode.INVALID_PARAM, "源 Schema 不能为空");
        }
        if (req.getTargetSchema() != null && trimToNull(req.getTargetSchema()) == null) {
            throw new BizException(ErrorCode.INVALID_PARAM, "目标 Schema 不能为空");
        }
        Long effectiveSourceDsId = req.getSourceDsId() != null ? req.getSourceDsId() : existing.getSourceDsId();
        Long effectiveTargetDsId = req.getTargetDsId() != null ? req.getTargetDsId() : existing.getTargetDsId();
        String newSourceSchema = req.getSourceSchema() != null ? trimToNull(req.getSourceSchema()) : oldSourceSchema;
        String newTargetSchema = req.getTargetSchema() != null ? trimToNull(req.getTargetSchema()) : oldTargetSchema;

        String name = normalizeAndCheckName(req.getName(), id);
        validateRequiredEndpointFields(
                effectiveSourceDsId, effectiveTargetDsId,
                existing.getSourceDsId(), existing.getTargetDsId(),
                newSourceSchema, newTargetSchema,
                verifyDatasources);

        existing.setName(name);
        if (req.getProjectCode() != null && !req.getProjectCode().trim().isEmpty()) {
            existing.setProjectCode(normalizeAndCheckCode(req.getProjectCode(), id));
        }
        boolean clearModule = Boolean.TRUE.equals(req.getClearModule());
        if (clearModule) {
            existing.setModuleId(null);
            if (req.getSortOrder() != null && req.getSortOrder().intValue() > 0) {
                existing.setSortOrder(req.getSortOrder());
            }
        } else if (req.getModuleId() != null) {
            ensureModuleExists(req.getModuleId());
            boolean moduleChanged = !req.getModuleId().equals(existing.getModuleId());
            existing.setModuleId(req.getModuleId());
            if (req.getSortOrder() != null && req.getSortOrder().intValue() > 0) {
                existing.setSortOrder(req.getSortOrder());
            } else if (moduleChanged) {
                existing.setSortOrder(nextSortOrderInModule(req.getModuleId()));
            }
        } else if (req.getSortOrder() != null && req.getSortOrder().intValue() > 0) {
            existing.setSortOrder(req.getSortOrder());
        }
        existing.setSourceDsId(effectiveSourceDsId);
        existing.setSourceSchema(newSourceSchema);
        existing.setTargetDsId(effectiveTargetDsId);
        existing.setTargetSchema(newTargetSchema);
        if (req.getGlobalConfigJson() != null) {
            existing.setGlobalConfigJson(req.getGlobalConfigJson());
        }
        if (req.getRemark() != null) {
            existing.setRemark(req.getRemark());
        }
        existing.setUpdatedAt(LocalDateTime.now());
        projectMapper.updateById(existing);
        if (clearModule) {
            projectMapper.update(null, new LambdaUpdateWrapper<MigProject>()
                    .eq(MigProject::getId, id)
                    .set(MigProject::getModuleId, null));
        }

        boolean srcChanged = !safeEquals(oldSourceSchema, newSourceSchema) && newSourceSchema != null;
        boolean tgtChanged = !safeEquals(oldTargetSchema, newTargetSchema) && newTargetSchema != null;
        if (srcChanged || tgtChanged) {
            cascadeSyncJobSchemas(id,
                    srcChanged ? oldSourceSchema : null,
                    srcChanged ? newSourceSchema : null,
                    tgtChanged ? oldTargetSchema : null,
                    tgtChanged ? newTargetSchema : null);
        }
        invalidateSystemCountsCache();
        return existing;
    }

    private void validateRequiredEndpointFields(Long sourceDsId, Long targetDsId,
                                                Long previousSourceDsId, Long previousTargetDsId,
                                                String sourceSchema, String targetSchema,
                                                boolean verifyDatasources) {
        if (sourceDsId == null) {
            throw new BizException(ErrorCode.INVALID_PARAM, "源数据源不能为空");
        }
        if (targetDsId == null) {
            throw new BizException(ErrorCode.INVALID_PARAM, "目标数据源不能为空");
        }
        if (trimToNull(sourceSchema) == null) {
            throw new BizException(ErrorCode.INVALID_PARAM, "源 Schema 不能为空");
        }
        if (trimToNull(targetSchema) == null) {
            throw new BizException(ErrorCode.INVALID_PARAM, "目标 Schema 不能为空");
        }
        if (verifyDatasources) {
            MigDatasource sourceDs = datasourceMapper.selectById(sourceDsId);
            if (sourceDs == null) {
                throw new BizException(ErrorCode.INVALID_PARAM, "源数据源不存在或已删除: " + sourceDsId);
            }
            if (!sourceDsId.equals(previousSourceDsId)) {
                validateDatasourceRole(sourceDs, true);
            }
            MigDatasource targetDs = datasourceMapper.selectById(targetDsId);
            if (targetDs == null) {
                throw new BizException(ErrorCode.INVALID_PARAM, "目标数据源不存在或已删除: " + targetDsId);
            }
            if (!targetDsId.equals(previousTargetDsId)) {
                validateDatasourceRole(targetDs, false);
            }
        }
    }

    private static String normalizeDatasourceRole(String role) {
        if (role == null || role.trim().isEmpty()) {
            return "BOTH";
        }
        return role.trim().toUpperCase(Locale.ROOT);
    }

    private static void validateDatasourceRole(MigDatasource ds, boolean forSource) {
        String role = normalizeDatasourceRole(ds.getRole());
        if (forSource) {
            if ("SOURCE".equals(role) || "BOTH".equals(role)) {
                return;
            }
            if ("TARGET".equals(role)) {
                throw new BizException(ErrorCode.INVALID_PARAM,
                        String.format("数据源「%s」仅配置为「目标库」，不能作为来源库（仅允许选择来源库或通用库）", ds.getName()));
            }
            throw new BizException(ErrorCode.INVALID_PARAM,
                    String.format("数据源「%s」的数据源用途配置无效（%s），不能作为来源库（仅允许选择来源库或通用库）", ds.getName(), role));
        } else {
            if ("TARGET".equals(role) || "BOTH".equals(role)) {
                return;
            }
            if ("SOURCE".equals(role)) {
                throw new BizException(ErrorCode.INVALID_PARAM,
                        String.format("数据源「%s」仅配置为「来源库」，不能作为目标库（仅允许选择目标库或通用库）", ds.getName()));
            }
            throw new BizException(ErrorCode.INVALID_PARAM,
                    String.format("数据源「%s」的数据源用途配置无效（%s），不能作为目标库（仅允许选择目标库或通用库）", ds.getName(), role));
        }
    }

    private void validateRestoreDatasources(MigProject deleted) {
        Long sourceDsId = deleted.getSourceDsId();
        if (sourceDsId == null) {
            throw new BizException(ErrorCode.INVALID_PARAM, "无法恢复迁移批次：源数据源不能为空");
        }
        MigDatasource sourceDs = datasourceMapper.selectById(sourceDsId);
        if (sourceDs == null) {
            throw new BizException(ErrorCode.INVALID_PARAM, "无法恢复迁移批次：源数据源不存在或已被删除: " + sourceDsId);
        }
        try {
            validateDatasourceRole(sourceDs, true);
        } catch (BizException ex) {
            throw new BizException(ex.getCode(), "无法恢复迁移批次：" + ex.getMessage(), ex);
        }
        Long targetDsId = deleted.getTargetDsId();
        if (targetDsId == null) {
            throw new BizException(ErrorCode.INVALID_PARAM, "无法恢复迁移批次：目标数据源不能为空");
        }
        MigDatasource targetDs = datasourceMapper.selectById(targetDsId);
        if (targetDs == null) {
            throw new BizException(ErrorCode.INVALID_PARAM, "无法恢复迁移批次：目标数据源不存在或已被删除: " + targetDsId);
        }
        try {
            validateDatasourceRole(targetDs, false);
        } catch (BizException ex) {
            throw new BizException(ex.getCode(), "无法恢复迁移批次：" + ex.getMessage(), ex);
        }
    }

    private void invalidateSystemCountsCache() {
        final SystemController sc = systemControllerProvider != null ? systemControllerProvider.getIfAvailable() : null;
        final OverviewController oc = overviewControllerProvider != null ? overviewControllerProvider.getIfAvailable() : null;
        final BusinessModuleService bms = businessModuleServiceProvider != null ? businessModuleServiceProvider.getIfAvailable() : null;
        if (sc != null) {
            sc.invalidateCountsCache();
        }
        if (oc != null) {
            oc.invalidateCache();
        }
        if (bms != null) {
            bms.invalidateCache();
        }
        if ((sc != null || oc != null || bms != null) && TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    if (sc != null) {
                        sc.invalidateCountsCache();
                    }
                    if (oc != null) {
                        oc.invalidateCache();
                    }
                    if (bms != null) {
                        bms.invalidateCache();
                    }
                }
            });
        }
    }

    private MigBusinessModule ensureModuleExists(Long moduleId) {
        MigBusinessModule mod = businessModuleMapper.selectById(moduleId);
        if (mod == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "所属业务模块不存在或已删除: " + moduleId);
        }
        return mod;
    }

    private int nextSortOrderInModule(Long moduleId) {
        Integer max = moduleId != null
                ? projectMapper.selectMaxSortOrderByModule(moduleId)
                : projectMapper.selectMaxSortOrderUngrouped();
        return (max != null && max.intValue() > 0 ? max.intValue() : 0) + 1;
    }

    @Transactional
    public int batchMoveModule(List<Long> projectIds, Long targetModuleId) {
        if (projectIds == null || projectIds.isEmpty()) {
            throw new BizException(ErrorCode.INVALID_PARAM, "待调整的迁移批次 ID 列表不能为空");
        }
        Set<Long> orderedUniqueIds = new LinkedHashSet<Long>();
        for (Long pid : projectIds) {
            if (pid != null) {
                orderedUniqueIds.add(pid);
            }
        }
        if (orderedUniqueIds.isEmpty()) {
            throw new BizException(ErrorCode.INVALID_PARAM, "待调整的迁移批次 ID 列表不能为空");
        }
        if (targetModuleId != null) {
            ensureModuleExists(targetModuleId);
        }
        List<Long> idList = new ArrayList<Long>(orderedUniqueIds);
        Map<Long, MigProject> existingById = new HashMap<Long, MigProject>(idList.size() * 2);
        for (int i = 0; i < idList.size(); i += IN_CLAUSE_CHUNK_SIZE) {
            List<Long> chunk = idList.subList(i, Math.min(idList.size(), i + IN_CLAUSE_CHUNK_SIZE));
            List<MigProject> part = projectMapper.selectBatchIds(chunk);
            if (part != null) {
                for (MigProject p : part) {
                    if (p != null && p.getId() != null) {
                        existingById.put(p.getId(), p);
                    }
                }
            }
        }
        List<Long> idsToMove = new ArrayList<Long>();
        for (Long pid : orderedUniqueIds) {
            MigProject existing = existingById.get(pid);
            if (existing == null || Objects.equals(existing.getModuleId(), targetModuleId)) {
                continue;
            }
            idsToMove.add(pid);
        }
        if (idsToMove.isEmpty()) {
            return 0;
        }
        int nextOrder = nextSortOrderInModule(targetModuleId);
        LocalDateTime now = LocalDateTime.now();
        int moved = 0;
        for (Long pid : idsToMove) {
            projectMapper.update(null, new LambdaUpdateWrapper<MigProject>()
                    .eq(MigProject::getId, pid)
                    .set(MigProject::getModuleId, targetModuleId)
                    .set(MigProject::getSortOrder, nextOrder++)
                    .set(MigProject::getUpdatedAt, now));
            moved++;
        }
        if (moved > 0) {
            invalidateSystemCountsCache();
        }
        return moved;
    }

    @Transactional
    public void reorderProjects(Long moduleId, List<Long> orderedProjectIds) {
        if (orderedProjectIds == null || orderedProjectIds.isEmpty()) {
            throw new BizException(ErrorCode.INVALID_PARAM, "排序批次 ID 列表不能为空");
        }
        Set<Long> orderedUniqueIds = new LinkedHashSet<Long>();
        for (Long pid : orderedProjectIds) {
            if (pid != null) {
                orderedUniqueIds.add(pid);
            }
        }
        if (orderedUniqueIds.isEmpty()) {
            throw new BizException(ErrorCode.INVALID_PARAM, "排序批次 ID 列表不能为空");
        }
        LocalDateTime now = LocalDateTime.now();
        int order = 1;
        for (Long pid : orderedUniqueIds) {
            LambdaUpdateWrapper<MigProject> uw = new LambdaUpdateWrapper<MigProject>()
                    .eq(MigProject::getId, pid)
                    .set(MigProject::getSortOrder, order++)
                    .set(MigProject::getUpdatedAt, now);
            if (moduleId != null) {
                uw.eq(MigProject::getModuleId, moduleId);
            } else {
                uw.isNull(MigProject::getModuleId);
            }
            projectMapper.update(null, uw);
        }
        invalidateSystemCountsCache();
    }

    /**
     * When a project's default sourceSchema or targetSchema is updated, batch-sync matching schemas
     * inside all mapping jobs' dsl_json (preserving tables intentionally pointing to other cross-schemas).
     */
    private void cascadeSyncJobSchemas(Long projectId,
                                       String oldSrcSchema, String newSrcSchema,
                                       String oldTgtSchema, String newTgtSchema) {
        List<MigMappingJob> jobs = jobMapper.selectList(
                new LambdaQueryWrapper<MigMappingJob>().eq(MigMappingJob::getProjectId, projectId));
        if (jobs == null || jobs.isEmpty()) {
            return;
        }
        LocalDateTime now = LocalDateTime.now();
        List<MigMappingJob> changedJobs = new ArrayList<MigMappingJob>();
        for (MigMappingJob job : jobs) {
            if (job.getDslJson() == null || job.getDslJson().trim().isEmpty()) {
                continue;
            }
            String rewritten = rewriteDslSchemas(
                    job.getDslJson(),
                    oldSrcSchema, newSrcSchema,
                    oldTgtSchema, newTgtSchema,
                    false, objectMapper);
            if (rewritten != null) {
                MigMappingJob patch = new MigMappingJob();
                patch.setId(job.getId());
                patch.setDslJson(rewritten);
                patch.setUpdatedAt(now);
                changedJobs.add(patch);
            }
        }
        if (changedJobs.isEmpty()) {
            return;
        }
        try (SqlSession batchSession = sqlSessionFactory.openSession(ExecutorType.BATCH, false)) {
            try {
                MigMappingJobMapper batchJobMapper = batchSession.getMapper(MigMappingJobMapper.class);
                int ops = 0;
                for (MigMappingJob patch : changedJobs) {
                    batchJobMapper.updateById(patch);
                    if (++ops % 100 == 0) {
                        batchSession.flushStatements();
                    }
                }
                batchSession.flushStatements();
                batchSession.commit();
                log.info("项目 [{}] Schema 变更已自动级联同步 {} 个映射任务", projectId, changedJobs.size());
            } catch (Exception e) {
                batchSession.rollback();
                log.warn("项目 [{}] Schema 级联同步映射任务失败: {}", projectId, e.getMessage());
            }
        }
    }

    /**
     * Rewrites source/target schema references inside a mapping job's DSL JSON tree without
     * dropping any unknown or UI-auxiliary fields. Returns null if no schema node changed.
     */
    static String rewriteDslSchemas(String dslJson,
                                    String oldSrcSchema, String newSrcSchema,
                                    String oldTgtSchema, String newTgtSchema,
                                    boolean forceOverwriteAll,
                                    ObjectMapper om) {
        if (dslJson == null || dslJson.trim().isEmpty()) {
            return null;
        }
        try {
            JsonNode root = om.readTree(dslJson);
            if (!(root instanceof ObjectNode)) {
                return null;
            }
            boolean changed = false;
            if (newSrcSchema != null && !newSrcSchema.isEmpty()) {
                JsonNode sourceNode = root.get("source");
                if (sourceNode instanceof ObjectNode) {
                    changed |= maybeRewriteNodeSchema(sourceNode.get("baseTable"), oldSrcSchema, newSrcSchema, forceOverwriteAll);
                    JsonNode joins = sourceNode.get("joins");
                    if (joins instanceof ArrayNode) {
                        for (JsonNode joinNode : joins) {
                            changed |= maybeRewriteNodeSchema(joinNode, oldSrcSchema, newSrcSchema, forceOverwriteAll);
                        }
                    }
                    JsonNode unionSources = sourceNode.get("unionSources");
                    if (unionSources instanceof ArrayNode) {
                        for (JsonNode uNode : unionSources) {
                            changed |= maybeRewriteNodeSchema(uNode, oldSrcSchema, newSrcSchema, forceOverwriteAll);
                        }
                    }
                }
            }
            if (newTgtSchema != null && !newTgtSchema.isEmpty()) {
                JsonNode targets = root.get("targets");
                if (targets instanceof ArrayNode) {
                    for (JsonNode tNode : targets) {
                        changed |= maybeRewriteNodeSchema(tNode, oldTgtSchema, newTgtSchema, forceOverwriteAll);
                    }
                }
            }
            if (!changed) {
                return null;
            }
            return om.writerWithDefaultPrettyPrinter().writeValueAsString(root);
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean maybeRewriteNodeSchema(JsonNode node,
                                                  String oldSchema,
                                                  String newSchema,
                                                  boolean forceOverwriteAll) {
        if (!(node instanceof ObjectNode)) {
            return false;
        }
        ObjectNode obj = (ObjectNode) node;
        JsonNode schemaNode = obj.get("schema");
        String current = (schemaNode != null && !schemaNode.isNull()) ? schemaNode.asText("").trim() : "";
        if (current.equals(newSchema)) {
            return false;
        }
        boolean shouldUpdate = forceOverwriteAll
                || current.isEmpty()
                || (oldSchema != null && !oldSchema.isEmpty() && current.equalsIgnoreCase(oldSchema));
        if (!shouldUpdate) {
            return false;
        }
        obj.put("schema", newSchema);
        return true;
    }

    private static String trimToNull(String val) {
        if (val == null) {
            return null;
        }
        String t = val.trim();
        return t.isEmpty() ? null : t;
    }

    private static boolean safeEquals(String a, String b) {
        if (a == null) {
            return b == null;
        }
        return a.equals(b);
    }

    private String normalizeAndCheckCode(String rawCode, Long excludeId) {
        String code = rawCode != null ? rawCode.trim() : "";
        if (code.isEmpty()) {
            throw new BizException(ErrorCode.INVALID_PARAM, "项目编码不能为空");
        }
        LambdaQueryWrapper<MigProject> qw = new LambdaQueryWrapper<MigProject>()
                .apply("LOWER(project_code) = {0}", code.toLowerCase());
        if (excludeId != null) {
            qw.ne(MigProject::getId, excludeId);
        }
        Long dupCount = projectMapper.selectCount(qw);
        if (dupCount != null && dupCount > 0) {
            throw new BizException(ErrorCode.INVALID_PARAM, "项目编码「" + code + "」已存在，请更换其他编码");
        }
        return code;
    }

    private String normalizeAndCheckName(String rawName, Long excludeId) {
        String name = rawName != null ? rawName.trim() : "";
        if (name.isEmpty()) {
            throw new BizException(ErrorCode.INVALID_PARAM, "项目名称不能为空");
        }
        LambdaQueryWrapper<MigProject> qw = new LambdaQueryWrapper<MigProject>()
                .apply("LOWER(name) = {0}", name.toLowerCase());
        if (excludeId != null) {
            qw.ne(MigProject::getId, excludeId);
        }
        Long dupCount = projectMapper.selectCount(qw);
        if (dupCount != null && dupCount > 0) {
            throw new BizException(ErrorCode.INVALID_PARAM, "项目名称「" + name + "」已存在，请更换其他名称");
        }
        return name;
    }

    @Transactional
    public void delete(Long id) {
        MigProject existing = projectMapper.selectById(id);
        if (existing == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "迁移批次不存在: " + id);
        }
        // Suffix projectCode with #id before soft-deleting so uk_mig_project_code(project_code, deleted) never collides on repeated deletes
        String raw = existing.getProjectCode() != null ? existing.getProjectCode() : "PRJ";
        String suffix = "#" + id;
        int maxPrefix = Math.max(1, 64 - suffix.length());
        String archivedCode = (raw.length() > maxPrefix ? raw.substring(0, maxPrefix) : raw) + suffix;
        existing.setProjectCode(archivedCode);
        existing.setUpdatedAt(LocalDateTime.now());
        projectMapper.updateById(existing);
        projectMapper.deleteById(id);
        invalidateSystemCountsCache();
    }

    /**
     * Permanently purges a single soft-deleted project from the recycle bin along with all its child records
     * (preserving audit logs for compliance). Refuses to purge active (non-deleted) projects.
     */
    @Transactional
    public PurgeProjectResult purgeDeletedProject(Long id) {
        MigProject deleted = projectMapper.selectDeletedById(id);
        if (deleted == null) {
            if (projectMapper.selectById(id) != null) {
                throw new BizException(ErrorCode.INVALID_PARAM, "迁移批次尚未移入回收站，仅允许彻底删除回收站中的项目");
            }
            throw new BizException(ErrorCode.NOT_FOUND, "回收站中未找到该迁移批次: " + id);
        }
        Connection conn = DataSourceUtils.getConnection(controlDs);
        try {
            purgeProjectDataOnConnection(conn, id);
        } catch (SQLException ex) {
            throw new BizException(ErrorCode.ENGINE_ERR, "永久删除回收站项目失败: " + ex.getMessage(), ex);
        } finally {
            DataSourceUtils.releaseConnection(conn, controlDs);
        }
        dictService.evictDictCache();
        invalidateSystemCountsCache();
        PurgeProjectResult res = new PurgeProjectResult();
        res.setProjectId(id);
        res.setProjectCode(stripArchivedSuffix(deleted.getProjectCode(), id));
        res.setProjectName(deleted.getName());
        res.setPurgedCount(1);
        return res;
    }

    /**
     * Permanently purges all soft-deleted projects in the recycle bin along with all their child records.
     */
    @Transactional
    public ClearRecycleBinResult clearRecycleBin() {
        List<MigProject> deletedList = projectMapper.selectDeletedList();
        ClearRecycleBinResult res = new ClearRecycleBinResult();
        if (deletedList == null || deletedList.isEmpty()) {
            res.setPurgedCount(0);
            res.setPurgedIds(Collections.<Long>emptyList());
            return res;
        }
        List<Long> purgedIds = new ArrayList<Long>(deletedList.size());
        Connection conn = DataSourceUtils.getConnection(controlDs);
        try {
            for (MigProject p : deletedList) {
                if (p == null || p.getId() == null) {
                    continue;
                }
                purgeProjectDataOnConnection(conn, p.getId());
                purgedIds.add(p.getId());
            }
        } catch (SQLException ex) {
            throw new BizException(ErrorCode.ENGINE_ERR, "清空回收站失败: " + ex.getMessage(), ex);
        } finally {
            DataSourceUtils.releaseConnection(conn, controlDs);
        }
        dictService.evictDictCache();
        invalidateSystemCountsCache();
        res.setPurgedCount(purgedIds.size());
        res.setPurgedIds(purgedIds);
        return res;
    }

    private static void purgeProjectDataOnConnection(Connection conn, Long projectId) throws SQLException {
        String[] childDeleteSqls = new String[]{
                "DELETE FROM migzyz_dirty_record WHERE batch_id IN (SELECT id FROM migzyz_exec_batch WHERE project_id = ?)",
                "DELETE FROM migzyz_verify_report WHERE batch_id IN (SELECT id FROM migzyz_exec_batch WHERE project_id = ?)",
                "DELETE FROM migzyz_exec_shard WHERE batch_id IN (SELECT id FROM migzyz_exec_batch WHERE project_id = ?)",
                "DELETE FROM migzyz_exec_job_run WHERE batch_id IN (SELECT id FROM migzyz_exec_batch WHERE project_id = ?)",
                "DELETE FROM migzyz_exec_batch WHERE project_id = ?",
                "DELETE FROM migzyz_mapping_snapshot WHERE job_id IN (SELECT id FROM migzyz_mapping_job WHERE project_id = ?)",
                "DELETE FROM migzyz_mapping_job WHERE project_id = ?",
                "DELETE FROM migzyz_dict_item WHERE group_id IN (SELECT id FROM migzyz_dict_group WHERE project_id = ?)",
                "DELETE FROM migzyz_dict_group WHERE project_id = ?",
                "DELETE FROM migzyz_preimport_job WHERE project_id = ?",
                "DELETE FROM migzyz_job_watermark WHERE project_id = ?",
                "DELETE FROM migzyz_ddl_history WHERE project_id = ?",
                "DELETE FROM migzyz_project WHERE id = ? AND deleted <> 0"
        };
        for (String sql : childDeleteSqls) {
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setLong(1, projectId.longValue());
                ps.executeUpdate();
            }
        }
    }

    @Data
    public static class PurgeProjectResult {
        private Long projectId;
        private String projectCode;
        private String projectName;
        private int purgedCount;
    }

    @Data
    public static class ClearRecycleBinResult {
        private int purgedCount;
        private List<Long> purgedIds;
    }

    /** Lists soft-deleted migration batches in the recycle bin, enriched with active child job counts. */
    public List<DeletedProjectVo> listDeletedProjects() {
        List<MigProject> deleted = projectMapper.selectDeletedList();
        if (deleted == null || deleted.isEmpty()) {
            return new ArrayList<DeletedProjectVo>();
        }
        List<Long> ids = new ArrayList<Long>(deleted.size());
        for (MigProject p : deleted) {
            ids.add(p.getId());
        }
        Map<Long, Integer> jobCountMap = new HashMap<Long, Integer>();
        List<Map<String, Object>> stats = jobMapper.selectMaps(
                new QueryWrapper<MigMappingJob>()
                        .select("project_id, COUNT(*) AS cnt")
                        .in("project_id", ids)
                        .groupBy("project_id"));
        if (stats != null) {
            for (Map<String, Object> row : stats) {
                Object pidObj = getMapValIgnoreCase(row, "project_id");
                Object cntObj = getMapValIgnoreCase(row, "cnt");
                if (pidObj != null) {
                    Long pid = pidObj instanceof Number
                            ? ((Number) pidObj).longValue() : Long.parseLong(String.valueOf(pidObj));
                    int cnt = cntObj instanceof Number
                            ? ((Number) cntObj).intValue() : Integer.parseInt(String.valueOf(cntObj));
                    jobCountMap.put(pid, cnt);
                }
            }
        }
        List<DeletedProjectVo> out = new ArrayList<DeletedProjectVo>(deleted.size());
        for (MigProject p : deleted) {
            DeletedProjectVo vo = new DeletedProjectVo();
            vo.setId(p.getId());
            vo.setProjectCode(stripArchivedSuffix(p.getProjectCode(), p.getId()));
            vo.setName(p.getName());
            vo.setSourceDsId(p.getSourceDsId());
            vo.setSourceSchema(p.getSourceSchema());
            vo.setTargetDsId(p.getTargetDsId());
            vo.setTargetSchema(p.getTargetSchema());
            vo.setStatus(p.getStatus());
            vo.setRemark(p.getRemark());
            vo.setDeletedAt(p.getUpdatedAt());
            vo.setJobCount(jobCountMap.containsKey(p.getId()) ? jobCountMap.get(p.getId()) : 0);
            out.add(vo);
        }
        return out;
    }

    /** Restores a soft-deleted migration batch from the recycle bin (auto-disambiguating code/name on conflict). */
    @Transactional
    public MigProject restore(Long id) {
        MigProject deleted = projectMapper.selectDeletedById(id);
        if (deleted == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "回收站中未找到该迁移批次: " + id);
        }
        validateRestoreDatasources(deleted);
        String baseCode = stripArchivedSuffix(deleted.getProjectCode(), id);
        if (baseCode.isEmpty()) {
            baseCode = "PRJ_" + id;
        }
        String finalCode = resolveAvailableProjectCode(baseCode, id);
        String baseName = deleted.getName() != null && !deleted.getName().trim().isEmpty()
                ? deleted.getName().trim() : ("迁移批次_" + id);
        String finalName = resolveAvailableProjectName(baseName, id);
        LocalDateTime now = LocalDateTime.now();

        int updated = projectMapper.restoreById(id, finalCode, finalName, now);
        if (updated <= 0) {
            throw new BizException(ErrorCode.NOT_FOUND, "迁移批次恢复失败，可能已被恢复或不存在");
        }
        if (deleted.getModuleId() != null && businessModuleMapper.selectById(deleted.getModuleId()) == null) {
            projectMapper.update(null, new LambdaUpdateWrapper<MigProject>()
                    .eq(MigProject::getId, id)
                    .set(MigProject::getModuleId, null));
        }
        invalidateSystemCountsCache();
        return getById(id);
    }

    private String resolveAvailableProjectCode(String baseCode, Long selfId) {
        String candidate = baseCode.length() > 64 ? baseCode.substring(0, 64) : baseCode;
        for (int i = 0; i < 50; i++) {
            Long cnt = projectMapper.selectCount(
                    new LambdaQueryWrapper<MigProject>()
                            .apply("LOWER(project_code) = {0}", candidate.toLowerCase())
                            .ne(MigProject::getId, selfId));
            if (cnt == null || cnt == 0L) {
                return candidate;
            }
            String suf = "_R" + (i + 1);
            int maxLen = Math.max(1, 64 - suf.length());
            candidate = (baseCode.length() > maxLen ? baseCode.substring(0, maxLen) : baseCode) + suf;
        }
        return "PRJ_" + selfId;
    }

    private String resolveAvailableProjectName(String baseName, Long selfId) {
        String candidate = baseName;
        for (int i = 0; i < 50; i++) {
            Long cnt = projectMapper.selectCount(
                    new LambdaQueryWrapper<MigProject>()
                            .apply("LOWER(name) = {0}", candidate.toLowerCase())
                            .ne(MigProject::getId, selfId));
            if (cnt == null || cnt == 0L) {
                return candidate;
            }
            String suf = i == 0 ? " (已恢复)" : (" (已恢复" + (i + 1) + ")");
            int maxLen = Math.max(1, 128 - suf.length());
            candidate = (baseName.length() > maxLen ? baseName.substring(0, maxLen) : baseName) + suf;
        }
        return baseName + "_" + selfId;
    }

    private static String stripArchivedSuffix(String raw, Long id) {
        if (raw == null) return "";
        String suffix = "#" + id;
        if (raw.endsWith(suffix)) {
            return raw.substring(0, raw.length() - suffix.length());
        }
        return raw;
    }

    private static Object getMapValIgnoreCase(Map<String, Object> row, String key) {
        if (row == null) return null;
        if (row.containsKey(key)) return row.get(key);
        for (Map.Entry<String, Object> e : row.entrySet()) {
            if (e.getKey() != null && e.getKey().equalsIgnoreCase(key)) {
                return e.getValue();
            }
        }
        return null;
    }

    @Data
    public static class DeletedProjectVo {
        private Long id;
        private String projectCode;
        private String name;
        private Long sourceDsId;
        private String sourceSchema;
        private Long targetDsId;
        private String targetSchema;
        private String status;
        private String remark;
        private LocalDateTime deletedAt;
        private int jobCount;
    }

    /** Exports reusable project template (jobs + dicts) for other clients upgrading from the same legacy schema. */
    public Map<String, Object> exportTemplate(Long projectId) {
        MigProject project = getById(projectId);
        List<MigMappingJob> jobs = jobMapper.selectList(
                new LambdaQueryWrapper<MigMappingJob>().eq(MigMappingJob::getProjectId, projectId));
        List<DictService.DictGroupVo> dicts = dictService.listGroups(projectId);
        Map<String, Object> tpl = new LinkedHashMap<String, Object>();
        tpl.put("templateVersion", "1.0");
        tpl.put("projectName", project.getName());
        tpl.put("jobs", jobs);
        tpl.put("dicts", dicts);
        return tpl;
    }

    @SuppressWarnings("unchecked")
    public int importTemplate(Long projectId, Map<String, Object> template, com.fasterxml.jackson.databind.ObjectMapper om) {
        MigProject targetProject = getById(projectId);
        String targetSrcSchema = trimToNull(targetProject.getSourceSchema());
        String targetTgtSchema = trimToNull(targetProject.getTargetSchema());
        LocalDateTime now = LocalDateTime.now();

        // 1. Prepare missing dicts bundled in template (lightweight SELECT dict_code / dict_name without loading items)
        List<MigDictGroup> dictGroupsToInsert = new ArrayList<MigDictGroup>();
        List<MigDictItem> dictItemsToInsert = new ArrayList<MigDictItem>();
        List<?> rawDicts = (List<?>) template.get("dicts");
        if (rawDicts != null && !rawDicts.isEmpty()) {
            Set<String> existingCodes = dictService.listDictCodesUpper(projectId);
            Set<String> existingNames = dictService.listAllDictNamesLower();
            for (Object dObj : rawDicts) {
                try {
                    DictService.DictGroupVo vo = om.convertValue(dObj, DictService.DictGroupVo.class);
                    if (vo == null || vo.getDictCode() == null) {
                        continue;
                    }
                    String code = vo.getDictCode().trim();
                    String name = vo.getDictName() != null ? vo.getDictName().trim() : "";
                    if (code.isEmpty() || name.isEmpty()) {
                        continue;
                    }
                    if (existingCodes.contains(code.toUpperCase()) || existingNames.contains(name.toLowerCase())) {
                        continue;
                    }
                    long groupId = IdWorker.getId();
                    MigDictGroup g = new MigDictGroup();
                    g.setId(groupId);
                    g.setProjectId(projectId);
                    g.setDictCode(code);
                    g.setDictName(name);
                    g.setRemark(vo.getRemark());
                    g.setCreatedAt(now);
                    g.setUpdatedAt(now);
                    g.setDeleted(0);
                    dictGroupsToInsert.add(g);
                    existingCodes.add(code.toUpperCase());
                    existingNames.add(name.toLowerCase());

                    if (vo.getItems() != null && !vo.getItems().isEmpty()) {
                        int order = 0;
                        for (MigDictItem it : vo.getItems()) {
                            it.setId(IdWorker.getId());
                            it.setGroupId(groupId);
                            it.setSortOrder(order++);
                            dictItemsToInsert.add(it);
                        }
                    }
                } catch (Exception ignored) {
                }
            }
        }

        // 2. Two-pass job preparation: Pass 1 allocates unique jobCode/jobName & builds codeRemap for dependsOn
        List<MigMappingJob> existingJobs = jobMapper.selectList(
                new LambdaQueryWrapper<MigMappingJob>()
                        .select(MigMappingJob::getJobCode, MigMappingJob::getJobName)
                        .eq(MigMappingJob::getProjectId, projectId));
        Set<String> usedCodes = new HashSet<String>();
        Set<String> usedNames = new HashSet<String>();
        for (MigMappingJob ej : existingJobs) {
            if (ej.getJobCode() != null) usedCodes.add(ej.getJobCode().trim().toUpperCase());
            if (ej.getJobName() != null) usedNames.add(ej.getJobName().trim().toLowerCase());
        }

        List<MigMappingJob> jobsToInsert = new ArrayList<MigMappingJob>();
        List<MigMappingSnapshot> snapsToInsert = new ArrayList<MigMappingSnapshot>();
        Map<String, String> codeRemap = new LinkedHashMap<String, String>();
        List<?> rawJobs = (List<?>) template.get("jobs");
        if (rawJobs != null) {
            for (Object o : rawJobs) {
                MigMappingJob j = om.convertValue(o, MigMappingJob.class);
                String origCode = j.getJobCode() != null ? j.getJobCode().trim() : "";
                j.setId(IdWorker.getId());
                j.setProjectId(projectId);
                String baseCode = !origCode.isEmpty()
                        ? origCode : ("JOB_IMP_" + System.currentTimeMillis());
                String finalCode = baseCode;
                int cIdx = 2;
                while (usedCodes.contains(finalCode.toUpperCase())) {
                    finalCode = baseCode + "_" + (cIdx++);
                }
                usedCodes.add(finalCode.toUpperCase());
                j.setJobCode(finalCode);
                if (!origCode.isEmpty() && !origCode.equals(finalCode)) {
                    codeRemap.put(origCode, finalCode);
                }

                String baseName = (j.getJobName() != null && !j.getJobName().trim().isEmpty())
                        ? j.getJobName().trim() : finalCode;
                String finalName = baseName;
                int nIdx = 2;
                while (usedNames.contains(finalName.toLowerCase())) {
                    finalName = baseName + " (" + (nIdx++) + ")";
                }
                usedNames.add(finalName.toLowerCase());
                j.setJobName(finalName);

                if (j.getEnabled() == null) {
                    j.setEnabled(1);
                }
                j.setVersion(1);
                j.setCreatedAt(now);
                j.setUpdatedAt(now);
                j.setDeleted(0);
                jobsToInsert.add(j);
            }

            // Pass 2: Remap dependsOn codes, rewrite schemas, sync jobCode/jobName/dependsOn inside DSL, and create initial snapshots
            for (MigMappingJob j : jobsToInsert) {
                List<String> remappedDeps = remapDependsOnList(parseDependsOnList(j.getDependsOnJson(), om), codeRemap, j.getJobCode(), null);
                try {
                    j.setDependsOnJson(om.writeValueAsString(remappedDeps));
                } catch (Exception ignored) {
                }
                if (j.getDslJson() != null && !j.getDslJson().trim().isEmpty()) {
                    String workingDsl = j.getDslJson();
                    String rewritten = rewriteDslSchemas(
                            workingDsl,
                            null, targetSrcSchema,
                            null, targetTgtSchema,
                            true, om);
                    if (rewritten != null) {
                        workingDsl = rewritten;
                    }
                    j.setDslJson(syncDslMetadata(workingDsl, j.getJobCode(), j.getJobName(), remappedDeps, om));
                }
                MigMappingSnapshot snap = new MigMappingSnapshot();
                snap.setId(IdWorker.getId());
                snap.setJobId(j.getId());
                snap.setVersion(1);
                snap.setDslJson(j.getDslJson());
                snap.setChangeNote("导入项目模板");
                snap.setCreatedBy("admin");
                snap.setCreatedAt(now);
                snapsToInsert.add(snap);
            }
        }

        // 3. Batch-insert all dict groups, dict items, mapping jobs, and initial snapshots in a single JDBC batch transaction
        if (!dictGroupsToInsert.isEmpty() || !jobsToInsert.isEmpty()) {
            try (SqlSession batchSession = sqlSessionFactory.openSession(ExecutorType.BATCH, false)) {
                try {
                    if (!dictGroupsToInsert.isEmpty()) {
                        MigDictGroupMapper batchGroupMapper = batchSession.getMapper(MigDictGroupMapper.class);
                        int ops = 0;
                        for (MigDictGroup g : dictGroupsToInsert) {
                            batchGroupMapper.insert(g);
                            if (++ops % 100 == 0) {
                                batchSession.flushStatements();
                            }
                        }
                        batchSession.flushStatements();
                    }
                    if (!dictItemsToInsert.isEmpty()) {
                        MigDictItemMapper batchItemMapper = batchSession.getMapper(MigDictItemMapper.class);
                        int ops = 0;
                        for (MigDictItem it : dictItemsToInsert) {
                            batchItemMapper.insert(it);
                            if (++ops % 100 == 0) {
                                batchSession.flushStatements();
                            }
                        }
                        batchSession.flushStatements();
                    }
                    if (!jobsToInsert.isEmpty()) {
                        MigMappingJobMapper batchJobMapper = batchSession.getMapper(MigMappingJobMapper.class);
                        int ops = 0;
                        for (MigMappingJob j : jobsToInsert) {
                            batchJobMapper.insert(j);
                            if (++ops % 100 == 0) {
                                batchSession.flushStatements();
                            }
                        }
                        batchSession.flushStatements();
                    }
                    if (!snapsToInsert.isEmpty()) {
                        MigMappingSnapshotMapper batchSnapMapper = batchSession.getMapper(MigMappingSnapshotMapper.class);
                        int ops = 0;
                        for (MigMappingSnapshot s : snapsToInsert) {
                            batchSnapMapper.insert(s);
                            if (++ops % 100 == 0) {
                                batchSession.flushStatements();
                            }
                        }
                        batchSession.flushStatements();
                    }
                    batchSession.commit();
                } catch (Exception e) {
                    batchSession.rollback();
                    throw new BizException(ErrorCode.ENGINE_ERR, "导入项目模板失败: " + e.getMessage(), e);
                }
            }
            if (!dictGroupsToInsert.isEmpty()) {
                dictService.evictDictCache();
            }
            if (!jobsToInsert.isEmpty()) {
                invalidateSystemCountsCache();
            }
        }
        return jobsToInsert.size();
    }

    /**
     * Clones a migration project along with its mapping jobs (rewriting schemas & remapping dependsOn),
     * initial snapshots, and project-scoped code dictionaries.
     */
    @Transactional
    public MigProject cloneProject(Long sourceProjectId, CloneProjectReq req) {
        if (req == null) {
            throw new BizException(ErrorCode.INVALID_PARAM, "克隆参数不能为空");
        }
        MigProject srcProject = getById(sourceProjectId);
        String newCode = normalizeAndCheckCode(req.getProjectCode(), null);
        String newName = normalizeAndCheckName(req.getProjectName(), null);
        boolean includeDisabled = req.getIncludeDisabled() == null || req.getIncludeDisabled().booleanValue();

        String oldSrcSchema = trimToNull(srcProject.getSourceSchema());
        String oldTgtSchema = trimToNull(srcProject.getTargetSchema());
        String newSrcSchema = req.getSourceSchema() != null ? trimToNull(req.getSourceSchema()) : oldSrcSchema;
        String newTgtSchema = req.getTargetSchema() != null ? trimToNull(req.getTargetSchema()) : oldTgtSchema;
        Long effectiveSourceDsId = req.getSourceDsId() != null ? req.getSourceDsId() : srcProject.getSourceDsId();
        Long effectiveTargetDsId = req.getTargetDsId() != null ? req.getTargetDsId() : srcProject.getTargetDsId();
        validateRequiredEndpointFields(
                effectiveSourceDsId, effectiveTargetDsId,
                null, null,
                newSrcSchema, newTgtSchema,
                true);

        Long targetModuleId = null;
        if (Boolean.TRUE.equals(req.getClearModule())) {
            targetModuleId = null;
        } else if (req.getModuleId() != null) {
            ensureModuleExists(req.getModuleId());
            targetModuleId = req.getModuleId();
        } else if (srcProject.getModuleId() != null
                && businessModuleMapper.selectById(srcProject.getModuleId()) != null) {
            targetModuleId = srcProject.getModuleId();
        }
        int targetSortOrder = targetModuleId != null ? nextSortOrderInModule(targetModuleId) : 0;

        LocalDateTime now = LocalDateTime.now();
        MigProject cloned = new MigProject();
        cloned.setId(IdWorker.getId());
        cloned.setProjectCode(newCode);
        cloned.setName(newName);
        cloned.setModuleId(targetModuleId);
        cloned.setSortOrder(targetSortOrder);
        cloned.setSourceDsId(effectiveSourceDsId);
        cloned.setTargetDsId(effectiveTargetDsId);
        cloned.setSourceSchema(newSrcSchema);
        cloned.setTargetSchema(newTgtSchema);
        cloned.setStatus("READY");
        cloned.setGlobalConfigJson(srcProject.getGlobalConfigJson());
        cloned.setRemark(srcProject.getRemark());
        cloned.setCreatedAt(now);
        cloned.setUpdatedAt(now);
        cloned.setDeleted(0);
        projectMapper.insert(cloned);

        // 1. Clone mapping jobs (filtering disabled if requested, rewriting schemas, keeping valid dependsOn)
        List<MigMappingJob> srcJobs = jobMapper.selectList(
                new LambdaQueryWrapper<MigMappingJob>()
                        .eq(MigMappingJob::getProjectId, sourceProjectId)
                        .orderByAsc(MigMappingJob::getId));
        List<MigMappingJob> selectedJobs = new ArrayList<MigMappingJob>();
        Set<String> keptJobCodes = new HashSet<String>();
        for (MigMappingJob sj : srcJobs) {
            if (!includeDisabled && (sj.getEnabled() == null || sj.getEnabled() == 0)) {
                continue;
            }
            selectedJobs.add(sj);
            if (sj.getJobCode() != null && !sj.getJobCode().trim().isEmpty()) {
                keptJobCodes.add(sj.getJobCode().trim());
            }
        }

        boolean srcSchemaChanged = !safeEquals(oldSrcSchema, newSrcSchema) && newSrcSchema != null;
        boolean tgtSchemaChanged = !safeEquals(oldTgtSchema, newTgtSchema) && newTgtSchema != null;

        List<MigMappingJob> jobsToInsert = new ArrayList<MigMappingJob>(selectedJobs.size());
        List<MigMappingSnapshot> snapsToInsert = new ArrayList<MigMappingSnapshot>(selectedJobs.size());
        for (MigMappingJob sj : selectedJobs) {
            List<String> origDeps = parseDependsOnList(sj.getDependsOnJson(), objectMapper);
            List<String> filteredDeps = remapDependsOnList(origDeps, Collections.<String, String>emptyMap(), sj.getJobCode(), keptJobCodes);
            String depsJson = "[]";
            try {
                depsJson = objectMapper.writeValueAsString(filteredDeps);
            } catch (Exception ignored) {
            }
            String dslJson = sj.getDslJson();
            if (dslJson != null && !dslJson.trim().isEmpty()) {
                if (srcSchemaChanged || tgtSchemaChanged) {
                    String rewritten = rewriteDslSchemas(
                            dslJson,
                            srcSchemaChanged ? oldSrcSchema : null,
                            srcSchemaChanged ? newSrcSchema : null,
                            tgtSchemaChanged ? oldTgtSchema : null,
                            tgtSchemaChanged ? newTgtSchema : null,
                            false, objectMapper);
                    if (rewritten != null) {
                        dslJson = rewritten;
                    }
                }
                dslJson = syncDslMetadata(dslJson, sj.getJobCode(), sj.getJobName(), filteredDeps, objectMapper);
            }

            MigMappingJob nj = new MigMappingJob();
            nj.setId(IdWorker.getId());
            nj.setProjectId(cloned.getId());
            nj.setJobCode(sj.getJobCode());
            nj.setJobName(sj.getJobName());
            nj.setMappingType(sj.getMappingType());
            nj.setEnabled(sj.getEnabled() != null ? sj.getEnabled() : 1);
            nj.setDslJson(dslJson);
            nj.setDependsOnJson(depsJson);
            nj.setUiLayoutJson(sj.getUiLayoutJson());
            nj.setVersion(1);
            nj.setCreatedAt(now);
            nj.setUpdatedAt(now);
            nj.setDeleted(0);
            jobsToInsert.add(nj);

            MigMappingSnapshot snap = new MigMappingSnapshot();
            snap.setId(IdWorker.getId());
            snap.setJobId(nj.getId());
            snap.setVersion(1);
            snap.setDslJson(dslJson);
            snap.setChangeNote("克隆自项目「" + srcProject.getName() + "」");
            snap.setCreatedBy("admin");
            snap.setCreatedAt(now);
            snapsToInsert.add(snap);
        }

        // 2. Clone project-scoped dictionaries (preserve dictCode so all job mappings resolve cleanly)
        List<MigDictGroup> dictGroupsToInsert = new ArrayList<MigDictGroup>();
        List<MigDictItem> dictItemsToInsert = new ArrayList<MigDictItem>();
        List<DictService.DictGroupVo> projectDicts = dictService.listGroups(sourceProjectId);
        Set<String> existingDictNamesLower = dictService.listAllDictNamesLower();
        for (DictService.DictGroupVo dg : projectDicts) {
            if (dg == null || dg.getProjectId() == null || !sourceProjectId.equals(dg.getProjectId())) {
                continue;
            }
            String baseDictName = dg.getDictName() != null ? dg.getDictName().trim() : dg.getDictCode();
            String finalDictName = baseDictName;
            if (existingDictNamesLower.contains(finalDictName.toLowerCase())) {
                finalDictName = baseDictName + " (" + newCode + ")";
                int suf = 2;
                while (existingDictNamesLower.contains(finalDictName.toLowerCase())) {
                    finalDictName = baseDictName + " (" + newCode + "_" + (suf++) + ")";
                }
            }
            existingDictNamesLower.add(finalDictName.toLowerCase());

            long newGroupId = IdWorker.getId();
            MigDictGroup ng = new MigDictGroup();
            ng.setId(newGroupId);
            ng.setProjectId(cloned.getId());
            ng.setDictCode(dg.getDictCode());
            ng.setDictName(finalDictName);
            ng.setRemark(dg.getRemark());
            ng.setCreatedAt(now);
            ng.setUpdatedAt(now);
            ng.setDeleted(0);
            dictGroupsToInsert.add(ng);

            if (dg.getItems() != null) {
                int order = 0;
                for (MigDictItem it : dg.getItems()) {
                    if (it == null) continue;
                    MigDictItem nit = new MigDictItem();
                    nit.setId(IdWorker.getId());
                    nit.setGroupId(newGroupId);
                    nit.setSourceVal(it.getSourceVal());
                    nit.setTargetVal(it.getTargetVal());
                    nit.setSortOrder(order++);
                    nit.setRemark(it.getRemark());
                    dictItemsToInsert.add(nit);
                }
            }
        }

        // 3. Batch-persist cloned jobs, snapshots, and project dicts
        if (!jobsToInsert.isEmpty() || !dictGroupsToInsert.isEmpty()) {
            try (SqlSession batchSession = sqlSessionFactory.openSession(ExecutorType.BATCH, false)) {
                try {
                    if (!jobsToInsert.isEmpty()) {
                        MigMappingJobMapper batchJobMapper = batchSession.getMapper(MigMappingJobMapper.class);
                        int ops = 0;
                        for (MigMappingJob j : jobsToInsert) {
                            batchJobMapper.insert(j);
                            if (++ops % 100 == 0) batchSession.flushStatements();
                        }
                        batchSession.flushStatements();
                    }
                    if (!snapsToInsert.isEmpty()) {
                        MigMappingSnapshotMapper batchSnapMapper = batchSession.getMapper(MigMappingSnapshotMapper.class);
                        int ops = 0;
                        for (MigMappingSnapshot s : snapsToInsert) {
                            batchSnapMapper.insert(s);
                            if (++ops % 100 == 0) batchSession.flushStatements();
                        }
                        batchSession.flushStatements();
                    }
                    if (!dictGroupsToInsert.isEmpty()) {
                        MigDictGroupMapper batchGroupMapper = batchSession.getMapper(MigDictGroupMapper.class);
                        int ops = 0;
                        for (MigDictGroup g : dictGroupsToInsert) {
                            batchGroupMapper.insert(g);
                            if (++ops % 100 == 0) batchSession.flushStatements();
                        }
                        batchSession.flushStatements();
                    }
                    if (!dictItemsToInsert.isEmpty()) {
                        MigDictItemMapper batchItemMapper = batchSession.getMapper(MigDictItemMapper.class);
                        int ops = 0;
                        for (MigDictItem it : dictItemsToInsert) {
                            batchItemMapper.insert(it);
                            if (++ops % 100 == 0) batchSession.flushStatements();
                        }
                        batchSession.flushStatements();
                    }
                    batchSession.commit();
                } catch (Exception e) {
                    batchSession.rollback();
                    throw new BizException(ErrorCode.ENGINE_ERR, "克隆项目任务与字典失败: " + e.getMessage(), e);
                }
            }
            if (!dictGroupsToInsert.isEmpty()) {
                dictService.evictDictCache();
            }
        }
        invalidateSystemCountsCache();
        return cloned;
    }

    private static List<String> parseDependsOnList(String json, ObjectMapper om) {
        if (json == null || json.trim().isEmpty()) {
            return new ArrayList<String>();
        }
        try {
            List<String> list = om.readValue(json, new TypeReference<List<String>>() {});
            return list != null ? list : new ArrayList<String>();
        } catch (Exception ignored) {
            return new ArrayList<String>();
        }
    }

    private static List<String> remapDependsOnList(List<String> rawDeps,
                                                   Map<String, String> codeRemap,
                                                   String selfCode,
                                                   Set<String> allowedCodes) {
        List<String> out = new ArrayList<String>();
        Set<String> seen = new LinkedHashSet<String>();
        if (rawDeps != null) {
            for (String dep : rawDeps) {
                if (dep == null || dep.trim().isEmpty()) continue;
                String trimmed = dep.trim();
                String mapped = (codeRemap != null && codeRemap.containsKey(trimmed)) ? codeRemap.get(trimmed) : trimmed;
                if (allowedCodes != null && !allowedCodes.contains(mapped)) {
                    continue;
                }
                if (!mapped.equals(selfCode) && seen.add(mapped)) {
                    out.add(mapped);
                }
            }
        }
        return out;
    }

    private static String syncDslMetadata(String dslJson, String jobCode, String jobName,
                                          List<String> dependsOn, ObjectMapper om) {
        if (dslJson == null || dslJson.trim().isEmpty()) return dslJson;
        try {
            JsonNode root = om.readTree(dslJson);
            if (!(root instanceof ObjectNode)) return dslJson;
            ObjectNode obj = (ObjectNode) root;
            if (jobCode != null) obj.put("jobCode", jobCode);
            if (jobName != null) obj.put("jobName", jobName);
            if (dependsOn != null) {
                ArrayNode arr = om.createArrayNode();
                for (String d : dependsOn) {
                    arr.add(d);
                }
                obj.set("dependsOn", arr);
            }
            return om.writeValueAsString(obj);
        } catch (Exception ignored) {
            return dslJson;
        }
    }

    @Data
    public static class CloneProjectReq {
        private String projectCode;
        private String projectName;
        private Long moduleId;
        private Boolean clearModule;
        private Long sourceDsId;
        private Long targetDsId;
        private String sourceSchema;
        private String targetSchema;
        private Boolean includeDisabled = Boolean.TRUE;
    }

    @Data
    public static class BatchMoveModuleReq {
        private List<Long> projectIds;
        private Long targetModuleId;
    }

    @Data
    public static class ReorderProjectsReq {
        private Long moduleId;
        private List<Long> orderedProjectIds;
    }
}
