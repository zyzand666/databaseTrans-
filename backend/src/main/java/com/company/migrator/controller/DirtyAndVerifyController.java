package com.company.migrator.controller;

import com.company.migrator.common.Result;
import com.company.migrator.entity.MigDirtyRecord;
import com.company.migrator.entity.MigVerifyReport;
import com.company.migrator.service.AuditLogService;
import com.company.migrator.service.DirtyRecordService;
import com.company.migrator.service.VerifyService;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

@RestController
public class DirtyAndVerifyController {
    private final DirtyRecordService dirtyRecordService;
    private final VerifyService verifyService;
    private final AuditLogService auditLogService;

    public DirtyAndVerifyController(DirtyRecordService dirtyRecordService,
                                    VerifyService verifyService,
                                    AuditLogService auditLogService) {
        this.dirtyRecordService = dirtyRecordService;
        this.verifyService = verifyService;
        this.auditLogService = auditLogService;
    }

    @GetMapping("/api/batches/{batchId}/dirty-records")
    public Result<List<MigDirtyRecord>> listDirty(@PathVariable Long batchId,
                                                  @RequestParam(required = false) String targetTable,
                                                  @RequestParam(required = false) String fixStatus,
                                                  @RequestParam(required = false) String errorType) {
        return Result.ok(dirtyRecordService.listByBatch(batchId, targetTable, fixStatus, errorType));
    }

    @GetMapping("/api/batches/{batchId}/dirty-records/page")
    public Result<DirtyRecordService.DirtyPageResult> pageDirty(@PathVariable Long batchId,
                                                                @RequestParam(required = false) String targetTable,
                                                                @RequestParam(required = false) String fixStatus,
                                                                @RequestParam(required = false) String errorType,
                                                                @RequestParam(defaultValue = "1") int page,
                                                                @RequestParam(defaultValue = "20") int pageSize) {
        return Result.ok(dirtyRecordService.pageByBatch(batchId, targetTable, fixStatus, errorType, page, pageSize));
    }

    @GetMapping("/api/dirty-records/{id}")
    public Result<MigDirtyRecord> getDirtyDetail(@PathVariable Long id) {
        return Result.ok(dirtyRecordService.getById(id));
    }

    @PostMapping("/api/dirty-records/{id}/fix-retry")
    public Result<MigDirtyRecord> fixAndRetry(@PathVariable Long id,
                                              @RequestBody Map<String, Object> fixedFields) {
        MigDirtyRecord rec = dirtyRecordService.fixAndRetry(id, fixedFields);
        auditLogService.recordSuccess("DIRTY", "FIX_RETRY", rec.getTargetTable() + "#" + id, null,
                "在线修补并重放脏数据，状态=" + rec.getFixStatus());
        return Result.ok(rec);
    }

    @PostMapping("/api/dirty-records/{id}/ignore")
    public Result<MigDirtyRecord> ignore(@PathVariable Long id) {
        MigDirtyRecord rec = dirtyRecordService.ignoreRecord(id);
        auditLogService.recordSuccess("DIRTY", "IGNORE", rec.getTargetTable() + "#" + id, null,
                "忽略脏数据记录 ID=" + id);
        return Result.ok(rec);
    }

    @PostMapping("/api/batches/{batchId}/dirty-records/batch-ignore")
    public Result<Map<String, Object>> batchIgnore(@PathVariable Long batchId,
                                                   @RequestBody(required = false) BatchIdsReq req) {
        List<Long> ids = req != null ? req.getIds() : null;
        int ignoredCount = dirtyRecordService.batchIgnore(batchId, ids);
        auditLogService.recordSuccess("DIRTY", "BATCH_IGNORE", "batch#" + batchId, null,
                "批量忽略脏数据记录，数量=" + ignoredCount);
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ignoredCount", ignoredCount);
        return Result.ok(out);
    }

    @PostMapping("/api/batches/{batchId}/dirty-records/batch-retry")
    public Result<DirtyRecordService.RetrySummary> batchRetry(@PathVariable Long batchId,
                                                              @RequestBody(required = false) BatchIdsReq req) {
        List<Long> ids = req != null ? req.getIds() : null;
        DirtyRecordService.RetrySummary summary = dirtyRecordService.batchRetry(batchId, ids);
        auditLogService.recordSuccess("DIRTY", "BATCH_RETRY", "batch#" + batchId, null,
                String.format("批量重放选中脏数据: 总计=%d, 成功=%d, 失败=%d",
                        summary.getTotal(), summary.getSuccess(), summary.getFailed()));
        return Result.ok(summary);
    }

    @PostMapping("/api/batches/{batchId}/dirty-records/retry-all")
    public Result<DirtyRecordService.RetrySummary> retryAll(@PathVariable Long batchId) {
        DirtyRecordService.RetrySummary summary = dirtyRecordService.retryAllUnfixed(batchId);
        auditLogService.recordSuccess("DIRTY", "RETRY_ALL", "batch#" + batchId, null,
                String.format("一键重放批次脏数据: 总计=%d, 成功=%d, 失败=%d",
                        summary.getTotal(), summary.getSuccess(), summary.getFailed()));
        return Result.ok(summary);
    }

    @GetMapping("/api/batches/{batchId}/dirty-records/summary")
    public Result<List<DirtyRecordService.DirtyErrorSummaryItem>> getDirtySummary(@PathVariable Long batchId) {
        return Result.ok(dirtyRecordService.getErrorSummaryByBatch(batchId));
    }

    @PostMapping("/api/batches/{batchId}/dirty-records/retransform-replay")
    public Result<DirtyRecordService.DirtyBatchReplayResult> retransformReplay(
            @PathVariable Long batchId,
            @RequestBody(required = false) DirtyRecordService.RetransformReplayReq req) {
        DirtyRecordService.DirtyBatchReplayResult res = dirtyRecordService.retransformAndReplay(batchId, req);
        auditLogService.recordSuccess("DIRTY", "RETRANSFORM_REPLAY", "batch#" + batchId, null,
                String.format("按最新规则重算重放脏数据: 尝试=%d, 成功=%d, 失败=%d",
                        res.getAttempted(), res.getSucceeded(), res.getFailed()));
        return Result.ok(res);
    }

    @PostMapping("/api/batches/{batchId}/dirty-records/batch-patch-replay")
    public Result<DirtyRecordService.DirtyBatchReplayResult> batchPatchReplay(
            @PathVariable Long batchId,
            @RequestBody DirtyRecordService.BatchPatchReplayReq req) {
        DirtyRecordService.DirtyBatchReplayResult res = dirtyRecordService.batchPatchAndReplay(batchId, req);
        auditLogService.recordSuccess("DIRTY", "BATCH_PATCH_REPLAY", "batch#" + batchId, null,
                String.format("批量列补丁重放脏数据 (%s/%s): 尝试=%d, 成功=%d, 失败=%d",
                        req != null ? req.getTargetColumn() : "",
                        req != null ? req.getOperation() : "",
                        res.getAttempted(), res.getSucceeded(), res.getFailed()));
        return Result.ok(res);
    }

    @GetMapping("/api/batches/{batchId}/dirty-records/export")
    public ResponseEntity<StreamingResponseBody> exportDirtyCsv(
            @PathVariable Long batchId,
            @RequestParam(required = false) String targetTable,
            @RequestParam(required = false) String fixStatus,
            @RequestParam(required = false) String errorType) {
        StreamingResponseBody body = outputStream ->
                dirtyRecordService.streamCsv(batchId, targetTable, fixStatus, errorType, outputStream);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=dirty_records_batch_" + batchId + ".csv")
                .contentType(MediaType.parseMediaType("text/csv;charset=UTF-8"))
                .body(body);
    }

    @PostMapping("/api/batches/{batchId}/verify")
    public Result<List<MigVerifyReport>> runVerify(
            @PathVariable Long batchId,
            @RequestBody(required = false) VerifyReq req) {
        List<String> targetTables = req != null ? req.getTargetTables() : null;
        List<MigVerifyReport> reports = verifyService.runBatchVerify(batchId, targetTables);
        auditLogService.recordSuccess("VERIFY", "RUN_VERIFY", "batch#" + batchId, null,
                (targetTables != null && !targetTables.isEmpty()
                        ? ("执行选定表复核 (" + targetTables.size() + "张表)")
                        : "执行深度数据核验 (L1/L2/L3)") + "，总核验项=" + reports.size());
        return Result.ok(reports);
    }

    @GetMapping("/api/batches/{batchId}/verify-report")
    public Result<List<MigVerifyReport>> getVerifyReport(@PathVariable Long batchId) {
        return Result.ok(verifyService.listReports(batchId));
    }

    @GetMapping("/api/batches/{batchId}/verify-report/export")
    public ResponseEntity<byte[]> exportVerifyReportHtml(@PathVariable Long batchId) {
        String html = verifyService.exportHtmlReport(batchId);
        auditLogService.recordSuccess("VERIFY", "EXPORT_REPORT", "batch#" + batchId, null,
                "导出批次 HTML 迁移验收报告");
        byte[] bytes = html.getBytes(StandardCharsets.UTF_8);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "inline; filename=migration_verify_report_batch_" + batchId + ".html")
                .contentType(MediaType.parseMediaType("text/html;charset=UTF-8"))
                .body(bytes);
    }

    @GetMapping("/api/batches/{batchId}/verify/export-csv")
    public ResponseEntity<byte[]> exportVerifyReportCsv(@PathVariable Long batchId) {
        String csv = verifyService.exportCsvReport(batchId);
        auditLogService.recordSuccess("VERIFY", "EXPORT_CSV", "batch#" + batchId, null,
                "导出批次核验结果 CSV");
        byte[] bytes = csv.getBytes(StandardCharsets.UTF_8);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=verify_report_batch_" + batchId + ".csv")
                .contentType(MediaType.parseMediaType("text/csv;charset=UTF-8"))
                .body(bytes);
    }

    @Data
    public static class BatchIdsReq {
        private List<Long> ids;
    }

    @Data
    public static class VerifyReq {
        private List<String> targetTables;
    }
}
