package com.company.migrator.controller;

import com.company.migrator.common.Result;
import com.company.migrator.entity.MigMappingJob;
import com.company.migrator.service.AuditLogService;
import com.company.migrator.service.ExcelMappingService;
import com.company.migrator.service.MappingJobService;
import java.io.UnsupportedEncodingException;
import java.net.URLEncoder;
import java.util.List;
import lombok.Data;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

@RestController
public class ExcelMappingController {

    private static final MediaType XLSX_MEDIA_TYPE = MediaType.parseMediaType(
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");

    private final ExcelMappingService excelMappingService;
    private final MappingJobService mappingJobService;
    private final AuditLogService auditLogService;

    public ExcelMappingController(ExcelMappingService excelMappingService,
                                  MappingJobService mappingJobService,
                                  AuditLogService auditLogService) {
        this.excelMappingService = excelMappingService;
        this.mappingJobService = mappingJobService;
        this.auditLogService = auditLogService;
    }

    @GetMapping("/api/projects/{projectId}/jobs/excel/template")
    public ResponseEntity<byte[]> downloadTemplate(
            @PathVariable Long projectId,
            @RequestParam(defaultValue = "true") boolean includeSamples) {
        ExcelMappingService.ExcelBinaryResult bin =
                excelMappingService.generateTemplateWorkbook(projectId, includeSamples);
        return buildXlsxResponse(bin);
    }

    @GetMapping("/api/jobs/{id}/export-excel")
    public ResponseEntity<byte[]> exportSingleJobExcel(@PathVariable Long id) {
        MigMappingJob summary = mappingJobService.getSummaryById(id);
        ExcelMappingService.ExcelBinaryResult bin = excelMappingService.exportJobToExcel(id);
        auditLogService.recordSuccess("JOB", "EXPORT_EXCEL", summary.getJobCode(), summary.getProjectId(),
                "导出单个映射任务 Excel: " + summary.getJobName());
        return buildXlsxResponse(bin);
    }

    @PostMapping("/api/projects/{projectId}/jobs/export-excel")
    public ResponseEntity<byte[]> exportProjectJobsExcel(
            @PathVariable Long projectId,
            @RequestBody(required = false) ExportExcelJobsReq req) {
        List<Long> jobIds = req != null ? req.getJobIds() : null;
        boolean includeDicts = req == null || req.getIncludeDicts() == null || req.getIncludeDicts().booleanValue();
        ExcelMappingService.ExcelBinaryResult bin =
                excelMappingService.exportJobsToExcel(projectId, jobIds, includeDicts);
        auditLogService.recordSuccess("JOB", "EXPORT_EXCEL", "project#" + projectId, projectId,
                "导出映射任务 Excel " + bin.getJobCount() + " 个");
        return buildXlsxResponse(bin);
    }

    @PostMapping("/api/projects/{projectId}/jobs/excel/ai-prompt-kit")
    public Result<ExcelMappingService.ExcelAiPromptKitResult> generateAiPromptKit(
            @PathVariable Long projectId,
            @RequestBody(required = false) ExcelMappingService.ExcelAiPromptKitReq req) {
        return Result.ok(excelMappingService.generateAiPromptKit(projectId, req));
    }

    @PostMapping("/api/projects/{projectId}/jobs/excel/preview")
    public Result<ExcelMappingService.ExcelImportPreviewResult> previewExcelImport(
            @PathVariable Long projectId,
            @RequestParam("file") MultipartFile file) {
        return Result.ok(excelMappingService.previewExcelImport(projectId, file));
    }

    @PostMapping("/api/projects/{projectId}/jobs/excel/commit")
    public Result<ExcelMappingService.ExcelImportCommitResult> commitExcelImport(
            @PathVariable Long projectId,
            @RequestBody ExcelMappingService.ExcelImportCommitReq req) {
        ExcelMappingService.ExcelImportCommitResult res = excelMappingService.commitExcelImport(projectId, req);
        auditLogService.recordSuccess("JOB", "IMPORT_EXCEL", "project#" + projectId, projectId,
                String.format("Excel 导入映射任务: 新建=%d, 覆盖=%d, 草稿=%d, 跳过=%d, 失败=%d, 字典=%d",
                        res.getCreatedCount(), res.getOverwrittenCount(), res.getDraftCount(),
                        res.getSkippedCount(), res.getFailedCount(), res.getImportedDictsCount()));
        return Result.ok(res);
    }

    private ResponseEntity<byte[]> buildXlsxResponse(ExcelMappingService.ExcelBinaryResult bin) {
        String rawName = bin.getFileName() != null && !bin.getFileName().trim().isEmpty()
                ? bin.getFileName().trim() : "mapping_export.xlsx";
        String asciiFallback = rawName.replaceAll("[^A-Za-z0-9._\\-]", "_");
        if (!asciiFallback.toLowerCase().endsWith(".xlsx")) {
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

    @Data
    public static class ExportExcelJobsReq {
        private List<Long> jobIds;
        private Boolean includeDicts = Boolean.TRUE;
    }
}
