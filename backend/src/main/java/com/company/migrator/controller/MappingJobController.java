package com.company.migrator.controller;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.company.migrator.common.BizException;
import com.company.migrator.common.ClientIpUtil;
import com.company.migrator.common.ErrorCode;
import com.company.migrator.common.Result;
import com.company.migrator.common.SnowflakeIdGenerator;
import com.company.migrator.datasource.DynamicDataSourceManager;
import com.company.migrator.dto.TableSequenceConfig;
import com.company.migrator.dto.dsl.MappingJobDsl;
import com.company.migrator.engine.DryRunExecutor;
import com.company.migrator.engine.PostSqlExecutor;
import com.company.migrator.engine.SourceDataProfiler;
import com.company.migrator.engine.SourceSqlBuilder;
import com.company.migrator.engine.TransformEngine;
import com.company.migrator.engine.UnionColumnAligner;
import com.company.migrator.entity.MigDatasource;
import com.company.migrator.entity.MigJobWatermark;
import com.company.migrator.entity.MigMappingJob;
import com.company.migrator.entity.MigMappingSnapshot;
import com.company.migrator.entity.MigProject;
import com.company.migrator.mapper.MigJobWatermarkMapper;
import com.company.migrator.mcp.McpSemanticAnalyzer;
import com.company.migrator.service.AuditLogService;
import com.company.migrator.service.CollabPresenceService;
import com.company.migrator.service.DatasourceService;
import com.company.migrator.service.DictService;
import com.company.migrator.service.MappingJobService;
import com.company.migrator.service.MetadataService;
import com.company.migrator.service.ProjectService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.company.migrator.spi.DbDialect;
import com.company.migrator.spi.DialectRegistry;
import com.company.migrator.spi.SqlQuoter;
import com.company.migrator.spi.model.ColumnMeta;
import com.company.migrator.spi.model.TableMeta;
import java.io.UnsupportedEncodingException;
import java.net.URLEncoder;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import lombok.Data;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class MappingJobController {
    private final MappingJobService mappingJobService;
    private final ProjectService projectService;
    private final DatasourceService datasourceService;
    private final DynamicDataSourceManager dsManager;
    private final DialectRegistry dialectRegistry;
    private final AuditLogService auditLogService;
    private final MigJobWatermarkMapper watermarkMapper;
    private final McpSemanticAnalyzer semanticAnalyzer;
    private final MetadataService metadataService;
    private final PostSqlExecutor postSqlExecutor;
    @Autowired(required = false)
    private CollabPresenceService collabPresenceService;
    @Autowired(required = false)
    private DictService dictService;
    @Autowired(required = false)
    private ObjectMapper objectMapper;
    @Autowired(required = false)
    @Qualifier("controlPlaneIoExecutor")
    private ExecutorService sharedIoExecutor;
    private final TransformEngine exprValidator = new TransformEngine(new SnowflakeIdGenerator(1L));
    private static final MediaType XLSX_MEDIA_TYPE = MediaType.parseMediaType(
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");

    public MappingJobController(MappingJobService mappingJobService,
                                ProjectService projectService,
                                DatasourceService datasourceService,
                                DynamicDataSourceManager dsManager,
                                DialectRegistry dialectRegistry,
                                AuditLogService auditLogService,
                                MigJobWatermarkMapper watermarkMapper,
                                McpSemanticAnalyzer semanticAnalyzer,
                                MetadataService metadataService,
                                PostSqlExecutor postSqlExecutor) {
        this.mappingJobService = mappingJobService;
        this.projectService = projectService;
        this.datasourceService = datasourceService;
        this.dsManager = dsManager;
        this.dialectRegistry = dialectRegistry;
        this.auditLogService = auditLogService;
        this.watermarkMapper = watermarkMapper;
        this.semanticAnalyzer = semanticAnalyzer;
        this.metadataService = metadataService;
        this.postSqlExecutor = postSqlExecutor;
    }

    @GetMapping("/api/projects/{projectId}/jobs")
    public Result<List<MigMappingJob>> listByProject(
            @PathVariable Long projectId,
            @RequestParam(defaultValue = "false") boolean includeDsl) {
        return Result.ok(includeDsl
                ? mappingJobService.listFullEnrichedByProject(projectId)
                : mappingJobService.listSummaryByProject(projectId));
    }

    @GetMapping("/api/projects/{projectId}/jobs/page")
    public Result<MappingJobService.JobPageResult> pageByProject(
            @PathVariable Long projectId,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String mappingType,
            @RequestParam(required = false) Integer enabled,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "10") int pageSize) {
        return Result.ok(mappingJobService.pageByProject(projectId, keyword, mappingType, enabled, page, pageSize));
    }

    @GetMapping("/api/projects/{projectId}/jobs/id-domains")
    public Result<List<String>> listIdMappingDomains(@PathVariable Long projectId) {
        return Result.ok(mappingJobService.listIdMappingDomains(projectId));
    }

    @GetMapping("/api/projects/{projectId}/jobs/id-map-providers")
    public Result<List<MappingJobService.IdMapProviderDto>> listIdMapProviders(@PathVariable Long projectId) {
        return Result.ok(mappingJobService.listIdMapProviders(projectId));
    }

    @PostMapping("/api/jobs/{jobId}/enable-id-mapping")
    public Result<MappingJobService.IdMapProviderDto> enableJobIdMapping(
            @PathVariable Long jobId,
            @RequestBody(required = false) MappingJobService.EnableIdMappingReq req) {
        MappingJobService.IdMapProviderDto res = mappingJobService.enableJobIdMapping(jobId, req);
        if (res != null && res.isModified()) {
            try {
                MigMappingJob summary = mappingJobService.getSummaryById(jobId);
                auditLogService.recordSuccess("JOB", "ENABLE_ID_MAPPING", summary.getJobCode(), summary.getProjectId(),
                        "一键开启跨任务主键对照（分组 " + res.getDomain() + "：" + res.getOldKeyExpr() + " → " + res.getNewKeyExpr() + "）");
                broadcastJobUpdatedQuietly(summary, "一键开启跨任务主键对照");
            } catch (Exception ignored) {
            }
        }
        return Result.ok(res);
    }

    @GetMapping("/api/projects/{projectId}/field-reviews")
    public Result<MappingJobService.ProjectFieldReviewResponse> listProjectFieldReviews(
            @PathVariable Long projectId,
            @RequestParam(defaultValue = "all") String scope,
            @RequestParam(required = false) Long jobId,
            @RequestParam(required = false) String keyword) {
        return Result.ok(mappingJobService.listProjectFieldReviews(projectId, scope, jobId, keyword));
    }

    @PutMapping("/api/jobs/{jobId}/field-reviews/resolve")
    public Result<MappingJobService.FieldReviewResolveResult> resolveJobFieldReviews(
            @PathVariable Long jobId,
            @RequestBody(required = false) FieldReviewResolveReq req) {
        if (req == null || req.getItems() == null || req.getItems().isEmpty()) {
            throw new BizException(ErrorCode.INVALID_PARAM, "待更新字段审阅项不能为空");
        }
        MappingJobService.FieldReviewResolveResult res = mappingJobService.resolveJobFieldReviews(
                jobId, req.getItems(), req.getProjectId(), req.getExpectedVersion());
        if (res.getUpdatedCount() > 0) {
            try {
                MigMappingJob summary = mappingJobService.getSummaryById(jobId);
                auditLogService.recordSuccess("JOB", "FIELD_REVIEW", summary.getJobCode(), summary.getProjectId(),
                        "字段审阅更新 " + res.getUpdatedCount() + " 列（剩余待确认 " + res.getPendingReviewFieldCount() + " 列）");
                broadcastJobUpdatedQuietly(summary, "字段审阅更新 " + res.getUpdatedCount() + " 列");
            } catch (Exception ignored) {
            }
        }
        return Result.ok(res);
    }

    @GetMapping("/api/projects/{projectId}/field-reviews/export")
    public ResponseEntity<byte[]> exportProjectFieldReviews(
            @PathVariable Long projectId,
            @RequestParam(defaultValue = "all") String scope,
            @RequestParam(required = false) Long jobId,
            @RequestParam(required = false) String keyword) {
        MappingJobService.FieldReviewExportBinary bin = mappingJobService.exportProjectFieldReviewsExcel(
                projectId, scope, jobId, keyword);
        String filterDetail = "scope=" + scope
                + (jobId != null ? (", jobId=" + jobId) : "")
                + (keyword != null && !keyword.trim().isEmpty() ? (", keyword=" + keyword.trim()) : "");
        auditLogService.recordSuccess("JOB", "EXPORT_FIELD_REVIEWS", "project#" + projectId, projectId,
                "导出字段审阅评审清单 " + bin.getItemCount() + " 条 (" + filterDetail + ")");
        String rawName = bin.getFileName() != null && !bin.getFileName().trim().isEmpty()
                ? bin.getFileName().trim() : "field_review_checklist.xlsx";
        String asciiFallback = rawName.replaceAll("[^A-Za-z0-9._\\-]", "_");
        if (!asciiFallback.toLowerCase(Locale.ROOT).endsWith(".xlsx")) {
            asciiFallback = asciiFallback + ".xlsx";
        }
        String encodedUtf8;
        try {
            encodedUtf8 = URLEncoder.encode(rawName, "UTF-8").replace("+", "%20");
        } catch (UnsupportedEncodingException e) {
            encodedUtf8 = asciiFallback;
        }
        return ResponseEntity.ok()
                .contentType(XLSX_MEDIA_TYPE)
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename=\"" + asciiFallback + "\"; filename*=UTF-8''" + encodedUtf8)
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .body(bin.getBytes());
    }

    @PostMapping("/api/projects/{projectId}/jobs/truncate-check")
    public Result<List<MappingJobService.TruncateTargetHit>> checkTruncateTargets(
            @PathVariable Long projectId,
            @RequestBody(required = false) TruncateCheckReq req) {
        List<Long> jobIds = req != null ? req.getJobIds() : null;
        return Result.ok(mappingJobService.checkTruncateTargets(projectId, jobIds));
    }

    @GetMapping("/api/jobs/{id}")
    public Result<MigMappingJob> getById(@PathVariable Long id) {
        return Result.ok(mappingJobService.getById(id));
    }

    @GetMapping("/api/jobs/{id}/export")
    public Result<Map<String, Object>> exportSingleJob(@PathVariable Long id) {
        MigMappingJob summary = mappingJobService.getSummaryById(id);
        Map<String, Object> bundle = mappingJobService.exportJob(id);
        auditLogService.recordSuccess("JOB", "EXPORT", summary.getJobCode(), summary.getProjectId(),
                "导出单个映射任务配置 " + summary.getJobName());
        return Result.ok(bundle);
    }

    @PostMapping("/api/projects/{projectId}/jobs/export")
    public Result<Map<String, Object>> exportSelectedJobs(
            @PathVariable Long projectId,
            @RequestBody ExportJobsReq req) {
        List<Long> ids = req != null ? req.getJobIds() : null;
        boolean includeDicts = req == null || req.getIncludeDicts() == null || req.getIncludeDicts().booleanValue();
        Map<String, Object> bundle = mappingJobService.exportJobs(projectId, ids, includeDicts);
        int count = bundle.get("jobs") instanceof List ? ((List<?>) bundle.get("jobs")).size() : 0;
        auditLogService.recordSuccess("JOB", "EXPORT", "project#" + projectId, projectId,
                "导出映射任务配置 " + count + " 个");
        return Result.ok(bundle);
    }

    @PostMapping("/api/projects/{projectId}/jobs/import")
    public Result<MappingJobService.ImportJobsResult> importJobs(
            @PathVariable Long projectId,
            @RequestBody MappingJobService.ImportJobsReq req) {
        MappingJobService.ImportJobsResult res = mappingJobService.importJobs(projectId, req);
        auditLogService.recordSuccess("JOB", "IMPORT", "project#" + projectId, projectId,
                String.format("导入映射任务: 新建=%d, 覆盖=%d, 跳过=%d, 补齐字典=%d",
                        res.getCreatedCount(), res.getOverwrittenCount(),
                        res.getSkippedCount(), res.getImportedDictsCount()));
        return Result.ok(res);
    }

    @PostMapping("/api/jobs")
    public Result<MigMappingJob> create(@RequestBody MigMappingJob req,
                                        @RequestParam(required = false) String changeNote) {
        req.setId(null);
        MigMappingJob saved = mappingJobService.save(req, changeNote);
        auditLogService.recordSuccess("JOB", "CREATE", saved.getJobCode(), saved.getProjectId(),
                String.format("创建映射任务 %s (%s)", saved.getJobName(), saved.getMappingType()));
        return Result.ok(saved);
    }

    @PutMapping("/api/jobs/{id}")
    public Result<MigMappingJob> update(@PathVariable Long id,
                                        @RequestBody MigMappingJob req,
                                        @RequestParam(required = false) String changeNote,
                                        @RequestParam(required = false, defaultValue = "false") boolean autoSave,
                                        @RequestParam(required = false, defaultValue = "false") boolean forceSave,
                                        @RequestParam(required = false) Integer expectedVersion) {
        req.setId(id);
        MigMappingJob saved = mappingJobService.save(req, changeNote, autoSave, forceSave, expectedVersion);
        if (!autoSave) {
            String prefix = forceSave ? "强制保存映射任务 v" : "保存映射任务 v";
            auditLogService.recordSuccess("JOB", "UPDATE", saved.getJobCode(), saved.getProjectId(),
                    prefix + saved.getVersion() + (changeNote != null ? (" - " + changeNote) : ""));
        }
        broadcastJobUpdatedQuietly(saved, changeNote);
        return Result.ok(saved);
    }

    private void broadcastJobUpdatedQuietly(MigMappingJob job, String changeNote) {
        if (collabPresenceService == null || job == null) {
            return;
        }
        try {
            collabPresenceService.broadcastJobUpdated(
                    job.getId(),
                    job.getProjectId(),
                    job.getJobCode(),
                    job.getVersion(),
                    ClientIpUtil.getCurrentClientIp(),
                    changeNote);
        } catch (Exception ignored) {
        }
    }

    @GetMapping("/api/projects/{projectId}/jobs/recycle-bin")
    public Result<List<MigMappingJob>> listDeletedJobs(@PathVariable Long projectId) {
        return Result.ok(mappingJobService.listDeletedByProject(projectId));
    }

    @PostMapping("/api/jobs/{id}/restore")
    public Result<MigMappingJob> restore(@PathVariable Long id) {
        MigMappingJob restored = mappingJobService.restore(id);
        auditLogService.recordSuccess("JOB", "RESTORE", restored.getJobCode(), restored.getProjectId(),
                "从回收站一键恢复映射任务 " + restored.getJobName());
        return Result.ok(restored);
    }

    @PostMapping("/api/projects/{projectId}/jobs/batch-restore")
    public Result<Map<String, Object>> batchRestore(
            @PathVariable Long projectId,
            @RequestBody BatchIdsReq req) {
        List<Long> ids = req != null ? req.getJobIds() : null;
        int restoredCount = mappingJobService.batchRestore(projectId, ids);
        auditLogService.recordSuccess("JOB", "BATCH_RESTORE", "project#" + projectId, projectId,
                "从回收站批量恢复映射任务 " + restoredCount + " 个");
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("restoredCount", restoredCount);
        return Result.ok(out);
    }

    @DeleteMapping("/api/jobs/{id}")
    public Result<Void> delete(@PathVariable Long id) {
        MigMappingJob existing = mappingJobService.getSummaryById(id);
        mappingJobService.delete(id);
        auditLogService.recordSuccess("JOB", "DELETE", existing.getJobCode(), existing.getProjectId(),
                "移入回收站：映射任务 " + existing.getJobName());
        return Result.ok();
    }

    @PostMapping("/api/projects/{projectId}/jobs/batch-delete")
    public Result<Map<String, Object>> batchDelete(
            @PathVariable Long projectId,
            @RequestBody BatchIdsReq req) {
        List<Long> ids = req != null ? req.getJobIds() : null;
        int deletedCount = mappingJobService.batchDelete(projectId, ids);
        auditLogService.recordSuccess("JOB", "BATCH_DELETE", "project#" + projectId, projectId,
                "批量移入回收站：映射任务 " + deletedCount + " 个");
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("deletedCount", deletedCount);
        return Result.ok(out);
    }

    @PostMapping("/api/projects/{projectId}/jobs/batch-enabled")
    public Result<Map<String, Object>> batchSetEnabled(
            @PathVariable Long projectId,
            @RequestBody BatchEnabledReq req) {
        List<Long> ids = req != null ? req.getJobIds() : null;
        int enabled = (req != null && req.getEnabled() != null && req.getEnabled() == 1) ? 1 : 0;
        int updatedCount = mappingJobService.batchSetEnabled(projectId, ids, enabled);
        auditLogService.recordSuccess("JOB", enabled == 1 ? "BATCH_ENABLE" : "BATCH_DISABLE",
                "project#" + projectId, projectId,
                (enabled == 1 ? "批量启用映射任务 " : "批量停用映射任务 ") + updatedCount + " 个");
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("updatedCount", updatedCount);
        return Result.ok(out);
    }

    @PostMapping("/api/projects/{projectId}/jobs/batch-layout")
    public Result<Map<String, Object>> batchUpdateLayout(
            @PathVariable Long projectId,
            @RequestBody BatchLayoutReq req) {
        List<MappingJobService.BatchLayoutItem> items = req != null ? req.getItems() : null;
        int updatedCount = mappingJobService.batchUpdateLayout(projectId, items);
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("updatedCount", updatedCount);
        return Result.ok(out);
    }

    @PostMapping("/api/projects/{projectId}/jobs/batch-update-config")
    public Result<MappingJobService.BatchUpdateConfigResult> batchUpdateConfig(
            @PathVariable Long projectId,
            @RequestBody MappingJobService.BatchUpdateConfigReq req) {
        MappingJobService.BatchUpdateConfigResult res = mappingJobService.batchUpdateConfig(projectId, req);
        auditLogService.recordSuccess("JOB", "BATCH_UPDATE_CONFIG", "project#" + projectId, projectId,
                String.format("批量修改映射任务配置: 成功=%d, 跳过=%d", res.getUpdatedCount(), res.getSkippedCount()));
        return Result.ok(res);
    }

    private static final class BatchLintJobInput {
        final MigMappingJob job;
        final MappingJobDsl dsl;
        final Exception parseError;

        BatchLintJobInput(MigMappingJob job, MappingJobDsl dsl, Exception parseError) {
            this.job = job;
            this.dsl = dsl;
            this.parseError = parseError;
        }
    }

    private static final class BatchLintJobOutcome {
        final Map<String, Object> jobRes;
        final boolean passed;
        final int errCount;

        BatchLintJobOutcome(Map<String, Object> jobRes, boolean passed, int errCount) {
            this.jobRes = jobRes;
            this.passed = passed;
            this.errCount = errCount;
        }
    }

    @PostMapping("/api/projects/{projectId}/jobs/batch-lint")
    public Result<Map<String, Object>> batchLintJobs(
            @PathVariable Long projectId,
            @RequestBody(required = false) BatchIdsReq req) {
        final MigProject project = projectService.getById(projectId);
        List<MigMappingJob> allJobs = mappingJobService.listByProject(projectId);
        Set<Long> filterIds = (req != null && req.getJobIds() != null && !req.getJobIds().isEmpty())
                ? new LinkedHashSet<Long>(req.getJobIds()) : null;

        // 1. Single pass over all project jobs: parse DSL once, build idDomainProducerCode + availableIdDomainsUpper,
        //    collect target jobs to lint and aggregate all source/target tables grouped by schema for batch metadata prewarm.
        final Map<String, String> idDomainProducerCode = new HashMap<String, String>();
        Set<String> availableIdDomainsUpper = new HashSet<String>();
        List<BatchLintJobInput> lintInputs = new ArrayList<BatchLintJobInput>();
        Map<String, Set<String>> srcTablesBySchema = new LinkedHashMap<String, Set<String>>();
        Map<String, Set<String>> tgtTablesBySchema = new LinkedHashMap<String, Set<String>>();
        String defaultSrcSchema = project.getSourceSchema() != null ? project.getSourceSchema().trim() : "";
        String defaultTgtSchema = project.getTargetSchema() != null ? project.getTargetSchema().trim() : "";

        if (allJobs != null) {
            for (MigMappingJob job : allJobs) {
                if (job == null) continue;
                boolean selected = (filterIds == null || filterIds.contains(job.getId()));
                MappingJobDsl parsedDsl = null;
                Exception parseErr = null;
                try {
                    parsedDsl = mappingJobService.parseDsl(job.getDslJson());
                } catch (Exception ex) {
                    parseErr = ex;
                }
                if (parsedDsl != null && parsedDsl.getIdMappingOutput() != null
                        && parsedDsl.getIdMappingOutput().isEnabled()
                        && parsedDsl.getIdMappingOutput().getDomain() != null
                        && !parsedDsl.getIdMappingOutput().getDomain().trim().isEmpty()) {
                    String dom = parsedDsl.getIdMappingOutput().getDomain().trim();
                    availableIdDomainsUpper.add(dom.toUpperCase(Locale.ROOT));
                    if (job.getJobCode() != null) {
                        idDomainProducerCode.put(dom.toLowerCase(Locale.ROOT), job.getJobCode().trim());
                    }
                }
                if (!selected) {
                    continue;
                }
                lintInputs.add(new BatchLintJobInput(job, parsedDsl, parseErr));
                if (parsedDsl != null) {
                    collectTablesForMetadataPrewarm(
                            parsedDsl, defaultSrcSchema, defaultTgtSchema, srcTablesBySchema, tgtTablesBySchema);
                }
            }
        }

        if (lintInputs.isEmpty()) {
            Map<String, Object> emptyOut = new LinkedHashMap<String, Object>();
            emptyOut.put("totalJobs", Integer.valueOf(0));
            emptyOut.put("passedJobs", Integer.valueOf(0));
            emptyOut.put("errorJobs", Integer.valueOf(0));
            emptyOut.put("warningJobs", Integer.valueOf(0));
            emptyOut.put("results", Collections.<Map<String, Object>>emptyList());
            return Result.ok(emptyOut);
        }

        // 2. Preload project-level dicts, ID domains, and TableSequenceConfig ONCE
        Set<String> availableDictCodesUpper = null;
        if (dictService != null) {
            try {
                availableDictCodesUpper = dictService.listDictCodesUpper(projectId);
            } catch (Exception ignored) {
                availableDictCodesUpper = Collections.<String>emptySet();
            }
        }
        TableSequenceConfig tableSeqCfg = TableSequenceConfig.fromGlobalConfigJson(
                project.getGlobalConfigJson(), objectMapper != null ? objectMapper : new ObjectMapper());
        final McpSemanticAnalyzer.PreloadedLintContext preloaded =
                new McpSemanticAnalyzer.PreloadedLintContext(availableDictCodesUpper, availableIdDomainsUpper, tableSeqCfg);

        // 3. Batch prewarm all involved source and target table metadata caches in parallel (skipPerTableFallback=true)
        boolean canParallel = sharedIoExecutor != null && !Thread.currentThread().getName().startsWith("cp-io-");
        List<Runnable> prewarmTasks = new ArrayList<Runnable>();
        if (project.getSourceDsId() != null) {
            final Long srcDsId = project.getSourceDsId();
            for (final Map.Entry<String, Set<String>> e : srcTablesBySchema.entrySet()) {
                if (e.getValue() == null || e.getValue().isEmpty()) continue;
                final String sc = e.getKey().isEmpty() ? null : e.getKey();
                final List<String> tables = new ArrayList<String>(e.getValue());
                prewarmTasks.add(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            metadataService.inspectTablesBatch(srcDsId, sc, tables, false, true);
                        } catch (Exception ignored) {
                        }
                    }
                });
            }
        }
        if (project.getTargetDsId() != null) {
            final Long tgtDsId = project.getTargetDsId();
            for (final Map.Entry<String, Set<String>> e : tgtTablesBySchema.entrySet()) {
                if (e.getValue() == null || e.getValue().isEmpty()) continue;
                final String sc = e.getKey().isEmpty() ? null : e.getKey();
                final List<String> tables = new ArrayList<String>(e.getValue());
                prewarmTasks.add(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            metadataService.inspectTablesBatch(tgtDsId, sc, tables, false, true);
                        } catch (Exception ignored) {
                        }
                    }
                });
            }
        }
        if (canParallel && prewarmTasks.size() > 1) {
            List<CompletableFuture<Void>> prewarmFutures = new ArrayList<CompletableFuture<Void>>(prewarmTasks.size());
            for (Runnable task : prewarmTasks) {
                prewarmFutures.add(CompletableFuture.runAsync(task, sharedIoExecutor));
            }
            for (CompletableFuture<Void> f : prewarmFutures) {
                try {
                    f.get();
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                } catch (Exception ignored) {
                }
            }
        } else {
            for (Runnable task : prewarmTasks) {
                task.run();
            }
        }

        // 4. Execute lintDsl across all selected jobs in parallel (when sharedIoExecutor is available), preserving order
        List<BatchLintJobOutcome> outcomes = new ArrayList<BatchLintJobOutcome>(lintInputs.size());
        if (canParallel && lintInputs.size() > 1) {
            List<CompletableFuture<BatchLintJobOutcome>> futures =
                    new ArrayList<CompletableFuture<BatchLintJobOutcome>>(lintInputs.size());
            for (final BatchLintJobInput input : lintInputs) {
                futures.add(CompletableFuture.supplyAsync(
                        () -> executeSingleBatchLint(project, input, preloaded, idDomainProducerCode),
                        sharedIoExecutor));
            }
            for (int i = 0; i < futures.size(); i++) {
                try {
                    outcomes.add(futures.get(i).get());
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    outcomes.add(buildUnexpectedLintErrorOutcome(lintInputs.get(i).job, ie));
                } catch (Exception ex) {
                    Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
                    outcomes.add(buildUnexpectedLintErrorOutcome(lintInputs.get(i).job, cause));
                }
            }
        } else {
            for (BatchLintJobInput input : lintInputs) {
                outcomes.add(executeSingleBatchLint(project, input, preloaded, idDomainProducerCode));
            }
        }

        List<Map<String, Object>> results = new ArrayList<Map<String, Object>>(outcomes.size());
        int totalJobs = outcomes.size();
        int passedJobs = 0;
        int errorJobs = 0;
        int warningJobs = 0;
        for (BatchLintJobOutcome outcome : outcomes) {
            if (outcome.passed) {
                passedJobs++;
            } else if (outcome.errCount > 0) {
                errorJobs++;
            } else {
                warningJobs++;
            }
            results.add(outcome.jobRes);
        }

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("totalJobs", Integer.valueOf(totalJobs));
        out.put("passedJobs", Integer.valueOf(passedJobs));
        out.put("errorJobs", Integer.valueOf(errorJobs));
        out.put("warningJobs", Integer.valueOf(warningJobs));
        out.put("results", results);
        return Result.ok(out);
    }

    private static void collectTablesForMetadataPrewarm(
            MappingJobDsl dsl,
            String defaultSrcSchema,
            String defaultTgtSchema,
            Map<String, Set<String>> srcTablesBySchema,
            Map<String, Set<String>> tgtTablesBySchema) {
        if (dsl.getSource() != null) {
            String srcMode = (dsl.getSource().getMode() != null && !dsl.getSource().getMode().trim().isEmpty())
                    ? dsl.getSource().getMode().trim().toUpperCase(Locale.ROOT) : "SINGLE";
            if ("SINGLE".equals(srcMode) || "JOIN".equals(srcMode)) {
                MappingJobDsl.TableRef base = dsl.getSource().getBaseTable();
                if (base != null && base.getTable() != null && !base.getTable().trim().isEmpty()) {
                    String sc = (base.getSchema() != null && !base.getSchema().trim().isEmpty())
                            ? base.getSchema().trim() : defaultSrcSchema;
                    srcTablesBySchema.computeIfAbsent(sc, k -> new LinkedHashSet<String>()).add(base.getTable().trim());
                }
                if ("JOIN".equals(srcMode) && dsl.getSource().getJoins() != null) {
                    for (MappingJobDsl.JoinSpec j : dsl.getSource().getJoins()) {
                        if (j == null || j.getTable() == null || j.getTable().trim().isEmpty()) continue;
                        String sc = (j.getSchema() != null && !j.getSchema().trim().isEmpty())
                                ? j.getSchema().trim() : defaultSrcSchema;
                        srcTablesBySchema.computeIfAbsent(sc, k -> new LinkedHashSet<String>()).add(j.getTable().trim());
                    }
                }
            } else if ("UNION".equals(srcMode)
                    && (dsl.getSource().getUnionColumns() == null || dsl.getSource().getUnionColumns().isEmpty())
                    && dsl.getSource().getUnionSources() != null && !dsl.getSource().getUnionSources().isEmpty()) {
                MappingJobDsl.UnionSourceSpec first = dsl.getSource().getUnionSources().get(0);
                if (first != null && first.getTable() != null && !first.getTable().trim().isEmpty()) {
                    String sc = (first.getSchema() != null && !first.getSchema().trim().isEmpty())
                            ? first.getSchema().trim() : defaultSrcSchema;
                    srcTablesBySchema.computeIfAbsent(sc, k -> new LinkedHashSet<String>()).add(first.getTable().trim());
                }
            }
        }
        if (dsl.getTargets() != null) {
            for (MappingJobDsl.TargetTableSpec tgt : dsl.getTargets()) {
                if (tgt == null || tgt.getTable() == null || tgt.getTable().trim().isEmpty()) continue;
                String sc = (tgt.getSchema() != null && !tgt.getSchema().trim().isEmpty())
                        ? tgt.getSchema().trim() : defaultTgtSchema;
                tgtTablesBySchema.computeIfAbsent(sc, k -> new LinkedHashSet<String>()).add(tgt.getTable().trim());
            }
        }
    }

    private BatchLintJobOutcome executeSingleBatchLint(
            MigProject project,
            BatchLintJobInput input,
            McpSemanticAnalyzer.PreloadedLintContext preloaded,
            Map<String, String> idDomainProducerCode) {
        MigMappingJob job = input.job;
        List<Map<String, Object>> issues = new ArrayList<Map<String, Object>>();
        int errCount = 0;
        int warnCount = 0;
        try {
            if (input.parseError != null) {
                throw input.parseError;
            }
            MappingJobDsl dsl = input.dsl;
            try {
                MappingJobService.validateDslStrict(dsl, exprValidator);
            } catch (BizException be) {
                errCount++;
                Map<String, Object> strictIssue = new LinkedHashMap<String, Object>();
                strictIssue.put("severity", "ERROR");
                strictIssue.put("code", "DSL_STRICT");
                strictIssue.put("message", be.getMessage());
                issues.add(strictIssue);
            }
            Map<String, Object> raw = semanticAnalyzer.lintDsl(project, dsl, preloaded);
            @SuppressWarnings("unchecked")
            List<String> rawWarnings = (List<String>) raw.get("warnings");
            if (rawWarnings != null) {
                for (String msg : rawWarnings) {
                    if (msg == null || msg.trim().isEmpty()) continue;
                    Map<String, Object> item = toStructuredLintIssue(msg, dsl, idDomainProducerCode);
                    if ("ERROR".equals(item.get("severity"))) {
                        errCount++;
                    } else {
                        warnCount++;
                    }
                    issues.add(item);
                }
            }
        } catch (Exception ex) {
            errCount++;
            Map<String, Object> parseErr = new LinkedHashMap<String, Object>();
            parseErr.put("severity", "ERROR");
            parseErr.put("code", "DSL_PARSE");
            parseErr.put("message", "DSL 解析失败: " + ex.getMessage());
            issues.add(parseErr);
        }
        boolean passed = (errCount == 0 && warnCount == 0);
        Map<String, Object> jobRes = new LinkedHashMap<String, Object>();
        jobRes.put("jobId", job.getId());
        jobRes.put("jobCode", job.getJobCode());
        jobRes.put("jobName", job.getJobName());
        jobRes.put("passed", Boolean.valueOf(passed));
        jobRes.put("errorCount", Integer.valueOf(errCount));
        jobRes.put("warningCount", Integer.valueOf(warnCount));
        jobRes.put("issues", issues);
        return new BatchLintJobOutcome(jobRes, passed, errCount);
    }

    private static BatchLintJobOutcome buildUnexpectedLintErrorOutcome(MigMappingJob job, Throwable ex) {
        List<Map<String, Object>> issues = new ArrayList<Map<String, Object>>();
        Map<String, Object> parseErr = new LinkedHashMap<String, Object>();
        parseErr.put("severity", "ERROR");
        parseErr.put("code", "DSL_PARSE");
        parseErr.put("message", "DSL 解析失败: " + (ex != null ? ex.getMessage() : "unknown"));
        issues.add(parseErr);
        Map<String, Object> jobRes = new LinkedHashMap<String, Object>();
        jobRes.put("jobId", job.getId());
        jobRes.put("jobCode", job.getJobCode());
        jobRes.put("jobName", job.getJobName());
        jobRes.put("passed", Boolean.FALSE);
        jobRes.put("errorCount", Integer.valueOf(1));
        jobRes.put("warningCount", Integer.valueOf(0));
        jobRes.put("issues", issues);
        return new BatchLintJobOutcome(jobRes, false, 1);
    }

    @PostMapping("/api/jobs/{id}/clone")
    public Result<MigMappingJob> cloneJob(
            @PathVariable Long id,
            @RequestBody(required = false) MappingJobService.CloneJobReq req) {
        MigMappingJob cloned = mappingJobService.cloneJob(id, req);
        auditLogService.recordSuccess("JOB", "CLONE", cloned.getJobCode(), cloned.getProjectId(),
                "克隆映射任务 -> " + cloned.getJobName() + " (" + cloned.getJobCode() + ")");
        return Result.ok(cloned);
    }

    private Map<String, String> buildIdDomainProducerCodeMap(List<MigMappingJob> jobs) {
        Map<String, String> map = new HashMap<String, String>();
        if (jobs == null) return map;
        for (MigMappingJob j : jobs) {
            if (j == null || j.getDslJson() == null || j.getJobCode() == null) continue;
            try {
                MappingJobDsl d = mappingJobService.parseDsl(j.getDslJson());
                if (d != null && d.getIdMappingOutput() != null && d.getIdMappingOutput().isEnabled()
                        && d.getIdMappingOutput().getDomain() != null
                        && !d.getIdMappingOutput().getDomain().trim().isEmpty()) {
                    map.put(d.getIdMappingOutput().getDomain().trim().toLowerCase(), j.getJobCode().trim());
                }
            } catch (Exception ignored) {
            }
        }
        return map;
    }

    private static final Pattern TARGET_COL_BRACKET_PATTERN =
            Pattern.compile("目标列\\s*\\[([A-Za-z0-9_$#]+)\\.([A-Za-z0-9_$#]+)(?:\\([^\\]]*\\))?\\]");
    private static final Pattern TARGET_TABLE_MISSING_COL_PATTERN =
            Pattern.compile("目标表\\s*\\[([A-Za-z0-9_$#]+)\\]\\s*中不存在列\\s*\\[([A-Za-z0-9_$#]+)\\]");
    private static final Pattern TARGET_TABLE_FIELD_BRACKET_PATTERN =
            Pattern.compile("目标表\\s*\\[([A-Za-z0-9_$#\\u4e00-\\u9fa5]+)\\]\\s*字段\\s*\\[([A-Za-z0-9_$#\\u4e00-\\u9fa5]+)\\]");
    private static final Pattern TARGET_TABLE_CYCLE_COL_PATTERN =
            Pattern.compile("目标表\\s*\\[([A-Za-z0-9_$#\\u4e00-\\u9fa5]+)\\]\\s*目标字段存在循环(?:引用|依赖)[：:]\\s*([A-Za-z0-9_$#\\u4e00-\\u9fa5]+)");
    private static final Pattern GENERIC_BRACKET_TABLE_COL_PATTERN =
            Pattern.compile("\\[([A-Za-z0-9_$#]+)\\.([A-Za-z0-9_$#]+)(?:\\([^\\]]*\\))?\\]");
    private static final Pattern TARGET_TABLE_ONLY_PATTERN =
            Pattern.compile("目标表\\s*\\[([A-Za-z0-9_$#]+)\\]");
    private static final Pattern BARE_TABLE_COL_PATTERN =
            Pattern.compile("(?<![A-Za-z0-9_.$])([A-Za-z_][A-Za-z0-9_$#]*)\\.([A-Za-z_][A-Za-z0-9_$#]*)(?![A-Za-z0-9_.$])");
    private static final Pattern ID_LOOKUP_DOMAIN_PATTERN =
            Pattern.compile("idLookup\\s*\\(\\s*['\"]([^'\"]+)['\"]");

    private Map<String, Object> toStructuredLintIssue(String msg, MappingJobDsl dsl, Map<String, String> idDomainProducerCode) {
        boolean isTableSeqMsg = msg.contains("tableSeq");
        boolean isTableSeqUnconfigured = isTableSeqMsg && (msg.contains("尚未启用") || msg.contains("未配置"));
        boolean isTableSeqInvalidArg = isTableSeqMsg
                && (msg.contains("参数") || msg.contains("补零宽度") || msg.contains("超出合法范围") || msg.contains("不能为空") || msg.contains("非法"));
        boolean isTgtCycle = msg.contains("循环引用") || msg.contains("循环依赖");
        boolean isTgtSelfRef = msg.contains("自引用");
        boolean isTgtInvalidScope = msg.contains("$tgt")
                && (msg.contains("仅可在") || msg.contains("禁止引用 $tgt"));
        boolean isTgtMissingCol = msg.contains("$tgt")
                && (msg.contains("未映射") || msg.contains("不存在"));
        boolean isTgtDepErr = isTgtCycle || isTgtSelfRef || isTgtInvalidScope || isTgtMissingCol;
        boolean isErr = msg.contains("不存在") || msg.contains("未定义") || msg.contains("语法错误") || msg.contains("缺失")
                || isTableSeqUnconfigured || isTableSeqInvalidArg || isTgtDepErr;
        String code = isTableSeqUnconfigured ? "TABLE_SEQ_UNCONFIGURED"
                : isTableSeqInvalidArg ? "TABLE_SEQ_INVALID_ARG"
                : isTgtCycle ? "TARGET_DERIVE_CYCLE"
                : isTgtSelfRef ? "TARGET_DERIVE_SELF_REF"
                : isTgtInvalidScope ? "TARGET_REF_INVALID_SCOPE"
                : isTgtMissingCol ? "TARGET_DERIVE_MISSING_COL"
                : msg.contains("idLookup") ? "ID_LOOKUP_DEP"
                : msg.contains("dict") ? "DICT_MISSING"
                : msg.contains("$ctx") ? "CTX_UNDECLARED"
                : "SERVER_LINT";
        Map<String, Object> item = new LinkedHashMap<String, Object>();
        item.put("severity", isErr ? "ERROR" : "WARN");
        item.put("code", code);
        item.put("message", msg);

        if (isTableSeqUnconfigured) {
            item.put("suggestion", "请在项目工作台顶部点击「业务序列表」，启用并配置目标库序列表、编码列与当前值列");
        } else if (isTableSeqInvalidArg) {
            item.put("suggestion", "请修正 tableSeq 参数：第 1 参数为非空序列编码，可选第 2 参数为 0..64 的整数补零宽度");
        } else if (isTgtDepErr) {
            if ("TARGET_DERIVE_CYCLE".equals(code)) {
                item.put("suggestion", "请打破同表目标字段间的循环依赖（例如改由老表原列或公共临时变量 $ctx 推导）");
            } else if ("TARGET_DERIVE_SELF_REF".equals(code)) {
                item.put("suggestion", "目标字段公式不能通过 $tgt 引用自身，请改引用其他目标列或老表原列");
            } else if ("TARGET_REF_INVALID_SCOPE".equals(code)) {
                item.put("suggestion", "$tgt.<列名> 仅支持在目标表字段映射公式中使用；公共变量、路由条件与主键对照请改用老表列或 $ctx 变量");
            } else {
                item.put("suggestion", "请确认 $tgt 引用的目标列已配置在同一目标表的有效字段映射中");
            }
        }

        extractTargetLocation(msg, dsl, item);

        if (msg.contains("idLookup") && idDomainProducerCode != null && !idDomainProducerCode.isEmpty()) {
            Matcher dm = ID_LOOKUP_DOMAIN_PATTERN.matcher(msg);
            if (dm.find()) {
                String producer = idDomainProducerCode.get(dm.group(1).trim().toLowerCase(Locale.ROOT));
                boolean alreadyDepends = false;
                if (producer != null && dsl != null && dsl.getDependsOn() != null) {
                    for (String dep : dsl.getDependsOn()) {
                        if (dep != null && dep.trim().equalsIgnoreCase(producer)) {
                            alreadyDepends = true;
                            break;
                        }
                    }
                }
                boolean isSelf = producer != null && dsl != null && dsl.getJobCode() != null
                        && dsl.getJobCode().trim().equalsIgnoreCase(producer);
                if (producer != null && !alreadyDepends && !isSelf) {
                    item.put("missingDependsOnJobId", producer);
                    item.put("suggestion", "建议将上游任务「" + producer + "」加入前置依赖 dependsOn");
                }
            }
        }
        return item;
    }

    private void extractTargetLocation(String msg, MappingJobDsl dsl, Map<String, Object> item) {
        if (msg == null || msg.isEmpty()) {
            return;
        }
        Set<String> knownTargetTablesLower = new HashSet<String>();
        if (dsl != null && dsl.getTargets() != null) {
            for (MappingJobDsl.TargetTableSpec t : dsl.getTargets()) {
                if (t != null && t.getTable() != null && !t.getTable().trim().isEmpty()) {
                    knownTargetTablesLower.add(t.getTable().trim().toLowerCase(Locale.ROOT));
                }
            }
        }

        Matcher m = TARGET_COL_BRACKET_PATTERN.matcher(msg);
        if (m.find()) {
            item.put("targetTable", m.group(1));
            item.put("targetCol", m.group(2));
            return;
        }

        m = TARGET_TABLE_MISSING_COL_PATTERN.matcher(msg);
        if (m.find()) {
            item.put("targetTable", m.group(1));
            item.put("targetCol", m.group(2));
            return;
        }

        m = TARGET_TABLE_FIELD_BRACKET_PATTERN.matcher(msg);
        if (m.find()) {
            item.put("targetTable", m.group(1));
            item.put("targetCol", m.group(2));
            return;
        }

        m = TARGET_TABLE_CYCLE_COL_PATTERN.matcher(msg);
        if (m.find()) {
            item.put("targetTable", m.group(1));
            item.put("targetCol", m.group(2));
            return;
        }

        m = GENERIC_BRACKET_TABLE_COL_PATTERN.matcher(msg);
        String fallbackTable = null;
        String fallbackCol = null;
        while (m.find()) {
            String tbl = m.group(1);
            String col = m.group(2);
            if (isReservedLintPrefix(tbl)) {
                continue;
            }
            if (knownTargetTablesLower.contains(tbl.toLowerCase(Locale.ROOT))) {
                item.put("targetTable", tbl);
                if (!"routeCondition".equalsIgnoreCase(col)) {
                    item.put("targetCol", col);
                }
                return;
            }
            if (fallbackTable == null) {
                fallbackTable = tbl;
                fallbackCol = col;
            }
        }
        if (fallbackTable != null && knownTargetTablesLower.isEmpty()) {
            item.put("targetTable", fallbackTable);
            if (!"routeCondition".equalsIgnoreCase(fallbackCol)) {
                item.put("targetCol", fallbackCol);
            }
            return;
        }

        m = TARGET_TABLE_ONLY_PATTERN.matcher(msg);
        if (m.find()) {
            item.put("targetTable", m.group(1));
            return;
        }

        m = BARE_TABLE_COL_PATTERN.matcher(msg);
        while (m.find()) {
            String tbl = m.group(1);
            String col = m.group(2);
            if (isReservedLintPrefix(tbl)) {
                continue;
            }
            if (knownTargetTablesLower.isEmpty() || knownTargetTablesLower.contains(tbl.toLowerCase(Locale.ROOT))) {
                item.put("targetTable", tbl);
                if (!"routeCondition".equalsIgnoreCase(col)) {
                    item.put("targetCol", col);
                }
                return;
            }
        }
    }

    private static boolean isReservedLintPrefix(String prefix) {
        if (prefix == null) {
            return true;
        }
        return "contextVars".equalsIgnoreCase(prefix)
                || "idMappingOutput".equalsIgnoreCase(prefix)
                || "$ctx".equalsIgnoreCase(prefix)
                || "$tgt".equalsIgnoreCase(prefix);
    }

    @PostMapping("/api/jobs/auto-match")
    public Result<List<MappingJobService.AutoMatchPair>> autoMatch(@RequestBody AutoMatchReq req) {
        return Result.ok(mappingJobService.autoMatch(
                req.getSourceCols(), req.getTargetCols(), req.getSourceTable(), req.getTargetTable(),
                req.getProjectId(), req.getExcludeJobId()));
    }

    @GetMapping("/api/projects/{projectId}/mapping-memory")
    public Result<MappingJobService.ProjectMappingMemoryVo> getProjectMappingMemory(
            @PathVariable Long projectId,
            @RequestParam(required = false) Long excludeJobId) {
        return Result.ok(mappingJobService.getProjectMappingMemory(projectId, excludeJobId));
    }

    @PostMapping("/api/jobs/profile-source")
    public Result<SourceDataProfiler.SourceProfileResult> profileSource(@RequestBody ProfileSourceReq req) {
        if (req == null || req.getProjectId() == null || req.getSource() == null) {
            throw new BizException(ErrorCode.INVALID_PARAM, "projectId 与 source 不能为空");
        }
        int limit = req.getSampleSize() != null && req.getSampleSize() > 0 ? req.getSampleSize() : 500;
        return Result.ok(mappingJobService.profileSource(req.getProjectId(), req.getSource(), limit));
    }

    @PostMapping("/api/jobs/eval-expr")
    public Result<Map<String, Object>> evalExprSandbox(@RequestBody EvalExprReq req) {
        String expr = req != null ? req.getExpr() : null;
        String mode = req != null && req.getMode() != null ? req.getMode() : "expr";
        Long projectId = req != null ? req.getProjectId() : null;
        List<Map<String, Object>> rows = req != null ? req.getRows() : null;
        List<Map<String, Object>> targetRows = req != null ? req.getTargetRows() : null;
        List<MappingJobDsl.ContextVarSpec> contextVars = req != null ? req.getContextVars() : null;
        List<TransformEngine.ExprEvalItem> results = mappingJobService.evalExprSandbox(
                projectId, expr, mode, rows, contextVars, targetRows);
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("results", results);
        return Result.ok(out);
    }

    @PostMapping("/api/jobs/probe-sql-columns")
    public Result<List<ColumnMeta>> probeCustomSqlColumns(@RequestBody ProbeSqlColsReq req) {
        if (req == null || req.getProjectId() == null || req.getSource() == null) {
            throw new BizException(ErrorCode.INVALID_PARAM, "projectId 与 source 不能为空");
        }
        MigProject project = projectService.getById(req.getProjectId());
        try {
            return Result.ok(semanticAnalyzer.probeCustomSqlColumns(project, req.getSource()));
        } catch (BizException be) {
            throw be;
        } catch (Exception e) {
            throw new BizException(ErrorCode.ENGINE_ERR,
                    "自定义 SQL 列元数据探测失败: " + SourceSqlBuilder.formatCustomSqlErrorHint(e, project.getSourceSchema()), e);
        }
    }

    @PostMapping("/api/jobs/lint")
    public Result<Map<String, Object>> lintJobDsl(@RequestBody LintDslReq req) {
        if (req == null || req.getProjectId() == null || req.getDslJson() == null || req.getDslJson().trim().isEmpty()) {
            throw new BizException(ErrorCode.INVALID_PARAM, "projectId 与 dslJson 不能为空");
        }
        MigProject project = projectService.getById(req.getProjectId());
        MappingJobDsl dsl = mappingJobService.parseDsl(req.getDslJson());
        Map<String, Object> raw = semanticAnalyzer.lintDsl(project, dsl);
        @SuppressWarnings("unchecked")
        List<String> rawWarnings = (List<String>) raw.get("warnings");
        List<Map<String, Object>> structuredIssues = new ArrayList<Map<String, Object>>();
        int errCount = 0;
        int warnCount = 0;
        if (rawWarnings != null && !rawWarnings.isEmpty()) {
            boolean hasIdLookup = false;
            for (String msg : rawWarnings) {
                if (msg != null && msg.contains("idLookup")) {
                    hasIdLookup = true;
                    break;
                }
            }
            Map<String, String> idDomainProducerCode = hasIdLookup
                    ? buildIdDomainProducerCodeMap(mappingJobService.listByProject(req.getProjectId()))
                    : Collections.<String, String>emptyMap();
            for (String msg : rawWarnings) {
                if (msg == null || msg.trim().isEmpty()) continue;
                Map<String, Object> item = toStructuredLintIssue(msg, dsl, idDomainProducerCode);
                if ("ERROR".equals(item.get("severity"))) {
                    errCount++;
                } else {
                    warnCount++;
                }
                structuredIssues.add(item);
            }
        }
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("passed", Boolean.valueOf(errCount == 0 && warnCount == 0));
        out.put("errorCount", Integer.valueOf(errCount));
        out.put("warnCount", Integer.valueOf(warnCount));
        out.put("totalIssueCount", raw.get("totalWarningCount") != null ? raw.get("totalWarningCount") : Integer.valueOf(structuredIssues.size()));
        out.put("truncated", Boolean.TRUE.equals(raw.get("truncated")));
        out.put("issues", structuredIssues);
        out.put("missingTargetTables", raw.get("missingTargetTables"));
        return Result.ok(out);
    }

    @PostMapping("/api/jobs/suggest-widen-ddl")
    public Result<Map<String, Object>> suggestWidenDdl(@RequestBody WidenDdlReq req) {
        if (req == null || req.getProjectId() == null || req.getItems() == null || req.getItems().isEmpty()) {
            throw new BizException(ErrorCode.INVALID_PARAM, "projectId 与扩容列列表不能为空");
        }
        MigProject project = projectService.getById(req.getProjectId());
        MigDatasource tgtDs = datasourceService.getEntityRaw(project.getTargetDsId());
        String dbType = tgtDs.getDbType() != null ? tgtDs.getDbType().toUpperCase() : "GENERIC";
        DbDialect tgtDialect = dialectRegistry.get(dbType);
        SqlQuoter quoter = tgtDialect.sqlQuoter();

        List<Map<String, Object>> resultItems = new ArrayList<Map<String, Object>>();
        StringBuilder combined = new StringBuilder();
        combined.append("-- 目标库无损扩容 DDL（方言: ").append(dbType).append("）\n");

        Map<String, TableMeta> tableMetaCache = new HashMap<String, TableMeta>();
        for (WidenColReq item : req.getItems()) {
            if (item == null || item.getTargetTable() == null || item.getTargetCol() == null) continue;
            String schema = (item.getTargetSchema() != null && !item.getTargetSchema().trim().isEmpty())
                    ? item.getTargetSchema().trim() : project.getTargetSchema();
            String cacheKey = (schema != null ? schema : "") + "::" + item.getTargetTable().toLowerCase();
            TableMeta tm = tableMetaCache.get(cacheKey);
            if (tm == null) {
                try {
                    tm = metadataService.inspectTable(tgtDs.getId(), schema, item.getTargetTable());
                    tableMetaCache.put(cacheKey, tm);
                } catch (Exception ignored) {
                }
            }
            ColumnMeta colMeta = null;
            if (tm != null && tm.getColumns() != null) {
                for (ColumnMeta c : tm.getColumns()) {
                    if (c.getName().equalsIgnoreCase(item.getTargetCol())) {
                        colMeta = c;
                        break;
                    }
                }
            }
            int measured = item.getMeasuredLen() != null ? item.getMeasuredLen() : 0;
            int currentCap = item.getCurrentCap() != null && item.getCurrentCap() > 0
                    ? item.getCurrentCap() : (colMeta != null ? colMeta.getLength() : 0);
            boolean isDm = dbType.contains("DM");
            boolean isOracle = dbType.contains("ORACLE");
            int targetSize = computeSafeWidenSize(Math.max(measured, currentCap + 1), isDm);
            String charUsed = colMeta != null ? colMeta.getCharUsed() : null;
            String currentType = colMeta != null && colMeta.getNativeType() != null
                    ? colMeta.getNativeType() + (currentCap > 0
                            ? "(" + currentCap
                                    + ("B".equalsIgnoreCase(charUsed) ? " BYTE" : ("C".equalsIgnoreCase(charUsed) ? " CHAR" : ""))
                                    + ")"
                            : "")
                    : "VARCHAR(" + currentCap + ")";
            String rawTable = item.getTargetTable().trim();
            String rawCol = item.getTargetCol().trim();
            String qualifiedTable = quoter.qualifyTable(schema, rawTable);
            String quotedCol = quoter.quoteIdentifier(rawCol);

            String suggestedType;
            String alterSql;
            if (isOracle) {
                if (targetSize > 4000) {
                    suggestedType = "CLOB";
                    alterSql = buildSafeClobMigrationSql(dbType, qualifiedTable, rawCol, quoter, colMeta);
                } else {
                    String unit = "B".equalsIgnoreCase(charUsed) ? "BYTE" : "CHAR";
                    suggestedType = "VARCHAR2(" + targetSize + " " + unit + ")";
                    alterSql = "ALTER TABLE " + qualifiedTable + " MODIFY (" + quotedCol + " " + suggestedType + ");";
                }
            } else if (isDm) {
                if (targetSize > 8188) {
                    suggestedType = "CLOB";
                    alterSql = buildSafeClobMigrationSql(dbType, qualifiedTable, rawCol, quoter, colMeta);
                } else if ("C".equalsIgnoreCase(charUsed)) {
                    suggestedType = "VARCHAR2(" + targetSize + " CHAR)";
                    alterSql = "ALTER TABLE " + qualifiedTable + " MODIFY (" + quotedCol + " " + suggestedType + ");";
                } else {
                    suggestedType = "VARCHAR2(" + targetSize + ")";
                    alterSql = "ALTER TABLE " + qualifiedTable + " MODIFY (" + quotedCol + " " + suggestedType + ");";
                }
            } else if (dbType.contains("POSTGRES") || dbType.contains("GAUSS")) {
                suggestedType = targetSize > 4000 ? "TEXT" : ("VARCHAR(" + targetSize + ")");
                alterSql = "ALTER TABLE " + qualifiedTable + " ALTER COLUMN " + quotedCol + " TYPE " + suggestedType + ";";
            } else if (dbType.contains("MYSQL") || dbType.contains("MARIA")) {
                suggestedType = targetSize > 4000 ? "TEXT" : ("VARCHAR(" + targetSize + ")");
                String nullClause = (colMeta != null && !colMeta.isNullable()) ? " NOT NULL" : " NULL";
                alterSql = "ALTER TABLE " + qualifiedTable + " MODIFY COLUMN " + quotedCol + " " + suggestedType + nullClause + ";";
            } else {
                suggestedType = targetSize > 4000 ? "CLOB" : ("VARCHAR(" + targetSize + ")");
                alterSql = "ALTER TABLE " + qualifiedTable + " ALTER COLUMN " + quotedCol + " SET DATA TYPE " + suggestedType + ";";
            }

            Map<String, Object> outItem = new LinkedHashMap<String, Object>();
            outItem.put("targetTable", rawTable);
            outItem.put("targetCol", rawCol);
            outItem.put("currentType", currentType);
            outItem.put("suggestedType", suggestedType);
            outItem.put("measuredLen", Integer.valueOf(measured));
            outItem.put("currentCap", Integer.valueOf(currentCap));
            outItem.put("charUsed", charUsed);
            outItem.put("alterSql", alterSql);
            resultItems.add(outItem);
            combined.append("-- 源端实测最大 ").append(measured).append("，当前容量 ").append(currentCap).append("\n");
            combined.append(alterSql).append("\n");
        }

        Map<String, Object> res = new LinkedHashMap<String, Object>();
        res.put("dialect", dbType);
        res.put("items", resultItems);
        res.put("combinedSql", combined.toString());
        return Result.ok(res);
    }

    private int computeSafeWidenSize(int minRequired, boolean isDm) {
        int padded = (int) Math.ceil(Math.max(1, minRequired) * 1.35);
        int[] tiers = isDm
                ? new int[] { 32, 64, 128, 256, 512, 1024, 2000, 4000, 8000, 8188 }
                : new int[] { 32, 64, 128, 256, 512, 1024, 2000, 4000 };
        for (int t : tiers) {
            if (t >= padded) return t;
        }
        int maxVarchar = isDm ? 8188 : 4000;
        return Math.max(padded, maxVarchar + 1);
    }

    private String buildSafeClobMigrationSql(String dbType, String qualifiedTable, String rawCol,
                                             SqlQuoter quoter, ColumnMeta colMeta) {
        String quotedCol = quoter.quoteIdentifier(rawCol);
        String base = rawCol.length() > 21 ? rawCol.substring(0, 21) : rawCol;
        String quotedTmpCol = quoter.quoteIdentifier(base + "_CLOB_TMP");
        boolean isDm = dbType.contains("DM");
        String dialectLabel = isDm ? "DM8" : "Oracle";
        String errCode = isDm ? "[-2685]" : "ORA-22858";
        StringBuilder sb = new StringBuilder();
        sb.append("-- [警告] ").append(dialectLabel)
                .append(" 不支持直接将 VARCHAR2 修改为 CLOB（将触发 ").append(errCode)
                .append("），请在维护窗口备份后按以下四步安全脚本执行：\n");
        sb.append("-- Step 1: 新增临时 CLOB 列\n");
        sb.append("ALTER TABLE ").append(qualifiedTable).append(" ADD (").append(quotedTmpCol).append(" CLOB);\n");
        sb.append("-- Step 2: 拷贝原列历史数据至临时 CLOB 列\n");
        sb.append("UPDATE ").append(qualifiedTable).append(" SET ").append(quotedTmpCol).append(" = ").append(quotedCol).append(";\n");
        sb.append("COMMIT;\n");
        sb.append("-- Step 3: 删除原 VARCHAR2 列（如存在索引/约束请先记录并重建）\n");
        sb.append("ALTER TABLE ").append(qualifiedTable).append(" DROP COLUMN ").append(quotedCol).append(";\n");
        sb.append("-- Step 4: 将临时 CLOB 列重命名为原列名\n");
        sb.append("ALTER TABLE ").append(qualifiedTable).append(" RENAME COLUMN ").append(quotedTmpCol).append(" TO ").append(quotedCol).append(";");
        if (colMeta != null && !colMeta.isNullable()) {
            sb.append("\n-- 注意: 原列为 NOT NULL，请确认无空值后按需补充 NOT NULL 约束");
        }
        return sb.toString();
    }

    @GetMapping("/api/jobs/{id}/recent-dirty-samples")
    public Result<MappingJobService.RecentDirtySamplesVo> getRecentDirtySamples(
            @PathVariable Long id,
            @RequestParam(defaultValue = "10") int limit) {
        return Result.ok(mappingJobService.getRecentDirtySamples(id, limit));
    }

    @PostMapping("/api/jobs/union-align")
    public Result<UnionColumnAligner.UnionAlignResult> unionAlign(
            @RequestBody UnionColumnAligner.UnionAlignRequest req) {
        return Result.ok(mappingJobService.unionAlign(req));
    }

    @PostMapping("/api/jobs/post-sql/validate")
    public Result<PostSqlExecutor.PostSqlValidateResult> validatePostSql(@RequestBody ValidatePostSqlReq req) {
        if (req == null || req.getProjectId() == null) {
            throw new BizException(ErrorCode.INVALID_PARAM, "projectId 不能为空");
        }
        MigProject project = projectService.getById(req.getProjectId());
        MigDatasource tgtDs = datasourceService.getEntityRaw(project.getTargetDsId());
        DbDialect tgtDialect = dialectRegistry.get(tgtDs.getDbType());
        String resolvedSchema = (req.getTargetSchema() != null && !req.getTargetSchema().trim().isEmpty())
                ? req.getTargetSchema().trim() : project.getTargetSchema();
        PostSqlExecutor.PostSqlValidateResult res = postSqlExecutor.validate(
                tgtDs, tgtDialect, resolvedSchema, req.getTargetTable(), req.getSql());
        String resource = (req.getTargetTable() != null && !req.getTargetTable().trim().isEmpty())
                ? req.getTargetTable().trim() : ("project#" + project.getId());
        String phaseLabel = "PRE".equals(MappingJobDsl.normalizePostSqlPhase(req.getPhase()))
                ? "迁前清洗 SQL" : "迁后清洗 SQL";
        if (res.isValid()) {
            auditLogService.recordSuccess("JOB", "POST_SQL_VALIDATE", resource, project.getId(),
                    phaseLabel + "预检通过 (" + (res.getStatementType() != null ? res.getStatementType() : "SQL")
                            + (res.isExplainChecked() ? ", EXPLAIN 已通过" : "") + ")");
        } else {
            auditLogService.recordFailure("JOB", "POST_SQL_VALIDATE", resource, project.getId(),
                    phaseLabel + "预检未通过", res.getError());
        }
        return Result.ok(res);
    }

    @PostMapping("/api/jobs/post-sql/execute")
    public Result<PostSqlExecutor.PostSqlRunResult> executePostSqlOnce(@RequestBody ExecutePostSqlReq req) {
        if (req == null || req.getProjectId() == null) {
            throw new BizException(ErrorCode.INVALID_PARAM, "projectId 不能为空");
        }
        MigProject project = projectService.getById(req.getProjectId());
        MigDatasource tgtDs = datasourceService.getEntityRaw(project.getTargetDsId());
        DbDialect tgtDialect = dialectRegistry.get(tgtDs.getDbType());
        String resolvedSchema = (req.getTargetSchema() != null && !req.getTargetSchema().trim().isEmpty())
                ? req.getTargetSchema().trim() : project.getTargetSchema();
        int timeoutSec = (req.getTimeoutSec() != null && req.getTimeoutSec() > 0) ? req.getTimeoutSec() : 300;
        PostSqlExecutor.PostSqlRunResult res = postSqlExecutor.executeOnce(
                tgtDs, tgtDialect, resolvedSchema, req.getTargetTable(), req.getName(), req.getSql(), timeoutSec);
        String stepName = (req.getName() != null && !req.getName().trim().isEmpty()) ? req.getName().trim() : "未命名清洗步骤";
        String resource = (req.getTargetTable() != null && !req.getTargetTable().trim().isEmpty())
                ? (req.getTargetTable().trim() + " / " + stepName) : stepName;
        String sqlBrief = PostSqlExecutor.truncateSqlPreview(
                res.getRenderedSql() != null && !res.getRenderedSql().isEmpty() ? res.getRenderedSql() : req.getSql());
        String phaseLabel = "PRE".equals(MappingJobDsl.normalizePostSqlPhase(req.getPhase()))
                ? "迁前清洗 SQL" : "迁后清洗 SQL";
        if (res.isSuccess()) {
            auditLogService.recordSuccess("JOB", "POST_SQL_EXECUTE", resource, project.getId(),
                    String.format("单独试跑%s成功 (%s, 影响 %d 行, 耗时 %d ms) | SQL: %s",
                            phaseLabel,
                            res.getStatementType() != null ? res.getStatementType() : "DML",
                            res.getAffectedRows(), res.getElapsedMs(), sqlBrief));
        } else {
            auditLogService.recordFailure("JOB", "POST_SQL_EXECUTE", resource, project.getId(),
                    String.format("单独试跑%s失败 (耗时 %d ms) | SQL: %s", phaseLabel, res.getElapsedMs(), sqlBrief),
                    res.getError());
        }
        return Result.ok(res);
    }

    @PostMapping("/api/jobs/validate-expr")
    public Result<TransformEngine.ExprValidationResult> validateExpr(@RequestBody ValidateExprReq req) {
        String expr = req != null ? req.getExpr() : null;
        String mode = req != null ? req.getMode() : "expr";
        return Result.ok(exprValidator.validateExpression(expr, mode));
    }

    @PostMapping("/api/jobs/validate-expr/batch")
    public Result<Map<String, TransformEngine.ExprValidationResult>> validateExprBatch(
            @RequestBody BatchValidateExprReq req) {
        Map<String, TransformEngine.ExprValidationResult> out =
                new LinkedHashMap<String, TransformEngine.ExprValidationResult>();
        if (req != null && req.getItems() != null) {
            for (ValidateExprItem item : req.getItems()) {
                if (item == null || item.getKey() == null) {
                    continue;
                }
                String mode = item.getMode() != null ? item.getMode() : "expr";
                out.put(item.getKey(), exprValidator.validateExpression(item.getExpr(), mode));
            }
        }
        return Result.ok(out);
    }

    @PostMapping("/api/jobs/{id}/dry-run")
    public Result<DryRunExecutor.DryRunResult> dryRun(@PathVariable Long id,
                                                      @RequestBody(required = false) DryRunReq req) {
        String overrideDsl = req != null ? req.getDslJson() : null;
        int sampleSize = (req != null && req.getSampleSize() != null && req.getSampleSize() > 0)
                ? req.getSampleSize() : 20;
        boolean sandboxWrite = req != null && Boolean.TRUE.equals(req.getSandboxWrite());
        String sampleWhere = req != null ? req.getSampleWhere() : null;
        List<Map<String, Object>> customSourceRows = req != null ? req.getCustomSourceRows() : null;
        return Result.ok(mappingJobService.dryRun(id, overrideDsl, sampleSize, sandboxWrite, sampleWhere, customSourceRows));
    }

    @PostMapping("/api/jobs/preview-source")
    public Result<Map<String, Object>> previewSource(@RequestBody PreviewSourceReq req) {
        if (req.getProjectId() == null || req.getSource() == null) {
            throw new BizException(ErrorCode.INVALID_PARAM, "projectId 与 source 不能为空");
        }
        int limit = req.getLimit() != null && req.getLimit() > 0 ? Math.min(req.getLimit(), 50) : 10;
        MigProject project = projectService.getById(req.getProjectId());
        MigDatasource srcDs = datasourceService.getEntityRaw(project.getSourceDsId());
        DbDialect srcDialect = dialectRegistry.get(srcDs.getDbType());
        try (Connection conn = dsManager.getConnection(srcDs)) {
            final com.company.migrator.spi.MetadataInspector delegateInspector = srcDialect.metadataInspector();
            final Long srcDsId = srcDs.getId();
            final String defaultSrcSchema = project.getSourceSchema();
            com.company.migrator.spi.MetadataInspector cachedInspector = new com.company.migrator.spi.MetadataInspector() {
                @Override
                public List<String> listSchemas(Connection c) throws java.sql.SQLException {
                    return delegateInspector.listSchemas(c);
                }

                @Override
                public List<com.company.migrator.spi.model.TableSummary> listTables(Connection c, String schema) throws java.sql.SQLException {
                    return delegateInspector.listTables(c, schema);
                }

                @Override
                public com.company.migrator.spi.model.TableMeta inspectTable(Connection c, String schema, String table) throws java.sql.SQLException {
                    if (srcDsId != null && table != null) {
                        try {
                            String sc = (schema != null && !schema.trim().isEmpty()) ? schema.trim() : defaultSrcSchema;
                            return metadataService.inspectTable(srcDsId, sc, table);
                        } catch (Exception ignored) {
                        }
                    }
                    return delegateInspector.inspectTable(c, schema, table);
                }

                @Override
                public com.company.migrator.spi.model.SequenceMeta inspectAutoIncrement(Connection c, String schema, String table, String pkCol) throws java.sql.SQLException {
                    return delegateInspector.inspectAutoIncrement(c, schema, table, pkCol);
                }
            };
            SourceSqlBuilder.CompiledSourceSql compiled = SourceSqlBuilder.build(
                    req.getSource(), project.getSourceSchema(), conn,
                    cachedInspector, srcDialect.sqlQuoter());
            String previewSql = srcDialect.sqlQuoter().wrapLimit(compiled.getSql(), limit);
            List<String> columns = new ArrayList<String>();
            List<Map<String, Object>> rows = new ArrayList<Map<String, Object>>();
            boolean isCustomSql = "CUSTOM_SQL".equalsIgnoreCase(req.getSource().getMode());
            boolean origReadOnly = false;
            boolean readOnlyChanged = false;
            try {
                origReadOnly = conn.isReadOnly();
                if (!origReadOnly) {
                    conn.setReadOnly(true);
                    readOnlyChanged = true;
                }
            } catch (Throwable ignored) {
            }
            try {
                try {
                    executePreviewQuery(conn, previewSql, limit, compiled, srcDialect, columns, rows);
                } catch (Exception firstEx) {
                    if (isCustomSql && SourceSqlBuilder.shouldFallbackUnwrappedCustomSql(firstEx, compiled.getSql())) {
                        columns.clear();
                        rows.clear();
                        previewSql = compiled.getSql();
                        try {
                            executePreviewQuery(conn, previewSql, limit, compiled, srcDialect, columns, rows);
                        } catch (Exception retryEx) {
                            throw new BizException(ErrorCode.ENGINE_ERR,
                                    "源端 SQL 预览失败: " + SourceSqlBuilder.formatSourceSqlErrorHint(
                                            retryEx, req.getSource(), project.getSourceSchema(), conn, cachedInspector),
                                    retryEx);
                        }
                    } else {
                        throw new BizException(ErrorCode.ENGINE_ERR,
                                "源端 SQL 预览失败: " + SourceSqlBuilder.formatSourceSqlErrorHint(
                                        firstEx, req.getSource(), project.getSourceSchema(), conn, cachedInspector),
                                firstEx);
                    }
                }
            } finally {
                if (readOnlyChanged) {
                    try {
                        conn.setReadOnly(origReadOnly);
                    } catch (Throwable ignored) {
                    }
                }
            }
            Map<String, Object> res = new LinkedHashMap<String, Object>();
            res.put("sql", previewSql);
            res.put("columns", columns);
            res.put("rows", rows);
            if (compiled.getDisambiguatedColumns() != null && !compiled.getDisambiguatedColumns().isEmpty()) {
                res.put("disambiguatedColumns", compiled.getDisambiguatedColumns());
            }
            return Result.ok(res);
        } catch (BizException be) {
            throw be;
        } catch (Exception e) {
            throw new BizException(ErrorCode.ENGINE_ERR,
                    "源端 SQL 预览失败: " + SourceSqlBuilder.formatSourceSqlErrorHint(
                            e, req.getSource(), project.getSourceSchema(), null, null), e);
        }
    }

    private void executePreviewQuery(Connection conn, String sql, int limit,
                                     SourceSqlBuilder.CompiledSourceSql compiled,
                                     DbDialect srcDialect,
                                     List<String> columns,
                                     List<Map<String, Object>> rows) throws java.sql.SQLException {
        try (Statement st = conn.createStatement()) {
            try { st.setQueryTimeout(15); } catch (Throwable ignored) {}
            try { st.setMaxRows(limit); } catch (Throwable ignored) {}
            try { st.setFetchSize(limit); } catch (Throwable ignored) {}
            try (ResultSet rs = st.executeQuery(sql)) {
                ResultSetMetaData rsmd = rs.getMetaData();
                int colCount = rsmd.getColumnCount();
                List<String> uniqueCols = SourceSqlBuilder.extractUniqueColumnLabels(rsmd, compiled.getColumnAliases());
                columns.addAll(uniqueCols);
                while (rows.size() < limit && rs.next()) {
                    Map<String, Object> row = new LinkedHashMap<String, Object>();
                    for (int i = 1; i <= colCount; i++) {
                        ColumnMeta cm = i <= compiled.getColumnMetas().size()
                                ? compiled.getColumnMetas().get(i - 1) : null;
                        row.put(columns.get(i - 1), srcDialect.typeMapper().readValue(rs, i, cm));
                    }
                    rows.add(row);
                }
            }
        }
    }

    @GetMapping("/api/jobs/{id}/snapshots")
    public Result<List<MigMappingSnapshot>> listSnapshots(@PathVariable Long id) {
        return Result.ok(mappingJobService.listSnapshots(id));
    }

    @PostMapping("/api/jobs/{id}/snapshots/{snapshotId}/rollback")
    public Result<MigMappingJob> rollback(@PathVariable Long id, @PathVariable Long snapshotId) {
        MigMappingJob rolled = mappingJobService.rollbackSnapshot(id, snapshotId);
        auditLogService.recordSuccess("JOB", "ROLLBACK", rolled.getJobCode(), rolled.getProjectId(),
                "回滚映射任务至快照 ID=" + snapshotId + "，当前版本 v" + rolled.getVersion());
        broadcastJobUpdatedQuietly(rolled, "回滚映射任务至历史快照");
        return Result.ok(rolled);
    }

    @GetMapping("/api/projects/{projectId}/jobs/batch-preview")
    public Result<MappingJobService.BatchPreviewResult> batchPreview(
            @PathVariable Long projectId,
            @RequestParam(defaultValue = "false") boolean refresh) {
        return Result.ok(mappingJobService.batchPreview(projectId, refresh));
    }

    @PostMapping("/api/projects/{projectId}/jobs/batch-generate")
    public Result<MappingJobService.BatchGenerateResult> batchGenerate(
            @PathVariable Long projectId,
            @RequestBody MappingJobService.BatchGenerateReq req) {
        MappingJobService.BatchGenerateResult res = mappingJobService.batchGenerate(projectId, req);
        auditLogService.recordSuccess("JOB", "BATCH_GENERATE", "project#" + projectId, projectId,
                String.format("整库批量生成 1:1 任务: 成功=%d (0字段骨架=%d, 待选目标表骨架=%d), 跳过=%d, 失败=%d",
                        res.getCreatedCount(), res.getEmptyFieldCount(), res.getNoTargetCount(),
                        res.getSkippedCount(), res.getFailedCount()));
        return Result.ok(res);
    }

    @GetMapping("/api/projects/{projectId}/watermarks")
    public Result<List<MigJobWatermark>> listWatermarks(@PathVariable Long projectId) {
        return Result.ok(watermarkMapper.selectList(
                new LambdaQueryWrapper<MigJobWatermark>()
                        .eq(MigJobWatermark::getProjectId, projectId)
                        .orderByDesc(MigJobWatermark::getUpdatedAt)));
    }

    @DeleteMapping("/api/projects/{projectId}/jobs/{jobId}/watermark")
    public Result<Void> resetWatermark(@PathVariable Long projectId, @PathVariable Long jobId) {
        MigJobWatermark existing = watermarkMapper.selectOne(
                new LambdaQueryWrapper<MigJobWatermark>().eq(MigJobWatermark::getJobId, jobId));
        if (existing != null) {
            watermarkMapper.deleteById(existing.getId());
            auditLogService.recordSuccess("WATERMARK", "RESET", existing.getJobCode(), projectId,
                    String.format("重置增量水位线 (列=%s, 原水位=%s)", existing.getWatermarkCol(), existing.getWatermarkVal()));
        }
        return Result.ok();
    }

    @Data
    public static class AutoMatchReq {
        private List<MappingJobService.ColBrief> sourceCols = new ArrayList<MappingJobService.ColBrief>();
        private List<MappingJobService.ColBrief> targetCols = new ArrayList<MappingJobService.ColBrief>();
        private String sourceTable;
        private String targetTable;
        private Long projectId;
        private Long excludeJobId;
    }

    @Data
    public static class ProfileSourceReq {
        private Long projectId;
        private MappingJobDsl.SourceSpec source;
        private Integer sampleSize = 500;
    }

    @Data
    public static class EvalExprReq {
        private Long projectId;
        private String expr;
        private String mode = "expr";
        private List<Map<String, Object>> rows;
        private List<Map<String, Object>> targetRows;
        private List<MappingJobDsl.ContextVarSpec> contextVars;
    }

    @Data
    public static class DryRunReq {
        private String dslJson;
        private Integer sampleSize = 20;
        private Boolean sandboxWrite = Boolean.FALSE;
        private String sampleWhere;
        private List<Map<String, Object>> customSourceRows;
    }

    @Data
    public static class ProbeSqlColsReq {
        private Long projectId;
        private MappingJobDsl.SourceSpec source;
    }

    @Data
    public static class LintDslReq {
        private Long projectId;
        private String dslJson;
    }

    @Data
    public static class WidenColReq {
        private String targetTable;
        private String targetSchema;
        private String targetCol;
        private Integer measuredLen;
        private Integer currentCap;
    }

    @Data
    public static class WidenDdlReq {
        private Long projectId;
        private List<WidenColReq> items = new ArrayList<WidenColReq>();
    }

    @Data
    public static class PreviewSourceReq {
        private Long projectId;
        private MappingJobDsl.SourceSpec source;
        private Integer limit = 10;
    }

    @Data
    public static class ValidateExprReq {
        private String expr;
        private String mode = "expr";
    }

    @Data
    public static class TruncateCheckReq {
        private List<Long> jobIds;
    }

    @Data
    public static class BatchIdsReq {
        private List<Long> jobIds;
    }

    @Data
    public static class ExportJobsReq {
        private List<Long> jobIds;
        private Boolean includeDicts = Boolean.TRUE;
    }

    @Data
    public static class BatchEnabledReq {
        private List<Long> jobIds;
        private Integer enabled;
    }

    @Data
    public static class BatchLayoutReq {
        private List<MappingJobService.BatchLayoutItem> items;
    }

    @Data
    public static class ValidateExprItem {
        private String key;
        private String expr;
        private String mode = "expr";
    }

    @Data
    public static class BatchValidateExprReq {
        private List<ValidateExprItem> items;
    }

    @Data
    public static class ValidatePostSqlReq {
        private Long projectId;
        private String targetSchema;
        private String targetTable;
        private String phase;
        private String sql;
    }

    @Data
    public static class ExecutePostSqlReq {
        private Long projectId;
        private String targetSchema;
        private String targetTable;
        private String phase;
        private String name;
        private String sql;
        private Integer timeoutSec = 300;
    }

    @Data
    public static class FieldReviewResolveReq {
        private Long projectId;
        private Integer expectedVersion;
        private List<MappingJobService.FieldReviewResolveItemReq> items =
                new ArrayList<MappingJobService.FieldReviewResolveItemReq>();
    }
}
