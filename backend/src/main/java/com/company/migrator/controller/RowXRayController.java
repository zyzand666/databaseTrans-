package com.company.migrator.controller;

import com.company.migrator.common.Result;
import com.company.migrator.service.RowXRayService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * REST endpoints for Row-Level X-Ray Tracer (O(1) single-row lineage, transform replay & diff).
 */
@RestController
@RequestMapping("/api/projects/{projectId}/row-xray")
public class RowXRayController {

    private final RowXRayService rowXRayService;

    public RowXRayController(RowXRayService rowXRayService) {
        this.rowXRayService = rowXRayService;
    }

    @GetMapping("/targets")
    public Result<RowXRayService.XRayTargetsResult> listTargets(@PathVariable Long projectId) {
        return Result.ok(rowXRayService.listTargets(projectId));
    }

    @PostMapping("/trace")
    public Result<RowXRayService.RowXRayResult> trace(@PathVariable Long projectId,
                                                      @RequestBody RowXRayService.TraceRequest req) {
        return Result.ok(rowXRayService.trace(projectId, req));
    }
}
