package com.company.migrator.controller;

import com.company.migrator.common.Result;
import com.company.migrator.service.FullRowVerifyService;
import java.io.IOException;
import java.io.OutputStream;
import java.util.List;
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

/**
 * 4000万级异步全量逐行全字段精校 REST Controller。
 */
@RestController
public class FullRowVerifyController {

    private final FullRowVerifyService fullRowVerifyService;

    public FullRowVerifyController(FullRowVerifyService fullRowVerifyService) {
        this.fullRowVerifyService = fullRowVerifyService;
    }

    @GetMapping("/api/full-verify/active")
    public Result<FullRowVerifyService.ActiveFullVerifySummary> getActive() {
        return Result.ok(fullRowVerifyService.getActiveSummary());
    }

    @GetMapping("/api/batches/{batchId}/full-verify/candidates")
    public Result<List<FullRowVerifyService.FullVerifyCandidate>> listCandidates(@PathVariable Long batchId) {
        return Result.ok(fullRowVerifyService.listCandidates(batchId));
    }

    @PostMapping("/api/batches/{batchId}/full-verify/start")
    public Result<FullRowVerifyService.FullVerifyRunDetail> start(
            @PathVariable Long batchId,
            @RequestBody(required = false) FullRowVerifyService.FullVerifyStartReq req) {
        return Result.ok(fullRowVerifyService.startFullVerify(batchId, req));
    }

    @GetMapping("/api/batches/{batchId}/full-verify/runs")
    public Result<List<FullRowVerifyService.FullVerifyRunSummary>> listRuns(@PathVariable Long batchId) {
        return Result.ok(fullRowVerifyService.listRuns(batchId));
    }

    @GetMapping("/api/batches/{batchId}/full-verify/runs/{runId}")
    public Result<FullRowVerifyService.FullVerifyRunDetail> getRunDetail(
            @PathVariable Long batchId,
            @PathVariable Long runId) {
        return Result.ok(fullRowVerifyService.getRunDetail(batchId, runId));
    }

    @PostMapping("/api/batches/{batchId}/full-verify/runs/{runId}/cancel")
    public Result<FullRowVerifyService.FullVerifyRunDetail> cancel(
            @PathVariable Long batchId,
            @PathVariable Long runId) {
        return Result.ok(fullRowVerifyService.cancelRun(batchId, runId));
    }

    @GetMapping("/api/batches/{batchId}/full-verify/runs/{runId}/tables/{tableRunId}/diffs")
    public Result<FullRowVerifyService.FullVerifyDiffPage> pageDiffs(
            @PathVariable Long batchId,
            @PathVariable Long runId,
            @PathVariable Long tableRunId,
            @RequestParam(required = false) String diffType,
            @RequestParam(required = false) String keyword,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int pageSize) {
        return Result.ok(fullRowVerifyService.pageDiffs(
                batchId, runId, tableRunId, diffType, keyword, page, pageSize));
    }

    @PostMapping("/api/batches/{batchId}/full-verify/runs/{runId}/tables/{tableRunId}/repair")
    public Result<FullRowVerifyService.FullVerifyRepairResult> repairDiffs(
            @PathVariable Long batchId,
            @PathVariable Long runId,
            @PathVariable Long tableRunId,
            @RequestBody FullRowVerifyService.FullVerifyRepairReq req) {
        return Result.ok(fullRowVerifyService.repairDiffs(batchId, runId, tableRunId, req));
    }

    @GetMapping("/api/batches/{batchId}/full-verify/runs/{runId}/export-csv")
    public ResponseEntity<StreamingResponseBody> exportCsv(
            @PathVariable final Long batchId,
            @PathVariable final Long runId,
            @RequestParam(required = false) final Long tableRunId) {
        fullRowVerifyService.validateExportTarget(batchId, runId, tableRunId);
        StreamingResponseBody body = new StreamingResponseBody() {
            @Override
            public void writeTo(OutputStream outputStream) throws IOException {
                fullRowVerifyService.exportCsv(batchId, runId, tableRunId, outputStream);
            }
        };
        String suffix = tableRunId != null ? ("_table_" + tableRunId) : "";
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename=full_verify_diffs_run_" + runId + suffix + ".csv")
                .contentType(MediaType.parseMediaType("text/csv;charset=UTF-8"))
                .body(body);
    }
}
