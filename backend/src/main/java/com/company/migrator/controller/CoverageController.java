package com.company.migrator.controller;

import com.company.migrator.common.Result;
import com.company.migrator.service.AuditLogService;
import com.company.migrator.service.CoverageAuditService;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/projects/{projectId}/coverage")
public class CoverageController {
    private final CoverageAuditService coverageAuditService;
    private final AuditLogService auditLogService;

    public CoverageController(CoverageAuditService coverageAuditService, AuditLogService auditLogService) {
        this.coverageAuditService = coverageAuditService;
        this.auditLogService = auditLogService;
    }

    @GetMapping
    public Result<CoverageAuditService.TableCoverageReport> getTableCoverage(
            @PathVariable Long projectId,
            @RequestParam(defaultValue = "false") boolean refresh,
            @RequestParam(defaultValue = "false") boolean summaryOnly,
            @RequestParam(defaultValue = "false") boolean cacheOnly) {
        return Result.ok(coverageAuditService.getTableCoverage(projectId, refresh, summaryOnly, cacheOnly));
    }

    @PutMapping("/ignore")
    public Result<Map<String, Object>> updateIgnoredTables(
            @PathVariable Long projectId,
            @RequestBody CoverageAuditService.IgnoreTablesReq req) {
        int updated = coverageAuditService.updateIgnoredTables(projectId, req);
        String action = req != null && req.isIgnored() ? "MARK_IGNORE_TABLES" : "UNMARK_IGNORE_TABLES";
        auditLogService.recordSuccess("PROJECT", action, "project#" + projectId, projectId,
                (req != null && req.isIgnored() ? "标记无需迁移表 " : "恢复待迁表 ") + updated + " 张"
                        + (req != null && req.getReason() != null && !req.getReason().trim().isEmpty()
                        ? "（原因：" + req.getReason().trim() + "）" : ""));
        return Result.ok(Collections.<String, Object>singletonMap("updated", updated));
    }

    @GetMapping("/tables/{tableName}/columns")
    public Result<CoverageAuditService.ColumnCoverageDetail> getColumnCoverage(
            @PathVariable Long projectId,
            @PathVariable String tableName,
            @RequestParam(defaultValue = "false") boolean refresh) {
        return Result.ok(coverageAuditService.getColumnCoverage(projectId, tableName, refresh));
    }

    @GetMapping("/export")
    public ResponseEntity<byte[]> exportCsv(@PathVariable Long projectId) {
        String csv = coverageAuditService.exportCoverageCsv(projectId);
        byte[] bytes = csv.getBytes(StandardCharsets.UTF_8);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=migration_coverage_" + projectId + ".csv")
                .contentType(MediaType.parseMediaType("text/csv;charset=UTF-8"))
                .body(bytes);
    }
}
