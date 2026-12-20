package com.company.migrator.controller;

import com.company.migrator.common.Result;
import com.company.migrator.entity.MigDdlHistory;
import com.company.migrator.service.DdlMigrationService;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/projects/{projectId}/ddl")
public class DdlController {
    private final DdlMigrationService ddlMigrationService;

    public DdlController(DdlMigrationService ddlMigrationService) {
        this.ddlMigrationService = ddlMigrationService;
    }

    @PostMapping("/preview")
    public Result<List<DdlMigrationService.DdlTablePreview>> preview(
            @PathVariable Long projectId,
            @RequestBody DdlMigrationService.DdlPreviewReq req) {
        return Result.ok(ddlMigrationService.preview(projectId, req));
    }

    @GetMapping("/sequences")
    public Result<List<DdlMigrationService.DdlSequenceSummary>> listSequences(
            @PathVariable Long projectId,
            @RequestParam(defaultValue = "false") boolean refresh) {
        return Result.ok(ddlMigrationService.listSourceSequences(projectId, refresh));
    }

    @PostMapping("/preview-sequences")
    public Result<List<DdlMigrationService.DdlSequencePreview>> previewSequences(
            @PathVariable Long projectId,
            @RequestBody(required = false) DdlMigrationService.DdlSequencePreviewReq req) {
        return Result.ok(ddlMigrationService.previewSequences(projectId, req));
    }

    @PostMapping("/execute")
    public Result<DdlMigrationService.DdlExecuteResult> execute(
            @PathVariable Long projectId,
            @RequestBody DdlMigrationService.DdlExecuteReq req) {
        return Result.ok(ddlMigrationService.execute(projectId, req));
    }

    @GetMapping("/history")
    public Result<List<MigDdlHistory>> history(@PathVariable Long projectId) {
        return Result.ok(ddlMigrationService.listHistory(projectId));
    }
}
