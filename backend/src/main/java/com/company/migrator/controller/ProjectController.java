package com.company.migrator.controller;

import com.company.migrator.common.Result;
import com.company.migrator.dto.TableSequenceConfig;
import com.company.migrator.entity.MigProject;
import com.company.migrator.service.AuditLogService;
import com.company.migrator.service.MetadataService;
import com.company.migrator.service.ProjectService;
import com.company.migrator.service.TableSequenceService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/projects")
public class ProjectController {
    private final ProjectService projectService;
    private final MetadataService metadataService;
    private final ObjectMapper objectMapper;
    private final AuditLogService auditLogService;
    private final TableSequenceService tableSequenceService;

    public ProjectController(ProjectService projectService,
                             MetadataService metadataService,
                             ObjectMapper objectMapper,
                             AuditLogService auditLogService,
                             TableSequenceService tableSequenceService) {
        this.projectService = projectService;
        this.metadataService = metadataService;
        this.objectMapper = objectMapper;
        this.auditLogService = auditLogService;
        this.tableSequenceService = tableSequenceService;
    }

    @GetMapping
    public Result<List<MigProject>> list() {
        return Result.ok(projectService.listAll());
    }

    @GetMapping("/page")
    public Result<ProjectService.ProjectPageResult> page(
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String statusGroup,
            @RequestParam(required = false) Long moduleId,
            @RequestParam(required = false) Boolean ungrouped,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "10") int pageSize) {
        return Result.ok(projectService.pageProjects(keyword, status, statusGroup, moduleId, ungrouped, page, pageSize));
    }

    @GetMapping("/{id}")
    public Result<MigProject> getById(@PathVariable Long id) {
        return Result.ok(projectService.getById(id));
    }

    @PostMapping
    public Result<MigProject> create(@RequestBody MigProject req) {
        MigProject created = projectService.create(req, true);
        auditLogService.recordSuccess("PROJECT", "CREATE", created.getProjectCode(), created.getId(),
                String.format("创建迁移项目 %s (%s -> %s)", created.getName(),
                        created.getSourceSchema(), created.getTargetSchema()));
        return Result.ok(created);
    }

    @PutMapping("/{id}")
    public Result<MigProject> update(@PathVariable Long id, @RequestBody MigProject req) {
        MigProject updated = projectService.update(id, req, true);
        auditLogService.recordSuccess("PROJECT", "UPDATE", updated.getProjectCode(), id,
                "更新项目配置 " + updated.getName());
        return Result.ok(updated);
    }

    @GetMapping("/recycle-bin")
    public Result<List<ProjectService.DeletedProjectVo>> recycleBin() {
        return Result.ok(projectService.listDeletedProjects());
    }

    @DeleteMapping("/recycle-bin/{id}")
    public Result<ProjectService.PurgeProjectResult> purgeRecycledProject(@PathVariable Long id) {
        ProjectService.PurgeProjectResult res = projectService.purgeDeletedProject(id);
        String code = res.getProjectCode() != null && !res.getProjectCode().isEmpty()
                ? res.getProjectCode() : ("project#" + id);
        auditLogService.recordSuccess("PROJECT", "PURGE", code, id,
                String.format("从回收站永久删除迁移批次 %s (ID=%d) 及关联子表数据",
                        res.getProjectName() != null ? res.getProjectName() : code, id));
        return Result.ok(res);
    }

    @DeleteMapping("/recycle-bin")
    public Result<ProjectService.ClearRecycleBinResult> clearRecycleBin() {
        ProjectService.ClearRecycleBinResult res = projectService.clearRecycleBin();
        auditLogService.recordSuccess("PROJECT", "CLEAR_RECYCLE_BIN", "recycle-bin", null,
                "清空回收站：共永久清理 " + res.getPurgedCount() + " 个已软删迁移批次及关联子表数据");
        return Result.ok(res);
    }

    @PostMapping("/{id}/restore")
    public Result<MigProject> restore(@PathVariable Long id) {
        MigProject restored = projectService.restore(id);
        auditLogService.recordSuccess("PROJECT", "RESTORE", restored.getProjectCode(), restored.getId(),
                "从回收站一键恢复迁移批次 " + restored.getName());
        return Result.ok(restored);
    }

    @DeleteMapping("/{id}")
    public Result<Void> delete(@PathVariable Long id) {
        projectService.delete(id);
        auditLogService.recordSuccess("PROJECT", "DELETE", "project#" + id, id,
                "移入回收站：迁移批次 ID=" + id);
        return Result.ok();
    }

    @PostMapping("/{id}/precheck")
    public Result<MetadataService.PrecheckReport> precheck(@PathVariable Long id) {
        return Result.ok(metadataService.runProjectPrecheck(id));
    }

    @GetMapping("/{id}/template/export")
    public Result<Map<String, Object>> exportTemplate(@PathVariable Long id) {
        return Result.ok(projectService.exportTemplate(id));
    }

    @PostMapping("/{id}/template/import")
    public Result<Map<String, Object>> importTemplate(@PathVariable Long id,
                                                      @RequestBody Map<String, Object> template) {
        int imported = projectService.importTemplate(id, template, objectMapper);
        auditLogService.recordSuccess("PROJECT", "IMPORT_TEMPLATE", "project#" + id, id,
                "导入迁移模板，新增/覆盖任务数=" + imported);
        return Result.ok(Collections.<String, Object>singletonMap("importedJobs", imported));
    }

    @PostMapping("/{id}/clone")
    public Result<MigProject> cloneProject(@PathVariable Long id,
                                           @RequestBody ProjectService.CloneProjectReq req) {
        MigProject cloned = projectService.cloneProject(id, req);
        auditLogService.recordSuccess("PROJECT", "CLONE", cloned.getProjectCode(), cloned.getId(),
                String.format("克隆迁移批次 project#%d -> %s (%s)", id, cloned.getName(), cloned.getProjectCode()));
        return Result.ok(cloned);
    }

    @PostMapping("/batch-move-module")
    public Result<Map<String, Object>> batchMoveModule(@RequestBody ProjectService.BatchMoveModuleReq req) {
        List<Long> projectIds = req != null ? req.getProjectIds() : null;
        Long targetModuleId = req != null ? req.getTargetModuleId() : null;
        int movedCount = projectService.batchMoveModule(projectIds, targetModuleId);
        String targetLabel = targetModuleId != null ? ("module#" + targetModuleId) : "未分组";
        auditLogService.recordSuccess("PROJECT", "MOVE_MODULE", targetLabel, null,
                String.format("批量调整 %d 个迁移批次所属业务模块 -> %s", movedCount, targetLabel));
        return Result.ok(Collections.<String, Object>singletonMap("movedCount", movedCount));
    }

    @PostMapping("/reorder")
    public Result<Void> reorderProjects(@RequestBody ProjectService.ReorderProjectsReq req) {
        Long moduleId = req != null ? req.getModuleId() : null;
        List<Long> orderedProjectIds = req != null ? req.getOrderedProjectIds() : null;
        projectService.reorderProjects(moduleId, orderedProjectIds);
        String scopeLabel = moduleId != null ? ("module#" + moduleId) : "未分组";
        auditLogService.recordSuccess("PROJECT", "REORDER", scopeLabel, null,
                String.format("调整 %s 下 %d 个迁移批次的展示顺序", scopeLabel,
                        orderedProjectIds != null ? orderedProjectIds.size() : 0));
        return Result.ok();
    }

    @GetMapping("/{id}/table-sequence")
    public Result<TableSequenceConfig> getTableSequenceConfig(@PathVariable Long id) {
        return Result.ok(tableSequenceService.getConfig(id));
    }

    @PutMapping("/{id}/table-sequence")
    public Result<TableSequenceConfig> saveTableSequenceConfig(@PathVariable Long id,
                                                               @RequestBody TableSequenceConfig req) {
        TableSequenceConfig saved = tableSequenceService.saveConfig(id, req);
        auditLogService.recordSuccess("PROJECT", "UPDATE_TABLE_SEQ", "project#" + id, id,
                saved.isEnabled()
                        ? String.format("配置业务序列表 %s (%s / %s%s%s, mode=%s, autoSync=%s)",
                        saved.getTableName(), saved.getCodeColumn(), saved.getValueColumn(),
                        saved.hasPrefixColumn() ? ", prefix=" + saved.getPrefixColumn() : "",
                        saved.hasLengthColumn() ? ", len=" + saved.getLengthColumn() : "",
                        saved.normalizedValueMode(), saved.isAutoSync())
                        : "关闭项目业务序列表配置");
        return Result.ok(saved);
    }

    @PostMapping("/{id}/table-sequence/preview")
    public Result<TableSequenceConfig.TableSequencePreviewRes> previewTableSequence(
            @PathVariable Long id,
            @RequestBody(required = false) TableSequenceConfig draftConfig) {
        return Result.ok(tableSequenceService.previewEntries(id, draftConfig));
    }
}
