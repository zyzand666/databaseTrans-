package com.company.migrator.controller;

import com.company.migrator.common.Result;
import com.company.migrator.service.PipelineProbeService;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * 10 秒端到端链路极限探针接口（独立 Controller，不修改 MappingJobController）。
 */
@RestController
public class PipelineProbeController {

    private final PipelineProbeService pipelineProbeService;

    public PipelineProbeController(PipelineProbeService pipelineProbeService) {
        this.pipelineProbeService = pipelineProbeService;
    }

    @PostMapping("/api/jobs/{jobId}/pipeline-probe")
    public Result<PipelineProbeService.PipelineProbeResult> probeJob(
            @PathVariable Long jobId,
            @RequestBody(required = false) PipelineProbeService.PipelineProbeRequest req) {
        return Result.ok(pipelineProbeService.probeJob(jobId, req));
    }
}
