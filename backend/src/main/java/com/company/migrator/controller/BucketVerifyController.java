package com.company.migrator.controller;

import com.company.migrator.common.Result;
import com.company.migrator.service.AuditLogService;
import com.company.migrator.service.BucketFingerprintVerifyService;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * 千万级 O(1) 异构分桶指纹核对 + Merkle 二分下钻 + 一键精准修复 REST Controller。
 */
@RestController
public class BucketVerifyController {

    private final BucketFingerprintVerifyService bucketVerifyService;
    private final AuditLogService auditLogService;

    public BucketVerifyController(BucketFingerprintVerifyService bucketVerifyService,
                                  AuditLogService auditLogService) {
        this.bucketVerifyService = bucketVerifyService;
        this.auditLogService = auditLogService;
    }

    @PostMapping("/api/batches/{batchId}/bucket-verify")
    public Result<BucketFingerprintVerifyService.BucketVerifyBatchResult> runBucketVerify(
            @PathVariable Long batchId,
            @RequestBody(required = false) BucketFingerprintVerifyService.BucketVerifyReq req) {
        BucketFingerprintVerifyService.BucketVerifyBatchResult res =
                bucketVerifyService.runBucketVerify(batchId, req);
        auditLogService.recordSuccess(
                "VERIFY",
                "BUCKET_VERIFY",
                "batch#" + batchId,
                null,
                String.format("执行 O(1) 分桶指纹核对: 核对表=%d, 通过=%d, 异常表=%d, 异常桶=%d/%d, 耗时=%dms",
                        res.getVerifiedTableCount(),
                        res.getPassedTableCount(),
                        res.getMismatchTableCount(),
                        res.getMismatchBucketCount(),
                        res.getTotalBucketCount(),
                        res.getElapsedMs()));
        return Result.ok(res);
    }

    @PostMapping("/api/batches/{batchId}/bucket-verify/bisect")
    public Result<BucketFingerprintVerifyService.BisectResult> bisectBucket(
            @PathVariable Long batchId,
            @RequestBody BucketFingerprintVerifyService.BisectReq req) {
        BucketFingerprintVerifyService.BisectResult res =
                bucketVerifyService.bisectBucket(batchId, req);
        return Result.ok(res);
    }

    @PostMapping("/api/batches/{batchId}/bucket-verify/repair")
    public Result<BucketFingerprintVerifyService.BucketRepairResult> repairDiffRows(
            @PathVariable Long batchId,
            @RequestBody BucketFingerprintVerifyService.BucketRepairReq req) {
        BucketFingerprintVerifyService.BucketRepairResult res =
                bucketVerifyService.repairDiffRows(batchId, req);
        return Result.ok(res);
    }
}
